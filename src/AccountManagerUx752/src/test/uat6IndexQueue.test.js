/**
 * UAT 6 / 7 (2027-01-01): the single content-index queue (indexRuns.enqueueRun), its localStorage persistence across
 * a reload (saveRuns / restoreRuns), the 429 wait (jobBusy.retryWhileBusy), the list page-size preference
 * (listPageSize.js) and the per-type default list sort (pagination.defaultSort).
 * The live flows — two list-page runs queued behind each other against the real job cap, the runs surviving F5,
 * the page-size select and the default sort in the list view — are e2e/uat6ListIndexQueue.spec.js.
 */
import { describe, it, expect, beforeEach } from 'vitest';
import { am7model } from '../core/model.js';
import '../core/formDef.js';
import {
    enqueueRun, cancelQueued, queuePosition, activeRuns, listRuns, resetRuns, saveRuns, restoreRuns, serializeRun,
    STORAGE_KEY
} from '../workflows/indexRuns.js';
import { retryWhileBusy, BUSY, STOPPED } from '../workflows/jobBusy.js';
import { normalizePageSize, getListPageSize, setListPageSize, PAGE_SIZE_KEY, DEFAULT_PAGE_SIZE } from '../components/listPageSize.js';
import { defaultSort } from '../components/pagination.js';

function memStorage() {
    let d = {};
    return {
        getItem: (k) => (k in d ? d[k] : null),
        setItem: (k, v) => { d[k] = String(v); },
        removeItem: (k) => { delete d[k]; },
        _d: d
    };
}

function mkRun(title) {
    let it = { type: 'data.note', objectId: 'oid-' + title, name: title };
    return { title: title, items: [it], steps: ['summary'], status: { [it.objectId]: { summary: 'pending' } }, errors: {},
        current: null, stopRequested: false, options: { chunkType: 'WORD', chunkSize: '500', chatRef: null } };
}

function deferred() {
    let resolve;
    let p = new Promise((r) => { resolve = r; });
    return { p, resolve };
}

const tick = () => new Promise((r) => setTimeout(r, 0));

describe('indexRuns queue', () => {
    beforeEach(() => { globalThis.localStorage = memStorage(); resetRuns(); });

    it('runs one at a time, in order; a second run waits queued until the first ends', async () => {
        let order = [];
        let d1 = deferred();
        let a = enqueueRun(mkRun('a'), async (r) => { order.push('start a'); await d1.p; order.push('end a'); });
        let b = enqueueRun(mkRun('b'), async () => { order.push('start b'); });
        await tick();
        expect(a.phase).toBe('running');
        expect(b.phase).toBe('queued');
        expect(queuePosition(b)).toBe(1);
        expect(order).toEqual(['start a']);
        expect(activeRuns().length).toBe(2);
        d1.resolve();
        await tick(); await tick();
        expect(order).toEqual(['start a', 'end a', 'start b']);
        expect(a.phase).toBe('done');
        expect(b.phase).toBe('done');
    });

    it('a throwing worker still releases the queue', async () => {
        let ran = false;
        enqueueRun(mkRun('a'), async () => { throw new Error('boom'); });
        let b = enqueueRun(mkRun('b'), async () => { ran = true; });
        await tick(); await tick();
        expect(ran).toBe(true);
        expect(b.phase).toBe('done');
    });

    it('cancelQueued drops a waiting run without running it, and refuses a running one', async () => {
        let d1 = deferred();
        let ranB = false;
        let a = enqueueRun(mkRun('a'), async () => { await d1.p; });
        let b = enqueueRun(mkRun('b'), async () => { ranB = true; });
        await tick();
        expect(cancelQueued(a)).toBe(false);
        expect(cancelQueued(b)).toBe(true);
        expect(b.phase).toBe('done');
        expect(b.stopRequested).toBe(true);
        d1.resolve();
        await tick(); await tick();
        expect(ranB).toBe(false);
    });

    it('saves runs to localStorage without functions, with current.item reduced to its objectId', async () => {
        let d1 = deferred();
        let a = mkRun('a');
        a.stop = () => {};
        enqueueRun(a, async (r) => { r.current = { item: r.items[0], step: 'summary', jobId: 'job-1', text: 'x' }; saveRuns(); await d1.p; });
        await tick();
        let saved = JSON.parse(localStorage.getItem(STORAGE_KEY));
        expect(saved.length).toBe(1);
        expect(saved[0].phase).toBe('running');
        expect(saved[0].current).toEqual({ objectId: 'oid-a', step: 'summary', jobId: 'job-1', text: 'x' });
        expect('stop' in saved[0]).toBe(false);
        d1.resolve();
        await tick(); await tick();
        expect(JSON.parse(localStorage.getItem(STORAGE_KEY))[0].phase).toBe('done');
    });

    it('restoreRuns (after a reload) re-queues unfinished runs running-first, keeps finished ones, rebinds current.item', async () => {
        let running = serializeRun(Object.assign(mkRun('r'), { id: 'run-r', phase: 'running' }));
        running.current = { objectId: 'oid-r', step: 'summary', jobId: 'job-9', text: '' };
        let queued = serializeRun(Object.assign(mkRun('q'), { id: 'run-q', phase: 'queued' }));
        let done = serializeRun(Object.assign(mkRun('d'), { id: 'run-d', phase: 'done' }));
        localStorage.setItem(STORAGE_KEY, JSON.stringify([queued, done, running]));
        resetRuns(); // a fresh page: nothing in memory

        let seen = [];
        let attached = [];
        let d1 = deferred();
        let n = restoreRuns(async (r) => {
            seen.push({ id: r.id, resumed: r.resumed, jobId: r.current && r.current.jobId, itemIsBound: !!(r.current && r.current.item === r.items[0]) });
            if (r.id === 'run-r') await d1.p;
        }, (r) => { attached.push(r.id); r.stop = () => {}; });
        expect(n).toBe(3);
        expect(attached.sort()).toEqual(['run-d', 'run-q', 'run-r']);
        await tick();
        expect(seen).toEqual([{ id: 'run-r', resumed: true, jobId: 'job-9', itemIsBound: true }]);
        expect(listRuns().find((r) => r.id === 'run-q').phase).toBe('queued');
        expect(listRuns().find((r) => r.id === 'run-d').phase).toBe('done');
        d1.resolve();
        await tick(); await tick();
        expect(seen.map((s) => s.id)).toEqual(['run-r', 'run-q']);
    });

    it('restoreRuns ignores a run already in memory (no double execution in the same page)', () => {
        let a = enqueueRun(Object.assign(mkRun('a'), { id: 'run-a' }), async () => {});
        expect(restoreRuns(async () => { throw new Error('must not run'); })).toBe(0);
        expect(listRuns()).toEqual([a]);
    });
});

describe('jobBusy.retryWhileBusy', () => {
    const noSleep = () => Promise.resolve();

    it('retries while the server answers 429, then returns the result', async () => {
        let calls = 0;
        let busyN = [];
        let r = await retryWhileBusy(async () => (++calls < 3 ? BUSY : 'job-1'), { sleep: noSleep, onBusy: (n) => busyN.push(n) });
        expect(r).toBe('job-1');
        expect(calls).toBe(3);
        expect(busyN).toEqual([1, 2]);
    });

    it('returns STOPPED when the caller stops while waiting', async () => {
        let stopped = false;
        let r = await retryWhileBusy(async () => { stopped = true; return BUSY; }, { sleep: noSleep, isStopped: () => stopped });
        expect(r).toBe(STOPPED);
    });

    it('gives up with an error after maxMs of busy', async () => {
        await expect(retryWhileBusy(async () => BUSY, { sleep: noSleep, retryMs: 10, maxMs: 30 })).rejects.toThrow(/stayed full/);
    });
});

describe('listPageSize', () => {
    beforeEach(() => { globalThis.localStorage = memStorage(); });

    it('accepts only the offered sizes', () => {
        expect(normalizePageSize('25')).toBe(25);
        expect(normalizePageSize(100)).toBe(100);
        expect(normalizePageSize(7)).toBeNull();
        expect(normalizePageSize('abc')).toBeNull();
    });

    it('defaults to 10, remembers a valid pick, ignores an invalid one', () => {
        expect(getListPageSize()).toBe(DEFAULT_PAGE_SIZE);
        expect(setListPageSize(50)).toBe(50);
        expect(localStorage.getItem(PAGE_SIZE_KEY)).toBe('50');
        expect(getListPageSize()).toBe(50);
        expect(setListPageSize(33)).toBeNull();
        expect(getListPageSize()).toBe(50);
        localStorage.setItem(PAGE_SIZE_KEY, 'garbage');
        expect(getListPageSize()).toBe(DEFAULT_PAGE_SIZE);
    });
});

describe('pagination.defaultSort', () => {
    it('is name ascending for a named type', () => {
        expect(am7model.hasField('data.note', 'name')).toBe(true);
        expect(defaultSort('data.note')).toEqual({ sort: 'name', order: 'ascending' });
        expect(defaultSort('auth.group')).toEqual({ sort: 'name', order: 'ascending' });
    });

    it('is id ascending for a type without a name field', () => {
        let t = ['auth.request', 'system.audit', 'common.vectorExt', 'data.wordNet'].concat(Object.keys(am7model.models || {}))
            .find((x) => am7model.getModel(x) && !am7model.hasField(x, 'name') && !am7model.getModel(x).sortField);
        expect(t).toBeTruthy();
        expect(defaultSort(t)).toEqual({ sort: 'id', order: 'ascending' });
    });

    it("uses the model's own sortField / sortOrder when declared (data.groupExport → generatedDate desc)", () => {
        expect(defaultSort('data.groupExport')).toEqual({ sort: 'generatedDate', order: 'descending' });
    });
});
