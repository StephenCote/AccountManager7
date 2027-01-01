package org.cote.accountmanager.olio.llm;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.cote.accountmanager.io.IOSystem;
import org.cote.accountmanager.io.Query;
import org.cote.accountmanager.io.QueryUtil;
import org.cote.accountmanager.olio.InteractionEnumType;
import org.cote.accountmanager.olio.OlioUtil;
import org.cote.accountmanager.olio.schema.OlioFieldNames;
import org.cote.accountmanager.olio.schema.OlioModelNames;
import org.cote.accountmanager.record.BaseRecord;
import org.cote.accountmanager.schema.FieldNames;
import org.cote.accountmanager.util.MemoryUtil;

/// The conversation's episode timeline and the relationship derived from it (ChatWorkflowDesign §4.9 / W2 items 4, 5,
/// 13). Pure reads, as the user, through AccessPoint: the conversation's olio.event → its interactions participation
/// list → each interaction by id (AccessPoint.find, so every record is authorized on its own). Nothing here writes,
/// and no group or record is ever created on this path.
///
/// An episode is one olio.interaction recorded by the memory.episode step: actor = the system character, interactor =
/// the user character, segmentStart / segmentEnd = the message range [start, end) it was extracted from (0 = unknown,
/// which is what rows written before W2 read, because the boot DDL patch gives int columns a 0 default).
public final class ChatTimelineUtil {
	private static final Logger logger = LogManager.getLogger(ChatTimelineUtil.class);

	/// Most interactions read for one conversation (oldest beyond this are ignored).
	public static final int MAX_EPISODES = 200;

	public static final String GROUP_HOSTILE = "hostile";
	public static final String GROUP_NEGATIVE = "negative";
	public static final String GROUP_POSITIVE = "positive";
	public static final String GROUP_NEUTRAL = "neutral";

	static final String[] INTERACTION_FIELDS = {
		FieldNames.FIELD_ID, FieldNames.FIELD_OBJECT_ID, FieldNames.FIELD_GROUP_ID, FieldNames.FIELD_ORGANIZATION_ID,
		FieldNames.FIELD_OWNER_ID, FieldNames.FIELD_TYPE, FieldNames.FIELD_DESCRIPTION, "actorClaim", "interactorClaim",
		"actorOutcome", "interactorOutcome", "actorThreat", "interactorThreat", "actorReason", "interactorReason",
		"segmentStart", "segmentEnd", OlioFieldNames.FIELD_INTERACTION_START, OlioFieldNames.FIELD_INTERACTION_END
	};

	private ChatTimelineUtil() {}

	/// One recorded episode, flattened for scoring and rendering.
	public static final class Episode {
		public long id;
		public String objectId;
		public String type;
		public String typeGroup;
		public String description;
		public String actorClaim;
		public String interactorClaim;
		public String actorOutcome;
		public String interactorOutcome;
		public String actorThreat;
		public String interactorThreat;
		public int segmentStart;
		public int segmentEnd;
		public double valence;
		public BaseRecord record;
	}

	/// The relationship derived on the fly from the episodes (never persisted; W2 item 5).
	public static final class Relationship {
		public int episodes;
		public int positive;
		public int negative;
		public int threats;
		/// Recency-weighted mean episode valence, -1..1 (0 with no episodes).
		public double valence;
		/// "improving" / "worsening" / "steady" (the last three episodes against the three before them).
		public String trend = "steady";
		/// The most recent hostile / negative / threatening episode, or null.
		public Episode lastNegative;
		public List<String> lines = new ArrayList<>();
	}

	// ------------------------------------------------------------------------------------------------ reads

	/// This conversation's episodes, read as the user, ordered by segmentEnd (unknown ranges first, then by id).
	public static List<Episode> listEpisodes(BaseRecord user, String chatRequestObjectId) {
		List<Episode> out = new ArrayList<>();
		if (user == null || chatRequestObjectId == null) return out;
		BaseRecord event = ChatEventUtil.getChatEvent(user, chatRequestObjectId);
		if (event == null) return out;
		try {
			Query eq = QueryUtil.createQuery(OlioModelNames.MODEL_EVENT, FieldNames.FIELD_ID, event.get(FieldNames.FIELD_ID));
			eq.field(FieldNames.FIELD_ORGANIZATION_ID, user.get(FieldNames.FIELD_ORGANIZATION_ID));
			eq.setRequest(new String[] {FieldNames.FIELD_ID, FieldNames.FIELD_OBJECT_ID, FieldNames.FIELD_GROUP_ID, FieldNames.FIELD_ORGANIZATION_ID, OlioFieldNames.FIELD_INTERACTIONS});
			eq.setCache(false);
			BaseRecord ev = IOSystem.getActiveContext().getAccessPoint().find(user, eq);
			if (ev == null) return out;
			List<BaseRecord> refs = ev.get(OlioFieldNames.FIELD_INTERACTIONS);
			if (refs == null) return out;
			int from = Math.max(0, refs.size() - MAX_EPISODES);
			for (int i = from; i < refs.size(); i++) {
				BaseRecord ref = refs.get(i);
				Long iid = ref != null ? ref.get(FieldNames.FIELD_ID) : null;
				if (iid == null || iid <= 0L) continue;
				Query iq = QueryUtil.createQuery(OlioModelNames.MODEL_INTERACTION, FieldNames.FIELD_ID, iid);
				iq.field(FieldNames.FIELD_ORGANIZATION_ID, user.get(FieldNames.FIELD_ORGANIZATION_ID));
				iq.setRequest(INTERACTION_FIELDS);
				iq.setCache(false);
				BaseRecord inter = IOSystem.getActiveContext().getAccessPoint().find(user, iq);
				if (inter != null) out.add(toEpisode(inter));
			}
		}
		catch (Exception e) {
			logger.warn("listEpisodes(" + chatRequestObjectId + "): " + e.getMessage());
		}
		out.sort(Comparator.comparingInt((Episode e) -> e.segmentEnd).thenComparingLong(e -> e.id));
		return out;
	}

	public static Episode toEpisode(BaseRecord inter) {
		Episode e = new Episode();
		e.record = inter;
		Long id = inter.get(FieldNames.FIELD_ID);
		e.id = id != null ? id : 0L;
		e.objectId = inter.get(FieldNames.FIELD_OBJECT_ID);
		e.type = enumName(inter, FieldNames.FIELD_TYPE, "UNKNOWN");
		e.typeGroup = typeGroup(e.type);
		e.description = str(inter, FieldNames.FIELD_DESCRIPTION);
		e.actorClaim = str(inter, "actorClaim");
		e.interactorClaim = str(inter, "interactorClaim");
		e.actorOutcome = enumName(inter, "actorOutcome", "EQUILIBRIUM");
		e.interactorOutcome = enumName(inter, "interactorOutcome", "EQUILIBRIUM");
		e.actorThreat = enumName(inter, "actorThreat", "NONE");
		e.interactorThreat = enumName(inter, "interactorThreat", "NONE");
		e.segmentStart = intOf(inter, "segmentStart");
		e.segmentEnd = intOf(inter, "segmentEnd");
		e.valence = valence(e);
		return e;
	}

	// ------------------------------------------------------------------------------------------------ scoring

	/// hostile: betrayal, threats, violence, coercion, open conflict; negative: the other negative interaction types;
	/// positive: InteractionEnumType's positive list; neutral: everything else. BETRAY is in neither of
	/// InteractionEnumType's lists (the sim reads those lists, so they are left alone) and is hostile here.
	public static String typeGroup(String type) {
		if (type == null) return GROUP_NEUTRAL;
		String t = type.toUpperCase(Locale.ROOT);
		switch (t) {
			case "BETRAY": case "THREATEN": case "COMBAT": case "COERCE": case "CONFLICT": case "OPPOSE":
				return GROUP_HOSTILE;
			default:
				break;
		}
		InteractionEnumType it;
		try {
			it = InteractionEnumType.valueOf(t);
		}
		catch (IllegalArgumentException e) {
			return GROUP_NEUTRAL;
		}
		if (InteractionEnumType.isNegative(it)) return GROUP_NEGATIVE;
		if (InteractionEnumType.isPositive(it)) return GROUP_POSITIVE;
		return GROUP_NEUTRAL;
	}

	static int outcomeScore(String o) {
		if (o == null) return 0;
		switch (o.toUpperCase(Locale.ROOT)) {
			case "VERY_FAVORABLE": return 2;
			case "FAVORABLE": return 1;
			case "UNFAVORABLE": return -1;
			case "VERY_UNFAVORABLE": return -2;
			default: return 0;
		}
	}

	public static boolean isThreat(String t) {
		return t != null && !t.isEmpty() && !"NONE".equalsIgnoreCase(t) && !"UNKNOWN".equalsIgnoreCase(t);
	}

	/// How the episode went for the relationship, -1..1: the type group (hostile -1, negative -0.6, positive +0.6),
	/// the two outcomes (worse of the two weighs most: a betrayal that paid off for the actor is still a betrayal), and
	/// a threat either side faced (-0.3).
	public static double valence(Episode e) {
		double v;
		switch (e.typeGroup) {
			case GROUP_HOSTILE: v = -1.0; break;
			case GROUP_NEGATIVE: v = -0.6; break;
			case GROUP_POSITIVE: v = 0.6; break;
			default: v = 0.0; break;
		}
		int a = outcomeScore(e.actorOutcome);
		int b = outcomeScore(e.interactorOutcome);
		v += 0.2 * Math.min(a, b) + 0.05 * Math.max(a, b);
		if (isThreat(e.actorThreat) || isThreat(e.interactorThreat)) v -= 0.3;
		return Math.max(-1.0, Math.min(1.0, v));
	}

	public static boolean isNegativeEpisode(Episode e) {
		return GROUP_HOSTILE.equals(e.typeGroup) || GROUP_NEGATIVE.equals(e.typeGroup) || isThreat(e.actorThreat) || isThreat(e.interactorThreat);
	}

	/// Derive the relationship from `eps` (oldest first). Each episode's weight halves every `halfLife` episodes back
	/// (0 or less = 3), so a betrayal stays visible for several episodes without freezing the relationship forever.
	public static Relationship relationship(List<Episode> eps, String actorName, String interactorName, int messageCount, List<OpenAIMessage> messages, int halfLife) {
		Relationship r = new Relationship();
		if (eps == null || eps.isEmpty()) return r;
		double hl = halfLife > 0 ? halfLife : 3;
		double wsum = 0, vsum = 0;
		int n = eps.size();
		for (int i = 0; i < n; i++) {
			Episode e = eps.get(i);
			double w = Math.pow(0.5, (n - 1 - i) / hl);
			wsum += w;
			vsum += w * e.valence;
			if (GROUP_POSITIVE.equals(e.typeGroup)) r.positive++;
			if (GROUP_HOSTILE.equals(e.typeGroup) || GROUP_NEGATIVE.equals(e.typeGroup)) r.negative++;
			if (isThreat(e.actorThreat) || isThreat(e.interactorThreat)) r.threats++;
			if (isNegativeEpisode(e)) r.lastNegative = e;
		}
		r.episodes = n;
		r.valence = round2(wsum > 0 ? vsum / wsum : 0);
		if (n >= 2) {
			int k = Math.min(3, n / 2);
			double recent = 0, prior = 0;
			for (int i = n - k; i < n; i++) recent += eps.get(i).valence;
			for (int i = n - 2 * k; i < n - k; i++) prior += eps.get(i).valence;
			double d = (recent - prior) / k;
			r.trend = d > 0.25 ? "improving" : (d < -0.25 ? "worsening" : "steady");
		}
		String a = actorName != null ? actorName : "the character";
		String b = interactorName != null ? interactorName : "the user's character";
		r.lines.add("Relationship between " + a + " and " + b + ": " + valenceWord(r.valence) + " (valence " + fmt(r.valence) + ", " + r.trend + ")");
		r.lines.add("Episodes so far: " + n + " (" + r.positive + " positive, " + r.negative + " negative, " + r.threats + " with a threat)");
		if (r.lastNegative != null) {
			int ago = repliesAgo(r.lastNegative.segmentEnd, messageCount, messages);
			r.lines.add("Last " + typeLabel(r.lastNegative.type) + (ago >= 0 ? " (" + agoText(ago) + ")" : "") + ": "
				+ (r.lastNegative.description != null ? r.lastNegative.description : typeLabel(r.lastNegative.type)));
		}
		return r;
	}

	public static String valenceWord(double v) {
		if (v <= -0.5) return "hostile";
		if (v <= -0.15) return "strained";
		if (v < 0.15) return "neutral";
		if (v < 0.5) return "warm";
		return "close";
	}

	/// The ${relationship.*} tokens.
	public static Map<String, String> relationshipTokens(Relationship r) {
		Map<String, String> m = new LinkedHashMap<>();
		m.put("relationship.valence", fmt(r.valence));
		m.put("relationship.state", r.episodes > 0 ? valenceWord(r.valence) : "");
		m.put("relationship.trend", r.episodes > 0 ? r.trend : "");
		m.put("relationship.episodes", String.valueOf(r.episodes));
		m.put("relationship.negative", String.valueOf(r.negative));
		m.put("relationship.threats", String.valueOf(r.threats));
		m.put("relationship.lastNegative", r.lastNegative != null && r.lastNegative.description != null ? r.lastNegative.description : "");
		m.put("relationship.summary", String.join("; ", r.lines));
		return m;
	}

	// ------------------------------------------------------------------------------------------------ timeline

	/// Index of the first message still on the wire: the first non-pruned message at or after `offset`.
	public static int wireStart(List<OpenAIMessage> msgs, int offset) {
		if (msgs == null) return 0;
		int i = Math.max(0, offset);
		while (i < msgs.size() && msgs.get(i).isPruned()) i++;
		return i;
	}

	/// Episodes whose whole range has scrolled out of the wire window (segmentEnd <= wireStart). Episodes with an
	/// unknown range (pre-W2 rows) are never selected: nothing says whether the model can still see them.
	public static List<Episode> scrolledOut(List<Episode> eps, int wireStart) {
		List<Episode> out = new ArrayList<>();
		if (eps == null) return out;
		for (Episode e : eps) {
			if (e.segmentEnd > 0 && e.segmentEnd <= wireStart) out.add(e);
		}
		return out;
	}

	/// Assistant replies since message index `segmentEnd` (-1 when unknown).
	public static int repliesAgo(int segmentEnd, int messageCount, List<OpenAIMessage> messages) {
		if (segmentEnd <= 0) return -1;
		if (messages != null) {
			int c = 0;
			for (int i = Math.min(segmentEnd, messages.size()); i < messages.size(); i++) {
				if (Chat.assistantRole.equals(messages.get(i).getRole())) c++;
			}
			return c;
		}
		return messageCount > segmentEnd ? (messageCount - segmentEnd + 1) / 2 : 0;
	}

	public static String agoText(int ago) {
		if (ago <= 0) return "in the latest reply";
		return ago == 1 ? "1 reply ago" : ago + " replies ago";
	}

	public static String typeLabel(String type) {
		if (type == null) return "episode";
		return type.toLowerCase(Locale.ROOT).replace('_', ' ');
	}

	public static final String DEFAULT_HEADER = "Earlier in this conversation (no longer in the visible history), in order:";
	public static final String DEFAULT_ENTRY = "- ${ago}: ${type} — ${description}${claims}${outcomes}";

	/// Deterministic render of `eps` (oldest first) through `entryTemplate` (tokens ${ago}, ${type}, ${description},
	/// ${actor}, ${interactor}, ${actorClaim}, ${interactorClaim}, ${actorOutcome}, ${interactorOutcome}, ${threat},
	/// ${claims}, ${outcomes}) under `header`; the newest `max` entries only. Empty when there is nothing to say.
	public static String renderTimeline(List<Episode> eps, String header, String entryTemplate, String actorName, String interactorName,
			int messageCount, List<OpenAIMessage> messages, int max) {
		if (eps == null || eps.isEmpty()) return "";
		String h = (header != null && !header.isBlank()) ? header : DEFAULT_HEADER;
		String tpl = (entryTemplate != null && !entryTemplate.isBlank()) ? entryTemplate : DEFAULT_ENTRY;
		String a = actorName != null ? actorName : "the character";
		String b = interactorName != null ? interactorName : "the user's character";
		int from = (max > 0 && eps.size() > max) ? eps.size() - max : 0;
		StringBuilder sb = new StringBuilder(h);
		for (int i = from; i < eps.size(); i++) {
			Episode e = eps.get(i);
			Map<String, String> t = new HashMap<>();
			t.put("ago", agoText(repliesAgo(e.segmentEnd, messageCount, messages)));
			t.put("type", typeLabel(e.type));
			t.put("description", e.description != null ? e.description : typeLabel(e.type));
			t.put("actor", a);
			t.put("interactor", b);
			t.put("actorClaim", nz(e.actorClaim));
			t.put("interactorClaim", nz(e.interactorClaim));
			t.put("actorOutcome", typeLabel(e.actorOutcome));
			t.put("interactorOutcome", typeLabel(e.interactorOutcome));
			String threat = isThreat(e.interactorThreat) ? b + " faced " + typeLabel(e.interactorThreat)
				: (isThreat(e.actorThreat) ? a + " faced " + typeLabel(e.actorThreat) : "");
			t.put("threat", threat);
			StringBuilder claims = new StringBuilder();
			if (!nz(e.actorClaim).isEmpty()) claims.append(" ").append(a).append(": \"").append(e.actorClaim).append("\".");
			if (!nz(e.interactorClaim).isEmpty()) claims.append(" ").append(b).append(": \"").append(e.interactorClaim).append("\".");
			t.put("claims", claims.toString());
			t.put("outcomes", " (for " + a + ": " + typeLabel(e.actorOutcome) + "; for " + b + ": " + typeLabel(e.interactorOutcome)
				+ (threat.isEmpty() ? "" : "; " + threat) + ")");
			String line = tpl;
			for (Map.Entry<String, String> en : t.entrySet()) {
				line = line.replace("${" + en.getKey() + "}", en.getValue());
			}
			sb.append(System.lineSeparator()).append(line);
		}
		return sb.toString();
	}

	// ------------------------------------------------------------------------------------------------ REST

	/// GET /chat/workflow/session/{oid}/interactions: the conversation's episodes (oldest first) with their linked
	/// memories and the derived relationship. Read-only, as the user. Null when the session is not readable.
	public static Map<String, Object> history(BaseRecord user, String chatRequestObjectId) {
		Query q = QueryUtil.createQuery(OlioModelNames.MODEL_CHAT_REQUEST, FieldNames.FIELD_OBJECT_ID, chatRequestObjectId);
		q.field(FieldNames.FIELD_ORGANIZATION_ID, user.get(FieldNames.FIELD_ORGANIZATION_ID));
		q.setRequest(new String[] {FieldNames.FIELD_ID, FieldNames.FIELD_OBJECT_ID, FieldNames.FIELD_GROUP_ID, FieldNames.FIELD_ORGANIZATION_ID, FieldNames.FIELD_OWNER_ID, "chatConfig", "sessionType", "session"});
		/// session is a $flex foreign field: without sessionType in the projection it never resolves, and messageCount /
		/// repliesAgo read 0 (found by chatTimeline.spec's payload, 2026-12-31).
		q.setCache(false);
		BaseRecord chatReq = IOSystem.getActiveContext().getAccessPoint().find(user, q);
		if (chatReq == null) return null;

		List<OpenAIMessage> messages = null;
		BaseRecord sref = chatReq.get("session");
		if (sref != null && sref.get(FieldNames.FIELD_ID) != null) {
			BaseRecord sess = OlioUtil.getFullRecord(sref, false);
			if (sess != null) messages = new OpenAIRequest(sess).getMessages();
		}
		int messageCount = messages != null ? messages.size() : 0;

		String actorName = null, interactorName = null;
		BaseRecord cfgRef = chatReq.get("chatConfig");
		if (cfgRef != null && cfgRef.get(FieldNames.FIELD_ID) != null) {
			Query cq = QueryUtil.createQuery(OlioModelNames.MODEL_CHAT_CONFIG, FieldNames.FIELD_ID, cfgRef.get(FieldNames.FIELD_ID));
			cq.field(FieldNames.FIELD_ORGANIZATION_ID, user.get(FieldNames.FIELD_ORGANIZATION_ID));
			cq.setRequest(new String[] {FieldNames.FIELD_ID, FieldNames.FIELD_OBJECT_ID, FieldNames.FIELD_GROUP_ID, FieldNames.FIELD_ORGANIZATION_ID, "systemCharacter", "userCharacter"});
			cq.setCache(false);
			BaseRecord cfg = IOSystem.getActiveContext().getAccessPoint().find(user, cq);
			if (cfg != null) {
				actorName = characterName(ChatParticipants.of(cfg).systemCharacter());
				interactorName = characterName(ChatParticipants.of(cfg).userCharacter());
			}
		}

		List<Episode> eps = listEpisodes(user, chatRequestObjectId);
		Map<Long, List<Map<String, Object>>> byInteraction = new HashMap<>();
		for (BaseRecord mem : MemoryUtil.findConversationMemories(user, chatRequestObjectId)) {
			BaseRecord ir = mem.hasField("interaction") ? mem.get("interaction") : null;
			Long iid = ir != null ? ir.get(FieldNames.FIELD_ID) : null;
			if (iid == null || iid <= 0L) continue;
			Map<String, Object> mm = new LinkedHashMap<>();
			mm.put("objectId", mem.get(FieldNames.FIELD_OBJECT_ID));
			mm.put("memoryType", enumName(mem, "memoryType", "NOTE"));
			mm.put("summary", str(mem, "summary"));
			mm.put("content", str(mem, "content"));
			byInteraction.computeIfAbsent(iid, k -> new ArrayList<>()).add(mm);
		}

		List<Map<String, Object>> list = new ArrayList<>();
		for (Episode e : eps) {
			Map<String, Object> m = new LinkedHashMap<>();
			m.put("objectId", e.objectId);
			m.put("type", e.type);
			m.put("typeGroup", e.typeGroup);
			m.put("description", e.description);
			m.put("actorName", actorName);
			m.put("interactorName", interactorName);
			m.put("actorClaim", e.actorClaim);
			m.put("interactorClaim", e.interactorClaim);
			m.put("actorOutcome", e.actorOutcome);
			m.put("interactorOutcome", e.interactorOutcome);
			m.put("actorThreat", e.actorThreat);
			m.put("interactorThreat", e.interactorThreat);
			m.put("segmentStart", e.segmentStart);
			m.put("segmentEnd", e.segmentEnd);
			m.put("valence", round2(e.valence));
			m.put("repliesAgo", repliesAgo(e.segmentEnd, messageCount, messages));
			m.put("memories", byInteraction.getOrDefault(e.id, new ArrayList<>()));
			list.add(m);
		}

		Relationship r = relationship(eps, actorName, interactorName, messageCount, messages, 0);
		Map<String, Object> rel = new LinkedHashMap<>();
		rel.put("episodes", r.episodes);
		rel.put("valence", r.valence);
		rel.put("trend", r.trend);
		rel.put("lastNegative", r.lastNegative != null ? r.lastNegative.description : null);
		rel.put("lines", r.lines);

		Map<String, Object> out = new LinkedHashMap<>();
		out.put("messageCount", messageCount);
		out.put("interactions", list);
		out.put("relationship", rel);
		return out;
	}

	// ------------------------------------------------------------------------------------------------ helpers

	public static String characterName(BaseRecord c) {
		if (c == null) return null;
		try {
			if (!c.hasField(FieldNames.FIELD_FIRST_NAME) || c.get(FieldNames.FIELD_FIRST_NAME) == null) {
				IOSystem.getActiveContext().getReader().populate(c, new String[] {FieldNames.FIELD_FIRST_NAME, FieldNames.FIELD_NAME});
			}
			String n = c.hasField(FieldNames.FIELD_FIRST_NAME) ? c.get(FieldNames.FIELD_FIRST_NAME) : null;
			if (n == null && c.hasField(FieldNames.FIELD_NAME)) n = c.get(FieldNames.FIELD_NAME);
			return n;
		}
		catch (Exception e) {
			return null;
		}
	}

	static String enumName(BaseRecord r, String f, String dflt) {
		try {
			if (!r.hasField(f)) return dflt;
			Object v = r.get(f);
			if (v == null) return dflt;
			String s = v.toString();
			return s.isEmpty() ? dflt : s.toUpperCase(Locale.ROOT);
		}
		catch (Exception e) {
			return dflt;
		}
	}

	static String str(BaseRecord r, String f) {
		try {
			if (!r.hasField(f)) return null;
			Object v = r.get(f);
			return v != null ? v.toString() : null;
		}
		catch (Exception e) {
			return null;
		}
	}

	static int intOf(BaseRecord r, String f) {
		try {
			if (!r.hasField(f)) return 0;
			Object v = r.get(f);
			return (v instanceof Number) ? ((Number) v).intValue() : 0;
		}
		catch (Exception e) {
			return 0;
		}
	}

	private static String nz(String s) {
		return (s == null || "null".equalsIgnoreCase(s.trim())) ? "" : s;
	}

	static double round2(double v) {
		return Math.round(v * 100.0) / 100.0;
	}

	static String fmt(double v) {
		return String.format(Locale.ROOT, "%.2f", v);
	}
}
