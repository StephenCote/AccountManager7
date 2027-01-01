/**
 * Embeddings, Summary & PageIndex dialog (workflows/contentIndex.js) — live tests against the running
 * stack. Shared persistent test user only (ensureSharedTestUser — NEVER admin).
 *
 *  1. REST contract of POST /rest/vector/summarize/document/{type}/{objectId} that needs no LLM call
 *     (bad body → 400, unknown document → 404, unknown chat config → 404).
 *  2. UI wiring + the embeddings step (embedding service, no LLM): object-page command opens the dialog with
 *     all three steps and the library default chat config; an embeddings-only run completes; the list
 *     toolbar opens the same dialog over the page when nothing is selected.
 *  3. Embeddings + summary on one note with a picked working chat config, real LLM. GATED behind CONTENT_INDEX_E2E=1, single worker:
 *       CONTENT_INDEX_E2E=1 PLAYWRIGHT_BASE_URL=https://127.0.0.1:9443 \
 *         npx playwright test e2e/contentIndex.spec.js --workers=1 --project=chromium
 */
import { test, expect } from '@playwright/test';
import { request as pwRequest } from '@playwright/test';
import { ensureSharedTestUser, createNote, ensurePath, ensureChatConfig, requireServices } from './helpers/api.js';

const BASE_URL = process.env.PLAYWRIGHT_BASE_URL || 'https://localhost:8899';
const REST = BASE_URL + '/AccountManagerService7/rest';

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
const isOn = (page, step) => page.locator('[data-testid="content-index-' + step + '"]');
const stepCell = (page, step) => page.locator('[data-testid="content-index-row"] td[data-step="' + step + '"]').first();

async function openNoteDialog(page, note) {
    await page.goto('/#!/view/data.note/' + note.objectId);
    await page.waitForFunction(() => window.location.hash.includes('/view/data.note/'), { timeout: 15000 });
    await expect(hubButton(page)).toBeVisible({ timeout: 15000 });
    await hubButton(page).click();
    await expect(page.locator('[data-testid="content-index-dialog"]')).toBeVisible({ timeout: 5000 });
}

test.describe('Content index — summarize/document REST contract (no LLM)', () => {
    let shared, note;

    test.beforeAll(async () => {
        shared = await ensureSharedTestUser(null);
        let ctx = await newCtx();
        await loginCtx(ctx, shared);
        note = await createNote(ctx, '~/Notes', 'contentIndexRest-' + Date.now(), 'Fixture for the summarize/document REST contract.');
        await ctx.dispose();
    });

    test('bad body 400, unknown document 404, unknown chat config 404', async () => {
        expect(note && note.objectId, 'note fixture').toBeTruthy();
        let ctx = await newCtx();
        await loginCtx(ctx, shared);
        let url = (oid) => REST + '/vector/summarize/document/data.note/' + oid + '?async=true';

        let bad = await ctx.post(url(note.objectId), { data: { chunkType: 'PARAGRAPH' } });
        expect(bad.status()).toBe(400);

        let missing = await ctx.post(url('00000000-0000-0000-0000-000000000000'), { data: {} });
        expect(missing.status()).toBe(404);

        let noCfg = await ctx.post(url(note.objectId), { data: { chatConfigName: 'no-such-config-' + Date.now() } });
        expect(noCfg.status()).toBe(404);
        expect((await noCfg.json()).error).toContain('Chat config not found');
        await ctx.dispose();
    });
});

test.describe('Content index dialog — wiring + embeddings step (no LLM)', () => {
    let shared, note, notesDir;

    test.beforeAll(async () => {
        shared = await ensureSharedTestUser(null);
        let ctx = await newCtx();
        await loginCtx(ctx, shared);
        note = await createNote(ctx, '~/Notes', 'contentIndexUi-' + Date.now(),
            'Marla Venn keeps the lighthouse on Corran Point and logs every ship that passes in winter.');
        notesDir = await ensurePath(ctx, 'auth.group', 'data', '~/Notes');
        await ctx.dispose();
    });

    test.beforeEach(async ({ page }) => { await attachSharedSession(page, shared); });

    test('object page: dialog offers all three steps with the library default chat config; embeddings-only run completes', async ({ page }) => {
        await requireServices(test, ['embedding']);
        expect(note && note.objectId, 'note fixture').toBeTruthy();
        await openNoteDialog(page, note);

        for (const s of ['embeddings', 'summary', 'pageIndex']) {
            await expect(isOn(page, s)).toBeVisible();
            await expect(isOn(page, s)).toHaveAttribute('role', 'switch');
        }
        // Layout, measured in ONE frame (the dialog animates in, so separate boundingBox() calls can each catch a
        // different animation step): the three switches share a row; Chunk Type and Chunk Size have the same top
        // and the same height.
        let geo = await page.evaluate(() => {
            const r = (id) => document.querySelector('[data-testid="' + id + '"]').getBoundingClientRect();
            return {
                tops: ['embeddings', 'summary', 'pageIndex'].map(s => Math.round(r('content-index-' + s).top)),
                ct: r('content-index-chunktype'), cs: r('content-index-chunksize')
            };
        });
        expect(new Set(geo.tops).size, 'switches share one row: ' + geo.tops.join(',')).toBe(1);
        expect(Math.round(geo.cs.top), 'chunk size top vs chunk type top').toBe(Math.round(geo.ct.top));
        expect(Math.round(geo.cs.height), 'chunk size height vs chunk type height').toBe(Math.round(geo.ct.height));
        await expect(isOn(page, 'embeddings')).toHaveAttribute('aria-checked', 'true');
        await expect(isOn(page, 'summary')).toHaveAttribute('aria-checked', 'false');

        // The chat config is always shown: disabled while Summary is off, enabled when it is on, and it resolves the
        // library default (contentAnalysis first). Toggling Summary does not resize the dialog.
        let dlg = page.locator('[data-testid="content-index-dialog"]');
        let cfg = page.locator('[data-testid="content-index-chatconfig"]');
        await expect(cfg).toBeVisible();
        await expect(cfg).toHaveAttribute('aria-disabled', 'true');
        await expect(cfg).not.toContainText('Resolving', { timeout: 15000 });
        await expect(cfg).toContainText(/contentAnalysis|generalChat/);
        let h0 = Math.round((await dlg.boundingBox()).height);
        await isOn(page, 'summary').click();
        await expect(isOn(page, 'summary')).toHaveAttribute('aria-checked', 'true');
        await expect(cfg).not.toHaveAttribute('aria-disabled', 'true');
        expect(Math.round((await dlg.boundingBox()).height), 'dialog height unchanged by turning Summary on').toBe(h0);
        await isOn(page, 'summary').click();
        await expect(cfg).toHaveAttribute('aria-disabled', 'true');

        // Run hands the run to the page dock and closes the modal at once, so the page stays usable while it runs.
        await page.locator('[data-testid="content-index-run"]').click();
        await expect(page.locator('[data-testid="content-index-dialog"]')).toHaveCount(0);
        let dock = page.locator('[data-testid="index-run-dock"]');
        await expect(dock).toBeVisible();
        await expect(dock.locator('[data-testid="content-index-row"]').first()).toBeVisible({ timeout: 10000 });
        await expect(stepCell(page, 'embeddings')).toHaveAttribute('data-status', 'done', { timeout: 60000 });
        await expect(page.locator('text=Indexing complete for')).toBeVisible({ timeout: 10000 });
        await expect(dock.locator('[data-testid="index-run"]').first()).toHaveAttribute('data-phase', 'done');
        await expect(page.locator('[data-testid="content-index-row"] td[data-step="summary"]')).toHaveCount(0);
        // The run follows the user around (in-app navigation, no reload) and is listed in App > LLM Debug too.
        await page.evaluate(() => { window.location.hash = '#!/app'; });
        let dbg = page.locator('[data-testid="llm-debug-index-runs"]');
        await expect(dbg).toBeVisible({ timeout: 10000 });
        await expect(dbg.locator('td[data-step="embeddings"]').first()).toHaveAttribute('data-status', 'done');
        await expect(dock).toBeVisible();
        await dock.locator('[data-testid="index-run-dismiss"]').click();
        await expect(dock).toHaveCount(0);
        await expect(dbg).toHaveCount(0);
    });

    test('PageIndex tab Build Index opens the same dialog with only PageIndex checked', async ({ page }) => {
        expect(note && note.objectId, 'note fixture').toBeTruthy();
        await page.goto('/#!/view/data.note/' + note.objectId);
        await page.locator('button:has-text("PageIndex")').click();
        await page.locator('button:has-text("Build Index")').click();
        await expect(page.locator('[data-testid="content-index-dialog"]')).toBeVisible({ timeout: 5000 });
        await expect(isOn(page, 'pageIndex')).toHaveAttribute('aria-checked', 'true');
        await expect(isOn(page, 'embeddings')).toHaveAttribute('aria-checked', 'false');
        await expect(isOn(page, 'summary')).toHaveAttribute('aria-checked', 'false');
        await page.locator('.am7-dialog-footer button:has-text("Cancel")').click();
        await expect(page.locator('[data-testid="content-index-dialog"]')).toHaveCount(0);
        await expect(page.getByText('No PageIndex has been built for this document yet.')).toBeVisible();
    });

    test('list page: toolbar button opens the dialog over the whole page when no row is selected', async ({ page }) => {
        expect(notesDir && notesDir.objectId, '~/Notes directory').toBeTruthy();
        await page.goto('/#!/list/data.note/' + notesDir.objectId);
        await expect(hubButton(page)).toBeVisible({ timeout: 15000 });
        // The button is inactive until the page has rows (this run's fixture guarantees at least one, though with
        // many notes it need not be on page 1).
        await expect(hubButton(page)).not.toHaveClass(/inactive/, { timeout: 15000 });
        await hubButton(page).click();
        let dlg = page.locator('[data-testid="content-index-dialog"]');
        await expect(dlg).toBeVisible({ timeout: 5000 });
        await expect(dlg).toContainText('every object on this page');
        await page.locator('.am7-dialog-footer button:has-text("Cancel")').click();
        await expect(dlg).toHaveCount(0);
    });
});

/**
 * Live LLM: embeddings + summary through the dialog, with a working chat config picked through the real
 * ObjectPicker (ensureChatConfig — the route resolveChatRoute picked, see the [e2e-llm] line). The summary
 * must land where chat attach reads it (ChatUtil.getSummary: ~/Notes/Summaries/"<schema> <name> - Summary"),
 * and a second run must replace it. PageIndex is not part of this test: it always uses the library
 * contentAnalysis config, whose connection may be off on a given stack (pageIndex.spec.js covers the build).
 */
test.describe('Content index dialog — embeddings + summary (live LLM)', () => {
    test.skip(process.env.CONTENT_INDEX_E2E !== '1', 'Gated behind CONTENT_INDEX_E2E=1 (real LLM; run with --workers=1)');

    let shared, note, noteName, chatConfigName;

    test.beforeAll(async ({ request }) => {
        shared = await ensureSharedTestUser(null);
        let ctx = await newCtx();
        await loginCtx(ctx, shared);
        noteName = 'contentIndexAll-' + Date.now();
        note = await createNote(ctx, '~/Notes', noteName,
            'Marla Venn keeps the lighthouse on Corran Point. Every winter she logs the ships that pass, and in the year '
            + 'of the long storm she logged a vessel called the Halcyon that never reached port. Her brother Teodor, a harbor '
            + 'clerk in Vell, found the manifest in a sealed drawer: forty barrels of lamp oil, two crates of brass fittings and '
            + 'one passenger listed only as the surveyor. They conclude he left the ship at the Corran shoals the night before it vanished.');
        await ctx.dispose();
        chatConfigName = await ensureChatConfig(request, null);
    });

    test.beforeEach(async ({ page }) => { await attachSharedSession(page, shared); });

    async function pickChatConfig(page, configName) {
        const cfgField = page.locator('[data-testid="content-index-chatconfig"]');
        await expect(cfgField).not.toContainText('Resolving', { timeout: 15000 });
        await cfgField.click();
        const overlay = page.locator('.am7-picker-overlay');
        await expect(overlay).toBeVisible({ timeout: 15000 });
        await expect(overlay.locator('h3')).toHaveText('Select Chat Config');
        // Filter by name: the shared user's ~/Chat can hold more configs than one picker page (name-ascending).
        const filterBox = overlay.locator('#listFilter');
        await filterBox.waitFor({ state: 'visible', timeout: 15000 });
        await filterBox.fill(configName);
        await filterBox.press('Enter');
        const row = overlay.locator('tr.tabular-row', { hasText: configName });
        await expect(row, 'picker lists ~/Chat/' + configName).toBeVisible({ timeout: 20000 });
        await row.click();
        await overlay.locator('button:has(span:text-is("check"))').first().click();
        await expect(overlay).toHaveCount(0, { timeout: 10000 });
        await expect(cfgField).toContainText(configName);
    }

    /// Summary notes live in ~/Notes/Summaries (ChatUtil.notePath). Query that directory by its numeric
    /// groupId + organizationId (the create response of the note fixture carries no organizationId).
    async function findSummary() {
        let ctx = await newCtx();
        await loginCtx(ctx, shared);
        let dir = await ensurePath(ctx, 'auth.group', 'data', '~/Notes/Summaries');
        expect(dir && dir.id, '~/Notes/Summaries directory').toBeTruthy();
        let sr = await ctx.post(REST + '/model/search', {
            data: {
                schema: 'io.query', type: 'data.note', cache: false, request: ['id', 'objectId', 'name', 'text'],
                fields: [
                    { name: 'organizationId', comparator: 'EQUALS', value: Number(dir.organizationId) },
                    { name: 'groupId', comparator: 'EQUALS', value: Number(dir.id) },
                    { name: 'name', comparator: 'EQUALS', value: 'data.note ' + noteName + ' - Summary' }
                ]
            }
        });
        expect(sr.ok(), 'summary search HTTP ' + sr.status()).toBeTruthy();
        let raw = await sr.text();
        await ctx.dispose();
        let body = raw ? JSON.parse(raw) : null;
        return (body && body.results) || [];
    }

    async function runEmbeddingsAndSummary(page) {
        await openNoteDialog(page, note);
        await isOn(page, 'summary').click();
        await expect(isOn(page, 'summary')).toHaveAttribute('aria-checked', 'true');
        await pickChatConfig(page, chatConfigName);
        await page.locator('[data-testid="content-index-run"]').click();
        await expect(stepCell(page, 'embeddings')).toHaveAttribute('data-status', 'done', { timeout: 60000 });
        await expect(stepCell(page, 'summary')).toHaveAttribute('data-status', /^(done|failed)$/, { timeout: 420000 });
        let progress = await page.locator('[data-testid="content-index-progress"]').innerText();
        await expect(stepCell(page, 'summary'), progress).toHaveAttribute('data-status', 'done');
        await expect(page.locator('text=Indexing complete for').first()).toBeVisible({ timeout: 10000 });
        await page.locator('[data-testid="index-run-dismiss"]').click();
    }

    test('embeddings then summary; the summary note is created, and a second run replaces it', async ({ page }) => {
        await requireServices(test, ['llm', 'embedding']);
        test.setTimeout(900000);
        expect(note && note.objectId, 'note fixture').toBeTruthy();
        expect(chatConfigName, 'ensureChatConfig').toBeTruthy();

        await runEmbeddingsAndSummary(page);
        let first = await findSummary();
        expect(first.length, 'exactly one summary note after the first run').toBe(1);
        expect(first[0].text).toContain('Summary of data.note ' + noteName);
        expect(first[0].text).not.toContain('[summary-pending]');

        await runEmbeddingsAndSummary(page);
        let second = await findSummary();
        expect(second.length, 'still exactly one summary note after re-summarizing').toBe(1);
        expect(second[0].objectId, 're-summarize replaces the note').not.toBe(first[0].objectId);
    });
});

/**
 * Index status badges (components/contentIndexStatus.js + POST /rest/vector/status), 2026-12-28: list rows and the
 * object toolbar show whether embeddings / a summary / a PageIndex already exist. No LLM — the embeddings step only.
 */
test.describe('Content index status badges (no LLM)', () => {
    let shared, note, dir;

    test.beforeAll(async () => {
        shared = await ensureSharedTestUser(null);
        let ctx = await newCtx();
        await loginCtx(ctx, shared);
        // A fresh folder so the note is certainly on page 1 of the list.
        let path = '~/Notes/IndexBadges-' + Date.now();
        dir = await ensurePath(ctx, 'auth.group', 'data', path);
        note = await createNote(ctx, path, 'indexBadges-' + Date.now(),
            'Ilse Marr takes the Thursday ferry to Osk to read the harbor ledgers in the cold room under the customs house.');
        await ctx.dispose();
    });

    test.beforeEach(async ({ page }) => { await attachSharedSession(page, shared); });

    test('REST: batch status for an own fresh note, null for an unknown id, 400 for a bad body', async () => {
        expect(note && note.objectId, 'note fixture').toBeTruthy();
        let ctx = await newCtx();
        await loginCtx(ctx, shared);
        let unknown = '00000000-0000-0000-0000-000000000000';
        let r = await ctx.post(REST + '/vector/status', { data: [{ type: 'data.note', objectId: note.objectId }, { type: 'data.note', objectId: unknown }] });
        expect(r.status()).toBe(200);
        let body = await r.json();
        expect(body[note.objectId]).toEqual({ embeddings: 0, summary: false, pageIndex: 0 });
        expect(unknown in body).toBe(true);
        expect(body[unknown]).toBeNull();
        let bad = await ctx.post(REST + '/vector/status', { data: { type: 'data.note' } });
        expect(bad.status()).toBe(400);
        await ctx.dispose();
    });

    test('object toolbar badges flip to present after an embeddings run; the list row shows them too', async ({ page }) => {
        await requireServices(test, ['embedding']);
        expect(note && note.objectId, 'note fixture').toBeTruthy();
        let badges = page.locator('[data-testid="index-badges-' + note.objectId + '"]');
        let emb = badges.locator('[data-index-step="embeddings"]');

        await page.goto('/#!/view/data.note/' + note.objectId);
        await expect(badges).toBeVisible({ timeout: 15000 });
        await expect(badges.locator('[data-index-step]')).toHaveCount(3);
        await expect(emb).toHaveAttribute('data-present', 'false', { timeout: 10000 });
        await expect(emb).toHaveAttribute('title', 'No embeddings');
        await expect(badges.locator('[data-index-step="summary"]')).toHaveAttribute('data-present', 'false');
        await expect(badges.locator('[data-index-step="pageIndex"]')).toHaveAttribute('data-present', 'false');

        await hubButton(page).click();
        await expect(page.locator('[data-testid="content-index-dialog"]')).toBeVisible({ timeout: 5000 });
        await page.locator('[data-testid="content-index-run"]').click();
        await expect(stepCell(page, 'embeddings')).toHaveAttribute('data-status', 'done', { timeout: 60000 });
        // The run loop invalidates the object's status; the toolbar badge refetches without a reload.
        await expect(emb).toHaveAttribute('data-present', 'true', { timeout: 10000 });
        await expect(emb).toHaveAttribute('title', /^Embeddings: \d+ chunk\(s\)$/);
        await page.locator('[data-testid="index-run-dismiss"]').first().click();

        await page.goto('/#!/list/data.note/' + dir.objectId);
        let rowBadges = page.locator('tr [data-testid="index-badges-' + note.objectId + '"]');
        await expect(rowBadges).toBeVisible({ timeout: 15000 });
        await expect(rowBadges.locator('[data-index-step="embeddings"]')).toHaveAttribute('data-present', 'true', { timeout: 10000 });
        await expect(rowBadges.locator('[data-index-step="summary"]')).toHaveAttribute('data-present', 'false');
    });
});
