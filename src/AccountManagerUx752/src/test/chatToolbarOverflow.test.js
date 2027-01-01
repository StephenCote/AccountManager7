/**
 * @vitest-environment jsdom
 *
 * Chat layout (chatbox-style, 2026-12-23): the header keeps title / bg-activity / the Conversation panel
 * toggle / a session menu (components/contextMenu.js) holding Edit messages, Export, LLM Debug, Fullscreen,
 * Clear history and Delete session. Gossip / Scenes / Emoji moved to the composer's tool row. Settings,
 * Context, Memories, Characters (portraits + character/outfit links) and LLM Debug are tabs of the right-hand
 * conversation panel. Clear history asks first (components/dialogCore.js Dialog.confirm).
 *
 * Real Mithril renders into jsdom; only the network (m.request, am7client.getFull) is stubbed.
 */
import { describe, it, expect, beforeEach, afterEach, vi } from 'vitest';
import m from 'mithril';
import { am7client } from '../core/am7client.js';
import { Dialog } from '../components/dialogCore.js';
import { contextMenu, contextMenuComponent } from '../components/contextMenu.js';
import { ContextPanel } from '../chat/ContextPanel.js';
import { MemoryPanel } from '../chat/MemoryPanel.js';
import { LLMDebugPanel } from '../chat/LLMDebugPanel.js';
import { WorkflowSessionPanel } from '../chat/WorkflowSessionPanel.js';
import { isEnabled } from '../features.js';
import { pickSession, renderToolbar, renderSidePanel, renderInput, sessionDebugInfo, chatOverflowItems } from '../features/chat.js';

const HISTORY = { messages: [{ role: 'user', content: 'hello' }, { role: 'assistant', content: 'hi there' }] };
const CONTEXT = {
    chatConfig: { name: 'Test CC', objectId: 'cc-1' },
    summarizing: true,
    contextRefs: [
        { objectId: 'doc-1', name: 'Doc One', refSchema: 'data.data', summarizing: true, summaryPhase: 'map', summaryCurrent: 1, summaryTotal: 3 },
        { objectId: 'doc-2', name: 'Doc Two', refSchema: 'data.data', summarizing: false }
    ]
};
const ACTIVE = {
    llmRequests: [
        { requestId: 'sess-1', model: 'qwen3:8b', tokenCount: 42, serviceType: 'OLLAMA', stopped: false },
        { requestId: 'someone-else', model: 'other-model', tokenCount: 7, serviceType: 'OLLAMA', stopped: false }
    ],
    summarizations: [
        { sessionId: 'cr-1', objectId: 'doc-1', phase: 'map', current: 1, total: 3, elapsed: 4, cancelled: false },
        { sessionId: 'cr-OTHER', objectId: 'doc-9', phase: 'reduce', current: 2, total: 2, elapsed: 9, cancelled: false }
    ],
    bufferModeStreams: 0, activeLLMCalls: [], activeLLMCallCount: 0
};

let root = null;
let requests = [];
let requestSpy = null;
let getFullSpy = null;
/// gossip.enabled of the stubbed GET /rest/chat/workflow/session/{oid} (the workflow's memory.gossip step; the Gossip tool
/// shows only when it is on).
let gossipOn = false;
const GOSSIP = [{ objectId: 'mem-g1', content: 'Sys Char told Other Char about the stolen map.', summary: 'Stolen map told to Other Char' }];

async function settle() {
    for (let i = 0; i < 12; i++) await new Promise(function (r) { setTimeout(r, 0); });
}

async function waitFor(pred, label) {
    for (let i = 0; i < 200; i++) {
        if (pred()) return;
        await new Promise(function (r) { setTimeout(r, 5); });
    }
    throw new Error('timed out waiting for ' + label + '; html=' + (root ? root.innerHTML.substring(0, 400) : ''));
}

function stubNetwork() {
    requests = [];
    requestSpy = vi.spyOn(m, 'request').mockImplementation(function (opts) {
        requests.push(opts);
        let url = (opts && opts.url) || '';
        if (/\/rest\/chat\/history$/.test(url)) return Promise.resolve(JSON.parse(JSON.stringify(HISTORY)));
        if (/\/rest\/chat\/context\//.test(url)) return Promise.resolve(JSON.parse(JSON.stringify(CONTEXT)));
        if (/\/rest\/chat\/llm\/active$/.test(url)) return Promise.resolve(JSON.parse(JSON.stringify(ACTIVE)));
        if (/\/rest\/chat\/clear$/.test(url)) return Promise.resolve({});
        if (/\/rest\/chat\/workflow\/session\/cr-1$/.test(url)) return Promise.resolve({ resolved: { objectId: 'wf-1', name: 'standard' }, source: 'library', gossip: { enabled: gossipOn, threshold: 0.72, maxSuggestions: 3 } });
        if (/\/rest\/memory\/gossip$/.test(url)) return Promise.resolve(JSON.parse(JSON.stringify(GOSSIP)));
        if (/\/rest\/memory\//.test(url)) return Promise.resolve([]);
        return Promise.resolve(null);
    });
    getFullSpy = vi.spyOn(am7client, 'getFull').mockImplementation(async function (type, oid) {
        if (type === 'olio.llm.chatConfig') {
            return { schema: type, objectId: oid, name: 'Test CC', model: 'qwen3:8b', rating: 'e',
                systemCharacter: { objectId: 'sys-1' }, userCharacter: { objectId: 'usr-1' } };
        }
        if (type === 'olio.charPerson') return { schema: type, objectId: oid, name: oid === 'sys-1' ? 'Sys Char' : 'User Char' };
        return null;
    });
}

async function selectTestSession() {
    pickSession({
        schema: 'olio.llm.chatRequest', objectId: 'cr-1', name: 'Overflow test chat',
        chatConfig: { schema: 'olio.llm.chatConfig', objectId: 'cc-1', name: 'Test CC' },
        promptTemplate: { schema: 'olio.llm.promptTemplate', objectId: 'pt-1', name: 'Test PT' },
        session: { id: 5, objectId: 'sess-1' }, sessionType: 'olio.llm.openai.openaiRequest'
    });
    await waitFor(function () { return chatOverflowItems().some(function (i) { return i.label === 'Export chat'; }); }, 'history + chatConfig to load');
}

/** Header + conversation panel + composer + the global context menu + the dialog stack, as the app layout renders them. */
function mountToolbar() {
    root = document.createElement('div');
    document.body.appendChild(root);
    m.mount(root, { view: function () { return [renderToolbar(), renderSidePanel(sessionDebugInfo()), renderInput(), m(contextMenuComponent), Dialog.loadDialogs()]; } });
}

function panel() { return root.querySelector('[data-testid="chat-side-panel"]'); }

async function closePanelIfOpen() {
    let close = root && root.querySelector('[data-testid="chat-side-panel"] button[title="Close panel"]');
    if (close) { close.click(); m.redraw.sync(); }
}

function titles(sel) {
    return Array.from(root.querySelectorAll(sel)).map(function (b) { return b.getAttribute('title'); });
}

async function openOverflow() {
    root.querySelector('button[title="More chat actions"]').click();
    m.redraw.sync();
    await waitFor(function () { return !!root.querySelector('.context-menu'); }, 'overflow menu');
}

describe('chat toolbar overflow', () => {
    beforeEach(() => {
        document.body.innerHTML = '';
        Dialog._reset();
        gossipOn = false;
        stubNetwork();
    });

    afterEach(async () => {
        if (contextMenu.items().length) contextMenu.dismiss();
        await closePanelIfOpen();
        if (root) { m.mount(root, null); root = null; }
        await settle();
        ContextPanel.clear();
        MemoryPanel.clear();
        Dialog._reset();
        requestSpy.mockRestore();
        getFullSpy.mockRestore();
        document.body.innerHTML = '';
    });

    it('header has the panel toggle + session menu; Scenes / Emoji sit in the composer tool row', async () => {
        await selectTestSession();
        mountToolbar();
        let header = titles('[data-chat-toolbar="actions"] button');
        expect(header).toEqual(['Conversation panel', 'More chat actions']);

        let composer = titles('form button');
        // Gossip is off in this session's workflow, so its tool is absent (see the gossip test below).
        WorkflowSessionPanel.reload();
        await settle();
        m.redraw.sync();
        expect(root.querySelector('[data-testid="chat-gossip"]')).toBeNull();
        expect(composer).toContain('Scene Gallery');
        // Emoji ships with the optional media feature (off in this environment unless enabled).
        expect(composer.includes('Emoji picker (click an emoji to copy it)')).toBe(isEnabled('media'));
        expect(composer).toContain('Send');
        expect(composer).toContain('Conversation settings');
        expect(root.querySelector('[data-testid="chat-model-chip"]').textContent).toContain('qwen3:8b');
        expect(root.querySelector('form textarea[name="chatmessage"]')).not.toBeNull();

        await openOverflow();
        let menuTitles = titles('.context-menu [role="menuitem"]');
        expect(menuTitles).toEqual(['Edit messages', 'Export chat', 'Show the LLM debug panel for this chat', 'Fullscreen', 'Clear history', 'Delete session']);
        let labels = Array.from(root.querySelectorAll('.context-menu [role="menuitem"]')).map(function (b) { return b.querySelector('span:not([aria-hidden])').textContent.trim(); });
        expect(labels).toEqual(['Edit messages', 'Export chat', 'LLM Debug', 'Fullscreen', 'Clear history', 'Delete session']);
        contextMenu.dismiss();
    });

    it('Gossip (workflow gossip.enabled only) asks for the system character\'s OTHER conversations and inserts a context block', async () => {
        gossipOn = true;
        await selectTestSession();
        WorkflowSessionPanel.reload();
        mountToolbar();
        await waitFor(function () { m.redraw.sync(); return !!root.querySelector('[data-testid="chat-gossip"]'); }, 'gossip tool');
        root.querySelector('[data-testid="chat-gossip"]').click();
        m.redraw.sync();
        await waitFor(function () { m.redraw.sync(); return !!root.querySelector('[data-testid="gossip-item"]'); }, 'gossip item');
        let call = requests.find(function (r) { return /\/rest\/memory\/gossip$/.test(r.url); });
        expect(call.body.personId).toBe('sys-1');
        expect(call.body.excludePairPersonId, 'this pair\'s own memories are excluded (they are in the Memories panel)').toBe('usr-1');
        expect(call.body.limit, "maxSuggestions of the workflow memory.gossip step").toBe(3);
        expect(call.body.threshold, "threshold of the workflow memory.gossip step").toBe(0.72);
        let input = root.querySelector('form textarea[name="chatmessage"]');
        input.value = 'Tell me more';
        root.querySelector('[data-testid="gossip-item"]').click();
        let sent = input.value;
        m.redraw.sync();
        expect(sent).toBe('Tell me more\n<mcp:context uri="am7://memory/mem-g1" type="urn:am7:memory:gossip">\nStolen map told to Other Char\n</mcp:context>');
        expect(root.querySelector('[data-testid="gossip-item"]'), 'the flyout closes after a pick').toBeNull();
        expect(root.querySelector('form textarea[name="chatmessage"]').value, 'the text survives the redraw').toBe(sent);
    });

    it('Edit messages shows the edit bar above the composer; Cancel leaves edit mode without saving', async () => {
        await selectTestSession();
        mountToolbar();
        expect(root.querySelector('[data-testid="chat-edit-bar"]')).toBeNull();
        await openOverflow();
        root.querySelector('.context-menu [title="Edit messages"]').click();
        m.redraw.sync();
        let bar = root.querySelector('[data-testid="chat-edit-bar"]');
        expect(bar).not.toBeNull();
        expect(bar.querySelector('button[title="Save edits"]')).not.toBeNull();
        // the session menu now offers Save in place of Edit
        expect(chatOverflowItems()[0].label).toBe('Save edits');
        let before = requests.length;
        bar.querySelector('button[title="Cancel edits"]').click();
        m.redraw.sync();
        expect(root.querySelector('[data-testid="chat-edit-bar"]')).toBeNull();
        expect(chatOverflowItems()[0].label).toBe('Edit messages');
        expect(requests.length, 'Cancel must not touch the server').toBe(before);
    });

    it('conversation panel: toggle opens Settings; Characters tab carries the character links; model chip opens Settings', async () => {
        await selectTestSession();
        mountToolbar();
        expect(panel()).toBeNull();
        root.querySelector('button[title="Conversation panel"]').click();
        m.redraw.sync();
        expect(panel()).not.toBeNull();
        let settings = panel().querySelector('[data-testid="chat-panel-settings"]');
        expect(settings).not.toBeNull();
        expect(settings.querySelector('[data-config-row="chatConfig"]').textContent).toContain('Test CC');
        expect(settings.querySelector('[data-config-row="promptTemplate"]').textContent).toContain('Test PT');
        expect(settings.querySelector('[data-settings-field="model"]').textContent).toContain('qwen3:8b');
        expect(settings.querySelector('[data-settings-field="rating"]').textContent).toContain('E');
        expect(titles('[data-testid="chat-side-panel"] [role="tab"]')).toEqual(['Settings', 'Context', 'Memories', 'Characters', 'LLM Debug']);

        panel().querySelector('[data-testid="chat-panel-tab-characters"]').click();
        m.redraw.sync();
        let sysLink = panel().querySelector('[data-testid="chat-char-link-system"]');
        expect(sysLink.getAttribute('href')).toContain('#!/view/olio.charPerson/sys-1');
        expect(panel().querySelector('[data-testid="chat-char-link-user"]').getAttribute('href')).toContain('#!/view/olio.charPerson/usr-1');

        panel().querySelector('[data-testid="chat-panel-tab-memories"]').click();
        m.redraw.sync();
        expect(MemoryPanel.isExpanded(), 'memories tab opens the memory list expanded').toBe(true);

        panel().querySelector('[data-testid="chat-panel-tab-context"]').click();
        m.redraw.sync();
        expect(panel().textContent).toContain('Context');

        panel().querySelector('button[title="Close panel"]').click();
        m.redraw.sync();
        expect(panel()).toBeNull();

        root.querySelector('[data-testid="chat-model-chip"]').click();
        m.redraw.sync();
        expect(panel().querySelector('[data-testid="chat-panel-settings"]')).not.toBeNull();
        root.querySelector('[data-testid="chat-model-chip"]').click();
        m.redraw.sync();
        expect(panel(), 'chip toggles the Settings tab closed again').toBeNull();
    });

    it('Clear history does not clear when the confirm is declined, and clears when accepted', async () => {
        await selectTestSession();
        mountToolbar();

        await openOverflow();
        root.querySelector('.context-menu [title="Clear history"]').click();
        await waitFor(function () { return !!root.querySelector('.am7-dialog-btn'); }, 'confirm dialog');
        expect(root.textContent).toContain('Clear all messages in');
        let cancel = Array.from(root.querySelectorAll('.am7-dialog-btn')).find(function (b) { return /Cancel$/.test(b.textContent.trim()); });
        cancel.click();
        await settle();
        expect(requests.some(function (r) { return /\/rest\/chat\/clear$/.test(r.url); }), 'declined confirm must not POST /rest/chat/clear').toBe(false);
        expect(chatOverflowItems().some(function (i) { return i.label === 'Export chat'; }), 'messages still present after decline').toBe(true);

        await openOverflow();
        root.querySelector('.context-menu [title="Clear history"]').click();
        await waitFor(function () { return !!root.querySelector('.am7-dialog-btn-destructive'); }, 'confirm dialog (2)');
        root.querySelector('.am7-dialog-btn-destructive').click();
        await waitFor(function () { return requests.some(function (r) { return /\/rest\/chat\/clear$/.test(r.url); }); }, 'POST /rest/chat/clear');
        let clearReq = requests.find(function (r) { return /\/rest\/chat\/clear$/.test(r.url); });
        expect(clearReq.method).toBe('POST');
        expect(clearReq.body.objectId).toBe('cr-1');
        expect(chatOverflowItems().some(function (i) { return i.label === 'Export chat'; }), 'history cleared after accept').toBe(false);
    });

    it('the LLM Debug item opens the panel\'s debug tab with this chat\'s model, configs and session-filtered server rows', async () => {
        await selectTestSession();
        mountToolbar();
        expect(root.querySelector('[data-testid="chat-llm-debug-drawer"]')).toBeNull();

        await openOverflow();
        root.querySelector('.context-menu [data-testid="chat-llm-debug"]').click();
        m.redraw.sync();
        let drawer = root.querySelector('[data-testid="chat-llm-debug-drawer"]');
        expect(drawer).not.toBeNull();
        await waitFor(function () { return /qwen3:8b/.test((drawer.querySelector('tbody') || { textContent: '' }).textContent); }, 'server rows');

        expect(drawer.querySelector('[data-session-field="model"]').textContent).toContain('qwen3:8b');
        expect(drawer.querySelector('[data-session-field="rating"]').textContent).toContain('E');
        expect(drawer.querySelector('[data-session-field="chatConfig"]').textContent).toContain('Test CC');
        expect(drawer.querySelector('[data-session-field="prompt"]').textContent).toContain('Test PT');
        let tables = drawer.textContent;
        expect(tables).toContain('sess-1');
        expect(tables).not.toContain('other-model');
        expect(tables).not.toContain('doc-9');
        // relocated summarization controls (from ContextPanel)
        expect(drawer.querySelector('[data-summary-ref="doc-1"]').textContent).toContain('summarizing 1/3');
        expect(drawer.querySelector('[data-summary-ref="doc-1"] button[title="Stop summarization"]')).not.toBeNull();
        expect(drawer.querySelector('[data-summary-ref="doc-2"] button[title="Re-summarize"]')).not.toBeNull();
        // relocated memory force-extract (from MemoryPanel)
        expect(drawer.querySelector('button[title="Extract memories from conversation"]')).not.toBeNull();

        // thoughts toggle moved here; flipping it changes the session info the chat renders with
        expect(sessionDebugInfo().hideThoughts).toBe(true);
        drawer.querySelector('button[title="Show thoughts"]').click();
        m.redraw.sync();
        expect(sessionDebugInfo().hideThoughts).toBe(false);
        expect(root.querySelector('button[title="Hide thoughts"]')).not.toBeNull();
        root.querySelector('button[title="Hide thoughts"]').click();
        m.redraw.sync();
        expect(sessionDebugInfo().hideThoughts).toBe(true);

        // Stop summarization posts the cancel for that object only
        drawer.querySelector('[data-summary-ref="doc-1"] button[title="Stop summarization"]').click();
        await settle();
        let cancel = requests.find(function (r) { return /\/rest\/chat\/summarize\/cancel$/.test(r.url); });
        expect(cancel.body).toEqual({ sessionId: 'cr-1', objectId: 'doc-1' });

        // MCP toggle wires the previously hard-wired debugMode=false
        expect(sessionDebugInfo().showMcp).toBe(false);
        root.querySelector('button[title="Show MCP context in chat"]').click();
        m.redraw.sync();
        expect(sessionDebugInfo().showMcp).toBe(true);
        root.querySelector('button[title="Hide MCP context in chat"]').click();

        // close the panel again
        root.querySelector('button[title="Close panel"]').click();
        m.redraw.sync();
        expect(root.querySelector('[data-testid="chat-llm-debug-drawer"]')).toBeNull();
    });

    it('the chat reports the active session to the App Panel setter as a callback-free snapshot', async () => {
        await selectTestSession();
        LLMDebugPanel.setLastChatSession(sessionDebugInfo());
        let last = LLMDebugPanel.getLastChatSession();
        expect(last.sessionId).toBe('cr-1');
        expect(last.model).toBe('qwen3:8b');
        expect(Object.values(last).some(function (v) { return typeof v === 'function'; })).toBe(false);
        LLMDebugPanel.setLastChatSession(null);
        expect(LLMDebugPanel.getLastChatSession()).toBeNull();
    });
});

describe('LLMDebugPanel.SessionView', () => {
    beforeEach(() => { document.body.innerHTML = ''; stubNetwork(); });
    afterEach(async () => {
        if (root) { m.mount(root, null); root = null; }
        await settle();
        requestSpy.mockRestore();
        getFullSpy.mockRestore();
    });

    it('renders model info and only this session\'s server rows; no controls without callbacks', async () => {
        root = document.createElement('div');
        document.body.appendChild(root);
        m.mount(root, { view: function () {
            return m(LLMDebugPanel.SessionView, { info: { sessionId: 'cr-1', requestId: 'sess-1', name: 'Snap', model: 'qwen3:8b', contextType: 'olio.charPerson' } });
        } });
        await waitFor(function () { return /qwen3:8b/.test((root.querySelector('tbody') || { textContent: '' }).textContent); }, 'session rows');
        expect(requests.some(function (r) { return /\/rest\/chat\/llm\/active$/.test(r.url); })).toBe(true);
        let text = root.textContent;
        expect(root.querySelector('[data-session-field="contextType"]').textContent).toContain('olio.charPerson');
        expect(text).toContain('sess-1');
        expect(text).toContain('map 1/3');
        expect(text).not.toContain('someone-else');
        expect(text).not.toContain('cr-OTHER');
        expect(root.querySelector('[data-toggle]')).toBeNull();
        expect(root.querySelector('button[title="Extract memories from conversation"]')).toBeNull();
    });
});
