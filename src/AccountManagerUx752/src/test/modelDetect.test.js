/**
 * modelDetect.js pure helpers ("Detect from Model", 2026-12-28). clampToModel must match the server rule
 * (ModelCapabilityUtil.clampNumCtx / clampMaxTokens, pinned by Objects7 TestModelCapability), and the
 * presets stay as written when nothing was detected. The live round-trip is e2e/modelDetect.spec.js.
 */
import { describe, it, expect } from 'vitest';
import {
    detectRequestBody, clampToModel, modelDefaults, describeModel, changesFor, applyToInstance,
    parentChatConfig, reasonText, contextCeiling, NUM_CTX_MAX
} from '../core/modelDetect.js';
import { chatOptionsPresets } from '../core/formDef.js';

/// The real /rest/chat/model/detect payload for qwen3:8b on the .42 Ollama (2026-12-28, TestChatModelDetect).
const QWEN8 = {
    detected: true, reason: 'ok', source: 'ollama', model: 'qwen3:8b', nativeContext: 40960, servingContext: 0,
    maxOutput: 0, contextLimit: 40960, parameterSize: '8.2B', quantization: 'Q4_K_M', family: 'qwen3',
    modelOptions: { temperature: 0.6, top_k: 20, top_p: 0.95, repeat_penalty: 1.0 },
    recommended: { temperature: 0.6, top_k: 20, top_p: 0.95, repeat_penalty: 1.0, num_ctx: 40960 }
};
const BIG = Object.assign({}, QWEN8, { model: 'qwen3-27b', nativeContext: 262144, servingContext: 32768, contextLimit: 262144,
    recommended: { temperature: 0.7, num_ctx: 131072 } });

function rpg() {
    let p = Object.assign({}, chatOptionsPresets['RPG / Creative']);
    delete p.desc;
    return p;
}

describe('detectRequestBody', () => {
    it('uses the picker object objectId, else its id, else a bare id', () => {
        expect(detectRequestBody({ model: ' qwen3:8b ', connection: { objectId: 'abc', id: 4 } }))
            .toEqual({ connectionObjectId: 'abc', model: 'qwen3:8b' });
        expect(detectRequestBody({ model: 'm', connection: { id: '7' } })).toEqual({ connectionId: 7, model: 'm' });
        expect(detectRequestBody({ model: 'm', connection: 9, apiVersion: ' 2024 ' })).toEqual({ connectionId: 9, model: 'm', apiVersion: '2024' });
    });
    it('says what is missing', () => {
        expect(detectRequestBody(null)).toEqual({ error: 'no_connection' });
        expect(detectRequestBody({ model: 'm' })).toEqual({ error: 'no_connection' });
        expect(detectRequestBody({ connection: { id: 0 }, model: 'm' })).toEqual({ error: 'no_connection' });
        expect(detectRequestBody({ connection: { id: 3 }, model: '  ' })).toEqual({ error: 'no_model' });
    });
});

describe('clampToModel (the server rule)', () => {
    it('fits a preset to the model window and keeps max_tokens to half of it', () => {
        let r = clampToModel(rpg(), QWEN8);
        expect(r.num_ctx).toBe(40960);
        expect(r.max_tokens).toBe(16384);
        expect(r.temperature).toBe(rpg().temperature);
        let small = clampToModel({ num_ctx: 65536, max_tokens: 30000 }, Object.assign({}, QWEN8, { contextLimit: 16384 }));
        expect(small).toEqual({ num_ctx: 16384, max_tokens: 8192 });
    });
    it('leaves a preset that fits, and everything when nothing was detected', () => {
        expect(clampToModel({ num_ctx: 16384, max_tokens: 4096 }, QWEN8)).toEqual({ num_ctx: 16384, max_tokens: 4096 });
        expect(clampToModel(rpg(), null)).toEqual(rpg());
        expect(clampToModel(rpg(), { detected: false, reason: 'unreachable' })).toEqual(rpg());
    });
    it('caps at the field max and honours a reported output limit', () => {
        expect(contextCeiling(BIG)).toBe(NUM_CTX_MAX);
        expect(clampToModel({ num_ctx: 131072, max_tokens: 16384 }, BIG)).toEqual({ num_ctx: 131072, max_tokens: 16384 });
        expect(clampToModel({ num_ctx: 65536, max_tokens: 20000 }, Object.assign({}, BIG, { maxOutput: 8000 })).max_tokens).toBe(8000);
    });
});

describe('modelDefaults', () => {
    it('is the model sampling plus its window, with the current answer budget fitted', () => {
        expect(modelDefaults(QWEN8, { max_tokens: 30000, num_ctx: 8192 }))
            .toEqual({ temperature: 0.6, top_k: 20, top_p: 0.95, repeat_penalty: 1.0, num_ctx: 40960, max_tokens: 20480 });
        expect(modelDefaults(QWEN8, { max_tokens: 4096 }).max_tokens).toBe(4096);
        expect(modelDefaults({ detected: false }, {})).toBeNull();
    });
});

describe('describe / reasons / changes', () => {
    it('describes a detect result', () => {
        expect(describeModel(QWEN8)).toBe('qwen3:8b · 8.2B Q4_K_M · 40,960-token window');
        expect(describeModel(BIG)).toContain('262,144-token window (server default 32,768)');
        expect(describeModel({ detected: false, reason: 'model_missing' })).toBe('The server does not have this model.');
        expect(reasonText('http_502')).toBe('The server answered 502.');
        expect(reasonText('whatever')).toBe('Model detection failed.');
    });
    it('lists only real chatOptions changes', () => {
        expect(changesFor({ num_ctx: 8192, temperature: 0.6 }, { num_ctx: 40960, temperature: 0.6, bogus: 1 }))
            .toEqual([['num_ctx', 8192, 40960]]);
    });
    it('applies values through the instance change tracker', () => {
        let changed = [];
        let inst = { entity: { num_ctx: 8192 }, change: (k) => changed.push(k) };
        expect(applyToInstance(inst, { num_ctx: 40960, top_k: 20, bogus: 1 })).toEqual(['num_ctx', 'top_k']);
        expect(inst.entity).toEqual({ num_ctx: 40960, top_k: 20 });
        expect(changed).toEqual(['num_ctx', 'top_k']);
    });
    it('finds the owning chat config only for a chatConfig parent', () => {
        expect(parentChatConfig({ parentInst: { model: { name: 'olio.llm.chatConfig' }, entity: { model: 'x' } } })).toEqual({ model: 'x' });
        expect(parentChatConfig({ parentInst: { entity: { schema: 'olio.llm.chatConfig' } } })).toEqual({ schema: 'olio.llm.chatConfig' });
        expect(parentChatConfig({ parentInst: { entity: { schema: 'olio.llm.chatRequest', model: 'olio.llm.chatConfig' } } })).toBeNull();
        expect(parentChatConfig({})).toBeNull();
    });
});
