/**
 * copyText(text) -> Promise<boolean>: copy to the clipboard, resolving true only when a copy actually happened.
 *
 * Call it directly from the click/tap handler. iOS WebKit (every iOS browser, Brave and Chrome included) honours a
 * copy only inside the user gesture, and its navigator.clipboard.writeText can reject or be missing (it is also
 * absent outside a secure context). So the synchronous selection copy (execCommand on an off-screen textarea,
 * using the iOS selection-range form) runs first, still inside the gesture; the async Clipboard API is the
 * fallback, also started within the gesture. The emoji picker used to call writeText unawaited and always toast
 * "copied", so a refused copy on iOS looked like success.
 */
function selectionCopy(text) {
    if (typeof document === 'undefined' || !document.body || typeof document.execCommand !== 'function') return false;
    let ta = document.createElement('textarea');
    ta.value = text;
    ta.setAttribute('readonly', '');
    /// Off-screen but rendered (display:none cannot be selected); 16px keeps iOS from zooming on focus.
    ta.style.cssText = 'position:fixed;top:0;left:-9999px;opacity:0;font-size:16px;';
    document.body.appendChild(ta);
    let ok = false;
    let active = document.activeElement;
    try {
        ta.focus();
        ta.select();
        /// iOS ignores select() on a textarea; an explicit selection range is what it copies.
        ta.setSelectionRange(0, text.length);
        ok = document.execCommand('copy') === true;
    } catch (e) {
        ok = false;
    }
    document.body.removeChild(ta);
    if (active && typeof active.focus === 'function') {
        try { active.focus(); } catch (e) { /* ignore */ }
    }
    return ok;
}

function copyText(text) {
    if (text === null || text === undefined) return Promise.resolve(false);
    text = String(text);
    if (selectionCopy(text)) return Promise.resolve(true);
    if (typeof navigator !== 'undefined' && navigator.clipboard && typeof navigator.clipboard.writeText === 'function') {
        return navigator.clipboard.writeText(text).then(function () { return true; }, function () { return false; });
    }
    return Promise.resolve(false);
}

export { copyText, selectionCopy };
export default copyText;
