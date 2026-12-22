/**
 * @vitest-environment jsdom
 *
 * App Panel (#!/app) — the per-user panel that replaced the flyout's Explorer / Passkeys /
 * Access Requests / Breadcrumb Bar entries and the chat toolbar's LLM Debug button.
 * Mounted through the REAL Mithril router so card navigation is exercised, not just vnode shape.
 */
import { describe, it, expect, beforeEach, afterEach, vi } from 'vitest';
import m from 'mithril';
import { initFeatures, getMenuItems } from '../features.js';
import { page } from '../core/pageClient.js';
import '../components/breadcrumb.js'; // registers page.components.breadCrumb
import { appPanelView } from '../views/appPanel.js';
import { LLMDebugPanel } from '../chat/LLMDebugPanel.js';
import { asideMenu } from '../components/asideMenu.js';
import { topMenu } from '../components/topMenu.js';

const EMPTY_STATUS = { summarizations: [], llmRequests: [], bufferModeStreams: 0, activeLLMCallCount: 0, activeLLMCalls: [] };

let root = null;
let requestSpy = null;

async function settle() {
    for (let i = 0; i < 8; i++) {
        await new Promise(function (r) { setTimeout(r, 0); });
    }
}

/** Mithril's route resolution + redraw are async (and jsdom fires popstate late); poll instead of guessing ticks. */
async function waitFor(pred, label) {
    for (let i = 0; i < 100; i++) {
        if (pred()) return;
        await new Promise(function (r) { setTimeout(r, 10); });
    }
    throw new Error('timed out waiting for ' + label + '; route=' + m.route.get() + ' html=' + (root ? root.innerHTML.substring(0, 300) : '<no root>'));
}

// One shared routes object: Mithril's router keeps the last resolved component at module level, so a
// re-mount with a fresh routes object renders the old component first and then swaps it for the new
// identity on resolution — re-running oninit/onremove on everything inside.
const ROUTES = {
    "/app": { view: function () { return m(appPanelView); } },
    "/explorer": { view: function () { return m("div", { class: "marker" }, "EXPLORER-VIEW"); } },
    "/webauthn": { view: function () { return m("div", { class: "marker" }, "PASSKEYS-VIEW"); } },
    "/cardGame": { view: function () { return m("div", { class: "marker" }, "CARDGAME-VIEW"); } },
    "/topbar": { view: function () { return m(topMenu); } }
};

async function mountApp() {
    root = document.createElement('div');
    document.body.appendChild(root);
    m.route(root, "/app", ROUTES);
    await waitFor(function () { return m.route.get() === '/app' && !!root.querySelector('[data-toggle="breadcrumb"]'); }, 'App Panel to render');
    return root;
}

function stubStatus(payload) {
    requestSpy = vi.spyOn(m, 'request').mockImplementation(function (opts) {
        if (opts && /\/rest\/chat\/llm\/active$/.test(opts.url)) return Promise.resolve(payload);
        return Promise.resolve(null);
    });
}

describe('App Panel view', () => {

    beforeEach(() => {
        window.location.hash = '';
        document.body.innerHTML = '';
        stubStatus(EMPTY_STATUS);
    });

    afterEach(async () => {
        if (root) { m.mount(root, null); root = null; }
        await settle();
        if (requestSpy) { requestSpy.mockRestore(); requestSpy = null; }
        if (page.components.breadCrumb && !page.components.breadCrumb.isVisible()) page.components.breadCrumb.toggleBreadcrumb();
        document.body.innerHTML = '';
    });

    it('renders header, Explorer card and a card per enabled app-section feature', async () => {
        initFeatures(['core', 'webauthn', 'accessRequests']);
        await mountApp();
        expect(root.textContent).toContain('App Panel');
        expect(root.querySelector('[data-tool="/explorer"]')).not.toBeNull();
        let passkeys = root.querySelector('[data-tool="/webauthn"]');
        expect(passkeys).not.toBeNull();
        expect(passkeys.textContent).toContain('Passkeys');
        expect(passkeys.textContent).toContain('WebAuthn/FIDO2 passwordless authentication');
        let ar = root.querySelector('[data-tool="/accessRequests"]');
        expect(ar).not.toBeNull();
        expect(ar.textContent).toContain('Access Requests');
        expect(ar.textContent).toContain('Self-service access request and approval workflow');
    });

    it('omits cards for disabled features but always offers Explorer', async () => {
        initFeatures(['core']);
        await mountApp();
        expect(root.querySelector('[data-tool="/explorer"]')).not.toBeNull();
        expect(root.querySelector('[data-tool="/webauthn"]')).toBeNull();
        expect(root.querySelector('[data-tool="/accessRequests"]')).toBeNull();
        expect(getMenuItems('app')).toEqual([]);
    });

    it('lists Card Game and Games under a separate Games heading, not under Tools', async () => {
        initFeatures(['core', 'webauthn', 'cardGame', 'games']);
        await mountApp();
        let games = root.querySelector('[data-group="Games"]');
        expect(games).not.toBeNull();
        expect(games.querySelector('[data-tool="/cardGame"]')).not.toBeNull();
        expect(games.querySelector('[data-tool="/game"]')).not.toBeNull();
        let tools = root.querySelector('[data-group="Tools"]');
        expect(tools.querySelector('[data-tool="/webauthn"]')).not.toBeNull();
        expect(tools.querySelector('[data-tool="/cardGame"]')).toBeNull();
        root.querySelector('[data-tool="/cardGame"]').click();
        await waitFor(function () { return m.route.get() === '/cardGame' && /CARDGAME-VIEW/.test(root.textContent); }, 'route to /cardGame');
    });

    it('lists Chat, Picture Book, ChapBook and Magic 8 under Apps, and Tests under Developer only in dev mode', async () => {
        let savedDev = page.devMode;
        try {
            initFeatures(['core', 'chat', 'pictureBook', 'chapBook', 'biometrics', 'testHarness']);
            page.devMode = false;
            await mountApp();
            let apps = root.querySelector('[data-group="Apps"]');
            expect(apps).not.toBeNull();
            expect(apps.querySelector('[data-tool="/magic8"]').textContent).toContain('Magic 8');
            expect(apps.querySelector('[data-tool="/chat"]').textContent).toContain('Chat');
            expect(apps.querySelector('[data-tool="/picture-book"]').textContent).toContain('Picture Book');
            expect(apps.querySelector('[data-tool="/chap-book"]').textContent).toContain('ChapBook');
            expect(root.querySelector('[data-tool="/test"]')).toBeNull();
            expect(root.querySelector('[data-group="Developer"]')).toBeNull();
            m.mount(root, null); root = null;
            await settle();
            window.location.hash = '';
            page.devMode = true;
            await mountApp();
            let dev = root.querySelector('[data-group="Developer"]');
            expect(dev).not.toBeNull();
            expect(dev.querySelector('[data-tool="/test"]').textContent).toContain('Tests');
        } finally {
            page.devMode = savedDev;
        }
    });

    it('omits the Games heading when no game feature is enabled', async () => {
        initFeatures(['core', 'webauthn']);
        await mountApp();
        expect(root.querySelector('[data-group="Games"]')).toBeNull();
        expect(root.textContent).not.toContain('Games');
    });

    it('clicking a tool card routes to the tool', async () => {
        initFeatures(['core', 'webauthn']);
        await mountApp();
        root.querySelector('[data-tool="/webauthn"]').click();
        await waitFor(function () { return m.route.get() === '/webauthn' && /PASSKEYS-VIEW/.test(root.textContent); }, 'route to /webauthn');
        expect(m.route.get()).toBe('/webauthn');
        expect(root.textContent).toContain('PASSKEYS-VIEW');
    });

    it('the Breadcrumb Bar switch flips page.components.breadCrumb and its active state', async () => {
        initFeatures(['core']);
        await mountApp();
        let bc = page.components.breadCrumb;
        expect(bc.isVisible()).toBe(true);
        let toggle = root.querySelector('[data-toggle="breadcrumb"]');
        expect(toggle).not.toBeNull();
        expect(toggle.className).toContain('active');
        toggle.click();
        await waitFor(function () { return !/active/.test(root.querySelector('[data-toggle="breadcrumb"]').className); }, 'toggle to redraw inactive');
        expect(bc.isVisible()).toBe(false);
        root.querySelector('[data-toggle="breadcrumb"]').click();
        await waitFor(function () { return /active/.test(root.querySelector('[data-toggle="breadcrumb"]').className); }, 'toggle to redraw active');
        expect(bc.isVisible()).toBe(true);
    });

    it('LLM Debug polls /rest/chat/llm/active on mount and reports an idle server', async () => {
        initFeatures(['core']);
        await mountApp();
        await waitFor(function () { return /No active requests/.test(root.querySelector('[data-llm-debug]').textContent); }, 'idle status to render');
        let calls = requestSpy.mock.calls.filter(function (c) { return /\/rest\/chat\/llm\/active$/.test(c[0].url); });
        expect(calls.length).toBeGreaterThanOrEqual(1);
        expect(calls[0][0].method).toBe('GET');
    });

    it('LLM Debug renders the server payload: requests, stalled active calls, summarizations', async () => {
        requestSpy.mockRestore();
        stubStatus({
            summarizations: [{ objectId: 'obj-1234567890abcdef', sessionId: 'sess-1', phase: 'summarizing', current: 2, total: 5, elapsed: 12, cancelled: false }],
            llmRequests: [{ requestId: 'req-1234567890abcdef', model: 'qwen3:8b-jos-ctr', tokenCount: 42, serviceType: 'chat', stopped: false }],
            bufferModeStreams: 1,
            activeLLMCallCount: 2,
            activeLLMCalls: [
                { id: 'call-a', kind: 'chat', startMs: 1000, ageMs: 45000 },
                { id: 'call-b', kind: 'embed:note', startMs: 2000, ageMs: 800 }
            ]
        });
        initFeatures(['core']);
        await mountApp();
        await waitFor(function () { return /LLM Requests \(1\)/.test(root.querySelector('[data-llm-debug]').textContent); }, 'status payload to render');
        let dbg = root.querySelector('[data-llm-debug]');
        expect(dbg.textContent).toContain('LLM Requests (1)');
        expect(dbg.textContent).toContain('qwen3:8b-jos-ctr');
        expect(dbg.textContent).toContain('Active Calls (2)');
        expect(dbg.textContent).toContain('Buffer-mode streams: 1');
        expect(dbg.textContent).toContain('Summarizations (1)');
        expect(dbg.textContent).toContain('summarizing 2/5 (12s)');
        // Stalled (>30s) call is flagged red; the 800ms one is not.
        let ageCells = Array.from(dbg.querySelectorAll('td')).filter(function (td) { return /45\.0s|800ms/.test(td.textContent); });
        let stalled = ageCells.find(function (td) { return td.textContent === '45.0s'; });
        let fresh = ageCells.find(function (td) { return td.textContent === '800ms'; });
        expect(stalled.className).toContain('text-red-600');
        expect(fresh.className).not.toContain('text-red-600');
        expect(dbg.querySelector('button[title="Abort all"]')).not.toBeNull();
        expect(dbg.querySelector('button[title="Cancel"]')).not.toBeNull();
    });

    it('shows a "Last active chat" section above the server tables once a chat reported its session', async () => {
        initFeatures(['core']);
        await mountApp();
        expect(root.querySelector('[data-last-chat]'), 'no section before any chat was active').toBeNull();
        m.mount(root, null);
        root = null;
        await settle();

        requestSpy.mockRestore();
        stubStatus({
            summarizations: [{ objectId: 'doc-1', sessionId: 'cr-last', phase: 'map', current: 1, total: 2, elapsed: 3, cancelled: false }],
            llmRequests: [
                { requestId: 'sess-last', model: 'qwen3:8b', tokenCount: 9, serviceType: 'OLLAMA', stopped: false },
                { requestId: 'unrelated-req', model: 'other-model', tokenCount: 1, serviceType: 'OLLAMA', stopped: false }
            ],
            bufferModeStreams: 0, activeLLMCallCount: 0, activeLLMCalls: []
        });
        LLMDebugPanel.setLastChatSession({ sessionId: 'cr-last', requestId: 'sess-last', name: 'Last chat', model: 'qwen3:8b',
            rating: 'E', chatConfigName: 'Open Chat', onToggleThoughts: function () {} });
        try {
            window.location.hash = '';
            await mountApp();
            let last = root.querySelector('[data-last-chat]');
            expect(last).not.toBeNull();
            expect(last.textContent).toContain('Last active chat');
            expect(last.querySelector('[data-session-field="model"]').textContent).toContain('qwen3:8b');
            expect(last.querySelector('[data-session-field="chatConfig"]').textContent).toContain('Open Chat');
            // Section sits above the server-wide tables.
            let dbg = root.querySelector('[data-llm-debug]');
            expect(last.compareDocumentPosition(dbg) & Node.DOCUMENT_POSITION_FOLLOWING).toBeTruthy();
            await waitFor(function () { return /sess-last/.test(last.textContent) && /LLM Requests \(2\)/.test(dbg.textContent); }, 'session + server rows');
            expect(last.textContent).not.toContain('other-model');
            expect(dbg.textContent).toContain('other-model');
            // Snapshot carries no callbacks, so no chat-view toggles in the App Panel.
            expect(last.querySelector('[data-toggle="thoughts"]')).toBeNull();
            // One shared poller for both views.
            let calls = requestSpy.mock.calls.filter(function (c) { return /\/rest\/chat\/llm\/active$/.test(c[0].url); });
            expect(calls.length).toBe(1);
        } finally {
            LLMDebugPanel.setLastChatSession(null);
        }
    });

    // 2026-12-22: a page-index build's stream (unattributable: activeLLMCalls carry only a call id) showed in
    // Active Calls while the "Last active chat" section above it said "No server activity for this chat",
    // which read as "the server is idle". The per-chat line must say what it counts, and the server-wide
    // list must carry its own heading.
    it('does not report the server idle in the last-chat section while an unattributed call is active', async () => {
        requestSpy.mockRestore();
        stubStatus({
            summarizations: [], llmRequests: [], bufferModeStreams: 1, activeLLMCallCount: 1,
            activeLLMCalls: [{ id: 'stream-1', kind: 'chat', startMs: Date.now() - 50000, ageMs: 50000 }]
        });
        LLMDebugPanel.setLastChatSession({ sessionId: 'cr-idle', requestId: 'sess-idle', name: 'Idle chat', model: 'qwen3:8b' });
        try {
            window.location.hash = '';
            await mountApp();
            let last = root.querySelector('[data-last-chat]');
            let dbg = root.querySelector('[data-llm-debug]');
            await waitFor(function () { return /Active Calls \(1\)/.test(dbg.textContent); }, 'active call row');
            expect(dbg.textContent).toContain('stream-1');
            let idle = last.querySelector('[data-session-idle]');
            expect(idle).not.toBeNull();
            expect(idle.textContent).not.toMatch(/No server activity/);
            expect(idle.textContent).toContain('Active Calls');
            expect(last.textContent).toContain('Requests for this chat');
            let heading = root.querySelector('[data-server-activity]');
            expect(heading).not.toBeNull();
            expect(heading.textContent).toBe('All server activity');
            expect(heading.compareDocumentPosition(dbg) & Node.DOCUMENT_POSITION_FOLLOWING).toBeTruthy();
        } finally {
            LLMDebugPanel.setLastChatSession(null);
        }
    });

    it('LLM Debug ignores a fetch that resolves after the panel was unmounted', async () => {
        requestSpy.mockRestore();
        // Every status fetch stays pending until the test resolves it, so timing is under test control.
        let pending = [];
        requestSpy = vi.spyOn(m, 'request').mockImplementation(function (opts) {
            if (opts && /\/rest\/chat\/llm\/active$/.test(opts.url)) {
                return new Promise(function (r) { pending.push(r); });
            }
            return Promise.resolve(null);
        });
        initFeatures(['core']);
        await mountApp();
        expect(pending.length).toBe(1);
        expect(root.querySelector('[data-llm-debug]').textContent).toContain('Loading');
        m.mount(root, null);
        root = null;
        await settle();
        // The first response arrives after unmount, carrying rows that must never be shown later.
        pending[0]({ summarizations: [], llmRequests: [{ requestId: 'stale-req-0000000000', model: 'stale-model', tokenCount: 1, serviceType: 'chat', stopped: false }], bufferModeStreams: 0, activeLLMCallCount: 0, activeLLMCalls: [] });
        await settle();
        window.location.hash = '';
        await mountApp();
        expect(pending.length).toBe(2);
        let text = root.querySelector('[data-llm-debug]').textContent;
        expect(text).toContain('Loading');
        expect(text).not.toContain('stale-model');
        pending[1](EMPTY_STATUS);
        await waitFor(function () { return /No active requests/.test(root.querySelector('[data-llm-debug]').textContent); }, 'fresh idle status');
    });

    it('LLM Debug stops polling when the panel is unmounted', async () => {
        initFeatures(['core']);
        await mountApp();
        m.mount(root, null);
        root = null;
        await settle();
        let before = requestSpy.mock.calls.length;
        await new Promise(function (r) { setTimeout(r, 2300); });
        expect(requestSpy.mock.calls.length).toBe(before);
    }, 10000);
});

describe('Top bar after the games move', () => {

    beforeEach(() => {
        window.location.hash = '';
        document.body.innerHTML = '';
        stubStatus(EMPTY_STATUS);
    });

    afterEach(async () => {
        if (root) { m.mount(root, null); root = null; }
        await settle();
        if (requestSpy) { requestSpy.mockRestore(); requestSpy = null; }
        document.body.innerHTML = '';
    });

    async function mountTopBar() {
        root = document.createElement('div');
        document.body.appendChild(root);
        m.route(root, "/topbar", ROUTES);
        await waitFor(function () { return m.route.get() === '/topbar' && !!root.querySelector('[role="toolbar"]'); }, 'top bar to render');
    }

    it('has no feature buttons (Chat / Card Game / Games / Magic 8 / Tests) even with those features on (and dev mode)', async () => {
        let savedDev = page.devMode;
        try {
            page.devMode = true;
            initFeatures(['core', 'chat', 'cardGame', 'games', 'biometrics', 'testHarness']);
            await mountTopBar();
            let titles = Array.from(root.querySelectorAll('[role="toolbar"] button')).map(function (b) { return b.getAttribute('title'); });
            ['Chat', 'Card Game', 'Games', 'Magic 8', 'Tests'].forEach(function (t) { expect(titles).not.toContain(t); });
            expect(titles).toContain('App Panel');
            expect(titles).toContain('Home');
        } finally {
            page.devMode = savedDev;
        }
    });

    it('the App Panel button routes to #!/app', async () => {
        initFeatures(['core']);
        await mountTopBar();
        root.querySelector('[data-top="app"]').click();
        await waitFor(function () { return m.route.get() === '/app' && !!root.querySelector('[data-toggle="breadcrumb"]'); }, 'route to /app');
        expect(root.textContent).toContain('App Panel');
    });
});

describe('Flyout (asideMenu) after the App Panel move', () => {

    beforeEach(() => {
        document.body.innerHTML = '';
        initFeatures(['core', 'webauthn', 'accessRequests', 'pictureBook']);
    });

    afterEach(() => {
        document.body.innerHTML = '';
    });

    function renderAside() {
        let div = document.createElement('div');
        document.body.appendChild(div);
        m.render(div, asideMenu.view());
        return div;
    }

    function buttonLabels(div) {
        return Array.from(div.querySelectorAll('button')).map(function (b) { return b.textContent.replace(/\s+/g, ' ').trim(); });
    }

    it('offers "App Panel" and no longer lists Explorer, Passkeys, Access Requests or Breadcrumb Bar', () => {
        let div = renderAside();
        let labels = buttonLabels(div);
        expect(labels.some(function (l) { return /App Panel/.test(l); })).toBe(true);
        expect(labels.some(function (l) { return /Explorer/.test(l); })).toBe(false);
        expect(labels.some(function (l) { return /Passkeys/.test(l); })).toBe(false);
        expect(labels.some(function (l) { return /Access Requests/.test(l); })).toBe(false);
        expect(labels.some(function (l) { return /Breadcrumb Bar/.test(l); })).toBe(false);
        expect(div.textContent).not.toContain('Display');
        expect(div.textContent).not.toContain('Browse');
    });

    it('no longer lists Picture Book / ChapBook (now App Panel apps) but keeps the System actions', () => {
        initFeatures(['core', 'webauthn', 'accessRequests', 'pictureBook', 'chapBook']);
        let div = renderAside();
        let labels = buttonLabels(div);
        expect(labels.some(function (l) { return /Picture Book/.test(l); })).toBe(false);
        expect(labels.some(function (l) { return /ChapBook/.test(l); })).toBe(false);
        expect(labels.some(function (l) { return /Clear Cache/.test(l); })).toBe(true);
        expect(labels.some(function (l) { return /Cleanup/.test(l); })).toBe(true);
    });
});
