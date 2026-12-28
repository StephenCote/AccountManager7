/**
 * "Detect from Model" (2026-12-28) against the live stack, as the shared test user.
 *
 * Fixture: ensureChatConfig's ~/Chat config, whose connection points at the resolved LLM route (the .42 Ollama, or the
 * local container) with the PB model. Detection is POST /api/show on that server — model metadata, no inference.
 * The chat config is NEVER saved here (it is shared by other specs); the UI cases check the dialogs and the unsaved
 * form state only.
 */
import { test, expect } from '@playwright/test';
import { request as pwRequest } from '@playwright/test';
import { ensureSharedTestUser, ensurePath, ensureChatConfig, requireServices } from './helpers/api.js';

const BASE_URL = process.env.PLAYWRIGHT_BASE_URL || 'https://localhost:8899';
const REST = BASE_URL + '/AccountManagerService7/rest';

function b64(str) { return Buffer.from(str).toString('base64'); }
async function newCtx() { return await pwRequest.newContext({ baseURL: BASE_URL, ignoreHTTPSErrors: true }); }

async function loginCtx(ctx, shared) {
    let r = await ctx.post(REST + '/login', {
        data: {
            schema: 'auth.credential', organizationPath: '/Development',
            name: shared.testUserName, credential: b64(shared.testPassword), type: 'hashed_password'
        }
    });
    expect(r.ok() || r.status() === 204, 'login as the shared test user').toBeTruthy();
}

/** Session cookie + the Docker WebSocket stub (troubleshooting.md §Testing-environment 2), before goto. */
async function attachSharedSession(page, shared) {
    let ctx = await newCtx();
    await loginCtx(ctx, shared);
    await page.context().addCookies((await ctx.storageState()).cookies);
    await ctx.dispose();
    await page.addInitScript(() => {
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
}

test.describe('Detect from Model', () => {
    let shared, cfg;

    test.beforeAll(async ({ request }) => {
        shared = await ensureSharedTestUser(null);
        let name = await ensureChatConfig(request, null);
        expect(name, 'chat config fixture').toBeTruthy();
        let ctx = await newCtx();
        await loginCtx(ctx, shared);
        let dir = await ensurePath(ctx, 'auth.group', 'data', '~/Chat');
        let r = await ctx.post(REST + '/model/search', {
            data: {
                schema: 'io.query', type: 'olio.llm.chatConfig', cache: false,
                request: ['id', 'objectId', 'name', 'model', 'connection'],
                fields: [
                    { name: 'name', comparator: 'equals', value: name },
                    { name: 'groupId', comparator: 'equals', value: dir.id },
                    { name: 'organizationId', comparator: 'equals', value: dir.organizationId }
                ]
            }
        });
        expect(r.ok(), 'find chat config').toBeTruthy();
        let body = await r.json();
        cfg = body && body.results && body.results[0];
        expect(cfg && cfg.objectId, 'chat config ' + name).toBeTruthy();
        expect(cfg.connection && cfg.connection.id, 'chat config has a connection').toBeTruthy();
        await ctx.dispose();
    });

    test('REST: 400 without connection/model, 404 for an unknown connection, 200 with the model window', async () => {
        await requireServices(test, ['llm']);
        let ctx = await newCtx();
        await loginCtx(ctx, shared);
        let url = REST + '/chat/model/detect';
        expect((await ctx.post(url, { data: { model: cfg.model } })).status()).toBe(400);
        expect((await ctx.post(url, { data: { connectionId: cfg.connection.id } })).status()).toBe(400);
        expect((await ctx.post(url, { data: { connectionId: 987654321, model: cfg.model } })).status()).toBe(404);
        let ok = await ctx.post(url, { data: { connectionId: cfg.connection.id, model: cfg.model } });
        expect(ok.status()).toBe(200);
        let caps = await ok.json();
        console.log('[model-detect] ' + JSON.stringify(caps));
        expect(caps.detected, 'detected ' + JSON.stringify(caps)).toBe(true);
        expect(caps.contextLimit).toBeGreaterThan(0);
        expect(caps.recommended.num_ctx).toBe(Math.min(caps.contextLimit, 131072));
        let miss = await (await ctx.post(url, { data: { connectionId: cfg.connection.id, model: 'no-such-model-am7:1b' } })).json();
        expect(miss.detected).toBe(false);
        expect(miss.reason).toBe('model_missing');
        await ctx.dispose();
    });

    test('form: Detect from Model shows the window and applies; presets are fitted to it', async ({ page }) => {
        await requireServices(test, ['llm']);
        await attachSharedSession(page, shared);
        await page.goto('/#!/view/olio.llm.chatConfig/' + cfg.objectId);
        await page.waitForFunction(() => window.location.hash.includes('/view/olio.llm.chatConfig/'), { timeout: 15000 });
        const optionsTab = page.locator('.form-tab-bar button:has-text("Options")').first();
        await expect(optionsTab).toBeVisible({ timeout: 15000 });
        await optionsTab.click();

        const detectBtn = page.getByRole('button', { name: /Detect from Model/ }).first();
        await expect(detectBtn).toBeVisible({ timeout: 10000 });
        await detectBtn.click();
        const dlg = page.locator('[data-testid="model-detect-dialog"]');
        await expect(dlg).toBeVisible({ timeout: 5000 });
        const status = dlg.locator('[data-testid="model-detect-status"]');
        await expect(status).toContainText('-token window', { timeout: 15000 });
        const statusText = await status.innerText();
        console.log('[model-detect] dialog: ' + statusText);
        const win = Number((statusText.match(/([\d,]+)-token window/) || [])[1].replace(/,/g, ''));
        expect(win).toBeGreaterThan(0);

        const apply = page.locator('[data-testid="model-detect-apply"]');
        if (process.env.MODEL_DETECT_SHOTS) await page.screenshot({ path: 'e2e/screenshots/model-detect-dialog.png' });
        const hasChanges = await dlg.locator('[data-testid="model-detect-changes"]').count();
        if (hasChanges) {
            await expect(dlg.locator('tr[data-option="num_ctx"] td').last()).toHaveText(String(Math.min(win, 131072)));
            await apply.click();
            await expect(dlg).toHaveCount(0, { timeout: 5000 });
            // Re-open: the (unsaved) form now matches the model.
            await detectBtn.click();
            await expect(page.locator('[data-testid="model-detect-dialog"]')).toContainText('already match the model', { timeout: 15000 });
        }
        else {
            await expect(dlg).toContainText('already match the model');
        }
        await page.locator('.am7-dialog-footer button:has-text("Cancel")').last().click();

        // Presets: Model defaults first, RPG fitted to the window.
        await page.getByRole('button', { name: /Apply LLM Options Preset/ }).first().click();
        const presets = page.locator('[data-testid="preset-dialog"]');
        await expect(presets.locator('[data-testid="preset-model-defaults"]')).toBeVisible({ timeout: 15000 });
        if (process.env.MODEL_DETECT_SHOTS) await page.screenshot({ path: 'e2e/screenshots/model-detect-presets.png' });
        if (win < 131072) {
            await expect(presets.locator('[data-testid="preset-rpg-creative"]')).toContainText('ctx=' + win + ' (preset 131072)');
        }
        await page.locator('.am7-dialog-footer button:has-text("Cancel")').last().click();
    });
});
