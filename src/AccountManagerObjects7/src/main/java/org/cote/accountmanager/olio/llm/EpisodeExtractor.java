package org.cote.accountmanager.olio.llm;

import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.cote.accountmanager.io.IOSystem;
import org.cote.accountmanager.io.ParameterList;
import org.cote.accountmanager.olio.InteractionEnumType;
import org.cote.accountmanager.olio.NarrativeUtil;
import org.cote.accountmanager.olio.OutcomeEnumType;
import org.cote.accountmanager.olio.ReasonEnumType;
import org.cote.accountmanager.olio.ThreatEnumType;
import org.cote.accountmanager.olio.schema.OlioFieldNames;
import org.cote.accountmanager.olio.schema.OlioModelNames;
import org.cote.accountmanager.record.BaseRecord;
import org.cote.accountmanager.schema.FieldNames;
import org.cote.accountmanager.schema.type.ActionResultEnumType;
import org.cote.accountmanager.schema.type.MemoryTypeEnumType;
import org.cote.accountmanager.util.MemoryUtil;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/// The memory.episode step's extractor (ChatWorkflowDesign §4.9, W2 item 3). ONE structured LLM call over a message
/// range [start, end) returns the episodes that happened between the two characters and, under each, the durable
/// memories it produced. Each episode becomes an olio.interaction in ~/Interactions and each memory a tool.memory
/// linked to it, both created AS THE USER through AccessPoint; the only RecordUtil writes are the §4.11 item 5 $flex
/// references (interaction actor / interactor, memory person1 / person2 / interaction), exactly as
/// MemoryUtil.createMemory already does for memories.
///
/// Orientation: actor = the system character, interactor = the user character. Claims, outcomes, threats and reasons
/// are per side. segmentStart / segmentEnd = [start, end), interactionStart / interactionEnd = the extraction time
/// (chat messages carry no timestamps). Interactions are added to the conversation's olio.event.
///
/// Idempotent per range: a range that already has an interaction on the event (same segmentStart / segmentEnd) is not
/// extracted again (a replayed R7 range after a restart, or two overlapping triggers).
public final class EpisodeExtractor {
	private static final Logger logger = LogManager.getLogger(EpisodeExtractor.class);

	public static final String INTERACTION_GROUP_PATH = "~/Interactions";
	public static final int MAX_EPISODES_CAP = 6;
	public static final int MAX_MEMORIES_PER_EPISODE = 3;
	/// OUTCOME is retired (W2 item 7): not offered, and dropped if a model returns it.
	public static final String DEFAULT_TYPES = "FACT,RELATIONSHIP,DISCOVERY,DECISION,INSIGHT";

	private EpisodeExtractor() {}

	/// One parsed memory under an episode.
	public static final class MemoryDraft {
		public MemoryTypeEnumType type;
		public String content;
		public int importance;
	}

	/// One parsed episode.
	public static final class EpisodeDraft {
		public InteractionEnumType type = InteractionEnumType.UNKNOWN;
		public String description;
		public String actorClaim;
		public String interactorClaim;
		public OutcomeEnumType actorOutcome = OutcomeEnumType.EQUILIBRIUM;
		public OutcomeEnumType interactorOutcome = OutcomeEnumType.EQUILIBRIUM;
		public ThreatEnumType actorThreat = ThreatEnumType.NONE;
		public ThreatEnumType interactorThreat = ThreatEnumType.NONE;
		public ReasonEnumType actorReason = ReasonEnumType.NONE;
		public ReasonEnumType interactorReason = ReasonEnumType.NONE;
		public List<MemoryDraft> memories = new ArrayList<>();
	}

	/// What one run produced.
	public static final class Result {
		public boolean skipped;
		public String skipReason;
		public String failure;
		public List<BaseRecord> interactions = new ArrayList<>();
		public List<BaseRecord> memories = new ArrayList<>();
		public int drafts;
	}

	// ------------------------------------------------------------------------------------------------ parse

	/// Parse the response body ({"episodes":[...]}) into drafts. Tolerates a think block, code fences and surrounding
	/// prose; a malformed episode is skipped, the others are kept. Memory types outside `allowedTypes` are dropped.
	public static List<EpisodeDraft> parse(String body, int maxEpisodes, Set<String> allowedTypes) {
		List<EpisodeDraft> out = new ArrayList<>();
		if (body == null) return out;
		String cleaned = MultiAspectMemoryParser.extractJsonObject(MultiAspectMemoryParser.stripCodeFences(MultiAspectMemoryParser.stripThink(body)));
		if (cleaned.isEmpty()) return out;
		JsonNode root;
		try {
			root = new ObjectMapper().readTree(cleaned);
		}
		catch (Exception e) {
			logger.warn("memory.episode: response is not JSON: " + e.getMessage());
			return out;
		}
		JsonNode eps = root != null ? root.get("episodes") : null;
		if (eps == null || !eps.isArray()) return out;
		int cap = Math.max(1, Math.min(maxEpisodes > 0 ? maxEpisodes : 3, MAX_EPISODES_CAP));
		for (JsonNode en : eps) {
			if (out.size() >= cap) break;
			if (en == null || !en.isObject()) continue;
			EpisodeDraft d = new EpisodeDraft();
			d.description = clip(text(en, "description"), 127);
			d.type = enumOf(InteractionEnumType.class, text(en, "type"), InteractionEnumType.UNKNOWN);
			if (d.description == null && d.type == InteractionEnumType.UNKNOWN) continue;
			d.actorClaim = clip(text(en, "actorClaim"), 127);
			d.interactorClaim = clip(text(en, "interactorClaim"), 127);
			d.actorOutcome = enumOf(OutcomeEnumType.class, text(en, "actorOutcome"), OutcomeEnumType.EQUILIBRIUM);
			d.interactorOutcome = enumOf(OutcomeEnumType.class, text(en, "interactorOutcome"), OutcomeEnumType.EQUILIBRIUM);
			d.actorThreat = enumOf(ThreatEnumType.class, text(en, "actorThreat"), ThreatEnumType.NONE);
			d.interactorThreat = enumOf(ThreatEnumType.class, text(en, "interactorThreat"), ThreatEnumType.NONE);
			d.actorReason = enumOf(ReasonEnumType.class, text(en, "actorReason"), ReasonEnumType.NONE);
			d.interactorReason = enumOf(ReasonEnumType.class, text(en, "interactorReason"), ReasonEnumType.NONE);
			JsonNode mems = en.get("memories");
			if (mems != null && mems.isArray()) {
				for (JsonNode mn : mems) {
					if (d.memories.size() >= MAX_MEMORIES_PER_EPISODE) break;
					String content = text(mn, "content");
					if (content == null) continue;
					MemoryTypeEnumType mt = enumOf(MemoryTypeEnumType.class, text(mn, "type"), null);
					if (mt == null || mt == MemoryTypeEnumType.OUTCOME) continue;
					if (allowedTypes != null && !allowedTypes.isEmpty() && !allowedTypes.contains(mt.name())) continue;
					MemoryDraft md = new MemoryDraft();
					md.type = mt;
					md.content = content;
					int imp = 5;
					JsonNode in = mn.get("importance");
					if (in != null && in.isNumber()) imp = in.asInt();
					md.importance = Math.max(1, Math.min(10, imp));
					d.memories.add(md);
				}
			}
			out.add(d);
		}
		return out;
	}

	public static Set<String> typeSet(String csv) {
		Set<String> s = new HashSet<>();
		String src = (csv == null || csv.isBlank()) ? DEFAULT_TYPES : csv;
		for (String t : src.split(",")) {
			String u = t.trim().toUpperCase(Locale.ROOT);
			if (!u.isEmpty() && !"OUTCOME".equals(u)) s.add(u);
		}
		return s;
	}

	// ------------------------------------------------------------------------------------------------ run

	/// Extract and persist the episodes of messages [start, end) of `messages`. `chat` is the session's Chat (its
	/// chatConfig names the characters, its prompt config the analysis framing); `llmChat` makes the structured call —
	/// the same Chat, or one built on the step's own chatConfig (chatConfigRef). Never throws; a failure is reported on
	/// the result.
	public static Result extract(BaseRecord user, Chat chat, Chat llmChat, List<OpenAIMessage> messages, int start, int end,
			String chatRequestObjectId, String promptName, int maxEpisodes, String types) {
		Result res = new Result();
		BaseRecord cfg = chat.getChatConfig();
		BaseRecord sysChar = cfg != null ? ChatParticipants.of(cfg).systemCharacter() : null;
		BaseRecord usrChar = cfg != null ? ChatParticipants.of(cfg).userCharacter() : null;
		if (sysChar == null || usrChar == null) {
			res.skipped = true;
			res.skipReason = "no character pair";
			return res;
		}
		if (chatRequestObjectId == null) {
			res.skipped = true;
			res.skipReason = "no session";
			return res;
		}
		for (ChatTimelineUtil.Episode e : ChatTimelineUtil.listEpisodes(user, chatRequestObjectId)) {
			if (e.segmentStart == start && e.segmentEnd == end) {
				res.skipped = true;
				res.skipReason = "range " + start + "-" + end + " already has episodes";
				return res;
			}
		}

		OpenAIRequest snap = new OpenAIRequest();
		snap.setMessages(new ArrayList<>(messages));
		String segment = ChatUtil.getFormattedChatHistory(snap, cfg, start, end).stream().collect(Collectors.joining(System.lineSeparator()));
		if (segment == null || segment.isBlank()) {
			res.skipped = true;
			res.skipReason = "empty segment";
			return res;
		}

		String pname = (promptName == null || promptName.isBlank()) ? ChatUtil.MEMORY_EPISODE : promptName;
		MemoryExtractionPrompt p = MemoryExtractionPrompt.resolve(user, pname, chat.getPromptConfig(), cfg);
		if (p == null || p.getSystemPrompt() == null) {
			res.failure = "episode prompt '" + pname + "' was not found";
			return res;
		}
		if (!p.isEpisodes()) {
			res.failure = "prompt '" + pname + "' has outputFormat " + p.getOutputFormat() + ", not episodes";
			return res;
		}
		String sysName = ChatTimelineUtil.characterName(sysChar);
		String usrName = ChatTimelineUtil.characterName(usrChar);
		String setting = null;
		try { setting = cfg.get("setting"); } catch (Exception e) { /* optional */ }
		int cap = Math.max(1, Math.min(maxEpisodes > 0 ? maxEpisodes : 3, MAX_EPISODES_CAP));
		Set<String> allowed = typeSet(types);

		String sys = p.getSystemPrompt();
		sys = PromptResourceUtil.replaceToken(sys, "systemCharName", sysName != null ? sysName : "the character");
		sys = PromptResourceUtil.replaceToken(sys, "userCharName", usrName != null ? usrName : "the user's character");
		sys = PromptResourceUtil.replaceToken(sys, "setting", setting != null ? setting : "unknown");
		sys = PromptResourceUtil.replaceToken(sys, "memoryExtractionTypes", String.join(", ", new java.util.TreeSet<>(allowed)));
		sys = PromptResourceUtil.replaceToken(sys, "memoryEpisodeMax", String.valueOf(cap));
		sys = PromptResourceUtil.replaceToken(sys, "interactionTypes", names(InteractionEnumType.values(), "NONE", "UNKNOWN"));
		sys = PromptResourceUtil.replaceToken(sys, "threatTypes", names(ThreatEnumType.values()));
		sys = PromptResourceUtil.replaceToken(sys, "reasonTypes", names(ReasonEnumType.values(), "UNKNOWN"));

		Chat caller = (llmChat != null ? llmChat : chat);
		OpenAIResponse resp = caller.structuredAnalysisCall("memory:episode", sys, segment);
		if (resp == null || resp.getMessage() == null) {
			res.failure = "the episode call to model '" + caller.analysisModel() + "' returned no response";
			return res;
		}
		List<EpisodeDraft> drafts = parse(resp.getMessage().getContent(), cap, allowed);
		res.drafts = drafts.size();
		String sourceUri = "am7://conversation/" + chatRequestObjectId;
		String ctx = Chat.rangeContext(start, end);
		for (EpisodeDraft d : drafts) {
			BaseRecord inter = createInteraction(user, sysChar, usrChar, d, start, end);
			if (inter == null) {
				res.failure = "an interaction could not be created";
				continue;
			}
			res.interactions.add(inter);
			ChatEventUtil.addInteractionToEvent(user, chatRequestObjectId, inter);
			for (MemoryDraft md : d.memories) {
				String summary = md.content.length() > 100 ? md.content.substring(0, 100) : md.content;
				BaseRecord mem = MemoryUtil.createMemory(user, md.content, summary, md.type, md.importance, sourceUri,
					chatRequestObjectId, ctx, sysChar, usrChar, inter);
				if (mem != null) res.memories.add(mem);
			}
		}
		if (!res.memories.isEmpty()) {
			int tagged = ChatCharacterRefUtil.tagMemories(user, res.memories, segment);
			if (tagged > 0) logger.info("[CHAR-REF] referencedPersons recorded on " + tagged + " episode memory record(s)");
		}
		logger.info("[EPISODE] range " + start + "-" + end + ": " + drafts.size() + " episode(s), " + res.interactions.size()
			+ " interaction(s), " + res.memories.size() + " memorie(s) for session " + chatRequestObjectId);
		return res;
	}

	/// Two-phase create as the user: scalar fields through AccessPoint.create, then the $flex actor / interactor refs
	/// through RecordUtil (§4.11 item 5).
	static BaseRecord createInteraction(BaseRecord user, BaseRecord actor, BaseRecord interactor, EpisodeDraft d, int start, int end) {
		try {
			ParameterList plist = ParameterList.newParameterList(FieldNames.FIELD_PATH, INTERACTION_GROUP_PATH);
			plist.parameter(FieldNames.FIELD_NAME, d.type.name() + " " + java.util.UUID.randomUUID().toString().substring(0, 8));
			BaseRecord inter = IOSystem.getActiveContext().getFactory().newInstance(OlioModelNames.MODEL_INTERACTION, user, null, plist);
			ZonedDateTime now = ZonedDateTime.now();
			inter.set(FieldNames.FIELD_TYPE, d.type);
			inter.set(FieldNames.FIELD_STATE, ActionResultEnumType.COMPLETE);
			if (d.description != null) inter.set(FieldNames.FIELD_DESCRIPTION, d.description);
			inter.set(OlioFieldNames.FIELD_INTERACTION_START, now);
			inter.set(OlioFieldNames.FIELD_INTERACTION_END, now);
			inter.set("segmentStart", start);
			inter.set("segmentEnd", end);
			inter.set(OlioFieldNames.FIELD_ACTOR_TYPE, actor.getSchema());
			inter.set("interactorType", interactor.getSchema());
			if (d.actorClaim != null) inter.set("actorClaim", d.actorClaim);
			if (d.interactorClaim != null) inter.set("interactorClaim", d.interactorClaim);
			inter.set("actorOutcome", d.actorOutcome);
			inter.set("interactorOutcome", d.interactorOutcome);
			inter.set("actorThreat", d.actorThreat);
			inter.set("interactorThreat", d.interactorThreat);
			inter.set("actorReason", d.actorReason);
			inter.set("interactorReason", d.interactorReason);
			inter = IOSystem.getActiveContext().getAccessPoint().create(user, inter);
			if (inter == null) {
				logger.error("memory.episode: interaction create was refused");
				return null;
			}
			inter.set(OlioFieldNames.FIELD_ACTOR, actor);
			inter.set(OlioFieldNames.FIELD_INTERACTOR, interactor);
			IOSystem.getActiveContext().getRecordUtil().updateRecord(inter);
			return inter;
		}
		catch (Exception e) {
			logger.error("memory.episode: error creating interaction: " + e.getMessage());
			return null;
		}
	}

	// ------------------------------------------------------------------------------------------------ helpers

	private static String text(JsonNode n, String f) {
		if (n == null) return null;
		JsonNode v = n.get(f);
		if (v == null || v.isNull()) return null;
		String s = v.asText();
		return NarrativeUtil.isMeaningful(s) ? s.trim() : null;
	}

	private static String clip(String s, int max) {
		if (s == null) return null;
		return s.length() <= max ? s : s.substring(0, max);
	}

	static <E extends Enum<E>> E enumOf(Class<E> cls, String v, E dflt) {
		if (v == null) return dflt;
		try {
			return Enum.valueOf(cls, v.trim().toUpperCase(Locale.ROOT).replace(' ', '_').replace('-', '_'));
		}
		catch (IllegalArgumentException e) {
			return dflt;
		}
	}

	private static String names(Enum<?>[] vals, String... skip) {
		List<String> sk = Arrays.asList(skip);
		return Arrays.stream(vals).map(Enum::name).filter(n -> !sk.contains(n)).collect(Collectors.joining(", "));
	}
}
