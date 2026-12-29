import m from 'mithril';
import { am7model } from '../core/model.js';
import { am7view } from '../core/view.js';
import { am7client } from '../core/am7client.js';
import { page } from '../core/pageClient.js';
import { getFavoriteStyle } from '../components/decorator.js';
import { renderIndexBadges } from '../components/contentIndexStatus.js';
import { fieldHelpIcon } from '../components/fieldHelp.js';
import { contentIndex, summarize, vectorize, pageIndex, reimage, reimageApparel, memberCloud, adoptCharacter, outfitBuilder, pictureBook, makeFact, startGameWithCharacter } from '../workflows/index.js';
// Navigation is handled by router's pageLayout wrapper

/**
 * ESM object view — edit/create single entity.
 * Routes: /view/:type/:objectId (edit) | /new/:type/:objectId (create)
 * Supports: formFieldRenderers, blob fields, file upload, thumbnail display,
 *           object copy, tab navigation, form definitions from formDef.js,
 *           fullMode, design mode, commands, table editing, picker, membership.
 */
// Resolve the participation `field` arg for am7client.member(): the server only uses a named field to
// disambiguate multiple participation fields of the SAME participant model type (those that define
// `participantModel`, e.g. person.dependents). For default participations and virtual/ephemeral UI list
// fields (e.g. auth.role.members) it MUST be null, or ParticipationFactory NPEs ("Null field schema for
// <model>.<field>"). Flags live on the MODEL field, so resolve from the container's model.
function participationFieldName(containerType, fieldName) {
    let mf = (containerType && fieldName) ? am7model.getModelField(containerType, fieldName) : null;
    if (!mf) return null;
    if (mf.virtual || mf.ephemeral) return null;
    return mf.participantModel ? fieldName : null;
}

function newObjectPage() {
    let objectPage = {};
    let entity, inst;
    let tabIndex = 0;
    let objectType, objectId, objectNew, parentNew;
    let loadError = null;
    let fullMode = false;
    let designMode = false;
    let foreignData = {};
    let valuesState = {};
    let pickerMode = { enabled: false, type: null, callback: null };
    let pinst = {}; // Cached sub-object instances for model ref forms
    // Keys folded in from page.context().pendingEntity by getPrimitive() (workflows/makeFact.js); setInst()
    // registers them as changes so the pre-filled /new form can be saved without a dummy edit.
    let pendingKeys = null;

    // --- Debug accessor -------------------------------------------------
    // Live view of this object page's context for browser-console inspection.
    // Reachable as: __am7page.objectContext()  (window.__am7page is set in main.js).
    // The closure returns CURRENT values (entity/inst are reassigned on load), so it
    // always reflects what the Ux is actually using — handy for spotting bad/missing fields.
    objectPage.objectContext = function () {
        return {
            type: objectType, objectId: objectId, isNew: objectNew, tabIndex: tabIndex,
            entity: entity, inst: inst, pinst: pinst,
            foreignData: foreignData, valuesState: valuesState
        };
    };
    page.objectContext = objectPage.objectContext;

    // --- Entity loading ---

    /** Build a blank primitive, inheriting groupId/parentId from context container. */
    function getPrimitive(type) {
        let ctx = page.context();
        let modType = am7model.getModel(type);
        let primitive = am7model.newPrimitive(type);
        let cobj;
        if (objectNew && (cobj = ctx.contextObjects[objectId])) {
            if (am7model.isGroup(modType)) {
                if (type === 'auth.group') primitive.parentId = cobj.id;
                else { primitive.groupPath = cobj.path; primitive.groupId = cobj.id; }
                if (page.authenticated()) primitive.organizationPath = cobj.organizationPath;
            } else if (am7model.isParent(modType) && type.match(/^(auth\.role|auth\.permission)$/gi)) {
                primitive.parentId = cobj.id;
                primitive.path = cobj.path;
            } else if (parentNew && am7model.isParent(modType)) {
                primitive.parentId = cobj.id;
            }
        }
        if (ctx.pendingEntity) {
            pendingKeys = [];
            Object.keys(ctx.pendingEntity).forEach((k) => {
                if (!k.match(/^(parentId|parentPath|groupPath)$/)) {
                    primitive[k] = ctx.pendingEntity[k];
                    if (k !== am7model.jsonModelKey && primitive[k] != null && primitive[k] !== '') pendingKeys.push(k);
                }
            });
            ctx.pendingEntity = undefined;
        }
        return primitive;
    }

    function setInst() {
        inst = undefined;
        if (entity) {
            let modelKey = entity[am7model.jsonModelKey];
            let fname = modelKey.substring(modelKey.lastIndexOf('.') + 1);
            let form = am7model.forms[fname];
            if (!form) {
                form = generateDefaultForm(modelKey);
                if (form) am7model.forms[fname] = form;
            }
            inst = am7model.prepareInstance(entity, form);
            // Expose pinst cache so formDef viewProperties (e.g., bodyShape onchange) can access sub-instances
            inst._pinst = function() { return pinst; };
            if (pendingKeys) {
                pendingKeys.forEach((k) => inst.change(k));
                pendingKeys = null;
            }
        }
    }

    function generateDefaultForm(type) {
        let model = am7model.getModel(type);
        if (!model) return null;
        let fields = am7model.getModelFields(model);
        let formDef = { label: model.label || model.name, fields: {} };
        let skip = ['id', 'ownerId', 'organizationId', 'organizationPath', 'populated', 'score'];
        fields.forEach(function (f) {
            if (skip.includes(f.name)) return;
            let format = am7view.getFormatForType(f.type);
            let layout = 'half';
            if (f.name === 'description' || f.name === 'content' || f.name === 'text') layout = 'full';
            if (f.type === 'blob') {
                formDef.fields[f.name] = { label: f.label || f.name, format: 'contentType', layout: 'full' };
                return;
            }
            formDef.fields[f.name] = { label: f.label || f.name, format: format, layout: layout };
        });
        return formDef;
    }

    function resetEntity(e) {
        if (e && e[am7model.jsonModelKey]) entity = e;
        setInst();
    }

    // freeForm mode: caller (e.g. cardgame deckView SD Config panel) supplies the
    // entity + instance directly via attrs, bypassing route-based load. See Ux7
    // object.js for the original protocol — Ux752's port had stripped it, so the
    // cardgame SD Config panel was crashing with `Invalid type` at model.js:62
    // because objectType was undefined.
    let freeFormMode = false;
    let freeFormEntity = null;
    let freeFormInstance = null;

    /** Resolve entity from route: /new => primitive, /view => search load. */
    function loadEntity() {
        let ctx = page.context();
        let type = objectType;
        entity = null;
        tabIndex = 0;
        pinst = {};

        if (freeFormMode) {
            entity = freeFormEntity;
            if (entity && !entity[am7model.jsonModelKey] && type) {
                entity[am7model.jsonModelKey] = type;
            }
            if (freeFormInstance) {
                inst = freeFormInstance;
            } else {
                setInst();
            }
            return;
        }

        let modType = am7model.getModel(type);
        loadError = null;

        if (objectNew) {
            // Container-less models (system.user, etc.) arrive with no objectId, or with the
            // literal "undefined"/"null" from a string-concatenated route — treat both as "no container".
            if (!objectId || objectId === 'undefined' || objectId === 'null') {
                resetEntity(getPrimitive(type));
            } else if (!ctx.contextObjects[objectId]) {
                let useType = am7model.isGroup(modType) ? 'auth.group' : type;
                let q = am7view.viewQuery(am7model.newInstance(useType));
                q.field('objectId', objectId);
                am7client.search(q, function (qr) {
                    if (qr && qr.count) {
                        ctx.contextObjects[objectId] = qr.results[0];
                        resetEntity(getPrimitive(type));
                    } else {
                        console.warn('Failed to resolve parent container: ' + objectId);
                        loadError = 'Could not resolve the parent container for a new ' + type + ' (' + objectId + ').';
                    }
                    m.redraw();
                });
            } else {
                resetEntity(getPrimitive(type));
            }
        } else if (objectId) {
            if (!ctx.contextObjects[objectId]) {
                // Use getFull to load all nested foreign models (personality, statistics, etc.)
                am7client.getFull(type, objectId).then(function (obj) {
                    if (obj) {
                        ctx.contextObjects[objectId] = obj;
                        resetEntity(obj);
                    } else {
                        console.warn('Failed to load entity: ' + objectId);
                        loadError = 'Could not load ' + type + ' ' + objectId + '.';
                    }
                    m.redraw();
                });
            } else {
                resetEntity(ctx.contextObjects[objectId]);
            }
        }
    }

    // --- Actions ---

    async function doUpdate() {
        if (!entity) { console.error('No entity defined'); return; }
        if (!entity[am7model.jsonModelKey] || entity[am7model.jsonModelKey] === 'UNKNOWN') {
            console.error('Unknown entity type'); return;
        }
        if (!inst.validate(true)) { page.toast('warn', 'Please fill in all fields'); return; }

        let bpatch = am7model.hasIdentity(entity);

        // Collect sub-object changes
        let subKeys = [];
        let embeddedKeys = []; // Sub-objects with ioConstraints "unknown" — must save with parent
        Object.keys(pinst).forEach(function (k) {
            if (k.endsWith('_loaded')) return;
            let e = pinst[k];
            if (e && e.changes && e.changes.length) {
                // Check if sub-model is embedded (ioConstraints: ["unknown"])
                let subModelName = e.entity[am7model.jsonModelKey];
                let subModel = subModelName ? am7model.getModel(subModelName) : null;
                let isEmbedded = subModel && subModel.ioConstraints
                    && subModel.ioConstraints.length === 1
                    && subModel.ioConstraints[0] === 'unknown';
                if (isEmbedded) {
                    embeddedKeys.push(k);
                } else {
                    subKeys.push(k);
                }
            }
        });

        // Embedded sub-objects: merge changes into parent entity so they're saved with the parent patch
        embeddedKeys.forEach(function (k) {
            let e = pinst[k];
            e.changes.forEach(function (field) {
                if (inst.entity[k]) inst.entity[k][field] = e.entity[field];
            });
            inst.change(k);
            e.resetChanges();
        });

        // Remove independently-saved sub-object property names from parent changes
        subKeys.forEach(function (k) { inst.unchange(k); });

        let hasAnyChanges = inst.changes.length > 0 || subKeys.length > 0;
        if (!hasAnyChanges) { page.toast('warn', 'No changes detected'); return; }

        // Save sub-objects with background:true to suppress per-request redraws
        for (let i = 0; i < subKeys.length; i++) {
            let k = subKeys[i];
            let e = pinst[k];
            let upatch = am7model.hasIdentity(e.entity);
            let puint = upatch ? e.patch() : e.entity;
            if (!puint) continue;
            try {
                let v = await m.request({
                    method: upatch ? 'PATCH' : 'POST',
                    url: am7client.base() + '/model',
                    body: puint,
                    withCredentials: true,
                    background: true
                });
                if (v) {
                    e.resetChanges();
                    if (!upatch) {
                        Object.keys(v).forEach(function (j) { e.entity[j] = v[j]; });
                        if (inst.api[k]) inst.api[k](v);
                    }
                    // Clear both client and server cache for sub-object type
                    am7client.clearCache(e.entity[am7model.jsonModelKey], false);
                }
            } catch (err) {
                page.toast('error', 'Failed to save ' + k + ': ' + (err.message || err));
                m.redraw();
                return;
            }
        }

        // Save parent if it has its own changes
        if (!inst.changes.length) {
            if (subKeys.length) {
                pinst = {};
                // Clear parent type server cache so getFull returns fresh data
                am7client.clearCache(entity[am7model.jsonModelKey], false);
                page.clearContextObject(entity.objectId);
                page.toast('success', 'Saved!');
            }
            m.redraw();
            return;
        }

        let uint = bpatch ? inst.patch() : entity;
        if (!uint) { page.toast('warn', 'No patch fields identified'); m.redraw(); return; }

        am7client[bpatch ? 'patch' : 'create'](entity[am7model.jsonModelKey], uint, function (v) {
            if (v != null) {
                page.toast('success', 'Saved!');
                let wasNew = objectNew;
                let savedName = entity ? entity.name : null; // create returns identity fields only
                if (inst) inst.resetChanges();
                pinst = {};
                am7client.clearCache(entity[am7model.jsonModelKey], false);
                if (!bpatch) entity = v;
                if (entity) page.clearContextObject(entity.objectId);
                objectNew = false;
                let pm = wasNew ? takePendingMember(entity) : null;
                if (pm) {
                    attachPendingMember(pm, entity, savedName);
                } else if (wasNew) {
                    m.route.set('/view/' + entity[am7model.jsonModelKey] + '/' + entity.objectId, { key: entity.objectId });
                } else m.redraw();
            } else {
                page.toast('error', 'An error occurred while trying to update the object');
            }
        });
    }

    function doDelete() {
        if (!entity || !entity.objectId) return;
        page.components.dialog.confirm('Delete this object?', async function () {
            await page.deleteObject(entity[am7model.jsonModelKey], entity.objectId);
            history.back();
        });
    }

    /**
     * Foreign-list "Create new" (renderMemberListField) leaves page.context().pendingMember behind when it
     * routes to /new/:type/:groupObjectId. It belongs to exactly that create page: same member type, same
     * container. Returns and clears it when the record just created matches; anything else clears nothing.
     */
    function takePendingMember(created) {
        let ctx = page.context();
        let pm = ctx.pendingMember;
        if (!pm || !created || !created.objectId) return null;
        if (pm.memberType !== created[am7model.jsonModelKey] || pm.containerId !== objectId) return null;
        delete ctx.pendingMember;
        return pm;
    }

    /** Attach the just-created record to the parent's participation field, then return to the parent. */
    function attachPendingMember(pm, created, savedName) {
        let label = savedName || created.name || pm.memberType;
        am7client.member(pm.parentType, pm.parentObjectId, pm.field, pm.memberType, created.objectId, true, function (v) {
            // Same invalidation the picker add does: container + member type, plus the cached parent
            // record, so the parent's list re-queries and shows the new member.
            am7client.clearCache(pm.parentType, true);
            am7client.clearCache(pm.memberType, true);
            page.clearContextObject(pm.parentObjectId);
            if (v) page.toast('success', 'Added ' + label + ' to ' + (pm.fieldLabel || pm.field));
            else page.toast('error', 'Created ' + label + ' but could not add it to ' + (pm.fieldLabel || pm.field));
            let ctx = page.context();
            if (ctx.listReturnUrl === pm.returnUrl) delete ctx.listReturnUrl;
            m.route.set(pm.returnUrl, null, { replace: true });
        });
    }

    function doCancel() {
        delete page.context().pendingMember;
        let returnUrl = page.context().listReturnUrl;
        if (returnUrl) {
            delete page.context().listReturnUrl;
            m.route.set(returnUrl);
        } else {
            history.back();
        }
    }

    function toggleFullMode() { fullMode = !fullMode; m.redraw(); }

    function isDesignable() {
        if (!entity || !entity.contentType) return false;
        return /^text\/(css|plain)|javascript$/i.test(entity.contentType);
    }

    function toggleDesignMode() {
        designMode = !designMode;
        m.redraw();
    }

    function doCopy() {
        if (!entity || !entity.objectId) return;
        page.components.dialog.confirm('Copy this object?', function() {
            let copy = Object.assign({}, entity);
            delete copy.objectId;
            delete copy.id;
            copy.name = (copy.name || '') + ' (copy)';
            am7client.create(entity[am7model.jsonModelKey], copy, function(v) {
                if (v) {
                    page.toast('success', 'Copied!');
                    am7client.clearCache(entity[am7model.jsonModelKey]);
                    m.route.set('/view/' + v[am7model.jsonModelKey] + '/' + v.objectId);
                } else {
                    page.toast('error', 'Copy failed');
                }
            });
        });
    }

    function getThumbnail() {
        if (!entity || !entity.objectId) return null;
        let ct = entity.contentType || '';
        if (ct.match(/^image/)) {
            return am7client.mediaDataPath(entity, true);
        }
        if (entity.profile && entity.profile.portrait && entity.profile.portrait.contentType) {
            return am7client.mediaDataPath(entity.profile.portrait, true);
        }
        return null;
    }

    // --- Picker integration ---

    function preparePicker(type, callback, opts) {
        if (page.components.picker) {
            let pickerOpts = {
                type: type,
                onSelect: function(selected) {
                    if (callback) callback(Array.isArray(selected) ? selected : [selected]);
                    cancelPicker();
                }
            };
            if (opts) Object.assign(pickerOpts, opts);
            return page.components.picker.open(pickerOpts);
        }
        return Promise.resolve(null);
    }

    function cancelPicker() {
        pickerMode.enabled = false;
        pickerMode.type = null;
        pickerMode.callback = null;
        if (page.components.picker && page.components.picker.isOpen()) {
            page.components.picker.close();
        }
        m.redraw();
    }

    /**
     * Open picker for a foreign-key field, resolve the picked object back into
     * the entity/instance API. Port of Ux7 object.js doFieldPicker.
     */
    function doFieldPicker(field, useName, altEntity, altPath, pickerHandler) {
        let useEntity = altEntity || entity;
        // Capture current inst at call time — module-level inst may be restored
        // to the parent by the time the async picker callback fires
        let capturedInst = inst;
        if (!useEntity || !field.pickerProperty) {
            console.warn("[picker] Invalid entity or field property", useEntity, field);
            return;
        }
        let type = entity ? entity[am7model.jsonModelKey] : undefined;
        let setType = false;
        let mat;

        // Disconnected table picker: dynamic type from sibling DOM field
        if (
            field.pickerProperty.foreign && useName &&
            (mat = useName.match(/(-\d+)$/)) != null &&
            field.pickerType && field.pickerType.match(/^\./)
        ) {
            let el = document.querySelector("[name='" + field.pickerType.slice(1) + mat[1] + "']");
            if (el) { type = el.value.toLowerCase(); setType = true; }
        } else {
            if (field.pickerType && field.pickerType !== 'self') type = field.pickerType;
            if (type && type.match(/^\./)) {
                type = (useEntity[type.slice(1)] || '').toLowerCase();
            }
        }

        if (!type || type.match(/^unknown$/i)) return;

        // The resolved type may be a participant ENUM (USER/ACCOUNT/PERSON, lowercased above) rather than a
        // model name — e.g. role/group member pickers driven by the entity's `type`. Map it to a real model
        // (user → system.user, account → identity.account, person → identity.person) so the picker's list
        // queries a known type; otherwise the client sends "user" and the server NPEs on ModelSchema.getFields().
        // typeToModel passes through values that are already model names (e.g. data.data).
        type = am7view.typeToModel(type);

        // Pass pickerProperty.path as library container hint so picker resolves user default first
        let pickerLibPath = field.pickerProperty ? field.pickerProperty.path : null;
        preparePicker(type, function(data) {
            if (!data || !data.length) return;
            let picked = data[0];

            if (useEntity === (capturedInst ? capturedInst.entity : entity)) {
                // Primary entity — use captured inst's api setters
                if (field.pickerProperty.selected === '{object}') {
                    if (field.pickerProperty.entity.match(/\./)) {
                        let pv = field.pickerProperty.entity.split(".");
                        // Lazily create sub-instance if tab hasn't been activated yet
                        if (!pinst[pv[0]] && entity[pv[0]]) {
                            let subEntity = entity[pv[0]];
                            if (subEntity[am7model.jsonModelKey]) {
                                pinst[pv[0]] = am7model.prepareInstance(subEntity);
                            }
                        }
                        if (pinst[pv[0]]) {
                            pinst[pv[0]].api[pv[1]](picked);
                            // Immediate patch for sub-object reference fields
                            let subEnt = entity[pv[0]];
                            let subSchema = (subEnt ? subEnt[am7model.jsonModelKey] : null)
                                || (pinst[pv[0]].model ? pinst[pv[0]].model.name : null);
                            let subId = subEnt ? (subEnt.id || subEnt.objectId) : null;
                            if (subId && subSchema) {
                                let od = {};
                                if (subEnt.id) od.id = subEnt.id;
                                else od.objectId = subEnt.objectId;
                                od[pv[1]] = { id: picked.id };
                                od[am7model.jsonModelKey] = subSchema;
                                page.patchObject(od);
                            } else {
                                console.warn("[picker] Cannot patch — missing id or schema for", pv[0], subEnt);
                            }
                        } else {
                            console.warn("[picker] sub-instance not found:", pv[0]);
                        }
                    } else if (capturedInst) {
                        capturedInst.api[field.pickerProperty.entity](picked);
                    }
                } else if (capturedInst) {
                    capturedInst.api[field.pickerProperty.entity](picked[field.pickerProperty.selected]);
                }
                if (setType && capturedInst) {
                    capturedInst.api[field.pickerType.slice(1)](type);
                }
            } else {
                // Alternate entity (e.g. table row) — direct assignment
                if (field.pickerProperty.selected === '{object}') {
                    useEntity[field.pickerProperty.entity] = picked;
                } else {
                    useEntity[field.pickerProperty.entity] = picked[field.pickerProperty.selected];
                }
                if (setType) {
                    useEntity[field.pickerType.slice(1)] = type;
                }
            }

            updateChange();
            if (capturedInst && capturedInst.action) capturedInst.action(useName);
            if (pickerHandler) pickerHandler(objectPage, capturedInst, field, useName, picked);

            // Clear server cache for parent type
            let schemaKey = useEntity[am7model.jsonModelKey];
            if (schemaKey && !schemaKey.match(/message/i)) {
                am7client.clearCache(schemaKey, false, function() { m.redraw(); });
            } else {
                m.redraw();
            }
        }, pickerLibPath ? { libraryPath: pickerLibPath } : undefined);
    }

    /**
     * Navigate to the object referenced by a picker field.
     * Port of Ux7 object.js doFieldOpen.
     */
    async function doFieldOpen(field) {
        if (!entity || !field.pickerProperty) return;
        let prop = field.pickerProperty.entity;
        let type = entity[am7model.jsonModelKey];
        if (field.pickerType && field.pickerType !== 'self') type = field.pickerType;
        if (type && type.match(/^\./)) {
            type = (entity[type.slice(1)] || '').toLowerCase();
        }

        let id;
        if (field.pickerProperty.selected === '{object}') {
            id = entity[prop] ? entity[prop].objectId : null;
        } else {
            id = entity[prop];
        }

        if (!id || !type) {
            console.warn("[picker] Missing id or type for field open:", id, type);
            return;
        }

        // Resolve numeric or urn-style IDs to objectId
        if (typeof id === 'number' || (typeof id === 'string' && id.match(/^am:/))) {
            let obj2 = await page.openObject(type, id);
            if (obj2) id = obj2.objectId;
        }

        m.route.set("/view/" + type + "/" + id, { key: Date.now() });
    }

    /**
     * Clear a picker field's value.
     * Port of Ux7 object.js doFieldClear.
     */
    function doFieldClear(field) {
        if (!entity || !inst || !field.pickerProperty) return;
        let prop = field.pickerProperty.entity;
        if (field.pickerProperty.selected === '{object}' || typeof entity[prop] === 'string') {
            inst.api[prop](null);
        } else if (typeof entity[prop] === 'number') {
            inst.api[prop](0);
        }
        updateChange();

        // Clear server cache if parentId changed
        if (prop === 'parentId') {
            am7client.clearCache(entity[am7model.jsonModelKey], false, function() {});
        }
        m.redraw();
    }

    // --- Foreign data + table editing ---

    function resetValuesState() {
        valuesState = {};
        m.redraw();
    }

    function updateChange() {
        if (inst) inst.change(Object.keys(valuesState).length ? 'table' : '');
        m.redraw();
    }

    /** Build context for table/membership operations */
    function buildTableCtx(name, field, fieldView) {
        return {
            entity, inst, field, fieldView,
            name, useName: name,
            foreignData, valuesState,
            objectPage,
            preparePicker,
            cancelPicker,
            resetValuesState,
            updateChange,
            doFieldPicker, doFieldOpen, doFieldClear,
            modelField: function(fk, tfv, tf, inputName, defVal, isTable, entry, tableForm) {
                if (!isTable) return modelField(fk, tfv, tf);
                // Table inline edit: render using the entry's value, not the parent entity
                let format = tfv.format || tf.format || am7view.getFormatForType(tf.type);
                let fieldClass = 'w-full px-2 py-1 text-sm border border-gray-300 dark:border-gray-600 rounded bg-white dark:bg-gray-800 text-gray-900 dark:text-gray-100';
                // Normalize enum values: server sends lowercase, form expects uppercase for selects
                if (tf.type === 'enum' && typeof defVal === 'string') defVal = defVal.toUpperCase();
                if (tfv.field && tfv.field.type === 'list' && tfv.field.limit) {
                    // Dropdown select
                    return m('select', { class: fieldClass, name: inputName, value: defVal || '',
                        onchange: function(e) { entry[fk] = e.target.value; } },
                        tfv.field.limit.map(function(v) { return m('option', { value: v, selected: v === defVal }, v); }));
                }
                if (format === 'textarea') {
                    return m('textarea', { class: fieldClass, name: inputName, rows: 3, value: defVal || '',
                        oninput: function(e) { entry[fk] = e.target.value; } });
                }
                return m('input', { class: fieldClass, type: 'text', name: inputName, value: defVal || '',
                    oninput: function(e) { entry[fk] = e.target.value; } });
            }
        };
    }

    /** Render a table/list field using tableListEditor */
    function renderTableField(name, fieldView, field) {
        let tle = page.components.tableListEditor;
        if (!tle) return m("div", { class: "text-xs text-gray-400" }, "Table editor not available");

        let ctx = buildTableCtx(name, field, fieldView);
        ctx.show = am7view.showField(inst, fieldView);
        return tle.render(ctx);
    }

    /** Render a membership list field (foreign list with picker-based add/remove) */
    function renderMemberListField(name, fieldView, field) {
        // Capture entity/inst at render time — model-ref forms swap these temporarily
        let mlEntity = entity;
        let mlInst = inst;
        let tableForm = fieldView.form;
        let commands = tableForm.commands || {};
        let baseModel = field.baseModel;

        // Get items from entity
        let items = null;
        // Load via the field's function whenever one is defined (not only for `foreign` fields) — e.g. the
        // virtual auth.role.members field uses objectMembers.
        if (field.function && objectPage[field.function]) {
            if (foreignData[name]) {
                items = foreignData[name];
            } else {
                objectPage[field.function](name, field).then(function(data) {
                    foreignData[name] = data || [];
                    m.redraw();
                });
                return m("div", { class: "text-xs text-gray-400" }, "Loading...");
            }
        } else if (mlInst && mlInst.api[name]) {
            let v = mlInst.api[name]();
            if (Array.isArray(v)) items = v;
        }
        if (!items && mlEntity && mlEntity[name]) {
            items = mlEntity[name];
        }
        // Participation-based and referenced fields (e.g., tags, attributes): getFull doesn't populate them,
        // so re-query with the field explicitly requested
        if ((!items || !items.length) && (field.participation || field.referenced) && mlEntity && mlEntity.objectId) {
            let cacheKey = '_part_' + name;
            if (foreignData[cacheKey] !== undefined) {
                items = foreignData[cacheKey];
            } else {
                foreignData[cacheKey] = null;
                let entityType = mlEntity[am7model.jsonModelKey];
                let q = am7client.newQuery(entityType);
                q.field('objectId', mlEntity.objectId);
                if (page.user && page.user.organizationId) q.field('organizationId', page.user.organizationId);
                q.entity.request = ['id', 'objectId', name];
                page.search(q).then(function(qr) {
                    if (qr && qr.results && qr.results.length && Array.isArray(qr.results[0][name])) {
                        foreignData[cacheKey] = qr.results[0][name];
                        // Restore the model/schema key dropped from all-but-first list items (condensed
                        // list serialization) so member() add/remove can read each item's participant
                        // type — falls back to the field's baseModel. Canonical list-schema fixer.
                        am7model.updateListModel(foreignData[cacheKey], field);
                    } else {
                        foreignData[cacheKey] = [];
                    }
                    m.redraw();
                }).catch(function() { foreignData[cacheKey] = []; m.redraw(); });
                return m("div", { class: "text-xs text-gray-400" }, "Loading...");
            }
        }
        if (!items) items = [];

        // Selection tracking keyed by field name
        let selKey = '_mlsel_' + name;
        if (!foreignData[selKey]) foreignData[selKey] = {};
        let sel = foreignData[selKey];
        let hasSelected = Object.keys(sel).some(function(k) { return sel[k]; });

        // Participant model type for member() calls. Foreign-list items carry `schema` only on the
        // FIRST element (list serialization drops it on the rest — see model-api.md), so
        // item[jsonModelKey] is undefined for every item after the first; fall back to the field's
        // resolved base model so add/remove never send type "undefined" (which 500s server-side in
        // getSchema — "Model undefined was not found").
        let resolvedParticipantType = baseModel;
        if (resolvedParticipantType === '$flex' && field.foreignType && mlInst) {
            resolvedParticipantType = mlInst.api[field.foreignType]() || baseModel;
        }

        // Toolbar
        let toolbarItems = [];

        if (commands.new) {
            toolbarItems.push(m("button", {
                class: "p-1 rounded hover:bg-gray-200 dark:hover:bg-gray-700 text-gray-500 hover:text-gray-700 dark:hover:text-gray-300",
                title: commands.new.label || "Add",
                onclick: function() {
                    let tableType = baseModel;
                    if (tableType === '$flex' && field.foreignType && mlInst) {
                        tableType = mlInst.api[field.foreignType]() || baseModel;
                    }
                    preparePicker(tableType, function(members) {
                        let aP = [];
                        let fn = participationFieldName(mlEntity[am7model.jsonModelKey], name);
                        members.forEach(function(mem) {
                            aP.push(new Promise(function(res) {
                                am7client.member(
                                    mlEntity[am7model.jsonModelKey], mlEntity.objectId,
                                    fn,
                                    mem[am7model.jsonModelKey] || resolvedParticipantType, mem.objectId,
                                    true,
                                    function(v) { res(v); }
                                );
                            }));
                        });
                        Promise.all(aP).then(function() {
                            // Invalidate cached member lists/counts for the container type AND each added
                            // member's type, then drop the loaded list so it re-queries — otherwise the new
                            // member won't appear (stale cache) and pickers keep filtering against old data.
                            am7client.clearCache(mlEntity[am7model.jsonModelKey], true);
                            members.forEach(function(mem) { am7client.clearCache(mem[am7model.jsonModelKey], true); });
                            delete foreignData[name];
                            foreignData[selKey] = {};
                            m.redraw();
                        });
                    }, {
                        // KI-35: pass the parent record so the picker can default its landing
                        // container to the parent's world-relative group for the two world-group
                        // pickers (Store.apparel, Apparel.wearable). Every other picker ignores these
                        // and lands on the user path as before. Toggle navigation is preserved.
                        parentModel: mlEntity[am7model.jsonModelKey],
                        parentField: name,
                        parentEntity: mlEntity
                    });
                }
            }, m("span", { class: "material-symbols-outlined", style: "font-size:18px" }, commands.new.icon || "add")));

            // Create a NEW member record in the parent-relative group and attach it on save. The picker
            // "+" above only adds EXISTING records; this is the create path. The container comes from
            // resolveParentContainer — the parent's book-world sibling group for Store.apparel /
            // Apparel.wearables (same rule as the picker landing, KI-35), else the type's ~/ default.
            // Requires a saved parent (member() needs its objectId), a foreign list field (attached
            // with member(), like the picker "+") and a group-contained target type
            // (/new/:type/:groupObjectId). createFn mirrors the picker add exactly: it is null for a
            // foreign list with no participantModel (Apparel.wearables), which the member route maps
            // to the default participation (AuthorizationService.enableMember "null" → null).
            let createType = resolvedParticipantType;
            let createFn = participationFieldName(mlEntity[am7model.jsonModelKey], name);
            if (field.foreign && mlEntity.objectId && createType && createType !== '$flex'
                && am7model.getModel(createType) && am7model.hasField(createType, 'groupId')
                && page.components.picker && page.components.picker.resolveParentContainer) {
                toolbarItems.push(m("button", {
                    class: "p-1 rounded hover:bg-gray-200 dark:hover:bg-gray-700 text-gray-500 hover:text-gray-700 dark:hover:text-gray-300",
                    title: "Create new " + createType + " here",
                    "data-testid": "ml-create-new-" + name,
                    onclick: async function() {
                        let cont = await page.components.picker.resolveParentContainer(
                            mlEntity[am7model.jsonModelKey], name, mlEntity, createType);
                        if (!cont || !cont.objectId) {
                            page.toast('warn', 'Could not resolve a group to create the ' + createType + ' in');
                            return;
                        }
                        let returnUrl = m.route.get();
                        page.context().pendingMember = {
                            parentType: mlEntity[am7model.jsonModelKey],
                            parentObjectId: mlEntity.objectId,
                            field: createFn,
                            fieldLabel: name,
                            memberType: createType,
                            containerId: cont.objectId,
                            returnUrl: returnUrl
                        };
                        page.context().listReturnUrl = returnUrl;
                        m.route.set('/new/' + createType + '/' + cont.objectId);
                    }
                }, m("span", { class: "material-symbols-outlined", style: "font-size:18px" }, "note_add")));
            }
        }

        if (commands.view) {
            toolbarItems.push(m("button", {
                class: "p-1 rounded hover:bg-gray-200 dark:hover:bg-gray-700 " +
                    (hasSelected ? "text-gray-500 hover:text-gray-700 dark:hover:text-gray-300" : "text-gray-300 dark:text-gray-600 pointer-events-none"),
                title: commands.view.label || "View",
                onclick: function() {
                    if (!hasSelected) return;
                    let idx = Object.keys(sel).find(function(k) { return sel[k]; });
                    if (idx !== undefined) {
                        let item = items[parseInt(idx)];
                        let itemType = baseModel || (item ? item[am7model.jsonModelKey] : null);
                        let oid = item ? (item.objectId || item.urn) : null;
                        if (item && oid && itemType) {
                            page.context().listReturnUrl = m.route.get();
                            m.route.set("/view/" + itemType + "/" + oid, { key: oid });
                        } else {
                            console.warn("[memberList] Cannot open selected item — missing objectId or type", item);
                        }
                    }
                }
            }, m("span", { class: "material-symbols-outlined", style: "font-size:18px" }, commands.view.icon || "file_open")));
        }

        if (commands.delete) {
            toolbarItems.push(m("button", {
                class: "p-1 rounded hover:bg-red-100 dark:hover:bg-red-900/30 " +
                    (hasSelected ? "text-gray-500 hover:text-red-500" : "text-gray-300 dark:text-gray-600 pointer-events-none"),
                title: commands.delete.label || "Remove",
                onclick: function() {
                    if (!hasSelected) return;
                    let aP = [];
                    let toRemove = [];
                    Object.keys(sel).sort(function(a,b) { return parseInt(b) - parseInt(a); }).forEach(function(k) {
                        if (!sel[k]) return;
                        let idx = parseInt(k);
                        let item = items[idx];
                        if (!item) return;
                        toRemove.push(idx);
                        if (item.objectId) {
                            let fn = participationFieldName(mlEntity[am7model.jsonModelKey], name);
                            aP.push(new Promise(function(res) {
                                am7client.member(
                                    mlEntity[am7model.jsonModelKey], mlEntity.objectId,
                                    fn,
                                    item[am7model.jsonModelKey] || resolvedParticipantType, item.objectId,
                                    false,
                                    function(v) { res(v); }
                                );
                            }));
                        }
                    });
                    let removedTypes = toRemove.map(function(idx) { return (items[idx] && items[idx][am7model.jsonModelKey]) || resolvedParticipantType; });
                    toRemove.forEach(function(idx) {
                        if (mlEntity[name]) mlEntity[name].splice(idx, 1);
                    });
                    foreignData[selKey] = {};
                    Promise.all(aP).then(function() {
                        // Invalidate cached member lists/counts for the container + removed member types, then
                        // drop the loaded list so it re-queries (removed member must disappear / become pickable).
                        am7client.clearCache(mlEntity[am7model.jsonModelKey], true);
                        removedTypes.forEach(function(t) { if (t) am7client.clearCache(t, true); });
                        delete foreignData[name];
                        m.redraw();
                    });
                }
            }, m("span", { class: "material-symbols-outlined", style: "font-size:18px" }, commands.delete.icon || "delete_outline")));
        }

        toolbarItems.push(m("span", { class: "text-xs text-gray-400 dark:text-gray-500 ml-auto whitespace-nowrap" },
            items.length + " item" + (items.length !== 1 ? "s" : "")
        ));

        // Column definitions from table form fields
        let columns = Object.keys(tableForm.fields || {});
        if (!columns.length) columns = ['name'];

        // List rows
        let listRows = [];
        // Header row
        if (items.length > 0 && columns.length > 1) {
            listRows.push(m("div", { class: "flex items-center px-2 py-1 border-b border-gray-200 dark:border-gray-600 bg-gray-50 dark:bg-gray-800/50" },
                columns.map(function(col) {
                    let fv = tableForm.fields[col];
                    let label = (fv && fv.label) ? fv.label : col.charAt(0).toUpperCase() + col.slice(1);
                    return m("span", { class: "text-xs font-medium text-gray-500 dark:text-gray-400 flex-1 truncate" }, label);
                })
            ));
        }
        if (items.length === 0) {
            listRows.push(m("div", { class: "px-3 py-2 text-sm text-gray-400 italic" }, "No items"));
        } else {
            items.forEach(function(item, idx) {
                let isSelected = !!sel[idx];
                listRows.push(m("div", {
                    class: "flex items-center px-2 py-1.5 border-b border-gray-100 dark:border-gray-700/50 cursor-pointer hover:bg-gray-50 dark:hover:bg-gray-800/50"
                        + (isSelected ? " bg-blue-50 dark:bg-blue-900/20" : ""),
                    onclick: function() {
                        sel[idx] = !sel[idx];
                        if (!sel[idx]) delete sel[idx];
                        m.redraw();
                    },
                    ondblclick: function() {
                        let iType = baseModel || item[am7model.jsonModelKey];
                        let oid = item.objectId || item.urn;
                        if (oid && iType) {
                            page.context().listReturnUrl = m.route.get();
                            m.route.set("/view/" + iType + "/" + oid, { key: oid });
                        } else {
                            console.warn("[memberList] Cannot open item — missing objectId or type", item);
                        }
                    }
                }, columns.map(function(col) {
                    let val = item[col];
                    let display = (val != null && typeof val === 'object') ? (val.name || val.objectId || '') : String(val || '');
                    return m("span", { class: "text-sm text-gray-700 dark:text-gray-300 truncate flex-1" }, display);
                })));
            });
        }

        return [m("div", { class: "rounded border border-gray-200 dark:border-gray-700 bg-white dark:bg-gray-900" }, [
            m("div", { class: "flex items-center gap-2 px-2 py-1 border-b border-gray-200 dark:border-gray-700" }, toolbarItems),
            m("div", { class: "max-h-64 overflow-y-auto" }, listRows)
        ])];
    }

    // --- Command system ---

    function getFormCommands() {
        if (!inst || !inst.form || !inst.form.commands) return null;
        let commands = inst.form.commands;
        let buttons = [];

        Object.keys(commands).forEach(function(cmdKey) {
            let cmd = commands[cmdKey];
            if (cmd.toolbar === false) return;

            let icon = cmd.icon || "play_arrow";
            let label = cmd.label || cmdKey;
            let active = true;

            // Check required attribute condition
            if (cmd.requiredAttribute && entity) {
                active = !!entity[cmd.requiredAttribute];
            }

            let handler = function() {
                if (!active) return;
                let fn = cmd.function;
                if (objectPage[fn]) {
                    Promise.resolve(objectPage[fn](entity, inst, cmd)).catch(function(e) {
                        console.error("Command " + fn + " failed:", e);
                        page.toast('error', 'Command failed: ' + (e.message || e));
                    });
                } else if (page.components.membership && page.components.membership[fn]) {
                    let ctx = buildTableCtx(cmd.field || '', cmd, {});
                    page.components.membership[fn](ctx, cmd.field || '', cmd);
                } else {
                    console.warn("Command function not found: " + fn);
                }
            };

            buttons.push(page.iconButton(
                'button' + (active ? '' : ' opacity-30'),
                icon, '', handler
            ));
        });

        return buttons.length ? buttons : null;
    }

    // --- Membership delegation ---

    objectPage.objectMembers = function(name, field) {
        let ms = page.components.membership;
        if (!ms) return Promise.resolve([]);
        return ms.objectMembers({ entity }, name, field);
    };

    objectPage.memberObjects = function(name, field) {
        let ms = page.components.membership;
        if (!ms) return Promise.resolve([]);
        return ms.memberObjects({ entity }, name, field);
    };

    objectPage.objectControls = function(name, field) {
        let ms = page.components.membership;
        if (!ms) return Promise.resolve([]);
        return ms.objectControls({ entity }, name, field);
    };

    objectPage.objectRequests = function(name, field) {
        let ms = page.components.membership;
        if (!ms) return Promise.resolve([]);
        return ms.objectRequests({ entity }, name, field);
    };

    // --- Workflow command handlers ---

    objectPage.contentIndex = contentIndex;
    objectPage.summarize = summarize;
    objectPage.vectorize = vectorize;
    objectPage.pageIndex = pageIndex;
    objectPage.reimage = reimage;
    objectPage.reimageApparel = reimageApparel;
    objectPage.memberCloud = function (entity, inst, cmd) {
        let modelType = cmd.field || inst.model.name;
        let containerId = entity.objectId || entity.id;
        memberCloud(modelType, containerId);
    };
    objectPage.adoptCharacter = adoptCharacter;
    objectPage.outfitBuilder = outfitBuilder;
    objectPage.pictureBook = pictureBook;
    // Ported from the Ux7 reference (object.js:1529 makeFact, dialog.js:1805 startGameWithCharacter);
    // both were "not yet implemented" toast stubs until 2026-10-07.
    objectPage.makeFact = makeFact;
    objectPage.startGameWithCharacter = startGameWithCharacter;

    // --- Tab support ---

    function switchTab(i) { tabIndex = i; }

    function buttonTab(active, label, handler) {
        let cls = 'inline-flex items-center px-3 py-1.5 text-sm cursor-pointer border-b-2 transition-colors ' +
            (active
                ? 'border-blue-500 text-blue-600 dark:text-blue-400 font-medium'
                : 'border-transparent text-gray-500 hover:text-gray-700 hover:border-gray-300 dark:text-gray-400 dark:hover:text-gray-300');
        return m('button', { class: cls, onclick: handler },
            m('span', { class: 'material-icons-outlined mr-1 text-base' }, active ? 'tab' : 'tab_unselected'), label);
    }

    function getFormTabs() {
        if (!entity || !inst) return '';
        let form = inst.form;
        if (!form || !form.forms || !form.forms.length) return '';
        let tabs = [buttonTab(tabIndex === 0, form.label || objectType, function () { switchTab(0); })];
        form.forms.forEach(function (f, i) {
            let cForm = am7model.forms[f];
            if (!cForm) return;
            if (am7view.showField(inst, cForm)) {
                tabs.push(buttonTab(tabIndex === (i + 1), cForm.label || f, function () { switchTab(i + 1); }));
            }
        });
        return tabs;
    }

    // --- Form rendering ---

    function modelFieldContainer(name, fieldView, field) {
        let className = 'field-grid-item-full';
        if (fieldView.layout === 'half') className = 'field-grid-item-half';
        else if (fieldView.layout === 'fifth') className = 'field-grid-item-fifth';
        else if (fieldView.layout === 'two-thirds') className = 'field-grid-item-two-thirds';
        else if (fieldView.layout === 'third') className = 'field-grid-item-third';
        else if (fieldView.layout === 'one') className = 'field-grid-item-one';

        let show = am7view.showField(inst, fieldView);
        let lbl = fieldView.label || field.label || field.name;
        return m('div', { class: className }, [
            m('label', { class: 'field-label' + (show ? '' : ' text-gray-300'), for: name }, [lbl, fieldHelpIcon(fieldView, name)]),
            modelField(name, fieldView, field)
        ]);
    }

    function modelField(name, fieldView, field) {
        // List/table fields — delegate to tableListEditor or member list renderer
        if (field.type === 'list' && field.baseModel && fieldView.form) {
            let tle = page.components.tableListEditor;
            if (tle && tle.isStandardCrud(fieldView.form)) {
                return renderTableField(name, fieldView, field);
            }
            // Non-standard CRUD form (member list with picker-based commands)
            if (fieldView.form.commands) {
                return renderMemberListField(name, fieldView, field);
            }
        }

        let format = fieldView.format || field.format || am7view.getFormatForType(field.type);
        let view = [];
        let disabled = false;
        let fieldClass = '';

        if (inst.validationErrors[name]) fieldClass += 'field-error';
        else if (field.readOnly || fieldView.readOnly) { disabled = true; fieldClass += 'field-disabled'; }
        else if (field.required) fieldClass += 'field-required';

        let defVal = (inst && typeof inst.api[name] === 'function') ? inst.api[name]() : undefined;
        let fHandler = (!disabled && !field.command) ? inst.handleChange(name) : undefined;
        let show = am7view.showField(inst, fieldView);
        let annot = inst.validationErrors[name] ? am7view.errorLabel(inst.validationErrors[name]) : '';
        if (!show) fieldClass += ' hidden';

        // Capture current inst/entity for the renderer context — module-level
        // inst/entity are temporarily swapped for model-ref sub-forms and restored
        // after render, so click handlers must use the captured values
        let capturedInst = inst;
        let capturedEntity = entity;
        let boundDoFieldPicker = function(f, n, altE, altP, ph) {
            // Temporarily set inst/entity back to what they were during render
            let saved = inst; let savedE = entity;
            inst = capturedInst; entity = capturedEntity;
            doFieldPicker(f, n, altE, altP, ph);
            inst = saved; entity = savedE;
        };
        let rendererCtx = {
            inst: capturedInst, entity: capturedEntity, useEntity: capturedEntity, field, fieldView,
            name, useName: name, defVal, fieldClass, disabled, fHandler, show, objectPage,
            foreignData, preparePicker, cancelPicker,
            updateChange, doFieldPicker: boundDoFieldPicker, doFieldOpen, doFieldClear
        };

        if (page.components.formFieldRenderers && page.components.formFieldRenderers.has(format)) {
            let rendered = page.components.formFieldRenderers.render(format, rendererCtx);
            if (rendered) { view.push(...rendered); view.push(annot); return view; }
        }

        // Basic fallback renderers
        let inputAttrs = { class: 'text-field-compact ' + fieldClass, disabled: disabled || false };
        if (format === 'checkbox') {
            view.push(m('input', Object.assign(inputAttrs, {
                type: 'checkbox', class: 'check-field ' + fieldClass,
                checked: !!defVal, onchange: fHandler
            })));
        } else if (format === 'select') {
            let vals = am7view.defaultValuesForField(field) || [];
            let options = [m('option', { value: '' }, '-- Select --')];
            vals.forEach(function (v) {
                let val = (typeof v === 'object') ? v.name || v : v;
                options.push(m('option', { value: val, selected: defVal === val }, val));
            });
            view.push(m('select', Object.assign(inputAttrs, {
                class: 'select-field-full ' + fieldClass, value: defVal || '', onchange: fHandler
            }), options));
        } else if (format === 'datetime-local') {
            view.push(m('input', Object.assign(inputAttrs, {
                type: 'datetime-local', value: defVal || '', oninput: fHandler
            })));
        } else {
            // text, string, number, and other types
            let inputType = (field.type === 'int' || field.type === 'double' || field.type === 'long') ? 'number' : 'text';
            if (format === 'password') inputType = 'password';
            view.push(m('input', Object.assign(inputAttrs, {
                type: inputType, value: defVal != null ? String(defVal) : '', oninput: fHandler
            })));
        }
        view.push(annot);
        return view;
    }

    function modelForm(active, type, form) {
        // Custom render function — form provides its own Mithril vnode
        if (form.render) {
            if (!active) return m('div', { class: 'hidden' });
            return m('div', { class: 'p-2' + (active ? '' : ' hidden') },
                form.render(entity, inst, foreignData, objectPage));
        }

        // Model ref forms: resolve sub-object and render its fields
        if (form.model && form.property) {
            if (!inst) return '';

            // Only resolve and render model ref when tab is active — avoids loading all sub-objects upfront
            if (!active && !pinst[form.property]) {
                return m('div', { class: 'field-grid-6 hidden' });
            }

            let mf = am7model.getModelField(type, form.property);
            if (!mf || !mf.baseModel) {
                return m('div', { class: 'field-grid-6' + (active ? '' : ' hidden') }, 'Property not found: ' + form.property);
            }

            let minst;
            if (!pinst[form.property]) {
                let mo = inst.api[form.property] ? inst.api[form.property]() : null;
                if (!mo) {
                    mo = am7model.newPrimitive(mf.baseModel);
                    if (inst.api[form.property]) inst.api[form.property](mo);
                }
                // Ensure schema key is set (getFull nested objects may omit it)
                if (!mo[am7model.jsonModelKey]) mo[am7model.jsonModelKey] = mf.baseModel;
                minst = am7model.prepareInstance(mo);
                pinst[form.property] = minst;

                // If the sub-object has identity but the parent's own load (e.g. am7client.getFull(),
                // which recursively populates nested foreign models via planMost) didn't already bring
                // its data along, fetch it explicitly. Skipping this when `mo` already looks populated
                // avoids a redundant search every time a model:true sub-form tab is first activated
                // (KI-16 Finding A) — every one of these forms (statistics, personality, profile, ...)
                // was unconditionally re-fetching data the parent already had.
                if (am7model.hasIdentity(mo) && !am7model.hasPopulatedData(mo) && !pinst[form.property + '_loaded']) {
                    pinst[form.property + '_loaded'] = true;
                    let subType = mf.baseModel;
                    let q = am7view.viewQuery(am7model.newInstance(subType));
                    if (mo.objectId) q.field('objectId', mo.objectId);
                    else if (mo.id) q.field('id', mo.id);
                    // Bypass the query cache for this fix-up fetch — belt-and-suspenders alongside the
                    // request-field-aware cache key (am7client.js q.key()) so a narrowly-projected list
                    // query elsewhere can never collide with this full-field fetch.
                    q.cache(false);
                    am7client.search(q, function (qr) {
                        if (qr && qr.count) {
                            // Merge fresh data into existing instance to preserve pending changes
                            let existing = pinst[form.property];
                            let fresh = qr.results[0];
                            if (existing && existing.entity) {
                                Object.keys(fresh).forEach(function(k) {
                                    if (!existing.changes || existing.changes.indexOf(k) === -1) {
                                        existing.entity[k] = fresh[k];
                                    }
                                });
                            } else {
                                pinst[form.property] = am7model.prepareInstance(fresh);
                            }
                        }
                    });
                } else if (am7model.hasIdentity(mo)) {
                    // Already has non-identity data from the parent's own load — mark as loaded so we
                    // never re-check/re-fetch on subsequent renders of this tab.
                    pinst[form.property + '_loaded'] = true;
                }
            } else {
                minst = pinst[form.property];
            }

            // Render the sub-form's fields using the sub-form definition
            let subForm = form.fields[form.property] ? form.fields[form.property].form : null;
            if (!subForm) subForm = form;

            // Sub-form commands (e.g. the chatOptions preset) may need the owning record.
            minst.parentInst = inst;

            // Temporarily swap inst/entity to render sub-object fields
            let savedInst = inst;
            let savedEntity = entity;
            let subType = minst.model ? minst.model.name : mf.baseModel;
            inst = minst;
            entity = minst.entity;

            let outF = [];
            Object.keys(subForm.fields).forEach(function (e) {
                let field = subForm.fields[e].field || am7model.getModelField(subType, e);
                if (!field) console.warn('Failed to find field ' + e + ' for ' + subType);
                else outF.push(modelFieldContainer(e, subForm.fields[e], field));
            });

            inst = savedInst;
            entity = savedEntity;

            return m('div', { class: 'field-grid-6' + (active ? '' : ' hidden') }, outF);
        }

        let outF = [];
        Object.keys(form.fields).forEach(function (e) {
            let field = form.fields[e].field || am7model.getModelField(type, e);
            if (!field) console.warn('Failed to find field ' + e + ' for ' + type);
            else outF.push(modelFieldContainer(e, form.fields[e], field));
        });
        return m('div', { class: 'field-grid-6' + (active ? '' : ' hidden') }, outF);
    }

    function getForm() {
        let form = inst.form;
        if (!form) { console.error('Invalid form for ' + objectType); return ''; }
        let forms = [modelForm(tabIndex === 0, objectType, form)];
        (form.forms || []).forEach(function (f, i) {
            let cForm = am7model.forms[f];
            if (!cForm) console.warn('Failed to find form ' + f);
            else forms.push(modelForm(tabIndex === (i + 1), objectType, cForm));
        });
        return m('div', { class: 'results-overflow' }, forms);
    }

    // --- View ---

    function getObjectViewInner() {
        let form = inst.form;
        if (!form) return '';
        let altCls = inst.changes.length ? ' warn' : '';
        let thumb = getThumbnail();
        let cmds = getFormCommands();

        let hasDragAndDrop = objectNew && form.fields && Object.values(form.fields).some(function(f) { return f.dragAndDrop; });

        let toolbarButtons = [
            thumb ? m('img', {
                src: thumb,
                class: 'w-8 h-8 rounded object-cover mr-2',
                onerror: function(e) { e.target.style.display = 'none'; }
            }) : null,
            page.iconButton('button' + altCls, 'save', '', doUpdate),
            page.iconButton('button', 'cancel', '', doCancel),
            (hasDragAndDrop ? [
                m('input', {
                    type: 'file',
                    id: 'toolbar-file-upload',
                    multiple: true,
                    class: 'hidden',
                    onchange: function(e) {
                        if (e.target.files && e.target.files.length && page.components.dnd) {
                            page.components.dnd.uploadFiles(inst, e.target.files);
                            e.target.value = '';
                        }
                    }
                }),
                page.iconButton('button', 'upload_file', '', function() {
                    document.getElementById('toolbar-file-upload').click();
                })
            ] : ''),
            (!objectNew ? page.iconButton('button', 'delete_outline', '', doDelete) : ''),
            (!objectNew ? page.iconButton('button', 'content_copy', '', doCopy) : ''),
            (!objectNew && objectType === 'olio.charPerson' ? page.iconButton('button', 'photo_library', '', function() { page.imageGallery([], inst); }) : ''),
            page.iconButton('button' + (fullMode ? ' active' : ''),
                fullMode ? 'close_fullscreen' : 'open_in_new', '', toggleFullMode),
            (isDesignable() ? page.iconButton('button' + (designMode ? ' active' : ''),
                'code', '', toggleDesignMode) : ''),
            (!objectNew && entity ? m('button', {
                class: 'button',
                title: page.isFavorite(entity) ? 'Remove from favorites' : 'Add to favorites',
                onclick: async function () {
                    await page.toggleFavorite(entity);
                    m.redraw();
                }
            }, m('span', {
                // Same heart + style as the list view's _favorite column (decorator.getFavoriteStyle).
                class: 'material-symbols-outlined material-icons-24' + getFavoriteStyle(entity)
            }, 'favorite')) : ''),
            // Embeddings / summary / PageIndex present? ('' for models that support none of them)
            (!objectNew && entity ? m('span', { class: 'inline-flex items-center px-1' }, renderIndexBadges(objectType, entity, { size: 'md' })) : '')
        ];

        // Add form commands to toolbar
        if (cmds) toolbarButtons = toolbarButtons.concat(cmds);

        let containerClass = fullMode
            ? 'fixed inset-0 z-50 bg-white dark:bg-gray-900 overflow-auto'
            : 'list-results-container';

        return m('div', { class: containerClass }, [
            m('div', { class: 'list-results' }, [
                m('div', { class: 'result-nav-outer' }, [
                    m('div', { class: 'result-nav-inner' }, [
                        m('div', { class: 'result-nav tab-container' }, toolbarButtons),
                        m('div', { class: 'form-tab-bar' }, getFormTabs())
                    ])
                ]),
                getForm()
            ])
        ]);
    }

    // --- Keyboard shortcuts ---

    /// Capture phase: runs before every bubble-phase document listener, so it sees whether a dialog was open
    /// when Escape was pressed. Reads state only; never stops propagation.
    let escapeHadDialog = false;
    function onKeyDownCapture(e) {
        if (e.key !== 'Escape') return;
        let dlg = page.components && page.components.dialog;
        escapeHadDialog = !!(dlg && typeof dlg.stackDepth === 'function' && dlg.stackDepth() > 0);
    }

    function onKeyDown(e) {
        // Ctrl+S / Cmd+S => save
        if ((e.ctrlKey || e.metaKey) && e.key === 's') {
            e.preventDefault();
            doUpdate();
            return;
        }
        // Escape => cancel (only when not in an input/textarea to avoid interfering with dropdowns)
        if (e.key === 'Escape' && !e.target.closest('select')) {
            /// An open dialog owns Escape. dialogCore and navigation.js both close it from their own document
            /// listeners, in an order that depends on registration (navigation's can run before this one), so the
            /// dialog may already be gone here; escapeHadDialog is captured before any of them run. Without
            /// this, closing a dialog with Escape also cancelled the object view (history.back), losing edits.
            if (escapeHadDialog) { escapeHadDialog = false; return; }
            doCancel();
            return;
        }
        // Ctrl+1-9 => switch tabs
        if ((e.ctrlKey || e.metaKey) && e.key >= '1' && e.key <= '9') {
            let idx = parseInt(e.key) - 1;
            let form = inst ? inst.form : null;
            let tabCount = 1 + (form && form.forms ? form.forms.length : 0);
            if (idx < tabCount) {
                e.preventDefault();
                switchTab(idx);
                m.redraw();
            }
        }
    }

    // --- Mithril component lifecycle ---

    objectPage.view = {
        oninit: function (vnode) {
            freeFormMode = !!vnode.attrs.freeForm;
            freeFormEntity = vnode.attrs.freeFormEntity || null;
            freeFormInstance = vnode.attrs.freeFormInstance || null;
            objectType = vnode.attrs.freeFormType || vnode.attrs.type || m.route.param('type');
            objectId = vnode.attrs.objectId || m.route.param('objectId');
            objectNew = vnode.attrs.new || (m.route.get() && m.route.get().match(/^\/p?new/gi));
            parentNew = vnode.attrs.parentNew || (m.route.get() && m.route.get().match(/^\/pnew/gi));
            // A foreign-list "Create new" attach is only valid on the /new page it routed to; opening any
            // other object page drops it so a later, unrelated create can never be attached to the parent.
            let pmc = page.context().pendingMember;
            if (pmc && !freeFormMode && !(objectNew && objectType === pmc.memberType && objectId === pmc.containerId)) {
                delete page.context().pendingMember;
            }
            loadEntity();
            if (!freeFormMode && !objectNew && objectType) page.checkFavorites(objectType);
        },
        onbeforeupdate: function (vnode) {
            if (vnode.attrs.freeForm) {
                // freeForm callers re-pass entity/instance every render — refresh in place.
                let nextEntity = vnode.attrs.freeFormEntity || null;
                let nextInst = vnode.attrs.freeFormInstance || null;
                if (nextEntity !== freeFormEntity || nextInst !== freeFormInstance) {
                    freeFormEntity = nextEntity;
                    freeFormInstance = nextInst;
                    objectType = vnode.attrs.freeFormType || objectType;
                    loadEntity();
                }
                return;
            }
            // Detect route parameter changes (e.g. picker View button navigating to another object)
            let newId = vnode.attrs.objectId || m.route.param('objectId');
            let newType = vnode.attrs.type || m.route.param('type');
            if (newId && newId !== objectId || newType && newType !== objectType) {
                objectId = newId;
                objectType = newType;
                objectNew = false;
                // Drop the previous object's instance too, as onremove does before a fresh oninit: loadEntity
                // nulls entity but not inst, so the next render drew the old instance's chrome against a null
                // entity and Mithril failed mid-update (no tab bar, no favorite) on a direct A->B jump.
                inst = null;
                loadError = null;
                pinst = {};
                foreignData = {};
                valuesState = {};
                loadEntity();
            }
        },
        oncreate: function () {
            document.addEventListener('keydown', onKeyDownCapture, true);
            document.addEventListener('keydown', onKeyDown);
        },
        onremove: function () {
            document.removeEventListener('keydown', onKeyDownCapture, true);
            document.removeEventListener('keydown', onKeyDown);
            entity = null; inst = null; tabIndex = 0; loadError = null; parentNew = false;
            fullMode = false; designMode = false;
            foreignData = {}; valuesState = {}; pinst = {};
            pickerMode = { enabled: false, type: null, callback: null };
            if (page.components.tableListEditor) page.components.tableListEditor.resetState();
        },
        view: function () {
            return objectPage.renderContent();
        }
    };

    // Inner content renderer — called by router's pageLayout wrapper
    objectPage.renderContent = function () {
        // Distinguish "not authenticated" (session lost — go to login) from "authenticated
        // but data still loading". Otherwise a lost session sticks forever on "Loading…".
        if (!page.authenticated()) {
            if (typeof page.forceLogin === 'function') page.forceLogin();
            else m.route.set('/sig');
            return m('div', { style: 'padding:20px' }, 'Redirecting to sign-in…');
        }
        if (!inst && loadError) return m('div', { class: 'object-load-error', style: 'color:red;padding:20px' }, loadError);
        if (!inst) return m('div', { style: 'padding:20px' }, 'Loading...');
        // freeForm callers (cardgame SD config panel etc.) want only the form body,
        // not the page chrome (toolbar, tabs, picker overlay).
        if (freeFormMode) return getForm();
        let inner = getObjectViewInner();
        if (!inner) return m('div', { style: 'padding:20px' }, 'No form definition for: ' + objectType);
        return inner;
    };

    objectPage.getEntity = function () { return entity; };
    objectPage.getInstance = function () { return inst; };
    objectPage.resetEntity = resetEntity;
    objectPage.tabIndex = function (v) { if (v !== undefined) { tabIndex = v; } return tabIndex; };
    objectPage.foreignData = function () { return foreignData; };
    objectPage.switchToTab = function (formName) {
        let form = inst ? inst.form : null;
        if (!form || !form.forms) return;
        let idx = form.forms.indexOf(formName);
        if (idx >= 0) { tabIndex = idx + 1; m.redraw(); }
    };
    objectPage.preparePicker = preparePicker;
    objectPage.cancelPicker = cancelPicker;
    objectPage.picker = doFieldPicker;

    return objectPage;
}

page.views.object = newObjectPage;

export { newObjectPage };
export default newObjectPage;
