/**
 * Emoji hover tooltips in chat messages (features/chat.js emojiTooltips → components/emoji.js tooltipEmojis), the
 * Ux7 markdownEmojis behaviour that was dropped in the Ux752 port. Live stack, shared test user (NEVER admin).
 *
 * The user's own message goes through the same formatting pipeline as replies, so it is the subject here (the
 * browser WebSocket is stubbed, so no reply is rendered — troubleshooting.md).
 */
import { test, expect, request as pwRequest } from '@playwright/test';
import { ensureSharedTestUser, deleteObject } from './helpers/api.js';
import { login } from './helpers/auth.js';

const BASE_URL = process.env.PLAYWRIGHT_BASE_URL || 'https://localhost:8899';
const REST = BASE_URL + '/AccountManagerService7/rest';
function b64(s) { return Buffer.from(s).toString('base64'); }

test('emojis in a chat message get a hover tooltip; emojis inside code do not', async ({ page }) => {
    let shared = await ensureSharedTestUser(null);
    let api = await pwRequest.newContext({ baseURL: BASE_URL, ignoreHTTPSErrors: true });
    await api.post(REST + '/login', { data: { schema: 'auth.credential', organizationPath: '/Development',
        name: shared.testUserName, credential: b64(shared.testPassword), type: 'hashed_password' } });
    let stamp = Date.now();
    let text = 'EmojiTip-' + stamp + ' a cat \u{1F431} and sparkles \u2728 then `code \u{1F431}`';
    try {
        await login(page, { user: shared.testUserName, password: shared.testPassword });
        await page.goto('/#!/main');
        let box = page.locator('[data-testid="quick-chat"] input[name="quickchat"]');
        await expect(box).toBeVisible({ timeout: 30000 });
        await box.fill(text);
        await box.press('Enter');
        await page.waitForURL(/#!\/chat/, { timeout: 30000 });

        let row = page.locator('[data-chat-role="user"]').filter({ hasText: 'EmojiTip-' + stamp });
        await expect(row).toBeVisible({ timeout: 30000 });
        let cat = row.locator('span.am7-emoji', { hasText: '\u{1F431}' }).first();
        await expect(cat, 'the cat emoji is wrapped once the dictionary loads').toBeVisible({ timeout: 15000 });
        let title = await cat.getAttribute('title');
        console.log('[emoji] cat title="' + title + '"');
        expect(title && title.trim().length > 0 && title !== 'undefined', 'non-empty description').toBe(true);
        await expect(row.locator('span.am7-emoji', { hasText: '\u2728' })).toHaveCount(1);
        await expect(row.locator('code span.am7-emoji'), 'code spans are left alone').toHaveCount(0);
        await expect(row.locator('code'), 'code still shows the raw emoji').toContainText('\u{1F431}');
        await expect(row.locator('a[href="##"]'), 'no navigating markdown links').toHaveCount(0);
    } finally {
        let r = await api.post(REST + '/model/search', { data: { schema: 'io.query', type: 'olio.llm.chatRequest', cache: false,
            request: ['objectId'], fields: [{ name: 'name', comparator: 'like', value: 'EmojiTip-' + stamp + '%' }] } }).catch(() => null);
        let body = r && r.ok() ? await r.json() : null;
        for (let s of (body && body.results) || []) await deleteObject(api, 'olio.llm.chatRequest', s.objectId).catch(function () {});
        await api.get(REST + '/logout').catch(function () {});
        await api.dispose();
    }
});
