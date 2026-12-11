/**
 * workflows/sceneAuthoring.js — the PictureBook Edit › Scenes dialogs for adding a scene, editing a scene's cast and
 * pointing a scene at a location (2026-12-02). The real dialog code runs: each test opens the dialog, renders its
 * content, drives its controls and runs its Apply action; only the network calls (pictureBookWorkflow /
 * sceneExtractor), the Dialog shell and the toast are stubbed. The server half is TestPbSceneAuthoring (Objects7) and
 * TestPictureBookSceneAuthoringRoutes (Service7).
 */
import { describe, it, expect, vi, beforeEach } from 'vitest';

function mockM(tag, attrs, children) {
    if (typeof attrs === 'string' || Array.isArray(attrs) || (attrs && attrs.tag)) { children = attrs; attrs = {}; }
    return { tag, attrs: attrs || {}, children };
}
mockM.redraw = vi.fn();
vi.mock('mithril', () => ({ default: mockM }));

let dialogCfg = null;
const closeSpy = vi.fn();
vi.mock('../components/dialogCore.js', () => ({ Dialog: { open: vi.fn((c) => { dialogCfg = c; }), close: () => closeSpy() } }));
const toast = vi.fn();
vi.mock('../core/pageClient.js', () => ({ page: { toast: (...a) => toast(...a) } }));

const addScene = vi.fn();
const setSceneCharacters = vi.fn();
const setSceneLocation = vi.fn();
const listLocations = vi.fn();
const listCharacters = vi.fn();
const listLocationProposals = vi.fn();
vi.mock('../workflows/pictureBookWorkflow.js', () => ({
    addScene: (...a) => addScene(...a),
    setSceneCharacters: (...a) => setSceneCharacters(...a),
    setSceneLocation: (...a) => setSceneLocation(...a),
    listLocations: (...a) => listLocations(...a),
    listLocationProposals: (...a) => listLocationProposals(...a)
}));
vi.mock('../workflows/sceneExtractor.js', () => ({ listCharacters: (...a) => listCharacters(...a) }));

import { openAddSceneDialog, openSceneCastDialog, openSceneLocationDialog, castDiff, castResultMessage } from '../workflows/sceneAuthoring.js';

/** Depth-first search of a mock vnode tree for the node whose attrs carry `testid`. */
function find(node, testid) {
    if (!node || typeof node !== 'object') return null;
    if (Array.isArray(node)) { for (let n of node) { let r = find(n, testid); if (r) return r; } return null; }
    if (node.attrs && node.attrs['data-testid'] === testid) return node;
    return find(node.children, testid);
}
function findAll(node, testid, out) {
    out = out || [];
    if (!node || typeof node !== 'object') return out;
    if (Array.isArray(node)) { node.forEach((n) => findAll(n, testid, out)); return out; }
    if (node.attrs && node.attrs['data-testid'] === testid) out.push(node);
    findAll(node.children, testid, out);
    return out;
}
const view = () => dialogCfg.content.view();
const actions = () => dialogCfg.actions.view();
const action = (testid) => actions().find((a) => a.attrs && a.attrs['data-testid'] === testid);
const flush = () => new Promise((r) => setTimeout(r, 0));

beforeEach(() => {
    dialogCfg = null;
    [closeSpy, toast, addScene, setSceneCharacters, setSceneLocation, listLocations, listCharacters].forEach((f) => f.mockReset());
});

describe('pure helpers', () => {
    it('castDiff', () => {
        expect(castDiff(['a', 'b'], ['b', 'c'])).toEqual({ add: ['c'], remove: ['a'] });
        expect(castDiff([], [])).toEqual({ add: [], remove: [] });
    });
    it('castResultMessage', () => {
        expect(castResultMessage({ characters: [{}, {}], compositionUpdated: true, actorsAdded: 1, actorsRemoved: 2, nodeStale: true }))
            .toBe('Cast saved (2 characters) — composition: 1 actor added, 2 removed — scene marked stale');
        expect(castResultMessage({ characters: [{}] })).toBe('Cast saved (1 character)');
    });
});

describe('openAddSceneDialog', () => {
    it('adds after the selected page by default, with the typed title', async () => {
        addScene.mockResolvedValue({ sceneObjectId: 'new-1', sceneIndex: 2, created: true });
        const onDone = vi.fn();
        openAddSceneDialog({ bookObjectId: 'bk', after: { objectId: 's1', title: 'Harbour', number: 2 }, onDone });
        find(view(), 'pb-add-scene-title').attrs.oninput({ target: { value: 'Night market' } });
        await action('pb-add-scene-apply').onclick();
        expect(addScene).toHaveBeenCalledWith('bk', 's1', 'Night market');
        expect(closeSpy).toHaveBeenCalled();
        expect(onDone).toHaveBeenCalledWith({ sceneObjectId: 'new-1', sceneIndex: 2, created: true });
        expect(toast).toHaveBeenCalledWith('success', 'Scene added as page 3');
    });

    it('"At the end" sends no afterSceneObjectId; a server refusal is toasted and the dialog stays open', async () => {
        addScene.mockRejectedValue(new Error('ChapBook pages are added with New Poem'));
        const onDone = vi.fn();
        openAddSceneDialog({ bookObjectId: 'bk', after: { objectId: 's1', number: 1 }, onDone });
        find(view(), 'pb-add-scene-end').attrs.onchange();
        await action('pb-add-scene-apply').onclick();
        expect(addScene).toHaveBeenCalledWith('bk', null, '');
        expect(toast).toHaveBeenCalledWith('error', 'ChapBook pages are added with New Poem');
        expect(closeSpy).not.toHaveBeenCalled();
        expect(onDone).not.toHaveBeenCalled();
    });

    it('with no selected page only "At the end" is offered', () => {
        openAddSceneDialog({ bookObjectId: 'bk', after: null });
        expect(find(view(), 'pb-add-scene-after')).toBeNull();
        expect(find(view(), 'pb-add-scene-end')).not.toBeNull();
    });
});

describe('openSceneCastDialog', () => {
    it('lists the book characters with the current cast ticked, and saves the new selection', async () => {
        listCharacters.mockResolvedValue([{ objectId: 'c2', name: 'Tobin' }, { objectId: 'c1', name: 'Mara' }, { objectId: 'c3', name: 'Ines' }]);
        setSceneCharacters.mockResolvedValue({ characters: [{ objectId: 'c1' }, { objectId: 'c3' }], added: ['c3'], removed: ['c2'], compositionUpdated: false, nodeStale: true });
        const onDone = vi.fn();
        openSceneCastDialog({ bookObjectId: 'bk', scene: { objectId: 's1', title: 'Harbour' }, current: [{ objectId: 'c1', name: 'Mara' }, { objectId: 'c2', name: 'Tobin' }], onDone });
        expect(listCharacters).toHaveBeenCalledWith('bk');
        expect(action('pb-scene-cast-apply').disabled).toBe(true); // still loading
        await flush();
        let rows = findAll(view(), 'pb-scene-cast-row');
        expect(rows.map((r) => r.attrs['data-character-id'])).toEqual(['c3', 'c1', 'c2']); // sorted by name
        expect(rows.map((r) => r.children[0].attrs.checked)).toEqual([false, true, true]);
        expect(action('pb-scene-cast-apply').disabled).toBe(true); // no change yet
        rows[0].children[0].attrs.onchange({ target: { checked: true } });  // + Ines
        rows[2].children[0].attrs.onchange({ target: { checked: false } }); // - Tobin
        expect(find(view(), 'pb-scene-cast-summary').children).toBe('2 selected · 1 to add, 1 to remove');
        await action('pb-scene-cast-apply').onclick();
        expect(setSceneCharacters).toHaveBeenCalledWith('bk', 's1', ['c1', 'c3']);
        expect(closeSpy).toHaveBeenCalled();
        expect(onDone).toHaveBeenCalled();
        expect(toast).toHaveBeenCalledWith('success', 'Cast saved (2 characters) — scene marked stale');
    });

    it('a 404 from the server is toasted verbatim and nothing closes', async () => {
        listCharacters.mockResolvedValue([{ objectId: 'c1', name: 'Mara' }]);
        setSceneCharacters.mockRejectedValue(new Error('Character not found: c1'));
        openSceneCastDialog({ bookObjectId: 'bk', scene: { objectId: 's1' }, current: [] });
        await flush();
        findAll(view(), 'pb-scene-cast-row')[0].children[0].attrs.onchange({ target: { checked: true } });
        await action('pb-scene-cast-apply').onclick();
        expect(toast).toHaveBeenCalledWith('error', 'Character not found: c1');
        expect(closeSpy).not.toHaveBeenCalled();
    });
});

describe('openSceneLocationDialog', () => {
    const LOCS = { locations: [
        { objectId: 'L1', name: 'Tavern', kind: 'interior', variants: [{ objectId: 'V1', name: 'dusk' }] },
        { objectId: 'L2', name: 'Quay', kind: 'exterior', variants: [] }
    ] };

    it('picks a location and variant and applies them', async () => {
        listLocations.mockResolvedValue(LOCS);
        setSceneLocation.mockResolvedValue({ locationObjectId: 'L1', locationName: 'Tavern', variantObjectId: 'V1', variantName: 'dusk', nodeStale: true, pinned: false });
        const onDone = vi.fn();
        openSceneLocationDialog({ bookObjectId: 'bk', scene: { objectId: 's1' }, onDone });
        await flush();
        expect(find(view(), 'pb-scene-location-variant')).toBeNull();
        find(view(), 'pb-scene-location-select').attrs.onchange({ target: { value: 'L1' } });
        find(view(), 'pb-scene-location-variant').attrs.onchange({ target: { value: 'V1' } });
        expect(action('pb-scene-location-clear').disabled).toBe(true); // the scene had no location
        await action('pb-scene-location-apply').onclick();
        expect(setSceneLocation).toHaveBeenCalledWith('bk', 's1', 'L1', 'V1');
        expect(toast).toHaveBeenCalledWith('success', 'Scene location: Tavern / dusk — scene marked stale');
        expect(onDone).toHaveBeenCalled();
    });

    it('Clear sends nulls for a located scene; an empty library links to Locations', async () => {
        listLocations.mockResolvedValue(LOCS);
        setSceneLocation.mockResolvedValue({ locationObjectId: null, nodeStale: false });
        openSceneLocationDialog({ bookObjectId: 'bk', scene: { objectId: 's1', locationObjectId: 'L2' } });
        await flush();
        await action('pb-scene-location-clear').onclick();
        expect(setSceneLocation).toHaveBeenCalledWith('bk', 's1', null, null);
        expect(toast).toHaveBeenCalledWith('success', 'Scene location cleared');

        listLocations.mockResolvedValue({ locations: [] });
        const onOpenLocations = vi.fn();
        openSceneLocationDialog({ bookObjectId: 'bk', scene: { objectId: 's2' }, onOpenLocations });
        await flush();
        let empty = find(view(), 'pb-scene-location-empty');
        expect(empty).not.toBeNull();
        empty.children[1].attrs.onclick({ preventDefault: () => {} });
        expect(onOpenLocations).toHaveBeenCalled();
    });

    it('an empty library with open proposals says so and links to review them (the Locations badge counts proposals)', async () => {
        listLocations.mockResolvedValue({ locations: [] });
        listLocationProposals.mockResolvedValue({ proposals: Array.from({ length: 41 }, (_, i) => ({ objectId: 'p' + i })) });
        const onOpenLocations = vi.fn();
        openSceneLocationDialog({ bookObjectId: 'bk', scene: { objectId: 's3' }, onOpenLocations });
        await flush();
        await flush();
        expect(listLocationProposals).toHaveBeenCalledWith('bk', 'PROPOSED');
        let empty = find(view(), 'pb-scene-location-empty');
        expect(empty.attrs['data-pending']).toBe('41');
        expect(JSON.stringify(find(view(), 'pb-scene-location-pending'))).toContain('41 location proposals are waiting for a decision');
        expect(JSON.stringify(empty.children[1])).toContain('Review proposals in Locations');
        empty.children[1].attrs.onclick({ preventDefault: () => {} });
        expect(onOpenLocations).toHaveBeenCalled();
    });

    it('a failed proposals read leaves the plain empty state, never an error', async () => {
        listLocations.mockResolvedValue({ locations: [] });
        listLocationProposals.mockRejectedValue(new Error('boom'));
        openSceneLocationDialog({ bookObjectId: 'bk', scene: { objectId: 's4' } });
        await flush();
        await flush();
        expect(find(view(), 'pb-scene-location-error')).toBeNull();
        expect(find(view(), 'pb-scene-location-pending')).toBeNull();
        expect(JSON.stringify(find(view(), 'pb-scene-location-empty'))).toContain('This book has no locations yet.');
    });

    it('a populated library never asks for proposals', async () => {
        listLocationProposals.mockClear();
        listLocations.mockResolvedValue(LOCS);
        openSceneLocationDialog({ bookObjectId: 'bk', scene: { objectId: 's5' } });
        await flush();
        expect(listLocationProposals).not.toHaveBeenCalled();
    });
});
