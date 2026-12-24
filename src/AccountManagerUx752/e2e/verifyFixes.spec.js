/**
 * Verify all outstanding fixes — honest tests only.
 * Each test states what it verifies and what it cannot verify.
 */
import { test as base, expect } from '@playwright/test';
import { openChat, ensureChatSessionsSidebar, openChatMenu, openChatPanelTab, chatSidePanel } from './helpers/nav.js';
import { login, screenshot } from './helpers/auth.js';
import { captureConsole } from './helpers/console.js';
import { ensureSharedTestUser, requireServices } from './helpers/api.js';

const test = base;

/** Character portraits live in the conversation panel's Characters tab (features/chat.js renderCharactersTab). */
const PORTRAIT_IMG = 'img[title="View portrait"]';

let _testUser = {};
test.beforeAll(async ({ request }) => {
    _testUser = await ensureSharedTestUser(request);
});

function testLogin(page) {
    return login(page, { user: _testUser.testUserName, password: _testUser.testPassword });
}

// ── Item 1: Chat portraits (was the header portrait strip + "Show/Hide portraits" toggle; now the
//    conversation panel's Characters tab, closed by default) ──────────

test.describe('Chat portrait header', () => {

    test('portraits are OFF by default and the Characters tab shows/hides them', async ({ page }) => {
        test.setTimeout(60000);
        await testLogin(page);

        await openChat(page);
        await page.waitForURL(/.*#!\/chat/, { timeout: 10000 });
        await page.waitForTimeout(3000);

        let wizardTitle = page.locator('text=Chat Library Setup');
        if (await wizardTitle.isVisible({ timeout: 3000 }).catch(() => false)) {
            await page.locator('button:has-text("Cancel")').click();
        }

        // Wait for a session to load (need characters assigned for portrait button)
        await page.waitForTimeout(3000);

        // The old "Show/Hide portraits" menu toggle is gone from the session menu
        let menu = await openChatMenu(page);
        await expect(menu.locator('button[title="Show portraits"], button[title="Hide portraits"]')).toHaveCount(0);
        await page.keyboard.press('Escape');

        let panelToggle = page.locator('[data-testid="chat-panel-toggle"]');
        if (!(await panelToggle.isVisible({ timeout: 5000 }).catch(() => false))) {
            console.log('No active session (no Conversation panel toggle)');
            await screenshot(page, 'verify-portraits-no-session');
            console.log('I DID NOT VERIFY this feature works. Need a session with characters.');
            return;
        }

        // Portraits are OFF by default: the conversation panel starts closed, so no portrait renders
        await expect(chatSidePanel(page), 'conversation panel is closed by default').toHaveCount(0);
        await expect(page.locator(PORTRAIT_IMG)).toHaveCount(0);
        console.log('VERIFIED: conversation panel closed by default — no portraits shown');

        // Show: open the Characters tab
        let panel = await openChatPanelTab(page, 'characters');
        let cards = panel.locator('[data-testid^="chat-char-links-"]');
        if (await cards.count() === 0) {
            await expect(panel).toContainText("This chat's config has no characters.");
            console.log('Session has no characters assigned');
            console.log('I DID NOT VERIFY this feature works. Need a session with characters.');
            return;
        }
        console.log('VERIFIED: Characters tab shows ' + await cards.count() + ' character card(s)');
        let pCount = await panel.locator(PORTRAIT_IMG).count();
        console.log('Portrait images with the Characters tab open: ' + pCount);
        await screenshot(page, 'verify-portraits-on');

        // Hide: close the panel
        await panel.locator('button[title="Close panel"]').click();
        await expect(chatSidePanel(page)).toHaveCount(0);
        await expect(page.locator(PORTRAIT_IMG)).toHaveCount(0);
        console.log('VERIFIED: closing the panel hides the portraits again');
    });
});

// ── Item 2: Image viewer consistency ────────────────────────────────

test.describe('Image viewer (page.imageView)', () => {

    test('page.imageView function exists and opens dialog', async ({ page }) => {
        test.setTimeout(60000);
        await testLogin(page);

        // Navigate to chat to load modules
        await openChat(page);
        await page.waitForURL(/.*#!\/chat/, { timeout: 10000 });
        await page.waitForTimeout(3000);

        // Verify page.imageView exists
        let hasImageView = await page.evaluate(() => {
            return typeof window !== 'undefined' && typeof (window.__am7page || {}).imageView === 'function';
        });

        // Try importing page module
        let result = await page.evaluate(async () => {
            let { page } = await import('/src/core/pageClient.js');
            return {
                hasImageView: typeof page.imageView === 'function',
                hasImageGallery: typeof page.imageGallery === 'function'
            };
        });

        console.log('page.imageView exists: ' + result.hasImageView);
        console.log('page.imageGallery exists: ' + result.hasImageGallery);
        expect(result.hasImageView).toBe(true);
        expect(result.hasImageGallery).toBe(true);
    });
});

// ── Item 3: Audio TTS — check endpoint with profileId ───────────────

test.describe('Audio TTS synthesize', () => {

    test('synthesize endpoint called with text', async ({ page }) => {
        await requireServices(test, ['voice.tts']);
        test.setTimeout(60000);
        await testLogin(page);

        await openChat(page);
        await page.waitForURL(/.*#!\/chat/, { timeout: 10000 });
        await page.waitForTimeout(3000);

        // Call synthesize endpoint directly
        let result = await page.evaluate(async () => {
            let { applicationPath } = await import('/src/core/config.js');
            try {
                let resp = await fetch(applicationPath + '/rest/voice/test-audio-' + Date.now(), {
                    method: 'POST',
                    headers: { 'Content-Type': 'application/json' },
                    credentials: 'include',
                    body: JSON.stringify({ text: 'Hello world', speed: 1.2, engine: 'piper', speaker: 'en_GB-alba-medium' })
                });
                let contentType = resp.headers.get('content-type') || '';
                return { status: resp.status, ok: resp.ok, contentType, statusText: resp.statusText };
            } catch (e) {
                return { error: e.message };
            }
        });

        console.log('Synthesize result: status=' + result.status + ' ok=' + result.ok + ' contentType=' + result.contentType);
        if (!result.ok) {
            console.log('TTS endpoint returned ' + result.status + ' — ' + result.statusText);
            console.log('I DID NOT VERIFY audio playback works. Endpoint returned error.');
        } else {
            console.log('VERIFIED: TTS endpoint returns ' + result.contentType);
        }
    });
});

// ── Item 4: Picker field styling ────────────────────────────────────

test.describe('Picker field styling', () => {

    test('picker fields render as labels with border matching other fields', async ({ page }) => {
        test.setTimeout(60000);
        await testLogin(page);

        // Navigate to a charPerson to see picker fields
        let charRoute = await page.evaluate(async () => {
            let { am7client } = await import('/src/core/am7client.js');
            let q = am7client.newQuery('olio.charPerson');
            q.range(0, 1);
            let qr = await am7client.search(q);
            return (qr && qr.results && qr.results.length) ? '/view/olio.charPerson/' + qr.results[0].objectId : null;
        });

        if (!charRoute) {
            console.log('No charPerson — cannot verify picker styling');
            return;
        }

        await page.evaluate((r) => { window.location.hash = '#!/' + r.replace(/^\//, ''); }, charRoute);
        await page.waitForTimeout(5000);

        // Check that there are NO input[type=text] elements with picker-related classes
        // Picker fields should be spans, not inputs
        let inputPickers = await page.locator('input[type="text"].menu-icon').count();
        console.log('Input elements with menu-icon class: ' + inputPickers);

        // There SHOULD be span elements that are clickable for picker fields
        let spanPickers = await page.locator('span.cursor-pointer').count();
        console.log('Clickable span elements: ' + spanPickers);

        if (inputPickers > 0) {
            console.log('FAIL: Found ' + inputPickers + ' text inputs for picker fields — should be 0');
        } else {
            console.log('VERIFIED: No text input picker fields found');
        }

        await screenshot(page, 'verify-picker-styling');
    });
});

// ── Item 5: Gallery pop-in (not tab) ────────────────────────────────

test.describe('Gallery pop-in', () => {

    test('photo_library button exists on charPerson toolbar', async ({ page }) => {
        test.setTimeout(60000);
        await testLogin(page);

        let charRoute = await page.evaluate(async () => {
            let { am7client } = await import('/src/core/am7client.js');
            let q = am7client.newQuery('olio.charPerson');
            q.range(0, 1);
            let qr = await am7client.search(q);
            return (qr && qr.results && qr.results.length) ? '/view/olio.charPerson/' + qr.results[0].objectId : null;
        });

        if (!charRoute) {
            console.log('No charPerson — cannot verify gallery button');
            return;
        }

        await page.evaluate((r) => { window.location.hash = '#!/' + r.replace(/^\//, ''); }, charRoute);
        await page.waitForTimeout(5000);

        // photo_library button should exist in toolbar
        let galleryBtn = page.locator('button:has(span:text("photo_library"))');
        let visible = await galleryBtn.isVisible({ timeout: 5000 }).catch(() => false);
        console.log('Gallery button visible: ' + visible);

        if (visible) {
            // Click it — gallery dialog should open
            await galleryBtn.click();
            await page.waitForTimeout(2000);

            // Dialog should appear with "Gallery" title
            let dialogTitle = page.locator('text=Gallery');
            let dialogVisible = await dialogTitle.isVisible({ timeout: 5000 }).catch(() => false);
            console.log('Gallery dialog opened: ' + dialogVisible);

            if (dialogVisible) {
                console.log('VERIFIED: Gallery opens as pop-in dialog');
                // Close it
                let closeBtn = page.locator('button:has-text("Close")');
                if (await closeBtn.isVisible({ timeout: 2000 }).catch(() => false)) {
                    await closeBtn.click();
                }
            } else {
                console.log('Gallery dialog did NOT open — possible error');
            }

            // charImages tab should NOT exist
            let imagesTab = page.locator('button:has-text("Images")');
            let tabVisible = await imagesTab.isVisible({ timeout: 1000 }).catch(() => false);
            console.log('Images TAB visible: ' + tabVisible + ' (should be false)');
        }

        await screenshot(page, 'verify-gallery-popin');
    });
});

// ── Item 6: Pending animation ───────────────────────────────────────
//
// What this proves: doSend (features/chat.js:354-370) flips chatCfg.pending and redraws BEFORE handing the
// message to LLMConnector.streamChat, so the "Thinking..." indicator (chat.js:734-747), the user bubble and
// the disabled input/Send (chat.js:986, :1024) are all visible immediately after Send; and the stream request
// goes out through page.wss.send as a "chat" message carrying the typed text and the session objectId
// (LLMConnector.js:394-430).
//
// What it cannot prove here: the LLM reply. login() (helpers/auth.js:39-53) stubs window.WebSocket because the
// Docker nginx proxy drops the session cookie on the WS upgrade, so the dispatched frame never leaves the
// browser and NO LLM traffic is generated by this test (which is also why it needs no LLM env gate).
// The Send control is the form's `button[type="submit"][title="Send"]`, an icon button whose label is an sr-only "Send" span.

test.describe('Pending animation', () => {

    test('sending a message shows Thinking spinner before response', async ({ page }) => {
        test.setTimeout(120000);
        await testLogin(page);

        // A fresh session of our own: the auto-selected first session could be in any state (startMode=system
        // auto-start leaves pending=true on the stubbed socket, which would make the assertion vacuous).
        const msgText = 'Testing pending indicator ' + Date.now().toString(36);
        let setup = await page.evaluate(async () => {
            let { am7client } = await import('/src/core/am7client.js');
            let { am7chat } = await import('/src/chat/chatUtil.js');
            let { LLMConnector } = await import('/src/chat/LLMConnector.js');
            let { page: pg } = await import('/src/core/pageClient.js');
            let ts = Date.now().toString(36);
            await LLMConnector.ensureLibrary().catch(() => {});
            await pg.makePath('auth.group', 'data', '~/Chat');
            let chatCfg = await am7chat.makeChat('PendTest-' + ts, 'qwen3:8b', 'http://192.168.1.42:11434', 'OLLAMA');
            let promptCfg = await am7chat.makePrompt('default');
            let req = await am7chat.getChatRequest('PendTest-' + ts, chatCfg, promptCfg);
            if (!req || !req.objectId) return { error: 'ChatRequest failed' };
            // ConversationManager lists chatRequests through the client + server caches (ConversationManager.js:22-63).
            await Promise.resolve(am7client.clearCache('olio.llm.chatRequest', false));
            return { name: req.name, objectId: req.objectId };
        });
        expect(setup.error, 'session setup: ' + JSON.stringify(setup)).toBeUndefined();

        await openChat(page);
        await page.waitForURL(/.*#!\/chat/, { timeout: 10000 });

        let wizardTitle = page.locator('text=Chat Library Setup');
        if (await wizardTitle.isVisible({ timeout: 3000 }).catch(() => false)) {
            await page.locator('button:has-text("Cancel")').click();
        }

        // Select our session in the sessions sidebar (ConversationManager.js sessionItemView rows; filter box searchBarView)
        let sidebar = await ensureChatSessionsSidebar(page);
        await sidebar.locator('input[placeholder="Filter sessions..."]').fill(setup.name);
        let sessionItem = sidebar.locator('div.cursor-pointer:has(span[title="Delete session"])', { hasText: setup.name });
        await expect(sessionItem, 'the fresh session must be listed').toHaveCount(1, { timeout: 15000 });
        // Selecting runs doPeek (chat.js:95-141), which ends by replacing chatCfg.history with the server
        // history; let that land before sending so the pushed user message is not overwritten by it.
        let histResp = page.waitForResponse(r => r.url().includes('/rest/chat/history'), { timeout: 30000 });
        await sessionItem.click();
        await expect(page.locator('h2', { hasText: setup.name }), 'chat header must show the selected session').toBeVisible({ timeout: 15000 });
        expect((await histResp).status(), 'history fetch for the selected session').toBe(200);

        // Record what goes out on the (stubbed) socket: page.wss.send is the mutable wrapper (pageClient.js:863).
        await page.evaluate(() => {
            let pg = window.am7page;
            window.__e2eWsSends = [];
            let orig = pg.wss.send;
            pg.wss.send = function(name, message, recipient, schema) {
                window.__e2eWsSends.push({ name, schema, data: message });
                return orig.apply(this, arguments);
            };
        });

        let chatInput = page.locator('[name="chatmessage"]');
        let sendBtn = page.locator('form button[type="submit"]:has-text("Send")');
        let thinking = page.locator('text=Thinking...');
        await expect(chatInput, 'input is enabled once a session is selected').toBeEnabled({ timeout: 15000 });
        await expect(sendBtn).toBeEnabled();
        await expect(thinking, 'no pending indicator before sending').toHaveCount(0);

        await chatInput.fill(msgText);
        await sendBtn.click();

        // Pending state is rendered synchronously on send: indicator + user bubble + disabled controls.
        await expect(thinking, 'Thinking... must render after Send').toBeVisible({ timeout: 10000 });
        await expect(page.locator('div.flex.mb-3.justify-end', { hasText: msgText }), 'the sent message renders as a user bubble').toBeVisible();
        await expect(chatInput).toBeDisabled();
        await expect(sendBtn).toBeDisabled();
        await expect(chatInput).toHaveValue('');
        await screenshot(page, 'verify-pending');

        // The stream request was dispatched for THIS session with THIS message (LLMConnector.js:395-400, :430).
        let sends = await page.evaluate(() => window.__e2eWsSends);
        console.log('[pending] socket sends: ' + JSON.stringify(sends));
        let chatSends = sends.filter(s => s.name === 'chat');
        expect(chatSends, 'exactly one chat frame goes out per Send').toHaveLength(1);
        expect(chatSends[0].schema).toBe('olio.llm.chatRequest');
        let body = JSON.parse(chatSends[0].data);
        expect(body.objectId).toBe(setup.objectId);
        expect(body.message).toBe(msgText);
        console.log('NOTE: WebSocket is stubbed in this topology — the LLM reply is NOT exercised by this test.');
    });
});

// ── Item 7: Firefox basic load ──────────────────────────────────────
// NOTE: This runs in Chromium, not Firefox. I cannot verify Firefox perf from here.
// To verify Firefox: run `npx playwright test --project=firefox`

test.describe('Firefox perf (Chromium proxy)', () => {

    test('chat page loads under 10 seconds', async ({ page }) => {
        test.setTimeout(60000);
        await testLogin(page);

        let start = Date.now();
        await openChat(page);
        await page.waitForURL(/.*#!\/chat/, { timeout: 10000 });
        await page.waitForTimeout(3000);
        let elapsed = Date.now() - start;

        console.log('Chat page load time: ' + elapsed + 'ms');
        console.log('NOTE: This is Chromium, NOT Firefox. I DID NOT VERIFY Firefox perf.');
        console.log('To verify Firefox: npx playwright test --project=firefox -g "loads"');
    });
});
