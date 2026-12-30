/**
 * Image action notes (aiDocs/ChatWardrobeTokensDesign.md §3.4b), against the live backend.
 *
 * When a chat ${image...} token is resolved, the client appends a system-written note right after it:
 *   ${image.<oid>.selfie,casual}<private>[image] Bob shares a picture of himself (selfie, casual): <caption>.</private>
 * The caption is the auto-tagger's (data.data.description, written by GET /tag/apply/{id}). The note is
 * persisted on the session record (so it reaches the LLM in later turns), hidden in the chat view, never
 * stacked, and lands only in the message that carried the token (user vs assistant intros share tokens).
 *
 * Principal: the shared test user (ensureSharedTestUser — NEVER admin). No LLM call: the session is
 * created with POST /rest/chat/new and its messages are seeded by PATCH. The tagger (tag.server) IS
 * called for real — test 1 fails if it cannot caption the fixture.
 *
 * Vite-source spec (dynamic /src imports): run with the Docker stack plus a Vite on 8898, e.g.
 *   AM7_BACKEND=https://127.0.0.1:9443 npx vite --port 8898
 *   PLAYWRIGHT_BASE_URL=https://127.0.0.1:9443 npx playwright test e2e/chatImageNotes.spec.js --workers=1 --project=chromium-vite
 */
import { test, expect } from './helpers/fixtures.js';
import { openChat, ensureChatSessionsSidebar } from './helpers/nav.js';
import { login } from './helpers/auth.js';
import { ensureSharedTestUser, ensurePath, createObject, apiLogin, apiLogout, requireServices } from './helpers/api.js';
import { request as pwRequest } from '@playwright/test';
import fs from 'fs';
import path from 'path';
import { fileURLToPath } from 'url';

const BASE_URL = process.env.PLAYWRIGHT_BASE_URL || 'https://localhost:8899';
const HERE = path.dirname(fileURLToPath(import.meta.url));
const RUN_TS = Date.now().toString(36);

let _user = {};
let _img = null;        // fixture data.data (identity + name)
let _imgName = null;    // fixture data.data name (1000x1000, so a thumbnail-sized viewer image is detectable)
let _bob = null;        // olio.charPerson, male — system character
let _sally = null;      // olio.charPerson, female — user character
let _cfg = null;        // olio.llm.chatConfig
let _prompt = null;     // olio.llm.promptConfig

test.beforeAll(async ({ request }) => {
    _user = await ensureSharedTestUser(request);
    let ctx = await pwRequest.newContext({ baseURL: BASE_URL, ignoreHTTPSErrors: true });
    try {
        let lr = await apiLogin(ctx, { user: _user.testUserName, password: _user.testPassword });
        if (!(lr.ok() || lr.status() === 204)) throw new Error('login failed: HTTP ' + lr.status());

        let gal = await ensurePath(ctx, 'auth.group', 'data', '~/Gallery/ImageNotesE2E');
        let imgB64 = fs.readFileSync(path.resolve(HERE, '..', 'public', 'media', 'maleModel.png')).toString('base64');
        let name = 'image-notes-' + RUN_TS + '.png';
        _imgName = name;
        _img = await createObject(ctx, 'data.data', { groupId: gal.id, groupPath: gal.path, name, contentType: 'image/png', dataBytesStore: imgB64 });
        if (!_img || !_img.objectId) throw new Error('fixture image create failed: ' + JSON.stringify(_img));

        let chars = await ensurePath(ctx, 'auth.group', 'data', '~/Characters');
        _bob = await createObject(ctx, 'olio.charPerson', { name: 'Bob Notes' + RUN_TS, firstName: 'Bob', lastName: 'Notes' + RUN_TS, gender: 'male', age: 30, race: ['E'], groupId: chars.id, groupPath: chars.path });
        _sally = await createObject(ctx, 'olio.charPerson', { name: 'Sally Notes' + RUN_TS, firstName: 'Sally', lastName: 'Notes' + RUN_TS, gender: 'female', age: 29, race: ['E'], groupId: chars.id, groupPath: chars.path });
        if (!_bob || !_bob.objectId || !_sally || !_sally.objectId) throw new Error('character create failed');

        let chat = await ensurePath(ctx, 'auth.group', 'data', '~/Chat');
        _prompt = await createObject(ctx, 'olio.llm.promptConfig', { name: 'ImageNotesPrompt-' + RUN_TS, groupId: chat.id, groupPath: chat.path, system: ['You are brief.'] });
        _cfg = await createObject(ctx, 'olio.llm.chatConfig', {
            name: 'ImageNotesCfg-' + RUN_TS, groupId: chat.id, groupPath: chat.path,
            model: 'qwen3:8b', serviceType: 'ollama', stream: false, prune: true, messageTrim: 20,
            systemCharacter: { schema: 'olio.charPerson', objectId: _bob.objectId, id: _bob.id },
            userCharacter: { schema: 'olio.charPerson', objectId: _sally.objectId, id: _sally.id },
            promptConfig: { schema: 'olio.llm.promptConfig', objectId: _prompt.objectId, id: _prompt.id }
        });
        if (!_cfg || !_cfg.objectId || !_prompt || !_prompt.objectId) throw new Error('config create failed');
        await ensurePath(ctx, 'auth.group', 'data', '~/ChatRequests');
        console.log('[image-notes] fixture=' + _img.objectId + ' bob=' + _bob.objectId + ' sally=' + _sally.objectId + ' cfg=' + _cfg.objectId);
        await apiLogout(ctx);
    } finally {
        await ctx.dispose();
    }
});

async function openChatView(page) {
    await openChat(page);
    await page.waitForURL(/.*#!\/chat/, { timeout: 15000 });
    await expect(page.locator('button[title="More chat actions"]')).toBeVisible({ timeout: 20000 });
    let wizardTitle = page.locator('text=Chat Library Setup');
    if (await wizardTitle.isVisible()) {
        await page.locator('button:has-text("Cancel")').click();
        await expect(wizardTitle).not.toBeVisible({ timeout: 5000 });
    }
}

/// Sessions sidebar -> filter -> row click, waiting for the history fetch and the header (bugfix3-live pattern).
async function selectSession(page, name) {
    /// The session list loads once when the chat view opens (beforeEach), i.e. before the test seeds its
    /// session, so reload and reopen the chat to list the new row. (Calling ConversationManager.refresh()
    /// through a dynamic import refreshed a list the rendered panel did not use.)
    await page.reload();
    await openChatView(page);
    let sidebar = await ensureChatSessionsSidebar(page);
    await sidebar.locator('input[placeholder="Filter sessions..."]').fill(name);
    let row = sidebar.locator('div.cursor-pointer:has(span[title="Delete session"])', { hasText: name });
    await expect(row, 'the seeded session must be listed').toHaveCount(1, { timeout: 15000 });
    /// The select callback is wired inside the async initChatView (chat.js ConversationManager.onSelect);
    /// a click that lands before it only highlights the row. Retry until the history request fires.
    let fetched = false;
    for (let attempt = 0; attempt < 5 && !fetched; attempt++) {
        let wait = page.waitForResponse(r => r.url().includes('/rest/chat/history'), { timeout: 8000 }).then(() => true, () => false);
        await row.click();
        fetched = await wait;
    }
    expect(fetched, 'selecting the session must fetch its history').toBe(true);
    await expect(page.locator('h2', { hasText: name }), 'chat header must show the selected session').toBeVisible({ timeout: 15000 });
}

/// Read the session's stored messages straight from the server (cache:false).
async function readSession(page, sessionType, sessionId) {
    return page.evaluate(async ({ sessionType, sessionId }) => {
        let { am7client } = await import('/src/core/am7client.js');
        let { page: pg } = await import('/src/core/pageClient.js');
        let q = am7client.newQuery(sessionType);
        q.field('id', sessionId);
        q.cache(false);
        q.entity.request.push('id', 'messages');
        let qr = await pg.search(q);
        return qr && qr.results && qr.results.length ? qr.results[0].messages : null;
    }, { sessionType, sessionId });
}

/// Seed `count` images tagged with the system character's name + a content tag, and a session whose assistant
/// messages come from msgsFor(imageObjectIds, tagOnlyToken). Returns { sessionId, sessionType, imgs }.
async function seedTaggedImagesAndSession(page, { name, ctag, count, msgsFor }) {
    let tok = '${image.' + ctag + '}';
    let imgB64 = fs.readFileSync(path.resolve(HERE, '..', 'public', 'media', 'maleModel.png')).toString('base64');
    let seeded = await page.evaluate(async ({ cfgOid, promptOid, ctag, count, bobName, imgB64, name }) => {
        let { am7client } = await import('/src/core/am7client.js');
        let { am7model } = await import('/src/core/model.js');
        let { am7chat } = await import('/src/chat/chatUtil.js');
        let { page: pg } = await import('/src/core/pageClient.js');
        let gal = await pg.makePath('auth.group', 'data', '~/Gallery/ImageNotesE2E');
        let tagDir = await pg.makePath('auth.group', 'data', '~/Tags');
        if (!gal || !tagDir) return { error: 'no gallery/tags dir' };
        async function getTag(tagName) {
            let q = am7client.newQuery('data.tag');
            q.field('name', tagName); q.field('type', 'data.data'); q.cache(false);
            let qr = await pg.search(q);
            let t = qr && qr.results && qr.results.length ? qr.results[0] : null;
            if (!t) {
                let nt = am7model.newPrimitive('data.tag');
                nt.name = tagName; nt.type = 'data.data'; nt.groupId = tagDir.id; nt.groupPath = tagDir.path;
                t = await new Promise(r => am7client.create('data.tag', nt, r));
            }
            return t && t.objectId ? t : null;
        }
        let nameTag = await getTag(bobName);
        let contentTag = await getTag(ctag);
        if (!nameTag || !contentTag) return { error: 'tag create failed' };
        let imgs = [];
        for (let i = 0; i < count; i++) {
            let d = am7model.newPrimitive('data.data');
            d.name = ctag + '-' + i + '.png'; d.contentType = 'image/png'; d.groupId = gal.id; d.groupPath = gal.path;
            d.dataBytesStore = imgB64;
            let c = await new Promise(r => am7client.create('data.data', d, r));
            if (!c || !c.objectId) return { error: 'image create failed ' + i };
            for (let t of [nameTag, contentTag]) {
                if (!await new Promise(r => am7client.member('data.tag', t.objectId, null, 'data.data', c.objectId, true, r))) return { error: 'tag member failed' };
            }
            imgs.push(c.objectId);
        }
        let req = await am7chat.getChatRequest(name, { objectId: cfgOid }, { objectId: promptOid });
        if (!req) return { error: 'chat/new failed' };
        return { imgs, reqOid: req.objectId };
    }, { cfgOid: _cfg.objectId, promptOid: _prompt.objectId, ctag, count, bobName: 'Bob Notes' + RUN_TS, imgB64, name });
    if (seeded.error) return seeded;
    let contents = msgsFor(seeded.imgs, tok);
    let out = await page.evaluate(async ({ reqOid, contents }) => {
        let { am7client } = await import('/src/core/am7client.js');
        let { am7model } = await import('/src/core/model.js');
        let { am7view } = await import('/src/core/view.js');
        let { page: pg } = await import('/src/core/pageClient.js');
        let q0 = am7client.newQuery('olio.llm.chatRequest');
        q0.field('objectId', reqOid); q0.cache(false);
        q0.entity.request.push('id', 'objectId', 'session', 'sessionType');
        let full = (await pg.search(q0)).results[0];
        if (!full || !full.session) return { error: 'no session' };
        let q = am7view.viewQuery(am7model.newInstance(full.sessionType));
        q.field('id', full.session.id); q.cache(false); q.entity.request.push('messages');
        let sess = (await pg.search(q)).results[0];
        if (!sess.messages) sess.messages = [];
        for (let c of contents) sess.messages.push({ schema: 'olio.llm.openai.openaiMessage', role: 'assistant', content: c });
        if (!sess[am7model.jsonModelKey]) sess[am7model.jsonModelKey] = full.sessionType;
        let patched = await pg.patchObject(sess);
        am7client.clearCache(full.sessionType);
        await Promise.resolve(am7client.clearCache('olio.llm.chatRequest', false));
        return { sessionId: full.session.id, sessionType: full.sessionType, patched };
    }, { reqOid: seeded.reqOid, contents });
    if (out.error) return out;
    return Object.assign(out, { imgs: seeded.imgs, tok });
}

/// Poll the stored session until the assistant message starting with `prefix` has its tag-only token rewritten to an
/// objectId; returns that objectId.
async function resolvedIdIn(page, setup, prefix, ctag, timeout) {
    let id = null;
    await expect.poll(async () => {
        let msgs = await readSession(page, setup.sessionType, setup.sessionId);
        let a = msgs ? msgs.find(mm => mm.role === 'assistant' && (mm.content || '').indexOf(prefix) === 0) : null;
        if (!a) return null;
        let mt = a.content.match(new RegExp('\\$\\{image\\.([0-9a-f-]{36})\\.' + ctag + '\\}'));
        id = mt ? mt[1] : null;
        return id;
    }, { timeout, intervals: [2000] }).not.toBeNull();
    return id;
}

test.describe('Chat image action notes (live backend)', () => {

    test.beforeEach(async ({ page }) => {
        await login(page, { user: _user.testUserName, password: _user.testPassword });
        await openChatView(page);
    });

    test('note helpers: build, detect, idempotent replace, and the real tagger caption', async ({ page }) => {
        await requireServices(test, ['tag']);
        test.setTimeout(180000);
        let r = await page.evaluate(async (oid) => {
            let { am7imageTokens: t } = await import('/src/chat/imageTokens.js');
            let bob = { firstName: 'Bob', gender: 'male' };
            let sally = { firstName: 'Sally', gender: 'female' };
            let tok = '${image.' + oid + '.selfie,casual}';
            let note = t.buildImageNote(bob, ['selfie', 'casual'], 'a man smiling on a porch');
            let noCap = t.buildImageNote(sally, ['casual'], null);
            let nullCap = t.buildImageNote(sally, ['casual'], 'null');
            let once = t.replaceUnannotated('hi ' + tok + ' bye', tok, tok + note);
            let twice = t.replaceUnannotated(once, tok, tok + note);
            let two = t.replaceUnannotated(once + ' ' + tok, tok, tok + note);
            let caption = await t.describeImage(oid);
            return {
                note, noCap, nullCap, once, twice, two,
                hasOnce: t.hasImageNote(once, tok), needsOnce: t.needsImageNote(once, tok),
                needsTwo: t.needsImageNote(two, tok), caption
            };
        }, _img.objectId);
        console.log('[image-notes] helpers: ' + JSON.stringify(r));

        expect(r.note).toBe('<private>[image] Bob shares a picture of himself (selfie, casual): a man smiling on a porch.</private>');
        expect(r.noCap).toBe('<private>[image] Sally shares a picture of herself (casual), posing for the camera.</private>');
        expect(r.nullCap, 'a literal "null" caption is treated as absent').toBe(r.noCap);
        expect(r.hasOnce).toBe(true);
        expect(r.needsOnce).toBe(false);
        expect(r.twice, 'second replace must not stack a second note').toBe(r.once);
        expect(r.needsTwo, 'a second, un-annotated occurrence still needs its note').toBe(false);
        expect((r.two.match(/\[image\]/g) || []).length, 'each occurrence annotated exactly once').toBe(2);
        expect(r.caption, 'the auto-tagger must caption the fixture (GET /tag/apply)').toBeTruthy();
    });

    test('resolving a chat persists one note per token, in the right message, hidden in the view', async ({ page }) => {
        test.setTimeout(240000);
        page.on('console', mm => { if (mm.type() === 'error' || mm.type() === 'warning' || /image|resolve|patch/i.test(mm.text())) console.log('[browser ' + mm.type() + '] ' + mm.text().substring(0, 300)); });
        page.on('pageerror', e => console.log('[pageerror] ' + e.message));
        let name = 'ImageNotes-' + RUN_TS + '-' + Date.now().toString(36);
        let tok = '${image.' + _img.objectId + '.selfie,casual}';
        let utok = '${image.' + _img.objectId + '.casual}';

        let setup = await page.evaluate(async ({ name, cfgOid, promptOid, tok, utok }) => {
            let { am7client } = await import('/src/core/am7client.js');
            let { am7model } = await import('/src/core/model.js');
            let { am7chat } = await import('/src/chat/chatUtil.js');
            let { am7view } = await import('/src/core/view.js');
            let { page: pg } = await import('/src/core/pageClient.js');
            let req = await am7chat.getChatRequest(name, { objectId: cfgOid }, { objectId: promptOid });
            if (!req) return { error: 'chat/new failed' };
            let q0 = am7client.newQuery('olio.llm.chatRequest');
            q0.field('objectId', req.objectId);
            q0.cache(false);
            q0.entity.request.push('id', 'objectId', 'session', 'sessionType');
            let qr0 = await pg.search(q0);
            let full = qr0 && qr0.results && qr0.results.length ? qr0.results[0] : null;
            if (!full || !full.session) return { error: 'no session' };
            let q = am7view.viewQuery(am7model.newInstance(full.sessionType));
            q.field('id', full.session.id);
            q.cache(false);
            q.entity.request.push('messages');
            let sess = (await pg.search(q)).results[0];
            if (!sess.messages) sess.messages = [];
            sess.messages.push({ schema: 'olio.llm.openai.openaiMessage', role: 'assistant', content: 'Here you go ' + tok });
            sess.messages.push({ schema: 'olio.llm.openai.openaiMessage', role: 'user', content: 'Me too ' + utok });
            if (!sess[am7model.jsonModelKey]) sess[am7model.jsonModelKey] = full.sessionType;
            let patched = await pg.patchObject(sess);
            am7client.clearCache(full.sessionType);
            await Promise.resolve(am7client.clearCache('olio.llm.chatRequest', false));
            return { sessionId: full.session.id, sessionType: full.sessionType, patched, count: sess.messages.length };
        }, { name, cfgOid: _cfg.objectId, promptOid: _prompt.objectId, tok, utok });
        expect(setup.error, JSON.stringify(setup)).toBeUndefined();
        console.log('[image-notes] seeded ' + JSON.stringify(setup));

        // Select the session: rendering triggers resolveChatImages for both tokens.
        await selectSession(page, name);

        // Poll the stored session until both notes land.
        let msgs = null;
        await expect.poll(async () => {
            msgs = await readSession(page, setup.sessionType, setup.sessionId);
            if (!msgs) return 0;
            return msgs.filter(mm => mm.content && mm.content.indexOf('<private>[image]') !== -1).length;
        }, { timeout: 150000, intervals: [2000] }).toBe(2);

        let a = msgs.find(mm => mm.role === 'assistant' && mm.content.indexOf(tok) !== -1);
        let u = msgs.find(mm => mm.role === 'user' && mm.content.indexOf(utok) !== -1);
        console.log('[image-notes] assistant: ' + a.content);
        console.log('[image-notes] user: ' + u.content);
        expect(a.content.indexOf(tok + '<private>[image] Bob shares a picture of himself (selfie, casual)'), 'assistant note follows the token, names Bob').toBe('Here you go '.length);
        expect(u.content.indexOf(utok + '<private>[image] Sally shares a picture of herself (casual)'), 'user note follows the token, names Sally').toBe('Me too '.length);
        expect((a.content.match(/\[image\]/g) || []).length).toBe(1);
        expect((u.content.match(/\[image\]/g) || []).length).toBe(1);

        // Hidden in the chat view, while the image itself still renders.
        await expect(page.locator('text=shares a picture of')).toHaveCount(0);
        await expect(page.locator('img[data-token-key^="' + _img.objectId + '"]').first()).toBeVisible({ timeout: 30000 });

        // Idempotent across a fresh page load (empty in-memory cache re-triggers resolution).
        await page.reload();
        await openChatView(page);
        await selectSession(page, name);
        await expect(page.locator('img[data-token-key^="' + _img.objectId + '"]').first()).toBeVisible({ timeout: 60000 });
        await page.waitForTimeout(8000);
        let after = await readSession(page, setup.sessionType, setup.sessionId);
        let total = after.map(mm => (mm.content || '').match(/\[image\]/g) || []).reduce((n, x) => n + x.length, 0);
        expect(total, 'no notes stacked after a reload').toBe(2);
    });

    /// 2026-12-21 bug: a tag-only token (${image.casual}) resolved and was patched to ${image.<oid>.casual},
    /// but the view kept the placeholder until a page refresh. The renderer looked the cache up only by the
    /// token's full key ("<oid>.casual"), which nothing had cached (resolve caches the oid and the OLD key),
    /// and the follow-up resolve skipped the token because its oid WAS cached. Seed the image so the
    /// tag search finds it (character name tag + a unique content tag) — no SD generation needed.
    test('a tag-only token renders its image in place, without a refresh', async ({ page }) => {
        test.setTimeout(240000);
        page.on('pageerror', e => console.log('[pageerror] ' + e.message));
        let name = 'ImageTagOnly-' + RUN_TS + '-' + Date.now().toString(36);
        /// Alphanumeric only: a '-' would make the parser read it as an objectId, a '.' as a separator.
        let ctag = 'e2etag' + RUN_TS + Date.now().toString(36);
        let tok = '${image.' + ctag + '}';

        let setup = await page.evaluate(async ({ name, cfgOid, promptOid, tok, ctag, imgOid, bobName }) => {
            let { am7client } = await import('/src/core/am7client.js');
            let { am7model } = await import('/src/core/model.js');
            let { am7chat } = await import('/src/chat/chatUtil.js');
            let { am7view } = await import('/src/core/view.js');
            let { page: pg } = await import('/src/core/pageClient.js');

            let tagDir = await pg.makePath('auth.group', 'data', '~/Tags');
            if (!tagDir) return { error: 'no ~/Tags' };
            async function tagImage(tagName) {
                let q = am7client.newQuery('data.tag');
                q.field('name', tagName);
                q.field('type', 'data.data');
                q.cache(false);
                let qr = await pg.search(q);
                let t = qr && qr.results && qr.results.length ? qr.results[0] : null;
                if (!t) {
                    let nt = am7model.newPrimitive('data.tag');
                    nt.name = tagName; nt.type = 'data.data'; nt.groupId = tagDir.id; nt.groupPath = tagDir.path;
                    t = await new Promise(r => am7client.create('data.tag', nt, r));
                }
                if (!t || !t.objectId) return false;
                return new Promise(r => am7client.member('data.tag', t.objectId, null, 'data.data', imgOid, true, r));
            }
            if (!await tagImage(bobName)) return { error: 'name tag failed' };
            if (!await tagImage(ctag)) return { error: 'content tag failed' };

            let req = await am7chat.getChatRequest(name, { objectId: cfgOid }, { objectId: promptOid });
            if (!req) return { error: 'chat/new failed' };
            let q0 = am7client.newQuery('olio.llm.chatRequest');
            q0.field('objectId', req.objectId);
            q0.cache(false);
            q0.entity.request.push('id', 'objectId', 'session', 'sessionType');
            let full = (await pg.search(q0)).results[0];
            if (!full || !full.session) return { error: 'no session' };
            let q = am7view.viewQuery(am7model.newInstance(full.sessionType));
            q.field('id', full.session.id);
            q.cache(false);
            q.entity.request.push('messages');
            let sess = (await pg.search(q)).results[0];
            if (!sess.messages) sess.messages = [];
            sess.messages.push({ schema: 'olio.llm.openai.openaiMessage', role: 'assistant', content: 'Look at this ' + tok });
            if (!sess[am7model.jsonModelKey]) sess[am7model.jsonModelKey] = full.sessionType;
            let patched = await pg.patchObject(sess);
            am7client.clearCache(full.sessionType);
            await Promise.resolve(am7client.clearCache('olio.llm.chatRequest', false));
            return { sessionId: full.session.id, sessionType: full.sessionType, patched };
        }, { name, cfgOid: _cfg.objectId, promptOid: _prompt.objectId, tok, ctag, imgOid: _img.objectId, bobName: 'Bob Notes' + RUN_TS });
        expect(setup.error, JSON.stringify(setup)).toBeUndefined();

        await selectSession(page, name);

        // The token must be rewritten to carry the found image's objectId on the server ...
        await expect.poll(async () => {
            let msgs = await readSession(page, setup.sessionType, setup.sessionId);
            let a = msgs ? msgs.find(mm => mm.role === 'assistant' && (mm.content || '').indexOf('Look at this') === 0) : null;
            return a ? a.content.indexOf('${image.' + _img.objectId + '.' + ctag + '}') : -2;
        }, { timeout: 150000, intervals: [2000] }).toBe('Look at this '.length);

        // ... and the image must appear in the open view with NO reload.
        await expect(page.locator('img[data-token-key^="' + _img.objectId + '"]').first(),
            'resolved image must render without a refresh').toBeVisible({ timeout: 20000 });

        // Clicking the inline (256px thumbnail) image opens the viewer at FULL size, from /media — not
        // /thumbnail with the size stripped, which serves a scaled-down image (2026-12-21).
        await page.locator('img[data-token-key^="' + _img.objectId + '"]').first().click();
        let viewerImg = page.locator('img:not([data-token-key])[src*="/' + _imgName + '"]');
        await expect(viewerImg, 'viewer image must open').toBeVisible({ timeout: 15000 });
        let src = await viewerImg.getAttribute('src');
        console.log('[image-notes] viewer src=' + src);
        expect(src, 'viewer must load from /media').toContain('/media/');
        expect(src).not.toContain('/thumbnail/');
        await expect.poll(() => viewerImg.evaluate(el => el.complete ? el.naturalWidth : 0), { timeout: 15000 })
            .toBe(1000);
    });

    /// 2026-12-28 bug: a reply with the same tag-only token twice (${image.casual} ... ${image.casual})
    /// resolved both to ONE image: the first resolve was cached under the bare key "casual", the resolver
    /// skipped the second identical token string, and the tag search did not exclude the image already
    /// used. Seed TWO images carrying the same name + content tag, so both tokens can be satisfied by the
    /// tag search (no SD generation), and require two distinct objectIds.
    test('repeated identical tag-only tokens in one message resolve to different images', async ({ page }) => {
        test.setTimeout(240000);
        page.on('pageerror', e => console.log('[pageerror] ' + e.message));
        let name = 'ImageDup-' + RUN_TS + '-' + Date.now().toString(36);
        let ctag = 'e2edup' + RUN_TS + Date.now().toString(36);
        let tok = '${image.' + ctag + '}';

        let setup = await page.evaluate(async ({ name, cfgOid, promptOid, tok, ctag, bobName, imgB64 }) => {
            let { am7client } = await import('/src/core/am7client.js');
            let { am7model } = await import('/src/core/model.js');
            let { am7chat } = await import('/src/chat/chatUtil.js');
            let { am7view } = await import('/src/core/view.js');
            let { page: pg } = await import('/src/core/pageClient.js');

            let gal = await pg.makePath('auth.group', 'data', '~/Gallery/ImageNotesE2E');
            let tagDir = await pg.makePath('auth.group', 'data', '~/Tags');
            if (!gal || !tagDir) return { error: 'no gallery/tags dir' };
            async function getTag(tagName) {
                let q = am7client.newQuery('data.tag');
                q.field('name', tagName);
                q.field('type', 'data.data');
                q.cache(false);
                let qr = await pg.search(q);
                let t = qr && qr.results && qr.results.length ? qr.results[0] : null;
                if (!t) {
                    let nt = am7model.newPrimitive('data.tag');
                    nt.name = tagName; nt.type = 'data.data'; nt.groupId = tagDir.id; nt.groupPath = tagDir.path;
                    t = await new Promise(r => am7client.create('data.tag', nt, r));
                }
                return t && t.objectId ? t : null;
            }
            let nameTag = await getTag(bobName);
            let contentTag = await getTag(ctag);
            if (!nameTag || !contentTag) return { error: 'tag create failed' };
            let imgs = [];
            for (let i = 0; i < 2; i++) {
                let d = am7model.newPrimitive('data.data');
                d.name = ctag + '-' + i + '.png'; d.contentType = 'image/png'; d.groupId = gal.id; d.groupPath = gal.path;
                d.dataBytesStore = imgB64;
                let c = await new Promise(r => am7client.create('data.data', d, r));
                if (!c || !c.objectId) return { error: 'image create failed ' + i };
                for (let t of [nameTag, contentTag]) {
                    if (!await new Promise(r => am7client.member('data.tag', t.objectId, null, 'data.data', c.objectId, true, r))) return { error: 'tag member failed' };
                }
                imgs.push(c.objectId);
            }

            let req = await am7chat.getChatRequest(name, { objectId: cfgOid }, { objectId: promptOid });
            if (!req) return { error: 'chat/new failed' };
            let q0 = am7client.newQuery('olio.llm.chatRequest');
            q0.field('objectId', req.objectId);
            q0.cache(false);
            q0.entity.request.push('id', 'objectId', 'session', 'sessionType');
            let full = (await pg.search(q0)).results[0];
            if (!full || !full.session) return { error: 'no session' };
            let q = am7view.viewQuery(am7model.newInstance(full.sessionType));
            q.field('id', full.session.id);
            q.cache(false);
            q.entity.request.push('messages');
            let sess = (await pg.search(q)).results[0];
            if (!sess.messages) sess.messages = [];
            sess.messages.push({ schema: 'olio.llm.openai.openaiMessage', role: 'assistant', content: 'First ' + tok + ' and second ' + tok });
            if (!sess[am7model.jsonModelKey]) sess[am7model.jsonModelKey] = full.sessionType;
            let patched = await pg.patchObject(sess);
            am7client.clearCache(full.sessionType);
            await Promise.resolve(am7client.clearCache('olio.llm.chatRequest', false));
            return { sessionId: full.session.id, sessionType: full.sessionType, patched, imgs };
        }, {
            name, cfgOid: _cfg.objectId, promptOid: _prompt.objectId, tok, ctag, bobName: 'Bob Notes' + RUN_TS,
            imgB64: fs.readFileSync(path.resolve(HERE, '..', 'public', 'media', 'maleModel.png')).toString('base64')
        });
        expect(setup.error, JSON.stringify(setup)).toBeUndefined();
        console.log('[image-dup] seeded ' + JSON.stringify(setup));

        await selectSession(page, name);

        // Both tokens must be rewritten on the server, each to a DIFFERENT seeded image.
        let ids = null;
        await expect.poll(async () => {
            let msgs = await readSession(page, setup.sessionType, setup.sessionId);
            let a = msgs ? msgs.find(mm => mm.role === 'assistant' && (mm.content || '').indexOf('First ') === 0) : null;
            if (!a) return -1;
            let re = new RegExp('\\$\\{image\\.([0-9a-f-]{36})\\.' + ctag + '\\}', 'g');
            ids = Array.from(a.content.matchAll(re)).map(mm => mm[1]);
            console.log('[image-dup] content: ' + a.content);
            return ids.length;
        }, { timeout: 150000, intervals: [2000] }).toBe(2);

        expect(ids[0], 'the two identical tokens must resolve to different images').not.toBe(ids[1]);
        expect(setup.imgs).toContain(ids[0]);
        expect(setup.imgs).toContain(ids[1]);
        await expect(page.locator('img[data-token-key^="' + ids[0] + '"]').first()).toBeVisible({ timeout: 20000 });
        await expect(page.locator('img[data-token-key^="' + ids[1] + '"]').first()).toBeVisible({ timeout: 20000 });
    });

    /// 2026-12-29 bug: the exclusion only covered images already in the SAME message, so a tag token in a later
    /// message re-shared a picture the chat had already shown. Six images carry the tags and five are already
    /// shown in earlier messages, so the later tag-only token must resolve to the sixth (no SD needed).
    test('a tag token never re-shares an image already shown earlier in the conversation', async ({ page }) => {
        test.setTimeout(240000);
        let name = 'ImageConvDup-' + RUN_TS + '-' + Date.now().toString(36);
        let ctag = 'e2econv' + RUN_TS + Date.now().toString(36);
        // Six matching images, five already shown in earlier messages: only image 5 is new. (The old per-message
        // exclusion picked at random among all six, so it passed this only by a 1-in-6 chance.)
        let setup = await seedTaggedImagesAndSession(page, { name, ctag, count: 6, msgsFor: (imgs, tok) =>
            imgs.slice(0, 5).map((oid, i) => 'Earlier ' + i + ' ${image.' + oid + '.' + ctag + '}').concat(['Later ' + tok]) });
        expect(setup.error, JSON.stringify(setup)).toBeUndefined();
        console.log('[image-conv] seeded ' + JSON.stringify(setup));
        await selectSession(page, name);
        let id = await resolvedIdIn(page, setup, 'Later ', ctag, 150000);
        expect(setup.imgs.slice(0, 5), 'an image already shown earlier must not be reused').not.toContain(id);
        expect(id, 'the one matching image not yet in the chat is picked').toBe(setup.imgs[5]);
    });

    /// 2026-12-29: ${image.selfie} with no image tagged "selfie" must generate one. The tag matcher skipped "selfie"
    /// (carried over from Ux7 dialog.js:406), so any picture tagged with the character's name matched and nothing was
    /// generated. The /reimage call is intercepted (answered null, the client's "Failed to generate image" branch): this pins the client's decision to generate, not SD.
    test('a selfie token with no selfie-tagged image requests generation instead of reusing another image', async ({ page }) => {
        test.setTimeout(180000);
        let name = 'ImageSelfie-' + RUN_TS + '-' + Date.now().toString(36);
        let ctag = 'e2eself' + RUN_TS + Date.now().toString(36);
        let reimage = [];
        await page.route('**/reimage', async (route) => {
            reimage.push(route.request().url());
            await route.fulfill({ status: 200, contentType: 'application/json', body: 'null' });
        });
        /// One image of Bob, tagged with his name and a content tag, never "selfie".
        let setup = await seedTaggedImagesAndSession(page, { name, ctag, count: 1, msgsFor: () => ['Look ${image.selfie}'] });
        expect(setup.error, JSON.stringify(setup)).toBeUndefined();
        await selectSession(page, name);
        /// Wait until the client either asked for generation or patched a found image into the message.
        let content = null;
        await expect.poll(async () => {
            let msgs = await readSession(page, setup.sessionType, setup.sessionId);
            let a = msgs ? msgs.find(mm => mm.role === 'assistant' && (mm.content || '').indexOf('Look ') === 0) : null;
            content = a ? a.content : null;
            return reimage.length > 0 || (content !== null && content.indexOf('${image.selfie}') < 0);
        }, { timeout: 120000, intervals: [1000] }).toBe(true);
        console.log('[image-selfie] reimage calls=' + reimage.length + ' stored=' + content);
        expect(content, 'the non-selfie image must not be patched in as the selfie').not.toContain(setup.imgs[0]);
        expect(reimage.length, 'no selfie-tagged image exists, so the client must request generation').toBeGreaterThan(0);
    });

    /// The same, when the earlier image is the ONLY match: the later token must generate a new image (SD).
    test('when the only matching image is already in the conversation, a new image is generated', async ({ page }) => {
        await requireServices(test, ['sd']);
        test.setTimeout(600000);
        let name = 'ImageConvGen-' + RUN_TS + '-' + Date.now().toString(36);
        let ctag = 'e2egen' + RUN_TS + Date.now().toString(36);
        let setup = await seedTaggedImagesAndSession(page, { name, ctag, count: 1, msgsFor: (imgs, tok) => [
            'Earlier ${image.' + imgs[0] + '.' + ctag + '}',
            'Later ' + tok
        ] });
        expect(setup.error, JSON.stringify(setup)).toBeUndefined();
        console.log('[image-gen] seeded ' + JSON.stringify(setup));
        await selectSession(page, name);
        let id = await resolvedIdIn(page, setup, 'Later ', ctag, 540000);
        console.log('[image-gen] later token resolved to ' + id);
        expect(id, 'the only matching image is already in the chat, so a NEW image is generated').not.toBe(setup.imgs[0]);
        let gen = await page.evaluate(async (oid) => {
            let { am7client } = await import('/src/core/am7client.js');
            let d = await am7client.getFull('data.data', oid);
            return d ? { objectId: d.objectId, contentType: d.contentType, groupPath: d.groupPath, name: d.name } : null;
        }, id);
        console.log('[image-gen] generated ' + JSON.stringify(gen));
        expect(gen && gen.objectId, 'the generated image exists').toBe(id);
        expect(String(gen.contentType || '')).toMatch(/^image\//);
    });

    /// 2026-12-28 regression: a tag token resolved for session A's character, the user switched to session B
    /// while the resolve was in flight, and the patch went to B (the global `inst`) — the role fallback then
    /// wrote A's character image into B's message. Two sessions, two system characters, each with an image
    /// under the same content tag; A's tag search is held open while the view switches to B in-app.
    test('a resolve in flight when the session changes never patches the other session', async ({ page }) => {
        test.setTimeout(300000);
        page.on('pageerror', e => console.log('[pageerror] ' + e.message));
        let stamp = RUN_TS + Date.now().toString(36);
        let ctag = 'e2ex' + stamp;
        let tok = '${image.' + ctag + '}';
        let nameA = 'ImageXA-' + stamp, nameB = 'ImageXB-' + stamp;

        let setup = await page.evaluate(async ({ nameA, nameB, promptOid, cfgA, tok, ctag, stamp, imgB64, bobName }) => {
            let { am7client } = await import('/src/core/am7client.js');
            let { am7model } = await import('/src/core/model.js');
            let { am7chat } = await import('/src/chat/chatUtil.js');
            let { am7view } = await import('/src/core/view.js');
            let { page: pg } = await import('/src/core/pageClient.js');
            let create = (t, o) => new Promise(r => am7client.create(t, o, r));

            let gal = await pg.makePath('auth.group', 'data', '~/Gallery/ImageNotesE2E');
            let tagDir = await pg.makePath('auth.group', 'data', '~/Tags');
            let chars = await pg.makePath('auth.group', 'data', '~/Characters');
            let chat = await pg.makePath('auth.group', 'data', '~/Chat');
            async function getTag(tagName) {
                let q = am7client.newQuery('data.tag');
                q.field('name', tagName); q.field('type', 'data.data'); q.cache(false);
                let qr = await pg.search(q);
                let t = qr && qr.results && qr.results.length ? qr.results[0] : null;
                if (!t) {
                    let nt = am7model.newPrimitive('data.tag');
                    nt.name = tagName; nt.type = 'data.data'; nt.groupId = tagDir.id; nt.groupPath = tagDir.path;
                    t = await create('data.tag', nt);
                }
                return t;
            }
            async function seedImage(charName, label) {
                let d = am7model.newPrimitive('data.data');
                d.name = ctag + '-' + label + '.png'; d.contentType = 'image/png'; d.groupId = gal.id; d.groupPath = gal.path;
                d.dataBytesStore = imgB64;
                let c = await create('data.data', d);
                for (let tn of [charName, ctag]) {
                    let t = await getTag(tn);
                    await new Promise(r => am7client.member('data.tag', t.objectId, null, 'data.data', c.objectId, true, r));
                }
                return c.objectId;
            }
            // Second system character (Carl) and a config that uses him; A uses the fixture config (Bob).
            let carl = await create('olio.charPerson', { schema: 'olio.charPerson', name: 'Carl X' + stamp, firstName: 'Carl', lastName: 'X' + stamp, gender: 'male', age: 40, race: ['E'], groupId: chars.id, groupPath: chars.path });
            let fullA = await am7client.getFull('olio.llm.chatConfig', cfgA);
            let cfgB = await create('olio.llm.chatConfig', {
                schema: 'olio.llm.chatConfig', name: 'ImageXCfgB-' + stamp, groupId: chat.id, groupPath: chat.path,
                model: 'qwen3:8b', serviceType: 'ollama', stream: false, prune: true, messageTrim: 20,
                systemCharacter: { schema: 'olio.charPerson', objectId: carl.objectId, id: carl.id },
                userCharacter: fullA.userCharacter ? { schema: 'olio.charPerson', objectId: fullA.userCharacter.objectId, id: fullA.userCharacter.id } : undefined,
                promptConfig: { schema: 'olio.llm.promptConfig', objectId: promptOid }
            });
            if (!carl || !carl.objectId || !cfgB || !cfgB.objectId) return { error: 'carl/cfgB create failed' };
            let bobImg = await seedImage(bobName, 'bob');
            let carlImg = await seedImage('Carl X' + stamp, 'carl');

            async function seedSession(name, cfgOid, text) {
                let req = await am7chat.getChatRequest(name, { objectId: cfgOid }, { objectId: promptOid });
                let q0 = am7client.newQuery('olio.llm.chatRequest');
                q0.field('objectId', req.objectId); q0.cache(false);
                q0.entity.request.push('id', 'objectId', 'session', 'sessionType');
                let full = (await pg.search(q0)).results[0];
                let q = am7view.viewQuery(am7model.newInstance(full.sessionType));
                q.field('id', full.session.id); q.cache(false); q.entity.request.push('messages');
                let sess = (await pg.search(q)).results[0];
                if (!sess.messages) sess.messages = [];
                sess.messages.push({ schema: 'olio.llm.openai.openaiMessage', role: 'assistant', content: text + ' ' + tok });
                if (!sess[am7model.jsonModelKey]) sess[am7model.jsonModelKey] = full.sessionType;
                await pg.patchObject(sess);
                am7client.clearCache(full.sessionType);
                return { sessionId: full.session.id, sessionType: full.sessionType };
            }
            // Different text, so B's message is reachable only through the patch's role fallback.
            let a = await seedSession(nameA, cfgA, 'From A');
            let b = await seedSession(nameB, cfgB.objectId, 'From B');
            await Promise.resolve(am7client.clearCache('olio.llm.chatRequest', false));
            return { a, b, bobImg, carlImg };
        }, {
            nameA, nameB, promptOid: _prompt.objectId, cfgA: _cfg.objectId, tok, ctag, stamp, bobName: 'Bob Notes' + RUN_TS,
            imgB64: fs.readFileSync(path.resolve(HERE, '..', 'public', 'media', 'maleModel.png')).toString('base64')
        });
        expect(setup.error, JSON.stringify(setup)).toBeUndefined();
        console.log('[image-x] seeded ' + JSON.stringify(setup));

        // Hold the FIRST data.tag search (A's resolve) open for 12 s; later ones pass straight through.
        let held = false;
        await page.route('**/rest/model/search', async (route) => {
            let body = route.request().postData() || '';
            if (!held && body.indexOf('"data.tag"') !== -1 && body.indexOf(ctag) === -1 && body.indexOf('Bob Notes') !== -1) {
                held = true;
                console.log('[image-x] holding A tag search');
                await new Promise(r => setTimeout(r, 12000));
            }
            await route.continue();
        });

        // Open A (reload lists both seeded rows), then switch to B in-app — no reload, so A's resolve keeps running.
        await selectSession(page, nameA);
        await expect.poll(() => held, { timeout: 30000 }).toBe(true);
        let sidebar = await ensureChatSessionsSidebar(page);
        await sidebar.locator('input[placeholder="Filter sessions..."]').fill(nameB);
        let rowB = sidebar.locator('div.cursor-pointer:has(span[title="Delete session"])', { hasText: nameB });
        await expect(rowB).toHaveCount(1, { timeout: 15000 });
        await rowB.click();
        await expect(page.locator('h2', { hasText: nameB })).toBeVisible({ timeout: 15000 });

        // B must resolve to Carl's image, and never carry Bob's.
        let bContent = null;
        await expect.poll(async () => {
            let msgs = await readSession(page, setup.b.sessionType, setup.b.sessionId);
            let m1 = msgs ? msgs.find(mm => mm.role === 'assistant' && (mm.content || '').indexOf('From B') === 0) : null;
            bContent = m1 ? m1.content : null;
            return bContent && bContent.indexOf(setup.bobImg) !== -1 ? 'bob' : (bContent && bContent.indexOf(setup.carlImg) !== -1 ? 'carl' : 'none');
        }, { timeout: 150000, intervals: [2000] }).toBe('carl');
        // Let A's held resolve finish, then confirm it did not land in B afterwards either.
        await page.waitForTimeout(15000);
        let msgsB = await readSession(page, setup.b.sessionType, setup.b.sessionId);
        let finalB = msgsB.find(mm => mm.role === 'assistant' && (mm.content || '').indexOf('From B') === 0).content;
        console.log('[image-x] B: ' + finalB);
        expect(finalB.indexOf(setup.bobImg), "session A's character image must never be written into session B").toBe(-1);
        expect((finalB.match(/\[image\]/g) || []).length).toBe(1);
    });
});
