/**
 * UAT 6 / UAT 7 (2027-01-01) — live against the running stack, shared persistent test user only (NEVER admin).
 *
 *  1. Default list sort (UAT 7): a list opens name-ascending whatever the previous list was sorted by — a header sort
 *     on one list, then leaving and coming back, starts from name ASC again.
 *  2. Page size (UAT 6): the toolbar select changes rows per page, is remembered across a reload, and puts the size
 *     in the route.
 *  3. One indexing queue (UAT 6): a Run started from page 2 while page 1's run is going waits as "Queued" and starts
 *     only when the first ends (embeddings only — the embedding service, no LLM).
 *  4. Runs survive F5 (UAT 6): reload mid-run; the dock comes back with the run, which carries on to the end.
 *  5. GATED (CONTENT_INDEX_E2E=1, real LLM, --workers=1): reload while a summary job runs; the restored run reattaches
 *     to that server job by its saved jobId and finishes it.
 *
 *   PLAYWRIGHT_BASE_URL=https://127.0.0.1:9443 npx playwright test e2e/uat6ListIndexQueue.spec.js --workers=1 --project=chromium
 */
import { test, expect } from '@playwright/test';
import { request as pwRequest } from '@playwright/test';
import { ensureSharedTestUser, createNote, ensurePath, deleteObject, ensureChatConfig } from './helpers/api.js';

const BASE_URL = process.env.PLAYWRIGHT_BASE_URL || 'https://localhost:8899';
const REST = BASE_URL + '/AccountManagerService7/rest';
const SFX = Date.now().toString(36);
const N_NOTES = 14;

function b64(str) { return Buffer.from(str).toString('base64'); }
async function newCtx() { return await pwRequest.newContext({ baseURL: BASE_URL, ignoreHTTPSErrors: true }); }

async function loginCtx(ctx, shared) {
    let r = await ctx.post(REST + '/login', {
        data: {
            schema: 'auth.credential', organizationPath: '/Development',
            name: shared.testUserName, credential: b64(shared.testPassword), type: 'hashed_password'
        }
    });
    expect(r.ok() || r.status() === 204, 'login as the shared test user').toBeTruthy();
}

/** Session cookie + the Docker WebSocket stub (troubleshooting.md §Testing-environment 2), before goto. */
async function attachSharedSession(page, shared) {
    let ctx = await newCtx();
    await loginCtx(ctx, shared);
    await page.context().addCookies((await ctx.storageState()).cookies);
    await ctx.dispose();
    await page.addInitScript(() => {
        window.WebSocket = class StubWS {
            constructor(url) {
                this.url = url; this.readyState = 0; this.onopen = null; this.onclose = null;
                this.onmessage = null; this.onerror = null; this.bufferedAmount = 0; this.extensions = ''; this.protocol = '';
                setTimeout(() => { this.readyState = 1; if (this.onopen) this.onopen({ type: 'open', target: this }); }, 50);
            }
            send() {} close() { this.readyState = 3; }
            addEventListener() {} removeEventListener() {} dispatchEvent() { return true; }
        };
        window.WebSocket.CONNECTING = 0; window.WebSocket.OPEN = 1; window.WebSocket.CLOSING = 2; window.WebSocket.CLOSED = 3;
    });
}

const hubButton = (page) => page.locator('button:has(span:text-is("hub"))').first();
const rows = (page) => page.locator('tr.tabular-row');
const dock = (page) => page.locator('[data-testid="index-run-dock"]');
const runCards = (page) => dock(page).locator('[data-testid="index-run"]');

/** Names in the list body, in display order. */
async function rowNames(page) {
    return await rows(page).evaluateAll((trs) => trs.map((tr) => tr.innerText));
}

/**
 * Hold the real /vector/vectorize calls until release() — they still go to the server, just later — so a run is
 * reliably mid-flight while the test looks at the queue (embeddings alone finish a page in ~1 s on this stack).
 */
async function holdVectorize(page) {
    let open = false;
    let waiters = [];
    await page.route('**/rest/vector/vectorize/**', async (route) => {
        if (!open) await new Promise((r) => waiters.push(r));
        await route.continue();
    });
    return { release: () => { open = true; waiters.splice(0).forEach((r) => r()); } };
}

/** Let each /vector/vectorize call through after ms (a slow embedding service). */
async function slowVectorize(page, ms) {
    await page.route('**/rest/vector/vectorize/**', async (route) => {
        await new Promise((r) => setTimeout(r, ms));
        await route.continue();
    });
}

function noteName(i) { return 'uat6-' + SFX + '-' + String(i).padStart(2, '0'); }

async function runEmbeddingsFromList(page) {
    await expect(hubButton(page)).not.toHaveClass(/inactive/, { timeout: 15000 });
    await hubButton(page).click();
    await expect(page.locator('[data-testid="content-index-dialog"]')).toBeVisible({ timeout: 5000 });
    await expect(page.locator('[data-testid="content-index-embeddings"]')).toHaveAttribute('aria-checked', 'true');
    await page.locator('[data-testid="content-index-run"]').click();
    await expect(page.locator('[data-testid="content-index-dialog"]')).toHaveCount(0);
}

test.describe('UAT 6/7 — list sort, page size, one indexing queue, runs survive reload', () => {
    let shared, dir, notes = [];

    test.beforeAll(async () => {
        shared = await ensureSharedTestUser(null);
        let ctx = await newCtx();
        await loginCtx(ctx, shared);
        dir = await ensurePath(ctx, 'auth.group', 'data', '~/Notes/uat6-' + SFX);
        // Created out of name order, so id order and name order differ.
        let order = [];
        for (let i = 0; i < N_NOTES; i++) order.push((i * 5) % N_NOTES);
        for (let i of order) {
            notes.push(await createNote(ctx, '~/Notes/uat6-' + SFX, noteName(i),
                'Fixture note ' + i + ' for the UAT 6 indexing queue. The keeper of the light logs every ship that passes.'));
        }
        await ctx.dispose();
    });

    test.afterAll(async () => {
        let ctx = await newCtx();
        await loginCtx(ctx, shared);
        for (let n of notes) { if (n && n.objectId) await deleteObject(ctx, 'data.note', n.objectId); }
        if (dir && dir.objectId) await deleteObject(ctx, 'auth.group', dir.objectId);
        await ctx.dispose();
    });

    test.beforeEach(async ({ page }) => {
        await attachSharedSession(page, shared);
        // Start from the default page size and no saved runs.
        await page.addInitScript(() => {
            if (!sessionStorage.getItem('uat6-init')) {
                localStorage.removeItem('am7.listPageSize');
                localStorage.removeItem('am7.indexRuns');
                sessionStorage.setItem('uat6-init', '1');
            }
        });
    });

    test('UAT 7: a list opens name-ascending, and a header sort does not leak into the next visit', async ({ page }) => {
        expect(dir && dir.objectId).toBeTruthy();
        await page.goto('/#!/list/data.note/' + dir.objectId);
        await expect(rows(page)).toHaveCount(10, { timeout: 15000 });
        let names = await rowNames(page);
        expect(names[0]).toContain(noteName(0));
        expect(names[9]).toContain(noteName(9));

        // Flip to name descending with the header sort icon.
        // The header cell reads "arrow_upward Name" while name ascending is the active sort.
        let nameHeader = page.locator('thead th').filter({ hasText: /(arrow_upward|swap_vert)\s*Name$/ }).first();
        await expect(nameHeader.locator('span', { hasText: 'arrow_upward' })).toBeVisible({ timeout: 5000 });
        await nameHeader.locator('span', { hasText: 'arrow_upward' }).click({ timeout: 5000 });
        await expect(rows(page).first()).toContainText(noteName(N_NOTES - 1), { timeout: 10000 });

        // Leave (in-app) to another list, then come back: the default applies again.
        await page.evaluate(() => { window.location.hash = '#!/main'; });
        await page.waitForTimeout(500);
        await page.evaluate((oid) => { window.location.hash = '#!/list/data.note/' + oid; }, dir.objectId);
        await expect(rows(page).first()).toContainText(noteName(0), { timeout: 15000 });

        // Coming from a /new/ route no longer flips the next list to id DESC (Stephen, 2027-01-01: "Lists still def to
        // sort desc") — not for the same type, and not for another type opened next.
        let log = [];
        page.on('request', (r) => {
            if (r.method() === 'POST' && /\/rest\/model\/search$/.test(r.url())) {
                try { let b = JSON.parse(r.postData()); log.push(b.type + ' ' + JSON.stringify(b.sort)); } catch (e) { /* not JSON */ }
            }
        });
        await page.evaluate((oid) => { window.location.hash = '#!/new/data.note/' + oid; }, dir.objectId);
        await page.waitForTimeout(1500);
        await page.evaluate((oid) => { window.location.hash = '#!/list/data.note/' + oid; }, dir.objectId);
        await expect(rows(page).first()).toContainText(noteName(0), { timeout: 15000 });
        await page.evaluate((oid) => { window.location.hash = '#!/new/data.note/' + oid; }, dir.objectId);
        await page.waitForTimeout(1500);
        let ctx = await newCtx();
        await loginCtx(ctx, shared);
        let tags = await ensurePath(ctx, 'auth.group', 'data', '~/Tags');
        await ctx.dispose();
        await page.evaluate((oid) => { window.location.hash = '#!/list/data.tag/' + oid; }, tags.objectId);
        await expect.poll(() => log.filter((l) => l.startsWith('data.tag')).length, { timeout: 15000 }).toBeGreaterThan(0);
        expect(log.filter((l) => l.includes('descending')), 'no list query sorted descending: ' + log.join(' ; ')).toEqual([]);
    });

    test('UAT 6: page size select changes rows per page, is remembered across a reload', async ({ page }) => {
        await page.goto('/#!/list/data.note/' + dir.objectId);
        await expect(rows(page)).toHaveCount(10, { timeout: 15000 });
        let sel = page.locator('[data-testid="list-page-size"]');
        await expect(sel).toHaveValue('10');
        await sel.selectOption('25');
        await expect(rows(page)).toHaveCount(N_NOTES, { timeout: 15000 });
        expect(page.url()).toContain('recordCount=25');
        expect(await page.evaluate(() => localStorage.getItem('am7.listPageSize'))).toBe('25');

        // Fresh load without recordCount in the route: the saved size applies.
        await page.goto('/#!/list/data.note/' + dir.objectId);
        await page.reload();
        await expect(page.locator('[data-testid="list-page-size"]')).toHaveValue('25', { timeout: 15000 });
        await expect(rows(page)).toHaveCount(N_NOTES, { timeout: 15000 });

        await page.locator('[data-testid="list-page-size"]').selectOption('10');
        await expect(rows(page)).toHaveCount(10, { timeout: 15000 });
    });

    test('UAT 6: a run started from page 2 queues behind page 1\'s run instead of running beside it', async ({ page }) => {
        let gate = await holdVectorize(page);
        await page.goto('/#!/list/data.note/' + dir.objectId);
        await expect(rows(page)).toHaveCount(10, { timeout: 15000 });
        await runEmbeddingsFromList(page);                   // page 1: 10 notes
        await expect(runCards(page)).toHaveCount(1);
        await expect(runCards(page).first()).toHaveAttribute('data-phase', 'running');

        await page.locator('.result-nav .page', { hasText: /^2$/ }).first().click();
        await expect(rows(page)).toHaveCount(N_NOTES - 10, { timeout: 15000 });
        await runEmbeddingsFromList(page);                   // page 2: 4 notes
        await expect(runCards(page)).toHaveCount(2);
        let second = runCards(page).nth(1);
        await expect(second).toHaveAttribute('data-phase', 'queued');
        await expect(second.locator('[data-testid="index-run-queued"]')).toContainText('Queued');
        // While the first is running, nothing of the second has started.
        expect(await second.locator('td[data-status="running"], td[data-status="done"]').count()).toBe(0);
        // Exactly one embeddings call is in flight across both runs.
        expect(await dock(page).locator('td[data-status="running"]').count()).toBe(1);
        gate.release();

        await expect(runCards(page).first()).toHaveAttribute('data-phase', 'done', { timeout: 180000 });
        await expect(second).toHaveAttribute('data-phase', 'done', { timeout: 120000 });
        await expect(dock(page).locator('td[data-step="embeddings"][data-status="done"]')).toHaveCount(N_NOTES);
        await page.locator('[data-testid="index-run-clear"]').click();
        await expect(dock(page)).toHaveCount(0);
    });

    test('UAT 6: runs survive F5 — the dock comes back and the run carries on to the end', async ({ page }) => {
        await slowVectorize(page, 1500);
        await page.goto('/#!/list/data.note/' + dir.objectId);
        await expect(rows(page)).toHaveCount(10, { timeout: 15000 });
        await runEmbeddingsFromList(page);
        await expect(dock(page).locator('td[data-step="embeddings"][data-status="done"]').first()).toBeVisible({ timeout: 60000 });
        let before = await dock(page).locator('td[data-step="embeddings"][data-status="done"]').count();
        expect(before).toBeLessThan(10); // reloading mid-run, not after it

        await page.reload();
        await expect(dock(page)).toBeVisible({ timeout: 15000 });
        await expect(runCards(page)).toHaveCount(1);
        await expect(runCards(page).first()).toHaveAttribute('data-phase', 'done', { timeout: 180000 });
        // Every step ended: done, or the one embeddings call the reload cut off reported as failed (not re-run).
        expect(await dock(page).locator('td[data-step="embeddings"][data-status="pending"], td[data-step="embeddings"][data-status="running"]').count()).toBe(0);
        let done = await dock(page).locator('td[data-step="embeddings"][data-status="done"]').count();
        let failed = await dock(page).locator('td[data-step="embeddings"][data-status="failed"]').count();
        expect(done + failed).toBe(10);
        expect(done).toBeGreaterThan(before);
        expect(failed).toBeLessThanOrEqual(1);
        if (failed) await expect(dock(page)).toContainText('interrupted by a page reload');
        // A finished run is saved too: after another reload it is still listed until dismissed.
        await page.reload();
        await expect(runCards(page).first()).toHaveAttribute('data-phase', 'done', { timeout: 15000 });
        await page.locator('[data-testid="index-run-clear"]').click();
        await expect(dock(page)).toHaveCount(0);
        expect(await page.evaluate(() => localStorage.getItem('am7.indexRuns'))).toBeNull();
    });
});

test.describe('UAT 6 — reload during a summary job reattaches to it (live LLM)', () => {
    test.skip(process.env.CONTENT_INDEX_E2E !== '1', 'Gated behind CONTENT_INDEX_E2E=1 (real LLM; run with --workers=1)');

    let shared, note, chatConfigName;

    test.beforeAll(async ({ request }) => {
        shared = await ensureSharedTestUser(null);
        let ctx = await newCtx();
        await loginCtx(ctx, shared);
        note = await createNote(ctx, '~/Notes', 'uat6-summary-' + SFX,
            'Marla Venn keeps the lighthouse on Corran Point. Every winter she logs the ships that pass, and in the year '
            + 'of the long storm she logged a vessel called the Halcyon that never reached port. Her brother Teodor, a harbor '
            + 'clerk in Vell, found the manifest in a sealed drawer: forty barrels of lamp oil and one passenger listed only as the surveyor.');
        await ctx.dispose();
        chatConfigName = await ensureChatConfig(request, null);
    });

    test.afterAll(async () => {
        let ctx = await newCtx();
        await loginCtx(ctx, shared);
        if (note && note.objectId) await deleteObject(ctx, 'data.note', note.objectId);
        await ctx.dispose();
    });

    test.beforeEach(async ({ page }) => { await attachSharedSession(page, shared); });

    test('summary job survives F5', async ({ page }) => {
        await page.goto('/#!/view/data.note/' + note.objectId);
        await expect(hubButton(page)).toBeVisible({ timeout: 15000 });
        await hubButton(page).click();
        await page.locator('[data-testid="content-index-embeddings"]').click();   // off
        await page.locator('[data-testid="content-index-summary"]').click();      // on
        const cfgField = page.locator('[data-testid="content-index-chatconfig"]');
        await expect(cfgField).not.toContainText('Resolving', { timeout: 15000 });
        await cfgField.click();
        const overlay = page.locator('.am7-picker-overlay');
        await expect(overlay).toBeVisible({ timeout: 15000 });
        // Filter by name: the shared user's ~/Chat can hold more configs than one picker page (name-ascending).
        const filterBox = overlay.locator('#listFilter');
        await filterBox.waitFor({ state: 'visible', timeout: 15000 });
        await filterBox.fill(chatConfigName);
        await filterBox.press('Enter');
        const row = overlay.locator('tr.tabular-row', { hasText: chatConfigName });
        await expect(row).toBeVisible({ timeout: 20000 });
        await row.click();
        await overlay.locator('button:has(span:text-is("check"))').first().click();
        await expect(cfgField).toContainText(chatConfigName);
        await page.locator('[data-testid="content-index-run"]').click();

        // Wait until the job id is saved, then reload while the job runs.
        await expect.poll(async () => page.evaluate(() => {
            let r = JSON.parse(localStorage.getItem('am7.indexRuns') || '[]')[0];
            return r && r.current && r.current.jobId ? r.current.jobId : null;
        }), { timeout: 60000 }).not.toBeNull();
        let jobId = await page.evaluate(() => JSON.parse(localStorage.getItem('am7.indexRuns'))[0].current.jobId);
        await page.reload();
        await expect(runCards(page)).toHaveCount(1, { timeout: 15000 });
        await expect(dock(page).locator('td[data-step="summary"]')).toHaveAttribute('data-status', 'done', { timeout: 600000 });
        // It was the same server job, not a second submit.
        let ctx = await newCtx();
        await loginCtx(ctx, shared);
        let jr = await ctx.get(REST + '/job/' + jobId);
        expect(jr.ok()).toBeTruthy();
        let job = await jr.json();
        expect(String(job.status).toLowerCase()).toBe('completed');
        await ctx.dispose();
    });
});
