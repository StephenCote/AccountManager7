/**
 * Top-menu quick chat (components/topMenu.js quickChatBox → chat/quickChat.js → features/chat.js
 * executeQuickChat), against the live stack as the shared test user (NEVER admin).
 *
 * Verified on the SERVER, not just in the DOM: the created chatRequest uses the library "Open Chat" config and
 * the "memoryChat" template (2026-12-28; was openChat), its contextRefs hold exactly the objects that were on
 * screen, and the chat view arrives with the sessions sidebar collapsed.
 *
 * NOT exercised here: the LLM reply. The WebSocket is stubbed (Docker nginx drops the session cookie on the
 * WS upgrade — troubleshooting.md), so the first message is asserted as sent by the client (user row rendered,
 * "Thinking..." showing), not answered.
 */
import { test, expect, request as pwRequest } from '@playwright/test';
import { ensureSharedTestUser, createNote, ensurePath, deleteObject } from './helpers/api.js';
import { login } from './helpers/auth.js';

const BASE_URL = process.env.PLAYWRIGHT_BASE_URL || 'https://localhost:8899';
const REST = BASE_URL + '/AccountManagerService7/rest';
function b64(s) { return Buffer.from(s).toString('base64'); }

let shared;
let api;
const created = { notes: [], sessions: [] };

async function findSessionByPrefix(prefix) {
    let resp = await api.post(REST + '/model/search', { data: {
        schema: 'io.query', type: 'olio.llm.chatRequest', cache: false,
        request: ['id', 'objectId', 'name'],
        fields: [{ name: 'name', comparator: 'like', value: prefix + '%' }]
    } });
    expect(resp.ok(), 'chatRequest search HTTP ' + resp.status()).toBe(true);
    let body = await resp.json();
    return body && body.results ? body.results : [];
}

async function sessionFacts(objectId) {
    let full = await (await api.get(REST + '/model/olio.llm.chatRequest/' + objectId + '/full')).json();
    let ctx = await (await api.get(REST + '/chat/context/' + objectId)).json();
    let tpl = await (await api.get(REST + '/chat/library/template/memoryChat')).json();
    return {
        chatConfigName: ctx && ctx.chatConfig ? ctx.chatConfig.name : null,
        promptTemplateId: full && full.promptTemplate ? full.promptTemplate.objectId : null,
        memoryChatTemplateId: tpl ? tpl.objectId : null,
        contextRefIds: (ctx && ctx.contextRefs ? ctx.contextRefs : []).map(function (r) { return r.objectId; }).sort()
    };
}

async function quickChatSend(page, text) {
    let box = page.locator('[data-testid="quick-chat"] input[name="quickchat"]');
    await expect(box).toBeVisible();
    await box.click();
    let placeholder = await box.getAttribute('placeholder');
    await box.fill(text);
    // Record whether the hold bar ever appears, and whether the user's message was rendered while it was up
    // (a tiny test note can summarize in ~1 s, faster than a visibility poll would reliably catch).
    await page.evaluate(() => {
        window.__qc = { sawHoldBar: false, sentWhileHeld: false };
        new MutationObserver(() => {
            let bar = document.querySelector('[data-testid="chat-first-message-bar"]');
            if (bar) {
                window.__qc.sawHoldBar = true;
                if (document.querySelector('[data-chat-role="user"]')) window.__qc.sentWhileHeld = true;
            }
        }).observe(document.body, { childList: true, subtree: true });
    });
    await box.press('Enter');
    return placeholder;
}

/// With attachments the first message is held until the server reports no summarization in flight (a real LLM
/// call against the attached doc), so that wait is long; without attachments it is sent at once.
async function expectChatStarted(page, text, held) {
    await page.waitForURL(/#!\/chat/, { timeout: 30000 });
    await expect(page.locator('[data-chat-role="user"]').filter({ hasText: text })).toBeVisible({ timeout: held ? 240000 : 30000 });
    await expect(page.locator('[data-testid="chat-first-message-bar"]')).toHaveCount(0);
    let qc = await page.evaluate(() => window.__qc);
    console.log('[quickchat] held=' + held + ' observed=' + JSON.stringify(qc));
    expect(qc.sawHoldBar, held ? 'first message was held behind the attachments' : 'no hold without attachments').toBe(held);
    expect(qc.sentWhileHeld, 'the message is not rendered as sent while the hold bar is up').toBe(false);
    // The quick chat box is not offered inside the chat view itself.
    await expect(page.locator('[data-testid="quick-chat"]')).toHaveCount(0);
}

test.describe('top-menu quick chat', () => {
    test.beforeAll(async () => {
        shared = await ensureSharedTestUser(null);
        api = await pwRequest.newContext({ baseURL: BASE_URL, ignoreHTTPSErrors: true });
        let r = await api.post(REST + '/login', { data: { schema: 'auth.credential', organizationPath: '/Development',
            name: shared.testUserName, credential: b64(shared.testPassword), type: 'hashed_password' } });
        expect(r.ok() || r.status() === 204, 'API login').toBe(true);
    });

    test.afterAll(async () => {
        for (let s of created.sessions) await deleteObject(api, 'olio.llm.chatRequest', s).catch(function () {});
        for (let n of created.notes) await deleteObject(api, 'data.note', n).catch(function () {});
        await api.get(REST + '/logout').catch(function () {});
        await api.dispose();
    });

    test('from an object view: starts an Open Chat session with the viewed note attached and sends the text', async ({ page }) => {
        let stamp = Date.now();
        let note = await createNote(api, '~/Notes', 'QuickChatNote-' + stamp, 'Quick chat e2e content ' + stamp);
        expect(note && note.objectId, 'note created').toBeTruthy();
        created.notes.push(note.objectId);

        await login(page, { user: shared.testUserName, password: shared.testPassword });
        await page.goto('/#!/view/data.note/' + note.objectId);
        await expect(page.locator('[data-testid="quick-chat"]')).toBeVisible({ timeout: 30000 });
        // let the object page load its entity so the hint can name it
        await page.waitForTimeout(1500);

        let text = 'QC obj ' + stamp + ' what is in this note?';
        let placeholder = await quickChatSend(page, text);
        expect(placeholder).toContain('Chat about');
        await expectChatStarted(page, text, true);

        let rows = await findSessionByPrefix('QC obj ' + stamp);
        expect(rows.length, 'exactly one session created').toBe(1);
        created.sessions.push(rows[0].objectId);
        let f = await sessionFacts(rows[0].objectId);
        expect(f.chatConfigName).toBe('Open Chat');
        expect(f.memoryChatTemplateId, 'library has a memoryChat template').toBeTruthy();
        expect(f.promptTemplateId).toBe(f.memoryChatTemplateId);
        expect(f.contextRefIds).toEqual([note.objectId]);

        // The sessions sidebar is collapsed on arrival; the new session is selected and the composer is waiting on the reply.
        await expect(page.locator('[data-testid="chat-sessions-sidebar"]')).toHaveCount(0);
        await expect(page.locator('h2').first()).toContainText('QC obj ' + stamp);
        await expect(page.locator('text=Thinking...')).toBeVisible();
    });

    test('"Stop summarizing" on the hold bar stops the whole summary, saves nothing, then sends the message', async ({ page }) => {
        test.setTimeout(300000);
        let stamp = Date.now();
        // ~2,500 words -> several 500-word chunks, so the summary runs long enough to stop mid-way.
        let para = 'The ferry from Hollin to the outer islands runs twice a week. Captain Idris Molloy logs every passenger, '
            + 'every crate and every change in the weather. In the flood year a crate of seed potatoes was never collected. ';
        let body = '';
        for (let i = 0; body.length < 15000; i++) body += para + '(paragraph ' + i + ' of note ' + stamp + ')\n\n';
        let noteName = 'QCStop-' + stamp;
        let note = await createNote(api, '~/Notes', noteName, body);
        expect(note && note.objectId, 'note created').toBeTruthy();
        created.notes.push(note.objectId);

        await login(page, { user: shared.testUserName, password: shared.testPassword });
        await page.goto('/#!/view/data.note/' + note.objectId);
        await expect(page.locator('[data-testid="quick-chat"]')).toBeVisible({ timeout: 30000 });
        await page.waitForTimeout(1500);
        let text = 'QC stop ' + stamp + ' what happens in this note?';
        await quickChatSend(page, text);
        await page.waitForURL(/#!\/chat/, { timeout: 30000 });

        let stop = page.locator('[data-testid="chat-first-message-stop"]');
        await expect(stop).toBeVisible({ timeout: 60000 });
        let rows = await findSessionByPrefix('QC stop ' + stamp);
        expect(rows.length).toBe(1);
        created.sessions.push(rows[0].objectId);
        // Wait until the server really is summarizing (map phase with a chunk total), then stop it.
        await expect.poll(async () => {
            let ctx = await (await api.get(REST + '/chat/context/' + rows[0].objectId)).json();
            let ref = (ctx.contextRefs || []).find(function (r) { return r.objectId === note.objectId; });
            return !!(ctx.summarizing && ref && ref.summaryTotal > 1);
        }, { timeout: 120000, message: 'summarization of the long note to be in progress' }).toBe(true);
        await expect(page.locator('[data-chat-role="user"]').filter({ hasText: text }), 'still held before Stop').toHaveCount(0);
        let stoppedAt = Date.now();
        await stop.click();
        await expect(stop).toHaveText('Stopping…');

        // Once the in-flight LLM calls return, the job ends; the held message is then sent.
        await expect(page.locator('[data-chat-role="user"]').filter({ hasText: text })).toBeVisible({ timeout: 180000 });
        console.log('[quickchat-stop] message sent ' + Math.round((Date.now() - stoppedAt) / 1000) + 's after Stop');
        let ctx = await (await api.get(REST + '/chat/context/' + rows[0].objectId)).json();
        expect(ctx.summarizing, 'no summarization still running for the session').toBeFalsy();

        // Nothing partial was saved: no "<schema> <name> - Summary" note exists for the stopped document.
        let summ = await api.post(REST + '/model/search', { data: {
            schema: 'io.query', type: 'data.note', cache: false, request: ['id', 'objectId', 'name'],
            fields: [{ name: 'name', comparator: 'like', value: 'data.note ' + noteName + ' - Summar%' }]
        } });
        expect(summ.ok()).toBe(true);
        let summRows = ((await summ.json()) || {}).results || [];
        expect(summRows.map(function (r) { return r.name; }), 'a stopped summary must not be saved').toEqual([]);
    });

    test('from a list view: attaches every checked row', async ({ page }) => {
        let stamp = Date.now();
        let dirPath = '~/Notes/QuickChatE2E-' + stamp;
        let a = await createNote(api, dirPath, 'QCListA-' + stamp, 'first ' + stamp);
        let b = await createNote(api, dirPath, 'QCListB-' + stamp, 'second ' + stamp);
        let c = await createNote(api, dirPath, 'QCListC-' + stamp, 'not selected ' + stamp);
        for (let n of [a, b, c]) { expect(n && n.objectId).toBeTruthy(); created.notes.push(n.objectId); }
        let dir = await ensurePath(api, 'auth.group', 'data', dirPath);
        expect(dir && dir.objectId, 'note folder').toBeTruthy();

        await login(page, { user: shared.testUserName, password: shared.testPassword });
        await page.goto('/#!/list/data.note/' + dir.objectId);
        await expect(page.getByText('QCListA-' + stamp)).toBeVisible({ timeout: 30000 });
        await page.getByText('QCListA-' + stamp).click();
        await page.getByText('QCListB-' + stamp).click();

        let text = 'QC list ' + stamp + ' compare these';
        let placeholder = await quickChatSend(page, text);
        expect(placeholder).toContain('2 selected items');
        await expectChatStarted(page, text, true);

        let rows = await findSessionByPrefix('QC list ' + stamp);
        expect(rows.length).toBe(1);
        created.sessions.push(rows[0].objectId);
        let f = await sessionFacts(rows[0].objectId);
        expect(f.chatConfigName).toBe('Open Chat');
        expect(f.promptTemplateId).toBe(f.memoryChatTemplateId);
        expect(f.contextRefIds).toEqual([a.objectId, b.objectId].sort());
    });

    test('with nothing attachable on screen it starts a plain chat', async ({ page }) => {
        let stamp = Date.now();
        await login(page, { user: shared.testUserName, password: shared.testPassword });
        let text = 'QC plain ' + stamp + ' hello';
        let placeholder = await quickChatSend(page, text);
        expect(placeholder).toBe('Start a chat…');
        await expectChatStarted(page, text, false);
        let rows = await findSessionByPrefix('QC plain ' + stamp);
        expect(rows.length).toBe(1);
        created.sessions.push(rows[0].objectId);
        let f = await sessionFacts(rows[0].objectId);
        expect(f.chatConfigName).toBe('Open Chat');
        expect(f.contextRefIds).toEqual([]);

        // Layout: closing the conversation panel gives its width back to the messages and composer.
        await page.setViewportSize({ width: 1600, height: 900 });
        let col = page.locator('[data-testid="chat-message-column"]');
        let composer = page.locator('[data-testid="chat-composer-column"]');
        await page.locator('[data-testid="chat-panel-toggle"]').click();
        await expect(page.locator('[data-testid="chat-side-panel"]')).toBeVisible();
        let open = { col: (await col.boundingBox()).width, composer: (await composer.boundingBox()).width,
            panel: (await page.locator('[data-testid="chat-side-panel"]').boundingBox()).width };
        await page.locator('[data-testid="chat-side-panel"] button[title="Close panel"]').click();
        await expect(page.locator('[data-testid="chat-side-panel"]')).toHaveCount(0);
        let closed = { col: (await col.boundingBox()).width, composer: (await composer.boundingBox()).width };
        console.log('[layout] open', JSON.stringify(open), 'closed', JSON.stringify(closed));
        expect(closed.col - open.col, 'message column grows by the panel width').toBeGreaterThanOrEqual(open.panel - 2);
        expect(closed.composer - open.composer, 'composer grows by the panel width').toBeGreaterThanOrEqual(open.panel - 2);
    });
});
