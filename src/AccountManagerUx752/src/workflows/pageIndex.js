import m from 'mithril';
import { am7client } from '../core/am7client.js';
import { page } from '../core/pageClient.js';
import { Dialog } from '../components/dialogCore.js';
import { pollJob, cancelJob, listJobs } from './sceneExtractor.js';

/**
 * PageIndex workflow — mirrors vectorize.js's Dialog -> REST -> toast shape, but the
 * build endpoint takes no chunk-type args (PageIndex picks header-vs-LLM-TOC itself), so
 * the dialog is a plain confirmation (Dialog.confirm) rather than an options form.
 *
 * Builds run as a background job (2026-12-23) so they can be stopped:
 *   GET /rest/pageIndex/build/{type}/{objectId}?async=true -> 202 {jobId}
 *       (409 {jobId} when a build is already running for that object: we reattach to it)
 *   GET /rest/job/{jobId} (poll; phase/current/total) · POST /rest/job/{jobId}/cancel (stop)
 * A stopped build leaves the PREVIOUS index untouched — the server deletes the old index only
 * right before persisting the new one — so "Rebuild" no longer deletes client-side first.
 */

const JOB_KIND = 'pageIndex.build';
const PHASE_LABELS = {
    extract: 'extracting text',
    toc: 'building table of contents',
    summarize: 'summarizing sections',
    embed: 'embedding nodes',
    persist: 'saving'
};

/// Live builds this tab started or reattached to, keyed type:objectId -> {jobId, job}. Lets the
/// PageIndex tab show progress + Stop for a build started from the object toolbar, and vice versa.
let active = {};

function keyOf(type, objectId) { return type + ':' + objectId; }

function activeBuild(type, objectId) {
    return active[keyOf(type, objectId)] || null;
}

function describeProgress(job) {
    if (!job) return 'Building PageIndex…';
    let label = PHASE_LABELS[job.phase] || job.phase || 'starting';
    let count = (job.total > 0) ? ' ' + Math.min(job.current, job.total) + '/' + job.total : '';
    return 'Building PageIndex — ' + label + count + (job.cancelled ? ' (stopping…)' : '');
}

async function startBuild(type, objectId) {
    let resp = await fetch(am7client.base() + '/pageIndex/build/' + type + '/' + objectId + '?async=true', {
        method: 'GET', headers: { 'Accept': 'application/json' }, credentials: 'include'
    });
    let body = null;
    try { body = await resp.json(); } catch (e) { body = null; }
    if ((resp.status === 202 || resp.status === 409) && body && body.jobId) return body.jobId;
    if (resp.status === 200) {
        // Server fell back to a synchronous build (no usable principal for a job): body is the boolean.
        return { syncResult: body === true };
    }
    throw new Error((body && body.error) || ('Build request failed: ' + resp.status));
}

/** Find a build that is still running server-side for this object (e.g. after a reload). */
async function findRunningBuild(objectId) {
    let jobs = await listJobs();
    return jobs.find(function (j) { return j.kind === JOB_KIND && j.key === objectId && !j.terminal; }) || null;
}

/**
 * Start (or reattach to) a build and poll it to the end.
 * @param {Function} [onProgress] called with the job payload each tick
 * @returns {Promise<{built: boolean, cancelled: boolean, error: (string|null)}>}
 */
async function buildPageIndex(type, objectId, onProgress) {
    let k = keyOf(type, objectId);
    let jobId = active[k] ? active[k].jobId : await startBuild(type, objectId);
    if (jobId && typeof jobId === 'object') return { built: jobId.syncResult, cancelled: false, error: null };
    active[k] = active[k] || { jobId: jobId, job: null };
    try {
        let job = await pollJob(jobId, {
            onProgress: function (j) {
                active[k].job = j;
                if (onProgress) onProgress(j);
                m.redraw();
            }
        });
        let built = !!(job.result && job.result.built);
        let cancelled = job.status === 'cancelled';
        return { built: built, cancelled: cancelled, error: (job.status === 'failed' ? (job.error || 'Build failed') : null) };
    } finally {
        delete active[k];
        m.redraw();
    }
}

/** Reattach to a server-side build still running for this object; resolves like buildPageIndex, or null if none. */
async function resumePageIndex(type, objectId, onProgress) {
    if (activeBuild(type, objectId)) return null;
    let running = await findRunningBuild(objectId);
    if (!running) return null;
    active[keyOf(type, objectId)] = { jobId: running.jobId, job: running };
    m.redraw();
    return buildPageIndex(type, objectId, onProgress);
}

/** Ask the server to stop the running build. The previous index (if any) is left as it was. */
async function stopPageIndex(type, objectId) {
    let a = activeBuild(type, objectId);
    if (!a) return false;
    let r = await cancelJob(a.jobId);
    return !!(r && r.cancelled);
}

/** Raw delete call (no dialog). */
async function deletePageIndex(type, objectId) {
    return await m.request({
        method: 'DELETE',
        url: am7client.base() + '/pageIndex/' + type + '/' + objectId,
        withCredentials: true
    });
}

/** Run a build with a progress toast carrying a Stop action, and report the outcome. */
async function runWithToast(type, objectId, successMsg) {
    let toastId = null;
    let lastMsg = null;
    function showProgress(job) {
        let msg = describeProgress(job);
        if (msg === lastMsg) return;
        lastMsg = msg;
        if (toastId) page.dismissToast(toastId);
        toastId = page.toast('info', msg, -1, {
            action: { label: 'Stop', testid: 'pageindex-stop', onclick: function () { stopPageIndex(type, objectId); } }
        });
    }
    showProgress(null);
    try {
        let r = await buildPageIndex(type, objectId, showProgress);
        if (toastId) page.dismissToast(toastId);
        if (r.cancelled) page.toast('warn', 'PageIndex build stopped — the previous index (if any) was kept');
        else if (r.built) page.toast('success', successMsg);
        else page.toast('error', 'PageIndex build failed' + (r.error ? ': ' + r.error : ' — no content extracted'));
        return r.built;
    } catch (e) {
        if (toastId) page.dismissToast(toastId);
        page.toast('error', 'PageIndex build failed: ' + (e.message || e));
        return false;
    }
}

/**
 * Build-index workflow — opens a confirmation dialog, then builds in the background.
 * Bound as objectPage.pageIndex (mirrors objectPage.vectorize) and also callable directly
 * (entity, inst) from pageIndexTree.js's empty-state affordance.
 * @returns {Promise<boolean>} whether the build succeeded (false if cancelled, stopped or failed).
 */
async function pageIndex(entity, inst) {
    let type = inst.model.name;
    let objectId = inst.api.objectId();
    if (activeBuild(type, objectId)) {
        page.toast('info', 'A PageIndex build is already running for this document');
        return false;
    }
    let confirmed = await Dialog.confirm({
        title: 'Build PageIndex',
        message: 'Build a hierarchical PageIndex (structural outline + summaries) over this document\'s content? This calls the LLM for summarization and may take a while for larger documents. You can stop it from the progress message; stopping keeps any existing index.',
        confirmLabel: 'Build',
        confirmIcon: 'account_tree'
    });
    if (!confirmed) return false;
    return runWithToast(type, objectId, 'PageIndex build complete');
}

export { pageIndex, buildPageIndex, resumePageIndex, stopPageIndex, activeBuild, describeProgress, runWithToast, deletePageIndex };
export default pageIndex;
