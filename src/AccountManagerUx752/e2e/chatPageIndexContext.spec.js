/**
 * Chat Context panel — per-attachment PageIndex indicator + Build (2026-12-24), against the live stack as a
 * dedicated non-admin user (ensureSharedTestUser with its own name; never admin).
 *
 * Attaching a document only embeds (and summarizes) it; a PageIndex is a separate LLM-built tree, used for a
 * turn only when the chat config's usePageIndex is on. The row must say which of those holds and offer Build.
 *  - A note attached through the panel's own attach menu shows "no PageIndex" (server count 0).
 *  - Build (confirm) runs the real background build job; the server count becomes > 0 and the row turns to
 *    "built" — "used" or "unused" according to the session config's usePageIndex, which is read from the server.
 *
 * Calls the stack's embedding service and, depending on the note's structure, the LLM — run with --workers=1.
 */
import { test, expect, request as pwRequest } from '@playwright/test';
import { ensureSharedTestUser, ensurePath, deleteObject, requireServices } from './helpers/api.js';
import { login } from './helpers/auth.js';
import { openChatPanelTab } from './helpers/nav.js';

const BASE_URL = process.env.PLAYWRIGHT_BASE_URL || 'https://localhost:8899';
const REST = BASE_URL + '/AccountManagerService7/rest';
const USER = 'e2ePageIndexCtx';
function b64(s) { return Buffer.from(s).toString('base64'); }

let creds;
let api;
const created = { notes: [], sessions: [] };

async function json(resp, what) {
    expect(resp.ok(), what + ' HTTP ' + resp.status()).toBe(true);
    return resp.json();
}

test.describe('Chat Context panel — PageIndex', () => {
    test.describe.configure({ mode: 'serial' });

    test.beforeAll(async () => {
        creds = await ensureSharedTestUser(null, { name: USER });
        api = await pwRequest.newContext({ baseURL: BASE_URL, ignoreHTTPSErrors: true });
        let r = await api.post(REST + '/login', { data: { schema: 'auth.credential', organizationPath: '/Development',
            name: creds.testUserName, credential: b64(creds.testPassword), type: 'hashed_password' } });
        expect(r.ok() || r.status() === 204, 'API login').toBe(true);
    });

    test.afterAll(async () => {
        for (let s of created.sessions) await deleteObject(api, 'olio.llm.chatRequest', s).catch(function () {});
        for (let n of created.notes) {
            await api.delete(REST + '/pageIndex/data.note/' + n).catch(function () {});
            await deleteObject(api, 'data.note', n).catch(function () {});
        }
        await api.get(REST + '/logout').catch(function () {});
        await api.dispose();
    });

    test('an attached note shows no PageIndex, Build creates one, and the row reflects the config flag', async ({ page }) => {
        await requireServices(test, ['llm', 'embedding']);
        test.setTimeout(600000);
        let stamp = Date.now();
        let ndir = await ensurePath(api, 'auth.group', 'data', '~/Notes');
        let noteName = '000 PI ctx ' + stamp;
        let text = [
            '# Lighthouse keeping', '',
            '## The lamp', 'The lamp is trimmed at dusk. Paraffin is stored in the oil house, away from the tower.', '',
            '## The log', 'Every ship sighted is written in the log with the hour, the heading and the weather.', '',
            '## Storms', 'In a storm the keeper stays in the lantern room and winds the clockwork every two hours.'
        ].join('\n');
        let note = await json(await api.post(REST + '/model', { data: {
            schema: 'data.note', groupId: ndir.id, groupPath: ndir.path, name: noteName, text: text
        } }), 'note create');
        created.notes.push(note.objectId);
        expect(await json(await api.get(REST + '/pageIndex/count/data.note/' + note.objectId), 'count before')).toBe(0);

        let chatText = 'PIctx-' + stamp + ' hello';
        await login(page, { user: creds.testUserName, password: creds.testPassword });
        await page.goto('/#!/main');
        let box = page.locator('[data-testid="quick-chat"] input[name="quickchat"]');
        await expect(box).toBeVisible({ timeout: 30000 });
        await box.fill(chatText);
        await box.press('Enter');
        await page.waitForURL(/#!\/chat/, { timeout: 30000 });
        await expect(page.locator('[data-chat-role="user"]').filter({ hasText: chatText })).toBeVisible({ timeout: 30000 });
        let rows = await json(await api.post(REST + '/model/search', { data: {
            schema: 'io.query', type: 'olio.llm.chatRequest', cache: false, request: ['id', 'objectId', 'name'],
            fields: [{ name: 'name', comparator: 'like', value: chatText.substring(0, 18) + '%' }]
        } }), 'session search');
        expect(rows.results && rows.results.length, 'session created').toBe(1);
        let sid = rows.results[0].objectId;
        created.sessions.push(sid);

        /// The session config's usePageIndex, from the server — decides "used" vs "unused".
        let ctx = await json(await api.get(REST + '/chat/context/' + sid), 'context');
        let cfg = await json(await api.get(REST + '/model/olio.llm.chatConfig/' + ctx.chatConfig.objectId + '/full'), 'chatConfig');
        let usePI = cfg.usePageIndex === true;
        console.log('[pictx] config "' + cfg.name + '" usePageIndex=' + usePI);

        /// Attach the note through the panel's own attach menu + picker.
        let panel = await openChatPanelTab(page, 'context');
        await panel.locator('[data-testid="context-attach"]').click();
        await panel.locator('[data-testid="context-attach-data.note"]').click();
        let modal = page.locator('div.fixed.inset-0').filter({ has: page.locator('h3') }).last();
        await expect(modal).toBeVisible({ timeout: 15000 });
        let row = modal.locator('tr.tabular-row').filter({ hasText: noteName }).first();
        await expect(row, 'note listed in the picker').toBeVisible({ timeout: 20000 });
        await row.click();
        await modal.locator('button:has(span:text("check"))').click();
        await expect(modal).not.toBeVisible({ timeout: 5000 });

        let pi = panel.locator('[data-testid="ctx-pageindex-' + note.objectId + '"]');
        await expect(pi, 'PageIndex control on the attached note').toBeVisible({ timeout: 30000 });
        await expect(pi).toHaveAttribute('data-pageindex', 'none', { timeout: 15000 });

        await pi.click();
        let dialog = page.locator('.am7-dialog');
        await expect(dialog).toBeVisible({ timeout: 10000 });
        if (!usePI) await expect(dialog).toContainText('Use PageIndex');
        await dialog.locator('button', { hasText: 'Build' }).click();

        await expect.poll(async () => json(await api.get(REST + '/pageIndex/count/data.note/' + note.objectId), 'count'),
            { timeout: 540000, intervals: [3000], message: 'server-side PageIndex built' }).toBeGreaterThan(0);
        let n = await json(await api.get(REST + '/pageIndex/count/data.note/' + note.objectId), 'count after');
        console.log('[pictx] PageIndex nodes=' + n);
        await expect(pi).toHaveAttribute('data-pageindex', usePI ? 'used' : 'unused', { timeout: 30000 });
        await expect(pi).toHaveAttribute('title', new RegExp(n + ' nodes'));
    });
});
