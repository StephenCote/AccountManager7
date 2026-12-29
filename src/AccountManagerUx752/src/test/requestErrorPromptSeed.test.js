// @vitest-environment jsdom
/**
 * 2026-12-25:
 *  - core/requestError.js: readable text for a Mithril 2.2.8 rejection (message = RAW body, code = status,
 *    response = parsed JSON or null). A REST method's {error} wins; a Tomcat / nginx HTML page never reaches the UI.
 *  - the service-switch toggle's 400 shows the server's sentence (malformed body vs unknown name), and a body-less
 *    5xx shows a status line, not markup;
 *  - am7client's generic get/post hand 400 and 5xx to am7client.onRequestError (pageClient's toast), and not
 *    404 / 403;
 *  - Admin > System prompt library seed: the client POSTs /rest/chat/library/prompt/init, a 403 shows the
 *    server's sentence, the result summary; the LLM Debug panel no longer carries the seed.
 *
 * Client-side only (mocked m.request); e2e/llmDebugSeedPrompts.spec.js exercises the live server.
 */
import { describe, it, expect, vi } from 'vitest';
import { readFileSync } from 'node:fs';
import { fileURLToPath } from 'node:url';
import { dirname, resolve } from 'node:path';

const here = dirname(fileURLToPath(import.meta.url));

const TOMCAT_HTML = '<!doctype html><html lang="en"><head><title>HTTP Status 500 – Internal Server Error</title></head><body><h1>HTTP Status 500</h1></body></html>';

/** The rejection Mithril 2.2.8 actually produces (node_modules/mithril/request/request.js completeErrorResponse). */
function mithrilRejection(code, rawText) {
    let parsed = null;
    try { parsed = JSON.parse(rawText); } catch (e) { parsed = null; }
    let e = new Error(rawText);
    e.code = code;
    e.response = parsed;
    return e;
}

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
}

describe('core/requestError', () => {
    it('prefers the server {error}, hides markup, and falls back to a status line', async () => {
        let r = await import('../core/requestError.js');
        expect(r.requestErrorText(mithrilRejection(400, '{"error":"Body must be {\\"enabled\\": true|false}"}'), 'f'))
            .toBe('Body must be {"enabled": true|false}');
        let html = r.requestErrorText(mithrilRejection(500, TOMCAT_HTML), 'f');
        expect(html).toBe('Server error (HTTP 500); the server returned no details.');
        expect(html).not.toMatch(/</);
        expect(r.requestErrorText(mithrilRejection(400, TOMCAT_HTML), 'f')).toBe('The server rejected the request as malformed (HTTP 400).');
        expect(r.requestErrorText(mithrilRejection(502, '<html><body>Bad Gateway</body></html>'), 'f')).toBe('The server did not respond in time (HTTP 502).');
        expect(r.requestErrorText(new Error('Request timed out'), 'f')).toBe('Request timed out');
        expect(r.requestErrorText(null, 'fallback')).toBe('fallback');
        expect(r.looksLikeMarkup(TOMCAT_HTML)).toBe(true);
        expect(r.looksLikeMarkup('Unknown service name')).toBe(false);
    });
});

describe('service-switch toggle errors', () => {
    it('a 400 shows the server sentence; a body-less 500 shows a status line; 403 keeps the /System wording', async () => {
        let v = await import('../features/serviceStatus/serviceStatusView.js');
        expect(v.switchErrorText(mithrilRejection(400, '{"error":"Body must be {\\"enabled\\": true|false}"}'))).toBe('Body must be {"enabled": true|false}');
        expect(v.switchErrorText(mithrilRejection(400, '{"error":"Unknown service name"}'))).toBe('Unknown service name');
        expect(v.switchErrorText(mithrilRejection(500, TOMCAT_HTML))).toBe('Server error (HTTP 500); the server returned no details.');
        expect(v.switchErrorText(mithrilRejection(403, '{"error":"x"}'))).toBe(v.MSG_SWITCH_FORBIDDEN);
        expect(v.errorText(mithrilRejection(500, TOMCAT_HTML), 'f')).not.toMatch(/</);
        expect(v.errorText(mithrilRejection(400, '{"error":"Unknown check name"}'), 'f')).toBe('Unknown check name');
    });

    it('toggleSwitch puts the malformed-body sentence on the row', async () => {
        let v = await import('../features/serviceStatus/serviceStatusView.js');
        v.resetState();
        await withMockedRequest(() => Promise.reject(mithrilRejection(400, '{"error":"Body must be {\\"enabled\\": true|false}"}')), async () => {
            await v.toggleSwitch('sd', true);
        });
        expect(v.getState().switchError.sd).toBe('Body must be {"enabled": true|false}');
    });
});

describe('am7client generic request errors', () => {
    it('get() hands 400 and 5xx (HTML or JSON) to onRequestError; 404 and 403 are not reported', async () => {
        let { am7client } = await import('../core/am7client.js');
        let prev = am7client.onRequestError;
        let seen = [];
        am7client.onRequestError = (info) => seen.push(info);
        let errSpy = vi.spyOn(console, 'error').mockImplementation(() => {});
        let warnSpy = vi.spyOn(console, 'warn').mockImplementation(() => {});
        try {
            await withMockedRequest(() => Promise.reject(mithrilRejection(400, '{"error":"Malformed request body"}')), async () => {
                await am7client.applyImageTags('obj-req-400');
            });
            await withMockedRequest(() => Promise.reject(mithrilRejection(500, TOMCAT_HTML)), async () => {
                await am7client.applyImageTags('obj-req-500');
            });
            await withMockedRequest(() => Promise.reject(mithrilRejection(404, '{"error":"not found"}')), async () => {
                await am7client.applyImageTags('obj-req-404');
            });
            await withMockedRequest(() => Promise.reject(mithrilRejection(403, '{"error":"denied"}')), async () => {
                await am7client.applyImageTags('obj-req-403');
            });
            expect(seen.map(s => s.code)).toEqual([400, 500]);
            expect(seen[0].message).toBe('Malformed request body');
            expect(seen[1].message).toBe('Server error (HTTP 500); the server returned no details.');
            expect(seen[1].path).toMatch(/^\//);
            expect(seen[1].path).not.toMatch(/\?/);
        } finally {
            am7client.onRequestError = prev;
            errSpy.mockRestore();
            warnSpy.mockRestore();
        }
    });

    it('pageClient registers onRequestError as a toast: warn for 400, error for 5xx', async () => {
        let { am7client } = await import('../core/am7client.js');
        let { page } = await import('../core/pageClient.js');
        expect(typeof am7client.onRequestError).toBe('function');
        am7client.onRequestError({ code: 400, method: 'PUT', path: '/system/check/service/sd', message: 'Body must be {"enabled": true|false}' });
        am7client.onRequestError({ code: 500, method: 'GET', path: '/x', message: 'Server error (HTTP 500); the server returned no details.' });
        let toasts = page.toasts();
        let w = toasts.find(t => /Body must be/.test(t.message));
        let e = toasts.find(t => /HTTP 500/.test(t.message));
        expect(w && w.type).toBe('warn');
        expect(e && e.type).toBe('error');
        page.clearToast && page.clearToast();
    });
});

describe('Admin > System — prompt library seed', () => {
    it('the client POSTs /rest/chat/library/prompt/init with no body, scoped by allOrganizations', async () => {
        await withMockedRequest(() => Promise.resolve({ status: 'ok', created: [], exists: [], failed: [] }), async (seen) => {
            let { systemAdminClient } = await import('../features/systemAdmin/systemAdminClient.js');
            await systemAdminClient.seedPromptLibrary(false);
            await systemAdminClient.seedPromptLibrary(true);
            expect(seen).toHaveLength(2);
            expect(seen[0].method).toBe('POST');
            expect(seen[0].url).toMatch(/\/rest\/chat\/library\/prompt\/init\?allOrganizations=false$/);
            expect(seen[1].url).toMatch(/\/rest\/chat\/library\/prompt\/init\?allOrganizations=true$/);
            expect(seen[0].body).toBeUndefined();
        });
    });

    it('summarizes a seed result', async () => {
        let v = await import('../features/systemAdmin/systemAdminView.js');
        let s = v.promptSeedSummary({ status: 'ok', created: ['promptTemplate:rpg'], exists: ['promptConfig:a', 'promptConfig:b'], failed: [] });
        expect(s.ok).toBe(true);
        expect(s.text).toBe('Prompt library: 1 added, 2 already present.');
        let bad = v.promptSeedSummary({ status: 'error', created: [], exists: [], failed: [] });
        expect(bad.ok).toBe(false);
        expect(bad.text).toMatch(/could not run/);
        expect(v.promptSeedSummary(null)).toBe(null);
    });

    it('summarizes an all-organizations seed per organization instead of listing every name', async () => {
        let v = await import('../features/systemAdmin/systemAdminView.js');
        let s = v.promptSeedSummary({ status: 'error', scope: 'all',
            created: ['promptTemplate:a', 'promptTemplate:a'], exists: ['promptConfig:x'], failed: [],
            organizations: [
                { id: 1, path: '/System', status: 'ok', created: ['promptTemplate:a'], exists: ['promptConfig:x'], failed: [] },
                { id: 2, path: '/Development', status: 'ok', created: ['promptTemplate:a'], exists: [], failed: [] },
                { id: 3, path: '/Public', status: 'error', created: [], exists: [], failed: [] }
            ] });
        expect(s.ok).toBe(false);
        expect(s.text).toBe('Prompt library (3 organizations): 2 added, 1 already present.');
        expect(s.created).toEqual([]);
        expect(s.organizations).toEqual(['/System: 1 added, 1 present', '/Development: 1 added, 0 present', '/Public: 0 added, 0 present (could not run)']);
    });

    it('LLMConnector.initPromptLibrary turns a 403 into {status:"forbidden", error: server sentence}', async () => {
        let { LLMConnector } = await import('../chat/LLMConnector.js');
        let errSpy = vi.spyOn(console, 'error').mockImplementation(() => {});
        try {
            await withMockedRequest(() => Promise.reject(mithrilRejection(403, '{"error":"Only an administrator can load the default prompt library. Ask an administrator to run it from Admin > System."}')), async () => {
                let r = await LLMConnector.initPromptLibrary();
                expect(r.status).toBe('forbidden');
                expect(r.error).toContain('Admin > System');
            });
            expect(errSpy).not.toHaveBeenCalled();
        } finally {
            errSpy.mockRestore();
        }
    });

    it('the LLM Debug panel no longer calls prompt/init; the admin panel renders the card', () => {
        let dbg = readFileSync(resolve(here, '../chat/LLMDebugPanel.js'), 'utf8');
        expect(dbg).not.toMatch(/llm-debug-seed-prompts/);
        expect(dbg).not.toMatch(/url:\s*applicationPath \+ "\/rest\/chat\/library\/prompt\/init"/);
        let admin = readFileSync(resolve(here, '../features/systemAdmin/systemAdminView.js'), 'utf8');
        expect(admin).toMatch(/promptLibrarySection\(\)/);
    });
});
