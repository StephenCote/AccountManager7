/**
 * Chat composer emoji picker must not submit the chat form (2026-12-29).
 *
 * The picker panel (components/emoji.js renderEmojiPanel) renders INSIDE the composer <form> (features/chat.js
 * renderComposerTools). Its buttons carried no `type`, so they defaulted to type="submit" and every click on a
 * category or an emoji submitted the chat — stopPropagation on the panel does not stop a form submission.
 *
 * Runs against the live stack as the shared test user (NEVER admin). A plain quick chat creates the session;
 * then the test counts real `submit` events on the composer form while it clicks category → subcategory → emoji,
 * and confirms the click landed (the "copied to clipboard" toast).
 */
import { test, expect, request as pwRequest } from '@playwright/test';
import { ensureSharedTestUser, deleteObject } from './helpers/api.js';
import { login } from './helpers/auth.js';

const BASE_URL = process.env.PLAYWRIGHT_BASE_URL || 'https://localhost:8899';
const REST = BASE_URL + '/AccountManagerService7/rest';
function b64(s) { return Buffer.from(s).toString('base64'); }

let shared;
let api;
const sessions = [];

test.describe('chat emoji picker', () => {
    test.beforeAll(async () => {
        shared = await ensureSharedTestUser(null);
        api = await pwRequest.newContext({ baseURL: BASE_URL, ignoreHTTPSErrors: true });
        let r = await api.post(REST + '/login', { data: { schema: 'auth.credential', organizationPath: '/Development',
            name: shared.testUserName, credential: b64(shared.testPassword), type: 'hashed_password' } });
        expect(r.ok() || r.status() === 204, 'API login').toBe(true);
    });

    test.afterAll(async () => {
        for (let s of sessions) await deleteObject(api, 'olio.llm.chatRequest', s).catch(function () {});
        await api.get(REST + '/logout').catch(function () {});
        await api.dispose();
    });

    test('clicking a category and an emoji does not submit the composer form', async ({ page, context }) => {
        await context.grantPermissions(['clipboard-read', 'clipboard-write']);
        let stamp = Date.now();
        await login(page, { user: shared.testUserName, password: shared.testPassword });

        let box = page.locator('[data-testid="quick-chat"] input[name="quickchat"]');
        await expect(box).toBeVisible({ timeout: 30000 });
        let text = 'Emoji picker ' + stamp;
        await box.fill(text);
        await box.press('Enter');
        await page.waitForURL(/#!\/chat/, { timeout: 30000 });
        await expect(page.locator('[data-chat-role="user"]').filter({ hasText: text })).toBeVisible({ timeout: 30000 });

        let rows = await (await api.post(REST + '/model/search', { data: {
            schema: 'io.query', type: 'olio.llm.chatRequest', cache: false, request: ['id', 'objectId', 'name'],
            fields: [{ name: 'name', comparator: 'like', value: text + '%' }] } })).json();
        if (rows && rows.results) rows.results.forEach(function (r) { sessions.push(r.objectId); });

        // Count real form submissions from here on (captured before Mithril's own onsubmit handler).
        await page.evaluate(() => {
            window.__submits = 0;
            document.addEventListener('submit', () => { window.__submits++; }, true);
        });

        await page.locator('[data-testid="chat-emoji"]').click();
        let panel = page.locator('[data-testid="emoji-panel"]');
        await expect(panel).toBeVisible();
        // Category list loads from /common/emojis.categories.json; first button is a category.
        let firstCategory = panel.locator('div.space-y-0\\.5 > button').first();
        await expect(firstCategory).toBeVisible({ timeout: 15000 });
        await firstCategory.click();
        // Now [back, subcategory...]: pick the first subcategory (index 1, after the back button).
        let firstSub = panel.locator('div.space-y-0\\.5 > button').nth(1);
        await firstSub.click();
        // Now [back, back, emoji...]: emoji buttons have the emoji in a .text-lg span.
        let firstEmoji = panel.locator('button:has(span.text-lg)').first();
        await expect(firstEmoji).toBeVisible();
        let picked = (await firstEmoji.locator('span.text-lg').textContent()).trim();
        await firstEmoji.click();

        await expect(page.getByText(picked + ' copied to clipboard')).toBeVisible({ timeout: 5000 });
        let submits = await page.evaluate(() => window.__submits);
        console.log('[emoji] picked=' + picked + ' submits=' + submits);
        expect(submits, 'emoji picker clicks must not submit the chat form').toBe(0);
        // Still exactly one user message in the conversation.
        await expect(page.locator('[data-chat-role="user"]')).toHaveCount(1);
    });
});
