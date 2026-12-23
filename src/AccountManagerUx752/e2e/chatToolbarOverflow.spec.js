/**
 * Chat UX cleanup (features/chat.js, chat/LLMDebugPanel.js): in a real browser as the shared (non-admin)
 * user against the live stack —
 *   - the header actions bar holds only the "Conversation panel" toggle and the "More chat actions" session
 *     menu; Scene Gallery is in the composer tool row; Export / Fullscreen / LLM Debug / Clear history /
 *     Delete session are session-menu items;
 *   - Clear history asks first, and declining sends no POST /rest/chat/clear;
 *   - the session menu's LLM Debug item opens the conversation panel on its LLM Debug tab, which reads
 *     GET /rest/chat/llm/active (200) and carries the relocated Show thoughts / Show MCP context toggles.
 * No LLM generation is involved: the session is a bare olio.llm.chatRequest created over REST.
 *
 * Run (Docker stack — MUST use 127.0.0.1, localhost resolves to unmapped IPv6 ::1):
 *   PLAYWRIGHT_BASE_URL=https://127.0.0.1:9443 npx playwright test e2e/chatToolbarOverflow.spec.js --workers=1 --project=chromium
 */
import { test, expect } from '@playwright/test';
import { apiLogin, ensureSharedTestUser, getOrgFeatures } from './helpers/api.js';
import { ensureChatSessionsSidebar, openChatMenu, chatSidePanel } from './helpers/nav.js';

const BASE_URL = process.env.PLAYWRIGHT_BASE_URL || 'https://localhost:8899';
const REST = BASE_URL + '/AccountManagerService7/rest';
function b64(s) { return Buffer.from(s).toString('base64'); }
function uniq() { return Date.now().toString(36) + Math.random().toString(36).slice(2, 6); }

let shared = null;
let orgFeatures = [];

async function loginAsSharedUser(page) {
    const resp = await apiLogin(page.request, { user: shared.testUserName, password: shared.testPassword });
    expect(resp.ok() || resp.status() === 204, 'shared user login failed: ' + resp.status()).toBe(true);
    // Docker nginx does not forward the session cookie on the WS upgrade; stub it (troubleshooting.md).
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

async function createSession(page) {
    const dir = await page.request.get(REST + '/path/make/auth.group/data/B64-' +
        b64('/home/' + shared.testUserName + '/ChatRequests').replace(/=/g, '%3D'));
    expect(dir.ok(), 'ChatRequests dir: ' + dir.status()).toBe(true);
    const dirJson = await dir.json();
    const name = 'OverflowTest_' + uniq();
    const r = await page.request.post(REST + '/model', {
        data: { schema: 'olio.llm.chatRequest', name: name, groupId: dirJson.id, groupPath: dirJson.path }
    });
    expect(r.ok(), 'create chatRequest: ' + r.status()).toBe(true);
    const created = await r.json();
    return { name: name, objectId: created.objectId };
}

const openOverflow = openChatMenu;

test.describe('Chat toolbar overflow + per-chat LLM Debug drawer', () => {
    test.describe.configure({ timeout: 120000 });
    let session = null;

    test.beforeAll(async ({ request }) => {
        shared = await ensureSharedTestUser(request);
        const feats = await getOrgFeatures(request, { userName: shared.testUserName, password: shared.testPassword });
        expect(feats.status, 'GET /rest/config/features failed').toBe(200);
        orgFeatures = feats.features || [];
    });

    test.afterEach(async ({ page }) => {
        if (session && session.objectId) {
            await page.request.delete(REST + '/model/olio.llm.chatRequest/' + session.objectId).catch(() => {});
        }
        session = null;
    });

    test('overflow holds the moved actions, Clear history confirm can be declined, LLM Debug opens the drawer', async ({ page }) => {
        test.skip(!orgFeatures.includes('chat'), 'chat feature is not enabled for this org');
        await loginAsSharedUser(page);
        session = await createSession(page);

        const clearPosts = [];
        const activeGets = [];
        page.on('request', (req) => { if (/\/rest\/chat\/clear$/.test(req.url())) clearPosts.push(req.method()); });
        page.on('response', (resp) => { if (/\/rest\/chat\/llm\/active$/.test(resp.url())) activeGets.push(resp.status()); });

        // The only stubbed call: report the chat library as initialized so the view loads the session list
        // instead of the setup wizard (the wizard would create shared library records, which this UI test
        // must not do). Every other call below is the live backend.
        await page.route('**/AccountManagerService7/rest/chat/library/status', (route) =>
            route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ initialized: true }) }));

        await page.evaluate(() => { window.location.hash = '#!/chat'; });
        await expect(page.locator('button[title="More chat actions"]'), 'chat toolbar did not render').toBeVisible({ timeout: 30000 });
        await expect(page.locator('text=Chat Library Setup')).toHaveCount(0);

        const sidebar = await ensureChatSessionsSidebar(page);
        const filter = sidebar.locator('input[placeholder="Filter sessions..."]').first();
        if (await filter.isVisible({ timeout: 5000 }).catch(() => false)) await filter.fill(session.name);
        const title = sidebar.locator('span.text-sm.truncate', { hasText: session.name }).first();
        await expect(title, 'new session in the sidebar').toBeVisible({ timeout: 15000 });
        await title.click();
        await expect(page.locator('h2', { hasText: session.name }), 'session selected (header title)').toBeVisible({ timeout: 15000 });
        await expect(page.locator('[data-chat-toolbar="actions"] button[title="Conversation panel"]'), 'session selected (panel toggle)').toBeVisible({ timeout: 15000 });

        // Header actions bar: only the panel toggle + session menu; everything else moved.
        const bar = page.locator('[data-chat-toolbar="actions"]');
        await expect(bar.locator('button')).toHaveCount(2);
        await expect(bar.locator('button[title="More chat actions"]')).toBeVisible();
        for (const moved of ['Scene Gallery', 'Memory Gossip', 'Edit messages', 'Export chat', 'Show portraits', 'Fullscreen', 'Clear history', 'Delete session', 'Show thoughts', 'Hide thoughts']) {
            await expect(bar.locator('button[title="' + moved + '"]'), moved + ' should not be on the header bar').toHaveCount(0);
        }
        // Scene Gallery is a composer tool.
        await expect(page.locator('form:has([name="chatmessage"]) button[title="Scene Gallery"]')).toBeVisible();

        // Session menu contents (a bare session has no messages, so no Edit / Export; Portraits and Emoji left the menu).
        let menu = await openOverflow(page);
        for (const t of ['Fullscreen', 'Clear history', 'Delete session']) {
            await expect(menu.locator('button[title="' + t + '"]'), t + ' in overflow').toBeVisible();
        }
        await expect(menu.locator('[data-testid="chat-llm-debug"]')).toBeVisible();
        await expect(menu.locator('[data-testid="chat-llm-debug"]')).toHaveAttribute('title', 'Show the LLM debug panel for this chat');
        for (const gone of ['Show portraits', 'Hide portraits', 'Emoji picker (click an emoji to copy it)', 'Edit messages', 'Export chat']) {
            await expect(menu.locator('button[title="' + gone + '"]'), gone + ' should not be in the session menu').toHaveCount(0);
        }

        // Clear history: decline.
        await menu.locator('button[title="Clear history"]').click();
        const dialog = page.locator('[role="dialog"]');
        await expect(dialog).toContainText('Clear all messages in', { timeout: 5000 });
        await dialog.locator('.am7-dialog-btn', { hasText: 'Cancel' }).click();
        await expect(dialog).toHaveCount(0, { timeout: 5000 });
        await page.waitForTimeout(500);
        expect(clearPosts, 'declined confirm must not POST /rest/chat/clear').toEqual([]);

        // LLM Debug: opens the conversation panel on its LLM Debug tab.
        menu = await openOverflow(page);
        await menu.locator('[data-testid="chat-llm-debug"]').click();
        const panel = chatSidePanel(page);
        await expect(panel).toBeVisible({ timeout: 5000 });
        await expect(panel.locator('[data-testid="chat-panel-tab-debug"]')).toHaveAttribute('aria-selected', 'true');
        const drawer = panel.locator('[data-testid="chat-llm-debug-drawer"]');
        await expect(drawer).toBeVisible({ timeout: 5000 });
        await expect(drawer.locator('[data-session-field="name"]')).toContainText(session.name);
        // Loaded state: either the idle line (worded "None for this chat. …" since LLMDebugPanel 934bbaf1,
        // formerly "No server activity for this chat") or a request table with an ID column.
        await expect(drawer).toContainText(/None for this chat\. Calls not tied to a chat session|ID/, { timeout: 15000 });
        expect(activeGets.length, 'drawer polled /rest/chat/llm/active').toBeGreaterThan(0);
        expect(activeGets[0]).toBe(200);
        await expect(drawer.locator('button[title="Show thoughts"]')).toBeVisible();
        await expect(drawer.locator('button[title="Show MCP context in chat"]')).toBeVisible();
        await drawer.locator('button[title="Show thoughts"]').click();
        await expect(drawer.locator('button[title="Hide thoughts"]')).toBeVisible();
        await panel.locator('button[title="Close panel"]').click();
        await expect(drawer).toHaveCount(0);
        await expect(panel).toHaveCount(0);

        // The App Panel now shows this chat as the last active one.
        await page.evaluate(() => { window.location.hash = '#!/app'; });
        const last = page.locator('[data-last-chat]');
        await expect(last, 'App Panel "Last active chat" section').toBeVisible({ timeout: 15000 });
        await expect(last.locator('[data-session-field="name"]')).toContainText(session.name);
    });
});
