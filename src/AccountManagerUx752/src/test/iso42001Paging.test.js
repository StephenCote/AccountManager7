/**
 * KI-120: the ISO 42001 views filter, sort and page on the server. Unit level: the io.query bodies iso42001Client
 * sends (conditions, sort list, range, count body) and the pager arithmetic. The live behaviour (rows past the old
 * caps are reachable, totals match /model/search/count) is e2e/iso42001-paging.spec.js against the Docker stack.
 *
 * Node-env safe: mithril's request and pageClient are mocked so importing the client pulls no DOM/network.
 */
import { describe, it, expect, vi, beforeEach } from 'vitest';

const requestMock = vi.fn();

vi.mock('mithril', async (importOriginal) => {
    const real = (await importOriginal()).default;
    const mm = Object.assign((...a) => real(...a), real, { request: (...args) => requestMock(...args), redraw: vi.fn() });
    return { default: mm };
});

vi.mock('../core/pageClient.js', () => ({
    page: { user: { organizationId: 2 }, context: () => ({ roles: {} }), toast: vi.fn() }
}));

import { iso42001Client, listQuery, countQuery } from '../features/iso42001/iso42001Client.js';
import { newPager, loadPage, pagerBar } from '../features/iso42001/iso42001Common.js';

const ORG = { name: 'organizationId', comparator: 'equals', value: 2 };

describe('iso42001Client query shapes (KI-120)', () => {
    beforeEach(() => { requestMock.mockReset(); });

    it('listQuery: org condition (numeric), caller filters, cache off, range, default sort id DESC', () => {
        const e = listQuery('iso42001.testRun', {
            fields: ['objectId', 'name'], startRecord: 50, recordCount: 25,
            filters: [{ name: 'groupId', comparator: 'equals', value: 7 }, { name: 'testConfig', comparator: 'equals', value: 41 }]
        });
        expect(e.schema).toBe('io.query');
        expect(e.type).toBe('iso42001.testRun');
        expect(e.cache).toBe(false);
        expect(e.request).toEqual(['objectId', 'name']);
        expect(e.fields).toEqual([
            { name: 'groupId', comparator: 'equals', value: 7 },
            { name: 'testConfig', comparator: 'equals', value: 41 },
            ORG
        ]);
        expect(typeof e.fields[2].value).toBe('number');
        expect(e.startRecord).toBe(50);
        expect(e.recordCount).toBe(25);
        expect(e.sort).toEqual([{ field: 'id', order: 'descending' }]);
        expect('sortField' in e).toBe(false);
        expect('order' in e).toBe(false);
    });

    it('listQuery: an explicit sort list is sent in order (first replaces, rest append)', () => {
        const e = listQuery('iso42001.testConfig', { sort: [['name', 'ascending'], ['id', 'descending']] });
        expect(e.sort).toEqual([{ field: 'name', order: 'ascending' }, { field: 'id', order: 'descending' }]);
    });

    it('listQuery: does not duplicate a caller-supplied organizationId', () => {
        const e = listQuery('iso42001.report', { filters: [{ name: 'organizationId', comparator: 'equals', value: 9 }] });
        expect(e.fields).toEqual([{ name: 'organizationId', comparator: 'equals', value: 9 }]);
    });

    it('countQuery: same conditions, no range, no sort', () => {
        const f = [{ name: 'approvalStatus', comparator: 'equals', value: 'REQUEST' }];
        const c = countQuery('iso42001.certificationRequest', f);
        expect(c.fields).toEqual([f[0], ORG]);
        expect(c.recordCount).toBe(0);
        expect(c.startRecord).toBe(0);
        expect(c.sort).toEqual([]);
        expect(c.cache).toBe(false);
    });

    it('list / count post to /model/search and /model/search/count', async () => {
        requestMock.mockResolvedValueOnce({ results: [{ id: 1 }] }).mockResolvedValueOnce('131');
        await iso42001Client.list('iso42001.testRun', ['id'], 0, 50, undefined, undefined);
        expect(requestMock.mock.calls[0][0].url).toMatch(/\/rest\/model\/search$/);
        expect(requestMock.mock.calls[0][0].body.sort).toEqual([{ field: 'id', order: 'descending' }]);
        const n = await iso42001Client.count('iso42001.testRun');
        expect(requestMock.mock.calls[1][0].url).toMatch(/\/rest\/model\/search\/count$/);
        expect(n).toBe(131);
    });

    it('page() returns one page plus the total for the same conditions', async () => {
        requestMock.mockImplementation(o => Promise.resolve(/count$/.test(o.url) ? 30 : { results: [{ id: 30 }, { id: 29 }] }));
        const f = [{ name: 'testConfig', comparator: 'equals', value: 41 }];
        const r = await iso42001Client.page('iso42001.testRun', { filters: f, startRecord: 25, recordCount: 25 });
        expect(r).toEqual({ results: [{ id: 30 }, { id: 29 }], totalCount: 30, startRecord: 25, recordCount: 25 });
        const bodies = requestMock.mock.calls.map(c => c[0].body);
        expect(bodies.every(b => JSON.stringify(b.fields) === JSON.stringify([f[0], ORG]))).toBe(true);
    });

    it('listAll() walks every page up to the total', async () => {
        const total = 230;
        requestMock.mockImplementation(o => {
            if (/count$/.test(o.url)) return Promise.resolve(total);
            const s = o.body.startRecord, c = o.body.recordCount;
            return Promise.resolve({ results: Array.from({ length: Math.max(0, Math.min(c, total - s)) }, (_, i) => ({ id: total - s - i })) });
        });
        const all = await iso42001Client.listAll('iso42001.testConfig', { recordCount: 100 });
        expect(all.length).toBe(230);
        const starts = requestMock.mock.calls.filter(c => !/count$/.test(c[0].url)).map(c => c[0].body.startRecord);
        expect(starts).toEqual([0, 100, 200]);
    });

    it('searchUsers: name LIKE prefix%, sorted by name, paged', async () => {
        requestMock.mockResolvedValueOnce({ results: [] });
        await iso42001Client.searchUsers('cert', 10, 10);
        const b = requestMock.mock.calls[0][0].body;
        expect(b.type).toBe('system.user');
        expect(b.fields).toEqual([{ name: 'name', comparator: 'like', value: 'cert%' }]);
        expect(b.sort).toEqual([{ field: 'name', order: 'ascending' }]);
        expect(b.startRecord).toBe(10);
        expect(b.recordCount).toBe(10);
        expect(b.cache).toBe(false);
    });
});

describe('ISO pager (KI-120)', () => {
    it('loadPage stores rows + total and steps back when the page went empty', async () => {
        const client = { page: vi.fn(async (t, o) => (o.startRecord >= 50 ? { results: [], totalCount: 50 } : { results: [{ id: 1 }], totalCount: 50 })) };
        const p = newPager(25);
        p.startRecord = 50;
        await loadPage(client, p, 'iso42001.testRun', {});
        expect(p.startRecord).toBe(25);
        expect(p.results).toEqual([{ id: 1 }]);
        expect(p.totalCount).toBe(50);
    });

    it('loadPage drops a slower earlier response so rows match the latest page', async () => {
        let release = {};
        const client = { page: vi.fn((t, o) => new Promise(res => { release[o.startRecord] = () => res({ results: [{ id: 'p' + o.startRecord }], totalCount: 100 }); })) };
        const p = newPager(25);
        p.startRecord = 25;
        const first = loadPage(client, p, 'iso42001.testRun', {});
        p.startRecord = 50;
        const second = loadPage(client, p, 'iso42001.testRun', {});
        release[50]();
        await second;
        release[25]();
        await first;
        expect(p.startRecord).toBe(50);
        expect(p.results).toEqual([{ id: 'p50' }]);
    });

    function text(v) {
        if (v == null) return '';
        if (Array.isArray(v)) return v.map(text).join(' ');
        if (typeof v !== 'object') return String(v);
        return text(v.text != null ? v.text : v.children);
    }

    it('pagerBar shows "a–b of N" and hides when everything fits on one page', () => {
        const p = { startRecord: 25, recordCount: 25, totalCount: 30, results: new Array(5) };
        const v = pagerBar('campaignRuns', p, () => {});
        expect(v.attrs['data-pager']).toBe('campaignRuns');
        expect(text(v)).toContain('26–30 of 30');
        expect(pagerBar('x', { startRecord: 0, recordCount: 25, totalCount: 25, results: new Array(25) }, () => {})).toBe(null);
    });
});
