// @vitest-environment jsdom
/**
 * Deployment service switches (scratch/service-switches/plan.md, Ux752 section): the shared pure module
 * (core/serviceSwitches.js), the Service Status client + view additions (switch column, switch-only rows,
 * disabled chip, Test/Deep disabled, toggle then re-run, /System-only toggling), the banner's "disabled is not
 * degraded" invariant, the setup wizard's Services payload, the generic connection editor's `enabled`
 * field (shown on every connection: two tiers for llm, Stephen 2026-12-24), and the 503 service_disabled handling in am7client and the PictureBook workflow client.
 *
 * The backend is not deployed yet: these are client-side tests against the plan's REST contract. They do not
 * exercise the server; e2e/serviceSwitches.spec.js is what will.
 */
import { describe, it, expect, beforeEach, afterEach, vi } from 'vitest';

async function withMockedRequest(handler, fn) {
    let m = (await import('mithril')).default;
    let seen = [];
    let orig = m.request;
    m.request = (opts) => { seen.push(opts); return handler(opts); };
    try {
        await fn(seen);
    } finally {
        m.request = orig;
    }
    return seen;
}

function httpError(code, response) {
    let e = new Error(response ? JSON.stringify(response) : 'HTTP ' + code);
    e.code = code;
    if (response) e.response = response;
    return e;
}

const flush = () => new Promise(r => setTimeout(r, 0));

const SD_OFF_BODY = {
    error: 'Image generation (SwarmUI) is turned off for this deployment. A /System administrator can turn it on in Admin > Service Status.',
    reason: 'service_disabled',
    service: 'sd'
};

function switchReport(opts) {
    let o = opts || {};
    return {
        status: 'ok',
        checkedAt: 1700000000000,
        complete: true,
        deployment: [
            { name: 'db', status: 'ok', target: { type: 'POSTGRESQL' } },
            { name: 'embedding', status: 'disabled', reason: 'disabled', detail: 'Turned off', latencyMs: 0, target: { type: 'LOCAL', url: 'http://emb:1' } },
            { name: 'embedding.config', status: 'disabled', reason: 'disabled' },
            { name: 'sd', status: 'ok', target: { type: 'swarm', url: 'http://sd:7801' } },
            { name: 'face', status: 'warn', reason: 'unreachable', target: { type: 'face', url: 'http://face:8003' } }
        ],
        switches: o.switches === undefined ? [
            { name: 'llm', enabled: false },
            { name: 'sd', enabled: true },
            { name: 'face', enabled: true },
            { name: 'tag', enabled: false },
            { name: 'voice.tts', enabled: false },
            { name: 'voice.stt', enabled: true },
            { name: 'embedding', enabled: false }
        ] : o.switches,
        connections: [
            { objectId: 'c-1', name: 'litellm', status: 'disabled', reason: 'disabled', detail: 'LLM is turned off' }
        ]
    };
}

async function setAdmin(on) {
    let { page } = await import('../core/pageClient.js');
    page.context().roles.admin = !!on;
}

async function render(root) {
    let m = (await import('mithril')).default;
    let view = await import('../features/serviceStatus/serviceStatusView.js');
    m.render(root, view.renderPanel());
}

// ── Pure module ─────────────────────────────────────────────────────

describe('core/serviceSwitches', () => {
    it('lists the seven switch names in order', async () => {
        let s = await import('../core/serviceSwitches.js');
        expect(s.SERVICE_SWITCH_NAMES).toEqual(['llm', 'sd', 'face', 'tag', 'voice.tts', 'voice.stt', 'embedding']);
        for (let n of s.SERVICE_SWITCH_NAMES) expect(typeof s.SERVICE_SWITCH_LABELS[n]).toBe('string');
        expect(s.isServiceSwitchName('voice.stt')).toBe(true);
        expect(s.isServiceSwitchName('db')).toBe(false);
        expect(s.switchForCheck('embedding.config')).toBe('embedding');
        expect(s.switchForCheck('vectors')).toBe(null);
        expect(s.switchForCheck('sd')).toBe('sd');
    });

    it('normalizeSwitches accepts the array, a map and wrapped shapes; orders them; null when nothing usable', async () => {
        let { normalizeSwitches } = await import('../core/serviceSwitches.js');
        expect(normalizeSwitches([{ name: 'embedding', enabled: true }, { name: 'llm', enabled: false }, { name: 'zzz', enabled: 'true' }]))
            .toEqual([{ name: 'llm', enabled: false }, { name: 'embedding', enabled: true }, { name: 'zzz', enabled: true }]);
        expect(normalizeSwitches({ sd: true, llm: false, 'voice.tts': { enabled: true } }))
            .toEqual([{ name: 'llm', enabled: false }, { name: 'sd', enabled: true }, { name: 'voice.tts', enabled: true }]);
        expect(normalizeSwitches({ switches: [{ name: 'tag', enabled: 1 }] })).toEqual([{ name: 'tag', enabled: true }]);
        expect(normalizeSwitches({ services: { face: false } })).toEqual([{ name: 'face', enabled: false }]);
        // an absent `enabled` is OFF (fail-closed), never on
        expect(normalizeSwitches([{ name: 'sd' }])).toEqual([{ name: 'sd', enabled: false }]);
        expect(normalizeSwitches(null)).toBe(null);
        expect(normalizeSwitches([])).toBe(null);
        expect(normalizeSwitches('nope')).toBe(null);
    });

    it('serviceDisabledInfo reads the 503 body from every error shape and returns the server sentence', async () => {
        let { serviceDisabledInfo, serviceDisabledMessage, isServiceDisabled } = await import('../core/serviceSwitches.js');
        let want = { service: 'sd', message: SD_OFF_BODY.error };
        expect(serviceDisabledInfo(SD_OFF_BODY)).toEqual(want);
        expect(serviceDisabledInfo(JSON.stringify(SD_OFF_BODY))).toEqual(want);
        expect(serviceDisabledInfo(httpError(503, SD_OFF_BODY))).toEqual(want);              // m.request rejection
        let fetchErr = new Error('(503) x'); fetchErr.status = 503; fetchErr.body = JSON.stringify(SD_OFF_BODY);
        expect(serviceDisabledInfo(fetchErr)).toEqual(want);                                    // fetch-style, raw body
        let parsedErr = new Error('x'); parsedErr.body = SD_OFF_BODY;
        expect(serviceDisabledInfo(parsedErr)).toEqual(want);                                   // fetch-style, parsed body
        // no server sentence: the client wording names the service
        expect(serviceDisabledInfo({ reason: 'service_disabled', service: 'embedding' }).message).toMatch(/^Embeddings .* is turned off for this deployment/);
        // anything else is not a switch refusal
        expect(serviceDisabledInfo({ error: 'No chat config for this organization' })).toBe(null);
        expect(serviceDisabledInfo('Chat error: timeout')).toBe(null);
        expect(serviceDisabledInfo(httpError(503, { error: 'busy' }))).toBe(null);
        expect(serviceDisabledInfo(null)).toBe(null);
        expect(isServiceDisabled(SD_OFF_BODY)).toBe(true);
        expect(serviceDisabledMessage({ error: 'x' }, 'fallback')).toBe('fallback');
    });

    it('llm second tier: the connection-specific server sentence is shown verbatim; the llm fallback names both tiers', async () => {
        let { serviceDisabledInfo, defaultDisabledMessage } = await import('../core/serviceSwitches.js');
        let connOff = { error: "Connection 'e2e-chapbook-conn' is disabled. Anyone who can edit it can turn on Enabled.", reason: 'service_disabled', service: 'llm' };
        expect(serviceDisabledInfo(httpError(503, connOff))).toEqual({ service: 'llm', message: connOff.error });
        let noConn = { error: 'This chat configuration has no connection.', reason: 'service_disabled', service: 'llm' };
        expect(serviceDisabledInfo(JSON.stringify(noConn))).toEqual({ service: 'llm', message: noConn.error });
        // no sentence: the client cannot tell which tier refused, so it must not claim "for this deployment"
        let fb = defaultDisabledMessage('llm');
        expect(fb).toMatch(/Admin > Service Status/);
        expect(fb).toMatch(/connection is not Enabled/);
        expect(fb).not.toMatch(/turned off for this deployment/);
        expect(serviceDisabledInfo({ reason: 'service_disabled', service: 'llm' }).message).toBe(fb);
    });
});

// ── Client ──────────────────────────────────────────────────────────

describe('serviceStatusClient switch calls', () => {
    it('GET /services and PUT /service/{name} with an {enabled} body only', async () => {
        let seen = await withMockedRequest(() => Promise.resolve({}), async () => {
            let { serviceStatusClient: c } = await import('../features/serviceStatus/serviceStatusClient.js');
            await c.getServiceSwitches();
            await c.setServiceEnabled('voice.tts', true);
            await c.setServiceEnabled('sd', 0);
        });
        expect(seen.map(s => s.method)).toEqual(['GET', 'PUT', 'PUT']);
        expect(seen[0].url).toMatch(/\/rest\/system\/check\/services$/);
        expect(seen[0].body).toBeUndefined();
        expect(seen[1].url).toMatch(/\/rest\/system\/check\/service\/voice\.tts$/);
        expect(seen[1].body).toEqual({ enabled: true });
        expect(seen[2].url).toMatch(/\/rest\/system\/check\/service\/sd$/);
        expect(seen[2].body).toEqual({ enabled: false });
        for (let s of seen) {
            expect(s.withCredentials).toBe(true);
            expect(s.background).toBe(true);
        }
    });
});

// ── View ────────────────────────────────────────────────────────────

describe('Service Status view — switches', () => {
    let view;
    beforeEach(async () => {
        view = await import('../features/serviceStatus/serviceStatusView.js');
        view.resetState();
        await setAdmin(true);
    });
    afterEach(async () => { await setAdmin(false); });

    it('disabled has its own chip and label, distinct from warn/fail', () => {
        expect(view.normStatus('DISABLED')).toBe('disabled');
        expect(view.statusClass('disabled')).not.toBe(view.statusClass('warn'));
        expect(view.statusClass('disabled')).not.toBe(view.statusClass('fail'));
        expect(view.statusClass('disabled')).not.toBe(view.statusClass('unknown'));
        expect(view.overallLabel('disabled')).toBe('Disabled');
    });

    it('a /System admin sees enabled toggles, switch-only rows for llm and voice.stt, and Test/Deep disabled on disabled rows', async () => {
        view.setReport(switchReport());
        view.getState().canToggle = true;
        let root = document.createElement('div');
        await render(root);

        let rows = [...root.querySelectorAll('#serviceStatusDeployment tbody tr')].map(r => r.getAttribute('data-testid'));
        // llm and voice.stt never have a deployment check; tag and voice.tts have none in THIS report either, so all
        // four reported switches without a row of their own appear switch-only (only names the server reported).
        expect(rows).toEqual(['svc-row-db', 'svc-row-embedding', 'svc-row-embedding.config', 'svc-row-sd', 'svc-row-face',
            'svc-row-llm', 'svc-row-tag', 'svc-row-voice.tts', 'svc-row-voice.stt']);
        expect(root.querySelector('[data-testid="svc-row-llm"]').getAttribute('data-switch-only')).toBe('true');
        expect(root.querySelector('[data-testid="svc-row-voice.stt"]').getAttribute('data-switch-only')).toBe('true');
        expect(view.switchOnlyRows(switchReport(), view.getState().switches).map(s => s.name)).toEqual(['llm', 'tag', 'voice.tts', 'voice.stt']);

        // the disabled chip
        expect(root.querySelector('[data-testid="svc-status-embedding"]').getAttribute('data-status')).toBe('disabled');
        expect(root.querySelector('[data-testid="svc-status-llm"]').getAttribute('data-status')).toBe('disabled');
        expect(root.querySelector('[data-testid="svc-status-llm"]').textContent).toBe('DISABLED');

        // toggles: one per switch-named row, none on db or embedding.config
        let emb = root.querySelector('[data-testid="svc-switch-embedding"]');
        expect(emb.checked).toBe(false);
        expect(emb.disabled).toBe(false);
        expect(root.querySelector('[data-testid="svc-switch-sd"]').checked).toBe(true);
        expect(root.querySelector('[data-testid="svc-switch-voice.stt"]').checked).toBe(true);
        expect(root.querySelector('[data-testid="svc-switch-llm"]').checked).toBe(false);
        expect(root.querySelector('[data-testid="svc-row-db"] input[type="checkbox"]')).toBe(null);
        expect(root.querySelector('[data-testid="svc-row-embedding.config"] input[type="checkbox"]')).toBe(null);

        // Test/Deep disabled on disabled rows (embedding + embedding.config), live elsewhere; no buttons on switch-only rows
        expect(root.querySelector('[data-testid="svc-test-embedding"]').disabled).toBe(true);
        expect(root.querySelector('[data-testid="svc-deep-embedding"]').disabled).toBe(true);
        expect(root.querySelector('[data-testid="svc-test-embedding.config"]').disabled).toBe(true);
        expect(root.querySelector('[data-testid="svc-test-sd"]').disabled).toBe(false);
        expect(root.querySelector('[data-testid="svc-test-face"]').disabled).toBe(false);
        expect(root.querySelector('[data-testid="svc-test-llm"]')).toBe(null);
        // a connection row the server reported disabled (llm off) cannot be tested either
        expect(root.querySelector('[data-testid="conn-test-c-1"]').disabled).toBe(true);
        expect(root.querySelector('[data-testid="conn-status-c-1"]').getAttribute('data-status')).toBe('disabled');
    });

    it('a row whose switch is known OFF is not testable even before a re-run reports it disabled', () => {
        let sw = [{ name: 'sd', enabled: false }];
        expect(view.isRowDisabled({ name: 'sd', status: 'ok' }, sw)).toBe(true);
        expect(view.isRowDisabled({ name: 'sd', status: 'ok' }, [{ name: 'sd', enabled: true }])).toBe(false);
        expect(view.isRowDisabled({ name: 'sd', status: 'ok' }, null)).toBe(false);
        expect(view.isRowDisabled({ name: 'db', status: 'ok' }, sw)).toBe(false);
        expect(view.isRowDisabled({ name: 'embedding.config', status: 'ok' }, [{ name: 'embedding', enabled: false }])).toBe(true);
    });

    it('a non-/System admin sees the switches read-only (disabled checkboxes with an explanation)', async () => {
        view.setReport(switchReport());
        view.getState().canToggle = false;
        let root = document.createElement('div');
        await render(root);
        for (let n of ['embedding', 'sd', 'face', 'llm', 'voice.stt']) {
            let cb = root.querySelector('[data-testid="svc-switch-' + n + '"]');
            expect(cb, n).not.toBe(null);
            expect(cb.disabled, n).toBe(true);
            expect(cb.closest('label').getAttribute('title')).toBe(view.MSG_SWITCH_READONLY);
        }
    });

    it('no switch information (older report, failed GET /services): no toggles and no switch-only rows', async () => {
        view.setReport(switchReport({ switches: null }));
        let root = document.createElement('div');
        await render(root);
        expect(root.querySelector('input[role="switch"]')).toBe(null);
        expect(root.querySelector('[data-testid="svc-row-llm"]')).toBe(null);
    });

    it('loadSwitches reads GET /services and takes canToggle from /rest/admin/scope allOrganizationsAllowed', async () => {
        let seen = await withMockedRequest((o) => {
            if (/\/system\/check\/services$/.test(o.url)) return Promise.resolve([{ name: 'sd', enabled: true }, { name: 'llm', enabled: false }]);
            if (/\/admin\/scope$/.test(o.url)) return Promise.resolve({ organizationPath: '/System', allOrganizationsAllowed: true });
            return Promise.reject(httpError(404));
        }, async () => {
            await view.loadSwitches();
        });
        expect(seen.map(s => s.method + ' ' + s.url.replace(/^.*\/rest/, '')).sort()).toEqual(['GET /admin/scope', 'GET /system/check/services']);
        expect(view.getState().switches).toEqual([{ name: 'llm', enabled: false }, { name: 'sd', enabled: true }]);
        expect(view.getState().canToggle).toBe(true);

        view.resetState();
        await withMockedRequest((o) => /\/admin\/scope$/.test(o.url)
            ? Promise.resolve({ organizationPath: '/Development', allOrganizationsAllowed: false })
            : Promise.reject(httpError(404)), async () => {
            await view.loadSwitches();
        });
        expect(view.getState().switches).toBe(null);
        expect(view.getState().canToggle).toBe(false);
    });

    it('toggling PUTs the switch and then re-runs the (non-deep) report', async () => {
        view.setReport(switchReport());
        view.getState().canToggle = true;
        let root = document.createElement('div');
        let after = switchReport();
        after.switches = after.switches.map(s => s.name === 'embedding' ? { name: 'embedding', enabled: true } : s);
        after.deployment = after.deployment.map(c => c.name === 'embedding' ? { name: 'embedding', status: 'ok', target: c.target } : c);
        let seen = await withMockedRequest((o) => o.method === 'PUT' ? Promise.resolve({ name: 'embedding', enabled: true }) : Promise.resolve(after), async () => {
            await render(root);
            let cb = root.querySelector('[data-testid="svc-switch-embedding"]');
            cb.checked = true;
            cb.dispatchEvent(new Event('change'));
            await flush(); await flush(); await flush();
            await render(root);
        });
        expect(seen.map(s => s.method + ' ' + s.url.replace(/^.*\/rest/, ''))).toEqual(['PUT /system/check/service/embedding', 'POST /system/check?deep=false']);
        expect(seen[0].body).toEqual({ enabled: true });
        expect(root.querySelector('[data-testid="svc-switch-embedding"]').checked).toBe(true);
        expect(root.querySelector('[data-testid="svc-status-embedding"]').getAttribute('data-status')).toBe('ok');
        expect(root.querySelector('[data-testid="svc-test-embedding"]').disabled).toBe(false);
    });

    it('a 403 on toggle names the /System restriction, keeps the old state and does not re-run', async () => {
        view.setReport(switchReport());
        view.getState().canToggle = true;
        let root = document.createElement('div');
        let seen = await withMockedRequest(() => Promise.reject(httpError(403, { error: 'Forbidden' })), async () => {
            await render(root);
            let cb = root.querySelector('[data-testid="svc-switch-sd"]');
            cb.checked = false;
            cb.dispatchEvent(new Event('change'));
            await flush(); await flush();
            await render(root);
        });
        expect(seen.length).toBe(1);
        expect(root.querySelector('[data-testid="svc-switch-error-sd"]').textContent).toBe(view.MSG_SWITCH_FORBIDDEN);
        expect(root.querySelector('[data-testid="svc-switch-sd"]').checked).toBe(true);
    });
});

// ── Banner ──────────────────────────────────────────────────────────

describe('serviceStatusBanner: disabled is not degraded', () => {
    it('a summary whose only non-ok services are switched off shows no banner', async () => {
        let b = await import('../components/serviceStatusBanner.js');
        let offOnly = { status: 'ok', degraded: [], disabled: ['llm', 'sd', 'face', 'tag', 'voice.tts', 'voice.stt', 'embedding'] };
        expect(b.isDegraded(offOnly)).toBe(false);
        expect(b.shouldShowBanner(offOnly, '')).toBe(false);
        expect(b.degradedNames(offOnly)).toEqual([]);

        let { createServiceStatusBanner } = await import('../components/serviceStatusBanner.js');
        let ctl = createServiceStatusBanner({ fetchSummary: () => Promise.resolve(offOnly), now: () => 0, win: null, redraw: () => {} });
        await ctl.start();
        expect(ctl.isVisible()).toBe(false);
        ctl.stop();
    });

    it('when something IS degraded, the banner names only the degraded services, never the disabled ones', async () => {
        let b = await import('../components/serviceStatusBanner.js');
        let mixed = { status: 'warn', degraded: ['face'], disabled: ['sd', 'llm'] };
        expect(b.isDegraded(mixed)).toBe(true);
        let text = b.bannerText(mixed);
        expect(text).toBe('Some services are degraded: face. Ask an administrator to open Service Status.');
        expect(text).not.toMatch(/\bsd\b|\bllm\b/);
        // turning a service off does not change the dismissed signature
        expect(b.summarySignature(mixed)).toBe(b.summarySignature({ status: 'warn', degraded: ['face'], disabled: [] }));
    });
});

// ── Setup ───────────────────────────────────────────────────────────

describe('setup Services step', () => {
    it('offers all seven, and sends only checked names as services:{name:true}', async () => {
        let s = await import('../core/setupSupport.js');
        expect(s.SETUP_SERVICES.map(x => x.key)).toEqual(['llm', 'sd', 'face', 'tag', 'voice.tts', 'voice.stt', 'embedding']);
        let base = { adminPassword: 'adminPassw0rd', adminPasswordConfirm: 'adminPassw0rd', setupToken: 't' };
        let enc = (x) => 'b64:' + x;
        // nothing checked (the default): the payload shape is unchanged
        expect(s.buildSetupPayload(Object.assign({ services: {} }, base), null, enc)).toEqual({ credential: 'b64:adminPassw0rd' });
        expect(s.buildSetupPayload(base, null, enc).services).toBeUndefined();
        let p = s.buildSetupPayload(Object.assign({ services: { sd: true, llm: true, face: false } }, base), null, enc);
        expect(p.services).toEqual({ sd: true, llm: true });
    });

    it('setupServiceList uses the names /rest/setup/state reported, else the built-in seven', async () => {
        let s = await import('../core/setupSupport.js');
        expect(s.setupServiceList(null).map(x => x.key)).toEqual(s.SETUP_SERVICES.map(x => x.key));
        expect(s.setupServiceList({ services: ['embedding', 'llm'] }).map(x => x.key)).toEqual(['llm', 'embedding']);
        expect(s.setupServiceList({ serviceNames: [{ name: 'sd' }, 'newsvc'] }).map(x => x.key)).toEqual(['sd', 'newsvc']);
        expect(s.setupServiceList({ services: [] }).length).toBe(7);
    });

    it('the wizard has a Services step whose checkboxes start unchecked and feed the POST payload', async () => {
        let m = (await import('mithril')).default;
        let { __setupTestHooks: h } = await import('../views/setup.js');
        let { buildSetupPayload } = await import('../core/setupSupport.js');
        expect(h.stepTitles()).toContain('Services');
        expect(h.stepTitles().indexOf('Services')).toBeLessThan(h.stepTitles().indexOf('Review & Complete Setup'));
        h.state().services = {};
        let root = document.createElement('div');
        m.render(root, h.renderServices());
        let boxes = [...root.querySelectorAll('input[name="setupService"]')];
        expect(boxes.map(b => b.value)).toEqual(['llm', 'sd', 'face', 'tag', 'voice.tts', 'voice.stt', 'embedding']);
        for (let b of boxes) expect(b.checked, b.value).toBe(false);
        // nothing ticked: no services block
        expect(buildSetupPayload(Object.assign(h.values(), { adminPassword: 'adminPassw0rd' }), null, x => x).services).toBeUndefined();

        let sd = root.querySelector('[data-testid="setup-service-sd"]');
        sd.checked = true; sd.dispatchEvent(new Event('change'));
        let emb = root.querySelector('[data-testid="setup-service-embedding"]');
        emb.checked = true; emb.dispatchEvent(new Event('change'));
        emb.checked = false; emb.dispatchEvent(new Event('change'));
        m.render(root, h.renderServices());
        expect(root.querySelector('[data-testid="setup-service-sd"]').checked).toBe(true);
        expect(root.querySelector('[data-testid="setup-service-embedding"]').checked).toBe(false);
        expect(h.values().services).toEqual({ sd: true });
        expect(buildSetupPayload(Object.assign(h.values(), { adminPassword: 'adminPassw0rd' }), null, x => x).services).toEqual({ sd: true });
        h.state().services = {};
    });
});

// ── Generic connection editor ───────────────────────────────────────

describe('connection editor: enabled is shown on every connection', () => {
    it('modelDef carries enabled (boolean, default false) and forms.connection shows it on deployment and per-org records alike', async () => {
        let { am7model } = await import('../core/model.js');
        await import('../core/formDef.js');
        let { am7view } = await import('../core/view.js');
        let { page } = await import('../core/pageClient.js');
        let model = am7model.getModel('system.connection');
        let f = (model.fields || []).find(x => x.name === 'enabled');
        expect(f).toBeDefined();
        expect(f.type).toBe('boolean');
        expect(f.default).toBe(false);

        let fv = am7model.forms.connection.fields.enabled;
        expect(fv).toBeDefined();
        expect(fv.label).toBe('Enabled');
        expect(fv.showWhen).toBeUndefined();
        expect(am7view.getFormatForType(f.type)).toBe('checkbox');

        // main.js wires am7model._page = page at startup; do the same here.
        let prevPage = am7model._page;
        am7model._page = page;
        let prevUser = page.user;
        try {
            for (let org of ['/System', '/Development']) {
                page.user = { organizationPath: org };
                expect(am7view.showField({ entity: { name: 'sd', groupPath: '/Library/Connections' } }, fv)).toBe(true);
                expect(am7view.showField({ entity: { name: 'Local Ollama', groupPath: '/home/e2etest_shared/Chat' } }, fv)).toBe(true);
            }
            expect(am7view.showField({ entity: { name: 'x' } }, am7model.forms.connection.fields.serverUrl)).toBe(true);
        } finally {
            page.user = prevUser;
            am7model._page = prevPage;
        }
    });
});

// ── 503 service_disabled plumbing ───────────────────────────────────

describe('503 service_disabled handling', () => {
    it('am7client get() hands a service_disabled 503 to onServiceDisabled with the server sentence', async () => {
        let { am7client } = await import('../core/am7client.js');
        let prev = am7client.onServiceDisabled;
        let seen = [];
        am7client.onServiceDisabled = (info) => seen.push(info);
        let errSpy = vi.spyOn(console, 'error').mockImplementation(() => {});
        let warnSpy = vi.spyOn(console, 'warn').mockImplementation(() => {});
        try {
            await withMockedRequest(() => Promise.reject(httpError(503, { error: 'Image tagging is turned off for this deployment.', reason: 'service_disabled', service: 'tag' })), async () => {
                let r = await am7client.applyImageTags('obj-switch-test');
                expect(r).toBeUndefined();
            });
            expect(seen).toEqual([{ service: 'tag', message: 'Image tagging is turned off for this deployment.' }]);
            // a plain 503 is not a switch refusal
            seen.length = 0;
            await withMockedRequest(() => Promise.reject(httpError(503, { error: 'busy' })), async () => {
                await am7client.applyImageTags('obj-switch-test-2');
            });
            expect(seen).toEqual([]);
        } finally {
            am7client.onServiceDisabled = prev;
            errSpy.mockRestore();
            warnSpy.mockRestore();
        }
    });

    it('pageClient registers the handler as a warning toast', async () => {
        let { am7client } = await import('../core/am7client.js');
        await import('../core/pageClient.js');
        expect(typeof am7client.onServiceDisabled).toBe('function');
    });

    it('the PictureBook workflow client shows the server sentence (no "(503)" prefix) and tags the error', async () => {
        let wf = await import('../workflows/pictureBookWorkflow.js');
        let origFetch = globalThis.fetch;
        globalThis.fetch = async () => ({ ok: false, status: 503, text: async () => JSON.stringify(SD_OFF_BODY) });
        try {
            let err = null;
            try { await wf.renderPlanScene('book-1', 'scene-1', {}); } catch (e) { err = e; }
            expect(err).not.toBe(null);
            expect(err.status).toBe(503);
            expect(err.reason).toBe('service_disabled');
            expect(err.service).toBe('sd');
            expect(err.message).toBe(SD_OFF_BODY.error);

            // any other non-2xx keeps the "(status) message" form
            globalThis.fetch = async () => ({ ok: false, status: 409, text: async () => JSON.stringify({ error: 'Node is pinned' }) });
            err = null;
            try { await wf.renderPlanScene('book-1', 'scene-1', {}); } catch (e) { err = e; }
            expect(err.message).toBe('(409) Node is pinned');
            expect(err.reason).toBe(null);
        } finally {
            globalThis.fetch = origFetch;
        }
    });
});
