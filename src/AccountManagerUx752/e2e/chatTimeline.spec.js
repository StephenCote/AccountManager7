/**
 * Chat episodic timeline end to end (ChatWorkflowDesign §4.11 / §4.12, W2 "Visible"), as the SHARED TEST USER (never admin):
 *
 *   1. Setup over REST: two characters in ~/Characters, a chat config (resolved LLM route) with that character pair,
 *      a session on it; copy the library "rpg" workflow (POST /rest/chat/workflow/copy {sourceObjectId}), turn its
 *      memory.extract step into memory.episode with {"memoryEpisodeEvery":1} (PUT /rest/chat/workflow/{oid}), and attach the copy to the
 *      session (PUT /rest/chat/workflow/session/{oid} {workflowObjectId}).
 *   2. Two real turns through the chat pipeline (POST /rest/chat/text); the second is an obvious betrayal. Nothing is
 *      seeded directly: the interactions are produced by the workflow's memory.episode step.
 *   3. Poll GET /rest/chat/workflow/session/{oid}/interactions until interactions.length > 0 (up to ~180 s).
 *   4. UI: chat → the session → conversation panel → Memories → Timeline shows a timeline-entry with a non-empty
 *      timeline-type and a timeline-replies-ago.
 *
 * Why the turns go over REST and not the composer: the WebSocket is stubbed (required on the Docker stack — nginx drops the
 * session cookie on the WS upgrade, see .claude/rules/troubleshooting.md "Testing-environment gotchas"), and the composer
 * sends every turn over that WebSocket (LLMConnector.streamChat → page.wss.send("chat", …)). Through the stub a typed turn
 * never reaches the server. POST /rest/chat/text is the buffered entry of the same chat pipeline (chatWorkflow.spec.js
 * does the same).
 *
 * Live LLM: opt-in with E2E_LLM_LIVE=1, run with --workers=1. Quote the [e2e-llm] line.
 * Self-cleaning: deletes the session, the workflow copy, the chat config, the prompt config it created and the two
 * characters. The olio.interaction / tool.memory records the turns produced are NOT deleted (they belong to the product's
 * own storage; the test does not know their groups).
 */
import { test, expect, request as pwRequest } from '@playwright/test';
import { randomUUID } from 'crypto';
import { ensureSharedTestUser, ensureChatConfig, ensurePath, findPath, requireServices, resolveChatRoute, deleteObject } from './helpers/api.js';
import { ensureChatSessionsSidebar } from './helpers/nav.js';

const BASE_URL = process.env.PLAYWRIGHT_BASE_URL || 'https://localhost:8899';
const REST = BASE_URL + '/AccountManagerService7/rest';
const b64 = (s) => Buffer.from(s).toString('base64');

// localhost resolves to ::1 first; Docker only maps IPv4 (troubleshooting.md, gotcha 1).
test.use({ launchOptions: { args: ['--host-resolver-rules=MAP localhost 127.0.0.1'] } });

async function apiCtx(creds) {
    const ctx = await pwRequest.newContext({ baseURL: BASE_URL, ignoreHTTPSErrors: true });
    const lr = await ctx.post(REST + '/login', { data: { schema: 'auth.credential', organizationPath: '/Development',
        name: creds.testUserName, credential: b64(creds.testPassword), type: 'hashed_password' } });
    expect(lr.ok(), 'shared-user REST login').toBe(true);
    return ctx;
}

async function findNamed(ctx, type, name, orgId, fields, groupId) {
    const conds = [{ name: 'name', comparator: 'equals', value: name }, { name: 'organizationId', comparator: 'equals', value: orgId }];
    if (groupId) conds.push({ name: 'groupId', comparator: 'equals', value: groupId });
    const r = await ctx.post(REST + '/model/search', { data: { schema: 'io.query', type, cache: false, recordCount: 1,
        request: fields || ['id', 'objectId', 'name'], fields: conds } });
    expect(r.ok(), 'search ' + type + ' HTTP ' + r.status()).toBe(true);
    const res = (await r.json()).results || [];
    return res.length ? res[0] : null;
}

async function createCharacter(ctx, dir, firstName, lastName, gender) {
    const r = await ctx.post(REST + '/model', { data: { schema: 'olio.charPerson', name: firstName + ' ' + lastName,
        firstName, lastName, gender, age: 30, race: ['E'], groupId: dir.id, groupPath: dir.path } });
    expect(r.ok(), 'create character ' + firstName + ' HTTP ' + r.status()).toBe(true);
    const c = await r.json();
    expect(c && c.objectId, 'character ' + firstName).toBeTruthy();
    return c;
}

/// Login the page as the shared user with the WebSocket stubbed BEFORE the first goto (chapBook.spec.js loginAsSharedUser).
async function loginAsSharedUser(page, creds) {
    const resp = await page.request.post(REST + '/login', { data: { schema: 'auth.credential', organizationPath: '/Development',
        name: creds.testUserName, credential: b64(creds.testPassword), type: 'hashed_password' } });
    if (!resp.ok() && resp.status() !== 204) throw new Error('API login failed: HTTP ' + resp.status());
    await page.addInitScript(() => {
        window.WebSocket = class StubWS {
            constructor(url) {
                this.url = url;
                this.readyState = 0;
                this.onopen = null; this.onclose = null;
                this.onmessage = null; this.onerror = null;
                this.bufferedAmount = 0; this.extensions = ''; this.protocol = '';
                setTimeout(() => {
                    this.readyState = 1;
                    if (this.onopen) this.onopen({ type: 'open', target: this });
                }, 50);
            }
            send() {}
            close() { this.readyState = 3; }
            addEventListener() {} removeEventListener() {} dispatchEvent() { return true; }
        };
        window.WebSocket.CONNECTING = 0;
        window.WebSocket.OPEN = 1;
        window.WebSocket.CLOSING = 2;
        window.WebSocket.CLOSED = 3;
    });
    await page.goto('/', { timeout: 30000 });
    await page.waitForFunction(() => window.location.hash.includes('/main') && document.querySelector('[role="main"]'), null, { timeout: 30000 });
}

test.describe('Chat timeline — memory.episode produces interactions; Memories → Timeline lists them', () => {
    test.describe.configure({ mode: 'serial' });
    test.skip(!process.env.E2E_LLM_LIVE, 'live LLM test — set E2E_LLM_LIVE=1 and run with --workers=1');

    let creds, orgId, cfg, pcfg, session, sessionName, wfOid, sysChar, usrChar;

    test.beforeAll(async ({ request }) => {
        test.setTimeout(180000);
        creds = await ensureSharedTestUser(request);
        await requireServices(test, ['llm']);
        await resolveChatRoute();
        const sfx = randomUUID().slice(0, 8);
        const cfgName = await ensureChatConfig(request, null, { configName: 'e2e-chat-timeline-' + sfx });
        expect(cfgName, 'chat config for the turns').toBeTruthy();

        const ctx = await apiCtx(creds);
        try {
            const chatDir = await ensurePath(ctx, 'auth.group', 'data', '~/Chat');
            orgId = chatDir.organizationId;
            cfg = await findNamed(ctx, 'olio.llm.chatConfig', cfgName, orgId, ['id', 'objectId', 'name'], chatDir.id);
            expect(cfg && cfg.objectId, 'chat config ' + cfgName).toBeTruthy();

            // The character pair the episodes are between (interactions are pairwise: actor / interactor).
            const charDir = await ensurePath(ctx, 'auth.group', 'data', '~/Characters');
            sysChar = await createCharacter(ctx, charDir, 'Mara', 'Timeline' + sfx, 'female');
            usrChar = await createCharacter(ctx, charDir, 'Tom', 'Timeline' + sfx, 'male');
            const pr = await ctx.patch(REST + '/model', { data: { schema: 'olio.llm.chatConfig', id: cfg.id, objectId: cfg.objectId,
                systemCharacter: { schema: 'olio.charPerson', id: sysChar.id, objectId: sysChar.objectId },
                userCharacter: { schema: 'olio.charPerson', id: usrChar.id, objectId: usrChar.objectId } } });
            expect(pr.ok(), 'PATCH chat config characters HTTP ' + pr.status()).toBe(true);
            const full = await (await ctx.get(REST + '/model/olio.llm.chatConfig/' + cfg.objectId + '/full')).json();
            expect(full.systemCharacter && full.systemCharacter.objectId, 'system character persisted').toBe(sysChar.objectId);
            expect(full.userCharacter && full.userCharacter.objectId, 'user character persisted').toBe(usrChar.objectId);

            // Prompt config + session (same shape as chatWorkflow.spec.js).
            const promptDir = await ensurePath(ctx, 'auth.group', 'data', '~/Prompts');
            const pcName = 'e2e-chat-timeline-prompt';
            pcfg = await findNamed(ctx, 'olio.llm.promptConfig', pcName, orgId);
            if (!pcfg) {
                const pc = await ctx.post(REST + '/model', { data: { schema: 'olio.llm.promptConfig', name: pcName, groupId: promptDir.id, groupPath: promptDir.path,
                    system: ['You are Mara, a thief in a fantasy city, talking with your partner Tom. Stay in character and answer in two or three sentences.'] } });
                expect(pc.ok(), 'create promptConfig HTTP ' + pc.status()).toBe(true);
                pcfg = await findNamed(ctx, 'olio.llm.promptConfig', pcName, orgId);
            }
            expect(pcfg && pcfg.objectId, 'promptConfig').toBeTruthy();
            sessionName = 'e2e-timeline-' + sfx;
            const nr = await ctx.post(REST + '/chat/new', { data: { schema: 'olio.llm.chatRequest', name: sessionName,
                chatConfig: { schema: 'olio.llm.chatConfig', id: cfg.id, objectId: cfg.objectId },
                promptConfig: { schema: 'olio.llm.promptConfig', id: pcfg.id, objectId: pcfg.objectId } } });
            expect(nr.status(), '/chat/new').toBe(200);
            session = await nr.json();
            expect(session && session.objectId, 'session').toBeTruthy();

            // Copy the library rpg workflow, enable memory.episode every turn, attach the copy to the session.
            const lib = await findPath(ctx, 'auth.group', 'data', '/Library/Workflows');
            expect(lib && lib.id, '/Library/Workflows group').toBeTruthy();
            const rpg = await findNamed(ctx, 'olio.llm.workflow', 'rpg', orgId, ['id', 'objectId', 'name'], lib.id);
            expect(rpg && rpg.objectId, 'library rpg workflow').toBeTruthy();
            const cr = await ctx.post(REST + '/chat/workflow/copy', { data: { sourceObjectId: rpg.objectId, name: 'e2e-timeline-rpg-' + sfx } });
            expect(cr.ok(), 'copy rpg HTTP ' + cr.status() + ' ' + (await cr.text()).slice(0, 200)).toBe(true);
            wfOid = (await cr.json()).objectId;
            expect(wfOid, 'workflow copy objectId').toBeTruthy();

            const wf = await (await ctx.get(REST + '/model/olio.llm.workflow/' + wfOid + '/full')).json();
            // The library rpg keeps memory.extract until memory.episode passes acceptance (ChatWorkflowDesign §10.1), and an
            // org seeded before W2 keeps its old rows (seeding is create-only). Either way: turn the copy's memory.extract
            // step into memory.episode (same key and edges), exactly what a user does in the editor.
            let episode = (wf.steps || []).find((s) => s.stepType === 'memory.episode');
            if (!episode) {
                const ext = (wf.steps || []).find((s) => s.stepType === 'memory.extract');
                expect(ext, 'the rpg workflow carries a memory.extract or memory.episode step (steps: ' + (wf.steps || []).map((s) => s.stepType).join(',') + ')').toBeTruthy();
                ext.stepType = 'memory.episode';
                ext.params = '{}';
                episode = ext;
            }
            const params = Object.assign(JSON.parse(episode.params || '{}'), { memoryEpisodeEvery: 1 });
            const body = {
                schema: 'olio.llm.workflow',
                name: wf.name,
                description: wf.description || '',
                graphVersion: Number.isFinite(wf.graphVersion) ? wf.graphVersion : 1,
                steps: wf.steps.map((s) => Object.assign({ schema: 'olio.llm.workflowStep' }, s,
                    s.stepType === 'memory.episode' ? { enabled: true, params: JSON.stringify(params) } : {})),
                edges: (wf.edges || []).map((e) => ({ schema: 'olio.llm.workflowEdge', from: e.from, to: e.to }))
            };
            const ur = await ctx.put(REST + '/chat/workflow/' + wfOid, { data: body });
            const urText = await ur.text();
            console.log('[chatTimeline] PUT workflow HTTP ' + ur.status() + ' ' + urText.slice(0, 200));
            expect(ur.ok(), 'PUT workflow').toBe(true);
            const saved = await (await ctx.get(REST + '/model/olio.llm.workflow/' + wfOid + '/full')).json();
            const savedEp = saved.steps.find((s) => s.stepType === 'memory.episode');
            expect(savedEp.enabled, 'memory.episode enabled').toBe(true);
            expect(JSON.parse(savedEp.params || '{}').memoryEpisodeEvery).toBe(1);

            const sr = await ctx.put(REST + '/chat/workflow/session/' + session.objectId, { data: { workflowObjectId: wfOid } });
            expect(sr.ok(), 'attach workflow to session HTTP ' + sr.status()).toBe(true);
            const info = await sr.json();
            expect(info.resolved && info.resolved.objectId, 'session resolves to the copy').toBe(wfOid);
        } finally {
            await ctx.dispose();
        }
    });

    test.afterAll(async () => {
        if (!creds) return;
        const ctx = await apiCtx(creds);
        try {
            if (session && session.objectId) await deleteObject(ctx, 'olio.llm.chatRequest', session.objectId);
            if (wfOid) await deleteObject(ctx, 'olio.llm.workflow', wfOid);
            if (cfg && cfg.objectId) await deleteObject(ctx, 'olio.llm.chatConfig', cfg.objectId);
            if (sysChar && sysChar.objectId) await deleteObject(ctx, 'olio.charPerson', sysChar.objectId);
            if (usrChar && usrChar.objectId) await deleteObject(ctx, 'olio.charPerson', usrChar.objectId);
            console.log('[chatTimeline] cleanup session=' + (session && session.objectId) + ' workflow=' + wfOid + ' config=' + (cfg && cfg.objectId));
        } finally {
            await ctx.dispose();
        }
    });

    test('two turns (the second a betrayal) produce a timeline entry shown under Memories → Timeline', async ({ page }) => {
        test.setTimeout(720000);
        page.on('pageerror', (e) => console.log('[pageerror] ' + e.message));

        const ctx = await apiCtx(creds);
        let timeline = null;
        try {
            const turns = [
                'Mara, I am glad we are partners on this job. Let us plan how we get into the duke\'s vault together.',
                'I stole the map and sold you out to the guards.'
            ];
            for (const message of turns) {
                const turn = await ctx.post(REST + '/chat/text', { timeout: 400000,
                    data: Object.assign({}, session, { uid: randomUUID(), message }) });
                const text = await turn.text();
                console.log('[chatTimeline] /chat/text HTTP ' + turn.status() + ' ' + text.slice(0, 160).replace(/\s+/g, ' '));
                expect(turn.status(), '/chat/text').toBe(200);
            }

            // memory.episode runs in the POST phase, after the reply is returned — poll for its interactions.
            const deadline = Date.now() + 180000;
            let lastStatus = 0;
            while (Date.now() < deadline) {
                const r = await ctx.get(REST + '/chat/workflow/session/' + session.objectId + '/interactions');
                lastStatus = r.status();
                if (r.ok()) {
                    timeline = await r.json();
                    if (timeline && Array.isArray(timeline.interactions) && timeline.interactions.length > 0) break;
                }
                await new Promise((res) => setTimeout(res, 5000));
            }
            console.log('[chatTimeline] interactions HTTP ' + lastStatus + ' ' + JSON.stringify(timeline).slice(0, 600));
            expect(timeline && timeline.interactions && timeline.interactions.length, 'interactions produced by memory.episode').toBeGreaterThan(0);
            // Two turns = system + 4 messages; the history reads the session ($flex ref) to count them and say "N replies ago".
            expect(timeline.messageCount, 'history counts the session messages').toBeGreaterThanOrEqual(5);

            const info = await (await ctx.get(REST + '/chat/workflow/session/' + session.objectId)).json();
            const trace = info.instance && info.instance.lastTrace;
            if (trace) console.log('[chatTimeline] last trace steps=' + trace.steps.map((s) => s.key + ':' + s.stepType + ':' + s.status).join(','));
        } finally {
            await ctx.dispose();
        }

        // UI: Memories → Timeline.
        await loginAsSharedUser(page, creds);
        await page.goto('/#!/chat');
        await page.waitForTimeout(2000);
        const cancel = page.locator('div.fixed.inset-0 button:has-text("Cancel")').first();
        if (await cancel.isVisible({ timeout: 1500 }).catch(() => false)) await cancel.click();
        const sidebar = await ensureChatSessionsSidebar(page);
        const filter = sidebar.locator('input[placeholder="Filter sessions..."]').first();
        if (await filter.isVisible({ timeout: 3000 }).catch(() => false)) await filter.fill(sessionName);
        await sidebar.locator('div.group.cursor-pointer', { hasText: sessionName }).first().click();
        const toggle = page.locator('[data-testid="chat-panel-toggle"]');
        if ((await toggle.getAttribute('aria-pressed')) !== 'true') await toggle.click();
        await page.locator('[data-testid="chat-panel-tab-memories"]').click();

        const paneToggle = page.locator('[data-testid="memory-timeline-toggle"]');
        await expect(paneToggle).toBeVisible({ timeout: 20000 });
        await expect(page.locator('[data-testid="memory-timeline"]'), 'the memory list is the default view').toHaveCount(0);
        await paneToggle.locator('[data-pane="timeline"]').click();
        const tl = page.locator('[data-testid="memory-timeline"]');
        await expect(tl).toBeVisible({ timeout: 20000 });
        const entries = tl.locator('[data-testid="timeline-entry"]');
        await expect(entries.first()).toBeVisible({ timeout: 20000 });
        expect(await entries.count(), 'UI entries match the REST timeline').toBe(timeline.interactions.length);
        const type = (await entries.first().locator('[data-testid="timeline-type"]').textContent() || '').trim();
        console.log('[chatTimeline] first UI entry type=' + type);
        expect(type.length, 'timeline-type is non-empty').toBeGreaterThan(0);
        await expect(entries.first().locator('[data-testid="timeline-replies-ago"]')).toBeVisible();
        await expect(entries.first().locator('[data-testid="timeline-replies-ago"]')).toHaveText(/repl/);
        await page.screenshot({ path: 'e2e/screenshots/chatTimeline-memories-timeline.png' });
    });
});
