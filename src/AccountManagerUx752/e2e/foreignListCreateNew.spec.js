/**
 * Foreign-list "Create new" — a new member record is created RELATIVE TO THE PARENT and attached on save.
 *
 * Use case (Stephen, 2026-12-02): editing a PictureBook character's apparel and adding a NEW wearable must
 * put the wearable in the book world's Wearables group, not the acting user's ~/Wearables. The picker "+"
 * only adds existing records (and already LANDS on the world group, KI-35); the "Create new" button
 * (views/object.js renderMemberListField, data-testid ml-create-new-<field>) resolves the container with
 * picker.resolveParentContainer, routes to /new/<type>/<groupObjectId>, and on save attaches the record
 * via the member route and returns to the parent.
 *
 * Real UI against the live backend as the shared test user (never admin). Fixtures are persistent and
 * idempotent: one standalone book (POST /olio/picture-book/chapter, slug e2e-parent-relative-new — no LLM),
 * one apparel in that book world's Apparel group, and one apparel in the user's own ~/Apparel. Every
 * wearable a test creates is detached and deleted in finally.
 *
 *   PLAYWRIGHT_BASE_URL=https://127.0.0.1:9443 npx playwright test e2e/foreignListCreateNew.spec.js \
 *     --workers=1 --project=chromium --retries=0
 * (The Docker image serves a baked dist — `npx vite build` + `docker cp ./dist/. am7test-am7-1:/opt/ux752/dist/` first.)
 */
import { test, expect } from './helpers/fixtures.js';
import { login, screenshot } from './helpers/auth.js';
import { ensureSharedTestUser, ensurePath } from './helpers/api.js';

const REST = '/AccountManagerService7/rest';
const BOOK_SLUG = 'e2e-parent-relative-new';
const WORLD_APPAREL = 'e2e-prnew-apparel';
const HOME_APPAREL = 'e2e-prnew-home-apparel';
const NAME_INPUT = 'input[name="name"]';
const SAVE_BTN = 'button:has(span.material-symbols-outlined:text("save"))';
const CANCEL_BTN = 'button:has(span.material-symbols-outlined:text("cancel"))';

async function json(resp, what) {
    expect(resp.ok(), what + ' -> HTTP ' + resp.status()).toBeTruthy();
    const t = await resp.text();
    return t ? JSON.parse(t) : null;
}

async function search(api, type, fields, request) {
    const r = await api.post(REST + '/model/search', { data: {
        schema: 'io.query', type, cache: false, startRecord: 0, recordCount: 50,
        request: request || ['id', 'objectId', 'name', 'groupId', 'groupPath'],
        fields: fields.map(f => ({ name: f[0], comparator: 'equals', value: f[1] }))
    } });
    const j = await json(r, 'search ' + type);
    const rows = (j && j.results) || [];
    if (rows.length && rows[0].schema) rows.forEach(x => { if (!x.schema) x.schema = rows[0].schema; });
    return rows;
}

/** Get-or-create the fixture apparel `name` in group `grp` ({id, path}). */
async function ensureApparel(api, orgId, grp, name) {
    let rows = await search(api, 'olio.apparel', [['organizationId', orgId], ['groupId', grp.id], ['name', name]]);
    if (rows.length) return rows[0];
    await json(await api.post(REST + '/model', { data: { schema: 'olio.apparel', name, groupId: grp.id, groupPath: grp.path } }),
        'create apparel ' + name);
    rows = await search(api, 'olio.apparel', [['organizationId', orgId], ['groupId', grp.id], ['name', name]]);
    expect(rows.length, 'fixture apparel ' + name + ' readable after create').toBe(1);
    return rows[0];
}

async function wearableMemberIds(api, orgId, apparelOid) {
    const rows = await search(api, 'olio.apparel', [['organizationId', orgId], ['objectId', apparelOid]], ['id', 'objectId', 'wearables']);
    expect(rows.length, 'apparel readable').toBe(1);
    return (rows[0].wearables || []).map(w => w.objectId);
}

async function removeWearable(api, apparelOid, wearableOid) {
    await api.get(REST + '/authorization/olio.apparel/' + apparelOid + '/member/null/olio.wearable/' + wearableOid + '/false');
    await api.delete(REST + '/model/olio.wearable/' + wearableOid);
}

/** Click "Create new" on the apparel's wearables list and return the /new route it navigated to. */
async function clickCreateNew(page, apparelOid) {
    await page.goto('/#!/view/olio.apparel/' + apparelOid);
    const btn = page.locator('[data-testid="ml-create-new-wearables"]');
    await expect(btn).toBeVisible({ timeout: 30000 });
    await btn.click();
    await page.waitForFunction(() => window.location.hash.includes('/new/olio.wearable/'), { timeout: 15000 });
    await expect(page.locator(NAME_INPUT).first()).toBeVisible({ timeout: 30000 });
    return (await page.evaluate(() => window.location.hash)).split('?')[0];
}

async function fillAndSave(page, name) {
    await page.locator(NAME_INPUT).first().fill(name);
    await page.locator(SAVE_BTN).first().click();
}

test.describe('Foreign-list Create new (parent-relative container)', () => {
    let shared;
    let fx = {};

    test.beforeAll(async ({ request }) => {
        shared = await ensureSharedTestUser(request);
        expect(shared.user && shared.user.objectId, 'shared test user must exist').toBeTruthy();
    });

    // The fixture apparel are owned by the shared user. Left in the book world, worldGroupPicker.e2e.spec.js
    // discovers e2e-prnew-apparel as its "book-world apparel" and fails its premise that the apparel is
    // Olio-principal-owned (measured 2026-12-02). So they are deleted after the run; the book (no apparel
    // once these are gone) is kept and reused.
    test.afterAll(async ({ request }) => {
        const login = await request.post(REST + '/login', { data: { schema: 'auth.credential', organizationPath: '/Development',
            name: shared.testUserName, credential: Buffer.from(shared.testPassword).toString('base64'), type: 'hashed_password' } });
        expect(login.ok(), 'afterAll login').toBeTruthy();
        for (const a of [fx.worldApparel, fx.homeApparel]) {
            if (a && a.objectId) {
                const r = await request.delete(REST + '/model/olio.apparel/' + a.objectId);
                expect(r.ok(), 'delete fixture apparel ' + a.objectId).toBeTruthy();
            }
        }
    });

    test.beforeEach(async ({ page }) => {
        await login(page, { user: shared.testUserName, password: shared.testPassword });
        const api = page.request;
        if (fx.worldApparel) return;
        const me = await json(await api.get(REST + '/principal/'), 'principal');
        fx.orgId = me.organizationId;

        let books = await search(api, 'olio.pb.book', [['organizationId', me.organizationId], ['slug', BOOK_SLUG]], ['id', 'objectId', 'slug', 'world']);
        if (!books.length) {
            await json(await api.post(REST + '/olio/picture-book/chapter', { data: { slug: BOOK_SLUG, title: 'E2E parent-relative new' } }), 'create chapter');
            books = await search(api, 'olio.pb.book', [['organizationId', me.organizationId], ['slug', BOOK_SLUG]], ['id', 'objectId', 'slug', 'world']);
        }
        expect(books.length && books[0].world && books[0].world.objectId, 'fixture book with a world').toBeTruthy();
        const world = await json(await api.get(REST + '/model/olio.world/' + books[0].world.objectId + '/full'), 'world /full');
        expect(world.apparel && world.wearables, 'world carries Apparel/Wearables groups').toBeTruthy();
        fx.worldWearables = world.wearables;
        fx.worldOid = books[0].world.objectId;
        fx.worldApparel = await ensureApparel(api, fx.orgId, world.apparel, WORLD_APPAREL);

        const homeApparelGrp = await ensurePath(api, 'auth.group', 'data', '~/Apparel');
        const homeWearablesGrp = await ensurePath(api, 'auth.group', 'data', '~/Wearables');
        expect(homeApparelGrp && homeApparelGrp.objectId && homeWearablesGrp && homeWearablesGrp.objectId, 'home groups').toBeTruthy();
        fx.homeWearables = homeWearablesGrp;
        fx.homeApparel = await ensureApparel(api, fx.orgId, homeApparelGrp, HOME_APPAREL);
        console.log('[fx] world wearables ' + fx.worldWearables.objectId + ' ' + fx.worldWearables.path
            + ' | world apparel ' + fx.worldApparel.objectId + ' ' + fx.worldApparel.groupPath
            + ' | home wearables ' + fx.homeWearables.objectId + ' ' + fx.homeWearables.path
            + ' | home apparel ' + fx.homeApparel.objectId + ' ' + fx.homeApparel.groupPath);
    });

    test('world apparel: new wearable is created in the world Wearables group and attached', async ({ page }) => {
        const api = page.request;
        const name = 'e2e-prnew-wearable-' + Date.now();
        let createdOid = null;
        try {
            const hash = await clickCreateNew(page, fx.worldApparel.objectId);
            expect(hash).toBe('#!/new/olio.wearable/' + fx.worldWearables.objectId);

            await fillAndSave(page, name);
            await page.waitForFunction((oid) => window.location.hash.includes('/view/olio.apparel/' + oid),
                fx.worldApparel.objectId, { timeout: 30000 });
            await expect(page.locator('.toast-box:has-text("Added ' + name + ' to wearables")').first()).toBeVisible({ timeout: 15000 });
            // The parent's wearables list re-queried and shows the new member.
            await expect(page.getByText(name, { exact: true }).first()).toBeVisible({ timeout: 30000 });
            await screenshot(page, 'foreign-list-create-new-world');

            const rows = await search(api, 'olio.wearable', [['organizationId', fx.orgId], ['name', name]]);
            expect(rows.length, 'created wearable readable').toBe(1);
            createdOid = rows[0].objectId;
            expect(rows[0].groupPath).toBe(fx.worldWearables.path);
            expect(rows[0].groupId).toBe(fx.worldWearables.id);
            expect(await wearableMemberIds(api, fx.orgId, fx.worldApparel.objectId)).toContain(createdOid);
        } finally {
            if (!createdOid) {
                const rows = await search(api, 'olio.wearable', [['organizationId', fx.orgId], ['name', name]]);
                if (rows.length) createdOid = rows[0].objectId;
            }
            if (createdOid) await removeWearable(api, fx.worldApparel.objectId, createdOid);
        }
    });

    test('cancel drops the pending attach: a later create in the same group is not attached', async ({ page }) => {
        const api = page.request;
        const name = 'e2e-prnew-unattached-' + Date.now();
        let createdOid = null;
        try {
            const hash = await clickCreateNew(page, fx.worldApparel.objectId);
            await page.locator(CANCEL_BTN).first().click();
            await page.waitForFunction((oid) => window.location.hash.includes('/view/olio.apparel/' + oid),
                fx.worldApparel.objectId, { timeout: 15000 });

            // Same /new route, reached directly — must behave as a plain create (route to the new record).
            await page.goto('/' + hash);
            await expect(page.locator(NAME_INPUT).first()).toBeVisible({ timeout: 30000 });
            await fillAndSave(page, name);
            await page.waitForFunction(() => window.location.hash.includes('/view/olio.wearable/'), { timeout: 30000 });

            const rows = await search(api, 'olio.wearable', [['organizationId', fx.orgId], ['name', name]]);
            expect(rows.length, 'created wearable readable').toBe(1);
            createdOid = rows[0].objectId;
            expect(rows[0].groupPath).toBe(fx.worldWearables.path);
            expect(await wearableMemberIds(api, fx.orgId, fx.worldApparel.objectId)).not.toContain(createdOid);
        } finally {
            if (!createdOid) {
                const rows = await search(api, 'olio.wearable', [['organizationId', fx.orgId], ['name', name]]);
                if (rows.length) createdOid = rows[0].objectId;
            }
            if (createdOid) await removeWearable(api, fx.worldApparel.objectId, createdOid);
        }
    });

    // Reported 2026-12-02: a Quality created from a world Wearable's qualities list went to ~/Qualities.
    // Not one of the two WORLD_GROUP_PICKERS pairs — the create path now uses the world sibling group for
    // any field whose world group exists. olio.quality has no name field, so the new record is found by
    // diffing the wearable's qualities before and after.
    test('world wearable: new quality is created in the world Qualities group and attached', async ({ page }) => {
        const api = page.request;
        let wearableOid = null;
        let createdOid = null;
        try {
            const world = await json(await api.get(REST + '/model/olio.world/' + fx.worldOid + '/full'), 'world /full');
            expect(world.qualities && world.qualities.objectId, 'world carries a Qualities group').toBeTruthy();
            const wname = 'e2e-prnew-qwearable-' + Date.now();
            await json(await api.post(REST + '/model', { data: { schema: 'olio.wearable', name: wname,
                groupId: fx.worldWearables.id, groupPath: fx.worldWearables.path } }), 'create world wearable');
            const wrows = await search(api, 'olio.wearable', [['organizationId', fx.orgId], ['groupId', fx.worldWearables.id], ['name', wname]]);
            expect(wrows.length, 'world wearable readable').toBe(1);
            wearableOid = wrows[0].objectId;

            const qualityIds = async () => {
                const r = await search(api, 'olio.wearable', [['organizationId', fx.orgId], ['objectId', wearableOid]], ['id', 'objectId', 'qualities']);
                expect(r.length, 'wearable readable').toBe(1);
                return (r[0].qualities || []).map(q => q.objectId);
            };
            const before = await qualityIds();

            await page.goto('/#!/view/olio.wearable/' + wearableOid);
            const btn = page.locator('[data-testid="ml-create-new-qualities"]');
            await expect(btn).toBeVisible({ timeout: 30000 });
            await btn.click();
            await page.waitForFunction(() => window.location.hash.includes('/new/olio.quality/'), { timeout: 15000 });
            const hash = (await page.evaluate(() => window.location.hash)).split('?')[0];
            expect(hash).toBe('#!/new/olio.quality/' + world.qualities.objectId);

            // The editor refuses to save an untouched new record ("No changes detected"), and a quality has
            // no name to fill, so set a dimension.
            await expect(page.locator('input[name="width"]').first()).toBeVisible({ timeout: 30000 });
            await page.locator('input[name="width"]').first().fill('2');
            await page.locator(SAVE_BTN).first().click();
            await page.waitForFunction((oid) => window.location.hash.includes('/view/olio.wearable/' + oid), wearableOid, { timeout: 30000 });
            await screenshot(page, 'foreign-list-create-new-world-quality');

            const added = (await qualityIds()).filter(id => before.indexOf(id) === -1);
            expect(added.length, 'exactly one new quality attached').toBe(1);
            createdOid = added[0];
            const q = await search(api, 'olio.quality', [['organizationId', fx.orgId], ['objectId', createdOid]], ['id', 'objectId', 'groupId', 'groupPath']);
            expect(q.length, 'new quality readable').toBe(1);
            expect(q[0].groupPath).toBe(world.qualities.path);
            expect(q[0].groupId).toBe(world.qualities.id);
        } finally {
            if (wearableOid && createdOid) {
                await api.get(REST + '/authorization/olio.wearable/' + wearableOid + '/member/null/olio.quality/' + createdOid + '/false');
                await api.delete(REST + '/model/olio.quality/' + createdOid);
            }
            if (wearableOid) await api.delete(REST + '/model/olio.wearable/' + wearableOid);
        }
    });

    test('non-world apparel: new wearable falls back to the user ~/Wearables group', async ({ page }) => {
        const api = page.request;
        const name = 'e2e-prnew-homewearable-' + Date.now();
        let createdOid = null;
        try {
            const hash = await clickCreateNew(page, fx.homeApparel.objectId);
            expect(hash).toBe('#!/new/olio.wearable/' + fx.homeWearables.objectId);

            await fillAndSave(page, name);
            await page.waitForFunction((oid) => window.location.hash.includes('/view/olio.apparel/' + oid),
                fx.homeApparel.objectId, { timeout: 30000 });
            await expect(page.getByText(name, { exact: true }).first()).toBeVisible({ timeout: 30000 });

            const rows = await search(api, 'olio.wearable', [['organizationId', fx.orgId], ['name', name]]);
            expect(rows.length, 'created wearable readable').toBe(1);
            createdOid = rows[0].objectId;
            expect(rows[0].groupPath).toBe(fx.homeWearables.path);
            expect(await wearableMemberIds(api, fx.orgId, fx.homeApparel.objectId)).toContain(createdOid);
        } finally {
            if (!createdOid) {
                const rows = await search(api, 'olio.wearable', [['organizationId', fx.orgId], ['name', name]]);
                if (rows.length) createdOid = rows[0].objectId;
            }
            if (createdOid) await removeWearable(api, fx.homeApparel.objectId, createdOid);
        }
    });
});
