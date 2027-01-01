import m from 'mithril';
import { am7model } from '../core/model.js';
import { am7client } from '../core/am7client.js';
import { page } from '../core/pageClient.js';
import { Dialog } from '../components/dialogCore.js';
import { renderChatConfigControl, resolveDefaultChatConfig } from '../components/pbChatConfig.js';
import { vectorizeObject, CHUNK_TYPES } from './vectorize.js';
import { buildPageIndex, stopPageIndex, activeBuild } from './pageIndex.js';
import { pollJob, cancelJob } from './sceneExtractor.js';
import { STEP_ORDER, STEP_LABELS, enqueueRun, cancelQueued, restoreRuns, saveRuns, itemLabel } from './indexRuns.js';
import { retryWhileBusy, BUSY, STOPPED } from './jobBusy.js';
import { contentOps, invalidateStatus } from '../components/contentIndexStatus.js';

/**
 * Embeddings, Summary & PageIndex — one dialog for the three content-indexing operations (2026-12-28).
 *
 * Replaces three separate entry points: the "Rebuild Embeddings" options dialog (vectorize.js), the
 * PageIndex build confirmation (pageIndex.js) and the summarizer that ran only on chat attach
 * (ChatService.autoSummarize). Opened from an object page (one document) or a list page (the selected
 * rows, or every row on the page when none is selected). Any subset of the three steps runs, per object,
 * in a fixed order:
 *
 *   1. Embeddings  GET  /rest/vector/vectorize/{type}/{objectId}/{chunkType}/{chunkSize}  (replaces the store)
 *   2. Summary     POST /rest/vector/summarize/document/{type}/{objectId}?async=true      -> 202 {jobId}
 *                  The chat-attach summarizer: library "summary" template + contentAnalysis params, with the
 *                  connection/model of the picked chat config (library contentAnalysis by default). It
 *                  REUSES the vector store (step 1 is the only thing that rebuilds it), and a stopped or
 *                  failed run keeps the previous summary.
 *   3. PageIndex   GET  /rest/pageIndex/build/{type}/{objectId}?async=true               -> 202 {jobId}
 *
 * Embeddings go first because a store rebuild drops the summary chunk the summarizer appends to it; the
 * summary step then re-adds a current one. Stop cancels the running job (summary / PageIndex) and skips
 * every remaining step; an embeddings call in flight cannot be interrupted and is allowed to finish.
 *
 * Run closes the dialog and hands the run to indexRuns.js, which shows it in a non-modal dock on every page
 * and in the LLM Debug monitor — a long summary or PageIndex build must not block the UI behind a modal.
 */

// The run itself is shown off the modal (indexRuns.js: a page dock + the LLM Debug monitor); Run closes the dialog.
export { STEP_ORDER, STEP_LABELS };

const SUMMARY_JOB_DEADLINE_MS = 3 * 60 * 60 * 1000;
const SUMMARY_PHASES = {
    pending: 'starting',
    vectorize: 'embedding document',
    map: 'summarizing chunks',
    reduce: 'combining summaries',
    'vectorize-summary': 'embedding summary',
    complete: 'saving'
};
const PAGE_INDEX_PHASES = {
    extract: 'extracting text',
    toc: 'building outline',
    summarize: 'summarizing sections',
    embed: 'embedding nodes',
    persist: 'saving'
};

// contentOps (which of the three operations a model supports) lives in components/contentIndexStatus.js, so the
// list decorator can use it without importing this module's dialog dependencies; re-exported here.
export { contentOps };

/** The ordered steps to run, given what the model supports and what was checked. Pure. */
export function planSteps(ops, selected) {
    return STEP_ORDER.filter(function (s) { return ops && ops[s] && selected && selected[s]; });
}

/** Request body for the summary endpoint. Omits chatConfigName with no pick (server default applies). Pure. */
// The chunk fields shape the embeddings (vector store). The summary only uses them when it has to build a missing
// store; its map pieces are sized from the chosen chat config context window (num_ctx), not from these.
const CHUNK_HINT = "How the document is split for embeddings. The summary sizes its own pieces from the chat config context window (num_ctx).";

export function summaryRequestBody(chatRef, chunkType, chunkSize) {
    let body = { chunkType: (chunkType || 'WORD').toUpperCase(), chunkSize: parseInt(chunkSize, 10) || 500 };
    if (chatRef && typeof chatRef.name === 'string' && chatRef.name.trim()) body.chatConfigName = chatRef.name.trim();
    return body;
}

/** One-line progress text for a running job payload. Pure. */
export function describeJob(step, job) {
    if (!job) return 'starting…';
    let phases = step === 'pageIndex' ? PAGE_INDEX_PHASES : SUMMARY_PHASES;
    let label = phases[job.phase] || job.phase || 'starting';
    let count = (job.total > 0) ? ' ' + Math.min(job.current, job.total) + '/' + job.total : '';
    return label + count + (job.cancelled ? ' (stopping…)' : '');
}

function parseJobResult(job) {
    let r = job && job.result;
    if (typeof r === 'string') { try { r = JSON.parse(r); } catch (e) { r = null; } }
    return r || {};
}

/** One submit attempt: a jobId, {syncResult} when the server ran it synchronously, or BUSY on 429 (job cap full). */
async function startSummaryOnce(type, objectId, body) {
    let resp = await fetch(am7client.base() + '/vector/summarize/document/' + type + '/' + objectId + '?async=true', {
        method: 'POST',
        headers: { 'Accept': 'application/json', 'Content-Type': 'application/json' },
        credentials: 'include',
        body: JSON.stringify(body)
    });
    let rb = null;
    try { rb = await resp.json(); } catch (e) { rb = null; }
    if ((resp.status === 202 || resp.status === 409) && rb && rb.jobId) return rb.jobId;
    if (resp.status === 429) return BUSY;
    if (resp.status === 200 && rb) return { syncResult: rb.summarized === true };
    throw new Error((rb && (rb.error || rb.message)) || ('Summary request failed: ' + resp.status));
}

/** Start an async summary job, waiting while the server's per-user job cap is full. */
function startSummary(type, objectId, body, hooks) {
    return retryWhileBusy(function () { return startSummaryOnce(type, objectId, body); }, hooks);
}

/**
 * Summarize one document and wait for the result.
 * @returns {Promise<{ok: boolean, cancelled: boolean, error: (string|null)}>}
 */
export async function summarizeDocument(type, objectId, body, hooks) {
    let h = hooks || {};
    let jobId = await startSummary(type, objectId, body, h);
    if (jobId === STOPPED) return { ok: false, cancelled: true, error: null };
    if (jobId && typeof jobId === 'object') return { ok: jobId.syncResult, cancelled: false, error: jobId.syncResult ? null : 'No summary produced' };
    if (h.onJob) h.onJob(jobId);
    let job = await pollJob(jobId, { onProgress: h.onProgress, deadlineMs: SUMMARY_JOB_DEADLINE_MS });
    let res = parseJobResult(job);
    if (job.status === 'cancelled' || res.cancelled) return { ok: false, cancelled: true, error: null };
    if (job.status === 'failed') return { ok: false, cancelled: false, error: job.error || 'Summary failed' };
    return { ok: res.summarized === true, cancelled: false, error: res.summarized === true ? null : 'No summary produced' };
}

// ---- run execution (module level: a run restored after a page reload has no dialog) -------------------------

/** A new run record. options: {chunkType, chunkSize, chatRef: {name} | null} — all JSON-safe, so it survives a reload. */
export function newRun(items, steps, options) {
    let rec = {
        title: items.length === 1 ? itemLabel(items[0]) : items.length + ' objects',
        items: items,
        steps: steps,
        status: {},    // objectId -> {step: 'pending'|'running'|'done'|'failed'|'stopped'|'skipped'|'n/a'}
        errors: {},    // objectId -> [messages]
        current: null, // {item, step, jobId, text}
        stopRequested: false,
        options: options
    };
    items.forEach(function (it) {
        let ops = contentOps(it.type);
        rec.status[it.objectId] = {};
        steps.forEach(function (s) { rec.status[it.objectId][s] = ops[s] ? 'pending' : 'n/a'; });
    });
    return rec;
}

/** Re-add the non-serializable part of a run (its Stop handler). */
export function attachRun(rec) {
    rec.stop = function () { return stopRun(rec); };
    return rec;
}

/** Stop a run: a queued one is dropped untouched; a running one cancels its server job and skips what is left. */
export async function stopRun(rec) {
    if (!rec || rec.stopRequested) return;
    if (cancelQueued(rec)) {
        Object.keys(rec.status).forEach(function (oid) {
            Object.keys(rec.status[oid]).forEach(function (s) { if (rec.status[oid][s] === 'pending') rec.status[oid][s] = 'skipped'; });
        });
        saveRuns();
        page.toast('warn', 'Removed ' + rec.title + ' from the indexing queue');
        if (rec.onSettle) rec.onSettle({ results: rec.status, errors: rec.errors, stopped: true });
        return;
    }
    if (rec.phase !== 'running') return;
    rec.stopRequested = true;
    saveRuns();
    m.redraw();
    let c = rec.current;
    if (!c) return;
    try {
        if (c.step === 'summary' && c.jobId) await cancelJob(c.jobId);
        else if (c.step === 'pageIndex') {
            if (c.jobId && !activeBuild(c.item.type, c.item.objectId)) await cancelJob(c.jobId);
            else await stopPageIndex(c.item.type, c.item.objectId);
        }
    } catch (e) {
        console.warn('[contentIndex] stop failed:', e);
    }
}

function busyHooks(rec) {
    return {
        isStopped: function () { return !!rec.stopRequested; },
        onBusy: function () {
            if (rec.current) rec.current.text = 'waiting for a free job slot (server limit reached)…';
            m.redraw();
        }
    };
}

/** Finish waiting on a job that was already submitted before a reload. */
async function reattachJob(step, jobId, current) {
    let job = await pollJob(jobId, {
        deadlineMs: SUMMARY_JOB_DEADLINE_MS,
        onProgress: function (j) { current.text = describeJob(step, j); m.redraw(); }
    });
    let res = parseJobResult(job);
    let cancelled = job.status === 'cancelled' || res.cancelled === true;
    if (cancelled) return { ok: false, cancelled: true, error: null };
    if (job.status === 'failed') return { ok: false, cancelled: false, error: job.error || (STEP_LABELS[step] + ' failed') };
    let ok = step === 'summary' ? res.summarized === true : res.built === true;
    return { ok: ok, cancelled: false, error: ok ? null : (step === 'summary' ? 'No summary produced' : 'no content extracted') };
}

async function runStep(rec, it, step, resumeJobId) {
    let current = rec.current;
    let o = rec.options || {};
    let chunkSize = parseInt(o.chunkSize, 10) || 500;
    if (resumeJobId && (step === 'summary' || step === 'pageIndex')) {
        current.text = 'reattaching after page reload…';
        m.redraw();
        return reattachJob(step, resumeJobId, current);
    }
    if (step === 'embeddings') {
        current.text = 'chunking and embedding…';
        m.redraw();
        let ok = await vectorizeObject(it.type, it.objectId, o.chunkType || 'WORD', chunkSize);
        return ok ? { ok: true } : { ok: false, error: 'no chunks created (no text content, or not permitted)' };
    }
    if (step === 'summary') {
        let hooks = busyHooks(rec);
        hooks.onJob = function (jobId) {
            current.jobId = jobId;
            saveRuns();
            // Stop pressed between submit and the first poll: cancel now.
            if (rec.stopRequested) cancelJob(jobId);
        };
        hooks.onProgress = function (job) { current.text = describeJob('summary', job); m.redraw(); };
        return summarizeDocument(it.type, it.objectId, summaryRequestBody(o.chatRef, o.chunkType, chunkSize), hooks);
    }
    if (step === 'pageIndex') {
        if (activeBuild(it.type, it.objectId)) current.text = 'reattaching to the running build…';
        let r = await buildPageIndex(it.type, it.objectId, function (job) {
            current.text = describeJob('pageIndex', job);
            let a = activeBuild(it.type, it.objectId);
            if (a && a.jobId && current.jobId !== a.jobId) { current.jobId = a.jobId; saveRuns(); }
            if (rec.stopRequested && !job.cancelled) stopPageIndex(it.type, it.objectId);
            m.redraw();
        }, busyHooks(rec));
        return { ok: r.built, cancelled: r.cancelled, error: r.error || (r.built || r.cancelled ? null : 'no content extracted') };
    }
    return { ok: false, error: 'unknown step' };
}

/**
 * The queue worker: every pending step of every item, in order. A run restored after a reload resumes here —
 * 'done' / 'failed' / 'n/a' steps are left as they were, a step that was mid-job reattaches to that job by its saved
 * jobId, and an embeddings call cut off by the reload is reported rather than re-run (the server may have finished
 * it, and a second vectorize of the same object would race the first).
 */
export async function executeRun(rec) {
    let counts = { done: 0, failed: 0 };
    let resumeAt = rec.current; // set only on a restored run
    rec.current = null;
    for (let i = 0; i < rec.items.length; i++) {
        let it = rec.items[i];
        let steps = planSteps(contentOps(it.type), arrayToSet(rec.steps));
        for (let j = 0; j < steps.length; j++) {
            let step = steps[j];
            let st = rec.status[it.objectId] = rec.status[it.objectId] || {};
            if (st[step] !== 'pending' && st[step] !== 'running') continue;
            if (rec.stopRequested) { st[step] = 'skipped'; continue; }
            let resumeJobId = null;
            if (st[step] === 'running') {
                let wasCur = resumeAt && resumeAt.item && resumeAt.item.objectId === it.objectId && resumeAt.step === step;
                resumeJobId = wasCur ? resumeAt.jobId : null;
                // No saved jobId for a summary / PageIndex (reload between submit and the jobId coming back): submit
                // again — the server answers 409 with the running job's id and the step attaches to it.
                if (step === 'embeddings') {
                    st[step] = 'failed';
                    counts.failed++;
                    (rec.errors[it.objectId] = rec.errors[it.objectId] || []).push(
                        STEP_LABELS[step] + ': interrupted by a page reload; the server may have finished it — re-run to be sure');
                    saveRuns();
                    continue;
                }
            }
            rec.current = { item: it, step: step, jobId: resumeJobId, text: 'starting…' };
            st[step] = 'running';
            saveRuns();
            m.redraw();
            let r;
            try {
                r = await runStep(rec, it, step, resumeJobId);
            } catch (e) {
                r = { ok: false, error: (e && e.message) || String(e) };
            }
            if (r.cancelled) st[step] = 'stopped';
            else if (r.ok) { st[step] = 'done'; counts.done++; }
            else {
                st[step] = 'failed';
                counts.failed++;
                (rec.errors[it.objectId] = rec.errors[it.objectId] || []).push(STEP_LABELS[step] + ': ' + (r.error || 'failed'));
            }
            rec.current = null;
            saveRuns();
            // A finished, failed or stopped step can all change what exists (a stopped PageIndex keeps the old one,
            // a failed summary may leave a placeholder) — refetch rather than guess.
            invalidateStatus(it.type, it.objectId);
            m.redraw();
        }
    }
    if (rec.stopRequested) page.toast('warn', 'Indexing stopped for ' + rec.title + ' — ' + counts.done + ' step(s) completed');
    else if (counts.failed) page.toast('error', 'Indexing ' + rec.title + ': ' + counts.done + ' step(s) done, ' + counts.failed + ' failed');
    else page.toast('success', 'Indexing complete for ' + rec.title);
    if (rec.onSettle) rec.onSettle({ results: rec.status, errors: rec.errors, stopped: rec.stopRequested });
}

function arrayToSet(list) {
    let o = {};
    (list || []).forEach(function (s) { o[s] = true; });
    return o;
}

/**
 * Open the dialog.
 * @param {Array<{type: string, objectId: string, name: string}>} items
 * @param {Object} [opts]
 * @param {Object} [opts.preselect] e.g. {pageIndex: true}; default: embeddings only
 * @param {string} [opts.scopeNote] text describing where the items came from (list page)
 * @returns {Promise<Object|null>} null when closed without running; otherwise, once the run ends,
 *          {results: {objectId: {step: status}}, stopped}
 */
export function openContentIndexDialog(items, opts) {
    let o = opts || {};
    items = (items || []).filter(function (it) { return it && it.objectId && it.type; });
    if (!items.length) {
        page.toast('warn', 'Nothing to index');
        return Promise.resolve(null);
    }
    // Steps are offered when at least one item's model supports them; per item, unsupported steps are skipped.
    let union = { embeddings: false, summary: false, pageIndex: false };
    items.forEach(function (it) {
        let ops = contentOps(it.type);
        STEP_ORDER.forEach(function (s) { union[s] = union[s] || ops[s]; });
    });
    let pre = o.preselect || { embeddings: true };
    let selected = {};
    STEP_ORDER.forEach(function (s) { selected[s] = !!(union[s] && pre[s]); });

    let chunkType = 'WORD';
    let chunkSize = '500';
    let chatRef = null;
    let resolvingChat = true;
    resolveDefaultChatConfig().then(function (r) {
        if (!chatRef) chatRef = r;
        resolvingChat = false;
        m.redraw();
    });

    let phase = 'setup'; // setup | started (the run then lives in indexRuns.js, not in this dialog)
    let resolveRun;
    let settled = false;
    let runPromise = new Promise(function (r) { resolveRun = r; });
    function settle(v) { if (!settled) { settled = true; resolveRun(v); } }

    function anySelected() { return STEP_ORDER.some(function (s) { return selected[s]; }); }

    function run() {
        if (!anySelected() || phase !== 'setup') return;
        phase = 'started';
        let rec = newRun(items, STEP_ORDER.filter(function (s) { return selected[s]; }), {
            chunkType: chunkType,
            chunkSize: chunkSize,
            chatRef: (chatRef && chatRef.name) ? { name: chatRef.name } : null
        });
        rec.onSettle = settle;
        attachRun(rec);
        // Hand off: the run joins the one indexing queue (behind any run already going) and the dock shows it.
        enqueueRun(rec, executeRun);
        Dialog.close();
        m.redraw();
    }

    // ---- view ---------------------------------------------------------

    /**
     * One step's on/off switch — the shared design-system .toggle-field/.toggle-knob (as core/view.js,
     * featureConfig.js and appPanel.js render them), with role="switch" + aria-checked. Always rendered so the
     * row never reflows: a step none of the items support is shown disabled, as is every switch once running.
     */
    function toggle(step) {
        let on = !!selected[step];
        let disabled = !union[step] || phase !== 'setup';
        return m('div', { class: 'flex items-center gap-2' + (disabled ? ' opacity-60' : '') }, [
            m('button', {
                type: 'button',
                role: 'switch',
                class: 'toggle-field mt-0' + (on ? ' active' : '') + (disabled ? ' cursor-not-allowed' : ''),
                'data-testid': 'content-index-' + step,
                'aria-checked': on ? 'true' : 'false',
                'aria-label': STEP_LABELS[step],
                disabled: disabled,
                onclick: function () { if (!disabled) selected[step] = !selected[step]; }
            }, m('span', { class: 'toggle-knob' })),
            m('span', { class: 'text-sm font-medium text-gray-700 dark:text-gray-200' }, STEP_LABELS[step])
        ]);
    }

    function renderContent() {
        // Chunk options apply to embeddings and summary; the chat config to the summary only. Both stay visible
        // and are disabled rather than hidden, so the dialog keeps one size.
        let chunkOff = phase !== 'setup' || !(selected.embeddings || selected.summary);
        let chatOff = phase !== 'setup' || !selected.summary;
        let names = items.slice(0, 3).map(itemLabel).join(', ') + (items.length > 3 ? ' and ' + (items.length - 3) + ' more' : '');
        return m('div', { class: 'p-4 space-y-4', 'data-testid': 'content-index-dialog' }, [
            m('div', { class: 'text-sm text-gray-600 dark:text-gray-300' }, [
                m('span', { class: 'font-medium' }, items.length === 1 ? names : items.length + ' objects: '),
                items.length === 1 ? null : names,
                o.scopeNote ? m('span', { class: 'block text-xs text-gray-400' }, o.scopeNote) : null
            ]),
            m('div', { class: 'flex flex-wrap items-center gap-6', 'data-testid': 'content-index-steps' },
                STEP_ORDER.map(toggle)),
            m('div', { class: 'grid grid-cols-2 gap-3' + (chunkOff ? ' opacity-60' : '') }, [
                m('div', [
                    m('label', { class: 'field-label', title: CHUNK_HINT }, 'Embedding Chunk Type'),
                    m('select', {
                        class: 'select-field-full h-11',
                        'data-testid': 'content-index-chunktype',
                        value: chunkType,
                        disabled: chunkOff,
                        onchange: function (e) { chunkType = e.target.value; }
                    }, CHUNK_TYPES.map(function (v) { return m('option', { value: v }, v); }))
                ]),
                m('div', [
                    m('label', { class: 'field-label', title: CHUNK_HINT }, 'Embedding Chunk Size'),
                    m('input', {
                        // text-field-full shares text-field-form (margin, padding, text size) with the Chunk Type
                        // select's select-field-full, so the two sit level (text-field-compact did not); h-11 on both evens the
                        // 1px height difference between a native select and a number input.
                        class: 'text-field-full h-11',
                        type: 'number',
                        'data-testid': 'content-index-chunksize',
                        value: chunkSize,
                        disabled: chunkOff,
                        oninput: function (e) { chunkSize = e.target.value; }
                    })
                ])
            ]),
            renderChatConfigControl({
                testid: 'content-index-chatconfig',
                ref: chatRef,
                resolving: resolvingChat,
                stacked: true,
                disabled: chatOff,
                title: 'Connection and model for the summary (the library summary template and analysis settings apply)',
                onPick: function (ref) { chatRef = ref; m.redraw(); }
            }),
            m('p', { class: 'text-xs text-gray-400', 'data-testid': 'content-index-background-note' },
                'Run closes this dialog; progress and Stop stay in the corner of the page and in App > LLM Debug.')
        ]);
    }

    function actions() {
        if (phase === 'setup') {
            return [
                { label: 'Cancel', icon: 'cancel', onclick: function () { Dialog.close(); } },
                {
                    label: 'Run', icon: 'play_arrow', primary: true,
                    disabled: !anySelected() || (selected.summary && resolvingChat && !chatRef),
                    attrs: { 'data-testid': 'content-index-run' },
                    onclick: function () { run(); }
                }
            ];
        }
        return [];
    }

    Dialog.open({
        title: 'Embeddings, Summary & PageIndex',
        size: 'md',
        content: { view: renderContent },
        actions: { view: actions },
        // Run closes the dialog itself (phase 'started'), so only a close before Run resolves null.
        onClose: function () { if (phase === 'setup') settle(null); }
    });
    return runPromise;
}

/**
 * Object-page handler. Form command buttons call objectPage[fn](entity, inst, cmd), so the third argument is
 * the command definition: its `preselect` (e.g. {pageIndex: true}) picks the initially checked steps.
 */
export function contentIndex(entity, inst, cmd) {
    let type = inst.model.name;
    let objectId = inst.api.objectId();
    let name = (entity && entity.name) || objectId;
    return openContentIndexDialog([{ type: type, objectId: objectId, name: name }], { preselect: cmd && cmd.preselect });
}

/** Back-compat entry points (objectPage.vectorize / .pageIndex / .summarize): the merged dialog, preselected. */
export function vectorize(entity, inst) { return contentIndex(entity, inst, { preselect: { embeddings: true } }); }
export function pageIndex(entity, inst) { return contentIndex(entity, inst, { preselect: { pageIndex: true } }); }
export function summarize(entity, inst) { return contentIndex(entity, inst, { preselect: { summary: true } }); }

/** List-page entry: the selected rows, or every row on the page when nothing is selected. */
export function contentIndexList(type, selected, pageResults) {
    let useSel = selected && selected.length;
    let src = useSel ? selected : (pageResults || []);
    let items = src.map(function (r) {
        return { type: r[am7model.jsonModelKey] || type, objectId: r.objectId, name: r.name };
    }).filter(function (it) { return contentOps(it.type).any; });
    return openContentIndexDialog(items, {
        scopeNote: useSel ? 'Selected rows' : 'No rows selected — every object on this page'
    });
}

// Runs saved before a page reload pick up where they stopped (indexRuns.js keeps them in localStorage). This module is
// loaded at startup (views/list.js and views/object.js import it), so the restore happens on every page load.
restoreRuns(executeRun, attachRun);

export default contentIndex;
