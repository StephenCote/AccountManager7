/**
 * Picture Book feature — Book-format viewer for illustrated picture books.
 * Phase 16 completion: sequential page viewer with cover, export, keyboard nav.
 * Phase 5b: PB2 native book list + scene page reader.
 *
 * Routes:
 *   /picture-book                        — Work selector (PB1 books + PB2 books + create new)
 *   /picture-book/:bookObjectId          — PB1 book viewer (bookObjectId = PB1 book group objectId)
 *   /picture-book/v2/:pb2BookObjectId    — PB2 scene page reader (pb2BookObjectId = olio.pb.book objectId)
 *   /picture-book/:bookObjectId/review   — V3 review queue (features/pictureBookReview.js; spread in below)
 *   /picture-book/:bookObjectId/style    — V3 book style editor (features/pictureBookStyle.js; spread in below)
 *   /picture-book/:bookObjectId/locations — V3 locations library (features/pictureBookLocations.js; spread in below)
 *   /picture-book/:bookObjectId/compose  — V3 composition board, first scene (features/pictureBookCompose.js; spread in below)
 *   /picture-book/:bookObjectId/compose/:sceneObjectId — V3 composition board for one scene
 */
import m from 'mithril';
import { page } from '../core/pageClient.js';
import { am7client } from '../core/am7client.js';
import { applicationPath } from '../core/config.js';
import { layout, pageLayout } from '../router.js';
import { ObjectPicker } from '../components/picker.js';
import { Dialog } from '../components/dialogCore.js';
import {
    loadPictureBook, reorderScenes, resetPictureBook, deletePictureBookSeries,
    resolveImageUrl, resolveAllImageUrls, clearImageCache,
    resolveCharacterNames, sceneCharacterLabels,
    listExtractCheckpoints, discardExtractCheckpoints, pollJob
} from '../workflows/sceneExtractor.js';
import { pictureBookFromId, describeCheckpointRow } from '../workflows/pictureBook.js';
import { routes as wfRoutes } from './pictureBookWorkflow.js';
import { routes as reviewRoutes } from './pictureBookReview.js';
import { routes as styleRoutes } from './pictureBookStyle.js';
import { routes as locationRoutes } from './pictureBookLocations.js';
import { routes as composeRoutes } from './pictureBookCompose.js';
import {
    listPb2Books, listSeriesBooks, bookPages,
    bookHealth, healBook, orgHealth, healOrg, summarizeHealth,
    listOrphans, purgeOrphans, countOrphans,
    workflowView, nodeView, loadNodePlan, degradationSummary,
    renderScene, regenerateSceneBackground, renderAll, getRun, resumeRun, cancelRun,
    getAutoApprove, setAutoApprove, unpinNode, isPinnedRefusal,
    planScene, renderPlanScene, normalizePlan, STYLE_QUALITY_PRESETS,
    deriveStageList, runSummaryText, resolvePb2BookObjectId,
    migrateV1Book, normalizeMigration,
    getCovers, coverPageLayout, readerFrontPages,
    getStyle, normalizeStyle, carriedBookChatConfig,
    styleHasDescription, renderGate, isStyleRequiredRefusal, STYLE_REQUIRED_REASON, isChapBookType
} from '../workflows/pictureBookWorkflow.js';
import { withChatConfig, resolveDefaultChatConfig, openChatConfigPicker, chatConfigLabel } from '../components/pbChatConfig.js';
import { PbPlanInspector, estimateText } from '../components/PbPlanInspector.js';
import { groupBooksBySeries } from '../workflows/pictureBookSeries.js';
import { am7olio } from '../components/olio.js';
import { ReaderShell, exportBook, escHtml } from '../components/readerShell.js';
import { BTN, BTN_ICON } from '../components/buttons.js';
import { jobRunPanel } from '../components/jobRunPanel.js';
import { chip } from '../components/pageHeader.js';
import { bookHeader } from '../components/bookHeader.js';
import { guardedRoute } from '../components/dirtyGuard.js';
import { setActivity, clearActivity } from '../workflows/bookActivity.js';
import { editRoute, readRoute, chapBookRouteFor } from '../workflows/bookWorkspaceNav.js';

// ── Work Selector View ────────────────────────────────────────────────

/**
 * Open a document picker for selecting a source document, then launch the
 * wizard to create a new picture book from it.
 */
function openDocumentPicker(type) {
    ObjectPicker.open({
        type: type,
        title: 'Select ' + (type === 'data.note' ? 'Note' : 'Document'),
        onSelect: function (item) {
            if (item && item.objectId) {
                // Open the wizard dialog for this source document
                pictureBookFromId(item.objectId, item.name || 'Untitled');
            }
        }
    });
}

// ── Existing picture books ───────────────────────────────────────────

// Issue 9: role check warning flag
let pbRoleWarning = false;

// PB2 native books. The selector lists only these: the PB1 ".pictureBookMeta" list was dropped because
// that note is also every PB2 book's scene store (createFromScenes writes it), so each book showed twice.
let pb2Books = [];
let pb2Loading = false;
let pb2ExpandedSeries = {};   // seriesKey -> true while its chapter list is open

// Unfinished extractions: server-side checkpoints with no book behind them. A single-document
// extraction persists only its checkpoint until the user reaches "Continue" on Step 2, so an
// interrupted run does not appear in the book list above — this is the only place it can be seen or
// discarded without starting another LLM run.
let pendingExtractions = [];
let pendingExtractionsLoading = false;
let pendingExtractionDiscarding = {};  // noteObjectId -> true while its discard is in flight

function pb2SceneCount(b) {
    let n = Number(b && b.sceneCount);
    return isFinite(n) && n > 0 ? n : 0;
}

// What the reader needs to know about a book at a glance: how many scenes it has, or that extraction
// left it empty / failed. Books are DRAFT for their whole normal life, so the status word alone says
// nothing useful and is shown only when it signals a problem.
function pb2StatusLabel(b) {
    let status = (b.bookStatus || '').toLowerCase();
    let n = pb2SceneCount(b);
    let parts = [];
    if (n > 0) parts.push(n + ' scene' + (n !== 1 ? 's' : ''));
    else if (b.sceneCount != null) parts.push('no scenes');
    if (status === 'failed' || status === 'unknown') parts.push(status);
    else if (status === 'extracted') parts.push('Migrated');
    return parts.join(' · ');
}

function pb2ChapterLabel(b) {
    let name = b.title || b.name || b.slug || 'Untitled';
    if (b.chapter == null) return name;
    let prefix = 'Chapter ' + b.chapter;
    return /^chapter\b/i.test(name) ? name : prefix + ' — ' + name;
}

// One PB2 book row. Standalone books and series chapters share this shape; a chapter row is indented
// under its series card and labelled by its chapter ordinal.
function renderPb2BookRow(b, isChapter) {
    let statusLabel = pb2StatusLabel(b);
    return m('div', {
        key: b.objectId,
        'data-pb2-book': b.objectId,
        'data-pb2-chapter': isChapter ? String(b.chapter != null ? b.chapter : '') : undefined,
        class: 'flex items-center justify-between border dark:border-gray-700 rounded px-4 py-3 cursor-pointer hover:bg-purple-50 dark:hover:bg-purple-900/20'
            + (isChapter ? ' ml-8' : ''),
        onclick: function () { m.route.set('/picture-book/v2/' + b.objectId); }
    }, [
        m('div', { class: 'flex items-center gap-3' }, [
            m('span', { class: 'material-symbols-outlined ' + (isChapter ? 'text-purple-400 text-lg' : 'text-purple-500') },
                isChapter ? 'bookmark' : 'schema'),
            m('div', [
                m('div', { class: 'font-medium text-sm' }, isChapter ? pb2ChapterLabel(b) : (b.name || b.slug)),
                m('div', { class: 'text-xs text-gray-500' },
                    b.slug + (statusLabel ? ' · ' + statusLabel : ''))
            ])
        ]),
        m('div', { class: 'flex items-center gap-1' }, [
            renderPb2EditButton(b),
            renderPb2CharactersButton(b),
            m('button', {
                class: 'text-gray-400 hover:text-purple-600 p-1',
                title: 'Open workflow canvas',
                onclick: function (e) {
                    e.stopPropagation();
                    m.route.set(editRoute('pb', b.objectId, 'canvas'));
                }
            }, m('span', { class: 'material-symbols-outlined text-lg' }, 'account_tree')),
            m('button', {
                class: 'text-red-400 hover:text-red-600 p-1',
                title: isChapter ? 'Delete chapter' : 'Delete picture book',
                onclick: function (e) {
                    e.stopPropagation();
                    deletePb2BookFromList(b);
                }
            }, m('span', { class: 'material-symbols-outlined text-lg' }, 'delete')),
            m('span', { class: 'material-symbols-outlined text-gray-400' }, 'chevron_right')
        ])
    ]);
}

// Edit path for a PB2 book: the Edit workspace, which opens the next incomplete section
// (aiDocs/PictureBookUxConsistencyDesign.md §4.3, D6). The wizard is for creating a book only.
function pb2BookDisplayName(b) {
    return (b && (b.name || b.title || b.slug)) || 'Untitled';
}

// `cls` overrides the list-row button class (the reader header uses its own, without p-1).
function renderPb2EditButton(b, cls) {
    return m('button', {
        class: cls || 'text-gray-400 hover:text-purple-600 p-1',
        title: 'Edit picture book',
        'data-pb2-edit': b.objectId,
        onclick: function (e) {
            e.stopPropagation();
            m.route.set(editRoute('pb', b.objectId));
        }
    }, m('span', { class: 'material-symbols-outlined text-lg' }, 'edit'));
}

// Characters: Edit › Characters for the book (the pop-in is retired, design D2).
function renderPb2CharactersButton(b, cls, label) {
    return m('button', {
        class: cls || 'text-gray-400 hover:text-purple-600 p-1',
        title: 'Manage characters',
        'data-pb2-characters': b.objectId,
        onclick: function (e) {
            e.stopPropagation();
            m.route.set(editRoute('pb', b.objectId, 'characters'));
        }
    }, [m('span', { class: 'material-symbols-outlined text-lg' }, 'groups'), label || null]);
}

// A series is ONE entry in the list: the novel's title with its chapter count. Expanding it lists
// the chapters (ordered by ordinal) so the reader picks which one to open.
function renderPb2SeriesCard(g) {
    let expanded = !!pb2ExpandedSeries[g.seriesKey];
    let chapters = g.chapters;
    let withScenes = chapters.filter(function (b) { return pb2SceneCount(b) > 0; }).length;
    let label = (g.seriesName && g.seriesName !== g.seriesKey) ? g.seriesName : 'Series';
    let first = chapters[0];
    return m('div', { key: 'series-' + g.seriesKey, 'data-pb2-series': g.seriesKey, class: 'flex flex-col gap-2' }, [
        m('div', {
            'data-pb2-series-header': g.seriesKey,
            class: 'flex items-center justify-between border dark:border-gray-700 rounded px-4 py-3 cursor-pointer hover:bg-purple-50 dark:hover:bg-purple-900/20'
                + (expanded ? ' bg-purple-50/50 dark:bg-purple-900/10' : ''),
            onclick: function () { pb2ExpandedSeries[g.seriesKey] = !expanded; }
        }, [
            m('div', { class: 'flex items-center gap-3' }, [
                m('span', { class: 'material-symbols-outlined text-purple-600' }, 'menu_book'),
                m('div', [
                    m('div', { class: 'font-medium text-sm' }, label),
                    m('div', { class: 'text-xs text-gray-500' },
                        chapters.length + ' chapter' + (chapters.length !== 1 ? 's' : '')
                        + (withScenes !== chapters.length ? ' · ' + withScenes + ' with scenes' : ''))
                ])
            ]),
            m('div', { class: 'flex items-center gap-1' }, [
                // Series-level Edit / Characters act on the FIRST chapter, exactly as the series'
                // canvas button below does; each chapter row carries its own pair for the others.
                first ? renderPb2EditButton(first) : null,
                first ? renderPb2CharactersButton(first) : null,
                first ? m('button', {
                    class: 'text-gray-400 hover:text-purple-600 p-1',
                    title: 'Open series canvas',
                    onclick: function (e) {
                        e.stopPropagation();
                        m.route.set(editRoute('pb', first.objectId, 'canvas'));
                    }
                }, m('span', { class: 'material-symbols-outlined text-lg' }, 'account_tree')) : null,
                m('button', {
                    class: 'text-red-400 hover:text-red-600 p-1',
                    title: 'Delete series (all chapters)',
                    'data-pb2-series-delete': g.seriesKey,
                    onclick: function (e) {
                        e.stopPropagation();
                        deletePb2SeriesFromList(g);
                    }
                }, m('span', { class: 'material-symbols-outlined text-lg' }, 'delete')),
                m('span', { class: 'material-symbols-outlined text-gray-400' }, expanded ? 'expand_less' : 'expand_more')
            ])
        ]),
        expanded ? m('div', { 'data-pb2-series-chapters': g.seriesKey, class: 'flex flex-col gap-2 max-h-96 overflow-y-auto pr-1' },
            chapters.map(function (b) { return renderPb2BookRow(b, true); })) : null
    ]);
}

function renderPb2BookList() {
    let grouped = groupBooksBySeries(pb2Books);
    if (!grouped.hasSeriesInfo) {
        return pb2Books.map(function (b) { return renderPb2BookRow(b, false); });
    }
    // Every child must be a keyed vnode: a nested array here is an unkeyed fragment, and Mithril
    // throws "vnodes must either all have keys or none have keys" once a standalone book sits
    // beside a series card.
    let out = [];
    for (let g of grouped.groups) {
        if (g.seriesKey === '__standalone__') {
            for (let b of g.chapters) out.push(renderPb2BookRow(b, false));
        } else {
            out.push(renderPb2SeriesCard(g));
        }
    }
    return out;
}

async function loadPb2Books() {
    pb2Loading = true;
    m.redraw();
    try {
        let result = await listPb2Books();
        pb2Books = Array.isArray(result) ? result : [];
    } catch (e) {
        pb2Books = [];
    }
    pb2Loading = false;
    m.redraw();
}

// Issue 1 (idempotent delete): a book can be gone server-side while a stale row still shows in the
// list — another tab deleted it, or a double-click races the list refresh. Deleting an already-gone book is idempotent server-side (HTTP 404 with body
// {"error":"Book not found"}), so treat "already gone" as a benign success, ALWAYS reload the
// list(s) afterward (even on a hard error) so a stale row can never persist, and only raise a real
// red error for a genuine failure (403 auth denial, 500 with a concrete reason).
// resetPictureBook returns {reset, reason, status}; be defensive and also tolerate a throw-on-404
// shape, hence both branches feed pbDeleteIsGone().
function pbDeleteIsGone(resultOrError) {
    if (!resultOrError) return false;
    if (resultOrError.status === 404) return true;
    let text = ((resultOrError.reason || resultOrError.message) || '') + '';
    return /not\s*found/i.test(text) || /\b404\b/.test(text);
}

/**
 * Perform an idempotent picture-book delete against every delete surface.
 * @param {string} objectId  book group objectId OR olio.pb.book objectId (backend reset() accepts either)
 * @param {Function|null} reloadFn  optional async reload; ALWAYS invoked after the attempt
 * @returns {Promise<boolean>} true when the book is gone (deleted now, or already absent)
 */
async function performPbDelete(objectId, reloadFn) {
    let outcome = null;         // 'deleted' | 'gone'
    let hardError = null;
    try {
        let result = await resetPictureBook(objectId);
        if (result && result.reset) outcome = 'deleted';
        else if (pbDeleteIsGone(result)) outcome = 'gone';
        else hardError = (result && result.reason) || 'Failed to delete book';
    } catch (e) {
        if (pbDeleteIsGone(e)) outcome = 'gone';
        else hardError = (e && e.message) || 'Failed to delete book';
    }
    if (outcome === 'deleted') page.toast('success', 'Picture book deleted');
    else if (outcome === 'gone') page.toast('info', 'Already removed');
    else page.toast('error', hardError);
    // Always clear the server search cache and reload — even on a hard error — so a stale row for a
    // book that is already gone can never survive the attempt.
    am7client.clearCache(0, true);
    if (reloadFn) { try { await reloadFn(); } catch (_) {} }
    return !!outcome;
}

async function loadPendingExtractions() {
    pendingExtractionsLoading = true;
    m.redraw();
    try {
        let rows = await listExtractCheckpoints();
        pendingExtractions = Array.isArray(rows) ? rows : [];
    } catch (e) {
        pendingExtractions = [];
    }
    pendingExtractionsLoading = false;
    m.redraw();
}

function pendingExtractionLabel(row) {
    if (row.workMissing) return 'Source document no longer exists';
    return row.workName || 'Untitled';
}

async function discardPendingExtraction(row) {
    if (!row || !row.workObjectId) return;
    let key = row.noteObjectId || row.workObjectId;
    if (pendingExtractionDiscarding[key]) return;
    let ok = await Dialog.confirm({
        title: 'Discard unfinished extraction',
        message: 'Discard the saved progress for "' + pendingExtractionLabel(row) + '" (' + describeCheckpointRow(row) + ')?'
            + ' The scenes extracted so far will be lost.',
        confirmLabel: 'Discard', confirmIcon: 'delete', destructive: true
    });
    if (!ok) return;
    pendingExtractionDiscarding[key] = true;
    m.redraw();
    try {
        let deleted = await discardExtractCheckpoints(row.workObjectId, { startOffset: row.startOffset, endOffset: row.endOffset });
        page.toast(deleted ? 'success' : 'info', deleted ? 'Unfinished extraction discarded' : 'Already removed');
    } catch (e) {
        page.toast('error', (e && e.message) || 'Failed to discard the unfinished extraction');
    }
    delete pendingExtractionDiscarding[key];
    await loadPendingExtractions();
}

// The wizard can discard the checkpoint (Step 1 banner) or turn it into a book, so the lists are
// re-read when it closes — this view only loads them on oninit.
function openPendingExtraction(row) {
    pictureBookFromId(row.workObjectId, row.workName, reloadSelectorLists);
}

function renderPendingExtractionRow(row, i) {
    let key = row.noteObjectId || (row.workObjectId + ':' + i);
    let busy = !!pendingExtractionDiscarding[key];
    let canOpen = !row.workMissing;
    return m('div', {
        key: key,
        'data-pb-checkpoint-row': '1',
        'data-pb-checkpoint-work': row.workObjectId,
        class: 'flex items-center justify-between border border-yellow-300 dark:border-yellow-700 rounded px-4 py-3'
            + (canOpen ? ' cursor-pointer hover:bg-yellow-50 dark:hover:bg-yellow-900/20' : ' opacity-75'),
        onclick: function () { if (canOpen) openPendingExtraction(row); }
    }, [
        m('div', { class: 'flex items-center gap-3 min-w-0' }, [
            m('span', { class: 'material-symbols-outlined text-yellow-500' }, 'history'),
            m('div', { class: 'min-w-0' }, [
                m('div', { class: 'font-medium text-sm truncate' }, pendingExtractionLabel(row)),
                m('div', { class: 'text-xs text-gray-500' }, describeCheckpointRow(row)
                    + (row.updatedAt ? ' · last saved ' + formatCheckpointTime(row.updatedAt) : ''))
            ])
        ]),
        m('div', { class: 'flex items-center gap-1 shrink-0' }, [
            canOpen ? m('button', {
                class: 'text-gray-400 hover:text-blue-600 p-1',
                title: row.complete ? 'Open and review the saved scenes' : 'Open and resume the extraction',
                'data-pb-checkpoint-open': '1',
                disabled: busy,
                onclick: function (e) { e.stopPropagation(); openPendingExtraction(row); }
            }, m('span', { class: 'material-symbols-outlined text-lg' }, 'resume')) : null,
            m('button', {
                class: 'text-red-400 hover:text-red-600 p-1',
                title: 'Discard the saved progress',
                'data-pb-checkpoint-discard': '1',
                disabled: busy,
                onclick: function (e) { e.stopPropagation(); discardPendingExtraction(row); }
            }, m('span', { class: 'material-symbols-outlined text-lg' }, busy ? 'hourglass_empty' : 'delete'))
        ])
    ]);
}

// The server writes Java's ZonedDateTime.toString(), e.g. 2026-10-01T22:12:18.2Z[GMT]; Date.parse
// rejects the bracketed zone id.
function formatCheckpointTime(iso) {
    let d = new Date(String(iso).replace(/\[[^\]]*\]$/, ''));
    if (isNaN(d.getTime())) return String(iso);
    return d.toLocaleString();
}

function renderPendingExtractions() {
    if (!pendingExtractions.length) {
        return pendingExtractionsLoading ? m('div', { class: 'text-sm text-gray-500 mb-6' }, 'Checking for unfinished extractions...') : null;
    }
    return m('div', { class: 'mb-6' }, [
        m('div', { class: 'text-xs font-medium text-gray-500 uppercase tracking-wide mb-2' }, 'Unfinished Extractions'),
        m('div', { class: 'text-xs text-gray-500 mb-2' },
            'Extractions that stopped before a book was created. Open one to resume, or discard its saved progress.'),
        m('div', { 'data-pb-checkpoint-list': '1', class: 'grid grid-cols-1 gap-2' }, pendingExtractions.map(renderPendingExtractionRow))
    ]);
}

// Reload every selector list — a stale entry may be in either of them (PB2 books, or an unfinished
// extraction that has since become a book or been discarded).
async function reloadSelectorLists() {
    await loadPb2Books();
    await loadPendingExtractions();
}

async function deletePb2BookFromList(b) {
    if (!b || !b.objectId) return;
    let ok = await Dialog.confirm({ title: 'Delete Picture Book', message: 'Delete "' + (b.name || 'this book') + '"? Scenes, characters, images, workflow, world and roles will be removed.', confirmLabel: 'Delete', confirmIcon: 'delete', destructive: true });
    if (!ok) return;
    // Backend reset() accepts either data.group objectId or olio.pb.book objectId.
    await performPbDelete(b.objectId, reloadSelectorLists);
}

// Whole-series delete: the series card's own delete removes every chapter, the shared series world
// and the series record in one call. Per-chapter delete (renderPb2BookRow) stays available alongside.
async function deletePb2SeriesFromList(g) {
    if (!g || !g.seriesKey || g.seriesKey === '__standalone__') return;
    let label = (g.seriesName && g.seriesName !== g.seriesKey) ? g.seriesName : 'this series';
    let n = g.chapters ? g.chapters.length : 0;
    let ok = await Dialog.confirm({
        title: 'Delete Series',
        message: 'Delete "' + label + '" and all ' + n + ' chapter' + (n !== 1 ? 's' : '')
            + '? Every chapter\'s scenes, characters and images, plus the shared series world, will be removed.',
        confirmLabel: 'Delete series', confirmIcon: 'delete', destructive: true
    });
    if (!ok) return;
    let outcome = null;
    let hardError = null;
    try {
        let result = await deletePictureBookSeries(g.seriesKey);
        if (result && result.deleted) outcome = 'deleted';
        else if (pbDeleteIsGone(result)) outcome = 'gone';
        else hardError = (result && result.reason) || 'Failed to delete series';
    } catch (e) {
        if (pbDeleteIsGone(e)) outcome = 'gone';
        else hardError = (e && e.message) || 'Failed to delete series';
    }
    if (outcome === 'deleted') page.toast('success', 'Series deleted');
    else if (outcome === 'gone') page.toast('info', 'Already removed');
    else page.toast('error', hardError);
    am7client.clearCache(0, true);
    try { await reloadSelectorLists(); } catch (_) {}
}

// ── Health check + orphan cleanup (list view) ───────────────────────────
// Checks are read-only; nothing is changed until the user clicks Repair (health) or confirms the
// orphan purge. Both act through the server's code paths so every environment heals the same way.

let pbHealth = null;                    // last org health report; null until "Check health"
let pbHealthLoading = false;
let pbHealthError = null;
let pbHealthRepairing = false;
let pbHealthOverwriteTemplates = false; // explicit opt-in: drifted prompt templates are only reported otherwise
let pbOrphanScanning = false;
let pbOrphanPurging = false;
let pbOrphanOrgWide = false;            // AccountAdministrators only: whole-organization scope

function pbIsAdmin() {
    let roles = page.context && page.context() && page.context().roles;
    return !!(roles && roles.admin);
}

function pbHealthSeverityIcon(sev) {
    let s = String(sev || '').toUpperCase();
    if (s === 'ERROR') return m('span', { class: 'material-symbols-outlined text-red-500' }, 'error');
    if (s === 'WARN') return m('span', { class: 'material-symbols-outlined text-yellow-500' }, 'warning');
    return m('span', { class: 'material-symbols-outlined text-blue-500' }, 'info');
}

function pbFindingKey(f, i) {
    let r = f.refs || {};
    return [f.code, r.model, r.objectId || r.id, r.slug, r.name, i].filter(x => x !== undefined && x !== null).join(':');
}

function pbFindingLabel(f) {
    let r = f.refs || {};
    let prefix = r.slug ? r.slug + ': ' : '';
    return prefix + (f.message || f.code);
}

/** Repair is possible when the server reports healable findings, or drift is present and overwrite was opted into. */
function pbHealthCanRepair() {
    let s = summarizeHealth(pbHealth);
    return s.healable > 0 || (s.hasDrift && pbHealthOverwriteTemplates);
}

export async function checkOrgHealth() {
    pbHealthLoading = true;
    pbHealthError = null;
    m.redraw();
    try {
        pbHealth = await orgHealth();
    } catch (e) {
        pbHealth = null;
        pbHealthError = (e && e.message) || 'Health check failed';
    }
    pbHealthLoading = false;
    m.redraw();
}

function pbHealOutcomeToast(result) {
    let healed = Array.isArray(result && result.healed) ? result.healed.length : 0;
    let skipped = Array.isArray(result && result.skipped) ? result.skipped.length : 0;
    let s = summarizeHealth(result);
    let msg = healed + ' repair' + (healed !== 1 ? 's' : '') + ' applied'
        + (skipped ? ', ' + skipped + ' skipped' : '')
        + (s.errors ? '; ' + s.errors + (s.errors !== 1 ? ' errors remain' : ' error remains') : '');
    page.toast(s.errors ? 'info' : 'success', msg);
}

export async function repairOrgHealth() {
    if (!pbHealth || pbHealthRepairing || !pbHealthCanRepair()) return;
    let s = summarizeHealth(pbHealth);
    let ok = await Dialog.confirm({
        title: 'Repair Picture Books',
        message: 'Apply ' + s.healable + ' repair' + (s.healable !== 1 ? 's' : '') + ' across your picture books?'
            + (pbHealthOverwriteTemplates && s.hasDrift ? ' Drifted prompt templates will be overwritten with the shipped versions.' : '')
            + ' Nothing is re-rendered; missing scene rows are backfilled from the images already saved.',
        confirmLabel: 'Repair', confirmIcon: 'build'
    });
    if (!ok) return;
    pbHealthRepairing = true;
    m.redraw();
    try {
        let result = await healOrg({ overwriteTemplates: !!pbHealthOverwriteTemplates });
        pbHealth = result;
        pbHealOutcomeToast(result);
    } catch (e) {
        page.toast('error', (e && e.message) || 'Repair failed');
    }
    pbHealthRepairing = false;
    am7client.clearCache(0, true);
    try { await reloadSelectorLists(); } catch (_) {}
    m.redraw();
}

function pbOrphanScope() {
    return (pbOrphanOrgWide && pbIsAdmin()) ? 'org' : 'own';
}

function pbOrphanSummaryText(scan) {
    let parts = (scan && Array.isArray(scan.categories) ? scan.categories : [])
        .filter(c => c && Number(c.count) > 0)
        .map(c => c.count + ' × ' + c.code);
    return parts.join(', ');
}

export async function cleanupOrphans() {
    if (pbOrphanScanning || pbOrphanPurging) return;
    let scope = pbOrphanScope();
    pbOrphanScanning = true;
    m.redraw();
    let scan = null;
    try {
        scan = await listOrphans(scope);
    } catch (e) {
        pbOrphanScanning = false;
        page.toast('error', (e && e.message) || 'Orphan scan failed');
        m.redraw();
        return;
    }
    pbOrphanScanning = false;
    m.redraw();
    let total = countOrphans(scan);
    if (total === 0) {
        page.toast('info', scope === 'org' ? 'No orphaned picture book records in this organization' : 'No orphaned picture book records of yours');
        return;
    }
    let ok = await Dialog.confirm({
        title: 'Clean Up Orphans',
        message: 'Permanently delete ' + total + ' orphaned record' + (total !== 1 ? 's' : '')
            + (scope === 'org' ? ' across the whole organization' : ' left behind by your failed or deleted picture books')
            + ' (' + pbOrphanSummaryText(scan) + ')? Live books are never touched.',
        confirmLabel: 'Delete orphans', confirmIcon: 'delete_sweep', destructive: true
    });
    if (!ok) return;
    pbOrphanPurging = true;
    m.redraw();
    try {
        let result = await purgeOrphans(scope, {});
        let deleted = Number(result && result.deleted) || 0;
        let denied = Number(result && result.denied) || 0;
        let failed = Number(result && result.failed) || 0;
        let msg = deleted + ' orphan' + (deleted !== 1 ? 's' : '') + ' deleted'
            + (denied ? ', ' + denied + ' denied' : '')
            + (failed ? ', ' + failed + ' failed' : '');
        page.toast(failed || denied ? 'info' : 'success', msg);
    } catch (e) {
        page.toast('error', (e && e.message) || 'Orphan cleanup failed');
    }
    pbOrphanPurging = false;
    am7client.clearCache(0, true);
    try { await reloadSelectorLists(); } catch (_) {}
    if (pbHealth) { try { await checkOrgHealth(); } catch (_) {} }
    m.redraw();
}

function renderHealthFindings() {
    let findings = (pbHealth && Array.isArray(pbHealth.findings)) ? pbHealth.findings.filter(Boolean) : [];
    if (!findings.length) {
        return m('div', { 'data-pb-health-clean': '1', class: 'flex items-center gap-2 text-sm text-green-700 dark:text-green-300 mb-2' }, [
            m('span', { class: 'material-symbols-outlined text-green-500' }, 'check_circle'),
            'No problems found.'
        ]);
    }
    return m('div', { 'data-pb-health-findings': '1', class: 'grid grid-cols-1 gap-2 mb-2 max-h-96 overflow-y-auto pr-1' }, findings.map(function (f, i) {
        return m('div', {
            key: pbFindingKey(f, i),
            'data-pb-health-finding': f.code,
            'data-pb-health-severity': String(f.severity || '').toUpperCase(),
            class: 'flex items-center justify-between border border-yellow-300 dark:border-yellow-700 rounded px-4 py-2'
        }, [
            m('div', { class: 'flex items-center gap-3 min-w-0' }, [
                pbHealthSeverityIcon(f.severity),
                m('div', { class: 'min-w-0' }, [
                    m('div', { class: 'text-sm' }, pbFindingLabel(f)),
                    m('div', { class: 'text-xs text-gray-500' }, f.code + (f.healable ? ' · repairable' : ''))
                ])
            ])
        ]);
    }));
}

export function renderHealthPanel() {
    let s = summarizeHealth(pbHealth);
    let busy = pbHealthLoading || pbHealthRepairing || pbOrphanScanning || pbOrphanPurging;
    return m('div', { 'data-pb-health-panel': '1', class: 'mb-6' }, [
        m('div', { class: 'text-xs font-medium text-gray-500 uppercase tracking-wide mb-2' }, 'Health'),
        m('div', { class: 'text-xs text-gray-500 mb-2' },
            'Check every picture book you created for missing or broken settings. Checking changes nothing; Repair fixes what it can.'),
        pbHealth ? renderHealthFindings() : null,
        pbHealthError ? m('div', { 'data-pb-health-error': '1', class: 'text-sm text-red-600 mb-2' }, pbHealthError) : null,
        pbHealth && s.hasDrift ? m('label', { class: 'flex items-center gap-2 text-sm mb-2 cursor-pointer' }, [
            m('input', {
                type: 'checkbox',
                'data-pb-health-overwrite-templates': '1',
                checked: pbHealthOverwriteTemplates,
                disabled: busy,
                onchange: function (e) { pbHealthOverwriteTemplates = !!e.target.checked; }
            }),
            'Overwrite drifted prompt templates with the shipped versions'
        ]) : null,
        m('div', { class: 'flex flex-wrap items-center gap-2' }, [
            m('button', {
                class: 'flex items-center gap-2 border dark:border-gray-700 rounded px-3 py-2 text-sm hover:bg-gray-50 dark:hover:bg-gray-800',
                'data-pb-health-check': '1',
                disabled: busy,
                onclick: checkOrgHealth
            }, [
                m('span', { class: 'material-symbols-outlined text-lg' }, pbHealthLoading ? 'hourglass_empty' : 'health_and_safety'),
                pbHealth ? 'Re-check health' : 'Check health'
            ]),
            pbHealth ? m('button', {
                class: 'flex items-center gap-2 rounded px-3 py-2 text-sm text-white bg-blue-600 hover:bg-blue-700 disabled:opacity-50 disabled:cursor-not-allowed',
                'data-pb-health-repair': '1',
                disabled: busy || !pbHealthCanRepair(),
                title: pbHealthCanRepair() ? 'Apply every repairable finding' : 'Nothing repairable was found',
                onclick: repairOrgHealth
            }, [
                m('span', { class: 'material-symbols-outlined text-lg' }, pbHealthRepairing ? 'hourglass_empty' : 'build'),
                'Repair'
            ]) : null,
            m('button', {
                class: 'flex items-center gap-2 border border-red-300 dark:border-red-700 text-red-700 dark:text-red-300 rounded px-3 py-2 text-sm hover:bg-red-50 dark:hover:bg-red-900/20',
                'data-pb-orphans-scan': '1',
                disabled: busy,
                title: 'Find and delete records left behind by failed extractions and deleted books',
                onclick: cleanupOrphans
            }, [
                m('span', { class: 'material-symbols-outlined text-lg' }, (pbOrphanScanning || pbOrphanPurging) ? 'hourglass_empty' : 'delete_sweep'),
                'Clean up orphans'
            ]),
            pbIsAdmin() ? m('label', { class: 'flex items-center gap-2 text-sm cursor-pointer ml-1' }, [
                m('input', {
                    type: 'checkbox',
                    'data-pb-orphans-org-wide': '1',
                    checked: pbOrphanOrgWide,
                    disabled: busy,
                    onchange: function (e) { pbOrphanOrgWide = !!e.target.checked; }
                }),
                'Whole organization'
            ]) : null
        ])
    ]);
}

var workSelectorView = {
    oninit: function () {
        // Issue 9: check for AccountUsers role
        let roles = page.context && page.context() && page.context().roles;
        pbRoleWarning = !(roles && roles.user);
        loadPb2Books();
        loadPendingExtractions();
    },
    view: function () {
        return m('div', { class: 'p-4 max-w-3xl' }, [
            // Issue 9: role warning banner
            pbRoleWarning ? m('div', { class: 'mb-4 p-3 rounded bg-yellow-50 dark:bg-yellow-900/20 border border-yellow-300 dark:border-yellow-700 text-sm text-yellow-800 dark:text-yellow-200 flex items-center gap-2' }, [
                m('span', { class: 'material-symbols-outlined text-yellow-500' }, 'warning'),
                'You need the AccountUsers role to use Picture Book features.'
            ]) : null,

            m('div', { class: 'flex items-center gap-2 mb-4' }, [
                m('span', { class: 'material-symbols-outlined text-2xl' }, 'auto_stories'),
                m('h2', { class: 'text-xl font-semibold' }, 'Picture Book')
            ]),

            // PB2 native books
            pb2Books.length > 0 ? m('div', { class: 'mb-6' }, [
                m('div', { class: 'text-xs font-medium text-gray-500 uppercase tracking-wide mb-2' }, 'Picture Books'),
                m('div', { 'data-pb2-book-list': true, class: 'grid grid-cols-1 gap-2' }, renderPb2BookList())
            ]) : pb2Loading ? m('div', { class: 'text-sm text-gray-500 mb-6' }, 'Loading picture books...') : null,

            // Checkpoints with no book behind them yet
            renderPendingExtractions(),

            // Health check / repair / orphan cleanup (read-only until Repair or purge is confirmed)
            renderHealthPanel(),

            // New picture book
            m('div', { class: 'text-xs font-medium text-gray-500 uppercase tracking-wide mb-2' },
                (pb2Books.length > 0 || pendingExtractions.length > 0) ? 'Create New' : 'Select a document'),
            m('div', { class: 'flex flex-col gap-3' }, [
                m('button', {
                    class: 'flex items-center gap-3 border dark:border-gray-700 rounded px-4 py-3 cursor-pointer hover:bg-gray-50 dark:hover:bg-gray-800 text-left',
                    onclick: function () { openDocumentPicker('data.note'); }
                }, [
                    m('span', { class: 'material-symbols-outlined text-blue-500' }, 'note'),
                    m('div', [
                        m('div', { class: 'font-medium text-sm' }, 'Browse Notes'),
                        m('div', { class: 'text-xs text-gray-500' }, 'Text notes with story content')
                    ]),
                    m('span', { class: 'material-symbols-outlined text-gray-400 ml-auto' }, 'chevron_right')
                ]),
                m('button', {
                    class: 'flex items-center gap-3 border dark:border-gray-700 rounded px-4 py-3 cursor-pointer hover:bg-gray-50 dark:hover:bg-gray-800 text-left',
                    onclick: function () { openDocumentPicker('data.data'); }
                }, [
                    m('span', { class: 'material-symbols-outlined text-green-500' }, 'description'),
                    m('div', [
                        m('div', { class: 'font-medium text-sm' }, 'Browse Documents'),
                        m('div', { class: 'text-xs text-gray-500' }, 'PDF, DOCX, and text files')
                    ]),
                    m('span', { class: 'material-symbols-outlined text-gray-400 ml-auto' }, 'chevron_right')
                ])
            ])
        ]);
    }
};

// ── Picture Book Viewer ───────────────────────────────────────────────

let viewerBookId = null;
let viewerWorkName = '';
let viewerScenes = [];
let imageUrls = {};      // imageObjectId → resolved media URL
let characterNames = {}; // charPerson objectId → display name (see resolveCharacterNames)
let viewerLoading = false;
let viewerError = null;
// P7-3: whether the book on screen is a PB1 book being shown read-only (it has scenes but no
// olio.pb.book — "replaced by V3 — import").
let viewerLegacy = false;
// P7-4: an import of the PB1 book on screen is in flight (POST /migrate-v1); the notice's button is
// disabled meanwhile so a double click cannot queue a second import that would 409 on the slug.
let viewerImporting = false;


// Reader nav state (currentPage: 0 = cover, 1..N = scene pages; fullscreen). Held in one object owned
// here and passed to the shared ReaderShell (components/readerShell.js): the shell mutates it, and the
// route wrapper below reads `pbReader.fullscreen` to decide whether to render layout chrome. Keeping
// nav + keyboard + page-dots + export in the shell is what gives ChapBook the same reader for free.
let pbReader = { currentPage: 0, fullscreen: false };

// Blurb editing removed — viewer is read-only; editing done via wizard

async function loadViewer(bookObjectId) {
    if (!bookObjectId || bookObjectId === 'undefined') return;
    viewerLoading = true;
    viewerError = null;
    viewerScenes = [];
    imageUrls = {};
    characterNames = {};
    viewerLegacy = false;
    viewerImporting = false;
    pbReader.currentPage = 0;
    pbReader.fullscreen = false;
    clearImageCache();
    m.redraw();

    // P7-3: this route is only a bridge. A book with a V3 record (a PB1 group bridged via /pb2, or a
    // pb2 book oid handed straight to this route) opens in the V3 reader; the redirect replaces the
    // history entry so Back does not bounce through here. viewerLoading stays true across the redirect
    // so the empty state never flashes. Anything else (a pure PB1 book, or a source document with no
    // book yet) continues below.
    {
        let pb2 = null;
        try { pb2 = await resolvePb2BookObjectId(bookObjectId); } catch (e) { pb2 = null; }
        if (pb2) {
            m.route.set('/picture-book/v2/' + pb2, null, { replace: true });
            return;
        }
    }
    try {
        // Resolve the title: a legacy book group, the source document itself when the route was
        // opened straight from a data.data / data.note objectId (no book generated yet), or a PB2
        // olio.pb.book when the route id is a PB2 book objectId (/{id}/scenes accepts either, so the
        // viewer works for it — but none of the PB1 lookups know its name).
        let resolvedName = null;
        for (let type of ['auth.group', 'data.data', 'data.note', 'olio.pb.book']) {
            try {
                let q = am7client.newQuery(type);
                q.field('objectId', bookObjectId);
                q.range(0, 1);
                let qr = await am7client.search(q);
                if (qr && qr.results && qr.results.length > 0) {
                    resolvedName = qr.results[0].name || '';
                    break;
                }
            } catch (e) {}
        }
        if (!resolvedName) {
            // A shared PB2 chapter the search cannot see for this caller: the /books DTO list
            // (same source the selector uses) still carries its name.
            try {
                if (!pb2Books.length) {
                    let all = await listPb2Books();
                    pb2Books = Array.isArray(all) ? all : [];
                }
                let known = pb2Books.find(function (b) { return b.objectId === bookObjectId; });
                if (known) resolvedName = known.name || known.title || known.slug || '';
            } catch (e) {}
        }
        // Never leave the 'Loading...' placeholder in place: it is what the wizard would otherwise
        // adopt as the book/series name.
        viewerWorkName = resolvedName || '';
        m.redraw();

        let scenes = [];
        try { scenes = await loadPictureBook(bookObjectId); } catch (e) { /* meta may not exist */ }
        viewerScenes = Array.isArray(scenes) ? scenes : [];
        // P7-3: scenes but no V3 record (the redirect above did not fire) ⇒ a PB1 book shown read-only.
        viewerLegacy = viewerScenes.length > 0;

        if (viewerScenes.length) {
            // Both resolutions are independent lookups over the same loaded scenes — run them
            // together rather than serially, mirroring resolveAllImageUrls' own Promise.all shape.
            let resolved = await Promise.all([
                resolveAllImageUrls(viewerScenes),
                resolveCharacterNames(bookObjectId)
            ]);
            imageUrls = resolved[0];
            characterNames = resolved[1];
        }
    } catch (e) {
        viewerError = 'Failed to load picture book: ' + (e.message || '');
    }
    viewerLoading = false;
    m.redraw();
}

function getImageUrl(imageObjectId) {
    return imageObjectId ? (imageUrls[imageObjectId] || null) : null;
}

// Cover image = first scene's image (cover created last, uses first scene)
function getCoverImageUrl() {
    if (!viewerScenes.length) return null;
    return getImageUrl(viewerScenes[0].imageObjectId);
}

// Blurb editing removed — viewer is read-only; use "Edit Book" to reopen wizard

// Export as self-contained HTML is handled by ReaderShell (see components/readerShell.js).
// PictureBook passes its export params (title suffix, scene noun, etc.) as attrs so the exported
// file is byte-for-byte identical to the legacy exportPictureBook() implementation.

// ── Render: Cover Page (ReaderShell renderCover slot) ─────────────────

function renderCover(nav) {
    let coverImg = getCoverImageUrl();
    return m('div', {
        class: 'flex flex-col items-center justify-center min-h-[60vh] relative overflow-hidden rounded-lg',
        style: 'background: linear-gradient(135deg, #1a1a2e 0%, #16213e 50%, #0f3460 100%);'
    }, [
        coverImg ? m('img', {
            src: coverImg,
            class: 'absolute inset-0 w-full h-full object-cover opacity-50'
        }) : null,
        m('div', { class: 'relative z-10 text-center p-8' }, [
            m('h1', {
                class: 'text-4xl font-bold text-white mb-3',
                style: 'text-shadow: 0 2px 8px rgba(0,0,0,0.7); font-family: Georgia, serif;'
            }, viewerWorkName || 'Untitled'),
            m('p', { class: 'text-lg text-gray-300 opacity-70' },
                viewerScenes.length + ' Scene' + (viewerScenes.length !== 1 ? 's' : '')),
            m('button', {
                class: 'mt-8 px-6 py-2 bg-white/20 hover:bg-white/30 text-white rounded-full backdrop-blur-sm transition-colors',
                onclick: function () { nav.goToPage(1); }
            }, [
                m('span', { class: 'material-symbols-outlined align-middle mr-1 text-base' }, 'arrow_forward'),
                'Begin'
            ])
        ])
    ]);
}

// ── Render: Scene Page (ReaderShell renderPage slot) ──────────────────

/**
 * Character name badges for a scene. Returns null when nothing resolves, so the reader shows no
 * badge strip at all rather than an empty row or a row of UUIDs.
 * @param {Array} chars  scene `characters` entries (objectId strings and/or {name:...} maps)
 */
function renderCharacterBadges(chars) {
    let labels = sceneCharacterLabels(chars, characterNames);
    if (labels.length === 0) return null;
    return m('div', { class: 'flex flex-wrap gap-1.5 mt-4 justify-center' },
        labels.map(function (label) {
            return m('span', {
                key: label,
                class: 'text-xs px-2.5 py-1 bg-blue-100 dark:bg-blue-900/50 text-blue-700 dark:text-blue-300 rounded-full'
            }, label);
        })
    );
}

function renderScenePage(scene, pageNumber, nav) {
    if (!scene) return m('div', { class: 'text-sm text-gray-500 italic p-4' }, 'No scene data.');

    let imgUrl = getImageUrl(scene.imageObjectId);

    return m('div', { class: 'flex flex-col items-center' }, [
        // Hero image
        imgUrl
            ? m('img', {
                src: imgUrl,
                class: 'w-full rounded-lg mb-4',
                style: 'max-height: 55vh; object-fit: contain;'
            })
            : m('div', {
                class: 'w-full rounded-lg mb-4 bg-gray-100 dark:bg-gray-800 flex items-center justify-center',
                style: 'height: 240px;'
            }, m('span', { class: 'material-symbols-outlined text-gray-400 text-5xl' }, 'image')),

        // Title
        m('h2', {
            class: 'text-2xl font-semibold mb-3 text-center',
            style: 'font-family: Georgia, serif;'
        }, scene.title || 'Untitled Scene'),

        // Blurb (read-only)
        m('div', { class: 'max-w-2xl w-full px-4' },
            m('p', {
                class: 'text-base text-gray-700 dark:text-gray-300 text-center italic',
                style: 'line-height: 1.8; font-family: Georgia, serif;'
            }, (scene.description || scene.summary || '') || m('em', { class: 'text-gray-400 not-italic' }, 'No blurb yet.'))
        ),

        // Character badges — names, never raw objectIds. The map is filtered BEFORE the length
        // check so a scene whose ids all fail to resolve renders no empty badge strip.
        renderCharacterBadges(scene.characters),

        // Page number
        m('div', { class: 'mt-6 text-xs text-gray-400 text-center' },
            'Page ' + pageNumber + ' of ' + viewerScenes.length)
    ]);
}

// renderBlurbDisplay and renderBlurbEditor removed — viewer is read-only

// ── Reader body slots (loading / error / empty) ───────────────────────

function renderViewerLoading() {
    return m('div', { class: 'text-sm text-gray-500 text-center py-12' }, 'Loading picture book...');
}

function renderViewerError() {
    return m('div', { class: 'text-center py-12' }, [
        m('div', { class: 'text-red-500 text-sm mb-6' }, viewerError),
        m('button', {
            class: 'btn btn-danger px-6 py-2',
            onclick: async function () {
                let ok = await Dialog.confirm({ title: 'Delete Picture Book', message: 'Delete this picture book?', confirmLabel: 'Delete', confirmIcon: 'delete', destructive: true });
                if (!ok) return;
                let gone = await performPbDelete(viewerBookId, null);
                if (gone) m.route.set('/picture-book');
            }
        }, [
            m('span', { class: 'material-symbols-outlined align-middle mr-1 text-base' }, 'delete'),
            'Delete Book'
        ])
    ]);
}

function renderViewerEmpty() {
    return m('div', { class: 'text-center py-12' }, [
        m('span', { class: 'material-symbols-outlined text-5xl text-gray-300 mb-4' }, 'auto_stories'),
        m('div', { class: 'text-sm text-gray-500 mb-6' },
            'No picture book has been generated for this document yet.'),
        m('div', { class: 'flex gap-2 justify-center' }, [
            m('button', {
                class: 'btn btn-primary px-6 py-2',
                onclick: function () {
                    pictureBookFromId(viewerBookId, viewerWorkName);
                }
            }, [
                m('span', { class: 'material-symbols-outlined align-middle mr-1 text-base' }, 'auto_awesome'),
                'Generate Picture Book'
            ]),
            m('button', {
                class: 'btn btn-danger px-6 py-2',
                title: 'Delete this incomplete book',
                onclick: async function () {
                    let ok = await Dialog.confirm({ title: 'Delete Picture Book', message: 'Delete this incomplete picture book?', confirmLabel: 'Delete', confirmIcon: 'delete', destructive: true });
                    if (!ok) return;
                    let gone = await performPbDelete(viewerBookId, null);
                    if (gone) m.route.set('/picture-book');
                }
            }, [
                m('span', { class: 'material-symbols-outlined align-middle mr-1 text-base' }, 'delete'),
                'Delete'
            ])
        ]),
        m('div', { class: 'mt-4' }, [
            m('a', {
                class: 'text-blue-500 underline cursor-pointer text-xs',
                onclick: function () { m.route.set('/picture-book'); }
            }, 'or select a different document')
        ])
    ]);
}

// P7-3: the "replaced by V3 — import" notice for a PB1 book shown read-only under v3. P7-4: its Import
// button runs /migrate-v1 and opens the V3 reader on the imported book, with the result on top.
function renderViewerLegacyNotice() {
    if (!viewerLegacy) return null;
    return m('div', {
        class: 'mb-4 p-3 rounded bg-amber-50 dark:bg-amber-900/20 border border-amber-300 dark:border-amber-700 text-sm text-amber-900 dark:text-amber-100 flex items-start gap-2',
        'data-pb1-legacy-notice': '1'
    }, [
        m('span', { class: 'material-symbols-outlined text-amber-500 mt-0.5' }, 'history'),
        m('div', { class: 'flex-1' }, [
            m('div', { class: 'font-medium' }, 'This picture book predates V3 and is shown read-only.'),
            m('div', { class: 'text-xs mt-1 opacity-90' },
                'The PB1 renderer has been replaced by V3. Import the book to open it in the V3 workspace (render, review and style it there). '
                + 'Scene text, rendered scene images and landscapes are carried over; portraits, composites and the workflow are not, and nothing here is changed.')
        ]),
        m('button', {
            class: 'btn btn-primary px-3 py-1 text-xs whitespace-nowrap',
            'data-pb1-import': '1',
            disabled: viewerImporting,
            onclick: function () { importLegacyBook(); }
        }, [
            m('span', { class: 'material-symbols-outlined align-middle mr-1 text-base' }, viewerImporting ? 'hourglass_top' : 'upload'),
            viewerImporting ? 'Importing…' : 'Import into V3'
        ])
    ]);
}

/**
 * P7-4: pure — the one-line summary of a /migrate-v1 result (normalizeMigration shape):
 * "3 scenes imported, 1 failed, 2 landscapes imported".
 */
export function migrationSummaryText(r) {
    let parts = [r.scenesImported + ' scene' + (r.scenesImported !== 1 ? 's' : '') + ' imported'];
    if (r.scenesFailed) parts.push(r.scenesFailed + ' failed');
    parts.push(r.landscapesImported + ' landscape' + (r.landscapesImported !== 1 ? 's' : '') + ' imported');
    return parts.join(', ');
}

// P7-4: the result dialog body — counts plus every server warning, verbatim (the server already strips
// raw record dumps out of them). Opened over the V3 reader so the user reads it where the book now is.
function renderMigrationResult(r) {
    return m('div', { class: 'text-sm text-gray-700 dark:text-gray-300', 'data-pb1-import-result': '1' }, [
        m('div', { class: 'font-medium' }, migrationSummaryText(r)),
        r.slug ? m('div', { class: 'text-xs mt-1 opacity-80' }, 'V3 book "' + r.slug + '". Scene images and landscapes are carried over unapproved — review them in the V3 workspace; portraits, composites and bindings are rendered there.') : null,
        r.warnings.length ? m('div', { class: 'mt-3' }, [
            m('div', { class: 'text-xs font-medium text-amber-700 dark:text-amber-300' }, r.warnings.length + ' warning' + (r.warnings.length !== 1 ? 's' : '')),
            m('ul', { class: 'list-disc pl-5 mt-1 text-xs space-y-1 max-h-48 overflow-y-auto' },
                r.warnings.map(function (w) { return m('li', w); }))
        ]) : null
    ]);
}

/**
 * P7-4: Import the PB1 book on screen into V3 — POST /migrate-v1 {groupObjectId} — then open the
 * V3 reader on the new olio.pb.book and show the result (scenes / landscapes imported, failures,
 * warnings) over it. PB1 records are never modified by the server, so a failure leaves this view as
 * it was: the error (404 no meta, 409 slug already taken, 500) goes to a toast and the button re-arms.
 */
export async function importLegacyBook() {
    if (!viewerLegacy || viewerImporting || !viewerBookId) return;
    let groupOid = viewerBookId;
    viewerImporting = true;
    m.redraw();
    let result;
    try {
        result = normalizeMigration(await migrateV1Book(groupOid));
    } catch (e) {
        viewerImporting = false;
        page.toast('error', (e && e.message) || 'Import failed');
        m.redraw();
        return;
    }
    viewerImporting = false;
    if (!result.bookObjectId) {
        page.toast('error', 'Import returned no V3 book');
        m.redraw();
        return;
    }
    am7client.clearCache(0, true);
    m.route.set('/picture-book/v2/' + result.bookObjectId);
    Dialog.open({
        title: 'Imported into V3',
        size: 'sm',
        content: renderMigrationResult(result),
        actions: [{ label: 'Close', icon: 'close', attrs: { 'data-pb1-import-close': '1' }, onclick: function () { Dialog.close(); } }]
    });
    return result;
}

// ── Header action slots (between chevrons/export/fullscreen) ───────────

function renderViewerActionsLeft(nav) {
    // Edit Book — reopen wizard. P7-3: not for a PB1 book shown read-only — the wizard has no image
    // steps and the book has no V3 record for the reader; the notice above is its path.
    return (!nav.fullscreen && viewerScenes.length && !viewerLegacy) ? m('button', {
        class: 'text-gray-500 hover:text-gray-700 dark:hover:text-gray-300',
        title: 'Edit Book',
        onclick: function () { pictureBookFromId(viewerBookId, viewerWorkName); }
    }, m('span', { class: 'material-symbols-outlined text-lg' }, 'edit')) : null;
}

function renderViewerActionsRight(nav) {
    return [
        // Workflow graph
        (!nav.fullscreen && viewerBookId) ? m('button', {
            class: 'text-gray-500 hover:text-blue-600',
            title: 'View Workflow Graph',
            onclick: function () { m.route.set('/picture-book/' + viewerBookId + '/workflow'); }
        }, m('span', { class: 'material-symbols-outlined text-lg' }, 'account_tree')) : null,

        // Delete picture book
        (!nav.fullscreen && viewerScenes.length) ? m('button', {
            class: 'text-red-400 hover:text-red-600',
            title: 'Delete picture book',
            onclick: async function () {
                let ok = await Dialog.confirm({ title: 'Delete Picture Book', message: 'Delete this picture book? Scenes, characters, images, workflow, world and roles will be removed.', confirmLabel: 'Delete', confirmIcon: 'delete', destructive: true });
                if (!ok) return;
                let gone = await performPbDelete(viewerBookId, null);
                if (gone) {
                    viewerScenes = [];
                    imageUrls = {};
                    pbReader.currentPage = 0;
                    m.route.set('/picture-book');
                }
            }
        }, m('span', { class: 'material-symbols-outlined text-lg' }, 'delete')) : null
    ];
}

// ── Main Viewer Component ─────────────────────────────────────────────

var pictureBookView = {
    oninit: function (vnode) {
        // Only init on first call (route oninit) — skip when re-rendered as m(component)
        if (vnode.attrs.bookObjectId) {
            viewerBookId = vnode.attrs.bookObjectId;
            viewerWorkName = 'Loading...';
            loadViewer(viewerBookId).then(function () {
                if (viewerScenes.length && viewerScenes[0].workName) {
                    viewerWorkName = viewerScenes[0].workName;
                }
            });
        }
    },
    // Keyboard nav + fullscreen state are owned by ReaderShell (pbReader is the caller-owned state).
    view: function () {
        return m(ReaderShell, {
            state: pbReader,
            pages: viewerScenes,
            title: viewerWorkName,
            pageNoun: 'Page',
            loading: viewerLoading,
            error: viewerError,
            renderLoading: renderViewerLoading,
            renderError: renderViewerError,
            renderEmpty: renderViewerEmpty,
            renderCover: renderCover,
            renderPage: renderScenePage,
            imageUrlFor: function (s) { return getImageUrl(s.imageObjectId); },
            onBack: function () { m.route.set('/picture-book'); },
            backTitle: 'Back to documents',
            actionsLeft: renderViewerActionsLeft,
            actionsRight: renderViewerActionsRight,
            renderBanner: renderViewerLegacyNotice,
            // Export params — reproduce the legacy exportPictureBook() output byte-for-byte.
            coverImageUrl: getCoverImageUrl,
            exportCountNoun: 'Scene',
            exportTitleSuffix: 'Picture Book',
            exportNameFallback: 'picturebook',
            exportNameSuffix: '-picturebook.html',
            exportToast: 'Picture book exported'
        });
    }
};

// Test-only seam (P7-3 / P7-4): the PB1 viewer's v3 bridge — redirect to the V3 reader when the id
// resolves to an olio.pb.book, otherwise the read-only "replaced by V3 — import" notice (with its
// Import action) and no Edit pencil. Module-private state, reached through m.route, so the test
// drives loadViewer / importLegacyBook here and stubs that.
export { loadViewer as __loadViewerForTest, renderViewerActionsLeft as __renderViewerActionsLeftForTest,
    renderViewerLegacyNotice as __renderViewerLegacyNoticeForTest, importLegacyBook as __importLegacyBookForTest };
export function __viewerStateForTest() {
    return { viewerBookId, viewerWorkName, viewerScenes, viewerLoading, viewerError, viewerLegacy, viewerImporting };
}
export function __setViewerStateForTest(patch) {
    patch = patch || {};
    if ('viewerBookId' in patch) viewerBookId = patch.viewerBookId;
    if ('viewerWorkName' in patch) viewerWorkName = patch.viewerWorkName;
    if ('viewerScenes' in patch) viewerScenes = Array.isArray(patch.viewerScenes) ? patch.viewerScenes : [];
    if ('viewerLoading' in patch) viewerLoading = !!patch.viewerLoading;
    if ('viewerError' in patch) viewerError = patch.viewerError;
    if ('viewerLegacy' in patch) viewerLegacy = !!patch.viewerLegacy;
    if ('viewerImporting' in patch) viewerImporting = !!patch.viewerImporting;
}

// ── PB2 Page Reader ───────────────────────────────────────────────────

let pb2Pages = [];
let pb2PageLoading = false;
let pb2PageError = null;
let pb2CurrentPage = 0;
let pb2BookName = '';
let pb2BookObjectId = null;
let pb2Chapters = [];          // sibling chapter books of the open book's series, ordered by chapter
let pb2SeriesName = null;
let pb2SceneTotal = null;      // GET /{id}/scenes count (all extracted scenes); null = unknown
let pb2Health = null;          // GET /{id}/health report; null = not checked or the check failed
let pb2HealthRepairing = false;
let pb2AutoApprove = false;
let pb2AutoApproveSaving = false;
let pb2Run = null;             // the render job this reader is watching: {jobId, runObjectId, planned[], job, label, error}
let pb2RunAbort = null;        // stops WATCHING only - the server job keeps going (pollJob contract)
let pb2ResumeRun = null;       // normalized run DTO when the book's last run is INTERRUPTED and resumable
let pb2Submitting = false;
let pb2PollIntervalMs = undefined; // pollJob default (3s); Vitest shortens it through the test seam
// P4-9: degradation summary of each scene's last renderPlan artifact, keyed by sceneNodeObjectId:
// {loading, summary: degradationSummary() | null, error}. Emptied by pb2RefreshPages (a render or
// compose may have produced a new plan); a scene whose node has no renderPlan yet caches a null summary.
let pb2SceneDegradations = {};
// P9-4 (V3 §40): the book's cover-art view (GET /{id}/covers, normalizeCoverView); null when not read or
// the read failed. The reader's cover page shows the APPROVED COVER render when there is one, else page 1's image.
let pb2Covers = null;
// 226 a: the chat config {name, objectId} every render this reader submits sends by name (Render, Re-render,
// Plan & generate, Render all) — the run's LLM steps use it. Seeded like the compose board: a ChapBook opens with
// the config its own screens carry (carriedBookChatConfig), else the library default (contentAnalysis, then
// generalChat) resolves once per book; a pick from the control wins and is never overwritten. null = no name
// sent, the server default applies.
let pb2ChatConfig = null;
let pb2ChatConfigResolving = false;
// UAT-2 (2026-11-13): fullscreen + whole-book HTML export, the two reader affordances the PB1 viewer and the ChapBook
// reader get from ReaderShell. This reader keeps its own header (workflow controls the shell has no slots for), so it
// reuses the shell's export ENGINE (exportBook) and mirrors its fullscreen contract (same icons and titles, Escape
// exits). Fullscreen sits at z-30 — below the dialog stack (z-40+, dialogCore.getZIndex) and toasts (z-50) — because
// this header opens dialogs (Render all, Plan & generate, Delete) that the shell's readers do not; and the route keeps
// its layout wrapper in fullscreen (the overlay covers the chrome) so the mounted reader, and the run it is watching,
// survive the toggle.
let pb2Fullscreen = false;
let pb2Exporting = false;
// The book whose full load (loadPb2Pages) has finished — success or failure. pb2EnsureBook keys "already open" on it,
// not on pb2Pages.length: an empty STORY book (no scene rows before its first render) or a failed load must not be
// fully reloaded on every call, which would stop watching the render the user just started there.
let pb2LoadedBookId = null;
let pb2Refreshing = false;

/** Library-only default resolution (no LLM call), as the compose board does; never overwrites a pick. */
function pb2EnsureChatConfigDefault() {
    if (pb2ChatConfig || pb2ChatConfigResolving) return;
    pb2ChatConfigResolving = true;
    let bookId = pb2BookObjectId;
    (async function () {
        let found = await resolveDefaultChatConfig();
        pb2ChatConfigResolving = false;
        if (found && !pb2ChatConfig && bookId === pb2BookObjectId) pb2ChatConfig = found;
        m.redraw();
    })();
}

// The chat config pick (226 a) lives in Edit › Book (pictureBookEdit.js), opening the same picker as the compose
// board's control (pbChatConfig.js openChatConfigPicker); every render submitted from Edit sends it by name.

// P10-A 7: the pages before the scenes (readerFrontPages) - the cover page, preceded by a series-art page when the
// chapter's series has approved SERIES_ART and the chapter its own approved COVER. Page numbers: 0 … front-1 are the
// front pages, scene N (1-based) is page front-1+N.
function pb2FrontPages() { return readerFrontPages(pb2Covers); }
function pb2FrontCount() { return pb2FrontPages().length; }
function pb2TotalPages() { return pb2Pages.length + pb2FrontCount(); } // front pages + scenes
/** The 1-based scene number of the current page; 0 or less on a front page. */
function pb2SceneNumber() { return pb2CurrentPage - pb2FrontCount() + 1; }

/** The cover page's front entry ({source: 'cover' | 'series_art' | null, ref, band}) - always the last front page. */
function pb2CoverEntry() { let f = pb2FrontPages(); return f[f.length - 1]; }

/** The cover page's approved image ref (the COVER, else the series art standing in for it) or null; never the unapproved latest. */
function pb2CoverRef() { return pb2CoverEntry().ref; }

/** Read (once per refresh) the degradation summary of the open scene's last compiled plan; nothing to read without a node. */
async function pb2EnsureSceneDegradations(scene) {
    let bookId = pb2BookObjectId;
    let nodeOid = scene && scene.sceneNodeObjectId;
    if (!bookId || !nodeOid || pb2SceneDegradations[nodeOid]) return;
    let entry = { loading: true, summary: null, error: null };
    pb2SceneDegradations[nodeOid] = entry;
    try {
        let nv = await nodeView(bookId, nodeOid);
        let loaded = await loadNodePlan(bookId, nv && nv.artifacts);
        entry.summary = loaded && loaded.plan ? degradationSummary(loaded.plan) : null;
    } catch (e) {
        entry.error = (e && e.message) || String(e);
    }
    entry.loading = false;
    m.redraw();
}

// ── V3 pure helpers (exported for Vitest) ───────────────────────────────

/**
 * Scene status chip from the bookPageView fields (sceneNodeObjectId, nodeStatus, pinned, reviewStatus,
 * artifactObjectId, imageStale): 'stale' when the node is STALE or the page flags imageStale (an
 * approved image stays drawn - the badge overlays it); 'rejected' when the selected artifact is REJECTED
 * (review leaves a rejected image selected only when every candidate was rejected, so the scene has nothing
 * to show and Render all re-renders it - 2026-11-16); 'approved' when it is APPROVED, else 'review' when a
 * selected artifact exists (GENERATED).
 * sceneNodeObjectId/nodeStatus/reviewStatus/artifactObjectId are ABSENT
 * (not null) when the page has no node / no selected artifact; reviewStatus is pre-folded by the
 * server to GENERATED|APPROVED|REJECTED. Enums arrive in either case. A legacy dataObjectId with no
 * artifact has nothing in the review queue, so it gets no chip.
 */
export function sceneChip(page) {
    if (!page) return null;
    let ns = String(page.nodeStatus || '').toUpperCase();
    let stale = ns === 'STALE' || page.imageStale === true;
    if (stale) return 'stale';
    let rs = String(page.reviewStatus || '').toUpperCase();
    if (rs === 'REJECTED') return 'rejected';
    if (rs === 'APPROVED') return 'approved';
    if (page.artifactObjectId) return 'review';
    return null;
}

/** Resume banner: shown only for an INTERRUPTED run the server says is resumable (runDto.resumable). */
export function resumeBannerState(run) {
    if (!run || typeof run !== 'object') return { show: false, reason: null };
    let st = String(run.runStatus || '').toUpperCase();
    if (st !== 'INTERRUPTED') return { show: false, reason: null };
    if (!run.resumable) return { show: false, reason: 'not-resumable' };
    let requested = Array.isArray(run.requestedNodeIds) ? run.requestedNodeIds.length : 0;
    return {
        show: true, reason: null,
        runObjectId: run.runObjectId || null,
        name: run.name || null,
        executed: run.executedNodeCount || 0,
        failed: run.failedNodeCount || 0,
        requested: requested,
        error: run.error || null
    };
}

// ── V3 run watching / submit ─────────────────────────────────────────────

function pb2StopWatching() {
    if (pb2RunAbort) {
        try { pb2RunAbort.abort(); } catch (_) {}
    }
    pb2RunAbort = null;
}

// Re-read /pages (+ health) without resetting the reader to the cover. Scene/artifact caches are
// cleared first so a projected read elsewhere cannot serve the pre-render page.
async function pb2RefreshPages(bookId) {
    // One refresh at a time: callers (section init, a finished run, a save) may overlap; a second call while one is
    // in flight would only re-issue the same reads.
    if (pb2Refreshing) return;
    pb2Refreshing = true;
    try { await pb2RefreshPagesOnce(bookId); } finally { pb2Refreshing = false; }
}

async function pb2RefreshPagesOnce(bookId) {
    am7client.clearCache('olio.pb.scene', true);
    am7client.clearCache('olio.pb.artifact', true);
    am7client.clearCache('olio.pb.node', true);
    pb2SceneDegradations = {};
    if (!bookId || bookId !== pb2BookObjectId) return;
    try {
        let loaded = await Promise.all([
            bookPages(bookId),
            bookHealth(bookId).catch(function () { return null; }),
            getCovers(bookId).catch(function () { return null; })
        ]);
        if (bookId !== pb2BookObjectId) return;
        pb2Pages = Array.isArray(loaded[0]) ? loaded[0] : [];
        pb2Health = loaded[1] || null;
        pb2Covers = loaded[2] || null;
        pb2CurrentPage = Math.max(0, Math.min(pb2CurrentPage, pb2TotalPages() - 1));
        pb2EnsureSceneDegradations(pb2CurrentScene());
    } catch (e) {
        page.toast('error', 'Failed to reload pages: ' + ((e && e.message) || ''));
    }
    m.redraw();
}

async function pb2AfterTerminal(bookId, job) {
    let text = runSummaryText(job);
    let r = job && job.result;
    let failed = !!(job && (job.error || job.cancelled)) || !!(r && (r.failedNodeCount || String(r.runStatus || '').toUpperCase() === 'FAILED'));
    page.toast(failed ? 'warning' : 'success', text);
    await pb2RefreshPages(bookId);
    if (bookId !== pb2BookObjectId) return;
    let runOid = (r && r.runObjectId) || (pb2Run && pb2Run.runObjectId) || null;
    if (runOid && r && String(r.runStatus || '').toUpperCase() === 'INTERRUPTED') {
        try { pb2ResumeRun = await getRun(bookId, runOid); } catch (_) { pb2ResumeRun = null; }
    }
    m.redraw();
}

/** Watch one submitted render job (202 body) until terminal; progress drives the stage list. */
async function pb2WatchJob(submit, label) {
    pb2StopWatching();
    let jobId = submit && submit.jobId;
    if (!jobId) {
        page.toast('error', 'Render was accepted but no job id was returned');
        return;
    }
    let ctl = new AbortController();
    pb2RunAbort = ctl;
    pb2ResumeRun = null;
    // chatConfig: the {objectId, name} the server opened the run with (226 a), null when the request named none.
    pb2Run = { jobId: jobId, runObjectId: submit.runObjectId || null, planned: submit.planned || [], job: null, label: label || 'Render', error: null, chatConfig: submit.chatConfig || null };
    let bookId = pb2BookObjectId;
    m.redraw();
    try {
        let job = await pollJob(jobId, {
            signal: ctl.signal,
            intervalMs: pb2PollIntervalMs,
            onProgress: function (j) {
                if (pb2Run && pb2Run.jobId === jobId) { pb2Run.job = j; m.redraw(); }
            }
        });
        if (pb2Run && pb2Run.jobId === jobId) pb2Run.job = job;
        await pb2AfterTerminal(bookId, job);
    } catch (e) {
        if (e && e.name === 'AbortError') return;
        if (pb2Run && pb2Run.jobId === jobId) pb2Run.error = (e && e.message) || String(e);
        page.toast('error', (e && e.message) || 'Render polling failed');
    }
    if (pb2RunAbort === ctl) pb2RunAbort = null;
    m.redraw();
}

/**
 * Re-attach from SERVER state only (no localStorage): the workflow's lastRunObjectId → GET run. A run
 * with a jobId is still in flight in this process → resume polling; an INTERRUPTED + resumable run →
 * Resume banner. Anything else (DONE, CANCELLED, a job no longer retained) shows nothing.
 */
async function pb2ReattachRun(bookId, wf) {
    pb2ResumeRun = null;
    let runOid = wf && wf.lastRunObjectId;
    if (!runOid) return;
    let run;
    try { run = await getRun(bookId, runOid); } catch (_) { return; }
    if (bookId !== pb2BookObjectId) return;
    if (run.jobId) {
        let planned = run.nodes.map(function (n) { return n && n.handle; }).filter(Boolean);
        pb2WatchJob({ jobId: run.jobId, runObjectId: run.runObjectId, planned: planned }, 'Render (resumed watching)');
        return;
    }
    if (resumeBannerState(run).show) pb2ResumeRun = run;
}

async function pb2SubmitRenderAll() {
    if (!pb2BookObjectId || pb2Submitting || pb2StyleMissing()) return;
    pb2Submitting = true;
    m.redraw();
    let bookId = pb2BookObjectId;
    try {
        let submit = await renderAll(bookId, withChatConfig({}, pb2ChatConfig));
        if (submit.scenesWithoutNode.length) {
            page.toast('warning', submit.scenesWithoutNode.length + ' scene' + (submit.scenesWithoutNode.length !== 1 ? 's have' : ' has') + ' no graph node yet and will not render');
        }
        pb2Submitting = false;
        // Only close the Render dialog if it is the one open: Render all is also the Edit › Render toolbar action,
        // where an unconditional close would dismiss whatever unrelated dialog is on top.
        if (pb2RenderDialogOpen) Dialog.close();
        pb2WatchJob(submit, 'Render all');
    } catch (e) {
        pb2Submitting = false;
        pb2NoteStyleRefusal(e);
        page.toast('error', (e && e.message) || 'Render failed');
        m.redraw();
    }
}

/**
 * Per-scene render. An explicit Render/Re-render on one scene is a re-roll of that scene's node even
 * when it is current, so both submits pass force (the same contract as the ChapBook page path);
 * "Render all" does not. A pinned-node 409 ("... (N reused, M pinned)") is shown verbatim and the user
 * is offered an explicit "Unpin and re-render"; only that confirmation sends pin {pinned:false} and
 * re-submits. Every other non-2xx (in-flight 409, 429, ...) is toasted verbatim. Never silently unpins.
 */
async function pb2SubmitRenderScene(pg) {
    if (!pb2BookObjectId || !pg || !pg.objectId || pb2Submitting || pb2StyleMissing()) return;
    pb2Submitting = true;
    m.redraw();
    let bookId = pb2BookObjectId;
    let label = 'Render scene ' + (pg.sceneIndex != null ? pg.sceneIndex : '');
    try {
        let submit = await renderScene(bookId, pg.objectId, withChatConfig({ force: true }, pb2ChatConfig));
        pb2Submitting = false;
        pb2WatchJob(submit, label);
        return;
    } catch (e) {
        pb2Submitting = false;
        if (!(isPinnedRefusal(e) && pg.sceneNodeObjectId)) {
            pb2NoteStyleRefusal(e);
            page.toast('error', (e && e.message) || 'Render failed');
            m.redraw();
            return;
        }
        m.redraw();
        let ok = await Dialog.confirm({
            title: 'Scene is pinned',
            message: (e.message || '') + ' — Unpin this scene\'s node and re-render it? The pinned image stays in the artifact history.',
            confirmLabel: 'Unpin and re-render', confirmIcon: 'push_pin'
        });
        if (!ok || bookId !== pb2BookObjectId) return;
        pb2Submitting = true;
        m.redraw();
        try {
            await unpinNode(bookId, pg.sceneNodeObjectId);
            let submit = await renderScene(bookId, pg.objectId, withChatConfig({ force: true }, pb2ChatConfig));
            pb2Submitting = false;
            pb2WatchJob(submit, label);
        } catch (e2) {
            pb2Submitting = false;
            page.toast('error', (e2 && e2.message) || 'Render failed');
            m.redraw();
        }
    }
}

/**
 * §24 I-8 (design §22): background-only regenerate of one scene. The scene's selected image is re-rendered
 * with a new background while each actor's region pass re-runs with the seed it had, so the actors come
 * back as they were (one variant, always forced — there is no force flag to send). Same refusal handling
 * as a per-scene render: a pinned 409 is shown verbatim with an explicit "Unpin and regenerate" (only that
 * confirmation sends pin {pinned:false} and re-submits); the route's own 409s ("render it first", "not a
 * RENDER_PLAN node") and every other non-2xx are toasted verbatim. Never silently unpins.
 */
async function pb2SubmitRegenBackground(pg) {
    if (!pb2BookObjectId || !pg || !pg.objectId || pb2Submitting || pb2StyleMissing()) return;
    pb2Submitting = true;
    m.redraw();
    let bookId = pb2BookObjectId;
    let label = 'Regenerate background ' + (pg.sceneIndex != null ? pg.sceneIndex : '');
    try {
        let submit = await regenerateSceneBackground(bookId, pg.objectId, withChatConfig({}, pb2ChatConfig));
        pb2Submitting = false;
        pb2WatchJob(submit, label);
        return;
    } catch (e) {
        pb2Submitting = false;
        if (!(isPinnedRefusal(e) && pg.sceneNodeObjectId)) {
            pb2NoteStyleRefusal(e);
            page.toast('error', (e && e.message) || 'Regenerate failed');
            m.redraw();
            return;
        }
        m.redraw();
        let ok = await Dialog.confirm({
            title: 'Scene is pinned',
            message: (e.message || '') + ' — Unpin this scene\'s node and regenerate its background? The pinned image stays in the artifact history.',
            confirmLabel: 'Unpin and regenerate', confirmIcon: 'push_pin'
        });
        if (!ok || bookId !== pb2BookObjectId) return;
        pb2Submitting = true;
        m.redraw();
        try {
            await unpinNode(bookId, pg.sceneNodeObjectId);
            let submit = await regenerateSceneBackground(bookId, pg.objectId, withChatConfig({}, pb2ChatConfig));
            pb2Submitting = false;
            pb2WatchJob(submit, label);
        } catch (e2) {
            pb2Submitting = false;
            page.toast('error', (e2 && e2.message) || 'Regenerate failed');
            m.redraw();
        }
    }
}

async function pb2ResumeInterrupted() {
    let run = pb2ResumeRun;
    if (!pb2BookObjectId || !run || !run.runObjectId || pb2Submitting) return;
    pb2Submitting = true;
    m.redraw();
    let bookId = pb2BookObjectId;
    try {
        let submit = await resumeRun(bookId, run.runObjectId);
        pb2Submitting = false;
        pb2ResumeRun = null;
        pb2WatchJob(submit, 'Resume ' + (run.name || 'run'));
    } catch (e) {
        pb2Submitting = false;
        page.toast('error', (e && e.message) || 'Resume failed');
        // The server said why (e.g. the run is no longer INTERRUPTED): drop the banner on a 409.
        if (e && e.status === 409) pb2ResumeRun = null;
        m.redraw();
    }
}

async function pb2CancelRun() {
    if (!pb2BookObjectId || !pb2Run || !pb2Run.runObjectId) return;
    try {
        await cancelRun(pb2BookObjectId, pb2Run.runObjectId);
        page.toast('info', 'Cancel requested; the node in flight finishes first');
    } catch (e) {
        page.toast('error', (e && e.message) || 'Cancel failed');
    }
}

async function pb2ToggleAutoApprove(on) {
    if (!pb2BookObjectId || pb2AutoApproveSaving) return;
    pb2AutoApproveSaving = true;
    m.redraw();
    try {
        let r = await setAutoApprove(pb2BookObjectId, on);
        pb2AutoApprove = !!r.autoApprove;
    } catch (e) {
        page.toast('error', (e && e.message) || 'Could not change auto-approve');
    }
    pb2AutoApproveSaving = false;
    m.redraw();
}

// Render dialog on the showGenerationErrorDialog pattern (workflows/pictureBook.js): Dialog.open with a
// live component body so the auto-approve toggle re-renders in place.
// Whether the book's EFFECTIVE style carries a description (null = not known yet / could not be read). The V3
// plan path takes the book's whole look from that text, so without it every scene picks its own style.
// Read on reader load (loadPb2Pages) and again when the render dialog opens; scene renders are gated on it
// (pb2RenderGate). Unknown (null) never blocks — the server's 409 is the final gate.
let pb2StyleDescribed = null;
// ChapBook books are exempt from the style gate (isChapBookType); set from the book read in loadPb2Pages.
let pb2IsChapBook = false;

/** The book needs a style before any scene render: not a ChapBook, and its effective style has no description. */
function pb2StyleMissing() { return !pb2IsChapBook && pb2StyleDescribed === false; }

// styleHasDescription lives with the other style helpers in workflows/pictureBookWorkflow.js (the wizard's
// step 4 uses it too); re-exported here for existing importers.
export { styleHasDescription };

export function __setPb2StyleDescribedForTest(v) { pb2StyleDescribed = v; }

function pb2Watching() { return !!(pb2Run && !(pb2Run.job && pb2Run.job.terminal) && !pb2Run.error); }

/** The reader's scene-render gate (renderGate) from its live state. */
export function pb2RenderGate() {
    return renderGate({ styleDescribed: pb2IsChapBook ? null : pb2StyleDescribed, submitting: pb2Submitting, watching: pb2Watching() });
}

function pb2OpenStyle() {
    if (!pb2BookObjectId) return;
    guardedRoute(editRoute('pb', pb2BookObjectId, 'style'));
}

/** A refused render because the book has no style: record it so every gated control locks. The toast stays verbatim. */
function pb2NoteStyleRefusal(e) {
    if (isStyleRequiredRefusal(e)) pb2StyleDescribed = false;
}

/** "Set the book style first" with a link to the style view, shown beside a disabled render control. */
function renderPb2NeedsStyle(testid, inDialog) {
    return m('button', {
        'data-testid': testid,
        class: 'flex items-center gap-1 text-xs text-amber-700 dark:text-amber-300 underline hover:text-amber-900',
        title: 'Open Book style',
        onclick: function (e) { if (e && e.stopPropagation) e.stopPropagation(); if (inDialog) Dialog.close(); pb2OpenStyle(); }
    }, [m('span', { class: 'material-symbols-outlined text-sm' }, 'palette'), STYLE_REQUIRED_REASON]);
}

// Keeps the last known answer while a re-read is in flight (the render dialog re-reads on open), so a gated
// control does not flicker enabled; loadPb2Pages clears it for a new book.
async function pb2LoadStyleDescribed(bookId) {
    try {
        let st = normalizeStyle(await getStyle(bookId));
        if (bookId !== pb2BookObjectId) return;
        pb2StyleDescribed = styleHasDescription(st);
    } catch (e) {
        if (bookId !== pb2BookObjectId) return;
        pb2StyleDescribed = null;
    }
    m.redraw();
}

const pb2RenderDialogBody = {
    view: function () {
        let n = pb2Pages.length;
        return m('div', { 'data-testid': 'pb2-render-dialog', class: 'space-y-3 text-sm' }, [
            pb2StyleMissing() ? m('div', { 'data-testid': 'pb2-render-no-style', class: 'text-xs px-3 py-2 rounded bg-amber-50 dark:bg-amber-900/20 text-amber-800 dark:text-amber-200' }, [
                'This book has no style description, so nothing can be rendered yet: every image takes its look from it. ',
                m('button', { 'data-testid': 'pb2-render-no-style-link', class: 'underline', onclick: function () { Dialog.close(); guardedRoute(editRoute('pb', pb2BookObjectId, 'style')); } }, 'Set the book style')
            ]) : null,
            m('p', 'Render every scene whose image is missing, stale, or rejected (every image rejected in review). Current and pinned scenes are reused.'),
            m('p', { class: 'text-xs text-gray-500' }, n + ' page' + (n !== 1 ? 's' : '') + ' in this book.'),
            m('label', { class: 'flex items-center gap-2 cursor-pointer' }, [
                m('input', {
                    type: 'checkbox',
                    'data-testid': 'pb2-auto-approve-toggle',
                    checked: pb2AutoApprove,
                    disabled: pb2AutoApproveSaving,
                    onchange: function (e) { pb2ToggleAutoApprove(!!e.target.checked); }
                }),
                m('span', 'Auto-approve results')
            ]),
            pb2AutoApprove
                ? m('p', { 'data-testid': 'pb2-auto-approve-note', class: 'text-xs text-green-700 dark:text-green-300' },
                    'Auto-approve: ON — results will be approved and pinned')
                : m('p', { class: 'text-xs text-gray-500' }, 'Results wait in the review queue until approved.')
        ]);
    }
};

// {view} so Start follows the style read that the dialog's open re-runs (a 409 also locks it).
const pb2RenderDialogActions = {
    view: function () {
        return [
            { label: 'Cancel', icon: 'close', attrs: { 'data-testid': 'pb2-render-dialog-cancel' }, onclick: function () { Dialog.close(); } },
            { label: 'Start', icon: 'play_arrow', primary: true, disabled: pb2StyleMissing() || pb2Submitting,
                attrs: { 'data-testid': 'pb2-render-all-start', title: pb2StyleMissing() ? STYLE_REQUIRED_REASON : undefined },
                onclick: function () { pb2SubmitRenderAll(); } }
        ];
    }
};

let pb2RenderDialogOpen = false;

function pb2OpenRenderDialog() {
    if (!pb2BookObjectId) return;
    pb2LoadStyleDescribed(pb2BookObjectId);
    pb2RenderDialogOpen = true;
    Dialog.open({
        title: 'Render Picture Book',
        size: 'sm',
        content: pb2RenderDialogBody,
        actions: pb2RenderDialogActions,
        onClose: function () { pb2RenderDialogOpen = false; }
    });
}

// ── V3 "Plan & generate" dialog (design §26, P2-9) ────────────────────
// POST /{book}/scene/{s}/plan previews the plan (estimate, strategy, models, compiled prompts);
// POST /{book}/scene/{s}/render-plan renders it synchronously — no client-side deadline, the
// server's status/message is shown verbatim (a 503 carries the persisted plan artifact id).
let pb2Plan = { bookId: null, sceneOid: null, sceneTitle: '', preset: '', loading: false, plan: null, error: null, inspect: false, rendering: false, open: false, seq: 0 };

export function __pb2PlanStateForTest() { return pb2Plan; }
export function __setPb2PlanStateForTest(patch) { pb2Plan = Object.assign({}, pb2Plan, patch || {}); }

async function pb2LoadPlan() {
    let seq = ++pb2Plan.seq;
    let bookId = pb2Plan.bookId;
    let sceneOid = pb2Plan.sceneOid;
    pb2Plan.loading = true;
    pb2Plan.error = null;
    m.redraw();
    try {
        let body = pb2Plan.preset ? { preset: pb2Plan.preset } : {};
        let plan = await planScene(bookId, sceneOid, body);
        if (seq !== pb2Plan.seq) return;
        pb2Plan.plan = normalizePlan(plan);
    } catch (e) {
        if (seq !== pb2Plan.seq) return;
        pb2Plan.plan = null;
        pb2Plan.error = (e && e.message) || 'Could not plan the scene';
    }
    pb2Plan.loading = false;
    m.redraw();
}

async function pb2GenerateFromPlan() {
    if (pb2Plan.rendering || pb2Plan.loading || !pb2Plan.bookId || !pb2Plan.sceneOid || pb2StyleMissing()) return;
    let bookId = pb2Plan.bookId;
    pb2Plan.rendering = true;
    pb2Plan.error = null;
    m.redraw();
    try {
        let r = await renderPlanScene(bookId, pb2Plan.sceneOid, withChatConfig({}, pb2ChatConfig));
        pb2Plan.rendering = false;
        if (pb2Plan.open) Dialog.close();
        page.toast('success', 'Scene rendered' + (r && r.artifactObjectId ? ' (artifact ' + r.artifactObjectId + ')' : ''));
        await pb2RefreshPages(bookId);
    } catch (e) {
        pb2Plan.rendering = false;
        pb2NoteStyleRefusal(e);
        pb2Plan.error = (e && e.message) || 'Could not render the scene';
        // A switched-off service (wfFetch sets e.reason 'service_disabled' and e.message to the server's sentence)
        // is a warning, not an error.
        if (!pb2Plan.open) page.toast(e && e.reason === 'service_disabled' ? 'warn' : 'error', pb2Plan.error);
        m.redraw();
    }
}

const pb2PlanDialogBody = {
    view: function () {
        let p = pb2Plan;
        let plan = p.plan;
        return m('div', { 'data-testid': 'pb2-plan-dialog', class: 'space-y-3 text-sm' }, [
            pb2StyleMissing() ? m('div', { class: 'px-3 py-2 rounded bg-amber-50 dark:bg-amber-900/20' },
                renderPb2NeedsStyle('pb2-plan-needs-style', true)) : null,
            m('div', { class: 'flex items-center gap-2 flex-wrap' }, [
                m('span', { class: 'text-xs text-gray-500' }, p.sceneTitle || 'Scene'),
                m('span', { class: 'flex-1' }),
                m('label', { class: 'flex items-center gap-1 text-xs' }, ['Preview preset',
                    m('select', {
                        'data-testid': 'pb2-plan-preset',
                        class: 'text-xs px-1 py-0.5 rounded border dark:border-gray-600 bg-white dark:bg-gray-800',
                        disabled: p.loading || p.rendering,
                        value: p.preset,
                        onchange: function (e) { pb2Plan.preset = e.target.value; pb2LoadPlan(); }
                    }, [m('option', { value: '' }, 'style default')].concat(STYLE_QUALITY_PRESETS.map(function (q) { return m('option', { value: q, selected: q === p.preset }, q); })))
                ])
            ]),
            p.loading ? m('div', { 'data-testid': 'pb2-plan-loading', class: 'text-xs text-gray-500 flex items-center gap-2' }, [
                m('span', { class: 'material-symbols-outlined text-sm animate-spin' }, 'progress_activity'), 'Planning…']) : null,
            !p.loading && plan ? m('div', { class: 'space-y-1' }, [
                m('div', { class: 'flex items-center gap-2 flex-wrap text-xs' }, [
                    m('span', { 'data-testid': 'pb2-plan-dialog-strategy', class: 'px-2 py-0.5 rounded-full bg-purple-100 text-purple-800 dark:bg-purple-900/40 dark:text-purple-200' }, plan.strategy.name || 'strategy ?'),
                    plan.preset.preset ? m('span', { class: 'text-gray-500' }, plan.preset.preset) : null,
                    plan.canvas.width != null ? m('span', { class: 'text-gray-500' }, plan.canvas.width + ' × ' + plan.canvas.height) : null
                ]),
                m('div', { 'data-testid': 'pb2-plan-dialog-estimate', class: 'text-xs' }, ['Estimate: ', estimateText(plan.estimate)]),
                plan.degradations.length ? m('div', { 'data-testid': 'pb2-plan-dialog-degradations', class: 'text-xs text-amber-700 dark:text-amber-400' },
                    plan.degradations.map(function (d) { return m('div', (d && d.code ? d.code + ': ' : '') + ((d && d.message) || '')); })) : null,
                p.preset ? m('div', { class: 'text-[11px] text-gray-400' }, 'The preset above only changes this preview; Generate uses the book style\'s quality preset.') : null,
                m('button', {
                    'data-testid': 'pb2-plan-inspect-toggle',
                    class: 'text-xs text-purple-700 dark:text-purple-300 hover:underline',
                    onclick: function () { pb2Plan.inspect = !pb2Plan.inspect; }
                }, p.inspect ? 'Hide plan' : 'View plan'),
                p.inspect ? m('div', { class: 'max-h-80 overflow-y-auto border rounded dark:border-gray-700 p-2' }, m(PbPlanInspector, { plan: plan })) : null
            ]) : null,
            p.rendering ? m('div', { 'data-testid': 'pb2-plan-rendering', class: 'text-xs text-gray-600 dark:text-gray-300 flex items-center gap-2' }, [
                m('span', { class: 'material-symbols-outlined text-sm animate-spin' }, 'progress_activity'), 'Generating — this waits for the renderer; there is no client-side deadline.']) : null,
            p.error ? m('div', { 'data-testid': 'pb2-plan-error', class: 'text-xs text-red-600 dark:text-red-400 whitespace-pre-wrap break-words' }, p.error) : null
        ]);
    }
};

const pb2PlanDialogActions = {
    view: function () {
        return [
            { label: 'Close', icon: 'close', attrs: { 'data-testid': 'pb2-plan-dialog-close' }, onclick: function () { Dialog.close(); } },
            { label: pb2Plan.rendering ? 'Generating…' : 'Generate', icon: 'brush', primary: true,
                disabled: pb2Plan.rendering || pb2Plan.loading || !pb2Plan.plan || pb2StyleMissing(),
                attrs: { 'data-testid': 'pb2-plan-generate', title: pb2StyleMissing() ? STYLE_REQUIRED_REASON : undefined }, onclick: pb2GenerateFromPlan }
        ];
    }
};

function pb2OpenPlanDialog(scene, number) {
    if (!pb2BookObjectId || !scene || !scene.objectId) return;
    pb2Plan = { bookId: pb2BookObjectId, sceneOid: scene.objectId, sceneTitle: scene.title || ('Scene ' + (number != null ? number : pb2SceneNumber())), preset: '', loading: false, plan: null, error: null, inspect: false, rendering: false, open: true, seq: pb2Plan.seq };
    Dialog.open({
        title: 'Plan & generate',
        size: 'md',
        content: pb2PlanDialogBody,
        actions: pb2PlanDialogActions,
        onClose: function () { pb2Plan.open = false; pb2Plan.seq++; }
    });
    pb2LoadPlan();
}

export function renderPb2ResumeBanner() {
    let s = resumeBannerState(pb2ResumeRun);
    if (!s.show) return null;
    if (pb2Run && !(pb2Run.job && pb2Run.job.terminal) && !pb2Run.error) return null;
    return m('div', {
        'data-testid': 'pb2-resume-banner',
        class: 'mb-4 p-3 rounded bg-blue-50 dark:bg-blue-900/20 border border-blue-300 dark:border-blue-700 text-sm text-blue-800 dark:text-blue-200 flex items-center gap-2'
    }, [
        m('span', { class: 'material-symbols-outlined text-blue-500' }, 'pause_circle'),
        m('span', { class: 'flex-1' }, 'The last render' + (s.name ? ' (' + s.name + ')' : '') + ' was interrupted after '
            + s.executed + ' of ' + s.requested + ' node' + (s.requested !== 1 ? 's' : '')
            + (s.failed ? ' (' + s.failed + ' failed)' : '') + '. Resume to finish the rest.'),
        m('button', {
            'data-testid': 'pb2-resume-run',
            class: 'flex items-center gap-1 rounded px-3 py-1 text-sm text-white bg-blue-600 hover:bg-blue-700 disabled:opacity-50',
            disabled: pb2Submitting,
            onclick: pb2ResumeInterrupted
        }, [m('span', { class: 'material-symbols-outlined text-lg' }, 'play_arrow'), 'Resume'])
    ]);
}

/**
 * The jobRunPanel options of the watched run, or null. The panel is no longer drawn in the reader's page flow
 * (aiDocs/PictureBookUxConsistencyDesign.md §4.5): pb2PublishActivity() hands these options to the bookActivity
 * store, which the header pill and the Edit workspace's dock read. Same testids as before.
 */
export function pb2RunPanelOpts() {
    if (!pb2Run) return null;
    let job = pb2Run.job;
    let terminal = !!(job && job.terminal);
    let stages = deriveStageList(pb2Run.planned, job);
    let total = job && typeof job.total === 'number' ? job.total : stages.length;
    let current = job && typeof job.current === 'number' ? job.current : 0;
    return {
        section: 'render',
        testid: 'pb2-run-progress', terminal: terminal, failed: !!(job && (job.error || job.failed)),
        label: pb2Run.label,
        counter: terminal ? runSummaryText(job) : (current + ' of ' + total + (job && job.phase ? ' · ' + job.phase : '')),
        counterTestid: 'pb2-run-counter',
        chips: [pb2Run.chatConfig && pb2Run.chatConfig.name ? chip(pb2Run.chatConfig.name, 'gray', {
            'data-testid': 'pb2-run-chat-config', title: 'The chat config this run was opened with'
        }) : null],
        error: pb2Run.error,
        onCancel: pb2Run.runObjectId ? pb2CancelRun : null, cancelTestid: 'pb2-run-cancel',
        onDismiss: terminal ? function () { pb2Run = null; } : null, dismissTestid: 'pb2-run-dismiss',
        stages: stages, stageTestid: 'pb2-run-stage', emptyText: 'Nothing planned.'
    };
}

/** Kept for hosts that draw the panel inline (Edit › Render shows it in its own fixed region). */
export function renderPb2RunProgress() {
    let o = pb2RunPanelOpts();
    return o ? m('div', { class: 'mb-4' }, jobRunPanel(o)) : null;
}

/**
 * Mirror the watched run, and a paused (INTERRUPTED + resumable) run, into the bookActivity store. Called from
 * every view that shows the book (reader, Edit workspace) so the pill / dock always match pb2Run.
 */
export function pb2PublishActivity() {
    let id = pb2BookObjectId;
    if (!id) return;
    let o = pb2RunPanelOpts();
    if (o) setActivity(id, 'pb-render', o); else clearActivity(id, 'pb-render');
    let rs = resumeBannerState(pb2ResumeRun);
    if (rs.show && !pb2Watching()) {
        setActivity(id, 'pb-resume', {
            section: 'render',
            testid: 'pb2-resume-activity',
            terminal: true, failed: false,
            label: 'Render paused',
            counter: rs.executed + ' of ' + rs.requested + (rs.failed ? ' · ' + rs.failed + ' failed' : '') + ' · Resume available',
            body: [m('div', { class: 'mt-1' }, m('button', {
                'data-testid': 'pb2-resume-run-dock',
                class: BTN,
                disabled: pb2Submitting,
                onclick: pb2ResumeInterrupted
            }, 'Resume'))]
        });
    } else {
        clearActivity(id, 'pb-resume');
    }
}

export function __pb2V3StateForTest() {
    return { pb2AutoApprove, pb2AutoApproveSaving, pb2Run, pb2ResumeRun, pb2Submitting, pb2CurrentPage, pb2Pages, pb2BookObjectId, pb2SceneDegradations, pb2ChatConfig, pb2ChatConfigResolving, pb2Fullscreen, pb2Exporting, pb2StyleDescribed, pb2IsChapBook };
}
export function __setPb2V3StateForTest(patch) {
    patch = patch || {};
    if ('pb2AutoApprove' in patch) pb2AutoApprove = !!patch.pb2AutoApprove;
    if ('pb2AutoApproveSaving' in patch) pb2AutoApproveSaving = !!patch.pb2AutoApproveSaving;
    if ('pb2Run' in patch) pb2Run = patch.pb2Run;
    if ('pb2ResumeRun' in patch) pb2ResumeRun = patch.pb2ResumeRun;
    if ('pb2Submitting' in patch) pb2Submitting = !!patch.pb2Submitting;
    if ('pb2CurrentPage' in patch) pb2CurrentPage = patch.pb2CurrentPage | 0;
    if ('pb2Pages' in patch) pb2Pages = Array.isArray(patch.pb2Pages) ? patch.pb2Pages : [];
    if ('pb2BookObjectId' in patch) pb2BookObjectId = patch.pb2BookObjectId;
    if ('pb2BookName' in patch) pb2BookName = patch.pb2BookName;
    if ('pb2PollIntervalMs' in patch) pb2PollIntervalMs = patch.pb2PollIntervalMs;
    if ('pb2SceneDegradations' in patch) pb2SceneDegradations = patch.pb2SceneDegradations && typeof patch.pb2SceneDegradations === 'object' ? patch.pb2SceneDegradations : {};
    if ('pb2ChatConfig' in patch) pb2ChatConfig = patch.pb2ChatConfig || null;
    if ('pb2ChatConfigResolving' in patch) pb2ChatConfigResolving = !!patch.pb2ChatConfigResolving;
    if ('pb2Fullscreen' in patch) pb2Fullscreen = !!patch.pb2Fullscreen;
    if ('pb2Exporting' in patch) pb2Exporting = !!patch.pb2Exporting;
    if ('pb2Covers' in patch) pb2Covers = patch.pb2Covers || null;
    if ('pb2StyleDescribed' in patch) pb2StyleDescribed = patch.pb2StyleDescribed;
    if ('pb2IsChapBook' in patch) pb2IsChapBook = !!patch.pb2IsChapBook;
    if ('pb2RenderDialogOpen' in patch) pb2RenderDialogOpen = !!patch.pb2RenderDialogOpen;
    if ('pb2LoadedBookId' in patch) pb2LoadedBookId = patch.pb2LoadedBookId || null;
}
export { pb2SubmitRenderScene as __pb2SubmitRenderSceneForTest, pb2OpenRenderDialog as __pb2OpenRenderDialogForTest,
    pb2GenerateFromPlan as __pb2GenerateFromPlanForTest, pb2SubmitRegenBackground as __pb2SubmitRegenBackgroundForTest,
    pb2SubmitRenderAll as __pb2SubmitRenderAllForTest,
    pb2ResumeInterrupted as __pb2ResumeInterruptedForTest, pb2ReattachRun as __pb2ReattachRunForTest,
    pb2ToggleAutoApprove as __pb2ToggleAutoApproveForTest, pb2StopWatching as __pb2StopWatchingForTest,
    pb2OnKeyDown as __pb2OnKeyDownForTest, pb2ExportBook as __pb2ExportBookForTest, pb2PageReaderView as __pb2PageReaderViewForTest };

// Pages that actually have a rendered composite image: /pages returns one entry per olio.pb.scene
// row, and dataObjectId is null until a composite artifact exists for it (PbServiceFacade.bookPageView).
function pb2RenderedCount() {
    return pb2Pages.filter(function (p) { return p && p.dataObjectId; }).length;
}

// Book name carried through m.route.set(..., {state:{bookName}}) by the canvas "← Book" button, so
// the reader can title itself before its own olio.pb.book lookup returns. Cosmetic; never required.
function pb2NameHint() {
    try {
        let st = typeof window !== 'undefined' && window.history ? window.history.state : null;
        return (st && typeof st.bookName === 'string') ? st.bookName : '';
    } catch (_) { return ''; }
}

// Resolve the open book's series and its ordered chapters so the reader can switch chapters. The
// owner-filtered selector list is the cheap source; a deep link to another user's shared chapter
// falls back to the series FK on the full record.
async function loadPb2Chapters(pb2ObjId, bookFull) {
    pb2Chapters = [];
    pb2SeriesName = null;
    let known = pb2Books.find(function (b) { return b.objectId === pb2ObjId; });
    if (!known) {
        try {
            let all = await listPb2Books();
            pb2Books = Array.isArray(all) ? all : [];
        } catch (_) {}
        known = pb2Books.find(function (b) { return b.objectId === pb2ObjId; });
    }
    let seriesOid = (known && known.seriesObjectId)
        || (bookFull && bookFull.series && bookFull.series.objectId)
        || null;
    if (!seriesOid) return;
    pb2SeriesName = (known && known.seriesName) || null;
    try {
        let sib = await listSeriesBooks(seriesOid);
        let grouped = groupBooksBySeries(sib || []);
        let g = grouped.groups.find(function (x) { return x.seriesKey === seriesOid; }) || grouped.groups[0];
        pb2Chapters = g ? g.chapters : [];
    } catch (_) {
        pb2Chapters = [];
    }
}
function pb2CurrentScene() { let n = pb2SceneNumber(); return n > 0 ? pb2Pages[n - 1] : null; }

function pb2GoToPage(n) {
    let max = pb2TotalPages() - 1;
    pb2CurrentPage = Math.max(0, Math.min(n, max));
    pb2EnsureSceneDegradations(pb2CurrentScene());
    m.redraw();
}

function pb2OnKeyDown(e) {
    if (e.key === 'ArrowRight' || e.key === 'Right') { e.preventDefault(); pb2GoToPage(pb2CurrentPage + 1); }
    else if (e.key === 'ArrowLeft' || e.key === 'Left') { e.preventDefault(); pb2GoToPage(pb2CurrentPage - 1); }
    else if (e.key === 'Home') { e.preventDefault(); pb2GoToPage(0); }
    else if (e.key === 'End') { e.preventDefault(); pb2GoToPage(pb2TotalPages() - 1); }
    else if (e.key === 'Escape' && pb2Fullscreen) { e.preventDefault(); pb2Fullscreen = false; m.redraw(); }
}

// UAT-2: one exported scene page for the HTML export. Same text precedence as the on-screen page
// (renderPb2ScenePage): poemStanza, then blurb, then summary. Everything passes through escHtml.
export function pb2ExportPageHtml(s, i, imgB64, total) {
    let text = s.poemStanza || s.blurb || s.summary || s.description || '';
    let chars = Array.isArray(s.characters)
        ? s.characters.map(c => typeof c === 'string' ? c : (c && c.name) || '').filter(Boolean).join(', ')
        : '';
    let out = '\n    <div class="scene">\n';
    if (imgB64) out += '      <img src="' + imgB64 + '" alt="' + escHtml(s.title || '') + '" />\n';
    out += '      <h2>' + escHtml(s.title || ('Scene ' + (i + 1))) + '</h2>\n';
    out += '      <p class="blurb">' + escHtml(text) + '</p>\n';
    if (chars) out += '      <div class="characters">' + escHtml(chars) + '</div>\n';
    out += '      <div class="page-num">Page ' + (i + 1) + ' of ' + total + '</div>\n';
    return out + '    </div>\n';
}

// UAT-2: whole-book HTML export through the shared ReaderShell engine (exportBook), with the same
// parameters the PB1 viewer passes it, so the two picture-book exports are byte-compatible in shape.
async function pb2ExportBook() {
    if (pb2Exporting || !pb2Pages.length) return;
    pb2Exporting = true;
    m.redraw();
    try {
        await exportBook({
            pages: pb2Pages,
            title: pb2BookName,
            imageUrlFor: pb2ImageUrl,
            coverImageUrl: function () {
                let ref = pb2CoverRef();
                if (ref) return pb2ImageUrl(ref);
                return pb2Pages[0] ? pb2ImageUrl(pb2Pages[0]) : null;
            },
            buildPageHtml: pb2ExportPageHtml,
            countNoun: 'Scene',
            titleSuffix: 'Picture Book',
            nameFallback: 'picturebook',
            nameSuffix: '-picturebook.html',
            toast: 'Picture book exported'
        });
    } finally {
        pb2Exporting = false;
        m.redraw();
    }
}

function pb2ImageUrl(page) {
    // Images are served by MediaServlet at /media/{orgDotPath}/data.data{groupPath}/{name}
    // (the canonical path-based route used across the UI — see components/decorator.js).
    // There is no objectId-based /rest/resource route, so dataObjectId alone cannot fetch bytes;
    // bookPageView supplies imageGroupPath + imageName for exactly this.
    if (!page || !page.imageGroupPath || !page.imageName) return null;
    return applicationPath + '/media/' + am7client.dotPath(am7client.currentOrganization)
        + '/data.data' + page.imageGroupPath + '/' + page.imageName;
}

// The reader needs the book's name, its world/universe ids (threaded into game REST calls) and its
// series link. /full is not usable here: planMost(true) on olio.pb.book expands olio.world's foreign
// fields past PostgreSQL's 100-argument JSON_BUILD_OBJECT limit and the request 404s (model-api.md).
async function pb2SearchOne(type, objectId, fields) {
    let q = am7client.newQuery(type);
    q.cache(false);
    q.field('objectId', objectId);
    q.range(0, 1);
    fields.forEach(function (f) {
        if (q.entity.request.indexOf(f) < 0) q.entity.request.push(f);
    });
    let qr = await am7client.search(q);
    return (qr && qr.results && qr.results[0]) || null;
}

async function loadPb2BookContext(pb2ObjId) {
    let book = await pb2SearchOne('olio.pb.book', pb2ObjId, ['id', 'objectId', 'name', 'world', 'series', 'bookType']);
    if (book && book.world && book.world.objectId) {
        // A projected read returns the world one level deep; its basis (the universe) needs its own read.
        let world = await pb2SearchOne('olio.world', book.world.objectId, ['id', 'objectId', 'name', 'basis']);
        if (world && world.basis) book.world.basis = world.basis;
    }
    return book;
}

async function loadPb2Pages(pb2ObjId) {
    if (!pb2ObjId || pb2ObjId === 'undefined') return;
    pb2StopWatching();
    pb2Run = null;
    pb2ResumeRun = null;
    pb2AutoApprove = false;
    pb2PageLoading = true;
    pb2PageError = null;
    pb2Pages = [];
    pb2SceneTotal = null;
    pb2Health = null;
    pb2Covers = null;
    pb2StyleDescribed = null;
    pb2IsChapBook = false;
    pb2CurrentPage = 0;
    pb2BookName = pb2NameHint() || 'Loading...';
    // 226 a: a ChapBook opens with the chat config its own screens carry (null for a PictureBook), else the
    // library default resolves in the background — the same seeding as the compose board.
    pb2ChatConfig = carriedBookChatConfig(pb2ObjId);
    pb2ChatConfigResolving = false;
    pb2EnsureChatConfigDefault();
    // The scene-render gate (Render, Re-render, Plan & generate, Regenerate background) needs the style up front,
    // not only when the render dialog opens. Not awaited: an unreadable style never holds up the pages.
    pb2LoadStyleDescribed(pb2ObjId);
    m.redraw();
    try {
        let bookFull = await loadPb2BookContext(pb2ObjId);
        am7olio.setCurrentBook(bookFull || null);
        if (pb2ObjId === pb2BookObjectId) pb2IsChapBook = !!(bookFull && isChapBookType(bookFull.bookType));
        if (pb2ObjId === pb2BookObjectId) pb2RedirectIfChapBook();
        if (bookFull) {
            pb2BookName = bookFull.name || 'Untitled';
        } else {
            // Fallback: look for this book in the already-loaded pb2Books list
            let known = pb2Books.find(function (b) { return b.objectId === pb2ObjId; });
            if (known) pb2BookName = known.name || 'Untitled';
            else pb2BookName = pb2NameHint() || 'Untitled';
        }

        // Two reads: /pages (PbServiceFacade.bookPageView) returns one entry per olio.pb.scene row,
        // each with dataObjectId null until its composite is rendered — so the rendered count is the
        // number of entries WITH a dataObjectId (pb2RenderedCount). /scenes lists every extracted
        // scene; for STORY books the olio.pb.scene row is only created at first render
        // (PbPipelineUtil.getCreateSceneRow), so /pages can be shorter than /scenes and the total M
        // comes from /scenes. The cover shows "N rendered of M scenes". (The book title is the BOOK's
        // name — never the first page's scene title.)
        // The read-only health report rides along so the reader can explain an empty/short page list
        // (e.g. a stale workflow blocking rendering) and offer Repair. Its failure never blocks the pages.
        let loaded = await Promise.all([
            bookPages(pb2ObjId),
            loadPictureBook(pb2ObjId).catch(function () { return null; }),
            bookHealth(pb2ObjId).catch(function () { return null; })
        ]);
        pb2Pages = Array.isArray(loaded[0]) ? loaded[0] : [];
        pb2SceneTotal = Array.isArray(loaded[1]) ? loaded[1].length : null;
        pb2Health = loaded[2] || null;
        await loadPb2Chapters(pb2ObjId, bookFull);
        if (pb2ObjId === pb2BookObjectId) {
            // The auto-approve setting for the header badge + Render dialog, the workflow's
            // last run so an in-flight or interrupted render re-attaches from server state, and the
            // cover-art view for the cover page. No failure blocks the pages (a book with no workflow
            // yet has no run to re-attach; a book with no covers shows page 1 on its cover).
            let v3 = await Promise.all([
                getAutoApprove(pb2ObjId).catch(function () { return null; }),
                workflowView(pb2ObjId).catch(function () { return null; }),
                getCovers(pb2ObjId).catch(function () { return null; })
            ]);
            if (pb2ObjId === pb2BookObjectId) {
                pb2AutoApprove = !!(v3[0] && v3[0].autoApprove);
                pb2Covers = v3[2] || null;
                await pb2ReattachRun(pb2ObjId, v3[1]);
            }
        }
    } catch (e) {
        pb2PageError = 'Failed to load pages: ' + (e.message || '');
    }
    pb2PageLoading = false;
    if (pb2ObjId === pb2BookObjectId) pb2LoadedBookId = pb2ObjId;
    m.redraw();
}

// Only change the route; the route's onupdate hook does the single load once the new param is
// live. Setting pb2BookObjectId or loading here races that hook (it still sees the old attr on the
// change-event redraw) and leaves the previous chapter's name over the new chapter's pages.
function pb2OpenChapter(objectId) {
    if (!objectId || objectId === pb2BookObjectId) return;
    let r = m.route.get() || '';
    let mm = /^\/picture-book\/[^/]+\/edit\/([^/?]+)/.exec(r);
    // Edit keeps the section (not the item — it belongs to the other chapter); Read stays Read.
    guardedRoute(mm ? editRoute('pb', objectId, mm[1]) : readRoute('pb', objectId));
}

function renderPb2ChapterSelect() {
    if (pb2Chapters.length < 2) return null;
    return m('select', {
        'data-pb2-chapter-select': true,
        class: 'text-xs border dark:border-gray-700 rounded px-1 py-0.5 bg-white dark:bg-gray-800 max-w-[16rem]',
        title: pb2SeriesName ? pb2SeriesName + ' — choose a chapter' : 'Choose a chapter',
        value: pb2BookObjectId,
        onchange: function (e) { pb2OpenChapter(e.target.value); }
    }, pb2Chapters.map(function (b) {
        return m('option', { key: b.objectId, value: b.objectId, selected: b.objectId === pb2BookObjectId }, pb2ChapterLabel(b));
    }));
}

// "N rendered of M scenes" — N = pages with a composite image, M = extracted scenes (/scenes). M can
// never honestly be below N, so when /scenes is unknown or short (e.g. it failed and returned []),
// fall back to the page count.
function pb2CoverCountLabel() {
    let rendered = pb2RenderedCount();
    let total = (pb2SceneTotal != null) ? Math.max(pb2SceneTotal, pb2Pages.length) : pb2Pages.length;
    return rendered + ' rendered of ' + total + ' scene' + (total !== 1 ? 's' : '');
}

// The series-art page (P10-A 7): the series' APPROVED SERIES_ART render, shown before the cover page when the
// chapter also has its own approved COVER (readerFrontPages). Same coverPageLayout frame as a real cover, with the
// series name in the title block, placed in the art's title-safe band; Next goes on to the chapter's cover page.
function renderPb2SeriesArtPage(entry) {
    let imgUrl = pb2ImageUrl(entry.ref);
    let band = entry.band;
    let justify = band === 'TOP' ? 'justify-start' : (band === 'BOTTOM' ? 'justify-end' : 'justify-center');
    let lay = coverPageLayout(true);
    return m('div', {
        'data-pb2-series-art': true,
        'data-pb2-series-art-band': band || '',
        class: 'flex flex-col items-center ' + justify + ' ' + lay.frame + ' relative overflow-hidden rounded-lg',
        style: 'background: linear-gradient(135deg, #1b3a69 0%, #1a1a4e 50%, #0f0f3d 100%);'
    }, [
        imgUrl ? m('img', { 'data-pb2-series-art-image': true, src: imgUrl, class: 'absolute inset-0 w-full h-full ' + lay.image + ' opacity-100' }) : null,
        m('div', { class: 'relative z-10 text-center ' + lay.block }, [
            m('div', { class: 'text-blue-200 uppercase tracking-widest ' + lay.kicker }, 'Picture Book · Series'),
            m('h1', { 'data-pb2-series-art-title': true, class: lay.title, style: 'text-shadow: 0 2px 8px rgba(0,0,0,0.7); font-family: Georgia, serif;' }, pb2SeriesName || pb2BookName || 'Series'),
            m('div', { class: lay.meta }, [
                m('p', { 'data-pb2-series-art-chapter': true, class: lay.count }, pb2BookName || 'Untitled'),
                m('button', {
                    class: lay.button + ' bg-blue-500/30 hover:bg-blue-500/50 text-white rounded-full backdrop-blur-sm transition-colors',
                    onclick: function () { pb2GoToPage(pb2CurrentPage + 1); }
                }, [m('span', { class: 'material-symbols-outlined align-middle mr-1 text-base' }, 'arrow_forward'), 'Cover'])
            ])
        ])
    ]);
}

// The cover page: the APPROVED COVER render (P9-4, V3 §40) when the book has one, else (P10-A 7) the series'
// approved SERIES_ART standing in for it, else page 1's image dimmed behind the title as before. With real art
// (P9-8, 238 d) the frame is a fixed-aspect square showing the whole render and the slim title block sits inside
// the composition's title-safe band (TOP / BOTTOM quarter) over a scrim — see coverPageLayout; without a band it
// stays centered.
function renderPb2Cover() {
    let firstPage = pb2Pages.length > 0 ? pb2Pages[0] : null;
    let entry = pb2CoverEntry();
    let coverRef = entry.ref;
    let coverImgUrl = coverRef ? pb2ImageUrl(coverRef) : (firstPage ? pb2ImageUrl(firstPage) : null);
    let band = coverRef ? entry.band : null;
    let justify = band === 'TOP' ? 'justify-start' : (band === 'BOTTOM' ? 'justify-end' : 'justify-center');
    let lay = coverPageLayout(!!coverRef);
    return m('div', {
        'data-pb2-cover-source': coverRef ? entry.source : (coverImgUrl ? 'page' : 'none'),
        'data-pb2-cover-band': band || '',
        class: 'flex flex-col items-center ' + justify + ' ' + lay.frame + ' relative overflow-hidden rounded-lg',
        style: 'background: linear-gradient(135deg, #2d1b69 0%, #1a1a4e 50%, #0f0f3d 100%);'
    }, [
        coverImgUrl ? m('img', {
            'data-pb2-cover-image': true,
            src: coverImgUrl,
            class: 'absolute inset-0 w-full h-full ' + lay.image + ' ' + (coverRef ? 'opacity-100' : 'opacity-40')
        }) : null,
        m('div', { class: 'relative z-10 text-center ' + lay.block }, [
            m('div', { class: 'text-purple-300 uppercase tracking-widest ' + lay.kicker }, 'Picture Book'),
            m('h1', {
                class: lay.title,
                style: 'text-shadow: 0 2px 8px rgba(0,0,0,0.7); font-family: Georgia, serif;'
            }, pb2BookName || 'Untitled'),
            m('div', { class: lay.meta }, [
                m('p', { 'data-pb2-cover-count': true, class: lay.count }, pb2CoverCountLabel()),
                pb2Pages.length > 0 ? m('button', {
                    class: lay.button + ' bg-purple-500/30 hover:bg-purple-500/50 text-white rounded-full backdrop-blur-sm transition-colors',
                    onclick: function () { pb2GoToPage(pb2FrontCount()); }
                }, [
                    m('span', { class: 'material-symbols-outlined align-middle mr-1 text-base' }, 'arrow_forward'),
                    'Begin'
                ]) : null
            ])
        ])
    ]);
}

const PB2_CHIP_CLASS = {
    stale: 'bg-amber-100 text-amber-800 dark:bg-amber-900/40 dark:text-amber-200 border-amber-300',
    approved: 'bg-green-100 text-green-800 dark:bg-green-900/40 dark:text-green-200 border-green-300',
    review: 'bg-blue-100 text-blue-800 dark:bg-blue-900/40 dark:text-blue-200 border-blue-300',
    rejected: 'bg-red-100 text-red-800 dark:bg-red-900/40 dark:text-red-200 border-red-300'
};
const PB2_CHIP_LABEL = { stale: 'Stale', approved: 'Approved', review: 'Review', rejected: 'Rejected' };

/** The status chip for the open scene page (S3). Null when there is nothing to say. */
export function renderPb2SceneChip(scene) {
    let chip = sceneChip(scene);
    if (!chip) return null;
    return m('span', {
        'data-testid': 'pb2-scene-chip',
        'data-chip': chip,
        class: 'text-xs px-2 py-0.5 rounded-full border ' + PB2_CHIP_CLASS[chip]
    }, PB2_CHIP_LABEL[chip] + (scene && scene.pinned ? ' · pinned' : ''));
}

/** Pure: "Tavern / dusk" from bookPageView's locationName / locationVariantName; null when the page is unlocated. */
export function pageLocationText(scene) {
    if (!scene || !scene.locationName) return null;
    return scene.locationName + (scene.locationVariantName ? ' / ' + scene.locationVariantName : '');
}

/** Read-only location chip of the reader page (the ChapBook page card owns the picker). */
export function renderPb2LocationChip(scene) {
    let text = pageLocationText(scene);
    if (!text) return null;
    return m('span', {
        'data-testid': 'pb2-page-location',
        'data-location-id': scene.locationObjectId || '',
        'data-variant-id': scene.locationVariantObjectId || '',
        class: 'flex items-center gap-1 text-xs px-2 py-0.5 rounded-full border border-teal-300 text-teal-800 bg-teal-50 dark:border-teal-700 dark:text-teal-200 dark:bg-teal-900/30',
        title: 'Location of this page'
    }, [m('span', { class: 'material-symbols-outlined text-sm' }, 'location_on'), text]);
}

/** Pure: the cached degradation entry of a page's node, or null when there is nothing cached. */
export function pb2SceneDegradationEntry(scene, cache) {
    let nodeOid = scene && scene.sceneNodeObjectId;
    if (!nodeOid || !cache) return null;
    return cache[nodeOid] || null;
}

/**
 * Degradation chip of the open scene page (P4-9): the count and codes of the scene's last compiled
 * plan, read from the renderPlan artifact (never recompiled here). Null until the plan is read, when
 * the node has no plan yet, or when the plan degraded nothing.
 */
export function renderPb2DegradationChip(scene) {
    let entry = pb2SceneDegradationEntry(scene, pb2SceneDegradations);
    if (entry && entry.error) {
        return m('span', {
            'data-testid': 'pb2-scene-degradations-error',
            class: 'flex items-center gap-1 text-xs px-2 py-0.5 rounded-full border border-amber-300 text-amber-800 bg-amber-50 dark:border-amber-700 dark:text-amber-200 dark:bg-amber-900/30',
            title: entry.error
        }, [m('span', { class: 'material-symbols-outlined text-sm' }, 'warning'), 'plan not read']);
    }
    let s = entry && entry.summary;
    if (!s || !s.count) return null;
    return m('span', {
        'data-testid': 'pb2-scene-degradations',
        'data-count': s.count,
        'data-codes': s.codes.join(','),
        class: 'flex items-center gap-1 text-xs px-2 py-0.5 rounded-full border border-amber-300 text-amber-800 bg-amber-50 dark:border-amber-700 dark:text-amber-200 dark:bg-amber-900/30',
        title: 'The last compiled plan degraded ' + s.count + ' thing' + (s.count === 1 ? '' : 's') + ': ' + s.codes.join(', ')
    }, [m('span', { class: 'material-symbols-outlined text-sm' }, 'warning'), s.count + ' degraded']);
}

/** The verbatim PROMPT_TRUNCATED "dropped: …" lines of the open scene's last plan; null when none. */
export function renderPb2TruncatedLines(scene) {
    let entry = pb2SceneDegradationEntry(scene, pb2SceneDegradations);
    let s = entry && entry.summary;
    if (!s || !s.truncatedDropped.length) return null;
    return m('div', { 'data-testid': 'pb2-scene-truncated', class: 'max-w-2xl w-full px-4 mb-3 text-xs text-amber-700 dark:text-amber-300 text-center' },
        s.truncatedDropped.map(function (line, i) { return m('div', { key: i }, line); }));
}

/**
 * One scene page. opts.mode:
 *   'read' (default) — the reader: image + status badge, title, location label, text; nothing edits. An icon-only
 *                      "Edit this page" on the image deep-links to Edit › Scenes › this scene (design §4.3, D3).
 *   'edit'           — the Edit › Scenes › Page tab: the same page, plus opts.titleExtras (status / degradation chips,
 *                      links) beside the title, and opts.below (the tab's action row) under the text.
 */
export function renderPb2ScenePage(sceneArg, opts) {
    opts = opts || {};
    let edit = opts.mode === 'edit';
    let scene = sceneArg || pb2CurrentScene();
    if (!scene) return m('div', { class: 'text-sm text-gray-500 italic p-4' }, 'No scene data.');
    let imgUrl = pb2ImageUrl(scene);
    let text = scene.poemStanza || scene.blurb || scene.summary || '';
    let chip = sceneChip(scene);
    let number = opts.number != null ? opts.number : pb2SceneNumber();
    return m('div', { class: 'flex flex-col items-center', 'data-testid': edit ? 'pb-edit-page' : 'pb2-scene-page', 'data-scene-id': scene.objectId }, [
        // The image (approved or not) is always drawn; the stale badge overlays it and never replaces it.
        m('div', { class: 'relative w-full mb-4' }, [
            imgUrl
                ? m('img', {
                    'data-testid': 'pb2-scene-image',
                    src: imgUrl,
                    class: 'w-full rounded-lg',
                    style: 'max-height: 55vh; object-fit: contain;'
                })
                : m('div', {
                    class: 'w-full rounded-lg bg-gray-100 dark:bg-gray-800 flex items-center justify-center',
                    style: 'height: 240px;'
                }, m('span', { class: 'material-symbols-outlined text-gray-400 text-5xl' }, 'image')),
            chip === 'stale' ? m('div', {
                'data-testid': 'pb2-stale-badge',
                class: 'absolute top-2 left-2 flex items-center gap-1 text-xs px-2 py-1 rounded bg-amber-500/90 text-white shadow'
            }, [m('span', { class: 'material-symbols-outlined text-sm' }, 'update'), imgUrl ? 'Image is stale' : 'Needs render']) : null,
            chip === 'rejected' ? m('div', {
                'data-testid': 'pb2-rejected-badge',
                class: 'absolute top-2 left-2 flex items-center gap-1 text-xs px-2 py-1 rounded bg-red-600/90 text-white shadow'
            }, [m('span', { class: 'material-symbols-outlined text-sm' }, 'thumb_down'), 'All images rejected — re-render']) : null,
            (!edit && pb2BookObjectId && scene.objectId && !pb2Fullscreen) ? m('button', {
                'data-testid': 'pb2-edit-page',
                class: 'absolute top-2 right-2 flex items-center justify-center w-8 h-8 rounded-full bg-black/40 hover:bg-black/60 text-white shadow',
                title: 'Edit this page',
                'aria-label': 'Edit this page',
                onclick: function () { m.route.set(editRoute('pb', pb2BookObjectId, 'scenes', scene.objectId, { tab: 'page' })); }
            }, m('span', { class: 'material-symbols-outlined text-base' }, 'edit')) : null
        ]),

        m('div', { class: 'flex items-center justify-center gap-2 mb-3 flex-wrap' }, [
            m('h2', {
                class: 'text-2xl font-semibold text-center',
                style: 'font-family: Georgia, serif;'
            }, scene.title || 'Scene ' + number),
            edit ? renderPb2SceneChip(scene) : null,
            renderPb2LocationChip(scene),
            edit ? renderPb2DegradationChip(scene) : null,
            (opts.titleExtras || [])
        ]),
        edit ? renderPb2TruncatedLines(scene) : null,

        m('div', { class: 'max-w-2xl w-full px-4' },
            m('p', {
                class: 'text-base text-gray-700 dark:text-gray-300 text-center italic',
                style: 'line-height: 1.8; font-family: Georgia, serif;'
            }, text || m('em', { class: 'text-gray-400 not-italic' }, 'No text yet.'))
        ),
        opts.below ? m('div', { class: 'mt-4 w-full' }, opts.below) : null,

        m('div', { class: 'mt-6 text-xs text-gray-400 text-center' },
            'Page ' + number + ' of ' + pb2Pages.length)
    ]);
}

/** The header / dot label of a page index: a front page's name, else 'Page N' (N = the 1-based scene number). */
function pb2PageLabel(i) {
    let front = pb2FrontPages();
    if (i < front.length) return front[i].page === 'SERIES_ART' ? 'Series art' : 'Cover';
    return 'Page ' + (i - front.length + 1);
}

/** The Style button's mark: 'ok' (described), 'attention' (no description), 'unknown' (not read). */
export function pb2StyleMark(described) {
    return described === true ? 'ok' : described === false ? 'attention' : 'unknown';
}

const TB_ICON = BTN_ICON;

/**
 * Read-mode header (aiDocs/PictureBookUxConsistencyDesign.md §4.1, §5.1): ← library, ‹ title / page › with the
 * chapter select, the Read | Edit toggle, the activity pill, Export and Fullscreen. Nothing here edits the book —
 * Style, Characters, Render, the Tools overflow and Delete live in the Edit workspace now.
 */
export function renderPb2Header() {
    let total = pb2TotalPages();
    let pageLabel = pb2SceneNumber() <= 0
        ? pb2PageLabel(pb2CurrentPage)
        : 'Page ' + pb2SceneNumber() + ' of ' + pb2Pages.length;
    return bookHeader({
        kind: 'pb',
        bookObjectId: pb2BookObjectId,
        mode: 'read',
        hideBack: pb2Fullscreen,
        title: pb2BookName && pb2BookName !== 'Loading...' ? pb2BookName : 'Picture Book',
        series: pb2SeriesName,
        pageLabel: pageLabel,
        chapterSelect: renderPb2ChapterSelect(),
        // Read → Edit lands on the page being read (§4.3): Scenes › this scene, Page tab; a front page → the D6 section.
        onMode: function (mode) {
            if (mode !== 'edit' || !pb2BookObjectId) return;
            let sc = pb2CurrentScene();
            guardedRoute(sc && sc.objectId ? editRoute('pb', pb2BookObjectId, 'scenes', sc.objectId, { tab: 'page' }) : editRoute('pb', pb2BookObjectId));
        },
        leftNav: [m('button', {
            'data-testid': 'pb2-prev',
            class: 'text-gray-500 hover:text-gray-700 dark:hover:text-gray-300 disabled:opacity-30',
            title: 'Previous page',
            disabled: pb2CurrentPage === 0,
            onclick: function () { pb2GoToPage(pb2CurrentPage - 1); }
        }, m('span', { class: 'material-symbols-outlined' }, 'chevron_left'))],
        rightNav: [m('button', {
            'data-testid': 'pb2-next',
            class: 'text-gray-500 hover:text-gray-700 dark:hover:text-gray-300 disabled:opacity-30',
            title: 'Next page',
            disabled: pb2CurrentPage >= total - 1,
            onclick: function () { pb2GoToPage(pb2CurrentPage + 1); }
        }, m('span', { class: 'material-symbols-outlined' }, 'chevron_right'))],
        actions: [
            // UAT-2: export + fullscreen, mirroring ReaderShell's header contract (same icons and titles).
            m('button', {
                'data-testid': 'pb2-export',
                class: TB_ICON,
                title: 'Export as HTML',
                disabled: pb2Exporting || !pb2Pages.length,
                onclick: pb2ExportBook
            }, m('span', { class: 'material-symbols-outlined text-lg' }, pb2Exporting ? 'hourglass_empty' : 'download')),
            m('button', {
                'data-testid': 'pb2-fullscreen',
                class: 'text-gray-500 hover:text-purple-600',
                title: pb2Fullscreen ? 'Exit fullscreen' : 'Fullscreen',
                onclick: function () { pb2Fullscreen = !pb2Fullscreen; m.redraw(); }
            }, m('span', { class: 'material-symbols-outlined text-lg' }, pb2Fullscreen ? 'fullscreen_exit' : 'fullscreen'))
        ]
    });
}

/** Delete the open book (Edit › Book › Danger zone). Resolves true when it is gone. */
export async function pb2DeleteBook() {
    if (!pb2BookObjectId) return false;
    let ok = await Dialog.confirm({ title: 'Delete Picture Book', message: 'Delete this picture book? Scenes, characters, images, workflow, world and roles will be removed.', confirmLabel: 'Delete', confirmIcon: 'delete', destructive: true });
    if (!ok) return false;
    let gone = await performPbDelete(pb2BookObjectId, null);
    if (gone) m.route.set('/picture-book');
    return !!gone;
}

// ── PB2 reader health banner ─────────────────────────────────────────────
// Shown only when the read-only book health check reported a problem. Repair applies the server's
// healable findings for THIS book (403 for non-entitled users surfaces as an error toast).

/** Pure: empty-state text for a PB2 book with no page rows. */
export function pb2EmptyStateText(sceneTotal, health) {
    let n = Number(sceneTotal) || 0;
    if (n <= 0) return 'No scenes in this book yet.';
    let scenes = n + ' scene' + (n !== 1 ? 's' : '') + ' extracted';
    if (summarizeHealth(health).hasStaleGraph) {
        return scenes + ' — rendering was blocked by a stale workflow left by a previously deleted copy of this book. Repair, then render.';
    }
    return scenes + ' — none rendered yet.';
}

export async function repairPb2Book() {
    if (!pb2BookObjectId || pb2HealthRepairing) return;
    let s = summarizeHealth(pb2Health);
    if (s.healable === 0) return;
    let ok = await Dialog.confirm({
        title: 'Repair Picture Book',
        message: 'Apply ' + s.healable + ' repair' + (s.healable !== 1 ? 's' : '') + ' to this book?'
            + ' Nothing is re-rendered; missing scene rows are backfilled from the images already saved.',
        confirmLabel: 'Repair', confirmIcon: 'build'
    });
    if (!ok) return;
    pb2HealthRepairing = true;
    m.redraw();
    let bookId = pb2BookObjectId;
    try {
        let result = await healBook(bookId, {});
        pbHealOutcomeToast(result);
    } catch (e) {
        page.toast('error', (e && e.message) || 'Repair failed');
    }
    pb2HealthRepairing = false;
    am7client.clearCache(0, true);
    if (bookId === pb2BookObjectId) await loadPb2Pages(bookId);
    m.redraw();
}

export function renderPb2HealthBanner() {
    let s = summarizeHealth(pb2Health);
    if (!pb2Health || (s.errors === 0 && s.warnings === 0)) return null;
    let findings = Array.isArray(pb2Health.findings) ? pb2Health.findings.filter(function (f) {
        return f && String(f.severity || '').toUpperCase() !== 'INFO';
    }) : [];
    let n = s.errors + s.warnings;
    return m('div', {
        'data-pb2-health-banner': '1',
        'data-pb2-health-errors': s.errors,
        class: 'mb-4 p-3 rounded bg-yellow-50 dark:bg-yellow-900/20 border border-yellow-300 dark:border-yellow-700 text-sm text-yellow-800 dark:text-yellow-200'
    }, [
        m('div', { class: 'flex items-center gap-2' }, [
            m('span', { class: 'material-symbols-outlined text-yellow-500' }, 'warning'),
            m('span', { class: 'flex-1' }, 'This book has ' + n + ' health problem' + (n !== 1 ? 's' : '')
                + (s.healable ? ' (' + s.healable + ' repairable)' : '') + '.'),
            m('button', {
                class: 'flex items-center gap-1 rounded px-3 py-1 text-sm text-white bg-blue-600 hover:bg-blue-700 disabled:opacity-50 disabled:cursor-not-allowed',
                'data-pb2-health-repair': '1',
                disabled: pb2HealthRepairing || s.healable === 0,
                title: s.healable ? 'Repair this book' : 'Nothing repairable was found',
                onclick: repairPb2Book
            }, [
                m('span', { class: 'material-symbols-outlined text-lg' }, pb2HealthRepairing ? 'hourglass_empty' : 'build'),
                'Repair'
            ])
        ]),
        findings.length ? m('ul', { class: 'mt-2 ml-8 list-disc text-xs' }, findings.map(function (f, i) {
            return m('li', { key: pbFindingKey(f, i), 'data-pb2-health-finding': f.code }, f.message || f.code);
        })) : null
    ]);
}

/** Read mode's one-line version of the health banner: the findings and Repair live in Edit › Book (§5.1). */
export function renderPb2HealthNotice() {
    let s = summarizeHealth(pb2Health);
    if (!pb2Health || (s.errors === 0 && s.warnings === 0)) return null;
    let n = s.errors + s.warnings;
    return m('div', {
        'data-pb2-health-notice': '1',
        class: 'mx-4 mt-3 px-3 py-2 rounded bg-yellow-50 dark:bg-yellow-900/20 border border-yellow-300 dark:border-yellow-700 text-sm text-yellow-800 dark:text-yellow-200 flex items-center gap-2'
    }, [
        m('span', { class: 'material-symbols-outlined text-yellow-500' }, 'warning'),
        m('span', { class: 'flex-1' }, 'This book has ' + n + ' health problem' + (n !== 1 ? 's' : '') + '.'),
        m('button', {
            'data-testid': 'pb2-health-fix-in-edit',
            class: 'underline text-sm',
            onclick: function () { m.route.set(editRoute('pb', pb2BookObjectId, 'book')); }
        }, 'Fix in Edit')
    ]);
}

// Test seams for the health/orphan state (module-level lets are otherwise unreachable from Vitest).
export function __pbHealthStateForTest() {
    return {
        pbHealth, pbHealthLoading, pbHealthError, pbHealthRepairing, pbHealthOverwriteTemplates,
        pbOrphanScanning, pbOrphanPurging, pbOrphanOrgWide,
        pb2Health, pb2HealthRepairing, pb2BookObjectId, pb2SceneTotal, pb2Pages, pb2Covers
    };
}
export function __setPbHealthStateForTest(patch) {
    patch = patch || {};
    if ('pbHealth' in patch) pbHealth = patch.pbHealth;
    if ('pbHealthLoading' in patch) pbHealthLoading = !!patch.pbHealthLoading;
    if ('pbHealthError' in patch) pbHealthError = patch.pbHealthError;
    if ('pbHealthRepairing' in patch) pbHealthRepairing = !!patch.pbHealthRepairing;
    if ('pbHealthOverwriteTemplates' in patch) pbHealthOverwriteTemplates = !!patch.pbHealthOverwriteTemplates;
    if ('pbOrphanScanning' in patch) pbOrphanScanning = !!patch.pbOrphanScanning;
    if ('pbOrphanPurging' in patch) pbOrphanPurging = !!patch.pbOrphanPurging;
    if ('pbOrphanOrgWide' in patch) pbOrphanOrgWide = !!patch.pbOrphanOrgWide;
    if ('pb2Health' in patch) pb2Health = patch.pb2Health;
    if ('pb2HealthRepairing' in patch) pb2HealthRepairing = !!patch.pb2HealthRepairing;
    if ('pb2BookObjectId' in patch) pb2BookObjectId = patch.pb2BookObjectId;
    if ('pb2SceneTotal' in patch) pb2SceneTotal = patch.pb2SceneTotal;
    if ('pb2Pages' in patch) pb2Pages = Array.isArray(patch.pb2Pages) ? patch.pb2Pages : [];
    if ('pb2Covers' in patch) pb2Covers = patch.pb2Covers || null;
    if ('pb2BookName' in patch) pb2BookName = patch.pb2BookName;
    if ('pb2SeriesName' in patch) pb2SeriesName = patch.pb2SeriesName || null;
    if ('pb2Chapters' in patch) pb2Chapters = Array.isArray(patch.pb2Chapters) ? patch.pb2Chapters : [];
    if ('pb2CurrentPage' in patch) pb2CurrentPage = patch.pb2CurrentPage | 0;
}
export { renderPb2Cover as __renderPb2CoverForTest, renderPb2CurrentPage as __renderPb2CurrentPageForTest };

/** The page at pb2CurrentPage: a front page (series art / cover) or the scene page it maps to. */
function renderPb2CurrentPage() {
    let front = pb2FrontPages();
    if (pb2CurrentPage < front.length - 1) return renderPb2SeriesArtPage(front[pb2CurrentPage]);
    if (pb2CurrentPage === front.length - 1) return renderPb2Cover();
    return renderPb2ScenePage();
}

function renderPb2PageDots() {
    let total = pb2TotalPages();
    if (total <= 1) return null;
    return m('div', { class: 'flex justify-center gap-2 mt-4 py-2' },
        Array.from({ length: total }, function (_, i) {
            let active = i === pb2CurrentPage;
            return m('button', {
                key: i,
                class: 'w-2.5 h-2.5 rounded-full transition-colors ' +
                    (active ? 'bg-purple-500' : 'bg-gray-300 dark:bg-gray-600 hover:bg-gray-400 dark:hover:bg-gray-500'),
                title: pb2PageLabel(i),
                onclick: function () { pb2GoToPage(i); }
            });
        })
    );
}

/**
 * Point the module at a book: a full load for a new book; for the book already open, a page refresh that keeps
 * the watched run (Read ⇄ Edit of the same book must not stop watching — design §4.5). Exported for the Edit
 * workspace (pictureBookEdit.js), which shares this state.
 */
/**
 * §8.2: one book type, one Ux — a ChapBook reached on a PictureBook Read / Edit route goes to the ChapBook route that
 * means the same thing. Runs after a full load AND when an already-loaded book is re-entered on another route (the
 * refresh path), which a check inside loadPb2Pages alone would miss.
 */
function pb2RedirectIfChapBook() {
    if (!pb2IsChapBook || !pb2BookObjectId) return false;
    let to = chapBookRouteFor(m.route.get(), pb2BookObjectId);
    if (!to) return false;
    m.route.set(to, null, { replace: true });
    return true;
}

export function pb2EnsureBook(id) {
    if (!id || id === 'undefined') return;
    if (id === pb2BookObjectId && (pb2PageLoading || pb2LoadedBookId === id)) {
        if (pb2RedirectIfChapBook()) return;
        if (!pb2PageLoading) pb2RefreshPages(id);
        return;
    }
    pb2BookObjectId = id;
    loadPb2Pages(id);
}

var pb2PageReaderView = {
    oninit: function (vnode) {
        if (vnode.attrs.pb2BookObjectId) pb2EnsureBook(vnode.attrs.pb2BookObjectId);
    },
    oncreate: function () { document.addEventListener('keydown', pb2OnKeyDown); },
    onremove: function () {
        document.removeEventListener('keydown', pb2OnKeyDown);
        // Leaving Read for Edit of the same book keeps watching the run (the dock shows it there); a different
        // book (loadPb2Pages) or the library (pb2LeaveBook) stops watching — the server job continues and re-attaches
        // on return.
        pb2Fullscreen = false;
    },
    view: function () {
        pb2PublishActivity();
        let emptyStale = pb2SceneTotal > 0 && summarizeHealth(pb2Health).hasStaleGraph;
        // flex-1: [role=main] is a flex row (router.js pageLayout), so without it this root sizes to its
        // max-w-3xl content and sits left-pinned instead of filling main (ledger §6.C 244 c).
        // UAT-2 fullscreen: a fixed overlay at z-30 covering the layout chrome (the route keeps its layout
        // wrapper so this component is not remounted); dialogs (z-40+) and toasts (z-50) stay above it.
        return m('div', {
            'data-testid': 'pb2-reader',
            'data-mode': 'read',
            'data-fullscreen': pb2Fullscreen ? '1' : '0',
            class: pb2Fullscreen
                ? 'fixed inset-0 z-30 bg-gray-900 text-white overflow-y-auto flex flex-col'
                : 'flex-1 flex flex-col h-full'
        }, [
            renderPb2Header(),
            // Read mode shows status, never acts on it: one line pointing at Edit › Book (§5.1). Hidden in fullscreen.
            (pb2PageLoading || pb2Fullscreen) ? null : renderPb2HealthNotice(),
            m('div', { class: 'flex-1 flex flex-col p-4 min-h-0' }, pb2PageLoading
                ? m('div', { class: 'text-sm text-gray-500 text-center py-12' }, 'Loading scenes...')
                : pb2PageError
                    ? m('div', { class: 'text-red-500 text-sm text-center py-12' }, pb2PageError)
                    : (pb2Pages.length === 0 && !pb2CoverRef())
                        ? m('div', { class: 'text-center py-12' }, [
                            m('span', { class: 'material-symbols-outlined text-5xl text-gray-300 block mb-4' }, 'auto_stories'),
                            // Honest empty state: /pages is empty when the book has no olio.pb.scene rows —
                            // nothing extracted, or (STORY books) extracted scenes not yet rendered, since
                            // their scene rows are created at first render. /scenes gives the extracted count.
                            // When the health check found a stale workflow (the known cause of "images
                            // rendered, no scene rows"), say so and point at Edit › Book (Repair).
                            m('div', {
                                'data-pb2-empty': true,
                                'data-pb2-empty-stale': emptyStale ? '1' : undefined,
                                class: 'text-sm text-gray-500 mb-4'
                            }, pb2EmptyStateText(pb2SceneTotal, pb2Health)),
                            pb2BookObjectId ? m('button', {
                                'data-testid': 'pb2-empty-open-edit',
                                class: 'px-4 py-2 bg-purple-600 hover:bg-purple-700 text-white rounded text-sm',
                                onclick: function () { m.route.set(editRoute('pb', pb2BookObjectId, emptyStale ? 'book' : 'render')); }
                            }, [
                                m('span', { class: 'material-symbols-outlined align-middle mr-1 text-sm' }, 'edit'),
                                'Open in Edit'
                            ]) : null
                        ])
                        : m('div', { class: 'flex-1 overflow-y-auto max-w-3xl mx-auto w-full' }, [
                            renderPb2CurrentPage(),
                            renderPb2PageDots()
                        ]))
        ]);
    }
};

/**
 * The shared state and actions the Edit workspace's Book / Scenes / Render sections use (pictureBookEdit.js).
 * One source of truth: the reader and the workspace read and drive the same module state.
 */
/**
 * Leaving the book for the library: stop WATCHING its run (the server job continues and re-attaches on the next
 * open, which is a full load again), clear the olio book context (withBookContext would otherwise keep appending
 * this book's world to calls made from elsewhere), and drop the book's activity entries.
 */
export function pb2LeaveBook() {
    let id = pb2BookObjectId;
    pb2StopWatching();
    pb2Run = null;
    pb2ResumeRun = null;
    pb2LoadedBookId = null;
    am7olio.setCurrentBook(null);
    if (id) { clearActivity(id, 'pb-render'); clearActivity(id, 'pb-resume'); }
}

export const pbBookApi = {
    ensureBook: pb2EnsureBook,
    refresh: function () { return pb2RefreshPages(pb2BookObjectId); },
    publishActivity: pb2PublishActivity,
    state: function () {
        return {
            bookObjectId: pb2BookObjectId, bookName: pb2BookName, seriesName: pb2SeriesName, chapters: pb2Chapters,
            pages: pb2Pages, loading: pb2PageLoading, error: pb2PageError, sceneTotal: pb2SceneTotal,
            health: pb2Health, healthRepairing: pb2HealthRepairing,
            autoApprove: pb2AutoApprove, autoApproveSaving: pb2AutoApproveSaving,
            run: pb2Run, resumeRun: pb2ResumeRun, submitting: pb2Submitting, watching: pb2Watching(),
            chatConfig: pb2ChatConfig, chatConfigResolving: pb2ChatConfigResolving,
            styleDescribed: pb2StyleDescribed, isChapBook: pb2IsChapBook, styleMissing: pb2StyleMissing(),
            renderedCount: pb2RenderedCount()
        };
    },
    renderGate: pb2RenderGate,
    imageUrl: pb2ImageUrl,
    sceneChip: sceneChip,
    renderScenePage: renderPb2ScenePage,
    renderChapterSelect: renderPb2ChapterSelect,
    renderHealthBanner: renderPb2HealthBanner,
    renderResumeBanner: renderPb2ResumeBanner,

    renderNeedsStyle: renderPb2NeedsStyle,
    renderRenderSettings: function () { return m(pb2RenderDialogBody); },
    ensureSceneDegradations: pb2EnsureSceneDegradations,
    setChatConfig: function (ref) { pb2ChatConfig = ref || null; m.redraw(); },
    toggleAutoApprove: pb2ToggleAutoApprove,
    repair: repairPb2Book,
    deleteBook: pb2DeleteBook,
    renderAll: pb2SubmitRenderAll,
    renderScene: pb2SubmitRenderScene,
    regenBackground: pb2SubmitRegenBackground,
    openPlan: function (scene, number) { return pb2OpenPlanDialog(scene, number); },
    resume: pb2ResumeInterrupted,
    cancel: pb2CancelRun,
    loadStyleDescribed: function () { if (pb2BookObjectId) return pb2LoadStyleDescribed(pb2BookObjectId); },
    exportBook: pb2ExportBook,
    /** Move the reader to a scene's page (Edit → Read keeps the place, §4.3). */
    goToScene: function (sceneObjectId) {
        let i = pb2Pages.findIndex(function (p) { return p && p.objectId === sceneObjectId; });
        if (i >= 0) pb2CurrentPage = pb2FrontCount() + i;
    }
};

// ── Routes ────────────────────────────────────────────────────────────

export const routes = {
    ...wfRoutes,
    ...reviewRoutes,
    ...styleRoutes,
    ...locationRoutes,
    ...composeRoutes,
    '/picture-book': {
        oninit: function () { pb2LeaveBook(); workSelectorView.oninit(); },
        view: function () { return layout(pageLayout(workSelectorView.view())); }
    },
    '/picture-book/v2/:pb2BookObjectId': {
        oninit: function (vnode) { pb2PageReaderView.oninit(vnode); },
        // Same component, new chapter param: Mithril reuses the instance, so pick up the change here.
        onupdate: function (vnode) {
            let id = vnode.attrs.pb2BookObjectId;
            if (id && id !== pb2BookObjectId) {
                pb2BookObjectId = id;
                loadPb2Pages(id);
            }
        },
        oncreate: function () { pb2PageReaderView.oncreate(); },
        onremove: function () { pb2PageReaderView.onremove(); },
        view: function () { return layout(pageLayout(m(pb2PageReaderView))); }
    },
    '/picture-book/:bookObjectId': {
        oninit: function (vnode) { pictureBookView.oninit(vnode); },
        // Same-route navigation reuses the instance (see the v2 route above) — re-init on a new id.
        onupdate: function (vnode) {
            let id = vnode.attrs.bookObjectId;
            if (id && id !== viewerBookId) pictureBookView.oninit(vnode);
        },
        view: function () {
            // ReaderShell renders its own fullscreen overlay; when active, skip the layout chrome
            // so the overlay covers it (reads the shell-mutated pbReader.fullscreen).
            if (pbReader.fullscreen) {
                return m(pictureBookView);
            }
            return layout(pageLayout(m(pictureBookView)));
        }
    }
};
