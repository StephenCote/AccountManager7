/**
 * Card game AI roles use dedicated, user-editable chat configs (LLMConnector.ensureDedicatedConfig):
 *   director -> cardGame.director.chat (temperature 0.4 at creation)
 *   narrator -> cardGame.narrator.chat (0.7)
 *   NPC chat -> cardGame.npc.chat      (0.8)
 * Rule: use the named config as-is if it exists (~/Chat, else library); otherwise clone Open Chat into ~/Chat.
 *
 * Drives the real CardGameDirector / CardGameNarrator / CardGameChatManager classes in the page, against the live
 * backend, as the shared test user (never admin). Vite-source spec (imports /src/), so it runs in the chromium-vite
 * project. Behind E2E_LLM_LIVE=1 (run with --workers=1) the director also sends one message through the live LLM.
 */
import { test, expect } from '@playwright/test';
import { login } from './helpers/auth.js';
import { ensureSharedTestUser } from './helpers/api.js';

const ROLES = [
    { key: 'director', config: 'cardGame.director.chat', temperature: 0.4 },
    { key: 'narrator', config: 'cardGame.narrator.chat', temperature: 0.7 },
    { key: 'npc', config: 'cardGame.npc.chat', temperature: 0.8 }
];

test.describe('Card game dedicated chat configs', () => {
    let testInfo = {};
    test.beforeAll(async ({ request }) => { testInfo = await ensureSharedTestUser(request); });

    test('each AI role clones Open Chat into its own config once, then keeps user edits', async ({ page }) => {
        test.setTimeout(240000);
        await login(page, { user: testInfo.testUserName, password: testInfo.testPassword });

        const run = (live) => page.evaluate(async ({ roles, live }) => {
            const { LLMConnector } = await import('/src/chat/LLMConnector.js');
            const { CardGameDirector } = await import('/src/cardGame/ai/director.js');
            const { CardGameNarrator } = await import('/src/cardGame/ai/narrator.js');
            const { CardGameChatManager } = await import('/src/cardGame/ai/chatManager.js');
            const api = async (method, path, body) => {
                let r = await fetch('/AccountManagerService7/rest' + path, {
                    method, credentials: 'include', headers: { 'Content-Type': 'application/json' },
                    body: body ? JSON.stringify(body) : undefined
                });
                let j = null; try { j = JSON.parse(await r.text()); } catch (e) { /* not json */ }
                return { status: r.status, json: j };
            };
            const suffix = 'dc-' + Date.now();
            const make = {
                director: async () => { let o = new CardGameDirector(); return [o, await o.initialize({ name: 'Test Opponent' }, 'high-fantasy', suffix)]; },
                narrator: async () => { let o = new CardGameNarrator(); return [o, await o.initialize(null, 'high-fantasy', suffix)]; },
                npc: async () => { let o = new CardGameChatManager(); return [o, await o.initialize({ name: 'Test NPC' }, { name: 'Test Player' }, 'high-fantasy', suffix)]; }
            };
            let out = { roles: {} };
            let openChat = await api('GET', '/chat/library/chat/' + encodeURIComponent('Open Chat'));
            out.openChatModel = openChat.json && openChat.json.model;
            for (let r of roles) {
                let res = { removed: false };
                let prior = await api('GET', '/chat/library/chat/' + encodeURIComponent(r.config));
                if (prior.status === 200 && prior.json && prior.json.objectId) {
                    res.priorGroupPath = prior.json.groupPath;
                    res.removed = (await api('DELETE', '/model/olio.llm.chatConfig/' + prior.json.objectId)).status === 200;
                }
                // 1) Create path
                let [o1, ok1] = await make[r.key]();
                res.ok1 = ok1; res.err1 = o1.lastError;
                if (ok1) {
                    let cfg = (await api('GET', '/model/olio.llm.chatConfig/' + o1.chatConfig.objectId + '/full')).json;
                    res.name = cfg.name; res.groupPath = cfg.groupPath; res.model = cfg.model;
                    res.temperature = cfg.chatOptions && cfg.chatOptions.temperature;
                    let sess = (await api('GET', '/model/olio.llm.chatRequest/' + o1.chatRequest.objectId + '/full')).json;
                    res.sessionConfig = sess && sess.chatConfig && sess.chatConfig.objectId;
                    res.cfgObjectId = cfg.objectId;
                    if (live && r.key === 'director') {
                        try {
                            let resp = await o1.chat('Reply with one short sentence: are you ready to play?');
                            res.reply = LLMConnector.extractContent(resp);
                        } catch (e) { res.replyError = String(e && e.message || e); }
                    }
                    await LLMConnector.deleteSession(o1.chatRequest, true);
                    // 2) User edit survives the next initialize (no template re-sync, no new clone)
                    res.patch = (await api('PATCH', '/model', { schema: 'olio.llm.chatConfig', id: cfg.id, objectId: cfg.objectId, model: 'user-picked-model' })).status;
                    let [o2, ok2] = await make[r.key]();
                    res.ok2 = ok2;
                    if (ok2) {
                        res.cfg2ObjectId = o2.chatConfig.objectId;
                        res.model2 = (await api('GET', '/model/olio.llm.chatConfig/' + cfg.objectId + '/full')).json.model;
                        await LLMConnector.deleteSession(o2.chatRequest, true);
                    }
                    await api('DELETE', '/model/olio.llm.chatConfig/' + cfg.objectId);
                }
                out.roles[r.key] = res;
            }
            return out;
        }, { roles: ROLES, live });

        let out = await run(!!process.env.E2E_LLM_LIVE);
        console.log('[cg-config] ' + JSON.stringify(out));
        expect(out.openChatModel, 'Open Chat template must resolve').toBeTruthy();
        for (let r of ROLES) {
            let res = out.roles[r.key];
            if (res.priorGroupPath) expect(res.priorGroupPath, r.config + ': a library copy would be used instead of a clone').toMatch(/\/home\/.*\/Chat$/);
            expect(res.ok1, r.config + ' first initialize: ' + res.err1).toBe(true);
            expect(res.name).toBe(r.config);
            expect(res.groupPath || '').toMatch(/\/Chat$/);
            expect(res.model, r.config + ' cloned from Open Chat').toBe(out.openChatModel);
            expect(res.temperature).toBeCloseTo(r.temperature, 5);
            expect(res.sessionConfig, 'session uses the dedicated config').toBe(res.cfgObjectId);
            expect(res.patch).toBe(200);
            expect(res.ok2).toBe(true);
            expect(res.cfg2ObjectId, r.config + ' reused, not re-cloned').toBe(res.cfgObjectId);
            expect(res.model2, r.config + ' user edit kept').toBe('user-picked-model');
        }
        if (process.env.E2E_LLM_LIVE) {
            expect(out.roles.director.replyError).toBeUndefined();
            expect((out.roles.director.reply || '').trim().length).toBeGreaterThan(0);
        } else {
            console.log('[cg-config] E2E_LLM_LIVE not set — I DID NOT send a message through the LLM');
        }
    });
});
