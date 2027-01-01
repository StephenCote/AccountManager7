/**
 * chatTimeline — pure helpers for the chat's episodic timeline (ChatWorkflowDesign §4.11 / §4.12).
 * No Mithril, no network: everything here is a function of the REST responses it is given, so it is unit-tested
 * in src/test/chatTimeline.test.js.
 *
 * Sources:
 *   GET /rest/chat/workflow/session/{chatRequestObjectId}               → session info; .gossip and .instance.lastTrace
 *   GET /rest/chat/workflow/session/{chatRequestObjectId}/interactions  → { messageCount, interactions[], relationship }
 */

/// Defaults used when the session carries a gossip block without a value (the memory.gossip step's own defaults).
export const GOSSIP_DEFAULT_THRESHOLD = 0.65;
export const GOSSIP_DEFAULT_MAX = 5;

/// Gossip settings of the session's resolved workflow (its memory.gossip step). Absent / malformed → disabled.
export function gossipSettings(info) {
    let g = info && info.gossip && typeof info.gossip === 'object' ? info.gossip : null;
    if (!g || g.enabled !== true) return { enabled: false, threshold: GOSSIP_DEFAULT_THRESHOLD, maxSuggestions: GOSSIP_DEFAULT_MAX };
    let t = Number(g.threshold);
    let n = parseInt(g.maxSuggestions, 10);
    return {
        enabled: true,
        threshold: Number.isFinite(t) ? t : GOSSIP_DEFAULT_THRESHOLD,
        maxSuggestions: Number.isFinite(n) && n > 0 ? n : GOSSIP_DEFAULT_MAX
    };
}

/// "N replies ago" for a timeline entry. 0 → "this reply"; missing / negative → "".
export function repliesAgoLabel(n) {
    if (n === null || n === undefined || n === '') return '';
    let v = parseInt(n, 10);
    if (!Number.isFinite(v) || v < 0) return '';
    if (v === 0) return 'this reply';
    return v + (v === 1 ? ' reply ago' : ' replies ago');
}

/// Normalized type group: 'positive' | 'negative' | 'neutral' (unknown → 'neutral'). Case-insensitive.
export function normalizeTypeGroup(group) {
    let g = String(group || '').toLowerCase();
    return g === 'positive' || g === 'negative' ? g : 'neutral';
}

/// Tailwind classes for the type badge colour cue of a type group.
export function typeGroupClass(group) {
    switch (normalizeTypeGroup(group)) {
        case 'positive': return 'bg-green-100 text-green-800 dark:bg-green-900/40 dark:text-green-300';
        case 'negative': return 'bg-red-100 text-red-800 dark:bg-red-900/40 dark:text-red-300';
        default: return 'bg-gray-100 text-gray-700 dark:bg-gray-800 dark:text-gray-300';
    }
}

/// Display label for an interaction type: the server may send BETRAY or betray; show it UPPERCASE.
export function typeLabel(type) {
    return String(type || '').toUpperCase();
}

/// Display label for an outcome enum (FAVORABLE / favorable → "favorable"); empty for unknown/none.
export function outcomeLabel(o) {
    let s = String(o || '').toLowerCase();
    if (!s || s === 'unknown' || s === 'none') return '';
    return s.replace(/_/g, ' ');
}

/// The /interactions response made safe to render. Anything unusable → an empty timeline.
export function normalizeTimeline(resp) {
    let out = { messageCount: 0, interactions: [], relationship: null };
    if (!resp || typeof resp !== 'object') return out;
    out.messageCount = parseInt(resp.messageCount, 10) || 0;
    out.interactions = Array.isArray(resp.interactions) ? resp.interactions.filter(i => i && typeof i === 'object').map(i => Object.assign({}, i, {
        typeGroup: normalizeTypeGroup(i.typeGroup),
        memories: Array.isArray(i.memories) ? i.memories.filter(mm => mm && typeof mm === 'object') : []
    })) : [];
    let r = resp.relationship;
    if (r && typeof r === 'object') {
        out.relationship = {
            episodes: parseInt(r.episodes, 10) || 0,
            valence: Number.isFinite(Number(r.valence)) ? Number(r.valence) : 0,
            trend: r.trend || '',
            lastNegative: r.lastNegative || null,
            lines: Array.isArray(r.lines) ? r.lines.filter(l => typeof l === 'string' && l.trim()) : []
        };
    }
    return out;
}

/// The trace step of a given stepType from a session info's lastTrace (first match), or null.
export function traceStep(info, stepType) {
    let trace = info && info.instance ? info.instance.lastTrace : null;
    if (!trace || !Array.isArray(trace.steps)) return null;
    return trace.steps.find(s => s && s.stepType === stepType) || null;
}

/// The wire-only timeline note injected on the last turn (memory.timeline step detail.note), or null.
export function timelineNoteFromInfo(info) {
    let s = traceStep(info, 'memory.timeline');
    let d = s && s.detail ? s.detail : null;
    if (!d || typeof d.note !== 'string' || !d.note.trim()) return null;
    let n = parseInt(d.entries, 10);
    return { note: d.note, entries: Number.isFinite(n) ? n : null };
}

/// The derived relationship lines of the last turn (memory.relationship step detail), or null when none.
export function relationshipFromInfo(info) {
    let s = traceStep(info, 'memory.relationship');
    let d = s && s.detail ? s.detail : null;
    if (!d || !Array.isArray(d.lines)) return null;
    let lines = d.lines.filter(l => typeof l === 'string' && l.trim());
    if (!lines.length) return null;
    let v = Number(d.valence);
    return { lines: lines, valence: (d.valence === null || d.valence === undefined || !Number.isFinite(v)) ? null : v };
}
