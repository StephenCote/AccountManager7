package org.cote.accountmanager.olio.llm;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.cote.accountmanager.io.IOSystem;
import org.cote.accountmanager.io.Query;
import org.cote.accountmanager.io.QueryUtil;
import org.cote.accountmanager.olio.NarrativeUtil;
import org.cote.accountmanager.olio.OlioUtil;
import org.cote.accountmanager.olio.schema.OlioModelNames;
import org.cote.accountmanager.record.BaseRecord;
import org.cote.accountmanager.record.RecordFactory;
import org.cote.accountmanager.schema.FieldNames;
import org.cote.accountmanager.schema.ModelNames;

/**
 * Third-party character references in chat messages (2026-12-29).
 *
 * <pre>  @[Display Name](charPersonObjectId)</pre>
 *
 * The Ux inserts the token from an @ typeahead or the composer's character picker. Stored history keeps the raw
 * token — a durable link to the real olio.charPerson — and nothing is rewritten on receipt. Per LLM call,
 * {@link #applyToWire} works on the wire copy only: every token becomes the plain display name, and a
 * "Referenced characters" block with each character's public description is appended to the system message.
 * Chat turns, memory extraction, keyframes and summaries all reach the LLM through Chat.chatInternal, so one hook
 * gives every one of them the same grounding, and the model can tell a real character from one it invented.
 *
 * Characters are resolved as the chat user through AccessPoint (PBAC applies). A reference the user cannot read,
 * or one whose record is gone, is still renamed on the wire but listed as "details unavailable", and never
 * recorded on a memory. At most {@link #MAX_REFS} distinct characters are described per call (first seen wins).
 */
public class ChatCharacterRefUtil {
	private static final Logger logger = LogManager.getLogger(ChatCharacterRefUtil.class);

	/// group 1 display name, group 2 objectId
	public static final Pattern REF = Pattern.compile(
		"@\\[([^\\]\\r\\n]{1,80})\\]\\(([0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12})\\)");
	public static final int MAX_REFS = 8;
	public static final String BLOCK_HEADER = "REFERENCED CHARACTERS (real, existing characters named in this conversation; they are not invented, so use these details when they come up):";
	public static final String UNAVAILABLE = "details unavailable";
	public static final String FIELD_REFERENCED_PERSONS = "referencedPersons";

	public static boolean hasRef(String text) {
		return text != null && text.indexOf("@[") >= 0 && REF.matcher(text).find();
	}

	/// objectId -> display name, first-seen order, deduplicated by objectId.
	public static Map<String, String> find(Collection<String> texts) {
		Map<String, String> out = new LinkedHashMap<>();
		if (texts == null) return out;
		for (String t : texts) {
			if (!hasRef(t)) continue;
			Matcher m = REF.matcher(t);
			while (m.find()) {
				out.putIfAbsent(m.group(2).toLowerCase(), m.group(1).trim());
			}
		}
		return out;
	}

	public static Map<String, String> find(String text) {
		return find(java.util.Collections.singletonList(text));
	}

	/// Every token replaced by its display name.
	public static String toNames(String text) {
		if (!hasRef(text)) return text;
		return REF.matcher(text).replaceAll(mr -> Matcher.quoteReplacement(mr.group(1).trim()));
	}

	/// The referenced olio.charPerson, fully planned, as the user sees it; null when absent or not readable.
	public static BaseRecord resolve(BaseRecord user, String objectId) {
		if (user == null || objectId == null) return null;
		try {
			Query q = QueryUtil.createQuery(OlioModelNames.MODEL_CHAR_PERSON, FieldNames.FIELD_OBJECT_ID, objectId);
			q.field(FieldNames.FIELD_ORGANIZATION_ID, user.get(FieldNames.FIELD_ORGANIZATION_ID));
			OlioUtil.planMost(q);
			return IOSystem.getActiveContext().getAccessPoint().find(user, q);
		}
		catch (Exception e) {
			logger.warn("Character reference " + objectId + " could not be resolved: " + e.getMessage());
			return null;
		}
	}

	/// objectId -> resolved person (null value when not resolvable), capped at MAX_REFS.
	public static Map<String, BaseRecord> resolveAll(BaseRecord user, Map<String, String> refs) {
		Map<String, BaseRecord> out = new LinkedHashMap<>();
		for (String oid : refs.keySet()) {
			if (out.size() >= MAX_REFS) break;
			out.put(oid, resolve(user, oid));
		}
		return out;
	}

	/// The block appended to the system message; null when there are no references.
	public static String buildBlock(Map<String, String> refs, Map<String, BaseRecord> resolved) {
		if (refs == null || refs.isEmpty()) return null;
		StringBuilder b = new StringBuilder(BLOCK_HEADER);
		for (Map.Entry<String, BaseRecord> e : resolved.entrySet()) {
			BaseRecord p = e.getValue();
			String name = refs.get(e.getKey());
			String desc = null;
			if (p != null) {
				String full = p.get(FieldNames.FIELD_NAME);
				if (full != null && !full.isBlank() && !full.equals(name)) name = name + " (" + full + ")";
				try {
					desc = NarrativeUtil.describeForPrompt(null, p, true, false, false);
				}
				catch (Exception ex) {
					logger.warn("Could not describe referenced character " + e.getKey() + ": " + ex.getMessage());
				}
			}
			b.append(System.lineSeparator()).append("- ").append(name).append(": ")
				.append(desc != null && !desc.isBlank() ? desc.trim() : UNAVAILABLE);
		}
		return b.toString();
	}

	/// Rewrite the wire copy: names in place of tokens, and the block appended to the first system message (or a
	/// new leading system message). Returns the number of distinct characters referenced (0 = untouched).
	public static int applyToWire(BaseRecord user, OpenAIRequest wireReq, String systemRole) {
		List<OpenAIMessage> msgs = wireReq.getMessages();
		if (msgs == null || msgs.isEmpty()) return 0;
		List<String> texts = new ArrayList<>();
		for (OpenAIMessage m : msgs) texts.add(m.getContent());
		Map<String, String> refs = find(texts);
		if (refs.isEmpty()) return 0;

		for (OpenAIMessage m : msgs) {
			String c = m.getContent();
			if (hasRef(c)) m.setContent(toNames(c));
		}
		String block = buildBlock(refs, resolveAll(user, refs));
		OpenAIMessage sys = null;
		for (OpenAIMessage m : msgs) {
			if (systemRole.equals(m.getRole())) { sys = m; break; }
		}
		if (sys != null) {
			String c = sys.getContent();
			sys.setContent((c == null || c.isBlank() ? "" : c + System.lineSeparator() + System.lineSeparator()) + block);
		}
		else {
			OpenAIMessage nm = new OpenAIMessage();
			nm.setRole(systemRole);
			nm.setContent(block);
			msgs.add(0, nm);
		}
		wireReq.setMessages(msgs);
		return refs.size();
	}

	/// The characters in the text that the user can actually read — what a memory records as referencedPersons.
	public static List<BaseRecord> readableRefs(BaseRecord user, String text) {
		List<BaseRecord> out = new ArrayList<>();
		Map<String, String> refs = find(text);
		if (refs.isEmpty()) return out;
		for (BaseRecord p : resolveAll(user, refs).values()) {
			if (p != null) out.add(p);
		}
		return out;
	}

	/// Record referencedPersons on memories just created from a segment. The field is a participation-backed foreign
	/// list, and DBWriter only writes participations on CREATE, so existing memories get one membership per
	/// character as the user through AccessPoint.member (the apparel.wearables pattern, ChatWardrobeTokenUtil).
	/// Returns how many memories got every reference; a failed membership is logged, not thrown.
	public static int tagMemories(BaseRecord user, List<BaseRecord> memories, String segment) {
		if (user == null || memories == null || memories.isEmpty()) return 0;
		List<BaseRecord> persons = readableRefs(user, segment);
		if (persons.isEmpty()) return 0;
		int written = 0;
		for (BaseRecord mem : memories) {
			if (mem == null || !mem.hasField(FieldNames.FIELD_OBJECT_ID)) continue;
			boolean all = true;
			for (BaseRecord p : persons) {
				try {
					/// member() returns false ("No change made") for an existing participation, so check first.
					if (IOSystem.getActiveContext().getMemberUtil().isMember(p, mem, FIELD_REFERENCED_PERSONS)) continue;
					if (!IOSystem.getActiveContext().getAccessPoint().member(user, mem, FIELD_REFERENCED_PERSONS, p, null, true)) {
						all = false;
						logger.warn("referencedPersons " + p.get(FieldNames.FIELD_OBJECT_ID) + " not recorded on memory " + mem.get(FieldNames.FIELD_OBJECT_ID));
					}
				}
				catch (Exception e) {
					all = false;
					logger.warn("referencedPersons membership failed on memory " + mem.get(FieldNames.FIELD_OBJECT_ID) + ": " + e.getMessage());
				}
			}
			if (all) {
				written++;
				/// Mirror the participations on the returned record as light references (id, objectId, name) — the
				/// resolved persons are fully planned and would bloat every serialized memory.
				if (mem.hasField(FIELD_REFERENCED_PERSONS)) {
					List<BaseRecord> lite = new ArrayList<>();
					for (BaseRecord p : persons) lite.add(p.copyRecord(new String[] {FieldNames.FIELD_ID, FieldNames.FIELD_OBJECT_ID, FieldNames.FIELD_NAME}));
					mem.setValue(FIELD_REFERENCED_PERSONS, lite);
				}
			}
		}
		return written;
	}
}
