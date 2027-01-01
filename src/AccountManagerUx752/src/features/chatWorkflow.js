/**
 * Chat Workflows — list by group and graph editor (ChatWorkflowDesign §8).
 *
 * Routes (registered through features/chat.js, so they ride the `chat` feature flag):
 *   /chat/workflows            — workflows by group: ~/Chat/Workflows (and its subgroups) and /Library/Workflows
 *   /chat/workflow/:objectId   — graph editor: canvas (@xyflow/system pan/zoom + dagre layout), step palette from the
 *                                catalog, per-step forms generated from the catalog's param descriptors (formDef shape)
 *
 * REST (Service7 ChatWorkflowService + generic ModelService):
 *   GET  /rest/chat/workflow/steps                 catalog
 *   POST /rest/chat/workflow/create {name, groupPath?}
 *   POST /rest/chat/workflow/copy   {sourceObjectId, name?, groupPath?}
 *   PUT  /rest/chat/workflow/{oid}  workflow body → {objectId, graphVersion, workflowStatus, errors}
 *   POST /rest/chat/workflow/validate
 *   GET  /rest/model/olio.llm.workflow/{oid}/full, DELETE /rest/model/olio.llm.workflow/{oid}, POST /rest/model/search
 *
 * Reads never create: the list finds groups with path/find and shows an empty folder when ~/Chat/Workflows does not
 * exist yet; the folder is created (as the user) only by Create / Copy on the server.
 */
import m from 'mithril';
import { XYPanZoom } from '@xyflow/system';
import { layout, pageLayout } from '../router.js';
import { page } from '../core/pageClient.js';
import { applicationPath } from '../core/config.js';
import { am7client } from '../core/am7client.js';
import { LLMConnector } from '../chat/LLMConnector.js';
import { Dialog } from '../components/dialogCore.js';
import { ObjectPicker } from '../components/picker.js';
import { pageHeader, chip, metaText } from '../components/pageHeader.js';
import { btn, iconBtn } from '../components/buttons.js';
import { formFieldRenderers } from '../components/formFieldRenderers.js';
import {
    PHASES, PHASE_COLOR, ON_ERROR, NODE_W, NODE_H,
    descriptorFor, effectivePhase, parseParams, writeParams, coerceParam, effectiveParams, stepParamForm, numericStep,
    stepByKey, newStep, removeStep, renameStep, addEdge, removeEdge, needsLayout, autoLayout, edgePath,
    graphBounds, fitViewport, saveBody, normalizeWorkflow, isLibraryPath
} from '../workflows/chatWorkflow.js';

export const USER_ROOT = '~/Chat/Workflows';
export const LIBRARY_ROOT = '/Library/Workflows';

// ── REST ──────────────────────────────────────────────────────────────

function restUrl(path) { return applicationPath + '/rest' + path; }

async function rest(method, path, body) {
    try {
        return await m.request({ method: method, url: restUrl(path), body: body, withCredentials: true });
    } catch (e) {
        let msg = (e && e.response && (e.response.error || e.response.message)) || (e && e.message) || 'Request failed';
        let err = new Error(msg);
        err.status = e && e.code;
        throw err;
    }
}

let catalogCache = null;
export async function loadCatalog(force) {
    if (catalogCache && !force) return catalogCache;
    catalogCache = await rest('GET', '/chat/workflow/steps');
    return catalogCache;
}

function homePath() {
    let u = page.user;
    return u && u.homeDirectory ? u.homeDirectory.path : null;
}

export function expandPath(p) {
    if (!p) return p;
    let h = homePath();
    return (h && p.indexOf('~') === 0) ? h + p.slice(1) : p;
}

function orgId() { return page.user ? page.user.organizationId : undefined; }

async function findGroup(path) {
    try {
        let g = await page.findObject('auth.group', 'data', expandPath(path));
        return g && g.id ? g : null;
    } catch (e) {
        return null;
    }
}

async function search(type, fields, request, sort) {
    let q = {
        schema: 'io.query', type: type, cache: false, startRecord: 0, recordCount: 500,
        request: request, fields: fields
    };
    if (sort) q.sort = [{ field: sort, order: 'ascending' }];
    let r = await rest('POST', '/model/search', q);
    let list = (r && r.results) || [];
    if (list.length && list[0].schema) list.forEach(x => { if (!x.schema) x.schema = list[0].schema; });
    return list;
}

async function listWorkflows(group) {
    return search('olio.llm.workflow', [
        { name: 'groupId', comparator: 'equals', value: group.id },
        { name: 'organizationId', comparator: 'equals', value: orgId() }
    ], ['id', 'objectId', 'name', 'description', 'groupId', 'groupPath', 'graphVersion', 'workflowStatus'], 'name');
}

async function listSubgroups(group) {
    return search('auth.group', [
        { name: 'parentId', comparator: 'equals', value: group.id },
        { name: 'organizationId', comparator: 'equals', value: orgId() }
    ], ['id', 'objectId', 'name', 'path', 'parentId'], 'name');
}

function statusChip(status) {
    let s = (status || 'draft').toLowerCase();
    return chip(s, s === 'valid' ? 'green' : (s === 'invalid' ? 'red' : 'gray'), { 'data-testid': 'wf-status' });
}

// ── Create / copy dialog ─────────────────────────────────────────────

function nameDialog(o) {
    let st = { name: o.name || '', groupPath: o.groupPath || USER_ROOT, busy: false, error: null };
    Dialog.open({
        title: o.title,
        size: 'md',
        content: {
            view: function () {
                return m('div', { class: 'p-2 space-y-3', 'data-testid': 'wf-name-dialog' }, [
                    m('label', { class: 'block text-sm' }, [
                        m('span', { class: 'field-label' }, 'Name'),
                        m('input', { class: 'text-field-full', 'data-testid': 'wf-name-input', value: st.name, oninput: e => { st.name = e.target.value; } })
                    ]),
                    m('label', { class: 'block text-sm' }, [
                        m('span', { class: 'field-label' }, 'Folder'),
                        m('input', { class: 'text-field-full', 'data-testid': 'wf-group-input', value: st.groupPath, oninput: e => { st.groupPath = e.target.value; } }),
                        m('div', { class: 'text-xs text-gray-500 mt-1' }, 'A ~/ folder is created for you if it does not exist (e.g. ~/Chat/Workflows/Test); any other folder must exist and be writable.')
                    ]),
                    st.error ? m('div', { class: 'text-sm text-red-600', 'data-testid': 'wf-name-error' }, st.error) : null
                ]);
            }
        },
        actions: {
            view: function () {
                return [
                    { label: 'Cancel', onclick: () => Dialog.close() },
                    {
                        label: st.busy ? 'Working…' : o.confirmLabel, icon: 'check', primary: true, disabled: st.busy || !st.name.trim(),
                        attrs: { 'data-testid': 'wf-name-confirm' },
                        onclick: async function () {
                            st.busy = true; st.error = null;
                            try {
                                let rec = await o.submit(st.name.trim(), st.groupPath.trim());
                                Dialog.close();
                                if (o.done) o.done(rec);
                            } catch (e) {
                                st.error = e.message;
                            }
                            st.busy = false;
                            m.redraw();
                        }
                    }
                ];
            }
        }
    });
}

export function createWorkflowDialog(groupPath, done) {
    nameDialog({
        title: 'New chat workflow', confirmLabel: 'Create', groupPath: groupPath,
        submit: (name, gp) => rest('POST', '/chat/workflow/create', { name: name, groupPath: gp || undefined }),
        done: done
    });
}

export function copyWorkflowDialog(source, done) {
    nameDialog({
        title: 'Copy "' + source.name + '"', confirmLabel: 'Copy', name: source.name + ' (copy)', groupPath: USER_ROOT,
        submit: (name, gp) => rest('POST', '/chat/workflow/copy', { sourceObjectId: source.objectId, name: name, groupPath: gp || undefined }),
        done: done
    });
}

// ── List ─────────────────────────────────────────────────────────────

const listState = {
    folders: [],        // [{label, path, group, library, depth}]
    selected: null,     // folder path
    rows: [],
    loading: false,
    error: null
};

/// My workflows (~/Chat/Workflows and its subfolders, 3 levels deep) then the Library. Read-only: absent = not listed.
async function workflowFolders() {
    let folders = [];
    let user = await findGroup(USER_ROOT);
    folders.push({ label: 'My workflows', path: USER_ROOT, group: user, library: false, depth: 0 });
    if (user) {
        let walk = async (g, path, depth) => {
            if (depth > 3) return;
            let subs = await listSubgroups(g);
            for (let s of subs) {
                let p = path + '/' + s.name;
                folders.push({ label: s.name, path: p, group: s, library: false, depth: depth });
                await walk(s, p, depth + 1);
            }
        };
        await walk(user, USER_ROOT, 1);
    }
    let lib = await findGroup(LIBRARY_ROOT);
    folders.push({ label: 'Library', path: LIBRARY_ROOT, group: lib, library: true, depth: 0 });
    return folders;
}

async function loadFolders() {
    listState.folders = await workflowFolders();
}

async function loadRows() {
    let f = listState.folders.find(x => x.path === listState.selected) || listState.folders[0];
    listState.rows = f && f.group ? await listWorkflows(f.group) : [];
}

/// "Load library workflows" on the empty Library folder: POST /rest/chat/library/init with no server settings
/// (LLMConnector.initLibrary). Administrators only (403 otherwise, shown as a plain refusal). Create-only: existing library
/// workflows, chat configs and the shared connection are left as they are; only what is missing is added.
const libInit = { running: false, error: null };
async function initWorkflowLibrary() {
    if (libInit.running) return;
    libInit.running = true; libInit.error = null;
    m.redraw();
    let r = await LLMConnector.initLibrary(null, null, null);
    if (!r) libInit.error = 'Loading the library workflows failed.';
    else if (r.status === 'forbidden') libInit.error = 'Only an administrator can load the library workflows.';
    libInit.running = false;
    LLMConnector.resetLibraryCache();
    await refreshList(listState.selected);
}

async function refreshList(selectPath) {
    listState.loading = true; listState.error = null;
    m.redraw();
    try {
        await loadFolders();
        if (selectPath) listState.selected = selectPath;
        if (!listState.selected || !listState.folders.some(f => f.path === listState.selected)) listState.selected = USER_ROOT;
        await loadRows();
    } catch (e) {
        listState.error = e.message;
    }
    listState.loading = false;
    m.redraw();
}

function selectFolder(path) {
    listState.selected = path;
    listState.loading = true;
    listState.rows = [];   // never show the previous folder's rows under the new folder while it loads
    loadRows().catch(e => { listState.error = e.message; }).then(() => { listState.loading = false; m.redraw(); });
}

function currentFolder() {
    return listState.folders.find(x => x.path === listState.selected) || null;
}

/// Group path of a returned record, normalised back to ~/ for the dialogs.
function tildePath(p) {
    let h = homePath();
    return (h && p && p.indexOf(h) === 0) ? '~' + p.slice(h.length) : p;
}

async function deleteWorkflow(row) {
    let ok = await Dialog.confirm({ title: 'Delete workflow', message: 'Delete "' + row.name + '"? Chat configs and sessions that use it will run the library standard workflow instead.', confirmLabel: 'Delete', destructive: true });
    if (!ok) return;
    let r = await page.deleteObject('olio.llm.workflow', row.objectId);
    if (r === false || r === null) page.toast('error', 'Could not delete ' + row.name);
    else page.toast('success', 'Deleted ' + row.name);
    am7client.clearCache('olio.llm.workflow', true);
    refreshList();
}

const WorkflowListView = {
    oninit: function () { refreshList(); },
    view: function () {
        let folder = currentFolder();
        let lib = folder && folder.library;
        return m('div', { class: 'flex-1 min-w-0 p-4 h-full overflow-auto', 'data-testid': 'wf-list' }, [
            pageHeader({
                testid: 'wf-list-header', icon: 'account_tree', title: 'Chat Workflows',
                meta: [metaText(listState.rows.length + ' in ' + (folder ? folder.path : ''))],
                actions: [
                    btn({ label: 'New workflow', icon: 'add', kind: 'primary', size: 'sm', attrs: { 'data-testid': 'wf-new' },
                        onclick: () => createWorkflowDialog(lib ? USER_ROOT : (folder ? folder.path : USER_ROOT), rec => {
                            if (rec && rec.objectId) m.route.set('/chat/workflow/' + rec.objectId);
                        }) })
                ],
                refresh: { testid: 'wf-refresh', onclick: () => refreshList() }
            }),
            listState.error ? m('div', { class: 'text-sm text-red-600 mb-2', 'data-testid': 'wf-list-error' }, listState.error) : null,
            m('div', { class: 'flex gap-4' }, [
                m('div', { class: 'w-56 flex-shrink-0 space-y-0.5', 'data-testid': 'wf-folders' }, listState.folders.map(f =>
                    m('button', {
                        class: 'w-full text-left text-sm px-2 py-1 rounded flex items-center gap-1 ' + (f.path === listState.selected ? 'bg-blue-100 dark:bg-blue-900/40 font-medium' : 'hover:bg-gray-100 dark:hover:bg-gray-800'),
                        style: 'padding-left:' + (8 + f.depth * 14) + 'px',
                        'data-testid': 'wf-folder', 'data-path': f.path,
                        onclick: () => selectFolder(f.path)
                    }, [
                        m('span', { class: 'material-symbols-outlined', style: 'font-size:16px' }, f.library ? 'local_library' : 'folder'),
                        f.label,
                        !f.group ? m('span', { class: 'text-xs text-gray-400 ml-1' }, '(empty)') : null
                    ]))),
                m('div', { class: 'flex-1 min-w-0' }, [
                    lib ? m('div', { class: 'flex flex-wrap items-center gap-2 mb-2', 'data-testid': 'wf-lib-actions' }, [
                        btn({ label: libInit.running ? 'Loading…' : 'Load library workflows', icon: 'library_add', size: 'sm', disabled: libInit.running,
                            title: 'Administrators: add any shipped workflow missing from /Library/Workflows (existing ones are left as they are)',
                            attrs: { 'data-testid': 'wf-lib-init' }, onclick: initWorkflowLibrary }),
                        libInit.error ? m('span', { class: 'text-sm text-red-600', 'data-testid': 'wf-lib-init-error' }, libInit.error) : null
                    ]) : null,
                    listState.loading ? m('div', { class: 'text-sm text-gray-500' }, 'Loading…') :
                        (!listState.rows.length ? m('div', { class: 'text-sm text-gray-500', 'data-testid': 'wf-empty' },
                            lib ? 'The workflow library is not loaded. An administrator can load the shipped workflows with Load library workflows above.' : 'No workflows here yet. Create one, or copy one from the Library.') :
                        m('table', { class: 'w-full text-sm', 'data-testid': 'wf-table' }, [
                            m('thead', m('tr', { class: 'text-left text-gray-500 border-b border-gray-200 dark:border-gray-700' }, [
                                m('th', { class: 'py-1' }, 'Name'), m('th', 'Description'), m('th', 'Status'), m('th', 'Version'), m('th', { class: 'text-right' }, '')
                            ])),
                            m('tbody', listState.rows.map(r => m('tr', { class: 'border-b border-gray-100 dark:border-gray-800', 'data-testid': 'wf-row', 'data-name': r.name }, [
                                m('td', { class: 'py-1' }, m('a', { href: '#!/chat/workflow/' + r.objectId, class: 'text-blue-600 hover:underline', 'data-testid': 'wf-open' }, r.name)),
                                m('td', { class: 'text-gray-500 truncate max-w-md' }, r.description || ''),
                                m('td', statusChip(r.workflowStatus)),
                                m('td', String(r.graphVersion || 1)),
                                m('td', { class: 'text-right whitespace-nowrap' }, [
                                    iconBtn('content_copy', 'Copy', () => copyWorkflowDialog(r, rec => {
                                        page.toast('success', 'Copied to ' + (rec && rec.groupPath ? tildePath(rec.groupPath) : USER_ROOT));
                                        refreshList(rec && rec.groupPath ? tildePath(rec.groupPath) : USER_ROOT);
                                    }), { 'data-testid': 'wf-copy' }),
                                    lib ? null : iconBtn('delete', 'Delete', () => deleteWorkflow(r), { 'data-testid': 'wf-delete' })
                                ])
                            ])))
                        ]))
                ])
            ])
        ]);
    }
};

// ── Editor ───────────────────────────────────────────────────────────

const ed = {
    objectId: null,
    wf: null,
    catalog: null,
    loading: false,
    error: null,
    dirty: false,
    saving: false,
    errors: [],            // server validation errors from the last save / validate
    selected: null,        // step key
    selectedEdge: null,    // {from, to}
    connectFrom: null,     // step key while drawing an edge
    viewport: { x: 0, y: 0, zoom: 1 },
    panZoom: null,
    paneEl: null,
    drag: null,            // {key, startX, startY, origX, origY, moved}
    refNames: {},          // objectId → name for chatConfigRef / promptTemplateRef
    readOnly: false,
    library: false,        // /Library/Workflows (for the read-only chip's wording)
    needsFit: false        // fit once the canvas is in the DOM (it is not yet when the load finishes)
};

async function loadEditor(objectId) {
    ed.objectId = objectId;
    ed.loading = true; ed.error = null; ed.wf = null; ed.selected = null; ed.selectedEdge = null; ed.connectFrom = null;
    ed.dirty = false; ed.errors = [];
    m.redraw();
    try {
        ed.catalog = await loadCatalog();
        am7client.clearCache('olio.llm.workflow', true);
        let wf = await rest('GET', '/model/olio.llm.workflow/' + objectId + '/full');
        if (!wf || !wf.objectId) throw new Error('Workflow not found or not readable');
        ed.wf = normalizeWorkflow(wf);
        // Read-only is the server's answer for this caller (PBAC canUpdate), not a guess from the path: a shared
        // workflow the caller may only read is read-only too, and an admin may edit the library. No answer = read-only.
        let access = null;
        try {
            access = await rest('GET', '/chat/workflow/' + objectId + '/access');
        } catch (e) {
            access = null;
        }
        ed.readOnly = !(access && access.canUpdate === true);
        ed.library = access ? access.library === true : isLibraryPath(wf.groupPath);
        if (needsLayout(ed.wf)) autoLayout(ed.wf, ed.catalog);
        resolveRefNames();
    } catch (e) {
        ed.error = e.message;
    }
    ed.loading = false;
    ed.needsFit = true;
    m.redraw();
}

async function resolveRefNames() {
    for (let s of (ed.wf.steps || [])) {
        for (let [ref, type] of [['promptTemplateRef', 'olio.llm.promptTemplate'], ['chatConfigRef', 'olio.llm.chatConfig']]) {
            await resolveRefName(type, s[ref]);
        }
        /// Object params (policy.run's policy): an objectId of the param's baseModel.
        let d = descriptorFor(ed.catalog, s.stepType);
        let p = parseParams(s);
        for (let def of (d ? d.params : [])) {
            if (def.type === 'object' && def.baseModel && p[def.name]) await resolveRefName(def.baseModel, p[def.name]);
        }
    }
    m.redraw();
}

async function resolveRefName(type, oid) {
    if (!oid || ed.refNames[oid]) return;
    try {
        let r = await rest('GET', '/model/' + type + '/' + oid);
        ed.refNames[oid] = r && r.name ? r.name : oid;
    } catch (e) {
        ed.refNames[oid] = oid + ' (not readable)';
    }
}

function markDirty() { ed.dirty = true; }

function applyViewport() {
    if (ed.panZoom && ed.paneEl) ed.panZoom.syncViewport(ed.viewport);
}

function fitView() {
    if (!ed.wf || !ed.paneEl) return;
    let r = ed.paneEl.getBoundingClientRect();
    if (!r.width || !r.height) return;
    ed.needsFit = false;
    ed.viewport = fitViewport(graphBounds(ed.wf), r.width || 800, r.height || 500);
    applyViewport();
    m.redraw();
}

function initPanZoom(el) {
    ed.paneEl = el;
    if (ed.panZoom) ed.panZoom.destroy();
    ed.panZoom = XYPanZoom({
        domNode: el,
        minZoom: 0.2,
        maxZoom: 2,
        translateExtent: [[-Infinity, -Infinity], [Infinity, Infinity]],
        viewport: ed.viewport,
        onDraggingChange: function () {},
        onPanZoom: function (ev, vp) { ed.viewport = vp; m.redraw(); }
    });
    ed.panZoom.update({
        noWheelClassName: 'nowheel', noPanClassName: 'nopan', preventScrolling: true, panOnDrag: true,
        panOnScroll: false, panOnScrollMode: 'free', panOnScrollSpeed: 0.5, zoomOnScroll: true, zoomOnPinch: true,
        zoomOnDoubleClick: false, userSelectionActive: false, lib: 'am7', connectionInProgress: false, paneDragThreshold: 1,
        onTransformChange: function (t) { ed.viewport = { x: t[0], y: t[1], zoom: t[2] }; m.redraw(); },
        onPaneContextMenu: null
    });
}

function onNodePointerDown(e, s) {
    if (e.button !== 0) return;
    e.stopPropagation();
    ed.drag = { key: s.key, startX: e.clientX, startY: e.clientY, origX: s.canvasX || 0, origY: s.canvasY || 0, moved: false };
    e.target.setPointerCapture && e.target.setPointerCapture(e.pointerId);
}

function onNodePointerMove(e) {
    let d = ed.drag;
    if (!d || ed.readOnly) return;
    let dx = (e.clientX - d.startX) / ed.viewport.zoom, dy = (e.clientY - d.startY) / ed.viewport.zoom;
    if (!d.moved && Math.abs(dx) + Math.abs(dy) < 3) return;
    d.moved = true;
    let s = stepByKey(ed.wf, d.key);
    if (s) { s.canvasX = Math.round(d.origX + dx); s.canvasY = Math.round(d.origY + dy); markDirty(); }
}

function onNodePointerUp(e, s) {
    let d = ed.drag;
    ed.drag = null;
    if (d && d.moved) return;
    clickNode(s);
}

function clickNode(s) {
    if (ed.connectFrom) {
        if (ed.connectFrom !== s.key) {
            let err = addEdge(ed.wf, ed.connectFrom, s.key, ed.catalog);
            if (err) page.toast('warn', err);
            else markDirty();
        }
        ed.connectFrom = null;
        return;
    }
    ed.selected = s.key;
    ed.selectedEdge = null;
}

function startConnect(e, s) {
    e.stopPropagation();
    if (ed.readOnly) return;
    ed.connectFrom = ed.connectFrom === s.key ? null : s.key;
}

function renderNode(s) {
    let phase = effectivePhase(s, ed.catalog);
    let d = descriptorFor(ed.catalog, s.stepType);
    let sel = ed.selected === s.key;
    let conn = ed.connectFrom === s.key;
    return m('div', {
        key: s.key,
        class: 'nopan absolute rounded-md shadow-sm bg-white dark:bg-gray-800 border select-none cursor-pointer ' + (sel ? 'ring-2 ring-blue-500 ' : '') + (s.enabled === false ? 'opacity-50 ' : ''),
        style: 'left:' + (s.canvasX || 0) + 'px;top:' + (s.canvasY || 0) + 'px;width:' + NODE_W + 'px;height:' + NODE_H + 'px;border-color:' + (PHASE_COLOR[phase] || '#9ca3af') + ';border-left-width:5px',
        'data-testid': 'wf-node', 'data-key': s.key, 'data-type': s.stepType,
        onpointerdown: e => onNodePointerDown(e, s),
        onpointermove: onNodePointerMove,
        onpointerup: e => onNodePointerUp(e, s),
        onclick: e => e.stopPropagation()
    }, [
        m('div', { class: 'px-2 pt-1 text-sm font-medium truncate' }, s.label || s.key),
        m('div', { class: 'px-2 text-xs text-gray-500 truncate' }, [s.stepType, d ? '' : ' (unknown type)']),
        m('div', { class: 'px-2 text-[10px] uppercase tracking-wide', style: 'color:' + (PHASE_COLOR[phase] || '#6b7280') }, phase + (s.enabled === false ? ' · off' : '')),
        ed.readOnly ? null : m('div', {
            class: 'absolute rounded-full border-2 border-white cursor-crosshair ' + (conn ? 'bg-orange-500' : 'bg-gray-400 hover:bg-blue-500'),
            style: 'width:14px;height:14px;right:-8px;top:' + (NODE_H / 2 - 7) + 'px',
            title: 'Drag order: click here, then click the step that runs after this one',
            'data-testid': 'wf-handle', 'data-key': s.key,
            onpointerdown: e => e.stopPropagation(),
            onpointerup: e => e.stopPropagation(),
            onclick: e => startConnect(e, s)
        })
    ]);
}

function renderEdges() {
    let w = ed.wf;
    let items = (w.edges || []).map(e => {
        let a = stepByKey(w, e.from), b = stepByKey(w, e.to);
        if (!a || !b) return null;
        let p = edgePath(a, b);
        let sel = ed.selectedEdge && ed.selectedEdge.from === e.from && ed.selectedEdge.to === e.to;
        return m('g', { key: e.from + '>' + e.to }, [
            m('path', { d: p.path, fill: 'none', stroke: 'transparent', 'stroke-width': 12, style: 'pointer-events:stroke;cursor:pointer', class: 'nopan',
                'data-testid': 'wf-edge', 'data-from': e.from, 'data-to': e.to,
                onclick: ev => { ev.stopPropagation(); ed.selectedEdge = { from: e.from, to: e.to }; ed.selected = null; } }),
            m('path', { d: p.path, fill: 'none', stroke: sel ? '#2563eb' : '#9ca3af', 'stroke-width': sel ? 2.5 : 1.5, 'marker-end': 'url(#wf-arrow)', style: 'pointer-events:none' })
        ]);
    });
    return m('svg', { class: 'absolute', style: 'left:0;top:0;overflow:visible;width:1px;height:1px' }, [
        m('defs', m('marker', { id: 'wf-arrow', viewBox: '0 0 10 10', refX: 9, refY: 5, markerWidth: 7, markerHeight: 7, orient: 'auto-start-reverse' },
            m('path', { d: 'M 0 0 L 10 5 L 0 10 z', fill: '#9ca3af' }))),
        items
    ]);
}

function renderCanvas() {
    let vp = ed.viewport;
    return m('div', {
        class: 'relative flex-1 min-w-0 overflow-hidden bg-gray-50 dark:bg-gray-900',
        style: 'background-image:radial-gradient(#d1d5db 1px, transparent 1px);background-size:20px 20px',
        'data-testid': 'wf-canvas',
        oncreate: v => { initPanZoom(v.dom); if (ed.needsFit) requestAnimationFrame(fitView); },
        onupdate: () => { if (ed.needsFit && ed.paneEl) requestAnimationFrame(fitView); },
        onremove: () => { if (ed.panZoom) ed.panZoom.destroy(); ed.panZoom = null; ed.paneEl = null; },
        onclick: () => { ed.selected = null; ed.selectedEdge = null; ed.connectFrom = null; }
    }, [
        m('div', { style: 'position:absolute;left:0;top:0;transform-origin:0 0;transform:translate(' + vp.x + 'px,' + vp.y + 'px) scale(' + vp.zoom + ')' }, [
            renderEdges(),
            (ed.wf.steps || []).map(renderNode)
        ]),
        ed.connectFrom ? m('div', { class: 'absolute top-2 left-2 text-xs bg-orange-100 text-orange-800 px-2 py-1 rounded', 'data-testid': 'wf-connecting' },
            'Click the step that runs after "' + ed.connectFrom + '" (click the canvas to cancel)') : null,
        m('div', { class: 'absolute bottom-2 left-2 flex gap-2 text-xs' }, PHASES.map(p =>
            m('span', { class: 'flex items-center gap-1' }, [m('span', { style: 'width:10px;height:10px;display:inline-block;background:' + PHASE_COLOR[p] }), p])))
    ]);
}

function renderPalette() {
    let groups = {};
    (ed.catalog.steps || []).forEach(d => { (groups[d.category || 'other'] = groups[d.category || 'other'] || []).push(d); });
    return m('div', { class: 'w-48 flex-shrink-0 border-r border-gray-200 dark:border-gray-700 overflow-auto p-2 text-sm', 'data-testid': 'wf-palette' }, [
        m('div', { class: 'text-xs uppercase text-gray-500 mb-1' }, 'Add step'),
        Object.keys(groups).sort().map(cat => [
            m('div', { class: 'text-xs font-medium text-gray-400 mt-2' }, cat),
            groups[cat].map(d => {
                let blocked = d.singleton && (ed.wf.steps || []).some(s => s.stepType === d.type);
                return m('button', {
                    class: 'block w-full text-left px-2 py-1 rounded hover:bg-gray-100 dark:hover:bg-gray-800 disabled:opacity-40',
                    disabled: ed.readOnly || blocked,
                    title: d.description + (blocked ? ' (only one per workflow)' : ''),
                    'data-testid': 'wf-palette-item', 'data-type': d.type,
                    onclick: () => {
                        let s = newStep(ed.wf, d);
                        let b = graphBounds(ed.wf);
                        s.canvasX = b.x + b.width + 40; s.canvasY = b.y;
                        ed.wf.steps.push(s);
                        ed.selected = s.key;
                        markDirty();
                    }
                }, [m('span', { class: 'inline-block w-2 h-2 rounded-full mr-1', style: 'background:' + PHASE_COLOR[d.defaultPhase] }), d.label]);
            })
        ])
    ]);
}

function labeled(label, control, hint) {
    return m('label', { class: 'block mb-2' }, [
        m('span', { class: 'field-label text-xs' }, label),
        control,
        hint ? m('div', { class: 'text-[11px] text-gray-500 mt-0.5' }, hint) : null
    ]);
}

function textInput(value, oninput, attrs) {
    return m('input', Object.assign({ class: 'text-field-full text-sm', value: value == null ? '' : value, disabled: ed.readOnly, oninput: e => { oninput(e.target.value); markDirty(); } }, attrs || {}));
}

function selectInput(value, options, onchange, attrs) {
    return m('select', Object.assign({ class: 'select-field-full text-sm', disabled: ed.readOnly, onchange: e => { onchange(e.target.value); markDirty(); } }, attrs || {}),
        options.map(o => m('option', { value: o, selected: (value || '') === o }, o || '(default)')));
}

/// One param control, rendered from its formDef field view (stepParamForm).
function paramControl(step, def, fv, value) {
    let set = v => {
        let p = parseParams(step);
        p[def.name] = coerceParam(def, v);
        writeParams(step, p);
        markDirty();
    };
    let attrs = { 'data-testid': 'wf-param', 'data-param': def.name, name: 'param_' + def.name };
    switch (fv.format) {
        case 'select':
            return m('select', Object.assign({ class: 'select-field-full text-sm', disabled: ed.readOnly, onchange: e => set(e.target.value) }, attrs),
                fv.field.limit.map(o => m('option', { value: o, selected: String(value) === String(o) }, o)));
        case 'checkbox':
            return m('input', Object.assign({ type: 'checkbox', checked: !!value, disabled: ed.readOnly, onchange: e => set(e.target.checked) }, attrs));
        case 'range':
            return m('div', attrs, formFieldRenderers.renderRange({
                value: value, min: fv.field.minValue, max: fv.field.maxValue, step: numericStep(def), label: fv.label,
                name: 'param_' + def.name, disabled: ed.readOnly, onInput: e => set(e.target.value)
            }));
        case 'number':
            return m('input', Object.assign({ type: 'number', class: 'text-field-full text-sm', step: numericStep(def), value: value, disabled: ed.readOnly, oninput: e => set(e.target.value) }, attrs));
        case 'textarea':
            return m('textarea', Object.assign({ class: 'text-field-full text-sm font-mono', rows: 4, value: value == null ? '' : value, disabled: ed.readOnly, oninput: e => set(e.target.value) }, attrs));
        case 'object':
            return m('div', Object.assign({ class: 'flex items-center gap-1' }, attrs), [
                m('span', { class: 'text-sm truncate flex-1', 'data-testid': 'wf-param-object-name' }, value ? (ed.refNames[value] || value) : '(none)'),
                ed.readOnly ? null : iconBtn('search', 'Pick', () => ObjectPicker.open({
                    type: fv.field.baseModel, title: 'Pick ' + fv.label,
                    onSelect: item => {
                        if (!item || !item.objectId) return;
                        ed.refNames[item.objectId] = item.name;
                        set(item.objectId);
                        m.redraw();
                    }
                }), { 'data-testid': 'wf-param-object-pick' }),
                value && !ed.readOnly ? iconBtn('close', 'Clear', () => set(''), { 'data-testid': 'wf-param-object-clear' }) : null
            ]);
        default:
            return m('input', Object.assign({ class: 'text-field-full text-sm', value: value == null ? '' : value, disabled: ed.readOnly, oninput: e => set(e.target.value) }, attrs));
    }
}

function refPicker(step, ref, type, label) {
    let oid = step[ref];
    return labeled(label, m('div', { class: 'flex items-center gap-1' }, [
        m('span', { class: 'text-sm truncate flex-1', 'data-testid': 'wf-ref-' + ref }, oid ? (ed.refNames[oid] || oid) : '(session default)'),
        ed.readOnly ? null : iconBtn('search', 'Pick', () => ObjectPicker.open({
            type: type, title: 'Pick ' + label,
            onSelect: item => {
                if (!item || !item.objectId) return;
                step[ref] = item.objectId;
                ed.refNames[item.objectId] = item.name;
                markDirty();
                m.redraw();
            }
        }), { 'data-testid': 'wf-ref-pick-' + ref }),
        oid && !ed.readOnly ? iconBtn('close', 'Clear', () => { step[ref] = ''; markDirty(); }, { 'data-testid': 'wf-ref-clear-' + ref }) : null
    ]));
}

function renderStepForm(s) {
    let d = descriptorFor(ed.catalog, s.stepType);
    let form = stepParamForm(d);
    let values = effectiveParams(s, d);
    let stored = parseParams(s);
    let keyDraft = s.key;
    return m('div', { 'data-testid': 'wf-step-form', 'data-key': s.key }, [
        m('div', { class: 'font-medium mb-1' }, d ? d.label : s.stepType),
        d ? m('div', { class: 'text-xs text-gray-500 mb-2' }, d.description) : m('div', { class: 'text-xs text-red-600 mb-2' }, 'Unknown step type'),
        labeled('Key', m('input', {
            class: 'text-field-full text-sm', value: keyDraft, disabled: ed.readOnly, 'data-testid': 'wf-step-key',
            onchange: e => {
                let err = renameStep(ed.wf, s.key, e.target.value);
                if (err) { page.toast('warn', err); e.target.value = s.key; }
                else { ed.selected = s.key; markDirty(); }
            }
        })),
        labeled('Label', textInput(s.label, v => { s.label = v; }, { 'data-testid': 'wf-step-label' })),
        m('div', { class: 'grid grid-cols-2 gap-2' }, [
            labeled('Phase', selectInput(s.phase || '', [''].concat(d ? d.phases : PHASES), v => { s.phase = v; }, { 'data-testid': 'wf-step-phase' })),
            labeled('On error', selectInput(s.onError || '', ON_ERROR, v => { s.onError = v; }, { 'data-testid': 'wf-step-onerror' })),
            labeled('Order', m('input', { type: 'number', class: 'text-field-full text-sm', value: s.ordinal || 0, disabled: ed.readOnly, oninput: e => { s.ordinal = parseInt(e.target.value, 10) || 0; markDirty(); } })),
            labeled('Timeout (s)', m('input', { type: 'number', class: 'text-field-full text-sm', value: s.timeoutSeconds || 0, disabled: ed.readOnly, oninput: e => { s.timeoutSeconds = parseInt(e.target.value, 10) || 0; markDirty(); } }))
        ]),
        m('label', { class: 'flex items-center gap-2 text-sm mb-2' }, [
            m('input', { type: 'checkbox', checked: s.enabled !== false, disabled: ed.readOnly, 'data-testid': 'wf-step-enabled', onchange: e => { s.enabled = e.target.checked; markDirty(); } }),
            'Enabled'
        ]),
        labeled('Condition', textInput(s.condition, v => { s.condition = v; }, { 'data-testid': 'wf-step-condition', placeholder: 'e.g. stream, turn>1, rating==AO' }),
            'Blank = always. Same syntax as prompt-template section conditions; also sees turn, stream, mode.'),
        d && d.ownTemplate ? refPicker(s, 'promptTemplateRef', 'olio.llm.promptTemplate', 'Prompt template') : null,
        d && d.ownConfig ? refPicker(s, 'chatConfigRef', 'olio.llm.chatConfig', 'Chat config') : null,
        d && d.params.length ? m('div', { class: 'mt-3 border-t border-gray-200 dark:border-gray-700 pt-2' }, [
            m('div', { class: 'text-xs uppercase text-gray-500 mb-1' }, 'Parameters'),
            d.params.map(def => {
                let fv = form.fields[def.name];
                let isSet = Object.prototype.hasOwnProperty.call(stored, def.name) && stored[def.name] !== def.default;
                return m('div', { class: 'mb-2' }, [
                    m('div', { class: 'flex items-center' }, [
                        m('span', { class: 'field-label text-xs flex-1' }, fv.label),
                        isSet && !ed.readOnly ? m('button', { class: 'text-[11px] text-blue-600 hover:underline', 'data-testid': 'wf-param-reset', onclick: () => {
                            let p = parseParams(s); delete p[def.name]; writeParams(s, p); markDirty();
                        } }, 'default (' + String(def.default) + ')') : null
                    ]),
                    paramControl(s, def, fv, values[def.name]),
                    fv.hint ? m('div', { class: 'text-[11px] text-gray-500 mt-0.5' }, fv.hint) : null
                ]);
            })
        ]) : null,
        ed.readOnly ? null : m('div', { class: 'mt-3' }, btn({ label: 'Remove step', icon: 'delete', kind: 'danger', size: 'sm', attrs: { 'data-testid': 'wf-step-remove' },
            onclick: () => { removeStep(ed.wf, s.key); ed.selected = null; markDirty(); } }))
    ]);
}

function renderSidePanel() {
    let w = ed.wf;
    let body;
    let s = ed.selected ? stepByKey(w, ed.selected) : null;
    if (s) body = renderStepForm(s);
    else if (ed.selectedEdge) {
        let e = ed.selectedEdge;
        body = m('div', { 'data-testid': 'wf-edge-form' }, [
            m('div', { class: 'font-medium mb-2' }, 'Order edge'),
            m('div', { class: 'text-sm mb-3' }, '"' + e.from + '" runs before "' + e.to + '"'),
            ed.readOnly ? null : btn({ label: 'Remove edge', icon: 'delete', kind: 'danger', size: 'sm', attrs: { 'data-testid': 'wf-edge-remove' },
                onclick: () => { removeEdge(w, e.from, e.to); ed.selectedEdge = null; markDirty(); } })
        ]);
    } else {
        body = m('div', { 'data-testid': 'wf-props' }, [
            m('div', { class: 'font-medium mb-2' }, 'Workflow'),
            labeled('Name', textInput(w.name, v => { w.name = v; }, { 'data-testid': 'wf-prop-name' })),
            labeled('Description', m('textarea', { class: 'text-field-full text-sm', rows: 3, disabled: ed.readOnly, value: w.description || '', oninput: e => { w.description = e.target.value; markDirty(); } })),
            m('div', { class: 'text-xs text-gray-500' }, [
                'Folder: ', w.groupPath || '', m('br'),
                (w.steps || []).length + ' steps, ' + (w.edges || []).length + ' edges. Click a step to edit it; click its right handle and then another step to order them.'
            ])
        ]);
    }
    return m('div', { class: 'w-80 flex-shrink-0 border-l border-gray-200 dark:border-gray-700 overflow-auto p-3 text-sm', 'data-testid': 'wf-side' }, [
        ed.errors.length ? m('div', { class: 'mb-3 p-2 rounded bg-red-50 dark:bg-red-900/30 text-red-700 dark:text-red-200 text-xs', 'data-testid': 'wf-errors' },
            [m('div', { class: 'font-medium mb-1' }, 'Validation'), m('ul', { class: 'list-disc pl-4' }, ed.errors.map(x => m('li', x)))]) : null,
        body
    ]);
}

async function saveWorkflow() {
    if (!ed.wf || ed.readOnly) return;
    ed.saving = true;
    m.redraw();
    try {
        let r = await rest('PUT', '/chat/workflow/' + ed.objectId, saveBody(ed.wf));
        ed.errors = (r && r.errors) || [];
        ed.wf.graphVersion = r.graphVersion;
        ed.wf.workflowStatus = r.workflowStatus;
        ed.dirty = false;
        am7client.clearCache('olio.llm.workflow', true);
        page.toast(ed.errors.length ? 'warn' : 'success', ed.errors.length ? 'Saved as invalid — sessions using it will refuse turns until fixed' : 'Saved (version ' + r.graphVersion + ')');
    } catch (e) {
        ed.saving = false;
        m.redraw();
        if (e.status === 409) {
            // Someone saved this workflow after it was loaded (graphVersion moved on). Saving would overwrite their
            // change, so the server refused; offer to reload (which discards the edits made here).
            let reload = await Dialog.confirm({
                title: 'Workflow changed',
                message: e.message + ' Reload now? Your unsaved changes here will be lost.',
                confirmLabel: 'Reload',
                confirmIcon: 'refresh'
            });
            if (reload) await loadEditor(ed.objectId);
            return;
        }
        page.toast('error', 'Save failed: ' + e.message);
    }
    ed.saving = false;
    m.redraw();
}

async function validateWorkflow() {
    try {
        let r = await rest('POST', '/chat/workflow/validate', saveBody(ed.wf));
        ed.errors = (r && r.errors) || [];
        page.toast(r && r.valid ? 'success' : 'warn', r && r.valid ? 'Valid' : ed.errors.length + ' problem(s)');
    } catch (e) {
        page.toast('error', 'Validate failed: ' + e.message);
    }
    m.redraw();
}

const WorkflowEditorView = {
    view: function () {
        if (ed.loading) return m('div', { class: 'p-4 text-sm text-gray-500' }, 'Loading workflow…');
        if (ed.error) return m('div', { class: 'p-4' }, [
            m('div', { class: 'text-red-600 text-sm mb-2', 'data-testid': 'wf-editor-error' }, ed.error),
            btn({ label: 'Back to workflows', icon: 'arrow_back', size: 'sm', onclick: () => m.route.set('/chat/workflows') })
        ]);
        if (!ed.wf) return null;
        let w = ed.wf;
        return m('div', { class: 'flex flex-col h-full min-h-0', 'data-testid': 'wf-editor' }, [
            pageHeader({
                bar: true, testid: 'wf-editor-header',
                back: { testid: 'wf-back', title: 'Workflows', onclick: () => m.route.set('/chat/workflows') },
                icon: 'account_tree', title: w.name, titleTestid: 'wf-title',
                meta: [statusChip(w.workflowStatus), metaText('v' + (w.graphVersion || 1)), ed.readOnly ? chip(ed.library ? 'library · read-only' : 'read-only', 'amber', { 'data-testid': 'wf-readonly' }) : null,
                    ed.dirty ? chip('unsaved', 'amber', { 'data-testid': 'wf-dirty' }) : null],
                actions: [
                    ed.readOnly ? btn({ label: 'Copy to my workflows', icon: 'content_copy', size: 'sm', attrs: { 'data-testid': 'wf-editor-copy' },
                        onclick: () => copyWorkflowDialog(w, rec => { if (rec && rec.objectId) m.route.set('/chat/workflow/' + rec.objectId); }) }) : null,
                    btn({ label: 'Auto layout', icon: 'auto_fix_high', size: 'sm', attrs: { 'data-testid': 'wf-layout' }, onclick: () => { autoLayout(w, ed.catalog); if (!ed.readOnly) markDirty(); setTimeout(fitView, 0); } }),
                    btn({ label: 'Fit', icon: 'fit_screen', size: 'sm', attrs: { 'data-testid': 'wf-fit' }, onclick: fitView }),
                    btn({ label: 'Validate', icon: 'rule', size: 'sm', attrs: { 'data-testid': 'wf-validate' }, onclick: validateWorkflow }),
                    ed.readOnly ? null : btn({ label: ed.saving ? 'Saving…' : 'Save', icon: 'save', kind: 'primary', size: 'sm', disabled: ed.saving || !ed.dirty, attrs: { 'data-testid': 'wf-save' }, onclick: saveWorkflow })
                ]
            }),
            m('div', { class: 'flex flex-1 min-h-0' }, [
                renderPalette(),
                renderCanvas(),
                renderSidePanel()
            ])
        ]);
    }
};

function shell(content) {
    return layout(pageLayout(content));
}

export const workflowRoutes = {
    '/chat/workflows': {
        view: function () { return shell(m(WorkflowListView)); }
    },
    '/chat/workflow/:objectId': {
        oninit: function (vnode) { loadEditor(vnode.attrs.objectId); },
        onupdate: function (vnode) { if (vnode.attrs.objectId && vnode.attrs.objectId !== ed.objectId) loadEditor(vnode.attrs.objectId); },
        view: function () { return shell(m('div', { class: 'flex-1 min-w-0', style: 'height:calc(100vh - 120px)' }, m(WorkflowEditorView))); }
    }
};

export { rest as workflowRest };
