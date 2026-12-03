/**
 * Click-to-enlarge wiring for image thumbnails. Not a viewer: every click opens the app's existing
 * in-page image dialog, `page.imageView` (pageClient.js; the same viewer the chat avatar and the form
 * portrait renderer open, carried over from Ux7 `page.imageView(entity)`).
 *
 * PictureBook / ChapBook thumbnails hold an already-resolved image URL (resolveImageUrl / coverImageUrl
 * give `/media/<org>/data.data<groupPath>/<name>`), not the data.data record, so the URL is passed as
 * `src`. A `/thumbnail/<org>/data.data<groupPath>/<name>/<W>x<H>` URL is mapped back to its full-size
 * `/media/...` URL first.
 */
import { page } from '../core/pageClient.js';

/** Full-size URL for an image URL: `/thumbnail/…/<name>/<W>x<H>` → `/media/…/<name>`; anything else unchanged. */
export function fullImageUrl(url) {
    if (!url || typeof url !== 'string') return null;
    let mt = url.match(/^(.*)\/thumbnail\/(.+)\/\d+x\d+$/);
    return mt ? mt[1] + '/media/' + mt[2] : url;
}

function nameFromUrl(url) {
    let seg = String(url).split('?')[0].split('/').pop() || '';
    try { return decodeURIComponent(seg); } catch (e) { return seg; }
}

/** Open the in-page image viewer on a thumbnail's image. */
export function openImageView(url, title) {
    let src = fullImageUrl(url);
    if (!src || !page || typeof page.imageView !== 'function') return;
    page.imageView({ src: src, name: title || nameFromUrl(src) });
}

/**
 * Attributes that make an `<img>` open the viewer: a hover title and an onclick that stops propagation,
 * so a thumbnail inside a clickable row / card / draggable graph node opens the image without also
 * triggering the container's action. Callers add `cursor-pointer` (or `cursor:pointer`) to their own class/style.
 */
export function imageViewAttrs(url, title) {
    return {
        title: 'Click to view full size',
        'data-image-view': '1',
        onmousedown: function (e) { if (e && e.stopPropagation) e.stopPropagation(); },
        onclick: function (e) {
            if (e) {
                if (e.preventDefault) e.preventDefault();
                if (e.stopPropagation) e.stopPropagation();
            }
            openImageView(url, title);
        }
    };
}
