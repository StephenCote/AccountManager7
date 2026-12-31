/**
 * chatConfig.memoryRecallMinSimilarity (2026-12-31): the Layer 3 recall cosine cutoff can be read and changed in the
 * chat config form, and the change persists. A config created without the field stores 0 (= the recommended default
 * server-side) and the form shows the recommended default, 0.45.
 *
 * Runs as the SHARED TEST USER (never admin). Self-cleaning: deletes the chatConfig it creates.
 */
import { test, expect, request as pwRequest } from '@playwright/test';
import { ensureSharedTestUser, apiLogin, apiLogout, ensurePath, deleteObject } from './helpers/api.js';

const BASE_URL = process.env.PLAYWRIGHT_BASE_URL || 'https://localhost:8899';
const REST = '/AccountManagerService7/rest';
const ORG = '/Development';
const FIELD = 'memoryRecallMinSimilarity';

// ── UI login as the shared user + WebSocket stub (pattern from chapBook.spec.js loginAsSharedUser) ──
async function loginAsSharedUser(page, creds) {
    const resp = await page.request.post(REST + '/login', {
        data: {
            schema: 'auth.credential',
            organizationPath: ORG,
            name: creds.testUserName,
            credential: Buffer.from(creds.testPassword).toString('base64'),
            type: 'hashed_password'
        }
    });
    if (!resp.ok() && resp.status() !== 204) {
        throw new Error('API login failed: HTTP ' + resp.status());
    }

    // Stub WebSocket — Docker's nginx strips cookies on the WS upgrade so Tomcat closes the
    // connection, which triggers forceLogin() and redirects to #!/sig ~1s after load.
    await page.addInitScript(() => {
        window.WebSocket = class StubWS {
            constructor(url) {
                this.url = url;
                this.readyState = 0;
                this.onopen = null; this.onclose = null;
                this.onmessage = null; this.onerror = null;
                this.bufferedAmount = 0; this.extensions = ''; this.protocol = '';
                setTimeout(() => {
                    this.readyState = 1;
                    if (this.onopen) this.onopen({ type: 'open', target: this });
                }, 50);
            }
            send() {}
            close() { this.readyState = 3; }
            addEventListener() {} removeEventListener() {} dispatchEvent() { return true; }
        };
        window.WebSocket.CONNECTING = 0;
        window.WebSocket.OPEN = 1;
        window.WebSocket.CLOSING = 2;
        window.WebSocket.CLOSED = 3;
    });

    await page.goto('/', { timeout: 30000 });
    await page.waitForFunction(
        () => window.location.hash.includes('/main') && document.querySelector('[role="main"]'),
        { timeout: 30000 }
    );
}


let creds = null;
let orgId = null;
let cfgName = null;
let cfgObjectId = null;

async function sharedApiContext() {
    let ctx = await pwRequest.newContext({ baseURL: BASE_URL, ignoreHTTPSErrors: true });
    let resp = await apiLogin(ctx, { org: ORG, user: creds.testUserName, password: creds.testPassword });
    if (!resp.ok() && resp.status() !== 204) {
        await ctx.dispose();
        throw new Error('shared-user REST login failed: HTTP ' + resp.status());
    }
    return ctx;
}

async function readConfig(ctx, name) {
    let resp = await ctx.post(REST + '/model/search', {
        data: {
            schema: 'io.query', type: 'olio.llm.chatConfig',
            fields: [
                { name: 'name', comparator: 'equals', value: name },
                { name: 'organizationId', comparator: 'equals', value: orgId }
            ],
            request: ['id', 'objectId', 'name', FIELD], recordCount: 1, cache: false
        }
    });
    if (!resp.ok()) return null;
    let body = await resp.json().catch(() => null);
    return (body && body.results && body.results.length) ? body.results[0] : null;
}

test.describe('Chat config — memory recall min similarity is editable', () => {
    test.describe.configure({ timeout: 120000 });

    test.beforeAll(async ({ request }) => {
        creds = await ensureSharedTestUser(request);
        cfgName = 'e2e-recall-cut-' + Date.now().toString(36);
        let ctx = await sharedApiContext();
        try {
            let chatDir = await ensurePath(ctx, 'auth.group', 'data', '~/Chat');
            expect(chatDir && chatDir.id).toBeTruthy();
            orgId = chatDir.organizationId;
            let createResp = await ctx.post(REST + '/model', {
                data: { schema: 'olio.llm.chatConfig', name: cfgName, groupId: chatDir.id, groupPath: chatDir.path }
            });
            expect(createResp.ok(), 'create chatConfig (HTTP ' + createResp.status() + ')').toBe(true);
            let cfg = await readConfig(ctx, cfgName);
            expect(cfg && cfg.objectId).toBeTruthy();
            cfgObjectId = cfg.objectId;
            // Created over REST without the field: the column holds 0 (DOUBLE DDL default; 0 is omitted on the wire),
            // which Chat.getRecallMinSimilarity treats as the recommended default. The form shows the schema default.
            console.log('[chatConfigRecallCutoff] created ' + FIELD + '=' + cfg[FIELD]);
            expect(cfg[FIELD] == null || Number(cfg[FIELD]) === 0, 'REST create without the field stores 0 / unset').toBe(true);
            await apiLogout(ctx);
        } finally {
            await ctx.dispose();
        }
    });

    test.afterAll(async () => {
        if (!creds || !cfgObjectId) return;
        let ctx = await sharedApiContext();
        try {
            await deleteObject(ctx, 'olio.llm.chatConfig', cfgObjectId);
            let gone = await readConfig(ctx, cfgName);
            console.log('[chatConfigRecallCutoff] cleanup ' + cfgName + ' -> ' + (gone ? 'STILL PRESENT' : 'deleted'));
            expect(gone).toBeNull();
            await apiLogout(ctx);
        } finally {
            await ctx.dispose();
        }
    });

    test('shows 0.45, saves 0.6, and 0.6 persists', async ({ page }) => {
        await loginAsSharedUser(page, creds);
        await page.goto('/#!/view/olio.llm.chatConfig/' + cfgObjectId);
        let input = page.locator('input[name="' + FIELD + '"]').first();
        await expect(input).toBeVisible({ timeout: 20000 });
        expect(Number(await input.inputValue())).toBe(0.45);

        await input.fill('0.6');
        await page.waitForTimeout(200);
        let saveBtn = page.locator('button:has(span.material-symbols-outlined:text("save"))').first();
        await expect(saveBtn).toBeVisible({ timeout: 5000 });
        await saveBtn.click();
        await page.waitForTimeout(2000);

        let ctx = await sharedApiContext();
        try {
            let cfg = await readConfig(ctx, cfgName);
            console.log('[chatConfigRecallCutoff] persisted ' + FIELD + '=' + (cfg && cfg[FIELD]));
            expect(Number(cfg[FIELD])).toBe(0.6);
            await apiLogout(ctx);
        } finally {
            await ctx.dispose();
        }

        await page.reload();
        let again = page.locator('input[name="' + FIELD + '"]').first();
        await expect(again).toBeVisible({ timeout: 20000 });
        expect(Number(await again.inputValue())).toBe(0.6);
    });
});
