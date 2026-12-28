// modelDetect.js — "Detect from Model" for chat configs (2026-12-28).
//
// POST /rest/chat/model/detect asks the config's connection what the server knows about the model: its context
// window and, for Ollama, the Modelfile's sampling defaults (the publisher's recommended temperature/top_p/...).
//
// How detection and presets combine (both, never one-or-the-other):
//   - the model's window is a CEILING: num_ctx is never set above it, and max_tokens stays at most half the window
//     (and under a reported output limit) so the prompt has room — clampToModel, the same rule as the server's
//     ModelCapabilityUtil.clampNumCtx / clampMaxTokens (the setup wizard's library seed applies it server-side);
//   - a task preset (General Chat, RPG, Content Analysis, ...) still chooses the style and how much of that window
//     the task wants; applied after a detect it is clamped, not replaced;
//   - "Model defaults" is one more choice beside the presets: the model's own sampling plus its full window.
import m from 'mithril';
import { applicationPath } from './config.js';

/** olio.llm.chatOptions num_ctx maxValue. */
export const NUM_CTX_MAX = 131072;

/** chatOptions fields a detect result may set. */
export const OPTION_KEYS = ['temperature', 'top_p', 'top_k', 'min_p', 'repeat_penalty', 'repeat_last_n',
    'presence_penalty', 'frequency_penalty', 'seed', 'num_ctx', 'max_tokens'];

const REASONS = {
    model_missing: 'The server does not have this model.',
    unsupported: 'This connection type does not report model details.',
    no_info: 'The server answered without model details.',
    no_model: 'Enter a model name first.',
    no_connection: 'Pick a connection first.',
    not_configured: 'The connection has no server URL.',
    unreachable: 'The server could not be reached.',
    timeout: 'The server did not answer in time.',
    tls: 'The server\'s certificate was not accepted.',
    auth: 'The server refused the connection\'s credentials.',
    not_found: 'The connection was not found.',
    error: 'Model detection failed.'
};

/** Human text for a detect reason code. Pure. */
export function reasonText(reason) {
    if (!reason) return REASONS.error;
    if (REASONS[reason]) return REASONS[reason];
    if (/^http_\d+$/.test(reason)) return 'The server answered ' + reason.substring(5) + '.';
    return REASONS.error;
}

function idOf(v) {
    if (v === null || v === undefined || v === '') return null;
    let n = Number(v);
    return Number.isFinite(n) && n > 0 ? n : null;
}

/**
 * The request body for a chat config entity, or {error} when it cannot be detected yet. Pure.
 * entity.connection is the picker's object ({id, objectId, ...}) or a bare id.
 */
export function detectRequestBody(cfg) {
    if (!cfg) return { error: 'no_connection' };
    let model = typeof cfg.model === 'string' ? cfg.model.trim() : '';
    let conn = cfg.connection;
    let body = {};
    if (conn && typeof conn === 'object') {
        if (typeof conn.objectId === 'string' && conn.objectId) body.connectionObjectId = conn.objectId;
        else if (idOf(conn.id)) body.connectionId = idOf(conn.id);
    }
    else if (idOf(conn)) {
        body.connectionId = idOf(conn);
    }
    if (!body.connectionObjectId && !body.connectionId) return { error: 'no_connection' };
    if (!model) return { error: 'no_model' };
    body.model = model;
    if (typeof cfg.apiVersion === 'string' && cfg.apiVersion.trim()) body.apiVersion = cfg.apiVersion.trim();
    return body;
}

/** Call the server. Resolves to the detect payload, or {detected:false, reason} on any failure. */
export async function detectModel(cfg) {
    let body = detectRequestBody(cfg);
    if (body.error) return { detected: false, reason: body.error };
    try {
        return await m.request({
            method: 'POST',
            url: applicationPath + '/rest/chat/model/detect',
            withCredentials: true,
            body: body
        });
    }
    catch (err) {
        let code = err && err.code;
        return { detected: false, reason: code === 404 ? 'not_found' : (code ? 'http_' + code : 'error') };
    }
}

/** The model's usable window within the field range, or 0 when unknown. Pure. */
export function contextCeiling(caps) {
    let lim = caps && caps.detected ? Number(caps.contextLimit) || 0 : 0;
    return lim > 0 ? Math.min(lim, NUM_CTX_MAX) : 0;
}

/**
 * Clamp option values (a preset, or "model defaults") to a detect result. Returns a new object; values without a
 * detect (caps null / not detected) come back unchanged. Mirrors ModelCapabilityUtil.clampNumCtx/clampMaxTokens. Pure.
 */
export function clampToModel(values, caps) {
    let out = Object.assign({}, values);
    let ceil = contextCeiling(caps);
    if (ceil > 0 && Number(out.num_ctx) > ceil) out.num_ctx = ceil;
    let ctx = Number(out.num_ctx) || 0;
    if (out.max_tokens !== undefined) {
        let mt = Number(out.max_tokens) || 0;
        if (ceil > 0 && ctx > 0 && mt > Math.floor(ctx / 2)) mt = Math.floor(ctx / 2);
        let maxOut = caps && caps.detected ? Number(caps.maxOutput) || 0 : 0;
        if (maxOut > 0 && mt > maxOut) mt = maxOut;
        out.max_tokens = mt;
    }
    return out;
}

/**
 * "Model defaults": the model's own sampling (Modelfile) plus its full window, with the current answer budget kept
 * but fitted to that window. Null when nothing was detected. Pure.
 */
export function modelDefaults(caps, current) {
    if (!caps || !caps.detected) return null;
    let rec = Object.assign({}, caps.recommended || {});
    Object.keys(rec).forEach(function (k) { if (OPTION_KEYS.indexOf(k) === -1) delete rec[k]; });
    let cur = current || {};
    if (cur.max_tokens !== undefined && cur.max_tokens !== null) rec.max_tokens = Number(cur.max_tokens) || 0;
    if (rec.num_ctx === undefined && cur.num_ctx !== undefined) rec.num_ctx = Number(cur.num_ctx) || 0;
    return clampToModel(rec, caps);
}

function fmt(n) {
    return Number(n).toLocaleString('en-US');
}

/** One line describing a detect result, e.g. "qwen3:8b · 8.2B Q4_K_M · 40,960-token window". Pure. */
export function describeModel(caps) {
    if (!caps) return '';
    if (!caps.detected) return reasonText(caps.reason);
    let parts = [caps.model];
    let size = [caps.parameterSize, caps.quantization].filter(Boolean).join(' ');
    if (size) parts.push(size);
    let lim = Number(caps.contextLimit) || 0;
    if (lim > 0) {
        let w = fmt(lim) + '-token window';
        if (Number(caps.servingContext) > 0 && Number(caps.servingContext) !== lim) w += ' (server default ' + fmt(caps.servingContext) + ')';
        parts.push(w);
    }
    if (Number(caps.maxOutput) > 0) parts.push('max output ' + fmt(caps.maxOutput));
    return parts.join(' · ');
}

/** The [field, from, to] changes applying `values` to `current` would make (only chatOptions keys). Pure. */
export function changesFor(current, values) {
    let cur = current || {};
    let out = [];
    Object.keys(values || {}).forEach(function (k) {
        if (OPTION_KEYS.indexOf(k) === -1) return;
        let to = values[k];
        if (to === undefined || to === null) return;
        if (Number(cur[k]) !== Number(to)) out.push([k, cur[k], to]);
    });
    return out;
}

/** Write values onto a chatOptions form instance (entity + change tracking). Returns the keys set. */
export function applyToInstance(inst, values) {
    let set = [];
    if (!inst || !inst.entity) return set;
    Object.keys(values || {}).forEach(function (k) {
        if (OPTION_KEYS.indexOf(k) === -1 || values[k] === undefined || values[k] === null) return;
        inst.entity[k] = values[k];
        if (typeof inst.change === 'function') inst.change(k);
        set.push(k);
    });
    return set;
}

/** The owning chat config entity of a chatOptions sub-instance (views/object.js sets parentInst), or null. */
export function parentChatConfig(inst) {
    let p = inst && inst.parentInst;
    if (!p || !p.entity) return null;
    let schema = (p.model && p.model.name) || p.entity.schema;
    return schema === 'olio.llm.chatConfig' ? p.entity : null;
}
