/**
 * formFieldRenderers.js — Pluggable field renderer registry for object edit views (ESM)
 * Port of Ux7 client/components/formFieldRenderers.js
 *
 * Each renderer receives a context object (rendererCtx) with:
 *   inst, entity, useEntity, field, fieldView, name, useName, defVal,
 *   fieldClass, disabled, fHandler, show, objectPage
 *
 * Registry API: has(format), render(format, ctx), get(format), register(format, fn)
 */
import m from 'mithril';
import { am7model } from '../core/model.js';
import { am7view } from '../core/view.js';
import { FileUpload } from './fileUpload.js';

let renderers = {};

// ── Helpers ─────────────────────────────────────────────────────────

function getClient() {
    return am7model._client;
}

function getPage() {
    return am7model._page;
}

function buildMediaPath(entity) {
    let client = getClient();
    if (!client || !entity) return "";
    return client.mediaDataPath(entity);
}

function buildThumbnailPath(entity, size) {
    let client = getClient();
    if (!client || !entity) return "";
    size = size || "96x96";
    return client.mediaDataPath(entity, true, size);
}

function formatBytes(bytes) {
    if (!bytes || bytes === 0) return "0 B";
    let k = 1024;
    let sizes = ["B", "KB", "MB", "GB"];
    let i = Math.floor(Math.log(bytes) / Math.log(k));
    return parseFloat((bytes / Math.pow(k, i)).toFixed(1)) + " " + sizes[i];
}

function applyDragAndDrop(ctx, props) {
    let page = getPage();
    if (ctx.entity && !ctx.entity.objectId && ctx.fieldView && ctx.fieldView.dragAndDrop) {
        props.class += " border-dotted";
        if (page && page.components && page.components.dnd && page.components.dnd.dropProps) {
            let dnd = page.components.dnd.dropProps(ctx.inst);
            Object.assign(props, dnd);
        }
        props.placeholder = "{ Type Text or Drop File Here }";
    }
    return props;
}

// ── Simple Renderers ────────────────────────────────────────────────

renderers.blank = function(ctx) {
    return [m("span", { class: "blank" })];
};

renderers.print = function(ctx) {
    let val = ctx.defVal;
    if (!val && ctx.entity) val = ctx.entity[ctx.useName];
    return [m("span", { class: (ctx.fieldClass || "") + " inline-block text-field-full text-content" }, val)];
};

renderers["print-alert"] = function(ctx) {
    let val = ctx.defVal;
    if (!val && ctx.entity) val = ctx.entity[ctx.useName];
    return [m("span", { class: "text-content-alert" }, val)];
};

renderers.checkbox = function(ctx) {
    let inputAttrs = {
        type: "checkbox",
        class: (ctx.fieldClass || "") + " check-field",
        name: ctx.useName,
        checked: ctx.defVal,
        oninput: ctx.fHandler
    };
    if (ctx.disabled) inputAttrs.disabled = true;
    return [m("input", inputAttrs)];
};

renderers.color = function(ctx) {
    let inputAttrs = {
        type: "color",
        class: (ctx.fieldClass || "") + " color-field",
        name: ctx.useName,
        value: ctx.defVal || "#000000",
        oninput: ctx.fHandler
    };
    if (ctx.disabled) inputAttrs.disabled = true;
    return [m("input", inputAttrs)];
};

// ── Select ──────────────────────────────────────────────────────────

renderers.select = function(ctx) {
    let vals = am7view.defaultValuesForField(ctx.field);
    let selectAttrs = {
        class: (ctx.fieldClass || "") + " select-field-full",
        name: ctx.useName,
        oninput: ctx.fHandler
    };
    let fprops = ctx.inst ? ctx.inst.viewProperties(ctx.name) : null;
    if (fprops) Object.assign(selectAttrs, fprops);

    let options = (vals || []).map(function(v) {
        let vs = String(v);
        let selected = ctx.defVal != null && String(ctx.defVal).toLowerCase() === vs.toLowerCase();
        let optAttrs = { value: vs.toLowerCase() };
        if (selected) optAttrs.selected = "true";
        return m("option", optAttrs, v);
    });

    return [m("select", selectAttrs, options)];
};

// ── Height (feet.inches encoding) ───────────────────────────────────
//
// Server encodes height as feet + inches/100 (so 5'10" is stored as 5.10).
// The plain number-input renderer steps by 1.0 — one click bumps the value
// from 5.10 to 6.10, which the server reads as 6'10" (an 82" person where
// the user wanted 5'11"). Weight is BMI*inches²/703, so one stray foot adds
// 50–100 lbs.
//
// This renderer shows two inputs (feet, inches) and writes back the proper
// feet+inches/100 encoding, normalizing carry (12 inches → +1 foot).
renderers.heightFeetInches = function(ctx) {
    function decode(v) {
        if (v == null || v === '' || isNaN(v)) return { feet: 0, inches: 0 };
        let n = Number(v);
        let f = Math.floor(n);
        let i = Math.round((n - f) * 100);
        if (i >= 12) { f += Math.floor(i / 12); i = i % 12; }
        return { feet: f, inches: i };
    }
    function encode(feet, inches) {
        let total = (feet * 12) + inches;
        let f = Math.floor(total / 12);
        let i = total - (f * 12);
        // Round to 2 decimal places to avoid 5.1000001 noise.
        return Math.round((f + i / 100) * 100) / 100;
    }

    let cur = decode(ctx.defVal);
    let onChange = ctx.fHandler;
    let disabled = !!ctx.disabled;

    function fire(feet, inches) {
        if (!onChange) return;
        let encoded = encode(feet, inches);
        onChange({ target: { value: encoded, name: ctx.useName } });
    }

    let feetInput = m("input", {
        type: "number",
        class: "text-field-compact w-16 text-center",
        name: ctx.useName + "_feet",
        value: cur.feet,
        min: 0, max: 8, step: 1,
        disabled: disabled,
        onchange: function(e) {
            let f = parseInt(e.target.value);
            if (isNaN(f)) f = 0;
            fire(f, cur.inches);
        }
    });
    let inchesInput = m("input", {
        type: "number",
        class: "text-field-compact w-16 text-center",
        name: ctx.useName + "_inches",
        value: cur.inches,
        min: 0, max: 11, step: 1,
        disabled: disabled,
        onchange: function(e) {
            let i = parseInt(e.target.value);
            if (isNaN(i)) i = 0;
            fire(cur.feet, i);
        }
    });

    return [m("div", { class: "flex items-center gap-1" }, [
        feetInput,
        m("span", { class: "text-xs text-gray-500" }, "ft"),
        inchesInput,
        m("span", { class: "text-xs text-gray-500" }, "in")
    ])];
};

// ── Range Slider ────────────────────────────────────────────────────

// Canonical slider+spinner markup (KI-16 Finding C convergence target): a single <input type=range>
// paired with a companion numeric spinner, sr-only label, oninput-driven live updates. Accepts a
// plain {value, onInput, min, max, step, label, disabled, fieldClass, name} contract so callers that
// edit plain config objects (image-gen workflow panels, SdConfigPanel, ...) rather than am7model
// instances can use the exact same widget as the schema-driven `renderers.range` below, instead of
// each maintaining its own bespoke single-input-with-no-spinner variant.
function renderRangeSliderSpinner(opts) {
    opts = opts || {};
    let { value, onInput, min, max, step, disabled, label, fieldClass, name } = opts;

    // min/max/step MUST precede value: Mithril applies attrs in insertion order, and a range input
    // sanitizes `value` against its bounds at set time, so value-then-max clamps 4096 to the
    // default max of 100 and the later max attribute cannot restore it.
    let rangeAttrs = {
        type: "range",
        class: (fieldClass || "") + " range-field-full flex-1",
        name: name,
        min: min,
        max: max,
        step: step,
        value: value,
        oninput: onInput
    };
    if (disabled) rangeAttrs.disabled = true;

    let numberAttrs = {
        type: "number",
        class: "text-field-compact w-20 text-right text-sm",
        name: name ? name + "_num" : undefined,
        min: min,
        max: max,
        step: step,
        value: value,
        oninput: onInput
    };
    if (disabled) numberAttrs.disabled = true;

    return m("div", { class: "flex items-center gap-2 mb-1" }, [
        m("label", { class: "sr-only" }, label || "Range"),
        m("input", rangeAttrs),
        m("input", numberAttrs)
    ]);
}

// Plain-contract entry point — for callers that don't have an am7model `inst`/schema field, just a
// plain config object + a min/max/step they already know. Renders identically to renderers.range.
function renderRange(opts) {
    return [renderRangeSliderSpinner(opts)];
}

renderers.range = function(ctx) {
    let isDouble = ctx.field && ctx.field.type === "double";
    let min = 0, max = isDouble ? 1 : 100;
    if (ctx.field && typeof ctx.field.minValue === "number" && typeof ctx.field.maxValue === "number") {
        min = ctx.field.minValue;
        max = ctx.field.maxValue;
    }

    /// Mirror rangeDecorator (core/model.js): for double fields with
    /// maxValue >= 1, values are scaled ×100 going out and ÷100 coming in.
    /// Slider/number-input bounds must match the scaled domain or the
    /// browser clamps the value and the thumb gets stuck.
    let scaleByHundred = isDouble && ctx.field && typeof ctx.field.maxValue === "number" && ctx.field.maxValue >= 1;
    if (scaleByHundred) {
        min = min * 100;
        max = max * 100;
    }

    let step;
    if (isDouble && !scaleByHundred) {
        step = 0.01;
    } else if (!isDouble) {
        /// Integer fields: always step=1. Larger steps look reasonable for
        /// 0–120000 ranges, but the browser snaps the slider value to the
        /// nearest step on every render. Default values (e.g. max_tokens=4096
        /// with step=120) snap to 4080, then Mithril re-sets to 4096, then
        /// the browser snaps again — visually the thumb appears stuck until
        /// a full redraw forces a single coherent value, which is what the
        /// user was seeing for max_tokens / num_ctx. step=1 makes the browser
        /// honor the requested value exactly. Slider thumb resolution is
        /// pixel-based so there's no UX penalty.
        step = 1;
    } else {
        /// Scaled doubles (×100): use coarser steps for usable drag granularity.
        let span = max - min;
        if (span <= 100) step = 1;
        else if (span <= 1000) step = 10;
        else if (span <= 10000) step = 100;
        else step = Math.max(1, Math.round(span / 1000));
    }

    let displayVal = ctx.defVal != null ? ctx.defVal : "";

    return [renderRangeSliderSpinner({
        value: displayVal,
        onInput: ctx.fHandler,
        min: min,
        max: max,
        step: step,
        disabled: ctx.disabled,
        fieldClass: ctx.fieldClass,
        name: ctx.useName,
        label: "Range"
    })];
};

// ── Progress Bar ────────────────────────────────────────────────────

renderers.progress = function(ctx) {
    let progressAttrs = {
        class: (ctx.fieldClass || "") + " progress-field-full",
        name: ctx.useName,
        value: ctx.defVal,
        max: (ctx.field && ctx.field.maxValue) || 100,
        min: (ctx.field && ctx.field.minValue) || 0
    };
    if (ctx.disabled) progressAttrs.disabled = true;
    return [m("progress", progressAttrs)];
};

// ── Button ──────────────────────────────────────────────────────────

renderers.button = function(ctx) {
    let buttonHandler = function() {
        if (ctx.field && ctx.field.command) {
            ctx.field.command(ctx.objectPage, ctx.inst, ctx.name);
        }
    };

    let buttonContent = [];
    if (ctx.fieldView && ctx.fieldView.icon) {
        buttonContent.push(m("span", { class: "material-symbols-outlined material-icons-24" }, ctx.fieldView.icon));
    }
    if (ctx.field && ctx.field.label) {
        buttonContent.push(ctx.field.label);
    }

    let buttonAttrs = {
        class: (ctx.fieldClass || "") + " button-field-full",
        onclick: buttonHandler
    };
    if (ctx.disabled) buttonAttrs.disabled = true;

    return [m("button", buttonAttrs, buttonContent)];
};

// ── Text Inputs ─────────────────────────────────────────────────────

renderers.text = function(ctx) {
    let inputAttrs = {
        type: "text",
        class: (ctx.fieldClass || "") + " text-field-full pr-8",
        name: ctx.useName,
        value: ctx.defVal,
        oninput: ctx.fHandler
    };
    if (ctx.disabled) inputAttrs.disabled = true;
    inputAttrs = applyDragAndDrop(ctx, inputAttrs);

    return [m("div", { class: "relative w-full" },
        m("input", inputAttrs)
    )];
};

renderers["datetime-local"] = function(ctx) {
    let inputAttrs = {
        type: "datetime-local",
        class: (ctx.fieldClass || "") + " text-field-full pr-8",
        name: ctx.useName,
        value: ctx.defVal,
        oninput: ctx.fHandler
    };
    if (ctx.disabled) inputAttrs.disabled = true;

    return [m("div", { class: "relative w-full" },
        m("input", inputAttrs)
    )];
};

renderers.textarea = function(ctx) {
    let textareaAttrs = {
        class: (ctx.fieldClass || "") + " textarea-field-full w-full pr-8",
        name: ctx.useName,
        onchange: ctx.fHandler
    };
    textareaAttrs = applyDragAndDrop(ctx, textareaAttrs);

    return [m("div", { class: "relative w-full" },
        m("textarea", textareaAttrs, ctx.defVal)
    )];
};

renderers.textlist = function(ctx) {
    // textlist: renders a list<string> as a textarea with one line per element.
    // The array<->string conversion is owned by the instance's textListDecorator
    // (core/model.js): the api getter joins the array on newlines for display, and
    // the api setter (via handleChange -> decorateIn) splits the newline string back
    // into an array. This renderer must NOT re-convert. Assigning an array to a DOM
    // element's .value coerces it to a comma-joined string, so the decorator then
    // splits a string with no newlines and collapses the list to one element
    // (["trade1","trade2"] -> ["trade1,trade2"]), which also breaks string values
    // that map to enums (race, ethnicity). Pass the raw textarea string straight to
    // fHandler and let the decorator do the split.
    let defVal = ctx.defVal;
    if (Array.isArray(defVal)) {
        defVal = defVal.join('\n');
    }
    let textareaAttrs = {
        class: (ctx.fieldClass || "") + " textarea-field-full w-full pr-8",
        name: ctx.useName,
        onchange: ctx.fHandler
    };
    return [m("div", { class: "relative w-full" },
        m("textarea", textareaAttrs, defVal)
    )];
};

// ── LORA Multi-Select Renderer ──────────────────────────────────────

let _loraListCache = null;
let _loraFetching = false;

renderers.loraSelect = function(ctx) {
    let useEntity = ctx.useEntity || ctx.entity;
    let fieldName = ctx.fieldName;
    let currentLoras = useEntity[fieldName] || [];
    if (typeof currentLoras === 'string') {
        try { currentLoras = JSON.parse(currentLoras); } catch(e) { currentLoras = []; }
    }
    if (!Array.isArray(currentLoras)) currentLoras = [];

    // Parse current loras into map: name → weight
    let loraMap = {};
    currentLoras.forEach(function(entry) {
        let parts = String(entry).split(':');
        loraMap[parts[0]] = parts.length > 1 ? parseFloat(parts[1]) || 0.8 : 0.8;
    });

    // Fetch available loras
    if (!_loraListCache && !_loraFetching) {
        _loraFetching = true;
        let sd = (typeof am7model !== 'undefined' && am7model._sd) ? am7model._sd : null;
        if (sd && sd.fetchLoras) {
            sd.fetchLoras().then(function(list) {
                _loraListCache = list || [];
                _loraFetching = false;
                m.redraw();
            }).catch(function() { _loraFetching = false; });
        } else {
            _loraFetching = false;
        }
    }

    let available = _loraListCache || [];

    function updateEntity() {
        let entries = [];
        Object.keys(loraMap).forEach(function(name) {
            entries.push(name + ':' + loraMap[name]);
        });
        useEntity[fieldName] = entries;
        if (ctx.inst && ctx.inst.change) ctx.inst.change(fieldName);
        m.redraw();
    }

    return m('div', { class: 'space-y-1' }, [
        available.length === 0 && _loraFetching ? m('div', { class: 'text-xs text-gray-400' }, 'Loading LORAs...') : null,
        available.length === 0 && !_loraFetching ? m('div', { class: 'text-xs text-gray-400' }, 'No LORAs available') : null,
        available.map(function(loraName) {
            let selected = loraMap.hasOwnProperty(loraName);
            let weight = loraMap[loraName] || 0.8;
            return m('div', { key: loraName, class: 'flex items-center gap-2 text-xs' }, [
                m('input', {
                    type: 'checkbox',
                    checked: selected,
                    onchange: function() {
                        if (selected) { delete loraMap[loraName]; }
                        else { loraMap[loraName] = 0.8; }
                        updateEntity();
                    }
                }),
                m('span', { class: 'truncate flex-1', style: 'max-width:200px', title: loraName }, loraName),
                selected ? m('input', {
                    type: 'number', class: 'text-field-compact text-xs w-16',
                    min: 0, max: 2, step: 0.05, value: weight,
                    oninput: function(e) {
                        loraMap[loraName] = parseFloat(e.target.value) || 0.8;
                        updateEntity();
                    }
                }) : null
            ]);
        }),
        // Manual entry for LORAs not in the server list
        m('div', { class: 'flex items-center gap-1 mt-1' }, [
            m('input', {
                type: 'text', class: 'text-field-compact text-xs flex-1',
                placeholder: 'loraName:weight',
                onkeydown: function(e) {
                    if (e.key === 'Enter' && e.target.value.trim()) {
                        let parts = e.target.value.trim().split(':');
                        loraMap[parts[0]] = parts.length > 1 ? parseFloat(parts[1]) || 0.8 : 0.8;
                        e.target.value = '';
                        updateEntity();
                    }
                }
            }),
            m('span', { class: 'text-xs text-gray-400' }, 'Enter to add')
        ])
    ]);
};

// ── Media Renderers ─────────────────────────────────────────────────

renderers.image = function(ctx) {
    let useEntity = ctx.useEntity || ctx.entity;
    let fieldClass = (ctx.fieldClass || "") + " image-field";

    if (!useEntity) return [m("span", "No image data")];

    let modelKey = useEntity[am7model.jsonModelKey];
    let dataUrl;
    let clickHandler;

    // imageView type
    if (modelKey && modelKey.match(/^imageView$/i)) {
        let ui = useEntity.image;
        if (ui) {
            fieldClass = "carousel-item-img";
            dataUrl = buildThumbnailPath(ui, "512x512");
        }
    }
    // data.data type
    else if (modelKey && modelKey.match(/^data\.data$/i)) {
        if (useEntity.stream) {
            if (ctx.streamSeg) {
                dataUrl = "data:" + useEntity.contentType + ";base64," + ctx.streamSeg.stream;
            } else if (ctx.loadStream) {
                ctx.loadStream(useEntity.stream);
                return [m("span", "Loading...")];
            }
        } else if (useEntity.dataBytesStore) {
            dataUrl = "data:" + useEntity.contentType + ";base64," + useEntity.dataBytesStore;
        } else {
            dataUrl = buildMediaPath(useEntity);
        }
    }
    // Profile portrait — click opens full-size image view
    else if (useEntity.profile && useEntity.profile.portrait && useEntity.profile.portrait.contentType) {
        let pp = useEntity.profile.portrait;
        dataUrl = buildThumbnailPath(pp, "96x96");
        clickHandler = function() { let p = getPage(); if (p && p.imageView) p.imageView(pp); };
    }
    // Direct portrait
    else if (useEntity.portrait && useEntity.portrait.contentType) {
        let pt = useEntity.portrait;
        dataUrl = buildThumbnailPath(pt, "96x96");
        clickHandler = function() { let p = getPage(); if (p && p.imageView) p.imageView(pt); };
    }

    if (!dataUrl) return [m("span", "No image source")];

    return [m("img", {
        class: fieldClass + (clickHandler ? " cursor-pointer hover:opacity-80" : ""),
        name: ctx.useName,
        onclick: clickHandler,
        src: dataUrl
    })];
};

renderers.gallery = function(ctx) {
    let useEntity = ctx.useEntity || ctx.entity;
    let page = getPage();

    let images = ctx.defVal;
    if (!images || !images.length) images = useEntity && (useEntity.gallery || useEntity.images);
    if (!images || !images.length) images = ctx.entity && (ctx.entity.gallery || ctx.entity.images);
    if (!images || !images.length) return [m("span", "No images")];

    if (useEntity && typeof useEntity.currentIndex === 'undefined') useEntity.currentIndex = 0;
    let currentIndex = useEntity ? (useEntity.currentIndex || 0) : 0;

    function navigate(delta) {
        if (useEntity) {
            useEntity.currentIndex = (currentIndex + delta + images.length) % images.length;
        }
        m.redraw();
    }

    let currentImage = images[currentIndex];
    let dataUrl = buildThumbnailPath(currentImage, "512x512");

    return [m("div", { class: "gallery-container" }, [
        m("div", { class: "flex items-center gap-2 mb-2" }, [
            m("button", {
                class: "p-1 rounded hover:bg-gray-200 dark:hover:bg-gray-700",
                onclick: function() { navigate(-1); },
                disabled: images.length <= 1
            }, m("span", { class: "material-symbols-outlined", style: "font-size:18px" }, "arrow_back")),
            m("span", { class: "text-xs text-gray-500" }, (currentIndex + 1) + " / " + images.length),
            m("button", {
                class: "p-1 rounded hover:bg-gray-200 dark:hover:bg-gray-700",
                onclick: function() { navigate(1); },
                disabled: images.length <= 1
            }, m("span", { class: "material-symbols-outlined", style: "font-size:18px" }, "arrow_forward"))
        ]),
        m("img", {
            class: "max-w-full rounded shadow cursor-pointer hover:opacity-90",
            src: dataUrl,
            onclick: function() {
                if (page && page.components && page.components.dialog && currentImage) {
                    let fullUrl = buildMediaPath(currentImage);
                    page.components.dialog.open({
                        title: currentImage.name || ('Image ' + (currentIndex + 1)),
                        size: 'lg',
                        content: m('div', { class: 'flex flex-col items-center' }, [
                            m('img', { src: fullUrl, class: 'max-w-full max-h-[70vh] rounded shadow', style: 'object-fit:contain' })
                        ]),
                        closable: true,
                        actions: [{ label: 'Close', icon: 'close', onclick: function() { page.components.dialog.close(); } }]
                    });
                }
            }
        })
    ])];
};

renderers.audio = function(ctx) {
    let val = ctx.defVal;
    if (!val || typeof val !== 'object') return [m("span", "No audio data")];

    let apath = buildMediaPath(val);
    let amt = val.contentType || "audio/mpeg";
    if (amt.match(/mpeg3$/)) amt = "audio/mpeg";

    return [m("audio", {
        class: "",
        id: ctx.useName,
        preload: "auto",
        controls: "controls",
        autoplay: "autoplay"
    }, m("source", { src: apath, type: amt }))];
};

renderers.pdf = function(ctx) {
    if (ctx.pdfViewer) return [ctx.pdfViewer.container()];
    return [m("span", "PDF viewer not loaded")];
};

// ── Object Link ─────────────────────────────────────────────────────

renderers["object-link"] = function(ctx) {
    let useEntity = ctx.useEntity || ctx.entity;
    let client = getClient();
    let uri = "about:blank";
    let label = "";

    if (useEntity && useEntity.objectId && client) {
        let modelKey = useEntity[am7model.jsonModelKey];
        if (modelKey && modelKey.match(/^data\.data$/i)) {
            // MediaServlet is mapped at <app>/media, not under the REST root: client.base() ends in "/rest",
            // which produced ".../rest/media/..." → 400 (Ux7 used g_application_path here). Encode the path
            // segments so names like "x.png - 1 - <rand> - <seed>" (SD output) survive a copied link.
            uri = am7model._appPath + "/media/" +
                client.dotPath(client.currentOrganization) + "/" +
                modelKey + encodeURI(useEntity.groupPath || "") + "/" + encodeURIComponent(useEntity.name || "");
        } else {
            // client.base() already includes "/rest" — appending another "/rest/..." here
            // produced a broken "/rest/rest/model/..." URI (KI-19). "/full" is required to get
            // the fully-populated record (planMost) instead of the default minimal-field stub.
            uri = client.base() + "/model/" + modelKey + "/" + useEntity.objectId + "/full";
        }
        label = useEntity.name;
    }

    let printHandler = function() {
        if (ctx.printJSONToWindow) ctx.printJSONToWindow();
    };

    return [
        m("a", { target: "new", href: uri, class: "text-blue-600" }, [
            m("span", { class: "material-symbols-outlined mr-2" }, "link"),
            label
        ]),
        m("span", { onclick: printHandler, class: "cursor-pointer material-symbols-outlined ml-2" }, "file_json")
    ];
};

// ── Foreign Record Summary (read-only single-model field) ───────────
// KI-19 follow-up: for a foreign single-model field (e.g. data.groupExport's sourceGroup/
// archive), the default renderer just stringifies the nested BaseRecord ("[object Object]").
// Deliberately NOT "object-link" — that renderer resolves ctx.useEntity/ctx.entity to the
// *containing* record, which is correct only for a field bound to the record's own identity
// (the top-level uri field); for an arbitrary nested foreign field it produces a link/label
// pointing back at the container instead of the field's own value (found live via
// e2e/objectLinkFix.spec.js while fixing KI-19). This renderer reads the field's own value via
// ctx.defVal (the same field-value accessor every other field renderer uses) instead.

renderers["foreign-summary"] = function(ctx) {
    let fk = ctx.defVal;
    let client = getClient();

    if (!fk || typeof fk !== "object" || !fk.objectId) {
        return [m("span", { class: "text-gray-400 italic" }, "(none)")];
    }

    // Nested records inside a /full response omit the schema key; the field's baseModel is the type.
    let modelKey = fk[am7model.jsonModelKey] || (ctx.field && ctx.field.baseModel);
    let label = fk.name || fk.objectId;
    let uri = "about:blank";
    if (client && modelKey) {
        uri = client.base() + "/model/" + modelKey + "/" + fk.objectId + "/full";
    }

    return [
        m("a", { target: "new", href: uri, class: "text-blue-600" }, [
            m("span", { class: "material-symbols-outlined mr-2" }, "link"),
            label
        ])
    ];
};

// ── Voice Picker (profile sub-object) ────────────────────────────────
// Custom renderer for voice on charPerson main tab.
// Reads/writes entity.profile.voice directly and patches identity.profile.

renderers.voicePicker = function(ctx) {
    let useEntity = ctx.useEntity || ctx.entity;
    let profile = useEntity ? useEntity.profile : null;
    let voice = profile ? profile.voice : null;
    let voiceName = voice ? (voice.name || voice.objectId || '') : '';
    let hasValue = !!voice;
    let page = getPage();
    let client = getClient();

    function openPicker() {
        if (!page || !page.components || !page.components.picker) return;
        let pickerType = 'identity.voice';
        let pickerPath = '~/Voices';
        page.components.picker.open({
            type: pickerType,
            title: 'Select Voice',
            libraryPath: pickerPath,
            onSelect: function(items) {
                let picked = Array.isArray(items) ? items[0] : items;
                if (!picked || !profile) return;
                // Update entity reference
                profile.voice = picked;
                // Patch profile directly
                let od = { voice: { id: picked.id } };
                if (profile.id) od.id = profile.id;
                else if (profile.objectId) od.objectId = profile.objectId;
                od[am7model.jsonModelKey] = 'identity.profile';
                page.patchObject(od);
                if (client) client.clearCache('identity.profile', false);
                m.redraw();
            }
        });
    }

    function clearVoice() {
        if (!profile) return;
        profile.voice = null;
        let od = { voice: null };
        if (profile.id) od.id = profile.id;
        else if (profile.objectId) od.objectId = profile.objectId;
        od[am7model.jsonModelKey] = 'identity.profile';
        page.patchObject(od);
        if (client) client.clearCache('identity.profile', false);
        m.redraw();
    }

    return [m("div", { class: "w-full flex items-center gap-1 px-4 py-2 mt-2 border rounded-md bg-white dark:bg-black dark:text-white border-gray-300 dark:border-gray-600" }, [
        m("span", {
            class: "flex-1 truncate cursor-pointer " + (hasValue
                ? "text-gray-800 dark:text-white hover:text-blue-600 dark:hover:text-blue-400"
                : "text-gray-400 dark:text-gray-500 italic hover:text-blue-600 dark:hover:text-blue-400"),
            onclick: openPicker,
            title: voiceName || "(none)"
        }, voiceName || "(none)"),
        m("button", {
            class: "p-0.5 rounded hover:bg-gray-100 dark:hover:bg-gray-700 flex-shrink-0",
            title: "Find",
            onclick: openPicker
        }, m("span", { class: "material-symbols-outlined text-gray-400", style: "font-size:18px" }, "search")),
        hasValue ? m("button", {
            class: "p-0.5 rounded hover:bg-gray-100 dark:hover:bg-gray-700 flex-shrink-0",
            title: "View",
            onclick: function() { m.route.set('/view/identity.voice/' + voice.objectId); }
        }, m("span", { class: "material-symbols-outlined text-gray-400", style: "font-size:18px" }, "file_open")) : null,
        hasValue ? m("button", {
            class: "p-0.5 rounded hover:bg-gray-100 dark:hover:bg-gray-700 flex-shrink-0",
            title: "Clear",
            onclick: clearVoice
        }, m("span", { class: "material-symbols-outlined text-gray-400", style: "font-size:18px" }, "backspace")) : null
    ])];
};

// ── Picker ──────────────────────────────────────────────────────────

renderers.picker = function(ctx) {
    let useEntity = ctx.useEntity || ctx.entity;
    let field = ctx.field;
    let fieldClass = (ctx.fieldClass || "") + " text-field-full";
    let defVal = ctx.defVal;
    let fHandler = ctx.fHandler;
    let page = getPage();

    // Check if this should be a picker or text
    let valPick = false;
    if (page && page.components && page.components.picker && page.components.picker.validateFormat) {
        valPick = (page.components.picker.validateFormat(ctx.inst, field, "picker", ctx.useName) === "picker");
    }

    // Resolve picker value to display name
    if (valPick && useEntity && field && field.pickerProperty) {
        let findVal = useEntity[field.pickerProperty.entity];
        if (findVal && typeof findVal === 'object') {
            defVal = findVal.name;
        }
    } else if (useEntity && field && field.pickerProperty) {
        defVal = useEntity[field.pickerProperty.entity];
    }

    let view = [];

    if (valPick) {
        // Picker fields: plain text label (no border/input styling) + right-aligned icon buttons
        // Clicking the text label opens the picker — matches Ux7 formFieldRenderers pattern
        let openPicker = function() { if (ctx.doFieldPicker) ctx.doFieldPicker(field, ctx.useName, useEntity); };
        let hasValue = defVal && defVal !== "(none)";
        // Match text-field-full styling: same border, padding, rounded, mt-2, height
        view.push(m("div", { class: "w-full flex items-center gap-1 px-4 py-2 mt-2 border rounded-md bg-white dark:bg-black dark:text-white border-gray-300 dark:border-gray-600" }, [
            m("span", {
                class: "flex-1 truncate cursor-pointer " + (hasValue
                    ? "text-gray-800 dark:text-white hover:text-blue-600 dark:hover:text-blue-400"
                    : "text-gray-400 dark:text-gray-500 italic hover:text-blue-600 dark:hover:text-blue-400"),
                onclick: openPicker,
                title: defVal || "(none)"
            }, defVal || "(none)"),
            m("button", {
                class: "p-0.5 rounded hover:bg-gray-100 dark:hover:bg-gray-700 flex-shrink-0",
                title: "Find",
                onclick: openPicker
            }, m("span", { class: "material-symbols-outlined text-gray-400", style: "font-size:18px" }, "search")),
            hasValue ? m("button", {
                class: "p-0.5 rounded hover:bg-gray-100 dark:hover:bg-gray-700 flex-shrink-0",
                title: "View",
                onclick: function() { if (ctx.doFieldOpen) ctx.doFieldOpen(field); }
            }, m("span", { class: "material-symbols-outlined text-gray-400", style: "font-size:18px" }, "file_open")) : null,
            hasValue ? m("button", {
                class: "p-0.5 rounded hover:bg-gray-100 dark:hover:bg-gray-700 flex-shrink-0",
                title: "Clear",
                onclick: function() { if (ctx.doFieldClear) ctx.doFieldClear(field); }
            }, m("span", { class: "material-symbols-outlined text-gray-400", style: "font-size:18px" }, "backspace")) : null
        ]));
    } else {
        // Non-picker text field fallback
        let inputAttrs = {
            type: "text",
            class: (ctx.fieldClass || "") + " text-field-full",
            name: ctx.useName,
            value: defVal,
            autocomplete: "off",
            onchange: fHandler
        };
        if (ctx.disabled) inputAttrs.disabled = true;
        view.push(m("input", inputAttrs));
    }

    return view;
};

// ── Table ───────────────────────────────────────────────────────────

renderers.table = function(ctx) {
    let page = getPage();

    // Use table list editor for standard CRUD
    if (page && page.components && page.components.tableListEditor
        && ctx.fieldView && ctx.fieldView.form
        && page.components.tableListEditor.isStandardCrud
        && page.components.tableListEditor.isStandardCrud(ctx.fieldView.form)) {
        return page.components.tableListEditor.render(ctx);
    }

    // Delegate to legacy table renderer
    if (ctx.getValuesForTableField) {
        return ctx.getValuesForTableField(
            ctx.useName, ctx.fieldView, ctx.field,
            (ctx.fieldClass || "") + " table-field", !ctx.show
        );
    }

    // Fallback: simple table rendering
    let field = ctx.field;
    let entity = ctx.entity;
    let fieldView = ctx.fieldView;

    if (!entity || !field || !field.baseModel || !fieldView || !fieldView.form) {
        return [m("span", "Invalid table configuration")];
    }

    let tableType = field.baseModel;
    if (tableType === "$self") tableType = entity[am7model.jsonModelKey];

    let tableForm = fieldView.form;
    let rows = [];

    // Header
    let headers = Object.keys(tableForm.fields).map(function(k) {
        let tfv = tableForm.fields[k];
        let tf = am7model.getModelField(tableType, k);
        return m("th", { class: "px-2 py-1 text-left text-xs font-medium text-gray-500 uppercase" },
            (tfv && tfv.label) || (tf && tf.label) || k);
    });
    rows.push(m("tr", headers));

    // Data
    let vals;
    if (ctx.inst && ctx.inst.api[ctx.name]) vals = ctx.inst.api[ctx.name]();
    else if (entity[ctx.name]) vals = entity[ctx.name];

    if (vals && Array.isArray(vals)) {
        vals.forEach(function(v) {
            let cells = Object.keys(tableForm.fields).map(function(k) {
                let val = v[k];
                if (val === undefined || val === null) val = "";
                return m("td", { class: "px-2 py-1 text-sm" }, "" + val);
            });
            rows.push(m("tr", { class: "border-t border-gray-200 dark:border-gray-700" }, cells));
        });
    }

    return [m("table", { class: "w-full border-collapse" }, rows)];
};

// ── Form (nested) ───────────────────────────────────────────────────

renderers.form = function(ctx) {
    if (ctx.getValuesForFormField) {
        return ctx.getValuesForFormField(
            ctx.useName, ctx.fieldView, ctx.field, "table-field", !ctx.show
        );
    }
    return [m("span", "Nested form rendering requires getValuesForFormField callback")];
};

// ── Content Type Renderer (for data.data) ───────────────────────────

renderers.contentType = function(ctx) {
    let useEntity = ctx.useEntity || ctx.entity;
    if (!useEntity || !useEntity.contentType) {
        return renderers.text(ctx);
    }

    let ct = useEntity.contentType;
    if (ct.match(/^image/)) return renderers.image(ctx);
    if (ct.match(/^audio/)) return renderers.audio(ctx);
    if (ct.match(/^video/)) {
        let vpath = buildMediaPath(useEntity);
        return [m("video", {
            class: "max-w-full rounded",
            controls: true,
            preload: "metadata"
        }, m("source", { src: vpath, type: ct }))];
    }
    if (ct.match(/pdf$/)) return renderers.pdf(ctx);

    // Text content types — show as editable textarea
    if (ct.match(/^text\//) || ct.match(/json$/) || ct.match(/xml$/) || ct.match(/javascript$/)) {
        return renderers.textarea(ctx);
    }

    // Binary/unknown content types — show info + download link + upload zone
    return renderers.binaryContent(ctx);
};

renderers.binaryContent = function(ctx) {
    let useEntity = ctx.useEntity || ctx.entity;
    let ct = (useEntity && useEntity.contentType) || "application/octet-stream";
    let client = getClient();
    let page = getPage();
    let downloadUrl = buildMediaPath(useEntity);
    let modelKey = useEntity ? useEntity[am7model.jsonModelKey] : null;

    return [m("div", { class: "space-y-3" }, [
        // Content type info
        m("div", { class: "flex items-center gap-2 text-sm text-gray-600 dark:text-gray-300" }, [
            m("span", { class: "material-symbols-outlined", style: "font-size:20px" }, "description"),
            m("span", ct),
            useEntity && useEntity.size ? m("span", { class: "text-gray-400" }, "(" + formatBytes(useEntity.size) + ")") : null
        ]),
        // Download link
        downloadUrl ? m("a", {
            href: downloadUrl,
            target: "_blank",
            class: "inline-flex items-center gap-1 text-sm text-blue-600 hover:text-blue-800 dark:text-blue-400"
        }, [
            m("span", { class: "material-symbols-outlined", style: "font-size:18px" }, "download"),
            "Download"
        ]) : null,
        // Upload replacement
        useEntity && useEntity.objectId ? m(FileUpload.View, {
            type: modelKey,
            objectId: useEntity.objectId,
            field: ctx.useName,
            onComplete: function() {
                if (client) client.clearCache(modelKey);
                if (page) page.clearContextObject(useEntity.objectId);
                m.redraw();
            }
        }) : null
    ])];
};

// ── Beauty band picker ──────────────────────────────────────────────
//
// Bound to no field of the form's own model, on purpose. The score is olio.statistics.beauty (an int
// composite) and the narrative wording is olio.narrative.beautyDescription; a third field on
// olio.charPerson would only be a duplicate name for one of those. So this reads through to the nested
// statistics entity — the same shape as voicePicker reading through to profile.voice — shows the band
// the server will derive from the character's current statistics, and on change rewrites those
// statistics to land in the band. The solve and the chain it mirrors live in formDef.js.

renderers.beautyPicker = function(ctx) {
    let bands = am7model.beautyBands || [];
    if (!bands.length || typeof am7model.applyBeautyTarget !== 'function') return null;

    let current = (typeof am7model.currentBeautyBand === 'function')
        ? am7model.currentBeautyBand(ctx.inst) : null;

    let selectAttrs = {
        class: 'select-field-full ' + (ctx.fieldClass || ''),
        name: ctx.useName,
        disabled: ctx.disabled || false,
        onchange: function(e) {
            am7model.applyBeautyTarget(ctx.inst, e.target.value);
        }
    };

    // Statistics not loaded yet (or only partially projected) — the server will not compute the
    // composite from a partial record either, so offer no band rather than a made-up one.
    let options = bands.map(function(b) {
        let optAttrs = { value: b.label };
        if (current === b.label) optAttrs.selected = 'true';
        return m('option', optAttrs, b.label);
    });
    if (!current) {
        options.unshift(m('option', { value: '', selected: 'true', disabled: 'true' }, '(not computed)'));
    }

    return [m('select', selectAttrs, options)];
};

// ── Registry API ────────────────────────────────────────────────────

function hasRenderer(format) {
    return renderers.hasOwnProperty(format);
}

function getRenderer(format) {
    return renderers[format];
}

function render(format, ctx) {
    if (!hasRenderer(format)) {
        console.warn("No form field renderer for format: " + format);
        return null;
    }
    return renderers[format](ctx);
}

function register(format, fn) {
    renderers[format] = fn;
}

const formFieldRenderers = {
    render: render,
    has: hasRenderer,
    get: getRenderer,
    register: register,
    // Plain-contract slider+spinner (KI-16 Finding C) — {value, onInput, min, max, step, label,
    // disabled, fieldClass, name}. For callers editing plain config objects, not am7model instances.
    renderRange: renderRange
};

export { formFieldRenderers, renderRange };
export default formFieldRenderers;
