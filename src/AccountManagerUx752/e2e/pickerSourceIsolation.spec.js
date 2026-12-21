/**
 * E2E: consecutive object-field pickers don't leak navigation into each other, and the picker toolbar
 * doesn't duplicate its source buttons (2026-12-21).
 *
 * One list control serves every picker (components/picker.js). In-place navigation inside a picker set
 * list.js `navContainerId`, which openForPicker/closePickerMode never reset and initParams prefers over
 * the new picker's containerId — so after browsing /Library/Connections in the Connection picker, the
 * System Character picker opened on /Library/Connections. The picker toolbar also showed the regular
 * list toolbar's Library and Favorites buttons next to the picker's own source buttons.
 *
 * Shared test user, never admin.
 */
import { test, expect, request as pwRequest } from '@playwright/test';
import { login } from './helpers/auth.js';
import { ensureSharedTestUser } from './helpers/api.js';

const BASE_URL = process.env.PLAYWRIGHT_BASE_URL || 'https://localhost:8899';
const REST = BASE_URL + '/AccountManagerService7/rest';
const b64 = (s) => Buffer.from(s).toString('base64');
const OVERLAY = '.am7-picker-overlay';
// Find-button order on the olio.llm.chatConfig form: Policy, Connection, System Character, User Character.
const CONNECTION = 1;
const SYSTEM_CHARACTER = 2;

test.describe('Picker source isolation', () => {
    let info = {};
    let cfg = null;

    test.beforeAll(async ({ request }) => {
        info = await ensureSharedTestUser(request);
        let ctx = await pwRequest.newContext({ baseURL: BASE_URL, ignoreHTTPSErrors: true });
        try {
            let lr = await ctx.post(REST + '/login', { data: { schema: 'auth.credential', organizationPath: '/Development',
                name: info.testUserName, credential: b64(info.testPassword), type: 'hashed_password' } });
            expect(lr.ok(), 'login').toBeTruthy();
            let dir = await (await ctx.get(REST + '/path/make/auth.group/data/B64-'
                + b64('/home/' + info.testUserName + '/Chat').replace(/=/g, '%3D'))).json();
            cfg = await (await ctx.post(REST + '/model', { data: { schema: 'olio.llm.chatConfig',
                name: 'pickIso_' + Date.now().toString(36), groupId: dir.id, groupPath: dir.path } })).json();
        } finally {
            await ctx.dispose();
        }
        expect(cfg && cfg.objectId, 'chatConfig created').toBeTruthy();
    });

    test.beforeEach(async ({ page }) => {
        page.on('pageerror', (e) => console.log('[pageerror] ' + e.message));
        await login(page, { user: info.testUserName, password: info.testPassword });
        await page.goto('/#!/view/olio.llm.chatConfig/' + cfg.objectId);
        await page.locator('button[title="Find"]').nth(SYSTEM_CHARACTER).waitFor({ timeout: 30000 });
    });

    const modal = (page) => page.locator(OVERLAY);
    // The picker's list toolbar shows the current container path as the path-search placeholder.
    const pickerPath = (page) => modal(page).locator('input#listFilter').first().getAttribute('placeholder');
    const iconButtons = (page, icon) => modal(page).locator('button:has(span:text-is("' + icon + '"))');

    async function openPicker(page, idx) {
        await page.locator('button[title="Find"]').nth(idx).click();
        await modal(page).locator('.result-nav-outer').first().waitFor({ timeout: 15000 });
        await expect.poll(() => pickerPath(page), { timeout: 15000 }).toBeTruthy();
    }
    async function closePicker(page) {
        await iconButtons(page, 'close').first().click();
        await expect(modal(page)).toHaveCount(0, { timeout: 5000 });
    }

    test('no duplicate Library / Favorites buttons in the picker toolbar', async ({ page }) => {
        await openPicker(page, CONNECTION);
        await expect(iconButtons(page, 'admin_panel_settings'), 'one Library button').toHaveCount(1);
        await expect(iconButtons(page, 'star'), 'picker Favorites source button').toHaveCount(1);
        await expect(iconButtons(page, 'favorite'), 'no second (list toolbar) Favorites button').toHaveCount(0);
        await closePicker(page);
    });

    test('Library browsing in one picker does not carry into the next picker', async ({ page }) => {
        test.setTimeout(60000);
        await openPicker(page, SYSTEM_CHARACTER);
        let freshPath = await pickerPath(page);
        await closePicker(page);

        await openPicker(page, CONNECTION);
        // .last(): before the fix there were two, and the second (list toolbar's openSystemLibrary) leaked.
        await iconButtons(page, 'admin_panel_settings').last().click();
        await expect.poll(() => pickerPath(page), { timeout: 15000 }).toMatch(/^\/Library\//);
        await closePicker(page);

        await openPicker(page, SYSTEM_CHARACTER);
        expect(await pickerPath(page), 'System Character picker opens on its own path').toBe(freshPath);
        await closePicker(page);
    });

    test('up-folder navigation in one picker does not carry into the next picker', async ({ page }) => {
        test.setTimeout(60000);
        await openPicker(page, SYSTEM_CHARACTER);
        let freshPath = await pickerPath(page);
        await closePicker(page);

        await openPicker(page, CONNECTION);
        let before = await pickerPath(page);
        await iconButtons(page, 'north_west').first().click();
        await expect.poll(() => pickerPath(page), { timeout: 15000 }).not.toBe(before);
        await closePicker(page);

        await openPicker(page, SYSTEM_CHARACTER);
        expect(await pickerPath(page), 'System Character picker opens on its own path').toBe(freshPath);
        await closePicker(page);
    });
});
