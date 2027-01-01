/**
 * ContextPanel — Session context bindings display and management (ESM port)
 * Shows chatConfig, promptConfig, characters, and context objects for current session.
 * Supports attach/detach via REST and drag-and-drop.
 */
import m from 'mithril';
import { page } from '../core/pageClient.js';
import { am7model } from '../core/model.js';
import { applicationPath } from '../core/config.js';
import { ObjectPicker } from '../components/picker.js';
import { FileUpload } from '../components/fileUpload.js';
import { am7client } from '../core/am7client.js';
import { rebuildEmbeddings } from '../workflows/vectorize.js';

let _contextData = null;
let _reembedBusy = {};   // objectId -> true while a Rebuild Embeddings call is in flight
let _sessionId = null;
let _loading = false;
let _expanded = false;
let _onContextChange = null;
let _summarizePoller = null;
let _summarizePollCount = 0;
let _maxSummarizePollCount = 60;

// ── PageIndex per attachment ─────────────────────────────────────────
// Attaching a document only embeds it (and summarizes it); a PageIndex is a separate, LLM-built tree
// (PageIndexUtil.createPageIndex) and is only used for a turn when the chat config's usePageIndex is on
// (ChatUtil.getDataCitations). Each eligible attachment row shows whether it has one and offers Build.
let _piCounts = {};      // objectId -> node count (0 = not built); absent = not loaded yet
let _piLoading = {};     // objectId -> true while GET /pageIndex/count is in flight
let _usePageIndex = null; // the session config's usePageIndex (null = not known yet)
let _piWorkflow = null;  // workflows/pageIndex.js, loaded on first need (dynamic: avoids an import cycle)

function pageIndexEligible(schema) {
    let mdl = schema ? am7model.getModel(schema) : null;
    return !!(mdl && mdl.pageIndex === true);
}

function piWorkflow() {
    if (!_piWorkflow) {
        import('../workflows/pageIndex.js').then(mod => { _piWorkflow = mod; m.redraw(); }).catch(() => {});
    }
    return _piWorkflow;
}

async function loadPageIndexCount(schema, objectId) {
    if (!objectId || _piLoading[objectId]) return;
    _piLoading[objectId] = true;
    try {
        let n = await m.request({
            method: 'GET',
            url: applicationPath + "/rest/pageIndex/count/" + schema + "/" + objectId,
            withCredentials: true,
            background: true
        });
        _piCounts[objectId] = (typeof n === "number") ? n : (parseInt(n, 10) || 0);
    } catch (e) {
        console.warn("[ContextPanel] PageIndex count failed for " + objectId, e);
        _piCounts[objectId] = 0;
    }
    delete _piLoading[objectId];
    m.redraw();
}

async function buildAttachmentPageIndex(schema, objectId, name) {
    let wf = _piWorkflow || await import('../workflows/pageIndex.js');
    _piWorkflow = wf;
    if (wf.activeBuild(schema, objectId)) { wf.stopPageIndex(schema, objectId); return; }
    let rebuild = (_piCounts[objectId] || 0) > 0;
    let ok = await page.components.dialog.confirm({
        title: (rebuild ? "Rebuild" : "Build") + " PageIndex",
        message: (rebuild ? "Rebuild" : "Build") + " the PageIndex for \u201C" + (name || objectId) + "\u201D? It calls the LLM to outline and summarize the document, which can take minutes for a long one. You can stop it from the progress message; stopping keeps any existing index."
            + (_usePageIndex === false ? " Note: this chat's config has \u201CUse PageIndex\u201D off, so the index is not used here until that is turned on." : ""),
        confirmLabel: rebuild ? "Rebuild" : "Build",
        confirmIcon: "account_tree"
    });
    if (!ok) return;
    await wf.runWithToast(schema, objectId, "PageIndex built for " + (name || "the document"));
    delete _piCounts[objectId];
    loadPageIndexCount(schema, objectId);
}

/** Pure: how an attachment's PageIndex state reads (exported for tests). */
function pageIndexState(count, usePageIndex, building) {
    if (building) return { key: "building", icon: "progress_activity", cls: "text-blue-500 animate-spin", title: "Building PageIndex \u2014 click to stop" };
    if (count === undefined) return { key: "loading", icon: "account_tree", cls: "text-gray-300 dark:text-gray-600", title: "Checking PageIndex\u2026" };
    if (count > 0 && usePageIndex) return { key: "used", icon: "account_tree", cls: "text-green-600 dark:text-green-400", title: "PageIndex built (" + count + " nodes) and used by this chat. Click to rebuild." };
    if (count > 0) return { key: "unused", icon: "account_tree", cls: "text-amber-500", title: "PageIndex built (" + count + " nodes) but not used: this chat's config has \u201CUse PageIndex\u201D off. Click to rebuild." };
    return { key: "none", icon: "account_tree", cls: "text-gray-400 opacity-60 hover:opacity-100", title: "No PageIndex \u2014 this document is searched by embeddings only. Click to build one (uses the LLM)." };
}

function pageIndexButton(schema, ref, name) {
    if (!pageIndexEligible(schema) || !ref.objectId) return "";
    let oid = ref.objectId;
    if (_piCounts[oid] === undefined) loadPageIndexCount(schema, oid);
    let wf = piWorkflow();
    let build = wf ? wf.activeBuild(schema, oid) : null;
    let st = pageIndexState(_piCounts[oid], _usePageIndex === true, !!build);
    let title = build ? wf.describeProgress(build.job) + " \u2014 click to stop" : st.title;
    return m("button", {
        class: "p-0.5 rounded hover:bg-gray-200 dark:hover:bg-gray-600 ml-1",
        title: title,
        "data-testid": "ctx-pageindex-" + oid,
        "data-pageindex": st.key,
        onclick: e => { e.stopPropagation(); buildAttachmentPageIndex(schema, oid, name); }
    }, m("span", { class: "material-symbols-outlined " + st.cls, style: "font-size: 16px;" }, st.icon));
}

async function loadContext(sessionId) {
    if (!sessionId || _loading) return;
    _loading = true;
    _sessionId = sessionId;
    try {
        let resp = await m.request({
            method: 'GET',
            url: applicationPath + "/rest/chat/context/" + sessionId,
            withCredentials: true,
            extract: function(xhr) {
                if (xhr.status !== 200 || !xhr.responseText) return {};
                try { return JSON.parse(xhr.responseText); } catch(e) { return {}; }
            }
        });
        _contextData = resp && Object.keys(resp).length > 0 ? resp : null;
        if (_contextData && _contextData.summarizing) {
            startSummarizePoller();
        } else {
            stopSummarizePoller();
        }
        if (_onContextChange) _onContextChange(_contextData);
    } catch (e) {
        console.warn("[ContextPanel] Failed to load context:", e);
        _contextData = null;
    }
    _loading = false;
    m.redraw();
}

async function attach(attachType, objectId, objectType) {
    if (!_sessionId) return;
    try {
        let body = { sessionId: _sessionId, attachType, objectId };
        if (objectType) body.objectType = objectType;
        let result = await m.request({
            method: 'POST',
            url: applicationPath + "/rest/chat/context/attach",
            withCredentials: true,
            body
        });
        await loadContext(_sessionId);
        if (result && result.summarizing) startSummarizePoller();
        if (_onContextChange) _onContextChange(_contextData);
    } catch (e) {
        console.error("[ContextPanel] attach failed:", e);
    }
}

/**
 * Attach several objects in one go (multi-select in the attach picker). Sequential on purpose: each attach
 * re-persists the session's contextRefs list, so parallel posts race and the last write drops the others.
 * One context reload at the end. Returns {attached, failed}.
 */
async function attachMany(entries) {
    let out = { attached: 0, failed: 0 };
    if (!_sessionId || !entries || !entries.length) return out;
    let sessionId = _sessionId;
    let summarizing = false;
    for (let e of entries) {
        let body = { sessionId: sessionId, attachType: e.attachType, objectId: e.objectId };
        if (e.objectType) body.objectType = e.objectType;
        try {
            let result = await m.request({ method: 'POST', url: applicationPath + "/rest/chat/context/attach", withCredentials: true, body });
            if (result && result.summarizing) summarizing = true;
            out.attached++;
        } catch (err) {
            out.failed++;
            console.error("[ContextPanel] attach failed for " + (e.objectType || e.attachType) + " " + e.objectId, err);
        }
    }
    if (out.failed) page.toast("warn", out.failed + " of " + entries.length + " attachment(s) could not be attached.");
    if (_sessionId === sessionId) {
        await loadContext(sessionId);
        if (summarizing) startSummarizePoller();
        if (_onContextChange) _onContextChange(_contextData);
    }
    return out;
}

async function detach(detachType, objectId) {
    if (!_sessionId) return;
    try {
        let body = { sessionId: _sessionId, detachType };
        if (objectId) body.objectId = objectId;
        await m.request({
            method: 'POST',
            url: applicationPath + "/rest/chat/context/detach",
            withCredentials: true,
            body
        });
        await loadContext(_sessionId);
        if (_onContextChange) _onContextChange(_contextData);
    } catch (e) {
        console.error("[ContextPanel] detach failed:", e);
    }
}

function startSummarizePoller() {
    if (_summarizePoller) return;
    _summarizePollCount = 0;
    _summarizePoller = setInterval(function() {
        _summarizePollCount++;
        if (_summarizePollCount >= _maxSummarizePollCount) {
            stopSummarizePoller();
            return;
        }
        if (_sessionId) loadContext(_sessionId);
    }, 3000);
}

function stopSummarizePoller() {
    if (_summarizePoller) {
        clearInterval(_summarizePoller);
        _summarizePoller = null;
        _summarizePollCount = 0;
    }
}

function handleDrop(e) {
    e.preventDefault();
    if (!_sessionId) return;

    // Native file drop — upload and attach
    if (e.dataTransfer && e.dataTransfer.files && e.dataTransfer.files.length > 0) {
        let file = e.dataTransfer.files[0];
        let userHome = am7client.currentUser ? am7client.currentUser.homeDirectory : null;
        let uploadPath = userHome ? userHome.path + "/Chat/Attachments" : "~/Chat/Attachments";
        FileUpload.upload(file, {
            groupPath: uploadPath,
            name: file.name,
            onComplete: handleFileUpload
        }).catch(function(err) { console.warn("[ContextPanel] File upload failed:", err); });
        return;
    }

    // Internal DnD system (objects from list/navigator)
    let dnd = page.components.dnd;
    if (!dnd || !dnd.workingSet || dnd.workingSet.length === 0) return;
    let item = dnd.workingSet[0];
    let schema = item.schema || item[am7model.jsonModelKey];
    let oid = item.objectId;
    if (!schema || !oid) return;

    if (schema === "olio.llm.chatConfig") attach("chatConfig", oid);
    else if (schema === "olio.llm.promptConfig") attach("promptConfig", oid);
    // A dropped character is an object reference for introspection/analysis (described in context each
    // turn), not a persona — the persona is set on the Characters tab.
    else if (schema === "data.tag") attach("tag", oid);
    else attach("context", oid, schema);
}

function getBindingCount() {
    if (!_contextData) return 0;
    let count = 0;
    if (_contextData.chatConfig) count++;
    if (_contextData.promptConfig) count++;
    if (_contextData.systemCharacter) count++;
    if (_contextData.userCharacter) count++;
    if (_contextData.contextRefs && _contextData.contextRefs.length > 0) {
        count += _contextData.contextRefs.length;
    } else if (_contextData.context) {
        count++;
    }
    return count;
}

function refSchemaIcon(schema) {
    if (!schema) return "link";
    if (schema === "data.tag") return "label";
    if (schema.indexOf("charPerson") !== -1) return "person";
    if (schema.indexOf("data.") === 0) return "description";
    return "link";
}

function refSchemaLabel(schema) {
    if (!schema) return "Object";
    if (schema === "data.tag") return "Tag";
    if (schema.indexOf("charPerson") !== -1) return "Character";
    if (schema.indexOf("data.data") !== -1) return "Document";
    let parts = schema.split(".");
    return parts[parts.length - 1].charAt(0).toUpperCase() + parts[parts.length - 1].slice(1);
}

function schemaIcon(label) {
    if (label === "Config") return "settings";
    if (label === "Prompt") return "description";
    if (label.indexOf("Char") !== -1) return "person";
    return "link";
}

function contextRowView(label, data, detachType, detachObjectId) {
    if (!data) return "";
    return m("div", { class: "flex items-center justify-between text-xs py-0.5" }, [
        m("span", { class: "flex items-center text-gray-400 truncate flex-1 min-w-0", title: data.name || "" }, [
            m("span", { class: "material-symbols-outlined mr-1", style: "font-size: 14px;" }, schemaIcon(label)),
            label + ": " + (data.name || data.objectId || "\u2014")
        ]),
        detachType ? m("button", {
            class: "ml-1 flex-shrink-0 p-0.5 rounded hover:bg-gray-200 dark:hover:bg-gray-600",
            title: "Detach " + label,
            onclick: e => { e.stopPropagation(); detach(detachType, detachObjectId); }
        }, m("span", { class: "material-symbols-outlined", style: "font-size: 16px;" }, "link_off")) : ""
    ]);
}

/// Summarization phase text and the stop / re-summarize controls live in the chat's LLM Debug drawer
/// (chat/LLMDebugPanel.js SessionView), which calls cancelSummarize / retrySummarize below via
/// ContextPanel.cancelSummarize / ContextPanel.retrySummarize. This panel keeps only a compact indicator.
function cancelSummarize(objectId) {
    if (!_sessionId) return;
    m.request({
        method: 'POST',
        url: applicationPath + "/rest/chat/summarize/cancel",
        withCredentials: true,
        body: { sessionId: _sessionId, objectId }
    }).then(() => { if (_sessionId) loadContext(_sessionId); })
      .catch(e => console.warn("[ContextPanel] cancel summarize failed:", e));
}

function retrySummarize(objectId) {
    if (!_sessionId) return;
    m.request({
        method: 'POST',
        url: applicationPath + "/rest/chat/summarize/retry",
        withCredentials: true,
        body: { sessionId: _sessionId, objectId }
    }).then(result => {
        if (result && result.started) startSummarizePoller();
        if (_sessionId) loadContext(_sessionId);
    }).catch(e => console.warn("[ContextPanel] retry summarize failed:", e));
}

function contextRefRowView(ref) {
    if (!ref) return "";
    let rSchema = ref.refSchema || ref.schema;
    let icon = refSchemaIcon(rSchema);
    let label = refSchemaLabel(rSchema);
    let displayName = ref.name || ref.objectId || "\u2014";
    let detachType = rSchema === "data.tag" ? "tag" : "context";
    let isSummarizing = ref.summarizing === true;

    return m("div", { class: "flex items-center justify-between text-xs py-0.5" }, [
        m("span", { class: "flex items-center truncate flex-1 min-w-0" + (isSummarizing ? " text-yellow-400" : " text-gray-400") }, [
            isSummarizing
                ? m("span", { class: "material-symbols-outlined mr-1 animate-spin", style: "font-size: 14px;" }, "progress_activity")
                : m("span", { class: "material-symbols-outlined mr-1", style: "font-size: 14px;" }, icon),
            label + ": " + displayName
        ]),
        m("span", { class: "flex items-center flex-shrink-0" }, [
            pageIndexButton(rSchema, ref, ref.name),
            // Rebuild this attachment's embeddings (WORD/500, the same shape attach uses). Attach only
            // vectorizes an object with NO vectors, so an edited document needs this to stop answering
            // from its old content. Tags carry no text content, so they get no button.
            (detachType === "context" && rSchema && ref.objectId) ? m("button", {
                class: "p-0.5 rounded hover:bg-gray-200 dark:hover:bg-gray-600 ml-1 disabled:opacity-50",
                title: "Rebuild embeddings from the current content",
                "data-testid": "ctx-reembed-" + ref.objectId,
                disabled: !!_reembedBusy[ref.objectId],
                onclick: async e => {
                    e.stopPropagation();
                    _reembedBusy[ref.objectId] = true;
                    m.redraw();
                    try {
                        await rebuildEmbeddings(rSchema, ref.objectId, "WORD", 500);
                    } finally {
                        delete _reembedBusy[ref.objectId];
                        m.redraw();
                    }
                }
            }, m("span", { class: "material-symbols-outlined" + (_reembedBusy[ref.objectId] ? " animate-spin" : ""), style: "font-size: 16px;" },
                _reembedBusy[ref.objectId] ? "progress_activity" : "hub")) : "",
            m("button", {
                class: "p-0.5 rounded hover:bg-gray-200 dark:hover:bg-gray-600 ml-1",
                title: "Detach " + label,
                onclick: e => { e.stopPropagation(); detach(detachType, ref.objectId); }
            }, m("span", { class: "material-symbols-outlined", style: "font-size: 16px;" }, "link_off"))
        ])
    ]);
}

// ── Attach UI ────────────────────────────────────────────────────────

let _attachMenuOpen = false;
let _uploadMode = false;

let _attachTypes = [
    { label: "Upload File", icon: "cloud_upload", type: "upload", attachType: "upload" },
    { label: "Document", icon: "description", type: "data.data", attachType: "context" },
    // PageIndex-eligible content (modelDef.js `pageIndex: true`) — attaching rides the same
    // contextRefs flow as Document; the chatConfig's usePageIndex flag decides whether the
    // backend also pulls PageIndex-ranked leaves for whichever of these are already built.
    { label: "Note", icon: "note", type: "data.note", attachType: "context" },
    { label: "Tag", icon: "label", type: "data.tag", attachType: "tag" },
    { label: "Character", icon: "person", type: "olio.charPerson", attachType: "context" },
    // A session has one chat config and one prompt config; those two pickers stay single-select.
    { label: "Chat Config", icon: "settings", type: "olio.llm.chatConfig", attachType: "chatConfig", single: true },
    { label: "Prompt Config", icon: "edit_note", type: "olio.llm.promptConfig", attachType: "promptConfig", single: true }
];

function openAttachPicker(attachDef) {
    _attachMenuOpen = false;
    if (attachDef.attachType === "upload") {
        _uploadMode = true;
        m.redraw();
        return;
    }
    let multi = !attachDef.single;
    ObjectPicker.open({
        type: attachDef.type,
        title: "Attach " + attachDef.label,
        // Documents, notes, tags and characters: every checked row is attached (was: the first one only).
        multiSelect: multi,
        onSelect: function(picked) {
            let items = (Array.isArray(picked) ? picked : [picked]).filter(function(it) { return it && it.objectId; });
            let aType = attachDef.attachType;
            let entries = items.map(function(item) {
                let e = { attachType: aType, objectId: item.objectId };
                if (aType === "context") e.objectType = item[am7model.jsonModelKey] || item.schema || attachDef.type;
                return e;
            });
            if (!entries.length) return;
            if (entries.length === 1) attach(entries[0].attachType, entries[0].objectId, entries[0].objectType);
            else attachMany(entries);
        }
    }).catch(function(err) {
        console.error("[ContextPanel] Picker open failed:", err);
    });
    m.redraw();
}

async function handleFileUpload(result) {
    _uploadMode = false;
    if (result && result.objectId) {
        await attach("context", result.objectId, result[am7model.jsonModelKey] || "data.data");
    }
    m.redraw();
}

function attachMenuView() {
    if (!_sessionId) return null;

    // File upload zone (shown when Upload File is selected)
    if (_uploadMode) {
        let userHome = am7client.currentUser ? am7client.currentUser.homeDirectory : null;
        let uploadPath = userHome ? userHome.path + "/Chat/Attachments" : "~/Chat/Attachments";
        return m("div", { class: "px-2 py-1.5 border-b border-gray-200 dark:border-gray-700" }, [
            m("div", { class: "flex items-center justify-between mb-1" }, [
                m("span", { class: "text-xs font-medium text-gray-600 dark:text-gray-300" }, "Upload File"),
                m("button", {
                    class: "text-xs text-gray-400 hover:text-gray-600",
                    onclick: function() { _uploadMode = false; }
                }, "Cancel")
            ]),
            m(FileUpload.View, {
                groupPath: uploadPath,
                onComplete: handleFileUpload
            })
        ]);
    }

    return m("div", { class: "px-2 py-1.5 border-b border-gray-200 dark:border-gray-700" }, [
        m("div", { class: "flex items-center gap-1" }, [
            m("button", {
                class: "flex-1 flex items-center justify-center gap-1 px-2 py-1 rounded text-xs bg-blue-600 text-white hover:bg-blue-500",
                "data-testid": "context-attach",
                onclick: function() { _attachMenuOpen = !_attachMenuOpen; }
            }, [
                m("span", { class: "material-symbols-outlined", style: "font-size: 14px;" }, "attach_file"),
                "Attach"
            ]),
            m("span", { class: "text-xs text-gray-400 italic" }, "or drag & drop")
        ]),
        _attachMenuOpen ? m("div", { class: "mt-1.5 space-y-0.5" }, _attachTypes.map(function(t) {
            return m("button", {
                class: "w-full flex items-center gap-2 px-2 py-1 text-xs rounded hover:bg-gray-100 dark:hover:bg-gray-700 text-gray-700 dark:text-gray-300",
                "data-testid": "context-attach-" + t.type,
                onclick: function() { openAttachPicker(t); }
            }, [
                m("span", { class: "material-symbols-outlined text-gray-400", style: "font-size: 14px;" }, t.icon),
                t.label
            ]);
        })) : null
    ]);
}

function panelContentView() {
    if (_loading && !_contextData) return m("div", { class: "text-xs text-gray-500 px-2 py-1" }, "Loading...");
    if (!_contextData) return m("div", { class: "text-xs text-gray-500 px-2 py-1" }, "No session selected");

    let rows = [];

    if (_contextData.summarizing) {
        /// Stop ends the whole summarization job (remaining chunks and the reduce phase), not just the current LLM
        /// call; nothing partial is saved (ChatUtil.createSummary), so the document is summarized again on a later attach.
        rows.push(m("div", { class: "flex items-center gap-2 text-xs text-yellow-500 italic px-1 mb-1", "data-context-summarizing": "1" }, [
            m("span", { class: "flex-1" }, "Summarizing…"),
            m("button", {
                type: "button",
                class: "not-italic px-2 py-0.5 rounded border border-red-300 text-red-600 hover:bg-red-50 dark:border-red-800 dark:text-red-400 dark:hover:bg-red-900/30",
                title: "Stop summarizing (cancels the remaining chunks; nothing partial is saved)",
                "data-testid": "context-stop-summarize",
                onclick: function() { cancelSummarize(null); }
            }, "Stop")
        ]));
    }

    if (_contextData.chatConfig) {
        rows.push(contextRowView("Config", _contextData.chatConfig, null));
    }
    if (_contextData.promptConfig) rows.push(contextRowView("Prompt", _contextData.promptConfig, null));
    if (_contextData.systemCharacter) rows.push(contextRowView("System Char", _contextData.systemCharacter, null));
    if (_contextData.userCharacter) rows.push(contextRowView("User Char", _contextData.userCharacter, null));

    if (_contextData.contextRefs && _contextData.contextRefs.length > 0) {
        _contextData.contextRefs.forEach(ref => rows.push(contextRefRowView(ref)));
    } else if (_contextData.context) {
        let ctx = _contextData.context;
        rows.push(contextRowView("Context (" + (ctx.type || ctx.refSchema || "object") + ")", ctx, "context"));
    }

    if (rows.length === 0) rows.push(m("div", { class: "text-xs text-gray-500" }, "No bindings"));

    return m("div", { class: "px-2 py-1 space-y-0.5" }, rows);
}

const ContextPanel = {
    load: sessionId => { if (sessionId !== _sessionId || !_contextData) loadContext(sessionId); },
    refresh: () => { if (_sessionId) loadContext(_sessionId); },
    getData: () => _contextData,
    getSessionId: () => _sessionId,
    onContextChange: fn => { _onContextChange = fn; },
    attach,
    attachMany,
    detach,
    /** The session config's usePageIndex, so attachment rows can say whether a built index is used. */
    setUsePageIndex: v => { _usePageIndex = (v === true); },
    pageIndexState,
    /** Stop one summarization (objectId) or all for this session (null). Driven from the LLM Debug drawer. */
    cancelSummarize,
    /** Re-run summarization for one attached context object. Driven from the LLM Debug drawer. */
    retrySummarize,
    toggle: () => { _expanded = !_expanded; },
    isExpanded: () => _expanded,
    clear: () => { _contextData = null; _sessionId = null; _piCounts = {}; _usePageIndex = null; stopSummarizePoller(); },

    PanelView: {
        view: function() {
            let count = getBindingCount();
            let isSummarizing = _contextData && _contextData.summarizing;
            return m("div", {
                class: "flex flex-col h-full",
                ondragover: e => e.preventDefault(),
                ondrop: handleDrop
            }, [
                // Header
                m("div", { class: "flex items-center justify-between px-2 py-1.5 border-b border-gray-200 dark:border-gray-700" }, [
                    m("span", { class: "flex items-center text-xs font-semibold text-gray-700 dark:text-gray-200" }, [
                        isSummarizing
                            ? m("span", { class: "material-symbols-outlined animate-spin mr-1 text-yellow-400", style: "font-size: 16px;" }, "progress_activity")
                            : m("span", { class: "material-symbols-outlined mr-1 text-gray-400", style: "font-size: 16px;" }, "link"),
                        "Context",
                        count > 0 ? m("span", { class: "ml-1 px-1.5 py-0.5 rounded-full bg-blue-100 dark:bg-blue-900 text-blue-600 dark:text-blue-400 text-xs" }, count) : null
                    ])
                ]),
                // Attach UI
                attachMenuView(),
                // Bindings list
                m("div", { class: "flex-1 overflow-y-auto" }, [
                    panelContentView()
                ])
            ]);
        }
    }
};

export { ContextPanel };
export default ContextPanel;
