/**
 * PictureBook Edit › Locations bulk actions — Accept all proposals, Approve all renders, Render all — against the
 * live stack as the shared non-admin user. Each is a client loop over the per-item routes (accept / approve /
 * render), one item at a time.
 *
 *   default tier     — the toolbar offers Approve all renders and Render all; Render all's dialog counts the two
 *                      never-rendered locations and Cancel submits nothing; Approve all with no render says
 *                      "Nothing to approve" and calls nothing. No LLM, no SD.
 *   PB_LLM_TESTS=1   — a live location pass (POST …/locations/propose → job) leaves open proposals; Proposals ›
 *                      Accept all → confirm accepts every one (GET …/proposed?status=proposed is then empty).
 *   PB_SD_TESTS=1    — Render all → confirm renders every location on the live SD backend, one job after
 *                      another (every location then has an artifact); Approve all renders → confirm approves
 *                      them (every location then has an approvedRenderObjectId).
 *
 * Run (Windows / Docker stack — 127.0.0.1, never localhost):
 *   PLAYWRIGHT_BASE_URL=https://127.0.0.1:9443 PB_LLM_TESTS=1 PB_SD_TESTS=1 \
 *     npx playwright test e2e/pictureBookLocationBulk.spec.js --workers=1 --project=chromium --retries=0
 */
import { test, expect, request as pwRequest } from '@playwright/test';
import { ensureSharedTestUser, requireServices } from './helpers/api.js';
import { loginAsSharedUser } from './helpers/chapbook.js';

const REST = '/AccountManagerService7/rest';
const PB = REST + '/olio/picture-book';
const LLM_ENABLED = process.env.PB_LLM_TESTS === '1';
const SD_ENABLED = process.env.PB_SD_TESTS === '1';
const TAG = '[pictureBookLocationBulk]';

const LOCS = [
    { name: 'Bulk Quay', description: 'A stone quay at low tide, fishing boats on the mud.', kind: 'exterior' },
    { name: 'Bulk Chapel', description: 'A small whitewashed chapel, candles, plain wooden pews.', kind: 'interior' }
];
const SETTINGS = [
    'The Saltmarsh Inn, a crooked timber inn on the edge of the marsh, peat smoke in the low taproom',
    'The lighthouse gallery at night, the great lamp turning above the rocks',
    'Back in the Saltmarsh Inn taproom, the fire banked, the shutters closed against the storm'
];

test.describe.configure({ mode: 'serial' });

let api;
let creds;
let bookObjectId;

/** (Re)login the API context as the shared user — afterAll calls it again: the SD tier outlives the session. */
async function apiLogin() {
    await api.get(REST + '/logout');
    return api.post(REST + '/login', {
        data: {
            schema: 'auth.credential', organizationPath: '/Development', name: creds.testUserName,
            credential: Buffer.from(creds.testPassword).toString('base64'), type: 'hashed_password'
        }
    });
}

async function expectStatus(resp, status, what) {
    const body = await resp.text();
    expect(resp.status(), what + ': expected ' + status + ' got ' + resp.status() + ' ' + body.slice(0, 400)).toBe(status);
    try { return JSON.parse(body); } catch (e) { return body; }
}
async function listLocations() {
    return (await expectStatus(await api.get(PB + '/' + bookObjectId + '/locations'), 200, 'GET locations')).locations || [];
}
async function openProposals() {
    return (await expectStatus(await api.get(PB + '/' + bookObjectId + '/locations/proposed?status=proposed'), 200, 'GET proposed')).proposals || [];
}
async function openLocations(page) {
    await loginAsSharedUser(page);
    await page.goto('/#!/picture-book/' + bookObjectId + '/edit/locations', { timeout: 30000 });
    await expect(page.getByTestId('pb-loc-count')).toBeVisible({ timeout: 30000 });
}

test.beforeAll(async ({ request }) => {
    test.setTimeout(5 * 60 * 1000);
    const baseURL = test.info().project.use.baseURL;
    const shared = await ensureSharedTestUser(request);
    api = await pwRequest.newContext({ baseURL, ignoreHTTPSErrors: true });
    creds = shared;
    const login = await apiLogin();
    expect(login.ok() || login.status() === 204, 'shared-user login failed: ' + login.status()).toBe(true);

    const slug = 'pbbulk' + Date.now().toString(36);
    const cb = await expectStatus(await api.post(PB + '/chapter', { data: { slug, title: 'Bulk ' + slug }, timeout: 180000 }), 200, 'POST /chapter');
    bookObjectId = cb.bookObjectId;
    const sr = await expectStatus(await api.post(REST + '/model/search', {
        data: {
            schema: 'io.query', type: 'olio.pb.book', fields: [{ name: 'objectId', comparator: 'equals', value: bookObjectId }],
            request: ['id', 'objectId', 'groupId', 'groupPath'], recordCount: 1, cache: false
        }
    }), 200, 'olio.pb.book search');
    const book = sr.results[0];
    for (const l of LOCS) await expectStatus(await api.post(PB + '/' + bookObjectId + '/locations', { data: l }), 200, 'POST /locations ' + l.name);
    for (let i = 0; i < SETTINGS.length; i++) {
        await expectStatus(await api.post(REST + '/model', {
            data: {
                schema: 'olio.pb.scene', name: 'Scene ' + slug + ' ' + (i + 1), groupId: book.groupId, groupPath: book.groupPath,
                book: { schema: 'olio.pb.book', id: book.id, objectId: bookObjectId }, sceneIndex: i + 1, title: 'Scene ' + (i + 1), setting: SETTINGS[i]
            }
        }), 200, 'POST olio.pb.scene ' + (i + 1));
    }
    await expectStatus(await api.put(PB + '/' + bookObjectId + '/style', { data: { qualityPreset: 'DRAFT', description: 'Ink and watercolour, muted palette' } }), 200, 'PUT style');
    console.log(TAG + ' book=' + bookObjectId);
});

test.afterAll(async () => {
    if (!api) return;
    try {
        if (bookObjectId) {
            await apiLogin();
            console.log(TAG + ' reset -> ' + (await api.delete(PB + '/' + bookObjectId + '/reset', { timeout: 120000 })).status());
        }
    } finally { await api.dispose(); }
});

test('toolbar: Render all counts the never-rendered locations and Cancel submits nothing; Approve all with no render calls nothing', async ({ page }) => {
    test.setTimeout(2 * 60 * 1000);
    await openLocations(page);
    let renderPosts = 0, approvePuts = 0;
    page.on('request', r => {
        if (r.method() === 'POST' && /\/location\/[^/]+\/render/.test(r.url())) renderPosts++;
        if (r.method() === 'PUT' && /\/artifact\/[^/]+\/approve/.test(r.url())) approvePuts++;
    });
    await expect(page.getByTestId('pb-loc-count')).toHaveText('2 locations', { timeout: 30000 });

    await page.getByTestId('pb-loc-render-all').click();
    await expect(page.getByTestId('pb-loc-render-all-summary')).toHaveText(/Render 2 locations\/variants, one at a time/);
    await page.getByRole('button', { name: /Cancel/ }).click();
    await expect(page.getByTestId('pb-loc-render-all-summary')).toHaveCount(0);

    await page.getByTestId('pb-loc-approve-all').click();
    await expect(page.getByText('Nothing to approve: no location has an unapproved render')).toBeVisible({ timeout: 10000 });
    await page.waitForTimeout(500);
    expect(renderPosts, 'Cancel must submit no render').toBe(0);
    expect(approvePuts, 'nothing to approve must call nothing').toBe(0);
});

test('Accept all accepts every open proposal from a live location pass', async ({ page }) => {
    test.skip(!LLM_ENABLED, 'PB_LLM_TESTS=1 runs the live location pass');
    test.setTimeout(10 * 60 * 1000);
    const sub = await expectStatus(await api.post(PB + '/' + bookObjectId + '/locations/propose', { data: { chatConfigName: 'contentAnalysis' } }), 202, 'POST propose');
    let job = null;
    for (let i = 0; i < 240; i++) {
        job = await expectStatus(await api.get(REST + '/job/' + sub.jobId), 200, 'GET job');
        if (job.terminal) break;
        await new Promise(r => setTimeout(r, 2000));
    }
    console.log(TAG + ' location pass: ' + JSON.stringify({ status: job.status, error: job.error, proposed: job.result && job.result.proposed }));
    expect(job.terminal && !job.error, 'location pass must finish').toBe(true);
    const before = await openProposals();
    console.log(TAG + ' open proposals: ' + before.map(p => p.proposedName).join(' | '));
    expect(before.length, 'the pass must leave open proposals to accept').toBeGreaterThan(0);

    await openLocations(page);
    await page.getByTestId('pb-loc-proposals-row').click();
    await expect(page.getByTestId('pb-loc-proposal')).toHaveCount(before.length, { timeout: 30000 });
    const accepts = [];
    page.on('response', r => { if (r.request().method() === 'POST' && /\/locations\/proposed\/[^/]+\/accept$/.test(r.url())) accepts.push(r.status()); });
    await page.getByTestId('pb-loc-proposal-accept-all').click();
    await page.getByRole('dialog', { name: 'Accept all proposals' }).getByRole('button', { name: /Accept all/ }).click();
    await expect(page.getByTestId('pb-loc-proposals-empty')).toBeVisible({ timeout: 120000 });
    console.log(TAG + ' accept statuses: ' + accepts.join(','));
    expect(accepts.length, 'one accept per open proposal').toBe(before.length);
    expect(accepts.every(s => s === 200), 'every accept 200').toBe(true);
    expect((await openProposals()).length, 'no open proposal left').toBe(0);
    const locs = await listLocations();
    console.log(TAG + ' locations after accept: ' + locs.map(l => l.name + '(' + (l.usedByScenes || []).length + ')').join(' | '));
    expect(locs.some(l => (l.usedByScenes || []).length > 0), 'accepted proposals point scenes at locations').toBe(true);
});

test('Render all renders every location one after another; Approve all renders approves them', async ({ page }) => {
    test.skip(!SD_ENABLED, 'PB_SD_TESTS=1 renders on the live SD backend');
    await requireServices(test, ['sd']);
    test.setTimeout(30 * 60 * 1000);
    const targets = (await listLocations()).filter(l => !l.locked && !l.approvedRenderObjectId && !(l.node && (l.node.chain || []).length));
    console.log(TAG + ' render targets: ' + targets.map(l => l.name).join(' | '));
    expect(targets.length).toBeGreaterThan(0);

    await openLocations(page);
    const submits = [];
    page.on('response', r => { if (r.request().method() === 'POST' && /\/location\/[^/]+\/render/.test(r.url())) submits.push({ status: r.status(), at: Date.now() }); });
    await page.getByTestId('pb-loc-render-all').click();
    await expect(page.getByTestId('pb-loc-render-all-summary')).toContainText('Render ' + targets.length + ' location');
    await page.getByTestId('pb-loc-render-all-confirm').click();
    await expect(page.getByTestId('pb-loc-bulk-progress')).toBeVisible({ timeout: 30000 });
    await expect(page.getByTestId('pb-loc-bulk-progress')).toHaveCount(0, { timeout: 28 * 60 * 1000 });
    console.log(TAG + ' render submits: ' + submits.map(s => s.status).join(','));
    expect(submits.length, 'one submit per target').toBe(targets.length);
    expect(submits.every(s => s.status === 202), 'every submit 202').toBe(true);

    let locs = await listLocations();
    for (const t of targets) {
        const l = locs.find(x => x.objectId === t.objectId);
        expect((l.node && l.node.chain || []).length, t.name + ' has a render').toBeGreaterThan(0);
    }

    const approves = [];
    page.on('response', r => { if (r.request().method() === 'PUT' && /\/artifact\/[^/]+\/approve$/.test(r.url())) approves.push(r.status()); });
    await page.getByTestId('pb-loc-approve-all').click();
    await page.getByRole('dialog', { name: 'Approve all renders' }).getByRole('button', { name: /Approve all/ }).click();
    await expect.poll(async () => (await listLocations()).filter(l => targets.some(t => t.objectId === l.objectId) && l.approvedRenderObjectId).length,
        { timeout: 120000 }).toBe(targets.length);
    console.log(TAG + ' approve statuses: ' + approves.join(','));
    expect(approves.every(s => s === 200)).toBe(true);
});

test('rejecting a location\'s only render, then Render, renders it again (no "Nothing to render … current")', async ({ page }) => {
    test.skip(!SD_ENABLED, 'PB_SD_TESTS=1 renders on the live SD backend');
    await requireServices(test, ['sd']);
    test.setTimeout(15 * 60 * 1000);
    const loc = await expectStatus(await api.post(PB + '/' + bookObjectId + '/locations', { data: { name: 'Reject Harbour', description: 'A grey harbour wall in fog, gulls on the bollards.', kind: 'exterior' } }), 200, 'POST location');
    const sub = await expectStatus(await api.post(PB + '/' + bookObjectId + '/location/' + loc.objectId + '/render'), 202, 'POST render 1');
    let job = null;
    for (let i = 0; i < 300; i++) {
        job = await expectStatus(await api.get(REST + '/job/' + sub.jobId), 200, 'GET job');
        if (job.terminal) break;
        await new Promise(r => setTimeout(r, 2000));
    }
    expect(job.terminal && !job.error, 'first render must finish: ' + JSON.stringify(job.error || '')).toBe(true);
    const chainOf = async () => { const l = (await listLocations()).find(x => x.objectId === loc.objectId); return (l && l.node && l.node.chain) || []; };
    expect((await chainOf()).length, 'one render').toBe(1);

    await loginAsSharedUser(page);
    await page.goto('/#!/picture-book/' + bookObjectId + '/edit/locations/' + loc.objectId, { timeout: 30000 });
    const card = page.locator('[data-testid="pb-loc-card"][data-location-id="' + loc.objectId + '"]');
    await expect(card).toBeVisible({ timeout: 30000 });
    await card.getByTestId('pb-loc-reject').first().click();
    await expect(card.locator('[data-testid="pb-loc-artifact"][data-review-status="REJECTED"]')).toHaveCount(1, { timeout: 30000 });

    const submitted = page.waitForResponse(r => r.request().method() === 'POST' && r.url().includes('/location/' + loc.objectId + '/render'), { timeout: 60000 });
    await card.getByTestId('pb-loc-render').click();
    const resp = await submitted;
    const body = await resp.text();
    console.log(TAG + ' render after reject -> ' + resp.status() + ' ' + body.slice(0, 200));
    expect(resp.status(), 'render after rejecting the only revision: ' + body.slice(0, 300)).toBe(202);
    await expect.poll(async () => (await chainOf()).length, { timeout: 10 * 60 * 1000, intervals: [3000] }).toBe(2);
    const chain = await chainOf();
    console.log(TAG + ' chain after re-render: ' + chain.map(a => 'r' + a.revision + ':' + a.reviewStatus + (a.selected ? '*' : '')).join(' '));
    const sel = chain.find(a => a.selected);
    expect(sel && String(sel.reviewStatus).toUpperCase(), 'the new revision is the selection').not.toBe('REJECTED');
});
