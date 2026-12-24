/**
 * REST-level tests for three Service7 routes touched on 2026-10-07 (LLM lane items 13/14/15):
 *
 *   13. POST /rest/chat/chain?async=true  +  GET /rest/chat/chain/status/{planId}
 *       The status route used to be a placeholder; it now reads the AsyncJobRegistry. Also covers
 *       the escJson fix: the chain result embeds an MCP block with literal newlines, which used to
 *       produce an unparseable body.
 *   14. POST /rest/chat/{objectId}/generateScene — an unrecognized compositeMode is rejected with
 *       400 BEFORE any session/config lookup (previously silently downgraded to "classic").
 *       P2-8 (2026-10-15, V3 design §37.3 Disable) gave 'kontext' a dedicated 400/409 "replaced by
 *       V3" refusal; Phase 10 P10-3 (2026-11-10, §37.5 Removal) deleted the pipeline and that
 *       refusal, so compositeMode:'kontext' (any case) is now the same generic 400 as any unknown
 *       mode; a blank/null compositeMode resolves to classic and passes the gate (404 = session
 *       lookup reached). P10-4 removed the six legacy Kontext fields from olio.sd.config, so a body
 *       still carrying them (an old saved config) has them dropped by the deserializer and is
 *       otherwise handled the same way.
 *   15. POST /rest/olio/olio.charPerson/{objectId}/reimage — the literal "((DEPRECATED))" prompt
 *       argument was removed end-to-end (OlioService → SDUtil → SWUtil → NarrativeUtil). This hits
 *       the live Swarm SD server configured on the stack and is gated behind E2E_SD_LIVE=1 because
 *       it generates a real image (30-120 s) and must run serially. Also asserts the rendered PNG is
 *       the 512x512 the posted sdConfig asked for (SWUtil.newTxt2Img now honors width/height).
 *   14-live. POST /rest/chat/{objectId}/generateScene, the full live path as the shared user: own
 *       connection+chatConfig (ensureChatConfig, LiteLLM route), two characters, a prompt config, a
 *       session via /chat/new, two real chat turns via /chat/text so the scene-description LLM call
 *       has history, then two renders against the stack SD server:
 *         (a) compositeMode:'classic' — the classic img2img branch; the PNG is the posted 512x512 and
 *             the container log shows `Scene composite [classic]`, no `[flux2]`.
 *         (b) compositeMode ABSENT — the olio.sd.config schema default (`flux2`,
 *             configModel.json) is materialized by the deserializer, so the body resolves to FLUX2
 *             at the flux2Defaults.json size (1024x768), not classic. The absent-field classic
 *             fallback is only reachable for hand-built configs with a null compositeMode; a REST
 *             body is never one (design §1709-1716).
 *         (c) P2-7 (2026-10-14): the block first reads GET /rest/config/render-path and branches on
 *             `chat`. (a)+(b) describe the v1 (inline composite) product; when the stack is pinned
 *             chat.renderPath=v3 the ONE render goes through the shared illustration service
 *             (ChatSceneRenderUtil): 200 + data.data + a `render` block (renderPath v3, strategy,
 *             strategyReason, compiled prompt naming both characters, model, references, canvas,
 *             planContentHash, degradations, configNotApplied) and NO `Scene composite [` in the log.
 *             P10-C 3 (2026-11-04): the strategy follows the fixtures' portraits, never assumed. A
 *             portrait-bearing character is attached as a FLUX.2 reference (DIRECT_REFERENCE, one
 *             `references` entry per portrait in system->user order, prompt "(the first reference
 *             image) is Mira", `Stage BASE (graph …) rendered 1 image(s)`, NO ACTOR_TEXT_ONLY); with
 *             no portraits at all the scene is TEXT_ONLY for "no referenced actors" with an empty
 *             `references` list. Before this the plan never resolved a SCENE_DIRECT pick and both
 *             actors rendered from text, which is how the system character came out twice.
 *             A missing `chat` key fails (Service7 predates P2-7). The only skip the v3 case takes is
 *             the honest SD outage: HTTP 503 whose body error contains "Renderer unreachable".
 *       Gated behind E2E_SD_LIVE=1 like item 15.
 *       Two turns, not one: Chat.generateSceneDescription formats history from index pruneSkip+2 = 3
 *       (the assist-template layout: system, user-template, assistant-template). The chatConfig
 *       schema default is assist=false, so the session is system(0)+user(1)+assistant(2) after one
 *       turn and the first exchange is invisible — the description silently falls back to
 *       "two people facing each other" with no LLM call. Measured 2026-10-10 on am7test.
 *
 * All calls run as the shared non-admin test user (ensureSharedTestUser), never admin.
 * Run: PLAYWRIGHT_BASE_URL=https://127.0.0.1:9443 npx playwright test e2e/chatChainSceneReimageRoutes.spec.js --project=chromium --workers=1
 */
import { test, expect } from '@playwright/test';
import { request as pwRequest } from '@playwright/test';
import { ensureSharedTestUser, apiLogin, apiLogout, ensurePath, ensureChatConfig, resolveChatRoute, requireServices } from './helpers/api.js';
import { randomUUID } from 'crypto';
import { gunzipSync } from 'node:zlib';
import { execSync } from 'node:child_process';
import { writeFileSync } from 'node:fs';

const BASE_URL = process.env.PLAYWRIGHT_BASE_URL || 'https://localhost:8899';
const REST = BASE_URL + '/AccountManagerService7/rest';
const APP_CONTAINER = process.env.E2E_APP_CONTAINER || 'am7test-am7-1';

async function userContext(request) {
    const shared = await ensureSharedTestUser(request);
    const ctx = await pwRequest.newContext({ baseURL: BASE_URL, ignoreHTTPSErrors: true });
    const login = await apiLogin(ctx, { user: shared.testUserName, password: shared.testPassword });
    expect(login.ok(), 'shared test user login').toBe(true);
    return { ctx, shared };
}

async function pollChainStatus(ctx, jobId, maxMs = 30000) {
    const started = Date.now();
    let last = null;
    while (Date.now() - started < maxMs) {
        const resp = await ctx.get(REST + '/chat/chain/status/' + jobId);
        expect(resp.status(), 'status route should answer 200 for an owned job').toBe(200);
        const text = await resp.text();
        /// JSON.parse is the point: the result embeds an MCP block containing newlines, and the
        /// old escJson did not escape control characters, so this used to throw.
        last = JSON.parse(text);
        if (last.terminal) return last;
        await new Promise(r => setTimeout(r, 500));
    }
    return last;
}

test.describe('chat chain async status route (item 13)', () => {

    test('unknown planId answers 404 with status "unknown"', async ({ request }) => {
        const { ctx } = await userContext(request);
        try {
            const resp = await ctx.get(REST + '/chat/chain/status/' + randomUUID());
            expect(resp.status()).toBe(404);
            const body = await resp.json();
            expect(body.status).toBe('unknown');
            expect(body.error).toContain('No chain job');
        } finally {
            await apiLogout(ctx);
            await ctx.dispose();
        }
    });

    test('unauthenticated status request is rejected', async () => {
        const ctx = await pwRequest.newContext({ baseURL: BASE_URL, ignoreHTTPSErrors: true });
        try {
            const resp = await ctx.get(REST + '/chat/chain/status/' + randomUUID());
            expect([401, 403]).toContain(resp.status());
        } finally {
            await ctx.dispose();
        }
    });

    test('missing planQuery answers 400', async ({ request }) => {
        const { ctx } = await userContext(request);
        try {
            const resp = await ctx.post(REST + '/chat/chain', {
                data: { plan: { schema: 'tool.plan', name: 'e2e-no-query', executed: true, steps: [] } }
            });
            expect(resp.status()).toBe(400);
            const body = await resp.json();
            expect(body.error).toContain('planQuery');
        } finally {
            await apiLogout(ctx);
            await ctx.dispose();
        }
    });

    test('async chain with an already-executed plan completes and status returns a parseable result', async ({ request }) => {
        const { ctx } = await userContext(request);
        try {
            const name = 'e2e-chain-' + randomUUID().slice(0, 8);
            const submit = await ctx.post(REST + '/chat/chain?async=true', {
                data: {
                    planQuery: 'e2e async chain ' + name,
                    /// executed:true makes ChainExecutor return early (no LLM, no tool calls), so the
                    /// test exercises the job plumbing deterministically.
                    plan: { schema: 'tool.plan', name: name, executed: true, steps: [] }
                }
            });
            expect(submit.status(), 'async submit should be accepted').toBe(202);
            const accepted = await submit.json();
            expect(accepted.jobId).toBeTruthy();

            const status = await pollChainStatus(ctx, accepted.jobId);
            expect(status, 'job should reach a terminal state').toBeTruthy();
            expect(status.planId).toBe(accepted.jobId);
            expect(status.jobId).toBe(accepted.jobId);
            expect(status.kind).toBe('chat.chain');
            expect(status.terminal).toBe(true);
            expect(status.status).toBe('completed');
            expect(status.cancelled).toBe(false);
            expect(status.result).toBeTruthy();
            expect(status.result.status).toBe('complete');
            expect(status.result.planQuery).toBe('e2e async chain ' + name);
            expect(status.result.mcpContext).toContain('am7://chain/' + name);
            expect(status.result.mcpContext).toContain('\n');
        } finally {
            await apiLogout(ctx);
            await ctx.dispose();
        }
    });

    test('async chain with an empty unexecuted plan reports failed with the executor error', async ({ request }) => {
        const { ctx } = await userContext(request);
        try {
            const name = 'e2e-chain-fail-' + randomUUID().slice(0, 8);
            const submit = await ctx.post(REST + '/chat/chain?async=true', {
                data: {
                    planQuery: 'e2e failing chain ' + name,
                    plan: { schema: 'tool.plan', name: name, executed: false, steps: [] }
                }
            });
            expect(submit.status()).toBe(202);
            const accepted = await submit.json();

            const status = await pollChainStatus(ctx, accepted.jobId);
            expect(status.terminal).toBe(true);
            expect(status.status).toBe('failed');
            expect(status.error).toContain('No steps in plan');
            expect(status.result).toBeUndefined();
        } finally {
            await apiLogout(ctx);
            await ctx.dispose();
        }
    });

    test('a job submitted by another user is not visible', async ({ request }) => {
        const { ctx } = await userContext(request);
        const other = await ensureSharedTestUser(request, { name: 'e2etest_chain_other' });
        const otherCtx = await pwRequest.newContext({ baseURL: BASE_URL, ignoreHTTPSErrors: true });
        try {
            const submit = await ctx.post(REST + '/chat/chain?async=true', {
                data: { planQuery: 'e2e owner scope', plan: { schema: 'tool.plan', name: 'e2e-scope', executed: true, steps: [] } }
            });
            expect(submit.status()).toBe(202);
            const accepted = await submit.json();

            const login = await apiLogin(otherCtx, { user: other.testUserName, password: other.testPassword });
            expect(login.ok()).toBe(true);
            const resp = await otherCtx.get(REST + '/chat/chain/status/' + accepted.jobId);
            expect(resp.status(), 'foreign job must look unknown').toBe(404);
        } finally {
            await apiLogout(otherCtx);
            await otherCtx.dispose();
            await apiLogout(ctx);
            await ctx.dispose();
        }
    });
});

test.describe('generateScene composite mode validation (item 14)', () => {

    test('unsupported compositeMode answers 400 before any session lookup', async ({ request }) => {
        const { ctx } = await userContext(request);
        try {
            const resp = await ctx.post(REST + '/chat/' + randomUUID() + '/generateScene', {
                data: { schema: 'olio.sd.config', compositeMode: 'bogus' }
            });
            expect(resp.status()).toBe(400);
            const body = await resp.json();
            expect(body.error).toBe("Unsupported composite mode 'bogus'; expected flux2|classic");
        } finally {
            await apiLogout(ctx);
            await ctx.dispose();
        }
    });

    // P2-8 hardening: the unknown mode is echoed only after control characters are replaced and the
    // length is capped at 32 (+ "..."), so a request body can neither forge a log line nor reflect an
    // unbounded value through the error body.
    test('unsupported compositeMode is echoed sanitised and capped', async ({ request }) => {
        const { ctx } = await userContext(request);
        try {
            const resp = await ctx.post(REST + '/chat/' + randomUUID() + '/generateScene', {
                data: { schema: 'olio.sd.config', compositeMode: 'a\nb' + 'x'.repeat(40) }
            });
            expect(resp.status()).toBe(400);
            const body = await resp.json();
            expect(body.error).toBe("Unsupported composite mode 'a?b" + 'x'.repeat(29) + "...'; expected flux2|classic");
        } finally {
            await apiLogout(ctx);
            await ctx.dispose();
        }
    });

    test('each supported compositeMode passes validation and reaches the session lookup', async ({ request }) => {
        const { ctx } = await userContext(request);
        try {
            for (const mode of ['flux2', 'classic', 'FLUX2']) {
                const resp = await ctx.post(REST + '/chat/' + randomUUID() + '/generateScene', {
                    data: { schema: 'olio.sd.config', compositeMode: mode }
                });
                expect(resp.status(), 'mode ' + mode + ' should not be rejected as unsupported').toBe(404);
                const body = await resp.json();
                expect(body.error).toBe('Chat request not found');
            }
        } finally {
            await apiLogout(ctx);
            await ctx.dispose();
        }
    });

    // Phase 10 P10-3 (V3 design §37.5 Removal): the Kontext pipeline and its dedicated P2-8 refusal are
    // gone. compositeMode=kontext is one more unsupported value - the generic 400 with the vocabulary
    // hint, trimmed echo, no "replaced by V3" wording - refused at route entry before the session lookup.
    test('compositeMode kontext is an unsupported mode since P10-3: generic 400, any case', async ({ request }) => {
        const { ctx } = await userContext(request);
        try {
            for (const mode of ['kontext', 'KONTEXT', ' Kontext ']) {
                const resp = await ctx.post(REST + '/chat/' + randomUUID() + '/generateScene', {
                    data: { schema: 'olio.sd.config', compositeMode: mode }
                });
                expect(resp.status(), 'mode ' + JSON.stringify(mode) + ' is unsupported').toBe(400);
                const body = await resp.json();
                expect(body.error, 'mode ' + JSON.stringify(mode)).toBe("Unsupported composite mode '" + mode.trim() + "'; expected flux2|classic");
                expect(body.error).not.toContain('replaced by V3');
                expect(body.error).not.toContain('37.3');
            }
        } finally {
            await apiLogout(ctx);
            await ctx.dispose();
        }
    });

    // Phase 10 P10-3: resolveMode reads compositeMode only, so the P2-8 409 "resolves to the retired
    // mode" refusal is gone - a blank or null mode resolves to classic. P10-4 then removed the six legacy
    // Kontext fields from olio.sd.config; a body still carrying them (the deprecated Ux7 client seeded its
    // saved sdConfig with the boolean and the checkpoint name) must be tolerated, not refused: the
    // deserializer drops each unknown key (ERROR "Invalid field" in the server log) and the body is
    // handled exactly like one without them.
    test('a blank or null compositeMode resolves to classic since P10-3; the Kontext keys removed at P10-4 are dropped on the wire, not refused', async ({ request }) => {
        const { ctx } = await userContext(request);
        try {
            for (const compositeMode of ['', null]) {
                const resp = await ctx.post(REST + '/chat/' + randomUUID() + '/generateScene', {
                    data: { schema: 'olio.sd.config', compositeMode }
                });
                expect(resp.status(), 'compositeMode ' + JSON.stringify(compositeMode) + ' is classic now').toBe(404);
                expect((await resp.json()).error).toBe('Chat request not found');
            }

            // removed keys + blank mode: dropped, classic, lookup reached
            const legacyKeys = { useKontext: true, kontextModel: 'flux1Kontext_flux1KontextDev', kontextSteps: 28 };
            const stale = await ctx.post(REST + '/chat/' + randomUUID() + '/generateScene', {
                data: Object.assign({ schema: 'olio.sd.config', compositeMode: '' }, legacyKeys)
            });
            expect(stale.status(), 'removed Kontext keys with a blank mode are dropped, not refused').toBe(404);
            expect((await stale.json()).error).toBe('Chat request not found');

            // Measured 2026-10-15: with the compositeMode KEY ABSENT the schema default (flux2) is
            // materialised when the route reads the field (BaseRecord.get of a declared-but-absent field),
            // so the route proceeds (404 = session lookup reached); the removed boolean changes nothing.
            const alone = await ctx.post(REST + '/chat/' + randomUUID() + '/generateScene', {
                data: Object.assign({ schema: 'olio.sd.config' }, legacyKeys)
            });
            expect(alone.status()).toBe(404);
            expect((await alone.json()).error).toBe('Chat request not found');
        } finally {
            await apiLogout(ctx);
            await ctx.dispose();
        }
    });
});

test.describe('charPerson reimage without the deprecated prompt argument (item 15)', () => {
    test.skip(!process.env.E2E_SD_LIVE, 'set E2E_SD_LIVE=1 to generate a real image on the stack SD server');

    test('POST /olio/olio.charPerson/{id}/reimage returns a new portrait', async ({ request }) => {
        test.setTimeout(400000);
        const { ctx, shared } = await userContext(request);
        let profileId = null;
        let originalPortraitId = null;
        try {
            /// ensureSharedTestUser only projects id/objectId/name; the principal route carries the
            /// numeric organizationId the search condition needs (typed long, so a number).
            const princResp = await ctx.get(REST + '/principal');
            expect(princResp.ok()).toBe(true);
            const principal = await princResp.json();
            expect(principal.name).toBe(shared.testUserName);

            /// Any character the shared user owns (PictureBook/ChapBook test data, or the bare
            /// "Mira SceneE2E"/"Theo SceneE2E" fixtures from item 14-live). A bare person still renders;
            /// its prompt just carries the literal-null hair/eye tokens and the no-apparel clause.
            const search = await ctx.post(REST + '/model/search', {
                data: {
                    schema: 'io.query',
                    type: 'olio.charPerson',
                    request: ['id', 'objectId', 'name', 'ownerId'],
                    fields: [
                        { name: 'organizationId', comparator: 'EQUALS', value: principal.organizationId },
                        { name: 'ownerId', comparator: 'EQUALS', value: principal.id }
                    ],
                    recordCount: 1,
                    cache: false
                }
            });
            expect(search.ok()).toBe(true);
            const found = (await search.json()).results || [];
            test.skip(found.length === 0, 'shared test user owns no olio.charPerson to reimage');
            const person = found[0];

            const full = await ctx.get(REST + '/model/olio.charPerson/' + person.objectId + '/full');
            expect(full.ok()).toBe(true);
            const fullPerson = await full.json();
            profileId = fullPerson.profile ? fullPerson.profile.id : null;
            originalPortraitId = fullPerson.profile && fullPerson.profile.portrait ? fullPerson.profile.portrait.id : null;

            /// Same template the Ux uses (sdConfig.fetchTemplate → /olio/randomImageConfig), so the
            /// checkpoint name is the one this deployment actually has installed.
            const tmplResp = await ctx.get(REST + '/olio/randomImageConfig');
            expect(tmplResp.ok()).toBe(true);
            const sdConfig = await tmplResp.json();
            sdConfig.hires = false;
            sdConfig.steps = 12;
            sdConfig.width = 512;
            sdConfig.height = 512;
            sdConfig.seed = -1;
            sdConfig.imageSetting = 'a quiet city park at noon';
            sdConfig.bodyStyle = 'full body';
            sdConfig.imageAction = 'standing';
            delete sdConfig.style;
            delete sdConfig.landscapeSetting;
            delete sdConfig.referenceImageId;

            const started = Date.now();
            const resp = await ctx.post(REST + '/olio/olio.charPerson/' + person.objectId + '/reimage', {
                data: sdConfig, timeout: 380000
            });
            const elapsed = Date.now() - started;
            expect(resp.status()).toBe(200);
            const text = await resp.text();
            console.log('[item15] reimage ' + person.name + ' took ' + elapsed + 'ms, body chars=' + text.length);
            expect(text.length, 'reimage should return the new portrait record, not {}').toBeGreaterThan(2);
            const image = JSON.parse(text);
            expect(image.schema).toBe('data.data');
            expect(image.objectId).toBeTruthy();
            expect(image.contentType).toContain('image');
            console.log('[item15] new portrait objectId=' + image.objectId + ' name=' + image.name + ' group=' + image.groupPath);

            /// The response is the only read path the acting user has for this record (it is created
            /// as the olio principal in the world gallery), so inspect the bytes here: a real PNG whose
            /// IHDR carries the 512x512 the posted sdConfig asked for. The Swarm portrait path used to
            /// drop width/height and render at the request object's 1024x1024 default.
            const { dims } = await capturePng(image, 'reimage-portrait.png', '[item15]');
            expect(dims, 'rendered dimensions follow the posted sdConfig width/height').toEqual([512, 512]);
        } finally {
            /// Put the character's portrait back the way we found it (reimage re-points profile.portrait).
            if (profileId && originalPortraitId) {
                await ctx.patch(REST + '/model', {
                    data: { schema: 'identity.profile', id: profileId, portrait: { schema: 'data.data', id: originalPortraitId } }
                }).catch(() => {});
            }
            await apiLogout(ctx);
            await ctx.dispose();
        }
    });
});

/// Name+org+group search with cache:false. Group-scoped on purpose: the same fixture names exist under
/// several test users' home dirs, and a name+org query that also matches another user's record is
/// DENIED as a whole by AccessPoint.find (looks like "no such record").
async function findNamed(ctx, type, name, organizationId, groupId, fields) {
    const resp = await ctx.post(REST + '/model/search', {
        data: {
            schema: 'io.query',
            type: type,
            fields: [
                { name: 'name', comparator: 'equals', value: name },
                { name: 'organizationId', comparator: 'equals', value: organizationId },
                { name: 'groupId', comparator: 'equals', value: Number(groupId) }
            ],
            request: fields || ['id', 'objectId', 'name'],
            recordCount: 1,
            cache: false
        }
    });
    expect(resp.ok(), 'search ' + type + ' ' + name).toBe(true);
    const found = (await resp.json()).results || [];
    return found.length ? found[0] : null;
}

async function findOrCreateNamed(ctx, type, name, organizationId, dir, body, fields) {
    let rec = await findNamed(ctx, type, name, organizationId, dir.id, fields);
    if (!rec) {
        const create = await ctx.post(REST + '/model', {
            data: Object.assign({ schema: type, name: name, groupId: dir.id, groupPath: dir.path }, body)
        });
        expect(create.ok(), 'create ' + type + ' ' + name + ' HTTP ' + create.status()).toBe(true);
        rec = await findNamed(ctx, type, name, organizationId, dir.id, fields);
    }
    expect(rec && rec.objectId, type + ' ' + name + ' resolvable after create').toBeTruthy();
    return rec;
}

/// Decode a generateScene response body into PNG bytes, write it to the test output dir and attach it,
/// then return the bytes + IHDR dimensions. Written BEFORE any dimension assertion so the image is
/// always captured for inspection.
async function capturePng(image, fileName, logTag) {
    let raw = Buffer.from(image.dataBytesStore || '', 'base64');
    if (raw[0] === 0x1f && raw[1] === 0x8b) raw = gunzipSync(raw);
    const pngPath = test.info().outputPath(fileName);
    writeFileSync(pngPath, raw);
    await test.info().attach(fileName, { path: pngPath, contentType: 'image/png' });
    expect(raw.subarray(0, 8).toString('hex'), fileName + ' bytes are a PNG').toBe('89504e470d0a1a0a');
    const dims = [raw.readUInt32BE(16), raw.readUInt32BE(20)];
    console.log(logTag + ' ' + fileName + ' rendered ' + dims[0] + 'x' + dims[1] + ' (' + raw.length + ' bytes) -> ' + pngPath);
    return { raw, dims };
}

async function chatTurn(ctx, session, message) {
    const started = Date.now();
    const turn = await ctx.post(REST + '/chat/text', {
        data: Object.assign({}, session, { uid: randomUUID(), message: message }),
        timeout: 400000
    });
    const ms = Date.now() - started;
    const body = await turn.text();
    console.log('[item14-live] chat turn HTTP ' + turn.status() + ' durationMs=' + ms
        + ' body=' + body.slice(0, 300).replace(/\s+/g, ' '));
    expect(turn.status(), 'chat turn must get a real LLM reply').toBe(200);
    const rep = JSON.parse(body);
    expect(Array.isArray(rep.messages) && rep.messages.length > 0, 'chat turn returned messages').toBe(true);
    return rep;
}

function dockerLogsSince(sinceIso) {
    return execSync('docker logs --since ' + sinceIso + ' ' + APP_CONTAINER + ' 2>&1',
        { encoding: 'utf8', maxBuffer: 64 * 1024 * 1024 });
}

/// POST the scene and isolate this request's container log lines; asserts nothing about the status so
/// the v1 and v3 wrappers below can apply their own contracts (and the v3 one its honest SD-outage skip).
async function postScene(ctx, session, sdConfig, tag) {
    /// Isolate this request's log lines by snapshotting the container log before and after with the
    /// SAME absolute --since, then taking the suffix. A host-clock "--since now-5s" window is not
    /// reliable here: the Docker VM clock is skewed from the host, so the previous render's lines leaked
    /// into the next request's window (measured 2026-10-10: a 17:10:41 classic line appeared in a
    /// window that opened at host 17:10:56).
    const sinceAbs = new Date(Date.now() - 30 * 60 * 1000).toISOString();
    const before = dockerLogsSince(sinceAbs);
    const started = Date.now();
    const resp = await ctx.post(REST + '/chat/' + session.objectId + '/generateScene', {
        data: sdConfig, timeout: 400000
    });
    const durationMs = Date.now() - started;
    const text = await resp.text();
    console.log('[item14-live] ' + tag + ' generateScene HTTP ' + resp.status() + ' durationMs=' + durationMs + ' body chars=' + text.length);
    /// The pipeline choice is only visible in the server log.
    const after = dockerLogsSince(sinceAbs);
    expect(after.startsWith(before), tag + ': container log snapshot is a prefix of the later snapshot').toBe(true);
    const log = after.slice(before.length);
    const compositeLine = log.split('\n').find(l => l.includes('Scene composite ['));
    console.log('[item14-live] ' + tag + ' ' + (compositeLine ? compositeLine.trim() : 'NO "Scene composite [" line found'));
    const sceneDescLine = log.split('\n').find(l => l.includes('Scene description:'));
    console.log('[item14-live] ' + tag + ' ' + (sceneDescLine ? sceneDescLine.trim() : 'NO scene description line found'));
    return { status: resp.status(), text, log, compositeLine, sceneDescLine, durationMs };
}

/// The v1 (inline composite) contract: 200 + a data.data record + the composite line in the log.
async function generateScene(ctx, session, sdConfig, tag) {
    const r = await postScene(ctx, session, sdConfig, tag);
    expect(r.status, tag + ' generateScene: ' + r.text.slice(0, 300)).toBe(200);
    const image = JSON.parse(r.text);
    expect(image.schema).toBe('data.data');
    expect(image.objectId).toBeTruthy();
    expect(image.contentType).toContain('image');
    expect(image.name, 'scene label is "<system firstName> and <user firstName>"').toContain('Mira and Theo');
    console.log('[item14-live] ' + tag + ' scene objectId=' + image.objectId + ' name=' + image.name + ' group=' + image.groupPath);
    const png = await capturePng(image, 'scene-' + tag + '.png', '[item14-live]');
    return { image, raw: png.raw, dims: png.dims, log: r.log, compositeLine: r.compositeLine, sceneDescLine: r.sceneDescLine, durationMs: r.durationMs };
}

/// The ONLY environmental skip the v3 case takes: the stack's SD server is down. Two shapes, both the
/// illustration service's 503 for an unreachable renderer, and ONLY when the independent host-side
/// probe of that server also failed (hostProbeFailed) so a misconfiguration while SD is up still fails:
///   - the inventory read fails first (ModelResolver INVENTORY_UNAVAILABLE -> "Renderer inventory
///     unavailable; cannot verify a model for <label> before rendering - ... INVENTORY_UNAVAILABLE"),
///     which is where the route stops when the server is off the network (measured 2026-10-14);
///   - the inventory answered but the render did not (RendererAdapter.ERROR_UNREACHABLE ->
///     "Render of <label> failed: Renderer unreachable or returned no response").
/// Any other non-200, and either shape while the host probe succeeded, is a failure with the body quoted.
function isSdOutage(status, text, hostProbeFailed) {
    if (status !== 503 || !hostProbeFailed) return false;
    try {
        const body = JSON.parse(text);
        if (typeof body.error !== 'string') return false;
        return body.error.includes('Renderer unreachable')
            || (body.error.startsWith('Renderer inventory unavailable') && body.error.includes('INVENTORY_UNAVAILABLE'));
    } catch (e) {
        return false;
    }
}

/// The v3 (shared illustration service, P2-7) contract: 200 + a data.data record + a `render` block
/// describing the plan, and the BASE stage line in the log with NO composite line.
/// expectReferenced lists the portrait-bearing fixture actors in plan order (system first) as
/// {name, actorId, portraitObjectId}; it decides which strategy the render block must report (P10-C 3).
async function generateSceneV3(ctx, session, sdConfig, tag, expectReferenced, hostProbeFailed) {
    const r = await postScene(ctx, session, sdConfig, tag);
    if (isSdOutage(r.status, r.text, hostProbeFailed)) {
        const outageLines = r.log.split('\n').filter(l => /Could not list models|Renderer unreachable|generateScene\(v3\)/.test(l)).map(l => l.trim());
        console.log('[item14-live] ' + tag + ' SD outage lines: ' + JSON.stringify(outageLines.slice(0, 5)));
        test.skip(true, 'SKIPPED (not a pass): the stack SD server is unreachable, so the v3 scene could not render. '
            + 'generateScene returned HTTP 503 with body ' + r.text.slice(0, 300));
    }
    expect(r.status, tag + ' generateScene(v3): ' + r.text.slice(0, 300)).toBe(200);
    const image = JSON.parse(r.text);
    expect(image.schema).toBe('data.data');
    expect(image.objectId).toBeTruthy();
    expect(image.contentType).toContain('image');
    expect(image.name, 'scene label is "<system firstName> and <user firstName>"').toContain('Mira and Theo');
    console.log('[item14-live] ' + tag + ' scene objectId=' + image.objectId + ' name=' + image.name + ' group=' + image.groupPath);
    const png = await capturePng(image, 'scene-' + tag + '.png', '[item14-live]');

    const render = image.render;
    expect(render && typeof render === 'object', 'v3 response carries a render block: ' + r.text.slice(0, 300)).toBe(true);
    console.log('[item14-live] ' + tag + ' render=' + JSON.stringify(render));
    expect(render.renderPath).toBe('v3');
    const referenced = expectReferenced.length > 0;
    /// P10-C 3: a portrait-bearing actor is attached as a FLUX.2 reference, so the strategy is decided
    /// by the fixtures' portraits. The pre-fix product reported TEXT_ONLY here for every scene (the
    /// plan never resolved a SCENE_DIRECT pick), which drew both actors from text and produced the
    /// "system character twice" composites.
    expect(render.strategy, 'portrait-bearing actors ' + JSON.stringify(expectReferenced.map(a => a.name)) + ' decide the strategy')
        .toBe(referenced ? 'DIRECT_REFERENCE' : 'TEXT_ONLY');
    expect(typeof render.strategyReason === 'string' && render.strategyReason.length > 0, 'strategyReason is non-empty').toBe(true);
    if (!referenced) expect(render.strategyReason).toBe('TEXT_ONLY: no referenced actors');
    expect(Array.isArray(render.references), 'references is an array').toBe(true);
    expect(render.references.length, 'one reference per portrait-bearing actor').toBe(expectReferenced.length);
    expectReferenced.forEach((a, i) => {
        const ref = render.references[i];
        expect(ref.name, 'reference slot ' + i + ' is named by plan order').toBe('actor' + String.fromCharCode(97 + i));
        expect(ref.actorId, 'reference slot ' + i + ' is ' + a.name).toBe(a.actorId);
        expect(ref.portraitObjectId, 'reference slot ' + i + ' carries ' + a.name + "'s portrait").toBe(a.portraitObjectId);
        expect(render.compiledPrompt, a.name + ' is tied to reference image ' + (i + 1) + ' in the prompt')
            .toContain('(the ' + ['first', 'second'][i] + ' reference image) is ' + a.name);
    });
    expect(typeof render.compiledPrompt === 'string' && render.compiledPrompt.length > 0, 'compiledPrompt is non-empty').toBe(true);
    expect(render.compiledPrompt, 'the system character is named in the compiled prompt').toContain('Mira');
    expect(render.compiledPrompt, 'the user character is named in the compiled prompt').toContain('Theo');
    expect(render.compiledPrompt, 'the system character is positioned on the left').toContain('on the left');
    expect(render.compiledPrompt, 'the user character is positioned on the right').toContain('on the right');
    expect(render.compiledPrompt, 'the two-figure cue rides as a HIGH element').toContain('two people in scene');
    expect(typeof render.model === 'string' && render.model.length > 0, 'model is non-empty').toBe(true);
    expect(render.canvas && render.canvas.width > 0 && render.canvas.height > 0, 'canvas has positive dimensions: ' + JSON.stringify(render.canvas)).toBe(true);
    expect([render.canvas.width, render.canvas.height], 'the plan canvas honors the posted 512x512').toEqual([512, 512]);
    expect(png.dims, 'the rendered PNG is the plan canvas').toEqual([render.canvas.width, render.canvas.height]);
    expect(typeof render.planContentHash === 'string' && render.planContentHash.length > 0, 'planContentHash is non-empty').toBe(true);
    expect(Array.isArray(render.degradations), 'degradations is an array').toBe(true);
    expect(Array.isArray(render.configNotApplied), 'configNotApplied is an array').toBe(true);

    /// ACTOR_TEXT_ONLY is reported for a portrait-bearing actor that could NOT be attached as a
    /// reference. Every portrait-bearing fixture is attached above, and an actor without a portrait
    /// is never a degradation, so the entry must be absent on both branches (P2-7 expected one per
    /// portrait here; P10-C 3 made that the defect, not the contract).
    const textOnly = render.degradations.filter(d => typeof d === 'string' && d.startsWith('ACTOR_TEXT_ONLY: '));
    console.log('[item14-live] ' + tag + ' ACTOR_TEXT_ONLY entries=' + JSON.stringify(textOnly) + ' degradations=' + JSON.stringify(render.degradations));
    expect(textOnly, 'no actor falls back to text when its portrait is attached as a reference').toEqual([]);

    /// The posted config's v1 composite knobs are reported, never silently honoured or dropped; the style
    /// clause IS applied on this path so STYLE_CLAUSE never appears. Only knobs the body CARRIES are
    /// reported: the REST deserializer keeps the posted fields only (RecordDeserializer.java:378
    /// setFields) and the serializer omits numerics equal to the schema default (RecordSerializer.java:193),
    /// so the randomImageConfig template never carries sceneCreativity=0.65 and an absent knob is nothing
    /// to report. P2-9 asserted SCENE_CREATIVITY as "materialised to the schema default" but never reached
    /// this line live (every run skipped on the .39 outage); the caller posts the knob explicitly below.
    const codes = render.configNotApplied.map(s => String(s).split(':')[0]);
    expect(codes, 'skipLandscape=true posted -> SKIP_LANDSCAPE reported').toContain('SKIP_LANDSCAPE');
    expect(codes, 'compositeMode=classic posted -> COMPOSITE_MODE reported').toContain('COMPOSITE_MODE');
    expect(codes, 'sceneCreativity=0.55 posted -> SCENE_CREATIVITY reported').toContain('SCENE_CREATIVITY');
    expect(codes, 'hires=false posted -> no HIRES entry').not.toContain('HIRES');
    expect(codes, 'the style clause is applied on the plan path').not.toContain('STYLE_CLAUSE');

    /// Server side: one BASE stage through the renderer adapter; no v1 composite. A reference render
    /// goes through the compiled graph (SwarmRendererAdapter.executeGraph logs the graph hash), a
    /// text-only one through the plain generate call.
    const stagePattern = referenced ? /Stage BASE \(graph [^)]+\) rendered 1 image\(s\)/ : /Stage BASE rendered 1 image\(s\)/;
    const stageLine = r.log.split('\n').find(l => stagePattern.test(l));
    console.log('[item14-live] ' + tag + ' ' + (stageLine ? stageLine.trim() : 'NO ' + stagePattern + ' line found'));
    expect(stageLine, 'the illustration service rendered the BASE stage' + (referenced ? ' through the compiled reference graph' : '')).toBeTruthy();
    expect(r.compositeLine, 'no v1 composite ran on the v3 path').toBeFalsy();
    expect(r.log, 'no v1 composite ran on the v3 path').not.toContain('Scene composite [');
    return { image, render, raw: png.raw, dims: png.dims, log: r.log, sceneDescLine: r.sceneDescLine, durationMs: r.durationMs };
}

/// GET /rest/config/render-path as the shared user; the chat key decides which contract applies below.
async function readRenderPath(ctx) {
    const resp = await ctx.get(REST + '/config/render-path');
    const text = await resp.text();
    expect(resp.status(), 'GET /rest/config/render-path: ' + text.slice(0, 200)).toBe(200);
    const body = JSON.parse(text);
    expect(body && Object.prototype.hasOwnProperty.call(body, 'chat'),
        'GET /rest/config/render-path must carry a chat key (P2-7); body=' + text.slice(0, 200)).toBe(true);
    expect(['v1', 'v3'], 'chat render path is v1 or v3').toContain(body.chat);
    console.log('[item14-live] render-path ' + text.replace(/\s+/g, ' '));
    return body;
}

/// The objectId of a charPerson's portrait (profile.portrait), or null. A portrait is what makes the
/// plan actor `referenced`, and since P10-C 3 what the chat scene attaches as a FLUX.2 reference image.
async function portraitOf(ctx, charRec, organizationId) {
    const resp = await ctx.post(REST + '/model/search', {
        data: {
            schema: 'io.query', type: 'olio.charPerson',
            fields: [
                { name: 'objectId', comparator: 'equals', value: charRec.objectId },
                { name: 'organizationId', comparator: 'equals', value: organizationId }
            ],
            request: ['id', 'objectId', 'name', 'profile.portrait'],
            recordCount: 1, cache: false
        }
    });
    expect(resp.ok(), 'search olio.charPerson ' + charRec.objectId + ' HTTP ' + resp.status()).toBe(true);
    const found = (await resp.json()).results || [];
    const rec = found.length ? found[0] : null;
    const portrait = rec && rec.profile && rec.profile.portrait;
    const oid = portrait && portrait.objectId ? portrait.objectId : null;
    console.log('[item14-live] ' + charRec.name + ' portrait=' + (oid || 'none'));
    return oid;
}

/// The SD server the stack's /System `sd` connection points at (.39 on the test stack). The shared user
/// cannot read that connection, so the stack repoint has to be mirrored here: E2E_SD_SERVER overrides it.
const SD_PROBE_URL = (process.env.E2E_SD_SERVER || 'http://192.168.1.39:7801').replace(/\/?$/, '/');

/// One host-side probe of the SD server the stack is configured against, logged for the report.
async function probeSwarmFromHost(url) {
    const ac = new AbortController();
    const timer = setTimeout(() => ac.abort(), 5000);
    try {
        const resp = await fetch(url, { signal: ac.signal });
        console.log('[item14-live] host probe ' + url + ' -> HTTP ' + resp.status);
        return 'HTTP ' + resp.status;
    } catch (e) {
        const msg = (e && (e.cause && e.cause.code || e.name || e.message)) || String(e);
        console.log('[item14-live] host probe ' + url + ' -> ' + msg);
        return msg;
    } finally {
        clearTimeout(timer);
    }
}

test.describe('generateScene live composite modes (item 14 live)', () => {
    test.skip(!process.env.E2E_SD_LIVE, 'set E2E_SD_LIVE=1 to generate a real scene on the stack SD server');

    test('scene render follows the pinned chat render path: v1 classic honors the posted size and absent compositeMode resolves to flux2; v3 renders one BASE stage through the illustration service', async ({ request }) => {
        /// Two real chat turns + two scene-description LLM calls + two SD renders. The container Ollama
        /// may be CPU-only; timings are recorded, never asserted.
        test.setTimeout(1500000);
        const { ctx, shared } = await userContext(request);
        try {
            const princResp = await ctx.get(REST + '/principal');
            expect(princResp.ok()).toBe(true);
            const principal = await princResp.json();
            expect(principal.name).toBe(shared.testUserName);
            const orgId = principal.organizationId;

            await requireServices(test, ['llm', 'sd']);
            const route = await resolveChatRoute();
            console.log('[item14-live] [e2e-llm] route=' + route.route + ' server=' + route.serverUrl
                + ' analysis=' + route.analysisModel + ' pb=' + route.pbModel);

            /// P2-7: the boot-pinned chat.renderPath decides which contract the scene call honours below.
            /// A body without a chat key means the Service7 under test predates P2-7 (readRenderPath fails
            /// with that message). The host-side probe of the stack's SD server (the /System `sd`
            /// connection, .39 on the test stack) is the independent evidence a v3 outage skip requires.
            const renderPath = await readRenderPath(ctx);
            const chatPath = renderPath.chat;
            const swarmProbe = await probeSwarmFromHost(SD_PROBE_URL);
            const swarmHostProbeFailed = !/^HTTP \d+$/.test(swarmProbe);
            console.log('[item14-live] chat renderPath=' + chatPath + ' swarm host probe ' + SD_PROBE_URL + '=' + swarmProbe
                + (swarmHostProbeFailed ? ' (unreachable from the host)' : ''));

            /// A connection + chatConfig the shared user OWNS. generateScene reads the chatRequest's own
            /// chatConfig for the scene-description call (Chat.generateSceneDescription), so the library
            /// contentAnalysis config is not involved here.
            const cfgName = await ensureChatConfig(request, orgId, {
                configName: 'e2e-scene-classic', connectionName: 'e2e-scene-classic-conn'
            });
            expect(cfgName, 'ensureChatConfig resolved a user-owned chatConfig').toBe('e2e-scene-classic');
            const chatDir = await ensurePath(ctx, 'auth.group', 'data', '~/Chat');
            expect(chatDir && chatDir.id, '~/Chat').toBeTruthy();
            let cfg = await findNamed(ctx, 'olio.llm.chatConfig', cfgName, orgId, chatDir.id,
                ['id', 'objectId', 'name', 'model', 'analyzeModel', 'systemCharacter', 'userCharacter']);
            expect(cfg && cfg.objectId, 'chatConfig ' + cfgName).toBeTruthy();

            /// Two characters in the shared user's ~/Characters (stable names, reused across runs).
            const charDir = await ensurePath(ctx, 'auth.group', 'data', '~/Characters');
            expect(charDir && charDir.id, '~/Characters').toBeTruthy();
            const sysChar = await findOrCreateNamed(ctx, 'olio.charPerson', 'Mira SceneE2E', orgId, charDir,
                { firstName: 'Mira', lastName: 'SceneE2E', gender: 'female', age: 30, race: ['E'] });
            const usrChar = await findOrCreateNamed(ctx, 'olio.charPerson', 'Theo SceneE2E', orgId, charDir,
                { firstName: 'Theo', lastName: 'SceneE2E', gender: 'male', age: 30, race: ['E'] });

            const sysId = cfg.systemCharacter && cfg.systemCharacter.id;
            const usrId = cfg.userCharacter && cfg.userCharacter.id;
            if (sysId !== sysChar.id || usrId !== usrChar.id) {
                const patch = await ctx.patch(REST + '/model', {
                    data: {
                        schema: 'olio.llm.chatConfig', id: cfg.id, objectId: cfg.objectId, name: cfg.name,
                        systemCharacter: { schema: 'olio.charPerson', id: sysChar.id, objectId: sysChar.objectId },
                        userCharacter: { schema: 'olio.charPerson', id: usrChar.id, objectId: usrChar.objectId }
                    }
                });
                const patchText = (await patch.text()).trim();
                expect(patch.ok() && patchText === 'true', 'PATCH chatConfig characters: HTTP ' + patch.status() + ' ' + patchText).toBe(true);
                cfg = await findNamed(ctx, 'olio.llm.chatConfig', cfgName, orgId, chatDir.id,
                    ['id', 'objectId', 'name', 'systemCharacter', 'userCharacter']);
                expect(cfg.systemCharacter && cfg.systemCharacter.id, 'systemCharacter persisted').toBe(sysChar.id);
                expect(cfg.userCharacter && cfg.userCharacter.id, 'userCharacter persisted').toBe(usrChar.id);
            }

            /// generateScene requires a promptConfig (promptTemplate alone is not accepted there).
            const promptDir = await ensurePath(ctx, 'auth.group', 'data', '~/Prompts');
            expect(promptDir && promptDir.id, '~/Prompts').toBeTruthy();
            const promptCfg = await findOrCreateNamed(ctx, 'olio.llm.promptConfig', 'e2e-scene-classic-prompt', orgId, promptDir,
                { system: ['You are a brief roleplay partner. Reply in one short sentence, in character, no preamble.'] });

            /// Session via the chat service's own create route (puts it where the Ux expects it).
            const sessionName = 'e2e-scene-classic-' + randomUUID().slice(0, 8);
            const newResp = await ctx.post(REST + '/chat/new', {
                data: {
                    schema: 'olio.llm.chatRequest', name: sessionName,
                    chatConfig: { schema: 'olio.llm.chatConfig', id: cfg.id, objectId: cfg.objectId },
                    promptConfig: { schema: 'olio.llm.promptConfig', id: promptCfg.id, objectId: promptCfg.objectId }
                }
            });
            expect(newResp.status(), '/chat/new').toBe(200);
            const session = await newResp.json();
            expect(session.objectId, 'session objectId').toBeTruthy();
            console.log('[item14-live] session ' + sessionName + ' ' + session.objectId);

            /// Two real turns (see the header: with assist=false the first exchange is below the
            /// pruneSkip+2 start index, so one turn leaves generateSceneDescription with no history and
            /// the LLM leg of this route unexercised).
            await chatTurn(ctx, session, 'Walk with me along the harbor wall at sunset and tell me about the voyage.');
            await chatTurn(ctx, session, 'Then let us climb the lighthouse stairs and watch the ships come in.');

            /// Same template the Ux uses. Strip the mode fields and the optional refs so each case
            /// below controls the mode explicitly.
            const tmplResp = await ctx.get(REST + '/olio/randomImageConfig');
            expect(tmplResp.ok()).toBe(true);
            const template = await tmplResp.json();
            delete template.compositeMode;
            delete template.style;
            delete template.landscapeSetting;
            delete template.referenceImageId;
            template.hires = false;
            template.steps = 12;
            template.width = 512;
            template.height = 512;
            template.seed = -1;
            template.skipLandscape = true;
            /// A v1 knob the body carries (the template omits it: equal to the schema default, see generateSceneV3);
            /// v1 classic applies it as the merge creativity, v3 reports it as SCENE_CREATIVITY.
            template.sceneCreativity = 0.55;

            if (chatPath === 'v3') {
                /// (c) chat.renderPath=v3 (P2-7): the scene renders through the shared illustration service
                /// as one BASE stage; the v1 composite pipeline must not run. The posted compositeMode is
                /// still validated (item 14) but only reported in configNotApplied here. P10-C 3: each
                /// portrait-bearing actor is attached as a reference image (DIRECT_REFERENCE); the
                /// expectation is computed from the fixture records (both SceneE2E persons carry a
                /// distinct "Photo Op" portrait on am7test since 2026-10-14), never assumed.
                const expectReferenced = [];
                const miraPortrait = await portraitOf(ctx, sysChar, orgId);
                if (miraPortrait) expectReferenced.push({ name: 'Mira', actorId: sysChar.objectId, portraitObjectId: miraPortrait });
                const theoPortrait = await portraitOf(ctx, usrChar, orgId);
                if (theoPortrait) expectReferenced.push({ name: 'Theo', actorId: usrChar.objectId, portraitObjectId: theoPortrait });
                if (miraPortrait && theoPortrait) {
                    expect(miraPortrait, 'the two fixtures carry DISTINCT portraits (the composite must show two people)').not.toBe(theoPortrait);
                }
                console.log('[item14-live] v3: portrait-bearing fixtures=' + JSON.stringify(expectReferenced)
                    + (expectReferenced.length ? ' -> DIRECT_REFERENCE' : ' (none: TEXT_ONLY for no referenced actors)'));
                const v3 = await generateSceneV3(ctx, session, Object.assign({}, template, { compositeMode: 'classic' }), 'v3', expectReferenced, swarmHostProbeFailed);
                expect(v3.sceneDescLine, 'scene description was produced').toBeTruthy();
                expect(v3.sceneDescLine, 'scene description came from the LLM, not the no-history fallback')
                    .not.toContain('two people facing each other');
                expect(v3.log, 'the v1 landscape stage never runs on the v3 path').not.toContain('generateScene Stage 2:');
                console.log('[item14-live] v3 scene ' + v3.image.objectId + ' ' + v3.dims.join('x') + ' model=' + v3.render.model
                    + ' hash=' + v3.render.planContentHash + ' durationMs=' + v3.durationMs);
                return;
            }

            /// (a) explicit classic: img2img over a composited canvas; honors the posted width/height.
            const classic = await generateScene(ctx, session, Object.assign({}, template, { compositeMode: 'classic' }), 'classic');
            expect(classic.compositeLine, 'classic pipeline ran').toContain('Scene composite [classic]');
            expect(classic.log, 'flux2 pipeline must not run for compositeMode=classic').not.toContain('Scene composite [flux2]');
            expect(classic.log).toContain('generateScene Stage 2: Skipped (skipLandscape=true)');
            expect(classic.dims, 'classic honors the posted sdConfig width/height').toEqual([512, 512]);
            expect(classic.sceneDescLine, 'scene description was produced').toBeTruthy();
            expect(classic.sceneDescLine, 'scene description came from the LLM, not the no-history fallback')
                .not.toContain('two people facing each other');

            /// (b) absent compositeMode: the deserializer materializes the schema default
            /// (compositeMode="flux2"), so this is the FLUX2 branch at the flux2Defaults.json size —
            /// NOT classic. Pins the contract so a future "absent means classic" assumption fails here.
            const dflt = await generateScene(ctx, session, Object.assign({}, template), 'schema-default');
            expect(dflt.compositeLine, 'absent compositeMode resolves to the schema default flux2').toContain('Scene composite [flux2]');
            expect(dflt.log, 'classic pipeline must not run for an absent compositeMode').not.toContain('Scene composite [classic]');
            expect(dflt.log).toContain('generateScene Stage 2: Skipped (skipLandscape=true)');
            expect(dflt.dims, 'flux2 renders at the flux2Defaults.json size, overriding the posted 512x512').toEqual([1024, 768]);
            expect(dflt.sceneDescLine, 'scene description was produced').toBeTruthy();
            expect(dflt.sceneDescLine, 'scene description came from the LLM, not the no-history fallback')
                .not.toContain('two people facing each other');
        } finally {
            await apiLogout(ctx);
            await ctx.dispose();
        }
    });
});
