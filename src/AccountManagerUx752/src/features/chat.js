/**
 * Chat feature — main chat view + route export (ESM)
 * Layout (chatbox-style, 2026-12-23): sessions sidebar | header + centered messages + composer card |
 * conversation panel (Settings / Context / Memories / Characters / LLM Debug tabs)
 */
import m from 'mithril';
import { page } from '../core/pageClient.js';
import { am7client } from '../core/am7client.js';
import { am7model } from '../core/model.js';
import { am7view } from '../core/view.js';
import { applicationPath } from '../core/config.js';
import { workflowRoutes } from './chatWorkflow.js';
import { layout, pageLayout } from '../router.js';
import { LLMConnector } from '../chat/LLMConnector.js';
import { ConversationManager } from '../chat/ConversationManager.js';
import { ContextPanel } from '../chat/ContextPanel.js';
import { MemoryPanel } from '../chat/MemoryPanel.js';
import { ChatTokenRenderer } from '../chat/ChatTokenRenderer.js';
import { ChatSetupWizard } from '../chat/ChatSetupWizard.js';
import { AnalysisManager } from '../chat/AnalysisManager.js';
import { quickChat } from '../chat/quickChat.js';
import { am7chat } from '../chat/chatUtil.js';
import { ObjectPicker } from '../components/picker.js';
import { GossipPanel } from '../chat/GossipPanel.js';
import { SceneGenerator } from '../chat/SceneGenerator.js';
import { ChatExport } from '../chat/ChatExport.js';
import { am7imageTokens } from '../chat/imageTokens.js';
import { LLMDebugPanel } from '../chat/LLMDebugPanel.js';
import { WorkflowSessionPanel } from '../chat/WorkflowSessionPanel.js';
import { gossipSettings, timelineNoteFromInfo, relationshipFromInfo } from '../chat/chatTimeline.js';
import { contextMenu } from '../components/contextMenu.js';
import { Dialog } from '../components/dialogCore.js';
import { isEnabled } from '../features.js';
import { serviceDisabledInfo } from '../core/serviceSwitches.js';
import { marked } from 'marked';
import { llmActivity } from '../core/llmActivity.js';

// Ensure am7model._sd is loaded for image token generation (fetchTemplate)
if (!am7model._sd) {
    import('../components/sdConfig.js').then(function(mod) {
        am7model._sd = mod.am7sd;
    }).catch(function() {});
}

// ── Chat state ──────────────────────────────────────────────────────

let inst = null;
let chatCfg = newChatConfig();
/// Top-menu quick-chat icon pulses while a reply is in flight, also after the user leaves /chat (core/llmActivity.js).
/// Reads chatCfg through the closure, so it follows reassignment of chatCfg.
llmActivity.register("chat", function() { return !!(chatCfg && (chatCfg.pending || chatCfg.streaming)); });
let resolvingImages = {};
let hideThoughts = true;
/// Composer Enter key: true = Enter sends (Shift+Enter new line); false = Enter adds a new line and
/// Ctrl/Cmd+Enter sends. Toggled from the composer tool row, remembered per browser.
let enterSends = (function() {
    try { return localStorage.getItem("am7.chat.enterSends") !== "false"; } catch (e) { return true; }
})();
function setEnterSends(v) {
    enterSends = !!v;
    try { localStorage.setItem("am7.chat.enterSends", enterSends ? "true" : "false"); } catch (e) { /* private mode */ }
    m.redraw();
}
/// Layout (2026-12-23, chatbox-style): left = sessions sidebar (open by default, collapsible from the header);
/// right = the "Conversation panel" with tabs for Settings / Context / Memories / Characters / LLM Debug.
let sessionsOpen = true;
let panelOpen = false;
let panelTab = "settings"; // settings | context | memories | characters | debug
let editMode = false;
let deletedIndices = new Set();
let fullMode = false;
/// Render <mcp:context> blocks as debug cards instead of stripping them (LLM Debug tab toggle).
let showMcpContext = false;

// ── Biometrics (camera → /rest/face/analyze → metrics appended to the user message) ──
/// Ported from Ux7 view/chat.js (toggleCamera / handleFaceMetricCapture / doChat). While the camera is on,
/// each capture replaces faceProfile; doSend appends "\n(Metrics: {...})" to non-empty user messages. The
/// suffix is stripped from displayed history by LLMConnector / ChatTokenRenderer pruneToMark("(Metrics").
let bioCamera = false;
let faceProfile = null;
/// Recent biometric events for the LLM Debug tab: { time, kind: "capture"|"noface"|"sent", text }.
let bioLog = [];
const BIO_LOG_MAX = 30;

function logBio(kind, text) {
    bioLog.push({ time: Date.now(), kind: kind, text: text });
    if (bioLog.length > BIO_LOG_MAX) bioLog = bioLog.slice(-BIO_LOG_MAX);
}

/// One-line summary of a faceProfile: "fear (fear 91.06, neutral 4.51, angry 1.72) · race white".
function summarizeFaceProfile(fp) {
    if (!fp) return "";
    let top = Object.entries(fp.emotions || {})
        .sort(function(a, b) { return Number(b[1]) - Number(a[1]); })
        .slice(0, 3)
        .map(function(e) { return e[0] + " " + e[1]; });
    return (fp.emotion || "?") + (top.length ? " (" + top.join(", ") + ")" : "") + (fp.race ? " · race " + fp.race : "");
}

function handleFaceMetricCapture(imageData) {
    if (!imageData || !imageData.results || !imageData.results.length) {
        logBio("noface", "No face in frame — keeping previous reading");
        m.redraw();
        return;
    }
    let id = imageData.results[0];
    faceProfile = {
        emotion: id.dominant_emotion,
        emotions: Object.fromEntries(
            Object.entries(id.emotion_scores || {}).map(function(e) { return [e[0], Number(e[1]).toFixed(2)]; })
        ),
        race: id.dominant_race
    };
    logBio("capture", summarizeFaceProfile(faceProfile));
    m.redraw();
}

function toggleBioCamera() {
    let cam = page.components.camera;
    if (!cam) { page.toast("warn", "Camera component not available"); return; }
    // Ux7 view/chat.js toggleCamera, verbatim in behaviour.
    bioCamera = !bioCamera;
    logBio("status", bioCamera ? "Camera on" : "Camera off");
    if (bioCamera) {
        const tryStart = function() {
            if (!cam.devices().length) cam.initializeAndFindDevices(handleFaceMetricCapture);
            else cam.startCapture(handleFaceMetricCapture);
        };
        // Same as Magic8App._startBiometricCapture: video#facecam must be rendered before startCapture looks it up
        // (Ux7 started immediately, so a second toggle-on found no element).
        if (!document.querySelector('#facecam')) {
            requestAnimationFrame(function() { m.redraw.sync(); setTimeout(tryStart, 50); });
        } else tryStart();
    } else {
        cam.stopCapture();
        faceProfile = null;
    }
}

function stopBioCamera() {
    if (bioCamera && page.components.camera) page.components.camera.stopCapture();
    bioCamera = false;
    faceProfile = null;
}

/// Outgoing message text: the user's message plus the latest biometric snapshot, when one exists.
function withMetrics(message) {
    if (!message.length || !bioCamera) return message;
    if (!faceProfile) {
        logBio("sent", "Message sent without metrics (no reading yet)");
        return message;
    }
    let metrics = "(Metrics: " + JSON.stringify(faceProfile) + ")";
    logBio("sent", metrics);
    return message + "\n" + metrics;
}

/// LLM Debug tab: what the camera is collecting and what was attached to outgoing messages.
function renderBiometricsDebug() {
    let colors = { capture: "text-green-600 dark:text-green-400", noface: "text-amber-600 dark:text-amber-400", sent: "text-blue-600 dark:text-blue-400", status: "text-gray-500 dark:text-gray-400", camera: "text-gray-500 dark:text-gray-400" };
    return m("div", { class: "mb-3 rounded-lg border border-gray-200 dark:border-gray-700 p-2 text-xs", "data-testid": "chat-bio-debug" }, [
        m("div", { class: "flex items-center gap-1 font-medium text-gray-700 dark:text-gray-200 mb-1" }, [
            m("span", { class: "material-symbols-outlined", style: "font-size:16px" }, bioCamera ? "photo_camera" : "no_photography"),
            "Biometrics",
            m("span", { class: "ml-auto font-normal " + (bioCamera ? "text-green-600 dark:text-green-400" : "text-gray-400") }, bioCamera ? "on" : "off")
        ]),
        m("div", { class: "text-gray-600 dark:text-gray-300 break-words", "data-testid": "chat-bio-current" },
            faceProfile ? "Current: " + summarizeFaceProfile(faceProfile) : (bioCamera ? "Waiting for first reading…" : "Turn on the camera in the composer to collect face metrics.")),
        bioLog.length ? m("div", { class: "mt-1 max-h-48 overflow-y-auto font-mono space-y-0.5", "data-testid": "chat-bio-log" },
            bioLog.slice().reverse().map(function(e) {
                return m("div", { class: "break-words " + (colors[e.kind] || "") }, [
                    m("span", { class: "text-gray-400" }, new Date(e.time).toLocaleTimeString() + " "),
                    e.kind + ": " + e.text
                ]);
            })) : null
    ]);
}

/// Open the conversation panel on a tab, or close it when that tab is already showing.
function togglePanel(tab) {
    if (panelOpen && panelTab === tab) panelOpen = false;
    else { panelOpen = true; panelTab = tab; }
    m.redraw();
}

function newChatConfig() {
    return {
        history: { messages: [] },
        pending: false,
        streaming: false,
        peek: false,
        chat: null,
        user: null,
        system: null,
        template: null,
        streamText: ""
    };
}

// ── Session lifecycle ───────────────────────────────────────────────

/// Active outfit per chat character, for the toolbar's outfit links: { objectId, name } or null.
let activeApparel = { system: null, user: null };

/// Find each character's active apparel the way components/olio.js dressCharacter does: the store's
/// apparel with inuse (the server applies wardrobe tokens, so this is re-read after a turn that used them).
async function refreshActiveApparel() {
    for (let role of ["system", "user"]) {
        let ch = chatCfg[role];
        let storeRef = ch && ch.store ? ch.store : null;
        if (!storeRef || !storeRef.objectId) { activeApparel[role] = null; continue; }
        try {
            await am7client.clearCache("olio.store");
            let sto = await am7client.getFull("olio.store", storeRef.objectId);
            let ap = sto && sto.apparel ? (sto.apparel.find(a => a.inuse) || null) : null;
            activeApparel[role] = ap ? { objectId: ap.objectId, name: ap.name || "outfit" } : null;
        } catch (e) {
            console.warn("refreshActiveApparel failed for " + role, e);
            activeApparel[role] = null;
        }
    }
    m.redraw();
}

function hasWardrobeTokens(msgs, lastN) {
    if (!msgs || !msgs.length) return false;
    return msgs.slice(-lastN).some(mm => mm && mm.content && /\$\{(outfit|dress|give)/.test(mm.content));
}

/// Same route pictureBookCharacters.openInNewTab opens: the generic object view.
function objectViewHref(type, objectId) {
    return window.location.pathname + "#!/view/" + type + "/" + objectId;
}

function doClear() {
    activeApparel = { system: null, user: null };
    inst = null;
    chatCfg = newChatConfig();
    clearFormattedCache();
    ContextPanel.clear();
}

function pickSession(obj) {
    doClear();
    inst = am7model.prepareInstance(obj);
    if (obj && obj.objectId) {
        ContextPanel.load(obj.objectId);
        ContextPanel.onContextChange(function(ctxData) {
            syncSessionConfig(ctxData);
            if (ctxData && ctxData.summarizing) {
                LLMConnector.setBgActivity("progress_activity", "Creating summary...");
            } else if (LLMConnector.bgActivity && LLMConnector.bgActivity.label === "Creating summary...") {
                LLMConnector.setBgActivity(null, null);
            }
            m.redraw();
        });
    }
    doPeek().then(function() {
        if (MemoryPanel && chatCfg.chat) {
            MemoryPanel.loadForSession(chatCfg.chat, inst ? inst.api.objectId() : null);
        }
        // A quick chat (top menu) sends its text as the first message instead of the system auto-start.
        if (pendingFirstMessage && inst && pendingFirstMessage.objectId === inst.api.objectId()) {
            if (pendingFirstMessage.waitForContext) startFirstMessageWait();
            else sendFirstMessageNow();
            return;
        }
        // Auto-start system-start sessions with no history
        doAutoStart();
    }).catch(function(e) {
        console.warn("Failed to peek session", e);
    });
}

/// Setting or clearing a character moves the session onto its own copy of its chat config (server side,
/// ChatUtil.getOrForkSessionChatConfig), so after a context change re-point the session at whatever config
/// the server now reports and reload the characters when either differs from what is shown.
function refOid(r) { return r && r.objectId ? r.objectId : null; }
function syncSessionConfig(ctxData) {
    if (!inst || !ctxData || !ctxData.chatConfig || !ctxData.chatConfig.objectId) return;
    /// The first context load races the session's own doPeek; only react once that has settled.
    if (chatCfg.peek || !chatCfg.chat) return;
    let cur = inst.entity.chatConfig;
    let configMoved = refOid(cur) !== ctxData.chatConfig.objectId;
    let charsMoved = refOid(chatCfg.system) !== refOid(ctxData.systemCharacter)
        || refOid(chatCfg.user) !== refOid(ctxData.userCharacter);
    if (!configMoved && !charsMoved) return;
    if (configMoved) {
        inst.entity.chatConfig = { schema: "olio.llm.chatConfig", objectId: ctxData.chatConfig.objectId, name: ctxData.chatConfig.name };
    }
    chatCfg.system = null;
    chatCfg.user = null;
    doPeek().then(function() {
        /// Characters alone can change (the second pick lands on the already-forked config), and memories are keyed
        /// by the pair, so reload on either.
        if (MemoryPanel && chatCfg.chat) {
            MemoryPanel.loadForSession(chatCfg.chat, inst ? inst.api.objectId() : null);
        }
    }).catch(function(e) { console.warn("Failed to reload session config", e); });
}

/// Whether a prompt template can show characters to the model. System-role sections are rebuilt every turn
/// (Chat.refreshSystemPrompt); the user/assistant intro sections only exist when the config has `assist` on.
/// Character text arrives two ways: ${system.*} / ${user.*} in the section itself, or promptConfig content behind a
/// template token. The tokens in CONFIG_CHARACTER_TOKEN carry promptConfig text that names characters in the shipped
/// default promptConfig (systemNlp / assistantNlp, episodeRule, scene + setting, and the response / revision / episode /
/// nlp rule parts that bare ${dynamicRules} includes), plus the tokens PromptUtil builds from the character records
/// themselves (ageGuidance, profileComparison, profile.*, firstSecondName, perspective, scene, the pair memory.* text);
/// a custom promptConfig may name nobody, so this errs towards "uses
/// characters" - the tab only warns when the template certainly cannot show them. Returns null with no template.
const CHARACTER_TOKEN = /\$\{(system|user)\.[A-Za-z]/;
const CONFIG_CHARACTER_TOKEN = /\$\{(?:nlp|nlpWarn|episodeRule|scene|scene\.auto|perspective|ageGuidance|profileComparison|profile\.(?:ageCompat|raceCompat|romanceCompat|leader)|firstSecondName|memory\.(?:context|relationship|facts|lastSession|decisions|emotions)|dynamicRules(?::[A-Za-z,]*\b(?:episode|response|revision|nlp)\b[A-Za-z,]*)?)\}/;
function templateCharacterUse(template, assist) {
    if (!template || !Array.isArray(template.sections)) return null;
    return template.sections.some(function(sec) {
        let role = String(sec.role || "").toLowerCase();
        if (role !== "system" && !assist) return false;
        let text = (sec.lines || []).join(" ");
        return CHARACTER_TOKEN.test(text) || CONFIG_CHARACTER_TOKEN.test(text);
    });
}
function templateUsesCharacters() {
    return templateCharacterUse(chatCfg.template, !!(chatCfg.chat && chatCfg.chat.assist));
}

function sessionConfigTag() {
    let oid = inst ? inst.api.objectId() : null;
    return oid ? " (session " + oid.substring(0, 8) + ")" : null;
}

function pickSessionCharacter(field, label) {
    ObjectPicker.open({
        type: "olio.charPerson",
        title: "Set " + label,
        onSelect: function(item) {
            if (item && item.objectId) ContextPanel.attach(field, item.objectId);
        }
    }).catch(function(err) {
        console.error("[characters] Picker open failed:", err);
        page.toast("error", "Failed to open picker: " + (err.message || err));
    });
}

async function doPeek() {
    if (!inst) return;
    chatCfg.peek = true;

    let cc = inst.api.chatConfig ? inst.api.chatConfig() : null;
    let pc = inst.api.promptConfig ? inst.api.promptConfig() : null;
    let pt = inst.api.promptTemplate ? inst.api.promptTemplate() : null;

    if (cc && cc.objectId) {
        try {
            let fullCc = await am7client.getFull("olio.llm.chatConfig", cc.objectId);
            if (fullCc) {
                chatCfg.chat = fullCc;
                // The Context panel's per-attachment PageIndex indicator says whether a built index is used.
                ContextPanel.setUsePageIndex(fullCc.usePageIndex === true);
                // Resolve characters fully — getFull may return stubs with only objectId
                if (fullCc.systemCharacter && fullCc.systemCharacter.objectId) {
                    try {
                        let fullSys = await am7client.getFull("olio.charPerson", fullCc.systemCharacter.objectId);
                        chatCfg.system = fullSys || fullCc.systemCharacter;
                    } catch(e2) {
                        console.warn("Failed to resolve systemCharacter:", e2);
                        chatCfg.system = fullCc.systemCharacter;
                    }
                }
                if (fullCc.userCharacter && fullCc.userCharacter.objectId) {
                    try {
                        let fullUsr = await am7client.getFull("olio.charPerson", fullCc.userCharacter.objectId);
                        chatCfg.user = fullUsr || fullCc.userCharacter;
                    } catch(e2) {
                        console.warn("Failed to resolve userCharacter:", e2);
                        chatCfg.user = fullCc.userCharacter;
                    }
                }
            }
        } catch(e) {
            console.warn("Failed to load chatConfig:", e);
        }
    }

    // The prompt template decides whether characters reach the prompt at all (Characters tab warning)
    if (pt && pt.objectId) {
        try {
            chatCfg.template = await am7client.getFull("olio.llm.promptTemplate", pt.objectId);
        } catch (e) {
            console.warn("Failed to load promptTemplate:", e);
        }
    }

    let h = await getHistory();
    if (h) {
        if (!h.messages) h.messages = [];
        chatCfg.history = h;
        clearFormattedCache();
    }
    /// Characters and history are now loaded: let every message's image tokens trigger resolution once more.
    /// ChatTokenRenderer triggers once per message content, and a render while syncContext had nulled
    /// chatCfg.system/user (old history still on screen) spent that trigger on a pass that bailed at
    /// "no character", leaving the token an unresolved chip until a page reload. Re-running a message whose
    /// tokens are already resolved finds nothing pending.
    for (let k of Object.keys(resolvingImages)) delete resolvingImages[k];
    chatCfg.peek = false;
    m.redraw();
    refreshActiveApparel();
}

async function getHistory() {
    if (!inst) return null;
    try {
        return await LLMConnector.getHistory(inst.entity);
    } catch (e) {
        console.warn("getHistory failed:", e);
        return null;
    }
}

// ── Image token resolution (port of Ux7 chat.js:229-375) ────────────

/**
 * Patch resolved image tokens on the server session, then reload history.
 * replacements: array of {from, to, role?, content?}. When role/content are given (resolveChatImages
 * always gives them) only the server message with that role whose content matches is patched — the
 * same unresolved token (e.g. ${image.casual,public}) appears in both the user and assistant intros,
 * and patching every message that contained it gave the user's intro the system character's picture.
 * Only an occurrence NOT already followed by an [image] note is replaced, so annotation is idempotent.
 * Returns true when something was patched.
 * forInst pins the session the token was resolved in. Without it the patch went to whatever session was open
 * when the (possibly minutes-long, SD-generating) resolve finished, and the role fallback below then wrote one
 * session's character image into another session's message. A changed session is refused, not redirected.
 */
async function patchChatImageToken(replacements, forInst) {
    if (!inst || !replacements || !replacements.length) return false;
    if (forInst && forInst !== inst) return false;
    let entity = inst.entity;
    if (!entity || !entity.session || !entity.sessionType) return false;
    let patched = false;

    try {
        let q = am7client.newQuery(entity.sessionType);
        q.field("id", entity.session.id);
        q.cache(false);
        q.entity.request.push("id", "objectId", "messages");
        let qr = await page.search(q);
        if (qr && qr.results && qr.results.length > 0) {
            let req = qr.results[0];
            if (req.messages) {
                for (let r of replacements) {
                    /// Prefer the exact message (role + identical content); fall back to the most recent
                    /// message of that role containing the token when the client copy differs.
                    let candidates = req.messages.filter(function(sm) {
                        return sm.content && (!r.role || sm.role === r.role) && sm.content.indexOf(r.from) !== -1;
                    });
                    let target = (r.content ? candidates.find(function(sm) { return sm.content === r.content; }) : null)
                        || (candidates.length ? candidates[candidates.length - 1] : null);
                    if (!target) continue;
                    let next = am7imageTokens.replaceUnannotated(target.content, r.from, r.to);
                    if (next !== target.content) {
                        target.content = next;
                        patched = true;
                    }
                }
                if (patched) {
                    await page.patchObject(req);
                    // Reload history if not streaming, and only into the session it belongs to
                    if (!chatCfg.streaming && (!forInst || forInst === inst)) {
                        let h = await getHistory();
                        if (h) {
                            if (!h.messages) h.messages = [];
                            chatCfg.history = h;
                        }
                    }
                }
            }
        }
    } catch (e) {
        console.error("patchChatImageToken server error:", e);
        return false;
    }
    return patched;
}

/// One rendered pass can start a resolution for every message that carries a token. Each one ends in
/// patchChatImageToken, which reads the WHOLE session's messages, edits one, and writes the array back,
/// so two in flight at once lose one message's [image] note (last writer wins; seen in
/// e2e/chatImageNotes.spec.js, user intro left un-annotated). Run them one after another.
let _resolveChain = Promise.resolve();
function resolveChatImagesSerial(msgIndex) {
    let run = _resolveChain.then(function() { return resolveChatImages(msgIndex); });
    _resolveChain = run.catch(function(e) { console.error("resolveChatImages failed:", e); });
    return run;
}

/**
 * Resolve all image tokens in a message one at a time, patching after each.
 * Port of Ux7 chat.js:322-375.
 */
async function resolveChatImages(msgIndex) {
    if (!am7imageTokens) return;
    // Skip during streaming
    if (chatCfg.streaming) return;
    /// Skip while doPeek is loading: it sets the characters before it replaces the history, so the history on
    /// screen can belong to other characters. doPeek re-arms the renderer guards when it finishes.
    if (chatCfg.peek || !inst) return;
    /// The session this pass resolves for. Every patch is pinned to it (see patchChatImageToken).
    let passInst = inst;
    let maxIterations = 10;
    let iteration = 0;
    /// Attempts per token string this pass, so a patch that does not land (PBAC, race) cannot loop.
    /// Counted against the number of occurrences, not a set: a reply with ${image.casual} twice needs
    /// two resolutions (each patch rewrites only the first un-annotated occurrence).
    let attempted = new Map();
    let occurrences = null;
    /// objectIds resolved in this pass, excluded from later tag searches alongside the ids already in
    /// the message, so repeated identical tag tokens pick (or generate) different images.
    let usedIds = new Set();

    while (iteration < maxIterations) {
        iteration++;
        if (inst !== passInst || chatCfg.peek) break;

        let msgs = chatCfg.history ? chatCfg.history.messages : null;
        if (!msgs || !msgs[msgIndex]) return;
        let msg = msgs[msgIndex];
        if (!msg.content) return;

        let character = msg.role === "user" ? chatCfg.user : chatCfg.system;
        if (!character) return;

        /// Visible text only: a token a thinking model wrote inside <think>/<private> is never resolved (it used to take
        /// the image meant for the visible token, or generate one nobody sees).
        let tokens = am7imageTokens.visibleTokens(msg.content);
        if (!occurrences) {
            occurrences = new Map();
            for (let token of tokens) occurrences.set(token.match, (occurrences.get(token.match) || 0) + 1);
        }

        // First token that is unresolved, not yet cached, or still missing its [image] note
        // (aiDocs/ChatWardrobeTokensDesign.md §3.4b — the note also backfills older chats).
        let pending = null;
        for (let token of tokens) {
            if ((attempted.get(token.match) || 0) >= (occurrences.get(token.match) || 1)) continue;
            if (!token.id || !am7imageTokens.cache[token.id] || am7imageTokens.needsImageNote(msg.content, token.match)) {
                pending = token;
                break;
            }
        }

        if (!pending) break;
        attempted.set(pending.match, (attempted.get(pending.match) || 0) + 1);

        /// Every image already in the conversation (any message), plus those resolved this pass, is excluded, so a tag
        /// token never re-shares a picture the chat has already shown; when no other image matches the tags, resolve
        /// falls through to generating a new one.
        let exclude = new Set(usedIds);
        for (let cm of msgs) {
            if (!cm || !cm.content || cm.content.indexOf("${image.") < 0) continue;
            for (let token of am7imageTokens.parse(cm.content)) if (token.id) exclude.add(token.id);
        }

        try {
            let resolved = await am7imageTokens.resolve(pending, character, { exclude: exclude });
            if (!resolved || !resolved.image) break;
            /// The resolve can take minutes (SD generation). If the session or this role's character changed
            /// meanwhile, the image belongs to a character no longer in this chat: drop it, never patch it.
            let nowChar = msg.role === "user" ? chatCfg.user : chatCfg.system;
            if (inst !== passInst || chatCfg.peek || !nowChar || nowChar.objectId !== character.objectId) break;
            usedIds.add(resolved.image.objectId);
            let resolvedToken = pending.id
                ? pending.match
                : "${image." + resolved.image.objectId + "." + pending.tags.join(",") + "}";
            if (!pending.id || am7imageTokens.needsImageNote(msg.content, pending.match)) {
                let caption = await am7imageTokens.describeImage(resolved.image.objectId);
                let note = am7imageTokens.buildImageNote(character, pending.tags, caption);
                if (inst !== passInst) break;
                await patchChatImageToken([{ from: pending.match, to: resolvedToken + note, role: msg.role, content: msg.content }], passInst);
            }
        } catch (e) {
            console.error("Error resolving image token:", pending.match, e);
            break;
        }
    }
    // Clear memoized HTML so re-render picks up resolved images
    clearFormattedCache();
    m.redraw();
}

// ── Chat send ───────────────────────────────────────────────────────

// Throttled redraw for streaming updates — ~15fps to avoid layout thrashing in Firefox
let _streamRedrawTimer = 0;
function scheduleStreamRedraw() {
    if (!_streamRedrawTimer) {
        _streamRedrawTimer = setTimeout(function() {
            _streamRedrawTimer = 0;
            m.redraw();
        }, 66); // ~15fps — smooth enough for text streaming, much easier on Firefox
    }
}

function newChatStream() {
    let cfg = {
        streamId: undefined,
        request: undefined,
        onchatstart: function(id) {
            cfg.streamId = id;
            chatCfg.streaming = true;
            chatCfg.streamText = "";
            m.redraw();
        },
        onchatupdate: function(id, data) {
            if (cfg.streamId !== id) return;
            chatCfg.streamText += (data || "");
            scheduleStreamRedraw();
        },
        onchatcomplete: function(id) {
            if (cfg.streamId !== id) return;
            chatCfg.streaming = false;
            chatCfg.pending = false;
            if (chatCfg.streamText) {
                if (!chatCfg.history.messages) chatCfg.history.messages = [];
                chatCfg.history.messages.push({ role: "assistant", content: chatCfg.streamText });
            }
            chatCfg.streamText = "";
            _streamCache.text = "";
            _streamCache.formatted = "";
            getHistory().then(function(h) {
                if (h) {
                    if (!h.messages) h.messages = [];
                    chatCfg.history = h;
                    clearFormattedCache();
                    if (hasWardrobeTokens(h.messages, 2)) refreshActiveApparel();
                }
                m.redraw();
            });
            page.chatStream = null;
        },
        onchaterror: function(id, err) {
            if (cfg.streamId !== id) return;
            chatCfg.streaming = false;
            _streamCache.text = "";
            _streamCache.formatted = "";
            chatCfg.pending = false;
            chatCfg.streamText = "";
            page.chatStream = null;
            // A switched-off LLM (service_disabled) is an operator setting, not a fault: show the server's sentence.
            let off = serviceDisabledInfo(err);
            if (off) page.toast("warn", off.message, 8000);
            else page.toast("error", "Chat error: " + (err || "unknown"));
            m.redraw();
        }
    };
    return cfg;
}

async function doAutoStart() {
    if (!inst || !chatCfg.chat) return;
    let startMode = (chatCfg.chat.startMode || "").toLowerCase();
    if (startMode !== "system") return;
    // Only auto-start if conversation has no messages yet
    if (chatCfg.history.messages && chatCfg.history.messages.length > 0) return;
    // Send empty string to trigger system-start
    chatCfg.pending = true;
    m.redraw();
    // Yield to renderer so pending indicator is visible before stream connects
    await new Promise(function(r) { requestAnimationFrame(r); });
    try {
        let stream = newChatStream();
        page.chatStream = stream;
        LLMConnector.streamChat(inst.entity, "", stream);
        // Don't clear pending here — onchatstart/onchatcomplete/onchaterror handle it
    } catch (e) {
        try {
            let resp = await LLMConnector.chat(inst.entity, "");
            let content = LLMConnector.extractContent(resp);
            if (content) {
                if (!chatCfg.history.messages) chatCfg.history.messages = [];
                chatCfg.history.messages.push({ role: "assistant", content: content });
            }
        } catch (e2) {
            console.warn("Auto-start failed:", e2);
        }
        chatCfg.pending = false;
        m.redraw();
    }
}

async function doSend(message) {
    if (!inst || !message || !message.trim()) return;

    // Phase 6a: If streaming, interrupt current stream and resend
    if (chatCfg.streaming) {
        try { LLMConnector.cancelStream(inst.entity); } catch(e) {}
        chatCfg.streaming = false;
        chatCfg.streamText = "";
        page.chatStream = null;
        // Brief pause to let cancel propagate
        await new Promise(function(r) { setTimeout(r, 200); });
    }

    chatCfg.pending = true;
    if (!chatCfg.history.messages) chatCfg.history.messages = [];
    chatCfg.history.messages.push({ role: "user", content: message });
    m.redraw();
    let outgoing = withMetrics(message);

    try {
        let stream = newChatStream();
        page.chatStream = stream;
        LLMConnector.streamChat(inst.entity, outgoing, stream);
        // Don't clear pending here — onchatstart/onchatcomplete/onchaterror handle it
    } catch (e) {
        // Fallback to buffered chat
        try {
            let resp = await LLMConnector.chat(inst.entity, outgoing);
            let content = LLMConnector.extractContent(resp);
            if (content) {
                if (!chatCfg.history.messages) chatCfg.history.messages = [];
                chatCfg.history.messages.push({ role: "assistant", content: content });
            }
        } catch (e2) {
            let off = serviceDisabledInfo(e2);
            if (off) page.toast("warn", off.message, 8000);
            else page.toast("error", "Chat failed: " + (e2.message || e2));
        }
        chatCfg.pending = false;
        m.redraw();
    }
}

/// Toolbar overflow "Clear history": wipes the session's messages on the server, so ask first.
async function confirmClearHistory() {
    if (!inst) return false;
    let name = inst.api.name ? inst.api.name() : null;
    let ok = await Dialog.confirm({
        title: "Clear history",
        message: "Clear all messages in \"" + (name || "this chat") + "\"? This cannot be undone.",
        confirmLabel: "Clear",
        confirmIcon: "delete_sweep",
        destructive: true
    });
    if (!ok) return false;
    await doCancel();
    return true;
}

async function doCancel() {
    chatCfg.pending = false;
    chatCfg.streaming = false;
    chatCfg.history = { messages: [] };
    if (inst && inst.api.objectId()) {
        try {
            await m.request({
                method: 'POST',
                url: applicationPath + "/rest/chat/clear",
                withCredentials: true,
                body: {
                    schema: inst.model.name,
                    objectId: inst.api.objectId(),
                    uid: page.uid()
                }
            });
        } catch(e) { /* ignore */ }
    }
    m.redraw();
}

function doDelete() {
    if (!inst) return;
    // Use the confirm dialog callback pattern — the actual deletion and UI refresh
    // must happen INSIDE the callback, not after deleteSession returns (which is immediate).
    LLMConnector.deleteSession(inst.entity, false, async function() {
        doClear();
        await ConversationManager.refresh();
        ConversationManager.autoSelectFirst();
        m.redraw();
    });
}

// ── Edit mode ───────────────────────────────────────────────────────

function toggleEditMode() {
    if (editMode) {
        // Exiting edit mode — save all changes (edits + deletions)
        saveEdits();
        return;
    }
    editMode = true;
    deletedIndices.clear();
    clearFormattedCache();
    m.redraw();
}

async function saveEdits() {
    if (!inst || !chatCfg.history.messages) return;
    let entity = inst.entity;
    if (!entity || !entity.session || !entity.sessionType) {
        console.error("No session available for edit save");
        editMode = false; deletedIndices.clear(); return;
    }

    // Fetch the full server session record with messages (Ux7 pattern: viewQuery + messages in request)
    let q = am7view.viewQuery(am7model.newInstance(entity.sessionType));
    q.field("id", entity.session.id);
    q.cache(false);
    q.entity.request.push("messages");
    let qr;
    try {
        qr = await page.search(q);
    } catch (e) {
        console.error("Failed to fetch session for edit save:", e);
        editMode = false; deletedIndices.clear(); return;
    }
    if (!qr || !qr.results || !qr.results.length) {
        console.error("Server session record not found for edit save");
        editMode = false; deletedIndices.clear(); return;
    }
    let req = qr.results[0];
    if (!req.messages || !req.messages.length) {
        console.error("Server session has no messages");
        editMode = false; deletedIndices.clear(); return;
    }

    // Calculate offset: system/template messages at start of server record
    // that are not shown in the display
    let displayMsgs = chatCfg.history.messages;
    let offset = req.messages.length - displayMsgs.length;
    if (offset < 0) offset = 0;

    // Apply edits from textareas (preserve roles)
    for (let i = 0; i < displayMsgs.length; i++) {
        if (deletedIndices.has(i)) continue;
        let el = document.getElementById("editMessage-" + i);
        if (el && (i + offset) < req.messages.length) {
            req.messages[i + offset].content = el.value;
        }
    }

    // Remove deleted messages (reverse order to preserve indices)
    let sorted = Array.from(deletedIndices).sort(function(a, b) { return b - a; });
    for (let idx of sorted) {
        let serverIdx = idx + offset;
        if (serverIdx >= 0 && serverIdx < req.messages.length) {
            req.messages.splice(serverIdx, 1);
        }
    }

    // Patch server with edited messages
    await page.patchObject(req);
    editMode = false;
    deletedIndices.clear();

    // Clear cache and re-peek from server (matches Ux75 pattern)
    am7client.clearCache();
    clearFormattedCache();
    chatCfg.peek = false;
    chatCfg.history = { messages: [] };
    await doPeek();
    m.redraw();
}

// ── Render helpers ──────────────────────────────────────────────────

// Memoization cache: avoids re-running regex processing for unchanged messages.
// Key = msg content + role, value = formatted HTML string.
// Cleared on history reload or edit mode toggle.
let _formattedCache = new Map();

function clearFormattedCache() {
    _formattedCache.clear();
    _streamCache.text = "";
    _streamCache.formatted = "";
}

function getFormattedContent(content, msg, idx) {
    /// hideThoughts MUST be part of the cache key — without it, toggling the
    /// show/hide-thoughts button has no visible effect on already-rendered
    /// messages because the cached HTML is returned unchanged.
    let cacheKey = msg.role + ":" + idx + ":" + (hideThoughts ? "h" : "s") + (showMcpContext ? "m" : "") + ":" + content;
    let cached = _formattedCache.get(cacheKey);
    if (cached !== undefined) return cached;

    /// Wardrobe chips first: telling "failed" from "pending" needs the <private>[wardrobe] note that
    /// pruneForDisplay is about to strip (chat/wardrobeTokens.js).
    let processed = ChatTokenRenderer.processWardrobeTokens(content);
    processed = ChatTokenRenderer.pruneForDisplay(processed, hideThoughts);
    /// Strip <think>/<thought>/<private> when hidden; when shown, wrap them in a
    /// visible styled <details> block (see ChatTokenRenderer.renderThoughts).
    processed = ChatTokenRenderer.renderThoughts(processed, hideThoughts);
    // 1. Strip MCP blocks before markdown (they contain XML that marked would escape);
    //    the LLM Debug drawer's "Show MCP context in chat" renders them as cards instead.
    processed = ChatTokenRenderer.processMcpTokens(processed, showMcpContext);

    // 2. Extract image/audio tokens into placeholders before markdown rendering.
    //    marked.parse() would escape ${...} and the <img>/<button> HTML they produce.
    let characters = { system: chatCfg.system, user: chatCfg.user };
    let sessionId = inst ? inst.api.objectId() : null;
    let placeholders = [];
    processed = ChatTokenRenderer.processImageTokens(processed, msg.role, idx, characters, { resolvingImages: resolvingImages }, function(msgIdx) {
        return resolveChatImagesSerial(msgIdx);
    });
    processed = ChatTokenRenderer.processAudioTokens(processed, msg.role, idx, characters, sessionId);
    processed = ChatTokenRenderer.processCharacterRefs(processed);
    // Stash rendered HTML tokens as placeholders so marked doesn't escape them
    let phIdx = 0;
    processed = processed.replace(/<a\s[^>]*data-charref[^>]*>[\s\S]*?<\/a>/g, function(match) {
        let key = "\x00PH" + (phIdx++) + "\x00";
        placeholders.push({ key: key, html: match });
        return key;
    });
    processed = processed.replace(/<(?:img|button|span)\s[^>]*(?:data-token-key|data-audio-id)[^>]*>[\s\S]*?(?:<\/(?:button|span)>)?/g, function(match) {
        let key = "\x00PH" + (phIdx++) + "\x00";
        placeholders.push({ key: key, html: match });
        return key;
    });

    // 3. Emoji tooltips, then markdown rendering
    processed = emojiTooltips(processed);
    processed = formatContent(processed);

    // 4. Restore placeholders
    for (let ph of placeholders) {
        processed = processed.replace(ph.key, ph.html);
    }

    _formattedCache.set(cacheKey, processed);
    return processed;
}

function renderMessage(msg, idx) {
    let isUser = msg.role === "user";
    let content = msg.content || "";
    let isDeleted = deletedIndices.has(idx);

    // Edit mode: render textarea
    if (editMode) {
        return m("div", {
            class: "flex mb-3 " + (isUser ? "justify-end" : "justify-start") + (isDeleted ? " opacity-30 line-through" : ""),
            key: "msg-" + idx
        }, [
            m("div", { class: "max-w-[80%] w-full" }, [
                m("div", { class: "flex items-center gap-1 mb-1" }, [
                    m("span", { class: "text-xs opacity-60" }, isUser ? (chatCfg.user ? chatCfg.user.name : "You") : (chatCfg.system ? chatCfg.system.name : "Assistant")),
                    m("button", {
                        class: "text-xs px-1 rounded " + (isDeleted ? "text-green-500 hover:bg-green-50" : "text-red-400 hover:bg-red-50"),
                        onclick: function() {
                            if (isDeleted) deletedIndices.delete(idx);
                            else deletedIndices.add(idx);
                            m.redraw();
                        }
                    }, isDeleted ? "restore" : "delete")
                ]),
                m("textarea", {
                    id: "editMessage-" + idx,
                    class: "w-full px-3 py-2 rounded border border-gray-300 dark:border-gray-600 bg-white dark:bg-gray-800 text-gray-800 dark:text-white text-sm resize-y min-h-[60px]",
                    // Use oncreate to set initial value ONCE — avoids Mithril redraw overwriting user edits
                    oncreate: function(vnode) { vnode.dom.value = content; },
                    disabled: isDeleted
                })
            ])
        ]);
    }

    let char = isUser ? chatCfg.user : chatCfg.system;
    let name = isUser ? (chatCfg.user ? chatCfg.user.name : "You") : (chatCfg.system ? chatCfg.system.name : "Assistant");

    // Use memoized formatted content to avoid re-running regex processing on every redraw
    let formatted = getFormattedContent(content, msg, idx);

    /// Chatbox-style rows: the user's turn is a soft right-aligned bubble; the assistant's turn has no
    /// bubble — avatar + name above full-width prose.
    if (isUser) {
        return m("div", { class: "flex mb-3 justify-end", key: "msg-" + idx, "data-chat-role": "user" }, [
            m("div", { class: "max-w-[85%] flex flex-col items-end" }, [
                m("div", { class: "flex items-center gap-1.5 mb-1" }, [
                    m("div", { class: "text-xs opacity-60 mb-1" }, name),
                    renderAvatar(char, false, 20)
                ]),
                m("div", { class: "px-4 py-2 text-sm chat-prose rounded-2xl bg-gray-100 dark:bg-gray-800 text-gray-800 dark:text-gray-100" }, m.trust(formatted))
            ])
        ]);
    }
    return m("div", { class: "flex mb-3 justify-start", key: "msg-" + idx, "data-chat-role": "assistant" }, [
        m("div", { class: "w-full min-w-0" }, [
            m("div", { class: "flex items-center gap-1.5 mb-1" }, [
                renderAvatar(char, true, 24),
                m("div", { class: "text-xs opacity-60 mb-1 font-medium" }, name)
            ]),
            m("div", { class: "text-sm chat-prose text-gray-800 dark:text-gray-200 leading-relaxed" }, m.trust(formatted))
        ])
    ]);
}

/// Character avatar: portrait thumbnail (click to view) with gender fallback; a robot for an assistant with no character.
function renderAvatar(char, isAssistant, size) {
    if (char && char.profile && char.profile.portrait) {
        let pp = char.profile.portrait;
        let thumbUrl = applicationPath + "/thumbnail/" + am7client.dotPath(am7client.currentOrganization) + "/data.data" + (pp.groupPath || "") + "/" + (pp.name || "") + "/96x96";
        return m("img", {
            src: thumbUrl,
            class: "rounded-full shrink-0 cursor-pointer object-cover",
            style: "width:" + size + "px;height:" + size + "px",
            onclick: function() { if (page.imageView) page.imageView(pp); },
            onerror: function(e) { e.target.style.display = "none"; }
        });
    }
    if (char) {
        return m("span", { class: "material-icons-outlined text-gray-400 shrink-0", style: "font-size:" + size + "px" }, char.gender === "female" ? "woman" : "man");
    }
    if (isAssistant) {
        return m("span", { class: "material-symbols-outlined text-gray-400 shrink-0", style: "font-size:" + size + "px" }, "smart_toy");
    }
    return null;
}

// Configure marked for chat rendering — Ux7 uses marked.parse() for full markdown
marked.setOptions({
    breaks: true,       // Convert \n to <br>
    gfm: true,          // GitHub-flavored markdown (tables, strikethrough, etc.)
    headerIds: false,    // Don't generate id attributes on headers
    mangle: false        // Don't mangle email addresses
});

function formatContent(text) {
    if (!text) return "";
    try {
        return marked.parse(text);
    } catch(e) {
        // Fallback: escape and linebreak only
        return text.replace(/&/g, "&amp;").replace(/</g, "&lt;").replace(/>/g, "&gt;").replace(/\n/g, '<br>');
    }
}

// During streaming, limit how many older messages we render to reduce Firefox layout work.
// When not streaming, render all messages.
const MAX_VISIBLE_MESSAGES_STREAMING = 30;

function renderMessages() {
    let msgs = chatCfg.history.messages || [];
    if (!chatCfg.streaming || msgs.length <= MAX_VISIBLE_MESSAGES_STREAMING) {
        return msgs.map(renderMessage);
    }
    // During streaming with many messages, only render the tail
    let start = msgs.length - MAX_VISIBLE_MESSAGES_STREAMING;
    let truncated = m("div", {
        class: "text-center text-xs text-gray-400 py-2",
        key: "msg-truncated"
    }, start + " earlier messages hidden during streaming");
    let visible = [];
    for (let i = start; i < msgs.length; i++) {
        visible.push(renderMessage(msgs[i], i));
    }
    return [truncated].concat(visible);
}

let _streamCache = { text: "", formatted: "" };

function renderStreamingMessage() {
    if (!chatCfg.streaming || !chatCfg.streamText) return null;
    let raw = chatCfg.streamText;
    /// Re-process when the streaming text changes OR when the
    /// hideThoughts toggle was flipped while a stream is active.
    let cacheTag = raw + "|" + (hideThoughts ? "h" : "s");
    if (cacheTag !== _streamCache.text) {
        let content = ChatTokenRenderer.pruneForDisplay(raw, hideThoughts);
        content = ChatTokenRenderer.renderThoughts(content, hideThoughts);
        _streamCache.text = cacheTag;
        _streamCache.formatted = formatContent(content);
    }
    return m("div", { class: "flex mb-3 justify-start" }, [
        m("div", { class: "w-full min-w-0" }, [
            m("div", { class: "flex items-center gap-1.5 mb-1" }, [
                renderAvatar(chatCfg.system, true, 24),
                m("div", { class: "text-xs opacity-60 mb-1 font-medium" }, chatCfg.system ? chatCfg.system.name : "Assistant")
            ]),
            m("div", { class: "text-sm chat-prose text-gray-800 dark:text-gray-200 leading-relaxed" }, [
                m.trust(_streamCache.formatted),
                m("span", { class: "inline-block w-2 h-4 bg-blue-500 animate-pulse ml-1" })
            ])
        ])
    ]);
}

function renderPendingIndicator() {
    // Show pending when waiting for response AND no stream text has arrived yet.
    // Once streamText is non-empty, renderStreamingMessage takes over.
    if (!chatCfg.pending) return null;
    if (chatCfg.streaming && chatCfg.streamText) return null;
    return m("div", { class: "flex justify-start mb-3" }, [
        m("div", { class: "flex items-center gap-2 text-sm text-gray-400 py-1" }, [
            m("span", { class: "material-symbols-outlined animate-spin", style: "font-size:16px" }, "progress_activity"),
            "Thinking..."
        ])
    ]);
}

// ── Shared bits ─────────────────────────────────────────────────────

function iconButton(icon, title, onclick, opts) {
    opts = opts || {};
    return m("button", Object.assign({
        type: "button",
        class: "p-1.5 rounded-md inline-flex items-center gap-1 transition-colors disabled:opacity-40 " + (opts.active
            ? "text-blue-600 bg-blue-50 dark:text-blue-400 dark:bg-blue-900/30"
            : "text-gray-500 dark:text-gray-400 hover:bg-gray-100 dark:hover:bg-gray-800"),
        title: title,
        "aria-label": title,
        onclick: onclick
    }, opts.attrs || {}), [
        m("span", { class: "material-symbols-outlined", style: "font-size:" + (opts.size || 20) + "px" }, icon),
        opts.label ? m("span", { class: "text-xs" }, opts.label) : null
    ]);
}

async function openNewSession() {
    showNewSession = true;
    newSessionSelectedChatConfig = null;
    newSessionSelectedPromptConfig = null;
    newSessionSelectedPromptTemplate = null;
    newSessionName = "";
    m.redraw();
    await loadNewSessionDefaults();
    await updateNewSessionDefaultName();
}

// ── Left: sessions sidebar ──────────────────────────────────────────

function renderSessionsSidebar() {
    if (fullMode || !sessionsOpen) return null;
    return m("aside", {
        class: "w-64 shrink-0 flex flex-col min-h-0 border-r border-gray-200 dark:border-gray-800 bg-gray-50 dark:bg-gray-900 max-md:absolute max-md:inset-y-0 max-md:left-0 max-md:z-30 max-md:shadow-xl",
        style: "contain: layout style;",
        "data-testid": "chat-sessions-sidebar"
    }, [
        m("div", { class: "p-2 shrink-0" }, [
            m("button", {
                class: "w-full flex items-center gap-2 px-3 py-2 rounded-lg text-sm font-medium bg-blue-600 text-white hover:bg-blue-500",
                title: "New chat",
                "data-testid": "chat-new-session",
                onclick: openNewSession
            }, [
                m("span", { class: "material-symbols-outlined", style: "font-size:18px" }, "edit_square"),
                "New chat"
            ])
        ]),
        m("div", { class: "flex-1 min-h-0 flex flex-col" }, [
            m(ConversationManager.SidebarView, { hideNew: true })
        ])
    ]);
}

// ── Header ──────────────────────────────────────────────────────────

function renderToolbar() {
    let sessionMeta = inst ? ConversationManager.getSelectedSession() : null;
    let sessionTitle = null;
    let sessionIcon = null;
    if (sessionMeta) {
        sessionTitle = sessionMeta.chatTitle || sessionMeta.name || "Chat";
        sessionIcon = sessionMeta.chatIcon || null;
    } else if (inst) {
        sessionTitle = inst.api.name ? inst.api.name() : "Chat";
    } else {
        sessionTitle = "No session";
    }
    let bgActivity = LLMConnector.bgActivity;
    let subtitle = [chatCfg.system, chatCfg.user].filter(Boolean).map(function(c) { return c.firstName || c.name; }).join(" & ");

    return m("div", { class: "flex items-center gap-2 px-3 h-12 border-b border-gray-200 dark:border-gray-800 bg-white dark:bg-gray-950 shrink-0" }, [
        fullMode ? null : iconButton(sessionsOpen ? "left_panel_close" : "left_panel_open", sessionsOpen ? "Hide sessions" : "Sessions",
            function() { sessionsOpen = !sessionsOpen; m.redraw(); }, { attrs: { "data-testid": "chat-sessions-toggle" } }),
        sessionIcon ? (sessionIcon.match(/^[a-z0-9_]+$/)
            ? m("span", { class: "material-symbols-outlined text-gray-400", style: "font-size:18px" }, sessionIcon)
            : m("span", { style: "font-size:16px; line-height:1;" }, sessionIcon)
        ) : null,
        m("div", { class: "min-w-0 flex items-baseline gap-2" }, [
            m("h2", { class: "text-sm font-semibold text-gray-800 dark:text-white truncate max-w-xs" }, sessionTitle),
            inst && subtitle ? m("span", { class: "hidden sm:inline text-xs text-gray-400 truncate", "data-testid": "chat-header-characters" }, subtitle) : null
        ]),
        bgActivity && bgActivity.icon ? m("span", {
            class: "material-symbols-outlined text-blue-500 animate-spin",
            style: "font-size:16px",
            title: bgActivity.label || ""
        }, bgActivity.icon) : null,
        m("div", { class: "ml-auto flex items-center gap-0.5", "data-chat-toolbar": "actions" }, [
            inst ? iconButton(panelOpen ? "right_panel_close" : "right_panel_open", "Conversation panel",
                function() { panelOpen = !panelOpen; m.redraw(); },
                { active: panelOpen, attrs: { "aria-pressed": panelOpen ? "true" : "false", "data-testid": "chat-panel-toggle" } }) : null,
            iconButton("more_horiz", "More chat actions", openChatOverflow, { attrs: { "aria-haspopup": "menu", "data-testid": "chat-overflow" } })
        ])
    ]);
}

/**
 * The header's session menu (components/contextMenu.js items). Each item keeps the title its old toolbar
 * button had, so existing selectors still find it once the menu is open. Exported for Vitest.
 */
export function chatOverflowItems() {
    let items = [];
    let hasMessages = !!(inst && chatCfg.history.messages && chatCfg.history.messages.length > 0);
    if (inst && (hasMessages || editMode)) {
        items.push({ label: editMode ? "Save edits" : "Edit messages", icon: editMode ? "check" : "edit_note",
            attrs: { "data-testid": "chat-edit", title: editMode ? "Save edits" : "Edit messages" },
            action: toggleEditMode });
    }
    if (hasMessages) {
        items.push({ label: "Export chat", icon: "download", attrs: { "data-testid": "chat-export", title: "Export chat" }, action: function() {
            let name = inst.api.name ? inst.api.name() : "chat";
            ChatExport.exportChat(chatCfg.history, name, "markdown", chatCfg);
        } });
    }
    if (inst) {
        let debugShowing = panelOpen && panelTab === "debug";
        items.push({ label: debugShowing ? "Hide LLM Debug" : "LLM Debug", icon: "bug_report",
            attrs: { "data-testid": "chat-llm-debug", title: debugShowing ? "Hide the LLM debug panel" : "Show the LLM debug panel for this chat" },
            action: function() { togglePanel("debug"); } });
    }
    items.push({ label: fullMode ? "Exit fullscreen" : "Fullscreen", icon: fullMode ? "close_fullscreen" : "open_in_full",
        attrs: { "data-testid": "chat-fullscreen", title: fullMode ? "Exit fullscreen" : "Fullscreen" },
        action: function() { fullMode = !fullMode; m.redraw(); } });
    if (inst) {
        items.push({ divider: true });
        items.push({ label: "Clear history", icon: "delete_sweep", attrs: { "data-testid": "chat-clear-history", title: "Clear history" }, action: confirmClearHistory });
        items.push({ label: "Delete session", icon: "delete", attrs: { "data-testid": "chat-delete-session", title: "Delete session" }, action: doDelete });
    }
    return items;
}

/// The emoji picker lives in the media feature's lazily loaded chunk (components/emoji.js). Loaded on first
/// use rather than read through page.components.emoji, whose lazy getter returns null on first access and
/// never redraws.
let emojiApi = null;
let emojiLoad = null;
function ensureEmoji() {
    if (emojiApi) return Promise.resolve(emojiApi);
    if (!emojiLoad) {
        emojiLoad = import('../components/emoji.js').then(function(mod) {
            emojiApi = mod.emoji;
            m.redraw();
            return emojiApi;
        }).catch(function(e) {
            emojiLoad = null;
            console.error('chat: emoji picker failed to load', e);
            return null;
        });
    }
    return emojiLoad;
}

/// Hover tooltips on emojis in messages (Ux7 ran emoji.markdownEmojis before marked). Until the emoji
/// chunk and its dictionary are loaded the text passes through unchanged; once they are, the formatted
/// cache is dropped so already-rendered messages pick the tooltips up.
let emojiTipLoad = null;
function emojiTooltips(text) {
    if (emojiApi && emojiApi.emojis()) return emojiApi.tooltipEmojis(text);
    if (!emojiTipLoad) {
        emojiTipLoad = ensureEmoji().then(function(api) {
            return api ? api.loadEmojiDict() : null;
        }).then(function() {
            if (emojiApi && emojiApi.emojis()) {
                clearFormattedCache();
                m.redraw();
            }
        }).catch(function(e) {
            console.warn('chat: emoji tooltips unavailable', e);
        });
    }
    return text;
}

/** Open the session menu under its button (keyboard activation has no pointer position). */
function openChatOverflow(e) {
    let r = e && e.currentTarget && e.currentTarget.getBoundingClientRect ? e.currentTarget.getBoundingClientRect() : null;
    let at = r ? { clientX: Math.max(8, r.right - 180), clientY: r.bottom + 4 } : { clientX: e ? e.clientX : 0, clientY: e ? e.clientY : 0 };
    contextMenu.show({
        preventDefault: function () { if (e && e.preventDefault) e.preventDefault(); },
        stopPropagation: function () { if (e && e.stopPropagation) e.stopPropagation(); },
        clientX: at.clientX, clientY: at.clientY
    }, chatOverflowItems());
}

// ── Right: conversation panel ───────────────────────────────────────

/// What LLMDebugPanel.SessionView shows for the active chat; the callbacks drive this view's own state.
function sessionDebugInfo() {
    if (!inst) return null;
    let meta = ConversationManager.getSelectedSession() || {};
    let pc = inst.api.promptConfig ? inst.api.promptConfig() : null;
    let pt = inst.api.promptTemplate ? inst.api.promptTemplate() : null;
    let cc = chatCfg.chat;
    let ctx = ContextPanel.getData();
    let session = inst.entity ? inst.entity.session : null;
    /// Last turn's memory.timeline note and memory.relationship lines (workflow trace detail); null when absent.
    let wfInfo = WorkflowSessionPanel.cachedInfo(inst.api.objectId());
    return {
        sessionId: inst.api.objectId(),
        timelineNote: timelineNoteFromInfo(wfInfo),
        relationship: relationshipFromInfo(wfInfo),
        requestId: session && session.objectId ? session.objectId : null,
        name: meta.chatTitle || meta.name || (inst.api.name ? inst.api.name() : null),
        model: cc && cc.model ? cc.model : null,
        rating: cc && cc.rating ? String(cc.rating).toUpperCase() : null,
        chatConfigName: cc && cc.name ? cc.name : null,
        promptConfigName: pc && pc.name ? pc.name : null,
        promptTemplateName: pt && pt.name ? pt.name : null,
        contextType: meta.contextType || null,
        hideThoughts: hideThoughts,
        onToggleThoughts: function() { hideThoughts = !hideThoughts; m.redraw(); },
        showMcp: showMcpContext,
        onToggleMcp: function() { showMcpContext = !showMcpContext; clearFormattedCache(); m.redraw(); },
        summarizing: !!(ctx && ctx.summarizing),
        contextRefs: ctx && ctx.contextRefs ? ctx.contextRefs : [],
        onCancelSummarize: function(objectId) { ContextPanel.cancelSummarize(objectId); },
        onRetrySummarize: function(objectId) { ContextPanel.retrySummarize(objectId); },
        canExtract: !!MemoryPanel.getChatRequestObjectId(),
        extracting: MemoryPanel.isExtracting(),
        onExtractMemories: function() { MemoryPanel.forceExtract(); }
    };
}

const PANEL_TABS = [
    { id: "settings", icon: "tune", title: "Settings" },
    { id: "context", icon: "attach_file", title: "Context" },
    { id: "memories", icon: "psychology", title: "Memories" },
    { id: "characters", icon: "groups", title: "Characters" },
    { id: "debug", icon: "bug_report", title: "LLM Debug" }
];

function configRow(label, name, icon, libraryType) {
    function openConfigPicker(e) {
        e.stopPropagation();
        ObjectPicker.openLibrary({
            libraryType: libraryType,
            title: "Select " + label,
            onSelect: function (obj) {
                ContextPanel.attach(libraryType, obj.objectId).then(function () {
                    am7client.clearCache("olio.llm.chatRequest");
                    doPeek();
                }).catch(function (e) { console.warn("Config attach failed:", e); });
                m.redraw();
            }
        }).catch(function(err) {
            console.error("[configRow] Picker open failed:", err);
            page.toast("error", "Failed to open picker: " + (err.message || err));
        });
    }
    return m("button", {
        type: "button",
        class: "w-full flex items-center gap-2 px-3 py-2 rounded-lg border border-gray-200 dark:border-gray-700 hover:bg-gray-50 dark:hover:bg-gray-800 text-left",
        onclick: openConfigPicker,
        title: "Change " + label + " (" + (name || "None") + ")",
        "data-config-row": libraryType
    }, [
        m("span", { class: "material-symbols-outlined text-gray-400", style: "font-size:18px" }, icon),
        m("span", { class: "min-w-0 flex-1" }, [
            m("span", { class: "block text-[11px] text-gray-500 dark:text-gray-400" }, label),
            m("span", { class: "block text-sm text-gray-800 dark:text-gray-100 truncate" }, name || "None")
        ]),
        m("span", { class: "material-symbols-outlined text-gray-400", style: "font-size:16px" }, "chevron_right")
    ]);
}

function infoRow(label, value, field) {
    return m("div", { class: "flex items-center justify-between px-1 py-1 text-xs" }, [
        m("span", { class: "text-gray-500 dark:text-gray-400" }, label),
        m("span", { class: "text-gray-800 dark:text-gray-100 truncate ml-2", "data-settings-field": field }, value || "—")
    ]);
}

function panelSection(title, children) {
    return m("div", { class: "mb-4" }, [
        m("div", { class: "text-[11px] font-semibold uppercase tracking-wide text-gray-400 mb-2 px-1" }, title),
        children
    ]);
}

/// Changes when a turn adds messages, so the workflow panels re-read the session (trace, instance).
function turnKey() {
    return chatCfg.history && chatCfg.history.messages ? chatCfg.history.messages.length : 0;
}

function renderSettingsTab() {
    let cc = chatCfg.chat;
    let pc = inst.api.promptConfig ? inst.api.promptConfig() : null;
    let pt = inst.api.promptTemplate ? inst.api.promptTemplate() : null;
    return m("div", { class: "p-3", "data-testid": "chat-panel-settings" }, [
        panelSection("Configuration", m("div", { class: "space-y-2" }, [
            configRow("Chat Config", cc ? cc.name : null, "settings", "chatConfig"),
            configRow("Prompt", (pc && pc.name) || (pt && pt.name) || null, "edit_note", "promptTemplate")
        ])),
        panelSection("Workflow", m(WorkflowSessionPanel.SettingsView, { chatRequestObjectId: inst.api.objectId(), turnKey: turnKey() })),
        panelSection("Model", m("div", { class: "rounded-lg bg-gray-50 dark:bg-gray-800/60 px-2 py-1" }, [
            infoRow("Model", cc ? cc.model : null, "model"),
            infoRow("Rating", cc && cc.rating ? String(cc.rating).toUpperCase() : null, "rating"),
            infoRow("Start mode", cc && cc.startMode ? String(cc.startMode).toLowerCase() : null, "startMode")
        ]))
    ]);
}

function renderCharactersTab() {
    let link = "inline-flex items-center gap-1 text-xs text-blue-600 dark:text-blue-400 hover:underline";
    let busy = chatCfg.peek;
    let btn = "px-2 py-0.5 text-xs rounded border border-gray-300 dark:border-gray-600 text-gray-700 dark:text-gray-200 hover:bg-gray-100 dark:hover:bg-gray-800 disabled:opacity-50";
    function slotActions(role, label, has) {
        let field = role === "system" ? "systemCharacter" : "userCharacter";
        return m("div", { class: "flex gap-2 mt-1" }, [
            m("button", { type: "button", class: btn, disabled: busy, "data-testid": "chat-char-set-" + role,
                onclick: function() { pickSessionCharacter(field, label); } }, has ? "Change…" : "Set…"),
            has ? m("button", { type: "button", class: btn, disabled: busy, "data-testid": "chat-char-clear-" + role,
                onclick: function() { ContextPanel.detach(field); } }, "Clear") : null
        ]);
    }
    function card(role, label) {
        let ch = chatCfg[role];
        if (!ch) {
            return m("div", { class: "flex items-center gap-3 p-3 rounded-lg border border-dashed border-gray-300 dark:border-gray-700 mb-3", "data-testid": "chat-char-empty-" + role }, [
                m("div", { class: "min-w-0 flex-1" }, [
                    m("div", { class: "text-[11px] uppercase tracking-wide text-gray-400" }, label),
                    m("div", { class: "text-sm text-gray-400" }, "None"),
                    slotActions(role, label, false)
                ])
            ]);
        }
        let ap = activeApparel[role];
        let portrait;
        if (ch.profile && ch.profile.portrait) {
            let pp = ch.profile.portrait;
            let thumbUrl = applicationPath + "/thumbnail/" + am7client.dotPath(am7client.currentOrganization) + "/data.data" + pp.groupPath + "/" + pp.name + "/256x256";
            portrait = m("img", {
                src: thumbUrl,
                class: "rounded-lg shadow cursor-pointer hover:opacity-90 shrink-0",
                style: "width:96px;height:96px;object-fit:cover",
                title: "View portrait",
                onclick: function() { page.imageView(pp); }
            });
        } else {
            portrait = m("div", { class: "rounded-lg bg-gray-100 dark:bg-gray-800 flex items-center justify-center shrink-0", style: "width:96px;height:96px" },
                m("span", { class: "material-icons-outlined text-gray-400", style: "font-size:48px" }, ch.gender === "female" ? "woman" : "man"));
        }
        return m("div", { class: "flex gap-3 p-3 rounded-lg border border-gray-200 dark:border-gray-700 mb-3", "data-testid": "chat-char-links-" + role }, [
            portrait,
            m("div", { class: "min-w-0 flex-1 flex flex-col gap-1" }, [
                m("div", { class: "text-[11px] uppercase tracking-wide text-gray-400" }, label),
                m("div", { class: "text-sm font-medium text-gray-800 dark:text-gray-100 truncate" }, ch.name || ch.firstName || role),
                ch.objectId ? m("a", { href: objectViewHref("olio.charPerson", ch.objectId), target: "_blank", rel: "noopener", class: link, title: "Open " + (ch.name || ch.firstName || role), "data-testid": "chat-char-link-" + role }, [
                    m("span", { class: "material-symbols-outlined", style: "font-size:14px" }, "person"), "Open character"
                ]) : null,
                ap ? m("a", { href: objectViewHref("olio.apparel", ap.objectId), target: "_blank", rel: "noopener", class: link, title: "Open outfit: " + ap.name, "data-testid": "chat-outfit-link-" + role }, [
                    m("span", { class: "material-symbols-outlined", style: "font-size:14px" }, "checkroom"), ap.name
                ]) : m("span", { class: "text-xs text-gray-400" }, "No active outfit"),
                slotActions(role, label, true)
            ])
        ]);
    }
    let notes = [];
    if (!chatCfg.system && !chatCfg.user) {
        notes.push(m("div", { class: "text-xs text-gray-400 mb-3" }, "This chat's config has no characters."));
        /// A shared library config (e.g. the system Open Chat) can't be given characters by the user; offer a
        /// personal copy with the system default character + the user's own (POST /rest/chat/customize).
        if (MemoryPanel.canCustomize()) {
            notes.push(m("div", { class: "text-xs rounded-md px-2 py-1.5 mb-3 bg-blue-50 text-blue-800 dark:bg-blue-900/30 dark:text-blue-200", "data-testid": "chat-char-customize" }, [
                "Memories need a character pair. Customize creates your own Open Chat with the default assistant character and a character for you.",
                m("div", { class: "mt-1.5" }, m("button", { type: "button", class: btn, disabled: busy || MemoryPanel.isFixing(),
                    "data-testid": "chat-char-customize-btn", onclick: function() { MemoryPanel.customize(); } },
                    MemoryPanel.isFixing() ? "Customizing…" : "Customize"))
            ]));
        }
    }
    /// No "only used when both are set" note: since 2026-12-30 each character is used on its own, and the prompt
    /// template's section conditions decide which character text appears (ChatWorkflowDesign.md §3.3).
    if (templateUsesCharacters() === false) {
        notes.push(m("div", { class: "text-xs rounded-md px-2 py-1.5 mb-3 bg-amber-50 text-amber-800 dark:bg-amber-900/30 dark:text-amber-200", "data-testid": "chat-char-template-warning" },
            "This chat's prompt template" + (chatCfg.template.name ? " (\u201C" + chatCfg.template.name + "\u201D)" : "") + " doesn't use character fields, so characters have no effect on replies. Pick a template that does (e.g. memoryChat or rpg) in Settings."));
    }
    let tag = sessionConfigTag();
    let cfgName = chatCfg.chat ? chatCfg.chat.name : null;
    let ownCopy = tag && cfgName && cfgName.endsWith(tag);
    let hint = ownCopy
        ? "This chat has its own copy of its config. Changes apply from the next message, where the prompt template uses character fields."
        : "Changing a character gives this chat its own copy of " + (cfgName ? "\u201C" + cfgName + "\u201D" : "its config") + ", so other chats using it are unaffected. Changes apply from the next message, where the prompt template uses character fields.";
    return m("div", { class: "p-3", "data-testid": "chat-panel-characters" }, [
        notes,
        card("system", "Assistant character"),
        card("user", "User character"),
        m("div", { class: "text-[11px] text-gray-400 px-1", "data-testid": "chat-char-hint" }, hint)
    ]);
}

function renderPanelTab(info) {
    switch (panelTab) {
        case "context": return m(ContextPanel.PanelView);
        case "memories": return m(MemoryPanel.PanelView);
        case "characters": return renderCharactersTab();
        case "debug": return m("div", { class: "p-3", "data-testid": "chat-llm-debug-drawer" }, [
            renderBiometricsDebug(),
            inst ? m(WorkflowSessionPanel.TraceView, { chatRequestObjectId: inst.api.objectId(), turnKey: turnKey() }) : null,
            info ? m(LLMDebugPanel.SessionView, { info: info }) : null
        ]);
        default: return renderSettingsTab();
    }
}

function renderSidePanel(info) {
    if (!panelOpen || !inst) return null;
    /// The memory list is an accordion meant for the old narrow sidebar; in its own tab it starts open.
    if (panelTab === "memories" && !MemoryPanel.isExpanded()) MemoryPanel.toggle();
    return m("aside", {
        class: "w-80 shrink-0 flex flex-col min-h-0 border-l border-gray-200 dark:border-gray-800 bg-white dark:bg-gray-900 max-lg:absolute max-lg:inset-y-0 max-lg:right-0 max-lg:z-30 max-lg:shadow-xl",
        style: "contain: layout style;",
        "aria-label": "Conversation panel",
        "data-testid": "chat-side-panel"
    }, [
        m("div", { class: "flex items-center gap-0.5 px-2 h-12 border-b border-gray-200 dark:border-gray-800 shrink-0", role: "tablist" },
            PANEL_TABS.map(function(t) {
                let active = panelTab === t.id;
                return m("button", {
                    type: "button",
                    role: "tab",
                    "aria-selected": active ? "true" : "false",
                    class: "inline-flex items-center gap-1 px-2 py-1 rounded-md text-xs " + (active
                        ? "bg-gray-100 dark:bg-gray-800 text-gray-900 dark:text-white font-medium"
                        : "text-gray-500 dark:text-gray-400 hover:bg-gray-100 dark:hover:bg-gray-800"),
                    title: t.title,
                    "data-testid": "chat-panel-tab-" + t.id,
                    onclick: function() { panelTab = t.id; m.redraw(); }
                }, [
                    m("span", { class: "material-symbols-outlined", style: "font-size:18px" }, t.icon),
                    active ? m("span", t.title) : null
                ]);
            }).concat([
                m("div", { class: "ml-auto" }, iconButton("close", "Close panel", function() { panelOpen = false; m.redraw(); }, { size: 18 }))
            ])
        ),
        m("div", { class: "flex-1 min-h-0 overflow-y-auto", role: "tabpanel" }, renderPanelTab(info))
    ]);
}

// ── Composer ────────────────────────────────────────────────────────

/// Third-party character references (@[Name](objectId), chat/ChatTokenRenderer.js). Typing "@" opens a typeahead
/// over the user's Favorites and ~/Characters; the toolbar button opens the generic ObjectPicker. Either inserts the
/// token at the caret; the server adds the character's details per call.
///
/// The two sources are SEPARATE queries, merged here (Favorites first): Favorites is a bucket group whose members are
/// participations (page.favorites / am7client.members), ~/Characters is a groupId + name search, and a single query
/// conjoining a group_or with the participation join is not something to rely on. Favorites are listed (up to 100)
/// and filtered by name client-side; ~/Characters is filtered server-side with LIKE.
let charRef = { open: false, query: "", start: -1, items: [], sel: 0, loading: false, seq: 0, dead: null };
let charRefTimer = null;
let charRefCaret = null;
let charRefUserGroupId = undefined;
let charRefFavorites = null;    // favorite olio.charPerson members, re-read on each new "@"

function closeCharRef() {
    if (!charRef.open) return;
    charRef.open = false;
    charRef.items = [];
    charRef.sel = 0;
    m.redraw();
}

function charRefName(r) {
    return (r && (r.name || r.firstName)) || "";
}

async function charRefFavoriteCharacters() {
    if (charRefFavorites) return charRefFavorites;
    let fav = await page.favorites();
    if (!fav) return [];
    let list = await new Promise(function(resolve) {
        am7client.members(fav[am7model.jsonModelKey] || "auth.group", fav.objectId, "olio.charPerson", 0, 100, function(v) { resolve(v || []); });
    });
    charRefFavorites = Array.isArray(list) ? list : [];
    return charRefFavorites;
}

async function charRefCharactersGroupMatches(text) {
    if (charRefUserGroupId === undefined) {
        try {
            let g = await page.findObject("auth.group", "DATA", "~/Characters");
            charRefUserGroupId = g && g.id ? g.id : null;
        } catch (e) {
            charRefUserGroupId = null;
        }
    }
    if (!charRefUserGroupId) return [];
    let q = am7client.newQuery("olio.charPerson");
    q.field("groupId", charRefUserGroupId);
    if (text) {
        let f = q.field("name", "%" + text + "%");
        f.comparator = "like";
    }
    q.entity.request = ["id", "objectId", "name", "firstName", "groupId"];
    q.range(0, 8);
    let qr = await page.search(q);
    return qr && qr.results ? qr.results : [];
}

async function searchCharRefs(text) {
    let seq = ++charRef.seq;
    charRef.loading = true;
    let found = [];
    let seen = {};
    let add = function(r) {
        if (r && r.objectId && !seen[r.objectId]) { seen[r.objectId] = true; found.push(r); }
    };
    let needle = (text || "").toLowerCase();
    try {
        let favs = await charRefFavoriteCharacters();
        favs.filter(function(r) { return !needle || charRefName(r).toLowerCase().indexOf(needle) >= 0; }).forEach(add);
    } catch (e) {
        console.warn("[charRef] favorites lookup failed", e);
    }
    try {
        (await charRefCharactersGroupMatches(text)).forEach(add);
    } catch (e) {
        console.warn("[charRef] ~/Characters search failed", e);
    }
    if (seq !== charRef.seq) return;
    charRef.loading = false;
    if (!found.length && /\s/.test(text || "")) { charRef.dead = { start: charRef.start, query: text }; closeCharRef(); return; }
    charRef.items = found.slice(0, 8);
    if (charRef.sel >= charRef.items.length) charRef.sel = 0;
    m.redraw();
}

/// Called on input/click/keyup in the composer: open, update or close the typeahead from the text before the caret.
function updateCharRefTrigger(el) {
    if (!el) return;
    charRefCaret = el.selectionStart;
    let before = el.value.substring(0, el.selectionStart);
    /// Names have spaces ("000 Ivy Chr"), so the query may too; a spaced query that finds nothing closes the popup
    /// (searchCharRefs) so ordinary prose after an "@" does not keep it open.
    let mt = /(^|\s)@([^\r\n@\[\]()]{0,30})$/.exec(before);
    if (!mt) { closeCharRef(); return; }
    let query = mt[2];
    let start = before.length - query.length - 1;
    /// A spaced query at this "@" already found nothing; typing on (more prose) must not reopen it.
    if (charRef.dead && charRef.dead.start === start && query.indexOf(charRef.dead.query) === 0) return;
    charRef.dead = null;
    /// A new "@": re-read Favorites (they may have been toggled since the last lookup).
    if (!charRef.open) charRefFavorites = null;
    let changed = !charRef.open || charRef.query !== query;
    charRef.open = true;
    charRef.start = start;
    charRef.query = query;
    if (changed) {
        clearTimeout(charRefTimer);
        charRefTimer = setTimeout(function() { searchCharRefs(query); }, 200);
    }
    m.redraw();
}

function insertCharRef(el, item, replaceFrom) {
    if (!el || !item || !item.objectId) return;
    let token = ChatTokenRenderer.characterRefToken(item.name || item.firstName, item.objectId) + " ";
    let caret = (typeof charRefCaret === "number") ? charRefCaret : el.value.length;
    let from = (typeof replaceFrom === "number" && replaceFrom >= 0) ? replaceFrom : caret;
    el.value = el.value.substring(0, from) + token + el.value.substring(caret);
    let pos = from + token.length;
    charRefCaret = pos;
    autoGrow(el);
    el.focus();
    el.setSelectionRange(pos, pos);
    closeCharRef();
}

/// Typeahead keys. Returns true when the key was consumed (so Enter does not send the message).
function charRefKeydown(e) {
    if (!charRef.open) return false;
    if (e.key === "Escape") { e.preventDefault(); charRef.dead = { start: charRef.start, query: charRef.query }; closeCharRef(); return true; }
    if (!charRef.items.length) return false;
    if (e.key === "ArrowDown") { e.preventDefault(); charRef.sel = (charRef.sel + 1) % charRef.items.length; return true; }
    if (e.key === "ArrowUp") { e.preventDefault(); charRef.sel = (charRef.sel - 1 + charRef.items.length) % charRef.items.length; return true; }
    if (e.key === "Enter" || e.key === "Tab") {
        e.preventDefault();
        insertCharRef(e.target, charRef.items[charRef.sel], charRef.start);
        return true;
    }
    return false;
}

function pickCharRef() {
    ObjectPicker.open({
        type: "olio.charPerson",
        title: "Reference a character",
        onSelect: function(item) {
            let el = document.querySelector("[name='chatmessage']");
            if (el && item) insertCharRef(el, item);
        }
    }).catch(function(err) {
        console.error("[charRef] Picker open failed:", err);
        page.toast("error", "Failed to open picker: " + (err.message || err));
    });
}

function renderCharRefPopup() {
    if (!charRef.open) return null;
    let body;
    if (charRef.loading && !charRef.items.length) body = m("div", { class: "px-3 py-2 text-xs text-gray-400" }, "Searching characters…");
    else if (!charRef.items.length) body = m("div", { class: "px-3 py-2 text-xs text-gray-400" }, "No matching characters");
    else body = charRef.items.map(function(it, i) {
        return m("button", {
            type: "button",
            class: "w-full flex items-center gap-2 px-3 py-1.5 text-left text-sm " + (i === charRef.sel ? "bg-blue-50 dark:bg-blue-900/30" : "hover:bg-gray-100 dark:hover:bg-gray-800"),
            "data-testid": "chat-charref-item",
            // mousedown, not click: keep the textarea's caret/focus before it blurs.
            onmousedown: function(e) {
                e.preventDefault();
                insertCharRef(document.querySelector("[name='chatmessage']"), it, charRef.start);
            }
        }, [
            m("span", { class: "material-symbols-outlined text-gray-400", style: "font-size:16px" }, "person"),
            m("span", { class: "truncate" }, it.name || it.firstName)
        ]);
    });
    return m("div", {
        class: "absolute bottom-full left-3 mb-1 w-72 max-h-64 overflow-y-auto bg-white dark:bg-gray-900 border border-gray-200 dark:border-gray-700 rounded-lg shadow-lg z-50 py-1",
        "data-testid": "chat-charref-popup"
    }, [m("div", { class: "px-3 pb-1 text-[11px] uppercase tracking-wide text-gray-400" }, "Reference a character"), body]);
}

function autoGrow(el) {
    if (!el) return;
    el.style.height = "auto";
    el.style.height = Math.min(el.scrollHeight, Math.round(window.innerHeight * 0.4)) + "px";
}

function cancelEdits() {
    editMode = false;
    deletedIndices.clear();
    clearFormattedCache();
    m.redraw();
}

function renderEditBar() {
    if (!editMode) return null;
    let n = deletedIndices.size;
    return m("div", {
        class: "flex items-center gap-2 px-3 py-2 mb-2 rounded-xl border border-amber-200 dark:border-amber-800 bg-amber-50 dark:bg-amber-900/20 text-xs text-amber-800 dark:text-amber-200",
        "data-testid": "chat-edit-bar"
    }, [
        m("span", { class: "material-symbols-outlined", style: "font-size:16px" }, "edit_note"),
        m("span", "Editing messages" + (n ? " · " + n + " marked for deletion" : "")),
        m("button", {
            type: "button",
            class: "ml-auto px-2.5 py-1 rounded-md hover:bg-amber-100 dark:hover:bg-amber-900/40",
            title: "Cancel edits",
            onclick: cancelEdits
        }, "Cancel"),
        m("button", {
            type: "button",
            class: "px-2.5 py-1 rounded-md bg-blue-600 text-white hover:bg-blue-500",
            title: "Save edits",
            onclick: saveEdits
        }, "Save")
    ]);
}

function renderComposerTools() {
    if (!inst) return [];
    let tools = [];
    // Biometrics: webcam emotion capture, sent with each message (Ux7 "Camera" toolbar toggle).
    tools.push(iconButton(bioCamera ? "photo_camera" : "no_photography",
        bioCamera ? "Biometrics on — face metrics are sent with each message (click to stop)" : "Biometrics off — click to send face metrics from the camera with each message",
        toggleBioCamera,
        { active: bioCamera, size: 18, attrs: { "data-testid": "chat-biometrics", "aria-pressed": bioCamera ? "true" : "false" } }));
    /// Gossip = the system character's memories with characters OTHER than this chat's user character (Ux7
    /// view/chat.js loadGossipResults). Only when the session's workflow has an enabled memory.gossip step (its
    /// settings arrive as `gossip` on GET /rest/chat/workflow/session/{oid}, cached per session by
    /// WorkflowSessionPanel); this pair's own memories are in the Memories panel. A picked memory goes into the
    /// message as a gossip context block, not as the user's words.
    let gossip = gossipSettings(WorkflowSessionPanel.sessionInfo(inst.api.objectId()));
    if (chatCfg.system && chatCfg.user && gossip.enabled) {
        tools.push(m("div", { class: "relative" }, [
            iconButton("psychology_alt", "Gossip: " + (chatCfg.system.name || "the character") + "'s memories from other conversations", function() {
                GossipPanel.toggle(chatCfg.system.objectId, {
                    excludePairPersonId: chatCfg.user.objectId,
                    limit: gossip.maxSuggestions,
                    threshold: gossip.threshold
                }, function(mem) {
                    let input = document.querySelector("[name='chatmessage']");
                    if (input) {
                        input.value = (input.value ? input.value + "\n" : "") + GossipPanel.contextBlock(mem);
                        autoGrow(input);
                        input.focus();
                    }
                    GossipPanel.hide();
                });
            }, { active: GossipPanel.isVisible(), size: 18, attrs: { "data-testid": "chat-gossip" } }),
            m(GossipPanel.PanelView, { above: true })
        ]));
    }
    // Scene gallery (with Generate button inside; auto-opens generator when empty)
    tools.push(m("div", { class: "relative" }, [
        iconButton("landscape", "Scene Gallery", function() {
            SceneGenerator.openSceneGallery(inst.api.objectId(), chatCfg, function(result) {
                // Append scene result to chat
                if (result && result.content) {
                    chatCfg.history.messages.push({ role: "assistant", content: result.content });
                    m.redraw();
                }
            });
        }, { size: 18 })
    ]));
    // Reference a third-party character (inserts @[Name](objectId); typing @ in the message does the same).
    tools.push(iconButton("alternate_email", "Reference a character (or type @)", pickCharRef,
        { size: 18, attrs: { "data-testid": "chat-charref" } }));
    // Emoji picker (copies the clicked emoji). Ships with the `media` feature.
    if (isEnabled('media')) {
        tools.push(m("div", { class: "relative" }, [
            iconButton("add_reaction", "Emoji picker (click an emoji to copy it)", function() {
                ensureEmoji().then(function(api) { if (api) api.open(); });
            }, { size: 18, attrs: { "data-testid": "chat-emoji" } }),
            emojiApi ? emojiApi.panel({ alignLeft: true }) : null
        ]));
    }
    return tools;
}

function renderInput() {
    // Allow typing while streaming (will interrupt), disable only when pending non-stream
    let waiting = isFirstMessageWaiting();
    let disabled = !inst || (chatCfg.pending && !chatCfg.streaming) || waiting;
    let model = chatCfg.chat && chatCfg.chat.model ? chatCfg.chat.model : null;
    let sendKey = /Mac|iPhone|iPad/.test((typeof navigator !== "undefined" && navigator.platform) || "") ? "Cmd" : "Ctrl";

    return m("div", { class: "shrink-0 px-4 pt-2 pb-3 bg-white dark:bg-gray-950" }, [
        m("div", { class: "w-full px-2 md:px-6", "data-testid": "chat-composer-column" }, [
            renderEditBar(),
            renderFirstMessageBar(),
            m("form", {
                class: "relative rounded-2xl border border-gray-300 dark:border-gray-700 bg-white dark:bg-gray-900 shadow-sm px-3 pt-2 pb-1.5 focus-within:border-blue-500 focus-within:ring-1 focus-within:ring-blue-500" + (disabled ? " opacity-70" : ""),
                onsubmit: function(e) {
                    e.preventDefault();
                    let input = e.target.querySelector("[name='chatmessage']");
                    if (input && input.value.trim()) {
                        doSend(input.value.trim());
                        input.value = "";
                        autoGrow(input);
                    }
                }
            }, [
                renderCharRefPopup(),
                m("div", { class: "flex items-end gap-2" }, [
                    m("textarea", {
                        name: "chatmessage",
                        rows: 1,
                        class: "flex-1 resize-none bg-transparent border-0 outline-none focus:ring-0 text-sm text-gray-800 dark:text-white placeholder-gray-400 py-1.5 overflow-y-auto disabled:cursor-not-allowed",
                        style: "max-height:40vh",
                        placeholder: waiting ? "Waiting for attachments to finish…" : (disabled ? "Select or create a session..." : "Type a message..."),
                        disabled: disabled,
                        oninput: function(e) { autoGrow(e.target); updateCharRefTrigger(e.target); },
                        onclick: function(e) { updateCharRefTrigger(e.target); },
                        onkeyup: function(e) {
                            if (e.key === "ArrowLeft" || e.key === "ArrowRight" || e.key === "Home" || e.key === "End") updateCharRefTrigger(e.target);
                            else charRefCaret = e.target.selectionStart;
                        },
                        onblur: function(e) { charRefCaret = e.target.selectionStart; setTimeout(closeCharRef, 150); },
                        onkeydown: function(e) {
                            if (e.isComposing) return;
                            if (charRefKeydown(e)) return;
                            if (e.key !== "Enter") return;
                            /// Enter-sends mode: Enter sends, Shift+Enter is a new line. New-line mode: Enter is a
                            /// new line (textarea default), Ctrl/Cmd+Enter sends.
                            let send = enterSends ? !e.shiftKey : (e.ctrlKey || e.metaKey);
                            if (send) {
                                e.preventDefault();
                                e.target.form.requestSubmit();
                            }
                        }
                    }),
                    chatCfg.streaming
                        ? m("button", {
                            type: "button",
                            class: "shrink-0 mb-0.5 w-8 h-8 rounded-full bg-gray-800 dark:bg-gray-200 text-white dark:text-gray-900 inline-flex items-center justify-center hover:opacity-80",
                            title: "Stop",
                            onclick: function() {
                                if (inst) LLMConnector.cancelStream(inst.entity);
                            }
                        }, [m("span", { class: "material-symbols-outlined", style: "font-size:18px" }, "stop"), m("span", { class: "sr-only" }, "Stop")])
                        : m("button", {
                            type: "submit",
                            class: "shrink-0 mb-0.5 w-8 h-8 rounded-full bg-blue-600 text-white inline-flex items-center justify-center hover:bg-blue-500 disabled:opacity-40 disabled:cursor-not-allowed",
                            title: "Send",
                            disabled: disabled
                        }, [m("span", { class: "material-symbols-outlined", style: "font-size:18px" }, "arrow_upward"), m("span", { class: "sr-only" }, "Send")])
                ]),
                m("div", { class: "flex items-center gap-0.5 mt-1 -ml-1" }, [
                    renderComposerTools(),
                    m("button", {
                        type: "button",
                        class: "ml-auto inline-flex items-center gap-1 px-2 py-1 rounded-md text-xs hover:bg-gray-100 dark:hover:bg-gray-800 " + (enterSends ? "text-gray-500 dark:text-gray-400" : "text-blue-600 dark:text-blue-400 bg-blue-50 dark:bg-blue-900/30"),
                        title: enterSends ? "Enter sends — click to make Enter add a new line (" + sendKey + "+Enter sends)" : "Enter adds a new line (" + sendKey + "+Enter sends) — click to make Enter send",
                        "aria-pressed": enterSends ? "false" : "true",
                        "data-testid": "chat-enter-mode",
                        onclick: function() { setEnterSends(!enterSends); }
                    }, [
                        m("span", { class: "material-symbols-outlined", style: "font-size:14px" }, enterSends ? "keyboard_return" : "wrap_text"),
                        m("span", { class: "hidden sm:inline" }, enterSends ? "Enter sends" : "Multi-line")
                    ]),
                    model ? m("button", {
                        type: "button",
                        class: "inline-flex items-center gap-1 px-2 py-1 rounded-md text-xs text-gray-500 dark:text-gray-400 hover:bg-gray-100 dark:hover:bg-gray-800 max-w-[220px]",
                        title: "Conversation settings",
                        "data-testid": "chat-model-chip",
                        onclick: function() { togglePanel("settings"); }
                    }, [
                        m("span", { class: "material-symbols-outlined", style: "font-size:14px" }, "neurology"),
                        m("span", { class: "truncate" }, model),
                        m("span", { class: "material-symbols-outlined", style: "font-size:14px" }, "expand_more")
                    ]) : null
                ])
            ]),
            m("div", { class: "text-center text-[11px] text-gray-400 mt-1.5", "data-testid": "chat-enter-hint" }, enterSends
                ? "Enter to send · Shift+Enter for a new line"
                : "Enter for a new line · " + sendKey + "+Enter to send")
        ])
    ]);
}

// ── New session dialog ──────────────────────────────────────────────

let showNewSession = false;
let newSessionName = "";
let newSessionSelectedChatConfig = null;
let newSessionSelectedPromptConfig = null;
let newSessionSelectedPromptTemplate = null;

/** Default prompt template for a new chat: memoryChat, else openChat, else the first listed. */
function pickDefaultTemplate(tpls) {
    if (!tpls || !tpls.length) return null;
    let byName = function(names) { return tpls.find(function(t) { return names.indexOf(t.name) > -1; }); };
    return byName(["memoryChat"]) || byName(["openChat", "Open Chat"]) || tpls[0];
}

async function loadNewSessionDefaults() {
    // Prefer "Open Chat" as the server resolves it: the user's own ~/Chat copy (e.g. one made by the memory
    // panel's Customize) before the library default. Then list the library dir and pick first.
    if (!newSessionSelectedChatConfig) {
        try {
            let resolved = await LLMConnector.resolveConfig("Open Chat");
            if (resolved && resolved.objectId) newSessionSelectedChatConfig = { name: resolved.name, objectId: resolved.objectId };
        } catch(e) { /* ignore */ }
    }
    if (!newSessionSelectedChatConfig) {
        try {
            let dir = await LLMConnector.getLibraryGroup("chat");
            if (dir && dir.objectId) {
                let cfgs = await page.listObjects("olio.llm.chatConfig", dir.objectId, "name,objectId", 0, 50);
                if (cfgs && cfgs.length) {
                    let openChat = cfgs.find(function(c) { return c.name === "Open Chat"; });
                    newSessionSelectedChatConfig = openChat || cfgs[0];
                }
            }
        } catch(e) { /* ignore */ }
        // Fall back to user's own configs
        if (!newSessionSelectedChatConfig) {
            let userCfgs = ConversationManager.getChatConfigs();
            if (userCfgs && userCfgs.length > 0) newSessionSelectedChatConfig = userCfgs[0];
        }
    }

    // List prompt templates from library dir, then fall back to prompt configs
    if (!newSessionSelectedPromptTemplate && !newSessionSelectedPromptConfig) {
        try {
            let dir = await LLMConnector.getLibraryGroup("promptTemplate");
            if (dir && dir.objectId) {
                let tpls = await page.listObjects("olio.llm.promptTemplate", dir.objectId, "name,objectId", 0, 50);
                if (tpls && tpls.length) {
                    // Default to the memoryChat template (seeded by ChatLibraryUtil), then openChat. Until
                    // 2026-12-23 this took tpls[0], i.e. whichever came first alphabetically
                    // ("chapBook.landscape-prompt" on a seeded library); until 2026-12-26 it preferred openChat.
                    newSessionSelectedPromptTemplate = pickDefaultTemplate(tpls);
                }
            }
        } catch(e) { /* ignore */ }
        if (!newSessionSelectedPromptTemplate) {
            try {
                let dir = await LLMConnector.getLibraryGroup("prompt");
                if (dir && dir.objectId) {
                    let pcs = await page.listObjects("olio.llm.promptConfig", dir.objectId, "name,objectId", 0, 50);
                    if (pcs && pcs.length) {
                        newSessionSelectedPromptConfig = pcs[0];
                    }
                }
            } catch(e) { /* ignore */ }
        }
    }

    m.redraw();
}

function randomSessionName() {
    let a = ["turtle", "bunny", "kitty", "puppy", "duckling", "pony", "fishy", "birdie"];
    let b = ["fluffy", "cute", "ornery", "obnoxious", "scratchy", "licky", "cuddly", "mangy"];
    let c = ["little", "tiny", "enormous", "big", "skinny", "lumpy"];
    return b[Math.floor(Math.random() * b.length)] + " " + c[Math.floor(Math.random() * c.length)] + " " + a[Math.floor(Math.random() * a.length)];
}

async function updateNewSessionDefaultName() {
    let cc = newSessionSelectedChatConfig;
    let pc = newSessionSelectedPromptConfig;
    let pt = newSessionSelectedPromptTemplate;
    if (!cc) { newSessionName = randomSessionName(); m.redraw(); return; }

    // Load full chat config to get character names and rating
    let fullCc = null;
    try {
        fullCc = await am7client.getFull("olio.llm.chatConfig", cc.objectId);
    } catch(e) { /* ignore */ }

    let name = "";
    if (fullCc && fullCc.systemCharacter && fullCc.userCharacter) {
        let sysName = fullCc.systemCharacter.firstName || (fullCc.systemCharacter.name || "").split(" ")[0];
        let usrName = fullCc.userCharacter.firstName || (fullCc.userCharacter.name || "").split(" ")[0];
        let rating = (fullCc.rating || "").toUpperCase();
        name = sysName + " and " + usrName;
        if (rating) name += " (" + rating + ")";
    } else {
        name = randomSessionName();
    }

    // Append prompt info
    let promptName = pt ? pt.name : (pc ? pc.name : null);
    if (promptName) name += " - " + promptName;

    // Dedup against existing sessions
    let existing = ConversationManager.getSessions() || [];
    let baseName = name;
    let counter = 1;
    while (existing.some(function(s) { return s.name === name; })) {
        counter++;
        name = baseName + " " + counter;
    }

    newSessionName = name;
    m.redraw();
}

/// Library picker type -> model, for the open-in-new-tab link beside each New Session selector.
const PICKER_MODELS = {
    chatConfig: "olio.llm.chatConfig",
    promptConfig: "olio.llm.promptConfig",
    promptTemplate: "olio.llm.promptTemplate"
};

function pickerField(label, selected, libraryType, onSelect) {
    let displayName = selected ? (selected.name || selected.objectId) : "(none)";
    let model = PICKER_MODELS[libraryType];
    function openPicker() {
        ObjectPicker.openLibrary({
            libraryType: libraryType,
            title: "Select " + label,
            onSelect: function(item) {
                onSelect(item);
                m.redraw();
            }
        });
    }
    return m("div", { class: "mb-3" }, [
        m("label", { class: "block text-xs text-gray-500 dark:text-gray-400 mb-1" }, label),
        m("div", { class: "flex items-center gap-1" }, [
            m("span", {
                class: "flex-1 text-sm text-gray-800 dark:text-white truncate cursor-pointer hover:text-blue-600 dark:hover:text-blue-400",
                onclick: openPicker
            }, displayName),
            m("button", {
                class: "p-1.5 rounded hover:bg-gray-100 dark:hover:bg-gray-700",
                title: "Find",
                onclick: openPicker
            }, m("span", { class: "material-symbols-outlined text-gray-400", style: "font-size:18px" }, "search")),
            // Open the selected object in a new tab (the generic object view) to inspect or edit it.
            (selected && selected.objectId && model) ? m("a", {
                class: "p-1.5 rounded hover:bg-gray-100 dark:hover:bg-gray-700 inline-flex",
                href: objectViewHref(model, selected.objectId),
                target: "_blank",
                rel: "noopener",
                title: "Open " + label + " in a new tab",
                "data-testid": "newsession-open-" + libraryType
            }, m("span", { class: "material-symbols-outlined text-gray-400", style: "font-size:18px" }, "open_in_new")) : null,
            selected ? m("button", {
                class: "p-1.5 rounded hover:bg-gray-100 dark:hover:bg-gray-700",
                title: "Clear",
                onclick: function(e) { e.stopPropagation(); onSelect(null); m.redraw(); }
            }, m("span", { class: "material-symbols-outlined text-gray-400", style: "font-size:18px" }, "backspace")) : null
        ])
    ]);
}

function renderNewSessionDialog() {
    if (!showNewSession) return null;
    return m("div", { class: "fixed inset-0 z-50 flex items-center justify-center" }, [
        m("div", { class: "absolute inset-0 bg-black/50", onclick: function() { showNewSession = false; m.redraw(); } }),
        m("div", { class: "relative bg-white dark:bg-gray-900 rounded-lg shadow-xl w-full max-w-md mx-4 p-4" }, [
            m("h3", { class: "text-lg font-semibold text-gray-800 dark:text-white mb-4" }, "New Chat Session"),
            m("div", { class: "mb-3" }, [
                m("label", { class: "block text-xs text-gray-500 dark:text-gray-400 mb-1" }, "Session Name"),
                m("input", {
                    type: "text",
                    class: "w-full px-3 py-2 rounded border border-gray-300 dark:border-gray-600 bg-white dark:bg-gray-800 text-gray-800 dark:text-white text-sm",
                    placeholder: "Session name",
                    value: newSessionName,
                    oninput: function(e) { newSessionName = e.target.value; }
                })
            ]),
            pickerField("Chat Config", newSessionSelectedChatConfig, "chatConfig", function(item) {
                newSessionSelectedChatConfig = item;
                updateNewSessionDefaultName();
            }),
            pickerField("Prompt Config", newSessionSelectedPromptConfig, "promptConfig", function(item) {
                newSessionSelectedPromptConfig = item;
                updateNewSessionDefaultName();
            }),
            pickerField("Prompt Template", newSessionSelectedPromptTemplate, "promptTemplate", function(item) {
                newSessionSelectedPromptTemplate = item;
                updateNewSessionDefaultName();
            }),
            m("div", { class: "flex justify-end gap-2 mt-4" }, [
                m("button", {
                    class: "px-3 py-1.5 rounded text-sm border border-gray-300 dark:border-gray-600 hover:bg-gray-50 dark:hover:bg-gray-800",
                    onclick: function() { showNewSession = false; m.redraw(); }
                }, "Cancel"),
                m("button", {
                    class: "px-3 py-1.5 rounded text-sm bg-blue-600 text-white hover:bg-blue-500",
                    disabled: !newSessionSelectedChatConfig || (!newSessionSelectedPromptConfig && !newSessionSelectedPromptTemplate),
                    onclick: async function() {
                        if (!newSessionName.trim()) return;
                        showNewSession = false;
                        m.redraw(); // Close dialog immediately
                        try {
                            let req = await ConversationManager.createSession(
                                newSessionName.trim(),
                                newSessionSelectedChatConfig,
                                newSessionSelectedPromptConfig,
                                newSessionSelectedPromptTemplate
                            );
                            if (req) {
                                // Refresh list and select new session — single redraw at end.
                                // selectSession (not a bare pickSession) also records the selected
                                // objectId, which the toolbar title and the sidebar highlight read.
                                await ConversationManager.refresh();
                                ConversationManager.selectSession(req);
                            }
                        } catch(e) {
                            page.toast("error", "Failed to create session");
                        }
                        newSessionName = "";
                    }
                }, "Create")
            ])
        ])
    ]);
}

// ── Empty state / library check ─────────────────────────────────────

function renderEmptyState() {
    return m("div", { class: "flex-1 flex items-center justify-center" }, [
        m("div", { class: "text-center p-8 max-w-md" }, [
            m("div", { class: "mx-auto w-14 h-14 rounded-2xl bg-blue-50 dark:bg-blue-900/30 flex items-center justify-center" },
                m("span", { class: "material-symbols-outlined text-blue-600 dark:text-blue-400", style: "font-size:32px" }, "forum")),
            m("h3", { class: "mt-4 text-lg font-semibold text-gray-800 dark:text-gray-100" }, "Start a conversation"),
            m("p", { class: "mt-1 text-sm text-gray-500 dark:text-gray-400" }, "Select a conversation or create a new one"),
            m("button", {
                class: "mt-5 inline-flex items-center gap-2 px-4 py-2 rounded-lg bg-blue-600 text-white text-sm hover:bg-blue-500",
                onclick: openNewSession
            }, [m("span", { class: "material-symbols-outlined", style: "font-size:18px" }, "edit_square"), "New Session"])
        ])
    ]);
}

// ── Main chat view component ────────────────────────────────────────

let chatViewInitialized = false;

const chatView = {
    oninit: async function() {
        if (chatViewInitialized) return;
        chatViewInitialized = true;

        // Check library status
        let libOk = await LLMConnector.ensureLibrary();
        if (!libOk) {
            ChatSetupWizard.show(async function() {
                await initChatView();
            });
            m.redraw();
            return;
        }

        await initChatView();
    },

    onremove: function() {
        chatViewInitialized = false;
        // Don't clear state — user may navigate back. The camera is the exception (Ux7 stopped it too).
        stopBioCamera();
    },

    view: function() {
        let debugInfo = sessionDebugInfo();
        if (debugInfo) LLMDebugPanel.setLastChatSession(debugInfo);
        return m("div", { class: "relative flex flex-1 w-full bg-white dark:bg-gray-950 min-h-0" }, [
            // Left: sessions (hidden in fullscreen)
            renderSessionsSidebar(),
            // Center: header, messages, composer
            m("div", { class: "flex-1 flex flex-col min-w-0" }, [
                // Ux7 view/chat.js: the camera videoView is the first child of the content column (list-results).
                (bioCamera && page.components.camera) ? page.components.camera.videoView() : null,
                renderToolbar(),
                inst ? m("div", {
                    class: "flex-1 overflow-y-auto",
                    style: "contain: layout style;",
                    oncreate: function(vnode) { scrollToBottom(vnode.dom, true); },
                    onupdate: function(vnode) { scrollToBottom(vnode.dom); }
                }, m("div", { class: "w-full px-4 md:px-10 py-6", "data-testid": "chat-message-column" }, [
                    renderMessages(),
                    renderStreamingMessage(),
                    renderPendingIndicator()
                ])) : renderEmptyState(),
                renderInput()
            ]),
            // Right: conversation panel (settings / context / memories / characters / LLM debug)
            renderSidePanel(debugInfo),
            // Overlays
            m(ChatSetupWizard.WizardView),
            m(ObjectPicker.PickerView),
            renderNewSessionDialog()
        ]);
    }
};

let _scrollRaf = 0;
let _scrollLastMsgCount = 0;
let _scrollLastStreamLen = 0;
function scrollToBottom(el, force) {
    if (!el) return;
    // Only scroll when content actually changed (new messages or streaming growth)
    let msgCount = chatCfg.history.messages ? chatCfg.history.messages.length : 0;
    let streamLen = chatCfg.streamText ? chatCfg.streamText.length : 0;
    if (!force && msgCount === _scrollLastMsgCount && streamLen === _scrollLastStreamLen) return;
    _scrollLastMsgCount = msgCount;
    _scrollLastStreamLen = streamLen;
    if (_scrollRaf) cancelAnimationFrame(_scrollRaf);
    _scrollRaf = requestAnimationFrame(function() {
        _scrollRaf = 0;
        if (el) el.scrollTop = el.scrollHeight;
    });
}

// Click delegation for inline chat images (rendered via m.trust with data-token-key)
if (typeof document !== 'undefined') {
    document.addEventListener('click', function(e) {
        let img = e.target.closest('img[data-token-key]');
        if (img && img.src) {
            /// Full size comes from /media, not /thumbnail: stripping the "/WxH" suffix off the inline
            /// /thumbnail URL still served a (default-size) thumbnail. Prefer the resolved data.data record
            /// from the token cache and the shared viewer (page.imageView builds /media/<org>/data.data<path>/<name>,
            /// as the charPerson image views do); fall back to rewriting the thumbnail URL to its /media form.
            let key = img.getAttribute('data-token-key');
            let tcache = am7imageTokens ? am7imageTokens.cache : null;
            let oid = key ? key.split('.')[0] : null;
            let entry = tcache ? (tcache[key] || (oid ? tcache[oid] : null)) : null;
            if (entry && entry.image && entry.image.groupPath && entry.image.name) {
                page.imageView(entry.image);
            } else {
                let src = img.src.replace('/thumbnail/', '/media/').replace(/\/\d+x\d+$/, '');
                page.imageView({ src: src, name: img.alt || 'Image' });
            }
            m.redraw();
        }
    });
}

async function initChatView() {
    // Wire conversation manager callbacks
    ConversationManager.onSelect(pickSession);
    ConversationManager.onDelete(function(obj) {
        // Session already deleted and list refreshed by ConversationManager —
        // always clear the active view, then auto-select next session
        doClear();
        ConversationManager.autoSelectFirst();
        m.redraw();
    });

    // Wire new session button in ConversationManager
    ConversationManager.onNewSession(openNewSession);

    // Register policy event display
    LLMConnector.onPolicyEvent(function(evt) {
        let msg = "Policy violation detected";
        if (evt && evt.data) {
            try {
                let details = typeof evt.data === "string" ? JSON.parse(evt.data) : evt.data;
                if (details.details) msg = details.details;
            } catch(e) {}
        }
        page.toast("warn", msg, 5000);
    });

    // Load conversation list
    await ConversationManager.load();

    // Execute a pending quick chat (top menu) or analysis, if any
    if (quickChat.peek()) {
        await executeQuickChat(quickChat.take());
    } else if (AnalysisManager.getActiveAnalysis()) {
        await AnalysisManager.executePending();
    } else {
        ConversationManager.autoSelectFirst();
    }

    m.redraw();
}

// ── Quick chat (top menu box, chat/quickChat.js) ────────────────────

/// { objectId, text, waitForContext }: the quick chat's first message, sent once pickSession has peeked the new
/// session. With attachments it is HELD until the session's context reports no summarization in flight, so the
/// model answers with the document's summary/embeddings available (a message sent while they were still being
/// built got "I can't provide information on that", 2026-12-23). "Send now" skips the wait.
let pendingFirstMessage = null;
/// What the hold bar shows: { label, current, total } from the context endpoint, or null.
let firstMessageStatus = null;
let _firstMessageTimer = 0;
let _firstMessagePollMs = 3000;
/// Vitest: shorten the poll.
function _setFirstMessagePollMs(ms) { _firstMessagePollMs = ms; }

function isFirstMessageWaiting() {
    return !!(pendingFirstMessage && pendingFirstMessage.waitForContext && inst && pendingFirstMessage.objectId === inst.api.objectId());
}

function stopFirstMessageWait() {
    if (_firstMessageTimer) { clearTimeout(_firstMessageTimer); _firstMessageTimer = 0; }
}

function sendFirstMessageNow() {
    let p = pendingFirstMessage;
    stopFirstMessageWait();
    if (!p || !inst || inst.api.objectId() !== p.objectId) return;
    pendingFirstMessage = null;
    firstMessageStatus = null;
    doSend(p.text);
    m.redraw();
}

/// Summarization progress of the refs still in flight, for the hold bar.
function contextProgress(ctx) {
    let refs = ctx && ctx.contextRefs ? ctx.contextRefs.filter(function(r) { return r.summarizing; }) : [];
    if (!refs.length) return { label: "Preparing attachments", current: 0, total: 0 };
    let r = refs[0];
    return {
        label: "Summarizing " + (r.name || "attachment") + (refs.length > 1 ? " (+" + (refs.length - 1) + " more)" : ""),
        current: r.summaryCurrent || 0,
        total: r.summaryTotal || 0
    };
}

/// Poll GET /rest/chat/context/{id} until nothing is summarizing, then send. Pauses (no reschedule) while another
/// session is selected; pickSession resumes it when this one is selected again.
/// "Stop summarizing" on the hold bar: cancels every summarization running for the held session (the whole
/// job — remaining chunks and reduce — not just the in-flight LLM call). The poll keeps running and sends the
/// held message once the server reports summarizing=false. Separate from firstMessageStatus, which each poll replaces.
let _firstMessageStopping = false;
async function stopFirstMessageSummaries() {
    let p = pendingFirstMessage;
    if (!p || _firstMessageStopping) return;
    _firstMessageStopping = true;
    m.redraw();
    try {
        await m.request({ method: 'POST', url: applicationPath + "/rest/chat/summarize/cancel", withCredentials: true, body: { sessionId: p.objectId } });
    } catch (e) {
        console.warn("[quickChat] stop summarize failed", e);
        _firstMessageStopping = false;
        page.toast("error", "Could not stop summarizing: " + (e && e.message ? e.message : e));
        m.redraw();
    }
}

function startFirstMessageWait() {
    stopFirstMessageWait();
    _firstMessageStopping = false;
    let p = pendingFirstMessage;
    if (!p) return;
    firstMessageStatus = firstMessageStatus || { label: "Preparing attachments", current: 0, total: 0 };
    m.redraw();
    let tick = async function() {
        _firstMessageTimer = 0;
        if (pendingFirstMessage !== p || !inst || inst.api.objectId() !== p.objectId) return;
        let ctx = null;
        try {
            ctx = await m.request({ method: 'GET', url: applicationPath + "/rest/chat/context/" + p.objectId, withCredentials: true });
        } catch (e) {
            console.warn("[quickChat] context poll failed", e);
        }
        if (pendingFirstMessage !== p) return; // sent ("Send now") or replaced meanwhile
        if (ctx && !ctx.summarizing) { sendFirstMessageNow(); return; }
        firstMessageStatus = contextProgress(ctx);
        m.redraw();
        if (!inst || inst.api.objectId() !== p.objectId) return;
        _firstMessageTimer = setTimeout(tick, _firstMessagePollMs);
    };
    tick();
}

function renderFirstMessageBar() {
    if (!isFirstMessageWaiting()) return null;
    let st = firstMessageStatus || { label: "Preparing attachments", current: 0, total: 0 };
    let text = pendingFirstMessage.text;
    return m("div", {
        class: "flex items-start gap-2 px-3 py-2 mb-2 rounded-xl border border-blue-200 dark:border-blue-800 bg-blue-50 dark:bg-blue-900/20 text-xs text-blue-900 dark:text-blue-100",
        "data-testid": "chat-first-message-bar"
    }, [
        m("span", { class: "material-symbols-outlined animate-spin mt-0.5", style: "font-size:16px" }, "progress_activity"),
        m("div", { class: "min-w-0 flex-1" }, [
            m("div", { "data-testid": "chat-first-message-status" }, st.label + (st.total ? " " + st.current + "/" + st.total : "") + "… your message is sent when it finishes."),
            m("div", { class: "mt-0.5 opacity-70 truncate", title: text }, "“" + text + "”")
        ]),
        m("button", {
            type: "button",
            class: "shrink-0 px-2.5 py-1 rounded-md border border-red-300 text-red-700 hover:bg-red-50 dark:border-red-800 dark:text-red-300 dark:hover:bg-red-900/30 disabled:opacity-50",
            title: "Stop summarizing the attachments (the whole job, not just the current LLM call). Your message is sent once it has stopped.",
            "data-testid": "chat-first-message-stop",
            disabled: _firstMessageStopping,
            onclick: stopFirstMessageSummaries
        }, _firstMessageStopping ? "Stopping…" : "Stop summarizing"),
        m("button", {
            type: "button",
            class: "shrink-0 px-2.5 py-1 rounded-md bg-blue-600 text-white hover:bg-blue-500",
            title: "Send now without waiting for the attachments",
            "data-testid": "chat-first-message-send-now",
            onclick: sendFirstMessageNow
        }, "Send now")
    ]);
}

/// Session name for a quick chat: the start of the text (the server retitles after the first exchange) plus a
/// time suffix so two quick chats with the same opening never collide on name.
function quickChatName(text) {
    let t = text.replace(/\s+/g, " ").trim();
    if (t.length > 40) t = t.substring(0, 40).trim() + "…";
    let d = new Date();
    let pad = function(n) { return (n < 10 ? "0" : "") + n; };
    return t + " " + d.getFullYear() + "-" + pad(d.getMonth() + 1) + "-" + pad(d.getDate()) + " " + pad(d.getHours()) + ":" + pad(d.getMinutes()) + ":" + pad(d.getSeconds());
}

/**
 * Create a quick-chat session (library "Open Chat" config + "memoryChat" template, falling back to "openChat" —
 * Stephen 2026-12-28: chatting into docs defaults to memoryChat, matching the New Chat dialog's pickDefaultTemplate),
 * attach the captured objects, select it and send the text as the first message. The sessions sidebar is
 * collapsed on arrival so the conversation has the width. Exported for Vitest.
 */
async function executeQuickChat(qc) {
    if (!qc || !qc.text) return null;
    sessionsOpen = false;
    let cc = await LLMConnector.resolveConfig("Open Chat");
    if (!cc) cc = await LLMConnector.resolveConfig("generalChat");
    let pt = await LLMConnector.resolveTemplate("memoryChat");
    if (!pt) pt = await LLMConnector.resolveTemplate("openChat");
    if (!cc) {
        page.toast("error", "Quick chat: the \"Open Chat\" config was not found in the chat library.");
        ConversationManager.autoSelectFirst();
        return null;
    }
    let req = await ConversationManager.createSession(quickChatName(qc.text), cc, null, pt);
    if (!req || !req.objectId) {
        page.toast("error", "Quick chat: failed to create the session.");
        ConversationManager.autoSelectFirst();
        return null;
    }
    /// Attach with the NEW session's id explicitly. ContextPanel.attach posts to its module-level session, and
    /// ContextPanel.load skips (without switching) while another load is in flight — through it, a quick chat
    /// could attach to whichever session was loaded before.
    let attachments = qc.attachments || [];
    let failed = 0;
    for (let a of attachments) {
        let body = { sessionId: req.objectId, attachType: a.attachType === "tag" ? "tag" : "context", objectId: a.objectId };
        if (body.attachType === "context") body.objectType = a.schema;
        try {
            await m.request({ method: 'POST', url: applicationPath + "/rest/chat/context/attach", withCredentials: true, body: body });
        } catch (e) {
            failed++;
            console.error("[quickChat] attach failed for " + a.schema + " " + a.objectId, e);
        }
    }
    if (failed) page.toast("warn", "Quick chat: " + failed + " of " + attachments.length + " attachment(s) could not be attached.");
    firstMessageStatus = null;
    pendingFirstMessage = { objectId: req.objectId, text: qc.text, waitForContext: attachments.length > 0 };
    await ConversationManager.refresh();
    ConversationManager.selectSession(req);
    m.redraw();
    return req;
}

/// Exported for Vitest (src/test/chatToolbarOverflow.test.js): select a session and render the header /
/// conversation panel / composer without mounting the whole route (whose oninit needs the chat library on
/// the server).
export { templateCharacterUse, pickSession, renderToolbar, renderSidePanel, renderInput, sessionDebugInfo, confirmClearHistory, executeQuickChat, quickChatName, _setFirstMessagePollMs, _sessionsOpen };

/// Test hook: read (and optionally set) whether the sessions sidebar is open.
function _sessionsOpen(v) { if (v !== undefined) sessionsOpen = !!v; return sessionsOpen; }

// ── Route export ────────────────────────────────────────────────────

export const routes = {
    ...workflowRoutes,
    "/chat": {
        oninit: function() { chatView.oninit(); },
        onremove: function() { chatView.onremove(); },
        view: function() {
            return layout(
                m("div", { class: "app-shell" }, [
                    page.components.navigation ? m(page.components.navigation) : null,
                    m("div", { style: "flex:1;display:flex;overflow:hidden;min-height:0" }, [
                        chatView.view()
                    ])
                ])
            );
        }
    }
};
