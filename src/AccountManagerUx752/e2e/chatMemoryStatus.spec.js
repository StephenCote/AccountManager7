/**
 * Memory extraction status + Customize (2026-12-24), against the live stack as a dedicated non-admin user
 * (ensureSharedTestUser with its own name — Customize creates a personal ~/Chat "Open Chat", which quick chat
 * then prefers, so running it as the shared user would change what every other chat spec gets).
 *
 *  - A quick chat on the shared library "Open Chat" (no characters) shows a red status badge on the Memories
 *    tab and names the blocker (NO_CHARACTER_PAIR) with a Customize action — matching GET /rest/memory/status.
 *  - Customize creates the system default character (Basi Lisk, a basilisk) + a user character and a personal
 *    Open Chat carrying both, and moves the session onto it. Verified on the SERVER: the session's context
 *    config, its characters, and the status report (no pair / cadence blockers).
 *
 * No LLM call is needed for any assertion here.
 */
import { test, expect, request as pwRequest } from '@playwright/test';
import { ensureSharedTestUser, deleteObject } from './helpers/api.js';
import { login } from './helpers/auth.js';
import { openChatPanelTab } from './helpers/nav.js';

const BASE_URL = process.env.PLAYWRIGHT_BASE_URL || 'https://localhost:8899';
const REST = BASE_URL + '/AccountManagerService7/rest';
const USER = 'e2eMemoryCustomize';
function b64(s) { return Buffer.from(s).toString('base64'); }

let creds;
let api;
const sessions = [];

async function json(resp, what) {
    expect(resp.ok(), what + ' HTTP ' + resp.status()).toBe(true);
    return resp.json();
}

/// The user's own ~/Chat "Open Chat", if any (GET /chat/library/chat resolves ~/Chat before the library).
async function personalOpenChat() {
    let r = await api.get(REST + '/chat/library/chat/' + encodeURIComponent('Open Chat'));
    if (!r.ok()) return null;
    let c = await r.json();
    return (c && c.groupPath && !String(c.groupPath).includes('/Library')) ? c : null;
}

async function status(cfgOid) {
    return json(await api.get(REST + '/memory/status/' + cfgOid), 'memory status');
}

function codes(report) {
    return (report.issues || []).map(i => i.code);
}

test.describe('Chat memory status + Customize', () => {
    test.describe.configure({ mode: 'serial' });

    test.beforeAll(async () => {
        creds = await ensureSharedTestUser(null, { name: USER });
        api = await pwRequest.newContext({ baseURL: BASE_URL, ignoreHTTPSErrors: true });
        let r = await api.post(REST + '/login', { data: { schema: 'auth.credential', organizationPath: '/Development',
            name: creds.testUserName, credential: b64(creds.testPassword), type: 'hashed_password' } });
        expect(r.ok() || r.status() === 204, 'API login').toBe(true);
        /// Start from "no personal Open Chat" so the session lands on the shared library config.
        let mine = await personalOpenChat();
        if (mine) await deleteObject(api, 'olio.llm.chatConfig', mine.objectId);
        expect(await personalOpenChat(), 'no personal Open Chat before the test').toBeNull();
    });

    test.afterAll(async () => {
        for (let s of sessions) await deleteObject(api, 'olio.llm.chatRequest', s).catch(function () {});
        /// Leave the user without a personal Open Chat so the next run exercises Customize again. The two
        /// characters stay in ~/Characters; customize reuses them by name.
        let mine = await personalOpenChat().catch(() => null);
        if (mine) await deleteObject(api, 'olio.llm.chatConfig', mine.objectId).catch(function () {});
        await api.get(REST + '/logout').catch(function () {});
        await api.dispose();
    });

    test('library Open Chat shows the missing-pair blocker; Customize gives the session a basilisk/user pair', async ({ page }) => {
        test.setTimeout(180000);
        let stamp = Date.now();
        let text = 'MemStatus-' + stamp + ' hello';

        await login(page, { user: creds.testUserName, password: creds.testPassword });
        await page.goto('/#!/main');
        let box = page.locator('[data-testid="quick-chat"] input[name="quickchat"]');
        await expect(box).toBeVisible({ timeout: 30000 });
        await box.fill(text);
        await box.press('Enter');
        await page.waitForURL(/#!\/chat/, { timeout: 30000 });
        await expect(page.locator('[data-chat-role="user"]').filter({ hasText: text })).toBeVisible({ timeout: 30000 });
        let rows = await json(await api.post(REST + '/model/search', { data: {
            schema: 'io.query', type: 'olio.llm.chatRequest', cache: false, request: ['id', 'objectId', 'name'],
            fields: [{ name: 'name', comparator: 'like', value: text.substring(0, 20) + '%' }]
        } }), 'session search');
        expect(rows.results && rows.results.length, 'session created').toBe(1);
        let sid = rows.results[0].objectId;
        sessions.push(sid);

        /// Server: the session is on the shared library config, which has no characters.
        let ctx = await json(await api.get(REST + '/chat/context/' + sid), 'context');
        let libOid = ctx.chatConfig.objectId;
        let before = await status(libOid);
        console.log('[memstatus] library config status=' + before.status + ' issues=' + codes(before).join(','));
        expect(before.libraryConfig).toBe(true);
        expect(codes(before)).toContain('NO_CHARACTER_PAIR');
        expect(before.canCustomize).toBe(true);
        expect(before.status).toBe('error');

        /// UI mirrors the server report: red badge, the blocker named, Customize offered.
        let panel = await openChatPanelTab(page, 'memories');
        let badge = panel.locator('[data-testid="memory-status-badge"]');
        await expect(badge).toBeVisible({ timeout: 15000 });
        await expect(badge).toHaveAttribute('data-status', 'error');
        for (let code of codes(before)) {
            await expect(panel.locator('[data-testid="memory-issue-' + code + '"]'), 'issue ' + code + ' shown').toBeVisible();
        }
        let customize = panel.locator('[data-testid="memory-fix-customize"]');
        await expect(customize).toBeVisible();
        /// Library gaps are an admin repair (Admin -> Chat library): this non-admin user gets a pointer, not the button.
        if (codes(before).includes('CADENCE_ZERO') || codes(before).includes('NO_CHAT_OPTIONS')) {
            await expect(panel.locator('[data-testid="memory-fix-repair-admin"]').first()).toBeVisible();
            await expect(panel.locator('[data-testid="memory-fix-repair"]')).toHaveCount(0);
        }

        await customize.click();

        /// Server: the user now has a personal Open Chat with both characters, and the session uses it.
        await expect.poll(async () => {
            let c = await json(await api.get(REST + '/chat/context/' + sid), 'context');
            return c.chatConfig && c.chatConfig.objectId !== libOid ? c.chatConfig.objectId : null;
        }, { timeout: 30000, message: 'session moved onto the personal config' }).not.toBeNull();
        let after = await json(await api.get(REST + '/chat/context/' + sid), 'context after');
        let mine = await personalOpenChat();
        expect(mine, 'personal ~/Chat Open Chat created').not.toBeNull();
        expect(after.chatConfig.objectId).toBe(mine.objectId);
        expect(after.systemCharacter && after.systemCharacter.objectId, 'system character set').toBeTruthy();
        expect(after.userCharacter && after.userCharacter.objectId, 'user character set').toBeTruthy();

        let sys = await json(await api.get(REST + '/model/olio.charPerson/' + after.systemCharacter.objectId + '/full'), 'system char');
        expect(sys.firstName).toBe('Basi');
        expect(sys.lastName).toBe('Lisk');
        expect(String(sys.gender).toLowerCase()).toBe('female');
        expect(sys.age).toBe(25);
        expect(sys.raceLabel).toBe('basilisk');
        /// Template default statistics (charPerson.systemDefault.json), not zeros.
        expect(sys.statistics, 'statistics on /full').toBeTruthy();
        expect(sys.statistics.intelligence).toBe(18);
        expect(sys.statistics.agility).toBe(16);
        expect(sys.statistics.charisma).toBe(18);
        expect((sys.race || []).map(r => String(r).toUpperCase())).toContain('O');

        let fixed = await status(mine.objectId);
        console.log('[memstatus] personal config status=' + fixed.status + ' issues=' + codes(fixed).join(','));
        expect(codes(fixed)).not.toContain('NO_CHARACTER_PAIR');
        expect(codes(fixed)).not.toContain('CADENCE_ZERO');
        expect(codes(fixed)).not.toContain('EXTRACT_DISABLED');
        expect(fixed.canCustomize).toBe(false);
        expect(fixed.settings.memoryExtractionEvery).toBeGreaterThan(0);

        /// UI: the blocker is gone and the pair's memory view is shown.
        await expect(panel.locator('[data-testid="memory-issue-NO_CHARACTER_PAIR"]')).toHaveCount(0, { timeout: 20000 });
        await expect(panel.locator('[data-testid="memory-fix-customize"]')).toHaveCount(0);
        await expect(panel.getByPlaceholder('Search memories...')).toBeVisible({ timeout: 20000 });
        if (fixed.status === 'ok') await expect(badge).toHaveCount(0);
        else await expect(badge).toHaveAttribute('data-status', fixed.status);

        /// Characters tab shows the basilisk as the assistant character.
        let chars = await openChatPanelTab(page, 'characters');
        await expect(chars.locator('[data-testid="chat-panel-characters"]')).toContainText('Basi', { timeout: 15000 });
        await expect(chars.locator('[data-testid="chat-char-customize"]')).toHaveCount(0);
    });
});
