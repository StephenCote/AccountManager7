/**
 * policy.run step in the workflow editor (UAT 5, ChatWorkflowDesign §10.1 #54), deployed stack, as the SHARED TEST USER:
 *
 *   1. A policy record in the user's ~/Policies (REST).
 *   2. Chat Workflows → New workflow; add a "Run policy" step from the palette; Validate reports that exactly one of
 *      policy / policyTemplate must be set (server validation, shown in the editor).
 *   3. The step's Policy param is an entity picker (ObjectPicker over policy.policy): pick the record, Save → valid.
 *   4. The stored step carries the policy's objectId; after a reload the editor shows the policy's name, not the id.
 *
 * No LLM. Self-cleaning: deletes the workflow and the policy.
 */
import { test, expect, request as pwRequest } from '@playwright/test';
import { randomUUID } from 'crypto';
import { login } from './helpers/auth.js';
import { ensureSharedTestUser, ensurePath, deleteObject } from './helpers/api.js';

const BASE_URL = process.env.PLAYWRIGHT_BASE_URL || 'https://localhost:8899';
const REST = BASE_URL + '/AccountManagerService7/rest';
const b64 = (s) => Buffer.from(s).toString('base64');

async function apiCtx(creds) {
    const ctx = await pwRequest.newContext({ baseURL: BASE_URL, ignoreHTTPSErrors: true });
    const lr = await ctx.post(REST + '/login', { data: { schema: 'auth.credential', organizationPath: '/Development',
        name: creds.testUserName, credential: b64(creds.testPassword), type: 'hashed_password' } });
    expect(lr.ok(), 'shared-user REST login').toBe(true);
    return ctx;
}

test.describe('Chat Workflow — policy.run step', () => {
    let creds, policy, wfOid;
    const sfx = randomUUID().slice(0, 8);
    /// '000 …' so it sorts onto the picker's first page.
    const policyName = '000 e2e policy.run ' + sfx;
    const wfName = 'e2e-wf-policyrun-' + sfx;

    test.beforeAll(async ({ request }) => {
        creds = await ensureSharedTestUser(request);
        const ctx = await apiCtx(creds);
        try {
            const dir = await ensurePath(ctx, 'auth.group', 'data', '~/Policies');
            const r = await ctx.post(REST + '/model', { data: { schema: 'policy.policy', groupId: dir.id, groupPath: dir.path, name: policyName, enabled: true } });
            expect(r.ok(), 'policy create HTTP ' + r.status()).toBe(true);
            policy = await r.json();
            expect(policy.objectId).toBeTruthy();
        } finally {
            await ctx.dispose();
        }
    });

    test.afterAll(async () => {
        if (!creds) return;
        const ctx = await apiCtx(creds);
        try {
            if (wfOid) await deleteObject(ctx, 'olio.llm.workflow', wfOid);
            if (policy && policy.objectId) await deleteObject(ctx, 'policy.policy', policy.objectId);
            console.log('[wfPolicyRun] cleanup workflow=' + wfOid + ' policy=' + (policy && policy.objectId));
        } finally {
            await ctx.dispose();
        }
    });

    test('add a Run policy step, pick the policy with the entity picker, save valid', async ({ page }) => {
        await login(page, { user: creds.testUserName, password: creds.testPassword });
        await page.goto('/#!/chat/workflows');
        await expect(page.locator('[data-testid="wf-list"]')).toBeVisible({ timeout: 20000 });
        await page.locator('[data-testid="wf-new"]').click();
        await page.locator('[data-testid="wf-name-input"]').fill(wfName);
        await page.locator('[data-testid="wf-group-input"]').fill('~/Chat/Workflows');
        await page.locator('[data-testid="wf-name-confirm"]').click();
        await page.waitForURL(/#!\/chat\/workflow\/[0-9a-f-]+/, { timeout: 20000 });
        wfOid = page.url().match(/workflow\/([0-9a-f-]+)/)[1];
        await expect(page.locator('[data-testid="wf-title"]')).toHaveText(wfName, { timeout: 20000 });

        // 2. Add the step; unconfigured it is invalid.
        await page.locator('[data-testid="wf-palette-item"][data-type="policy.run"]').click();
        const form = page.locator('[data-testid="wf-step-form"]');
        await expect(form).toContainText('Run policy');
        const param = form.locator('[data-param="policy"]');
        await expect(param.locator('[data-testid="wf-param-object-name"]')).toHaveText('(none)');
        await page.locator('[data-testid="wf-validate"]').click();
        await expect(page.locator('[data-testid="wf-errors"]')).toContainText('set exactly one of policy or policyTemplate', { timeout: 20000 });

        // 3. Pick the policy.
        await param.locator('[data-testid="wf-param-object-pick"]').click();
        const modal = page.locator('div.fixed.inset-0').filter({ has: page.locator('h3') }).last();
        await expect(modal).toBeVisible({ timeout: 15000 });
        const row = modal.locator('tr.tabular-row').filter({ hasText: policyName }).first();
        await expect(row, 'policy listed in the picker').toBeVisible({ timeout: 20000 });
        await row.click();
        await modal.locator('button:has(span:text("check"))').click();
        await expect(modal).not.toBeVisible({ timeout: 5000 });
        await expect(param.locator('[data-testid="wf-param-object-name"]')).toHaveText(policyName);

        await page.locator('[data-testid="wf-save"]').click();
        await expect(page.locator('[data-testid="wf-dirty"]')).toHaveCount(0, { timeout: 20000 });
        await expect(page.locator('[data-testid="wf-status"]')).toHaveText('valid', { timeout: 20000 });

        // 4. Stored objectId; the name resolves after a reload.
        const ctx = await apiCtx(creds);
        try {
            const full = await (await ctx.get(REST + '/model/olio.llm.workflow/' + wfOid + '/full')).json();
            const step = (full.steps || []).find((s) => s.stepType === 'policy.run');
            expect(step, 'policy.run step stored').toBeTruthy();
            const params = JSON.parse(step.params || '{}');
            console.log('[wfPolicyRun] stored step ' + step.key + ' params=' + step.params);
            expect(params.policy).toBe(policy.objectId);
        } finally {
            await ctx.dispose();
        }
        await page.reload();
        await expect(page.locator('[data-testid="wf-title"]')).toHaveText(wfName, { timeout: 20000 });
        await page.locator('[data-testid="wf-node"][data-type="policy.run"]').click();
        await expect(form.locator('[data-param="policy"] [data-testid="wf-param-object-name"]')).toHaveText(policyName, { timeout: 20000 });

        // Clear empties the param again.
        await form.locator('[data-param="policy"] [data-testid="wf-param-object-clear"]').click();
        await expect(form.locator('[data-param="policy"] [data-testid="wf-param-object-name"]')).toHaveText('(none)');
    });
});
