import m from 'mithril';
import { applicationPath } from './config.js';
import { am7model } from './model.js';
import { am7view } from './view.js';
import { uwm, am7client } from './am7client.js';
import { Dialog } from '../components/dialogCore.js';
import { FullCanvasViewer, GridPreview, injectCSS as ivCSS } from '../components/imageViewer.js';

// --- Context ---

function getContextRoles() {
    return {
        api: false,
        userReader: false,
        roleReader: false,
        permissionReader: false,
        author: false,
        user: false,
        systemAdmin: false,
        accountAdmin: false,
        objectAdmin: false,
        dataAdmin: false
    };
}

function newContextModel() {
    return {
        streams: {},
        contextObjects: {},
        entitlements: {},
        tags: {},
        favorites: {},
        controls: {},
        requests: {},
        contextViews: {},
        roles: getContextRoles(),
        notifications: [],
        messages: [],
        pendingEntity: undefined
    };
}

let contextModel = newContextModel();

function clearContextObject(id) {
    delete contextModel.streams[id];
    delete contextModel.contextObjects[id];
    delete contextModel.entitlements[id];
    delete contextModel.tags[id];
    delete contextModel.controls[id];
    delete contextModel.requests[id];
    delete contextModel.contextViews[id];
}

// --- UID ---

let uidStub = "xxxxxxxx-xxxx-9xxx-yxxx-xxxxxxxxxxxx";
let luidStub = "xxxx-xxxx";

function uid(temp) {
    return temp.replace(/[xy]/g, function (c) {
        const r = Math.random() * 16 | 0,
            v = c == 'x' ? r : (r & 0x3 | 0x8);
        return v.toString(16);
    });
}

// --- Toast ---

let toast = [];
let toastConfig = {
    info: {
        ico: "info",
        style: "text-gray-500 bg-white dark:bg-black dark:text-gray-300",
        icoStyle: "text-blue-500 dark:text-blue-300",
        timeout: 5000
    },
    success: {
        ico: "check",
        style: "text-gray-500 bg-green-200 dark:bg-green-800 dark:text-gray-300",
        icoStyle: "text-black dark:text-white",
        timeout: 5000
    },
    warn: {
        ico: "warning",
        style: "bg-yellow-200 text-black dark:text-white dark:bg-yellow-800",
        icoStyle: "text-black dark:text-white",
        timeout: 10000
    },
    error: {
        ico: "stop",
        style: "bg-red-200 text-black dark:text-white dark:bg-red-700",
        icoStyle: "text-black dark:text-white",
        timeout: 15000
    }
};

// P10-D 2 (§6.C 267 i): the region never piles up over the page toolbar. A toast identical to one still showing
// (same type + message) is collapsed into it — its counter goes up and its timer restarts — and the region
// holds at most TOAST_MAX_VISIBLE: a newer toast evicts the oldest one that is neither an error nor sticky
// (expiry < 0, the indefinite progress toasts cleared by clearToast). Errors and sticky toasts are never evicted.
const TOAST_MAX_VISIBLE = 3;
let toastTimers = {};

function liveToasts() { return toast.filter((t) => !t.burning); }

function armToastExpiry(nt) {
    if (toastTimers[nt.id]) { window.clearTimeout(toastTimers[nt.id]); delete toastTimers[nt.id]; }
    if (nt.expiry >= 0) {
        toastTimers[nt.id] = window.setTimeout(() => { burnToast(nt); }, nt.expiry);
    }
}

function removeToast(id) {
    if (toastTimers[id]) { window.clearTimeout(toastTimers[id]); delete toastTimers[id]; }
    toast = toast.filter((t) => t.id != id);
}

function burnToast(nt) {
    if (nt.burning) return;
    nt.burning = true;
    let o = document.querySelector("#toast-box-" + nt.id);
    if (o) {
        o.className = "transition transition-0 toast-box " + toastConfig[nt.type].style;
    }
    window.setTimeout(() => {
        nt.visible = false;
        removeToast(nt.id);
        m.redraw();
    }, 300);
}

// Dismiss one toast by id (e.g. an indefinite expiry -1 progress toast) without clearing the others.
function dismissToast(id) {
    let nt = toast.find((t) => t.id == id);
    if (nt) burnToast(nt);
}

function clearToast() {
    toast.forEach((t) => { if (toastTimers[t.id]) window.clearTimeout(toastTimers[t.id]); });
    toastTimers = {};
    toast = [];
    m.redraw();
}

// opts.action {label, onclick, testid}: one inline button on the toast (e.g. Undo). Clicking it dismisses the toast,
// then runs onclick. Additive — every existing caller passes no opts and is unchanged.
function addToast(type, msg, timeout, opts) {
    // An unknown type must degrade, not throw: loadToast runs inside every redraw, so one bad
    // type string ('warning') used to take down the whole app render.
    if (!toastConfig[type]) type = (type === 'warning') ? 'warn' : 'info';
    let action = (opts && opts.action && typeof opts.action.onclick === 'function') ? opts.action : null;
    let dup = liveToasts().find((t) => t.type === type && t.message === msg);
    if (dup) {
        dup.count = (dup.count || 1) + 1;
        if (action) dup.action = action;
        if (timeout) dup.expiry = timeout;
        armToastExpiry(dup);
        m.redraw();
        return dup.id;
    }
    let live = liveToasts();
    if (live.length >= TOAST_MAX_VISIBLE) {
        let victim = live.find((t) => t.type !== 'error' && t.expiry >= 0);
        if (victim) burnToast(victim);
    }
    let nt = {
        id: uid(luidStub),
        type,
        message: msg,
        visible: false,
        expiry: timeout || 5000,
        count: 1,
        action: action
    };
    toast.push(nt);
    window.setTimeout(() => {
        nt.visible = true;
        let o = document.querySelector("#toast-box-" + nt.id);
        if (o) {
            o.className = "transition transition-100 toast-box " + toastConfig[nt.type].style;
        }
    }, 10);
    armToastExpiry(nt);
    m.redraw();
    return nt.id;
}

function loadToast() {
    let items = toast.map((t) => {
        let cfg = toastConfig[t.type];
        let closeBtn = m("button", {
            onclick: () => { burnToast(t); },
            type: "button",
            'aria-label': "Dismiss notification",
            class: "ms-auto -mx-1.5 -my-1.5 rounded-lg focus:ring-2 focus:ring-gray-300 p-1.5 hover:bg-gray-100 dark:bg-gray-900 dark:text-gray-200 inline-flex items-center justify-center h-8 w-8"
        },
            m("span", { class: "material-symbols-outlined", 'aria-hidden': 'true' }, "close")
        );
        return m("div", { id: "toast-box-" + t.id, class: "transition transition-" + (t.visible ? "100" : "0") + " toast-box " + cfg.style, role: "status", 'data-toast-type': t.type, 'data-toast-count': String(t.count || 1) }, [
            m("div", { class: cfg.icoStyle + " ico-box" }, [
                m("span", { class: "material-symbols-outlined", 'aria-hidden': 'true' }, cfg.ico)
            ]),
            m("div", { class: "toast-text" }, t.action ? [t.message, m("button", {
                type: "button",
                'data-testid': t.action.testid || 'toast-action',
                class: "ms-2 px-2 py-0.5 text-xs font-medium rounded border border-current hover:opacity-80",
                onclick: () => { let a = t.action; burnToast(t); a.onclick(); }
            }, t.action.label || 'Undo')] : t.message),
            (t.count > 1 ? m("span", { class: "toast-count", title: String(t.count) + " identical notifications" }, "\u00d7" + t.count) : null),
            closeBtn
        ]);
    });
    return (items.length == 0 ? "" : m("div", { class: "toast-container", 'aria-live': "polite", 'aria-atomic': "false" }, [
        items
    ]));
}

// --- WebSocket ---

let webSocket;
let wsReconnectDelay = 1000;
let wsMaxReconnectDelay = 30000;
let wsMaxReconnectAttempts = 10;
let wsReconnectAttempts = 0;
let keepAliveInterval = null;
let wsLastPong = Date.now();
let keepAliveMs = 25000;
let wsStaleThresholdMs = 60000;

function startKeepAlive() {
    stopKeepAlive();
    wsLastPong = Date.now();
    keepAliveInterval = setInterval(function () {
        if (!webSocket || webSocket.readyState !== WebSocket.OPEN) {
            stopKeepAlive();
            return;
        }
        let elapsed = Date.now() - wsLastPong;
        if (elapsed > wsStaleThresholdMs) {
            console.warn("[KeepAlive] WebSocket stale (" + Math.round(elapsed / 1000) + "s since last pong). Forcing reconnect.");
            stopKeepAlive();
            try { webSocket.close(); } catch (e) { /* ignore */ }
            return;
        }
        try {
            webSocket.send(JSON.stringify({ ping: true }));
        } catch (e) {
            console.warn("[KeepAlive] WS ping send failed:", e);
            stopKeepAlive();
        }
    }, keepAliveMs);
}

function stopKeepAlive() {
    if (keepAliveInterval) {
        clearInterval(keepAliveInterval);
        keepAliveInterval = null;
    }
}

function wssClose() {
    if (!webSocket || webSocket.readyState === WebSocket.CLOSED) {
        return;
    }
    webSocket.close();
    webSocket = undefined;
}

function wssConnect() {
    if (webSocket !== undefined && webSocket.readyState !== WebSocket.CLOSED) {
        console.warn("Connection is already open");
        return;
    }
    return new Promise((res, rej) => {
        let wsUrl = applicationPath.replace(/^http[s]*/, "wss") + "/wss";
        // When using Vite proxy with relative paths, construct WS URL from window.location
        if (wsUrl.startsWith("/")) {
            let proto = window.location.protocol === "https:" ? "wss:" : "ws:";
            wsUrl = proto + "//" + window.location.host + wsUrl;
        }
        webSocket = new WebSocket(wsUrl);

        webSocket.onopen = function (event) {
            wsReconnectAttempts = 0;
            wsReconnectDelay = 1000;
            startKeepAlive();
            res(event);
        };

        webSocket.onmessage = function (event) {
            wsLastPong = Date.now();
            if (event.data) {
                let parsed = JSON.parse(event.data);
                if (parsed && parsed.pong) return;
                routeMessage(parsed);
            }
        };

        webSocket.onclose = function (event) {
            console.warn("[WebSocket] Closed (code: " + event.code + ")");
            stopKeepAlive();
            if (wsReconnectAttempts < wsMaxReconnectAttempts) {
                wsReconnectAttempts++;
                console.log("[WebSocket] Reconnecting (attempt " + wsReconnectAttempts + ") in " + wsReconnectDelay + "ms...");
                setTimeout(function () {
                    reconnect(am7client.currentOrganization, page.token, 0);
                }, wsReconnectDelay);
                wsReconnectDelay = Math.min(wsReconnectDelay * 2, wsMaxReconnectDelay);
            } else {
                addToast("error", "Connection lost. Please reload the page.", 0);
            }
        };

        webSocket.onerror = function (event) {
            console.error("[WebSocket] Error", event);
            stopKeepAlive();
        };
    });
}

let maxReconnect = 60;
async function reconnect(sOrg, sTok, iIter) {
    addToast("warn", "Reconnecting ...", 5000);
    let i = 0;
    let iter = (iIter || 0) + 1;
    let org = sOrg || am7client.currentOrganization;
    let tok = sTok || page.token;
    if (!org || !tok) {
        clearToast();
        addToast("error", "Unable to reconnect", 5000);
        forceLogin();
        return;
    }
    try {
        i = await m.request({ method: "GET", url: applicationPath + "/rest/login/time" });
    } catch (e) {
        // server unavailable
    }
    if (iter >= maxReconnect) {
        addToast("error", "Failed to reconnect", 5000);
        forceLogin();
        return;
    }
    if (i > 0) {
        await am7client.loginWithPassword(sOrg, "${jwt}", sTok, function (v) {
            clearToast();
            if (v != null) {
                addToast("success", "Reconnected", 5000);
                page.router.refresh();
            } else {
                addToast("error", "Failed to reconnect", 5000);
                forceLogin();
            }
        });
    } else {
        setTimeout(function () {
            reconnect(sOrg, sTok, iter);
        }, 5000);
    }
}

// Hard session reset: stash the current route so /sig can return there after re-login,
// clear the user/token (so page.authenticated() flips to false), and route to /sig.
// Shared by the websocket-reconnect-failure path and am7client's 401 handler so a lost
// session lands on the login page instead of an authenticated-but-stuck "Loading…".
function forceLogin() {
    try {
        let cur = m.route.get();
        if (cur && cur !== "/sig") {
            sessionStorage.setItem("am7.returnRoute", cur);
        }
    } catch (e) { /* sessionStorage may be unavailable */ }
    page.user = null;
    page.token = null;
    m.route.set("/sig");
}
// Let am7client's 401 handler clear the session (page lives here, not in am7client).
am7client.forceLogin = forceLogin;
// A deployment service switch is off (503 service_disabled): show the server's own sentence. Identical
// toasts collapse into one (addToast de-duplicates by type + message), so a polling caller cannot flood.
am7client.onServiceDisabled = function (info) {
    if (info && info.message) addToast("warn", info.message, 8000);
};
// A 400 or 5xx that get/post/patch/del would otherwise swallow (am7client._handleRequestError): a 400 is the
// REST method's own refusal (warn), a 5xx is a server / Tomcat / proxy failure, often an HTML page with no JSON
// (error). The text is the server's {error} sentence when it sent one (core/requestError.js), never the markup.
am7client.onRequestError = function (info) {
    if (!info || !info.message) return;
    addToast(info.code === 400 ? "warn" : "error", info.message + (info.path ? " (" + info.method + " " + info.path + ")" : ""), 8000);
};

async function wssSend(name, message, recipient, schema) {
    try {
        let recipientId = null;
        if (typeof recipient == "number") recipientId = recipient;
        else if (typeof recipient == "string" && recipient.length) {
            // Ux7 pageClient.js:692 — resolve a user name to its numeric id via
            // GET /rest/model/system.user/null/{name}. (Ux7 passed the AM5 alias "USER"; the AM7 model
            // name is system.user.) PBAC decides who is resolvable: a non-admin resolves only names it
            // may read, so an unresolvable name is reported and the message is NOT sent broadcast.
            let obj = null;
            try {
                // getByName returns the cached record synchronously or the request promise; the callback
                // fires on either path. Resolve on whichever lands first, never hang on a swallowed error.
                obj = await new Promise(function (res) {
                    let r = am7client.getByName("system.user", null, recipient, function (v) { res(v || null); });
                    Promise.resolve(r).then(function (v) { res(v || null); }, function () { res(null); });
                });
            } catch (e) {
                obj = null;
            }
            if (obj && obj.id != null) recipientId = obj.id;
        }
        if (recipient != null && recipient !== "" && recipientId == null) {
            console.warn("Invalid recipientId (" + recipientId + ") for recipient " + recipient);
            return false;
        }
        let msg = {
            data: uwm.base64Encode(message),
            modelType: schema,
            messageId: uid(uidStub),
            name: name,
            recipientId,
            recipientType: (recipientId != null ? "USER" : "UNKNOWN")
        };
        let dat = JSON.stringify({ schema: "message.socketMessage", token: page?.token, message: msg });
        webSocket.send(dat);
    } catch (e) {
        console.error(e);
    }
}

let _wsRedrawTimer = 0;
function _scheduleWsRedraw() {
    if (!_wsRedrawTimer) {
        _wsRedrawTimer = requestAnimationFrame(() => { _wsRedrawTimer = 0; m.redraw(); });
    }
}

function routeMessage(msg) {
    if (msg.token) {
        page.token = msg.token;
    }
    if (msg.chirps) {
        let c1 = msg.chirps[0] || "";
        let handled = true;
        if (c1.match(/(chatStart|chatComplete|chatUpdate|chatError)/)) {
            if (!page.chatStream) return;
            page.chatStream["on" + c1.toLowerCase()](msg.chirps[1], msg.chirps[2], msg.chirps[3]);
        } else if (c1.match(/(audioUpdate|audioSTTUpdate|audioError)/)) {
            if (!page.audioStream) return;
            page.audioStream["on" + c1.toLowerCase()](msg.chirps[1], msg.chirps[2]);
        } else if (c1 === "policyEvent") {
            // Genuine response-policy violation — chirps: [policyEvent, kind, "{requestId,details}"].
            // Pass chirps[2] (the JSON details) as data; chirps[1] is the violation kind. These four
            // event families used to share one handlePolicyEvent call that dropped chirps[2], so
            // memory-extraction/progress events surfaced as spurious "Policy violation detected" toasts.
            import('../chat/LLMConnector.js').then(mod => {
                mod.LLMConnector.handlePolicyEvent({ type: msg.chirps[1], data: msg.chirps[2] });
                _scheduleWsRedraw();
            }).catch(() => {});
            return;
        } else if (c1 === "evalProgress") {
            // Background evaluation / memory-extraction progress — chirps: [evalProgress, phase, detail].
            // NOT a policy violation; routed to its own progress handler (bg indicator + info toasts).
            import('../chat/LLMConnector.js').then(mod => {
                mod.LLMConnector.handleEvalProgress(msg.chirps[1] || "", msg.chirps[2] || "");
                _scheduleWsRedraw();
            }).catch(() => {});
            return;
        } else if (c1 === "autotuneEvent") {
            // Autotune suggestion / compliance note — chirps: [autotuneEvent, type, detail].
            import('../chat/LLMConnector.js').then(mod => {
                mod.LLMConnector.handleAutotuneEvent(msg.chirps[1] || "", msg.chirps[2] || "");
                _scheduleWsRedraw();
            }).catch(() => {});
            return;
        } else if (c1 === "interactionEvent") {
            // Mid-chat interaction/outcome evaluation — chirps: [interactionEvent, "{...}"].
            import('../chat/LLMConnector.js').then(mod => {
                mod.LLMConnector.handleInteractionEvent(msg.chirps[1]);
                _scheduleWsRedraw();
            }).catch(() => {});
            return;
        } else if (c1 === "memoryEvent") {
            // chirps: [memoryEvent, outcome, "{requestId, data: '<reason>|<message>'}"]. Until 2026-12-24 this
            // passed type=c1 and data=chirps[1], dropping the outcome detail entirely.
            import('../chat/LLMConnector.js').then(mod => {
                mod.LLMConnector.handleMemoryEvent({ type: msg.chirps[1] || "", data: msg.chirps[2] || "" });
                _scheduleWsRedraw();
            }).catch(() => {});
            return;
        } else if (c1 === "chainEvent") {
            let eventType = msg.chirps[1];
            let eventData = null;
            try { eventData = JSON.parse(msg.chirps[2]); } catch(e) { eventData = msg.chirps[2]; }
            if (page.chainStream && page.chainStream["on" + eventType]) {
                page.chainStream["on" + eventType](eventData);
            }
        } else if (c1.match(/^game\./)) {
            if (page.gameStream) {
                page.gameStream.routePushMessage(c1, ...msg.chirps.slice(1));
            }
        } else if (c1 === "clearCache") {
            // Server-initiated cache clear — purge local caches only (no server call back)
            let cacheType = msg.chirps[1] || "all";
            console.log("[WebSocket] Server requested cache clear:", cacheType);
            am7client.clearCache(cacheType === "all" ? 0 : cacheType, true);
            // Also clear localStorage cache
            try {
                if (typeof localStorage !== 'undefined') {
                    if (cacheType === "all") {
                        let keysToRemove = [];
                        for (let i = 0; i < localStorage.length; i++) {
                            let key = localStorage.key(i);
                            if (key && key.startsWith("am7_")) keysToRemove.push(key);
                        }
                        keysToRemove.forEach(function(k) { localStorage.removeItem(k); });
                    }
                }
            } catch(e) { /* localStorage not available */ }
        } else if (c1 === "bgActivity") {
            import('../chat/LLMConnector.js').then(mod => {
                mod.LLMConnector.setBgActivity(msg.chirps[1] || null, msg.chirps[2] || null);
            }).catch(() => {});
            return;
        } else if (c1 === "accessRequestUpdate") {
            // Access request status change notification — notify registered listeners
            let eventData = null;
            try { eventData = JSON.parse(msg.chirps[1]); } catch(e) { eventData = msg.chirps[1]; }
            if (page.accessRequestListeners) {
                page.accessRequestListeners.forEach(fn => { try { fn(eventData); } catch(e) {} });
            }
        } else {
            handled = false;
        }
        if (handled) _scheduleWsRedraw();
    }
}

// --- Utility ---

function iconButton(sClass, sIco, sLabel, fHandler) {
    return m("button", { onclick: fHandler, class: sClass }, (sIco ? m("span", { class: "material-symbols-outlined material-icons-24" }, sIco) : ""), (sLabel || ""));
}

function getRawUrl() {
    let url = m.route.get();
    let idx = url.indexOf("?");
    if (idx > -1) url = url.substring(0, idx);
    return url;
}

function contentRouter() {
    let curRout = m.route.get();
    if (curRout != "/sig" && !page.authenticated()) {
        return m.route.set("/sig");
    } else {
        return m(page.components.panel || { view: () => m("div", "Panel not loaded") });
    }
}

function clearPageCache() {
    contextModel = newContextModel();
}

// --- API helpers used by pagination, list, object views ---

function openObject(type, objectId) {
    let q = am7view.viewQuery(am7model.newInstance(type));
    q.field('objectId', objectId);
    return new Promise(function (resolve) {
        am7client.search(q, function (qr) {
            if (qr && qr.results && qr.results.length) {
                resolve(qr.results[0]);
            } else {
                resolve(null);
            }
        });
    });
}

function pageSearch(q) {
    return new Promise(function (resolve) {
        am7client.search(q, function (v) {
            resolve(v);
        });
    });
}

function pageCount(q) {
    return new Promise(function (resolve) {
        am7client.searchCount(q, function (v) {
            resolve(v);
        });
    });
}

/// KI-17 (Gallery/Group export) raw REST helpers, used by imageGallery below. Deliberately NOT imported
/// from workflows/groupExport.js: pageClient.js is a core module that workflows/* import FROM (e.g.
/// `page`/`am7client`), so importing a workflow module here would be circular. Duplicating these three
/// small m.request wrappers mirrors the existing convention in this codebase (pageIndexTree.js's
/// component-level tree/retrieve calls are likewise separate from pageIndex.js's workflow-level
/// build/delete calls) rather than forcing a shared module that doesn't fit either layer cleanly.
function checkGroupExportStatus(type, groupObjectId) {
    return m.request({
        method: 'GET',
        url: am7client.base() + '/groupExport/' + type + '/' + groupObjectId,
        withCredentials: true
    }).catch(function () { return null; });
}

function buildGroupExportRaw(type, groupObjectId) {
    return m.request({
        method: 'POST',
        url: am7client.base() + '/groupExport/' + type + '/' + groupObjectId,
        withCredentials: true
    });
}

function downloadGroupExportRaw(type, groupObjectId) {
    window.open(am7client.base() + '/groupExport/' + type + '/' + groupObjectId + '/download', '_blank');
}

function deleteObject(type, objectId) {
    return new Promise(function (resolve) {
        am7client.delete(type, objectId, function (v) {
            resolve(v);
        });
    });
}

function createObject(obj) {
    let type = obj[am7model.jsonModelKey] || obj.schema;
    return new Promise(function (resolve) {
        am7client.create(type, obj, function (v) {
            resolve(v);
        });
    });
}

function patchObject(obj) {
    let type = obj[am7model.jsonModelKey] || obj.schema;
    return new Promise(function (resolve) {
        am7client.patch(type, obj, function (v) {
            resolve(v);
        });
    });
}

/// Move a group-scoped object into another group (Ux7 pageClient.promiseMoveObject). Groups are moved by
/// reparenting, not here. PATCHes identity + groupId only (model-api.md: never re-send the whole record).
/// Resolves to the patch result (true on success); updates the passed object's groupId/groupPath on success.
async function moveObject(object, group) {
    let type = object && (object[am7model.jsonModelKey] || object.schema);
    if (!type || !group || group.id == null) return false;
    if (/^auth\.group$/i.test(type)) {
        console.warn("Use reparent to move groups");
        return false;
    }
    let modType = am7model.getModel(type);
    if (!modType || !am7model.isGroup(modType)) return false;
    let patch = { groupId: group.id };
    patch[am7model.jsonModelKey] = type;
    if (object.id != null) patch.id = object.id;
    if (object.objectId) patch.objectId = object.objectId;
    let ok = await patchObject(patch);
    if (ok) {
        object.groupId = group.id;
        object.groupPath = group.path;
    }
    return ok;
}

function makePath(type, subType, path) {
    return new Promise(function (resolve) {
        am7client.make(type, subType, path, function (v) {
            resolve(v);
        });
    });
}

function findObject(type, subType, path) {
    let result = am7client.find(type, subType, path);
    // am7client.find returns a raw object on cache hit, Promise on cache miss — normalize
    return (result && typeof result.then === 'function') ? result : Promise.resolve(result);
}

function listObjects(type, parentId, fields, start, count) {
    return am7client.list(type, parentId, fields, start, count);
}

function searchByName(type, parentId, name) {
    return am7client.getByName(type, parentId, name);
}

function openObjectByName(type, parentId, name) {
    return am7client.getByName(type, parentId, name);
}

async function searchFirst(model, groupId, name, objectId) {
    let q = am7view.viewQuery(am7model.newInstance(model));
    if (groupId) {
        q.field("groupId", groupId);
    }
    if (name) {
        q.field("name", name);
    }
    if (objectId) {
        q.field("objectId", objectId);
    }
    let qr = await pageSearch(q);
    if (qr && qr.results && qr.results.length) {
        return qr.results[0];
    }
    return undefined;
}

function listByType(type, objectId, bParent) {
    let modType = am7model.getModel(type);
    if (!modType) {
        console.warn('listByType: unknown type ' + type);
        m.route.set('/main');
        return;
    }
    if (objectId) {
        // Direct navigation to a specific container (Ux7 pattern)
        let viewPath = '/' + (bParent ? 'p' : '') + 'list/' + type + '/' + objectId;
        m.route.set(viewPath);
    } else if (modType.group) {
        // Group-based types need a container; use the org root
        let orgPath = am7client.currentOrganization;
        if (orgPath) {
            makePath(type, 'data', orgPath).then(function (grp) {
                if (grp) m.route.set('/list/' + type + '/' + grp.objectId);
                else m.route.set('/main');
            });
        } else {
            m.route.set('/main');
        }
    } else {
        m.route.set('/list/' + type);
    }
}

// --- Favorites ---

function navigateToPath(type, modType, path) {
    if (am7model.isGroup(modType)) {
        return findObject('auth.group', 'UNKNOWN', path).then(function (v) {
            return v ? v.objectId : null;
        });
    }
    return Promise.resolve(null);
}

// Resolve a user-typed path fragment (absolute, ~-relative, ./ or ../ relative, or a bare
// child name) against the current container into an absolute path. Ported from Ux7
// (client/pageClient.js normalizePath) — list.js:doFilter() calls page.normalizePath and
// threw "normalizePath is not a function" without it. `grp` is the current container record.
function normalizePath(path, grp) {
    let opath;
    let cnt = grp || (page.user ? page.user.homeDirectory : null);
    if (cnt && cnt.path) {
        if (path.startsWith('./')) {
            opath = cnt.path + path.substring(1);
        } else if (path.startsWith('../')) {
            let p = cnt.path.split('/');
            p.pop();
            opath = p.join('/') + path.substring(2);
        } else if (path.startsWith('/') || path.startsWith('~')) {
            opath = path;
        } else {
            opath = cnt.path + '/' + path;
        }
    } else if (path.startsWith('/') || path.startsWith('~')) {
        // No container path available (e.g. container fetched without the virtual path field):
        // an absolute/home-relative path is still resolvable on its own.
        opath = path;
    }
    return opath;
}

async function systemLibrary(model) {
    let libPath = am7model.system && am7model.system.library && am7model.system.library[model];
    if (!libPath) return null;
    return await findObject('auth.group', 'data', libPath);
}

let favGroup = null;
/// Bumped whenever contextModel.favorites changes. Memoized renderers (decorator.js TabularMemo)
/// include it in their memo key — without it, toggling a row's heart updated the state but the
/// memoized table skipped the redraw, so the icon never changed until the view was refreshed.
let favRev = 0;

async function favorites() {
    if (!page.user) return null;
    if (favGroup) return favGroup;
    let origin = page.user.homeDirectory;
    let grp = await searchByName('auth.group', origin.objectId, 'Favorites');
    if (!grp) {
        grp = am7model.newPrimitive('auth.group');
        grp.type = 'bucket';
        grp.parentId = origin.id;
        grp.name = 'Favorites';
        grp.organizationId = page.user.organizationId;
        await createObject(grp);
        am7client.clearCache('auth.group', true);
        grp = await searchByName('auth.group', origin.objectId, 'Favorites');
    }
    favGroup = grp;
    return grp;
}

function isFavorite(obj) {
    let type = obj[am7model.jsonModelKey];
    return (contextModel.favorites[type] !== undefined &&
        contextModel.favorites[type].filter(function (o) { return o.objectId === obj.objectId; }).length > 0);
}

async function toggleFavorite(obj) {
    let set = !isFavorite(obj);
    let fav = await favorites();
    if (!fav) {
        addToast('warn', 'Favorites group not available');
        return false;
    }
    let type = obj[am7model.jsonModelKey];

    /// Optimistic UI update: mutate contextModel.favorites[type] immediately
    /// so the heart icon flips on the next redraw, without waiting for the
    /// server round-trip + members re-fetch. The reconcile step below either
    /// confirms the update or rolls it back if the server-side member call
    /// fails.
    if (!Array.isArray(contextModel.favorites[type])) {
        contextModel.favorites[type] = [];
    }
    let optimisticEntry = { objectId: obj.objectId };
    if (set) {
        contextModel.favorites[type].push(optimisticEntry);
    } else {
        contextModel.favorites[type] = contextModel.favorites[type]
            .filter(function (o) { return o.objectId !== obj.objectId; });
    }
    favRev++;
    m.redraw();

    let b = await new Promise(function (resolve) {
        am7client.member(fav[am7model.jsonModelKey], fav.objectId, null, type, obj.objectId, set, function (r) {
            resolve(r);
        });
    });
    if (!b) {
        addToast('warn', 'Failed to ' + (set ? 'add' : 'remove') + ' favorite');
        /// Server rejected the change — undo the optimistic update so the
        /// UI matches reality.
        if (set) {
            contextModel.favorites[type] = contextModel.favorites[type]
                .filter(function (o) { return o.objectId !== obj.objectId; });
        } else {
            contextModel.favorites[type].push({ objectId: obj.objectId });
        }
        favRev++;
        m.redraw();
        return false;
    }

    /// Reconcile in the background — refetch the authoritative list so the
    /// optimistic entry is replaced with the real server record (which may
    /// carry additional fields). Failure here doesn't undo the visible
    /// state because the participation succeeded.
    contextModel.favorites[type] = undefined;
    await am7client.clearCache();
    await checkFavorites(type);
    return true;
}

async function checkFavorites(itype) {
    let type = itype || m.route.param('type');
    if (!type || contextModel.favorites[type] !== undefined) return;
    contextModel.favorites[type] = [];
    let fav = await favorites();
    if (!fav) return;
    await new Promise(function (resolve) {
        am7client.members(fav[am7model.jsonModelKey], fav.objectId, type, 0, 100, function (v) {
            contextModel.favorites[type] = v || [];
            favRev++;
            m.redraw();
            resolve();
        });
    });
}

// --- Page Object ---

const page = {
    toast: addToast,
    toasts: () => toast,
    loadToast,
    clearToast,
    dismissToast,
    clearCache: clearPageCache,
    components: {
        dialog: {
            open: (...a) => Dialog.open(...a),
            close: (...a) => Dialog.close(...a),
            closeAll: (...a) => Dialog.closeAll(...a),
            confirm: (...a) => Dialog.confirm(...a),
            loadDialogs: (...a) => Dialog.loadDialogs(...a)
        },
        picker: null,
        dnd: null,
        formFieldRenderers: null,
        tableEntry: null,
        tableListEditor: null,
        membership: null,
        pdf: null
    },
    user: null,
    application: undefined,
    navigable: undefined,
    contentRouter: contentRouter,
    authenticated: () => (page.user != null),
    getRawUrl: getRawUrl,
    iconButton: iconButton,
    context: function () { return contextModel; },
    clearContextObject: clearContextObject,
    openObject: openObject,
    findObject: findObject,
    listObjects: listObjects,
    searchByName: searchByName,
    openObjectByName: openObjectByName,
    searchFirst: searchFirst,
    search: pageSearch,
    count: pageCount,
    deleteObject: deleteObject,
    createObject: createObject,
    patchObject: patchObject,
    moveObject: moveObject,
    makePath: makePath,
    listByType: listByType,
    navigateToPath: navigateToPath,
    normalizePath: normalizePath,
    systemLibrary: systemLibrary,
    favorites: favorites,
    isFavorite: isFavorite,
    toggleFavorite: toggleFavorite,
    checkFavorites: checkFavorites,
    favoritesRevision: function () { return favRev; },
    logout: async function () {
        clearPageCache();
        await uwm.logout();
        m.route.set("/sig");
    },
    wss: {
        connect: wssConnect,
        close: wssClose,
        send: wssSend
    },
    reconnect,
    forceLogin: forceLogin,
    uid: function () { return uid(uidStub); },
    luid: function () { return uid(luidStub); },
    views: {},
    chatStream: undefined,
    chainStream: undefined,
    audioStream: undefined,
    gameStream: undefined,
    accessRequestListeners: [],
    onAccessRequestUpdate: function (fn) { page.accessRequestListeners.push(fn); return fn; },
    offAccessRequestUpdate: function (fn) { page.accessRequestListeners = page.accessRequestListeners.filter(f => f !== fn); },
    token: undefined,
    router: null,
    testMode: (typeof window !== 'undefined' && new URLSearchParams(window.location.search).get("testMode") === "true"),
    productionMode: (typeof window !== 'undefined' && new URLSearchParams(window.location.search).get("productionMode") === "true"),
    /// The single definition of "dev build" (design §4a D4). asideMenu.js used to test page.devMode
    /// when nothing defined it, so every devOnly aside item was permanently hidden; topMenu.js used
    /// productionMode (only true via ?productionMode=true) as a proxy for "not dev", so testHarness
    /// shipped visible. import.meta.env.DEV is the build-time truth under both Vite and Vitest.
    /// productionMode is retained — it is a separate URL-driven override with other callers — but it
    /// is no longer used as a stand-in for "not dev".
    devMode: (typeof import.meta !== 'undefined' && import.meta.env ? !!import.meta.env.DEV : false),
    formDef: am7model,
    imageGallery: async function(images, charInst, options) {
        let prefetchImages = images || [];
        let opts = options || {};
        let galleryImages = [];
        let galleryGroupId = opts.directGroupId || null;
        let totalCount = 0;
        let pageSize = 40;
        let currentPage = 0;
        let loading = false;
        let allLoaded = false;

        if (!galleryGroupId && charInst && charInst.entity) {
            let entity = charInst.entity;
            let profile = entity.profile;
            let portrait = profile ? profile.portrait : null;
            let profileOid = profile ? profile.objectId : null;
            if (profileOid && (!portrait || !portrait.groupId)) {
                let pq = am7view.viewQuery('identity.profile');
                pq.field('objectId', profileOid);
                pq.entity.request.push('portrait');
                let pqr = await pageSearch(pq);
                if (pqr && pqr.results && pqr.results.length) {
                    portrait = pqr.results[0].portrait;
                    if (entity.profile) entity.profile.portrait = portrait;
                }
            }
            galleryGroupId = portrait ? portrait.groupId : null;
            if (!galleryGroupId) {
                try {
                    let galleryDir = await makePath("auth.group", "DATA", "~/Gallery");
                    if (galleryDir) galleryGroupId = galleryDir.id;
                } catch(e) { /* ignore */ }
            }
        }

        // KI-17: resolve the group's objectId (the export REST contract is objectId-keyed, not
        // numeric id) and check whether an export already exists, so the dialog's action bar can offer
        // Export always and Download only once one has actually been built.
        let galleryGroupObjectId = null;
        let exportStatus = null;
        let exporting = false;
        if (galleryGroupId) {
            let gq = am7client.newQuery('auth.group');
            gq.field('id', galleryGroupId);
            gq.entity.request = ['id', 'objectId', 'name'];
            let gqr = await pageSearch(gq);
            if (gqr && gqr.results && gqr.results.length) {
                galleryGroupObjectId = gqr.results[0].objectId;
                exportStatus = await checkGroupExportStatus('data.data', galleryGroupObjectId);
            }
        }

        // Count total items first
        if (galleryGroupId) {
            let cq = am7client.newQuery('data.data');
            cq.field('groupId', galleryGroupId);
            cq.range(0, 0);
            cq.cache(false);
            let cnt = await pageCount(cq);
            totalCount = cnt || 0;
        }

        // Load a page of gallery images
        async function loadPage() {
            if (loading || allLoaded || !galleryGroupId) return;
            loading = true;
            let start = currentPage * pageSize;
            let q = am7client.newQuery('data.data');
            q.field('groupId', galleryGroupId);
            q.range(start, pageSize);
            q.sort('modifiedDate');
            q.order('descending');
            q.cache(false);
            let qr = await pageSearch(q);
            loading = false;
            if (qr && qr.results && qr.results.length) {
                let filtered = qr.results.filter(function(r) { return r.contentType && r.contentType.match(/^image\//i); });
                galleryImages = galleryImages.concat(filtered);
                currentPage++;
                if (qr.results.length < pageSize) allLoaded = true;
            } else {
                allLoaded = true;
            }
            m.redraw();
        }

        // Prepend any pre-fetched images not already in the gallery
        function mergePrefetch() {
            if (!prefetchImages.length) return;
            let existingIds = new Set(galleryImages.map(function(r) { return r.id; }));
            let newImgs = prefetchImages.filter(function(img) { return !existingIds.has(img.id); });
            if (newImgs.length) galleryImages = newImgs.concat(galleryImages);
        }

        // Load first page
        await loadPage();
        mergePrefetch();

        let idx = 0;
        let fullView = false;
        let tagsCache = {};
        let detailCache = {};

        function loadDetails(img) {
            if (!img || !img.objectId || detailCache[img.objectId]) return;
            detailCache[img.objectId] = { loading: true };
            let q = am7client.newQuery('data.data');
            q.field('objectId', img.objectId);
            q.entity.request = ['id', 'objectId', 'attributes', 'description', 'tags'];
            q.cache(false);
            am7client.search(q).then(function(qr) {
                if (qr && qr.results && qr.results.length) {
                    let full = qr.results[0];
                    img.attributes = full.attributes;
                    img.description = full.description;
                    if (Array.isArray(full.tags) && full.tags.length) {
                        tagsCache[img.objectId] = full.tags;
                    }
                }
                detailCache[img.objectId] = { loaded: true };
            }).catch(function() { detailCache[img.objectId] = { loaded: true }; });
        }

        function getImageAttrs(img) {
            if (!img) return [];
            let attrs = [];
            if (img.attributes && img.attributes.length) {
                img.attributes.forEach(function(a) {
                    if (a.name && a.values && a.values.length) attrs.push({ name: a.name, value: a.values[0] });
                });
            }
            return attrs;
        }

        ivCSS();

        function renderGallery() {
            let hasMore = !allLoaded;
            if (fullView) {
                return m(FullCanvasViewer, {
                    images: galleryImages,
                    index: idx,
                    onClose: function() { fullView = false; },
                    onIndexChange: function(i) { idx = i; },
                    onLoadMore: hasMore ? loadPage : null,
                    onDelete: function(img) {
                        Dialog.confirm('Delete ' + img.name + '?', async function() {
                            await deleteObject('data.data', img.objectId);
                            galleryImages.splice(idx, 1);
                            if (idx >= galleryImages.length) idx = Math.max(0, galleryImages.length - 1);
                            m.redraw();
                        });
                    }
                });
            }
            return m(GridPreview, {
                images: galleryImages,
                index: idx,
                onIndexChange: function(i) { idx = i; },
                onFullView: function() { fullView = true; },
                onLoadMore: hasMore ? loadPage : null,
                loading: loading,
                hasMore: hasMore,
                charInst: charInst,
                detailLoader: loadDetails,
                tagsFor: function(img) { return tagsCache[img.objectId] || []; },
                attrsFor: getImageAttrs,
                onSetProfile: function(img) {
                    let profile = charInst && charInst.entity ? charInst.entity.profile : null;
                    if (!profile) { addToast('error', 'No profile'); return; }
                    patchObject({ schema: 'identity.profile', id: profile.id, portrait: { id: img.id } }).then(function() {
                        addToast('success', 'Portrait set');
                        am7client.clearCache('identity.profile');
                    });
                },
                onAutoTag: function(img) {
                    addToast('info', 'Auto-tagging...');
                    am7client.applyImageTags(img.objectId, function() {
                        delete tagsCache[img.objectId];
                        addToast('success', 'Tags applied');
                        m.redraw();
                    });
                },
                onDelete: function(img) {
                    Dialog.confirm('Delete ' + img.name + '?', async function() {
                        await deleteObject('data.data', img.objectId);
                        galleryImages.splice(idx, 1);
                        if (idx >= galleryImages.length) idx = Math.max(0, galleryImages.length - 1);
                        m.redraw();
                    });
                }
            });
        }

        // KI-17: Export/Download for the gallery's backing group — this dialog is exactly the kind of
        // "gallery view outside a standard list view" (e.g. the character portrait gallery) the export
        // affordance needs to reach, not just views/list.js's grid mode.
        async function doExport() {
            if (!galleryGroupObjectId || exporting) return;
            exporting = true;
            m.redraw();
            addToast('info', 'Exporting gallery...');
            try {
                let container = await buildGroupExportRaw('data.data', galleryGroupObjectId);
                if (container && container.objectId) {
                    exportStatus = container;
                    addToast('success', 'Export complete — ' + (container.itemCount || 0) + ' item(s)');
                } else {
                    addToast('error', 'Export failed — no exportable content found');
                }
            } catch (e) {
                addToast('error', 'Export failed: ' + (e.message || e));
            }
            exporting = false;
            m.redraw();
        }

        /// Custom actions (e.g. SceneGenerator's "Generate" button) prepend
        /// the Close button so they're more prominent. Each entry follows the
        /// standard Dialog action shape: { label, icon, onclick, primary }.
        /// Built as a function (Dialog supports actions: {view: fn} the same way it does content)
        /// rather than a static array, so exportStatus/exporting changes after Export is clicked
        /// (e.g. the Download button appearing) are reflected without closing/reopening the dialog.
        function buildDialogActions() {
            let actions = [];
            if (opts.extraActions && opts.extraActions.length) {
                actions = actions.concat(opts.extraActions);
            }
            if (galleryGroupObjectId) {
                actions.push({
                    label: exporting ? 'Exporting…' : (exportStatus ? 'Re-export' : 'Export'),
                    icon: 'archive',
                    onclick: doExport
                });
                if (exportStatus && exportStatus.objectId) {
                    actions.push({
                        label: 'Download',
                        icon: 'download',
                        onclick: function() { downloadGroupExportRaw('data.data', galleryGroupObjectId); }
                    });
                }
            }
            actions.push({ label: 'Close', icon: 'close', onclick: function() { Dialog.close(); } });
            return actions;
        }

        let title = opts.title || ('Gallery (' + totalCount + ' images)');

        Dialog.open({
            title: title,
            size: 'xl',
            content: { view: renderGallery },
            closable: true,
            actions: { view: buildDialogActions }
        });

        /// Return diagnostics so callers can react to empty state, e.g.
        /// SceneGenerator auto-opening the generate dialog when no scenes
        /// have ever been generated for this chat.
        return { totalCount: totalCount, groupId: galleryGroupId };
    },
    imageView: function(imageObj) {
        if (!imageObj) return;
        let org = am7client.dotPath(am7client.currentOrganization);
        /// `src`: an already-resolved full-size URL (PictureBook/ChapBook thumbnails, components/imageViewLink.js).
        let fullUrl = imageObj.src || (applicationPath + "/media/" + org + "/data.data" + (imageObj.groupPath || "") + "/" + (imageObj.name || ""));
        Dialog.open({
            title: imageObj.name || 'Image',
            size: 'lg',
            content: m('div', { class: 'flex flex-col items-center' }, [
                m('img', { src: fullUrl, class: 'max-w-full max-h-[70vh] rounded shadow', style: 'object-fit:contain' })
            ]),
            closable: true,
            actions: [{ label: 'Close', icon: 'close', onclick: function() { Dialog.close(); } }]
        });
    }
};

export { page, routeMessage };
export default page;
