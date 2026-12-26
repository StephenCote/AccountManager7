/**
 * llmActivity — "is an LLM call of mine running right now?" for chrome that lives outside the feature
 * doing the work (the top menu's quick-chat icon pulses on it).
 *
 * Features register a probe (a function returning true while busy) instead of calling begin/end at every
 * state change: chat.js flips pending/streaming in a dozen places, and a probe cannot miss one. A light
 * timer re-reads the probes and, only when the overall answer CHANGES, bumps `version()` and redraws —
 * router.js NavGuard passes nav redraws through only when topMenu.menuVersion() changes, which folds this in.
 *
 * Scope: this browser's own work only (no server polling). The server's /rest/chat/llm/active is
 * process-wide, not per-user, so it is deliberately not used here.
 *
 * Dependency-free apart from mithril so the eagerly-loaded top menu can import it without pulling a
 * lazily-loaded feature in.
 */
import m from 'mithril';

const POLL_MS = 400;

let probes = {};
let version = 0;
let lastActive = false;
let timer = null;

function readActive() {
    return Object.keys(probes).some(function (k) {
        try { return !!probes[k](); } catch (e) { return false; }
    });
}

function tick() {
    let a = readActive();
    if (a !== lastActive) {
        lastActive = a;
        version++;
        m.redraw();
    }
}

function ensureTimer() {
    if (timer || typeof setInterval === 'undefined') return;
    timer = setInterval(tick, POLL_MS);
    if (timer && typeof timer.unref === 'function') timer.unref();
}

const llmActivity = {
    /** Register (or replace) a named probe; `fn()` returns true while that source is busy. */
    register: function (name, fn) {
        probes[name] = fn;
        ensureTimer();
        tick();
    },
    unregister: function (name) {
        delete probes[name];
        tick();
    },
    /** Current answer, read live (not the last ticked value). */
    isActive: readActive,
    /** Changes whenever the ticked active state flips. */
    version: function () { return version; },
    /** Test hook: re-read now. */
    refresh: tick
};

export { llmActivity };
export default llmActivity;
