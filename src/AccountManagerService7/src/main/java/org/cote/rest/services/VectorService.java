package org.cote.rest.services;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.cote.accountmanager.exceptions.ServiceDisabledException;
import org.cote.accountmanager.io.IOSystem;
import org.cote.accountmanager.util.ServerConfigUtil;
import org.cote.accountmanager.io.Query;
import org.cote.accountmanager.io.QueryUtil;
import org.cote.accountmanager.olio.OlioUtil;
import org.cote.accountmanager.olio.llm.ChatRequest;
import org.cote.accountmanager.olio.llm.ChatUtil;
import org.cote.accountmanager.olio.llm.ContentIndexUtil;
import org.cote.accountmanager.olio.llm.SummarizeProgress;
import org.cote.accountmanager.thread.AsyncJob;
import org.cote.accountmanager.thread.AsyncJobLimitException;
import org.cote.accountmanager.thread.AsyncJobRegistry;
import org.cote.accountmanager.olio.schema.OlioModelNames;
import org.cote.accountmanager.record.BaseRecord;
import org.cote.accountmanager.record.RecordFactory;
import org.cote.accountmanager.record.RecordSerializerConfig;
import org.cote.accountmanager.schema.FieldNames;
import org.cote.accountmanager.schema.ModelNames;
import org.cote.accountmanager.util.JSONUtil;
import org.cote.accountmanager.util.VectorUtil;
import org.cote.accountmanager.util.VectorUtil.ChunkEnumType;
import org.cote.service.util.ServiceUtil;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import jakarta.annotation.security.DeclareRoles;
import jakarta.annotation.security.RolesAllowed;
import jakarta.servlet.ServletContext;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DefaultValue;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

@DeclareRoles({"admin","user"})
@Path("/vector")
public class VectorService {

	private static final Logger logger = LogManager.getLogger(VectorService.class);
	@Context
	ServletContext context;
	
	@RolesAllowed({"user"})
	@GET
	@Path("/vectorize/{type:[A-Za-z\\.]+}/{objectId:[0-9A-Za-z\\-]+}/{chunkType:[A-Za-z\\.]+}/{chunkSize:[\\d]+}")
	@Produces(MediaType.APPLICATION_JSON)
	public Response vectorize(@PathParam("type") String type, @PathParam("objectId") String objectId, @PathParam("chunkType") String chunkTypeStr, @PathParam("chunkSize") int chunkSize, @Context HttpServletRequest request, @Context HttpServletResponse response){
		BaseRecord user = ServiceUtil.getPrincipalUser(request);
		boolean vectorized = false;
		try{
			ChunkEnumType chunkType = ChunkEnumType.valueOf(chunkTypeStr.toUpperCase());
			vectorized = IOSystem.getActiveContext().getAccessPoint().vectorize(user, type, objectId, chunkType, chunkSize);
		}
		catch(ServiceDisabledException e) {
			/// AccessPoint.vectorize refuses after authorization when embedding is off: 503 via the mapper.
			throw e;
		}
		catch(Exception e) {
			logger.error(e);
			e.printStackTrace();
		}
		return Response.status(200).entity(vectorized).build();
	}
	
	@RolesAllowed({"admin","user"})
	@POST
	@Path("/summarize/{chunkType:[A-Za-z\\.]+}/{chunkSize:[\\d]+}")
	@Produces(MediaType.APPLICATION_JSON) @Consumes(MediaType.APPLICATION_JSON)
	public Response summarize(String json, @PathParam("chunkType") String chunkTypeStr, @PathParam("chunkSize") int chunkSize, @Context HttpServletRequest request){
		ChunkEnumType chunkType = ChunkEnumType.valueOf(chunkTypeStr.toUpperCase());
		ChatRequest chatReq = ChatRequest.importRecord(json);
		BaseRecord user = ServiceUtil.getPrincipalUser(request);
		BaseRecord chatConfig = OlioUtil.getFullRecord(chatReq.getChatConfig());
		BaseRecord promptConfig = OlioUtil.getFullRecord(chatReq.getPromptConfig());
		boolean summarized = false;
		List<String> dataRef = chatReq.get(FieldNames.FIELD_DATA);
		if(dataRef.size() > 0) {
			String dataR = dataRef.get(0);
			BaseRecord recRef = RecordFactory.importRecord(dataR);
			String objId = recRef.get(FieldNames.FIELD_OBJECT_ID);
			Query rq = QueryUtil.createQuery(recRef.getSchema(), FieldNames.FIELD_OBJECT_ID, objId);
			rq.field(FieldNames.FIELD_ORGANIZATION_ID, user.get(FieldNames.FIELD_ORGANIZATION_ID));
			rq.planMost(true);
			BaseRecord frec = IOSystem.getActiveContext().getAccessPoint().find(user, rq);
			if(frec != null) {
				/// After the record is resolved (a missing record keeps its 200 false), before the summary.
				ServerConfigUtil.requireEnabled(ServerConfigUtil.SERVER_EMBEDDING);
				ChatUtil.requireLlmEnabled(user, chatConfig);
				BaseRecord sumD = ChatUtil.createSummary(user, chatConfig, promptConfig, frec, chunkType, chunkSize, true, Boolean.parseBoolean(context.getInitParameter("task.defer.remote")));
				summarized = (sumD != null);
			}
		}
		return Response.status(200).entity(summarized).build();
	}

	/// AsyncJob kind for ?async=true document summaries; the job key is the document objectId.
	public static final String SUMMARY_JOB_KIND = "vector.summarize";

	private static Response jsonError(int status, String msg) {
		Map<String, Object> body = new LinkedHashMap<>();
		body.put("error", msg);
		return Response.status(status).entity(JSONUtil.exportObject(body)).build();
	}

	/// Summarize one document with the chat-attach summarizer (library "summary" template + contentAnalysis
	/// params; connection/model from the chosen chat config, library contentAnalysis by default). Replaces the
	/// summary in ~/Notes/Summaries but reuses the document's vector store (ChatUtil.summarizeDocument).
	/// Body (all optional): {"chatConfigName":"…","chunkType":"WORD|SENTENCE|CHAPTER","chunkSize":500}.
	/// ?async=true → 202 {jobId} (409 {jobId} when one is already running for this document); poll
	/// GET /rest/job/{jobId}, stop with POST /rest/job/{jobId}/cancel — a stopped run keeps the previous summary.
	@RolesAllowed({"user"})
	@POST
	@Path("/summarize/document/{type:[A-Za-z\\.]+}/{objectId:[0-9A-Za-z\\-]+}")
	@Produces(MediaType.APPLICATION_JSON) @Consumes(MediaType.APPLICATION_JSON)
	public Response summarizeDocument(String json, @PathParam("type") String type, @PathParam("objectId") String objectId, @QueryParam("async") @DefaultValue("false") boolean async, @Context HttpServletRequest request){
		BaseRecord user = ServiceUtil.getPrincipalUser(request);
		String chatConfigName = null;
		ChunkEnumType chunkType = ChunkEnumType.WORD;
		int chunkSize = 500;
		if(json != null && !json.isBlank()) {
			try {
				JsonNode n = new ObjectMapper().readTree(json);
				if(n.hasNonNull("chatConfigName")) chatConfigName = n.get("chatConfigName").asText();
				if(n.hasNonNull("chunkType")) chunkType = ChunkEnumType.valueOf(n.get("chunkType").asText().toUpperCase());
				if(n.hasNonNull("chunkSize")) chunkSize = n.get("chunkSize").asInt(500);
			}
			catch(Exception e) {
				return jsonError(400, "Invalid request body: " + e.getMessage());
			}
		}
		if(chunkSize < 1) return jsonError(400, "chunkSize must be positive");

		/// Authorize + resolve the document first (PBAC via AccessPoint.find), then the chat config, then admission.
		Query rq = QueryUtil.createQuery(type, FieldNames.FIELD_OBJECT_ID, objectId);
		rq.field(FieldNames.FIELD_ORGANIZATION_ID, user.get(FieldNames.FIELD_ORGANIZATION_ID));
		rq.planMost(true);
		BaseRecord doc = IOSystem.getActiveContext().getAccessPoint().find(user, rq);
		if(doc == null) return jsonError(404, "Document not found");
		BaseRecord chatConfig = ChatUtil.resolveSummaryChatConfig(user, chatConfigName);
		if(chatConfig == null) return jsonError(404, "Chat config not found: " + (chatConfigName != null && !chatConfigName.isBlank() ? chatConfigName : "contentAnalysis (library default)"));
		ServerConfigUtil.requireEnabled(ServerConfigUtil.SERVER_EMBEDDING);
		ChatUtil.requireLlmEnabled(user, chatConfig);

		final ChunkEnumType fct = chunkType;
		final int fcs = chunkSize;
		if(async) {
			for(AsyncJob j : AsyncJobRegistry.list(user)) {
				if(!j.isTerminal() && SUMMARY_JOB_KIND.equals(j.getKind()) && objectId.equals(j.getKey())) {
					Map<String, Object> body = new LinkedHashMap<>();
					body.put("error", "A summary is already running for this object");
					body.put("jobId", j.getJobId());
					return Response.status(409).entity(JSONUtil.exportObject(body)).build();
				}
			}
			AsyncJob job;
			try {
				job = AsyncJobRegistry.submit(user, SUMMARY_JOB_KIND, objectId, j -> summaryResult(ChatUtil.summarizeDocument(user, chatConfig, doc, fct, fcs, j.getProgress()), j.getProgress()));
			}
			catch(AsyncJobLimitException e) {
				return jsonError(429, e.getMessage());
			}
			if(job != null) {
				return Response.status(202).entity("{\"jobId\":\"" + job.getJobId() + "\",\"status\":\"" + job.getStatus().name().toLowerCase() + "\"}").build();
			}
			logger.warn("Async summary requested but the job could not be submitted — running synchronously");
		}
		SummarizeProgress progress = new SummarizeProgress();
		try {
			return Response.status(200).entity(summaryResult(ChatUtil.summarizeDocument(user, chatConfig, doc, fct, fcs, progress), progress)).build();
		}
		catch(IllegalStateException e) {
			return jsonError(422, e.getMessage());
		}
	}

	public static final int STATUS_BATCH_MAX = 200;

	/// Content-index status (embeddings / summary / PageIndex) for many objects in one call, so a list page asks once
	/// rather than three times per row. Body: [{"type": "data.note", "objectId": "..."}, ...] (max STATUS_BATCH_MAX).
	/// Response: {"<objectId>": {"embeddings": n, "summary": bool, "pageIndex": n}, ...}; an object the caller cannot
	/// read (or that does not exist) maps to null — the two are deliberately indistinguishable. Read-only; see
	/// ContentIndexUtil for what each value means (the summary is the CALLER's own summary note).
	@RolesAllowed({"user"})
	@POST
	@Path("/status")
	@Produces(MediaType.APPLICATION_JSON) @Consumes(MediaType.APPLICATION_JSON)
	public Response contentIndexStatus(String json, @Context HttpServletRequest request){
		BaseRecord user = ServiceUtil.getPrincipalUser(request);
		JsonNode arr;
		try {
			arr = new ObjectMapper().readTree(json == null ? "" : json);
		}
		catch(Exception e) {
			return jsonError(400, "Invalid request body: " + e.getMessage());
		}
		if(arr == null || !arr.isArray()) return jsonError(400, "Expected an array of {type, objectId}");
		if(arr.size() > STATUS_BATCH_MAX) return jsonError(400, "At most " + STATUS_BATCH_MAX + " objects per request");
		ObjectMapper om = new ObjectMapper();
		com.fasterxml.jackson.databind.node.ObjectNode out = om.createObjectNode();
		for(JsonNode it : arr) {
			String type = it.hasNonNull("type") ? it.get("type").asText() : null;
			String objectId = it.hasNonNull("objectId") ? it.get("objectId").asText() : null;
			if(type == null || objectId == null || !type.matches("[A-Za-z\\.]+") || !objectId.matches("[0-9A-Za-z\\-]+")) {
				return jsonError(400, "Each entry needs a valid type and objectId");
			}
			if(RecordFactory.getSchema(type) == null) {
				out.putNull(objectId);
				continue;
			}
			Map<String, Object> st = ContentIndexUtil.getStatus(user, type, objectId);
			if(st == null) out.putNull(objectId);
			else out.set(objectId, om.valueToTree(st));
		}
		return Response.status(200).entity(out.toString()).build();
	}

	/// Job/response body for a summary run. A cancelled run is a normal result; no summary (or the
	/// "[summary-pending]" placeholder written when the LLM produced nothing) is a failure.
	private static String summaryResult(BaseRecord summary, SummarizeProgress progress) {
		if(progress.isCancelled()) {
			return "{\"summarized\":false,\"cancelled\":true}";
		}
		Object text = (summary != null && summary.hasField(FieldNames.FIELD_TEXT)) ? summary.get(FieldNames.FIELD_TEXT) : null;
		if(summary == null || (text != null && text.toString().startsWith("[summary-pending]"))) {
			throw new IllegalStateException("Summarization produced no summary (no content, or the LLM returned nothing) — any previous summary was kept");
		}
		return "{\"summarized\":true,\"cancelled\":false,\"summaryObjectId\":\"" + summary.get(FieldNames.FIELD_OBJECT_ID) + "\"}";
	}
	
	@RolesAllowed({"user"})
	@POST
	@Path("/reference/{type:[A-Za-z\\.]+}/{objectId:[0-9A-Za-z\\-]+}/{count:[0-9]+}/{dist:[0-9\\.]+}/{distinct:(true|false)}")
	@Produces(MediaType.APPLICATION_JSON)
	public Response vectorReference(String statement, @PathParam("type") String type, @PathParam("objectId") String objectId, @PathParam("count") int count, @PathParam("dist") double dist, @PathParam("distinct") boolean distinct, @Context HttpServletRequest request, @Context HttpServletResponse response){
		BaseRecord user = ServiceUtil.getPrincipalUser(request);
		List<BaseRecord> vects = new ArrayList<>();
		BaseRecord rec = null;
		if(type.equals("null")) type = null;
		if(objectId.equals("null")) objectId = null;
		/// F1 (2026-12-25): a reference is required. With no reference this route used to search every
		/// vector row in every organization. 400 when missing; 404 (unchanged shape) when not found or denied.
		if(type == null || objectId == null) {
			return Response.status(400).entity("A reference type and objectId are required").build();
		}
		rec = IOSystem.getActiveContext().getAccessPoint().findByObjectId(user, type, objectId);
		if(rec == null) {
			return Response.status(404).build();
		}
		/// An explicit vector search: 503 when embedding is off (after the reference record's 404).
		ServerConfigUtil.requireEnabled(ServerConfigUtil.SERVER_EMBEDDING);
		long orgId = VectorUtil.getOrganizationId(user);
		VectorUtil vu = IOSystem.getActiveContext().getVectorUtil();
		if(type.equals(OlioModelNames.MODEL_CHAR_PERSON)) {
			vects.addAll(vu.find(orgId, rec, ModelNames.MODEL_DATA, new BaseRecord[0], new String[] {OlioModelNames.MODEL_VECTOR_CHAT_HISTORY}, statement, count, dist, distinct));
		}
		vects.addAll(vu.find(orgId, rec, type, statement, count, dist, distinct));
		List<BaseRecord> ovects = new ArrayList<>();
		/// Project out vault/key identifiers and the organization id: a caller needs the chunk, not storage internals.
		for(BaseRecord v : vu.sortAndLimit(vects, count)) {
			ovects.add(v.copyRecord(REFERENCE_RESULT_FIELDS));
		}
		logger.info("Found " + ovects.size() + " chunks");
		return Response.status(200).entity(JSONUtil.exportObject(ovects, RecordSerializerConfig.getFilteredModule())).build();
	}
	private static final String[] REFERENCE_RESULT_FIELDS = new String[] {
		FieldNames.FIELD_ID, FieldNames.FIELD_VECTOR_REFERENCE, FieldNames.FIELD_VECTOR_REFERENCE_TYPE,
		FieldNames.FIELD_SCORE, FieldNames.FIELD_CHUNK, FieldNames.FIELD_CONTENT
	};
	/*
	@RolesAllowed({"user"})
	@POST
	@Path("/meta")
	@Produces(MediaType.APPLICATION_JSON)
	public Response metaData(String statement, @Context HttpServletRequest request, @Context HttpServletResponse response){
		BaseRecord user = ServiceUtil.getPrincipalUser(request);
		return Response.status(200).entity(JSONUtil.exportObject(IOSystem.getActiveContext().getVectorUtil().getEmbedUtil().getMeta(statement))).build();
	}
	
	@GET
	@Path("/meta/{type:[A-Za-z\\.]+}/{objectId:[0-9A-Za-z\\-]+}/{count:[0-9]+}")
	@Produces(MediaType.APPLICATION_JSON)
	public Response metaReference(@PathParam("type") String type, @PathParam("objectId") String objectId, @PathParam("count") int count, @Context HttpServletRequest request, @Context HttpServletResponse response){
		BaseRecord user = ServiceUtil.getPrincipalUser(request);
		BaseRecord rec = IOSystem.getActiveContext().getAccessPoint().findByObjectId(user, type, objectId);
		if(rec == null) {
			return Response.status(404).build();
		}
		List<ToolResponse> trs = new ArrayList<>();
		
		
		VectorUtil vu = IOSystem.getActiveContext().getVectorUtil();

		String path = rec.get(FieldNames.FIELD_GROUP_PATH);
		if(rec.getSchema().equals(ModelNames.MODEL_DATA) && path != null && path.contains("/Chat")) {
			Query q = QueryUtil.createQuery(OlioModelNames.MODEL_VECTOR_CHAT_HISTORY, FieldNames.FIELD_ORGANIZATION_ID, user.get(FieldNames.FIELD_ORGANIZATION_ID));
			q.setRequestRange(0, count);
			q.field(FieldNames.FIELD_VECTOR_REFERENCE, rec);
			q.field(FieldNames.FIELD_VECTOR_REFERENCE_TYPE, rec.getSchema());
			q.planMost(false, Arrays.asList(new String[] {FieldNames.FIELD_EMBEDDING}));
			BaseRecord[] chunks = IOSystem.getActiveContext().getSearch().findRecords(q);

			for(BaseRecord vchunk : chunks) {
				BaseRecord chunk = RecordFactory.importRecord(ModelNames.MODEL_VECTOR_CHUNK, vchunk.get("content"));
				ToolResponse tr = vu.getEmbedUtil().getMeta(chunk.get("content"));
				trs.add(tr);
			}
		}
		

		if(type != null && type.equals(OlioModelNames.MODEL_CHAR_PERSON)) {
//			vects.addAll(vu.find(null, ModelNames.MODEL_DATA, new String[] {OlioModelNames.MODEL_VECTOR_CHAT_HISTORY}, statement, count, dist));
		}

		return Response.status(200).entity(JSONUtil.exportObject(trs)).build();
	}
	*/
}
