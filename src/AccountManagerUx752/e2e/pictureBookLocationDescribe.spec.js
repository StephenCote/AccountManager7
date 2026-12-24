/**
 * PictureBook V3 §14 — "Describe visually" on a location, and the Background panel on a scene's Render tab,
 * against the live stack as the shared non-admin user.
 *
 *   default tier     — Edit › Scenes › {scene} › Render shows the Background panel BEFORE any render: the bound
 *                      location's name, the background text the plan resolved (the location description and the
 *                      scene setting), the "text only" notice (no approved render), and "Edit description" links
 *                      to the location's page in Edit › Locations. No LLM, no SD.
 *   PB_LLM_TESTS=1   — Edit › Locations › {location} › Edit › Describe visually: POST …/location/{id}/describe
 *                      through the live LLM fills the description field (nothing persisted: GET still returns
 *                      the stored text); Save PATCHes it and GET then returns exactly what the field showed.
 *
 * Run (Windows / Docker stack — 127.0.0.1, never localhost):
 *   PLAYWRIGHT_BASE_URL=https://127.0.0.1:9443 PB_LLM_TESTS=1 \
 *     npx playwright test e2e/pictureBookLocationDescribe.spec.js --workers=1 --project=chromium --retries=0
 */
import { test, expect, request as pwRequest } from '@playwright/test';
import { ensureSharedTestUser, ensureChatConfig, requireServices } from './helpers/api.js';
import { loginAsSharedUser } from './helpers/chapbook.js';

const REST = '/AccountManagerService7/rest';
const PB = REST + '/olio/picture-book';
const LLM_ENABLED = process.env.PB_LLM_TESTS === '1';
const TAG = '[pictureBookLocationDescribe]';

const LOC = { name: 'The Gilded Tankard', description: 'A tavern.', kind: 'interior' };
const SETTING = 'Inside the Gilded Tankard: ale-stained tables, a wide stone hearth, the fire low';

test.describe.configure({ mode: 'serial' });

let api;
let bookObjectId;
let bookSlug;
let locationObjectId;
let sceneObjectId;

async function expectStatus(resp, status, what) {
    const body = await resp.text();
    expect(resp.status(), what + ': expected ' + status + ' got ' + resp.status() + ' ' + body.slice(0, 400)).toBe(status);
    try { return JSON.parse(body); } catch (e) { return body; }
}

async function pickFromPicker(page, pickerTitle, rowName) {
    const picker = page.locator('.am7-picker-overlay');
    await expect(picker).toBeVisible({ timeout: 15000 });
    await expect(picker.locator('h3')).toHaveText(pickerTitle);
    const row = picker.locator('tr.tabular-row').filter({ hasText: rowName }).first();
    await expect(row, 'picker row "' + rowName + '" must be listed').toBeVisible({ timeout: 20000 });
    await row.click();
    const confirm = picker.locator('button:has(span:text("check"))');
    await expect(confirm).toBeVisible({ timeout: 5000 });
    await confirm.click();
    await expect(picker).not.toBeVisible({ timeout: 5000 });
}

async function storedDescription() {
    const r = await api.get(PB + '/' + bookObjectId + '/location/' + locationObjectId);
    const b = await expectStatus(r, 200, 'GET location');
    return b.description;
}

test.beforeAll(async ({ request }) => {
    test.setTimeout(5 * 60 * 1000);
    const baseURL = test.info().project.use.baseURL;
    const shared = await ensureSharedTestUser(request);
    api = await pwRequest.newContext({ baseURL, ignoreHTTPSErrors: true });
    await api.get(REST + '/logout');
    const login = await api.post(REST + '/login', {
        data: {
            schema: 'auth.credential', organizationPath: '/Development', name: shared.testUserName,
            credential: Buffer.from(shared.testPassword).toString('base64'), type: 'hashed_password'
        }
    });
    expect(login.ok() || login.status() === 204, 'shared-user login failed: ' + login.status()).toBe(true);

    bookSlug = 'pbdesc' + Date.now().toString(36);
    const cb = await expectStatus(await api.post(PB + '/chapter', { data: { slug: bookSlug, title: 'Describe ' + bookSlug }, timeout: 180000 }), 200, 'POST /chapter');
    bookObjectId = cb.bookObjectId;
    expect(bookObjectId, 'POST /chapter returned no bookObjectId').toBeTruthy();

    const sr = await expectStatus(await api.post(REST + '/model/search', {
        data: {
            schema: 'io.query', type: 'olio.pb.book',
            fields: [{ name: 'objectId', comparator: 'equals', value: bookObjectId }],
            request: ['id', 'objectId', 'groupId', 'groupPath'], recordCount: 1, cache: false
        }
    }), 200, 'olio.pb.book search');
    const book = sr.results[0];

    const loc = await expectStatus(await api.post(PB + '/' + bookObjectId + '/locations', { data: LOC }), 200, 'POST /locations');
    locationObjectId = loc.objectId;
    expect(locationObjectId, 'location objectId').toBeTruthy();

    const scene = await expectStatus(await api.post(REST + '/model', {
        data: {
            schema: 'olio.pb.scene', name: 'Scene ' + bookSlug + ' 1', groupId: book.groupId, groupPath: book.groupPath,
            book: { schema: 'olio.pb.book', id: book.id, objectId: bookObjectId }, sceneIndex: 1,
            title: 'The Taproom', setting: SETTING
        }
    }), 200, 'POST olio.pb.scene');
    sceneObjectId = scene.objectId;
    await expectStatus(await api.put(PB + '/' + bookObjectId + '/scene/' + sceneObjectId + '/location', { data: { locationObjectId } }), 200, 'PUT scene location');
    // A described style: Render is refused ("Set the book style first") without one.
    await expectStatus(await api.put(PB + '/' + bookObjectId + '/style', { data: { qualityPreset: 'DRAFT', description: 'Ink and watercolour, muted palette' } }), 200, 'PUT style');
    console.log(TAG + ' book=' + bookObjectId + ' location=' + locationObjectId + ' scene=' + sceneObjectId);
});

test.afterAll(async () => {
    if (!api) return;
    try {
        if (bookObjectId) {
            const r = await api.delete(PB + '/' + bookObjectId + '/reset', { timeout: 120000 });
            console.log(TAG + ' reset -> ' + r.status());
        }
    } finally { await api.dispose(); }
});

test('Render tab shows the Background panel before the first render', async ({ page }) => {
    test.setTimeout(3 * 60 * 1000);
    await loginAsSharedUser(page);
    const planned = page.waitForResponse(r => r.url().includes('/scene/' + sceneObjectId + '/plan') && r.request().method() === 'POST', { timeout: 60000 });
    await page.goto('/#!/picture-book/' + bookObjectId + '/edit/scenes/' + sceneObjectId + '?tab=render', { timeout: 30000 });
    expect((await planned).status(), 'the panel plans the scene').toBe(200);

    const panel = page.getByTestId('pb-render-background');
    await expect(panel).toBeVisible({ timeout: 30000 });
    await expect(panel.getByTestId('pb-render-bg-location')).toHaveText(LOC.name, { timeout: 30000 });
    const text = await panel.getByTestId('pb-render-bg-text').innerText();
    console.log(TAG + ' background text: ' + text);
    expect(text, 'background text carries the location description').toContain(LOC.description.replace(/\.$/, ''));
    expect(text, 'background text carries the scene setting').toContain('wide stone hearth');
    await expect(panel.getByTestId('pb-render-bg-text-only')).toBeVisible();
    await expect(panel.getByTestId('pb-render-bg-has-render')).toHaveCount(0);
    await expect(panel.getByTestId('pb-render-bg-unbound')).toHaveCount(0);

    await panel.getByTestId('pb-render-bg-edit-location').click();
    await expect(page).toHaveURL(new RegExp('#!/picture-book/' + bookObjectId + '/edit/locations/' + locationObjectId), { timeout: 30000 });
    await expect(page.locator('[data-testid="pb-loc-card"][data-location-id="' + locationObjectId + '"]')).toBeVisible({ timeout: 30000 });
});

test('Render section warns before generating when scenes have no location', async ({ page }) => {
    test.setTimeout(3 * 60 * 1000);
    const sr = await expectStatus(await api.post(REST + '/model/search', {
        data: { schema: 'io.query', type: 'olio.pb.book', fields: [{ name: 'objectId', comparator: 'equals', value: bookObjectId }],
            request: ['id', 'objectId', 'groupId', 'groupPath'], recordCount: 1, cache: false }
    }), 200, 'olio.pb.book search');
    const book = sr.results[0];
    await expectStatus(await api.post(REST + '/model', {
        data: { schema: 'olio.pb.scene', name: 'Scene ' + bookSlug + ' 2', groupId: book.groupId, groupPath: book.groupPath,
            book: { schema: 'olio.pb.book', id: book.id, objectId: bookObjectId }, sceneIndex: 2, title: 'The Road Out', setting: 'A windswept hill road at dusk' }
    }), 200, 'POST unlocated scene 2');

    await loginAsSharedUser(page);
    const proposalsRead = page.waitForResponse(r => /\/locations\/proposed\?status=proposed$/.test(r.url()), { timeout: 60000 });
    await page.goto('/#!/picture-book/' + bookObjectId + '/edit/render', { timeout: 30000 });
    expect((await proposalsRead).status(), 'Render reads the open proposals').toBe(200);
    const warn = page.getByTestId('pb-render-location-warning');
    await expect(warn).toBeVisible({ timeout: 30000 });
    await expect(warn).toHaveAttribute('data-unlocated', '1');
    await expect(warn).toHaveAttribute('data-pending', '0');
    await expect(warn).toContainText('1 of 2 scenes have no location');
    await page.getByTestId('pb-render-location-warning-link').click();
    await expect(page).toHaveURL(new RegExp('#!/picture-book/' + bookObjectId + '/edit/locations'), { timeout: 30000 });
});

test('Render page on a never-rendered scene submits a render (cancelled at once)', async ({ page }) => {
    test.skip(process.env.PB_SD_TESTS !== '1', 'PB_SD_TESTS=1 not set (submits to the renderer)');
    await requireServices(test, ['sd']);
    test.setTimeout(3 * 60 * 1000);
    await loginAsSharedUser(page);
    const reqs = [];
    page.on('request', r => { if (/\/olio\/picture-book\//.test(r.url()) && r.method() !== 'GET') reqs.push(r.method() + ' ' + r.url().replace(/^.*\/picture-book\//, '')); });
    await page.goto('/#!/picture-book/' + bookObjectId + '/edit/scenes/' + sceneObjectId + '?tab=render', { timeout: 30000 });
    await expect(page.getByTestId('pb-render-background')).toBeVisible({ timeout: 30000 });
    const btn = page.getByTestId('pb2-scene-render');
    await expect(btn).toBeVisible();
    console.log(TAG + ' render button: text="' + (await btn.innerText()) + '" disabled=' + (await btn.isDisabled()) + ' title="' + (await btn.getAttribute('title')) + '"');
    await expect(btn, 'Render page must be enabled on a never-rendered scene').toBeEnabled({ timeout: 30000 });
    const submitted = page.waitForResponse(r => /\/scene\/[^/]+\/render(\?|$)/.test(r.url()) && r.request().method() === 'POST', { timeout: 30000 }).catch(() => null);
    await btn.click();
    const resp = await submitted;
    console.log(TAG + ' requests after click: ' + JSON.stringify(reqs));
    console.log(TAG + ' toasts: ' + JSON.stringify(await page.locator('.toast-text').allTextContents()));
    expect(resp, 'clicking Render page must POST …/scene/{s}/render').not.toBeNull();
    const body = await resp.json().catch(() => ({}));
    console.log(TAG + ' render -> ' + resp.status() + ' ' + JSON.stringify(body).slice(0, 300));
    expect(resp.status()).toBe(202);
    if (body.jobId) {
        const c = await api.post(REST + '/job/' + body.jobId + '/cancel');
        console.log(TAG + ' cancel -> ' + c.status());
    }
});

test('Background panel shows the approved location render the scene render starts from', async ({ page }) => {
    test.skip(process.env.PB_SD_TESTS !== '1', 'PB_SD_TESTS=1 not set (renders the location)');
    await requireServices(test, ['sd']);
    test.setTimeout(30 * 60 * 1000);
    const sub = await expectStatus(await api.post(PB + '/' + bookObjectId + '/location/' + locationObjectId + '/render', { data: {} }), 202, 'location render');
    const t0 = Date.now();
    let job;
    for (;;) {
        job = await expectStatus(await api.get(REST + '/job/' + sub.jobId), 200, 'GET job');
        if (job.terminal) break;
        expect(Date.now() - t0, 'location render still running').toBeLessThan(25 * 60 * 1000);
        await new Promise(res => setTimeout(res, 5000));
    }
    console.log(TAG + ' location render ' + job.status + ' after ' + Math.round((Date.now() - t0) / 1000) + ' s');
    expect(job.status, 'job error: ' + (job.error || '')).toBe('completed');
    const loc = await expectStatus(await api.get(PB + '/' + bookObjectId + '/location/' + locationObjectId), 200, 'GET location');
    const art = loc.node.chain[loc.node.chain.length - 1];
    expect(art && art.dataObjectId, 'artifact with bytes: ' + JSON.stringify(loc.node).slice(0, 400)).toBeTruthy();
    await expectStatus(await api.put(PB + '/' + bookObjectId + '/artifact/' + art.objectId + '/approve'), 200, 'approve');

    await loginAsSharedUser(page);
    await page.goto('/#!/picture-book/' + bookObjectId + '/edit/scenes/' + sceneObjectId + '?tab=render', { timeout: 30000 });
    const panel = page.getByTestId('pb-render-background');
    await expect(panel.getByTestId('pb-render-bg-has-render')).toBeVisible({ timeout: 60000 });
    const wrap = panel.getByTestId('pb-render-bg-image-wrap');
    await expect(wrap).toBeVisible({ timeout: 30000 });
    await expect(wrap).toHaveAttribute('data-artifact-id', art.objectId);
    const img = panel.getByTestId('pb-render-bg-image');
    await expect.poll(async () => img.evaluate(el => el.complete && el.naturalWidth), { timeout: 30000, message: 'the image loads' }).toBeGreaterThan(0);
    console.log(TAG + ' background image ' + (await img.evaluate(el => el.naturalWidth + 'x' + el.naturalHeight)) + ' src=' + (await img.getAttribute('src')));
    await expect(wrap.locator('figcaption')).toHaveText('Background reference: ' + LOC.name + ' — the scene render starts from this.');
});

test('Composition board: the location chip clears and sets the scene location', async ({ page, request }) => {
    test.skip(!LLM_ENABLED, 'PB_LLM_TESTS=1 not set (composing the scene needs the live LLM)');
    test.setTimeout(5 * 60 * 1000);
    await requireServices(test, ['llm']);
    const chatConfigName = await ensureChatConfig(request, null);
    const comp = await expectStatus(await api.post(PB + '/' + bookObjectId + '/scene/' + sceneObjectId + '/compose', { data: { chatConfigName }, timeout: 240000 }), 200, 'compose scene');
    console.log(TAG + ' compose -> ' + JSON.stringify(comp).slice(0, 200));

    await loginAsSharedUser(page);
    await page.goto('/#!/picture-book/' + bookObjectId + '/edit/scenes/' + sceneObjectId + '?tab=composition', { timeout: 30000 });
    const chip = page.getByTestId('pb-cmp-location');
    await expect(chip).toHaveText('location set', { timeout: 60000 });
    await expect(chip).toHaveAttribute('data-location-id', locationObjectId);

    // Clear through the dialog the chip opens
    await chip.click();
    const dlg = page.getByTestId('pb-scene-location-dialog');
    await expect(dlg).toBeVisible({ timeout: 30000 });
    await expect(page.getByTestId('pb-scene-location-select')).toHaveValue(locationObjectId, { timeout: 30000 });
    let put = page.waitForResponse(r => r.url().includes('/scene/' + sceneObjectId + '/location') && r.request().method() === 'PUT', { timeout: 60000 });
    await page.getByTestId('pb-scene-location-clear').click();
    expect((await put).status(), 'clear PUT').toBe(200);
    await expect(chip).toHaveText('no location · set', { timeout: 30000 });

    // Set it again
    await chip.click();
    await expect(dlg).toBeVisible({ timeout: 30000 });
    await page.getByTestId('pb-scene-location-select').selectOption(locationObjectId);
    put = page.waitForResponse(r => r.url().includes('/scene/' + sceneObjectId + '/location') && r.request().method() === 'PUT', { timeout: 60000 });
    await page.getByTestId('pb-scene-location-apply').click();
    const putResp = await put;
    expect(putResp.status(), 'set PUT').toBe(200);
    expect(putResp.request().postDataJSON().locationObjectId).toBe(locationObjectId);
    await expect(chip).toHaveText('location set', { timeout: 30000 });

    // The Edit workspace re-read the book, so the Page tab's button names the location
    await page.getByTestId('pb-scene-tab-page').click();
    await expect(page.getByTestId('pb-page-set-location')).toContainText(LOC.name, { timeout: 30000 });
});

test('Describe visually proposes a description; only Save persists it', async ({ page, request }) => {
    test.skip(!LLM_ENABLED, 'PB_LLM_TESTS=1 not set (live LLM)');
    test.setTimeout(5 * 60 * 1000);
    // The shared user's LLM config on the resolved route ([e2e-llm] line). The toolbar's default lookup
    // (contentAnalysis / generalChat) finds nothing for this user, which the server reports as a 502.
    await requireServices(test, ['llm']);
    const chatConfigName = await ensureChatConfig(request, null);
    expect(chatConfigName, 'ensureChatConfig returned no config').toBeTruthy();
    await loginAsSharedUser(page);
    await page.goto('/#!/picture-book/' + bookObjectId + '/edit/locations/' + locationObjectId, { timeout: 30000 });
    const card = page.locator('[data-testid="pb-loc-card"][data-location-id="' + locationObjectId + '"]');
    await expect(card).toBeVisible({ timeout: 30000 });
    // Describe sends the toolbar's chat config (the one "Propose from scenes" uses).
    const ctl = page.getByTestId('pb-loc-chatconfig');
    await expect(ctl).toBeVisible({ timeout: 30000 });
    await expect(ctl).not.toContainText('Resolving default…', { timeout: 30000 });
    // Needs the org's shared chat library (/Library/ChatConfigs): without it the picker toasts
    // "Library directory not found for chatConfig" and never opens.
    await ctl.click();
    await pickFromPicker(page, 'Select Chat Config', chatConfigName);
    await expect(page.getByTestId('pb-loc-chatconfig')).toContainText(chatConfigName, { timeout: 10000 });
    await card.getByTestId('pb-loc-edit').click();
    const field = page.getByTestId('pb-loc-edit-description');
    await expect(field).toHaveValue(LOC.description);

    const described = page.waitForResponse(r => r.url().includes('/location/' + locationObjectId + '/describe'), { timeout: 240000 });
    await page.getByTestId('pb-loc-describe').click();
    const resp = await described;
    const body = await resp.json().catch(() => ({}));
    expect(resp.request().postDataJSON(), 'describe sends the picked config').toEqual({ chatConfigName });
    console.log(TAG + ' describe -> ' + resp.status() + ' ' + JSON.stringify(body).slice(0, 600));
    expect(resp.status(), 'describe: ' + JSON.stringify(body)).toBe(200);
    expect(body.persisted).toBe(false);
    expect(body.scenesUsed).toBe(1);

    await expect(field).not.toHaveValue(LOC.description, { timeout: 30000 });
    const proposed = await field.inputValue();
    expect(proposed.trim(), 'the field shows the proposed description').toBe(String(body.description).trim());
    await expect(page.locator('.toast-text', { hasText: 'Description proposed from 1 scene' })).toBeVisible();
    expect(await storedDescription(), 'describe persisted nothing').toBe(LOC.description);

    const saved = page.waitForResponse(r => r.url().includes('/location/' + locationObjectId) && r.request().method() === 'PATCH', { timeout: 60000 });
    await page.getByTestId('pb-loc-save').click();
    expect((await saved).status(), 'Save PATCH').toBe(200);
    await expect(page.getByTestId('pb-loc-editor')).toHaveCount(0, { timeout: 30000 });
    expect((await storedDescription()).trim(), 'Save persisted exactly what the field showed').toBe(proposed.trim());
});
