/**
 * Explorer tree "add" (components/tree.js inlineType/inlineAdd) must offer the group type, as Ux7 did. The Ux752 port
 * replaced Ux7's legacy entityType dialog (name + type from forms.group) with a name-only input, so every group made
 * there was created as type UNKNOWN, and /media then 404s for files in it (MediaUtil looks the folder up as DATA).
 * Live stack, shared test user (NEVER admin).
 */
import { test, expect } from './helpers/fixtures.js';
import { login, openAppTool } from './helpers/auth.js';
import { ensureSharedTestUser } from './helpers/api.js';
import { request as pwRequest } from '@playwright/test';

const BASE_URL = process.env.PLAYWRIGHT_BASE_URL || 'https://localhost:8899';
const REST = BASE_URL + '/AccountManagerService7/rest';
function b64(s) { return Buffer.from(s).toString('base64'); }

test('Explorer new group dialog has the type field and creates a DATA group', async ({ page }) => {
    let shared = await ensureSharedTestUser(null);
    let api = await pwRequest.newContext({ baseURL: BASE_URL, ignoreHTTPSErrors: true });
    await api.post(REST + '/login', { data: { schema: 'auth.credential', organizationPath: '/Development',
        name: shared.testUserName, credential: b64(shared.testPassword), type: 'hashed_password' } });
    let name = 'ExplorerGrp-' + Date.now();
    let created = null;
    try {
        await login(page, { user: shared.testUserName, password: shared.testPassword });
        await openAppTool(page, '/explorer');
        let tree = page.locator('div[style*="width:250px"], div[style*="width: 250px"]').first();
        await expect(tree).toBeVisible({ timeout: 15000 });
        // Select the user's home node so the new group lands somewhere known.
        let home = tree.locator('span.text-sm', { hasText: new RegExp('^' + shared.testUserName + '$') }).first();
        await expect(home).toBeVisible({ timeout: 15000 });
        await home.click();
        await tree.locator('button:has(span:text-is("add"))').first().click();

        let dlg = page.locator('[role="dialog"]').filter({ hasText: 'New auth.group' }).last();
        await expect(dlg).toBeVisible({ timeout: 10000 });
        let nameInput = dlg.locator('input[name="name"]');
        let typeSelect = dlg.locator('select[name="type"]');
        await expect(nameInput, 'name field').toBeVisible({ timeout: 10000 });
        await expect(typeSelect, 'type field restored').toBeVisible();
        let options = await typeSelect.locator('option').allTextContents();
        console.log('[explorer-new-group] type options: ' + options.join(', '));

        await nameInput.fill(name);
        let dataOpt = options.find(o => o.trim().toLowerCase() === 'data');
        expect(dataOpt, 'DATA is offered').toBeTruthy();
        await typeSelect.selectOption({ label: dataOpt });
        await dlg.locator('button', { hasText: /^\s*(check\s*)?Ok\s*$/ }).click();

        // The server record has the chosen type.
        await expect.poll(async () => {
            let r = await api.post(REST + '/model/search', { data: { schema: 'io.query', type: 'auth.group', cache: false,
                request: ['id', 'objectId', 'name', 'type', 'path', 'parentId'], fields: [{ name: 'name', comparator: 'equals', value: name }] } });
            let body = r.ok() ? await r.json() : null;
            created = body && body.results && body.results[0];
            return created ? String(created.type).toUpperCase() : null;
        }, { timeout: 15000, message: 'created group type' }).toBe('DATA');
        console.log('[explorer-new-group] created ' + JSON.stringify(created));
        let homeGrp = await (await api.get(REST + '/path/find/auth.group/data/B64-' + b64('/home/' + shared.testUserName).replace(/=/g, '%3D'))).json().catch(() => null);
        console.log('[explorer-new-group] home group ' + (homeGrp && homeGrp.id) + ' ' + (homeGrp && homeGrp.path));
        expect(created.parentId, 'created under the selected (home) node').toBe(homeGrp.id);
    } finally {
        if (created && created.objectId) await api.delete(REST + '/model/auth.group/' + created.objectId).catch(() => {});
        await api.get(REST + '/logout').catch(() => {});
        await api.dispose();
    }
});
