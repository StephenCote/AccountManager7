// 2026-12-28 — every chat turn carries the browser's IANA zone as the ephemeral chatRequest.clientTimeZone,
// so the server renders ${now.*} / ${chat.*} and memory ages in the user's zone (never stored server-side).
// Covers both send paths in LLMConnector: buffered REST /rest/chat/text and the WebSocket "chat" message.
import { describe, it, expect, vi, afterEach } from 'vitest';
import m from 'mithril';
import { page } from '../core/pageClient.js';
import { LLMConnector } from '../chat/LLMConnector.js';

const browserZone = Intl.DateTimeFormat().resolvedOptions().timeZone;

describe('chat requests carry clientTimeZone', () => {
    let savedWss;
    afterEach(() => {
        vi.restoreAllMocks();
        vi.useRealTimers();
        page.wss = savedWss;
    });

    it('the runtime reports an IANA zone (precondition)', () => {
        expect(typeof browserZone).toBe('string');
        expect(browserZone.length).toBeGreaterThan(0);
    });

    it('buffered chat posts clientTimeZone in the /rest/chat/text body', async () => {
        const req = vi.spyOn(m, 'request').mockResolvedValue({ messages: [] });
        const session = {
            schema: 'olio.llm.chatRequest',
            objectId: 'sess-tz-1',
            chatConfig: { objectId: 'cc-1' },
            promptConfig: { objectId: 'pc-1' }
        };
        await LLMConnector.chat(session, 'hello');
        const call = req.mock.calls.find(c => String(c[0].url).endsWith('/rest/chat/text'));
        expect(call, 'a /rest/chat/text request was sent').toBeTruthy();
        expect(call[0].body.clientTimeZone).toBe(browserZone);
        expect(call[0].body.message).toBe('hello');
    });

    it('streamed chat sends clientTimeZone in the WebSocket chat message', () => {
        vi.useFakeTimers();
        savedWss = page.wss;
        const send = vi.fn();
        page.wss = { send };
        const callbacks = {};
        LLMConnector.streamChat({ schema: 'olio.llm.chatRequest', objectId: 'sess-tz-2', chatConfig: {} }, 'hi', callbacks);
        expect(send).toHaveBeenCalledTimes(1);
        const [channel, payload] = send.mock.calls[0];
        expect(channel).toBe('chat');
        const body = JSON.parse(payload);
        expect(body.clientTimeZone).toBe(browserZone);
        expect(body.objectId).toBe('sess-tz-2');
        // Untrack the connection (and its hard-timeout timer) the stream registered.
        callbacks.onchatcomplete('sess-tz-2');
        expect(LLMConnector.getActiveConnectionCount()).toBe(0);
    });
});
