/**
 * App Panel > LLM Debug "Load default prompts" button (src/chat/LLMDebugPanel.js, seedPromptLibrary).
 *
 * Proves, in a real browser as the shared (non-admin) user against the live stack:
 *   - clicking the button POSTs /rest/chat/library/prompt/init and the server answers 200 with
 *     {status:"ok", created[], exists[], failed[]} and no failures;
 *   - every seeded name is reported as created or already present, including the chat-session templates
 *     (rpg, openChat, sms, memoryChat) that were added to the seed list — and NOT magic8;
 *   - the panel renders the status line from that result;
 *   - a second click creates nothing (the seed is create-only and idempotent) and reports the chat
 *     templates as already present.
 *
 * Run (Docker stack — MUST use 127.0.0.1, localhost resolves to unmapped IPv6 ::1):
 *   PLAYWRIGHT_BASE_URL=https://127.0.0.1:9443 npx playwright test e2e/llmDebugSeedPrompts.spec.js --workers=1 --project=chromium
 */
import { test, expect } from '@playwright/test';
import { apiLogin, ensureSharedTestUser } from './helpers/api.js';

const CHAT_TEMPLATES = ['rpg', 'openChat', 'sms', 'memoryChat'];
let shared = null;

async function loginAsSharedUser(page) {
    const resp = await apiLogin(page.request, { user: shared.testUserName, password: shared.testPassword });
    expect(resp.ok() || resp.status() === 204, 'shared user login failed: ' + resp.status()).toBe(true);
    await page.addInitScript(() => {
        window.WebSocket = class StubWS {
            constructor(url) {
                this.url = url; this.readyState = 0;
                this.onopen = null; this.onclose = null; this.onmessage = null; this.onerror = null;
                this.bufferedAmount = 0; this.extensions = ''; this.protocol = '';
                setTimeout(() => { this.readyState = 1; if (this.onopen) this.onopen({ type: 'open', target: this }); }, 50);
            }
            send() {} close() { this.readyState = 3; }
            addEventListener() {} removeEventListener() {} dispatchEvent() { return true; }
        };
        window.WebSocket.CONNECTING = 0; window.WebSocket.OPEN = 1;
        window.WebSocket.CLOSING = 2; window.WebSocket.CLOSED = 3;
    });
    await page.goto('/', { timeout: 30000 });
    await page.waitForFunction(
        () => window.location.hash.includes('/main') && document.querySelector('[role="main"]'),
        { timeout: 30000 }
    );
}

async function clickSeed(page) {
    const button = page.locator('[data-testid="llm-debug-seed-prompts"]');
    await expect(button, 'seed button not rendered in the LLM Debug card').toBeVisible({ timeout: 15000 });
    const [resp] = await Promise.all([
        page.waitForResponse(r => r.url().includes('/rest/chat/library/prompt/init') && r.request().method() === 'POST', { timeout: 60000 }),
        button.click()
    ]);
    expect(resp.status(), 'seed endpoint status').toBe(200);
    return await resp.json();
}

test.describe('LLM Debug — load default prompts', () => {
    test.beforeAll(async ({ request }) => {
        shared = await ensureSharedTestUser(request);
    });

    test('seeds the prompt library, reports the result, and is idempotent', async ({ page }) => {
        await loginAsSharedUser(page);
        await page.goto('/#!/app');

        const first = await clickSeed(page);
        console.log('[seed-1] ' + JSON.stringify({ created: first.created, failed: first.failed, existsCount: first.exists.length }));
        expect(first.status).toBe('ok');
        expect(first.failed).toEqual([]);
        const seen1 = [...first.created, ...first.exists];
        for (const n of CHAT_TEMPLATES) {
            expect(seen1, 'chat template ' + n + ' not reported').toContain('promptTemplate:' + n);
        }
        expect(seen1).not.toContain('promptTemplate:magic8');

        const status = page.locator('[data-seed-status]');
        await expect(status).toBeVisible({ timeout: 10000 });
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
});
