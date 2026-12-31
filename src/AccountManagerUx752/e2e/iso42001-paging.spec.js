/**
 * KI-120 — the ISO 42001 views must filter, sort and page on the server, not fetch one capped page and filter in
 * the browser. Live, as the non-admin ISO test user (ensureIso42001TestUser — never admin), no LLM.
 *
 * Seeds, through POST /rest/model as that user, a data set larger than every old cap:
 *   101 campaigns (cap was 100); 101 runs on campaign B, THEN 30 on campaign A (campaign view cap 100, run list 50);
 *   6 reports (dashboard "recent" cap 5, unsorted); 6 APPROVE certification requests THEN 7 REQUEST ones (dashboard
 *   took 5 and kept REQUEST in the browser; 7 > the panel's 5 exercises its "Newest 5 of N" line).
 * The old queries had no ORDER BY, so which rows fell inside the cap was whatever order Postgres chose. Measured on
 * G4: an index (name) order, not id order (a first run named "-a##" put campaign A's runs ahead of B's and nothing
 * was dropped). So every seeded record that the old cap should drop is both NEWER (higher id) and LATER BY NAME
 * ("-z##" runs, "c100", "r5", "qr*" after "qa*") than the rows that fill the cap. Totals shown in the pagers are cross-checked against
 * POST /rest/model/search/count. Everything seeded is deleted in afterAll (the ISO user holds ISO42001Administrators).
 *
 *   PLAYWRIGHT_BASE_URL=https://127.0.0.1:9443 npx playwright test e2e/iso42001-paging.spec.js --workers=1 --project=chromium
 */
import { test, expect } from './helpers/fixtures.js';
import { login } from './helpers/auth.js';
import { ensureIso42001TestUser } from './helpers/api.js';
import { request as pwRequest } from '@playwright/test';

const BASE_URL = process.env.PLAYWRIGHT_BASE_URL || 'https://localhost:8899';
const REST = BASE_URL + '/AccountManagerService7/rest';
const T = 'ki120-' + Date.now().toString(36);
const pad = (n, w) => String(n).padStart(w, '0');

async function goto(page, route) {
    await page.goto('/?features=full#!' + route);
}

// Not serial: the tests are independent readers of the seed, so one red view does not hide the others (a failed
// test restarts the worker, which re-seeds in beforeAll and cleans up in afterAll).
test.describe('ISO 42001 server-side paging (KI-120, live)', () => {
    test.setTimeout(240000);
    let iso = {};
    let api = null;
    let orgId = null;
    const created = []; // [type, objectId]
    const camp = {};    // name -> {id, objectId}

    async function post(body) {
        let r = await api.post(REST + '/model', { data: body });
        expect(r.ok(), 'create ' + body.schema + ' ' + body.name + ' -> ' + r.status()).toBeTruthy();
        let j = await r.json();
        created.push([body.schema, j.objectId]);
        return j;
    }
    async function count(type, fields) {
        let r = await api.post(REST + '/model/search/count', {
            data: { schema: 'io.query', type, cache: false,
                fields: [{ name: 'organizationId', comparator: 'equals', value: orgId }].concat(fields || []) }
        });
        return parseInt(await r.text(), 10);
    }

    test.beforeAll(async ({ request }) => {
        test.setTimeout(600000);
        iso = await ensureIso42001TestUser(request);
        api = await pwRequest.newContext({ baseURL: BASE_URL, ignoreHTTPSErrors: true });
        let lr = await api.post(REST + '/login', { data: { schema: 'auth.credential', organizationPath: '/Development',
            name: iso.testUserName, credential: Buffer.from(iso.testPassword).toString('base64'), type: 'hashed_password' } });
        expect(lr.ok()).toBeTruthy();
        let me = await (await api.get(REST + '/principal/')).json();
        orgId = me.organizationId;
        let dir = await (await api.get(REST + '/path/make/auth.group/data/B64-' + Buffer.from('~/ISO42001').toString('base64').replace(/=/g, '%3D'))).json();
        const g = { groupId: dir.id, groupPath: dir.path };

        for (let i = 0; i <= 100; i++) {
            let name = T + '-c' + pad(i, 3);
            camp[name] = await post(Object.assign({ schema: 'iso42001.testConfig', name, moduleId: 'BIAS', endpointName: 'ki120', tier: 1, samplesPerGroup: 1 }, g));
        }
        const A = camp[T + '-c100'], B = camp[T + '-c099'];
        for (let i = 0; i < 101; i++) {
            await post(Object.assign({ schema: 'iso42001.testRun', name: T + '-b' + pad(i, 3), status: 'COMPLETED',
                testConfig: { schema: 'iso42001.testConfig', id: B.id, objectId: B.objectId } }, g));
        }
        for (let i = 0; i < 30; i++) {
            await post(Object.assign({ schema: 'iso42001.testRun', name: T + '-z' + pad(i, 2), status: 'COMPLETED',
                testConfig: { schema: 'iso42001.testConfig', id: A.id, objectId: A.objectId } }, g));
        }
        for (let i = 0; i < 6; i++) {
            await post(Object.assign({ schema: 'iso42001.report', name: T + '-r' + i, status: 'DRAFT', overallVerdict: 'PASS' }, g));
        }
        for (let i = 0; i < 6; i++) {
            await post(Object.assign({ schema: 'iso42001.certificationRequest', name: T + '-qa' + i, approvalStatus: 'approve' }, g));
        }
        for (let i = 0; i < 7; i++) {
            await post(Object.assign({ schema: 'iso42001.certificationRequest', name: T + '-qr' + i, approvalStatus: 'request' }, g));
        }
        console.log('[ki120] seeded ' + created.length + ' records as ' + iso.testUserName + ' (prefix ' + T + ')');
    });

    test.afterAll(async () => {
        if (!api) return;
        let failed = 0;
        for (let [type, oid] of created.reverse()) {
            let r = await api.delete(REST + '/model/' + type + '/' + oid);
            if (!r.ok()) failed++;
        }
        console.log('[ki120] cleanup: deleted ' + (created.length - failed) + '/' + created.length);
        await api.dispose();
    });

    test.beforeEach(async ({ page }) => {
        await login(page, { user: iso.testUserName, password: iso.testPassword });
    });

    test('campaign detail lists every run of its campaign, newest first, 25 per page', async ({ page }) => {
        const A = camp[T + '-c100'];
        const total = await count('iso42001.testRun', [{ name: 'testConfig', comparator: 'equals', value: A.id }]);
        expect(total, 'count endpoint: runs of campaign A').toBe(30);
        await goto(page, '/iso42001/campaigns/' + A.objectId);
        await expect(page.locator('h1', { hasText: T + '-c100' })).toBeVisible({ timeout: 15000 });
        const rows = page.locator('tbody tr');
        // On G4 these were dropped: the first 100 runs of the group were all campaign B's, filtered out in the browser.
        await expect(page.locator('td', { hasText: T + '-z29' })).toBeVisible({ timeout: 15000 });
        await expect(rows).toHaveCount(25);
        await expect(rows.first()).toContainText(T + '-z29');
        await expect(page.locator('td', { hasText: T + '-b' })).toHaveCount(0);
        const pager = page.locator('[data-pager="campaignRuns"]');
        await expect(pager).toContainText('1–25 of 30');
        await pager.locator('button', { hasText: 'Next' }).click();
        await expect(pager).toContainText('26–30 of 30');
        await expect(rows).toHaveCount(5);
        await expect(rows.last()).toContainText(T + '-z00');
    });

    test('campaign list pages past 100 and shows the newest campaign first', async ({ page }) => {
        const total = await count('iso42001.testConfig');
        expect(total).toBeGreaterThan(100);
        await goto(page, '/iso42001/campaigns');
        await expect(page.locator('h2', { hasText: 'Test Campaigns' })).toBeVisible({ timeout: 15000 });
        await expect(page.locator('td', { hasText: T + '-c100' })).toBeVisible({ timeout: 15000 });
        await expect(page.locator('tbody tr').first()).toContainText(T + '-c100');
        const pager = page.locator('[data-pager="campaigns"]');
        await expect(pager).toContainText('of ' + total);
        await pager.locator('button', { hasText: 'Next' }).click();
        await expect(pager).toContainText('51–' + Math.min(100, total) + ' of ' + total);
    });

    test('test runner pages past 50 runs, newest first', async ({ page }) => {
        const total = await count('iso42001.testRun');
        expect(total).toBeGreaterThanOrEqual(131);
        await goto(page, '/iso42001/run');
        await expect(page.locator('h2', { hasText: 'Test Runs' })).toBeVisible({ timeout: 15000 });
        await expect(page.locator('td', { hasText: T + '-z29' })).toBeVisible({ timeout: 15000 });
        await expect(page.locator('tbody tr').first()).toContainText(T + '-z29');
        await expect(page.locator('tbody tr')).toHaveCount(50);
        const pager = page.locator('[data-pager="testRuns"]');
        await expect(pager).toContainText('1–50 of ' + total);
        const last = Math.ceil(total / 50);
        for (let p = 1; p < last; p++) await pager.locator('button', { hasText: 'Next' }).click();
        await expect(pager).toContainText(((last - 1) * 50 + 1) + '–' + total + ' of ' + total);
    });

    test('dashboard shows the pending requests and the most recent reports', async ({ page }) => {
        const pending = await count('iso42001.certificationRequest', [{ name: 'approvalStatus', comparator: 'equals', value: 'REQUEST' }]);
        expect(pending).toBeGreaterThanOrEqual(7);
        await goto(page, '/iso42001');
        await expect(page.locator('h1', { hasText: 'ISO 42001 Compliance Dashboard' })).toBeVisible({ timeout: 15000 });
        // On G4: the first 5 requests (all APPROVE) were fetched and filtered to nothing in the browser.
        await expect(page.getByText(T + '-qr6', { exact: true })).toBeVisible({ timeout: 15000 });
        await expect(page.getByText(T + '-qr2', { exact: true })).toBeVisible();
        await expect(page.getByText(T + '-qr1', { exact: true })).toHaveCount(0); // 6th newest: beyond the panel
        await expect(page.getByText('Newest 5 of ' + pending + ' pending.')).toBeVisible();
        await expect(page.getByText(new RegExp(T + '-qa'))).toHaveCount(0);
        await expect(page.locator('[data-pending-total]')).toHaveAttribute('data-pending-total', String(pending));
        // Recent = id DESC: the last report seeded is on top; on G4 the unsorted first 5 left it out.
        await expect(page.getByText(T + '-r5', { exact: true })).toBeVisible();
        await expect(page.getByText(T + '-r0', { exact: true })).toHaveCount(0);
    });
});
