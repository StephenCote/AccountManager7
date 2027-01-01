/**
 * Object Picker — reuses the full list view inside a modal dialog (ESM)
 * Provides navigation, pagination, grid modes, search, breadcrumbs, thumbnails.
 * Starts at user's own group path (e.g., ~/Colors), with toggle to shared library.
 */
import m from 'mithril';
import { page } from '../core/pageClient.js';
import { am7model } from '../core/model.js';
import { am7view } from '../core/view.js';
import { am7client } from '../core/am7client.js';
import { newListControl } from '../views/list.js';

// ── Picker state ───────────────────────────────────────────────────

let pickerState = {
    enabled: false,
    title: null,
    handler: null
};

// Issue 1: document-level Escape handler — registered when the picker opens, removed when it closes.
let _escHandler = null;

let pickerListControl = newListControl();

// ── Container resolution ────────────────────────────────────────────

/**
 * Resolve user path for a type (e.g., data.color → ~/Colors → /home/user/Colors).
 * Uses makePath (find-or-create) — matches Ux7's am7client.make pattern.
 * Returns objectId or null.
 */
async function resolveUserContainer(type) {
    let userPath = am7view.pathForType(type);
    if (!userPath) return null;
    try {
        let grp = await page.makePath("auth.group", "DATA", userPath);
        return grp ? (grp.objectId || grp.id) : null;
    } catch(e) {
        console.warn("[Picker] resolveUserContainer failed for", type, e);
        return null;
    }
}

/**
 * Resolve the shared library path for a type (e.g., data.color → /Library/Colors).
 * Returns objectId or null.
 */
async function resolveLibraryContainer(type) {
    let libraryPath = am7model.system && am7model.system.library && am7model.system.library[type];
    if (!libraryPath) return null;
    try {
        let grp = await page.findObject("auth.group", "DATA", libraryPath);
        return grp ? (grp.objectId || grp.id) : null;
    } catch(e) {
        console.warn("[Picker] resolveLibraryContainer failed for", type, e);
        return null;
    }
}

/**
 * Resolve the user's home directory (~/  root) — the parent of type-specific folders.
 * pathForType('auth.group') has no sub-group → expands to the user's home directory path.
 * Returns objectId or null.
 */
async function resolveHomeContainer() {
    let homePath = am7view.pathForType('auth.group');
    if (!homePath) return null;
    try {
        let grp = await page.findObject('auth.group', 'DATA', homePath);
        return grp ? (grp.objectId || grp.id) : null;
    } catch(e) {
        console.warn('[Picker] resolveHomeContainer failed', e);
        return null;
    }
}

/**
 * Resolve the user's Favorites bucket.
 * Returns objectId or null.
 */
async function resolveFavoritesContainer() {
    let fav = await page.favorites();
    return fav ? fav.objectId : null;
}

async function resolveContainer(type) {
    let model = am7model.getModel(type);
    if (!model) {
        console.warn("[Picker] Unknown type:", type);
        return null;
    }

    // For auth types (role, permission), use user context
    if (type === "auth.role" || type === "auth.permission") {
        return new Promise(function(resolve) {
            am7client.user(type, "user", function(v) {
                if (v && v.length > 0) {
                    resolve(v[0].objectId || null);
                } else {
                    resolve(null);
                }
            });
        });
    }

    let hasGroupId = am7model.hasField(type, "groupId");
    if (hasGroupId || am7model.isGroup(model) || am7model.isParent(model)) {
        // Try user path first (e.g., ~/Colors), then fall back to library
        let userId = await resolveUserContainer(type);
        if (userId) return userId;

        let libId = await resolveLibraryContainer(type);
        if (libId) return libId;

        // Last resort: org root
        if (am7client.currentOrganization) {
            let grp = await page.findObject("auth.group", "DATA", am7client.currentOrganization);
            return grp ? grp.objectId : null;
        }
        return null;
    }

    // system.user — no container needed
    if (type === "system.user") {
        return "__user__";
    }

    console.warn("[Picker] Unhandled type for container resolution:", type);
    return null;
}

// ── World-group picker resolution (KI-35) ───────────────────────────
//
// Two pickers must default their LANDING container to the parent record's WORLD-relative group
// rather than the acting user's ~/type path:
//   olio.store  → apparel   (Store.apparel)
//   olio.apparel→ wearables (Apparel.wearable)
// A wearable/apparel added from the user's own group is owned there, so the Olio principal that
// runs narrate/reimage cannot toggle its `inuse` bit (KI-35) — it stays stuck on/off. Landing the
// picker on the parent's world group means records added/created there already sit where the Olio
// principal holds grants. Only the DEFAULT landing container changes: the user / home / library /
// favorites toggle sources are still resolved (below), so navigation to them is preserved.
const WORLD_GROUP_PICKERS = {
    'olio.store': ['apparel'],
    'olio.apparel': ['wearables']
};

/**
 * True when (parentModel, fieldName) identifies one of the two world-group pickers.
 */
function isWorldGroupPicker(parentModel, fieldName) {
    if (!parentModel || !fieldName) return false;
    let fields = WORLD_GROUP_PICKERS[parentModel];
    return !!fields && fields.indexOf(fieldName) !== -1;
}

/**
 * Resolve the objectId of the world-relative group the picker should land on.
 *
 * The parent (olio.store / olio.apparel) lives in a per-world subgroup, e.g.
 * `/Olio/Universes/Books/Worlds/<slug>/Apparel`. The picker's target records live in a SIBLING
 * world subgroup named for the field: Store.apparel → `.../<slug>/Apparel`, Apparel.wearable →
 * `.../<slug>/Wearables`. We derive that path from the parent's groupPath (world root + field
 * subgroup) and resolve the group's objectId via the path/find endpoint.
 *
 * IMPORTANT: resolve via `page.findObject` (GET /rest/path/find), NOT `page.search`
 * (POST /rest/model/search). These world groups are owned by the Olio principal, and a
 * model/search on `auth.group` by a non-owning user returns an EMPTY result (HTTP 200, empty body)
 * — measured live against the shared test user for id, groupPath and name conditions alike. The
 * previous implementation used that search and so ALWAYS resolved null, silently dropping the
 * default back to the user path (the reported bug). The path/find endpoint is authorized for the
 * acting user even when the group is owned by the Olio principal (measured: 200 with the group).
 *
 * Returns the group objectId, or null when this isn't a world-group picker / the parent isn't in a
 * world / groupPath is absent / the lookup fails — in which case the caller falls back to the
 * normal user-path landing (unchanged behavior for every non-world parent).
 */
async function resolveWorldContainer(parentModel, fieldName, parentEntity) {
    if (!isWorldGroupPicker(parentModel, fieldName)) return null;
    return resolveWorldSiblingGroup(fieldName, parentEntity);
}

/**
 * The parent's world-relative sibling group for `fieldName` (…/Worlds/<slug>/<FieldName>), for ANY
 * parent/field — no WORLD_GROUP_PICKERS gate. A world's groups are named for its own group fields
 * (worldModel.json: qualities → Qualities, wearables → Wearables, colors → Colors, …), and member
 * list fields use the same names (Wearable.qualities from qualityExt). Returns null when the parent
 * is not under a world or that sibling group does not exist, so the caller falls back to the user
 * path. Find-only (GET /rest/path/find) — never creates a world group.
 */
async function resolveWorldSiblingGroup(fieldName, parentEntity) {
    if (!fieldName || !parentEntity) return null;
    let groupPath = parentEntity.groupPath;
    if (!groupPath) return null;
    // Only applies when the parent actually lives under a world (…/Worlds/<slug>/…). Anywhere else
    // (a user's own ~/type group) → null, so the caller keeps the normal user-path landing.
    let wm = /^(.*\/Worlds\/[^/]+)(?:\/|$)/.exec(groupPath);
    if (!wm) return null;
    let worldRoot = wm[1];
    // World subgroups are named for the field (apparel → "Apparel", wearables → "Wearables").
    let subGroup = fieldName.charAt(0).toUpperCase() + fieldName.slice(1);
    let targetPath = worldRoot + '/' + subGroup;
    try {
        let grp = await page.findObject('auth.group', 'DATA', targetPath);
        if (grp && grp.objectId) return grp.objectId;
    } catch(e) {
        console.warn('[Picker] resolveWorldSiblingGroup failed for', fieldName, e);
    }
    return null;
}

/**
 * Resolve the group a NEW record created from a parent's foreign list should be created in.
 *
 * Used by the foreign-list "Create new" action (views/object.js renderMemberListField): creating a
 * wearable from an apparel that lives in a book world must land in that world's Wearables group, not
 * the acting user's ~/Wearables — the same container rule the picker's landing uses (KI-35), applied to
 * creation. Unlike the picker landing this is NOT limited to WORLD_GROUP_PICKERS: any parent under a
 * world uses its sibling group (a Quality created from a world Wearable lands in <world>/Qualities —
 * reported 2026-12-02, it was going to ~/Qualities). For a non-world parent, or a field with no such
 * world group, it falls back to the type's default user path (~/Qualities etc.), which is where
 * /new/:type would have put it.
 *
 * Only called from an explicit user "Create new" click, never a read path: the user-path fallback uses
 * makePath (find-or-create) exactly as the picker's own user-container resolution does.
 *
 * Returns { objectId, source: 'world' | 'user' } or null when nothing resolves.
 */
async function resolveParentContainer(parentModel, fieldName, parentEntity, type) {
    let worldId = await resolveWorldSiblingGroup(fieldName, parentEntity);
    if (worldId) return { objectId: worldId, source: 'world' };
    let userId = await resolveUserContainer(type);
    if (userId) return { objectId: userId, source: 'user' };
    return null;
}

// ── Public API ───────────────────────────────────────────────────────

const ObjectPicker = {
    /**
     * Open the picker for a given type.
     * Starts at user's own path (~/group) with toggle to shared library.
     */
    open: async function(opts) {
        // Normalize the requested type at this single chokepoint: callers may hand us a participant ENUM
        // (USER/ACCOUNT/PERSON, e.g. from a role/group member field) rather than a model name. Map it to the
        // real model (user→system.user, account→identity.account, person→identity.person) so container
        // resolution AND the embedded list/pagination use a known type — otherwise getModel(type) is null,
        // the list crashes (am7model.inherits(null)) and the server NPEs on ModelSchema.getFields().
        // typeToModel passes through values that are already model names.
        if (opts && opts.type) {
            let mapped = am7view.typeToModel(opts.type);
            if (mapped && am7model.getModel(mapped)) opts.type = mapped;
        }
        pickerState.handler = opts.onSelect || null;
        pickerState.title = opts.title || "Select";
        pickerState.multiSelect = opts.multiSelect || false;

        // Some types are NOT group/parent-contained (e.g. system.user, identity.account, identity.person —
        // org-scoped). For those, do NOT resolve or require a container: list org-scoped. Only group/parent/
        // groupId-bearing types (and auth.role/permission) use a container. Resolving a bogus container for a
        // user 404s loading it as a system.user.
        // Containerized = the model is a directory (has groupId / data.directory) or a parent-hierarchy type.
        // (auth.role/permission inherit common.parent → isParent; identity.account/person inherit data.directory
        // → isGroup; system.user is neither → org-scoped, no container.) Pure model-function checks, no type strings.
        let pmodel = am7model.getModel(opts.type);
        let usesContainer = !!pmodel && (
            am7model.hasField(opts.type, "groupId") || am7model.isGroup(pmodel) || am7model.isParent(pmodel)
        );

        // Resolve containers: user path, library, favorites, home root
        let userContainerId = opts.userContainerId || null;
        let libraryContainerId = opts.libraryContainerId || null;
        let favoritesContainerId = opts.favoritesContainerId || null;
        let homeContainerId = opts.homeContainerId || null;
        let containerId = opts.containerId || null;
        // KI-35: for the two world-group pickers, land on the parent record's world-relative group.
        let worldContainerId = null;

        if (!containerId && usesContainer) {
            // World-group default (Store.apparel / Apparel.wearable) — resolved from the parent
            // record's groupPath via path/find. Null for every other picker, which then land on the user path.
            if (opts.parentModel && opts.parentField) {
                worldContainerId = await resolveWorldContainer(opts.parentModel, opts.parentField, opts.parentEntity);
            }
            // Resolve model default path (~/Colors), library (/Library/Colors), favorites, home root
            if (!userContainerId) userContainerId = await resolveUserContainer(opts.type);
            if (!libraryContainerId) {
                // Use explicit library path from field definition if provided
                if (opts.libraryPath) {
                    let grp = await page.findObject("auth.group", "data", opts.libraryPath);
                    if (grp) libraryContainerId = grp.objectId;
                }
                if (!libraryContainerId) libraryContainerId = await resolveLibraryContainer(opts.type);
            }
            if (!favoritesContainerId) favoritesContainerId = await resolveFavoritesContainer();
            if (!homeContainerId) homeContainerId = await resolveHomeContainer();

            // Start at the world group (world-group pickers only); otherwise the user's own path;
            // fall back to library; fall back to generic resolve.
            containerId = worldContainerId || userContainerId || libraryContainerId || await resolveContainer(opts.type);
        }

        if (!containerId && usesContainer) {
            page.toast("warn", "Could not resolve container for " + opts.type);
            return;
        }

        pickerListControl.openForPicker({
            type: opts.type,
            containerId: containerId,
            userContainerId: userContainerId,
            homeContainerId: homeContainerId,
            libraryContainerId: libraryContainerId,
            favoritesContainerId: favoritesContainerId,
            onSelect: function(items) {
                let handler = pickerState.handler;
                let multiSel = pickerState.multiSelect;
                ObjectPicker.close();
                if (handler && items) {
                    if (multiSel) {
                        let arr = Array.isArray(items) ? items : [items];
                        if (arr.length) handler(arr);
                    } else {
                        // single-select: unwrap array to first item
                        let item = Array.isArray(items) ? items[0] : items;
                        if (item) handler(item);
                    }
                }
            }
        });

        // Issue 1: register Escape key handler so pressing Escape closes the picker overlay.
        if (!_escHandler) {
            _escHandler = function(e) {
                if (e.key === 'Escape' || e.keyCode === 27) {
                    if (pickerState.enabled) {
                        e.stopPropagation();
                        ObjectPicker.close();
                    }
                }
            };
            document.addEventListener('keydown', _escHandler, true);
        }

        pickerState.enabled = true;
        m.redraw();
    },

    /**
     * Open picker for a library type using the chat library directory endpoint.
     */
    openLibrary: async function(opts) {
        let typeMap = {
            chatConfig: "olio.llm.chatConfig",
            promptConfig: "olio.llm.promptConfig",
            promptTemplate: "olio.llm.promptTemplate",
            workflow: "olio.llm.workflow"
        };
        // Backend library dir endpoint uses different names than frontend
        let dirTypeMap = {
            chatConfig: "chat",
            promptConfig: "prompt",
            promptTemplate: "promptTemplate",
            workflow: "workflow"
        };
        let modelType = typeMap[opts.libraryType];
        if (!modelType) {
            page.toast("warn", "Unknown library type: " + opts.libraryType);
            return;
        }

        let dirMod;
        try {
            dirMod = await import('../chat/LLMConnector.js');
        } catch(e) {
            page.toast("error", "Chat module not available");
            return;
        }
        let dirType = dirTypeMap[opts.libraryType] || opts.libraryType;

        // Ensure prompt templates are populated (idempotent — skips existing)
        if (dirType === 'prompt' || dirType === 'promptTemplate') {
            try { await dirMod.LLMConnector.initPromptLibrary(); } catch (e) { /* non-fatal */ }
        }

        let dir = await dirMod.LLMConnector.getLibraryGroup(dirType);
        if (!dir || !dir.objectId) {
            page.toast("warn", "Library directory not found for " + opts.libraryType);
            return;
        }

        // Resolve user container (model default group path ~/Chat) — matches Ux7 preparePicker
        let userContId = null;
        try { userContId = await resolveUserContainer(modelType); } catch(e) { /* ignore */ }
        let favId = null;
        try { let fav = await page.favorites(); if (fav) favId = fav.objectId; } catch(e) { /* ignore */ }

        // Start at model default group path (~/Chat), fall back to library dir
        let startId = userContId || dir.objectId;

        await ObjectPicker.open({
            type: modelType,
            title: opts.title || "Select " + opts.libraryType,
            containerId: startId,
            userContainerId: userContId,
            libraryContainerId: dir.objectId,
            favoritesContainerId: favId,
            onSelect: opts.onSelect
        });
    },

    close: function() {
        // Issue 1: remove the Escape key handler when closing the picker.
        if (_escHandler) {
            document.removeEventListener('keydown', _escHandler, true);
            _escHandler = null;
        }
        pickerState.enabled = false;
        pickerState.handler = null;
        pickerState.title = null;
        pickerListControl.closePickerMode();
        m.redraw();
    },

    isOpen: function() {
        return pickerState.enabled;
    },

    select: function(item) {
        let handler = pickerState.handler;
        ObjectPicker.close();
        if (handler && item) handler(item);
    },

    validateFormat: function(inst, field, format, useName) {
        if (format === "picker" && field.pickerProperty && field.pickerProperty.requiredAttributes) {
            if (!am7view.showField(inst, field.pickerProperty, useName)) {
                return "text";
            }
        }
        return format;
    },

    inPickMode: function() {
        return pickerState.enabled;
    }
};

// ── Picker View Component ────────────────────────────────────────────

ObjectPicker.PickerView = {
    view: function() {
        if (!pickerState.enabled) return null;

        return m("div", {
            class: "am7-picker-overlay fixed inset-0 z-[60] flex items-center justify-center"
        }, [
            m("div", { class: "absolute inset-0 bg-black/50", onclick: function() { ObjectPicker.close(); } }),
            m("div", {
                class: "relative bg-white dark:bg-gray-900 rounded-lg shadow-xl w-full mx-4 flex flex-col",
                style: "width:80vw;max-width:80vw;height:85vh;max-height:85vh",
                onclick: function(e) { e.stopPropagation(); }
            }, [
                // Header — title and close button
                m("div", { class: "flex items-center justify-between px-4 py-3 border-b border-gray-200 dark:border-gray-700 shrink-0" }, [
                    m("div", { class: "flex-1 min-w-0" }, [
                        m("h3", { class: "text-lg font-semibold text-gray-800 dark:text-white" }, pickerState.title),
                        // Issue 1: show current container path so user can orient themselves while navigating.
                        (function() {
                            let cont = pickerListControl.pagination().pages().container;
                            let path = cont ? (cont.path || cont.groupPath || '') : '';
                            return path ? m("p", { class: "text-xs text-gray-500 dark:text-gray-400 mt-0.5 truncate", title: path }, path) : null;
                        })()
                    ]),
                    m("button", {
                        class: "text-gray-400 hover:text-gray-600 dark:hover:text-gray-300 ml-3 shrink-0",
                        onclick: function() { ObjectPicker.close(); }
                    }, m("span", { class: "material-symbols-outlined" }, "close"))
                ]),
                // Embedded list view — toolbar, breadcrumbs, grid/table, pagination
                m("div", { class: "flex-1 overflow-auto flex flex-col", style: "min-height:0" }, [
                    pickerListControl.renderContent({ attrs: {} })
                ])
            ])
        ]);
    }
};

// Reached from views/object.js via page.components.picker (no direct import there — main.js wires it).
ObjectPicker.resolveParentContainer = resolveParentContainer;

export { ObjectPicker, isWorldGroupPicker, resolveWorldContainer, resolveParentContainer, WORLD_GROUP_PICKERS };
export default ObjectPicker;
