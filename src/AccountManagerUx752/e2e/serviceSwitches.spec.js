/**
 * Deployment service switches (scratch/service-switches/plan.md) — REST contract + Ux752 behaviour, live.
 *
 * Seven switches (llm, sd, face, tag, voice.tts, voice.stt, embedding), each the boolean `enabled` on a /System
 * /Library/Connections system.connection record, default OFF. This spec:
 *   - REST: GET /rest/system/check/services lists all seven; PUT /rest/system/check/service/{name} toggles one for
 *     a /System administrator only (403 for a /Development administrator and for a plain user, 400 for an unknown
 *     name); /summary reports a switched-off service under `disabled` and never under `degraded`; the report row
 *     reads `disabled` and the report carries `switches`; a gated call answers 503 {reason:"service_disabled"}.
 *   - Ux: Admin > Service Status shows the switch column (enabled for the /System admin, read-only for a
 *     /Development admin), switch-only rows for llm and voice.stt, toggling re-runs the report and disables Test;
 *     the generic connection editor shows `enabled` ("Enabled") on the /System deployment record AND on a per-org
 *     connection (llm is two tiers, Stephen 2026-12-24), and the owner of a per-org connection toggles it and it persists.
 *
 * Actors — never `admin` as a test subject:
 *   - /System administrator: ensureAdminRoleTestUser({org:'/System'}) (e2etest_featadmin in /System, holding
 *     AccountAdministrators). `admin` is used only inside that helper to provision the user.
 *   - /Development administrator: ensureAdminRoleTestUser() (same name, /Development).
 *   - plain user: ensureSharedTestUser().
 *
 * Every switch is snapshotted before the first change and restored in `finally` (per test) and again in afterAll.
 * It changes deployment-global state, so it must run alone:
 *
 *   PLAYWRIGHT_BASE_URL=https://127.0.0.1:9443 npx playwright test e2e/serviceSwitches.spec.js --workers=1 --project=chromium
 *
 * Written 2026-12-24 against the plan's contract; revised the same day after the first run (unknown-name 404 vs 400,
 * task=portrait, two-tier editor). The revised tests have not been run yet.
 */
import { test, expect } from './helpers/fixtures.js';
import { login } from './helpers/auth.js';
import { request as pwRequest } from '@playwright/test';
import { ensureAdminRoleTestUser, ensureSharedTestUser, getOrgFeatures, setOrgFeatures } from './helpers/api.js';
import { SERVICE_SWITCH_NAMES } from '../src/core/serviceSwitches.js';

const BASE_URL = process.env.PLAYWRIGHT_BASE_URL || 'https://localhost:8899';
const REST = BASE_URL + '/AccountManagerService7/rest';
const CHECK = REST + '/system/check';
// The switch this spec toggles. `tag` is the least-shared service: no other e2e flow depends on it mid-run.
const PROBE = 'tag';

function b64(s) { return Buffer.from(s).toString('base64'); }

async function userCtx(org, user, password) {
    const ctx = await pwRequest.newContext({ baseURL: BASE_URL, ignoreHTTPSErrors: true });
    const r = await ctx.post(REST + '/login', {
        data: { schema: 'auth.credential', organizationPath: org, name: user, credential: b64(password), type: 'hashed_password' }
    });
    expect(r.ok() || r.status() === 204, 'login ' + org + '/' + user + ': HTTP ' + r.status()).toBe(true);
    return ctx;
}

async function jsonOf(resp, what) {
    const text = await resp.text();
    expect(resp.ok(), what + ': HTTP ' + resp.status() + ' ' + text.slice(0, 300)).toBe(true);
    return text ? JSON.parse(text) : null;
}

/** [{name, enabled}] or {name: bool} → {name: bool}. */
function switchMap(body) {
    const src = (body && !Array.isArray(body) && (body.switches || body.services)) || body;
    const out = {};
    if (Array.isArray(src)) src.forEach(s => { if (s && s.name) out[s.name] = s.enabled === true; });
    else if (src && typeof src === 'object') Object.keys(src).forEach(k => { out[k] = src[k] === true || (src[k] && src[k].enabled === true); });
    return out;
}

async function getSwitches(ctx) {
    return switchMap(await jsonOf(await ctx.get(CHECK + '/services'), 'GET /services'));
}

async function putSwitch(ctx, name, enabled) {
    return ctx.put(CHECK + '/service/' + encodeURIComponent(name), { data: { enabled: !!enabled } });
}

async function setSwitch(ctx, name, enabled) {
    const r = await putSwitch(ctx, name, enabled);
    expect(r.ok(), 'PUT /service/' + name + ' ' + enabled + ': HTTP ' + r.status() + ' ' + (await r.text()).slice(0, 200)).toBe(true);
}

async function restore(ctx, snapshot) {
    if (!snapshot) return;
    for (const n of Object.keys(snapshot)) {
        const r = await putSwitch(ctx, n, snapshot[n]);
        if (!r.ok()) console.log('[service-switches] restore ' + n + '=' + snapshot[n] + ' failed: HTTP ' + r.status());
    }
}

test.describe.serial('Deployment service switches', () => {
    let sysAdmin, devAdmin, shared;
    let sys;                    // /System admin API context
    let snapshot = null;        // name -> enabled, before anything changed
    let sysFeaturesBefore = null, devFeaturesBefore = null;

    test.beforeAll(async ({ request }) => {
        sysAdmin = await ensureAdminRoleTestUser(request, { org: '/System' });
        expect(sysAdmin.roleAssigned, 'AccountAdministrators could not be granted in /System').toBe(true);
        devAdmin = await ensureAdminRoleTestUser(request);
        expect(devAdmin.roleAssigned, 'AccountAdministrators could not be granted in /Development').toBe(true);
        shared = await ensureSharedTestUser(request);
        sys = await userCtx('/System', sysAdmin.testUserName, sysAdmin.testPassword);
        snapshot = await getSwitches(sys);
        console.log('[service-switches] snapshot ' + JSON.stringify(snapshot));

        // Service Status is an optional feature: make sure both organizations show it for the UI tests.
        for (const org of ['/System', '/Development']) {
            // read as that organization's admin-role test user (getOrgFeatures defaults to the shared user, which /System lacks)
            const seen = await getOrgFeatures(request, { org, userName: sysAdmin.testUserName, password: sysAdmin.testPassword });
            if (seen && Array.isArray(seen.features) && !seen.features.includes('serviceStatus')) {
                if (org === '/System') sysFeaturesBefore = seen.features; else devFeaturesBefore = seen.features;
                const stored = await setOrgFeatures(request, seen.features.concat(['serviceStatus']), { org });
                expect(stored, 'could not enable serviceStatus in ' + org).toContain('serviceStatus');
            }
        }
    });

    test.afterAll(async ({ request }) => {
        try {
            if (sys) await restore(sys, snapshot);
        } finally {
            if (sysFeaturesBefore) await setOrgFeatures(request, sysFeaturesBefore, { org: '/System' });
            if (devFeaturesBefore) await setOrgFeatures(request, devFeaturesBefore, { org: '/Development' });
            if (sys) await sys.dispose();
        }
    });

    test('GET /services lists all seven switches as booleans', async () => {
        const map = snapshot;
        for (const n of SERVICE_SWITCH_NAMES) {
            expect(Object.prototype.hasOwnProperty.call(map, n), 'switch ' + n + ' missing from ' + JSON.stringify(map)).toBe(true);
            expect(typeof map[n]).toBe('boolean');
        }
    });

    test('PUT is refused for a /Development administrator and a plain user (403), and for an unknown name (400)', async () => {
        const dev = await userCtx('/Development', devAdmin.testUserName, devAdmin.testPassword);
        const plain = await userCtx('/Development', shared.testUserName, shared.testPassword);
        try {
            const want = !snapshot[PROBE];
            expect((await putSwitch(dev, PROBE, want)).status(), '/Development admin').toBe(403);
            expect((await putSwitch(plain, PROBE, want)).status(), 'plain user').toBe(403);
            // The route is @Path("/service/{name:[a-z\\.]+}"): a name outside that pattern ('not-a-service') never
            // reaches the method and is a routing 404. 'word' fits the pattern but is not a service -> 400.
            expect((await putSwitch(sys, 'word', true)).status(), 'unknown name').toBe(400);
            // nothing changed
            expect((await getSwitches(sys))[PROBE]).toBe(snapshot[PROBE]);
        } finally {
            await dev.dispose();
            await plain.dispose();
        }
    });

    test('off: /summary lists it under disabled (never degraded), the report row is disabled, the report carries switches', async () => {
        const plain = await userCtx('/Development', shared.testUserName, shared.testPassword);
        try {
            await setSwitch(sys, PROBE, false);
            expect((await getSwitches(sys))[PROBE]).toBe(false);

            const sum = await jsonOf(await plain.get(CHECK + '/summary'), 'GET /summary (plain user)');
            expect(Array.isArray(sum.disabled), 'summary.disabled: ' + JSON.stringify(sum)).toBe(true);
            expect(sum.disabled).toContain(PROBE);
            expect(sum.degraded || []).not.toContain(PROBE);

            const report = await jsonOf(await sys.post(CHECK + '?deep=false'), 'POST /system/check');
            expect(switchMap(report.switches)[PROBE], 'report.switches').toBe(false);
            const rows = report.deployment || report.checks || [];
            const row = rows.find(r => r && r.name === PROBE);
            if (row) expect(String(row.status).toLowerCase(), 'report row ' + JSON.stringify(row)).toBe('disabled');

            await setSwitch(sys, PROBE, true);
            const sum2 = await jsonOf(await plain.get(CHECK + '/summary'), 'GET /summary after on');
            expect(sum2.disabled || []).not.toContain(PROBE);
        } finally {
            await restore(sys, { [PROBE]: snapshot[PROBE] });
            await plain.dispose();
        }
    });

    test('a gated call answers 503 {reason:"service_disabled", service} while the service is off', async () => {
        const plain = await userCtx('/Development', shared.testUserName, shared.testPassword);
        try {
            await setSwitch(sys, 'sd', false);
            // IllustrationService listModels is sd-gated (plan, Service7 gate list), after auth.
            // task must be a known model task (scene is 400 "Unknown model task"); portrait is one.
            const r = await plain.get(REST + '/olio/illustration/models?task=portrait');
            const text = await r.text();
            expect(r.status(), 'HTTP ' + r.status() + ' ' + text.slice(0, 300)).toBe(503);
            const body = JSON.parse(text);
            expect(body.reason).toBe('service_disabled');
            expect(body.service).toBe('sd');
            expect(typeof body.error).toBe('string');
            expect(body.error).not.toMatch(/https?:\/\//);   // the sentence names no URL
        } finally {
            await restore(sys, { sd: snapshot.sd });
            await plain.dispose();
        }
    });

    test('Ux: a /System admin toggles a switch from Service Status; the report re-runs and Test is disabled', async ({ page }) => {
        try {
            await setSwitch(sys, PROBE, true);
            await login(page, { org: '/System', user: sysAdmin.testUserName, password: sysAdmin.testPassword });
            await page.goto('/#!/admin/status');
            await expect(page.locator('#serviceStatusPanel')).toBeVisible({ timeout: 30000 });

            // switch-only rows for the two services without a deployment check
            await expect(page.locator('[data-testid="svc-row-llm"]')).toHaveAttribute('data-switch-only', 'true', { timeout: 30000 });
            await expect(page.locator('[data-testid="svc-row-voice.stt"]')).toHaveAttribute('data-switch-only', 'true');

            const sw = page.locator('[data-testid="svc-switch-' + PROBE + '"]');
            await expect(sw).toBeEnabled({ timeout: 30000 });
            await expect(sw).toBeChecked();

            const put = page.waitForResponse(r => r.request().method() === 'PUT' && r.url().includes('/system/check/service/' + PROBE));
            const rerun = page.waitForResponse(r => r.request().method() === 'POST' && /\/system\/check\?deep=false$/.test(r.url()), { timeout: 120000 });
            await sw.uncheck();
            expect((await put).status()).toBe(200);
            expect((await rerun).status()).toBe(200);

            await expect(sw).not.toBeChecked();
            await expect(page.locator('[data-testid="svc-status-' + PROBE + '"]')).toHaveAttribute('data-status', 'disabled', { timeout: 30000 });
            const test1 = page.locator('[data-testid="svc-test-' + PROBE + '"]');
            if (await test1.count()) await expect(test1).toBeDisabled();
            expect((await getSwitches(sys))[PROBE]).toBe(false);
        } finally {
            await restore(sys, { [PROBE]: snapshot[PROBE] });
        }
    });

    test('Ux: a /Development administrator sees the switches read-only', async ({ page }) => {
        await login(page, { org: '/Development', user: devAdmin.testUserName, password: devAdmin.testPassword });
        await page.goto('/#!/admin/status');
        await expect(page.locator('#serviceStatusPanel')).toBeVisible({ timeout: 30000 });
        const sw = page.locator('[data-testid="svc-switch-' + PROBE + '"]');
        await expect(sw).toBeVisible({ timeout: 30000 });
        await expect(sw).toBeDisabled();
        await expect(page.locator('[data-testid="svc-switch-llm"]')).toBeDisabled();
    });

    // The checkbox the editor renders for `enabled` (formFieldRenderers.checkbox: input[name=enabled]). A field
    // whose showField is false still renders a grey label (views/object.js modelFieldContainer) and gives the
    // input a `hidden` class, so assert on the input control, never on the label text.
    const enabledBox = (page) => page.locator('input[type="checkbox"][name="enabled"]');

    test('Ux: the connection editor shows `enabled` on the /System deployment record AND on a per-org connection, editable by its owner', async ({ page }) => {
        // the /System deployment record for PROBE (PUT above created it if it was missing)
        const lib = await jsonOf(await sys.get(REST + '/path/find/auth.group/data/B64-' + b64('/Library/Connections').replace(/=/g, '%3D')), 'find /Library/Connections');
        const found = await jsonOf(await sys.post(REST + '/model/search', {
            data: { schema: 'io.query', type: 'system.connection', cache: false, recordCount: 1, request: ['id', 'objectId', 'name', 'groupPath'],
                fields: [{ name: 'groupId', comparator: 'equals', value: Number(lib.id) }, { name: 'name', comparator: 'equals', value: PROBE }] }
        }), 'search deployment record');
        const rec = found && found.results && found.results[0];
        expect(rec && rec.objectId, 'deployment record ' + PROBE).toBeTruthy();

        // a per-org connection owned by the plain user, NAMED like a switch ("sd"): two tiers (Stephen, 2026-12-24)
        // mean `enabled` is meaningful on it too, so it must be shown regardless of name/org/group.
        // Idempotent: reuse it on a re-run (a second create of the same name in the same group is refused).
        const plain = await userCtx('/Development', shared.testUserName, shared.testPassword);
        let ownOid;
        try {
            const dir = await jsonOf(await plain.get(REST + '/path/make/auth.group/data/B64-' + b64('~/Connections').replace(/=/g, '%3D')), 'make ~/Connections');
            const prior = await jsonOf(await plain.post(REST + '/model/search', {
                data: { schema: 'io.query', type: 'system.connection', cache: false, recordCount: 1, request: ['id', 'objectId', 'name'],
                    fields: [{ name: 'groupId', comparator: 'equals', value: Number(dir.id) }, { name: 'name', comparator: 'equals', value: 'sd' }] }
            }), 'search per-org connection');
            if (prior && prior.results && prior.results.length) {
                ownOid = prior.results[0].objectId;
            } else {
                const created = await jsonOf(await plain.post(REST + '/model', {
                    data: { schema: 'system.connection', groupId: dir.id, groupPath: dir.path, name: 'sd', serverUrl: 'http://192.0.2.1:7801' }
                }), 'create per-org connection');
                ownOid = created.objectId;
            }
        } finally {
            await plain.dispose();
        }

        await login(page, { org: '/System', user: sysAdmin.testUserName, password: sysAdmin.testPassword });
        await page.goto('/#!/view/system.connection/' + rec.objectId);
        await expect(enabledBox(page), 'Enabled checkbox on the /System deployment record').toBeVisible({ timeout: 30000 });
        await expect(page.locator('label[for="enabled"]')).toHaveText('Enabled');

        await page.context().clearCookies();
        await login(page, { org: '/Development', user: shared.testUserName, password: shared.testPassword });
        await page.goto('/#!/view/system.connection/' + ownOid);
        await expect(enabledBox(page), 'Enabled checkbox on a per-org connection').toBeVisible({ timeout: 30000 });
        await expect(enabledBox(page), 'the owner can edit Enabled').toBeEnabled();
        await expect(page.locator('label[for="enabled"]')).toHaveText('Enabled');
    });

    test('Ux: the shared test user toggles Enabled on their own connection in the editor and it persists', async ({ page }) => {
        const pageErrors = [];
        page.on('pageerror', (e) => pageErrors.push(String(e && e.message || e)));
        const plain = await userCtx('/Development', shared.testUserName, shared.testPassword);
        const name = 'E2E Enabled Toggle ' + Date.now();
        let conn = null;
        const readEnabled = async () => {
            const body = await jsonOf(await plain.post(REST + '/model/search', {
                data: { schema: 'io.query', type: 'system.connection', cache: false, recordCount: 1, request: ['id', 'objectId', 'name', 'serverUrl', 'enabled'],
                    fields: [{ name: 'objectId', comparator: 'equals', value: conn.objectId }, { name: 'organizationId', comparator: 'equals', value: Number(conn.organizationId) }] }
            }), 're-read connection (cache:false)');
            const r = body && body.results && body.results[0];
            expect(r, 'connection ' + conn.objectId + ' not found on re-read').toBeTruthy();
            return r;
        };
        try {
            const dir = await jsonOf(await plain.get(REST + '/path/make/auth.group/data/B64-' + b64('~/Connections').replace(/=/g, '%3D')), 'make ~/Connections');
            conn = await jsonOf(await plain.post(REST + '/model', {
                data: { schema: 'system.connection', groupId: dir.id, groupPath: dir.path, name, serverUrl: 'http://192.0.2.1:11434' }
            }), 'create own connection');
            expect(conn && conn.objectId, 'create returned no identity').toBeTruthy();
            conn.organizationId = dir.organizationId;   // create returns identity only; the group carries the org
            // precondition: a new connection is off (fail-closed default)
            expect((await readEnabled()).enabled === true, 'a new connection must default to Enabled=off').toBe(false);

            await login(page, { org: '/Development', user: shared.testUserName, password: shared.testPassword });
            await page.goto('/#!/view/system.connection/' + conn.objectId);
            const box = enabledBox(page);
            await expect(box).toBeVisible({ timeout: 30000 });
            await expect(box).not.toBeChecked();
            const saveBtn = page.locator('button:has(span.material-symbols-outlined:text("save"))').first();

            const patchDone = () => page.waitForResponse(r => r.request().method() === 'PATCH' && /\/rest\/model$/.test(r.url()), { timeout: 20000 });

            await box.check();
            let patched = patchDone();
            await saveBtn.click();
            expect((await patched).status(), 'PATCH turning Enabled on').toBe(200);
            await expect(page.locator('.toast-box').filter({ hasText: 'Saved!' }), 'no "Saved!" toast after turning Enabled on').toBeVisible({ timeout: 20000 });
            let after = await readEnabled();
            expect(after.enabled, 'Enabled=on not persisted').toBe(true);
            expect(after.name, 'name must survive the PATCH').toBe(name);
            expect(after.serverUrl, 'serverUrl must be untouched').toBe('http://192.0.2.1:11434');

            // a fresh editor load shows it on; then turn it back off
            await page.reload({ timeout: 30000 });
            await expect(enabledBox(page)).toBeChecked({ timeout: 30000 });
            await enabledBox(page).uncheck();
            patched = patchDone();
            await page.locator('button:has(span.material-symbols-outlined:text("save"))').first().click();
            expect((await patched).status(), 'PATCH turning Enabled off').toBe(200);
            after = await readEnabled();
            expect(after.enabled === true, 'Enabled=off not persisted').toBe(false);
            expect(pageErrors, 'uncaught page errors: ' + pageErrors.join(' | ')).toEqual([]);
        } finally {
            if (conn && conn.objectId) {
                const d = await plain.delete(REST + '/model/system.connection/' + conn.objectId);
                if (!d.ok()) console.log('[service-switches] cleanup of ' + name + ' failed: HTTP ' + d.status());
            }
            await plain.dispose();
        }
    });
});
