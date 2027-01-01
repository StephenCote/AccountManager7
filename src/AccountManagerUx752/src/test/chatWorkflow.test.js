/**
 * Chat workflow editor helpers (workflows/chatWorkflow.js) against the real shipped workflow definitions
 * (Objects7 resources olio/llm/workflows/*.json) and a catalog shaped like GET /rest/chat/workflow/steps.
 */
import { describe, it, expect } from 'vitest';
import { readFileSync } from 'fs';
import { resolve, dirname } from 'path';
import { fileURLToPath } from 'url';
import {
    stepParamForm, coerceParam, effectiveParams, parseParams, writeParams, newStep, removeStep, renameStep,
    edgeError, addEdge, needsLayout, autoLayout, edgePath, saveBody, normalizeWorkflow, traceRows, isLibraryPath,
    fitViewport, graphBounds, NODE_W
} from '../workflows/chatWorkflow.js';

const HERE = dirname(fileURLToPath(import.meta.url));
const WF_DIR = resolve(HERE, '../../../AccountManagerObjects7/src/main/resources/olio/llm/workflows');
const loadWf = name => JSON.parse(readFileSync(resolve(WF_DIR, 'workflow.' + name + '.json'), 'utf8'));

/// A catalog subset with the exact param descriptors ChatWorkflowSteps registers for recall / extract / compose.
const CATALOG = {
    phases: ['pre', 'generate', 'post'],
    steps: [
        { type: 'input.command', label: 'Slash commands', category: 'input', defaultPhase: 'pre', phases: ['pre'], params: [], singleton: true },
        { type: 'rag.citations', label: 'Document citations', category: 'input', defaultPhase: 'pre', phases: ['pre'], params: [] },
        { type: 'memory.pairHistory', label: 'Pair history', category: 'memory', defaultPhase: 'pre', phases: ['pre'], params: [] },
        { type: 'session.event', label: 'Event', category: 'session', defaultPhase: 'pre', phases: ['pre'], params: [] },
        { type: 'memory.recall', label: 'Memory recall', category: 'memory', defaultPhase: 'pre', phases: ['pre'], singleton: true, params: [
            { name: 'memoryBudget', type: 'int', label: 'Budget', default: 800, min: 0, max: 20000 },
            { name: 'memoryRecallMinSimilarity', type: 'double', label: 'Min similarity', default: 0.45, min: 0, max: 1, description: '0 = 0.45' },
            { name: 'memoryInjectionStyle', type: 'enum', label: 'Style', default: 'systemSection', limit: ['systemSection', 'mcp'] },
            { name: 'memoryRecallInSystemPrompt', type: 'boolean', label: 'In system prompt', default: false }
        ] },
        { type: 'prompt.compose', label: 'Prompt compose', category: 'prompt', defaultPhase: 'pre', phases: ['pre'], singleton: true, ownTemplate: true, params: [
            { name: 'memoryTokens', type: 'boolean', label: 'Memory tokens', default: true },
            { name: 'extraTokens', type: 'text', label: 'Extra tokens', default: '{}' },
            { name: 'citationTemplate', type: 'text', label: 'Citation template', default: '' }
        ] },
        { type: 'llm.generate', label: 'Generate', category: 'llm', defaultPhase: 'generate', phases: ['generate'], params: [] },
        { type: 'policy.evaluate', label: 'Policy', category: 'post', defaultPhase: 'post', phases: ['post'], params: [] },
        { type: 'session.save', label: 'Save', category: 'session', defaultPhase: 'post', phases: ['post'], params: [] },
        { type: 'memory.episode', label: 'Episode', category: 'memory', defaultPhase: 'post', phases: ['post'], params: [] },
        { type: 'memory.extract', label: 'Memory extraction', category: 'memory', defaultPhase: 'post', phases: ['post'], singleton: true, params: [
            { name: 'memoryExtractionEvery', type: 'int', label: 'Every N turns', default: 5, min: 1, max: 1000 }
        ] },
        { type: 'memory.interaction', label: 'Interaction', category: 'memory', defaultPhase: 'post', phases: ['post'], params: [] },
        { type: 'session.title', label: 'Title', category: 'session', defaultPhase: 'post', phases: ['post'], params: [] },
        { type: 'policy.run', label: 'Run policy', category: 'Policy', defaultPhase: 'post', phases: ['post'], params: [
            { name: 'policy', type: 'object', label: 'Policy', default: '', baseModel: 'policy.policy' },
            { name: 'policyTemplate', type: 'string', label: 'Policy template', default: '' }
        ] }
    ]
};
const desc = t => CATALOG.steps.find(d => d.type === t);

describe('step param forms from the catalog (formDef shape)', () => {
    it('maps each param type to a formDef field view', () => {
        let f = stepParamForm(desc('memory.recall'));
        expect(f.label).toBe('Memory recall');
        expect(f.fields.memoryBudget).toMatchObject({ format: 'range', field: { type: 'int', minValue: 0, maxValue: 20000, default: 800 } });
        expect(f.fields.memoryRecallMinSimilarity).toMatchObject({ format: 'range', hint: '0 = 0.45', field: { type: 'double', default: 0.45 } });
        expect(f.fields.memoryInjectionStyle).toMatchObject({ format: 'select', field: { limit: ['systemSection', 'mcp'] } });
        expect(f.fields.memoryRecallInSystemPrompt.format).toBe('checkbox');
        expect(stepParamForm(desc('prompt.compose')).fields.extraTokens.format).toBe('textarea');
        let pr = stepParamForm(desc('policy.run'));
        expect(pr.fields.policy).toMatchObject({ format: 'object', field: { type: 'object', baseModel: 'policy.policy', default: '' } });
        expect(pr.fields.policyTemplate.format).toBe('text');
        expect(coerceParam(desc('policy.run').params[0], null)).toBe('');
    });

    it('coerces form values to the declared type and falls back to the default on blank', () => {
        let d = desc('memory.recall').params;
        expect(coerceParam(d[0], '250')).toBe(250);
        expect(coerceParam(d[0], '')).toBe(800);
        expect(coerceParam(d[1], '0.3')).toBe(0.3);
        expect(coerceParam(d[3], true)).toBe(true);
        expect(coerceParam(d[2], 'mcp')).toBe('mcp');
    });

    it('effective params are stored values over catalog defaults; a 0 similarity is kept as 0 (the server reads 0 as 0.45)', () => {
        let s = { params: JSON.stringify({ memoryBudget: 200, memoryRecallMinSimilarity: 0 }) };
        expect(effectiveParams(s, desc('memory.recall'))).toEqual({
            memoryBudget: 200, memoryRecallMinSimilarity: 0, memoryInjectionStyle: 'systemSection', memoryRecallInSystemPrompt: false
        });
        writeParams(s, Object.assign(parseParams(s), { memoryBudget: 300 }));
        expect(JSON.parse(s.params).memoryBudget).toBe(300);
        expect(parseParams({ params: 'not json' })).toEqual({});
    });
});

describe('graph editing on the shipped standard workflow', () => {
    it('adds a step with a unique key, its default phase and catalog default params', () => {
        let wf = normalizeWorkflow(loadWf('standard'));
        let s = newStep(wf, desc('memory.recall'));
        expect(s.key).toBe('recall2');
        expect(s.phase).toBe('pre');
        expect(JSON.parse(s.params)).toEqual({ memoryBudget: 800, memoryRecallMinSimilarity: 0.45, memoryInjectionStyle: 'systemSection', memoryRecallInSystemPrompt: false });
        expect(s.ordinal).toBe(150); // standard's last step is gossip at 140 (W2)
    });

    it('rename carries edges; remove drops the step and its edges', () => {
        let wf = normalizeWorkflow(loadWf('standard'));
        let before = wf.edges.filter(e => e.from === 'recall' || e.to === 'recall').length;
        expect(before).toBeGreaterThan(0);
        expect(renameStep(wf, 'recall', 'compose')).toMatch(/already used/);
        expect(renameStep(wf, 'recall', 'bad key')).toMatch(/letters/);
        expect(renameStep(wf, 'recall', 'memRecall')).toBeNull();
        expect(wf.edges.filter(e => e.from === 'memRecall' || e.to === 'memRecall').length).toBe(before);
        removeStep(wf, 'memRecall');
        expect(wf.steps.some(s => s.key === 'memRecall')).toBe(false);
        expect(wf.edges.some(e => e.from === 'memRecall' || e.to === 'memRecall')).toBe(false);
    });

    it('refuses self loops, duplicates, backward cross-phase edges and cycles', () => {
        let wf = normalizeWorkflow(loadWf('standard'));
        expect(edgeError(wf, 'recall', 'recall', CATALOG)).toMatch(/itself/);
        expect(edgeError(wf, 'recall', 'compose', CATALOG)).toMatch(/already/);
        expect(edgeError(wf, 'title', 'command', CATALOG)).toMatch(/forward/);
        expect(edgeError(wf, 'compose', 'command', CATALOG)).toMatch(/cycle/);
        expect(addEdge(wf, 'citations', 'event', CATALOG)).toBeNull();
        expect(wf.edges.some(e => e.from === 'citations' && e.to === 'event')).toBe(true);
    });

    it('dagre lays out left to right in phase order and edges get a bezier path', () => {
        let wf = normalizeWorkflow(loadWf('standard'));
        wf.steps.forEach(s => { s.canvasX = 0; s.canvasY = 0; });
        expect(needsLayout(wf)).toBe(true);
        autoLayout(wf, CATALOG);
        expect(needsLayout(wf)).toBe(false);
        let x = k => wf.steps.find(s => s.key === k).canvasX;
        expect(x('command')).toBeLessThan(x('recall'));
        expect(x('recall')).toBeLessThan(x('compose'));
        expect(x('compose')).toBeLessThan(x('generate'));
        expect(x('generate')).toBeLessThan(x('title'));
        let a = wf.steps.find(s => s.key === 'compose'), b = wf.steps.find(s => s.key === 'generate');
        let p = edgePath(a, b);
        expect(p.path).toMatch(/^M/);
        expect(p.path.startsWith('M' + (a.canvasX + NODE_W) + ',')).toBe(true);
        let vp = fitViewport(graphBounds(wf), 1000, 600);
        expect(vp.zoom).toBeGreaterThan(0);
    });

    it('edges on the shipped top-down layout run bottom to top, not right to left', () => {
        let wf = loadWf('standard');
        expect(needsLayout(wf)).toBe(false);
        let st = k => wf.steps.find(s => s.key === k);
        let a = st('compose'), b = st('generate');
        expect(b.canvasY).toBeGreaterThan(a.canvasY);
        let p = edgePath(a, b);
        // source = bottom-centre of compose
        expect(p.path.startsWith('M' + (a.canvasX + NODE_W / 2) + ',' + (a.canvasY + 64))).toBe(true);
        // a target to the left on the same row → left side to right side
        let q = edgePath(st('pairHistory'), st('citations'));
        expect(q.path.startsWith('M' + st('pairHistory').canvasX + ',')).toBe(true);
    });

    it('save body carries schema on every embedded record and only the editable fields', () => {
        let wf = loadWf('rpg');
        delete wf.steps[1].schema;
        let body = saveBody(wf);
        expect(Object.keys(body).sort()).toEqual(['description', 'edges', 'graphVersion', 'name', 'schema', 'steps']);
        expect(body.steps.every(s => s.schema === 'olio.llm.workflowStep')).toBe(true);
        expect(body.edges.every(e => e.schema === 'olio.llm.workflowEdge' && e.from && e.to)).toBe(true);
    });

    it('save body carries the graphVersion the edit started from (the server 409s a stale one)', () => {
        let wf = loadWf('standard');
        wf.graphVersion = 7;
        expect(saveBody(wf).graphVersion).toBe(7);
        delete wf.graphVersion;
        // absent on the wire = the model default (the server serializer drops default-valued fields)
        expect(saveBody(wf).graphVersion).toBe(1);
    });
});

describe('trace rows and paths', () => {
    it('maps a WorkflowEngine trace', () => {
        let rows = traceRows({ turn: 2, steps: [
            { key: 'recall', stepType: 'memory.recall', label: 'Memory recall', phase: 'pre', status: 'done', ms: 12, parallel: false, params: { memoryBudget: 250 } },
            { key: 'extract', stepType: 'memory.extract', phase: 'post', status: 'skipped', ms: 0, reason: 'disabled', params: {} }
        ] });
        expect(rows.map(r => [r.key, r.status, r.reason])).toEqual([['recall', 'done', ''], ['extract', 'skipped', 'disabled']]);
        expect(rows[0].params.memoryBudget).toBe(250);
        expect(traceRows(null)).toEqual([]);
    });

    it('recognizes library paths', () => {
        expect(isLibraryPath('/Library/Workflows')).toBe(true);
        expect(isLibraryPath('/Library/Workflows/sub')).toBe(true);
        expect(isLibraryPath('/home/x/Chat/Workflows')).toBe(false);
    });
});
