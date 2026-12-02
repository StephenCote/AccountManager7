/**
 * Wearable "Pattern" picker offers the shared library (/Library/Patterns).
 *
 * The pattern picker targets data.data, which has no entry in am7model.system.library (model.js), so the
 * picker's shared-library source button never appeared. The formDef field now carries
 * pickerProperty.path "/Library/Patterns" — the same convention the Color picker uses for /Library/Colors.
 * Reported 2026-12-02.
 *
 * Real UI against the live backend as the shared test user (never admin). One wearable is created in the
 * user's ~/Wearables and deleted in finally.
 *
 *   PLAYWRIGHT_BASE_URL=https://127.0.0.1:9443 npx playwright test e2e/patternPickerLibrary.spec.js \
 *     --workers=1 --project=chromium --retries=0
 * (The Docker image serves a baked dist — `npx vite build` + `docker cp ./dist/. am7test-am7-1:/opt/ux752/dist/` first.)
 */
import { test, expect } from './helpers/fixtures.js';
import { login, screenshot } from './helpers/auth.js';
import { ensureSharedTestUser, ensurePath } from './helpers/api.js';

const REST = '/AccountManagerService7/rest';
const OVERLAY = '.am7-picker-overlay';

test.describe('Pattern picker shared library', () => {
    let shared;

    test.beforeAll(async ({ request }) => {
        shared = await ensureSharedTestUser(request);
        expect(shared.user && shared.user.objectId, 'shared test user must exist').toBeTruthy();
    });

    test('wearable pattern picker shows the library button and opens /Library/Patterns', async ({ page }) => {
        await login(page, { user: shared.testUserName, password: shared.testPassword });
        const api = page.request;
        const grp = await ensurePath(api, 'auth.group', 'data', '~/Wearables');
        expect(grp && grp.objectId, '~/Wearables').toBeTruthy();
        const name = 'e2e-pattern-lib-' + Date.now();
        let oid = null;
        try {
            const cr = await api.post(REST + '/model', { data: { schema: 'olio.wearable', name, groupId: grp.id, groupPath: grp.path } });
            expect(cr.ok(), 'create wearable -> ' + cr.status()).toBeTruthy();
            oid = (await cr.json()).objectId;
            expect(oid, 'created wearable objectId').toBeTruthy();

            await page.goto('/#!/view/olio.wearable/' + oid);
            // The Find button that follows the "Pattern" label (picker buttons carry no field marker).
            const find = page.locator('xpath=//*[normalize-space(text())="Pattern"]/following::button[@title="Find"][1]');
            await expect(find).toBeVisible({ timeout: 30000 });
            await find.click();

            const modal = page.locator(OVERLAY);
            await expect(modal).toBeVisible({ timeout: 10000 });
            await modal.locator('.result-nav-outer').first().waitFor({ state: 'visible', timeout: 15000 });
            const srcBtn = (ico) => modal.locator('.result-nav-outer button:has(span:text-is("' + ico + '"))').first();
            const libraryBtn = srcBtn('admin_panel_settings');
            const pathLabel = modal.locator('p.text-xs').first();

            await expect(libraryBtn, 'shared library button present for the pattern picker').toBeVisible({ timeout: 5000 });
            await libraryBtn.click();
            await expect(libraryBtn).toHaveClass(/active/, { timeout: 5000 });
            await expect(pathLabel).toHaveText(/\/Library\/Patterns$/, { timeout: 10000 });
            await screenshot(page, 'pattern-picker-library');
        } finally {
            if (oid) await api.delete(REST + '/model/olio.wearable/' + oid);
        }
    });
});
