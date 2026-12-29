/**
 * quickChat — the top menu's "start a chat" box (components/topMenu.js).
 *
 * Same pattern as AnalysisManager: start() stores a pending request and routes to /chat; the chat view
 * (features/chat.js initChatView → executeQuickChat) creates an Open Chat + memoryChat session, attaches what was
 * captured here and sends the text as the first message.
 *
 * Kept dependency-light on purpose: topMenu is in the eager core bundle, the chat feature is a lazy chunk,
 * so nothing from chat/* (LLMConnector, ContextPanel, ...) may be imported here.
 */
import m from 'mithril';
import { page } from '../core/pageClient.js';

/// Model -> ContextPanel attach type for objects the quick chat may attach. Limited to what the Context
/// panel itself attaches as context (Document, Note — the PageIndex-eligible models) and Tag. Characters,
/// chat configs and prompt configs are deliberately absent: attaching those REBINDS the session's chatConfig
/// on the server (ChatService /context/attach systemCharacter case updates the chatConfig record), which
/// for a quick chat would edit the shared "Open Chat" config.
const QUICK_CHAT_ATTACH_TYPES = {
    "data.data": "context",
    "data.note": "context",
    "data.tag": "tag"
};

let pending = null;

function isSupported(schema) {
    return !!(schema && QUICK_CHAT_ATTACH_TYPES[schema]);
}

/**
 * What the quick chat would attach from the current page:
 *  - object view (/view/:type/:objectId) of a supported model → that object;
 *  - list view (/list, /plist) → the checked rows of a supported model (list rows may omit `schema`; the
 *    route's :type is the list's model).
 * Returns [{ schema, objectId, name, attachType }].
 */
function currentAttachments() {
    let route = m.route.get() || "";
    let type = m.route.param("type");
    let out = [];
    if (/^\/view\//.test(route)) {
        let oid = m.route.param("objectId");
        if (oid && isSupported(type)) {
            let ent = page.objectPage && page.objectPage.getEntity ? page.objectPage.getEntity() : null;
            let name = ent && ent.objectId === oid ? (ent.name || null) : null;
            out.push({ schema: type, objectId: oid, name: name, attachType: QUICK_CHAT_ATTACH_TYPES[type] });
        }
    } else if (/^\/p?list\//.test(route)) {
        let lv = page.components.listView;
        let sel = lv && lv.getSelected && !(lv.isPickerMode && lv.isPickerMode()) ? lv.getSelected() : [];
        for (let o of sel || []) {
            let schema = o.schema || type;
            if (o && o.objectId && isSupported(schema)) {
                out.push({ schema: schema, objectId: o.objectId, name: o.name || null, attachType: QUICK_CHAT_ATTACH_TYPES[schema] });
            }
        }
    }
    return out;
}

/// Short placeholder text describing what would be attached, e.g. "2 selected items".
function describeAttachments(list) {
    if (!list || !list.length) return null;
    if (list.length === 1) return list[0].name ? "\"" + list[0].name + "\"" : "this " + (list[0].schema === "data.note" ? "note" : list[0].schema === "data.tag" ? "tag" : "document");
    return list.length + " selected items";
}

const quickChat = {
    attachTypes: QUICK_CHAT_ATTACH_TYPES,
    currentAttachments: currentAttachments,
    describeAttachments: describeAttachments,

    /// Queue a quick chat and switch to the chat view.
    start: function(text, attachments) {
        if (!text || !text.trim()) return false;
        pending = { text: text.trim(), attachments: attachments || [] };
        if (m.route.get() !== "/chat") m.route.set("/chat");
        else m.redraw();
        return true;
    },
    /// The chat view takes the pending request exactly once.
    take: function() { let p = pending; pending = null; return p; },
    peek: function() { return pending; },
    clear: function() { pending = null; }
};

export { quickChat, QUICK_CHAT_ATTACH_TYPES };
export default quickChat;
