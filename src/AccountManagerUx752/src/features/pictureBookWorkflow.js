/**
 * PictureBook Workflow Graph — Phase 5a
 * Canvas-style DAG view of the olio.pb.* workflow graph for a book.
 *
 * Routes:
 *   /picture-book/:bookObjectId/workflow  — workflow graph (bookObjectId = PB1 book group objectId)
 *
 * On init the component calls GET /{bookGroupObjectId}/pb2 to resolve the olio.pb.book objectId
 * (pb2BookObjectId) used by all Phase 4 endpoints.
 *
 * Layout: nodes positioned on a grid keyed by (sceneIndex, nodeTypeRank). Pan via drag on the
 * canvas background; zoom via wheel. SVG overlay draws edges between source and consumer nodes.
 */
import m from 'mithril';
import { layout, pageLayout } from '../router.js';
import { page } from '../core/pageClient.js';
import {
    getBookInfo, workflowView, nodeView, listStale,
    regenerateNode, pinNode, addMembers, createChapter, testNode,
    saveCanvas, addBinding, deleteBinding, detectBoundaries,
    listSeriesBooks, listPb2Books, loadNodePlan,
    normalizeArtifact, isArchivedArtifact, groupArtifactsByAttempt, formatBytes,
    scanRetention, applyRetention, retentionActionable,
    qaBadge, qaFindings, qaReportsForNewestAttempt, buildGraph
} from '../workflows/pictureBookWorkflow.js';
import { PbPlanInspector } from '../components/PbPlanInspector.js';
import { groupBooksBySeries } from '../workflows/pictureBookSeries.js';
import { loadPictureBook, resolveImageUrl } from '../workflows/sceneExtractor.js';
import { pictureBookFromId } from '../workflows/pictureBook.js';
import { ObjectPicker } from '../components/picker.js';
import { Dialog } from '../components/dialogCore.js';
import { pageHeader, chip, metaText } from '../components/pageHeader.js';
import { editRoute } from '../workflows/bookWorkspaceNav.js';
import { btn, iconBtn } from '../components/buttons.js';
import { imageViewAttrs } from '../components/imageViewLink.js';

// Re-exported for callers/tests that import from the canvas module (the pure impl lives in the
// deps-free ../workflows/pictureBookSeries.js so it is testable without the mithril/router imports).
export { groupBooksBySeries };

// ── Constants ─────────────────────────────────────────────────────────

const CARD_W = 200;
const CARD_H = 110;
const COL_GAP = 240;
const ROW_GAP = 140;
const CANVAS_PAD = 40;

const STATUS_COLOR = {
    DONE: '#16a34a',
    DONE_UNVERIFIED: '#84cc16',
    STALE: '#d97706',
    PENDING: '#6b7280',
    READY: '#3b82f6',
    RUNNING: '#0ea5e9',       // V3: node currently executing in a render run
    FAILED: '#dc2626',
    UNKNOWN: '#9ca3af',
};

const NODE_TYPE_RANK = {
    portrait: 0,
    landscape: 1,
    location: 2,       // V3 P3-7: LOCATION nodes (scope location / location_variant) sit with the other backgrounds
    reference: 3,
    scene: 4,
    composite: 5,
    character: 6,
    book: 7,
};

/** Header accent per node type, for the types the status badge alone does not tell apart. */
const TYPE_ACCENT = {
    location: { label: 'LOCATION', color: '#0d9488' },
};

function nodeRank(n) {
    let t = (n.nodeType || '').toLowerCase();
    for (let k of Object.keys(NODE_TYPE_RANK)) {
        if (t.indexOf(k) >= 0) return NODE_TYPE_RANK[k];
    }
    return 99;
}

function typeAccent(n) {
    let t = ((n && n.nodeType) || '').toLowerCase();
    for (let k of Object.keys(TYPE_ACCENT)) {
        if (t.indexOf(k) >= 0) return TYPE_ACCENT[k];
    }
    return null;
}

function statusColor(status) {
    return STATUS_COLOR[(status || '').toUpperCase()] || STATUS_COLOR.UNKNOWN;
}

// P10-D 7 (§6.C 233 e): there is no objectId-based /rest/resource route — every such <img> 404ed (~31 a gate
// walk) — so an artifact's dataObjectId is resolved to its path-based /media URL through
// sceneExtractor.resolveImageUrl (GET data.data → groupPath + name, memoised by objectId), the way the review queue,
// the Locations panel and the character manager do. `imageUrls` is dataObjectId → url | null (null = in flight
// or unresolvable); a tile whose URL is not resolved yet shows its placeholder, never a broken <img>.
let imageUrls = {};

function imageUrl(dataObjectId) {
    return (dataObjectId && imageUrls[dataObjectId]) || null;
}

/** Start resolving every artifact dataObjectId in a node view's role lists (once per id; redraws as each lands). */
function resolveThumbs(artifacts) {
    Object.keys(artifacts || {}).forEach(function (role) {
        (artifacts[role] || []).forEach(function (a) {
            let id = a && a.dataObjectId;
            if (!id || imageUrls[id] !== undefined) return;
            imageUrls[id] = null;
            resolveImageUrl(id).then(function (u) { imageUrls[id] = u || null; m.redraw(); });
        });
    });
}

// ── Module-level state ────────────────────────────────────────────────

let bookGroupObjectId = null;
let pb2BookObjectId = null;
let bookName = '';
let graphData = null;     // workflowView response
let positions = {};       // nodeObjectId → {x, y}
let loading = false;
let error = null;
// Informational empty state (NOT an error). One of the honest "no graph to draw" cases —
// see loadGraph. Shape: {icon, title, body, scenes?, actions?}. Rendered neutrally (grey), distinct
// from `error` (red). When `scenes` is a non-empty array the panel lists them. When `actions` is set
// the panel offers the two ways forward on a never-rendered V3 book: open the reader (where Render /
// Render all create the graph on first use — P10-B, PbServiceFacade.ensureWorkflow + sceneTerminal) and,
// when the PB2 book id is known, "Build graph" (POST /{book}/graph/build) to see the nodes first.
let emptyState = null;
let building = false;

let selectedNodeId = null;
let nodeDetails = null;
let nodeDetailsLoading = false;
let nodePlan = { nodeId: null, loading: false, open: false, plan: null, artifact: null, error: null };

// V3 §23 variants (P6-4) — per-selected-node strip UI state. `showArchived` reveals ARCHIVED artifacts
// (hidden by default behind a "Show archived (n)" toggle); `compare` holds up to two artifact objectIds
// chosen from the strip for the two-up compare pane. Both reset whenever the selected node changes.
let artifactUi = { showArchived: false, compare: [] };

// V3 §23 retention (P6-3b/P6-4) — the book-level dry-run → apply dialog. `keepAttempts` /
// `deleteBytesAfterDays` are the raw input strings ('' = server default). `scan` is the last dry run for
// the CURRENT inputs (editing either input discards it, so Apply is never enabled against a stale scan);
// `result` is the last apply. Hosted on the shared dialogCore stack like Share / New Chapter.
const RETENTION_DEFAULTS = { open: false, keepAttempts: '', deleteBytesAfterDays: '', scanning: false, applying: false, scan: null, result: null, error: null };
let retention = Object.assign({}, RETENTION_DEFAULTS);

let pinLoading = {};
let regenLoading = {};
let testLoading = {};

let pan = { x: 0, y: 0 };
let zoom = 1;
let dragging = false;
let dragStart = null;
let panStart = null;

// Node drag state (B8)
let draggingNodeId = null;
let dragStartClient = null;
let dragStartPos = null;

// Edge drag state (B8 — port-to-port binding creation)
let pendingEdgeSrc = null;

// Share / New Chapter dialogs are hosted by the shared dialogCore stack (rendered once by the
// router's OverlayGuard at z-index 40+), NOT hand-rolled fixed overlays. That keeps them BELOW the
// ObjectPicker overlay (z-60) and toasts (z-50); the old z-index:500 overlay hid the manuscript
// picker underneath the New Chapter modal (P1-3). memberDialog/chapterDialog only mark "open" so a
// second click can't push a duplicate onto the stack; onClose clears them.
let memberDialog = false;
let memberNames = '';
let chapterDialog = false;
let chapterSlug = '';
let chapterTitle = '';
let recheckingStale = false;

// N3 — chapter-from-manuscript boundary review state.
// chapterSourceData: the selected data.data manuscript {objectId, name} (null = no source chosen).
// boundaryRows: editable [{startOffset, endOffset, title}] detected (or hand-added) ranges.
// selectedBoundaryIdx: which row becomes the chapter's sourceRange (-1 = none / whole document).
// detectingBoundaries / boundaryError: loading + error surface for the detect call.
let chapterSourceData = null;
let boundaryRows = [];
let selectedBoundaryIdx = -1;
let detectingBoundaries = false;
let boundaryError = null;
let creatingChapter = false;

// N4 — canvas view state. 'chapter' = the single-chapter workflow graph (zoom-to-single-chapter);
// 'series' = the whole-series overview across the chapters of THIS book's series (via listSeriesBooks,
// keyed on graphData.seriesObjectId — the series FK surfaced by workflowView).
let viewMode = 'chapter';
let seriesChapters = null;        // groupBooksBySeries() result once loaded (see loadSeriesChapters)
let seriesChaptersLoading = false;
let seriesChaptersError = null;
let seriesChaptersLoaded = false; // true once a load has been attempted for the current book (a
                                  // standalone book resolves to a null grouping, which must not retrigger
                                  // a reload every time the Series tab is re-selected).

function resetChapterDialogState() {
    chapterDialog = false;
    chapterSlug = '';
    chapterTitle = '';
    chapterSourceData = null;
    boundaryRows = [];
    selectedBoundaryIdx = -1;
    detectingBoundaries = false;
    boundaryError = null;
    creatingChapter = false;
}

// ── Layout calculation ────────────────────────────────────────────────

/**
 * Stored canvas geometry of a nodeSummary, or null when the node was never placed. The four
 * canvas* columns are INT with DDL default 0 and are read without wasNull, so "never placed" is
 * 0 on the wire (null only when projected without them); a stored position is honoured only when
 * W and H are both positive (all-zero = unplaced).
 */
function storedPosition(n) {
    if (!n) return null;
    let w = Number(n.canvasW), h = Number(n.canvasH);
    if (!(w > 0) || !(h > 0)) return null;
    let x = Number(n.canvasX), y = Number(n.canvasY);
    if (!isFinite(x) || !isFinite(y)) return null;
    return { x: x, y: y, w: w, h: h };
}

function computePositions(nodes) {
    if (!nodes || !nodes.length) return {};
    // Group by sceneIndex, then by nodeTypeRank within each column
    let cols = {};
    for (let n of nodes) {
        let col = n.sceneIndex != null ? n.sceneIndex : 0;
        if (!cols[col]) cols[col] = [];
        cols[col].push(n);
    }
    // Sort columns by sceneIndex
    let colKeys = Object.keys(cols).map(Number).sort((a, b) => a - b);
    // Within each column sort by type rank then ordinal
    for (let k of colKeys) {
        cols[k].sort((a, b) => {
            let ra = nodeRank(a), rb = nodeRank(b);
            if (ra !== rb) return ra - rb;
            return (a.ordinal || 0) - (b.ordinal || 0);
        });
    }
    let pos = {};
    colKeys.forEach(function (col, ci) {
        cols[col].forEach(function (n, ri) {
            // A node the user placed (saved canvasX/Y with positive W/H) keeps its position;
            // everything else takes the computed grid slot.
            pos[n.objectId] = storedPosition(n) || {
                x: CANVAS_PAD + ci * COL_GAP,
                y: CANVAS_PAD + ri * ROW_GAP,
            };
        });
    });
    return pos;
}

function canvasSize() {
    if (!graphData || !graphData.nodes || !graphData.nodes.length) return { w: 600, h: 400 };
    let maxX = 0, maxY = 0;
    for (let n of graphData.nodes) {
        let p = positions[n.objectId];
        if (!p) continue;
        maxX = Math.max(maxX, p.x + CARD_W);
        maxY = Math.max(maxY, p.y + CARD_H);
    }
    return { w: maxX + CANVAS_PAD, h: maxY + CANVAS_PAD };
}

// ── Data loading ──────────────────────────────────────────────────────

/**
 * Empty state for a book that exists but has no workflow graph yet. Since P10-B the server creates the
 * graph on first use — the reader's Render / Render all (PbServiceFacade.requestSceneRender /
 * requestRenderAll → ensureWorkflow + sceneTerminal) or an explicit POST /{book}/graph/build — so the
 * honest message is "nothing rendered yet — N extracted", listing the extracted scenes, with the two
 * ways forward: open the reader to render, or build the graph now to look at it first. `scenes` is the
 * GET /{id}/scenes DTO list ([{objectId, title, description, characters, userEdited}], ordered).
 */
function noWorkflowYetState(scenes) {
    let list = Array.isArray(scenes) ? scenes : [];
    return {
        icon: 'draft',
        title: 'No workflow graph yet',
        body: 'No scenes have been rendered yet — ' + list.length + ' extracted. '
            + 'The workflow graph is created the first time you render (Render on a page, or Render all, in the reader). '
            + 'You can also build it now to see the scene nodes before rendering anything.',
        scenes: list,
        actions: true
    };
}

/**
 * P10-B 1: "Build graph" on the empty canvas → POST /{book}/graph/build → reload. The server answers
 * {sceneCount, nodesMaterialized}; a book with no extracted scenes materializes nothing and stays on
 * the empty state, which the toast says. Errors toast the server's message (403 no update grant, 409
 * not a V3 book) and leave the empty state as it was.
 */
async function buildGraphNow() {
    if (building || !pb2BookObjectId) return;
    building = true;
    m.redraw();
    try {
        let r = await buildGraph(pb2BookObjectId);
        if (r.nodesMaterialized > 0) {
            page.toast('success', 'Workflow graph built: ' + r.nodesMaterialized + ' scene node' + (r.nodesMaterialized === 1 ? '' : 's') + ' for ' + r.sceneCount + ' scene' + (r.sceneCount === 1 ? '' : 's'));
        } else if (r.sceneCount > 0) {
            page.toast('info', 'Workflow graph already has nodes for all ' + r.sceneCount + ' scenes');
        } else {
            page.toast('warn', 'No extracted scenes — nothing to build. Extract a scene list first.');
        }
        building = false;
        await loadGraph(bookGroupObjectId);
        return;
    } catch (e) {
        page.toast('error', 'Build graph failed: ' + (e.message || ''));
    }
    building = false;
    m.redraw();
}

async function loadGraph(groupOid) {
    loading = true;
    error = null;
    emptyState = null;
    graphData = null;
    positions = {};
    selectedNodeId = null;
    nodeDetails = null;
    m.redraw();
    try {
        // B7: Try direct PB2 path first — ChapBook / PB2 book objectIds ARE pb2BookObjectIds.
        // If workflowView succeeds the route ID is already the pb2BookObjectId.
        // If it returns null (404 "Book not found" for a PB1 group objectId), fall back to the bridge.
        // If it returns {noWorkflow:true} the id IS a PB2 book whose graph has not been created yet.
        let gd = null;
        // workflowView returns null / {noWorkflow} on 404, throws on 401/403/500
        try {
            gd = await workflowView(groupOid);
        } catch (directErr) {
            // Real error (401/403/500) — surface it directly, do not fall back
            error = 'Failed to load workflow: ' + directErr.message;
            loading = false;
            m.redraw();
            return;
        }
        if (gd !== null && gd.noWorkflow) {
            // The route id is a PB2 book with no workflow row. Resolve its name from the book list
            // (the /workflow 404 body carries no name) and list its scenes for first render.
            pb2BookObjectId = groupOid;
            let scenes = await loadPictureBook(groupOid);
            try {
                let books = await listPb2Books();
                let hit = (books || []).find(function (b) { return b.objectId === groupOid; });
                if (hit) bookName = hit.name || hit.slug || '';
            } catch (_) { /* name is cosmetic; the header falls back to the id */ }
            emptyState = noWorkflowYetState(scenes);
            loading = false;
            m.redraw();
            return;
        }
        if (gd !== null) {
            // The route id was itself the pb2BookObjectId — direct hit.
            pb2BookObjectId = groupOid;
            bookName = (gd && gd.bookName) || '';
        } else {
            // null = 404: fall back to PB1 bridge: resolve group objectId → pb2BookObjectId
            let info = await getBookInfo(groupOid);
            if (!info) {
                // getBookInfo 404 — the book meta carries no pb2BookObjectId. Two honest cases:
                let scenes = await loadPictureBook(groupOid);
                if (scenes && scenes.length) {
                    // The PB1 book has extracted scenes but no PB2 record/graph — the first render
                    // creates the graph, so show the same "nothing rendered yet" state. No PB2 id is
                    // known here, so "Build graph" is not offered (renderEmptyState checks pb2BookObjectId).
                    emptyState = noWorkflowYetState(scenes);
                } else {
                    // State (a): genuinely legacy — no PB2 record AND no scenes. Nothing to record.
                    emptyState = {
                        icon: 'history',
                        title: 'No workflow graph for this book',
                        body: 'This book predates the workflow graph — it was created before workflow '
                            + 'recording existed and has no scenes, so there is nothing to show here.'
                    };
                }
                loading = false;
                m.redraw();
                return;
            }
            pb2BookObjectId = info.pb2BookObjectId;
            bookName = info.bookName || '';
            gd = await workflowView(pb2BookObjectId);
            if (gd === null || gd.noWorkflow) {
                // The book resolves to a PB2 book, but no olio.pb.workflow row exists for it yet.
                // The graph is created at first render, so list the scenes.
                let scenes = await loadPictureBook(pb2BookObjectId);
                emptyState = noWorkflowYetState(scenes);
                loading = false;
                m.redraw();
                return;
            }
        }
        graphData = gd;
        positions = computePositions((gd && gd.nodes) || []);
        if (!graphData.nodes || graphData.nodes.length === 0) {
            // State (c): a workflow row exists but holds zero nodes — this book genuinely has
            // never been rendered. (Toolbar still shows the book name / "0 nodes".) Same two ways
            // forward as the no-workflow state: render in the reader, or build the scene nodes now.
            emptyState = {
                icon: 'draft',
                title: 'Nothing rendered yet',
                body: 'This book has a workflow but no scenes have been rendered yet. Render a '
                    + 'scene in the reader to populate the graph, or build the scene nodes now.',
                actions: true
            };
        }
    } catch (e) {
        error = 'Failed to load workflow graph: ' + (e.message || '');
    }
    loading = false;
    m.redraw();
}

// Neutral, informational empty-state panel (states a/b/c). Deliberately NOT the red `error` style —
// these are honest "nothing to draw" outcomes, not failures.
function renderEmptyState() {
    if (!emptyState) return null;
    let scenes = emptyState.scenes || [];
    return m('div', {
        class: 'pb-wf-empty',
        style: 'flex:1;display:flex;flex-direction:column;align-items:center;justify-content:center;'
            + 'text-align:center;padding:48px 24px;color:#64748b;overflow:auto;',
    }, [
        m('span', { class: 'material-symbols-outlined', style: 'font-size:56px;color:#cbd5e1;margin-bottom:12px;' },
            emptyState.icon || 'info'),
        m('div', { style: 'font-size:16px;font-weight:600;color:#334155;margin-bottom:8px;' }, emptyState.title),
        m('div', { style: 'font-size:13px;max-width:440px;line-height:1.6;' }, emptyState.body),
        scenes.length ? renderEmptyStateScenes(scenes) : null,
        emptyState.actions ? m('div', { class: 'pb-wf-empty-actions', style: 'display:flex;gap:8px;flex-wrap:wrap;justify-content:center;' }, [
            renderOpenToRenderButton(),
            // "Build graph" needs the PB2 book id (POST /{pb2Book}/graph/build); the PB1-only bridge
            // case (getBookInfo 404) has none, so it offers the reader handoff alone.
            pb2BookObjectId ? renderBuildGraphButton() : null
        ]) : null,
    ]);
}

// Scene list for the "no workflow yet" state: index + title only. Rendering is NOT offered per scene
// here — the reader's Render / Render all are the render entry points (renderOpenToRenderButton below).
function renderEmptyStateScenes(scenes) {
    return m('div', { class: 'pb-wf-empty-scenes', style: 'margin-top:20px;width:100%;max-width:560px;text-align:left;' }, [
        m('div', { style: 'font-size:12px;font-weight:600;color:#475569;margin-bottom:6px;' },
            scenes.length + ' extracted scene' + (scenes.length === 1 ? '' : 's')),
        m('ul', { style: 'list-style:none;margin:0;padding:0;border:1px solid #e2e8f0;border-radius:6px;background:#fff;' },
            scenes.map(function (s, i) {
                return m('li', {
                    key: s.objectId || i,
                    class: 'pb-wf-empty-scene',
                    style: 'display:flex;align-items:center;gap:10px;padding:6px 10px;'
                        + (i ? 'border-top:1px solid #f1f5f9;' : '')
                }, [
                    m('span', { style: 'font-size:12px;color:#94a3b8;width:2em;text-align:right;flex-shrink:0;' }, (i + 1) + '.'),
                    m('span', { class: 'pb-wf-empty-scene-title', style: 'flex:1;font-size:13px;color:#334155;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;' },
                        s.title || ('Scene ' + (i + 1)))
                ]);
            }))
    ]);
}

// The render action on the empty canvas: the V3 reader (/picture-book/v2/{pb2 book}), whose per-page
// Render / Render all create the graph on first use (P10-B) — the same place the book list's Edit pencil
// lands (features/pictureBook.js renderPb2EditButton → pictureBookFromId → tryResumeExistingBook handoff).
// The label says where it goes. The route id is what the handoff resumes with: the PB2 book id on a
// direct hit, the PB1 group id via the bridge (resolveBookGroupEither).
function renderOpenToRenderButton() {
    return m('button', {
        'data-wf-open-wizard': bookGroupObjectId,
        'data-wf-open-target': 'reader',
        class: 'mt-4 px-4 py-2 bg-purple-600 hover:bg-purple-700 text-white rounded text-sm flex items-center gap-1',
        title: 'Open this book in the reader — Render on a page or Render all creates the graph',
        onclick: function () {
            if (pb2BookObjectId) m.route.set('/picture-book/v2/' + pb2BookObjectId);
            else pictureBookFromId(bookGroupObjectId, bookName || '');
        }
    }, [
        m('span', { class: 'material-symbols-outlined text-sm' }, 'auto_stories'),
        'Open in reader to render'
    ]);
}

// P10-B 1: build the scene graph without rendering (POST /{book}/graph/build), so the canvas shows
// one RENDER_PLAN node per extracted scene before anything is sent to the SD server.
function renderBuildGraphButton() {
    return m('button', {
        'data-wf-build-graph': pb2BookObjectId,
        disabled: building,
        class: 'mt-4 px-4 py-2 border border-slate-300 hover:bg-slate-50 text-slate-700 rounded text-sm flex items-center gap-1'
            + (building ? ' opacity-60 cursor-wait' : ''),
        title: 'Create the workflow graph now (one node per extracted scene) without rendering',
        onclick: buildGraphNow
    }, [
        m('span', { class: 'material-symbols-outlined text-sm' }, building ? 'hourglass_top' : 'account_tree'),
        building ? 'Building…' : 'Build graph'
    ]);
}

async function selectNode(nodeOid) {
    if (selectedNodeId === nodeOid) {
        selectedNodeId = null;
        nodeDetails = null;
        m.redraw();
        return;
    }
    selectedNodeId = nodeOid;
    nodeDetails = null;
    nodeDetailsLoading = true;
    nodePlan = { nodeId: nodeOid, loading: false, open: false, plan: null, artifact: null, error: null };
    artifactUi = { showArchived: false, compare: [] };
    m.redraw();
    try {
        nodeDetails = await nodeView(pb2BookObjectId, nodeOid);
        resolveThumbs(nodeDetails && nodeDetails.artifacts);
    } catch (e) {
        page.toast('error', 'Failed to load node detail');
    }
    nodeDetailsLoading = false;
    m.redraw();
}

/** Re-read the selected node's detail (after a retention apply changed its artifacts). Keeps the strip's
 *  toggles but drops a compare pick that no longer exists. */
async function reloadNodeDetails() {
    if (!selectedNodeId || !pb2BookObjectId) return;
    nodeDetailsLoading = true;
    m.redraw();
    try {
        nodeDetails = await nodeView(pb2BookObjectId, selectedNodeId);
        resolveThumbs(nodeDetails && nodeDetails.artifacts);
        let known = {};
        Object.keys((nodeDetails && nodeDetails.artifacts) || {}).forEach(function (role) {
            (nodeDetails.artifacts[role] || []).forEach(function (a) { if (a && a.objectId) known[a.objectId] = true; });
        });
        artifactUi.compare = artifactUi.compare.filter(function (id) { return known[id]; });
    } catch (e) {
        page.toast('error', 'Failed to reload node detail');
    }
    nodeDetailsLoading = false;
    m.redraw();
}

/** "View plan" on the node detail panel: newest renderPlan artifact → GET /artifact → inspector. */
async function toggleNodePlan() {
    if (nodePlan.open) { nodePlan.open = false; m.redraw(); return; }
    nodePlan.open = true;
    if (nodePlan.plan || nodePlan.loading) { m.redraw(); return; }
    let nodeId = selectedNodeId;
    nodePlan.loading = true;
    nodePlan.error = null;
    m.redraw();
    try {
        let r = await loadNodePlan(pb2BookObjectId, nodeDetails && nodeDetails.artifacts);
        if (nodeId !== selectedNodeId) return;
        if (!r) throw new Error('This node has no render-plan artifact');
        if (!r.plan) throw new Error('The render-plan artifact ' + (r.artifact && r.artifact.objectId) + ' does not carry plan JSON');
        nodePlan.plan = r.plan;
        nodePlan.artifact = r.artifact;
    } catch (e) {
        if (nodeId !== selectedNodeId) return;
        nodePlan.error = (e && e.message) || 'Could not load the plan';
    }
    nodePlan.loading = false;
    m.redraw();
}

async function doPin(n) {
    if (pinLoading[n.objectId]) return;
    pinLoading[n.objectId] = true;
    m.redraw();
    try {
        let newPinned = !n.pinned;
        let result = await pinNode(pb2BookObjectId, n.objectId, newPinned);
        n.pinned = result.pinned;
        page.toast('success', result.pinned ? 'Node pinned' : 'Node unpinned');
    } catch (e) {
        page.toast('error', 'Pin failed: ' + e.message);
    }
    delete pinLoading[n.objectId];
    m.redraw();
}

async function doRegen(n) {
    if (regenLoading[n.objectId] || n.pinned) return;
    regenLoading[n.objectId] = true;
    m.redraw();
    try {
        await regenerateNode(pb2BookObjectId, n.objectId);
        // Mark stale locally so the badge updates immediately (graph reload would confirm)
        n.status = 'STALE';
        page.toast('success', 'Node marked for regeneration');
        // Reload the full graph to reflect cascaded staleness
        await loadGraph(bookGroupObjectId);
    } catch (e) {
        page.toast('error', 'Regenerate failed: ' + e.message);
    }
    delete regenLoading[n.objectId];
    m.redraw();
}

async function doTest(n) {
    if (testLoading[n.objectId] || n.pinned || n.executable === false) return;
    let nodeOid = n.objectId;
    let wasSelected = selectedNodeId === nodeOid;
    testLoading[nodeOid] = true;
    m.redraw();
    try {
        let result = await testNode(pb2BookObjectId, nodeOid);
        let revMsg = result.artifactRevision != null ? ' (rev ' + result.artifactRevision + ')' : '';
        let downMsg = result.downstreamMarked ? ' — ' + result.downstreamMarked + ' downstream marked stale' : '';
        page.toast('success', 'Executed' + revMsg + downMsg);
        await loadGraph(bookGroupObjectId);
        if (wasSelected) {
            // Re-select so the detail panel shows the new artifact
            await selectNode(nodeOid);
        }
    } catch (e) {
        page.toast('error', 'Test failed: ' + e.message);
    }
    delete testLoading[nodeOid];
    m.redraw();
}

async function doAddMembers() {
    let names = memberNames.split(/[\s,]+/).filter(Boolean);
    if (!names.length) return;
    try {
        let result = await addMembers(pb2BookObjectId, names, false);
        page.toast('success', 'Enrolled ' + result.enrolled + '/' + result.requested);
        // Dialog.close() runs the dialog's onClose, which clears memberDialog/memberNames.
        if (memberDialog) Dialog.close();
    } catch (e) {
        page.toast('error', 'Share failed: ' + e.message);
    }
    m.redraw();
}

// N3 — let the user choose the source manuscript (data.data) this chapter is cut from.
function openChapterSourcePicker() {
    ObjectPicker.open({
        type: 'data.data',
        title: 'Select the source manuscript for this chapter',
        onSelect: function (item) {
            if (!item) return;
            chapterSourceData = { objectId: item.objectId, name: item.name || 'Untitled' };
            // Selecting a new manuscript invalidates any previously detected ranges.
            boundaryRows = [];
            selectedBoundaryIdx = -1;
            boundaryError = null;
            m.redraw();
        }
    });
}

// N3 — detect chapter-heading boundaries for the chosen manuscript, as editable rows.
async function doDetectBoundaries() {
    if (!chapterSourceData || detectingBoundaries) return;
    detectingBoundaries = true;
    boundaryError = null;
    m.redraw();
    try {
        let ranges = await detectBoundaries(chapterSourceData.objectId);
        boundaryRows = (ranges || []).map(function (r) {
            return {
                startOffset: r.startOffset != null ? r.startOffset : 0,
                endOffset: r.endOffset != null ? r.endOffset : 0,
                title: r.title != null ? r.title : '',
            };
        });
        // Default selection: first row that carries a real heading (front-matter has none), else the first.
        if (boundaryRows.length) {
            let firstTitled = boundaryRows.findIndex(function (r) { return r.title && r.title.trim().length; });
            selectedBoundaryIdx = firstTitled >= 0 ? firstTitled : 0;
        } else {
            selectedBoundaryIdx = -1;
            boundaryError = 'No chapter boundaries detected — the document has no usable text or no headings. '
                + 'Add a range manually, or leave unselected to cover the whole document.';
        }
    } catch (e) {
        boundaryError = 'Boundary detection failed: ' + (e.message || '');
        boundaryRows = [];
        selectedBoundaryIdx = -1;
    }
    detectingBoundaries = false;
    m.redraw();
}

// N3 — manual-override helpers for the editable boundary list.
function addBoundaryRow() {
    let last = boundaryRows.length ? boundaryRows[boundaryRows.length - 1] : null;
    let start = last ? (last.endOffset || 0) : 0;
    boundaryRows.push({ startOffset: start, endOffset: start, title: '' });
    selectedBoundaryIdx = boundaryRows.length - 1;
    m.redraw();
}

function removeBoundaryRow(idx) {
    boundaryRows.splice(idx, 1);
    if (selectedBoundaryIdx === idx) selectedBoundaryIdx = -1;
    else if (selectedBoundaryIdx > idx) selectedBoundaryIdx -= 1;
    m.redraw();
}

async function doCreateChapter() {
    if (!chapterSlug.trim()) { page.toast('error', 'Slug is required'); return; }
    if (creatingChapter) return;
    // If a boundary row is selected, validate its span before sending.
    let opts = {};
    if (chapterSourceData) opts.sourceDataObjectId = chapterSourceData.objectId;
    if (selectedBoundaryIdx >= 0 && boundaryRows[selectedBoundaryIdx]) {
        let r = boundaryRows[selectedBoundaryIdx];
        let start = Math.round(Number(r.startOffset));
        let end = Math.round(Number(r.endOffset));
        if (!(end > start)) {
            page.toast('error', 'Selected range is invalid: endOffset must be greater than startOffset');
            return;
        }
        opts.sourceRange = { startOffset: start, endOffset: end, title: (r.title || '').trim() || null };
    }
    creatingChapter = true;
    m.redraw();
    try {
        let result = await createChapter(pb2BookObjectId, chapterSlug.trim(), chapterTitle.trim() || null,
            null, null, opts);
        page.toast('success', 'Chapter created: ' + result.slug);
        // Dialog.close() runs the dialog's onClose → resetChapterDialogState().
        if (chapterDialog) Dialog.close(); else resetChapterDialogState();
    } catch (e) {
        page.toast('error', 'Chapter failed: ' + e.message);
        creatingChapter = false;
    }
    m.redraw();
}

// ── SVG edges ─────────────────────────────────────────────────────────

function renderEdges() {
    if (!graphData || !graphData.edges) return null;
    let elements = [];
    for (let e of graphData.edges) {
        let src = e.sourceNodeObjectId;
        let dst = e.consumerObjectId;
        if (!src || !dst) continue;
        let sp = positions[src];
        let dp = positions[dst];
        if (!sp || !dp) continue;
        let x1 = sp.x + CARD_W, y1 = sp.y + CARD_H / 2;
        let x2 = dp.x, y2 = dp.y + CARD_H / 2;
        let cx = (x1 + x2) / 2;
        let mx = (x1 + x2) / 2;
        let my = (y1 + y2) / 2;
        let edgeKey = e.objectId || (src + '-' + dst);
        elements.push(m('path', {
            key: edgeKey,
            d: 'M' + x1 + ',' + y1 + ' C' + cx + ',' + y1 + ' ' + cx + ',' + y2 + ' ' + x2 + ',' + y2,
            fill: 'none',
            stroke: '#94a3b8',
            'stroke-width': '1.5',
            opacity: '0.6',
            style: 'pointer-events:none;',
        }));
        // Delete button at curve midpoint — only when binding has a known objectId
        if (e.objectId) {
            let bindingId = e.objectId;
            elements.push(m('g', {
                key: 'del-' + edgeKey,
                style: 'pointer-events:auto;cursor:pointer;',
                onclick: function () { doDeleteBinding(bindingId); },
            }, [
                m('circle', { cx: mx, cy: my, r: 7, fill: '#fff', stroke: '#ef4444', 'stroke-width': 1.5 }),
                m('text', {
                    x: mx, y: my + 4,
                    'text-anchor': 'middle',
                    'font-size': '10',
                    fill: '#ef4444',
                    style: 'user-select:none;',
                }, '×'),
            ]));
        }
    }
    let sz = canvasSize();
    return m('svg', {
        style: 'position:absolute;top:0;left:0;pointer-events:none;',
        width: sz.w,
        height: sz.h,
    }, elements);
}

// ── Node cards ────────────────────────────────────────────────────────

/**
 * Which artifact of a role list the card thumbnail shows: the selected one, else the newest. The
 * node view lists a role's chain ascending by revision (PbArtifactUtil.listChain), and V3 keeps
 * every revision as history, so list[0] would show the OLDEST render when nothing is selected yet.
 * Newest = highest `revision` when the entries carry one, else the last element.
 */
function pickThumbArtifact(list) {
    if (!Array.isArray(list) || !list.length) return null;
    let sel = list.find(function (a) { return a && a.selected; });
    if (sel) return sel;
    let best = null;
    list.forEach(function (a) {
        if (!a) return;
        if (!best) { best = a; return; }
        let ra = Number(a.revision), rb = Number(best.revision);
        if (isFinite(ra) && isFinite(rb) ? ra >= rb : true) best = a;
    });
    return best;
}

function renderArtifactThumb(artifacts) {
    if (!artifacts) return null;
    for (let role of Object.keys(artifacts)) {
        let list = artifacts[role];
        if (!list || !list.length) continue;
        let art = pickThumbArtifact(list);
        if (!art) continue;
        let url = art.mimeType && String(art.mimeType).startsWith('image/') ? imageUrl(art.dataObjectId) : null;
        if (url) {
            return m('img', Object.assign({
                'data-testid': 'pbwf-node-thumb',
                src: url,
                style: 'width:40px;height:40px;object-fit:cover;border-radius:4px;flex-shrink:0;cursor:pointer;',
                loading: 'lazy',
            }, imageViewAttrs(url, role + ' r' + (art.revision != null ? art.revision : '?'))));
        }
    }
    return null;
}

function renderNodeCard(n) {
    let p = positions[n.objectId];
    if (!p) return null;
    let status = (n.status || n.storedStatus || 'UNKNOWN').toUpperCase();
    let selected = selectedNodeId === n.objectId;
    let details = (selected && nodeDetails) ? nodeDetails : null;
    let thumb = details ? renderArtifactThumb(details.artifacts) : null;
    let accent = typeAccent(n);

    return m('div', {
        key: n.objectId,
        'data-node-id': n.objectId,
        'data-node-type': (n.nodeType || '').toLowerCase(),
        style: [
            'position:absolute',
            'left:' + p.x + 'px',
            'top:' + p.y + 'px',
            'width:' + CARD_W + 'px',
            'background:var(--card-bg,#fff)',
            'border:2px solid ' + (selected ? '#3b82f6' : (accent ? accent.color : '#e2e8f0')),
            'border-radius:8px',
            'padding:8px',
            'box-shadow:0 1px 4px rgba(0,0,0,.1)',
            'cursor:pointer',
            'user-select:none',
            'box-sizing:border-box',
        ].join(';'),
        onclick: function (e) { e.stopPropagation(); selectNode(n.objectId); },
        onmousedown: function (e) { onNodeMouseDown(e, n.objectId); },
    }, [
        // Input port — left edge (drop target for incoming bindings)
        m('div', {
            'data-port-in': n.objectId,
            style: 'position:absolute;left:-6px;top:50%;transform:translateY(-50%);width:12px;height:12px;border-radius:50%;background:#34d399;cursor:crosshair;z-index:10;',
            title: 'Drop here to receive binding',
            onmouseup: function (e) { endEdgeDrag(e, n.objectId); },
        }),
        // Output port — right edge (drag source for outgoing bindings)
        m('div', {
            'data-port-out': n.objectId,
            style: 'position:absolute;right:-6px;top:50%;transform:translateY(-50%);width:12px;height:12px;border-radius:50%;background:#818cf8;cursor:crosshair;z-index:10;',
            title: 'Drag to create binding',
            onmousedown: function (e) { startEdgeDrag(e, n.objectId); },
        }),
        // Header: handle + status badge
        m('div', { style: 'display:flex;align-items:center;gap:6px;margin-bottom:6px;' }, [
            m('span', {
                style: [
                    'font-size:10px;font-weight:700;padding:2px 6px;border-radius:9999px;color:#fff;flex-shrink:0;',
                    'background:' + statusColor(status),
                ].join(''),
            }, status),
            accent ? m('span', {
                'data-testid': 'pb-canvas-type-accent',
                style: 'font-size:9px;font-weight:700;padding:1px 5px;border-radius:9999px;flex-shrink:0;color:#fff;background:' + accent.color,
            }, accent.label) : null,
            m('span', { style: 'font-size:11px;color:#374151;font-weight:600;overflow:hidden;white-space:nowrap;text-overflow:ellipsis;' },
                n.handle || n.nodeType || '?'),
        ]),

        // Thumb (when node selected and detail loaded)
        thumb ? m('div', { style: 'margin-bottom:6px;' }, thumb) : null,

        // Stale indicator
        status === 'STALE' ? m('div', { style: 'font-size:10px;color:#d97706;margin-bottom:4px;' }, '⚠ Stale — inputs changed') : null,

        // Actions row
        m('div', { style: 'display:flex;gap:4px;margin-top:4px;flex-wrap:wrap;align-items:center;' }, [
            // Pin toggle
            m('button', {
                title: n.pinned ? 'Unpin' : 'Pin',
                style: [
                    'border:none;background:none;cursor:pointer;padding:2px 4px;border-radius:4px;font-size:14px;',
                    n.pinned ? 'color:#f59e0b;' : 'color:#94a3b8;',
                ].join(''),
                onclick: function (e) { e.stopPropagation(); doPin(n); },
                disabled: !!pinLoading[n.objectId],
            }, pinLoading[n.objectId] ? '…' : (n.pinned ? '📌' : '📍')),

            // Test button — execute this node against the SD/LLM backend right now.
            // Only for node types the backend can drive singly (graph DTO `executable`, from
            // PbNodeExecutor.EXECUTABLE_TYPES); the rest would 501. An older server that omits the
            // flag keeps the old behaviour.
            !n.pinned && n.executable !== false ? m('button', {
                title: 'Execute this node now',
                style: [
                    'border:1px solid #6366f1;border-radius:4px;padding:1px 6px;cursor:pointer;',
                    'font-size:11px;color:#6366f1;background:none;',
                    testLoading[n.objectId] ? 'opacity:.6;' : '',
                ].join(''),
                onclick: function (e) { e.stopPropagation(); doTest(n); },
                disabled: !!testLoading[n.objectId],
            }, testLoading[n.objectId] ? '…' : '▶ Test') : null,

            // Regenerate (mark stale) — for DONE and DONE_UNVERIFIED, not pinned
            (status === 'DONE' || status === 'DONE_UNVERIFIED') && !n.pinned ? m('button', {
                title: 'Mark stale for regeneration',
                style: 'border:none;background:none;cursor:pointer;padding:2px 4px;border-radius:4px;font-size:14px;color:#6b7280;',
                onclick: function (e) { e.stopPropagation(); doRegen(n); },
                disabled: !!regenLoading[n.objectId],
            }, regenLoading[n.objectId] ? '…' : '🔄') : null,

            // Scene index chip
            n.sceneIndex != null ? m('span', {
                style: 'font-size:10px;color:#64748b;padding:1px 5px;border-radius:9999px;background:#f1f5f9;margin-left:auto;',
            }, 'S' + n.sceneIndex) : null,
        ]),
    ]);
}

// ── Artifact history panel (inside node detail panel) ─────────────────
// V3 §23 (P6-4): one role's chain grouped by attempt (groupArtifactsByAttempt), newest attempt first,
// variants in variantIndex order. Tile border/tint follows the review state: selected = blue, APPROVED =
// green, REJECTED = grey, ARCHIVED = dashed + dimmed and hidden until "Show archived (n)". Clicking a tile
// adds it to the two-up compare pane (max two; a third pick replaces the oldest).

/** Border colour + opacity for one artifact tile, by selection then review status. */
function artifactTileStyle(art) {
    let st = String(art.reviewStatus || '').toUpperCase();
    if (art.selected) return { border: '2px solid #3b82f6', opacity: '1' };
    if (st === 'APPROVED') return { border: '2px solid #16a34a', opacity: '1' };
    if (st === 'ARCHIVED') return { border: '2px dashed #cbd5e1', opacity: '.55' };
    if (st === 'REJECTED') return { border: '2px solid #9ca3af', opacity: '.7' };
    return { border: '2px solid #e2e8f0', opacity: '1' };
}

/** Pure: one-line tooltip for a tile — rev, variant, seed, status, archive/bytes facts, then the QA verdict + its findings (§17). */
function artifactTileTitle(art) {
    let bits = ['Rev ' + (art.revision != null ? art.revision : '?')];
    if (art.attempt != null) bits.push('v' + art.variantIndex);
    if (art.seed != null) bits.push('seed ' + art.seed);
    if (art.selected) bits.push('current');
    if (art.reviewStatus) bits.push(String(art.reviewStatus).toLowerCase());
    if (art.archivedAt) bits.push('archived ' + art.archivedAt);
    if (art.bytesDeleted) bits.push('bytes deleted');
    let line = bits.join(' · ');
    if (art.qa) {
        line += ' · qa ' + String(art.qa.result).toLowerCase() + (art.qa.provider ? ' (' + art.qa.provider + ')' : '');
        let findings = qaFindings(art.qa);
        if (findings.length) line += '\n' + findings.join('\n');
    }
    return line;
}

/** The ✓ / ⚠ / ✗ / ? verdict badge overlaid bottom-right of a judged tile's thumbnail; null for an unjudged image. */
function renderArtifactQaBadge(art) {
    let badge = qaBadge(art.qa);
    if (!badge) return null;
    return m('span', {
        'data-testid': 'pbwf-art-qa-badge',
        'data-qa-result': badge.result,
        title: badge.label,
        style: 'position:absolute;bottom:2px;right:2px;font-size:10px;font-weight:700;line-height:1;border-radius:9999px;padding:2px 4px;color:' + badge.color + ';background:' + badge.bg + ';'
    }, badge.glyph);
}

function toggleCompare(objectId) {
    let idx = artifactUi.compare.indexOf(objectId);
    if (idx >= 0) artifactUi.compare.splice(idx, 1);
    else {
        artifactUi.compare.push(objectId);
        while (artifactUi.compare.length > 2) artifactUi.compare.shift();
    }
    m.redraw();
}

function renderArtifactTile(art) {
    let tile = artifactTileStyle(art);
    let compareIdx = artifactUi.compare.indexOf(art.objectId);
    let url = art.dataObjectId && art.mimeType && String(art.mimeType).startsWith('image/') ? imageUrl(art.dataObjectId) : null;
    return m('div', {
        key: art.objectId,
        'data-testid': 'pbwf-art-tile',
        'data-artifact-id': art.objectId,
        'data-variant-index': art.variantIndex,
        'data-review-status': String(art.reviewStatus || '').toLowerCase(),
        'data-compare': compareIdx >= 0 ? String(compareIdx + 1) : undefined,
        'data-qa-result': art.qa ? art.qa.result : undefined,
        style: 'display:flex;flex-direction:column;align-items:center;width:60px;cursor:pointer;',
        title: artifactTileTitle(art),
        onclick: function (e) { e.stopPropagation(); toggleCompare(art.objectId); }
    }, [
        m('div', {
            style: [
                'position:relative;border:' + tile.border + ';border-radius:6px;overflow:hidden;opacity:' + tile.opacity + ';',
                compareIdx >= 0 ? 'box-shadow:0 0 0 2px #f59e0b;' : ''
            ].join('')
        }, [
            url
                ? m('img', {
                    src: url,
                    style: 'width:56px;height:56px;object-fit:cover;display:block;',
                    loading: 'lazy',
                })
                : m('div', { style: 'width:56px;height:56px;display:flex;flex-direction:column;align-items:center;justify-content:center;font-size:10px;color:#64748b;text-align:center;line-height:1.1;' },
                    art.bytesDeleted
                        ? [m('span', { 'data-testid': 'pbwf-art-bytes-deleted', style: 'font-size:9px;color:#b45309;font-weight:600;' }, 'bytes'), m('span', { style: 'font-size:9px;color:#b45309;font-weight:600;' }, 'deleted')]
                        : 'r' + (art.revision != null ? art.revision : '?')),
            compareIdx >= 0 ? m('span', { style: 'position:absolute;top:2px;right:2px;background:#f59e0b;color:#fff;font-size:9px;font-weight:700;border-radius:9999px;padding:0 5px;' }, compareIdx === 0 ? 'A' : 'B') : null,
            art.selected ? m('span', { style: 'position:absolute;top:2px;left:2px;background:#3b82f6;color:#fff;font-size:9px;border-radius:9999px;padding:0 4px;' }, '●') : null,
            renderArtifactQaBadge(art),
        ]),
        m('div', { style: 'font-size:9px;color:#64748b;margin-top:2px;white-space:nowrap;overflow:hidden;text-overflow:ellipsis;max-width:60px;' }, [
            art.attempt != null ? m('span', { 'data-testid': 'pbwf-art-variant-badge', style: 'font-weight:600;color:#374151;' }, 'v' + art.variantIndex) : m('span', { style: 'font-weight:600;color:#374151;' }, 'r' + (art.revision != null ? art.revision : '?')),
            art.seed != null ? m('span', { 'data-testid': 'pbwf-art-seed-badge', title: 'seed ' + art.seed }, ' · s' + art.seed) : null,
        ]),
    ]);
}

function renderArtifactHistory(role, list) {
    if (!list || !list.length) return null;
    let grouped = groupArtifactsByAttempt(list);
    let groups = grouped.attempts.filter(function (g) {
        return artifactUi.showArchived || g.variants.some(function (a) { return !isArchivedArtifact(a); });
    });
    return m('div', { 'data-testid': 'pbwf-art-role', 'data-role': role, style: 'margin-bottom:8px;' }, [
        m('div', { style: 'display:flex;align-items:center;justify-content:space-between;margin-bottom:4px;' }, [
            m('span', { style: 'font-size:11px;font-weight:600;color:#374151;text-transform:capitalize;' }, role),
            grouped.archivedCount > 0 ? m('button', {
                'data-testid': 'pbwf-art-archived-toggle',
                style: 'border:none;background:none;cursor:pointer;font-size:10px;color:#6366f1;padding:0;',
                onclick: function (e) { e.stopPropagation(); artifactUi.showArchived = !artifactUi.showArchived; m.redraw(); }
            }, artifactUi.showArchived ? 'Hide archived (' + grouped.archivedCount + ')' : 'Show archived (' + grouped.archivedCount + ')') : null,
        ]),
        groups.length ? groups.map(function (g) {
            let variants = g.variants.filter(function (a) { return artifactUi.showArchived || !isArchivedArtifact(a); });
            return m('div', { key: g.attempt != null ? 'a:' + g.attempt : 'r:' + g.variants[0].objectId, 'data-testid': 'pbwf-art-attempt', 'data-attempt': g.attempt || '', style: 'margin-bottom:6px;' }, [
                m('div', { style: 'font-size:10px;color:#64748b;margin-bottom:3px;' }, g.label),
                m('div', { style: 'display:flex;gap:6px;flex-wrap:wrap;' }, variants.map(renderArtifactTile)),
            ]);
        }) : m('div', { style: 'font-size:10px;color:#94a3b8;' }, 'All ' + grouped.archivedCount + ' archived'),
    ]);
}

/** Two-up compare pane for the (up to) two tiles picked from the strip; null when nothing is picked. */
function renderArtifactCompare() {
    if (!artifactUi.compare.length || !nodeDetails || !nodeDetails.artifacts) return null;
    let byId = {};
    Object.keys(nodeDetails.artifacts).forEach(function (role) {
        (nodeDetails.artifacts[role] || []).forEach(function (a) { if (a && a.objectId) byId[a.objectId] = Object.assign({ role: role }, normalizeArtifact(a)); });
    });
    let picks = artifactUi.compare.map(function (id) { return byId[id]; }).filter(Boolean);
    if (!picks.length) return null;
    return m('div', { 'data-testid': 'pbwf-art-compare', style: 'margin:6px 0 10px;padding:6px;border:1px solid #fde68a;background:#fffbeb;border-radius:6px;' }, [
        m('div', { style: 'display:flex;align-items:center;justify-content:space-between;margin-bottom:4px;' }, [
            m('span', { style: 'font-size:11px;font-weight:600;color:#92400e;' }, 'Compare'),
            m('button', {
                'data-testid': 'pbwf-art-compare-clear',
                style: 'border:none;background:none;cursor:pointer;font-size:10px;color:#92400e;padding:0;',
                onclick: function (e) { e.stopPropagation(); artifactUi.compare = []; m.redraw(); }
            }, 'Clear'),
        ]),
        m('div', { style: 'display:flex;gap:6px;' }, picks.map(function (a, i) {
            let isImage = !!(a.dataObjectId && a.mimeType && String(a.mimeType).startsWith('image/'));
            let url = isImage ? imageUrl(a.dataObjectId) : null;
            return m('div', { key: a.objectId, 'data-testid': 'pbwf-art-compare-item', style: 'flex:1;min-width:0;' }, [
                url
                    ? m('img', Object.assign({ 'data-testid': 'pbwf-art-compare-image', src: url, style: 'width:100%;aspect-ratio:1;object-fit:contain;background:#fff;border:1px solid #e2e8f0;border-radius:4px;display:block;cursor:pointer;' }, imageViewAttrs(url, a.role + ' r' + (a.revision != null ? a.revision : '?'))))
                    : m('div', { style: 'width:100%;aspect-ratio:1;display:flex;align-items:center;justify-content:center;font-size:10px;color:#64748b;background:#fff;border:1px solid #e2e8f0;border-radius:4px;' },
                        a.bytesDeleted ? 'bytes deleted' : isImage ? '' : (a.artifactType || 'no image')),
                m('div', { style: 'font-size:9px;color:#374151;margin-top:2px;word-break:break-word;' }, [
                    m('b', (i === 0 ? 'A ' : 'B ') + a.role + ' r' + (a.revision != null ? a.revision : '?')),
                    a.attempt != null ? ' v' + a.variantIndex : '',
                    a.seed != null ? ' · seed ' + a.seed : '',
                    a.reviewStatus ? ' · ' + String(a.reviewStatus).toLowerCase() : '',
                    a.byteLength ? ' · ' + formatBytes(a.byteLength) : '',
                    a.qa ? m('span', { 'data-testid': 'pbwf-art-compare-qa', 'data-qa-result': a.qa.result, title: qaFindings(a.qa).join('\n') }, ' · qa ' + String(a.qa.result).toLowerCase()) : '',
                ]),
            ]);
        })),
        picks.length < 2 ? m('div', { style: 'font-size:10px;color:#92400e;margin-top:4px;' }, 'Pick a second tile to compare') : null,
    ]);
}

function renderNodeDetailPanel() {
    if (!selectedNodeId) return null;
    let n = graphData && graphData.nodes && graphData.nodes.find(function (x) { return x.objectId === selectedNodeId; });
    if (!n) return null;

    // In the Edit workspace the canvas sits under the book header and the section toolbar, so a viewport-fixed panel
    // (top:80px) would cover the toolbar's right end (the Retention button — §6.C 212 n, unavoidable there at any
    // width). Embedded, the panel is anchored to the canvas area instead (its body wrapper is position:relative).
    return m('div', {
        'data-testid': 'pbwf-node-panel',
        style: [
            canvasEmbedded
                ? 'position:absolute;right:16px;top:16px;width:280px;max-height:calc(100% - 32px);'
                : 'position:fixed;right:16px;top:80px;width:280px;max-height:calc(100vh - 120px);',
            'background:var(--card-bg,#fff);border:1px solid #e2e8f0;border-radius:10px;',
            // Embedded it sits below the dialog stack (dialogCore z-40+): a side panel must never cover a modal's buttons
            // (the Retention dialog's Scan / Apply did — e2e pictureBookVariants, 2026-11-19).
            'box-shadow:0 4px 16px rgba(0,0,0,.12);overflow-y:auto;padding:16px;z-index:' + (canvasEmbedded ? '20' : '200') + ';',
        ].join(''),
    }, [
        m('div', { style: 'display:flex;align-items:center;justify-content:space-between;margin-bottom:12px;' }, [
            m('span', { style: 'font-weight:700;font-size:14px;color:#111;' }, n.handle || n.nodeType),
            m('button', {
                style: 'border:none;background:none;cursor:pointer;font-size:16px;color:#94a3b8;',
                onclick: function () { selectedNodeId = null; nodeDetails = null; m.redraw(); }
            }, '×'),
        ]),

        m('div', { style: 'margin-bottom:8px;' }, [
            m('span', {
                style: 'font-size:11px;font-weight:700;padding:2px 8px;border-radius:9999px;color:#fff;background:' + statusColor(n.status || n.storedStatus),
            }, (n.status || n.storedStatus || 'UNKNOWN').toUpperCase()),
            n.pinned ? m('span', { style: 'margin-left:6px;font-size:11px;color:#f59e0b;' }, '📌 Pinned') : null,
        ]),

        n.lastError ? m('div', { style: 'font-size:11px;color:#dc2626;background:#fef2f2;border-radius:4px;padding:6px;margin-bottom:8px;word-break:break-word;' },
            n.lastError) : null,

        nodeDetailsLoading ? m('div', { style: 'font-size:12px;color:#64748b;' }, 'Loading…') : null,

        nodeDetails && nodeDetails.artifacts
            ? m('div', { 'data-testid': 'pbwf-art-history', style: 'margin-top:8px;' }, [
                m('div', { style: 'font-size:12px;font-weight:600;color:#374151;margin-bottom:6px;' }, 'Artifact Revisions'),
                renderArtifactCompare(),
                Object.keys(nodeDetails.artifacts).map(function (role) {
                    return renderArtifactHistory(role, nodeDetails.artifacts[role]);
                }),
            ])
            : null,

        // V3 (P2-9): the newest renderPlan artifact, read in full and shown through the shared inspector.
        nodeDetails && nodeDetails.artifacts && Array.isArray(nodeDetails.artifacts.renderPlan) && nodeDetails.artifacts.renderPlan.length
            ? m('div', { 'data-testid': 'pbwf-node-plan', style: 'margin-top:8px;' }, [
                m('button', {
                    'data-testid': 'pbwf-node-plan-toggle',
                    style: 'border:1px solid #6366f1;border-radius:4px;padding:1px 6px;cursor:pointer;font-size:11px;color:#6366f1;background:none;',
                    disabled: nodePlan.loading,
                    onclick: function (e) { e.stopPropagation(); toggleNodePlan(); }
                }, nodePlan.loading ? 'Loading plan…' : (nodePlan.open ? 'Hide plan' : 'View plan')),
                nodePlan.open && nodePlan.error ? m('div', { 'data-testid': 'pbwf-node-plan-error', style: 'font-size:11px;color:#dc2626;margin-top:4px;word-break:break-word;' }, nodePlan.error) : null,
                nodePlan.open && nodePlan.plan ? m('div', { style: 'margin-top:6px;' }, [
                    nodePlan.artifact ? m('div', { style: 'font-size:10px;color:#64748b;margin-bottom:4px;' }, 'rev ' + (nodePlan.artifact.revision != null ? nodePlan.artifact.revision : '?') + ' · ' + (nodePlan.artifact.objectId || '')) : null,
                    // §17 / P8-5: the newest attempt's QA reports ride on the image summaries nodeView already returned.
                    m(PbPlanInspector, { plan: nodePlan.plan, qa: qaReportsForNewestAttempt(nodeDetails.artifacts) })
                ]) : null
            ])
            : null,

        nodeDetails && nodeDetails.bindings && nodeDetails.bindings.length
            ? m('div', { style: 'margin-top:8px;' }, [
                m('div', { style: 'font-size:12px;font-weight:600;color:#374151;margin-bottom:6px;' }, 'Bindings'),
                nodeDetails.bindings.map(function (b) {
                    return m('div', {
                        key: b.objectId,
                        style: 'font-size:11px;color:#374151;padding:3px 0;border-bottom:1px solid #f1f5f9;',
                    }, [
                        m('span', { style: 'font-weight:600;' }, b.role || '?'),
                        ' — ',
                        m('span', { style: 'color:' + (b.required ? '#dc2626' : '#6b7280') + ';' },
                            b.required ? 'required' : 'optional'),
                    ]);
                }),
            ])
            : null,
    ]);
}

// ── Dialogs ───────────────────────────────────────────────────────────

// Body of the Share Book dialog (re-rendered every redraw via Dialog's content:{view} contract).
function renderMemberDialogContent() {
    return m('div', { 'data-share-dialog': true }, [
        m('p', { style: 'font-size:12px;color:#64748b;margin-bottom:8px;' }, 'Enter usernames (comma- or space-separated) to grant Writer access:'),
        m('textarea', {
            style: 'width:100%;border:1px solid #e2e8f0;border-radius:6px;padding:8px;font-size:13px;resize:none;box-sizing:border-box;',
            rows: 3,
            placeholder: 'user1, user2',
            value: memberNames,
            oninput: function (e) { memberNames = e.target.value; },
        }),
    ]);
}

function openMemberDialog() {
    if (memberDialog) return;
    memberDialog = true;
    memberNames = '';
    Dialog.open({
        title: 'Share Book',
        size: 'sm',
        closable: true,
        content: { view: renderMemberDialogContent },
        actions: [
            { label: 'Cancel', icon: 'cancel', onclick: function () { Dialog.close(); } },
            { label: 'Share', icon: 'share', primary: true, onclick: function () { doAddMembers(); }, attrs: { 'data-share-submit': true } },
        ],
        onClose: function () { memberDialog = false; memberNames = ''; },
    });
}

// N3 — one editable boundary row (radio-select + title + start/end offsets + char length).
function renderBoundaryRow(r, idx) {
    let selected = selectedBoundaryIdx === idx;
    let len = (Number(r.endOffset) || 0) - (Number(r.startOffset) || 0);
    let isFrontMatter = !(r.title && r.title.trim().length);
    return m('div', {
        key: idx,
        'data-boundary-row': idx,
        style: [
            'display:flex;align-items:center;gap:6px;padding:6px;border-radius:6px;margin-bottom:4px;',
            'border:1px solid ' + (selected ? '#3b82f6' : '#e2e8f0'),
            selected ? 'background:#eff6ff;' : '',
        ].join(''),
    }, [
        m('input', {
            type: 'radio',
            name: 'pb-boundary-select',
            checked: selected,
            'data-boundary-select': idx,
            onchange: function () { selectedBoundaryIdx = idx; m.redraw(); },
            style: 'flex-shrink:0;cursor:pointer;',
        }),
        m('input', {
            type: 'text',
            'data-boundary-title': idx,
            value: r.title || '',
            placeholder: isFrontMatter ? '(front matter)' : 'Chapter title',
            oninput: function (e) { r.title = e.target.value; },
            style: 'flex:1;min-width:0;border:1px solid #e2e8f0;border-radius:4px;padding:4px 6px;font-size:12px;'
                + (isFrontMatter ? 'color:#94a3b8;font-style:italic;' : ''),
        }),
        m('input', {
            type: 'number',
            'data-boundary-start': idx,
            value: r.startOffset,
            title: 'startOffset (inclusive)',
            oninput: function (e) { r.startOffset = e.target.value === '' ? '' : parseInt(e.target.value, 10); },
            style: 'width:74px;border:1px solid #e2e8f0;border-radius:4px;padding:4px 6px;font-size:12px;',
        }),
        m('input', {
            type: 'number',
            'data-boundary-end': idx,
            value: r.endOffset,
            title: 'endOffset (exclusive)',
            oninput: function (e) { r.endOffset = e.target.value === '' ? '' : parseInt(e.target.value, 10); },
            style: 'width:74px;border:1px solid #e2e8f0;border-radius:4px;padding:4px 6px;font-size:12px;',
        }),
        m('span', {
            style: 'font-size:10px;color:#64748b;width:64px;text-align:right;flex-shrink:0;',
            title: 'character length',
        }, (len > 0 ? len.toLocaleString() : '0') + ' ch'),
        m('button', {
            title: 'Remove this range',
            'data-boundary-remove': idx,
            style: 'border:none;background:none;cursor:pointer;color:#ef4444;font-size:14px;flex-shrink:0;',
            onclick: function () { removeBoundaryRow(idx); },
        }, '×'),
    ]);
}

// Body of the New Chapter dialog (re-rendered every redraw via Dialog's content:{view} contract).
function renderChapterDialogContent() {
    return m('div', { 'data-chapter-dialog': true }, [
        m('label', { style: 'font-size:12px;font-weight:600;color:#374151;' }, 'Slug (URL-safe, unique)'),
        m('input', {
            style: 'width:100%;border:1px solid #e2e8f0;border-radius:6px;padding:8px;font-size:13px;box-sizing:border-box;margin-bottom:10px;',
            placeholder: 'my-chapter-2',
            value: chapterSlug,
            oninput: function (e) { chapterSlug = e.target.value; },
        }),
        m('label', { style: 'font-size:12px;font-weight:600;color:#374151;' }, 'Title (optional)'),
        m('input', {
            style: 'width:100%;border:1px solid #e2e8f0;border-radius:6px;padding:8px;font-size:13px;box-sizing:border-box;margin-bottom:14px;',
            placeholder: 'Chapter Two',
            value: chapterTitle,
            oninput: function (e) { chapterTitle = e.target.value; },
        }),

        // N3 — source manuscript + boundary review
        m('div', { style: 'border-top:1px solid #f1f5f9;padding-top:12px;' }, [
            m('label', { style: 'font-size:12px;font-weight:600;color:#374151;' }, 'Source manuscript (optional)'),
            m('div', { style: 'font-size:11px;color:#64748b;margin-bottom:6px;' },
                'Pick the document this chapter is cut from, then detect its chapter boundaries and select the range for this chapter.'),
            m('div', { style: 'display:flex;gap:8px;align-items:center;margin-bottom:10px;' }, [
                m('button', {
                    'data-pick-source': true,
                    style: 'border:1px solid #3b82f6;color:#3b82f6;background:none;border-radius:6px;padding:6px 12px;cursor:pointer;font-size:12px;',
                    onclick: openChapterSourcePicker,
                }, chapterSourceData ? '📄 Change manuscript' : '📄 Choose manuscript'),
                chapterSourceData ? m('span', {
                    style: 'font-size:12px;color:#334155;overflow:hidden;white-space:nowrap;text-overflow:ellipsis;',
                    title: chapterSourceData.name,
                }, chapterSourceData.name) : null,
            ]),

            chapterSourceData ? m('div', { style: 'margin-bottom:10px;' }, [
                m('button', {
                    'data-detect-boundaries': true,
                    style: 'border:1px solid #a855f7;color:#7c3aed;background:none;border-radius:6px;padding:6px 12px;cursor:pointer;font-size:12px;'
                        + (detectingBoundaries ? 'opacity:.6;' : ''),
                    disabled: detectingBoundaries,
                    onclick: doDetectBoundaries,
                }, detectingBoundaries ? 'Detecting…' : '🔍 Detect chapter boundaries'),
            ]) : null,

            boundaryError ? m('div', {
                style: 'font-size:11px;color:#b45309;background:#fffbeb;border:1px solid #fde68a;border-radius:6px;padding:8px;margin-bottom:8px;',
            }, boundaryError) : null,

            (chapterSourceData && boundaryRows.length) ? m('div', { style: 'margin-bottom:8px;' }, [
                m('div', { style: 'display:flex;align-items:center;justify-content:space-between;margin-bottom:6px;' }, [
                    m('span', { style: 'font-size:12px;font-weight:600;color:#374151;' },
                        'Detected ranges — edit titles/offsets, select this chapter’s range'),
                ]),
                m('div', { 'data-boundary-list': true }, boundaryRows.map(function (r, i) { return renderBoundaryRow(r, i); })),
                m('button', {
                    'data-add-boundary': true,
                    style: 'border:1px dashed #cbd5e1;color:#64748b;background:none;border-radius:6px;padding:4px 10px;cursor:pointer;font-size:11px;margin-top:4px;',
                    onclick: addBoundaryRow,
                }, '+ Add range'),
                selectedBoundaryIdx < 0 ? m('div', { style: 'font-size:11px;color:#64748b;margin-top:6px;' },
                    'No range selected — the chapter will cover the whole manuscript.') : null,
            ]) : null,
        ]),
    ]);
}

// Footer actions for the New Chapter dialog. Built as {view} so the Create label/disabled state
// tracks `creatingChapter` without reopening the dialog.
function chapterDialogActions() {
    return [
        { label: 'Cancel', icon: 'cancel', onclick: function () { Dialog.close(); } },
        {
            label: creatingChapter ? 'Creating…' : 'Create',
            icon: 'add',
            primary: true,
            disabled: creatingChapter,
            onclick: function () { doCreateChapter(); },
            attrs: { 'data-create-chapter': true },
        },
    ];
}

function openChapterDialog() {
    if (chapterDialog) return;
    resetChapterDialogState();
    chapterDialog = true;
    Dialog.open({
        title: 'New Chapter',
        size: 'lg',
        closable: true,
        content: { view: renderChapterDialogContent },
        actions: { view: chapterDialogActions },
        // Any close path (Cancel, X, backdrop, Escape, or Dialog.close() after a successful create)
        // resets the chapter form state — the same reset the old hand-rolled Cancel/backdrop did.
        onClose: function () { resetChapterDialogState(); },
    });
}

// ── Variant retention dialog (V3 §23, P6-4) ───────────────────────────
// Book-scoped dry run → apply over GET/POST /{book}/retention[/apply]. The dialog never applies without a
// dry run for the SAME inputs: editing K or D discards the scan, and Apply is enabled only when the current
// scan has ≥1 ARCHIVE / DELETE_BYTES item. The server re-scans on apply, so per-item `outcome` is reported
// from the apply response, not inferred from the dry run.

function resetRetentionState() {
    retention = Object.assign({}, RETENTION_DEFAULTS);
}

function retentionInputs() {
    return { keepAttempts: retention.keepAttempts, deleteBytesAfterDays: retention.deleteBytesAfterDays };
}

function onRetentionInput(key, value) {
    retention[key] = value;
    // A scan is only valid for the inputs it was run with.
    retention.scan = null;
    retention.result = null;
    retention.error = null;
}

async function doScanRetention() {
    if (!pb2BookObjectId || retention.scanning || retention.applying) return;
    retention.scanning = true;
    retention.error = null;
    retention.result = null;
    m.redraw();
    try {
        retention.scan = await scanRetention(pb2BookObjectId, retentionInputs());
    } catch (e) {
        retention.scan = null;
        retention.error = (e && e.message) || 'Dry run failed';
    }
    retention.scanning = false;
    m.redraw();
}

async function doApplyRetention() {
    if (!pb2BookObjectId || retention.applying || retention.scanning || !retention.scan) return;
    if (!retentionActionable(retention.scan).length) return;
    retention.applying = true;
    retention.error = null;
    m.redraw();
    try {
        retention.result = await applyRetention(pb2BookObjectId, retentionInputs());
        retention.scan = null;   // the world changed; a fresh dry run is needed before applying again
        page.toast('success', 'Retention applied: ' + retention.result.archived + ' archived, ' + retention.result.bytesDeleted + ' bytes-deleted'
            + (retention.result.detached ? ', ' + retention.result.detached + ' detached (shared bytes kept)' : ''));
        if (selectedNodeId) reloadNodeDetails();
    } catch (e) {
        retention.error = (e && e.message) || 'Apply failed';
    }
    retention.applying = false;
    m.redraw();
}

const RETENTION_ACTION_LABEL = { KEEP: 'keep', ARCHIVE: 'archive', DELETE_BYTES: 'delete bytes', NONE: '—' };
const RETENTION_ACTION_COLOR = { KEEP: '#16a34a', ARCHIVE: '#d97706', DELETE_BYTES: '#dc2626', NONE: '#94a3b8' };
const RETENTION_OUTCOME_COLOR = { archived: '#d97706', bytesDeleted: '#dc2626', detached: '#0891b2', kept: '#16a34a', refused: '#7c3aed', denied: '#dc2626', failed: '#dc2626' };

function retentionItemLabel(it) {
    return (it.nodeHandle || it.nodeObjectId || '?') + ' · ' + (it.role || '?') + ' r' + (it.revision != null ? it.revision : '?')
        + (it.attempt != null ? ' v' + it.variantIndex : '') + (it.selected ? ' ●' : '');
}

function renderRetentionItems(items, showOutcome) {
    if (!items.length) return null;
    return m('div', { 'data-testid': 'pbwf-retention-items', style: 'max-height:220px;overflow-y:auto;border:1px solid #e2e8f0;border-radius:6px;margin-top:8px;' },
        items.map(function (it) {
            let act = showOutcome ? (it.outcome || '?') : it.action;
            let color = showOutcome ? (RETENTION_OUTCOME_COLOR[it.outcome] || '#64748b') : (RETENTION_ACTION_COLOR[it.action] || '#64748b');
            let label = showOutcome ? act : (RETENTION_ACTION_LABEL[it.action] || it.action);
            return m('div', { key: it.objectId, 'data-testid': 'pbwf-retention-item', 'data-action': it.action, 'data-outcome': it.outcome || '', style: 'display:flex;align-items:center;gap:8px;padding:4px 8px;border-bottom:1px solid #f1f5f9;font-size:11px;' }, [
                m('span', { style: 'font-weight:700;color:' + color + ';min-width:72px;' }, label),
                m('span', { style: 'flex:1;min-width:0;color:#374151;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;', title: it.objectId }, retentionItemLabel(it)),
                m('span', { style: 'color:#64748b;white-space:nowrap;' }, [
                    it.reviewStatus ? String(it.reviewStatus).toLowerCase() : '',
                    it.byteLength ? ' · ' + formatBytes(it.byteLength) : '',
                ]),
                (showOutcome ? it.outcomeReason : it.reason) ? m('span', { style: 'color:#94a3b8;white-space:nowrap;max-width:160px;overflow:hidden;text-overflow:ellipsis;', title: showOutcome ? it.outcomeReason : it.reason }, showOutcome ? it.outcomeReason : it.reason) : null,
            ]);
        }));
}

function renderRetentionDialogContent() {
    let s = retention.scan;
    let r = retention.result;
    let actionable = s ? retentionActionable(s) : [];
    let inputStyle = 'width:80px;border:1px solid #e2e8f0;border-radius:6px;padding:4px 8px;font-size:13px;';
    return m('div', { 'data-testid': 'pbwf-retention-dialog' }, [
        m('p', { style: 'font-size:12px;color:#64748b;margin-bottom:10px;' },
            'Keep the K newest attempts per node and role; older, unselected, unapproved variants are archived. ' +
            'An archived variant\'s image bytes are deleted D days after archiving (the artifact row is kept). ' +
            'Selected and approved artifacts are never touched. Run a dry run first; Apply re-scans on the server.'),
        m('div', { style: 'display:flex;gap:16px;align-items:flex-end;margin-bottom:8px;' }, [
            m('label', { style: 'font-size:12px;color:#374151;display:flex;flex-direction:column;gap:2px;' }, [
                'Keep attempts (K)',
                m('input', { 'data-testid': 'pbwf-retention-keep', type: 'number', min: 1, step: 1, placeholder: 'default', style: inputStyle,
                    value: retention.keepAttempts, disabled: retention.scanning || retention.applying,
                    oninput: function (e) { onRetentionInput('keepAttempts', e.target.value); } }),
            ]),
            m('label', { style: 'font-size:12px;color:#374151;display:flex;flex-direction:column;gap:2px;' }, [
                'Delete bytes after (days, D)',
                m('input', { 'data-testid': 'pbwf-retention-days', type: 'number', min: 0, step: 1, placeholder: 'default', style: inputStyle,
                    value: retention.deleteBytesAfterDays, disabled: retention.scanning || retention.applying,
                    oninput: function (e) { onRetentionInput('deleteBytesAfterDays', e.target.value); } }),
            ]),
            m('span', { style: 'font-size:11px;color:#94a3b8;padding-bottom:6px;' }, 'blank = server default'),
        ]),
        retention.error ? m('div', { 'data-testid': 'pbwf-retention-error', style: 'font-size:12px;color:#dc2626;background:#fef2f2;border-radius:4px;padding:6px;margin-bottom:8px;word-break:break-word;' }, retention.error) : null,
        retention.scanning ? m('div', { style: 'font-size:12px;color:#64748b;' }, 'Scanning…') : null,
        retention.applying ? m('div', { style: 'font-size:12px;color:#64748b;' }, 'Applying…') : null,

        // Dry-run summary + actionable items
        s && !r ? m('div', { 'data-testid': 'pbwf-retention-summary', style: 'font-size:12px;color:#374151;' }, [
            m('div', [
                m('b', s.total + ' artifact' + (s.total === 1 ? '' : 's')), ' across ', m('b', s.nodes + ' node' + (s.nodes === 1 ? '' : 's')),
                ' with K=' + s.keepAttempts + ', D=' + s.deleteBytesAfterDays + ' — ',
                m('span', { style: 'color:#16a34a;' }, s.counts.keep + ' keep'), ' · ',
                m('span', { 'data-testid': 'pbwf-retention-archive-count', style: 'color:#d97706;' }, s.counts.archive + ' archive'), ' · ',
                m('span', { 'data-testid': 'pbwf-retention-delete-count', style: 'color:#dc2626;' }, s.counts.deleteBytes + ' delete bytes'),
                s.bytesReclaimable ? [' · ', m('span', { 'data-testid': 'pbwf-retention-reclaimable' }, formatBytes(s.bytesReclaimable) + ' reclaimable')] : null,
            ]),
            actionable.length
                ? renderRetentionItems(actionable, false)
                : m('div', { 'data-testid': 'pbwf-retention-nothing', style: 'font-size:12px;color:#64748b;margin-top:8px;' }, 'Nothing to do for these settings.'),
            s.warnings.length ? m('ul', { style: 'font-size:11px;color:#b45309;margin-top:6px;padding-left:16px;' }, s.warnings.map(function (w) { return m('li', String(w)); })) : null,
        ]) : null,

        // Apply result
        r ? m('div', { 'data-testid': 'pbwf-retention-result', style: 'font-size:12px;color:#374151;' }, [
            m('div', [
                m('b', 'Applied: '),
                m('span', { 'data-testid': 'pbwf-retention-archived', style: 'color:#d97706;' }, r.archived + ' archived'), ' · ',
                m('span', { 'data-testid': 'pbwf-retention-bytes-deleted', style: 'color:#dc2626;' }, r.bytesDeleted + ' bytes-deleted'),
                r.bytesFreed ? ' (' + formatBytes(r.bytesFreed) + ' freed)' : '',
                r.detached ? [' · ', m('span', { 'data-testid': 'pbwf-retention-detached', style: 'color:#0891b2;', title: 'The bytes are shared with another artifact; only this reference was cleared' }, r.detached + ' detached')] : null,
                r.refused ? [' · ', m('span', { style: 'color:#7c3aed;' }, r.refused + ' refused')] : null,
                r.denied ? [' · ', m('span', { style: 'color:#dc2626;' }, r.denied + ' denied')] : null,
                r.failed ? [' · ', m('span', { style: 'color:#dc2626;' }, r.failed + ' failed')] : null,
            ]),
            renderRetentionItems(r.items.filter(function (it) { return it.outcome && it.outcome !== 'kept'; }), true),
            r.warnings.length ? m('ul', { style: 'font-size:11px;color:#b45309;margin-top:6px;padding-left:16px;' }, r.warnings.map(function (w) { return m('li', String(w)); })) : null,
            m('div', { style: 'font-size:11px;color:#64748b;margin-top:6px;' }, 'Run another dry run to see the new state.'),
        ]) : null,
    ]);
}

function retentionDialogActions() {
    let canApply = !!retention.scan && !retention.scanning && !retention.applying && retentionActionable(retention.scan).length > 0;
    return [
        { label: 'Close', icon: 'cancel', onclick: function () { Dialog.close(); } },
        {
            label: retention.scanning ? 'Scanning…' : 'Dry run',
            icon: 'search',
            disabled: retention.scanning || retention.applying,
            onclick: function () { doScanRetention(); },
            attrs: { 'data-testid': 'pbwf-retention-scan' },
        },
        {
            label: retention.applying ? 'Applying…' : 'Apply',
            icon: 'inventory_2',
            primary: true,
            disabled: !canApply,
            onclick: function () { doApplyRetention(); },
            attrs: { 'data-testid': 'pbwf-retention-apply' },
        },
    ];
}

function openRetentionDialog() {
    if (retention.open) return;
    resetRetentionState();
    retention.open = true;
    Dialog.open({
        title: 'Variant Retention',
        size: 'lg',
        closable: true,
        content: { view: renderRetentionDialogContent },
        actions: { view: retentionDialogActions },
        onClose: function () { resetRetentionState(); },
    });
}

// ── Stale recheck ─────────────────────────────────────────────────────

async function doRecheckStale() {
    if (!pb2BookObjectId || recheckingStale) return;
    recheckingStale = true;
    m.redraw();
    try {
        let staleList = await listStale(pb2BookObjectId);
        page.toast('info', (staleList.length || 0) + ' stale node(s) detected — reloading graph');
        await loadGraph(bookGroupObjectId);
    } catch (e) {
        page.toast('error', 'Stale recheck failed: ' + e.message);
    }
    recheckingStale = false;
    m.redraw();
}

// ── Binding management ────────────────────────────────────────────────

function startEdgeDrag(e, nodeId) {
    pendingEdgeSrc = nodeId;
    e.stopPropagation();
    e.preventDefault();
}

function endEdgeDrag(e, targetNodeId) {
    if (!pendingEdgeSrc || pendingEdgeSrc === targetNodeId) {
        pendingEdgeSrc = null;
        return;
    }
    let srcId = pendingEdgeSrc;
    pendingEdgeSrc = null;
    if (!pb2BookObjectId) return;
    addBinding(pb2BookObjectId, targetNodeId, 'source', srcId)
        .then(function () {
            page.toast('success', 'Binding created');
            return loadGraph(bookGroupObjectId);
        })
        .catch(function (err) {
            page.toast('error', 'Add binding failed: ' + err.message);
        });
}

async function doDeleteBinding(bindingObjectId) {
    if (!pb2BookObjectId) return;
    try {
        await deleteBinding(pb2BookObjectId, bindingObjectId);
        page.toast('success', 'Binding removed');
        await loadGraph(bookGroupObjectId);
    } catch (e) {
        page.toast('error', 'Delete binding failed: ' + e.message);
    }
    m.redraw();
}

// ── Canvas interaction ────────────────────────────────────────────────

function onNodeMouseDown(e, nodeId) {
    if (e.button !== 0) return;
    // Don't start a node drag when clicking a button inside the card
    if (e.target.closest && e.target.closest('button')) return;
    draggingNodeId = nodeId;
    dragStartClient = { x: e.clientX, y: e.clientY };
    dragStartPos = { ...(positions[nodeId] || { x: 0, y: 0 }) };
    e.stopPropagation();
}

function onCanvasMouseDown(e) {
    if (e.button !== 0) return;
    // Only start drag on background (not on a node card)
    if (e.target.closest && e.target.closest('[data-node-id]')) return;
    dragging = true;
    dragStart = { x: e.clientX, y: e.clientY };
    panStart = { x: pan.x, y: pan.y };
    e.preventDefault();
}

function onCanvasMouseMove(e) {
    if (draggingNodeId) {
        let dx = (e.clientX - dragStartClient.x) / zoom;
        let dy = (e.clientY - dragStartClient.y) / zoom;
        positions[draggingNodeId] = {
            x: dragStartPos.x + dx,
            y: dragStartPos.y + dy,
        };
        m.redraw();
        return;
    }
    if (!dragging) return;
    pan.x = panStart.x + (e.clientX - dragStart.x);
    pan.y = panStart.y + (e.clientY - dragStart.y);
    m.redraw();
}

function onCanvasMouseUp() {
    if (draggingNodeId) {
        let nodeId = draggingNodeId;
        let pos = positions[nodeId];
        draggingNodeId = null;
        dragStartClient = null;
        dragStartPos = null;
        if (pb2BookObjectId && pos) {
            // The server writes all four canvas columns from the body (an absent key clears it), and
            // computePositions honours a stored position only when W and H are positive - so the
            // card size travels with every drop or the node would read back as never placed.
            let geom = { x: pos.x, y: pos.y, w: CARD_W, h: CARD_H };
            saveCanvas(pb2BookObjectId, nodeId, geom).then(function (saved) {
                let n = graphData && Array.isArray(graphData.nodes) ? graphData.nodes.find(function (k) { return k.objectId === nodeId; }) : null;
                if (n) {
                    n.canvasX = saved && saved.canvasX != null ? saved.canvasX : Math.round(geom.x);
                    n.canvasY = saved && saved.canvasY != null ? saved.canvasY : Math.round(geom.y);
                    n.canvasW = saved && saved.canvasW != null ? saved.canvasW : geom.w;
                    n.canvasH = saved && saved.canvasH != null ? saved.canvasH : geom.h;
                }
            }).catch(function (err) {
                page.toast('error', 'Save position failed: ' + err.message);
            });
        }
        m.redraw();
        return;
    }
    dragging = false;
    pendingEdgeSrc = null;
}

function onCanvasWheel(e) {
    e.preventDefault();
    let delta = e.deltaY > 0 ? 0.9 : 1.1;
    zoom = Math.max(0.3, Math.min(3, zoom * delta));
    m.redraw();
}

// ── N4 — whole-series view ────────────────────────────────────────────

async function loadSeriesChapters() {
    if (seriesChaptersLoading) return;
    seriesChaptersLoading = true;
    seriesChaptersError = null;
    seriesChapters = null;
    m.redraw();
    try {
        // The current chapter's series is the FK workflowView now surfaces. A null seriesObjectId
        // means THIS book is standalone (not part of a series) — an honest empty state, not an error,
        // so leave seriesChapters null and let renderSeriesView show the standalone message.
        let seriesOid = graphData && graphData.seriesObjectId;
        if (seriesOid) {
            // listSeriesBooks returns THIS series' chapters visible to the caller (entitled non-owners
            // included). Group/order via the shared pure helper: one series in, one ordered group out.
            let books = await listSeriesBooks(seriesOid);
            seriesChapters = groupBooksBySeries(books || []);
        }
    } catch (e) {
        // 404 (series deleted) is distinct from an empty array (no entitlement / no chapters): the
        // former throws with .notFound, the latter resolves to [] and never reaches here.
        seriesChaptersError = (e && e.notFound)
            ? 'This series no longer exists — it may have been deleted.'
            : 'Failed to load series: ' + ((e && e.message) || '');
        seriesChapters = null;
    }
    seriesChaptersLoaded = true;
    seriesChaptersLoading = false;
    m.redraw();
}

function setViewMode(mode) {
    if (viewMode === mode) return;
    viewMode = mode;
    if (mode === 'series' && !seriesChaptersLoaded && !seriesChaptersLoading) {
        loadSeriesChapters();
    }
    m.redraw();
}

// One chapter tile in the whole-series overview. Clicking zooms into that chapter's workflow graph.
function renderSeriesChapterTile(b) {
    let isCurrent = b && (b.objectId === pb2BookObjectId);
    return m('div', {
        key: b.objectId,
        'data-series-chapter': b.objectId,
        style: [
            'border:2px solid ' + (isCurrent ? '#3b82f6' : '#e2e8f0'),
            'border-radius:8px;padding:12px;cursor:pointer;background:' + (isCurrent ? '#eff6ff' : '#fff') + ';',
            'width:200px;box-sizing:border-box;transition:border-color .1s;',
        ].join(''),
        onclick: function () {
            // Zoom to a single chapter: load that book's workflow graph in place.
            // the chapter's canvas inside the Edit workspace (the old /workflow route redirects there too)
            m.route.set(editRoute('pb', b.objectId, 'canvas'));
        },
    }, [
        m('div', { style: 'display:flex;align-items:center;gap:6px;margin-bottom:6px;' }, [
            b.chapter != null ? m('span', {
                style: 'font-size:10px;font-weight:700;color:#fff;background:#6366f1;border-radius:9999px;padding:2px 7px;flex-shrink:0;',
            }, 'Ch ' + b.chapter) : null,
            m('span', { style: 'font-size:11px;font-weight:700;padding:2px 7px;border-radius:9999px;color:#fff;flex-shrink:0;background:' + statusColor(b.bookStatus) },
                (b.bookStatus || 'UNKNOWN').toUpperCase()),
        ]),
        m('div', { style: 'font-size:13px;font-weight:600;color:#111;overflow:hidden;white-space:nowrap;text-overflow:ellipsis;', title: b.name || b.slug },
            b.name || b.slug || '(untitled)'),
        b.slug ? m('div', { style: 'font-size:11px;color:#64748b;overflow:hidden;white-space:nowrap;text-overflow:ellipsis;', title: b.slug }, b.slug) : null,
        isCurrent ? m('div', { style: 'font-size:10px;color:#3b82f6;font-weight:600;margin-top:4px;' }, '● current') : null,
    ]);
}

// A group header label that never leaks the raw series objectId: groupBooksBySeries falls back to the
// series KEY (the objectId) when the DTO carries no series name — and our listSeriesBooks DTO does not
// provide one — so when the name is just the key, show the neutral "Series" label instead.
function seriesGroupLabel(g) {
    if (g && g.seriesName && g.seriesName !== g.seriesKey) return g.seriesName;
    return 'Series';
}

function renderSeriesView() {
    let standalone = !seriesChaptersLoading && !seriesChaptersError && !seriesChapters
        && !!(graphData && !graphData.seriesObjectId);
    let totalChapters = seriesChapters
        ? seriesChapters.groups.reduce(function (n, g) { return n + g.chapters.length; }, 0) : 0;
    return m('div', { 'data-series-view': true, style: 'flex:1;overflow-y:auto;padding:20px;background:#f8fafc;' }, [
        seriesChaptersLoading ? m('div', { style: 'text-align:center;color:#64748b;padding:40px;' }, 'Loading series…') : null,
        seriesChaptersError ? m('div', { 'data-series-error': true, style: 'text-align:center;color:#dc2626;padding:40px;' }, seriesChaptersError) : null,
        // Honest standalone state: THIS book is not part of a series (workflowView.seriesObjectId is null).
        standalone ? m('div', {
            'data-series-standalone': true,
            style: 'text-align:center;color:#64748b;padding:40px;line-height:1.6;',
        }, [
            m('div', { style: 'font-size:15px;font-weight:600;color:#334155;margin-bottom:6px;' }, 'Not part of a series'),
            m('div', { style: 'font-size:13px;' },
                'This book is standalone — it has no series, so there are no sibling chapters to show. '
                + 'Chapters created together as a series appear here.'),
        ]) : null,
        (!seriesChaptersLoading && !seriesChaptersError && seriesChapters) ? [
            totalChapters === 0
                // Series exists but nothing is visible to this caller (no entitlement, or empty series).
                ? m('div', { 'data-series-empty': true, style: 'text-align:center;color:#64748b;padding:40px;line-height:1.6;' }, [
                    m('div', { style: 'font-size:15px;font-weight:600;color:#334155;margin-bottom:6px;' }, 'No chapters to show'),
                    m('div', { style: 'font-size:13px;' },
                        'This series has no chapters you can access. Ask the series owner to add you as a writer.'),
                ])
                : seriesChapters.groups.map(function (g) {
                    return m('div', { key: g.seriesKey || 'series', 'data-series-group': g.seriesKey || 'series', style: 'margin-bottom:24px;' }, [
                        m('div', { style: 'font-size:14px;font-weight:700;color:#334155;margin-bottom:10px;' },
                            seriesGroupLabel(g) + ' — ' + g.chapters.length + ' chapter' + (g.chapters.length === 1 ? '' : 's')),
                        m('div', { style: 'display:flex;flex-wrap:wrap;gap:12px;' },
                            g.chapters.map(function (b) { return renderSeriesChapterTile(b); })),
                    ]);
                }),
        ] : null,
    ]);
}

// ── Toolbar / body (shared by the route and the Edit › Canvas section) ──

/** opts.embedded: hosted in the Edit workspace — no back arrow (the rail navigates) and no 'Pages' button. */
function renderCanvasToolbar(opts) {
    let embedded = !!(opts && opts.embedded);
    let staleCount = graphData && graphData.nodes ? graphData.nodes.filter(function (n) {
        return (n.status || n.storedStatus || '').toUpperCase() === 'STALE';
    }).length : 0;
    let chapterView = viewMode === 'chapter';
    let seg = function (mode, label, tip) {
        let on = viewMode === mode;
        return m('button', {
            'data-view-mode': mode, title: tip,
            class: 'px-2.5 py-1 text-xs ' + (on ? 'bg-blue-600 text-white' : 'bg-white dark:bg-gray-800 text-gray-700 dark:text-gray-200 hover:bg-gray-100 dark:hover:bg-gray-700'),
            onclick: function () { setViewMode(mode); }
        }, label);
    };
    return pageHeader({
        bar: true,
        // When the route id IS the PB2 book (ChapBook / PB2 chapter — the direct workflowView
        // hit), the PB1 viewer route would 404 on it, so go to the PB2 page reader instead; the
        // book name rides along in history.state so the reader can title itself before its own
        // book lookup returns.
        back: embedded ? null : { title: 'Back to book', attrs: { 'data-back-to-book': true }, onclick: function () {
            if (pb2BookObjectId && pb2BookObjectId === bookGroupObjectId) {
                m.route.set('/picture-book/v2/' + pb2BookObjectId, null, { state: { bookName: bookName || '' } });
            } else {
                m.route.set('/picture-book/' + bookGroupObjectId);
            }
        } },
        icon: 'account_tree',
        title: bookName ? bookName + ' — Workflow' : 'Workflow Graph',
        titleAttrs: { 'data-wf-title': true },
        meta: [
            loading ? metaText('Loading…') : null,
            // Count the nodes actually returned: the DTO's nodeCount is the stored counter and
            // has been observed as 0 for a graph with populated nodes[].
            graphData ? metaText(((graphData.nodes && graphData.nodes.length) || 0) + ' nodes', { 'data-node-count': true }) : null,
            staleCount > 0 ? chip(staleCount + ' stale', 'amber') : null
        ],
        actions: [
            // N4 — view-mode toggle (single-chapter graph ⇄ whole-series overview).
            m('div', { 'data-view-mode-toggle': true, class: 'inline-flex rounded-md border border-gray-300 dark:border-gray-600 overflow-hidden' }, [
                seg('chapter', 'Chapter', 'Show this chapter’s workflow graph'),
                seg('series', 'Series', 'Show all chapters in this series')
            ]),
            // Recheck stale — only meaningful for the single-chapter graph.
            (chapterView && pb2BookObjectId) ? btn({ size: 'sm', icon: recheckingStale ? 'progress_activity' : 'sync', label: 'Recheck stale',
                title: 'Recompute staleness from backend and reload graph', disabled: recheckingStale, onclick: doRecheckStale }) : null,
            // Zoom controls — graph-only.
            chapterView ? m('div', { class: 'inline-flex items-center gap-1' }, [
                iconBtn('zoom_out', 'Zoom out', function () { zoom = Math.max(0.3, zoom * 0.85); m.redraw(); }),
                m('span', { class: 'text-xs w-10 text-center' }, Math.round(zoom * 100) + '%'),
                iconBtn('zoom_in', 'Zoom in', function () { zoom = Math.min(3, zoom * 1.15); m.redraw(); }),
                iconBtn('fit_screen', 'Reset view', function () { pan = { x: 0, y: 0 }; zoom = 1; m.redraw(); })
            ]) : null,
            pb2BookObjectId ? btn({ size: 'sm', icon: 'share', label: 'Share', onclick: openMemberDialog, attrs: { 'data-testid': 'pbwf-share-open' } }) : null,
            pb2BookObjectId ? btn({ size: 'sm', icon: 'library_add', label: 'New chapter', onclick: openChapterDialog, attrs: { 'data-testid': 'pbwf-chapter-open' } }) : null,
            // Retention — V3 §23 variant retention dry run → apply (book-scoped)
            pb2BookObjectId ? btn({ size: 'sm', icon: 'inventory_2', label: 'Retention', title: 'Archive old variants / delete archived bytes',
                onclick: openRetentionDialog, attrs: { 'data-testid': 'pbwf-retention-open' } }) : null,
            // Pages — PB2 page reader
            (pb2BookObjectId && !embedded) ? btn({ size: 'sm', kind: 'primary', icon: 'auto_stories', label: 'Pages', title: 'View scene pages',
                onclick: function () { m.route.set('/picture-book/v2/' + pb2BookObjectId); } }) : null
        ]
    });
}

/** The canvas body: series overview, error / empty states, the pan-zoom graph and the node detail panel. */
function renderCanvasBody() {
    let sz = canvasSize();
    return [
        // N4 — whole-series overview (distinct view state from the single-chapter graph).
        viewMode === 'series' ? renderSeriesView() : null,

        // Error state (red) — a genuine failure (auth / server / network).
        (viewMode === 'chapter' && error) ? m('div', { style: 'padding:32px;text-align:center;color:#dc2626;' }, error) : null,

        // Empty state (grey) — one of the three honest "no graph to draw" cases (a/b/c).
        (viewMode === 'chapter' && !error && emptyState) ? renderEmptyState() : null,

        // Graph canvas (zoom-to-single-chapter)
        (viewMode === 'chapter' && !error && !emptyState) ? m('div', {
            style: 'flex:1;overflow:hidden;position:relative;background:#f8fafc;cursor:' + (dragging ? 'grabbing' : 'grab') + ';',
            onmousedown: onCanvasMouseDown,
            onmousemove: onCanvasMouseMove,
            onmouseup: onCanvasMouseUp,
            onmouseleave: onCanvasMouseUp,
            onwheel: onCanvasWheel,
        }, [
            m('div', {
                style: 'position:absolute;transform-origin:0 0;transform:translate(' + pan.x + 'px,' + pan.y + 'px) scale(' + zoom + ');',
            }, [
                // SVG edges
                renderEdges(),
                // Node cards
                graphData && graphData.nodes
                    ? graphData.nodes.map(function (n) { return renderNodeCard(n); })
                    : null,
                // Canvas size placeholder (keeps scroll area correct)
                m('div', { style: 'width:' + sz.w + 'px;height:' + sz.h + 'px;pointer-events:none;' }),
            ]),
        ]) : null,

        // Node detail panel (fixed overlay) — chapter view only.
        viewMode === 'chapter' ? renderNodeDetailPanel() : null,
    ];
}

// ── Main view ─────────────────────────────────────────────────────────

var pictureBookWorkflowView = {
    oninit: function (vnode) {
        // Only init on first call (route oninit, which carries route params) — skip when re-rendered
        // as m(pictureBookWorkflowView) with no attrs. Without this guard the child re-render calls
        // loadGraph(undefined) → 404 → empty-state (a), clobbering the real graph loaded by the route
        // oninit. Matches the sibling guard in pictureBook.js pictureBookView.oninit.
        if (!vnode.attrs.bookObjectId) return;
        bookGroupObjectId = vnode.attrs.bookObjectId;
        pb2BookObjectId = null;
        bookName = '';
        error = null;
        emptyState = null;
        graphData = null;
        positions = {};
        selectedNodeId = null;
        nodeDetails = null;
        nodeDetailsLoading = false;
        pan = { x: 0, y: 0 };
        zoom = 1;
        dragging = false;
        draggingNodeId = null;
        dragStartClient = null;
        dragStartPos = null;
        pendingEdgeSrc = null;
        pinLoading = {};
        regenLoading = {};
        testLoading = {};
        // If one of this view's dialogs is still on the shared stack (programmatic route change
        // while open), pop it so the stack and the open-flags stay coherent.
        if (memberDialog || chapterDialog) Dialog.close();
        memberDialog = false;
        memberNames = '';
        resetChapterDialogState();
        recheckingStale = false;
        viewMode = 'chapter';
        seriesChapters = null;
        seriesChaptersLoading = false;
        seriesChaptersError = null;
        seriesChaptersLoaded = false;
        loadGraph(bookGroupObjectId);
    },
    view: function () {
        return m('div', { style: 'display:flex;flex-direction:column;height:100%;' }, [
            renderCanvasToolbar(),
            renderCanvasBody(),
            // Share / New Chapter dialogs are pushed onto the shared dialogCore stack by
            // openMemberDialog() / openChapterDialog() and rendered by the router's OverlayGuard.
        ]);
    },
};

// Exported for unit tests (src/test/overlayDialogFixes.test.js) — they open the dialogs
// onto the shared dialogCore stack without needing the route/canvas to be mounted.
export { openMemberDialog, openChapterDialog, openRetentionDialog };

// Exported for Vitest (P1-10 S6): pure layout/colour helpers plus a seam for the drag-drop save.
// P6-4 adds the variant strip / compare / retention pieces.
export { computePositions, storedPosition, pickThumbArtifact, statusColor, STATUS_COLOR, onCanvasMouseUp, renderNodeDetailPanel, toggleNodePlan, NODE_TYPE_RANK, TYPE_ACCENT, typeAccent, renderNodeCard };
export { renderArtifactHistory, renderArtifactCompare, artifactTileStyle, artifactTileTitle, toggleCompare, renderRetentionDialogContent, retentionDialogActions, doScanRetention, doApplyRetention, resolveThumbs, selectNode };
export const CANVAS_GEOMETRY = { CARD_W, CARD_H, COL_GAP, ROW_GAP, CANVAS_PAD };
export function __canvasStateForTest() {
    return { graphData, positions, draggingNodeId, pb2BookObjectId, selectedNodeId, nodeDetails, nodePlan, artifactUi, retention, imageUrls };
}
export function __setCanvasStateForTest(patch) {
    patch = patch || {};
    if ('graphData' in patch) graphData = patch.graphData;
    if ('positions' in patch) positions = patch.positions;
    if ('draggingNodeId' in patch) draggingNodeId = patch.draggingNodeId;
    if ('pb2BookObjectId' in patch) pb2BookObjectId = patch.pb2BookObjectId;
    if ('selectedNodeId' in patch) selectedNodeId = patch.selectedNodeId;
    if ('nodeDetails' in patch) nodeDetails = patch.nodeDetails;
    if ('nodeDetailsLoading' in patch) nodeDetailsLoading = !!patch.nodeDetailsLoading;
    if ('nodePlan' in patch) nodePlan = Object.assign({ nodeId: null, loading: false, open: false, plan: null, artifact: null, error: null }, patch.nodePlan || {});
    if ('artifactUi' in patch) artifactUi = Object.assign({ showArchived: false, compare: [] }, patch.artifactUi || {});
    if ('retention' in patch) retention = Object.assign({}, RETENTION_DEFAULTS, patch.retention || {});
    if ('imageUrls' in patch) imageUrls = Object.assign({}, patch.imageUrls || {});
}

// ── Edit › Canvas (aiDocs/PictureBookUxConsistencyDesign.md §5.10) ──────

/**
 * The workspace section adapter: the canvas is the last rail item ("Advanced"), full-bleed, with no footer.
 * Its toolbar is the route's toolbar minus the back arrow and the 'Pages' button (the header's Read | Edit
 * toggle replaces both).
 */
let canvasEmbedded = false;

export const canvasSection = {
    fullBleed: true,
    hideFooter: true,
    init: function (ctx) {
        canvasEmbedded = true;
        if (ctx.bookObjectId !== bookGroupObjectId || !graphData) pictureBookWorkflowView.oninit({ attrs: { bookObjectId: ctx.bookObjectId } });
    },
    remove: function () {
        canvasEmbedded = false;
        // the node detail panel is an overlay; don't leave it floating over the next section
        selectedNodeId = null;
        nodeDetails = null;
    },
    toolbar: function () { return renderCanvasToolbar({ embedded: true }); },
    body: function () {
        canvasEmbedded = true;
        return m('div', { 'data-testid': 'pb-canvas-section', style: 'display:flex;flex-direction:column;height:100%;flex:1;min-height:0;position:relative;' }, renderCanvasBody());
    }
};

// ── Routes ────────────────────────────────────────────────────────────

export const routes = {
    '/picture-book/:bookObjectId/workflow': {
        oninit: function (vnode) { pictureBookWorkflowView.oninit(vnode); },
        // Same-route navigation (series chapter tile → another chapter's canvas) changes the URL
        // but Mithril reuses this component instance, so oninit does not re-run. Re-init when the
        // route param no longer matches the book we loaded. Same idiom as the v2 reader route in
        // pictureBook.js.
        onupdate: function (vnode) {
            let id = vnode.attrs.bookObjectId;
            if (id && id !== bookGroupObjectId) pictureBookWorkflowView.oninit(vnode);
        },
        view: function () { return layout(pageLayout(m(pictureBookWorkflowView))); }
    }
};
