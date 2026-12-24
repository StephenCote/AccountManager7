import m from 'mithril';
import { am7model } from './model.js';

    function getDefaultValuesForField(field) {
        let v = [];
        switch (field.type) {
            case "list":
                v = field.limit || [];
                break;
            case "enum":
                if (field.filter) v = field.enum.filter((v) => v.match(field.filter));
                else if (field.baseClass) {
                    let jsName = field.baseClass.substring(field.baseClass.lastIndexOf(".") + 1);
                    v = am7model.enums[jsName.substring(0, 1).toLowerCase() + jsName.substring(1)];
                }
                else v = field.enum;

                break;
            default:
                // console.warn("Unhandled type", field.type);
                break;
        }
        return v;
    }


    function getFormatForType(type) {
        let format = "text";
        switch (type) {
            case "list":
            case "enum":
                format = "select";
                break;
            case "zonetime":
            case "timestamp":
            case "datetime":
                format = "datetime-local";
                break;
            case "boolean":
                format = "checkbox";
                break;
            default:
                /// console.log("Default " + type + " to " + format);
                break;
        }
        return format;
    }

    function getActionView(fld, inst) {
        let a = inst.form.commands[fld];
        return m("div", [
            m("button", {
                class: "page-dialog-button",
                onclick: function () {
                    inst.action(a.action);
                }
            }, [
                m("span", {
                    class: "material-symbols-outlined material-symbols-outlined-white md-18 mr-4"
                }, [a.icon]),
                m("span", {
                    class: ""
                }, [a.label]),
            ])
        ])
    }

    function getValidationErrorLabel(txt){
        return m("span", {class: "p-1 block text-sm rounded bg-red-400"}, txt)
    }

    function getFieldView(fld, inst) {
        let f = inst.field(fld);
        let ff = inst.formField(fld);
        if(ff && ff.hide){
            return m("span", "");
        }
        let annot = "";
        if(inst.validationErrors[fld]){
            annot = getValidationErrorLabel(inst.validationErrors[fld]);
        }
        let fieldEl = f ? getField(fld, inst) : m("span", { class: "bold" }, "Invalid field: " + fld);
        // Inline layout for boolean (toggle) fields
        let type = ff ? (ff.format || ff.type || "text") : "text";
        if(type === "boolean"){
            return m("div", { class: "field-inline" }, [
                m("label", { class: "field-label", for: fld }, inst.label(fld)),
                fieldEl,
                annot
            ]);
        }
        return m("div", [
            m("label", {
                class: "field-label",
                for: fld
            }, [
                inst.label(fld)
            ]),
            fieldEl,
            annot
        ]);
    }
    function getField(fld, inst) {
        let props = {
            oninput: inst.handleChange(fld),
            placeholder: inst.placeholder(fld),
            name: fld,
            id: fld
        };
        let fprops = inst.viewProperties(fld);
        if (fprops) {
            props = Object.assign(fprops, props);
        }
        let defVal;
        if (inst.api[fld]) {
            defVal = inst.api[fld]();
        }

        let type = inst.formField(fld, "format") || inst.formField(fld, "type") || "text";
        let ff = inst.formField(fld);
        let cls = "text-field-full";
        let useType = type;

        // Apply required/readonly classes
        let extraCls = "";
        if(ff && ff.required) extraCls += " field-required";
        if(ff && ff.readonly) extraCls += " field-readonly";

        if (type == "list") {
            let ofld = inst.formField(fld, "limit") || inst.formField(fld, "values") || [];
            if(inst.field(fld).type == "list" && ofld.length == 0 && defVal instanceof Array){
                ofld = defVal;
            }
            return m("select", { onchange: inst.handleChange(fld), class: "select-field-full" + extraCls,
                disabled: ff && ff.readonly, id: fld },
                ofld.map((o, i) => m("option", { value: o, selected: (o == inst.api[fld]()) }, o)),
            );
        }
        if (type == "boolean") {
            // Toggle switch
            let checked = !!defVal;
            return m("label", {
                class: "toggle-field" + (checked ? " active" : ""),
                onclick: function(e) {
                    if(ff && ff.readonly) return;
                    e.preventDefault();
                    let handler = inst.handleChange(fld);
                    handler({ target: { type: "checkbox", checked: !checked, name: fld } });
                }
            }, [
                m("input", {
                    type: "checkbox",
                    name: fld,
                    checked: checked,
                    class: "sr-only",
                    readonly: ff && ff.readonly
                }),
                m("span", { class: "toggle-knob" })
            ]);
        }
        if (type == "textarea") {
            return m("textarea", Object.assign({
                class: "textarea-auto" + extraCls,
                value: defVal,
                readonly: ff && ff.readonly,
                rows: 2,
                oncreate: function(vnode) {
                    autoResize(vnode.dom);
                },
                oninput: function(e) {
                    autoResize(e.target);
                    let handler = inst.handleChange(fld);
                    handler(e);
                }
            }, props));
        }
        let iprops = {
            class: cls + extraCls,
            type: useType,
            value: defVal,
            readonly: ff && ff.readonly
        };
        return m("input", Object.assign(iprops, props));
    }

    let _resizeRaf = 0;
    function autoResize(el) {
        if(!el) return;
        if (_resizeRaf) cancelAnimationFrame(_resizeRaf);
        _resizeRaf = requestAnimationFrame(() => {
            _resizeRaf = 0;
            el.style.height = 'auto';
            el.style.height = Math.min(el.scrollHeight, 200) + 'px';
        });
    }

    function form(inst) {

        let vf = inst.form;

        let el = Array.from(Object.entries(vf.fields).map(([k, f]) => {
            let x = inst.design(k);
            if (!x) {
                x = getFieldView(k, inst);
            }
            return [k, x];
        }), ([key, value]) => value);
        let el2 = Array.from(Object.entries(vf.commands || {}).map(([k, c]) => {
            return [k, getActionView(k, inst)];
        }), ([key, value]) => value);
        el.push(...el2);

        let v = [m("h3", {
            class: "box-title"
        }, [
            icon(inst),
            label(inst)
        ]),
        m("div", {
            class: "mt-4"
        },
            el
        )
        ];
        return v;
    }

    function icon(v) {
        if (v.icon()) {
            return m("span", {
                class: "material-symbols-outlined mr-4"
            }, [v.icon()]);
        }
        return "";
    }
    function label(v) {
        if (v.label()) {
            return m("span", {}, [v.label()]);
        }
        return "";
    }

    let basePath = "~";

    function getBasePathByType(s) {
        let m = am7model.getModel(s);
        if (!m || !m.group) return basePath;
        return basePath + "/" + m.group;
    }
    let worldView = {
        "Population": "olio.charPerson",
        "Characters": "olio.charPerson",
        "Universes": "olio.world",
        "Worlds": "olio.world"
    }
    function getTypeByPath(sPath) {
        let subPath = sPath.substring(sPath.lastIndexOf("/") + 1);
        let outT;
        let aP = am7model.models.filter(m => m.group && m.group == subPath);
        if (aP.length) outT = aP[0].name;
        if (!outT && worldView[subPath]) {
            outT = worldView[subPath];
        }
        return outT;
    }

    function getPathForType(type) {
        let path = getBasePathByType(type);
        if (path != null && am7model._page?.user) path = path.replace(/^~/, am7model._page.user.homeDirectory.path);
        return path;
    }

    function viewQuery(inst) {
        if (typeof inst == "string") inst = am7model.newInstance(inst);
        let q = am7model._client.newQuery(inst.model.name);
        q.entity.request = getViewFields(inst);

        let oidf = inst.fields.filter(f => f.name == "objectId");
        let idf = inst.fields.filter(f => f.name == "id");
        let id;
        if (oidf.length) {
            id = oidf[0];
        }
        else if (idf.length) {
            id = idf[0];
        }
        let idv;
        if (id && inst.api[id.name] && (idv = inst.api[id.name]()) && idv != null) {
            q.field(id.name, inst.api[id.name]());
        }
        /*
        if(page.user){
            q.field("organizationId", page.user.organizationId);
        }
        */
        return q;
    }

    function getViewFields(inst) {
        if (typeof inst == "string") inst = am7model.newInstance(inst);
        return getFormFieldNames(inst.model.name, inst.form);
    }

    function getFormFieldNames(model, form) {
        let a = [];
        if (!form || !form.fields) return a;
        a = Object.keys(form.fields).filter(f => {
            let mf = am7model.getModelField(model, f);
            return (mf && !mf.ephemeral);
        }).map(k => k);
        if (form.query) a.push(...form.query);

        /// Include query hints from model and all inherited models
        a.push(...am7model.queryFields(model));

        if (am7model.inherits(model, "system.primaryKey")) {
            a.push("id");
        }

        if (form.forms) {
            form.forms.forEach(f => {
                a.push(...getFormFieldNames(model, am7model.forms[f]));
            });
        }
        return a.filter((v, i, z) => z.indexOf(v) == i);
    }

    function getFormField(form, name) {
        let field;
        if (form) {
            field = form.fields ? form.fields[name] : undefined;
            if (!field) {
                let ff = (form.forms || []);
                for (let fo in ff) {
                    let f = ff[fo];
                    let subForm = am7model.forms[f];
                    if (subForm && subForm.fields) {
                        field = subForm.fields[name];
                        if (field) {
                            break;
                        }
                    }
                };
            }
        }
        return field;
    }

    function typeToModel(type) {
        let ot = type;
        if (!type) {
            return type;
        }
        switch (type.toLowerCase()) {
            case "account":
                ot = "identity.account";
                break;
            case "user":
                ot = "system.user";
                break;
            case "person":
                ot = "identity.person";
                break;
            case "unknown":
                ot = "common.nameId";
                break;
        }
        return ot;
    }

    /// Type-driven pickers (Ux7 carry-over note, re-checked 2026-10-07; this function is NOT where the type is
    /// resolved — it only applies requiredRoles/requiredAttributes gating):
    /// - A picker whose `pickerType` starts with "." reads the type from the entity at CLICK time
    ///   (views/object.js picker handler: `useEntity[pickerType.slice(1)]`, then am7view.typeToModel). The only
    ///   such pickers are tool.memory `person1`/`person2` (".person1Model"/".person2Model" — stored strings set by
    ///   chat/MemoryPanel.js, not form inputs). Group/role member pickers resolve the same way from the entity's
    ///   `type` enum (components/membership.js). An empty/UNKNOWN type makes the picker a silent no-op.
    /// - The select above (getField, `selected: o == inst.api[fld]()`) never writes a value back: when the entity
    ///   value matches no option the browser shows the first option while the entity keeps its default until the
    ///   user changes the select. So a type-driven picker on the SAME tab as its type select could read the stale
    ///   default. That is why the group/role forms keep `groupmembers`/`rolemembers` on a secondary tab (formDef.js
    ///   `forms.group`/`forms.role` → `forms:[...]`), where `type` has already been committed. Keep that layout;
    ///   do not put a ".<field>"-typed picker beside its own type select.
    function showField(inst, ref, useName) {
        let show = true;
        let entity = inst?.entity;

        if (ref.requiredRoles) {
            show = false;
            let rctx = am7model._page?.context()?.roles || {};
            ref.requiredRoles.forEach((a, i) => {
                if (rctx[a] === true) show = true;
            });
        }
        if (show && entity && ref.requiredAttributes) {
            let showCount = 0;
            ref.requiredAttributes.forEach((a, i) => {
                let a2 = a;
                let invert = (a2.match(/^!/) != null);
                if (invert) {
                    a2 = a2.replace(/^!/, "");
                }

                let reqVal;
                if (ref.requiredValues) {
                    reqVal = ref.requiredValues[i];
                }
                if (ref.referField) {
                    let mat;
                    if (useName && (mat = useName.match(/(-\d+)$/)) != null) {
                        a2 = a2 + mat[1];
                    }
                    let e = document.querySelector('[name=' + a2 + ']');
                    if (e && e.type == 'checkbox') {
                        if (e.checked || invert) showCount++;
                    }
                    else if (e) {
                        let reqVals = (reqVal ? reqVal.split("|") : [undefined]);
                        let showTotal = 0;
                        reqVals.forEach((v2) => {
                            if (
                                (v2 && e.value == v2)
                                ||
                                (!v2 && e.value)
                            ) {
                                showTotal++;
                            }
                        });
                        if (reqVal) {
                            if (reqVal.indexOf("|") > -1 && showTotal > 0) showCount++;
                            else if (showTotal == reqVals.length) showCount++;
                        }
                        else if (showTotal > 0) {
                            showCount++;
                        }
                    }
                    else {
                        //console.log("Else: " + a2);
                    }
                }
                else if ((reqVal && entity[a2] != reqVal) || (!reqVal && ((!invert && !entity[a2]) || (invert && entity[a2])))) {
                    //console.log("Else...");
                    //show = false;
                }
                else {
                    showCount++;
                }
            });
            show = ref.requiredAttributes.length == showCount;
        }
        /// showWhen(entity, inst): a predicate for conditions requiredAttributes/requiredValues cannot express
        /// (e.g. "one of N names in a given org and group" — forms.connection.enabled). Hidden on a falsy result.
        if (show && typeof ref.showWhen === 'function') {
            show = !!ref.showWhen(entity, inst);
        }
        return show;
    }

    function isBinary(entity, mt){
        let contentType = mt;
        if(contentType || (entity && (contentType = entity.contentType))){
            return (
                !contentType.match(/^text/gi)
                &&
                !contentType.match(/application\/json/)
                &&
                !contentType.match(/javascript$/gi)
            );
        }
        return false;
    }

    let am7view = {
        errorLabel: getValidationErrorLabel,
        form,
        fieldView: getFieldView,
        formField: getFormField,
        viewFields: getViewFields,
        field: getField,
        label,
        icon,
        viewQuery,
        fieldNames: getFormFieldNames,
        path: getBasePathByType,
        pathForType: getPathForType,
        typeByPath: getTypeByPath,
        typeToModel,
        defaultValuesForField: getDefaultValuesForField,
        getFormatForType,
        showField,
        basePath: (s) => {
            if (s) {
                basePath = s;
            }
            return basePath;
        },
        isBinary
    };

export { am7view };
export default am7view;
