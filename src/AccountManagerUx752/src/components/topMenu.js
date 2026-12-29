import m from 'mithril';
import { am7client } from '../core/am7client.js';
import { applicationPath } from '../core/config.js';
import { page } from '../core/pageClient.js';
import { getMenuItems, isMenuItemVisible, isEnabled } from '../features.js';
import { notificationButton } from './notifications.js';
import { quickChat } from '../chat/quickChat.js';
import { llmActivity } from '../core/llmActivity.js';

// The emoji picker that sat here (beside the profile menu, as in Ux7) moved into the chat's "More chat
// actions" overflow on 2026-12-23 (features/chat.js chatOverflowItems) — it copies an emoji to the
// clipboard, which is mostly useful while composing a chat message.

// router.js NavGuard skips redraws of the nav subtree (which contains this menu) unless something it
// watches changed. Top-menu state that changes without a route change must show up here, or it never
// renders. The quick-chat icon's LLM-activity pulse (core/llmActivity.js) is the one thing that does.
function menuVersion() {
    return 'llm' + llmActivity.version();
}

function toggleDarkMode() {
    let html = document.documentElement;
    if (html.classList.contains('dark')) {
        html.classList.remove('dark');
        html.classList.add('light');
        localStorage.setItem('am7.theme', 'light');
    } else {
        html.classList.remove('light');
        html.classList.add('dark');
        localStorage.setItem('am7.theme', 'dark');
    }
}

let densityModes = ['', 'density-compact', 'density-comfortable'];
let densityIndex = 0;

function toggleDensity() {
    let html = document.documentElement;
    densityModes.forEach(function (c) { if (c) html.classList.remove(c); });
    densityIndex = (densityIndex + 1) % densityModes.length;
    if (densityModes[densityIndex]) html.classList.add(densityModes[densityIndex]);
    localStorage.setItem('am7.density', densityIndex);
}

function initTheme() {
    let saved = localStorage.getItem('am7.theme');
    if (saved === 'dark') {
        document.documentElement.classList.remove('light');
        document.documentElement.classList.add('dark');
    }
    let savedDensity = parseInt(localStorage.getItem('am7.density') || '0');
    if (savedDensity > 0 && savedDensity < densityModes.length) {
        densityIndex = savedDensity;
        document.documentElement.classList.add(densityModes[densityIndex]);
    }
}

const QUICK_CHAT_PLACEHOLDER = "Start a chat…";

/// The chat icon at the front of the quick chat box: opens the chat view, and pulses while one of this
/// browser's chat replies is pending or streaming (core/llmActivity.js) — including after leaving /chat.
function quickChatIcon() {
    let busy = llmActivity.isActive();
    let label = busy ? 'Chat is running \u2014 open chat' : 'Open chat';
    return m('button', {
        type: 'button',
        class: 'flex items-center justify-center -ml-1 p-0.5 rounded-full hover:bg-gray-200 dark:hover:bg-gray-700 '
            + (busy ? 'text-blue-500 animate-pulse' : 'text-gray-400 hover:text-gray-600 dark:hover:text-gray-200'),
        title: label,
        'aria-label': label,
        'data-testid': 'quick-chat-open',
        'data-llm-active': busy ? 'true' : 'false',
        onclick: function (e) { e.preventDefault(); m.route.set('/chat'); }
    }, m('span', { class: 'material-symbols-outlined', style: 'font-size:18px', 'aria-hidden': 'true' }, 'chat'));
}

/// The quick chat box: type and press Enter to start an Open Chat (memoryChat template) session in /chat with this text as the
/// first message, attaching the object being viewed or the checked list rows when they are a supported type
/// (chat/quickChat.js). Uncontrolled, and its attachment hint is written to the DOM on focus, so typing never
/// needs a nav redraw (router.js NavGuard); only the icon pulse does, via menuVersion(). Hidden in the chat view itself and when the chat feature is off.
function quickChatBox() {
    if (!isEnabled('chat') || /^\/chat(\/|$)/.test(m.route.get() || '')) return null;
    function hint(el) {
        let what = quickChat.describeAttachments(quickChat.currentAttachments());
        el.placeholder = what ? "Chat about " + what + "…" : QUICK_CHAT_PLACEHOLDER;
        el.title = what ? "Press Enter to start a new chat with " + what + " attached" : "Press Enter to start a new chat";
    }
    return m("form", {
        class: "hidden md:flex items-center gap-1.5 h-9 px-3 mr-1 rounded-full border border-gray-300 dark:border-gray-600 bg-gray-50 dark:bg-gray-800 focus-within:border-blue-500 focus-within:ring-1 focus-within:ring-blue-500",
        role: "search",
        "data-testid": "quick-chat",
        onsubmit: function (e) {
            e.preventDefault();
            let input = e.target.querySelector("input");
            if (!input || !input.value.trim()) return;
            let text = input.value;
            let attachments = quickChat.currentAttachments();
            input.value = "";
            input.blur();
            quickChat.start(text, attachments);
        }
    }, [
        quickChatIcon(),
        m("input", {
            type: "text",
            name: "quickchat",
            class: "w-44 lg:w-64 bg-transparent border-0 outline-none focus:ring-0 text-sm text-gray-800 dark:text-gray-100 placeholder-gray-400 p-0",
            placeholder: QUICK_CHAT_PLACEHOLDER,
            'aria-label': "Start a chat",
            autocomplete: "off",
            onfocus: function (e) { hint(e.target); },
            onkeydown: function (e) {
                if (e.key === "Escape") { e.target.value = ""; e.target.blur(); }
            }
        })
    ]);
}

function profileImage(userName) {
    let profilePath = null;
    if (page.user) {
        profilePath = am7client.getAttributeValue(page.user, "v1-profile-path", null);
    }
    if (profilePath) {
        return m("div", { class: "flex items-center gap-1 mx-2" }, [
            m("img", {
                src: applicationPath + "/thumbnail/" + profilePath + "/48x48",
                class: "w-8 h-8 rounded-full object-cover",
                onerror: function (e) { e.target.style.display = 'none'; }
            }),
            m("span", { class: "text-sm text-gray-500 dark:text-gray-400" }, userName)
        ]);
    }
    // Fallback: initials circle or generic icon
    let initials = userName ? userName.charAt(0).toUpperCase() : '?';
    return m("div", { class: "flex items-center gap-1 mx-2" }, [
        m("div", {
            class: "w-8 h-8 rounded-full bg-gray-300 dark:bg-gray-600 flex items-center justify-center text-sm font-medium text-gray-700 dark:text-gray-200"
        }, initials),
        m("span", { class: "text-sm text-gray-500 dark:text-gray-400" }, userName)
    ]);
}

const topMenu = {
    oninit: function () {
        initTheme();
    },
    view: function () {
        let userName = page.user ? page.user.name : '';
        let menuCtx = { roles: page.context().roles, devMode: page.devMode };
        let featureButtons = getMenuItems('top')
            .filter(function (mi) { return isMenuItemVisible(mi, menuCtx); })
            .map(function (mi) {
                return m("button", {
                    class: "menu-button",
                    onclick: function () { m.route.set(mi.route); },
                    title: mi.label,
                    'aria-label': mi.label
                }, m("span", { class: "material-symbols-outlined", 'aria-hidden': 'true' }, mi.icon));
            });
        return m("div", { class: "flex items-center gap-2", role: "toolbar", 'aria-label': "Main toolbar" }, [
            quickChatBox(),
            m("button", {
                class: "menu-button",
                onclick: function () { m.route.set("/main"); },
                title: "Home",
                'aria-label': "Home"
            }, m("span", { class: "material-symbols-outlined", 'aria-hidden': 'true' }, "home")),
            m("button", {
                class: "menu-button" + (/^\/app(\/|$)/.test(m.route.get() || '') ? " active" : ""),
                onclick: function () { m.route.set("/app"); },
                title: "App Panel",
                'aria-label': "App Panel",
                'data-top': "app"
            }, m("span", { class: "material-symbols-outlined", 'aria-hidden': 'true' }, "apps")),
            m("button", {
                class: "menu-button",
                onclick: toggleDarkMode,
                title: "Toggle dark mode",
                'aria-label': "Toggle dark mode"
            }, m("span", { class: "material-symbols-outlined", 'aria-hidden': 'true' }, "dark_mode")),
            m("button", {
                class: "menu-button" + (densityIndex ? " active" : ""),
                onclick: toggleDensity,
                title: "Toggle density: " + (densityModes[densityIndex] || "normal"),
                'aria-label': "Toggle density: " + (densityModes[densityIndex] || "normal")
            }, m("span", { class: "material-symbols-outlined", 'aria-hidden': 'true' }, "density_small")),
            ...featureButtons,
            m(notificationButton),
            profileImage(userName),
            m("button", {
                class: "menu-button",
                onclick: function () {
                    am7client.clearCache(0, false);
                    page.toast("info", "Cache cleared");
                },
                title: "Clear cache",
                'aria-label': "Clear cache"
            }, m("span", { class: "material-symbols-outlined", 'aria-hidden': 'true' }, "cached")),
            m("button", {
                class: "menu-button",
                onclick: function () { page.logout(); },
                title: "Logout",
                'aria-label': "Logout"
            }, m("span", { class: "material-symbols-outlined", 'aria-hidden': 'true' }, "logout"))
        ]);
    }
};

export { topMenu, toggleDarkMode, initTheme, menuVersion };
export default topMenu;
