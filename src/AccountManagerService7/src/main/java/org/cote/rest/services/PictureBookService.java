package org.cote.rest.services;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.cote.accountmanager.exceptions.FieldException;
import org.cote.accountmanager.exceptions.ModelNotFoundException;
import org.cote.accountmanager.exceptions.ValueException;
import org.cote.accountmanager.model.field.FieldType;
import org.cote.accountmanager.olio.llm.SummarizeProgress;
import org.cote.accountmanager.olio.picturebook.IPictureBookProgressHandler;
import org.cote.accountmanager.olio.picturebook.PbBookUtil;
import org.cote.accountmanager.olio.picturebook.PbMigrationUtil;
import org.cote.accountmanager.olio.picturebook.PictureBookCancelRegistry;
import org.cote.accountmanager.olio.picturebook.PictureBookException;
import org.cote.accountmanager.olio.picturebook.PbSeriesUtil;
import org.cote.accountmanager.olio.picturebook.PbServiceFacade;
import org.cote.accountmanager.olio.picturebook.PictureBookUtil;
import org.cote.accountmanager.olio.picturebook.PictureBookProgressNotifier;
import org.cote.accountmanager.olio.schema.OlioModelNames;
import org.cote.accountmanager.record.BaseRecord;
import org.cote.accountmanager.record.LooseRecord;
import org.cote.accountmanager.record.RecordDeserializerConfig;
import org.cote.accountmanager.record.RecordSerializerConfig;
import org.cote.accountmanager.thread.AsyncJob;
import org.cote.accountmanager.thread.AsyncJobLimitException;
import org.cote.accountmanager.thread.AsyncJobRegistry;
import org.cote.accountmanager.util.JSONUtil;
import org.cote.service.util.ServiceUtil;
import org.cote.sockets.WebSocketService;
import org.cote.accountmanager.util.ServerConfigUtil;

import jakarta.annotation.security.DeclareRoles;
import jakarta.annotation.security.RolesAllowed;
import jakarta.servlet.ServletContext;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PATCH;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.DefaultValue;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

/**
 * PictureBookService — thin REST transport for generating illustrated picture books from
 * documents. Auto-registered via RestServiceConfig packages("org.cote.rest.services").
 *
 * All business logic (LLM prompt orchestration, character/scene extraction, the 4-stage SD image
 * pipeline, meta persistence, etc.) lives in Objects7's {@link PictureBookUtil} — see
 * .claude/rules/architecture.md ("no business logic in Service7") and that class's javadoc. This
 * class's only jobs are: parse the incoming request JSON, call into PictureBookUtil with the
 * authenticated user, and build the HTTP Response — mirroring {@code GroupExportService}'s split
 * from {@code GroupExportUtil}.
 *
 * Endpoints under /olio/picture-book:
 *   POST /{workObjectId}/extract-scenes-only  — Scene extraction only (no character creation)
 *   GET  /extract-checkpoints                 — The caller's unfinished extractions (checkpoint notes with no book yet)
 *   GET  /{workObjectId}/extract-checkpoints  — One document's checkpoints (whole-document + chapter ranges)
 *   DELETE /{workObjectId}/extract-checkpoints?startOffset=&endOffset= — Discard a checkpoint without re-extracting
 *   POST /scene/{sceneObjectId}/blurb         — Regenerate scene blurb via LLM
 *   GET  /{bookObjectId}/scenes               — Ordered scene list from .pictureBookMeta (bookObjectId = book group objectId OR olio.pb.book objectId)
 *   GET  /{bookObjectId}/settings              — Last-used image generation settings for this book (same either-id as /scenes)
 *   PUT  /{bookObjectId}/scenes/order         — Reorder scenes
 *   PUT  /scene/{sceneObjectId}/status        — Persist a client-driven scene status (accepted/skipped/pending/...)
 *   PUT  /scene/{sceneObjectId}/config-override — Persist a per-scene sparse olio.sd.config override (ChapBook scenes feed the config-precedence merge through this)
 *   POST /{key}/cancel                        — KI-10: cancel an in-flight extraction call (key = the same workObjectId passed to the call being cancelled)
 *   DELETE /{bookObjectId}/reset              — Delete the whole book footprint (PbDeleteUtil.deleteBookComplete): PB2 graph, roles, world, ~U tree, meta, source range
 *
 * Health check + self-heal (PbHealthUtil via PbServiceFacade; GETs are read-only and create nothing,
 * heals run only on an explicit POST):
 *   GET  /health                                — org view: every book the caller created + checkpoints, prompt templates, orphan counts
 *   POST /health/heal                           — repair the org view; body { codes?: [...], overwriteTemplates?: false }
 *   GET  /{bookObjectId}/health                 — one book's findings (404 when not readable)
 *   POST /{bookObjectId}/health/heal            — repair one book (403 when the caller may not update it); same body
 *
 * Orphan cleanup (PbOrphanUtil via PbServiceFacade; "own" = the caller's leftovers, "org" = the whole
 * organization and admin-only — a separate method so @RolesAllowed gates it, with Objects7 re-checking
 * AccountAdministrators membership regardless):
 *   GET  /orphans                               — dry run, own scope
 *   POST /orphans/purge                         — remove, own scope; body { codes?: [...] }
 *   GET  /orphans/org                           — dry run, whole organization (admin)
 *   POST /orphans/org/purge                     — remove, whole organization (admin); same body
 *
 * Retention (§23, PbRetentionUtil via PbServiceFacade; GETs are dry runs that write nothing, applies
 * re-scan and act on exactly that item set, as the caller; K/D are per request, never persisted —
 * ?keepAttempts=3&deleteBytesAfterDays=30 on GET, the same keys in the JSON body on POST; 400 out of range):
 *   GET  /{bookObjectId}/retention              — dry run: every artifact with KEEP / ARCHIVE / DELETE_BYTES / NONE
 *   POST /{bookObjectId}/retention/apply        — archive + delete bytes (403 when the caller may not update the book)
 *   GET  /retention/org                         — dry run, whole organization (admin)
 *   POST /retention/org/apply                   — apply, whole organization (admin)
 *
 * PB2 bridge (book group objectId → olio.pb.book objectId):
 *   GET  /{bookGroupObjectId}/pb2                             — resolve PB1 book group to PB2 book; 404 if no PB2 book yet
 *
 * PB2 Phase 5b (book list + page view):
 *   GET  /books                                               — list all olio.pb.book records the user can read
 *   GET  /series/{seriesObjectId}/books                       — a series' chapter books (entitled non-owner), with series/chapter/world linkage
 *   GET  /{bookObjectId}/pages                                — ordered scene pages with composite artifact dataObjectId
 *
 * PB2 phase 4 (the olio.pb.* workflow graph; bookObjectId here is the olio.pb.book objectId, NOT the
 * PB1 book group — every one of these delegates to PbServiceFacade, which reads the book with
 * AccessPoint.find before anything else, per the KI-67 disposition):
 *   GET  /{bookObjectId}/workflow                              — nodes + edges, with stored and recomputed status
 *   GET  /{bookObjectId}/workflow/node/{nodeObjectId}          — one node: bindings + artifact revision chains
 *   GET  /{bookObjectId}/artifact/{artifactObjectId}           — one artifact's provenance (never the bytes)
 *   GET  /{bookObjectId}/stale                                 — nodes whose recomputed status is STALE
 *   POST /{bookObjectId}/node/{nodeObjectId}/regenerate        — execute the node as its own olio.pb.run (V3 P1-3); pinned → 409
 *   POST /{bookObjectId}/node/{nodeObjectId}/test              — execute the node with no run row (canvas "Test")
 *   POST /{bookObjectId}/node/{nodeObjectId}/pin               — pin/unpin a node
 *   POST /{bookObjectId}/members                               — enrol users in both tiers
 *   POST /chapter                                              — create the next chapter, optionally copying records
 *
 * V3 Phase 1 review (design §10; P1-4). All through PbServiceFacade: book 404 → canUpdate 403 → artifact/cross-book 404:
 *   PUT  /{bookObjectId}/artifact/{artifactObjectId}/select    — "Use this image"; 409 when the current selection is APPROVED
 *   PUT  /{bookObjectId}/artifact/{artifactObjectId}/approve   — select + APPROVED (approvedBy = caller) + pin the node
 *   PUT  /{bookObjectId}/artifact/{artifactObjectId}/reject    — REJECTED and kept; selection falls back to the newest sibling
 *   GET  /{bookObjectId}/review-queue?filter=all|auto-approved — every artifact by node with its review state; bad filter → 400
 *
 * V3 Phase 2 style (design §4/§4.1; P2-3). All through PbServiceFacade; not gated on the render path:
 *   GET  /{bookObjectId}/style                                 — own style + effective (inherited) values + chain; book 404
 *   PUT  /{bookObjectId}/style                                 — sparse style fields; 403 → 400 unknown key/bad value → 409 locked → create-or-update the BOOK-scope style
 *   POST /{bookObjectId}/style/lock                            — body { locked: true|false } (JSON boolean only); 404 when the book has no style of its own
 *   POST /{bookObjectId}/style/clear                           — body { fields?: [..] } (omitted = every override); clears the chapter's own overrides so they inherit; 404 → 403 → 400 → 409 own style locked; no own style = unchanged, nothing created
 *
 * Series-level style (2026-12-04). All through PbServiceFacade; series 404 (absent or not readable) → 403 (not entitled to the series):
 *   GET  /series/{seriesObjectId}/style                        — series style + effective + chain (with origin) + per-chapter overrides; find-only
 *   PUT  /series/{seriesObjectId}/style                        — sparse style fields (as PUT /{book}/style); 404 → 403 → 400 → 409 locked; creates/adopts the SERIES-scope style
 *   POST /series/{seriesObjectId}/style/lock                   — body { locked: true|false } (JSON boolean only); 404 when the series has no style
 */
@DeclareRoles({"admin", "user"})
@Path("/olio/picture-book")
public class PictureBookService {

    private static final Logger logger = LogManager.getLogger(PictureBookService.class);

    private static final String PB_REQUEST_SCHEMA = "olio.pictureBookRequest";

    /*
     * KI-10 cancellation registry: MOVED to Objects7's {@link PictureBookCancelRegistry}
     * (2026-08-14) as part of fixing the authorization defect described in archive/PictureBook2Plan.md
     * §5.6. It used to be a static flat map here keyed only by the client-supplied
     * workObjectId/bookObjectId path param, with the cancel endpoint discarding its principal —
     * so any authenticated user could cancel any other user's in-flight extraction. The registry
     * is now keyed by (principal, key) and the ownership check is Objects7 authorization logic,
     * not an if-block in this transport class. Registration/cleanup lifecycle is unchanged:
     * register right before the blocking call, unregister in a finally.
     */

    // ----- WebSocket progress-forwarding registration --------------------

    /**
     * Lazily registers a handler with {@link PictureBookProgressNotifier} that forwards each
     * progress event to {@code WebSocketService.chirpUser} — mirrors
     * {@code GameStreamHandler.getHandlerInstance()}'s registration with {@code GameEventNotifier}.
     * Objects7's {@code PictureBookUtil} has no dependency on Service7's WebSocket transport; this
     * is the one place that bridges the two.
     */
    private static volatile boolean progressHandlerRegistered = false;

    private static synchronized void ensureProgressHandlerRegistered() {
        if (progressHandlerRegistered) return;
        PictureBookProgressNotifier.getInstance().addHandler(new IPictureBookProgressHandler() {
            @Override
            public void onProgress(BaseRecord user, String icon, String message) {
                WebSocketService.chirpUser(user, new String[] { "bgActivity", icon, message });
            }
        });
        progressHandlerRegistered = true;
        logger.info("PictureBookService progress handler registered with PictureBookProgressNotifier");
    }

    public PictureBookService() {
        ensureProgressHandlerRegistered();
    }

    // ----- Request JSON parsing helpers (transport only) ------------------

    /**
     * Ensure the JSON body has a schema field so the deserializer can parse it.
     */
    private String ensureSchema(String json) {
        if (json == null) return null;
        OlioModelNames.use();
        String trimmed = json.trim();
        if (trimmed.contains("\"schema\"")) return json;
        if (trimmed.startsWith("{")) {
            return "{\"schema\":\"" + PB_REQUEST_SCHEMA + "\"," + trimmed.substring(1);
        }
        return json;
    }

    private BaseRecord parseParams(String json) {
        if (json == null || json.trim().isEmpty()) return null;
        try {
            return JSONUtil.importObject(ensureSchema(json), LooseRecord.class, RecordDeserializerConfig.getUnfilteredModule());
        } catch (Exception e) {
            org.cote.accountmanager.exceptions.ServiceDisabledException.rethrowIfDisabled(e);
            logger.warn("Failed to parse request body: " + e.getMessage());
            return null;
        }
    }

    private String toJson(BaseRecord rec) {
        return rec.toFullString();
    }

    private Response errorResponse(int status, String message) {
        return Response.status(status).entity("{\"error\":" + escapeJson(message) + "}").build();
    }

    /** Serialize a Java String as a JSON string literal, escaping backslash, double-quote,
     *  newline, and carriage-return so the result is safe to embed in a hand-built JSON body. */
    private static String escapeJson(String s) {
        if (s == null) return "null";
        return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"")
                       .replace("\n", "\\n").replace("\r", "\\r") + "\"";
    }

    private Response handlePictureBookException(PictureBookException e) {
        return errorResponse(e.getStatus(), e.getMessage());
    }

    private Integer getInt(BaseRecord params, String key) {
        if (params == null) return null;
        Object v = params.get(key);
        if (v instanceof Number) return ((Number) v).intValue();
        return null;
    }

    /**
     * An optional int body field: null when the client did not send it. A declared int field reads back as
     * 0, not null, when absent (KI-25), so {@code hasField} is the only presence signal; without it an
     * omitted {@code keepAttempts} would be a 400 and an omitted {@code deleteBytesAfterDays} would delete
     * archived bytes immediately. Same idiom as the {@code chapter} read in POST /chapter.
     */
    private Integer optionalInt(BaseRecord params, String key) {
        return (params != null && params.hasField(key)) ? getInt(params, key) : null;
    }

    // ----- Endpoints -----------------------------------------------------

    /**
     * POST /{workObjectId}/extract-scenes-only
     * Smart scene extraction — auto-chunks if text > PictureBookUtil.MAX_EXTRACTION_TEXT_CHARS.
     * Returns raw scene JSON array for client review (short text)
     * or { sceneList, extractionComplete, chunksProcessed } (chunked).
     */
    @RolesAllowed({"admin", "user"})
    @POST
    @Path("/{workObjectId:[0-9A-Za-z\\-]+}/extract-scenes-only")
    @Produces(MediaType.APPLICATION_JSON)
    @Consumes(MediaType.APPLICATION_JSON)
    public Response extractScenesOnly(@PathParam("workObjectId") String workObjectId,
            @QueryParam("async") @DefaultValue("false") boolean async,
            @QueryParam("fresh") @DefaultValue("false") boolean fresh,
            @QueryParam("startOffset") Integer startOffset,
            @QueryParam("endOffset") Integer endOffset,
            String json, @Context HttpServletRequest request) {
        BaseRecord user = ServiceUtil.getPrincipalUser(request);

        // N-series: startOffset/endOffset (both null = the whole document) bound this call to ONE
        // chapter of a shared manuscript, so a full novel submitted as N chapters runs as N bounded
        // jobs instead of one unbounded ~4-5h job (the UAT poll timeout). Query params, not body
        // fields, for the SAME reason `async` is (see the block below): they need no
        // olio.pictureBookRequest schema change to take effect on a provisioned deployment and are
        // trivially curl-able. Forwarded verbatim — PictureBookUtil validates/clamps the range against
        // the actual extracted text server-side and REJECTS an inverted one; transport does not judge it.
        //
        // Extraction now checkpoints partial scenes to a scratch note keyed on the source document
        // (and, per range, suffixed by it), and a run that was CANCELLED or died mid-flight keeps its
        // checkpoint so the next attempt continues instead of re-paying for chunks already extracted.
        // `fresh=true` is the escape hatch: discard the checkpoint and re-extract from chunk 1. Without
        // it a user who cancelled a run because its output was wrong could never get a clean one.
        int count = PictureBookUtil.MAX_SCENES_DEFAULT;
        String chatConfigName = null;
        String promptTemplateOverride = null;
        String seriesObjectId = null;
        BaseRecord params = parseParams(json);
        if (params != null) {
            /// params.get("count") returns 0 (the int field's unset primitive default) when the
            /// client never included "count" in the request body at all -- e.g. the wizard's
            /// doExtract() -> extractScenes(workObjectId, chatConfigName(), null, ...) never sends
            /// count, relying on this endpoint's own default. The old `countObj instanceof Number`
            /// check couldn't tell "field absent" from "field present with value 0" and silently
            /// asked the LLM for the 0 most notable scenes, which returns an empty (but valid,
            /// fast) array -- masquerading as "no scenes returned" with no error anywhere.
            if (params.hasField("count")) {
                Object countObj = params.get("count");
                if (countObj instanceof Number) count = ((Number) countObj).intValue();
            }
            chatConfigName = params.get("chatConfig");
            promptTemplateOverride = params.get("promptTemplate");
            /// N-series item 4: when the client is extracting a chapter of a series, it sends the
            /// series objectId so the extraction prompt's cross-chapter character roster is seeded
            /// from the series baseline cast (PictureBookUtil.resolveSeriesRoster). Transport only:
            /// the field is forwarded verbatim; all resolution stays in Objects7. Absent/blank on a
            /// standalone extraction leaves the roster in-run-only, exactly as before.
            seriesObjectId = params.get("seriesObjectId");
        }

        // Admission (404 work -> both llm tiers 503 against the chatConfig the extraction will use), after
        // the side-effect-free body parse (the chatConfig name is in the body) and BEFORE the checkpoint
        // clear and any submit.
        try {
            PictureBookUtil.checkExtractLlmAdmission(user, workObjectId, chatConfigName);
        } catch (PictureBookException e) {
            return handlePictureBookException(e);
        }
        if (fresh) {
            // Discard THIS chapter's own range-suffixed checkpoint, not the bare/whole-document one —
            // otherwise a per-chapter fresh re-run would wipe a sibling chapter's checkpoint.
            PictureBookUtil.clearExtractCheckpoint(user, workObjectId, startOffset, endOffset);
        }

        // Async mode: hand the work to the background job executor and return 202 immediately, so
        // completion no longer depends on this HTTP connection surviving the whole run. Measured
        // 2026-09-13: a 17-chunk extraction ran ~27 minutes and nginx returned 504 at exactly 900s
        // while Tomcat carried on to chunk 11/17 — every chunk of LLM work was discarded, and
        // nothing server-side had failed so nothing was logged. The job retains its result for a
        // TTL, so a client that was disconnected (proxy timeout, reload, navigate-away) can still
        // collect it from GET /rest/job/{jobId}.
        //
        // Opt-in via an explicit `async` flag rather than auto-switching on text length: this
        // endpoint ALREADY returns two different shapes depending on whether the text chunked
        // (a bare array vs. { sceneList, ... }), which the client has to special-case, and making
        // the shape depend on a second hidden condition is how that became confusing in the first
        // place. The synchronous path below is unchanged, so existing callers and specs keep working.
        // A query parameter, not a body field, on purpose. Adding `async` to the
        // olio.pictureBookRequest model would have no runtime effect on an already-provisioned
        // deployment: RecordFactory.getSchema reads the PERSISTED ModelSchema from
        // a7_system_modelschema_0_1 first and only falls back to the resource when the DB has no
        // row, so a model-JSON edit silently does nothing until the schema is explicitly updated
        // or the database is fresh (see .claude/rules/objects7-reference.md). A query param needs
        // no schema at all and is trivially exercisable with curl.
        if (async) {
            final int fCount = count;
            final String fChatConfig = chatConfigName;
            final String fPromptTemplate = promptTemplateOverride;
            final String fSeriesObjectId = seriesObjectId;
            final Integer fStartOffset = startOffset;
            final Integer fEndOffset = endOffset;
            AsyncJob job;
            try {
                job = AsyncJobRegistry.submit(user, "pb.extractScenes", workObjectId, j -> {
                    // The job's OWN progress token is the cancel signal, so POST /rest/job/{id}/cancel
                    // reaches the chunk loop's existing checkpoint. Do not reuse the
                    // PictureBookCancelRegistry token here: that one is keyed on workObjectId and is
                    // the sync path's mechanism.
                    PictureBookUtil.ScenesOnlyResult r = PictureBookUtil.extractScenesOnly(
                            user, workObjectId, fCount, fChatConfig, fPromptTemplate, j.getProgress(),
                            fSeriesObjectId, fStartOffset, fEndOffset);
                    BaseRecord out = PictureBookUtil.buildResult();
                    out.set("sceneList", r.scenes);
                    // "Complete" must mean the run reached the end of the text, not merely "nobody
                    // cancelled": it also stops early on thread interruption (shutdown) and on the
                    // unreachable-LLM circuit breaker. One observed run reported
                    // extractionComplete=true having extracted ZERO scenes because its chat config
                    // could not be resolved. ScenesOnlyResult.complete carries the chunk loop's own
                    // answer — deriving it here from current/total would put the determination in the
                    // transport layer, which architecture.md forbids.
                    out.set("extractionComplete", r.complete);
                    out.set("chunksProcessed", j.getProgress().getCurrent());
                    out.set("chunked", r.chunked);
                    if (r.failedExtractions != null && !r.failedExtractions.isEmpty()) {
                        out.set("failedExtractions", r.failedExtractions);
                    }
                    return toJson(out);
                });
            } catch (AsyncJobLimitException e) {
                return errorResponse(429, e.getMessage());
            }
            if (job != null) {
                return Response.status(202).entity("{\"jobId\":\"" + job.getJobId()
                        + "\",\"status\":\"" + job.getStatus().name().toLowerCase() + "\"}").build();
            }
            // Could not register a job (no usable principal). Fall through and run synchronously
            // rather than silently dropping the request.
            logger.warn("Async extraction requested but the job could not be submitted — running synchronously");
        }

        // KI-10: registered under (principal, workObjectId) — the same id the client already holds
        // to fire a concurrent POST /{workObjectId}/cancel while this call is still in-flight.
        SummarizeProgress cancelToken = PictureBookCancelRegistry.register(user, workObjectId);
        try {
            PictureBookUtil.ScenesOnlyResult result = PictureBookUtil.extractScenesOnly(
                    user, workObjectId, count, chatConfigName, promptTemplateOverride, cancelToken,
                    seriesObjectId, startOffset, endOffset);
            if (result.chunked) {
                BaseRecord out = PictureBookUtil.buildResult();
                try {
                    out.set("sceneList", result.scenes);
                    /// Same correction as the async branch: this was hardcoded true, so a run that
                    /// stopped early (cancel, interrupt, unreachable LLM) was reported as complete.
                    out.set("extractionComplete", result.complete);
                    /// The real count, from the progress token the chunk loop already maintains
                    /// (setTotal/incrementCurrent in extractChunkedInternal). This was hardcoded
                    /// to -1, so a client had no way to tell a 17-chunk run from a 2-chunk one,
                    /// nor a complete run from one that stopped early on cancel.
                    out.set("chunksProcessed", cancelToken != null ? cancelToken.getCurrent() : -1);
                    out.set("chunked", true);
                    /// Surface the per-chunk parse failures. extractChunked/extractScenesOnly both
                    /// populate ScenesOnlyResult.failedExtractions, but this hand-built chunked
                    /// response dropped it, so on the auto-chunk path a client was never told that
                    /// some chunks failed to parse — a partial extraction looked identical to a
                    /// complete one. The non-chunked branch has no equivalent problem because it
                    /// returns the raw scene array.
                    if (result.failedExtractions != null && !result.failedExtractions.isEmpty()) {
                        out.set("failedExtractions", result.failedExtractions);
                        logger.warn("Chunked extraction for " + workObjectId + " completed with "
                            + result.failedExtractions.size() + " failed chunk extraction(s)");
                    }
                } catch (Exception e) { logger.warn("Failed to build chunked result: " + e.getMessage()); }
                return Response.status(200).entity(toJson(out)).build();
            }
            return Response.status(200).entity(JSONUtil.exportObject(result.scenes,
                    RecordSerializerConfig.getForeignUnfilteredModuleRecurse())).build();
        } catch (PictureBookException e) {
            return handlePictureBookException(e);
        } finally {
            PictureBookCancelRegistry.unregister(user, workObjectId, cancelToken);
        }
    }

    /**
     * POST /{workObjectId}/extract-retry-failed?async=&startOffset=&endOffset=
     * Re-runs ONLY the passages the last chunked extraction could not read (refusal, stall,
     * unparseable reply, ...) against the checkpoint the completed run kept for this document /
     * range, and returns the merged scene list in the same { sceneList, extractionComplete,
     * chunksProcessed, chunked, failedExtractions } shape as the chunked branch of
     * extract-scenes-only. Body: { chatConfig, seriesObjectId } — chatConfig is how a user swaps in
     * a model that will not refuse the content. 404 when there is no checkpoint to retry against.
     */
    @RolesAllowed({"admin", "user"})
    @POST
    @Path("/{workObjectId:[0-9A-Za-z\\-]+}/extract-retry-failed")
    @Produces(MediaType.APPLICATION_JSON)
    @Consumes(MediaType.APPLICATION_JSON)
    public Response extractRetryFailed(@PathParam("workObjectId") String workObjectId,
            @QueryParam("async") @DefaultValue("false") boolean async,
            @QueryParam("startOffset") Integer startOffset,
            @QueryParam("endOffset") Integer endOffset,
            String json, @Context HttpServletRequest request) {
        BaseRecord user = ServiceUtil.getPrincipalUser(request);

        String chatConfigName = null;
        String seriesObjectId = null;
        BaseRecord params = parseParams(json);
        if (params != null) {
            chatConfigName = params.get("chatConfig");
            seriesObjectId = params.get("seriesObjectId");
        }
        // Admission after the (side-effect-free) body parse, before any submit: 404 work -> both llm tiers.
        try {
            PictureBookUtil.checkExtractLlmAdmission(user, workObjectId, chatConfigName);
        } catch (PictureBookException e) {
            return handlePictureBookException(e);
        }

        if (async) {
            final String fChatConfig = chatConfigName;
            final String fSeriesObjectId = seriesObjectId;
            AsyncJob job;
            try {
                job = AsyncJobRegistry.submit(user, "pb.retryFailedChunks", workObjectId, j -> {
                    PictureBookUtil.ScenesOnlyResult r = PictureBookUtil.retryFailedChunks(
                            user, workObjectId, fChatConfig, j.getProgress(), fSeriesObjectId,
                            startOffset, endOffset);
                    return toJson(retryResult(r, j.getProgress()));
                });
            } catch (AsyncJobLimitException e) {
                return errorResponse(429, e.getMessage());
            }
            if (job != null) {
                return Response.status(202).entity("{\"jobId\":\"" + job.getJobId()
                        + "\",\"status\":\"" + job.getStatus().name().toLowerCase() + "\"}").build();
            }
            logger.warn("Async retry requested but the job could not be submitted — running synchronously");
        }

        SummarizeProgress cancelToken = PictureBookCancelRegistry.register(user, workObjectId);
        try {
            PictureBookUtil.ScenesOnlyResult r = PictureBookUtil.retryFailedChunks(
                    user, workObjectId, chatConfigName, cancelToken, seriesObjectId, startOffset, endOffset);
            return Response.status(200).entity(toJson(retryResult(r, cancelToken))).build();
        } catch (PictureBookException e) {
            return handlePictureBookException(e);
        } catch (FieldException | ValueException | ModelNotFoundException e) {
            logger.error("Failed to build retry result for " + workObjectId + ": " + e.getMessage(), e);
            return Response.status(500).entity("{\"error\":\"Failed to build retry result\"}").build();
        } finally {
            PictureBookCancelRegistry.unregister(user, workObjectId, cancelToken);
        }
    }

    /**
     * GET /extract-checkpoints
     * Every unfinished extraction the caller owns — the checkpoint notes a cancelled, interrupted
     * or partially-failed run left behind before any book existed. Rows: workObjectId, workName,
     * workMissing, startOffset, endOffset, chunksProcessed, totalChunks, sceneCount, failedCount,
     * complete, updatedAt. Scene payloads are not included.
     */
    @RolesAllowed({"admin", "user"})
    @GET
    @Path("/extract-checkpoints")
    @Produces(MediaType.APPLICATION_JSON)
    public Response listExtractCheckpoints(@Context HttpServletRequest request) {
        BaseRecord user = ServiceUtil.getPrincipalUser(request);
        return Response.status(200)
            .entity(JSONUtil.exportObject(PictureBookUtil.listExtractCheckpoints(user))).build();
    }

    /**
     * GET /{workObjectId}/extract-checkpoints
     * The checkpoints for ONE source document (whole-document plus any chapter ranges), same row
     * shape as the user-wide list. Empty array when there is nothing to resume or discard.
     */
    @RolesAllowed({"admin", "user"})
    @GET
    @Path("/{workObjectId:[0-9A-Za-z\\-]+}/extract-checkpoints")
    @Produces(MediaType.APPLICATION_JSON)
    public Response describeExtractCheckpoints(@PathParam("workObjectId") String workObjectId,
            @Context HttpServletRequest request) {
        BaseRecord user = ServiceUtil.getPrincipalUser(request);
        return Response.status(200)
            .entity(JSONUtil.exportObject(PictureBookUtil.describeExtractCheckpoints(user, workObjectId))).build();
    }

    /**
     * DELETE /{workObjectId}/extract-checkpoints?startOffset=&endOffset=
     * Discard a checkpoint without starting another extraction (the only prior way to remove one
     * was {@code extract-scenes-only?fresh=true}). No range = the whole-document note; a range =
     * that chapter's note. Returns {@code {"deleted": n}}.
     */
    @RolesAllowed({"admin", "user"})
    @DELETE
    @Path("/{workObjectId:[0-9A-Za-z\\-]+}/extract-checkpoints")
    @Produces(MediaType.APPLICATION_JSON)
    public Response discardExtractCheckpoint(@PathParam("workObjectId") String workObjectId,
            @QueryParam("startOffset") Integer startOffset,
            @QueryParam("endOffset") Integer endOffset,
            @Context HttpServletRequest request) {
        BaseRecord user = ServiceUtil.getPrincipalUser(request);
        try {
            int deleted = PictureBookUtil.discardExtractCheckpoint(user, workObjectId, startOffset, endOffset);
            return Response.status(200).entity("{\"deleted\":" + deleted + "}").build();
        } catch (PictureBookException e) {
            return handlePictureBookException(e);
        }
    }

    private BaseRecord retryResult(PictureBookUtil.ScenesOnlyResult r, SummarizeProgress progress)
            throws FieldException, ValueException, ModelNotFoundException {
        BaseRecord out = PictureBookUtil.buildResult();
        out.set("sceneList", r.scenes);
        out.set("extractionComplete", r.complete);
        out.set("chunksProcessed", progress != null ? progress.getCurrent() : -1);
        out.set("chunked", r.chunked);
        if (r.failedExtractions != null && !r.failedExtractions.isEmpty()) {
            out.set("failedExtractions", r.failedExtractions);
        }
        return out;
    }

    /**
     * POST /{workObjectId}/extract-chunked
     * Chunked scene extraction — delegates to PictureBookUtil.extractChunked.
     * Kept for backward compatibility; extract-scenes-only now auto-chunks.
     */
    @RolesAllowed({"admin", "user"})
    @POST
    @Path("/{workObjectId:[0-9A-Za-z\\-]+}/extract-chunked")
    @Produces(MediaType.APPLICATION_JSON)
    @Consumes(MediaType.APPLICATION_JSON)
    public Response extractChunked(@PathParam("workObjectId") String workObjectId,
            String json, @Context HttpServletRequest request) {
        BaseRecord user = ServiceUtil.getPrincipalUser(request);

        String chatConfigName = null;
        String seriesObjectId = null;
        BaseRecord params = parseParams(json);
        if (params != null) {
            chatConfigName = params.get("chatConfig");
            /// N-series item 4: forwarded verbatim to seed the cross-chapter roster from the series
            /// baseline cast (resolution stays in Objects7). Absent/blank = in-run-only, as before.
            seriesObjectId = params.get("seriesObjectId");
        }
        // Admission after the (side-effect-free) body parse, before the sync call: 404 work -> both llm tiers.
        try {
            PictureBookUtil.checkExtractLlmAdmission(user, workObjectId, chatConfigName);
        } catch (PictureBookException e) {
            return handlePictureBookException(e);
        }

        // KI-10: see extractScenesOnly()'s identical registration pattern.
        SummarizeProgress cancelToken = PictureBookCancelRegistry.register(user, workObjectId);
        try {
            BaseRecord result = PictureBookUtil.extractChunked(user, workObjectId, chatConfigName, cancelToken, seriesObjectId);
            return Response.status(200).entity(toJson(result)).build();
        } catch (PictureBookException e) {
            return handlePictureBookException(e);
        } finally {
            PictureBookCancelRegistry.unregister(user, workObjectId, cancelToken);
        }
    }

    /**
     * POST /{workObjectId}/create-from-scenes
     * Takes the user-curated scene list from Step 2 and imports it into the V3 book named by
     * {@code pb2BookObjectId} (REQUIRED - 400 when blank, 404 unknown book, 403 not the book's updater,
     * all before anything is written; I-1 / KI-89 (b)): creates the scene group + scene notes, extracts +
     * creates charPerson records, saves meta, builds the graph and queues the compose job.
     * Body: { pb2BookObjectId, bookName, chatConfig, genre, sceneList: [...], characters: [...] }
     */
    @RolesAllowed({"admin", "user"})
    @POST
    @Path("/{workObjectId:[0-9A-Za-z\\-]+}/create-from-scenes")
    @Produces(MediaType.APPLICATION_JSON)
    @Consumes(MediaType.APPLICATION_JSON)
    public Response createFromScenes(@PathParam("workObjectId") String workObjectId,
            String json, @Context HttpServletRequest request, @Context ServletContext context) {
        BaseRecord user = ServiceUtil.getPrincipalUser(request);

        String chatConfigName = null;
        String genre = null;
        String bookName = null;
        String pb2BookObjectId = null;
        List<Map<String, Object>> sceneList = new ArrayList<>();
        List<Map<String, Object>> charDataList = new ArrayList<>();
        BaseRecord params = parseParams(json);
        if (params != null) {
            chatConfigName = params.get("chatConfig");
            genre = params.get("genre");
            bookName = params.get("bookName");
            pb2BookObjectId = params.get("pb2BookObjectId");
            Object sl = params.get("sceneList");
            if (sl instanceof List) {
                for (Object item : (List<?>) sl) {
                    sceneList.add(toMap(item));
                }
            }
            Object cl = params.get("characters");
            if (cl instanceof List) {
                for (Object item : (List<?>) cl) {
                    charDataList.add(toMap(item));
                }
            }
        }

        // KI-30: threaded down to createCharPerson so it can obtain an OlioContext for
        // CharacterUtil.randomPerson() - same init param GameService already reads for the same
        // purpose (OlioContextUtil.getOlioContext(user, ...)).
        String dataPath = context.getInitParameter("datagen.path");

        try {
            // V3 §9.1 / P4-4: the import result plus composeJob | composeJobError; the facade never fails
            // the import because the compose job could not be queued.
            Map<String, Object> out = PbServiceFacade.createFromScenesAndCompose(user, workObjectId, chatConfigName, genre,
                    bookName, sceneList, charDataList, dataPath, pb2BookObjectId);
            return Response.status(200).entity(JSONUtil.exportObject(out)).build();
        } catch (PictureBookException e) {
            return handlePictureBookException(e);
        } catch (RuntimeException e) {
            org.cote.accountmanager.exceptions.ServiceDisabledException.rethrowIfDisabled(e);
            return unexpectedFailure("createFromScenes", e);
        }
    }

    /** Converts a deserialized list item (BaseRecord or Map) into a plain Map for PictureBookUtil. */
    @SuppressWarnings("unchecked")
    private Map<String, Object> toMap(Object item) {
        Map<String, Object> m = new java.util.LinkedHashMap<>();
        if (item instanceof BaseRecord) {
            BaseRecord r = (BaseRecord) item;
            for (FieldType f : r.getFields()) m.put(f.getName(), r.get(f.getName()));
        } else if (item instanceof Map) {
            m.putAll((Map<String, Object>) item);
        }
        return m;
    }

    /** The {@code SDAPIEnumType} name the deployment pins in the {@code sd.server.apiType} init-param. */
    private static String resolveSdApiType(ServletContext context) {
        return context.getInitParameter("sd.server.apiType");
    }

    /**
     * The SD backend URL: the DB-backed {@code ServerConfigUtil.SERVER_SD} connection, falling back to
     * the {@code sd.server} init-param. One resolution for every SD-touching route in this service, so
     * the single-node executor renders against the same server as the scene pipeline.
     */
    private static String resolveSdServer(ServletContext context) {
        return ServerConfigUtil.getServerUrl(ServerConfigUtil.SERVER_SD, context.getInitParameter("sd.server"));
    }

    /**
     * POST /{key}/cancel
     * KI-10: cancel an in-flight extraction ({@code /extract-scenes-only}, {@code /extract-chunked})
     * call. {@code key} must be the exact workObjectId the
     * client passed to the call it wants to cancel — the client always already has this value
     * (it's the path param of the call being cancelled), so no separate session/token bookkeeping
     * is needed, unlike {@code ChatService}'s session-scoped {@code summarizingRefs}. A 200 with
     * {@code cancelled:false} (not an error) is returned when there's nothing in-flight for that
     * key — e.g. the call already finished, or the client raced the cancel ahead of the call
     * actually registering.
     *
     * <p>The key is scoped to the authenticated principal ({@link PictureBookCancelRegistry}).
     * Before 2026-08-14 the principal was fetched and discarded here and the registry was a flat
     * process-wide map, so any authenticated user could cancel any other user's in-flight
     * extraction by supplying its id. A cancel for a key owned by someone else now returns the
     * same {@code cancelled:false} an unknown key returns, so it discloses nothing.
     */
    @RolesAllowed({"admin", "user"})
    @POST
    @Path("/{key:[0-9A-Za-z\\-]+}/cancel")
    @Produces(MediaType.APPLICATION_JSON)
    public Response cancel(@PathParam("key") String key, @Context HttpServletRequest request) {
        BaseRecord user = ServiceUtil.getPrincipalUser(request);
        boolean cancelled = PictureBookCancelRegistry.cancel(user, key);
        return Response.status(200).entity("{\"cancelled\":" + cancelled + "}").build();
    }

    /**
     * POST /scene/{sceneObjectId}/blurb
     * Regenerate scene blurb via LLM. Updates data.note.text (blurb key).
     */
    @RolesAllowed({"admin", "user"})
    @POST
    @Path("/scene/{sceneObjectId:[0-9A-Za-z\\-]+}/blurb")
    @Produces(MediaType.APPLICATION_JSON)
    @Consumes(MediaType.APPLICATION_JSON)
    public Response regenerateBlurb(@PathParam("sceneObjectId") String sceneObjectId,
            String json, @Context HttpServletRequest request) {
        BaseRecord user = ServiceUtil.getPrincipalUser(request);

        String chatConfigName = null;
        BaseRecord params = parseParams(json);
        if (params != null) {
            chatConfigName = params.get("chatConfig");
        }

        try {
            BaseRecord blurbResult = PictureBookUtil.regenerateBlurb(user, sceneObjectId, chatConfigName);
            return Response.status(200).entity(toJson(blurbResult)).build();
        } catch (PictureBookException e) {
            return handlePictureBookException(e);
        }
    }

    /**
     * GET /{bookObjectId}/scenes
     * Returns ordered scene list from .pictureBookMeta.
     * bookObjectId is the objectId of the book group under ~/PictureBooks/.
     */
    @RolesAllowed({"admin", "user"})
    @GET
    @Path("/{bookObjectId:[0-9A-Za-z\\-]+}/scenes")
    @Produces(MediaType.APPLICATION_JSON)
    public Response listScenes(@PathParam("bookObjectId") String bookObjectId,
            @Context HttpServletRequest request) {
        BaseRecord user = ServiceUtil.getPrincipalUser(request);
        try {
            List<Map<String, Object>> scenes = PictureBookUtil.listScenes(user, bookObjectId);
            return Response.status(200).entity(JSONUtil.exportObject(scenes)).build();
        } catch (PictureBookException e) {
            return handlePictureBookException(e);
        }
    }

    /**
     * GET /{bookObjectId}/characters
     * List a book's extracted characters for the "Manage Characters" review/edit screen —
     * objectId/name/gender/hasPortrait/apparelCount/per-apparel scene tags/failedApparel-or-
     * Statistics flags.
     */
    @RolesAllowed({"admin", "user"})
    @GET
    @Path("/{bookObjectId:[0-9A-Za-z\\-]+}/characters")
    @Produces(MediaType.APPLICATION_JSON)
    public Response listCharacters(@PathParam("bookObjectId") String bookObjectId,
            @Context HttpServletRequest request) {
        BaseRecord user = ServiceUtil.getPrincipalUser(request);
        try {
            List<Map<String, Object>> characters = PictureBookUtil.listCharacters(user, bookObjectId);
            return Response.status(200).entity(JSONUtil.exportObject(characters)).build();
        } catch (PictureBookException e) {
            return handlePictureBookException(e);
        }
    }

    /**
     * POST /{bookObjectId}/characters/merge
     *
     * <p>Fold duplicate extracted characters into one. Body:
     * {@code { keepObjectId: "...", mergeObjectIds: ["...", "..."] }}.
     *
     * <p>Exists because extraction cannot always tell that two references are the same person. The
     * chunked extractor refers to an unnamed character differently in different chunks ("Darby's
     * dad", "the father", "Dad"); PictureBookUtil now canonicalises the spellings that are
     * unambiguously equivalent, but a bare relation in a book with two families genuinely cannot be
     * resolved automatically and is deliberately left as a separate character. This is how the
     * reader resolves it.
     *
     * <p>Transport only: PictureBookUtil.mergeCharacters authorizes the book (UPDATE), derives the
     * characters group server-side, repoints both persisted representations of a scene's characters,
     * and deletes the duplicates. Nothing here decides anything.
     */
    @RolesAllowed({"admin", "user"})
    @POST
    @Path("/{bookObjectId:[0-9A-Za-z\\-]+}/characters/merge")
    @Produces(MediaType.APPLICATION_JSON)
    @Consumes(MediaType.APPLICATION_JSON)
    public Response mergeCharacters(@PathParam("bookObjectId") String bookObjectId,
            String json, @Context HttpServletRequest request) {
        BaseRecord user = ServiceUtil.getPrincipalUser(request);
        String keepObjectId = null;
        List<String> mergeObjectIds = new ArrayList<>();
        try {
            /// Read straight off the JSON rather than through olio.pictureBookRequest: the two
            /// fields this takes are a string and a string LIST, and adding a list field to that
            /// model for one endpoint is more surface than reading two keys.
            Map<String, Object> body = (json != null && !json.isBlank())
                    ? JSONUtil.getMap(json.getBytes(java.nio.charset.StandardCharsets.UTF_8),
                            String.class, Object.class)
                    : null;
            if (body != null) {
                Object k = body.get("keepObjectId");
                if (k instanceof String) keepObjectId = ((String) k).trim();
                Object m = body.get("mergeObjectIds");
                if (m instanceof List) {
                    for (Object o : (List<?>) m) {
                        if (o instanceof String && !((String) o).isBlank()) mergeObjectIds.add(((String) o).trim());
                    }
                }
            }
        } catch (Exception e) {
            org.cote.accountmanager.exceptions.ServiceDisabledException.rethrowIfDisabled(e);
            return Response.status(400).entity("{\"error\":true,\"message\":\"Malformed request body\"}").build();
        }
        if (keepObjectId == null || keepObjectId.isEmpty()) {
            return Response.status(400).entity("{\"error\":true,\"message\":\"keepObjectId is required\"}").build();
        }
        if (mergeObjectIds.isEmpty()) {
            return Response.status(400).entity("{\"error\":true,\"message\":\"mergeObjectIds is required\"}").build();
        }
        try {
            PictureBookUtil.MergeResult merged = PictureBookUtil.mergeCharacters(
                    user, bookObjectId, keepObjectId, mergeObjectIds);
            /// Report what actually moved, not a bare success flag: a merge that repointed no scenes,
            /// or could not delete a duplicate, is something the caller needs to see.
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("keptName", merged.keptName);
            out.put("mergedNames", merged.mergedNames);
            out.put("scenesRepointed", merged.scenesRepointed);
            out.put("metaUpdated", merged.metaUpdated);
            out.put("failedDeletes", merged.failedDeletes);
            return Response.status(200).entity(JSONUtil.exportObject(out)).build();
        } catch (PictureBookException e) {
            return handlePictureBookException(e);
        } catch (Exception e) {
            org.cote.accountmanager.exceptions.ServiceDisabledException.rethrowIfDisabled(e);
            return Response.status(500).entity("{\"error\":true,\"message\":\"" + e.getMessage() + "\"}").build();
        }
    }

    /**
     * DELETE /{bookObjectId}/character/{objectId}
     *
     * <p>Remove one extracted character from the book and detach it from every scene that names it.
     * Extraction sometimes yields non-people (an animal, an expression) that a merge cannot dispose
     * of because there is nothing to fold them into; this is the removal path.
     *
     * <p>Transport only: PictureBookUtil.deleteCharacter authorizes the book (UPDATE), derives the
     * characters group server-side, detaches the scene notes, the book meta and the PB2 graph, then
     * deletes the record.
     */
    @RolesAllowed({"admin", "user"})
    @DELETE
    @Path("/{bookObjectId:[0-9A-Za-z\\-]+}/character/{objectId:[0-9A-Za-z\\-]+}")
    @Produces(MediaType.APPLICATION_JSON)
    public Response deleteCharacter(@PathParam("bookObjectId") String bookObjectId,
            @PathParam("objectId") String objectId, @Context HttpServletRequest request) {
        BaseRecord user = ServiceUtil.getPrincipalUser(request);
        try {
            PictureBookUtil.DeleteCharacterResult res = PictureBookUtil.deleteCharacter(user, bookObjectId, objectId);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("deleted", res.deleted);
            out.put("deletedName", res.deletedName);
            out.put("scenesDetached", res.scenesDetached);
            out.put("metaUpdated", res.metaUpdated);
            out.put("bindingsRemoved", res.bindingsRemoved);
            out.put("nodesRemoved", res.nodesRemoved);
            out.put("artifactsRemoved", res.artifactsRemoved);
            return Response.status(200).entity(JSONUtil.exportObject(out)).build();
        } catch (PictureBookException e) {
            return handlePictureBookException(e);
        } catch (Exception e) {
            org.cote.accountmanager.exceptions.ServiceDisabledException.rethrowIfDisabled(e);
            return Response.status(500).entity("{\"error\":true,\"message\":\"" + e.getMessage() + "\"}").build();
        }
    }

    /**
     * PUT /character/{objectId}/apparel/{apparelObjectId}/scene-tag
     * Tag an apparel entry with the scene index it should first apply from (see
     * PictureBookUtil.selectSceneApparel). Used by the character editor after generating a new
     * outfit via the existing outfitBuilder.js flow. Body: { sceneIndex: n }
     */
    @RolesAllowed({"admin", "user"})
    @PUT
    @Path("/character/{objectId:[0-9A-Za-z\\-]+}/apparel/{apparelObjectId:[0-9A-Za-z\\-]+}/scene-tag")
    @Produces(MediaType.APPLICATION_JSON)
    @Consumes(MediaType.APPLICATION_JSON)
    public Response tagApparelSceneIndex(@PathParam("objectId") String objectId,
            @PathParam("apparelObjectId") String apparelObjectId,
            String json, @Context HttpServletRequest request) {
        BaseRecord user = ServiceUtil.getPrincipalUser(request);
        BaseRecord params = parseParams(json);
        // KI-25's trap, not a null check: sceneIndex is an int field, so an ABSENT one reads back as 0,
        // never null. hasField() is the only thing that distinguishes "not sent" from "sent as 0" — and
        // 0 is a legitimate value here (scene 1). The previous `== null` guard could never fire once the
        // field existed, and before 2026-08-17 the field was not declared on olio.pictureBookRequest at
        // all, so it was dropped by the deserializer and the guard fired on EVERY request instead.
        if (params == null || !params.hasField("sceneIndex")) {
            return Response.status(400).entity("{\"error\":true,\"message\":\"sceneIndex is required\"}").build();
        }
        int sceneIndex = ((Number) params.get("sceneIndex")).intValue();
        try {
            // The character objectId in the path is now PASSED, not discarded: PictureBookUtil
            // authorizes the owning character's BOOK (PB2 §5.6's last REST authorization gap) and
            // refuses an apparel that is not in that character's store. Before 2026-08-17 this
            // resolved an apparel record by objectId with no book check at all.
            boolean ok = PictureBookUtil.tagApparelSceneIndex(user, objectId, apparelObjectId, sceneIndex);
            BaseRecord result = PictureBookUtil.buildResult();
            result.set("tagged", ok);
            return Response.status(200).entity(toJson(result)).build();
        } catch (PictureBookException e) {
            return handlePictureBookException(e);
        } catch (Exception e) {
            org.cote.accountmanager.exceptions.ServiceDisabledException.rethrowIfDisabled(e);
            return Response.status(500).entity("{\"error\":true,\"message\":\"" + e.getMessage() + "\"}").build();
        }
    }

    /**
     * GET /{bookObjectId}/settings
     * Returns the image generation settings stored on this book's meta ({@code sdConfig} key — the
     * PB1 writer was deleted 2026-11-14, §24 C-1, so only a book whose meta predates that has one;
     * see PictureBookUtil.getBookSdConfig), or {} if none. bookObjectId is EITHER the PB1
     * book-group objectId OR the olio.pb.book objectId, exactly as /scenes and /characters accept
     * (PictureBookUtil.resolveBookGroupEither) — the wizard's resume path holds the pb.book objectId
     * when opened from a PB2 surface.
     */
    @RolesAllowed({"admin", "user"})
    @GET
    @Path("/{bookObjectId:[0-9A-Za-z\\-]+}/settings")
    @Produces(MediaType.APPLICATION_JSON)
    public Response getBookSdConfig(@PathParam("bookObjectId") String bookObjectId,
            @Context HttpServletRequest request) {
        BaseRecord user = ServiceUtil.getPrincipalUser(request);
        try {
            BaseRecord sdConfig = PictureBookUtil.getBookSdConfig(user, bookObjectId);
            return Response.status(200).entity(sdConfig != null ? toJson(sdConfig) : "{}").build();
        } catch (PictureBookException e) {
            return handlePictureBookException(e);
        }
    }

    /**
     * PUT /{bookObjectId}/scenes/order
     * Reorder scenes. Body: { scenes: ["objectId1", ...] }
     */
    @RolesAllowed({"admin", "user"})
    @PUT
    @Path("/{bookObjectId:[0-9A-Za-z\\-]+}/scenes/order")
    @Produces(MediaType.APPLICATION_JSON)
    @Consumes(MediaType.APPLICATION_JSON)
    public Response reorderScenes(@PathParam("bookObjectId") String bookObjectId,
            String json, @Context HttpServletRequest request) {
        BaseRecord user = ServiceUtil.getPrincipalUser(request);

        List<String> newOrder = new ArrayList<>();
        BaseRecord params = parseParams(json);
        if (params != null) {
            Object scenesObj = params.get("scenes");
            if (scenesObj instanceof List) {
                for (Object o : (List<?>) scenesObj) {
                    if (o instanceof String) newOrder.add((String) o);
                }
            }
        }

        try {
            BaseRecord result = PictureBookUtil.reorderScenes(user, bookObjectId, newOrder);
            return Response.status(200).entity(toJson(result)).build();
        } catch (PictureBookException e) {
            return handlePictureBookException(e);
        }
    }

    /**
     * PUT /scene/{sceneObjectId}/status
     * Persist a client-driven scene status (accepted/skipped/pending/etc.) so the wizard's
     * progress survives a reload/reopen. Body: { status: "accepted" }
     */
    @RolesAllowed({"admin", "user"})
    @PUT
    @Path("/scene/{sceneObjectId:[0-9A-Za-z\\-]+}/status")
    @Produces(MediaType.APPLICATION_JSON)
    @Consumes(MediaType.APPLICATION_JSON)
    public Response setSceneStatus(@PathParam("sceneObjectId") String sceneObjectId,
            String json, @Context HttpServletRequest request) {
        BaseRecord user = ServiceUtil.getPrincipalUser(request);
        BaseRecord params = parseParams(json);
        String status = params != null ? params.get("status") : null;
        try {
            PictureBookUtil.setSceneStatus(user, sceneObjectId, status);
            BaseRecord result = PictureBookUtil.buildResult();
            return Response.status(200).entity(toJson(result)).build();
        } catch (PictureBookException e) {
            return handlePictureBookException(e);
        }
    }

    /**
     * PUT /scene/{sceneObjectId}/config-override
     * Persist a per-scene SPARSE image-config override — the top tier of the PB2 config-precedence
     * merge (PbConfigUtil.resolveEffectiveConfig) for a ChapBook scene, which has no sceneNode of its
     * own. Body: { configOverride: "<sparse olio.sd.config JSON>" }; an absent/blank value clears it.
     *
     * <p>Transport only: the override is read as a STRING and handed to Objects7 verbatim. It is
     * deliberately NOT deserialized into an olio.sd.config record here — a materialized record carries
     * every defaulted field, which would make "overridden" indistinguishable from "default" and defeat
     * the sparse design (see PbConfigUtil and the olio.pb.scene.configOverride field description). All
     * validation (that the string is well-formed sparse olio.sd.config JSON) and the authorized,
     * PATCH-shaped persistence live in PbBookUtil.setSceneConfigOverride.
     */
    @RolesAllowed({"admin", "user"})
    @PUT
    @Path("/scene/{sceneObjectId:[0-9A-Za-z\\-]+}/config-override")
    @Produces(MediaType.APPLICATION_JSON)
    @Consumes(MediaType.APPLICATION_JSON)
    public Response setSceneConfigOverride(@PathParam("sceneObjectId") String sceneObjectId,
            String json, @Context HttpServletRequest request) {
        BaseRecord user = ServiceUtil.getPrincipalUser(request);
        if (user == null) return errorResponse(401, "Unauthorized");
        BaseRecord params = parseParams(json);
        String configOverride = (params != null ? params.get("configOverride") : null);
        try {
            boolean ok = PbBookUtil.setSceneConfigOverride(user, sceneObjectId, configOverride);
            return Response.status(200).entity("{\"updated\":" + ok + "}").build();
        } catch (PictureBookException e) {
            return handlePictureBookException(e);
        }
    }

    /**
     * GET /{bookGroupObjectId}/pb2
     * Resolve a PB1 book group objectId to the corresponding olio.pb.book.
     * Returns {pb2BookObjectId, slug, bookName}, or 404 if no PB2 book has been created for this group.
     * Used by the workflow graph UI to bridge the PB1 auth.group objectId (in the URL) to the
     * olio.pb.book objectId required by the Phase 4 workflow endpoints.
     */
    @RolesAllowed({"admin", "user"})
    @GET
    @Path("/{bookGroupObjectId:[0-9A-Za-z\\-]+}/pb2")
    @Produces(MediaType.APPLICATION_JSON)
    public Response getBookInfo(@PathParam("bookGroupObjectId") String bookGroupObjectId,
            @Context HttpServletRequest request) {
        BaseRecord user = ServiceUtil.getPrincipalUser(request);
        try {
            return Response.status(200)
                .entity(JSONUtil.exportObject(PbServiceFacade.bookInfo(user, bookGroupObjectId))).build();
        } catch (PictureBookException e) {
            return handlePictureBookException(e);
        }
    }

    // ═══════════════════════════════════════════════════════════════════
    // PB2 PHASE 4 — the workflow graph, over the olio.pb.* models
    //
    // Every one of these is a thin delegate to PbServiceFacade (Objects7). None of them reads a
    // model, builds a query, or makes an authorization decision here, and that is deliberate:
    //
    //   * The KI-67 disposition is that every PB2 list is reached from an AUTHORIZED read of the
    //     book. PbServiceFacade.requireBook does that read with AccessPoint.find (which runs
    //     canRead on its result) and 404s otherwise, so the constraint lives in Objects7 where it
    //     cannot be forgotten per endpoint. If it lived here it would have to be re-typed eight
    //     times and would be a business rule in a transport class.
    //   * NO generic /rest/model/search over olio.pb.* is exposed, and NO endpoint accepts a
    //     caller-supplied groupId or organizationId to list on. The book objectId in the path is
    //     the only addressable root; a node or artifact belonging to a different book is a 404.
    //
    // Response bodies are the facade's DTO maps via JSONUtil.exportObject, matching /scenes and
    // /characters. Artifact bytes are never inlined - the DTO carries dataObjectId and the existing
    // resource route serves the content.
    // ═══════════════════════════════════════════════════════════════════

    /**
     * GET /{bookObjectId}/workflow
     * The book's whole workflow graph: nodes (with both the persisted status and the recomputed one)
     * and edges. bookObjectId is the olio.pb.book objectId, not the PB1 book group.
     */
    @RolesAllowed({"admin", "user"})
    @GET
    @Path("/{bookObjectId:[0-9A-Za-z\\-]+}/workflow")
    @Produces(MediaType.APPLICATION_JSON)
    public Response getWorkflow(@PathParam("bookObjectId") String bookObjectId,
            @Context HttpServletRequest request) {
        BaseRecord user = ServiceUtil.getPrincipalUser(request);
        try {
            return Response.status(200)
                .entity(JSONUtil.exportObject(PbServiceFacade.workflowView(user, bookObjectId))).build();
        } catch (PictureBookException e) {
            return handlePictureBookException(e);
        }
    }

    /**
     * GET /{bookObjectId}/workflow/node/{nodeObjectId}
     * One node in detail: bindings, and the artifact revision chain per role.
     */
    @RolesAllowed({"admin", "user"})
    @GET
    @Path("/{bookObjectId:[0-9A-Za-z\\-]+}/workflow/node/{nodeObjectId:[0-9A-Za-z\\-]+}")
    @Produces(MediaType.APPLICATION_JSON)
    public Response getWorkflowNode(@PathParam("bookObjectId") String bookObjectId,
            @PathParam("nodeObjectId") String nodeObjectId, @Context HttpServletRequest request) {
        BaseRecord user = ServiceUtil.getPrincipalUser(request);
        try {
            return Response.status(200)
                .entity(JSONUtil.exportObject(PbServiceFacade.nodeView(user, bookObjectId, nodeObjectId))).build();
        } catch (PictureBookException e) {
            return handlePictureBookException(e);
        }
    }

    /**
     * GET /{bookObjectId}/artifact/{artifactObjectId}
     * One artifact's provenance: revision, seed, contentHash, dimensions, the sanitized
     * generatorRequest and the sdConfigSnapshot. Never the bytes.
     */
    @RolesAllowed({"admin", "user"})
    @GET
    @Path("/{bookObjectId:[0-9A-Za-z\\-]+}/artifact/{artifactObjectId:[0-9A-Za-z\\-]+}")
    @Produces(MediaType.APPLICATION_JSON)
    public Response getArtifact(@PathParam("bookObjectId") String bookObjectId,
            @PathParam("artifactObjectId") String artifactObjectId, @Context HttpServletRequest request) {
        BaseRecord user = ServiceUtil.getPrincipalUser(request);
        try {
            return Response.status(200)
                .entity(JSONUtil.exportObject(PbServiceFacade.artifactView(user, bookObjectId, artifactObjectId)))
                .build();
        } catch (PictureBookException e) {
            return handlePictureBookException(e);
        }
    }

    /**
     * GET /{bookObjectId}/stale
     * Every node whose recomputed status is STALE. A node that has never succeeded is NOT stale
     * (inputHash is null until the first success) — see PbServiceFacade.listStale.
     */
    @RolesAllowed({"admin", "user"})
    @GET
    @Path("/{bookObjectId:[0-9A-Za-z\\-]+}/stale")
    @Produces(MediaType.APPLICATION_JSON)
    public Response listStale(@PathParam("bookObjectId") String bookObjectId,
            @Context HttpServletRequest request) {
        BaseRecord user = ServiceUtil.getPrincipalUser(request);
        try {
            return Response.status(200)
                .entity(JSONUtil.exportObject(PbServiceFacade.listStale(user, bookObjectId))).build();
        } catch (PictureBookException e) {
            return handlePictureBookException(e);
        }
    }

    /**
     * GET /{bookObjectId}/affected-by/{refModel}/{refObjectId}
     * What an edit to one bound record (e.g. olio.charPerson/{objectId}) touches in this book: bound
     * nodes, whether the scan sees it as drifted, and the scene indexes downstream (V3 P1-10). The
     * refModel segment is shaped by the path regex; the facade additionally refuses an unregistered
     * model name with 400 before any scan runs.
     */
    @RolesAllowed({"admin", "user"})
    @GET
    @Path("/{bookObjectId:[0-9A-Za-z\\-]+}/affected-by/{refModel:[a-z]+(\\.[A-Za-z0-9]+)+}/{refObjectId:[0-9A-Za-z\\-]+}")
    @Produces(MediaType.APPLICATION_JSON)
    public Response affectedByRecord(@PathParam("bookObjectId") String bookObjectId,
            @PathParam("refModel") String refModel,
            @PathParam("refObjectId") String refObjectId,
            @Context HttpServletRequest request) {
        BaseRecord user = ServiceUtil.getPrincipalUser(request);
        try {
            return Response.status(200)
                .entity(JSONUtil.exportObject(PbServiceFacade.affectedByRecord(user, bookObjectId, refModel, refObjectId))).build();
        } catch (PictureBookException e) {
            return handlePictureBookException(e);
        }
    }

    /**
     * POST /{bookObjectId}/node/{nodeObjectId}/regenerate
     * Regenerate a node: opens an olio.pb.run for it and executes it synchronously against the SD
     * backend resolved the same way as /scene/{id}/generate, producing a new artifact revision and
     * marking downstream nodes STALE. Response is the executor DTO with the run's objectId/status and
     * {@code executed:true}. A pinned node is refused with 409 before anything is written; a
     * non-executable node type is 501; no SD backend configured is 500; an executor failure closes the
     * run FAILED and returns the executor's own status. (Before V3 P1-3 this only marked STALE.)
     */
    @RolesAllowed({"admin", "user"})
    @POST
    @Path("/{bookObjectId:[0-9A-Za-z\\-]+}/node/{nodeObjectId:[0-9A-Za-z\\-]+}/regenerate")
    @Produces(MediaType.APPLICATION_JSON)
    public Response regenerateNode(@PathParam("bookObjectId") String bookObjectId,
            @PathParam("nodeObjectId") String nodeObjectId, @Context HttpServletRequest request,
            @Context ServletContext context) {
        BaseRecord user = ServiceUtil.getPrincipalUser(request);
        try {
            return Response.status(200)
                .entity(JSONUtil.exportObject(PbServiceFacade.requestRegenerate(user, bookObjectId, nodeObjectId,
                    resolveSdApiType(context), resolveSdServer(context))))
                .build();
        } catch (PictureBookException e) {
            return handlePictureBookException(e);
        }
    }

    /**
     * POST /{bookObjectId}/scene/{sceneObjectId}/render
     * Asynchronous render of one scene through the graph (V3 §21, P1-6). The scene's graph node is the
     * terminal; its upstream closure (portraits, prompts, strips) is planned from a fresh drift scan and
     * only the nodes that are PENDING/READY/STALE/FAILED and unpinned are executed. Opens an olio.pb.run
     * (PENDING, pointed to by workflow.lastRun) and queues a {@code pb.render} job on the shared
     * AsyncJobRegistry; returns 202 {jobId, runObjectId, planned...} immediately. Poll
     * {@code GET /rest/job/{jobId}} for stage progress, or read the run. The scene's terminal is its
     * RENDER_PLAN node, created on first use together with the workflow (P10-B 1) - a book straight out of
     * the wizard renders without any prior Plan step; the body also carries {@code nodeObjectId} and
     * {@code nodeMaterialized}. 404 book/scene, 403 no update grant, 409 node pinned / nothing to
     * render / a planned node is RUNNING, 429 the principal's concurrent-job cap, 500 no SD backend.
     * Cancel through
     * {@code POST /{book}/run/{runObjectId}/cancel} or {@code POST /rest/job/{jobId}/cancel}.
     * <p>
     * {@code ?force=true}: re-roll the scene's node even when it is current (an explicit per-scene
     * re-render from the reader, the same contract as the ChapBook page path). A pinned node is still a
     * 409 ({@code pinned} count) until it is unpinned; force never overrides a pin. The SD backend and
     * config still come from the server, never the caller.
     * <p>
     * Body (optional, §6.C 226 a): {@code { chatConfigName }} - the {@code olio.llm.chatConfig} the run is
     * opened with (the visual-QA hook routes the vision model through its connection); absent = the
     * user's default analysis config, unknown name = 404, malformed JSON = 400. The response and
     * {@code GET /run/{id}} carry {@code chatConfig {objectId, name}} when one was set. {@code variants}
     * (§24 I-6, optional): the finals to render per attempt instead of the preset's count - an integer from 1
     * to the preset's {@code maxVariants}, else 400 with the range in the message (never clamped); echoed as
     * {@code variantsOverride}. A current node whose previous attempt left a {@code VARIANT_FAILED} hole is
     * filled on a {@code force} re-render rather than re-rolled ({@code resumedAttempt} on the node result).
     */
    @RolesAllowed({"admin", "user"})
    @POST
    @Path("/{bookObjectId:[0-9A-Za-z\\-]+}/scene/{sceneObjectId:[0-9A-Za-z\\-]+}/render")
    @Produces(MediaType.APPLICATION_JSON)
    public Response renderScene(@PathParam("bookObjectId") String bookObjectId,
            @PathParam("sceneObjectId") String sceneObjectId,
            @QueryParam("force") @DefaultValue("false") boolean force, String json,
            @Context HttpServletRequest request, @Context ServletContext context) {
        BaseRecord user = ServiceUtil.getPrincipalUser(request);
        /// Principal first (the affectedByRecord order): the body-shape 400s below never answer an anonymous caller.
        if (user == null) return errorResponse(401, "Unauthorized");
        Map<String, Object> body = bodyMap(json);
        if (body == null) {
            return malformedBody();
        }
        try {
            return Response.status(202)
                .entity(JSONUtil.exportObject(PbServiceFacade.requestSceneRender(user, bookObjectId, sceneObjectId,
                    resolveSdApiType(context), resolveSdServer(context), force, chatConfigNameOf(body), variantsOf(body))))
                .build();
        } catch (PictureBookException e) {
            return handlePictureBookException(e);
        }
    }

    /**
     * POST /{bookObjectId}/scene/{sceneObjectId}/regenerate-background
     * Background-only regenerate of one scene (design §22, §24 I-8): re-executes the scene's RENDER_PLAN node,
     * forced, rendering a new BASE with a new seed and re-running each actor's ACTOR_REGION pass with the seed it
     * had on the scene's selected final, so the background changes and the actors come back as they were. 202 with
     * the same body as {@code /render} plus {@code regenerate: "background"}; poll the job. Gates in the scene
     * render's order (401, 404 book / scene, 403 update, config 404, 409 pinned), then 409 when the scene's node is
     * not a V3 RENDER_PLAN node or has no selected render yet ("render it first"). One variant, always.
     * <p>
     * Body (optional): {@code { chatConfigName }} as for {@code /render}; malformed JSON = 400. No {@code variants}
     * and no {@code force}: a regenerate is always one forced variant.
     */
    @RolesAllowed({"admin", "user"})
    @POST
    @Path("/{bookObjectId:[0-9A-Za-z\\-]+}/scene/{sceneObjectId:[0-9A-Za-z\\-]+}/regenerate-background")
    @Produces(MediaType.APPLICATION_JSON)
    public Response regenerateSceneBackground(@PathParam("bookObjectId") String bookObjectId,
            @PathParam("sceneObjectId") String sceneObjectId, String json,
            @Context HttpServletRequest request, @Context ServletContext context) {
        BaseRecord user = ServiceUtil.getPrincipalUser(request);
        if (user == null) return errorResponse(401, "Unauthorized");
        Map<String, Object> body = bodyMap(json);
        if (body == null) {
            return malformedBody();
        }
        try {
            return Response.status(202)
                .entity(JSONUtil.exportObject(PbServiceFacade.requestRegenerateBackground(user, bookObjectId, sceneObjectId,
                    resolveSdApiType(context), resolveSdServer(context), chatConfigNameOf(body))))
                .build();
        } catch (PictureBookException e) {
            return handlePictureBookException(e);
        }
    }

    /**
     * {@code body.chatConfigName} trimmed, or null when absent / blank - the {@code pbChatConfig.js} convention
     * (267). The render routes' body is optional (§6.C 226 a): {@link #bodyMap} gives an empty map for the
     * no-body callers they have always had and null for text that is not a JSON object (400).
     */
    private static String chatConfigNameOf(Map<String, Object> body) {
        String s = (body != null ? bodyString(body, "chatConfigName") : null);
        return (s != null && !s.isBlank() ? s.trim() : null);
    }

    /**
     * {@code body.variants} (§24 I-6, {@code olio.pictureBookRequest.variants}): the per-request override of the
     * preset's variant count, or null when absent / null. Transport-level shape check only - a JSON number that is
     * not an integer, or anything that is not a number (a numeric string is accepted), is a 400 here; the range
     * (1 to the preset's {@code maxVariants}) is the facade's ({@code PbServiceFacade.validateVariants}), which
     * knows the preset the attempt will render with.
     */
    private static Integer variantsOf(Map<String, Object> body) {
        Object v = (body != null ? body.get("variants") : null);
        if (v == null) {
            return null;
        }
        if (v instanceof Number) {
            Number n = (Number) v;
            double d = n.doubleValue();
            if (d != Math.rint(d) || d < Integer.MIN_VALUE || d > Integer.MAX_VALUE) {
                throw new PictureBookException(400, "variants must be an integer; got " + v);
            }
            return Integer.valueOf(n.intValue());
        }
        if (v instanceof String && ((String) v).trim().matches("-?\\d{1,9}")) {
            return Integer.valueOf(((String) v).trim());
        }
        throw new PictureBookException(400, "variants must be an integer; got " + v);
    }

    /**
     * POST /{bookObjectId}/scene/{sceneObjectId}/plan
     * The plan inspector (V3 §12-§15, §18; P2-4): builds the scene's RenderPlan exactly as a render would
     * and returns it without rendering - canvas, preset, style, config snapshot, model picks with their
     * candidate trail, strategy, the compiled prompt per stage, degradations - plus {@code estimate}
     * (§18, measured when this JVM has rendered that server/family before) and {@code contentHash}.
     * Body (optional, sparse): { preset: "draft|standard|final", promptOverride, raw: true|false, model }.
     * 404 book/scene (a scene of another book is 404), 400 unknown preset, 409 the book's style chain is
     * not fully readable, 500 no SD backend. Read-only: nothing is persisted and the SD server is never
     * contacted beyond its model list, which is cached.
     */
    @RolesAllowed({"admin", "user"})
    @POST
    @Path("/{bookObjectId:[0-9A-Za-z\\-]+}/scene/{sceneObjectId:[0-9A-Za-z\\-]+}/plan")
    @Produces(MediaType.APPLICATION_JSON)
    @Consumes(MediaType.APPLICATION_JSON)
    public Response planScene(@PathParam("bookObjectId") String bookObjectId,
            @PathParam("sceneObjectId") String sceneObjectId, String json,
            @Context HttpServletRequest request, @Context ServletContext context) {
        BaseRecord user = ServiceUtil.getPrincipalUser(request);
        Map<String, Object> body = null;
        if (json != null && !json.isBlank()) {
            body = JSONUtil.getMap(json.getBytes(java.nio.charset.StandardCharsets.UTF_8), String.class, Object.class);
            if (body == null) {
                return Response.status(400).entity("{\"error\":true,\"message\":\"Malformed request body\"}").build();
            }
        }
        try {
            return Response.status(200)
                .entity(JSONUtil.exportObject(PbServiceFacade.planScene(user, bookObjectId, sceneObjectId, body,
                    resolveSdApiType(context), resolveSdServer(context))))
                .build();
        } catch (PictureBookException e) {
            return handlePictureBookException(e);
        }
    }

    /**
     * POST /{bookObjectId}/scene/{sceneObjectId}/render-plan
     * Render the scene from its RenderPlan, synchronously (V3 §12, §16, §20; P2-5): the scene's RENDER_PLAN
     * node is created on first use, the plan is persisted as its {@code renderPlan} artifact BEFORE anything
     * is sent, the BASE stage goes through the renderer adapter (TEXT_ONLY; one image) and the image is
     * recorded as the node's {@code base} artifact. Body (optional, §6.C 226 a): {@code { chatConfigName }} -
     * the {@code olio.llm.chatConfig} the run is opened with (absent = the user's default analysis config,
     * unknown = 404, malformed = 400) and {@code variants} (§24 I-6: the finals to render on the node's own run,
     * 1 to the preset's {@code maxVariants}, else 400). 200 with the executor's artifact DTO plus
     * {@code planArtifactObjectId} / {@code planContentHash} / {@code strategy} / {@code stagesPlanned} /
     * {@code stagesRendered} (and {@code chatConfig {objectId, name}} when one was set); 401 anonymous, 404
     * book/scene, 403 not the book's updater, 409 v1 book / pinned / in flight / no text / no installed model
     * matches (the resolver's reason, with the plan artifact to inspect), 503 the renderer's inventory could
     * not be read or the renderer is unreachable, 500 renderer error, no SD backend or unknown API type.
     * Re-rolls go through POST /node/{id}/regenerate like any other node.
     */
    @RolesAllowed({"admin", "user"})
    @POST
    @Path("/{bookObjectId:[0-9A-Za-z\\-]+}/scene/{sceneObjectId:[0-9A-Za-z\\-]+}/render-plan")
    @Produces(MediaType.APPLICATION_JSON)
    public Response renderPlanScene(@PathParam("bookObjectId") String bookObjectId,
            @PathParam("sceneObjectId") String sceneObjectId, String json,
            @Context HttpServletRequest request, @Context ServletContext context) {
        BaseRecord user = ServiceUtil.getPrincipalUser(request);
        if (user == null) return errorResponse(401, "Unauthorized");
        Map<String, Object> body = bodyMap(json);
        if (body == null) {
            return malformedBody();
        }
        try {
            return Response.status(200)
                .entity(JSONUtil.exportObject(PbServiceFacade.requestRenderPlanScene(user, bookObjectId, sceneObjectId,
                    resolveSdApiType(context), resolveSdServer(context), chatConfigNameOf(body), variantsOf(body))))
                .build();
        } catch (PictureBookException e) {
            return handlePictureBookException(e);
        }
    }

    /**
     * POST /{bookObjectId}/graph/build
     * Build the book's graph without rendering: the workflow and one RENDER_PLAN node per scene (a scene
     * that already links a node keeps it). Idempotent. 404 book, 409 unless the book is on the V3 path,
     * 403 without an update grant. {@code 200 {bookObjectId, workflowObjectId, sceneCount, nodesMaterialized}}.
     * The import builds the graph itself and the render routes create any missing node on first use;
     * this is the canvas's action for a book imported before either did.
     */
    @RolesAllowed({"admin", "user"})
    @POST
    @Path("/{bookObjectId:[0-9A-Za-z\\-]+}/graph/build")
    @Produces(MediaType.APPLICATION_JSON)
    public Response buildGraph(@PathParam("bookObjectId") String bookObjectId, @Context HttpServletRequest request) {
        BaseRecord user = ServiceUtil.getPrincipalUser(request);
        try {
            return Response.status(200)
                .entity(JSONUtil.exportObject(PbServiceFacade.requestBuildGraph(user, bookObjectId)))
                .build();
        } catch (PictureBookException e) {
            return handlePictureBookException(e);
        }
    }

    /**
     * POST /{bookObjectId}/render-all
     * Asynchronous render of every scene of the book, as one run and one {@code pb.renderAll} job
     * (shared upstream nodes are rendered once). Same semantics and status codes as /scene/{id}/render;
     * a scene without a graph node gets its RENDER_PLAN node created on first use ({@code nodesMaterialized}),
     * so {@code scenesWithoutNode} is always empty and 409 "no graph node" is gone. Body (optional, §6.C
     * 226 a): {@code { chatConfigName }} as on /scene/{id}/render - the one run is opened with that config -
     * and {@code variants} (§24 I-6) as there, validated against the book's preset before the run is opened.
     */
    @RolesAllowed({"admin", "user"})
    @POST
    @Path("/{bookObjectId:[0-9A-Za-z\\-]+}/render-all")
    @Produces(MediaType.APPLICATION_JSON)
    public Response renderAll(@PathParam("bookObjectId") String bookObjectId, String json,
            @Context HttpServletRequest request, @Context ServletContext context) {
        BaseRecord user = ServiceUtil.getPrincipalUser(request);
        if (user == null) return errorResponse(401, "Unauthorized");
        Map<String, Object> body = bodyMap(json);
        if (body == null) {
            return malformedBody();
        }
        try {
            return Response.status(202)
                .entity(JSONUtil.exportObject(PbServiceFacade.requestRenderAll(user, bookObjectId,
                    resolveSdApiType(context), resolveSdServer(context), chatConfigNameOf(body), variantsOf(body))))
                .build();
        } catch (PictureBookException e) {
            return handlePictureBookException(e);
        }
    }

    /**
     * POST /{bookObjectId}/run/{runObjectId}/cancel
     * Cooperative cancel of an in-flight render run addressed through its book (404 unless the run
     * belongs to the book's workflow; 403 without an update grant). An in-flight LLM stream is
     * aborted; an in-flight SD call completes and its bytes are discarded; the run closes CANCELLED at
     * the next stage boundary, after this call has returned. 409 when the run is already terminal,
     * already being cancelled, or has no job in flight in this process (another JVM's or orphaned by
     * a restart - restart recovery reconciles it).
     */
    @RolesAllowed({"admin", "user"})
    @POST
    @Path("/{bookObjectId:[0-9A-Za-z\\-]+}/run/{runObjectId:[0-9A-Za-z\\-]+}/cancel")
    @Produces(MediaType.APPLICATION_JSON)
    public Response cancelRun(@PathParam("bookObjectId") String bookObjectId,
            @PathParam("runObjectId") String runObjectId, @Context HttpServletRequest request) {
        BaseRecord user = ServiceUtil.getPrincipalUser(request);
        try {
            return Response.status(200)
                .entity(JSONUtil.exportObject(PbServiceFacade.cancelRun(user, bookObjectId, runObjectId)))
                .build();
        } catch (PictureBookException e) {
            return handlePictureBookException(e);
        }
    }

    /**
     * GET /{bookObjectId}/run/{runObjectId}
     * One run of the book (V3 §21, P1-7): status, counters, error, the recorded execution set with each
     * node's current status, {@code inFlightInThisProcess} and {@code resumable} (INTERRUPTED with an
     * execution set - the exact predicate the resume route applies). 404 unless the caller can read the
     * book and the run belongs to its workflow. A read: no update grant needed.
     */
    @RolesAllowed({"admin", "user"})
    @GET
    @Path("/{bookObjectId:[0-9A-Za-z\\-]+}/run/{runObjectId:[0-9A-Za-z\\-]+}")
    @Produces(MediaType.APPLICATION_JSON)
    public Response readRun(@PathParam("bookObjectId") String bookObjectId,
            @PathParam("runObjectId") String runObjectId, @Context HttpServletRequest request) {
        BaseRecord user = ServiceUtil.getPrincipalUser(request);
        try {
            return Response.status(200)
                .entity(JSONUtil.exportObject(PbServiceFacade.getRun(user, bookObjectId, runObjectId)))
                .build();
        } catch (PictureBookException e) {
            return handlePictureBookException(e);
        }
    }

    /**
     * POST /{bookObjectId}/run/{runObjectId}/resume
     * Resume an INTERRUPTED run (V3 §21, P1-7): a new {@code pb.resume} run and job are submitted for the
     * interrupted run's recorded execution set, re-planned from a fresh drift scan so the stages that
     * finished before the interruption are reused. Returns 202 with the same shape as /scene/{id}/render
     * plus {@code resumedFromRunObjectId}. 404 book/run, 403 no update grant, 409 the run is not
     * INTERRUPTED / has no execution set / every requested node is already current, 429 the principal's
     * job cap, 500 no SD backend. The interrupted run itself is left as the record of what happened.
     */
    @RolesAllowed({"admin", "user"})
    @POST
    @Path("/{bookObjectId:[0-9A-Za-z\\-]+}/run/{runObjectId:[0-9A-Za-z\\-]+}/resume")
    @Produces(MediaType.APPLICATION_JSON)
    public Response resumeRun(@PathParam("bookObjectId") String bookObjectId,
            @PathParam("runObjectId") String runObjectId, @Context HttpServletRequest request,
            @Context ServletContext context) {
        BaseRecord user = ServiceUtil.getPrincipalUser(request);
        try {
            return Response.status(202)
                .entity(JSONUtil.exportObject(PbServiceFacade.resumeRun(user, bookObjectId, runObjectId,
                    resolveSdApiType(context), resolveSdServer(context))))
                .build();
        } catch (PictureBookException e) {
            return handlePictureBookException(e);
        }
    }

    /**
     * POST /{bookObjectId}/node/{nodeObjectId}/pin
     * Pin or unpin a node. Body: { pinned: true|false }; an absent body pins (the common case, and
     * the unpin call is the one worth being explicit about).
     */
    @RolesAllowed({"admin", "user"})
    @POST
    @Path("/{bookObjectId:[0-9A-Za-z\\-]+}/node/{nodeObjectId:[0-9A-Za-z\\-]+}/pin")
    @Produces(MediaType.APPLICATION_JSON)
    @Consumes(MediaType.APPLICATION_JSON)
    public Response pinNode(@PathParam("bookObjectId") String bookObjectId,
            @PathParam("nodeObjectId") String nodeObjectId, String json,
            @Context HttpServletRequest request) {
        BaseRecord user = ServiceUtil.getPrincipalUser(request);
        boolean pinned = true;
        BaseRecord params = parseParams(json);
        if (params != null) {
            Object p = params.get("pinned");
            if (p instanceof Boolean) pinned = ((Boolean) p).booleanValue();
        }
        try {
            return Response.status(200)
                .entity(JSONUtil.exportObject(PbServiceFacade.setPinned(user, bookObjectId, nodeObjectId, pinned)))
                .build();
        } catch (PictureBookException e) {
            return handlePictureBookException(e);
        }
    }

    /**
     * POST /{bookObjectId}/members
     * Enrol users in the book, in both tiers (book Writer/Admin + the organization-wide universe
     * Reader). Body: { userNames: ["a","b"], asAdmin?: false }.
     *
     * <p>Measured and worth knowing before calling: a book <b>Writer</b> cannot enrol anyone —
     * OlioContext.register's authorizing role is the Admin tier — so this needs the org admin or an
     * explicit Admin grant. Per-target outcomes are reported individually rather than collapsed.
     */
    @RolesAllowed({"admin", "user"})
    @POST
    @Path("/{bookObjectId:[0-9A-Za-z\\-]+}/members")
    @Produces(MediaType.APPLICATION_JSON)
    @Consumes(MediaType.APPLICATION_JSON)
    public Response addMembers(@PathParam("bookObjectId") String bookObjectId, String json,
            @Context HttpServletRequest request, @Context ServletContext context) {
        BaseRecord user = ServiceUtil.getPrincipalUser(request);
        List<String> userNames = new ArrayList<>();
        boolean asAdmin = false;
        BaseRecord params = parseParams(json);
        if (params != null) {
            Object namesObj = params.get("userNames");
            if (namesObj instanceof List) {
                for (Object o : (List<?>) namesObj) {
                    if (o instanceof String) userNames.add((String) o);
                }
            }
            Object aa = params.get("asAdmin");
            if (aa instanceof Boolean) asAdmin = ((Boolean) aa).booleanValue();
        }
        try {
            return Response.status(200).entity(JSONUtil.exportObject(PbServiceFacade.addMembers(user,
                context.getInitParameter("datagen.path"), bookObjectId, userNames, asAdmin))).build();
        } catch (PictureBookException e) {
            return handlePictureBookException(e);
        }
    }

    /**
     * POST /series
     * Get-or-create the series for a slug, returning { seriesObjectId, worldObjectId } — the two ids the
     * N-series client needs before it fans a novel out into one bounded per-chapter extraction each
     * (every chapter's book.world = this series' shared world). Body: { seriesSlug, title? }.
     *
     * <p>POST, not GET, on purpose: this is get-or-create, and the create branch performs privileged
     * writes (the series row and its shared world) — {@code getCreateSeries} must never be reachable
     * from a read handler. Transport only: the acting user is passed straight through and every
     * decision (slug validation, olio-principal writes, the re-read that proves the caller's grant
     * landed) lives in {@code PbServiceFacade.createSeries} / {@code PbSeriesUtil.getCreateSeries}.
     */
    @RolesAllowed({"admin", "user"})
    @POST
    @Path("/series")
    @Produces(MediaType.APPLICATION_JSON)
    @Consumes(MediaType.APPLICATION_JSON)
    public Response createSeries(String json, @Context HttpServletRequest request,
            @Context ServletContext context) {
        BaseRecord user = ServiceUtil.getPrincipalUser(request);
        BaseRecord params = parseParams(json);
        if (params == null) {
            return errorResponse(400, "A request body is required");
        }
        String seriesSlug = params.get("seriesSlug");
        String title = params.get("title");
        try {
            return Response.status(200).entity(JSONUtil.exportObject(PbServiceFacade.createSeries(user,
                context.getInitParameter("datagen.path"), seriesSlug, title))).build();
        } catch (PictureBookException e) {
            return handlePictureBookException(e);
        }
    }

    /**
     * POST /chapter
     * Create the next chapter of a series (or a standalone book when no series is given), persisting its
     * linkage and source provenance and optionally seeding its cast. Body:
     * { seriesObjectId?, fromBookObjectId?, slug, title?, chapter?, sourceDataObjectId?,
     *   sourceRange?: { startOffset, endOffset, title }, copyRecordModel?, copyRecordObjectIds?: [...] }.
     *
     * <p>When {@code seriesObjectId} is present the chapter shares the series' ONE world and
     * {@code copyRecordObjectIds} (charPersons) seed overwritable per-chapter SHADOWS of the shared
     * baseline. Absent, it is a standalone book copied into its own world — §3.5's COPY-not-reference
     * choice, so deleting one book never destroys another's data. Transport only: all decisions and
     * writes live in {@code PbServiceFacade.createChapter}.
     */
    @RolesAllowed({"admin", "user"})
    @POST
    @Path("/chapter")
    @Produces(MediaType.APPLICATION_JSON)
    @Consumes(MediaType.APPLICATION_JSON)
    public Response createChapter(String json, @Context HttpServletRequest request,
            @Context ServletContext context) {
        BaseRecord user = ServiceUtil.getPrincipalUser(request);
        BaseRecord params = parseParams(json);
        if (params == null) {
            return errorResponse(400, "A request body is required");
        }
        String seriesObjectId = params.get("seriesObjectId");
        String fromBookObjectId = params.get("fromBookObjectId");
        String slug = params.get("slug");
        String title = params.get("title");
        // int returns 0 (not null) when absent (KI-25) — hasField is the only presence signal, so an
        // unsent ordinal stays null and the facade lets the series' bookCount choose it.
        Integer chapter = params.hasField("chapter") ? getInt(params, "chapter") : null;
        String sourceDataObjectId = params.get("sourceDataObjectId");
        String copyRecordModel = params.get("copyRecordModel");
        List<String> copyIds = new ArrayList<>();
        Object idsObj = params.get("copyRecordObjectIds");
        if (idsObj instanceof List) {
            for (Object o : (List<?>) idsObj) {
                if (o instanceof String) copyIds.add((String) o);
            }
        }
        // sourceRange is a nested olio.pb.sourceRange model on the request; forward ONLY its span
        // values, never the deserialized record itself — the facade creates its own owned by the caller,
        // so a client-supplied id/objectId/owner can never ride into persistence.
        Map<String, Object> sourceRange = null;
        Object srObj = params.get("sourceRange");
        if (srObj instanceof BaseRecord) {
            BaseRecord sr = (BaseRecord) srObj;
            sourceRange = new LinkedHashMap<>();
            if (sr.hasField("startOffset")) sourceRange.put("startOffset", sr.get("startOffset"));
            if (sr.hasField("endOffset")) sourceRange.put("endOffset", sr.get("endOffset"));
            Object rt = sr.get("title");
            if (rt != null) sourceRange.put("title", rt);
            if (sourceRange.isEmpty()) sourceRange = null;
        }
        try {
            return Response.status(200).entity(JSONUtil.exportObject(PbServiceFacade.createChapter(user,
                context.getInitParameter("datagen.path"), seriesObjectId, fromBookObjectId, slug, title,
                chapter, sourceDataObjectId, sourceRange, copyIds, copyRecordModel))).build();
        } catch (PictureBookException e) {
            return handlePictureBookException(e);
        }
    }

    /**
     * POST /{bookObjectId}/cast/recopy
     * Recopy a series chapter's shadow cast from the series baseline (Q6 sync op "recopy"): discard this
     * chapter's shadow edits and reseed each shadow wholesale from its baseline counterpart. Scene links
     * resolve by name, so the reseed auto-relinks the chapter's scenes. Returns
     * { bookObjectId, slug, seriesObjectId, recopied, recopiedObjectIds }.
     *
     * <p>Transport only: authorization ({@code canUpdate}), the clear-then-reseed scoped to this chapter's
     * slug, and the olio-principal physical deletes all live in {@code PbServiceFacade.recopyChapter}.
     */
    @RolesAllowed({"admin", "user"})
    @POST
    @Path("/{bookObjectId:[0-9A-Za-z\\-]+}/cast/recopy")
    @Produces(MediaType.APPLICATION_JSON)
    public Response recopyChapterCast(@PathParam("bookObjectId") String bookObjectId,
            @Context HttpServletRequest request) {
        BaseRecord user = ServiceUtil.getPrincipalUser(request);
        try {
            return Response.status(200).entity(JSONUtil.exportObject(
                PbServiceFacade.recopyChapter(user, bookObjectId))).build();
        } catch (PictureBookException e) {
            return handlePictureBookException(e);
        }
    }

    /**
     * POST /{bookObjectId}/cast/merge
     * Merge series baseline updates into a chapter's existing shadows (Q6 sync op "merge"): pull the
     * baseline's shared scalar attributes into each shadow while KEEPING the chapter's own overrides
     * (apparel, state/pose, narrative, portrait). Non-destructive; matched by name; no scene link is
     * re-pointed. Returns { bookObjectId, slug, seriesObjectId, merged }.
     *
     * <p>Not to be confused with {@code /{bookObjectId}/characters/merge}, which de-duplicates two distinct
     * characters within one book. Transport only: the pull and its authorization live in
     * {@code PbServiceFacade.mergeChapter} / {@code PbSharingUtil.mergeChapterShadows}.
     */
    @RolesAllowed({"admin", "user"})
    @POST
    @Path("/{bookObjectId:[0-9A-Za-z\\-]+}/cast/merge")
    @Produces(MediaType.APPLICATION_JSON)
    public Response mergeChapterCast(@PathParam("bookObjectId") String bookObjectId,
            @Context HttpServletRequest request) {
        BaseRecord user = ServiceUtil.getPrincipalUser(request);
        try {
            return Response.status(200).entity(JSONUtil.exportObject(
                PbServiceFacade.mergeChapter(user, bookObjectId))).build();
        } catch (PictureBookException e) {
            return handlePictureBookException(e);
        }
    }

    /**
     * GET /chapter/detect-boundaries?sourceDataObjectId=...
     * Read-only chapter-heading → character-offset boundary detection for a manuscript (data.data).
     * Returns the detected spans as [{startOffset, endOffset, title}, ...] — the exact shape the
     * POST /chapter body's {@code sourceRange} accepts, so the Ux review step can hand a chosen (or
     * hand-edited) range straight back to {@code createChapter}. A {@code title} is null for a leading
     * front-matter or no-heading range; an empty array means the document extracted to no usable text.
     *
     * <p>Transport only: manuscript resolution (as the acting user, via AccessPoint), bounded
     * content-type-aware text extraction, and the pure offset detector all live in
     * {@code PbServiceFacade.detectSourceBoundaries} / {@code PbChapterBoundaryUtil} in Objects7.
     */
    @RolesAllowed({"admin", "user"})
    @GET
    @Path("/chapter/detect-boundaries")
    @Produces(MediaType.APPLICATION_JSON)
    public Response detectChapterBoundaries(
            @QueryParam("sourceDataObjectId") String sourceDataObjectId,
            @Context HttpServletRequest request) {
        BaseRecord user = ServiceUtil.getPrincipalUser(request);
        try {
            return Response.status(200).entity(JSONUtil.exportObject(
                PbServiceFacade.detectSourceBoundaries(user, sourceDataObjectId))).build();
        } catch (PictureBookException e) {
            return handlePictureBookException(e);
        }
    }

    /**
     * GET /books
     * All olio.pb.book records the authenticated user can read in their organisation, sorted by name.
     * Returns lightweight DTOs: objectId, name, slug, bookStatus.
     */
    @RolesAllowed({"admin", "user"})
    @GET
    @Path("/books")
    @Produces(MediaType.APPLICATION_JSON)
    public Response listBooks(@Context HttpServletRequest request) {
        BaseRecord user = ServiceUtil.getPrincipalUser(request);
        try {
            return Response.status(200)
                .entity(JSONUtil.exportObject(PbServiceFacade.listBooks(user))).build();
        } catch (PictureBookException e) {
            return handlePictureBookException(e);
        }
    }

    /**
     * GET /series/{seriesObjectId}/books
     * All chapter books of ONE series (N4), each with its series/chapter/world linkage, so the canvas can
     * render a whole-series view and order chapters within it. Unlike GET /books (the owner-filtered
     * selector), this returns a series' chapters to any ENTITLED caller — a holder of the series
     * Writer/Admin role — regardless of record owner. Returns DTOs: objectId, name, slug, bookStatus,
     * chapter, seriesObjectId, worldObjectId.
     *
     * <p>Transport only: series resolution (as the olio principal, for the FK), candidate enumeration by
     * the series FK, and per-chapter authorization as the acting user all live in
     * {@code PbServiceFacade.listSeriesBooks} in Objects7.
     */
    @RolesAllowed({"admin", "user"})
    @GET
    @Path("/series/{seriesObjectId:[0-9A-Za-z\\-]+}/books")
    @Produces(MediaType.APPLICATION_JSON)
    public Response listSeriesBooks(@PathParam("seriesObjectId") String seriesObjectId,
            @Context HttpServletRequest request) {
        BaseRecord user = ServiceUtil.getPrincipalUser(request);
        try {
            return Response.status(200)
                .entity(JSONUtil.exportObject(PbServiceFacade.listSeriesBooks(user, seriesObjectId))).build();
        } catch (PictureBookException e) {
            return handlePictureBookException(e);
        }
    }

    /**
     * DELETE /series/{seriesObjectId}
     * Delete a whole chaptered book: every chapter book and its footprint, the ONE shared series world,
     * the series row, and the series Writer/Admin role pair. Per-chapter delete (DELETE /{bookObjectId}/reset)
     * remains available for removing a single chapter. Returns {@code {deleted:true, chapters:N}}.
     *
     * <p>Transport only: entitlement (series Writer/Admin or org admin) plus a per-chapter canDelete
     * pre-pass, and the ordered teardown, all live in {@code PbSeriesUtil.deleteSeries} in Objects7.
     */
    @RolesAllowed({"admin", "user"})
    @DELETE
    @Path("/series/{seriesObjectId:[0-9A-Za-z\\-]+}")
    @Produces(MediaType.APPLICATION_JSON)
    public Response deleteSeries(@PathParam("seriesObjectId") String seriesObjectId,
            @Context HttpServletRequest request) {
        BaseRecord user = ServiceUtil.getPrincipalUser(request);
        try {
            int chapters = PbSeriesUtil.deleteSeries(user, seriesObjectId);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("deleted", Boolean.TRUE);
            out.put("chapters", Integer.valueOf(chapters));
            return Response.status(200).entity(JSONUtil.exportObject(out)).build();
        } catch (PictureBookException e) {
            return handlePictureBookException(e);
        }
    }

    /**
     * GET /{bookObjectId}/pages
     * Ordered scene pages for a PB2 book: sceneIndex, title, blurb, summary, and the selected
     * composite artifact's dataObjectId (null when no composite generated yet). bookObjectId here is
     * the olio.pb.book objectId (not the PB1 book group). Delegates to PbServiceFacade.bookPageView,
     * which authorises via requireBook before listing scenes or touching artifacts.
     */
    @RolesAllowed({"admin", "user"})
    @GET
    @Path("/{bookObjectId:[0-9A-Za-z\\-]+}/pages")
    @Produces(MediaType.APPLICATION_JSON)
    public Response bookPages(@PathParam("bookObjectId") String bookObjectId,
            @Context HttpServletRequest request) {
        BaseRecord user = ServiceUtil.getPrincipalUser(request);
        try {
            return Response.status(200)
                .entity(JSONUtil.exportObject(PbServiceFacade.bookPageView(user, bookObjectId))).build();
        } catch (PictureBookException e) {
            return handlePictureBookException(e);
        }
    }

    /**
     * PUT /{bookObjectId}/artifact/{artifactObjectId}/select
     * Mark an artifact as the selected revision in its (node, role) chain.
     */
    @RolesAllowed({"admin", "user"})
    @PUT
    @Path("/{bookObjectId:[0-9A-Za-z\\-]+}/artifact/{artifactObjectId:[0-9A-Za-z\\-]+}/select")
    @Produces(MediaType.APPLICATION_JSON)
    public Response selectArtifact(@PathParam("bookObjectId") String bookObjectId,
            @PathParam("artifactObjectId") String artifactObjectId,
            @Context HttpServletRequest request) {
        BaseRecord user = ServiceUtil.getPrincipalUser(request);
        try {
            return Response.status(200)
                .entity(JSONUtil.exportObject(PbServiceFacade.selectArtifact(user, bookObjectId, artifactObjectId)))
                .build();
        } catch (PictureBookException e) {
            return handlePictureBookException(e);
        }
    }

    /**
     * PUT /{bookObjectId}/artifact/{artifactObjectId}/approve
     * Approve an artifact (V3 §10 rule 2): selects it, demotes any other APPROVED sibling,
     * pins its node and stamps approvedBy/approvedAt with the caller.
     */
    @RolesAllowed({"admin", "user"})
    @PUT
    @Path("/{bookObjectId:[0-9A-Za-z\\-]+}/artifact/{artifactObjectId:[0-9A-Za-z\\-]+}/approve")
    @Produces(MediaType.APPLICATION_JSON)
    public Response approveArtifact(@PathParam("bookObjectId") String bookObjectId,
            @PathParam("artifactObjectId") String artifactObjectId,
            @Context HttpServletRequest request) {
        BaseRecord user = ServiceUtil.getPrincipalUser(request);
        try {
            return Response.status(200)
                .entity(JSONUtil.exportObject(PbServiceFacade.approveArtifact(user, bookObjectId, artifactObjectId)))
                .build();
        } catch (PictureBookException e) {
            return handlePictureBookException(e);
        }
    }

    /**
     * PUT /{bookObjectId}/artifact/{artifactObjectId}/reject
     * Reject an artifact (V3 §10 rule 3): if it was selected, selection falls back to the newest
     * non-rejected sibling; the node's pin is never released by a reject.
     */
    @RolesAllowed({"admin", "user"})
    @PUT
    @Path("/{bookObjectId:[0-9A-Za-z\\-]+}/artifact/{artifactObjectId:[0-9A-Za-z\\-]+}/reject")
    @Produces(MediaType.APPLICATION_JSON)
    public Response rejectArtifact(@PathParam("bookObjectId") String bookObjectId,
            @PathParam("artifactObjectId") String artifactObjectId,
            @Context HttpServletRequest request) {
        BaseRecord user = ServiceUtil.getPrincipalUser(request);
        try {
            return Response.status(200)
                .entity(JSONUtil.exportObject(PbServiceFacade.rejectArtifact(user, bookObjectId, artifactObjectId)))
                .build();
        } catch (PictureBookException e) {
            return handlePictureBookException(e);
        }
    }

    /**
     * GET /{bookObjectId}/review-queue?filter=all|auto-approved
     * Every non-archived artifact of the book grouped by node, with review state (V3 §10).
     */
    @RolesAllowed({"admin", "user"})
    @GET
    @Path("/{bookObjectId:[0-9A-Za-z\\-]+}/review-queue")
    @Produces(MediaType.APPLICATION_JSON)
    public Response listReviewQueue(@PathParam("bookObjectId") String bookObjectId,
            @QueryParam("filter") String filter,
            @Context HttpServletRequest request) {
        BaseRecord user = ServiceUtil.getPrincipalUser(request);
        try {
            return Response.status(200)
                .entity(JSONUtil.exportObject(PbServiceFacade.listReviewQueue(user, bookObjectId, filter)))
                .build();
        } catch (PictureBookException e) {
            return handlePictureBookException(e);
        }
    }

    /**
     * GET /{bookObjectId}/settings/auto-approve
     * The book's auto-approve switch (V3 §10 rule 5): { bookObjectId, autoApprove }.
     */
    @RolesAllowed({"admin", "user"})
    @GET
    @Path("/{bookObjectId:[0-9A-Za-z\\-]+}/settings/auto-approve")
    @Produces(MediaType.APPLICATION_JSON)
    public Response getAutoApprove(@PathParam("bookObjectId") String bookObjectId,
            @Context HttpServletRequest request) {
        BaseRecord user = ServiceUtil.getPrincipalUser(request);
        try {
            return Response.status(200)
                .entity(JSONUtil.exportObject(PbServiceFacade.getAutoApprove(user, bookObjectId)))
                .build();
        } catch (PictureBookException e) {
            return handlePictureBookException(e);
        }
    }

    /**
     * PUT /{bookObjectId}/settings/auto-approve
     * Body: { autoApprove: true|false } — a JSON boolean, nothing else. 400 for a missing or non-boolean value;
     * 403 when the caller cannot update the book. Returns { bookObjectId, autoApprove } re-read after the write.
     */
    @RolesAllowed({"admin", "user"})
    @PUT
    @Path("/{bookObjectId:[0-9A-Za-z\\-]+}/settings/auto-approve")
    @Produces(MediaType.APPLICATION_JSON)
    @Consumes(MediaType.APPLICATION_JSON)
    public Response setAutoApprove(@PathParam("bookObjectId") String bookObjectId, String json,
            @Context HttpServletRequest request) {
        BaseRecord user = ServiceUtil.getPrincipalUser(request);
        Object value = null;
        /// Read straight off the JSON, as mergeCharacters does: parseParams deserializes against
        /// olio.pictureBookRequest, whose BOOLEAN handling is Boolean.parseBoolean(asText()), so a
        /// body of {autoApprove:"yes"} would silently arrive as false. A switch that governs approvals
        /// must refuse anything that is not a JSON boolean.
        if (json != null && !json.isBlank()) {
            /// JSONUtil.getMap logs and returns null on a parse error rather than throwing.
            Map<String, Object> body = JSONUtil.getMap(json.getBytes(java.nio.charset.StandardCharsets.UTF_8),
                    String.class, Object.class);
            if (body == null) {
                return Response.status(400).entity("{\"error\":true,\"message\":\"Malformed request body\"}").build();
            }
            value = body.get("autoApprove");
        }
        if (!(value instanceof Boolean)) {
            return Response.status(400).entity("{\"error\":true,\"message\":\"autoApprove must be a JSON boolean\"}").build();
        }
        try {
            return Response.status(200)
                .entity(JSONUtil.exportObject(PbServiceFacade.setAutoApprove(user, bookObjectId, ((Boolean) value).booleanValue())))
                .build();
        } catch (PictureBookException e) {
            return handlePictureBookException(e);
        }
    }

    /**
     * GET /{bookObjectId}/style
     * The book's style (V3 §4/§4.1): { bookObjectId, own, effective:{fields, taskModels, qualityPreset, pageFormat, sources},
     * chain:[{objectId, name, scope, locked}], lockedBy, truncatedAt, cycleDetected, complete }. Book 404 only.
     */
    @RolesAllowed({"admin", "user"})
    @GET
    @Path("/{bookObjectId:[0-9A-Za-z\\-]+}/style")
    @Produces(MediaType.APPLICATION_JSON)
    public Response getStyle(@PathParam("bookObjectId") String bookObjectId,
            @Context HttpServletRequest request) {
        BaseRecord user = ServiceUtil.getPrincipalUser(request);
        try {
            return Response.status(200)
                .entity(JSONUtil.exportObject(PbServiceFacade.getStyle(user, bookObjectId)))
                .build();
        } catch (PictureBookException e) {
            return handlePictureBookException(e);
        }
    }

    /**
     * PUT /{bookObjectId}/style
     * Body: a sparse JSON object of PbServiceFacade.STYLE_PUT_FIELDS (description, exclusions, palette, sdConfig
     * {objectId|id}, taskModels {task: checkpoint}, pageFormat, customWidth, customHeight, qualityPreset, photoreal,
     * parent objectId); null clears a field. Creates the book's own BOOK-scope style when it has none. 403 when the
     * caller cannot update the book; 400 for an unknown key or bad value; 404 for an unreadable sdConfig/parent;
     * 409 when the effective chain is locked. Returns the same shape as GET, re-read after the write.
     */
    @RolesAllowed({"admin", "user"})
    @PUT
    @Path("/{bookObjectId:[0-9A-Za-z\\-]+}/style")
    @Produces(MediaType.APPLICATION_JSON)
    @Consumes(MediaType.APPLICATION_JSON)
    public Response putStyle(@PathParam("bookObjectId") String bookObjectId, String json,
            @Context HttpServletRequest request) {
        BaseRecord user = ServiceUtil.getPrincipalUser(request);
        Map<String, Object> body = null;
        if (json != null && !json.isBlank()) {
            /// Read straight off the JSON, as setAutoApprove does: the body is a sparse map, not an
            /// olio.pictureBookRequest, and the facade validates each key and value itself.
            body = JSONUtil.getMap(json.getBytes(java.nio.charset.StandardCharsets.UTF_8), String.class, Object.class);
            if (body == null) {
                return Response.status(400).entity("{\"error\":true,\"message\":\"Malformed request body\"}").build();
            }
        }
        try {
            return Response.status(200)
                .entity(JSONUtil.exportObject(PbServiceFacade.putStyle(user, bookObjectId, body)))
                .build();
        } catch (PictureBookException e) {
            return handlePictureBookException(e);
        }
    }

    /**
     * POST /{bookObjectId}/style/lock
     * Body: { locked: true|false } — a JSON boolean, nothing else (parsed exactly as setAutoApprove). 400 for a
     * missing or non-boolean value; 403 when the caller cannot update the book; 404 when the book has no style of
     * its own. Returns the same shape as GET, re-read after the write.
     */
    @RolesAllowed({"admin", "user"})
    @POST
    @Path("/{bookObjectId:[0-9A-Za-z\\-]+}/style/lock")
    @Produces(MediaType.APPLICATION_JSON)
    @Consumes(MediaType.APPLICATION_JSON)
    public Response lockStyle(@PathParam("bookObjectId") String bookObjectId, String json,
            @Context HttpServletRequest request) {
        BaseRecord user = ServiceUtil.getPrincipalUser(request);
        Object value = null;
        if (json != null && !json.isBlank()) {
            Map<String, Object> body = JSONUtil.getMap(json.getBytes(java.nio.charset.StandardCharsets.UTF_8),
                    String.class, Object.class);
            if (body == null) {
                return Response.status(400).entity("{\"error\":true,\"message\":\"Malformed request body\"}").build();
            }
            value = body.get("locked");
        }
        if (!(value instanceof Boolean)) {
            return Response.status(400).entity("{\"error\":true,\"message\":\"locked must be a JSON boolean\"}").build();
        }
        try {
            return Response.status(200)
                .entity(JSONUtil.exportObject(PbServiceFacade.lockStyle(user, bookObjectId, ((Boolean) value).booleanValue())))
                .build();
        } catch (PictureBookException e) {
            return handlePictureBookException(e);
        }
    }

    /**
     * POST /{bookObjectId}/style/clear
     * Body: { fields?: ["description", ...] } — omitted (or no body) clears every override of the chapter's OWN style
     * so the fields inherit (series → library) again. 400 for a malformed body, a non-array fields, a non-string
     * entry, an empty array or an unknown field; 403 when the caller cannot update the book; 409 when the own style is
     * locked (an inherited lock does not block). No own style: 200 with the unchanged style DTO, nothing created.
     * Returns the style DTO plus cleared[], previous{} and notCleared[] (photoreal cannot be cleared).
     */
    @RolesAllowed({"admin", "user"})
    @POST
    @Path("/{bookObjectId:[0-9A-Za-z\\-]+}/style/clear")
    @Produces(MediaType.APPLICATION_JSON)
    @Consumes(MediaType.APPLICATION_JSON)
    public Response clearStyleOverride(@PathParam("bookObjectId") String bookObjectId, String json,
            @Context HttpServletRequest request) {
        BaseRecord user = ServiceUtil.getPrincipalUser(request);
        if (user == null) {
            return Response.status(401).entity("{\"error\":\"No authenticated principal\"}").build();
        }
        List<String> fields = null;
        if (json != null && !json.isBlank()) {
            Map<String, Object> body = JSONUtil.getMap(json.getBytes(java.nio.charset.StandardCharsets.UTF_8),
                    String.class, Object.class);
            if (body == null) {
                return Response.status(400).entity("{\"error\":true,\"message\":\"Malformed request body\"}").build();
            }
            if (body.containsKey("fields") && body.get("fields") != null) {
                Object f = body.get("fields");
                if (!(f instanceof List)) {
                    return Response.status(400).entity("{\"error\":true,\"message\":\"fields must be a JSON array of style field names\"}").build();
                }
                fields = new ArrayList<>();
                for (Object o : (List<?>) f) {
                    if (!(o instanceof String)) {
                        return Response.status(400).entity("{\"error\":true,\"message\":\"fields must contain only style field names (strings)\"}").build();
                    }
                    fields.add((String) o);
                }
            }
        }
        try {
            return Response.status(200)
                .entity(JSONUtil.exportObject(PbServiceFacade.clearStyleOverride(user, bookObjectId, fields)))
                .build();
        } catch (PictureBookException e) {
            return handlePictureBookException(e);
        }
    }

    /**
     * GET /series/{seriesObjectId}/style
     * The series' style: { seriesObjectId, seriesName, seriesTitle, canEdit, own, styleGroupId, effective:{fields, taskModels,
     * taskModelSources, qualityPreset, pageFormat, sdConfigName, sources, origins}, chain:[{objectId, name, scope, locked, origin}],
     * lockedBy, truncatedAt, truncatedModel, cycleDetected, complete, chapters:[{bookObjectId, name, slug, chapter, ownStyleObjectId,
     * ownLocked, ownUnreadable, overrides, taskModelOverrides, parent, photorealPinned}], chaptersTruncated }. Find-only.
     * 404 when the series is absent or not readable by the caller.
     */
    @RolesAllowed({"admin", "user"})
    @GET
    @Path("/series/{seriesObjectId:[0-9A-Za-z\\-]+}/style")
    @Produces(MediaType.APPLICATION_JSON)
    public Response getSeriesStyle(@PathParam("seriesObjectId") String seriesObjectId,
            @Context HttpServletRequest request) {
        BaseRecord user = ServiceUtil.getPrincipalUser(request);
        try {
            return Response.status(200)
                .entity(JSONUtil.exportObject(PbServiceFacade.getSeriesStyle(user, seriesObjectId)))
                .build();
        } catch (PictureBookException e) {
            return handlePictureBookException(e);
        }
    }

    /**
     * PUT /series/{seriesObjectId}/style
     * Body: a sparse JSON object of PbServiceFacade.STYLE_PUT_FIELDS (as PUT /{bookObjectId}/style; parent must be a SERIES or
     * LIBRARY style). 404 → 403 (not entitled to the series) → 400 → 409 (series chain locked, or series.style unreadable).
     * Creates (or adopts) the SERIES-scope style when the series has none. Returns the GET shape plus affectedLockedChapters,
     * chaptersNowTruncated and adoptedStyleObjectId.
     */
    @RolesAllowed({"admin", "user"})
    @PUT
    @Path("/series/{seriesObjectId:[0-9A-Za-z\\-]+}/style")
    @Produces(MediaType.APPLICATION_JSON)
    @Consumes(MediaType.APPLICATION_JSON)
    public Response putSeriesStyle(@PathParam("seriesObjectId") String seriesObjectId, String json,
            @Context HttpServletRequest request) {
        BaseRecord user = ServiceUtil.getPrincipalUser(request);
        Map<String, Object> body = null;
        if (json != null && !json.isBlank()) {
            body = JSONUtil.getMap(json.getBytes(java.nio.charset.StandardCharsets.UTF_8), String.class, Object.class);
            if (body == null) {
                return Response.status(400).entity("{\"error\":true,\"message\":\"Malformed request body\"}").build();
            }
        }
        try {
            return Response.status(200)
                .entity(JSONUtil.exportObject(PbServiceFacade.putSeriesStyle(user, seriesObjectId, body)))
                .build();
        } catch (PictureBookException e) {
            return handlePictureBookException(e);
        }
    }

    /**
     * POST /series/{seriesObjectId}/style/lock
     * Body: { locked: true|false } — a JSON boolean, nothing else. 400 for a missing or non-boolean value; 404 → 403; 404 when
     * the series has no style. Returns the GET shape.
     */
    @RolesAllowed({"admin", "user"})
    @POST
    @Path("/series/{seriesObjectId:[0-9A-Za-z\\-]+}/style/lock")
    @Produces(MediaType.APPLICATION_JSON)
    @Consumes(MediaType.APPLICATION_JSON)
    public Response lockSeriesStyle(@PathParam("seriesObjectId") String seriesObjectId, String json,
            @Context HttpServletRequest request) {
        BaseRecord user = ServiceUtil.getPrincipalUser(request);
        if (user == null) {
            return Response.status(401).entity("{\"error\":\"No authenticated principal\"}").build();
        }
        Object value = null;
        if (json != null && !json.isBlank()) {
            Map<String, Object> body = JSONUtil.getMap(json.getBytes(java.nio.charset.StandardCharsets.UTF_8),
                    String.class, Object.class);
            if (body == null) {
                return Response.status(400).entity("{\"error\":true,\"message\":\"Malformed request body\"}").build();
            }
            value = body.get("locked");
        }
        if (!(value instanceof Boolean)) {
            return Response.status(400).entity("{\"error\":true,\"message\":\"locked must be a JSON boolean\"}").build();
        }
        try {
            return Response.status(200)
                .entity(JSONUtil.exportObject(PbServiceFacade.lockSeriesStyle(user, seriesObjectId, ((Boolean) value).booleanValue())))
                .build();
        } catch (PictureBookException e) {
            return handlePictureBookException(e);
        }
    }

    /**
     * PUT /{bookObjectId}/node/{nodeObjectId}/canvas
     * Persist canvas geometry. Body: { x, y, w, h } — any subset accepted (absent keys are not touched).
     */
    @RolesAllowed({"admin", "user"})
    @PUT
    @Path("/{bookObjectId:[0-9A-Za-z\\-]+}/node/{nodeObjectId:[0-9A-Za-z\\-]+}/canvas")
    @Produces(MediaType.APPLICATION_JSON)
    @Consumes(MediaType.APPLICATION_JSON)
    public Response saveCanvas(@PathParam("bookObjectId") String bookObjectId,
            @PathParam("nodeObjectId") String nodeObjectId, String json,
            @Context HttpServletRequest request) {
        BaseRecord user = ServiceUtil.getPrincipalUser(request);
        BaseRecord params = parseParams(json);
        // x/y/w/h are declared ints on olio.pictureBookRequest (KI-24) and read by presence (KI-25):
        // an absent key is null = "not touched", never 0.
        Integer x = optionalInt(params, "x");
        Integer y = optionalInt(params, "y");
        Integer w = optionalInt(params, "w");
        Integer h = optionalInt(params, "h");
        try {
            return Response.status(200)
                .entity(JSONUtil.exportObject(
                    PbServiceFacade.saveCanvas(user, bookObjectId, nodeObjectId, x, y, w, h)))
                .build();
        } catch (PictureBookException e) {
            return handlePictureBookException(e);
        }
    }

    /**
     * PUT /{bookObjectId}/node/{nodeObjectId}/handle
     * Rename a node's handle (and its derived name). Body: { handle: "new-handle" }
     */
    @RolesAllowed({"admin", "user"})
    @PUT
    @Path("/{bookObjectId:[0-9A-Za-z\\-]+}/node/{nodeObjectId:[0-9A-Za-z\\-]+}/handle")
    @Produces(MediaType.APPLICATION_JSON)
    @Consumes(MediaType.APPLICATION_JSON)
    public Response renameHandle(@PathParam("bookObjectId") String bookObjectId,
            @PathParam("nodeObjectId") String nodeObjectId, String json,
            @Context HttpServletRequest request) {
        BaseRecord user = ServiceUtil.getPrincipalUser(request);
        BaseRecord params = parseParams(json);
        String handle = params != null ? (String) params.get("handle") : null;
        try {
            return Response.status(200)
                .entity(JSONUtil.exportObject(
                    PbServiceFacade.renameHandle(user, bookObjectId, nodeObjectId, handle)))
                .build();
        } catch (PictureBookException e) {
            return handlePictureBookException(e);
        }
    }

    /**
     * POST /{bookObjectId}/node/{nodeObjectId}/test
     * Execute a single node synchronously, without a run row: generate a new artifact revision from
     * the SD backend resolved the same way as /scene/{id}/generate. Returns the new artifact identity,
     * byte length, and downstream staleness list. Use /regenerate for a tracked olio.pb.run.
     */
    @RolesAllowed({"admin", "user"})
    @POST
    @Path("/{bookObjectId:[0-9A-Za-z\\-]+}/node/{nodeObjectId:[0-9A-Za-z\\-]+}/test")
    @Produces(MediaType.APPLICATION_JSON)
    public Response testNode(@PathParam("bookObjectId") String bookObjectId,
            @PathParam("nodeObjectId") String nodeObjectId,
            @Context HttpServletRequest request, @Context ServletContext context) {
        BaseRecord user = ServiceUtil.getPrincipalUser(request);
        try {
            return Response.status(200)
                .entity(JSONUtil.exportObject(PbServiceFacade.testNode(user, bookObjectId, nodeObjectId,
                    resolveSdApiType(context), resolveSdServer(context))))
                .build();
        } catch (PictureBookException e) {
            return handlePictureBookException(e);
        }
    }

    /**
     * POST /{bookObjectId}/node/{nodeObjectId}/bind
     * Add a directed edge from sourceNodeObjectId → nodeObjectId (the consumer) with the given role.
     * Both nodes must belong to this book's workflow (cross-book addressing is a 404). A binding that
     * would create a cycle is refused with 400. Body: { role, sourceNodeObjectId }.
     */
    @RolesAllowed({"admin", "user"})
    @POST
    @Path("/{bookObjectId:[0-9A-Za-z\\-]+}/node/{nodeObjectId:[0-9A-Za-z\\-]+}/bind")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    public Response addBinding(@PathParam("bookObjectId") String bookObjectId,
            @PathParam("nodeObjectId") String nodeObjectId,
            String body, @Context HttpServletRequest request) {
        BaseRecord user = ServiceUtil.getPrincipalUser(request);
        BaseRecord params = parseParams(body);
        if (params == null) {
            return errorResponse(400, "Request body with role and sourceNodeObjectId is required");
        }
        String role = params.get("role");
        String sourceNodeObjectId = params.get("sourceNodeObjectId");
        try {
            return Response.status(200)
                .entity(JSONUtil.exportObject(
                    PbServiceFacade.addBinding(user, bookObjectId, nodeObjectId, role, sourceNodeObjectId)))
                .build();
        } catch (PictureBookException e) {
            return handlePictureBookException(e);
        }
    }

    /**
     * DELETE /{bookObjectId}/binding/{bindingObjectId}
     * Delete a binding. The binding's consumer node must belong to this book's workflow —
     * a binding from another book is a 404.
     */
    @RolesAllowed({"admin", "user"})
    @DELETE
    @Path("/{bookObjectId:[0-9A-Za-z\\-]+}/binding/{bindingObjectId:[0-9A-Za-z\\-]+}")
    @Produces(MediaType.APPLICATION_JSON)
    public Response deleteBinding(@PathParam("bookObjectId") String bookObjectId,
            @PathParam("bindingObjectId") String bindingObjectId,
            @Context HttpServletRequest request) {
        BaseRecord user = ServiceUtil.getPrincipalUser(request);
        try {
            return Response.status(200)
                .entity(JSONUtil.exportObject(
                    PbServiceFacade.deleteBinding(user, bookObjectId, bindingObjectId)))
                .build();
        } catch (PictureBookException e) {
            return handlePictureBookException(e);
        }
    }

    /**
     * POST /migrate-v1
     * Migrate a PB1 book group to a PB2 {@code olio.pb.book}.
     * Body: { groupObjectId: "&lt;v1 book group objectId&gt;" }
     * Returns: { bookObjectId, slug, scenesImported, scenesFailed, landscapesImported, locationPass, warnings[] }
     * <p>
     * The body is read as a plain map ({@link #bodyMap}), not through {@link #parseParams}:
     * {@code groupObjectId} is not a field of {@code olio.pictureBookRequest}, so the typed
     * deserializer dropped it and the documented body was always a 400 (found by the P7-4 import spec).
     */
    @RolesAllowed({"admin", "user"})
    @POST
    @Path("/migrate-v1")
    @Produces(MediaType.APPLICATION_JSON)
    @Consumes(MediaType.APPLICATION_JSON)
    public Response migrateV1Book(String json, @Context HttpServletRequest request,
            @Context ServletContext context) {
        OlioModelNames.use();
        BaseRecord user = ServiceUtil.getPrincipalUser(request);
        if (user == null) return errorResponse(401, "Unauthorized");

        if (json == null || json.isBlank()) return errorResponse(400, "Request body required: {groupObjectId}");
        Map<String, Object> body = bodyMap(json);
        if (body == null) return errorResponse(400, "Malformed request body: expected {groupObjectId}");

        String groupObjectId = bodyString(body, "groupObjectId");
        if (groupObjectId == null || groupObjectId.isBlank()) {
            return errorResponse(400, "groupObjectId is required");
        }

        String dataPath = context.getInitParameter("datagen.path");
        try {
            PbMigrationUtil.ImportResult result = PbMigrationUtil.importV1Book(user, dataPath, groupObjectId);
            Map<String, Object> out = new java.util.LinkedHashMap<>();
            out.put("bookObjectId", result.bookObjectId);
            out.put("slug", result.slug);
            out.put("scenesImported", result.scenesImported);
            out.put("scenesFailed", result.scenesFailed);
            out.put("landscapesImported", result.landscapesImported);
            out.put("locationPass", PbServiceFacade.locationPassDto(result.locationPass));
            out.put("warnings", PbServiceFacade.stripRaw(result.warnings));
            return Response.status(200).entity(JSONUtil.exportObject(out)).build();
        } catch (PictureBookException e) {
            return handlePictureBookException(e);
        } catch (Exception e) {
            org.cote.accountmanager.exceptions.ServiceDisabledException.rethrowIfDisabled(e);
            logger.error("migrateV1Book failed: " + e.getMessage(), e);
            return errorResponse(500, "Migration failed: " + e.getMessage());
        }
    }

    // ----- Locations (V3 §7, §7.1, §26, §27; P3-4). Transport only; PbServiceFacade/PbLocationUtil own every rule -----

    /** A JSON object body as a map: empty map for a blank body, null when the text is not a JSON object. */
    private static Map<String, Object> bodyMap(String json) {
        if (json == null || json.isBlank()) return new LinkedHashMap<>();
        return JSONUtil.getMap(json.getBytes(java.nio.charset.StandardCharsets.UTF_8), String.class, Object.class);
    }

    private static String bodyString(Map<String, Object> body, String key) {
        Object v = body.get(key);
        return (v instanceof String) ? (String) v : null;
    }

    private static List<String> bodyStrings(Map<String, Object> body, String key) {
        Object v = body.get(key);
        if (!(v instanceof List)) return null;
        List<String> out = new ArrayList<>();
        for (Object o : (List<?>) v) {
            if (o instanceof String) out.add((String) o);
        }
        return out;
    }

    private static Response malformedBody() {
        return Response.status(400).entity("{\"error\":true,\"message\":\"Malformed request body\"}").build();
    }

    /**
     * GET /{bookObjectId}/locations
     * The book's location library: every location of the book's world with its variants, the scenes of this
     * book using it, and this book's LOCATION node + landscape chain when one exists. Read-only - nothing is
     * materialized by a GET. 404 book; 409 when the book has no resolvable world.
     */
    @RolesAllowed({"admin", "user"})
    @GET
    @Path("/{bookObjectId:[0-9A-Za-z\\-]+}/locations")
    @Produces(MediaType.APPLICATION_JSON)
    public Response listLocations(@PathParam("bookObjectId") String bookObjectId,
            @Context HttpServletRequest request) {
        BaseRecord user = ServiceUtil.getPrincipalUser(request);
        try {
            return Response.status(200)
                .entity(JSONUtil.exportObject(PbServiceFacade.listLocations(user, bookObjectId)))
                .build();
        } catch (PictureBookException e) {
            return handlePictureBookException(e);
        }
    }

    /**
     * POST /{bookObjectId}/locations
     * Body: { name, description?, kind?: "interior|exterior|mixed|abstract", aliases?: [] }. Creates the
     * location in the book's world (or returns the one the name/alias already resolves to). 400 missing name
     * or unknown kind; 403 cannot update the book. No LOCATION node is created until the first render.
     */
    @RolesAllowed({"admin", "user"})
    @POST
    @Path("/{bookObjectId:[0-9A-Za-z\\-]+}/locations")
    @Produces(MediaType.APPLICATION_JSON)
    @Consumes(MediaType.APPLICATION_JSON)
    public Response createLocation(@PathParam("bookObjectId") String bookObjectId, String json,
            @Context HttpServletRequest request) {
        BaseRecord user = ServiceUtil.getPrincipalUser(request);
        Map<String, Object> body = bodyMap(json);
        if (body == null) return malformedBody();
        String name = bodyString(body, "name");
        if (name == null || name.isBlank()) return errorResponse(400, "name is required");
        try {
            return Response.status(200)
                .entity(JSONUtil.exportObject(PbServiceFacade.createLocation(user, bookObjectId, name,
                    bodyString(body, "description"), bodyString(body, "kind"), bodyStrings(body, "aliases"))))
                .build();
        } catch (PictureBookException e) {
            return handlePictureBookException(e);
        }
    }

    /** GET /{bookObjectId}/location/{objectId} - one entry of the library; 404 outside the book's world. */
    @RolesAllowed({"admin", "user"})
    @GET
    @Path("/{bookObjectId:[0-9A-Za-z\\-]+}/location/{objectId:[0-9A-Za-z\\-]+}")
    @Produces(MediaType.APPLICATION_JSON)
    public Response getLocation(@PathParam("bookObjectId") String bookObjectId,
            @PathParam("objectId") String objectId, @Context HttpServletRequest request) {
        BaseRecord user = ServiceUtil.getPrincipalUser(request);
        try {
            return Response.status(200)
                .entity(JSONUtil.exportObject(PbServiceFacade.getLocation(user, bookObjectId, objectId)))
                .build();
        } catch (PictureBookException e) {
            return handlePictureBookException(e);
        }
    }

    /**
     * PATCH /{bookObjectId}/location/{objectId}
     * Body: any of { description, kind, aliases: [] }. Only those keys are editable ({@code name} is not - a
     * rename is a merge); any other key is a 400 naming the editable set. 409 while the location is locked.
     */
    @RolesAllowed({"admin", "user"})
    @PATCH
    @Path("/{bookObjectId:[0-9A-Za-z\\-]+}/location/{objectId:[0-9A-Za-z\\-]+}")
    @Produces(MediaType.APPLICATION_JSON)
    @Consumes(MediaType.APPLICATION_JSON)
    public Response updateLocation(@PathParam("bookObjectId") String bookObjectId,
            @PathParam("objectId") String objectId, String json, @Context HttpServletRequest request) {
        BaseRecord user = ServiceUtil.getPrincipalUser(request);
        Map<String, Object> body = bodyMap(json);
        if (body == null) return malformedBody();
        try {
            return Response.status(200)
                .entity(JSONUtil.exportObject(PbServiceFacade.updateLocation(user, bookObjectId, objectId, body)))
                .build();
        } catch (PictureBookException e) {
            return handlePictureBookException(e);
        }
    }

    /**
     * DELETE /{bookObjectId}/location/{objectId}
     * Deletes the location, its variants, this book's LOCATION nodes for them and (book world) its POI +
     * store. 409 while locked or while any scene of any book sharing the world still references it.
     */
    @RolesAllowed({"admin", "user"})
    @DELETE
    @Path("/{bookObjectId:[0-9A-Za-z\\-]+}/location/{objectId:[0-9A-Za-z\\-]+}")
    @Produces(MediaType.APPLICATION_JSON)
    public Response deleteLocation(@PathParam("bookObjectId") String bookObjectId,
            @PathParam("objectId") String objectId, @Context HttpServletRequest request) {
        BaseRecord user = ServiceUtil.getPrincipalUser(request);
        try {
            return Response.status(200)
                .entity(JSONUtil.exportObject(PbServiceFacade.deleteLocation(user, bookObjectId, objectId)))
                .build();
        } catch (PictureBookException e) {
            return handlePictureBookException(e);
        }
    }

    /**
     * POST /{bookObjectId}/location/{objectId}/variants
     * Body: { name?, timeOfDay?, weather?, season?, viewpoint?, extra? } - at least one delta (400). The name
     * defaults to "&lt;location&gt; - &lt;deltas&gt;"; a duplicate name is 409, as is a locked location.
     */
    @RolesAllowed({"admin", "user"})
    @POST
    @Path("/{bookObjectId:[0-9A-Za-z\\-]+}/location/{objectId:[0-9A-Za-z\\-]+}/variants")
    @Produces(MediaType.APPLICATION_JSON)
    @Consumes(MediaType.APPLICATION_JSON)
    public Response createLocationVariant(@PathParam("bookObjectId") String bookObjectId,
            @PathParam("objectId") String objectId, String json, @Context HttpServletRequest request) {
        BaseRecord user = ServiceUtil.getPrincipalUser(request);
        Map<String, Object> body = bodyMap(json);
        if (body == null) return malformedBody();
        try {
            return Response.status(200)
                .entity(JSONUtil.exportObject(PbServiceFacade.createLocationVariant(user, bookObjectId, objectId,
                    bodyString(body, "name"), bodyString(body, "timeOfDay"), bodyString(body, "weather"),
                    bodyString(body, "season"), bodyString(body, "viewpoint"), bodyString(body, "extra"))))
                .build();
        } catch (PictureBookException e) {
            return handlePictureBookException(e);
        }
    }

    /**
     * POST /{bookObjectId}/location/{objectId}/render?variant=&amp;force=
     * Asynchronous render of the location (or, with {@code variant}, one of its variants) on its LOCATION node,
     * materialized on first use and seeded with the selected landscape of every scene of this book that uses
     * the location. 202 { jobId, runObjectId, ... }; 404 book / location / variant; 403; 409 locked, pinned or
     * already being rendered; 429 too many jobs. The SD backend comes from the server, never the caller.
     */
    @RolesAllowed({"admin", "user"})
    @POST
    @Path("/{bookObjectId:[0-9A-Za-z\\-]+}/location/{objectId:[0-9A-Za-z\\-]+}/render")
    @Produces(MediaType.APPLICATION_JSON)
    public Response renderLocation(@PathParam("bookObjectId") String bookObjectId,
            @PathParam("objectId") String objectId,
            @QueryParam("variant") String variantObjectId,
            @QueryParam("force") @DefaultValue("false") boolean force,
            @Context HttpServletRequest request, @Context ServletContext context) {
        BaseRecord user = ServiceUtil.getPrincipalUser(request);
        try {
            return Response.status(202)
                .entity(JSONUtil.exportObject(PbServiceFacade.requestLocationRender(user, bookObjectId, objectId,
                    variantObjectId, resolveSdApiType(context), resolveSdServer(context), force)))
                .build();
        } catch (PictureBookException e) {
            return handlePictureBookException(e);
        }
    }

    /**
     * POST /{bookObjectId}/location/{objectId}/describe
     * Body (optional): { chatConfigName }. "Describe this location visually" (V3 §14): returns
     * { bookObjectId, locationObjectId, description, scenesUsed, scenesReferencing, persisted:false } - an LLM-proposed
     * description for the editor to show; nothing is written (save it with PATCH /{book}/location/{id}). Same gates
     * as an edit; 404 unknown chat config; 409 locked; 502 when the LLM fails. Facade-only.
     */
    @RolesAllowed({"admin", "user"})
    @POST
    @Path("/{bookObjectId:[0-9A-Za-z\\-]+}/location/{objectId:[0-9A-Za-z\\-]+}/describe")
    @Produces(MediaType.APPLICATION_JSON)
    @Consumes(MediaType.APPLICATION_JSON)
    public Response describeLocation(@PathParam("bookObjectId") String bookObjectId,
            @PathParam("objectId") String objectId, String json, @Context HttpServletRequest request) {
        BaseRecord user = ServiceUtil.getPrincipalUser(request);
        Map<String, Object> body = (json == null || json.isBlank()) ? new LinkedHashMap<>() : bodyMap(json);
        if (body == null) return malformedBody();
        try {
            return Response.status(200)
                .entity(JSONUtil.exportObject(PbServiceFacade.describeLocation(user, bookObjectId, objectId,
                    bodyString(body, "chatConfigName"))))
                .build();
        } catch (PictureBookException e) {
            return handlePictureBookException(e);
        } catch (RuntimeException e) {
            org.cote.accountmanager.exceptions.ServiceDisabledException.rethrowIfDisabled(e);
            return unexpectedFailure("describeLocation", e);
        }
    }

    /**
     * POST /{bookObjectId}/location/{objectId}/lock
     * Body: { locked: true|false } - a JSON boolean, parsed exactly as /style/lock. While locked, edits, approving
     * or clearing an approved render, new renders, variants, delete and merge are all 409. Facade-only.
     */
    @RolesAllowed({"admin", "user"})
    @POST
    @Path("/{bookObjectId:[0-9A-Za-z\\-]+}/location/{objectId:[0-9A-Za-z\\-]+}/lock")
    @Produces(MediaType.APPLICATION_JSON)
    @Consumes(MediaType.APPLICATION_JSON)
    public Response lockLocation(@PathParam("bookObjectId") String bookObjectId,
            @PathParam("objectId") String objectId, String json, @Context HttpServletRequest request) {
        BaseRecord user = ServiceUtil.getPrincipalUser(request);
        Map<String, Object> body = bodyMap(json);
        if (body == null) return malformedBody();
        Object value = body.get("locked");
        if (!(value instanceof Boolean)) {
            return Response.status(400).entity("{\"error\":true,\"message\":\"locked must be a JSON boolean\"}").build();
        }
        try {
            return Response.status(200)
                .entity(JSONUtil.exportObject(PbServiceFacade.lockLocation(user, bookObjectId, objectId,
                    ((Boolean) value).booleanValue())))
                .build();
        } catch (PictureBookException e) {
            return handlePictureBookException(e);
        }
    }

    /**
     * POST /{bookObjectId}/locations/propose
     * Body: { chatConfigName? }. Submits the whole-book location pass as a job (V3 §21, P4-4; ruling 182 (9))
     * and answers 202 { jobId, jobStatus, kind, reused, bookObjectId }; poll GET /rest/job/{jobId} for the
     * pass result (the same shape the synchronous route returned: proposals, counts, hardFailure, cancelled).
     * 409 while another job holds the book; 429 at the principal's job cap.
     */
    @RolesAllowed({"admin", "user"})
    @POST
    @Path("/{bookObjectId:[0-9A-Za-z\\-]+}/locations/propose")
    @Produces(MediaType.APPLICATION_JSON)
    @Consumes(MediaType.APPLICATION_JSON)
    public Response proposeLocations(@PathParam("bookObjectId") String bookObjectId, String json,
            @Context HttpServletRequest request) {
        BaseRecord user = ServiceUtil.getPrincipalUser(request);
        Map<String, Object> body = bodyMap(json);
        if (body == null) return malformedBody();
        try {
            return Response.status(202)
                .entity(JSONUtil.exportObject(PbServiceFacade.requestProposeLocations(user, bookObjectId,
                    bodyString(body, "chatConfigName"))))
                .build();
        } catch (PictureBookException e) {
            return handlePictureBookException(e);
        } catch (RuntimeException e) {
            org.cote.accountmanager.exceptions.ServiceDisabledException.rethrowIfDisabled(e);
            return unexpectedFailure("proposeLocations", e);
        }
    }

    // ----- Covers (V3 §40; P9-3). Transport only; PbServiceFacade/PbCoverUtil own every rule -----

    /**
     * GET /{bookObjectId}/covers
     * The book's cover-type compositions (COVER, TITLE_PAGE, CHAPTER_OPENER, SERIES_ART) with their render state:
     * { bookObjectId, workflowObjectId, covers: { COVER: entry | null, ... } }, entry = { compositionObjectId,
     * nodeObjectId, nodeStatus, pinned, reviewStatus, titleSafeBand, approved: imageRef | null, latest: imageRef
     * | null }. Read-only - nothing is materialized by a GET (no workflow, no node, no composition). 404 book.
     * A ChapBook is an olio.pb.book, so this is its route too.
     */
    @RolesAllowed({"admin", "user"})
    @GET
    @Path("/{bookObjectId:[0-9A-Za-z\\-]+}/covers")
    @Produces(MediaType.APPLICATION_JSON)
    public Response covers(@PathParam("bookObjectId") String bookObjectId, @Context HttpServletRequest request) {
        BaseRecord user = ServiceUtil.getPrincipalUser(request);
        try {
            return Response.status(200)
                .entity(JSONUtil.exportObject(PbServiceFacade.coverView(user, bookObjectId)))
                .build();
        } catch (PictureBookException e) {
            return handlePictureBookException(e);
        } catch (RuntimeException e) {
            org.cote.accountmanager.exceptions.ServiceDisabledException.rethrowIfDisabled(e);
            return unexpectedFailure("covers", e);
        }
    }

    /**
     * POST /{bookObjectId}/covers/{purpose}
     * Body: { mode?, sceneObjectId?, chatConfigName? }. Get-or-create the composition of {purpose} (cover,
     * title-page, chapter-opener, series-art): idempotent - an existing composition is returned untouched
     * (existingReturned:true), never a 409. mode is auto (the LLM stages it from the book; default), from_scene
     * (clone the SCENE composition of sceneObjectId) or manual (an empty composition to fill in). 200 the
     * composition with its actors and elements; 400 bad purpose / mode; 403; 404 book or scene; 409 when the
     * book is not on the V3 path, or series-art on a book that is not a chapter of a series.
     */
    @RolesAllowed({"admin", "user"})
    @POST
    @Path("/{bookObjectId:[0-9A-Za-z\\-]+}/covers/{purpose:[0-9A-Za-z_\\-]+}")
    @Produces(MediaType.APPLICATION_JSON)
    @Consumes(MediaType.APPLICATION_JSON)
    public Response createCover(@PathParam("bookObjectId") String bookObjectId, @PathParam("purpose") String purpose,
            String json, @Context HttpServletRequest request, @Context ServletContext context) {
        BaseRecord user = ServiceUtil.getPrincipalUser(request);
        Map<String, Object> body = bodyMap(json);
        if (body == null) return malformedBody();
        try {
            return Response.status(200)
                .entity(JSONUtil.exportObject(PbServiceFacade.createCover(user, bookObjectId, purpose,
                    bodyString(body, "mode"), bodyString(body, "sceneObjectId"), bodyString(body, "chatConfigName"),
                    context.getInitParameter("datagen.path"))))
                .build();
        } catch (PictureBookException e) {
            return handlePictureBookException(e);
        } catch (RuntimeException e) {
            org.cote.accountmanager.exceptions.ServiceDisabledException.rethrowIfDisabled(e);
            return unexpectedFailure("createCover", e);
        }
    }

    /**
     * POST /{bookObjectId}/covers/{purpose}/render?force=
     * Asynchronous render of the {purpose} composition on its RENDER_PLAN node, materialized on first use. The
     * composition must already exist (create it first). 202 { jobId, runObjectId, nodeObjectId, ... }; 404 book
     * or no composition of that purpose; 403; 409 not on the V3 path, pinned, current (without force) or already
     * being rendered; 429 too many jobs. The SD backend comes from the server, never the caller.
     */
    @RolesAllowed({"admin", "user"})
    @POST
    @Path("/{bookObjectId:[0-9A-Za-z\\-]+}/covers/{purpose:[0-9A-Za-z_\\-]+}/render")
    @Produces(MediaType.APPLICATION_JSON)
    public Response renderCover(@PathParam("bookObjectId") String bookObjectId, @PathParam("purpose") String purpose,
            @QueryParam("force") @DefaultValue("false") boolean force,
            @Context HttpServletRequest request, @Context ServletContext context) {
        BaseRecord user = ServiceUtil.getPrincipalUser(request);
        try {
            return Response.status(202)
                .entity(JSONUtil.exportObject(PbServiceFacade.requestCoverRender(user, bookObjectId, purpose,
                    resolveSdApiType(context), resolveSdServer(context), force)))
                .build();
        } catch (PictureBookException e) {
            return handlePictureBookException(e);
        } catch (RuntimeException e) {
            org.cote.accountmanager.exceptions.ServiceDisabledException.rethrowIfDisabled(e);
            return unexpectedFailure("renderCover", e);
        }
    }

    /**
     * GET /{bookObjectId}/covers/{purpose}
     * The board of the {purpose} composition (P9-4): { bookObjectId, purpose, compositionObjectId, composition,
     * actors, elements, cover } - the scene composition GET shape keyed by purpose, plus the covers-list entry
     * for its render state. Read-only; readable by anyone who can read the book. 400 bad purpose; 404 book or no
     * composition of that purpose (create it first).
     */
    @RolesAllowed({"admin", "user"})
    @GET
    @Path("/{bookObjectId:[0-9A-Za-z\\-]+}/covers/{purpose:[0-9A-Za-z_\\-]+}")
    @Produces(MediaType.APPLICATION_JSON)
    public Response cover(@PathParam("bookObjectId") String bookObjectId, @PathParam("purpose") String purpose,
            @Context HttpServletRequest request) {
        BaseRecord user = ServiceUtil.getPrincipalUser(request);
        try {
            return Response.status(200)
                .entity(JSONUtil.exportObject(PbServiceFacade.getCover(user, bookObjectId, purpose)))
                .build();
        } catch (PictureBookException e) {
            return handlePictureBookException(e);
        } catch (RuntimeException e) {
            org.cote.accountmanager.exceptions.ServiceDisabledException.rethrowIfDisabled(e);
            return unexpectedFailure("cover", e);
        }
    }

    /**
     * PATCH /{bookObjectId}/covers/{purpose}
     * Body: the composition fields to change (settingText, action, mood, shotType, viewpoint, cameraText, props,
     * configOverride, promptOverride, promptLocked, focalActorObjectId, titleSafeBand). Same contract as the scene
     * composition PATCH, keyed by purpose: revision bumps, source becomes USER, and the cover's render node (when
     * it has one) is marked STALE so the next render needs no force. 200 { ..., updated:true, revision, nodeStale,
     * nodeStatus, composition }; 400 unknown key / bad purpose; 403; 404 book or no composition; 409 not on V3.
     */
    @RolesAllowed({"admin", "user"})
    @PATCH
    @Path("/{bookObjectId:[0-9A-Za-z\\-]+}/covers/{purpose:[0-9A-Za-z_\\-]+}")
    @Produces(MediaType.APPLICATION_JSON)
    @Consumes(MediaType.APPLICATION_JSON)
    public Response patchCover(@PathParam("bookObjectId") String bookObjectId, @PathParam("purpose") String purpose,
            String json, @Context HttpServletRequest request) {
        BaseRecord user = ServiceUtil.getPrincipalUser(request);
        Map<String, Object> body = bodyMap(json);
        if (body == null) return malformedBody();
        try {
            return Response.status(200)
                .entity(JSONUtil.exportObject(PbServiceFacade.patchCover(user, bookObjectId, purpose, body)))
                .build();
        } catch (PictureBookException e) {
            return handlePictureBookException(e);
        } catch (RuntimeException e) {
            org.cote.accountmanager.exceptions.ServiceDisabledException.rethrowIfDisabled(e);
            return unexpectedFailure("patchCover", e);
        }
    }

    /**
     * POST /{bookObjectId}/covers/{purpose}/plan
     * The RenderPlan the {purpose} composition would render with (P9-4): the scene plan inspector keyed by purpose.
     * Body (all optional): { promptOverride, raw, preset, model }. Read-only - nothing is persisted or sent to SD;
     * the SD backend comes from the server. 200 the plan + estimate + contentHash + planSummary; 400 bad purpose /
     * preset / a composition with no description to render from; 404 book or no composition; 409 style chain partial.
     */
    @RolesAllowed({"admin", "user"})
    @POST
    @Path("/{bookObjectId:[0-9A-Za-z\\-]+}/covers/{purpose:[0-9A-Za-z_\\-]+}/plan")
    @Produces(MediaType.APPLICATION_JSON)
    @Consumes(MediaType.APPLICATION_JSON)
    public Response planCover(@PathParam("bookObjectId") String bookObjectId, @PathParam("purpose") String purpose,
            String json, @Context HttpServletRequest request, @Context ServletContext context) {
        BaseRecord user = ServiceUtil.getPrincipalUser(request);
        Map<String, Object> body = bodyMap(json);
        if (body == null) return malformedBody();
        try {
            return Response.status(200)
                .entity(JSONUtil.exportObject(PbServiceFacade.planCover(user, bookObjectId, purpose, body,
                    resolveSdApiType(context), resolveSdServer(context))))
                .build();
        } catch (PictureBookException e) {
            return handlePictureBookException(e);
        } catch (RuntimeException e) {
            org.cote.accountmanager.exceptions.ServiceDisabledException.rethrowIfDisabled(e);
            return unexpectedFailure("planCover", e);
        }
    }

    // ----- Compose (V3 §9, §9.1, §21; P4-4). Transport only; PbServiceFacade/PbComposeJobUtil own every rule -----

    private static boolean bodyBoolean(Map<String, Object> body, String key, boolean dflt) {
        Object v = body.get(key);
        if (v instanceof Boolean) return ((Boolean) v).booleanValue();
        if (v instanceof String) return Boolean.parseBoolean(((String) v).trim());
        return dflt;
    }

    /**
     * Unchecked failure below the facade (OlioContext init, a job registry refusal, a null from a
     * missing fixture): answer a parseable 500 JSON body, never Jersey's HTML page. The UX reads body.error.
     */
    private Response unexpectedFailure(String route, RuntimeException e) {
        // A switched-off service is a 503 (ServiceDisabledExceptionMapper), never a 500.
        org.cote.accountmanager.exceptions.ServiceDisabledException.rethrowIfDisabled(e);
        logger.error(route + " failed unexpectedly: " + e.getMessage(), e);
        Throwable root = e;
        while (root.getCause() != null) root = root.getCause();
        String errMsg = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
        String causeMsg = (root != e && root.getMessage() != null) ? root.getMessage() : null;
        if (causeMsg != null) {
            return Response.status(500).entity(
                "{\"error\":" + escapeJson(errMsg) + ",\"cause\":" + escapeJson(causeMsg) + "}"
            ).build();
        }
        return errorResponse(500, errMsg);
    }

    /**
     * POST /{bookObjectId}/compose
     * Body: { quickStart?, force?, chatConfigName? }. Submits the whole-book compose job: every scene without a
     * current composition is composed in story order, then the location pass runs; quickStart also renders a
     * DRAFT of each newly composed scene. 202 { submitted:true, jobId, jobStatus, reused, sceneCount,
     * scenesToCompose, ... } when queued; 200 { submitted:false, reason, ... } when nothing needs composing
     * (idempotent on a composed book - a client may call it on every V3 open). 409 when the book is not on the
     * V3 path or another job holds it; 429 at the principal's job cap; 500 when quickStart has no SD backend.
     */
    @RolesAllowed({"admin", "user"})
    @POST
    @Path("/{bookObjectId:[0-9A-Za-z\\-]+}/compose")
    @Produces(MediaType.APPLICATION_JSON)
    @Consumes(MediaType.APPLICATION_JSON)
    public Response compose(@PathParam("bookObjectId") String bookObjectId, String json,
            @Context HttpServletRequest request, @Context ServletContext context) {
        BaseRecord user = ServiceUtil.getPrincipalUser(request);
        Map<String, Object> body = bodyMap(json);
        if (body == null) return malformedBody();
        try {
            Map<String, Object> out = PbServiceFacade.requestCompose(user, bookObjectId,
                bodyBoolean(body, "quickStart", false), bodyBoolean(body, "force", false),
                bodyString(body, "chatConfigName"), resolveSdApiType(context), resolveSdServer(context),
                context.getInitParameter("datagen.path"));
            boolean submitted = Boolean.TRUE.equals(out.get("submitted"));
            return Response.status(submitted ? 202 : 200).entity(JSONUtil.exportObject(out)).build();
        } catch (PictureBookException e) {
            return handlePictureBookException(e);
        } catch (RuntimeException e) {
            org.cote.accountmanager.exceptions.ServiceDisabledException.rethrowIfDisabled(e);
            return unexpectedFailure("compose", e);
        }
    }

    /**
     * POST /{bookObjectId}/scene/{sceneObjectId}/compose
     * Body: { force?, chatConfigName? }. Composes one scene synchronously (one LLM call) and returns the
     * composition with its actors and elements. Without force a user-edited composition is left alone
     * (skippedUserEdited). 409 while the book's compose job is running, or when the book is not on the V3 path.
     */
    @RolesAllowed({"admin", "user"})
    @POST
    @Path("/{bookObjectId:[0-9A-Za-z\\-]+}/scene/{sceneObjectId:[0-9A-Za-z\\-]+}/compose")
    @Produces(MediaType.APPLICATION_JSON)
    @Consumes(MediaType.APPLICATION_JSON)
    public Response composeScene(@PathParam("bookObjectId") String bookObjectId,
            @PathParam("sceneObjectId") String sceneObjectId, String json,
            @Context HttpServletRequest request, @Context ServletContext context) {
        BaseRecord user = ServiceUtil.getPrincipalUser(request);
        Map<String, Object> body = bodyMap(json);
        if (body == null) return malformedBody();
        try {
            return Response.status(200)
                .entity(JSONUtil.exportObject(PbServiceFacade.composeScene(user, bookObjectId, sceneObjectId,
                    bodyString(body, "chatConfigName"), bodyBoolean(body, "force", false),
                    context.getInitParameter("datagen.path"))))
                .build();
        } catch (PictureBookException e) {
            return handlePictureBookException(e);
        } catch (RuntimeException e) {
            org.cote.accountmanager.exceptions.ServiceDisabledException.rethrowIfDisabled(e);
            return unexpectedFailure("composeScene", e);
        }
    }

    // ----- Wardrobe (V3 §6, §6.1, §6.2; P4-5). Transport only; PbServiceFacade/PbWardrobeUtil own every rule -----

    /**
     * GET /{bookObjectId}/character/{characterObjectId}/wardrobe
     * The character's wardrobe: every store apparel with its wearables and reference gallery, the default
     * (inuse) and any legacy sceneIndex tag. 404 when the character is not of this book.
     */
    @RolesAllowed({"admin", "user"})
    @GET
    @Path("/{bookObjectId:[0-9A-Za-z\\-]+}/character/{characterObjectId:[0-9A-Za-z\\-]+}/wardrobe")
    @Produces(MediaType.APPLICATION_JSON)
    public Response listWardrobe(@PathParam("bookObjectId") String bookObjectId,
            @PathParam("characterObjectId") String characterObjectId, @Context HttpServletRequest request) {
        BaseRecord user = ServiceUtil.getPrincipalUser(request);
        try {
            return Response.status(200)
                .entity(JSONUtil.exportObject(PbServiceFacade.listWardrobe(user, bookObjectId, characterObjectId)))
                .build();
        } catch (PictureBookException e) {
            return handlePictureBookException(e);
        } catch (RuntimeException e) {
            org.cote.accountmanager.exceptions.ServiceDisabledException.rethrowIfDisabled(e);
            return unexpectedFailure("listWardrobe", e);
        }
    }

    /**
     * POST /{bookObjectId}/character/{characterObjectId}/wardrobe
     * Body: { description, chatConfigName? }. Adds an alternate outfit from the description (LLM item pick +
     * apparel generator, inuse=false) and answers 201 { apparelObjectId, name, description, reused, items, ... };
     * 200 with reused:true when the description is already in the wardrobe. 400 blank description; 409 wardrobe
     * full or no world context; 502 the LLM produced nothing usable.
     */
    @RolesAllowed({"admin", "user"})
    @POST
    @Path("/{bookObjectId:[0-9A-Za-z\\-]+}/character/{characterObjectId:[0-9A-Za-z\\-]+}/wardrobe")
    @Produces(MediaType.APPLICATION_JSON)
    @Consumes(MediaType.APPLICATION_JSON)
    public Response createWardrobeAlternate(@PathParam("bookObjectId") String bookObjectId,
            @PathParam("characterObjectId") String characterObjectId, String json,
            @Context HttpServletRequest request, @Context ServletContext context) {
        BaseRecord user = ServiceUtil.getPrincipalUser(request);
        Map<String, Object> body = bodyMap(json);
        if (body == null) return malformedBody();
        try {
            Map<String, Object> out = PbServiceFacade.createAlternate(user, bookObjectId, characterObjectId,
                bodyString(body, "description"), bodyString(body, "chatConfigName"),
                context.getInitParameter("datagen.path"));
            boolean reused = Boolean.TRUE.equals(out.get("reused"));
            return Response.status(reused ? 200 : 201).entity(JSONUtil.exportObject(out)).build();
        } catch (PictureBookException e) {
            return handlePictureBookException(e);
        } catch (RuntimeException e) {
            org.cote.accountmanager.exceptions.ServiceDisabledException.rethrowIfDisabled(e);
            return unexpectedFailure("createWardrobeAlternate", e);
        }
    }

    /**
     * PUT /{bookObjectId}/character/{characterObjectId}/wardrobe/{apparelObjectId}/default
     * Makes the apparel the character's default (inuse); only scenes whose outfit resolved to the default are
     * marked stale. 400 apparel not in this character's wardrobe; 404 character / apparel.
     */
    @RolesAllowed({"admin", "user"})
    @PUT
    @Path("/{bookObjectId:[0-9A-Za-z\\-]+}/character/{characterObjectId:[0-9A-Za-z\\-]+}/wardrobe/{apparelObjectId:[0-9A-Za-z\\-]+}/default")
    @Produces(MediaType.APPLICATION_JSON)
    public Response setDefaultApparel(@PathParam("bookObjectId") String bookObjectId,
            @PathParam("characterObjectId") String characterObjectId, @PathParam("apparelObjectId") String apparelObjectId,
            @Context HttpServletRequest request) {
        BaseRecord user = ServiceUtil.getPrincipalUser(request);
        try {
            return Response.status(200)
                .entity(JSONUtil.exportObject(PbServiceFacade.setDefaultApparel(user, bookObjectId, characterObjectId, apparelObjectId)))
                .build();
        } catch (PictureBookException e) {
            return handlePictureBookException(e);
        } catch (RuntimeException e) {
            org.cote.accountmanager.exceptions.ServiceDisabledException.rethrowIfDisabled(e);
            return unexpectedFailure("setDefaultApparel", e);
        }
    }

    /**
     * POST /{bookObjectId}/character/{characterObjectId}/wardrobe/{apparelObjectId}/reference
     * Queues the apparel's reference-image job (mannequin render by the book's style, linked into
     * apparel.gallery) and answers 202 { jobId, jobStatus, kind, reused }; poll GET /rest/job/{jobId}.
     * 404 character / apparel; 400 apparel of another character; 409 a job is already running for the
     * apparel; 500 no SD backend.
     */
    @RolesAllowed({"admin", "user"})
    @POST
    @Path("/{bookObjectId:[0-9A-Za-z\\-]+}/character/{characterObjectId:[0-9A-Za-z\\-]+}/wardrobe/{apparelObjectId:[0-9A-Za-z\\-]+}/reference")
    @Produces(MediaType.APPLICATION_JSON)
    public Response requestApparelReference(@PathParam("bookObjectId") String bookObjectId,
            @PathParam("characterObjectId") String characterObjectId, @PathParam("apparelObjectId") String apparelObjectId,
            @Context HttpServletRequest request, @Context ServletContext context) {
        BaseRecord user = ServiceUtil.getPrincipalUser(request);
        try {
            return Response.status(202)
                .entity(JSONUtil.exportObject(PbServiceFacade.requestApparelReference(user, bookObjectId, characterObjectId,
                    apparelObjectId, resolveSdApiType(context), resolveSdServer(context))))
                .build();
        } catch (PictureBookException e) {
            return handlePictureBookException(e);
        } catch (RuntimeException e) {
            org.cote.accountmanager.exceptions.ServiceDisabledException.rethrowIfDisabled(e);
            return unexpectedFailure("requestApparelReference", e);
        }
    }

    /**
     * PUT /{bookObjectId}/composition/{compositionObjectId}/actor/{actorObjectId}/apparel
     * Body: { apparelObjectId } to pin, or {} / { apparelObjectId: null } to unpin. The apparel must be in the
     * actor's character's wardrobe (400). The scene and every later scene that carried the outfit from it are
     * marked stale. 404 composition / actor not of this book.
     */
    @RolesAllowed({"admin", "user"})
    @PUT
    @Path("/{bookObjectId:[0-9A-Za-z\\-]+}/composition/{compositionObjectId:[0-9A-Za-z\\-]+}/actor/{actorObjectId:[0-9A-Za-z\\-]+}/apparel")
    @Produces(MediaType.APPLICATION_JSON)
    @Consumes(MediaType.APPLICATION_JSON)
    public Response pinActorApparel(@PathParam("bookObjectId") String bookObjectId,
            @PathParam("compositionObjectId") String compositionObjectId, @PathParam("actorObjectId") String actorObjectId,
            String json, @Context HttpServletRequest request) {
        BaseRecord user = ServiceUtil.getPrincipalUser(request);
        Map<String, Object> body = (json == null || json.trim().isEmpty()) ? new LinkedHashMap<>() : bodyMap(json);
        if (body == null) return malformedBody();
        try {
            return Response.status(200)
                .entity(JSONUtil.exportObject(PbServiceFacade.pinActorApparel(user, bookObjectId, compositionObjectId, actorObjectId,
                    bodyString(body, "apparelObjectId"))))
                .build();
        } catch (PictureBookException e) {
            return handlePictureBookException(e);
        } catch (RuntimeException e) {
            org.cote.accountmanager.exceptions.ServiceDisabledException.rethrowIfDisabled(e);
            return unexpectedFailure("pinActorApparel", e);
        }
    }

    /**
     * GET /{bookObjectId}/composition/{compositionObjectId}/outfits
     * The resolved outfit of each actor of the composition: pinned, carried from an earlier scene's pin, the
     * character's default, or none - with its label. 404 composition not of this book.
     */
    @RolesAllowed({"admin", "user"})
    @GET
    @Path("/{bookObjectId:[0-9A-Za-z\\-]+}/composition/{compositionObjectId:[0-9A-Za-z\\-]+}/outfits")
    @Produces(MediaType.APPLICATION_JSON)
    public Response compositionOutfits(@PathParam("bookObjectId") String bookObjectId,
            @PathParam("compositionObjectId") String compositionObjectId, @Context HttpServletRequest request) {
        BaseRecord user = ServiceUtil.getPrincipalUser(request);
        try {
            return Response.status(200)
                .entity(JSONUtil.exportObject(PbServiceFacade.compositionOutfits(user, bookObjectId, compositionObjectId)))
                .build();
        } catch (PictureBookException e) {
            return handlePictureBookException(e);
        } catch (RuntimeException e) {
            org.cote.accountmanager.exceptions.ServiceDisabledException.rethrowIfDisabled(e);
            return unexpectedFailure("compositionOutfits", e);
        }
    }

    /**
     * POST /{bookObjectId}/composition/{compositionObjectId}/element/{elementObjectId}/promote
     * Promote a scene element to an olio.item held by the scene's location (V3 §7.2 rule 4): the item is
     * written as the olio principal after the book authorization, added to the location's POI store as the
     * caller, and the element is linked to it. Idempotent. 404 composition/element not of this book;
     * 409 no location or POI store; 403 no update on the book or the store.
     */
    @RolesAllowed({"admin", "user"})
    @POST
    @Path("/{bookObjectId:[0-9A-Za-z\\-]+}/composition/{compositionObjectId:[0-9A-Za-z\\-]+}/element/{elementObjectId:[0-9A-Za-z\\-]+}/promote")
    @Produces(MediaType.APPLICATION_JSON)
    public Response promoteElement(@PathParam("bookObjectId") String bookObjectId,
            @PathParam("compositionObjectId") String compositionObjectId,
            @PathParam("elementObjectId") String elementObjectId, @Context HttpServletRequest request) {
        BaseRecord user = ServiceUtil.getPrincipalUser(request);
        try {
            return Response.status(200)
                .entity(JSONUtil.exportObject(PbServiceFacade.promoteElement(user, bookObjectId, compositionObjectId, elementObjectId)))
                .build();
        } catch (PictureBookException e) {
            return handlePictureBookException(e);
        } catch (RuntimeException e) {
            org.cote.accountmanager.exceptions.ServiceDisabledException.rethrowIfDisabled(e);
            return unexpectedFailure("promoteElement", e);
        }
    }

    // ----- Composition board (V3 §8, §24, §27; P4-8). Transport only; PbServiceFacade/PbComposeUtil own every rule -----

    /**
     * GET /{bookObjectId}/scene/{sceneObjectId}/composition
     * The scene's composition (SCENE for a PictureBook, CHAPBOOK_PAGE for a ChapBook page) with its actor and
     * element rows. 404 when the scene is not of the book or has no composition yet.
     */
    @RolesAllowed({"admin", "user"})
    @GET
    @Path("/{bookObjectId:[0-9A-Za-z\\-]+}/scene/{sceneObjectId:[0-9A-Za-z\\-]+}/composition")
    @Produces(MediaType.APPLICATION_JSON)
    public Response getSceneComposition(@PathParam("bookObjectId") String bookObjectId,
            @PathParam("sceneObjectId") String sceneObjectId, @Context HttpServletRequest request) {
        BaseRecord user = ServiceUtil.getPrincipalUser(request);
        try {
            return Response.status(200)
                .entity(JSONUtil.exportObject(PbServiceFacade.getSceneComposition(user, bookObjectId, sceneObjectId)))
                .build();
        } catch (PictureBookException e) {
            return handlePictureBookException(e);
        } catch (RuntimeException e) {
            org.cote.accountmanager.exceptions.ServiceDisabledException.rethrowIfDisabled(e);
            return unexpectedFailure("getSceneComposition", e);
        }
    }

    /**
     * PATCH /{bookObjectId}/scene/{sceneObjectId}/composition
     * Row-level edit of the composition's own fields (settingText, action, mood, shotType, viewpoint, cameraText,
     * props, configOverride, promptOverride, promptLocked, focalActorObjectId). Marks the scene node STALE.
     * 400 unknown or invalid field; 403 no update on the book; 404 scene/composition not of the book.
     */
    @RolesAllowed({"admin", "user"})
    @PATCH
    @Path("/{bookObjectId:[0-9A-Za-z\\-]+}/scene/{sceneObjectId:[0-9A-Za-z\\-]+}/composition")
    @Produces(MediaType.APPLICATION_JSON)
    @Consumes(MediaType.APPLICATION_JSON)
    public Response patchSceneComposition(@PathParam("bookObjectId") String bookObjectId,
            @PathParam("sceneObjectId") String sceneObjectId, String json, @Context HttpServletRequest request) {
        BaseRecord user = ServiceUtil.getPrincipalUser(request);
        Map<String, Object> body = bodyMap(json);
        if (body == null) return malformedBody();
        try {
            return Response.status(200)
                .entity(JSONUtil.exportObject(PbServiceFacade.patchSceneComposition(user, bookObjectId, sceneObjectId, body)))
                .build();
        } catch (PictureBookException e) {
            return handlePictureBookException(e);
        } catch (RuntimeException e) {
            org.cote.accountmanager.exceptions.ServiceDisabledException.rethrowIfDisabled(e);
            return unexpectedFailure("patchSceneComposition", e);
        }
    }

    /**
     * POST /{bookObjectId}/composition/{compositionObjectId}/actor
     * Adds an actor row (characterObjectId or description; a character is fixed for the row's life).
     * 409 on a ChapBook page composition (G-35).
     */
    @RolesAllowed({"admin", "user"})
    @POST
    @Path("/{bookObjectId:[0-9A-Za-z\\-]+}/composition/{compositionObjectId:[0-9A-Za-z\\-]+}/actor")
    @Produces(MediaType.APPLICATION_JSON)
    @Consumes(MediaType.APPLICATION_JSON)
    public Response addCompositionActor(@PathParam("bookObjectId") String bookObjectId,
            @PathParam("compositionObjectId") String compositionObjectId, String json, @Context HttpServletRequest request) {
        BaseRecord user = ServiceUtil.getPrincipalUser(request);
        Map<String, Object> body = bodyMap(json);
        if (body == null) return malformedBody();
        try {
            return Response.status(200)
                .entity(JSONUtil.exportObject(PbServiceFacade.addActor(user, bookObjectId, compositionObjectId, body)))
                .build();
        } catch (PictureBookException e) {
            return handlePictureBookException(e);
        } catch (RuntimeException e) {
            org.cote.accountmanager.exceptions.ServiceDisabledException.rethrowIfDisabled(e);
            return unexpectedFailure("addCompositionActor", e);
        }
    }

    /**
     * PATCH /{bookObjectId}/composition/{compositionObjectId}/actor/{actorObjectId}
     * Row-level edit of one actor (pose, expression, action, facing, x/y/w/h, depth, count, description,
     * role, priority, referencePolicy). Character and apparel are refused here (400): the outfit is pinned
     * through PUT .../actor/{actorObjectId}/apparel. 404 actor not of the composition.
     */
    @RolesAllowed({"admin", "user"})
    @PATCH
    @Path("/{bookObjectId:[0-9A-Za-z\\-]+}/composition/{compositionObjectId:[0-9A-Za-z\\-]+}/actor/{actorObjectId:[0-9A-Za-z\\-]+}")
    @Produces(MediaType.APPLICATION_JSON)
    @Consumes(MediaType.APPLICATION_JSON)
    public Response patchCompositionActor(@PathParam("bookObjectId") String bookObjectId,
            @PathParam("compositionObjectId") String compositionObjectId,
            @PathParam("actorObjectId") String actorObjectId, String json, @Context HttpServletRequest request) {
        BaseRecord user = ServiceUtil.getPrincipalUser(request);
        Map<String, Object> body = bodyMap(json);
        if (body == null) return malformedBody();
        try {
            return Response.status(200)
                .entity(JSONUtil.exportObject(PbServiceFacade.patchActor(user, bookObjectId, compositionObjectId, actorObjectId, body)))
                .build();
        } catch (PictureBookException e) {
            return handlePictureBookException(e);
        } catch (RuntimeException e) {
            org.cote.accountmanager.exceptions.ServiceDisabledException.rethrowIfDisabled(e);
            return unexpectedFailure("patchCompositionActor", e);
        }
    }

    /**
     * DELETE /{bookObjectId}/composition/{compositionObjectId}/actor/{actorObjectId}
     * Removes one actor row; a focal actor is un-set from the composition first.
     */
    @RolesAllowed({"admin", "user"})
    @DELETE
    @Path("/{bookObjectId:[0-9A-Za-z\\-]+}/composition/{compositionObjectId:[0-9A-Za-z\\-]+}/actor/{actorObjectId:[0-9A-Za-z\\-]+}")
    @Produces(MediaType.APPLICATION_JSON)
    public Response deleteCompositionActor(@PathParam("bookObjectId") String bookObjectId,
            @PathParam("compositionObjectId") String compositionObjectId,
            @PathParam("actorObjectId") String actorObjectId, @Context HttpServletRequest request) {
        BaseRecord user = ServiceUtil.getPrincipalUser(request);
        try {
            return Response.status(200)
                .entity(JSONUtil.exportObject(PbServiceFacade.deleteActor(user, bookObjectId, compositionObjectId, actorObjectId)))
                .build();
        } catch (PictureBookException e) {
            return handlePictureBookException(e);
        } catch (RuntimeException e) {
            org.cote.accountmanager.exceptions.ServiceDisabledException.rethrowIfDisabled(e);
            return unexpectedFailure("deleteCompositionActor", e);
        }
    }

    /**
     * POST /{bookObjectId}/composition/{compositionObjectId}/element
     * Adds an element row (elementType + description required). Allowed on ChapBook page compositions.
     */
    @RolesAllowed({"admin", "user"})
    @POST
    @Path("/{bookObjectId:[0-9A-Za-z\\-]+}/composition/{compositionObjectId:[0-9A-Za-z\\-]+}/element")
    @Produces(MediaType.APPLICATION_JSON)
    @Consumes(MediaType.APPLICATION_JSON)
    public Response addCompositionElement(@PathParam("bookObjectId") String bookObjectId,
            @PathParam("compositionObjectId") String compositionObjectId, String json, @Context HttpServletRequest request) {
        BaseRecord user = ServiceUtil.getPrincipalUser(request);
        Map<String, Object> body = bodyMap(json);
        if (body == null) return malformedBody();
        try {
            return Response.status(200)
                .entity(JSONUtil.exportObject(PbServiceFacade.addElement(user, bookObjectId, compositionObjectId, body)))
                .build();
        } catch (PictureBookException e) {
            return handlePictureBookException(e);
        } catch (RuntimeException e) {
            org.cote.accountmanager.exceptions.ServiceDisabledException.rethrowIfDisabled(e);
            return unexpectedFailure("addCompositionElement", e);
        }
    }

    /**
     * PATCH /{bookObjectId}/composition/{compositionObjectId}/element/{elementObjectId}
     * Row-level edit of one element (elementType, description, x/y/w/h, depth, importance). The item is
     * refused here (400): it is bound through POST .../element/{elementObjectId}/promote.
     */
    @RolesAllowed({"admin", "user"})
    @PATCH
    @Path("/{bookObjectId:[0-9A-Za-z\\-]+}/composition/{compositionObjectId:[0-9A-Za-z\\-]+}/element/{elementObjectId:[0-9A-Za-z\\-]+}")
    @Produces(MediaType.APPLICATION_JSON)
    @Consumes(MediaType.APPLICATION_JSON)
    public Response patchCompositionElement(@PathParam("bookObjectId") String bookObjectId,
            @PathParam("compositionObjectId") String compositionObjectId,
            @PathParam("elementObjectId") String elementObjectId, String json, @Context HttpServletRequest request) {
        BaseRecord user = ServiceUtil.getPrincipalUser(request);
        Map<String, Object> body = bodyMap(json);
        if (body == null) return malformedBody();
        try {
            return Response.status(200)
                .entity(JSONUtil.exportObject(PbServiceFacade.patchElement(user, bookObjectId, compositionObjectId, elementObjectId, body)))
                .build();
        } catch (PictureBookException e) {
            return handlePictureBookException(e);
        } catch (RuntimeException e) {
            org.cote.accountmanager.exceptions.ServiceDisabledException.rethrowIfDisabled(e);
            return unexpectedFailure("patchCompositionElement", e);
        }
    }

    /**
     * DELETE /{bookObjectId}/composition/{compositionObjectId}/element/{elementObjectId}
     * Removes one element row.
     */
    @RolesAllowed({"admin", "user"})
    @DELETE
    @Path("/{bookObjectId:[0-9A-Za-z\\-]+}/composition/{compositionObjectId:[0-9A-Za-z\\-]+}/element/{elementObjectId:[0-9A-Za-z\\-]+}")
    @Produces(MediaType.APPLICATION_JSON)
    public Response deleteCompositionElement(@PathParam("bookObjectId") String bookObjectId,
            @PathParam("compositionObjectId") String compositionObjectId,
            @PathParam("elementObjectId") String elementObjectId, @Context HttpServletRequest request) {
        BaseRecord user = ServiceUtil.getPrincipalUser(request);
        try {
            return Response.status(200)
                .entity(JSONUtil.exportObject(PbServiceFacade.deleteElement(user, bookObjectId, compositionObjectId, elementObjectId)))
                .build();
        } catch (PictureBookException e) {
            return handlePictureBookException(e);
        } catch (RuntimeException e) {
            org.cote.accountmanager.exceptions.ServiceDisabledException.rethrowIfDisabled(e);
            return unexpectedFailure("deleteCompositionElement", e);
        }
    }

    /**
     * POST /{bookObjectId}/wardrobe/migrate-scene-tags
     * Turns the legacy sceneIndex apparel tags of the book's characters into pins on the matching scene actors.
     * Idempotent; never overwrites an existing pin. 409 when the book has no world.
     */
    @RolesAllowed({"admin", "user"})
    @POST
    @Path("/{bookObjectId:[0-9A-Za-z\\-]+}/wardrobe/migrate-scene-tags")
    @Produces(MediaType.APPLICATION_JSON)
    public Response migrateSceneTags(@PathParam("bookObjectId") String bookObjectId, @Context HttpServletRequest request) {
        BaseRecord user = ServiceUtil.getPrincipalUser(request);
        try {
            return Response.status(200)
                .entity(JSONUtil.exportObject(PbServiceFacade.migrateSceneTags(user, bookObjectId)))
                .build();
        } catch (PictureBookException e) {
            return handlePictureBookException(e);
        } catch (RuntimeException e) {
            org.cote.accountmanager.exceptions.ServiceDisabledException.rethrowIfDisabled(e);
            return unexpectedFailure("migrateSceneTags", e);
        }
    }

    /** GET /{bookObjectId}/locations/proposed?status=proposed|accepted|rejected - the book's proposals (all when no status). */
    @RolesAllowed({"admin", "user"})
    @GET
    @Path("/{bookObjectId:[0-9A-Za-z\\-]+}/locations/proposed")
    @Produces(MediaType.APPLICATION_JSON)
    public Response listLocationProposals(@PathParam("bookObjectId") String bookObjectId,
            @QueryParam("status") String status, @Context HttpServletRequest request) {
        BaseRecord user = ServiceUtil.getPrincipalUser(request);
        try {
            return Response.status(200)
                .entity(JSONUtil.exportObject(PbServiceFacade.listLocationProposals(user, bookObjectId, status)))
                .build();
        } catch (PictureBookException e) {
            return handlePictureBookException(e);
        }
    }

    /**
     * POST /{bookObjectId}/locations/proposed/{proposalObjectId}/accept
     * Body: { overwrite?: false }. Resolves or creates the location, re-points the proposal's scenes (with
     * {@code overwrite}, also scenes already pointing elsewhere), and - when this book has a workflow - materializes
     * the LOCATION node seeded from those scenes' landscapes. 404 not in this book; 409 unless PROPOSED.
     */
    @RolesAllowed({"admin", "user"})
    @POST
    @Path("/{bookObjectId:[0-9A-Za-z\\-]+}/locations/proposed/{proposalObjectId:[0-9A-Za-z\\-]+}/accept")
    @Produces(MediaType.APPLICATION_JSON)
    @Consumes(MediaType.APPLICATION_JSON)
    public Response acceptLocationProposal(@PathParam("bookObjectId") String bookObjectId,
            @PathParam("proposalObjectId") String proposalObjectId, String json, @Context HttpServletRequest request) {
        BaseRecord user = ServiceUtil.getPrincipalUser(request);
        Map<String, Object> body = bodyMap(json);
        if (body == null) return malformedBody();
        Object ow = body.get("overwrite");
        boolean overwrite = (ow instanceof Boolean) && ((Boolean) ow).booleanValue();
        try {
            return Response.status(200)
                .entity(JSONUtil.exportObject(PbServiceFacade.acceptLocationProposal(user, bookObjectId, proposalObjectId, overwrite)))
                .build();
        } catch (PictureBookException e) {
            return handlePictureBookException(e);
        }
    }

    /** POST /{bookObjectId}/locations/proposed/{proposalObjectId}/reject - Body: { reason? }. 404 not in this book; 409 unless PROPOSED. */
    @RolesAllowed({"admin", "user"})
    @POST
    @Path("/{bookObjectId:[0-9A-Za-z\\-]+}/locations/proposed/{proposalObjectId:[0-9A-Za-z\\-]+}/reject")
    @Produces(MediaType.APPLICATION_JSON)
    @Consumes(MediaType.APPLICATION_JSON)
    public Response rejectLocationProposal(@PathParam("bookObjectId") String bookObjectId,
            @PathParam("proposalObjectId") String proposalObjectId, String json, @Context HttpServletRequest request) {
        BaseRecord user = ServiceUtil.getPrincipalUser(request);
        Map<String, Object> body = bodyMap(json);
        if (body == null) return malformedBody();
        try {
            return Response.status(200)
                .entity(JSONUtil.exportObject(PbServiceFacade.rejectLocationProposal(user, bookObjectId, proposalObjectId,
                    bodyString(body, "reason"))))
                .build();
        } catch (PictureBookException e) {
            return handlePictureBookException(e);
        }
    }

    /**
     * POST /{bookObjectId}/locations/merge
     * Body: { duplicateObjectId, survivorObjectId }. Scenes, variants and graph bindings of the duplicate are
     * re-pointed at the survivor, aliases folded, the duplicate deleted. 400 same record or missing ids; 404
     * either outside the book's world; 409 while either is locked.
     */
    @RolesAllowed({"admin", "user"})
    @POST
    @Path("/{bookObjectId:[0-9A-Za-z\\-]+}/locations/merge")
    @Produces(MediaType.APPLICATION_JSON)
    @Consumes(MediaType.APPLICATION_JSON)
    public Response mergeLocations(@PathParam("bookObjectId") String bookObjectId, String json,
            @Context HttpServletRequest request) {
        BaseRecord user = ServiceUtil.getPrincipalUser(request);
        Map<String, Object> body = bodyMap(json);
        if (body == null) return malformedBody();
        String dup = bodyString(body, "duplicateObjectId");
        String sur = bodyString(body, "survivorObjectId");
        if (dup == null || dup.isBlank() || sur == null || sur.isBlank()) {
            return errorResponse(400, "duplicateObjectId and survivorObjectId are required");
        }
        try {
            return Response.status(200)
                .entity(JSONUtil.exportObject(PbServiceFacade.mergeLocations(user, bookObjectId, dup, sur)))
                .build();
        } catch (PictureBookException e) {
            return handlePictureBookException(e);
        }
    }

    /**
     * PUT /{bookObjectId}/scene/{sceneObjectId}/location
     * Body: { locationObjectId?, variantObjectId? }. Points a scene or ChapBook page at a library location /
     * variant, or clears both pointers when both are absent, and marks the scene's node STALE - the one
     * pointing path with a staleness event (design §24 P3-6, §26). Ids must be strings when present. 403
     * unless the caller may update the book; 404 scene outside the book, location outside the book's world
     * (D4), variant under a different location than the one named. A pinned node is re-pointed and echoed
     * as pinned:true, not a 409. The body is read as a map, not through olio.pictureBookRequest, which does
     * not declare these keys. Facade-only.
     */
    @RolesAllowed({"admin", "user"})
    @PUT
    @Path("/{bookObjectId:[0-9A-Za-z\\-]+}/scene/{sceneObjectId:[0-9A-Za-z\\-]+}/location")
    @Produces(MediaType.APPLICATION_JSON)
    @Consumes(MediaType.APPLICATION_JSON)
    public Response setSceneLocation(@PathParam("bookObjectId") String bookObjectId,
            @PathParam("sceneObjectId") String sceneObjectId, String json, @Context HttpServletRequest request) {
        BaseRecord user = ServiceUtil.getPrincipalUser(request);
        Map<String, Object> body = bodyMap(json);
        if (body == null) return malformedBody();
        Object locVal = body.get("locationObjectId");
        Object varVal = body.get("variantObjectId");
        if ((locVal != null && !(locVal instanceof String)) || (varVal != null && !(varVal instanceof String))) {
            return errorResponse(400, "locationObjectId and variantObjectId must be strings when present");
        }
        try {
            return Response.status(200)
                .entity(JSONUtil.exportObject(PbServiceFacade.setSceneLocation(user, bookObjectId, sceneObjectId,
                    (String) locVal, (String) varVal)))
                .build();
        } catch (PictureBookException e) {
            return handlePictureBookException(e);
        }
    }

    /**
     * POST /{bookObjectId}/scene
     * Body (optional): { afterSceneObjectId?, title? }. Adds a blank, user-authored scene to an existing
     * PictureBook, seated after {@code afterSceneObjectId} (appended when absent), and reindexes the book.
     * 201 with {sceneObjectId, sceneIndex, name, title, created}. 403 unless the caller may update the book;
     * 404 book / after-scene outside the book; 409 on a ChapBook; 400 bad body. Facade-only
     * ({@link PbServiceFacade#addScene}).
     */
    @RolesAllowed({"admin", "user"})
    @POST
    @Path("/{bookObjectId:[0-9A-Za-z\\-]+}/scene")
    @Produces(MediaType.APPLICATION_JSON)
    @Consumes(MediaType.APPLICATION_JSON)
    public Response addScene(@PathParam("bookObjectId") String bookObjectId, String json, @Context HttpServletRequest request) {
        BaseRecord user = ServiceUtil.getPrincipalUser(request);
        Map<String, Object> body = bodyMap(json);
        if (body == null) return malformedBody();
        Object after = body.get("afterSceneObjectId");
        Object title = body.get("title");
        if ((after != null && !(after instanceof String)) || (title != null && !(title instanceof String))) {
            return errorResponse(400, "afterSceneObjectId and title must be strings when present");
        }
        try {
            return Response.status(201)
                .entity(JSONUtil.exportObject(PbServiceFacade.addScene(user, bookObjectId, (String) after, (String) title)))
                .build();
        } catch (PictureBookException e) {
            return handlePictureBookException(e);
        }
    }

    /**
     * PUT /{bookObjectId}/scene/{sceneObjectId}/characters
     * Body: { characterObjectIds: [ ... ] } - the scene's whole cast (an empty list clears it). Updates the
     * scene roster and, when the scene has a composition, its actor rows, and marks the scene's node STALE.
     * 200 with {sceneObjectId, characters, added, removed, actorsAdded, actorsRemoved, compositionUpdated,
     * nodeStale}. 403 unless the caller may update the book; 404 book / scene / a character not of this book;
     * 400 bad body. Facade-only ({@link PbServiceFacade#setSceneCharacters}).
     */
    @RolesAllowed({"admin", "user"})
    @PUT
    @Path("/{bookObjectId:[0-9A-Za-z\\-]+}/scene/{sceneObjectId:[0-9A-Za-z\\-]+}/characters")
    @Produces(MediaType.APPLICATION_JSON)
    @Consumes(MediaType.APPLICATION_JSON)
    public Response setSceneCharacters(@PathParam("bookObjectId") String bookObjectId,
            @PathParam("sceneObjectId") String sceneObjectId, String json, @Context HttpServletRequest request) {
        BaseRecord user = ServiceUtil.getPrincipalUser(request);
        Map<String, Object> body = bodyMap(json);
        if (body == null) return malformedBody();
        Object ids = body.get("characterObjectIds");
        if (!(ids instanceof List)) {
            return errorResponse(400, "characterObjectIds must be an array of strings");
        }
        List<String> oids = new ArrayList<>();
        for (Object o : (List<?>) ids) {
            if (!(o instanceof String)) return errorResponse(400, "characterObjectIds must be an array of strings");
            oids.add((String) o);
        }
        try {
            return Response.status(200)
                .entity(JSONUtil.exportObject(PbServiceFacade.setSceneCharacters(user, bookObjectId, sceneObjectId, oids)))
                .build();
        } catch (PictureBookException e) {
            return handlePictureBookException(e);
        }
    }

    // ----- Health check + self-heal (transport only; PbHealthUtil owns every check and repair) -----

    /** The optional {@code codes} string array from a heal/purge body, or null when absent (= all codes). */
    private static List<String> getCodes(BaseRecord params) {
        if (params == null) return null;
        Object codesObj = params.get("codes");
        if (!(codesObj instanceof List)) return null;
        List<String> codes = new ArrayList<>();
        for (Object o : (List<?>) codesObj) {
            if (o instanceof String && !((String) o).trim().isEmpty()) codes.add(((String) o).trim());
        }
        return codes.isEmpty() ? null : codes;
    }

    private static boolean getFlag(BaseRecord params, String key) {
        if (params == null) return false;
        Object v = params.get(key);
        return (v instanceof Boolean) && ((Boolean) v).booleanValue();
    }

    /**
     * GET /health
     * Read-only report over every book the caller created in the organization plus the org-level checks
     * (dangling extraction checkpoints, PictureBook/ChapBook prompt templates, orphan counts). Creates
     * nothing and never acts as the org admin.
     */
    @RolesAllowed({"admin", "user"})
    @GET
    @Path("/health")
    @Produces(MediaType.APPLICATION_JSON)
    public Response orgHealth(@Context HttpServletRequest request) {
        BaseRecord user = ServiceUtil.getPrincipalUser(request);
        try {
            return Response.status(200)
                .entity(JSONUtil.exportObject(PbServiceFacade.orgHealth(user))).build();
        } catch (PictureBookException e) {
            return handlePictureBookException(e);
        }
    }

    /**
     * POST /health/heal
     * Repair the org view. Body: { codes?: ["STALE_GRAPH", ...], overwriteTemplates?: false }. Absent
     * codes = every healable finding; drifted prompt templates are only overwritten when
     * overwriteTemplates is true. Books the caller may not update are reported as skipped, not failed.
     */
    @RolesAllowed({"admin", "user"})
    @POST
    @Path("/health/heal")
    @Produces(MediaType.APPLICATION_JSON)
    @Consumes(MediaType.APPLICATION_JSON)
    public Response healOrg(String json, @Context HttpServletRequest request, @Context ServletContext context) {
        BaseRecord user = ServiceUtil.getPrincipalUser(request);
        BaseRecord params = parseParams(json);
        List<String> codes = getCodes(params);
        Set<String> codeSet = (codes != null) ? new LinkedHashSet<>(codes) : null;
        try {
            return Response.status(200).entity(JSONUtil.exportObject(PbServiceFacade.healOrg(user,
                context.getInitParameter("datagen.path"), codeSet, getFlag(params, "overwriteTemplates")))).build();
        } catch (PictureBookException e) {
            return handlePictureBookException(e);
        }
    }

    /**
     * GET /{bookObjectId}/health
     * Read-only findings for one olio.pb.book (404 when the caller cannot read it).
     */
    @RolesAllowed({"admin", "user"})
    @GET
    @Path("/{bookObjectId:[0-9A-Za-z\\-]+}/health")
    @Produces(MediaType.APPLICATION_JSON)
    public Response bookHealth(@PathParam("bookObjectId") String bookObjectId,
            @Context HttpServletRequest request) {
        BaseRecord user = ServiceUtil.getPrincipalUser(request);
        try {
            return Response.status(200)
                .entity(JSONUtil.exportObject(PbServiceFacade.bookHealth(user, bookObjectId))).build();
        } catch (PictureBookException e) {
            return handlePictureBookException(e);
        }
    }

    /**
     * POST /{bookObjectId}/health/heal
     * Repair one book (404 when not readable, 403 when the caller may not update it). Same body as
     * POST /health/heal, except that {@code overwriteTemplates} has no meaning at book scope (prompt
     * templates are organization-level) and is ignored if sent.
     */
    @RolesAllowed({"admin", "user"})
    @POST
    @Path("/{bookObjectId:[0-9A-Za-z\\-]+}/health/heal")
    @Produces(MediaType.APPLICATION_JSON)
    @Consumes(MediaType.APPLICATION_JSON)
    public Response healBook(@PathParam("bookObjectId") String bookObjectId, String json,
            @Context HttpServletRequest request, @Context ServletContext context) {
        BaseRecord user = ServiceUtil.getPrincipalUser(request);
        BaseRecord params = parseParams(json);
        List<String> codes = getCodes(params);
        Set<String> codeSet = (codes != null) ? new LinkedHashSet<>(codes) : null;
        try {
            return Response.status(200).entity(JSONUtil.exportObject(PbServiceFacade.healBook(user,
                context.getInitParameter("datagen.path"), bookObjectId, codeSet))).build();
        } catch (PictureBookException e) {
            return handlePictureBookException(e);
        }
    }

    // ----- Orphan cleanup (transport only; PbOrphanUtil owns scope, scan and purge) -----

    /**
     * GET /orphans
     * Dry run: the caller's own stray PictureBook records (books they created, their ~/Data/PictureBooks
     * folders and checkpoints, and the worlds/groups/roles carrying one of those slugs), grouped by category.
     */
    @RolesAllowed({"admin", "user"})
    @GET
    @Path("/orphans")
    @Produces(MediaType.APPLICATION_JSON)
    public Response scanOrphans(@Context HttpServletRequest request) {
        BaseRecord user = ServiceUtil.getPrincipalUser(request);
        try {
            return Response.status(200)
                .entity(JSONUtil.exportObject(PbServiceFacade.scanOrphans(user, false))).build();
        } catch (PictureBookException e) {
            return handlePictureBookException(e);
        }
    }

    /**
     * POST /orphans/purge
     * Remove the caller's own orphans. Body: { codes?: ["ORPHAN_WORLD", ...] } — absent codes = every
     * category. The purge re-scans first so the dry run and the apply act on the same item set.
     */
    @RolesAllowed({"admin", "user"})
    @POST
    @Path("/orphans/purge")
    @Produces(MediaType.APPLICATION_JSON)
    @Consumes(MediaType.APPLICATION_JSON)
    public Response purgeOrphans(String json, @Context HttpServletRequest request) {
        BaseRecord user = ServiceUtil.getPrincipalUser(request);
        try {
            return Response.status(200)
                .entity(JSONUtil.exportObject(PbServiceFacade.purgeOrphans(user, false, getCodes(parseParams(json)))))
                .build();
        } catch (PictureBookException e) {
            return handlePictureBookException(e);
        }
    }

    /**
     * GET /orphans/org
     * Dry run over the whole organization. Admin-only at the transport layer; PbOrphanUtil additionally
     * re-checks AccountAdministrators membership and 403s otherwise.
     */
    @RolesAllowed({"admin"})
    @GET
    @Path("/orphans/org")
    @Produces(MediaType.APPLICATION_JSON)
    public Response scanOrgOrphans(@Context HttpServletRequest request) {
        BaseRecord user = ServiceUtil.getPrincipalUser(request);
        try {
            return Response.status(200)
                .entity(JSONUtil.exportObject(PbServiceFacade.scanOrphans(user, true))).build();
        } catch (PictureBookException e) {
            return handlePictureBookException(e);
        }
    }

    /**
     * POST /orphans/org/purge
     * Remove orphans across the whole organization. Same gating as GET /orphans/org; same body as
     * POST /orphans/purge.
     */
    @RolesAllowed({"admin"})
    @POST
    @Path("/orphans/org/purge")
    @Produces(MediaType.APPLICATION_JSON)
    @Consumes(MediaType.APPLICATION_JSON)
    public Response purgeOrgOrphans(String json, @Context HttpServletRequest request) {
        BaseRecord user = ServiceUtil.getPrincipalUser(request);
        try {
            return Response.status(200)
                .entity(JSONUtil.exportObject(PbServiceFacade.purgeOrphans(user, true, getCodes(parseParams(json)))))
                .build();
        } catch (PictureBookException e) {
            return handlePictureBookException(e);
        }
    }

    // ----- Retention (transport only; PbRetentionUtil owns policy, scan and apply) -----

    /**
     * GET /{bookObjectId}/retention?keepAttempts=3&deleteBytesAfterDays=30
     * Dry run of the retention policy over one book: every artifact with the action the policy would take.
     * Nothing is written. Both parameters are optional (selector defaults) and 400 when out of range or
     * not integers.
     */
    @RolesAllowed({"admin", "user"})
    @GET
    @Path("/{bookObjectId:[0-9A-Za-z\\-]+}/retention")
    @Produces(MediaType.APPLICATION_JSON)
    public Response scanRetention(@PathParam("bookObjectId") String bookObjectId,
            @QueryParam("keepAttempts") String keepAttempts, @QueryParam("deleteBytesAfterDays") String deleteBytesAfterDays,
            @Context HttpServletRequest request) {
        BaseRecord user = ServiceUtil.getPrincipalUser(request);
        try {
            return Response.status(200).entity(JSONUtil.exportObject(PbServiceFacade.scanRetention(user, bookObjectId,
                parseIntParam("keepAttempts", keepAttempts), parseIntParam("deleteBytesAfterDays", deleteBytesAfterDays)))).build();
        } catch (PictureBookException e) {
            return handlePictureBookException(e);
        }
    }

    /**
     * POST /{bookObjectId}/retention/apply
     * Apply the policy over one book as the caller (403 when the caller may not update the book). Body:
     * { keepAttempts?: 3, deleteBytesAfterDays?: 30 }. The apply re-scans first so a dry run and an apply
     * act on the same item set; per-artifact denials and 409 refusals are reported on the item.
     */
    @RolesAllowed({"admin", "user"})
    @POST
    @Path("/{bookObjectId:[0-9A-Za-z\\-]+}/retention/apply")
    @Produces(MediaType.APPLICATION_JSON)
    @Consumes(MediaType.APPLICATION_JSON)
    public Response applyRetention(@PathParam("bookObjectId") String bookObjectId, String json,
            @Context HttpServletRequest request) {
        BaseRecord user = ServiceUtil.getPrincipalUser(request);
        try {
            BaseRecord params = parseRetentionBody(json);
            return Response.status(200).entity(JSONUtil.exportObject(PbServiceFacade.applyRetention(user, bookObjectId,
                optionalInt(params, "keepAttempts"), optionalInt(params, "deleteBytesAfterDays")))).build();
        } catch (PictureBookException e) {
            return handlePictureBookException(e);
        }
    }

    /**
     * GET /retention/org?keepAttempts=3&deleteBytesAfterDays=30
     * Dry run over every book in the organization. Admin-only at the transport layer; PbRetentionUtil
     * additionally re-checks AccountAdministrators membership and 403s otherwise.
     */
    @RolesAllowed({"admin"})
    @GET
    @Path("/retention/org")
    @Produces(MediaType.APPLICATION_JSON)
    public Response scanOrgRetention(@QueryParam("keepAttempts") String keepAttempts,
            @QueryParam("deleteBytesAfterDays") String deleteBytesAfterDays, @Context HttpServletRequest request) {
        BaseRecord user = ServiceUtil.getPrincipalUser(request);
        try {
            return Response.status(200).entity(JSONUtil.exportObject(PbServiceFacade.scanRetentionOrg(user,
                parseIntParam("keepAttempts", keepAttempts), parseIntParam("deleteBytesAfterDays", deleteBytesAfterDays)))).build();
        } catch (PictureBookException e) {
            return handlePictureBookException(e);
        }
    }

    /**
     * POST /retention/org/apply
     * Apply over every book in the organization. Same gating as GET /retention/org; same body as
     * POST /{bookObjectId}/retention/apply.
     */
    @RolesAllowed({"admin"})
    @POST
    @Path("/retention/org/apply")
    @Produces(MediaType.APPLICATION_JSON)
    @Consumes(MediaType.APPLICATION_JSON)
    public Response applyOrgRetention(String json, @Context HttpServletRequest request) {
        BaseRecord user = ServiceUtil.getPrincipalUser(request);
        try {
            BaseRecord params = parseRetentionBody(json);
            return Response.status(200).entity(JSONUtil.exportObject(PbServiceFacade.applyRetentionOrg(user,
                optionalInt(params, "keepAttempts"), optionalInt(params, "deleteBytesAfterDays")))).build();
        } catch (PictureBookException e) {
            return handlePictureBookException(e);
        }
    }

    /**
     * The retention apply body. Absent, blank or a bare {@code {}} (what Ux752 sends when both knobs are left
     * blank) means "defaults" and returns null; anything else that parseParams cannot read is a 400 rather than
     * a silent fall-through to the defaults - an apply deletes bytes, so a mistyped body must not run with K/D
     * the caller did not ask for.
     */
    private BaseRecord parseRetentionBody(String json) {
        if (json == null || json.trim().isEmpty()) return null;
        if (json.replaceAll("\\s", "").equals("{}")) return null;
        BaseRecord params = parseParams(json);
        if (params == null) {
            throw new PictureBookException(400, "request body must be a JSON object with optional integer keepAttempts / deleteBytesAfterDays");
        }
        return params;
    }

    /** An optional integer query parameter; a present non-integer is a 400 rather than Jersey's default 404. */
    private static Integer parseIntParam(String name, String value) {
        if (value == null || value.trim().isEmpty()) return null;
        try {
            return Integer.valueOf(value.trim());
        } catch (NumberFormatException e) {
            throw new PictureBookException(400, name + " must be an integer; got '" + value + "'");
        }
    }

    /**
     * DELETE /{bookObjectId}/reset
     * Delete the whole book footprint via PbDeleteUtil.deleteBookComplete (PictureBookUtil.reset is a thin
     * wrapper keeping the {reset, reason} contract and the 404 on an already-removed book).
     */
    @RolesAllowed({"admin", "user"})
    @DELETE
    @Path("/{bookObjectId:[0-9A-Za-z\\-]+}/reset")
    @Produces(MediaType.APPLICATION_JSON)
    public Response reset(@PathParam("bookObjectId") String bookObjectId,
            @Context HttpServletRequest request) {
        BaseRecord user = ServiceUtil.getPrincipalUser(request);
        // Transport-only: PictureBookUtil.reset owns the delete logic and returns a concrete reason on a
        // partial/persistence failure (Issue 1). Copy that reason through unchanged — do not fabricate one.
        PictureBookUtil.DeleteResult rr;
        try {
            rr = PictureBookUtil.reset(user, bookObjectId);
        } catch (PictureBookException e) {
            return handlePictureBookException(e);
        }
        try {
            BaseRecord resetResult = PictureBookUtil.buildResult();
            resetResult.set("reset", rr.deleted);
            if (!rr.deleted && rr.reason != null) {
                resetResult.set("reason", rr.reason);
            }
            return Response.status(200).entity(toJson(resetResult)).build();
        } catch (Exception ex) {
            return Response.status(200).entity("{\"reset\":" + rr.deleted
                + (!rr.deleted && rr.reason != null ? ",\"reason\":" + escapeJson(rr.reason) : "")
                + "}").build();
        }
    }
}
