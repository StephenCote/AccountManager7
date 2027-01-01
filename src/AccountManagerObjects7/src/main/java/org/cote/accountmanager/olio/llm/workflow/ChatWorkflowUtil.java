package org.cote.accountmanager.olio.llm.workflow;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.cote.accountmanager.olio.llm.MemoryMarkerStore;
import org.cote.accountmanager.io.IOSystem;
import org.cote.accountmanager.io.ParameterList;
import org.cote.accountmanager.io.Query;
import org.cote.accountmanager.io.QueryUtil;
import org.cote.accountmanager.olio.llm.ChatLibraryUtil;
import org.cote.accountmanager.olio.schema.OlioModelNames;
import org.cote.accountmanager.record.BaseRecord;
import org.cote.accountmanager.record.LooseRecord;
import org.cote.accountmanager.record.RecordDeserializerConfig;
import org.cote.accountmanager.record.RecordFactory;
import org.cote.accountmanager.schema.FieldNames;
import org.cote.accountmanager.schema.ModelNames;
import org.cote.accountmanager.util.JSONUtil;
import org.cote.accountmanager.util.ResourceUtil;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;

/// Chat workflow records: resolution for a turn, the per-conversation instance, the shipped library definitions, and
/// copying. Every read is AS THE CALLER through AccessPoint (PBAC); the only creates are explicit writes as the caller
/// (a workflow in a group the caller may write, the instance on the caller's own turn). Read paths never create
/// (architecture.md): a missing library workflow is reported, not seeded.
public final class ChatWorkflowUtil {
	private static final Logger logger = LogManager.getLogger(ChatWorkflowUtil.class);

	public static final String LIBRARY_WORKFLOWS = "Workflows";
	public static final String STANDARD = "standard";
	public static final String USER_WORKFLOW_PATH = "~/Chat/Workflows";
	public static final String INSTANCE_PATH = "~/Chat/WorkflowInstances";
	public static final String RESOURCE_PREFIX = "olio/llm/workflows/workflow.";
	public static final String RESOURCE_SUFFIX = ".json";
	/// Shipped library workflows (olio/llm/workflows/workflow.<name>.json), seeded by /chat/library/init.
	private static final String[] RESOURCE_NAMES = {STANDARD, "generalChat", "rpg", "behavioral", "coding", "analysis"};

	public static final String LIBRARY_NOT_INITIALIZED = "Chat library not initialized: there is no /Library/Workflows/" + STANDARD
		+ " workflow. An administrator must run the chat library init (POST /rest/chat/library/init).";

	public static final String[] WORKFLOW_FIELDS = {FieldNames.FIELD_ID, FieldNames.FIELD_OBJECT_ID, FieldNames.FIELD_URN, FieldNames.FIELD_NAME,
		FieldNames.FIELD_DESCRIPTION, FieldNames.FIELD_GROUP_ID, FieldNames.FIELD_GROUP_PATH, FieldNames.FIELD_ORGANIZATION_ID, FieldNames.FIELD_OWNER_ID,
		"steps", "edges", "graphVersion", "workflowStatus"};
	private static final String[] INSTANCE_FIELDS = {FieldNames.FIELD_ID, FieldNames.FIELD_OBJECT_ID, FieldNames.FIELD_NAME, FieldNames.FIELD_GROUP_ID,
		FieldNames.FIELD_ORGANIZATION_ID, FieldNames.FIELD_OWNER_ID, "workflow", "turnCount", "state", "lastTrace"};
	private static final String[] CHAT_REQUEST_FIELDS = {FieldNames.FIELD_ID, FieldNames.FIELD_OBJECT_ID, FieldNames.FIELD_NAME, FieldNames.FIELD_GROUP_ID,
		FieldNames.FIELD_ORGANIZATION_ID, FieldNames.FIELD_OWNER_ID, "workflow", "workflowInstance", "chatConfig"};

	private static final ObjectMapper MAPPER = new ObjectMapper().configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, false);

	private ChatWorkflowUtil() {}

	// ---------------------------------------------------------------------------------------------- JSON helpers

	public static Map<String, Object> parseObject(String json) {
		if (json == null || json.isBlank()) return new LinkedHashMap<>();
		try {
			Map<String, Object> m = MAPPER.readValue(json, new TypeReference<LinkedHashMap<String, Object>>() {});
			return m != null ? m : new LinkedHashMap<>();
		}
		catch (Exception e) {
			throw new IllegalArgumentException("not a JSON object: " + e.getMessage());
		}
	}

	public static String toJson(Object o) {
		try {
			return MAPPER.writeValueAsString(o);
		}
		catch (Exception e) {
			throw new IllegalStateException(e);
		}
	}

	@SuppressWarnings("unchecked")
	public static Map<String, Object> deepCopy(Map<String, Object> m) {
		return (Map<String, Object>) (Object) parseObject(toJson(m));
	}

	static long idOf(BaseRecord rec) {
		if (rec == null) return 0L;
		try {
			Long id = rec.get(FieldNames.FIELD_ID);
			return id != null ? id : 0L;
		}
		catch (Exception e) {
			return 0L;
		}
	}

	// ---------------------------------------------------------------------------------------------- reads (as the caller)

	public static BaseRecord findWorkflowById(BaseRecord user, long id) {
		if (id <= 0L) return null;
		Query q = QueryUtil.createQuery(OlioModelNames.MODEL_WORKFLOW, FieldNames.FIELD_ID, id);
		q.field(FieldNames.FIELD_ORGANIZATION_ID, user.get(FieldNames.FIELD_ORGANIZATION_ID));
		q.setRequest(WORKFLOW_FIELDS);
		q.setCache(false);
		return IOSystem.getActiveContext().getAccessPoint().find(user, q);
	}

	public static BaseRecord findWorkflow(BaseRecord user, String objectId) {
		if (objectId == null || objectId.isBlank()) return null;
		Query q = QueryUtil.createQuery(OlioModelNames.MODEL_WORKFLOW, FieldNames.FIELD_OBJECT_ID, objectId);
		q.field(FieldNames.FIELD_ORGANIZATION_ID, user.get(FieldNames.FIELD_ORGANIZATION_ID));
		q.setRequest(WORKFLOW_FIELDS);
		q.setCache(false);
		return IOSystem.getActiveContext().getAccessPoint().find(user, q);
	}

	/// /Library/Workflows/<name>, read as the caller. Find-only: null when the library or the entry does not exist.
	public static BaseRecord findLibraryWorkflow(BaseRecord user, String name) {
		BaseRecord dir = ChatLibraryUtil.findLibraryDir(user, LIBRARY_WORKFLOWS);
		if (dir == null) return null;
		Query q = QueryUtil.createQuery(OlioModelNames.MODEL_WORKFLOW, FieldNames.FIELD_NAME, name);
		q.field(FieldNames.FIELD_GROUP_ID, dir.get(FieldNames.FIELD_ID));
		q.field(FieldNames.FIELD_ORGANIZATION_ID, user.get(FieldNames.FIELD_ORGANIZATION_ID));
		q.setRequest(WORKFLOW_FIELDS);
		q.setCache(false);
		return IOSystem.getActiveContext().getAccessPoint().find(user, q);
	}

	public static BaseRecord findChatRequest(BaseRecord user, String objectId) {
		if (user == null || objectId == null) return null;
		Query q = QueryUtil.createQuery(OlioModelNames.MODEL_CHAT_REQUEST, FieldNames.FIELD_OBJECT_ID, objectId);
		q.field(FieldNames.FIELD_ORGANIZATION_ID, user.get(FieldNames.FIELD_ORGANIZATION_ID));
		q.setRequest(CHAT_REQUEST_FIELDS);
		q.setCache(false);
		return IOSystem.getActiveContext().getAccessPoint().find(user, q);
	}

	public static BaseRecord findInstanceById(BaseRecord user, long id) {
		if (id <= 0L) return null;
		Query q = QueryUtil.createQuery(OlioModelNames.MODEL_WORKFLOW_INSTANCE, FieldNames.FIELD_ID, id);
		q.field(FieldNames.FIELD_ORGANIZATION_ID, user.get(FieldNames.FIELD_ORGANIZATION_ID));
		q.setRequest(INSTANCE_FIELDS);
		q.setCache(false);
		return IOSystem.getActiveContext().getAccessPoint().find(user, q);
	}

	/// Which workflow a turn runs (✓ ChatWorkflowDesign §4.1): chatRequest.workflow, then chatConfig.workflow, then the
	/// library standard workflow. A referenced workflow the caller cannot read is an error (403), never a silent
	/// fallback to the next source. A missing library standard is "library not initialized" (409); nothing is created.
	public static BaseRecord resolveWorkflow(BaseRecord user, BaseRecord chatRequest, BaseRecord chatConfig) {
		BaseRecord reqRef = chatRequest != null && chatRequest.hasField("workflow") ? chatRequest.get("workflow") : null;
		if (idOf(reqRef) > 0L) {
			BaseRecord wf = findWorkflowById(user, idOf(reqRef));
			if (wf == null) throw new WorkflowException(403, "The session's workflow (id " + idOf(reqRef) + ") is not readable by this user");
			return wf;
		}
		BaseRecord cfgRef = chatConfig != null && chatConfig.hasField("workflow") ? chatConfig.get("workflow") : null;
		if (idOf(cfgRef) > 0L) {
			BaseRecord wf = findWorkflowById(user, idOf(cfgRef));
			if (wf == null) throw new WorkflowException(403, "The chat config's workflow (id " + idOf(cfgRef) + ") is not readable by this user");
			return wf;
		}
		BaseRecord std = findLibraryWorkflow(user, STANDARD);
		if (std == null) throw new WorkflowException(409, LIBRARY_NOT_INITIALIZED);
		return std;
	}

	/// Where the resolved workflow came from, for the trace and GET /chat/{oid}/workflow.
	public static String resolutionSource(BaseRecord chatRequest, BaseRecord chatConfig) {
		BaseRecord reqRef = chatRequest != null && chatRequest.hasField("workflow") ? chatRequest.get("workflow") : null;
		if (idOf(reqRef) > 0L) return "session";
		BaseRecord cfgRef = chatConfig != null && chatConfig.hasField("workflow") ? chatConfig.get("workflow") : null;
		if (idOf(cfgRef) > 0L) return "chatConfig";
		return "library";
	}

	// ---------------------------------------------------------------------------------------------- instance (turn write path)

	/// The conversation's workflow instance, created AS THE USER on its first turn (§4.8: the turn is already a write as
	/// the user). Returns null only when the caller may not write it; the turn then runs with transient state.
	public static BaseRecord getCreateInstance(BaseRecord user, BaseRecord chatRequest, BaseRecord workflow) {
		if (user == null || chatRequest == null) return null;
		BaseRecord ref = chatRequest.hasField("workflowInstance") ? chatRequest.get("workflowInstance") : null;
		if (idOf(ref) > 0L) {
			BaseRecord inst = findInstanceById(user, idOf(ref));
			if (inst != null) return inst;
			logger.warn("Workflow instance " + idOf(ref) + " of chatRequest " + chatRequest.get(FieldNames.FIELD_OBJECT_ID) + " is not readable; creating a new one");
		}
		String name = "Instance " + chatRequest.get(FieldNames.FIELD_OBJECT_ID);
		try {
			BaseRecord dir = IOSystem.getActiveContext().getPathUtil().makePath(user, ModelNames.MODEL_GROUP, INSTANCE_PATH, "DATA", user.get(FieldNames.FIELD_ORGANIZATION_ID));
			BaseRecord inst = null;
			if (dir != null) {
				Query q = QueryUtil.createQuery(OlioModelNames.MODEL_WORKFLOW_INSTANCE, FieldNames.FIELD_NAME, name);
				q.field(FieldNames.FIELD_GROUP_ID, dir.get(FieldNames.FIELD_ID));
				q.field(FieldNames.FIELD_ORGANIZATION_ID, user.get(FieldNames.FIELD_ORGANIZATION_ID));
				q.setRequest(INSTANCE_FIELDS);
				q.setCache(false);
				inst = IOSystem.getActiveContext().getAccessPoint().find(user, q);
			}
			if (inst == null) {
				ParameterList plist = ParameterList.newParameterList(FieldNames.FIELD_PATH, INSTANCE_PATH);
				plist.parameter(FieldNames.FIELD_NAME, name);
				BaseRecord ninst = IOSystem.getActiveContext().getFactory().newInstance(OlioModelNames.MODEL_WORKFLOW_INSTANCE, user, null, plist);
				ninst.set("workflow", workflow);
				ninst.set("turnCount", 0);
				ninst.set("state", "{}");
				BaseRecord created = IOSystem.getActiveContext().getAccessPoint().create(user, ninst);
				if (created == null) {
					logger.error("Could not create the workflow instance for chatRequest " + chatRequest.get(FieldNames.FIELD_OBJECT_ID));
					return null;
				}
				inst = findInstanceById(user, idOf(created));
				if (inst == null) inst = created;
			}
			BaseRecord patch = RecordFactory.newInstance(OlioModelNames.MODEL_CHAT_REQUEST, new String[] {FieldNames.FIELD_ID, FieldNames.FIELD_OBJECT_ID, "workflowInstance"});
			patch.set(FieldNames.FIELD_ID, chatRequest.get(FieldNames.FIELD_ID));
			patch.set(FieldNames.FIELD_OBJECT_ID, chatRequest.get(FieldNames.FIELD_OBJECT_ID));
			patch.set("workflowInstance", inst);
			if (IOSystem.getActiveContext().getAccessPoint().update(user, patch) == null) {
				logger.error("Could not attach workflow instance " + inst.get(FieldNames.FIELD_OBJECT_ID) + " to chatRequest " + chatRequest.get(FieldNames.FIELD_OBJECT_ID));
			}
			return inst;
		}
		catch (Exception e) {
			logger.error("Workflow instance create failed: " + e.getMessage());
			return null;
		}
	}

	/// The end-of-turn PATCH failed against the instance the turn was bound to: re-read the session as the user and
	/// resolve its instance again (an existing readable one, else a new one attached to the session — the same write path
	/// as the first turn's). Null when the session is not readable or no instance can be written.
	public static BaseRecord repairInstance(BaseRecord user, String chatRequestObjectId, BaseRecord workflow) {
		if (user == null || chatRequestObjectId == null) return null;
		BaseRecord chatReq = findChatRequest(user, chatRequestObjectId);
		if (chatReq == null) return null;
		return getCreateInstance(user, chatReq, workflow);
	}

	/// End-of-turn PATCH: identity + workflow + turnCount + lastTrace (never state; that has its own writer).
	public static boolean persistTurn(BaseRecord user, BaseRecord instance, BaseRecord workflow, int turnCount, String traceJson) {
		if (user == null || instance == null) return false;
		try {
			BaseRecord patch = RecordFactory.newInstance(OlioModelNames.MODEL_WORKFLOW_INSTANCE, new String[] {FieldNames.FIELD_ID, FieldNames.FIELD_OBJECT_ID, "workflow", "turnCount", "lastTrace"});
			patch.set(FieldNames.FIELD_ID, instance.get(FieldNames.FIELD_ID));
			patch.set(FieldNames.FIELD_OBJECT_ID, instance.get(FieldNames.FIELD_OBJECT_ID));
			patch.set("workflow", workflow != null && idOf(workflow) > 0L ? workflow : null);
			patch.set("turnCount", turnCount);
			patch.set("lastTrace", traceJson);
			if (IOSystem.getActiveContext().getAccessPoint().update(user, patch) == null) {
				logger.error("Workflow instance turn update was refused for " + instance.get(FieldNames.FIELD_OBJECT_ID));
				return false;
			}
			return true;
		}
		catch (Exception e) {
			logger.error("Workflow instance turn update failed: " + e.getMessage());
			return false;
		}
	}

	/// POST /chat/{oid}/workflow/reset: clear the conversation's step state (cadence markers). Returns false when the
	/// conversation has no instance or the caller may not update it.
	public static boolean resetInstance(BaseRecord user, String chatRequestObjectId) {
		BaseRecord chatReq = findChatRequest(user, chatRequestObjectId);
		if (chatReq == null) return false;
		BaseRecord inst = findInstanceById(user, idOf(chatReq.get("workflowInstance")));
		if (inst == null) return false;
		return new InstanceState(user, inst, null).clear();
	}

	/// A memory of this session was deleted: rewind the memory.extract cadence marker(s) of the session's instance to 0
	/// so the next trigger re-extracts from the start. `conversationId` is the memory's conversationId — the chatRequest
	/// objectId for memories written since W2. Older memories carry a chatConfig objectId; no session matches and
	/// nothing is written. Returns the number of step markers rewound.
	/// instance.state key of the manual-extraction marker on a workflow with no memory.extract step.
	public static final String MANUAL_EXTRACT_KEY = "manualExtract";

	public static int resetMemoryMarker(BaseRecord user, String conversationId) {
		int n = 0;
		for (MemoryMarkerStore ms : extractionMarkers(user, conversationId)) {
			if (ms.set(0)) n++;
		}
		return n;
	}

	/// The session's memory.extract cadence marker (the first enabled memory.extract step of the resolved workflow), for
	/// callers outside a turn (POST /memory/extract). Null when the session has no instance or no such step.
	public static MemoryMarkerStore extractionMarker(BaseRecord user, String chatRequestObjectId) {
		List<MemoryMarkerStore> l = extractionMarkers(user, chatRequestObjectId);
		return l.isEmpty() ? null : l.get(0);
	}

	private static List<MemoryMarkerStore> extractionMarkers(BaseRecord user, String chatRequestObjectId) {
		List<MemoryMarkerStore> out = new java.util.ArrayList<>();
		if (user == null || chatRequestObjectId == null || chatRequestObjectId.isBlank()) return out;
		BaseRecord chatReq = findChatRequest(user, chatRequestObjectId);
		if (chatReq == null) return out;
		BaseRecord inst = findInstanceById(user, idOf(chatReq.get("workflowInstance")));
		if (inst == null) return out;
		BaseRecord cfg = null;
		BaseRecord cfgRef = chatReq.get("chatConfig");
		if (idOf(cfgRef) > 0L) {
			Query q = QueryUtil.createQuery(OlioModelNames.MODEL_CHAT_CONFIG, FieldNames.FIELD_ID, idOf(cfgRef));
			q.field(FieldNames.FIELD_ORGANIZATION_ID, user.get(FieldNames.FIELD_ORGANIZATION_ID));
			q.setRequest(new String[] {FieldNames.FIELD_ID, FieldNames.FIELD_OBJECT_ID, FieldNames.FIELD_GROUP_ID, "workflow"});
			q.setCache(false);
			cfg = IOSystem.getActiveContext().getAccessPoint().find(user, q);
		}
		BaseRecord wf;
		try {
			wf = resolveWorkflow(user, chatReq, cfg);
		}
		catch (WorkflowException e) {
			return out;
		}
		InstanceState st = new InstanceState(user, inst, safeParse(inst.get("state")));
		for (StepInstance si : WorkflowEngine.resolveSteps(user, wf)) {
			if (si.isEnabled() && "memory.extract".equals(si.getStepType())) out.add(st.markerStore(si.getKey()));
		}
		/// No memory.extract step (an episode workflow: standard, rpg): manual extraction keeps its own marker, so repeated
		/// POST /memory/extract calls continue from where the last one stopped instead of re-extracting from message 1.
		if (out.isEmpty()) out.add(st.markerStore(MANUAL_EXTRACT_KEY));
		return out;
	}

	// ---------------------------------------------------------------------------------------------- shipped definitions

	public static String[] getResourceWorkflowNames() {
		return RESOURCE_NAMES.clone();
	}

	/// The shipped workflow resource as a record template (no identity), or null.
	public static BaseRecord loadResourceWorkflow(String name) {
		String json = ResourceUtil.getInstance().getResource(RESOURCE_PREFIX + name + RESOURCE_SUFFIX);
		if (json == null) {
			logger.warn("Workflow resource not found: " + name);
			return null;
		}
		return JSONUtil.importObject(json, LooseRecord.class, RecordDeserializerConfig.getUnfilteredModule());
	}

	private static final Map<String, BaseRecord> RESOURCE_CACHE = new java.util.concurrent.ConcurrentHashMap<>();

	/// Shipped definition, parsed once (DIRECT turns run it). Callers must not modify the returned record.
	public static BaseRecord getResourceWorkflow(String name) {
		return RESOURCE_CACHE.computeIfAbsent(name, k -> {
			BaseRecord r = loadResourceWorkflow(k);
			if (r == null) throw new WorkflowException(500, "Shipped workflow resource missing: " + k);
			return r;
		});
	}

	// ---------------------------------------------------------------------------------------------- writes (as the caller)

	/// The group a user workflow is written to. A path under the caller's home (~/...) is created on demand, as the caller;
	/// any other path must already exist and the create itself is then authorized by PBAC on that group.
	public static BaseRecord resolveWriteGroup(BaseRecord user, String groupPath) {
		String path = (groupPath == null || groupPath.isBlank()) ? USER_WORKFLOW_PATH : groupPath.trim();
		long orgId = user.get(FieldNames.FIELD_ORGANIZATION_ID);
		if (path.startsWith("~/") || path.equals("~")) {
			return IOSystem.getActiveContext().getPathUtil().makePath(user, ModelNames.MODEL_GROUP, path, "DATA", orgId);
		}
		return IOSystem.getActiveContext().getPathUtil().findPath(user, ModelNames.MODEL_GROUP, path, "DATA", orgId);
	}

	/// Create a workflow as the caller from a template record (steps / edges / description), named `name` in `groupPath`.
	public static BaseRecord createWorkflow(BaseRecord user, BaseRecord template, String name, String groupPath) {
		BaseRecord dir = resolveWriteGroup(user, groupPath);
		if (dir == null) {
			throw new WorkflowException(404, "Group not found: " + groupPath);
		}
		try {
			ParameterList plist = ParameterList.newParameterList(FieldNames.FIELD_PATH, dir.get(FieldNames.FIELD_PATH));
			plist.parameter(FieldNames.FIELD_NAME, name);
			BaseRecord wf = IOSystem.getActiveContext().getFactory().newInstance(OlioModelNames.MODEL_WORKFLOW, user, null, plist);
			if (template != null) {
				wf.set("steps", copyEmbedded(template, "steps", OlioModelNames.MODEL_WORKFLOW_STEP));
				wf.set("edges", copyEmbedded(template, "edges", OlioModelNames.MODEL_WORKFLOW_EDGE));
				if (template.hasField(FieldNames.FIELD_DESCRIPTION) && template.get(FieldNames.FIELD_DESCRIPTION) != null) {
					wf.set(FieldNames.FIELD_DESCRIPTION, template.get(FieldNames.FIELD_DESCRIPTION));
				}
			}
			wf.set("graphVersion", 1);
			List<String> errors = WorkflowEngine.validate(user, wf);
			wf.set("workflowStatus", errors.isEmpty() ? "valid" : "invalid");
			BaseRecord created = IOSystem.getActiveContext().getAccessPoint().create(user, wf);
			if (created == null) {
				throw new WorkflowException(403, "Not permitted to create a workflow in " + dir.get(FieldNames.FIELD_PATH));
			}
			return findWorkflowById(user, idOf(created));
		}
		catch (WorkflowException e) {
			throw e;
		}
		catch (Exception e) {
			throw new WorkflowException(500, "Workflow create failed: " + e.getMessage(), e);
		}
	}

	/// "Copy from library" (and copy of any readable workflow): read the source as the caller, write the copy as the caller.
	public static BaseRecord copyWorkflow(BaseRecord user, String sourceObjectId, String name, String groupPath) {
		BaseRecord src = findWorkflow(user, sourceObjectId);
		if (src == null) {
			throw new WorkflowException(404, "Workflow not found or not readable: " + sourceObjectId);
		}
		String n = (name == null || name.isBlank()) ? src.get(FieldNames.FIELD_NAME) + " copy" : name.trim();
		return createWorkflow(user, src, n, groupPath);
	}

	/// Deep copy of an embedded model list (steps / edges) into fresh records of `model`.
	public static List<BaseRecord> copyEmbedded(BaseRecord src, String field, String model) {
		List<BaseRecord> out = new ArrayList<>();
		if (src == null || !src.hasField(field)) return out;
		List<BaseRecord> items = src.get(field);
		if (items == null) return out;
		for (BaseRecord it : items) {
			try {
				BaseRecord n = RecordFactory.newInstance(model);
				for (org.cote.accountmanager.model.field.FieldType ft : it.getFields()) {
					if (n.hasField(ft.getName())) {
						n.setValue(ft.getName(), it.get(ft.getName()));
					}
				}
				out.add(n);
			}
			catch (Exception e) {
				throw new WorkflowException(500, "Could not copy " + field + ": " + e.getMessage(), e);
			}
		}
		return out;
	}

	/// A shared workflowStepDef, read as the caller (null when not readable).
	public static BaseRecord findStepDef(BaseRecord user, String objectId) {
		if (objectId == null || objectId.isBlank()) return null;
		Query q = QueryUtil.createQuery(OlioModelNames.MODEL_WORKFLOW_STEP_DEF, FieldNames.FIELD_OBJECT_ID, objectId);
		q.field(FieldNames.FIELD_ORGANIZATION_ID, user.get(FieldNames.FIELD_ORGANIZATION_ID));
		q.setRequest(new String[] {FieldNames.FIELD_ID, FieldNames.FIELD_OBJECT_ID, FieldNames.FIELD_NAME, FieldNames.FIELD_GROUP_ID, FieldNames.FIELD_ORGANIZATION_ID, FieldNames.FIELD_OWNER_ID,
			"stepType", "phase", "condition", "params", "chatConfigRef", "promptTemplateRef", "onError", "timeoutSeconds"});
		q.setCache(false);
		return IOSystem.getActiveContext().getAccessPoint().find(user, q);
	}

	public static BaseRecord findChatConfig(BaseRecord user, String objectId) {
		if (objectId == null || objectId.isBlank()) return null;
		Query q = QueryUtil.createQuery(OlioModelNames.MODEL_CHAT_CONFIG, FieldNames.FIELD_OBJECT_ID, objectId);
		q.field(FieldNames.FIELD_ORGANIZATION_ID, user.get(FieldNames.FIELD_ORGANIZATION_ID));
		q.planMost(true);
		q.setCache(false);
		return IOSystem.getActiveContext().getAccessPoint().find(user, q);
	}

	public static BaseRecord findPromptTemplate(BaseRecord user, String objectId) {
		if (objectId == null || objectId.isBlank()) return null;
		Query q = QueryUtil.createQuery(OlioModelNames.MODEL_PROMPT_TEMPLATE, FieldNames.FIELD_OBJECT_ID, objectId);
		q.field(FieldNames.FIELD_ORGANIZATION_ID, user.get(FieldNames.FIELD_ORGANIZATION_ID));
		q.planMost(true);
		q.setCache(false);
		return IOSystem.getActiveContext().getAccessPoint().find(user, q);
	}

	// ---------------------------------------------------------------------------------------------- memory params

	/// The memory params a workflow gives a Chat: its memory.recall / memory.extract steps' effective params, each
	/// feature on only when its step is present and enabled (what the engine's configure does at turn start). Used where
	/// a Chat runs outside a turn (forced extraction, status, ChatUtil.getChat for DIRECT callers). A memory.episode step
	/// only marks episodeEnabled and its cadence / prompt (for status); it never turns memory.extract on.
	public static org.cote.accountmanager.olio.llm.ChatMemoryParams memoryParams(BaseRecord user, BaseRecord workflow) {
		org.cote.accountmanager.olio.llm.ChatMemoryParams mp = org.cote.accountmanager.olio.llm.ChatMemoryParams.defaults();
		mp.setRecallEnabled(false);
		mp.setExtractEnabled(false);
		if (workflow == null) return mp;
		for (StepInstance si : WorkflowEngine.resolveSteps(user, workflow)) {
			boolean recall = "memory.recall".equals(si.getStepType());
			boolean extract = "memory.extract".equals(si.getStepType());
			if ("memory.episode".equals(si.getStepType())) {
				Map<String, Object> ep = si.getParams();
				if (ep != null) {
					mp.set(org.cote.accountmanager.olio.llm.ChatMemoryParams.P_EPISODE_EVERY, ep.get(org.cote.accountmanager.olio.llm.ChatMemoryParams.P_EPISODE_EVERY));
					mp.set(org.cote.accountmanager.olio.llm.ChatMemoryParams.P_EPISODE_PROMPT, ep.get(org.cote.accountmanager.olio.llm.ChatMemoryParams.P_EPISODE_PROMPT));
				}
				mp.setEpisodeEnabled(si.isEnabled() && si.getErrors().isEmpty());
				continue;
			}
			if (!recall && !extract) continue;
			mp.setAll(si.getParams());
			boolean on = si.isEnabled() && si.getErrors().isEmpty();
			if (recall) mp.setRecallEnabled(on);
			if (extract) mp.setExtractEnabled(on);
		}
		return mp;
	}

	/// Memory params of the workflow a session would run, or null when it cannot be resolved (unreadable reference,
	/// library not initialized). Read-only: resolves, never creates.
	public static org.cote.accountmanager.olio.llm.ChatMemoryParams memoryParamsFor(BaseRecord user, BaseRecord chatRequest, BaseRecord chatConfig) {
		try {
			return memoryParams(user, resolveWorkflow(user, chatRequest, chatConfig));
		}
		catch (WorkflowException e) {
			logger.warn("Memory params unavailable: " + e.getMessage());
			return null;
		}
	}

	// ---------------------------------------------------------------------------------------------- REST operations

	/// A workflow record from client JSON (schema olio.llm.workflow, steps / edges embedded). Null when it does not parse.
	public static BaseRecord importWorkflow(String json) {
		if (json == null || json.isBlank()) return null;
		try {
			return JSONUtil.importObject(json, LooseRecord.class, RecordDeserializerConfig.getFilteredModule());
		}
		catch (Exception e) {
			logger.warn("Workflow JSON did not parse: " + e.getMessage());
			return null;
		}
	}

	/// Save an edited workflow AS THE CALLER: name, description, steps and edges from `incoming`, graphVersion + 1, and
	/// workflowStatus from validation. An invalid workflow is still saved (as a draft the turn refuses with 409), so a
	/// half-built graph is never lost; the errors are returned. 404 not readable, 403 not writable.
	public static Map<String, Object> updateWorkflow(BaseRecord user, String objectId, BaseRecord incoming) {
		BaseRecord cur = findWorkflow(user, objectId);
		if (cur == null) throw new WorkflowException(404, "Workflow not found or not readable: " + objectId);
		if (incoming == null) throw new WorkflowException(400, "No workflow in the request body");
		/// Optimistic version check: a body that says which graphVersion it was edited from must match the stored one,
		/// or someone saved in between and this save would silently overwrite their change. A body without graphVersion
		/// is not checked (API callers that predate the check). Check-then-act: two saves of the same version that pass
		/// the check at the same instant both land; the window is the PATCH itself.
		Object sentVersion = incoming.hasField("graphVersion") ? incoming.get("graphVersion") : null;
		Integer curVersion = cur.get("graphVersion");
		/// A null stored version reads as the model default (1), the same value the serializer omits on the wire.
		int stored = (curVersion != null ? curVersion : 1);
		if (sentVersion instanceof Number && ((Number) sentVersion).intValue() != stored) {
			throw new WorkflowException(409, "Workflow '" + cur.get(FieldNames.FIELD_NAME) + "' was saved by someone else since you loaded it (stored version "
				+ stored + ", yours " + ((Number) sentVersion).intValue() + "). Reload it and reapply your changes.");
		}
		List<String> fields = new ArrayList<>(List.of(FieldNames.FIELD_ID, FieldNames.FIELD_OBJECT_ID, FieldNames.FIELD_NAME, "steps", "edges", "graphVersion", "workflowStatus"));
		boolean desc = incoming.hasField(FieldNames.FIELD_DESCRIPTION);
		if (desc) fields.add(FieldNames.FIELD_DESCRIPTION);
		try {
			BaseRecord patch = RecordFactory.newInstance(OlioModelNames.MODEL_WORKFLOW, fields.toArray(new String[0]));
			patch.set(FieldNames.FIELD_ID, cur.get(FieldNames.FIELD_ID));
			patch.set(FieldNames.FIELD_OBJECT_ID, cur.get(FieldNames.FIELD_OBJECT_ID));
			String name = incoming.hasField(FieldNames.FIELD_NAME) ? incoming.get(FieldNames.FIELD_NAME) : null;
			patch.set(FieldNames.FIELD_NAME, (name != null && !name.isBlank()) ? name.trim() : cur.get(FieldNames.FIELD_NAME));
			if (desc) patch.set(FieldNames.FIELD_DESCRIPTION, incoming.get(FieldNames.FIELD_DESCRIPTION));
			patch.set("steps", copyEmbedded(incoming, "steps", OlioModelNames.MODEL_WORKFLOW_STEP));
			patch.set("edges", copyEmbedded(incoming, "edges", OlioModelNames.MODEL_WORKFLOW_EDGE));
			Integer gv = cur.get("graphVersion");
			patch.set("graphVersion", (gv != null ? gv : 1) + 1);
			List<String> errors = WorkflowEngine.validate(user, patch);
			patch.set("workflowStatus", errors.isEmpty() ? "valid" : "invalid");
			if (IOSystem.getActiveContext().getAccessPoint().update(user, patch) == null) {
				throw new WorkflowException(403, "Not permitted to update workflow " + objectId);
			}
			Map<String, Object> out = new LinkedHashMap<>();
			out.put("objectId", objectId);
			out.put("graphVersion", patch.get("graphVersion"));
			out.put("workflowStatus", patch.get("workflowStatus"));
			out.put("errors", errors);
			return out;
		}
		catch (WorkflowException e) {
			throw e;
		}
		catch (Exception e) {
			throw new WorkflowException(500, "Workflow update failed: " + e.getMessage(), e);
		}
	}

	/// What the caller may do with a workflow (GET /chat/workflow/{oid}/access): {objectId, canUpdate, library}. The
	/// editor decides read-only from canUpdate (the PBAC answer for this caller and record), not from the path. Read-only:
	/// 404 when the caller cannot read the workflow at all.
	public static Map<String, Object> access(BaseRecord user, String objectId) {
		BaseRecord wf = findWorkflow(user, objectId);
		if (wf == null) throw new WorkflowException(404, "Workflow not found or not readable: " + objectId);
		org.cote.accountmanager.objects.generated.PolicyResponseType prt = IOSystem.getActiveContext().getAuthorizationUtil().canUpdate(user, user, wf);
		Map<String, Object> out = new LinkedHashMap<>();
		out.put("objectId", objectId);
		out.put("canUpdate", prt != null && prt.getType() == org.cote.accountmanager.schema.type.PolicyResponseEnumType.PERMIT);
		String gp = wf.hasField(FieldNames.FIELD_GROUP_PATH) ? wf.get(FieldNames.FIELD_GROUP_PATH) : null;
		String lib = org.cote.accountmanager.olio.llm.ChatLibraryUtil.LIBRARY_PATH_WORKFLOW;
		out.put("library", gp != null && (gp.equals(lib) || gp.startsWith(lib + "/")));
		return out;
	}

	/// The per-session override (chatRequest.workflow), as the caller. workflowObjectId null/blank clears it (the session
	/// then runs its chatConfig's workflow, or the library standard). The workflow must be readable by the caller.
	public static boolean setSessionWorkflow(BaseRecord user, String chatRequestObjectId, String workflowObjectId) {
		BaseRecord chatReq = findChatRequest(user, chatRequestObjectId);
		if (chatReq == null) throw new WorkflowException(404, "Chat session not found: " + chatRequestObjectId);
		BaseRecord wf = null;
		if (workflowObjectId != null && !workflowObjectId.isBlank()) {
			wf = findWorkflow(user, workflowObjectId);
			if (wf == null) throw new WorkflowException(403, "Workflow not readable: " + workflowObjectId);
		}
		try {
			BaseRecord patch = RecordFactory.newInstance(OlioModelNames.MODEL_CHAT_REQUEST, new String[] {FieldNames.FIELD_ID, FieldNames.FIELD_OBJECT_ID, "workflow"});
			patch.set(FieldNames.FIELD_ID, chatReq.get(FieldNames.FIELD_ID));
			patch.set(FieldNames.FIELD_OBJECT_ID, chatReq.get(FieldNames.FIELD_OBJECT_ID));
			patch.set("workflow", wf);
			if (IOSystem.getActiveContext().getAccessPoint().update(user, patch) == null) {
				throw new WorkflowException(403, "Not permitted to update chat session " + chatRequestObjectId);
			}
			return true;
		}
		catch (WorkflowException e) {
			throw e;
		}
		catch (Exception e) {
			throw new WorkflowException(500, "Session workflow update failed: " + e.getMessage(), e);
		}
	}

	/// GET /chat/workflow/session/{oid}: which workflow the session resolves to (and from where), the session override,
	/// the chatConfig default, and the instance (turnCount, state, lastTrace). Read-only.
	public static Map<String, Object> sessionInfo(BaseRecord user, String chatRequestObjectId) {
		BaseRecord chatReq = findChatRequest(user, chatRequestObjectId);
		if (chatReq == null) throw new WorkflowException(404, "Chat session not found: " + chatRequestObjectId);
		Map<String, Object> out = new LinkedHashMap<>();
		BaseRecord cfgRef = chatReq.get("chatConfig");
		BaseRecord cfg = null;
		if (idOf(cfgRef) > 0L) {
			Query q = QueryUtil.createQuery(OlioModelNames.MODEL_CHAT_CONFIG, FieldNames.FIELD_ID, idOf(cfgRef));
			q.field(FieldNames.FIELD_ORGANIZATION_ID, user.get(FieldNames.FIELD_ORGANIZATION_ID));
			q.setRequest(new String[] {FieldNames.FIELD_ID, FieldNames.FIELD_OBJECT_ID, FieldNames.FIELD_NAME, FieldNames.FIELD_GROUP_ID, "workflow"});
			q.setCache(false);
			cfg = IOSystem.getActiveContext().getAccessPoint().find(user, q);
		}
		out.put("session", summary(idOf(chatReq.get("workflow")) > 0L ? findWorkflowById(user, idOf(chatReq.get("workflow"))) : null));
		out.put("chatConfig", cfg != null ? cfg.get(FieldNames.FIELD_NAME) : null);
		out.put("chatConfigWorkflow", summary(cfg != null && idOf(cfg.get("workflow")) > 0L ? findWorkflowById(user, idOf(cfg.get("workflow"))) : null));
		try {
			BaseRecord wf = resolveWorkflow(user, chatReq, cfg);
			out.put("resolved", summary(wf));
			out.put("source", resolutionSource(chatReq, cfg));
			/// Gossip settings (item 11): the memory.gossip step's params; absent or disabled step = gossip off.
			Map<String, Object> gossip = new LinkedHashMap<>();
			gossip.put("enabled", false);
			for (StepInstance si : WorkflowEngine.resolveSteps(user, wf)) {
				if ("memory.gossip".equals(si.getStepType()) && si.isEnabled()) {
					gossip.put("enabled", true);
					gossip.put("threshold", si.param("gossipThreshold"));
					gossip.put("maxSuggestions", si.param("gossipMaxSuggestions"));
					break;
				}
			}
			out.put("gossip", gossip);
		}
		catch (WorkflowException e) {
			out.put("resolved", null);
			out.put("error", e.getMessage());
			out.put("errorStatus", e.getStatus());
		}
		BaseRecord inst = findInstanceById(user, idOf(chatReq.get("workflowInstance")));
		if (inst != null) {
			Map<String, Object> im = new LinkedHashMap<>();
			im.put("objectId", inst.get(FieldNames.FIELD_OBJECT_ID));
			im.put("turnCount", inst.get("turnCount"));
			im.put("state", safeParse(inst.get("state")));
			im.put("lastTrace", safeParse(inst.get("lastTrace")));
			out.put("instance", im);
		}
		else {
			out.put("instance", null);
		}
		return out;
	}

	private static Map<String, Object> safeParse(String json) {
		try {
			return parseObject(json);
		}
		catch (IllegalArgumentException e) {
			return null;
		}
	}

	public static Map<String, Object> summary(BaseRecord wf) {
		if (wf == null) return null;
		Map<String, Object> m = new LinkedHashMap<>();
		m.put("objectId", wf.get(FieldNames.FIELD_OBJECT_ID));
		m.put("name", wf.get(FieldNames.FIELD_NAME));
		m.put("groupPath", wf.hasField(FieldNames.FIELD_GROUP_PATH) ? wf.get(FieldNames.FIELD_GROUP_PATH) : null);
		m.put("graphVersion", wf.get("graphVersion"));
		m.put("workflowStatus", wf.get("workflowStatus"));
		return m;
	}

	/// POST /chat/workflow/{oid}/dryrun: the workflow's PRE phase against a chat session the caller can read, with
	/// `message` as this turn's message. Nothing is persisted and no reply is generated (WorkflowEngine.dryRun).
	public static Map<String, Object> dryRun(BaseRecord user, String workflowObjectId, String chatRequestObjectId, String message) {
		BaseRecord wf = findWorkflow(user, workflowObjectId);
		if (wf == null) throw new WorkflowException(404, "Workflow not found or not readable: " + workflowObjectId);
		org.cote.accountmanager.olio.llm.ChatUtil.ChatAdmission adm = org.cote.accountmanager.olio.llm.ChatUtil.admitChatRequest(user, chatRequestObjectId, message, null);
		if (adm.getStatus() == org.cote.accountmanager.olio.llm.ChatUtil.ChatAdmission.Status.DISABLED) throw new WorkflowException(409, adm.getRefusal() != null ? adm.getRefusal().getMessage() : "Chat is disabled");
		if (adm.getStatus() == org.cote.accountmanager.olio.llm.ChatUtil.ChatAdmission.Status.STOP) throw new WorkflowException(409, "A stop message does not run a turn");
		if (adm.getChatRequest() == null || adm.getRequest() == null) throw new WorkflowException(404, "Chat session not found: " + chatRequestObjectId);
		org.cote.accountmanager.olio.llm.Chat chat = org.cote.accountmanager.olio.llm.ChatUtil.getChat(user, adm.getChatRequest(), false);
		if (chat == null) throw new WorkflowException(409, "A chat could not be created for this session");
		chat.setPersistSession(false);
		chat.setChatRequestObjectId(chatRequestObjectId);
		Map<String, Object> out = WorkflowEngine.dryRun(user, wf, chat, adm.getRequest(), adm.getChatRequest(), message);
		out.put("workflow", summary(wf));
		return out;
	}
}
