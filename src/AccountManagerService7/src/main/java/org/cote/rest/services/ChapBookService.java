package org.cote.rest.services;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.cote.accountmanager.io.IOSystem;
import org.cote.accountmanager.io.Query;
import org.cote.accountmanager.util.ByteModelUtil;
import org.cote.accountmanager.util.ServerConfigUtil;
import org.cote.accountmanager.io.QueryResult;
import org.cote.accountmanager.io.QueryUtil;
import org.cote.accountmanager.schema.ModelNames;
import org.cote.accountmanager.olio.llm.ChatUtil;
import org.cote.accountmanager.olio.picturebook.ChapBookUtil;
import org.cote.accountmanager.olio.picturebook.PictureBookException;
import org.cote.accountmanager.olio.schema.OlioModelNames;
import org.cote.accountmanager.record.BaseRecord;
import org.cote.accountmanager.record.LooseRecord;
import org.cote.accountmanager.record.RecordDeserializerConfig;
import org.cote.accountmanager.record.RecordSerializerConfig;
import org.cote.accountmanager.schema.FieldNames;
import org.cote.accountmanager.util.JSONUtil;
import org.cote.accountmanager.thread.AsyncJob;
import org.cote.accountmanager.thread.AsyncJobLimitException;
import org.cote.accountmanager.thread.AsyncJobRegistry;
import org.cote.service.util.ServiceUtil;

import jakarta.annotation.security.DeclareRoles;
import jakarta.annotation.security.RolesAllowed;
import jakarta.servlet.ServletContext;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.DefaultValue;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

/**
 * ChapBookService — thin REST transport for the ChapBook (poetry picture book) subsystem.
 * Auto-registered via RestServiceConfig packages("org.cote.rest.services").
 * <p>
 * Business logic lives in Objects7's {@link ChapBookUtil}. This class only parses the
 * incoming request JSON, calls ChapBookUtil with the authenticated user, and builds the HTTP
 * Response — following the architecture.md "no business logic in Service7" rule.
 * <p>
 * Endpoints under /olio/chap-book:
 *   POST /analyze/{poemObjectId}     — trigger LLM theme/mood/keywords analysis on one poem
 *   POST /create                     — create a ChapBook from selected poems
 *   GET  /poems                      — list olio.cb.poem records
 *   POST /poems                      — bulk-import poems from data.note / data.data sources
 *   POST /poem                       — create a single olio.cb.poem record
 *   GET  /sets                       — list olio.cb.set records
 *   POST /set                        — create a poem set
 *   GET  /{bookObjectId}/settings    — read the book-level olio.sd.config (V3 P0-10c)
 *   PUT  /{bookObjectId}/settings    — persist the book-level olio.sd.config from a sparse record
 */
@DeclareRoles({"admin", "user"})
@Path("/olio/chap-book")
public class ChapBookService {

    private static final Logger logger = LogManager.getLogger(ChapBookService.class);

    private static final String CB_REQUEST_SCHEMA = "olio.pictureBookRequest";

    private static final ObjectMapper SCHEMA_MAPPER = new ObjectMapper();

    /**
     * Inject the request schema when the TOP-LEVEL object has none. Decided on the parsed root, not by
     * substring: a nested record such as {@code sdConfig: {schema: "olio.sd.config", ...}} (what the
     * Ux752 render dialog and the /settings panel send) must not count as the request's own schema, or
     * the deserializer rejects the body as "Invalid model name" and the caller sees an empty request.
     */
    private String ensureSchema(String json) {
        if (json == null) return null;
        OlioModelNames.use();
        String trimmed = json.trim();
        if (!trimmed.startsWith("{")) return json;
        try {
            JsonNode root = SCHEMA_MAPPER.readTree(trimmed);
            if (!root.isObject() || root.hasNonNull("schema")) return json;
            ((ObjectNode) root).put("schema", CB_REQUEST_SCHEMA);
            return root.toString();
        } catch (Exception e) {
            org.cote.accountmanager.exceptions.ServiceDisabledException.rethrowIfDisabled(e);
            logger.warn("ensureSchema: body is not parseable JSON: " + e.getMessage());
            return json;
        }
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

    /**
     * {@link #parseParams} for a body whose named keys the CALLER reads raw (Jackson) because
     * {@code olio.pictureBookRequest} does not declare them — {@code sources}/{@code bookObjectId} on
     * POST /poems, {@code sdPrompt} on POST /scene/{id}/generate. The schema pass would otherwise log an
     * ERROR-level {@code RecordDeserializer - Invalid field: olio.pictureBookRequest.<key>} for every such
     * request (what Stephen saw in UAT, 2026-11-04) and drop the key anyway. Removing those keys from the
     * copy handed to the deserializer is deliberate and PER SITE: it is not a blanket "ignore unknown
     * keys", which would hide real KI-24 defects. The caller still reads them from the original json.
     */
    private BaseRecord parseParamsExcept(String json, String... rawKeys) {
        if (json == null || json.trim().isEmpty()) return null;
        String trimmed = json.trim();
        if (!trimmed.startsWith("{")) return parseParams(json);
        try {
            JsonNode root = SCHEMA_MAPPER.readTree(trimmed);
            if (!root.isObject()) return parseParams(json);
            ObjectNode obj = (ObjectNode) root;
            for (String k : rawKeys) obj.remove(k);
            return parseParams(obj.toString());
        } catch (Exception e) {
            org.cote.accountmanager.exceptions.ServiceDisabledException.rethrowIfDisabled(e);
            return parseParams(json);
        }
    }

    private Response errorResponse(int status, String message) {
        return Response.status(status).entity("{\"error\":" + escapeJson(message) + "}").build();
    }

    /** The bulk-render summary body: the per-page counts plus the job/run identifiers. */
    private static String summaryJson(ChapBookUtil.ChapBookRenderSummary s) {
        return "{\"rendered\":" + s.rendered
            + ",\"skipped\":" + s.skipped
            + ",\"llmUnavailable\":" + s.llmUnavailable
            + ",\"failed\":" + s.failed
            + ",\"pending\":" + s.pending
            + ",\"jobId\":" + escapeJson(s.jobId)
            + ",\"runObjectId\":" + escapeJson(s.runObjectId)
            + ",\"plannedNodeCount\":" + s.plannedNodeCount + "}";
    }

    /** Serialize a Java String as a JSON string literal so an exception message with quotes, backslashes
     *  or control characters (tabs in stack-trace text) cannot break the hand-built error body. */
    private static String escapeJson(String s) {
        if (s == null) return "null";
        try {
            return SCHEMA_MAPPER.writeValueAsString(s);
        } catch (JsonProcessingException e) {
            return "\"" + s.replaceAll("[\\\\\"\\p{Cntrl}]", "?") + "\"";
        }
    }

    // ─────────────────────────────── Poem analysis ───────────────────────────────

    /**
     * POST /analyze/{poemObjectId}
     * Trigger LLM theme/mood/keywords analysis on one {@code olio.cb.poem} record.
     * Body: { chatConfig: "configName" }
     */
    @RolesAllowed({"admin", "user"})
    @POST
    @Path("/analyze/{poemObjectId:[0-9A-Za-z\\-]+}")
    @Produces(MediaType.APPLICATION_JSON)
    @Consumes(MediaType.APPLICATION_JSON)
    public Response analyzePoemTheme(@PathParam("poemObjectId") String poemObjectId,
            String json, @Context HttpServletRequest request) {
        BaseRecord user = ServiceUtil.getPrincipalUser(request);
        if (user == null) return errorResponse(401, "Unauthorized");

        String chatConfigName = null;
        BaseRecord params = parseParams(json);
        if (params != null) {
            chatConfigName = params.get("chatConfig");
        }

        long orgId = ((Number) user.get(FieldNames.FIELD_ORGANIZATION_ID)).longValue();
        Query q = QueryUtil.createQuery(OlioModelNames.MODEL_CB_POEM, FieldNames.FIELD_OBJECT_ID, poemObjectId);
        q.field(FieldNames.FIELD_ORGANIZATION_ID, orgId);
        // olio.cb.poem's query defaults do NOT include "text", so an unprojected find returns
        // the poem with a null text field — analyzePoemTheme would then silently skip the LLM
        // call ("poem has no text content") while the endpoint still reported success. Project
        // text (plus the identity/group fields the downstream PATCH needs) explicitly.
        q.setRequest(new String[] {
            FieldNames.FIELD_ID, FieldNames.FIELD_OBJECT_ID, FieldNames.FIELD_NAME,
            FieldNames.FIELD_GROUP_ID, FieldNames.FIELD_ORGANIZATION_ID, "text"
        });
        q.setCache(false);
        BaseRecord poem = IOSystem.getActiveContext().getAccessPoint().find(user, q);
        if (poem == null) {
            return errorResponse(404, "Poem not found: " + poemObjectId);
        }

        BaseRecord chatConfig = null;
        if (chatConfigName != null && !chatConfigName.isBlank()) {
            chatConfig = ChatUtil.resolveConfig(user, OlioModelNames.MODEL_CHAT_CONFIG, chatConfigName, null);
        }
        if (chatConfig == null) {
            chatConfig = ChapBookUtil.resolveDefaultChatConfig(user);
        }
        if (chatConfig == null) {
            return errorResponse(503, "No chatConfig is configured for this organization");
        }

        try {
            ChapBookUtil.analyzePoemTheme(user, poem, chatConfig);
            return Response.status(200).entity("{\"success\":true}").build();
        } catch (Exception e) {
            org.cote.accountmanager.exceptions.ServiceDisabledException.rethrowIfDisabled(e);
            logger.error("analyzePoemTheme failed for " + poemObjectId + ": " + e.getMessage(), e);
            return errorResponse(500, "Analysis failed: " + e.getMessage());
        }
    }

    // ─────────────────────────────── ChapBook creation ───────────────────────────────

    /**
     * POST /create
     * Create a ChapBook (olio.pb.book with bookType=CHAPBOOK) from selected poems.
     * Body: { slug, title, poemObjectIds: [...], maxLinesPerPage, chatConfig }
     */
    @RolesAllowed({"admin", "user"})
    @POST
    @Path("/create")
    @Produces(MediaType.APPLICATION_JSON)
    @Consumes(MediaType.APPLICATION_JSON)
    public Response createChapBook(String json,
            @QueryParam("async") @DefaultValue("false") boolean async,
            @Context HttpServletRequest request,
            @Context ServletContext context) {
        BaseRecord user = ServiceUtil.getPrincipalUser(request);
        if (user == null) return errorResponse(401, "Unauthorized");

        BaseRecord params = parseParams(json);
        if (params == null) return errorResponse(400, "Request body is required");

        String slug = params.get("slug");
        String title = params.get("title");
        if (slug == null || slug.isBlank()) return errorResponse(400, "slug is required");
        if (title == null || title.isBlank()) return errorResponse(400, "title is required");

        List<String> poemObjectIds = new ArrayList<>();
        Object poList = params.get("poemObjectIds");
        if (poList instanceof List) {
            for (Object item : (List<?>) poList) {
                if (item instanceof String) poemObjectIds.add((String) item);
                else if (item instanceof BaseRecord) poemObjectIds.add(((BaseRecord) item).get(FieldNames.FIELD_OBJECT_ID));
            }
        }
        if (poemObjectIds.isEmpty()) return errorResponse(400, "poemObjectIds must contain at least one poem objectId");

        int maxLinesPerPage = 8;
        Object mlp = params.get("maxLinesPerPage");
        if (mlp instanceof Number) maxLinesPerPage = ((Number) mlp).intValue();

        String chatConfigName = params.get("chatConfig");
        BaseRecord chatConfig = null;
        if (chatConfigName != null && !chatConfigName.isBlank()) {
            chatConfig = ChatUtil.resolveConfig(user, OlioModelNames.MODEL_CHAT_CONFIG, chatConfigName, null);
        }
        // The Ux create wizard does not send a chatConfig, so fall back to the org default (mirrors the
        // analyzePoem endpoint precedent). Without a chatConfig, createChapBookScene stores only the
        // stanza-excerpt fallback landscape prompt — the reported regression. Do NOT hard-fail creation
        // when none exists; log a warning and proceed (scenes then keep the stanza-excerpt fallback).
        if (chatConfig == null) {
            chatConfig = ChapBookUtil.resolveDefaultChatConfig(user);
            if (chatConfig == null) {
                logger.warn("createChapBook: no chatConfig supplied and no org default found — scenes will store stanza-excerpt fallback prompts for slug={}", slug);
            }
        }

        // KI-30: same datagen.path init param used by GameService and PictureBookService
        String dataPath = context.getInitParameter("datagen.path");

        // Admission after chatConfig resolution: >=1 readable poem (404) -> llm switch (503); before submit/sync.
        try {
            ChapBookUtil.checkCreateAdmission(user, poemObjectIds, chatConfig);
        } catch (PictureBookException e) {
            return errorResponse(e.getStatus(), e.getMessage());
        }

        // Async mode: hand the work to the shared background job executor and return 202 at once.
        // This is a long LLM-bound bulk operation — one landscape-prompt call per stanza chunk — so
        // a chapbook of any size can outlive a proxy read timeout. It had no progress reporting and
        // no cancel at all before. Opt-in via an explicit query param, exactly as
        // PictureBookService's extract-scenes-only does, so the synchronous shape existing callers
        // and specs depend on is untouched. A query param rather than a body field because
        // RecordFactory.getSchema reads the PERSISTED ModelSchema first, so adding a field to a
        // model JSON has no runtime effect on an already-provisioned deployment.
        if (async) {
            final String fDataPath = dataPath;
            final String fSlug = slug;
            final String fTitle = title;
            final List<String> fPoems = poemObjectIds;
            final int fMaxLines = maxLinesPerPage;
            final BaseRecord fChatConfig = chatConfig;
            AsyncJob job;
            try {
                job = AsyncJobRegistry.submit(user, "cb.create", slug, j -> {
                    BaseRecord book = ChapBookUtil.createChapBook(user, fDataPath, fSlug, fTitle,
                            fPoems, fMaxLines, fChatConfig, j.getProgress());
                    return book == null ? "{}" : book.toFullString();
                });
            } catch (AsyncJobLimitException e) {
                return errorResponse(429, e.getMessage());
            }
            if (job != null) {
                return Response.status(202).entity("{\"jobId\":\"" + job.getJobId()
                        + "\",\"status\":\"" + job.getStatus().name().toLowerCase() + "\"}").build();
            }
            // Could not register a job (no usable principal). Run synchronously rather than
            // silently dropping the request.
            logger.warn("Async ChapBook creation requested but the job could not be submitted — running synchronously");
        }

        try {
            BaseRecord book = ChapBookUtil.createChapBook(user, dataPath, slug, title, poemObjectIds, maxLinesPerPage, chatConfig);
            return Response.status(200).entity(book.toFullString()).build();
        } catch (PictureBookException e) {
            return errorResponse(e.getStatus(), e.getMessage());
        } catch (Exception e) {
            org.cote.accountmanager.exceptions.ServiceDisabledException.rethrowIfDisabled(e);
            logger.error("createChapBook failed: " + e.getMessage(), e);
            return errorResponse(500, "ChapBook creation failed: " + e.getMessage());
        }
    }

    // ─────────────────────────────── ChapBook rendering ───────────────────────────────

    /**
     * POST /render/{bookObjectId}
     * Generate SD images for all scenes of a CHAPBOOK book.
     * {@code sdApiType} and {@code sdServer} are read per-request from Servlet init-params —
     * never cached on the service class per architecture.md "Per-org config must never be
     * written to process-global state".
     */
    @RolesAllowed({"admin", "user"})
    @POST
    @Path("/render/{bookObjectId:[0-9A-Za-z\\-]+}")
    @Produces(MediaType.APPLICATION_JSON)
    @Consumes(MediaType.APPLICATION_JSON)
    public Response renderChapBook(@PathParam("bookObjectId") String bookObjectId,
            @QueryParam("async") @DefaultValue("false") boolean async,
            String json, @Context HttpServletRequest request,
            @Context ServletContext context) {
        BaseRecord user = ServiceUtil.getPrincipalUser(request);
        if (user == null) return errorResponse(401, "Unauthorized");

        String sdApiType = context.getInitParameter("sd.server.apiType");
        String sdServer  = ServerConfigUtil.getServerUrl(ServerConfigUtil.SERVER_SD, context.getInitParameter("sd.server"));
        if (sdApiType == null || sdServer == null) {
            return errorResponse(500, "SD server not configured (sd.server.apiType / sd.server init-params)");
        }

        BaseRecord chatConfig = null;
        BaseRecord sdConfig = null;
        BaseRecord params = parseParams(json);
        if (params != null) {
            String chatConfigName = params.get("chatConfig");
            if (chatConfigName != null && !chatConfigName.isBlank()) {
                chatConfig = ChatUtil.resolveConfig(user, OlioModelNames.MODEL_CHAT_CONFIG, chatConfigName, null);
                if (chatConfig == null) {
                    logger.warn("renderChapBook: chatConfig '{}' not found — will try org default", chatConfigName);
                }
            }
            Object sdc = params.get("sdConfig");
            if (sdc instanceof BaseRecord) sdConfig = (BaseRecord) sdc;
        }
        // Fall back to the org default chatConfig so the render can regenerate a real landscape prompt
        // (mirrors the analyzePoem endpoint precedent). If none exists, proceed — renderResolvedScene
        // then uses the scene's stored sdPrompt.
        if (chatConfig == null) {
            chatConfig = ChapBookUtil.resolveDefaultChatConfig(user);
            if (chatConfig == null) {
                logger.warn("renderChapBook: no chatConfig supplied and no org default found — landscape prompts will use stored sdPrompt");
            }
        }

        // If the endpoint could not resolve ANY chatConfig, the render still proceeds (degraded, on each
        // scene's stored sdPrompt) — never a 503. The "landscape LLM unavailable" determination now lives
        // entirely in Objects7 (ChapBookUtil.renderResolvedScene folds chatConfig == null into its
        // per-scene llmUnavailable signal, aggregated in summary.llmUnavailable), so this transport layer
        // is a pure pass-through — no signal is computed here (architecture.md — no business logic in
        // Service7).
        // Async mode — same rationale as /create: one SD generation per scene (often preceded by an
        // LLM landscape call) runs for many minutes on a real book. The per-scene route below is
        // still the preferred client-driven path; this makes the BULK route survivable too, with
        // progress and a cancel it never had.
        if (async) {
            // V3 §24 (P1-9): the bulk render IS a registry job already (pb.renderAll), so it is submitted
            // directly and its own job id returned - never wrapped in a cb.render job that would sit
            // awaiting another registry job. A null jobId means there was nothing to render (200).
            try {
                ChapBookUtil.ChapBookRenderSummary sub = ChapBookUtil.submitChapBookRender(
                        user, bookObjectId, sdApiType, sdServer, chatConfig, sdConfig);
                return Response.status(sub.jobId != null ? 202 : 200).entity(summaryJson(sub)).build();
            } catch (AsyncJobLimitException e) {
                return errorResponse(429, e.getMessage());
            } catch (PictureBookException e) {
                return errorResponse(e.getStatus(), e.getMessage());
            } catch (Exception e) {
                org.cote.accountmanager.exceptions.ServiceDisabledException.rethrowIfDisabled(e);
                logger.error("renderChapBook (submit) failed: " + e.getMessage(), e);
                return errorResponse(500, "Render failed: " + e.getMessage());
            }
        }

        try {
            // A per-scene, client-driven render (POST /scene/{sceneObjectId}/generate) is now
            // available and preferred for multi-scene books (mirrors PB2's per-scene pattern so no
            // single HTTP request runs long); this bulk /render/{bookObjectId} remains for small
            // books / backward compatibility.
            ChapBookUtil.ChapBookRenderSummary summary = ChapBookUtil.renderChapBookSummary(user, bookObjectId, sdApiType, sdServer, chatConfig, sdConfig);
            // A summary that is still pending (the synchronous wait reached its bound) is a 202 with
            // the job identifiers, like the async branch; everything else is a 200.
            return Response.status(summary.pending ? 202 : 200).entity(summaryJson(summary)).build();
        } catch (PictureBookException e) {
            return errorResponse(e.getStatus(), e.getMessage());
        } catch (Exception e) {
            org.cote.accountmanager.exceptions.ServiceDisabledException.rethrowIfDisabled(e);
            logger.error("renderChapBook failed: " + e.getMessage(), e);
            return errorResponse(500, "Render failed: " + e.getMessage());
        }
    }

    /**
     * POST /scene/{sceneObjectId}/generate
     * Generate the SD image for ONE ChapBook scene — the per-scene, client-driven render that mirrors
     * PB2's {@code /scene/{id}/generate} pattern so no single HTTP request runs long. The client calls
     * this once per scene; the server resolves the scene's parent book, config tier and prompt inside
     * {@link ChapBookUtil#renderChapBookScene} (all business logic stays in Objects7). {@code sdApiType}
     * and {@code sdServer} are read per-request from Servlet init-params, never cached on the service
     * class per architecture.md "Per-org config must never be written to process-global state".
     * Body: { chatConfig: "configName", sdConfig: { ...overrides } }
     */
    @RolesAllowed({"admin", "user"})
    @POST
    @Path("/scene/{sceneObjectId:[0-9A-Za-z\\-]+}/generate")
    @Produces(MediaType.APPLICATION_JSON)
    @Consumes(MediaType.APPLICATION_JSON)
    public Response renderChapBookScene(@PathParam("sceneObjectId") String sceneObjectId,
            String json, @Context HttpServletRequest request,
            @Context ServletContext context) {
        BaseRecord user = ServiceUtil.getPrincipalUser(request);
        if (user == null) return errorResponse(401, "Unauthorized");

        String sdApiType = context.getInitParameter("sd.server.apiType");
        String sdServer  = ServerConfigUtil.getServerUrl(ServerConfigUtil.SERVER_SD, context.getInitParameter("sd.server"));
        if (sdApiType == null || sdServer == null) {
            return errorResponse(500, "SD server not configured (sd.server.apiType / sd.server init-params)");
        }

        BaseRecord chatConfig = null;
        BaseRecord sdConfig = null;
        BaseRecord params = parseParamsExcept(json, "sdPrompt");
        if (params != null) {
            String chatConfigName = params.get("chatConfig");
            if (chatConfigName != null && !chatConfigName.isBlank()) {
                chatConfig = ChatUtil.resolveConfig(user, OlioModelNames.MODEL_CHAT_CONFIG, chatConfigName, null);
                if (chatConfig == null) {
                    logger.warn("renderChapBookScene: chatConfig '{}' not found — will try org default", chatConfigName);
                }
            }
            Object sdc = params.get("sdConfig");
            if (sdc instanceof BaseRecord) sdConfig = (BaseRecord) sdc;
        }
        // Fall back to the org default chatConfig so the render can regenerate a real landscape prompt
        // (mirrors the analyzePoem endpoint precedent). If none exists, proceed — renderResolvedScene
        // then uses the scene's stored sdPrompt.
        if (chatConfig == null) {
            chatConfig = ChapBookUtil.resolveDefaultChatConfig(user);
            if (chatConfig == null) {
                logger.warn("renderChapBookScene: no chatConfig supplied and no org default found — landscape prompt will use stored sdPrompt");
            }
        }

        // Read the OPTIONAL human-edited landscape prompt override from the RAW JSON body. It is NOT a
        // field on olio.pictureBookRequest, so parseParams (schema-driven) would silently DROP it (KI-24);
        // use ObjectMapper directly, the same raw-parse precedent used for "sources"/"bookObjectId" on
        // /poems. Absent/null => promptOverride null => the render behaves exactly as before.
        String promptOverride = null;
        if (json != null && !json.trim().isEmpty()) {
            try {
                JsonNode pNode = new ObjectMapper().readTree(json).path("sdPrompt");
                if (!pNode.isMissingNode() && !pNode.isNull()) promptOverride = pNode.asText(null);
            } catch (Exception e) {
                org.cote.accountmanager.exceptions.ServiceDisabledException.rethrowIfDisabled(e);
                logger.warn("renderChapBookScene: could not parse sdPrompt override from body: " + e.getMessage());
            }
        }

        // If the endpoint could not resolve ANY chatConfig, the render still proceeds (degraded, on the
        // scene's stored sdPrompt) — never a 503. The "landscape LLM unavailable" determination now lives
        // entirely in Objects7 (renderResolvedScene folds chatConfig == null into result.llmUnavailable),
        // so this transport layer passes the signal straight through — no signal is computed here
        // (architecture.md — no business logic in Service7).
        try {
            ChapBookUtil.SceneRenderResult result = ChapBookUtil.renderChapBookScene(user, sceneObjectId, sdApiType, sdServer, chatConfig, sdConfig, promptOverride);
            boolean rendered = result.status == ChapBookUtil.SceneRenderStatus.RENDERED;
            boolean skipped = result.status == ChapBookUtil.SceneRenderStatus.SKIPPED_NO_PROMPT;
            // V3 §24 (P1-9): PENDING means the page's pb.render job was submitted but did not finish within
            // the synchronous bound - a 202 carrying the job identifiers for the client to poll.
            boolean pending = result.status == ChapBookUtil.SceneRenderStatus.PENDING;
            // Pure pass-through of the render's own signals (all computed in Objects7).
            String body = "{\"imageObjectId\":" + escapeJson(result.imageObjectId)
                + ",\"rendered\":" + rendered
                + ",\"skipped\":" + skipped
                + ",\"pending\":" + pending
                + ",\"llmUnavailable\":" + result.llmUnavailable
                + ",\"llmDegraded\":" + result.llmDegraded
                + ",\"jobId\":" + escapeJson(result.jobId)
                + ",\"runObjectId\":" + escapeJson(result.runObjectId)
                + ",\"nodeObjectId\":" + escapeJson(result.nodeObjectId)
                + ",\"artifactObjectId\":" + escapeJson(result.artifactObjectId)
                + ",\"nodeStatus\":" + escapeJson(result.nodeStatus)
                + ",\"reviewStatus\":" + escapeJson(result.reviewStatus)
                + ",\"autoApproved\":" + result.autoApproved
                + ",\"autoApproveSkipped\":" + escapeJson(result.autoApproveSkipReason) + "}";
            return Response.status(pending ? 202 : 200).entity(body).build();
        } catch (PictureBookException e) {
            return errorResponse(e.getStatus(), e.getMessage());
        } catch (Exception e) {
            org.cote.accountmanager.exceptions.ServiceDisabledException.rethrowIfDisabled(e);
            logger.error("renderChapBookScene failed: " + e.getMessage(), e);
            return errorResponse(500, "Scene render failed: " + e.getMessage());
        }
    }

    /**
     * PUT /scene/{sceneObjectId}/prompt
     * Persist a human-edited landscape SD prompt onto a ChapBook scene, VERBATIM (so a user can edit
     * the LLM-generated landscape prompt BEFORE rendering). Body: { sdPrompt: "..." }; an absent, JSON
     * null, or blank value CLEARS the field.
     *
     * <p>Transport only: the prompt string is read from the RAW JSON body and handed to Objects7
     * verbatim. It is read via ObjectMapper — NOT parseParams — because {@code sdPrompt} is not a field
     * on {@code olio.pictureBookRequest}, so schema-driven deserialization would silently drop it
     * (KI-24). All authoritative-edit semantics (persist verbatim, no "landscape, " discriminator),
     * authorization, and PATCH-shaped persistence live in {@link ChapBookUtil#setSceneLandscapePromptResult}.
     *
     * <p>Response: {@code {updated, compositionUpdated, sceneUpdated, promptLocked[, compositionObjectId][, error]}}
     * — the page composition is the authority and the scene its mirror (V3 §24, P4-10): {@code updated}
     * is the page composition write ({@code compositionUpdated} is its alias, kept for existing clients),
     * {@code sceneUpdated} the scene mirror. A partial write (composition landed, scene mirror refused) is a
     * 200 with {@code updated:true, sceneUpdated:false}, the {@code compositionObjectId}, and the refusal in
     * {@code error}; the page node is already STALE in that case. {@code updated:false} means the
     * composition write was refused and nothing was written. A scene of a story book is a 409 - its prompt
     * is edited on the composition board.
     */
    @RolesAllowed({"admin", "user"})
    @PUT
    @Path("/scene/{sceneObjectId:[0-9A-Za-z\\-]+}/prompt")
    @Produces(MediaType.APPLICATION_JSON)
    @Consumes(MediaType.APPLICATION_JSON)
    public Response setSceneLandscapePrompt(@PathParam("sceneObjectId") String sceneObjectId,
            String json, @Context HttpServletRequest request) {
        BaseRecord user = ServiceUtil.getPrincipalUser(request);
        if (user == null) return errorResponse(401, "Unauthorized");
        String sdPrompt = null;
        if (json != null && !json.trim().isEmpty()) {
            try {
                JsonNode node = new ObjectMapper().readTree(json).path("sdPrompt");
                if (!node.isMissingNode() && !node.isNull()) sdPrompt = node.asText(null);
            } catch (Exception e) {
                org.cote.accountmanager.exceptions.ServiceDisabledException.rethrowIfDisabled(e);
                return errorResponse(400, "Invalid request body: " + e.getMessage());
            }
        }
        try {
            ChapBookUtil.PromptWriteResult result = ChapBookUtil.setSceneLandscapePromptResult(user, sceneObjectId, sdPrompt);
            return Response.status(200).entity(new ObjectMapper().writeValueAsString(result.toMap())).build();
        } catch (PictureBookException e) {
            return errorResponse(e.getStatus(), e.getMessage());
        } catch (Exception e) {
            org.cote.accountmanager.exceptions.ServiceDisabledException.rethrowIfDisabled(e);
            logger.error("setSceneLandscapePrompt failed for " + sceneObjectId + ": " + e.getMessage(), e);
            return errorResponse(500, "Failed to set scene prompt: " + e.getMessage());
        }
    }

    /**
     * POST /scene/{sceneObjectId}/prompt/regenerate
     * Regenerate the landscape SD prompt for ONE ChapBook scene from its own {@code poemStanza} +
     * {@code mood} via the {@code chapBook.landscape-prompt} LLM (prompt-only — NO SD image is rendered).
     * The new prompt is persisted and {@code promptLocked} is set false; an explicit regenerate OVERRIDES
     * an existing locked (human-edited) prompt because the user asked for it.
     * Body: { chatConfig: "configName" } — chatConfig is OPTIONAL; when absent/unresolvable the org
     * default is used ({@link ChapBookUtil#resolveDefaultChatConfig}), and a 503 is returned if none.
     * <p>
     * Transport only: parse the optional chatConfig, resolve it (named → org default), and delegate to
     * {@link ChapBookUtil#regenerateSceneLandscapePromptResult}. All LLM/persistence logic lives in Objects7.
     *
     * <p>Response: {@code {sdPrompt, promptLocked:false, updated, compositionUpdated, sceneUpdated[, compositionObjectId][, error]}}
     * — the same shape as {@code PUT …/prompt} (P4-10): {@code updated} is the page composition write
     * ({@code compositionUpdated} its alias), {@code sceneUpdated} the scene mirror; a refused scene mirror
     * after the composition landed is a 200 with {@code sceneUpdated:false} and the refusal in {@code error}.
     * A scene of a story book is a 409.
     */
    @RolesAllowed({"admin", "user"})
    @POST
    @Path("/scene/{sceneObjectId:[0-9A-Za-z\\-]+}/prompt/regenerate")
    @Produces(MediaType.APPLICATION_JSON)
    @Consumes(MediaType.APPLICATION_JSON)
    public Response regenerateScenePrompt(@PathParam("sceneObjectId") String sceneObjectId,
            String json, @Context HttpServletRequest request) {
        OlioModelNames.use();
        BaseRecord user = ServiceUtil.getPrincipalUser(request);
        if (user == null) return errorResponse(401, "Unauthorized");
        if (sceneObjectId == null || sceneObjectId.isBlank()) return errorResponse(400, "sceneObjectId is required");

        String chatConfigName = null;
        BaseRecord params = parseParams(json);
        if (params != null) {
            chatConfigName = params.get("chatConfig");
        }
        BaseRecord chatConfig = null;
        if (chatConfigName != null && !chatConfigName.isBlank()) {
            chatConfig = ChatUtil.resolveConfig(user, OlioModelNames.MODEL_CHAT_CONFIG, chatConfigName, null);
        }
        if (chatConfig == null) {
            chatConfig = ChapBookUtil.resolveDefaultChatConfig(user);
        }
        if (chatConfig == null) {
            return errorResponse(503, "No chatConfig is configured for this organization");
        }

        try {
            ChapBookUtil.PromptWriteResult result = ChapBookUtil.regenerateSceneLandscapePromptResult(user, sceneObjectId, chatConfig);
            // promptLocked is always false on a regenerate (the value is LLM-authored, not a locked human
            // edit); toMap() carries it, plus the scene/composition write flags.
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("sdPrompt", result.getPrompt());
            body.putAll(result.toMap());
            return Response.status(200).entity(new ObjectMapper().writeValueAsString(body)).build();
        } catch (PictureBookException e) {
            return errorResponse(e.getStatus(), e.getMessage());
        } catch (Exception e) {
            org.cote.accountmanager.exceptions.ServiceDisabledException.rethrowIfDisabled(e);
            logger.error("regenerateScenePrompt failed for " + sceneObjectId + ": " + e.getMessage(), e);
            return errorResponse(500, "Failed to regenerate scene prompt: " + e.getMessage());
        }
    }

    /**
     * POST /scene/{sceneObjectId}/analyze
     * Run the same LLM theme/mood analysis {@code /analyze/{poemObjectId}} runs, but on THIS scene's
     * {@code poemStanza}, and persist the analyzed {@code mood} onto the scene (the scene model has a
     * {@code mood} field but no theme/keywords fields, so only mood is persisted — no new scene fields).
     * Body: { chatConfig: "configName" } — chatConfig OPTIONAL, org-default fallback, 503 if none.
     * <p>
     * Transport only: parse the optional chatConfig, resolve it (named → org default), and delegate to
     * {@link ChapBookUtil#analyzeSceneTheme}. All LLM/analysis/persistence logic lives in Objects7.
     */
    @RolesAllowed({"admin", "user"})
    @POST
    @Path("/scene/{sceneObjectId:[0-9A-Za-z\\-]+}/analyze")
    @Produces(MediaType.APPLICATION_JSON)
    @Consumes(MediaType.APPLICATION_JSON)
    public Response analyzeSceneTheme(@PathParam("sceneObjectId") String sceneObjectId,
            String json, @Context HttpServletRequest request) {
        OlioModelNames.use();
        BaseRecord user = ServiceUtil.getPrincipalUser(request);
        if (user == null) return errorResponse(401, "Unauthorized");
        if (sceneObjectId == null || sceneObjectId.isBlank()) return errorResponse(400, "sceneObjectId is required");

        String chatConfigName = null;
        BaseRecord params = parseParams(json);
        if (params != null) {
            chatConfigName = params.get("chatConfig");
        }
        BaseRecord chatConfig = null;
        if (chatConfigName != null && !chatConfigName.isBlank()) {
            chatConfig = ChatUtil.resolveConfig(user, OlioModelNames.MODEL_CHAT_CONFIG, chatConfigName, null);
        }
        if (chatConfig == null) {
            chatConfig = ChapBookUtil.resolveDefaultChatConfig(user);
        }
        if (chatConfig == null) {
            return errorResponse(503, "No chatConfig is configured for this organization");
        }

        try {
            String mood = ChapBookUtil.analyzeSceneTheme(user, sceneObjectId, chatConfig);
            String moodJson = new ObjectMapper().writeValueAsString(mood);
            return Response.status(200).entity("{\"success\":true,\"mood\":" + moodJson + "}").build();
        } catch (PictureBookException e) {
            return errorResponse(e.getStatus(), e.getMessage());
        } catch (Exception e) {
            org.cote.accountmanager.exceptions.ServiceDisabledException.rethrowIfDisabled(e);
            logger.error("analyzeSceneTheme failed for " + sceneObjectId + ": " + e.getMessage(), e);
            return errorResponse(500, "Scene analysis failed: " + e.getMessage());
        }
    }

    // ─────────────────────────────── ChapBook scene review edits ───────────────────────────────

    /**
     * POST /scene/{sceneObjectId}/merge-up
     * Fold the NEXT scene (by {@code sceneIndex}) into this one, delete the folded scene, and reindex the
     * survivors so {@code sceneIndex} is a clean {@code 0..n-1}. All edit/merge/delete/reindex business
     * logic — including the CHAPBOOK book-type guard and the per-write AccessPoint result assertions —
     * lives in {@link ChapBookUtil#mergeSceneUp} (architecture.md: no business logic in Service7).
     */
    @RolesAllowed({"admin", "user"})
    @POST
    @Path("/scene/{sceneObjectId:[0-9A-Za-z\\-]+}/merge-up")
    @Produces(MediaType.APPLICATION_JSON)
    public Response mergeSceneUp(@PathParam("sceneObjectId") String sceneObjectId,
            @Context HttpServletRequest request) {
        OlioModelNames.use();
        BaseRecord user = ServiceUtil.getPrincipalUser(request);
        if (user == null) return errorResponse(401, "Unauthorized");
        if (sceneObjectId == null || sceneObjectId.isBlank()) return errorResponse(400, "sceneObjectId is required");
        try {
            String survivingObjectId = ChapBookUtil.mergeSceneUp(user, sceneObjectId);
            return Response.status(200).entity("{\"merged\":true,\"sceneObjectId\":\"" + survivingObjectId + "\"}").build();
        } catch (PictureBookException e) {
            return errorResponse(e.getStatus(), e.getMessage());
        } catch (Exception e) {
            org.cote.accountmanager.exceptions.ServiceDisabledException.rethrowIfDisabled(e);
            logger.error("mergeSceneUp failed for " + sceneObjectId + ": " + e.getMessage(), e);
            return errorResponse(500, "Failed to merge scene: " + e.getMessage());
        }
    }

    /**
     * POST /scene/{sceneObjectId}/split
     * Split a ChapBook scene's stanza at its line midpoint into two pages: the scene keeps the first half, a
     * NEW scene directly after it takes the second half, and the book is reindexed {@code 0..n}. Returns
     * {@code {"split":true,"sceneObjectId":"<the NEW scene's objectId>"}}. The write ordering (create before
     * truncate, so a failure never loses text), the CHAPBOOK guard and the AccessPoint assertions live in
     * {@link ChapBookUtil#splitScene} (architecture.md: no business logic in Service7).
     */
    @RolesAllowed({"admin", "user"})
    @POST
    @Path("/scene/{sceneObjectId:[0-9A-Za-z\\-]+}/split")
    @Produces(MediaType.APPLICATION_JSON)
    public Response splitScene(@PathParam("sceneObjectId") String sceneObjectId,
            @Context HttpServletRequest request) {
        OlioModelNames.use();
        BaseRecord user = ServiceUtil.getPrincipalUser(request);
        if (user == null) return errorResponse(401, "Unauthorized");
        if (sceneObjectId == null || sceneObjectId.isBlank()) return errorResponse(400, "sceneObjectId is required");
        try {
            String newObjectId = ChapBookUtil.splitScene(user, sceneObjectId);
            return Response.status(200).entity("{\"split\":true,\"sceneObjectId\":\"" + newObjectId + "\"}").build();
        } catch (PictureBookException e) {
            return errorResponse(e.getStatus(), e.getMessage());
        } catch (Exception e) {
            org.cote.accountmanager.exceptions.ServiceDisabledException.rethrowIfDisabled(e);
            logger.error("splitScene failed for " + sceneObjectId + ": " + e.getMessage(), e);
            return errorResponse(500, "Failed to split scene: " + e.getMessage());
        }
    }

    /**
     * DELETE /scene/{sceneObjectId}
     * Delete a single ChapBook scene and reindex the survivors so {@code sceneIndex} is a clean
     * {@code 0..n-1}. The CHAPBOOK book-type guard, AccessPoint delete and reindex all live in
     * {@link ChapBookUtil#deleteSceneAndReindex} (architecture.md: no business logic in Service7).
     */
    @RolesAllowed({"admin", "user"})
    @DELETE
    @Path("/scene/{sceneObjectId:[0-9A-Za-z\\-]+}")
    @Produces(MediaType.APPLICATION_JSON)
    public Response deleteScene(@PathParam("sceneObjectId") String sceneObjectId,
            @Context HttpServletRequest request) {
        OlioModelNames.use();
        BaseRecord user = ServiceUtil.getPrincipalUser(request);
        if (user == null) return errorResponse(401, "Unauthorized");
        if (sceneObjectId == null || sceneObjectId.isBlank()) return errorResponse(400, "sceneObjectId is required");
        try {
            ChapBookUtil.deleteSceneAndReindex(user, sceneObjectId);
            return Response.status(200).entity("{\"deleted\":true}").build();
        } catch (PictureBookException e) {
            return errorResponse(e.getStatus(), e.getMessage());
        } catch (Exception e) {
            org.cote.accountmanager.exceptions.ServiceDisabledException.rethrowIfDisabled(e);
            logger.error("deleteScene failed for " + sceneObjectId + ": " + e.getMessage(), e);
            return errorResponse(500, "Failed to delete scene: " + e.getMessage());
        }
    }

    // ─────────────────────────────── Poem library ───────────────────────────────

    /**
     * GET /poems
     * List {@code olio.cb.poem} records accessible to the user, ordered by name.
     * <p>
     * Optional {@code bookObjectId} query param scopes the list to poems whose {@code book} FK
     * points at that chapbook; when absent the full org-wide poem library is returned (backward
     * compatible). Business logic (book resolution + filtered query) lives in {@link ChapBookUtil}.
     */
    @RolesAllowed({"admin", "user"})
    @GET
    @Path("/poems")
    @Produces(MediaType.APPLICATION_JSON)
    public Response listPoems(@QueryParam("startRecord") long startRecord,
            @QueryParam("recordCount") int recordCount,
            @QueryParam("bookObjectId") String bookObjectId,
            @Context HttpServletRequest request) {
        OlioModelNames.use();
        BaseRecord user = ServiceUtil.getPrincipalUser(request);
        if (user == null) return errorResponse(401, "Unauthorized");

        try {
            List<BaseRecord> poems = ChapBookUtil.listPoems(user, bookObjectId, startRecord, recordCount);
            return Response.status(200).entity(
                JSONUtil.exportObject(poems.toArray(new BaseRecord[0]), RecordSerializerConfig.getForeignUnfilteredModule())).build();
        } catch (PictureBookException e) {
            return errorResponse(e.getStatus(), e.getMessage());
        } catch (Exception e) {
            org.cote.accountmanager.exceptions.ServiceDisabledException.rethrowIfDisabled(e);
            logger.error("listPoems failed: " + e.getMessage(), e);
            return errorResponse(500, "Failed to list poems: " + e.getMessage());
        }
    }

    /**
     * POST /poem
     * Create an {@code olio.cb.poem} record.
     * Body: { title, author?, text?, groupPath?, noteObjectId?, dataObjectId? }
     * <p>
     * Text is resolved in priority order:
     * <ol>
     *   <li>{@code noteObjectId} — loads a {@code data.note} and reads its {@code text} field.</li>
     *   <li>{@code dataObjectId} — loads a {@code data.data} and extracts its byteStore as UTF-8
     *       text via {@link ByteModelUtil#getValueString} (handles decompression/decryption).</li>
     *   <li>{@code text} — raw text supplied directly in the request body (backwards-compatible).</li>
     * </ol>
     * Text from any source is sanitized via {@link ChapBookUtil#sanitizeText} before being persisted.
     */
    @RolesAllowed({"admin", "user"})
    @POST
    @Path("/poem")
    @Produces(MediaType.APPLICATION_JSON)
    @Consumes(MediaType.APPLICATION_JSON)
    public Response createPoem(String json, @Context HttpServletRequest request) {
        OlioModelNames.use();
        BaseRecord user = ServiceUtil.getPrincipalUser(request);
        if (user == null) return errorResponse(401, "Unauthorized");

        BaseRecord params = parseParams(json);
        if (params == null) return errorResponse(400, "Request body is required");

        String title = params.get("title");
        String author = params.get("author");
        String text = params.get("text");
        String groupPath = params.get("groupPath");
        String noteObjectId = params.get("noteObjectId");
        String dataObjectId = params.get("dataObjectId");

        if (title == null || title.isBlank()) return errorResponse(400, "title is required");

        long orgId = ((Number) user.get(FieldNames.FIELD_ORGANIZATION_ID)).longValue();

        // Resolve text from a data.note source
        if (noteObjectId != null && !noteObjectId.isBlank()) {
            Query q = QueryUtil.createQuery(ModelNames.MODEL_NOTE, FieldNames.FIELD_OBJECT_ID, noteObjectId);
            q.field(FieldNames.FIELD_ORGANIZATION_ID, orgId);
            q.setRequest(new String[]{"id", "objectId", "name", "text"});
            q.setCache(false);
            BaseRecord note = IOSystem.getActiveContext().getAccessPoint().find(user, q);
            if (note == null) {
                return errorResponse(404, "data.note not found: " + noteObjectId);
            }
            text = ChapBookUtil.sanitizeText(note.get("text"));
            if (text == null || text.isBlank()) {
                return errorResponse(400, "data.note '" + noteObjectId + "' has no text content");
            }
        }
        // Resolve text from a data.data byteStore source
        else if (dataObjectId != null && !dataObjectId.isBlank()) {
            Query q = QueryUtil.createQuery(ModelNames.MODEL_DATA, FieldNames.FIELD_OBJECT_ID, dataObjectId);
            q.field(FieldNames.FIELD_ORGANIZATION_ID, orgId);
            q.planMost(true);
            q.setCache(false);
            BaseRecord data = IOSystem.getActiveContext().getAccessPoint().find(user, q);
            if (data == null) {
                return errorResponse(404, "data.data not found: " + dataObjectId);
            }
            try {
                text = ChapBookUtil.extractPoemText(data);
            } catch (PictureBookException pbe) {
                return errorResponse(pbe.getStatus(), pbe.getMessage());
            } catch (Exception e) {
                org.cote.accountmanager.exceptions.ServiceDisabledException.rethrowIfDisabled(e);
                logger.error("Failed to extract text from data.data " + dataObjectId + ": " + e.getMessage(), e);
                return errorResponse(500, "Failed to read data.data content: " + e.getMessage());
            }
            if (text == null || text.isBlank()) {
                return errorResponse(400, "data.data '" + dataObjectId + "' has no text content");
            }
        }

        if (text == null || text.isBlank()) return errorResponse(400, "text is required (provide text, noteObjectId, or dataObjectId)");

        try {
            BaseRecord created = ChapBookUtil.createPoem(user, title, author, text, groupPath);
            return Response.status(200).entity(created.toFullString()).build();
        } catch (PictureBookException e) {
            return errorResponse(e.getStatus(), e.getMessage());
        } catch (Exception e) {
            org.cote.accountmanager.exceptions.ServiceDisabledException.rethrowIfDisabled(e);
            logger.error("createPoem failed: " + e.getMessage(), e);
            return errorResponse(500, "Failed to create poem: " + e.getMessage());
        }
    }

    /**
     * POST /poems
     * Bulk import an ordered list of {@code data.note} and/or {@code data.data} objects as poems.
     * Body: { "sources": [ {"type":"data.note","objectId":"...","title":"optional"}, {"type":"data.data","objectId":"..."}, ... ] }
     * Returns: { "poems": [{"objectId":"...","title":"..."},...], "errors":["..."] }
     * The returned poem array preserves the input order; failed sources appear in "errors".
     * Text from all sources is sanitized to strip null bytes and control characters before
     * being persisted, so DOCX/DOC/RTF imports do not cause PostgreSQL encoding errors.
     */
    @RolesAllowed({"admin", "user"})
    @POST
    @Path("/poems")
    @Produces(MediaType.APPLICATION_JSON)
    @Consumes(MediaType.APPLICATION_JSON)
    public Response createPoems(String json, @Context HttpServletRequest request) {
        OlioModelNames.use();
        BaseRecord user = ServiceUtil.getPrincipalUser(request);
        if (user == null) return errorResponse(401, "Unauthorized");

        BaseRecord params = parseParamsExcept(json, "sources", "bookObjectId");
        if (params == null) return errorResponse(400, "Request body is required");

        long orgId = ((Number) user.get(FieldNames.FIELD_ORGANIZATION_ID)).longValue();

        // Parse sources directly from the raw JSON — the "sources" field is not defined in the
        // olio.pictureBookRequest schema, so schema-driven deserialization drops it (and logs an ERROR
        // unless the key is withheld from it — hence parseParamsExcept above). Use Jackson.
        // The optional "bookObjectId" scopes imported poems to a chapbook (parsed the same way).
        List<String> srcTypes = new ArrayList<>();
        List<String> srcObjectIds = new ArrayList<>();
        List<String> srcTitles = new ArrayList<>();
        String bookObjectId = null;
        try {
            ObjectMapper mapper = new ObjectMapper();
            JsonNode root = mapper.readTree(json);
            bookObjectId = root.path("bookObjectId").asText(null);
            JsonNode srcArr = root.path("sources");
            if (srcArr.isArray()) {
                for (JsonNode n : srcArr) {
                    String t = n.path("type").asText(null);
                    String oid = n.path("objectId").asText(null);
                    String ttl = n.path("title").asText(null);
                    if (t != null && oid != null) {
                        srcTypes.add(t);
                        srcObjectIds.add(oid);
                        srcTitles.add(ttl);
                    }
                }
            }
        } catch (Exception e) {
            org.cote.accountmanager.exceptions.ServiceDisabledException.rethrowIfDisabled(e);
            logger.warn("Failed to parse sources from request body: " + e.getMessage());
        }
        if (srcObjectIds.isEmpty()) return errorResponse(400, "sources must contain at least one entry");

        // Resolve the optional chapbook scope once, before the import loop. A non-blank objectId that
        // does not resolve is a 404 (ChapBookUtil owns the readBook business logic); absent = global.
        BaseRecord scopeBook;
        try {
            scopeBook = ChapBookUtil.resolveScopeBook(user, bookObjectId);
        } catch (PictureBookException e) {
            return errorResponse(e.getStatus(), e.getMessage());
        }

        List<String> poemJsonList = new ArrayList<>();
        List<String> errors = new ArrayList<>();

        for (int si = 0; si < srcObjectIds.size(); si++) {
            String srcType = srcTypes.get(si);
            String objectId = srcObjectIds.get(si);
            String titleOverride = srcTitles.get(si);
            if (objectId == null || objectId.isBlank()) { errors.add("source missing objectId"); continue; }

            String title = null;
            String text = null;
            try {
                if ("data.note".equals(srcType)) {
                    Query q = QueryUtil.createQuery(ModelNames.MODEL_NOTE, FieldNames.FIELD_OBJECT_ID, objectId);
                    q.field(FieldNames.FIELD_ORGANIZATION_ID, orgId);
                    q.setRequest(new String[]{"id", "objectId", "name", "text"});
                    q.setCache(false);
                    BaseRecord note = IOSystem.getActiveContext().getAccessPoint().find(user, q);
                    if (note == null) { errors.add("data.note not found: " + objectId); continue; }
                    text = ChapBookUtil.sanitizeText((String) note.get("text"));
                    title = (titleOverride != null && !titleOverride.isBlank()) ? titleOverride : (String) note.get(FieldNames.FIELD_NAME);
                } else if ("data.data".equals(srcType)) {
                    Query q = QueryUtil.createQuery(ModelNames.MODEL_DATA, FieldNames.FIELD_OBJECT_ID, objectId);
                    q.field(FieldNames.FIELD_ORGANIZATION_ID, orgId);
                    q.planMost(true);
                    q.setCache(false);
                    BaseRecord data = IOSystem.getActiveContext().getAccessPoint().find(user, q);
                    if (data == null) { errors.add("data.data not found: " + objectId); continue; }
                    try {
                        text = ChapBookUtil.extractPoemText(data);
                    } catch (PictureBookException pbe) {
                        errors.add(pbe.getMessage() + " (" + objectId + ")"); continue;
                    }
                    title = (titleOverride != null && !titleOverride.isBlank()) ? titleOverride : (String) data.get(FieldNames.FIELD_NAME);
                } else {
                    errors.add("unknown source type: " + srcType); continue;
                }
            } catch (Exception e) {
                org.cote.accountmanager.exceptions.ServiceDisabledException.rethrowIfDisabled(e);
                errors.add("read failed for " + objectId + ": " + e.getMessage()); continue;
            }
            if (title == null || title.isBlank()) title = "Untitled";
            if (text == null || text.isBlank()) { errors.add("no text in " + objectId); continue; }
            try {
                BaseRecord created = ChapBookUtil.createPoem(user, title, null, text, null, scopeBook);
                if (created == null) { errors.add("poem creation returned null for " + objectId); continue; }
                String oid = created.get(FieldNames.FIELD_OBJECT_ID);
                String tl = created.get("title");
                if (tl == null) tl = title;
                poemJsonList.add("{\"objectId\":\"" + oid + "\",\"title\":\"" + tl.replace("\"", "'") + "\"}");
            } catch (PictureBookException e) {
                errors.add(e.getMessage());
            } catch (Exception e) {
                org.cote.accountmanager.exceptions.ServiceDisabledException.rethrowIfDisabled(e);
                errors.add("poem creation failed for " + objectId + ": " + e.getMessage());
            }
        }

        StringBuilder sb = new StringBuilder("{\"poems\":[");
        for (int i = 0; i < poemJsonList.size(); i++) {
            if (i > 0) sb.append(",");
            sb.append(poemJsonList.get(i));
        }
        sb.append("]");
        if (!errors.isEmpty()) {
            sb.append(",\"errors\":[");
            for (int i = 0; i < errors.size(); i++) {
                if (i > 0) sb.append(",");
                sb.append("\"").append(errors.get(i).replace("\\", "\\\\").replace("\"", "'")).append("\"");
            }
            sb.append("]");
        }
        sb.append("}");
        return Response.status(200).entity(sb.toString()).build();
    }

    // ─────────────────────────────── ChapBook list / delete ───────────────────────────────

    /**
     * GET /books
     * List {@code olio.pb.book} records with {@code bookType=CHAPBOOK} accessible to the user.
     */
    @RolesAllowed({"admin", "user"})
    @GET
    @Path("/books")
    @Produces(MediaType.APPLICATION_JSON)
    public Response listBooks(@Context HttpServletRequest request) {
        OlioModelNames.use();
        BaseRecord user = ServiceUtil.getPrincipalUser(request);
        if (user == null) return errorResponse(401, "Not authenticated");
        try {
            List<BaseRecord> books = ChapBookUtil.listChapBooks(user);
            StringBuilder sb = new StringBuilder("[");
            for (int i = 0; i < books.size(); i++) {
                if (i > 0) sb.append(",");
                sb.append(books.get(i).toFullString());
            }
            sb.append("]");
            return Response.status(200).entity(sb.toString()).build();
        } catch (Exception e) {
            org.cote.accountmanager.exceptions.ServiceDisabledException.rethrowIfDisabled(e);
            logger.error("listBooks failed: " + e.getMessage(), e);
            return errorResponse(500, "Failed to list chapbooks: " + e.getMessage());
        }
    }

    /**
     * DELETE /{bookObjectId}
     * Delete a {@code olio.pb.book} with {@code bookType=CHAPBOOK} by objectId.
     * Returns 404 if the book does not exist, 403 if it is not a CHAPBOOK.
     */
    @RolesAllowed({"admin", "user"})
    @DELETE
    @Path("/{bookObjectId:[0-9A-Za-z\\-]+}")
    @Produces(MediaType.APPLICATION_JSON)
    public Response deleteChapBook(@PathParam("bookObjectId") String bookObjectId,
            @Context HttpServletRequest request) {
        OlioModelNames.use();
        BaseRecord user = ServiceUtil.getPrincipalUser(request);
        if (user == null) return errorResponse(401, "Not authenticated");
        if (bookObjectId == null || bookObjectId.isBlank()) return errorResponse(400, "bookObjectId is required");
        try {
            // ChapBookUtil.deleteChapBook owns the readBook + bookType check and, via
            // PictureBookUtil.deleteRecordExplained, throws PictureBookException with a concrete, logged
            // reason on any failure — 404 (not found), 403 (not a CHAPBOOK or PBAC-denied), 500
            // (persistence). The catch below copies that status+reason through unchanged (Issue 1): no
            // business logic and no generic literal re-implemented here.
            boolean deleted = ChapBookUtil.deleteChapBook(user, bookObjectId);
            if (!deleted) {
                // Unreachable in practice (the util throws on failure); defensive only.
                return errorResponse(500, "ChapBook delete returned no confirmation: " + bookObjectId);
            }
            return Response.status(200).entity("{\"deleted\":true}").build();
        } catch (PictureBookException e) {
            return errorResponse(e.getStatus(), e.getMessage());
        } catch (Exception e) {
            org.cote.accountmanager.exceptions.ServiceDisabledException.rethrowIfDisabled(e);
            logger.error("deleteChapBook failed for " + bookObjectId + ": " + e.getMessage(), e);
            return errorResponse(500, "Failed to delete chapbook: " + e.getMessage());
        }
    }

    // ─────────────────────────────── Book-level SD settings (V3 P0-10c) ───────────────────────────────

    /**
     * GET /{bookObjectId}/settings
     * Return the ChapBook's stored book-level {@code olio.sd.config} (the row every scene render reads
     * as the book tier of PbConfigUtil.resolveEffectiveConfig), or {@code {}} when none has been saved
     * yet. Never writes. 404 if the book is not readable, 403 if it is not a CHAPBOOK.
     */
    @RolesAllowed({"admin", "user"})
    @GET
    @Path("/{bookObjectId:[0-9A-Za-z\\-]+}/settings")
    @Produces(MediaType.APPLICATION_JSON)
    public Response getBookSdConfig(@PathParam("bookObjectId") String bookObjectId,
            @Context HttpServletRequest request) {
        OlioModelNames.use();
        BaseRecord user = ServiceUtil.getPrincipalUser(request);
        if (user == null) return errorResponse(401, "Not authenticated");
        if (bookObjectId == null || bookObjectId.isBlank()) return errorResponse(400, "bookObjectId is required");
        try {
            BaseRecord sdConfig = ChapBookUtil.getBookSdConfig(user, bookObjectId);
            return Response.status(200).entity(sdConfig != null ? sdConfig.toFullString() : "{}").build();
        } catch (PictureBookException e) {
            return errorResponse(e.getStatus(), e.getMessage());
        } catch (Exception e) {
            org.cote.accountmanager.exceptions.ServiceDisabledException.rethrowIfDisabled(e);
            logger.error("getBookSdConfig failed for " + bookObjectId + ": " + e.getMessage(), e);
            return errorResponse(500, "Failed to read chapbook settings: " + e.getMessage());
        }
    }

    /**
     * PUT /{bookObjectId}/settings
     * Persist the ChapBook's book-level SD config from a sparse client record.
     * Body: { sdConfig: { ...olio.sd.config fields to change... } } — only the fields present are
     * written; identity fields on the client record are discarded and per-render fields
     * (description/imagePath/imageName) are never stored (PbBookUtil.setBookSdConfig). Returns the
     * stored config after the write. Transport only — adopt/create/merge lives in Objects7.
     */
    @RolesAllowed({"admin", "user"})
    @PUT
    @Path("/{bookObjectId:[0-9A-Za-z\\-]+}/settings")
    @Produces(MediaType.APPLICATION_JSON)
    @Consumes(MediaType.APPLICATION_JSON)
    public Response setBookSdConfig(@PathParam("bookObjectId") String bookObjectId,
            String json, @Context HttpServletRequest request) {
        OlioModelNames.use();
        BaseRecord user = ServiceUtil.getPrincipalUser(request);
        if (user == null) return errorResponse(401, "Not authenticated");
        if (bookObjectId == null || bookObjectId.isBlank()) return errorResponse(400, "bookObjectId is required");
        BaseRecord params = parseParams(json);
        if (params == null) return errorResponse(400, "Request body is required");
        Object sdc = params.get("sdConfig");
        if (!(sdc instanceof BaseRecord)) return errorResponse(400, "sdConfig is required");
        try {
            BaseRecord stored = ChapBookUtil.setBookSdConfig(user, bookObjectId, (BaseRecord) sdc);
            if (stored == null) return errorResponse(500, "ChapBook settings write returned no record: " + bookObjectId);
            return Response.status(200).entity(stored.toFullString()).build();
        } catch (PictureBookException e) {
            return errorResponse(e.getStatus(), e.getMessage());
        } catch (Exception e) {
            org.cote.accountmanager.exceptions.ServiceDisabledException.rethrowIfDisabled(e);
            logger.error("setBookSdConfig failed for " + bookObjectId + ": " + e.getMessage(), e);
            return errorResponse(500, "Failed to save chapbook settings: " + e.getMessage());
        }
    }

    // ─────────────────────────────── Poem sets ───────────────────────────────

    /**
     * GET /sets
     * List {@code olio.cb.set} records accessible to the user.
     */
    @RolesAllowed({"admin", "user"})
    @GET
    @Path("/sets")
    @Produces(MediaType.APPLICATION_JSON)
    public Response listSets(@QueryParam("startRecord") long startRecord,
            @QueryParam("recordCount") int recordCount,
            @Context HttpServletRequest request) {
        OlioModelNames.use();
        int count = (recordCount > 0) ? recordCount : 25;
        QueryResult result = ServiceUtil.generateListQueryResponse(
            OlioModelNames.MODEL_CB_SET, null, null, startRecord, count, request);
        if (result == null) return errorResponse(500, "Failed to list poem sets");
        return Response.status(200).entity(
            JSONUtil.exportObject(result.getResults(), RecordSerializerConfig.getForeignUnfilteredModule())).build();
    }

    /**
     * POST /set
     * Create a {@code olio.cb.set} (named poem collection).
     * Body: { name, description, groupPath }
     */
    @RolesAllowed({"admin", "user"})
    @POST
    @Path("/set")
    @Produces(MediaType.APPLICATION_JSON)
    @Consumes(MediaType.APPLICATION_JSON)
    public Response createSet(String json, @Context HttpServletRequest request) {
        BaseRecord user = ServiceUtil.getPrincipalUser(request);
        if (user == null) return errorResponse(401, "Unauthorized");

        BaseRecord params = parseParams(json);
        if (params == null) return errorResponse(400, "Request body is required");

        String name = params.get("name");
        if (name == null || name.isBlank()) return errorResponse(400, "name is required");

        String groupPath = params.get("groupPath");
        if (groupPath == null || groupPath.isBlank()) groupPath = "~/ChapBook";

        String description = params.get("description");

        try {
            org.cote.accountmanager.io.ParameterList plist = org.cote.accountmanager.io.ParameterList.newParameterList(
                FieldNames.FIELD_PATH, groupPath);
            plist.parameter(FieldNames.FIELD_NAME, name);
            BaseRecord set = IOSystem.getActiveContext().getFactory().newInstance(OlioModelNames.MODEL_CB_SET, user, null, plist);
            if (set == null) return errorResponse(500, "Failed to instantiate poem set");
            if (description != null) set.set("description", description);
            BaseRecord created = IOSystem.getActiveContext().getAccessPoint().create(user, set);
            if (created == null) return errorResponse(500, "Failed to create poem set");
            return Response.status(200).entity(created.toFullString()).build();
        } catch (Exception e) {
            org.cote.accountmanager.exceptions.ServiceDisabledException.rethrowIfDisabled(e);
            logger.error("createSet failed: " + e.getMessage(), e);
            return errorResponse(500, "Failed to create poem set: " + e.getMessage());
        }
    }
}
