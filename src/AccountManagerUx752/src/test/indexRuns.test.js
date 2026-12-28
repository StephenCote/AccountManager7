/**
 * indexRuns.js — the registry that holds content-index runs once their dialog closes, and the dock / debug views
 * over it. Pure registry + vnode checks; the live flow (Run closes the modal, the dock tracks the run, App > LLM
 * Debug lists it) is e2e/contentIndex.spec.js.
 */
import { describe, it, expect, beforeEach } from 'vitest';
import {
    addRun, listRuns, activeRuns, dismissRun, clearFinished, resetRuns, runSummary, IndexRunDock, indexRunsSection
} from '../workflows/indexRuns.js';

function mkRun(phase, status) {
    return {
        title: 'doc', items: [{ type: 'data.note', objectId: 'o1', name: 'doc' }], steps: ['embeddings', 'summary'],
        status: status || { o1: { embeddings: 'done', summary: 'running' } }, errors: {}, current: null,
        phase: phase, stopRequested: false, stop: function () { this.stopRequested = true; }
    };
}

function collect(vnode, pred, out) {
    out = out || [];
    if (!vnode || typeof vnode !== 'object') return out;
    if (Array.isArray(vnode)) { vnode.forEach(function (c) { collect(c, pred, out); }); return out; }
    if (pred(vnode)) out.push(vnode);
    collect(vnode.children, pred, out);
    return out;
}
const byTestId = (id) => (v) => v.attrs && v.attrs['data-testid'] === id;

describe('indexRuns registry', () => {
    beforeEach(() => resetRuns());

    it('ids runs and lists them; activeRuns filters to running', () => {
        let a = addRun(mkRun('running'));
        let b = addRun(mkRun('done'));
        expect(a.id).not.toBe(b.id);
        expect(listRuns().length).toBe(2);
        expect(activeRuns()).toEqual([a]);
    });

    it('dismissRun removes a finished run but never a running one', () => {
        let a = addRun(mkRun('running'));
        let b = addRun(mkRun('done'));
        dismissRun(a.id);
        dismissRun(b.id);
        expect(listRuns()).toEqual([a]);
    });

    it('clearFinished keeps only running runs', () => {
        let a = addRun(mkRun('running'));
        addRun(mkRun('done'));
        clearFinished();
        expect(listRuns()).toEqual([a]);
    });

    it('runSummary counts done / failed / stopped and ignores n/a', () => {
        let r = mkRun('done', { o1: { embeddings: 'done', summary: 'failed' }, o2: { embeddings: 'skipped', summary: 'n/a' } });
        expect(runSummary(r)).toBe('1/3 done, 1 failed, 1 stopped');
    });
});

describe('indexRuns views', () => {
    beforeEach(() => resetRuns());

    it('dock and debug section render nothing without runs', () => {
        expect(IndexRunDock.view()).toBeNull();
        expect(indexRunsSection('x')).toBeNull();
    });

    it('a running run shows Stop (which calls run.stop) and no Dismiss; a finished one shows Dismiss', () => {
        let a = addRun(mkRun('running'));
        let tree = IndexRunDock.view();
        let stops = collect(tree, byTestId('content-index-stop'));
        expect(stops.length).toBe(1);
        expect(collect(tree, byTestId('index-run-dismiss')).length).toBe(0);
        stops[0].attrs.onclick();
        expect(a.stopRequested).toBe(true);

        a.phase = 'done';
        tree = IndexRunDock.view();
        expect(collect(tree, byTestId('content-index-stop')).length).toBe(0);
        expect(collect(tree, byTestId('index-run-dismiss')).length).toBe(1);
    });

    it('step cells carry data-step / data-status from the run', () => {
        addRun(mkRun('running'));
        let cells = collect(indexRunsSection('x'), (v) => v.attrs && v.attrs['data-step']);
        let map = {};
        cells.forEach(function (c) { map[c.attrs['data-step']] = c.attrs['data-status']; });
        expect(map).toEqual({ embeddings: 'done', summary: 'running' });
    });
});
