/**
 * Waiting out the server's per-user job cap (UAT 6, 2027-01-01).
 *
 * AsyncJobRegistry refuses a new job with 429 while the principal already has MAX_ACTIVE_JOBS_PER_PRINCIPAL (4)
 * queued or running — summaries, PageIndex builds, PictureBook/ChapBook jobs all count. Content indexing runs one
 * job at a time (indexRuns.js queue), but other features can still hold the slots, so a 429 on submit means
 * "wait", not "fail": retry every BUSY_RETRY_MS until a slot frees, the caller stops, or BUSY_MAX_MS passes.
 *
 * Mithril-free and dependency-free so the start calls in contentIndex.js and pageIndex.js can both use it.
 */
export const BUSY_RETRY_MS = 5000;
export const BUSY_MAX_MS = 30 * 60 * 1000;

/** Marker an attempt returns to mean "the server answered 429". */
export const BUSY = { busy: true };

/** Resolved when the caller stopped while waiting for a slot. */
export const STOPPED = { stopped: true };

/**
 * Call attempt() until it returns something other than BUSY.
 * @param {Function} attempt async () => result | BUSY
 * @param {Object} [opts]
 * @param {Function} [opts.isStopped] () => boolean; checked before each retry
 * @param {Function} [opts.onBusy] (attemptNumber) => void; called each time the server says busy
 * @param {number} [opts.retryMs] @param {number} [opts.maxMs] @param {Function} [opts.sleep] test seam
 * @returns {Promise<*>} the attempt's result, or STOPPED
 * @throws Error when still busy after maxMs
 */
export async function retryWhileBusy(attempt, opts) {
    let o = opts || {};
    let retryMs = o.retryMs != null ? o.retryMs : BUSY_RETRY_MS;
    let maxMs = o.maxMs != null ? o.maxMs : BUSY_MAX_MS;
    let sleep = o.sleep || function (ms) { return new Promise(function (r) { setTimeout(r, ms); }); };
    let waited = 0;
    for (let n = 1; ; n++) {
        if (o.isStopped && o.isStopped()) return STOPPED;
        let r = await attempt();
        if (r !== BUSY) return r;
        if (o.onBusy) o.onBusy(n);
        if (waited >= maxMs) throw new Error('The server job queue stayed full for ' + Math.round(maxMs / 60000) + ' minutes');
        await sleep(retryMs);
        waited += retryMs;
    }
}
