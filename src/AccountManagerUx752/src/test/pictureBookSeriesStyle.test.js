// @vitest-environment jsdom
/**
 * PictureBook series-level style in the chapter's Style section (Edit > Style).
 *
 * Why: a chapter of a series gets a "This chapter" / "Series" toggle. Series mode binds the SAME field renderers to
 * GET /series/{series}/style, saves a sparse PUT /series/{series}/style, locks through POST /series/{series}/style/lock,
 * creates render settings in the series DTO's styleGroupId, and lists the chapters' overrides with a Clear override
 * (POST /{chapter}/style/clear) whose toast Undo re-PUTs `previous` to that chapter's book style. Source tags follow
 * the server's origins (BOOK / SERIES / LIBRARY, any case). The wire shapes below are the backend contract as briefed
 * (2026-12-04); they are not live captures — the endpoints were being built in parallel.
 * fetch is mocked at the boundary; Dialog.confirm / Dialog.open are the only other seams.
 */
import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest';
import { page } from '../core/pageClient.js';
import { am7client } from '../core/am7client.js';
import { am7sd } from '../components/sdConfig.js';
import { Dialog } from '../components/dialogCore.js';
import { normalizeStyle, normalizeSeriesStyle, getSeriesStyle, clearStyleOverride } from '../workflows/pictureBookWorkflow.js';
import {
    sourceTag, fieldSourceTag, taskModelSourceTag, photorealPinned, undoBodyFromPrevious, seriesSdGroup, sdCreateBody,
    setStyleMode, loadSeries, saveSeriesStyle, toggleSeriesLock, clearChapterOverride, createSdConfig, saveStyle,
    renderStyleHeader, renderStyleBody, __styleStateForTest, __setStyleStateForTest
} from '../features/pictureBookStyle.js';

function jsonResponse(status, body) {
    let text = typeof body === 'string' ? body : JSON.stringify(body);
    return { ok: status >= 200 && status < 300, status, text: async () => text, json: async () => JSON.parse(text) };
}

function findByTestId(vnode, testid) {
    let found = null;
    (function walk(v) {
        if (!v || found) return;
        if (Array.isArray(v)) { v.forEach(walk); return; }
        if (v.attrs && v.attrs['data-testid'] === testid) { found = v; return; }
        walk(v.children);
    })(vnode);
    return found;
}

function findAllByTestId(vnode, testid) {
    let out = [];
    (function walk(v) {
        if (!v) return;
        if (Array.isArray(v)) { v.forEach(walk); return; }
        if (v.attrs && v.attrs['data-testid'] === testid) out.push(v);
        walk(v.children);
    })(vnode);
    return out;
}

function textOf(v) {
    if (v == null || v === false) return '';
    if (typeof v === 'string' || typeof v === 'number') return String(v);
    if (Array.isArray(v)) return v.map(textOf).join('');
    if (v.tag === '#') return String(v.children);
    if (v.text != null) return String(v.text);
    return textOf(v.children);
}

function rel(u) { return String(u).replace(/^.*\/rest\//, '/rest/'); }
const PB = '/rest/olio/picture-book';

// Chapter B2 of series S1: its own style CST sets description + photoreal; palette comes from the series style SST,
// exclusions from SPAR (a parent of the series style), the location task model from LIB (a library style).
const CH_STYLE = {
    bookObjectId: 'B2', seriesObjectId: 'S1', seriesStyleObjectId: 'SST',
    own: { objectId: 'CST', name: 'ch2-style', scope: 'BOOK', locked: false, fields: { description: 'own desc', photoreal: false } },
    effective: {
        fields: { description: 'own desc', palette: 'sepia', exclusions: 'blur', photoreal: false },
        sources: { description: 'CST', palette: 'SST', exclusions: 'SPAR', photoreal: 'CST' },
        origins: { description: 'book', palette: 'series', exclusions: 'Series', photoreal: 'BOOK' },
        taskModels: { location: 'y.safetensors' }, taskModelSources: { location: 'LIB' },
        qualityPreset: 'standard', pageFormat: 'square'
    },
    chain: [
        { objectId: 'CST', name: 'ch2-style', scope: 'BOOK', locked: false, origin: 'book' },
        { objectId: 'SST', name: 'harbor-series-style', scope: 'SERIES', locked: false, origin: 'series' },
        { objectId: 'SPAR', name: 'house-parent', scope: 'SERIES', locked: false, origin: 'series' },
        { objectId: 'LIB', name: 'lib-style', scope: 'LIBRARY', locked: false, origin: 'library' }
    ],
    complete: true
};

const SERIES_DTO = {
    seriesObjectId: 'S1', seriesName: 'Harbor Tales', canEdit: true, styleGroupId: 4242,
    own: { objectId: 'SST', name: 'harbor-series-style', scope: 'SERIES', locked: false, fields: { palette: 'sepia' } },
    effective: {
        fields: { palette: 'sepia', exclusions: 'blur' }, sources: { palette: 'SST', exclusions: 'SPAR' }, origins: { palette: 'series', exclusions: 'series' },
        taskModels: { location: 'y.safetensors' }, taskModelSources: { location: 'LIB' }, qualityPreset: 'STANDARD', pageFormat: 'SQUARE'
    },
    chain: [
        { objectId: 'SST', name: 'harbor-series-style', scope: 'SERIES', locked: false, origin: 'SERIES' },
        { objectId: 'SPAR', name: 'house-parent', scope: 'SERIES', locked: false, origin: 'SERIES' },
        { objectId: 'LIB', name: 'lib-style', scope: 'LIBRARY', locked: false, origin: 'LIBRARY' }
    ],
    complete: true,
    chapters: [
        { bookObjectId: 'B1', name: 'Chapter One', slug: 'ch1', chapter: 1, ownStyleObjectId: 'C1ST', ownLocked: false, overrides: ['description'], taskModelOverrides: ['portrait'], photorealPinned: true },
        { bookObjectId: 'B2', name: 'Chapter Two', slug: 'ch2', chapter: 2, ownStyleObjectId: 'CST', ownUnreadable: true, overrides: [], photorealPinned: true },
        { bookObjectId: 'B3', name: 'Chapter Three', slug: 'ch3', chapter: 3 }
    ],
    chaptersTruncated: true
};

const STANDALONE = { bookObjectId: 'B9', own: { objectId: 'OWN9', name: 'solo', fields: { description: 'x' } },
    effective: { fields: { description: 'x' }, sources: { description: 'OWN9' }, origins: { description: 'BOOK' } }, chain: [{ objectId: 'OWN9', name: 'solo', scope: 'BOOK', origin: 'BOOK' }] };

let origFetch;

beforeEach(() => {
    origFetch = global.fetch;
    __setStyleStateForTest({ bookObjectId: 'B2', style: normalizeStyle(CH_STYLE), loading: false, error: null, draft: {}, saving: false, lockBusy: false,
        taskInfo: {}, book: { objectId: 'B2', groupId: 77, groupPath: '/book' }, sd: {}, sdModels: [], sdLoras: [],
        mode: 'chapter', series: null, seriesLoading: false, seriesError: null, seriesDraft: {}, seriesSaving: false, seriesLockBusy: false, seriesSd: {}, affectedLocked: [], clearBusy: null });
    vi.spyOn(page, 'toast').mockImplementation(() => {});
    vi.spyOn(am7client, 'getFull').mockResolvedValue(null);
});

afterEach(() => {
    global.fetch = origFetch;
    vi.restoreAllMocks();
});

/** A fetch mock that records {method, url, body, cache} and answers from a route table (first match wins). */
function mockFetch(routes) {
    let calls = [];
    global.fetch = vi.fn(async (u, o) => {
        let method = (o && o.method) || 'GET';
        let url = rel(u);
        calls.push({ method, url, body: o && o.body ? JSON.parse(o.body) : undefined, cache: o && o.cache });
        for (let r of routes) {
            if (r.method === method && (r.url instanceof RegExp ? r.url.test(url) : r.url === url)) {
                let res = typeof r.reply === 'function' ? r.reply(calls[calls.length - 1]) : r.reply;
                return jsonResponse(res[0], res[1]);
            }
        }
        throw new Error('unexpected ' + method + ' ' + url);
    });
    return calls;
}

// ─────────────────────────────── wire helpers ───────────────────────────────

describe('normalizeSeriesStyle / normalizeStyle (series fields)', () => {
    it('series DTO: identity, canEdit, styleGroupId, origins uppercased, chapter rows defaulted, affectedLockedChapters', () => {
        let s = normalizeSeriesStyle(Object.assign({}, SERIES_DTO, { effective: Object.assign({}, SERIES_DTO.effective, { origins: { palette: 'series', exclusions: 'Library' } }),
            affectedLockedChapters: [{ bookObjectId: 'B1', name: 'Chapter One' }, null] }));
        expect(s.seriesObjectId).toBe('S1');
        expect(s.seriesName).toBe('Harbor Tales');
        expect(s.canEdit).toBe(true);
        expect(s.styleGroupId).toBe(4242);
        expect(s.effective.origins).toEqual({ palette: 'SERIES', exclusions: 'LIBRARY' });
        expect(s.own.fields.palette).toBe('sepia');
        expect(s.chain.map(h => h.origin)).toEqual(['SERIES', 'SERIES', 'LIBRARY']);
        expect(s.chapters[2]).toEqual({ bookObjectId: 'B3', name: 'Chapter Three', slug: 'ch3', chapter: 3, ownStyleObjectId: null, ownLocked: false, ownUnreadable: false,
            overrides: [], taskModelOverrides: [], parent: null, photorealPinned: false });
        expect(s.chapters[0].taskModelOverrides).toEqual(['portrait']);
        expect(s.chaptersTruncated).toBe(true);
        expect(s.affectedLockedChapters).toEqual([{ bookObjectId: 'B1', name: 'Chapter One' }]);
    });
    it('empty / null input: canEdit false (absent is not permission), empty maps and lists', () => {
        let s = normalizeSeriesStyle(null);
        expect(s.canEdit).toBe(false);
        expect(s.own).toBeNull();
        expect(s.chapters).toEqual([]);
        expect(s.effective.origins).toEqual({});
        expect(s.affectedLockedChapters).toEqual([]);
        expect(s.complete).toBe(true);
    });
    it('book DTO gains seriesObjectId / seriesStyleObjectId / origins / chain[].origin; scope is left as sent', () => {
        let st = normalizeStyle(CH_STYLE);
        expect(st.seriesObjectId).toBe('S1');
        expect(st.seriesStyleObjectId).toBe('SST');
        expect(st.effective.origins).toEqual({ description: 'BOOK', palette: 'SERIES', exclusions: 'SERIES', photoreal: 'BOOK' });
        expect(st.chain[0]).toMatchObject({ origin: 'BOOK', scope: 'BOOK' });
        expect(normalizeStyle(STANDALONE).seriesObjectId).toBeNull();
    });
    it('getSeriesStyle({fresh}) bypasses the HTTP cache; clearStyleOverride sends {} for "all" and {fields} for some', async () => {
        let calls = mockFetch([{ method: 'GET', url: PB + '/series/S1/style', reply: [200, SERIES_DTO] }, { method: 'POST', url: PB + '/B1/style/clear', reply: [200, CH_STYLE] }]);
        await getSeriesStyle('S1', { fresh: true });
        await getSeriesStyle('S1');
        await clearStyleOverride('B1');
        await clearStyleOverride('B1', ['description']);
        expect(calls.map(c => [c.method, c.url, c.cache, c.body])).toEqual([
            ['GET', PB + '/series/S1/style', 'no-store', undefined],
            ['GET', PB + '/series/S1/style', undefined, undefined],
            ['POST', PB + '/B1/style/clear', undefined, {}],
            ['POST', PB + '/B1/style/clear', undefined, { fields: ['description'] }]
        ]);
    });
});

describe('source tags (generalised from "Inherited from <hop>")', () => {
    const ch = normalizeStyle(CH_STYLE);
    const ser = normalizeSeriesStyle(SERIES_DTO);
    it('chapter mode: own → "From this chapter"; series style → "Inherited from series"; a series parent adds "via parent"; library', () => {
        expect(fieldSourceTag(ch, 'description', 'chapter')).toEqual({ text: 'From this chapter', inherited: false, origin: 'BOOK' });
        expect(fieldSourceTag(ch, 'palette', 'chapter')).toEqual({ text: 'Inherited from series', inherited: true, origin: 'SERIES' });
        expect(fieldSourceTag(ch, 'exclusions', 'chapter')).toEqual({ text: 'Inherited from series via parent house-parent', inherited: true, origin: 'SERIES' });
        expect(taskModelSourceTag(ch, 'location', 'chapter')).toEqual({ text: 'From library via parent lib-style', inherited: true, origin: 'LIBRARY' });
        expect(fieldSourceTag(ch, 'qualityPreset', 'chapter')).toBeNull();
    });
    it('series mode: own → "From series"; a parent of the series style → "From series via parent X"; library hop', () => {
        expect(fieldSourceTag(ser, 'palette', 'series')).toEqual({ text: 'From series', inherited: false, origin: 'SERIES' });
        expect(fieldSourceTag(ser, 'exclusions', 'series')).toEqual({ text: 'From series via parent house-parent', inherited: true, origin: 'SERIES' });
        expect(taskModelSourceTag(ser, 'location', 'series')).toEqual({ text: 'From library via parent lib-style', inherited: true, origin: 'LIBRARY' });
    });
    it('a standalone book\'s own field has no tag; no origin from the server → the original "Inherited from <hop>"', () => {
        expect(fieldSourceTag(normalizeStyle(STANDALONE), 'description', 'chapter')).toBeNull();
        let legacy = normalizeStyle({ own: { objectId: 'o' }, effective: { sources: { palette: 'p' } }, chain: [{ objectId: 'p', name: 'house-style' }] });
        expect(fieldSourceTag(legacy, 'palette', 'chapter')).toEqual({ text: 'Inherited from house-style', inherited: true, origin: null });
        expect(sourceTag(legacy, 'o', null, 'chapter')).toBeNull();
        expect(sourceTag(legacy, null, 'BOOK', 'chapter')).toBeNull();
    });
    it('rendered chapter mode: testids, texts and data-origin per field; the own photoreal reads "Pinned by this chapter\'s style" with its note', () => {
        let body = renderStyleBody();
        expect(textOf(findByTestId(body, 'pb2-style-source-description'))).toBe('From this chapter');
        expect(findByTestId(body, 'pb2-style-inherited-description')).toBeNull();
        let pal = findByTestId(body, 'pb2-style-inherited-palette');
        expect(textOf(pal)).toBe('Inherited from series');
        expect(pal.attrs['data-origin']).toBe('SERIES');
        expect(textOf(findByTestId(body, 'pb2-style-inherited-exclusions'))).toBe('Inherited from series via parent house-parent');
        expect(textOf(findByTestId(body, 'pb2-style-inherited-taskModels-location'))).toBe('From library via parent lib-style');
        expect(textOf(findByTestId(body, 'pb2-style-photoreal-pinned'))).toBe('Pinned by this chapter\'s style');
        expect(textOf(findByTestId(body, 'pb2-style-photoreal-pinned-note'))).toContain('series value does not apply here');
        expect(findByTestId(body, 'pb2-style-source-photoreal')).toBeNull();
        expect(photorealPinned(normalizeStyle(CH_STYLE))).toBe(true);
        expect(photorealPinned(normalizeStyle(STANDALONE))).toBe(false);
        expect(photorealPinned(normalizeStyle(Object.assign({}, CH_STYLE, { own: undefined })))).toBe(false);
    });
});

// ─────────────────────────────── toggle ───────────────────────────────

describe('This chapter / Series toggle', () => {
    it('is rendered only for a chapter of a series (style.seriesObjectId)', () => {
        let body = renderStyleBody();
        expect(findByTestId(body, 'pb2-style-scope')).not.toBeNull();
        expect(findByTestId(body, 'pb2-style-scope-chapter').attrs['aria-pressed']).toBe('true');
        expect(findByTestId(body, 'pb2-style-scope-series').attrs['aria-pressed']).toBe('false');
        __setStyleStateForTest({ bookObjectId: 'B9', style: normalizeStyle(STANDALONE) });
        expect(findByTestId(renderStyleBody(), 'pb2-style-scope')).toBeNull();
    });
    it('switching to Series reads GET /series/{id}/style fresh and binds the editor to it; back to This chapter re-reads the book style fresh', async () => {
        let calls = mockFetch([
            { method: 'GET', url: PB + '/series/S1/style', reply: [200, SERIES_DTO] },
            { method: 'GET', url: PB + '/B2/style', reply: [200, CH_STYLE] }
        ]);
        expect(await setStyleMode('series')).toBe(true);
        let st = __styleStateForTest();
        expect(st.mode).toBe('series');
        expect(st.series.seriesName).toBe('Harbor Tales');
        expect(calls).toEqual([{ method: 'GET', url: PB + '/series/S1/style', body: undefined, cache: 'no-store' }]);
        let header = renderStyleHeader({ embedded: true });
        expect(JSON.stringify(header)).toContain('Series style');
        expect(textOf(findByTestId(header, 'pb2-series-style-name'))).toBe('Harbor Tales');
        let body = renderStyleBody();
        expect(findByTestId(body, 'pb2-style-scope-series').attrs['aria-pressed']).toBe('true');
        expect(findByTestId(body, 'pb2-style-palette').attrs.value).toBe('sepia');
        expect(findByTestId(body, 'pb2-style-description').attrs.value).toBe('');
        expect(textOf(findByTestId(body, 'pb2-style-source-palette'))).toBe('From series');
        expect(findByTestId(body, 'pb2-style-photoreal-pinned')).toBeNull();
        expect(JSON.stringify(findByTestId(body, 'pb2-style-chain'))).toContain('(this series)');

        expect(await setStyleMode('chapter')).toBe(true);
        expect(__styleStateForTest().mode).toBe('chapter');
        expect(calls[1]).toEqual({ method: 'GET', url: PB + '/B2/style', body: undefined, cache: 'no-store' });
    });
    it('a standalone book cannot enter Series mode; a 403 on the series read is shown verbatim', async () => {
        __setStyleStateForTest({ bookObjectId: 'B9', style: normalizeStyle(STANDALONE) });
        global.fetch = vi.fn();
        expect(await setStyleMode('series')).toBe(false);
        expect(global.fetch).not.toHaveBeenCalled();
        __setStyleStateForTest({ bookObjectId: 'B2', style: normalizeStyle(CH_STYLE) });
        mockFetch([{ method: 'GET', url: PB + '/series/S1/style', reply: [403, { error: 'Not entitled to read the style of series S1' }] }]);
        await setStyleMode('series');
        let body = renderStyleBody();
        expect(textOf(findByTestId(body, 'pb2-series-style-error'))).toBe('(403) Not entitled to read the style of series S1');
        expect(findByTestId(body, 'pb2-style-scope')).not.toBeNull();
    });
    it('a dirty chapter draft goes through the dirty guard: Stay keeps the mode and the draft, Discard switches and drops it, Save PUTs then switches', async () => {
        let dialogs = [];
        vi.spyOn(Dialog, 'open').mockImplementation(cfg => { dialogs.push(cfg); });
        vi.spyOn(Dialog, 'close').mockImplementation(() => {});
        let calls = mockFetch([
            { method: 'GET', url: PB + '/series/S1/style', reply: [200, SERIES_DTO] },
            { method: 'PUT', url: PB + '/B2/style', reply: [200, CH_STYLE] }
        ]);
        function choose(label) { dialogs[dialogs.length - 1].actions.find(a => a.label === label).onclick(); }

        __setStyleStateForTest({ draft: { palette: 'teal' } });
        let p = setStyleMode('series');
        await vi.waitFor(() => expect(dialogs.length).toBe(1));
        expect(JSON.stringify(dialogs[0].content)).toContain('Book style');
        choose('Stay');
        expect(await p).toBe(false);
        expect(__styleStateForTest().mode).toBe('chapter');
        expect(__styleStateForTest().draft).toEqual({ palette: 'teal' });
        expect(calls).toEqual([]);

        p = setStyleMode('series');
        await vi.waitFor(() => expect(dialogs.length).toBe(2));
        choose('Discard');
        expect(await p).toBe(true);
        expect(__styleStateForTest().mode).toBe('series');
        expect(__styleStateForTest().draft).toEqual({});
        expect(calls.map(c => c.method + ' ' + c.url)).toEqual(['GET ' + PB + '/series/S1/style']);

        __setStyleStateForTest({ mode: 'chapter', series: null, draft: { palette: 'teal' } });
        p = setStyleMode('series');
        await vi.waitFor(() => expect(dialogs.length).toBe(3));
        choose('Save');
        expect(await p).toBe(true);
        expect(calls.slice(1).map(c => [c.method, c.url, c.body])).toEqual([['PUT', PB + '/B2/style', { palette: 'teal' }], ['GET', PB + '/series/S1/style', undefined]]);
        expect(__styleStateForTest().mode).toBe('series');
    });
    it('a dirty SERIES draft is guarded the same way when switching back (label "Series style")', async () => {
        let dialogs = [];
        vi.spyOn(Dialog, 'open').mockImplementation(cfg => { dialogs.push(cfg); });
        vi.spyOn(Dialog, 'close').mockImplementation(() => {});
        global.fetch = vi.fn();
        __setStyleStateForTest({ mode: 'series', series: normalizeSeriesStyle(SERIES_DTO), seriesDraft: { description: 'x' } });
        let p = setStyleMode('chapter');
        await vi.waitFor(() => expect(dialogs.length).toBe(1));
        expect(JSON.stringify(dialogs[0].content)).toContain('Series style');
        dialogs[0].actions.find(a => a.label === 'Stay').onclick();
        expect(await p).toBe(false);
        expect(__styleStateForTest().mode).toBe('series');
        expect(global.fetch).not.toHaveBeenCalled();
    });
});

// ─────────────────────────────── series writes ───────────────────────────────

describe('series mode Save / Lock / canEdit', () => {
    beforeEach(() => {
        __setStyleStateForTest({ mode: 'series', series: normalizeSeriesStyle(SERIES_DTO), seriesDraft: {} });
    });
    it('Save PUTs only the touched fields to /series/{id}/style and replaces the series DTO from the response', async () => {
        let saved = Object.assign({}, SERIES_DTO, { own: Object.assign({}, SERIES_DTO.own, { fields: { palette: 'sepia', description: 'harbor ink' } }) });
        let calls = mockFetch([{ method: 'PUT', url: PB + '/series/S1/style', reply: [200, saved] }]);
        __setStyleStateForTest({ seriesDraft: { description: 'harbor ink', exclusions: '' } });
        expect(await saveSeriesStyle()).toBe(true);
        expect(calls).toEqual([{ method: 'PUT', url: PB + '/series/S1/style', body: { description: 'harbor ink', exclusions: null }, cache: undefined }]);
        let st = __styleStateForTest();
        expect(st.seriesDraft).toEqual({});
        expect(st.series.own.fields.description).toBe('harbor ink');
        expect(st.draft).toEqual({});
        expect(page.toast).toHaveBeenCalledWith('success', 'Series style saved');
        expect(findByTestId(renderStyleBody(), 'pb2-series-style-affected-locked')).toBeNull();
    });
    it('the header Save in series mode is wired to the series PUT (not the book PUT)', () => {
        __setStyleStateForTest({ seriesDraft: { palette: 'x' } });
        let save = findByTestId(renderStyleHeader(), 'pb2-style-save');
        expect(save.attrs.disabled).toBe(false);
        expect(save.attrs.onclick).toBe(saveSeriesStyle);
        expect(findByTestId(renderStyleHeader(), 'pb2-style-lock').attrs.onclick).toBe(toggleSeriesLock);
    });
    it('affectedLockedChapters → a warning toast and a banner naming them', async () => {
        mockFetch([{ method: 'PUT', url: PB + '/series/S1/style', reply: [200, Object.assign({}, SERIES_DTO, { affectedLockedChapters: [{ bookObjectId: 'B1', name: 'Chapter One' }, { bookObjectId: 'B3', name: 'Chapter Three' }] })] }]);
        __setStyleStateForTest({ seriesDraft: { palette: 'teal' } });
        await saveSeriesStyle();
        let msg = 'The series style changed, but these chapters have a locked style of their own: Chapter One, Chapter Three';
        expect(page.toast).toHaveBeenCalledWith('warn', msg);
        expect(textOf(findByTestId(renderStyleBody(), 'pb2-series-style-affected-locked'))).toBe(msg);
    });
    it('409 / 400 from the series PUT are toasted verbatim and the draft is kept', async () => {
        const MSG = "Style 'harbor-series-style' (SERIES, SST) is locked - unlock it before editing";
        mockFetch([{ method: 'PUT', url: PB + '/series/S1/style', reply: [409, { error: MSG }] }]);
        __setStyleStateForTest({ seriesDraft: { palette: 'teal' } });
        expect(await saveSeriesStyle()).toBe(false);
        expect(page.toast).toHaveBeenCalledWith('error', '(409) ' + MSG);
        expect(__styleStateForTest().seriesDraft).toEqual({ palette: 'teal' });
    });
    it('Lock POSTs /series/{id}/style/lock {locked:true}; the locked series disables inputs and Save', async () => {
        let locked = Object.assign({}, SERIES_DTO, { own: Object.assign({}, SERIES_DTO.own, { locked: true }), lockedBy: 'SST' });
        let calls = mockFetch([{ method: 'POST', url: PB + '/series/S1/style/lock', reply: [200, locked] }]);
        await toggleSeriesLock();
        expect(calls).toEqual([{ method: 'POST', url: PB + '/series/S1/style/lock', body: { locked: true }, cache: undefined }]);
        expect(page.toast).toHaveBeenCalledWith('success', 'Series style locked');
        __setStyleStateForTest({ seriesDraft: { palette: 'x' } });
        let header = renderStyleHeader();
        expect(JSON.stringify(header)).toContain('Locked by harbor-series-style');
        expect(findByTestId(header, 'pb2-style-save').attrs.disabled).toBe(true);
        let body = renderStyleBody();
        expect(findByTestId(body, 'pb2-style-locked-banner')).not.toBeNull();
        expect(findByTestId(body, 'pb2-style-description').attrs.disabled).toBe(true);
    });
    it('canEdit=false: Save and Lock disabled with the reason as title, inputs read-only, a notice', () => {
        __setStyleStateForTest({ series: normalizeSeriesStyle(Object.assign({}, SERIES_DTO, { canEdit: false })), seriesDraft: { palette: 'x' } });
        let header = renderStyleHeader();
        let save = findByTestId(header, 'pb2-style-save');
        let lock = findByTestId(header, 'pb2-style-lock');
        expect(save.attrs.disabled).toBe(true);
        expect(lock.attrs.disabled).toBe(true);
        expect(save.attrs.title).toBe('You are not entitled to edit this series\' style');
        expect(lock.attrs.title).toBe('You are not entitled to edit this series\' style');
        let body = renderStyleBody();
        expect(findByTestId(body, 'pb2-style-palette').attrs.disabled).toBe(true);
        expect(findByTestId(body, 'pb2-series-style-no-edit')).not.toBeNull();
        // the same DTO with canEdit=true enables them
        __setStyleStateForTest({ series: normalizeSeriesStyle(SERIES_DTO) });
        expect(findByTestId(renderStyleHeader(), 'pb2-style-save').attrs.disabled).toBe(false);
        expect(findByTestId(renderStyleHeader(), 'pb2-style-lock').attrs.disabled).toBe(false);
    });
    it('Create render settings in series mode creates the sd.config in the series styleGroupId and PUTs it to the SERIES style', async () => {
        expect(seriesSdGroup(normalizeSeriesStyle(SERIES_DTO))).toEqual({ groupId: 4242 });
        expect(seriesSdGroup(normalizeSeriesStyle({}))).toBeNull();
        expect(sdCreateBody({ steps: 20 }, 'n', seriesSdGroup(normalizeSeriesStyle(SERIES_DTO)))).toEqual({ schema: 'olio.sd.config', name: 'n', steps: 20, groupId: 4242 });
        vi.spyOn(am7sd, 'buildEntity').mockResolvedValue({ schema: 'olio.sd.config', id: 1, objectId: 'tpl', name: 'tpl', groupId: 9, steps: 25 });
        let create = vi.spyOn(page, 'createObject').mockResolvedValue({ objectId: 'sd-series' });
        let withSd = Object.assign({}, SERIES_DTO, { own: Object.assign({}, SERIES_DTO.own, { fields: { palette: 'sepia', sdConfig: 'sd-series' } }),
            effective: Object.assign({}, SERIES_DTO.effective, { fields: { palette: 'sepia', sdConfig: 'sd-series' }, sources: { palette: 'SST', sdConfig: 'SST' } }) });
        let calls = mockFetch([{ method: 'PUT', url: PB + '/series/S1/style', reply: [200, withSd] }]);
        __setStyleStateForTest({ seriesSd: { mode: 'none' } });
        expect(textOf(findByTestId(renderStyleBody(), 'pb2-style-sd-none'))).toContain('series style group');
        await createSdConfig(null);
        let body = create.mock.calls[0][0];
        expect(body.groupId).toBe(4242);
        expect(body.groupId).not.toBe(77);
        expect(body.name).toMatch(/^Harbor Tales-style-sd-/);
        expect(body).not.toHaveProperty('objectId');
        expect(calls).toEqual([{ method: 'PUT', url: PB + '/series/S1/style', body: { sdConfig: { objectId: 'sd-series' } }, cache: undefined }]);
        let st = __styleStateForTest();
        expect(st.seriesSd.mode).toBe('own');
        expect(st.sd.mode, 'the chapter SD section is untouched').not.toBe('own');
        expect(page.toast).toHaveBeenCalledWith('success', 'Render settings created');
    });
    it('no styleGroupId → an error, no create', async () => {
        __setStyleStateForTest({ series: normalizeSeriesStyle(Object.assign({}, SERIES_DTO, { styleGroupId: null })), seriesSd: { mode: 'none' } });
        let create = vi.spyOn(page, 'createObject');
        await createSdConfig(null);
        expect(create).not.toHaveBeenCalled();
        expect(page.toast).toHaveBeenCalledWith('error', 'The series style group is unknown (the server sent no styleGroupId)');
    });
});

// ─────────────────────────────── chapter mode under a series lock ───────────────────────────────

describe('chapter mode: the series style lock', () => {
    it('names the series in a banner; the chapter stays editable and the server 409 is shown verbatim on Save', async () => {
        __setStyleStateForTest({ style: normalizeStyle(Object.assign({}, CH_STYLE, { lockedBy: 'SST' })), draft: { palette: 'teal' } });
        let body = renderStyleBody();
        expect(textOf(findByTestId(body, 'pb2-style-series-locked-banner'))).toContain('Locked by the series style harbor-series-style');
        expect(findByTestId(body, 'pb2-style-locked-banner')).toBeNull();
        expect(findByTestId(body, 'pb2-style-palette').attrs.disabled).toBe(false);
        expect(findByTestId(renderStyleHeader(), 'pb2-style-save').attrs.disabled).toBe(false);
        const MSG = "Style 'harbor-series-style' (SERIES, SST) is locked - unlock it before editing";
        mockFetch([{ method: 'PUT', url: PB + '/B2/style', reply: [409, { error: MSG }] }]);
        await saveStyle();
        expect(page.toast).toHaveBeenCalledWith('error', '(409) ' + MSG);
        // a lock by the chapter's own style is not the series banner
        __setStyleStateForTest({ style: normalizeStyle(Object.assign({}, CH_STYLE, { lockedBy: 'CST', own: Object.assign({}, CH_STYLE.own, { locked: true }) })) });
        body = renderStyleBody();
        expect(findByTestId(body, 'pb2-style-series-locked-banner')).toBeNull();
        expect(findByTestId(body, 'pb2-style-locked-banner')).not.toBeNull();
    });
});

// ─────────────────────────────── overrides panel ───────────────────────────────

describe('series mode: chapter overrides panel', () => {
    beforeEach(() => {
        __setStyleStateForTest({ mode: 'series', series: normalizeSeriesStyle(SERIES_DTO), seriesDraft: {} });
    });
    it('one row per chapter: override chips, photoreal pinned, own unreadable, truncation; Clear only where something is overridden', () => {
        let body = renderStyleBody();
        let panel = findByTestId(body, 'pb2-series-style-overrides');
        expect(panel).not.toBeNull();
        let rows = findAllByTestId(panel, 'pb2-series-style-override-row');
        expect(rows.map(r => r.attrs['data-book'])).toEqual(['B1', 'B2', 'B3']);
        expect(findAllByTestId(rows[0], 'pb2-series-style-override-chip').map(textOf)).toEqual(['description', 'portrait model']);
        expect(findByTestId(rows[0], 'pb2-series-style-photoreal-pinned')).not.toBeNull();
        expect(findByTestId(rows[0], 'pb2-series-style-clear-override')).not.toBeNull();
        expect(findByTestId(rows[1], 'pb2-series-style-own-unreadable')).not.toBeNull();
        expect(findByTestId(rows[1], 'pb2-series-style-clear-override')).toBeNull();
        expect(textOf(rows[2])).toContain('inherits the series style');
        expect(findByTestId(rows[2], 'pb2-series-style-photoreal-pinned')).toBeNull();
        expect(textOf(findByTestId(panel, 'pb2-series-style-chapters-truncated'))).toBe('Only the first 3 chapters are listed; the series has more.');
        __setStyleStateForTest({ mode: 'chapter' });
        expect(findByTestId(renderStyleBody(), 'pb2-series-style-overrides')).toBeNull();
    });
    it('Clear override: confirm naming the chapter → POST /{chapter}/style/clear → fresh series re-read → toast with Undo; Undo re-PUTs `previous` (photoreal never) then re-reads', async () => {
        let confirm = vi.spyOn(Dialog, 'confirm').mockResolvedValue(true);
        let cleared = Object.assign({}, SERIES_DTO, { chapters: [Object.assign({}, SERIES_DTO.chapters[0], { overrides: [], taskModelOverrides: [] }), SERIES_DTO.chapters[1], SERIES_DTO.chapters[2]] });
        let reads = [cleared, SERIES_DTO];
        let calls = mockFetch([
            { method: 'POST', url: PB + '/B1/style/clear', reply: [200, { bookObjectId: 'B1', seriesObjectId: 'S1', own: { objectId: 'C1ST', fields: { photoreal: true } }, effective: {}, chain: [],
                previous: { description: 'ch1 look', taskModels: { portrait: 'p.safetensors' }, photoreal: true } }] },
            { method: 'GET', url: PB + '/series/S1/style', reply: () => [200, reads.shift()] },
            { method: 'PUT', url: PB + '/B1/style', reply: [200, { bookObjectId: 'B1' }] }
        ]);
        let ch = __styleStateForTest().series.chapters[0];
        expect(await clearChapterOverride(ch)).toBe(true);
        expect(confirm).toHaveBeenCalledTimes(1);
        expect(confirm.mock.calls[0][0].message).toContain('"Chapter One"');
        expect(confirm.mock.calls[0][0].message).toContain('description, portrait model');
        expect(calls.map(c => [c.method, c.url, c.body, c.cache])).toEqual([
            ['POST', PB + '/B1/style/clear', {}, undefined],
            ['GET', PB + '/series/S1/style', undefined, 'no-store']
        ]);
        expect(__styleStateForTest().series.chapters[0].overrides).toEqual([]);
        // B1 is not the chapter open in the editor (B2): the editor's own style is untouched
        expect(__styleStateForTest().style.bookObjectId).toBe('B2');
        let toastCall = page.toast.mock.calls.find(c => c[0] === 'success');
        expect(toastCall[1]).toBe('Cleared the style override of Chapter One');
        let action = toastCall[3].action;
        expect(action.label).toBe('Undo');
        expect(action.testid).toBe('pb2-series-style-undo');
        action.onclick();
        await vi.waitFor(() => expect(calls.length).toBe(4));
        expect(calls.slice(2).map(c => [c.method, c.url, c.body])).toEqual([
            ['PUT', PB + '/B1/style', { description: 'ch1 look', taskModels: { portrait: 'p.safetensors' } }],
            ['GET', PB + '/series/S1/style', undefined]
        ]);
        await vi.waitFor(() => expect(page.toast).toHaveBeenCalledWith('success', 'Restored the style override of Chapter One'));
        expect(__styleStateForTest().series.chapters[0].overrides).toEqual(['description']);
    });
    it('Clear override on the open chapter replaces the editor\'s chapter style from the response', async () => {
        vi.spyOn(Dialog, 'confirm').mockResolvedValue(true);
        mockFetch([
            { method: 'POST', url: PB + '/B2/style/clear', reply: [200, Object.assign({}, CH_STYLE, { own: Object.assign({}, CH_STYLE.own, { fields: { photoreal: false } }), previous: { description: 'own desc' } })] },
            { method: 'GET', url: PB + '/series/S1/style', reply: [200, SERIES_DTO] }
        ]);
        await clearChapterOverride({ bookObjectId: 'B2', name: 'Chapter Two', overrides: ['description'] });
        expect(__styleStateForTest().style.own.fields).toEqual({ photoreal: false });
    });
    it('Cancel sends nothing; a 409 (the chapter\'s own style is locked) is toasted verbatim with no Undo', async () => {
        let confirm = vi.spyOn(Dialog, 'confirm').mockResolvedValue(false);
        global.fetch = vi.fn();
        expect(await clearChapterOverride(__styleStateForTest().series.chapters[0])).toBe(false);
        expect(global.fetch).not.toHaveBeenCalled();
        confirm.mockResolvedValue(true);
        const MSG = "Style 'ch1-style' (BOOK, C1ST) is locked - unlock it before editing";
        mockFetch([{ method: 'POST', url: PB + '/B1/style/clear', reply: [409, { error: MSG }] }]);
        expect(await clearChapterOverride(__styleStateForTest().series.chapters[0])).toBe(false);
        expect(page.toast).toHaveBeenCalledWith('error', '(409) ' + MSG);
        expect(page.toast.mock.calls.some(c => c[3])).toBe(false);
        expect(__styleStateForTest().clearBusy).toBeNull();
    });
    it('undoBodyFromPrevious: photoreal dropped, FK strings → {objectId}, empty → null', () => {
        expect(undoBodyFromPrevious({ description: 'd', photoreal: true, sdConfig: 'sd1', parent: { objectId: 'p' }, palette: null }))
            .toEqual({ description: 'd', sdConfig: { objectId: 'sd1' }, parent: { objectId: 'p' }, palette: null });
        expect(undoBodyFromPrevious({ photoreal: true })).toBeNull();
        expect(undoBodyFromPrevious(null)).toBeNull();
    });
});

// ─────────────────────────────── toast action (core/pageClient.js) ───────────────────────────────

describe('toast action button (the Undo carrier)', () => {
    it('renders the action with its testid; clicking it dismisses the toast and runs onclick; no opts → no button', () => {
        page.toast.mockRestore();
        page.clearToast();
        let ran = 0;
        page.toast('success', 'Cleared the style override of Chapter One', 10000, { action: { label: 'Undo', testid: 'pb2-series-style-undo', onclick: () => { ran++; } } });
        page.toast('info', 'plain');
        let region = page.loadToast();
        let btn = findByTestId(region, 'pb2-series-style-undo');
        expect(textOf(btn)).toBe('Undo');
        expect(findAllByTestId(region, 'toast-action').length).toBe(0);
        btn.attrs.onclick();
        expect(ran).toBe(1);
        expect(page.toasts().filter(t => !t.burning).map(t => t.message)).toEqual(['plain']);
        page.clearToast();
    });
});

// loadSeries is exercised through setStyleMode above; this pins the stale-response guard.
describe('loadSeries', () => {
    it('a series read answered after a newer one is ignored', async () => {
        let resolvers = [];
        global.fetch = vi.fn(() => new Promise(r => resolvers.push(r)));
        let first = loadSeries();
        let second = loadSeries();
        resolvers[1](jsonResponse(200, Object.assign({}, SERIES_DTO, { seriesName: 'newer' })));
        await second;
        resolvers[0](jsonResponse(200, Object.assign({}, SERIES_DTO, { seriesName: 'older' })));
        await first;
        expect(__styleStateForTest().series.seriesName).toBe('newer');
    });
});

// Task model dropdowns in series mode: the same renderer, bound to the series draft / PUT, read-only without canEdit.
describe('series mode task model dropdowns', () => {
    const INV = { task: 'location', inventory: { fetchedAt: 't', error: null, count: 1 }, deploymentDefault: { model: 'base.safetensors' },
        resolution: { reason: 'DEPLOYMENT_DEFAULT' }, models: [{ listedName: 'sdxl-a.safetensors', family: '*xl*', enabled: true, supportedForTask: true, reason: 'OK' }] };
    function infoAll() { let i = {}; ['portrait', 'location', 'sceneDirect', 'inpaint', 'harmonize', 'upscale'].forEach(t => { i[t] = { loading: false, error: null, data: Object.assign({}, INV, { task: t }) }; }); return i; }
    beforeEach(() => {
        __setStyleStateForTest({ mode: 'series', series: normalizeSeriesStyle(SERIES_DTO), seriesDraft: {}, taskInfo: infoAll() });
    });
    it('series location (from library, not installed) is kept selected; choosing a model PUTs it to the series style', async () => {
        let body = renderStyleBody();
        let sel = findByTestId(body, 'pb2-style-taskModel-location');
        expect(sel.tag).toBe('select');
        expect(sel.attrs.disabled).toBe(false);
        expect(sel.attrs.value).toBe('y.safetensors');
        expect(sel.children.map(o => o.attrs.value)).toEqual(['', 'y.safetensors', 'sdxl-a.safetensors']);
        expect(textOf(sel.children[1])).toBe('(not installed) y.safetensors');
        expect(textOf(findByTestId(body, 'pb2-style-inherited-taskModels-location'))).toBe('From library via parent lib-style');
        sel.attrs.onchange({ target: { value: 'sdxl-a.safetensors' } });
        findByTestId(renderStyleBody(), 'pb2-style-taskModel-portrait').attrs.onchange({ target: { value: '' } });
        expect(__styleStateForTest().draft).toEqual({});
        let calls = mockFetch([{ method: 'PUT', url: PB + '/series/S1/style', reply: [200, SERIES_DTO] }]);
        expect(await saveSeriesStyle()).toBe(true);
        expect(calls).toEqual([{ method: 'PUT', url: PB + '/series/S1/style', body: { taskModels: { location: 'sdxl-a.safetensors', portrait: null } }, cache: undefined }]);
    });
    it('canEdit=false disables every task dropdown', () => {
        __setStyleStateForTest({ series: normalizeSeriesStyle(Object.assign({}, SERIES_DTO, { canEdit: false })) });
        let body = renderStyleBody();
        ['portrait', 'location', 'sceneDirect', 'inpaint', 'harmonize', 'upscale'].forEach(t => {
            let sel = findByTestId(body, 'pb2-style-taskModel-' + t);
            expect(sel.tag, t).toBe('select');
            expect(sel.attrs.disabled, t).toBe(true);
        });
    });
});
