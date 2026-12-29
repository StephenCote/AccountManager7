/**
 * System Admin feature-local REST client — thin wrapper over /rest/admin (AdminService). Mirrors
 * olioAdminClient's transport (m.request + session cookie; the server enforces @RolesAllowed admin and
 * AdminMaintenanceUtil re-checks the role in-process). The organization is derived server-side from the
 * principal; the only scope input is the boolean `allOrganizations`, and whether the caller may use it
 * (administrators of the /System organization only) is decided by the server — see GET /scope.
 */
import m from 'mithril';
import { applicationPath } from '../../core/config.js';

const REST = applicationPath + '/rest';
const ADMIN = REST + '/admin';

function req(method, url, body) {
    let opts = { method: method, url: url, withCredentials: true, background: true };
    if (body !== undefined) {
        opts.body = body;
    }
    return m.request(opts);
}

function scoped(url, allOrganizations, extra) {
    let params = Object.assign({ allOrganizations: !!allOrganizations }, extra || {});
    let qs = Object.keys(params)
        .filter(k => params[k] !== undefined && params[k] !== null)
        .map(k => encodeURIComponent(k) + '=' + encodeURIComponent(params[k]))
        .join('&');
    return url + (qs ? '?' + qs : '');
}

export const systemAdminClient = {
    // {organizationId, organizationPath, allOrganizationsAllowed, organizations:[{id,path}]}
    scope: () => req('GET', ADMIN + '/scope'),

    // {scope, total, organizations:[{id,path,count}]}
    countThumbnails: (all) => req('GET', scoped(ADMIN + '/thumbnails/count', all)),
    cleanupThumbnails: (all) => req('DELETE', scoped(ADMIN + '/thumbnails', all)),

    // Index storage: {scope, categories:[{id, purgeable, total, tableBytes, models:[{model, total, tableBytes, organizations}]}]}.
    // tableBytes is the WHOLE table (all organizations), null when the server is not on PostgreSQL.
    describeStorage: (all) => req('GET', scoped(ADMIN + '/storage', all)),
    // Purge the named categories (pageIndex, documentVectors, memoryVectors, chatVectors). An empty / missing
    // list is never sent as "everything": that is purgeAllStorage, a separate explicit flag.
    purgeStorage: (all, categories) => {
        let cats = Array.isArray(categories) ? categories.filter(Boolean) : [];
        if (!cats.length) return Promise.reject(new Error('No storage category selected'));
        let qs = cats.map(c => '&category=' + encodeURIComponent(c)).join('');
        return req('DELETE', scoped(ADMIN + '/storage', all) + qs);
    },
    purgeAllStorage: (all) => req('DELETE', scoped(ADMIN + '/storage', all, { all: true })),

    // Audit console: {enabled, canChange, persistent}. Changing it is /System administrators only (403 otherwise).
    getAuditConsole: () => req('GET', ADMIN + '/audit/console'),
    setAuditConsole: (enabled) => req('PUT', ADMIN + '/audit/console?enabled=' + (enabled ? 'true' : 'false')),

    // Chat library: shared /Library chat configs vs the shipped templates. Both return
    // {scope, dryRun, total, failed, organizations:[{id, path, library, count, needsRepair|repaired, ok, failed}]}.
    checkChatLibrary: (all) => req('GET', scoped(ADMIN + '/chat/library/check', all)),
    repairChatLibrary: (all) => req('POST', scoped(ADMIN + '/chat/library/repair', all)),

    // Prompt library seed (ChatService, not AdminService): create any shipped prompt config / prompt template
    // missing from each in-scope organization's /Library. Administrators only — 403 {error} for anyone else; the
    // all-organizations scope is limited to /System administrators. Returns {status, scope, created[], exists[],
    // failed[], organizations:[{id, path, status, created[], exists[], failed[]}]}.
    seedPromptLibrary: (all) => req('POST', scoped(REST + '/chat/library/prompt/init', all)),

    countAudit: (all) => req('GET', scoped(ADMIN + '/audit/count', all)),
    // filter: {allOrganizations, startRecord, recordCount, action, response, resourceType, subjectType, text, since, until}
    // dates are epoch millis. Returns an io.queryResult: {results:[...], count, totalCount}.
    searchAudit: (filter) => req('POST', ADMIN + '/audit/search', filter || {}),
    // {audit:{...}, organizationPath, contextUser, subject, resource}
    getAudit: (objectId, all) => req('GET', scoped(ADMIN + '/audit/' + encodeURIComponent(objectId), all)),
    // Trim: delete records older than `days` days (days >= 1).
    trimAudit: (all, days) => req('DELETE', scoped(ADMIN + '/audit', all, { days: days })),
    // Purge: delete every record in scope. A separate explicit flag, never "days omitted".
    purgeAudit: (all) => req('DELETE', scoped(ADMIN + '/audit', all, { purge: true }))
};

export default systemAdminClient;
