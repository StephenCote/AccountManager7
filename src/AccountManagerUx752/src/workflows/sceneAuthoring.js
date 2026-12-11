/**
 * Scene authoring dialogs for PictureBook Edit › Scenes (2026-12-02): add a scene, edit a scene's cast, point a
 * scene at a library location. Each dialog only calls the server and reports; the caller refreshes its own state
 * in `onDone(result)`.
 *
 *   openAddSceneDialog({ bookObjectId, after, onDone })          POST /{book}/scene              (addScene)
 *   openSceneCastDialog({ bookObjectId, scene, current, onDone }) PUT /{book}/scene/{s}/characters (setSceneCharacters)
 *   openSceneLocationDialog({ bookObjectId, scene, onDone, onOpenLocations })
 *                                                                PUT /{book}/scene/{s}/location  (setSceneLocation)
 *
 * The location picker follows ChapBook's openSceneLocationPicker (features/chapBook.js): the book's locations and their
 * variants from the library, Clear removes the pointer, choosing a location alone keeps no variant. Server errors
 * are toasted verbatim; a failed call closes nothing the user typed into until it succeeds.
 */
import m from 'mithril';
import { page } from '../core/pageClient.js';
import { Dialog } from '../components/dialogCore.js';
import { addScene, setSceneCharacters, setSceneLocation, listLocations, listLocationProposals } from './pictureBookWorkflow.js';
import { listCharacters } from './sceneExtractor.js';

const SELECT = 'w-full rounded border border-gray-300 dark:border-gray-600 bg-white dark:bg-gray-800 px-2 py-1 text-sm';
const LABEL = 'block text-xs font-semibold text-gray-600 dark:text-gray-300 mb-1';

/** Pure: the cast change a picker selection implies, as objectId lists. */
export function castDiff(currentIds, selectedIds) {
    let cur = new Set(currentIds || []);
    let sel = new Set(selectedIds || []);
    return {
        add: Array.from(sel).filter(function (id) { return !cur.has(id); }),
        remove: Array.from(cur).filter(function (id) { return !sel.has(id); })
    };
}

/** Pure: the toast for a setSceneCharacters result. */
export function castResultMessage(r) {
    let n = (r && r.characters ? r.characters.length : 0);
    let parts = ['Cast saved (' + n + ' character' + (n !== 1 ? 's' : '') + ')'];
    if (r && r.compositionUpdated) {
        let a = r.actorsAdded || 0, d = r.actorsRemoved || 0;
        if (a || d) parts.push('composition: ' + (a ? a + ' actor' + (a !== 1 ? 's' : '') + ' added' : '') + (a && d ? ', ' : '') + (d ? d + ' removed' : ''));
    }
    if (r && r.nodeStale) parts.push('scene marked stale');
    return parts.join(' — ');
}

// ── Add scene ───────────────────────────────────────────────────────────

/**
 * @param {object} o
 * @param {string} o.bookObjectId  olio.pb.book objectId
 * @param {{objectId:string, title?:string, number:number}|null} o.after  the selected page (offered as "after page N")
 * @param {function(object)} o.onDone  called with the server result after a successful add
 */
export function openAddSceneDialog(o) {
    let title = '';
    let placement = o.after ? 'after' : 'end';
    let saving = false;
    let submit = async function () {
        if (saving) return;
        saving = true;
        m.redraw();
        try {
            let r = await addScene(o.bookObjectId, placement === 'after' && o.after ? o.after.objectId : null, title);
            Dialog.close();
            page.toast('success', 'Scene added' + (r && r.sceneIndex != null ? ' as page ' + (Number(r.sceneIndex) + 1) : ''));
            if (o.onDone) await o.onDone(r);
        } catch (e) {
            page.toast('error', (e && e.message) || 'Add scene failed');
        }
        saving = false;
        m.redraw();
    };
    Dialog.open({
        title: 'Add scene',
        size: 'md',
        content: {
            view: function () {
                return m('div', { 'data-testid': 'pb-add-scene-dialog', class: 'space-y-3 text-sm' }, [
                    m('label', { class: 'block' }, [
                        m('span', { class: LABEL }, 'Title'),
                        m('input', {
                            type: 'text', 'data-testid': 'pb-add-scene-title', class: SELECT, placeholder: 'New scene', value: title,
                            oninput: function (e) { title = e.target.value; },
                            onkeydown: function (e) { if (e.key === 'Enter') submit(); }
                        })
                    ]),
                    m('div', { class: 'space-y-1' }, [
                        o.after ? m('label', { class: 'flex items-center gap-2' }, [
                            m('input', { type: 'radio', name: 'pb-add-scene-at', 'data-testid': 'pb-add-scene-after', checked: placement === 'after', onchange: function () { placement = 'after'; } }),
                            'After page ' + o.after.number + (o.after.title ? ' (' + o.after.title + ')' : '')
                        ]) : null,
                        m('label', { class: 'flex items-center gap-2' }, [
                            m('input', { type: 'radio', name: 'pb-add-scene-at', 'data-testid': 'pb-add-scene-end', checked: placement === 'end', onchange: function () { placement = 'end'; } }),
                            'At the end of the book'
                        ])
                    ]),
                    m('p', { class: 'text-xs text-gray-500' }, 'The scene starts blank: write its text in Story, then set its cast and location. It is composed the first time it renders.')
                ]);
            }
        },
        actions: {
            view: function () {
                return [
                    { label: 'Cancel', icon: 'cancel', onclick: function () { Dialog.close(); } },
                    { label: saving ? 'Adding…' : 'Add scene', icon: 'add', primary: true, disabled: saving, attrs: { 'data-testid': 'pb-add-scene-apply' }, onclick: submit }
                ];
            }
        }
    });
}

// ── Cast ────────────────────────────────────────────────────────────────

/**
 * @param {object} o
 * @param {string} o.bookObjectId
 * @param {{objectId:string, title?:string}} o.scene
 * @param {Array<{objectId:string,name:string}>} o.current  the scene's cast as last read
 * @param {function(object)} o.onDone  called with the setSceneCharacters result
 */
export function openSceneCastDialog(o) {
    let chars = null;
    let loadError = null;
    let filter = '';
    let saving = false;
    let currentIds = (o.current || []).map(function (c) { return c.objectId; }).filter(Boolean);
    let selected = {};
    currentIds.forEach(function (id) { selected[id] = true; });
    listCharacters(o.bookObjectId).then(function (list) {
        chars = (Array.isArray(list) ? list : []).filter(function (c) { return c && c.objectId; })
            .sort(function (a, b) { return String(a.name || '').localeCompare(String(b.name || '')); });
        m.redraw();
    }).catch(function (e) {
        loadError = (e && e.message) || 'Could not list the book’s characters';
        chars = [];
        m.redraw();
    });
    let selectedIds = function () { return Object.keys(selected).filter(function (k) { return selected[k]; }); };
    let submit = async function () {
        if (saving) return;
        saving = true;
        m.redraw();
        try {
            let r = await setSceneCharacters(o.bookObjectId, o.scene.objectId, selectedIds());
            Dialog.close();
            page.toast('success', castResultMessage(r));
            if (o.onDone) await o.onDone(r);
        } catch (e) {
            page.toast('error', (e && e.message) || 'Saving the cast failed');
        }
        saving = false;
        m.redraw();
    };
    Dialog.open({
        title: 'Scene cast' + (o.scene.title ? ' — ' + o.scene.title : ''),
        size: 'md',
        content: {
            view: function () {
                let lf = filter.trim().toLowerCase();
                let shown = (chars || []).filter(function (c) { return !lf || String(c.name || '').toLowerCase().indexOf(lf) > -1; });
                let diff = castDiff(currentIds, selectedIds());
                return m('div', { 'data-testid': 'pb-scene-cast-dialog', class: 'space-y-3 text-sm' }, [
                    loadError ? m('div', { class: 'text-red-600', 'data-testid': 'pb-scene-cast-error' }, loadError) : null,
                    chars == null ? m('div', { class: 'text-gray-500' }, 'Loading characters…') : null,
                    chars && !chars.length && !loadError ? m('div', { class: 'text-gray-500', 'data-testid': 'pb-scene-cast-empty' }, 'This book has no characters yet.') : null,
                    chars && chars.length > 8 ? m('input', {
                        type: 'text', class: SELECT, placeholder: 'Filter characters…', value: filter, 'data-testid': 'pb-scene-cast-filter',
                        oninput: function (e) { filter = e.target.value; }
                    }) : null,
                    chars && chars.length ? m('div', { class: 'max-h-72 overflow-y-auto border border-gray-200 dark:border-gray-700 rounded divide-y divide-gray-100 dark:divide-gray-800' },
                        shown.map(function (c) {
                            return m('label', { key: c.objectId, class: 'flex items-center gap-2 px-2 py-1.5 cursor-pointer hover:bg-gray-50 dark:hover:bg-gray-800', 'data-testid': 'pb-scene-cast-row', 'data-character-id': c.objectId }, [
                                m('input', { type: 'checkbox', checked: !!selected[c.objectId], onchange: function (e) { selected[c.objectId] = e.target.checked; } }),
                                m('span', { class: 'flex-1' }, c.name || c.objectId)
                            ]);
                        })) : null,
                    m('p', { class: 'text-xs text-gray-500', 'data-testid': 'pb-scene-cast-summary' },
                        selectedIds().length + ' selected' + (diff.add.length || diff.remove.length ? ' · ' + diff.add.length + ' to add, ' + diff.remove.length + ' to remove' : ' · no change')),
                    m('p', { class: 'text-xs text-gray-500' }, 'If the scene has been composed, its composition gets an actor for each added character and loses the actors of removed ones; the scene is marked stale for re-render.')
                ]);
            }
        },
        actions: {
            view: function () {
                let diff = castDiff(currentIds, selectedIds());
                return [
                    { label: 'Cancel', icon: 'cancel', onclick: function () { Dialog.close(); } },
                    { label: saving ? 'Saving…' : 'Save cast', icon: 'check', primary: true, disabled: saving || chars == null || (!diff.add.length && !diff.remove.length), attrs: { 'data-testid': 'pb-scene-cast-apply' }, onclick: submit }
                ];
            }
        }
    });
}

// ── Location ────────────────────────────────────────────────────────────

/**
 * @param {object} o
 * @param {string} o.bookObjectId
 * @param {{objectId:string, title?:string, locationObjectId?:string, locationVariantObjectId?:string}} o.scene
 * @param {function(object)} o.onDone  called with the setSceneLocation result
 * @param {function()} [o.onOpenLocations]  "Add them in Locations" link in the empty state
 */
export function openSceneLocationDialog(o) {
    let locs = null;
    let loadError = null;
    let locOid = o.scene.locationObjectId || null;
    let varOid = o.scene.locationVariantObjectId || null;
    let saving = false;
    let pending = null;    // open proposals, asked only when the library is empty (the Locations badge counts these)
    let loadPending = function () {
        Promise.resolve().then(function () { return listLocationProposals(o.bookObjectId, 'PROPOSED'); }).then(function (p) {
            pending = (p && p.proposals ? p.proposals.length : 0);
            m.redraw();
        }).catch(function () { /* the plain empty state stands */ });
    };
    listLocations(o.bookObjectId).then(function (r) {
        locs = (r && r.locations) || [];
        m.redraw();
        if (!locs.length) loadPending();
    }).catch(function (e) {
        loadError = (e && e.message) || 'Load locations failed';
        locs = [];
        m.redraw();
    });
    let current = function () { return (locs || []).find(function (l) { return l.objectId === locOid; }) || null; };
    let apply = async function (lo, vo) {
        if (saving) return;
        saving = true;
        m.redraw();
        try {
            let r = await setSceneLocation(o.bookObjectId, o.scene.objectId, lo, vo);
            Dialog.close();
            let label = r.locationName ? r.locationName + (r.variantName ? ' / ' + r.variantName : '') : null;
            let msg = label ? 'Scene location: ' + label : 'Scene location cleared';
            if (r.nodeStale && r.pinned) page.toast('warn', msg + ' — scene marked stale; it is pinned, so Render will skip it until unpinned');
            else if (r.nodeStale) page.toast('success', msg + ' — scene marked stale');
            else page.toast('success', msg);
            if (o.onDone) await o.onDone(r);
        } catch (e) {
            page.toast('error', (e && e.message) || 'Set location failed');
        }
        saving = false;
        m.redraw();
    };
    Dialog.open({
        title: 'Scene location' + (o.scene.title ? ' — ' + o.scene.title : ''),
        size: 'md',
        content: {
            view: function () {
                let loc = current();
                return m('div', { 'data-testid': 'pb-scene-location-dialog', class: 'space-y-3 text-sm' }, [
                    loadError ? m('div', { class: 'text-red-600', 'data-testid': 'pb-scene-location-error' }, loadError) : null,
                    locs == null ? m('div', { class: 'text-gray-500' }, 'Loading locations…') : null,
                    locs && !locs.length && !loadError ? m('div', { class: 'text-gray-500', 'data-testid': 'pb-scene-location-empty', 'data-pending': pending != null ? String(pending) : '' }, [
                        pending
                            ? m('span', { 'data-testid': 'pb-scene-location-pending' }, 'This book has no locations yet, but ' + pending + ' location proposal' + (pending === 1 ? ' is' : 's are')
                                + ' waiting for a decision. Accepting a proposal creates the location and points its scenes at it. ')
                            : 'This book has no locations yet. ',
                        o.onOpenLocations ? m('a', { href: '#', class: 'underline text-teal-700 dark:text-teal-300', onclick: function (e) { e.preventDefault(); Dialog.close(); o.onOpenLocations(); } }, pending ? 'Review proposals in Locations' : 'Add them in Locations') : null
                    ]) : null,
                    locs && locs.length ? m('label', { class: 'block' }, [
                        m('span', { class: LABEL }, 'Location'),
                        m('select', {
                            'data-testid': 'pb-scene-location-select', class: SELECT, value: locOid || '',
                            onchange: function (e) { locOid = e.target.value || null; varOid = null; }
                        }, [m('option', { value: '' }, '— none —')].concat(locs.map(function (l) {
                            return m('option', { value: l.objectId, selected: l.objectId === locOid }, l.name + (l.kind ? ' (' + l.kind + ')' : ''));
                        })))
                    ]) : null,
                    loc && loc.variants && loc.variants.length ? m('label', { class: 'block' }, [
                        m('span', { class: LABEL }, 'Variant'),
                        m('select', {
                            'data-testid': 'pb-scene-location-variant', class: SELECT, value: varOid || '',
                            onchange: function (e) { varOid = e.target.value || null; }
                        }, [m('option', { value: '' }, '— base location —')].concat(loc.variants.map(function (v) {
                            return m('option', { value: v.objectId, selected: v.objectId === varOid }, v.name);
                        })))
                    ]) : null
                ]);
            }
        },
        actions: {
            view: function () {
                return [
                    { label: 'Cancel', icon: 'cancel', onclick: function () { Dialog.close(); } },
                    { label: 'Clear', icon: 'location_off', disabled: saving || !o.scene.locationObjectId, attrs: { 'data-testid': 'pb-scene-location-clear' }, onclick: function () { apply(null, null); } },
                    { label: 'Apply', icon: 'check', primary: true, disabled: saving || locs == null || !locOid, attrs: { 'data-testid': 'pb-scene-location-apply' }, onclick: function () { apply(locOid, varOid); } }
                ];
            }
        }
    });
}
