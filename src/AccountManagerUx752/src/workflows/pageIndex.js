import m from 'mithril';
import { am7client } from '../core/am7client.js';
import { retryWhileBusy, BUSY, STOPPED } from './jobBusy.js';
import { page } from '../core/pageClient.js';
import { pollJob, cancelJob, listJobs } from './sceneExtractor.js';
import { invalidateStatus } from '../components/contentIndexStatus.js';

/**
 * PageIndex build/stop/reattach helpers. The build endpoint takes no chunk-type args (PageIndex
 * picks header-vs-LLM-TOC itself). The object/list entry point is the Embeddings, Summary &
 * PageIndex dialog (contentIndex.js), which calls buildPageIndex / stopPageIndex.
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

async function startBuildOnce(type, objectId) {
    let resp = await fetch(am7client.base() + '/pageIndex/build/' + type + '/' + objectId + '?async=true', {
        method: 'GET', headers: { 'Accept': 'application/json' }, credentials: 'include'
    });
    let body = null;
    try { body = await resp.json(); } catch (e) { body = null; }
    if ((resp.status === 202 || resp.status === 409) && body && body.jobId) return body.jobId;
    if (resp.status === 429) return BUSY;
    if (resp.status === 200) {
        // Server fell back to a synchronous build (no usable principal for a job): body is the boolean.
        return { syncResult: body === true };
    }
    throw new Error((body && body.error) || ('Build request failed: ' + resp.status));
}

/** Submit a build, waiting while the server's per-user job cap is full (429); STOPPED when opts.isStopped fires. */
function startBuild(type, objectId, opts) {
    return retryWhileBusy(function () { return startBuildOnce(type, objectId); }, opts);
}

/** Find a build that is still running server-side for this object (e.g. after a reload). */
async function findRunningBuild(objectId) {
    let jobs = await listJobs();
    return jobs.find(function (j) { return j.kind === JOB_KIND && j.key === objectId && !j.terminal; }) || null;
}

/**
 * Start (or reattach to) a build and poll it to the end.
 * @param {Function} [onProgress] called with the job payload each tick
 * @param {Object} [opts] {isStopped, onBusy} — see jobBusy.retryWhileBusy (a 429 on submit waits for a slot)
 * @returns {Promise<{built: boolean, cancelled: boolean, error: (string|null)}>}
 */
async function buildPageIndex(type, objectId, onProgress, opts) {
    let k = keyOf(type, objectId);
    let jobId = active[k] ? active[k].jobId : await startBuild(type, objectId, opts);
    if (jobId === STOPPED) return { built: false, cancelled: true, error: null };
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
        invalidateStatus(type, objectId); // list/object index badges refetch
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
    try {
        return await m.request({
            method: 'DELETE',
            url: am7client.base() + '/pageIndex/' + type + '/' + objectId,
            withCredentials: true
        });
    } finally {
        invalidateStatus(type, objectId);
    }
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

// The "Build PageIndex" confirmation that lived here (objectPage.pageIndex) was merged into the
// Embeddings, Summary & PageIndex dialog (contentIndex.js, 2026-12-28). runWithToast stays for the chat
// ContextPanel's attachment PageIndex button.
export { buildPageIndex, resumePageIndex, stopPageIndex, activeBuild, describeProgress, runWithToast, deletePageIndex };
