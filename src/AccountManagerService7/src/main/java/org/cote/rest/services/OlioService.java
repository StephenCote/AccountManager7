package org.cote.rest.services;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.stream.Collectors;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.cote.accountmanager.exceptions.FactoryException;
import org.cote.accountmanager.exceptions.FieldException;
import org.cote.accountmanager.exceptions.ModelNotFoundException;
import org.cote.accountmanager.exceptions.ReaderException;
import org.cote.accountmanager.exceptions.ValueException;
import org.cote.accountmanager.factory.Factory;
import org.cote.accountmanager.io.IOSystem;
import org.cote.accountmanager.io.Query;
import org.cote.accountmanager.io.QueryUtil;
import org.cote.accountmanager.olio.ApparelUtil;
import org.cote.accountmanager.olio.CharacterUtil;
import org.cote.accountmanager.olio.EthnicityEnumType;
import org.cote.accountmanager.olio.NarrativeUtil;
import org.cote.accountmanager.olio.OlioContext;
import org.cote.accountmanager.olio.OlioContextUtil;
import org.cote.accountmanager.olio.OlioException;
import org.cote.accountmanager.olio.illustration.IllustrationModelPolicy;
import org.cote.accountmanager.olio.picturebook.PbModelPolicy;
import org.cote.accountmanager.olio.picturebook.PbOlioContextUtil;
import org.cote.accountmanager.olio.picturebook.PbSeriesUtil;
import org.cote.accountmanager.olio.OlioUtil;
import org.cote.accountmanager.olio.PersonalityProfile;
import org.cote.accountmanager.olio.ProfileComparison;
import org.cote.accountmanager.olio.ProfileUtil;
import org.cote.accountmanager.olio.StatisticsUtil;
import org.cote.accountmanager.olio.schema.OlioFieldNames;
import org.cote.accountmanager.olio.schema.OlioModelNames;
import org.cote.accountmanager.olio.sd.SDAPIEnumType;
import org.cote.accountmanager.olio.sd.SDUtil;
import org.cote.accountmanager.record.BaseRecord;
import org.cote.accountmanager.record.LooseRecord;
import org.cote.accountmanager.record.RecordDeserializerConfig;
import org.cote.accountmanager.record.RecordFactory;
import org.cote.accountmanager.schema.FieldNames;
import org.cote.accountmanager.schema.ModelNames;
import org.cote.accountmanager.schema.type.PbModelTaskEnumType;
import org.cote.accountmanager.util.ByteModelUtil;
import org.cote.accountmanager.util.JSONUtil;
import org.cote.service.util.ServiceUtil;
import org.cote.accountmanager.util.ServerConfigUtil;

import jakarta.annotation.security.DeclareRoles;
import jakarta.annotation.security.RolesAllowed;
import jakarta.servlet.ServletContext;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.cote.accountmanager.olio.WorldUtil;
import org.cote.accountmanager.olio.picturebook.PictureBookUtil;
import org.cote.accountmanager.olio.picturebook.PictureBookException;

import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

@DeclareRoles({"admin","user"})
@Path("/olio")
public class OlioService {

	private static final Logger logger = LogManager.getLogger(OlioService.class);
	
	@Context
	ServletContext context;
	
	/**
	 * Resolve the Olio context for the acting user.
	 * <p>
	 * When {@code universeObjectId} and {@code worldObjectId} are both present as URL query
	 * parameters (Phase 1b), the call is routed to the book-world context identified by those IDs.
	 * When absent, the default grid context ({@link OlioContextUtil#getOlioContext}) is used so that
	 * all pre-Phase-1b callers continue to work without modification.
	 */
	private OlioContext resolveOlioContext(BaseRecord user, HttpServletRequest request) {
		String uOid = request.getParameter("universeObjectId");
		String wOid = request.getParameter("worldObjectId");
		String dataPath = context.getInitParameter("datagen.path");
		if (uOid != null && !uOid.isEmpty() && wOid != null && !wOid.isEmpty()) {
			try {
				return PbOlioContextUtil.getBookContextByIds(user, null, uOid, wOid);
			} catch (OlioException e) {
				/// Graceful degradation: an invalid/stale worldObjectId returns the default grid context
				/// rather than 404-ing the endpoint. This allows pre-book-context UI calls to succeed.
				/// If strict enforcement is needed, change to throw new WebApplicationException(404) here.
				logger.warn("Failed to resolve book context by IDs ({}), falling back to default: {}",
						wOid, e.getMessage());
			}
		}
		return OlioContextUtil.getOlioContext(user, dataPath);
	}

	@RolesAllowed({"user"})
	@GET
	@Path("/{type:[A-Za-z\\.]+}/{objectId:[0-9A-Za-z\\-]+}/narrate")
	@Produces(MediaType.APPLICATION_JSON)
	public Response narrateCharacter(@PathParam("type") String type, @PathParam("objectId") String objectId, @Context HttpServletRequest request, @Context HttpServletResponse response){
		BaseRecord user = ServiceUtil.getPrincipalUser(request);
		/// Need to clear all the caches because the narrative will get loaded in the population lists
		///
		CacheService.clearCaches();
		OlioContext octx = resolveOlioContext(user, request);
		Query q = QueryUtil.createQuery(OlioModelNames.MODEL_CHAR_PERSON, FieldNames.FIELD_OBJECT_ID, objectId);
		//q.setRequest(new String[] {FieldNames.FIELD_ID, FieldNames.FIELD_GROUP_ID, "narrative"});
		q.planMost(true);
		BaseRecord a1 = IOSystem.getActiveContext().getAccessPoint().find(user, q);
		BaseRecord n1 = null;
		if(a1 != null) {
			List<BaseRecord> nl = NarrativeUtil.getCreateNarrative(octx, Arrays.asList(new BaseRecord[] {a1}), "random");
			if(nl.size() > 0) {
				n1 = nl.get(0);
			}
			else {
				logger.warn("Narrative not found for " + objectId);
			}
		
		}
		else {
			logger.warn("Not found: " + objectId);
		}
		return Response.status((n1 != null ? 200 : 404)).entity((n1 != null ? n1.toFullString() : null)).build();
	}
	
	@RolesAllowed({"user"})
	@GET
	@Path("/randomImageConfig")
	@Produces(MediaType.APPLICATION_JSON)
	public Response randomImageConfig(@Context HttpServletRequest request, @Context HttpServletResponse response){
		BaseRecord sdConfig = SDUtil.randomSDConfig();
		sdConfig.setValue("imageSetting", NarrativeUtil.getRandomSetting());
		sdConfig.setValue("imageAction", NarrativeUtil.randomVerb());
		return Response.status(200).entity(sdConfig.toFullString()).build();
	}

	@RolesAllowed({"user"})
	@GET
	@Path("/sdModels")
	@Produces(MediaType.APPLICATION_JSON)
	public Response listSDModels(@Context HttpServletRequest request, @Context HttpServletResponse response){
		/// No record to resolve: the role check is the authorization, so the sd switch is the first statement.
		ServerConfigUtil.requireEnabled(ServerConfigUtil.SERVER_SD);
		SDUtil sdu = new SDUtil(
			SDAPIEnumType.valueOf(context.getInitParameter("sd.server.apiType")),
			ServerConfigUtil.getServerUrl(ServerConfigUtil.SERVER_SD, context.getInitParameter("sd.server"))
		);
		java.util.List<String> models = sdu.listModels();
		return Response.status(200).entity(JSONUtil.exportObject(models)).build();
	}

	@RolesAllowed({"admin", "user"})
	@GET
	@Path("/sdLoras")
	@Produces(MediaType.APPLICATION_JSON)
	public Response listSDLoras(@Context HttpServletRequest request, @Context HttpServletResponse response){
		ServerConfigUtil.requireEnabled(ServerConfigUtil.SERVER_SD);
		SDUtil sdu = new SDUtil(
			SDAPIEnumType.valueOf(context.getInitParameter("sd.server.apiType")),
			ServerConfigUtil.getServerUrl(ServerConfigUtil.SERVER_SD, context.getInitParameter("sd.server"))
		);
		java.util.List<String> loras = sdu.listLoras();
		return Response.status(200).entity(JSONUtil.exportObject(loras)).build();
	}

	@RolesAllowed({"user"})
	@POST
	@Path("/{type:[A-Za-z\\.]+}/{objectId:[0-9A-Za-z\\-]+}/reimage")
	@Produces(MediaType.APPLICATION_JSON)
	public Response reimageWithConfig(String json, @PathParam("type") String type, @PathParam("objectId") String objectId, @Context HttpServletRequest request, @Context HttpServletResponse response){
		BaseRecord user = ServiceUtil.getPrincipalUser(request);
		BaseRecord imp = JSONUtil.importObject(json,  LooseRecord.class, RecordDeserializerConfig.getFilteredModule());
		if(imp == null) {
			logger.error("Invalid config");
			return Response.status(200).entity(null).build();
		}
		if(imp.get("refinerModel") == null) {
			imp.setValue("refinerModel", context.getInitParameter("sd.refinerModel"));
		}
		/// P2-3 one model policy (V3 §16): the checkpoint is resolved per task by PbModelPolicy against
		/// the renderer's inventory, with the client's explicit `model` as the override tier. Captured
		/// once, before any application rewrites imp.model, so the second task's override is still the
		/// client's request and not the first task's pick.
		String clientModel = IllustrationModelPolicy.currentModel(imp, PbModelTaskEnumType.PORTRAIT);

		SDUtil sdu = new SDUtil(SDAPIEnumType.valueOf(context.getInitParameter("sd.server.apiType")), ServerConfigUtil.getServerUrl(ServerConfigUtil.SERVER_SD, context.getInitParameter("sd.server")));
		sdu.setDeferRemote(Boolean.parseBoolean(context.getInitParameter("task.defer.remote")));
		sdu.setImageAccessUser(user);

		if(type.equals(ModelNames.MODEL_DATA)) {
			Query q = QueryUtil.createQuery(ModelNames.MODEL_DATA, FieldNames.FIELD_OBJECT_ID, objectId);
			q.planMost(true);
			BaseRecord sourceData = IOSystem.getActiveContext().getAccessPoint().find(user, q);
			if(sourceData == null) {
				logger.error("Data record not found: " + objectId);
				return Response.status(404).entity(null).build();
			}
			/// sd switch after the 404, before the model policy (which reads the SwarmUI inventory) and the render.
			ServerConfigUtil.requireEnabled(ServerConfigUtil.SERVER_SD);
			PbModelPolicy.applyWithoutBook(PbModelTaskEnumType.LOCATION, imp, clientModel, sdu.getApiType(), sdu.getServer(), false);
			String groupPath = sourceData.get(FieldNames.FIELD_GROUP_PATH);
			if(groupPath == null) {
				long groupId = sourceData.get(FieldNames.FIELD_GROUP_ID);
				if(groupId > 0L) {
					try {
						BaseRecord grp = IOSystem.getActiveContext().getReader().read(ModelNames.MODEL_GROUP, groupId);
						if(grp != null) {
							groupPath = grp.get(FieldNames.FIELD_PATH);
						}
					} catch(ReaderException e) {
						logger.error(e);
					}
				}
			}
			String name = sourceData.get(FieldNames.FIELD_NAME);
			List<BaseRecord> images = sdu.createImage(user, groupPath, imp, name, 1, imp.get("hires"), imp.get("seed"));
			if(images.size() > 0) {
				return Response.status(200).entity(images.get(0).toFullString()).build();
			}
			return Response.status(200).entity(null).build();
		}

		/// The character is resolved FIRST (moved up from below the landscape block) so a missing or unreadable
		/// character is a 404 before the sd switch and before any landscape render.
		Query q = QueryUtil.createQuery(OlioModelNames.MODEL_CHAR_PERSON, FieldNames.FIELD_OBJECT_ID, objectId);
		q.planMost(true);
		BaseRecord a1 = IOSystem.getActiveContext().getAccessPoint().find(user, q);
		if(a1 == null) {
			return Response.status(404).entity("{\"error\":\"Character not found or not readable\"}").build();
		}
		ServerConfigUtil.requireEnabled(ServerConfigUtil.SERVER_SD);

		/// If landscapeSetting is provided and no referenceImageId exists,
		/// generate or retrieve a cached landscape to use as the image reference.
		String landscapeSetting = imp.get("landscapeSetting");
		String existingRefId = imp.get("referenceImageId");
		if (landscapeSetting != null && !landscapeSetting.isBlank() && (existingRefId == null || existingRefId.isBlank())) {
			PbModelPolicy.applyWithoutBook(PbModelTaskEnumType.LOCATION, imp, clientModel, sdu.getApiType(), sdu.getServer(), false);
			String landscapeRefId = getOrCreateSettingLandscape(user, sdu, landscapeSetting, imp);
			if (landscapeRefId != null) {
				imp.setValue("referenceImageId", landscapeRefId);
				if (imp.get("denoisingStrength") == null) {
					imp.setValue("denoisingStrength", 0.85);
				}
				logger.info("reimageWithConfig: Using landscape reference " + landscapeRefId + " for setting: " + landscapeSetting);
			}
		}

		OlioContext octx = resolveOlioContext(user, request);
		String verb = imp.get("imageAction");
		String bodyStyle = imp.get("bodyStyle");
		String setting = imp.get("imageSetting");
		/// Prefer the context of the BOOK THIS CHARACTER BELONGS TO, taken from the charPerson
		/// itself (SDUtil.ATTR_IMAGE_GALLERY_PATH). Without this the request resolves the
		/// DEFAULT grid context whenever it carries no universe/world ids, and then the two
		/// halves disagree: resolveCharacterImagePath writes into the BOOK's gallery (it
		/// prefers the attribute) while the grant below applies the DEFAULT world's role pair —
		/// so the images land somewhere the book's own Writer role cannot read. Measured
		/// 2026-09-14: .../the-big-way-out-pdf/Gallery/Characters/Darby had no entitlements at
		/// all while its parent Gallery carried the book pair.
		///
		/// getCreateBookContext requires the caller to already hold that book's Writer/Admin
		/// role, so this narrows authorization to the right book rather than widening it; a
		/// non-book character or an unentitled caller simply keeps the resolved context.
		OlioContext bookCtx = PbOlioContextUtil.resolveOwningBookContext(user,
			context.getInitParameter("datagen.path"), a1, octx);
		OlioContext genCtx = (bookCtx != null ? bookCtx : octx);
		PbModelPolicy.applyWithoutBook(PbModelTaskEnumType.PORTRAIT, imp, clientModel, sdu.getApiType(), sdu.getServer(), false);
		sdu.generateSDImages(genCtx, Arrays.asList(a1), imp, setting, bodyStyle, (verb != null && verb.length() > 0 ? verb : null), 1, false, imp.get("hires"), imp.get("seed"));
		genCtx.scanNestedGroups(genCtx.getWorld(), OlioFieldNames.FIELD_GALLERY, true);
		BaseRecord oi = a1.get("profile.portrait");
		if (oi == null) {
			logger.warn("reimageWithConfig: portrait is null after generation for " + objectId);
			return Response.status(200).entity("{}").build();
		}

		return Response.status(200).entity(oi.toFullString()).build();
	}
	
	
	// GET reimage/{hires} endpoint removed — use POST /{type}/{objectId}/reimage with full SD config body instead

	@RolesAllowed({"user"})
	@POST
	@Path("/apparel/{objectId:[0-9A-Za-z\\-]+}/reimage")
	@Produces(MediaType.APPLICATION_JSON)
	public Response reimageApparel(String json, @PathParam("objectId") String objectId, @Context HttpServletRequest request, @Context HttpServletResponse response){
		BaseRecord user = ServiceUtil.getPrincipalUser(request);

		// Parse the client's config into a real olio.sdConfig-shaped record — mirrors
		// reimageWithConfig (KI-29) instead of discarding everything but hires/seed.
		BaseRecord imp = JSONUtil.importObject(json, LooseRecord.class, RecordDeserializerConfig.getFilteredModule());
		if(imp == null) {
			logger.error("Failed to parse reimage config");
			return Response.status(400).entity("{\"error\":\"Invalid JSON\"}").build();
		}
		if(imp.get("refinerModel") == null) {
			imp.setValue("refinerModel", context.getInitParameter("sd.refinerModel"));
		}

		SDUtil sdu = new SDUtil(SDAPIEnumType.valueOf(context.getInitParameter("sd.server.apiType")), ServerConfigUtil.getServerUrl(ServerConfigUtil.SERVER_SD, context.getInitParameter("sd.server")));
		sdu.setDeferRemote(Boolean.parseBoolean(context.getInitParameter("task.defer.remote")));
		sdu.setImageAccessUser(user);

		Query q = QueryUtil.createQuery(OlioModelNames.MODEL_APPAREL, FieldNames.FIELD_OBJECT_ID, objectId);
		q.planMost(true);
		BaseRecord apparel = IOSystem.getActiveContext().getAccessPoint().find(user, q);
		if(apparel == null) {
			logger.error("Apparel record not found: " + objectId);
			return Response.status(404).entity(null).build();
		}
		List<BaseRecord> wearables = apparel.get(OlioFieldNames.FIELD_WEARABLES);
		if(wearables == null || wearables.isEmpty()) {
			logger.error("Apparel has no wearables: " + objectId);
			return Response.status(400).entity("{\"error\":\"Apparel has no wearables\"}").build();
		}
		/// sd switch after the 404 / 400, before the model policy (moved below the lookup) and the render.
		ServerConfigUtil.requireEnabled(ServerConfigUtil.SERVER_SD);
		/// P2-3 one model policy: mannequin renders are PORTRAIT-task; the client's explicit model is the override.
		PbModelPolicy.applyWithoutBook(PbModelTaskEnumType.PORTRAIT, imp,
			IllustrationModelPolicy.currentModel(imp, PbModelTaskEnumType.PORTRAIT), sdu.getApiType(), sdu.getServer(), false);

		String apparelName = apparel.get(FieldNames.FIELD_NAME);
		String groupPath = "~/Gallery/Apparel/" + apparelName;

		boolean hires = Boolean.TRUE.equals(imp.get("hires"));
		Object seedObj = imp.get("seed");
		long seed = (seedObj instanceof Number ? ((Number)seedObj).longValue() : -1L);

		List<BaseRecord> images;
		try {
			images = sdu.generateMannequinImages(user, groupPath, apparel, imp, hires, seed);
		} catch (FieldException | ValueException | ModelNotFoundException e) {
			logger.error("Failed to apply reimage config to apparel " + objectId + ": " + e.getMessage(), e);
			return Response.status(500).entity("{\"error\":\"Invalid reimage configuration: " + e.getMessage() + "\"}").build();
		}

		if(images.isEmpty()) {
			return Response.status(200).entity("[]").build();
		}

		// Return all generated images as JSON array
		StringBuilder sb = new StringBuilder("[");
		for(int i = 0; i < images.size(); i++) {
			if(i > 0) sb.append(",");
			sb.append(images.get(i).toFullString());
		}
		sb.append("]");

		return Response.status(200).entity(sb.toString()).build();
	}

	@RolesAllowed({"user"})
	@GET
	@Path("/roll")
	@Produces(MediaType.APPLICATION_JSON)
	public Response rollCharacter(@Context HttpServletRequest request, @Context HttpServletResponse response){
		BaseRecord user = ServiceUtil.getPrincipalUser(request);
		BaseRecord a1 = rollCharacter(user, (Math.random() <= 0.5 ? "male" : "female"), request);
		return Response.status((a1 != null ? 200 : 404)).entity((a1 != null ? a1.toFullString() : null)).build();
	}

	@RolesAllowed({"user"})
	@GET
	@Path("/roll/{gender:[a-z]+}")
	@Produces(MediaType.APPLICATION_JSON)
	public Response rollCharacterGender(@PathParam("gender") String gen, @Context HttpServletRequest request, @Context HttpServletResponse response){
		BaseRecord user = ServiceUtil.getPrincipalUser(request);
		String gender = gen;
		if(!gender.equals("male") && !gender.equals("female")) {
			gender = "male";
		}
		BaseRecord a1 = rollCharacter(user, gender, request);
		return Response.status((a1 != null ? 200 : 404)).entity((a1 != null ? a1.toFullString() : null)).build();
	}

	private BaseRecord rollCharacter(BaseRecord user, String gender, HttpServletRequest request) {
		Factory f = IOSystem.getActiveContext().getFactory();
		OlioContext octx = resolveOlioContext(user, request);
		BaseRecord world = octx.getWorld();
		BaseRecord parWorld = world.get(OlioFieldNames.FIELD_BASIS);
		if(parWorld == null) {
			logger.error("A basis world is required");
			return null;
		}

		BaseRecord namesDir = parWorld.get(OlioFieldNames.FIELD_NAMES);
		BaseRecord surDir = parWorld.get(OlioFieldNames.FIELD_SURNAMES);
		
		Query fnq = QueryUtil.createQuery(ModelNames.MODEL_WORD, FieldNames.FIELD_GROUP_ID, namesDir.get(FieldNames.FIELD_ID));
		fnq.field(FieldNames.FIELD_GENDER, gender.substring(0, 1).toUpperCase());
		String firstName = OlioUtil.randomSelectionName(user, fnq);
		String middleName = OlioUtil.randomSelectionName(user, fnq);
		String lastName = OlioUtil.randomSelectionName(user, QueryUtil.createQuery(ModelNames.MODEL_CENSUS_WORD, FieldNames.FIELD_GROUP_ID, surDir.get(FieldNames.FIELD_ID)));	

		BaseRecord a1 = null;
		try{
			a1 = f.newInstance(OlioModelNames.MODEL_CHAR_PERSON, user, null, null);
		
			a1.set(FieldNames.FIELD_FIRST_NAME, firstName);
			a1.set(FieldNames.FIELD_MIDDLE_NAME, middleName);
			a1.set(FieldNames.FIELD_LAST_NAME, lastName);
			a1.set(FieldNames.FIELD_NAME, firstName + " " + middleName + " " + lastName);

			a1.set(FieldNames.FIELD_GENDER, gender);
			a1.set("age", (new Random()).nextInt(7, 70));
			a1.set("alignment", OlioUtil.getRandomAlignment());
			
			StatisticsUtil.rollStatistics(a1.get(OlioFieldNames.FIELD_STATISTICS), (int)a1.get("age"));
			ProfileUtil.rollPersonality(a1.get(FieldNames.FIELD_PERSONALITY));
			a1.set(OlioFieldNames.FIELD_RACE, CharacterUtil.randomRaceType().stream().map(k -> k.toString()).collect(Collectors.toList()));
			a1.set("ethnicity", Arrays.asList(new String[] {EthnicityEnumType.ZERO.toString()}));
			CharacterUtil.setStyleByRace(null, a1);
			List<BaseRecord> apps = a1.get("store.apparel");
			BaseRecord app = ApparelUtil.randomApparel(null, a1);
			app.set(FieldNames.FIELD_NAME, "Primary Apparel");
			app.set(OlioFieldNames.FIELD_IN_USE, true);
			List<BaseRecord> wears = app.get(OlioFieldNames.FIELD_WEARABLES);
			wears.forEach(w -> {
				w.setValue(OlioFieldNames.FIELD_IN_USE, true);
			});
			apps.add(app);
		}
		catch(ModelNotFoundException | FieldException | ValueException | FactoryException e) {
			logger.error(e);
		}
		return a1;
	}

	@RolesAllowed({"user"})
	@GET
	@Path("/profile/{objectId:[0-9A-Za-z\\-]+}")
	@Produces(MediaType.APPLICATION_JSON)
	public Response personalityProfile(@PathParam("objectId") String objectId, @Context HttpServletRequest request){
		BaseRecord user = ServiceUtil.getPrincipalUser(request);
		OlioContext octx = resolveOlioContext(user, request);
		Query q = QueryUtil.createQuery(OlioModelNames.MODEL_CHAR_PERSON, FieldNames.FIELD_OBJECT_ID, objectId);
		q.planMost(true);
		BaseRecord person = IOSystem.getActiveContext().getAccessPoint().find(user, q);
		if(person == null){
			return Response.status(404).entity(null).build();
		}
		PersonalityProfile prof = ProfileUtil.getProfile(octx, person);
		return Response.status(200).entity(JSONUtil.exportObject(prof)).build();
	}

	@RolesAllowed({"user"})
	@GET
	@Path("/compare/{objectId1:[0-9A-Za-z\\-]+}/{objectId2:[0-9A-Za-z\\-]+}")
	@Produces(MediaType.APPLICATION_JSON)
	public Response profileComparison(@PathParam("objectId1") String objectId1, @PathParam("objectId2") String objectId2, @Context HttpServletRequest request){
		BaseRecord user = ServiceUtil.getPrincipalUser(request);
		OlioContext octx = resolveOlioContext(user, request);
		Query q1 = QueryUtil.createQuery(OlioModelNames.MODEL_CHAR_PERSON, FieldNames.FIELD_OBJECT_ID, objectId1);
		q1.planMost(true);
		BaseRecord person1 = IOSystem.getActiveContext().getAccessPoint().find(user, q1);
		Query q2 = QueryUtil.createQuery(OlioModelNames.MODEL_CHAR_PERSON, FieldNames.FIELD_OBJECT_ID, objectId2);
		q2.planMost(true);
		BaseRecord person2 = IOSystem.getActiveContext().getAccessPoint().find(user, q2);
		if(person1 == null || person2 == null){
			return Response.status(404).entity(null).build();
		}
		PersonalityProfile prof1 = ProfileUtil.getProfile(octx, person1);
		PersonalityProfile prof2 = ProfileUtil.getProfile(octx, person2);
		ProfileComparison comp = new ProfileComparison(octx, prof1, prof2);
		return Response.status(200).entity(JSONUtil.exportObject(comp)).build();
	}

	/// Generate a landscape image for a location (cell or parent location).
	/// Returns existing image if found, or generates a new one.
	@RolesAllowed({"user"})
	@POST
	@Path("/landscape/{locationId:[0-9A-Za-z\\-]+}/reimage")
	@Produces(MediaType.APPLICATION_JSON)
	public Response reimageLandscape(String json, @PathParam("locationId") String locationId, @Context HttpServletRequest request) {
		BaseRecord user = ServiceUtil.getPrincipalUser(request);
		BaseRecord imp = JSONUtil.importObject(json, LooseRecord.class, RecordDeserializerConfig.getFilteredModule());
		try {
			if(imp == null) {
				imp = RecordFactory.newInstance(ModelNames.MODEL_MODEL);
			}
			if(imp.get("refinerModel") == null) {
				imp.setValue("refinerModel", context.getInitParameter("sd.refinerModel"));
			}
		} catch(Exception e) {
			logger.error("Error preparing config: " + e.getMessage());
			return Response.status(500).entity("{\"error\":\"Configuration error\"}").build();
		}

		SDUtil sdu = new SDUtil(SDAPIEnumType.valueOf(context.getInitParameter("sd.server.apiType")), ServerConfigUtil.getServerUrl(ServerConfigUtil.SERVER_SD, context.getInitParameter("sd.server")));

		// Try to find location as geoLocation or location model
		Query q = QueryUtil.createQuery(OlioModelNames.MODEL_GEO_LOCATION, FieldNames.FIELD_OBJECT_ID, locationId);
		q.planMost(true);
		BaseRecord location = IOSystem.getActiveContext().getAccessPoint().find(user, q);

		if(location == null) {
			logger.error("Location not found: " + locationId);
			return Response.status(404).entity("{\"error\":\"Location not found\"}").build();
		}
		/// sd switch after the 404, before the model policy (moved below the lookup) and the render.
		ServerConfigUtil.requireEnabled(ServerConfigUtil.SERVER_SD);
		/// P2-3 one model policy: a landscape is LOCATION-task; the client's explicit model is the override.
		PbModelPolicy.applyWithoutBook(PbModelTaskEnumType.LOCATION, imp,
			IllustrationModelPolicy.currentModel(imp, PbModelTaskEnumType.LOCATION), sdu.getApiType(), sdu.getServer(), false);

		// Get adjacent terrain types if this is a cell
		java.util.Set<String> adjacentTerrains = new java.util.HashSet<>();
		String mainTerrain = location.get(FieldNames.FIELD_TERRAIN_TYPE);
		if(mainTerrain != null) {
			adjacentTerrains.add(mainTerrain);
		}

		// Try to get adjacent cells for terrain variety
		// This would require more context about the location's position
		// For now, we'll use what's available from the location itself

		String locName = location.get(FieldNames.FIELD_NAME);
		if(locName == null) locName = "Landscape";
		String groupPath = "~/Gallery/Landscapes/" + locName;

		boolean hires = imp.get("hires") != null ? (Boolean)imp.get("hires") : false;
		long seed = imp.get("seed") != null ? ((Number)imp.get("seed")).longValue() : -1;

		BaseRecord image = sdu.generateLandscapeImage(user, groupPath, location, adjacentTerrains, imp, hires, seed);

		if(image == null) {
			return Response.status(500).entity("{\"error\":\"Failed to generate landscape image\"}").build();
		}

		return Response.status(200).entity(image.toFullString()).build();
	}

	/// Get an existing landscape image for a location without generating a new one
	@RolesAllowed({"user"})
	@GET
	@Path("/landscape/{locationId:[0-9A-Za-z\\-]+}")
	@Produces(MediaType.APPLICATION_JSON)
	public Response getLandscape(@PathParam("locationId") String locationId, @Context HttpServletRequest request) {
		// For landscape images, the client should use POST to generate
		// and then retrieve by the returned image ID
		return Response.status(404).entity("{\"message\":\"Use POST to generate landscape\"}").build();
	}

	/// Generate an animal image with optional landscape reference.
	/// POST body can include: { hires, seed, landscapeImageId }
	@RolesAllowed({"user"})
	@POST
	@Path("/animal/{objectId:[0-9A-Za-z\\-]+}/reimage")
	@Produces(MediaType.APPLICATION_JSON)
	public Response reimageAnimal(String json, @PathParam("objectId") String objectId, @Context HttpServletRequest request) {
		BaseRecord user = ServiceUtil.getPrincipalUser(request);
		BaseRecord imp = JSONUtil.importObject(json, LooseRecord.class, RecordDeserializerConfig.getFilteredModule());
		try {
			if(imp == null) {
				imp = RecordFactory.newInstance(ModelNames.MODEL_MODEL);
			}
			if(imp.get("refinerModel") == null) {
				imp.setValue("refinerModel", context.getInitParameter("sd.refinerModel"));
			}
		} catch(Exception e) {
			logger.error("Error preparing config: " + e.getMessage());
			return Response.status(500).entity("{\"error\":\"Configuration error\"}").build();
		}

		SDUtil sdu = new SDUtil(SDAPIEnumType.valueOf(context.getInitParameter("sd.server.apiType")), ServerConfigUtil.getServerUrl(ServerConfigUtil.SERVER_SD, context.getInitParameter("sd.server")));

		Query q = QueryUtil.createQuery(OlioModelNames.MODEL_ANIMAL, FieldNames.FIELD_OBJECT_ID, objectId);
		q.planMost(true);
		BaseRecord animal = IOSystem.getActiveContext().getAccessPoint().find(user, q);
		if(animal == null) {
			logger.error("Animal not found: " + objectId);
			return Response.status(404).entity("{\"error\":\"Animal not found\"}").build();
		}
		/// sd switch after the 404, before the model policy (moved below the lookup) and the render.
		ServerConfigUtil.requireEnabled(ServerConfigUtil.SERVER_SD);
		/// P2-3 one model policy: an animal render is PORTRAIT-task; the client's explicit model is the override.
		PbModelPolicy.applyWithoutBook(PbModelTaskEnumType.PORTRAIT, imp,
			IllustrationModelPolicy.currentModel(imp, PbModelTaskEnumType.PORTRAIT), sdu.getApiType(), sdu.getServer(), false);

		// Get animal's current location if available
		BaseRecord location = animal.get(OlioFieldNames.FIELD_STATE + ".currentLocation");
		java.util.Set<String> adjacentTerrains = new java.util.HashSet<>();
		if(location != null) {
			String terrain = location.get(FieldNames.FIELD_TERRAIN_TYPE);
			if(terrain != null) {
				adjacentTerrains.add(terrain);
			}
		}

		String animalName = animal.get(FieldNames.FIELD_NAME);
		if(animalName == null) animalName = "Animal";
		String groupPath = "~/Gallery/Animals/" + animalName;

		boolean hires = imp.get("hires") != null ? (Boolean)imp.get("hires") : false;
		int seed = imp.get("seed") != null ? ((Number)imp.get("seed")).intValue() : -1;
		String landscapeImageId = imp.get("landscapeImageId");

		List<BaseRecord> images = sdu.createAnimalImage(user, animal, groupPath, location, adjacentTerrains, landscapeImageId, imp, hires, seed);

		if(images.isEmpty()) {
			return Response.status(500).entity("{\"error\":\"Failed to generate animal image\"}").build();
		}

		// Return all generated images
		StringBuilder sb = new StringBuilder("[");
		for(int i = 0; i < images.size(); i++) {
			if(i > 0) sb.append(",");
			sb.append(images.get(i).toFullString());
		}
		sb.append("]");

		return Response.status(200).entity(sb.toString()).build();
	}

	/// Card game art generation — txt2img from prompt + imagePath, no pre-existing object needed
	/// POST body: SD config JSON with additional fields: imagePath (target directory), imageName (output file name)
	/// NOTE: imagePath was named groupPath until 2026-08-14. It was renamed on olio.sd.config because that
	/// name collides with the framework groupPath from common.groupExt ('where the record lives' vs 'where
	/// the output goes'). This read is the ONLY server-side consumer of the field; reimageWithConfig
	/// deliberately derives its own path from the source data record instead.
	@RolesAllowed({"user"})
	@POST
	@Path("/generateArt")
	@Produces(MediaType.APPLICATION_JSON)
	public Response generateArt(String json, @Context HttpServletRequest request){
		BaseRecord user = ServiceUtil.getPrincipalUser(request);
		BaseRecord imp = JSONUtil.importObject(json, LooseRecord.class, RecordDeserializerConfig.getFilteredModule());
		if(imp == null) {
			logger.error("generateArt: Invalid config");
			return Response.status(400).entity("{\"error\":\"Invalid config\"}").build();
		}
		if(imp.get("refinerModel") == null) {
			imp.setValue("refinerModel", context.getInitParameter("sd.refinerModel"));
		}

		String imagePath = imp.get("imagePath");
		String imageName = imp.get("imageName");
		logger.info("generateArt: imagePath=" + imagePath + " imageName=" + imageName + " description=" + imp.get("description"));
		if(imagePath == null || imagePath.isEmpty()) {
			logger.error("generateArt: imagePath is required");
			return Response.status(400).entity("{\"error\":\"imagePath is required\"}").build();
		}
		if(imageName == null || imageName.isEmpty()) {
			imageName = "card-art-" + System.currentTimeMillis() + ".png";
		}
		/// No source record: after the 400s, before the render.
		ServerConfigUtil.requireEnabled(ServerConfigUtil.SERVER_SD);

		try {
			SDUtil sdu = new SDUtil(SDAPIEnumType.valueOf(context.getInitParameter("sd.server.apiType")), ServerConfigUtil.getServerUrl(ServerConfigUtil.SERVER_SD, context.getInitParameter("sd.server")));
			sdu.setDeferRemote(Boolean.parseBoolean(context.getInitParameter("task.defer.remote")));
			/// P2-3 one model policy: card art is a LOCATION-task txt2img; the client's explicit model is the override.
			PbModelPolicy.applyWithoutBook(PbModelTaskEnumType.LOCATION, imp,
				IllustrationModelPolicy.currentModel(imp, PbModelTaskEnumType.LOCATION), sdu.getApiType(), sdu.getServer(), false);

			List<BaseRecord> images = sdu.createImage(user, imagePath, imp, imageName, 1, imp.get("hires"), imp.get("seed"));
			if(images.size() > 0) {
				return Response.status(200).entity(images.get(0).toFullString()).build();
			}
			return Response.status(500).entity("{\"error\":\"No images generated\"}").build();
		} catch(Exception e) {
			logger.error("generateArt: " + e.getMessage());
			return Response.status(500).entity("{\"error\":\"" + e.getMessage().replace("\"", "'") + "\"}").build();
		}
	}

	/// Generate or retrieve a cached landscape image for a text setting.
	/// Landscapes are cached under ~/Gallery/Landscapes/Settings/{settingName}.
	/// Returns the objectId of the landscape data record, or null on failure.
	private String getOrCreateSettingLandscape(BaseRecord user, SDUtil sdu, String setting, BaseRecord sdConfig) {
		try {
			String safeName = setting.replaceAll("[^a-zA-Z0-9 ]", "").trim();
			if (safeName.length() > 60) safeName = safeName.substring(0, 60);
			String groupPath = "~/Gallery/Landscapes/Settings";
			String imageName = safeName;

			/// Check for existing cached landscape
			BaseRecord dir = IOSystem.getActiveContext().getPathUtil().findPath(user, ModelNames.MODEL_GROUP, groupPath, "DATA", user.get(FieldNames.FIELD_ORGANIZATION_ID));
			if (dir != null) {
				Query q = QueryUtil.createQuery(ModelNames.MODEL_DATA, FieldNames.FIELD_GROUP_ID, (long) dir.get(FieldNames.FIELD_ID));
				q.field(FieldNames.FIELD_NAME, imageName);
				BaseRecord existing = IOSystem.getActiveContext().getSearch().findRecord(q);
				if (existing != null) {
					String oid = existing.get(FieldNames.FIELD_OBJECT_ID);
					logger.info("getOrCreateSettingLandscape: Using cached landscape " + oid + " for setting: " + setting);
					return oid;
				}
			}

			/// Generate new landscape
			String prompt = "8k highly detailed landscape photograph, " + setting + ", cinematic lighting, wide angle, no people, no text";
			byte[] landscapeBytes = sdu.generateLandscapeBytes(prompt, null, sdConfig);
			if (landscapeBytes == null || landscapeBytes.length == 0) {
				logger.warn("getOrCreateSettingLandscape: Landscape generation failed for: " + setting);
				return null;
			}

			/// Save as cached data record
			dir = IOSystem.getActiveContext().getPathUtil().makePath(user, ModelNames.MODEL_GROUP, groupPath, "DATA", user.get(FieldNames.FIELD_ORGANIZATION_ID));
			org.cote.accountmanager.io.ParameterList clist = org.cote.accountmanager.io.ParameterList.newParameterList(FieldNames.FIELD_PATH, groupPath);
			clist.parameter(FieldNames.FIELD_NAME, imageName);
			BaseRecord data = IOSystem.getActiveContext().getFactory().newInstance(ModelNames.MODEL_DATA, user, null, clist);
			data.set(FieldNames.FIELD_CONTENT_TYPE, "image/png");
			ByteModelUtil.setValue(data, landscapeBytes);
			IOSystem.getActiveContext().getAccessPoint().create(user, data);

			String oid = data.get(FieldNames.FIELD_OBJECT_ID);
			logger.info("getOrCreateSettingLandscape: Generated and cached landscape " + oid + " (" + landscapeBytes.length + " bytes) for: " + setting);
			return oid;
		} catch (Exception e) {
			logger.warn("getOrCreateSettingLandscape failed: " + e.getMessage());
			return null;
		}
	}

	@DELETE
	@Path("/world/{worldObjectId}")
	@RolesAllowed({"user"})
	@Produces(MediaType.APPLICATION_JSON)
	public Response deleteWorld(
			@PathParam("worldObjectId") String worldObjectId,
			@Context HttpServletRequest request) {
		BaseRecord user = ServiceUtil.getPrincipalUser(request);
		if (user == null) return Response.status(401).build();

		long orgId = ((Number) user.get(FieldNames.FIELD_ORGANIZATION_ID)).longValue();

		// Find the world record
		Query wq = QueryUtil.createQuery(OlioModelNames.MODEL_WORLD, FieldNames.FIELD_OBJECT_ID, worldObjectId);
		wq.field(FieldNames.FIELD_ORGANIZATION_ID, orgId);
		BaseRecord world = IOSystem.getActiveContext().getAccessPoint().find(user, wq);
		if (world == null) return Response.status(404).entity("{\"error\":\"World not found\"}").build();

		// §5/§8 EXPLICIT CONSTRAINT: refuse to wipe a world that backs a book SERIES. A series shares ONE
		// world across all its chapters (book.world = series.universe); WorldUtil.deleteWorld here would
		// destroy the baseline cast, every chapter's shadow cast, and the shared population/events in a
		// single call, while orphaning every chapter's book/scene/workflow rows. Deleting a series is a
		// distinct lifecycle operation, not a raw world delete. Detection lives in Objects7 (this layer
		// stays pure transport).
		BaseRecord backingSeries = PbSeriesUtil.findSeriesByWorld(world);
		if (backingSeries != null) {
			return Response.status(409).entity("{\"error\":\"This world backs a book series; "
				+ "delete the series, not its shared world.\"}").build();
		}

		// Populate 2 levels deep for cleanupWorld sub-group IDs
		IOSystem.getActiveContext().getReader().populate(world, 2);

		// Resolve the olio principal upfront — PB2 book worlds and olio.pb.book records are owned
		// by the olio user (not the request user). The request user's access was verified above
		// (accessPoint.find succeeded = canRead passed), so we elevate for the actual wipe.
		BaseRecord olioUser = null;
		try {
			olioUser = IOSystem.getActiveContext().getFactory().findUser(OlioContext.OLIO_USER_NAME, orgId);
		} catch (Exception e) {
			logger.warn("deleteWorld: could not resolve olio principal: " + e.getMessage());
		}
		BaseRecord deleteAs = (olioUser != null) ? olioUser : user;

		// For Books universe worlds: also wipe the associated PB2 book record and book group.
		// The olio.pb.book is owned by the olio principal (not the request user), so the query
		// must NOT filter by ownerId — slug + orgId is the unique constraint on olio.pb.book.
		boolean bookWorld = false;
		try {
			String worldName = world.get(FieldNames.FIELD_NAME);
			Query pbQ = QueryUtil.createQuery(OlioModelNames.MODEL_PB_BOOK, OlioFieldNames.FIELD_PB_SLUG, worldName);
			pbQ.field(FieldNames.FIELD_ORGANIZATION_ID, orgId);
			pbQ.setRequest(new String[]{ FieldNames.FIELD_ID, FieldNames.FIELD_OBJECT_ID, OlioFieldNames.FIELD_PB_SLUG });
			BaseRecord pb2Book = IOSystem.getActiveContext().getAccessPoint().find(user, pbQ);
			if (pb2Book != null) {
				bookWorld = true;
				String pb2BookOid = pb2Book.get(FieldNames.FIELD_OBJECT_ID);
				try {
					PictureBookUtil.DeleteResult resetRes = PictureBookUtil.reset(user, pb2BookOid);
					if (resetRes != null && !resetRes.deleted) {
						logger.warn("deleteWorld: PictureBookUtil.reset reported deleted=false (" + resetRes.reason
							+ ") steps=" + resetRes.steps + " — falling through to the world wipe");
					}
				} catch (Exception resetEx) {
					// reset throws 404 when the PB1 book group (~/Data/PictureBooks/{slug}) does not
					// exist — this is expected for pure PB2 books created via POST /chapter with no
					// PB1 migration. Fall back: delete the olio.pb.book record directly via the olio
					// principal (which owns it).
					logger.warn("deleteWorld: PictureBookUtil.reset failed (" + resetEx.getMessage()
						+ ") — deleting olio.pb.book directly via olio principal");
					IOSystem.getActiveContext().getAccessPoint().delete(deleteAs, pb2Book);
				}
			}
		} catch (Exception e) {
			logger.warn("deleteWorld: PB2 book cleanup failed (non-fatal): " + e.getMessage());
		}

		// PictureBookUtil.reset tears the book's world down itself (teardownBookFootprintAsOlio step 3), so
		// a world that is already gone here was deleted, not failed to delete. "Gone" must hold for the olio
		// principal too: reset's step 2 removes the request user's per-book Writer role, so a re-find as the
		// request user alone returns null whether or not step 3 actually removed the olio-owned world.
		if (bookWorld && worldGone(deleteAs, worldObjectId, orgId) && worldGone(user, worldObjectId, orgId)) {
			return Response.ok("{\"deleted\":true}").build();
		}

		// Full world wipe: data records + group tree + world record.
		boolean deleted = WorldUtil.deleteWorld(deleteAs, world);
		return Response.ok("{\"deleted\":" + deleted + "}").build();
	}

	private static boolean worldGone(BaseRecord principal, String worldObjectId, long orgId) {
		Query q = QueryUtil.createQuery(OlioModelNames.MODEL_WORLD, FieldNames.FIELD_OBJECT_ID, worldObjectId);
		q.field(FieldNames.FIELD_ORGANIZATION_ID, orgId);
		q.setCache(false);
		return IOSystem.getActiveContext().getAccessPoint().find(principal, q) == null;
	}

	/**
	 * Load the base Olio corpus (dictionary, names, surnames, occupations, colors, patterns, traits;
	 * optionally locations) into the acting admin's organization. Shared backend for the Docker
	 * build-bake and the per-org admin "Load Olio data" panel.
	 * <p>
	 * Transport only: derive the org from the principal (mirrors {@code CacheService.evictOlioContext}),
	 * read {@code datagen.path} from the servlet init-params, gate on the Objects7 corpus-present probe,
	 * then delegate to {@link WorldUtil#loadOlioData(BaseRecord, String, boolean)}. All business logic —
	 * including resolving/using the Olio principal for the writes — lives in Objects7.
	 *
	 * @param body    optional JSON body; {@code {"includeLocations": true}} additionally loads location
	 *                data (large; default false); {@code "features": ["AS","IE"]} restricts the location
	 *                load to those ISO 3166-1 alpha-2 country files (absent/empty = every staged file)
	 * @param request the HTTP request carrying the authenticated admin principal
	 * @return 200 with per-corpus counts as JSON; 400 when {@code features} holds a non-alpha-2 entry;
	 *         401 unauthenticated; 409 when the corpus is not present; 500 when {@code datagen.path} is
	 *         unconfigured, or when WorldUtil signals a load failure via an empty counts map
	 */
	@POST
	@Path("/loadData")
	@RolesAllowed({"admin"})
	@Consumes(MediaType.APPLICATION_JSON)
	@Produces(MediaType.APPLICATION_JSON)
	public Response loadOlioData(String body, @Context HttpServletRequest request) {
		BaseRecord user = ServiceUtil.getPrincipalUser(request);
		if (user == null) return Response.status(401).build();

		String dataPath = context.getInitParameter("datagen.path");
		if (dataPath == null || dataPath.isBlank()) {
			return Response.status(500).entity("{\"error\":\"datagen.path is not configured\"}").build();
		}

		/// Corpus-present gate. The filesystem knowledge lives in Objects7 (WorldUtil.isOlioDataPresent),
		/// not here — this layer only maps a missing corpus to a clear 409 instead of a 500.
		if (!WorldUtil.isOlioDataPresent(dataPath)) {
			return Response.status(409)
				.entity("{\"error\":\"Olio corpus data is not present at the configured datagen.path\"}")
				.build();
		}

		boolean includeLocations = false;
		String[] features = null;
		if (body != null && !body.isBlank()) {
			try {
				Map<String, Object> in = JSONUtil.getMap(body.getBytes(), String.class, Object.class);
				if (in != null && Boolean.TRUE.equals(in.get("includeLocations"))) {
					includeLocations = true;
				}
				/// Optional ISO 3166-1 alpha-2 codes selecting which staged country files to load; absent
				/// or empty means every staged file (WorldUtil resolves that). Validated at this boundary
				/// because the codes become file names under datagen.path.
				Object rawFeatures = (in != null) ? in.get("features") : null;
				if (rawFeatures instanceof List<?> list && !list.isEmpty()) {
					List<String> codes = new ArrayList<>();
					for (Object o : list) {
						String code = (o == null) ? "" : o.toString().trim();
						if (!code.matches("^[A-Za-z]{2}$")) {
							return Response.status(400)
								.entity("{\"error\":\"features must be ISO 3166-1 alpha-2 country codes\"}")
								.build();
						}
						codes.add(code.toUpperCase());
					}
					features = codes.toArray(new String[0]);
				}
			} catch (Exception e) {
				logger.warn("loadOlioData: could not parse request body, defaulting includeLocations=false: " + e.getMessage());
			}
		}

		Map<String, Integer> counts = WorldUtil.loadOlioData(user, dataPath, includeLocations, features);
		/// WorldUtil.loadOlioData returns the corpus keys on SUCCESS (values may be 0) and an EMPTY map on
		/// every failure/early-return path (its documented failure signal). Map that empty-map failure to a
		/// 500 rather than delivering it as a 200 with an empty body, which would hide the failure.
		if (counts == null || counts.isEmpty()) {
			return Response.status(500)
				.entity("{\"error\":true,\"message\":\"Olio corpus load failed — see server log\"}")
				.build();
		}
		return Response.ok(JSONUtil.exportObject(counts)).build();
	}

}
