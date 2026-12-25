/**
 * E2E (live LLM, API-level): a reasoning model's thoughts are SAVED wrapped in a complete <think>…</think>
 * (2026-12-21).
 *
 * Bug: Chat.accumulateChunk dropped the synthetic "<think>" the Ollama stream branch injects before the
 * first `thinking` delta, while keeping the reasoning and "</think>". The persisted message then carried a
 * bare `</think>` and the UI showed the thoughts as part of the reply (chatRequest "Senna and Stephen").
 * Java regression: TestChatThinkCapture. This spec checks the DEPLOYED server end to end: a native-Ollama
 * chatConfig with chatOptions.think=true, /chat/new, /chat/text, then the session's stored messages.
 *
 * Native Ollama on purpose (dialect + upstream OLLAMA): through LiteLLM the reasoning arrives on the
 * OpenAI branch, which is not the path that was broken. Shared test user, never admin. Opt-in, single
 * worker (LLM): E2E_LLM_LIVE=1.
 */
import { test, expect, request as pwRequest } from '@playwright/test';
import { randomUUID } from 'crypto';
import { ensureSharedTestUser, ensurePath } from './helpers/api.js';

const BASE_URL = process.env.PLAYWRIGHT_BASE_URL || 'https://localhost:8899';
const REST = BASE_URL + '/AccountManagerService7/rest';
const OLLAMA_URL = process.env.E2E_NATIVE_OLLAMA_URL || 'http://192.168.1.42:11434';
const MODEL = process.env.E2E_THINK_MODEL || 'qwen3:8b';
const b64 = (s) => Buffer.from(s).toString('base64');

async function findNamed(ctx, type, name, organizationId, groupId, fields) {
    const resp = await ctx.post(REST + '/model/search', { data: {
        schema: 'io.query', type, recordCount: 1, cache: false,
        request: fields || ['id', 'objectId', 'name'],
        fields: [
            { name: 'name', comparator: 'equals', value: name },
            { name: 'organizationId', comparator: 'equals', value: organizationId },
            { name: 'groupId', comparator: 'equals', value: Number(groupId) }
        ]
    } });
    expect(resp.ok(), 'search ' + type + ' ' + name).toBe(true);
    const found = (await resp.json()).results || [];
    return found.length ? found[0] : null;
}

async function findOrCreate(ctx, type, name, orgId, dir, body, fields) {
    let rec = await findNamed(ctx, type, name, orgId, dir.id, fields);
    if (!rec) {
        const c = await ctx.post(REST + '/model', { data: Object.assign({ schema: type, name, groupId: dir.id, groupPath: dir.path }, body) });
        expect(c.ok(), 'create ' + type + ' ' + name + ' HTTP ' + c.status() + ' ' + (await c.text()).slice(0, 200)).toBe(true);
        rec = await findNamed(ctx, type, name, orgId, dir.id, fields);
    }
    expect(rec && rec.objectId, type + ' ' + name).toBeTruthy();
    return rec;
}

async function patch(ctx, body, label) {
    const r = await ctx.patch(REST + '/model', { headers: { 'Content-Type': 'application/json' }, data: body });
    const t = await r.text();
    expect(r.ok() && t === 'true', label + ': HTTP ' + r.status() + ' ' + t.slice(0, 200)).toBe(true);
}

const count = (re, s) => (s.match(re) || []).length;

test.describe('Chat think capture (deployed server)', () => {
    test.skip(!process.env.E2E_LLM_LIVE, 'live LLM test — set E2E_LLM_LIVE=1 and run with --workers=1');

    test('assistant reply is saved with a complete <think> block', async ({ request }) => {
        test.setTimeout(420000);
        const info = await ensureSharedTestUser(request);
        const ctx = await pwRequest.newContext({ baseURL: BASE_URL, ignoreHTTPSErrors: true });
        try {
            const lr = await ctx.post(REST + '/login', { data: { schema: 'auth.credential', organizationPath: '/Development',
                name: info.testUserName, credential: b64(info.testPassword), type: 'hashed_password' } });
            expect(lr.ok(), 'login').toBe(true);

            const chatDir = await ensurePath(ctx, 'auth.group', 'data', '~/Chat');
            expect(chatDir && chatDir.id, '~/Chat').toBeTruthy();
            const orgId = chatDir.organizationId;

            // 1. Native Ollama connection + chatConfig (reconciled every run so a stale row can't redirect it).
            const conn = await findOrCreate(ctx, 'system.connection', 'e2e-think-native-ollama', orgId, chatDir,
                // llm tier 2 (2026-12-24): the connection must be Enabled for LLM calls; a pre-switch row reads enabled=false, so it is reconciled too.
                { serverUrl: OLLAMA_URL, dialect: 'ollama', upstream: 'ollama', requestTimeout: 300, enabled: true },
                ['id', 'objectId', 'name', 'serverUrl', 'dialect', 'upstream', 'enabled']);
            if (conn.serverUrl !== OLLAMA_URL || String(conn.dialect).toLowerCase() !== 'ollama' || String(conn.upstream).toLowerCase() !== 'ollama'
                || conn.enabled !== true) {
                await patch(ctx, { schema: 'system.connection', id: conn.id, objectId: conn.objectId, name: conn.name,
                    serverUrl: OLLAMA_URL, dialect: 'ollama', upstream: 'ollama', enabled: true }, 'reconcile connection');
            }
            // chatOptions is EMBEDDED in the chatConfig row (olio.llm.chatOptions has ioConstraints "unknown" —
            // no table of its own; stored as JSON in a7_olio_llm_chatconfig.chatoptions), so think:true is set
            // through the chatConfig itself, at create and by PATCH if an existing row lacks it.
            const chatOptions = { schema: 'olio.llm.chatOptions', think: true, temperature: 0.6, max_tokens: 2048, num_ctx: 8192 };
            const cfg = await findOrCreate(ctx, 'olio.llm.chatConfig', 'e2e-think-native-ollama', orgId, chatDir,
                { model: MODEL, serviceType: 'ollama', chatOptions,
                  connection: { schema: 'system.connection', id: conn.id, objectId: conn.objectId } },
                ['id', 'objectId', 'name', 'model', 'chatOptions']);
            if (cfg.model !== MODEL || !(cfg.chatOptions && cfg.chatOptions.think === true)) {
                await patch(ctx, { schema: 'olio.llm.chatConfig', id: cfg.id, objectId: cfg.objectId, name: cfg.name,
                    model: MODEL, chatOptions }, 'reconcile model + chatOptions.think');
            }

            // 2. Confirm think:true actually persisted before spending an LLM call on it.
            const full2 = await (await ctx.get(REST + '/model/olio.llm.chatConfig/' + cfg.objectId + '/full')).json();
            expect(full2.chatOptions && full2.chatOptions.think, 'chatOptions.think persisted').toBe(true);

            // 3. Prompt config + session + one real turn.
            const promptDir = await ensurePath(ctx, 'auth.group', 'data', '~/Prompts');
            const pcfg = await findOrCreate(ctx, 'olio.llm.promptConfig', 'e2e-think-prompt', orgId, promptDir,
                { system: ['You are a helpful assistant. Think the problem through, then answer in one short sentence.'] });
            const name = 'e2e-think-' + randomUUID().slice(0, 8);
            const nr = await ctx.post(REST + '/chat/new', { data: { schema: 'olio.llm.chatRequest', name,
                chatConfig: { schema: 'olio.llm.chatConfig', id: cfg.id, objectId: cfg.objectId },
                promptConfig: { schema: 'olio.llm.promptConfig', id: pcfg.id, objectId: pcfg.objectId } } });
            expect(nr.status(), '/chat/new').toBe(200);
            const session = await nr.json();

            const turn = await ctx.post(REST + '/chat/text', { timeout: 400000,
                data: Object.assign({}, session, { uid: randomUUID(),
                    message: 'A train leaves at 3:40 and the trip takes 95 minutes. What time does it arrive?' }) });
            expect(turn.status(), '/chat/text got an LLM reply').toBe(200);

            // 4. The SAVED transcript — re-read the session record, uncached.
            const sref = session.session;
            expect(sref && sref.id && session.sessionType, 'chatRequest carries its session ref').toBeTruthy();
            const sr = await ctx.post(REST + '/model/search', { data: { schema: 'io.query', type: session.sessionType,
                cache: false, recordCount: 1, request: ['id', 'objectId', 'messages'],
                fields: [{ name: 'id', comparator: 'equals', value: Number(sref.id) }] } });
            expect(sr.ok(), 'session search').toBe(true);
            const srec = ((await sr.json()).results || [])[0];
            const msgs = (srec && srec.messages) || [];
            const last = [...msgs].reverse().find((mm) => mm.role === 'assistant');
            expect(last, 'an assistant message was saved').toBeTruthy();
            const content = last.content || '';
            console.log('[think-e2e] saved assistant message (' + content.length + ' chars): ' + content.slice(0, 240).replace(/\s+/g, ' '));

            const opens = count(/<think>/gi, content);
            const closes = count(/<\/think>/gi, content);
            test.skip(closes === 0, 'model produced no reasoning this run — nothing to check');
            expect(opens, 'every </think> has its <think> (opens=' + opens + ' closes=' + closes + ')').toBe(closes);
            expect(content.trim().toLowerCase().startsWith('<think>'), 'saved reply starts with <think>').toBe(true);
            expect(content.split(/<\/think>/i).pop().trim().length, 'an answer follows </think>').toBeGreaterThan(0);
        } finally {
            await ctx.get(REST + '/logout').catch(() => {});
            await ctx.dispose();
        }
    });
});
