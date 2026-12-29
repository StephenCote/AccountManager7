/**
 * Third-party character references in chat (@[Name](objectId), 2026-12-29), against the live stack as the shared
 * test user (NEVER admin).
 *
 *  1. Composer (no LLM): typing "@" + part of a name opens the typeahead (Favorites, then ~/Characters — two separate
 *     queries); Enter picks the character and inserts the token WITHOUT sending; the toolbar button inserts a second
 *     reference through the generic ObjectPicker; a favorite outside ~/Characters is offered.
 *  2. Memories (no LLM): memories injected for prefab characters and a prefab chat (the shared user's memories are
 *     cleared, so the test makes its own) open in a new tab, list the referenced character, and save without
 *     disturbing the referencedPersons participation.
 *  3. Server path (E2E_LLM_LIVE=1, --workers=1, through the blocking /rest/chat/text route because the browser
 *     WebSocket is stubbed — troubleshooting.md):
 *       - the stored session keeps the raw token (history is a durable link to the record);
 *       - the reply uses a detail that only the injected "Referenced characters" block carries (the character's age);
 *       - a forced memory extraction records the character on the memory (tool.memory.referencedPersons participation);
 *       - the reloaded chat renders the token as a character chip, not a raw token / broken link.
 */
import { test, expect, request as pwRequest } from '@playwright/test';
import { ensureSharedTestUser, ensurePath, deleteObject, ensureChatConfig } from './helpers/api.js';
import { login } from './helpers/auth.js';
import { openChat, chatNewSessionButton, chatSessionRows, openChatPanelTab } from './helpers/nav.js';

const BASE_URL = process.env.PLAYWRIGHT_BASE_URL || 'https://localhost:8899';
const REST = BASE_URL + '/AccountManagerService7/rest';
const LIVE = !!process.env.E2E_LLM_LIVE;
function b64(s) { return Buffer.from(s).toString('base64'); }

let shared;
let api;
const created = { chars: [], narratives: [], sessions: [], configs: [], memories: [], favorites: [] };
let favGroup = null;

/// Same stub as helpers/auth.js login(), but on the CONTEXT so a tab the app opens (target=_blank) gets it too —
/// otherwise the real WebSocket closes (Docker nginx drops the cookie on the upgrade) and the tab is sent to #!/sig.
async function stubWebSocketForContext(context) {
    await context.addInitScript(() => {
        window.WebSocket = class StubWS {
            constructor(url) {
                this.url = url; this.readyState = 0; this.onopen = null; this.onclose = null;
                this.onmessage = null; this.onerror = null; this.bufferedAmount = 0; this.extensions = ''; this.protocol = '';
                setTimeout(() => { this.readyState = 1; if (this.onopen) this.onopen({ type: 'open', target: this }); }, 50);
            }
            send() {} close() { this.readyState = 3; }
            addEventListener() {} removeEventListener() {} dispatchEvent() { return true; }
        };
        window.WebSocket.CONNECTING = 0; window.WebSocket.OPEN = 1; window.WebSocket.CLOSING = 2; window.WebSocket.CLOSED = 3;
    });
}

/// The shared user's Favorites bucket (created by the Ux on first use — pageClient favorites()). Searched by name and
/// owner so another user's "Favorites" can never be picked up.
async function favoritesGroup() {
    if (favGroup) return favGroup;
    let rs = await json(await api.post(REST + '/model/search', { data: {
        schema: 'io.query', type: 'auth.group', cache: false, request: ['id', 'objectId', 'name', 'parentId', 'ownerId', 'path'],
        fields: [{ name: 'name', comparator: 'equals', value: 'Favorites' }]
    } }), 'favorites search');
    let mine = (rs.results || []).filter(function (g) { return !g.path || g.path.indexOf('/' + shared.testUserName + '/') >= 0; });
    favGroup = mine[0] || null;
    return favGroup;
}

async function setFavorite(objectId, on) {
    let fav = await favoritesGroup();
    expect(fav, 'the shared user has a Favorites group').toBeTruthy();
    let r = await api.get(REST + '/authorization/auth.group/' + fav.objectId + '/member/null/olio.charPerson/' + objectId + '/' + on);
    expect(r.ok(), 'favorite ' + on + ' HTTP ' + r.status()).toBe(true);
}

async function json(resp, what) {
    expect(resp.ok(), what + ' HTTP ' + resp.status()).toBe(true);
    return resp.json();
}

/// Named '000 …' so it sorts onto the picker's first page (the shared user's ~/Characters is several pages).
async function createCharacter(stamp, first, age, dirPath) {
    let cdir = await ensurePath(api, 'auth.group', 'data', dirPath || '~/Characters');
    let ndir = await ensurePath(api, 'auth.group', 'data', '~/Narratives');
    let nar = await json(await api.post(REST + '/model', { data: {
        schema: 'olio.narrative', groupId: ndir.id, groupPath: ndir.path, name: first + ' narrative ' + stamp,
        fullName: first + ' Okonkwo', physicalDescription: 'woman with grey hair', statisticsDescription: 'patient',
        outfitDescription: 'a wool cloak'
    } }), 'narrative create');
    created.narratives.push(nar.objectId);
    let name = '000 ' + first + ' Ref ' + stamp;
    let ch = await json(await api.post(REST + '/model', { data: {
        schema: 'olio.charPerson', groupId: cdir.id, name, firstName: first, gender: 'female', age,
        narrative: { schema: 'olio.narrative', id: nar.id, objectId: nar.objectId }
    } }), 'charPerson create');
    created.chars.push(ch.objectId);
    return { id: ch.id, objectId: ch.objectId, name, first };
}

async function dismissSetupWizard(page) {
    let wizardTitle = page.locator('text=Chat Library Setup');
    if (await wizardTitle.isVisible({ timeout: 3000 }).catch(() => false)) {
        await page.locator('button:has-text("Cancel")').click();
        await expect(wizardTitle).not.toBeVisible({ timeout: 5000 });
    }
}

/// New chat dialog → a session with no first message, so the composer is enabled.
async function newSession(page, name) {
    await openChat(page);
    await page.waitForURL(/.*#!\/chat/, { timeout: 10000 });
    await dismissSetupWizard(page);
    let newBtn = await chatNewSessionButton(page);
    await newBtn.click();
    let dialog = page.locator('h3:has-text("New Chat Session")');
    await expect(dialog).toBeVisible({ timeout: 10000 });
    let nameInput = page.locator('input[placeholder="Session name"]');
    await expect(nameInput).not.toHaveValue('', { timeout: 15000 });
    await nameInput.fill(name);
    let createBtn = page.locator('button:has-text("Create")');
    await expect(createBtn).toBeEnabled({ timeout: 15000 });
    await createBtn.click();
    await expect(dialog).not.toBeVisible({ timeout: 10000 });
    await expect(chatSessionRows(page).filter({ hasText: name }).first()).toBeVisible({ timeout: 30000 });
    let rows = await json(await api.post(REST + '/model/search', { data: {
        schema: 'io.query', type: 'olio.llm.chatRequest', cache: false, request: ['id', 'objectId', 'name'],
        fields: [{ name: 'name', comparator: 'equals', value: name }]
    } }), 'session search');
    expect(rows.results && rows.results.length, 'session created').toBe(1);
    created.sessions.push(rows.results[0].objectId);
    let box = page.locator('[name="chatmessage"]');
    await expect(box).toBeEnabled({ timeout: 15000 });
    return rows.results[0].objectId;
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

test.describe('Chat character references', () => {
    test.describe.configure({ mode: 'serial' });

    test.beforeAll(async () => {
        shared = await ensureSharedTestUser(null);
        api = await pwRequest.newContext({ baseURL: BASE_URL, ignoreHTTPSErrors: true });
        let r = await api.post(REST + '/login', { data: { schema: 'auth.credential', organizationPath: '/Development',
            name: shared.testUserName, credential: b64(shared.testPassword), type: 'hashed_password' } });
        expect(r.ok() || r.status() === 204, 'API login').toBe(true);
    });

    test.afterAll(async () => {
        for (let f of created.favorites) await setFavorite(f, false).catch(function () {});
        for (let mm of created.memories) await deleteObject(api, 'tool.memory', mm).catch(function () {});
        for (let s of created.sessions) await deleteObject(api, 'olio.llm.chatRequest', s).catch(function () {});
        for (let c of created.configs) await deleteObject(api, 'olio.llm.chatConfig', c).catch(function () {});
        for (let c of created.chars) await deleteObject(api, 'olio.charPerson', c).catch(function () {});
        for (let n of created.narratives) await deleteObject(api, 'olio.narrative', n).catch(function () {});
        await api.get(REST + '/logout').catch(function () {});
        await api.dispose();
    });

    test('@ typeahead and the toolbar picker insert character tokens without sending', async ({ page }) => {
        test.setTimeout(180000);
        let stamp = Date.now();
        let refy = await createCharacter(stamp, 'Refy', 67);
        let tobi = await createCharacter(stamp, 'Tobi', 30);
        // Only reachable through Favorites: not in ~/Characters.
        let favy = await createCharacter(stamp, 'Favy', 50, '~/CharRefElsewhere');
        await setFavorite(favy.objectId, true);
        created.favorites.push(favy.objectId);

        await login(page, { user: shared.testUserName, password: shared.testPassword });
        await newSession(page, 'CharRef UI ' + stamp);
        let box = page.locator('[name="chatmessage"]');

        await box.click();
        await box.pressSequentially('Tell me about @000 Refy', { delay: 20 });
        let popup = page.locator('[data-testid="chat-charref-popup"]');
        await expect(popup).toBeVisible();
        let item = popup.locator('[data-testid="chat-charref-item"]').filter({ hasText: refy.name });
        await expect(item, 'typeahead lists the character').toBeVisible({ timeout: 15000 });
        // Highlight it, then Enter: must insert, not send.
        let names = await popup.locator('[data-testid="chat-charref-item"]').allTextContents();
        let idx = names.findIndex(function (t) { return t.indexOf(refy.name) >= 0; });
        for (let i = 0; i < idx; i++) await box.press('ArrowDown');
        await box.press('Enter');
        await expect(popup).toHaveCount(0);
        await expect(box).toHaveValue('Tell me about @[' + refy.name + '](' + refy.objectId + ') ');
        await expect(page.locator('[data-chat-role="user"]'), 'Enter in the typeahead did not send').toHaveCount(0);

        // Toolbar button → ObjectPicker → token at the caret.
        await box.pressSequentially('and ', { delay: 10 });
        await page.locator('[data-testid="chat-charref"]').click();
        await pickInPicker(page, tobi.name);
        await expect(box).toHaveValue('Tell me about @[' + refy.name + '](' + refy.objectId + ') and @[' + tobi.name + '](' + tobi.objectId + ') ');
        await expect(page.locator('[data-chat-role="user"]')).toHaveCount(0);

        // A favorite outside ~/Characters is offered too (Favorites is its own participation query).
        await box.pressSequentially('with @000 Favy', { delay: 20 });
        await expect(popup.locator('[data-testid="chat-charref-item"]').filter({ hasText: favy.name }), 'favorite listed').toBeVisible({ timeout: 15000 });
        let favNames = await popup.locator('[data-testid="chat-charref-item"]').allTextContents();
        let fIdx = favNames.findIndex(function (t) { return t.indexOf(favy.name) >= 0; });
        for (let i = 0; i < fIdx; i++) await box.press('ArrowDown');
        await box.press('Enter');
        let v = await box.inputValue();
        expect(v.endsWith('with @[' + favy.name + '](' + favy.objectId + ') '), 'favorite token inserted: ' + v).toBe(true);

        // Escape closes the typeahead and leaves the text alone.
        await box.pressSequentially('@Tob', { delay: 20 });
        await expect(popup).toBeVisible();
        await box.press('Escape');
        await expect(popup).toHaveCount(0);
        await expect(box).toHaveValue(/@Tob$/);
    });

    test('injected memories open in a new tab, list the referenced character, and save', async ({ page }) => {
        test.setTimeout(240000);
        let stamp = Date.now();
        // Prefab characters and chat; memories are injected (no LLM), since the shared user's memories get cleared.
        let refy = await createCharacter(stamp, 'Elder', 67);
        let sysc = await createCharacter(stamp, 'Narra', 40);
        let usrc = await createCharacter(stamp, 'Player', 28);

        // Inject two memories for the pair; the first references Elder (participation via the generic member route).
        let mems = [];
        for (let i = 0; i < 2; i++) {
            let mr = await api.post(REST + '/memory/create', { data: {
                schema: 'tool.memory', memoryType: 'FACT', importance: 6, conversationId: 'charref-prefab-' + stamp,
                content: 'Injected memory ' + i + ' ' + stamp + (i === 0 ? ': Elder gave Player a silver key.' : ': Narra lit the lamp.'),
                summary: 'Injected ' + i + ' ' + stamp,
                person1: { schema: 'olio.charPerson', id: sysc.id, objectId: sysc.objectId },
                person2: { schema: 'olio.charPerson', id: usrc.id, objectId: usrc.objectId }
            } });
            let mem = await json(mr, 'memory/create ' + i);
            expect(mem.objectId, 'memory injected').toBeTruthy();
            created.memories.push(mem.objectId);
            mems.push(mem);
        }
        let mb = await api.get(REST + '/authorization/tool.memory/' + mems[0].objectId + '/member/referencedPersons/olio.charPerson/' + refy.objectId + '/true');
        expect(mb.ok(), 'referencedPersons participation added HTTP ' + mb.status()).toBe(true);
        let pair = await json(await api.get(REST + '/memory/pair/' + sysc.objectId + '/' + usrc.objectId + '/50'), 'memory pair');
        expect((pair || []).map(function (x) { return x.objectId; }).sort(), 'pair route returns the injected memories').toEqual(mems.map(function (x) { return x.objectId; }).sort());

        await login(page, { user: shared.testUserName, password: shared.testPassword });
        let sname = 'CharRef Mem ' + stamp;
        let sid = await newSession(page, sname);
        let panel = await openChatPanelTab(page, 'characters');
        await panel.locator('[data-testid="chat-char-set-system"]').click();
        await pickInPicker(page, sysc.name);
        await expect(panel.locator('[data-testid="chat-char-links-system"]')).toContainText(sysc.first, { timeout: 30000 });
        await panel.locator('[data-testid="chat-char-set-user"]').click();
        await pickInPicker(page, usrc.name);
        await expect(panel.locator('[data-testid="chat-char-links-user"]')).toContainText(usrc.first, { timeout: 30000 });
        let ctx = await json(await api.get(REST + '/chat/context/' + sid), 'context');
        if (ctx.chatConfig && ctx.chatConfig.objectId) created.configs.push(ctx.chatConfig.objectId);


        // Memories tab: each memory opens in a new tab (object view), where it can be read and edited.
        let mpanel = await openChatPanelTab(page, 'memories');
        let openLink = mpanel.locator('a[data-testid="memory-open"][href$="/tool.memory/' + mems[0].objectId + '"]');
        await expect(openLink, 'memory row has an open-in-new-tab link').toBeVisible({ timeout: 30000 });
        await expect(mpanel.locator('a[data-testid="memory-open"][href$="/tool.memory/' + mems[1].objectId + '"]')).toBeVisible();
        await expect(openLink).toHaveAttribute('target', '_blank');
        await stubWebSocketForContext(page.context());
        let [tab] = await Promise.all([page.context().waitForEvent('page'), openLink.click()]);
        await tab.waitForLoadState('domcontentloaded');
        await expect(tab).toHaveURL(new RegExp('#!/view/tool\\.memory/' + mems[0].objectId));
        let summaryInput = tab.locator('input[name="summary"]').first();
        await expect(summaryInput, 'memory form rendered in the new tab').toBeVisible({ timeout: 30000 });
        let refField = tab.locator('div').filter({ has: tab.locator('label[for="referencedPersons"]') }).last();
        await expect(refField, 'referenced character listed on the memory').toContainText(refy.name, { timeout: 15000 });
        let newSummary = 'edited in tab ' + stamp;
        await summaryInput.fill(newSummary);
        await tab.locator('button:has(span.material-symbols-outlined:text("save"))').first().click();
        await expect.poll(async function () {
            let r = await json(await api.post(REST + '/model/search', { data: {
                schema: 'io.query', type: 'tool.memory', cache: false, request: ['id', 'objectId', 'summary'],
                fields: [{ name: 'objectId', comparator: 'equals', value: mems[0].objectId }]
            } }), 'memory re-read');
            let rec = r.results && r.results[0];
            return rec ? rec.summary : null;
        }, { message: 'summary edited in the new tab was saved', timeout: 15000 }).toBe(newSummary);
        let after = await json(await api.post(REST + '/model/search', { data: {
            schema: 'io.query', type: 'tool.memory', cache: false, request: ['id', 'objectId', 'referencedPersons.objectId'],
            fields: [{ name: 'objectId', comparator: 'equals', value: mems[0].objectId }]
        } }), 'memory refs after save');
        let afterRefs = (after.results && after.results[0] && after.results[0].referencedPersons) || [];
        expect(afterRefs.map(function (x) { return x.objectId; }), 'saving the form leaves the participation intact').toEqual([refy.objectId]);
        await tab.close();
    });

    test('server: raw token stored, details injected, memory records the character, chip rendered', async ({ page }) => {
        test.skip(!LIVE, 'LLM path: set E2E_LLM_LIVE=1 and run with --workers=1');
        test.setTimeout(900000);
        let stamp = Date.now();
        let refy = await createCharacter(stamp, 'Elder', 67);
        let sysc = await createCharacter(stamp, 'Narra', 40);
        let usrc = await createCharacter(stamp, 'Player', 28);

        // The LLM tier that answers (local container → Azure via LiteLLM → .42), with an ENABLED connection — the
        // library "Open Chat" connection may be off (SERVICE-GATE llm=off tier=connection).
        let cfgName = await ensureChatConfig(null, null, { configName: 'e2e-charref-chat', connectionName: 'e2e-charref-conn' });
        expect(cfgName, 'LLM chatConfig ensured').toBeTruthy();
        let cfgs = await json(await api.post(REST + '/model/search', { data: {
            schema: 'io.query', type: 'olio.llm.chatConfig', cache: false, request: ['id', 'objectId', 'name'],
            fields: [{ name: 'name', comparator: 'equals', value: cfgName }]
        } }), 'chatConfig search');
        let cfg = cfgs.results[0];

        await login(page, { user: shared.testUserName, password: shared.testPassword });
        let sname = 'CharRef LLM ' + stamp;
        let sid = await newSession(page, sname);
        // Setup through the same /rest/chat/context/attach calls the Settings tab (chatConfig) and the Characters tab
        // (systemCharacter / userCharacter) make, all against the session server-side, so the view's own session state
        // cannot re-point the config between steps. The Characters-tab UI itself is exercised by the memories test.
        for (let [attachType, objectId] of [['chatConfig', cfg.objectId], ['systemCharacter', sysc.objectId], ['userCharacter', usrc.objectId]]) {
            let at = await api.post(REST + '/chat/context/attach', { data: { sessionId: sid, attachType, objectId } });
            expect(at.ok(), 'attach ' + attachType + ' HTTP ' + at.status()).toBe(true);
        }
        let ctx = await json(await api.get(REST + '/chat/context/' + sid), 'context');
        if (ctx.chatConfig && ctx.chatConfig.objectId) created.configs.push(ctx.chatConfig.objectId);
        expect(ctx.systemCharacter && ctx.systemCharacter.objectId, 'system character on the session config').toBe(sysc.objectId);
        expect(ctx.userCharacter && ctx.userCharacter.objectId, 'user character on the session config').toBe(usrc.objectId);

        let token = '@[' + refy.first + '](' + refy.objectId + ')';
        let message = 'Remember this: ' + token + ' gave me a silver key at the harbor today. How old is ' + token + '? Answer with the number of years.';
        let resp = await api.post(REST + '/chat/text', { timeout: 600000, data: {
            schema: 'olio.llm.chatRequest', objectId: sid, message, uid: crypto.randomUUID()
        } });
        await json(resp, 'chat/text');

        let msgs = await sessionMessages(sid);
        let userMsg = msgs.filter(function (m) { return m.role === 'user' && (m.content || '').indexOf('silver key') >= 0; }).pop();
        expect(userMsg, 'user message stored').toBeTruthy();
        expect(userMsg.content, 'stored history keeps the raw token').toContain(token);
        let sys = msgs.length && msgs[0].role === 'system' ? (msgs[0].content || '') : '';
        expect(sys, 'the referenced-characters block is wire-only, not stored').not.toContain('REFERENCED CHARACTERS');
        let reply = msgs.filter(function (m) { return m.role === 'assistant'; }).pop();
        expect(reply, 'assistant replied').toBeTruthy();
        console.log('[charref] reply: ' + String(reply.content).replace(/\s+/g, ' ').substring(0, 400));
        expect(reply.content, 'the reply uses the injected age (67) — only the Referenced characters block carries it').toMatch(/\b67\b|sixty[- ]seven/i);

        // Forced extraction over the conversation: the memory records the referenced character.
        let ex = await api.post(REST + '/memory/extract/' + sid, { timeout: 600000 });
        let exBody = await ex.text();
        console.log('[charref] extract HTTP ' + ex.status() + ': ' + exBody.substring(0, 300));
        expect(ex.status(), 'forced extraction ran').toBe(200);
        let mems = JSON.parse(exBody);
        expect(Array.isArray(mems) && mems.length > 0, 'at least one memory extracted').toBe(true);
        let tagged = 0;
        for (let mm of mems) {
            let r = await json(await api.post(REST + '/model/search', { data: {
                schema: 'io.query', type: 'tool.memory', cache: false, request: ['id', 'objectId', 'content', 'referencedPersons.objectId', 'referencedPersons.name'],
                fields: [{ name: 'objectId', comparator: 'equals', value: mm.objectId }]
            } }), 'memory search');
            let rec = r.results && r.results[0];
            let refs = (rec && rec.referencedPersons) || [];
            console.log('[charref] memory ' + mm.objectId + ' referencedPersons=' + JSON.stringify(refs) + ' content=' + (rec && String(rec.content).substring(0, 120)));
            if (refs.length === 1 && refs[0].objectId === refy.objectId) tagged++;
            created.memories.push(mm.objectId);
        }
        expect(tagged, 'every extracted memory records the referenced character').toBe(mems.length);

        // Reload: the stored token renders as a character chip linking to the record.
        await page.reload();
        await dismissSetupWizard(page);
        let row = chatSessionRows(page).filter({ hasText: 'CharRef LLM ' + stamp }).first();
        if (await row.isVisible({ timeout: 5000 }).catch(() => false)) await row.click();
        let chip = page.locator('a[data-charref="' + refy.objectId + '"]').first();
        await expect(chip, 'token rendered as a chip').toBeVisible({ timeout: 30000 });
        await expect(chip).toHaveText('@' + refy.first);
        await expect(page.locator('[data-chat-role="user"]').filter({ hasText: '](' + refy.objectId + ')' }), 'no raw token shown').toHaveCount(0);
    });
});
