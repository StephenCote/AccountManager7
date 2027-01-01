/**
 * @vitest-environment jsdom
 *
 * Chat episodic timeline (ChatWorkflowDesign §4.11): the pure helpers in chat/chatTimeline.js, the Memories tab's
 * Timeline view (chat/MemoryPanel.js, GET /rest/chat/workflow/session/{oid}/interactions) and the LLM Debug
 * "Timeline note" / "Relationship" section (chat/LLMDebugPanel.js). Real Mithril renders into jsdom; only m.request
 * is stubbed, with the response shapes of the REST contract.
 */
import { describe, it, expect, beforeEach, afterEach, vi } from 'vitest';
import m from 'mithril';
import {
    gossipSettings, repliesAgoLabel, normalizeTypeGroup, typeGroupClass, typeLabel, outcomeLabel,
    normalizeTimeline, timelineNoteFromInfo, relationshipFromInfo, GOSSIP_DEFAULT_THRESHOLD, GOSSIP_DEFAULT_MAX
} from '../chat/chatTimeline.js';
import { MemoryPanel } from '../chat/MemoryPanel.js';
import { LLMDebugPanel } from '../chat/LLMDebugPanel.js';

const INTERACTIONS = {
    messageCount: 12,
    interactions: [
        { objectId: 'int-1', type: 'COOPERATE', typeGroup: 'positive', description: 'Mara and Tom planned the heist together.',
            actorName: 'Mara', interactorName: 'Tom', actorClaim: '', interactorClaim: null, actorOutcome: 'favorable', interactorOutcome: 'FAVORABLE',
            segmentStart: 0, segmentEnd: 3, repliesAgo: 8, memories: [] },
        { objectId: 'int-2', type: 'betray', typeGroup: 'NEGATIVE', description: 'Tom stole the map and sold Mara out to the guards.',
            actorName: 'Tom', interactorName: 'Mara', actorClaim: 'I needed the money', interactorClaim: 'You swore on your life',
            actorOutcome: 'FAVORABLE', interactorOutcome: 'UNFAVORABLE', actorThreat: 'NONE', interactorThreat: 'PHYSICAL',
            segmentStart: 4, segmentEnd: 5, repliesAgo: 1,
            memories: [{ objectId: 'mem-1', memoryType: 'FACT', summary: 'Tom sold Mara out to the guards', content: 'long' }] }
    ],
    relationship: { episodes: 2, valence: -0.5, trend: 'worsening', lastNegative: 'BETRAY', lines: ['Tom betrayed Mara 1 reply ago.', 'Trend: worsening'] }
};

describe('chatTimeline helpers', () => {
    it('gossipSettings: enabled only when gossip.enabled === true; defaults fill missing values', () => {
        expect(gossipSettings(null)).toEqual({ enabled: false, threshold: GOSSIP_DEFAULT_THRESHOLD, maxSuggestions: GOSSIP_DEFAULT_MAX });
        expect(gossipSettings({}).enabled).toBe(false);
        expect(gossipSettings({ gossip: { enabled: false, threshold: 0.9, maxSuggestions: 9 } }).enabled).toBe(false);
        expect(gossipSettings({ gossip: { enabled: 'true' } }).enabled, 'a string is not a boolean true').toBe(false);
        expect(gossipSettings({ gossip: { enabled: true, threshold: 0.4, maxSuggestions: 7 } })).toEqual({ enabled: true, threshold: 0.4, maxSuggestions: 7 });
        expect(gossipSettings({ gossip: { enabled: true, threshold: 0, maxSuggestions: 2 } }).threshold, '0 is a valid threshold').toBe(0);
        expect(gossipSettings({ gossip: { enabled: true } })).toEqual({ enabled: true, threshold: GOSSIP_DEFAULT_THRESHOLD, maxSuggestions: GOSSIP_DEFAULT_MAX });
        expect(gossipSettings({ gossip: { enabled: true, maxSuggestions: 0 } }).maxSuggestions).toBe(GOSSIP_DEFAULT_MAX);
    });

    it('repliesAgoLabel', () => {
        expect(repliesAgoLabel(0)).toBe('this reply');
        expect(repliesAgoLabel(1)).toBe('1 reply ago');
        expect(repliesAgoLabel(6)).toBe('6 replies ago');
        expect(repliesAgoLabel('3')).toBe('3 replies ago');
        expect(repliesAgoLabel(null)).toBe('');
        expect(repliesAgoLabel(undefined)).toBe('');
        expect(repliesAgoLabel(-1)).toBe('');
        expect(repliesAgoLabel('x')).toBe('');
    });

    it('type group is case-insensitive and maps to a colour cue', () => {
        expect(normalizeTypeGroup('POSITIVE')).toBe('positive');
        expect(normalizeTypeGroup('Negative')).toBe('negative');
        expect(normalizeTypeGroup('neutral')).toBe('neutral');
        expect(normalizeTypeGroup(undefined)).toBe('neutral');
        expect(normalizeTypeGroup('weird')).toBe('neutral');
        expect(typeGroupClass('positive')).toContain('green');
        expect(typeGroupClass('NEGATIVE')).toContain('red');
        expect(typeGroupClass('neutral')).toContain('gray');
        expect(typeLabel('betray')).toBe('BETRAY');
        expect(outcomeLabel('UNFAVORABLE')).toBe('unfavorable');
        expect(outcomeLabel('very_favorable')).toBe('very favorable');
        expect(outcomeLabel('UNKNOWN')).toBe('');
        expect(outcomeLabel(null)).toBe('');
    });

    it('normalizeTimeline keeps order, normalizes groups, and survives junk', () => {
        let t = normalizeTimeline(INTERACTIONS);
        expect(t.messageCount).toBe(12);
        expect(t.interactions.map(i => i.objectId)).toEqual(['int-1', 'int-2']);
        expect(t.interactions[1].typeGroup).toBe('negative');
        expect(t.interactions[0].memories).toEqual([]);
        expect(t.relationship.lines).toHaveLength(2);
        expect(t.relationship.valence).toBe(-0.5);
        expect(normalizeTimeline(null)).toEqual({ messageCount: 0, interactions: [], relationship: null });
        expect(normalizeTimeline({ interactions: 'no', relationship: { lines: [1, '', 'ok'] } }))
            .toEqual({ messageCount: 0, interactions: [], relationship: { episodes: 0, valence: 0, trend: '', lastNegative: null, lines: ['ok'] } });
    });

    it('timeline note and relationship lines come from the lastTrace step details', () => {
        let info = { instance: { lastTrace: { steps: [
            { key: 'tl', stepType: 'memory.timeline', status: 'done', detail: { note: '(private note, 6 replies ago) Tom betrayed Mara.', entries: 1 } },
            { key: 'rel', stepType: 'memory.relationship', status: 'done', detail: { lines: ['Valence: negative', ''], valence: -0.5 } }
        ] } } };
        expect(timelineNoteFromInfo(info)).toEqual({ note: '(private note, 6 replies ago) Tom betrayed Mara.', entries: 1 });
        expect(relationshipFromInfo(info)).toEqual({ lines: ['Valence: negative'], valence: -0.5 });
        // absent note / lines → null (the section hides)
        let none = { instance: { lastTrace: { steps: [
            { stepType: 'memory.timeline', detail: { entries: 0 } },
            { stepType: 'memory.relationship', detail: { lines: [] } }
        ] } } };
        expect(timelineNoteFromInfo(none)).toBeNull();
        expect(relationshipFromInfo(none)).toBeNull();
        expect(timelineNoteFromInfo(null)).toBeNull();
        expect(relationshipFromInfo({ instance: {} })).toBeNull();
        expect(relationshipFromInfo({ instance: { lastTrace: { steps: [{ stepType: 'memory.relationship', detail: { lines: ['x'] } }] } } }).valence).toBeNull();
    });
});

async function waitFor(pred, label, root) {
    for (let i = 0; i < 200; i++) {
        m.redraw.sync();
        if (pred()) return;
        await new Promise(r => setTimeout(r, 5));
    }
    throw new Error('timed out waiting for ' + label + '; html=' + (root ? root.innerHTML.substring(0, 400) : ''));
}

describe('Memories tab: Timeline view', () => {
    let root, requests, spy, interactionsStatus;

    /// m.request with an `extract` sees an xhr-like object; reproduce the status so the 404/403 path is exercised.
    function reply(opts, status, body) {
        if (opts.extract) return Promise.resolve(opts.extract({ status: status, responseText: body == null ? '' : JSON.stringify(body) }));
        return status === 200 ? Promise.resolve(body) : Promise.reject(new Error('HTTP ' + status));
    }

    beforeEach(() => {
        document.body.innerHTML = '';
        requests = [];
        interactionsStatus = 200;
        spy = vi.spyOn(m, 'request').mockImplementation(opts => {
            requests.push(opts);
            let url = opts.url || '';
            if (/\/rest\/chat\/workflow\/session\/cr-9\/interactions$/.test(url)) return reply(opts, interactionsStatus, interactionsStatus === 200 ? INTERACTIONS : { error: 'no' });
            if (/\/rest\/memory\/status\//.test(url)) return reply(opts, 200, { issues: [] });
            if (/\/rest\/memory\/count\//.test(url)) return reply(opts, 200, 0);
            if (/\/rest\/memory\//.test(url)) return reply(opts, 200, []);
            return Promise.resolve(null);
        });
        MemoryPanel.clear();
        MemoryPanel.loadForSession({ objectId: 'cc-9', systemCharacter: { objectId: 'sys-9' }, userCharacter: { objectId: 'usr-9' } }, 'cr-9');
        if (!MemoryPanel.isExpanded()) MemoryPanel.toggle();
        root = document.createElement('div');
        document.body.appendChild(root);
        m.mount(root, { view: () => m(MemoryPanel.PanelView) });
    });

    afterEach(() => {
        m.mount(root, null);
        MemoryPanel.clear();
        if (MemoryPanel.isExpanded()) MemoryPanel.toggle();
        spy.mockRestore();
    });

    it('the memory list stays the default; Timeline lists entries with type colour, outcomes, claims, replies-ago and memories', async () => {
        await waitFor(() => !!root.querySelector('[data-testid="memory-timeline-toggle"]'), 'toggle', root);
        expect(root.querySelector('[data-testid="memory-timeline"]'), 'memories pane is the default').toBeNull();
        expect(requests.some(r => /\/interactions$/.test(r.url)), 'no timeline read until asked').toBe(false);

        root.querySelector('[data-testid="memory-timeline-toggle"] [data-pane="timeline"]').click();
        await waitFor(() => root.querySelectorAll('[data-testid="timeline-entry"]').length === 2, 'timeline entries', root);
        let call = requests.find(r => /\/interactions$/.test(r.url));
        expect(call.method).toBe('GET');
        expect(call.withCredentials).toBe(true);

        let entries = root.querySelectorAll('[data-testid="timeline-entry"]');
        expect(Array.from(entries).map(e => e.querySelector('[data-testid="timeline-type"]').textContent)).toEqual(['COOPERATE', 'BETRAY']);
        expect(entries[0].getAttribute('data-type-group')).toBe('positive');
        expect(entries[1].getAttribute('data-type-group')).toBe('negative');
        expect(entries[1].querySelector('[data-testid="timeline-type"]').className).toContain('red');
        expect(entries[1].querySelector('[data-testid="timeline-replies-ago"]').textContent).toBe('1 reply ago');
        expect(entries[0].querySelector('[data-testid="timeline-replies-ago"]').textContent).toBe('8 replies ago');
        expect(entries[1].textContent).toContain('Tom stole the map and sold Mara out to the guards.');
        let claims = Array.from(entries[1].querySelectorAll('[data-testid="timeline-claim"]')).map(c => c.textContent);
        expect(claims).toEqual(['\u201CI needed the money\u201D', '\u201CYou swore on your life\u201D']);
        expect(entries[0].querySelectorAll('[data-testid="timeline-claim"]'), 'empty claims are not shown').toHaveLength(0);
        let outcomes = Array.from(entries[1].querySelectorAll('[data-testid="timeline-outcome"]')).map(c => c.textContent.replace(/^ \u2192 /, ''));
        expect(outcomes).toEqual(['favorable', 'unfavorable']);
        let mems = entries[1].querySelectorAll('[data-testid="timeline-memory"]');
        expect(mems).toHaveLength(1);
        expect(mems[0].textContent).toContain('fact');
        expect(mems[0].textContent).toContain('Tom sold Mara out to the guards');
        let rel = root.querySelector('[data-testid="timeline-relationship"]');
        expect(rel.textContent).toContain('Tom betrayed Mara 1 reply ago.');
        expect(rel.textContent).toContain('Trend: worsening');

        root.querySelector('[data-testid="memory-timeline-toggle"] [data-pane="memories"]').click();
        m.redraw.sync();
        expect(root.querySelector('[data-testid="memory-timeline"]')).toBeNull();
    });

    it('a 404 / 403 shows the unavailable state, not an error', async () => {
        for (let status of [404, 403]) {
            interactionsStatus = status;
            MemoryPanel.setPane('memories');
            await waitFor(() => !!root.querySelector('[data-testid="memory-timeline-toggle"]'), 'toggle', root);
            root.querySelector('[data-testid="memory-timeline-toggle"] [data-pane="timeline"]').click();
            MemoryPanel.loadTimeline();
            await waitFor(() => !!root.querySelector('[data-testid="timeline-unavailable"]'), 'unavailable ' + status, root);
            expect(root.querySelectorAll('[data-testid="timeline-entry"]')).toHaveLength(0);
        }
    });
});

describe('LLM Debug: timeline note + relationship', () => {
    let root, spy;
    beforeEach(() => {
        document.body.innerHTML = '';
        spy = vi.spyOn(m, 'request').mockImplementation(() => Promise.resolve({ llmRequests: [], summarizations: [] }));
        root = document.createElement('div');
        document.body.appendChild(root);
    });
    afterEach(() => { m.mount(root, null); spy.mockRestore(); });

    it('shows the injected note and the relationship lines when present', () => {
        let info = { sessionId: 'cr-1', timelineNote: { note: '(private note, 6 replies ago) Tom betrayed Mara.', entries: 1 },
            relationship: { lines: ['Valence: negative', 'Last: BETRAY'], valence: -0.5 } };
        m.mount(root, { view: () => m(LLMDebugPanel.SessionView, { info: info }) });
        expect(root.querySelector('[data-testid="debug-timeline-note"]').textContent).toBe('(private note, 6 replies ago) Tom betrayed Mara.');
        let lines = Array.from(root.querySelectorAll('[data-testid="debug-relationship-lines"] li')).map(l => l.textContent);
        expect(lines).toEqual(['Valence: negative', 'Last: BETRAY']);
        expect(root.textContent).toContain('Timeline note (1 entry)');
        expect(root.textContent).toContain('Relationship (valence -0.5)');
    });

    it('hides both when absent', () => {
        m.mount(root, { view: () => m(LLMDebugPanel.SessionView, { info: { sessionId: 'cr-1', timelineNote: null, relationship: null } }) });
        expect(root.querySelector('[data-testid="debug-timeline-note"]')).toBeNull();
        expect(root.querySelector('[data-testid="debug-relationship-lines"]')).toBeNull();
    });
});
