import { test, expect } from './helpers/fixtures.js';
import { login, screenshot } from './helpers/auth.js';
import { ensureSharedTestUser } from './helpers/api.js';

test.describe('Games features', () => {
    let testInfo = {};

    test.beforeAll(async ({ request }) => {
        testInfo = await ensureSharedTestUser(request);
    });

    test.beforeEach(async ({ page }) => {
        await login(page, { user: testInfo.testUserName, password: testInfo.testPassword });
    });

    // --- Games menu ---

    test('games menu shows available games', async ({ page }) => {
        await page.goto('/#!/game');
        await page.waitForFunction(() => window.location.hash.match(/\/game$/), { timeout: 10000 });
        let heading = page.locator('text=Mini Games');
        await expect(heading).toBeVisible({ timeout: 10000 });
        // Verify game buttons are present
        await expect(page.locator('text=Tetris')).toBeVisible();
        await expect(page.locator('text=Word Battle')).toBeVisible();
        await screenshot(page, 'games-menu');
    });

    // --- Tetris ---

    test('tetris loads and shows start button', async ({ page }) => {
        await page.goto('/#!/game/tetris');
        await page.waitForFunction(() => window.location.hash.includes('/game/tetris'), { timeout: 10000 });
        // Tetris scorecard has a start button
        let startBtn = page.locator('button >> span.material-symbols-outlined:has-text("start")');
        await expect(startBtn).toBeVisible({ timeout: 10000 });
        await screenshot(page, 'tetris-loaded');
    });

    test('tetris game grid renders', async ({ page }) => {
        await page.goto('/#!/game/tetris');
        await page.waitForFunction(() => window.location.hash.includes('/game/tetris'), { timeout: 10000 });
        // Grid should render as a flex container with cube divs (browser normalizes inline styles with spaces)
        let grid = page.locator('div[style*="display: flex"][style*="flex-wrap: wrap"], div[style*="display:flex"][style*="flex-wrap:wrap"]').first();
        await expect(grid).toBeVisible({ timeout: 10000 });
        await screenshot(page, 'tetris-grid');
    });

    // --- Word Game ---

    test('word game loads and shows start button', async ({ page }) => {
        await page.goto('/#!/game/wordGame');
        await page.waitForURL(/.*#!\/game\/wordGame/, { timeout: 10000 });
        // Word Battle shows start screen with "Word Battle" heading and Start Game button
        let heading = page.locator('text=Word Battle');
        await expect(heading).toBeVisible({ timeout: 10000 });
        let startBtn = page.locator('button:has-text("Start Game")');
        await expect(startBtn).toBeVisible({ timeout: 10000 });
        await screenshot(page, 'wordgame-loaded');
    });

    // --- Tetris interaction ---

    test('tetris active piece appears in grid after clicking start', async ({ page }) => {
        await page.goto('/#!/game/tetris');
        await page.waitForFunction(() => window.location.hash.includes('/game/tetris'), { timeout: 10000 });
        let startBtn = page.locator('button >> span.material-symbols-outlined:has-text("start")');
        await expect(startBtn).toBeVisible({ timeout: 10000 });
        await startBtn.click();
        // After start, an active piece appears in the main grid (width: 250px = 10 cols * 25px).
        // Active cells have shadow-lg; the preview div (100px wide) is separate.
        // Checking direct children of the main grid div ensures we find piece cells, not preview cells.
        let activePieceCell = page.locator('div[style*="width: 250px"] > div[class*="shadow-lg"]').first();
        await expect(activePieceCell).toBeVisible({ timeout: 5000 });
        await screenshot(page, 'tetris-active-piece');
    });

    // --- Word Game interaction ---

    test('word game board renders with player panels after start', async ({ page }) => {
        await page.goto('/#!/game/wordGame');
        await page.waitForFunction(() => window.location.hash.includes('/game/wordGame'), { timeout: 10000 });
        let startBtn = page.locator('button:has-text("Start Game")');
        await expect(startBtn).toBeVisible({ timeout: 10000 });
        await startBtn.click();
        // After start, prepareWords() fetches from backend — may take time under load
        await expect(page.locator('h3:has-text("Player 1")')).toBeVisible({ timeout: 20000 });
        await expect(page.locator('h3:has-text("Player 2")')).toBeVisible({ timeout: 5000 });
        await screenshot(page, 'wordgame-board');
    });

    // Word Battle's AI used to read `page.components.chat` / `page.components.llmConnector`, slots nothing in Ux752
    // registers, so every game toasted "AI features unavailable — playing without AI" without ever calling the server.
    // Config rule (LLMConnector.ensureDedicatedConfig): use the dedicated "wordBattle.chat" config as-is if it exists,
    // else clone Open Chat into ~/Chat under that name. This test removes the shared user's copy, starts a game and
    // checks the config was cloned from Open Chat; behind E2E_LLM_LIVE it sends the game's session a phrase through the
    // live LLM; then it edits the config's model and starts again to check the edit is kept (no template re-sync).
    test('word game wires its AI session on start (no "playing without AI")', async ({ page }) => {
        test.setTimeout(240000);
        const api = (method, path, body) => page.evaluate(async ({ method, path, body }) => {
            let r = await fetch('/AccountManagerService7/rest' + path, {
                method, credentials: 'include', headers: { 'Content-Type': 'application/json' },
                body: body ? JSON.stringify(body) : undefined
            });
            let t = await r.text();
            let j = null; try { j = JSON.parse(t); } catch (e) { /* not json */ }
            return { status: r.status, json: j };
        }, { method, path, body });
        const startGame = async () => {
            await page.goto('/#!/game/wordGame');
            await page.waitForURL(/.*#!\/game\/wordGame/, { timeout: 10000 });
            // Word Battle keeps its game state in module scope, so returning to the route in the same page RESUMES the
            // paused game (no Start button). Reload for a genuinely new game, which is what this test needs.
            await page.reload();
            await page.locator('button:has-text("Start Game")').click({ timeout: 30000 });
            await expect(page.locator('h3:has-text("Player 1")')).toBeVisible({ timeout: 60000 });
            await expect(page.locator('text=playing without AI')).toHaveCount(0);
        };
        // Leaving the game route runs wordGame.onremove, which deletes its sessions.
        const leaveGame = async () => { await page.goto('/#!/main'); await page.waitForTimeout(1500); };

        await page.goto('/#!/main');
        let prior = await api('GET', '/chat/library/chat/wordBattle.chat');
        if (prior.status === 200 && prior.json?.objectId) {
            expect(prior.json.groupPath || '', 'a library-level wordBattle.chat would be used instead of a clone').toMatch(/\/home\/.*\/Chat$/);
            expect((await api('DELETE', '/model/olio.llm.chatConfig/' + prior.json.objectId)).status).toBe(200);
            console.log('[wordgame] removed the existing ~/Chat/wordBattle.chat to exercise the clone path');
        }
        let openChat = await api('GET', '/chat/library/chat/' + encodeURIComponent('Open Chat'));
        expect(openChat.status, 'Open Chat template must resolve').toBe(200);

        let session = null;
        page.on('response', async (resp) => {
            let u = resp.url();
            let body = resp.request().postData() || '';
            if (resp.request().method() !== 'POST' || !resp.ok() || !body.includes('"WordBattle Chat"')) return;
            try {
                let j = await resp.json();
                // New session: /rest/chat/new returns it. Existing session: getChatRequest's search finds it by name,
                // but its projection (session, sessionType, chatConfig, promptConfig, objectId) has no `name`.
                if (u.includes('/rest/chat/new')) session = j;
                else if (u.includes('/rest/model/search') && body.includes('olio.llm.chatRequest') && j?.results?.length) session = j.results[0];
            } catch (e) { /* not json */ }
        });
        await startGame();
        await expect.poll(() => session && session.objectId, { timeout: 15000 }).toBeTruthy();

        // Read the session back from the server: dedicated config + the game's prompt.
        let full = (await api('GET', '/model/olio.llm.chatRequest/' + session.objectId + '/full')).json;
        console.log('[wordgame] session ' + session.objectId + ' chatConfig=' + full?.chatConfig?.name + ' promptConfig=' + full?.promptConfig?.name);
        expect(full?.chatConfig?.name).toBe('wordBattle.chat');
        expect(full?.promptConfig?.name).toBe('WordBattlePhraseCoherence.prompt');

        // The config was created in ~/Chat by cloning Open Chat (no hard-coded model).
        let cfg = (await api('GET', '/model/olio.llm.chatConfig/' + full.chatConfig.objectId + '/full')).json;
        console.log('[wordgame] wordBattle.chat groupPath=' + cfg?.groupPath + ' model=' + cfg?.model + ' (Open Chat model=' + openChat.json?.model + ')');
        expect(cfg?.groupPath || '').toMatch(/\/Chat$/);
        expect(cfg?.model).toBe(openChat.json?.model);
        expect(cfg?.model).not.toBe('herm-local');

        try {
            if (process.env.E2E_LLM_LIVE) {
                let reply = await page.evaluate(async (s) => {
            // uid: ChatService rejects a chat without one (LLMConnector.chat sets session.uid = page.uid()).
            let body = Object.assign({}, s, { message: 'blessed whistle', uid: crypto.randomUUID() });
            let r = await fetch('/AccountManagerService7/rest/chat/text', {
                method: 'POST', credentials: 'include', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body)
            });
            if (!r.ok) return { status: r.status };
            let j = await r.json();
            let msgs = (j && j.messages) || [];
            return { content: msgs.length ? msgs[msgs.length - 1].content : null };
        }, full);
                console.log('[wordgame] LLM reply: ' + JSON.stringify(reply).substring(0, 200));
                expect(reply.status).toBeUndefined();
                expect((reply.content || '').trim().length).toBeGreaterThan(0);
            } else {
                console.log('[wordgame] E2E_LLM_LIVE not set — I DID NOT send a phrase through the LLM');
            }

            // A user edit to the dedicated config must survive the next game (the old ensureConfig path re-synced
            // model/serviceType/connection from Open Chat on every start).
            await leaveGame();
            let patched = await api('PATCH', '/model', { schema: 'olio.llm.chatConfig', id: cfg.id, objectId: cfg.objectId, model: 'user-picked-model' });
            expect(patched.status).toBe(200);
            session = null;
            await startGame();
            await expect.poll(() => session && session.objectId, { timeout: 15000 }).toBeTruthy();
            let full2 = (await api('GET', '/model/olio.llm.chatRequest/' + session.objectId + '/full')).json;
            let cfg2 = (await api('GET', '/model/olio.llm.chatConfig/' + cfg.objectId + '/full')).json;
            console.log('[wordgame] after edit: session chatConfig=' + full2?.chatConfig?.objectId + ' model=' + cfg2?.model);
            expect(full2?.chatConfig?.objectId, 'same dedicated config reused, not a new clone').toBe(cfg.objectId);
            expect(cfg2?.model, 'the user-edited model was kept').toBe('user-picked-model');
        } finally {
            await leaveGame();
            await api('DELETE', '/model/olio.llm.chatConfig/' + cfg.objectId);
        }
    });

    // --- Card Game ---

    test('card game loads and shows deck list', async ({ page }) => {
        await page.goto('/#!/cardGame');
        await page.waitForFunction(() => window.location.hash.includes('/cardGame'), { timeout: 10000 });
        // CardGameApp starts on deckList screen — shows "Card Game" in header
        let heading = page.locator('text=Card Game');
        await expect(heading).toBeVisible({ timeout: 15000 });
        await screenshot(page, 'cardgame-loaded');
    });

    test('card game shows builder or deck list content after loading', async ({ page }) => {
        await page.goto('/#!/cardGame');
        await page.waitForFunction(() => window.location.hash.includes('/cardGame'), { timeout: 10000 });
        await expect(page.locator('text=Card Game')).toBeVisible({ timeout: 15000 });
        // After backend call completes: with no saved decks → builder step tabs appear;
        // with saved decks → deck list with "New Deck" button appears.
        let builderTab = page.locator('span:has-text("1. Theme")');
        let deckListBtn = page.locator('button:has-text("New Deck"), .cg2-deck-grid');
        await expect(builderTab.or(deckListBtn).first()).toBeVisible({ timeout: 15000 });
        await screenshot(page, 'cardgame-content');
    });

    // --- No uncaught JS errors across all game routes ---

    test('no uncaught JS errors during game route loads', async ({ page }) => {
        let errors = [];
        page.on('pageerror', err => errors.push(err.message));

        const routes = [
            { url: '/#!/game',          hash: '/game' },
            { url: '/#!/game/tetris',   hash: '/game/tetris' },
            { url: '/#!/game/wordGame', hash: '/game/wordGame' },
            { url: '/#!/cardGame',      hash: '/cardGame' },
        ];
        for (let { url, hash } of routes) {
            await page.goto(url);
            await page.waitForFunction((h) => window.location.hash.includes(h), hash, { timeout: 10000 });
            await page.waitForTimeout(2500); // let lazy chunks and async init settle
        }

        expect(errors, 'Uncaught JS errors:\n' + errors.join('\n')).toHaveLength(0);
        await screenshot(page, 'games-no-js-errors');
    });
});
