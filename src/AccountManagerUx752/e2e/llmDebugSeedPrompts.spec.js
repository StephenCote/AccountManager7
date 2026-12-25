/**
 * "Load default prompts" — the prompt library seed (POST /rest/chat/library/prompt/init).
 *
 * 2026-12-25: the control moved from the App Panel's LLM Debug card (src/chat/LLMDebugPanel.js) to
 * Admin > System (features/systemAdmin/systemAdminView.js promptLibrarySection), and the endpoint became
 * administrator-only (ChatService.initializePromptLibrary -> AdminMaintenanceUtil.requireAdministrator).
 *
 * Proves, in a real browser against the live stack:
 *   - as the admin-ROLE test user (`ensureAdminRoleTestUser`, an AccountAdministrators member of /Development —
 *     never `admin`), clicking "Load default prompts" on Admin > System POSTs prompt/init, the server answers 200
 *     {status:"ok", created[], exists[], failed[]} with no failures, every chat-session template (rpg, openChat,
 *     sms, memoryChat) is reported created-or-present and magic8 is not, the card renders the summary, and a
 *     second click creates nothing (create-only, idempotent);
 *   - the LLM Debug card no longer offers the button;
 *   - the shared plain user (`ensureSharedTestUser`) is refused with 403 {error} naming Admin > System.
 *
 * The 403 test needs the Service7 build that carries the gate; against an older deployed WAR it fails (the old
 * route answers 200 to any user). That is a deployment gap, not a test to relax.
 *
 * Run (Docker stack — MUST use 127.0.0.1, localhost resolves to unmapped IPv6 ::1):
 *   PLAYWRIGHT_BASE_URL=https://127.0.0.1:9443 npx playwright test e2e/llmDebugSeedPrompts.spec.js --workers=1 --project=chromium
 */
import { test, expect } from './helpers/fixtures.js';
import { login } from './helpers/auth.js';
import { ensureAdminRoleTestUser, ensureSharedTestUser, apiLogin } from './helpers/api.js';

const BASE = process.env.PLAYWRIGHT_BASE_URL || 'https://127.0.0.1:9443';
const REST = BASE + '/AccountManagerService7/rest';
const CHAT_TEMPLATES = ['rpg', 'openChat', 'sms', 'memoryChat'];

let featAdmin, shared;

async function clickSeed(page) {
    const button = page.locator('#systemAdminPromptSeed');
    await expect(button, 'seed button not rendered on Admin > System').toBeVisible({ timeout: 30000 });
    await expect(button).toBeEnabled({ timeout: 60000 });
    const [resp] = await Promise.all([
        page.waitForResponse(r => r.url().includes('/rest/chat/library/prompt/init') && r.request().method() === 'POST', { timeout: 60000 }),
        button.click()
    ]);
    expect(resp.status(), 'seed endpoint status').toBe(200);
    return await resp.json();
}

test.describe('Admin > System — load default prompts', () => {

    test.beforeAll(async ({ request }) => {
        featAdmin = await ensureAdminRoleTestUser(request);
        shared = await ensureSharedTestUser(request);
        expect(featAdmin.roleAssigned, 'the AccountAdministrators role could not be assigned').toBe(true);
    });

    test('an administrator seeds the prompt library from the admin panel; the result is shown and idempotent', async ({ page }) => {
        await login(page, { user: featAdmin.testUserName, password: featAdmin.testPassword });
        await page.goto('/#!/admin/system');
        await expect(page.locator('h2', { hasText: 'Prompt library' })).toBeVisible({ timeout: 30000 });

        const first = await clickSeed(page);
        console.log('[seed-1] ' + JSON.stringify({ created: first.created, failed: first.failed, existsCount: first.exists.length }));
        expect(first.status).toBe('ok');
        expect(first.failed).toEqual([]);
        const seen1 = [...first.created, ...first.exists];
        for (const n of CHAT_TEMPLATES) {
            expect(seen1, 'chat template ' + n + ' not reported').toContain('promptTemplate:' + n);
        }
        expect(seen1).not.toContain('promptTemplate:magic8');

        const status = page.locator('#systemAdminPromptSeedResult');
        await expect(status).toBeVisible({ timeout: 10000 });
        await expect(status).toHaveAttribute('data-seed-status', 'ok');
        await expect(status).toContainText(first.created.length + ' added');
        await expect(status).toContainText(first.exists.length + ' already present');

        const second = await clickSeed(page);
        console.log('[seed-2] ' + JSON.stringify({ created: second.created, failed: second.failed, existsCount: second.exists.length }));
        expect(second.status).toBe('ok');
        expect(second.created).toEqual([]);
        expect(second.failed).toEqual([]);
        for (const n of CHAT_TEMPLATES) {
            expect(second.exists).toContain('promptTemplate:' + n);
        }
        await expect(status).toContainText('0 added');
    });

    test('the LLM Debug card no longer offers the seed button', async ({ page }) => {
        await login(page, { user: shared.testUserName, password: shared.testPassword });
        await page.goto('/#!/app');
        await expect(page.locator('[data-llm-debug]').first()).toBeVisible({ timeout: 30000 });
        await expect(page.locator('[data-testid="llm-debug-seed-prompts"]')).toHaveCount(0);
    });

    test('REST: the shared plain user is refused with 403 {error}', async ({ request }) => {
        await apiLogin(request, { user: shared.testUserName, password: shared.testPassword });
        const r = await request.post(REST + '/chat/library/prompt/init');
        const text = await r.text();
        console.log('[seed-plain] ' + r.status() + ' ' + text.substring(0, 200));
        expect(r.status(), 'a plain user must not seed the prompt library').toBe(403);
        const body = JSON.parse(text);
        expect(body.error).toContain('Admin > System');
    });
});
