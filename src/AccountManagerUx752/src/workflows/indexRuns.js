/**
 * Content-index runs (Embeddings, Summary & PageIndex) in progress, off the modal (2026-12-28).
 *
 * The dialog (contentIndex.js) only collects the options: Run registers a run here and closes, so a long summary
 * or PageIndex build never holds the page behind a modal. Two non-blocking views read this registry:
 *   - IndexRunDock: a small collapsible card fixed to the bottom-right of every page (router OverlayGuard), shown
 *     while any run exists; per run the step table, the current step text, Stop, and Dismiss once finished.
 *   - IndexRunsSection: the same runs inside the LLM Debug monitor (App Panel).
 * Runs live in this module, so navigating away from the object or list page that started one keeps it running
 * and visible. Runs are also saved to localStorage (am7.indexRuns) after every change, so a page reload (F5) keeps
 * them: restoreRuns() re-registers the saved runs and re-queues the unfinished ones, and the worker reattaches to the
 * server job that was running (by its saved jobId) before carrying on with the remaining steps (UAT 6).
 *
 * Runs execute ONE AT A TIME, in the order they were started (UAT 6, 2027-01-01). Starting a run from a second list
 * page used to launch a second independent loop beside the first, and every summary / PageIndex step is a server job
 * counted against the per-user cap (AsyncJobRegistry.MAX_ACTIVE_JOBS_PER_PRINCIPAL = 4), so batching across pages
 * quickly got 429s. enqueueRun() now appends to a single FIFO: a run waits in phase 'queued' until the one ahead of it
 * ends, and Stop on a queued run drops it without touching the server.
 *
 * Mithril only — no pageClient/dialog imports — so the router, the debug panel and contentIndex.js can all
 * import it without a module-init cycle.
 */
import m from 'mithril';

export const STEP_ORDER = ['embeddings', 'summary', 'pageIndex'];
export const STEP_LABELS = { embeddings: 'Embeddings', summary: 'Summary', pageIndex: 'PageIndex' };

const STATUS_ICON = {
    pending: ['schedule', 'text-gray-400'],
    running: ['progress_activity', 'text-blue-500 animate-spin'],
    done: ['check_circle', 'text-green-600'],
    failed: ['error', 'text-red-500'],
    stopped: ['stop_circle', 'text-amber-500'],
    skipped: ['remove_circle_outline', 'text-gray-400'],
    'n/a': ['block', 'text-gray-300']
};

/**
 * A run: { id, title, items: [{type, objectId, name}], steps: [step], status: {objectId: {step: state}},
 * errors: {objectId: [msg]}, current: {item, step, jobId, text} | null, phase: 'queued'|'running'|'done',
 * stopRequested, stop: () => void }. contentIndex.js owns and mutates it; this module only renders and lists it.
 */
let runs = [];
let seq = 0;
let collapsed = false;
let queue = [];      // [{run, worker}] waiting their turn, FIFO
let draining = false;

export function addRun(run) {
    run.id = run.id || ('run-' + Date.now().toString(36) + '-' + (++seq));
    runs.push(run);
    collapsed = false;
    saveRuns();
    m.redraw();
    return run;
}

export const STORAGE_KEY = 'am7.indexRuns';

function storage() {
    try { return (typeof localStorage !== 'undefined') ? localStorage : null; } catch (e) { return null; }
}

/** The JSON-safe part of a run: no functions, and current.item reduced to its objectId. Pure. */
export function serializeRun(r) {
    let c = r.current;
    return {
        id: r.id, title: r.title, items: r.items, steps: r.steps, status: r.status, errors: r.errors,
        phase: r.phase, stopRequested: !!r.stopRequested, options: r.options || null,
        current: c ? { objectId: c.item && c.item.objectId, step: c.step, jobId: c.jobId || null, text: c.text || '' } : null
    };
}

/** Save every run (call after any change to a run's status). Storage unavailable or full: runs stay in memory only. */
export function saveRuns() {
    let st = storage();
    if (!st) return;
    try {
        if (runs.length) st.setItem(STORAGE_KEY, JSON.stringify(runs.map(serializeRun)));
        else st.removeItem(STORAGE_KEY);
    } catch (e) { /* quota / private mode: session-only */ }
}

/**
 * Bring back the runs saved before a reload. Finished runs come back as they were (so they can be read and
 * dismissed); unfinished ones ('running' first, then 'queued', in saved order) are re-queued with the worker.
 * @param {Function} worker the same worker enqueueRun takes
 * @param {Function} [attach] (run) => void; re-adds the non-serializable parts (run.stop)
 * @returns {number} how many runs were restored
 */
export function restoreRuns(worker, attach) {
    let st = storage();
    if (!st) return 0;
    let saved;
    try { saved = JSON.parse(st.getItem(STORAGE_KEY) || '[]'); } catch (e) { saved = []; }
    if (!Array.isArray(saved) || !saved.length) return 0;
    let known = {};
    runs.forEach(function (r) { known[r.id] = true; });
    let live = [];
    saved.forEach(function (r) {
        if (!r || !r.id || known[r.id] || !Array.isArray(r.items)) return;
        if (r.current) {
            let it = r.items.find(function (x) { return x.objectId === r.current.objectId; });
            r.current = it ? { item: it, step: r.current.step, jobId: r.current.jobId, text: r.current.text } : null;
        }
        r.resumed = true;
        if (attach) attach(r);
        if (r.phase === 'running' || r.phase === 'queued') live.push(r);
        else { r.phase = 'done'; runs.push(r); }
    });
    live.sort(function (a, b) { return (a.phase === 'running' ? 0 : 1) - (b.phase === 'running' ? 0 : 1); });
    live.forEach(function (r) { enqueueRun(r, worker); });
    saveRuns();
    m.redraw();
    return live.length + runs.filter(function (r) { return r.resumed && r.phase === 'done'; }).length;
}

/**
 * Register a run and queue its worker behind every run already queued or running.
 * @param {Object} run the run record (phase is set to 'queued')
 * @param {Function} worker async (run) => void; executes the run's steps. The queue sets phase 'running' before
 *        calling it and 'done' after it settles (resolve or throw), unless the worker already did.
 * @returns {Object} the registered run
 */
export function enqueueRun(run, worker) {
    run.phase = 'queued';
    addRun(run);
    queue.push({ run: run, worker: worker });
    drain();
    return run;
}

async function drain() {
    if (draining) return;
    draining = true;
    try {
        while (queue.length) {
            let q = queue.shift();
            if (q.run.phase !== 'queued') continue; // stopped while waiting
            q.run.phase = 'running';
            saveRuns();
            m.redraw();
            try {
                await q.worker(q.run);
            } catch (e) {
                console.error('[indexRuns] run failed:', e);
            }
            q.run.phase = 'done';
            q.run.current = null;
            saveRuns();
            m.redraw();
        }
    } finally {
        draining = false;
    }
}

/** Drop a run that has not started yet. Returns false when it is already running or done. */
export function cancelQueued(run) {
    if (!run || run.phase !== 'queued') return false;
    queue = queue.filter(function (q) { return q.run !== run; });
    run.stopRequested = true;
    run.phase = 'done';
    saveRuns();
    m.redraw();
    return true;
}

/** 1-based place of a queued run among the waiting runs; 0 when it is not waiting. */
export function queuePosition(run) {
    let i = queue.findIndex(function (q) { return q.run === run; });
    return i < 0 ? 0 : i + 1;
}

export function listRuns() { return runs.slice(); }

function isLive(r) { return r.phase === 'running' || r.phase === 'queued'; }

/** Runs not yet finished: the one running and every one queued behind it. */
export function activeRuns() { return runs.filter(isLive); }

/** Remove a finished run; a running or queued one stays (Stop it first). */
export function dismissRun(id) {
    runs = runs.filter(function (r) { return r.id !== id || isLive(r); });
    saveRuns();
    m.redraw();
}

export function clearFinished() {
    runs = runs.filter(isLive);
    saveRuns();
    m.redraw();
}

/** Test hook: forget every run and the queue. */
export function resetRuns() { runs = []; queue = []; draining = false; collapsed = false; }

export function itemLabel(it) { return it.name || it.objectId; }

/** "3 step(s) done, 1 failed" style summary for the collapsed header / debug row. */
export function runSummary(run) {
    let n = { done: 0, failed: 0, stopped: 0, total: 0 };
    Object.keys(run.status || {}).forEach(function (oid) {
        let st = run.status[oid];
        Object.keys(st).forEach(function (s) {
            if (st[s] === 'n/a') return;
            n.total++;
            if (st[s] === 'done') n.done++;
            else if (st[s] === 'failed') n.failed++;
            else if (st[s] === 'stopped' || st[s] === 'skipped') n.stopped++;
        });
    });
    let txt = n.done + '/' + n.total + ' done';
    if (n.failed) txt += ', ' + n.failed + ' failed';
    if (n.stopped) txt += ', ' + n.stopped + ' stopped';
    return txt;
}

/** The per-object step table, with the current step's text and any errors under their object. */
export function runTable(run) {
    let steps = run.steps;
    return m('table', { class: 'w-full text-xs' }, [
        m('thead', m('tr', { class: 'text-left text-gray-500' }, [
            m('th', { class: 'p-1' }, 'Object')
        ].concat(steps.map(function (s) { return m('th', { class: 'p-1 text-center' }, STEP_LABELS[s]); })))),
        m('tbody', run.items.map(function (it) {
            let isCur = run.current && run.current.item === it;
            let errs = (run.errors && run.errors[it.objectId]) || [];
            return [
                m('tr', { class: 'border-t border-gray-100 dark:border-gray-800', 'data-testid': 'content-index-row' }, [
                    m('td', { class: 'p-1 truncate max-w-[12rem]', title: itemLabel(it) }, itemLabel(it))
                ].concat(steps.map(function (s) {
                    let st = ((run.status[it.objectId] || {})[s]) || 'pending';
                    let ic = STATUS_ICON[st] || STATUS_ICON.pending;
                    return m('td', { class: 'p-1 text-center', 'data-step': s, 'data-status': st, title: st },
                        m('span', { class: 'material-symbols-outlined ' + ic[1], style: 'font-size: 16px;' }, ic[0]));
                }))),
                isCur ? m('tr', m('td', { class: 'px-1 pb-1 text-blue-600 dark:text-blue-300', colspan: steps.length + 1 },
                    STEP_LABELS[run.current.step] + ' — ' + (run.current.text || ''))) : null,
                errs.length ? m('tr', m('td', { class: 'px-1 pb-1 text-red-500', colspan: steps.length + 1 }, errs.join(' · '))) : null
            ];
        }))
    ]);
}

function smallButton(icon, label, onclick, attrs, cls) {
    return m('button', Object.assign({
        type: 'button',
        class: 'flex items-center gap-1 px-2 py-0.5 rounded text-xs hover:bg-gray-100 dark:hover:bg-gray-700 ' + (cls || ''),
        title: label,
        onclick: onclick
    }, attrs || {}), [
        m('span', { class: 'material-symbols-outlined', style: 'font-size: 16px;' }, icon),
        label
    ]);
}

/** One run: title, Stop / Dismiss, and its table. Shared by the dock and the debug section. */
function runCard(run, opts) {
    let running = isLive(run);
    let pos = run.phase === 'queued' ? queuePosition(run) : 0;
    return m('div', { class: 'border-t first:border-t-0 border-gray-200 dark:border-gray-700 py-2', 'data-testid': 'index-run', 'data-phase': run.phase }, [
        m('div', { class: 'flex items-center gap-2 mb-1' }, [
            m('span', { class: 'flex-1 truncate text-xs font-medium text-gray-700 dark:text-gray-200', title: run.title }, run.title),
            run.phase === 'queued'
                ? m('span', { class: 'text-xs text-amber-600 dark:text-amber-400', 'data-testid': 'index-run-queued' }, 'Queued' + (pos ? ' #' + pos : ''))
                : m('span', { class: 'text-xs text-gray-400' }, runSummary(run)),
            running
                ? smallButton('stop', run.stopRequested ? 'Stopping…' : 'Stop', function () { run.stop(); m.redraw(); },
                    { 'data-testid': 'content-index-stop', disabled: !!run.stopRequested }, 'text-red-600 dark:text-red-400')
                : smallButton('close', 'Dismiss', function () { dismissRun(run.id); }, { 'data-testid': 'index-run-dismiss' })
        ]),
        m('div', { class: (opts && opts.scroll) ? 'max-h-48 overflow-y-auto' : '', 'data-testid': 'content-index-progress' }, runTable(run))
    ]);
}

/** Bottom-right card on every page while any run exists. Non-modal: the rest of the page stays usable. */
export const IndexRunDock = {
    view: function () {
        if (!runs.length) return null;
        let active = activeRuns().length;
        let waiting = runs.filter(function (r) { return r.phase === 'queued'; }).length;
        let title = active
            ? 'Indexing — ' + (active - waiting) + ' running' + (waiting ? ', ' + waiting + ' queued' : '')
            : 'Indexing finished — ' + runs.map(runSummary).join('; ');
        return m('div', {
            class: 'fixed bottom-3 right-3 z-40 w-96 max-w-[calc(100vw-1.5rem)] rounded-lg shadow-lg border border-gray-200 dark:border-gray-700 bg-white dark:bg-gray-800',
            role: 'status',
            'aria-live': 'polite',
            'data-testid': 'index-run-dock'
        }, [
            m('div', { class: 'flex items-center gap-2 px-3 py-2' }, [
                m('span', { class: 'material-symbols-outlined ' + (active ? 'text-blue-500 animate-spin' : 'text-green-600'), style: 'font-size: 18px;' },
                    active ? 'progress_activity' : 'task_alt'),
                m('span', { class: 'flex-1 truncate text-sm font-medium text-gray-800 dark:text-gray-100', title: title }, title),
                m('button', {
                    type: 'button',
                    class: 'p-0.5 rounded hover:bg-gray-100 dark:hover:bg-gray-700',
                    title: collapsed ? 'Expand' : 'Collapse',
                    'aria-expanded': collapsed ? 'false' : 'true',
                    'data-testid': 'index-run-collapse',
                    onclick: function () { collapsed = !collapsed; }
                }, m('span', { class: 'material-symbols-outlined', style: 'font-size: 18px;' }, collapsed ? 'expand_less' : 'expand_more')),
                active ? null : m('button', {
                    type: 'button',
                    class: 'p-0.5 rounded hover:bg-gray-100 dark:hover:bg-gray-700',
                    title: 'Dismiss all',
                    'data-testid': 'index-run-clear',
                    onclick: clearFinished
                }, m('span', { class: 'material-symbols-outlined', style: 'font-size: 18px;' }, 'close'))
            ]),
            collapsed ? null : m('div', { class: 'px-3 pb-1 max-h-[50vh] overflow-y-auto' },
                runs.map(function (r) { return m('div', { key: r.id }, runCard(r, { scroll: true })); }))
        ]);
    }
};

/** The same runs inside the LLM Debug monitor. Renders nothing when there are none. */
export function indexRunsSection(headingClass) {
    if (!runs.length) return null;
    return m('div', { class: 'mb-3', 'data-testid': 'llm-debug-index-runs' }, [
        m('div', { class: headingClass }, 'Indexing Runs (' + runs.length + ')'),
        runs.map(function (r) { return m('div', { key: r.id }, runCard(r)); })
    ]);
}
