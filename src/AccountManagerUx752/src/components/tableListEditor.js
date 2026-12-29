/**
 * tableListEditor.js — Compact list + pop-in editor panel for array/table fields (ESM)
 * Port of Ux7 client/components/tableListEditor.js
 *
 * Replaces inline table editing with a compact list, per-row edit/delete icons,
 * search/filter, client-side pagination, and a full-width editor panel.
 */
import m from 'mithril';
import { am7model } from '../core/model.js';
import { am7view } from '../core/view.js';
import { fieldHelpIcon } from './fieldHelp.js';

function getClient() { return am7model._client; }
function getPage() { return am7model._page; }

// ── Per-field State ─────────────────────────────────────────────────
//
// Editors are tracked per entry (fs.editors: entryId -> { entry, index, instance, mode, snapshot }).
// By default a field allows ONE open editor at a time and locks the other rows while it is open —
// the original behaviour, unchanged for every table form. A form that sets `multiEdit: true` allows any
// number of editors open at once (plus Edit all / Save all / Cancel all). A form that sets
// `expandAll: true` makes every row expandable to a read-only view of ALL its form fields (not only the
// three summary fields), with Expand all / Collapse all — so content can be read and copied without
// opening an editor. Both flags were added 2026-12-26 for prompt-template sections (forms.promptSection).

let fieldStates = {};
let standardFuncs = ['newEntry', 'editEntry', 'checkEntry', 'deleteEntry', 'cancelEntry'];

function isStandardCrudForm(tableForm) {
    if (!tableForm || !tableForm.commands) return true;
    return Object.values(tableForm.commands).every(function(cmd) {
        return standardFuncs.includes(cmd.function) || standardFuncs.includes(cmd.altFunction);
    });
}

function getFieldState(fieldName) {
    if (!fieldStates[fieldName]) {
        fieldStates[fieldName] = {
            filterText: '',
            currentPage: 0,
            pageSize: 20,
            editors: new Map(),
            highlightId: null,
            expandedIds: new Set()
        };
    }
    return fieldStates[fieldName];
}

/** True when opening another editor must be refused: single-edit forms allow one at a time. */
function isLocked(fs, tableForm) {
    return !(tableForm && tableForm.multiEdit) && fs.editors.size > 0;
}

function getEntryId(entry) {
    if (entry.objectId) return entry.objectId;
    if (entry._localId) return entry._localId;
    let page = getPage();
    entry._localId = page ? page.luid() : ('_' + Math.random().toString(36).slice(2));
    return entry._localId;
}

function getSummaryFields(tableForm) {
    let keys = Object.keys(tableForm.fields);
    let nameIdx = keys.indexOf('name');
    if (nameIdx < 0) nameIdx = keys.indexOf('sectionName');
    if (nameIdx > 0) {
        let nm = keys.splice(nameIdx, 1)[0];
        keys.unshift(nm);
    }
    return keys.slice(0, 3);
}

/** Fields shown when a row is expanded: all form fields for expandAll forms, else the summary fields. */
function getExpandFields(tableForm) {
    if (tableForm.expandAll) {
        let keys = getSummaryFields(tableForm);
        Object.keys(tableForm.fields).forEach(function(k) { if (keys.indexOf(k) < 0) keys.push(k); });
        return keys;
    }
    return getSummaryFields(tableForm);
}

function formatSummaryValue(val) {
    if (val === undefined || val === null) return '';
    if (Array.isArray(val)) return val.length + ' items';
    val = '' + val;
    if (val.length > 50) return val.substring(0, 47) + '...';
    return val;
}

function formatExpandedValue(val) {
    if (val === undefined || val === null) return '';
    if (Array.isArray(val)) {
        return val.map(function(v) {
            if (v === null || v === undefined) return '';
            if (typeof v === 'object') {
                try { return JSON.stringify(v, null, 2); } catch(e) { return String(v); }
            }
            return String(v);
        }).join('\n');
    }
    if (typeof val === 'object') {
        try { return JSON.stringify(val, null, 2); } catch(e) { return String(val); }
    }
    return '' + val;
}

function hasLongValue(entry, summaryFields) {
    for (let i = 0; i < summaryFields.length; i++) {
        let v = entry[summaryFields[i]];
        if (v === undefined || v === null) continue;
        if (Array.isArray(v) && v.length > 0) return true;
        if (typeof v === 'object') return true;
        let s = '' + v;
        if (s.length > 50 || s.indexOf('\n') !== -1) return true;
    }
    return false;
}

// ── Data Access ─────────────────────────────────────────────────────

function getValues(ctx) {
    let name = ctx.useName;
    let field = ctx.field;
    let entity = ctx.entity;

    // Load via the field's function whenever one is defined (not only for `foreign` fields) — e.g. the
    // virtual auth.role.members field uses objectMembers.
    if (field.function && ctx.objectPage && ctx.objectPage[field.function]) {
        if (ctx.foreignData && ctx.foreignData[name]) {
            return ctx.foreignData[name];
        }
        ctx.objectPage[field.function](name, field).then(function(data) {
            if (ctx.foreignData) ctx.foreignData[name] = data;
            m.redraw();
        });
        return null;
    }
    if (field.foreign) {
        if (ctx.foreignData && ctx.foreignData[name]) {
            return ctx.foreignData[name];
        }
        return null;
    }

    // Referenced fields (e.g., attributes): getFull doesn't populate them.
    // Re-query with explicit field request, cache in foreignData.
    if (field.referenced && entity && entity.objectId) {
        let cacheKey = '_ref_' + name;
        if (ctx.foreignData && ctx.foreignData[cacheKey] !== undefined) {
            return ctx.foreignData[cacheKey];
        }
        if (ctx.foreignData) {
            ctx.foreignData[cacheKey] = null;
            let entityType = entity[am7model.jsonModelKey];
            let q = getClient().newQuery(entityType);
            q.field('objectId', entity.objectId);
            q.entity.request = ['id', 'objectId', name];
            getPage().search(q).then(function(qr) {
                if (qr && qr.results && qr.results.length && Array.isArray(qr.results[0][name])) {
                    ctx.foreignData[cacheKey] = qr.results[0][name];
                    // Also set on entity so prepareInstance sees it
                    entity[name] = ctx.foreignData[cacheKey];
                } else {
                    ctx.foreignData[cacheKey] = [];
                }
                m.redraw();
            }).catch(function() { ctx.foreignData[cacheKey] = []; m.redraw(); });
        }
        return null;
    }

    if (ctx.inst && ctx.inst.api[name]) return ctx.inst.api[name]();
    if (field.parentProperty && entity[field.parentProperty]) {
        return entity[field.parentProperty][name];
    }
    return entity ? entity[name] : null;
}

function resolveTableType(ctx) {
    let tableType = ctx.field.baseModel;
    if (tableType === '$self') {
        tableType = ctx.entity[am7model.jsonModelKey];
    }
    else if (tableType === '$flex' && ctx.field && ctx.field.foreignType && ctx.entity) {
        // $flex participant type is discriminated by the entity's foreignType attribute (e.g. auth.role/
        // auth.group `type` = USER/ACCOUNT/PERSON). Resolve to a real model (USER → system.user) so the
        // member list/picker queries a known type — otherwise the server receives "$flex" and NPEs on
        // ModelSchema.getFields(). Mirrors renderEditorPanel's typeToModel(entity[foreignType]) resolution.
        let resolved = am7view.typeToModel(ctx.entity[ctx.field.foreignType]);
        if (resolved && am7model.getModel(resolved)) {
            tableType = resolved;
        }
    }
    return tableType;
}

// ── Search + Pagination ─────────────────────────────────────────────

function getFilteredItems(items, fs) {
    if (!fs.filterText || !fs.filterText.trim()) return items;
    let ft = fs.filterText.toLowerCase().trim();
    return items.filter(function(item) {
        return Object.keys(item).some(function(k) {
            if (k.startsWith('_') || k === am7model.jsonModelKey) return false;
            let v = item[k];
            if (v === null || v === undefined) return false;
            return ('' + v).toLowerCase().indexOf(ft) >= 0;
        });
    });
}

function getPagedItems(items, fs) {
    if (items.length <= fs.pageSize) return items;
    let start = fs.currentPage * fs.pageSize;
    return items.slice(start, start + fs.pageSize);
}

function renderPagination(filteredItems, fs) {
    let page = getPage();
    let totalPages = Math.ceil(filteredItems.length / fs.pageSize);
    if (totalPages <= 1) return '';

    return m("div", { class: "flex items-center justify-between px-2 py-1 text-xs text-gray-500 dark:text-gray-400" }, [
        m("span", "Page " + (fs.currentPage + 1) + " of " + totalPages + " (" + filteredItems.length + " items)"),
        m("div", { class: "flex gap-1" }, [
            m("button", {
                class: "p-0.5 rounded hover:bg-gray-200 dark:hover:bg-gray-700" + (fs.currentPage > 0 ? "" : " opacity-30 pointer-events-none"),
                onclick: function() { if (fs.currentPage > 0) { fs.currentPage--; m.redraw(); } }
            }, m("span", { class: "material-symbols-outlined", style: "font-size:16px" }, "chevron_left")),
            m("button", {
                class: "p-0.5 rounded hover:bg-gray-200 dark:hover:bg-gray-700" + (fs.currentPage < totalPages - 1 ? "" : " opacity-30 pointer-events-none"),
                onclick: function() { if (fs.currentPage < totalPages - 1) { fs.currentPage++; m.redraw(); } }
            }, m("span", { class: "material-symbols-outlined", style: "font-size:16px" }, "chevron_right"))
        ])
    ]);
}

// ── Editor Operations ───────────────────────────────────────────────

function snapshotEntry(entry) {
    try { return JSON.parse(JSON.stringify(entry)); } catch(e) { return null; }
}

function openEditor(fs, entry, index, ctx) {
    let tableForm = ctx.fieldView.form;
    let id = getEntryId(entry);
    if (fs.editors.has(id) || isLocked(fs, tableForm)) return;
    // Ensure schema is set on the entry (list serialization may strip it after first item)
    if (!entry[am7model.jsonModelKey]) {
        let tableType = resolveTableType(ctx);
        if (tableType) entry[am7model.jsonModelKey] = tableType;
    }
    fs.editors.set(id, {
        entry: entry,
        index: index,
        instance: am7model.prepareInstance(entry, tableForm),
        mode: 'editing',
        // textlist fields write to the entry as you type, so Cancel restores from this copy.
        snapshot: snapshotEntry(entry)
    });
    fs.highlightId = id;
    m.redraw();
}

function openNewEditor(fs, ctx) {
    let name = ctx.useName;
    let entity = ctx.entity;
    let tableType = resolveTableType(ctx);
    let tableForm = ctx.fieldView.form;
    let am7client = getClient();
    let page = getPage();

    if (isLocked(fs, tableForm)) return;
    if (!entity || !entity[am7model.jsonModelKey]) {
        console.error("Entity not available");
        return;
    }

    let mf = am7model.getModelField(entity[am7model.jsonModelKey], name);
    if (!mf) {
        console.error("Object does not define '" + name + "'");
        return;
    }

    let ne;
    if (name === 'attributes') {
        ne = am7client.newAttribute("", "");
    } else {
        ne = am7model.newPrimitive(mf.baseModel || tableType);
    }
    ne._localId = page ? page.luid() : ('_' + Math.random().toString(36).slice(2));

    if (!entity[name]) entity[name] = [];
    entity[name].push(ne);
    if (ctx.inst && !ctx.inst.changes.includes(name)) ctx.inst.changes.push(name);

    fs.editors.set(ne._localId, {
        entry: ne,
        index: entity[name].length - 1,
        instance: am7model.prepareInstance(ne, tableForm),
        mode: 'creating',
        snapshot: null
    });
    fs.highlightId = ne._localId;
    m.redraw();
}

function closeEditor(fs, id) {
    fs.editors.delete(id);
    if (fs.highlightId === id) fs.highlightId = null;
    m.redraw();
}

function cancelEditor(fs, id, ctx) {
    let ed = fs.editors.get(id);
    if (!ed) return;
    let name = ctx.useName;
    let entity = ctx.entity;
    if (ed.mode === 'creating') {
        // Look the entry up again: with several editors open, an earlier removal can shift indexes.
        if (entity && entity[name]) {
            let i = entity[name].indexOf(ed.entry);
            if (i > -1) entity[name].splice(i, 1);
        }
    } else if (ed.snapshot) {
        Object.keys(ed.entry).forEach(function(k) { if (!(k in ed.snapshot)) delete ed.entry[k]; });
        Object.assign(ed.entry, ed.snapshot);
    }
    closeEditor(fs, id);
}

function extractEditorValues(id, ed, tableForm, tableType) {
    let entry = ed.entry;
    let einst = ed.instance;

    Object.keys(tableForm.fields).forEach(function(fk) {
        let tableFieldView = tableForm.fields[fk];
        let tableField = tableFieldView.field || am7model.getModelField(tableType, fk);
        if (!tableField) return;

        let inputName = fk + "-tle-" + (id || 'new');
        let e = document.querySelector("[name='" + inputName + "']");
        if (!e) return;
        if (tableField.virtual) return;

        let useType = tableField.type;
        if (useType === 'flex' && entry.valueType) {
            useType = entry.valueType.toLowerCase();
        }

        switch (useType) {
            case 'boolean':
                entry[fk] = (e.value.match(/^true$/gi) != null);
                break;
            case 'int':
                entry[fk] = parseInt(e.value);
                break;
            case 'double':
            case 'long':
                entry[fk] = parseFloat(e.value);
                break;
            case 'enum':
            case 'string':
                entry[fk] = e.value;
                break;
            case 'list':
            case 'array':
                if (einst && einst.api && einst.api[fk]) {
                    einst.api[fk](e.value);
                }
                break;
            default:
                if (e.value !== undefined) entry[fk] = e.value;
                break;
        }
    });
}

function persistEntry(ctx, tableType, entry, tableForm) {
    let name = ctx.useName;
    let entity = ctx.entity;
    let am7client = getClient();
    let formName = tableType.substring(tableType.lastIndexOf(".") + 1);
    let fieldView = am7model.forms[formName];
    let parentField = am7model.getModelField(entity[am7model.jsonModelKey], name);
    let aP = [];

    if ((parentField?.foreign || parentField?.referenced) && !fieldView?.standardUpdate && am7model.hasIdentity(entity)) {
        if (entry.objectId) {
            aP.push(am7client.patch(entry));
        } else {
            entry[am7model.jsonModelKey] = tableType;
            if (am7model.inherits(tableType, "common.reference")) {
                entry.referenceId = entity.id;
                entry.referenceModel = entity[am7model.jsonModelKey];
            }
            aP.push(am7client.create(tableType, entry));
        }
    }
    else if ((!parentField?.foreign && !parentField?.referenced) || fieldView?.standardUpdate) {
        if (ctx.inst) ctx.inst.change(name);
    }

    return Promise.all(aP);
}

function saveEntry(fs, id, ctx) {
    let ed = fs.editors.get(id);
    if (!ed) return Promise.resolve();
    let tableType = resolveTableType(ctx);
    let tableForm = ctx.fieldView.form;
    extractEditorValues(id, ed, tableForm, tableType);
    return persistEntry(ctx, tableType, ed.entry, tableForm).then(function() {
        closeEditor(fs, id);
    });
}

function saveAll(fs, ctx) {
    let ids = Array.from(fs.editors.keys());
    // Sequential: each save reads its own inputs from the DOM, and persistEntry may hit the server.
    return ids.reduce(function(p, id) { return p.then(function() { return saveEntry(fs, id, ctx); }); }, Promise.resolve());
}

function cancelAll(fs, ctx) {
    Array.from(fs.editors.keys()).forEach(function(id) { cancelEditor(fs, id, ctx); });
}

function editAll(fs, items, ctx) {
    items.forEach(function(entry) { openEditor(fs, entry, items.indexOf(entry), ctx); });
}

function deleteEntryDirect(fs, entry, index, ctx) {
    let name = ctx.useName;
    let entity = ctx.entity;
    let page = getPage();
    let aP = [];

    // Close the editor if deleting the entry being edited
    let id = getEntryId(entry);
    if (fs.editors.has(id)) {
        fs.editors.delete(id);
        if (fs.highlightId === id) fs.highlightId = null;
    }

    if (name === 'controls') {
        let model = page.context();
        if (model.controls && model.controls[entity.objectId]) {
            let ctl = model.controls[entity.objectId][index];
            delete model.controls[entity.objectId][index];
            if (ctl && ctl.objectId) {
                aP.push(new Promise(function(res) {
                    getClient().delete("CONTROL", ctl.objectId, function() { res(); });
                }));
            }
        }
    } else {
        // Generic array-based delete
        if (entity[name]) {
            entity[name] = entity[name].filter(function(a, i) {
                return i !== index;
            });
        }
        if (entry && am7model.hasIdentity(entry)) {
            aP.push(page.deleteObject(entry[am7model.jsonModelKey], entry.objectId));
        } else if (ctx.inst) {
            ctx.inst.change(name);
        }
    }

    return Promise.all(aP).then(function() {
        m.redraw();
    });
}

// ── Rendering ───────────────────────────────────────────────────────

function iconButton(icon, title, onclick, extraClass, attrs) {
    return m("button", Object.assign({
        class: "p-0.5 rounded hover:bg-gray-200 dark:hover:bg-gray-700 text-gray-400 hover:text-gray-600 dark:hover:text-gray-300" + (extraClass || ""),
        title: title,
        onclick: onclick
    }, attrs || {}), m("span", { class: "material-symbols-outlined", style: "font-size:16px" }, icon));
}

function renderListRow(entry, index, fs, tableForm, ctx) {
    let entryId = getEntryId(entry);
    let isHighlighted = (fs.highlightId === entryId);
    let isEditing = fs.editors.has(entryId);
    let isExpanded = !isEditing && fs.expandedIds && fs.expandedIds.has(entryId);
    let summaryFields = getSummaryFields(tableForm);
    let cmds = tableForm.commands || {};
    let hasEdit = !!cmds.edit;
    let hasDelete = !!cmds.delete;
    let canExpand = !isEditing && (tableForm.expandAll || hasLongValue(entry, summaryFields));
    let locked = isLocked(fs, tableForm);

    let actions = [];
    if (canExpand) {
        actions.push(iconButton(isExpanded ? "expand_less" : "expand_more", isExpanded ? "Collapse" : "Expand", function(e) {
            e.stopPropagation();
            if (!fs.expandedIds) fs.expandedIds = new Set();
            if (isExpanded) fs.expandedIds.delete(entryId);
            else fs.expandedIds.add(entryId);
            m.redraw();
        }, "", { "data-testid": "tle-expand" }));
    }
    if (hasEdit && !isEditing) {
        actions.push(iconButton("edit", "Edit", function(e) {
            e.stopPropagation();
            if (locked) return;
            openEditor(fs, entry, index, ctx);
        }, locked ? " opacity-30 pointer-events-none" : "", { "data-testid": "tle-edit" }));
    }
    if (hasDelete) {
        actions.push(m("button", {
            class: "p-0.5 rounded hover:bg-red-100 dark:hover:bg-red-900/30 text-gray-400 hover:text-red-500",
            title: "Delete",
            onclick: function(e) {
                e.stopPropagation();
                if (locked && !isEditing) return;
                deleteEntryDirect(fs, entry, index, ctx);
            }
        }, m("span", { class: "material-symbols-outlined", style: "font-size:16px" }, "delete")));
    }

    let contentNode;
    if (isExpanded) {
        let blocks = getExpandFields(tableForm).map(function(fk) {
            let val = formatExpandedValue(entry[fk]);
            if (!val) return null;
            let label = (tableForm.fields[fk] && tableForm.fields[fk].label) || fk;
            return m("div", { class: "mb-1.5 last:mb-0" }, [
                m("div", { class: "text-xs font-medium text-gray-500 dark:text-gray-400 mb-0.5" }, label),
                m("div", { class: "text-sm text-gray-800 dark:text-gray-200 whitespace-pre-wrap break-words leading-snug" + (tableForm.expandAll ? " select-text cursor-text font-mono" : "") }, val)
            ]);
        }).filter(function(b) { return b !== null; });
        contentNode = m("div", {
            class: "flex-1 min-w-0",
            "data-testid": "tle-expanded",
            // expandAll content is for reading/copying: selecting text must not toggle the row or
            // (double-click to select a word) open the editor.
            onclick: tableForm.expandAll ? function(e) { e.stopPropagation(); } : undefined,
            ondblclick: tableForm.expandAll ? function(e) { e.stopPropagation(); } : undefined
        }, blocks.length ? blocks : m("span", { class: "text-sm italic text-gray-400" }, "(empty)"));
    } else {
        let summaryParts = summaryFields.map(function(fk) {
            return formatSummaryValue(entry[fk]);
        }).filter(function(v) { return v.length > 0; });
        let summaryText = summaryParts.join(' \u00b7 ');
        contentNode = m("span", { class: "text-sm text-gray-700 dark:text-gray-300 truncate flex-1" }, summaryText || "(empty)");
    }

    return m("div", {
        class: "flex items-start justify-between px-2 py-1.5 border-b border-gray-100 dark:border-gray-700/50 cursor-pointer hover:bg-gray-50 dark:hover:bg-gray-800/50"
            + (isHighlighted ? " bg-blue-50 dark:bg-blue-900/20" : ""),
        "data-testid": "tle-row",
        ondblclick: function(e) {
            e.preventDefault();
            if (!hasEdit || locked || isEditing) return;
            openEditor(fs, entry, index, ctx);
        },
        onclick: function() {
            if (locked) return;
            fs.highlightId = (fs.highlightId === entryId) ? null : entryId;
            m.redraw();
        }
    }, [
        contentNode,
        actions.length ? m("span", { class: "flex gap-0.5 shrink-0 ml-2 mt-0.5" }, actions) : null
    ]);
}

function renderEditorPanel(fs, id, tableForm, tableType, ctx) {
    let ed = fs.editors.get(id);
    if (!ed || !ed.entry) {
        return null;
    }

    let entry = ed.entry;
    let formFields = [];

    Object.keys(tableForm.fields).forEach(function(fk) {
        let tableFieldView = tableForm.fields[fk];
        let tableField = tableFieldView.field || am7model.getModelField(tableType, fk);
        if (!tableField && ctx.field.foreignType && ctx.entity[ctx.field.foreignType]) {
            tableField = am7model.getModelField(tableType, fk, am7view.typeToModel(ctx.entity[ctx.field.foreignType]));
        }
        if (!tableField) return;

        let layout = tableFieldView.layout || "full";
        let layoutClass = layout === "half" ? "col-span-3"
            : layout === "third" ? "col-span-2"
            : layout === "two-thirds" ? "col-span-4"
            : "col-span-6";

        let fieldLabel = tableFieldView.label || tableField.label || fk;
        let inputName = fk + "-tle-" + (id || 'new');

        let fieldContent;
        if (tableFieldView.format === 'textlist') {
            // Direct textarea rendering for textlist fields (list<string> displayed as multiline text)
            let val = entry[fk];
            let lineCount = Array.isArray(val) ? val.length : 0;
            if (Array.isArray(val)) val = val.join('\n');
            else if (val === undefined || val === null) val = '';
            fieldContent = m("textarea", {
                class: "w-full px-2 py-1 text-sm border border-gray-300 dark:border-gray-600 rounded bg-white dark:bg-gray-800 text-gray-900 dark:text-gray-100" + (tableForm.expandAll ? " font-mono" : ""),
                name: inputName,
                rows: tableForm.expandAll ? Math.min(30, Math.max(6, lineCount + 1)) : 6,
                value: val,
                oninput: function(e) { entry[fk] = e.target.value.split('\n'); }
            });
        } else if (ctx.modelField) {
            let cv = ed.instance;
            let defVal = (cv && cv.api && cv.api[fk]) ? cv.api[fk]() : entry[fk];
            fieldContent = ctx.modelField(fk, tableFieldView, tableField, inputName, defVal, true, entry, tableForm);
        } else {
            // Fallback: simple text input
            let val = entry[fk];
            if (val === undefined || val === null) val = '';
            if (Array.isArray(val)) val = val.join('\n');
            fieldContent = m("input", {
                class: "w-full px-2 py-1 text-sm border border-gray-300 dark:border-gray-600 rounded bg-white dark:bg-gray-800 text-gray-900 dark:text-gray-100",
                name: inputName,
                type: "text",
                value: '' + val
            });
        }

        formFields.push(m("div", { class: layoutClass }, [
            m("label", { class: "block text-xs font-medium text-gray-500 dark:text-gray-400 mb-0.5", for: inputName }, [fieldLabel, fieldHelpIcon(tableFieldView, fk)]),
            fieldContent
        ]));
    });

    return m("div", {
        class: "border border-blue-200 dark:border-blue-800 rounded-b bg-blue-50/30 dark:bg-blue-900/10 p-3 mb-1",
        "data-testid": "tle-editor"
    }, [
        m("div", { class: "grid grid-cols-6 gap-2" }, formFields),
        m("div", { class: "flex gap-2 mt-2 pt-2 border-t border-gray-200 dark:border-gray-700" }, [
            m("button", {
                class: "inline-flex items-center gap-1 px-3 py-1 text-xs font-medium text-white bg-blue-600 hover:bg-blue-700 rounded",
                "data-testid": "tle-save",
                onclick: function() { saveEntry(fs, id, ctx); }
            }, [
                m("span", { class: "material-symbols-outlined", style: "font-size:14px" }, "check"),
                "Save"
            ]),
            m("button", {
                class: "inline-flex items-center gap-1 px-3 py-1 text-xs font-medium text-gray-600 dark:text-gray-300 bg-gray-200 dark:bg-gray-700 hover:bg-gray-300 dark:hover:bg-gray-600 rounded",
                "data-testid": "tle-cancel",
                onclick: function() { cancelEditor(fs, id, ctx); }
            }, [
                m("span", { class: "material-symbols-outlined", style: "font-size:14px" }, "close"),
                "Cancel"
            ])
        ])
    ]);
}

function textButton(icon, label, onclick, testid) {
    return m("button", {
        class: "inline-flex items-center gap-0.5 px-1.5 py-0.5 text-xs rounded text-gray-500 hover:text-gray-700 hover:bg-gray-200 dark:text-gray-400 dark:hover:text-gray-200 dark:hover:bg-gray-700",
        title: label,
        "data-testid": testid,
        onclick: onclick
    }, [m("span", { class: "material-symbols-outlined", style: "font-size:14px" }, icon), label]);
}

function renderToolbar(fs, items, ctx, hidden) {
    if (hidden) return null;

    let tableForm = ctx.fieldView && ctx.fieldView.form;
    let hasCommands = tableForm && tableForm.commands;
    let hasNew = hasCommands && tableForm.commands.new;
    let hasEdit = hasCommands && tableForm.commands.edit;
    let totalCount = items ? items.length : 0;
    let locked = isLocked(fs, tableForm);

    let toolbarItems = [];

    if (hasNew) {
        toolbarItems.push(m("button", {
            class: "p-1 rounded hover:bg-gray-200 dark:hover:bg-gray-700 text-gray-500 hover:text-gray-700 dark:hover:text-gray-300"
                + (locked ? " opacity-30 pointer-events-none" : ""),
            title: "Add new",
            onclick: function() {
                if (locked) return;
                openNewEditor(fs, ctx);
            }
        }, m("span", { class: "material-symbols-outlined", style: "font-size:18px" }, "add")));
    }

    if (totalCount >= 10) {
        toolbarItems.push(m("input", {
            class: "flex-1 px-2 py-1 text-xs border border-gray-300 dark:border-gray-600 rounded bg-white dark:bg-gray-800 text-gray-900 dark:text-gray-100",
            type: "text",
            placeholder: "Filter...",
            value: fs.filterText,
            oninput: function(e) {
                fs.filterText = e.target.value;
                fs.currentPage = 0;
                m.redraw();
            }
        }));
    }

    if (tableForm && tableForm.expandAll && totalCount > 0) {
        let allExpanded = items.every(function(it) { return fs.expandedIds.has(getEntryId(it)); });
        toolbarItems.push(allExpanded
            ? textButton("unfold_less", "Collapse all", function() { fs.expandedIds.clear(); m.redraw(); }, "tle-collapse-all")
            : textButton("unfold_more", "Expand all", function() { items.forEach(function(it) { fs.expandedIds.add(getEntryId(it)); }); m.redraw(); }, "tle-expand-all"));
    }
    if (tableForm && tableForm.multiEdit && hasEdit && totalCount > 0 && fs.editors.size < totalCount) {
        toolbarItems.push(textButton("edit_note", "Edit all", function() { editAll(fs, items, ctx); m.redraw(); }, "tle-edit-all"));
    }
    if (tableForm && tableForm.multiEdit && fs.editors.size > 1) {
        toolbarItems.push(textButton("done_all", "Save all", function() { saveAll(fs, ctx); }, "tle-save-all"));
        toolbarItems.push(textButton("close", "Cancel all", function() { cancelAll(fs, ctx); }, "tle-cancel-all"));
    }

    if (totalCount > 0) {
        toolbarItems.push(m("span", { class: "text-xs text-gray-400 dark:text-gray-500 whitespace-nowrap ml-auto" },
            totalCount + " item" + (totalCount !== 1 ? "s" : "")
            + (fs.editors.size > 1 ? " \u00b7 " + fs.editors.size + " editing" : "")
        ));
    }

    return m("div", { class: "flex items-center gap-2 px-2 py-1 border-b border-gray-200 dark:border-gray-700" }, toolbarItems);
}

// ── Main Render ─────────────────────────────────────────────────────

function render(ctx) {
    let name = ctx.useName;
    let field = ctx.field;
    let fieldView = ctx.fieldView;
    let entity = ctx.entity;
    let hidden = !ctx.show;

    if (!entity || !field || !field.baseModel || !fieldView || !fieldView.form) {
        return [];
    }

    let tableType = resolveTableType(ctx);
    let tableForm = fieldView.form;
    let fs = getFieldState(name);

    // Reset state if entity changed (navigated to different object)
    let entityKey = entity.objectId || entity._localId || entity.id;
    if (fs._entityKey && fs._entityKey !== entityKey) {
        fieldStates[name] = null;
        fs = getFieldState(name);
    }
    fs._entityKey = entityKey;

    let items = getValues(ctx);
    if (items === null) {
        return [m("div", { class: "rounded border border-gray-200 dark:border-gray-700" },
            m("div", { class: "px-3 py-2 text-sm text-gray-400" }, "Loading...")
        )];
    }
    if (!items) items = [];
    // Restore schema on list items (list serialization may strip after first)
    if (items.length > 0 && tableType) {
        for (let i = 0; i < items.length; i++) {
            if (items[i] && !items[i][am7model.jsonModelKey]) {
                items[i][am7model.jsonModelKey] = tableType;
            }
        }
    }

    let filtered = getFilteredItems(items, fs);
    let paged = getPagedItems(filtered, fs);

    let totalPages = Math.ceil(filtered.length / fs.pageSize);
    if (totalPages > 0 && fs.currentPage >= totalPages) {
        fs.currentPage = totalPages - 1;
    }

    // Build list rows, inject each open editor panel after its row
    let listRows = [];
    let shownIds = new Set();
    if (paged.length === 0) {
        listRows.push(m("div", { class: "px-3 py-2 text-sm text-gray-400 italic" },
            fs.filterText ? "No matching items" : "No items"
        ));
    } else {
        paged.forEach(function(entry, pageIdx) {
            let realIndex = items.indexOf(entry);
            let id = getEntryId(entry);
            listRows.push(renderListRow(entry, realIndex, fs, tableForm, ctx));
            if (fs.editors.has(id)) {
                shownIds.add(id);
                listRows.push(renderEditorPanel(fs, id, tableForm, tableType, ctx));
            }
        });
    }

    let parts = [];
    parts.push(renderToolbar(fs, items, ctx, hidden));
    if (!hidden) {
        parts.push(m("div", { class: "max-h-[60vh] overflow-y-auto" }, listRows));
        parts.push(renderPagination(filtered, fs));
        // New entry editors go after the list if not already inline
        fs.editors.forEach(function(ed, id) {
            if (ed.mode === 'creating' && !shownIds.has(id)) {
                parts.push(renderEditorPanel(fs, id, tableForm, tableType, ctx));
            }
        });
    }

    return [m("div", { class: "rounded border border-gray-200 dark:border-gray-700 bg-white dark:bg-gray-900" }, parts)];
}

// ── Export ───────────────────────────────────────────────────────────

const tableListEditor = {
    isStandardCrud: isStandardCrudForm,
    resetState: function(fieldName) {
        if (fieldName) delete fieldStates[fieldName];
        else fieldStates = {};
    },
    render
};

export { tableListEditor };
export default tableListEditor;
