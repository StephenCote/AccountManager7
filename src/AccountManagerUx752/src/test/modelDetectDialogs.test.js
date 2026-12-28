/**
 * The chatOptions form's preset and "Detect from Model" dialogs with a detect result (2026-12-28). The detect
 * call itself is replaced by the real qwen3:8b payload (captured live, TestChatModelDetect) so this pins only the
 * dialog wiring: Model defaults first, presets fitted to the model window, and Apply writing the shown changes.
 * The real round-trip against the stack is e2e/modelDetect.spec.js.
 */
import { describe, it, expect, beforeAll, vi } from 'vitest';

const QWEN8 = {
    detected: true, reason: 'ok', source: 'ollama', model: 'qwen3:8b', nativeContext: 40960, servingContext: 0,
    maxOutput: 0, contextLimit: 40960, parameterSize: '8.2B', quantization: 'Q4_K_M', family: 'qwen3',
    modelOptions: { temperature: 0.6, top_k: 20, top_p: 0.95, repeat_penalty: 1.0 },
    recommended: { temperature: 0.6, top_k: 20, top_p: 0.95, repeat_penalty: 1.0, num_ctx: 40960 }
};

const calls = [];
vi.mock('../core/modelDetect.js', async (importOriginal) => {
    const real = await importOriginal();
    return Object.assign({}, real, {
        detectModel: (cfg) => { calls.push(real.detectRequestBody(cfg)); return Promise.resolve(QWEN8); }
    });
});

import { am7model } from '../core/model.js';
import '../core/formDef.js';

beforeAll(() => {
    am7model._view = { path: () => '', pathForType: () => '', formField: () => null };
    am7model._page = { user: null, context: () => ({ roles: {} }), toast: () => {} };
    am7model._client = { newQuery: () => ({ entity: { request: [] }, field: () => {} }) };
});

function chatOptionsUnderConfig() {
    const inst = am7model.newInstance('olio.llm.chatOptions');
    inst.parentInst = {
        model: { name: 'olio.llm.chatConfig' },
        entity: { schema: 'olio.llm.chatConfig', model: 'qwen3:8b', connection: { id: 12, objectId: 'conn-oid' } },
        change: () => {}
    };
    return inst;
}

function open(fieldName, inst) {
    let opened = null;
    am7model._dialogCore = { Dialog: { open: (o) => { opened = o; }, close: () => {} } };
    am7model.forms.chatOptions.fields[fieldName].field.command(null, inst, fieldName);
    expect(opened, fieldName + ' dialog must open').toBeTruthy();
    return opened;
}

const tick = () => new Promise(r => setTimeout(r, 0));
const testid = (v) => v && v.attrs && v.attrs['data-testid'];
/// All text under a vnode (Mithril wraps strings in '#' vnodes and arrays in '[' fragments).
function text(v) {
    if (v === null || v === undefined || typeof v === 'boolean') return '';
    if (typeof v !== 'object') return String(v);
    if (Array.isArray(v)) return v.map(text).join('');
    return text(v.text) + text(v.children);
}
function attrValues(v, name, out) {
    out = out || [];
    if (!v || typeof v !== 'object') return out;
    if (Array.isArray(v)) { v.forEach(c => attrValues(c, name, out)); return out; }
    if (v.attrs && v.attrs[name] !== undefined) out.push(v.attrs[name]);
    attrValues(v.children, name, out);
    return out;
}

describe('preset dialog with a detected model', () => {
    it('offers Model defaults first and fits RPG to the 40960 window', async () => {
        const inst = chatOptionsUnderConfig();
        const dlg = open('optionsPreset', inst);
        await tick();
        expect(calls[calls.length - 1]).toEqual({ connectionObjectId: 'conn-oid', model: 'qwen3:8b' });
        const kids = dlg.content.view().children;
        expect(testid(kids[0])).toBe('model-detect-status');
        expect(testid(kids[1])).toBe('preset-model-defaults');
        const rpg = kids.filter(k => testid(k) === 'preset-rpg-creative')[0];
        expect(rpg).toBeTruthy();
        expect(text(rpg)).toContain('ctx=40960 (preset 131072)');
        rpg.attrs.onclick();
        expect(inst.entity.num_ctx).toBe(40960);
        expect(inst.entity.max_tokens).toBe(16384);
        expect(inst.entity.temperature).toBe(0.8);
    });

    it('Model defaults applies the model sampling and window', async () => {
        const inst = chatOptionsUnderConfig();
        const dlg = open('optionsPreset', inst);
        await tick();
        dlg.content.view().children[1].attrs.onclick();
        expect(inst.entity.temperature).toBe(0.6);
        expect(inst.entity.top_k).toBe(20);
        expect(inst.entity.num_ctx).toBe(40960);
        expect(inst.changes).toContain('num_ctx');
    });

    it('without a chat config parent, presets apply as written and nothing is detected', async () => {
        const inst = am7model.newInstance('olio.llm.chatOptions');
        const before = calls.length;
        const dlg = open('optionsPreset', inst);
        await tick();
        expect(calls.length).toBe(before);
        const rpg = dlg.content.view().children.filter(k => testid(k) === 'preset-rpg-creative')[0];
        rpg.attrs.onclick();
        expect(inst.entity.num_ctx).toBe(131072);
    });
});

describe('Detect from Model dialog', () => {
    it('lists the changes and applies them', async () => {
        const inst = chatOptionsUnderConfig();
        inst.entity.num_ctx = 8192;
        const dlg = open('detectModel', inst);
        await tick();
        const body = dlg.content.view();
        const table = body.children.filter(k => testid(k) === 'model-detect-changes')[0];
        expect(table).toBeTruthy();
        const rows = attrValues(table, 'data-option');
        expect(rows).toContain('num_ctx');
        const apply = dlg.actions.view().filter(a => a.label === 'Apply')[0];
        expect(apply.disabled).toBe(false);
        apply.onclick();
        expect(inst.entity.num_ctx).toBe(40960);
        expect(inst.entity.temperature).toBe(0.6);
    });
});
