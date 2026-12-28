/**
 * LLMConnector — Unified LLM interaction API (ESM port)
 * Core module for all chat/LLM operations: config management, chat/stream,
 * response processing, library resolution, policy/memory events.
 */
import m from 'mithril';
import { page } from '../core/pageClient.js';
import { am7client } from '../core/am7client.js';
import { am7model } from '../core/model.js';
import { am7view } from '../core/view.js';
import { applicationPath } from '../core/config.js';

// ── Policy Event System ──────────────────────────────────────────────
let _policyEventHandlers = [];

// ── Error State ──────────────────────────────────────────────────────
let _errorState = {
    lastError: null,
    consecutiveErrors: 0,
    reset() {
        _errorState.lastError = null;
        _errorState.consecutiveErrors = 0;
    },
    record(error) {
        _errorState.lastError = error;
        _errorState.consecutiveErrors++;
    }
};

// ── Connection Tracking ─────────────────────────────────────────────
// Tracks active LLM connections with hard timeouts to prevent Ollama infinite loops
let _activeConnections = new Map();
let _connectionIdCounter = 0;
const DEFAULT_HARD_TIMEOUT_MS = 300000; // 5 minutes hard limit

// ── system.connection resolution ────────────────────────────────────
// serverUrl / apiKey / requestTimeout live on a system.connection record referenced by
// chatConfig.connection (foreign, followReference:false), so a chatConfig read returns only the
// reference identity (id/objectId/name) and never the endpoint fields. ChatLibraryUtil seeds the
// library connection under /Library/Connections as DEFAULT_CONNECTION_NAME.
const DEFAULT_CONNECTION_NAME = "Local Ollama";
const CONNECTION_FIELDS = ["id", "objectId", "name", "groupId", "serverUrl", "requestTimeout", "dialect", "upstream"];
const CONNECTION_DEFAULT_TIMEOUT_S = 120; // system.connection.requestTimeout model default
let _connectionCache = {};

function connectionKey(ref) {
    if (!ref) return null;
    return ref.objectId || (ref.id ? String(ref.id) : null);
}

// The browser's IANA zone (e.g. "America/Chicago"), sent with each chat message as the ephemeral
// chatRequest.clientTimeZone so the server shows ${now.*} / ${chat.*} and memory ages in the user's zone.
// Never stored server-side. Undefined when the runtime cannot tell; the server then uses its own zone.
function clientTimeZone() {
    try {
        return Intl.DateTimeFormat().resolvedOptions().timeZone || undefined;
    } catch (e) {
        return undefined;
    }
}

function trackConnection(sessionId, type) {
    let id = ++_connectionIdCounter;
    let conn = {
        id: id,
        sessionId: sessionId,
        type: type, // "stream" | "buffered"
        startTime: Date.now(),
        timer: null
    };
    _activeConnections.set(id, conn);
    return id;
}

function untrackConnection(connId) {
    let conn = _activeConnections.get(connId);
    if (conn) {
        if (conn.timer) clearTimeout(conn.timer);
        _activeConnections.delete(connId);
    }
}

function startHardTimeout(connId, timeoutMs, onTimeout) {
    let conn = _activeConnections.get(connId);
    if (!conn) return;
    let ms = timeoutMs || DEFAULT_HARD_TIMEOUT_MS;
    conn.timer = setTimeout(function() {
        console.warn("[LLMConnector] Hard timeout reached for connection " + connId + " (" + conn.type + ", session=" + conn.sessionId + ") after " + Math.round(ms / 1000) + "s");
        _activeConnections.delete(connId);
        if (onTimeout) onTimeout(connId, conn);
    }, ms);
}

const LLMConnector = {

    // ── Config Management ────────────────────────────────────────────

    findChatDir: async function() {
        let chatDir = await page.findObject("auth.group", "DATA", "~/Chat");
        if (!chatDir) console.warn("[LLMConnector] ~/Chat not found");
        return chatDir;
    },

    getOpenChatTemplate: async function(chatDir) {
        if (chatDir) {
            let chatConfigs = await page.listObjects("olio.llm.chatConfig", chatDir.objectId, null, 0, 50);
            let templateCfg = chatConfigs.find(c => c.name === "Open Chat");
            if (templateCfg) {
                return am7client.getFull("olio.llm.chatConfig", templateCfg.objectId);
            }
        }
        let resolved = await LLMConnector.resolveConfig("Open Chat");
        if (resolved) return resolved;
        resolved = await LLMConnector.resolveConfig("generalChat");
        if (resolved) return resolved;
        console.warn("[LLMConnector] No chat template found");
        return null;
    },

    // ── Connection Resolution ────────────────────────────────────────

    /// FK reference shape for chatConfig.connection (create and PATCH both take this form).
    connectionRef: function(conn) {
        if (!conn || (!conn.id && !conn.objectId)) return null;
        let ref = { schema: "system.connection" };
        if (conn.id) ref.id = conn.id;
        if (conn.objectId) ref.objectId = conn.objectId;
        return ref;
    },

    sameConnection: function(a, b) {
        if (!a || !b) return false;
        if (a.objectId && b.objectId) return a.objectId === b.objectId;
        if (a.id && b.id) return a.id === b.id;
        return false;
    },

    cachedConnection: function(ref) {
        let key = connectionKey(ref);
        return key ? (_connectionCache[key] || null) : null;
    },

    /// Resolve a connection reference to its endpoint fields. Nested-path projection on the chatConfig
    /// search is rejected server-side, so this is a separate system.connection search with an explicit
    /// request list. The serializer omits default-valued fields, so a missing requestTimeout means the
    /// model default (120s), not "unset".
    resolveConnection: async function(ref, noCache) {
        let key = connectionKey(ref);
        if (!key) return null;
        if (!noCache && _connectionCache[key]) return _connectionCache[key];
        try {
            let q = am7client.newQuery("system.connection");
            q.entity.request = CONNECTION_FIELDS.slice();
            if (ref.objectId) q.field("objectId", ref.objectId);
            else q.field("id", ref.id);
            q.range(0, 1);
            q.cache(false);
            let qr = await page.search(q);
            let conn = (qr && qr.results && qr.results.length > 0) ? qr.results[0] : null;
            if (conn) {
                if (conn.requestTimeout === undefined || conn.requestTimeout === null) conn.requestTimeout = CONNECTION_DEFAULT_TIMEOUT_S;
                if (conn.objectId) _connectionCache[conn.objectId] = conn;
                if (conn.id) _connectionCache[String(conn.id)] = conn;
            }
            return conn;
        } catch (err) {
            console.warn("[LLMConnector] resolveConnection failed:", err);
            return null;
        }
    },

    /// The library connection seeded by ChatLibraryUtil.populateDefaults (/Library/Connections,
    /// DEFAULT_CONNECTION_NAME), falling back to the first connection in that directory.
    getDefaultConnection: async function() {
        try {
            let dir = await LLMConnector.getLibraryGroup("connection");
            if (!dir) dir = await page.systemLibrary("system.connection");
            if (!dir) {
                console.warn("[LLMConnector] /Library/Connections not found — chat library not initialized?");
                return null;
            }
            let q = am7client.newQuery("system.connection");
            q.entity.request = CONNECTION_FIELDS.slice();
            q.field("groupId", dir.id);
            q.sort("id");
            q.order("ascending");
            q.range(0, 50);
            q.cache(false);
            let qr = await page.search(q);
            let list = (qr && qr.results) ? qr.results : [];
            let conn = list.find(c => c.name === DEFAULT_CONNECTION_NAME) || list[0] || null;
            if (conn) {
                if (conn.requestTimeout === undefined || conn.requestTimeout === null) conn.requestTimeout = CONNECTION_DEFAULT_TIMEOUT_S;
                if (conn.objectId) _connectionCache[conn.objectId] = conn;
                if (conn.id) _connectionCache[String(conn.id)] = conn;
            } else {
                console.warn("[LLMConnector] No system.connection found in " + (dir.path || "/Library/Connections"));
            }
            return conn;
        } catch (err) {
            console.warn("[LLMConnector] getDefaultConnection failed:", err);
            return null;
        }
    },

    /// Request timeout (ms) for a chat call: the resolved connection's requestTimeout, else the
    /// 300s client safety net. Synchronous (cache only) so streamChat can use it; chat() resolves first.
    requestTimeoutMs: function(chatConfig) {
        let conn = LLMConnector.cachedConnection(chatConfig && chatConfig.connection);
        let secs = (conn && conn.requestTimeout) || (DEFAULT_HARD_TIMEOUT_MS / 1000);
        return secs * 1000;
    },

    ensurePrompt: async function(name, system, groupOverride) {
        try {
            let group = groupOverride || await LLMConnector.findChatDir();
            if (!group) return null;

            let q = am7view.viewQuery(am7model.newInstance("olio.llm.promptConfig"));
            q.field("groupId", group.id);
            q.field("name", name);
            q.cache(false);
            let qr = await page.search(q);

            if (qr && qr.results && qr.results.length > 0) {
                let existing = qr.results[0];
                let existingSystem = existing.system || [];
                let newSystem = system || [];
                if (JSON.stringify(existingSystem) !== JSON.stringify(newSystem)) {
                    existing.system = newSystem;
                    await page.patchObject(existing);
                }
                return existing;
            }

            let icfg = am7model.newInstance("olio.llm.promptConfig");
            icfg.api.groupId(group.id);
            icfg.api.groupPath(group.path);
            icfg.api.name(name);
            icfg.entity.system = system || [];
            await page.createObject(icfg.entity);
            qr = await page.search(q);
            return (qr && qr.results && qr.results.length > 0) ? qr.results[0] : null;
        } catch (err) {
            console.error("[LLMConnector] ensurePrompt failed:", err);
            return null;
        }
    },

    ensureConfig: async function(name, template, overrides, groupOverride) {
        try {
            let group = groupOverride || await LLMConnector.findChatDir();
            if (!group) return null;

            let q = am7view.viewQuery(am7model.newInstance("olio.llm.chatConfig"));
            q.field("groupId", group.id);
            q.field("name", name);
            q.cache(false);
            let qr = await page.search(q);

            // The endpoint (serverUrl/apiKey/requestTimeout) is the referenced system.connection, not a
            // chatConfig field: follow the template's connection, else the library default connection.
            let connRef = LLMConnector.connectionRef(template && template.connection);
            if (!connRef) connRef = LLMConnector.connectionRef(await LLMConnector.getDefaultConnection());

            if (qr && qr.results && qr.results.length > 0) {
                let existing = qr.results[0];
                let needsPatch = false;
                let syncFields = ["serviceType", "model", "apiVersion"];
                for (let f of syncFields) {
                    if (template && template[f] && existing[f] !== template[f]) {
                        existing[f] = template[f];
                        needsPatch = true;
                    }
                }
                if (connRef && !LLMConnector.sameConnection(existing.connection, connRef)) {
                    existing.connection = connRef;
                    needsPatch = true;
                }
                if (overrides) {
                    for (let f in overrides) {
                        if (!overrides.hasOwnProperty(f)) continue;
                        if (f === "chatOptions" && typeof overrides[f] === "object") {
                            if (!existing.chatOptions) existing.chatOptions = { schema: "olio.llm.chatOptions" };
                            for (let k in overrides[f]) {
                                if (overrides[f].hasOwnProperty(k) && existing.chatOptions[k] !== overrides[f][k]) {
                                    existing.chatOptions[k] = overrides[f][k];
                                    needsPatch = true;
                                }
                            }
                        } else if (existing[f] !== overrides[f]) {
                            existing[f] = overrides[f];
                            needsPatch = true;
                        }
                    }
                }
                if (needsPatch) {
                    await page.patchObject(existing);
                }
                return existing;
            }

            // Create new from template
            let newCfg = {
                schema: "olio.llm.chatConfig",
                groupId: group.id,
                groupPath: group.path,
                name: name
            };
            if (connRef) newCfg.connection = connRef;
            if (template) {
                let cloneFields = ["model", "serviceType", "apiVersion",
                    "rating", "setting", "assist", "stream", "prune", "useNLP",
                    "messageTrim", "remindEvery", "keyframeEvery", "autoTitle",
                    "autoTunePrompts", "autoTuneChatOptions",
                    "extractMemories", "memoryBudget", "memoryExtractionEvery",
                    "terrain", "populationDescription",
                    "animalDescription", "universeName", "worldName"];
                for (let f of cloneFields) {
                    if (template[f] !== undefined) newCfg[f] = template[f];
                }
                if (template.chatOptions) {
                    let co = { schema: "olio.llm.chatOptions" };
                    let optKeys = ["max_tokens", "min_p", "num_ctx", "num_gpu",
                        "repeat_last_n", "repeat_penalty", "temperature", "top_k",
                        "top_p", "typical_p", "frequency_penalty", "presence_penalty", "seed"];
                    for (let k of optKeys) {
                        if (template.chatOptions[k] !== undefined) co[k] = template.chatOptions[k];
                    }
                    newCfg.chatOptions = co;
                }
            }
            if (overrides) {
                for (let f in overrides) {
                    if (overrides.hasOwnProperty(f)) {
                        if (f === "chatOptions" && newCfg.chatOptions && typeof overrides[f] === "object") {
                            for (let k in overrides[f]) {
                                if (overrides[f].hasOwnProperty(k)) newCfg.chatOptions[k] = overrides[f][k];
                            }
                        } else {
                            newCfg[f] = overrides[f];
                        }
                    }
                }
            }
            await page.createObject(newCfg);
            qr = await page.search(q);
            return (qr && qr.results && qr.results.length > 0) ? qr.results[0] : null;
        } catch (err) {
            console.error("[LLMConnector] ensureConfig failed:", err);
            return null;
        }
    },

    /// Dedicated, user-editable config for a feature (e.g. "wordBattle.chat", "cardGame.director.chat").
    /// If a config by that name exists — the user's own (~/Chat), else the shared library — it is returned
    /// UNCHANGED: unlike ensureConfig, nothing is synced from a template or overridden, so model/connection/
    /// option edits the user makes to it stick. Otherwise the "Open Chat" config is cloned into ~/Chat under
    /// that name, with `overrides` (e.g. { chatOptions: { temperature: 0.4 } }) applied at creation only.
    /// No model or endpoint is hard-coded: everything comes from the existing config or the Open Chat template.
    ensureDedicatedConfig: async function(name, overrides) {
        try {
            let existing = await LLMConnector.resolveConfig(name);
            if (existing && existing.objectId) return existing;

            let chatDir = await LLMConnector.findChatDir();
            if (!chatDir) return null;
            // Direct ~/Chat lookup as well, so a transient resolve miss can never route an existing config
            // through ensureConfig's template-sync branch (which would overwrite the user's model/connection).
            let q = am7view.viewQuery(am7model.newInstance("olio.llm.chatConfig"));
            q.field("groupId", chatDir.id);
            q.field("name", name);
            q.cache(false);
            let qr = await page.search(q);
            if (qr && qr.results && qr.results.length > 0) return qr.results[0];

            let template = await LLMConnector.getOpenChatTemplate(chatDir);
            if (!template) {
                console.warn("[LLMConnector] ensureDedicatedConfig: no Open Chat template to clone for '" + name + "'");
                return null;
            }
            return await LLMConnector.ensureConfig(name, template, overrides, chatDir);
        } catch (err) {
            console.error("[LLMConnector] ensureDedicatedConfig failed for '" + name + "':", err);
            return null;
        }
    },

    /// createSession, but a session found by name that points at a DIFFERENT chat or prompt config (e.g. one
    /// left over from before a feature moved to a dedicated config) is deleted and recreated, so a stale
    /// same-named session can never pin the old config. Matches on objectId, else id, of each reference.
    ensureSession: async function(name, chatCfg, promptCfg) {
        function sameRef(a, b) {
            if (!a || !b) return false;
            if (a.objectId && b.objectId) return a.objectId === b.objectId;
            return a.id !== undefined && a.id === b.id;
        }
        let sess = await LLMConnector.createSession(name, chatCfg, promptCfg);
        if (sess && (!sameRef(sess.chatConfig, chatCfg) || !sameRef(sess.promptConfig, promptCfg))) {
            console.info("[LLMConnector] Session '" + name + "' used another config; recreating it");
            if (!sess[am7model.jsonModelKey]) sess[am7model.jsonModelKey] = "olio.llm.chatRequest";
            await LLMConnector.deleteSession(sess, true);
            sess = await LLMConnector.createSession(name, chatCfg, promptCfg);
        }
        return sess;
    },

    createSession: async function(name, chatCfg, promptCfg) {
        // Delegates to chatUtil.getChatRequest — import lazily to avoid circular
        const { am7chat } = await import('./chatUtil.js');
        return am7chat.getChatRequest(name, chatCfg, promptCfg);
    },

    // ── Chat Operations ──────────────────────────────────────────────

    chat: async function(session, message) {
        if (!session) {
            console.error("[LLMConnector] Chat request is not defined.");
            return null;
        }
        if (!session.chatConfig || !session.promptConfig) {
            console.error("[LLMConnector] Chat request is missing the prompt or chat config.");
            return null;
        }
        session.message = message;
        session.uid = page.uid();
        session.clientTimeZone = clientTimeZone();
        await LLMConnector.resolveConnection(session.chatConfig.connection);
        let timeoutMs = LLMConnector.requestTimeoutMs(session.chatConfig);
        let connId = trackConnection(session.objectId, "buffered");
        startHardTimeout(connId, timeoutMs);
        try {
            let result = await m.request({
                method: 'POST',
                url: applicationPath + "/rest/chat/text",
                withCredentials: true,
                body: session,
                config: function(xhr) { xhr.timeout = timeoutMs; }
            });
            _errorState.reset();
            return result;
        } catch(e) {
            _errorState.record(e);
            throw e;
        } finally {
            untrackConnection(connId);
        }
    },

    streamChat: function(session, message, callbacks) {
        if (!session || !session.objectId) {
            console.error("[LLMConnector] streamChat requires session with objectId");
            return;
        }
        if (!page.wss) {
            console.error("[LLMConnector] WebSocket service not available");
            return;
        }
        let schema = session[am7model.jsonModelKey] || session.schema || "olio.llm.chatRequest";
        let chatReq = {
            schema: schema,
            objectId: session.objectId,
            uid: page.uid(),
            message: message,
            clientTimeZone: clientTimeZone()
        };
        // Track this stream connection with hard timeout. streamChat is synchronous, so the timeout
        // comes from the connection cache; warm it for the next call if this is the first stream.
        if (session.chatConfig && session.chatConfig.connection && !LLMConnector.cachedConnection(session.chatConfig.connection)) {
            LLMConnector.resolveConnection(session.chatConfig.connection);
        }
        let timeoutMs = LLMConnector.requestTimeoutMs(session.chatConfig);
        let connId = trackConnection(session.objectId, "stream");
        startHardTimeout(connId, timeoutMs, function(cid, conn) {
            // Auto-cancel on hard timeout
            console.warn("[LLMConnector] Auto-cancelling hung stream for session " + conn.sessionId);
            LLMConnector.cancelStream(session);
            if (callbacks && callbacks.onchaterror) {
                callbacks.onchaterror(null, "Hard timeout: LLM connection exceeded " + Math.round(timeoutMs / 1000) + "s");
            }
        });

        // Wrap callbacks to untrack on completion
        let origComplete = callbacks.onchatcomplete;
        let origError = callbacks.onchaterror;
        callbacks.onchatcomplete = function(id) {
            untrackConnection(connId);
            if (origComplete) origComplete(id);
        };
        callbacks.onchaterror = function(id, err) {
            untrackConnection(connId);
            if (origError) origError(id, err);
        };

        page.chatStream = callbacks;
        page.wss.send("chat", JSON.stringify(chatReq), undefined, schema);
    },

    cancelStream: function(session) {
        if (!session || !page.wss) return;
        let schema = session[am7model.jsonModelKey] || session.schema || "olio.llm.chatRequest";
        let stopReq = {
            schema: schema,
            objectId: session.objectId,
            uid: page.uid(),
            message: "[stop]"
        };
        page.wss.send("chat", JSON.stringify(stopReq), undefined, schema);
    },

    getHistory: async function(session) {
        if (!session || !session.objectId) return null;
        let schema = session[am7model.jsonModelKey] || session.schema || "olio.llm.chatRequest";
        let chatReq = {
            schema: schema,
            objectId: session.objectId,
            uid: page.uid()
        };
        return m.request({
            method: 'POST',
            url: applicationPath + "/rest/chat/history",
            withCredentials: true,
            body: chatReq
        });
    },

    // ── Response Processing ──────────────────────────────────────────

    extractContent: function(response) {
        if (!response) return null;
        if (typeof response === 'string') return response;

        if (response.messages && Array.isArray(response.messages)) {
            for (let i = response.messages.length - 1; i >= 0; i--) {
                if (response.messages[i].role === 'assistant') {
                    return response.messages[i].displayContent || response.messages[i].content || "";
                }
            }
        }

        if (response.message) return response.message;
        if (response.content) return response.content;
        if (response.choices && response.choices[0]) {
            let choice = response.choices[0];
            return (choice.message && choice.message.content) || choice.content || choice.text;
        }
        if (response.results && response.results.length > 0) {
            return response.results[0].content || response.results[0].message;
        }
        return null;
    },

    parseDirective: function(content, options) {
        if (!content) return null;
        let opts = options || {};
        let jsonStr = content.trim();

        jsonStr = jsonStr.replace(/^```(?:json)?\s*/i, '').replace(/\s*```$/i, '');
        let firstBrace = jsonStr.indexOf('{');
        if (firstBrace === -1) return null;

        let lastBrace = jsonStr.lastIndexOf('}');
        if (lastBrace !== -1 && lastBrace > firstBrace) {
            jsonStr = jsonStr.substring(firstBrace, lastBrace + 1);
        } else {
            jsonStr = jsonStr.substring(firstBrace);
        }

        jsonStr = LLMConnector.repairJson(jsonStr);

        try {
            return JSON.parse(jsonStr);
        } catch (strictErr) {
            if (opts.strict) return null;
        }

        // Lenient JS-object parsing
        try {
            let fixed = jsonStr;
            fixed = fixed.replace(/\/\/[^\n]*/g, '');
            fixed = fixed.replace(/\/\*[\s\S]*?\*\//g, '');

            let preserved = [];
            fixed = fixed.replace(/"(?:[^"\\]|\\.)*"/g, function(match) {
                preserved.push(match);
                return '"__P' + (preserved.length - 1) + '__"';
            });

            fixed = fixed.replace(/([{,\[]\s*)([a-zA-Z_]\w*)\s*:/g, '$1"$2":');
            fixed = fixed.replace(/:\s*([a-zA-Z_][a-zA-Z0-9_]*)\s*([,}\]])/g, function(match, val, term) {
                if (val === 'true' || val === 'false' || val === 'null') return match;
                return ': "' + val + '"' + term;
            });
            fixed = fixed.replace(/([[,]\s*)([a-zA-Z_][a-zA-Z0-9_]*)\s*(?=[,\]])/g, function(match, prefix, val) {
                if (val === 'true' || val === 'false' || val === 'null') return match;
                return prefix + '"' + val + '"';
            });

            fixed = fixed.replace(/'([^']*?)'/g, '"$1"');
            fixed = fixed.replace(/,\s*([}\]])/g, '$1');
            fixed = fixed.replace(/([{\[]\s*),/g, '$1');
            fixed = fixed.replace(/"__P(\d+)__"/g, function(_, i) { return preserved[parseInt(i)]; });
            fixed = LLMConnector.repairJson(fixed);
            return JSON.parse(fixed);
        } catch (lenientErr) {
            return null;
        }
    },

    repairJson: function(json) {
        if (!json) return json;
        json = json.replace(/,\s*[a-zA-Z_"'][^{}[\]]*$/, '');
        json = json.replace(/:\s*$/, ': null');
        json = json.replace(/,\s*$/, '');

        let openBraces = 0, openBrackets = 0;
        let inString = false, escape = false, stringChar = '';
        for (let i = 0; i < json.length; i++) {
            let ch = json[i];
            if (escape) { escape = false; continue; }
            if (ch === '\\') { escape = true; continue; }
            if (!inString && (ch === '"' || ch === "'")) { inString = true; stringChar = ch; continue; }
            if (inString && ch === stringChar) { inString = false; continue; }
            if (inString) continue;
            if (ch === '{') openBraces++;
            else if (ch === '}') openBraces--;
            else if (ch === '[') openBrackets++;
            else if (ch === ']') openBrackets--;
        }

        if (inString) json += stringChar;
        if (openBrackets > 0 || openBraces > 0) {
            for (let i = 0; i < openBrackets; i++) json += ']';
            for (let i = 0; i < openBraces; i++) json += '}';
            json = json.replace(/,\s*([}\]])/g, '$1');
        }
        return json;
    },

    // ── Session Management ───────────────────────────────────────────

    deleteSession: async function(session, force, callback) {
        async function doDelete() {
            if (session.session) {
                let q = am7client.newQuery(session.sessionType);
                q.field("id", session.session.id);
                try {
                    let qr = await page.search(q);
                    if (qr && qr.results && qr.results.length > 0) {
                        await page.deleteObject(session.sessionType, qr.results[0].objectId);
                    }
                } catch (e) {
                    console.error("[LLMConnector] Error deleting session data", e);
                }
            }
            await page.deleteObject(session[am7model.jsonModelKey], session.objectId);
            if (callback) callback(session);
        }
        if (!force) {
            page.components.dialog.confirm("Delete chat session?", doDelete);
        } else {
            await doDelete();
        }
    },

    // ── Content Pruning ──────────────────────────────────────────────

    pruneTag: function(cnt, tag) {
        if (!cnt) return cnt || "";
        let tdx1 = cnt.toLowerCase().indexOf("<" + tag + ">");
        let maxCheck = 20;
        let check = 0;
        while (tdx1 > -1) {
            if (check++ >= maxCheck) break;
            let tdx2 = cnt.toLowerCase().indexOf("</" + tag + ">");
            if (tdx1 > -1 && tdx2 > -1 && tdx2 > tdx1) {
                cnt = cnt.substring(0, tdx1) + cnt.substring(tdx2 + tag.length + 3, cnt.length);
            }
            tdx1 = cnt.toLowerCase().indexOf("<" + tag + ">");
        }
        return cnt;
    },

    pruneToMark: function(cnt, mark) {
        if (!cnt) return cnt || "";
        let idx = cnt.indexOf(mark);
        if (idx > -1) cnt = cnt.substring(0, idx);
        return cnt;
    },

    pruneOther: function(cnt) {
        if (!cnt) return cnt || "";
        return cnt.replace(/\[interrupted\]/g, "");
    },

    pruneOut: function(cnt, start, end) {
        if (!cnt) return cnt || "";
        let idx1 = cnt.indexOf(start);
        let idx2 = cnt.indexOf(end);
        if (idx1 > -1 && idx2 > -1 && idx2 > idx1) {
            cnt = cnt.substring(0, idx1) + cnt.substring(idx2 + end.length, cnt.length);
        }
        return cnt;
    },

    pruneAll: function(cnt) {
        if (!cnt) return "";
        cnt = LLMConnector.pruneToMark(cnt, "<|reserved_special_token");
        cnt = LLMConnector.pruneTag(cnt, "private");
        cnt = LLMConnector.pruneTag(cnt, "think");
        cnt = LLMConnector.pruneTag(cnt, "thought");
        cnt = LLMConnector.pruneToMark(cnt, "(Metrics");
        cnt = LLMConnector.pruneToMark(cnt, "(Reminder");
        cnt = LLMConnector.pruneToMark(cnt, "(KeyFrame");
        cnt = LLMConnector.pruneOut(cnt, "--- INTERACTION HISTORY", "END INTERACTION HISTORY ---");
        cnt = LLMConnector.pruneOther(cnt);
        return cnt;
    },

    pruneCode: function(cnt) {
        if (!cnt) return cnt || "";
        return cnt.replace(/```[\s\S]*?```/g, "").trim();
    },

    // ── Config Cloning ───────────────────────────────────────────────

    cloneConfig: function(template, overrides) {
        let clone = {};
        if (template) {
            for (let key in template) {
                if (template.hasOwnProperty(key)) clone[key] = template[key];
            }
        }
        delete clone.objectId;
        delete clone.id;
        delete clone.urn;
        delete clone.createdDate;
        delete clone.modifiedDate;

        if (overrides) {
            for (let key in overrides) {
                if (overrides.hasOwnProperty(key)) clone[key] = overrides[key];
            }
        }
        return clone;
    },

    // ── Policy Event System ──────────────────────────────────────────

    onPolicyEvent: function(handler) {
        if (typeof handler === "function") _policyEventHandlers.push(handler);
    },

    handlePolicyEvent: function(data) {
        for (let h of _policyEventHandlers) {
            try { h(data); } catch (e) { console.error("[LLMConnector] Policy event handler error:", e); }
        }
    },

    removePolicyEventHandler: function(handler) {
        let idx = _policyEventHandlers.indexOf(handler);
        if (idx > -1) _policyEventHandlers.splice(idx, 1);
    },

    // ── Error State ──────────────────────────────────────────────────

    errorState: _errorState,

    // ── Connection Tracking ─────────────────────────────────────────

    getActiveConnections: function() {
        let result = [];
        _activeConnections.forEach(function(conn) {
            result.push({
                id: conn.id,
                sessionId: conn.sessionId,
                type: conn.type,
                elapsed: Math.round((Date.now() - conn.startTime) / 1000)
            });
        });
        return result;
    },

    getActiveConnectionCount: function() {
        return _activeConnections.size;
    },

    abortAllConnections: function() {
        let count = _activeConnections.size;
        _activeConnections.forEach(function(conn) {
            if (conn.timer) clearTimeout(conn.timer);
        });
        _activeConnections.clear();
        if (count > 0) console.warn("[LLMConnector] Aborted " + count + " active connections");
        return count;
    },

    // ── Memory Events ────────────────────────────────────────────────

    lastMemoryEvent: null,

    /// Server memoryEvent: type is the outcome (extracted | skipped | failed | gaveup | recalled | keyframe),
    /// data the JSON envelope {requestId, data: "<reason>|<message>"} (Chat.reportMemoryOutcome).
    /// Toasts only what the user should act on or would want to know: a failure / abandoned window, and
    /// a successful extraction that created memories. Skips (config, busy LLM) only update the memory
    /// panel's status line — they recur every turn and would otherwise toast-spam.
    handleMemoryEvent: function(data) {
        let evt = Object.assign({}, data || {});
        let parsed = LLMConnector.parseMemoryEvent(evt.type, evt.data);
        Object.assign(evt, parsed);
        LLMConnector.lastMemoryEvent = evt;
        if (parsed.outcome === "failed" || parsed.outcome === "gaveup") {
            page.toast("warn", "Memory: " + parsed.message, 6000);
        } else if (parsed.outcome === "extracted" && parsed.reason === "OK") {
            page.toast("info", parsed.message, 3000);
        }
        if (["extracted", "skipped", "failed", "gaveup"].indexOf(parsed.outcome) !== -1) {
            import('./MemoryPanel.js').then(mp => {
                if (mp && mp.MemoryPanel && mp.MemoryPanel.onMemoryEvent) mp.MemoryPanel.onMemoryEvent(parsed);
            }).catch(() => {});
        }
        m.redraw();
    },

    /// Pure: split a memoryEvent into {outcome, reason, message, requestId, time}.
    parseMemoryEvent: function(type, raw) {
        let out = { outcome: type || "", reason: "", message: "", requestId: null, time: Date.now() };
        let payload = raw;
        if (typeof raw === "string" && raw.charAt(0) === "{") {
            try { let j = JSON.parse(raw); out.requestId = j.requestId || null; payload = j.data; } catch (e) { payload = raw; }
        } else if (raw && typeof raw === "object") {
            out.requestId = raw.requestId || null;
            payload = raw.data;
        }
        payload = (payload === undefined || payload === null) ? "" : String(payload);
        let bar = payload.indexOf("|");
        if (bar > -1) {
            out.reason = payload.substring(0, bar);
            out.message = payload.substring(bar + 1);
        } else {
            out.message = payload;
        }
        return out;
    },

    // ── Evaluation / Background Progress ─────────────────────────────
    // Handles the server's `evalProgress` chirps (phase + detail). These are progress
    // notifications for background evaluation and memory-extraction phases — they are NOT
    // policy violations. In-progress phases drive the subtle bgActivity indicator; results
    // and genuine mid-stream violations produce toasts. Ported from the Ux7 reference
    // (deprecated/AccountManagerUx7/client/pageClient.js evalProgress branch).

    handleEvalProgress: function(phase, detail) {
        phase = phase || "";
        detail = detail || "";
        switch (phase) {
            case "policy":
                page.toast("info", "Evaluating: " + detail, 3000);
                break;
            case "policyDone":
                if (detail !== "passed") page.toast("warn", "Policy result: " + detail, 4000);
                break;
            case "compliance":
                page.toast("info", "Evaluating: " + detail, 4000);
                break;
            case "complianceDone":
                if (detail !== "passed") page.toast("info", "Compliance check: " + detail, 3000);
                break;
            case "interaction":
                page.toast("info", "Evaluating: " + detail, 3000);
                break;
            case "interactionDone":
                if (detail === "error") page.toast("warn", "Interaction evaluation failed", 3000);
                break;
            case "keyframe":
                LLMConnector.setBgActivity("psychology", "Memorizing conversation…");
                break;
            case "keyframeDone":
                LLMConnector.setBgActivity(null, null);
                break;
            case "memoryExtract":
                LLMConnector.setBgActivity("neurology", "Forming memories…");
                break;
            case "memoryExtractDone":
                // Clears the indicator only. The outcome toast (with the reason) comes from the
                // memoryEvent the server sends alongside — handleMemoryEvent — so it is not doubled here.
                LLMConnector.setBgActivity(null, null);
                // Dynamic import avoids a static LLMConnector <-> MemoryPanel cycle.
                import('./MemoryPanel.js').then(mp => {
                    if (mp && mp.MemoryPanel && mp.MemoryPanel.refresh) mp.MemoryPanel.refresh();
                }).catch(() => {});
                break;
            case "midStreamViolation":
                page.toast("warn", "Policy: " + detail, 5000);
                break;
            default:
                break;
        }
        m.redraw();
    },

    // ── Autotune Events ──────────────────────────────────────────────

    lastAutotuneEvent: null,

    handleAutotuneEvent: function(type, detail) {
        type = type || "";
        detail = detail || "";
        if (type === "promptSuggestion") {
            page.toast("info", "Autotune: Prompt revision suggested after policy violation", 5000);
        } else if (type === "optionsRebalance") {
            page.toast("info", "Autotune: Chat options rebalanced — " + detail, 5000);
        } else if (type === "complianceViolation") {
            page.toast("warn", "Compliance: " + detail, 6000);
        }
        LLMConnector.lastAutotuneEvent = { type: type, data: detail };
        m.redraw();
    },

    // ── Interaction Events ───────────────────────────────────────────

    lastInteractionEvent: null,

    handleInteractionEvent: function(dataJson) {
        let iData = null;
        try { iData = typeof dataJson === "string" ? JSON.parse(dataJson) : dataJson; }
        catch (e) { iData = dataJson; }
        if (iData && iData.interactionType) {
            let summary = iData.summary || "";
            page.toast("info", String(iData.interactionType).toLowerCase() + " — " + summary, 5000);
        }
        LLMConnector.lastInteractionEvent = iData;
        m.redraw();
    },

    // ── Background Activity ──────────────────────────────────────────

    bgActivity: null,
    _bgActivityTimer: null,
    _bgActivityLock: 0,

    lockBgActivity: function() {
        return ++LLMConnector._bgActivityLock;
    },

    unlockBgActivity: function(token) {
        if (LLMConnector._bgActivityLock === token) LLMConnector._bgActivityLock = 0;
    },

    /// Auto-expiry for an UNLOCKED indicator: a safety net so a caller that forgets to clear does
    /// not wedge the strip forever.
    _BG_EXPIRY_MS: 90000,
    /// Backstop for a LOCKED indicator. A lock means the caller has taken responsibility for
    /// clearing it in a finally, so the short net must not fire mid-operation — but a caller that
    /// dies without unlocking still must not wedge the strip, so the net becomes long rather than
    /// absent. 30 minutes matches AsyncJobRegistry.COMPLETED_TTL_MS, the longest any owner here
    /// legitimately lives.
    _BG_LOCKED_EXPIRY_MS: 30 * 60 * 1000,

    setBgActivity: function(icon, label) {
        if (LLMConnector._bgActivityLock > 0 && !(icon && label)) return;
        if (LLMConnector._bgActivityTimer) {
            clearTimeout(LLMConnector._bgActivityTimer);
            LLMConnector._bgActivityTimer = null;
        }
        LLMConnector.bgActivity = icon && label ? { icon, label } : null;
        if (LLMConnector.bgActivity) {
            // The 90s net was shorter than the work it was covering. A picture-book extraction
            // chunk takes 80-110s and a ChapBook scene can take longer, so an indicator set once
            // at the start of a held operation vanished mid-run while the job was perfectly
            // healthy — the strip said "idle" and the user assumed it had died. Holding the lock
            // now suppresses the short net in favour of a long backstop.
            let expiry = LLMConnector._bgActivityLock > 0
                ? LLMConnector._BG_LOCKED_EXPIRY_MS
                : LLMConnector._BG_EXPIRY_MS;
            LLMConnector._bgActivityTimer = setTimeout(function() {
                LLMConnector.bgActivity = null;
                LLMConnector._bgActivityTimer = null;
                LLMConnector._bgActivityLock = 0;
                m.redraw();
            }, expiry);
        }
        m.redraw();
    },

    // ── Shared Library ───────────────────────────────────────────────

    _libraryStatus: null,
    _libraryStatusChecked: false,

    checkLibrary: async function() {
        try {
            return await m.request({
                method: 'GET',
                url: applicationPath + "/rest/chat/library/status",
                withCredentials: true
            });
        } catch (err) {
            console.error("[LLMConnector] checkLibrary failed:", err);
            return { initialized: false };
        }
    },

    initLibrary: async function(serverUrl, model, serviceType) {
        try {
            return await m.request({
                method: 'POST',
                url: applicationPath + "/rest/chat/library/init",
                withCredentials: true,
                body: { serverUrl, model, serviceType }
            });
        } catch (err) {
            /// 403: only an administrator may initialize the shared chat library (server message in err.response.error).
            if (err && err.code === 403) {
                let msg = (err.response && err.response.error) ? err.response.error : "Chat library not initialized - ask an administrator.";
                return { status: "forbidden", error: msg };
            }
            console.error("[LLMConnector] initLibrary failed:", err);
            return null;
        }
    },

    initPromptLibrary: async function() {
        try {
            return await m.request({
                method: 'POST',
                url: applicationPath + "/rest/chat/library/prompt/init",
                withCredentials: true
            });
        } catch (err) {
            /// 403: only an administrator may seed the prompt library (2026-12-25; Admin > System). The
            /// priming callers (picker, ChapBook, list) call this for every user, so a refusal is an
            /// expected answer, not a failure to log.
            if (err && err.code === 403) {
                let msg = (err.response && err.response.error) ? err.response.error : "Only an administrator can load the default prompt library.";
                return { status: "forbidden", error: msg };
            }
            console.error("[LLMConnector] initPromptLibrary failed:", err);
            return null;
        }
    },

    initPolicyLibrary: async function() {
        try {
            return await m.request({
                method: 'POST',
                url: applicationPath + "/rest/chat/library/policy/init",
                withCredentials: true
            });
        } catch (err) {
            console.error("[LLMConnector] initPolicyLibrary failed:", err);
            return null;
        }
    },

    getLibraryGroup: async function(type) {
        try {
            let result = await m.request({
                method: 'GET',
                url: applicationPath + "/rest/chat/library/dir/" + encodeURIComponent(type),
                withCredentials: true,
                extract: function(xhr) {
                    if (xhr.status === 404) return null;
                    try { return JSON.parse(xhr.responseText); } catch(e) { return null; }
                }
            });
            if (result && result.error) return null;
            return result;
        } catch (err) {
            return null;
        }
    },

    findLibraryChatDir: async function() {
        let dir = await page.findObject("auth.group", "DATA", "/Library/ChatConfigs");
        if (!dir) console.warn("[LLMConnector] /Library/ChatConfigs not found");
        return dir;
    },

    resolveConfig: async function(name, group) {
        try {
            let url = applicationPath + "/rest/chat/library/chat/" + encodeURIComponent(name);
            if (group) url += "?group=" + encodeURIComponent(group);
            return await m.request({ method: 'GET', url, withCredentials: true });
        } catch (err) {
            console.warn("[LLMConnector] resolveConfig failed for '" + name + "':", err);
            return null;
        }
    },

    resolvePrompt: async function(name, group) {
        try {
            let url = applicationPath + "/rest/chat/library/prompt/" + encodeURIComponent(name);
            if (group) url += "?group=" + encodeURIComponent(group);
            return await m.request({ method: 'GET', url, withCredentials: true });
        } catch (err) {
            console.warn("[LLMConnector] resolvePrompt failed for '" + name + "':", err);
            return null;
        }
    },

    resolveTemplate: async function(name, group) {
        try {
            let url = applicationPath + "/rest/chat/library/template/" + encodeURIComponent(name);
            if (group) url += "?group=" + encodeURIComponent(group);
            return await m.request({ method: 'GET', url, withCredentials: true });
        } catch (err) {
            console.warn("[LLMConnector] resolveTemplate failed for '" + name + "':", err);
            return null;
        }
    },

    ensureLibrary: async function() {
        if (LLMConnector._libraryStatusChecked && LLMConnector._libraryStatus
            && LLMConnector._libraryStatus.initialized) {
            return true;
        }
        let status = await LLMConnector.checkLibrary();
        LLMConnector._libraryStatus = status;
        LLMConnector._libraryStatusChecked = true;
        return status && status.initialized;
    },

    resetLibraryCache: function() {
        LLMConnector._libraryStatus = null;
        LLMConnector._libraryStatusChecked = false;
    }
};

export { LLMConnector };
export default LLMConnector;
