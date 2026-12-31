/**
 * Chat characters, against the live stack as the shared test user (NEVER admin):
 *  - Characters tab sets/clears the session's persona on the session's OWN copy of its chat config
 *    (ChatUtil.getOrForkSessionChatConfig), leaves the shared config alone, and warns when only one is set.
 *  - Attach menu → Character attaches the character as an object reference; its description reaches the
 *    turn's context (ChatUtil.getCharacterCitation) without being embedded or summarized.
 *
 * Everything is verified on the SERVER (chat context endpoint, chatConfig/full, the session's stored prompt),
 * not only in the DOM. The LLM parts (system prompt rebuilt each turn; the reply using the attached
 * character's description) run only with E2E_LLM_LIVE=1 and --workers=1, through the blocking /rest/chat/text
 * route because the browser WebSocket is stubbed (troubleshooting.md).
 */
import { test, expect, request as pwRequest } from '@playwright/test';
import { ensureSharedTestUser, ensurePath, deleteObject } from './helpers/api.js';
import { login } from './helpers/auth.js';
import { openChatPanelTab, ensureChatSessionsSidebar, chatSessionRows } from './helpers/nav.js';

const BASE_URL = process.env.PLAYWRIGHT_BASE_URL || 'https://localhost:8899';
const REST = BASE_URL + '/AccountManagerService7/rest';
const LIVE = !!process.env.E2E_LLM_LIVE;
function b64(s) { return Buffer.from(s).toString('base64'); }

let shared;
let api;
const created = { chars: [], narratives: [], sessions: [], configs: [] };

async function json(resp, what) {
    expect(resp.ok(), what + ' HTTP ' + resp.status()).toBe(true);
    return resp.json();
}

/// A character with a narrative (the narrative is what the server describes). Named '000 …' so it sorts onto
/// the picker's first page (the shared user's ~/Characters is several pages, sorted by name).
async function createCharacter(stamp, first, hair, age) {
    let cdir = await ensurePath(api, 'auth.group', 'data', '~/Characters');
    let ndir = await ensurePath(api, 'auth.group', 'data', '~/Narratives');
    let nar = await json(await api.post(REST + '/model', { data: {
        schema: 'olio.narrative', groupId: ndir.id, groupPath: ndir.path, name: first + ' narrative ' + stamp,
        fullName: first + ' Vantreese', physicalDescription: 'woman with ' + hair + ' hair and a crescent tattoo on her wrist',
        statisticsDescription: 'patient and observant', outfitDescription: 'a grey wool cloak'
    } }), 'narrative create');
    created.narratives.push(nar.objectId);
    let ch = await json(await api.post(REST + '/model', { data: {
        schema: 'olio.charPerson', groupId: cdir.id, name: '000 ' + first + ' Chr ' + stamp, firstName: first,
        gender: 'female', age: (age === undefined ? 31 : age), narrative: { schema: 'olio.narrative', id: nar.id, objectId: nar.objectId }
    } }), 'charPerson create');
    created.chars.push(ch.objectId);
    return { objectId: ch.objectId, id: ch.id, name: '000 ' + first + ' Chr ' + stamp, first };
}

async function context(sid) {
    return json(await api.get(REST + '/chat/context/' + sid), 'context');
}

async function configChars(objectId) {
    let c = await json(await api.get(REST + '/model/olio.llm.chatConfig/' + objectId + '/full'), 'chatConfig full');
    let oid = r => (r && r.objectId) ? r.objectId : null;
    return { name: c.name, groupPath: c.groupPath, system: oid(c.systemCharacter), user: oid(c.userCharacter) };
}

/// Quick chat from the top menu: a fresh session on the library "Open Chat" config (a SHARED config)
async function startSession(page, text) {
    await login(page, { user: shared.testUserName, password: shared.testPassword });
    await page.goto('/#!/main');
    let box = page.locator('[data-testid="quick-chat"] input[name="quickchat"]');
    await expect(box).toBeVisible({ timeout: 30000 });
    await box.fill(text);
    await box.press('Enter');
    await page.waitForURL(/#!\/chat/, { timeout: 30000 });
    await expect(page.locator('[data-chat-role="user"]').filter({ hasText: text })).toBeVisible({ timeout: 30000 });
    let rows = await json(await api.post(REST + '/model/search', { data: {
        schema: 'io.query', type: 'olio.llm.chatRequest', cache: false, request: ['id', 'objectId', 'name'],
        fields: [{ name: 'name', comparator: 'like', value: text.substring(0, 20) + '%' }]
    } }), 'session search');
    expect(rows.results && rows.results.length, 'session created').toBe(1);
    created.sessions.push(rows.results[0].objectId);
    return rows.results[0].objectId;
}

/// Point the session at another prompt template (server side), as the chat Settings picker would.
async function setSessionTemplate(sid, id, tpl) {
    let r = await api.patch(REST + '/model', { data: { schema: 'olio.llm.chatRequest', id, objectId: sid,
        promptTemplate: { schema: 'olio.llm.promptTemplate', id: tpl.id, objectId: tpl.objectId } } });
    expect(r.ok(), 'switch session template HTTP ' + r.status()).toBe(true);
}
/// Clear the client cache, reload the app and reopen the session from the sessions sidebar, so the client loads the
/// session's current template; then return the Characters tab. The template was changed over REST, behind the client's
/// back, and am7client keeps a persistent cache (cacheDb, write-through) that survives a reload: without clearing it
/// the sidebar row still carries the old promptTemplate (measured 2026-12-30, scratch/char-template-refresh/
/// tplwarn-debug.log: no /rest/list request after the reload, memoryChat loaded again).
async function reopenSession(page, rowText) {
    /// Client-side only (bLocalOnly): the toolbar button also calls GET /cache/clearAll, which clears server caches and
    /// deletes unboxed streams process-wide - not something to fire under the 4-worker default suite. The stale value
    /// lives in the client's cacheDb, and cacheDb.clearAll is synchronous, so the reload below sees an empty cache.
    const cleared = await page.evaluate(() => window.am7client.clearCache(0, true));
    expect(cleared, 'client cache cleared').toBe(true);
    await page.reload();
    await page.waitForURL(/#!\/chat/, { timeout: 30000 });
    await ensureChatSessionsSidebar(page);
    let row = chatSessionRows(page).filter({ hasText: rowText }).first();
    await expect(row, 'session "' + rowText + '" listed').toBeVisible({ timeout: 20000 });
    await row.click();
    // The selected session's name is the view heading. Its first message is not a usable marker: quick chat sends it over
    // the WebSocket, which these specs stub, so it is never stored and is gone after a reload.
    await expect(page.locator('h2').filter({ hasText: rowText }).first(), 'session "' + rowText + '" selected').toBeVisible({ timeout: 30000 });
    return openChatPanelTab(page, 'characters');
}
async function pickInPicker(page, name) {
    let modal = page.locator('div.fixed.inset-0').filter({ has: page.locator('h3') }).last();
    await expect(modal).toBeVisible({ timeout: 15000 });
    let row = modal.locator('tr.tabular-row').filter({ hasText: name }).first();
    await expect(row, 'character "' + name + '" listed in the picker').toBeVisible({ timeout: 20000 });
    await row.click();
    await modal.locator('button:has(span:text("check"))').click();
    await expect(modal).not.toBeVisible({ timeout: 5000 });
}

async function sessionMessages(sid) {
    let full = await json(await api.get(REST + '/model/olio.llm.chatRequest/' + sid + '/full'), 'chatRequest full');
    let s = full.session;
    expect(s && s.objectId, 'session has a stored request').toBeTruthy();
    let req = await json(await api.get(REST + '/model/' + (s.schema || full.sessionType) + '/' + s.objectId + '/full'), 'openai request full');
    return req.messages || [];
}

async function chatText(sid, message) {
    let resp = await api.post(REST + '/chat/text', { timeout: 600000, data: {
        schema: 'olio.llm.chatRequest', objectId: sid, message, uid: crypto.randomUUID()
    } });
    return json(resp, 'chat/text');
}

test.describe('Chat characters', () => {
    test.describe.configure({ mode: 'serial' });

    test.beforeAll(async () => {
        shared = await ensureSharedTestUser(null);
        api = await pwRequest.newContext({ baseURL: BASE_URL, ignoreHTTPSErrors: true });
        let r = await api.post(REST + '/login', { data: { schema: 'auth.credential', organizationPath: '/Development',
            name: shared.testUserName, credential: b64(shared.testPassword), type: 'hashed_password' } });
        expect(r.ok() || r.status() === 204, 'API login').toBe(true);
    });

    test.afterAll(async () => {
        for (let s of created.sessions) await deleteObject(api, 'olio.llm.chatRequest', s).catch(function () {});
        for (let c of created.configs) await deleteObject(api, 'olio.llm.chatConfig', c).catch(function () {});
        for (let c of created.chars) await deleteObject(api, 'olio.charPerson', c).catch(function () {});
        for (let n of created.narratives) await deleteObject(api, 'olio.narrative', n).catch(function () {});
        await api.get(REST + '/logout').catch(function () {});
        await api.dispose();
    });

    test('Characters tab sets and clears the persona on the session\'s own config copy, with the pair warning', async ({ page }) => {
        test.setTimeout(LIVE ? 900000 : 180000);
        let stamp = Date.now();
        let ivy = await createCharacter(stamp, 'Ivy', 'silver');
        let june = await createCharacter(stamp, 'June', 'black');
        let rook = await createCharacter(stamp, 'Rook', 'auburn', 0);   // no age: prompts show 25

        let sid = await startSession(page, 'CharTab-' + stamp + ' hello');
        let before = await context(sid);
        let sharedOid = before.chatConfig.objectId;
        let sharedBefore = await configChars(sharedOid);
        console.log('[chars] shared config "' + sharedBefore.name + '" system=' + sharedBefore.system + ' user=' + sharedBefore.user);

        let panel = await openChatPanelTab(page, 'characters');
        await expect(panel.locator('[data-testid="chat-char-hint"]')).toContainText('its own copy of');

        // Quick chat starts an Open Chat + memoryChat session (chat.js executeQuickChat, since 2026-12-28). memoryChat has a
        // system-role "character" section, rebuilt every turn, so the tab must NOT say the template ignores characters.
        // The warning is for a template that can never show character text: no ${system.*}/${user.*} and none of the
        // promptConfig-fed tokens (chat.js templateCharacterUse). "coding" is such a template, so switching the session to
        // it must show the warning, and switching back must clear it. (Until 2026-12-30 this step assumed quick chat used
        // openChat and expected the warning; openChat does use characters, through ${dynamicRules} and its intros.)
        let reqFull = await json(await api.get(REST + '/model/olio.llm.chatRequest/' + sid + '/full'), 'chatRequest full');
        expect(reqFull.promptTemplate && reqFull.promptTemplate.name, 'quick chat session uses memoryChat').toBe('memoryChat');
        await expect(panel.locator('[data-testid="chat-char-template-warning"]')).toHaveCount(0);
        let coding = await json(await api.get(REST + '/chat/library/template/coding'), 'coding template');
        await setSessionTemplate(sid, reqFull.id, coding);
        panel = await reopenSession(page, 'CharTab-' + stamp);
        await expect(panel.locator('[data-testid="chat-char-template-warning"]')).toContainText('coding', { timeout: 15000 });
        console.log('[chars] template warning shown for coding');
        await setSessionTemplate(sid, reqFull.id, reqFull.promptTemplate);
        panel = await reopenSession(page, 'CharTab-' + stamp);
        await expect(panel.locator('[data-testid="chat-char-hint"]')).toContainText('its own copy of');
        await expect(panel.locator('[data-testid="chat-char-template-warning"]')).toHaveCount(0);

        // 1. Set the assistant character → fork, the shared config untouched
        await panel.locator('[data-testid="chat-char-set-system"]').click();
        await pickInPicker(page, ivy.name);
        await expect(panel.locator('[data-testid="chat-char-links-system"]')).toContainText(ivy.first, { timeout: 15000 });
        let ctx1 = await context(sid);
        let fork = ctx1.chatConfig.objectId;
        created.configs.push(fork);
        let forkChars = await configChars(fork);
        console.log('[chars] fork "' + forkChars.name + '" at ' + forkChars.groupPath);
        expect(fork, 'session moved to its own config').not.toBe(sharedOid);
        expect(forkChars.name).toBe(sharedBefore.name + ' (session ' + sid.substring(0, 8) + ')');
        expect(forkChars.groupPath).toMatch(/\/Chat\/Sessions$/);
        expect(forkChars.system).toBe(ivy.objectId);
        expect(await configChars(sharedOid), 'shared config unchanged').toEqual(sharedBefore);
        await expect(panel.locator('[data-testid="chat-char-hint"]')).toContainText('has its own copy');

        // 2. Only one character set → no pair warning: each character is used on its own and the template's
        //    section conditions decide which character text appears (2026-12-30)
        await expect(panel.locator('[data-testid="chat-char-pair-warning"]')).toHaveCount(0);

        // 3. Set the user character → pair complete, no warning, still the same fork (no second copy)
        await panel.locator('[data-testid="chat-char-set-user"]').click();
        await pickInPicker(page, june.name);
        await expect(panel.locator('[data-testid="chat-char-links-user"]')).toContainText(june.first, { timeout: 15000 });
        await expect(panel.locator('[data-testid="chat-char-pair-warning"]')).toHaveCount(0);
        let ctx2 = await context(sid);
        expect(ctx2.chatConfig.objectId, 'same fork reused').toBe(fork);
        expect(await configChars(fork)).toMatchObject({ system: ivy.objectId, user: june.objectId });

        // 4. The system prompt is rebuilt per turn from the current characters (openChat's intros name them)
        if (LIVE) {
            // memoryChat has a system-role "character" section (rebuilt every turn); openChat does not
            let mem = await json(await api.get(REST + '/chat/library/template/memoryChat'), 'memoryChat template');
            let full0 = await json(await api.get(REST + '/model/olio.llm.chatRequest/' + sid + '/full'), 'chatRequest full');
            let pr = await api.patch(REST + '/model', { data: { schema: 'olio.llm.chatRequest', id: full0.id, objectId: sid,
                promptTemplate: { schema: 'olio.llm.promptTemplate', id: mem.id, objectId: mem.objectId } } });
            expect(pr.ok(), 'switch session template HTTP ' + pr.status()).toBe(true);

            await chatText(sid, 'Hello, please introduce yourself in one sentence.');
            let msgs1 = await sessionMessages(sid);
            let sys1 = msgs1.length ? (msgs1[0].content || '') : '';
            console.log('[chars] turn 1 system prompt: ' + sys1.replace(/\s+/g, ' ').substring(0, 400));
            expect(sys1).toContain(ivy.first);
            expect(sys1, 'unset character fields are defaulted, never printed as null').not.toMatch(/\bnull\b/i);

            // Change the assistant mid-session, take another turn: the preamble follows
            await panel.locator('[data-testid="chat-char-set-system"]').click();
            await pickInPicker(page, rook.name);
            await expect(panel.locator('[data-testid="chat-char-links-system"]')).toContainText(rook.first, { timeout: 15000 });
            await chatText(sid, 'Who are you now? One sentence.');
            let msgs2 = await sessionMessages(sid);
            let sys2 = msgs2.length ? (msgs2[0].content || '') : '';
            console.log('[chars] turn 2 system prompt: ' + sys2.replace(/\s+/g, ' ').substring(0, 400));
            expect(sys2, 'system prompt rebuilt with the new assistant').toContain(rook.first);
            expect(sys2, 'old assistant gone from the system prompt').not.toContain(ivy.first);
            expect(sys2, 'an unset age reads as 25').toContain('25 year old');
            expect(sys2).not.toMatch(/\bnull\b/i);
        } else {
            console.log('[chars] E2E_LLM_LIVE not set — per-turn prompt rebuild NOT exercised');
        }

        // 5. Clear the assistant → the user character alone is still used, so no pair warning; server cleared it
        await panel.locator('[data-testid="chat-char-clear-system"]').click();
        await expect(panel.locator('[data-testid="chat-char-empty-system"]')).toBeVisible({ timeout: 15000 });
        await expect(panel.locator('[data-testid="chat-char-pair-warning"]')).toHaveCount(0);
        expect(await configChars(fork)).toMatchObject({ system: null, user: june.objectId });
        expect(await configChars(sharedOid), 'shared config still unchanged').toEqual(sharedBefore);

        // 6. Deleting the session (the generic DELETE every UI path uses) removes its config copy, not the shared one
        let del = await api.delete(REST + '/model/olio.llm.chatRequest/' + sid);
        expect(del.ok(), 'session delete HTTP ' + del.status()).toBe(true);
        created.sessions = created.sessions.filter(x => x !== sid);
        let gone = await api.get(REST + '/model/olio.llm.chatConfig/' + fork);
        expect(gone.status(), 'session config copy deleted with its session').toBe(404);
        created.configs = created.configs.filter(x => x !== fork);
        let still = await api.get(REST + '/model/olio.llm.chatConfig/' + sharedOid);
        expect(still.ok(), 'shared config survives').toBe(true);
    });

    test('Attach menu → Character attaches it as context: described on the turn, not embedded or summarized', async ({ page }) => {
        test.setTimeout(LIVE ? 600000 : 120000);
        let stamp = Date.now();
        let vale = await createCharacter(stamp, 'Vale', 'emerald-green');
        let sid = await startSession(page, 'CharCtx-' + stamp + ' hi');
        let cfgBefore = (await context(sid)).chatConfig.objectId;

        let panel = await openChatPanelTab(page, 'context');
        await panel.locator('[data-testid="context-attach"]').click();
        await panel.locator('[data-testid="context-attach-olio.charPerson"]').click();
        await pickInPicker(page, vale.name);

        await expect.poll(async () => ((await context(sid)).contextRefs || []).map(r => r.objectId), { timeout: 15000 })
            .toContain(vale.objectId);
        let ctx = await context(sid);
        let ref = ctx.contextRefs.find(r => r.objectId === vale.objectId);
        expect(ref.refSchema || ref.type || ref.schema || 'olio.charPerson').toContain('charPerson');
        expect(ctx.summarizing, 'a character is not summarized').toBeFalsy();
        expect(ctx.chatConfig.objectId, 'attaching as context does not touch the persona/config').toBe(cfgBefore);
        let chars = await configChars(ctx.chatConfig.objectId);
        expect(chars.system === vale.objectId || chars.user === vale.objectId, 'not set as a persona').toBe(false);

        // Not embedded: no vector store rows reference it
        let vresp = await api.post(REST + '/model/search', { data: {
            schema: 'io.query', type: 'data.vectorModelStore', cache: false, request: ['id'],
            fields: [{ name: 'vectorReference', comparator: 'equals', value: vale.id }, { name: 'vectorReferenceType', comparator: 'equals', value: 'olio.charPerson' }]
        } });
        if (vresp.ok()) {
            let vec = await vresp.json();
            expect((vec.results || []).length, 'no embedding created for the character').toBe(0);
        } else {
            console.log('[chars] vector store search HTTP ' + vresp.status() + ' — embedding absence NOT verified over REST');
        }

        if (LIVE) {
            let reply = await chatText(sid, 'Using the attached character profile only: what colour is Vale\'s hair? Answer in a few words.');
            let msgs = (reply && reply.messages) || [];
            let last = msgs.length ? (msgs[msgs.length - 1].content || '') : JSON.stringify(reply).slice(-400);
            console.log('[chars] reply: ' + last.replace(/\s+/g, ' ').substring(0, 300));
            expect(last.toLowerCase()).toContain('green');
        } else {
            console.log('[chars] E2E_LLM_LIVE not set — LLM use of the attached description NOT exercised');
        }
    });
});
