/**
 * Pure helpers of the Embeddings, Summary & PageIndex dialog (workflows/contentIndex.js).
 * These pin step eligibility, step order and the summary request body; the REST behaviour itself is
 * exercised against the live stack by e2e/contentIndex.spec.js.
 */
import { describe, it, expect } from 'vitest';
import { am7model } from '../core/model.js';
import '../core/formDef.js';
import { contentOps, planSteps, summaryRequestBody, describeJob, STEP_ORDER } from '../workflows/contentIndex.js';

describe('contentIndex.contentOps', () => {
    it('offers all three steps for PageIndex documents (data.data, data.note)', () => {
        for (const t of ['data.data', 'data.note']) {
            expect(am7model.getModel(t)).toBeTruthy();
            const ops = contentOps(t);
            expect(ops).toMatchObject({ embeddings: true, summary: true, pageIndex: true, any: true });
        }
    });

    it('offers embeddings + summary but not PageIndex for a vectorize-only model (tool.memory)', () => {
        expect(contentOps('tool.memory')).toMatchObject({ embeddings: true, summary: true, pageIndex: false, any: true });
    });

    it('offers nothing for a model without content indexing, or no type', () => {
        expect(contentOps('auth.group').any).toBe(false);
        expect(contentOps(null).any).toBe(false);
    });
});

describe('contentIndex.planSteps', () => {
    it('runs embeddings before summary before PageIndex regardless of selection order', () => {
        expect(STEP_ORDER).toEqual(['embeddings', 'summary', 'pageIndex']);
        const ops = { embeddings: true, summary: true, pageIndex: true };
        expect(planSteps(ops, { pageIndex: true, embeddings: true, summary: true })).toEqual(['embeddings', 'summary', 'pageIndex']);
        expect(planSteps(ops, { pageIndex: true, summary: true })).toEqual(['summary', 'pageIndex']);
    });

    it('drops steps the model does not support', () => {
        expect(planSteps(contentOps('tool.memory'), { embeddings: true, pageIndex: true })).toEqual(['embeddings']);
        expect(planSteps(contentOps('tool.memory'), {})).toEqual([]);
    });
});

describe('contentIndex.summaryRequestBody', () => {
    it('sends the picked chat config by name and normalizes chunk options', () => {
        expect(summaryRequestBody({ name: ' contentAnalysis ', objectId: 'x' }, 'sentence', '250'))
            .toEqual({ chunkType: 'SENTENCE', chunkSize: 250, chatConfigName: 'contentAnalysis' });
    });

    it('omits chatConfigName without a pick so the server default applies', () => {
        expect(summaryRequestBody(null, null, 'abc')).toEqual({ chunkType: 'WORD', chunkSize: 500 });
    });
});

describe('contentIndex.describeJob', () => {
    it('labels summary and PageIndex phases with progress counts', () => {
        expect(describeJob('summary', { phase: 'map', current: 3, total: 10 })).toBe('summarizing chunks 3/10');
        expect(describeJob('pageIndex', { phase: 'toc', total: 0 })).toBe('building outline');
        expect(describeJob('summary', { phase: 'reduce', current: 1, total: 2, cancelled: true })).toBe('combining summaries 1/2 (stopping…)');
        expect(describeJob('summary', null)).toBe('starting…');
    });
});
