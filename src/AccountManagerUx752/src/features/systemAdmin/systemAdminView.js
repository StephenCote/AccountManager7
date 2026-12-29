/**
 * Admin panel (/admin/system, part of core) — administrative maintenance commands over /rest/admin:
 *
 *   Thumbnails: count / wipe every data.thumbnail (they are a derived cache and regenerate on demand).
 *   Chat library: check / repair the shared /Library chat configs against the shipped templates (fills
 *               gaps such as missing chatOptions or a zero memory interval; never overwrites a set value).
 *   Prompt library: load the default prompts (POST /rest/chat/library/prompt/init) — create any shipped prompt
 *               config / prompt template missing from this organization's /Library. Moved here from the LLM
 *               Debug panel 2026-12-25; administrators only (the server answers 403 {error} to anyone else).
 *               Always the caller's own organization; the scope control does not apply.
 *   Index storage: record counts (scoped) and whole-table sizes for page indexes and embeddings
 *               (data.pageIndex/Node, data.vectorModelStore, tool.vectorMemory, olio.llm.vectorChatHistory,
 *               plus data.thumbnail for size); purge selected categories or all of them.
 *   Audit:      list / search / view system.audit records; trim to the last N days; purge; and the
 *               process-wide "AUDIT lines to the log" switch (changeable by /System administrators only,
 *               in memory, resets to on at restart).
 *
 * Scope: "This organization" or, for administrators of the /System organization only, "All
 * organizations" (a per-organization role - even SystemAdministrators - reaches no further than its own
 * organization). The
 * organization is derived server-side from the principal; the client sends ONE boolean and never an
 * organization id. Whether the all-organizations option is offered is taken from GET /rest/admin/scope,
 * not from the client role context — the server is the authority (the client gate here is cosmetic,
 * as in olioAdminView).
 *
 * Every destructive command is confirmed through page.components.dialog.confirm({destructive:true}) and
 * the server journals the command itself as a PERMIT audit (so a purge leaves exactly one record: the
 * one that says who purged it).
 */
import m from 'mithril';
import { page } from '../../core/pageClient.js';
import { systemAdminClient } from './systemAdminClient.js';
import { serverErrorText, requestErrorText } from '../../core/requestError.js';

const ACTIONS = ['', 'ADD', 'EXECUTE', 'DELETE', 'MODIFY', 'PATCH', 'READ', 'REQUEST', 'RESPONSE', 'GRANT', 'DENY',
    'REJECT', 'APPROVE', 'AUTHENTICATE', 'AUTHORIZE', 'CLOSE', 'OPEN', 'REOPEN', 'VECTORIZE', 'PAGE_INDEX', 'EXPORT', 'UNKNOWN'];
const RESPONSES = ['', 'PERMIT', 'DENY', 'VALID', 'INVALID', 'INFO', 'PENDING', 'UNKNOWN'];
const PAGE_SIZES = [25, 50, 100];

// ── State ───────────────────────────────────────────────────────────

let scope = null;            // GET /scope body
let scopeError = null;
let allOrganizations = false;

let thumbs = { count: null, loading: false, result: null, error: null };

let chatLib = { check: null, loading: false, result: null, error: null };

// Index storage: counts are scoped; table sizes are whole-table (every organization).
let storage = { data: null, loading: false, result: null, error: null, selected: {} };

// Audit console switch: process-wide, so it does not depend on the scope.
let auditConsole = { state: null, loading: false, error: null };

/** What each storage category is, and what a purge costs. Exported for tests. */
export const STORAGE_CATEGORIES = {
    pageIndex: { label: 'Page indexes', models: 'data.pageIndex, data.pageIndexNode',
        note: 'Rebuilt only when a document is page-indexed again.' },
    documentVectors: { label: 'Document embeddings', models: 'data.vectorModelStore',
        note: 'Re-created the next time a document is summarized or attached to a chat; until then semantic search finds nothing in it.' },
    memoryVectors: { label: 'Memory embeddings', models: 'tool.vectorMemory', danger: true,
        note: 'NOT regenerated. The memories themselves stay, but chat memory recall can no longer find them.' },
    chatVectors: { label: 'Chat history embeddings', models: 'olio.llm.vectorChatHistory', danger: true,
        note: 'NOT regenerated for past messages.' },
    thumbnails: { label: 'Thumbnails', models: 'data.thumbnail',
        note: 'Size only here; wipe them from the Thumbnails card.' }
};

// Prompt library seed: always the caller's organization, so a scope change does not reset it.
let promptSeed = { running: false, result: null, error: null };

let audit = {
    count: null,
    countLoading: false,
    filter: { text: '', action: '', response: '', resourceType: '', since: '', until: '' },
    pageSize: 25,
    startRecord: 0,
    results: null,           // array of audit records (list projection)
    totalCount: 0,
    searching: false,
    searchError: null,
    trimDays: 30,
    working: false,          // trim / purge in flight
    result: null,            // last trim/purge result
    error: null,
    detail: null,
    detailLoading: false
};

function isAdmin() {
    let ctx = page.context && page.context();
    return !!(ctx && ctx.roles && ctx.roles.admin);
}

function errorText(e, fallback) {
    // Mithril 2.2.8 rejects with message = the RAW body and response = the parsed JSON (there is no e.error), so
    // the old `e.message` branch showed a raw {"error":...} string, or a whole Tomcat HTML page. requestErrorText
    // prefers the server's {error} sentence and falls back to a short status line.
    let s = serverErrorText(e);
    if (s) return s;
    if (e && typeof e === 'object' && (e.code === 401 || e.code === 403)) return 'Not permitted.';
    return requestErrorText(e, fallback);
}

/** Reset every scope-dependent result when the scope changes. Exported for tests. */
export function resetScopedState() {
    thumbs = { count: null, loading: false, result: null, error: null };
    chatLib = { check: null, loading: false, result: null, error: null };
    if (!promptSeed.running) promptSeed = { running: false, result: null, error: null };
    storage = { data: null, loading: false, result: null, error: null, selected: {} };
    audit.count = null;
    audit.results = null;
    audit.totalCount = 0;
    audit.startRecord = 0;
    audit.result = null;
    audit.error = null;
    audit.searchError = null;
}

/** Build the POST /audit/search body from the panel state. Exported for tests. */
export function buildAuditSearch(state, all) {
    let f = state.filter;
    let body = {
        allOrganizations: !!all,
        startRecord: state.startRecord,
        recordCount: state.pageSize
    };
    if (f.text && f.text.trim()) body.text = f.text.trim();
    if (f.action) body.action = f.action;
    if (f.response) body.response = f.response;
    if (f.resourceType && f.resourceType.trim()) body.resourceType = f.resourceType.trim();
    // <input type="date"> yields "YYYY-MM-DD" in local time; since = start of that day, until = end of it.
    if (f.since) body.since = new Date(f.since + 'T00:00:00').getTime();
    if (f.until) body.until = new Date(f.until + 'T23:59:59.999').getTime();
    return body;
}

export function formatDate(ms) {
    if (ms === null || ms === undefined || ms === 0) return '';
    let d = new Date(typeof ms === 'number' ? ms : Number(ms));
    return isNaN(d.getTime()) ? String(ms) : d.toLocaleString();
}

// ── API ─────────────────────────────────────────────────────────────

async function loadScope() {
    scopeError = null;
    try {
        scope = await systemAdminClient.scope();
        if (!scope || !scope.allOrganizationsAllowed) allOrganizations = false;
    } catch (e) {
        scope = null;
        scopeError = errorText(e, 'Could not load the maintenance scope.');
    }
    m.redraw();
}

async function loadThumbnailCount() {
    thumbs.loading = true;
    thumbs.error = null;
    m.redraw();
    try {
        let r = await systemAdminClient.countThumbnails(allOrganizations);
        thumbs.count = r;
    } catch (e) {
        thumbs.error = errorText(e, 'Could not count thumbnails.');
    }
    thumbs.loading = false;
    m.redraw();
}

async function wipeThumbnails() {
    if (thumbs.loading) return;
    let ok = await page.components.dialog.confirm({
        title: 'Wipe thumbnails',
        message: 'Delete every thumbnail in ' + scopeLabel() + '? They are regenerated on demand the next time an image is viewed.',
        confirmLabel: 'Wipe thumbnails',
        confirmIcon: 'delete_sweep',
        destructive: true
    });
    if (!ok) return;
    thumbs.loading = true;
    thumbs.error = null;
    thumbs.result = null;
    m.redraw();
    try {
        thumbs.result = await systemAdminClient.cleanupThumbnails(allOrganizations);
        thumbs.count = await systemAdminClient.countThumbnails(allOrganizations);
    } catch (e) {
        thumbs.error = errorText(e, 'Thumbnail cleanup failed.');
    }
    thumbs.loading = false;
    m.redraw();
}

/** Human-readable byte count; '—' for null/undefined (no size available). Exported for tests. */
export function formatBytes(n) {
    if (n === null || n === undefined || isNaN(Number(n))) return '—';
    let v = Number(n);
    const units = ['B', 'KB', 'MB', 'GB', 'TB'];
    let i = 0;
    while (v >= 1024 && i < units.length - 1) { v /= 1024; i++; }
    return (i === 0 ? String(v) : v.toFixed(v >= 100 ? 0 : 1)) + ' ' + units[i];
}

/**
 * Flatten GET /storage into one row per category: {id, label, models, note, danger, purgeable, total,
 * tableBytes, orgs:[{id, path, count}]} where orgs sums the category's models per organization.
 * Exported for tests.
 */
export function storageRows(data) {
    if (!data || !Array.isArray(data.categories)) return [];
    return data.categories.map(c => {
        let meta = STORAGE_CATEGORIES[c.id] || { label: c.id, models: '', note: '' };
        let byOrg = {};
        (c.models || []).forEach(md => (md.organizations || []).forEach(o => {
            let k = String(o.id);
            if (!byOrg[k]) byOrg[k] = { id: o.id, path: o.path || ('#' + o.id), count: 0 };
            byOrg[k].count += Number(o.count || 0);
        }));
        return {
            id: c.id,
            label: meta.label,
            models: (c.models || []).map(md => md.model).join(', ') || meta.models,
            note: meta.note,
            danger: !!meta.danger,
            purgeable: !!c.purgeable,
            total: Number(c.total || 0),
            tableBytes: (c.tableBytes === undefined ? null : c.tableBytes),
            orgs: Object.values(byOrg)
        };
    });
}

async function loadStorage() {
    storage.loading = true;
    storage.error = null;
    m.redraw();
    try {
        storage.data = await systemAdminClient.describeStorage(allOrganizations);
    } catch (e) {
        storage.error = errorText(e, 'Could not read index storage.');
    }
    storage.loading = false;
    m.redraw();
}

function selectedStorage() {
    return Object.keys(storage.selected).filter(k => storage.selected[k]);
}

async function purgeStorage(everything) {
    if (storage.loading) return;
    let ids = everything ? Object.keys(STORAGE_CATEGORIES).filter(k => k !== 'thumbnails') : selectedStorage();
    if (!ids.length) {
        storage.error = 'Select at least one category to purge.';
        m.redraw();
        return;
    }
    let labels = ids.map(k => (STORAGE_CATEGORIES[k] || { label: k }).label);
    let lost = ids.filter(k => STORAGE_CATEGORIES[k] && STORAGE_CATEGORIES[k].danger).map(k => STORAGE_CATEGORIES[k].label);
    let ok = await page.components.dialog.confirm({
        title: everything ? 'Purge all indexes and embeddings' : 'Purge selected indexes',
        message: 'Delete every record of: ' + labels.join(', ') + ' in ' + scopeLabel() + '? This cannot be undone.'
            + (lost.length ? ' ' + lost.join(' and ') + ' are NOT regenerated — memory recall and chat-history search lose everything they had.' : ''),
        confirmLabel: everything ? 'Purge all' : 'Purge',
        confirmIcon: 'delete_forever',
        destructive: true
    });
    if (!ok) return;
    storage.loading = true;
    storage.error = null;
    storage.result = null;
    m.redraw();
    try {
        storage.result = everything
            ? await systemAdminClient.purgeAllStorage(allOrganizations)
            : await systemAdminClient.purgeStorage(allOrganizations, ids);
        storage.selected = {};
        storage.data = await systemAdminClient.describeStorage(allOrganizations);
    } catch (e) {
        storage.error = errorText(e, 'Index purge failed.');
    }
    storage.loading = false;
    m.redraw();
}

async function loadAuditConsole() {
    auditConsole.error = null;
    try {
        auditConsole.state = await systemAdminClient.getAuditConsole();
    } catch (e) {
        auditConsole.state = null;
        auditConsole.error = errorText(e, 'Could not read the audit console setting.');
    }
    m.redraw();
}

async function toggleAuditConsole(enabled) {
    if (auditConsole.loading) return;
    auditConsole.loading = true;
    auditConsole.error = null;
    m.redraw();
    try {
        auditConsole.state = await systemAdminClient.setAuditConsole(enabled);
    } catch (e) {
        auditConsole.error = errorText(e, 'Could not change the audit console setting.');
    }
    auditConsole.loading = false;
    m.redraw();
}

async function checkChatLibrary() {
    chatLib.loading = true;
    chatLib.error = null;
    m.redraw();
    try {
        chatLib.check = await systemAdminClient.checkChatLibrary(allOrganizations);
    } catch (e) {
        chatLib.error = errorText(e, 'Could not check the chat library.');
    }
    chatLib.loading = false;
    m.redraw();
}

async function repairChatLibrary() {
    if (chatLib.loading) return;
    let ok = await page.components.dialog.confirm({
        title: 'Repair chat library',
        message: 'Fill missing settings on the shared chat library configs in ' + scopeLabel() + ' from the shipped templates? Values someone has set are never overwritten.',
        confirmLabel: 'Repair',
        confirmIcon: 'build'
    });
    if (!ok) return;
    chatLib.loading = true;
    chatLib.error = null;
    chatLib.result = null;
    m.redraw();
    try {
        chatLib.result = await systemAdminClient.repairChatLibrary(allOrganizations);
        chatLib.check = await systemAdminClient.checkChatLibrary(allOrganizations);
    } catch (e) {
        chatLib.error = errorText(e, 'Chat library repair failed.');
    }
    chatLib.loading = false;
    m.redraw();
}

/// Create-only and idempotent (existing entries are left untouched), so no confirmation, as on the LLM Debug
/// panel it moved from. A 403 surfaces the server's sentence through errorText.
async function seedPromptLibrary() {
    if (promptSeed.running) return;
    promptSeed = { running: true, result: null, error: null };
    m.redraw();
    try {
        let r = await systemAdminClient.seedPromptLibrary(allOrganizations);
        promptSeed.result = r || null;
        if (!r) promptSeed.error = 'The prompt library seed returned no result.';
    } catch (e) {
        promptSeed.error = errorText(e, 'Loading the default prompts failed.');
    }
    promptSeed.running = false;
    m.redraw();
}

/** One-line summary of a prompt seed result {status, created[], exists[], failed[], organizations[]}. Exported for tests.
 *  With more than one organization the per-organization rows are summarized instead of listing every name. */
export function promptSeedSummary(r) {
    if (!r) return null;
    let created = r.created || [], exists = r.exists || [], failed = r.failed || [];
    let ran = created.length || exists.length || failed.length;
    let orgs = Array.isArray(r.organizations) ? r.organizations : [];
    let multi = orgs.length > 1;
    let perOrg = multi ? orgs.map(function (o) {
        let c = (o.created || []).length, e = (o.exists || []).length, f = (o.failed || []).length;
        return (o.path || ('#' + o.id)) + ': ' + c + ' added, ' + e + ' present' + (f ? ', ' + f + ' failed' : '')
            + (o.status !== 'ok' && !(c || e || f) ? ' (could not run)' : '');
    }) : [];
    return {
        ok: r.status === 'ok',
        text: 'Prompt library' + (multi ? ' (' + orgs.length + ' organizations)' : '') + ': ' + created.length + ' added, '
            + exists.length + ' already present'
            + (failed.length ? ', ' + failed.length + ' failed' : '')
            + (r.status !== 'ok' && !ran ? ' (the seed could not run)' : '') + '.',
        created: multi ? [] : created,
        failed: multi ? [] : failed,
        organizations: perOrg
    };
}

async function loadAuditCount() {
    audit.countLoading = true;
    audit.error = null;
    m.redraw();
    try {
        audit.count = await systemAdminClient.countAudit(allOrganizations);
    } catch (e) {
        audit.error = errorText(e, 'Could not count audit records.');
    }
    audit.countLoading = false;
    m.redraw();
}

async function searchAudit(resetPage) {
    if (resetPage) audit.startRecord = 0;
    audit.searching = true;
    audit.searchError = null;
    m.redraw();
    try {
        let qr = await systemAdminClient.searchAudit(buildAuditSearch(audit, allOrganizations));
        let results = (qr && Array.isArray(qr.results)) ? qr.results : [];
        // Lists may carry `schema` only on the first item — restore it (model-api.md).
        if (results.length && results[0].schema) {
            let s = results[0].schema;
            results.forEach(r => { if (!r.schema) r.schema = s; });
        }
        audit.results = results;
        audit.totalCount = (qr && typeof qr.totalCount === 'number') ? qr.totalCount : results.length;
    } catch (e) {
        audit.results = null;
        audit.searchError = errorText(e, 'Audit search failed.');
    }
    audit.searching = false;
    m.redraw();
}

async function openAuditDetail(objectId) {
    audit.detailLoading = true;
    audit.detail = null;
    m.redraw();
    try {
        audit.detail = await systemAdminClient.getAudit(objectId, allOrganizations);
        page.components.dialog.open({
            title: 'Audit record',
            size: 'lg',
            content: m('div', { id: 'systemAdminAuditDetail' }, renderAuditDetail(audit.detail)),
            closable: true,
            actions: [{ label: 'Close', icon: 'close', onclick: function () { page.components.dialog.close(); } }]
        });
    } catch (e) {
        audit.searchError = errorText(e, 'Could not load the audit record.');
    }
    audit.detailLoading = false;
    m.redraw();
}

async function trimAudit() {
    if (audit.working) return;
    let days = parseInt(audit.trimDays, 10);
    if (!(days >= 1)) {
        audit.error = 'Days must be a whole number of at least 1.';
        m.redraw();
        return;
    }
    let ok = await page.components.dialog.confirm({
        title: 'Trim audit records',
        message: 'Delete every audit record older than ' + days + ' day' + (days === 1 ? '' : 's') + ' in ' + scopeLabel() + '? This cannot be undone.',
        confirmLabel: 'Trim',
        confirmIcon: 'content_cut',
        destructive: true
    });
    if (!ok) return;
    await runAuditDelete(() => systemAdminClient.trimAudit(allOrganizations, days), 'Audit trim failed.');
}

async function purgeAudit() {
    if (audit.working) return;
    let ok = await page.components.dialog.confirm({
        title: 'Purge audit records',
        message: 'Delete EVERY audit record in ' + scopeLabel() + '? This cannot be undone. The purge itself is recorded as the one remaining audit entry.',
        confirmLabel: 'Purge all',
        confirmIcon: 'delete_forever',
        destructive: true
    });
    if (!ok) return;
    await runAuditDelete(() => systemAdminClient.purgeAudit(allOrganizations), 'Audit purge failed.');
}

async function runAuditDelete(fn, failMsg) {
    audit.working = true;
    audit.error = null;
    audit.result = null;
    m.redraw();
    try {
        audit.result = await fn();
        audit.count = await systemAdminClient.countAudit(allOrganizations);
        if (audit.results) await searchAudit(true);
    } catch (e) {
        audit.error = errorText(e, failMsg);
    }
    audit.working = false;
    m.redraw();
}

function setScope(all) {
    if (allOrganizations === all) return;
    allOrganizations = all;
    resetScopedState();
    m.redraw();
}

// ── Rendering ───────────────────────────────────────────────────────

function scopeLabel() {
    if (allOrganizations && scope) {
        let n = Array.isArray(scope.organizations) ? scope.organizations.length : 0;
        return 'all ' + n + ' organization' + (n === 1 ? '' : 's');
    }
    return (scope && scope.organizationPath) ? scope.organizationPath : 'this organization';
}

function card(title, icon, children) {
    return m('div', { class: 'p-4 rounded-lg bg-white dark:bg-gray-900 border border-gray-200 dark:border-gray-700 space-y-3' }, [
        m('h2', { class: 'text-lg font-semibold text-gray-800 dark:text-white flex items-center gap-2' }, [
            m('span', { class: 'material-symbols-outlined', style: 'font-size:20px' }, icon),
            title
        ]),
        children
    ]);
}

function errorBox(msg) {
    return msg ? m('div', { class: 'p-2 rounded text-sm bg-red-200 text-black dark:bg-red-700 dark:text-white' }, msg) : null;
}

function successBox(msg) {
    return msg ? m('div', { class: 'p-2 rounded text-sm bg-green-200 text-black dark:bg-green-800 dark:text-white' }, msg) : null;
}

function button(label, icon, onclick, opts) {
    opts = opts || {};
    let busy = !!opts.busy;
    let base = opts.destructive
        ? (busy ? 'bg-red-400 text-white opacity-70 cursor-not-allowed' : 'bg-red-600 text-white hover:bg-red-700')
        : (busy ? 'bg-blue-400 text-white opacity-70 cursor-not-allowed' : 'bg-blue-600 text-white hover:bg-blue-700');
    return m('button', {
        id: opts.id,
        class: 'inline-flex items-center gap-2 px-3 py-2 rounded text-sm font-medium ' + base,
        disabled: busy || !!opts.disabled,
        onclick: (busy || opts.disabled) ? null : onclick
    }, [
        m('span', { class: 'material-symbols-outlined' + (busy ? ' animate-spin' : ''), style: 'font-size:18px' }, busy ? 'progress_activity' : icon),
        label
    ]);
}

function perOrgTable(result) {
    if (!result || !Array.isArray(result.organizations)) return null;
    if (result.organizations.length <= 1) return null;
    return m('table', { class: 'text-xs w-full mt-1' }, [
        m('thead', m('tr', { class: 'text-left text-gray-500 dark:text-gray-400' }, [m('th', 'Organization'), m('th', { class: 'text-right' }, 'Count')])),
        m('tbody', result.organizations.map(o => m('tr', { key: o.id }, [
            m('td', { class: 'pr-2' }, o.path || ('#' + o.id)),
            m('td', { class: 'text-right' }, String(o.count == null ? 0 : o.count))
        ])))
    ]);
}

function scopeControl() {
    if (!scope) return null;
    let canAll = !!scope.allOrganizationsAllowed;
    let n = Array.isArray(scope.organizations) ? scope.organizations.length : 0;
    return m('div', { class: 'flex flex-wrap items-center gap-4 text-sm text-gray-700 dark:text-gray-300' }, [
        m('span', { class: 'font-medium' }, 'Scope:'),
        m('label', { class: 'flex items-center gap-1 cursor-pointer' }, [
            m('input', { type: 'radio', name: 'systemAdminScope', id: 'systemAdminScopeOrg', checked: !allOrganizations, onchange: () => setScope(false) }),
            'This organization (' + (scope.organizationPath || '') + ')'
        ]),
        m('label', {
            class: 'flex items-center gap-1 ' + (canAll ? 'cursor-pointer' : 'opacity-50 cursor-not-allowed'),
            title: canAll ? '' : 'Only administrators of the /System organization can act across organizations'
        }, [
            m('input', { type: 'radio', name: 'systemAdminScope', id: 'systemAdminScopeAll', checked: allOrganizations, disabled: !canAll, onchange: () => setScope(true) }),
            'All organizations' + (canAll ? ' (' + n + ')' : '')
        ])
    ]);
}

function thumbnailSection() {
    let c = thumbs.count;
    return card('Thumbnails', 'image', [
        m('p', { class: 'text-sm text-gray-500 dark:text-gray-400' },
            'Thumbnails are a derived cache of image data. Wiping them frees storage; each is regenerated the next time its image is viewed.'),
        m('div', { class: 'flex flex-wrap items-center gap-3' }, [
            button('Count thumbnails', 'refresh', loadThumbnailCount, { id: 'systemAdminThumbCount', busy: thumbs.loading }),
            button('Wipe thumbnails', 'delete_sweep', wipeThumbnails, { id: 'systemAdminThumbWipe', busy: thumbs.loading, destructive: true }),
            c ? m('span', { id: 'systemAdminThumbTotal', class: 'text-sm text-gray-700 dark:text-gray-300' },
                String(c.total) + ' thumbnail' + (c.total === 1 ? '' : 's') + ' in ' + scopeLabel()) : null
        ]),
        perOrgTable(c),
        errorBox(thumbs.error),
        thumbs.result ? successBox('Wiped ' + thumbs.result.total + ' thumbnail' + (thumbs.result.total === 1 ? '' : 's') + '.') : null,
        thumbs.result ? perOrgTable(thumbs.result) : null
    ]);
}

function storageSection() {
    let rows = storageRows(storage.data);
    let multiOrg = allOrganizations;
    let anySelected = selectedStorage().length > 0;
    let res = storage.result;
    return card('Index storage', 'database', [
        m('p', { class: 'text-sm text-gray-500 dark:text-gray-400' },
            'Page indexes and embeddings derived from documents, memories and chat history. Record counts are for ' + scopeLabel()
            + '; table sizes are the whole table across every organization (data + indexes). Purge deletes the records in scope; see each row for what comes back on its own.'),
        m('div', { class: 'flex flex-wrap items-center gap-3' }, [
            button('Show storage', 'refresh', loadStorage, { id: 'systemAdminStorageLoad', busy: storage.loading }),
            button('Purge selected', 'delete_sweep', () => purgeStorage(false), { id: 'systemAdminStoragePurge', busy: storage.loading, destructive: true, disabled: !anySelected }),
            button('Purge all', 'delete_forever', () => purgeStorage(true), { id: 'systemAdminStoragePurgeAll', busy: storage.loading, destructive: true })
        ]),
        rows.length ? m('div', { class: 'overflow-x-auto' }, m('table', { id: 'systemAdminStorageTable', class: 'w-full text-xs' }, [
            m('thead', m('tr', { class: 'text-left text-gray-500 dark:text-gray-400 border-b border-gray-200 dark:border-gray-700' }, [
                m('th', { class: 'py-1 pr-2 w-6' }, ''),
                m('th', { class: 'py-1 pr-2' }, 'Category'),
                m('th', { class: 'py-1 pr-2 text-right' }, 'Records'),
                m('th', { class: 'py-1 pr-2 text-right' }, 'Table size'),
                m('th', { class: 'py-1 pr-2' }, 'After a purge')
            ])),
            m('tbody', rows.map(r => m('tr', { key: r.id, 'data-storage-id': r.id, class: 'border-b border-gray-100 dark:border-gray-800 align-top' }, [
                m('td', { class: 'py-1 pr-2' }, r.purgeable ? m('input', {
                    type: 'checkbox', id: 'systemAdminStorageSel-' + r.id, checked: !!storage.selected[r.id],
                    onchange: e => { storage.selected[r.id] = e.target.checked; }
                }) : null),
                m('td', { class: 'py-1 pr-2' }, [
                    m('div', { class: 'font-medium text-gray-800 dark:text-gray-200' }, r.label),
                    m('div', { class: 'font-mono text-gray-500 dark:text-gray-400' }, r.models),
                    multiOrg && r.orgs.length > 1 ? m('div', { class: 'text-gray-500 dark:text-gray-400' },
                        r.orgs.filter(o => o.count > 0).map(o => o.path + ': ' + o.count).join(' · ') || 'none in any organization') : null
                ]),
                m('td', { class: 'py-1 pr-2 text-right', 'data-storage-total': String(r.total) }, String(r.total)),
                m('td', { class: 'py-1 pr-2 text-right whitespace-nowrap' }, formatBytes(r.tableBytes)),
                m('td', { class: 'py-1 pr-2 ' + (r.danger ? 'text-red-700 dark:text-red-400' : 'text-gray-600 dark:text-gray-400') }, r.note)
            ])))
        ])) : null,
        errorBox(storage.error),
        res ? successBox('Purged ' + res.total + ' record' + (res.total === 1 ? '' : 's') + ': '
            + (res.categories || []).map(c => ((STORAGE_CATEGORIES[c.id] || { label: c.id }).label) + ' ' + c.total).join(', ') + '.') : null
    ]);
}

function auditConsoleControl() {
    let s = auditConsole.state;
    if (!s && !auditConsole.error) return null;
    let canChange = !!(s && s.canChange);
    return m('div', { id: 'systemAdminAuditConsole', class: 'p-2 rounded border border-gray-200 dark:border-gray-700 space-y-1' }, [
        s ? m('label', {
            class: 'flex items-center gap-2 text-sm text-gray-700 dark:text-gray-300 ' + (canChange ? 'cursor-pointer' : 'opacity-60 cursor-not-allowed'),
            title: canChange ? '' : 'Only administrators of the /System organization can change this server-wide setting'
        }, [
            m('input', {
                type: 'checkbox', id: 'systemAdminAuditConsoleToggle', checked: !!s.enabled,
                disabled: !canChange || auditConsole.loading,
                onchange: e => toggleAuditConsole(e.target.checked)
            }),
            'Write AUDIT lines to the server log/console'
        ]) : null,
        s ? m('div', { class: 'text-xs text-gray-500 dark:text-gray-400' },
            'Audit records are still saved either way; this only silences the log lines. Applies to this server process and resets to on when it restarts.') : null,
        errorBox(auditConsole.error)
    ]);
}

/** One line per organization: which configs need (or got) a repair. Exported for tests. */
export function chatLibraryRows(result) {
    if (!result || !Array.isArray(result.organizations)) return [];
    let key = result.dryRun ? 'needsRepair' : 'repaired';
    return result.organizations.map(o => ({
        id: o.id,
        path: o.path || ('#' + o.id),
        library: o.library !== false,
        names: Array.isArray(o[key]) ? o[key] : [],
        failed: Array.isArray(o.failed) ? o.failed : []
    }));
}

function chatLibraryList(result, verb) {
    let rows = chatLibraryRows(result);
    if (!rows.length) return null;
    return m('ul', { class: 'text-xs space-y-0.5 text-gray-700 dark:text-gray-300' }, rows.map(r => m('li', { key: r.id }, [
        m('span', { class: 'font-medium' }, r.path + ': '),
        !r.library ? 'no chat library'
            : (r.names.length ? verb + ' ' + r.names.join(', ') : 'nothing to repair'),
        r.failed.length ? m('span', { class: 'text-red-600 dark:text-red-400' }, ' · failed: ' + r.failed.join(', ')) : null
    ])));
}

function chatLibrarySection() {
    let c = chatLib.check;
    let res = chatLib.result;
    return card('Chat library', 'forum', [
        m('p', { class: 'text-sm text-gray-500 dark:text-gray-400' },
            'Compares the shared chat configs in each organization\'s /Library against the shipped templates and fills settings that are missing or disabled by an old seed (for example no LLM options, or memory extraction switched on with an interval of 0). Values someone has set are never overwritten.'),
        m('div', { class: 'flex flex-wrap items-center gap-3' }, [
            button('Check chat library', 'fact_check', checkChatLibrary, { id: 'systemAdminChatLibCheck', busy: chatLib.loading }),
            button('Repair chat library', 'build', repairChatLibrary, { id: 'systemAdminChatLibRepair', busy: chatLib.loading }),
            c ? m('span', { id: 'systemAdminChatLibTotal', class: 'text-sm text-gray-700 dark:text-gray-300' },
                String(c.total) + ' config' + (c.total === 1 ? '' : 's') + ' need repair in ' + scopeLabel()) : null
        ]),
        c ? chatLibraryList(c, 'needs repair:') : null,
        errorBox(chatLib.error),
        res ? successBox('Repaired ' + res.total + ' config' + (res.total === 1 ? '' : 's') + (res.failed ? ', ' + res.failed + ' failed' : '') + '.') : null,
        res ? chatLibraryList(res, 'repaired:') : null
    ]);
}

function promptLibrarySection() {
    let sum = promptSeedSummary(promptSeed.result);
    return card('Prompt library', 'library_add', [
        m('p', { class: 'text-sm text-gray-500 dark:text-gray-400' },
            'Adds any shipped prompt config or prompt template missing from the shared /Library of ' + scopeLabel()
            + '. Entries that already exist are left as they are.'),
        m('div', { class: 'flex flex-wrap items-center gap-3' }, [
            button('Load default prompts', 'library_add', seedPromptLibrary, { id: 'systemAdminPromptSeed', busy: promptSeed.running })
        ]),
        errorBox(promptSeed.error),
        sum ? m('div', { id: 'systemAdminPromptSeedResult', 'data-seed-status': promptSeed.result.status || 'unknown' }, [
            sum.ok ? successBox(sum.text) : errorBox(sum.text),
            sum.created.length ? m('div', { class: 'text-xs text-gray-600 dark:text-gray-300 mt-1', 'data-seed-created': '1' }, 'Added: ' + sum.created.join(', ')) : null,
            sum.failed.length ? m('div', { class: 'text-xs text-red-600 dark:text-red-400 mt-1', 'data-seed-failed': '1' }, 'Failed: ' + sum.failed.join(', ')) : null,
            sum.organizations.length ? m('ul', { class: 'text-xs text-gray-600 dark:text-gray-300 mt-1 list-disc pl-5', 'data-seed-orgs': '1' },
                sum.organizations.map(function (t) { return m('li', t); })) : null
        ]) : null
    ]);
}

function select(id, value, options, onchange) {
    return m('select', {
        id: id,
        class: 'px-2 py-1 rounded border border-gray-300 dark:border-gray-600 bg-white dark:bg-gray-800 text-sm',
        value: value,
        onchange: e => onchange(e.target.value)
    }, options.map(o => m('option', { value: o, key: o || '_any' }, o || 'Any')));
}

function input(id, type, value, placeholder, oninput, extra) {
    return m('input', Object.assign({
        id: id,
        type: type,
        class: 'px-2 py-1 rounded border border-gray-300 dark:border-gray-600 bg-white dark:bg-gray-800 text-sm',
        placeholder: placeholder,
        value: value,
        oninput: e => oninput(e.target.value)
    }, extra || {}));
}

function auditFilters() {
    let f = audit.filter;
    return m('form', {
        class: 'grid grid-cols-1 md:grid-cols-3 gap-2 items-end',
        onsubmit: e => { e.preventDefault(); searchAudit(true); }
    }, [
        m('label', { class: 'text-xs text-gray-600 dark:text-gray-400 md:col-span-3' }, ['Text (description or message)',
            input('systemAdminAuditText', 'text', f.text, 'contains…', v => { f.text = v; }, { class: 'w-full px-2 py-1 rounded border border-gray-300 dark:border-gray-600 bg-white dark:bg-gray-800 text-sm' })]),
        m('label', { class: 'text-xs text-gray-600 dark:text-gray-400 flex flex-col' }, ['Action', select('systemAdminAuditAction', f.action, ACTIONS, v => { f.action = v; })]),
        m('label', { class: 'text-xs text-gray-600 dark:text-gray-400 flex flex-col' }, ['Response', select('systemAdminAuditResponse', f.response, RESPONSES, v => { f.response = v; })]),
        m('label', { class: 'text-xs text-gray-600 dark:text-gray-400 flex flex-col' }, ['Resource type',
            input('systemAdminAuditResourceType', 'text', f.resourceType, 'e.g. data.data', v => { f.resourceType = v; })]),
        m('label', { class: 'text-xs text-gray-600 dark:text-gray-400 flex flex-col' }, ['From', input('systemAdminAuditSince', 'date', f.since, '', v => { f.since = v; })]),
        m('label', { class: 'text-xs text-gray-600 dark:text-gray-400 flex flex-col' }, ['To', input('systemAdminAuditUntil', 'date', f.until, '', v => { f.until = v; })]),
        m('div', { class: 'flex gap-2 items-center' }, [
            m('button', { id: 'systemAdminAuditSearch', type: 'submit', class: 'inline-flex items-center gap-2 px-3 py-2 rounded text-sm font-medium bg-blue-600 text-white hover:bg-blue-700', disabled: audit.searching }, [
                m('span', { class: 'material-symbols-outlined' + (audit.searching ? ' animate-spin' : ''), style: 'font-size:18px' }, audit.searching ? 'progress_activity' : 'search'),
                'Search'
            ]),
            select('systemAdminAuditPageSize', String(audit.pageSize), PAGE_SIZES.map(String), v => { audit.pageSize = parseInt(v, 10); })
        ])
    ]);
}

function responseChip(resp) {
    let r = String(resp || '').toUpperCase();
    let cls = r === 'PERMIT' || r === 'VALID' ? 'bg-green-100 dark:bg-green-900 text-green-800 dark:text-green-200'
        : (r === 'DENY' || r === 'INVALID' ? 'bg-red-100 dark:bg-red-900 text-red-800 dark:text-red-200'
            : 'bg-gray-100 dark:bg-gray-700 text-gray-700 dark:text-gray-300');
    return m('span', { class: 'text-xs px-1.5 py-0.5 rounded font-mono ' + cls }, r);
}

function auditResults() {
    if (audit.searchError) return errorBox(audit.searchError);
    if (!audit.results) return null;
    if (!audit.results.length) {
        return m('div', { id: 'systemAdminAuditEmpty', class: 'text-sm text-gray-500 dark:text-gray-400 py-2' }, 'No audit records match.');
    }
    let from = audit.startRecord + 1;
    let to = audit.startRecord + audit.results.length;
    let hasPrev = audit.startRecord > 0;
    let hasNext = to < audit.totalCount;
    return m('div', { class: 'space-y-2' }, [
        m('div', { class: 'flex items-center justify-between text-xs text-gray-600 dark:text-gray-400' }, [
            m('span', { id: 'systemAdminAuditRange' }, 'Showing ' + from + '–' + to + ' of ' + audit.totalCount),
            m('div', { class: 'flex gap-1' }, [
                m('button', { id: 'systemAdminAuditPrev', class: 'px-2 py-1 rounded border border-gray-300 dark:border-gray-600 disabled:opacity-40', disabled: !hasPrev || audit.searching,
                    onclick: () => { audit.startRecord = Math.max(0, audit.startRecord - audit.pageSize); searchAudit(false); } }, 'Prev'),
                m('button', { id: 'systemAdminAuditNext', class: 'px-2 py-1 rounded border border-gray-300 dark:border-gray-600 disabled:opacity-40', disabled: !hasNext || audit.searching,
                    onclick: () => { audit.startRecord = audit.startRecord + audit.pageSize; searchAudit(false); } }, 'Next')
            ])
        ]),
        m('div', { class: 'overflow-x-auto' }, m('table', { id: 'systemAdminAuditTable', class: 'w-full text-xs' }, [
            m('thead', m('tr', { class: 'text-left text-gray-500 dark:text-gray-400 border-b border-gray-200 dark:border-gray-700' }, [
                m('th', { class: 'py-1 pr-2' }, 'When'),
                m('th', { class: 'py-1 pr-2' }, 'Response'),
                m('th', { class: 'py-1 pr-2' }, 'Action'),
                m('th', { class: 'py-1 pr-2' }, 'Resource'),
                m('th', { class: 'py-1 pr-2' }, 'Summary')
            ])),
            m('tbody', audit.results.map(r => m('tr', {
                key: r.objectId,
                class: 'border-b border-gray-100 dark:border-gray-800 hover:bg-gray-50 dark:hover:bg-gray-800 cursor-pointer',
                'data-object-id': r.objectId,
                onclick: () => openAuditDetail(r.objectId)
            }, [
                m('td', { class: 'py-1 pr-2 whitespace-nowrap' }, formatDate(r.createdDate)),
                m('td', { class: 'py-1 pr-2' }, responseChip(r.response)),
                m('td', { class: 'py-1 pr-2 font-mono' }, String(r.action || '').toUpperCase()),
                m('td', { class: 'py-1 pr-2 font-mono' }, r.resourceType || ''),
                m('td', { class: 'py-1 pr-2 break-words' }, [
                    m('div', r.description || ''),
                    r.message ? m('div', { class: 'text-gray-500 dark:text-gray-400' }, r.message) : null
                ])
            ])))
        ]))
    ]);
}

function refRow(label, ref) {
    if (!ref) return m('div', { class: 'text-sm' }, [m('span', { class: 'text-gray-500 dark:text-gray-400' }, label + ': '), m('span', '—')]);
    let text = (ref.schema || '') + ' #' + ref.id + (ref.name ? ' "' + ref.name + '"' : '') + (ref.found === false ? ' (no longer exists)' : '');
    return m('div', { class: 'text-sm' }, [m('span', { class: 'text-gray-500 dark:text-gray-400' }, label + ': '), m('span', { class: 'font-mono' }, text)]);
}

function kv(label, value) {
    return m('div', { class: 'text-sm' }, [m('span', { class: 'text-gray-500 dark:text-gray-400' }, label + ': '), m('span', value == null ? '—' : String(value))]);
}

/** Render the GET /audit/{id} body. Exported for tests. */
export function renderAuditDetail(d) {
    let a = (d && d.audit) ? d.audit : {};
    return m('div', { class: 'space-y-1' }, [
        kv('Object id', a.objectId),
        kv('When', formatDate(a.createdDate)),
        kv('Organization', d.organizationPath),
        m('div', { class: 'text-sm' }, [m('span', { class: 'text-gray-500 dark:text-gray-400' }, 'Response: '), responseChip(a.response)]),
        kv('Action', String(a.action || '').toUpperCase()),
        refRow('Context user', d.contextUser),
        refRow('Subject', d.subject),
        refRow('Resource', d.resource),
        kv('Description', a.description),
        kv('Message', a.message),
        a.query ? m('div', { class: 'text-sm' }, [
            m('div', { class: 'text-gray-500 dark:text-gray-400' }, 'Query:'),
            m('pre', { class: 'text-xs whitespace-pre-wrap break-words p-2 rounded bg-gray-100 dark:bg-gray-800 max-h-64 overflow-auto' }, a.query)
        ]) : null,
        kv('Expires', formatDate(a.expiryDate))
    ]);
}

function auditSection() {
    let c = audit.count;
    return card('Audit', 'policy', [
        m('p', { class: 'text-sm text-gray-500 dark:text-gray-400' },
            'Every authorization decision is journaled as an audit record. Search and inspect them here, trim the journal to a retention window, or purge it. Trim and purge are themselves journaled.'),
        auditConsoleControl(),
        m('div', { class: 'flex flex-wrap items-center gap-3' }, [
            button('Count records', 'refresh', loadAuditCount, { id: 'systemAdminAuditCount', busy: audit.countLoading }),
            c ? m('span', { id: 'systemAdminAuditTotal', class: 'text-sm text-gray-700 dark:text-gray-300' },
                String(c.total) + ' audit record' + (c.total === 1 ? '' : 's') + ' in ' + scopeLabel()) : null
        ]),
        perOrgTable(c),
        errorBox(audit.error),
        audit.result ? successBox((audit.result.days ? 'Trimmed ' : 'Purged ') + audit.result.total + ' audit record' + (audit.result.total === 1 ? '' : 's')
            + (audit.result.days ? ' older than ' + audit.result.days + ' day' + (audit.result.days === 1 ? '' : 's') : '') + '.') : null,
        audit.result ? perOrgTable(audit.result) : null,

        m('h3', { class: 'text-sm font-semibold text-gray-700 dark:text-gray-300 pt-2' }, 'Search'),
        auditFilters(),
        auditResults(),

        m('h3', { class: 'text-sm font-semibold text-gray-700 dark:text-gray-300 pt-2' }, 'Retention'),
        m('div', { class: 'flex flex-wrap items-center gap-3' }, [
            m('label', { class: 'flex items-center gap-2 text-sm text-gray-700 dark:text-gray-300' }, [
                'Keep the last',
                input('systemAdminAuditTrimDays', 'number', audit.trimDays, '', v => { audit.trimDays = v; }, { min: 1, step: 1, class: 'w-20 px-2 py-1 rounded border border-gray-300 dark:border-gray-600 bg-white dark:bg-gray-800 text-sm' }),
                'days'
            ]),
            button('Trim older records', 'content_cut', trimAudit, { id: 'systemAdminAuditTrim', busy: audit.working, destructive: true }),
            button('Purge all', 'delete_forever', purgeAudit, { id: 'systemAdminAuditPurge', busy: audit.working, destructive: true })
        ])
    ]);
}

export const systemAdminView = {
    oninit: function () {
        scope = null;
        loadScope();
        loadAuditConsole();
    },
    view: function () {
        if (!isAdmin()) {
            return m('div', { class: 'max-w-4xl mx-auto p-6' }, [
                m('div', {
                    class: 'p-4 rounded-lg bg-amber-50 dark:bg-amber-900/30 border border-amber-200 dark:border-amber-800 text-amber-800 dark:text-amber-200 text-sm'
                }, 'Admin requires an administrator role.')
            ]);
        }
        return m('div', { class: 'max-w-4xl mx-auto p-6 space-y-6' }, [
            m('div', [
                m('h1', { class: 'text-2xl font-bold text-gray-800 dark:text-white' }, 'Admin'),
                m('p', { class: 'text-sm text-gray-500 dark:text-gray-400 mt-1' }, 'Administrative maintenance commands for this deployment.')
            ]),
            errorBox(scopeError),
            scope ? scopeControl() : (scopeError ? null : m('div', { class: 'text-sm text-gray-500 dark:text-gray-400' }, 'Loading scope…')),
            scope ? thumbnailSection() : null,
            scope ? storageSection() : null,
            scope ? chatLibrarySection() : null,
            scope ? promptLibrarySection() : null,
            scope ? auditSection() : null
        ]);
    }
};

export default systemAdminView;
