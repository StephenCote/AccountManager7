/**
 * Admin panel "Chat library" card (2026-12-24): Check / Repair the shared /Library chat configs against the
 * shipped templates, over GET /rest/admin/chat/library/check and POST /rest/admin/chat/library/repair.
 *
 * Runs as the admin-ROLE test user (`ensureAdminRoleTestUser`, an AccountAdministrators member of
 * /Development — never `admin`); refusals use the shared non-admin user.
 *
 * Repair is deliberately NOT clicked here: on the test stack it would rewrite the /Development library
 * configs (the decision to repair a deployment's library is the operator's). Repair's writes are covered by
 * Service7 TestAdminChatLibrary (H2, a dedicated organization) and Objects7 TestChatLibrarySeedAndPersona.
 * This spec pins the read-only Check round trip through the UI, that the Repair action is offered, and the
 * authorization boundary on both routes.
 *
 * Run against the Docker stack:  PLAYWRIGHT_BASE_URL=https://127.0.0.1:9443 npx playwright test e2e/chatLibraryAdmin.spec.js --workers=1 --project=chromium
 */
import { test, expect } from './helpers/fixtures.js';
import { login } from './helpers/auth.js';
import { ensureAdminRoleTestUser, ensureSharedTestUser, apiLogin } from './helpers/api.js';

const BASE = process.env.PLAYWRIGHT_BASE_URL || 'https://127.0.0.1:9443';
const REST = BASE + '/AccountManagerService7/rest';
const ADMIN = REST + '/admin';

let featAdmin, shared;

test.describe('Admin panel — chat library', () => {

    test.beforeAll(async ({ request }) => {
        featAdmin = await ensureAdminRoleTestUser(request);
        shared = await ensureSharedTestUser(request);
        expect(featAdmin.roleAssigned, 'the AccountAdministrators role could not be assigned').toBe(true);
    });

    test('Check lists the configs that need repair, matching the server; Repair is offered', async ({ page }) => {
        await login(page, { user: featAdmin.testUserName, password: featAdmin.testPassword });

        /// The server's answer first (read-only).
        let api = await page.request.get(ADMIN + '/chat/library/check?allOrganizations=false');
        expect(api.status()).toBe(200);
        let expected = await api.json();
        expect(expected.dryRun).toBe(true);
        expect(expected.organizations).toHaveLength(1);
        let row = expected.organizations[0];
        expect(row.path).toBe('/Development');
        console.log('[chatlib] /Development library=' + row.library + ' needsRepair=' + JSON.stringify(row.needsRepair) + ' ok=' + JSON.stringify(row.ok));

        await page.goto('/#!/admin/system');
        await expect(page.locator('#systemAdminScopeOrg')).toBeVisible({ timeout: 30000 });
        await expect(page.locator('h2', { hasText: 'Chat library' })).toBeVisible();
        await expect(page.locator('#systemAdminChatLibRepair')).toBeVisible();
        await expect(page.locator('#systemAdminChatLibRepair')).toBeEnabled();

        let answered = page.waitForResponse(r => r.url().includes('/rest/admin/chat/library/check'), { timeout: 60000 });
        await page.locator('#systemAdminChatLibCheck').click();
        expect((await answered).status()).toBe(200);
        let total = page.locator('#systemAdminChatLibTotal');
        await expect(total).toHaveText(String(expected.total) + ' config' + (expected.total === 1 ? '' : 's') + ' need repair in /Development', { timeout: 15000 });
        let line = page.locator('li', { hasText: '/Development:' });
        if (!row.library) await expect(line).toContainText('no chat library');
        else if (row.needsRepair.length) for (let n of row.needsRepair) await expect(line).toContainText(n);
        else await expect(line).toContainText('nothing to repair');

        /// Check wrote nothing: a second server check gives the same answer.
        let again = await (await page.request.get(ADMIN + '/chat/library/check?allOrganizations=false')).json();
        expect(again.organizations[0].needsRepair).toEqual(row.needsRepair);
    });

    test('REST: a /Development admin is refused all organizations; non-admins are refused; the old user route is gone', async ({ page, request }) => {
        await login(page, { user: featAdmin.testUserName, password: featAdmin.testPassword });
        let r = await page.request.get(ADMIN + '/chat/library/check?allOrganizations=true');
        expect(r.status()).toBe(403);
        expect((await r.json()).error).toContain('/System');
        expect((await page.request.post(ADMIN + '/chat/library/repair?allOrganizations=true')).status()).toBe(403);

        await apiLogin(request, { user: shared.testUserName, password: shared.testPassword });
        expect([401, 403]).toContain((await request.get(ADMIN + '/chat/library/check')).status());
        expect([401, 403]).toContain((await request.post(ADMIN + '/chat/library/repair')).status());
        /// The user-role POST /rest/chat/library/repair (2026-12-24, same day) was replaced by the admin route.
        expect([404, 405]).toContain((await request.post(REST + '/chat/library/repair')).status());
    });
});
