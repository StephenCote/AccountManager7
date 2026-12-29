/**
 * @vitest-environment jsdom
 *
 * Top-menu quick chat (chat/quickChat.js + features/chat.js executeQuickChat): what gets attached from the
 * current page, and that the chat view creates an Open Chat session with the memoryChat template (openChat when the
 * library has no memoryChat), collapses the sessions sidebar, attaches to THAT session, selects it and sends the
 * text as the first message. Only the network (m.request, am7client.getFull, ConversationManager.refresh,
 * LLMConnector.streamChat) is stubbed.
 */
import { describe, it, expect, beforeEach, afterEach, vi } from 'vitest';
import m from 'mithril';
import { am7client } from '../core/am7client.js';
import { page } from '../core/pageClient.js';
import { quickChat } from '../chat/quickChat.js';
import { ConversationManager } from '../chat/ConversationManager.js';
import { LLMConnector } from '../chat/LLMConnector.js';
import { ContextPanel } from '../chat/ContextPanel.js';
import { executeQuickChat, quickChatName, renderInput, _setFirstMessagePollMs, _sessionsOpen } from '../features/chat.js';

let requests = [];
/// When true the library has no memoryChat template (GET returns null), to exercise the openChat fallback.
let noMemoryChat = false;
/// What GET /rest/chat/context/{id} reports; tests flip it to simulate a summary finishing.
let contextReply = {};
let spies = [];

function route(path, params) {
    spies.push(vi.spyOn(m.route, 'get').mockReturnValue(path));
    spies.push(vi.spyOn(m.route, 'param').mockImplementation(function (k) { return params[k]; }));
}

async function waitFor(pred, label) {
    for (let i = 0; i < 200; i++) {
        if (pred()) return;
        await new Promise(function (r) { setTimeout(r, 5); });
    }
    throw new Error('timed out waiting for ' + label);
}

describe('quickChat.currentAttachments', () => {
    afterEach(() => { spies.forEach(function (s) { s.mockRestore(); }); spies = []; delete page.components.listView; });

    it('object view of a supported model attaches that object (with its name when the page has it)', () => {
        route('/view/data.note/n-1', { type: 'data.note', objectId: 'n-1' });
        let prev = page.objectPage;
        page.objectPage = { getEntity: function () { return { objectId: 'n-1', name: 'My Note' }; } };
        try {
            let a = quickChat.currentAttachments();
            expect(a).toEqual([{ schema: 'data.note', objectId: 'n-1', name: 'My Note', attachType: 'context' }]);
            expect(quickChat.describeAttachments(a)).toBe('"My Note"');
        } finally { page.objectPage = prev; }
    });

    it('object view of an unsupported model (character, chat config) attaches nothing', () => {
        route('/view/olio.charPerson/c-1', { type: 'olio.charPerson', objectId: 'c-1' });
        expect(quickChat.currentAttachments()).toEqual([]);
        spies.forEach(function (s) { s.mockRestore(); }); spies = [];
        route('/view/olio.llm.chatConfig/cc-1', { type: 'olio.llm.chatConfig', objectId: 'cc-1' });
        expect(quickChat.currentAttachments()).toEqual([]);
    });

    it('list view attaches the checked rows of a supported type (rows without schema take the route type)', () => {
        route('/list/data.data/g-1', { type: 'data.data', objectId: 'g-1' });
        page.components.listView = {
            isPickerMode: function () { return false; },
            getSelected: function () { return [{ objectId: 'd-1', name: 'One' }, { objectId: 'd-2', name: 'Two', schema: 'data.data' }]; }
        };
        let a = quickChat.currentAttachments();
        expect(a.map(function (x) { return x.objectId; })).toEqual(['d-1', 'd-2']);
        expect(a.every(function (x) { return x.schema === 'data.data' && x.attachType === 'context'; })).toBe(true);
        expect(quickChat.describeAttachments(a)).toBe('2 selected items');
    });

    it('tags attach as tag; nothing checked or picker mode attaches nothing', () => {
        route('/list/data.tag/g-2', { type: 'data.tag', objectId: 'g-2' });
        page.components.listView = { isPickerMode: function () { return false; }, getSelected: function () { return [{ objectId: 't-1' }]; } };
        expect(quickChat.currentAttachments()).toEqual([{ schema: 'data.tag', objectId: 't-1', name: null, attachType: 'tag' }]);
        page.components.listView = { isPickerMode: function () { return true; }, getSelected: function () { return [{ objectId: 't-1' }]; } };
        expect(quickChat.currentAttachments()).toEqual([]);
        page.components.listView = { isPickerMode: function () { return false; }, getSelected: function () { return []; } };
        expect(quickChat.currentAttachments()).toEqual([]);
    });

    it('start() queues once and take() hands it over exactly once', () => {
        route('/chat', {});
        expect(quickChat.start('   ')).toBe(false);
        expect(quickChat.peek()).toBeNull();
        expect(quickChat.start('hello', [{ objectId: 'x' }])).toBe(true);
        expect(quickChat.take()).toEqual({ text: 'hello', attachments: [{ objectId: 'x' }] });
        expect(quickChat.take()).toBeNull();
    });
});

describe('executeQuickChat', () => {
    let streamSpy;
    let root = null;
    beforeEach(() => {
        requests = [];
        contextReply = {};
        _setFirstMessagePollMs(20);
        spies.push(vi.spyOn(m, 'request').mockImplementation(function (opts) {
            requests.push(opts);
            let url = (opts && opts.url) || '';
            if (/\/rest\/chat\/library\/chat\/Open%20Chat$/.test(url)) return Promise.resolve({ schema: 'olio.llm.chatConfig', objectId: 'cc-open', name: 'Open Chat' });
            if (/\/rest\/chat\/library\/template\/memoryChat$/.test(url)) return Promise.resolve(noMemoryChat ? null : { schema: 'olio.llm.promptTemplate', objectId: 'pt-memory', name: 'memoryChat' });
            if (/\/rest\/chat\/library\/template\/openChat$/.test(url)) return Promise.resolve({ schema: 'olio.llm.promptTemplate', objectId: 'pt-open', name: 'openChat' });
            if (/\/rest\/chat\/new$/.test(url)) return Promise.resolve({ schema: 'olio.llm.chatRequest', objectId: 'cr-new', name: opts.body.name, chatConfig: { objectId: 'cc-open' } });
            if (/\/rest\/chat\/context\/attach$/.test(url)) return Promise.resolve({ attached: true });
            if (/\/rest\/chat\/summarize\/cancel$/.test(url)) { contextReply = { summarizing: false, contextRefs: [] }; return Promise.resolve({ cancelled: 1 }); }
            if (/\/rest\/chat\/history$/.test(url)) return Promise.resolve({ messages: [] });
            if (/\/rest\/chat\/context\//.test(url)) return Promise.resolve(JSON.parse(JSON.stringify(contextReply)));
            return Promise.resolve(null);
        }));
        spies.push(vi.spyOn(am7client, 'getFull').mockResolvedValue({ schema: 'olio.llm.chatConfig', objectId: 'cc-open', name: 'Open Chat' }));
        spies.push(vi.spyOn(ConversationManager, 'refresh').mockResolvedValue(undefined));
        streamSpy = vi.spyOn(LLMConnector, 'streamChat').mockImplementation(function () {});
        spies.push(streamSpy);
    });
    afterEach(async () => {
        if (root) { m.mount(root, null); root.remove(); root = null; }
        await new Promise(function (r) { setTimeout(r, 60); });
        spies.forEach(function (s) { s.mockRestore(); }); spies = [];
        ContextPanel.clear();
    });

    it('uses the openChat template when the library has no memoryChat', async () => {
        noMemoryChat = true;
        try {
            ConversationManager.onSelect(function (obj) { return import('../features/chat.js').then(function (mod) { mod.pickSession(obj); }); });
            await executeQuickChat({ text: 'Fallback please', attachments: [] });
            let create = requests.find(function (r) { return /\/rest\/chat\/new$/.test(r.url); });
            expect(create.body.promptTemplate).toEqual({ objectId: 'pt-open' });
        } finally {
            noMemoryChat = false;
        }
    });

    it('creates an Open Chat + memoryChat session, collapses the sessions sidebar, attaches to the new session id, and sends the text first', async () => {
        _sessionsOpen(true);
        expect(_sessionsOpen()).toBe(true);
        let picked = [];
        ConversationManager.onSelect(function (obj) { picked.push(obj); return import('../features/chat.js').then(function (mod) { mod.pickSession(obj); }); });
        let req = await executeQuickChat({ text: 'Summarize these for me', attachments: [
            { schema: 'data.note', objectId: 'n-1', attachType: 'context' },
            { schema: 'data.tag', objectId: 't-1', attachType: 'tag' }
        ] });
        expect(req.objectId).toBe('cr-new');

        let create = requests.find(function (r) { return /\/rest\/chat\/new$/.test(r.url); });
        expect(create.method).toBe('POST');
        expect(create.body.chatConfig).toEqual({ objectId: 'cc-open' });
        expect(create.body.promptTemplate).toEqual({ objectId: 'pt-memory' });
        expect(create.body.promptConfig).toBeUndefined();
        expect(_sessionsOpen()).toBe(false);
        expect(create.body.name.startsWith('Summarize these for me ')).toBe(true);

        let attaches = requests.filter(function (r) { return /\/rest\/chat\/context\/attach$/.test(r.url); }).map(function (r) { return r.body; });
        expect(attaches).toEqual([
            { sessionId: 'cr-new', attachType: 'context', objectId: 'n-1', objectType: 'data.note' },
            { sessionId: 'cr-new', attachType: 'tag', objectId: 't-1' }
        ]);

        expect(picked.map(function (p) { return p.objectId; })).toEqual(['cr-new']);
        await waitFor(function () { return streamSpy.mock.calls.length > 0; }, 'first message to be sent');
        expect(streamSpy.mock.calls[0][1]).toBe('Summarize these for me');
        expect(streamSpy.mock.calls.length).toBe(1);
    });

    function mountComposer() {
        root = document.createElement('div');
        document.body.appendChild(root);
        m.mount(root, { view: function () { return renderInput(); } });
    }
    function selectAndPick() {
        ConversationManager.onSelect(function (obj) { return import('../features/chat.js').then(function (mod) { mod.pickSession(obj); }); });
    }
    const SUMMARIZING = { summarizing: true, contextRefs: [{ objectId: 'd-1', name: 'Big Story', summarizing: true, summaryCurrent: 3, summaryTotal: 21 }] };

    it('with attachments, holds the first message while the context is summarizing, then sends it', async () => {
        contextReply = SUMMARIZING;
        selectAndPick();
        mountComposer();
        await executeQuickChat({ text: 'What is this story about?', attachments: [{ schema: 'data.data', objectId: 'd-1', attachType: 'context' }] });
        await waitFor(function () { m.redraw.sync(); return !!root.querySelector('[data-testid="chat-first-message-bar"]'); }, 'hold bar');
        await waitFor(function () { m.redraw.sync(); return /Summarizing Big Story 3\/21/.test(root.textContent); }, 'progress text');
        expect(root.querySelector('textarea[name="chatmessage"]').disabled, 'composer is locked while waiting').toBe(true);
        // several polls while summarizing: nothing sent
        await new Promise(function (r) { setTimeout(r, 120); });
        expect(streamSpy).not.toHaveBeenCalled();
        let polls = requests.filter(function (r) { return r.method === 'GET' && /\/rest\/chat\/context\/cr-new$/.test(r.url); }).length;
        expect(polls, 'kept polling the new session\'s context').toBeGreaterThan(2);

        contextReply = { summarizing: false, contextRefs: [{ objectId: 'd-1', name: 'Big Story', summarizing: false }] };
        await waitFor(function () { return streamSpy.mock.calls.length > 0; }, 'send after summary finished');
        expect(streamSpy.mock.calls[0][1]).toBe('What is this story about?');
        m.redraw.sync();
        expect(root.querySelector('[data-testid="chat-first-message-bar"]')).toBeNull();
        await new Promise(function (r) { setTimeout(r, 80); });
        expect(streamSpy.mock.calls.length, 'sent exactly once').toBe(1);
    });

    it('"Send now" sends the held message immediately and stops waiting', async () => {
        contextReply = SUMMARIZING;
        selectAndPick();
        mountComposer();
        await executeQuickChat({ text: 'Skip the wait', attachments: [{ schema: 'data.note', objectId: 'n-1', attachType: 'context' }] });
        await waitFor(function () { m.redraw.sync(); return !!root.querySelector('[data-testid="chat-first-message-send-now"]'); }, 'send now button');
        root.querySelector('[data-testid="chat-first-message-send-now"]').click();
        expect(streamSpy.mock.calls.length).toBe(1);
        expect(streamSpy.mock.calls[0][1]).toBe('Skip the wait');
        await new Promise(function (r) { setTimeout(r, 120); });
        expect(streamSpy.mock.calls.length, 'the poller does not send it a second time').toBe(1);
    });

    it('"Stop summarizing" cancels every summarization of the held session, then the poll sends the message once', async () => {
        contextReply = SUMMARIZING;
        selectAndPick();
        mountComposer();
        await executeQuickChat({ text: 'Stop and ask', attachments: [{ schema: 'data.data', objectId: 'd-1', attachType: 'context' }] });
        await waitFor(function () { m.redraw.sync(); return !!root.querySelector('[data-testid="chat-first-message-stop"]'); }, 'stop button');
        await new Promise(function (r) { setTimeout(r, 60); });
        expect(streamSpy, 'still held before Stop').not.toHaveBeenCalled();
        root.querySelector('[data-testid="chat-first-message-stop"]').click();
        await waitFor(function () { return streamSpy.mock.calls.length > 0; }, 'send after stop');
        let cancels = requests.filter(function (r) { return /\/rest\/chat\/summarize\/cancel$/.test(r.url); });
        expect(cancels.length).toBe(1);
        expect(cancels[0].method).toBe('POST');
        expect(cancels[0].body, 'no objectId: cancel all for the session').toEqual({ sessionId: 'cr-new' });
        expect(streamSpy.mock.calls[0][1]).toBe('Stop and ask');
        await new Promise(function (r) { setTimeout(r, 80); });
        expect(streamSpy.mock.calls.length, 'sent exactly once').toBe(1);
    });

    it('Enter-key mode: Enter sends by default; in multi-line mode Enter does not send and Ctrl+Enter does', async () => {
        localStorage.removeItem('am7.chat.enterSends');
        selectAndPick();
        mountComposer();
        await executeQuickChat({ text: 'first', attachments: [] });
        await waitFor(function () { return streamSpy.mock.calls.length === 1; }, 'plain quick chat sends immediately');
        // let the stubbed stream "finish" so the composer is not pending
        await new Promise(function (r) { setTimeout(r, 30); });
        let mod = await import('../features/chat.js');
        m.redraw.sync();
        let ta = root.querySelector('textarea[name="chatmessage"]');
        function key(opts) {
            let ev = new KeyboardEvent('keydown', Object.assign({ key: 'Enter', bubbles: true, cancelable: true }, opts));
            ta.dispatchEvent(ev);
            return ev;
        }
        // jsdom has no requestSubmit default action wiring for our handler beyond the form submit event
        let submits = 0;
        ta.form.addEventListener('submit', function () { submits++; });

        expect(root.querySelector('[data-testid="chat-enter-hint"]').textContent).toContain('Enter to send');
        let e1 = key({});
        expect(e1.defaultPrevented, 'Enter sends').toBe(true);
        expect(submits).toBe(1);
        let e2 = key({ shiftKey: true });
        expect(e2.defaultPrevented, 'Shift+Enter is a new line').toBe(false);

        root.querySelector('[data-testid="chat-enter-mode"]').click();
        m.redraw.sync();
        expect(localStorage.getItem('am7.chat.enterSends')).toBe('false');
        expect(root.querySelector('[data-testid="chat-enter-hint"]').textContent).toContain('Enter for a new line');
        let e3 = key({});
        expect(e3.defaultPrevented, 'multi-line: Enter inserts a new line').toBe(false);
        expect(submits).toBe(1);
        let e4 = key({ ctrlKey: true });
        expect(e4.defaultPrevented, 'multi-line: Ctrl+Enter sends').toBe(true);
        expect(submits).toBe(2);

        root.querySelector('[data-testid="chat-enter-mode"]').click();
        expect(localStorage.getItem('am7.chat.enterSends')).toBe('true');
        void mod;
    });

    it('without an Open Chat config it reports the problem and creates nothing', async () => {
        m.request.mockImplementation(function (opts) { requests.push(opts); return Promise.resolve(null); });
        let toast = vi.spyOn(page, 'toast').mockImplementation(function () {});
        spies.push(toast);
        let req = await executeQuickChat({ text: 'hi', attachments: [] });
        expect(req).toBeNull();
        expect(requests.some(function (r) { return /\/rest\/chat\/new$/.test(r.url); })).toBe(false);
        expect(toast.mock.calls[0][1]).toContain('Open Chat');
    });

    it('session name is the start of the text plus a timestamp', () => {
        let n = quickChatName('  a  very\n long opening line that keeps going well past forty characters ');
        // whitespace collapsed, cut at 40 chars + ellipsis, then a date-time suffix
        expect(n).toMatch(/^a very long opening line that keeps goin… \d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2}$/);
        expect(quickChatName('short')).toMatch(/^short \d{4}-/);
    });
});
