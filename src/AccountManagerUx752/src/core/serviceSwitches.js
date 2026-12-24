/**
 * Deployment service switches (scratch/service-switches/plan.md; aiDocs/ServiceStatusDesign.md).
 *
 * Seven deployment-level on/off switches, each the boolean `enabled` on a /System `/Library/Connections`
 * system.connection record named after the service. Default OFF (fail-closed). The server is the only
 * authority: this module is pure, dependency-free data + parsing shared by the Service Status view, the
 * setup wizard, the generic connection editor and the 503 handlers. It must stay import-free so
 * core/setupSupport.js (and its tests) can use it without pulling in Mithril or the page client.
 *
 * A refused call answers 503 with the body {error, reason:"service_disabled", service}; `error` is a fixed,
 * URL-free sentence written by the server ("Image generation (SwarmUI) is turned off for this deployment.
 * A /System administrator can turn it on in Admin > Service Status."). The client shows that sentence
 * verbatim and only falls back to its own wording when the body carries none.
 */

/** The switch names, in display order. Mirrors ServerConfigUtil.SERVICE_NAMES. */
export const SERVICE_SWITCH_NAMES = ['llm', 'sd', 'face', 'tag', 'voice.tts', 'voice.stt', 'embedding'];

export const SERVICE_SWITCH_LABELS = {
    llm: 'LLM (chat, PictureBook, ChapBook, analysis)',
    sd: 'Image generation (SwarmUI)',
    face: 'Face analysis',
    tag: 'Image tagging',
    'voice.tts': 'Text to speech',
    'voice.stt': 'Speech to text',
    embedding: 'Embeddings (vector search, page index, memory search, summaries)'
};

export const SERVICE_DISABLED_REASON = 'service_disabled';

/** The /System organization path, and the directory the deployment records live in. */
export const SYSTEM_ORGANIZATION = '/System';
export const DEPLOYMENT_CONNECTION_GROUP = '/Library/Connections';

export function isServiceSwitchName(name) {
    return SERVICE_SWITCH_NAMES.indexOf(String(name)) >= 0;
}

export function serviceLabel(name) {
    return SERVICE_SWITCH_LABELS[name] || String(name || 'This service');
}

/** Lenient boolean: true / "true" / 1 / "on" are on; everything else (absent included) is off. */
function asBool(v) {
    if (v === true || v === 1) return true;
    if (typeof v === 'string') {
        let s = v.trim().toLowerCase();
        return s === 'true' || s === 'on' || s === '1';
    }
    return false;
}

/**
 * Normalize a switch list into [{name, enabled}] in SERVICE_SWITCH_NAMES order (unknown names appended in
 * input order). Accepts the documented array shape [{name, enabled}], a {name: bool} map, or either of
 * those wrapped as {switches: ...} / {services: ...}. Returns null when nothing usable was given, so a
 * caller can tell "no switch information" apart from "every switch off".
 */
export function normalizeSwitches(body) {
    if (body === null || body === undefined) return null;
    let src = body;
    if (!Array.isArray(src) && typeof src === 'object') {
        if (src.switches !== undefined) src = src.switches;
        else if (src.services !== undefined) src = src.services;
    }
    let list = [];
    if (Array.isArray(src)) {
        src.forEach(s => {
            if (s && typeof s === 'object' && s.name) list.push({ name: String(s.name), enabled: asBool(s.enabled) });
            else if (typeof s === 'string' && s) list.push({ name: s, enabled: false });
        });
    } else if (src && typeof src === 'object') {
        Object.keys(src).forEach(k => {
            let v = src[k];
            let en = (v && typeof v === 'object') ? asBool(v.enabled) : asBool(v);
            list.push({ name: k, enabled: en });
        });
    } else {
        return null;
    }
    if (!list.length) return null;
    let rank = n => { let i = SERVICE_SWITCH_NAMES.indexOf(n); return i < 0 ? SERVICE_SWITCH_NAMES.length : i; };
    return list
        .map((s, i) => ({ s, i }))
        .sort((a, b) => (rank(a.s.name) - rank(b.s.name)) || (a.i - b.i))
        .map(x => x.s);
}

/** The switch governing a deployment check row (embedding.config shares embedding's switch). */
export function switchForCheck(checkName) {
    let n = String(checkName || '');
    if (n === 'embedding.config') return 'embedding';
    return isServiceSwitchName(n) ? n : null;
}

// ── 503 service_disabled ────────────────────────────────────────────

function parseMaybeJson(v) {
    if (typeof v !== 'string') return v;
    let t = v.trim();
    if (!t || (t.charAt(0) !== '{')) return null;
    try { return JSON.parse(t); } catch (e) { return null; }
}

/**
 * Detect a service_disabled refusal in whatever the caller has: a parsed body, a JSON string, a fetch-style
 * Error carrying `body` (raw text) / `reason` / `service`, or a Mithril m.request rejection (`response` is the
 * parsed body, `message` the raw text). Returns {service, message} with the server's own `error` text, or null.
 */
export function serviceDisabledInfo(x) {
    if (x === null || x === undefined) return null;
    let candidates = [];
    if (typeof x === 'string') candidates.push(parseMaybeJson(x));
    else if (typeof x === 'object') {
        candidates.push(x);
        if (x.response !== undefined) candidates.push(parseMaybeJson(x.response));
        if (x.body !== undefined) candidates.push(parseMaybeJson(x.body));
        if (typeof x.message === 'string') candidates.push(parseMaybeJson(x.message));
    }
    for (let c of candidates) {
        if (c && typeof c === 'object' && c.reason === SERVICE_DISABLED_REASON) {
            let service = c.service ? String(c.service) : null;
            let message = (typeof c.error === 'string' && c.error.trim()) ? c.error
                : ((typeof c.serverMessage === 'string' && c.serverMessage.trim()) ? c.serverMessage : null);
            return { service, message: message || defaultDisabledMessage(service) };
        }
    }
    return null;
}

export function isServiceDisabled(x) {
    return serviceDisabledInfo(x) !== null;
}

/** Client wording, used only when the server sent no sentence of its own. */
export function defaultDisabledMessage(service) {
    return (service ? serviceLabel(service) : 'This service') + ' is turned off for this deployment. '
        + 'A /System administrator can turn it on in Admin > Service Status.';
}

/** The text to show for an error: the server's service_disabled sentence, else `fallback`. */
export function serviceDisabledMessage(x, fallback) {
    let info = serviceDisabledInfo(x);
    return info ? info.message : fallback;
}

// ── Generic connection editor ───────────────────────────────────────

/**
 * Is this system.connection one of the seven deployment switch records? Recognised as: organization /System
 * (the record's organizationPath when it carries one, else the signed-in organization — a record is only
 * editable from its own organization), group path /Library/Connections, and a name that is a switch name.
 * On every other connection `enabled` is inert (only ServerConfigUtil.load reads it), so the editor hides it.
 */
export function isDeploymentConnection(entity, currentOrganizationPath) {
    if (!entity || typeof entity !== 'object') return false;
    let org = entity.organizationPath || currentOrganizationPath || null;
    if (org !== SYSTEM_ORGANIZATION) return false;
    if (entity.groupPath !== DEPLOYMENT_CONNECTION_GROUP) return false;
    return isServiceSwitchName(entity.name);
}
