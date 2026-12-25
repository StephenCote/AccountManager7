/**
 * API helpers for E2E test data setup/teardown.
 *
 * Each setup/teardown function creates its own APIRequestContext (own cookie jar)
 * so that parallel workers don't share and clobber each other's server sessions.
 */
import { request as pwRequest } from '@playwright/test';
import { SERVICE_SWITCH_NAMES } from '../../src/core/serviceSwitches.js';

// Default unchanged (the local Vite dev server). Set PLAYWRIGHT_BASE_URL to point the API setup calls
// at an already-running deployment — e.g. the docker-compose.test.yml stack on https://localhost:9443,
// which serves the Ux and /AccountManagerService7 from the same origin. Kept in sync with
// playwright.config.js, which reads the same variable.
const BASE_URL = process.env.PLAYWRIGHT_BASE_URL || 'https://localhost:8899';
const REST = BASE_URL + '/AccountManagerService7/rest';

function b64(str) {
    return Buffer.from(str).toString('base64');
}

/**
 * Create an isolated API request context (own cookie jar = own server session).
 */
async function newApiContext() {
    return await pwRequest.newContext({ baseURL: BASE_URL, ignoreHTTPSErrors: true });
}

/**
 * Parse a response as JSON, returning null if it fails or the status is not OK.
 */
async function safeJson(resp) {
    if (!resp.ok()) return null;
    try {
        let text = await resp.text();
        if (!text || text.startsWith('<!') || text.startsWith('<html')) return null;
        return JSON.parse(text);
    } catch {
        return null;
    }
}

// ── Internal helpers that take an explicit context ──────────────────────

async function loginCtx(ctx, opts = {}) {
    const org = opts.org || '/Development';
    const user = opts.user || 'admin';
    const password = opts.password || 'password';

    return await ctx.post(REST + '/login', {
        data: {
            schema: 'auth.credential',
            organizationPath: org,
            name: user,
            credential: b64(password),
            type: 'hashed_password'
        }
    });
}

async function logoutCtx(ctx) {
    await ctx.get(REST + '/logout');
}

async function searchCtx(ctx, type, fieldName, fieldValue, fields) {
    let resp = await ctx.post(REST + '/model/search', {
        data: {
            schema: 'io.query',
            type: type,
            fields: [{ name: fieldName, comparator: 'equals', value: fieldValue }],
            request: fields || ['id', 'objectId', 'name'],
            recordCount: 1
        }
    });
    let result = await safeJson(resp);
    return (result && result.results && result.results.length > 0) ? result.results[0] : null;
}

function encodePath(dirPath) {
    if (dirPath.startsWith('/') || dirPath.startsWith('~') || dirPath.includes('.')) {
        return 'B64-' + b64(dirPath).replace(/=/g, '%3D');
    }
    return dirPath;
}

async function ensurePathCtx(ctx, type, subType, dirPath) {
    let resp = await ctx.get(REST + '/path/make/' + type + '/' + subType + '/' + encodePath(dirPath));
    return await safeJson(resp);
}

async function findPathCtx(ctx, type, subType, dirPath) {
    let resp = await ctx.get(REST + '/path/find/' + type + '/' + subType + '/' + encodePath(dirPath));
    return await safeJson(resp);
}

async function createUserCtx(ctx, name) {
    await ctx.post(REST + '/model', {
        data: { schema: 'system.user', name: name }
    });
    return await searchCtx(ctx, 'system.user', 'name', name);
}

async function setCredentialCtx(ctx, userObjectId, password) {
    let resp = await ctx.post(REST + '/credential/system.user/' + userObjectId, {
        data: {
            schema: 'auth.authenticationRequest',
            credential: b64(password),
            credentialType: 'hashed_password'
        }
    });
    let text = await resp.text();
    return text === 'true';
}

async function createNoteCtx(ctx, groupPath, name, text) {
    let existing = await searchCtx(ctx, 'data.note', 'name', name);
    if (existing && existing.objectId) return existing;

    let dir = await ensurePathCtx(ctx, 'auth.group', 'data', groupPath);
    if (!dir || !dir.id) return null;

    let resp = await ctx.post(REST + '/model', {
        data: {
            schema: 'data.note',
            groupId: dir.id,
            groupPath: dir.path,
            name: name,
            text: text || 'E2E test note content'
        }
    });
    return await safeJson(resp);
}

async function deleteObjectCtx(ctx, type, objectId) {
    await ctx.delete(REST + '/model/' + type + '/' + objectId);
}

async function createObjectCtx(ctx, schema, data) {
    let existing = data.name ? await searchCtx(ctx, schema, 'name', data.name) : null;
    if (existing && existing.objectId) return existing;

    let resp = await ctx.post(REST + '/model', {
        data: Object.assign({ schema }, data)
    });
    return await safeJson(resp);
}

async function listObjectsCtx(ctx, type, groupId, count, startRecord) {
    // groupId is a long on the wire: a string value silently matches nothing (CLAUDE.md "typed query field values").
    let fields = [{ name: 'groupId', comparator: 'equals', value: Number(groupId) }];
    let resp = await ctx.post(REST + '/model/search', {
        data: {
            schema: 'io.query',
            type: type,
            fields: fields,
            request: ['id', 'objectId', 'name', 'groupPath'],
            startRecord: startRecord || 0,
            recordCount: count || 10,
            cache: false
        }
    });
    let result = await safeJson(resp);
    return (result && result.results) ? result.results : [];
}

/**
 * Delete every record of `type` inside the group, in pages. Deleting a group never cascades to its
 * contents (KnownIssues KI-20/21), so this is what keeps a teardown from leaving orphans behind.
 * Returns the number of records whose DELETE was issued.
 */
async function deleteGroupContentsCtx(ctx, type, groupId) {
    const PAGE = 200;
    let all = [];
    for (let start = 0; ; start += PAGE) {
        let page = await listObjectsCtx(ctx, type, groupId, PAGE, start);
        all.push(...page);
        if (page.length < PAGE) break;
    }
    for (const rec of all) {
        if (rec && rec.objectId) await deleteObjectCtx(ctx, type, rec.objectId).catch(() => {});
    }
    return all.length;
}

async function analyzeFaceCtx(ctx, imageDataUrl) {
    let resp = await ctx.post(REST + '/face/analyze', {
        headers: { 'Content-Type': 'application/json' },
        data: { image_data: imageDataUrl }
    });
    return await safeJson(resp);
}

// ── Public exports (backward-compatible, use shared request fixture) ───

export async function apiLogin(request, opts) { return loginCtx(request, opts); }
export async function analyzeFace(request, imageDataUrl) { return analyzeFaceCtx(request, imageDataUrl); }
export async function apiLogout(request) { return logoutCtx(request); }
export async function searchByField(request, type, fieldName, fieldValue, fields) {
    return searchCtx(request, type, fieldName, fieldValue, fields);
}
export async function ensurePath(request, type, subType, dirPath) {
    return ensurePathCtx(request, type, subType, dirPath);
}
export async function findPath(request, type, subType, dirPath) {
    return findPathCtx(request, type, subType, dirPath);
}
export async function createNote(request, groupPath, name, text) {
    return createNoteCtx(request, groupPath, name, text);
}
export async function createObject(request, schema, data) {
    return createObjectCtx(request, schema, data);
}
export async function deleteObject(request, type, objectId) {
    return deleteObjectCtx(request, type, objectId);
}

// ── Composite helpers (each creates its own isolated session) ──────────

/**
 * Full test setup: login as admin, create test user + credential + test data.
 * Uses its own isolated APIRequestContext so parallel workers don't conflict.
 * Returns { user, testUserName, testPassword, notes }.
 */
export async function setupTestUser(request, opts = {}) {
    const org = opts.org || '/Development';
    const suffix = opts.suffix || Date.now().toString(36);
    const testUserName = 'e2etest_' + suffix;
    const testPassword = 'password';
    const noteCount = opts.noteCount || 3;
    const notePrefix = opts.notePrefix || testUserName;

    // Phase 1: Admin creates user and sets credential
    let adminCtx = await newApiContext();
    let user;
    try {
        await loginCtx(adminCtx, { org });
        user = await searchCtx(adminCtx, 'system.user', 'name', testUserName);
        if (!user || !user.objectId) {
            user = await createUserCtx(adminCtx, testUserName);
        }
        if (user && user.objectId) {
            await setCredentialCtx(adminCtx, user.objectId, testPassword);
        }
        await logoutCtx(adminCtx);
    } finally {
        await adminCtx.dispose();
    }

    // Phase 2: Test user logs in to initialize home directory, then creates own notes
    let userCtx = await newApiContext();
    let notes = [];
    try {
        await loginCtx(userCtx, { org, user: testUserName, password: testPassword });
        for (let i = 1; i <= noteCount; i++) {
            let note = await createNoteCtx(userCtx, '~/Notes', notePrefix + ' Note ' + i, 'Test content ' + i);
            if (note && note.objectId) notes.push(note);
        }
        await logoutCtx(userCtx);
    } finally {
        await userCtx.dispose();
    }

    return { user, testUserName, testPassword, notes };
}

/**
 * Cleanup test user and all associated objects.
 * Uses its own isolated APIRequestContext.
 */
export async function cleanupTestUser(request, userObjectId, opts = {}) {
    const org = opts.org || '/Development';
    const userName = opts.userName;

    // The persistent fixture users are shared by every spec and are never torn down. Deleting one
    // mid-suite orphans its ~/Poems, ~/Notes, ~/Chat groups under a dead ownerId; the next
    // ensure*() recreates the user but not those groups, so every write into them is AUDIT DENY
    // (bugfixSprint2.spec.js did exactly this during the 2026-10-10 full gate).
    if (userName && PERSISTENT_USERS.has(userName)) {
        throw new Error('cleanupTestUser: refusing to delete persistent fixture user ' + userName);
    }

    let ctx = await newApiContext();
    try {
        await loginCtx(ctx, { org });

        if (userName) {
            // auth.group: use path find (works, PathProvider "name" warning is cosmetic)
            // auth.role/permission: use search by name (avoids PathProvider errors)
            let homeGroup = await findPathCtx(ctx, 'auth.group', 'data', '/home/' + userName).catch(() => null);
            if (homeGroup && homeGroup.objectId) {
                let childPaths = ['~/Notes', '~/Characters', '~/Data', '~/Colors', '~/Tags', '~/Apparel'];
                for (let cp of childPaths) {
                    let resolved = cp.replace('~', '/home/' + userName);
                    let child = await findPathCtx(ctx, 'auth.group', 'data', resolved).catch(() => null);
                    if (child && child.objectId) {
                        await deleteObjectCtx(ctx, 'auth.group', child.objectId).catch(() => {});
                    }
                }
                await deleteObjectCtx(ctx, 'auth.group', homeGroup.objectId).catch(() => {});
            }

            let homeRole = await searchCtx(ctx, 'auth.role', 'name', userName, ['id', 'objectId', 'name']).catch(() => null);
            if (homeRole && homeRole.objectId) {
                await deleteObjectCtx(ctx, 'auth.role', homeRole.objectId).catch(() => {});
            }

            let homePerm = await searchCtx(ctx, 'auth.permission', 'name', userName, ['id', 'objectId', 'name']).catch(() => null);
            if (homePerm && homePerm.objectId) {
                await deleteObjectCtx(ctx, 'auth.permission', homePerm.objectId).catch(() => {});
            }

            let person = await searchCtx(ctx, 'identity.person', 'name', userName).catch(() => null);
            if (person && person.objectId) {
                await deleteObjectCtx(ctx, 'identity.person', person.objectId).catch(() => {});
            }
        }

        if (userObjectId) {
            await deleteObjectCtx(ctx, 'system.user', userObjectId).catch(() => {});
        }

        await logoutCtx(ctx);
    } finally {
        await ctx.dispose();
    }
}

/**
 * Full cleanup: deletes the content records inside the user's ~/Notes and ~/Data first, so removing
 * the group containers (cleanupTestUser) leaves no orphans behind.
 *
 * This used to call GET /rest/model/cleanup after the plain cleanup. That route is the server-side
 * orphan sweep PLUS a database-wide `vacuum(full, analyze)`, which takes an ACCESS EXCLUSIVE lock on
 * every table in turn. Under a multi-worker Playwright run it deadlocked against the other workers'
 * sessions (`deadlock detected ... vacuum(full, analyze, verbose)`, am7-pg log, 2026-10-10 full gate).
 * Deleting the contents client-side makes the sweep unnecessary, and the vacuum was never a test need.
 */
export async function cleanupTestUserFull(request, userObjectId, opts = {}) {
    const org = opts.org || '/Development';
    const userName = opts.userName;

    if (userName && !PERSISTENT_USERS.has(userName)) {
        let ctx = await newApiContext();
        try {
            await loginCtx(ctx, { org });
            const contentDirs = { Notes: 'data.note', Data: 'data.data' };
            for (const [dir, type] of Object.entries(contentDirs)) {
                let group = await findPathCtx(ctx, 'auth.group', 'data', '/home/' + userName + '/' + dir).catch(() => null);
                if (group && group.id) {
                    await deleteGroupContentsCtx(ctx, type, group.id);
                }
            }
            await logoutCtx(ctx);
        } finally {
            await ctx.dispose();
        }
    }

    await cleanupTestUser(request, userObjectId, opts);
}

/**
 * Ensure a shared persistent test user exists (idempotent — no cleanup needed).
 * Uses its own isolated APIRequestContext.
 */
const SHARED_USER = 'e2etest_shared';
const SHARED_PASSWORD = 'password';

export async function ensureSharedTestUser(request, opts = {}) {
    const org = opts.org || '/Development';
    // opts.name lets a spec provision its own persistent non-admin user (e.g. one whose ~/Chat holds a
    // deliberately unreachable LLM config) without mutating anything the shared user owns.
    const name = opts.name || SHARED_USER;
    const password = opts.password || SHARED_PASSWORD;

    // Phase 1: Admin creates the user if needed
    let ctx = await newApiContext();
    let user;
    try {
        await loginCtx(ctx, { org });

        user = await searchCtx(ctx, 'system.user', 'name', name);
        if (!user || !user.objectId) {
            user = await createUserCtx(ctx, name);
            if (user && user.objectId) {
                await setCredentialCtx(ctx, user.objectId, password);
            }
        }

        await logoutCtx(ctx);
    } finally {
        await ctx.dispose();
    }

    // Phase 2: Log in as the user to initialize home directory
    let userCtx = await newApiContext();
    try {
        await loginCtx(userCtx, { org, user: name, password });
        await logoutCtx(userCtx);
    } finally {
        await userCtx.dispose();
    }

    return { user, testUserName: name, testPassword: password };
}

/**
 * Ensure a persistent test user that is NOT a member of AccountUsers, so the D6 "no ChapBook role"
 * branch is actually reachable. Org init auto-enrols every new system.user into AccountUsers at
 * creation (see .claude memory feedback-accountusers-auto-enroll), so a fresh user CANNOT exhibit the
 * no-role state — the role must be removed at admin level after creation. Provisioning (create user,
 * set credential, init home dir, remove role) uses admin/isolated contexts; the actual UI test still
 * runs as this non-admin, role-less user. Idempotent. Returns { user, testUserName, testPassword }.
 */
const NOROLE_USER = 'e2etest_norole';
const NOROLE_PASSWORD = 'password';

export async function ensureUserWithoutUserRole(request, opts = {}) {
    const org = opts.org || '/Development';
    const name = opts.name || NOROLE_USER;
    const password = opts.password || NOROLE_PASSWORD;

    let ctx = await newApiContext();
    let user;
    try {
        await loginCtx(ctx, { org });
        user = await searchCtx(ctx, 'system.user', 'name', name);
        if (!user || !user.objectId) {
            user = await createUserCtx(ctx, name);
            if (user && user.objectId) {
                await setCredentialCtx(ctx, user.objectId, password);
            }
        }
        await logoutCtx(ctx);
    } finally {
        await ctx.dispose();
    }

    // Initialize the home directory with a one-off login as the user.
    let userCtx = await newApiContext();
    try {
        await loginCtx(userCtx, { org, user: name, password });
        await logoutCtx(userCtx);
    } finally {
        await userCtx.dispose();
    }

    // Remove AccountUsers so lacksUserRole()/ctx.roles.user resolves false on next app load.
    if (user && user.objectId) {
        await removeUserFromRole(request, user.objectId, 'AccountUsers', { org });
    }

    return { user, testUserName: name, testPassword: password };
}

// ── ChapBook / LLM chatConfig provisioning ─────────────────────────────
//
// The ChapBook analyze (6B) and render (6C) endpoints resolve a default
// olio.llm.chatConfig via ChapBookUtil.resolveDefaultChatConfig(user), which
// filters by organizationId AND ownerId. A clean Docker test DB has none, so
// analyze/render 503 with "No chatConfig is configured for this organization".
// This helper provisions one — owned by the shared test user so the ownerId
// filter matches — mirroring the canonical creation path in
// AccountManagerObjects7 ChatLibraryUtil.createLibraryConnection /
// createLibraryChatConfig: a system.connection holding the serverUrl, and an
// olio.llm.chatConfig with serviceType=ollama + model, referencing that
// connection by FK. Idempotent: searches by stable name (cache:false) first.
const CHATCONFIG_NAME = 'e2e-chapbook-llm';
const CHATCONN_NAME = 'e2e-chapbook-conn';

// ── LLM route resolution: local LiteLLM (+ containerized Ollama) first, remote .42 second ──
//
// Stephen (2026-09-29): "first try the local ollama container before trying Azure or the remote
// ollama on .42 ... use goekdenizguelmez/JOSIEFIED-Qwen3:8b for picturebook/chatbook tests ...
// use LiteLLM w/ LLM tests so that it's easier to debug issues."
//
// Two routes, decided once per process by resolveChatRoute():
//   litellm — GET http://127.0.0.1:4000/health/liveliness answers 200. The APP container reaches the
//             proxy by compose service name, so the system.connection gets serverUrl
//             http://litellm:4000, dialect openai_compat, upstream ollama (KI-72: without `upstream`
//             the Ollama extension params — num_ctx, think, ... — are suppressed on OPENAI_COMPAT),
//             and apiKey = the proxy master key. Model aliases (src/litellm/config.yaml): when the
//             containerized Ollama (host http://127.0.0.1:11435) lists BOTH 8B models, the `-ctr`
//             aliases (qwen3:8b-ctr / qwen3:8b-jos-ctr) are used; otherwise the LAN-.42-backed
//             aliases (qwen3:8b / qwen3:8b-jos).
//   direct  — LiteLLM is down: today's behaviour, native Ollama at http://192.168.1.42:11434,
//             dialect ollama, no apiKey, real model names.
//
// E2E_LLM_SERVER=<url> overrides the connection URL and FORCES the direct route (native Ollama
// dialect, real model names) — e.g. E2E_LLM_SERVER=http://192.168.1.42:11434 to pin the DGX Spark,
// or a host-local Ollama the app container can reach. LiteLLM is not probed when it is set.
//
// LITELLM_MASTER_KEY: the proxy's own Bearer key. Defaults to the committed NON-SECRET test-stack
// default; a real deployment key must come from the environment.
const LITELLM_PROBE_URL = 'http://127.0.0.1:4000/health/liveliness';   // host-side probe
const LITELLM_APP_URL = 'http://litellm:4000';                          // what the APP container dials
const OLLAMA_CTR_TAGS_URL = 'http://127.0.0.1:11435/api/tags';          // containerized Ollama (host port)
const REMOTE_OLLAMA_URL = 'http://192.168.1.42:11434';                  // DGX Spark, native Ollama
const LITELLM_MASTER_KEY = process.env.LITELLM_MASTER_KEY || 'sk-am7-litellm-test';
const ANALYSIS_MODEL_REAL = 'qwen3:8b';                                 // fast CHAT model for JSON analysis
const PB_MODEL_REAL = 'goekdenizguelmez/JOSIEFIED-Qwen3:8b';           // PictureBook / ChapBook model

// Live ESM bindings: start at the direct-route real names and are reassigned when resolveChatRoute()
// completes (ensureChatConfig awaits it, so a spec that reads these AFTER awaiting either call sees the
// resolved alias/model). Read them before that and you get the direct-route names.
export let PB_CHAT_MODEL = PB_MODEL_REAL;
export let ANALYSIS_CHAT_MODEL = ANALYSIS_MODEL_REAL;

/** GET with a hard timeout; null on any failure (unreachable, timeout, non-2xx). */
async function probeGet(url, timeoutMs) {
    const ac = new AbortController();
    const t = setTimeout(() => ac.abort(), timeoutMs || 3000);
    try {
        const r = await fetch(url, { signal: ac.signal });
        return r.ok ? r : null;
    } catch {
        return null;
    } finally {
        clearTimeout(t);
    }
}

/** True when the Ollama /api/tags body lists `name` (tolerating a `:latest` suffix; case-insensitive). */
function tagsListModel(tagsJson, name) {
    const norm = (s) => String(s || '').toLowerCase().replace(/:latest$/, '');
    const want = norm(name);
    const models = (tagsJson && Array.isArray(tagsJson.models)) ? tagsJson.models : [];
    return models.some(m => norm(m.name) === want || norm(m.model) === want);
}

let chatRoutePromise = null;

/**
 * Resolve, once per process, how E2E specs reach an LLM (see the block comment above).
 * @returns {Promise<{route:'litellm'|'direct', serverUrl:string, dialect:string, upstream:string,
 *           apiKey:(string|null), analysisModel:string, pbModel:string}>}
 */
export function resolveChatRoute() {
    if (chatRoutePromise) return chatRoutePromise;
    chatRoutePromise = (async () => {
        let route;
        const override = process.env.E2E_LLM_SERVER;
        if (override) {
            route = { route: 'direct', serverUrl: override, dialect: 'ollama', upstream: 'ollama',
                apiKey: null, analysisModel: ANALYSIS_MODEL_REAL, pbModel: PB_MODEL_REAL };
        } else if (await probeGet(LITELLM_PROBE_URL)) {
            let ctr = false;
            const tagsResp = await probeGet(OLLAMA_CTR_TAGS_URL);
            if (tagsResp) {
                let tags = null;
                try { tags = await tagsResp.json(); } catch { tags = null; }
                ctr = tagsListModel(tags, ANALYSIS_MODEL_REAL) && tagsListModel(tags, PB_MODEL_REAL);
            }
            route = { route: 'litellm', serverUrl: LITELLM_APP_URL, dialect: 'openai_compat', upstream: 'ollama',
                apiKey: LITELLM_MASTER_KEY,
                analysisModel: ctr ? 'qwen3:8b-ctr' : 'qwen3:8b',
                pbModel: ctr ? 'qwen3:8b-jos-ctr' : 'qwen3:8b-jos' };
        } else {
            route = { route: 'direct', serverUrl: REMOTE_OLLAMA_URL, dialect: 'ollama', upstream: 'ollama',
                apiKey: null, analysisModel: ANALYSIS_MODEL_REAL, pbModel: PB_MODEL_REAL };
        }
        PB_CHAT_MODEL = route.pbModel;
        ANALYSIS_CHAT_MODEL = route.analysisModel;
        console.log('[e2e-llm] route=' + route.route + ' server=' + route.serverUrl
            + ' analysis=' + route.analysisModel + ' pb=' + route.pbModel);
        return route;
    })();
    return chatRoutePromise;
}

// ── Deployment service switches (scratch/service-switches/plan.md) ─────────────────────────────────
//
// llm, sd, face, tag, voice.tts, voice.stt and embedding are each OFF until a /System administrator turns
// them on (Admin > Service Status, the setup Services step, or Console7 -serverConfigEnable). A spec that
// needs one calls requireServices(test, [...names]) next to its resolveChatRoute()/ensureChatConfig() or
// its SD/face/voice gate: it reads GET /rest/system/check/summary ({status, degraded, disabled:[names]},
// open to role user) AS THE SHARED TEST USER — never admin — prints one line
//
//     [SERVICE-GATE] llm=on sd=off
//
// and, when any requested service is off, calls test.skip with that reason. A [SERVICE-GATE] skip is a
// skip, not a pass: quote the line when reporting.
//
// llm has TWO tiers (Stephen, 2026-12-24): the /System `llm` switch AND the `enabled` field of the
// system.connection the chatConfig points at. requireServices(['llm']) checks ONLY tier 1 (the /summary
// `disabled` list). Tier 2 is the test's own fixture: every helper that creates or reuses a test connection
// (ensureChatConfig, ensureUnreachableChatConfig) sets enabled:true on THAT connection, exactly as it sets its
// serverUrl, and a spec that creates a connection directly must do the same.
//
// Judgment calls (flagged in the hand-back): the summary is read once per worker process (the switches
// change only through serviceSwitches.spec.js, which restores them in `finally`); pass {fresh:true} to
// re-read. When the summary cannot be read, or carries no `disabled` list (a server that predates the
// switches), nothing is skipped and the line says why — the test then runs and fails or passes on its own.
let serviceSummaryPromise = null;

async function readServiceSummary(fresh) {
    if (serviceSummaryPromise && !fresh) return serviceSummaryPromise;
    serviceSummaryPromise = (async () => {
        const shared = await ensureSharedTestUser(null);
        const ctx = await newApiContext();
        try {
            await loginCtx(ctx, { user: shared.testUserName, password: shared.testPassword });
            const resp = await ctx.get(REST + '/system/check/summary');
            const body = await safeJson(resp);
            await logoutCtx(ctx);
            return { status: resp.status(), body };
        } catch (e) {
            return { status: 0, body: null, error: String(e && e.message || e) };
        } finally {
            await ctx.dispose();
        }
    })();
    return serviceSummaryPromise;
}

/**
 * Skip the current test (or, from a beforeAll, the describe block) when any of `names` is switched off.
 * @param test  the Playwright `test` object of the calling spec
 * @param names service switch names (SERVICE_SWITCH_NAMES)
 * @returns {Promise<Object<string,boolean>|null>} name -> on, or null when the summary could not tell
 */
export async function requireServices(test, names, opts = {}) {
    const want = (Array.isArray(names) ? names : [names]).map(String);
    const unknown = want.filter(n => !SERVICE_SWITCH_NAMES.includes(n));
    if (unknown.length) throw new Error('[SERVICE-GATE] unknown service name(s): ' + unknown.join(', '));
    const s = await readServiceSummary(!!opts.fresh);
    if (!s.body) {
        console.log('[SERVICE-GATE] ' + want.join(',') + ' unknown — /system/check/summary unreadable (HTTP ' + s.status
            + (s.error ? ', ' + s.error : '') + '); not skipping');
        return null;
    }
    if (!Array.isArray(s.body.disabled)) {
        console.log('[SERVICE-GATE] ' + want.join(',') + ' unknown — the summary has no `disabled` list (server predates the service switches); not skipping');
        return null;
    }
    const off = new Set(s.body.disabled.map(String));
    const state = {};
    want.forEach(n => { state[n] = !off.has(n); });
    const line = '[SERVICE-GATE] ' + want.map(n => n + '=' + (state[n] ? 'on' : 'off')).join(' ');
    console.log(line);
    const offNames = want.filter(n => !state[n]);
    if (offNames.length) {
        test.skip(true, line + ' — turn ' + offNames.join(', ') + ' on in Admin > Service Status (a /System administrator)');
    }
    return state;
}

/** Case-insensitive enum compare; null/undefined/'' on the wire counts as 'unknown' (SQL NULL reads as UNKNOWN). */
function enumEq(a, b) {
    const n = (v) => String(v == null || v === '' ? 'unknown' : v).toLowerCase();
    return n(a) === n(b);
}

/**
 * PATCH /rest/model with schema + identity + the validated `name` + changed fields. The route returns the
 * literal `true`; anything else is a failure and is thrown, never swallowed (model-api.md PATCH rules).
 */
async function patchModelCtx(ctx, schema, rec, changed, what) {
    const body = Object.assign({ schema, id: rec.id, objectId: rec.objectId, name: rec.name }, changed);
    const resp = await ctx.patch(REST + '/model', { data: body });
    const text = (await resp.text()).trim();
    if (!resp.ok() || text !== 'true') {
        throw new Error('[e2e-llm] PATCH ' + what + ' failed: HTTP ' + resp.status() + ' body=' + text
            + ' patch=' + JSON.stringify(Object.assign({}, body, body.apiKey ? { apiKey: '<redacted>' } : {})));
    }
}

/**
 * Search a data.directory-derived model by name within an org (cache:false so freshly-created records
 * are seen). Pass the numeric groupId whenever the name is not unique across users in the org: the same
 * default record names (e.g. 'e2e-chapbook-conn') are created under several test users' ~/Chat dirs, and
 * a name+org query that also matches another user's record is DENIED as a whole by AccessPoint.find's
 * per-record canRead — which looks exactly like "no such record" (2026-10-10, ensureChatConfig).
 */
async function searchByNameOrgCtx(ctx, type, name, orgId, fields, groupId) {
    const conds = [
        { name: 'name', comparator: 'equals', value: name },
        { name: 'organizationId', comparator: 'equals', value: orgId }
    ];
    if (groupId) conds.push({ name: 'groupId', comparator: 'equals', value: Number(groupId) });
    let resp = await ctx.post(REST + '/model/search', {
        data: {
            schema: 'io.query',
            type: type,
            fields: conds,
            request: fields || ['id', 'objectId', 'name'],
            recordCount: 1,
            cache: false
        }
    });
    let result = await safeJson(resp);
    return (result && result.results && result.results.length > 0) ? result.results[0] : null;
}

/**
 * Ensure an olio.llm.chatConfig (named `e2e-chapbook-llm`) owned by the shared test user exists in
 * the given org, pointing at the Ollama CHAT server via a system.connection, so ChapBook analyze/render
 * can resolve a default chatConfig. Idempotent — safe to call repeatedly.
 *
 * @param request Playwright APIRequestContext (unused directly; helper opens its own session so the
 *                chatConfig is owned by the shared user regardless of the caller's session state).
 * @param orgId   numeric organizationId (e.g. 2 for /Development on the Docker stack).
 * @param opts    optional overrides: configName/connectionName (use distinct names for a non-Ollama
 *                path so the default Ollama records are never reused), serverUrl, model, analyzeModel,
 *                serviceType (wire-lowercase enum), dialect (system.connection.dialect, e.g.
 *                'openai_compat' for LiteLLM), upstream, apiKey (Bearer token stored on the connection),
 *                requestTimeout (seconds; the connection's hard per-call timeout, default 300),
 *                enabled (the connection's llm tier-2 switch; default true — pass false only to build a
 *                deliberately disabled connection).
 *                With NO serverUrl the connection shape and model defaults come from resolveChatRoute()
 *                (LiteLLM-first; see the block comment above). With an explicit serverUrl the caller
 *                owns the whole shape: dialect/upstream/apiKey are sent only if given, and the models
 *                default to the real Ollama names.
 *
 * Reconciles leftovers: a connection/chatConfig of the same name left by a previous run (e.g. pointing
 * at .42 with dialect ollama) is PATCHed to the resolved shape and re-read with cache:false. The
 * connection's apiKey is encrypted at rest and not readable back, so a key-only drift is not detected.
 *
 * @returns the chatConfig name to pass in the analyze/render body ({chatConfig: name}), or null when
 *          the ~/Chat group or a create could not be resolved. Throws when a PATCH is refused.
 */
export async function ensureChatConfig(request, orgId, opts = {}) {
    const org = opts.org || '/Development';
    const user = opts.user || SHARED_USER;
    const password = opts.password || SHARED_PASSWORD;
    const configName = opts.configName || CHATCONFIG_NAME;
    const connectionName = opts.connectionName || CHATCONN_NAME;

    // Desired shape. Caller-specified serverUrl => caller owns dialect/upstream/apiKey (undefined = don't
    // set, don't compare). Otherwise the resolved route supplies all of them.
    const route = await resolveChatRoute();
    const callerOwned = !!opts.serverUrl;
    const serverUrl = opts.serverUrl || route.serverUrl;
    const dialect = opts.dialect || (callerOwned ? undefined : route.dialect);
    const upstream = opts.upstream || (callerOwned ? undefined : route.upstream);
    const apiKey = opts.apiKey || (callerOwned ? undefined : route.apiKey);
    const model = opts.model || (callerOwned ? PB_MODEL_REAL : route.pbModel);
    const analyzeModel = opts.analyzeModel || (callerOwned ? ANALYSIS_MODEL_REAL : route.analysisModel);
    // serviceType is the deprecated fallback Chat consults only when dialect is UNKNOWN; keep it in step.
    const serviceType = opts.serviceType || dialect || 'ollama';
    const requestTimeout = opts.requestTimeout || 300;
    // llm tier 2: the connection a chatConfig points at must be Enabled for LLM calls (default off server-side).
    const enabled = opts.enabled !== false;

    const CONN_FIELDS = ['id', 'objectId', 'name', 'serverUrl', 'dialect', 'upstream', 'requestTimeout', 'enabled'];
    const CFG_FIELDS = ['id', 'objectId', 'name', 'model', 'analyzeModel', 'serviceType', 'connection'];

    let ctx = await newApiContext();
    try {
        await loginCtx(ctx, { org, user, password });

        // A data.directory group to hold the connection + config (mirrors the UI's ~/Chat dir).
        // The path/make response also carries organizationId — there is NO /login/principal route
        // (it 404s), so resolve orgId from this group rather than a phantom principal endpoint.
        let chatDir = await ensurePathCtx(ctx, 'auth.group', 'data', '~/Chat');
        let groupId = chatDir && chatDir.id;
        let groupPath = chatDir && chatDir.path;
        if (!groupId) { await logoutCtx(ctx); return null; }

        // Resolve orgId if the caller did not supply it (from the group we just ensured).
        let resolvedOrgId = orgId || (chatDir && chatDir.organizationId);
        if (!resolvedOrgId) { await logoutCtx(ctx); return null; }

        // 1. system.connection holding the serverUrl (find-or-create-or-reconcile). `dialect` is what
        //    Chat keys the wire shape on (authoritative over chatConfig.serviceType); `upstream` keys
        //    the Ollama extension params when the dialect is a proxy (KI-72).
        let conn = await searchByNameOrgCtx(ctx, 'system.connection', connectionName, resolvedOrgId, CONN_FIELDS, groupId);
        if (!conn) {
            let connBody = {
                schema: 'system.connection',
                name: connectionName,
                groupId: groupId,
                groupPath: groupPath,
                serverUrl: serverUrl,
                requestTimeout: requestTimeout,
                enabled: enabled
            };
            if (dialect) connBody.dialect = dialect;
            if (upstream) connBody.upstream = upstream;
            if (apiKey) connBody.apiKey = apiKey;
            await ctx.post(REST + '/model', { data: connBody });
            conn = await searchByNameOrgCtx(ctx, 'system.connection', connectionName, resolvedOrgId, CONN_FIELDS, groupId);
        } else {
            let changed = {};
            if (conn.serverUrl !== serverUrl) changed.serverUrl = serverUrl;
            if (dialect && !enumEq(conn.dialect, dialect)) changed.dialect = dialect;
            if (upstream && !enumEq(conn.upstream, upstream)) changed.upstream = upstream;
            if (opts.requestTimeout && conn.requestTimeout !== requestTimeout) changed.requestTimeout = requestTimeout;
            // A connection left by a run before the switches existed reads enabled=false (the column default).
            if ((conn.enabled === true) !== enabled) changed.enabled = enabled;
            if (Object.keys(changed).length) {
                // The key rides along with any drift on this route (it cannot be read back to compare).
                if (apiKey) changed.apiKey = apiKey;
                console.log('[e2e-llm] reconciling system.connection ' + connectionName + ' ('
                    + conn.serverUrl + ' dialect=' + conn.dialect + ' upstream=' + conn.upstream + ') -> '
                    + serverUrl + ' dialect=' + dialect + ' upstream=' + upstream
                    + (changed.enabled !== undefined ? ' enabled=' + enabled : ''));
                await patchModelCtx(ctx, 'system.connection', conn, changed, 'system.connection ' + connectionName);
                conn = await searchByNameOrgCtx(ctx, 'system.connection', connectionName, resolvedOrgId, CONN_FIELDS, groupId);
                if (!conn || conn.serverUrl !== serverUrl
                    || (dialect && !enumEq(conn.dialect, dialect))
                    || (upstream && !enumEq(conn.upstream, upstream))
                    || (opts.requestTimeout && conn.requestTimeout !== requestTimeout)
                    || ((conn.enabled === true) !== enabled)) {
                    throw new Error('[e2e-llm] system.connection ' + connectionName
                        + ' did not read back the patched shape: ' + JSON.stringify(conn));
                }
            }
        }
        if (!conn || !conn.id) { await logoutCtx(ctx); return null; }

        // 2. olio.llm.chatConfig referencing that connection by FK (find-or-create-or-reconcile).
        //    serviceType enum is lowercase on the wire ("ollama" → LLMServiceEnumType.OLLAMA).
        let cfg = await searchByNameOrgCtx(ctx, 'olio.llm.chatConfig', configName, resolvedOrgId, CFG_FIELDS, groupId);
        if (!cfg) {
            await ctx.post(REST + '/model', {
                data: {
                    schema: 'olio.llm.chatConfig',
                    name: configName,
                    groupId: groupId,
                    groupPath: groupPath,
                    serviceType: serviceType,
                    model: model,
                    analyzeModel: analyzeModel,
                    connection: { schema: 'system.connection', id: conn.id, objectId: conn.objectId }
                }
            });
            cfg = await searchByNameOrgCtx(ctx, 'olio.llm.chatConfig', configName, resolvedOrgId, CFG_FIELDS, groupId);
        } else {
            let changed = {};
            if (cfg.model !== model) changed.model = model;
            if (cfg.analyzeModel !== analyzeModel) changed.analyzeModel = analyzeModel;
            if (!enumEq(cfg.serviceType, serviceType)) changed.serviceType = serviceType;
            const cfgConnId = cfg.connection && cfg.connection.id;
            if (cfgConnId !== conn.id) {
                changed.connection = { schema: 'system.connection', id: conn.id, objectId: conn.objectId };
            }
            if (Object.keys(changed).length) {
                console.log('[e2e-llm] reconciling olio.llm.chatConfig ' + configName + ' (model=' + cfg.model
                    + ' analyzeModel=' + cfg.analyzeModel + ' serviceType=' + cfg.serviceType
                    + ' connection=' + cfgConnId + ') -> ' + JSON.stringify(changed));
                await patchModelCtx(ctx, 'olio.llm.chatConfig', cfg, changed, 'olio.llm.chatConfig ' + configName);
                cfg = await searchByNameOrgCtx(ctx, 'olio.llm.chatConfig', configName, resolvedOrgId, CFG_FIELDS, groupId);
                if (!cfg || cfg.model !== model || cfg.analyzeModel !== analyzeModel
                    || !enumEq(cfg.serviceType, serviceType)
                    || (cfg.connection && cfg.connection.id) !== conn.id) {
                    throw new Error('[e2e-llm] olio.llm.chatConfig ' + configName
                        + ' did not read back the patched shape: ' + JSON.stringify(cfg));
                }
            }
        }

        await logoutCtx(ctx);
        return cfg ? cfg.name : null;
    } finally {
        await ctx.dispose();
    }
}

/**
 * The dedicated persistent NON-ADMIN user whose ~/Chat holds a `contentAnalysis` chatConfig pointing at
 * an address that can never answer. ChatUtil.resolveConfig consults the caller's OWN ~/Chat (by owner +
 * name) before the shared library, and the ChapBook/PictureBook clients resolve the default chat config
 * BY NAME ('contentAnalysis') with no per-call selection on the per-scene Regenerate path — so the only
 * way to put a browser-driven flow deterministically into the "LLM unavailable" condition, without
 * mutating anything e2etest_shared owns, is to run it as a user who owns an unreachable config of that
 * name. Introduced by pictureBookUnreachableLlmUx.spec.js; shared here so other specs reuse the same
 * record instead of each inventing a fixture. RFC 5737 TEST-NET-1 (192.0.2.1) is guaranteed unroutable,
 * so a connect to it can only time out or be rejected — it is never a real host.
 */
export const UNREACHABLE_LLM_USER = 'e2etest_pbdown';
export const UNREACHABLE_LLM_PASSWORD = 'password';
export const UNREACHABLE_LLM_URL = 'http://192.0.2.1:11434';
const UNREACHABLE_LLM_CONFIG_NAME = 'contentAnalysis';

/**
 * Ensure `user` (default e2etest_pbdown) exists and owns a chatConfig named `configName` (default
 * 'contentAnalysis') in its ~/Chat whose system.connection points at `serverUrl` (default
 * UNREACHABLE_LLM_URL). Provisioning of the user goes through ensureSharedTestUser (admin only creates
 * the user + credential); the config is created in the user's OWN session, never as admin.
 *
 * Idempotent. REFUSES (throws) when a same-named config already exists for the user but points
 * elsewhere, rather than silently re-pointing it: a chatConfig the backend has cached with its old
 * connection would not see a connection PATCH, so a re-point can look applied while the old host is
 * still being called. Delete the stale record and re-run instead.
 *
 * @returns { orgId, chatGroupId, configId, connectionId, serverUrl }
 */
export async function ensureUnreachableChatConfig(request, opts = {}) {
    const org = opts.org || '/Development';
    const user = opts.user || UNREACHABLE_LLM_USER;
    const password = opts.password || UNREACHABLE_LLM_PASSWORD;
    const configName = opts.configName || UNREACHABLE_LLM_CONFIG_NAME;
    const serverUrl = opts.serverUrl || UNREACHABLE_LLM_URL;
    const model = opts.model || PB_MODEL_REAL;

    await ensureSharedTestUser(request, { org, name: user, password });

    const ctx = await newApiContext();
    try {
        await loginCtx(ctx, { org, user, password });
        const chatDir = await ensurePathCtx(ctx, 'auth.group', 'data', '~/Chat');
        if (!chatDir || !chatDir.id) {
            throw new Error('[e2e-llm-down] could not ensure ~/Chat for ' + user + ': ' + JSON.stringify(chatDir));
        }
        const orgId = chatDir.organizationId;
        if (typeof orgId !== 'number') {
            throw new Error('[e2e-llm-down] ~/Chat for ' + user + ' returned no numeric organizationId');
        }

        // A nested-path projection ("connection.serverUrl") is rejected server-side and the search then
        // answers 200 with an EMPTY body, which reads exactly like "no such record" — so project the
        // foreign record and resolve its serverUrl with a second search.
        const existing = await searchByNameOrgCtx(ctx, 'olio.llm.chatConfig', configName, orgId,
            ['id', 'objectId', 'name', 'model', 'connection'], chatDir.id);
        if (existing) {
            const connId = existing.connection && existing.connection.id;
            let conn = null;
            if (connId) {
                const resp = await ctx.post(REST + '/model/search', {
                    data: {
                        schema: 'io.query', type: 'system.connection', cache: false, recordCount: 1,
                        fields: [
                            { name: 'id', comparator: 'equals', value: Number(connId) },
                            { name: 'organizationId', comparator: 'equals', value: orgId }
                        ],
                        request: ['id', 'objectId', 'name', 'serverUrl', 'enabled']
                    }
                });
                const body = await safeJson(resp);
                conn = (body && body.results && body.results.length) ? body.results[0] : null;
            }
            const url = conn && conn.serverUrl;
            if (url !== serverUrl) {
                throw new Error('[e2e-llm-down] ' + user + "'s " + configName + ' chatConfig (id=' + existing.id
                    + ') must point at ' + serverUrl + ' but points at ' + url + ' — delete it and re-run');
            }
            // llm tier 2: the connection must be Enabled, or the flow gets 503 service_disabled instead of
            // the unreachable-host failure it exists to produce. A pre-switch record reads enabled=false.
            if (conn.enabled !== true) {
                await patchModelCtx(ctx, 'system.connection', conn, { enabled: true }, 'system.connection ' + conn.name);
                console.log('[e2e-llm-down] enabled ' + user + "'s connection " + conn.name + ' (id=' + conn.id + ')');
            }
            console.log('[e2e-llm-down] reusing ' + user + ' ' + configName + ' chatConfig id=' + existing.id + ' -> ' + url);
            await logoutCtx(ctx);
            return { orgId, chatGroupId: chatDir.id, configId: existing.id, connectionId: conn.id, serverUrl: url };
        }

        const connResp = await ctx.post(REST + '/model', {
            data: {
                schema: 'system.connection',
                name: configName + ' Connection (unreachable)',
                groupId: chatDir.id,
                groupPath: chatDir.path,
                serverUrl: serverUrl,
                requestTimeout: 60,
                enabled: true
            }
        });
        const conn = await safeJson(connResp);
        if (!conn || !conn.objectId) {
            throw new Error('[e2e-llm-down] system.connection create failed for ' + user + ': HTTP ' + connResp.status());
        }
        const cfgResp = await ctx.post(REST + '/model', {
            data: {
                schema: 'olio.llm.chatConfig',
                name: configName,
                groupId: chatDir.id,
                groupPath: chatDir.path,
                model: model,
                analyzeModel: model,
                serviceType: 'ollama',
                stream: false,
                connection: { schema: 'system.connection', id: conn.id, objectId: conn.objectId }
            }
        });
        const cfg = await safeJson(cfgResp);
        if (!cfg || !cfg.objectId) {
            throw new Error('[e2e-llm-down] chatConfig create failed for ' + user + ': HTTP ' + cfgResp.status());
        }
        console.log('[e2e-llm-down] created ' + user + ' ' + configName + ' chatConfig -> ' + serverUrl);
        await logoutCtx(ctx);
        return { orgId, chatGroupId: chatDir.id, configId: cfg.id, connectionId: conn.id, serverUrl };
    } finally {
        await ctx.dispose();
    }
}

/**
 * Ensure a persistent test user that holds the AccountAdministrators role, so tests can exercise
 * @RolesAllowed({"admin"}) endpoints WITHOUT ever logging in as `admin`.
 *
 * AccountManagerService7/src/main/webapp/WEB-INF/resource/roleMap.json maps the JAAS role `admin` onto
 * the AccountAdministrators role, so membership in that role is what the annotation actually checks.
 * As with ensureSharedTestUser / ensureIso42001TestUser, the admin session here is confined to
 * provisioning (creating the user, setting its credential, granting the role) — every assertion in the
 * calling test runs as this non-admin user.
 *
 * Idempotent. Returns { user, testUserName, testPassword, roleAssigned }.
 */
const ADMIN_ROLE_USER = 'e2etest_featadmin';
const ADMIN_ROLE_PASSWORD = 'password';

export async function ensureAdminRoleTestUser(request, opts = {}) {
    const org = opts.org || '/Development';

    let ctx = await newApiContext();
    let user;
    let roleAssigned = false;
    try {
        await loginCtx(ctx, { org });

        user = await searchCtx(ctx, 'system.user', 'name', ADMIN_ROLE_USER);
        if (!user || !user.objectId) {
            user = await createUserCtx(ctx, ADMIN_ROLE_USER);
        }
        if (user && user.objectId) {
            await setCredentialCtx(ctx, user.objectId, ADMIN_ROLE_PASSWORD);
            let role = await searchCtx(ctx, 'auth.role', 'name', 'AccountAdministrators', ['objectId', 'name']);
            if (role && role.objectId) {
                await memberCtx(ctx, 'auth.role', role.objectId, 'system.user', user.objectId, true);
                roleAssigned = true;
            }
        }
        await logoutCtx(ctx);
    } finally {
        await ctx.dispose();
    }

    // Log in once as the user so its home directory is initialized.
    let userCtx = await newApiContext();
    try {
        await loginCtx(userCtx, { org, user: ADMIN_ROLE_USER, password: ADMIN_ROLE_PASSWORD });
        await logoutCtx(userCtx);
    } finally {
        await userCtx.dispose();
    }

    return { user, testUserName: ADMIN_ROLE_USER, testPassword: ADMIN_ROLE_PASSWORD, roleAssigned };
}

/**
 * Set the organization's enabled feature set through the REST API as the admin-role TEST user
 * (never as `admin`). Returns the stored feature array, or null on failure.
 */
export async function setOrgFeatures(request, features, opts = {}) {
    const org = opts.org || '/Development';
    const userName = opts.userName || ADMIN_ROLE_USER;
    const password = opts.password || ADMIN_ROLE_PASSWORD;

    let ctx = await newApiContext();
    try {
        await loginCtx(ctx, { org, user: userName, password: password });
        let resp = await ctx.put(REST + '/config/features', { data: { features: features } });
        let out = null;
        if (resp.ok()) {
            let json = await safeJson(resp);
            out = (json && Array.isArray(json.features)) ? json.features : null;
        }
        await logoutCtx(ctx);
        return out;
    } finally {
        await ctx.dispose();
    }
}

/**
 * Read the organization's enabled feature set as a given (non-admin) test user.
 * Returns { status, features, profile }.
 */
export async function getOrgFeatures(request, opts = {}) {
    const org = opts.org || '/Development';
    const userName = opts.userName || SHARED_USER;
    const password = opts.password || SHARED_PASSWORD;

    let ctx = await newApiContext();
    try {
        await loginCtx(ctx, { org, user: userName, password: password });
        let resp = await ctx.get(REST + '/config/features');
        let json = await safeJson(resp);
        await logoutCtx(ctx);
        return { status: resp.status(), features: (json ? json.features : null), profile: (json ? json.profile : null) };
    } finally {
        await ctx.dispose();
    }
}

/** Fetch GET /rest/config/features/available as a given (non-admin) test user. */
export async function getAvailableFeatures(request, opts = {}) {
    const org = opts.org || '/Development';
    const userName = opts.userName || SHARED_USER;
    const password = opts.password || SHARED_PASSWORD;

    let ctx = await newApiContext();
    try {
        await loginCtx(ctx, { org, user: userName, password: password });
        let resp = await ctx.get(REST + '/config/features/available');
        let text = await resp.text();
        await logoutCtx(ctx);
        let parsed = null;
        try { parsed = JSON.parse(text); } catch { /* left null for the caller to assert on */ }
        return { status: resp.status(), body: text, manifest: parsed };
    } finally {
        await ctx.dispose();
    }
}

/** Attempt PUT /rest/config/features as a plain (non-admin) test user. Returns the HTTP status. */
export async function putOrgFeaturesStatus(request, features, opts = {}) {
    const org = opts.org || '/Development';
    const userName = opts.userName || SHARED_USER;
    const password = opts.password || SHARED_PASSWORD;

    let ctx = await newApiContext();
    try {
        await loginCtx(ctx, { org, user: userName, password: password });
        let resp = await ctx.put(REST + '/config/features', { data: { features: features } });
        let status = resp.status();
        await logoutCtx(ctx);
        return status;
    } finally {
        await ctx.dispose();
    }
}

/** Add an actor to a container (role/group) via the authorization member endpoint (null field = default participation). */
async function memberCtx(ctx, containerType, containerObjectId, actorType, actorObjectId, enable) {
    let resp = await ctx.get(sAuthZ(containerType, containerObjectId, actorType, actorObjectId, enable));
    let text = await resp.text();
    return text === 'true';
}

function sAuthZ(containerType, containerObjectId, actorType, actorObjectId, enable) {
    return REST + '/authorization/' + containerType + '/' + containerObjectId
        + '/member/null/' + actorType + '/' + actorObjectId + '/' + (enable ? 'true' : 'false');
}

/**
 * Ensure a persistent ISO 42001 test user that is a member of the requested ISO roles (default: the full
 * working set Testers/Reporters/Certifiers/Administrators so the positive create→run→report→certify flow is
 * exercisable). Admin-only is used to create the user + assign roles; the roles themselves are provisioned by
 * Service7 at startup (ISO42001Provisioning.ensureRoles). Idempotent.
 *
 * @returns { user, testUserName, testPassword, rolesAssigned }
 */
const ISO_USER = 'e2etest_iso42001';
const ISO_PASSWORD = 'password';
const ISO_ROLES_DEFAULT = ['ISO42001Testers', 'ISO42001Reporters', 'ISO42001Certifiers', 'ISO42001Administrators'];

// Provisioned once by the ensure*() helpers and reused by every spec; cleanupTestUser() refuses them.
const PERSISTENT_USERS = new Set([SHARED_USER, NOROLE_USER, ADMIN_ROLE_USER, ISO_USER]);

export async function ensureIso42001TestUser(request, opts = {}) {
    const org = opts.org || '/Development';
    const roleNames = opts.roles || ISO_ROLES_DEFAULT;

    let ctx = await newApiContext();
    let user;
    let rolesAssigned = [];
    try {
        await loginCtx(ctx, { org });

        user = await searchCtx(ctx, 'system.user', 'name', ISO_USER);
        if (!user || !user.objectId) {
            user = await createUserCtx(ctx, ISO_USER);
            if (user && user.objectId) {
                await setCredentialCtx(ctx, user.objectId, ISO_PASSWORD);
            }
        }

        // Assign the ISO roles (provisioned at Service7 startup). Search by name → member via authZ endpoint.
        // The member-add returns false when the user is ALREADY a member (idempotent no-op), so we record the
        // role as assigned whenever it resolves and we attempted the add — rolesAssigned reflects the
        // post-condition (the user is a member), not just roles added on this specific run.
        for (let roleName of roleNames) {
            let role = await searchCtx(ctx, 'auth.role', 'name', roleName, ['objectId', 'name']);
            if (role && role.objectId && user && user.objectId) {
                await memberCtx(ctx, 'auth.role', role.objectId, 'system.user', user.objectId, true);
                rolesAssigned.push(roleName);
            }
        }

        await logoutCtx(ctx);
    } finally {
        await ctx.dispose();
    }

    // Log in as the ISO user once to initialize its home directory.
    let userCtx = await newApiContext();
    try {
        await loginCtx(userCtx, { org, user: ISO_USER, password: ISO_PASSWORD });
        await logoutCtx(userCtx);
    } finally {
        await userCtx.dispose();
    }

    return { user, testUserName: ISO_USER, testPassword: ISO_PASSWORD, rolesAssigned };
}

/**
 * Assign an existing user (e.g. the shared test user) to a named system role, using an admin context
 * purely for the provisioning step (mirrors ensureIso42001TestUser's role-assignment loop) — the caller
 * still performs the actual UI-driven test as the non-admin user. Idempotent (member-add is a no-op if
 * already a member).
 * @returns {boolean} true if the role was found and the member-add call was made.
 */
export async function addUserToRole(request, userObjectId, roleName, opts = {}) {
    const org = opts.org || '/Development';
    let ctx = await newApiContext();
    try {
        await loginCtx(ctx, { org });
        let role = await searchCtx(ctx, 'auth.role', 'name', roleName, ['objectId', 'name']);
        let ok = false;
        if (role && role.objectId && userObjectId) {
            await memberCtx(ctx, 'auth.role', role.objectId, 'system.user', userObjectId, true);
            ok = true;
        }
        await logoutCtx(ctx);
        return ok;
    } finally {
        await ctx.dispose();
    }
}

/**
 * Remove a user from a named system role using an admin context. Idempotent —
 * member-remove is a no-op if the user is not a member.
 * @returns {boolean} true if the role was found and the member-remove call was made.
 */
export async function removeUserFromRole(request, userObjectId, roleName, opts = {}) {
    const org = opts.org || '/Development';
    let ctx = await newApiContext();
    try {
        await loginCtx(ctx, { org });
        let role = await searchCtx(ctx, 'auth.role', 'name', roleName, ['objectId', 'name']);
        let ok = false;
        if (role && role.objectId && userObjectId) {
            await memberCtx(ctx, 'auth.role', role.objectId, 'system.user', userObjectId, false);
            ok = true;
        }
        await logoutCtx(ctx);
        return ok;
    } finally {
        await ctx.dispose();
    }
}

/**
 * Setup workflow test data: create test user + charPerson + data.data objects.
 * Uses its own isolated APIRequestContext.
 * Returns { user, testUserName, testPassword, charPerson, dataObject, note }.
 */
export async function setupWorkflowTestData(request, opts = {}) {
    const org = opts.org || '/Development';
    const suffix = opts.suffix || 'wf' + Date.now().toString(36);
    const testUserName = 'e2etest_' + suffix;
    const testPassword = 'password';

    // Phase 1: Admin creates the test user
    let adminCtx = await newApiContext();
    let user;
    try {
        await loginCtx(adminCtx, { org });
        user = await searchCtx(adminCtx, 'system.user', 'name', testUserName);
        if (!user || !user.objectId) {
            user = await createUserCtx(adminCtx, testUserName);
        }
        if (user && user.objectId) {
            await setCredentialCtx(adminCtx, user.objectId, testPassword);
        }
        await logoutCtx(adminCtx);
    } finally {
        await adminCtx.dispose();
    }

    // Phase 2: Login as test user to initialize their home directory
    let initCtx = await newApiContext();
    try {
        await loginCtx(initCtx, { org, user: testUserName, password: testPassword });
        await logoutCtx(initCtx);
    } finally {
        await initCtx.dispose();
    }

    // Phase 3: Test user creates their own test data (owns objects = can read them)
    let userCtx = await newApiContext();
    let charPerson = null, dataObject = null, note = null;
    let charDirId = null, dataDirId = null;
    try {
        await loginCtx(userCtx, { org, user: testUserName, password: testPassword });

        let charDir = await ensurePathCtx(userCtx, 'auth.group', 'data', '~/Characters');
        if (charDir && charDir.id) {
            charDirId = charDir.objectId;
            charPerson = await createObjectCtx(userCtx, 'olio.charPerson', {
                name: testUserName + '_char',
                firstName: 'Test',
                middleName: 'E2E',
                lastName: 'Character',
                gender: 'female',
                alignment: 'neutralgood',
                groupId: charDir.id,
                groupPath: charDir.path
            });
        }

        let dataDir = await ensurePathCtx(userCtx, 'auth.group', 'data', '~/Data');
        if (dataDir && dataDir.id) {
            dataDirId = dataDir.objectId;
            dataObject = await createObjectCtx(userCtx, 'data.data', {
                name: testUserName + '_data.txt',
                contentType: 'text/plain',
                groupId: dataDir.id,
                groupPath: dataDir.path
            });
        }

        note = await createNoteCtx(userCtx, '~/Notes', testUserName + '_note', 'Workflow test content');

        await logoutCtx(userCtx);
    } finally {
        await userCtx.dispose();
    }

    return {
        user, testUserName, testPassword,
        charPerson, dataObject, note,
        charDirId, dataDirId
    };
}
