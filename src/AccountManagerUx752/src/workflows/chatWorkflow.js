/**
 * Chat Workflow — pure helpers for the workflow editor (features/chatWorkflow.js) and the LLM Debug trace view.
 * No mithril / pageClient imports, so Vitest can exercise them directly.
 *
 * Shapes (Objects7 models olio.llm.workflow / workflowStep / workflowEdge; ChatWorkflowDesign §4):
 *   workflow: { name, description, steps: [step], edges: [{from, to}], graphVersion, workflowStatus }
 *   step:     { key, label, stepType, phase, enabled, condition, params (JSON string), chatConfigRef,
 *               promptTemplateRef, stepRef, onError, timeoutSeconds, ordinal, canvasX, canvasY }
 * Catalog (GET /rest/chat/workflow/steps): { phases: [...], steps: [descriptor] } where a descriptor is
 *   { type, label, category, description, defaultPhase, phases, params: [paramDef], reads, writes, parallel,
 *     singleton, ownConfig, ownTemplate } and a paramDef is { name, type, label, default, description, min?, max?, limit? }.
 */
import { Graph, layout as dagreLayout } from '@dagrejs/dagre';
import { getBezierPath, Position } from '@xyflow/system';

export const PHASES = ['pre', 'generate', 'post'];
export const PHASE_COLOR = { pre: '#2563eb', generate: '#7c3aed', post: '#059669' };
export const ON_ERROR = ['', 'continue', 'skip', 'fail'];
export const NODE_W = 200;
export const NODE_H = 64;

export function phaseRank(p) {
    let i = PHASES.indexOf((p || '').toLowerCase());
    return i < 0 ? 0 : i;
}

export function descriptorFor(catalog, stepType) {
    if (!catalog || !catalog.steps) return null;
    return catalog.steps.find(d => d.type === stepType) || null;
}

/// The phase a step runs in: its own, else its type's default.
export function effectivePhase(step, catalog) {
    if (step && step.phase) return step.phase.toLowerCase();
    let d = descriptorFor(catalog, step && step.stepType);
    return d ? d.defaultPhase : 'pre';
}

export function parseParams(step) {
    let p = step ? step.params : null;
    if (!p) return {};
    if (typeof p === 'object') return Object.assign({}, p);
    try {
        let o = JSON.parse(p);
        return (o && typeof o === 'object' && !Array.isArray(o)) ? o : {};
    } catch (e) {
        return {};
    }
}

export function writeParams(step, params) {
    step.params = JSON.stringify(params || {});
    return step;
}

/// Coerce a form value to the param's declared type (the server re-validates; this keeps the stored JSON typed).
export function coerceParam(def, value) {
    if (!def) return value;
    switch (def.type) {
        case 'int': {
            if (value === '' || value === null || value === undefined) return def.default;
            let n = parseInt(value, 10);
            return isNaN(n) ? def.default : n;
        }
        case 'double': {
            if (value === '' || value === null || value === undefined) return def.default;
            let n = parseFloat(value);
            return isNaN(n) ? def.default : n;
        }
        case 'boolean':
            return value === true || value === 'true' || value === 'on';
        default:
            return value === null || value === undefined ? '' : String(value);
    }
}

/// Params of a step with every declared param present: stored value, else the catalog default.
export function effectiveParams(step, descriptor) {
    let stored = parseParams(step);
    let out = {};
    (descriptor ? descriptor.params : []).forEach(def => {
        out[def.name] = Object.prototype.hasOwnProperty.call(stored, def.name) ? stored[def.name] : def.default;
    });
    return out;
}

/// The step's param form, in formDef shape (core/formDef.js: { label, fields: { name: { layout, label, hint, format,
/// field: { type, limit, minValue, maxValue, default } } } }), generated from the catalog descriptor so a new step
/// type registered on the server gets a form with no client change.
export function stepParamForm(descriptor) {
    let form = { label: descriptor ? descriptor.label : 'Step', fields: {} };
    if (!descriptor) return form;
    descriptor.params.forEach(def => {
        let fv = { layout: 'full', label: def.label || def.name, hint: def.description || '', field: { name: def.name, type: def.type, default: def.default } };
        if (def.limit && def.limit.length) {
            fv.format = 'select';
            fv.field.limit = def.limit.slice();
        } else if (def.type === 'boolean') {
            fv.format = 'checkbox';
        } else if (def.type === 'int' || def.type === 'double') {
            fv.format = (typeof def.min === 'number' && typeof def.max === 'number') ? 'range' : 'number';
            if (typeof def.min === 'number') fv.field.minValue = def.min;
            if (typeof def.max === 'number') fv.field.maxValue = def.max;
        } else if (def.type === 'text') {
            fv.format = 'textarea';
        } else if (def.type === 'object') {
            /// An objectId of def.baseModel (e.g. policy.run's policy): an entity picker.
            fv.format = 'object';
            fv.field.baseModel = def.baseModel;
        } else {
            fv.format = 'text';
        }
        form.fields[def.name] = fv;
    });
    return form;
}

/// Slider step for a numeric param: integers by 1, doubles by 1/100 of the span (at most 0.01 for [0,1]).
export function numericStep(def) {
    if (!def || def.type !== 'double') return 1;
    if (typeof def.min === 'number' && typeof def.max === 'number') {
        let span = def.max - def.min;
        return span <= 1 ? 0.01 : Math.max(0.01, Math.round(span) / 100);
    }
    return 0.01;
}

export function stepByKey(wf, key) {
    return (wf && wf.steps || []).find(s => s.key === key) || null;
}

/// A new step of the given type: unique key (type tail + n), the type's default phase, catalog default params,
/// ordinal after the last step of that phase.
export function newStep(wf, descriptor) {
    let base = descriptor.type.split('.').pop().replace(/[^A-Za-z0-9]/g, '') || 'step';
    let keys = new Set((wf.steps || []).map(s => s.key));
    let key = base, n = 2;
    while (keys.has(key)) key = base + (n++);
    let maxOrd = 0;
    (wf.steps || []).forEach(s => { if ((s.ordinal || 0) > maxOrd) maxOrd = s.ordinal || 0; });
    let params = {};
    descriptor.params.forEach(p => { params[p.name] = p.default; });
    return {
        schema: 'olio.llm.workflowStep',
        key: key,
        label: descriptor.label,
        stepType: descriptor.type,
        phase: descriptor.defaultPhase,
        enabled: true,
        params: JSON.stringify(params),
        ordinal: maxOrd + 10,
        canvasX: 0,
        canvasY: 0
    };
}

export function removeStep(wf, key) {
    wf.steps = (wf.steps || []).filter(s => s.key !== key);
    wf.edges = (wf.edges || []).filter(e => e.from !== key && e.to !== key);
    return wf;
}

/// Rename a step key and every edge that names it. Returns an error string or null.
export function renameStep(wf, oldKey, newKey) {
    newKey = (newKey || '').trim();
    if (!newKey) return 'Key is required';
    if (!/^[A-Za-z0-9_.-]{1,64}$/.test(newKey)) return 'Key may use letters, digits, _ . - (64 max)';
    if (newKey === oldKey) return null;
    if (stepByKey(wf, newKey)) return 'Key "' + newKey + '" is already used';
    let s = stepByKey(wf, oldKey);
    if (!s) return 'No step ' + oldKey;
    s.key = newKey;
    (wf.edges || []).forEach(e => {
        if (e.from === oldKey) e.from = newKey;
        if (e.to === oldKey) e.to = newKey;
    });
    return null;
}

/// Client-side pre-check for an edge (the server validates the whole graph on save): no self loop, no duplicate,
/// no backward cross-phase edge, no cycle. Returns an error string or null.
export function edgeError(wf, from, to, catalog) {
    if (!from || !to) return 'Pick two steps';
    if (from === to) return 'A step cannot run after itself';
    let a = stepByKey(wf, from), b = stepByKey(wf, to);
    if (!a || !b) return 'Unknown step';
    if ((wf.edges || []).some(e => e.from === from && e.to === to)) return 'That edge already exists';
    if (phaseRank(effectivePhase(a, catalog)) > phaseRank(effectivePhase(b, catalog))) return 'Edges may only run forward (pre → generate → post)';
    // reachability to → from means the new edge closes a cycle
    let adj = {};
    (wf.edges || []).forEach(e => { (adj[e.from] = adj[e.from] || []).push(e.to); });
    let seen = new Set(), stack = [to];
    while (stack.length) {
        let k = stack.pop();
        if (k === from) return 'That edge would create a cycle';
        if (seen.has(k)) continue;
        seen.add(k);
        (adj[k] || []).forEach(n => stack.push(n));
    }
    return null;
}

export function addEdge(wf, from, to, catalog) {
    let err = edgeError(wf, from, to, catalog);
    if (err) return err;
    wf.edges = wf.edges || [];
    wf.edges.push({ schema: 'olio.llm.workflowEdge', from: from, to: to });
    return null;
}

export function removeEdge(wf, from, to) {
    wf.edges = (wf.edges || []).filter(e => !(e.from === from && e.to === to));
    return wf;
}

/// True when no step has a stored canvas position (all 0,0) — the editor then lays the graph out with dagre.
export function needsLayout(wf) {
    let steps = wf && wf.steps || [];
    return steps.length > 0 && steps.every(s => !s.canvasX && !s.canvasY);
}

/// Left-to-right dagre layout. Writes canvasX/canvasY (top-left corner, integers) onto every step and returns wf.
/// Phase order is kept by ranking: implicit edges from each pre step to the generate step(s) and from those to each
/// post step when no explicit edge already orders them, so a step with no edges still sits in its phase column.
export function autoLayout(wf, catalog) {
    let g = new Graph();
    g.setGraph({ rankdir: 'LR', nodesep: 24, ranksep: 70, marginx: 20, marginy: 20 });
    g.setDefaultEdgeLabel(() => ({}));
    let steps = wf.steps || [];
    steps.forEach(s => g.setNode(s.key, { width: NODE_W, height: NODE_H }));
    let has = new Set();
    (wf.edges || []).forEach(e => {
        if (g.hasNode(e.from) && g.hasNode(e.to)) { g.setEdge(e.from, e.to); has.add(e.from + '>' + e.to); }
    });
    let byPhase = { pre: [], generate: [], post: [] };
    steps.forEach(s => { (byPhase[effectivePhase(s, catalog)] || byPhase.pre).push(s.key); });
    let hasOut = new Set((wf.edges || []).map(e => e.from));
    let hasIn = new Set((wf.edges || []).map(e => e.to));
    byPhase.generate.forEach(gk => {
        byPhase.pre.forEach(pk => { if (!hasOut.has(pk) && !has.has(pk + '>' + gk)) g.setEdge(pk, gk, { weight: 0 }); });
        byPhase.post.forEach(qk => { if (!hasIn.has(qk) && !has.has(gk + '>' + qk)) g.setEdge(gk, qk, { weight: 0 }); });
    });
    dagreLayout(g);
    steps.forEach(s => {
        let n = g.node(s.key);
        if (n) {
            s.canvasX = Math.round(n.x - NODE_W / 2);
            s.canvasY = Math.round(n.y - NODE_H / 2);
        }
    });
    return wf;
}

/// SVG path for an edge between two laid-out steps. The sides follow where the target sits: to the right (dagre LR
/// layout) → source right to target left; to the left → left to right; otherwise below / above (the shipped
/// workflows' hand-placed top-down columns) → bottom to top / top to bottom.
export function edgePath(a, b) {
    let ax = a.canvasX || 0, ay = a.canvasY || 0, bx = b.canvasX || 0, by = b.canvasY || 0;
    let src, tgt;
    if (bx >= ax + NODE_W) {
        src = [ax + NODE_W, ay + NODE_H / 2, Position.Right]; tgt = [bx, by + NODE_H / 2, Position.Left];
    } else if (bx + NODE_W <= ax) {
        src = [ax, ay + NODE_H / 2, Position.Left]; tgt = [bx + NODE_W, by + NODE_H / 2, Position.Right];
    } else if (by >= ay) {
        src = [ax + NODE_W / 2, ay + NODE_H, Position.Bottom]; tgt = [bx + NODE_W / 2, by, Position.Top];
    } else {
        src = [ax + NODE_W / 2, ay, Position.Top]; tgt = [bx + NODE_W / 2, by + NODE_H, Position.Bottom];
    }
    let [path, labelX, labelY] = getBezierPath({
        sourceX: src[0], sourceY: src[1], sourcePosition: src[2],
        targetX: tgt[0], targetY: tgt[1], targetPosition: tgt[2]
    });
    return { path, labelX, labelY };
}

/// Bounds of the laid-out graph, for "fit to view".
export function graphBounds(wf) {
    let steps = wf && wf.steps || [];
    if (!steps.length) return { x: 0, y: 0, width: NODE_W, height: NODE_H };
    let minX = Infinity, minY = Infinity, maxX = -Infinity, maxY = -Infinity;
    steps.forEach(s => {
        minX = Math.min(minX, s.canvasX || 0);
        minY = Math.min(minY, s.canvasY || 0);
        maxX = Math.max(maxX, (s.canvasX || 0) + NODE_W);
        maxY = Math.max(maxY, (s.canvasY || 0) + NODE_H);
    });
    return { x: minX, y: minY, width: maxX - minX, height: maxY - minY };
}

/// Viewport {x, y, zoom} that fits bounds into a width × height pane with padding.
export function fitViewport(bounds, width, height, pad) {
    pad = pad == null ? 40 : pad;
    let zx = (width - pad * 2) / Math.max(1, bounds.width);
    let zy = (height - pad * 2) / Math.max(1, bounds.height);
    let zoom = Math.max(0.2, Math.min(1.25, Math.min(zx, zy)));
    return {
        x: Math.round((width - bounds.width * zoom) / 2 - bounds.x * zoom),
        y: Math.round((height - bounds.height * zoom) / 2 - bounds.y * zoom),
        zoom: zoom
    };
}

/// The body PUT /rest/chat/workflow/{objectId} takes: name, description, steps, edges (schema on every record).
/// The PUT body. graphVersion is the version the edit started from: the server refuses (409) a save whose version is
/// no longer the stored one, so a concurrent save is never silently overwritten. The server serializer omits a field
/// equal to its schema default, so a workflow at version 1 (olio.llm.workflow.graphVersion default) arrives without
/// graphVersion; absent means 1, and the body always says so or the first concurrent save would go unchecked.
export function saveBody(wf) {
    let body = {
        schema: 'olio.llm.workflow',
        name: wf.name,
        description: wf.description || '',
        steps: (wf.steps || []).map(s => Object.assign({ schema: 'olio.llm.workflowStep' }, s)),
        edges: (wf.edges || []).map(e => ({ schema: 'olio.llm.workflowEdge', from: e.from, to: e.to }))
    };
    body.graphVersion = Number.isFinite(wf.graphVersion) ? wf.graphVersion : 1;
    return body;
}

/// Restore `schema` on embedded list items (list serialization may carry it only on the first element).
export function normalizeWorkflow(wf) {
    if (!wf) return wf;
    wf.steps = (wf.steps || []).map(s => Object.assign({ schema: 'olio.llm.workflowStep' }, s));
    wf.edges = (wf.edges || []).map(e => Object.assign({ schema: 'olio.llm.workflowEdge' }, e));
    return wf;
}

export function isLibraryPath(groupPath) {
    return typeof groupPath === 'string' && /^\/Library\/Workflows(\/|$)/.test(groupPath);
}

/// Rows for the LLM Debug trace table, from a workflowInstance.lastTrace (WorkflowEngine trace JSON).
export function traceRows(trace) {
    if (!trace || !Array.isArray(trace.steps)) return [];
    return trace.steps.map(t => ({
        key: t.key,
        stepType: t.stepType,
        label: t.label || t.key,
        phase: t.phase,
        status: t.status,
        ms: t.ms,
        reason: t.reason || '',
        parallel: !!t.parallel,
        params: t.params || {},
        promptTemplate: t.promptTemplate || null,
        chatConfig: t.chatConfig || null,
        detail: t.detail || null
    }));
}

export function statusColor(status) {
    switch ((status || '').toUpperCase()) {
        case 'OK': case 'DONE': case 'SUCCESS': return '#16a34a';
        case 'SKIPPED': return '#6b7280';
        case 'FAILED': case 'ERROR': return '#dc2626';
        case 'TIMEOUT': return '#d97706';
        default: return '#3b82f6';
    }
}
