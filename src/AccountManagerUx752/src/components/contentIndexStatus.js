/**
 * contentIndexStatus.js — "does this object already have embeddings / a summary / a PageIndex" indicators for the
 * list rows and the object page (2026-12-28), so nobody has to remember what was built and risk a needless rebuild.
 *
 * Data: POST /rest/vector/status with [{type, objectId}] -> {objectId: {embeddings: n, summary: bool, pageIndex: n} | null}
 * (VectorService.contentIndexStatus -> Objects7 ContentIndexUtil.getStatus). null = not readable / not found.
 * - The summary is the CURRENT USER's own summary note, found by the object's name: renaming an object makes its
 *   old summary invisible here (known issue — see ContentIndexUtil).
 * - Requests are batched: every badge rendered in one redraw is collected and sent as one POST (max 200 per call).
 * - Results are cached per type+objectId for the session; invalidateStatus() drops an entry (the index run loop in
 *   workflows/contentIndex.js calls it after each step) so the next render refetches.
 *
 * Depends only on mithril, core/model.js and core/am7client.js so components/decorator.js can import it without
 * pulling in pageClient/dialogCore (their circular import is documented in .claude/rules/troubleshooting.md).
 */
import m from 'mithril';
import { am7model } from '../core/model.js';
import { am7client } from '../core/am7client.js';

export const STATUS_BATCH_MAX = 200;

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

const ICONS = {
    embeddings: { icon: 'scatter_plot', on: 'text-blue-600 dark:text-blue-400', label: 'Embeddings' },
    summary: { icon: 'summarize', on: 'text-green-600 dark:text-green-400', label: 'Summary' },
    pageIndex: { icon: 'account_tree', on: 'text-purple-600 dark:text-purple-400', label: 'PageIndex' }
};
const OFF_CLS = 'text-gray-300 dark:text-gray-600';

/**
 * How each indicator reads, given what the model supports and the fetched status. Pure (exported for tests).
 * @param {Object} ops contentOps(type)
 * @param {Object|null|undefined} status undefined = not loaded yet, null = unavailable
 * @returns {Array<{key, icon, present, cls, title}>} one entry per supported op; [] when status is null
 */
export function badgeStates(ops, status) {
    if (!ops || !ops.any || status === null) return [];
    let loading = (status === undefined);
    return ['embeddings', 'summary', 'pageIndex'].filter(function (k) { return ops[k]; }).map(function (k) {
        let d = ICONS[k];
        let v = loading ? undefined : status[k];
        let present = !loading && (k === 'summary' ? v === true : (typeof v === 'number' && v > 0));
        let title;
        if (loading) title = d.label + ': checking…';
        else if (k === 'embeddings') title = present ? 'Embeddings: ' + v + ' chunk(s)' : 'No embeddings';
        else if (k === 'pageIndex') title = present ? 'PageIndex: ' + v + ' node(s)' : 'No PageIndex';
        else title = present ? 'Summary: yours exists' : 'No summary (yours; looked up by name)';
        return { key: k, icon: d.icon, present: present, cls: present ? d.on : OFF_CLS, title: title };
    });
}

// ── cache + batching ────────────────────────────────────────────────

let cache = new Map();     // key -> status object | null
let pending = new Map();   // key -> {type, objectId} queued for the next flush
let inflight = new Set();  // keys currently requested
let flushTimer = null;
let revision = 0;          // bumped on every cache change — the decorator's TabularMemo/GridMemo keys include it

/** Changes whenever any cached status changes (memoized list renders must include it in their key). */
export function statusRevision() { return revision; }

function key(type, objectId) { return type + '|' + objectId; }

/** Cached status: undefined (unknown), null (unavailable) or {embeddings, summary, pageIndex}. */
export function getStatus(type, objectId) {
    let k = key(type, objectId);
    return cache.has(k) ? cache.get(k) : undefined;
}

/** Queue a fetch for anything not cached or already requested. Safe to call from view code on every render. */
export function requestStatus(type, objectId) {
    if (!type || !objectId) return;
    let k = key(type, objectId);
    if (cache.has(k) || inflight.has(k) || pending.has(k)) return;
    pending.set(k, { type: type, objectId: objectId });
    if (!flushTimer) flushTimer = setTimeout(flush, 0);
}

async function postBatch(batch) {
    let resp = await fetch(am7client.base() + '/vector/status', {
        method: 'POST',
        headers: { 'Accept': 'application/json', 'Content-Type': 'application/json' },
        credentials: 'include',
        body: JSON.stringify(batch)
    });
    if (!resp.ok) throw new Error('status ' + resp.status);
    return resp.json();
}

async function flush() {
    flushTimer = null;
    let all = Array.from(pending.entries());
    pending.clear();
    for (let i = 0; i < all.length; i += STATUS_BATCH_MAX) {
        let chunk = all.slice(i, i + STATUS_BATCH_MAX);
        chunk.forEach(function (e) { inflight.add(e[0]); });
        try {
            let out = await postBatch(chunk.map(function (e) { return e[1]; }));
            chunk.forEach(function (e) {
                let v = out ? out[e[1].objectId] : undefined;
                cache.set(e[0], v === undefined ? null : v);
            });
        } catch (err) {
            // Cache as unavailable (no icons) — leaving them uncached would refetch on the redraw below, forever.
            // invalidateStatus / resetStatusCache (or a reload) retries.
            console.warn('[contentIndexStatus] status request failed:', err);
            chunk.forEach(function (e) { cache.set(e[0], null); });
        } finally {
            chunk.forEach(function (e) { inflight.delete(e[0]); });
        }
    }
    revision++;
    m.redraw();
}

/** Forget one object's status (after an index step finished) so the next render refetches it. */
export function invalidateStatus(type, objectId) {
    cache.delete(key(type, objectId));
    revision++;
    m.redraw();
}

/** Forget everything (test hook / manual refresh). */
export function resetStatusCache() {
    cache.clear(); pending.clear(); inflight.clear();
    if (flushTimer) { clearTimeout(flushTimer); flushTimer = null; }
}

/**
 * The three small icons for one record, or '' when its model supports none of the operations.
 * @param {string} type model name
 * @param {Object} rec the record (needs objectId)
 * @param {Object} [opts] {size: 'sm'|'md'}
 */
export function renderIndexBadges(type, rec, opts) {
    let ops = contentOps(type);
    if (!ops.any || !rec || !rec.objectId) return '';
    requestStatus(type, rec.objectId);
    let states = badgeStates(ops, getStatus(type, rec.objectId));
    if (!states.length) return '';
    let size = (opts && opts.size === 'md') ? 'text-base' : 'text-sm';
    return m('span', {
        class: 'inline-flex items-center gap-0.5 ml-1 align-middle',
        'data-testid': 'index-badges-' + rec.objectId
    }, states.map(function (s) {
        return m('span', {
            class: 'material-symbols-outlined leading-none ' + size + ' ' + s.cls,
            title: s.title,
            'aria-label': s.title,
            'data-index-step': s.key,
            'data-present': s.present ? 'true' : 'false'
        }, s.icon);
    }));
}
