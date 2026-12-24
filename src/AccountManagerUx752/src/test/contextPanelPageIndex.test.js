/**
 * @vitest-environment jsdom
 *
 * Context panel PageIndex indicator (2026-12-24). Attaching a document only embeds it; a PageIndex is a
 * separate LLM-built tree that a turn uses only when the chat config's usePageIndex is on. The row state
 * must tell those cases apart — in particular "built but unused" (flag off) must not read as "used".
 * The live build/count round trip is covered by e2e/chatPageIndexContext.spec.js.
 */
import { describe, it, expect } from 'vitest';
import { ContextPanel } from '../chat/ContextPanel.js';

describe('ContextPanel.pageIndexState', () => {
    const st = ContextPanel.pageIndexState;

    it('distinguishes not-loaded, none, built-and-used, built-but-unused and building', () => {
        expect(st(undefined, true, false).key).toBe('loading');
        expect(st(0, true, false).key).toBe('none');
        expect(st(12, true, false).key).toBe('used');
        expect(st(12, false, false).key).toBe('unused');
        expect(st(0, false, true).key).toBe('building');
        expect(st(12, true, true).key).toBe('building');
    });

    it('explains why a built index is not used, and what building costs', () => {
        expect(st(12, false, false).title).toMatch(/Use PageIndex.*off/);
        expect(st(12, true, false).title).toContain('12 nodes');
        expect(st(0, true, false).title).toMatch(/embeddings only.*LLM/);
    });
});
