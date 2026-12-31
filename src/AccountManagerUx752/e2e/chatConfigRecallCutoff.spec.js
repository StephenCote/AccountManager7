/**
 * Memory recall min similarity (Layer 3 recall cosine cutoff). Until the Chat Workflow change (2026-12-31) this was
 * chatConfig.memoryRecallMinSimilarity; it is now the memoryRecallMinSimilarity param of the workflow's memory.recall
 * step, edited in the workflow editor's catalog-generated step form. A workflow created from the standard one stores
 * no value (catalog default), the form shows the recommended default 0.45 (0 still means 0.45 server-side), and a
 * saved 0.6 persists and is shown again after a reload.
 *
 * Runs as the SHARED TEST USER (never admin). No LLM. Self-cleaning: deletes the workflow it creates.
 */
import { test, expect, request as pwRequest } from '@playwright/test';
import { login } from './helpers/auth.js';
import { ensureSharedTestUser, deleteObject } from './helpers/api.js';

const BASE_URL = process.env.PLAYWRIGHT_BASE_URL || 'https://localhost:8899';
const REST = BASE_URL + '/AccountManagerService7/rest';
const b64 = (s) => Buffer.from(s).toString('base64');

let creds = null;
let wfOid = null;

async function apiCtx() {
    const ctx = await pwRequest.newContext({ baseURL: BASE_URL, ignoreHTTPSErrors: true });
    const lr = await ctx.post(REST + '/login', { data: { schema: 'auth.credential', organizationPath: '/Development',
        name: creds.testUserName, credential: b64(creds.testPassword), type: 'hashed_password' } });
    expect(lr.ok(), 'shared-user REST login').toBe(true);
    return ctx;
}

async function recallParams(ctx) {
    const full = await (await ctx.get(REST + '/model/olio.llm.workflow/' + wfOid + '/full')).json();
    const st = (full.steps || []).find((s) => s.stepType === 'memory.recall');
    return JSON.parse((st && st.params) || '{}');
}

test.describe('Workflow memory.recall — min similarity is editable', () => {
    test.describe.configure({ timeout: 120000 });

    test.beforeAll(async ({ request }) => {
        creds = await ensureSharedTestUser(request);
        const ctx = await apiCtx();
        try {
            const r = await ctx.post(REST + '/chat/workflow/create', { data: { name: 'e2e-recall-cut-' + Date.now().toString(36) } });
            expect(r.ok(), 'create workflow HTTP ' + r.status()).toBe(true);
            wfOid = (await r.json()).objectId;
            const p = await recallParams(ctx);
            console.log('[recallCutoff] created recall params=' + JSON.stringify(p));
            expect(p.memoryRecallMinSimilarity, 'created from standard: no stored cutoff').toBeUndefined();
        } finally {
            await ctx.dispose();
        }
    });

    test.afterAll(async () => {
        if (!creds || !wfOid) return;
        const ctx = await apiCtx();
        try {
            await deleteObject(ctx, 'olio.llm.workflow', wfOid);
        } finally {
            await ctx.dispose();
        }
    });

    test('shows 0.45, saves 0.6, and 0.6 persists', async ({ page }) => {
        await login(page, { user: creds.testUserName, password: creds.testPassword });
        await page.goto('/#!/chat/workflow/' + wfOid);
        await page.locator('[data-testid="wf-node"][data-type="memory.recall"]').click();
        const input = page.locator('[data-testid="wf-step-form"] input[name="param_memoryRecallMinSimilarity_num"]');
        await expect(input).toBeVisible({ timeout: 20000 });
        expect(Number(await input.inputValue())).toBe(0.45);

        await input.fill('0.6');
        await page.locator('[data-testid="wf-save"]').click();
        await expect(page.locator('[data-testid="wf-dirty"]')).toHaveCount(0, { timeout: 20000 });

        const ctx = await apiCtx();
        try {
            const p = await recallParams(ctx);
            console.log('[recallCutoff] persisted recall params=' + JSON.stringify(p));
            expect(p.memoryRecallMinSimilarity).toBe(0.6);
        } finally {
            await ctx.dispose();
        }

        await page.reload();
        await page.locator('[data-testid="wf-node"][data-type="memory.recall"]').click();
        const again = page.locator('[data-testid="wf-step-form"] input[name="param_memoryRecallMinSimilarity_num"]');
        await expect(again).toBeVisible({ timeout: 20000 });
        expect(Number(await again.inputValue())).toBe(0.6);
    });
});
