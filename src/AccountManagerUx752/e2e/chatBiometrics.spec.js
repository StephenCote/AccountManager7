/**
 * Chat biometrics (features/chat.js toggleBioCamera / handleFaceMetricCapture / withMetrics) — the Ux7 chat
 * "Camera" toggle that was dropped in the Ux752 port. Live stack, shared test user (NEVER admin).
 *
 * Chromium's fake webcam is fed the committed face fixture (e2e/media/faceTest.jpg, converted to a Y4M fake-camera file),
 * so the real camera component captures frames and the real /rest/face/analyze (face container) analyzes them.
 * The browser WebSocket is stubbed (troubleshooting.md), so the stub records what the chat would send and the
 * test asserts the outgoing "chat" frame carries the "(Metrics: {...})" suffix built from the live face result.
 */
import fs from 'fs';
import path from 'path';
import { fileURLToPath } from 'url';
import { test, expect, chromium, firefox, request as pwRequest } from '@playwright/test';
import { ensureSharedTestUser, deleteObject, requireServices } from './helpers/api.js';
import { login } from './helpers/auth.js';

const BASE_URL = process.env.PLAYWRIGHT_BASE_URL || 'https://localhost:8899';
const REST = BASE_URL + '/AccountManagerService7/rest';
function b64(s) { return Buffer.from(s).toString('base64'); }

// Chromium's fake webcam takes a Y4M file (a JPEG-concatenated .mjpeg is rejected: "Requested device not found").
// makeFaceY4m converts the committed JPEG fixture to a one-frame 640x480 I420 Y4M with a canvas in a normal page;
// Chromium loops the single frame. Output goes under test-results/ (gitignored, artifacts.md).
const FACE_FIXTURE = fileURLToPath(new URL('./media/faceTest.jpg', import.meta.url));
const FAKE_CAM = path.resolve(fileURLToPath(new URL('../test-results/chatBiometrics/face.y4m', import.meta.url)));

async function makeFaceY4m(page) {
    let dataUrl = 'data:image/jpeg;base64,' + fs.readFileSync(FACE_FIXTURE).toString('base64');
    await page.goto(BASE_URL + '/');
    let b64yuv = await page.evaluate(async (src) => {
        const W = 640, H = 480;
        let img = new Image();
        img.src = src;
        await img.decode();
        let c = document.createElement('canvas'); c.width = W; c.height = H;
        let g = c.getContext('2d');
        g.fillStyle = '#000'; g.fillRect(0, 0, W, H);
        let sc = Math.min(W / img.width, H / img.height), dw = img.width * sc, dh = img.height * sc;
        g.drawImage(img, (W - dw) / 2, (H - dh) / 2, dw, dh);
        let px = g.getImageData(0, 0, W, H).data;
        let clamp = (v) => Math.max(0, Math.min(255, Math.round(v)));
        let out = new Uint8Array(W * H * 3 / 2), U = W * H, V = U + U / 4;
        for (let y = 0; y < H; y++) for (let x = 0; x < W; x++) {
            let i = (y * W + x) * 4, r = px[i], gr = px[i + 1], b = px[i + 2];
            out[y * W + x] = clamp(0.257 * r + 0.504 * gr + 0.098 * b + 16);
            if (!(y & 1) && !(x & 1)) {
                let k = (y / 2) * (W / 2) + x / 2;
                out[U + k] = clamp(-0.148 * r - 0.291 * gr + 0.439 * b + 128);
                out[V + k] = clamp(0.439 * r - 0.368 * gr - 0.071 * b + 128);
            }
        }
        let bin = '';
        for (let j = 0; j < out.length; j += 0x8000) bin += String.fromCharCode.apply(null, out.subarray(j, j + 0x8000));
        return btoa(bin);
    }, dataUrl);
    fs.mkdirSync(path.dirname(FAKE_CAM), { recursive: true });
    fs.writeFileSync(FAKE_CAM, Buffer.concat([Buffer.from('YUV4MPEG2 W640 H480 F30:1 Ip A1:1 C420jpeg\nFRAME\n'), Buffer.from(b64yuv, 'base64')]));
}

test('chat biometrics toggle captures face metrics and sends them with the user message', async ({ page: plainPage }) => {
    await requireServices(test, ['face']);
    // Camera flags are browser-launch-wide, and the Y4M is built in a page first, so the flow runs in its own browser.
    await makeFaceY4m(plainPage);
    let camBrowser = await chromium.launch({ args: [
        '--host-resolver-rules=MAP localhost 127.0.0.1',
        '--use-fake-ui-for-media-stream',
        '--use-fake-device-for-media-stream',
        '--use-file-for-fake-video-capture=' + FAKE_CAM
    ] });
    let camContext = await camBrowser.newContext({ baseURL: BASE_URL, ignoreHTTPSErrors: true, permissions: ['camera'] });
    let page = await camContext.newPage();
    let shared = await ensureSharedTestUser(null);
    let api = await pwRequest.newContext({ baseURL: BASE_URL, ignoreHTTPSErrors: true });
    await api.post(REST + '/login', { data: { schema: 'auth.credential', organizationPath: '/Development',
        name: shared.testUserName, credential: b64(shared.testPassword), type: 'hashed_password' } });
    let stamp = Date.now();
    let first = 'BioChat-' + stamp + ' hello';
    let second = 'BioChat-' + stamp + ' how do I look';

    // Record every frame the (stubbed) WebSocket is asked to send. login() replaces window.WebSocket with its
    // stub class; the setter patches that class's send() so the frames land in window.__wsSent.
    await page.addInitScript(() => {
        window.__wsSent = [];
        let WS = window.WebSocket;
        Object.defineProperty(window, 'WebSocket', {
            configurable: true,
            get() { return WS; },
            set(v) {
                let orig = v.prototype.send;
                v.prototype.send = function(d) {
                    // pageClient.wssSend frames are {schema, message:{name, data}} with the payload base64-encoded in `data`; record it decoded.
                    let rec = String(d);
                    try { let o = JSON.parse(rec); let w = (o && o.message) || o; if (w && w.data) rec = (w.name || '') + ' ' + atob(w.data); } catch (e) { /* not JSON */ }
                    window.__wsSent.push(rec); return orig ? orig.call(this, d) : undefined; };
                WS = v;
            }
        });
    });

    // The stubbed socket never replies, so a sent message leaves the chat pending (composer disabled). Finish the
    // reply through the client's own stream callbacks, as pageClient's socket dispatch would (quickChatIcon.spec.js).
    async function finishReply() {
        await expect.poll(() => page.evaluate(() => !!(window.__am7page && window.__am7page.chatStream)),
            { timeout: 30000, message: 'a chat stream is registered for the pending reply' }).toBe(true);
        let ok = await page.evaluate(() => {
            let s = window.__am7page && window.__am7page.chatStream;
            if (!s) return false;
            s.onchatstart('e2e-stream'); s.onchatupdate('e2e-stream', 'ok'); s.onchatcomplete('e2e-stream');
            return true;
        });
        expect(ok, 'a chat stream was registered for the pending reply').toBe(true);
    }

    page.on('console', msg => {
        let t = msg.text();
        if (/camera|getUserMedia|webcam|face|permission|device/i.test(t)) console.log('[chat-bio][browser ' + msg.type() + '] ' + t);
    });

    try {
        await login(page, { user: shared.testUserName, password: shared.testPassword });
        await page.goto('/#!/main');
        let box = page.locator('[data-testid="quick-chat"] input[name="quickchat"]');
        await expect(box).toBeVisible({ timeout: 30000 });
        await box.fill(first);
        await box.press('Enter');
        await page.waitForURL(/#!\/chat/, { timeout: 30000 });

        let toggle = page.locator('[data-testid="chat-biometrics"]');
        await expect(toggle, 'biometrics toggle is in the composer tool row').toBeVisible({ timeout: 30000 });
        await finishReply();
        await expect(toggle).toHaveAttribute('aria-pressed', 'false');

        let faceResp = page.waitForResponse(r => r.url().includes('/rest/face/analyze') && r.request().method() === 'POST', { timeout: 60000 });
        await toggle.click();
        await expect(toggle).toHaveAttribute('aria-pressed', 'true');
        await expect(page.locator('video#facecam')).toHaveCount(1);

        let resp = await faceResp;
        let body = await resp.json().catch(() => null);
        console.log('[chat-bio] /face/analyze HTTP ' + resp.status() + ' dominant_emotion=' + (body && body.results && body.results[0] && body.results[0].dominant_emotion));
        expect(resp.status(), 'live face analysis of the fake-webcam frame').toBe(200);
        expect(body && body.results && body.results.length, 'face service found the fixture face').toBeGreaterThan(0);
        let emotion = body.results[0].dominant_emotion;

        // Let the response handler store faceProfile, then send a message through the composer.
        await page.waitForTimeout(500);
        let sentBefore = await page.evaluate(() => window.__wsSent.length);
        let input = page.locator('textarea[name="chatmessage"]');
        await expect(input).toBeEnabled({ timeout: 30000 });
        await input.fill(second);
        await input.press('Enter');

        await expect.poll(async () => page.evaluate((n) => window.__wsSent.slice(n).filter(f => f.includes('BioChat-')).length, sentBefore),
            { timeout: 15000, message: 'chat frame sent over the WebSocket' }).toBeGreaterThan(0);
        let frames = await page.evaluate((n) => window.__wsSent.slice(n).filter(f => f.includes('BioChat-')), sentBefore);
        let frame = frames[frames.length - 1];
        console.log('[chat-bio] outgoing frame: ' + frame.slice(0, 400));
        expect(frame, 'user message is in the frame').toContain('how do I look');
        expect(frame, 'metrics suffix is appended').toContain('(Metrics: ');
        expect(frame, 'metrics carry the live dominant emotion').toContain(emotion);

        // The displayed user message is the plain text, without the metrics suffix.
        let row = page.locator('[data-chat-role="user"]').filter({ hasText: second });
        await expect(row).toBeVisible({ timeout: 15000 });
        await expect(row).not.toContainText('(Metrics');
        await finishReply();
        await expect(input).toBeEnabled({ timeout: 15000 });

        // LLM Debug tab: the Biometrics section shows the current reading and logs captures + what was sent.
        await page.locator('[data-testid="chat-panel-toggle"]').click();
        let panel = page.locator('[data-testid="chat-side-panel"]');
        await expect(panel).toBeVisible();
        await panel.locator('[data-testid="chat-panel-tab-debug"]').click();
        let bio = panel.locator('[data-testid="chat-bio-debug"]');
        await expect(bio).toBeVisible();
        await expect(bio).toContainText('on');
        await expect(bio.locator('[data-testid="chat-bio-current"]')).toContainText('Current: ' + emotion);
        let bioLog = bio.locator('[data-testid="chat-bio-log"]');
        await expect(bioLog).toContainText('status: Camera on');
        await expect(bioLog).toContainText('camera: capturing: Capturing a frame every');
        await expect(bioLog).toContainText('camera: analyzed: Frame #');
        await expect(bioLog).toContainText('capture: ' + emotion);
        await expect(bioLog).toContainText('sent: (Metrics: {"emotion":"' + emotion + '"');
        console.log('[chat-bio] debug log: ' + (await bioLog.innerText()).split('\n').slice(0, 4).join(' | '));

        // Off: stops capture, removes the video element, and later messages carry no metrics.
        await toggle.click();
        await expect(toggle).toHaveAttribute('aria-pressed', 'false');
        await expect(page.locator('video#facecam')).toHaveCount(0);
        let sentMid = await page.evaluate(() => window.__wsSent.length);
        await input.fill('BioChat-' + stamp + ' no camera now');
        await input.press('Enter');
        await expect.poll(async () => page.evaluate((n) => window.__wsSent.slice(n).filter(f => f.includes('no camera now')).length, sentMid),
            { timeout: 15000 }).toBeGreaterThan(0);
        let offFrames = await page.evaluate((n) => window.__wsSent.slice(n).filter(f => f.includes('no camera now')), sentMid);
        expect(offFrames[offFrames.length - 1], 'no metrics once biometrics is off').not.toContain('(Metrics');
    } finally {
        let r = await api.post(REST + '/model/search', { data: { schema: 'io.query', type: 'olio.llm.chatRequest', cache: false,
            request: ['objectId'], fields: [{ name: 'name', comparator: 'like', value: 'BioChat-' + stamp + '%' }] } }).catch(() => null);
        let body = r && r.ok() ? await r.json() : null;
        for (let s of (body && body.results) || []) await deleteObject(api, 'olio.llm.chatRequest', s.objectId).catch(function () {});
        await api.get(REST + '/logout').catch(function () {});
        await api.dispose();
        await camBrowser.close();
    }
});

/**
 * Firefox: the camera turned on but /rest/face/analyze was never called (reported 2026-12-28 on Firefox 162).
 * Firefox's fake camera is a test pattern (no face), so this asserts only that capture frames reach the face
 * endpoint at all — the request, not the analysis. Needs the Playwright Firefox build (`npx playwright install firefox`).
 */
test('chat biometrics posts camera frames to the face endpoint in Firefox', async () => {
    await requireServices(test, ['face']);
    let ffBrowser = await firefox.launch({ firefoxUserPrefs: {
        'media.navigator.streams.fake': true,
        'media.navigator.permission.disabled': true,
        'network.dns.localDomains': 'localhost'
    } });
    let ctx = await ffBrowser.newContext({ baseURL: BASE_URL, ignoreHTTPSErrors: true });
    let page = await ctx.newPage();
    let shared = await ensureSharedTestUser(null);
    let api = await pwRequest.newContext({ baseURL: BASE_URL, ignoreHTTPSErrors: true });
    await api.post(REST + '/login', { data: { schema: 'auth.credential', organizationPath: '/Development',
        name: shared.testUserName, credential: b64(shared.testPassword), type: 'hashed_password' } });
    let stamp = Date.now();
    page.on('console', msg => {
        let t = msg.text();
        if (/camera|getUserMedia|webcam|face|permission|device|video/i.test(t)) console.log('[chat-bio-ff][browser ' + msg.type() + '] ' + t);
    });
    try {
        await login(page, { user: shared.testUserName, password: shared.testPassword });
        await page.goto('/#!/main');
        let box = page.locator('[data-testid="quick-chat"] input[name="quickchat"]');
        await expect(box).toBeVisible({ timeout: 30000 });
        await box.fill('BioChat-' + stamp + ' firefox');
        await box.press('Enter');
        await page.waitForURL(/#!\/chat/, { timeout: 30000 });

        let toggle = page.locator('[data-testid="chat-biometrics"]');
        await expect(toggle).toBeVisible({ timeout: 30000 });
        let faceReq = page.waitForRequest(r => r.url().includes('/rest/face/analyze') && r.method() === 'POST', { timeout: 30000 });
        await toggle.click();
        await expect(toggle).toHaveAttribute('aria-pressed', 'true');
        let state = async () => page.evaluate(() => {
            let v = document.querySelector('video#facecam');
            return v ? { paused: v.paused, readyState: v.readyState, w: v.videoWidth, h: v.videoHeight, hasStream: !!v.srcObject } : null;
        });
        let req = await faceReq.catch(async (e) => { console.log('[chat-bio-ff] video state: ' + JSON.stringify(await state())); throw e; });
        console.log('[chat-bio-ff] face request sent: ' + req.url() + ' | video ' + JSON.stringify(await state()));
        let resp = await req.response();
        console.log('[chat-bio-ff] face response HTTP ' + (resp && resp.status()));

        // Off then straight back on: the second start must reopen the device (no permission stream to reuse) and
        // still reach the face endpoint — the NotReadableError reopen path.
        await toggle.click();
        await expect(toggle).toHaveAttribute('aria-pressed', 'false');
        let faceReq2 = page.waitForRequest(r => r.url().includes('/rest/face/analyze') && r.method() === 'POST', { timeout: 30000 });
        await toggle.click();
        await expect(toggle).toHaveAttribute('aria-pressed', 'true');
        await faceReq2;
        console.log('[chat-bio-ff] face request sent again after off/on');
    } finally {
        let r = await api.post(REST + '/model/search', { data: { schema: 'io.query', type: 'olio.llm.chatRequest', cache: false,
            request: ['objectId'], fields: [{ name: 'name', comparator: 'like', value: 'BioChat-' + stamp + '%' }] } }).catch(() => null);
        let body = r && r.ok() ? await r.json() : null;
        for (let s of (body && body.results) || []) await deleteObject(api, 'olio.llm.chatRequest', s.objectId).catch(function () {});
        await api.dispose();
        await ffBrowser.close();
    }
});
