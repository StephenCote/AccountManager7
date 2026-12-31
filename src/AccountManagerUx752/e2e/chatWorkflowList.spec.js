/**
 * Chat Workflows list (ChatWorkflowDesign §8), as the SHARED TEST USER (never admin), no LLM:
 *   - the Library folder lists the shipped workflows (/Library/Workflows, seeded by /chat/library/init);
 *   - a library workflow opens read-only in the editor (no Save; "Copy to my workflows" instead);
 *   - Copy from the library lands in ~/Chat/Workflows and is listed there;
 *   - Delete removes it (list and REST).
 * Requires the chat library to be initialized (an administrator runs /chat/library/init; the deploy step does).
 */
import { test, expect, request as pwRequest } from '@playwright/test';
import { login } from './helpers/auth.js';
import { ensureSharedTestUser } from './helpers/api.js';

const BASE_URL = process.env.PLAYWRIGHT_BASE_URL || 'https://localhost:8899';
const REST = BASE_URL + '/AccountManagerService7/rest';
const b64 = (s) => Buffer.from(s).toString('base64');

test.describe('Chat Workflows list — library, copy, delete', () => {
    test.describe.configure({ timeout: 120000 });
    let creds;

    test.beforeAll(async ({ request }) => {
        creds = await ensureSharedTestUser(request);
    });

    test('copy a library workflow, see it under My workflows, delete it', async ({ page }) => {
        page.on('pageerror', (e) => console.log('[pageerror] ' + e.message));
        await login(page, { user: creds.testUserName, password: creds.testPassword });
        await page.goto('/#!/chat/workflows');
        await expect(page.locator('[data-testid="wf-list"]')).toBeVisible({ timeout: 20000 });

        await page.locator('[data-testid="wf-folder"][data-path="/Library/Workflows"]').click();
        const libRows = page.locator('[data-testid="wf-row"]');
        await expect(page.locator('[data-testid="wf-row"][data-name="standard"]'), 'library workflows are listed (is the chat library initialized?)').toBeVisible({ timeout: 20000 });
        const libNames = await libRows.evaluateAll((rows) => rows.map((r) => r.getAttribute('data-name')));
        console.log('[wfList] library: ' + libNames.join(', '));
        expect(libNames).toEqual(expect.arrayContaining(['standard', 'generalChat', 'rpg', 'behavioral', 'coding', 'analysis']));
        await expect(page.locator('[data-testid="wf-row"][data-name="standard"] [data-testid="wf-delete"]'), 'no delete on library rows').toHaveCount(0);

        // Library workflow opens read-only.
        await page.locator('[data-testid="wf-row"][data-name="standard"] [data-testid="wf-open"]').click();
        await expect(page.locator('[data-testid="wf-readonly"]')).toBeVisible({ timeout: 20000 });
        await expect(page.locator('[data-testid="wf-save"]')).toHaveCount(0);
        await expect(page.locator('[data-testid="wf-node"]')).toHaveCount(13);
        // Every node is fitted into the canvas on open (not clipped under the palette or side panel).
        const canvas = await page.locator('[data-testid="wf-canvas"]').boundingBox();
        for (const nb of await page.locator('[data-testid="wf-node"]').evaluateAll(els => els.map(e => { const r = e.getBoundingClientRect(); return { l: r.left, r: r.right, t: r.top, b: r.bottom }; }))) {
            expect(nb.l).toBeGreaterThanOrEqual(canvas.x - 1);
            expect(nb.r).toBeLessThanOrEqual(canvas.x + canvas.width + 1);
            expect(nb.t).toBeGreaterThanOrEqual(canvas.y - 1);
            expect(nb.b).toBeLessThanOrEqual(canvas.y + canvas.height + 1);
        }
        await page.screenshot({ path: 'e2e/screenshots/chatWorkflow-standard-readonly.png' });
        await page.locator('[data-testid="wf-back"]').click();

        // Copy from the library.
        const copyName = 'e2e-libcopy-' + Date.now().toString(36);
        await page.locator('[data-testid="wf-folder"][data-path="/Library/Workflows"]').click();
        await page.locator('[data-testid="wf-row"][data-name="rpg"] [data-testid="wf-copy"]').click();
        await page.locator('[data-testid="wf-name-input"]').fill(copyName);
        await page.locator('[data-testid="wf-name-confirm"]').click();
        const row = page.locator('[data-testid="wf-row"][data-name="' + copyName + '"]');
        await expect(row, 'copy listed under My workflows').toBeVisible({ timeout: 20000 });
        await expect(page.locator('[data-testid="wf-folder"][data-path="~/Chat/Workflows"]')).toHaveClass(/font-medium/);

        // The copy carries the rpg params (recall 800, extract every 5, two per segment).
        const href = await row.locator('[data-testid="wf-open"]').getAttribute('href');
        const oid = href.split('/chat/workflow/')[1];
        const ctx = await pwRequest.newContext({ baseURL: BASE_URL, ignoreHTTPSErrors: true });
        try {
            await ctx.post(REST + '/login', { data: { schema: 'auth.credential', organizationPath: '/Development',
                name: creds.testUserName, credential: b64(creds.testPassword), type: 'hashed_password' } });
            const full = await (await ctx.get(REST + '/model/olio.llm.workflow/' + oid + '/full')).json();
            const ex = full.steps.find((s) => s.stepType === 'memory.extract');
            const p = JSON.parse(ex.params || '{}');
            console.log('[wfList] copy extract params=' + JSON.stringify(p) + ' groupPath=' + full.groupPath);
            expect(String(full.groupPath)).toMatch(/\/Chat\/Workflows$/);
            expect(p.memoryExtractionMaxPerSegment).toBe(2);

            // Delete through the UI.
            await row.locator('[data-testid="wf-delete"]').click();
            await page.getByRole('dialog').getByRole('button', { name: 'Delete' }).click();
            await expect(row).toHaveCount(0, { timeout: 20000 });
            const gone = await ctx.get(REST + '/model/olio.llm.workflow/' + oid);
            console.log('[wfList] after delete GET HTTP ' + gone.status());
            expect(gone.status() === 404 || (await gone.text()) === '').toBe(true);
            await ctx.get(REST + '/logout').catch(() => {});
        } finally {
            await ctx.dispose();
        }
    });
});
