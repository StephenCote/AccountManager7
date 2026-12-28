package org.cote.accountmanager.olio.llm;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.cote.accountmanager.record.BaseRecord;
import org.cote.accountmanager.record.RecordFactory;
import org.cote.accountmanager.schema.FieldNames;
import org.cote.accountmanager.schema.ModelNames;
import org.cote.accountmanager.schema.type.PageIndexNodeEnumType;

/// Reading order for chat citations over a long document (2026-12-28).
///
/// Retrieval picks passages by similarity to the question, so the model used to receive relevant fragments with
/// no idea where they sit in the story and no picture of its overall shape. Two pieces fix that:
///   1. outline(): the document's PageIndex tree (ROOT -> SECTION ...), in reading order, each section with its
///      short summary — the high-level map. Sized to a character budget derived from the context window.
///   2. inReadingOrder(): every retrieved passage labelled with its place ("§2.3 Stage 2: Anger · about 27% of
///      the way through", or "passage 14 of 52 · about 27% …" for a plain embedding chunk) and sorted by that
///      place rather than by relevance.
///
/// Pure: works on the node list PageIndexUtil.getTree returns (safe projection — title, summary, level, ordinal,
/// parentId, offsets) and on vector-store chunks; no DB, no LLM. ChatUtil.getDataCitations does the IO.
public final class DocumentReadingMap {

	private DocumentReadingMap() { /* static */ }

	/// The outline gets ~10% of the context window (3.5 chars/token, as ChatUtil's summary sizing), clamped.
	public static final int OUTLINE_MIN_CHARS = 1500;
	public static final int OUTLINE_MAX_CHARS = 8000;
	/// Per-section summary caps tried in turn until the outline fits; 0 = titles only.
	private static final int[] SUMMARY_CAPS = {280, 160, 80, 0};

	public static int outlineBudget(int numCtx) {
		int ctx = numCtx > 0 ? numCtx : 8192;
		int chars = (int) (ctx * 3.5 * 0.10);
		return Math.max(OUTLINE_MIN_CHARS, Math.min(OUTLINE_MAX_CHARS, chars));
	}

	/* ------------------------------------------------------------------ tree ------------------------------------------------------------------ */

	/// Parent id -> children sorted by ordinal; root list under key 0 (ROOT nodes, or nodes without a known parent).
	static final class Tree {
		final Map<Long, BaseRecord> byId = new HashMap<>();
		final Map<Long, List<BaseRecord>> children = new HashMap<>();
		final List<BaseRecord> roots = new ArrayList<>();
		/// node id -> "2.3" (sections only; roots are unnumbered)
		final Map<Long, String> numbers = new LinkedHashMap<>();
		/// node id -> depth below the root (root 0, first-level section 1, ...)
		final Map<Long, Integer> depth = new HashMap<>();
		long docEnd = 0;
	}

	static Tree build(List<BaseRecord> nodes) {
		Tree t = new Tree();
		if (nodes == null) return t;
		for (BaseRecord n : nodes) {
			Long id = n.get(FieldNames.FIELD_ID);
			if (id != null) t.byId.put(id, n);
			Object end = n.get(FieldNames.FIELD_END_OFFSET);
			if (end instanceof Number) t.docEnd = Math.max(t.docEnd, ((Number) end).longValue());
		}
		for (BaseRecord n : nodes) {
			Long pid = n.get(FieldNames.FIELD_PARENT_ID);
			if (nodeType(n) == PageIndexNodeEnumType.ROOT || pid == null || pid == 0L || !t.byId.containsKey(pid)) {
				t.roots.add(n);
			} else {
				t.children.computeIfAbsent(pid, k -> new ArrayList<>()).add(n);
			}
		}
		Comparator<BaseRecord> byOrdinal = Comparator.comparingInt(DocumentReadingMap::ordinal)
			.thenComparingLong(DocumentReadingMap::startOffset);
		t.roots.sort(byOrdinal);
		for (List<BaseRecord> l : t.children.values()) l.sort(byOrdinal);
		for (BaseRecord r : t.roots) number(t, r, "", 0);
		return t;
	}

	private static void number(Tree t, BaseRecord node, String prefix, int depth) {
		Long id = node.get(FieldNames.FIELD_ID);
		if (id == null) return;
		t.depth.put(id, depth);
		int i = 0;
		for (BaseRecord c : t.children.getOrDefault(id, new ArrayList<>())) {
			if (nodeType(c) == PageIndexNodeEnumType.CHUNK) continue;
			i++;
			String num = prefix.isEmpty() ? String.valueOf(i) : prefix + "." + i;
			t.numbers.put(c.get(FieldNames.FIELD_ID), num);
			number(t, c, num, depth + 1);
		}
		/// Chunks get the depth below their parent (used only for consistency; they are never outlined).
		for (BaseRecord c : t.children.getOrDefault(id, new ArrayList<>())) {
			if (nodeType(c) == PageIndexNodeEnumType.CHUNK) t.depth.put(c.get(FieldNames.FIELD_ID), depth + 1);
		}
	}

	private static PageIndexNodeEnumType nodeType(BaseRecord n) {
		try {
			return n.getEnum(FieldNames.FIELD_NODE_TYPE);
		} catch (Exception e) {
			return null;
		}
	}

	private static int ordinal(BaseRecord n) {
		Object o = n.get(FieldNames.FIELD_ORDINAL);
		return o instanceof Number ? ((Number) o).intValue() : 0;
	}

	private static long startOffset(BaseRecord n) {
		Object o = n.get(FieldNames.FIELD_START_OFFSET);
		return o instanceof Number ? ((Number) o).longValue() : 0L;
	}

	private static String str(BaseRecord n, String field) {
		Object o = n.get(field);
		if (o == null) return "";
		return o.toString().replaceAll("\\s+", " ").trim();
	}

	/* ------------------------------------------------------------------ outline ------------------------------------------------------------------ */

	/// The document's sections in reading order with their summaries, within maxChars: summaries are shortened,
	/// then dropped, then the deepest levels are dropped, until it fits. "" when the tree has no sections.
	public static String outline(String docName, List<BaseRecord> nodes, int maxChars) {
		Tree t = build(nodes);
		if (t.numbers.isEmpty()) return "";
		int maxDepth = 0;
		for (Long id : t.numbers.keySet()) maxDepth = Math.max(maxDepth, t.depth.getOrDefault(id, 1));
		String header = "Reading order of " + (docName == null || docName.isBlank() ? "the document" : "\"" + docName + "\"")
			+ " (its PageIndex outline, start to finish). The passages that follow are excerpts labelled with their"
			+ " section and how far through the text they occur; read them in this order.\n";
		String best = null;
		for (int depthLimit = maxDepth; depthLimit >= 1 && best == null; depthLimit--) {
			for (int cap : SUMMARY_CAPS) {
				String body = render(t, depthLimit, cap);
				if (header.length() + body.length() <= maxChars) {
					best = body;
					break;
				}
			}
		}
		if (best == null) {
			/// Even top-level titles overflow: keep as many whole lines as fit.
			String body = render(t, 1, 0);
			StringBuilder sb = new StringBuilder();
			for (String line : body.split("\n")) {
				if (header.length() + sb.length() + line.length() + 30 > maxChars) {
					sb.append("… (outline truncated)\n");
					break;
				}
				sb.append(line).append('\n');
			}
			best = sb.toString();
		}
		return header + best;
	}

	private static String render(Tree t, int depthLimit, int summaryCap) {
		StringBuilder sb = new StringBuilder();
		for (BaseRecord r : t.roots) renderChildren(t, r, depthLimit, summaryCap, sb);
		return sb.toString();
	}

	private static void renderChildren(Tree t, BaseRecord node, int depthLimit, int summaryCap, StringBuilder sb) {
		Long id = node.get(FieldNames.FIELD_ID);
		for (BaseRecord c : t.children.getOrDefault(id, new ArrayList<>())) {
			if (nodeType(c) == PageIndexNodeEnumType.CHUNK) continue;
			Long cid = c.get(FieldNames.FIELD_ID);
			int d = t.depth.getOrDefault(cid, 1);
			if (d > depthLimit) continue;
			sb.append("  ".repeat(Math.max(0, d - 1))).append(t.numbers.get(cid)).append(' ');
			String title = str(c, FieldNames.FIELD_TITLE);
			sb.append(title.isEmpty() ? "(untitled)" : title);
			String summary = str(c, FieldNames.FIELD_SUMMARY);
			if (summaryCap > 0 && !summary.isEmpty()) {
				sb.append(" — ").append(cut(summary, summaryCap));
			}
			sb.append('\n');
			renderChildren(t, c, depthLimit, summaryCap, sb);
		}
	}

	static String cut(String s, int max) {
		if (s.length() <= max) return s;
		int sp = s.lastIndexOf(' ', max - 1);
		return s.substring(0, sp > max / 2 ? sp : max - 1).trim() + "…";
	}

	/* ------------------------------------------------------------------ passages ------------------------------------------------------------------ */

	/// A retrieved passage with its place in the document.
	public static final class Placed {
		public final BaseRecord record;
		/// 0..1 through the document; -1 when unknown (sorted last, in input order).
		public final double fraction;
		/// Human-readable position, or null when unknown.
		public final String label;

		Placed(BaseRecord record, double fraction, String label) {
			this.record = record;
			this.fraction = fraction;
			this.label = label;
		}
	}

	/// Label each passage with its place and return them in reading order (unknown positions last, input order
	/// kept). `nodes` is the document's PageIndex tree, or null/empty when it has none — then PageIndex chunk
	/// nodes have no position and embedding chunks are placed by chunk number alone.
	public static List<Placed> inReadingOrder(List<BaseRecord> passages, List<BaseRecord> nodes) {
		Tree t = build(nodes);
		List<Placed> out = new ArrayList<>();
		if (passages == null) return out;
		for (BaseRecord p : passages) {
			out.add(place(p, t));
		}
		/// Stable: equal/unknown keep input (relevance) order.
		out.sort(Comparator.comparingDouble((Placed p) -> p.fraction < 0 ? Double.MAX_VALUE : p.fraction));
		return out;
	}

	static Placed place(BaseRecord p, Tree t) {
		if (ModelNames.MODEL_PAGE_INDEX_NODE.equals(p.getSchema())) {
			long start = startOffset(p);
			double frac = (t.docEnd > 0 ? Math.min(1.0, (double) start / t.docEnd) : -1);
			String path = sectionPath(p, t);
			StringBuilder label = new StringBuilder();
			if (!path.isEmpty()) label.append(path);
			if (frac >= 0) label.append(label.length() > 0 ? " · " : "").append(percent(frac));
			return new Placed(p, frac, label.length() > 0 ? label.toString() : null);
		}
		int[] cc = chunkPosition(p);
		if (cc != null) {
			double frac = cc[1] > 1 ? (double) (cc[0] - 1) / cc[1] : 0.0;
			return new Placed(p, frac, "passage " + cc[0] + " of " + cc[1] + " · " + percent(frac));
		}
		return new Placed(p, -1, null);
	}

	/// "about 27% of the way through" / "near the start" / "near the end".
	static String percent(double frac) {
		int pct = (int) Math.round(frac * 100);
		if (pct <= 2) return "near the start";
		if (pct >= 98) return "near the end";
		return "about " + pct + "% of the way through";
	}

	/// "§2.3 Stage 2: Anger" — the nearest numbered ancestor section, with its parents' titles before it:
	/// "§2 Part Two › §2.3 Stage 2: Anger". "" when the node's parent chain is unknown.
	static String sectionPath(BaseRecord node, Tree t) {
		List<String> parts = new ArrayList<>();
		Long pid = node.get(FieldNames.FIELD_PARENT_ID);
		int guard = 0;
		while (pid != null && pid != 0L && guard++ < 32) {
			BaseRecord parent = t.byId.get(pid);
			if (parent == null) break;
			String num = t.numbers.get(pid);
			if (num != null) {
				String title = str(parent, FieldNames.FIELD_TITLE);
				parts.add(0, "§" + num + (title.isEmpty() ? "" : " " + title));
			}
			pid = parent.get(FieldNames.FIELD_PARENT_ID);
		}
		return String.join(" › ", parts);
	}

	/// [chunk, chunkCount] of an embedding chunk (1-based chunk), from the chunk JSON in `content` or the store's
	/// own fields; null when either is missing.
	static int[] chunkPosition(BaseRecord p) {
		Integer chunk = null;
		Integer count = null;
		try {
			Object c = p.hasField("content") ? p.get("content") : null;
			if (c instanceof String && ((String) c).startsWith("{")) {
				BaseRecord inner = RecordFactory.importRecord(ModelNames.MODEL_VECTOR_CHUNK, (String) c);
				if (inner != null) {
					chunk = asInt(inner.get(FieldNames.FIELD_CHUNK));
					count = asInt(inner.get(FieldNames.FIELD_CHUNK_COUNT));
				}
			}
			if (chunk == null && p.hasField(FieldNames.FIELD_CHUNK)) chunk = asInt(p.get(FieldNames.FIELD_CHUNK));
			if (count == null && p.hasField(FieldNames.FIELD_CHUNK_COUNT)) count = asInt(p.get(FieldNames.FIELD_CHUNK_COUNT));
		} catch (Exception e) {
			return null;
		}
		if (chunk == null || count == null || chunk < 1 || count < 1) return null;
		return new int[] {Math.min(chunk, count), count};
	}

	private static Integer asInt(Object o) {
		return o instanceof Number ? ((Number) o).intValue() : null;
	}
}
