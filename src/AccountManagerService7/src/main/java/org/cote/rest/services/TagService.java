package org.cote.rest.services;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.cote.accountmanager.exceptions.FactoryException;
import org.cote.accountmanager.exceptions.FieldException;
import org.cote.accountmanager.exceptions.IndexException;
import org.cote.accountmanager.exceptions.ModelNotFoundException;
import org.cote.accountmanager.exceptions.ReaderException;
import org.cote.accountmanager.exceptions.ValueException;
import org.cote.accountmanager.io.IOSystem;
import org.cote.accountmanager.io.Query;
import org.cote.accountmanager.io.QueryResult;
import org.cote.accountmanager.io.QueryUtil;
import org.cote.accountmanager.io.Queue;
import org.cote.accountmanager.io.db.StatementUtil;
import org.cote.accountmanager.record.BaseRecord;
import org.cote.accountmanager.record.LooseRecord;
import org.cote.accountmanager.record.RecordDeserializerConfig;
import org.cote.accountmanager.record.RecordFactory;
import org.cote.accountmanager.schema.FieldNames;
import org.cote.accountmanager.schema.ModelNames;
import org.cote.accountmanager.schema.type.ComparatorEnumType;
import org.cote.accountmanager.tools.ImageTagResponse;
import org.cote.accountmanager.tools.ImageTagUtil;
import org.cote.accountmanager.tools.TagResult;
import org.cote.accountmanager.util.BinaryUtil;
import org.cote.accountmanager.util.ByteModelUtil;
import org.cote.accountmanager.util.DocumentUtil;
import org.cote.accountmanager.util.JSONUtil;
import org.cote.accountmanager.util.ThumbnailUtil;
import org.cote.service.util.ServiceUtil;
import org.cote.accountmanager.util.ServerConfigUtil;

import jakarta.annotation.security.DeclareRoles;
import jakarta.annotation.security.RolesAllowed;
import jakarta.servlet.ServletContext;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.SecurityContext;

@DeclareRoles({"admin","user"})
@Path("/tag")
public class TagService {

	@Context
	ServletContext context;
	
	@Context
	SecurityContext securityCtx;
	
	private static final Logger logger = LogManager.getLogger(TagService.class);

	private BaseRecord getFullData(BaseRecord user, String model, String objectId, boolean bytes) {
		Query q = QueryUtil.createQuery(model, FieldNames.FIELD_OBJECT_ID, objectId);
		q.planMost(false);
		if(bytes) {
			q.getRequest().add(FieldNames.FIELD_BYTE_STORE);
		}
		/*
		q.setRequest(new String[] { FieldNames.FIELD_ID, FieldNames.FIELD_NAME, FieldNames.FIELD_OBJECT_ID,
				FieldNames.FIELD_URN, FieldNames.FIELD_CONTENT_TYPE, FieldNames.FIELD_GROUP_ID,
				FieldNames.FIELD_GROUP_PATH, FieldNames.FIELD_BYTE_STORE, FieldNames.FIELD_STREAM,
				FieldNames.FIELD_ORGANIZATION_ID, FieldNames.FIELD_OWNER_ID, FieldNames.FIELD_MODIFIED_DATE });
		*/
		return IOSystem.getActiveContext().getAccessPoint().find(user, q);
	}
	
	private ImageTagResponse getTagResponse(BaseRecord user, String objectId) {
		ImageTagResponse imageTagResponse = null;
		BaseRecord data = getFullData(user, "data.data", objectId, true);
		if (data != null && data.get(FieldNames.FIELD_CONTENT_TYPE) != null && ((String) data.get(FieldNames.FIELD_CONTENT_TYPE)).startsWith("image/")) {
			/// tag switch after the image is resolved as the caller (a missing/unreadable image keeps its 404),
			/// before the thumbnail write and the tagger call. Serves both GET /tag/{id} and /tag/apply/{id}.
			ServerConfigUtil.requireEnabled(ServerConfigUtil.SERVER_TAG);
			try {
				BaseRecord thumb = ThumbnailUtil.getCreateThumbnail(data,  768, 768);
				if (thumb == null) {
					logger.error("Thumbnail generation failed for: " + objectId);
					return null;
				}
				String tid = (String) thumb.get(FieldNames.FIELD_OBJECT_ID);
				thumb = getFullData(user, "data.thumbnail", tid, true);
				if (thumb == null) {
					logger.error("Thumbnail retrieval failed for: " + tid);
					return null;
				}

				String base64 = BinaryUtil.toBase64Str(ByteModelUtil.getValue(thumb));
				
				ImageTagUtil itu = new ImageTagUtil(ServerConfigUtil.getServerUrl(ServerConfigUtil.SERVER_TAG, context.getInitParameter("tag.server")));
				imageTagResponse = itu.tagImageBase64(base64);
				if (imageTagResponse != null) {
					// logger.info(JSONUtil.exportObject(imageTagResponse), referenceId, request, user, imageTagResponse, data, thumb, tid, base64, itu);
				}
				else {
					logger.error("Image tagging failed for: " + objectId);
				}
			} catch (IOException | InterruptedException | ValueException | FieldException | IndexException | ReaderException | FactoryException | ModelNotFoundException e) {
				logger.error(e);
			}
		}
		else {
			logger.error("Data not found or not an image: " + objectId);
		}
		return imageTagResponse;
	}
	
	@RolesAllowed({"admin","user"})
	@GET
	@Path("/{referenceId:[\\(\\)@%\\sa-zA-Z_0-9\\-\\.]+}")
	@Produces(MediaType.APPLICATION_JSON) @Consumes(MediaType.APPLICATION_JSON)
	public Response getImageTags(String json, @PathParam("referenceId") String referenceId, @Context HttpServletRequest request){
		logger.info("Get tags for " + referenceId);
		BaseRecord user = ServiceUtil.getPrincipalUser(request);
		ImageTagResponse imageTagResponse = getTagResponse(user, referenceId);
		return  Response.status((imageTagResponse != null ? 200 : 404)).entity(imageTagResponse != null ? JSONUtil.exportObject(imageTagResponse) : null).build();
	}
	
	@RolesAllowed({"admin","user"})
	@GET
	@Path("/apply/{referenceId:[\\(\\)@%\\sa-zA-Z_0-9\\-\\.]+}")
	@Produces(MediaType.APPLICATION_JSON) @Consumes(MediaType.APPLICATION_JSON)
	public Response applyImageTags(String json, @PathParam("referenceId") String referenceId, @Context HttpServletRequest request){
		logger.info("Apply tags to " + referenceId);
		BaseRecord user = ServiceUtil.getPrincipalUser(request);
		ImageTagResponse imageTagResponse = getTagResponse(user, referenceId);
		if(imageTagResponse != null) {
			BaseRecord data = getFullData(user, "data.data", referenceId, false);
			if(data.get(FieldNames.FIELD_DESCRIPTION) == null) {
				String captionStr = null;
				if (imageTagResponse.getCaptions() != null && imageTagResponse.getCaptions().size() >= 2) {
					captionStr = imageTagResponse.getCaptions().get(imageTagResponse.getCaptions().size() - 2);
				}
				if (captionStr != null) {
					data.setValue(FieldNames.FIELD_DESCRIPTION, captionStr);
				}
				Queue.queueUpdate(data, new String[] { FieldNames.FIELD_DESCRIPTION });
				Queue.processQueue(user);
			}
			for(TagResult tag : imageTagResponse.getTags()) {
				//BaseRecord tag = DocumentUtil.getCreateTag(user, tagName.getTag());
				//logger.info("Applying tag: " + tag.getTag());
				DocumentUtil.applyTag(user, tag.getTag(), "data.data", data, true);
			}
			// Auto-tag with character name if in a Characters path
			String groupPath = data.get(FieldNames.FIELD_GROUP_PATH);
			if(groupPath != null) {
				int charIdx = groupPath.indexOf("/Characters/");
				if(charIdx >= 0) {
					String afterChars = groupPath.substring(charIdx + "/Characters/".length());
					int slashIdx = afterChars.indexOf("/");
					String charName = slashIdx > 0 ? afterChars.substring(0, slashIdx) : afterChars;
					if(charName.length() > 0) {
						DocumentUtil.applyTag(user, charName, "data.data", data, true);
					}
				}
			}
		}
		return  Response.status((imageTagResponse != null ? 200 : 404)).entity(imageTagResponse != null ? JSONUtil.exportObject(imageTagResponse) : null).build();
	}

	/**
	 * Get or create the tag {@code {"name":..., "type":...}} in the right place for the object
	 * {@code {type}/{objectId}}: the Tags group of the world that object lives in, else {@code ~/Tags}
	 * ({@link DocumentUtil#getCreateContextTag}). Does NOT apply the membership — the caller does that via
	 * the authorization member route, as before. The object is resolved through {@code AccessPoint.find},
	 * so a caller who cannot read it gets 404 and no tag is created.
	 */
	@RolesAllowed({"admin","user"})
	@POST
	@Path("/resolve/{type:[A-Za-z\\.]+}/{objectId:[0-9A-Za-z\\-]+}")
	@Produces(MediaType.APPLICATION_JSON) @Consumes(MediaType.APPLICATION_JSON)
	public Response resolveTag(@PathParam("type") String type, @PathParam("objectId") String objectId, String json, @Context HttpServletRequest request) {
		BaseRecord user = ServiceUtil.getPrincipalUser(request);
		@SuppressWarnings("unchecked")
		java.util.Map<String, Object> body = (json != null) ? JSONUtil.importObject(json, java.util.Map.class) : null;
		String tagName = (body != null && body.get("name") != null) ? body.get("name").toString().trim() : null;
		String tagType = (body != null && body.get("type") != null) ? body.get("type").toString() : null;
		if(tagName == null || tagName.isEmpty() || tagType == null || tagType.isEmpty()) {
			return Response.status(400).entity("{\"error\":\"name and type are required\"}").build();
		}
		if(RecordFactory.getSchema(type) == null || RecordFactory.getSchema(tagType) == null) {
			return Response.status(400).entity("{\"error\":\"Unknown model type\"}").build();
		}
		Query q = QueryUtil.createQuery(type, FieldNames.FIELD_OBJECT_ID, objectId);
		q.setRequest(new String[] {FieldNames.FIELD_ID, FieldNames.FIELD_OBJECT_ID, FieldNames.FIELD_GROUP_ID, FieldNames.FIELD_GROUP_PATH, FieldNames.FIELD_ORGANIZATION_ID});
		BaseRecord target = IOSystem.getActiveContext().getAccessPoint().find(user, q);
		if(target == null) {
			return Response.status(404).entity(null).build();
		}
		BaseRecord tag = DocumentUtil.getCreateContextTag(user, tagName, tagType, target);
		return Response.status(tag != null ? 200 : 500).entity(tag != null ? tag.toFullString() : null).build();
	}

	/**
	 * Delete tags by objectId, each together with its membership rows ({@link DocumentUtil#deleteTag}).
	 * Body: a JSON array of {@code data.tag} objectIds. Each tag is found and deleted as the caller
	 * through PBAC; one that is unreadable or not deletable is reported in {@code failed} and left alone.
	 * Returns {@code {"deleted":n,"memberships":m,"failed":[objectId,...]}}.
	 */
	@RolesAllowed({"admin","user"})
	@POST
	@Path("/delete")
	@Produces(MediaType.APPLICATION_JSON) @Consumes(MediaType.APPLICATION_JSON)
	public Response deleteTags(String json, @Context HttpServletRequest request) {
		BaseRecord user = ServiceUtil.getPrincipalUser(request);
		String[] ids = (json != null) ? JSONUtil.importObject(json, String[].class) : null;
		if(ids == null) {
			return Response.status(400).entity("{\"error\":\"Expected a JSON array of tag objectIds\"}").build();
		}
		int deleted = 0;
		int memberships = 0;
		List<String> failed = new ArrayList<>();
		for(String oid : ids) {
			if(oid == null || oid.isBlank()) {
				continue;
			}
			Query q = QueryUtil.createQuery(ModelNames.MODEL_TAG, FieldNames.FIELD_OBJECT_ID, oid);
			q.setRequest(new String[] {FieldNames.FIELD_ID, FieldNames.FIELD_OBJECT_ID, FieldNames.FIELD_GROUP_ID, FieldNames.FIELD_ORGANIZATION_ID});
			BaseRecord tag = IOSystem.getActiveContext().getAccessPoint().find(user, q);
			int removed = (tag != null) ? DocumentUtil.deleteTag(user, tag) : -1;
			if(removed < 0) {
				failed.add(oid);
			}
			else {
				deleted++;
				memberships += removed;
			}
		}
		java.util.Map<String, Object> out = new java.util.LinkedHashMap<>();
		out.put("deleted", deleted);
		out.put("memberships", memberships);
		out.put("failed", failed);
		return Response.status(200).entity(JSONUtil.exportObject(out)).build();
	}

	/**
	 * Search for objects matching ALL of the provided tags.
	 */
	@RolesAllowed({"admin","user"})
	@POST
	@Path("/search/{type:[A-Za-z\\.]+}")
	@Produces(MediaType.APPLICATION_JSON) @Consumes(MediaType.APPLICATION_JSON)
	public Response searchByTags(@PathParam("type") String type, String json, @Context HttpServletRequest request) {
		BaseRecord user = ServiceUtil.getPrincipalUser(request);
		Query query = buildTagQuery(type, json, true);
		if (query == null) {
			return Response.status(400).entity(null).build();
		}
		QueryResult result = IOSystem.getActiveContext().getAccessPoint().list(user, query);
		return Response.status(200).entity(result != null ? result.toFullString() : null).build();
	}

	/**
	 * Count objects matching ALL of the provided tags.
	 */
	@RolesAllowed({"admin","user"})
	@POST
	@Path("/search/{type:[A-Za-z\\.]+}/count")
	@Produces(MediaType.APPLICATION_JSON) @Consumes(MediaType.APPLICATION_JSON)
	public Response countByTags(@PathParam("type") String type, String json, @Context HttpServletRequest request) {
		BaseRecord user = ServiceUtil.getPrincipalUser(request);
		Query query = buildTagQuery(type, json, true);
		if (query == null) {
			return Response.status(400).entity(null).build();
		}
		int count = IOSystem.getActiveContext().getAccessPoint().count(user, query);
		return Response.status(200).entity(count).build();
	}

	/**
	 * Search for objects matching ANY of the provided tags.
	 */
	@RolesAllowed({"admin","user"})
	@POST
	@Path("/search/{type:[A-Za-z\\.]+}/any")
	@Produces(MediaType.APPLICATION_JSON) @Consumes(MediaType.APPLICATION_JSON)
	public Response searchByAnyTags(@PathParam("type") String type, String json, @Context HttpServletRequest request) {
		BaseRecord user = ServiceUtil.getPrincipalUser(request);
		Query query = buildTagQuery(type, json, false);
		if (query == null) {
			return Response.status(400).entity(null).build();
		}
		QueryResult result = IOSystem.getActiveContext().getAccessPoint().list(user, query);
		return Response.status(200).entity(result != null ? result.toFullString() : null).build();
	}

	/**
	 * Count objects matching ANY of the provided tags.
	 */
	@RolesAllowed({"admin","user"})
	@POST
	@Path("/search/{type:[A-Za-z\\.]+}/any/count")
	@Produces(MediaType.APPLICATION_JSON) @Consumes(MediaType.APPLICATION_JSON)
	public Response countByAnyTags(@PathParam("type") String type, String json, @Context HttpServletRequest request) {
		BaseRecord user = ServiceUtil.getPrincipalUser(request);
		Query query = buildTagQuery(type, json, false);
		if (query == null) {
			return Response.status(400).entity(null).build();
		}
		int count = IOSystem.getActiveContext().getAccessPoint().count(user, query);
		return Response.status(200).entity(count).build();
	}

	private Query buildTagQuery(String type, String json, boolean matchAll) {
		BaseRecord[] tags = JSONUtil.importObject(json, LooseRecord[].class, RecordDeserializerConfig.getFilteredModule());
		if (tags == null || tags.length == 0) {
			return null;
		}

		List<String> tagIds = new ArrayList<>();
		for (BaseRecord tag : tags) {
			Long tagId = tag.get(FieldNames.FIELD_ID);
			if (tagId != null && tagId > 0) {
				tagIds.add(tagId.toString());
			}
		}
		if (tagIds.isEmpty()) {
			return null;
		}

		Query query = QueryUtil.createQuery(type);
		Query partQuery = QueryUtil.createParticipationQuery(null, null, null, null, null);
		partQuery.field(FieldNames.FIELD_PARTICIPATION_ID, ComparatorEnumType.IN, String.join(",", tagIds));
		partQuery.field(FieldNames.FIELD_PARTICIPATION_MODEL, ModelNames.MODEL_TAG);
		partQuery.field(FieldNames.FIELD_PARTICIPANT_MODEL, type);
		try {
			partQuery.set(FieldNames.FIELD_JOIN_KEY, FieldNames.FIELD_PARTICIPANT_ID);
			List<BaseRecord> joins = query.get(FieldNames.FIELD_JOINS);
			joins.add(partQuery);
			query.set(FieldNames.FIELD_GROUP_CLAUSE, StatementUtil.getAlias(query) + "." + FieldNames.FIELD_ID);
			if (matchAll) {
				query.set(FieldNames.FIELD_HAVING_CLAUSE, "COUNT(DISTINCT " + StatementUtil.getAlias(partQuery) + "." + FieldNames.FIELD_PARTICIPATION_ID + ") = " + tagIds.size());
			}
		} catch (FieldException | ValueException | ModelNotFoundException e) {
			logger.error(e);
			return null;
		}
		return query;
	}
}
