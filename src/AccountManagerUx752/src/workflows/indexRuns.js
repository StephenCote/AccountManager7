/**
 * Content-index runs (Embeddings, Summary & PageIndex) in progress, off the modal (2026-12-28).
 *
 * The dialog (contentIndex.js) only collects the options: Run registers a run here and closes, so a long summary
 * or PageIndex build never holds the page behind a modal. Two non-blocking views read this registry:
 *   - IndexRunDock: a small collapsible card fixed to the bottom-right of every page (router OverlayGuard), shown
 *     while any run exists; per run the step table, the current step text, Stop, and Dismiss once finished.
 *   - IndexRunsSection: the same runs inside the LLM Debug monitor (App Panel).
 * Runs live in this module, so navigating away from the object or list page that started one keeps it running
 * and visible. A page reload ends the client loop (summary / PageIndex jobs keep running server-side; the
 * PageIndex tab reattaches to a build in progress).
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
 * errors: {objectId: [msg]}, current: {item, step, jobId, text} | null, phase: 'running'|'done',
 * stopRequested, stop: () => void }. contentIndex.js owns and mutates it; this module only renders and lists it.
 */
let runs = [];
let seq = 0;
let collapsed = false;

export function addRun(run) {
    run.id = run.id || ('run-' + (++seq));
    runs.push(run);
    collapsed = false;
    m.redraw();
    return run;
}

export function listRuns() { return runs.slice(); }

export function activeRuns() { return runs.filter(function (r) { return r.phase === 'running'; }); }

/** Remove a finished run; a running one stays (Stop it first). */
export function dismissRun(id) {
    runs = runs.filter(function (r) { return r.id !== id || r.phase === 'running'; });
    m.redraw();
}

export function clearFinished() {
    runs = runs.filter(function (r) { return r.phase === 'running'; });
    m.redraw();
}

/** Test hook: forget every run. */
export function resetRuns() { runs = []; collapsed = false; }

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
    let running = run.phase === 'running';
    return m('div', { class: 'border-t first:border-t-0 border-gray-200 dark:border-gray-700 py-2', 'data-testid': 'index-run', 'data-phase': run.phase }, [
        m('div', { class: 'flex items-center gap-2 mb-1' }, [
            m('span', { class: 'flex-1 truncate text-xs font-medium text-gray-700 dark:text-gray-200', title: run.title }, run.title),
            m('span', { class: 'text-xs text-gray-400' }, runSummary(run)),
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
        let title = active
            ? 'Indexing — ' + active + ' running'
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
