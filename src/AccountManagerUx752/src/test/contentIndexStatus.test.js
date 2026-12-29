/**
 * components/contentIndexStatus.js — list/object index badges (embeddings / summary / PageIndex present?).
 * Pure badge states, plus the batching / cache / invalidation contract with only fetch stubbed. The REST route
 * itself is exercised against the live stack by e2e/contentIndex.spec.js and the backend JUnit tests
 * (Objects7 TestContentIndexStatus, Service7 TestVectorStatusRoute).
 */
import { describe, it, expect, beforeEach, afterEach, vi } from 'vitest';
import '../core/formDef.js';
import {
    contentOps, badgeStates, requestStatus, getStatus, invalidateStatus, resetStatusCache, statusRevision, STATUS_BATCH_MAX
} from '../components/contentIndexStatus.js';

function tick(ms) { return new Promise(function (r) { setTimeout(r, ms || 0); }); }

describe('contentIndexStatus.badgeStates', () => {
    const doc = contentOps('data.note');

    it('one badge per supported op; grey while loading', () => {
        let s = badgeStates(doc, undefined);
        expect(s.map(function (b) { return b.key; })).toEqual(['embeddings', 'summary', 'pageIndex']);
        expect(s.every(function (b) { return !b.present && /checking/.test(b.title); })).toBe(true);
    });

    it('present when counts > 0 / summary true, with counts in the tooltip', () => {
        let s = badgeStates(doc, { embeddings: 12, summary: true, pageIndex: 0 });
        let by = Object.fromEntries(s.map(function (b) { return [b.key, b]; }));
        expect(by.embeddings.present).toBe(true);
        expect(by.embeddings.title).toBe('Embeddings: 12 chunk(s)');
        expect(by.summary.present).toBe(true);
        expect(by.pageIndex.present).toBe(false);
        expect(by.pageIndex.title).toBe('No PageIndex');
    });

    it('a vectorize-only model gets no PageIndex badge; unsupported or unavailable gets none', () => {
        expect(badgeStates(contentOps('tool.memory'), { embeddings: 1, summary: false, pageIndex: 0 }).map(function (b) { return b.key; }))
            .toEqual(['embeddings', 'summary']);
        expect(badgeStates(contentOps('auth.group'), { embeddings: 1 })).toEqual([]);
        expect(badgeStates(doc, null)).toEqual([]);
    });
});

describe('contentIndexStatus batching + cache', () => {
    let calls;
    let reply;
    let fail;
    beforeEach(() => {
        resetStatusCache();
        calls = [];
        fail = false;
        reply = function (batch) {
            let out = {};
            batch.forEach(function (it, i) { out[it.objectId] = { embeddings: i, summary: false, pageIndex: 0 }; });
            return out;
        };
        vi.stubGlobal('fetch', vi.fn(async function (url, opts) {
            let batch = JSON.parse(opts.body);
            calls.push({ url: url, batch: batch });
            if (fail) return { ok: false, status: 500, json: async function () { return {}; } };
            return { ok: true, status: 200, json: async function () { return reply(batch); } };
        }));
    });
    afterEach(() => { vi.unstubAllGlobals(); resetStatusCache(); });

    it('collects every request from one render into a single POST /vector/status', async () => {
        requestStatus('data.note', 'a');
        requestStatus('data.note', 'b');
        requestStatus('data.note', 'a'); // duplicate in the same pass
        await tick(5);
        expect(calls.length).toBe(1);
        expect(calls[0].url).toMatch(/\/vector\/status$/);
        expect(calls[0].batch).toEqual([{ type: 'data.note', objectId: 'a' }, { type: 'data.note', objectId: 'b' }]);
        expect(getStatus('data.note', 'b')).toEqual({ embeddings: 1, summary: false, pageIndex: 0 });
        requestStatus('data.note', 'a'); // cached: no new request
        await tick(5);
        expect(calls.length).toBe(1);
    });

    it('an id missing from the reply is cached as unavailable (null)', async () => {
        reply = function () { return {}; };
        requestStatus('data.note', 'gone');
        await tick(5);
        expect(getStatus('data.note', 'gone')).toBeNull();
    });

    it('splits more than STATUS_BATCH_MAX into several POSTs', async () => {
        for (let i = 0; i < STATUS_BATCH_MAX + 5; i++) requestStatus('data.note', 'id' + i);
        await tick(10);
        expect(calls.map(function (c) { return c.batch.length; })).toEqual([STATUS_BATCH_MAX, 5]);
    });

    it('invalidateStatus forces a refetch and bumps the revision the list memo keys on', async () => {
        requestStatus('data.note', 'a');
        await tick(5);
        let rev = statusRevision();
        invalidateStatus('data.note', 'a');
        expect(statusRevision()).toBeGreaterThan(rev);
        expect(getStatus('data.note', 'a')).toBeUndefined();
        reply = function () { return { a: { embeddings: 7, summary: true, pageIndex: 3 } }; };
        requestStatus('data.note', 'a');
        await tick(5);
        expect(calls.length).toBe(2);
        expect(getStatus('data.note', 'a')).toEqual({ embeddings: 7, summary: true, pageIndex: 3 });
    });

    it('a failed request is cached as unavailable rather than retried on every redraw', async () => {
        fail = true;
        let warn = vi.spyOn(console, 'warn').mockImplementation(function () {});
        requestStatus('data.note', 'x');
        await tick(5);
        requestStatus('data.note', 'x');
        await tick(5);
        expect(calls.length).toBe(1);
        expect(getStatus('data.note', 'x')).toBeNull();
        warn.mockRestore();
    });
});
