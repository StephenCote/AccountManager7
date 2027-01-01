package org.cote.accountmanager.olio.llm;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.cote.accountmanager.record.BaseRecord;
import org.cote.accountmanager.schema.FieldNames;
import org.cote.accountmanager.util.LibraryUtil;

/// Explains why memory extraction will or will not run for a chatConfig, and remembers how the most
/// recent extraction attempt for each config ended.
///
/// Two halves:
///   - diagnose(user, chatConfig): inspection of the config. The only IO is the extraction-prompt lookup,
///     which runs MemoryExtractionPrompt.resolve, the chain extraction itself uses (the user's library
///     template, then the shipped templates/ resource, then the legacy prompts/ file), read as the user.
///     Reports every condition that silently disables extraction (extractMemories=false,
///     memoryExtractionEvery=0, no character pair, missing prompt) and the ones that degrade it
///     (recall budget 0, no chatOptions, very sparse cadence).
///   - recordOutcome / getLastOutcome: Chat records how each attempt ended (extracted / skipped /
///     failed / gaveup, with a reason code), so the UX can show "last extraction: skipped — LLM busy".
///     This is an in-process map: it is per JVM and is lost on restart, and an attempt made by another
///     JVM (Console7, a second Service7) is not visible here. It is a diagnostic aid, never a source of
///     truth for whether extraction ran — the memory records are.
public class MemoryDiagnostics {

	private static final Logger logger = LogManager.getLogger(MemoryDiagnostics.class);

	public static final String LEVEL_ERROR = "error";
	public static final String LEVEL_WARN = "warn";
	public static final String LEVEL_INFO = "info";

	/// Issue codes — stable strings the UX keys on.
	public static final String EXTRACT_DISABLED = "EXTRACT_DISABLED";
	public static final String CADENCE_ZERO = "CADENCE_ZERO";
	public static final String NO_CHARACTER_PAIR = "NO_CHARACTER_PAIR";
	public static final String PROMPT_NOT_FOUND = "PROMPT_NOT_FOUND";
	public static final String RECALL_DISABLED = "RECALL_DISABLED";
	public static final String NO_CHAT_OPTIONS = "NO_CHAT_OPTIONS";
	public static final String CADENCE_SPARSE = "CADENCE_SPARSE";
	/// The session's workflow could not be resolved (unreadable reference, chat library not initialized).
	public static final String WORKFLOW_UNRESOLVED = "WORKFLOW_UNRESOLVED";

	/// Outcome codes (recordOutcome).
	public static final String OUTCOME_EXTRACTED = "extracted";
	public static final String OUTCOME_SKIPPED = "skipped";
	public static final String OUTCOME_FAILED = "failed";
	public static final String OUTCOME_GAVE_UP = "gaveup";

	/// Skip / failure reason codes (in addition to the config issue codes above).
	public static final String REASON_LLM_BUSY = "LLM_BUSY";
	public static final String REASON_ALREADY_RUNNING = "ALREADY_RUNNING";
	public static final String REASON_SLOT_BUSY = "SLOT_BUSY";
	public static final String REASON_ECHO = "ECHO";
	public static final String REASON_NO_RESPONSE = "NO_RESPONSE";
	public static final String REASON_ERROR = "ERROR";
	public static final String REASON_CAP_REACHED = "CAP_REACHED";
	public static final String REASON_NO_NEW_MESSAGES = "NO_NEW_MESSAGES";
	public static final String REASON_NO_SESSION = "NO_SESSION";

	/// memoryExtractionEvery above this is flagged as sparse.
	public static final int SPARSE_CADENCE = 20;

	public static final class Issue {
		private final String code;
		private final String level;
		private final String message;
		public Issue(String code, String level, String message) {
			this.code = code;
			this.level = level;
			this.message = message;
		}
		public String getCode() { return code; }
		public String getLevel() { return level; }
		public String getMessage() { return message; }
		public Map<String, Object> toMap() {
			Map<String, Object> m = new LinkedHashMap<>();
			m.put("code", code);
			m.put("level", level);
			m.put("message", message);
			return m;
		}
	}

	public static final class Outcome {
		private final String outcome;
		private final String reason;
		private final String message;
		private final long time;
		public Outcome(String outcome, String reason, String message, long time) {
			this.outcome = outcome;
			this.reason = reason;
			this.message = message;
			this.time = time;
		}
		public String getOutcome() { return outcome; }
		public String getReason() { return reason; }
		public String getMessage() { return message; }
		public long getTime() { return time; }
		public Map<String, Object> toMap() {
			Map<String, Object> m = new LinkedHashMap<>();
			m.put("outcome", outcome);
			m.put("reason", reason);
			m.put("message", message);
			m.put("time", time);
			return m;
		}
	}

	private static final Map<String, Outcome> lastOutcomes = new ConcurrentHashMap<>();

	public static void recordOutcome(String chatConfigObjectId, String outcome, String reason, String message) {
		if (chatConfigObjectId == null) return;
		lastOutcomes.put(chatConfigObjectId, new Outcome(outcome, reason, message, System.currentTimeMillis()));
	}

	public static Outcome getLastOutcome(String chatConfigObjectId) {
		return chatConfigObjectId == null ? null : lastOutcomes.get(chatConfigObjectId);
	}

	static void clearOutcomes() {
		lastOutcomes.clear();
	}

	private static boolean bool(BaseRecord rec, String field, boolean dflt) {
		if (rec == null || !rec.hasField(field)) return dflt;
		Object v = rec.get(field);
		return (v instanceof Boolean) ? (Boolean) v : dflt;
	}

	private static int num(BaseRecord rec, String field, int dflt) {
		if (rec == null || !rec.hasField(field)) return dflt;
		Object v = rec.get(field);
		return (v instanceof Number) ? ((Number) v).intValue() : dflt;
	}

	private static String str(BaseRecord rec, String field) {
		if (rec == null || !rec.hasField(field)) return null;
		Object v = rec.get(field);
		return v == null ? null : v.toString();
	}

	private static BaseRecord ref(BaseRecord rec, String field) {
		if (rec == null || !rec.hasField(field)) return null;
		Object v = rec.get(field);
		return (v instanceof BaseRecord) ? (BaseRecord) v : null;
	}

	/// Whether the config has both characters. Memories are stored against the (system, user) character
	/// pair, so without both there is nothing to file a memory under.
	public static boolean hasCharacterPair(BaseRecord chatConfig) {
		return ChatParticipants.of(chatConfig).systemCharacter() != null && ChatParticipants.of(chatConfig).userCharacter() != null;
	}

	/// Whether the config lives in the shared /Library (a system config every user reads).
	public static boolean isLibraryConfig(BaseRecord chatConfig) {
		String gp = str(chatConfig, FieldNames.FIELD_GROUP_PATH);
		return gp != null && (gp.equals(LibraryUtil.basePath) || gp.startsWith(LibraryUtil.basePath + "/"));
	}

	/// The prompt name extraction will use — mirrors Chat.extractMemoriesFromText's fallback.
	public static String effectivePromptName(ChatMemoryParams mp) {
		String p = mp != null ? mp.getString(ChatMemoryParams.P_PROMPT) : null;
		return (p == null || p.isEmpty()) ? ChatUtil.MEMORY_EXTRACTION_MULTI_ASPECT : p;
	}

	/// Where extraction would load the prompt from: MemoryExtractionPrompt.SOURCE_LIBRARY / SOURCE_RESOURCE,
	/// or null when nothing resolves. Uses MemoryExtractionPrompt.resolve, the same chain as
	/// Chat.extractMemoriesFromText. Until 2026-12-29 this checked only the legacy prompts/<name>.json file,
	/// so a template in templates/ or in the PromptTemplates library (
	/// memoryExtractionMultiAspect) was reported PROMPT_NOT_FOUND while extraction found and used it.
	/// user may be null: the library step is then skipped and only the shipped resources count.
	static String promptSource(BaseRecord user, String promptName, BaseRecord chatConfig) {
		try {
			MemoryExtractionPrompt p = MemoryExtractionPrompt.resolve(user, promptName, null, chatConfig);
			return p != null ? p.getSource() : null;
		} catch (Exception e) {
			logger.warn("Prompt lookup failed for " + promptName + ": " + e.getMessage());
			return null;
		}
	}

	public static List<Issue> diagnose(BaseRecord chatConfig) {
		return diagnose(null, chatConfig);
	}

	/// Memory settings are workflow step params (Chat Workflow): resolved from the chat config's workflow (or the library
	/// standard) as the user. Read-only.
	public static List<Issue> diagnose(BaseRecord user, BaseRecord chatConfig) {
		ChatMemoryParams mp = (chatConfig != null && user != null) ? org.cote.accountmanager.olio.llm.workflow.ChatWorkflowUtil.memoryParamsFor(user, null, chatConfig) : null;
		return diagnose(user, chatConfig, mp);
	}

	public static List<Issue> diagnose(BaseRecord user, BaseRecord chatConfig, ChatMemoryParams mp) {
		List<Issue> out = new ArrayList<>();
		if (chatConfig == null) {
			out.add(new Issue(EXTRACT_DISABLED, LEVEL_ERROR, "No chat config — memory extraction cannot run."));
			return out;
		}
		if (mp == null) {
			out.add(new Issue(WORKFLOW_UNRESOLVED, LEVEL_ERROR,
				"The chat workflow for this config could not be resolved (not readable, or the chat library is not initialized), so its memory settings are unknown."));
			return out;
		}
		boolean extract = mp.isExtractEnabled();
		boolean episodes = mp.isEpisodeEnabled();
		int every = mp.getExtractionEvery();
		int budget = mp.isRecallEnabled() ? mp.getBudget() : 0;

		if (!extract && episodes) {
			/// W2: the Episodes step creates the memories (each linked to its episode); its cadence is range-checked >= 1.
			if (mp.getEpisodeEvery() > SPARSE_CADENCE) {
				out.add(new Issue(CADENCE_SPARSE, LEVEL_WARN,
					"Episodes are recorded every " + mp.getEpisodeEvery() + " messages, so memories are created rarely."));
			}
		}
		else if (!extract) {
			out.add(new Issue(EXTRACT_DISABLED, LEVEL_ERROR,
				"The workflow has no enabled Memory extraction or Episodes step, so no memories are created."));
		}
		else if (every <= 0) {
			out.add(new Issue(CADENCE_ZERO, LEVEL_ERROR,
				"Memory extraction is on, but its Extract every N turns is 0, which disables automatic extraction. Set it to a message count (5 is the default)."));
		}
		else if (every > SPARSE_CADENCE) {
			out.add(new Issue(CADENCE_SPARSE, LEVEL_WARN,
				"Memory extraction runs every " + every + " messages, so it runs rarely."));
		}
		if (!hasCharacterPair(chatConfig)) {
			out.add(new Issue(NO_CHARACTER_PAIR, LEVEL_ERROR,
				"No character pair — memories are stored per system/user character pair, so this chat cannot create or recall them."));
		}
		if (extract && promptSource(user, effectivePromptName(mp), chatConfig) == null) {
			out.add(new Issue(PROMPT_NOT_FOUND, LEVEL_ERROR,
				"Memory extraction prompt '" + effectivePromptName(mp) + "' was not found, so every extraction returns nothing."));
		}
		if (episodes && promptSource(user, mp.getEpisodePrompt(), chatConfig) == null) {
			out.add(new Issue(PROMPT_NOT_FOUND, LEVEL_ERROR,
				"Episode prompt '" + mp.getEpisodePrompt() + "' was not found, so no episodes or memories are recorded."));
		}
		if (budget <= 0) {
			out.add(new Issue(RECALL_DISABLED, LEVEL_WARN,
				"Memory recall is off (no enabled Memory recall step, or its token budget is 0), so memories are never injected into the conversation."));
		}
		if (chatConfig.hasField("chatOptions") && ref(chatConfig, "chatOptions") == null) {
			out.add(new Issue(NO_CHAT_OPTIONS, LEVEL_WARN,
				"This chat config has no LLM options, so requests use fallback defaults (temperature 0.9, context 8192) instead of a preset."));
		}
		return out;
	}

	/// "error" when any issue stops extraction, "warn" when only degradations are present, else "ok".
	public static String status(List<Issue> issues) {
		String s = "ok";
		for (Issue i : issues) {
			if (LEVEL_ERROR.equals(i.getLevel())) return LEVEL_ERROR;
			if (LEVEL_WARN.equals(i.getLevel())) s = LEVEL_WARN;
		}
		return s;
	}

	/// Full report for the status endpoint.
	public static Map<String, Object> report(BaseRecord chatConfig) {
		return report(null, chatConfig);
	}

	/// user: the requesting user, whose PromptTemplates library is searched first (as extraction does).
	public static Map<String, Object> report(BaseRecord user, BaseRecord chatConfig) {
		ChatMemoryParams mp = (chatConfig != null && user != null) ? org.cote.accountmanager.olio.llm.workflow.ChatWorkflowUtil.memoryParamsFor(user, null, chatConfig) : null;
		return report(user, chatConfig, mp);
	}

	public static Map<String, Object> report(BaseRecord user, BaseRecord chatConfig, ChatMemoryParams mp) {
		List<Issue> issues = diagnose(user, chatConfig, mp);
		Map<String, Object> out = new LinkedHashMap<>();
		out.put("status", status(issues));
		List<Map<String, Object>> list = new ArrayList<>();
		for (Issue i : issues) list.add(i.toMap());
		out.put("issues", list);

		Map<String, Object> settings = new LinkedHashMap<>();
		/// Keys kept from the chatConfig era so the status view reads the same; values now come from the workflow steps.
		settings.put("extractMemories", mp != null && mp.isExtractEnabled());
		settings.put("memoryExtractionEvery", mp != null ? mp.getExtractionEvery() : 0);
		settings.put("episodes", mp != null && mp.isEpisodeEnabled());
		settings.put("memoryEpisodeEvery", mp != null && mp.isEpisodeEnabled() ? mp.getEpisodeEvery() : 0);
		settings.put("memoryEpisodePrompt", mp != null && mp.isEpisodeEnabled() ? mp.getEpisodePrompt() : null);
		settings.put("memoryBudget", mp != null && mp.isRecallEnabled() ? mp.getBudget() : 0);
		settings.put("memoryRecallMinSimilarity", mp != null ? mp.getRecallMinSimilarity() : null);
		settings.put("memoryExtractionPrompt", effectivePromptName(mp));
		settings.put("memoryExtractionPromptSource", chatConfig != null ? promptSource(user, effectivePromptName(mp), chatConfig) : null);
		settings.put("hasSystemCharacter", ChatParticipants.of(chatConfig).systemCharacter() != null);
		settings.put("hasUserCharacter", ChatParticipants.of(chatConfig).userCharacter() != null);
		settings.put("hasChatOptions", ref(chatConfig, "chatOptions") != null);
		out.put("settings", settings);

		boolean library = isLibraryConfig(chatConfig);
		out.put("libraryConfig", library);
		/// "Customize" (create a character pair + a personal Open Chat) is offered for a system config
		/// with no character pair — see ChatLibraryUtil.customizeOpenChat.
		out.put("canCustomize", library && !hasCharacterPair(chatConfig));

		String oid = str(chatConfig, FieldNames.FIELD_OBJECT_ID);
		Outcome last = getLastOutcome(oid);
		out.put("lastOutcome", last != null ? last.toMap() : null);
		return out;
	}
}
