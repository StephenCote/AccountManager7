/**
 * Readable text for a rejected m.request (Mithril 2.2.8, node_modules/mithril/request/request.js): the rejection
 * is an Error whose `message` is the RAW response text, `code` the HTTP status, and `response` the parsed JSON body
 * or null when the body was not JSON. There is no `e.error`.
 *
 * So a REST method's own refusal ({"error": "..."}, e.g. a 400 for a body it could not parse) arrives as
 * e.response.error, while a container- or proxy-generated page (Tomcat's HTML error report, nginx's 502/504 page)
 * arrives as e.response === null with the whole HTML document in e.message. This module prefers the server's
 * sentence and never shows a markup page or a raw JSON string as the message.
 *
 * Dependency-free on purpose: am7client.js, pageClient.js and the feature views all import it.
 */

const MAX_TEXT = 300;

function trimText(s) {
    s = String(s).trim();
    return s.length > MAX_TEXT ? s.substring(0, MAX_TEXT) + '…' : s;
}

/** True when `s` looks like a markup page (Tomcat / nginx error report) rather than a sentence. */
export function looksLikeMarkup(s) {
    if (typeof s !== 'string') return false;
    let t = s.trim().toLowerCase();
    return t.startsWith('<!doctype') || t.startsWith('<html') || t.startsWith('<?xml') || /<(body|head|title|h1)[\s>]/.test(t);
}

function parseJsonObject(s) {
    if (typeof s !== 'string') return null;
    let t = s.trim();
    if (!t || t.charAt(0) !== '{') return null;
    try { return JSON.parse(t); } catch (e) { return null; }
}

/** The server's own `error` (or `message`) sentence from a rejection, or null when the body carried none. */
export function serverErrorText(e) {
    if (!e || typeof e !== 'object') return null;
    // Callers (and older Mithril) may attach the body's fields to the Error itself.
    if (typeof e.error === 'string' && e.error.trim()) return trimText(e.error);
    let bodies = [e.response, parseJsonObject(e.message)];
    for (let b of bodies) {
        if (b && typeof b === 'object') {
            if (typeof b.error === 'string' && b.error.trim()) return trimText(b.error);
            if (typeof b.message === 'string' && b.message.trim()) return trimText(b.message);
        }
    }
    return null;
}

/** Generic wording for a status that carried no usable sentence. */
export function statusText(code) {
    if (code === 400) return 'The server rejected the request as malformed (HTTP 400).';
    if (code === 401) return 'Not signed in (HTTP 401).';
    if (code === 403) return 'Not permitted (HTTP 403).';
    if (code === 404) return 'Not found (HTTP 404).';
    if (code === 409) return 'Conflict: the operation is already in progress (HTTP 409).';
    if (code === 502 || code === 504) return 'The server did not respond in time (HTTP ' + code + ').';
    if (code >= 500) return 'Server error (HTTP ' + code + '); the server returned no details.';
    if (code > 0) return 'Request failed (HTTP ' + code + ').';
    return null;
}

/**
 * The message to show for a rejected request: the server's sentence, else a short status line, else the rejection's
 * own message when it is plain text (a network / timeout Error), else `fallback`.
 */
export function requestErrorText(e, fallback) {
    if (typeof e === 'string') return looksLikeMarkup(e) ? (fallback || 'Request failed.') : trimText(e);
    let s = serverErrorText(e);
    if (s) return s;
    let code = (e && typeof e === 'object' && typeof e.code === 'number') ? e.code : 0;
    let st = statusText(code);
    if (st) return st;
    let msg = e && typeof e === 'object' ? e.message : null;
    if (typeof msg === 'string' && msg.trim() && !looksLikeMarkup(msg) && !parseJsonObject(msg)) return trimText(msg);
    return fallback || 'Request failed.';
}
