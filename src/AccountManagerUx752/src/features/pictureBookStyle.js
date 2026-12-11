/**
 * pictureBookStyle — PB2 V3 book style editor (design §26, P2-9).
 *
 * Route:
 *   /picture-book/:bookObjectId/style   (bookObjectId = olio.pb.book objectId)
 *
 * One read: GET /{book}/style (PbServiceFacade.getStyle) — `own` is the book's own style (absent on
 * a fresh book), `effective` the resolved chain with per-field `sources`. Save is a SPARSE
 * PUT /{book}/style carrying only the keys the user changed (JSON null clears); lock/unlock is
 * POST /{book}/style/lock. Every server error is toasted verbatim (lock 409, enum 400, unknown key 400).
 *
 * The style's own SD config is a plain olio.sd.config read through /rest/model/{type}/{oid}/full,
 * edited with the shared SdConfigPanel (steps hidden: the quality preset owns the step count) and
 * saved as a sparse PATCH /rest/model of the changed fields only, never `name`. No server route
 * creates a style-owned sd.config, so "Create render settings" is POST /rest/model from the
 * randomImageConfig template into the book's group, followed by PUT /style {sdConfig:{objectId}}.
 */
import m from 'mithril';
import { page } from '../core/pageClient.js';
import { am7client } from '../core/am7client.js';
import { am7model } from '../core/model.js';
import { layout, pageLayout } from '../router.js';
import { SdConfigPanel } from '../components/SdConfigPanel.js';
import { am7sd } from '../components/sdConfig.js';
import { BTN, BTN_PRIMARY } from '../components/buttons.js';
import { pageHeader, chip, metaText } from '../components/pageHeader.js';
import { registerDirty, unregisterDirty, guardDirty, anyDirty } from '../components/dirtyGuard.js';
import { Dialog } from '../components/dialogCore.js';
import {
    getStyle, putStyle, lockStyle, listModelsForTask, normalizeStyle,
    getSeriesStyle, putSeriesStyle, lockSeriesStyle, clearStyleOverride, normalizeSeriesStyle,
    STYLE_PAGE_FORMATS, STYLE_QUALITY_PRESETS, STYLE_TASKS
} from '../workflows/pictureBookWorkflow.js';

let bookObjectId = null;
let style = null;          // normalizeStyle(dto)
let loading = false;
let error = null;
let draft = {};            // sparse PUT body under construction: key → value (null = clear); taskModels is a nested map
let saving = false;
let lockBusy = false;
let loadSeq = 0;
let loadPromise = null;    // the in-flight initStyleEditor load, shared by a same-book call that arrives meanwhile
let taskInfo = {};         // task → {loading, data, error}
let book = null;           // olio.pb.book /full (name, groupId, groupPath, sdConfig FK)
let sd = { mode: 'none', oid: null, name: null, fromName: null, inst: null, loading: false, error: null, busy: false };
let sdModels = [];
let sdLoras = [];

// Series mode (a chapter's "This chapter" / "Series" toggle; only offered when style.seriesObjectId is set). The
// series DTO has the same own / effective / chain core as the book DTO, so the field renderers read whichever one is
// active (activeStyle / activeDraft / activeSd) and Save / Lock / the SD section write to the matching routes.
const SD_EMPTY = { mode: 'none', oid: null, name: null, fromName: null, inst: null, loading: false, error: null, busy: false };
let mode = 'chapter';      // 'chapter' | 'series'
let series = null;         // normalizeSeriesStyle(dto)
let seriesLoading = false;
let seriesError = null;
let seriesDraft = {};
let seriesSaving = false;
let seriesLockBusy = false;
let seriesSeq = 0;
let seriesSd = Object.assign({}, SD_EMPTY);
let affectedLocked = [];   // affectedLockedChapters of the last series save
let clearBusy = null;      // bookObjectId of the chapter whose override is being cleared / restored

export const TEXT_FIELDS = ['description', 'exclusions', 'palette'];
export const SD_CREATE_EXCLUDE = ['narration', 'id', 'objectId', 'ownerId', 'name', 'groupId', 'organizationId', 'groupPath', 'organizationPath', 'urn'];
export const SD_PATCH_EXCLUDE = SD_CREATE_EXCLUDE.concat(['schema']);

// ── Pure derivations (exported for Vitest) ─────────────────────────────

/** Name of the chain hop a style objectId belongs to; the oid itself when the hop is not in the chain. */
export function hopName(st, styleOid) {
    if (!styleOid) return null;
    let hop = (st && st.chain ? st.chain : []).find(function (h) { return h && h.objectId === styleOid; });
    return hop ? (hop.name || styleOid) : styleOid;
}

/** The value the editor shows for a field: the book's own value when it has one, else the effective (inherited) value. */
export function styleFieldValue(st, key) {
    if (!st) return undefined;
    if (st.own && st.own.fields && Object.prototype.hasOwnProperty.call(st.own.fields, key)) return st.own.fields[key];
    if (st.effective && st.effective.fields && Object.prototype.hasOwnProperty.call(st.effective.fields, key)) return st.effective.fields[key];
    if (key === 'qualityPreset' || key === 'pageFormat') return st.effective ? st.effective[key] : undefined;
    return undefined;
}

/** The chain hop a field is inherited from (null when the book sets it itself or nothing sets it). Strictly from effective.sources. */
export function inheritedFrom(st, key) {
    if (!st || !st.effective || !st.effective.sources) return null;
    let src = st.effective.sources[key];
    if (!src) return null;
    if (st.own && st.own.objectId === src) return null;
    return hopName(st, src);
}

/** Same for a task model, from effective.taskModelSources. */
export function taskModelInheritedFrom(st, task) {
    if (!st || !st.effective || !st.effective.taskModelSources) return null;
    let src = st.effective.taskModelSources[task];
    if (!src) return null;
    if (st.own && st.own.objectId === src) return null;
    return hopName(st, src);
}

/** The task model the editor shows: own first, else effective. */
export function taskModelValue(st, task) {
    if (!st) return null;
    if (st.own && st.own.fields && st.own.fields.taskModels && Object.prototype.hasOwnProperty.call(st.own.fields.taskModels, task)) return st.own.fields.taskModels[task];
    if (st.effective && st.effective.taskModels && Object.prototype.hasOwnProperty.call(st.effective.taskModels, task)) return st.effective.taskModels[task];
    return null;
}

/** What the input shows: the draft value when the key was touched, else the style value. */
export function draftValue(d, st, key) {
    if (d && Object.prototype.hasOwnProperty.call(d, key)) return d[key];
    return styleFieldValue(st, key);
}

export function draftTaskModel(d, st, task) {
    if (d && d.taskModels && Object.prototype.hasOwnProperty.call(d.taskModels, task)) return d.taskModels[task];
    return taskModelValue(st, task);
}

/**
 * The sparse PUT body: only touched keys. Numbers for the custom dimensions; task models as one map;
 * empty strings become null (clear) for the text fields. Returns null when nothing was touched.
 */
export function buildStylePut(d) {
    if (!d || typeof d !== 'object') return null;
    let body = {};
    Object.keys(d).forEach(function (k) {
        let v = d[k];
        if (k === 'taskModels') {
            if (v && typeof v === 'object' && Object.keys(v).length) {
                let tm = {};
                Object.keys(v).forEach(function (t) { tm[t] = v[t] === '' || v[t] === undefined ? null : v[t]; });
                body.taskModels = tm;
            }
            return;
        }
        if (k === 'customWidth' || k === 'customHeight') {
            let n = v === '' || v === null || v === undefined ? null : Number(v);
            body[k] = n === null || isNaN(n) ? null : n;
            return;
        }
        if (TEXT_FIELDS.indexOf(k) >= 0) { body[k] = v === '' || v === undefined ? null : v; return; }
        if (k === 'sdConfig') { body.sdConfig = v && v.objectId ? { objectId: v.objectId } : null; return; }
        body[k] = v;
    });
    return Object.keys(body).length ? body : null;
}

/**
 * Which SD section to show: 'own' (the book's style sets sdConfig), 'inherited' (a parent hop sets
 * it), 'book' (nothing in the chain, but the book record carries its own render settings FK), 'none'.
 */
export function sdConfigMode(st, bookRec) {
    let oid = st && st.effective && st.effective.fields ? st.effective.fields.sdConfig : null;
    if (oid) {
        let src = st.effective.sources ? st.effective.sources.sdConfig : null;
        if (st.own && src && src === st.own.objectId) return 'own';
        if (st.own && !src && st.own.fields && st.own.fields.sdConfig === oid) return 'own';
        return 'inherited';
    }
    let fk = bookRec && bookRec.sdConfig;
    if (fk && (fk.objectId || fk.id)) return 'book';
    return 'none';
}

/** Sparse PATCH of the fields the panel changed (inst.changes); never identity, never `name`. Null when nothing changed. */
export function sdPatchBody(inst) {
    if (!inst || !inst.entity || !inst.entity.objectId) return null;
    let skip = new Set(SD_PATCH_EXCLUDE);
    let body = {};
    Array.from(new Set(inst.changes || [])).forEach(function (k) {
        if (skip.has(k)) return;
        let v = inst.entity[k];
        if (v === undefined) return;
        body[k] = v;
    });
    if (!Object.keys(body).length) return null;
    body.schema = 'olio.sd.config';
    body.objectId = inst.entity.objectId;
    if (inst.entity.id != null) body.id = inst.entity.id;
    return body;
}

/** POST /rest/model body for a style-owned sd.config from a template/source record into the book's group. */
export function sdCreateBody(source, name, bookRec) {
    if (!source || typeof source !== 'object') return null;
    let skip = new Set(SD_CREATE_EXCLUDE);
    let body = {};
    Object.keys(source).forEach(function (k) {
        if (skip.has(k)) return;
        if (source[k] === undefined) return;
        body[k] = source[k];
    });
    body.schema = 'olio.sd.config';
    body.name = name;
    if (bookRec && bookRec.groupId != null) body.groupId = bookRec.groupId;
    if (bookRec && bookRec.groupPath) body.groupPath = bookRec.groupPath;
    return body;
}

/** The group a series-owned sd.config is created in: the series DTO's styleGroupId (sdCreateBody's bookRec slot). */
export function seriesSdGroup(seriesSt) {
    return seriesSt && seriesSt.styleGroupId != null ? { groupId: seriesSt.styleGroupId } : null;
}

function upperOf(v) { return v == null || v === '' ? null : String(v).toUpperCase(); }

/**
 * The per-field source tag, generalised from "Inherited from <hop>". srcOid is the supplying hop (effective.sources /
 * taskModelSources), origin the server's BOOK | SERIES | LIBRARY for it (effective.origins, else the hop's own
 * chain[].origin). view is 'chapter' (st = the book DTO) or 'series' (st = the series DTO).
 *   chapter: own → "From this chapter" (no tag on a standalone book, as before); SERIES → "Inherited from series";
 *            LIBRARY → "From library"; a parent of the chapter's own style → "From this chapter via parent X".
 *   series:  own → "From series"; a parent of the series style → "From series via parent X"; LIBRARY → "From library via parent X".
 * "via parent X" is added whenever the supplying hop is not the primary hop of its origin (the chapter's own style,
 * the series style). No origin from the server → the original "Inherited from <hop>" (own → no tag).
 * Returns {text, inherited, origin} or null.
 */
export function sourceTag(st, srcOid, origin, view) {
    if (!st || !srcOid) return null;
    let own = !!(st.own && st.own.objectId === srcOid);
    let hop = (st.chain || []).find(function (h) { return h && h.objectId === srcOid; });
    let org = upperOf(origin) || (hop ? upperOf(hop.origin) : null);
    if (!org) return own ? null : { text: 'Inherited from ' + hopName(st, srcOid), inherited: true, origin: null };
    let via = ' via parent ' + hopName(st, srcOid);
    if (view === 'series') {
        if (org === 'SERIES') return own ? { text: 'From series', inherited: false, origin: org } : { text: 'From series' + via, inherited: true, origin: org };
        if (org === 'LIBRARY') return { text: 'From library' + (own ? '' : via), inherited: !own, origin: org };
        return { text: 'From this chapter' + (own ? '' : via), inherited: !own, origin: org };
    }
    if (org === 'BOOK') {
        if (own) return st.seriesObjectId ? { text: 'From this chapter', inherited: false, origin: org } : null;
        return { text: 'From this chapter' + via, inherited: true, origin: org };
    }
    if (org === 'SERIES') {
        let primary = st.seriesStyleObjectId;
        return { text: 'Inherited from series' + (primary && primary !== srcOid ? via : ''), inherited: true, origin: org };
    }
    if (org === 'LIBRARY') return { text: 'From library' + (own ? '' : via), inherited: !own, origin: org };
    return own ? null : { text: 'Inherited from ' + hopName(st, srcOid), inherited: true, origin: org };
}

/** sourceTag for a style field (effective.sources + effective.origins). */
export function fieldSourceTag(st, key, view) {
    if (!st || !st.effective) return null;
    let src = st.effective.sources ? st.effective.sources[key] : null;
    let origin = st.effective.origins ? st.effective.origins[key] : null;
    return sourceTag(st, src, origin, view);
}

/** sourceTag for a task model (taskModelSources; the origin is the supplying hop's chain[].origin). */
export function taskModelSourceTag(st, task, view) {
    if (!st || !st.effective || !st.effective.taskModelSources) return null;
    return sourceTag(st, st.effective.taskModelSources[task], null, view);
}

/**
 * A chapter's own style pins photoreal (a server limitation: an own style always carries photoreal), so in chapter
 * mode the series value never reaches it. True only for a chapter of a series that has a style of its own.
 */
export function photorealPinned(st) {
    return !!(st && st.seriesObjectId && st.own);
}

/**
 * The book PUT that restores a cleared override from POST /{book}/style/clear's `previous`: the same sparse keys;
 * an FK sent as a bare objectId string becomes {objectId}; photoreal is never restored (the clear excluded it).
 * Null when there is nothing to restore.
 */
export function undoBodyFromPrevious(previous) {
    if (!previous || typeof previous !== 'object') return null;
    let body = {};
    Object.keys(previous).forEach(function (k) {
        if (k === 'photoreal') return;
        let v = previous[k];
        if (v === undefined) return;
        if ((k === 'sdConfig' || k === 'parent') && typeof v === 'string') v = { objectId: v };
        body[k] = v;
    });
    return Object.keys(body).length ? body : null;
}

/** Availability text for a task row from GET /olio/illustration/models?task=… (shown as received). */
export function taskAvailability(info) {
    if (!info) return { text: '', unavailable: false, deploymentDefault: null };
    if (info.error) return { text: info.error, unavailable: true, deploymentDefault: null };
    let d = info.data || {};
    let inv = d.inventory || {};
    let dd = d.deploymentDefault || null;
    if (inv.error) {
        return { text: 'installed-model list unavailable: ' + inv.error, unavailable: true, deploymentDefault: dd };
    }
    let count = inv.count != null ? inv.count : (Array.isArray(d.models) ? d.models.length : null);
    let res = d.resolution || {};
    let text = (count != null ? count + ' installed' : 'inventory read') + (res.reason ? ' · ' + res.reason : '') + (res.model ? ' → ' + res.model : '');
    return { text: text, unavailable: false, deploymentDefault: dd, models: Array.isArray(d.models) ? d.models : [] };
}

/**
 * Dropdown options for a task row, from the same GET /olio/illustration/models?task=… answer: '(inherit)' (value '',
 * which the PUT sends as null) first, then EVERY installed model. The ones the server marks usable for this task
 * (supportedForTask — ModelResolver.supportsTask on the model's renderer family; an entry without the flag counts as
 * usable) come first; the rest follow, still selectable, labelled with why the resolver will skip them
 * (skipReasonText of models[].reason) and flagged skipped:true — the resolver passes over such a choice and uses the
 * next fallback (MODEL_SUBSTITUTED), so the row says so rather than hiding the model. A current value that is not
 * installed is kept as its own '(not installed)' option. Null while loading or when there is no usable list (probe
 * failed, inventory.error, no models[]) — the row then falls back to the text input.
 */
export function taskModelOptions(info, current) {
    if (!info || info.loading || info.error || !info.data) return null;
    let d = info.data;
    if ((d.inventory && d.inventory.error) || !Array.isArray(d.models)) return null;
    let usable = [];
    let skipped = [];
    let seen = {};
    d.models.forEach(function (x) {
        let name = typeof x === 'string' ? x : (x && x.listedName) || '';
        if (!name || seen[name]) return;
        seen[name] = true;
        if (x && typeof x === 'object' && x.supportedForTask === false) skipped.push({ name: name, reason: x.reason || null });
        else usable.push(name);
    });
    let opts = [{ value: '', label: '(inherit)' }];
    if (current && !seen[current]) {
        opts.push({ value: current, label: '(not installed) ' + current, missing: true });
    }
    usable.forEach(function (n) { opts.push({ value: n, label: n }); });
    skipped.forEach(function (s) {
        opts.push({ value: s.name, label: s.name + ' — skipped: ' + skipReasonText(s.reason), skipped: true, reason: s.reason });
    });
    return opts;
}

/** Why the resolver skips an installed model for a task, from ModelResolver.Reason (models[].reason). */
export function skipReasonText(reason) {
    switch (String(reason || '').toUpperCase()) {
        case 'FAMILY_UNKNOWN': return 'no known model family (capabilities.json)';
        case 'FAMILY_DISABLED': return 'model family disabled';
        case 'FAMILY_UNSUPPORTED_FOR_TASK': return 'family cannot do this task';
        default: return 'not usable for this task' + (reason ? ' (' + reason + ')' : '');
    }
}

// ── Style presets ──────────────────────────────────────────────────────
//
// The V3 plan path compiles the look ONLY from this style's description / photoreal / exclusions
// (SdxlCompiler / Flux2Compiler); the SD config's own `style` select is never applied there
// (PbNodeExecutor NOT_APPLIED_STYLE_CLAUSE), so it is hidden on this page. A preset writes those three
// fields as ordinary unsaved draft edits - the user sees and can edit them before Save. The vocabulary is
// the olio.sd.config style list and am7sd.fillStyleDefaults' detail picks; the wording mirrors
// SDUtil.getSDConfigPrompt without its SD weighting parentheses. The preset name itself is not stored.

export const STYLE_PRESETS = [
    { value: 'photograph', label: 'Photograph' },
    { value: 'movie', label: 'Movie still' },
    { value: 'portrait', label: 'Studio portrait' },
    { value: 'fashion', label: 'Fashion photography' },
    { value: 'vintage', label: 'Vintage photograph' },
    { value: 'selfie', label: 'Selfie' },
    { value: 'art', label: 'Fine art painting' },
    { value: 'digitalArt', label: 'Digital art' },
    { value: 'anime', label: 'Anime' },
    { value: 'comic', label: 'Comic book' }
];

const PHOTO_PRESETS = ['photograph', 'movie', 'portrait', 'fashion', 'vintage', 'selfie'];
export const PRESET_EXCLUSIONS_PHOTO = 'illustration, painting, drawing, cartoon, anime, 3d render, cgi';
export const PRESET_EXCLUSIONS_ART = 'photograph, photorealistic, photo, realistic skin texture';

/** The description clause for a preset from a detail-filled config ({style, stillCamera, ...}); null for an unknown style. */
export function presetDescription(cfg) {
    let c = cfg || {};
    let v = function (k) { let x = c[k]; return (x == null || String(x).trim() === '' || String(x).toLowerCase() === 'null') ? null : String(x).trim(); };
    let join = function (parts) { return parts.filter(function (p) { return p; }).join(' '); };
    switch (c.style) {
        case 'photograph': return join(['Photograph', v('stillCamera') && 'taken with a ' + v('stillCamera') + ' camera', v('lens') && 'and ' + v('lens') + ' lens',
            v('film') && 'on ' + v('film') + ' film', v('colorProcess') && 'processed with ' + v('colorProcess'), v('photographer') && 'by ' + v('photographer')]);
        case 'movie': return join(['Movie still', v('movieCamera') && 'shot on a ' + v('movieCamera'), v('movieFilm') && 'using ' + v('movieFilm') + ' film',
            v('colorProcess') && 'processed with ' + v('colorProcess'), v('director') && 'by ' + v('director')]);
        case 'portrait': return join(['Studio portrait', v('portraitLighting') && 'with ' + v('portraitLighting'), v('portraitBackdrop') && 'on a ' + v('portraitBackdrop') + ' backdrop',
            v('photographer') && 'by ' + v('photographer')]);
        case 'fashion': return join(['Fashion photography', v('fashionMagazine') && 'for ' + v('fashionMagazine'), v('fashionDecade') && 'in ' + v('fashionDecade') + ' style',
            v('photographer') && 'by ' + v('photographer')]);
        case 'vintage': return join(['Vintage photograph', v('vintageDecade') && 'from the ' + v('vintageDecade'), v('vintageProcessing') && 'using ' + v('vintageProcessing'),
            v('vintageCamera') && 'with a ' + v('vintageCamera')]);
        case 'selfie': return join(['Selfie', v('selfiePhone') && 'taken with a ' + v('selfiePhone'), v('selfieAngle') && 'at a ' + v('selfieAngle') + ' angle',
            v('selfieLighting') && 'with ' + v('selfieLighting') + ' lighting']);
        case 'art': return v('artStyle') || 'Fine art painting';
        case 'digitalArt': return join([v('digitalMedium') || 'Digital art', v('digitalSoftware') && 'created with ' + v('digitalSoftware'), v('digitalArtist') && 'in the style of ' + v('digitalArtist')]);
        case 'anime': return join(['Anime illustration', v('animeStudio') && 'in the style of ' + v('animeStudio'), v('animeEra') && 'with ' + v('animeEra') + ' aesthetics']);
        case 'comic': return join(['Comic book panel', v('comicPublisher') && 'in ' + v('comicPublisher') + ' style', v('comicEra') && 'from the ' + v('comicEra'),
            v('comicColoring') && 'with ' + v('comicColoring')]);
        default: return null;
    }
}

/** {description, photoreal, exclusions} for a preset from a detail-filled config; null for an unknown style. */
export function presetFields(cfg) {
    let description = presetDescription(cfg);
    if (!description) return null;
    let photo = PHOTO_PRESETS.indexOf(cfg.style) >= 0;
    return { description: description, photoreal: photo, exclusions: photo ? PRESET_EXCLUSIONS_PHOTO : PRESET_EXCLUSIONS_ART };
}

/** Apply a preset as draft edits: fresh detail picks every call, so re-applying the same preset re-rolls them. */
export function applyPreset(styleValue, fill) {
    let cfg = { style: styleValue };
    let filler = fill || (am7sd && am7sd.fillStyleDefaults);
    if (filler) filler(cfg);
    let f = presetFields(cfg);
    if (!f) return null;
    touch('description', f.description);
    touch('photoreal', f.photoreal);
    touch('exclusions', f.exclusions);
    return f;
}

// The preset is a one-shot fill, not a stored setting: olio.pb.style has no preset field, only the Description /
// Photoreal / Exclusions it writes (as draft edits, saved by Save). So the select always shows its placeholder -
// after a pick it returns to it, and after a reload nothing claims a preset was chosen. Picking the same preset
// again re-rolls its camera / artist / era details (applyPreset draws fresh picks on every call).
function renderPresetField() {
    let locked = fieldsDisabled();
    return m('div', { class: 'mb-3' }, [
        m('div', { class: 'flex items-center text-xs font-medium text-gray-600 dark:text-gray-300 mb-1' }, ['Fill from preset',
            m('span', { class: 'ml-2 text-[11px] font-normal text-gray-400' }, 'fills Description, Photoreal and Exclusions — edit before saving; pick again for new details. The preset itself is not saved.')]),
        m('select', { 'data-testid': 'pb2-style-preset', class: INPUT, disabled: locked, value: '',
            onchange: function (e) {
                let v = e && e.target ? e.target.value : '';
                if (v) applyPreset(v);
                if (e && e.target) e.target.value = '';
            } },
            [m('option', { value: '' }, 'Fill from a preset…')].concat(STYLE_PRESETS.map(function (p) { return m('option', { value: p.value }, p.label); })))
    ]);
}

/** Shown when nothing in the chain gives the book a look: every image's style is then unconstrained. */
export function missingDescription(st, d) {
    let v = draftValue(d, st, 'description');
    return v == null || String(v).trim() === '';
}

// ── Data ───────────────────────────────────────────────────────────────

/**
 * (Re)read the book style. The installed-model probes (GET /olio/illustration/models?task=…, one per task) do not
 * depend on the book, so a reload keeps a complete, error-free set already read for this book — entering the
 * workspace loads the style for the rail status and opening the Style section reloads it, which re-probed all six
 * tasks a second time. opts.reprobe (the Refresh button) always re-reads them.
 */
export async function loadStyle(opts) {
    if (!bookObjectId) return;
    let reprobe = !!(opts && opts.reprobe) || !taskInfoComplete();
    let seq = ++loadSeq;
    loading = true;
    error = null;
    m.redraw();
    try {
        let dto = await getStyle(bookObjectId);
        if (seq !== loadSeq) return;
        style = normalizeStyle(dto);
        draft = {};
    } catch (e) {
        if (seq !== loadSeq) return;
        style = null;
        error = (e && e.message) || 'Failed to load the book style';
    }
    loading = false;
    if (!style || !style.seriesObjectId) mode = 'chapter';
    m.redraw();
    if (style) {
        loadBook(seq);
        if (reprobe) loadTaskInfo(seq);
        if (mode === 'series') loadSeries();
    }
}

/** Re-read the chapter's style after a write elsewhere (series save, override clear): fresh, no inventory re-probe. */
async function reloadChapterStyle() {
    if (!bookObjectId) return;
    let seq = loadSeq;
    try {
        let dto = await getStyle(bookObjectId, { fresh: true });
        if (seq !== loadSeq) return;
        style = normalizeStyle(dto);
        draft = {};
        error = null;
    } catch (e) {
        if (seq !== loadSeq) return;
        page.toast('error', (e && e.message) || 'Failed to reload the book style');
    }
    m.redraw();
    if (style) await loadSdSection(seq);
}

/** GET /series/{series}/style (fresh) for the chapter's series; the series SD section follows. */
export async function loadSeries() {
    let sid = style && style.seriesObjectId;
    if (!sid) return;
    let seq = ++seriesSeq;
    seriesLoading = true;
    seriesError = null;
    m.redraw();
    try {
        let dto = await getSeriesStyle(sid, { fresh: true });
        if (seq !== seriesSeq) return;
        series = normalizeSeriesStyle(dto);
        seriesDraft = {};
    } catch (e) {
        if (seq !== seriesSeq) return;
        series = null;
        seriesError = (e && e.message) || 'Failed to load the series style';
    }
    seriesLoading = false;
    m.redraw();
    if (series) await loadSdSection(seq, 'series');
}

/**
 * Switch the Style section between "This chapter" and "Series". A dirty draft goes through the dirty guard (Save /
 * Discard / Stay); Stay or a failed Save keeps the current mode. The target is re-read fresh on every switch, since a
 * write in the other mode may have changed it. Returns true when the mode changed.
 */
export async function setStyleMode(next) {
    next = next === 'series' ? 'series' : 'chapter';
    if (next === mode) return false;
    if (next === 'series' && !(style && style.seriesObjectId)) return false;
    let go = async function () {
        mode = next;
        affectedLocked = [];
        if (next === 'series') await loadSeries();
        else await reloadChapterStyle();
    };
    // The workspace section registers the draft with the guard; a host that did not (the bare route, the wizard)
    // gets the same question through a registration that lasts only for this switch.
    let temp = styleIsDirty() && !anyDirty(['pb-style']);
    if (temp) registerDirty('pb-style', dirtySource);
    try {
        return await guardDirty(go, ['pb-style']);
    } finally {
        if (temp) unregisterDirty('pb-style');
    }
}

async function loadBook(seq) {
    try {
        let rec = await am7client.getFull('olio.pb.book', bookObjectId);
        if (seq !== loadSeq) return;
        book = rec || null;
    } catch (e) {
        if (seq !== loadSeq) return;
        book = null;
    }
    await loadSdSection(seq);
    m.redraw();
}

// One probe first: when the inventory cannot be read the server says so once and the five other
// tasks would only re-probe the SD server, so they get the same answer without a request.
/** Every task has an answered, error-free probe (an inventory error counts as an answer worth re-asking). */
function taskInfoComplete() {
    return STYLE_TASKS.every(function (t) {
        let i = taskInfo[t];
        return !!(i && !i.loading && !i.error && i.data && !(i.data.inventory && i.data.inventory.error));
    });
}

async function loadTaskInfo(seq) {
    taskInfo = {};
    STYLE_TASKS.forEach(function (t) { taskInfo[t] = { loading: true, data: null, error: null }; });
    m.redraw();
    let first = STYLE_TASKS[0];
    let firstData = null;
    try {
        firstData = await listModelsForTask(first);
        if (seq !== loadSeq) return;
        taskInfo[first] = { loading: false, data: firstData, error: null };
    } catch (e) {
        if (seq !== loadSeq) return;
        taskInfo[first] = { loading: false, data: null, error: (e && e.message) || 'Could not list the installed models' };
    }
    let invError = firstData && firstData.inventory && firstData.inventory.error;
    if (!firstData || invError) {
        STYLE_TASKS.slice(1).forEach(function (t) {
            taskInfo[t] = firstData
                ? { loading: false, data: Object.assign({}, firstData, { task: t, resolution: null }), error: null }
                : { loading: false, data: null, error: taskInfo[first].error };
        });
        m.redraw();
        return;
    }
    await Promise.all(STYLE_TASKS.slice(1).map(async function (t) {
        try {
            let d = await listModelsForTask(t);
            if (seq !== loadSeq) return;
            taskInfo[t] = { loading: false, data: d, error: null };
        } catch (e) {
            if (seq !== loadSeq) return;
            taskInfo[t] = { loading: false, data: null, error: (e && e.message) || 'Could not list the installed models' };
        }
    }));
    m.redraw();
}

/** which: 'series' builds seriesSd from the series DTO (no book record, so never 'book' mode); else sd from the book style. */
async function loadSdSection(seq, which) {
    let forSeries = which === 'series';
    let st = forSeries ? series : style;
    let rec0 = forSeries ? null : book;
    let stale = function () { return forSeries ? seq !== seriesSeq : seq !== loadSeq; };
    let sdMode = sdConfigMode(st, rec0);
    let oid = st && st.effective && st.effective.fields ? st.effective.fields.sdConfig : null;
    let tag = sdMode === 'inherited' ? fieldSourceTag(st, 'sdConfig', forSeries ? 'series' : 'chapter') : null;
    let s = { mode: sdMode, oid: oid || null, name: st && st.effective ? st.effective.sdConfigName : null,
        fromName: sdMode === 'inherited' ? inheritedFrom(st, 'sdConfig') : null, fromTag: tag ? tag.text : null,
        inst: null, loading: sdMode === 'own', error: null, busy: false };
    if (forSeries) seriesSd = s; else sd = s;
    if (sdMode === 'book') {
        s.oid = rec0.sdConfig.objectId || null;
        s.name = rec0.sdConfig.name || null;
    }
    if (sdMode !== 'own') return;
    m.redraw();
    try {
        let rec = await am7client.getFull('olio.sd.config', oid);
        if (stale()) return;
        if (!rec || !rec.objectId) throw new Error('The style\'s render settings (' + oid + ') could not be read');
        if (!rec[am7model.jsonModelKey]) rec[am7model.jsonModelKey] = 'olio.sd.config';
        let inst = am7model.prepareInstance(rec, am7model.forms.sdConfig);
        inst.resetChanges();
        s.inst = inst;
        s.name = rec.name || s.name;
        ensureSdLists();
    } catch (e) {
        if (stale()) return;
        s.error = (e && e.message) || 'Could not load the render settings';
    }
    s.loading = false;
    m.redraw();
}

function ensureSdLists() {
    if (!sdModels.length) am7sd.fetchModels().then(function (list) { sdModels = list || []; m.redraw(); }).catch(function () {});
    if (!sdLoras.length) am7sd.fetchLoras().then(function (list) { sdLoras = list || []; m.redraw(); }).catch(function () {});
}

function inSeriesMode() { return mode === 'series'; }
function activeStyle() { return inSeriesMode() ? series : style; }
function activeDraft() { return inSeriesMode() ? seriesDraft : draft; }
function activeSd() { return inSeriesMode() ? seriesSd : sd; }
function activeView() { return inSeriesMode() ? 'series' : 'chapter'; }
/** Series mode: the server says whether this user may edit the series style (it still decides on every write). */
function canEditActive() { return !inSeriesMode() || !!(series && series.canEdit); }
const NO_EDIT_TITLE = 'You are not entitled to edit this series\' style';

function touch(key, value) {
    activeDraft()[key] = value;
}

function touchTaskModel(task, value) {
    let d = activeDraft();
    if (!d.taskModels) d.taskModels = {};
    d.taskModels[task] = value;
}

/** Returns true when the style was written (or there was nothing to write), false on failure — the dirty
 *  guard (components/dirtyGuard.js) relies on it to keep the user in place when a Save fails. */
export async function saveStyle() {
    if (saving || !bookObjectId) return false;
    let body = buildStylePut(draft);
    if (!body) { page.toast('warn', 'Nothing to save'); return true; }
    saving = true;
    m.redraw();
    let ok = false;
    try {
        let dto = await putStyle(bookObjectId, body);
        style = normalizeStyle(dto);
        draft = {};
        page.toast('success', 'Style saved');
        ok = true;
        await loadSdSection(loadSeq);
    } catch (e) {
        page.toast('error', (e && e.message) || 'Save failed');
    }
    saving = false;
    m.redraw();
    return ok;
}

export async function toggleLock() {
    if (lockBusy || !bookObjectId || !style || !style.own) return;
    lockBusy = true;
    m.redraw();
    let next = !style.own.locked;
    try {
        let dto = await lockStyle(bookObjectId, next);
        style = normalizeStyle(dto);
        page.toast('success', next ? 'Style locked' : 'Style unlocked');
    } catch (e) {
        page.toast('error', (e && e.message) || 'Lock change failed');
    }
    lockBusy = false;
    m.redraw();
}

// ── Series style writes ────────────────────────────────────────────────

/** PUT /series/{series}/style with the sparse series draft. Same contract as saveStyle (true = written or nothing to write). */
export async function saveSeriesStyle() {
    if (seriesSaving || !series || !series.seriesObjectId) return false;
    let body = buildStylePut(seriesDraft);
    if (!body) { page.toast('warn', 'Nothing to save'); return true; }
    seriesSaving = true;
    m.redraw();
    let ok = false;
    try {
        let dto = await putSeriesStyle(series.seriesObjectId, body);
        series = normalizeSeriesStyle(dto);
        seriesDraft = {};
        affectedLocked = series.affectedLockedChapters.slice();
        page.toast('success', 'Series style saved');
        if (affectedLocked.length) page.toast('warn', affectedLockedText(affectedLocked));
        ok = true;
        await loadSdSection(seriesSeq, 'series');
    } catch (e) {
        page.toast('error', (e && e.message) || 'Save failed');
    }
    seriesSaving = false;
    m.redraw();
    return ok;
}

export function affectedLockedText(list) {
    let names = (list || []).map(function (c) { return c.name || c.bookObjectId; }).filter(Boolean);
    return 'The series style changed, but ' + (names.length === 1 ? 'this chapter has' : 'these chapters have') + ' a locked style of their own: ' + names.join(', ');
}

/** POST /series/{series}/style/lock {locked:!own.locked}. */
export async function toggleSeriesLock() {
    if (seriesLockBusy || !series || !series.own || !series.seriesObjectId) return;
    seriesLockBusy = true;
    m.redraw();
    let next = !series.own.locked;
    try {
        let dto = await lockSeriesStyle(series.seriesObjectId, next);
        series = normalizeSeriesStyle(dto);
        page.toast('success', next ? 'Series style locked' : 'Series style unlocked');
    } catch (e) {
        page.toast('error', (e && e.message) || 'Lock change failed');
    }
    seriesLockBusy = false;
    m.redraw();
}

function chapterLabel(ch) { return (ch && (ch.name || ch.slug || ch.bookObjectId)) || 'this chapter'; }

function chapterOverrideList(ch) {
    let out = (ch.overrides || []).slice();
    (ch.taskModelOverrides || []).forEach(function (t) { out.push(t + ' model'); });
    return out;
}

/**
 * Clear one chapter's override: confirm naming the chapter → POST /{chapter}/style/clear → re-read the series DTO →
 * a toast whose Undo re-PUTs `previous` to that chapter's book style. The server's 409 (the chapter's own style is
 * locked) / 403 is shown verbatim.
 */
export async function clearChapterOverride(ch) {
    if (!ch || !ch.bookObjectId || clearBusy) return false;
    let label = chapterLabel(ch);
    let fields = chapterOverrideList(ch);
    let ok = await Dialog.confirm({
        title: 'Clear chapter override',
        message: 'Clear the style override of "' + label + '"' + (fields.length ? ' (' + fields.join(', ') + ')' : '') + '? The chapter then inherits these from the series.',
        confirmLabel: 'Clear override',
        confirmIcon: 'backspace',
        destructive: true
    });
    if (!ok) return false;
    clearBusy = ch.bookObjectId;
    m.redraw();
    let done = false;
    try {
        let dto = await clearStyleOverride(ch.bookObjectId);
        let undoBody = undoBodyFromPrevious(dto && dto.previous);
        if (ch.bookObjectId === bookObjectId && dto) style = normalizeStyle(dto);
        await loadSeries();
        page.toast('success', 'Cleared the style override of ' + label, 10000, undoBody ? {
            action: { label: 'Undo', testid: 'pb2-series-style-undo', onclick: function () { undoClearOverride(ch, undoBody); } }
        } : undefined);
        done = true;
    } catch (e) {
        page.toast('error', (e && e.message) || 'Could not clear the override');
    }
    clearBusy = null;
    m.redraw();
    return done;
}

/** Undo of clearChapterOverride: the ordinary book PUT of the cleared values, then a fresh series read. */
export async function undoClearOverride(ch, body) {
    if (!ch || !ch.bookObjectId || !body) return false;
    clearBusy = ch.bookObjectId;
    m.redraw();
    let done = false;
    try {
        let dto = await putStyle(ch.bookObjectId, body);
        if (ch.bookObjectId === bookObjectId && dto) style = normalizeStyle(dto);
        await loadSeries();
        page.toast('success', 'Restored the style override of ' + chapterLabel(ch));
        done = true;
    } catch (e) {
        page.toast('error', (e && e.message) || 'Could not restore the override');
    }
    clearBusy = null;
    m.redraw();
    return done;
}

/** The PUT behind the SD buttons, to whichever style is active; the response replaces that style and its SD section. */
async function putActiveStyle(body) {
    if (inSeriesMode()) {
        let dto = await putSeriesStyle(series.seriesObjectId, body);
        series = normalizeSeriesStyle(dto);
        seriesDraft = {};
        return;
    }
    let dto = await putStyle(bookObjectId, body);
    style = normalizeStyle(dto);
    draft = {};
}

function reloadActiveSd() { return inSeriesMode() ? loadSdSection(seriesSeq, 'series') : loadSdSection(loadSeq); }

/** PATCH the style-owned sd.config with the panel's changes only. */
export async function saveSdConfig() {
    let s = activeSd();
    if (s.busy || !s.inst) return;
    let body = sdPatchBody(s.inst);
    if (!body) { page.toast('warn', 'No render-setting changes to save'); return; }
    s.busy = true;
    m.redraw();
    try {
        let ok = await page.patchObject(body);
        if (ok !== true) throw new Error('The server did not accept the render-settings change' + (ok && ok.error ? ': ' + ok.error : ''));
        s.inst.resetChanges();
        page.toast('success', 'Render settings saved');
    } catch (e) {
        page.toast('error', (e && e.message) || 'Render settings save failed');
    }
    s.busy = false;
    m.redraw();
}

function sdName(suffix) {
    let base = inSeriesMode()
        ? ((series && (series.seriesName || (series.own && series.own.name) || series.seriesObjectId)) || 'series')
        : ((book && (book.slug || book.name)) || (style && style.own && style.own.name) || bookObjectId);
    return base + '-' + suffix + '-' + Date.now().toString(36);
}

/**
 * Create a style-owned sd.config (from the template, or copied from `source`), then point the active style at it.
 * Chapter mode: in the book's group. Series mode: in the series DTO's styleGroupId.
 */
export async function createSdConfig(source) {
    let s = activeSd();
    let forSeries = inSeriesMode();
    if (s.busy || (forSeries ? !series : !bookObjectId)) return;
    s.busy = true;
    m.redraw();
    try {
        let target = forSeries ? seriesSdGroup(series) : book;
        if (forSeries && !target) throw new Error('The series style group is unknown (the server sent no styleGroupId)');
        if (!forSeries && (!book || book.groupId == null)) throw new Error('The book record could not be read, so its group is unknown');
        let src = source;
        if (!src) {
            src = await am7sd.buildEntity();
            if (!src) throw new Error('No SD config template available');
        }
        let body = sdCreateBody(src, sdName(source ? 'style-override' : 'style-sd'), target);
        let created = await page.createObject(body);
        if (!created || !created.objectId) throw new Error('The server returned no record for the new render settings (validation failed on the server; see the server log)');
        await putActiveStyle({ sdConfig: { objectId: created.objectId } });
        page.toast('success', source ? (forSeries ? 'Series override created' : 'Book override created') : 'Render settings created');
        await reloadActiveSd();
    } catch (e) {
        page.toast('error', (e && e.message) || 'Could not create the render settings');
    }
    s.busy = false;
    m.redraw();
}

/** Copy the inherited sd.config into one owned by the active style. */
export async function createSdOverride() {
    let s = activeSd();
    if (s.busy || !s.oid) return;
    s.busy = true;
    m.redraw();
    let rec = null;
    try {
        rec = await am7client.getFull('olio.sd.config', s.oid);
        if (!rec || !rec.objectId) throw new Error('The inherited render settings (' + s.oid + ') could not be read');
    } catch (e) {
        page.toast('error', (e && e.message) || 'Could not read the inherited render settings');
        s.busy = false;
        m.redraw();
        return;
    }
    s.busy = false;
    await createSdConfig(rec);
}

/** Point the style at the book record's existing render settings (chapter mode only: the series has no book record). */
export async function useBookSdConfig() {
    if (inSeriesMode()) return;
    if (sd.busy || !book || !book.sdConfig || !book.sdConfig.objectId) return;
    sd.busy = true;
    m.redraw();
    try {
        let dto = await putStyle(bookObjectId, { sdConfig: { objectId: book.sdConfig.objectId } });
        style = normalizeStyle(dto);
        page.toast('success', 'Style now uses the book render settings');
        await loadSdSection(loadSeq);
    } catch (e) {
        page.toast('error', (e && e.message) || 'Could not link the book render settings');
    }
    sd.busy = false;
    m.redraw();
}

/** Clear the active style's own sdConfig (PUT {sdConfig:null}); the record itself is left in place. */
export async function unlinkSdConfig() {
    let s = activeSd();
    if (s.busy || (inSeriesMode() ? !series : !bookObjectId)) return;
    s.busy = true;
    m.redraw();
    try {
        let dto = inSeriesMode() ? await putSeriesStyle(series.seriesObjectId, { sdConfig: null }) : await putStyle(bookObjectId, { sdConfig: null });
        if (inSeriesMode()) series = normalizeSeriesStyle(dto); else style = normalizeStyle(dto);
        page.toast('success', 'Render settings unlinked');
        await reloadActiveSd();
    } catch (e) {
        page.toast('error', (e && e.message) || 'Could not unlink the render settings');
    }
    s.busy = false;
    m.redraw();
}

// ── Rendering ──────────────────────────────────────────────────────────

const ORIGIN_LABEL = { BOOK: 'chapter', SERIES: 'series', LIBRARY: 'library' };
const INPUT = 'w-full text-sm px-2 py-1 rounded border border-gray-300 dark:border-gray-600 bg-white dark:bg-gray-800 disabled:opacity-60';

function isLocked() { let st = activeStyle(); return !!(st && st.own && st.own.locked); }

/** Inputs are read-only under the active style's own lock, and in series mode when the user may not edit the series. */
function fieldsDisabled() { return isLocked() || !canEditActive(); }

function inheritedTag(name, testid) {
    if (!name) return null;
    return m('span', { 'data-testid': testid, class: 'ml-2 text-[11px] text-blue-700 dark:text-blue-300' }, 'Inherited from ' + name);
}

/**
 * The generalised source tag (sourceTag): testid pb2-style-inherited-<key> when the value comes from another hop,
 * pb2-style-source-<key> when the active style sets it itself; data-origin carries the server's origin.
 */
function sourceTagEl(tag, key) {
    if (!tag) return null;
    return m('span', { 'data-testid': (tag.inherited ? 'pb2-style-inherited-' : 'pb2-style-source-') + key, 'data-origin': tag.origin || '',
        class: 'ml-2 text-[11px] ' + (tag.inherited ? 'text-blue-700 dark:text-blue-300' : 'text-gray-500 dark:text-gray-400') }, tag.text);
}

function fieldTag(key) { return sourceTagEl(fieldSourceTag(activeStyle(), key, activeView()), key); }

function dirtyMark(key) {
    let d = activeDraft();
    return d && Object.prototype.hasOwnProperty.call(d, key)
        ? m('span', { 'data-testid': 'pb2-style-dirty-' + key, class: 'ml-1 text-amber-600', title: 'Unsaved change' }, '•') : null;
}

function textField(key, label, rows) {
    let v = draftValue(activeDraft(), activeStyle(), key);
    let locked = fieldsDisabled();
    return m('div', { class: 'mb-3' }, [
        m('div', { class: 'flex items-center text-xs font-medium text-gray-600 dark:text-gray-300 mb-1' }, [label, dirtyMark(key), fieldTag(key),
            m('span', { class: 'flex-1' }),
            m('button', { 'data-testid': 'pb2-style-clear-' + key, class: 'text-[11px] text-gray-400 hover:text-red-500 disabled:opacity-30', disabled: locked, title: 'Clear (the parent value, if any, applies again)', onclick: function () { touch(key, null); } }, 'clear')]),
        rows > 1
            ? m('textarea', { 'data-testid': 'pb2-style-' + key, class: INPUT, rows: rows, disabled: locked, value: v == null ? '' : v, oninput: function (e) { touch(key, e.target.value); } })
            : m('input', { 'data-testid': 'pb2-style-' + key, class: INPUT, type: 'text', disabled: locked, value: v == null ? '' : v, oninput: function (e) { touch(key, e.target.value); } })
    ]);
}

function selectField(key, label, options) {
    let v = draftValue(activeDraft(), activeStyle(), key);
    let cur = v ? String(v).toUpperCase() : '';
    return m('div', { class: 'mb-3' }, [
        m('div', { class: 'flex items-center text-xs font-medium text-gray-600 dark:text-gray-300 mb-1' }, [label, dirtyMark(key), fieldTag(key)]),
        m('select', { 'data-testid': 'pb2-style-' + key, class: INPUT, disabled: fieldsDisabled(), value: cur, onchange: function (e) { touch(key, e.target.value); } },
            options.map(function (o) { return m('option', { value: o, selected: o === cur }, o); }))
    ]);
}

function numberField(key, label) {
    let v = draftValue(activeDraft(), activeStyle(), key);
    return m('div', { class: 'mb-3' }, [
        m('div', { class: 'flex items-center text-xs font-medium text-gray-600 dark:text-gray-300 mb-1' }, [label, dirtyMark(key), fieldTag(key)]),
        m('input', { 'data-testid': 'pb2-style-' + key, class: INPUT, type: 'number', min: 0, step: 8, disabled: fieldsDisabled(), value: v == null || v === 0 ? '' : v, oninput: function (e) { touch(key, e.target.value); } })
    ]);
}

/**
 * Photoreal. In chapter mode on a chapter with a style of its own the value is pinned by that style (a server
 * limitation), so it is labelled as such — never as something the user chose — with a one-line note.
 */
function renderPhotorealField() {
    let st = activeStyle();
    let d = activeDraft();
    let pinned = !inSeriesMode() && photorealPinned(st);
    let tag = pinned
        ? m('span', { 'data-testid': 'pb2-style-photoreal-pinned', class: 'ml-2 text-[11px] text-gray-500 dark:text-gray-400' }, 'Pinned by this chapter\'s style')
        : fieldTag('photoreal');
    return m('div', { class: 'mb-3' }, [
        m('label', { class: 'flex items-center gap-2 text-xs' }, [
            m('input', { 'data-testid': 'pb2-style-photoreal', type: 'checkbox', disabled: fieldsDisabled(), checked: !!draftValue(d, st, 'photoreal'), onchange: function (e) { touch('photoreal', e.target.checked); } }),
            'Photoreal', dirtyMark('photoreal'), tag
        ]),
        pinned ? m('div', { 'data-testid': 'pb2-style-photoreal-pinned-note', class: 'mt-0.5 text-[11px] text-gray-400' },
            'A chapter that has a style of its own always carries its own photoreal value, so the series value does not apply here.') : null
    ]);
}

/**
 * The model control of one task row: a dropdown of the installed models for the task (taskModelOptions); while the
 * list is loading, or when it could not be read, the free-text input so editing is never blocked, with a one-line
 * notice once the read has failed. Both write the same draft value ('' → null on Save).
 */
function taskModelInput(task, v, info) {
    let cur = v == null ? '' : String(v);
    let disabled = fieldsDisabled();
    let opts = taskModelOptions(info, cur);
    if (opts) {
        let chosen = opts.find(function (o) { return o.value === cur; });
        return [
            m('select', { 'data-testid': 'pb2-style-taskModel-' + task, class: INPUT, disabled: disabled, value: cur,
                onchange: function (e) { touchTaskModel(task, e.target.value); } },
                opts.map(function (o) {
                    return m('option', { value: o.value, selected: o.value === cur, 'data-missing': o.missing ? '1' : null, 'data-skipped': o.skipped ? '1' : null }, o.label);
                })),
            chosen && chosen.skipped ? m('div', { 'data-testid': 'pb2-style-taskModel-skipped-' + task, class: 'text-[11px] text-amber-700 dark:text-amber-400' },
                'The resolver will skip this model (' + skipReasonText(chosen.reason) + ') and render with the next fallback.') : null
        ];
    }
    let failed = !!(info && !info.loading);
    return [
        m('input', { 'data-testid': 'pb2-style-taskModel-' + task, class: INPUT, type: 'text', placeholder: 'default', disabled: disabled,
            value: cur, oninput: function (e) { touchTaskModel(task, e.target.value); } }),
        failed ? m('div', { 'data-testid': 'pb2-style-taskModel-fallback-' + task, class: 'text-[11px] text-amber-700 dark:text-amber-400' },
            'Installed-model list unavailable — type the model name') : null
    ];
}

function renderTaskModels() {
    let st = activeStyle();
    let d = activeDraft();
    return m('div', { 'data-testid': 'pb2-style-task-models', class: 'mb-3' }, [
        m('div', { class: 'text-xs font-medium text-gray-600 dark:text-gray-300 mb-1' }, 'Models by task'),
        m('table', { class: 'w-full text-xs' }, [
            m('thead', m('tr', { class: 'text-left text-gray-500' }, [m('th', { class: 'py-1' }, 'Task'), m('th', 'Model'), m('th', 'Availability')])),
            m('tbody', STYLE_TASKS.map(function (task) {
                let v = draftTaskModel(d, st, task);
                let info = taskInfo[task];
                let av = taskAvailability(info);
                let dirty = d.taskModels && Object.prototype.hasOwnProperty.call(d.taskModels, task);
                let listed = av.models && av.models.length ? av.models.map(function (x) { return typeof x === 'string' ? x : (x && x.listedName) || ''; }).filter(Boolean) : [];
                return m('tr', { 'data-task': task, class: 'border-t border-gray-100 dark:border-gray-700 align-top' }, [
                    m('td', { class: 'py-1 pr-2 font-medium whitespace-nowrap' }, [task, dirty ? m('span', { 'data-testid': 'pb2-style-dirty-taskModels-' + task, class: 'ml-1 text-amber-600' }, '•') : null,
                        sourceTagEl(taskModelSourceTag(st, task, activeView()), 'taskModels-' + task)]),
                    m('td', { class: 'py-1 pr-2' }, taskModelInput(task, v, info)),
                    m('td', { 'data-testid': 'pb2-style-task-availability-' + task, 'data-unavailable': av.unavailable ? '1' : '0', class: 'py-1 text-gray-600 dark:text-gray-300' }, [
                        info && info.loading ? 'checking…' : (av.text || ''),
                        av.deploymentDefault && av.deploymentDefault.model ? m('div', { class: 'text-[11px] text-gray-400' }, 'deployment default: ' + av.deploymentDefault.model) : null,
                        v && listed.length && listed.indexOf(v) < 0 ? m('div', { 'data-testid': 'pb2-style-model-missing-' + task, class: 'text-[11px] text-amber-700 dark:text-amber-400' }, 'Not in the installed-model list') : null
                    ])
                ]);
            }))
        ])
    ]);
}

function renderChain() {
    let style = activeStyle();
    if (!style) return null;
    let own = style.own;
    let ownLabel = inSeriesMode() ? '(this series)' : '(this book)';
    return m('div', { 'data-testid': 'pb2-style-chain', class: 'mb-4 text-xs' }, [
        m('div', { class: 'font-medium text-gray-600 dark:text-gray-300 mb-1' }, 'Resolution chain'),
        style.chain.length
            ? m('ol', { class: 'space-y-0.5' }, style.chain.map(function (h, i) {
                let isOwn = own && own.objectId === h.objectId;
                return m('li', { 'data-testid': 'pb2-style-hop', 'data-own': isOwn ? '1' : '0', 'data-origin': h.origin || '', class: 'flex items-center gap-2' }, [
                    m('span', { class: 'text-gray-400' }, (i + 1) + '.'),
                    m('span', { class: isOwn ? 'font-semibold' : '' }, h.name || h.objectId),
                    m('span', { class: 'px-1.5 rounded bg-gray-100 dark:bg-gray-700 text-gray-600 dark:text-gray-300' }, h.scope || ''),
                    h.origin ? m('span', { 'data-testid': 'pb2-style-hop-origin', class: 'text-[11px] text-gray-500' }, ORIGIN_LABEL[h.origin] || h.origin) : null,
                    h.locked ? m('span', { class: 'material-symbols-outlined text-sm text-amber-600', title: 'locked' }, 'lock') : null,
                    isOwn ? m('span', { class: 'text-gray-400' }, ownLabel) : null
                ]);
            }))
            : m('div', { class: 'text-gray-400 italic' }, inSeriesMode()
                ? 'The series has no style of its own yet — defaults apply. Save any field to create one.'
                : 'No style of its own yet — defaults apply. Save any field to create one.'),
        style.cycleDetected ? m('div', { 'data-testid': 'pb2-style-cycle', class: 'mt-1 text-amber-700 dark:text-amber-400' }, 'The parent chain contains a cycle; resolution stopped where it repeated.') : null,
        style.truncatedAt != null || style.truncatedModel ? m('div', { 'data-testid': 'pb2-style-truncated', class: 'mt-1 text-amber-700 dark:text-amber-400' },
            'The chain was truncated' + (style.truncatedAt != null ? ' at hop ' + style.truncatedAt : '') + (style.truncatedModel ? ' (' + style.truncatedModel + ')' : '') + '.') : null,
        !style.complete ? m('div', { 'data-testid': 'pb2-style-incomplete', class: 'mt-1 text-amber-700 dark:text-amber-400' }, 'Some hops could not be read; the effective values may be incomplete.') : null
    ]);
}

function renderSdSection() {
    let locked = fieldsDisabled();
    let sd = activeSd();
    let ser = inSeriesMode();
    let head = m('div', { class: 'flex items-center gap-2 text-xs font-medium text-gray-600 dark:text-gray-300 mb-1' }, ['Render settings (SD config)', dirtyMark('sdConfig')]);
    let body;
    if (sd.loading) {
        body = m('div', { class: 'text-xs text-gray-500' }, 'Loading render settings…');
    } else if (sd.error) {
        body = m('div', { 'data-testid': 'pb2-style-sd-error', class: 'text-xs text-red-500' }, sd.error);
    } else if (sd.mode === 'own') {
        body = [
            m('div', { 'data-testid': 'pb2-style-sd-own', class: 'text-xs text-gray-600 dark:text-gray-300 mb-2' }, [ser ? 'This series\' own: ' : 'This book\'s own: ', m('span', { class: 'font-medium' }, sd.name || sd.oid),
                m('span', { class: 'text-gray-400 ml-2' }, 'Steps come from the quality preset above.')]),
            m('div', { 'data-testid': 'pb2-style-sd-style-note', class: 'text-xs text-gray-500 mb-2' }, 'Style is set by the Book Style description above, not by these render settings.'),
            sd.inst ? m('fieldset', { 'data-testid': 'pb2-style-sd-fields', disabled: locked, class: locked ? 'opacity-60' : '' },
                m(SdConfigPanel, { inst: sd.inst, models: sdModels, loras: sdLoras, hideFields: ['steps', 'style'], onChange: function () { m.redraw(); } })) : null,
            m('div', { class: 'flex gap-2 mt-2' }, [
                m('button', { 'data-testid': 'pb2-style-sd-save', class: BTN, disabled: sd.busy || locked || !sd.inst || !(sd.inst.changes && sd.inst.changes.length), onclick: saveSdConfig }, 'Save render settings'),
                m('button', { 'data-testid': 'pb2-style-sd-unlink', class: BTN, disabled: sd.busy || locked, title: 'Clear sdConfig on this style (the parent value, if any, applies again)', onclick: unlinkSdConfig }, 'Unlink')
            ])
        ];
    } else if (sd.mode === 'inherited') {
        body = [
            m('div', { 'data-testid': 'pb2-style-sd-inherited', class: 'text-xs text-gray-600 dark:text-gray-300 mb-2' }, [
                m('span', { class: 'font-medium' }, sd.name || sd.oid),
                sd.fromTag ? m('span', { 'data-testid': 'pb2-style-inherited-sdConfig', class: 'ml-2 text-[11px] text-blue-700 dark:text-blue-300' }, sd.fromTag)
                    : inheritedTag(sd.fromName, 'pb2-style-inherited-sdConfig'),
                ' — read-only here.'
            ]),
            m('button', { 'data-testid': 'pb2-style-sd-override', class: BTN, disabled: sd.busy || locked, onclick: createSdOverride }, ser ? 'Create series override' : 'Create book override')
        ];
    } else if (sd.mode === 'book') {
        body = [
            m('div', { 'data-testid': 'pb2-style-sd-book', class: 'text-xs text-gray-600 dark:text-gray-300 mb-2' }, ['No style sets render settings; the book record has its own: ', m('span', { class: 'font-medium' }, sd.name || sd.oid)]),
            m('div', { class: 'flex gap-2' }, [
                m('button', { 'data-testid': 'pb2-style-sd-use-book', class: BTN, disabled: sd.busy || locked, onclick: useBookSdConfig }, 'Use book render settings'),
                m('button', { 'data-testid': 'pb2-style-sd-create', class: BTN, disabled: sd.busy || locked, onclick: function () { createSdConfig(null); } }, 'Create render settings')
            ])
        ];
    } else {
        body = [
            m('div', { 'data-testid': 'pb2-style-sd-none', class: 'text-xs text-gray-500 mb-2' }, ser
                ? 'No render settings in the series style chain; the deployment defaults apply. Created render settings go in the series style group.'
                : 'No render settings in the style chain or on the book; the deployment defaults apply.'),
            m('button', { 'data-testid': 'pb2-style-sd-create', class: BTN, disabled: sd.busy || locked, onclick: function () { createSdConfig(null); } }, 'Create render settings')
        ];
    }
    return m('div', { 'data-testid': 'pb2-style-sd', class: 'mb-4 p-3 rounded border border-gray-200 dark:border-gray-700' }, [head, body]);
}

/**
 * opts.embedded: the editor is inlined in another surface (the wizard's step 4), so there is no "Back to book"
 * (that would route away from under the wizard dialog).
 */
export function renderStyleHeader(opts) {
    if (inSeriesMode()) return renderSeriesHeader(opts);
    let embedded = !!(opts && opts.embedded);
    let own = style && style.own;
    let locked = isLocked();
    let dirty = !!(draft && Object.keys(draft).length);
    return pageHeader({
        bar: !!(opts && opts.bar),
        back: embedded ? null : { testid: 'pb2-style-back', title: 'Back to book', onclick: function () { m.route.set('/picture-book/v2/' + bookObjectId); } },
        title: 'Book style',
        meta: [
            own ? metaText(own.name, { 'data-testid': 'pb2-style-own-name' }) : null,
            locked ? chip('Locked' + (style.lockedBy ? ' by ' + hopName(style, style.lockedBy) : ''), 'amber', { 'data-testid': 'pb2-style-locked' }) : null
        ],
        refresh: { testid: 'pb2-style-refresh', disabled: loading, onclick: function () { loadStyle({ reprobe: true }); } },
        actions: [m('button', {
            'data-testid': 'pb2-style-lock',
            class: BTN,
            disabled: lockBusy || !own,
            title: own ? (locked ? 'Unlock the style' : 'Lock the style against edits') : 'The book has no style of its own to lock; save a field first',
            onclick: toggleLock
        }, [m('span', { class: 'material-symbols-outlined text-sm align-middle mr-1' }, locked ? 'lock_open' : 'lock'), locked ? 'Unlock' : 'Lock']),
        m('button', {
            'data-testid': 'pb2-style-save',
            class: BTN_PRIMARY,
            disabled: saving || !dirty || locked,
            onclick: saveStyle
        }, saving ? 'Saving…' : 'Save')]
    });
}

/** Series mode header: the series name, its own lock, Save → PUT /series/{id}/style. Save / Lock disabled with a reason when !canEdit. */
function renderSeriesHeader(opts) {
    let embedded = !!(opts && opts.embedded);
    let own = series && series.own;
    let locked = isLocked();
    let canEdit = canEditActive();
    let dirty = !!(seriesDraft && Object.keys(seriesDraft).length);
    return pageHeader({
        bar: !!(opts && opts.bar),
        back: embedded ? null : { testid: 'pb2-style-back', title: 'Back to book', onclick: function () { m.route.set('/picture-book/v2/' + bookObjectId); } },
        title: 'Series style',
        meta: [
            series && series.seriesName ? metaText(series.seriesName, { 'data-testid': 'pb2-series-style-name' }) : null,
            own ? metaText(own.name, { 'data-testid': 'pb2-style-own-name' }) : null,
            locked ? chip('Locked' + (series.lockedBy ? ' by ' + hopName(series, series.lockedBy) : ''), 'amber', { 'data-testid': 'pb2-style-locked' }) : null
        ],
        refresh: { testid: 'pb2-style-refresh', disabled: seriesLoading, onclick: function () { loadSeries(); } },
        actions: [m('button', {
            'data-testid': 'pb2-style-lock',
            class: BTN,
            disabled: seriesLockBusy || !own || !canEdit,
            title: !canEdit ? NO_EDIT_TITLE : (own ? (locked ? 'Unlock the series style' : 'Lock the series style against edits') : 'The series has no style of its own to lock; save a field first'),
            onclick: toggleSeriesLock
        }, [m('span', { class: 'material-symbols-outlined text-sm align-middle mr-1' }, locked ? 'lock_open' : 'lock'), locked ? 'Unlock' : 'Lock']),
        m('button', {
            'data-testid': 'pb2-style-save',
            class: BTN_PRIMARY,
            disabled: seriesSaving || !dirty || locked || !canEdit,
            title: !canEdit ? NO_EDIT_TITLE : undefined,
            onclick: saveSeriesStyle
        }, seriesSaving ? 'Saving…' : 'Save')]
    });
}

/** "This chapter" / "Series" — only for a chapter of a series (style.seriesObjectId). */
function renderModeToggle() {
    if (!style || !style.seriesObjectId) return null;
    let btn = function (value, label, testid) {
        let active = mode === value;
        return m('button', {
            'data-testid': testid, 'aria-pressed': active ? 'true' : 'false', 'data-active': active ? '1' : '0', type: 'button',
            class: 'px-3 py-1 text-xs ' + (active ? 'bg-blue-600 text-white' : 'bg-white dark:bg-gray-800 text-gray-700 dark:text-gray-200 hover:bg-gray-100 dark:hover:bg-gray-700'),
            onclick: function () { setStyleMode(value); }
        }, label);
    };
    return m('div', { 'data-testid': 'pb2-style-scope', class: 'mb-3 flex items-center gap-2 text-xs' }, [
        m('span', { class: 'text-gray-500' }, 'Edit the style of'),
        m('div', { class: 'inline-flex rounded border border-gray-300 dark:border-gray-600 overflow-hidden' }, [
            btn('chapter', 'This chapter', 'pb2-style-scope-chapter'),
            btn('series', 'Series', 'pb2-style-scope-series')
        ])
    ]);
}

/** Chapter mode: the chapter's style resolves through a locked series style → name it (the server refuses edits with a 409). */
function seriesLockedBy(st) {
    if (!st || !st.seriesObjectId || !st.lockedBy) return null;
    if (st.own && st.own.objectId === st.lockedBy) return null;
    let hop = (st.chain || []).find(function (h) { return h && h.objectId === st.lockedBy; });
    if (st.lockedBy === st.seriesStyleObjectId || (hop && hop.origin === 'SERIES')) return hopName(st, st.lockedBy);
    return null;
}

/** Series mode: one row per chapter with its own overrides, and Clear override. */
function renderOverridesPanel() {
    if (!series) return null;
    let rows = series.chapters;
    return m('div', { 'data-testid': 'pb2-series-style-overrides', class: 'mb-4 p-3 rounded border border-gray-200 dark:border-gray-700 text-xs' }, [
        m('div', { class: 'font-medium text-gray-600 dark:text-gray-300 mb-1' }, 'Chapter overrides'),
        rows.length ? m('ul', { class: 'space-y-1' }, rows.map(function (ch) {
            let list = chapterOverrideList(ch);
            let busy = clearBusy === ch.bookObjectId;
            return m('li', { 'data-testid': 'pb2-series-style-override-row', 'data-book': ch.bookObjectId || '', class: 'flex flex-wrap items-center gap-2 py-1 border-t border-gray-100 dark:border-gray-700' }, [
                m('span', { class: 'font-medium' }, (ch.chapter != null ? ch.chapter + '. ' : '') + chapterLabel(ch)),
                ch.ownLocked ? m('span', { 'data-testid': 'pb2-series-style-override-locked', class: 'material-symbols-outlined text-sm text-amber-600', title: 'This chapter\'s own style is locked' }, 'lock') : null,
                list.length
                    ? list.map(function (f) { return m('span', { 'data-testid': 'pb2-series-style-override-chip', class: 'px-1.5 rounded bg-blue-50 dark:bg-blue-900/30 text-blue-800 dark:text-blue-200' }, f); })
                    : (ch.ownStyleObjectId ? m('span', { class: 'text-gray-400' }, 'no overridden fields') : m('span', { class: 'text-gray-400' }, 'inherits the series style')),
                ch.photorealPinned ? m('span', { 'data-testid': 'pb2-series-style-photoreal-pinned', class: 'text-gray-500', title: 'A chapter that has a style of its own always carries its own photoreal value' }, 'photoreal pinned by its own style') : null,
                ch.ownUnreadable ? m('span', { 'data-testid': 'pb2-series-style-own-unreadable', class: 'text-amber-700 dark:text-amber-400' }, 'its own style could not be read') : null,
                ch.parent ? m('span', { class: 'text-gray-500' }, 'parent: ' + (typeof ch.parent === 'object' ? (ch.parent.name || ch.parent.objectId) : ch.parent)) : null,
                m('span', { class: 'flex-1' }),
                list.length ? m('button', { 'data-testid': 'pb2-series-style-clear-override', 'data-book': ch.bookObjectId || '', class: BTN, disabled: !!clearBusy,
                    title: 'Remove this chapter\'s own values so it inherits them from the series', onclick: function () { clearChapterOverride(ch); } }, busy ? 'Clearing…' : 'Clear override') : null
            ]);
        })) : m('div', { class: 'text-gray-400 italic' }, 'No chapters.'),
        series.chaptersTruncated ? m('div', { 'data-testid': 'pb2-series-style-chapters-truncated', class: 'mt-1 text-amber-700 dark:text-amber-400' },
            'Only the first ' + rows.length + ' chapters are listed; the series has more.') : null
    ]);
}

export function renderStyleBody() {
    if (loading && !style) return m('div', { class: 'text-sm text-gray-500 text-center py-12' }, 'Loading book style...');
    if (error) return m('div', { 'data-testid': 'pb2-style-error', class: 'text-red-500 text-sm text-center py-12' }, error);
    if (!style) return null;
    if (inSeriesMode() && !series) {
        return m('div', { class: 'max-w-3xl mx-auto w-full' }, [
            renderModeToggle(),
            seriesError ? m('div', { 'data-testid': 'pb2-series-style-error', class: 'text-red-500 text-sm text-center py-12' }, seriesError)
                : m('div', { class: 'text-sm text-gray-500 text-center py-12' }, 'Loading series style...')
        ]);
    }
    let st = activeStyle();
    let d = activeDraft();
    let ser = inSeriesMode();
    let pf = draftValue(d, st, 'pageFormat');
    let locked = isLocked();
    let seriesLock = ser ? null : seriesLockedBy(style);
    const BANNER = 'mb-3 text-xs px-3 py-2 rounded bg-amber-50 dark:bg-amber-900/20 text-amber-800 dark:text-amber-200';
    return m('div', { class: 'max-w-3xl mx-auto w-full' }, [
        renderModeToggle(),
        locked ? m('div', { 'data-testid': 'pb2-style-locked-banner', class: BANNER },
            ser ? 'The series style is locked — unlock it before editing.' : 'This style is locked — unlock it before editing.') : null,
        seriesLock ? m('div', { 'data-testid': 'pb2-style-series-locked-banner', class: BANNER },
            'Locked by the series style ' + seriesLock + ' — the server refuses edits to this chapter\'s style until the series style is unlocked (switch to Series to unlock it).') : null,
        ser && !canEditActive() ? m('div', { 'data-testid': 'pb2-series-style-no-edit', class: 'mb-3 text-xs px-3 py-2 rounded bg-gray-50 dark:bg-gray-800 text-gray-600 dark:text-gray-300' },
            NO_EDIT_TITLE + '; the values are shown read-only.') : null,
        ser && affectedLocked.length ? m('div', { 'data-testid': 'pb2-series-style-affected-locked', class: BANNER }, affectedLockedText(affectedLocked)) : null,
        renderChain(),
        missingDescription(st, d) ? m('div', { 'data-testid': 'pb2-style-no-description', class: BANNER },
            ser ? 'No series style description: chapters that do not set their own get no look from the series. Fill from a preset or write a description.'
                : 'No style description: nothing tells the renderer what this book should look like, so every image picks its own look. Fill from a preset or write a description.') : null,
        m('div', { class: 'grid grid-cols-1 md:grid-cols-2 gap-x-6' }, [
            m('div', [
                renderPresetField(),
                textField('description', 'Description', 3),
                textField('exclusions', 'Exclusions (negative)', 2),
                textField('palette', 'Palette', 1),
                renderPhotorealField()
            ]),
            m('div', [
                selectField('qualityPreset', 'Quality preset', STYLE_QUALITY_PRESETS),
                selectField('pageFormat', 'Page format', STYLE_PAGE_FORMATS),
                String(pf || '').toUpperCase() === 'CUSTOM' ? m('div', { class: 'grid grid-cols-2 gap-3' }, [numberField('customWidth', 'Custom width'), numberField('customHeight', 'Custom height')]) : null
            ])
        ]),
        renderTaskModels(),
        renderSdSection(),
        ser ? renderOverridesPanel() : null,
        m('div', { 'data-testid': 'pb2-style-reference-images', class: 'mb-4 text-xs text-gray-400 italic' }, 'Reference images: no style-level reference-image routes exist yet (Phase 4).')
    ]);
}

/**
 * Point the editor at a book (olio.pb.book objectId) and (re)load it: the route's oninit, and the wizard's
 * step 4, which inlines renderStyleHeader({embedded}) / renderStyleBody the way step 3 inlines the characters.
 * Entering the workspace Style section calls this twice for one book (pbWorkspace.onEnter → loadStyleStatus, then
 * styleSection.init): a call for the same book while its load is still in flight shares that load instead of
 * starting a second one, which would re-probe GET /olio/illustration/models for every task.
 */
export function initStyleEditor(id) {
    if (id && id === bookObjectId && loading && loadPromise) return loadPromise;
    if (id && id !== bookObjectId) {
        bookObjectId = id;
        style = null;
        error = null;
        draft = {};
        book = null;
        taskInfo = {};
        sd = { mode: 'none', oid: null, name: null, fromName: null, inst: null, loading: false, error: null, busy: false };
        resetSeriesState();
    }
    if (!bookObjectId) return undefined;
    let p = loadStyle();
    loadPromise = p;
    Promise.resolve(p).then(function () { if (loadPromise === p) loadPromise = null; }, function () { if (loadPromise === p) loadPromise = null; });
    return p;
}

function resetSeriesState() {
    mode = 'chapter';
    series = null;
    seriesLoading = false;
    seriesError = null;
    seriesDraft = {};
    seriesSaving = false;
    seriesLockBusy = false;
    seriesSeq++;
    seriesSd = Object.assign({}, SD_EMPTY);
    affectedLocked = [];
    clearBusy = null;
}

/** Read-only view of the editor's state for a host surface (the wizard's step-4 finish gate). */
export function styleEditorState() {
    return { bookObjectId, style, draft, loading, saving, error, mode };
}

const styleView = {
    oninit: function (vnode) {
        initStyleEditor(vnode.attrs.bookObjectId);
    },
    view: function () {
        return m('div', { 'data-testid': 'pb2-style', class: 'p-4 flex flex-col h-full' }, [
            renderStyleHeader(),
            m('div', { class: 'flex-1 overflow-y-auto' }, renderStyleBody())
        ]);
    }
};

// ── Edit › Style (aiDocs/PictureBookUxConsistencyDesign.md §5.3) ───────

/** The active mode's draft (chapter draft, or the series draft in Series mode). */
function styleIsDirty() { let d = activeDraft(); return !!(d && Object.keys(d).length); }

/** The dirty-guard source for the Style section: label, save and discard follow the active mode. */
const dirtySource = {
    get label() { return inSeriesMode() ? 'Series style' : 'Book style'; },
    isDirty: styleIsDirty,
    save: function () { return inSeriesMode() ? saveSeriesStyle() : saveStyle(); },
    discard: function () { if (inSeriesMode()) seriesDraft = {}; else draft = {}; }
};

/**
 * The workspace section adapter (components/bookWorkspace.js). The body is the editor as the wizard embeds it;
 * the toolbar is the editor's own header without "Back to book" (the rail is the navigation). The draft is
 * registered with the dirty guard so leaving the section with unsaved fields asks Save / Discard / Stay.
 */
export const styleSection = {
    dirtyKeys: ['pb-style'],
    init: function (ctx) {
        registerDirty('pb-style', dirtySource);
        initStyleEditor(ctx.bookObjectId);
    },
    remove: function () { unregisterDirty('pb-style'); },
    toolbar: function () { return renderStyleHeader({ embedded: true, bar: true }); },
    body: function () { return renderStyleBody(); },
    /** ⚠ when the book has no style description (the render gate's reason), ✓ when it has one, unknown before load. */
    status: function (ctx) {
        if (!style || bookObjectId !== ctx.bookObjectId) return null;
        return missingDescription(style, {}) ? { kind: 'attention', title: 'No style description — required before rendering' } : { kind: 'ok', title: 'The book has a style' };
    }
};

/** Load the style for the rail's status without opening the section (workspace onEnter). */
export function loadStyleStatus(id) {
    if (!id) return;
    if (id !== bookObjectId) return initStyleEditor(id);
    if (!style && !loading) return loadStyle();
}

// ── Test seams ─────────────────────────────────────────────────────────

export function __styleStateForTest() {
    return { bookObjectId, style, loading, error, draft, saving, lockBusy, taskInfo, book, sd, sdModels, sdLoras,
        mode, series, seriesLoading, seriesError, seriesDraft, seriesSaving, seriesLockBusy, seriesSd, affectedLocked, clearBusy };
}

export function __setStyleStateForTest(s) {
    s = s || {};
    if ('bookObjectId' in s) bookObjectId = s.bookObjectId;
    if ('style' in s) style = s.style;
    if ('loading' in s) loading = s.loading;
    if ('loading' in s) loadPromise = null;
    if ('error' in s) error = s.error;
    if ('draft' in s) draft = s.draft || {};
    if ('saving' in s) saving = s.saving;
    if ('lockBusy' in s) lockBusy = s.lockBusy;
    if ('taskInfo' in s) taskInfo = s.taskInfo || {};
    if ('book' in s) book = s.book;
    if ('sd' in s) sd = Object.assign({ mode: 'none', oid: null, name: null, fromName: null, inst: null, loading: false, error: null, busy: false }, s.sd || {});
    if ('sdModels' in s) sdModels = s.sdModels || [];
    if ('sdLoras' in s) sdLoras = s.sdLoras || [];
    if ('mode' in s) mode = s.mode === 'series' ? 'series' : 'chapter';
    if ('series' in s) series = s.series;
    if ('seriesLoading' in s) seriesLoading = s.seriesLoading;
    if ('seriesError' in s) seriesError = s.seriesError;
    if ('seriesDraft' in s) seriesDraft = s.seriesDraft || {};
    if ('seriesSaving' in s) seriesSaving = s.seriesSaving;
    if ('seriesLockBusy' in s) seriesLockBusy = s.seriesLockBusy;
    if ('seriesSd' in s) seriesSd = Object.assign({}, SD_EMPTY, s.seriesSd || {});
    if ('affectedLocked' in s) affectedLocked = s.affectedLocked || [];
    if ('clearBusy' in s) clearBusy = s.clearBusy || null;
}

export const routes = {
    '/picture-book/:bookObjectId/style': {
        oninit: function (vnode) { styleView.oninit(vnode); },
        onupdate: function (vnode) {
            let id = vnode.attrs.bookObjectId;
            if (id && id !== bookObjectId) styleView.oninit(vnode);
        },
        view: function () { return layout(pageLayout(m(styleView))); }
    }
};
