// @vitest-environment jsdom
/**
 * Edit › Characters — the host half of the "This chapter only" filter.
 *
 * Why: a chapter book's character list is the whole series cast (the series shares one world population), so the
 * section offers an optional chapter filter — but only the book state knows whether the open book is a series
 * chapter (its chapters list, loaded by ensureBook). pictureBookEdit.withChapterHint passes that on the ctx so
 * pictureBookCharacters.js need not import features/pictureBook.js. These cases pin: chapter ⇒ chapterBook:true,
 * standalone ⇒ false, a stale book state (another book still loaded) ⇒ false, and the rest of ctx passes through.
 */
import { describe, it, expect, vi, beforeEach } from 'vitest';

let pbf, edit;

beforeEach(async () => {
    pbf = await import('../features/pictureBook.js');
    edit = await import('../features/pictureBookEdit.js');
});

function spySection() {
    let seen = {};
    return {
        seen,
        sec: {
            init: vi.fn(),
            toolbar: function (ctx) { seen.toolbar = ctx; return { title: 'Characters' }; },
            body: function (ctx) { seen.body = ctx; return null; },
            status: function () { return null; }
        }
    };
}

describe('withChapterHint', () => {
    it('a series chapter: toolbar and body see chapterBook:true; the rest of ctx (select, item) passes through', () => {
        pbf.__setPbHealthStateForTest({ pb2BookObjectId: 'B2', pb2Chapters: [{ objectId: 'B1', chapter: 1 }, { objectId: 'B2', chapter: 2 }] });
        let { seen, sec } = spySection();
        let wrapped = edit.withChapterHint(sec);
        let select = vi.fn();
        let ctx = { bookObjectId: 'B2', item: 'c1', select };
        wrapped.toolbar(ctx);
        wrapped.body(ctx);
        expect(seen.toolbar.chapterBook).toBe(true);
        expect(seen.body.chapterBook).toBe(true);
        expect(seen.body.item).toBe('c1');
        expect(seen.body.select).toBe(select);
        expect(ctx.chapterBook).toBeUndefined();   // the workspace's own ctx is not mutated
        expect(wrapped.init).toBe(sec.init);
        expect(wrapped.status).toBe(sec.status);
    });

    it('a standalone book (no chapters): chapterBook:false', () => {
        pbf.__setPbHealthStateForTest({ pb2BookObjectId: 'B9', pb2Chapters: [] });
        let { seen, sec } = spySection();
        edit.withChapterHint(sec).body({ bookObjectId: 'B9' });
        expect(seen.body.chapterBook).toBe(false);
    });

    it('book state still holding ANOTHER book: chapterBook:false until this book loads', () => {
        pbf.__setPbHealthStateForTest({ pb2BookObjectId: 'B1', pb2Chapters: [{ objectId: 'B1', chapter: 1 }] });
        let { seen, sec } = spySection();
        edit.withChapterHint(sec).toolbar({ bookObjectId: 'B9' });
        expect(seen.toolbar.chapterBook).toBe(false);
    });
});
