package org.cote.rest.services;

import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.cote.accountmanager.io.IOSystem;
import org.cote.accountmanager.io.Query;
import org.cote.accountmanager.io.QueryUtil;
import org.cote.accountmanager.olio.OlioUtil;
import org.cote.accountmanager.olio.llm.Chat;
import org.cote.accountmanager.agent.AgentToolManager;
import org.cote.accountmanager.agent.AM7AgentTool;
import org.cote.accountmanager.agent.ChainExecutor;
import org.cote.accountmanager.mcp.McpContextBuilder;
import org.cote.accountmanager.olio.llm.ChatClock;
import org.cote.accountmanager.olio.llm.ChatListener;
import org.cote.accountmanager.olio.llm.ChatSceneRenderUtil;
import org.cote.accountmanager.olio.llm.ChatRequest;
import org.cote.accountmanager.olio.llm.ChatResponse;
import org.cote.accountmanager.olio.llm.ChatLibraryUtil;
import org.cote.accountmanager.olio.llm.ModelCapabilityUtil;
import org.cote.accountmanager.olio.llm.ChatPersonaUtil;
import org.cote.accountmanager.olio.llm.SummarizeProgress;
import org.cote.accountmanager.policy.PolicyUtil;
import org.cote.accountmanager.olio.llm.ChatUtil;
import org.cote.accountmanager.olio.llm.OpenAIRequest;
import org.cote.accountmanager.olio.llm.PromptBuilderContext;
import org.cote.accountmanager.olio.llm.PromptUtil;
import org.cote.accountmanager.olio.llm.TemplatePatternEnumType;
import org.cote.accountmanager.olio.illustration.IllustrationModelPolicy;
import org.cote.accountmanager.olio.picturebook.PbModelPolicy;
import org.cote.accountmanager.olio.picturebook.PbRenderPath;
import org.cote.accountmanager.olio.sd.SDAPIEnumType;
import org.cote.accountmanager.olio.sd.SDUtil;
import org.cote.accountmanager.olio.sd.SceneCompositeUtil;
import org.cote.accountmanager.olio.sd.swarm.SWTxt2Img;
import org.cote.accountmanager.olio.sd.swarm.SWUtil;
import org.cote.accountmanager.olio.schema.OlioModelNames;
import org.cote.accountmanager.record.BaseRecord;
import org.cote.accountmanager.record.LooseRecord;
import org.cote.accountmanager.record.RecordDeserializerConfig;
import org.cote.accountmanager.record.RecordFactory;
import org.cote.accountmanager.schema.FieldNames;
import org.cote.accountmanager.schema.ModelNames;
import org.cote.accountmanager.schema.type.PbModelTaskEnumType;
import org.cote.accountmanager.thread.AsyncJob;
import org.cote.accountmanager.thread.AsyncJobLimitException;
import org.cote.accountmanager.thread.AsyncJobRegistry;
import org.cote.accountmanager.util.DocumentUtil;
import org.cote.accountmanager.util.AdminMaintenanceException;
import org.cote.accountmanager.util.AdminMaintenanceUtil;
import org.cote.accountmanager.util.JSONUtil;
import org.cote.accountmanager.util.VectorUtil;
import org.cote.accountmanager.util.VectorUtil.ChunkEnumType;
import org.cote.service.util.ServiceUtil;
import org.cote.sockets.WebSocketService;
import org.cote.accountmanager.util.ServerConfigUtil;

import jakarta.annotation.security.DeclareRoles;
import jakarta.annotation.security.RolesAllowed;
import jakarta.servlet.ServletContext;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DefaultValue;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

@DeclareRoles({"admin","user"})
@Path("/chat")
public class ChatService {
	
	private static final Logger logger = LogManager.getLogger(ChatService.class);

	/// Track in-flight async summarizations: sessionId → { objectId → progress }
	private static final Map<String, Map<String, SummarizeProgress>> summarizingRefs = new ConcurrentHashMap<>();

	@Context
	ServletContext context;
	
	@RolesAllowed({"admin","user"})
	@POST
	@Path("/clearAll")
	@Produces(MediaType.APPLICATION_JSON) @Consumes(MediaType.APPLICATION_JSON)
	public Response clearAll(@Context HttpServletRequest request){
		ChatUtil.clearCache();
		return Response.status(200).entity(true).build();
	}

	/// LLM emulator counters (pure pass-through of LlmEmulator.stats()). 404 when this deployment
	/// has no llm.emulator.fixtureRoot configured, so a production stack neither reveals nor
	/// pretends to have an emulator. Shape: {"configured":true,"hit":n,"miss":n,"synth":n,"fault":n,
	/// "recorded":n}. `?reset=true` zeroes every counter INCLUDING the per-set fault-occurrence
	/// counters (manifest faults fire on the Nth call per JVM lifetime, so a test that depends on
	/// one firing must reset first). Deployment-global by design — there is exactly one emulator
	/// per JVM, so this is not per-user state and nothing here reads or writes any record.
	@RolesAllowed({"admin","user"})
	@GET
	@Path("/emulator/stats")
	@Produces(MediaType.APPLICATION_JSON)
	public Response emulatorStats(@QueryParam("reset") boolean reset, @Context HttpServletRequest request){
		if (!org.cote.accountmanager.olio.llm.LlmEmulator.isConfigured()) {
			return Response.status(404).entity("{\"configured\":false}").build();
		}
		if (reset) {
			org.cote.accountmanager.olio.llm.LlmEmulator.resetCounters();
		}
		Map<String, Object> out = new java.util.LinkedHashMap<>();
		out.put("configured", true);
		out.putAll(org.cote.accountmanager.olio.llm.LlmEmulator.stats());
		return Response.status(200).entity(JSONUtil.exportObject(out)).build();
	}
	
	@RolesAllowed({"admin","user"})
	@POST
	@Path("/clear")
	@Produces(MediaType.APPLICATION_JSON) @Consumes(MediaType.APPLICATION_JSON)
	public Response clear(String json, @Context HttpServletRequest request){
		logger.info("Clear ....");
		ChatRequest chatReq = ChatRequest.importRecord(json);
		if(chatReq.getUid() == null) {
			logger.warn("A uid is required for every chat");
			return Response.status(404).entity(null).build();
		}
		if(ChatUtil.getChatTrack().contains(chatReq.getUid())) {
			logger.warn("Uid already used in a chat");
			return Response.status(404).entity(null).build();
		}
		BaseRecord user = ServiceUtil.getPrincipalUser(request);
		BaseRecord chatConfig = OlioUtil.getFullRecord(chatReq.getChatConfig());
		BaseRecord promptConfig = OlioUtil.getFullRecord(chatReq.getPromptConfig());
		if(chatConfig != null && promptConfig != null) {
				logger.warn("Deprecate - Nothing to do");
		}
		return Response.status(200).entity(true).build();
	}
	
	@RolesAllowed({"admin","user"})
	@POST
	@Path("/history")
	@Produces(MediaType.APPLICATION_JSON) @Consumes(MediaType.APPLICATION_JSON)
	public Response chatHistory(String json, @Context HttpServletRequest request){
		logger.info("History .... ");
		ChatRequest chatReq = ChatRequest.importRecord(json);
		if(chatReq.getUid() == null) {
			logger.warn("A uid is required for every chat");
			logger.warn(JSONUtil.exportObject(chatReq));
			return Response.status(404).entity(null).build();
		}
		if(ChatUtil.getChatTrack().contains(chatReq.getUid())) {
			logger.warn("Uid already used in a chat");
			return Response.status(404).entity(null).build();
		}
		ChatResponse crep = null;
		BaseRecord user = ServiceUtil.getPrincipalUser(request);
		//ChatRequest vChatReq = new ChatRequest(IOSystem.getActiveContext().getAccessPoint().findByObjectId(user, chatReq.getSchema(), chatReq.get(FieldNames.FIELD_OBJECT_ID)));
		Query q = QueryUtil.createQuery(OlioModelNames.MODEL_CHAT_REQUEST, FieldNames.FIELD_OBJECT_ID, chatReq.get(FieldNames.FIELD_OBJECT_ID));
		q.field(FieldNames.FIELD_ORGANIZATION_ID, user.get(FieldNames.FIELD_ORGANIZATION_ID));
		q.planMost(false);
		ChatRequest vChatReq = new ChatRequest(IOSystem.getActiveContext().getAccessPoint().find(user, q));
		BaseRecord vreq = OlioUtil.getFullRecord(vChatReq.get("session"), false);
		if(vreq != null) {
			OpenAIRequest oreq = new OpenAIRequest(vreq);
			crep = ChatUtil.getChatResponse(user, oreq, vChatReq);
		}
		else {
			logger.error("Invalid chat or prompt configuration");
		}
		
		return Response.status((crep != null ? 200 : 404)).entity(crep != null ? crep.toFullString() : null).build();
	}
	
	@RolesAllowed({"admin","user"})
	@GET
	@Path("/prompt")
	@Produces(MediaType.APPLICATION_JSON) @Consumes(MediaType.APPLICATION_JSON)
	public Response getSystemPrompt(@PathParam(FieldNames.FIELD_NAME) String name, @Context HttpServletRequest request){
		return Response.status(200).entity(ChatUtil.getDefaultPrompt().toFullString()).build();
	}
	
	@RolesAllowed({"admin","user"})
	@GET
	@Path("/config/prompt/{name:[\\.A-Za-z0-9%\\s]+}")
	@Produces(MediaType.APPLICATION_JSON) @Consumes(MediaType.APPLICATION_JSON)
	public Response getPromptConfig(@PathParam(FieldNames.FIELD_NAME) String name, @QueryParam("group") String group, @Context HttpServletRequest request){
		BaseRecord user = ServiceUtil.getPrincipalUser(request);
		String groupPath = (group != null && !group.isEmpty()) ? group : null;
		BaseRecord cfg = ChatUtil.getConfig(user, OlioModelNames.MODEL_PROMPT_CONFIG, null, name, groupPath);
		return Response.status((cfg != null ? 200 : 404)).entity((cfg != null ? cfg.toFullString() : "{\"error\":\"not found\"}")).build();
	}



	@RolesAllowed({"admin","user"})
	@GET
	@Path("/config/chat/{name:[\\.A-Za-z0-9%\\s]+}")
	@Produces(MediaType.APPLICATION_JSON) @Consumes(MediaType.APPLICATION_JSON)
	public Response getChatConfig(@PathParam(FieldNames.FIELD_NAME) String name, @QueryParam("group") String group, @Context HttpServletRequest request){
		BaseRecord user = ServiceUtil.getPrincipalUser(request);
		String groupPath = (group != null && !group.isEmpty()) ? group : null;
		BaseRecord cfg = ChatUtil.getConfig(user, OlioModelNames.MODEL_CHAT_CONFIG, null, name, groupPath);
		return Response.status((cfg != null ? 200 : 404)).entity((cfg != null ? cfg.toFullString() : "{\"error\":\"not found\"}")).build();
	}
	
	@RolesAllowed({"admin","user"})
	@GET
	@Path("/config/prompt/id/{objectId:[A-Fa-f0-9\\-]+}")
	@Produces(MediaType.APPLICATION_JSON)
	public Response getPromptConfigById(@PathParam("objectId") String objectId, @Context HttpServletRequest request){
		BaseRecord user = ServiceUtil.getPrincipalUser(request);
		BaseRecord cfg = ChatUtil.getConfig(user, OlioModelNames.MODEL_PROMPT_CONFIG, objectId, null);
		return Response.status((cfg != null ? 200 : 404)).entity((cfg != null ? cfg.toFullString() : "{\"error\":\"not found\"}")).build();
	}

	@RolesAllowed({"admin","user"})
	@GET
	@Path("/config/chat/id/{objectId:[A-Fa-f0-9\\-]+}")
	@Produces(MediaType.APPLICATION_JSON)
	public Response getChatConfigById(@PathParam("objectId") String objectId, @Context HttpServletRequest request){
		BaseRecord user = ServiceUtil.getPrincipalUser(request);
		BaseRecord cfg = ChatUtil.getConfig(user, OlioModelNames.MODEL_CHAT_CONFIG, objectId, null);
		return Response.status((cfg != null ? 200 : 404)).entity((cfg != null ? cfg.toFullString() : "{\"error\":\"not found\"}")).build();
	}

	@RolesAllowed({"admin","user"})
	@GET
	@Path("/library/status")
	@Produces(MediaType.APPLICATION_JSON)
	public Response getLibraryStatus(@Context HttpServletRequest request){
		BaseRecord user = ServiceUtil.getPrincipalUser(request);
		boolean populated = ChatLibraryUtil.isLibraryPopulated(user);
		boolean promptPopulated = ChatLibraryUtil.isPromptLibraryPopulated(user);
		boolean promptTemplatePopulated = ChatLibraryUtil.isPromptTemplateLibraryPopulated(user);
		boolean policyPopulated = PolicyUtil.isPolicyLibraryPopulated(user);
		String json = "{\"initialized\":" + populated
			+ ",\"promptInitialized\":" + promptPopulated
			+ ",\"promptTemplateInitialized\":" + promptTemplatePopulated
			+ ",\"policyInitialized\":" + policyPopulated
			+ ",\"chatLibraryPath\":\"" + ChatLibraryUtil.LIBRARY_PATH_CHAT + "\""
			+ ",\"promptLibraryPath\":\"" + ChatLibraryUtil.LIBRARY_PATH_PROMPT + "\""
			+ ",\"promptTemplateLibraryPath\":\"" + ChatLibraryUtil.LIBRARY_PATH_PROMPT_TEMPLATE + "\""
			+ ",\"policyLibraryPath\":\"" + PolicyUtil.LIBRARY_PATH_POLICIES + "\"}";
		return Response.status(200).entity(json).build();
	}

	/// Message a non-administrator gets from POST /rest/chat/library/prompt/init (the Ux shows it as-is).
	public static final String PROMPT_LIBRARY_INIT_ADMIN_ONLY = "Only an administrator can load the default prompt library. Ask an administrator to run it from Admin > System.";

	/// {"error": message} with the exception's status, for the administrator-only library seeds.
	private static Response libraryInitRefusal(AdminMaintenanceException e, String fallback) {
		String body = "{\"error\":\"" + fallback + "\"}";
		try {
			body = new ObjectMapper().writeValueAsString(java.util.Map.of("error", String.valueOf(e.getMessage())));
		} catch (Exception je) {
			logger.warn("Failed to serialize library init refusal: " + je.getMessage());
		}
		return Response.status(e.getStatus()).entity(body).build();
	}

	@RolesAllowed({"admin","user"})
	@POST
	@Path("/library/init")
	@Produces(MediaType.APPLICATION_JSON) @Consumes(MediaType.APPLICATION_JSON)
	public Response initializeLibrary(String json, @Context HttpServletRequest request){
		BaseRecord user = ServiceUtil.getPrincipalUser(request);
		/// F2 (2026-12-25): administrators only. The seed writes the organization's shared library AS THE ORG
		/// ADMIN, including the shared connection's caller-supplied serverUrl, so a plain user must not reach
		/// it. Initial admin setup already seeds the library (SetupUtil step 5b). Checked before the body is read.
		try {
			ChatLibraryUtil.requireLibraryInitializer(user);
		}
		catch (AdminMaintenanceException e) {
			return libraryInitRefusal(e, "Chat library initialization failed");
		}
		String serverUrl = null;
		String model = null;
		String serviceType = null;
		if (json != null && !json.trim().isEmpty()) {
			try {
				/// Object has to be read from JSON because Anthropic's claude refuses to follow architectural guidance and completely skips the model structure which is sdo fundamental to the rest of the framework,
				/// The request body is an ad-hoc JSON object with no "schema" field, so it cannot be
				/// deserialized into a LooseRecord (the deserializer needs a schema to map the fields,
				/// otherwise serverUrl/model/serviceType come back null and the configs keep their
				/// model-JSON defaults). Read the values directly off the JSON node instead.
				ObjectMapper om = new ObjectMapper();
				JsonNode body = om.readTree(json);
				serverUrl = body.has("serverUrl") && !body.get("serverUrl").isNull() ? body.get("serverUrl").asText() : null;
				model = body.has("model") && !body.get("model").isNull() ? body.get("model").asText() : null;
				serviceType = body.has("serviceType") && !body.get("serviceType").isNull() ? body.get("serviceType").asText() : null;
			} catch (Exception e) {
				logger.warn("Failed to parse library init request: " + e.getMessage());
			}
		}
		ChatLibraryUtil.populateDefaults(user, serverUrl, model, serviceType);
		return Response.status(200).entity("{\"status\":\"ok\"}").build();
	}

	/// Detect from model: what the connection's server reports about a model (context window, the Modelfile's sampling
	/// defaults, size). Body {connectionId | connectionObjectId, model, apiVersion?}. The connection is read AS THE
	/// CALLER (ModelCapabilityUtil.detect → AccessPoint); one it cannot read is 404, the same as a missing one. A server
	/// that answers without usable info is still 200 with detected:false and a reason, so the form can say why.
	@RolesAllowed({"admin","user"})
	@POST
	@Path("/model/detect")
	@Produces(MediaType.APPLICATION_JSON) @Consumes(MediaType.APPLICATION_JSON)
	public Response detectModel(String json, @Context HttpServletRequest request){
		BaseRecord user = ServiceUtil.getPrincipalUser(request);
		Long connectionId = null;
		String connectionObjectId = null;
		String model = null;
		String apiVersion = null;
		try {
			JsonNode body = new ObjectMapper().readTree(json == null ? "" : json);
			if (body == null || !body.isObject()) {
				return Response.status(400).entity("{\"error\":\"A JSON object body is required\"}").build();
			}
			if (body.hasNonNull("connectionId") && body.get("connectionId").canConvertToLong()) connectionId = body.get("connectionId").asLong();
			if (body.hasNonNull("connectionObjectId")) connectionObjectId = body.get("connectionObjectId").asText();
			if (body.hasNonNull("model")) model = body.get("model").asText();
			if (body.hasNonNull("apiVersion")) apiVersion = body.get("apiVersion").asText();
		}
		catch (Exception e) {
			return Response.status(400).entity("{\"error\":\"The body is not valid JSON\"}").build();
		}
		if ((connectionId == null || connectionId <= 0L) && (connectionObjectId == null || connectionObjectId.isBlank())) {
			return Response.status(400).entity("{\"error\":\"connectionId or connectionObjectId is required\"}").build();
		}
		if (model == null || model.isBlank()) {
			return Response.status(400).entity("{\"error\":\"model is required\"}").build();
		}
		ModelCapabilityUtil.ModelCapabilities caps = ModelCapabilityUtil.detect(user, connectionId, connectionObjectId, model, apiVersion);
		if (ModelCapabilityUtil.REASON_UNREADABLE.equals(caps.getReason())) {
			return Response.status(404).entity("{\"error\":\"Connection not found\"}").build();
		}
		try {
			return Response.status(200).entity(new ObjectMapper().writeValueAsString(caps.toMap())).build();
		}
		catch (Exception e) {
			logger.error("detectModel: " + e.getMessage());
			return Response.status(500).build();
		}
	}

	/// Customize: give the caller a character pair (the system default character + their own) and a
	/// personal ~/Chat "Open Chat" config carrying both, so memories can be created and recalled.
	/// All writes are the caller's own, in their home (ChatPersonaUtil.customizeOpenChat).
	@RolesAllowed({"admin","user"})
	@POST
	@Path("/customize")
	@Produces(MediaType.APPLICATION_JSON)
	public Response customizeOpenChat(@Context HttpServletRequest request){
		BaseRecord user = ServiceUtil.getPrincipalUser(request);
		ChatPersonaUtil.Result res = ChatPersonaUtil.customizeOpenChat(user);
		try {
			return Response.status(res.isOk() ? 200 : 500).entity(new ObjectMapper().writeValueAsString(res.toMap())).build();
		} catch (Exception e) {
			return Response.status(500).entity("{\"status\":\"error\"}").build();
		}
	}

	@RolesAllowed({"admin","user"})
	@POST
	@Path("/library/prompt/init")
	@Produces(MediaType.APPLICATION_JSON)
	public Response initializePromptLibrary(@Context HttpServletRequest request){
		BaseRecord user = ServiceUtil.getPrincipalUser(request);
		/// 2026-12-25: administrators only (the Ux control lives in Admin > System). The seed creates
		/// /Library/PromptConfigs and /Library/PromptTemplates and writes the shipped entries AS THE ORG ADMIN,
		/// so it gets the same gate as POST /library/init (AdminMaintenanceUtil.requireAdministrator: the org
		/// admin user, or a SystemAdministrators / DataAdministrators / AccountAdministrators member of the
		/// caller's own organization). Checked before anything is created.
		try {
			AdminMaintenanceUtil.requireAdministrator(user);
		}
		catch (AdminMaintenanceException e) {
			if (e.getStatus() == 403) {
				e = new AdminMaintenanceException(403, PROMPT_LIBRARY_INIT_ADMIN_ONLY);
			}
			return libraryInitRefusal(e, "Prompt library initialization failed");
		}
		/// Reports what the seed did: {status, created[], exists[], failed[]}. status is "error" when the
		/// seed could not run (no org context / library dir) or any entry failed, otherwise "ok".
		java.util.Map<String, java.util.List<String>> seed = ChatLibraryUtil.populatePromptDefaults(user);
		java.util.Map<String, Object> out = new java.util.LinkedHashMap<>();
		boolean ran = !seed.isEmpty();
		boolean anyFailed = ran && !seed.get(ChatLibraryUtil.SEED_FAILED).isEmpty();
		out.put("status", (!ran || anyFailed) ? "error" : "ok");
		out.put(ChatLibraryUtil.SEED_CREATED, ran ? seed.get(ChatLibraryUtil.SEED_CREATED) : java.util.List.of());
		out.put(ChatLibraryUtil.SEED_EXISTS, ran ? seed.get(ChatLibraryUtil.SEED_EXISTS) : java.util.List.of());
		out.put(ChatLibraryUtil.SEED_FAILED, ran ? seed.get(ChatLibraryUtil.SEED_FAILED) : java.util.List.of());
		try {
			return Response.status(200).entity(new ObjectMapper().writeValueAsString(out)).build();
		} catch (Exception e) {
			logger.error("Failed to serialize prompt library seed result: " + e.getMessage());
			return Response.status(500).entity("{\"status\":\"error\"}").build();
		}
	}

	@RolesAllowed({"admin","user"})
	@GET
	@Path("/library/dir/{type:[a-zA-Z]+}")
	@Produces(MediaType.APPLICATION_JSON)
	public Response getLibraryDir(@PathParam("type") String type, @Context HttpServletRequest request){
		BaseRecord user = ServiceUtil.getPrincipalUser(request);
		String libName = ChatLibraryUtil.resolveLibraryName(type);
		if (libName == null) {
			return Response.status(400).entity("{\"error\":\"Unknown library type: " + type + "\"}").build();
		}
		BaseRecord dir = ChatLibraryUtil.findLibraryDir(user, libName);
		return Response.status((dir != null ? 200 : 404)).entity((dir != null ? dir.toFullString() : "{\"error\":\"not found\"}")).build();
	}

	@RolesAllowed({"admin","user"})
	@POST
	@Path("/library/policy/init")
	@Produces(MediaType.APPLICATION_JSON)
	public Response initializePolicyLibrary(@Context HttpServletRequest request){
		BaseRecord user = ServiceUtil.getPrincipalUser(request);
		PolicyUtil.populatePolicyDefaults(user);
		return Response.status(200).entity("{\"status\":\"ok\"}").build();
	}

	@RolesAllowed({"admin","user"})
	@GET
	@Path("/library/chat/{name:[\\.A-Za-z0-9%\\s\\-_]+}")
	@Produces(MediaType.APPLICATION_JSON)
	public Response getLibraryChatConfig(@PathParam(FieldNames.FIELD_NAME) String name, @QueryParam("group") String group, @Context HttpServletRequest request){
		BaseRecord user = ServiceUtil.getPrincipalUser(request);
		String groupPath = (group != null && !group.isEmpty()) ? group : null;
		BaseRecord cfg = ChatUtil.resolveConfig(user, OlioModelNames.MODEL_CHAT_CONFIG, name, groupPath);
		return Response.status((cfg != null ? 200 : 404)).entity((cfg != null ? cfg.toFullString() : "{\"error\":\"not found\"}")).build();
	}

	@RolesAllowed({"admin","user"})
	@GET
	@Path("/library/prompt/{name:[\\.A-Za-z0-9%\\s\\-_]+}")
	@Produces(MediaType.APPLICATION_JSON)
	public Response getLibraryPromptConfig(@PathParam(FieldNames.FIELD_NAME) String name, @QueryParam("group") String group, @Context HttpServletRequest request){
		BaseRecord user = ServiceUtil.getPrincipalUser(request);
		String groupPath = (group != null && !group.isEmpty()) ? group : null;
		BaseRecord cfg = ChatUtil.resolveConfig(user, OlioModelNames.MODEL_PROMPT_CONFIG, name, groupPath);
		return Response.status((cfg != null ? 200 : 404)).entity((cfg != null ? cfg.toFullString() : "{\"error\":\"not found\"}")).build();
	}

	@RolesAllowed({"admin","user"})
	@GET
	@Path("/library/template/{name:[\\.A-Za-z0-9%\\s\\-_]+}")
	@Produces(MediaType.APPLICATION_JSON)
	public Response getLibraryPromptTemplate(@PathParam(FieldNames.FIELD_NAME) String name, @QueryParam("group") String group, @Context HttpServletRequest request){
		BaseRecord user = ServiceUtil.getPrincipalUser(request);
		String groupPath = (group != null && !group.isEmpty()) ? group : null;
		BaseRecord cfg = ChatUtil.resolveConfig(user, OlioModelNames.MODEL_PROMPT_TEMPLATE, name, groupPath);
		return Response.status((cfg != null ? 200 : 404)).entity((cfg != null ? cfg.toFullString() : "{\"error\":\"not found\"}")).build();
	}

	@RolesAllowed({"admin","user"})
	@POST
	@Path("/new")
	@Produces(MediaType.APPLICATION_JSON) @Consumes(MediaType.APPLICATION_JSON)
	public Response newChat(String json, @Context HttpServletRequest request){
		ChatRequest chatReq = ChatRequest.importRecord(json);
		BaseRecord user = ServiceUtil.getPrincipalUser(request);
		String name = chatReq.get(FieldNames.FIELD_NAME);
		String chatConfigId = null;
		String promptConfigId = null;
		String promptTemplateId = null;

		if (chatReq.getChatConfig() != null) {
			chatConfigId = chatReq.get("chatConfig.objectId");
		}

		if (chatReq.getPromptConfig() != null) {
			promptConfigId = chatReq.get("promptConfig.objectId");
		}

		if (chatReq.get("promptTemplate") != null) {
			BaseRecord ptRef = chatReq.get("promptTemplate");
			if (ptRef != null) promptTemplateId = ptRef.get(FieldNames.FIELD_OBJECT_ID);
		}

		/// Require chatConfig + name, plus at least one of promptConfig or promptTemplate
		boolean hasPrompt = (promptConfigId != null && promptConfigId.length() > 0)
			|| (promptTemplateId != null && promptTemplateId.length() > 0);
		if(chatConfigId == null || chatConfigId.length() == 0 || name == null || name.length() == 0 || !hasPrompt) {
			logger.warn("Name, chat config, or prompt (config/template) was null or empty");
			return Response.status(404).entity(null).build();
		}

		Query q = QueryUtil.createQuery(OlioModelNames.MODEL_CHAT_CONFIG, FieldNames.FIELD_OBJECT_ID, chatConfigId);
		q.field(FieldNames.FIELD_ORGANIZATION_ID, user.get(FieldNames.FIELD_ORGANIZATION_ID));
		BaseRecord chatConfig = IOSystem.getActiveContext().getAccessPoint().find(user, q);
		if (chatConfig == null) {
			logger.warn("Chat config not found");
			return Response.status(404).entity(null).build();
		}

		BaseRecord promptConfig = null;
		if (promptConfigId != null && promptConfigId.length() > 0) {
			Query q2 = QueryUtil.createQuery(OlioModelNames.MODEL_PROMPT_CONFIG, FieldNames.FIELD_OBJECT_ID, promptConfigId);
			q2.field(FieldNames.FIELD_ORGANIZATION_ID, user.get(FieldNames.FIELD_ORGANIZATION_ID));
			promptConfig = IOSystem.getActiveContext().getAccessPoint().find(user, q2);
			if (promptConfig == null) {
				logger.warn("Prompt config not found: " + promptConfigId);
				return Response.status(404).entity(null).build();
			}
		}

		BaseRecord promptTemplate = null;
		if (promptTemplateId != null && promptTemplateId.length() > 0) {
			Query q3 = QueryUtil.createQuery(OlioModelNames.MODEL_PROMPT_TEMPLATE, FieldNames.FIELD_OBJECT_ID, promptTemplateId);
			q3.field(FieldNames.FIELD_ORGANIZATION_ID, user.get(FieldNames.FIELD_ORGANIZATION_ID));
			promptTemplate = IOSystem.getActiveContext().getAccessPoint().find(user, q3);
			if (promptTemplate == null) {
				logger.warn("Prompt template not found: " + promptTemplateId);
				return Response.status(404).entity(null).build();
			}
		}

		BaseRecord req = ChatUtil.getChatRequest(user, name, chatConfig, promptConfig);
		if(req != null) {
			logger.warn("Chat request '" + name + "' already exists");
			return Response.status(404).entity(null).build();
		}

		req = ChatUtil.getCreateChatRequest(user, name, chatConfig, promptConfig, promptTemplate);
		if(req != null) {
			/// Fetch again since the create will only return the identifiers.
			req = ChatUtil.getChatRequest(user, name, chatConfig, promptConfig);
		}
		if(req != null) {
			logger.info("Created new chat request: " + name);
		}
		else {
			logger.error("Failed to create chat request: " + name);
		}
		return Response.status((req != null ? 200 : 404)).entity(req.toFullString()).build();

	}
	
	@RolesAllowed({"admin","user"})
	@POST
	@Path("/text")
	@Produces(MediaType.APPLICATION_JSON) @Consumes(MediaType.APPLICATION_JSON)
	public Response chat(String json, @Context HttpServletRequest request){
		ChatRequest chatReq = ChatRequest.importRecord(json);
		BaseRecord user = ServiceUtil.getPrincipalUser(request);
		if(chatReq.getUid() == null) {
			logger.warn("A uid is required for every chat");
			return Response.status(404).entity(null).build();
		}
		if(ChatUtil.getChatTrack().contains(chatReq.getUid())) {
			logger.warn("Uid already used in a chat");
			return Response.status(404).entity(null).build();
		}

		/// Shared admission (ChatUtil): find as caller -> 404 -> OpenAIRequest -> [stop] exempt -> llm switch
		/// (503 via ServiceDisabledExceptionMapper). The uid is tracked only after admission.
		ChatUtil.ChatAdmission adm = ChatUtil.admitChatRequest(user, chatReq.get(FieldNames.FIELD_OBJECT_ID),
			chatReq.get(FieldNames.FIELD_MESSAGE), chatReq.get(FieldNames.FIELD_DATA));
		if(adm.getStatus() == ChatUtil.ChatAdmission.Status.NOT_FOUND) {
			return Response.status(404).entity(null).build();
		}
		adm.throwIfRefused();
		ChatUtil.getChatTrack().add(chatReq.getUid());
		ChatRequest vChatReq = adm.getChatRequest();
		OpenAIRequest req = adm.getRequest();
		if(adm.getStatus() == ChatUtil.ChatAdmission.Status.STOP) {
			/// [stop] is a control signal: the blocking REST turn has nothing to stop and must not send
			/// "[stop]" to the model as a user message. Return the stored response unchanged.
			ChatResponse sres = ChatUtil.getChatResponse(user, req, vChatReq);
			return Response.status((sres != null ? 200 : 404)).entity(sres != null ? sres.toFullString() : null).build();
		}
		/// REST /text endpoint must block for the response — streaming is handled
		/// by the WebSocket path.  Force buffer mode regardless of chatConfig.stream.
		if(req != null) {
			req.setStream(false);
		}

		String citRef = "";
		if(vChatReq.getMessage() != null && vChatReq.getMessage().length() > 0) {
			List<String> cits = ChatUtil.getDataCitations(user, req, vChatReq);
			if(cits.size() > 0) {
				citRef = System.lineSeparator() + cits.stream().collect(Collectors.joining(System.lineSeparator()));
			}
		}
		else {
			logger.warn("Chat message is null for " + vChatReq.get(FieldNames.FIELD_NAME));
		}
		
		Chat chat = ChatUtil.getChat(user, vChatReq, Boolean.parseBoolean(context.getInitParameter("task.defer.remote")));
		/// Set chatRequestObjectId so auto-title can persist to the chatRequest record
		if (chat != null) {
			String chatReqOid = vChatReq.get(FieldNames.FIELD_OBJECT_ID);
			if (chatReqOid != null) {
				chat.setChatRequestObjectId(chatReqOid);
			}
			/// The browser's zone rides on the incoming (not the stored) request; display only.
			chat.setClientZone(ChatClock.zoneFor(chatReq));
		}

		String citDesc = "";
		if(citRef.length() > 0) {
			String citTpl = (chat.getPromptConfig() != null) ? PromptUtil.getUserCitationTemplate(chat.getPromptConfig(), chat.getChatConfig()) : null;
			if(citTpl == null || citTpl.length() == 0) {
				/// MCP blocks are self-describing; no wrapper needed
				citDesc = citRef + System.lineSeparator();
			}
			else {
			    PromptBuilderContext ctx = new PromptBuilderContext(chat.getPromptConfig(), chat.getChatConfig(), citTpl, true);
			    ctx.replace(TemplatePatternEnumType.USER_QUESTION, vChatReq.getMessage());
			    ctx.replace(TemplatePatternEnumType.USER_CITATION, citRef);
			    citDesc = ctx.template.trim();
			}

		}
		chat.continueChat(req, citDesc + vChatReq.getMessage());

		ChatResponse creq = ChatUtil.getChatResponse(user, req, vChatReq);

		return Response.status((creq != null ? 200 : 404)).entity(creq.toFullString()).build();
	}

	@RolesAllowed({"admin","user"})
	@POST
	@Path("/context/attach")
	@Produces(MediaType.APPLICATION_JSON) @Consumes(MediaType.APPLICATION_JSON)
	public Response attachContext(String json, @Context HttpServletRequest request){
		BaseRecord user = ServiceUtil.getPrincipalUser(request);

		String sessionId = null;
		String attachType = null;
		String objectId = null;
		String objectType = null;
		try {
			ObjectMapper om = new ObjectMapper();
			JsonNode body = om.readTree(json);
			sessionId = body.has("sessionId") ? body.get("sessionId").asText() : null;
			attachType = body.has("attachType") ? body.get("attachType").asText() : null;
			objectId = body.has("objectId") ? body.get("objectId").asText() : null;
			objectType = body.has("objectType") ? body.get("objectType").asText() : null;
		} catch (Exception e) {
			logger.error("Failed to parse attach request body", e);
			return Response.status(400).entity("{\"error\":\"Invalid request body\"}").build();
		}

		if (sessionId == null || attachType == null || objectId == null) {
			return Response.status(400).entity("{\"error\":\"sessionId, attachType, and objectId are required\"}").build();
		}

		try {
			Query sq = QueryUtil.createQuery(OlioModelNames.MODEL_CHAT_REQUEST, FieldNames.FIELD_OBJECT_ID, sessionId);
			sq.field(FieldNames.FIELD_ORGANIZATION_ID, user.get(FieldNames.FIELD_ORGANIZATION_ID));
			sq.planMost(false);
			BaseRecord chatReq = IOSystem.getActiveContext().getAccessPoint().find(user, sq);
			if (chatReq == null) {
				return Response.status(404).entity("{\"error\":\"Session not found\"}").build();
			}

			switch (attachType) {
				case "chatConfig": {
					BaseRecord cfg = findByObjectId(user, OlioModelNames.MODEL_CHAT_CONFIG, objectId);
					if (cfg == null) return Response.status(404).entity("{\"error\":\"Chat config not found\"}").build();
					chatReq.set("chatConfig", cfg);
					IOSystem.getActiveContext().getAccessPoint().update(user, chatReq);
					break;
				}
				case "promptConfig": {
					BaseRecord cfg = findByObjectId(user, OlioModelNames.MODEL_PROMPT_CONFIG, objectId);
					if (cfg == null) return Response.status(404).entity("{\"error\":\"Prompt config not found\"}").build();
					chatReq.set("promptConfig", cfg);
					IOSystem.getActiveContext().getAccessPoint().update(user, chatReq);
					break;
				}
				case "systemCharacter":
				case "userCharacter": {
					if (chatReq.get("chatConfig") == null) return Response.status(404).entity("{\"error\":\"Session has no chatConfig\"}").build();
					BaseRecord character = findByObjectId(user, OlioModelNames.MODEL_CHAR_PERSON, objectId);
					if (character == null) return Response.status(404).entity("{\"error\":\"Character not found\"}").build();
					/// The persona lives on the chat config: change it on this session's own copy, never a shared config
					BaseRecord chatConfig = ChatUtil.getOrForkSessionChatConfig(user, chatReq);
					if (chatConfig == null) return Response.status(403).entity("{\"error\":\"Could not create this session's chat config\"}").build();
					if (!ChatUtil.setConfigCharacter(user, chatConfig, attachType, character)) {
						return Response.status(403).entity("{\"error\":\"Could not update this session's chat config\"}").build();
					}
					break;
				}
				case "context": {
					if (objectType == null || objectType.isEmpty()) {
						return Response.status(400).entity("{\"error\":\"objectType required for context attach\"}").build();
					}
					BaseRecord contextObj = findByObjectId(user, objectType, objectId);
					if (contextObj == null) return Response.status(404).entity("{\"error\":\"Context object not found\"}").build();

					/// Backward compat: set single context/contextType for primary display
					chatReq.set("contextType", objectType);
					chatReq.set("context", contextObj);

					/// Append to persisted contextRefs list (deduplicated)
					appendContextRef(chatReq, objectType, objectId);

					/// Verify contextRefs was set before update
					List<String> preUpdateRefs = chatReq.get("contextRefs");
					logger.info("Pre-update contextRefs count: " + (preUpdateRefs != null ? preUpdateRefs.size() : "null"));

					BaseRecord updateResult = IOSystem.getActiveContext().getAccessPoint().update(user, chatReq);
					logger.info("Update result: " + (updateResult != null ? "success" : "FAILED"));

					/// A character is described live on each turn (ChatUtil.getCharacterCitation): no embedding, no summary
					if (ChatUtil.isDescribedContext(objectType)) {
						return contextResult(true, attachType, null, false);
					}

					/// Auto-vectorize if no vectors exist for this object
					autoVectorize(user, contextObj, objectType);

					/// Auto-summarize if no summary exists and object has content
					boolean summarizeStarted = autoSummarize(user, chatReq, contextObj);
					return contextResult(true, attachType, null, summarizeStarted);
				}
				case "tag": {
					BaseRecord tagObj = findByObjectId(user, ModelNames.MODEL_TAG, objectId);
					if (tagObj == null) return Response.status(404).entity("{\"error\":\"Tag not found\"}").build();

					/// Append tag to persisted contextRefs list
					appendContextRef(chatReq, ModelNames.MODEL_TAG, objectId);
					IOSystem.getActiveContext().getAccessPoint().update(user, chatReq);
					break;
				}
				default:
					return Response.status(400).entity("{\"error\":\"Invalid attachType: " + attachType + "\"}").build();
			}

			return contextResult(true, attachType, null, false);
		}
		catch (Exception e) {
			logger.error("Error attaching context", e);
			return contextResultError(e.getMessage());
		}
	}

	@RolesAllowed({"admin","user"})
	@POST
	@Path("/context/detach")
	@Produces(MediaType.APPLICATION_JSON) @Consumes(MediaType.APPLICATION_JSON)
	public Response detachContext(String json, @Context HttpServletRequest request){
		BaseRecord user = ServiceUtil.getPrincipalUser(request);

		String sessionId = null;
		String detachType = null;
		String objectId = null;
		try {
			ObjectMapper om = new ObjectMapper();
			JsonNode body = om.readTree(json);
			sessionId = body.has("sessionId") ? body.get("sessionId").asText() : null;
			detachType = body.has("detachType") ? body.get("detachType").asText() : null;
			objectId = body.has("objectId") ? body.get("objectId").asText() : null;
		} catch (Exception e) {
			logger.error("Failed to parse detach request body", e);
			return Response.status(400).entity("{\"error\":\"Invalid request body\"}").build();
		}

		if (sessionId == null || detachType == null) {
			return Response.status(400).entity("{\"error\":\"sessionId and detachType are required\"}").build();
		}

		try {
			Query sq = QueryUtil.createQuery(OlioModelNames.MODEL_CHAT_REQUEST, FieldNames.FIELD_OBJECT_ID, sessionId);
			sq.field(FieldNames.FIELD_ORGANIZATION_ID, user.get(FieldNames.FIELD_ORGANIZATION_ID));
			sq.planMost(false);
			BaseRecord chatReq = IOSystem.getActiveContext().getAccessPoint().find(user, sq);
			if (chatReq == null) {
				return Response.status(404).entity("{\"error\":\"Session not found\"}").build();
			}

			switch (detachType) {
				case "systemCharacter":
				case "userCharacter": {
					if (chatReq.get("chatConfig") == null) return Response.status(404).entity("{\"error\":\"Session has no chatConfig\"}").build();
					BaseRecord chatConfig = ChatUtil.getOrForkSessionChatConfig(user, chatReq);
					if (chatConfig == null) return Response.status(403).entity("{\"error\":\"Could not create this session's chat config\"}").build();
					if (!ChatUtil.setConfigCharacter(user, chatConfig, detachType, null)) {
						return Response.status(403).entity("{\"error\":\"Could not update this session's chat config\"}").build();
					}
					break;
				}
				case "context":
				case "tag": {
					if (objectId != null && !objectId.isEmpty()) {
						/// Remove specific ref from contextRefs by objectId
						removeContextRef(chatReq, objectId);
					}
					/// If removing the primary context, also clear context/contextType
					if ("context".equals(detachType)) {
						String primaryCtxType = chatReq.get("contextType");
						if (primaryCtxType != null) {
							BaseRecord primaryCtx = chatReq.get("context");
							String primaryOid = primaryCtx != null ? (String) primaryCtx.get(FieldNames.FIELD_OBJECT_ID) : null;
							if (objectId == null || objectId.equals(primaryOid)) {
								chatReq.set("contextType", null);
								chatReq.set("context", null);
							}
						}
					}
					IOSystem.getActiveContext().getAccessPoint().update(user, chatReq);
					break;
				}
				default:
					return Response.status(400).entity("{\"error\":\"Cannot detach " + detachType + "\"}").build();
			}

			return contextResult(false, null, detachType, false);
		}
		catch (Exception e) {
			logger.error("Error detaching context", e);
			return contextResultError(e.getMessage());
		}
	}

	@RolesAllowed({"admin","user"})
	@GET
	@Path("/context/{objectId:[A-Fa-f0-9\\-]+}")
	@Produces(MediaType.APPLICATION_JSON)
	public Response getSessionContext(@PathParam("objectId") String sessionId, @Context HttpServletRequest request){
		BaseRecord user = ServiceUtil.getPrincipalUser(request);

		try {
			Query sq = QueryUtil.createQuery(OlioModelNames.MODEL_CHAT_REQUEST, FieldNames.FIELD_OBJECT_ID, sessionId);
			sq.field(FieldNames.FIELD_ORGANIZATION_ID, user.get(FieldNames.FIELD_ORGANIZATION_ID));
			sq.planMost(false);
			BaseRecord chatReq = IOSystem.getActiveContext().getAccessPoint().find(user, sq);
			if (chatReq == null) {
				return Response.status(200).entity("{}").build();
			}

			BaseRecord ctx = RecordFactory.newInstance(OlioModelNames.MODEL_SESSION_CONTEXT);

			BaseRecord chatConfig = OlioUtil.getFullRecord(chatReq.get("chatConfig"));
			if (chatConfig != null) {
				BaseRecord ccRef = newContextRef(null,
					(String) chatConfig.get(FieldNames.FIELD_OBJECT_ID),
					(String) chatConfig.get(FieldNames.FIELD_NAME));
				/// chatConfig ref carries the model name for display
				ccRef.set("refSchema", (String) chatConfig.get("model"));
				ctx.set("chatConfig", ccRef);

				BaseRecord sysChRef = chatConfig.get("systemCharacter");
				if (sysChRef != null) {
					BaseRecord sysCh = OlioUtil.getFullRecord(sysChRef);
					if (sysCh != null) {
						ctx.set("systemCharacter", newContextRef(null,
							(String) sysCh.get(FieldNames.FIELD_OBJECT_ID),
							(String) sysCh.get(FieldNames.FIELD_NAME)));
					}
				}
				BaseRecord usrChRef = chatConfig.get("userCharacter");
				if (usrChRef != null) {
					BaseRecord usrCh = OlioUtil.getFullRecord(usrChRef);
					if (usrCh != null) {
						ctx.set("userCharacter", newContextRef(null,
							(String) usrCh.get(FieldNames.FIELD_OBJECT_ID),
							(String) usrCh.get(FieldNames.FIELD_NAME)));
					}
				}
			}

			BaseRecord pcCtxRef = chatReq.get("promptConfig");
			BaseRecord promptConfig = pcCtxRef != null ? OlioUtil.getFullRecord(pcCtxRef) : null;
			if (promptConfig != null) {
				ctx.set("promptConfig", newContextRef(null,
					(String) promptConfig.get(FieldNames.FIELD_OBJECT_ID),
					(String) promptConfig.get(FieldNames.FIELD_NAME)));
			}

			String contextType = chatReq.get("contextType");
			if (contextType != null && !contextType.isEmpty()) {
				BaseRecord contextObj = OlioUtil.getFullRecord(chatReq.get("context"));
				BaseRecord legacyRef = newContextRef(contextType, null, null);
				if (contextObj != null) {
					legacyRef.set("objectId", (String) contextObj.get(FieldNames.FIELD_OBJECT_ID));
					legacyRef.set("name", (String) contextObj.get(FieldNames.FIELD_NAME));
				}
				ctx.set("context", legacyRef);
			}

			/// Build contextRefs list with summarizing status and progress
			List<String> contextRefs = chatReq.get("contextRefs");
			Map<String, SummarizeProgress> inFlightMap = summarizingRefs.getOrDefault(sessionId, Collections.emptyMap());
			boolean anySummarizing = false;
			if (contextRefs != null && !contextRefs.isEmpty()) {
				List<BaseRecord> refList = new ArrayList<>();
				for (String ref : contextRefs) {
					try {
						BaseRecord refRec = RecordFactory.importRecord(ref);
						String refSchema = refRec.getSchema();
						String refOid = refRec.get(FieldNames.FIELD_OBJECT_ID);
						BaseRecord resolved = findByObjectId(user, refSchema, refOid);
						String resolvedName = (resolved != null && resolved.hasField(FieldNames.FIELD_NAME))
							? (String) resolved.get(FieldNames.FIELD_NAME) : null;

						BaseRecord entry = newContextRef(refSchema, refOid, resolvedName);
						SummarizeProgress progress = inFlightMap.get(refOid);
						if (progress != null) {
							entry.set("summarizing", true);
							entry.set("summaryPhase", progress.getPhase());
							entry.set("summaryCurrent", progress.getCurrent());
							entry.set("summaryTotal", progress.getTotal());
							entry.set("summaryElapsed", (int) progress.getElapsedSeconds());
							anySummarizing = true;
						}
						refList.add(entry);
					} catch (Exception e) {
						logger.warn("Error resolving contextRef: " + ref, e);
					}
				}
				ctx.set("contextRefs", refList);
			}

			if (anySummarizing) {
				ctx.set("summarizing", true);
			}

			return Response.status(200).entity(ctx.toFullString()).build();
		}
		catch (Exception e) {
			logger.error("Error reading session context", e);
			return Response.status(500).entity("{\"error\":\"" + e.getMessage() + "\"}").build();
		}
	}

	@RolesAllowed({"admin","user"})
	@POST
	@Path("/summarize/cancel")
	@Produces(MediaType.APPLICATION_JSON) @Consumes(MediaType.APPLICATION_JSON)
	public Response cancelSummarize(String json, @Context HttpServletRequest request) {
		try {
			BaseRecord user = ServiceUtil.getPrincipalUser(request);
			if (user == null) return Response.status(401).entity("{\"error\":\"Not authenticated\"}").build();

			JsonNode body = parseBody(json);
			if (body == null) return Response.status(400).entity("{\"error\":\"Invalid request body\"}").build();
			String sessionId = bodyText(body, "sessionId");
			String objectId = bodyText(body, "objectId");

			if (sessionId == null) return Response.status(400).entity("{\"error\":\"sessionId required\"}").build();
			/// Only a caller who can read the session may stop its summarizations (PBAC, as retrySummarize does).
			if (findByObjectId(user, OlioModelNames.MODEL_CHAT_REQUEST, sessionId) == null) {
				return Response.status(404).entity("{\"error\":\"Session not found\"}").build();
			}

			Map<String, SummarizeProgress> inFlight = summarizingRefs.get(sessionId);
			if (inFlight == null || inFlight.isEmpty()) {
				return Response.status(200).entity("{\"cancelled\":false,\"reason\":\"no active summarizations\"}").build();
			}

			int cancelled = 0;
			if (objectId != null) {
				/// Cancel a specific summarization
				SummarizeProgress progress = inFlight.get(objectId);
				if (progress != null && !progress.isCancelled()) {
					progress.cancel();
					cancelled++;
				}
			} else {
				/// Cancel all summarizations for this session
				for (SummarizeProgress progress : inFlight.values()) {
					if (!progress.isCancelled()) {
						progress.cancel();
						cancelled++;
					}
				}
			}
			return Response.status(200).entity("{\"cancelled\":true,\"count\":" + cancelled + "}").build();
		} catch (Exception e) {
			logger.error("Error cancelling summarization", e);
			return Response.status(500).entity("{\"error\":\"" + e.getMessage() + "\"}").build();
		}
	}

	@RolesAllowed({"admin","user"})
	@POST
	@Path("/summarize/retry")
	@Produces(MediaType.APPLICATION_JSON) @Consumes(MediaType.APPLICATION_JSON)
	public Response retrySummarize(String json, @Context HttpServletRequest request) {
		try {
			BaseRecord user = ServiceUtil.getPrincipalUser(request);
			if (user == null) return Response.status(401).entity("{\"error\":\"Not authenticated\"}").build();

			JsonNode body = parseBody(json);
			if (body == null) return Response.status(400).entity("{\"error\":\"Invalid request body\"}").build();
			String sessionId = bodyText(body, "sessionId");
			String objectId = bodyText(body, "objectId");

			if (sessionId == null || objectId == null) {
				return Response.status(400).entity("{\"error\":\"sessionId and objectId required\"}").build();
			}

			/// Load the chatRequest to get configs
			BaseRecord chatReq = findByObjectId(user, OlioModelNames.MODEL_CHAT_REQUEST, sessionId);
			if (chatReq == null) {
				return Response.status(404).entity("{\"error\":\"Session not found\"}").build();
			}
			IOSystem.getActiveContext().getReader().populate(chatReq);

			/// Find the context object
			BaseRecord contextObj = null;
			List<String> contextRefs = chatReq.get("contextRefs");
			if (contextRefs != null) {
				for (String cr : contextRefs) {
					BaseRecord ref = RecordFactory.importRecord(cr);
					if (objectId.equals(ref.get(FieldNames.FIELD_OBJECT_ID))) {
						String refSchema = ref.getSchema();
						contextObj = findByObjectId(user, refSchema, objectId);
						break;
					}
				}
			}
			if (contextObj == null) {
				return Response.status(404).entity("{\"error\":\"Context object not found in session\"}").build();
			}

			/// An explicit summarization: refused (503) when embedding or llm is off, after the session and
			/// context object are resolved, before autoSummarize (whose recreate would delete the old summary).
			ServerConfigUtil.requireEnabled(ServerConfigUtil.SERVER_EMBEDDING);
			/// Both llm tiers against the session's chatConfig (the one the summary will call).
			ChatUtil.requireLlmEnabled(user, chatReq.get("chatConfig"));

			/// Force re-summarize with recreate=true
			boolean started = autoSummarize(user, chatReq, contextObj, true);
			return Response.status(200).entity("{\"started\":" + started + "}").build();
		} catch (org.cote.accountmanager.exceptions.ServiceDisabledException e) {
			throw e;
		} catch (Exception e) {
			logger.error("Error retrying summarization", e);
			return Response.status(500).entity("{\"error\":\"" + e.getMessage() + "\"}").build();
		}
	}

	@RolesAllowed({"admin","user"})
	@GET
	@Path("/llm/active")
	@Produces(MediaType.APPLICATION_JSON)
	public Response llmActive(@Context HttpServletRequest request) {
		BaseRecord user = ServiceUtil.getPrincipalUser(request);
		if (user == null) return Response.status(401).entity("[]").build();
		try {
			List<Map<String, Object>> active = ChatListener.getAllActiveRequestInfo();
			/// Append in-flight summarization info
			List<Map<String, Object>> summInfo = new ArrayList<>();
			for (Map.Entry<String, Map<String, SummarizeProgress>> sessionEntry : summarizingRefs.entrySet()) {
				for (Map.Entry<String, SummarizeProgress> refEntry : sessionEntry.getValue().entrySet()) {
					SummarizeProgress p = refEntry.getValue();
					Map<String, Object> si = new HashMap<>();
					si.put("type", "summarization");
					si.put("sessionId", sessionEntry.getKey());
					si.put("objectId", refEntry.getKey());
					si.put("phase", p.getPhase());
					si.put("current", p.getCurrent());
					si.put("total", p.getTotal());
					si.put("elapsed", (int) p.getElapsedSeconds());
					si.put("cancelled", p.isCancelled());
					summInfo.add(si);
				}
			}
			Map<String, Object> result = new HashMap<>();
			result.put("llmRequests", active);
			result.put("summarizations", summInfo);
			result.put("bufferModeStreams", Chat.getActiveStreamCount());
			/// Phase 5.3 (ConversationQualityPlan): per-call type visibility.
			/// activeLLMCalls = streams + synchronous calls, each labeled
			/// with its kind (chat / memory:keyframe / memory:extract /
			/// interaction / compliance / autotune / titleIcon /
			/// embed:keywords / embed:topics / embed:names / embed:tags /
			/// embed:sentiment / embed:summary). Format per entry:
			///   { "id": "stream-42", "kind": "memory:keyframe", "startMs": 1234567890, "ageMs": 1234 }
			List<Map<String, Object>> activeLLMCalls = new ArrayList<>();
			long now = System.currentTimeMillis();
			for (Map.Entry<String, String> e :
					org.cote.accountmanager.util.LLMConnectionManager.snapshotActiveLLMCalls().entrySet()) {
				String marker = e.getValue();
				int bar = marker.lastIndexOf('|');
				String kind = bar > 0 ? marker.substring(0, bar) : marker;
				long startMs = 0L;
				if (bar > 0 && bar < marker.length() - 1) {
					try { startMs = Long.parseLong(marker.substring(bar + 1)); }
					catch (NumberFormatException nfe) { /* leave at 0 */ }
				}
				Map<String, Object> row = new HashMap<>();
				row.put("id", e.getKey());
				row.put("kind", kind);
				row.put("startMs", startMs);
				row.put("ageMs", startMs > 0 ? (now - startMs) : -1L);
				activeLLMCalls.add(row);
			}
			result.put("activeLLMCalls", activeLLMCalls);
			result.put("activeLLMCallCount",
				org.cote.accountmanager.util.LLMConnectionManager.getActiveLLMCallCount());
			return Response.status(200).entity(new ObjectMapper().writeValueAsString(result)).build();
		} catch (Exception e) {
			logger.error("Error listing active LLM requests", e);
			return Response.status(500).entity("{\"error\":\"" + e.getMessage() + "\"}").build();
		}
	}

	@RolesAllowed({"admin","user"})
	@POST
	@Path("/llm/abort-all")
	@Produces(MediaType.APPLICATION_JSON)
	public Response llmAbortAll(@Context HttpServletRequest request) {
		BaseRecord user = ServiceUtil.getPrincipalUser(request);
		if (user == null) return Response.status(401).entity("{\"error\":\"Not authenticated\"}").build();
		try {
			/// Stop all active LLM streams
			ChatListener.stopAllStreams();

			/// Cancel all in-flight summarizations
			int summCancelled = 0;
			for (Map<String, SummarizeProgress> sessionMap : summarizingRefs.values()) {
				for (SummarizeProgress progress : sessionMap.values()) {
					if (!progress.isCancelled()) {
						progress.cancel();
						summCancelled++;
					}
				}
			}

			int llmCount = ChatListener.getActiveRequestIds().size();
			return Response.status(200).entity("{\"stopped\":true,\"llmRequests\":" + llmCount + ",\"summarizationsCancelled\":" + summCancelled + "}").build();
		} catch (Exception e) {
			logger.error("Error aborting LLM requests", e);
			return Response.status(500).entity("{\"error\":\"" + e.getMessage() + "\"}").build();
		}
	}

	/// Create a new contextRef model instance with optional fields
	private BaseRecord newContextRef(String schema, String objectId, String name) {
		try {
			BaseRecord ref = RecordFactory.newInstance(OlioModelNames.MODEL_CONTEXT_REF);
			if (schema != null) ref.set("refSchema", schema);
			if (objectId != null) ref.set("objectId", objectId);
			if (name != null) ref.set("name", name);
			return ref;
		} catch (Exception e) {
			logger.error("Failed to create contextRef instance", e);
			return null;
		}
	}

	/// Plain JSON request bodies ({sessionId, objectId}) for the summarize cancel/retry endpoints. These used to go
	/// through RecordFactory.importRecord(ModelNames.MODEL_SELF, json): "$self" is a foreign-field marker, not a
	/// model, and its '$' broke importRecord's replaceFirst ("Illegal group reference"), so both endpoints always
	/// failed with 500 and no summarization could be stopped or re-run (found 2026-12-23).
	private static JsonNode parseBody(String json) {
		if (json == null || json.isBlank()) return null;
		try {
			JsonNode n = new ObjectMapper().readTree(json);
			return (n != null && n.isObject()) ? n : null;
		} catch (Exception e) {
			logger.warn("Invalid JSON request body: " + e.getMessage());
			return null;
		}
	}

	private static String bodyText(JsonNode body, String field) {
		JsonNode n = body.get(field);
		if (n == null || n.isNull()) return null;
		String s = n.asText();
		return (s == null || s.isBlank()) ? null : s;
	}

	private BaseRecord findByObjectId(BaseRecord user, String modelName, String objectId) {
		try {
			Query q = QueryUtil.createQuery(modelName, FieldNames.FIELD_OBJECT_ID, objectId);
			q.field(FieldNames.FIELD_ORGANIZATION_ID, user.get(FieldNames.FIELD_ORGANIZATION_ID));
			q.planMost(false);
			return IOSystem.getActiveContext().getAccessPoint().find(user, q);
		}
		catch (Exception e) {
			logger.warn("Failed to find " + modelName + " by objectId: " + objectId, e);
			return null;
		}
	}

	/// A caller-supplied token that is about to be echoed into a log line and an error body: control
	/// characters would let a request body forge a log line, and an unbounded value is reflected
	/// verbatim. Strip the controls and cap the length; the trailing marker says it was cut.
	private static final int ECHO_MAX = 32;
	private static String boundedEcho(String s) {
		if (s == null) return "";
		String t = s.trim().replaceAll("[\\p{Cntrl}]", "?");
		return t.length() <= ECHO_MAX ? t : t.substring(0, ECHO_MAX) + "...";
	}

	/// Escape a string for embedding inside a hand-built JSON string literal. Control characters
	/// (newline, tab, ...) MUST be escaped too: the chain result's mcpContext block carries literal
	/// newlines, and emitting them raw produced an unparseable `{"status":"complete",...}` body
	/// (found 2026-10-07 while adding /chain/status, which embeds that same result).
	private static String escJson(String s) {
		if (s == null) return "";
		StringBuilder sb = new StringBuilder(s.length() + 16);
		for (int i = 0; i < s.length(); i++) {
			char c = s.charAt(i);
			switch (c) {
				case '\\': sb.append("\\\\"); break;
				case '"': sb.append("\\\""); break;
				case '\n': sb.append("\\n"); break;
				case '\r': sb.append("\\r"); break;
				case '\t': sb.append("\\t"); break;
				case '\b': sb.append("\\b"); break;
				case '\f': sb.append("\\f"); break;
				default:
					if (c < 0x20) sb.append(String.format("\\u%04x", (int) c));
					else sb.append(c);
			}
		}
		return sb.toString();
	}

	/// Build a contextResult response for attach/detach operations
	private Response contextResult(boolean attached, String attachType, String detachType, boolean summarizing) {
		try {
			BaseRecord result = RecordFactory.newInstance(OlioModelNames.MODEL_CONTEXT_RESULT);
			if (attached) {
				result.set("attached", true);
				if (attachType != null) result.set("attachType", attachType);
			} else {
				result.set("detached", true);
				if (detachType != null) result.set("detachType", detachType);
			}
			if (summarizing) result.set("summarizing", true);
			return Response.status(200).entity(result.toFullString()).build();
		} catch (Exception e) {
			logger.error("Failed to build contextResult", e);
			return Response.status(200).entity("{\"attached\":" + attached + "}").build();
		}
	}

	private Response contextResultError(String message) {
		try {
			BaseRecord result = RecordFactory.newInstance(OlioModelNames.MODEL_CONTEXT_RESULT);
			result.set("error", message);
			return Response.status(500).entity(result.toFullString()).build();
		} catch (Exception e) {
			logger.error("Failed to build contextResult error", e);
			return Response.status(500).entity("{\"error\":\"" + message + "\"}").build();
		}
	}

	/// Append a serialized {schema, objectId} ref to chatRequest.contextRefs, deduplicating by objectId
	private void appendContextRef(BaseRecord chatReq, String schema, String objectId) {
		try {
			List<String> existingRefs = chatReq.get("contextRefs");
			/// Always create a new list to ensure the field is marked dirty for the update mechanism
			List<String> refs = new ArrayList<>();
			if (existingRefs != null) {
				refs.addAll(existingRefs);
			}
			/// Check for existing ref with same objectId
			for (String existing : refs) {
				try {
					BaseRecord r = RecordFactory.importRecord(existing);
					if (objectId.equals(r.get(FieldNames.FIELD_OBJECT_ID))) {
						logger.info("contextRef already attached for objectId: " + objectId);
						return; /// Already attached
					}
				} catch (Exception e) {
					logger.warn("Malformed contextRef entry: " + existing, e);
				}
			}
			String newRef = "{\"schema\":\"" + escJson(schema) + "\",\"objectId\":\"" + escJson(objectId) + "\"}";
			refs.add(newRef);
			chatReq.set("contextRefs", refs);
			logger.info("Appended contextRef: " + newRef + " (total: " + refs.size() + ")");
		} catch (Exception e) {
			logger.error("Failed to append contextRef", e);
		}
	}

	/// Remove a ref from contextRefs by objectId
	private void removeContextRef(BaseRecord chatReq, String objectId) {
		try {
			List<String> existingRefs = chatReq.get("contextRefs");
			if (existingRefs == null || existingRefs.isEmpty()) return;
			/// Always create a new list to ensure the field is marked dirty
			List<String> newRefs = new ArrayList<>();
			for (String ref : existingRefs) {
				try {
					BaseRecord r = RecordFactory.importRecord(ref);
					if (!objectId.equals(r.get(FieldNames.FIELD_OBJECT_ID))) {
						newRefs.add(ref);
					}
				} catch (Exception e) {
					newRefs.add(ref); /// Keep malformed entries
				}
			}
			chatReq.set("contextRefs", newRefs);
			logger.info("Removed contextRef for objectId: " + objectId + " (remaining: " + newRefs.size() + ")");
		} catch (Exception e) {
			logger.warn("Failed to remove contextRef", e);
		}
	}

	/// Auto-vectorize a context object if no vector store exists for it
	private void autoVectorize(BaseRecord user, BaseRecord contextObj, String objectType) {
		try {
			VectorUtil vu = IOSystem.getActiveContext().getVectorUtil();
			if (vu == null) {
				logger.warn("VectorUtil not available — skipping auto-vectorize");
				return;
			}
			if (vu.countVectorStore(contextObj) > 0) {
				logger.info("Vectors already exist for " + objectType + " " + contextObj.get(FieldNames.FIELD_OBJECT_ID) + " — skipping auto-vectorize");
				return;
			}
			String content = DocumentUtil.getStringContent(contextObj);
			if (content == null || content.isEmpty()) {
				logger.info("No string content for " + objectType + " — skipping auto-vectorize");
				return;
			}
			logger.info("Auto-vectorizing " + objectType + " " + contextObj.get(FieldNames.FIELD_OBJECT_ID));
			vu.createVectorStore(contextObj, ChunkEnumType.WORD, 500);
		} catch (Exception e) {
			logger.warn("Auto-vectorize failed for " + objectType + ": " + e.getMessage());
		}
	}

	/// Auto-summarize a context object if no summary exists.
	/// Returns true if async summarization was started.
	private boolean autoSummarize(BaseRecord user, BaseRecord chatReq, BaseRecord contextObj) {
		return autoSummarize(user, chatReq, contextObj, false);
	}

	private boolean autoSummarize(BaseRecord user, BaseRecord chatReq, BaseRecord contextObj, boolean recreate) {
		/// Quiet check FIRST - before summarizingRefs.put and runAsync below. The background trigger does nothing
		/// while embedding (or llm) is off: no placeholder is written, so it retries once the services are on.
		if (!ServerConfigUtil.isEnabled(ServerConfigUtil.SERVER_EMBEDDING) || !ServerConfigUtil.isEnabled(ServerConfigUtil.SERVER_LLM)) {
			logger.info("[SERVICE-GATE] auto-summarize skipped (embedding=" + ServerConfigUtil.isEnabled(ServerConfigUtil.SERVER_EMBEDDING)
				+ ", llm=" + ServerConfigUtil.isEnabled(ServerConfigUtil.SERVER_LLM) + ")");
			return false;
		}
		try {
			String content = DocumentUtil.getStringContent(contextObj);
			if (content == null || content.isEmpty()) {
				return false;
			}
			if (!recreate) {
				BaseRecord existingSummary = ChatUtil.getSummary(user, contextObj);
				if (existingSummary != null) {
					logger.info("Summary already exists for " + contextObj.get(FieldNames.FIELD_OBJECT_ID) + " — skipping auto-summarize");
					return false;
				}
			}
			/// Resolve chatConfig, promptTemplate, and promptConfig from the chatRequest
			/// (promptTemplate and promptConfig may be null — normal for analysis sessions)
			BaseRecord chatConfig = OlioUtil.getFullRecord(chatReq.get("chatConfig"));
			BaseRecord ptRef = chatReq.get("promptTemplate");
			BaseRecord promptTemplate = ptRef != null ? OlioUtil.getFullRecord(ptRef) : null;
			BaseRecord pcRef = chatReq.get("promptConfig");
			BaseRecord promptConfig = pcRef != null ? OlioUtil.getFullRecord(pcRef) : null;
			if (chatConfig == null) {
				logger.warn("Cannot auto-summarize: chatConfig not available on session");
				return false;
			}
			/// Tier 2 quiet check: the session chatConfig's connection must be enabled (no placeholder, no throw).
			if (!ChatUtil.isLlmEnabled(user, chatConfig)) {
				logger.info("[SERVICE-GATE] auto-summarize skipped: llm connection tier is off for the session chatConfig");
				return false;
			}
			/// promptTemplate and promptConfig are optional — the summarizer resolves
			/// its own prompt from the library "summary" promptTemplate as fallback

			String sessionId = chatReq.get(FieldNames.FIELD_OBJECT_ID);
			String objectId = contextObj.get(FieldNames.FIELD_OBJECT_ID);

			/// Check if summarization is already in-flight (e.g., triggered from another tab)
			Map<String, SummarizeProgress> inFlight = summarizingRefs.get(sessionId);
			if (inFlight != null && inFlight.containsKey(objectId)) {
				logger.info("Summarization already in-flight for " + objectId + " — skipping duplicate");
				return false;
			}

			/// Mark as in-flight with a progress tracker so the context endpoint can report status
			SummarizeProgress progress = new SummarizeProgress();
			summarizingRefs.computeIfAbsent(sessionId, k -> new ConcurrentHashMap<>()).put(objectId, progress);
			logger.info("Auto-summarizing " + objectId + " (async)");

			/// Run summarization asynchronously so the attach response returns immediately
			CompletableFuture.runAsync(() -> {
				try {
					ChatUtil.createSummary(user, chatConfig, promptTemplate, promptConfig, contextObj, recreate, progress);
					progress.setPhase("complete");
					logger.info("Auto-summarize complete for " + objectId);
				} catch (Exception e) {
					progress.setPhase("failed");
					logger.warn("Auto-summarize failed for " + objectId + ": " + e.getMessage());
				} finally {
					/// Remove from in-flight map
					Map<String, SummarizeProgress> refs = summarizingRefs.get(sessionId);
					if (refs != null) {
						refs.remove(objectId);
						if (refs.isEmpty()) {
							summarizingRefs.remove(sessionId);
						}
					}
				}
			});
			return true;
		} catch (Exception e) {
			logger.warn("Auto-summarize failed: " + e.getMessage());
			return false;
		}
	}

	/// Job-kind label for chain runs submitted to AsyncJobRegistry (visible on GET /rest/job).
	private static final String CHAIN_JOB_KIND = "chat.chain";

	/// A chain request that cannot be run, carrying the HTTP status the synchronous route should
	/// answer with. In async mode the same message becomes the job's `error` instead.
	private static final class ChainRequestException extends Exception {
		private static final long serialVersionUID = 1L;
		private final int status;
		private ChainRequestException(int status, String message) {
			super(message);
			this.status = status;
		}
	}

	/// Plan + execute one chain and return the response body the synchronous route has always
	/// produced. Shared by the synchronous and async branches of `/chain` so the two cannot drift.
	/// Transport only: planning and execution are Agent7's AgentToolManager / ChainExecutor.
	private String runChain(BaseRecord user, BaseRecord chatConfig, String planQuery, String planJson) throws ChainRequestException {
		try {
			AM7AgentTool agentTool = new AM7AgentTool(user);
			AgentToolManager toolMgr = new AgentToolManager(user, chatConfig, agentTool);
			ChainExecutor executor = toolMgr.getChainExecutor();

			BaseRecord plan;
			if (planJson != null && !planJson.isEmpty()) {
				/// Pre-built plan JSON
				plan = JSONUtil.importObject(planJson, LooseRecord.class, RecordDeserializerConfig.getUnfilteredModule());
				if (plan == null) {
					throw new ChainRequestException(400, "Invalid plan JSON");
				}
				toolMgr.preparePlanSteps(plan);
			} else {
				plan = toolMgr.createChainPlan(planQuery);
				if (plan == null) {
					throw new ChainRequestException(500, "Failed to create chain plan");
				}
			}

			executor.executeChain(plan);

			/// Build MCP context from chain results
			java.util.Map<String, Object> ctx = executor.getChainContext();
			McpContextBuilder mcpBuilder = new McpContextBuilder();
			String planName = plan.get(FieldNames.FIELD_NAME);
			mcpBuilder.addResource("am7://chain/" + (planName != null ? planName : "result"),
				"urn:am7:agent:chain-result",
				ctx, true);
			String mcpResult = mcpBuilder.build();

			return "{\"status\":\"complete\",\"planQuery\":\"" + escJson(planQuery) + "\",\"mcpContext\":\"" + escJson(mcpResult) + "\"}";
		} catch (ChainRequestException e) {
			throw e;
		} catch (Exception e) {
			logger.error("Chain execution failed for user " + user.get("name"), e);
			throw new ChainRequestException(500, "Chain execution failed: " + e.getMessage());
		}
	}

	/// POST /chat/chain — plan (or accept a pre-built `plan`) and execute an agent tool chain.
	/// `?async=true` hands the run to AsyncJobRegistry and answers `202 {jobId,status}` at once;
	/// poll `GET /chat/chain/status/{jobId}` (or the generic `GET /job/{jobId}`) for the outcome.
	/// Planning is an LLM round-trip and each step may be another, so a chain can outlive a proxy
	/// read timeout exactly like the PictureBook/ChapBook bulk operations; async is opt-in so the
	/// synchronous shape existing callers depend on is untouched.
	@RolesAllowed({"admin","user"})
	@POST
	@Path("/chain")
	@Produces(MediaType.APPLICATION_JSON) @Consumes(MediaType.APPLICATION_JSON)
	public Response chain(String json, @QueryParam("async") @DefaultValue("false") boolean async, @Context HttpServletRequest request){
		BaseRecord user = ServiceUtil.getPrincipalUser(request);

		String planQuery = null;
		String chatConfigObjectId = null;
		String planJson = null;
		try {
			ObjectMapper om = new ObjectMapper();
			JsonNode body = om.readTree(json);
			planQuery = body.has("planQuery") ? body.get("planQuery").asText() : null;
			chatConfigObjectId = body.has("chatConfigObjectId") ? body.get("chatConfigObjectId").asText() : null;
			if (body.has("plan") && !body.get("plan").isNull()) {
				JsonNode planNode = body.get("plan");
				planJson = planNode.isTextual() ? planNode.asText() : planNode.toString();
			}
		} catch (Exception e) {
			logger.error("Failed to parse chain request body", e);
			return Response.status(400).entity("{\"error\":\"Invalid chain request\"}").build();
		}

		if (planQuery == null || planQuery.isEmpty()) {
			return Response.status(400).entity("{\"error\":\"planQuery is required\"}").build();
		}

		/// Resolve chatConfig if provided (needed for AgentToolManager context)
		BaseRecord chatConfig = null;
		if (chatConfigObjectId != null && !chatConfigObjectId.isEmpty()) {
			chatConfig = OlioUtil.getFullRecord(findByObjectId(user, "olio.llm.chatConfig", chatConfigObjectId));
		}
		/// Planning and the steps are LLM calls: gate after validation and config resolution, before submit.
		/// Both llm tiers against the chain's chatConfig (a chain with no chatConfig has no connection and is refused).
		ChatUtil.requireLlmEnabled(user, chatConfig);

		if (async) {
			final BaseRecord fChatConfig = chatConfig;
			final String fPlanQuery = planQuery;
			final String fPlanJson = planJson;
			AsyncJob job;
			try {
				job = AsyncJobRegistry.submit(user, CHAIN_JOB_KIND, planQuery, j -> runChain(user, fChatConfig, fPlanQuery, fPlanJson));
			} catch (AsyncJobLimitException e) {
				return Response.status(429).entity("{\"error\":\"" + escJson(e.getMessage()) + "\"}").build();
			}
			if (job != null) {
				logger.info("Async chain execution submitted for user " + user.get("name") + ": " + planQuery + " jobId=" + job.getJobId());
				return Response.status(202).entity("{\"jobId\":\"" + job.getJobId()
					+ "\",\"status\":\"" + job.getStatus().name().toLowerCase() + "\"}").build();
			}
			/// Could not register a job (no usable principal). Run synchronously rather than
			/// silently dropping the request — same fallback as ChapBookService.
			logger.warn("Async chain execution requested but the job could not be submitted — running synchronously");
		}

		logger.info("Synchronous chain execution for user " + user.get("name") + ": " + planQuery);
		try {
			return Response.status(200).entity(runChain(user, chatConfig, planQuery, planJson)).build();
		} catch (ChainRequestException e) {
			return Response.status(e.status).entity("{\"error\":\"" + escJson(e.getMessage()) + "\"}").build();
		}
	}

	/// GET /chat/chain/status/{planId} — status of a chain submitted with `POST /chat/chain?async=true`.
	/// `planId` is the jobId that call returned (tool.plan is `ioConstraints: [undefined]`, i.e. never
	/// persisted, so a plan has no objectId to resolve; the job registry is the only durable handle).
	/// Ownership is enforced inside AsyncJobRegistry: another principal's job and an unknown id both
	/// answer 404 with `status:"unknown"`, so this cannot probe other users' runs.
	@RolesAllowed({"admin","user"})
	@GET
	@Path("/chain/status/{planId}")
	@Produces(MediaType.APPLICATION_JSON)
	public Response chainStatus(@PathParam("planId") String planId, @Context HttpServletRequest request){
		BaseRecord user = ServiceUtil.getPrincipalUser(request);
		logger.info("Chain status query for plan " + planId + " by user " + user.get("name"));

		AsyncJob job = AsyncJobRegistry.get(user, planId);
		/// The registry is shared with the PictureBook/ChapBook jobs; only a chain job's result is the JSON
		/// object this route embeds raw below, so any other kind is "unknown" here rather than a malformed body.
		if (job == null || !CHAIN_JOB_KIND.equals(job.getKind())) {
			return Response.status(404).entity("{\"planId\":\"" + escJson(planId) + "\",\"status\":\"unknown\",\"error\":\"No chain job with this id is registered for this user\"}").build();
		}
		StringBuilder sb = new StringBuilder();
		sb.append("{\"planId\":\"").append(escJson(planId)).append("\"");
		sb.append(",\"jobId\":\"").append(escJson(job.getJobId())).append("\"");
		sb.append(",\"kind\":\"").append(escJson(job.getKind())).append("\"");
		sb.append(",\"status\":\"").append(job.getStatus().name().toLowerCase()).append("\"");
		sb.append(",\"phase\":\"").append(escJson(job.getProgress().getPhase())).append("\"");
		sb.append(",\"elapsed\":").append(job.getElapsedSeconds());
		sb.append(",\"terminal\":").append(job.isTerminal());
		sb.append(",\"cancelled\":").append(job.getProgress().isCancelled());
		if (job.getError() != null) {
			sb.append(",\"error\":\"").append(escJson(job.getError())).append("\"");
		}
		if (job.getResult() != null) {
			/// The result is the same JSON object the synchronous route returns; embed it as an object.
			sb.append(",\"result\":").append(job.getResult());
		}
		sb.append("}");
		return Response.status(200).entity(sb.toString()).build();
	}

	/// Phase 15: 3-stage scene generation pipeline.
	/// Stage 1: User submits SD config via POST body (model, steps, cfg, sampler, etc.)
	/// Stage 2: Generate landscape reference image from chatConfig setting/terrain
	/// Stage 3: Composite scene — landscape as initImage + character portraits via IP-Adapter
	/// POST body: SD config JSON with sceneCreativity and skipLandscape fields
	@RolesAllowed({"admin","user"})
	@POST
	@Path("/{objectId:[A-Fa-f0-9\\-]+}/generateScene")
	@Produces(MediaType.APPLICATION_JSON) @Consumes(MediaType.APPLICATION_JSON)
	public Response generateScene(String json, @PathParam("objectId") String objectId, @Context HttpServletRequest request) {
		BaseRecord user = ServiceUtil.getPrincipalUser(request);

		/// Stage 1: Parse SD config from request body. Done first because it needs no DB access and a
		/// bad compositeMode must answer 400 before any session/config load or SD work is paid for.
		BaseRecord sdConfig = null;
		if (json != null && !json.isBlank()) {
			sdConfig = JSONUtil.importObject(json, LooseRecord.class, RecordDeserializerConfig.getFilteredModule());
		}
		if (sdConfig != null) {
			String requestedMode = null;
			try { requestedMode = sdConfig.get("compositeMode"); } catch (Exception e) { /* field may not exist */ }
			/// Reject an unrecognized mode outright: a caller who asked for "flux3" should be told, not
			/// silently given SDXL img2img. Since Phase 10 P10-3 the retired "kontext" literal is one more
			/// unrecognized mode - it gets this same 400 and SUPPORTED_MODES hint, no dedicated message.
			if (requestedMode != null && !requestedMode.isBlank() && !SceneCompositeUtil.isSupportedMode(requestedMode)) {
				String echoMode = boundedEcho(requestedMode);
				logger.warn("generateScene: unsupported compositeMode '" + echoMode + "' requested by " + user.get("name"));
				return Response.status(400).entity("{\"error\":\"Unsupported composite mode '" + escJson(echoMode)
					+ "'; expected " + SceneCompositeUtil.SUPPORTED_MODES + "\"}").build();
			}
			if (sdConfig.get("refinerModel") == null) {
				sdConfig.setValue("refinerModel", context.getInitParameter("sd.refinerModel"));
			}
		}
		/// Pipeline selection lives in Objects7 (SceneCompositeUtil), not here - this endpoint is
		/// transport. Absent/blank compositeMode resolves to classic. Resolved ONCE here, before the
		/// session lookup and before the render-path branch. resolveMode throws on a non-blank value
		/// outside SUPPORTED_MODES (Phase 10 P10-3: reject, never downgrade); the vocabulary check above
		/// already answered that case with a 400, so this catch is defence in depth for the same contract
		/// rather than a second reachable path - it keeps the route at 400, never a 500, if the two ever
		/// disagree on what a mode is.
		String compositeMode;
		try {
			compositeMode = SceneCompositeUtil.resolveMode(sdConfig);
		} catch (IllegalArgumentException e) {
			logger.warn("generateScene: " + e.getMessage() + " (" + user.get("name") + ")");
			return Response.status(400).entity("{\"error\":\"" + escJson(e.getMessage()) + "\"}").build();
		}
		/// P2-3 one model policy (V3 §16): no `sd.model` defaulting here any more - the checkpoint for
		/// each pass is resolved by PbModelPolicy against the renderer's inventory right before the
		/// pass, with the client's explicit field as the override tier. Both overrides are captured now,
		/// before any pass rewrites the config, so a later pass never mistakes an earlier pick for the
		/// client's request. A null body (no config) has nothing to write into and keeps SDUtil's own
		/// default, exactly as before.
		String clientModel = IllustrationModelPolicy.currentModel(sdConfig, PbModelTaskEnumType.LOCATION);
		String clientFlux2Model = IllustrationModelPolicy.currentModel(sdConfig, PbModelTaskEnumType.SCENE_DIRECT);

		/// 1. Load chat request — planMost(false) avoids recursive foreign-ref expansion
		/// which exceeds PostgreSQL's 100-argument limit on chatRequest → chatConfig → charPerson chains.
		/// Child objects are loaded separately via OlioUtil.getFullRecord() below.
		Query q = QueryUtil.createQuery(OlioModelNames.MODEL_CHAT_REQUEST, FieldNames.FIELD_OBJECT_ID, objectId);
		q.field(FieldNames.FIELD_ORGANIZATION_ID, user.get(FieldNames.FIELD_ORGANIZATION_ID));
		q.planMost(false);
		BaseRecord chatReqRec = IOSystem.getActiveContext().getAccessPoint().find(user, q);
		if (chatReqRec == null) {
			logger.error("generateScene: Chat request not found: " + objectId);
			return Response.status(404).entity("{\"error\":\"Chat request not found\"}").build();
		}
		ChatRequest chatReq = new ChatRequest(chatReqRec);

		/// 2. Load configs and create Chat instance
		BaseRecord chatConfig = OlioUtil.getFullRecord(chatReq.getChatConfig());
		/// A chat's prompt comes from a promptConfig OR a promptTemplate (Chat / PromptUtil accept either, and
		/// nothing below reads the promptConfig). Requiring the promptConfig refused every template-based
		/// chat with an immediate 400 (2026-12-21).
		BaseRecord promptConfig = chatReq.getPromptConfig();
		BaseRecord promptTemplate = chatReq.get("promptTemplate");
		if (chatConfig == null || (promptConfig == null && promptTemplate == null)) {
			logger.error("generateScene: Missing chatConfig, or neither promptConfig nor promptTemplate");
			return Response.status(400).entity("{\"error\":\"Missing chatConfig, or neither promptConfig nor promptTemplate\"}").build();
		}

		BaseRecord systemChar = OlioUtil.getFullRecord(chatConfig.get("systemCharacter"));
		BaseRecord userChar = OlioUtil.getFullRecord(chatConfig.get("userCharacter"));
		if (systemChar == null || userChar == null) {
			logger.error("generateScene: Both systemCharacter and userCharacter must be set on chatConfig");
			return Response.status(400).entity("{\"error\":\"Both characters must be set\"}").build();
		}

		/// Service gate: after the compositeMode 400, the session 404 and the config/character 400s, before any
		/// Chat is built or SD work starts (TestChatSceneCompositeModeGate pins this order). The scene prompt is an
		/// LLM call and the images are SD renders.
		ChatUtil.requireLlmEnabled(user, chatConfig);
		ServerConfigUtil.requireEnabled(ServerConfigUtil.SERVER_SD);

		Chat chat = ChatUtil.getChat(user, chatReq, Boolean.parseBoolean(context.getInitParameter("task.defer.remote")));

		/// 3. Load existing session to get chat history for the scene description LLM call
		OpenAIRequest req = ChatUtil.getOpenAIRequest(user, chatReq);
		if (req == null) {
			logger.error("generateScene: Failed to create OpenAIRequest");
			return Response.status(500).entity("{\"error\":\"Failed to load chat session\"}").build();
		}

		/// (Stage 1 — SD config parse — now happens at the top of this method.)

		/// Create SDUtil early — needed for both landscape and scene stages
		String apiType = context.getInitParameter("sd.server.apiType");
		String server = ServerConfigUtil.getServerUrl(ServerConfigUtil.SERVER_SD, context.getInitParameter("sd.server"));
		if (apiType == null || server == null) {
			logger.error("generateScene: sd.server.apiType or sd.server not configured");
			return Response.status(500).entity("{\"error\":\"SD server not configured\"}").build();
		}
		SDUtil sdu = new SDUtil(SDAPIEnumType.valueOf(apiType), server);
		sdu.setDeferRemote(Boolean.parseBoolean(context.getInitParameter("task.defer.remote")));
		sdu.setImageAccessUser(user);

		/// P2-7 (V3 §24.1): under chat.renderPath=v3 the scene renders through the shared illustration
		/// service - one BASE stage from a transient RenderPlan, no landscape pass, no composite. The
		/// switch is read here, at the top of the route, and nowhere below it. v3 is the default since
		/// P10-A 0; the v1 composite below stays live as the rollback (chat.renderPath=v1) and is untouched.
		if (PbRenderPath.isChatV3()) {
			return generateSceneV3(user, chat, req, sdu, sdConfig, systemChar, userChar, clientModel, clientFlux2Model, objectId);
		}

		/// Parse scene config flags from sdConfig
		boolean skipLandscape = false;
		if (sdConfig != null) {
			try { skipLandscape = (boolean) sdConfig.get("skipLandscape"); } catch (Exception e) { /* default false */ }
		}
		/// compositeMode was resolved (and an unsupported value refused) at the top of the route.
		double sceneCreativity = SceneCompositeUtil.defaultCreativity(compositeMode);
		if (sdConfig != null) {
			try {
				Double sc = sdConfig.get("sceneCreativity");
				if (sc != null) sceneCreativity = sc;
			} catch (Exception e) { /* use default */ }
		}

		/// Stage 2: Generate landscape reference image (unless skipLandscape=true)

		byte[] landscapeBytes = null;
		if (!skipLandscape) {
			String setting = null;
			String terrain = null;
			try { setting = chatConfig.get("setting"); } catch (Exception e) { /* ignore */ }
			try { terrain = chatConfig.get("terrain"); } catch (Exception e) { /* ignore */ }

			if (setting != null && !setting.isEmpty() && !"random".equalsIgnoreCase(setting)) {
				String landscapePrompt = "8k highly detailed landscape photograph, " + setting;
				if (terrain != null && !terrain.isEmpty()) {
					landscapePrompt += ", " + terrain + " terrain";
				}
				landscapePrompt += ", cinematic lighting, wide angle, no people, no text";
				logger.info("generateScene Stage 2: Generating landscape — " + landscapePrompt.substring(0, Math.min(100, landscapePrompt.length())));
				WebSocketService.chirpUser(user, new String[] {"bgActivity", "landscape", "Generating landscape..."});
				PbModelPolicy.applyWithoutBook(PbModelTaskEnumType.LOCATION, sdConfig, clientModel,
					sdu.getApiType(), sdu.getServer(), false);
				landscapeBytes = sdu.generateLandscapeBytes(landscapePrompt, null, sdConfig);
				if (landscapeBytes != null) {
					logger.info("generateScene Stage 2: Landscape generated — " + landscapeBytes.length + " bytes");
				} else {
					logger.warn("generateScene Stage 2: Landscape generation failed, falling back to text-only");
				}
			} else {
				logger.info("generateScene Stage 2: No setting on chatConfig, skipping landscape");
			}
		} else {
			logger.info("generateScene Stage 2: Skipped (skipLandscape=true)");
		}

		/// Stage 3: Composite scene — LLM scene description + character portraits + landscape reference
		WebSocketService.chirpUser(user, new String[] {"bgActivity", "landscape", "Generating scene..."});

		/// 3a. Generate the scene prompt (LLM call + prompt assembly)
		Chat.ScenePromptResult sceneResult = chat.generateScenePrompt(req, sdConfig);
		if (sceneResult == null) {
			logger.error("generateScene: Failed to generate scene prompt");
			return Response.status(500).entity("{\"error\":\"Failed to generate scene prompt\"}").build();
		}

		/// 3b–3d: Branch between the flux2 (multi-reference) and classic (Graphics2D composite) pipelines
		String groupPath = "~/Gallery/Scenes/" + sceneResult.label;
		String name = sceneResult.label;
		String sysOid = systemChar.get(FieldNames.FIELD_OBJECT_ID);
		String usrOid = userChar.get(FieldNames.FIELD_OBJECT_ID);
		List<BaseRecord> images = new java.util.ArrayList<>();

		String settingDesc = "";
		try { String s = chatConfig.get("setting"); if (s != null && !s.isEmpty()) settingDesc = s; } catch (Exception e) { /* ignore */ }

		WebSocketService.chirpUser(user, new String[] {"bgActivity", "landscape", "Compositing scene..."});

		/// One model policy (V3 §16): the scene pass resolves its checkpoint for the task the mode
		/// actually runs - SCENE_DIRECT (flux2Model) when the flux2 reference pipeline is selected and
		/// references are attached, LOCATION (model) for classic - against the renderer's
		/// inventory. The classic fallback below re-resolves for LOCATION, so a flux2 pick never leaks
		/// into the classic request.
		boolean refsAttached = (sceneResult.sysPortraitBytes != null || sceneResult.usrPortraitBytes != null
			|| landscapeBytes != null);
		if (SceneCompositeUtil.MODE_FLUX2.equals(compositeMode)) {
			PbModelPolicy.applyWithoutBook(PbModelTaskEnumType.SCENE_DIRECT, sdConfig, clientFlux2Model,
				sdu.getApiType(), sdu.getServer(), refsAttached);
		} else {
			PbModelPolicy.applyWithoutBook(PbModelTaskEnumType.LOCATION, sdConfig, clientModel,
				sdu.getApiType(), sdu.getServer(), false);
		}

		/// Request construction (mode branch, reference/init imagery) is Objects7's job — see
		/// SceneCompositeUtil, which the picture book shares so the two features cannot drift again.
		SWTxt2Img s2i = SceneCompositeUtil.buildSceneRequest(compositeMode,
			sceneResult.sysCharDesc, sceneResult.usrCharDesc, sceneResult.sceneDesc, settingDesc, null,
			sceneResult.prompt, sceneResult.negativePrompt,
			sceneResult.sysPortraitBytes, sceneResult.usrPortraitBytes, landscapeBytes,
			sceneCreativity, sdConfig);
		if (s2i == null) {
			/// Unreachable for any mode resolveMode can return (the two supported modes pass and anything
			/// else was 400'd above); kept as a defensive guard so a future mode added to resolveMode but
			/// not buildSceneRequest fails loudly with the mode named instead of an NPE.
			logger.error("generateScene: could not build a request for compositeMode=" + compositeMode);
			return Response.status(500).entity("{\"error\":\"No scene pipeline for composite mode '" + escJson(compositeMode)
				+ "'; expected " + SceneCompositeUtil.SUPPORTED_MODES + "\"}").build();
		}
		images = sdu.createSceneImage(user, groupPath, name, s2i, sysOid, usrOid);

		/// Reference-based modes can return a technically-valid empty result; fall back to classic
		/// rather than failing the scene outright. Unchanged behavior, just no longer mode-specific.
		if (images.isEmpty() && !SceneCompositeUtil.MODE_CLASSIC.equals(compositeMode)) {
			logger.warn("generateScene: " + compositeMode + " pipeline produced no images — falling back to classic");
			PbModelPolicy.applyWithoutBook(PbModelTaskEnumType.LOCATION, sdConfig, clientModel,
				sdu.getApiType(), sdu.getServer(), false);
			SWTxt2Img fallback = SceneCompositeUtil.buildSceneRequest(SceneCompositeUtil.MODE_CLASSIC,
				sceneResult.sysCharDesc, sceneResult.usrCharDesc, sceneResult.sceneDesc, settingDesc, null,
				sceneResult.prompt, sceneResult.negativePrompt,
				sceneResult.sysPortraitBytes, sceneResult.usrPortraitBytes, landscapeBytes,
				SceneCompositeUtil.defaultCreativity(SceneCompositeUtil.MODE_CLASSIC), sdConfig);
			images = sdu.createSceneImage(user, groupPath, name, fallback, sysOid, usrOid);
		}

		if (images.isEmpty()) {
			logger.error("generateScene: No images generated");
			return Response.status(500).entity("{\"error\":\"No images generated\"}").build();
		}

		/// Notify via WebSocket and clear bgActivity
		String imageOid = images.get(0).get(FieldNames.FIELD_OBJECT_ID);
		WebSocketService.chirpUser(user, new String[] {"sceneImage", objectId, imageOid});
		WebSocketService.chirpUser(user, new String[] {"bgActivity", "", ""});

		/// Return first image record, tagged with the path that produced it
		return Response.status(200).entity(withRender(images.get(0), ChatSceneRenderUtil.describeV1())).build();
	}

	/// The v3 scene route (P2-7): LLM scene prompt as before, then one planned BASE render through the
	/// shared illustration service. Every failure is a RenderFailure carrying its own HTTP status
	/// (401/409/500/503) and the bgActivity chirp is always cleared. The response is the persisted
	/// data record plus a `render` block (renderPath, strategy, compiledPrompt, model, canvas,
	/// references, degradations, configNotApplied, ...) so the client can show what the plan path did
	/// and did not honour from the saved SD config. The two portraits ride as reference images when the
	/// SCENE_DIRECT pick (clientFlux2Model = the client's flux2Model override) resolves (P10-C 3).
	private Response generateSceneV3(BaseRecord user, Chat chat, OpenAIRequest req, SDUtil sdu, BaseRecord sdConfig,
			BaseRecord systemChar, BaseRecord userChar, String clientModel, String clientFlux2Model, String objectId) {
		WebSocketService.chirpUser(user, new String[] {"bgActivity", "landscape", "Generating scene..."});
		Chat.ScenePromptResult sceneResult = chat.generateScenePrompt(req, sdConfig);
		if (sceneResult == null) {
			logger.error("generateScene(v3): Failed to generate scene prompt");
			WebSocketService.chirpUser(user, new String[] {"bgActivity", "", ""});
			return Response.status(500).entity("{\"error\":\"Failed to generate scene prompt\"}").build();
		}
		String sysOid = systemChar.get(FieldNames.FIELD_OBJECT_ID);
		String usrOid = userChar.get(FieldNames.FIELD_OBJECT_ID);
		WebSocketService.chirpUser(user, new String[] {"bgActivity", "landscape", "Rendering scene..."});
		ChatSceneRenderUtil.ChatSceneRender render;
		try {
			render = ChatSceneRenderUtil.render(user, sdu, sdConfig, sceneResult, sysOid, usrOid, clientModel, clientFlux2Model);
		} catch (ChatSceneRenderUtil.RenderFailure f) {
			logger.error("generateScene(v3): " + f.getStatus() + " " + f.getMessage());
			WebSocketService.chirpUser(user, new String[] {"bgActivity", "", ""});
			return Response.status(f.getStatus()).entity("{\"error\":\"" + escJson(f.getMessage()) + "\"}").build();
		} catch (RuntimeException e) {
			logger.error("generateScene(v3): unexpected failure", e);
			WebSocketService.chirpUser(user, new String[] {"bgActivity", "", ""});
			return Response.status(500).entity("{\"error\":\"Scene render failed\"}").build();
		}
		String imageOid = render.getData().get(FieldNames.FIELD_OBJECT_ID);
		WebSocketService.chirpUser(user, new String[] {"sceneImage", objectId, imageOid});
		WebSocketService.chirpUser(user, new String[] {"bgActivity", "", ""});
		return Response.status(200).entity(withRender(render.getData(), render.describe())).build();
	}

	/// The data record's full JSON with a `render` block added; falls back to the bare record if the
	/// record JSON cannot be re-read (it is Jackson output, so that would be a serializer defect).
	private static String withRender(BaseRecord data, Map<String, Object> render) {
		String base = data.toFullString();
		try {
			ObjectMapper om = new ObjectMapper();
			JsonNode node = om.readTree(base);
			if (node instanceof ObjectNode) {
				((ObjectNode) node).set("render", om.valueToTree(render));
				return om.writeValueAsString(node);
			}
		} catch (Exception e) {
			logger.warn("generateScene: could not attach render block: " + e.getMessage());
		}
		return base;
	}

}
