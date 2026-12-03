// @vitest-environment jsdom
/**
 * PictureBook thumbnails open the in-page image viewer (page.imageView).
 *
 * Why: Stephen — "wherever an image thumbnail is used, like locations or characters, make these clickable so the
 * images can open in the in-page image view, otherwise it's hard to decide whether an image should be accepted or
 * rejected." Thumbnails carry a resolved /media URL, so components/imageViewLink.js hands page.imageView a `src`.
 *
 * Real: imageViewLink.js, page.imageView (Dialog.open is spied so we can read the dialog's <img>), and the review
 * queue's artifact row rendering + its resolveImageUrl wire (am7client.get answered with a data.data record).
 */
import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest';
import { page } from '../core/pageClient.js';
import { am7client } from '../core/am7client.js';
import { Dialog } from '../components/dialogCore.js';
import { fullImageUrl, openImageView, imageViewAttrs } from '../components/imageViewLink.js';
import { renderReviewBody, loadQueue, __setReviewStateForTest } from '../features/pictureBookReview.js';

function findAll(vnode, pred, out) {
    out = out || [];
    if (!vnode) return out;
    if (Array.isArray(vnode)) { vnode.forEach(v => findAll(v, pred, out)); return out; }
    if (typeof vnode !== 'object') return out;
    if (vnode.attrs && pred(vnode)) out.push(vnode);
    if (vnode.children) findAll(vnode.children, pred, out);
    return out;
}
function fakeEvent() {
    return { preventDefault: vi.fn(), stopPropagation: vi.fn() };
}

beforeEach(() => {
    vi.spyOn(am7client, 'dotPath').mockReturnValue('Public');
    vi.spyOn(page, 'toast').mockImplementation(() => {});
});
afterEach(() => {
    __setReviewStateForTest({ queue: null });
    vi.restoreAllMocks();
});

describe('imageViewLink', () => {
    it('maps a /thumbnail/…/WxH URL to its full-size /media URL and leaves /media URLs alone', () => {
        expect(fullImageUrl('/AccountManagerService7/thumbnail/Public/data.data/home/u/Gallery/a.png/96x96'))
            .toBe('/AccountManagerService7/media/Public/data.data/home/u/Gallery/a.png');
        expect(fullImageUrl('/AccountManagerService7/media/Public/data.data/PB/x/b.png'))
            .toBe('/AccountManagerService7/media/Public/data.data/PB/x/b.png');
        expect(fullImageUrl(null)).toBe(null);
    });

    it('the click stops propagation (row / card / graph-node actions do not fire) and opens page.imageView with the full URL', () => {
        let iv = vi.spyOn(page, 'imageView').mockImplementation(() => {});
        let attrs = imageViewAttrs('/svc/thumbnail/Public/data.data/PB/x/c.png/48x48', 'Tavern rev 2');
        expect(attrs.title).toBe('Click to view full size');
        let ev = fakeEvent();
        attrs.onclick(ev);
        expect(ev.stopPropagation).toHaveBeenCalled();
        expect(iv).toHaveBeenCalledWith({ src: '/svc/media/Public/data.data/PB/x/c.png', name: 'Tavern rev 2' });
        let down = fakeEvent();
        attrs.onmousedown(down);
        expect(down.stopPropagation, 'mousedown on a thumb must not start a graph-node drag').toHaveBeenCalled();
    });

    it('page.imageView renders the given src in its dialog (the existing viewer, not a new one)', () => {
        let open = vi.spyOn(Dialog, 'open').mockImplementation(() => {});
        openImageView('/svc/media/Public/data.data/PB/x/d%20e.png');
        expect(open).toHaveBeenCalledTimes(1);
        let cfg = open.mock.calls[0][0];
        expect(cfg.title).toBe('d e.png');
        let imgs = findAll(cfg.content, v => v.tag === 'img');
        expect(imgs.length).toBe(1);
        expect(imgs[0].attrs.src).toBe('/svc/media/Public/data.data/PB/x/d%20e.png');
    });

    it('page.imageView still builds the URL from groupPath + name for record callers (chat avatar, form portrait)', () => {
        let open = vi.spyOn(Dialog, 'open').mockImplementation(() => {});
        page.imageView({ groupPath: '/home/u/Gallery', name: 'p.png' });
        let img = findAll(open.mock.calls[0][0].content, v => v.tag === 'img')[0];
        expect(img.attrs.src).toMatch(/\/media\/Public\/data\.data\/home\/u\/Gallery\/p\.png$/);
    });
});

describe('review queue artifact thumbnail', () => {
    it('is clickable and opens the viewer on that artifact image; Approve/Reject buttons are untouched', async () => {
        vi.spyOn(am7client, 'get').mockImplementation((type, id, cb) => { cb({ objectId: id, groupPath: '/PictureBook/x', name: id + '.png' }); });
        let iv = vi.spyOn(page, 'imageView').mockImplementation(() => {});
        const QUEUE = { bookObjectId: 'B1', filter: 'all', nodes: [{ nodeObjectId: 'n1', handle: 'scene-1', sceneIndex: 1, nodeStatus: 'DONE_UNVERIFIED', pinned: false,
            artifacts: [{ objectId: 'a7', revision: 7, reviewStatus: 'GENERATED', selected: false, dataObjectId: 'img7' }] }] };
        let origFetch = global.fetch;
        global.fetch = vi.fn(async () => { let t = JSON.stringify(QUEUE); return { ok: true, status: 200, text: async () => t, json: async () => JSON.parse(t) }; });
        try {
            __setReviewStateForTest({ bookObjectId: 'B1', filter: 'all', loading: false, error: null, queue: null });
            await loadQueue();                    // real GET + resolveThumbs → resolveImageUrl → am7client.get
            await new Promise(r => setTimeout(r, 0));
        } finally { global.fetch = origFetch; }
        let body = renderReviewBody();
        let thumbs = findAll(body, v => v.attrs['data-testid'] === 'pb2-review-artifact-thumb');
        expect(thumbs.length).toBe(1);
        expect(thumbs[0].attrs.className || thumbs[0].attrs.class).toContain('cursor-pointer');
        expect(thumbs[0].attrs.src).toMatch(/\/media\/Public\/data\.data\/PictureBook\/x\/img7\.png$/);
        let ev = fakeEvent();
        thumbs[0].attrs.onclick(ev);
        expect(ev.stopPropagation).toHaveBeenCalled();
        expect(iv).toHaveBeenCalledTimes(1);
        expect(iv.mock.calls[0][0].src).toBe(thumbs[0].attrs.src);
        expect(iv.mock.calls[0][0].name).toBe('rev 7');
        let buttons = findAll(body, v => v.tag === 'button' && /approve|reject/i.test(String(v.attrs['data-testid'] || '')));
        expect(buttons.length).toBeGreaterThan(0);
        buttons.forEach(b => expect(b.attrs['data-image-view']).toBeUndefined());
    });
});
