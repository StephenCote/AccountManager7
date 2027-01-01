/**
 * MemoryPanel — Memory browsing, search, creation, and extraction sidebar (ESM port)
 * Shows memory state for current character pair or individual character.
 * Supports view modes: pair, systemChar, userChar.
 */
import m from 'mithril';
import { page } from '../core/pageClient.js';
import { am7client } from '../core/am7client.js';
import { applicationPath } from '../core/config.js';
import { LLMConnector } from './LLMConnector.js';
import { normalizeTimeline, repliesAgoLabel, typeGroupClass, typeLabel, outcomeLabel } from './chatTimeline.js';

// ── State ────────────────────────────────────────────────────────────

let _memories = null;
let _loading = false;
let _expanded = false;
let _filterText = "";
let _systemCharId = null;
let _userCharId = null;
let _creating = false;
let _extracting = false;
let _createContent = "";
let _createSummary = "";
let _createType = "NOTE";
let _createImportance = 5;
let _showCreateForm = false;
let _expandedMemoryId = null;
let _currentConfig = null;
let _chatRequestObjectId = null;
let _viewMode = "pair";
let _characterMemories = null;
let _characterLoading = false;
let _memoryCount = 0;
/// "memories" (default) | "timeline" — this conversation's episodes (ChatWorkflowDesign §4.11).
let _pane = "memories";
let _timeline = null;          // normalizeTimeline() result for _timelineOid
let _timelineOid = null;
let _timelineLoading = false;
let _timelineUnavailable = false;

// ── Constants ────────────────────────────────────────────────────────

const MEMORY_TYPES = [
    { id: "NOTE", label: "Note", icon: "sticky_note_2" },
    { id: "FACT", label: "Fact", icon: "fact_check" },
    { id: "RELATIONSHIP", label: "Relationship", icon: "handshake" },
    { id: "EMOTION", label: "Emotion", icon: "favorite" },
    { id: "DECISION", label: "Decision", icon: "gavel" },
    { id: "DISCOVERY", label: "Discovery", icon: "explore" },
    { id: "INSIGHT", label: "Insight", icon: "psychology" },
    // OUTCOME is retired (ChatWorkflowDesign W2 item 7): kept so existing OUTCOME rows still show their icon, never offered for new memories.
    { id: "OUTCOME", label: "Outcome", icon: "flag", retired: true }
];

function memoryTypeIcon(type) {
    let mt = MEMORY_TYPES.find(t => t.id === type);
    return mt ? mt.icon : "memory";
}

// ── Data Loading ─────────────────────────────────────────────────────

async function loadMemories(systemCharId, userCharId) {
    if (_loading) return;
    _loading = true;
    _systemCharId = systemCharId;
    _userCharId = userCharId;

    if (!systemCharId || !userCharId) {
        _memories = [];
        _memoryCount = 0;
        _loading = false;
        m.redraw();
        return;
    }

    try {
        let result = await m.request({
            method: 'GET',
            url: applicationPath + "/rest/memory/pair/" + systemCharId + "/" + userCharId + "/50",
            withCredentials: true,
            extract: function(xhr) {
                if (xhr.status !== 200) return [];
                try { return JSON.parse(xhr.responseText); } catch(e) { return []; }
            }
        });
        _memories = Array.isArray(result) ? result : [];
    } catch (e) {
        console.warn("[MemoryPanel] Failed to load memories:", e);
        _memories = [];
    }

    loadCount(systemCharId, userCharId);
    _loading = false;
    m.redraw();
}

async function loadCount(person1Id, person2Id) {
    if (!person1Id || !person2Id) { _memoryCount = 0; return; }
    try {
        let result = await m.request({
            method: 'GET',
            url: applicationPath + "/rest/memory/count/" + person1Id + "/" + person2Id,
            withCredentials: true,
            extract: function(xhr) {
                if (xhr.status !== 200) return 0;
                try { return parseInt(xhr.responseText, 10) || 0; } catch(e) { return 0; }
            }
        });
        _memoryCount = result || 0;
    } catch (e) {
        _memoryCount = _memories ? _memories.length : 0;
    }
}

async function loadCharacterMemories(personObjectId) {
    if (_characterLoading || !personObjectId) return;
    _characterLoading = true;
    try {
        let result = await m.request({
            method: 'GET',
            url: applicationPath + "/rest/memory/person/" + personObjectId + "/50",
            withCredentials: true,
            extract: function(xhr) {
                if (xhr.status !== 200) return [];
                try { return JSON.parse(xhr.responseText); } catch(e) { return []; }
            }
        });
        _characterMemories = Array.isArray(result) ? result : [];
    } catch (e) {
        console.warn("[MemoryPanel] Failed to load character memories:", e);
        _characterMemories = [];
    }
    _characterLoading = false;
    m.redraw();
}

/// This conversation's interaction timeline (GET /rest/chat/workflow/session/{oid}/interactions), oldest → newest.
/// A non-200 (404 when the server has no timeline for it, 403 when the caller may not read it) is "unavailable".
async function loadTimeline() {
    let oid = _chatRequestObjectId;
    if (!oid) { _timeline = null; _timelineOid = null; _timelineUnavailable = true; m.redraw(); return; }
    _timelineOid = oid;
    _timelineLoading = true;
    m.redraw();
    let result = null;
    try {
        result = await m.request({
            method: 'GET',
            url: applicationPath + "/rest/chat/workflow/session/" + encodeURIComponent(oid) + "/interactions",
            withCredentials: true,
            extract: function(xhr) {
                if (xhr.status !== 200) return null;
                try { return JSON.parse(xhr.responseText); } catch(e) { return null; }
            }
        });
    } catch (e) {
        console.warn("[MemoryPanel] Failed to load timeline:", e);
        result = null;
    }
    if (oid !== _timelineOid) return;   // the session changed while loading
    _timelineUnavailable = !result;
    _timeline = result ? normalizeTimeline(result) : null;
    _timelineLoading = false;
    m.redraw();
}

function resetTimeline() {
    _timeline = null;
    _timelineOid = null;
    _timelineLoading = false;
    _timelineUnavailable = false;
}

// ── Filtering ────────────────────────────────────────────────────────

function getFilteredMemories() {
    let list = _viewMode === "pair" ? _memories : _characterMemories;
    if (!list) return [];
    if (!_filterText || _filterText.length < 2) return list;
    let lower = _filterText.toLowerCase();
    return list.filter(mem => {
        let content = (mem.content || "").toLowerCase();
        let summary = (mem.summary || "").toLowerCase();
        let type = (mem.memoryType || "").toLowerCase();
        return content.indexOf(lower) !== -1 || summary.indexOf(lower) !== -1 || type.indexOf(lower) !== -1;
    });
}

// ── Person Payload ───────────────────────────────────────────────────

function buildPersonPayload() {
    if (!_currentConfig) return {};
    let sys = _currentConfig.systemCharacter;
    let usr = _currentConfig.userCharacter;
    let payload = {};
    if (sys && sys.objectId) {
        payload.person1Model = sys.schema || sys[am7client.jsonModelKey] || "olio.charPerson";
        payload.person1 = { objectId: sys.objectId };
    }
    if (usr && usr.objectId) {
        payload.person2Model = usr.schema || usr[am7client.jsonModelKey] || "olio.charPerson";
        payload.person2 = { objectId: usr.objectId };
    }
    return payload;
}

// ── Actions ──────────────────────────────────────────────────────────

async function createMemoryFromForm() {
    if (!_createContent.trim() || !_systemCharId || !_userCharId) return;
    _creating = true;
    m.redraw();

    let lockToken = LLMConnector.lockBgActivity();
    LLMConnector.setBgActivity("edit_note", "Creating memory...");

    try {
        let body = {
            content: _createContent.trim(),
            memoryType: _createType,
            importance: _createImportance,
            ...buildPersonPayload()
        };
        if (_createSummary.trim()) body.summary = _createSummary.trim();
        if (_chatRequestObjectId) body.conversationId = _chatRequestObjectId;

        await m.request({
            method: 'POST',
            url: applicationPath + "/rest/memory/create",
            withCredentials: true,
            body
        });
        _createContent = "";
        _createSummary = "";
        _showCreateForm = false;
        page.toast("success", "Memory created");
        await loadMemories(_systemCharId, _userCharId);
    } catch (e) {
        page.toast("error", "Failed to create memory");
        console.error("[MemoryPanel] createMemory failed:", e);
    }

    LLMConnector.unlockBgActivity(lockToken);
    LLMConnector.setBgActivity(null, null);
    _creating = false;
    m.redraw();
}

async function deleteMemory(mem) {
    if (!mem || !mem.objectId) return;
    try {
        await m.request({
            method: 'DELETE',
            url: applicationPath + "/rest/memory/" + mem.objectId,
            withCredentials: true,
            extract: function(xhr) { return xhr.status === 200 || xhr.status === 204; }
        });
        page.toast("success", "Memory deleted");
        if (_viewMode === "pair") {
            await loadMemories(_systemCharId, _userCharId);
        } else {
            let charId = _viewMode === "sysChar" ? _systemCharId : _userCharId;
            await loadCharacterMemories(charId);
        }
    } catch (e) {
        page.toast("error", "Failed to delete memory");
        console.error("[MemoryPanel] deleteMemory failed:", e);
    }
}

async function forceExtract() {
    if (!_chatRequestObjectId || _extracting) return;
    _extracting = true;
    m.redraw();

    let lockToken = LLMConnector.lockBgActivity();
    LLMConnector.setBgActivity("auto_awesome", "Extracting memories...");

    try {
        let result = await m.request({
            method: 'POST',
            url: applicationPath + "/rest/memory/extract/" + _chatRequestObjectId,
            withCredentials: true
        });
        let count = Array.isArray(result) ? result.length : 0;
        page.toast("success", "Extracted " + count + " memories");
        await loadMemories(_systemCharId, _userCharId);
    } catch (e) {
        // 409 {code, error}: the server says why nothing was extracted (no pair, nothing new, cap reached...).
        let why = e && e.response && e.response.error;
        page.toast(e && e.code === 409 ? "warn" : "error", why ? "No memories extracted: " + why : "Memory extraction failed");
        console.error("[MemoryPanel] forceExtract failed:", e);
    }
    loadStatus(_statusOid);

    LLMConnector.unlockBgActivity(lockToken);
    LLMConnector.setBgActivity(null, null);
    _extracting = false;
    m.redraw();
}

function shareMemoryToCurrentPair(mem) {
    if (!mem || !_systemCharId || !_userCharId) return;
    let body = {
        content: mem.content || "",
        summary: mem.summary || "",
        memoryType: mem.memoryType || "NOTE",
        importance: mem.importance || 5,
        ...buildPersonPayload()
    };
    m.request({
        method: 'POST',
        url: applicationPath + "/rest/memory/create",
        withCredentials: true,
        body
    }).then(() => {
        page.toast("success", "Memory shared to current pair");
        loadMemories(_systemCharId, _userCharId);
    }).catch(e => {
        page.toast("error", "Failed to share memory");
        console.error("[MemoryPanel] shareMemory failed:", e);
    });
}

// ── Extraction status (GET /rest/memory/status) ──────────────────────
// The server's MemoryDiagnostics.report: { status: ok|warn|error, issues:[{code,level,message}], settings,
// libraryConfig, canCustomize, lastOutcome }. Shown as a header badge plus an issues block with fixes,
// so a config that silently never extracts says why.

let _status = null;
let _statusOid = null;
let _lastEvent = null;
let _fixing = false;

const LIBRARY_FIXABLE = ["CADENCE_ZERO", "NO_CHAT_OPTIONS"];

async function loadStatus(chatConfigObjectId) {
    _statusOid = chatConfigObjectId || null;
    if (!_statusOid) { _status = null; m.redraw(); return; }
    let oid = _statusOid;
    try {
        let result = await m.request({
            method: 'GET',
            url: applicationPath + "/rest/memory/status/" + encodeURIComponent(oid),
            withCredentials: true,
            extract: function(xhr) {
                if (xhr.status !== 200) return null;
                try { return JSON.parse(xhr.responseText); } catch(e) { return null; }
            }
        });
        if (oid === _statusOid) _status = result;
    } catch (e) {
        console.warn("[MemoryPanel] Failed to load memory status:", e);
        if (oid === _statusOid) _status = null;
    }
    m.redraw();
}

function statusIssues() {
    return _status && Array.isArray(_status.issues) ? _status.issues : [];
}

function hasIssue(code) {
    return statusIssues().some(i => i.code === code);
}

/// Create the user's own Open Chat with the system default character + a user character, then move this
/// session onto it. ContextPanel's change hook (features/chat.js syncSessionConfig) re-peeks the session
/// and calls loadForSession with the new config.
async function customize() {
    if (_fixing) return;
    _fixing = true;
    m.redraw();
    try {
        let result = await m.request({
            method: 'POST',
            url: applicationPath + "/rest/chat/customize",
            withCredentials: true
        });
        let cfgOid = result && result.chatConfigObjectId;
        if (!cfgOid) throw new Error((result && result.error) || "No chat config returned");
        // Dynamic import: a static MemoryPanel -> ContextPanel import closes a module cycle.
        const { ContextPanel } = await import('./ContextPanel.js');
        if (ContextPanel.getSessionId()) {
            await ContextPanel.attach("chatConfig", cfgOid);
        }
        page.toast("success", "Personal " + (result.chatConfigName || "Open Chat") + " ready with its own character pair");
        await loadStatus(cfgOid);
    } catch (e) {
        let msg = (e && e.response && e.response.error) || (e && e.message) || "unknown error";
        page.toast("error", "Customize failed: " + msg);
        console.error("[MemoryPanel] customize failed:", e);
    }
    _fixing = false;
    m.redraw();
}

function isAdmin() {
    let ctx = page.context && page.context();
    return !!(ctx && ctx.roles && ctx.roles.admin);
}

/// Fill the gaps (missing chatOptions, zero cadence) left on legacy shared library configs from the
/// shipped templates. Never overwrites a set value. The library is owned by the org admin, so this is the
/// admin command POST /rest/admin/chat/library/repair (also on Admin -> Chat library); the button is
/// offered to administrators only (the server re-checks the role).
async function repairLibrary() {
    if (_fixing) return;
    _fixing = true;
    m.redraw();
    try {
        let result = await m.request({
            method: 'POST',
            url: applicationPath + "/rest/admin/chat/library/repair?allOrganizations=false",
            withCredentials: true
        });
        let n = result && typeof result.total === "number" ? result.total : 0;
        let failed = result && typeof result.failed === "number" ? result.failed : 0;
        page.toast(failed ? "warn" : "success", "Library configs repaired: " + n + (failed ? ", failed: " + failed : ""));
        await loadStatus(_statusOid);
    } catch (e) {
        page.toast("error", "Library repair failed");
        console.error("[MemoryPanel] repairLibrary failed:", e);
    }
    _fixing = false;
    m.redraw();
}

function issueAction(issue) {
    let lib = _status && _status.libraryConfig;
    let repair = () => isAdmin()
        ? btn("Repair library defaults", repairLibrary, "memory-fix-repair")
        : m("span", { class: "ml-1 italic", "data-testid": "memory-fix-repair-admin" }, "An administrator can repair this under Admin \u2192 Chat library.");
    let btn = (label, fn, testid) => m("button", {
        class: "ml-1 text-[11px] px-1.5 py-0.5 rounded bg-blue-600 text-white hover:bg-blue-500 disabled:opacity-50",
        disabled: _fixing,
        "data-testid": testid,
        onclick: e => { e.stopPropagation(); fn(); }
    }, label);
    switch (issue.code) {
        case "NO_CHARACTER_PAIR":
            return _status.canCustomize ? btn("Customize", customize, "memory-fix-customize") : null;
        /// Memory extraction is a step of the chat workflow now (ChatWorkflowDesign): the fix is to edit (or copy, for a
        /// library workflow) the workflow and set its Memory extraction step, then attach it on the Settings tab.
        case "CADENCE_ZERO":
        case "EXTRACT_DISABLED":
        case "WORKFLOW_UNRESOLVED":
            return btn("Open workflows", () => m.route.set("/chat/workflows"), "memory-fix-workflow");
        case "NO_CHAT_OPTIONS":
            return lib ? repair() : null;
        default:
            return null;
    }
}

function outcomeText(o) {
    if (!o || !o.outcome) return null;
    let when = o.time ? new Date(o.time).toLocaleTimeString() : "";
    let label = { extracted: "Extracted", skipped: "Skipped", failed: "Failed", gaveup: "Gave up" }[o.outcome] || o.outcome;
    return label + (o.reason ? " (" + o.reason + ")" : "") + (o.message ? ": " + o.message : "") + (when ? " · " + when : "");
}

function statusBlockView() {
    let issues = statusIssues();
    let last = _lastEvent || (_status && _status.lastOutcome);
    let lastText = outcomeText(last);
    if (!issues.length && !lastText) return "";
    // Repair appears for both library gaps; show one button.
    let shownRepair = false;
    return m("div", { class: "px-2 py-1.5 border-b border-gray-200 dark:border-gray-700 space-y-1", "data-testid": "memory-status" }, [
        issues.map(issue => {
            let action = issueAction(issue);
            if (action && LIBRARY_FIXABLE.indexOf(issue.code) !== -1 && _status.libraryConfig) {
                if (shownRepair) action = null; else shownRepair = true;
            }
            let err = issue.level === "error";
            return m("div", {
                class: "text-[11px] rounded px-1.5 py-1 " + (err
                    ? "bg-red-50 text-red-800 dark:bg-red-900/30 dark:text-red-200"
                    : (issue.level === "warn" ? "bg-amber-50 text-amber-800 dark:bg-amber-900/30 dark:text-amber-200" : "bg-gray-50 text-gray-600 dark:bg-gray-800 dark:text-gray-300")),
                "data-testid": "memory-issue-" + issue.code
            }, [
                m("span", { class: "material-symbols-outlined align-middle mr-0.5", style: "font-size: 13px;" }, err ? "error" : (issue.level === "warn" ? "warning" : "info")),
                issue.message,
                action
            ]);
        }),
        lastText ? m("div", {
            class: "text-[11px] " + (last.outcome === "failed" || last.outcome === "gaveup" ? "text-red-600 dark:text-red-300" : "text-gray-500"),
            "data-testid": "memory-last-outcome"
        }, "Last extraction: " + lastText) : null
    ]);
}

function statusBadge() {
    if (!_status || _status.status === "ok") return null;
    let err = _status.status === "error";
    let tip = statusIssues().filter(i => i.level !== "info").map(i => i.message).join("\n");
    return m("span", {
        class: "material-symbols-outlined ml-1 " + (err ? "text-red-500" : "text-amber-500"),
        style: "font-size: 15px;",
        title: tip || (err ? "Memory extraction will not run" : "Memory settings are not optimal"),
        "data-testid": "memory-status-badge",
        "data-status": _status.status
    }, err ? "error" : "warning");
}

// ── Views ────────────────────────────────────────────────────────────

function memoryViewHref(objectId) {
    return window.location.pathname + "#!/view/tool.memory/" + objectId;
}

function memoryItemView(mem) {
    let content = mem.content || "(empty)";
    let summary = mem.summary || "";
    let type = mem.memoryType || "NOTE";
    let importance = mem.importance || 0;
    let isExpanded = _expandedMemoryId === mem.objectId;
    let isCharView = _viewMode !== "pair";

    return m("div", { key: mem.objectId, class: "border-b border-gray-100 dark:border-gray-700" }, [
        m("div", {
            class: "flex items-center gap-1 px-2 py-1.5 text-xs cursor-pointer hover:bg-gray-50 dark:hover:bg-gray-800",
            onclick: () => { _expandedMemoryId = isExpanded ? null : mem.objectId; }
        }, [
            m("span", { class: "material-symbols-outlined flex-shrink-0 text-gray-400", style: "font-size: 14px;" }, memoryTypeIcon(type)),
            m("span", { class: "flex-1 truncate text-gray-700 dark:text-gray-300" }, summary || content.substring(0, 80)),
            // Open the memory record in its own tab (generic object view, formDef `memory`) to read or edit it.
            mem.objectId ? m("a", {
                class: "flex-shrink-0 p-0.5 rounded hover:bg-gray-200 dark:hover:bg-gray-600 inline-flex",
                href: memoryViewHref(mem.objectId),
                target: "_blank",
                rel: "noopener",
                title: "Open memory in a new tab",
                "aria-label": "Open memory in a new tab",
                "data-testid": "memory-open",
                onclick: e => e.stopPropagation()
            }, m("span", { class: "material-symbols-outlined text-gray-400", style: "font-size: 14px;" }, "open_in_new")) : "",
            isCharView ? m("button", {
                class: "flex-shrink-0 p-0.5 rounded hover:bg-gray-200 dark:hover:bg-gray-600",
                title: "Share to current pair",
                onclick: e => { e.stopPropagation(); shareMemoryToCurrentPair(mem); }
            }, m("span", { class: "material-symbols-outlined text-blue-400", style: "font-size: 14px;" }, "share")) : "",
            m("button", {
                class: "flex-shrink-0 p-0.5 rounded hover:bg-gray-200 dark:hover:bg-gray-600",
                title: "Delete memory",
                onclick: e => { e.stopPropagation(); deleteMemory(mem); }
            }, m("span", { class: "material-symbols-outlined text-red-400 opacity-40 hover:opacity-100", style: "font-size: 14px;" }, "delete"))
        ]),
        isExpanded ? m("div", { class: "px-3 py-1.5 bg-gray-50 dark:bg-gray-800 text-xs" }, [
            // Importance lives in the expanded detail, not the compact row.
            m("div", { class: "text-gray-400 mb-0.5" }, [
                m("span", { class: "capitalize" }, type),
                importance > 0 ? m("span", { "data-memory-importance": importance }, " · importance " + importance + "/10") : null
            ]),
            m("div", { class: "text-gray-700 dark:text-gray-300 whitespace-pre-wrap" }, content)
        ]) : ""
    ]);
}

function viewModeSelector() {
    if (!_systemCharId || !_userCharId) return "";
    let modes = [
        { id: "pair", label: "Pair", icon: "group" },
        { id: "sysChar", label: "System", icon: "smart_toy" },
        { id: "usrChar", label: "User", icon: "person" }
    ];
    return m("div", { class: "flex gap-1 px-2 py-1" },
        modes.map(md => m("button", {
            class: "flex-1 text-xs px-1 py-0.5 rounded " +
                (_viewMode === md.id
                    ? "bg-blue-600 text-white"
                    : "bg-gray-100 dark:bg-gray-800 text-gray-500 hover:bg-gray-200 dark:hover:bg-gray-700"),
            onclick: () => {
                _viewMode = md.id;
                if (md.id === "sysChar") loadCharacterMemories(_systemCharId);
                else if (md.id === "usrChar") loadCharacterMemories(_userCharId);
            }
        }, [
            m("span", { class: "material-symbols-outlined mr-0.5", style: "font-size: 12px;" }, md.icon),
            md.label
        ]))
    );
}

function createFormView() {
    if (!_showCreateForm) return "";
    return m("div", { class: "px-2 py-2 border-b border-gray-200 dark:border-gray-600 space-y-2" }, [
        m("textarea", {
            class: "w-full text-xs p-1 rounded border border-gray-300 dark:border-gray-600 bg-white dark:bg-gray-800 text-gray-700 dark:text-gray-200",
            rows: 3,
            placeholder: "Memory content...",
            value: _createContent,
            oninput: e => { _createContent = e.target.value; }
        }),
        m("input", {
            type: "text",
            class: "w-full text-xs p-1 rounded border border-gray-300 dark:border-gray-600 bg-white dark:bg-gray-800 text-gray-700 dark:text-gray-200",
            placeholder: "Summary (optional)",
            value: _createSummary,
            oninput: e => { _createSummary = e.target.value; }
        }),
        m("div", { class: "flex items-center gap-2" }, [
            m("select", {
                class: "flex-1 text-xs p-1 rounded border border-gray-300 dark:border-gray-600 bg-white dark:bg-gray-800 text-gray-700 dark:text-gray-200",
                value: _createType,
                onchange: e => { _createType = e.target.value; }
            }, MEMORY_TYPES.filter(t => !t.retired).map(t => m("option", { value: t.id }, t.label))),
            m("input", {
                type: "number",
                class: "w-14 text-xs p-1 rounded border border-gray-300 dark:border-gray-600 bg-white dark:bg-gray-800 text-gray-700 dark:text-gray-200",
                min: 1, max: 10,
                value: _createImportance,
                title: "Importance (1-10)",
                oninput: e => { _createImportance = parseInt(e.target.value, 10) || 5; }
            })
        ]),
        m("div", { class: "flex gap-2" }, [
            m("button", {
                class: "text-xs px-2 py-1 rounded bg-blue-600 text-white hover:bg-blue-500 disabled:opacity-50",
                disabled: _creating || !_createContent.trim(),
                onclick: createMemoryFromForm
            }, _creating ? "Creating..." : "Save"),
            m("button", {
                class: "text-xs px-2 py-1 rounded bg-gray-200 dark:bg-gray-700 text-gray-600 dark:text-gray-300 hover:bg-gray-300 dark:hover:bg-gray-600",
                onclick: () => { _showCreateForm = false; }
            }, "Cancel")
        ])
    ]);
}

function searchInputView() {
    return m("div", { class: "px-2 py-1" },
        m("input", {
            type: "text",
            class: "w-full text-xs p-1 rounded border border-gray-300 dark:border-gray-600 bg-white dark:bg-gray-800 text-gray-700 dark:text-gray-200",
            placeholder: "Search memories...",
            value: _filterText,
            oninput: e => { _filterText = e.target.value; }
        })
    );
}

function memoryListView() {
    let isLoading = _viewMode === "pair" ? (_loading && !_memories) : _characterLoading;
    if (isLoading) return m("div", { class: "text-xs text-gray-500 px-2 py-1" }, "Loading...");

    let filtered = getFilteredMemories();
    if (filtered.length === 0) {
        let msg = _filterText ? "No matches" : (_viewMode === "pair" ? "No memories" : "No character memories");
        return m("div", { class: "text-xs text-gray-500 px-2 py-1" }, msg);
    }
    return filtered.map(memoryItemView);
}

// ── Timeline (this conversation's episodes) ──────────────────────────

function setPane(p) {
    _pane = p;
    if (p === "timeline" && (_timelineOid !== _chatRequestObjectId || !_timeline)) loadTimeline();
}

/// Memories | Timeline. Only offered when a chat session is loaded (the timeline is per conversation).
function paneToggleView() {
    if (!_chatRequestObjectId) return "";
    let panes = [
        { id: "memories", label: "Memories", icon: "psychology" },
        { id: "timeline", label: "Timeline", icon: "timeline" }
    ];
    return m("div", { class: "flex gap-1 px-2 py-1", "data-testid": "memory-timeline-toggle" },
        panes.map(p => m("button", {
            class: "flex-1 text-xs px-1 py-0.5 rounded " +
                (_pane === p.id
                    ? "bg-blue-600 text-white"
                    : "bg-gray-100 dark:bg-gray-800 text-gray-500 hover:bg-gray-200 dark:hover:bg-gray-700"),
            "data-pane": p.id,
            "aria-pressed": _pane === p.id ? "true" : "false",
            onclick: () => setPane(p.id)
        }, [
            m("span", { class: "material-symbols-outlined mr-0.5", style: "font-size: 12px;" }, p.icon),
            p.label
        ]))
    );
}

function sideLine(label, name, claim, outcome, threat) {
    let out = outcomeLabel(outcome);
    let thr = outcomeLabel(threat);
    if (!claim && !out && !thr) return null;
    return m("div", { class: "text-gray-600 dark:text-gray-400" }, [
        m("span", { class: "font-medium" }, (name || label) + ": "),
        claim ? m("span", { class: "italic", "data-testid": "timeline-claim" }, "\u201C" + claim + "\u201D") : null,
        out ? m("span", { "data-testid": "timeline-outcome" }, (claim ? " \u2192 " : "") + out) : null,
        thr ? m("span", { class: "text-gray-400" }, " \u00B7 threat " + thr) : null
    ]);
}

function timelineEntryView(it) {
    let ago = repliesAgoLabel(it.repliesAgo);
    return m("div", { key: it.objectId, class: "border-b border-gray-100 dark:border-gray-700 px-2 py-1.5 text-xs space-y-0.5", "data-testid": "timeline-entry", "data-type-group": it.typeGroup }, [
        m("div", { class: "flex items-center gap-1" }, [
            m("span", { class: "px-1 rounded text-[10px] font-semibold " + typeGroupClass(it.typeGroup), "data-testid": "timeline-type", title: it.typeGroup }, typeLabel(it.type)),
            m("span", { class: "flex-1" }),
            ago ? m("span", { class: "text-gray-400", "data-testid": "timeline-replies-ago" }, ago) : null
        ]),
        it.description ? m("div", { class: "text-gray-700 dark:text-gray-300" }, it.description) : null,
        sideLine("Actor", it.actorName, it.actorClaim, it.actorOutcome, it.actorThreat),
        sideLine("Interactor", it.interactorName, it.interactorClaim, it.interactorOutcome, it.interactorThreat),
        it.memories.length ? m("div", { class: "pl-2 border-l border-gray-200 dark:border-gray-700 mt-0.5" },
            it.memories.map(mm => m("div", { key: mm.objectId, class: "flex items-center gap-1 text-gray-500", "data-testid": "timeline-memory" }, [
                m("span", { class: "material-symbols-outlined flex-shrink-0", style: "font-size: 12px;", title: mm.memoryType || "" }, memoryTypeIcon(String(mm.memoryType || "").toUpperCase())),
                m("span", { class: "capitalize text-gray-400" }, String(mm.memoryType || "").toLowerCase()),
                m("span", { class: "truncate" }, mm.summary || (mm.content || "").substring(0, 80))
            ]))) : null
    ]);
}

function timelineView() {
    let body;
    if (_timelineLoading && !_timeline) {
        body = m("div", { class: "text-xs text-gray-500 px-2 py-1" }, "Loading...");
    } else if (_timelineUnavailable || !_timeline) {
        body = m("div", { class: "text-xs text-gray-500 px-2 py-1", "data-testid": "timeline-unavailable" }, "Timeline unavailable for this chat");
    } else {
        let rel = _timeline.relationship;
        body = [
            rel && rel.lines.length ? m("div", { class: "px-2 py-1 text-xs text-gray-600 dark:text-gray-300 border-b border-gray-200 dark:border-gray-700", "data-testid": "timeline-relationship" },
                rel.lines.map(l => m("div", l))) : null,
            _timeline.interactions.length
                ? m("div", { class: "overflow-y-auto max-h-64" }, _timeline.interactions.map(timelineEntryView))
                : m("div", { class: "text-xs text-gray-500 px-2 py-1", "data-testid": "timeline-empty" }, "No episodes recorded in this chat yet")
        ];
    }
    return m("div", { "data-testid": "memory-timeline" }, [
        m("div", { class: "flex items-center px-2 pt-1 text-[11px] text-gray-400" }, [
            m("span", "This chat's episodes, oldest first"),
            m("span", { class: "flex-1" }),
            m("button", { class: "text-blue-600 hover:underline", "data-testid": "timeline-refresh", onclick: loadTimeline }, _timelineLoading ? "\u2026" : "Refresh")
        ]),
        body
    ]);
}

function panelContentView() {
    if (!_systemCharId || !_userCharId) {
        // The status block carries NO_CHARACTER_PAIR (with Customize when offered); keep the plain line
        // only when the status could not be loaded.
        let block = statusBlockView();
        let head = block || m("div", { class: "text-xs text-gray-500 px-2 py-1" }, "No character pair set");
        if (!_chatRequestObjectId) return head;
        return m("div", { class: "flex flex-col" }, [head, paneToggleView(), _pane === "timeline" ? timelineView() : ""]);
    }

    return m("div", { class: "flex flex-col" }, [
        statusBlockView(),
        paneToggleView(),
        _pane === "timeline" && _chatRequestObjectId ? timelineView() : [
            viewModeSelector(),
            createFormView(),
            searchInputView(),
            m("div", { class: "overflow-y-auto max-h-64" }, memoryListView())
        ]
    ]);
}

// ── Public API ───────────────────────────────────────────────────────

const MemoryPanel = {
    load: loadMemories,
    refresh: () => {
        if (_systemCharId && _userCharId) loadMemories(_systemCharId, _userCharId);
        if (_pane === "timeline" && _chatRequestObjectId) loadTimeline();
    },
    /** This conversation's interaction timeline (Memories tab → Timeline). */
    loadTimeline: loadTimeline,
    getPane: () => _pane,
    setPane: setPane,
    getTimeline: () => _timeline,
    getMemories: () => _memories,
    getMemoryCount: () => _memoryCount,
    toggle: () => { _expanded = !_expanded; },
    isExpanded: () => _expanded,
    /** Force memory extraction for the loaded chat (driven from the LLM Debug drawer). */
    forceExtract: forceExtract,
    isExtracting: () => _extracting,
    getChatRequestObjectId: () => _chatRequestObjectId,
    /** Extraction diagnostics for the loaded config (GET /rest/memory/status). */
    loadStatus: loadStatus,
    getStatus: () => _status,
    canCustomize: () => !!(_status && _status.canCustomize),
    isFixing: () => _fixing,
    customize: customize,
    repairLibrary: repairLibrary,
    /** Live outcome from a memoryEvent chirp (LLMConnector.parseMemoryEvent shape). */
    onMemoryEvent: function(evt) {
        if (!evt || !evt.outcome) return;
        _lastEvent = evt;
        loadStatus(_statusOid);
        // Episodic extraction (memory.episode) writes the interactions together with their memories.
        if (_pane === "timeline" && _chatRequestObjectId && evt.outcome === "extracted") loadTimeline();
    },
    getLastEvent: () => _lastEvent,
    StatusView: { view: () => statusBlockView() },

    clear: () => {
        _status = null;
        _statusOid = null;
        _lastEvent = null;
        _memories = null;
        _characterMemories = null;
        _systemCharId = null;
        _userCharId = null;
        _filterText = "";
        _currentConfig = null;
        _chatRequestObjectId = null;
        _viewMode = "pair";
        _expandedMemoryId = null;
        _showCreateForm = false;
        _memoryCount = 0;
        _pane = "memories";
        resetTimeline();
    },

    setConfig: function(cfg) {
        _currentConfig = cfg;
    },

    loadForSession: function(chatConfig, chatReqObjectId) {
        let prevOid = _chatRequestObjectId;
        _chatRequestObjectId = chatReqObjectId || null;
        if (_chatRequestObjectId !== prevOid) {
            resetTimeline();
            if (_pane === "timeline" && _chatRequestObjectId) loadTimeline();
        }
        if (!chatConfig) {
            _memories = null;
            _currentConfig = null;
            _status = null;
            _statusOid = null;
            m.redraw();
            return;
        }
        _currentConfig = chatConfig;
        if (chatConfig.objectId !== _statusOid) _lastEvent = null;
        loadStatus(chatConfig.objectId);
        let sys = chatConfig.systemCharacter;
        let usr = chatConfig.userCharacter;
        if (sys && usr && sys.objectId && usr.objectId) {
            loadMemories(sys.objectId, usr.objectId);
        } else {
            _memories = null;
            m.redraw();
        }
    },

    loadForPair: function(person1ObjectId, person2ObjectId) {
        loadMemories(person1ObjectId, person2ObjectId);
    },

    loadForCharacter: function(personObjectId) {
        loadCharacterMemories(personObjectId);
    },

    setCharacterPair: function(systemCharId, userCharId) {
        if (systemCharId !== _systemCharId || userCharId !== _userCharId) {
            _memories = null;
            loadMemories(systemCharId, userCharId);
        }
    },

    PanelView: {
        view: function() {
            let count = _memoryCount || (_memories ? _memories.length : 0);
            let label = "Memories" + (count > 0 ? " (" + count + ")" : "");
            return m("div", { class: "border-t border-gray-200 dark:border-gray-600" }, [
                m("button", {
                    class: "w-full text-xs flex items-center justify-between px-2 py-1 hover:bg-gray-100 dark:hover:bg-gray-700",
                    onclick: () => { _expanded = !_expanded; }
                }, [
                    m("span", { class: "flex items-center" }, [
                        m("span", { class: "material-symbols-outlined mr-1", style: "font-size: 18px;" }, "psychology"),
                        label,
                        statusBadge()
                    ]),
                    m("span", { class: "flex items-center gap-1" }, [
                        // Force-extract moved to the chat's LLM Debug drawer (LLMDebugPanel.SessionView).
                        m("button", {
                            class: "p-0.5 rounded hover:bg-gray-200 dark:hover:bg-gray-600",
                            title: "Create memory",
                            onclick: e => { e.stopPropagation(); _showCreateForm = !_showCreateForm; }
                        }, m("span", { class: "material-symbols-outlined", style: "font-size: 16px;" }, "add_circle")),
                        m("span", { class: "material-symbols-outlined", style: "font-size: 16px;" }, _expanded ? "expand_less" : "expand_more")
                    ])
                ]),
                _expanded ? panelContentView() : ""
            ]);
        }
    }
};

export { MemoryPanel };
export default MemoryPanel;
