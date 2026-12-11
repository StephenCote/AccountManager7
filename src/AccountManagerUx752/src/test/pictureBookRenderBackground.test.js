// @vitest-environment jsdom
/**
 * The Render tab's Background panel (V3 §14): before anything expensive runs, show what the BASE stage will be sent —
 * the bound location's description (+ the scene's composed setting text), whether a composition prompt override
 * replaces it, and whether the location has an approved render or the background is text only. The panel reads the
 * illustration plan (POST …/scene/{s}/plan, which renders and writes nothing). Fetch and page.toast are stubbed.
 */
import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest';
import m from 'mithril';
import { page } from '../core/pageClient.js';

function jsonResponse(status, body) {
    let text = typeof body === 'string' ? body : JSON.stringify(body);
    return { ok: status >= 200 && status < 300, status, text: async () => text, json: async () => JSON.parse(text) };
}
async function waitFor(cond, ms) {
    let until = Date.now() + (ms || 2000);
    while (!cond()) {
        if (Date.now() > until) throw new Error('waitFor timed out');
        await new Promise(r => setTimeout(r, 2));
    }
}
function restPath(u) { return String(u).replace(/^.*\/rest\//, '/rest/'); }

const PB = '/rest/olio/picture-book/B1';
const BOUND_PLAN = {
    location: { locationId: 'L1', variantId: null, revisionHash: 'h1', renderArtifactId: null, description: 'A stone quay under lamplight. Boats tied up at dusk.' },
    degradations: [{ code: 'LOCATION_TEXT_ONLY', message: 'No approved render for location The Quay; setting described in text', stage: 'base' }],
    intent: { promptOverride: null, raw: false }
};

let edit, origFetch, calls, nextPlan;

beforeEach(async () => {
    origFetch = global.fetch;
    edit = await import('../features/pictureBookEdit.js');
    calls = [];
    nextPlan = BOUND_PLAN;
    global.fetch = vi.fn(async (u, init) => {
        let url = restPath(u);
        let method = (init && init.method) || 'GET';
        calls.push({ method, url, body: init && typeof init.body === 'string' ? JSON.parse(init.body) : null });
        if (method === 'POST' && /\/scene\/[^/]+\/plan$/.test(url)) {
            return typeof nextPlan === 'number' ? jsonResponse(nextPlan, { error: 'Scene not found' }) : jsonResponse(200, nextPlan);
        }
        return jsonResponse(404, { error: 'unexpected ' + method + ' ' + url });
    });
    vi.spyOn(page, 'toast').mockImplementation(() => {});
});
afterEach(() => {
    global.fetch = origFetch;
    vi.restoreAllMocks();
    document.body.innerHTML = '';
});

describe('backgroundSummary', () => {
    it('a bound location without an approved render: its text, text-only with the server reason, no override', () => {
        expect(edit.backgroundSummary(BOUND_PLAN)).toEqual({
            locationId: 'L1', variantId: null, hasRender: false,
            text: 'A stone quay under lamplight. Boats tied up at dusk.', override: null,
            textOnlyReason: 'No approved render for location The Quay; setting described in text'
        });
    });
    it('an approved render and a variant; a composition prompt override is reported (it replaces the text)', () => {
        let s = edit.backgroundSummary({ location: { locationId: 'L1', variantId: 'V1', renderArtifactId: 'a9', description: 'Quay, night.' },
            degradations: [], intent: { promptOverride: '  a lone boat  ' } });
        expect(s).toMatchObject({ locationId: 'L1', variantId: 'V1', hasRender: true, override: 'a lone boat', textOnlyReason: null });
    });
    it('no location and an empty plan never throw', () => {
        expect(edit.backgroundSummary({ location: { description: 'Rain on the docks.' } })).toMatchObject({ locationId: null, hasRender: false, text: 'Rain on the docks.', override: null });
        expect(edit.backgroundSummary(null)).toMatchObject({ locationId: null, text: '', override: null, textOnlyReason: null });
    });
});

describe('BackgroundPanel', () => {
    function mount(scene) {
        let root = document.createElement('div');
        document.body.appendChild(root);
        let ctx = { bookObjectId: 'B1', go: () => {} };
        m.mount(root, { view: () => m(edit.BackgroundPanel, { ctx, scene }) });
        return root;
    }
    const q = (root, id) => root.querySelector('[data-testid="' + id + '"]');

    it('plans once on mount (POST …/plan {}, no render) and shows the location, its text and the text-only warning', async () => {
        let root = mount({ objectId: 's1', locationObjectId: 'L1', locationName: 'The Quay' });
        await waitFor(() => q(root, 'pb-render-bg-text'));
        expect(calls).toEqual([{ method: 'POST', url: PB + '/scene/s1/plan', body: {} }]);
        expect(q(root, 'pb-render-bg-location').textContent).toBe('The Quay');
        expect(q(root, 'pb-render-bg-text').textContent).toBe('A stone quay under lamplight. Boats tied up at dusk.');
        expect(q(root, 'pb-render-bg-text-only')).toBeTruthy();
        expect(q(root, 'pb-render-bg-override')).toBeNull();
        expect(q(root, 'pb-render-bg-edit-location').getAttribute('href')).toContain('L1');
        expect(q(root, 'pb-render-bg-set-location').textContent).toBe('Change location');
    });
    it('an unbound scene says so and offers Set location; a prompt override is called out', async () => {
        nextPlan = { location: { description: 'Rain on the docks.' }, degradations: [], intent: { promptOverride: 'just the sea' } };
        let root = mount({ objectId: 's2' });
        await waitFor(() => q(root, 'pb-render-bg-text'));
        expect(q(root, 'pb-render-bg-unbound')).toBeTruthy();
        expect(q(root, 'pb-render-bg-override')).toBeTruthy();
        expect(q(root, 'pb-render-bg-set-location').textContent).toBe('Set location');
        expect(q(root, 'pb-render-bg-text-only')).toBeNull();
    });
    it('a refused plan shows the server message; Refresh re-plans', async () => {
        nextPlan = 404;
        let root = mount({ objectId: 's3', locationObjectId: 'L1' });
        await waitFor(() => q(root, 'pb-render-bg-error'));
        expect(q(root, 'pb-render-bg-error').textContent).toContain('Scene not found');
        nextPlan = BOUND_PLAN;
        q(root, 'pb-render-bg-refresh').click();
        await waitFor(() => q(root, 'pb-render-bg-text'));
        expect(calls.filter(c => /\/plan$/.test(c.url))).toHaveLength(2);
    });
});
