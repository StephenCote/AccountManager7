/**
 * Service Status (/admin/status, feature id `serviceStatus`) — design of record:
 * aiDocs/ServiceStatusDesign.md (§3 checks, §6 propagation, §7 REST, §8 Ux).
 *
 *   Header:  overall status chip, last checked, Deep checkbox, Run, the propagation note, and an
 *            incomplete-view banner when the report is complete:false.
 *   Table 1: Deployment services — db, embedding, embedding.config, vectors, sd, face, tag, voice.tts,
 *            (voice.stt is not checked: STT uses the browser's Web Speech API). The server removes `vectors` (and redacts the URLs) for callers who are not
 *            /System administrators; this view only renders what it was given and never synthesizes a row.
 *   Table 2: Connections — every system.connection the caller can read, with per-row Test / Deep.
 *
 *   Service switches (scratch/service-switches/plan.md): seven deployment on/off switches (llm, sd, face, tag,
 *            voice.tts, voice.stt, embedding), default OFF. Each deployment row whose name IS a switch name gets an
 *            On/Off toggle; llm and voice.stt have no deployment check, so they appear as switch-only rows (only
 *            when the server reported switches — nothing is synthesized from a guess). The toggle is enabled only
 *            for /System administrators (GET /rest/admin/scope allOrganizationsAllowed — the same
 *            isSystemOrganizationAdministrator the PUT enforces) and read-only for everyone else; the server's
 *            403 stays the boundary. After a toggle the report is re-run. A row whose status is `disabled` (or
 *            whose switch is known to be off) cannot be Tested. `disabled` is not a fault: the server leaves it
 *            out of overall/summary, so the degraded banner never names a switched-off service.
 *
 * Status strings are compared case-insensitively (enums are lowercase on the wire, but list projections
 * and hand-built maps may differ). The client gate here is cosmetic, as in systemAdminView: the server's
 * @RolesAllowed admin + requireAdministrator is the boundary.
 */
import m from 'mithril';
import { page } from '../../core/pageClient.js';
import { serviceStatusClient } from './serviceStatusClient.js';
import { systemAdminClient } from '../systemAdmin/systemAdminClient.js';
import { normalizeSwitches, switchForCheck, serviceLabel } from '../../core/serviceSwitches.js';
import { serverErrorText, requestErrorText } from '../../core/requestError.js';

export const DEPLOYMENT_ORDER = ['db', 'embedding', 'embedding.config', 'vectors', 'sd', 'face', 'tag', 'voice.tts'];

export const MSG_FORBIDDEN = 'Administrator role required';
export const MSG_BUSY = 'A deep test is already running';
export const MSG_SWITCH_FORBIDDEN = 'Only administrators of the /System organization can change service switches';
export const MSG_SWITCH_READONLY = 'Read-only: only administrators of the /System organization can change this';

// Shown only when the report does not carry its own `propagation` text (design §6).
export const DEFAULT_PROPAGATION = 'Edits made through the generic model API, the console or another server instance '
    + 'appear here after at most 30 s (server configuration cache) + 60 s (this report), or on the next Run.';

// ── Pure helpers (exported for tests) ───────────────────────────────

/** Lowercased status, or 'unknown'. */
export function normStatus(s) {
    if (s === null || s === undefined || s === '') return 'unknown';
    return String(s).toLowerCase();
}

/** Tailwind classes for a status chip. */
export function statusClass(s) {
    switch (normStatus(s)) {
        case 'ok': return 'bg-green-100 dark:bg-green-900 text-green-800 dark:text-green-200';
        case 'warn':
        case 'degraded': return 'bg-amber-100 dark:bg-amber-900 text-amber-800 dark:text-amber-200';
        case 'fail': return 'bg-red-100 dark:bg-red-900 text-red-800 dark:text-red-200';
        case 'skip': return 'bg-gray-100 dark:bg-gray-700 text-gray-600 dark:text-gray-300';
        case 'disabled': return 'bg-slate-200 dark:bg-slate-700 text-slate-700 dark:text-slate-200';
        default: return 'bg-gray-100 dark:bg-gray-700 text-gray-700 dark:text-gray-300';
    }
}

/** Human label for the overall report status. */
export function overallLabel(s) {
    switch (normStatus(s)) {
        case 'ok': return 'All services OK';
        case 'warn':
        case 'degraded': return 'Degraded';
        case 'fail': return 'Failing';
        case 'skip': return 'Skipped';
        case 'disabled': return 'Disabled';
        default: return 'Unknown';
    }
}

/** The deployment checks array, whichever key the report uses. */
export function deploymentChecks(report) {
    if (!report) return [];
    let list = report.deployment || report.checks || report.services || [];
    return Array.isArray(list) ? list : [];
}

/**
 * Deployment rows in the design's fixed order (unknown extra names appended in report order). Only rows
 * present in the report are returned — a missing `vectors` row (non-/System admin) stays missing.
 */
export function buildRows(report) {
    let checks = deploymentChecks(report).filter(c => c && c.name);
    let rank = n => { let i = DEPLOYMENT_ORDER.indexOf(String(n)); return i < 0 ? DEPLOYMENT_ORDER.length : i; };
    return checks
        .map((c, i) => ({ c, i }))
        .sort((a, b) => (rank(a.c.name) - rank(b.c.name)) || (a.i - b.i))
        .map(x => x.c);
}

/** Connection rows from a report or from the GET /connections body (array or {connections:[]}). */
export function buildConnectionRows(body) {
    if (!body) return [];
    if (Array.isArray(body)) return body.filter(Boolean);
    return Array.isArray(body.connections) ? body.connections.filter(Boolean) : [];
}

export function isRedacted(check) {
    return !!(check && (check.urlRedacted || (check.target && check.target.urlRedacted)));
}

/** URL cell text: the target URL, or "configured in /System" when the server redacted it. */
export function urlText(check) {
    if (isRedacted(check)) return 'configured in /System';
    let t = check && check.target;
    return (t && t.url) ? String(t.url) : '';
}

export function latencyText(ms) {
    if (ms === null || ms === undefined || ms === '' || isNaN(Number(ms))) return '';
    return Math.round(Number(ms)) + ' ms';
}

export function formatDate(ms) {
    if (ms === null || ms === undefined || ms === 0 || ms === '') return '';
    let d = new Date(typeof ms === 'number' ? ms : (isNaN(Number(ms)) ? ms : Number(ms)));
    return isNaN(d.getTime()) ? String(ms) : d.toLocaleString();
}

/** "Used by" cell: referencedBy may be strings or {name}/{objectId} records. */
export function usedByText(conn) {
    let refs = conn && (conn.referencedBy || conn.usedBy);
    if (!Array.isArray(refs) || !refs.length) return '';
    return refs.map(r => (r && typeof r === 'object') ? (r.name || r.objectId || ('#' + r.id)) : String(r)).join(', ');
}

/** The incomplete banner's list: undetermined may be strings or {name, objectId, id, reason}. */
export function undeterminedNames(report) {
    let u = report && report.undetermined;
    if (!Array.isArray(u)) return [];
    return u.map(x => (x && typeof x === 'object') ? (x.name || x.objectId || (x.id !== undefined ? '#' + x.id : '')) : String(x)).filter(Boolean);
}

export function hasApiKeyText(conn) {
    if (!conn || conn.hasApiKey === undefined || conn.hasApiKey === null) return '';
    return conn.hasApiKey ? 'set' : 'none';
}

/** Detail cell text, including the bounded:false note. Never anything but what the server sent. */
export function detailText(check) {
    if (!check) return '';
    let parts = [];
    if (check.detail) parts.push(String(check.detail));
    else if (check.reason) parts.push(String(check.reason));
    if (check.bounded === false) parts.push('(unbounded: this check may wait past its timeout)');
    return parts.join(' ');
}

/**
 * Map a rejected m.request to the message shown to the admin. 403 / 409 keep the view's own wording; otherwise the
 * server's {error} sentence wins (a 400 may be "Unknown check name" or a body the method could not parse), and a
 * body with no JSON (a Tomcat / nginx HTML page) becomes a short status line, never the markup (core/requestError.js).
 */
export function errorText(e, fallback) {
    let code = e && typeof e === 'object' ? e.code : undefined;
    if (code === 403) return MSG_FORBIDDEN;
    if (code === 409) return MSG_BUSY;
    let s = serverErrorText(e);
    if (s) return s;
    if (code === 404) return 'Not found or not readable';
    if (code === 401) return 'Not signed in';
    return requestErrorText(e, fallback);
}

/** The switch state for `name` from a normalized switch list: true / false, or undefined when unknown. */
export function switchEnabled(switches, name) {
    if (!Array.isArray(switches) || !name) return undefined;
    let s = switches.find(x => x && x.name === name);
    return s ? !!s.enabled : undefined;
}

/**
 * A row's Test / Deep are disabled when the server reported it `disabled`, or when the switch governing it is
 * known to be off (the server would only answer `disabled` again).
 */
export function isRowDisabled(check, switches) {
    if (check && normStatus(check.status) === 'disabled') return true;
    let sw = check ? switchForCheck(check.name) : null;
    return sw ? switchEnabled(switches, sw) === false : false;
}

/**
 * Switch-only rows: reported switches with no deployment check row of the same name (llm, voice.stt). Built only
 * from what the server reported, so an absent switch list yields no rows.
 */
export function switchOnlyRows(report, switches) {
    if (!Array.isArray(switches) || !switches.length) return [];
    let names = new Set(deploymentChecks(report).filter(c => c && c.name).map(c => String(c.name)));
    return switches.filter(s => s && s.name && !names.has(s.name));
}

/**
 * Map a rejected toggle to its message (403 names the /System restriction). The PUT answers 400 for two different
 * reasons — a name outside the seven ("Unknown service name") and a body it could not read as {"enabled": bool},
 * which the server checks first — so a 400 shows the server's own sentence rather than assuming the name.
 */
export function switchErrorText(e) {
    let code = e && typeof e === 'object' ? e.code : undefined;
    if (code === 403) return MSG_SWITCH_FORBIDDEN;
    let s = serverErrorText(e);
    if (s) return s;
    return requestErrorText(e, 'Could not change the switch.');
}

/** Merge one probe result over an existing row, keeping the row's descriptive fields. */
export function mergeResult(row, result) {
    if (!result || typeof result !== 'object') return row;
    return Object.assign({}, row || {}, result);
}

// ── State ───────────────────────────────────────────────────────────

let state = freshState();

function freshState() {
    return {
        report: null,
        connections: [],
        loading: false,
        running: false,
        error: null,
        deep: false,
        busy: {},       // key ('svc:<name>' | 'conn:<objectId>') -> 'test' | 'deep'
        rowError: {},   // same keys -> message
        pageIndex: null,        // last page index dry-run result
        pageIndexBusy: false,
        pageIndexError: null,
        switches: null,         // normalized [{name, enabled}] from GET /services or report.switches; null = unknown
        canToggle: false,       // /System administrator (GET /rest/admin/scope allOrganizationsAllowed)
        switchBusy: {},         // name -> true while a PUT is in flight
        switchError: {}         // name -> message
    };
}

/** Test hooks: reset / read / seed the module state. */
export function resetState() { state = freshState(); }
export function getState() { return state; }
export function setReport(report) {
    state.report = report || null;
    state.connections = buildConnectionRows(report);
    let sw = report ? normalizeSwitches(report.switches) : null;
    if (sw) state.switches = sw;
}
export function setSwitches(body, canToggle) {
    state.switches = normalizeSwitches(body);
    if (canToggle !== undefined) state.canToggle = !!canToggle;
}

function isAdmin() {
    let ctx = page.context && page.context();
    return !!(ctx && ctx.roles && ctx.roles.admin);
}

// ── API ─────────────────────────────────────────────────────────────

export async function loadLast() {
    state.loading = true;
    state.error = null;
    m.redraw();
    try {
        let r = await serviceStatusClient.last();
        setReport(r);
        if (!r || !Array.isArray(r.connections)) {
            state.connections = buildConnectionRows(await serviceStatusClient.connections());
        }
    } catch (e) {
        state.error = errorText(e, 'Could not load the service status.');
    }
    state.loading = false;
    m.redraw();
}

export async function runCheck(deep) {
    if (state.running) return;
    state.running = true;
    state.error = null;
    m.redraw();
    try {
        let r = await serviceStatusClient.run(!!deep);
        setReport(r);
        if (!r || !Array.isArray(r.connections)) {
            state.connections = buildConnectionRows(await serviceStatusClient.connections());
        }
    } catch (e) {
        state.error = errorText(e, 'The status run failed.');
    }
    state.running = false;
    m.redraw();
}

export async function testConnection(objectId, deep) {
    let key = 'conn:' + objectId;
    if (state.busy[key]) return;
    state.busy[key] = deep ? 'deep' : 'test';
    delete state.rowError[key];
    m.redraw();
    try {
        let r = await serviceStatusClient.testConnection(objectId, !!deep);
        state.connections = state.connections.map(c => (c && c.objectId === objectId) ? mergeResult(c, r) : c);
    } catch (e) {
        state.rowError[key] = errorText(e, 'Test failed.');
    }
    delete state.busy[key];
    m.redraw();
}

export async function testServer(name, deep) {
    let key = 'svc:' + name;
    if (state.busy[key]) return;
    state.busy[key] = deep ? 'deep' : 'test';
    delete state.rowError[key];
    m.redraw();
    try {
        let r = await serviceStatusClient.testServer(name, !!deep);
        if (state.report) {
            let field = state.report.deployment ? 'deployment' : (state.report.checks ? 'checks' : (state.report.services ? 'services' : 'deployment'));
            let list = deploymentChecks(state.report);
            state.report = Object.assign({}, state.report, {
                [field]: list.map(c => (c && c.name === name) ? mergeResult(c, r) : c)
            });
        }
    } catch (e) {
        state.rowError[key] = errorText(e, 'Test failed.');
    }
    delete state.busy[key];
    m.redraw();
}

/**
 * Load the switch list and whether the caller may toggle. Separate from loadLast so neither call can fail the
 * report; a failure (an older server without the route, a 403) leaves the switches unknown and the toggles hidden.
 */
export async function loadSwitches() {
    let [sw, scope] = await Promise.all([
        serviceStatusClient.getServiceSwitches().catch(() => null),
        systemAdminClient.scope().catch(() => null)
    ]);
    let norm = normalizeSwitches(sw);
    if (norm) state.switches = norm;
    state.canToggle = !!(scope && scope.allOrganizationsAllowed === true);
    m.redraw();
}

/** Turn one switch on/off, then re-run the (non-deep) report so every row reflects it. */
export async function toggleSwitch(name, enabled) {
    if (!name || state.switchBusy[name]) return;
    state.switchBusy[name] = true;
    delete state.switchError[name];
    m.redraw();
    let ok = false;
    try {
        let r = await serviceStatusClient.setServiceEnabled(name, !!enabled);
        let en = (r && typeof r === 'object' && r.enabled !== undefined) ? !!r.enabled : !!enabled;
        let list = Array.isArray(state.switches) ? state.switches.slice() : [];
        let i = list.findIndex(s => s && s.name === name);
        if (i >= 0) list[i] = Object.assign({}, list[i], { enabled: en });
        else list.push({ name: name, enabled: en });
        state.switches = normalizeSwitches(list);
        ok = true;
    } catch (e) {
        state.switchError[name] = switchErrorText(e);
    }
    delete state.switchBusy[name];
    m.redraw();
    if (ok) await runCheck(false);
}

/** Optional page index dry run — opt-in only, never part of Run (each run makes real LLM calls). */
export async function testPageIndex() {
    if (state.pageIndexBusy) return;
    state.pageIndexBusy = true;
    state.pageIndexError = null;
    m.redraw();
    try {
        state.pageIndex = await serviceStatusClient.testPageIndex();
    } catch (e) {
        state.pageIndexError = errorText(e, 'The page index test failed.');
    }
    state.pageIndexBusy = false;
    m.redraw();
}

// ── Rendering ───────────────────────────────────────────────────────

function chip(s, attrs) {
    return m('span', Object.assign({ class: 'text-xs px-1.5 py-0.5 rounded font-mono ' + statusClass(s), 'data-status': normStatus(s) }, attrs || {}),
        normStatus(s).toUpperCase());
}

function rowButton(label, icon, onclick, opts) {
    let busy = !!opts.busy;
    return m('button', {
        'data-testid': opts.testid,
        class: 'inline-flex items-center gap-1 px-2 py-1 rounded text-xs font-medium '
            + (busy || opts.disabled ? 'bg-blue-400 text-white opacity-70 cursor-not-allowed' : 'bg-blue-600 text-white hover:bg-blue-700'),
        disabled: busy || !!opts.disabled,
        onclick: (busy || opts.disabled) ? null : onclick
    }, [
        m('span', { class: 'material-symbols-outlined' + (busy ? ' animate-spin' : ''), style: 'font-size:14px' }, busy ? 'progress_activity' : icon),
        label
    ]);
}

/** On/Off control for one switch: a checkbox, enabled for /System admins only. */
function switchCell(name) {
    let en = switchEnabled(state.switches, name);
    if (en === undefined) return null;
    let busy = !!state.switchBusy[name];
    let readOnly = !state.canToggle;
    return m('div', { class: 'whitespace-nowrap' }, [
        m('label', {
            class: 'inline-flex items-center gap-1 ' + (readOnly || busy ? 'opacity-70 cursor-not-allowed' : 'cursor-pointer'),
            title: readOnly ? MSG_SWITCH_READONLY : (serviceLabel(name) + (en ? ': on — click to turn off' : ': off — click to turn on'))
        }, [
            m('input', {
                type: 'checkbox',
                role: 'switch',
                'data-testid': 'svc-switch-' + name,
                'data-enabled': en ? 'true' : 'false',
                'aria-checked': en ? 'true' : 'false',
                'aria-label': serviceLabel(name),
                checked: en,
                disabled: readOnly || busy,
                onchange: (readOnly || busy) ? null : (e) => toggleSwitch(name, !!e.target.checked)
            }),
            m('span', { class: 'text-xs font-medium ' + (en ? 'text-green-700 dark:text-green-300' : 'text-slate-600 dark:text-slate-300') },
                busy ? '…' : (en ? 'On' : 'Off'))
        ]),
        state.switchError[name] ? m('div', { class: 'text-red-700 dark:text-red-300', 'data-testid': 'svc-switch-error-' + name }, state.switchError[name]) : null
    ]);
}

function errorBox(msg, testid) {
    return msg ? m('div', { 'data-testid': testid, class: 'p-2 rounded text-sm bg-red-200 text-black dark:bg-red-700 dark:text-white' }, msg) : null;
}

const TH = 'py-1 pr-2';
const TD = 'py-1 pr-2 align-top';

function header() {
    let r = state.report;
    let undetermined = undeterminedNames(r);
    return m('div', { class: 'space-y-3' }, [
        m('div', { class: 'flex flex-wrap items-center gap-3' }, [
            m('h1', { class: 'text-2xl font-bold text-gray-800 dark:text-white' }, 'Service Status'),
            r ? m('span', { 'data-testid': 'svc-overall', 'data-status': normStatus(r.status),
                class: 'text-sm px-2 py-0.5 rounded font-medium ' + statusClass(r.status) }, overallLabel(r.status)) : null
        ]),
        m('div', { class: 'flex flex-wrap items-center gap-4 text-sm text-gray-700 dark:text-gray-300' }, [
            m('span', { 'data-testid': 'svc-checked-at' }, r && r.checkedAt ? 'Last checked ' + formatDate(r.checkedAt) : 'Not checked yet'),
            m('label', { class: 'flex items-center gap-1 cursor-pointer' }, [
                m('input', { type: 'checkbox', id: 'serviceStatusDeep', checked: state.deep, onchange: e => { state.deep = !!e.target.checked; } }),
                'Deep (one real request per check, 30 s timeout)'
            ]),
            m('button', {
                id: 'serviceStatusRun',
                class: 'inline-flex items-center gap-2 px-3 py-2 rounded text-sm font-medium '
                    + (state.running ? 'bg-blue-400 text-white opacity-70 cursor-not-allowed' : 'bg-blue-600 text-white hover:bg-blue-700'),
                disabled: state.running,
                onclick: state.running ? null : () => runCheck(state.deep)
            }, [
                m('span', { class: 'material-symbols-outlined' + (state.running ? ' animate-spin' : ''), style: 'font-size:18px' }, state.running ? 'progress_activity' : 'play_arrow'),
                'Run'
            ])
        ]),
        m('p', { 'data-testid': 'svc-propagation', class: 'text-xs text-gray-500 dark:text-gray-400' }, (r && r.propagation) ? String(r.propagation) : DEFAULT_PROPAGATION),
        (r && r.complete === false) ? m('div', {
            'data-testid': 'svc-incomplete',
            class: 'p-3 rounded text-sm bg-amber-50 dark:bg-amber-900/30 border border-amber-200 dark:border-amber-800 text-amber-800 dark:text-amber-200'
        }, [
            m('div', { class: 'font-medium' }, 'Incomplete view: some referenced connections could not be read by you, so their status is undetermined.'),
            undetermined.length ? m('div', { 'data-testid': 'svc-undetermined' }, 'Undetermined: ' + undetermined.join(', ')) : null
        ]) : null,
        errorBox(state.error, 'svc-error')
    ]);
}

function deploymentTable() {
    let rows = buildRows(state.report);
    let swOnly = switchOnlyRows(state.report, state.switches);
    return m('div', { class: 'p-4 rounded-lg bg-white dark:bg-gray-900 border border-gray-200 dark:border-gray-700 space-y-2' }, [
        m('h2', { class: 'text-lg font-semibold text-gray-800 dark:text-white' }, 'Deployment services'),
        (!rows.length && !swOnly.length) ? m('div', { class: 'text-sm text-gray-500 dark:text-gray-400' }, state.loading ? 'Loading…' : 'No deployment checks reported. Press Run.') :
        m('div', { class: 'overflow-x-auto' }, m('table', { id: 'serviceStatusDeployment', class: 'w-full text-xs' }, [
            m('thead', m('tr', { class: 'text-left text-gray-500 dark:text-gray-400 border-b border-gray-200 dark:border-gray-700' }, [
                m('th', { class: TH }, 'Service'),
                m('th', { class: TH }, 'Status'),
                m('th', { class: TH }, 'Switch'),
                m('th', { class: TH }, 'Type'),
                m('th', { class: TH }, 'URL'),
                m('th', { class: TH }, 'Detail'),
                m('th', { class: TH }, 'Latency'),
                m('th', { class: TH }, '')
            ])),
            m('tbody', rows.map(c => {
                let key = 'svc:' + c.name;
                let busy = state.busy[key];
                let t = c.target || {};
                let off = isRowDisabled(c, state.switches);
                return m('tr', { key: c.name, 'data-testid': 'svc-row-' + c.name, class: 'border-b border-gray-100 dark:border-gray-800' }, [
                    m('td', { class: TD + ' font-mono' }, c.name),
                    m('td', { class: TD, 'data-testid': 'svc-status-' + c.name, 'data-status': normStatus(c.status) }, chip(c.status)),
                    m('td', { class: TD }, c.name === switchForCheck(c.name) ? switchCell(c.name) : null),
                    m('td', { class: TD + ' font-mono' }, t.type || c.type || ''),
                    m('td', { class: TD + ' font-mono break-all', 'data-testid': 'svc-url-' + c.name }, urlText(c)),
                    m('td', { class: TD + ' break-words', 'data-testid': 'svc-detail-' + c.name }, [
                        detailText(c),
                        state.rowError[key] ? m('div', { class: 'text-red-700 dark:text-red-300', 'data-testid': 'svc-error-' + c.name }, state.rowError[key]) : null
                    ]),
                    m('td', { class: TD + ' whitespace-nowrap' }, latencyText(c.latencyMs)),
                    m('td', { class: TD + ' whitespace-nowrap space-x-1' }, [
                        rowButton('Test', 'network_check', () => testServer(c.name, false), { busy: busy === 'test', disabled: !!busy || off, testid: 'svc-test-' + c.name }),
                        rowButton('Deep', 'troubleshoot', () => testServer(c.name, true), { busy: busy === 'deep', disabled: !!busy || off, testid: 'svc-deep-' + c.name })
                    ])
                ]);
            }).concat(swOnly.map(s => m('tr', { key: 'switch:' + s.name, 'data-testid': 'svc-row-' + s.name, 'data-switch-only': 'true', class: 'border-b border-gray-100 dark:border-gray-800' }, [
                m('td', { class: TD + ' font-mono' }, s.name),
                m('td', { class: TD, 'data-testid': 'svc-status-' + s.name, 'data-status': s.enabled ? 'unknown' : 'disabled' },
                    s.enabled ? m('span', { class: 'text-gray-400' }, 'not checked') : chip('disabled')),
                m('td', { class: TD }, switchCell(s.name)),
                m('td', { class: TD }, ''),
                m('td', { class: TD }, ''),
                m('td', { class: TD + ' break-words', 'data-testid': 'svc-detail-' + s.name },
                    serviceLabel(s.name) + ' — switch only, no deployment check' + (s.name === 'llm' ? '; test LLM connections in the table below.' : '.')),
                m('td', { class: TD }, ''),
                m('td', { class: TD }, '')
            ]))))
        ]))
    ]);
}

function connectionTable() {
    let rows = state.connections;
    return m('div', { class: 'p-4 rounded-lg bg-white dark:bg-gray-900 border border-gray-200 dark:border-gray-700 space-y-2' }, [
        m('h2', { class: 'text-lg font-semibold text-gray-800 dark:text-white' }, 'Connections'),
        !rows.length ? m('div', { class: 'text-sm text-gray-500 dark:text-gray-400' }, state.loading ? 'Loading…' : 'No readable connections.') :
        m('div', { class: 'overflow-x-auto' }, m('table', { id: 'serviceStatusConnections', class: 'w-full text-xs' }, [
            m('thead', m('tr', { class: 'text-left text-gray-500 dark:text-gray-400 border-b border-gray-200 dark:border-gray-700' }, [
                m('th', { class: TH }, 'Name'),
                m('th', { class: TH }, 'Group'),
                m('th', { class: TH }, 'Dialect'),
                m('th', { class: TH }, 'Upstream'),
                m('th', { class: TH }, 'API key'),
                m('th', { class: TH }, 'Used by'),
                m('th', { class: TH }, 'Status'),
                m('th', { class: TH }, 'Detail'),
                m('th', { class: TH }, 'Latency'),
                m('th', { class: TH }, '')
            ])),
            m('tbody', rows.map(c => {
                let oid = c.objectId;
                let key = 'conn:' + oid;
                let busy = state.busy[key];
                let off = normStatus(c.status) === 'disabled';
                return m('tr', { key: oid || c.name, 'data-testid': 'conn-row-' + oid, class: 'border-b border-gray-100 dark:border-gray-800' }, [
                    m('td', { class: TD }, c.name || ''),
                    m('td', { class: TD + ' font-mono' }, c.groupPath || c.group || ''),
                    m('td', { class: TD + ' font-mono' }, c.dialect ? String(c.dialect).toUpperCase() : ''),
                    m('td', { class: TD + ' font-mono' }, c.upstream ? String(c.upstream).toUpperCase() : ''),
                    m('td', { class: TD, 'data-testid': 'conn-key-' + oid }, hasApiKeyText(c)),
                    m('td', { class: TD }, usedByText(c)),
                    m('td', { class: TD, 'data-testid': 'conn-status-' + oid, 'data-status': normStatus(c.status) }, c.status ? chip(c.status) : m('span', { class: 'text-gray-400' }, 'not tested')),
                    m('td', { class: TD + ' break-words', 'data-testid': 'conn-detail-' + oid }, [
                        detailText(c),
                        state.rowError[key] ? m('div', { class: 'text-red-700 dark:text-red-300', 'data-testid': 'conn-error-' + oid }, state.rowError[key]) : null
                    ]),
                    m('td', { class: TD + ' whitespace-nowrap' }, latencyText(c.latencyMs)),
                    m('td', { class: TD + ' whitespace-nowrap space-x-1' }, [
                        rowButton('Test', 'network_check', () => testConnection(oid, false), { busy: busy === 'test', disabled: !!busy || !oid || off, testid: 'conn-test-' + oid }),
                        rowButton('Deep', 'troubleshoot', () => testConnection(oid, true), { busy: busy === 'deep', disabled: !!busy || !oid || off, testid: 'conn-deep-' + oid })
                    ])
                ]);
            }))
        ]))
    ]);
}

function pageIndexPanel() {
    let r = state.pageIndex;
    let steps = (r && Array.isArray(r.steps)) ? r.steps : [];
    return m('div', { id: 'serviceStatusPageIndex', class: 'p-4 rounded-lg bg-white dark:bg-gray-900 border border-gray-200 dark:border-gray-700 space-y-2' }, [
        m('div', { class: 'flex flex-wrap items-center gap-3' }, [
            m('h2', { class: 'text-lg font-semibold text-gray-800 dark:text-white' }, 'Page index (optional test)'),
            r ? m('span', { 'data-testid': 'pi-status' }, chip(r.status)) : null,
            rowButton('Run test', 'account_tree', testPageIndex, { busy: state.pageIndexBusy, testid: 'pi-run' })
        ]),
        m('p', { class: 'text-xs text-gray-500 dark:text-gray-400' },
            'Dry run of the page index pipeline: resolves the shared contentAnalysis chat config, then makes one table-of-contents call, one summary call and one embedding over a built-in sample. Nothing is saved. Takes up to a few minutes on a local model.'),
        r && r.model ? m('div', { class: 'text-xs text-gray-700 dark:text-gray-300', 'data-testid': 'pi-config' },
            'Config: ' + (r.chatConfig || 'contentAnalysis') + ' · model ' + r.model + (r.elapsedMs != null ? ' · ' + latencyText(r.elapsedMs) : '')) : null,
        (r && r.detail) ? m('div', { class: 'text-xs text-gray-700 dark:text-gray-300', 'data-testid': 'pi-detail' }, String(r.detail)) : null,
        steps.length ? m('table', { class: 'w-full text-xs', 'data-testid': 'pi-steps' }, [
            m('thead', m('tr', { class: 'text-left text-gray-500 dark:text-gray-400 border-b border-gray-200 dark:border-gray-700' }, [
                m('th', { class: TH }, 'Step'), m('th', { class: TH }, 'Status'), m('th', { class: TH }, 'Detail'), m('th', { class: TH }, 'Time')
            ])),
            m('tbody', steps.map(s => m('tr', { key: s.step, 'data-testid': 'pi-step-' + s.step, class: 'border-b border-gray-100 dark:border-gray-800' }, [
                m('td', { class: TD + ' font-mono' }, s.step),
                m('td', { class: TD }, chip(s.status)),
                m('td', { class: TD + ' break-words' }, s.detail || ''),
                m('td', { class: TD + ' whitespace-nowrap' }, latencyText(s.ms))
            ])))
        ]) : null,
        errorBox(state.pageIndexError, 'pi-error')
    ]);
}

/** The panel body (exported so tests can render it without the route/layout). */
export function renderPanel() {
    if (!isAdmin()) {
        return m('div', { class: 'max-w-5xl mx-auto p-6' }, [
            m('div', {
                'data-testid': 'svc-forbidden',
                class: 'p-4 rounded-lg bg-amber-50 dark:bg-amber-900/30 border border-amber-200 dark:border-amber-800 text-amber-800 dark:text-amber-200 text-sm'
            }, MSG_FORBIDDEN + '.')
        ]);
    }
    return m('div', { id: 'serviceStatusPanel', class: 'max-w-6xl mx-auto p-6 space-y-6' }, [
        header(),
        deploymentTable(),
        connectionTable(),
        pageIndexPanel()
    ]);
}

export const serviceStatusView = {
    oninit: function () {
        let deep = state.deep;
        resetState();
        state.deep = deep;
        if (isAdmin()) { loadLast(); loadSwitches(); }
    },
    view: function () {
        return renderPanel();
    }
};

export default serviceStatusView;
