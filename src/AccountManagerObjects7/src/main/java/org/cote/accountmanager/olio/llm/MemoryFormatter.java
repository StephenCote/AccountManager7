package org.cote.accountmanager.olio.llm;

import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/// Phase 4 (ConversationQualityPlan) memory-context formatter.
///
/// Two formats are supported:
///   - asMcpBlock-style (handled by McpContextBuilder; not in this util)
///   - systemSection: a markdown block grouped by memory type with
///     human-readable headers and a closing "# How to respond" directive,
///     designed to land inside the LLM's system prompt where it can act
///     on the content directly rather than treating it as separate
///     metadata.
///
/// Pure function; no DB / no LLM. Caller converts BaseRecord to MemoryDraft.
public final class MemoryFormatter {

	private MemoryFormatter() { /* no instances */ }

	/// Minimal pure-data shape for a memory ready to be formatted.
	public static final class MemoryDraft {
		public final String memoryType;   // e.g. FACT, RELATIONSHIP, DECISION, INSIGHT, DISCOVERY, EMOTION, OUTCOME, NOTE
		public final String summary;      // fallback display text (used if content is null/empty)
		public final String content;      // preferred display text — the full memory
		public final int importance;      // 1-10
		/// When the memory was recorded (tool.memory createdDate). null renders without a date (2026-12-28).
		public final Date createdDate;

		public MemoryDraft(String memoryType, String summary, String content, int importance) {
			this(memoryType, summary, content, importance, null);
		}

		public MemoryDraft(String memoryType, String summary, String content, int importance, Date createdDate) {
			this.memoryType = memoryType == null ? "NOTE" : memoryType;
			this.summary = summary;
			this.content = content;
			this.importance = importance;
			this.createdDate = createdDate;
		}

		/// "- text", or "- [Dec 25, 2026 (3 days ago)] text" when the memory is dated. "" when there is no text.
		String bullet(ZoneId zone) {
			String text = displayText().trim();
			if (text.isEmpty()) return "";
			String when = ChatClock.whenLabel(createdDate, zone);
			return "- " + (when != null ? "[" + when + "] " : "") + text;
		}

		/// Display text — content if present, else summary, else "".
		/// Content first because stored summaries are a fixed-length cut of the content
		/// (Chat.truncateToSentence: 100 chars for extracted memories, 200 for keyframes,
		/// often ending in "..."), and retrieveRelevantMemories budgets on content length,
		/// so injecting content makes what is sent match what was counted.
		public String displayText() {
			if (content != null && !content.trim().isEmpty()) return content;
			if (summary != null && !summary.trim().isEmpty()) return summary;
			return "";
		}
	}

	/// Heading shown for each memoryType in the system section.
	/// Types not in this map are bucketed under "## Other".
	private static final Map<String, String> TYPE_HEADERS = new LinkedHashMap<>();
	static {
		TYPE_HEADERS.put("FACT",         "## Facts");
		TYPE_HEADERS.put("RELATIONSHIP", "## Relationships");
		TYPE_HEADERS.put("DECISION",     "## Recent decisions");
		TYPE_HEADERS.put("DISCOVERY",    "## Discoveries");
		TYPE_HEADERS.put("INSIGHT",      "## Unresolved");
		TYPE_HEADERS.put("EMOTION",      "## Emotional context");
		TYPE_HEADERS.put("OUTCOME",      "## Recent events");
		TYPE_HEADERS.put("EVENT",        "## Recent events");
		TYPE_HEADERS.put("NOTE",         "## Notes");
	}

	private static final String DEFAULT_HEADER = "## Other";

	/// Closing directive that lands after the grouped memory list. Kept
	/// brief and flavor-neutral; the goal is to nudge the LLM to ACT on
	/// the memories rather than just acknowledging them.
	public static final String DEFAULT_GUIDANCE =
		"# How to respond\n"
		+ "Use what you know when it fits. Build on it — don't restate it. "
		+ "Avoid repeating your previous responses.";

	/// Group `drafts` by memoryType (preserving the type-header order),
	/// render as markdown with section headers, and append the closing
	/// guidance block.
	///
	/// Empty / null input → empty string (callers can then skip emitting
	/// the whole section).
	/// Drafts whose displayText() is empty are silently skipped.
	public static String asSystemSection(List<MemoryDraft> drafts) {
		return asSystemSection(drafts, DEFAULT_GUIDANCE);
	}

	/// Header of the per-turn recall note (memories found by similarity to the latest user message).
	public static final String RECALL_NOTE_HEADER =
		"# Memories relevant to the next message\n"
		+ "Background for your reply. Use what fits; don't restate it.";

	/// Render memories recalled for the latest user message as a short note. Chat places it as a system
	/// message just before that message on the wire only. Full display text (content first), one bullet
	/// per memory, input order kept. Empty / null input, or only blank drafts, gives "".
	public static String asRecallNote(List<MemoryDraft> drafts) {
		return asRecallNote(drafts, ZoneId.systemDefault());
	}

	/// As asRecallNote(drafts), with each dated memory marked with its date and age in `zone`, oldest first, and
	/// a "Today is …" line so the ages have an anchor. Undated memories keep their input order, before the dated
	/// ones, and render exactly as before (so does the whole note when nothing is dated).
	public static String asRecallNote(List<MemoryDraft> drafts, ZoneId zone) {
		if (drafts == null || drafts.isEmpty()) return "";
		StringBuilder items = new StringBuilder();
		for (MemoryDraft d : chronological(drafts)) {
			String b = d.bullet(zone);
			if (b.isEmpty()) continue;
			items.append(b).append('\n');
		}
		if (items.length() == 0) return "";
		return RECALL_NOTE_HEADER + "\n" + todayLine(drafts, zone) + items;
	}

	/// "Memories are listed oldest first …; today is Monday, December 28, 2026.\n" when any draft is dated, else "".
	static String todayLine(List<MemoryDraft> drafts, ZoneId zone) {
		for (MemoryDraft d : drafts) {
			if (d != null && d.createdDate != null) {
				return "Dated memories are listed oldest first; today is " + ChatClock.date(ChatClock.nowIn(zone)) + ".\n";
			}
		}
		return "";
	}

	/// Stable sort: undated drafts first in their input order, then dated drafts oldest first. Nulls dropped.
	static List<MemoryDraft> chronological(List<MemoryDraft> drafts) {
		List<MemoryDraft> out = new ArrayList<>();
		for (MemoryDraft d : drafts) {
			if (d != null) out.add(d);
		}
		out.sort(Comparator.comparing((MemoryDraft d) -> d.createdDate, Comparator.nullsFirst(Comparator.naturalOrder())));
		return out;
	}

	public static String asSystemSection(List<MemoryDraft> drafts, String guidance) {
		return asSystemSection(drafts, guidance, ZoneId.systemDefault());
	}

	/// Relevance decided which memories are here; within each section they are listed oldest first, each dated
	/// memory marked with its date and age in `zone` (2026-12-28). Undated memories render exactly as before.
	public static String asSystemSection(List<MemoryDraft> drafts, String guidance, ZoneId zone) {
		if (drafts == null || drafts.isEmpty()) return "";

		/// Bucket in declared header order; within a bucket, undated in input order, then dated oldest first.
		Map<String, List<String>> buckets = new LinkedHashMap<>();
		for (String header : TYPE_HEADERS.values()) {
			buckets.put(header, new ArrayList<>());
		}
		buckets.put(DEFAULT_HEADER, new ArrayList<>());

		for (MemoryDraft d : chronological(drafts)) {
			String b = d.bullet(zone);
			if (b.isEmpty()) continue;
			String header = TYPE_HEADERS.getOrDefault(d.memoryType, DEFAULT_HEADER);
			buckets.get(header).add(b);
		}

		boolean any = false;
		for (List<String> items : buckets.values()) {
			if (!items.isEmpty()) { any = true; break; }
		}
		if (!any) return "";

		StringBuilder sb = new StringBuilder();
		sb.append("# What you know\n");
		sb.append(todayLine(drafts, zone));
		for (Map.Entry<String, List<String>> e : buckets.entrySet()) {
			List<String> items = e.getValue();
			if (items.isEmpty()) continue;
			sb.append('\n').append(e.getKey()).append('\n');
			for (String item : items) {
				sb.append(item).append('\n');
			}
		}
		if (guidance != null && !guidance.isEmpty()) {
			sb.append('\n').append(guidance).append('\n');
		}
		return sb.toString();
	}
}
