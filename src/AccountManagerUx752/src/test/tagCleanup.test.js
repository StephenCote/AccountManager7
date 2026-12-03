/**
 * workflows/tagCleanup.js — junk-tag classification for the membership cloud's "Clean up" view, and
 * reimage.js getOrCreateSharingTag routing tags through the server resolver (TagService.resolveTag) when
 * it knows the target, so a PictureBook portrait's tags land in the book world's Tags group, not ~/Tags.
 */
import { describe, it, expect, vi, beforeEach } from 'vitest';
import { junkReason, findJunkTags, parseWordList } from '../workflows/tagCleanup.js';

describe('junkReason', () => {
    it('flags the examples from the request: "featuring" and "like"', () => {
        expect(junkReason('featuring')).toBe('caption filler');
        expect(junkReason('like')).toBe('common word');
        expect(junkReason('  Like ')).toBe('common word');
    });

    it('flags fragments', () => {
        expect(junkReason('##ing')).toBe('word-piece fragment');
        expect(junkReason('s')).toBe('too short');
        expect(junkReason('-ish')).toBe('starts or ends with punctuation');
        expect(junkReason('woman,')).toBe('starts or ends with punctuation');
        expect(junkReason('of the')).toBe('common words only');
        expect(junkReason('woman with')).toBe('phrase fragment');
        expect(junkReason('the castle')).toBe('phrase fragment');
        expect(junkReason('1234')).toBe('number only');
        expect(junkReason('???')).toBe('no letters');
        expect(junkReason('aaaa')).toBe('repeated character');
        expect(junkReason('')).toBe('empty');
        expect(junkReason(null)).toBe('empty');
    });

    it('keeps real tags', () => {
        ['red dress', 'castle', 'Darby', 'nude', 'intimate', 'selfie', 't-shirt', 'blonde hair', 'Dr. Who', 'forest'].forEach((t) => {
            expect(junkReason(t), t).toBeNull();
        });
    });

    it('honors the user word list', () => {
        expect(junkReason('castle', { extraWords: ['Castle'] })).toBe('in your word list');
        expect(parseWordList('Foo, bar\nBaz ,, ')).toEqual(['foo', 'bar', 'baz']);
    });
});

describe('findJunkTags', () => {
    const tags = [
        { objectId: 'a', name: 'castle' },
        { objectId: 'b', name: 'featuring' },
        { objectId: 'c', name: 'forest' },
        { objectId: 'd', name: 'like' },
        { objectId: 'e', name: 'tower' }
    ];
    const counts = { a: 12, b: 40, c: 1, d: 3 }; // e: unused

    it('returns only junk, fewest members first, with reasons', () => {
        let out = findJunkTags(tags, { counts });
        expect(out.map((c) => c.tag.name)).toEqual(['tower', 'like', 'featuring']);
        expect(out[0].reason).toBe('unused');
        expect(out[0].count).toBe(0);
    });

    it('optionally flags rarely-used tags', () => {
        let out = findJunkTags(tags, { counts, minCount: 2 });
        expect(out.map((c) => c.tag.name)).toEqual(['tower', 'forest', 'like', 'featuring']);
        expect(out.find((c) => c.tag.name === 'forest').reason).toBe('rarely used (1)');
    });

    it('without counts, never calls a tag unused', () => {
        expect(findJunkTags(tags).map((c) => c.tag.name).sort()).toEqual(['featuring', 'like']);
    });
});

// --- getOrCreateSharingTag routing ---
vi.mock('mithril', () => {
    const mm = () => ({});
    mm.redraw = vi.fn(); mm.request = vi.fn(); mm.trust = (s) => s; mm.route = { set: vi.fn(), get: () => '/' };
    return { default: mm };
});
vi.mock('../components/dialogCore.js', () => ({ Dialog: { open: vi.fn(), close: vi.fn() } }));
const resolveTag = vi.fn();
const search = vi.fn();
const findObject = vi.fn();
const createObject = vi.fn();
vi.mock('../core/am7client.js', () => ({
    am7client: {
        resolveTag: (...a) => resolveTag(...a),
        newQuery: () => ({ field: vi.fn(), range: vi.fn() })
    }
}));
vi.mock('../core/pageClient.js', () => ({
    page: { search: (...a) => search(...a), findObject: (...a) => findObject(...a), createObject: (...a) => createObject(...a), toast: vi.fn() }
}));
vi.mock('../components/sdConfig.js', () => ({ am7sd: {} }));
vi.mock('../components/SdConfigPanel.js', () => ({ SdConfigPanel: {} }));
vi.mock('../components/formFieldRenderers.js', () => ({ formFieldRenderers: {} }));

describe('getOrCreateSharingTag', () => {
    beforeEach(() => { resolveTag.mockReset(); search.mockReset(); findObject.mockReset(); createObject.mockReset(); });

    it('with a target, asks the server to resolve the tag for that object and never touches ~/Tags', async () => {
        const { getOrCreateSharingTag } = await import('../workflows/reimage.js');
        resolveTag.mockResolvedValue({ objectId: 'tag-w', name: 'nude', groupId: 77 });
        let tag = await getOrCreateSharingTag('nude', 'data.data', { objectId: 'img-1' });
        expect(tag.objectId).toBe('tag-w');
        expect(resolveTag).toHaveBeenCalledWith('data.data', 'img-1', 'nude', 'data.data');
        expect(findObject).not.toHaveBeenCalled();
        expect(search).not.toHaveBeenCalled();
    });

    it('without a target, keeps the legacy ~/Tags behavior', async () => {
        const { getOrCreateSharingTag } = await import('../workflows/reimage.js');
        search.mockResolvedValue({ results: [] });
        findObject.mockResolvedValue({ id: 5, path: '/home/u/Tags' });
        createObject.mockResolvedValue({ objectId: 'tag-h' });
        let tag = await getOrCreateSharingTag('selfie', 'data.data');
        expect(tag.objectId).toBe('tag-h');
        expect(resolveTag).not.toHaveBeenCalled();
        expect(findObject).toHaveBeenCalledWith('auth.group', 'data', '~/Tags');
    });

    it('falls back to ~/Tags if the server resolver fails', async () => {
        const { getOrCreateSharingTag } = await import('../workflows/reimage.js');
        resolveTag.mockResolvedValue(undefined);
        search.mockResolvedValue({ results: [{ objectId: 'tag-existing' }] });
        let tag = await getOrCreateSharingTag('public', 'data.data', { objectId: 'img-2' });
        expect(tag.objectId).toBe('tag-existing');
    });
});
