/**
 * App Panel (#!/app) — the per-user panel that absorbed the flyout's Explorer / Passkeys /
 * Access Requests / Breadcrumb Bar entries and the chat toolbar's LLM Debug button
 * (src/views/appPanel.js, src/components/asideMenu.js, src/chat/LLMDebugPanel.js, src/features/chat.js).
 *
 * Proves, in a real browser as the shared (non-admin) user against the live stack:
 *   - the flyout offers "App Panel" and no longer lists Explorer / Passkeys / Access Requests /
 *     Breadcrumb Bar; clicking it lands on #!/app and closes the drawer;
 *   - the panel shows Explorer, Passkeys and Access Requests cards, and each card routes to its tool;
 *   - the LLM Debug card really calls GET /rest/chat/llm/active (200) as a plain user and renders
 *     either the idle text or the request table;
 *   - the Breadcrumb Bar switch hides and re-shows nav.breadcrumb-bar;
 *   - the chat toolbar offers Fullscreen from its overflow and never mounts the server-wide LLM Debug panel.
 * Passkeys / Access Requests are feature-gated; the suite asserts the org config enables them rather
 * than mutating the organization's feature set.
 *
 * Run (Docker stack — MUST use 127.0.0.1, localhost resolves to unmapped IPv6 ::1):
 *   PLAYWRIGHT_BASE_URL=https://127.0.0.1:9443 npx playwright test e2e/appPanel.spec.js --workers=1 --project=chromium
 */
import { test, expect } from '@playwright/test';
import { apiLogin, ensureSharedTestUser, getOrgFeatures } from './helpers/api.js';

let shared = null;
let orgFeatures = [];

async function restLogin(ctx) {
    const resp = await apiLogin(ctx, { user: shared.testUserName, password: shared.testPassword });
    expect(resp.ok() || resp.status() === 204, 'shared user login failed: ' + resp.status()).toBe(true);
}

async function loginAsSharedUser(page) {
    await restLogin(page.request);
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

async function openDrawer(page) {
    const menuToggle = page.locator('div.menuToggle button').first();
    await expect(menuToggle, 'drawer toggle not visible').toBeVisible({ timeout: 10000 });
    await menuToggle.click();
    const aside = page.locator('aside.transition');
    await expect(aside).toHaveClass(/transition-full/, { timeout: 5000 });
    return aside;
}

function asideButton(page, aside, label) {
    return aside.locator('button', { has: page.locator('span:not([class])', { hasText: new RegExp('^' + label + '$') }) });
}

async function gotoAppPanel(page) {
    await page.evaluate(() => { window.location.hash = '#!/app'; });
    await expect(page.locator('[data-tool="/explorer"]'), 'App Panel did not render').toBeVisible({ timeout: 15000 });
}

test.describe('App Panel — flyout entry, tool cards, LLM Debug, breadcrumb switch', () => {
    test.describe.configure({ timeout: 120000 });

    test.beforeAll(async ({ request }) => {
        shared = await ensureSharedTestUser(request);
        const feats = await getOrgFeatures(request, { userName: shared.testUserName, password: shared.testPassword });
        expect(feats.status, 'GET /rest/config/features failed').toBe(200);
        orgFeatures = feats.features || [];
        expect(orgFeatures, 'Passkeys card is feature-gated on webauthn; the org config must enable it for this test to mean anything').toContain('webauthn');
        expect(orgFeatures, 'Access Requests card is feature-gated on accessRequests; the org config must enable it').toContain('accessRequests');
    });

    test('flyout offers App Panel (not Explorer/Passkeys/Access Requests/Breadcrumb Bar) and routes to #!/app', async ({ page }) => {
        const pageErrors = [];
        page.on('pageerror', (e) => pageErrors.push(String(e && e.message || e)));
        await loginAsSharedUser(page);

        const aside = await openDrawer(page);
        await expect(asideButton(page, aside, 'App Panel'), 'no "App Panel" button in the aside').toHaveCount(1);
        await expect(asideButton(page, aside, 'Explorer'), 'Explorer must have moved off the flyout').toHaveCount(0);
        await expect(asideButton(page, aside, 'Passkeys'), 'Passkeys must have moved off the flyout').toHaveCount(0);
        await expect(asideButton(page, aside, 'Access Requests'), 'Access Requests must have moved off the flyout').toHaveCount(0);
        await expect(asideButton(page, aside, 'Breadcrumb Bar'), 'Breadcrumb Bar toggle must have moved off the flyout').toHaveCount(0);
        await expect(aside.locator('h4', { hasText: /^App$/ })).toHaveCount(1);
        await expect(aside.locator('h4', { hasText: /^(Display|Browse)$/ })).toHaveCount(0);

        await asideButton(page, aside, 'App Panel').click();
        await page.waitForFunction(() => window.location.hash === '#!/app', { timeout: 15000 });
        await expect(aside, 'drawer should close after navigating').toHaveClass(/transition-0/, { timeout: 5000 });

        const main = page.locator('[role="main"]');
        await expect(main.locator('h2', { hasText: 'App Panel' })).toBeVisible({ timeout: 15000 });
        await expect(main.locator('[data-tool="/explorer"]')).toBeVisible();
        await expect(main.locator('[data-tool="/webauthn"]')).toContainText('Passkeys');
        await expect(main.locator('[data-tool="/webauthn"]')).toContainText('WebAuthn/FIDO2 passwordless authentication');
        await expect(main.locator('[data-tool="/accessRequests"]')).toContainText('Access Requests');
        await expect(main.locator('[data-tool="/accessRequests"]')).toContainText('Self-service access request and approval workflow');
        await expect(main.locator('[data-toggle="breadcrumb"]')).toBeVisible();
        await expect(main.locator('[data-llm-debug]')).toBeVisible();
        expect(pageErrors, 'uncaught page errors: ' + pageErrors.join(' | ')).toEqual([]);
    });

    test('tool cards route to Explorer, Passkeys and Access Requests', async ({ page }) => {
        await loginAsSharedUser(page);

        await gotoAppPanel(page);
        await page.locator('[data-tool="/explorer"]').click();
        await page.waitForFunction(() => window.location.hash === '#!/explorer', { timeout: 15000 });
        await expect(page.locator('[role="main"]'), 'Explorer view did not render').toBeVisible({ timeout: 15000 });

        await gotoAppPanel(page);
        await page.locator('[data-tool="/webauthn"]').click();
        await page.waitForFunction(() => window.location.hash === '#!/webauthn', { timeout: 15000 });
        await expect(page.locator('[role="main"]')).toContainText(/Passkey/i, { timeout: 20000 });

        await gotoAppPanel(page);
        await page.locator('[data-tool="/accessRequests"]').click();
        await page.waitForFunction(() => window.location.hash === '#!/accessRequests', { timeout: 15000 });
        await expect(page.locator('[role="main"]')).toContainText(/Access Request/i, { timeout: 20000 });
    });

    test('LLM Debug card polls GET /rest/chat/llm/active as a plain user and renders the status', async ({ page }) => {
        await loginAsSharedUser(page);

        const statusResp = page.waitForResponse(
            (r) => /\/rest\/chat\/llm\/active$/.test(r.url()) && r.request().method() === 'GET',
            { timeout: 20000 }
        );
        await gotoAppPanel(page);
        const resp = await statusResp;
        expect(resp.status(), 'GET /rest/chat/llm/active must succeed for the shared (non-admin) user').toBe(200);
        const body = await resp.json();
        expect(body).toHaveProperty('llmRequests');
        expect(body).toHaveProperty('activeLLMCalls');
        expect(body).toHaveProperty('summarizations');

        const dbg = page.locator('[data-llm-debug]');
        await expect(dbg.locator('button[title="Abort all"]')).toBeVisible();
        const idle = !body.llmRequests.length && !body.activeLLMCalls.length && !body.summarizations.length && !body.bufferModeStreams;
        if (idle) {
            await expect(dbg).toContainText('No active requests', { timeout: 10000 });
        } else {
            await expect(dbg).toContainText(/LLM Requests \(\d+\)|Active Calls \(\d+\)|Summarizations \(\d+\)|Buffer-mode streams: \d+/, { timeout: 10000 });
        }
        await expect(dbg).not.toContainText('LLM status unavailable');

        // Poller keeps going while the panel is open (2s cadence).
        await page.waitForResponse(
            (r) => /\/rest\/chat\/llm\/active$/.test(r.url()) && r.request().method() === 'GET',
            { timeout: 10000 }
        );
    });

    test('tiles fill the section width (more than 2 per row) and Diagnostics is not clipped at the bottom', async ({ page }) => {
        await page.setViewportSize({ width: 1440, height: 800 });
        await loginAsSharedUser(page);
        await gotoAppPanel(page);
        await expect(page.locator('[data-tool]').first()).toBeVisible({ timeout: 10000 });

        // Per section: distinct tile row tops / lefts. A section with >= 3 tiles must use more than 2 columns.
        let layout = await page.evaluate(() => [...document.querySelectorAll('[data-app-panel] [data-group]')].map((g) => {
            let kids = [...g.children].map((c) => c.getBoundingClientRect());
            return { group: g.getAttribute('data-group'), tiles: kids.length, cols: new Set(kids.map((r) => Math.round(r.left))).size,
                width: Math.round(g.getBoundingClientRect().width) };
        }));
        console.log('[app-panel] ' + JSON.stringify(layout));
        let multi = layout.filter((s) => s.tiles >= 3);
        expect(multi.length, 'at least one section has 3+ tiles to lay out').toBeGreaterThan(0);
        for (let s of multi) expect(s.cols, s.group + ': tiles should fill the row, not stop at 2 columns').toBe(Math.min(s.tiles, Math.floor((s.width + 12) / (256 + 12))));
        for (let s of layout) expect(s.cols, s.group).toBeGreaterThan(0);

        // Scroll the page's scroll container to the bottom: the Diagnostics card must end inside the visible area,
        // with breathing room below it.
        let gap = await page.evaluate(() => {
            let root = document.querySelector('[data-app-panel]');
            let sc = root.parentElement;
            while (sc && !(/(auto|scroll)/.test(getComputedStyle(sc).overflowY) && sc.scrollHeight > sc.clientHeight)) sc = sc.parentElement;
            if (sc) sc.scrollTop = sc.scrollHeight; else window.scrollTo(0, document.body.scrollHeight);
            let card = document.querySelector('[data-server-activity]').closest('div[class*="rounded"]') || document.querySelector('[data-server-activity]').parentElement;
            let visibleBottom = sc ? sc.getBoundingClientRect().bottom : window.innerHeight;
            return Math.round(visibleBottom - card.getBoundingClientRect().bottom);
        });
        console.log('[app-panel] space below Diagnostics card when scrolled to the bottom: ' + gap + 'px');
        expect(gap, 'Diagnostics card must be fully visible with room below it').toBeGreaterThanOrEqual(32);
    });

    test('Breadcrumb Bar switch hides and re-shows nav.breadcrumb-bar', async ({ page }) => {
        await loginAsSharedUser(page);
        await gotoAppPanel(page);

        const bar = page.locator('nav.breadcrumb-bar');
        const toggle = page.locator('[data-toggle="breadcrumb"]');
        await expect(bar, 'breadcrumb bar should be visible by default on #!/app').toBeVisible({ timeout: 10000 });
        await expect(toggle).toHaveClass(/active/);

        await toggle.click();
        await expect(bar).toHaveCount(0, { timeout: 5000 });
        await expect(toggle).not.toHaveClass(/active/);

        // The choice persists across a refresh (localStorage "am7.breadcrumb"); it used to reset to visible.
        await page.reload();
        await expect(toggle, 'App Panel re-rendered after reload').toBeVisible({ timeout: 15000 });
        await expect(toggle, 'hidden state survives a refresh').not.toHaveClass(/active/);
        await expect(bar).toHaveCount(0);
        expect(await page.evaluate(() => localStorage.getItem('am7.breadcrumb'))).toBe('off');

        await toggle.click();
        await expect(bar).toBeVisible({ timeout: 5000 });
        await expect(toggle).toHaveClass(/active/);

        await page.reload();
        await expect(toggle).toBeVisible({ timeout: 15000 });
        await expect(toggle, 'shown state survives a refresh').toHaveClass(/active/);
        await expect(bar).toBeVisible({ timeout: 10000 });
    });

    test('chat toolbar: Fullscreen lives in the overflow, no server-wide LLM Debug panel on the chat page', async ({ page }) => {
        test.skip(!orgFeatures.includes('chat'), 'chat feature is not enabled for this org');
        await loginAsSharedUser(page);
        await page.evaluate(() => { window.location.hash = '#!/chat'; });
        const overflow = page.locator('button[title="More chat actions"]');
        await expect(overflow, 'chat toolbar did not render').toBeVisible({ timeout: 30000 });
        // Moved into the overflow: no visible toolbar Fullscreen / LLM Debug buttons.
        await expect(page.locator('[data-chat-toolbar="actions"] button[title="Fullscreen"]')).toHaveCount(0);
        await expect(page.locator('button[title="LLM Debug"]')).toHaveCount(0);
        // A user without a chat library gets the setup wizard overlay; dismiss it (it is not under test).
        const wizard = page.locator('text=Chat Library Setup');
        if (await wizard.isVisible({ timeout: 3000 }).catch(() => false)) {
            await page.locator('div.fixed.inset-0 button:has-text("Cancel")').first().click();
            await expect(wizard).toHaveCount(0, { timeout: 5000 });
        }
        await overflow.click();
        const fullscreen = page.locator('.context-menu button[title="Fullscreen"], .context-menu button[title="Exit fullscreen"]');
        await expect(fullscreen.first(), 'overflow did not offer Fullscreen').toBeVisible({ timeout: 5000 });
        await page.keyboard.press('Escape');
        // The server-wide monitor stays on the App Panel; the chat only gets the per-chat drawer.
        await expect(page.locator('[data-llm-debug]')).toHaveCount(0);
    });
});
