/**
 * WorkflowSessionPanel — the chat session's workflow, in two places of the chat side panel (ChatWorkflowDesign §8):
 *   SettingsView — which workflow this session runs (override → chat config's → library standard) and a picker to
 *                  override it for this session only (PUT /rest/chat/workflow/session/{chatRequestObjectId}).
 *   TraceView    — the last turn's trace (workflowInstance.lastTrace): per-step status, timing, skip reason and the
 *                  params the step actually ran with. Shown in the LLM Debug tab.
 * Both read GET /rest/chat/workflow/session/{chatRequestObjectId}; reading never creates anything.
 */
import m from 'mithril';
import { page } from '../core/pageClient.js';
import { applicationPath } from '../core/config.js';
import { traceRows, statusColor, PHASE_COLOR } from '../workflows/chatWorkflow.js';

let state = {
    oid: null,
    info: null,
    loading: false,
    error: null,
    options: null,       // pickable workflows
    optionsLoading: false,
    saving: false,
    lastKey: null,
    expanded: {}
};

async function rest(method, path, body) {
    try {
        return await m.request({ method: method, url: applicationPath + '/rest' + path, body: body, withCredentials: true });
    } catch (e) {
        throw new Error((e && e.response && e.response.error) || (e && e.message) || 'Request failed');
    }
}

async function load(oid) {
    if (!oid) return;
    state.oid = oid;
    state.loading = true;
    state.error = null;
    let info = null, error = null;
    try {
        info = await rest('GET', '/chat/workflow/session/' + oid);
    } catch (e) {
        error = e.message;
    }
    /// A slower response for a session the user has since left must not overwrite the current one.
    if (state.oid !== oid) return;
    state.info = info;
    state.error = error;
    state.loading = false;
    m.redraw();
}

/// The cached session info for oid, loading it once when the session changes (features/chat.js reads the gossip
/// settings from it). Returns null until loaded, and never returns another session's info.
function sessionInfo(oid) {
    if (!oid) return null;
    if (state.oid !== oid) { state.info = null; state.options = null; state.lastKey = null; load(oid); return null; }
    return state.info;
}

/// The cached info for oid without triggering a load (debug snapshots).
function cachedInfo(oid) {
    return oid && state.oid === oid ? state.info : null;
}

/// Re-read when the session or its message count changes (a turn finished). The POST phase runs after the reply is
/// streamed, so the read is delayed a little and repeated once.
function sync(oid, key) {
    let k = oid + ':' + key;
    if (state.lastKey === k) return;
    let first = state.oid !== oid;
    let fresh = !first && state.lastKey === null;   // sessionInfo() already started this session's first read
    state.lastKey = k;
    if (first) { state.info = null; state.options = null; load(oid); return; }
    if (fresh) return;
    setTimeout(() => load(oid), 1500);
    setTimeout(() => load(oid), 6000);
}

async function loadOptions() {
    if (state.optionsLoading) return;
    state.optionsLoading = true;
    try {
        let mod = await import('../features/chatWorkflow.js');
        state.options = await mod.listPickableWorkflows();
    } catch (e) {
        state.options = [];
        page.toast('error', 'Could not list workflows: ' + e.message);
    }
    state.optionsLoading = false;
    m.redraw();
}

async function setOverride(oid, workflowObjectId) {
    state.saving = true;
    m.redraw();
    try {
        state.info = await rest('PUT', '/chat/workflow/session/' + oid, { workflowObjectId: workflowObjectId || null });
        page.toast('success', workflowObjectId ? 'This chat now runs "' + (state.info.resolved ? state.info.resolved.name : '') + '"' : 'This chat uses its config\'s workflow again');
    } catch (e) {
        page.toast('error', 'Could not set the workflow: ' + e.message);
    }
    state.saving = false;
    m.redraw();
}

async function resetState(oid) {
    try {
        await rest('POST', '/chat/workflow/session/' + oid + '/reset');
        page.toast('success', 'Step state cleared (memory extraction cadence restarts)');
        load(oid);
    } catch (e) {
        page.toast('error', e.message);
    }
}

function sourceLabel(src) {
    switch ((src || '').toLowerCase()) {
        case 'session': return 'this chat';
        case 'chatconfig': return 'chat config';
        case 'library': return 'library default';
        default: return src || '';
    }
}

const SettingsView = {
    view: function (vnode) {
        let oid = vnode.attrs.chatRequestObjectId;
        if (!oid) return null;
        sync(oid, vnode.attrs.turnKey || 0);
        let info = state.info;
        let row = 'flex items-center justify-between px-1 py-1 text-xs';
        let override = info && info.session ? info.session.objectId : '';
        return m('div', { class: 'rounded-lg bg-gray-50 dark:bg-gray-800/60 px-2 py-1', 'data-testid': 'chat-workflow-settings' }, [
            state.error ? m('div', { class: 'text-xs text-red-600 px-1 py-1', 'data-testid': 'chat-workflow-error' }, state.error) : null,
            info && info.error ? m('div', { class: 'text-xs text-red-600 px-1 py-1', 'data-testid': 'chat-workflow-resolve-error' }, info.error) : null,
            m('div', { class: row }, [
                m('span', { class: 'text-gray-500 dark:text-gray-400' }, 'Runs'),
                m('span', { class: 'text-gray-800 dark:text-gray-100 truncate ml-2', 'data-testid': 'chat-workflow-resolved' },
                    info && info.resolved ? [
                        m('a', { href: '#!/chat/workflow/' + info.resolved.objectId, class: 'text-blue-600 hover:underline' }, info.resolved.name),
                        ' (' + sourceLabel(info.source) + ')'
                    ] : (state.loading ? '…' : '—'))
            ]),
            m('div', { class: row }, [
                m('span', { class: 'text-gray-500 dark:text-gray-400' }, 'Config default'),
                m('span', { class: 'text-gray-800 dark:text-gray-100 truncate ml-2', 'data-testid': 'chat-workflow-config-default' },
                    info && info.chatConfigWorkflow ? info.chatConfigWorkflow.name : 'library standard')
            ]),
            m('div', { class: 'px-1 py-1' }, [
                m('label', { class: 'block text-[11px] text-gray-500 dark:text-gray-400 mb-0.5' }, 'Override for this chat'),
                m('select', {
                    class: 'select-field-full text-xs w-full', 'data-testid': 'chat-workflow-override',
                    disabled: state.saving,
                    onfocus: () => { if (!state.options) loadOptions(); },
                    onmousedown: () => { if (!state.options) loadOptions(); },
                    onchange: e => setOverride(oid, e.target.value)
                }, [
                    m('option', { value: '', selected: !override }, '(use the chat config\'s workflow)'),
                    (state.options || (info && info.session ? [Object.assign({ folder: '' }, info.session)] : [])).map(o =>
                        m('option', { value: o.objectId, selected: o.objectId === override }, o.name + (o.folder === '/Library/Workflows' ? ' (library)' : '')))
                ])
            ]),
            m('div', { class: 'flex gap-3 px-1 py-1 text-xs' }, [
                m('a', { href: '#!/chat/workflows', class: 'text-blue-600 hover:underline', 'data-testid': 'chat-workflow-manage' }, 'Manage workflows'),
                info && info.instance ? m('button', { class: 'text-blue-600 hover:underline', 'data-testid': 'chat-workflow-reset', onclick: () => resetState(oid) }, 'Reset step state') : null
            ])
        ]);
    }
};

function paramsText(p) {
    let keys = Object.keys(p || {});
    if (!keys.length) return '';
    return keys.map(k => k + '=' + (typeof p[k] === 'string' ? p[k] : JSON.stringify(p[k]))).join(', ');
}

const TraceView = {
    view: function (vnode) {
        let oid = vnode.attrs.chatRequestObjectId;
        if (!oid) return null;
        sync(oid, vnode.attrs.turnKey || 0);
        let info = state.info;
        let trace = info && info.instance ? info.instance.lastTrace : null;
        let rows = traceRows(trace);
        return m('div', { class: 'mb-3', 'data-testid': 'chat-workflow-trace' }, [
            m('div', { class: 'flex items-center gap-2 mb-1' }, [
                m('span', { class: 'text-[11px] font-semibold uppercase tracking-wide text-gray-400' }, 'Workflow trace'),
                m('span', { class: 'flex-1' }),
                m('button', { class: 'text-xs text-blue-600 hover:underline', 'data-testid': 'chat-workflow-trace-refresh', onclick: () => load(oid) }, state.loading ? '…' : 'Refresh')
            ]),
            !trace ? m('div', { class: 'text-xs text-gray-400', 'data-testid': 'chat-workflow-trace-empty' }, 'No turn has run through the workflow yet.') : [
                m('div', { class: 'text-xs text-gray-600 dark:text-gray-300 mb-1', 'data-testid': 'chat-workflow-trace-head' }, [
                    (trace.workflow ? trace.workflow.name + ' v' + (trace.workflow.graphVersion || 1) + ' (' + sourceLabel(trace.workflow.source) + ')' : ''),
                    ' · turn ' + trace.turn + ' · ' + (trace.mode || '').toLowerCase() + (trace.totalMs != null ? ' · ' + trace.totalMs + ' ms' : '')
                ]),
                m('div', { class: 'space-y-0.5' }, rows.map(r => {
                    let open = !!state.expanded[r.key];
                    return m('div', { class: 'text-xs rounded border border-gray-200 dark:border-gray-700', 'data-testid': 'chat-workflow-trace-step', 'data-key': r.key, 'data-status': r.status, 'data-params': JSON.stringify(r.params) }, [
                        m('button', { class: 'w-full flex items-center gap-1 px-1.5 py-0.5 text-left', onclick: () => { state.expanded[r.key] = !open; } }, [
                            m('span', { style: 'width:8px;height:8px;border-radius:9999px;display:inline-block;background:' + statusColor(r.status) }),
                            m('span', { class: 'font-medium truncate' }, r.label),
                            m('span', { class: 'text-[10px]', style: 'color:' + (PHASE_COLOR[r.phase] || '#6b7280') }, r.phase),
                            r.parallel ? m('span', { class: 'text-[10px] text-gray-400', title: 'ran in parallel' }, '∥') : null,
                            m('span', { class: 'flex-1' }),
                            m('span', { class: 'text-gray-500' }, r.status + (r.ms != null ? ' · ' + r.ms + 'ms' : ''))
                        ]),
                        r.reason ? m('div', { class: 'px-1.5 pb-0.5 text-gray-500 italic' }, r.reason) : null,
                        open ? m('div', { class: 'px-1.5 pb-1 text-gray-600 dark:text-gray-300 break-words' }, [
                            m('div', [m('span', { class: 'text-gray-400' }, 'type '), r.stepType]),
                            r.promptTemplate ? m('div', [m('span', { class: 'text-gray-400' }, 'template '), r.promptTemplate]) : null,
                            r.chatConfig ? m('div', [m('span', { class: 'text-gray-400' }, 'config '), r.chatConfig]) : null,
                            paramsText(r.params) ? m('div', { 'data-testid': 'chat-workflow-trace-params' }, [m('span', { class: 'text-gray-400' }, 'params '), paramsText(r.params)]) : null,
                            r.detail ? m('div', [m('span', { class: 'text-gray-400' }, 'detail '), paramsText(r.detail)]) : null
                        ]) : null
                    ]);
                }))
            ]
        ]);
    }
};

export const WorkflowSessionPanel = { SettingsView, TraceView, sessionInfo, cachedInfo, reload: () => state.oid && load(state.oid) };
export default WorkflowSessionPanel;
