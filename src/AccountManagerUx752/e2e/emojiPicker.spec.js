/**
 * E2E: top-menu emoji picker (restored 2026-12-21).
 *
 * Ux7's top menu carried an emoji picker that copies the clicked emoji to the clipboard; the Ux752 top
 * menu dropped it, and Ux752 also never shipped the /common/emoji*.json data the picker loads.
 * This drives the real picker as the shared test user: open it from the top bar, browse a category,
 * search, click an emoji, and read the system clipboard back.
 */
import { test, expect } from '@playwright/test';
import { login } from './helpers/auth.js';
import { ensureSharedTestUser } from './helpers/api.js';

test.use({ permissions: ['clipboard-read', 'clipboard-write'] });

test.describe('Top menu emoji picker', () => {
    let info = {};

    test.beforeAll(async ({ request }) => {
        info = await ensureSharedTestUser(request);
    });

    test('opens from the top bar, browses, searches, and copies to the clipboard', async ({ page }) => {
        test.setTimeout(60000);
        page.on('pageerror', (err) => console.log('[pageerror] ' + (err.message || err)));
        await login(page, { user: info.testUserName, password: info.testPassword });
        await page.goto('/#!/main');

        let toolbar = page.locator('[role="toolbar"][aria-label="Main toolbar"]');
        let btn = toolbar.locator('[data-emoji-picker]');
        await expect(btn, 'emoji button in the top bar').toBeVisible({ timeout: 20000 });

        await btn.click();
        let search = page.locator('input[placeholder="Search emojis"]');
        await expect(search).toBeVisible();
        // Panel must open on-screen (below the bar), not above the viewport.
        let box = await search.boundingBox();
        expect(box && box.y, 'panel is on-screen').toBeGreaterThan(0);

        // Category list comes from /common/emojis.categories.json — empty if the data isn't served.
        let panel = search.locator('xpath=..');
        await expect(panel.locator('button').first(), 'categories loaded').toBeVisible({ timeout: 15000 });
        expect(await panel.locator('button').count()).toBeGreaterThan(3);

        await search.fill('grinning');
        let hit = panel.locator('button', { hasText: /grinning face/i }).first();
        await expect(hit, 'search result').toBeVisible({ timeout: 10000 });
        let emojiChar = (await hit.locator('span').first().textContent()).trim();
        expect(emojiChar.length).toBeGreaterThan(0);

        await hit.click();
        await expect(page.getByText(emojiChar + ' copied to clipboard')).toBeVisible({ timeout: 5000 });
        let clip = await page.evaluate(() => navigator.clipboard.readText());
        expect(clip).toBe(emojiChar);
        await expect(search, 'panel closes after copy').toBeHidden();
    });
});
