import m from 'mithril';
import { am7model } from '../core/model.js';
import { am7client } from '../core/am7client.js';
import { page } from '../core/pageClient.js';
import { Dialog } from '../components/dialogCore.js';
import { renderChatConfigControl, resolveDefaultChatConfig } from '../components/pbChatConfig.js';
import { vectorizeObject, CHUNK_TYPES } from './vectorize.js';
import { buildPageIndex, stopPageIndex, activeBuild } from './pageIndex.js';
import { pollJob, cancelJob } from './sceneExtractor.js';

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
 */

export const STEP_ORDER = ['embeddings', 'summary', 'pageIndex'];
export const STEP_LABELS = { embeddings: 'Embeddings', summary: 'Summary', pageIndex: 'PageIndex' };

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

/**
 * Which of the three operations a model supports. Pure.
 * PageIndex: models that opt in with `pageIndex: true` (data.data, data.note).
 * Embeddings and summary: those documents plus any `vectorize: true` model — both need string content.
 */
export function contentOps(type) {
    let mdl = type ? am7model.getModel(type) : null;
    let doc = !!(mdl && mdl.pageIndex === true);
    let vec = !!(mdl && mdl.vectorize === true);
    let ops = { embeddings: doc || vec, summary: doc || vec, pageIndex: doc };
    ops.any = ops.embeddings || ops.summary || ops.pageIndex;
    return ops;
}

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

/** Start an async summary job; returns a jobId, or {syncResult} when the server ran it synchronously. */
async function startSummary(type, objectId, body) {
    let resp = await fetch(am7client.base() + '/vector/summarize/document/' + type + '/' + objectId + '?async=true', {
        method: 'POST',
        headers: { 'Accept': 'application/json', 'Content-Type': 'application/json' },
        credentials: 'include',
        body: JSON.stringify(body)
    });
    let rb = null;
    try { rb = await resp.json(); } catch (e) { rb = null; }
    if ((resp.status === 202 || resp.status === 409) && rb && rb.jobId) return rb.jobId;
    if (resp.status === 200 && rb) return { syncResult: rb.summarized === true };
    throw new Error((rb && (rb.error || rb.message)) || ('Summary request failed: ' + resp.status));
}

/**
 * Summarize one document and wait for the result.
 * @returns {Promise<{ok: boolean, cancelled: boolean, error: (string|null)}>}
 */
export async function summarizeDocument(type, objectId, body, hooks) {
    let h = hooks || {};
    let jobId = await startSummary(type, objectId, body);
    if (jobId && typeof jobId === 'object') return { ok: jobId.syncResult, cancelled: false, error: jobId.syncResult ? null : 'No summary produced' };
    if (h.onJob) h.onJob(jobId);
    let job = await pollJob(jobId, { onProgress: h.onProgress, deadlineMs: SUMMARY_JOB_DEADLINE_MS });
    let res = parseJobResult(job);
    if (job.status === 'cancelled' || res.cancelled) return { ok: false, cancelled: true, error: null };
    if (job.status === 'failed') return { ok: false, cancelled: false, error: job.error || 'Summary failed' };
    return { ok: res.summarized === true, cancelled: false, error: res.summarized === true ? null : 'No summary produced' };
}

function itemLabel(it) {
    return it.name || it.objectId;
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

    let phase = 'setup'; // setup | running | done
    let stopRequested = false;
    let current = null;  // {item, step, jobId, text}
    let status = {};     // objectId -> {step: 'pending'|'running'|'done'|'failed'|'stopped'|'skipped'|'n/a'}
    let errors = {};     // objectId -> [messages]
    let resolveRun;
    let settled = false;
    let runPromise = new Promise(function (r) { resolveRun = r; });
    function settle(v) { if (!settled) { settled = true; resolveRun(v); } }

    function anySelected() { return STEP_ORDER.some(function (s) { return selected[s]; }); }

    function stepStatus(objectId, step) { return (status[objectId] || {})[step]; }

    async function stop() {
        if (phase !== 'running' || stopRequested) return;
        stopRequested = true;
        m.redraw();
        let c = current;
        if (!c) return;
        try {
            if (c.step === 'summary' && c.jobId) await cancelJob(c.jobId);
            else if (c.step === 'pageIndex') await stopPageIndex(c.item.type, c.item.objectId);
        } catch (e) {
            console.warn('[contentIndex] stop failed:', e);
        }
    }

    async function runStep(it, step) {
        if (step === 'embeddings') {
            current.text = 'chunking and embedding…';
            m.redraw();
            let ok = await vectorizeObject(it.type, it.objectId, chunkType, parseInt(chunkSize, 10) || 500);
            return ok ? { ok: true } : { ok: false, error: 'no chunks created (no text content, or not permitted)' };
        }
        if (step === 'summary') {
            let r = await summarizeDocument(it.type, it.objectId, summaryRequestBody(chatRef, chunkType, chunkSize), {
                onJob: function (jobId) {
                    current.jobId = jobId;
                    // Stop pressed between submit and the first poll: cancel now.
                    if (stopRequested) cancelJob(jobId);
                },
                onProgress: function (job) { current.text = describeJob('summary', job); m.redraw(); }
            });
            return r;
        }
        if (step === 'pageIndex') {
            if (activeBuild(it.type, it.objectId)) current.text = 'reattaching to the running build…';
            let r = await buildPageIndex(it.type, it.objectId, function (job) {
                current.text = describeJob('pageIndex', job);
                if (stopRequested && !job.cancelled) stopPageIndex(it.type, it.objectId);
                m.redraw();
            });
            return { ok: r.built, cancelled: r.cancelled, error: r.error || (r.built || r.cancelled ? null : 'no content extracted') };
        }
        return { ok: false, error: 'unknown step' };
    }

    async function run() {
        if (!anySelected() || phase !== 'setup') return;
        phase = 'running';
        items.forEach(function (it) {
            let ops = contentOps(it.type);
            status[it.objectId] = {};
            STEP_ORDER.forEach(function (s) {
                if (!selected[s]) return;
                status[it.objectId][s] = ops[s] ? 'pending' : 'n/a';
            });
        });
        m.redraw();
        let counts = { done: 0, failed: 0 };
        for (let i = 0; i < items.length; i++) {
            let it = items[i];
            let steps = planSteps(contentOps(it.type), selected);
            for (let j = 0; j < steps.length; j++) {
                let step = steps[j];
                if (stopRequested) { status[it.objectId][step] = 'skipped'; continue; }
                current = { item: it, step: step, jobId: null, text: 'starting…' };
                status[it.objectId][step] = 'running';
                m.redraw();
                let r;
                try {
                    r = await runStep(it, step);
                } catch (e) {
                    r = { ok: false, error: (e && e.message) || String(e) };
                }
                if (r.cancelled) status[it.objectId][step] = 'stopped';
                else if (r.ok) { status[it.objectId][step] = 'done'; counts.done++; }
                else {
                    status[it.objectId][step] = 'failed';
                    counts.failed++;
                    (errors[it.objectId] = errors[it.objectId] || []).push(STEP_LABELS[step] + ': ' + (r.error || 'failed'));
                }
                current = null;
                m.redraw();
            }
        }
        phase = 'done';
        m.redraw();
        let what = items.length === 1 ? itemLabel(items[0]) : items.length + ' objects';
        if (stopRequested) page.toast('warn', 'Indexing stopped for ' + what + ' — ' + counts.done + ' step(s) completed');
        else if (counts.failed) page.toast('error', 'Indexing ' + what + ': ' + counts.done + ' step(s) done, ' + counts.failed + ' failed');
        else page.toast('success', 'Indexing complete for ' + what);
        settle({ results: status, errors: errors, stopped: stopRequested });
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

    const STATUS_ICON = {
        pending: ['schedule', 'text-gray-400'],
        running: ['progress_activity', 'text-blue-500 animate-spin'],
        done: ['check_circle', 'text-green-600'],
        failed: ['error', 'text-red-500'],
        stopped: ['stop_circle', 'text-amber-500'],
        skipped: ['remove_circle_outline', 'text-gray-400'],
        'n/a': ['block', 'text-gray-300']
    };

    /// Status area: one fixed height in every phase, so neither starting the run nor toggling a step resizes the dialog.
    const STATUS_BOX = 'h-48 rounded border border-gray-200 dark:border-gray-700 overflow-y-auto';

    function progressView() {
        if (phase === 'setup') {
            return m('div', { class: STATUS_BOX + ' flex items-center justify-center text-xs text-gray-400', 'data-testid': 'content-index-progress' },
                'Status appears here when the run starts.');
        }
        let steps = STEP_ORDER.filter(function (s) { return selected[s]; });
        return m('div', { class: STATUS_BOX, 'data-testid': 'content-index-progress' }, [
            m('table', { class: 'w-full text-xs' }, [
                m('thead', m('tr', { class: 'text-left text-gray-500' }, [
                    m('th', { class: 'p-1' }, 'Object')
                ].concat(steps.map(function (s) { return m('th', { class: 'p-1 text-center' }, STEP_LABELS[s]); })))),
                m('tbody', items.map(function (it) {
                    let isCur = current && current.item === it;
                    return [
                        m('tr', { class: 'border-t border-gray-100 dark:border-gray-800', 'data-testid': 'content-index-row' }, [
                            m('td', { class: 'p-1 truncate max-w-[14rem]', title: itemLabel(it) }, itemLabel(it))
                        ].concat(steps.map(function (s) {
                            let st = stepStatus(it.objectId, s) || 'pending';
                            let ic = STATUS_ICON[st] || STATUS_ICON.pending;
                            return m('td', { class: 'p-1 text-center', 'data-step': s, 'data-status': st, title: st },
                                m('span', { class: 'material-symbols-outlined ' + ic[1], style: 'font-size: 16px;' }, ic[0]));
                        }))),
                        isCur ? m('tr', m('td', { class: 'px-1 pb-1 text-blue-600 dark:text-blue-300', colspan: steps.length + 1 },
                            STEP_LABELS[current.step] + ' — ' + (current.text || ''))) : null,
                        (errors[it.objectId] || []).length ? m('tr', m('td', { class: 'px-1 pb-1 text-red-500', colspan: steps.length + 1 },
                            errors[it.objectId].join(' · '))) : null
                    ];
                }))
            ])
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
            progressView()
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
        if (phase === 'running') {
            return [
                { label: 'Close', icon: 'close', attrs: { 'data-testid': 'content-index-close' }, onclick: function () { Dialog.close(); } },
                {
                    label: stopRequested ? 'Stopping…' : 'Stop', icon: 'stop', destructive: true,
                    disabled: stopRequested,
                    attrs: { 'data-testid': 'content-index-stop' },
                    onclick: function () { stop(); }
                }
            ];
        }
        return [{ label: 'Close', icon: 'check', primary: true, attrs: { 'data-testid': 'content-index-close' }, onclick: function () { Dialog.close(); } }];
    }

    Dialog.open({
        title: 'Embeddings, Summary & PageIndex',
        size: 'md',
        content: { view: renderContent },
        actions: { view: actions },
        // Closing mid-run keeps it going: the outcome arrives as a toast and the returned promise still resolves.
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

export default contentIndex;
