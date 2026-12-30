/**
 * emoji.js — Emoji picker and search component (ESM)
 * Port of Ux7 client/components/emoji.js
 *
 * Provides: emoji search, category browsing, clipboard copy, markdown emoji wrapping.
 */
import m from 'mithril';
import { am7model } from '../core/model.js';
import { copyText } from './clipboard.js';

function getPage() { return am7model._page; }

let emojiLoadReq = false;
let emojiDict;
let emojiReq = false;
let emojiDesc;
let emojiCat;
let emojiSubCat;
let emojiResults = [];
let emojiOpen = false;
// Bumped on every picker state change. The top menu sits under router.js NavGuard, which skips nav
// redraws unless something it watches changed; topMenu.menuVersion() folds this in so open/close,
// category browsing and search results get through the guard.
let stateVersion = 0;
function redraw() { stateVersion++; m.redraw(); }

// ── Emoji Loading ─────────────────────────────────────────────────

async function loadEmojiDict() {
    if (!emojiDict && !emojiReq) {
        emojiReq = true;
        try {
            let edd = await m.request({ method: 'GET', url: "/common/emojiDesc.json", withCredentials: true });
            if (edd && edd.length > 0) emojiDesc = edd;
        } catch (e) { /* optional */ }
        try {
            let ed = await m.request({ method: 'GET', url: "/common/emojis.categories.json", withCredentials: true });
            if (ed && ed.emojis) emojiDict = ed.emojis;
        } catch (e) { /* optional */ }
    }
}

// ── Search & Extraction ───────────────────────────────────────────

function extractEmojis(text) {
    if (!text || typeof text !== 'string') return [];
    const emojiRegex = /\p{Emoji_Presentation}|\p{Extended_Pictographic}/gu;
    return text.match(emojiRegex) || [];
}

function findEmojiDesc(emoji) {
    if (emojiDesc) {
        let ad = emojiDesc.filter(e => e.emoji === emoji);
        if (ad && ad.length > 0) return ad[0];
    }
    return undefined;
}

function findEmojiName(targetEmoji) {
    for (let cat in emojiDict) {
        let subs = emojiDict[cat];
        for (let sub in subs) {
            let found = subs[sub].find(e => e.emoji === targetEmoji.trim());
            if (found) return found.name;
        }
    }
    return undefined;
}

async function findEmojis(targetEmoji) {
    await loadEmojiDict();
    let be = extractEmojis(targetEmoji).length > 0;
    let ar = [];
    let et = targetEmoji.trim();
    for (let cat in emojiDict) {
        let subs = emojiDict[cat];
        for (let sub in subs) {
            let found = subs[sub].find(e => (be && e.emoji === et) || (!be && e.name.toLowerCase().indexOf(et.toLowerCase()) > -1));
            if (found) ar.push({ name: found.name, emoji: found.emoji, category: cat, subCategory: sub });
        }
    }
    return ar;
}

function searchEmojis(e) {
    let search = e.target.value.trim().toLowerCase();
    emojiCat = undefined;
    if (search.length == 0) {
        emojiResults = [];
        redraw();
        return;
    }
    findEmojis(search).then(results => {
        emojiResults = results;
        redraw();
    });
}

function markdownEmojis(text) {
    if (!emojiDict) {
        loadEmojiDict().then(() => redraw());
        return text;
    }
    let ea = Array.from(new Set(extractEmojis(text)));
    for (let i = 0; i < ea.length; i++) {
        let desc = findEmojiDesc(ea[i]);
        let txt = desc?.alt || desc?.description;
        if (!txt) txt = findEmojiName(ea[i]);
        let lbl = "[" + ea[i] + "](## \"" + txt + "\")";
        text = text.replaceAll(ea[i], lbl);
    }
    return text;
}

function escapeAttr(s) {
    return String(s).replace(/&/g, "&amp;").replace(/"/g, "&quot;").replace(/</g, "&lt;").replace(/>/g, "&gt;");
}

/// Wrap each known emoji in `<span class="am7-emoji" title="description">` for a hover tooltip — the Ux7
/// chat ran markdownEmojis before marked.parse; this is the same lookup emitted as inline HTML, because
/// markdownEmojis' `[😀](## "…")` link navigates the hash router when clicked. Code spans and fenced
/// blocks are left alone (HTML there would render as literal text). Returns the text unchanged until
/// loadEmojiDict() has finished.
function tooltipEmojis(text) {
    if (!emojiDict || !text || typeof text !== 'string') return text;
    let parts = text.split(/(```[\s\S]*?```|`[^`\n]*`)/g);
    for (let p = 0; p < parts.length; p += 2) {
        let seg = parts[p];
        let ea = Array.from(new Set(extractEmojis(seg)));
        for (let e of ea) {
            let desc = findEmojiDesc(e);
            let txt = desc?.alt || desc?.description || findEmojiName(e);
            if (!txt) continue;
            seg = seg.replaceAll(e, '<span class="am7-emoji" title="' + escapeAttr(txt) + '">' + e + '</span>');
        }
        parts[p] = seg;
    }
    return parts.join("");
}

async function exportEmojis(delim) {
    await loadEmojiDict();
    const headers = ['Category', 'Subcategory', 'Emoji', 'Name', 'Keywords', 'Unicode'];
    let tsvContent = headers.join(delim || '\t') + '\n';
    for (let cat in emojiDict) {
        for (let sub in emojiDict[cat]) {
            let ems = emojiDict[cat][sub];
            if (Array.isArray(ems)) {
                ems.forEach(emoji => {
                    let keywords = Array.isArray(emoji.keywords) ? emoji.keywords.join(', ') : 'N/A';
                    tsvContent += [cat, sub, emoji.emoji || '', emoji.name || 'N/A', keywords, emoji.unicode || 'N/A'].join('\t') + '\n';
                });
            }
        }
    }
    return tsvContent;
}

// ── Emoji Button Renderer ─────────────────────────────────────────

function emojiMenuButton(o) {
    let page = getPage();
    return m("button", {
        type: "button",
        class: "flex items-center gap-2 w-full px-2 py-1 text-left text-sm hover:bg-gray-100 dark:hover:bg-gray-700 rounded",
        onclick: function() {
            emojiOpen = false;
            /// copyText runs inside this tap (iOS WebKit copies only within the gesture) and reports whether it worked;
            /// the toast used to say "copied" even when the browser refused.
            copyText(o.emoji).then(function(ok) {
                if (ok) page.toast("info", o.emoji + " copied to clipboard", 2000);
                else page.toast("warn", "Could not copy " + o.emoji + ": this browser blocked clipboard access.", 5000);
            });
            redraw();
        }
    }, [
        m("span", { class: "text-lg" }, o.emoji),
        m("span", { class: "text-gray-600 dark:text-gray-400" }, o.name)
    ]);
}

function emojiCategories() {
    let ret = [];
    if (!emojiLoadReq && !emojiDict) {
        emojiLoadReq = true;
        loadEmojiDict().then(() => redraw());
        return ret;
    }
    if (!emojiDict) return ret;

    if (emojiCat) {
        ret.push(m("button", { type: "button", class: "flex items-center gap-1 px-2 py-1 text-xs text-blue-500 hover:underline", onclick: () => { emojiCat = undefined; emojiSubCat = undefined; redraw(); } },
            m("span", { class: "material-symbols-outlined text-sm" }, "arrow_back"), emojiCat));
        if (emojiSubCat) {
            ret.push(m("button", { type: "button", class: "flex items-center gap-1 px-2 py-1 text-xs text-blue-500 hover:underline", onclick: () => { emojiSubCat = undefined; redraw(); } },
                m("span", { class: "material-symbols-outlined text-sm" }, "arrow_back"), emojiSubCat));
        }
    }

    let ejs = (emojiCat ? emojiDict[emojiCat] : emojiDict);
    if (emojiSubCat) ejs = ejs[emojiSubCat];

    for (let e in ejs) {
        if (emojiSubCat) {
            ret.push(emojiMenuButton(ejs[e]));
        } else {
            ret.push(m("button", {
                type: "button",
                class: "w-full px-2 py-1 text-left text-sm hover:bg-gray-100 dark:hover:bg-gray-700 rounded",
                onclick: () => {
                    if (emojiCat) emojiSubCat = e;
                    else { emojiCat = e; emojiSubCat = undefined; }
                    redraw();
                }
            }, e));
        }
    }
    return ret;
}

// ── Emoji Picker Component ────────────────────────────────────────

// opts.below: open the panel under the button (top menu bar) instead of above it (inline editors).
// opts.buttonClass: override the trigger button's class (top menu uses "menu-button").
function renderEmojiButton(opts) {
    opts = opts || {};
    let place = opts.below ? "top-full mt-1" : "bottom-full mb-1";
    return m("div", { class: "relative inline-block" }, [
        m("button", {
            type: "button",
            class: opts.buttonClass || "p-1 rounded hover:bg-gray-200 dark:hover:bg-gray-700",
            title: "Emoji picker (click an emoji to copy it)",
            'aria-label': "Emoji picker",
            'data-emoji-picker': "",
            onclick: (e) => { e.stopPropagation(); emojiOpen = !emojiOpen; redraw(); }
        }, m("span", { class: "material-symbols-outlined", 'aria-hidden': 'true' }, "add_reaction")),

        emojiOpen ? m("div", {
            class: "absolute " + place + " right-0 w-72 max-h-80 overflow-y-auto bg-white dark:bg-gray-800 border border-gray-200 dark:border-gray-700 rounded-lg shadow-lg z-50 p-2",
            onclick: e => e.stopPropagation()
        }, [
            m("input", {
                type: "text", class: "w-full px-2 py-1 text-sm border rounded mb-2 dark:bg-gray-900 dark:border-gray-600",
                placeholder: "Search emojis", oninput: searchEmojis,
                oncreate: v => v.dom.focus()
            }),
            m("div", { class: "space-y-0.5" },
                emojiResults.length > 0 ? emojiResults.map(o => emojiMenuButton(o)) : emojiCategories()
            )
        ]) : null
    ]);
}

// The picker panel WITHOUT its own trigger button, for hosts that open it from elsewhere (the chat
// overflow menu, 2026-12-23 — the picker moved there from the top menu). Renders nothing while closed;
// the host wraps it in a `relative` element where it should drop down. opts.below as above;
// opts.alignLeft anchors the panel's left edge to the host (the chat composer's tool row) instead of its right.
function renderEmojiPanel(opts) {
    opts = opts || {};
    if (!emojiOpen) return null;
    let place = opts.below ? "top-full mt-1" : "bottom-full mb-1";
    return m("div", {
        class: "absolute " + place + (opts.alignLeft ? " left-0" : " right-0") + " w-72 max-h-80 overflow-y-auto bg-white dark:bg-gray-800 border border-gray-200 dark:border-gray-700 rounded-lg shadow-lg z-50 p-2",
        "data-testid": "emoji-panel",
        onclick: e => e.stopPropagation()
    }, [
        m("input", {
            type: "text", class: "w-full px-2 py-1 text-sm border rounded mb-2 dark:bg-gray-900 dark:border-gray-600",
            placeholder: "Search emojis (click one to copy it)", oninput: searchEmojis,
            oncreate: v => v.dom.focus()
        }),
        m("div", { class: "space-y-0.5" },
            emojiResults.length > 0 ? emojiResults.map(o => emojiMenuButton(o)) : emojiCategories()
        )
    ]);
}

/// Open the picker programmatically. Deferred one tick so the click that triggered it (a menu item)
/// finishes bubbling to the document-level outside-click closer below before the panel is open.
function openEmojiPanel() {
    setTimeout(() => { emojiOpen = true; redraw(); }, 0);
}

// Close on outside click
if (typeof document !== 'undefined') {
    document.addEventListener('click', () => { if (emojiOpen) { emojiOpen = false; redraw(); } });
}

// ── Export ─────────────────────────────────────────────────────────

const emoji = {
    menuButton: renderEmojiButton,
    panel: renderEmojiPanel,
    open: openEmojiPanel,
    isOpen: () => emojiOpen,
    markdownEmojis,
    tooltipEmojis,
    findEmojis,
    findEmojiDesc,
    emojis: () => emojiDict,
    emojisDesc: () => emojiDesc,
    loadEmojiDict,
    exportEmojis,
    extractEmojis,
    stateVersion: () => stateVersion,
    component: {
        view: function(vnode) { return renderEmojiButton(vnode.attrs); }
    }
};

export { emoji };
export default emoji;
