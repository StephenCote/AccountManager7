/**
 * PictureBook V3 — series-level style in a chapter's Edit › Style section, on the Docker stack.
 *
 * The chapter's Style section offers a "This chapter" / "Series" toggle when the book is a chapter of a series
 * (GET /{book}/style carries seriesObjectId). Series mode binds the same editor to GET/PUT /series/{series}/style
 * and POST /series/{series}/style/lock; its overrides panel lists every chapter's own overrides with a Clear override
 * (POST /{chapter}/style/clear → `previous`, restored by the toast's Undo through the ordinary PUT /{chapter}/style).
 *
 * What this spec proves on the LIVE stack (UI as e2etest_shared; REST only to seed and to verify; no LLM, no SD):
 *   1. seed: one series + two chapters (POST /series, POST /chapter); chapter 1 gets its own description over REST.
 *   2. chapter 2: the toggle is shown; Series → type a description → Save sends ONE PUT /series/{id}/style with only
 *      that key; GET /series/{id}/style carries it on own.fields.
 *   3. chapter 2, This chapter: the description field shows the series value, tagged "Inherited from series".
 *   4. Series: the overrides panel lists chapter 1 with a "description" chip; Clear override → the confirm dialog
 *      names the chapter → POST /{ch1}/style/clear → chapter 1 now inherits the series description (REST: own value
 *      gone, effective value = the series value, origin SERIES); the toast's Undo restores chapter 1's own description
 *      (REST), which is then cleared again over REST so the flow continues with chapter 1 inheriting.
 *   5. Lock the series (UI) → This chapter on chapter 2 shows the series-locked banner naming the series → editing
 *      palette and Save surfaces the server 409 verbatim → back to Series (dirty guard → Discard) → Unlock (REST: own
 *      style unlocked).
 *   6. Negative, two refused callers, statuses pinned exactly; the owner's series style is unchanged afterwards:
 *      a. ensureIso42001TestUser: no universe role (not a member of ~/Roles/Olio/Books/Reader) → 404 on GET / PUT / lock
 *         of the series style and on POST /{ch1}/style/clear.
 *      b. e2etest_serstyreader (ensureSharedTestUser({name})): made a universe Reader by creating its own series as
 *         itself, not entitled to this series → GET 200 identity-only (canEdit false, no own / styleGroupId, no chain or
 *         chapters, complete false, truncatedAt = the series style objectId, truncatedModel olio.pb.style, and no
 *         series-style or chapter value anywhere in the body); PUT 403; lock 403; clear on the owner's chapter 404.
 *
 * STATUS: run 2026-12-04 on the am7test Docker stack (PLAYWRIGHT_BASE_URL=https://127.0.0.1:9443, --workers=1
 *   --retries=0): 4 passed, before and after the olio.pb.series.style followReference:false redeploy (test 6 as above
 *   was added after it). Empty lists are omitted from the JSON body (JSONUtil Include.NON_EMPTY), so test 6b treats an
 *   absent chain / chapters as [].
 *
 * Run:
 *   cd src/AccountManagerUx752
 *   PLAYWRIGHT_BASE_URL=https://127.0.0.1:9443 \
 *     npx playwright test e2e/pictureBookV3SeriesStyle.spec.js --workers=1 --project=chromium --retries=0
 *
 * ensureSharedTestUser / ensureIso42001TestUser only (never admin). Screenshots: test-results/series-style/.
 */
import { test, expect } from './helpers/fixtures.js';
import { ensureSharedTestUser, ensureIso42001TestUser } from './helpers/api.js';
import { mkdirSync } from 'fs';

const BASE_URL = process.env.PLAYWRIGHT_BASE_URL || 'https://localhost:8899';
const REST = BASE_URL + '/AccountManagerService7/rest';
const PB_ROOT = REST + '/olio/picture-book';
const OUT_DIR = 'test-results/series-style';
const CH1_LOOK = 'charcoal sketch, heavy cross-hatching';
const SERIES_LOOK = 'ink wash on rice paper, muted harbor greys';

// localhost resolves to ::1 on Windows and Docker maps IPv4 only (troubleshooting.md, testing gotcha 1).
test.use({ launchOptions: { args: ['--host-resolver-rules=MAP localhost 127.0.0.1'] } });

function b64(str) { return Buffer.from(str).toString('base64'); }
function upper(v) { return (v == null ? null : String(v).toUpperCase()); }

let shared = null;
let stranger = null;
let reader = null;

function credentialOf(who) {
    if (!who) throw new Error('login before the beforeAll provisioned the test users');
    return { schema: 'auth.credential', organizationPath: '/Development', name: who.testUserName, credential: b64(who.testPassword), type: 'hashed_password' };
}

async function loginAs(request, who) {
    const resp = await request.post(REST + '/login', { data: credentialOf(who) });
    expect(resp.ok() || resp.status() === 204, 'login as ' + who.testUserName + ': HTTP ' + resp.status()).toBe(true);
}
async function login(request) { return loginAs(request, shared); }
async function logout(request) { await request.get(REST + '/logout'); }

// Canonical page login: API login on the page's request context, WebSocket stub BEFORE page.goto (Docker nginx drops
// the cookie on the WS upgrade → forceLogin → #!/sig).
async function loginAsSharedUser(page) {
    const resp = await page.request.post(REST + '/login', { data: credentialOf(shared) });
    if (!resp.ok() && resp.status() !== 204) throw new Error('API login as ' + shared.testUserName + ' failed: HTTP ' + resp.status());
    await page.addInitScript(() => {
        window.WebSocket = class StubWS {
            constructor(url) {
                this.url = url; this.readyState = 0;
                this.onopen = null; this.onclose = null; this.onmessage = null; this.onerror = null;
                this.bufferedAmount = 0; this.extensions = ''; this.protocol = '';
                setTimeout(() => { this.readyState = 1; if (this.onopen) this.onopen({ type: 'open', target: this }); }, 50);
            }
            send() {}
            close() { this.readyState = 3; }
            addEventListener() {} removeEventListener() {} dispatchEvent() { return true; }
        };
        window.WebSocket.CONNECTING = 0; window.WebSocket.OPEN = 1; window.WebSocket.CLOSING = 2; window.WebSocket.CLOSED = 3;
    });
    await page.goto('/', { timeout: 30000 });
    await page.waitForFunction(() => window.location.hash.includes('/main') && document.querySelector('[role="main"]'), { timeout: 30000 });
}

async function call(request, method, url, data) {
    const opts = data !== undefined ? { data } : {};
    const resp = await request[method](url, opts);
    const text = await resp.text();
    let json = null;
    try { json = JSON.parse(text); } catch (e) { /* not JSON */ }
    return { status: resp.status(), text, json };
}

async function getOk(request, url, label) {
    const r = await call(request, 'get', url);
    expect(r.status, label + ': HTTP ' + r.status + ' ' + r.text.slice(0, 300)).toBe(200);
    return r.json;
}

async function createSeries(request, seriesSlug, title) {
    const resp = await request.post(PB_ROOT + '/series', { data: { seriesSlug, title }, timeout: 900000 });
    const text = await resp.text();
    expect(resp.ok(), 'POST /series: HTTP ' + resp.status() + ' ' + text.slice(0, 300)).toBe(true);
    const b = JSON.parse(text);
    expect(b && b.seriesObjectId, 'POST /series returned no seriesObjectId: ' + text.slice(0, 300)).toBeTruthy();
    return b;
}

async function createChapter(request, body) {
    const resp = await request.post(PB_ROOT + '/chapter', { data: body, timeout: 300000 });
    const text = await resp.text();
    expect(resp.ok(), 'POST /chapter ' + body.slug + ': HTTP ' + resp.status() + ' ' + text.slice(0, 300)).toBe(true);
    const b = JSON.parse(text);
    expect(b && b.bookObjectId, 'POST /chapter returned no bookObjectId: ' + text.slice(0, 300)).toBeTruthy();
    return b;
}

function errorText(text) {
    try { const j = JSON.parse(text); return (typeof j.error === 'string' && j.error) || j.message || text; } catch (e) { return text; }
}

async function openStyle(page, bookOid) {
    await page.goto('/#!/picture-book/' + bookOid + '/edit/style', { timeout: 30000 });
    await expect(page.getByTestId('ws-pane')).toHaveAttribute('data-section', 'style', { timeout: 30000 });
    await expect(page.getByTestId('pb2-style-chain')).toBeVisible({ timeout: 30000 });
}

async function waitForToast(page, text) {
    const t = page.locator('.toast-text', { hasText: text });
    await expect(t.first()).toBeVisible({ timeout: 15000 });
    return t.first();
}

let seriesOid = null;
const fx = { ch1: null, ch2: null, seriesSlug: null };

test.describe('PictureBook V3 — series style', () => {
    test.describe.configure({ mode: 'serial', timeout: 1200000, retries: 0 });

    test.beforeAll(async ({ request }) => {
        shared = await ensureSharedTestUser(request);
        stranger = await ensureIso42001TestUser(request);
        reader = await ensureSharedTestUser(request, { name: 'e2etest_serstyreader' });
        await login(request);
        const ts = Date.now().toString(36);
        fx.seriesSlug = 'series-style-' + ts;
        const series = await createSeries(request, fx.seriesSlug, 'Series Style ' + ts);
        seriesOid = series.seriesObjectId;
        fx.ch1 = (await createChapter(request, { seriesObjectId: seriesOid, slug: fx.seriesSlug + '-ch1', title: 'Series Style Chapter One ' + ts, chapter: 1 })).bookObjectId;
        fx.ch2 = (await createChapter(request, { seriesObjectId: seriesOid, slug: fx.seriesSlug + '-ch2', title: 'Series Style Chapter Two ' + ts, chapter: 2 })).bookObjectId;

        const own1 = await call(request, 'put', PB_ROOT + '/' + fx.ch1 + '/style', { description: CH1_LOOK });
        expect(own1.status, 'PUT /{ch1}/style: ' + own1.text.slice(0, 300)).toBe(200);
        const st2 = await getOk(request, PB_ROOT + '/' + fx.ch2 + '/style', 'GET /{ch2}/style');
        expect(st2.seriesObjectId, 'a chapter\'s style DTO carries its series').toBe(seriesOid);
        const ser = await getOk(request, PB_ROOT + '/series/' + seriesOid + '/style', 'GET /series/{id}/style');
        expect(ser.canEdit, 'the series owner may edit its style').toBe(true);
        console.log('[series-style-seed] ' + JSON.stringify({ series: seriesOid, ch1: fx.ch1, ch2: fx.ch2, styleGroupId: ser.styleGroupId }));
        mkdirSync(OUT_DIR, { recursive: true });
        await logout(request);
    });

    test.afterAll(async () => {
        console.log('[series-style-cleanup] left in place as the record of the run: ' + JSON.stringify({ series: seriesOid, ...fx }));
    });

    test('1-3. chapter 2: Series → description → Save (one sparse PUT); This chapter shows "Inherited from series"', async ({ page }) => {
        await loginAsSharedUser(page);
        await openStyle(page, fx.ch2);
        await expect(page.getByTestId('pb2-style-scope')).toBeVisible();
        await expect(page.getByTestId('pb2-style-scope-chapter')).toHaveAttribute('aria-pressed', 'true');

        await page.getByTestId('pb2-style-scope-series').click();
        await expect(page.getByTestId('pb2-style-scope-series')).toHaveAttribute('aria-pressed', 'true');
        await expect(page.getByTestId('pb2-series-style-overrides')).toBeVisible({ timeout: 30000 });

        const puts = [];
        page.on('request', req => { if (req.method() === 'PUT' && /\/style$/.test(req.url())) puts.push({ url: req.url(), body: JSON.parse(req.postData() || 'null') }); });
        await page.getByTestId('pb2-style-description').fill(SERIES_LOOK);
        await expect(page.getByTestId('pb2-style-dirty-description')).toBeVisible();
        await page.getByTestId('pb2-style-save').click();
        await waitForToast(page, 'Series style saved');
        expect(puts.length, JSON.stringify(puts)).toBe(1);
        expect(puts[0].url).toMatch(new RegExp('/olio/picture-book/series/' + seriesOid + '/style$'));
        expect(puts[0].body).toEqual({ description: SERIES_LOOK });
        await page.screenshot({ path: OUT_DIR + '/01-series-saved.png', fullPage: true });

        const ser = await getOk(page.request, PB_ROOT + '/series/' + seriesOid + '/style', 'GET /series/{id}/style after save');
        expect(ser.own && ser.own.fields && ser.own.fields.description).toBe(SERIES_LOOK);

        await page.getByTestId('pb2-style-scope-chapter').click();
        await expect(page.getByTestId('pb2-style-scope-chapter')).toHaveAttribute('aria-pressed', 'true');
        await expect(page.getByTestId('pb2-style-description')).toHaveValue(SERIES_LOOK, { timeout: 15000 });
        await expect(page.getByTestId('pb2-style-inherited-description')).toHaveText(/^Inherited from series/);
        await page.screenshot({ path: OUT_DIR + '/02-chapter-inherits.png', fullPage: true });
    });

    test('4. overrides panel lists chapter 1 / description; Clear override → chapter 1 inherits; Undo restores it', async ({ page }) => {
        await loginAsSharedUser(page);
        await openStyle(page, fx.ch2);
        await page.getByTestId('pb2-style-scope-series').click();
        const panel = page.getByTestId('pb2-series-style-overrides');
        await expect(panel).toBeVisible({ timeout: 30000 });
        const row1 = panel.locator('[data-testid="pb2-series-style-override-row"][data-book="' + fx.ch1 + '"]');
        await expect(row1).toBeVisible();
        await expect(row1.getByTestId('pb2-series-style-override-chip')).toContainText(['description']);
        // a chapter with a style of its own pins photoreal (server limitation) — shown, never as a user choice
        await expect(row1.getByTestId('pb2-series-style-photoreal-pinned')).toBeVisible();
        await page.screenshot({ path: OUT_DIR + '/03-overrides.png', fullPage: true });

        await row1.getByTestId('pb2-series-style-clear-override').click();
        const dialog = page.getByRole('dialog');
        await expect(dialog).toContainText('Series Style Chapter One');
        await dialog.getByRole('button', { name: 'Clear override' }).click();
        const toast = await waitForToast(page, 'Cleared the style override of');
        await expect(row1.getByTestId('pb2-series-style-override-chip')).toHaveCount(0, { timeout: 15000 });

        const after = await getOk(page.request, PB_ROOT + '/' + fx.ch1 + '/style', 'GET /{ch1}/style after clear');
        expect(after.own && after.own.fields && after.own.fields.description, 'the own description is gone').toBeFalsy();
        expect(after.effective.fields.description, 'chapter 1 inherits the series description').toBe(SERIES_LOOK);
        expect(upper(after.effective.origins && after.effective.origins.description)).toBe('SERIES');

        await toast.getByTestId('pb2-series-style-undo').click();
        await waitForToast(page, 'Restored the style override of');
        const undone = await getOk(page.request, PB_ROOT + '/' + fx.ch1 + '/style', 'GET /{ch1}/style after Undo');
        expect(undone.own.fields.description, 'Undo re-PUT the cleared description').toBe(CH1_LOOK);
        await expect(row1.getByTestId('pb2-series-style-override-chip')).toContainText(['description'], { timeout: 15000 });

        const again = await call(page.request, 'post', PB_ROOT + '/' + fx.ch1 + '/style/clear', {});
        expect(again.status, 'POST /{ch1}/style/clear (REST): ' + again.text.slice(0, 300)).toBe(200);
        const final = await getOk(page.request, PB_ROOT + '/' + fx.ch1 + '/style', 'GET /{ch1}/style after the second clear');
        expect(final.effective.fields.description).toBe(SERIES_LOOK);
    });

    test('5. a locked series: chapter-mode banner names it, chapter Save is the server 409 verbatim; unlock restores', async ({ page }) => {
        await loginAsSharedUser(page);
        await openStyle(page, fx.ch2);
        await page.getByTestId('pb2-style-scope-series').click();
        await expect(page.getByTestId('pb2-series-style-overrides')).toBeVisible({ timeout: 30000 });
        await page.getByTestId('pb2-style-lock').click();
        await waitForToast(page, 'Series style locked');
        await expect(page.getByTestId('pb2-style-locked-banner')).toBeVisible();
        const lockedSer = await getOk(page.request, PB_ROOT + '/series/' + seriesOid + '/style', 'GET /series/{id}/style locked');
        expect(lockedSer.own.locked).toBe(true);

        await page.getByTestId('pb2-style-scope-chapter').click();
        await expect(page.getByTestId('pb2-style-series-locked-banner')).toBeVisible({ timeout: 15000 });
        await expect(page.getByTestId('pb2-style-series-locked-banner')).toContainText(lockedSer.own.name);
        await page.getByTestId('pb2-style-palette').fill('sea-glass greens');
        const putResp = page.waitForResponse(r => r.request().method() === 'PUT' && r.url().endsWith('/' + fx.ch2 + '/style'));
        await page.getByTestId('pb2-style-save').click();
        const resp = await putResp;
        expect(resp.status()).toBe(409);
        const msg = errorText(await resp.text());
        await waitForToast(page, '(409) ' + msg);
        await page.screenshot({ path: OUT_DIR + '/04-chapter-409.png', fullPage: true });

        // the palette draft is still dirty: the toggle goes through the dirty guard
        await page.getByTestId('pb2-style-scope-series').click();
        await expect(page.getByTestId('dirty-guard')).toBeVisible();
        await page.getByTestId('dirty-guard-discard').click();
        await expect(page.getByTestId('pb2-style-scope-series')).toHaveAttribute('aria-pressed', 'true', { timeout: 15000 });
        await page.getByTestId('pb2-style-lock').click();
        await waitForToast(page, 'Series style unlocked');
        const unlocked = await getOk(page.request, PB_ROOT + '/series/' + seriesOid + '/style', 'GET /series/{id}/style unlocked');
        expect(unlocked.own.locked).toBeFalsy();
    });

    test('6. refused callers: a no-universe-role user is 404 everywhere; a universe Reader who is not series-entitled gets identity-only 200 and 403/404 on writes', async ({ request }) => {
        // Owner's view first: the series style's objectId and values, to compare against after the refusals.
        await login(request);
        const before = await getOk(request, PB_ROOT + '/series/' + seriesOid + '/style', 'GET /series/{id}/style as owner (before)');
        expect(before.own && before.own.fields && before.own.fields.description).toBe(SERIES_LOOK);
        const seriesStyleOid = before.own.objectId || (before.chain && before.chain[0] && before.chain[0].objectId);
        expect(seriesStyleOid, 'owner sees the series style objectId').toBeTruthy();
        await logout(request);

        // (a) e2etest_iso42001 holds NO universe role (checked 2026-12-04, read-only on am7test: its only role
        //     memberships are AccountUsers, Approvers, Requesters, RequestUpdaters, the ISO42001* roles and its home
        //     role; the universe ~/Roles/Olio/Books/Reader role has exactly two members, both system.user, and it is not
        //     one). PBAC denies the series row outright: 404 on every route.
        await loginAs(request, stranger);
        const g = await call(request, 'get', PB_ROOT + '/series/' + seriesOid + '/style');
        const p = await call(request, 'put', PB_ROOT + '/series/' + seriesOid + '/style', { description: 'stranger was here' });
        const l = await call(request, 'post', PB_ROOT + '/series/' + seriesOid + '/style/lock', { locked: true });
        const c = await call(request, 'post', PB_ROOT + '/' + fx.ch1 + '/style/clear', {});
        console.log('[series-style-stranger] ' + JSON.stringify({ get: g.status, put: p.status, lock: l.status, clear: c.status }));
        for (const [label, r] of [['GET', g], ['PUT', p], ['lock', l], ['clear', c]]) {
            expect(r.status, 'no-universe-role ' + label + ': ' + r.text.slice(0, 200)).toBe(404);
        }
        await logout(request);

        // (b) a universe Reader who is not entitled to THIS series. Creating its own series (POST /series, as itself)
        //     is what enrols a creator in the universe Reader role, so the precondition is established here, not assumed.
        await loginAs(request, reader);
        await createSeries(request, 'serstyreader-' + Date.now().toString(36), 'Series Style Reader Probe');
        const rg = await call(request, 'get', PB_ROOT + '/series/' + seriesOid + '/style');
        const rp = await call(request, 'put', PB_ROOT + '/series/' + seriesOid + '/style', { description: 'reader was here' });
        const rl = await call(request, 'post', PB_ROOT + '/series/' + seriesOid + '/style/lock', { locked: true });
        const rc = await call(request, 'post', PB_ROOT + '/' + fx.ch1 + '/style/clear', {});
        console.log('[series-style-reader] ' + JSON.stringify({ get: rg.status, put: rp.status, lock: rl.status, clear: rc.status }));
        expect(rg.status, 'universe Reader GET: ' + rg.text.slice(0, 300)).toBe(200);
        const v = rg.json;
        expect(v.seriesObjectId).toBe(seriesOid);
        expect(v.canEdit).toBe(false);
        expect(v.own == null, 'no own style for a non-entitled reader: ' + JSON.stringify(v.own)).toBe(true);
        expect(v.styleGroupId == null, 'styleGroupId withheld').toBe(true);
        // The JSON mapper is Include.NON_EMPTY (JSONUtil.java), so the empty chain / chapters lists are omitted from the
        // body rather than sent as []: absent and [] are the same answer here. Anything non-empty fails.
        expect(v.chain === undefined ? [] : v.chain).toEqual([]);
        expect(v.chapters === undefined ? [] : v.chapters).toEqual([]);
        expect(v.complete).toBe(false);
        expect(v.truncatedModel).toBe('olio.pb.style');
        expect(v.truncatedAt, 'truncated at the series style it cannot read').toBe(seriesStyleOid);
        const ef = (v.effective && v.effective.fields) || {};
        for (const k of ['description', 'palette', 'negative', 'exclusions']) {
            expect(ef[k], 'effective.fields.' + k + ' must not carry series-style values').toBeFalsy();
        }
        expect(rg.text, 'no series-style value anywhere in the body').not.toContain(SERIES_LOOK);
        expect(rg.text, 'no chapter-own value anywhere in the body').not.toContain(CH1_LOOK);
        expect(rp.status, 'universe Reader PUT: ' + rp.text.slice(0, 200)).toBe(403);
        expect(rl.status, 'universe Reader lock: ' + rl.text.slice(0, 200)).toBe(403);
        expect(rc.status, 'universe Reader clear on the owner\'s chapter: ' + rc.text.slice(0, 200)).toBe(404);
        await logout(request);

        await login(request);
        const ser = await getOk(request, PB_ROOT + '/series/' + seriesOid + '/style', 'GET /series/{id}/style as owner (after)');
        expect(ser.own.fields.description, 'the refused callers changed nothing').toBe(SERIES_LOOK);
        expect(ser.own.locked).toBeFalsy();
        await logout(request);
    });
});
