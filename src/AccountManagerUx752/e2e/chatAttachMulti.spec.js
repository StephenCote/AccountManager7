/**
 * Chat Context panel: multi-select in the Attach picker attaches every checked row (2027-01-01 UAT report: "multi-select in
 * doc attach in chat only picks the first doc/note"). The picker was opened single-select, so it handed back only the
 * first checked row; ContextPanel now opens it multiSelect for documents / notes / tags / characters and attaches the
 * rows one after another (parallel posts race on the session's contextRefs). Live stack, shared test user (NEVER admin).
 *
 *   PLAYWRIGHT_BASE_URL=https://127.0.0.1:9443 npx playwright test e2e/chatAttachMulti.spec.js --workers=1 --project=chromium
 */
import { test, expect, request as pwRequest } from '@playwright/test';
import { ensureSharedTestUser, createNote, deleteObject } from './helpers/api.js';
import { login } from './helpers/auth.js';
import { openChat, chatNewSessionButton, chatSessionRows, openChatPanelTab } from './helpers/nav.js';

const BASE_URL = process.env.PLAYWRIGHT_BASE_URL || 'https://localhost:8899';
const REST = BASE_URL + '/AccountManagerService7/rest';
const SFX = Date.now().toString(36);
function b64(s) { return Buffer.from(s).toString('base64'); }

let shared, api;
const created = { notes: [], sessions: [] };

async function json(resp, what) {
    expect(resp.ok(), what + ' HTTP ' + resp.status()).toBe(true);
    return resp.json();
}

async function dismissSetupWizard(page) {
    let wizardTitle = page.locator('text=Chat Library Setup');
    if (await wizardTitle.isVisible({ timeout: 3000 }).catch(() => false)) {
        await page.locator('button:has-text("Cancel")').click();
        await expect(wizardTitle).not.toBeVisible({ timeout: 5000 });
    }
}

async function newSession(page, name) {
    await openChat(page);
    await page.waitForURL(/.*#!\/chat/, { timeout: 10000 });
    await dismissSetupWizard(page);
    await (await chatNewSessionButton(page)).click();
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
    return rows.results[0].objectId;
}

async function storedContextRefs(sid) {
    let rs = await json(await api.post(REST + '/model/search', { data: {
        schema: 'io.query', type: 'olio.llm.chatRequest', cache: false, request: ['id', 'objectId', 'contextRefs'],
        fields: [{ name: 'objectId', comparator: 'equals', value: sid }]
    } }), 'chatRequest contextRefs');
    let refs = (rs.results && rs.results[0] && rs.results[0].contextRefs) || [];
    return refs.map(function (r) { try { return JSON.parse(r).objectId; } catch (e) { return null; } });
}

test.describe('Chat attach — multi-select', () => {
    test.beforeAll(async () => {
        shared = await ensureSharedTestUser(null);
        api = await pwRequest.newContext({ baseURL: BASE_URL, ignoreHTTPSErrors: true });
        let r = await api.post(REST + '/login', { data: { schema: 'auth.credential', organizationPath: '/Development',
            name: shared.testUserName, credential: b64(shared.testPassword), type: 'hashed_password' } });
        expect(r.ok() || r.status() === 204, 'API login').toBe(true);
        for (let i = 1; i <= 3; i++) {
            created.notes.push(await createNote(api, '~/Notes', '000 attachMulti ' + SFX + ' ' + i,
                'Attach multi fixture ' + i + '. The keeper of the light logs every ship that passes Corran Point.'));
        }
    });

    test.afterAll(async () => {
        for (let s of created.sessions) await deleteObject(api, 'olio.llm.chatRequest', s).catch(function () {});
        for (let n of created.notes) if (n && n.objectId) await deleteObject(api, 'data.note', n.objectId).catch(function () {});
        await api.dispose();
    });

    test.beforeEach(async ({ page, context }) => {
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
        await login(page, { user: shared.testUserName, password: shared.testPassword });
    });

    test('checking two notes in the Attach Note picker attaches both', async ({ page }) => {
        let sid = await newSession(page, 'attachMulti ' + SFX);
        let panel = await openChatPanelTab(page, 'context');
        await panel.locator('[data-testid="context-attach"]').click();
        await panel.locator('[data-testid="context-attach-data.note"]').click();

        let overlay = page.locator('.am7-picker-overlay');
        await expect(overlay).toBeVisible({ timeout: 15000 });
        let filterBox = overlay.locator('#listFilter');
        await filterBox.waitFor({ state: 'visible', timeout: 15000 });
        await filterBox.fill('000 attachMulti ' + SFX);
        await filterBox.press('Enter');
        let row1 = overlay.locator('tr.tabular-row', { hasText: '000 attachMulti ' + SFX + ' 1' });
        let row3 = overlay.locator('tr.tabular-row', { hasText: '000 attachMulti ' + SFX + ' 3' });
        await expect(row1).toBeVisible({ timeout: 20000 });
        await expect(row3).toBeVisible();
        await row1.click();
        await row3.click();
        await overlay.locator('button:has(span:text-is("check"))').first().click();
        await expect(overlay).toHaveCount(0, { timeout: 10000 });

        // Both notes reach the session's stored contextRefs (the second used to be dropped), and the panel lists both.
        await expect.poll(async () => (await storedContextRefs(sid)).sort().join(','), { timeout: 30000 })
            .toBe([created.notes[0].objectId, created.notes[2].objectId].sort().join(','));
        await expect(panel).toContainText('000 attachMulti ' + SFX + ' 1', { timeout: 15000 });
        await expect(panel).toContainText('000 attachMulti ' + SFX + ' 3');
        await expect(panel).not.toContainText('000 attachMulti ' + SFX + ' 2');
    });
});
