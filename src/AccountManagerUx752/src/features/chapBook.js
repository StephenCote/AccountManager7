/**
 * ChapBook feature — Poem library, analysis, and landscape-illustrated poetry-book creation.
 *
 * Surfaces (aiDocs/PictureBookUxConsistencyDesign.md §7.2, §8; the route table is features/chapBookWorkspace.js):
 *   /chap-book                              library — "ChapBooks": the poem queue + Create, and the book list
 *   /chap-book/read/:bookObjectId           Read mode — bookHeader (Read) over the shared ReaderShell, no edit controls
 *   /chap-book/edit/:bookObjectId[/:section[/:item]]   Edit mode — the shared bookWorkspace; this module exports the
 *       Book / Style / Pages / Render SectionAdapters (cbBookSection, cbStyleSection, cbPagesSection, cbRenderSection)
 *       over its own module state; Locations / Cover & Art / Review are the PictureBook adapters (ctx.kind = 'cb').
 *   /chap-book/review/:bookObjectId         legacy — redirects to /chap-book/edit/:bookObjectId/pages
 */
import m from 'mithril';
import { page } from '../core/pageClient.js';
import { am7client } from '../core/am7client.js';
import { applicationPath } from '../core/config.js';
import { layout, pageLayout } from '../router.js';
import { Dialog } from '../components/dialogCore.js';
import { ObjectPicker } from '../components/picker.js';
import { bookPages, unpinNode, listLocations, setSceneLocation, getCovers, coverImageRefFor, coverPageLayout, readerFrontPages, registerBookChatConfigProvider } from '../workflows/pictureBookWorkflow.js';
import { resolveImageUrl, pollJob, cancelJob, listJobs } from '../workflows/sceneExtractor.js';
import { SdConfigPanel } from '../components/SdConfigPanel.js';
import { am7sd } from '../components/sdConfig.js';
import { am7model } from '../core/model.js';
import { LLMConnector } from '../chat/LLMConnector.js';
import { resolveDefaultChatConfig, renderChatConfigControl } from '../components/pbChatConfig.js';
import { ReaderShell, exportBook, escHtml } from '../components/readerShell.js';
import { pageHeader, chip, metaText } from '../components/pageHeader.js';
import { bgActivityBanner } from '../components/jobRunPanel.js';
import { btn, iconBtn, BTN, BTN_PRIMARY, BTN_DANGER } from '../components/buttons.js';
import { bookHeader } from '../components/bookHeader.js';
import { stateBlock, dirtyMark } from '../components/bookUi.js';
import { registerDirty, guardDirty, guardedRoute } from '../components/dirtyGuard.js';
import { setActivity, clearActivity } from '../workflows/bookActivity.js';
import { editRoute, editLink, readRoute } from '../workflows/bookWorkspaceNav.js';
import { imageViewAttrs } from '../components/imageViewLink.js';
import { serviceDisabledInfo } from '../core/serviceSwitches.js';

// ── REST base ─────────────────────────────────────────────────────────

function cbBase() {
    return applicationPath + '/rest/olio/chap-book';
}

// ── API helpers ───────────────────────────────────────────────────────

// The server default page size for GET /olio/chap-book/poems is 25 when no recordCount is sent
// (ChapBookUtil.listPoems: `count = recordCount > 0 ? recordCount : 25`). The poem "queue" is a
// load-all, client-side-sorted/filtered table with NO pagination UI, so a single unpaged request
// silently hides EVERY poem past the 25th — they persist fine server-side but never reach the Ux
// (the reported bug). Page through startRecord/recordCount and accumulate until a short page is
// returned, rather than swapping the 25-cap for a new hardcoded ceiling.
const POEM_PAGE_SIZE = 200;

// Pure, dependency-injected paging accumulator (unit-tested). Calls fetchPage(startRecord, pageSize)
// repeatedly, concatenating each returned array, until a page comes back shorter than pageSize (or
// empty / non-array). The guard bounds the loop at 1000 iterations so a misbehaving endpoint can
// never hang the UI.
async function fetchAllPoemPages(fetchPage, pageSize) {
    pageSize = pageSize || POEM_PAGE_SIZE;
    let all = [];
    let start = 0;
    for (let guard = 0; guard < 1000; guard++) {
        let pageRows = await fetchPage(start, pageSize);
        if (!Array.isArray(pageRows) || pageRows.length === 0) break;
        all = all.concat(pageRows);
        if (pageRows.length < pageSize) break;
        start += pageSize;
    }
    return all;
}

async function fetchPoems(themeFilter) {
    // Fetch EVERY poem by paging. The endpoint ignores ?theme (theme/title filtering is client-side
    // in filteredPoems()); it is preserved here only for backward-compatible URL shape.
    return fetchAllPoemPages(async function (startRecord, pageSize) {
        let url = cbBase() + '/poems?startRecord=' + startRecord + '&recordCount=' + pageSize;
        if (themeFilter) url += '&theme=' + encodeURIComponent(themeFilter);
        let resp = await fetch(url, { credentials: 'include', cache: 'no-store' });
        if (!resp.ok) throw new Error('Failed to load poems: ' + resp.status);
        return resp.json();
    }, POEM_PAGE_SIZE);
}

async function analyzePoem(poemObjectId, chatConfigName) {
    // Issue 2c: send the chosen chat config NAME so a re-analysis re-runs theme extraction against the
    // user's selected LLM config. Omitted → backend falls back to its deterministic default.
    let body = {};
    if (chatConfigName) body.chatConfig = chatConfigName;
    let resp = await fetch(cbBase() + '/analyze/' + poemObjectId, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        credentials: 'include',
        body: JSON.stringify(body)
    });
    if (!resp.ok) throw new Error('Analysis failed: ' + resp.status);
    return resp.json();
}

function createChapBookBody(slug, title, poemObjectIds, maxLinesPerPage, chatConfigName) {
    let body = { slug: slug, title: title, poemObjectIds: poemObjectIds, maxLinesPerPage: maxLinesPerPage || 8 };
    // Issue 2b: include the chosen chat config NAME (a chatConfig record name) so the backend contacts
    // the user's selected LLM config for theme analysis. Omitted → backend applies its deterministic
    // default (contentAnalysis → generalChat → library → user config).
    if (chatConfigName) body.chatConfig = chatConfigName;
    return body;
}

async function createChapBook(slug, title, poemObjectIds, maxLinesPerPage, chatConfigName) {
    let resp = await fetch(cbBase() + '/create', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        credentials: 'include',
        body: JSON.stringify(createChapBookBody(slug, title, poemObjectIds, maxLinesPerPage, chatConfigName))
    });
    if (!resp.ok) throw new Error('Create ChapBook failed: ' + resp.status);
    return resp.json();
}

/**
 * Start ChapBook creation as a background job and return its jobId.
 *
 * Creation makes one LLM landscape-prompt call per stanza chunk, so a multi-poem chapbook runs for
 * many minutes inside what used to be a single POST — with no progress and no way to stop it. The
 * job layer gives it both, and its result is retained server-side so a dropped connection (proxy
 * timeout, reload, navigate-away) no longer discards the work.
 */
async function startCreateChapBook(slug, title, poemObjectIds, maxLinesPerPage, chatConfigName) {
    let resp = await fetch(cbBase() + '/create?async=true', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        credentials: 'include',
        body: JSON.stringify(createChapBookBody(slug, title, poemObjectIds, maxLinesPerPage, chatConfigName))
    });
    if (resp.status !== 202) throw new Error('Create ChapBook failed: ' + resp.status);
    return resp.json();
}

// ChapBook poem sets (olio.cb.set) — status as of 2026-10-07, not a Phase 2 TODO any more:
//   backend: GET /olio/chap-book/sets (list) and POST /olio/chap-book/set ({name, description, groupPath})
//            exist (ChapBookService.java); there is NO add/remove-poem endpoint on the service, but
//            olio.cb.set.poems is a participation list (participantModel cb.set.poem), so the generic
//            membership route am7client.member('olio.cb.set', setObjectId, 'poems', 'olio.cb.poem',
//            poemObjectId, true|false) (AuthorizationService.enableMember -> AccessPoint.member) is the
//            intended way to add/remove poems — not exercised from this UI yet.
//   UI:      nothing calls fetchSets() yet; the create dialog still selects poems one checkbox at a time.
//            Whether a set picker belongs there is a product call (Stephen), not an omission.
async function fetchSets() {
    let resp = await fetch(cbBase() + '/sets', { credentials: 'include' });
    if (!resp.ok) throw new Error('Failed to load sets: ' + resp.status);
    return resp.json();
}

async function createPoem(title, author, text) {
    let body = { title, author, text };
    let resp = await fetch(cbBase() + '/poem', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        credentials: 'include',
        body: JSON.stringify(body)
    });
    if (!resp.ok) throw new Error('Create poem failed: ' + resp.status);
    return resp.json();
}

// Issue 7: pass chatConfigName (enables LLM-based landscape-prompt generation) and sdConfig.
// The backend olio.pictureBookRequest model declares both fields; chatConfig triggers
// ChapBookUtil.renderChapBook's LLM path when resolved. sdConfig is an ephemeral field
// forwarded for future use.
async function renderChapBook(bookObjectId, chatConfigName, sdConfig) {
    let body = {};
    if (chatConfigName) body.chatConfig = chatConfigName;
    if (sdConfig && Object.keys(sdConfig).length > 0) body.sdConfig = sdConfig;
    let resp = await fetch(cbBase() + '/render/' + bookObjectId, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        credentials: 'include',
        body: JSON.stringify(body)
    });
    if (!resp.ok) throw new Error('Render failed: ' + resp.status);
    return resp.json();
}

// P0-10d (G-32): the book-level olio.sd.config row. GET returns the stored row (full JSON — schema,
// objectId, name 'book-sdConfig', every field) or `{}` when the book has none yet; null is returned
// for that empty case. Mirrors PB2's getBookSdConfig (workflows/sceneExtractor.js).
async function getBookSettings(bookObjectId) {
    let resp = await fetch(cbBase() + '/' + encodeURIComponent(bookObjectId) + '/settings', {
        credentials: 'include'
    });
    if (!resp.ok) throw new Error('Failed to load book settings: ' + resp.status);
    let row = await resp.json();
    if (!row || typeof row !== 'object') return null;
    if (!row[am7model.jsonModelKey] && !row.objectId) return null;
    return row;
}

// PUT the SPARSE fields to merge into the book's stored olio.sd.config (the server sparse-merges:
// unsent fields survive; identity / description / imagePath / imageName / tags / controls / attributes
// and '' values are discarded server-side). Returns the stored row (ChapBook PUT /{book}/settings).
async function putBookSettings(bookObjectId, sparse) {
    let resp = await fetch(cbBase() + '/' + encodeURIComponent(bookObjectId) + '/settings', {
        method: 'PUT',
        headers: { 'Content-Type': 'application/json' },
        credentials: 'include',
        body: JSON.stringify({ schema: 'olio.pictureBookRequest', sdConfig: sparse })
    });
    if (!resp.ok) {
        let text = '';
        try { text = await resp.text(); } catch (_) {}
        throw new Error('Failed to save book settings: ' + resp.status + (text ? ' ' + text : ''));
    }
    return resp.json();
}

// Gap 6: render ONE ChapBook scene via the per-scene async endpoint: one HTTP call per scene, same
// olio.pictureBookRequest body shape (chatConfig + sdConfig) the bulk /render path sent, so no
// single request runs long enough to time out at the gateway on a multi-page book.
// Returns { imageObjectId, rendered, skipped, llmUnavailable, llmDegraded }.
//   rendered:true            → an image was produced (imageObjectId is the new image objectId).
//   skipped:true             → the scene was un-prompted (LLM double-blank), so the backend produced
//                              NO image and left it for explicit regeneration (imageObjectId null).
//   rendered:false&&skipped:false → a genuine failure (SD error, patch failure, exception).
//   llmUnavailable:true      → the LLM landscape-prompt STEP could not run at all (no usable chat
//                              config, or the LLM was unreachable / hard-failed). This is a HARD
//                              config/infra fault, NOT a normal per-stanza soft refusal or blank.
//                              It accompanies EITHER a degraded render (llmDegraded) OR a hard skip
//                              (skipped:true) — see below.
//   llmDegraded:true         → the scene DID render (rendered:true) but on the STORED prompt because
//                              the LLM prompt step was unavailable (implies llmUnavailable:true).
// A benign un-prompted skip is skipped:true && llmUnavailable:false (poem just needs Analyze).
//
// V3 (P1-10 S8; the only path since P10-1): the call submits the page's pb.render job. The server
// waits a bounded time; a job that finishes inside it answers 200 with the keys above plus the V3 keys
// (pending, jobId, runObjectId, nodeObjectId, artifactObjectId, nodeStatus, reviewStatus), one that
// does not answers 202 { pending:true, jobId, nodeObjectId } and this function polls
// GET /rest/job/{jobId} to the terminal job, reads the page's outcome off result.nodes[] and re-reads
// the scene row for the new imageObjectId (the job outcome carries the artifact, not the image).
//   opts.sceneConfigOverride the scene's persisted configOverride when the caller already has it; absent
//                            or blank → re-read before the overlay merge (null is ambiguous on the review
//                            page: "no override" vs "backfill failed").
//   opts.pollIntervalMs / opts.pollDeadlineMs / opts.onJobProgress / opts.signal → pollJob.
// The per-request sdConfig overlay is only ever the save-failed fallback from syncBookSdConfigForRender
// (the book row carries the dialog values otherwise). The page node renders from the stored book row
// + scene.configOverride and IGNORES the request's sdConfig, so the overlay is persisted as the scene's sparse
// configOverride FIRST — merged UNDER any existing scene override (the scene's own override wins, G-32
// precedence) — and the result carries `overridePersisted` so the caller can mirror it on its scene.
async function renderChapBookScene(sceneObjectId, chatConfigName, sdConfig, sdPrompt, opts) {
    let o = opts || {};
    let overlay = (sdConfig && Object.keys(sdConfig).length > 0) ? sdConfig : null;
    let overridePersisted;
    if (overlay) {
        let existing = (typeof o.sceneConfigOverride === 'string' && o.sceneConfigOverride.trim()) ? o.sceneConfigOverride : null;
        if (existing == null) {
            let cur = await loadSceneRenderFields(sceneObjectId);
            existing = cur ? cur.configOverride : null;
        }
        let merged = mergeSceneOverlay(overlay, existing);
        if (merged != null) {
            await putSceneConfigOverride(sceneObjectId, merged);
            overridePersisted = merged;
        }
    }
    let body = { schema: 'olio.pictureBookRequest' };
    if (chatConfigName) body.chatConfig = chatConfigName;
    if (overlay) body.sdConfig = overlay;
    // Per-scene landscape-prompt override: when a non-blank prompt is supplied the backend persists it
    // AND renders it verbatim (no LLM regeneration). Omitted / blank → the body carries no sdPrompt and
    // the call behaves exactly as before (backend resolves a landscape prompt itself). Sent verbatim
    // (never trimmed) so what the user typed is exactly what is persisted and rendered.
    if (sdPrompt != null && String(sdPrompt).trim()) body.sdPrompt = sdPrompt;
    let resp = await fetch(cbBase() + '/scene/' + sceneObjectId + '/generate', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        credentials: 'include',
        body: JSON.stringify(body)
    });
    if (!resp.ok) throw await sceneRenderError(resp);
    let result = coerceSceneRenderResult((await resp.json()) || {});
    if (resp.status === 202 || result.pending) {
        if (!result.jobId) throw new Error('Scene render failed: the page render is pending but the server sent no jobId');
        let job = await pollJob(result.jobId, {
            intervalMs: o.pollIntervalMs, deadlineMs: o.pollDeadlineMs, onProgress: o.onJobProgress, signal: o.signal
        });
        let outcome = v3JobOutcome(job, result.nodeObjectId);
        if (outcome.pinnedSkipped) {
            // The job ran into a pin the planner did not refuse (pinned between submit and execution). Same
            // shape as the 409 so the caller's confirm flow applies; never unpinned here.
            let err = new Error('Scene render failed: ' + outcome.error);
            err.pinned = true;
            err.error = outcome.error;
            throw err;
        }
        result.pending = false;
        result.nodeStatus = outcome.nodeStatus || result.nodeStatus;
        result.artifactObjectId = outcome.artifactObjectId;
        result.reviewStatus = outcome.reviewStatus;
        result.rendered = outcome.ok;
        result.skipped = false;
        if (outcome.ok) {
            let fresh = null;
            try { fresh = await loadSceneRenderFields(sceneObjectId); } catch (_) {}
            result.imageObjectId = (fresh && fresh.imageObjectId) ? fresh.imageObjectId : null;
        } else {
            result.llmDegraded = false;   // degraded only ever accompanies a render (ChapBookUtil.v3PageResult)
            result.error = outcome.error;
        }
    }
    if (overridePersisted !== undefined) result.overridePersisted = overridePersisted;
    return result;
}

// Uniform non-2xx error for the per-scene generate call. Keeps the "Scene render failed: <server error>"
// message the callers toast, and rides `status`, `error` (the server's {error} text) and the raw `body`
// on the Error so a 409 can be classified (pinned vs un-prompted) without re-parsing the message.
// Tolerates a Response (or test stub) that exposes only json() or only text().
async function sceneRenderError(resp) {
    let raw = '';
    try {
        if (typeof resp.text === 'function') raw = await resp.text();
        else if (typeof resp.json === 'function') { let j = await resp.json(); raw = (j == null) ? '' : JSON.stringify(j); }
    } catch (_) {}
    let msg = '';
    if (raw) {
        try {
            let j = JSON.parse(raw);
            if (j && typeof j === 'object') {
                if (typeof j.error === 'string') msg = j.error;
                else if (typeof j.message === 'string') msg = j.message;
            }
        } catch (_) {}
    }
    let err = new Error('Scene render failed: ' + (msg || resp.status));
    err.status = resp.status;
    err.error = msg || null;
    err.body = raw;
    return err;
}

// Pure: is a per-scene render failure the v3 "page node is pinned" refusal? The facade's 409 reads
// "Node <handle> is pinned. Unpin it first - pinning means do not replace this artifact." (a different
// shape from the planner's "(N reused, M pinned)" that workflows/pictureBookWorkflow.isPinnedRefusal
// matches), and a job that met the pin after submit surfaces with err.pinned. The un-prompted 409
// ("Page N has no prompt") is NOT a pinned refusal. Exported for tests.
function isChapBookPinnedRefusal(err) {
    if (!err) return false;
    if (err.pinned === true) return true;
    if (err.status !== 409) return false;
    let text = String(err.error || '') + ' ' + String(err.message || '') + ' ' + String(err.body || '');
    return /\bis pinned\b/i.test(text);
}

// Pure: the per-scene generate response → the documented result. Every key is always present (since P10-1
// the body carries no path marker). Enum-ish strings are upper-cased (list projections may read lowercase).
function coerceSceneRenderResult(body) {
    let r = body || {};
    return {
        imageObjectId: r.imageObjectId != null ? r.imageObjectId : null,
        rendered: !!r.rendered,
        skipped: !!r.skipped,
        llmUnavailable: !!r.llmUnavailable,
        llmDegraded: !!r.llmDegraded,
        pending: !!r.pending,
        jobId: r.jobId != null ? r.jobId : null,
        runObjectId: r.runObjectId != null ? r.runObjectId : null,
        nodeObjectId: r.nodeObjectId != null ? r.nodeObjectId : null,
        artifactObjectId: r.artifactObjectId != null ? r.artifactObjectId : null,
        nodeStatus: r.nodeStatus != null ? String(r.nodeStatus).toUpperCase() : null,
        reviewStatus: r.reviewStatus != null ? String(r.reviewStatus).toUpperCase() : null
    };
}

// Pure: read a terminal pb.render job back into the page's outcome, mirroring ChapBookUtil.v3PageResult:
// the node's entry in result.nodes[] (by nodeObjectId; the page job plans exactly one node, so a lone
// entry is accepted when the id is unknown), ok only when the job COMPLETED (lowercase on the wire —
// JobService.describe) AND the node is DONE / DONE_UNVERIFIED AND an artifact was recorded. The image
// objectId is NOT in the outcome (PbRenderJobUtil copies nodeStatus/artifactObjectId/review fields only);
// the caller re-reads the scene row for it. Exported for tests.
function v3JobOutcome(job, nodeObjectId) {
    let j = job || {};
    let res = (j.result && typeof j.result === 'object') ? j.result : {};
    let nodes = Array.isArray(res.nodes) ? res.nodes : [];
    let outcome = null;
    if (nodeObjectId) outcome = nodes.find(function (n) { return n && n.nodeObjectId === nodeObjectId; }) || null;
    if (!outcome && !nodeObjectId && nodes.length === 1) outcome = nodes[0];
    let jobStatus = String(j.status || '').toLowerCase();
    let nodeStatus = (outcome && outcome.status != null) ? String(outcome.status).toUpperCase() : null;
    let done = nodeStatus === 'DONE' || nodeStatus === 'DONE_UNVERIFIED';
    let artifactObjectId = (outcome && outcome.artifactObjectId != null) ? outcome.artifactObjectId : null;
    let ok = jobStatus === 'completed' && done && artifactObjectId != null;
    let pinnedSkipped = nodeStatus === 'SKIPPED_PINNED';
    let error = null;
    if (pinnedSkipped) error = 'Page node ' + ((outcome && outcome.handle) || '') + ' is pinned. Unpin it first - pinning means do not replace this artifact.';
    else if (!ok) {
        error = (outcome && outcome.error) || j.error || res.error
            || ('job ' + (jobStatus || 'unknown') + ', node ' + (nodeStatus || 'unknown'));
    }
    return {
        ok: ok,
        pinnedSkipped: pinnedSkipped,
        nodeStatus: nodeStatus,
        artifactObjectId: artifactObjectId,
        reviewStatus: (outcome && outcome.reviewStatus != null) ? String(outcome.reviewStatus).toUpperCase() : null,
        autoApproved: !!(outcome && outcome.autoApproved),
        error: error
    };
}

// Pure: the sparse scene override to persist before a v3 render when a one-shot sdConfig overlay is in
// play — overlay fields first, then the scene's existing override on top (the scene's own override wins).
// Identity / schema keys are dropped and the schema key re-added so the backend's parseOverride accepts
// it. Returns the JSON string, or null when there is nothing to persist. Exported for tests.
function mergeSceneOverlay(overlay, existingOverride) {
    let skip = new Set(SD_CONFIG_IDENTITY.concat([am7model.jsonModelKey]));
    let out = {};
    Object.keys(overlay || {}).forEach(function (k) {
        if (skip.has(k)) return;
        let v = overlay[k];
        if (v === undefined || v === null) return;
        out[k] = v;
    });
    let prev = parseConfigOverride(existingOverride);
    if (prev) {
        Object.keys(prev).forEach(function (k) {
            if (skip.has(k) || prev[k] === undefined) return;
            out[k] = prev[k];
        });
    }
    if (!Object.keys(out).length) return null;
    out[am7model.jsonModelKey] = 'olio.sd.config';
    return JSON.stringify(out);
}

// ── Per-scene prompt / analysis (prompt & analysis ONLY — neither renders an SD image) ─────────
// The review/edit view exposes two per-page buttons that operate on a SCENE (not its source poem):
//   1) Regenerate landscape prompt — re-derives the page's SD prompt via the LLM.
//   2) Analyze — re-derives the page's mood from its own stanza.
// Both deliberately avoid the poem-level POST /analyze/{poemObjectId} endpoint: a ChapBook scene keeps
// no link back to the poem it was chunked from. Both accept an optional chatConfig NAME and both can
// 503 when the org has no usable chat config — the thrown Error carries `e.status` so the caller can
// surface that distinctly instead of silently no-oping.

// Regenerate ONE scene's landscape (SD) prompt via the LLM — prompt ONLY, no image is produced.
// Contract: POST /rest/olio/chap-book/scene/{sceneObjectId}/prompt/regenerate, body { chatConfig? },
// 200 → { sdPrompt: "<new prompt>", promptLocked: false, updated, compositionUpdated, sceneUpdated[, compositionObjectId][, error] }
// — the prompt-write shape (see promptWriteOutcome): the page composition (the authority since P4-10) and
// the scene mirror are reported separately; a refused scene mirror is a 200 with sceneUpdated:false + error.
async function regenerateScenePrompt(sceneObjectId, chatConfigName) {
    let body = {};
    if (chatConfigName) body.chatConfig = chatConfigName;
    let resp = await fetch(cbBase() + '/scene/' + sceneObjectId + '/prompt/regenerate', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        credentials: 'include',
        body: JSON.stringify(body)
    });
    if (!resp.ok) {
        let err = null;
        try { err = await resp.json(); } catch (_) {}
        let e = new Error('Regenerate prompt failed: ' + ((err && err.error) || resp.status));
        e.status = resp.status;
        e.body = err;
        throw e;
    }
    return (await resp.json()) || {};
}

// Classify a prompt-write body ({ updated, compositionUpdated, sceneUpdated, promptLocked[, compositionObjectId][, error] })
// from PUT …/prompt or POST …/prompt/regenerate into the toast to show. Both routes answer 200 for every
// outcome, so the flags decide: updated:false → nothing landed (error; the prompt stays dirty). Since P4-10
// the page composition is the authority and `updated` means it was written (`compositionUpdated` is its
// alias); `sceneUpdated:false` means the scene mirror was refused — a warn naming the scene copy, with the
// server's reason verbatim. The pre-P4-10 shape (compositionUpdated:false) still reads as a warn naming the
// composition so an older server is never read as success. Absent flags (an empty body) read as success so
// a missing key never fabricates a failure. `verb` is 'saved' or 'regenerated'.
function promptWriteOutcome(res, verb) {
    res = res || {};
    verb = verb || 'saved';
    let reason = res.error ? ': ' + res.error : '';
    if (res.updated === false) return { level: 'error', message: 'Prompt was not ' + verb + reason };
    if (res.compositionUpdated === false) {
        return { level: 'warn', message: 'Prompt ' + verb + ', composition not updated' + reason };
    }
    if (res.sceneUpdated === false || res.error) {
        return { level: 'warn', message: 'Prompt ' + verb + ', scene copy not updated' + reason };
    }
    return { level: 'success', message: 'Prompt ' + verb };
}

// Analyze ONE scene's stanza to (re)derive its mood — analysis ONLY, no image is produced.
// Contract: POST /rest/olio/chap-book/scene/{sceneObjectId}/analyze, body { chatConfig? },
// 200 → { success: true, mood: "<mood>" }.
async function analyzeScene(sceneObjectId, chatConfigName) {
    let body = {};
    if (chatConfigName) body.chatConfig = chatConfigName;
    let resp = await fetch(cbBase() + '/scene/' + sceneObjectId + '/analyze', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        credentials: 'include',
        body: JSON.stringify(body)
    });
    if (!resp.ok) {
        let err = null;
        try { err = await resp.json(); } catch (_) {}
        let e = new Error('Analyze scene failed: ' + ((err && err.error) || resp.status));
        e.status = resp.status;
        e.body = err;
        throw e;
    }
    return (await resp.json()) || {};
}

// Issue 7 / FIX A: resolve the DEFAULT chat config name for LLM-based landscape prompt
// generation. The old behavior blindly returned results[0].name from an org-wide search — a
// random USER-owned config with no owner filter and no user choice. Instead, prefer a SYSTEM
// library config (contentAnalysis, then generalChat) via LLMConnector — the same system-library
// resolution PB2's wizard uses — and only fall back to an org-wide search that prefers a
// /Library/ config over an arbitrary user one. The user can always override via the picker
// (renderChatConfigRef); this function only supplies the auto-default when they have not.
// The names and the lookup loop are components/pbChatConfig.js's (P10-D 4, §6.C 267 d), shared with the
// PB board, the Locations panel and the PB wizard; only the ChapBook library priming stays here.
async function resolveSystemChatConfig() {
    try { await LLMConnector.ensureLibrary(); } catch (_) {}
    try { await LLMConnector.initPromptLibrary(); } catch (_) {}
    return resolveDefaultChatConfig();
}

async function fetchDefaultChatConfigName() {
    // 1) Prefer a system library config (contentAnalysis → generalChat).
    let sys = await resolveSystemChatConfig();
    if (sys && sys.name) return sys.name;
    // 2) Fall back to an org-wide search, preferring a /Library/-scoped config over an
    //    arbitrary user-owned one rather than taking results[0] blindly.
    try {
        let resp = await fetch(applicationPath + '/rest/model/search', {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            credentials: 'include',
            body: JSON.stringify({
                schema: 'io.query',
                type: 'olio.llm.chatConfig',
                cache: false,
                request: ['id', 'objectId', 'name', 'groupPath', 'organizationId', 'ownerId'],
                fields: page?.user?.organizationId
                    ? [{ name: 'organizationId', comparator: 'equals', value: page.user.organizationId }]
                    : []
            })
        });
        if (!resp.ok) return null;
        let arr = await resp.json();
        if (!Array.isArray(arr) || !arr.length) return null;
        let lib = arr.find(function (c) { return c && typeof c.groupPath === 'string' && c.groupPath.indexOf('/Library') === 0; });
        let pick = lib || arr[0];
        return pick && pick.name ? pick.name : null;
    } catch (e) {
        return null;
    }
}

async function importPoemsFromSources(sources) {
    let body = { sources: sources };
    let resp = await fetch(cbBase() + '/poems', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        credentials: 'include',
        body: JSON.stringify(body)
    });
    if (!resp.ok) throw new Error('Import failed: ' + resp.status);
    return resp.json();
}

async function deletePoem(poemObjectId) {
    let resp = await fetch(applicationPath + '/rest/model/olio.cb.poem/' + poemObjectId, {
        method: 'DELETE',
        credentials: 'include'
    });
    if (!resp.ok) throw new Error('Delete poem failed: ' + resp.status);
}

// ── renderChapBookPage — landscape page with text overlay ─────────────

// Convert a #RRGGBB (or #RGB) hex color to an rgba() string at the given 0-1 alpha. Non-hex input
// (already-rgba, named colors) is returned as-is. Used so a chosen panel bg color keeps its
// configured translucency instead of rendering fully opaque.
function hexToRgba(color, alpha) {
    if (!color || typeof color !== 'string') return 'rgba(0,0,0,' + alpha + ')';
    let h = color.trim();
    if (h[0] !== '#') return color;
    h = h.slice(1);
    if (h.length === 3) h = h[0] + h[0] + h[1] + h[1] + h[2] + h[2];
    if (h.length !== 6) return color;
    let r = parseInt(h.slice(0, 2), 16);
    let g = parseInt(h.slice(2, 4), 16);
    let b = parseInt(h.slice(4, 6), 16);
    if (isNaN(r) || isNaN(g) || isNaN(b)) return color;
    return 'rgba(' + r + ',' + g + ',' + b + ',' + alpha + ')';
}

/**
 * Render a single ChapBook page: full-bleed landscape image with a poem stanza
 * overlaid on a semi-transparent panel. Follows the same pattern as the PB viewer
 * but tuned for portrait-prose / stanza text.
 *
 * @param {object} scene  — {imageUrl, poemStanza, blurb, title}
 * @param {number} overlayOpacity — 0–1, default 0.4 (background image dimming)
 * @param {boolean} fixPageHeight — book-level clamp flag. When true, the page is clamped to a FIXED
 *        height with overflow hidden (an overflowing poem is visually truncated, keeping print pages
 *        uniform). When false/absent (DEFAULT), the historical grow behavior (min-height:70vh) is kept
 *        exactly. Reuses the existing 70vh page-height basis rather than a new magic number.
 */
function renderChapBookPage(scene, overlayOpacity, fixPageHeight) {
    // Images are served by MediaServlet at /media/{orgDotPath}/data.data{groupPath}/{name}
    // (the canonical path-based route — there is no objectId-based /rest/resource route).
    // bookPageView supplies imageGroupPath + imageName for exactly this.
    let imageUrl = scene.imageUrl
        || ((scene.imageGroupPath && scene.imageName)
            ? applicationPath + '/media/' + am7client.dotPath(am7client.currentOrganization)
                + '/data.data' + scene.imageGroupPath + '/' + scene.imageName
            : null);
    let stanzaText = scene.poemStanza || scene.blurb || '';
    let poemTitle = scene.title || '';
    let opacity = overlayOpacity != null ? overlayOpacity : 0.4;
    // Style-aware: read the persisted per-scene style fields, falling back to the historical
    // hardcoded values (Georgia serif / white text / center / translucent-black panel) only when a
    // field is unset. This is what makes the toolbar font/color/bg/align choices actually render.
    let fontFamily = scene.pageFont || 'Georgia, serif';
    let textColor = scene.pageTextColor || 'white';
    let textAlign = scene.pageTextAlign || 'center';
    let bgColor = scene.pageBgColor || '';
    // pageBgOpacity is 0-100 percent. Unset (null/undefined) → the historical default of 40, which
    // preserves the old bg-black/bg-opacity-40 translucency. Choosing a bg color no longer forces a
    // fully-opaque panel: the color is rendered as rgba with this opacity so translucency persists.
    let bgOpacityPct = (scene.pageBgOpacity != null && scene.pageBgOpacity !== '') ? Number(scene.pageBgOpacity) : 40;
    if (isNaN(bgOpacityPct)) bgOpacityPct = 40;
    bgOpacityPct = Math.max(0, Math.min(100, bgOpacityPct));
    let stanzaStyle = 'font-family: ' + fontFamily + '; line-height: 1.9; color: ' + textColor + '; white-space: pre-wrap;';
    // Default (no chosen color) keeps black at the configured opacity; a chosen pageBgColor is
    // rendered at the same opacity via rgba so its translucency is never lost.
    let panelBg = hexToRgba(bgColor || '#000000', bgOpacityPct / 100);
    let panelClass = 'rounded p-6 max-w-xl';
    let panelStyle = 'text-align: ' + textAlign + '; background-color: ' + panelBg + ';';
    // fixPageHeight ON → clamp (fixed height + hidden overflow) so an overflowing poem is truncated;
    // OFF/absent → grow (min-height), the exact prior behavior.
    let pageSizeStyle = fixPageHeight ? 'height: 70vh; overflow: hidden' : 'min-height: 70vh';
    return m('div.relative.overflow-hidden', { style: pageSizeStyle }, [
        imageUrl ? m('img.absolute.inset-0.w-full.h-full.object-cover', {
            src: imageUrl,
            style: 'opacity: ' + opacity
        }) : null,
        m('div.relative.z-10.flex.items-center.justify-center', { style: pageSizeStyle },
            m('div', { class: panelClass, style: panelStyle }, [
                m('p', { style: stanzaStyle }, stanzaText),
                poemTitle ? m('p.text-xs.text-gray-300.mt-4', poemTitle) : null
            ])
        )
    ]);
}

// ── Poem library state ────────────────────────────────────────────────

let poems = [];
let loading = false;
let loadError = null;
let selectedIds = new Set();
let themeFilter = '';
let sortField = 'title';
let sortAsc = true;
let analyzingIds = new Set();

// Create ChapBook dialog state
let showCreateDialog = false;
let createSlug = '';
let createTitle = '';
let createMaxLines = 8;
let creating = false;
// Async creation job state. See startCreateChapBook for why creation moved off a single request.
let createJobId = null;
let createProgress = null;    // { current, total } — scenes created, from the job's progress token
let createCancelling = false;
// Issue 2b: chat config chosen (or auto-resolved) BEFORE the create request is sent, so the LLM the
// backend contacts for theme/landscape work is the user's choice rather than a deterministic default.
// { name, objectId } once chosen/resolved; null until the auto-default resolves or the user picks.
let createChatConfigRef = null;
let _createChatConfigResolving = false;

// Add Poems from Notes — multi-select + order before import
let addingPoem = false;
let pendingNotes = [];       // [{objectId, name}] — notes selected, awaiting order confirmation
let showNoteOrderDialog = false;

// Add Poem (direct text entry) dialog state
let showAddPoemDialog = false;
let addPoemTitle = '';
let addPoemAuthor = '';
let addPoemText = '';

// Create result (the last completed create / reattached create)
let lastCreatedBook = null;

// Gap 6: per-scene render progress (mirrors PB2's genProgress/sceneImageUrls maps in
// workflows/pictureBook.js). renderTotal/renderDone drive the "Rendering N/M..." button label.
let renderProgress = {};    // sceneObjectId → 'generating' | 'done' | 'error'
let renderSceneUrls = {};   // sceneObjectId → resolved media URL (page image refreshed as each completes)
let renderTotal = 0;
let renderDone = 0;

// Landscape-prompt review: resolved preview-image URL per scene for the review card. Populated on load
// from each scene's existing imageObjectId and refreshed after a single-page re-render. Edited prompt
// text is tracked directly on scene.sdPrompt (same convention as scene.title / scene.poemStanza), so no
// separate edit map is needed — reviewScenes entries are already keyed by scene objectId.
let reviewSceneImageUrls = {};   // sceneObjectId → resolved media URL for the review card preview

// Let the SD GPU recover between generations — same rationale as PB2's SCENE_COOLDOWN_MS: the
// shared hardware has hit thermal-critical under sustained back-to-back load with no cooldown.
const SCENE_COOLDOWN_MS = 5000;

function sleep(ms) {
    return new Promise(function (resolve) { setTimeout(resolve, ms); });
}

// Pre-render dialog state (Issue 8 — SD config form before render)
let showRenderDialog = false;
let pendingRenderBookId = null;
let pendingRenderCallback = null;
// SD config — mirrors pictureBook.js: uses am7sd to load saved defaults and model list
let renderSdCfg = {};
let renderSdConfigInst = null;
// P0-10d (G-32): the instance is keyed to ONE book. null = the create view (seeded from the user's
// sdcfg-default preference); a book objectId = that book's stored olio.sd.config row, or the same
// seed when the book has no row yet. Never shared across books, never carried back to create.
let renderSdConfigBookId = null;
// A server row exists for renderSdConfigBookId (→ Save sends only inst.changes; otherwise the whole
// seeded entity is PUT on first save/render, because the server render path has no sdcfg-default tier).
let renderSdConfigStored = false;
// { key, message } when GET .../settings failed for a book: the panel shows the error + Retry instead
// of seeding, because a seed published over an unknown server state would be PUT whole on first save.
let renderSdConfigLoadError = null;
let renderSdModelList = [];
let renderSdLoraList = [];
let _renderSdModelsLoaded = false;
let _renderSdLorasFetched = false;
let _renderSdConfigPromise = null;
let _renderSdConfigPromiseKey = null;
// Monotonic build token: only the newest build may publish or clear the in-flight promise. A key
// cannot serve as that token because null is both the create-view key and "nothing in flight".
let _renderSdConfigBuild = 0;
// FIX A: user-selected (or auto-resolved) chat config for LLM landscape-prompt generation.
// { name, objectId } once chosen/resolved; null until the auto-default resolves or the user picks.
let renderChatConfigRef = null;
let _renderChatConfigResolving = false;

// ── Shared ChapBookConfig panel state ─────────────────────────────────
// One collapsible panel is rendered at the TOP of all three views (create / review / read). It holds
// the design-time settings (theme filter, max lines per page, fixed-page-height toggle, default chat &
// SD config), the poem queue (moved out of the library body), and the primary actions. Expanded by
// default so the queue and settings are immediately visible.
let configPanelExpanded = true;
let configSdExpanded = false;
// P10-C 2: the poem queue inside the panel is its own collapsible sub-section, keyed by the view that
// mounted the panel. It lists EVERY library poem (200+ rows for a working user), so expanded on the
// review / read views it pushed the scene cards and the reader thousands of px below the fold right
// after a create ("after analysis, the edit view is on the bottom"). Expanded only where picking
// poems is the point (create); the user's toggle is remembered per view for the session.
let configQueueExpandedByMode = { create: true, review: false, read: false };
// The panel's DEFAULT chat config — seeds per-page Analyze / Regenerate-prompt and render. Distinct
// from createChatConfigRef (create-dialog scoped) and renderChatConfigRef (render-dialog scoped).
// { name, objectId } once chosen/resolved; null until the auto-default resolves or the user picks.
let configChatConfigRef = null;
let _configChatConfigResolving = false;

// Role-check warning (Issue 9)
let roleWarning = false;

// My ChapBooks list state
let myBooks = [];
let myBooksLoading = false;
let myBooksError = null;

// ── Helpers ───────────────────────────────────────────────────────────

function slugify(name) {
    return (name || '').toLowerCase()
        .replace(/[^a-z0-9]+/g, '-')
        .replace(/^-+|-+$/g, '')
        .substring(0, 64) || 'chapbook-' + Date.now().toString(36);
}

// ── D6 role gate (mirrors pictureBook.js buildActions(): roleWarning = !(pbRoles && pbRoles.user)) ──
// The AccountUsers ("user") role is required to create/analyze/render ChapBook content. Without it
// the feature's mutating actions are BLOCKED (button `disabled`), not merely warned — matching the
// PB2 wizard, which disables Extract/Continue on the same predicate. Pure + exported for unit tests.
function lacksUserRole(ctx) {
    return !(ctx && ctx.roles && ctx.roles.user);
}

// ── D5 Analyze-button persistence (mirrors pictureBook.js "re-derive persisted state on oninit") ──
// The backend keeps no book↔poem link (poems become olio.pb.scene stanza chunks) and the book is
// owned by the olio principal — the client cannot PATCH an attribute onto it — so, like the PB2
// reader which re-loads all state from the persisted record by objectId, the reader re-derives the
// source poem ids on every init from durable localStorage rather than carrying them in module memory.
// `store` is injectable so this stays testable without a DOM.
function cbPoemIdsKey(bookObjectId) { return 'cb-poemids-' + bookObjectId; }

function persistReaderPoemIds(bookObjectId, ids, store) {
    store = store || (typeof localStorage !== 'undefined' ? localStorage : null);
    if (!store || !bookObjectId || !Array.isArray(ids)) return;
    try { store.setItem(cbPoemIdsKey(bookObjectId), JSON.stringify(ids)); } catch (_) {}
}

function loadPersistedReaderPoemIds(bookObjectId, store) {
    store = store || (typeof localStorage !== 'undefined' ? localStorage : null);
    if (!store || !bookObjectId) return [];
    try {
        let raw = store.getItem(cbPoemIdsKey(bookObjectId));
        let parsed = raw ? JSON.parse(raw) : null;
        return Array.isArray(parsed) ? parsed : [];
    } catch (_) { return []; }
}

async function loadPoems() {
    loading = true;
    loadError = null;
    m.redraw();
    try {
        let result = await fetchPoems(themeFilter || null);
        poems = Array.isArray(result) ? result : [];
    } catch (e) {
        loadError = e.message || 'Failed to load';
        poems = [];
    }
    loading = false;
    m.redraw();
}

function sortedPoems() {
    let list = poems.slice();
    list.sort(function (a, b) {
        let av = (a[sortField] || '').toString().toLowerCase();
        let bv = (b[sortField] || '').toString().toLowerCase();
        if (av < bv) return sortAsc ? -1 : 1;
        if (av > bv) return sortAsc ? 1 : -1;
        return 0;
    });
    return list;
}

function filteredPoems() {
    let list = sortedPoems();
    if (themeFilter) {
        let f = themeFilter.toLowerCase();
        list = list.filter(function (p) {
            return (p.theme || '').toLowerCase().indexOf(f) >= 0 ||
                   (p.title || '').toLowerCase().indexOf(f) >= 0;
        });
    }
    return list;
}

function thSort(field) {
    if (sortField === field) {
        sortAsc = !sortAsc;
    } else {
        sortField = field;
        sortAsc = true;
    }
}

function thClass(field) {
    let base = 'px-3 py-2 text-left text-xs font-medium text-gray-500 dark:text-gray-400 uppercase tracking-wide cursor-pointer select-none hover:text-gray-800 dark:hover:text-gray-200';
    if (sortField === field) base += ' text-blue-600 dark:text-blue-400';
    return base;
}

function sortIndicator(field) {
    if (sortField !== field) return null;
    return m('span', { class: 'ml-1 material-symbols-outlined', style: 'font-size:12px;vertical-align:middle' },
        sortAsc ? 'arrow_upward' : 'arrow_downward');
}

// ── Create dialog ─────────────────────────────────────────────────────

// Issue 2b: resolve the auto-default chat config for the create dialog, unless the user already
// picked one. Prefers a SYSTEM library config (contentAnalysis → generalChat) via a library lookup
// only — NO LLM call. Does NOT overwrite a user pick. Purely advisory: if it hasn't finished and the
// user picked nothing, the backend still applies its deterministic default at create time.
function ensureCreateChatConfigDefault() {
    if (createChatConfigRef || _createChatConfigResolving) return;
    _createChatConfigResolving = true;
    resolveSystemChatConfig().then(function (rec) {
        _createChatConfigResolving = false;
        if (rec && rec.name && !createChatConfigRef) {
            createChatConfigRef = { name: rec.name, objectId: rec.objectId };
            m.redraw();
        }
    }).catch(function () { _createChatConfigResolving = false; });
}

function openCreateDialog() {
    // Pre-fill title from first selected poem
    let first = poems.find(function (p) { return selectedIds.has(p.objectId); });
    createTitle = first ? (first.title || '') : '';
    createSlug = slugify(createTitle);
    createMaxLines = 8;
    // Issue 2b: fresh chat-config resolution per open (auto-default; user can override via picker).
    createChatConfigRef = null;
    _createChatConfigResolving = false;
    ensureCreateChatConfigDefault();
    showCreateDialog = true;
    // Reattach to a creation already running for this slug rather than offering to start a second
    // one. That matters more here than in the picture-book wizard: two runs on the SAME slug is
    // precisely what leaves residual scenes colliding on the unique (name, groupId,
    // organizationId) index, which surfaces as the "BLANK book" 500. Not awaited — it resolves
    // only when the run finishes, and the dialog has to open now.
    if (createSlug) reattachCreateChapBook(createSlug);
    m.redraw();
}

function closeCreateDialog() {
    showCreateDialog = false;
    m.redraw();
}

function openSourcePicker(sourceType) {
    let isData = sourceType === 'data.data';
    ObjectPicker.open({
        type: sourceType,
        title: 'Select ' + (isData ? 'data objects' : 'notes') + ' to import as poems (use checkboxes, then ✓)',
        multiSelect: true,
        onSelect: function (items) {
            if (!items || !items.length) return;
            pendingNotes = items.map(function (it) {
                return { objectId: it.objectId, name: it.name || 'Untitled', sourceType: sourceType };
            });
            showNoteOrderDialog = true;
            m.redraw();
        }
    });
}

function moveNoteUp(idx) {
    if (idx <= 0) return;
    let tmp = pendingNotes[idx - 1];
    pendingNotes[idx - 1] = pendingNotes[idx];
    pendingNotes[idx] = tmp;
    m.redraw();
}

function moveNoteDown(idx) {
    if (idx >= pendingNotes.length - 1) return;
    let tmp = pendingNotes[idx + 1];
    pendingNotes[idx + 1] = pendingNotes[idx];
    pendingNotes[idx] = tmp;
    m.redraw();
}

function removeNote(idx) {
    pendingNotes.splice(idx, 1);
    if (!pendingNotes.length) showNoteOrderDialog = false;
    m.redraw();
}

async function doImportNotes() {
    if (!pendingNotes.length) return;
    addingPoem = true;
    showNoteOrderDialog = false;
    m.redraw();
    let sources = pendingNotes.map(function (n) {
        return { type: n.sourceType, objectId: n.objectId, title: n.name };
    });
    let toImport = pendingNotes.length;
    pendingNotes = [];
    try {
        let result = await importPoemsFromSources(sources);
        let imported = (result.poems || []).length;
        if (imported) {
            page.toast('success', 'Imported ' + imported + ' of ' + toImport + ' poem(s)');
            await loadPoems();
            // Auto-select the newly imported poems so "Create ChapBook" button appears immediately.
            // Reset first so prior selections don't accumulate on top of the new batch.
            selectedIds = new Set();
            let newIds = (result.poems || []).map(function (p) { return p.objectId; }).filter(Boolean);
            newIds.forEach(function (id) { selectedIds.add(id); });
        } else if (!result.errors || !result.errors.length) {
            page.toast('warn', 'No poems were imported');
        }
        if (result.errors && result.errors.length) {
            page.toast('error', result.errors.join('; '));
        }
    } catch (e) {
        page.toast('error', 'Import failed: ' + (e.message || ''));
    }
    addingPoem = false;
    m.redraw();
}

async function doAddPoem() {
    if (!addPoemTitle.trim()) {
        page.toast('warn', 'Title is required');
        return;
    }
    if (!addPoemText.trim()) {
        page.toast('warn', 'Poem text is required');
        return;
    }
    addingPoem = true;
    m.redraw();
    try {
        await createPoem(addPoemTitle.trim(), addPoemAuthor.trim() || null, addPoemText.trim());
        page.toast('success', 'Poem added: ' + addPoemTitle.trim());
        showAddPoemDialog = false;
        addPoemTitle = '';
        addPoemAuthor = '';
        addPoemText = '';
        await loadPoems();
    } catch (e) {
        page.toast('error', 'Failed to add poem: ' + (e.message || ''));
    }
    addingPoem = false;
    m.redraw();
}

function loadRenderSdModels() {
    if (_renderSdModelsLoaded && renderSdModelList.length) return;
    _renderSdModelsLoaded = true;
    am7sd.fetchModels().then(function (list) {
        renderSdModelList = Array.isArray(list) ? list : [];
        // A failed/empty first fetch must not lock the panel into the text fallback forever:
        // clear the guard so the next dialog open re-attempts the catalog load.
        if (!renderSdModelList.length) _renderSdModelsLoaded = false;
        m.redraw();
    }).catch(function () { renderSdModelList = []; _renderSdModelsLoaded = false; m.redraw(); });
}

function loadRenderSdLoras() {
    if (_renderSdLorasFetched && renderSdLoraList.length) return;
    _renderSdLorasFetched = true;
    am7sd.fetchLoras().then(function (list) {
        renderSdLoraList = Array.isArray(list) ? list : [];
        if (!renderSdLoraList.length) _renderSdLorasFetched = false;
        m.redraw();
    }).catch(function () { renderSdLoraList = []; _renderSdLorasFetched = false; m.redraw(); });
}

// FIX B: seed the render dialog's SD config EXACTLY like PB2's ensureSdConfig (pictureBook.js).
// Two prior defects addressed here:
//   1) Wrong Model value in the <select>: the old strip removed only a partial identity set and
//      set entity.schema literally; mirroring PB2 (strip the full SD_CONFIG_IDENTITY, use
//      am7model.newPrimitive fallback, key on am7model.jsonModelKey) makes the selected option ===
//      the saved default (sdcfg-default.model) when the dialog opens.
//   2) Stuck "Loading SD configuration…" on retry: _renderSdConfigPromise cached a resolved-null
//      promise on any failure, so a second open returned that null forever. Reset it to null when
//      the attempt did not yield an instance, so the next open re-attempts.
// P0-10d (G-32): the instance is now KEYED by book (renderSdConfigBookId). For a book key the entity
// comes from the book's stored row (GET .../settings) when one exists; otherwise — and always for the
// create view (key null) — from the user's sdcfg-default seed. A build for a different key than the
// current instance replaces it; a build superseded by a newer build before it finishes is discarded.
// A FAILED GET never seeds: the panel shows the error + Retry and renders use the server's stored row.

// The user's default olio.sd.config entity: saved sdcfg-default preference → server template
// (am7sd.buildEntity) → bare primitive. Identity stripped. Used ONLY by ensureRenderSdConfig.
async function seedDefaultSdEntity() {
    let savedConfig = null;
    try {
        savedConfig = await am7sd.loadConfig('sdcfg-default', '~/Data/.preferences');
    } catch (e) { /* non-fatal — fall through to buildEntity */ }
    let entity;
    if (savedConfig) {
        entity = Object.assign({}, savedConfig);
    } else {
        entity = await am7sd.buildEntity();
        if (!entity) entity = am7model.newPrimitive('olio.sd.config');
    }
    SD_CONFIG_IDENTITY.forEach(function (k) { delete entity[k]; });
    return entity;
}

function ensureRenderSdConfig(bookObjectId) {
    let key = bookObjectId || null;
    if (renderSdConfigInst && renderSdConfigBookId === key) return Promise.resolve(renderSdConfigInst);
    if (_renderSdConfigPromise && _renderSdConfigPromiseKey === key) return _renderSdConfigPromise;
    // A different key: drop the previous book's instance so the panels show the spinner (not another
    // book's values) until this build lands, and so a stale Save cannot target the wrong book.
    if (renderSdConfigInst && renderSdConfigBookId !== key) {
        renderSdConfigInst = null;
        renderSdConfigStored = false;
    }
    renderSdConfigLoadError = null;
    _renderSdConfigPromiseKey = key;
    let build = ++_renderSdConfigBuild;
    let promise = (async function () {
        let inst = null;
        let loadError = null;
        try {
            let entity = null;
            let stored = false;
            if (key) {
                let row = null;
                try {
                    row = await getBookSettings(key);
                } catch (e) {
                    // A failed GET is NOT "no row": the server state is unknown, and seeding here would
                    // let the next Save/Render PUT the whole seed over a real stored row.
                    loadError = e;
                }
                if (row) {
                    entity = Object.assign({}, row);
                    SD_CONFIG_IDENTITY.concat(BOOK_SD_CONFIG_SKIP).forEach(function (k) { delete entity[k]; });
                    stored = true;
                }
            }
            if (!loadError) {
                if (!entity) entity = await seedDefaultSdEntity();
                if (!entity[am7model.jsonModelKey]) entity[am7model.jsonModelKey] = 'olio.sd.config';
            }
            // Only the newest build may publish; an older one that settles later is discarded.
            if (build === _renderSdConfigBuild) {
                if (loadError) {
                    let message = loadError.message || String(loadError);
                    console.warn('[ChapBook] Failed to load book image settings:', loadError);
                    renderSdConfigLoadError = { key: key, message: message };
                    page.toast('warn', 'Could not load book image settings: ' + message);
                } else {
                    inst = am7model.prepareInstance(entity, am7model.forms.sdConfig);
                    inst.resetChanges();
                    renderSdConfigInst = inst;
                    renderSdConfigBookId = key;
                    renderSdConfigStored = stored;
                    renderSdConfigLoadError = null;
                }
            }
        } catch (e) {
            console.warn('[ChapBook] Failed to build SD config:', e);
        }
        // Stuck-spinner fix: the in-flight promise only dedupes concurrent callers. Once settled, the
        // instance (when built) is the memo; when the attempt did not yield an instance, clearing the
        // promise lets a subsequent open (or the panel's Retry) re-attempt instead of returning this
        // resolved-null forever.
        if (build === _renderSdConfigBuild) {
            _renderSdConfigPromise = null;
            _renderSdConfigPromiseKey = null;
        }
        m.redraw();
        return inst;
    })();
    _renderSdConfigPromise = promise;
    return promise;
}

// Placeholder for the three book-SD panel sites while no instance is published for `key`: the load
// error with a Retry (which re-runs ensureRenderSdConfig, since a failed build leaves no memo), or the
// loading spinner.
function renderSdConfigPlaceholder(key, sizeClass) {
    let err = renderSdConfigLoadError && renderSdConfigLoadError.key === (key || null) ? renderSdConfigLoadError : null;
    if (err) {
        return m('div', { class: 'flex items-center gap-2 ' + sizeClass + ' text-amber-700 dark:text-amber-400 py-2', 'data-testid': 'cb-book-sd-load-error' }, [
            m('span', { class: 'material-symbols-outlined text-base' }, 'warning'),
            m('span', 'Could not load book image settings: ' + err.message),
            m('button', {
                'data-testid': 'cb-book-sd-retry',
                class: 'px-2 py-0.5 rounded border border-amber-600 hover:bg-amber-50 dark:hover:bg-amber-900/30',
                onclick: function () { ensureRenderSdConfig(key || null); m.redraw(); }
            }, 'Retry')
        ]);
    }
    return m('div', { class: 'flex items-center gap-2 ' + sizeClass + ' text-gray-500 py-4' }, [
        m('span', { class: 'material-symbols-outlined text-base animate-spin' }, 'progress_activity'),
        'Loading SD configuration…'
    ]);
}

// The SPARSE book-level olio.sd.config to put on the wire. Unstored book (no server row yet): every
// non-null entity field, so the seeded defaults the dialog SHOWS become what the server render USES.
// Stored book: only the fields the user changed through inst.api (inst.changes). The skip list mirrors
// PbBookUtil.BOOK_SD_CONFIG_SKIP + SDUtil.SD_OVERRIDE_SKIP and exists only to keep the wire sparse —
// the server stays authoritative. Returns null when there is nothing to send. Pure; exported for tests.
function computeBookSdDelta(inst, stored) {
    if (!inst || !inst.entity) return null;
    let skip = new Set(SD_CONFIG_IDENTITY.concat(BOOK_SD_CONFIG_SKIP, [am7model.jsonModelKey]));
    let entity = inst.entity;
    let keys = stored ? Array.from(new Set(inst.changes || [])) : Object.keys(entity);
    let delta = {};
    keys.forEach(function (k) {
        if (skip.has(k)) return;
        let v = entity[k];
        if (v === undefined || v === null) return;
        delta[k] = v;
    });
    if (!Object.keys(delta).length) return null;
    delta[am7model.jsonModelKey] = 'olio.sd.config';
    return delta;
}

// Persist the book-level SD config (explicit Save buttons + render sync). Resolves true when there was
// nothing to send or the PUT succeeded; PUT errors propagate to the caller.
async function saveBookSdConfig(bookObjectId) {
    let key = bookObjectId || null;
    let inst = await ensureRenderSdConfig(key);
    let delta = computeBookSdDelta(inst, renderSdConfigStored && renderSdConfigBookId === key);
    if (!delta) return true;
    await putBookSettings(key, delta);
    inst.resetChanges();
    if (renderSdConfigBookId === key) renderSdConfigStored = true;
    page.toast('success', 'Book image settings saved');
    m.redraw();
    return true;
}

// Before any render: persist pending book-level SD changes so the server render path (schema defaults →
// stored book row → client overlay → scene override; NO sdcfg-default tier) uses what the dialog shows.
// Returns { sdConfig }: null once saved (the stored row carries it), or the sparse delta as a one-shot
// render overlay when the save failed (so the render still honours the dialog values).
async function syncBookSdConfigForRender(bookObjectId) {
    let inst = await ensureRenderSdConfig(bookObjectId);
    let delta = computeBookSdDelta(inst, renderSdConfigStored);
    if (!delta) return { sdConfig: null };
    try {
        await saveBookSdConfig(bookObjectId);
        return { sdConfig: null };
    } catch (e) {
        page.toast('warn', 'Book image settings could not be saved; rendering with the dialog values: ' + (e.message || ''));
        return { sdConfig: delta };
    }
}

// FIX A: resolve the auto-default chat config for the render dialog, unless the user already
// picked one. Prefers a SYSTEM library config (contentAnalysis → generalChat); does NOT overwrite
// a user pick. Purely advisory — the confirm handler re-resolves if this hasn't finished yet.
function ensureRenderChatConfigDefault() {
    if (renderChatConfigRef || _renderChatConfigResolving) return;
    _renderChatConfigResolving = true;
    resolveSystemChatConfig().then(function (rec) {
        _renderChatConfigResolving = false;
        if (rec && rec.name && !renderChatConfigRef) {
            renderChatConfigRef = { name: rec.name, objectId: rec.objectId };
            m.redraw();
        }
    }).catch(function () { _renderChatConfigResolving = false; });
}

// Resolve the shared config panel's DEFAULT chat config (contentAnalysis → generalChat), unless the
// user already picked one. Same advisory, library-only (NO LLM call) resolution the create/render
// dialogs use; the per-page Analyze / Regenerate-prompt buttons fall back to it.
function ensureConfigChatConfigDefault() {
    if (configChatConfigRef || _configChatConfigResolving) return;
    _configChatConfigResolving = true;
    resolveSystemChatConfig().then(function (rec) {
        _configChatConfigResolving = false;
        if (rec && rec.name && !configChatConfigRef) {
            configChatConfigRef = { name: rec.name, objectId: rec.objectId };
            m.redraw();
        }
    }).catch(function () { _configChatConfigResolving = false; });
}

// The chat config the ChapBook screens carry: the panel's explicit/resolved default, then any render-dialog
// or create-dialog pick, else null. {name, objectId} (objectId may be null). Pure.
function effectiveChatConfigRef() {
    let ref = (configChatConfigRef && configChatConfigRef.name && configChatConfigRef)
        || (renderChatConfigRef && renderChatConfigRef.name && renderChatConfigRef)
        || (createChatConfigRef && createChatConfigRef.name && createChatConfigRef)
        || null;
    return ref ? { name: ref.name, objectId: ref.objectId != null ? ref.objectId : null } : null;
}

// The chat-config NAME to send with per-page Analyze / Regenerate-prompt requests (effectiveChatConfigRef's
// name), else null (backend then applies its own deterministic default). Exported for unit tests. Pure.
function effectiveChatConfigName() {
    let ref = effectiveChatConfigRef();
    return ref ? ref.name : null;
}

// P9-8 (240 d): is this book a ChapBook this session knows — the one open in the reader or the review, or one
// of My ChapBooks? (olio.pb.book carries no chatConfig field and the covers board is a PictureBook route, so
// the board cannot tell a ChapBook from a PictureBook by itself.)
function isSessionChapBook(bookObjectId) {
    if (!bookObjectId) return false;
    if (bookObjectId === readerBookObjectId || bookObjectId === reviewBookObjectId) return true;
    return myBooks.some(function (b) { return b && b.objectId === bookObjectId; });
}

// P9-8 (240 d): the chat config the compose board's cover mode should open with for a ChapBook — the config the
// ChapBook's own panel / render / create flows carry (effectiveChatConfigRef) — or null for any other book, so the
// board falls back to its library default. Registered with the shared workflow layer at load (the ChapBook
// feature is gated and lazily loaded, so the board never imports this file).
function chapBookCarriedChatConfig(bookObjectId) {
    return isSessionChapBook(bookObjectId) ? effectiveChatConfigRef() : null;
}
registerBookChatConfigProvider(chapBookCarriedChatConfig);

// Issue 8: open the pre-render SD config dialog; callback is invoked on confirm.
function openRenderConfigDialog(bookObjectId, callback) {
    pendingRenderBookId = bookObjectId;
    pendingRenderCallback = callback || null;
    showRenderDialog = true;
    // FIX A: fresh chat-config resolution per open (auto-default; user can override via picker).
    renderChatConfigRef = null;
    _renderChatConfigResolving = false;
    loadRenderSdModels();
    loadRenderSdLoras();
    ensureRenderSdConfig(bookObjectId);
    ensureRenderChatConfigDefault();
    m.redraw();
}

// Issue 7+8: confirm handler — fetch default chatConfig name then call the pending callback.
async function doRenderFromDialog() {
    if (!pendingRenderBookId) return;
    showRenderDialog = false;
    let bookId = pendingRenderBookId;
    let cb = pendingRenderCallback;
    pendingRenderBookId = null;
    pendingRenderCallback = null;
    m.redraw();
    // P0-10d: persist the dialog's book-level SD config to the book first (the server render reads the
    // stored row); only when that save fails is the sparse delta sent as a one-shot render overlay.
    let { sdConfig } = await syncBookSdConfigForRender(bookId);
    let sdCfg = sdConfig || {};
    // FIX A: use the user's chosen config if any; otherwise the resolved system default; otherwise
    // resolve one now (the auto-default kickoff may not have finished when the user clicked Render).
    let chatConfigName = (renderChatConfigRef && renderChatConfigRef.name)
        ? renderChatConfigRef.name
        : await fetchDefaultChatConfigName();
    if (!chatConfigName) {
        page.toast('warn', 'No chat config found — landscape prompts will use stored values');
    }
    if (cb) await cb(bookId, chatConfigName, sdCfg);
}

// Issue 8: pre-render SD config dialog rendered in both PoemLibrary and ChapBookReader views.
function renderRenderDialog() {
    if (!showRenderDialog) return null;
    return m('div', {
        class: 'fixed inset-0 z-50 flex items-center justify-center bg-black bg-opacity-50',
        onclick: function (e) { if (e.target === e.currentTarget) { showRenderDialog = false; m.redraw(); } }
    },
        m('div', { class: 'bg-white dark:bg-gray-900 rounded-lg shadow-xl p-6 w-full max-w-2xl mx-4 max-h-[90vh] overflow-y-auto' }, [
            m('div', { class: 'flex items-center justify-between mb-4' }, [
                m('h3', { class: 'text-lg font-semibold dark:text-white flex items-center gap-2' }, [
                    m('span', { class: 'material-symbols-outlined text-orange-500' }, 'image'),
                    'Render Settings'
                ]),
                m('button', {
                    class: 'text-gray-400 hover:text-gray-600 dark:hover:text-gray-200',
                    onclick: function () { showRenderDialog = false; m.redraw(); }
                }, m('span', { class: 'material-symbols-outlined' }, 'close'))
            ]),
            m('p', { class: 'text-xs text-gray-500 dark:text-gray-400 mb-4' },
                'Adjust SD settings before rendering. The chat config drives LLM landscape-prompt generation.'),
            // FIX A: visible Chat Config control — opens the library picker (system + accessible
            // chat configs), shows the chosen/auto-resolved name, and the chosen name is sent as the
            // chatConfig field on the render POSTs (via doRenderFromDialog → renderChapBookScenes).
            m('div', { class: 'mb-4' }, renderChatConfigControl({
                stacked: true, testid: 'cb-render-chatconfig', ref: renderChatConfigRef, resolving: _renderChatConfigResolving,
                onPick: function (ref) { renderChatConfigRef = ref; m.redraw(); }
            })),
            renderSdConfigInst
                ? m(SdConfigPanel, {
                    inst: renderSdConfigInst,
                    models: renderSdModelList,
                    loras: renderSdLoraList,
                    onChange: function () { m.redraw(); }
                })
                : renderSdConfigPlaceholder(pendingRenderBookId, 'text-sm'),
            m('div', { class: 'flex justify-end gap-2 mt-4' }, [
                m('button', {
                    class: 'px-3 py-1.5 rounded border border-gray-300 dark:border-gray-600 text-sm dark:text-white hover:bg-gray-50 dark:hover:bg-gray-800',
                    onclick: function () { showRenderDialog = false; m.redraw(); }
                }, 'Cancel'),
                // P0-10d: explicit save of the book-level SD config (Render also saves it first).
                m('button', {
                    'data-testid': 'cb-dialog-save-book-sd',
                    class: 'px-3 py-1.5 rounded border border-gray-300 dark:border-gray-600 text-sm dark:text-white hover:bg-gray-50 dark:hover:bg-gray-800 disabled:opacity-40 flex items-center gap-1',
                    disabled: roleWarning || computeBookSdDelta(renderSdConfigInst, renderSdConfigStored) == null,
                    onclick: function () {
                        let id = pendingRenderBookId;
                        saveBookSdConfig(id).catch(function (e) {
                            page.toast('error', 'Failed to save book image settings: ' + (e.message || ''));
                        });
                    }
                }, [
                    m('span', { class: 'material-symbols-outlined', style: 'font-size:16px;vertical-align:middle' }, 'save'),
                    ' Save settings'
                ]),
                m('button', {
                    class: 'px-4 py-1.5 rounded bg-orange-600 text-white text-sm hover:bg-orange-700 flex items-center gap-1',
                    onclick: doRenderFromDialog
                }, [
                    m('span', { class: 'material-symbols-outlined', style: 'font-size:16px;vertical-align:middle' }, 'image'),
                    ' Render'
                ])
            ])
        ])
    );
}

// Gap 6: the serial per-scene render core — pure and dependency-injected so it is unit-testable
// without a DOM, fetch, or the 5s SD cooldown. This is the exact loop shape as PB2's doGenerateAll
// (workflows/pictureBook.js): iterate scenes ONE AT A TIME (never parallel — avoids hammering the
// shared SD server), record per-scene progress, surface each image as its call returns, and
// aggregate rendered/failed counts.
//   sceneOids     — ordered scene objectIds
//   generateOne   — async (oid) → { imageObjectId, rendered }  (one HTTP call per scene)
//   hooks.sleep   — async (ms) → cooldown between scenes (injected so tests run instantly)
//   hooks.onProgress(oid, status, done, total)
//   hooks.onImage(oid, imageObjectId)
async function renderScenesSerially(sceneOids, generateOne, hooks) {
    hooks = hooks || {};
    let sleepFn = hooks.sleep || function () { return Promise.resolve(); };
    let total = sceneOids.length;
    let rendered = 0, skipped = 0, failed = 0, llmUnavailable = 0, llmDegraded = 0, pinnedLeft = 0, done = 0;
    let firstGeneration = true;
    for (let i = 0; i < sceneOids.length; i++) {
        let oid = sceneOids[i];
        if (!firstGeneration) await sleepFn(SCENE_COOLDOWN_MS);
        firstGeneration = false;
        if (hooks.onProgress) hooks.onProgress(oid, 'generating', done, total);
        try {
            let result = await generateOne(oid);
            // A skipped scene (un-prompted LLM double-blank) produced NO image but is NOT a failure —
            // tally it separately so it neither vanishes from the count nor is reported as an error.
            // A HARD LLM/config fault (llmUnavailable) is tallied on its OWN counter — distinct from a
            // benign "need prompts" skip — so the bulk summary can flag it separately. Only a BENIGN
            // skip (skipped && !llmUnavailable) counts toward `skipped`; a hard skip counts only under
            // llmUnavailable, and a degraded render counts under BOTH rendered and llmUnavailable.
            // S8 (v3): a page left pinned (result.pinned) is neither rendered, skipped nor failed — the
            // bulk path NEVER unpins (mirrors the server's bulk SKIPPED_PINNED) and reports the count.
            if (result && result.rendered) rendered++;
            else if (result && result.pinned) pinnedLeft++;
            else if (result && result.skipped && !result.llmUnavailable) skipped++;
            if (result && result.llmUnavailable) llmUnavailable++;
            if (result && result.llmDegraded) llmDegraded++;
            if (hooks.onResult) hooks.onResult(oid, result, null);
            if (hooks.onProgress) hooks.onProgress(oid, (result && result.pinned) ? 'pinned' : 'done', done + 1, total);
            if (result && result.imageObjectId && hooks.onImage) hooks.onImage(oid, result.imageObjectId);
        } catch (e) {
            failed++;
            if (hooks.onResult) hooks.onResult(oid, null, (e && (e.error || e.message)) || 'render failed');
            if (hooks.onProgress) hooks.onProgress(oid, 'error', done + 1, total);
        }
        done++;
    }
    let out = { rendered: rendered, failed: failed, skipped: skipped, llmUnavailable: llmUnavailable, llmDegraded: llmDegraded, total: total };
    if (pinnedLeft > 0) out.pinnedLeft = pinnedLeft;
    return out;
}

// The bulk-path result for a page that stays pinned: no image, not a failure, counted as pinnedLeft.
function pinnedSceneResult(message) {
    return { imageObjectId: null, rendered: false, skipped: false, llmUnavailable: false, llmDegraded: false, pinned: true, error: message || null };
}

// Gap 6: fetch the book's scenes then drive the per-scene endpoint serially. Replaces the single
// bulk /render/{bookObjectId} call (which renders every scene on one server thread and times out at
// the gateway for multi-page books). onSceneImage(oid, url) lets a view refresh a page's image in
// place as each scene completes.
// S8: each scene is
// submit → poll → next (the server's per-page job is awaited before the cooldown, so the shared SD
// server still sees one page at a time). A page whose node is pinned (bookPages' `pinned`, always a
// boolean) is not submitted — it would 409 — and a pinned refusal from the server is folded to the same
// "left pinned" outcome. The bulk path never unpins and never asks: the per-page Re-render / Regenerate
// buttons on the review page are where the explicit "Unpin and re-render" confirmation lives.
async function renderChapBookScenes(bookObjectId, chatConfigName, sdConfig, onSceneImage) {
    // §4.5: the run is visible for the first time — the header pill and the Edit dock read the bookActivity entry
    // published from the same renderProgress map this function has always maintained.
    renderActivityBook = bookObjectId || null;
    renderOrder = [];
    renderStageInfo = {};
    renderRunFailed = false;
    renderRunError = null;
    renderDone = 0;
    renderTotal = 0;
    renderProgress = {};
    publishRenderActivity(false);
    let pages;
    try {
        pages = await bookPages(bookObjectId);
    } catch (e) {
        renderRunFailed = true;
        renderRunError = (e && e.message) || 'Could not read the book\'s pages';
        publishRenderActivity(true);
        throw e;
    }
    pages = Array.isArray(pages) ? pages : [];
    let sceneOids = pages.map(function (p) { return p.objectId; }).filter(Boolean);
    let pinnedByScene = {};
    pages.forEach(function (p) { if (p && p.objectId && p.pinned === true) pinnedByScene[p.objectId] = true; });
    renderProgress = {};
    renderSceneUrls = {};
    renderTotal = sceneOids.length;
    renderDone = 0;
    renderOrder = sceneOids.slice();
    publishRenderActivity(false);
    m.redraw();
    let result;
    try {
        result = await renderScenesSerially(sceneOids, function (oid) {
            if (pinnedByScene[oid]) {
                return Promise.resolve(pinnedSceneResult('page node is pinned'));
            }
            return renderChapBookScene(oid, chatConfigName, sdConfig, undefined, { bookObjectId: bookObjectId })
                .catch(function (e) {
                    if (isChapBookPinnedRefusal(e)) return pinnedSceneResult(e.error || e.message);
                    throw e;
                });
        }, {
            sleep: sleep,
            onProgress: function (oid, status, done, total) {
                renderProgress[oid] = status;
                renderDone = done;
                renderTotal = total;
                publishRenderActivity(false);
                m.redraw();
            },
            onResult: function (oid, r, err) { renderStageInfo[oid] = { result: r || null, error: err || null }; },
            onImage: function (oid, imageObjectId) {
                resolveImageUrl(imageObjectId).then(function (url) {
                    if (url) {
                        renderSceneUrls[oid] = url;
                        if (onSceneImage) onSceneImage(oid, url);
                        m.redraw();
                    }
                });
            }
        });
    } catch (e) {
        renderRunFailed = true;
        renderRunError = (e && e.message) || 'Render failed';
        publishRenderActivity(true);
        m.redraw();
        throw e;
    }
    renderRunFailed = !!(result && result.failed > 0);
    publishRenderActivity(true, result);
    m.redraw();
    return result;
}

// ── Render activity (§4.5) — the renderProgress map, shaped for jobRunPanel / the bookActivity store ──
let renderActivityBook = null;  // the book the last renderChapBookScenes ran for
let renderOrder = [];           // its page objectIds in book order (stage n = Page n)
let renderStageInfo = {};       // oid → { result, error } as each page settles
let renderRunFailed = false;
let renderRunError = null;
const CB_RENDER_ACTIVITY = 'cb-render';

/** One stage row per page from the renderProgress map (pending until its call starts). Pure — unit-tested. */
function renderStages(order, progress, info) {
    return (order || []).map(function (oid, i) {
        let st = progress ? progress[oid] : null;
        let inf = (info && info[oid]) || {};
        let r = inf.result || null;
        let state = 'pending';
        let error = null;
        if (st === 'generating') state = 'running';
        else if (st === 'error') { state = 'failed'; error = inf.error || 'render failed'; }
        else if (st === 'pinned') { state = 'skipped'; error = 'left pinned'; }
        else if (st === 'done') {
            if (r && r.skipped && !r.rendered) { state = 'skipped'; error = r.llmUnavailable ? 'LLM unavailable — not rendered' : 'needs a prompt'; }
            else state = 'done';
        }
        return { handle: 'Page ' + (i + 1), state: state, error: error };
    });
}

/** The jobRunPanel-shaped activity for the current / last run (bookActivity setActivity opts). */
function renderActivityOpts(terminal, result) {
    let total = renderOrder.length || renderTotal || 0;
    let done = Math.min(renderDone, total);
    let err = renderRunError;
    if (terminal && result && !err && renderResultLevel(result) !== 'success') err = renderResultMessage(result);
    let book = renderActivityBook;
    return {
        testid: 'cb-render-activity',
        label: 'Render',
        counter: total ? (done + ' of ' + total) : '',
        counterTestid: 'cb-render-activity-counter',
        terminal: !!terminal,
        failed: !!renderRunFailed,
        error: err,
        stages: renderStages(renderOrder, renderProgress, renderStageInfo),
        stageTestid: 'cb-render-stage',
        emptyText: 'Reading the book\'s pages…',
        section: 'render',
        dismissTestid: 'cb-render-dismiss',
        dismissTitle: 'Dismiss',
        onDismiss: function () { clearActivity(book, CB_RENDER_ACTIVITY); m.redraw(); }
    };
}

function publishRenderActivity(terminal, result) {
    if (!renderActivityBook) return;
    setActivity(renderActivityBook, CB_RENDER_ACTIVITY, renderActivityOpts(terminal, result));
}

// "Rendering N/M..." while a per-scene render is in flight; plain "Rendering..." before scenes load.
function renderProgressLabel() {
    if (renderTotal > 0) return 'Rendering ' + Math.min(renderDone + 1, renderTotal) + '/' + renderTotal + '...';
    return 'Rendering...';
}

// The book an Edit › Render run is in flight for (null when none). Entering Read or the library while it runs must not
// wipe its per-page progress, and re-entering Edit must not re-enable Render over it (a second, parallel render of
// the same pages) — verifier finding 3, 2026-11-19.
let renderRunningFor = null;

/** Clear per-page progress, unless a render is still running (its progress is live state, not stale). */
function resetRenderProgressIfIdle() {
    if (renderRunningFor) return;
    resetRenderProgress();
}

function resetRenderProgress() {
    renderProgress = {};
    renderSceneUrls = {};
    renderTotal = 0;
    renderDone = 0;
}

// The two DISTINCT hard-fault messages, kept as constants so the per-scene handler and the unit
// tests reference the exact same text. They must read plainly differently from the benign
// "un-prompted / run Analyze" skip and from success — the whole point of this signal is that the
// user can tell an unreachable LLM / missing chat config apart from a poem that just needs Analyze.
const CB_LLM_DEGRADED_MSG = 'Rendered using the stored prompt — the LLM prompt step was unavailable (no usable chat config or the LLM is unreachable).';
const CB_LLM_UNAVAILABLE_SKIP_MSG = 'LLM prompt step unavailable (no usable chat config or the LLM is unreachable) — scene not rendered.';

// Map a per-scene render result to the DISTINCT hard-fault signal it should raise, or null when the
// scene's outcome keeps its existing (benign-skip / plain-success / plain-failure) messaging. This is
// the per-scene branch the task calls for, factored out pure so it is unit-testable without a DOM or
// page.toast:
//   llmDegraded            → { level:'warn',  ... } rendered on the STORED prompt (LLM step down)
//   llmUnavailable&&skipped→ { level:'error', ... } LLM step down AND no usable prompt → not rendered
//   otherwise              → null (caller keeps existing behavior; a benign skip is NOT this signal)
// Pure — unit-tested.
function sceneLlmSignal(result) {
    let r = result || {};
    if (r.llmDegraded) return { level: 'warn', message: CB_LLM_DEGRADED_MSG };
    if (r.llmUnavailable && r.skipped) return { level: 'error', message: CB_LLM_UNAVAILABLE_SKIP_MSG };
    return null;
}

// Compose the render-complete toast text. Skipped scenes (the backend's un-prompted LLM
// double-blank outcome — no image produced, left for regeneration) are surfaced separately from
// genuine failures so the user knows some pages still need prompts. Scenes affected by a HARD
// LLM/chat-config fault (llmUnavailable) get their OWN distinct clause — plainly different from the
// benign "need prompts" skip — so the user can tell an unreachable LLM / missing config apart from a
// poem that just needs Analyze. Each clause only appears when its count is > 0, preserving the
// original success wording when everything rendered. Pure — unit-tested.
function renderResultMessage(result) {
    let r = result || {};
    let rendered = r.rendered || 0;
    let skipped = r.skipped || 0;
    let failed = r.failed || 0;
    let llmUnavailable = r.llmUnavailable || 0;
    let pinnedLeft = r.pinnedLeft || 0;
    if (!skipped && !failed && !llmUnavailable && !pinnedLeft) {
        return 'Render complete: ' + rendered + ' scene(s) generated';
    }
    let msg = 'Render complete: ' + rendered + ' generated';
    if (skipped > 0) msg += ', ' + skipped + ' skipped (need prompts)';
    if (failed > 0) msg += ', ' + failed + ' failed';
    // S8 (v3): pinned pages are left as they are by a bulk render — say so, and where to act on it.
    if (pinnedLeft > 0) msg += ', ' + pinnedLeft + ' left pinned (unpin from the page\'s Re-render to replace)';
    if (llmUnavailable > 0) msg += ' — ' + llmUnavailable + ' scene(s) affected by an unavailable LLM/chat config';
    return msg;
}

// Severity for the render-complete toast. Escalate to 'error' when any scene hit a hard LLM/chat-config
// fault (llmUnavailable) — that is an infra/config problem the user must act on, not a benign skip.
// Otherwise warn when anything was skipped, failed or left pinned, else success. Pure — unit-tested.
function renderResultLevel(result) {
    let r = result || {};
    if ((r.llmUnavailable || 0) > 0) return 'error';
    if ((r.failed || 0) > 0 || (r.skipped || 0) > 0 || (r.pinnedLeft || 0) > 0) return 'warn';
    return 'success';
}

// Emit the render-complete toast at the right severity. Uses the file's existing page.toast helper.
function toastRenderResult(result) {
    page.toast(renderResultLevel(result), renderResultMessage(result));
}

function renderNoteOrderDialog() {
    if (!showNoteOrderDialog || !pendingNotes.length) return null;
    return m('div', {
        class: 'fixed inset-0 z-50 flex items-center justify-center bg-black bg-opacity-50',
        onclick: function (e) { if (e.target === e.currentTarget) { showNoteOrderDialog = false; m.redraw(); } }
    },
        m('div', { class: 'bg-white dark:bg-gray-900 rounded-lg shadow-xl p-6 w-full max-w-lg mx-4' }, [
            m('div', { class: 'flex items-center justify-between mb-4' }, [
                m('h3', { class: 'text-lg font-semibold dark:text-white' }, 'Set poem order (' + pendingNotes.length + ' notes)'),
                m('button', {
                    class: 'text-gray-400 hover:text-gray-600 dark:hover:text-gray-200',
                    onclick: function () { showNoteOrderDialog = false; pendingNotes = []; m.redraw(); }
                }, m('span', { class: 'material-symbols-outlined' }, 'close'))
            ]),
            m('p', { class: 'text-xs text-gray-500 dark:text-gray-400 mb-3' },
                'Use ↑ / ↓ to reorder. Poems will be imported in this sequence.'),
            m('ol', { class: 'space-y-1 mb-4 max-h-72 overflow-y-auto' },
                pendingNotes.map(function (note, idx) {
                    return m('li', { key: note.objectId, class: 'flex items-center gap-2 px-2 py-1 rounded bg-gray-50 dark:bg-gray-800' }, [
                        m('span', { class: 'text-xs text-gray-400 w-6 text-right flex-shrink-0' }, (idx + 1) + '.'),
                        m('span', { class: 'flex-1 text-sm dark:text-white truncate', title: note.name }, note.name),
                        m('button', {
                            class: 'text-gray-400 hover:text-gray-700 dark:hover:text-gray-200 disabled:opacity-30',
                            title: 'Move up',
                            disabled: idx === 0,
                            onclick: function (e) { e.stopPropagation(); moveNoteUp(idx); }
                        }, m('span', { class: 'material-symbols-outlined', style: 'font-size:18px' }, 'arrow_upward')),
                        m('button', {
                            class: 'text-gray-400 hover:text-gray-700 dark:hover:text-gray-200 disabled:opacity-30',
                            title: 'Move down',
                            disabled: idx === pendingNotes.length - 1,
                            onclick: function (e) { e.stopPropagation(); moveNoteDown(idx); }
                        }, m('span', { class: 'material-symbols-outlined', style: 'font-size:18px' }, 'arrow_downward')),
                        m('button', {
                            class: 'text-red-400 hover:text-red-600 ml-1',
                            title: 'Remove',
                            onclick: function (e) { e.stopPropagation(); removeNote(idx); }
                        }, m('span', { class: 'material-symbols-outlined', style: 'font-size:18px' }, 'close'))
                    ]);
                })
            ),
            m('div', { class: 'flex justify-end gap-2' }, [
                m('button', {
                    class: 'px-3 py-1.5 rounded border border-gray-300 dark:border-gray-600 text-sm dark:text-white hover:bg-gray-50 dark:hover:bg-gray-800',
                    onclick: function () { showNoteOrderDialog = false; pendingNotes = []; m.redraw(); }
                }, 'Cancel'),
                m('button', {
                    class: 'px-4 py-1.5 rounded bg-green-600 text-white text-sm hover:bg-green-700',
                    onclick: doImportNotes
                }, 'Import ' + pendingNotes.length + ' poem(s) in this order')
            ])
        ])
    );
}

async function doCreateChapBook() {
    if (!createSlug || !createTitle) {
        page.toast('warn', 'Slug and title are required');
        return;
    }
    let ids = Array.from(selectedIds);
    if (!ids.length) {
        page.toast('warn', 'Select at least one poem');
        return;
    }
    // Re-check for an in-flight run against the slug AS TYPED. openCreateDialog checks the
    // pre-filled slug, but the user can edit it before pressing Create — so the dialog-open check
    // alone can miss a collision, and a same-slug collision is what produces the "BLANK book"
    // failure (residual scenes trip the unique (name, groupId, organizationId) index).
    if (await reattachCreateChapBook(createSlug)) {
        return;
    }

    creating = true;
    createProgress = null;
    createCancelling = false;
    m.redraw();
    // Hold the shared background-activity indicator for the run. ChapBook never rendered it before
    // (see renderChapBookBgActivity), so its server-side chirps had nowhere to appear.
    let bgToken = LLMConnector.lockBgActivity();
    try {
        let started = await startCreateChapBook(createSlug, createTitle, ids, createMaxLines,
            createChatConfigRef && createChatConfigRef.name);
        createJobId = started.jobId;
        m.redraw();
        let job = await pollJob(createJobId, { onProgress: onCreateChapBookProgress });
        if (job.status === 'failed') throw new Error(job.error || 'ChapBook creation failed');
        let result = job.result || {};
        // Scenes are persisted as they are created, so a cancelled creation leaves a real book
        // with fewer scenes — worth keeping and navigating to, not discarding. Report it as a
        // cancel and SUPPRESS the success toast below, rather than firing both.
        let wasCancelled = job.status === 'cancelled';
        lastCreatedBook = result;
        if (wasCancelled) {
            page.toast('warn', 'ChapBook creation was cancelled — the book was kept with the '
                + 'scenes created so far.');
        } else {
            page.toast('success', 'ChapBook created: ' + (result.slug || createSlug));
        }
        // Carry the source poem objectIds forward: analyze is per-poem and the book does not
        // retain poem references, so the reader's Analyze button needs the ids from this step.
        readerPoemIds = ids.slice();
        selectedIds = new Set();
        showCreateDialog = false;
        let navObjectId = result.objectId || result.bookObjectId;
        // P0-10d: persist the create view's "Default image (SD) settings" to the NEW book as its stored
        // olio.sd.config row, then re-key the instance to the book so the reader's render dialog
        // memoizes it. A failed PUT only warns — the first render retries via syncBookSdConfigForRender.
        if (navObjectId && renderSdConfigInst && renderSdConfigBookId === null) {
            try {
                let delta = computeBookSdDelta(renderSdConfigInst, false);
                if (delta) {
                    await putBookSettings(navObjectId, delta);
                    renderSdConfigInst.resetChanges();
                    renderSdConfigStored = true;
                }
            } catch (e) {
                page.toast('warn', 'Book image settings were not saved to the new book: ' + (e.message || ''));
                renderSdConfigStored = false;
            }
            renderSdConfigBookId = navObjectId;
        }
        if (navObjectId) {
            // D5: persist durably (localStorage) so the Analyze-poems action survives a reload —
            // the book keeps no poem references, so the editor re-derives these ids on entry.
            persistReaderPoemIds(navObjectId, readerPoemIds);
            // §7.2: the chat config picked for this create is the session default for the new book (Edit › Book).
            carryCreateChatConfig();
            m.route.set(createdBookRoute(navObjectId));
        }
    } catch (e) {
        page.toast('error', 'Failed to create: ' + (e.message || ''));
    } finally {
        LLMConnector.unlockBgActivity(bgToken);
        LLMConnector.setBgActivity(null, null);
        creating = false;
        createCancelling = false;
        createJobId = null;
        createProgress = null;
        m.redraw();
    }
}

/**
 * Refresh progress and the activity indicator on every poll tick.
 *
 * The refresh is load-bearing, not cosmetic: LLMConnector.setBgActivity arms a 90s self-clearing
 * timer and restarts it on each call, and a single scene's LLM call can take longer than that — so
 * an indicator set once would vanish mid-run on a healthy job.
 */
function onCreateChapBookProgress(job) {
    createProgress = { current: job.current || 0, total: job.total || 0 };
    let label = createProgress.total > 0
        ? 'Creating ChapBook scenes ' + createProgress.current + '/' + createProgress.total
        : 'Creating ChapBook...';
    if (createCancelling) label = 'Cancelling ChapBook creation...';
    LLMConnector.setBgActivity('auto_stories', label);
    m.redraw();
}

/** Stop a running creation. Scenes already created are persisted and kept. */
async function cancelCreateChapBook() {
    if (!createJobId || createCancelling) return;
    createCancelling = true;
    m.redraw();
    try {
        await cancelJob(createJobId);
    } catch (e) {
        console.error('[chapBook] cancel failed:', e);
        createCancelling = false;
        m.redraw();
    }
}

/**
 * The shared background-activity strip.
 *
 * ChapBook rendered nothing for LLMConnector.bgActivity, so every progress chirp the server already
 * sent for its operations was dropped on the floor. Same markup as the picture-book wizard's own
 * strip so the two features read identically.
 */
function renderChapBookBgActivity() {
    return bgActivityBanner({
        bg: LLMConnector.bgActivity,
        onCancel: createJobId ? function () { cancelCreateChapBook(); } : null,
        cancelling: createCancelling
    });
}

/**
 * Reattach to a ChapBook creation already running for this slug.
 *
 * Without this, reopening the create dialog after a reload offers to start a second run against the
 * same slug — and a same-slug collision is exactly what produces the "BLANK book" failure, because
 * residual scenes trip the unique (name, groupId, organizationId) index.
 *
 * @returns {Promise<boolean>} true when a run was found and is now being polled
 */
async function reattachCreateChapBook(slug) {
    if (creating || !slug) return false;
    try {
        let jobs = await listJobs();
        let mine = jobs.find(function (j) {
            return j.kind === 'cb.create' && j.key === slug && !j.terminal;
        });
        if (!mine) return false;
        creating = true;
        createJobId = mine.jobId;
        onCreateChapBookProgress(mine);
        let bgToken = LLMConnector.lockBgActivity();
        let landed = null;
        try {
            let job = await pollJob(createJobId, { onProgress: onCreateChapBookProgress });
            if (job.status === 'completed' && job.result) {
                lastCreatedBook = job.result;
                landed = job.result.objectId || job.result.bookObjectId || null;
            }
        } finally {
            LLMConnector.unlockBgActivity(bgToken);
            LLMConnector.setBgActivity(null, null);
            creating = false;
            createCancelling = false;
            createJobId = null;
            createProgress = null;
            m.redraw();
        }
        // A reattached run that finished lands where a fresh create does (§7.2), so the library needs no
        // separate "ChapBook created" strip.
        if (landed) {
            showCreateDialog = false;
            page.toast('success', 'ChapBook created: ' + (lastCreatedBook.slug || slug));
            carryCreateChatConfig();
            m.route.set(createdBookRoute(landed));
        }
        return true;
    } catch (e) {
        console.error('[chapBook] reattach failed:', e);
        creating = false;
        createJobId = null;
        m.redraw();
        return false;
    }
}

/** §7.2: where a created ChapBook opens — Edit, guided, at the next incomplete section (D6). Pure. */
function createdBookRoute(bookObjectId) {
    return editRoute('cb', bookObjectId, null, null, { guided: 1 });
}

/** The create dialog's chat config becomes the session default the Edit › Book section shows. */
function carryCreateChatConfig() {
    if (createChatConfigRef && createChatConfigRef.name && !configChatConfigRef) {
        configChatConfigRef = { name: createChatConfigRef.name, objectId: createChatConfigRef.objectId != null ? createChatConfigRef.objectId : null };
    }
}

// ── My ChapBooks API helpers ──────────────────────────────────────────

async function fetchMyBooks() {
    let resp = await fetch(cbBase() + '/books', { credentials: 'include' });
    if (!resp.ok) throw new Error('Failed to load chapbooks: ' + resp.status);
    return resp.json();
}

async function deleteBook(bookObjectId) {
    let resp = await fetch(cbBase() + '/' + bookObjectId, {
        method: 'DELETE',
        credentials: 'include'
    });
    if (!resp.ok) {
        // Issue 1: the backend returns { error:'…' } with a concrete, status-appropriate message
        // (404 not found, 403 PBAC / not a CHAPBOOK, 500 persistence). Surface that message so the
        // toast tells the user why the delete failed instead of a bare status code.
        let msg = null;
        try { let body = await resp.json(); msg = body && (body.error || body.message || body.reason); } catch (_) {}
        throw new Error(msg || ('Delete failed: ' + resp.status));
    }
    return resp.json();
}

async function loadMyBooks() {
    myBooksLoading = true;
    myBooksError = null;
    m.redraw();
    try {
        let result = await fetchMyBooks();
        myBooks = Array.isArray(result) ? result : [];
    } catch (e) {
        myBooksError = e.message || 'Failed to load';
        myBooks = [];
    }
    myBooksLoading = false;
    m.redraw();
}

async function doDeleteBook(book) {
    let ok = await Dialog.confirm({
        title: 'Delete ChapBook',
        message: 'Delete "' + (book.name || book.slug) + '"? This cannot be undone.',
        confirmLabel: 'Delete',
        confirmIcon: 'delete',
        destructive: true
    });
    if (!ok) return false;
    try {
        await deleteBook(book.objectId);
        page.toast('success', 'Deleted: ' + (book.name || book.slug));
    } catch (e) {
        page.toast('error', 'Delete failed: ' + (e.message || ''));
        return false;
    }
    await loadMyBooks();
    return true;
}

async function doDeleteSelected() {
    let ids = Array.from(selectedIds);
    if (!ids.length) return;
    let ok = await Dialog.confirm({
        title: 'Remove from queue',
        message: 'Remove ' + ids.length + ' poem(s) from the queue? The source notes and documents are not affected.',
        confirmLabel: 'Remove',
        confirmIcon: 'playlist_remove',
        destructive: true
    });
    if (!ok) return;
    let failed = 0;
    for (let id of ids) {
        try {
            await deletePoem(id);
        } catch (e) {
            failed++;
        }
    }
    selectedIds = new Set();
    if (failed) {
        page.toast('error', 'Failed to remove ' + failed + ' poem(s) from queue');
    } else {
        page.toast('success', 'Removed ' + ids.length + ' poem(s) from queue');
    }
    await loadPoems();
}

// ── Shared ChapBookConfig panel ───────────────────────────────────────
// ONE collapsible panel (data-testid cb-config-panel; toggle cb-config-toggle) rendered at the TOP of
// all three views (create / review / read). It carries: (1) design-time settings — theme filter, max
// lines per page, the SINGLE fixed-page-height toggle, default chat & SD config; (2) the poem queue —
// full table + add/import/new/remove controls moved out of the library body; (3) the primary actions —
// Create ChapBook / Render / Export, on the panel's HEADER row (P10-C 2) so they stay reachable with the
// panel collapsed and cost no vertical space below it. It also hosts the create / add-poem / note-order /
// render dialogs (fixed overlays) so those triggers work from every view. Attrs:
//   { mode, book, onRender, rendering, onExport, exporting, canExport }

// (1) the poem-queue filter. §7.2: the other design-time settings that used to sit here are inputs to ONE create
// (max lines, default chat config, image settings) and are fields of the Create dialog now; for an existing book
// they live in Edit › Book / Style / Render. The filter stays with the queue it filters.
function renderConfigDesignSettings() {
    return m('div', { class: 'flex flex-wrap items-end gap-4' }, [
        m('div', [
            m('label', { class: 'block text-xs font-medium text-gray-500 dark:text-gray-400 mb-0.5' }, 'Filter poems'),
            m('input', {
                type: 'text',
                'data-testid': 'cb-poem-filter',
                placeholder: 'Filter by theme or title...',
                class: 'px-2 py-1 rounded border border-gray-300 dark:border-gray-600 bg-white dark:bg-gray-800 text-sm dark:text-white w-56',
                value: themeFilter,
                oninput: function (e) { themeFilter = e.target.value; m.redraw(); }
            })
        ])
    ]);
}

// (2) the poem queue — toolbar (add/import/new/remove) + status + selectable, sortable table with
// per-row Analyze. Moved verbatim out of the old PoemLibrary body; the theme filter now lives in the
// design settings above and Create ChapBook now lives in the primary actions below. `mode` is the
// mounting view's (create / review / read) and picks the sub-section's expanded default
// (configQueueExpandedByMode); the table is a bounded scroll box either way.
function renderConfigPoemQueue(mode) {
    let list = filteredPoems();
    let allSelected = list.length > 0 && list.every(function (p) { return selectedIds.has(p.objectId); });
    let queueMode = (mode && Object.prototype.hasOwnProperty.call(configQueueExpandedByMode, mode)) ? mode : 'create';
    let queueExpanded = configQueueExpandedByMode[queueMode];
    return m('div', { class: 'border-t border-gray-200 dark:border-gray-700 pt-3' }, [
        // P10-C 2: the heading is the sub-section's toggle (data-testid cb-queue-toggle); the h4 stays
        // rendered either way so the panel's "Poem queue" anchor is always present.
        m('button', {
            'data-testid': 'cb-queue-toggle',
            'aria-expanded': queueExpanded ? 'true' : 'false',
            class: 'flex items-center gap-2 mb-2 text-left hover:text-purple-600 dark:hover:text-purple-300',
            onclick: function () { configQueueExpandedByMode[queueMode] = !queueExpanded; m.redraw(); }
        }, [
            m('span', { class: 'material-symbols-outlined', style: 'font-size:18px' }, queueExpanded ? 'expand_more' : 'chevron_right'),
            m('span', { class: 'material-symbols-outlined text-purple-400', style: 'font-size:18px' }, 'format_list_bulleted'),
            m('h4', { class: 'text-sm font-semibold dark:text-white' }, 'Poem queue'),
            m('span', { class: 'text-xs text-gray-500 dark:text-gray-400' },
                loading ? 'loading…' : (list.length + (themeFilter ? ' of ' + poems.length : '') + ' poem(s)'
                    + (selectedIds.size > 0 ? ', ' + selectedIds.size + ' selected' : '')))
        ]),
        !queueExpanded ? null :
        m('div', { class: 'flex flex-wrap items-center gap-2 mb-3' }, [
            m('button', {
                class: 'px-3 py-1 rounded bg-gray-100 dark:bg-gray-700 text-sm dark:text-white hover:bg-gray-200 dark:hover:bg-gray-600',
                onclick: loadPoems
            }, [m('span', { class: 'material-symbols-outlined', style: 'font-size:16px;vertical-align:middle' }, 'refresh'), ' Refresh']),
            m('button', {
                class: 'px-3 py-1 rounded bg-green-600 text-white text-sm hover:bg-green-700 flex items-center gap-1 disabled:opacity-50',
                onclick: function () { openSourcePicker('data.note'); },
                disabled: addingPoem || roleWarning
            }, [
                m('span', { class: 'material-symbols-outlined', style: 'font-size:16px;vertical-align:middle' }, addingPoem ? 'hourglass_empty' : 'note_add'),
                addingPoem ? ' Importing...' : ' Add from Note'
            ]),
            m('button', {
                class: 'px-3 py-1 rounded bg-teal-600 text-white text-sm hover:bg-teal-700 flex items-center gap-1 disabled:opacity-50',
                onclick: function () { openSourcePicker('data.data'); },
                disabled: addingPoem || roleWarning
            }, [
                m('span', { class: 'material-symbols-outlined', style: 'font-size:16px;vertical-align:middle' }, 'description'),
                ' Add from Data'
            ]),
            m('button', {
                class: 'px-3 py-1 rounded bg-indigo-600 text-white text-sm hover:bg-indigo-700 flex items-center gap-1 disabled:opacity-50',
                onclick: function () { showAddPoemDialog = true; addPoemTitle = ''; addPoemAuthor = ''; addPoemText = ''; m.redraw(); },
                disabled: roleWarning
            }, [
                m('span', { class: 'material-symbols-outlined', style: 'font-size:16px;vertical-align:middle' }, 'add'),
                ' New Poem'
            ]),
            selectedIds.size > 0 ? m('button', {
                class: 'px-3 py-1 rounded bg-gray-400 text-white text-sm hover:bg-gray-500 flex items-center gap-1',
                title: 'Remove selected poems from queue',
                onclick: function() { doDeleteSelected(); }
            }, [
                m('span', { class: 'material-symbols-outlined', style: 'font-size:16px;vertical-align:middle' }, 'playlist_remove'),
                ' Remove from Queue (' + selectedIds.size + ')'
            ]) : null
        ]),
        !queueExpanded ? null :
        loading ? m('div', { class: 'text-sm text-gray-500 dark:text-gray-400 py-4' }, 'Loading poems...') :
        loadError ? m('div', { class: 'text-sm text-red-500 py-4' }, 'Error: ' + loadError) :
        poems.length === 0 ? m('div', { class: 'text-sm text-gray-500 dark:text-gray-400 py-4' }, 'No poems found.') :
        // P10-C 2: the table scrolls inside a bounded box instead of growing with the library, so the
        // content under the panel (My ChapBooks, the reader, the scene cards) stays within reach. The
        // bound follows the viewport (never under 14rem): ~4.5 rows on a 720 px viewport, ~14 on 1080.
        m('div', { class: 'overflow-x-auto max-h-[max(14rem,calc(100vh_-_32rem))] overflow-y-auto' },
            m('table', { class: 'w-full text-sm' }, [
                m('thead', { class: 'sticky top-0 bg-gray-50 dark:bg-gray-900' }, m('tr', { class: 'border-b border-gray-200 dark:border-gray-700' }, [
                    m('th', { class: 'px-3 py-2 w-8' },
                        m('input', {
                            type: 'checkbox',
                            checked: allSelected,
                            onchange: function (e) {
                                if (e.target.checked) {
                                    list.forEach(function (p) { selectedIds.add(p.objectId); });
                                } else {
                                    selectedIds = new Set();
                                }
                                m.redraw();
                            }
                        })
                    ),
                    m('th', { class: thClass('title'), onclick: function () { thSort('title'); m.redraw(); } },
                        ['Title', sortIndicator('title')]),
                    m('th', { class: thClass('author'), onclick: function () { thSort('author'); m.redraw(); } },
                        ['Author', sortIndicator('author')]),
                    m('th', { class: thClass('theme'), onclick: function () { thSort('theme'); m.redraw(); } },
                        ['Theme', sortIndicator('theme')]),
                    m('th', { class: thClass('mood'), onclick: function () { thSort('mood'); m.redraw(); } },
                        ['Mood', sortIndicator('mood')]),
                    m('th', { class: 'px-3 py-2 text-left text-xs font-medium text-gray-500 dark:text-gray-400 uppercase tracking-wide' }, 'Actions')
                ])),
                m('tbody',
                    list.map(function (p) {
                        let sel = selectedIds.has(p.objectId);
                        let analyzing = analyzingIds.has(p.objectId);
                        return m('tr', {
                            key: p.objectId + '-' + (sel ? '1' : '0'),
                            class: 'border-b border-gray-100 dark:border-gray-800 hover:bg-gray-50 dark:hover:bg-gray-800/50 cursor-pointer ' + (sel ? 'bg-purple-50 dark:bg-purple-900/20' : ''),
                            onclick: function () {
                                if (sel) selectedIds.delete(p.objectId);
                                else selectedIds.add(p.objectId);
                                m.redraw();
                            }
                        }, [
                            m('td', { class: 'px-3 py-2', onclick: function (e) { e.stopPropagation(); } },
                                m('input', {
                                    type: 'checkbox',
                                    checked: sel,
                                    onchange: function () {
                                        if (sel) selectedIds.delete(p.objectId);
                                        else selectedIds.add(p.objectId);
                                        m.redraw();
                                    }
                                })
                            ),
                            m('td', { class: 'px-3 py-2 font-medium dark:text-white' }, p.title || '—'),
                            m('td', { class: 'px-3 py-2 text-gray-600 dark:text-gray-400' }, p.author || '—'),
                            m('td', { class: 'px-3 py-2 text-gray-600 dark:text-gray-400' }, p.theme || '—'),
                            m('td', { class: 'px-3 py-2 text-gray-600 dark:text-gray-400' }, p.mood || '—'),
                            m('td', { class: 'px-3 py-2', onclick: function (e) { e.stopPropagation(); } },
                                m('button', {
                                    class: 'px-2 py-1 rounded text-xs bg-gray-100 dark:bg-gray-700 dark:text-white hover:bg-gray-200 dark:hover:bg-gray-600 disabled:opacity-50',
                                    disabled: analyzing,
                                    onclick: async function () {
                                        analyzingIds.add(p.objectId);
                                        m.redraw();
                                        try {
                                            await analyzePoem(p.objectId);
                                            page.toast('success', 'Analysis complete: ' + (p.title || p.objectId));
                                            await loadPoems();
                                        } catch (e) {
                                            page.toast('error', 'Analyze failed: ' + (e.message || ''));
                                        }
                                        analyzingIds.delete(p.objectId);
                                        m.redraw();
                                    }
                                }, analyzing ? 'Analyzing...' : 'Analyze')
                            )
                        ]);
                    })
                )
            ])
        )
    ]);
}

// (3) primary actions — Create ChapBook (when a selection exists) / Render / Export. The Render button
// keeps its bg-orange-600 class (an E2E hook) and moves off the per-view toolbars into the panel.
// P10-C 2: rendered on the panel's header row (right of the cb-config-toggle button), not as a body row —
// visible while the panel is collapsed, and the reader / scene cards below start ~60 px higher.
function renderConfigActions(attrs) {
    let btns = [];
    if (selectedIds.size > 0) {
        btns.push(m('button', {
            class: 'px-3 py-1 rounded bg-purple-600 text-white text-sm hover:bg-purple-700 disabled:opacity-50 flex items-center gap-1',
            disabled: roleWarning,
            onclick: openCreateDialog
        }, [
            m('span', { class: 'material-symbols-outlined', style: 'font-size:16px;vertical-align:middle' }, 'auto_stories'),
            ' Create ChapBook (' + selectedIds.size + ')'
        ]));
    }
    if (attrs.onRender) {
        btns.push(m('button', {
            class: 'px-3 py-1 rounded bg-orange-600 text-white text-sm hover:bg-orange-700 disabled:opacity-50 flex items-center gap-1',
            disabled: attrs.rendering || roleWarning,
            onclick: attrs.onRender
        }, [
            m('span', { class: 'material-symbols-outlined', style: 'font-size:16px;vertical-align:middle' }, attrs.rendering ? 'hourglass_empty' : 'image'),
            attrs.rendering ? (' ' + renderProgressLabel()) : ' Render'
        ]));
    }
    if (attrs.onExport) {
        btns.push(m('button', {
            class: 'px-3 py-1 rounded border border-gray-300 dark:border-gray-600 text-sm dark:text-white hover:bg-gray-50 dark:hover:bg-gray-800 disabled:opacity-50 flex items-center gap-1',
            disabled: attrs.exporting || !attrs.canExport,
            onclick: attrs.onExport
        }, [
            m('span', { class: 'material-symbols-outlined', style: 'font-size:16px;vertical-align:middle' }, 'download'),
            attrs.exporting ? ' Exporting…' : ' Export'
        ]));
    }
    if (!btns.length) return null;
    return m('div', { class: 'flex flex-wrap items-center justify-end gap-2 shrink-0 py-1 pr-2' }, btns);
}

// Create ChapBook dialog (extracted so the panel can host it in every view). NON-dismissible by
// backdrop click — closes only via X / Cancel or a successful create.
function renderCreateDialog() {
    if (!showCreateDialog) return null;
    return m('div', {
        class: 'fixed inset-0 z-50 flex items-center justify-center bg-black bg-opacity-50'
    },
        m('div', { class: 'bg-white dark:bg-gray-900 rounded-lg shadow-xl p-6 w-full max-w-lg mx-4 max-h-[90vh] overflow-y-auto' }, [
            m('div', { class: 'flex items-center justify-between mb-4', 'data-testid': 'cb-create-dialog' }, [
                m('h3', { class: 'text-lg font-semibold dark:text-white' }, 'Create ChapBook'),
                m('button', { class: 'text-gray-400 hover:text-gray-600 dark:hover:text-gray-200', onclick: closeCreateDialog },
                    m('span', { class: 'material-symbols-outlined' }, 'close'))
            ]),
            m('div', { class: 'space-y-3' }, [
                m('div', [
                    m('label', { class: 'block text-xs font-medium text-gray-500 dark:text-gray-400 mb-0.5' }, 'Title'),
                    m('input', {
                        type: 'text',
                        class: 'w-full px-2 py-1 rounded border border-gray-300 dark:border-gray-600 bg-white dark:bg-gray-800 text-sm dark:text-white',
                        value: createTitle,
                        oninput: function (e) {
                            createTitle = e.target.value;
                            createSlug = slugify(createTitle);
                        }
                    })
                ]),
                m('div', [
                    m('label', { class: 'block text-xs font-medium text-gray-500 dark:text-gray-400 mb-0.5' }, 'Slug (URL-safe ID)'),
                    m('input', {
                        type: 'text',
                        class: 'w-full px-2 py-1 rounded border border-gray-300 dark:border-gray-600 bg-white dark:bg-gray-800 text-sm dark:text-white',
                        value: createSlug,
                        oninput: function (e) { createSlug = e.target.value; }
                    })
                ]),
                m('div', [
                    m('label', { class: 'block text-xs font-medium text-gray-500 dark:text-gray-400 mb-0.5' },
                        'Max Lines per Page'),
                    m('input', {
                        type: 'number',
                        min: 1, max: 32,
                        class: 'w-24 px-2 py-1 rounded border border-gray-300 dark:border-gray-600 bg-white dark:bg-gray-800 text-sm dark:text-white',
                        value: createMaxLines,
                        oninput: function (e) { createMaxLines = parseInt(e.target.value) || 8; }
                    })
                ]),
                renderChatConfigControl({
                    stacked: true, label: 'Default chat config', testid: 'cb-create-chatconfig', ref: createChatConfigRef, resolving: _createChatConfigResolving,
                    placeholder: '(default — click to select)',
                    onPick: function (ref) { createChatConfigRef = ref; m.redraw(); }
                }),
                // §7.2: the new book's image settings are an input to this create (saved to the book once it exists).
                m('div', { class: 'border-t border-gray-200 dark:border-gray-700 pt-2' }, [
                    m('button', {
                        type: 'button',
                        'data-testid': 'cb-create-image-settings-toggle',
                        class: 'flex items-center gap-1 text-xs font-medium text-gray-600 dark:text-gray-300 hover:text-gray-900 dark:hover:text-white',
                        onclick: function () {
                            configSdExpanded = !configSdExpanded;
                            if (configSdExpanded) { loadRenderSdModels(); loadRenderSdLoras(); ensureRenderSdConfig(null); }
                            m.redraw();
                        }
                    }, [
                        m('span', { class: 'material-symbols-outlined', style: 'font-size:16px' }, configSdExpanded ? 'expand_less' : 'expand_more'),
                        'Image settings'
                    ]),
                    configSdExpanded ? m('div', { class: 'mt-2 max-h-72 overflow-y-auto' }, (renderSdConfigInst && renderSdConfigBookId === null)
                        ? m(SdConfigPanel, { inst: renderSdConfigInst, models: renderSdModelList, loras: renderSdLoraList, onChange: function () { m.redraw(); } })
                        : renderSdConfigPlaceholder(null, 'text-sm')) : null
                ]),
                m('div', { class: 'text-xs text-gray-500 dark:text-gray-400' },
                    selectedIds.size + ' poem(s) selected')
            ]),
            creating ? renderChapBookBgActivity() : null,
            creating && createProgress && createProgress.total > 0
                ? m('div', { class: 'h-1.5 w-full bg-purple-100 dark:bg-purple-900/40 rounded overflow-hidden mb-2' }, [
                    m('div', {
                        class: 'h-full bg-purple-600 transition-all',
                        style: { width: Math.round((createProgress.current / createProgress.total) * 100) + '%' }
                    })
                ]) : null,
            m('div', { class: 'flex justify-end gap-2 mt-4' }, [
                // While a run is in flight this must STOP it, not just close the dialog — closing
                // abandoned the request with the server still working and `creating` stuck true.
                creating && createJobId ? m('button', {
                    class: 'px-3 py-1.5 rounded border border-red-300 dark:border-red-700 text-sm text-red-600 dark:text-red-400 disabled:opacity-50',
                    disabled: createCancelling,
                    onclick: cancelCreateChapBook
                }, createCancelling ? 'Cancelling...' : 'Stop creation') : null,
                m('button', {
                    class: 'px-3 py-1.5 rounded border border-gray-300 dark:border-gray-600 text-sm dark:text-white hover:bg-gray-50 dark:hover:bg-gray-800',
                    onclick: closeCreateDialog
                }, creating ? 'Close' : 'Cancel'),
                m('button', {
                    class: 'px-4 py-1.5 rounded bg-purple-600 text-white text-sm hover:bg-purple-700 disabled:opacity-50',
                    disabled: creating || !createSlug || !createTitle,
                    onclick: doCreateChapBook
                }, creating
                    ? (createProgress && createProgress.total > 0
                        ? 'Creating ' + createProgress.current + '/' + createProgress.total + '...'
                        : 'Creating...')
                    : 'Create')
            ])
        ])
    );
}

// Add Poem (direct text entry) dialog (extracted so the panel can host it in every view).
function renderAddPoemDialog() {
    if (!showAddPoemDialog) return null;
    return m('div', {
        class: 'fixed inset-0 z-50 flex items-center justify-center bg-black bg-opacity-50',
        onclick: function (e) { if (e.target === e.currentTarget) { showAddPoemDialog = false; m.redraw(); } }
    },
        m('div', { class: 'bg-white dark:bg-gray-900 rounded-lg shadow-xl p-6 w-full max-w-lg mx-4' }, [
            m('div', { class: 'flex items-center justify-between mb-4' }, [
                m('h3', { class: 'text-lg font-semibold dark:text-white' }, 'New Poem'),
                m('button', { class: 'text-gray-400 hover:text-gray-600 dark:hover:text-gray-200', onclick: function () { showAddPoemDialog = false; m.redraw(); } },
                    m('span', { class: 'material-symbols-outlined' }, 'close'))
            ]),
            m('div', { class: 'space-y-3' }, [
                m('div', [
                    m('label', { class: 'block text-xs font-medium text-gray-500 dark:text-gray-400 mb-0.5' }, 'Title'),
                    m('input', {
                        type: 'text',
                        class: 'w-full px-2 py-1 rounded border border-gray-300 dark:border-gray-600 bg-white dark:bg-gray-800 text-sm dark:text-white',
                        value: addPoemTitle,
                        oninput: function (e) { addPoemTitle = e.target.value; }
                    })
                ]),
                m('div', [
                    m('label', { class: 'block text-xs font-medium text-gray-500 dark:text-gray-400 mb-0.5' }, 'Author (optional)'),
                    m('input', {
                        type: 'text',
                        class: 'w-full px-2 py-1 rounded border border-gray-300 dark:border-gray-600 bg-white dark:bg-gray-800 text-sm dark:text-white',
                        value: addPoemAuthor,
                        oninput: function (e) { addPoemAuthor = e.target.value; }
                    })
                ]),
                m('div', [
                    m('label', { class: 'block text-xs font-medium text-gray-500 dark:text-gray-400 mb-0.5' }, 'Poem text'),
                    m('textarea', {
                        rows: 10,
                        class: 'w-full px-2 py-1 rounded border border-gray-300 dark:border-gray-600 bg-white dark:bg-gray-800 text-sm dark:text-white font-mono',
                        value: addPoemText,
                        oninput: function (e) { addPoemText = e.target.value; }
                    })
                ])
            ]),
            m('div', { class: 'flex justify-end gap-2 mt-4' }, [
                m('button', {
                    class: 'px-3 py-1.5 rounded border border-gray-300 dark:border-gray-600 text-sm dark:text-white hover:bg-gray-50 dark:hover:bg-gray-800',
                    onclick: function () { showAddPoemDialog = false; m.redraw(); }
                }, 'Cancel'),
                m('button', {
                    class: 'px-4 py-1.5 rounded bg-indigo-600 text-white text-sm hover:bg-indigo-700 disabled:opacity-50',
                    disabled: addingPoem || !addPoemTitle.trim() || !addPoemText.trim(),
                    onclick: doAddPoem
                }, addingPoem ? 'Adding...' : 'Add Poem')
            ])
        ])
    );
}

// §7.2: the library's "Poems" panel — the poem queue and Create live ONLY here now (it is no longer mounted in the
// reader or the editor). The testids cb-config-panel / cb-config-toggle are kept for the e2e specs.
const ChapBookConfig = {
    oninit: function () {
        if (!poems.length && !loading) loadPoems();
        loadRenderSdModels();
        loadRenderSdLoras();
        // P0-10d: the create view's image-settings instance (null key) — the Create dialog edits it.
        ensureRenderSdConfig(null);
    },
    view: function (vnode) {
        let attrs = vnode.attrs || {};
        return m('div', {
            'data-testid': 'cb-config-panel',
            class: 'mb-4 rounded-lg border border-gray-200 dark:border-gray-700 bg-gray-50 dark:bg-gray-900/40'
        }, [
            // Header row: the collapse toggle (flex-1) + the primary actions (P10-C 2) — a button cannot
            // nest buttons, so they are siblings; the actions stay put whether the body is expanded or not.
            m('div', { class: 'flex items-center gap-2' }, [
                m('button', {
                    'data-testid': 'cb-config-toggle',
                    class: 'flex-1 min-w-0 flex items-center gap-2 px-3 py-2 text-left text-sm font-semibold dark:text-white hover:bg-gray-100 dark:hover:bg-gray-800/50 rounded-tl-lg',
                    onclick: function () { configPanelExpanded = !configPanelExpanded; m.redraw(); }
                }, [
                    m('span', { class: 'material-symbols-outlined', style: 'font-size:18px' }, configPanelExpanded ? 'expand_more' : 'chevron_right'),
                    m('span', { class: 'material-symbols-outlined text-purple-500', style: 'font-size:18px' }, 'format_list_bulleted'),
                    'Poems',
                    selectedIds.size > 0 ? m('span', { class: 'ml-2 px-2 py-0.5 rounded-full bg-purple-100 dark:bg-purple-900/40 text-purple-700 dark:text-purple-300 text-xs' }, selectedIds.size + ' selected') : null
                ]),
                renderConfigActions(attrs)
            ]),
            configPanelExpanded ? m('div', { class: 'p-3 space-y-4' }, [
                renderConfigDesignSettings(),
                renderConfigPoemQueue(attrs.mode)
            ]) : null,
            // Dialogs (fixed overlays) for the queue's own triggers.
            renderNoteOrderDialog(),
            renderCreateDialog(),
            renderAddPoemDialog()
        ]);
    }
};

// ── PoemLibrary component ─────────────────────────────────────────────

const PoemLibrary = {
    oninit: function () {
        poems = [];
        selectedIds = new Set();
        loading = false;
        loadError = null;
        addingPoem = false;
        pendingNotes = [];
        showNoteOrderDialog = false;
        showCreateDialog = false;
        showAddPoemDialog = false;
        addPoemTitle = '';
        addPoemAuthor = '';
        addPoemText = '';
        myBooks = [];
        myBooksLoading = false;
        myBooksError = null;
        // Issue 8: reset render dialog state
        showRenderDialog = false;
        pendingRenderBookId = null;
        pendingRenderCallback = null;
        renderSdCfg = {};
        // Gap 6: clear any per-scene render progress from a prior book/session (never a run still in flight)
        resetRenderProgressIfIdle();
        // Issue 9 / D6: block ChapBook actions when the AccountUsers role is absent
        roleWarning = lacksUserRole(page.context && page.context());
        // Edit re-reads its book on the next entry.
        editNeedsReload = true;
        loadPoems();
        loadMyBooks();
    },
    view: function () {
        return m('div', { class: 'p-4 max-w-5xl mx-auto w-full', 'data-testid': 'cb-library' }, [
            // Issue 9: role warning banner
            roleWarning ? m('div', { class: 'mb-4 p-3 rounded bg-yellow-50 dark:bg-yellow-900/20 border border-yellow-300 dark:border-yellow-700 text-sm text-yellow-800 dark:text-yellow-200 flex items-center gap-2' }, [
                m('span', { class: 'material-symbols-outlined text-yellow-500' }, 'warning'),
                'You need the AccountUsers role to use ChapBook features.'
            ]) : null,

            // Header (§6.4: the landing page is "ChapBooks"; the poem queue is its "Poems" section)
            m('div', { class: 'flex items-center gap-2 mb-4' }, [
                m('span', { class: 'material-symbols-outlined text-2xl text-purple-500' }, 'menu_book'),
                m('h2', { class: 'text-xl font-semibold dark:text-white', 'data-testid': 'cb-library-title' }, 'ChapBooks')
            ]),

            // The poem queue + Create (§7.2: only here). A successful create opens the book in Edit, guided, so
            // the old post-create "ChapBook created" strip is gone.
            m(ChapBookConfig, { mode: 'create' }),

            // My ChapBooks section
            m('div', { class: 'mt-6' }, [
                m('div', { class: 'flex items-center gap-2 mb-3' }, [
                    m('span', { class: 'material-symbols-outlined text-purple-500' }, 'auto_stories'),
                    m('h3', { class: 'text-base font-semibold dark:text-white' }, 'My ChapBooks'),
                    m('button', {
                        class: 'ml-auto px-2 py-1 rounded bg-gray-100 dark:bg-gray-700 text-xs dark:text-white hover:bg-gray-200',
                        onclick: loadMyBooks
                    }, [m('span', { class: 'material-symbols-outlined', style: 'font-size:14px;vertical-align:middle' }, 'refresh'), ' Refresh'])
                ]),
                myBooksLoading ? m('div', { class: 'text-sm text-gray-400' }, 'Loading...') :
                myBooksError ? m('div', { class: 'text-sm text-red-500' }, myBooksError) :
                myBooks.length === 0 ? m('div', { class: 'text-sm text-gray-400 dark:text-gray-500' }, 'No ChapBooks yet.') :
                m('div', { class: 'space-y-2' },
                    myBooks.map(function(b) {
                        return m('div', {
                            key: b.objectId,
                            class: 'flex items-center gap-3 px-3 py-2 rounded border border-gray-200 dark:border-gray-700 bg-white dark:bg-gray-900 hover:bg-purple-50 dark:hover:bg-purple-900/20'
                        }, [
                            m('span', { class: 'material-symbols-outlined text-purple-400' }, 'menu_book'),
                            m('span', {
                                class: 'flex-1 text-sm font-medium dark:text-white truncate cursor-pointer hover:text-purple-600',
                                onclick: function() { m.route.set(readRoute('cb', b.objectId)); }
                            }, b.name || b.slug || b.objectId),
                            m('span', { class: 'text-xs text-gray-400' }, b.bookStatus ? b.bookStatus.toLowerCase() : ''),
                            m('button', {
                                'data-testid': 'cb-book-read',
                                class: 'ml-auto px-2 py-1 rounded bg-purple-100 dark:bg-purple-900/30 text-purple-700 dark:text-purple-300 text-xs hover:bg-purple-200 flex items-center gap-1',
                                title: 'Read the book',
                                onclick: function() { m.route.set(readRoute('cb', b.objectId)); }
                            }, [m('span', { class: 'material-symbols-outlined', style: 'font-size:14px;vertical-align:middle' }, 'auto_stories'), ' Read']),
                            m('button', {
                                'data-testid': 'cb-book-edit',
                                class: 'px-2 py-1 rounded bg-indigo-100 dark:bg-indigo-900/30 text-indigo-700 dark:text-indigo-300 text-xs hover:bg-indigo-200 flex items-center gap-1',
                                title: 'Edit the book',
                                onclick: function() { m.route.set(editRoute('cb', b.objectId)); }
                            }, [m('span', { class: 'material-symbols-outlined', style: 'font-size:14px;vertical-align:middle' }, 'edit'), ' Edit']),
                            m('button', {
                                'data-testid': 'cb-book-delete-row',
                                class: 'px-2 py-1 rounded bg-red-100 dark:bg-red-900/30 text-red-600 dark:text-red-400 text-xs hover:bg-red-200',
                                title: 'Delete the book',
                                onclick: function() { doDeleteBook(b); }
                            }, [m('span', { class: 'material-symbols-outlined', style: 'font-size:14px;vertical-align:middle' }, 'delete')])
                        ]);
                    })
                )
            ])
            // Create/add-poem/note-order/render dialogs are hosted by ChapBookConfig above.
        ]);
    }
};

// ── ChapBook reader state ─────────────────────────────────────────────

let readerBookObjectId = null;
let readerBook = null;
let readerPages = [];
let readerLoading = false;
let readerError = null;
// P9-4 (V3 §40): the book's cover-art view (GET /{id}/covers); null when unread or the read failed. The reader's
// cover page (and the HTML export's cover) shows the APPROVED COVER render when there is one, else page 1's image.
let readerCovers = null;
// D5: page-flip reader nav state (cover = page 0, poem pages 1..N; fullscreen). Owned here and passed
// to the shared ReaderShell (components/readerShell.js), the same reader PictureBook uses — the shell
// mutates this object and provides keyboard nav, chevrons, page dots, fullscreen and HTML export.
let cbReader = { currentPage: 0, fullscreen: false };
// §4.3: the page Read should open on when it is entered from Edit › Pages (that page's objectId); consumed by the
// next reader load. Read → Edit goes the other way through readerCurrentPageOid().
let readerFocusOid = null;
let readerExporting = false;   // the bookHeader Export action's in-flight flag
// Poem objectIds carried from the create flow (the create step's selection), persisted per book so the
// Edit › Pages "Analyze poems" action survives a reload. Edit unions them with the server-derived ids (FIX C).
let readerPoemIds = [];

// FIX C: server-derived, localStorage-independent poem ids scoped to this book via the `book` FK.
async function fetchBookScopedPoemIds(bookObjectId) {
    if (!bookObjectId) return [];
    try {
        let resp = await fetch(cbBase() + '/poems?bookObjectId=' + encodeURIComponent(bookObjectId), {
            credentials: 'include', cache: 'no-store'
        });
        if (!resp.ok) return [];
        let arr = await resp.json();
        if (!Array.isArray(arr)) return [];
        return arr.map(function (p) { return p && p.objectId; }).filter(Boolean);
    } catch (_) {
        return [];
    }
}

async function loadReaderBook(bookObjectId) {
    readerLoading = true;
    readerError = null;
    m.redraw();
    try {
        try {
            let resp = await fetch(applicationPath + '/rest/model/search', {
                method: 'POST',
                headers: { 'Content-Type': 'application/json' },
                credentials: 'include',
                body: JSON.stringify({
                    schema: 'io.query',
                    type: 'olio.pb.book',
                    cache: false,
                    request: ['id','objectId','name','urn','groupId','organizationId','ownerId','description','slug','bookStatus','createdByObjectId','fixPageHeight'],
                    fields: [{ name: 'objectId', comparator: 'EQUALS', value: bookObjectId }]
                })
            });
            let body = resp.ok ? await resp.json() : null;
            let arr = Array.isArray(body) ? body : (body && body.results) ? body.results : [];
            readerBook = arr.length ? arr[0] : null;
        } catch (_) {
            readerBook = null;
        }
        // bookPages returns [{objectId, sceneIndex, title, blurb, summary, poemStanza, dataObjectId}, ...]
        // — poemStanza is visible immediately (6D) and dataObjectId is the render fallback image.
        // The cover-art view rides along (find-only on the server); its failure never blocks the pages.
        let loaded = await Promise.all([
            bookPages(bookObjectId),
            getCovers(bookObjectId).catch(function () { return null; })
        ]);
        let pages = loaded[0];
        readerPages = Array.isArray(pages) ? pages : [];
        readerCovers = loaded[1] || null;
        // §4.3: Edit › Pages → Read opens on the page that was selected there.
        if (readerFocusOid) {
            let fi = readerPages.findIndex(function (p) { return p && p.objectId === readerFocusOid; });
            if (fi >= 0) cbReader.currentPage = (readerFront().length - 1) + 1 + fi;
            readerFocusOid = null;
        }
    } catch (e) {
        readerError = e.message || 'Failed to load book';
        readerPages = [];
        readerCovers = null;
    }
    readerLoading = false;
    m.redraw();
}

// ── ChapBookReader component — dedicated poem-book reader (6B/6C/6D) ──

// Resolve a ChapBook scene's landscape image URL, matching renderChapBookPage's own resolution
// (direct imageUrl, else the MediaServlet path built from imageGroupPath + imageName).
function chapImageUrl(scene) {
    if (!scene) return null;
    return scene.imageUrl
        || ((scene.imageGroupPath && scene.imageName)
            ? applicationPath + '/media/' + am7client.dotPath(am7client.currentOrganization)
                + '/data.data' + scene.imageGroupPath + '/' + scene.imageName
            : null);
}

// Book title for the reader header/cover/export.
function readerTitle() {
    return (readerBook && (readerBook.name || readerBook.slug)) || 'ChapBook';
}

// P10-A 7: the reader's front pages (readerFrontPages, shared with the PB2 reader) - the cover page, preceded by
// a series-art page when the chapter's series has approved SERIES_ART and the chapter its own approved COVER.
// ReaderShell takes the count of pages BEFORE the cover (frontPages) and renders them through renderReaderSeriesArt.
function readerFront() { return readerFrontPages(readerCovers); }
function readerCoverEntry() { let f = readerFront(); return f[f.length - 1]; }

// The cover page's approved page-view ref (imageGroupPath + imageName, which chapImageUrl resolves): the COVER,
// else the series art standing in for it (P10-A 7), else null; never the unapproved latest.
function readerCoverRef() {
    return readerCoverEntry().ref;
}

// The cover page's title-safe band ('TOP' | 'BOTTOM' | null): where the cover page puts the title block.
function readerCoverBand() {
    return readerCoverEntry().band;
}

// The reader's and the export's cover image: the approved COVER render when there is one (else the series art
// standing in for it), else page 1's image.
function readerCoverImageUrl() {
    let ref = readerCoverRef();
    return ref ? chapImageUrl(ref) : chapImageUrl(readerPages[0]);
}

// ReaderShell front-page slot (P10-A 7): the series' approved SERIES_ART render as the page before the cover. Same
// coverPageLayout frame as a real cover; the title block (a 'Series' kicker over the book title) sits in the art's
// title-safe band, and its button goes on to the cover page. The export does not include this page (its cover is
// readerCoverImageUrl).
function renderReaderSeriesArt(i, nav) {
    let entry = readerFront()[i];
    let img = entry && entry.ref ? chapImageUrl(entry.ref) : null;
    let band = entry ? entry.band : null;
    let justify = band === 'TOP' ? 'justify-start' : (band === 'BOTTOM' ? 'justify-end' : 'justify-center');
    let lay = coverPageLayout(true);
    return m('div', {
        'data-cb-series-art': true,
        'data-cb-series-art-band': band || '',
        class: 'flex flex-col items-center ' + justify + ' ' + lay.frame + ' relative overflow-hidden rounded-lg',
        style: 'background: linear-gradient(135deg, #1a2a3e 0%, #1e163e 50%, #24104a 100%);'
    }, [
        img ? m('img', { 'data-cb-series-art-image': true, src: img, class: 'absolute inset-0 w-full h-full ' + lay.image + ' opacity-100' }) : null,
        m('div', { class: 'relative z-10 text-center ' + lay.block }, [
            m('div', { class: 'text-blue-200 uppercase tracking-widest ' + lay.kicker }, 'Series'),
            m('h1', { 'data-cb-series-art-title': true, class: lay.title, style: 'text-shadow: 0 2px 8px rgba(0,0,0,0.7); font-family: Georgia, serif;' }, readerTitle()),
            m('div', { class: lay.meta }, [
                m('button', {
                    class: lay.button + ' bg-white/20 hover:bg-white/30 text-white rounded-full backdrop-blur-sm transition-colors',
                    onclick: function () { nav.goToPage(nav.coverPage); }
                }, [m('span', { class: 'material-symbols-outlined align-middle mr-1 text-base' }, 'arrow_forward'), 'Cover'])
            ])
        ])
    ]);
}

// ReaderShell cover slot (page 0, after any front page) — mirrors PictureBook's cover but with ChapBook poem-book
// styling. With an approved cover render (P9-4, V3 §40) - or the series art standing in for it (P10-A 7) - the art
// is shown undimmed, whole, in a fixed-aspect frame, and the slim title block sits in the title-safe band
// (P9-8, 238 d; coverPageLayout).
function renderReaderCover(nav) {
    let entry = readerCoverEntry();
    let ref = entry.ref;
    let coverImg = readerCoverImageUrl();
    let band = ref ? entry.band : null;
    let justify = band === 'TOP' ? 'justify-start' : (band === 'BOTTOM' ? 'justify-end' : 'justify-center');
    let lay = coverPageLayout(!!ref);
    return m('div', {
        'data-cb-cover-source': ref ? entry.source : (coverImg ? 'page' : 'none'),
        'data-cb-cover-band': band || '',
        class: 'flex flex-col items-center ' + justify + ' ' + lay.frame + ' relative overflow-hidden rounded-lg',
        style: 'background: linear-gradient(135deg, #2a1a3e 0%, #1e163e 50%, #34104a 100%);'
    }, [
        coverImg ? m('img', {
            'data-cb-cover-image': true,
            src: coverImg,
            class: 'absolute inset-0 w-full h-full ' + lay.image + ' ' + (ref ? 'opacity-100' : 'opacity-50')
        }) : null,
        m('div', { class: 'relative z-10 text-center ' + lay.block }, [
            m('h1', {
                class: lay.title,
                style: 'text-shadow: 0 2px 8px rgba(0,0,0,0.7); font-family: Georgia, serif;'
            }, readerTitle()),
            m('div', { class: lay.meta }, [
                m('p', { class: lay.count },
                    readerPages.length + ' Page' + (readerPages.length !== 1 ? 's' : '')),
                m('button', {
                    class: lay.button + ' bg-white/20 hover:bg-white/30 text-white rounded-full backdrop-blur-sm transition-colors',
                    onclick: function () { nav.goToPage((nav.coverPage | 0) + 1); }
                }, [
                    m('span', { class: 'material-symbols-outlined align-middle mr-1 text-base' }, 'arrow_forward'),
                    'Begin'
                ])
            ])
        ])
    ]);
}

// ReaderShell page slot (pageNumber is 1-based) — the existing landscape page + a page label.
function renderReaderPage(scene, pageNumber) {
    // Honor the book-level fixPageHeight clamp so the reader view matches the editor/print view.
    let fixPageHeight = !!(readerBook && readerBook.fixPageHeight);
    return m('div', { class: 'rounded-lg overflow-hidden border border-gray-200 dark:border-gray-700' }, [
        renderChapBookPage(scene, undefined, fixPageHeight),
        m('div', { class: 'px-3 py-1.5 text-xs text-gray-400 text-center bg-gray-50 dark:bg-gray-800/50' },
            'Page ' + pageNumber + ' of ' + readerPages.length)
    ]);
}

function renderReaderLoading() {
    return m('div', { class: 'text-sm text-gray-500 dark:text-gray-400 py-12 text-center' }, 'Loading book...');
}

function renderReaderError() {
    return m('div', { class: 'text-sm text-red-500 py-12 text-center' }, 'Error: ' + readerError);
}

function renderReaderEmpty() {
    return m('div', { class: 'text-center py-12' }, [
        m('span', { class: 'material-symbols-outlined text-5xl text-gray-300 mb-4' }, 'auto_stories'),
        m('div', { class: 'text-sm text-gray-500 dark:text-gray-400' }, 'No pages in this book yet.')
    ]);
}

// ── Read mode header (§4.1, §8.1) ─────────────────────────────────────
// Read has no editing controls: page flip, export, fullscreen and the Read | Edit toggle. The header is the shared
// bookHeader; ReaderShell's own header row is hidden outside fullscreen (it has no option to suppress it — see
// readerShellHeaderClass) and is the only chrome inside fullscreen, where the shell's overlay covers the page.

/** ReaderShell nav arithmetic, mirrored for the bookHeader controls (front pages, then the cover, then pages). */
function readerNav() {
    let front = Math.max(0, readerFront().length - 1);
    let total = readerPages.length + 1 + front;
    return {
        front: front,
        coverPage: front,
        total: total,
        currentPage: cbReader.currentPage,
        goToPage: function (n) { cbReader.currentPage = Math.max(0, Math.min(n, total - 1)); m.redraw(); }
    };
}

/** The page objectId Read is showing, or null on a front page / the cover. Pure over reader state. */
function readerCurrentPageOid() {
    let nav = readerNav();
    let idx = cbReader.currentPage - nav.front - 1;
    let p = idx >= 0 ? readerPages[idx] : null;
    return p && p.objectId ? p.objectId : null;
}

/** Read → Edit keeps the place: Edit › Pages › the current page, on its Page tab (§4.3, §8.1). Pure. */
function readerEditRoute(bookObjectId, pageOid) {
    return pageOid ? editLink('cb', bookObjectId, { type: 'page', id: pageOid, tab: 'page' }) : editRoute('cb', bookObjectId, 'pages');
}

function readerPageLabel() {
    let nav = readerNav();
    let cp = cbReader.currentPage;
    if (cp < nav.coverPage) return 'Series art';
    if (cp === nav.coverPage) return 'Cover';
    return 'Page ' + (cp - nav.front) + ' of ' + readerPages.length;
}

async function exportReaderBook() {
    if (readerExporting || !readerPages.length) return;
    readerExporting = true;
    m.redraw();
    try {
        await exportBook({
            pages: readerPages,
            title: readerTitle(),
            imageUrlFor: chapImageUrl,
            coverImageUrl: readerCoverImageUrl,
            countNoun: 'Page',
            buildPageHtml: function (p, i, imgB64, total) {
                return chapExportPageHtml(p, i, imgB64, total, !!(readerBook && readerBook.fixPageHeight));
            },
            titleSuffix: 'ChapBook',
            nameFallback: 'chapbook',
            nameSuffix: '-chapbook.html',
            toast: 'ChapBook exported'
        });
    } finally {
        readerExporting = false;
        m.redraw();
    }
}

function renderReaderHeader() {
    let nav = readerNav();
    let cp = cbReader.currentPage;
    return bookHeader({
        kind: 'cb',
        mode: 'read',
        bookObjectId: readerBookObjectId,
        hideBack: !!cbReader.fullscreen,
        title: readerTitle(),
        pageLabel: readerPageLabel(),
        leftNav: [iconBtn('chevron_left', 'Previous page', function () { nav.goToPage(cp - 1); }, { 'data-testid': 'cb-read-prev', disabled: cp === 0 })],
        rightNav: [iconBtn('chevron_right', 'Next page', function () { nav.goToPage(cp + 1); }, { 'data-testid': 'cb-read-next', disabled: cp >= nav.total - 1 })],
        actions: [
            iconBtn(readerExporting ? 'hourglass_empty' : 'download', 'Export as HTML', exportReaderBook, { 'data-testid': 'cb-read-export', disabled: readerExporting || !readerPages.length }),
            iconBtn(cbReader.fullscreen ? 'fullscreen_exit' : 'fullscreen', cbReader.fullscreen ? 'Exit fullscreen' : 'Fullscreen',
                function () { cbReader.fullscreen = !cbReader.fullscreen; m.redraw(); }, { 'data-testid': 'cb-read-fullscreen' })
        ],
        onMode: function (mode) {
            if (mode !== 'edit') return;
            guardedRoute(readerEditRoute(readerBookObjectId, readerCurrentPageOid()));
        }
    });
}

// Self-contained-HTML export page section for ChapBook: poem stanza over the landscape image.
// fixPageHeight (book-level flag) governs printing: when true, clamp the page to a FIXED height with
// hidden overflow so printed pages stay uniform (an overflowing poem is truncated), matching the
// on-screen clamp and reusing the same 70vh basis. Off/absent → grow behavior unchanged. The book is
// NOT a param here (the shared export engine calls this (page,i,imgB64,total)); each call site resolves
// the correct book's flag (readerBook vs reviewBook) and passes it in.
function chapExportPageHtml(scene, i, imgB64, total, fixPageHeight) {
    let stanza = scene.poemStanza || scene.blurb || '';
    let title = scene.title || '';
    let sceneStyle = fixPageHeight ? ' style="height:70vh; overflow:hidden;"' : '';
    let out = '\n    <div class="scene"' + sceneStyle + '>\n';
    if (imgB64) out += '      <img src="' + imgB64 + '" alt="' + escHtml(title) + '" />\n';
    out += '      <p class="blurb" style="white-space:pre-wrap;">' + escHtml(stanza) + '</p>\n';
    if (title) out += '      <div class="characters">' + escHtml(title) + '</div>\n';
    out += '      <div class="page-num">Page ' + (i + 1) + ' of ' + total + '</div>\n';
    out += '    </div>\n';
    return out;
}

// §8.1: Read mode. Kept: bookHeader (Read), the ReaderShell body (front pages, cover, series art, page flip, export,
// fullscreen). Removed: the ChapBookConfig panel (→ the library and Edit › Book / Style), the Review button (→ the
// mode toggle), the chat-config picker and Analyze (→ Edit › Book / Edit › Pages), and the role banner (Read
// needs no role — every action that does lives in Edit).
function initReader(bookObjectId) {
    readerBookObjectId = bookObjectId || null;
    readerBook = null;
    readerPages = [];
    readerError = null;
    readerExporting = false;
    // D5: reset page-flip nav to the cover on every open (an Edit › Pages focus is applied after the load).
    cbReader.currentPage = 0;
    cbReader.fullscreen = false;
    // Gap 6: clear any per-scene render progress from a prior book/session (never a run still in flight)
    resetRenderProgressIfIdle();
    // Edit re-reads its book on the next entry (pages may have been rendered or changed elsewhere).
    editNeedsReload = true;
    if (readerBookObjectId) loadReaderBook(readerBookObjectId);
}

const ChapBookReader = {
    oninit: function (vnode) { initReader(vnode.attrs.bookObjectId); },
    view: function () {
        let fs = !!cbReader.fullscreen;
        if (readerPages.length) readerLastOid = readerCurrentPageOid();
        // flex-1: [role=main] is a flex row (router.js pageLayout), so without it this wrapper sizes to
        // the shell's max-w-3xl content and sits left-pinned instead of filling main (ledger §6.C 244 c).
        return m('div', { class: 'flex-1 flex flex-col min-w-0', 'data-testid': 'cb-reader', 'data-book-mode': 'read' }, [
            // Shared page-flip reader (same component PictureBook uses).
            m(ReaderShell, {
                state: cbReader,
                pages: readerPages,
                title: readerTitle(),
                pageNoun: 'Page',
                loading: readerLoading,
                error: readerError,
                renderLoading: renderReaderLoading,
                renderError: renderReaderError,
                renderEmpty: renderReaderEmpty,
                // P10-A 7: the series-art page before the cover, when the chapter has one (readerFrontPages).
                frontPages: readerFront().length - 1,
                renderFrontPage: renderReaderSeriesArt,
                frontPageLabel: function () { return 'Series art'; },
                renderCover: renderReaderCover,
                renderPage: renderReaderPage,
                imageUrlFor: chapImageUrl,
                // The Read header IS bookHeader, in both normal and fullscreen view (ReaderShell renderHeader slot,
                // design §4.1 / D5) — the shell draws no second header.
                renderHeader: function () { return renderReaderHeader(); },
                // Export params — self-contained ChapBook HTML with poem text over each landscape image; the
                // export's cover is the reader's (approved COVER render, else page 1).
                coverImageUrl: readerCoverImageUrl,
                // Thread the reader book's fixPageHeight clamp into the shared export engine.
                exportPageHtml: function (p, i, imgB64, total) {
                    return chapExportPageHtml(p, i, imgB64, total, !!(readerBook && readerBook.fixPageHeight));
                },
                exportCountNoun: 'Page',
                exportTitleSuffix: 'ChapBook',
                exportNameFallback: 'chapbook',
                exportNameSuffix: '-chapbook.html',
                exportToast: 'ChapBook exported'
            })
        ]);
    }
};

// ── ChapBookReview — pre-render editing panel ─────────────────────────

const FONT_OPTIONS = [
    { value: '', label: 'Default' },
    { value: 'system-ui, sans-serif', label: 'System UI' },
    { value: 'Georgia, serif', label: 'Serif' },
    { value: '"Courier New", monospace', label: 'Monospace' },
    { value: 'cursive', label: 'Cursive' },
    { value: 'Impact, fantasy', label: 'Display' }
];

let reviewBookObjectId = null;
let reviewBook = null;
let reviewScenes = [];
// P10-C 4: the review is master/detail (the Characters tab's list ↔ detail layout) — one page card at a
// time, chosen from the page list. The selection is the page's objectId, so it survives a reload; a
// reload that no longer finds it (Remove) lands on the page that took its index (ensureReviewSelection).
let reviewSelectedOid = null;
let reviewLoading = false;
// 266 j (P10-D 5): the book whose "N of N pages have no LLM landscape prompt" toast has been shown for this
// entry into the review. loadReviewBook is also the reload after split / merge / remove, and each reload
// re-fired the toast (a split showed it twice). Reset by ChapBookReview.oninit, so re-entering says it again.
let placeholderToastedFor = null;
let reviewError = null;
let reviewRendering = false;
let reviewGroupId = null;
let reviewExporting = false;   // toolbar Export-as-HTML in-flight flag
// P9-8 (238 k): the review's cover-art view (GET /{book}/covers, read with the pages); null when unread or
// the read failed. Only the export reads it.
let reviewCovers = null;

// P10-C 4: index of the selected page in reviewScenes; -1 when nothing is selected or the page is gone.
function selectedReviewIndex() {
    if (!reviewSelectedOid) return -1;
    for (let i = 0; i < reviewScenes.length; i++) {
        if (reviewScenes[i].objectId === reviewSelectedOid) return i;
    }
    return -1;
}

// P10-C 4: keep the selection valid after a (re)load. The current page stays selected when it is still
// present (split, merge-as-survivor, save); otherwise the page now at preferIdx (clamped — so Remove
// lands on the page that moved up, and removing the last page lands on the new last page); else the
// first page; null with no pages.
function ensureReviewSelection(preferIdx) {
    if (selectedReviewIndex() >= 0) return reviewSelectedOid;
    if (!reviewScenes.length) { reviewSelectedOid = null; return null; }
    let idx = (typeof preferIdx === 'number' && preferIdx >= 0) ? Math.min(preferIdx, reviewScenes.length - 1) : 0;
    reviewSelectedOid = reviewScenes[idx].objectId || null;
    return reviewSelectedOid;
}

function selectReviewPage(oid) {
    reviewSelectedOid = oid || null;
    m.redraw();
}

// The review export's cover image: the approved COVER render when the book has one (the same source as the
// reader's cover page, P9-8 238 k), else page 1's already-resolved preview as before; null with neither.
function reviewCoverImageUrl() {
    let ref = coverImageRefFor(reviewCovers, 'COVER', false);
    if (ref) return chapImageUrl(ref);
    return reviewScenes.length ? (reviewSceneImageUrls[reviewScenes[0].objectId] || null) : null;
}

// Deferred Stage-1 item: export the reviewed book as a self-contained HTML file (same engine the
// reader uses). Images come from the already-resolved review previews (reviewSceneImageUrls), so the
// export reflects exactly what the reviewer sees; the cover is the approved COVER render when there is one.
async function exportReviewBook() {
    if (reviewExporting || !reviewScenes.length) return;
    reviewExporting = true;
    m.redraw();
    try {
        await exportBook({
            pages: reviewScenes,
            title: (reviewBook && (reviewBook.name || reviewBook.slug)) || 'ChapBook',
            imageUrlFor: function (s) { return reviewSceneImageUrls[s.objectId] || null; },
            coverImageUrl: reviewCoverImageUrl,
            // Thread the review book's fixPageHeight clamp into the shared export engine.
            buildPageHtml: function (p, i, imgB64, total) {
                return chapExportPageHtml(p, i, imgB64, total, !!(reviewBook && reviewBook.fixPageHeight));
            },
            countNoun: 'Page',
            titleSuffix: 'ChapBook',
            nameFallback: 'chapbook',
            nameSuffix: '-chapbook.html',
            toast: 'ChapBook exported'
        });
    } finally {
        reviewExporting = false;
        m.redraw();
    }
}

// Book-level shared style defaults (D2): the toolbar edits these and fans them out to every scene as
// the book default; a scene can still override any of them locally afterward. Initialised from the
// first scene on load so the toolbar reflects the current book style.
let bookStyle = { pageFont: '', pageTextColor: '', pageBgColor: '', pageBgOpacity: null, pageTextAlign: '' };
let bookSdExpanded = false;   // toolbar "Book image settings" collapsible (shared SD config panel)

// ── Per-scene SD-config overrides (Gap 8) ─────────────────────────────
// Mirrors PB2's sceneOverrides (workflows/pictureBook.js): each is a real olio.sd.config whose SPARSE
// delta (persisted override + fields the user just edited) is sent — never a materialized full record,
// which would make "overridden" indistinguishable from "default". The override editor is now the shared
// SdConfigPanel (attrs.inst) instead of the generic object view, so the same field set/options appear
// as everywhere else; the instance is still prepared with forms.sdConfigOverrides and delta semantics
// (computeSceneOverrideDelta) are unchanged. Unlike PB2, which sends the delta inline at generate time,
// a ChapBook scene has no sceneNode, so the override is PERSISTED on the scene via
// PUT /rest/olio/picture-book/scene/{oid}/config-override.
let sceneOverrideInsts = {};    // objectId → am7model instance (forms.sdConfigOverrides)
let sceneOverrideExpanded = {}; // objectId → bool (mount the override panel only when open)

// Identity/transient fields never diffed into a per-scene delta nor sent as part of the override.
const SD_CONFIG_IDENTITY = ['id', 'objectId', 'urn', 'ownerId', 'groupId', 'organizationId', 'groupPath', 'organizationPath', 'narration'];
// P0-10d: fields the server drops from a book-level SD config merge (PbBookUtil.BOOK_SD_CONFIG_SKIP);
// stripped client-side too so neither the keyed instance nor the wire carries them.
const BOOK_SD_CONFIG_SKIP = ['name', 'description', 'imagePath', 'imageName', 'tags', 'controls', 'attributes'];

async function patchScene(sceneObjectId, changes) {
    let body = Object.assign({ schema: 'olio.pb.scene', objectId: sceneObjectId }, changes);
    let resp = await fetch(applicationPath + '/rest/model', {
        method: 'PATCH',
        headers: { 'Content-Type': 'application/json' },
        credentials: 'include',
        body: JSON.stringify(body)
    });
    if (!resp.ok) throw new Error('Patch scene failed: ' + resp.status);
    return resp.json();
}

// Book-level fixPageHeight PATCH body (pure, unit-tested). olio.pb.book inherits common.nameId's `\S`
// rule on `name`, so a PATCH that omits `name` fails validation and the write silently no-ops
// (model-api.md — the same trap patchSceneFields guards). The body therefore carries schema +
// identity (id + objectId) + the validated name (taken from the ALREADY-LOADED book, NOT a
// freshly-created record whose name would be null) + the changed fixPageHeight field.
function buildBookPatchBody(book, fixPageHeight) {
    return {
        schema: 'olio.pb.book',
        id: book.id,
        objectId: book.objectId,
        name: book.name || '',
        fixPageHeight: !!fixPageHeight
    };
}

// PATCH the book's fixPageHeight via /rest/model (same raw-fetch idiom as patchScene). ModelService
// returns HTTP 200 with a bare boolean body: `true` when AccessPoint.update persisted, `false` when
// the write no-oped (e.g. a validation failure). So success is result === true — the caller MUST NOT
// treat a 200 alone as success.
async function patchBookFixPageHeight(book, value) {
    let resp = await fetch(applicationPath + '/rest/model', {
        method: 'PATCH',
        headers: { 'Content-Type': 'application/json' },
        credentials: 'include',
        body: JSON.stringify(buildBookPatchBody(book, value))
    });
    if (!resp.ok) return false;
    let result = await resp.json();
    return result === true;
}

// Toggle the book-level print clamp. Follows the PATCH rules exactly: sends the validated-name body
// above and does NOT assume success — it checks the returned boolean and only mutates the in-memory
// book + redraws (so the reader/export re-renders clamped/unclamped immediately) when the write
// actually took. On a false/failed result the local flag is left unchanged (the checkbox reverts on
// redraw) and an error toast is shown. Operates on whichever book the current view loaded (reviewBook
// or readerBook), passed in by the caller.
async function setBookFixPageHeight(book, value) {
    if (!book || !book.objectId) return;
    let ok = false;
    try {
        ok = await patchBookFixPageHeight(book, value);
    } catch (e) {
        page.toast('error', 'Failed to update fixed page height: ' + (e.message || ''));
        m.redraw();
        return;
    }
    if (!ok) {
        page.toast('error', 'Failed to update fixed page height');
        m.redraw();
        return;
    }
    book.fixPageHeight = !!value;
    page.toast('success', value ? 'Fixed page height: on' : 'Fixed page height: off');
    m.redraw();
}

// Delete a ChapBook scene through the dedicated endpoint, which deletes the scene AND reindexes the
// remaining scenes server-side (so sceneIndex stays contiguous). Replaces the old generic
// DELETE /rest/model/olio.pb.scene/{oid}, which left holes in the index for the client to patch.
async function deleteChapBookScene(sceneObjectId) {
    let resp = await fetch(cbBase() + '/scene/' + sceneObjectId, {
        method: 'DELETE',
        credentials: 'include'
    });
    if (!resp.ok) throw new Error('Delete scene failed: ' + resp.status);
    return resp.json();
}

// Merge the NEXT scene up into this one: the backend sets poemStanza = this + "\n" + next, marks
// imageStale=true (the existing image no longer matches the combined stanza), and deletes the next
// scene then reindexes — all server-side and atomic. The absorbing scene's sdPrompt/promptLocked are
// PRESERVED (only imageStale is flagged), so a reviewed prompt survives a merge and the user re-renders
// when ready. Replaces the old client-side patch-then-delete, which could leave a half-merged book if
// the delete failed.
async function mergeChapBookSceneUp(sceneObjectId) {
    let resp = await fetch(cbBase() + '/scene/' + sceneObjectId + '/merge-up', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        credentials: 'include'
    });
    if (!resp.ok) throw new Error('Merge scene failed: ' + resp.status);
    return resp.json();
}

// P10-C 4: split is server-side (ChapBookUtil.splitScene) like merge-up — the scene keeps the first half of
// its stanza, a NEW scene directly after it takes the second half, and the book is reindexed. The server
// creates the new page BEFORE truncating this one, so a failed split loses no text. Replaces the client-side
// create (POST /rest/model/olio.pb.scene — a route that does not exist, so every split 404'd after the page
// had already been truncated). Returns {split, sceneObjectId: <the NEW scene>}.
async function splitChapBookScene(sceneObjectId) {
    let resp = await fetch(cbBase() + '/scene/' + sceneObjectId + '/split', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        credentials: 'include'
    });
    if (!resp.ok) throw new Error('Split scene failed: ' + resp.status);
    return resp.json();
}

// Fetch only the fields needed by the review panel — avoids /full's planMost(true)
// which chains olio.pb.scene → sceneNode → workflow → run → chatConfig → charPerson → ...
// and exceeds BaseRecord's max depth.
async function loadSceneFields(sceneObjectId) {
    let resp = await fetch(applicationPath + '/rest/model/search', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        credentials: 'include',
        body: JSON.stringify({
            schema: 'io.query',
            type: 'olio.pb.scene',
            cache: false,
            request: ['id', 'objectId', 'groupId', 'name', 'pageFont', 'pageBgColor', 'pageBgOpacity', 'pageTextAlign', 'pageTextColor', 'sceneIndex', 'imageStale'],
            fields: [{ name: 'objectId', comparator: 'EQUALS', value: sceneObjectId }],
            recordCount: 1
        })
    });
    if (!resp.ok) throw new Error('Load scene failed: ' + resp.status);
    let body = await resp.json();
    if (Array.isArray(body)) return body[0] || null;
    if (body && body.results) return body.results[0] || null;
    return null;
}

// S8: the three scene fields a v3 page render reads back — the image the page node pointed the scene at
// (PbNodeExecutor.executeChapBookPage patches imageObjectId + imageStale; the job outcome carries only the
// artifact) and the persisted override the one-shot overlay is merged under. Same by-objectId, cache:false
// search idiom as loadSceneFields (never /full: planMost chains through sceneNode → workflow → run and
// exceeds the depth limit; never nodeView: it runs the drift scan). Returns null when the scene is gone.
async function loadSceneRenderFields(sceneObjectId) {
    let resp = await fetch(applicationPath + '/rest/model/search', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        credentials: 'include',
        body: JSON.stringify({
            schema: 'io.query',
            type: 'olio.pb.scene',
            cache: false,
            request: ['id', 'objectId', 'configOverride', 'imageObjectId', 'imageStale'],
            fields: [{ name: 'objectId', comparator: 'EQUALS', value: sceneObjectId }],
            recordCount: 1
        })
    });
    if (!resp.ok) throw new Error('Load scene failed: ' + resp.status);
    let body = await resp.json();
    let row = Array.isArray(body) ? body[0] : (body && body.results) ? body.results[0] : null;
    if (!row) return null;
    return {
        objectId: row.objectId,
        configOverride: row.configOverride || null,
        imageObjectId: row.imageObjectId || null,
        imageStale: !!row.imageStale
    };
}

// Gap 8 + skip-render + toolbar: batch-read every scene's persisted per-page fields in one query.
// bookPages()/pages projects none of these, so they are fetched here scoped by groupId + organizationId
// (both NUMBERS — a data.directory-derived list query needs an explicit organizationId or PBAC denies),
// cache:false for a fresh read. configOverride/sdPrompt/imageObjectId/promptLocked drive the un-prompted
// affordance and per-scene override editor; name is required so the fan-out PATCH carries the validated
// name field; pageFont/pageBgColor/pageTextAlign/pageTextColor let the toolbar reflect and edit each
// scene's style; imageStale flags a scene whose image no longer matches an edited stanza. Returns a map
// { objectId → { name, configOverride, sdPrompt, imageObjectId, promptLocked, pageFont, pageBgColor,
//                pageTextAlign, pageTextColor, imageStale } }.
async function loadSceneOverrides(groupId) {
    let orgId = page && page.user ? page.user.organizationId : null;
    if (groupId == null || orgId == null) return {};
    let resp = await fetch(applicationPath + '/rest/model/search', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        credentials: 'include',
        body: JSON.stringify({
            schema: 'io.query',
            type: 'olio.pb.scene',
            cache: false,
            request: ['id', 'objectId', 'name', 'configOverride', 'sdPrompt', 'imageObjectId', 'promptLocked',
                'pageFont', 'pageBgColor', 'pageBgOpacity', 'pageTextAlign', 'pageTextColor', 'imageStale', 'mood',
                'location', 'locationVariant'],
            fields: [
                { name: 'groupId', comparator: 'EQUALS', value: Number(groupId) },
                { name: 'organizationId', comparator: 'EQUALS', value: Number(orgId) }
            ],
            recordCount: 500
        })
    });
    if (!resp.ok) throw new Error('Load overrides failed: ' + resp.status);
    let body = await resp.json();
    let rows = Array.isArray(body) ? body : (body && body.results) ? body.results : [];
    let map = {};
    rows.forEach(function (r) {
        if (r && r.objectId) {
            map[r.objectId] = {
                name: r.name || '',
                configOverride: r.configOverride || null,
                sdPrompt: r.sdPrompt || '',
                imageObjectId: r.imageObjectId || null,
                promptLocked: !!r.promptLocked,
                pageFont: r.pageFont || '',
                pageBgColor: r.pageBgColor || '',
                pageBgOpacity: (r.pageBgOpacity != null ? r.pageBgOpacity : null),
                pageTextAlign: r.pageTextAlign || '',
                pageTextColor: r.pageTextColor || '',
                imageStale: !!r.imageStale,
                mood: r.mood || '',
                location: locationRef(r.location),
                locationVariant: locationRef(r.locationVariant)
            };
        }
    });
    return map;
}

// A scene's location / locationVariant FK arrives as the sub-model's common fields (objectId + name)
// or null when cleared (a cleared FK is stored as 0 and reads back as a null nested record).
function locationRef(rec) {
    if (!rec || typeof rec !== 'object' || !rec.objectId) return null;
    return { objectId: rec.objectId, name: rec.name || '' };
}

/** "located: Tavern / dusk" for the page card chip, or "unlocated" when the scene has no location. Pure. */
function pageLocationLabel(scene) {
    let loc = scene && scene.location;
    if (!loc || !loc.objectId) return 'unlocated';
    let v = scene.locationVariant;
    return 'located: ' + (loc.name || loc.objectId) + (v && v.objectId ? ' / ' + (v.name || v.objectId) : '');
}

// Gap 8: persist (or clear) a scene's sparse override. A null/blank body clears the field; a
// non-blank body must be sparse olio.sd.config JSON carrying its schema, or the backend returns 400.
async function putSceneConfigOverride(sceneObjectId, configOverrideString) {
    let resp = await fetch(applicationPath + '/rest/olio/picture-book/scene/' + sceneObjectId + '/config-override', {
        method: 'PUT',
        headers: { 'Content-Type': 'application/json' },
        credentials: 'include',
        body: JSON.stringify({ configOverride: configOverrideString == null ? null : configOverrideString })
    });
    if (!resp.ok) throw new Error('Save override failed: ' + resp.status);
    return resp.json();
}

// Landscape prompt: persist (or clear) a scene's LLM landscape prompt verbatim. Modeled on
// putSceneConfigOverride — same fetch idiom, PUT to the fixed backend contract at
// /rest/olio/chap-book/scene/{oid}/prompt with body { sdPrompt }. A null / blank value CLEARS the
// stored prompt (the backend treats absent / JSON-null / blank as a clear); a non-blank value is stored
// exactly as given. Returns the prompt-write body
// { updated, compositionUpdated, sceneUpdated, promptLocked[, compositionObjectId][, error] } — callers must
// classify it with promptWriteOutcome: a 200 can mean nothing landed (updated:false) or a partial write
// (the composition landed, the scene mirror did not).
async function putSceneLandscapePrompt(sceneObjectId, sdPrompt) {
    let value = (sdPrompt == null || !String(sdPrompt).trim()) ? null : sdPrompt;
    let resp = await fetch(cbBase() + '/scene/' + sceneObjectId + '/prompt', {
        method: 'PUT',
        headers: { 'Content-Type': 'application/json' },
        credentials: 'include',
        body: JSON.stringify({ sdPrompt: value })
    });
    if (!resp.ok) throw new Error('Save prompt failed: ' + resp.status);
    return resp.json();
}

// Resolve (and cache-bust) a scene's current image into the review-card preview map. Each render
// produces a NEW data.data objectId, so re-reading scene.imageObjectId through resolveImageUrl (keyed
// by objectId) yields the fresh URL — the same refresh the book-render flow does via renderSceneUrls.
async function refreshSceneImage(scene) {
    if (!scene || !scene.objectId || !scene.imageObjectId) return;
    try {
        let url = await resolveImageUrl(scene.imageObjectId);
        if (url) {
            reviewSceneImageUrls[scene.objectId] = url;
            m.redraw();
        }
    } catch (_) {}
}

// P10-C 1: after a re-render that sent NO prompt override, the server may have REPLACED the page's
// stored prompt (a placeholder recovered through the LLM lands on the scene as the new, unlocked
// mirror). The render result does not carry the prompt, so the card re-reads the scene's own
// sdPrompt / promptLocked (fresh, uncached) — otherwise the textarea keeps showing the placeholder
// under an image that is the poem. Never overwrites an unsaved edit (the 'sdPrompt' dirty mark).
// Resolves true when the card changed. Exported for the unit test.
async function refreshScenePrompt(scene) {
    if (!scene || !scene.objectId) return false;
    if (scene._dirty && scene._dirty.has('sdPrompt')) return false;
    let orgId = page && page.user ? page.user.organizationId : null;
    if (orgId == null) return false;
    try {
        let resp = await fetch(applicationPath + '/rest/model/search', {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            credentials: 'include',
            body: JSON.stringify({
                schema: 'io.query',
                type: 'olio.pb.scene',
                cache: false,
                request: ['id', 'objectId', 'sdPrompt', 'promptLocked'],
                fields: [
                    { name: 'objectId', comparator: 'EQUALS', value: scene.objectId },
                    { name: 'organizationId', comparator: 'EQUALS', value: Number(orgId) }
                ],
                recordCount: 1
            })
        });
        if (!resp.ok) return false;
        let body = await resp.json();
        let rows = Array.isArray(body) ? body : (body && body.results) ? body.results : [];
        let row = rows.find(function (r) { return r && r.objectId === scene.objectId; });
        if (!row) return false;
        let sdPrompt = row.sdPrompt || '';
        let promptLocked = !!row.promptLocked;
        let changed = (scene.sdPrompt || '') !== sdPrompt || !!scene.promptLocked !== promptLocked;
        if (changed) {
            scene.sdPrompt = sdPrompt;
            scene.promptLocked = promptLocked;
            m.redraw();
        }
        return changed;
    } catch (_) {
        return false;
    }
}

async function loadReviewBook(bookObjectId) {
    // P10-C 4: where the selected page sat before this reload — the fallback when it is gone (Remove).
    let prevIdx = selectedReviewIndex();
    reviewLoading = true;
    reviewError = null;
    reviewScenes = [];
    reviewGroupId = null;
    // Gap 8: drop cached override instances from any prior book so they rebuild from fresh data.
    sceneOverrideInsts = {};
    sceneOverrideExpanded = {};
    // Landscape-prompt review: drop any prior book's resolved preview URLs.
    reviewSceneImageUrls = {};
    reviewCovers = null;
    m.redraw();
    try {
        try {
            let resp = await fetch(applicationPath + '/rest/model/search', {
                method: 'POST',
                headers: { 'Content-Type': 'application/json' },
                credentials: 'include',
                body: JSON.stringify({
                    schema: 'io.query',
                    type: 'olio.pb.book',
                    cache: false,
                    request: ['id', 'objectId', 'name', 'slug', 'bookStatus', 'fixPageHeight', 'maxLinesPerPage'],
                    fields: [{ name: 'objectId', comparator: 'EQUALS', value: bookObjectId }]
                })
            });
            let body = resp.ok ? await resp.json() : null;
            let arr = Array.isArray(body) ? body : (body && body.results) ? body.results : [];
            reviewBook = arr.length ? arr[0] : null;
        } catch (_) {
            reviewBook = null;
        }
        // bookPages returns ordered scenes with poemStanza + title already populated (6D verified).
        // The cover-art view rides along for the export's cover (P9-8, 238 k; find-only on the server, as the
        // reader reads it); its failure never blocks the pages.
        let loaded = await Promise.all([
            bookPages(bookObjectId),
            getCovers(bookObjectId).catch(function () { return null; })
        ]);
        let pages = loaded[0];
        reviewCovers = loaded[1] || null;
        reviewScenes = (Array.isArray(pages) ? pages : []).map(function (pg) {
            return {
                objectId: pg.objectId,
                id: pg.id,
                name: pg.name || '',
                sceneIndex: pg.sceneIndex,
                title: pg.title || '',
                poemStanza: pg.poemStanza || pg.blurb || '',
                pageFont: pg.pageFont || '',
                pageBgColor: pg.pageBgColor || '',
                pageBgOpacity: (pg.pageBgOpacity != null ? pg.pageBgOpacity : null),
                pageTextAlign: pg.pageTextAlign || '',
                pageTextColor: pg.pageTextColor || '',
                configOverride: null,
                sdPrompt: pg.sdPrompt || '',
                imageObjectId: pg.imageObjectId || pg.dataObjectId || null,
                imageStale: !!pg.imageStale,
                // S8 (v3): the page's graph node (absent on v1 / before the first v3 render) and its pin
                // state (always a boolean on the wire) — what the "Unpin and re-render" confirm acts on.
                sceneNodeObjectId: pg.sceneNodeObjectId || null,
                pinned: pg.pinned === true,
                // Per-page mood (bookPages does not project it; backfilled from the override batch-read
                // below and refreshed by the per-page Analyze button).
                mood: pg.mood || '',
                // P3-7: the scene's location pointer as bookPageView names it; the override batch-read
                // below refreshes it from the scene's own FK fields.
                location: pg.locationObjectId ? { objectId: pg.locationObjectId, name: pg.locationName || '' } : null,
                locationVariant: pg.locationVariantObjectId ? { objectId: pg.locationVariantObjectId, name: pg.locationVariantName || '' } : null,
                // Per-card dirty set: field names the user has edited since the last save. The single
                // per-card Save button (and book-level Save all) act on this; empty ⇒ nothing to save.
                _dirty: new Set(),
                _saving: false
            };
        });
        // P10-C 4: keep (or re-seat) the page selection now that the list is known.
        ensureReviewSelection(prevIdx);
        // Load first scene fully to get groupId (needed for split / new scene creation)
        // and to backfill fields that bookPages may not project (name + style + imageStale).
        if (reviewScenes.length > 0 && reviewScenes[0].objectId) {
            try {
                let fields = await loadSceneFields(reviewScenes[0].objectId);
                if (fields) {
                    reviewGroupId = fields.groupId || null;
                    if (fields.name) reviewScenes[0].name = fields.name;
                    reviewScenes[0].pageFont = fields.pageFont || reviewScenes[0].pageFont;
                    reviewScenes[0].pageBgColor = fields.pageBgColor || reviewScenes[0].pageBgColor;
                    if (fields.pageBgOpacity != null) reviewScenes[0].pageBgOpacity = fields.pageBgOpacity;
                    reviewScenes[0].pageTextAlign = fields.pageTextAlign || reviewScenes[0].pageTextAlign;
                    reviewScenes[0].pageTextColor = fields.pageTextColor || reviewScenes[0].pageTextColor;
                    if (fields.imageStale != null) reviewScenes[0].imageStale = !!fields.imageStale;
                }
            } catch (_) {}
        }
        // Gap 8 + skip-render + toolbar: batch-read persisted per-scene fields (bookPages projects none
        // of these) so the review card can flag un-prompted / stale scenes, carry each scene's name for
        // the fan-out PATCH's validated name field, and reflect per-scene style in the toolbar.
        if (reviewGroupId != null) {
            try {
                let ovMap = await loadSceneOverrides(reviewGroupId);
                reviewScenes.forEach(function (s) {
                    let row = s.objectId ? ovMap[s.objectId] : null;
                    if (row) {
                        if (row.name) s.name = row.name;
                        s.configOverride = row.configOverride;
                        s.sdPrompt = row.sdPrompt || s.sdPrompt;
                        s.imageObjectId = row.imageObjectId || s.imageObjectId;
                        s.promptLocked = row.promptLocked;
                        s.pageFont = row.pageFont || s.pageFont;
                        s.pageBgColor = row.pageBgColor || s.pageBgColor;
                        if (row.pageBgOpacity != null) s.pageBgOpacity = row.pageBgOpacity;
                        s.pageTextAlign = row.pageTextAlign || s.pageTextAlign;
                        s.pageTextColor = row.pageTextColor || s.pageTextColor;
                        s.imageStale = row.imageStale;
                        s.mood = row.mood || s.mood;
                        s.location = row.location;
                        s.locationVariant = row.locationVariant;
                    }
                });
                // P10-C 1: pages still on the create-time placeholder (the LLM landscape prompt never landed)
                // render as random landscapes with no per-page signal once they have an image, so say so once
                // per load — only after the batch-read above, which is where promptLocked comes from.
                let placeholder = placeholderPromptSummary(reviewScenes);
                if (placeholder && placeholderToastedFor !== bookObjectId) {
                    placeholderToastedFor = bookObjectId;
                    page.toast('warn', placeholder.message);
                }
            } catch (_) {}
        }
        // Initialise the toolbar's book-level style from the first scene so it reflects current state.
        if (reviewScenes.length > 0) {
            bookStyle = {
                pageFont: reviewScenes[0].pageFont || '',
                pageTextColor: reviewScenes[0].pageTextColor || '',
                pageBgColor: reviewScenes[0].pageBgColor || '',
                pageBgOpacity: (reviewScenes[0].pageBgOpacity != null ? reviewScenes[0].pageBgOpacity : null),
                pageTextAlign: reviewScenes[0].pageTextAlign || ''
            };
            // D4: the loaded value the Style section's draft is compared against.
            bookStyleSaved = Object.assign({}, bookStyle);
        }
        // Landscape-prompt review: prefill each card's preview with its already-rendered image (if any)
        // so the user reviews prompts and current images together. Resolved lazily; scenes with no image
        // simply show no preview.
        reviewScenes.forEach(function (s) { if (s.imageObjectId) refreshSceneImage(s); });
    } catch (e) {
        reviewError = e.message || 'Failed to load book';
    }
    reviewLoading = false;
    m.redraw();
}

// ── Per-card dirty tracking & explicit save (D1) ──────────────────────
// The old on-blur auto-save (a PATCH per field on every blur) is gone. Instead each edit marks its
// field dirty on the scene, and a single per-card Save button (plus a book-level Save all) commits the
// minimal set of calls for whatever changed. Fields tracked: title, poemStanza, pageFont, pageBgColor,
// pageTextAlign, pageTextColor (one scene-field PATCH), sdPrompt (landscape-prompt PUT), and 'override'
// (config-override PUT).
function markSceneDirty(scene, field) {
    if (!scene) return;
    if (!scene._dirty) scene._dirty = new Set();
    scene._dirty.add(field);
}

function sceneIsDirty(scene) {
    return !!(scene && scene._dirty && scene._dirty.size);
}

// One PATCH /rest/model carrying identity (objectId) + the model's validated name field + only the
// changed scene columns. The name is mandatory: olio.pb.scene patches without it fail validation and
// the write silently no-ops (model-api.md) — the same reason reorderScenes carries name.
async function patchSceneFields(scene, changed) {
    if (!changed || !Object.keys(changed).length) return;
    await patchScene(scene.objectId, Object.assign({ name: scene.name || '' }, changed));
}

// Commit ONE card: issue the minimal set of calls for whatever is dirty — a single scene-field PATCH,
// a landscape-prompt PUT, and/or a config-override PUT — then clear the dirty set. Emits one
// success/failure toast unless `silent` (used by Save all, which emits its own aggregate toast).
// Returns true on full success.
async function saveSceneRecord(scene, silent) {
    if (!sceneIsDirty(scene)) return true;
    let dirty = scene._dirty;
    scene._saving = true;
    m.redraw();
    let failed = [];
    // 1) Scene columns in one PATCH (incl. the validated name field).
    let colKeys = ['title', 'poemStanza', 'pageFont', 'pageBgColor', 'pageBgOpacity', 'pageTextAlign', 'pageTextColor'];
    let changed = {};
    colKeys.forEach(function (k) { if (dirty.has(k)) changed[k] = scene[k]; });
    if (Object.keys(changed).length) {
        try { await patchSceneFields(scene, changed); }
        catch (e) { failed.push('fields'); }
    }
    // 2) Landscape prompt (verbatim; blank clears + unlocks — the card Save and Re-render both rely on this). The 200 body says
    //    what landed: updated:false keeps the prompt dirty and fails the save; a partial write (scene copy
    //    landed, page composition refused) is shown even when silent — Save all's aggregate toast would
    //    otherwise swallow it.
    if (dirty.has('sdPrompt')) {
        try {
            let val = scene.sdPrompt || '';
            let res = await putSceneLandscapePrompt(scene.objectId, val);
            let outcome = promptWriteOutcome(res, 'saved');
            if (outcome.level === 'error') {
                failed.push('prompt');
            } else {
                scene.sdPrompt = val.trim() ? val : '';
                scene.promptLocked = (res && typeof res.promptLocked === 'boolean') ? res.promptLocked : !!val.trim();
                if (outcome.level === 'warn') {
                    page.toast('warn', (scene.title ? scene.title + ': ' : '') + outcome.message);
                }
            }
        } catch (e) { failed.push('prompt'); }
    }
    // 3) Sparse SD config override (delta semantics unchanged).
    if (dirty.has('override')) {
        try {
            let delta = computeSceneOverrideDelta(scene);
            let payload = delta ? JSON.stringify(delta) : null;
            await putSceneConfigOverride(scene.objectId, payload);
            scene.configOverride = payload;
            resetSceneOverride(scene.objectId);   // rebuild the panel from the persisted override
        } catch (e) { failed.push('override'); }
    }
    scene._saving = false;
    if (failed.length) {
        if (!silent) page.toast('error', 'Save failed: ' + failed.join(', '));
        m.redraw();
        return false;
    }
    scene._dirty = new Set();
    if (!silent) page.toast('success', 'Page saved');
    m.redraw();
    return true;
}

function doSaveScene(idx) {
    let scene = reviewScenes[idx];
    if (!scene) return;
    saveSceneRecord(scene, false);
}

// Re-render's pre-step: save every pending edit on the page EXCEPT the landscape prompt (the render sends that
// itself), silently, through the card's own saveSceneRecord. The prompt's dirty flag survives so the render still
// treats it as an edit. True when nothing needed saving or everything saved.
async function savePendingBeforeRender(scene) {
    if (!scene || !scene._dirty) return true;
    let promptDirty = scene._dirty.has('sdPrompt');
    let others = Array.from(scene._dirty).filter(function (k) { return k !== 'sdPrompt'; });
    if (!others.length) return true;
    scene._dirty = new Set(others);
    let ok = await saveSceneRecord(scene, true);
    if (promptDirty) {
        if (!scene._dirty) scene._dirty = new Set();
        scene._dirty.add('sdPrompt');
    }
    return ok;
}

// Per-page "Regen prompt" (cb-page-regen-prompt) — re-derive THIS scene's landscape (SD) prompt via
// the LLM. Prompt-only: no SD image is produced. Uses the shared per-item spinner set (analyzingIds,
// keyed by scene objectId — scene UUIDs never collide with poem UUIDs). On success replaces the card's
// in-memory sdPrompt from the response (and clears any pending sdPrompt dirty flag, since the persisted
// value is now authoritative). A 503 (no org chat config) is surfaced as a warning toast, not a silent
// no-op; a 200 whose scene mirror was refused (sceneUpdated:false — the page composition is the authority)
// is a warning naming the reason, not a success. Deliberately NOT the poem-level /analyze — a scene keeps no link to its
// source poem.
async function doRegeneratePagePrompt(idx) {
    let scene = reviewScenes[idx];
    if (!scene || !scene.objectId) return;
    let oid = scene.objectId;
    if (analyzingIds.has(oid)) return;
    analyzingIds.add(oid);
    m.redraw();
    try {
        let res = await regenerateScenePrompt(oid, effectiveChatConfigName());
        let outcome = promptWriteOutcome(res, 'regenerated');
        if (outcome.level !== 'error' && res && typeof res.sdPrompt === 'string') {
            scene.sdPrompt = res.sdPrompt;
            scene.promptLocked = !!res.promptLocked;
            if (scene._dirty) scene._dirty.delete('sdPrompt');
        }
        page.toast(outcome.level, outcome.message);
    } catch (e) {
        // A 503 is either a switched-off service (body.reason 'service_disabled': show the server's sentence)
        // or the older "no chat config for this organization" refusal.
        let off = (e && e.status === 503) ? serviceDisabledInfo(e) : null;
        if (off) page.toast('warning', off.message);
        else if (e && e.status === 503) page.toast('warning', 'Regenerate prompt unavailable: no chat config for this organization');
        else page.toast('error', 'Regenerate prompt failed: ' + ((e && e.message) || ''));
    }
    analyzingIds.delete(oid);
    m.redraw();
}

// Per-page "Analyze" (cb-page-analyze) — re-derive THIS scene's mood from its own stanza via the LLM.
// Analysis-only: no SD image is produced. Same per-item spinner set + 503 handling as the regen-prompt
// button above; on success refreshes the card's in-memory mood from the response.
async function doAnalyzePage(idx) {
    let scene = reviewScenes[idx];
    if (!scene || !scene.objectId) return;
    let oid = scene.objectId;
    if (analyzingIds.has(oid)) return;
    analyzingIds.add(oid);
    m.redraw();
    try {
        let res = await analyzeScene(oid, effectiveChatConfigName());
        if (res && typeof res.mood === 'string') scene.mood = res.mood;
        page.toast('success', 'Page analyzed');
    } catch (e) {
        let off = (e && e.status === 503) ? serviceDisabledInfo(e) : null;
        if (off) page.toast('warning', off.message);
        else if (e && e.status === 503) page.toast('warning', 'Analyze unavailable: no chat config for this organization');
        else page.toast('error', 'Analyze failed: ' + ((e && e.message) || ''));
    }
    analyzingIds.delete(oid);
    m.redraw();
}

// P3-7: point THIS scene at a library location (+ optional variant), or clear it. The route marks the
// scene's node STALE (echoed as nodeStale); a pinned node is marked but Render skips it until unpinned,
// which the toast says in as many words. The scene's own pointer is refreshed from the response, then
// the override batch-read reloads every card so the "used by" counts stay honest.
async function doSetSceneLocation(scene, locationObjectId, variantObjectId) {
    if (!scene || !scene.objectId || !reviewBookObjectId) return;
    scene._saving = true;
    m.redraw();
    try {
        let r = await setSceneLocation(reviewBookObjectId, scene.objectId, locationObjectId, variantObjectId);
        scene.location = r.locationObjectId ? { objectId: r.locationObjectId, name: r.locationName || '' } : null;
        scene.locationVariant = r.variantObjectId ? { objectId: r.variantObjectId, name: r.variantName || '' } : null;
        let msg = r.locationObjectId ? 'Page ' + pageLocationLabel(scene) : 'Page location cleared';
        if (r.nodeStale && r.pinned) {
            page.toast('warn', msg + ' — node marked stale; it is pinned, so Render will skip it until unpinned');
        } else if (r.nodeStale) {
            page.toast('success', msg + ' — node marked stale');
        } else {
            page.toast('success', msg);
        }
        am7client.clearCache('olio.pb.scene', true);
        if (reviewGroupId != null) {
            let ovMap = await loadSceneOverrides(reviewGroupId);
            reviewScenes.forEach(function (s) {
                let row = s.objectId ? ovMap[s.objectId] : null;
                if (row) {
                    s.location = row.location;
                    s.locationVariant = row.locationVariant;
                }
            });
        }
    } catch (e) {
        page.toast('error', e.message || 'Set location failed');
    }
    scene._saving = false;
    m.redraw();
}

// The picker lists the book's locations (and each one's variants) from the locations library;
// "Clear" removes the pointer. Choosing a location alone keeps no variant.
export function openSceneLocationPicker(scene) {
    if (!scene || !scene.objectId) return;
    let locs = null;
    let loadError = null;
    let locOid = scene.location ? scene.location.objectId : null;
    let varOid = scene.locationVariant ? scene.locationVariant.objectId : null;
    let saving = false;
    listLocations(reviewBookObjectId).then(function (r) {
        locs = r.locations;
        m.redraw();
    }).catch(function (e) {
        loadError = e.message || 'Load locations failed';
        locs = [];
        m.redraw();
    });
    let current = function () {
        return (locs || []).find(function (l) { return l.objectId === locOid; }) || null;
    };
    let apply = async function (lo, vo) {
        if (saving) return;
        saving = true;
        Dialog.close();
        await doSetSceneLocation(scene, lo, vo);
        saving = false;
    };
    Dialog.open({
        title: 'Page location',
        size: 'md',
        content: {
            view: function () {
                let loc = current();
                return m('div', { 'data-testid': 'cb-page-location-picker', class: 'space-y-3 text-sm' }, [
                    loadError ? m('div', { 'data-testid': 'cb-page-location-error', class: 'text-red-600' }, loadError) : null,
                    locs == null ? m('div', { class: 'text-gray-500' }, 'Loading locations…') : null,
                    // §8.2: the empty state links to Edit › Locations (the shared Locations section) instead of
                    // naming a library page the user had to find.
                    locs && !locs.length ? m('div', { 'data-testid': 'cb-page-location-empty', class: 'text-gray-500' }, [
                        'This book has no locations yet. ',
                        m('a', {
                            'data-testid': 'cb-page-location-empty-link',
                            href: '#!' + editLink('cb', reviewBookObjectId, { type: 'location' }),
                            class: 'underline text-teal-700 dark:text-teal-300',
                            onclick: function (e) { e.preventDefault(); Dialog.close(); goEditSection('locations'); }
                        }, 'Add them in Locations')
                    ]) : null,
                    locs && locs.length ? m('label', { class: 'block' }, [
                        m('span', { class: 'block text-xs font-semibold text-gray-600 dark:text-gray-300 mb-1' }, 'Location'),
                        m('select', {
                            'data-testid': 'cb-page-location-select',
                            class: 'w-full rounded border border-gray-300 dark:border-gray-600 bg-white dark:bg-gray-800 px-2 py-1 text-sm',
                            value: locOid || '',
                            onchange: function (e) { locOid = e.target.value || null; varOid = null; }
                        }, [m('option', { value: '' }, '— none —')].concat(locs.map(function (l) {
                            return m('option', { value: l.objectId, selected: l.objectId === locOid }, l.name + (l.kind ? ' (' + l.kind + ')' : ''));
                        })))
                    ]) : null,
                    loc && loc.variants && loc.variants.length ? m('label', { class: 'block' }, [
                        m('span', { class: 'block text-xs font-semibold text-gray-600 dark:text-gray-300 mb-1' }, 'Variant'),
                        m('select', {
                            'data-testid': 'cb-page-location-variant',
                            class: 'w-full rounded border border-gray-300 dark:border-gray-600 bg-white dark:bg-gray-800 px-2 py-1 text-sm',
                            value: varOid || '',
                            onchange: function (e) { varOid = e.target.value || null; }
                        }, [m('option', { value: '' }, '— base location —')].concat(loc.variants.map(function (v) {
                            return m('option', { value: v.objectId, selected: v.objectId === varOid }, v.name);
                        })))
                    ]) : null
                ]);
            }
        },
        actions: {
            view: function () {
                return [
                    { label: 'Cancel', icon: 'cancel', onclick: function () { Dialog.close(); } },
                    { label: 'Clear', icon: 'location_off', disabled: saving || !scene.location, attrs: { 'data-testid': 'cb-page-location-clear' }, onclick: function () { apply(null, null); } },
                    { label: 'Apply', icon: 'check', primary: true, disabled: saving || locs == null || !locOid, attrs: { 'data-testid': 'cb-page-location-apply' }, onclick: function () { apply(locOid, varOid); } }
                ];
            }
        }
    });
}

export function renderPageLocationChip(scene) {
    let located = !!(scene.location && scene.location.objectId);
    return m('button', {
        'data-testid': 'cb-page-location',
        'data-scene-oid': scene.objectId || '',
        'data-location-id': located ? scene.location.objectId : '',
        'data-variant-id': scene.locationVariant && scene.locationVariant.objectId ? scene.locationVariant.objectId : '',
        class: 'px-2 py-1 rounded text-xs flex items-center gap-1 disabled:opacity-40 ' + (located
            ? 'bg-teal-100 dark:bg-teal-900/30 text-teal-700 dark:text-teal-300 hover:bg-teal-200'
            : 'bg-gray-100 dark:bg-gray-800 text-gray-500 dark:text-gray-400 hover:bg-gray-200'),
        title: located ? 'Change or clear this page\'s location' : 'Point this page at a library location',
        disabled: scene._saving || roleWarning,
        onclick: function () { openSceneLocationPicker(scene); }
    }, [
        m('span', { class: 'material-symbols-outlined', style: 'font-size:14px;vertical-align:middle' }, located ? 'location_on' : 'location_off'),
        pageLocationLabel(scene)
    ]);
}

// Book-level Save all (D1): commit every dirty card in order, then one aggregate toast. Resolves true when every
// dirty page saved (the dirty guard's Save relies on that — a failed write never proceeds).
async function doSaveAllScenes() {
    let dirtyScenes = reviewScenes.filter(sceneIsDirty);
    if (!dirtyScenes.length) { page.toast('info', 'No unsaved changes'); return true; }
    let ok = 0, bad = 0;
    for (let scene of dirtyScenes) {
        let success = await saveSceneRecord(scene, true);
        if (success) ok++; else bad++;
    }
    if (bad) page.toast('error', 'Saved ' + ok + ' page(s); ' + bad + ' failed');
    else page.toast('success', 'Saved ' + ok + ' page(s)');
    m.redraw();
    return bad === 0;
}

// ── Book style (D4: a section draft, one explicit Save) ───────────────
// Edit › Style's bar (Font, Text colour, Bg colour, Bg opacity, Align) used to fan out N per-page PATCHes on every
// change. It is now a draft (`bookStyle`) against the loaded value (`bookStyleSaved`) with an on-screen preview;
// Save sends the same per-page PATCHes ONCE — each carrying identity + the validated name + every changed style
// field — and reports partial failures; Revert discards. PATCH validates the record it is handed, so each page's
// patch carries its own name (model-api.md); a page whose PATCH does not return `true` is a failure.
const BOOK_STYLE_KEYS = ['pageFont', 'pageTextColor', 'pageBgColor', 'pageBgOpacity', 'pageTextAlign'];
const BOOK_STYLE_LABEL = { pageFont: 'Font', pageTextColor: 'Text colour', pageBgColor: 'Bg colour', pageBgOpacity: 'Bg opacity', pageTextAlign: 'Align' };
let bookStyleSaved = { pageFont: '', pageTextColor: '', pageBgColor: '', pageBgOpacity: null, pageTextAlign: '' };
let bookStyleSaving = false;

function styleValue(v) { return (v === undefined || v === '') ? null : v; }

/** The style fields whose draft differs from the loaded book style. Pure over module state. */
function bookStyleChangedKeys() {
    return BOOK_STYLE_KEYS.filter(function (k) { return styleValue(bookStyle[k]) !== styleValue(bookStyleSaved[k]); });
}

function bookStyleDirty() { return bookStyleChangedKeys().length > 0; }

/** A draft edit — nothing is sent until Save. */
function setBookStyleDraft(field, value) {
    bookStyle[field] = value;
    m.redraw();
}

function discardBookStyle() {
    bookStyle = Object.assign({}, bookStyleSaved);
    m.redraw();
}

/**
 * Save the book-style draft: one PATCH per page with every changed field. Resolves true when every page took it;
 * on a partial failure the pages that took it carry the new values, the draft stays dirty (Save again retries) and
 * the toast names the pages that failed. Never discards the update result.
 */
async function saveBookStyle() {
    let keys = bookStyleChangedKeys();
    if (!keys.length) return true;
    if (bookStyleSaving) return false;
    let changes = {};
    keys.forEach(function (k) { changes[k] = bookStyle[k]; });
    bookStyleSaving = true;
    m.redraw();
    let failedPages = [];
    for (let i = 0; i < reviewScenes.length; i++) {
        let s = reviewScenes[i];
        let ok = false;
        try {
            let res = await patchScene(s.objectId, Object.assign({ name: s.name || '' }, changes));
            ok = res === true;
        } catch (e) { ok = false; }
        if (ok) {
            keys.forEach(function (k) {
                s[k] = changes[k];
                if (s._dirty) s._dirty.delete(k);   // the page now carries the saved book value
            });
        } else {
            failedPages.push(i + 1);
        }
    }
    bookStyleSaving = false;
    let total = reviewScenes.length;
    if (!failedPages.length) {
        bookStyleSaved = Object.assign({}, bookStyle);
        page.toast('success', 'Book style saved to ' + (total === 1 ? 'the page' : 'all ' + total + ' pages'));
        m.redraw();
        return true;
    }
    let okCount = total - failedPages.length;
    page.toast('error', 'Book style saved to ' + okCount + ' of ' + total + ' pages; failed: page'
        + (failedPages.length !== 1 ? 's ' : ' ') + failedPages.join(', ') + ' — Save again to retry');
    m.redraw();
    return false;
}

// Split is one POST (splitChapBookScene) then a reload, like merge: the server splits the SAVED stanza at
// its line midpoint, so an unsaved stanza edit on the page is saved first (the user is splitting what
// they see). The page keeps its objectId and stays selected; the new page lands directly after it.
async function doSplitScene(idx) {
    let scene = reviewScenes[idx];
    if (!scene) return;
    let lines = (scene.poemStanza || '').split('\n');
    if (lines.length < 2 || !lines.slice(Math.ceil(lines.length / 2)).join('\n').trim()) {
        page.toast('warn', 'Not enough text to split');
        return;
    }
    if (sceneIsDirty(scene) && !(await saveSceneRecord(scene, true))) {
        page.toast('error', 'Split cancelled: this page has unsaved changes that could not be saved');
        return;
    }
    scene._saving = true;
    m.redraw();
    try {
        await splitChapBookScene(scene.objectId);
        page.toast('success', 'Scene split');
        await loadReviewBook(reviewBookObjectId);
    } catch (e) {
        page.toast('error', 'Split failed: ' + (e.message || ''));
        scene._saving = false;
        m.redraw();
    }
}

// D3: merge folds the NEXT scene's stanza into this one server-side (atomic: concatenates poemStanza,
// sets imageStale=true, deletes next, reindexes). The absorbing scene's sdPrompt/promptLocked are
// PRESERVED — only imageStale is flagged. No client-side stanza concat or delete — one POST, then
// reload so sceneIndex/imageStale reflect the server's reindex. The merged image is NOT
// auto-regenerated; the card surfaces imageStale instead.
async function doMergeScene(idx) {
    let scene = reviewScenes[idx];
    let next = reviewScenes[idx + 1];
    if (!scene || !next) return;
    scene._saving = true;
    m.redraw();
    try {
        await mergeChapBookSceneUp(scene.objectId);
        page.toast('success', 'Scenes merged');
        await loadReviewBook(reviewBookObjectId);
    } catch (e) {
        page.toast('error', 'Merge failed: ' + (e.message || ''));
        scene._saving = false;
        m.redraw();
    }
}

// Delete via the dedicated endpoint (server deletes + reindexes remaining scenes), then reload so the
// list and every sceneIndex reflect the server-side reindex rather than a local splice.
async function doDeleteScene(idx) {
    let scene = reviewScenes[idx];
    if (!scene) return;
    let ok = await Dialog.confirm({
        title: 'Remove page',
        message: 'Remove page ' + (idx + 1) + '? This cannot be undone.',
        confirmLabel: 'Remove',
        confirmIcon: 'delete',
        destructive: true
    });
    if (!ok) return;
    scene._saving = true;
    m.redraw();
    try {
        await deleteChapBookScene(scene.objectId);
        page.toast('success', 'Page removed');
        await loadReviewBook(reviewBookObjectId);
    } catch (e) {
        page.toast('error', 'Delete failed: ' + (e.message || ''));
        scene._saving = false;
        m.redraw();
    }
}

// Issue 8: open the SD config dialog before rendering, then execute render with chatConfig + sdConfig.
function renderReviewBook() {
    if (!reviewBookObjectId) return;
    openRenderConfigDialog(reviewBookObjectId, async function (bookId, chatConfigName, sdConfig) {
        reviewRendering = true;
        m.redraw();
        try {
            // Gap 6: per-scene serial render (one /scene/{oid}/generate call at a time) — replaces the
            // single bulk /render call that timed out at the gateway for multi-page books.
            let result = await renderChapBookScenes(bookId, chatConfigName, sdConfig);
            toastRenderResult(result);
        } catch (e) {
            page.toast('error', 'Render failed: ' + (e.message || ''));
        }
        reviewRendering = false;
        m.redraw();
    });
}

// ── Per-scene SD-config override helpers (Gap 8) ──────────────────────

function parseConfigOverride(s) {
    if (!s || typeof s !== 'string' || !s.trim()) return null;
    try {
        let o = JSON.parse(s);
        return (o && typeof o === 'object') ? o : null;
    } catch (_) {
        return null;
    }
}

// Build (once) the override instance for a scene. Pre-fills from any persisted configOverride so the
// shared SdConfigPanel shows the current override values. The bespoke page.views.object() form is gone
// (D2/§3): the same SdConfigPanel used at book level and in the pre-render dialog now renders the
// override in override mode, so no per-scene view object is created here.
function getSceneOverrideInst(scene) {
    let oid = scene.objectId;
    if (!sceneOverrideInsts[oid]) {
        let base = parseConfigOverride(scene.configOverride);
        if (!base) base = am7model.newPrimitive('olio.sd.config');
        base[am7model.jsonModelKey] = 'olio.sd.config';
        SD_CONFIG_IDENTITY.forEach(function (k) { delete base[k]; });
        let entity = am7model.prepareEntity(base, 'olio.sd.config');
        sceneOverrideInsts[oid] = am7model.prepareInstance(entity, am7model.forms.sdConfigOverrides);
    }
    return sceneOverrideInsts[oid];
}

function resetSceneOverride(oid) {
    delete sceneOverrideInsts[oid];
}

// The SPARSE override to persist: previously-saved override fields overlaid with the fields the user
// just edited (inst.changes). Never serializes the whole entity — that would materialize every
// defaulted field and defeat the sparse design the backend enforces. Carries schema olio.sd.config
// (jsonModelKey === 'schema') so the backend's parseOverride accepts it. Returns null when empty.
function computeSceneOverrideDelta(scene) {
    let delta = {};
    let prev = parseConfigOverride(scene.configOverride);
    if (prev) {
        Object.keys(prev).forEach(function (k) {
            if (k === am7model.jsonModelKey || SD_CONFIG_IDENTITY.includes(k)) return;
            delta[k] = prev[k];
        });
    }
    let inst = sceneOverrideInsts[scene.objectId];
    if (inst && inst.changes) {
        inst.changes.forEach(function (k) {
            if (k === am7model.jsonModelKey || SD_CONFIG_IDENTITY.includes(k)) return;
            let v = inst.entity[k];
            if (v !== undefined) delta[k] = v;
        });
    }
    if (!Object.keys(delta).length) return null;
    delta[am7model.jsonModelKey] = 'olio.sd.config';
    return delta;
}

// Keys of a persisted override that are carriers, not settings.
const OVERRIDE_SUMMARY_SKIP = ['schema', 'id', 'objectId', 'name', 'groupId', 'groupPath', 'organizationId', 'ownerId', 'urn'];
const OVERRIDE_SUMMARY_LABELS = {
    refinerModel: 'refiner', refinerSteps: 'refiner steps', refinerCfg: 'refiner cfg', refinerMethod: 'refiner method',
    refinerUpscale: 'refiner upscale', refinerSampler: 'refiner sampler', refinerScheduler: 'refiner scheduler',
    negativePrompt: 'negative', denoisingStrength: 'denoising'
};

/** Pure: a short "steps 40 · cfg 5 · refiner lustifySDXL…" line for a persisted override JSON; '' when none. */
function overrideSummary(configOverride, max) {
    let o = parseConfigOverride(configOverride);
    if (!o) return '';
    let limit = max || 5;
    let parts = [];
    Object.keys(o).forEach(function (k) {
        if (OVERRIDE_SUMMARY_SKIP.indexOf(k) >= 0) return;
        let v = o[k];
        if (v === null || v === undefined || v === '') return;
        if (typeof v === 'object') return;
        let text = String(v);
        if (/model$/i.test(k)) text = text.replace(/^.*[\\/]/, '').replace(/\.safetensors$|\.ckpt$/i, '');
        if (text.length > 28) text = text.slice(0, 27) + '…';
        parts.push((OVERRIDE_SUMMARY_LABELS[k] || k) + ' ' + text);
    });
    if (!parts.length) return '';
    return parts.length > limit ? parts.slice(0, limit).join(' · ') + ' · +' + (parts.length - limit) + ' more' : parts.join(' · ');
}

function sceneHasOverride(scene) {
    if (parseConfigOverride(scene.configOverride)) return true;
    let inst = sceneOverrideInsts[scene.objectId];
    return !!(inst && inst.changes && inst.changes.length > 0);
}

// Override save is folded into the per-card Save (saveSceneRecord handles the 'override' dirty flag via
// computeSceneOverrideDelta + putSceneConfigOverride). Clear stays a distinct explicit action.
async function doClearSceneOverride(idx) {
    let scene = reviewScenes[idx];
    if (!scene) return;
    scene._saving = true;
    m.redraw();
    try {
        await putSceneConfigOverride(scene.objectId, null);
        scene.configOverride = null;
        resetSceneOverride(scene.objectId);
        if (scene._dirty) scene._dirty.delete('override');   // nothing left to save for the override
        page.toast('success', 'Overrides cleared');
    } catch (e) {
        page.toast('error', 'Clear failed: ' + (e.message || ''));
    }
    scene._saving = false;
    m.redraw();
}

// A ChapBook scene is "un-prompted" when the render pipeline produced NO image (imageObjectId
// blank) AND its stored sdPrompt is blank or the "landscape, " no-LLM fallback shape. A user-locked
// prompt (promptLocked, set when the user saves/edits the landscape prompt) is authoritative and is
// NEVER treated as un-prompted regardless of shape — it mirrors the backend's explicit provenance in
// resolveScenePrompt, so a saved edit that happens to start "landscape, " is not flagged for
// regeneration. Otherwise this mirrors the backend fallback test (isMeaningful(prompt) &&
// !prompt.startsWith("landscape, ")). Such a scene was SKIPPED on the last render and needs the
// user to explicitly regenerate it. Pure — unit-tested.
function isSceneUnprompted(scene) {
    if (!scene) return false;
    if (scene.promptLocked) return false;
    if (scene.imageObjectId) return false;
    let p = (scene.sdPrompt || '').trim();
    if (!p) return true;
    return p.indexOf('landscape, ') === 0;
}

// P10-C 1: does this page still carry NO LLM landscape prompt — blank, or the stanza-free "landscape, "
// placeholder createChapBook stores when the LLM fails — and no user lock? Unlike isSceneUnprompted this
// does NOT look at the image: a placeholder page that was degrade-rendered HAS an image (a random
// landscape, nothing from the poem), and that is exactly the page the user needs to be told about.
// Pure — unit-tested.
function isScenePlaceholderPrompt(scene) {
    if (!scene) return false;
    if (scene.promptLocked) return false;
    let p = (scene.sdPrompt || '').trim();
    if (!p) return true;
    return p.indexOf('landscape, ') === 0;
}

// P10-C 1: the one-line book-level signal for the review load: null when every page has an LLM prompt
// (or a user lock), else { count, total, message }. Pure — unit-tested.
function placeholderPromptSummary(scenes) {
    let list = Array.isArray(scenes) ? scenes : [];
    let count = list.filter(isScenePlaceholderPrompt).length;
    if (!count) return null;
    return {
        count: count,
        total: list.length,
        message: count + ' of ' + list.length + ' page' + (list.length === 1 ? '' : 's') + ' ' + (count === 1 ? 'has' : 'have')
            + ' no LLM landscape prompt (the placeholder stored when the LLM could not be reached) — check the chat config, then Regenerate prompt on those pages'
    };
}

// Regenerate a single un-prompted scene through the per-scene generate path (the same endpoint the
// book-level render drives). A chatConfig is resolved first so the LLM can produce a real landscape
// prompt — the whole point of regenerating a scene that was skipped for want of one. On success the
// scene gains an imageObjectId, which clears the "needs prompt" affordance on the next redraw; a
// repeat skip is surfaced so the user knows the LLM still couldn't produce a usable prompt.
async function doRegenerateScene(idx) {
    let scene = reviewScenes[idx];
    if (!scene || !scene.objectId) return;
    // Captured before the awaits: a route change mid-call must not sync another book's config.
    let bookObjectId = reviewBookObjectId;
    scene._saving = true;
    m.redraw();
    try {
        let chatConfigName = effectiveChatConfigName() || await fetchDefaultChatConfigName();
        // P0-10d: book-level SD config is persisted first; the overlay is only the save-failed fallback.
        let { sdConfig } = await syncBookSdConfigForRender(bookObjectId);
        let result = await renderPageWithPinConfirm(scene, bookObjectId, function () {
            return renderChapBookScene(scene.objectId, chatConfigName, sdConfig || {}, undefined,
                { bookObjectId: bookObjectId, sceneConfigOverride: scene.configOverride });
        });
        if (result === null) {
            // Pinned and the user kept it pinned (or the node could not be resolved) — already toasted.
        } else {
            applyPageRenderResult(scene, result);
            let signal = sceneLlmSignal(result);
            if (result && result.rendered) {
                // A degraded render (rendered on the STORED prompt because the LLM step was down) still
                // produced an image, but the user must know it did NOT use a fresh prompt — warn distinctly.
                if (signal) page.toast(signal.level, signal.message);
                else page.toast('success', 'Scene regenerated');
            } else if (signal) {
                // llmUnavailable && skipped: the LLM step could not run AND there was no usable stored
                // prompt, so nothing was rendered — a distinct hard error, NOT the benign "run Analyze".
                page.toast(signal.level, signal.message);
            } else if (result && result.skipped) {
                page.toast('warn', 'Still no usable prompt — Analyze the poem or edit the stanza, then regenerate');
            } else {
                page.toast('error', 'Regenerate failed' + (result && result.error ? ': ' + result.error : ''));
            }
        }
    } catch (e) {
        page.toast('error', 'Regenerate failed: ' + (e.message || ''));
    }
    scene._saving = false;
    m.redraw();
}

// S8 (v3): mirror a per-page render result onto the review card. The image id is only taken when the
// result carries one (a v3 page whose image could not be read back keeps its previous preview rather
// than losing it), and an overlay the render persisted as the scene's override is reflected so the
// card's override editor shows what the server will now use.
function applyPageRenderResult(scene, result) {
    if (!scene || !result) return;
    if (result.imageObjectId) scene.imageObjectId = result.imageObjectId;
    if (result.overridePersisted !== undefined) {
        scene.configOverride = result.overridePersisted;
        resetSceneOverride(scene.objectId);
        if (scene._dirty) scene._dirty.delete('override');
    }
}

// S8 (v3): run one per-page render. A pinned refusal (the facade's 409, or a job that met the pin) is
// never acted on silently: the server's own message is shown and the ONLY thing that unpins is the
// user's explicit "Unpin and re-render" confirmation, after which the same render is run once more.
// Resolves to the render result, or null when the page stays pinned (declined, or no node to unpin —
// both toasted here). Any other error propagates to the caller's catch. Exported for tests.
async function renderPageWithPinConfirm(scene, bookObjectId, runRender) {
    try {
        return await runRender();
    } catch (e) {
        if (!isChapBookPinnedRefusal(e)) throw e;
        let nodeOid = scene.sceneNodeObjectId || null;
        if (!nodeOid) {
            // Older review state (loaded before the page had a node) — read the page list fresh.
            let pages = await bookPages(bookObjectId);
            let pg = (Array.isArray(pages) ? pages : []).find(function (p) { return p && p.objectId === scene.objectId; });
            nodeOid = (pg && pg.sceneNodeObjectId) || null;
            if (nodeOid) scene.sceneNodeObjectId = nodeOid;
        }
        scene.pinned = true;
        let serverMsg = e.error || e.message || 'This page is pinned.';
        if (!nodeOid) {
            page.toast('error', serverMsg + ' The page\'s node could not be found, so it cannot be unpinned from here.');
            return null;
        }
        let label = (scene.sceneIndex != null) ? 'Page ' + scene.sceneIndex : 'This page';
        let ok = await Dialog.confirm({
            title: label + ' is pinned',
            message: serverMsg + ' Unpin this page\'s node and re-render it? The pinned image stays in the page\'s artifact history.',
            confirmLabel: 'Unpin and re-render',
            confirmIcon: 'push_pin',
            destructive: true
        });
        if (!ok) {
            page.toast('info', label + ' left pinned');
            return null;
        }
        await unpinNode(bookObjectId, nodeOid);
        scene.pinned = false;
        return await runRender();
    }
}

// Landscape-prompt save is folded into the per-card Save (saveSceneRecord PUTs .../scene/{oid}/prompt
// when 'sdPrompt' is dirty, mirroring the blank-clears / edit-locks behavior). Re-render is separate.

// P10-C 1: the prompt a per-page re-render sends as its override — the textarea text ONLY when the user
// edited it on this card since the last save/render (the 'sdPrompt' dirty mark) and it is non-blank;
// otherwise null, so the backend resolves from what the page already stores. Sending the unedited
// textarea back used to be read by the server as a human edit: it was persisted as a USER-sourced,
// LOCKED page prompt — including the stanza-free "landscape, <title>, …" placeholder written when the
// LLM failed at create time — after which the lock protected the placeholder from recovery for good
// (a permanently random landscape, with no signal). Pure; exported for the unit test.
function rerenderPromptOverride(scene) {
    if (!scene || !scene._dirty || !scene._dirty.has('sdPrompt')) return null;
    let prompt = (scene.sdPrompt || '').trim();
    return prompt ? scene.sdPrompt : null;
}

// Landscape prompt: re-render a SINGLE page — no need to re-render the whole book. An EDITED, non-blank
// prompt (rerenderPromptOverride) is sent as the verbatim sdPrompt (persisted + rendered, no LLM
// regeneration), so the edit is used for this render even if it was not separately saved first. An
// unedited or blank prompt omits it, so the backend renders the stored prompt as it stands (a locked or
// genuine prompt verbatim; a placeholder recovered via the LLM) exactly as the book render does — hence a
// chat config is resolved only in that case. On success the card's preview image is refreshed from the
// new imageObjectId.
async function doRerenderScene(idx) {
    let scene = reviewScenes[idx];
    if (!scene || !scene.objectId) return;
    // Captured before the awaits: a route change mid-call must not sync another book's config.
    let bookObjectId = reviewBookObjectId;
    scene._saving = true;
    m.redraw();
    try {
        let override = rerenderPromptOverride(scene);
        // Save the page's other pending edits (image config overrides, page fields) BEFORE rendering: the render
        // reads only the persisted override. The edited prompt is not saved here - it travels with the render
        // as before (sent verbatim, persisted server-side).
        if (!(await savePendingBeforeRender(scene))) {
            page.toast('error', 'Not re-rendered: this page\'s unsaved changes could not be saved');
            scene._saving = false;
            m.redraw();
            return;
        }
        scene._saving = true;
        let chatConfigName = override != null ? null : (effectiveChatConfigName() || await fetchDefaultChatConfigName());
        // P0-10d: book-level SD config is persisted first; the overlay is only the save-failed fallback.
        let { sdConfig } = await syncBookSdConfigForRender(bookObjectId);
        let result = await renderPageWithPinConfirm(scene, bookObjectId, function () {
            return renderChapBookScene(scene.objectId, chatConfigName, sdConfig || {}, override,
                { bookObjectId: bookObjectId, sceneConfigOverride: scene.configOverride });
        });
        if (result === null) {
            // Pinned and the user kept it pinned (or the node could not be resolved) — already toasted.
        } else {
            applyPageRenderResult(scene, result);
            // The server persisted the edited prompt before rendering, so the card is no longer dirty for it.
            // promptLocked is NOT set here: the server decides whether the text was an edit or an echo.
            if (override != null && result && result.rendered && scene._dirty) scene._dirty.delete('sdPrompt');
            let signal = sceneLlmSignal(result);
            if (result && result.rendered) {
                if (result.imageObjectId) await refreshSceneImage(scene);
                // No override was sent, so the server resolved the prompt itself — and may have recovered a
                // placeholder into a new stored prompt. Show the prompt the image was actually made from.
                if (override == null) await refreshScenePrompt(scene);
                // A degraded render (rendered on the stored prompt because the LLM step was down) still
                // produced an image, but the user must know it did NOT use a fresh prompt — warn distinctly.
                if (signal) page.toast(signal.level, signal.message);
                else page.toast('success', 'Page re-rendered');
            } else if (signal) {
                // llmUnavailable && skipped: the LLM step could not run AND there was no usable prompt.
                page.toast(signal.level, signal.message);
            } else if (result && result.skipped) {
                page.toast('warn', 'Still no usable prompt — edit the landscape prompt above, then re-render');
            } else {
                page.toast('error', 'Re-render failed' + (result && result.error ? ': ' + result.error : ''));
            }
        }
    } catch (e) {
        page.toast('error', 'Re-render failed: ' + (e.message || ''));
    }
    scene._saving = false;
    m.redraw();
}

// P10-C 4: the review's page list (master pane) — modelled on the Characters tab's list
// (pictureBookCharacters.js renderCharacterListItem / renderMergeToolbar): one row per page, the
// selected row highlighted, and the per-page state the user would otherwise have to scroll for
// (unsaved edits, outdated image, missing prompt, image ready) as badges. Clicking a row makes it
// the one page the detail pane shows; nothing else happens on click (no save, no load).
function renderReviewPageListItem(scene, idx) {
    let oid = scene.objectId;
    let isSelected = !!oid && oid === reviewSelectedOid;
    // In the workspace the selection is the route's :item (guarded: ctx.select); outside it (the standalone
    // Pages view the unit tests mount) it is the module selection.
    let pick = function () { if (pagesCtx && pagesCtx.select) pagesCtx.select(oid, pagesCtx.tab ? { tab: pagesCtx.tab } : null); else selectReviewPage(oid); };
    let badges = [];
    if (scene._saving) badges.push(m('span', { class: 'text-xs text-blue-500' }, 'Saving…'));
    if (sceneIsDirty(scene)) badges.push(m('span', { class: 'text-xs text-amber-600 dark:text-amber-400', 'data-page-badge': 'unsaved' }, 'unsaved'));
    if (scene.imageStale && scene.imageObjectId) badges.push(m('span', { class: 'text-xs text-amber-600 dark:text-amber-400', 'data-page-badge': 'image-outdated' }, 'image outdated'));
    if (isSceneUnprompted(scene)) badges.push(m('span', { class: 'text-xs text-amber-600 dark:text-amber-400', 'data-page-badge': 'needs-prompt' }, 'needs prompt'));
    if (oid && reviewSceneImageUrls[oid]) badges.push(m('span', { class: 'text-xs text-green-600 dark:text-green-400', 'data-page-badge': 'image-ready' }, 'image ready'));
    return m('div', {
        key: oid || idx,
        class: 'px-3 py-2 rounded cursor-pointer border ' + (isSelected
            ? 'border-blue-500 bg-blue-50 dark:bg-blue-950'
            : 'border-transparent hover:bg-gray-100 dark:hover:bg-gray-800'),
        'data-page-item': oid || '',
        'data-page-selected': isSelected ? '1' : '0',
        title: scene.title || ('Page ' + (idx + 1)),
        onclick: function () { if (!isSelected) pick(); }
    }, [
        m('div', { class: 'font-medium text-sm' }, 'Page ' + (idx + 1)),
        scene.title ? m('div', { class: 'text-xs text-gray-500 dark:text-gray-400 truncate' }, scene.title) : null,
        badges.length ? m('div', { class: 'flex flex-wrap gap-2 mt-1' }, badges) : null
    ]);
}

function renderReviewPageList() {
    return m('div', { class: 'w-56 flex-shrink-0 flex flex-col border-r border-gray-200 dark:border-gray-700 pr-2 overflow-y-auto', 'data-testid': 'cb-page-list' }, [
        m('div', { class: 'flex items-center justify-between pb-2 mb-1 border-b border-gray-200 dark:border-gray-700' }, [
            m('span', { class: 'text-xs text-gray-500 uppercase tracking-wide' }, 'Pages'),
            m('span', { class: 'text-xs text-gray-400 dark:text-gray-500' }, String(reviewScenes.length))
        ]),
        m('div', { class: 'flex flex-col gap-1' }, reviewScenes.map(renderReviewPageListItem))
    ]);
}

// P10-C 4: master/detail body — the page list on the left, the ONE selected page's card on the right
// (the same renderSceneCard as before; every page card used to be stacked here). The selection is
// re-seated on the first page if it points nowhere, so a non-empty book always shows a card.
function renderReviewBody() {
    let idx = selectedReviewIndex();
    if (idx < 0) { ensureReviewSelection(0); idx = selectedReviewIndex(); }
    let tab = pagesCtx && pagesCtx.tab === 'page' ? 'page' : 'edit';
    return m('div', { class: 'flex gap-4', style: 'min-height: 400px;', 'data-testid': 'cb-review-body' }, [
        renderReviewPageList(),
        m('div', { class: 'flex-1 min-w-0 overflow-y-auto', 'data-testid': 'cb-page-detail', 'data-tab': tab },
            // Every child is keyed (the card carries its scene key), and no null hole precedes them — Mithril
            // refuses a fragment that mixes keyed and unkeyed vnodes.
            idx >= 0 ? [
                pagesCtx ? renderPageTabBar(tab) : null,
                tab === 'page' ? renderPageView(reviewScenes[idx], idx) : renderSceneCard(reviewScenes[idx], idx)
            ].filter(Boolean) : null)
    ]);
}

// ── Edit › Pages › Page tab (§8.2, D3) — the page drawn as Read draws it, flippable, cross-linked ─────
function renderPageTabBar(tab) {
    function setTab(t) {
        if (t === tab || !pagesCtx) return;
        // Drafts are kept per page in memory, so a tab switch loses nothing and is not guarded.
        m.route.set(editRoute('cb', pagesCtx.bookObjectId, 'pages', reviewSelectedOid, t === 'page' ? { tab: 'page', guided: pagesCtx.guided ? 1 : null } : { guided: pagesCtx.guided ? 1 : null }));
    }
    return m('div', { key: '__tabs', class: 'flex items-center gap-1 mb-3', 'data-testid': 'cb-page-tabs' }, [
        ['edit', 'Edit'], ['page', 'Page']
    ].map(function (t) {
        let active = t[0] === tab;
        return m('button', {
            key: t[0], type: 'button',
            'data-testid': 'cb-page-tab-' + t[0],
            'data-active': active ? '1' : '0',
            class: 'px-3 py-1 text-xs rounded ' + (active ? 'bg-purple-600 text-white' : 'bg-gray-100 dark:bg-gray-800 text-gray-700 dark:text-gray-300 hover:bg-gray-200'),
            onclick: function () { setTab(t[0]); }
        }, t[1]);
    }));
}

function renderPageView(scene, idx) {
    let total = reviewScenes.length;
    let prev = idx > 0 ? reviewScenes[idx - 1] : null;
    let next = idx < total - 1 ? reviewScenes[idx + 1] : null;
    let flip = function (s) { if (s && pagesCtx) pagesCtx.select(s.objectId, { tab: 'page' }); };
    let shown = Object.assign({}, scene, { imageUrl: reviewSceneImageUrls[scene.objectId] || null });
    let loc = scene.location && scene.location.objectId ? scene.location : null;
    return m('div', { key: 'view-' + (scene.objectId || idx), 'data-testid': 'cb-page-view', 'data-scene-oid': scene.objectId || '' }, [
        m('div', { class: 'flex items-center gap-2 mb-2' }, [
            iconBtn('chevron_left', 'Previous page', function () { flip(prev); }, { 'data-testid': 'cb-page-prev', disabled: !prev }),
            m('span', { class: 'text-xs text-gray-500', 'data-testid': 'cb-page-view-label' }, 'Page ' + (idx + 1) + ' of ' + total),
            iconBtn('chevron_right', 'Next page', function () { flip(next); }, { 'data-testid': 'cb-page-next', disabled: !next }),
            m('span', { class: 'flex-1' }),
            loc ? m('a', {
                'data-testid': 'cb-page-location-link',
                'data-location-id': loc.objectId,
                href: '#!' + editLink('cb', pagesCtx ? pagesCtx.bookObjectId : reviewBookObjectId, { type: 'location', id: loc.objectId }),
                class: 'text-xs flex items-center gap-1 text-teal-700 dark:text-teal-300 underline',
                title: 'Edit this location',
                onclick: function (e) { e.preventDefault(); goEditSection('locations', loc.objectId); }
            }, [m('span', { class: 'material-symbols-outlined', style: 'font-size:14px' }, 'location_on'), pageLocationLabel(scene).replace(/^located: /, '')])
                : m('span', { class: 'text-xs text-gray-400', 'data-testid': 'cb-page-location-none' }, 'No location'),
            sceneIsDirty(scene) ? chip('unsaved', 'amber', { 'data-testid': 'cb-page-view-unsaved' }) : null
        ]),
        m('div', { class: 'rounded-lg overflow-hidden border border-gray-200 dark:border-gray-700' },
            renderChapBookPage(shown, undefined, !!(reviewBook && reviewBook.fixPageHeight)))
    ]);
}

function renderSceneCard(scene, idx) {
    let isLast = idx === reviewScenes.length - 1;
    let alignOptions = ['left', 'center', 'right'];
    let alignIcons = { left: 'format_align_left', center: 'format_align_center', right: 'format_align_right' };
    let oid = scene.objectId;
    let overrideOpen = !!sceneOverrideExpanded[oid];
    let overridden = sceneHasOverride(scene);
    let overrideSaved = !!overrideSummary(scene.configOverride);
    let overridePending = !!(scene._dirty && scene._dirty.has('override'));
    return m('div', {
        key: scene.objectId || idx,
        class: 'rounded-lg border border-gray-200 dark:border-gray-700 bg-white dark:bg-gray-900 p-4 space-y-3'
    }, [
        // Scene header row
        m('div', { class: 'flex items-center gap-2' }, [
            m('span', { class: 'text-xs text-gray-400 dark:text-gray-500 font-mono flex-shrink-0' },
                'Page ' + (idx + 1) + ' of ' + reviewScenes.length),
            scene._saving ? m('span', { class: 'ml-2 text-xs text-blue-500' }, 'Saving...') : null,
            m('div', { class: 'ml-auto flex items-center gap-2' }, [
                // Current mood (re-derived by the per-page Analyze button). Informational badge only.
                scene.mood ? m('span', {
                    class: 'text-xs text-gray-500 dark:text-gray-400 flex items-center gap-1',
                    title: 'Mood derived from this page\'s stanza'
                }, [
                    m('span', { class: 'material-symbols-outlined', style: 'font-size:14px;vertical-align:middle' }, 'mood'),
                    scene.mood
                ]) : null,
                // Per-page LLM actions — prompt & analysis ONLY (neither renders an SD image). Both key
                // the shared analyzingIds spinner set by SCENE objectId, so clicking one disables both.
                m('button', {
                    class: 'cb-page-regen-prompt px-2 py-1 rounded bg-indigo-100 dark:bg-indigo-900/30 text-indigo-700 dark:text-indigo-300 text-xs hover:bg-indigo-200 disabled:opacity-40 flex items-center gap-1',
                    'data-testid': 'cb-page-regen-prompt',
                    title: 'Re-derive this page\'s landscape prompt via the LLM (prompt only — no image is rendered)',
                    disabled: scene._saving || roleWarning || analyzingIds.has(oid),
                    onclick: function () { doRegeneratePagePrompt(idx); }
                }, [
                    m('span', { class: 'material-symbols-outlined', style: 'font-size:14px;vertical-align:middle' },
                        analyzingIds.has(oid) ? 'hourglass_empty' : 'auto_fix_high'),
                    ' Regen prompt'
                ]),
                m('button', {
                    class: 'cb-page-analyze px-2 py-1 rounded bg-blue-100 dark:bg-blue-900/30 text-blue-700 dark:text-blue-300 text-xs hover:bg-blue-200 disabled:opacity-40 flex items-center gap-1',
                    'data-testid': 'cb-page-analyze',
                    title: 'Re-derive this page\'s mood from its own stanza via the LLM (analysis only — no image)',
                    disabled: scene._saving || roleWarning || analyzingIds.has(oid),
                    onclick: function () { doAnalyzePage(idx); }
                }, [
                    m('span', { class: 'material-symbols-outlined', style: 'font-size:14px;vertical-align:middle' },
                        analyzingIds.has(oid) ? 'hourglass_empty' : 'psychology'),
                    analyzingIds.has(oid) ? ' Analyzing...' : ' Analyze'
                ]),
                // P3-7: which library location (and variant) this page is pointed at; opens the picker.
                renderPageLocationChip(scene),
                // D3: after a merge-up the backend flags imageStale — the existing image no longer
                // matches the (now longer) stanza. Informational badge only; the user re-renders via the
                // per-page button below (no auto-regen).
                (scene.imageStale && scene.imageObjectId) ? m('span', {
                    class: 'text-xs text-amber-600 dark:text-amber-400 flex items-center gap-1',
                    title: 'The stanza changed since this image was rendered — re-render this page to refresh it'
                }, [
                    m('span', { class: 'material-symbols-outlined', style: 'font-size:14px;vertical-align:middle' }, 'sync_problem'),
                    'Image outdated'
                ]) : null,
                // Skip-render: an un-prompted scene produced no image on the last render because there was
                // no usable landscape prompt (LLM double-blank). Offer an explicit per-scene regenerate.
                isSceneUnprompted(scene) ? [
                    m('span', { class: 'text-xs text-amber-600 dark:text-amber-400 flex items-center gap-1' }, [
                        m('span', { class: 'material-symbols-outlined', style: 'font-size:14px;vertical-align:middle' }, 'warning'),
                        'Needs prompt'
                    ]),
                    m('button', {
                        class: 'px-2 py-1 rounded bg-orange-600 text-white text-xs hover:bg-orange-700 disabled:opacity-40 flex items-center gap-1',
                        'data-testid': 'cb-page-regenerate',
                        'data-scene-oid': scene.objectId,
                        title: 'Regenerate this page — resolves a landscape prompt via the LLM, then renders an image',
                        disabled: scene._saving || roleWarning,
                        onclick: function () { doRegenerateScene(idx); }
                    }, [
                        m('span', { class: 'material-symbols-outlined', style: 'font-size:14px;vertical-align:middle' }, 'refresh'),
                        ' Regenerate'
                    ])
                ] : null,
                // D1: the ONE explicit per-card Save. Disabled when the card is clean; commits only the
                // dirty fields (a scene-field PATCH, a landscape-prompt PUT, and/or a config-override PUT).
                m('button', {
                    class: 'px-3 py-1 rounded text-xs flex items-center gap-1 disabled:opacity-40 ' + (sceneIsDirty(scene)
                        ? 'bg-purple-600 text-white hover:bg-purple-700'
                        : 'bg-gray-100 dark:bg-gray-700 text-gray-500 dark:text-gray-400'),
                    'data-testid': 'cb-page-save',
                    'data-scene-oid': scene.objectId,
                    title: sceneIsDirty(scene) ? 'Save unsaved changes on this page' : 'No unsaved changes',
                    disabled: scene._saving || roleWarning || !sceneIsDirty(scene),
                    onclick: function () { doSaveScene(idx); }
                }, [
                    m('span', { class: 'material-symbols-outlined', style: 'font-size:14px;vertical-align:middle' }, 'save'),
                    sceneIsDirty(scene) ? ' Save' : ' Saved'
                ])
            ])
        ]),
        // Title
        m('div', [
            m('label', { class: 'block text-xs font-medium text-gray-500 dark:text-gray-400 mb-0.5' }, 'Title'),
            m('input', {
                type: 'text',
                class: 'w-full px-2 py-1 rounded border border-gray-300 dark:border-gray-600 bg-white dark:bg-gray-800 text-sm dark:text-white',
                value: scene.title,
                oninput: function (e) { scene.title = e.target.value; markSceneDirty(scene, 'title'); m.redraw(); }
            })
        ]),
        // Stanza — one larger textarea (D1); edits mark the card dirty, no on-blur auto-save.
        m('div', [
            m('label', { class: 'block text-xs font-medium text-gray-500 dark:text-gray-400 mb-0.5' }, 'Stanza text'),
            m('textarea', {
                rows: 12,
                class: 'w-full px-2 py-1 rounded border border-gray-300 dark:border-gray-600 bg-white dark:bg-gray-800 text-sm dark:text-white font-mono resize-y',
                value: scene.poemStanza,
                oninput: function (e) { scene.poemStanza = e.target.value; markSceneDirty(scene, 'poemStanza'); m.redraw(); }
            })
        ]),
        // Style controls + actions
        m('div', { class: 'flex flex-wrap items-center gap-3' }, [
            // Font
            m('div', { class: 'flex items-center gap-1.5' }, [
                m('label', { class: 'text-xs text-gray-500 dark:text-gray-400' }, 'Font'),
                m('select', {
                    class: 'px-2 py-1 rounded border border-gray-300 dark:border-gray-600 bg-white dark:bg-gray-800 text-xs dark:text-white',
                    value: scene.pageFont,
                    onchange: function (e) {
                        scene.pageFont = e.target.value;
                        markSceneDirty(scene, 'pageFont');
                        m.redraw();
                    }
                }, FONT_OPTIONS.map(function (opt) {
                    return m('option', { value: opt.value }, opt.label);
                }))
            ]),
            // Text color (new pageTextColor field)
            m('div', { class: 'flex items-center gap-1.5' }, [
                m('label', { class: 'text-xs text-gray-500 dark:text-gray-400' }, 'Text color'),
                m('input', {
                    type: 'color',
                    class: 'w-8 h-7 rounded border border-gray-300 dark:border-gray-600 cursor-pointer',
                    value: scene.pageTextColor || '#ffffff',
                    onchange: function (e) {
                        scene.pageTextColor = e.target.value;
                        markSceneDirty(scene, 'pageTextColor');
                        m.redraw();
                    }
                })
            ]),
            // Background color
            m('div', { class: 'flex items-center gap-1.5' }, [
                m('label', { class: 'text-xs text-gray-500 dark:text-gray-400' }, 'Bg color'),
                m('input', {
                    type: 'color',
                    class: 'w-8 h-7 rounded border border-gray-300 dark:border-gray-600 cursor-pointer',
                    value: scene.pageBgColor || '#000000',
                    onchange: function (e) {
                        scene.pageBgColor = e.target.value;
                        markSceneDirty(scene, 'pageBgColor');
                        m.redraw();
                    }
                })
            ]),
            // Background opacity (0-100%). Unset renders at the historical default of 40 so choosing a
            // bg color keeps its translucency instead of going fully opaque.
            m('div', { class: 'flex items-center gap-1.5' }, [
                m('label', { class: 'text-xs text-gray-500 dark:text-gray-400' }, 'Bg opacity'),
                m('input', {
                    type: 'range',
                    min: 0, max: 100, step: 5,
                    class: 'w-24 cursor-pointer',
                    value: (scene.pageBgOpacity != null ? scene.pageBgOpacity : 40),
                    oninput: function (e) {
                        scene.pageBgOpacity = Number(e.target.value);
                        markSceneDirty(scene, 'pageBgOpacity');
                        m.redraw();
                    }
                }),
                m('span', { class: 'text-xs text-gray-500 dark:text-gray-400 w-8 text-right' },
                    (scene.pageBgOpacity != null ? scene.pageBgOpacity : 40) + '%')
            ]),
            // Text alignment
            m('div', { class: 'flex items-center gap-1' }, [
                m('span', { class: 'text-xs text-gray-500 dark:text-gray-400 mr-1' }, 'Align'),
                alignOptions.map(function (align) {
                    let active = scene.pageTextAlign === align;
                    return m('button', {
                        key: align,
                        class: 'px-1.5 py-1 rounded text-xs ' + (active
                            ? 'bg-purple-600 text-white'
                            : 'bg-gray-100 dark:bg-gray-700 text-gray-600 dark:text-gray-300 hover:bg-gray-200 dark:hover:bg-gray-600'),
                        title: align.charAt(0).toUpperCase() + align.slice(1),
                        onclick: function () {
                            scene.pageTextAlign = active ? '' : align;
                            markSceneDirty(scene, 'pageTextAlign');
                            m.redraw();
                        }
                    }, m('span', {
                        class: 'material-symbols-outlined',
                        style: 'font-size:14px;vertical-align:middle'
                    }, alignIcons[align]));
                })
            ]),
            // Split / Merge buttons
            m('div', { class: 'ml-auto flex items-center gap-2' }, [
                m('button', {
                    class: 'px-2 py-1 rounded bg-blue-100 dark:bg-blue-900/30 text-blue-700 dark:text-blue-300 text-xs hover:bg-blue-200 disabled:opacity-40 flex items-center gap-1',
                    title: 'Split stanza at midpoint into two pages',
                    disabled: scene._saving || roleWarning || (scene.poemStanza || '').split('\n').filter(function (l) { return l.trim(); }).length < 2,
                    onclick: function () { doSplitScene(idx); }
                }, [
                    m('span', { class: 'material-symbols-outlined', style: 'font-size:14px;vertical-align:middle' }, 'call_split'),
                    ' Split'
                ]),
                m('button', {
                    class: 'px-2 py-1 rounded bg-amber-100 dark:bg-amber-900/30 text-amber-700 dark:text-amber-300 text-xs hover:bg-amber-200 disabled:opacity-40 flex items-center gap-1',
                    title: 'Merge this page with the next',
                    disabled: scene._saving || roleWarning || isLast,
                    onclick: function () { doMergeScene(idx); }
                }, [
                    m('span', { class: 'material-symbols-outlined', style: 'font-size:14px;vertical-align:middle' }, 'merge'),
                    ' Merge'
                ]),
                m('button', {
                    class: 'px-2 py-1 rounded bg-red-100 dark:bg-red-900/30 text-red-600 dark:text-red-400 text-xs hover:bg-red-200 disabled:opacity-40 flex items-center gap-1',
                    title: 'Remove this page',
                    disabled: scene._saving || roleWarning,
                    onclick: function () { doDeleteScene(idx); }
                }, [
                    m('span', { class: 'material-symbols-outlined', style: 'font-size:14px;vertical-align:middle' }, 'delete'),
                    ' Remove'
                ])
            ])
        ]),
        // Editable landscape prompt — the LLM-generated SD prompt for this page, stored on the scene at
        // book-create time. Surfaced here (pre-filled from scene.sdPrompt) so every landscape prompt can
        // be reviewed / edited / overridden BEFORE rendering. Editing marks the card dirty; the card's
        // single Save persists it verbatim via PUT .../scene/{oid}/prompt (blank clears it). "Re-render
        // this page" renders JUST this page using the current text — no need to re-render the whole book.
        m('div', { class: 'text-xs border-t border-gray-100 dark:border-gray-800 pt-2', 'data-scene-oid': oid }, [
            m('div', { class: 'flex items-center justify-between mb-1' }, [
                m('label', { class: 'block text-xs font-medium text-gray-500 dark:text-gray-400' }, 'Landscape prompt'),
                reviewSceneImageUrls[oid] ? m('span', { class: 'text-xs text-green-600 dark:text-green-400' }, 'image ready') : null
            ]),
            m('textarea', {
                class: 'cb-scene-prompt w-full px-2 py-1 rounded border border-gray-300 dark:border-gray-600 bg-white dark:bg-gray-800 text-xs dark:text-white font-mono resize-y',
                'data-scene-oid': oid,
                rows: 3,
                placeholder: 'Landscape image prompt — edit to override before rendering. Leave blank to let the LLM generate one.',
                value: scene.sdPrompt || '',
                disabled: scene._saving || roleWarning,
                oninput: function (e) { scene.sdPrompt = e.target.value; markSceneDirty(scene, 'sdPrompt'); m.redraw(); }
            }),
            reviewSceneImageUrls[oid] ? m('img', Object.assign({
                class: 'cb-scene-image mt-2 rounded border border-gray-200 dark:border-gray-700 max-h-40 object-cover cursor-pointer hover:opacity-80',
                'data-scene-oid': oid,
                src: reviewSceneImageUrls[oid],
                alt: 'Page ' + (idx + 1) + ' image'
            }, imageViewAttrs(reviewSceneImageUrls[oid], 'Page ' + (idx + 1)))) : null,
            m('div', { class: 'flex items-center gap-2 mt-1' }, [
                // One way to commit: the card's Save (cb-page-save) saves the prompt with the page's other edits, and
                // Re-render saves any pending edits before it renders. (The separate "Save prompt" button is gone.)
                m('button', {
                    class: 'cb-rerender-page px-2 py-0.5 rounded bg-orange-600 text-white hover:bg-orange-700 disabled:opacity-40 flex items-center gap-1',
                    'data-testid': 'cb-page-rerender',
                    'data-scene-oid': oid,
                    'data-pinned': scene.pinned === true ? '1' : '0',
                    title: "Save this page's pending edits, then re-render just this page — no need to re-render the whole book",
                    disabled: scene._saving || roleWarning,
                    onclick: function () { doRerenderScene(idx); }
                }, [
                    m('span', { class: 'material-symbols-outlined', style: 'font-size:14px;vertical-align:middle' }, 'refresh'),
                    ' Re-render this page'
                ])
            ])
        ]),
        // Per-scene SD-config overrides (Gap 8) — now rendered with the shared SdConfigPanel in override
        // mode (same field set/options as the book toolbar and the pre-render dialog). Collapsed by
        // default; mounted only while expanded. Editing marks the card dirty ('override'); the card's
        // single Save persists the SPARSE delta (computeSceneOverrideDelta). Clear removes the override.
        m('div', { class: 'text-xs border-t border-gray-100 dark:border-gray-800 pt-2' }, [
            m('div', { class: 'flex items-center justify-between' }, [
                m('button', {
                    class: 'flex items-center gap-1 cursor-pointer text-gray-500 hover:text-gray-700 dark:hover:text-gray-300',
                    onclick: function () { sceneOverrideExpanded[oid] = !overrideOpen; m.redraw(); }
                }, [
                    m('span', {
                        class: 'material-symbols-outlined',
                        style: 'font-size:16px;transition:transform 0.15s;' + (overrideOpen ? 'transform:rotate(90deg);' : '')
                    }, 'chevron_right'),
                    m('span', 'Image config overrides'),
                    // A status, not a control: "overridden" = this page has SAVED overrides; "unsaved" = edits in the
                    // panel not yet saved (the card's Save commits them). The old "set" badge read like a button.
                    overrideSaved ? m('span', {
                        'data-testid': 'cb-override-saved',
                        title: 'This page has saved image config overrides; they apply when this page renders',
                        class: 'ml-1 px-1.5 rounded bg-purple-100 dark:bg-purple-900/40 text-purple-700 dark:text-purple-300'
                    }, 'overridden') : null,
                    overridePending ? m('span', {
                        'data-testid': 'cb-override-unsaved',
                        title: 'Override edits not saved yet — use this page\'s Save',
                        class: 'ml-1 px-1.5 rounded bg-amber-100 dark:bg-amber-900/40 text-amber-700 dark:text-amber-300'
                    }, 'unsaved') : null
                ]),
                overridden ? m('button', {
                    class: 'px-2 py-0.5 rounded bg-gray-100 dark:bg-gray-700 text-gray-600 dark:text-gray-300 hover:bg-gray-200 dark:hover:bg-gray-600 disabled:opacity-40',
                    title: 'Clear this page\'s overrides (revert to the book config)',
                    disabled: scene._saving || roleWarning,
                    onclick: function () { doClearSceneOverride(idx); }
                }, 'Clear') : null
            ]),
            !overrideOpen && overrideSaved ? m('div', {
                'data-testid': 'cb-override-summary',
                class: 'mt-1 ml-5 text-[11px] text-gray-500 dark:text-gray-400 truncate',
                title: overrideSummary(scene.configOverride, 99)
            }, overrideSummary(scene.configOverride)) : null,
            overrideOpen ? m('div', { class: 'mt-2' }, m(SdConfigPanel, {
                inst: getSceneOverrideInst(scene),
                models: renderSdModelList,
                loras: renderSdLoraList,
                onChange: function () { markSceneDirty(scene, 'override'); m.redraw(); }
            })) : null
        ])
    ]);
}

// ── ChapBook Edit mode (§8.2) — Book · Style · Locations · Pages · Cover & Art · Review · Render ─────────
// Book / Style / Pages / Render are SectionAdapters (components/bookWorkspace.js header) over this module's edit
// state (review* — the state the pre-workspace "Review" page held). features/chapBookWorkspace.js builds the
// workspace and its routes; Locations, Cover & Art and Review are the PictureBook adapters, told ctx.kind = 'cb'.

let editCtx = null;          // the active CB section's ctx (cross-links from inside a section go through ctx.go)
let pagesCtx = null;         // the Pages section's ctx while it is active (selection, tab); null outside the workspace
let editNeedsReload = false; // set when Read / the library is entered: the next Edit entry re-reads the book
let editPoemIds = [];        // the book's source poems (persisted create-time ids ∪ GET /poems?bookObjectId)
let editAnalyzingPoems = false;
let readerLastOid = null;    // the page Read last showed (§4.3: Edit → Read from a non-Pages section returns there)

/** A route under this book's Edit mode, through the section ctx (guarded) when there is one. */
function goEditSection(section, item, query) {
    if (editCtx && editCtx.go) return editCtx.go(section, item, query);
    return guardedRoute(editRoute('cb', reviewBookObjectId, section, item, query));
}

/** Fresh edit state for one book, then its load (the body of the old ChapBookReview.oninit). */
function resetEditBook(bookObjectId) {
    reviewBookObjectId = bookObjectId || null;
    reviewBook = null;
    reviewScenes = [];
    // P10-C 4: a re-entered editor starts on page 1 unless the route names a page (loadReviewBook seats it).
    reviewSelectedOid = null;
    reviewLoading = false;
    reviewError = null;
    // A render still running for this book keeps Render disabled after a re-entry (no parallel second render).
    reviewRendering = renderRunningFor === reviewBookObjectId && !!reviewBookObjectId;
    reviewGroupId = null;
    // 266 j: a re-entered editor says the landscape-prompt summary once more (once per book load).
    placeholderToastedFor = null;
    // Gap 8: reset per-scene override caches so a re-entered editor starts fresh
    sceneOverrideInsts = {};
    sceneOverrideExpanded = {};
    // D2 / D4: reset the book-style draft + the Style section's image-settings collapsible
    bookStyle = { pageFont: '', pageTextColor: '', pageBgColor: '', pageBgOpacity: null, pageTextAlign: '' };
    bookStyleSaved = Object.assign({}, bookStyle);
    bookStyleSaving = false;
    bookSdExpanded = false;
    // Landscape-prompt review: reset per-scene preview URLs so a re-entered editor starts fresh
    reviewSceneImageUrls = {};
    reviewCovers = null;
    // Issue 8: reset render dialog state
    showRenderDialog = false;
    pendingRenderBookId = null;
    pendingRenderCallback = null;
    renderSdCfg = {};
    editPoemIds = [];
    editAnalyzingPoems = false;
    editNeedsReload = false;
    // Issue 9 / D6: block page edits + render when the AccountUsers role is absent
    roleWarning = lacksUserRole(page.context && page.context());
    // D2: prime the shared SD catalog + the book-level SD config instance (Style's Image settings and Render show
    // the same instance).
    loadRenderSdModels();
    loadRenderSdLoras();
    ensureRenderSdConfig(reviewBookObjectId);
    ensureConfigChatConfigDefault();
    if (reviewBookObjectId) {
        loadReviewBook(reviewBookObjectId);
        loadEditPoemIds(reviewBookObjectId);
    }
}

/** Load the book once per Edit entry (a different book, or a return from Read / the library). */
function ensureEditBook(bookObjectId) {
    if (!bookObjectId) return;
    if (reviewBookObjectId !== bookObjectId || editNeedsReload) resetEditBook(bookObjectId);
}

// FIX C + D5: the poems behind this book — the server-derived (book-FK-scoped) ids unioned with the create-time
// ids persisted in localStorage — so "Analyze poems" works for books opened without the create flow's state.
async function loadEditPoemIds(bookObjectId) {
    let ids = loadPersistedReaderPoemIds(bookObjectId).slice();
    let serverIds = await fetchBookScopedPoemIds(bookObjectId);
    serverIds.forEach(function (id) { if (ids.indexOf(id) === -1) ids.push(id); });
    if (reviewBookObjectId === bookObjectId) {
        editPoemIds = ids;
        m.redraw();
    }
}

// The reader's old book-level Analyze (theme analysis of the source poems, a per-poem endpoint), now an action of
// Edit › Pages. It uses the session's chat config (Edit › Book); per-page Analyze stays on each page.
async function analyzeEditPoems() {
    if (!editPoemIds.length || editAnalyzingPoems) return;
    editAnalyzingPoems = true;
    m.redraw();
    let ok = 0, fail = 0;
    let chatConfigName = effectiveChatConfigName();
    for (let pid of editPoemIds) {
        try { await analyzePoem(pid, chatConfigName); ok++; }
        catch (e) { fail++; }
    }
    editAnalyzingPoems = false;
    if (fail) page.toast('warn', 'Analyzed ' + ok + ' poem(s); ' + fail + ' failed');
    else page.toast('success', 'Analyzed ' + ok + ' poem(s)');
    m.redraw();
}

function roleBanner() {
    return roleWarning ? m('div', { 'data-testid': 'cb-role-warning', class: 'mb-4 p-3 rounded bg-yellow-50 dark:bg-yellow-900/20 border border-yellow-300 dark:border-yellow-700 text-sm text-yellow-800 dark:text-yellow-200 flex items-center gap-2' }, [
        m('span', { class: 'material-symbols-outlined text-yellow-500' }, 'warning'),
        'You need the AccountUsers role to use ChapBook features.'
    ]) : null;
}

/** Pages that still need a render: image outdated, no usable prompt, or no image at all. Pure — unit-tested. */
function pagesNeedingRender(scenes) {
    return (scenes || []).filter(function (s) {
        if (!s) return false;
        return (s.imageStale && s.imageObjectId) || isSceneUnprompted(s) || !s.imageObjectId;
    }).length;
}

function editLoaded(ctx) {
    return !!ctx && reviewBookObjectId === ctx.bookObjectId && !reviewLoading && (reviewBook != null || reviewScenes.length > 0);
}

// The dirty sources the workspace guards (§6.2-3): every unsaved page, and the book-style draft.
const CB_PAGES_DIRTY = 'cb-pages';
const CB_STYLE_DIRTY = 'cb-style';

async function saveAllDirtyPages() {
    if (!reviewScenes.some(sceneIsDirty)) return true;
    return doSaveAllScenes();
}

/** Drop every page draft and re-read the book, so the pages show the stored values again. */
function discardPageDrafts() {
    reviewScenes.forEach(function (s) {
        if (sceneIsDirty(s)) { s._dirty = new Set(); resetSceneOverride(s.objectId); }
    });
    if (reviewBookObjectId) loadReviewBook(reviewBookObjectId);
}

function registerEditGuards() {
    registerDirty(CB_PAGES_DIRTY, {
        label: 'Pages',
        isDirty: function () { return reviewScenes.some(sceneIsDirty); },
        save: saveAllDirtyPages,
        discard: discardPageDrafts
    });
    registerDirty(CB_STYLE_DIRTY, {
        label: 'Book style',
        isDirty: bookStyleDirty,
        save: saveBookStyle,
        discard: discardBookStyle
    });
}

function enterSection(ctx) {
    editCtx = ctx;
    registerEditGuards();
    ensureEditBook(ctx.bookObjectId);
}

// ── Edit › Book ───────────────────────────────────────────────────────

const cbBookSection = {
    init: enterSection,
    select: function (ctx) { editCtx = ctx; },
    status: function (ctx) { return editLoaded(ctx) && reviewBook ? { kind: 'ok' } : null; },
    toolbar: function () {
        return { title: 'Book', meta: [metaText(reviewScenes.length + ' page' + (reviewScenes.length !== 1 ? 's' : ''))] };
    },
    body: function (ctx) {
        editCtx = ctx;
        let block = stateBlock({ loading: reviewLoading && !reviewBook, error: reviewError ? 'Error: ' + reviewError : null, loadingText: 'Loading the book…' });
        if (block) return block;
        let b = reviewBook || {};
        return m('div', { class: 'max-w-4xl space-y-6', 'data-testid': 'cb-book-section' }, [
            roleBanner(),
            m('section', [
                m('h3', { class: 'text-sm font-semibold mb-2' }, 'Book'),
                m('dl', { class: 'grid grid-cols-[10rem_1fr] gap-y-1 text-sm' }, [
                    m('dt', { class: 'text-gray-500' }, 'Name'), m('dd', { 'data-testid': 'cb-book-name' }, b.name || b.slug || '—'),
                    m('dt', { class: 'text-gray-500' }, 'Slug'), m('dd', { class: 'font-mono text-xs' }, b.slug || '—'),
                    m('dt', { class: 'text-gray-500' }, 'Pages'), m('dd', String(reviewScenes.length)),
                    m('dt', { class: 'text-gray-500' }, 'Max lines per page'),
                    m('dd', { 'data-testid': 'cb-book-max-lines' }, [
                        String(b.maxLinesPerPage != null ? b.maxLinesPerPage : 8),
                        m('span', { class: 'ml-2 text-xs text-gray-400' }, 'set when the book was created — use Split / Merge on Pages to change a page')
                    ])
                ])
            ]),
            m('section', [
                m('h3', { class: 'text-sm font-semibold mb-2' }, 'Pages'),
                // The SINGLE fixed-page-height toggle (data-testid cb-fix-page-height): an immediate command, saved as
                // soon as it changes (setBookFixPageHeight checks the PATCH's boolean result).
                m('label', { class: 'flex items-center gap-2 text-sm dark:text-white cursor-pointer select-none' }, [
                    m('input', {
                        type: 'checkbox',
                        'data-testid': 'cb-fix-page-height',
                        checked: !!b.fixPageHeight,
                        disabled: roleWarning || !reviewBook,
                        onchange: function (e) { setBookFixPageHeight(reviewBook, e.target.checked); }
                    }),
                    'Fixed page height',
                    m('span', { class: 'text-xs text-gray-400' }, '(saved immediately; clamps each page to one height in Read and in the export)')
                ])
            ]),
            m('section', { class: 'max-w-md' }, [
                m('h3', { class: 'text-sm font-semibold mb-2' }, 'Defaults'),
                renderChatConfigControl({
                    stacked: true, label: 'Default chat config — for this session', testid: 'cb-config-chatconfig', ref: configChatConfigRef,
                    resolving: _configChatConfigResolving, placeholder: '(default — click to select)',
                    title: 'Used by Analyze, Regen prompt and Render while this session lasts',
                    onPick: function (ref) { configChatConfigRef = ref; m.redraw(); }
                }),
                m('p', { class: 'text-xs text-gray-500 mt-1', 'data-testid': 'cb-config-chatconfig-note' },
                    'A ChapBook does not store a chat config, so this choice lasts for this session only.')
            ]),
            m('section', { class: 'border border-red-200 dark:border-red-900 rounded p-3' }, [
                m('h3', { class: 'text-sm font-semibold mb-2 text-red-700 dark:text-red-400' }, 'Danger zone'),
                m('button', {
                    'data-testid': 'cb-book-delete',
                    class: BTN_DANGER,
                    disabled: !reviewBook,
                    onclick: function () {
                        doDeleteBook(reviewBook).then(function (ok) { if (ok) m.route.set('/chap-book'); });
                    }
                }, 'Delete this ChapBook')
            ])
        ]);
    }
};

// ── Edit › Style ──────────────────────────────────────────────────────

function renderStyleBar() {
    let ch = bookStyleChangedKeys();
    let mark = function (k) { return dirtyMark(ch.indexOf(k) >= 0, 'cb-style-dirty-' + k); };
    let alignIcons = { left: 'format_align_left', center: 'format_align_center', right: 'format_align_right' };
    let off = roleWarning || bookStyleSaving;
    return m('div', { class: 'flex flex-wrap items-center gap-4', 'data-testid': 'cb-style-bar' }, [
        m('div', { class: 'flex items-center gap-1.5' }, [
            m('label', { class: 'text-xs text-gray-500 dark:text-gray-400' }, ['Font', mark('pageFont')]),
            m('select', {
                'data-testid': 'cb-style-font',
                class: 'px-2 py-1 rounded border border-gray-300 dark:border-gray-600 bg-white dark:bg-gray-800 text-xs dark:text-white',
                value: bookStyle.pageFont,
                disabled: off,
                onchange: function (e) { setBookStyleDraft('pageFont', e.target.value); }
            }, FONT_OPTIONS.map(function (opt) { return m('option', { value: opt.value }, opt.label); }))
        ]),
        m('div', { class: 'flex items-center gap-1.5' }, [
            m('label', { class: 'text-xs text-gray-500 dark:text-gray-400' }, ['Text colour', mark('pageTextColor')]),
            m('input', {
                type: 'color', 'data-testid': 'cb-style-text-color',
                class: 'w-8 h-7 rounded border border-gray-300 dark:border-gray-600 cursor-pointer',
                value: bookStyle.pageTextColor || '#ffffff',
                disabled: off,
                onchange: function (e) { setBookStyleDraft('pageTextColor', e.target.value); }
            })
        ]),
        m('div', { class: 'flex items-center gap-1.5' }, [
            m('label', { class: 'text-xs text-gray-500 dark:text-gray-400' }, ['Bg colour', mark('pageBgColor')]),
            m('input', {
                type: 'color', 'data-testid': 'cb-style-bg-color',
                class: 'w-8 h-7 rounded border border-gray-300 dark:border-gray-600 cursor-pointer',
                value: bookStyle.pageBgColor || '#000000',
                disabled: off,
                onchange: function (e) { setBookStyleDraft('pageBgColor', e.target.value); }
            })
        ]),
        // Background opacity (0-100%). Unset renders at the historical default of 40.
        m('div', { class: 'flex items-center gap-1.5' }, [
            m('label', { class: 'text-xs text-gray-500 dark:text-gray-400' }, ['Bg opacity', mark('pageBgOpacity')]),
            m('input', {
                type: 'range', min: 0, max: 100, step: 5, 'data-testid': 'cb-style-bg-opacity',
                class: 'w-24 cursor-pointer',
                value: (bookStyle.pageBgOpacity != null ? bookStyle.pageBgOpacity : 40),
                disabled: off,
                oninput: function (e) { setBookStyleDraft('pageBgOpacity', Number(e.target.value)); }
            }),
            m('span', { class: 'text-xs text-gray-500 dark:text-gray-400 w-8 text-right' },
                (bookStyle.pageBgOpacity != null ? bookStyle.pageBgOpacity : 40) + '%')
        ]),
        m('div', { class: 'flex items-center gap-1' }, [
            m('span', { class: 'text-xs text-gray-500 dark:text-gray-400 mr-1' }, ['Align', mark('pageTextAlign')]),
            ['left', 'center', 'right'].map(function (align) {
                let active = bookStyle.pageTextAlign === align;
                return m('button', {
                    key: align, type: 'button', 'data-testid': 'cb-style-align-' + align,
                    class: 'px-1.5 py-1 rounded text-xs ' + (active
                        ? 'bg-purple-600 text-white'
                        : 'bg-gray-100 dark:bg-gray-700 text-gray-600 dark:text-gray-300 hover:bg-gray-200 dark:hover:bg-gray-600'),
                    title: align.charAt(0).toUpperCase() + align.slice(1),
                    disabled: off,
                    onclick: function () { setBookStyleDraft('pageTextAlign', active ? '' : align); }
                }, m('span', { class: 'material-symbols-outlined', style: 'font-size:14px;vertical-align:middle' }, alignIcons[align]));
            })
        ])
    ]);
}

/** The on-screen preview: the selected (else first) page drawn with the DRAFT book style. */
function renderStylePreview() {
    let idx = selectedReviewIndex();
    let s = reviewScenes[idx >= 0 ? idx : 0];
    if (!s) return null;
    let shown = Object.assign({}, s, { imageUrl: reviewSceneImageUrls[s.objectId] || null });
    BOOK_STYLE_KEYS.forEach(function (k) { shown[k] = bookStyle[k]; });
    return m('div', { 'data-testid': 'cb-style-preview' }, [
        m('div', { class: 'text-xs text-gray-500 mb-1' }, 'Preview — page ' + ((idx >= 0 ? idx : 0) + 1) + (bookStyleDirty() ? ' (unsaved)' : '')),
        m('div', { class: 'rounded-lg overflow-hidden border border-gray-200 dark:border-gray-700' },
            renderChapBookPage(shown, undefined, !!(reviewBook && reviewBook.fixPageHeight)))
    ]);
}

function renderBookImageSettings(bookObjectId) {
    return m('div', { class: 'border-t border-gray-200 dark:border-gray-700 pt-3' }, [
        m('button', {
            type: 'button',
            'data-testid': 'cb-book-sd-toggle',
            class: 'flex items-center gap-1 text-sm font-semibold text-gray-700 dark:text-gray-300 hover:text-gray-900',
            onclick: function () { bookSdExpanded = !bookSdExpanded; m.redraw(); }
        }, [
            m('span', {
                class: 'material-symbols-outlined',
                style: 'font-size:16px;transition:transform 0.15s;' + (bookSdExpanded ? 'transform:rotate(90deg);' : '')
            }, 'chevron_right'),
            m('span', 'Image settings')
        ]),
        bookSdExpanded ? ((renderSdConfigInst && renderSdConfigBookId === bookObjectId)
            ? m('div', { class: 'mt-2' }, [
                m(SdConfigPanel, { inst: renderSdConfigInst, models: renderSdModelList, loras: renderSdLoraList, onChange: function () { m.redraw(); } }),
                // P0-10d: explicit save of the book-level SD config to the book's stored row (its own Save, §6.2-1).
                m('div', { class: 'flex justify-end mt-2' }, m('button', {
                    'data-testid': 'cb-save-book-sd',
                    class: BTN_PRIMARY,
                    title: 'Save the image settings to this book',
                    disabled: roleWarning || computeBookSdDelta(renderSdConfigInst, renderSdConfigStored) == null,
                    onclick: function () {
                        saveBookSdConfig(bookObjectId).catch(function (e) {
                            page.toast('error', 'Failed to save book image settings: ' + (e.message || ''));
                        });
                    }
                }, 'Save image settings'))
            ])
            : renderSdConfigPlaceholder(bookObjectId, 'text-xs')) : null
    ]);
}

const cbStyleSection = {
    dirtyKeys: [CB_STYLE_DIRTY],
    init: enterSection,
    select: function (ctx) { editCtx = ctx; },
    toolbar: function () {
        let dirty = bookStyleDirty();
        return {
            title: 'Style',
            meta: [dirty ? chip('unsaved', 'amber', { 'data-testid': 'cb-style-unsaved' }) : metaText('applies to every page')],
            actions: [
                btn({ label: 'Revert', icon: 'undo', size: 'sm', disabled: !dirty || bookStyleSaving, onclick: discardBookStyle, attrs: { 'data-testid': 'cb-style-revert' } }),
                btn({ label: bookStyleSaving ? 'Saving…' : 'Save', icon: 'save', size: 'sm', kind: 'primary', disabled: !dirty || bookStyleSaving || roleWarning || !reviewScenes.length,
                    onclick: function () { saveBookStyle(); }, attrs: { 'data-testid': 'cb-style-save' } })
            ]
        };
    },
    body: function (ctx) {
        editCtx = ctx;
        let block = stateBlock({ loading: reviewLoading, error: reviewError ? 'Error: ' + reviewError : null, loadingText: 'Loading scenes...' });
        if (block) return block;
        return m('div', { class: 'max-w-4xl space-y-4', 'data-testid': 'cb-style-section' }, [
            roleBanner(),
            m('h3', { class: 'text-sm font-semibold' }, 'Book style'),
            m('p', { class: 'text-xs text-gray-500' }, 'These apply to every page when you Save (a page can still override them on its Edit tab). Nothing is sent until Save; Revert discards.'),
            reviewScenes.length ? renderStyleBar() : m('div', { class: 'text-sm text-gray-500' }, 'No pages yet.'),
            renderStylePreview(),
            renderBookImageSettings(ctx.bookObjectId)
        ]);
    }
};

// ── Edit › Pages ──────────────────────────────────────────────────────

function pagesToolbar() {
    let unsaved = reviewScenes.filter(sceneIsDirty).length;
    return {
        title: 'Pages',
        meta: [
            metaText(reviewScenes.length + ' page' + (reviewScenes.length !== 1 ? 's' : '')),
            unsaved ? chip(unsaved + ' unsaved', 'amber', { 'data-testid': 'cb-pages-unsaved' }) : null
        ],
        actions: [
            editPoemIds.length ? btn({
                label: editAnalyzingPoems ? 'Analyzing…' : 'Analyze poems', icon: 'psychology', size: 'sm',
                title: 'Re-analyze the source poems\' themes with the session chat config (Book section)',
                disabled: editAnalyzingPoems || roleWarning, onclick: analyzeEditPoems, attrs: { 'data-testid': 'cb-analyze-poems' }
            }) : null,
            btn({
                label: 'Save all', icon: 'save', size: 'sm', kind: 'primary',
                title: 'Save every page that has unsaved changes',
                disabled: roleWarning || reviewRendering || !unsaved,
                onclick: function () { doSaveAllScenes(); }, attrs: { 'data-testid': 'cb-save-all' }
            })
        ],
        refresh: { testid: 'cb-pages-refresh', disabled: reviewLoading, onclick: function () {
            guardDirty(function () { if (reviewBookObjectId) loadReviewBook(reviewBookObjectId); }, [CB_PAGES_DIRTY]);
        } }
    };
}

function pagesBody(ctx) {
    pagesCtx = ctx || null;
    if (ctx) editCtx = ctx;
    let body = reviewLoading
        ? m('div', { class: 'text-sm text-gray-500 dark:text-gray-400 py-12 text-center' }, 'Loading scenes...')
        : reviewError
            ? m('div', { class: 'text-sm text-red-500 py-12 text-center' }, 'Error: ' + reviewError)
            : reviewScenes.length === 0
                ? m('div', { class: 'text-center py-12' }, [
                    m('span', { class: 'material-symbols-outlined text-5xl text-gray-300 block mb-2' }, 'auto_stories'),
                    m('div', { class: 'text-sm text-gray-500 dark:text-gray-400' },
                        'No pages yet. Create a ChapBook from the ChapBooks library first.')
                ])
                : renderReviewBody();
    return m('div', { 'data-testid': 'cb-pages-section' }, [
        roleBanner(),
        m('p', { class: 'text-xs text-gray-400 dark:text-gray-500 mb-3' },
            'Pick a page from the list to edit it, then Save it — or use Save all (unsaved pages are flagged in the list). ' +
            'The Page tab shows it as Read does. Merge folds the next page in and flags its image outdated. Remove deletes a page permanently.'),
        body
    ]);
}

const cbPagesSection = {
    dirtyKeys: [CB_PAGES_DIRTY],
    init: function (ctx) {
        pagesCtx = ctx;
        enterSection(ctx);
        if (ctx.item) reviewSelectedOid = ctx.item;
    },
    select: function (ctx) {
        pagesCtx = ctx;
        editCtx = ctx;
        if (ctx.item) reviewSelectedOid = ctx.item;
    },
    remove: function () { pagesCtx = null; },
    status: function (ctx) {
        if (!editLoaded(ctx)) return null;
        let n = pagesNeedingRender(reviewScenes);
        return { kind: 'count', count: n, title: n + ' page' + (n !== 1 ? 's' : '') + ' with an outdated image, no prompt or no image' };
    },
    toolbar: function () { return pagesToolbar(); },
    body: function (ctx) { return pagesBody(ctx); }
};

// ── Edit › Render ─────────────────────────────────────────────────────

/** Edit › Render's Render: the Render Settings dialog's flow, inline. Unsaved pages / style are guarded first. */
async function runEditRender(bookObjectId) {
    if (reviewRendering || renderRunningFor || !bookObjectId) return false;
    return guardDirty(async function () {
        reviewRendering = true;
        renderRunningFor = bookObjectId;
        m.redraw();
        try {
            // P0-10d: persist the book-level image settings first (the server render reads the stored row); only a
            // failed save sends the sparse delta as a one-shot overlay.
            let synced = await syncBookSdConfigForRender(bookObjectId);
            let chatConfigName = (renderChatConfigRef && renderChatConfigRef.name)
                || (configChatConfigRef && configChatConfigRef.name)
                || await fetchDefaultChatConfigName();
            if (!chatConfigName) page.toast('warn', 'No chat config found — landscape prompts will use stored values');
            let result = await renderChapBookScenes(bookObjectId, chatConfigName, synced.sdConfig || {}, function (oid, url) {
                reviewSceneImageUrls[oid] = url;
            });
            toastRenderResult(result);
            // Reconcile the pages with what landed (images, stale flags); the guard above means no drafts are lost.
            if (reviewBookObjectId === bookObjectId) await loadReviewBook(bookObjectId);
        } catch (e) {
            page.toast('error', 'Render failed: ' + ((e && e.message) || ''));
        }
        renderRunningFor = null;
        reviewRendering = false;
        m.redraw();
    }, [CB_PAGES_DIRTY, CB_STYLE_DIRTY]);
}

function renderStateOf(s) {
    let p = renderProgress[s.objectId];
    if (reviewRendering && renderActivityBook === reviewBookObjectId) {
        if (p === 'generating') return { text: 'rendering', tone: 'purple' };
        if (p === 'error') return { text: 'failed', tone: 'red' };
        if (p === 'pinned') return { text: 'left pinned', tone: 'gray' };
        if (p === 'done') return { text: 'done', tone: 'green' };
    }
    if (s.imageStale && s.imageObjectId) return { text: 'image outdated', tone: 'amber' };
    if (isSceneUnprompted(s)) return { text: 'needs prompt', tone: 'amber' };
    if (!s.imageObjectId) return { text: 'no image', tone: 'amber' };
    return { text: s.pinned ? 'rendered · pinned' : 'rendered', tone: 'green' };
}

const cbRenderSection = {
    init: function (ctx) {
        enterSection(ctx);
        if (!renderChatConfigRef && configChatConfigRef && configChatConfigRef.name) renderChatConfigRef = Object.assign({}, configChatConfigRef);
        ensureRenderChatConfigDefault();
    },
    select: function (ctx) { editCtx = ctx; },
    status: function (ctx) {
        if (!editLoaded(ctx)) return null;
        let n = pagesNeedingRender(reviewScenes);
        return { kind: 'count', count: n, title: n + ' page' + (n !== 1 ? 's' : '') + ' to render' };
    },
    toolbar: function (ctx) {
        let withImage = reviewScenes.filter(function (s) { return !!s.imageObjectId; }).length;
        return {
            title: 'Render',
            meta: [metaText(withImage + ' of ' + reviewScenes.length + ' have images')],
            actions: [m('button', {
                'data-testid': 'cb-render-start',
                class: 'px-3 py-1 rounded bg-orange-600 text-white text-sm hover:bg-orange-700 disabled:opacity-50 flex items-center gap-1',
                disabled: reviewRendering || roleWarning || !reviewScenes.length,
                title: 'Render every page (pinned pages are left as they are)',
                onclick: function () { runEditRender(ctx.bookObjectId); }
            }, [
                m('span', { class: 'material-symbols-outlined', style: 'font-size:16px;vertical-align:middle' }, reviewRendering ? 'hourglass_empty' : 'image'),
                reviewRendering ? (' ' + renderProgressLabel()) : ' Render'
            ])]
        };
    },
    body: function (ctx) {
        editCtx = ctx;
        let block = stateBlock({ loading: reviewLoading && !reviewScenes.length, error: reviewError ? 'Error: ' + reviewError : null, loadingText: 'Loading scenes...' });
        if (block) return block;
        return m('div', { class: 'max-w-4xl space-y-4', 'data-testid': 'cb-render-section' }, [
            roleBanner(),
            m('p', { class: 'text-xs text-gray-500' }, 'The chat config drives LLM landscape-prompt generation. Render saves the image settings to the book first.'),
            m('div', { class: 'max-w-md' }, renderChatConfigControl({
                stacked: true, testid: 'cb-render-chatconfig', ref: renderChatConfigRef, resolving: _renderChatConfigResolving,
                onPick: function (ref) { renderChatConfigRef = ref; m.redraw(); }
            })),
            m('div', [
                m('h3', { class: 'text-sm font-semibold mb-2' }, 'Image settings'),
                (renderSdConfigInst && renderSdConfigBookId === ctx.bookObjectId)
                    ? [
                        m(SdConfigPanel, { inst: renderSdConfigInst, models: renderSdModelList, loras: renderSdLoraList, onChange: function () { m.redraw(); } }),
                        m('div', { class: 'flex justify-end mt-2' }, m('button', {
                            'data-testid': 'cb-render-save-book-sd',
                            class: BTN,
                            disabled: roleWarning || computeBookSdDelta(renderSdConfigInst, renderSdConfigStored) == null,
                            onclick: function () {
                                saveBookSdConfig(ctx.bookObjectId).catch(function (e) {
                                    page.toast('error', 'Failed to save book image settings: ' + (e.message || ''));
                                });
                            }
                        }, 'Save image settings'))
                    ]
                    : renderSdConfigPlaceholder(ctx.bookObjectId, 'text-sm')
            ]),
            m('div', [
                m('h3', { class: 'text-sm font-semibold mb-2' }, 'Pages'),
                m('table', { class: 'w-full text-sm', 'data-testid': 'cb-render-table' }, [
                    m('thead', m('tr', { class: 'text-left text-xs text-gray-500' }, [m('th', { class: 'py-1' }, '#'), m('th', 'Page'), m('th', 'State'), m('th', '')])),
                    m('tbody', reviewScenes.map(function (s, i) {
                        let state = renderStateOf(s);
                        return m('tr', { key: s.objectId || i, 'data-testid': 'cb-render-row', 'data-scene-oid': s.objectId || '', class: 'border-t border-gray-100 dark:border-gray-800' }, [
                            m('td', { class: 'py-1 pr-2 text-gray-500' }, String(i + 1)),
                            m('td', { class: 'truncate max-w-xs' }, s.title || ('Page ' + (i + 1))),
                            m('td', chip(state.text, state.tone)),
                            m('td', { class: 'text-right' }, m('a', {
                                href: '#!' + editLink('cb', ctx.bookObjectId, { type: 'page', id: s.objectId }),
                                class: 'text-xs underline',
                                onclick: function (e) { e.preventDefault(); ctx.go('pages', s.objectId); }
                            }, 'Open'))
                        ]);
                    }))
                ])
            ]),
            m('p', { class: 'text-xs text-gray-500' }, 'Each page\'s progress is in the activity panel at the bottom; it stays there while you work in other sections.')
        ]);
    }
};

/** The workspace header (bookWorkspace cfg.header): the title, and Edit → Read keeping the place (§4.3). */
function cbWorkspaceHeader(ctx) {
    ensureEditBook(ctx.bookObjectId);
    return {
        title: (reviewBook && (reviewBook.name || reviewBook.slug)) || 'ChapBook',
        onMode: function (mode) {
            if (mode !== 'read') return;
            let focus = ctx.section === 'pages' ? (ctx.item || reviewSelectedOid) : readerLastOid;
            guardDirty(function () { readerFocusOid = focus || null; m.route.set(readRoute('cb', ctx.bookObjectId)); });
        }
    };
}

/** bookWorkspace onEnter: load the book (and with it every rail status). */
function cbWorkspaceEnter(ctx) {
    registerEditGuards();
    ensureEditBook(ctx.bookObjectId);
}

/** D6 waits for the book before choosing a section (bookWorkspace gives up after 4 s). */
function cbStatusesReady(ctx) {
    return !!ctx && reviewBookObjectId === ctx.bookObjectId && !reviewLoading && (reviewBook != null || reviewError != null || reviewScenes.length > 0);
}

// ── The standalone Pages view (the pre-workspace ChapBookReview, kept for the unit tests and as the Pages
// section rendered outside the workspace): the Edit header, the Pages toolbar and the Pages body. No route mounts
// it any more — /chap-book/review/:id redirects into Edit › Pages.
const ChapBookReview = {
    oninit: function (vnode) { resetEditBook((vnode && vnode.attrs && vnode.attrs.bookObjectId) || null); },
    view: function () {
        let title = (reviewBook && (reviewBook.name || reviewBook.slug)) || 'ChapBook';
        return m('div', { class: 'p-4 max-w-6xl mx-auto', 'data-testid': 'cb-pages-standalone' }, [
            bookHeader({ kind: 'cb', mode: 'edit', bookObjectId: reviewBookObjectId, title: title }),
            pageHeader(Object.assign({ bar: true }, pagesToolbar(), { back: null })),
            pagesBody(null)
        ]);
    }
};

// ── ChapBookFeature — top-level route component ───────────────────────

const ChapBookFeature = {
    view: function () {
        return m(PoemLibrary);
    }
};

// ── Routes ────────────────────────────────────────────────────────────
// The feature's table is features/chapBookWorkspace.js (it adds Edit and the /review redirect); these two are the
// library and Read, which it lists by name.

const ChapBookReaderView = { view: function () { return ChapBookReader.view(); } };

export const routes = {
    '/chap-book': {
        view: function () {
            return layout(pageLayout(m(ChapBookFeature)));
        }
    },
    '/chap-book/read/:bookObjectId': {
        oninit: function (vnode) { initReader(vnode.attrs.bookObjectId); },
        // Same route, another book: Mithril reuses the instance, so pick up the change here.
        onupdate: function (vnode) {
            let id = vnode.attrs.bookObjectId;
            if (id && id !== readerBookObjectId) initReader(id);
        },
        view: function () {
            // §8.1 (as PB1's /picture-book/:id): ReaderShell renders its own fullscreen overlay; when active, skip the
            // layout chrome so the overlay covers it (reads the shell-mutated cbReader.fullscreen).
            if (cbReader.fullscreen) return m(ChapBookReaderView);
            return layout(pageLayout(m(ChapBookReaderView)));
        }
    }
};

export { renderChapBookPage, chapExportPageHtml, ChapBookFeature, ChapBookReader, ChapBookReview, PoemLibrary, ChapBookConfig, openRenderConfigDialog, renderRenderDialog, lacksUserRole, persistReaderPoemIds, loadPersistedReaderPoemIds, renderScenesSerially, renderChapBookScene, renderChapBookScenes, renderResultMessage, renderResultLevel, sceneLlmSignal, isSceneUnprompted, doDeleteBook, createChapBook, startCreateChapBook, createChapBookBody, renderChapBookBgActivity, reattachCreateChapBook, analyzePoem, fetchAllPoemPages, buildBookPatchBody, regenerateScenePrompt, analyzeScene, putSceneLandscapePrompt, promptWriteOutcome, effectiveChatConfigName, computeBookSdDelta, getBookSettings, putBookSettings, saveBookSdConfig, syncBookSdConfigForRender, ensureRenderSdConfig, isChapBookPinnedRefusal, coerceSceneRenderResult, v3JobOutcome, mergeSceneOverlay, renderPageWithPinConfirm, applyPageRenderResult, loadSceneRenderFields, pageLocationLabel, loadSceneOverrides, doSetSceneLocation };
// Edit mode (§8.2): the SectionAdapters and the workspace hooks features/chapBookWorkspace.js wires up.
export { cbBookSection, cbStyleSection, cbPagesSection, cbRenderSection, cbWorkspaceHeader, cbWorkspaceEnter, cbStatusesReady, pagesNeedingRender, renderStages, createdBookRoute, readerEditRoute, readerCurrentPageOid, saveBookStyle, bookStyleChangedKeys, runEditRender };
// Exported for Vitest (P3-7): seed the review view's module state without mounting the route.
export function __setReviewStateForTest(patch) {
    patch = patch || {};
    if ('reviewBookObjectId' in patch) reviewBookObjectId = patch.reviewBookObjectId;
    if ('reviewGroupId' in patch) reviewGroupId = patch.reviewGroupId;
    if ('reviewScenes' in patch) reviewScenes = patch.reviewScenes;
    // P10-C 4: the master/detail selection (null = let the view seat it on page 1).
    if ('reviewSelectedOid' in patch) reviewSelectedOid = patch.reviewSelectedOid || null;
    if ('roleWarning' in patch) roleWarning = patch.roleWarning;
    // P9-8: the review export's inputs.
    if ('reviewBook' in patch) reviewBook = patch.reviewBook;
    if ('reviewCovers' in patch) reviewCovers = patch.reviewCovers || null;
    if ('reviewSceneImageUrls' in patch) reviewSceneImageUrls = patch.reviewSceneImageUrls || {};
    if ('reviewExporting' in patch) reviewExporting = !!patch.reviewExporting;
    // 266 j: the once-per-load marker for the landscape-prompt toast.
    if ('placeholderToastedFor' in patch) placeholderToastedFor = patch.placeholderToastedFor || null;
}
// Exported for Vitest (P9-8, 240 d): seed the session's chat-config refs and the books it knows, so
// chapBookCarriedChatConfig can be exercised without mounting any route.
export function __setChatConfigStateForTest(patch) {
    patch = patch || {};
    if ('configChatConfigRef' in patch) configChatConfigRef = patch.configChatConfigRef;
    if ('renderChatConfigRef' in patch) renderChatConfigRef = patch.renderChatConfigRef;
    if ('createChatConfigRef' in patch) createChatConfigRef = patch.createChatConfigRef;
    if ('readerBookObjectId' in patch) readerBookObjectId = patch.readerBookObjectId;
    if ('reviewBookObjectId' in patch) reviewBookObjectId = patch.reviewBookObjectId;
    if ('myBooks' in patch) myBooks = Array.isArray(patch.myBooks) ? patch.myBooks : [];
}
export { chapBookCarriedChatConfig, effectiveChatConfigRef, exportReviewBook as __exportReviewBookForTest, reviewCoverImageUrl as __reviewCoverImageUrlForTest };
// Exported for Vitest (P10-C 1): the per-page re-render's override decision and the handler it drives.
export { rerenderPromptOverride, doRerenderScene as __doRerenderSceneForTest, isScenePlaceholderPrompt, placeholderPromptSummary, refreshScenePrompt };
// Exported for Vitest (2026-11-10): the override badge's summary line.
export { overrideSummary };
// Exported for Vitest (P10-C 4): the review's master/detail selection.
export { selectReviewPage, selectedReviewIndex, ensureReviewSelection, renderReviewPageList as __renderReviewPageListForTest, doSplitScene as __doSplitSceneForTest };
// Exported for Vitest (P10-D 5, 266 j): the review load itself (the reload path after split / merge / remove).
export { loadReviewBook as __loadReviewBookForTest };
export { ensureEditBook as __ensureEditBookForTest };
export function __reviewPageCountForTest() { return reviewScenes.length; }
// Exported for Vitest (U4): the edit state the Style / Pages sections read.
export function __editStateForTest() {
    return { reviewBookObjectId, reviewScenes, reviewSelectedOid, bookStyle, bookStyleSaved, bookStyleSaving, editNeedsReload, readerFocusOid, pagesCtx, configChatConfigRef, reviewRendering, renderRunningFor };
}
export function __setEditStateForTest(patch) {
    patch = patch || {};
    if ('bookStyle' in patch) bookStyle = Object.assign({}, patch.bookStyle);
    if ('bookStyleSaved' in patch) bookStyleSaved = Object.assign({}, patch.bookStyleSaved);
    if ('editNeedsReload' in patch) editNeedsReload = !!patch.editNeedsReload;
    if ('renderRunningFor' in patch) renderRunningFor = patch.renderRunningFor || null;
    if ('reviewLoading' in patch) reviewLoading = !!patch.reviewLoading;
    if ('reviewError' in patch) reviewError = patch.reviewError || null;
    if ('pagesCtx' in patch) pagesCtx = patch.pagesCtx || null;
    if ('editCtx' in patch) editCtx = patch.editCtx || null;
    if ('readerFocusOid' in patch) readerFocusOid = patch.readerFocusOid || null;
}
// Exported for Vitest (U4): the create flow's inputs, and the create itself.
export function __setCreateStateForTest(patch) {
    patch = patch || {};
    if ('selectedIds' in patch) selectedIds = new Set(patch.selectedIds || []);
    if ('createSlug' in patch) createSlug = patch.createSlug;
    if ('createTitle' in patch) createTitle = patch.createTitle;
    if ('createMaxLines' in patch) createMaxLines = patch.createMaxLines;
    if ('createChatConfigRef' in patch) createChatConfigRef = patch.createChatConfigRef || null;
    if ('configChatConfigRef' in patch) configChatConfigRef = patch.configChatConfigRef || null;
    if ('renderSdConfigInst' in patch) renderSdConfigInst = patch.renderSdConfigInst || null;
    if ('renderSdConfigBookId' in patch) renderSdConfigBookId = patch.renderSdConfigBookId;
    if ('creating' in patch) creating = !!patch.creating;
}
export { doCreateChapBook as __doCreateChapBookForTest };
// Exported for Vitest (P9-4): seed the reader's module state and render its cover slot without mounting the route.
export function __setReaderStateForTest(patch) {
    patch = patch || {};
    if ('readerBook' in patch) readerBook = patch.readerBook;
    if ('readerPages' in patch) readerPages = Array.isArray(patch.readerPages) ? patch.readerPages : [];
    if ('readerCovers' in patch) readerCovers = patch.readerCovers || null;
    if ('readerBookObjectId' in patch) readerBookObjectId = patch.readerBookObjectId || null;
    if ('currentPage' in patch) cbReader.currentPage = patch.currentPage | 0;
    if ('fullscreen' in patch) cbReader.fullscreen = !!patch.fullscreen;
    if ('readerLoading' in patch) readerLoading = !!patch.readerLoading;
}
export { renderReaderCover as __renderReaderCoverForTest, readerCoverImageUrl as __readerCoverImageUrlForTest, renderReaderSeriesArt as __renderReaderSeriesArtForTest, readerFront as __readerFrontForTest };
export default ChapBookFeature;
