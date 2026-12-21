/**
 * E2E: list-view and object-view favorites behaviour (2026-12-21).
 *
 *  1. Row heart (_favorite column) toggles a record into AND out of ~/Favorites without a page
 *     reload — the icon flips both ways and the server membership follows. Before the fix the
 *     memoized table (decorator.js TabularMemo) ignored favorites state, so the icon never redrew.
 *  2. Toolbar Favorites button is a toggle: a second click returns to the path the list was on.
 *  3. With nothing remembered (list loaded directly on ~/Favorites), a second click leaves Favorites
 *     for a fallback (system library / home path for the type) instead of staying stuck.
 *  4. Object view uses the same heart icon as the list (was a star).
 *
 * Runs as the shared test user (never admin).
 */
import { test, expect, request as pwRequest } from '@playwright/test';
import { login } from './helpers/auth.js';
import { ensureSharedTestUser } from './helpers/api.js';

const BASE_URL = process.env.PLAYWRIGHT_BASE_URL || 'https://localhost:8899';
const REST = BASE_URL + '/AccountManagerService7/rest';
function b64(s) { return Buffer.from(s).toString('base64'); }
function b64Path(p) { return 'B64-' + b64(p).replace(/=/g, '%3D'); }
function uniq() { return Date.now().toString(36) + Math.random().toString(36).slice(2, 6); }

async function asUser(user, password, fn) {
    let ctx = await pwRequest.newContext({ baseURL: BASE_URL, ignoreHTTPSErrors: true });
    try {
        let resp = await ctx.post(REST + '/login', {
            data: { schema: 'auth.credential', organizationPath: '/Development',
                name: user, credential: b64(password), type: 'hashed_password' }
        });
        if (!resp.ok()) throw new Error('login failed ' + resp.status());
        return await fn(ctx);
    } finally {
        await ctx.get(REST + '/logout').catch(() => {});
        await ctx.dispose();
    }
}

async function safeJson(resp) {
    if (!resp.ok()) return null;
    let t = await resp.text();
    if (!t) return null;
    try { return JSON.parse(t); } catch (e) { return null; }
}

test.describe('Favorites toggles (list row, toolbar, object view)', () => {
    let info = {};
    let docsDir = null;
    let favDir = null;
    let rec = null;
    let recName = null;

    /** Server truth: is rec a member of the user's Favorites group? */
    async function isServerFavorite() {
        return asUser(info.testUserName, info.testPassword, async (ctx) => {
            let v = await safeJson(await ctx.get(REST + '/authorization/auth.group/' + favDir.objectId + '/data.data/0/200'));
            return Array.isArray(v) && v.some((o) => o.objectId === rec.objectId);
        });
    }

    test.beforeAll(async ({ request }) => {
        info = await ensureSharedTestUser(request);
        await asUser(info.testUserName, info.testPassword, async (ctx) => {
            docsDir = await safeJson(await ctx.get(REST + '/path/make/auth.group/data/' + b64Path('/home/' + info.testUserName + '/Documents')));
            // page.favorites() creates ~/Favorites as a 'bucket' group on first use; mirror that.
            let favPath = b64Path('/home/' + info.testUserName + '/Favorites');
            favDir = await safeJson(await ctx.get(REST + '/path/find/auth.group/UNKNOWN/' + favPath))
                || await safeJson(await ctx.get(REST + '/path/make/auth.group/bucket/' + favPath));
            recName = 'FavToggle_' + uniq();
            rec = await safeJson(await ctx.post(REST + '/model', {
                data: { schema: 'data.data', name: recName, contentType: 'text/plain',
                    groupId: docsDir.id, groupPath: docsDir.path }
            }));
        });
        expect(docsDir && docsDir.objectId, 'Documents dir').toBeTruthy();
        expect(favDir && favDir.objectId, 'Favorites dir').toBeTruthy();
        expect(rec && rec.objectId, 'test record').toBeTruthy();
    });

    test.beforeEach(async ({ page }) => {
        page.on('pageerror', (err) => console.log('[pageerror] ' + (err.message || err)));
        await login(page, { user: info.testUserName, password: info.testPassword });
    });

    test('row heart toggles favorite on and off without reload', async ({ page }) => {
        test.setTimeout(90000);
        await page.goto('/#!/list/data.data/' + docsDir.objectId + '?startRecord=0&recordCount=200');
        let heart = () => page.locator('tr', { hasText: recName }).first()
            .locator('span.cursor-pointer.material-symbols-outlined').filter({ hasText: /^favorite$/ }).first();
        await expect(heart()).toBeVisible({ timeout: 15000 });
        expect((await heart().getAttribute('class')) || '').not.toContain('filled');

        await heart().click();
        await expect.poll(async () => ((await heart().getAttribute('class')) || '').includes('filled'),
            { timeout: 15000, message: 'heart fills after click' }).toBe(true);
        await expect.poll(isServerFavorite, { timeout: 15000, message: 'server has favorite' }).toBe(true);
        // The heart click must not also select the row.
        expect((await page.locator('tr', { hasText: recName }).first().getAttribute('class')) || '').not.toContain('tabular-row-active');

        await heart().click();
        await expect.poll(async () => ((await heart().getAttribute('class')) || '').includes('filled'),
            { timeout: 15000, message: 'heart empties after second click' }).toBe(false);
        await expect.poll(isServerFavorite, { timeout: 15000, message: 'server favorite removed' }).toBe(false);
        // Reconcile fetch must not put it back.
        await page.waitForTimeout(3000);
        expect((await heart().getAttribute('class')) || '').not.toContain('filled');
        expect(await isServerFavorite()).toBe(false);
    });

    test('toolbar Favorites button toggles back to the previous path', async ({ page }) => {
        test.setTimeout(60000);
        await page.goto('/#!/list/data.data/' + docsDir.objectId);
        let favBtn = page.locator('button', { has: page.locator('span', { hasText: /^favorite$/ }) }).first();
        await expect(favBtn).toBeVisible({ timeout: 15000 });

        await favBtn.click();
        await expect.poll(() => page.url(), { timeout: 15000, message: 'enters Favorites' }).toContain('/list/data.data/' + favDir.objectId);
        await expect(favBtn).toHaveClass(/active/, { timeout: 10000 });

        await favBtn.click();
        await expect.poll(() => page.url(), { timeout: 15000, message: 'returns to Documents' }).toContain('/list/data.data/' + docsDir.objectId);
        await expect(favBtn).not.toHaveClass(/active/, { timeout: 10000 });
    });

    test('toolbar Favorites button leaves Favorites when loaded directly on it', async ({ page }) => {
        test.setTimeout(60000);
        await page.goto('/#!/list/data.data/' + favDir.objectId);
        let favBtn = page.locator('button', { has: page.locator('span', { hasText: /^favorite$/ }) }).first();
        await expect(favBtn).toHaveClass(/active/, { timeout: 15000 });
        await favBtn.click();
        await expect.poll(() => page.url(), { timeout: 15000, message: 'leaves Favorites' }).not.toContain(favDir.objectId);
        await expect(favBtn).not.toHaveClass(/active/, { timeout: 10000 });
    });

    test('object view favorite icon is the heart and toggles', async ({ page }) => {
        test.setTimeout(60000);
        await page.goto('/#!/view/data.data/' + rec.objectId);
        let btn = page.locator('button[title$="favorites"]').first();
        await expect(btn).toBeVisible({ timeout: 15000 });
        await expect(btn.locator('span')).toHaveText('favorite');
        await expect(page.locator('button[title$="favorites"] span', { hasText: /^star$/ })).toHaveCount(0);

        await btn.click();
        await expect(btn).toHaveAttribute('title', 'Remove from favorites', { timeout: 15000 });
        await expect(btn.locator('span')).toHaveClass(/filled/);
        await expect.poll(isServerFavorite, { timeout: 15000 }).toBe(true);

        await btn.click();
        await expect(btn).toHaveAttribute('title', 'Add to favorites', { timeout: 15000 });
        await expect.poll(isServerFavorite, { timeout: 15000 }).toBe(false);
    });
});
