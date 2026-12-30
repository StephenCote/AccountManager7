/**
 * GossipPanel — Memory gossip flyout for chat (ESM)
 * Lists the system character's memories with characters OTHER than the chat's user character
 * (POST /rest/memory/gossip with excludePairPersonId; Ux7 view/chat.js loadGossipResults). The pair's own
 * memories belong to the Memories panel. onInject receives the memory record; contextBlock() wraps it the way
 * Ux7 did, so it reaches the LLM as gossip context instead of as the user's own words.
 */
import m from 'mithril';
import { page } from '../core/pageClient.js';
import { applicationPath } from '../core/config.js';

let _visible = false;
let _results = [];
let _loading = false;
let _query = "";
let _onInject = null;

async function loadGossip(personId, opts) {
    if (!personId) return;
    _loading = true;
    m.redraw();

    try {
        let body = {
            personId: personId,
            query: opts.query || "*",
            limit: opts.limit || 10,
            threshold: opts.threshold || 0.5
        };
        if (opts.excludePairPersonId) body.excludePairPersonId = opts.excludePairPersonId;

        let result = await m.request({
            method: 'POST',
            url: applicationPath + "/rest/memory/gossip",
            withCredentials: true,
            body: body
        });

        _results = Array.isArray(result) ? result : (result && result.results ? result.results : []);
    } catch (e) {
        console.warn("[GossipPanel] loadGossip failed:", e);
        _results = [];
    }

    _loading = false;
    m.redraw();
}

const GossipPanel = {
    /// Ux7 getGossipFlyout: <mcp:context uri="am7://memory/<oid>" type="urn:am7:memory:gossip">summary|content</mcp:context>
    contextBlock: function(mem) {
        let text = (mem && (mem.summary || mem.content)) || "";
        return "<mcp:context uri=\"am7://memory/" + ((mem && mem.objectId) || "gossip") + "\" type=\"urn:am7:memory:gossip\">\n"
            + text + "\n</mcp:context>";
    },

    show: function(personId, opts, onInject) {
        _visible = true;
        _onInject = onInject || null;
        _query = (opts && opts.query) || "";
        loadGossip(personId, opts || {});
    },

    hide: function() {
        _visible = false;
        _results = [];
        _query = "";
        _onInject = null;
        m.redraw();
    },

    toggle: function(personId, opts, onInject) {
        if (_visible) GossipPanel.hide();
        else GossipPanel.show(personId, opts, onInject);
    },

    isVisible: function() { return _visible; },

    PanelView: {
        /// attrs.above: open upward from a left-side anchor (the chat composer's tool row) instead of
        /// dropping down from a right-side toolbar button.
        view: function(vnode) {
            if (!_visible) return null;
            let place = vnode.attrs && vnode.attrs.above ? "left-0 bottom-full mb-1" : "right-0 top-full mt-1";

            return m("div", { class: "absolute " + place + " w-80 max-h-96 overflow-y-auto bg-white dark:bg-gray-900 border border-gray-200 dark:border-gray-700 rounded-lg shadow-xl z-40" }, [
                // Header
                m("div", { class: "flex items-center justify-between px-3 py-2 border-b border-gray-200 dark:border-gray-700" }, [
                    m("span", { class: "text-sm font-semibold text-gray-700 dark:text-gray-200", title: "Memories from this character's other conversations. Click one to add it to your message as context." }, "Gossip: other conversations"),
                    m("button", {
                        /// type=button: the flyout renders inside the composer <form>; a default (submit) button sent the message on click.
                        type: "button",
                        class: "text-gray-400 hover:text-gray-600",
                        onclick: function() { GossipPanel.hide(); }
                    }, m("span", { class: "material-symbols-outlined", style: "font-size:18px" }, "close"))
                ]),
                // Results
                _loading
                    ? m("div", { class: "flex items-center justify-center py-6" }, [
                        m("span", { class: "material-symbols-outlined animate-spin text-blue-500", style: "font-size:20px" }, "progress_activity"),
                        m("span", { class: "ml-2 text-gray-500 text-xs" }, "Loading...")
                    ])
                    : _results.length === 0
                        ? m("div", { class: "text-center py-6 text-gray-400 text-xs", "data-testid": "gossip-empty" }, "No memories from other conversations")
                        : _results.map(function(item, idx) {
                            return m("button", {
                        /// type=button: the flyout renders inside the composer <form>; a default (submit) button sent the message on click.
                        type: "button",
                                key: idx,
                                "data-testid": "gossip-item",
                                class: "w-full text-left px-3 py-2 hover:bg-blue-50 dark:hover:bg-blue-900/20 border-b border-gray-100 dark:border-gray-800 text-xs",
                                onclick: function() {
                                    if (_onInject && (item.content || item.summary)) {
                                        _onInject(item);
                                    }
                                }
                            }, [
                                m("div", { class: "text-gray-800 dark:text-gray-200 line-clamp-2" }, item.content || item.text || "(empty)"),
                                item.score ? m("div", { class: "text-gray-400 mt-0.5" }, "Score: " + (item.score * 100).toFixed(0) + "%") : null
                            ]);
                        })
            ]);
        }
    }
};

export { GossipPanel };
export default GossipPanel;
