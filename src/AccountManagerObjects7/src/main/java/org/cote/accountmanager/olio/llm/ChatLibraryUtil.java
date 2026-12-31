package org.cote.accountmanager.olio.llm;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.cote.accountmanager.exceptions.FactoryException;
import org.cote.accountmanager.exceptions.FieldException;
import org.cote.accountmanager.exceptions.ModelNotFoundException;
import org.cote.accountmanager.exceptions.ValueException;
import org.cote.accountmanager.io.IOContext;
import org.cote.accountmanager.io.IOSystem;
import org.cote.accountmanager.io.OrganizationContext;
import org.cote.accountmanager.io.ParameterList;
import org.cote.accountmanager.io.Query;
import org.cote.accountmanager.io.QueryUtil;
import org.cote.accountmanager.olio.schema.OlioModelNames;
import org.cote.accountmanager.record.BaseRecord;
import org.cote.accountmanager.model.field.FieldType;
import org.cote.accountmanager.record.RecordFactory;
import org.cote.accountmanager.schema.FieldSchema;
import org.cote.accountmanager.schema.ModelSchema;
import org.cote.accountmanager.schema.FieldNames;
import org.cote.accountmanager.schema.ModelNames;
import org.cote.accountmanager.schema.type.GroupEnumType;
import org.cote.accountmanager.util.AdminMaintenanceException;
import org.cote.accountmanager.util.AdminMaintenanceUtil;
import org.cote.accountmanager.util.LibraryUtil;
import org.cote.accountmanager.util.ServerConfigUtil;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public class ChatLibraryUtil {

	private static final Logger logger = LogManager.getLogger(ChatLibraryUtil.class);

	public static final String LIBRARY_CHAT_CONFIGS = "ChatConfigs";
	public static final String LIBRARY_PROMPT_CONFIGS = "PromptConfigs";
	public static final String LIBRARY_PROMPT_TEMPLATES = "PromptTemplates";
	public static final String LIBRARY_CONNECTIONS = "Connections";
	/// Shipped chat workflows (Chat Workflow), read-only to users; created by /chat/library/init.
	public static final String LIBRARY_WORKFLOWS = org.cote.accountmanager.olio.llm.workflow.ChatWorkflowUtil.LIBRARY_WORKFLOWS;
	public static final String LIBRARY_PATH_WORKFLOW = LibraryUtil.basePath + "/" + LIBRARY_WORKFLOWS;
	public static final String LIBRARY_PATH_CHAT = LibraryUtil.basePath + "/" + LIBRARY_CHAT_CONFIGS;
	public static final String LIBRARY_PATH_PROMPT = LibraryUtil.basePath + "/" + LIBRARY_PROMPT_CONFIGS;
	public static final String LIBRARY_PATH_PROMPT_TEMPLATE = LibraryUtil.basePath + "/" + LIBRARY_PROMPT_TEMPLATES;
	public static final String LIBRARY_PATH_CONNECTION = LibraryUtil.basePath + "/" + LIBRARY_CONNECTIONS;

	/// Default seeded connection name so new chatConfigs always have something to pick.
	public static final String DEFAULT_CONNECTION_NAME = "Local Ollama";

	/// THE ONE PLACE that decides the object-level LLM switch (system.connection.enabled) of the library seed's
	/// default connection (Stephen, 2026-12-25): it MIRRORS THE LLM FEATURE SWITCH AT THE MOMENT THE CONNECTION
	/// IS CREATED. Setup passes the operator's llm tick explicitly (populateDefaults(..., Boolean)); a later
	/// POST /rest/chat/library/init, or any other populateDefaults caller, passes null and gets the current
	/// /System llm switch (ServerConfigUtil.isEnabled). Only a NEWLY created connection is affected: an existing
	/// one is returned untouched, and after creation the flag is the normal object-level switch.
	public static boolean libraryConnectionEnabledOnCreate(Boolean explicit) {
		return explicit != null ? explicit.booleanValue() : ServerConfigUtil.isEnabled(ServerConfigUtil.SERVER_LLM);
	}

	/// Map library type keys to directory names
	private static final java.util.Map<String, String> LIBRARY_TYPE_MAP = java.util.Map.of(
		"chat", LIBRARY_CHAT_CONFIGS,
		"prompt", LIBRARY_PROMPT_CONFIGS,
		"promptTemplate", LIBRARY_PROMPT_TEMPLATES,
		"connection", LIBRARY_CONNECTIONS,
		"workflow", LIBRARY_WORKFLOWS
	);

	public static BaseRecord getCreateChatConfigLibrary(BaseRecord user) {
		LibraryUtil.configureLibraryRootReader(user);
		return LibraryUtil.getCreateSharedLibrary(user, LIBRARY_CHAT_CONFIGS, true);
	}

	public static BaseRecord getCreateWorkflowLibrary(BaseRecord user) {
		/// Read-only to users (enableCRU=false): shipped defaults are copied, not edited in place.
		return LibraryUtil.getCreateSharedLibrary(user, LIBRARY_WORKFLOWS, false);
	}

	public static BaseRecord getCreateConnectionLibrary(BaseRecord user) {
		LibraryUtil.configureLibraryRootReader(user);
		return LibraryUtil.getCreateSharedLibrary(user, LIBRARY_CONNECTIONS, true);
	}

	public static BaseRecord getCreatePromptConfigLibrary(BaseRecord user) {
		LibraryUtil.configureLibraryRootReader(user);
		return LibraryUtil.getCreateSharedLibrary(user, LIBRARY_PROMPT_CONFIGS, true);
	}

	public static BaseRecord getCreatePromptTemplateLibrary(BaseRecord user) {
		LibraryUtil.configureLibraryRootReader(user);
		return LibraryUtil.getCreateSharedLibrary(user, LIBRARY_PROMPT_TEMPLATES, true);
	}

	/// Resolve a library type key to the directory name.
	/// Checks chat/prompt types first, then delegates to PolicyUtil.
	public static String resolveLibraryName(String typeKey) {
		String name = LIBRARY_TYPE_MAP.get(typeKey);
		if (name == null) {
			name = org.cote.accountmanager.policy.PolicyUtil.resolveLibraryName(typeKey);
		}
		return name;
	}

	public static BaseRecord findLibraryDir(BaseRecord user, String name) {
		IOContext ctx = IOSystem.getActiveContext();
		OrganizationContext octx = ctx.getOrganizationContext(user.get(FieldNames.FIELD_ORGANIZATION_PATH), null);
		if (octx == null) {
			return null;
		}
		return ctx.getPathUtil().findPath(octx.getAdminUser(), ModelNames.MODEL_GROUP, LibraryUtil.basePath + "/" + name, GroupEnumType.DATA.toString(), octx.getOrganizationId());
	}

	public static boolean isLibraryPopulated(BaseRecord user) {
		BaseRecord dir = findLibraryDir(user, LIBRARY_CHAT_CONFIGS);
		if (dir == null) {
			return false;
		}
		Query q = QueryUtil.createQuery(OlioModelNames.MODEL_CHAT_CONFIG, FieldNames.FIELD_NAME, "generalChat");
		q.field(FieldNames.FIELD_GROUP_ID, dir.get(FieldNames.FIELD_ID));
		q.field(FieldNames.FIELD_ORGANIZATION_ID, user.get(FieldNames.FIELD_ORGANIZATION_ID));
		return IOSystem.getActiveContext().getSearch().findRecord(q) != null;
	}

	public static boolean isPromptLibraryPopulated(BaseRecord user) {
		BaseRecord dir = findLibraryDir(user, LIBRARY_PROMPT_CONFIGS);
		if (dir == null) {
			return false;
		}
		Query q = QueryUtil.createQuery(OlioModelNames.MODEL_PROMPT_CONFIG, FieldNames.FIELD_NAME, "default");
		q.field(FieldNames.FIELD_GROUP_ID, dir.get(FieldNames.FIELD_ID));
		q.field(FieldNames.FIELD_ORGANIZATION_ID, user.get(FieldNames.FIELD_ORGANIZATION_ID));
		return IOSystem.getActiveContext().getSearch().findRecord(q) != null;
	}

	public static boolean isPromptTemplateLibraryPopulated(BaseRecord user) {
		BaseRecord dir = findLibraryDir(user, LIBRARY_PROMPT_TEMPLATES);
		if (dir == null) {
			return false;
		}
		Query q = QueryUtil.createQuery(OlioModelNames.MODEL_PROMPT_TEMPLATE, FieldNames.FIELD_NAME, "contentAnalysis");
		q.field(FieldNames.FIELD_GROUP_ID, dir.get(FieldNames.FIELD_ID));
		q.field(FieldNames.FIELD_ORGANIZATION_ID, user.get(FieldNames.FIELD_ORGANIZATION_ID));
		return IOSystem.getActiveContext().getSearch().findRecord(q) != null;
	}

	/// Outcome of one library seed entry.
	public static final String SEED_CREATED = "created";
	public static final String SEED_EXISTS = "exists";
	public static final String SEED_FAILED = "failed";
	/// Refresh outcomes (populatePromptDefaults(user, true)): an existing shipped-name entry was overwritten with
	/// the resource content, or already matched it and was not written.
	public static final String SEED_REFRESHED = "refreshed";
	public static final String SEED_UNCHANGED = "unchanged";

	/// Result: each seeded entry ("promptConfig:<name>" / "promptTemplate:<name>") filed under
	/// SEED_CREATED, SEED_EXISTS or SEED_FAILED (a missing resource counts as failed). An empty map
	/// means the seed could not run at all (no organization context or library directory).
	public static Map<String, List<String>> populatePromptDefaults(BaseRecord user) {
		return populatePromptDefaults(user, false);
	}

	/// refresh=false: create-only (above). refresh=true (2026-12-30, template-driven character slice): every shipped
	/// prompt config / prompt template that already exists in the organization's /Library is OVERWRITTEN with the
	/// shipped resource content - including records an administrator edited - and filed under SEED_REFRESHED, or
	/// SEED_UNCHANGED when it already matches (no write, so a second refresh writes nothing). Missing entries are
	/// created as usual. Stephen 2026-12-30: no backward compatibility is kept for library prompt records.
	///
	/// Explicit write path only: never call it from a read path. The refresh requires `user` to be an administrator
	/// of its organization (AdminMaintenanceUtil.requireAdministrator: 403 otherwise, before anything is touched);
	/// the writes themselves run through AccessPoint as the organization's admin user, who owns /Library (the same
	/// actor the create-only seed uses). The REST surface is POST /rest/chat/library/prompt/init?refresh=true via
	/// AdminMaintenanceUtil.seedPromptLibrary, which also clears the prompt model caches.
	public static Map<String, List<String>> populatePromptDefaults(BaseRecord user, boolean refresh) {
		if (refresh) {
			AdminMaintenanceUtil.requireAdministrator(user);
		}
		Map<String, List<String>> result = new LinkedHashMap<>();
		IOContext ctx = IOSystem.getActiveContext();
		OrganizationContext octx = ctx.getOrganizationContext(user.get(FieldNames.FIELD_ORGANIZATION_PATH), null);
		if (octx == null) {
			logger.error("Failed to find organization context");
			return result;
		}
		BaseRecord adminUser = octx.getAdminUser();
		BaseRecord promptLibDir = getCreatePromptConfigLibrary(user);
		BaseRecord promptTemplateLibDir = getCreatePromptTemplateLibrary(user);
		if (promptLibDir == null || promptTemplateLibDir == null) {
			logger.error("Failed to create prompt library directories");
			return result;
		}
		result.put(SEED_CREATED, new ArrayList<>());
		result.put(SEED_EXISTS, new ArrayList<>());
		result.put(SEED_FAILED, new ArrayList<>());
		if (refresh) {
			result.put(SEED_REFRESHED, new ArrayList<>());
			result.put(SEED_UNCHANGED, new ArrayList<>());
		}

		/// Prompt config library entries from templates
		String[] promptConfigNames = ChatUtil.getPromptConfigTemplateNames();
		for (String pcName : promptConfigNames) {
			BaseRecord pcTemplate = ChatUtil.loadPromptConfigTemplate(pcName);
			String outcome = (pcTemplate != null) ? createLibraryPromptRecord(OlioModelNames.MODEL_PROMPT_CONFIG, adminUser, promptLibDir, pcName, pcTemplate, refresh) : SEED_FAILED;
			result.get(outcome).add("promptConfig:" + pcName);
		}

		/// Prompt template library entries (preferred new format)
		String[] promptTemplateNames = ChatUtil.getPromptTemplateTemplateNames();
		for (String ptName : promptTemplateNames) {
			BaseRecord ptTemplate = ChatUtil.loadPromptTemplateTemplate(ptName);
			String outcome = (ptTemplate != null) ? createLibraryPromptRecord(OlioModelNames.MODEL_PROMPT_TEMPLATE, adminUser, promptTemplateLibDir, ptName, ptTemplate, refresh) : SEED_FAILED;
			result.get(outcome).add("promptTemplate:" + ptName);
		}
		return result;
	}

	/// Message a non-administrator gets from POST /rest/chat/library/init (the Ux shows it as-is).
	public static final String LIBRARY_INIT_ADMIN_ONLY = "Chat library not initialized - ask an administrator. Only an administrator can initialize the chat library.";

	/// F2 (2026-12-25): the explicit library seed (populateDefaults) writes the organization's shared library
	/// AS THE ORG ADMIN, including a caller-supplied serverUrl on the shared connection, so only an
	/// administrator of the caller's organization (AdminMaintenanceUtil.isAdministrator) may trigger it.
	/// 401 no principal, 500 no organization, 403 not an administrator (AdminMaintenanceException).
	/// populateDefaults itself stays ungated: its other caller is initial admin setup (SetupUtil, as the org admin).
	public static long requireLibraryInitializer(BaseRecord user) {
		try {
			return AdminMaintenanceUtil.requireAdministrator(user);
		}
		catch (AdminMaintenanceException e) {
			if (e.getStatus() == 403) {
				throw new AdminMaintenanceException(403, LIBRARY_INIT_ADMIN_ONLY);
			}
			throw e;
		}
	}

	public static void populateDefaults(BaseRecord user, String serverUrl, String model, String serviceType) {
		populateDefaults(user, serverUrl, model, serviceType, null);
	}

	/// connectionEnabled: the default connection's Enabled flag IF this call creates it; null = the current /System
	/// llm switch (see libraryConnectionEnabledOnCreate).
	public static void populateDefaults(BaseRecord user, String serverUrl, String model, String serviceType, Boolean connectionEnabled) {
		IOContext ctx = IOSystem.getActiveContext();
		OrganizationContext octx = ctx.getOrganizationContext(user.get(FieldNames.FIELD_ORGANIZATION_PATH), null);
		if (octx == null) {
			logger.error("Failed to find organization context");
			return;
		}
		BaseRecord adminUser = octx.getAdminUser();

		BaseRecord chatLibDir = getCreateChatConfigLibrary(user);
		BaseRecord promptLibDir = getCreatePromptConfigLibrary(user);
		BaseRecord promptTemplateLibDir = getCreatePromptTemplateLibrary(user);
		BaseRecord connLibDir = getCreateConnectionLibrary(user);
		BaseRecord workflowLibDir = getCreateWorkflowLibrary(user);

		if (chatLibDir == null || promptLibDir == null || promptTemplateLibDir == null || connLibDir == null || workflowLibDir == null) {
			logger.error("Failed to create library directories");
			return;
		}

		/// Seed a default connection so new chatConfigs have something to reference/pick.
		BaseRecord defaultConnection = createLibraryConnection(adminUser, connLibDir, DEFAULT_CONNECTION_NAME, serverUrl, 120, libraryConnectionEnabledOnCreate(connectionEnabled));

		/// Ask the server what the model can do, once, so each template's num_ctx / max_tokens is clamped to the model
		/// (an RPG template asks for 131072 tokens; qwen3:8b was trained on 40960). Best effort: no answer = template values.
		ModelCapabilityUtil.ModelCapabilities caps = detectForSeed(serverUrl, model, serviceType);

		/// Shipped workflows first, so the library chat configs can be linked to theirs (create-only: an existing
		/// library workflow is never overwritten).
		populateWorkflowDefaults(adminUser, workflowLibDir);

		/// Chat config library entries from templates
		String[] templateNames = ChatUtil.getChatConfigTemplateNames();
		for (String templateName : templateNames) {
			createLibraryChatConfig(adminUser, chatLibDir, templateName, templateName, defaultConnection, model, serviceType, caps);
		}

		/// Create "Open Chat" as an alias for the generalChat template
		createLibraryChatConfig(adminUser, chatLibDir, OPEN_CHAT_NAME, "generalChat", defaultConnection, model, serviceType, caps);

		/// Prompt config library entries from templates
		String[] promptConfigNames = ChatUtil.getPromptConfigTemplateNames();
		for (String pcName : promptConfigNames) {
			BaseRecord pcTemplate = ChatUtil.loadPromptConfigTemplate(pcName);
			if (pcTemplate != null) {
				createLibraryPromptRecord(OlioModelNames.MODEL_PROMPT_CONFIG, adminUser, promptLibDir, pcName, pcTemplate, false);
			}
		}

		/// Prompt template library entries (preferred new format)
		String[] promptTemplateNames = ChatUtil.getPromptTemplateTemplateNames();
		for (String ptName : promptTemplateNames) {
			BaseRecord ptTemplate = ChatUtil.loadPromptTemplateTemplate(ptName);
			if (ptTemplate != null) {
				createLibraryPromptRecord(OlioModelNames.MODEL_PROMPT_TEMPLATE, adminUser, promptTemplateLibDir, ptName, ptTemplate, false);
			}
		}
	}

	/// Detection for the library seed. serviceType is the wizard's string ("ollama", "openai", ...); it is read through a
	/// throwaway chatConfig so the enum mapping is the model's own. Null model/server, or any failure, = no clamping.
	static ModelCapabilityUtil.ModelCapabilities detectForSeed(String serverUrl, String model, String serviceType) {
		if (serverUrl == null || model == null || model.isBlank()) return null;
		try {
			BaseRecord probe = RecordFactory.newInstance(OlioModelNames.MODEL_CHAT_CONFIG, new String[] {"serviceType"});
			probe.set("serviceType", serviceType != null ? serviceType : LLMServiceEnumType.OLLAMA.toString());
			LLMServiceEnumType svc = probe.getEnum("serviceType");
			ModelCapabilityUtil.ModelCapabilities caps = ModelCapabilityUtil.detect(svc, serverUrl, null, model, null);
			logger.info("Library seed model detection: " + ModelCapabilityUtil.describe(caps));
			return caps;
		}
		catch (Exception e) {
			logger.warn("Library seed model detection failed: " + e.getClass().getSimpleName());
			return null;
		}
	}

	/// Library chatConfig names and the template each was seeded from ("Open Chat" aliases generalChat).
	static Map<String, String> libraryChatConfigTemplates() {
		Map<String, String> out = new LinkedHashMap<>();
		for (String t : ChatUtil.getChatConfigTemplateNames()) {
			out.put(t, t);
		}
		out.put(OPEN_CHAT_NAME, "generalChat");
		return out;
	}

	public static final String OPEN_CHAT_NAME = "Open Chat";

	/// Repair already-seeded library chatConfigs, as the org admin (the owner of /Library). Seeding is
	/// idempotent and skips any config that already exists, so configs seeded before 2026-12-24 keep
	/// the two defects the seed used to produce: no chatOptions (applyChatConfigTemplate dropped the
	/// template's options) and memoryExtractionEvery=0 with extractMemories=true (the generalChat / rpg /
	/// coding templates said 0, which disables extraction). Only those two gaps are filled — a value
	/// someone set is never overwritten. Result maps outcome ("repaired" / "ok" / "failed") to names.
	public static Map<String, List<String>> repairLibraryChatConfigs(BaseRecord user) {
		return repairLibraryChatConfigs(user, false);
	}

	/// dryRun: report what WOULD be repaired (REPAIR_REPAIRED = "needs repair") without writing anything.
	/// Used by the Admin panel's "Check" (AdminMaintenanceUtil.checkChatLibrary).
	public static Map<String, List<String>> repairLibraryChatConfigs(BaseRecord user, boolean dryRun) {
		Map<String, List<String>> result = new LinkedHashMap<>();
		result.put(REPAIR_REPAIRED, new ArrayList<>());
		result.put(REPAIR_OK, new ArrayList<>());
		result.put(SEED_FAILED, new ArrayList<>());
		IOContext ctx = IOSystem.getActiveContext();
		OrganizationContext octx = ctx.getOrganizationContext(user.get(FieldNames.FIELD_ORGANIZATION_PATH), null);
		BaseRecord libDir = findLibraryDir(user, LIBRARY_CHAT_CONFIGS);
		if (octx == null || libDir == null) {
			logger.warn("repairLibraryChatConfigs: no organization context or chat library directory");
			return result;
		}
		for (Map.Entry<String, String> e : libraryChatConfigTemplates().entrySet()) {
			Query q = QueryUtil.createQuery(OlioModelNames.MODEL_CHAT_CONFIG, FieldNames.FIELD_NAME, e.getKey());
			q.field(FieldNames.FIELD_GROUP_ID, libDir.get(FieldNames.FIELD_ID));
			q.setCache(false);
			BaseRecord existing = ctx.getSearch().findRecord(q);
			if (existing == null) {
				continue;
			}
			result.get(repairLibraryChatConfig(octx.getAdminUser(), existing, e.getValue(), dryRun)).add(e.getKey());
		}
		return result;
	}

	public static final String REPAIR_REPAIRED = "repaired";
	public static final String REPAIR_OK = "ok";

	/// Fill the two seed gaps on one chat config (a library config as the org admin, or a user's own copy
	/// of one as that user — ChatPersonaUtil.customizeOpenChat). Patches only the changed fields (identity + changed),
	/// never the full record. Returns REPAIR_REPAIRED, REPAIR_OK (nothing to do) or SEED_FAILED.
	static String repairLibraryChatConfig(BaseRecord writer, BaseRecord existing, String templateName) {
		return repairLibraryChatConfig(writer, existing, templateName, false);
	}

	static String repairLibraryChatConfig(BaseRecord writer, BaseRecord existing, String templateName, boolean dryRun) {
		BaseRecord template = ChatUtil.loadChatConfigTemplate(templateName);
		if (template == null) {
			return SEED_FAILED;
		}
		Query q = QueryUtil.createQuery(OlioModelNames.MODEL_CHAT_CONFIG, FieldNames.FIELD_ID, existing.get(FieldNames.FIELD_ID));
		q.setRequest(new String[] {FieldNames.FIELD_ID, FieldNames.FIELD_OBJECT_ID, FieldNames.FIELD_NAME, "chatOptions", "workflow"});
		q.setCache(false);
		BaseRecord cur = IOSystem.getActiveContext().getSearch().findRecord(q);
		if (cur == null) {
			return SEED_FAILED;
		}
		List<String> fields = new ArrayList<>(List.of(FieldNames.FIELD_ID, FieldNames.FIELD_OBJECT_ID));
		try {
			BaseRecord opts = null;
			BaseRecord templateOpts = template.get("chatOptions");
			if (cur.get("chatOptions") == null && templateOpts != null) {
				opts = org.cote.accountmanager.record.RecordFactory.newInstance(OlioModelNames.MODEL_CHAT_OPTIONS);
				ChatUtil.applyTemplateOptions(templateOpts, opts);
				fields.add("chatOptions");
			}
			/// The memory-cadence repair (memoryExtractionEvery 0 on an extracting config) went with the memory fields: the
			/// cadence is a memory.extract step param of the workflow now (Chat Workflow), validated (min 1) on save.
			/// What replaces it: a library config with no workflow is linked to its shipped one.
			BaseRecord linkWf = null;
			if (cur.get("workflow") == null) {
				linkWf = libraryWorkflowFor(writer, templateName);
				if (linkWf != null) fields.add("workflow");
			}
			if (fields.size() == 2) {
				return REPAIR_OK;
			}
			if (dryRun) {
				return REPAIR_REPAIRED;
			}
			BaseRecord patch = org.cote.accountmanager.record.RecordFactory.newInstance(OlioModelNames.MODEL_CHAT_CONFIG, fields.toArray(new String[0]));
			patch.set(FieldNames.FIELD_ID, cur.get(FieldNames.FIELD_ID));
			patch.set(FieldNames.FIELD_OBJECT_ID, cur.get(FieldNames.FIELD_OBJECT_ID));
			if (opts != null) patch.set("chatOptions", opts);
			if (linkWf != null) patch.set("workflow", linkWf);
			if (IOSystem.getActiveContext().getAccessPoint().update(writer, patch) == null) {
				logger.error("repairLibraryChatConfig: update refused for '" + cur.get(FieldNames.FIELD_NAME) + "'");
				return SEED_FAILED;
			}
			logger.info("repairLibraryChatConfig: '" + cur.get(FieldNames.FIELD_NAME) + "' repaired "
				+ fields.subList(2, fields.size()) + " from template " + templateName);
			return REPAIR_REPAIRED;
		} catch (FieldException | ValueException | ModelNotFoundException ex) {
			logger.error("repairLibraryChatConfig: " + ex.getMessage(), ex);
			return SEED_FAILED;
		}
	}

	/// The shipped workflow a library chat config template maps to (contentAnalysis / technicalEval share "analysis").
	public static String workflowNameForTemplate(String templateName) {
		if (templateName == null) return org.cote.accountmanager.olio.llm.workflow.ChatWorkflowUtil.STANDARD;
		switch (templateName) {
			case "generalChat": case "rpg": case "behavioral": case "coding":
				return templateName;
			case "contentAnalysis": case "technicalEval":
				return "analysis";
			default:
				return org.cote.accountmanager.olio.llm.workflow.ChatWorkflowUtil.STANDARD;
		}
	}

	static BaseRecord libraryWorkflowFor(BaseRecord reader, String templateName) {
		return org.cote.accountmanager.olio.llm.workflow.ChatWorkflowUtil.findLibraryWorkflow(reader, workflowNameForTemplate(templateName));
	}

	/// Seed /Library/Workflows from the shipped resources, as the org admin. Create-only and idempotent: an entry that
	/// exists is reported "exists" and left alone (an administrator's edits survive a re-init).
	public static Map<String, List<String>> populateWorkflowDefaults(BaseRecord adminUser, BaseRecord workflowLibDir) {
		Map<String, List<String>> out = new java.util.LinkedHashMap<>();
		out.put(SEED_CREATED, new ArrayList<>());
		out.put(SEED_EXISTS, new ArrayList<>());
		out.put(SEED_FAILED, new ArrayList<>());
		for (String name : org.cote.accountmanager.olio.llm.workflow.ChatWorkflowUtil.getResourceWorkflowNames()) {
			if (org.cote.accountmanager.olio.llm.workflow.ChatWorkflowUtil.findLibraryWorkflow(adminUser, name) != null) {
				out.get(SEED_EXISTS).add(name);
				continue;
			}
			try {
				BaseRecord tpl = org.cote.accountmanager.olio.llm.workflow.ChatWorkflowUtil.loadResourceWorkflow(name);
				BaseRecord created = (tpl != null) ? org.cote.accountmanager.olio.llm.workflow.ChatWorkflowUtil.createWorkflow(adminUser, tpl, name, workflowLibDir.get(FieldNames.FIELD_PATH)) : null;
				out.get(created != null ? SEED_CREATED : SEED_FAILED).add(name);
			}
			catch (RuntimeException e) {
				logger.error("Failed to seed library workflow '" + name + "': " + e.getMessage());
				out.get(SEED_FAILED).add(name);
			}
		}
		logger.info("Library workflows: " + out);
		return out;
	}

	public static boolean isWorkflowLibraryPopulated(BaseRecord user) {
		return org.cote.accountmanager.olio.llm.workflow.ChatWorkflowUtil.findLibraryWorkflow(user, org.cote.accountmanager.olio.llm.workflow.ChatWorkflowUtil.STANDARD) != null;
	}

	private static void createLibraryChatConfig(BaseRecord adminUser, BaseRecord libDir, String name, String templateName, BaseRecord connection, String model, String serviceType, ModelCapabilityUtil.ModelCapabilities caps) {
		/// Check if already exists (idempotent) — an existing one gets the seed-gap repair instead
		Query q = QueryUtil.createQuery(OlioModelNames.MODEL_CHAT_CONFIG, FieldNames.FIELD_NAME, name);
		q.field(FieldNames.FIELD_GROUP_ID, libDir.get(FieldNames.FIELD_ID));
		BaseRecord existing = IOSystem.getActiveContext().getSearch().findRecord(q);
		if (existing != null) {
			repairLibraryChatConfig(adminUser, existing, templateName);
			return;
		}

		try {
			ParameterList plist = ParameterList.newParameterList(FieldNames.FIELD_PATH, libDir.get("path"));
			plist.parameter(FieldNames.FIELD_NAME, name);
			BaseRecord cfg = IOSystem.getActiveContext().getFactory().newInstance(OlioModelNames.MODEL_CHAT_CONFIG, adminUser, null, plist);

			ChatUtil.applyChatConfigTemplate(cfg, templateName);
			/// Open Chat is the default chat (quick chat, new sessions) and the one people attach documents to,
			/// so it uses a document's PageIndex when one has been built (ChatUtil.getDataCitations). It shares
			/// the generalChat template, which keeps the off-by-default flag. Copies (Customize, ~/Chat) inherit it.
			if (OPEN_CHAT_NAME.equals(name)) {
				cfg.set("usePageIndex", true);
			}

			/// Connection info (serverUrl/apiKey/requestTimeout) lives on the connection sub-record now.
			if (connection != null) {
				cfg.set("connection", connection);
			}
			if (model != null) {
				cfg.set("model", model);
			}
			if (serviceType != null) {
				cfg.set("serviceType", serviceType);
			}
			BaseRecord wf = libraryWorkflowFor(adminUser, templateName);
			if (wf != null) {
				cfg.set("workflow", wf);
			}
			if (caps != null && caps.isDetected() && ModelCapabilityUtil.applyLimits(cfg.get("chatOptions"), caps)) {
				logger.info("Library chat config '" + name + "' clamped to model limits: " + ModelCapabilityUtil.describe(caps));
			}

			IOSystem.getActiveContext().getAccessPoint().create(adminUser, cfg);
		} catch (FactoryException | FieldException | ValueException | ModelNotFoundException e) {
			logger.error("Failed to create library chat config '" + name + "': " + e.getMessage());
		}
	}

	/// Create (idempotent) a connection record in the connection library and return it.
	/// serverUrl null falls back to the model default (http://192.168.1.42:11434).
	public static BaseRecord createLibraryConnection(BaseRecord adminUser, BaseRecord libDir, String name, String serverUrl, int requestTimeout) {
		return createLibraryConnection(adminUser, libDir, name, serverUrl, requestTimeout, null);
	}

	/// enabled: null leaves the model default (false); non-null sets the object-level switch on CREATE only.
	public static BaseRecord createLibraryConnection(BaseRecord adminUser, BaseRecord libDir, String name, String serverUrl, int requestTimeout, Boolean enabled) {
		/// Check if already exists (idempotent)
		Query q = QueryUtil.createQuery(ModelNames.MODEL_CONNECTION, FieldNames.FIELD_NAME, name);
		q.field(FieldNames.FIELD_GROUP_ID, libDir.get(FieldNames.FIELD_ID));
		BaseRecord existing = IOSystem.getActiveContext().getSearch().findRecord(q);
		if (existing != null) {
			return existing;
		}

		try {
			ParameterList plist = ParameterList.newParameterList(FieldNames.FIELD_PATH, libDir.get("path"));
			plist.parameter(FieldNames.FIELD_NAME, name);
			BaseRecord conn = IOSystem.getActiveContext().getFactory().newInstance(ModelNames.MODEL_CONNECTION, adminUser, null, plist);

			if (serverUrl != null) {
				conn.set("serverUrl", serverUrl);
			}
			conn.set("requestTimeout", requestTimeout);
			if (enabled != null) {
				conn.set(FieldNames.FIELD_ENABLED, enabled.booleanValue());
			}

			return IOSystem.getActiveContext().getAccessPoint().create(adminUser, conn);
		} catch (FactoryException | FieldException | ValueException | ModelNotFoundException e) {
			logger.error("Failed to create library connection '" + name + "': " + e.getMessage());
		}
		return null;
	}

	/// Set the object-level (tier 2) LLM switch on a connection AS {@code actor}, through normal PBAC: an
	/// explicit-field patch of id + objectId + name + enabled (never the bare newInstance overload; `name` is
	/// set from the loaded record so common.name validation passes). Returns true only when the update was
	/// accepted; a caller without update rights gets false (AUDIT DENY) and the value is unchanged.
	public static boolean setConnectionEnabled(BaseRecord actor, BaseRecord conn, boolean enabled) {
		if (actor == null || conn == null) {
			return false;
		}
		Long id = conn.hasField(FieldNames.FIELD_ID) ? conn.get(FieldNames.FIELD_ID) : null;
		String objectId = conn.hasField(FieldNames.FIELD_OBJECT_ID) ? conn.get(FieldNames.FIELD_OBJECT_ID) : null;
		String name = conn.hasField(FieldNames.FIELD_NAME) ? conn.get(FieldNames.FIELD_NAME) : null;
		if (id == null || id <= 0L || objectId == null || name == null) {
			logger.error("setConnectionEnabled needs a connection carrying id, objectId and name");
			return false;
		}
		try {
			BaseRecord patch = RecordFactory.newInstance(ModelNames.MODEL_CONNECTION,
				new String[] { FieldNames.FIELD_ID, FieldNames.FIELD_OBJECT_ID, FieldNames.FIELD_NAME, FieldNames.FIELD_ENABLED });
			patch.set(FieldNames.FIELD_ID, id);
			patch.set(FieldNames.FIELD_OBJECT_ID, objectId);
			patch.set(FieldNames.FIELD_NAME, name);
			patch.set(FieldNames.FIELD_ENABLED, enabled);
			BaseRecord upd = IOSystem.getActiveContext().getAccessPoint().update(actor, patch);
			if (upd == null) {
				logger.warn("Connection '" + name + "' enabled=" + enabled + " was not written for " + actor.get(FieldNames.FIELD_NAME) + " (update rejected)");
				return false;
			}
			logger.info("[SERVICE-SWITCH] connection '" + name + "' enabled=" + enabled + " by " + actor.get(FieldNames.FIELD_NAME));
			return true;
		} catch (FieldException | ValueException | ModelNotFoundException e) {
			logger.error("Failed to set enabled on connection '" + name + "': " + e.getMessage());
			return false;
		}
	}

	/// Idempotent: SEED_EXISTS when a record with this name is already in libDir, otherwise creates it
	/// and returns SEED_CREATED, or SEED_FAILED when the factory throws or the create returns null.
	/// refresh=true: an existing record is compared with the resource and overwritten (refreshLibraryPromptRecord).
	private static String createLibraryPromptRecord(String model, BaseRecord adminUser, BaseRecord libDir, String name, BaseRecord template, boolean refresh) {
		List<String> content = refresh ? promptContentFields(model) : new ArrayList<>();
		Query q = QueryUtil.createQuery(model, FieldNames.FIELD_NAME, name);
		q.field(FieldNames.FIELD_GROUP_ID, libDir.get(FieldNames.FIELD_ID));
		if (refresh) {
			q.field(FieldNames.FIELD_ORGANIZATION_ID, libDir.get(FieldNames.FIELD_ORGANIZATION_ID));
			List<String> req = new ArrayList<>(List.of(FieldNames.FIELD_ID, FieldNames.FIELD_OBJECT_ID, FieldNames.FIELD_NAME, FieldNames.FIELD_GROUP_ID, FieldNames.FIELD_ORGANIZATION_ID));
			req.addAll(content);
			q.setRequest(req.toArray(new String[0]));
			q.setCache(false);
		}
		BaseRecord existing = IOSystem.getActiveContext().getSearch().findRecord(q);
		if (existing != null) {
			return refresh ? refreshLibraryPromptRecord(model, adminUser, libDir, name, template, existing, content) : SEED_EXISTS;
		}

		try {
			BaseRecord cfg = newLibraryPromptRecord(model, adminUser, libDir, name, template);

			if (IOSystem.getActiveContext().getAccessPoint().create(adminUser, cfg) == null) {
				logger.error("Failed to create library " + model + " '" + name + "': create returned null");
				return SEED_FAILED;
			}
			return SEED_CREATED;
		} catch (FactoryException e) {
			logger.error("Failed to create library " + model + " '" + name + "': " + e.getMessage());
			return SEED_FAILED;
		}
	}

	/// The fields a prompt library refresh overwrites: every persisted field of the model that is not inherited from
	/// data.directory (identity, owner, group, organization and name stay as they are), and is not virtual, ephemeral,
	/// foreign or referenced. promptTemplate.sections is an EMBEDDED model list (no foreign rows), so writing the
	/// field replaces every section in the same update; nothing has to cascade.
	public static List<String> promptContentFields(String model) {
		ModelSchema ms = RecordFactory.getSchema(model);
		ModelSchema dir = RecordFactory.getSchema(ModelNames.MODEL_DIRECTORY);
		Set<String> skip = new HashSet<>();
		for (FieldSchema f : dir.getFields()) {
			skip.add(f.getName());
		}
		List<String> out = new ArrayList<>();
		for (FieldSchema f : ms.getFields()) {
			if (skip.contains(f.getName()) || f.isIdentity() || f.isVirtual() || f.isEphemeral() || f.isForeign() || f.isReferenced()) {
				continue;
			}
			out.add(f.getName());
		}
		return out;
	}

	private static BaseRecord newLibraryPromptRecord(String model, BaseRecord adminUser, BaseRecord libDir, String name, BaseRecord template) throws FactoryException {
		ParameterList plist = ParameterList.newParameterList(FieldNames.FIELD_PATH, libDir.get("path"));
		plist.parameter(FieldNames.FIELD_NAME, name);
		return IOSystem.getActiveContext().getFactory().newInstance(model, adminUser, template, plist);
	}

	/// Overwrite one existing library entry with the shipped resource. The resource is applied to a fresh instance
	/// (the same factory call the create path uses), so a content field the resource leaves out goes back to its
	/// model default rather than keeping an old value. SEED_UNCHANGED when every content field already matches
	/// (canonicalContent), so a repeated refresh writes nothing. Otherwise one PATCH: identity + name + every content
	/// field, built with the field-name newInstance overload (model-api.md: the bare overload would materialise and
	/// overwrite fields nobody set). An update that returns null is SEED_FAILED, never success.
	private static String refreshLibraryPromptRecord(String model, BaseRecord adminUser, BaseRecord libDir, String name, BaseRecord template, BaseRecord existing, List<String> content) {
		try {
			BaseRecord desired = newLibraryPromptRecord(model, adminUser, libDir, name, template);
			boolean same = true;
			for (String f : content) {
				Object want = canonicalContent(desired.hasField(f) ? desired.get(f) : null);
				Object have = canonicalContent(existing.hasField(f) ? existing.get(f) : null);
				if (!Objects.equals(want, have)) {
					same = false;
					break;
				}
			}
			if (same) {
				return SEED_UNCHANGED;
			}
			List<String> fields = new ArrayList<>(List.of(FieldNames.FIELD_ID, FieldNames.FIELD_OBJECT_ID, FieldNames.FIELD_NAME));
			fields.addAll(content);
			BaseRecord patch = RecordFactory.newInstance(model, fields.toArray(new String[0]));
			patch.set(FieldNames.FIELD_ID, existing.get(FieldNames.FIELD_ID));
			patch.set(FieldNames.FIELD_OBJECT_ID, existing.get(FieldNames.FIELD_OBJECT_ID));
			patch.set(FieldNames.FIELD_NAME, existing.get(FieldNames.FIELD_NAME));
			for (String f : content) {
				patch.set(f, desired.hasField(f) ? desired.get(f) : null);
			}
			if (IOSystem.getActiveContext().getAccessPoint().update(adminUser, patch) == null) {
				logger.error("Failed to refresh library " + model + " '" + name + "': update returned null");
				return SEED_FAILED;
			}
			logger.info("Refreshed library " + model + " '" + name + "' in " + (libDir.hasField(FieldNames.FIELD_PATH) ? libDir.get(FieldNames.FIELD_PATH) : libDir.get(FieldNames.FIELD_NAME)));
			return SEED_REFRESHED;
		} catch (FactoryException | FieldException | ValueException | ModelNotFoundException e) {
			logger.error("Failed to refresh library " + model + " '" + name + "': " + e.getMessage());
			return SEED_FAILED;
		}
	}

	/// Comparison form for refresh change detection only. Absent, null, empty string, empty list, false and zero all
	/// read as "no value"; numbers compare by value; a nested record compares field by field with each missing field
	/// taking its schema default, so a section read back from the database and the same section built from the
	/// resource compare equal whichever side materialised the defaults.
	public static Object canonicalContent(Object v) {
		if (v == null) {
			return null;
		}
		if (v instanceof BaseRecord) {
			BaseRecord r = (BaseRecord) v;
			Map<String, Object> m = new TreeMap<>();
			ModelSchema ms = (r.getSchema() != null ? RecordFactory.getSchema(r.getSchema()) : null);
			if (ms != null) {
				for (FieldSchema fs : ms.getFields()) {
					Object c = canonicalContent(r.hasField(fs.getName()) ? r.get(fs.getName()) : fs.getDefaultValue());
					if (c != null) {
						m.put(fs.getName(), c);
					}
				}
			}
			else {
				for (FieldType f : r.getFields()) {
					Object c = canonicalContent(r.get(f.getName()));
					if (c != null) {
						m.put(f.getName(), c);
					}
				}
			}
			return m.isEmpty() ? null : m;
		}
		if (v instanceof List) {
			List<?> l = (List<?>) v;
			if (l.isEmpty()) {
				return null;
			}
			List<Object> out = new ArrayList<>();
			for (Object o : l) {
				out.add(canonicalContent(o));
			}
			return out;
		}
		if (v instanceof Boolean) {
			return ((Boolean) v) ? "true" : null;
		}
		if (v instanceof Number) {
			BigDecimal d = new BigDecimal(v.toString()).stripTrailingZeros();
			return (d.signum() == 0 ? null : d.toPlainString());
		}
		if (v instanceof Enum) {
			return ((Enum<?>) v).name().toUpperCase();
		}
		String s = v.toString();
		return s.isEmpty() ? null : s;
	}
}
