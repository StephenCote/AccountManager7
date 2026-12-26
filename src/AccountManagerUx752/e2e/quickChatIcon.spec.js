/**
 * Top-menu quick-chat icon (components/topMenu.js quickChatIcon, core/llmActivity.js), 2026-12-26:
 *   a) clicking it opens the chat view;
 *   b) it pulses while one of this browser's chat replies is pending/streaming — including after leaving /chat —
 *      and stops when the reply completes.
 *
 * Shared test user (NEVER admin). The message is really sent through the quick chat box and the chat view, so
 * chatCfg.pending is genuine app state. What is NOT real: the server's reply. The WebSocket is stubbed (Docker
 * nginx drops the session cookie on the WS upgrade — troubleshooting.md), so no stream frames arrive; the end of
 * the reply is delivered by calling the client's own stream callbacks (page.chatStream.onchatstart /
 * onchatcomplete — exactly what pageClient's socket dispatch calls for a server frame), reached through the
 * app's window.__am7page. Runs against Docker dist (PLAYWRIGHT_BASE_URL=https://127.0.0.1:9443) or a Vite dev server.
 */
import { test, expect } from '@playwright/test';
import { ensureSharedTestUser, deleteObject } from './helpers/api.js';
import { login } from './helpers/auth.js';

const BASE_URL = process.env.PLAYWRIGHT_BASE_URL || 'https://localhost:8899';
const REST = BASE_URL + '/AccountManagerService7/rest';

test.use({ launchOptions: { args: ['--host-resolver-rules=MAP localhost 127.0.0.1'] } });

test('quick-chat icon opens the chat view and pulses while a reply is in flight', async ({ page }) => {
    let shared = await ensureSharedTestUser(null);
    await login(page, { user: shared.testUserName, password: shared.testPassword });
    let created = [];
    let icon = page.locator('[data-testid="quick-chat-open"]');

    try {
        // Idle: present, not pulsing.
        await expect(icon).toBeVisible({ timeout: 20000 });
        await expect(icon).toHaveAttribute('data-llm-active', 'false');
        await expect(icon).not.toHaveClass(/animate-pulse/);

        // a) Click opens the chat view (the box itself is hidden there).
        await icon.click();
        await page.waitForURL(/#!\/chat/, { timeout: 20000 });
        await expect(page.locator('[data-testid="quick-chat"]')).toHaveCount(0);

        // b) Start a real chat from the quick chat box: the message is sent and the reply is pending.
        await page.evaluate(() => { window.location.hash = '#!/main'; });
        await expect(icon).toBeVisible({ timeout: 20000 });
        let text = 'icon pulse check ' + Date.now();
        let box = page.locator('[data-testid="quick-chat"] input[name="quickchat"]');
        await box.fill(text);
        await box.press('Enter');
        await page.waitForURL(/#!\/chat/, { timeout: 30000 });
        await expect(page.locator('[data-chat-role="user"]').filter({ hasText: text })).toBeVisible({ timeout: 30000 });
        await expect(page.getByText('Thinking...')).toBeVisible();

        let rows = await (await page.request.post(REST + '/model/search', { data: {
            schema: 'io.query', type: 'olio.llm.chatRequest', cache: false, request: ['id', 'objectId', 'name'],
            fields: [{ name: 'name', comparator: 'like', value: text.substring(0, 20) + '%' }]
        } })).json();
        for (let r of (rows.results || [])) created.push(r.objectId);

        // Leave the chat view while the reply is still pending: the icon pulses.
        await page.evaluate(() => { window.location.hash = '#!/main'; });
        await expect(icon).toBeVisible({ timeout: 20000 });
        await expect(icon).toHaveAttribute('data-llm-active', 'true', { timeout: 5000 });
        await expect(icon).toHaveClass(/animate-pulse/);
        await expect(icon).toHaveAttribute('title', /running/);

        // The reply finishes (delivered through the client's own stream callbacks — see header): pulse stops.
        // The app's own page instance (main.js window.__am7page): a dynamic import('/src/core/pageClient.js')
        // here resolved to a DIFFERENT module instance whose chatStream was unset (measured 2026-12-26).
        let delivered = await page.evaluate(() => {
            let s = window.__am7page && window.__am7page.chatStream;
            if (!s) return false;
            s.onchatstart('e2e-stream');
            s.onchatupdate('e2e-stream', 'ok');
            s.onchatcomplete('e2e-stream');
            return true;
        });
        expect(delivered, 'a chat stream was registered for the pending reply').toBe(true);
        await expect(icon).toHaveAttribute('data-llm-active', 'false', { timeout: 5000 });
        await expect(icon).not.toHaveClass(/animate-pulse/);

        // Still clickable back into the chat.
        await icon.click();
        await page.waitForURL(/#!\/chat/, { timeout: 20000 });
    } finally {
        for (let oid of created) await deleteObject(page.request, 'olio.llm.chatRequest', oid).catch(function () {});
    }
});
