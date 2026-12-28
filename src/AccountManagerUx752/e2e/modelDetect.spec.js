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

/// Regression (2026-12-28): Detect from Model + Save changes ONLY the open chat config. Two throwaway configs in
/// ~/Chat share the fixture's connection and start at num_ctx 8192; A is detected, applied and saved; B is then opened
/// in the same page session (the object view reuses its state between objects) and both are read back from the
/// server with the cache off. Each config's chatOptions is its own embedded copy in its own row.
test.describe('Detect from Model — scope', () => {
    let shared, dir, conn, a, b;
    const fields = ['id', 'objectId', 'name', 'chatOptions'];

    async function readOpts(ctx, oid) {
        let r = await ctx.post(REST + '/model/search', {
            data: {
                schema: 'io.query', type: 'olio.llm.chatConfig', cache: false, request: fields,
                fields: [
                    { name: 'objectId', comparator: 'equals', value: oid },
                    { name: 'organizationId', comparator: 'equals', value: dir.organizationId }
                ]
            }
        });
        expect(r.ok()).toBeTruthy();
        let body = await r.json();
        return body.results[0].chatOptions;
    }

    async function createCfg(ctx, name) {
        let r = await ctx.post(REST + '/model', {
            data: {
                schema: 'olio.llm.chatConfig', name: name, groupId: dir.id, groupPath: dir.path,
                model: 'goekdenizguelmez/JOSIEFIED-Qwen3:8b', connection: { schema: 'system.connection', id: conn.id },
                chatOptions: { schema: 'olio.llm.chatOptions', num_ctx: 8192, max_tokens: 4096, temperature: 0.9 }
            }
        });
        expect(r.ok(), 'create ' + name + ': ' + r.status()).toBeTruthy();
        return await r.json();
    }

    async function uiNumCtx(page) {
        return await page.evaluate(() => {
            const lbl = document.querySelector('label[for="num_ctx"]');
            const box = lbl && lbl.parentElement;
            const inp = box && (box.querySelector('input[type="number"]') || box.querySelector('input'));
            return inp ? Number(inp.value) : null;
        });
    }

    async function openOptions(page, oid) {
        await page.goto('/#!/view/olio.llm.chatConfig/' + oid);
        await page.waitForFunction((o) => window.location.hash.includes(o), oid, { timeout: 15000 });
        await page.locator('.form-tab-bar button:has-text("Options")').first().click();
        await expect(page.getByRole('button', { name: /Detect from Model/ }).first()).toBeVisible({ timeout: 10000 });
    }

    test.beforeAll(async ({ request }) => {
        shared = await ensureSharedTestUser(null);
        let name = await ensureChatConfig(request, null);
        let ctx = await newCtx();
        await loginCtx(ctx, shared);
        dir = await ensurePath(ctx, 'auth.group', 'data', '~/Chat');
        let r = await ctx.post(REST + '/model/search', {
            data: {
                schema: 'io.query', type: 'olio.llm.chatConfig', cache: false, request: ['id', 'connection'],
                fields: [
                    { name: 'name', comparator: 'equals', value: name },
                    { name: 'groupId', comparator: 'equals', value: dir.id },
                    { name: 'organizationId', comparator: 'equals', value: dir.organizationId }
                ]
            }
        });
        conn = (await r.json()).results[0].connection;
        let stamp = Date.now();
        a = await createCfg(ctx, 'detect-scope-A-' + stamp);
        b = await createCfg(ctx, 'detect-scope-B-' + stamp);
        await ctx.dispose();
    });

    test.afterAll(async () => {
        let ctx = await newCtx();
        await loginCtx(ctx, shared);
        for (const c of [a, b]) {
            if (c && c.objectId) await ctx.delete(REST + '/model/olio.llm.chatConfig/' + c.objectId);
        }
        await ctx.dispose();
    });

    test('Apply + Save on A leaves B untouched (server and UI)', async ({ page }) => {
        // The direct A->B jump used to throw inside Mithril's update (B rendered without tab bar or favorite) -
        // fail on any script error, not only on the values.
        const pageErrors = [];
        page.on('pageerror', (err) => pageErrors.push(String(err)));
        page.on('console', (msg) => { if (msg.type() === 'error' && /TypeError|ReferenceError/.test(msg.text())) pageErrors.push(msg.text()); });
        await requireServices(test, ['llm']);
        await attachSharedSession(page, shared);
        await openOptions(page, a.objectId);
        expect(await uiNumCtx(page)).toBe(8192);
        await page.getByRole('button', { name: /Detect from Model/ }).first().click();
        await expect(page.locator('[data-testid="model-detect-status"]')).toContainText('-token window', { timeout: 15000 });
        await page.locator('[data-testid="model-detect-apply"]').click();
        await expect(page.locator('[data-testid="model-detect-dialog"]')).toHaveCount(0, { timeout: 5000 });
        expect(await uiNumCtx(page)).toBe(40960);
        await page.locator('.result-nav button:has(span:text-is("save"))').first().click();
        await expect(page.getByText('Saved!').first()).toBeVisible({ timeout: 10000 });

        let ctx = await newCtx();
        await loginCtx(ctx, shared);
        let oa = await readOpts(ctx, a.objectId);
        let ob = await readOpts(ctx, b.objectId);
        console.log('[model-detect-scope] A=' + JSON.stringify(oa) + ' B=' + JSON.stringify(ob));
        expect(oa.num_ctx, 'A saved with the model window').toBe(40960);
        // Embedded options are stored without fields at their model default (num_ctx 8192, max_tokens 4096), so an
        // absent field reads as the default.
        expect(ob.num_ctx ?? 8192, 'B unchanged on the server').toBe(8192);
        expect(ob.max_tokens ?? 4096).toBe(4096);
        expect(ob.top_k, 'B did not get the model sampling').toBeUndefined();
        expect(ob.temperature).toBe(0.9);
        await ctx.dispose();

        await openOptions(page, b.objectId);
        expect(await uiNumCtx(page), 'B unchanged in the UI').toBe(8192);
        expect(pageErrors, 'no script errors across the A->B jump').toEqual([]);
    });
});
