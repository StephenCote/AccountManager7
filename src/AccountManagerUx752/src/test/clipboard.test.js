/**
 * @vitest-environment jsdom
 *
 * components/clipboard.js copyText (2026-12-29). The emoji picker called navigator.clipboard.writeText unawaited and
 * always toasted "copied"; on iOS Brave (WebKit) the copy was refused silently. copyText tries the in-gesture
 * selection copy first, then the Clipboard API, and resolves true only when one of them worked.
 * jsdom has neither document.execCommand nor navigator.clipboard, so both are stubbed per case.
 */
import { describe, it, expect, afterEach, vi } from 'vitest';
import { copyText } from '../components/clipboard.js';

function stubExec(result, seen) {
    document.execCommand = vi.fn(function (cmd) {
        let ta = document.activeElement;
        seen.push({ cmd, value: ta && ta.value, start: ta && ta.selectionStart, end: ta && ta.selectionEnd });
        if (result instanceof Error) throw result;
        return result;
    });
}

function stubClipboard(impl) {
    Object.defineProperty(navigator, 'clipboard', { configurable: true, value: impl === undefined ? undefined : { writeText: vi.fn(impl) } });
}

describe('copyText', () => {
    afterEach(() => {
        delete document.execCommand;
        Object.defineProperty(navigator, 'clipboard', { configurable: true, value: undefined });
        document.body.innerHTML = '';
    });

    it('copies the selected text with the in-gesture selection copy and does not need the Clipboard API', async () => {
        let seen = [];
        stubExec(true, seen);
        stubClipboard(() => Promise.reject(new Error('NotAllowedError')));
        expect(await copyText('\u{1F600}')).toBe(true);
        expect(seen).toEqual([{ cmd: 'copy', value: '\u{1F600}', start: 0, end: '\u{1F600}'.length }]);
        expect(navigator.clipboard.writeText).not.toHaveBeenCalled();
        expect(document.querySelector('textarea'), 'the helper textarea is removed').toBeNull();
    });

    it('falls back to navigator.clipboard.writeText when the selection copy is refused', async () => {
        stubExec(false, []);
        stubClipboard(() => Promise.resolve());
        expect(await copyText('x')).toBe(true);
        expect(navigator.clipboard.writeText).toHaveBeenCalledWith('x');
    });

    it('resolves false (never "copied") when both are refused, missing, or throw', async () => {
        stubExec(false, []);
        stubClipboard(() => Promise.reject(new Error('NotAllowedError')));
        expect(await copyText('x')).toBe(false);
        stubExec(new Error('boom'), []);
        stubClipboard(undefined);
        expect(await copyText('x')).toBe(false);
        expect(document.querySelector('textarea')).toBeNull();
    });
});
