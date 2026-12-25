package org.cote.rest.services;

import java.util.ArrayList;
import java.util.List;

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

import jakarta.annotation.security.DeclareRoles;
import jakarta.annotation.security.RolesAllowed;
import jakarta.servlet.ServletContext;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.ws.rs.Consumes;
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
