import m from 'mithril';
import { am7model } from '../core/model.js';
import { am7view } from '../core/view.js';
import { am7client } from '../core/am7client.js';
import { page } from '../core/pageClient.js';
import { am7decorator } from '../components/decorator.js';
import { newPaginationControl } from '../components/pagination.js';
import { PAGE_SIZES, getListPageSize, setListPageSize } from '../components/listPageSize.js';
import { panel } from '../components/panel.js';
import { FullCanvasViewer, GridPreview, renderContent, injectCSS as ivCSS } from '../components/imageViewer.js';
// openSystemLibrary depends on these — the original Ux7 port relied on the
// IIFE global pattern (`typeof LLMConnector !== 'undefined'`) which always
// evaluates false in ESM scope, so the system button silently fell through
// to "System library not initialized" instead of auto-loading the library.
import { LLMConnector } from '../chat/LLMConnector.js';
import { ChatSetupWizard } from '../chat/ChatSetupWizard.js';
import { exportGroup, checkGroupExport, downloadGroupExport } from '../workflows/groupExport.js';
import { memberCloud } from '../workflows/memberCloud.js';
import { contentOps, contentIndexList } from '../workflows/contentIndex.js';
import { resetStatusCache } from '../components/contentIndexStatus.js';
// Issue 1: PictureBook/ChapBook books (olio.pb.book) can be invalid/orphaned and are not
// deletable through the generic delete path — route them through the dedicated reset endpoint,
// which handles complete + incomplete books (including olio-principal-owned rows) and returns a
// concrete { reset, reason } outcome so the list can surface the real reason on failure.
import { resetPictureBook } from '../workflows/sceneExtractor.js';
// breadcrumb is now a component in navigation.js (Ux7 pattern), not inline

// ---------------------------------------------------------------------------
//  Module-level: track the route that was active BEFORE a hash navigation so
//  list.js can detect when the list remounts after a /new/ or /pnew/ route and
//  bust the am7client search cache (Issue 4).
//
//  NOTE: use event.oldURL (the full URL before the hash change) rather than
//  m.route.get(), because the router's hashchange listener fires first and
//  calls m.route.set() which synchronously updates m.route.get() to the NEW
//  route before our listener runs.
// ---------------------------------------------------------------------------
let _preNavRoute = null;
if (typeof window !== 'undefined') {
    window.addEventListener('hashchange', function (e) {
        if (e && e.oldURL) {
            let idx = e.oldURL.indexOf('#!');
            if (idx > -1) {
                // Strip '#!' prefix: e.oldURL.slice(idx+2) gives '/new/data.note/OID'
                // which matches the format returned by m.route.get()
                _preNavRoute = e.oldURL.slice(idx + 2);
            }
        } else {
            // Fallback: m.route.get() may already be the new route at this point
            _preNavRoute = m.route.get();
        }
    });
}

// ---------------------------------------------------------------------------
//  Module-level: the route that was showing when the user clicked the Favorites
//  toolbar button, keyed by base list type, so a second click can return to it.
//  Module scope because entering Favorites is a route change (m.route.set with a
//  fresh key), which remounts the list and discards per-instance state.
// ---------------------------------------------------------------------------
const _preFavoritesRoute = {};

// ---------------------------------------------------------------------------
//  newListControl  --  factory that returns a list-page controller + view
//  Pure controller: state, navigation, selection, toolbar, keyboard.
//  ALL rendering delegated to decorator.js via getListController().
// ---------------------------------------------------------------------------

function newListControl() {

    const listPage = {};

    // --- State variables (Ux7 lean set) ---

    let listType;
    let baseListType;
    let listContainerId;
    let containerMode = false;
    let gridMode = 0;           // 0=table, 1=small grid, 2=large grid
    let carousel = false;       // separate boolean (Ux7 pattern)
    let fullMode = false;
    let maxMode = false;
    let info = true;
    // showBreadcrumb removed — breadcrumb is now in navigation.js (Ux7 pattern)
    let modType;
    let navigateByParent = false;
    let systemList = false;
    let lastRouteKey = null;
    let navContainerId = null;
    let navFilter = null;
    let pickerMode = false;
    let pickerHandler = null;
    let pickerCancel = null;
    let embeddedMode = false;
    let embeddedController = null;
    let wentBack = false;
    let defaultRecordCount = getListPageSize(); // table rows per page — the toolbar page-size select (am7.listPageSize)
    let defaultIconRecordCount = 40;

    // Picker overlay state (consolidated)
    let pickerType = null;
    let pickerContainerId = null;
    let pickerUserContainerId = null;
    let pickerHomeContainerId = null;
    let pickerLibraryContainerId = null;
    let pickerFavoritesContainerId = null;
    let pickerActiveSource = 'home';
    // When true, picker is browsing auth.group folders so user can navigate into a sibling
    // group; reverts to pickerType when the user clicks into a folder.
    let pickerGroupNavMode = false;

    // Issue 12 — type picker popover state
    let showTypePicker = false;
    let typePickerClickHandler = null;
    let typePickerAnchorRect = null;

    // Issue 4 — track previous route to detect return from /new/ or /pnew/
    let prevRoute = null;

    // Issue 1 — guard against re-entrant navigateUp calls in picker mode
    let navigatingUp = false;
    const olioTypePickerItems = [
        { type: 'olio.world',      icon: 'globe',        label: 'World' },
        { type: 'olio.charPerson', icon: 'face',         label: 'Character' },
        { type: 'olio.event',      icon: 'event',        label: 'Event' },
        { type: 'olio.realm',      icon: 'map',          label: 'Realm' },
        { type: 'data.note',       icon: 'note',         label: 'Note' },
        { type: 'data.data',       icon: 'data_object',  label: 'Data' }
    ];

    // Breadcrumb is in navigation.js (Ux7 pattern)

    // Tagging batch state
    let taggingInProgress = false;

    // Group export (KI-17) state — lazily checked per (type, groupObjectId), cached until that changes.
    let exportInProgress = false;
    let exportStatusKey = null;
    let exportStatusContainer = null;
    let exportStatusChecking = false;

    // Grid/gallery mode state
    let gridSelectedIdx = 0;
    let gridFullView = false;

    let dnd;
    let pagination = newPaginationControl();

    // ------------------------------------------------------------------
    //  Helpers
    // ------------------------------------------------------------------

    function textField(sClass, id, plc, fKeyHandler) {
        return m('input', { placeholder: plc, onkeydown: fKeyHandler, id: id, type: 'text', class: sClass });
    }

    function getType(o) {
        return o[am7model.jsonModelKey] || listType;
    }

    function getSelected() {
        let pg = pagination.pages();
        let results = pg.pageResults[pg.currentPage];
        if (!results) return [];
        return results.filter(function (v) {
            return pg.pageState[v.objectId] && pg.pageState[v.objectId].checked;
        });
    }

    function getSelectedIndices() {
        let pg = pagination.pages();
        let results = pg.pageResults[pg.currentPage];
        if (!results) return [];
        let sel = [];
        Object.keys(pg.pageState).forEach(function (k) {
            if (pg.pageState[k].checked) {
                let idx = results.findIndex(function (v) { return v.objectId === k; });
                if (idx > -1) sel.push(idx);
            }
        });
        return sel;
    }

    function selectResult(o) {
        let state = pagination.state(o);
        state.checked = !state.checked;
        m.redraw();
    }

    // Context menu — Open calls openItem (not navigateDown)
    function showListContextMenu(e, item) {
        let cm = page.components.contextMenu;
        if (!cm) return;
        cm.show(e, [
            { label: 'Open', icon: 'open_in_new', action: function () { openItem(item); } },
            { label: 'Edit', icon: 'edit', action: function () { editItem(item); } },
            { divider: true },
            { label: 'Delete', icon: 'delete', action: function () {
                selectResult(item);
                deleteSelected();
            }}
        ]);
    }

    // ------------------------------------------------------------------
    //  CRUD actions
    // ------------------------------------------------------------------

    function addNew() {
        let pg = pagination.pages();
        if (embeddedMode && embeddedController && embeddedController.addNew) {
            embeddedController.addNew(pg.resultType, pg.containerId);
        } else {
            let path = '/' + (m.route.get().match(/plist/) ? 'pnew' : 'new') + '/' + pg.resultType;
            if (pg.containerId) path += '/' + pg.containerId;
            m.route.set(path, { key: Date.now() });
        }
    }

    function editItem(o) {
        if (!o) { console.error('editItem: invalid object'); return; }
        if (embeddedMode && embeddedController && embeddedController.editItem) {
            embeddedController.editItem(o);
        } else {
            m.route.set('/view/' + getType(o) + '/' + o.objectId);
        }
    }

    function editSelected() {
        let idx = getSelectedIndices();
        if (idx.length) {
            let pg = pagination.pages();
            editItem(pg.pageResults[pg.currentPage][idx[0]]);
        }
    }

    async function deleteSelected() {
        let contType = pagination.pages().containerType;
        let subType = pagination.pages().containerSubType;
        let bBucket = subType && subType.match(/^(bucket|account|person)$/gi);
        let label = bBucket ? 'Remove' : 'Delete';

        page.components.dialog.confirm(label + ' selected objects?', async function () {
            let idx = getSelectedIndices();
            if (idx.length) {
                let pg = pagination.pages();
                let aP = [];
                for (let i = 0; i < idx.length; i++) {
                    let obj = pg.pageResults[pg.currentPage][idx[i]];
                    if (bBucket) {
                        aP.push(page.member(contType, listContainerId, getType(obj), obj.objectId, false).then(function (r) {
                            if (r) page.toast('success', 'Removed member');
                            else page.toast('error', 'Failed to remove member');
                        }));
                    } else if (getType(obj) === 'olio.world') {
                        // World delete: full wipe via dedicated endpoint (cleans all sub-group data)
                        aP.push(am7client.deleteWorld(obj.objectId).then(function (r) {
                            if (r && r.deleted !== false) page.toast('success', 'World deleted');
                            else page.toast('error', 'Failed to delete world');
                        }));
                    } else if (getType(obj) === 'olio.pb.book') {
                        // Issue 1: PictureBook/ChapBook delete via the reset endpoint — the only path
                        // that removes invalid/orphaned books. Reads the concrete reason on failure
                        // instead of the generic "Failed to delete object".
                        aP.push(resetPictureBook(obj.objectId).then(function (r) {
                            if (r && r.reset) page.toast('success', 'Deleted book');
                            else page.toast('error', (r && r.reason) || 'Failed to delete book');
                        }).catch(function () {
                            page.toast('error', 'Failed to delete book');
                        }));
                    } else {
                        aP.push(page.deleteObject(getType(obj), obj.objectId).then(function (r) {
                            if (r) page.toast('success', 'Deleted object');
                            else page.toast('error', 'Failed to delete object');
                        }));
                    }
                }
                await Promise.all(aP);
                pagination.new();
                m.redraw();
            }
        });
    }

    async function applyTagsToList() {
        if (taggingInProgress) return;
        let pg = pagination.pages();
        if (!pg.containerId || !pg.container) { page.toast('error', 'No container selected'); return; }
        let groupId = pg.container.id;
        if (!groupId) { page.toast('error', 'Container does not have a valid group ID'); return; }

        let q = am7client.newQuery('data.data');
        q.field('groupId', groupId);
        q.entity.request = ['id', 'objectId', 'name', 'contentType'];
        q.range(0, 500);
        page.toast('info', 'Searching for images...');
        let qr = await page.search(q);
        if (!qr || !qr.results || !qr.results.length) { page.toast('warn', 'No data found in this group'); return; }
        let images = qr.results.filter(function (r) { return r.contentType && r.contentType.match(/^image\//i); });
        if (!images.length) { page.toast('warn', 'No images found in this group'); return; }

        taggingInProgress = true;
        m.redraw();
        page.components.dialog.batchProgress('Tag Images', images, async function (img) {
            return await page.applyImageTags(img.objectId);
        }, function () {
            taggingInProgress = false;
            m.redraw();
        });
    }

    // ------------------------------------------------------------------
    //  Carousel (ported from Ux7)
    // ------------------------------------------------------------------

    function openItem(o) {
        if (!o) return;
        /// Only auth.group is a real navigable folder. Many leaf types
        /// (data.note, etc.) inherit data.directory just for the groupId
        /// field — am7model.isGroup() returns true for them, but routing
        /// /list/<type>/<leafObjectId> produces a 404 because the breadcrumb
        /// and pagination treat the container as auth.group.
        let objType = o[am7model.jsonModelKey] || baseListType;
        if (objType === 'auth.group') {
            navigateDown(o);
            return;
        }
        // Data items: open in gallery/full view against the full result set
        // so the viewer's index aligns across pages.
        let results = pagination.allResults();
        let idx = results.findIndex(function (v) { return v.objectId === o.objectId; });
        if (idx < 0) {
            let pg = pagination.pages();
            let pr = pg.pageResults[pg.currentPage];
            if (!pr) return;
            let pIdx = pr.findIndex(function (v) { return v.objectId === o.objectId; });
            if (pIdx < 0) return;
            idx = pIdx;
        }
        gridSelectedIdx = idx;
        gridMode = 1;
        gridFullView = true;
        // The gallery pages by appending (loadNextPage → allResults), so the already-loaded table
        // pages must be kept and update() must stop re-deriving the page from the route. Without
        // this, onupdate → update() (a) sees gridMode=1 → recordCount 40 ≠ the table's 10 and
        // rebuilds pagination, emptying results so the selected index clamps to 0 (the "opens the
        // first item" bug), or (b) recomputes currentPage from the route's startRecord after every
        // loadNextPage, snapping back to the table page (the "acts like end of page" bug) — which
        // GridPreview's auto-load-when-it-fits then re-triggers forever (the refresh loop).
        pagination.setInfiniteScroll(true);
        // The table's row selection has no representation in the grid, so clear it — otherwise the
        // toolbar's Open/Edit/Delete stay active on a hidden selection after the viewer closes.
        // (toggleGrid gets this for free via pagination.new(); openItem keeps the loaded pages.)
        let ps = pagination.pages().pageState;
        Object.keys(ps).forEach(function (k) { ps[k].checked = false; });
        m.redraw();
    }

    function openSelected() {
        if (page.components.pdf) page.components.pdf.clear();
        let idx = getSelectedIndices();
        if (idx.length) {
            let pg = pagination.pages();
            let pr = pg.pageResults[pg.currentPage];
            if (pr && pr[idx[0]]) {
                openItem(pr[idx[0]]);
            }
        }
    }

    function closeSelected() {
        carousel = false;
        pagination.pages().currentItem = undefined;
        m.redraw();
    }

    function toggleCarousel() {
        carousel = !carousel;
        if (!carousel) pagination.pages().currentItem = undefined;
        m.redraw();
    }

    function toggleCarouselFull(bForce) {
        if (typeof bForce === 'boolean') {
            fullMode = bForce;
        } else {
            fullMode = !fullMode;
            if (embeddedController && embeddedController.toggleFullMode) {
                embeddedController.toggleFullMode();
            } else {
                m.redraw();
            }
        }
    }

    function toggleCarouselMax() {
        maxMode = !maxMode;
        m.redraw();
    }

    function moveCarouselTo(i) {
        let pg = pagination.pages();
        wentBack = false;
        pg.currentItem = i;
        m.redraw();
    }

    function moveCarousel(delta) {
        let pg = pagination.pages();
        let pr = pg.pageResults[pg.currentPage];
        if (page.components.pdf) page.components.pdf.clear();
        wentBack = false;

        let idx = (pg.currentItem || 0) + delta;
        if (pr && idx >= pr.length) {
            if (pg.currentPage < pg.pageCount) {
                pagination.next(embeddedMode || pickerMode);
            }
        } else if (idx < 0) {
            if (pg.currentPage > 1) {
                wentBack = true;
                pagination.prev(embeddedMode || pickerMode);
            }
        } else {
            pg.currentItem = idx;
            m.redraw();
        }
    }

    function getCurrentResults() {
        let pg = pagination.pages();
        let pr = pg.pageResults[pg.currentPage];
        if (pr) {
            if (wentBack) {
                pg.currentItem = pr.length - 1;
                wentBack = false;
            }
            if (pg.currentItem < 0 && pr.length) pg.currentItem = 0;
        }
        return pr;
    }

    // ------------------------------------------------------------------
    //  Navigation (ported from Ux7 — FULL implementation)
    // ------------------------------------------------------------------

    async function navigateToPathId(grp) {
        let ltype = baseListType;
        if (embeddedMode || pickerMode) {
            let byParent = am7model.isParent(modType) && listType !== 'auth.group';
            navContainerId = grp.objectId;
            if (byParent) navigateByParent = true;
            if (pickerMode) {
                // Entering a group via path navigation → show pickerType items in the new container.
                // Reset pagination FIRST: update() early-returns for an already-counted picker list
                // (it guards against re-query on every redraw at the top of update()), so without a
                // pagination.new() here the new container's items never load and the previous
                // container's list stays on screen. This is the path-search ("~/Data/Poems" + Enter)
                // sub-group bug — doFilter → openPath → navigateToPathId did not re-query.
                pickerGroupNavMode = false;
                containerMode = false;
                listContainerId = grp.objectId;
                pagination.pages().container = null;
                pagination.new();
                let fakeVnode = { attrs: { type: pickerType, objectId: grp.objectId } };
                initParams(fakeVnode);
                update(fakeVnode);
            } else {
                pagination.new();
                m.redraw();
            }
        } else {
            m.route.set('/list/' + (containerMode ? baseListType : ltype) + '/' + grp.objectId, { key: Date.now() });
        }
    }

    // In-place nav helper for picker/embedded/container modes
    function navInPlace(objectId, resetParent) {
        navContainerId = objectId;
        if (resetParent) navigateByParent = false;
        pagination.pages().container = null;
        pagination.new();
        if (pickerMode) {
            // Picker lifecycle hooks don't fire automatically — call update() explicitly.
            // In group-browse mode (pickerGroupNavMode) show auth.group so user can pick a folder;
            // otherwise show the original picker type items.
            listContainerId = objectId;
            let useType = pickerGroupNavMode ? 'auth.group' : pickerType;
            let fakeVnode = { attrs: { type: useType, objectId: objectId } };
            initParams(fakeVnode);
            update(fakeVnode);
        } else {
            // breadcrumb updates via navigation component
            m.redraw();
        }
    }

    // Route-based nav for normal mode (Ux7 pattern)
    function navByRoute(objectId, bParent) {
        let ltype = containerMode ? baseListType : (modType ? modType.type || listType : listType);
        // breadcrumb clears via navigation component
        m.route.set('/' + (bParent ? 'plist' : 'list') + '/' + ltype + '/' + objectId, { key: Date.now() });
    }

    function navigateUp() {
        let pg = pagination.pages();
        let type = listType;
        if (modType) type = modType.type || type;

        // The container is populated by pagination's async fetch; a back-click that
        // races that fetch (or a not-yet-resolved route) leaves it null. Rather than
        // no-op (which blanks the list/breadcrumb), resolve the container from the
        // current route objectId (normal mode) or from listContainerId (picker mode),
        // then re-run the navigation in the callback.
        //
        // Picker recovery: in picker mode the container may be absent (pagination's async
        // load hasn't settled yet, or it FAILED and pagination set pg.container = false at
        // pagination.js:375), or present-but-pathless (defensive: a container type whose
        // minimal by-id GET does not project `path`). In either case the group-contained
        // picker branch below (gated on pg.container.path) can't run. Re-fetch the container
        // by its picker id via getFull (planMost, always includes `path`) once, then re-run.
        //
        // NOTE: this is NOT the cause of the ChapBook "Add Poems" data.note/data.data picker
        // flow. There the container is an auth.group, whose model declares `path` in its
        // default query fields (auth/groupModel.json: "query":["type","path","organizationId"]),
        // so the ordinary am7client.get returns a path-bearing container and the group-contained
        // branch below already handles UP/DOWN nav — verified live against the test backend.
        // This block matters only for the container-absent/load-failure race and any picker
        // type whose minimal GET omits `path`. It also fixes a real latent bug in the prior
        // form of this branch: it called am7client.getFull(type, oid, callback) with a 3rd
        // callback arg, but getFull is 2-arg/promise-only (am7client.js:492) and silently drops
        // it, so the recovery callback never fired. Use .then() like every other getFull caller.
        if (pickerMode && (!pg.container || !pg.container.path)) {
            // In picker mode, m.route.param('objectId') is the HOST object's id, not the
            // picker's container. Use listContainerId (set by openForPicker) instead.
            if (navigatingUp) return;
            let oid = listContainerId;
            if (!oid) return;
            navigatingUp = true;
            am7client.getFull('auth.group', oid).then(function (c) {
                navigatingUp = false;
                if (c != null && c.path) {
                    pagination.pages().container = c;
                    // Re-run: pg.container now has `path`, so the group-contained picker branch
                    // takes over (navInPlace → update → pagination.update, which repaints the picker).
                    navigateUp();
                } else {
                    // getFull returned no path — stop rather than loop (re-entry would re-fetch forever).
                    console.error('navigateUp: picker container ' + oid + ' has no path even via getFull');
                }
            });
            return;
        }
        if (!pg.container) {
            let objectId = m.route.param('objectId');
            if (!objectId || objectId === 'null' || objectId === 'undefined') return;
            let contType = (type === 'auth.group') ? 'auth.group' : type;
            am7client.get(contType, objectId, function (c) {
                if (c != null) {
                    pagination.pages().container = c;
                    navigateUp();
                }
            });
            return;
        }

        if (type === 'auth.group') {
            let path = pg.container.path;
            if (!path) return;
            let parentPath = path.substring(0, path.lastIndexOf('/'));
            if (!parentPath) return;
            page.navigateToPath(type, modType, parentPath).then(function (id) {
                if (!id) return;
                if (embeddedMode || pickerMode || containerMode) navInPlace(id);
                else navByRoute(id);
            });
        } else if (am7model.isParent(modType) && navigateByParent) {
            let objectId = m.route.param('objectId');
            let useType = modType.type || listType;
            let q = am7view.viewQuery(am7model.newInstance(useType));
            q.field('objectId', objectId);
            am7client.search(q, function (qr) {
                let v;
                if (qr && qr.results && qr.results.length) v = qr.results[0];
                if (v != null) {
                    if (v.parentId == 0 && am7model.isGroup(modType)) {
                        page.navigateToPath(useType, modType, v.groupPath).then(function (id) {
                            if (!id) return;
                            if (embeddedMode || pickerMode || containerMode) navInPlace(id, true);
                            else navByRoute(id);
                        });
                    } else {
                        am7client.get(useType, v.parentId, function (v2) {
                            if (v2 != null) {
                                if (embeddedMode || pickerMode || containerMode) navInPlace(v2.objectId);
                                else navByRoute(v2.objectId, true);
                            }
                        });
                    }
                }
            });
        } else if ((pickerMode || embeddedMode || containerMode) && pg.container && pg.container.path) {
            // Group-contained type (e.g. data.data, olio.charPerson) in picker/embedded mode.
            // pg.container is the auth.group holding the listed records; navigate to its parent group
            // so the user can drill into sibling groups.
            let path = pg.container.path;
            let parentPath = path.substring(0, path.lastIndexOf('/'));
            if (!parentPath) return;
            page.navigateToPath('auth.group', am7model.getModel('auth.group'), parentPath).then(function (id) {
                if (!id) return;
                // In picker mode, switch to auth.group view so user can see sibling folders
                if (pickerMode) pickerGroupNavMode = true;
                navInPlace(id);
            });
        } else {
            console.error('navigateUp: unhandled type ' + type);
        }
    }

    function navigateDown(sel) {
        let idx = getSelectedIndices();
        let type = listType;
        if (modType) type = modType.type || type;
        let byParent = am7model.isParent(modType) && type !== 'auth.group';

        if (sel && !sel[am7model.jsonModelKey]) sel = null;
        if (!sel && !idx.length) return;

        let pg = pagination.pages();
        let obj = sel || pg.pageResults[pg.currentPage][idx[0]];

        let objType = obj[am7model.jsonModelKey] || baseListType;
        let objModel = am7model.getModel(objType);
        let isGroup = objModel && (am7model.isGroup(objModel) || objType === 'auth.group');

        if (isGroup || containerMode) {
            if (embeddedMode || pickerMode || containerMode) {
                navContainerId = obj.objectId;
                if (byParent) navigateByParent = true;
                pagination.pages().container = null;
                pagination.new();
                if (pickerMode) {
                    // Clicking a folder in group-browse mode → enter it with pickerType items.
                    // Clicking a folder in normal picker mode → also enter with pickerType.
                    pickerGroupNavMode = false;
                    listContainerId = obj.objectId;
                    let fakeVnode = { attrs: { type: pickerType, objectId: obj.objectId } };
                    initParams(fakeVnode);
                    update(fakeVnode);
                } else {
                    m.redraw();
                }
            } else {
                navByRoute(obj.objectId, byParent);
            }
        } else {
            openItem(obj);
        }
    }

    // ------------------------------------------------------------------
    //  System library navigation (ported from Ux7)
    // ------------------------------------------------------------------

    async function openSystemLibrary() {
        let libTypeMap = {
            'olio.llm.chatConfig': 'chat',
            'olio.llm.promptConfig': 'prompt',
            'olio.llm.promptTemplate': 'promptTemplate',
            'system.connection': 'connection',
            'policy.policy': 'policy',
            'policy.rule': 'rule',
            'policy.pattern': 'pattern',
            'policy.fact': 'fact',
            'policy.operation': 'operation',
            'policy.function': 'function'
        };
        let libType = libTypeMap[baseListType];

        if (libType && typeof LLMConnector !== 'undefined') {
            let grp = await LLMConnector.getLibraryGroup(libType);
            if (grp) {
                // Ensure prompt templates are up to date (idempotent, admin-only)
                if (libType === 'prompt' || libType === 'promptTemplate') {
                    await LLMConnector.initPromptLibrary().catch(function () {});
                }
                navigateToPathId(grp);
                return;
            }
            if (libType === 'chat') {
                if (typeof ChatSetupWizard !== 'undefined') {
                    ChatSetupWizard.show(function () { openSystemLibrary(); });
                } else {
                    page.toast('info', 'Chat library not initialized');
                }
            } else if (libType === 'prompt' || libType === 'promptTemplate') {
                page.toast('info', 'Initializing prompt library...');
                let result = await LLMConnector.initPromptLibrary();
                if (result && result.status === 'ok') {
                    LLMConnector.resetLibraryCache();
                    grp = await LLMConnector.getLibraryGroup(libType);
                    if (grp) { navigateToPathId(grp); return; }
                }
                if (result && result.status === 'forbidden') { page.toast('warn', result.error); return; }
                page.toast('error', 'Failed to initialize prompt library');
            } else if (libType.match(/^(policy|rule|pattern|fact|operation|function)$/)) {
                page.toast('info', 'Initializing policy library...');
                let result = await LLMConnector.initPolicyLibrary();
                if (result && result.status === 'ok') {
                    LLMConnector.resetLibraryCache();
                    grp = await LLMConnector.getLibraryGroup(libType);
                    if (grp) { navigateToPathId(grp); return; }
                }
                page.toast('error', 'Failed to initialize policy library');
            }
            return;
        }
        let grp = await page.systemLibrary(baseListType);
        if (!grp) { page.toast('info', 'System library not initialized'); return; }
        navigateToPathId(grp);
    }

    async function openOlio() {
        let og = await page.findObject('auth.group', 'DATA', '/Olio/Universes');
        navigateToPathId(og);
    }

    // Picker/embedded lists navigate in place (no remount), so per-instance state is enough there.
    let preFavoritesContainerId = null;

    // Favorites toolbar button is a toggle: the first click enters ~/Favorites and remembers where the
    // list was; a click while in Favorites returns there — or, with nothing remembered (e.g. the page
    // was loaded directly on Favorites), to the type's system library, else the user's home path for
    // the type, else the home directory.
    async function openFavorites() {
        let fav = await page.favorites();
        if (!fav) { page.toast('warn', 'Favorites group not available'); return; }
        let cnt = pagination.pages().container;
        let inFavorites = (cnt && cnt.objectId === fav.objectId) || listContainerId === fav.objectId;
        let inPlace = embeddedMode || pickerMode;
        if (!inFavorites) {
            if (inPlace) preFavoritesContainerId = listContainerId;
            else _preFavoritesRoute[baseListType] = m.route.get();
            navigateToPathId(fav);
            return;
        }
        if (inPlace) {
            let back = preFavoritesContainerId;
            preFavoritesContainerId = null;
            if (back && back !== fav.objectId) { navigateToPathId({ objectId: back }); return; }
        } else {
            let back = _preFavoritesRoute[baseListType];
            delete _preFavoritesRoute[baseListType];
            if (back) {
                let qi = back.indexOf('?');
                let path = qi > -1 ? back.substring(0, qi) : back;
                let params = qi > -1 ? m.parseQueryString(back.substring(qi + 1)) : {};
                params.key = Date.now();
                m.route.set(path, params);
                return;
            }
        }
        await leaveFavoritesFallback();
    }

    async function leaveFavoritesFallback() {
        if (am7model.system && am7model.system.library && am7model.system.library[baseListType]) {
            await openSystemLibrary();
            return;
        }
        let paths = [am7view.pathForType(baseListType), am7view.pathForType('auth.group')];
        for (let p of paths) {
            if (!p) continue;
            let grp = await page.findObject('auth.group', 'DATA', p);
            if (grp) { navigateToPathId(grp); return; }
        }
        page.toast('info', 'No previous path to return to');
    }

    async function openPath(path) {
        let grp = await page.findObject('auth.group', 'DATA', path);
        if (!grp) { page.toast('error', 'Path not found: ' + path); return; }
        navigateToPathId(grp);
    }

    function openCloud() {
        let pg = pagination.pages();
        let containerId = pg.container ? pg.container.id : 0;
        memberCloud(baseListType, containerId);
    }

    // Breadcrumb is now a component in navigation.js (Ux7 pattern)
    // No inline breadcrumb code needed in list.js

    // ------------------------------------------------------------------
    //  Issue 12 — type picker popover
    // ------------------------------------------------------------------

    // Issue 12: accept optional event to capture anchor position for fixed-positioned popover.
    function toggleTypePicker(e) {
        showTypePicker = !showTypePicker;
        if (showTypePicker) {
            // Capture the click target's bounding rect so the popover can appear near it,
            // even if the trigger is inside a container with overflow:hidden.
            if (e && e.currentTarget) {
                typePickerAnchorRect = e.currentTarget.getBoundingClientRect();
            } else if (e && e.target) {
                typePickerAnchorRect = e.target.getBoundingClientRect();
            } else {
                typePickerAnchorRect = null;
            }
            typePickerClickHandler = function(e) {
                let popover = document.querySelector('.am7-type-picker-popover');
                if (!popover || !popover.contains(e.target)) {
                    showTypePicker = false;
                    typePickerAnchorRect = null;
                    document.removeEventListener('click', typePickerClickHandler);
                    typePickerClickHandler = null;
                    m.redraw();
                }
            };
            setTimeout(function() {
                document.addEventListener('click', typePickerClickHandler);
            }, 0);
        } else {
            typePickerAnchorRect = null;
            if (typePickerClickHandler) {
                document.removeEventListener('click', typePickerClickHandler);
                typePickerClickHandler = null;
            }
        }
        m.redraw();
    }

    async function switchListType(newType) {
        showTypePicker = false;
        if (typePickerClickHandler) {
            document.removeEventListener('click', typePickerClickHandler);
            typePickerClickHandler = null;
        }
        let typePath = am7view.pathForType(newType);
        if (typePath) {
            try {
                let grp = await page.makePath('auth.group', 'DATA', typePath);
                if (grp) {
                    m.route.set('/list/' + newType + '/' + (grp.objectId || grp.id), { key: Date.now() });
                    return;
                }
            } catch(e) { /* fall through to plain route */ }
        }
        m.route.set('/list/' + newType, { key: Date.now() });
        m.redraw();
    }

    // ------------------------------------------------------------------
    //  Toggles
    // ------------------------------------------------------------------

    function listSystemType() {
        systemList = !systemList;
        pagination.new();
        m.redraw();
    }

    function toggleContainer() {
        // Picker/embedded lists are NOT route-driven, so the m.route.set()/m.redraw() path below does
        // not work for them: the lifecycle onupdate that would call update() never fires, and a bare
        // m.redraw() re-renders against the just-reset (empty) pagination without ever re-querying — the
        // folder list goes blank. Toggle folder-browse mode and re-run update() in place instead.
        // initParams() promotes listType to 'auth.group' when containerMode is on (browse sibling folders)
        // and back to the picker item type when off. This is the 'group_work' sub-group nav bug.
        if (pickerMode || embeddedMode) {
            containerMode = !containerMode;
            pickerGroupNavMode = containerMode;
            let cid = listContainerId || navContainerId || pickerContainerId || pagination.pages().containerId;
            navContainerId = cid;
            pagination.pages().container = null;
            pagination.new();
            let fakeVnode = { attrs: { type: baseListType, objectId: cid } };
            initParams(fakeVnode);
            update(fakeVnode);
            m.redraw();
            return;
        }
        if (containerMode && pagination.pages().containerId) {
            let currentId = navContainerId || pagination.pages().containerId;
            containerMode = false;
            pagination.new();
            // pagination.new() already clears container cache
            m.route.set('/list/' + baseListType + '/' + currentId + '?startRecord=0&recordCount=' + defaultRecordCount, { key: Date.now() });
        } else {
            containerMode = !containerMode;
            pagination.new();
            m.redraw();
        }
    }

    function toggleInfo() {
        info = !info;
        m.redraw();
    }

    // Table page size (UAT 6): remembered, and applied from page 1 so the current position can't fall off the end.
    function changePageSize(v) {
        let n = setListPageSize(v);
        if (!n || n === defaultRecordCount) return;
        defaultRecordCount = n;
        if (embeddedMode || pickerMode) {
            pagination.new();
            pagination.update(listType, listContainerId, navigateByParent, navFilter, 0, n, systemList);
            m.redraw();
        }
        else m.route.set(pagination.url(1, n));
    }

    function pageSizeSelect() {
        let cur = parseInt(pagination.pages().recordCount, 10) || defaultRecordCount;
        let opts = PAGE_SIZES.indexOf(cur) > -1 ? PAGE_SIZES : PAGE_SIZES.concat([cur]).sort(function (a, b) { return a - b; });
        return m('select', {
            class: 'page-size-select',
            title: 'Rows per page',
            'aria-label': 'Rows per page',
            'data-testid': 'list-page-size',
            value: String(cur),
            onchange: function (e) { changePageSize(e.target.value); }
        }, opts.map(function (n) { return m('option', { value: String(n) }, n + ' / page'); }));
    }

    // Toggle grid mode: table(0) ↔ icon/gallery(1)
    function toggleGrid(bOff) {
        if (typeof bOff === 'boolean' && !bOff) gridMode = 0;
        else gridMode = gridMode > 0 ? 0 : 1;
        gridFullView = false;
        gridSelectedIdx = 0;
        let rc = (gridMode === 1) ? defaultIconRecordCount : defaultRecordCount;
        pagination.new();
        pagination.setInfiniteScroll(gridMode > 0);
        pagination.update(listType, listContainerId, navigateByParent, navFilter, 0, rc, systemList);
        m.redraw();
    }

    function checkScrollPagination() {
        // Placeholder for scroll-based pagination (Ux7 pattern)
    }

    // ------------------------------------------------------------------
    //  Filter (Ux7 pattern: text field + Enter, not live debounce)
    // ------------------------------------------------------------------

    function doFilter() {
        // Scope search to our own list control's container to avoid grabbing
        // the wrong input when picker and main list both have listFilter
        let scope = pickerMode
            ? document.querySelector('.am7-picker-overlay [id=listFilter]')
            : document.querySelector('.result-nav-outer [id=listFilter]');
        let el = scope || document.querySelector('[id=listFilter]');
        navFilter = el ? el.value : null;
        if (navFilter && !navFilter.length) navFilter = null;

        if (navFilter && (navFilter.indexOf('..') > -1 || navFilter.indexOf('~') > -1 || navFilter.indexOf('/') > -1)) {
            let npath = page.normalizePath(navFilter, pagination.pages().container);
            if (npath) {
                // The path text was a NAVIGATION command, not a name filter. Clear navFilter and the
                // input box before navigating, otherwise navigateToPathId → update() picks up navFilter
                // (update() line: listFilter = navFilter || ...) and re-queries the new container's items
                // filtered by the literal path string, matching nothing — the picker list comes up empty.
                // This is the path-search ("~/Data/Poems" + Enter) sub-group bug.
                navFilter = null;
                if (el) el.value = '';
                openPath(npath);
                return;
            }
        }

        if (embeddedMode || pickerMode) {
            // In picker/embedded mode: reset pagination and re-fetch with filter
            // If filter cleared, revert to the picker's default container
            if (!navFilter && pickerContainerId) {
                listContainerId = pickerContainerId;
            }
            pagination.new();
            pagination.setInfiniteScroll(gridMode > 0);
            let rc = (gridMode === 1) ? defaultIconRecordCount : defaultRecordCount;
            pagination.update(listType, listContainerId, navigateByParent, navFilter, 0, rc, systemList);
            m.redraw();
        } else {
            pagination.filter(navFilter, false);
        }
    }

    // ------------------------------------------------------------------
    //  Keyboard handler (ported from Ux7 navListKey)
    // ------------------------------------------------------------------

    function navListKey(e) {
        if (e.target && (e.target.tagName === 'INPUT' || e.target.tagName === 'TEXTAREA' || e.target.tagName === 'SELECT')) return;
        // In grid mode, GridPreview/FullCanvasViewer handle their own arrow keys
        // via infinite scroll — don't let page-level handler interfere
        if (gridMode > 0 || gridFullView) return;

        wentBack = false;
        switch (e.keyCode) {
            case 37: // Left
                if (!carousel || e.shiftKey) {
                    wentBack = true;
                    pagination.prev(embeddedMode || pickerMode);
                } else {
                    moveCarousel(-1);
                }
                break;
            case 39: // Right
                if (!carousel || e.shiftKey) {
                    pagination.next(embeddedMode || pickerMode);
                } else {
                    moveCarousel(1);
                }
                break;
            case 27: // Escape
                if (gridFullView) { gridFullView = false; m.redraw(); }
                else if (carousel) toggleCarousel();
                else if (gridMode > 0) toggleGrid(false);
                else if (fullMode) toggleCarouselFull();
                break;
        }
    }

    // ------------------------------------------------------------------
    //  Controller interface (ported from Ux7 getListController)
    // ------------------------------------------------------------------

    function getListController() {
        return {
            containerMode,
            listPage,
            showIconFooter: false,
            embeddedMode,
            pickerMode,
            results: getCurrentResults,
            gridMode,
            info,
            pagination,
            fullMode,
            maxMode,
            listType,
            edit: editItem,
            move: moveCarousel,
            moveTo: moveCarouselTo,
            select: selectResult,
            confirmPick: function() {
                if (pickerMode && pickerHandler) pickerHandler(getSelected());
            },
            open: openItem,
            down: navigateDown,
            onscroll: checkScrollPagination,
            toggleCarousel,
            toggleCarouselFull,
            toggleCarouselMax,
            toggleInfo,
            toggleTypePicker: toggleTypePicker
        };
    }

    // ------------------------------------------------------------------
    //  Toolbar (ported from Ux7 getActionButtonBar — all 8 groups)
    // ------------------------------------------------------------------

    function getPickerButtons() {
        let buttons = [];
        if (pickerMode) {
            buttons.push(pagination.button('button', 'check', '', function () { pickerHandler(getSelected()); }));
            if (pickerCancel) {
                buttons.push(pagination.button('button', 'close', '', function () { pickerCancel(); }));
            }
            // Source navigation: Home root (~/ directory), type Home, System/Library, Favorites
            if (pickerHomeContainerId) {
                buttons.push(pagination.button(
                    'button' + (pickerActiveSource === 'root' ? ' active bg-green-100 dark:bg-green-900' : ''),
                    'cottage', '', function () {
                        pickerActiveSource = 'root';
                        pickerNavigateTo(pickerHomeContainerId);
                    }
                ));
            }
            if (pickerUserContainerId) {
                buttons.push(pagination.button(
                    'button' + (pickerActiveSource === 'home' ? ' active bg-blue-100 dark:bg-blue-900' : ''),
                    'home', '', function () {
                        pickerActiveSource = 'home';
                        pickerNavigateTo(pickerUserContainerId);
                    }
                ));
            }
            if (pickerLibraryContainerId) {
                buttons.push(pagination.button(
                    'button' + (pickerActiveSource === 'library' ? ' active bg-orange-100 dark:bg-orange-900' : ''),
                    'admin_panel_settings', '', function () {
                        pickerActiveSource = 'library';
                        pickerNavigateTo(pickerLibraryContainerId);
                    }
                ));
            }
            if (pickerFavoritesContainerId) {
                buttons.push(pagination.button(
                    'button' + (pickerActiveSource === 'favorites' ? ' active bg-yellow-100 dark:bg-yellow-900' : ''),
                    'star', '', function () {
                        pickerActiveSource = 'favorites';
                        pickerNavigateTo(pickerFavoritesContainerId);
                    }
                ));
            }
        }
        return buttons;
    }

    function getAdminButtons(type) {
        let rs = page.context().roles;
        let buttons = [];
        let cnt = pagination.pages().container;
        let favSel = '';
        // Library types (chatConfig, promptConfig, policies, …) always use the
        // openSystemLibrary handler so clicking the system button either lands
        // the user in /Library/<type> or seeds it via the wizard / init endpoint.
        // The admin-only listSystemType toggle (filter-to-system-records) only
        // applies for non-library types like auth.role / auth.permission.
        let isLibraryType = am7model.system && am7model.system.library && am7model.system.library[type];
        // In a picker that already has its own Library source button (getPickerButtons), don't show a
        // second one — it duplicated the button and navigated outside the picker's source tracking.
        if (isLibraryType && pickerMode && pickerLibraryContainerId) {
            // picker source button covers it
        } else if (isLibraryType) {
            if (cnt && cnt.path && cnt.path.match(/^\/Library/gi)) favSel = ' bg-orange-200 active';
            buttons.push(pagination.button('button mr-4' + (systemList ? ' active' + favSel : ''), 'admin_panel_settings', '', openSystemLibrary));
        } else if (rs.accountAdmin || (rs.roleReader && type && type.match(/^auth\.role$/gi)) || (rs.permissionReader && type && type.match(/^auth\.permission$/gi))) {
            buttons.push(pagination.button('button mr-4' + (systemList ? ' active' : ''), 'admin_panel_settings', '', listSystemType));
        }
        if (type && type.match(/^policy\.policy/)) {
            buttons.push(pagination.button('button', 'shield', '', function () {
                page.components.dialog.loadPolicyTemplate(function () {
                    pagination.new();
                    m.redraw();
                });
            }));
        }
        return buttons;
    }

    function getActionButtons(type) {
        let buttons = [];
        if (!pickerMode && !containerMode) {
            let selected = getSelectedIndices().length > 0;
            buttons.push(pagination.button('button mr-4', fullMode ? 'close_fullscreen' : 'open_in_new', '', toggleCarouselFull));
            if (!modType || !modType.systemNew) buttons.push(pagination.button('button', 'add', '', addNew));
            if (type && type === 'olio.charPerson' && am7model.forms.commands && am7model.forms.commands.characterWizard) {
                buttons.push(pagination.button('button', 'steppers', '', am7model.forms.commands.characterWizard));
            }
            buttons.push(pagination.button('button' + (!selected ? ' inactive' : ''), 'file_open', '', openSelected));
            buttons.push(pagination.button('button' + (!selected ? ' inactive' : ''), 'edit', '', editSelected));
            let bBucket = pagination.pages().containerSubType && pagination.pages().containerSubType.match(/^(bucket|account|person)$/gi);
            buttons.push(pagination.button('button' + (!selected ? ' inactive' : ''), bBucket ? 'playlist_remove' : 'delete', '', deleteSelected));
            if (type && type === 'data.data') {
                buttons.push(pagination.button('button' + (taggingInProgress ? ' active' : ''), 'sell', '', applyTagsToList));
            }
            // Embeddings, Summary & PageIndex for the selected rows, or the whole page when none are selected.
            if (type && contentOps(type).any) {
                let pgs = pagination.pages();
                let pr = pgs.pageResults[pgs.currentPage];
                let hasRows = !!(pr && pr.length);
                buttons.push(pagination.button('button' + (!hasRows ? ' inactive' : ''), 'hub', '', function () {
                    let p2 = pagination.pages();
                    let rows = p2.pageResults[p2.currentPage];
                    if (!rows || !rows.length) return;
                    contentIndexList(type, getSelected(), rows);
                }));
            }
            if (type && (type === 'data.tag' || type === 'auth.role' || type === 'auth.group')) {
                buttons.push(pagination.button('button', 'cloud', '', openCloud));
            }
        }
        return buttons;
    }

    // Group export (KI-17): lazily check whether an export already exists for (type, groupObjectId),
    // caching until that key changes so the check doesn't refire on every redraw.
    function ensureExportStatus(type, groupObjectId) {
        let key = type + '|' + groupObjectId;
        if (exportStatusKey === key || exportStatusChecking) return;
        exportStatusKey = key;
        exportStatusChecking = true;
        checkGroupExport(type, groupObjectId).then(function (container) {
            exportStatusChecking = false;
            exportStatusContainer = container;
            m.redraw();
        });
    }

    async function doExportGroup(type) {
        let pg = pagination.pages();
        if (!pg.container || !pg.container.objectId) { page.toast('error', 'No group selected'); return; }
        let groupObjectId = pg.container.objectId;
        exportInProgress = true;
        m.redraw();
        try {
            let container = await exportGroup(type, groupObjectId, pg.container.name);
            if (container) {
                exportStatusContainer = container;
                exportStatusKey = type + '|' + groupObjectId;
            }
        } finally {
            exportInProgress = false;
            m.redraw();
        }
    }

    function doDownloadExport(type) {
        let pg = pagination.pages();
        if (!pg.container || !pg.container.objectId) return;
        downloadGroupExport(type, pg.container.objectId);
    }

    function getExportButtons(type) {
        let buttons = [];
        let pg = pagination.pages();
        if (!type || !pg.container || !pg.container.objectId) return buttons;
        ensureExportStatus(type, pg.container.objectId);
        buttons.push(pagination.button('button' + (exportInProgress ? ' active' : ''), 'archive', '', function () { doExportGroup(type); }));
        if (exportStatusContainer && exportStatusContainer.objectId) {
            buttons.push(pagination.button('button', 'download', '', function () { doDownloadExport(type); }));
        }
        return buttons;
    }

    function getOlioButtons() {
        let buttons = [];
        let cnt = pagination.pages().container;
        let oliSel = '';
        if (cnt && cnt.path && cnt.path.match(/^\/olio/gi)) oliSel = ' bg-orange-200 active';
        buttons.push(pagination.button('button' + oliSel, 'globe', '', openOlio));
        return buttons;
    }

    function getFavoriteButtons() {
        let buttons = [];
        // A picker with its own Favorites source button (getPickerButtons 'star') doesn't need this one too.
        if (pickerMode && pickerFavoritesContainerId) return buttons;
        let cnt = pagination.pages().container;
        let favSel = '';
        if (cnt && cnt.name && cnt.name.match(/favorites/gi)) favSel = ' bg-orange-200 active';
        buttons.push(pagination.button('button' + favSel, 'favorite', '', openFavorites));
        return buttons;
    }

    function getOptionButtons(type) {
        let optButton;
        let selected = getSelectedIndices().length > 0;
        // Show navigate-up/down for auth.group, parent-type, container mode, AND group-contained
        // types in picker mode (e.g. data.data, olio.charPerson) so users can browse sibling groups.
        let isGroupContainedPicker = pickerMode && am7model.hasField(baseListType, 'groupId');
        if (containerMode || type === 'auth.group' || am7model.isParent(modType) || isGroupContainedPicker) {
            // disableUp only applies to parent-type navigation when not yet in parent-nav mode;
            // for auth.group and group-contained picker types the expression evaluates false (enabled).
            let disableUp = type !== 'auth.group' && am7model.isParent(modType) && !navigateByParent;
            optButton = [
                pagination.button('button' + (disableUp ? ' inactive' : ''), 'north_west', '', navigateUp),
                pagination.button('button' + (!selected ? ' inactive' : ''), 'south_east', '', navigateDown)
            ];
        }
        return optButton;
    }

    function getPageToggleButtons(type) {
        let buttons = [];
        buttons.push(pagination.button('button' + (gridMode > 0 ? ' active' : ''), 'apps', '', toggleGrid));
        // group_work toggles folder-browse ↔ item view. Decide "is this a group-contained type?" from
        // baseListType, NOT the live listType: in container mode listType is promoted to 'auth.group'
        // (whose model has no `.group`), which used to hide the toggle and strand the user in
        // folder-browse with no way back to the items. In picker mode the toggle must ALSO stay visible
        // while browsing folders (type === 'auth.group') so the user can flip back to items after
        // navigating down into a sub-group — the 'group_work' sub-group picker nav bug.
        let baseMod = am7model.getModel(baseListType);
        let groupContained = baseMod && baseMod.group;
        if (!embeddedMode && groupContained && (pickerMode || !containerMode || !type.match(/^auth\.group$/gi))) {
            buttons.push(pagination.button('button' + (navigateByParent ? ' inactive' : (containerMode ? ' active' : '')), 'group_work', '', toggleContainer));
        }
        buttons.push(pagination.button('button' + (info ? ' active' : ''), 'info', '', toggleInfo));
        return buttons;
    }

    function getGroupSearchButtons() {
        let buttons = [];
        if (am7model.isGroup(modType)) {
            let cnt = pagination.pages().container;
            let plc = '';
            if (cnt && cnt.path) plc = cnt.path;
            buttons.push(textField('text-field', 'listFilter', plc, function (e) { if (e.which === 13) doFilter(); }));
            buttons.push(pagination.button('button', 'search', null, doFilter));
        }
        return buttons;
    }

    // Ux7 getActionButtonBar — all 8 groups in order
    function getActionButtonBar(type) {
        let buttons = [];
        buttons.push(getPickerButtons());
        buttons.push(getAdminButtons(type));
        buttons.push(getActionButtons(type));
        buttons.push(getExportButtons(type));
        buttons.push(getOlioButtons());
        buttons.push(getFavoriteButtons());
        buttons.push(getOptionButtons(type));
        buttons.push(getPageToggleButtons(type));
        buttons.push(getGroupSearchButtons());
        return buttons;
    }

    // ------------------------------------------------------------------
    //  Display routing — delegates ALL rendering to decorator
    // ------------------------------------------------------------------

    function getListViewInner(type) {
        let buttons = getActionButtonBar(type);
        let fdoh = function (e) { e.preventDefault(); };
        let fdrh = dnd ? dnd.doDrop : undefined;

        let ctl = getListController();
        let content;
        if (gridMode > 0) {
            // Gallery-style grid + preview — infinite scroll mode
            ivCSS();
            let results = pagination.allResults();
            let pg = pagination.pages();
            let hasMore = pagination.hasMorePages();

            // Only clamp against a loaded result set — clamping while a page is (re)loading and
            // results is momentarily empty would silently discard the selection and reset it to 0.
            if (results.length && gridSelectedIdx >= results.length) gridSelectedIdx = results.length - 1;
            if (gridSelectedIdx < 0) gridSelectedIdx = 0;

            function gridLoadMore() {
                pagination.loadNextPage();
            }

            if (gridFullView) {
                return m(FullCanvasViewer, {
                    images: results,
                    index: gridSelectedIdx,
                    onClose: function() { gridFullView = false; },
                    onIndexChange: function(i) { gridSelectedIdx = i; },
                    onLoadMore: hasMore ? gridLoadMore : null
                });
            }

            content = m(GridPreview, {
                images: results,
                index: gridSelectedIdx,
                onIndexChange: function(i) { gridSelectedIdx = i; },
                onFullView: function() { gridFullView = true; },
                onLoadMore: hasMore ? gridLoadMore : null,
                loading: pg.currentPage > 0 && !pg.pageResults[pg.currentPage],
                hasMore: hasMore,
                onDelete: function(img) {
                    page.components.dialog.confirm('Delete ' + img.name + '?', async function() {
                        await page.deleteObject(listType, img.objectId);
                        // Remove from the page results cache
                        for (let p = 1; p <= pg.currentPage; p++) {
                            let r = pg.pageResults[p];
                            if (r) {
                                let ix = r.findIndex(function(x) { return x.objectId === img.objectId; });
                                if (ix > -1) { r.splice(ix, 1); break; }
                            }
                        }
                        let allLen = pagination.allResults().length;
                        if (gridSelectedIdx >= allLen) gridSelectedIdx = Math.max(0, allLen - 1);
                        m.redraw();
                    });
                }
            });
        } else {
            let rset;
            let pg = pagination.pages();
            page.checkFavorites();
            if (pg.pageResults[pg.currentPage]) {
                rset = pg.pageResults[pg.currentPage];
            }
            content = am7decorator.tabularView(ctl, rset);
        }

        return m('div', { ondragover: fdoh, ondrop: fdrh, class: 'list-results-container', style: 'position:relative' }, [
            m('div', { class: 'list-results flex flex-col h-full' }, [
                m('div', { class: 'result-nav-outer shrink-0' }, [
                    m('div', { class: 'result-nav-inner' }, [
                        m('div', { class: 'result-nav tab-container' }, buttons),
                        gridMode > 0 ? null : m('div', { class: 'flex items-center gap-2' }, [
                            // Main list view only: the picker / embedded toolbars have no room for it (pickerClip.spec.js).
                            (pickerMode || embeddedMode) ? null : pageSizeSelect(),
                            m('nav', { class: 'result-nav' }, [pagination.pageButtons()])
                        ])
                    ])
                ]),
                // breadcrumb rendered by navigation.js (Ux7 pattern)
                // overflow-auto so the list body scrolls when content exceeds the pane height
                // (flex-1 + min-h-0 lets this child shrink; without overflow it clipped instead of scrolling).
                m('div', { class: 'flex-1 min-h-0 overflow-auto' }, content)
            ]),
            // Issue 12 — type picker popover (normal/non-picker mode only).
            // Uses position:fixed + anchor coords captured by toggleTypePicker(e) so the popover
            // is never clipped by an ancestor overflow:hidden container.
            showTypePicker && !pickerMode ? m('div', {
                class: 'am7-type-picker-popover',
                style: (function() {
                    let top = typePickerAnchorRect ? (typePickerAnchorRect.bottom + 4) : 48;
                    let left = typePickerAnchorRect ? typePickerAnchorRect.left : 0;
                    return 'position:fixed;top:' + top + 'px;left:' + left + 'px;z-index:9999;background:white;border:1px solid #e5e7eb;border-radius:0.375rem;box-shadow:0 4px 6px rgba(0,0,0,.1);padding:0.25rem;min-width:10rem';
                })(),
                onclick: function(e) { e.stopPropagation(); }
            }, olioTypePickerItems.map(function(item) {
                return m('button', {
                    key: item.type,
                    style: 'display:flex;align-items:center;gap:0.5rem;width:100%;border:none;background:none;cursor:pointer;padding:0.4rem 0.75rem;border-radius:0.25rem;text-align:left',
                    onmouseenter: function(e) { e.currentTarget.style.background = '#f3f4f6'; },
                    onmouseleave: function(e) { e.currentTarget.style.background = ''; },
                    onclick: function() { switchListType(item.type); }
                }, [
                    m('span', { class: 'material-symbols-outlined', style: 'font-size:1.1rem;line-height:1' }, item.icon),
                    m('span', { style: 'font-size:0.875rem' }, item.label)
                ]);
            })) : null
        ]);
    }

    function getListView() {
        let type = m.route.param('type');
        return m('div', { class: 'content-outer' }, [
            fullMode ? '' : (page.components.navigation ? m(page.components.navigation) : ''),
            m('div', { class: 'content-main' }, [getListViewInner(type)])
        ]);
    }

    // ------------------------------------------------------------------
    //  Lifecycle — initParams + update (ported from Ux7)
    // ------------------------------------------------------------------

    function initParams(vnode) {
        if (!vnode) return;
        listType = vnode.attrs.type || m.route.param('type') || 'data';
        modType = am7model.getModel(listType);
        if (!modType) {
            console.error('list: missing model for type ' + listType);
        } else {
            navigateByParent = vnode.attrs.navigateByParent || (m.route.get().match(/^\/plist/) != null);
            if (navigateByParent && !am7model.isParent(modType)) {
                console.warn('list: type is not clustered by parent');
                navigateByParent = false;
            }
        }
        baseListType = listType;
        if (modType && modType.group && containerMode && !listType.match(/^auth\.group$/gi)) {
            listType = 'auth.group';
        }
        // In picker/embedded mode the container comes ONLY from the explicit attrs/nav — never from the
        // underlying route's objectId (that is the host object being viewed, e.g. the role, not the picker's
        // container). Falling back to it made the picker try to load the host id as its list container (404).
        listContainerId = navContainerId || vnode.attrs.objectId
            || ((embeddedMode || pickerMode) ? null : m.route.param('objectId'));
        if (!embeddedMode && !pickerMode && !containerMode) navContainerId = null;
    }

    function update(vnode) {
        initParams(vnode);
        let listFilter = navFilter || vnode.attrs.filter || m.route.param('filter');
        if (listFilter) listFilter = decodeURI(listFilter);

        let pg = pagination.pages();
        // Embedded/picker lists don't re-query on every redraw — EXCEPT when a sort change is pending,
        // otherwise sorting in the popup picker never re-queries (updateList detects the sortChange + re-fetches).
        if ((embeddedMode || pickerMode) && pg.counted && pg.currentPage > 0 && !pagination.sortPending()) return;

        // In infinite scroll mode, don't re-trigger pagination.update once initial load is done
        // (otherwise doSearchPage recalculates page from URL startRecord and resets currentPage)
        if (pagination.isInfiniteScroll() && pg.counted && pg.currentPage > 0 && pg.containerId === listContainerId) return;

        let currentDefaultRecordCount = (gridMode === 1) ? defaultIconRecordCount : defaultRecordCount;
        let startRecord, recordCount;
        // When container changed in-place (navContainerId was consumed), reset to page 1
        if (!pg.counted || pg.containerId !== listContainerId) {
            startRecord = 0;
            recordCount = currentDefaultRecordCount;
            pagination.setInfiniteScroll(gridMode > 0);
        } else {
            startRecord = vnode.attrs.startRecord || m.route.param('startRecord');
            recordCount = vnode.attrs.recordCount || m.route.param('recordCount') || currentDefaultRecordCount;
        }
        pagination.update(listType, listContainerId, navigateByParent, listFilter, startRecord, recordCount, systemList);
    }

    // ------------------------------------------------------------------
    //  Mithril component lifecycle
    // ------------------------------------------------------------------

    listPage.view = {
        oninit: function (vnode) {
            // Issue 4: seed prevRoute so onupdate's "returning from new" detection has a baseline.
            prevRoute = m.route.get();
            dnd = page.components.dnd;
            pagination.new();
            // Issue 4: always bust the client+server cache on remount so newly-created records
            // are not hidden behind a stale am7client or server-side cached result set.
            pagination.pages().noCache = true;
            // Index badges (embeddings / summary / PageIndex) refetch on remount too — an index built elsewhere
            // (another tab, Console7) would otherwise stay hidden behind the session cache.
            resetStatusCache();
            // Issue 4: when returning from a /new/ or /pnew/ create route, switch to id-descending
            // sort so the most recently-created record (highest numeric id) lands on page 1,
            // regardless of how many existing records sort before it alphabetically.
            // _preNavRoute is captured by the module-level hashchange listener using e.oldURL
            // (the URL before the navigation), so it reliably reflects the route being left.
            // UAT 7: every fresh mount starts from its type's default sort (name ASC / id ASC / the model's sortField),
            // not whatever the previous list was sorted by; the id-descending override applies to this mount only.
            if (_preNavRoute && /\/(pnew|new)\//.test(_preNavRoute)) pagination.overrideSort("id", "descending");
            else pagination.resetSort();
            initParams(vnode);
            document.documentElement.addEventListener('keydown', navListKey);
        },
        oncreate: function (vnode) {
            fullMode = vnode.attrs.fullMode || fullMode;
            pickerMode = vnode.attrs.pickerMode || false;
            embeddedMode = vnode.attrs.embeddedMode || false;
            embeddedController = vnode.attrs.embeddedController || null;
            pickerHandler = vnode.attrs.pickerHandler || null;
            pickerCancel = vnode.attrs.pickerCancel || null;
            pagination.setEmbeddedMode(embeddedMode || pickerMode);
            update(vnode);
            // breadcrumb loads via navigation component
            let mod = am7model.getModel(listType);
            if (mod && panel && panel.trackRecent) {
                panel.trackRecent(mod.label || listType, m.route.get(), mod.icon || 'list');
            }
            // Issue 12: register toggleTypePicker on page.components so the breadcrumb icon can call it.
            // Only the standalone (non-picker, non-embedded) list registers — the picker's embedded list
            // should not overwrite the main list's handler.
            if (!pickerMode && !embeddedMode) {
                page.components.toggleTypePicker = toggleTypePicker;
            }
        },
        onupdate: function (vnode) {
            // Issue 4: when returning to a list route from a /new/ or /pnew/ route,
            // force a cache-busting re-fetch so newly-created objects appear immediately.
            let currentRoute = m.route.get();
            let comingFromNew = prevRoute && /\/(pnew|new)\//.test(prevRoute);
            let goingToList = currentRoute && /\/(plist|list)\//.test(currentRoute);
            if (comingFromNew && goingToList) {
                pagination.new();
            }
            prevRoute = currentRoute;
            update(vnode);
            // Reload breadcrumb when container changes (fixes stale path)
            // breadcrumb reloads via navigation component on route change
        },
        onremove: function () {
            if (page.components.pdf) page.components.pdf.clear();
            navFilter = null;
            carousel = false;
            gridFullView = false;
            gridMode = 0;
            // gridMode is reset to table above, so the infinite-scroll flag must be too — otherwise a
            // remounted table list hits update()'s infinite-scroll early-return and never follows the
            // route's startRecord (page buttons stop working).
            pagination.setInfiniteScroll(false);
            showTypePicker = false;
            typePickerAnchorRect = null;
            if (typePickerClickHandler) {
                document.removeEventListener('click', typePickerClickHandler);
                typePickerClickHandler = null;
            }
            // Issue 12: un-register our toggleTypePicker (identity check prevents removing
            // a handler registered by a different list instance).
            if (page.components.toggleTypePicker === toggleTypePicker) {
                delete page.components.toggleTypePicker;
            }
            // breadcrumb clears via navigation component
            document.documentElement.removeEventListener('keydown', navListKey);
            pagination.stop();
        },
        view: function (vnode) {
            let v;
            if (vnode.attrs.pickerMode || vnode.attrs.embeddedMode) {
                v = getListViewInner(vnode.attrs.type);
            } else {
                v = getListView();
            }
            if (vnode.attrs.pickerMode || vnode.attrs.embeddedMode) return v;
            // ChatSetupWizard exports a `WizardView` Mithril component, not a `.view()` function;
            // the previous `ChatSetupWizard.view()` call would have thrown TypeError as soon as
            // the wizard was actually wired in. Mount it as a component so it can show itself
            // when `ChatSetupWizard.show(...)` toggles `_visible`.
            return [v, page.components.dialog.loadDialogs(), page.loadToast(), m(ChatSetupWizard.WizardView)];
        }
    };

    // renderContent — called by router.js. Must include the ChatSetupWizard mount so the wizard's
    // _visible flag being set actually has the component in the tree to react to it.
    //
    // KI-18: this used to ALSO render page.components.dialog.loadDialogs() + page.loadToast() here —
    // but every router-driven route (router.js `layout()`) already wraps its content in the shared
    // `OverlayGuard`, which renders those same two things globally, once, as a sibling of <main>. For
    // the list routes specifically (the only ones that also call renderContent() directly), that meant
    // TWO fully live, pixel-identical `.am7-dialog-backdrop` copies existed simultaneously whenever a
    // dialog was open — one nested inside <main> (from here), one outside it (from OverlayGuard) —
    // confirmed live via document.elementFromPoint() at a dialog button's exact coordinates: the
    // (later-painted, outside-<main>) OverlayGuard copy's button silently won every hit-test over the
    // inside-<main> copy that `main`-scoped locators (Playwright or otherwise) resolve to. Not a CSS
    // animation-timing artifact — a structural duplicate-render bug. Fixed by not rendering a second
    // copy here at all; only genuinely embedded/picker usage (which has no ambient OverlayGuard of its
    // own) still needs it.
    listPage.renderContent = function (vnode) {
        let type = (vnode && vnode.attrs && vnode.attrs.type) || m.route.param('type') || listType;
        let inner = getListViewInner(type);
        // Check both the vnode attrs (router-driven picker/embedded routes) and the internal
        // pickerMode/embeddedMode state — components/picker.js's dedicated list instance calls
        // renderContent() directly (bypassing vnode.attrs entirely) after openForPicker() sets the
        // internal state, so the attrs-only check alone never caught that path.
        if ((vnode && vnode.attrs && (vnode.attrs.pickerMode || vnode.attrs.embeddedMode)) || pickerMode || embeddedMode) {
            return inner;
        }
        return [inner, m(ChatSetupWizard.WizardView)];
    };

    listPage.closeView = function () {
        closeSelected();
    };

    listPage.pagination = function () {
        return pagination;
    };

    // ------------------------------------------------------------------
    //  Picker mode API (used by picker.js)
    // ------------------------------------------------------------------

    function pickerNavigateTo(containerId) {
        pickerGroupNavMode = false; // Source button nav always returns to pickerType view
        pickerContainerId = containerId;
        listContainerId = containerId;
        // breadcrumb clears via navigation component
        pagination.new();
        pagination.pages().noCache = true; // §24 UAT-4: same one-shot bust as openForPicker for each source switch
        let fakeVnode = { attrs: { type: pickerType, objectId: containerId } };
        initParams(fakeVnode);
        update(fakeVnode);
        // breadcrumb loads via navigation component
    }

    // One list control serves every picker (picker.js keeps a single instance), so in-place navigation
    // state from the previous picker must not survive: initParams prefers navContainerId over the new
    // picker's containerId, and a stale one opened e.g. the System Character picker on /Library/Connections
    // after the Connection picker had navigated there.
    function resetPickerNavState() {
        navContainerId = null;
        navigateByParent = false;
        preFavoritesContainerId = null;
        pickerGroupNavMode = false;
    }

    listPage.openForPicker = function (opts) {
        resetPickerNavState();
        pickerMode = true;
        pickerHandler = opts.onSelect;
        pickerType = opts.type;
        pickerContainerId = opts.containerId;
        pickerUserContainerId = opts.userContainerId || null;
        pickerHomeContainerId = opts.homeContainerId || null;
        pickerLibraryContainerId = opts.libraryContainerId || null;
        pickerFavoritesContainerId = opts.favoritesContainerId || null;
        if (opts.containerId === opts.homeContainerId) pickerActiveSource = 'root';
        else if (opts.containerId === opts.libraryContainerId) pickerActiveSource = 'library';
        else if (opts.containerId === opts.favoritesContainerId) pickerActiveSource = 'favorites';
        else pickerActiveSource = 'home';

        gridMode = 0;
        fullMode = false;
        carousel = false;
        navFilter = null;
        // breadcrumb clears via navigation component

        pagination.new();
        pagination.setEmbeddedMode(true);
        // §24 UAT-4: the picker must see a record created a moment ago. The server's search cache is
        // cleared on UPDATE / DELETE only (DBWriter), never on CREATE, and the REST / drag-drop upload
        // paths do not clear it from the client, so a picker opened with cache:true can be served a
        // page up to CacheDBSearch.maximumCacheAgeMS (6 min) old that omits the new record — the
        // list view already busts it on remount (Issue 4, oninit above); the picker did not.
        pagination.pages().noCache = true;

        let fakeVnode = { attrs: { type: opts.type, objectId: opts.containerId } };
        initParams(fakeVnode);
        update(fakeVnode);
        // breadcrumb loads via navigation component
    };

    listPage.closePickerMode = function () {
        pickerMode = false;
        resetPickerNavState();
        pickerHandler = null;
        pickerCancel = null;
        pickerType = null;
        pickerContainerId = null;
        pickerUserContainerId = null;
        pickerHomeContainerId = null;
        pickerLibraryContainerId = null;
        pickerFavoritesContainerId = null;
        pickerActiveSource = 'home';
        carousel = false;
        // breadcrumb clears via navigation component
        navFilter = null;
        pagination.setEmbeddedMode(false);
        pagination.stop();
    };

    listPage.isPickerMode = function () {
        return pickerMode;
    };

    /// Checked rows on the current page (the top menu's quick chat attaches them — chat/quickChat.js).
    listPage.getSelected = function () {
        return getSelected();
    };

    // Test helpers
    listPage._testHelpers = function () {
        return {
            doFilter, navigateUp, navigateDown, openItem, closeSelected,
            toggleCarousel, moveCarousel, moveCarouselTo, toggleContainer,
            toggleInfo, listSystemType, toggleGrid, getListController,
            getCurrentResults
        };
    };

    if (typeof window !== 'undefined') window.dbgList = listPage;
    return listPage;
}

// ---------------------------------------------------------------------------
//  Exports
// ---------------------------------------------------------------------------

export { newListControl };
export default newListControl;
