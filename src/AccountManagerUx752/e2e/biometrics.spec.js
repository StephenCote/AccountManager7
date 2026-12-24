/**
 * Biometrics / Magic 8 E2E tests.
 *
 * Tests the Magic8 session config UI and face analysis endpoint.
 * The face analysis test uses a static test image (media/faceTest.jpg)
 * since automated browsers cannot access the webcam.
 */
import fs from 'fs';
import { fileURLToPath } from 'url';
import { test, expect } from './helpers/fixtures.js';
import { login, screenshot } from './helpers/auth.js';
import { ensureSharedTestUser, apiLogin, apiLogout, requireServices } from './helpers/api.js';
import { request as pwRequest } from '@playwright/test';

// PLAYWRIGHT_BASE_URL is mandatory for every run; no local-dev fallback.
const BASE_URL = process.env.PLAYWRIGHT_BASE_URL;
const REST = BASE_URL + '/AccountManagerService7/rest';
// Fixture resolved relative to this spec, not the process cwd (e2e/media/faceTest.jpg).
const FACE_FIXTURE = fileURLToPath(new URL('./media/faceTest.jpg', import.meta.url));

async function newApiContext() {
    return pwRequest.newContext({ baseURL: BASE_URL, ignoreHTTPSErrors: true });
}

/// Magic 8 lives on the App Panel (top bar → App Panel → Apps → Magic 8), not in the top bar.
async function openMagic8(page) {
    let appBtn = page.locator('button[data-top="app"]');
    await expect(appBtn).toBeVisible({ timeout: 5000 });
    await appBtn.click();
    let card = page.locator('[data-group="Apps"] [data-tool="/magic8"]');
    await expect(card).toBeVisible({ timeout: 10000 });
    await card.click();
}

test.describe('Magic 8 (Biometrics) feature', () => {
    let testInfo = {};

    test.beforeAll(async ({ request }) => {
        testInfo = await ensureSharedTestUser(request);
    });

    test.beforeEach(async ({ page }) => {
        await login(page, { user: testInfo.testUserName, password: testInfo.testPassword });
    });

    test('magic 8 App Panel card navigates to session config', async ({ page }) => {
        await expect(page.locator('button[title="Magic 8"]'), 'Magic 8 is no longer a top-bar button').toHaveCount(0);
        await openMagic8(page);
        await page.waitForURL(/.*#!\/magic8/, { timeout: 10000 });
        // SessionConfigEditor shows "Magic8 Session" heading or loading spinner
        let heading = page.locator('text=Magic8 Session');
        let loading = page.locator('text=Loading configuration options');
        await expect(heading.or(loading).first()).toBeVisible({ timeout: 15000 });
        await screenshot(page, 'magic8-config');
    });

    test('session config shows Start Session button', async ({ page }) => {
        await openMagic8(page);
        await page.waitForURL(/.*#!\/magic8/, { timeout: 10000 });
        let startBtn = page.locator('button:has-text("Start Session")');
        await expect(startBtn).toBeVisible({ timeout: 20000 });
        await screenshot(page, 'magic8-start-button');
    });

    test('session config shows configuration description', async ({ page }) => {
        await openMagic8(page);
        await page.waitForURL(/.*#!\/magic8/, { timeout: 10000 });
        await expect(page.locator('text=Magic8 Session')).toBeVisible({ timeout: 20000 });
        await expect(page.locator('text=Configure your immersive experience')).toBeVisible();
        await screenshot(page, 'magic8-config-detail');
    });

    test('session config shows biometric adaptation and recording sections', async ({ page }) => {
        await openMagic8(page);
        await page.waitForURL(/.*#!\/magic8/, { timeout: 10000 });
        await expect(page.locator('text=Magic8 Session')).toBeVisible({ timeout: 20000 });
        // Biometric Adaptation section with its enable checkbox
        await expect(page.locator('h3:has-text("Biometric Adaptation")')).toBeVisible({ timeout: 5000 });
        // Session Recording section with its enable checkbox
        await expect(page.locator('h3:has-text("Session Recording")')).toBeVisible();
        // Session Name input should be present
        await expect(page.locator('input[type="text"]').first()).toBeVisible();
        await screenshot(page, 'magic8-config-sections');
    });

    test('no uncaught JS errors during magic8 load', async ({ page }) => {
        let errors = [];
        page.on('pageerror', err => errors.push(err.message));

        await openMagic8(page);
        await page.waitForURL(/.*#!\/magic8/, { timeout: 15000 });
        await expect(page.locator('text=Magic8 Session').or(page.locator('text=Loading configuration options')).first()).toBeVisible({ timeout: 20000 });
        await page.waitForTimeout(2000); // let async subsystem init settle

        expect(errors, 'Uncaught JS errors:\n' + errors.join('\n')).toHaveLength(0);
        await screenshot(page, 'magic8-no-js-errors');
    });

    test('face analysis endpoint accepts image and returns result', async () => {
        await requireServices(test, ['face']);
        // Load the static test image and convert to data URL
        let imgBuffer = fs.readFileSync(FACE_FIXTURE);
        expect(imgBuffer.length, 'fixture ' + FACE_FIXTURE + ' must be non-empty').toBeGreaterThan(0);
        let imageDataUrl = 'data:image/jpeg;base64,' + imgBuffer.toString('base64');

        // POST to /rest/face/analyze via API context. The raw response is captured (not the
        // null-on-error helper) so a missing/unreachable face backend is reported verbatim.
        let ctx = await newApiContext();
        try {
            let lr = await apiLogin(ctx, { user: testInfo.testUserName, password: testInfo.testPassword });
            expect(lr.ok() || lr.status() === 204, 'login as ' + testInfo.testUserName).toBe(true);

            let resp = await ctx.post(REST + '/face/analyze', {
                headers: { 'Content-Type': 'application/json' },
                data: { image_data: imageDataUrl }
            });
            let text = await resp.text();
            console.log('[biometrics] POST /face/analyze -> HTTP ' + resp.status() + ' body=' + text.slice(0, 500));

            expect(resp.status(), '/face/analyze must succeed (face backend reachable); body=' + text.slice(0, 300)).toBe(200);
            let result = null;
            try { result = JSON.parse(text); } catch (e) { /* asserted below */ }
            expect(result, '/face/analyze must return a JSON result, got: ' + text.slice(0, 300)).not.toBeNull();

            await apiLogout(ctx);
        } finally {
            await ctx.dispose();
        }
    });
});
