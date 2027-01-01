/**
 * Chat Workflows list (ChatWorkflowDesign §8), as the SHARED TEST USER (never admin), no LLM:
 *   - the Library folder lists the shipped workflows (/Library/Workflows, seeded by /chat/library/init);
 *   - a library workflow opens read-only in the editor (no Save; "Copy to my workflows" instead);
 *   - Copy from the library lands in ~/Chat/Workflows and is listed there;
 *   - Delete removes it (list and REST).
 *   - a stale save (someone saved after the editor loaded) is refused 409; the editor offers Reload, which shows their
 *     save, and the next save lands (optimistic graphVersion check, ChatWorkflowDesign §10.1).
 * Requires the chat library to be initialized (an administrator runs /chat/library/init; the deploy step does).
 */
import { test, expect, request as pwRequest } from '@playwright/test';
import { login } from './helpers/auth.js';
import { ensureSharedTestUser, ensureAdminRoleTestUser } from './helpers/api.js';

const BASE_URL = process.env.PLAYWRIGHT_BASE_URL || 'https://localhost:8899';
const REST = BASE_URL + '/AccountManagerService7/rest';
const b64 = (s) => Buffer.from(s).toString('base64');

test.describe('Chat Workflows list — library, copy, delete', () => {
    test.describe.configure({ timeout: 120000 });
    let creds;

    test.beforeAll(async ({ request }) => {
        creds = await ensureSharedTestUser(request);
    });

    test('copy a library workflow, see it under My workflows, delete it', async ({ page }) => {
        page.on('pageerror', (e) => console.log('[pageerror] ' + e.message));
        await login(page, { user: creds.testUserName, password: creds.testPassword });
        await page.goto('/#!/chat/workflows');
        await expect(page.locator('[data-testid="wf-list"]')).toBeVisible({ timeout: 20000 });

        await page.locator('[data-testid="wf-folder"][data-path="/Library/Workflows"]').click();
        const libRows = page.locator('[data-testid="wf-row"]');
        await expect(page.locator('[data-testid="wf-row"][data-name="standard"]'), 'library workflows are listed (is the chat library initialized?)').toBeVisible({ timeout: 20000 });
        const libNames = await libRows.evaluateAll((rows) => rows.map((r) => r.getAttribute('data-name')));
        console.log('[wfList] library: ' + libNames.join(', '));
        expect(libNames).toEqual(expect.arrayContaining(['standard', 'generalChat', 'rpg', 'behavioral', 'coding', 'analysis']));
        await expect(page.locator('[data-testid="wf-row"][data-name="standard"] [data-testid="wf-delete"]'), 'no delete on library rows').toHaveCount(0);

        // The stored library rows (not the shipped JSON: seeding is create-only, so an org seeded before W2 keeps the
        // pre-W2 graphs, ChatWorkflowDesign §10.1 #51) are what the view and a copy must reflect.
        const oidOf = async (name) => (await page.locator('[data-testid="wf-row"][data-name="' + name + '"] [data-testid="wf-open"]').getAttribute('href')).split('/chat/workflow/')[1];
        const stdOid = await oidOf('standard');
        const rpgOid = await oidOf('rpg');
        const rctx = await pwRequest.newContext({ baseURL: BASE_URL, ignoreHTTPSErrors: true });
        await rctx.post(REST + '/login', { data: { schema: 'auth.credential', organizationPath: '/Development',
            name: creds.testUserName, credential: b64(creds.testPassword), type: 'hashed_password' } });
        const libStd = await (await rctx.get(REST + '/model/olio.llm.workflow/' + stdOid + '/full')).json();
        const libRpg = await (await rctx.get(REST + '/model/olio.llm.workflow/' + rpgOid + '/full')).json();
        await rctx.dispose();
        console.log('[wfList] library standard steps=' + libStd.steps.length + ' rpg memory=' + libRpg.steps.filter((s) => /^memory\.(episode|extract)$/.test(s.stepType)).map((s) => s.stepType).join(','));

        // Library workflow opens read-only.
        await page.locator('[data-testid="wf-row"][data-name="standard"] [data-testid="wf-open"]').click();
        await expect(page.locator('[data-testid="wf-readonly"]')).toBeVisible({ timeout: 20000 });
        await expect(page.locator('[data-testid="wf-save"]')).toHaveCount(0);
        await expect(page.locator('[data-testid="wf-node"]')).toHaveCount(libStd.steps.length);
        // Every node is fitted into the canvas on open (not clipped under the palette or side panel).
        const canvas = await page.locator('[data-testid="wf-canvas"]').boundingBox();
        for (const nb of await page.locator('[data-testid="wf-node"]').evaluateAll(els => els.map(e => { const r = e.getBoundingClientRect(); return { l: r.left, r: r.right, t: r.top, b: r.bottom }; }))) {
            expect(nb.l).toBeGreaterThanOrEqual(canvas.x - 1);
            expect(nb.r).toBeLessThanOrEqual(canvas.x + canvas.width + 1);
            expect(nb.t).toBeGreaterThanOrEqual(canvas.y - 1);
            expect(nb.b).toBeLessThanOrEqual(canvas.y + canvas.height + 1);
        }
        await page.screenshot({ path: 'e2e/screenshots/chatWorkflow-standard-readonly.png' });
        await page.locator('[data-testid="wf-back"]').click();

        // Copy from the library.
        const copyName = 'e2e-libcopy-' + Date.now().toString(36);
        await page.locator('[data-testid="wf-folder"][data-path="/Library/Workflows"]').click();
        await page.locator('[data-testid="wf-row"][data-name="rpg"] [data-testid="wf-copy"]').click();
        await page.locator('[data-testid="wf-name-input"]').fill(copyName);
        await page.locator('[data-testid="wf-name-confirm"]').click();
        const row = page.locator('[data-testid="wf-row"][data-name="' + copyName + '"]');
        await expect(row, 'copy listed under My workflows').toBeVisible({ timeout: 20000 });
        await expect(page.locator('[data-testid="wf-folder"][data-path="~/Chat/Workflows"]')).toHaveClass(/font-medium/);

        // The copy carries the library rpg's memory step and params. Since W2 the shipped rpg records episodes
        // (memory.episode every 6, its memory types); a library seeded before W2 still stores memory.extract every 5
        // (seeding is create-only, ChatWorkflowDesign §10.1 #51), and the copy must match whichever it is. The retired
        // memoryExtractionMaxPerSegment is dropped either way only at run time, so it is checked on the shipped shape.
        const href = await row.locator('[data-testid="wf-open"]').getAttribute('href');
        const oid = href.split('/chat/workflow/')[1];
        const ctx = await pwRequest.newContext({ baseURL: BASE_URL, ignoreHTTPSErrors: true });
        try {
            await ctx.post(REST + '/login', { data: { schema: 'auth.credential', organizationPath: '/Development',
                name: creds.testUserName, credential: b64(creds.testPassword), type: 'hashed_password' } });
            const full = await (await ctx.get(REST + '/model/olio.llm.workflow/' + oid + '/full')).json();
            const libFull = libRpg;
            const mem = (wf) => wf.steps.filter((s) => s.stepType === 'memory.episode' || s.stepType === 'memory.extract');
            const ex = mem(full);
            expect(ex.length, 'copy has exactly one memory step').toBe(1);
            const p = JSON.parse(ex[0].params || '{}');
            console.log('[wfList] copy memory step=' + ex[0].stepType + ' params=' + JSON.stringify(p) + ' groupPath=' + full.groupPath
                + ' library=' + (libFull ? mem(libFull).map((s) => s.stepType).join(',') : 'n/a'));
            expect(String(full.groupPath)).toMatch(/\/Chat\/Workflows$/);
            if (libFull) {
                const lp = mem(libFull)[0];
                expect(ex[0].stepType, 'copy keeps the library memory step').toBe(lp.stepType);
                expect(p, 'copy keeps the library params').toEqual(JSON.parse(lp.params || '{}'));
            }
            if (ex[0].stepType === 'memory.episode') {
                expect(p.memoryEpisodeEvery).toBe(6);
                expect(p).not.toHaveProperty('memoryExtractionMaxPerSegment');
            } else {
                expect(p.memoryExtractionEvery).toBe(5);
            }

            // Delete through the UI.
            await row.locator('[data-testid="wf-delete"]').click();
            await page.getByRole('dialog').getByRole('button', { name: 'Delete' }).click();
            await expect(row).toHaveCount(0, { timeout: 20000 });
            const gone = await ctx.get(REST + '/model/olio.llm.workflow/' + oid);
            console.log('[wfList] after delete GET HTTP ' + gone.status());
            expect(gone.status() === 404 || (await gone.text()) === '').toBe(true);
            await ctx.get(REST + '/logout').catch(() => {});
        } finally {
            await ctx.dispose();
        }
    });

    test('a stale save is refused (409) and the editor offers to reload', async ({ page }) => {
        page.on('pageerror', (e) => console.log('[pageerror] ' + e.message));
        const ctx = await pwRequest.newContext({ baseURL: BASE_URL, ignoreHTTPSErrors: true });
        let oid = null;
        try {
            await ctx.post(REST + '/login', { data: { schema: 'auth.credential', organizationPath: '/Development',
                name: creds.testUserName, credential: b64(creds.testPassword), type: 'hashed_password' } });
            const name = 'e2e-stale-' + Date.now().toString(36);
            const created = await ctx.post(REST + '/chat/workflow/create', { data: { name } });
            expect(created.status(), await created.text()).toBe(200);
            oid = (await created.json()).objectId;

            await login(page, { user: creds.testUserName, password: creds.testPassword });
            await page.goto('/#!/chat/workflow/' + oid);
            const desc = page.locator('[data-testid="wf-props"] textarea');
            await expect(desc).toBeVisible({ timeout: 20000 });
            await expect(page.locator('[data-testid="wf-readonly"]'), 'own workflow is editable (server says canUpdate)').toHaveCount(0);

            // Someone else saves after the editor loaded version 1.
            const full = await (await ctx.get(REST + '/model/olio.llm.workflow/' + oid + '/full')).json();
            const concurrent = 'concurrent ' + Date.now();
            const put = await ctx.put(REST + '/chat/workflow/' + oid, { data: { schema: 'olio.llm.workflow', name: full.name,
                description: concurrent, steps: full.steps, edges: full.edges, graphVersion: full.graphVersion || 1 } });
            const putBody = await put.json();
            console.log('[wfStale] concurrent PUT HTTP ' + put.status() + ' ' + JSON.stringify(putBody));
            expect(putBody.graphVersion).toBe(2);

            // This editor saves its own edit from version 1: refused, reload prompt.
            await desc.fill('my stale edit');
            await page.locator('[data-testid="wf-save"]').click();
            const dlg = page.getByRole('dialog');
            await expect(dlg.getByText('Workflow changed')).toBeVisible({ timeout: 20000 });
            console.log('[wfStale] dialog: ' + (await dlg.innerText()).replace(/\s+/g, ' '));
            await expect(dlg).toContainText('Reload');
            await page.screenshot({ path: 'e2e/screenshots/chatWorkflow-stale-save.png' });
            await dlg.getByRole('button', { name: 'Reload' }).click();
            await expect(desc, 'reload shows the concurrent save').toHaveValue(concurrent, { timeout: 20000 });

            let now = await (await ctx.get(REST + '/model/olio.llm.workflow/' + oid + '/full')).json();
            expect(now.description, 'the stale save changed nothing').toBe(concurrent);
            expect(now.graphVersion).toBe(2);

            // After the reload the editor is on version 2 and its save lands.
            await desc.fill('after reload');
            await page.locator('[data-testid="wf-save"]').click();
            await expect(page.getByText('Saved (version 3)')).toBeVisible({ timeout: 20000 });
            now = await (await ctx.get(REST + '/model/olio.llm.workflow/' + oid + '/full')).json();
            console.log('[wfStale] after reload save: graphVersion=' + now.graphVersion + ' description=' + now.description);
            expect(now.graphVersion).toBe(3);
            expect(now.description).toBe('after reload');
        } finally {
            if (oid) await ctx.delete(REST + '/model/olio.llm.workflow/' + oid).catch(() => {});
            await ctx.get(REST + '/logout').catch(() => {});
            await ctx.dispose();
        }
    });
    /// "Load library workflows" on the Library folder (POST /rest/chat/library/init, create-only). A plain user is refused
    /// with the server's administrator-only sentence and the library is unchanged; an AccountAdministrators member of the
    /// organization (e2etest_featadmin, never admin) loads it with no error and the shipped workflows are listed.
    test('Load library workflows: refused for a plain user, works for an administrator', async ({ page, request }) => {
        page.on('pageerror', (e) => console.log('[pageerror] ' + e.message));
        await login(page, { user: creds.testUserName, password: creds.testPassword });
        await page.goto('/#!/chat/workflows');
        await expect(page.locator('[data-testid="wf-list"]')).toBeVisible({ timeout: 20000 });
        await expect(page.locator('[data-testid="wf-lib-init"]'), 'no load button outside the Library folder').toHaveCount(0);
        await page.locator('[data-testid="wf-folder"][data-path="/Library/Workflows"]').click();
        await expect(page.locator('[data-testid="wf-lib-init"]')).toBeVisible({ timeout: 20000 });
        const before = await page.locator('[data-testid="wf-row"]').count();
        await page.locator('[data-testid="wf-lib-init"]').click();
        const err = page.locator('[data-testid="wf-lib-init-error"]');
        await expect(err, 'a plain user is refused').toBeVisible({ timeout: 20000 });
        console.log('[wfLibInit] plain user: ' + (await err.textContent()));
        await expect(err).toContainText(/administrator/i);
        await expect(page.locator('[data-testid="wf-row"]')).toHaveCount(before);

        const adm = await ensureAdminRoleTestUser(request);
        expect(adm.roleAssigned, 'e2etest_featadmin holds AccountAdministrators').toBe(true);
        await page.context().clearCookies();
        await login(page, { user: adm.testUserName, password: adm.testPassword });
        await page.goto('/#!/chat/workflows');
        await expect(page.locator('[data-testid="wf-list"]')).toBeVisible({ timeout: 20000 });
        await page.locator('[data-testid="wf-folder"][data-path="/Library/Workflows"]').click();
        const initResp = page.waitForResponse((r) => r.url().includes('/rest/chat/library/init') && r.request().method() === 'POST', { timeout: 120000 });
        await page.locator('[data-testid="wf-lib-init"]').click();
        const resp = await initResp;
        console.log('[wfLibInit] administrator: HTTP ' + resp.status() + ' ' + (await resp.text()));
        expect(resp.status()).toBe(200);
        await expect(page.locator('[data-testid="wf-lib-init"]')).toBeEnabled({ timeout: 60000 });
        await expect(page.locator('[data-testid="wf-lib-init-error"]')).toHaveCount(0);
        await expect(page.locator('[data-testid="wf-row"][data-name="standard"]')).toBeVisible({ timeout: 20000 });
        const names = await page.locator('[data-testid="wf-row"]').evaluateAll((rows) => rows.map((r) => r.getAttribute('data-name')));
        console.log('[wfLibInit] library after load: ' + names.join(', '));
        expect(names).toEqual(expect.arrayContaining(['standard', 'generalChat', 'rpg', 'behavioral', 'coding', 'analysis']));
    });
});
