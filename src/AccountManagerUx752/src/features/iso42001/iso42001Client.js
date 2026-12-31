/**
 * ISO 42001 feature-local REST client — thin wrappers over the Phase-7 /rest/iso42001/* endpoints plus a
 * generic model search for list views. Kept feature-local (rather than bloating core/am7client.js) so all ISO
 * transport stays together. Auth is the session cookie (withCredentials); the server enforces RBAC.
 */
import m from 'mithril';
import { applicationPath } from '../../core/config.js';
import { page } from '../../core/pageClient.js';
import { am7client } from '../../core/am7client.js';

const REST = applicationPath + '/rest';
const ISO = REST + '/iso42001';

function req(method, url, body) {
    let opts = { method: method, url: url, withCredentials: true, background: true };
    if (body !== undefined) {
        opts.body = body;
    }
    return m.request(opts);
}

export const iso42001Client = {
    // ── Library/dashboard ──
    dashboard: () => req('GET', ISO + '/dashboard'),
    modules: () => req('GET', ISO + '/modules'),
    endpoints: () => req('GET', ISO + '/endpoints'),

    // ── Test config (campaign) + run ──
    // Create goes through the ISO service (RBAC-gated, returns the full record). Update/delete are done by the
    // view via the shared page client (page.patchObject / page.deleteObject → am7client, cache-aware) rather
    // than a feature-local REST call, so all model mutation uses one battle-tested transport.
    createConfig: (config) => req('POST', ISO + '/config', config),
    getConfig: (objectId) => req('GET', ISO + '/config/' + objectId),
    startRun: (testConfigId) => req('POST', ISO + '/run', { testConfigId: testConfigId }),

    // ── Analysis profiles (A5 — scoring-profile picker for campaigns) ──
    // Org-level configuration, NOT group-scoped: these go through the dedicated /iso42001 endpoints
    // (the facade adds the mandatory numeric organizationId condition and plans the records fully), NOT
    // /rest/model/search. The list returns fully-planned records carrying objectId + name for the picker.
    listAnalysisProfiles: () => req('GET', ISO + '/profiles'),
    getAnalysisProfile: (objectId) => req('GET', ISO + '/profile/' + objectId),
    createAnalysisProfile: (record) => req('POST', ISO + '/profile', record),
    getRun: (objectId) => req('GET', ISO + '/run/' + objectId),
    getRunResults: (objectId) => req('GET', ISO + '/run/' + objectId + '/results'),

    // ── Reports ──
    generateReport: (name, reportType, testRunIds) =>
        req('POST', ISO + '/report', { name: name, reportType: reportType, testRunIds: testRunIds }),
    getReport: (objectId) => req('GET', ISO + '/report/' + objectId),
    exportPdf: (objectId) => req('POST', ISO + '/report/' + objectId + '/export'),
    pdfUrl: (objectId) => ISO + '/report/' + objectId + '/pdf',

    // ── Certification ──
    requestCertification: (reportId, certifierId, justification) =>
        req('POST', ISO + '/certification/request',
            { reportId: reportId, certifierId: certifierId, justification: justification }),
    // Approve & Sign terms (design §9A.8): `terms` = { title, validityMonths, notes } — all optional. The server
    // defaults title/validity when absent and 400s on a validityMonths outside 1..60 (validation, not clamping).
    approve: (requestId, note, terms) => {
        let body = { note: note };
        if (terms) {
            if (terms.title) body.title = terms.title;
            if (terms.validityMonths) body.validityMonths = parseInt(terms.validityMonths, 10);
            if (terms.notes) body.notes = terms.notes;
        }
        return req('POST', ISO + '/certification/approve/' + requestId, body);
    },
    deny: (requestId, reason) => req('POST', ISO + '/certification/deny/' + requestId, { reason: reason }),
    getRequest: (objectId) => req('GET', ISO + '/certification/request/' + objectId),
    appendMessage: (requestId, text) => req('POST', ISO + '/certification/request/' + requestId + '/message', { text: text }),
    getCertification: (objectId) => req('GET', ISO + '/certification/' + objectId),
    verify: (objectId) => req('POST', ISO + '/certification/verify/' + objectId),
    revoke: (certId, reason) => req('POST', ISO + '/certification/' + certId + '/revoke', { reason: reason }),

    // Simple user search for the certifier picker (name prefix). RBAC on read applies server-side.
    // KI-120: sorted by name and paged (start/count), so "More" can reach matches past the first page.
    searchUsers: (nameLike, startRecord, recordCount) => {
        let q = am7client.newQuery('system.user');
        q.entity.cache = false;
        q.entity.request = ['objectId', 'name'];
        q.field('name', (nameLike || '') + '%').comparator = 'like';
        q.range(startRecord || 0, recordCount || 10);
        q.sort('name', 'ascending');
        return req('POST', REST + '/model/search', q.entity);
    },

    // ── Generic org-scoped list (for the browse/list views) ──
    // KI-120 (2026-12-31): every filter and the sort go into the io.query and the views page with count + range
    // (the pagination.js pattern). Before, these views fetched one capped page with no sort and filtered it in the
    // browser, which since KI-118 (a real LIMIT without a sort) silently dropped rows past the cap.
    // `sort` is a list of [field, order]; absent → id DESC (newest first, deterministic).
    list: (type, fields, startRecord, recordCount, filters, sort) =>
        req('POST', REST + '/model/search', listQuery(type, { fields, startRecord, recordCount, filters, sort })),

    // Total for the same conditions (POST /model/search/count), for the pager.
    count: (type, filters) => req('POST', REST + '/model/search/count', countQuery(type, filters))
        .then(v => (typeof v === 'number' ? v : parseInt(v, 10) || 0)),

    // One page plus the total: { results, totalCount, startRecord, recordCount }.
    page: (type, opts) => {
        opts = opts || {};
        return Promise.all([
            iso42001Client.count(type, opts.filters),
            iso42001Client.list(type, opts.fields, opts.startRecord, opts.recordCount, opts.filters, opts.sort)
        ]).then(([total, r]) => ({
            results: (r && r.results) ? r.results : [],
            totalCount: total,
            startRecord: opts.startRecord || 0,
            recordCount: opts.recordCount || 50
        }));
    },

    // Every row, fetched page by page (for pickers such as the run-launch campaign <select>).
    listAll: async (type, opts) => {
        opts = opts || {};
        let size = opts.recordCount || 100;
        let total = await iso42001Client.count(type, opts.filters);
        let out = [];
        for (let start = 0; start < total; start += size) {
            let r = await iso42001Client.list(type, opts.fields, start, size, opts.filters, opts.sort);
            let rows = (r && r.results) ? r.results : [];
            out = out.concat(rows);
            if (rows.length < size) break;
        }
        return out;
    }
};

const DEFAULT_LIST_FIELDS = ['id', 'objectId', 'name', 'organizationId'];
const DEFAULT_SORT = [['id', 'descending']];

// Conditions shared by list and count. An explicit organizationId condition is ALWAYS added: PBAC needs an org
// context for the role lookup, and without it a list of a data.directory type makes the server policy-check a bare
// {schema} instance ("Group could not be found" log noise). `filters` add further conditions, combined with AND.
// Values must be typed (numbers for ids; a foreign model field such as testRun.testConfig takes the numeric id over
// REST — measured 2026-12-31, the record form matches nothing).
function conditions(filters) {
    let conds = Array.isArray(filters) ? filters.slice() : [];
    let orgId = page && page.user ? page.user.organizationId : null;
    if (orgId != null && !conds.some(c => c.name === 'organizationId')) {
        conds.push({ name: 'organizationId', comparator: 'equals', value: Number(orgId) });
    }
    return conds;
}

// cache:false — the server caches /model/search by query key; without this the ISO list views serve stale results
// and miss just-created/edited/deleted records.
export function listQuery(type, opts) {
    opts = opts || {};
    let q = am7client.newQuery(type);
    q.entity.cache = false;
    q.entity.request = (opts.fields || DEFAULT_LIST_FIELDS).slice();
    q.entity.fields = conditions(opts.filters);
    q.range(opts.startRecord || 0, opts.recordCount || 50);
    let sort = (Array.isArray(opts.sort) && opts.sort.length) ? opts.sort : DEFAULT_SORT;
    sort.forEach((s, i) => (i === 0 ? q.sort(s[0], s[1]) : q.addSort(s[0], s[1])));
    return q.entity;
}

export function countQuery(type, filters) {
    let e = listQuery(type, { filters });
    e.request = ['id'];
    e.startRecord = 0;
    e.recordCount = 0;
    e.sort = [];
    return e;
}

export default iso42001Client;
