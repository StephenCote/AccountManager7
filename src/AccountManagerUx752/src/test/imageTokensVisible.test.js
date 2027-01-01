/**
 * ${image.*} tokens inside <think> / <thought> / <private> blocks are not part of the visible reply and are never
 * resolved, patched or generated for (UAT 3, 2027-01-01). Before this a thinking model that wrote a token in its
 * reasoning had that hidden copy patched first (replaceUnannotated took the first un-annotated occurrence), so the
 * visible token was skipped or got a different image. Pure string functions of the real module.
 */
import { describe, it, expect } from 'vitest';
import { am7imageTokens } from '../chat/imageTokens.js';

const T = '${image.selfie,casual}';
const OID = '12345678-1234-1234-1234-123456789abc';
const RESOLVED = '${image.' + OID + '.selfie,casual}';
const NOTE = '<private>[image] Ann shares a picture of herself (selfie, casual), posing for the camera.</private>';

describe('image tokens ignore hidden blocks', () => {
    it('a token only in the thoughts is not a visible token and needs no note', () => {
        let c = '<think>Maybe send ' + T + ' here.</think>Sure, one moment.';
        expect(am7imageTokens.parse(c).length).toBe(1);
        expect(am7imageTokens.visibleTokens(c)).toEqual([]);
        expect(am7imageTokens.needsImageNote(c, T)).toBe(false);
        expect(am7imageTokens.replaceUnannotated(c, T, RESOLVED + NOTE)).toBe(c);
    });

    it('the same token in the thoughts and the reply: only the visible one is patched, once', () => {
        let c = '<private>I will send ' + T + '.</private>Here you go ' + T + ' enjoy.';
        let vis = am7imageTokens.visibleTokens(c);
        expect(vis.length).toBe(1);
        expect(c.substring(vis[0].start, vis[0].end)).toBe(T);
        expect(vis[0].start).toBeGreaterThan(c.indexOf('</private>'));
        let once = am7imageTokens.replaceUnannotated(c, T, RESOLVED + NOTE);
        expect(once).toBe('<private>I will send ' + T + '.</private>Here you go ' + RESOLVED + NOTE + ' enjoy.');
        expect(am7imageTokens.needsImageNote(once, T)).toBe(false);
        expect(am7imageTokens.replaceUnannotated(once, T, 'X')).toBe(once);
    });

    it('an unclosed <think> (reply cut off mid-thought) hides everything after it', () => {
        let c = 'Hi ' + T + ' <think>and maybe ${image.nude}';
        let vis = am7imageTokens.visibleTokens(c);
        expect(vis.map((t) => t.match)).toEqual([T]);
    });

    it('the resolver\'s own note stays working: an annotated visible token needs nothing, an unannotated one does', () => {
        let done = 'Look ' + RESOLVED + NOTE;
        expect(am7imageTokens.visibleTokens(done).map((t) => t.id)).toEqual([OID]);
        expect(am7imageTokens.needsImageNote(done, RESOLVED)).toBe(false);
        let bare = 'Look ' + RESOLVED;
        expect(am7imageTokens.needsImageNote(bare, RESOLVED)).toBe(true);
    });

    it('"private" as an image tag is a tag, not a block', () => {
        let c = 'A private one: ${image.selfie,private}';
        expect(am7imageTokens.visibleTokens(c).map((t) => t.tags)).toEqual([['selfie', 'private']]);
        expect(am7imageTokens.needsImageNote(c, '${image.selfie,private}')).toBe(true);
    });

    it('block tags match case-insensitively (<THINK>, <Thought>)', () => {
        let c = '<THINK>' + T + '</THINK><Thought>${image.nude}</Thought>visible ${image.casual}';
        expect(am7imageTokens.visibleTokens(c).map((t) => t.match)).toEqual(['${image.casual}']);
    });
});
