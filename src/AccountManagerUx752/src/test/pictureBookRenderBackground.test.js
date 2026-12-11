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
import { am7client } from '../core/am7client.js';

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

let edit, origFetch, calls, nextPlan, nextProposals, nextLocation;
const RENDERED_PLAN = {
    location: { locationId: 'L1', variantId: 'V1', revisionHash: 'h2', renderArtifactId: 'art-v2', description: 'Quay at dusk.' },
    degradations: [], intent: {}
};
const RENDERED_LOCATION = {
    objectId: 'L1', name: 'The Quay', approvedRenderObjectId: 'art-l1',
    node: { chain: [{ objectId: 'art-l1', dataObjectId: 'img-l1', revision: 1 }] },
    variants: [{ objectId: 'V1', name: 'dusk', approvedRenderObjectId: 'art-v2',
        node: { chain: [{ objectId: 'art-v1', dataObjectId: 'img-v1', revision: 1 }, { objectId: 'art-v2', dataObjectId: 'img-v2', revision: 2 }] } }]
};

beforeEach(async () => {
    origFetch = global.fetch;
    edit = await import('../features/pictureBookEdit.js');
    calls = [];
    nextPlan = BOUND_PLAN;
    nextProposals = 0;
    nextLocation = RENDERED_LOCATION;
    global.fetch = vi.fn(async (u, init) => {
        let url = restPath(u);
        let method = (init && init.method) || 'GET';
        calls.push({ method, url, body: init && typeof init.body === 'string' ? JSON.parse(init.body) : null });
        if (method === 'POST' && /\/scene\/[^/]+\/plan$/.test(url)) {
            return typeof nextPlan === 'number' ? jsonResponse(nextPlan, { error: 'Scene not found' }) : jsonResponse(200, nextPlan);
        }
        if (method === 'GET' && url === PB + '/location/L1') return jsonResponse(200, nextLocation);
        if (method === 'GET' && /\/locations\/proposed\?status=proposed$/.test(url)) {
            if (nextProposals === 'fail') return jsonResponse(500, { error: 'boom' });
            return jsonResponse(200, { proposals: Array.from({ length: nextProposals }, (_, i) => ({ objectId: 'p' + i, proposedName: 'P' + i })) });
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
            locationId: 'L1', variantId: null, hasRender: false, renderArtifactId: null,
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
    it('an unbound scene in a book with open proposals names them; a bound scene never asks', async () => {
        nextProposals = 41;
        let root = mount({ objectId: 's1', locationObjectId: 'L1', locationName: 'The Quay' });
        await waitFor(() => q(root, 'pb-render-bg-text'));
        await new Promise(r => setTimeout(r, 10));
        expect(calls.some(c => /\/locations\/proposed/.test(c.url))).toBe(false);
        m.mount(root, null);

        nextPlan = { location: { description: 'Rain on the docks.' }, degradations: [], intent: {} };
        edit.__resetPendingProposalsForTest();
        root = mount({ objectId: 's2' });
        await waitFor(() => q(root, 'pb-render-bg-pending'));
        expect(q(root, 'pb-render-bg-pending').textContent).toContain('41 location proposals are waiting in Locations');
        expect(calls.filter(c => /\/locations\/proposed\?status=proposed$/.test(c.url))).toHaveLength(1);
    });
});

describe('approved render image', () => {
    it('approvedRenderOf finds the plan\'s artifact in the location or a variant chain', () => {
        expect(edit.approvedRenderOf(RENDERED_LOCATION, 'art-v2')).toEqual({ artifactObjectId: 'art-v2', dataObjectId: 'img-v2', variantName: 'dusk' });
        expect(edit.approvedRenderOf(RENDERED_LOCATION, 'art-l1')).toEqual({ artifactObjectId: 'art-l1', dataObjectId: 'img-l1', variantName: null });
        expect(edit.approvedRenderOf(RENDERED_LOCATION, 'nope')).toBeNull();
        expect(edit.approvedRenderOf(RENDERED_LOCATION, null)).toBeNull();
        expect(edit.approvedRenderOf({ node: { chain: [{ objectId: 'a' }] } }, 'a')).toBeNull();   // no image bytes
        expect(edit.approvedRenderOf(null, 'a')).toBeNull();
    });
    it('the panel shows the approved render the plan references, after the plan, as an image', async () => {
        nextPlan = RENDERED_PLAN;
        // resolveImageUrl builds /media/<org>/data.data<groupPath>/<name>, so it needs the session's organization.
        let prevOrg = am7client.currentOrganization;
        am7client.currentOrganization = '/Development';
        let getSpy = vi.spyOn(am7client, 'get').mockImplementation((type, oid, cb) => { cb({ objectId: oid, groupPath: '/home/u/Gallery', name: oid + '.png' }); });
        let root = document.createElement('div');
        document.body.appendChild(root);
        m.mount(root, { view: () => m(edit.BackgroundPanel, { ctx: { bookObjectId: 'B1', go: () => {} }, scene: { objectId: 's9', locationObjectId: 'L1', locationName: 'The Quay', locationVariantObjectId: 'V1' } }) });
        await waitFor(() => root.querySelector('[data-testid="pb-render-bg-image"]'));
        am7client.currentOrganization = prevOrg;
        expect(calls.map(c => c.method + ' ' + c.url)).toEqual(['POST ' + PB + '/scene/s9/plan', 'GET ' + PB + '/location/L1']);
        expect(getSpy).toHaveBeenCalledWith('data.data', 'img-v2', expect.any(Function));
        let img = root.querySelector('[data-testid="pb-render-bg-image"]');
        expect(img.getAttribute('src')).toContain('img-v2.png');
        expect(root.querySelector('[data-testid="pb-render-bg-image-wrap"]').getAttribute('data-artifact-id')).toBe('art-v2');
        expect(root.querySelector('figcaption').textContent).toBe('Background reference: The Quay / dusk — the scene render starts from this.');
        expect(root.querySelector('[data-testid="pb-render-bg-has-render"]')).toBeTruthy();
    });
    it('no approved render: no location GET and no image', async () => {
        let root = document.createElement('div');
        document.body.appendChild(root);
        m.mount(root, { view: () => m(edit.BackgroundPanel, { ctx: { bookObjectId: 'B1', go: () => {} }, scene: { objectId: 's10', locationObjectId: 'L1' } }) });
        await waitFor(() => root.querySelector('[data-testid="pb-render-bg-text-only"]'));
        await new Promise(r => setTimeout(r, 10));
        expect(calls.some(c => /\/location\/L1$/.test(c.url))).toBe(false);
        expect(root.querySelector('[data-testid="pb-render-bg-image"]')).toBeNull();
    });
    it('an artifact the location does not list says the image could not be loaded', async () => {
        nextPlan = RENDERED_PLAN;
        nextLocation = { objectId: 'L1', name: 'The Quay', node: { chain: [] }, variants: [] };
        let root = document.createElement('div');
        document.body.appendChild(root);
        m.mount(root, { view: () => m(edit.BackgroundPanel, { ctx: { bookObjectId: 'B1', go: () => {} }, scene: { objectId: 's11', locationObjectId: 'L1' } }) });
        await waitFor(() => root.querySelector('[data-testid="pb-render-bg-image-missing"]'));
    });
});

describe('locationWarning (pre-render)', () => {
    const P = (loc) => ({ objectId: 'x', locationObjectId: loc || null });
    it('is null when every scene has a location', () => {
        expect(edit.locationWarning([P('L1'), P('L2')], 3)).toBeNull();
        expect(edit.locationWarning([], 3)).toBeNull();
    });
    it('names the unlocated scenes and the open proposals', () => {
        let w = edit.locationWarning([P(), P('L1'), P()], 41);
        expect(w).toMatchObject({ unlocated: 2, total: 3, pending: 41, action: 'Review proposals' });
        expect(w.text).toBe('2 of 3 scenes have no location: their backgrounds come only from setting text, so the same place can look different from page to page.'
            + ' 41 location proposals are waiting in Locations; accepting them creates the locations and points their scenes at them.');
    });
    it('all unlocated with no proposals (or an unknown count) points at Locations', () => {
        let w = edit.locationWarning([P(), P()], 0);
        expect(w.text).toBe('None of the 2 scenes has a location: their backgrounds come only from setting text, so the same place can look different from page to page.');
        expect(w.action).toBe('Open Locations');
        expect(edit.locationWarning([P()], null)).toMatchObject({ pending: 0, action: 'Open Locations' });
        expect(edit.locationWarning([P()], 1).text).toContain('This scene has no location');
        expect(edit.locationWarning([P(), P()], 1).text).toContain('1 location proposal is waiting');
    });
    it('a failed proposals read leaves the count unknown', async () => {
        nextProposals = 'fail';
        edit.__resetPendingProposalsForTest();
        expect(await edit.refreshPendingProposals('B1')).toBeNull();
        expect(edit.pendingProposalCount('B1')).toBeNull();
        nextProposals = 5;
        expect(await edit.refreshPendingProposals('B1')).toBe(5);
        expect(edit.pendingProposalCount('B1')).toBe(5);
        expect(edit.pendingProposalCount('B2')).toBeNull();
    });
});
