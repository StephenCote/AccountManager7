package org.cote.accountmanager.util;

import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.cote.accountmanager.exceptions.FieldException;
import org.cote.accountmanager.exceptions.ModelNotFoundException;
import org.cote.accountmanager.exceptions.ReaderException;
import org.cote.accountmanager.exceptions.WriterException;
import org.cote.accountmanager.io.IOSystem;
import org.cote.accountmanager.io.Query;
import org.cote.accountmanager.io.QueryUtil;
import org.cote.accountmanager.olio.llm.Chat;
import org.cote.accountmanager.olio.llm.ChatRequest;
import org.cote.accountmanager.olio.llm.ChatLibraryUtil;
import org.cote.accountmanager.olio.llm.ChatUtil;
import org.cote.accountmanager.olio.llm.IChatHandler;
import org.cote.accountmanager.olio.llm.IChatListener;
import org.cote.accountmanager.olio.llm.OpenAIRequest;
import org.cote.accountmanager.olio.llm.OpenAIResponse;
import org.cote.accountmanager.olio.llm.SummarizeProgress;
import org.cote.accountmanager.olio.schema.OlioModelNames;
import org.cote.accountmanager.provider.IProvider;
import org.cote.accountmanager.provider.ProviderUtil;
import org.cote.accountmanager.record.BaseRecord;
import org.cote.accountmanager.record.RecordFactory;
import org.cote.accountmanager.schema.FieldNames;
import org.cote.accountmanager.schema.ModelNames;
import org.cote.accountmanager.schema.ModelSchema;
import org.cote.accountmanager.schema.type.ConnectionUpstreamEnumType;
import org.cote.accountmanager.schema.type.PageIndexNodeEnumType;
import org.cote.accountmanager.tools.EmbeddingUtil;
import org.cote.accountmanager.validator.HierarchyValidator;

import com.fasterxml.jackson.core.json.JsonReadFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * PageIndex build + retrieval utility, the companion to {@link VectorUtil}. Builds a hierarchical
 * table-of-contents tree (ROOT -&gt; SECTION -&gt; CHUNK) over a source document's extracted content and
 * provides an embedding-cosine tree-walk retrieval API.
 *
 * <p>The structural splitter ports the deterministic markdown/header builder from the PageIndex reference
 * (<code>pageindex/page_index_md.py</code>): ATX headers (<code>^#{1,6}\\s+</code>) delimit sections while
 * skipping fenced code blocks; sections nest by header level via a stack; leaf CHUNK text is produced with
 * {@link VectorUtil#chunkBySentence(String, int)}. Non-markdown content falls back to blank-line paragraph
 * grouping then sentence grouping. Interior-node summaries are generated through the connection-configured
 * {@link Chat} / {@code LLMConnectionManager} client (provider-agnostic — OpenAI or local per the resolved
 * connection), with a deterministic truncated-excerpt fallback; the PDF TOC pipeline remains a future
 * pluggable Python seam (see design doc §8).
 *
 * <p>Unlike flat vectors, tree persistence requires generated parent ids before children can be linked, so
 * {@link #createPageIndex(BaseRecord, BaseRecord)} performs the level-order batch persist itself (via
 * <code>getWriter().write(BaseRecord[])</code>) and returns the persisted nodes; {@code AccessPoint.pageIndex}
 * wraps this in the PBAC/audit flow, mirroring {@code vectorize()}.
 */
public class PageIndexUtil {
	public static final Logger logger = LogManager.getLogger(PageIndexUtil.class);

	/// Number of sentences grouped into a single leaf CHUNK (mirrors VectorUtil sentence chunking).
	public static final int DEFAULT_LEAF_CHUNK_SIZE = 5;

	/// Below this character count an interior node stores its aggregated text directly as the summary
	/// (mirrors the reference's summary_token_threshold behavior); above it the Chat client summarizer runs.
	public static final int SUMMARY_CHAR_THRESHOLD = 800;

	/// LLM-TOC group sizing (prose path). When extracted prose has no markdown headers the text is split
	/// into ordered char-length groups (with a small overlap so a section straddling a boundary is still
	/// seen whole by one group) and each group is sent to the Chat client for TOC extraction. Char-based
	/// analogue of the reference's ~20k-token page groups (page_index.py page_list_to_group_text). For v1 a
	/// doc that fits one group is a single call; multi-group processing is option (a) below.
	public static final int PAGEINDEX_TOC_GROUP_CHARS = 16000;
	/// Overlap (chars) carried from the end of one TOC group into the start of the next.
	public static final int PAGEINDEX_TOC_GROUP_OVERLAP = 500;

	private static final Pattern HEADER_PATTERN = Pattern.compile("^(#{1,6})\\s+(.+)$");
	private static final Pattern CODE_FENCE_PATTERN = Pattern.compile("^```");

	private PageIndexUtil() {}

	/// In-memory tree node: the persistable record plus its ordered children and raw local text.
	private static class PINode {
		private BaseRecord record;
		private final List<PINode> children = new ArrayList<>();
		private String text;
		private int level;
		private PageIndexNodeEnumType nodeType;
	}

	private static EmbeddingUtil getEmbedUtil() {
		VectorUtil vu = IOSystem.getActiveContext().getVectorUtil();
		return (vu != null ? vu.getEmbedUtil() : null);
	}

	/* ---------------------------------------------------------------------- build ---------------------------------------------------------------------- */

	/// Serializes createPageIndex per SOURCE record (schema + id), keyed lock registry. Root cause of a
	/// live "duplicate key value violates unique constraint ..._ne_gd_od_2_idx" crash reproduced against
	/// catatone.docx (never from this investigation's own JUnit runs - those talk to the DB directly,
	/// never through Tomcat): two concurrent createPageIndex calls for the SAME source each start their
	/// own AtomicInteger seq at 0 (see buildTree), so BOTH generate identically-named nodes
	/// ("pin-<sourceId>-0", "pin-<sourceId>-1", ...); whichever's batch INSERT lands second collides with
	/// the first's already-committed row on the (name, groupId, organizationId) unique constraint. The
	/// count-check/delete/rebuild sequence has no other serialization point (DBWriter's write/delete
	/// don't take any application-level lock), so two overlapping rebuild requests for the same source
	/// (a double-submitted UI click, a retried REST call, two independent processes targeting the same
	/// document) can race straight through it. A per-source lock makes the second caller wait for the
	/// first to fully finish (see/replace its committed state) rather than interleave with it; distinct
	/// sources still build fully concurrently (the lock is keyed, not global).
	private static final java.util.concurrent.ConcurrentHashMap<String, Object> BUILD_LOCKS = new java.util.concurrent.ConcurrentHashMap<>();

	private static Object buildLockFor(BaseRecord model) {
		String key = model.getSchema() + ":" + (model.hasField(FieldNames.FIELD_ID) ? (Object) model.get(FieldNames.FIELD_ID) : model.get(FieldNames.FIELD_OBJECT_ID));
		return BUILD_LOCKS.computeIfAbsent(key, k -> new Object());
	}

	/// Thrown when a build observes its progress token's cancel flag. A FieldException so existing callers
	/// that catch FieldException still compile and still close their audit; callers that care (the async
	/// job, AccessPoint) catch this subtype first to report "cancelled" rather than "failed".
	public static class PageIndexCancelledException extends FieldException {
		private static final long serialVersionUID = 1L;
		public PageIndexCancelledException(String msg) {
			super(msg);
		}
	}

	/// The progress/cancel token of the build running on this thread, or null for an uncancellable
	/// (synchronous) build. Thread-bound for the same reason LLMConnectionManager binds its cancel scope:
	/// the checkpoints sit several private calls deep (TOC groups, per-node summaries, per-node embeddings)
	/// and the build is single-threaded, so binding once at the entry point beats threading a parameter
	/// through every helper. Always cleared in createPageIndex's finally.
	private static final ThreadLocal<SummarizeProgress> BUILD_PROGRESS = new ThreadLocal<>();

	private static void checkCancelled(String where) throws PageIndexCancelledException {
		SummarizeProgress p = BUILD_PROGRESS.get();
		if(p != null && p.isCancelled()) {
			throw new PageIndexCancelledException("Page index build cancelled during " + where);
		}
	}

	private static void setPhase(String phase, int current, int total) {
		SummarizeProgress p = BUILD_PROGRESS.get();
		if(p != null) {
			p.setPhase(phase);
			p.setCurrent(current);
			p.setTotal(total);
		}
	}

	private static void advance() {
		SummarizeProgress p = BUILD_PROGRESS.get();
		if(p != null) {
			p.incrementCurrent();
		}
	}

	/**
	 * Build and persist a PageIndex tree for the given source model. Replaces any existing index. Returns the
	 * full list of persisted nodes (root first), each carrying its generated id.
	 */
	public static List<BaseRecord> createPageIndex(BaseRecord user, BaseRecord model) throws FieldException {
		return createPageIndex(user, model, null);
	}

	/**
	 * Cancellable build. {@code progress} (nullable) receives phase/current/total and is polled for its cancel
	 * flag before every LLM call and every embedding; an observed cancel throws {@link PageIndexCancelledException}.
	 *
	 * <p><b>The existing index survives a cancel.</b> The whole tree (TOC, summaries, embeddings) is built in
	 * memory first; the old index is deleted only immediately before the new one is persisted, and no cancel is
	 * honoured from that point on, so a stopped rebuild leaves the previous index exactly as it was. (Until
	 * 2026-12-23 the old index was deleted first, so any failure mid-build — and a cancel would have been one —
	 * left the document with no index.) An LLM call already in flight is aborted by the AsyncJobRegistry cancel
	 * scope bound on the worker thread; the stream wait below also polls the flag so it returns promptly.
	 */
	public static List<BaseRecord> createPageIndex(BaseRecord user, BaseRecord model, SummarizeProgress progress) throws FieldException {
		if(model == null) {
			throw new FieldException("Model is null");
		}
		if(!RecordUtil.isIdentityRecord(model)) {
			throw new FieldException("Model is missing identity");
		}

		BUILD_PROGRESS.set(progress);
		/// See buildLockFor's javadoc: serializes concurrent rebuilds of the SAME source so their
		/// count-check/delete/insert sequences can't interleave and collide.
		try {
		synchronized(buildLockFor(model)) {
			setPhase("extract", 0, 0);
			String content = extractContent(model);
			if(content == null || content.length() == 0) {
				throw new FieldException("Content is null or empty");
			}
			checkCancelled("extract");

			/// Resolve a connection-configured chatConfig once (same library "contentAnalysis" config ChatUtil
			/// uses for summarization); the Chat client resolves the connection (OpenAI or local) from it. Resolved
			/// BEFORE the split because the prose (no-markdown) split strategy also drives the Chat client to build
			/// an LLM table of contents; if it can't be resolved that strategy is simply unavailable and the split
			/// degrades to the flat fallback.
			BaseRecord chatConfig = resolveChatConfig(user);

			PINode root = buildTree(model, content, user, chatConfig);
			checkCancelled("structure");

			/// Bottom-up summarization of interior nodes (leaf -> section -> root) via the Chat client.
			setPhase("summarize", 0, countInterior(root));
			summarize(root, user, chatConfig);

			/// Optionally embed each node's title+summary/content for the cosine shortlist.
			EmbeddingUtil eu = getEmbedUtil();
			if(eu != null) {
				setPhase("embed", 0, countNodes(root));
				embed(root, eu);
			}

			/// Last cancel point. Past here the old index is replaced and the new one committed; stopping
			/// between the delete and the persist is exactly the "no index at all" state this ordering avoids.
			checkCancelled("embed");
			setPhase("persist", 0, 0);
			if(countPageIndex(model) > 0) {
				logger.info("Replacing page index for " + model.getSchema());
				if(deletePageIndex(model) == 0) {
					throw new FieldException("Page index already exists and was not deleted.");
				}
			}

			List<BaseRecord> persisted = persist(root);

			/// Optional per-document container/root descriptor (data.pageIndex).
			try {
				writeContainer(model, root.record, persisted.size(), eu);
			}
			catch(Exception e) {
				logger.warn("Failed to write page index container: " + e.getMessage());
			}

			return persisted;
		}
		}
		finally {
			BUILD_PROGRESS.remove();
		}
	}

	private static int countNodes(PINode node) {
		int n = 1;
		for(PINode c : node.children) {
			n += countNodes(c);
		}
		return n;
	}

	private static int countInterior(PINode node) {
		if(node.nodeType == PageIndexNodeEnumType.CHUNK) {
			return 0;
		}
		int n = 1;
		for(PINode c : node.children) {
			n += countInterior(c);
		}
		return n;
	}

	/// Extract the content to index. If the model opts in with a (possibly custom-subclassed) pageIndex
	/// provider, use its describe(); otherwise fall back to the shared DocumentUtil extraction dispatcher.
	private static String extractContent(BaseRecord model) {
		ModelSchema ms = RecordFactory.getSchema(model.getSchema());
		if(ms != null && ms.getPageIndex() != null) {
			IProvider prov = ProviderUtil.getProviderInstance(ms.getPageIndex());
			if(prov != null) {
				return prov.describe(ms, model);
			}
			logger.error("Page index provider could not be instantiated: " + ms.getPageIndex());
		}
		return DocumentUtil.getStringContent(model);
	}

	/**
	 * Structural split strategy. Chooses, in order:
	 * <ol>
	 *   <li><b>Markdown headers present</b> — the deterministic, free/fast ATX-header split (unchanged).</li>
	 *   <li><b>No markdown headers, but standalone plain-text heading lines</b> ({@link #selectPlainHeadings}:
	 *       "Chapter 3", "PART TWO", "IV", "Epilogue", at least three, spread across the document) — the
	 *       document's own headings become sections ({@link #buildHeadingTree}); the LLM TOC only adds
	 *       sub-sections inside each heading span.</li>
	 *   <li><b>No headings of either kind (prose)</b> — the LLM-TOC builder ({@link #buildLlmTocTree}) drives the
	 *       Chat client to produce a hierarchical table of contents and nests real SECTION nodes.</li>
	 *   <li><b>LLM-TOC unavailable / fails</b> (no chatConfig, chat error, unparseable output, no locatable
	 *       markers) — the flat ROOT + sentence-chunked-leaves fallback. A build NEVER hard-fails on LLM issues.</li>
	 * </ol>
	 */
	private static PINode buildTree(BaseRecord model, String content, BaseRecord user, BaseRecord chatConfig) throws FieldException {
		long orgId = (model.hasField(FieldNames.FIELD_ORGANIZATION_ID) ? (long)model.get(FieldNames.FIELD_ORGANIZATION_ID) : 0L);
		long groupId = (model.hasField(FieldNames.FIELD_GROUP_ID) ? (long)model.get(FieldNames.FIELD_GROUP_ID) : 0L);
		long ownerId = (model.hasField(FieldNames.FIELD_OWNER_ID) ? (long)model.get(FieldNames.FIELD_OWNER_ID) : 0L);
		String rootTitle = (model.hasField(FieldNames.FIELD_NAME) && model.get(FieldNames.FIELD_NAME) != null) ? model.get(FieldNames.FIELD_NAME) : model.getSchema();

		/// Per-document sequence guaranteeing a unique node name; data.pageIndexNode inherits the
		/// data.directory "name, groupId, organizationId" unique constraint (constraints are merged up the
		/// inheritance chain), so names must be unique within the source record's group.
		AtomicInteger seq = new AtomicInteger(0);

		PINode root = new PINode();
		root.nodeType = PageIndexNodeEnumType.ROOT;
		root.level = 0;
		root.text = null;
		root.record = newNode(model, orgId, groupId, ownerId, PageIndexNodeEnumType.ROOT, rootTitle, null, 0, content.length(), 0, 0, seq);

		List<int[]> headers = extractHeaders(content); // {charStart, level}
		List<String> headerTitles = extractHeaderTitles(content); // parallel titles

		if(headers.isEmpty()) {
			/// No markdown structure. Strategy 2a: a deterministic plain-text heading pre-pass (docx/pdf
			/// extraction never yields '#'), which turns the document's OWN standalone heading lines
			/// ("Chapter 3", "PART TWO", "IV", "Epilogue") into level-1 sections and asks the LLM only for
			/// sub-sections inside each heading span. Strategy 2b: no usable headings -> the LLM-only TOC.
			/// Strategy 3: if that is unavailable or fails, degrade to the flat ROOT + sentence-chunked
			/// leaves. A build must NEVER hard-fail on LLM issues.
			List<HeadingLine> plain = selectPlainHeadings(content);
			if(!plain.isEmpty()) {
				logger.info("Plain-text heading pre-pass found " + plain.size() + " heading(s) for " + model.getSchema()
					+ "; using them as top-level sections");
				buildHeadingTree(root, model, orgId, groupId, ownerId, content, plain, user, chatConfig, seq);
				return root;
			}
			if(buildLlmTocTree(root, model, orgId, groupId, ownerId, content, user, chatConfig, seq)) {
				return root;
			}
			logger.info("LLM-TOC unavailable/failed for " + model.getSchema() + "; using flat ROOT->CHUNK fallback");
			int[] ord = new int[] {0};
			addLeafChunks(root, model, orgId, groupId, ownerId, content, 0, ord, seq);
			return root;
		}

		/// Markdown: each ATX header is a section whose body (after the header line) runs to the next header.
		List<SectionSpec> specs = new ArrayList<>();
		for(int i = 0; i < headers.size(); i++) {
			int start = headers.get(i)[0];
			int end = (i + 1 < headers.size() ? headers.get(i + 1)[0] : content.length());
			int nl = content.indexOf('\n', start);
			int bodyStart = (nl >= 0 && nl < end ? nl + 1 : end);
			specs.add(new SectionSpec(start, headers.get(i)[1], headerTitles.get(i), bodyStart));
		}
		attachSections(root, model, orgId, groupId, ownerId, content, specs, seq);
		return root;
	}

	/// One section to attach: where it starts, its nesting level, its title, and where its own body text
	/// begins (after a heading line, or == start when the section is located by a prose marker).
	private static final class SectionSpec {
		private final int start;
		private final int level;
		private final String title;
		private final int bodyStart;
		private SectionSpec(int start, int level, String title, int bodyStart) {
			this.start = start;
			this.level = level;
			this.title = title;
			this.bodyStart = bodyStart;
		}
	}

	/// The single section-tree builder shared by the markdown, plain-heading and LLM-TOC paths (ports
	/// build_tree_from_nodes). `specs` must be in ascending start order. Each section ends at the next
	/// spec's start (flat document order) or end-of-text; content before the first spec becomes leaf chunks
	/// on the root; sections nest under the nearest preceding section with a shallower level (level stack);
	/// each section's own body [bodyStart, end) becomes its leaf chunks.
	private static void attachSections(PINode root, BaseRecord model, long orgId, long groupId, long ownerId, String content, List<SectionSpec> specs, AtomicInteger seq) throws FieldException {
		if(specs.isEmpty()) {
			return;
		}
		if(specs.get(0).start > 0) {
			String preamble = content.substring(0, specs.get(0).start);
			if(preamble.trim().length() > 0) {
				int[] ord = new int[] {0};
				addLeafChunks(root, model, orgId, groupId, ownerId, preamble, 0, ord, seq);
			}
		}
		List<PINode> stack = new ArrayList<>();
		stack.add(root);
		for(int i = 0; i < specs.size(); i++) {
			SectionSpec s = specs.get(i);
			int start = s.start;
			int end = (i + 1 < specs.size() ? specs.get(i + 1).start : content.length());
			int level = Math.max(1, s.level);
			int bodyStart = Math.max(start, Math.min(s.bodyStart, end));

			PINode section = new PINode();
			section.nodeType = PageIndexNodeEnumType.SECTION;
			section.level = level;
			section.text = content.substring(start, end);

			/// Pop the stack to the parent whose level is shallower than this section.
			while(stack.size() > 1 && stack.get(stack.size() - 1).level >= level) {
				stack.remove(stack.size() - 1);
			}
			PINode parent = stack.get(stack.size() - 1);
			int ordinal = parent.children.size();
			section.record = newNode(model, orgId, groupId, ownerId, PageIndexNodeEnumType.SECTION, s.title, null, start, end, level, ordinal, seq);
			parent.children.add(section);
			stack.add(section);

			String body = content.substring(bodyStart, end);
			if(body.trim().length() > 0) {
				int[] leafOrd = new int[] {0};
				addLeafChunks(section, model, orgId, groupId, ownerId, body, bodyStart, leafOrd, seq);
			}
		}
	}

	/// Split a block of text into leaf CHUNK nodes (sentence grouping; blank-line paragraph pre-split for
	/// non-markdown robustness) and attach them to the parent, tracking char offsets and ordinal.
	private static void addLeafChunks(PINode parent, BaseRecord model, long orgId, long groupId, long ownerId, String block, int baseOffset, int[] ordinal, AtomicInteger seq) throws FieldException {
		VectorUtil vu = IOSystem.getActiveContext().getVectorUtil();
		List<String> chunks;
		if(vu != null) {
			chunks = vu.chunkBySentence(block, DEFAULT_LEAF_CHUNK_SIZE);
		}
		else {
			chunks = fallbackChunk(block);
		}
		int searchFrom = 0;
		for(String chunk : chunks) {
			if(chunk == null || chunk.trim().length() == 0) {
				continue;
			}
			int rel = block.indexOf(chunk, searchFrom);
			int startOffset;
			int endOffset;
			if(rel >= 0) {
				startOffset = baseOffset + rel;
				endOffset = startOffset + chunk.length();
				searchFrom = rel + chunk.length();
			}
			else {
				startOffset = baseOffset + searchFrom;
				endOffset = startOffset + chunk.length();
			}
			PINode leaf = new PINode();
			leaf.nodeType = PageIndexNodeEnumType.CHUNK;
			leaf.level = parent.level + 1;
			leaf.text = chunk;
			int ord = ordinal[0]++;
			leaf.record = newNode(model, orgId, groupId, ownerId, PageIndexNodeEnumType.CHUNK, null, chunk, startOffset, endOffset, leaf.level, ord, seq);
			parent.children.add(leaf);
		}
	}

	/// Deterministic fallback when the light-service/VectorUtil is unavailable: blank-line paragraphs.
	private static List<String> fallbackChunk(String block) {
		List<String> out = new ArrayList<>();
		for(String p : block.split("\\r?\\n\\s*\\r?\\n")) {
			if(p.trim().length() > 0) {
				out.add(p.trim());
			}
		}
		if(out.isEmpty() && block.trim().length() > 0) {
			out.add(block.trim());
		}
		return out;
	}

	/// Extract {charStart, level} for each ATX header, skipping fenced code blocks (ports extract_nodes_from_markdown).
	private static List<int[]> extractHeaders(String content) {
		List<int[]> headers = new ArrayList<>();
		boolean inCode = false;
		int offset = 0;
		String[] lines = content.split("\n", -1);
		for(String line : lines) {
			String stripped = line.trim();
			if(CODE_FENCE_PATTERN.matcher(stripped).find()) {
				inCode = !inCode;
			}
			else if(!inCode) {
				Matcher m = HEADER_PATTERN.matcher(stripped);
				if(m.matches()) {
					headers.add(new int[] {offset, m.group(1).length()});
				}
			}
			offset += line.length() + 1; // + newline
		}
		return headers;
	}

	private static List<String> extractHeaderTitles(String content) {
		List<String> titles = new ArrayList<>();
		boolean inCode = false;
		String[] lines = content.split("\n", -1);
		for(String line : lines) {
			String stripped = line.trim();
			if(CODE_FENCE_PATTERN.matcher(stripped).find()) {
				inCode = !inCode;
			}
			else if(!inCode) {
				Matcher m = HEADER_PATTERN.matcher(stripped);
				if(m.matches()) {
					titles.add(m.group(2).trim());
				}
			}
		}
		return titles;
	}

	/* --------------------------------------------------------------- LLM table-of-contents (prose split) --------------------------------------------------------------- */

	/// A parsed LLM-TOC entry: an invented section title, a nesting level (1 = top), and a VERBATIM
	/// startMarker copied from the source text used to locate the section's char offset. Public (read-only
	/// accessors) only so TestPageIndexStructure can assert on {@link #parseTocEntries(String)}; the mutable
	/// location state stays private to this class.
	public static final class TocEntry {
		private final String title;
		private final int level;
		private final String startMarker;
		private int startOffset = -1;
		/// The TOC window (char span of the source) this entry was produced from. The marker search for the
		/// entry is confined to [windowStart, windowEnd) so one false far-ahead match cannot strand every
		/// later entry behind a runaway forward cursor.
		private int windowStart = 0;
		private int windowEnd = Integer.MAX_VALUE;
		/// Level offset added to the LLM's level: 0 on the LLM-only path, the enclosing heading's level when
		/// the TOC was produced for one plain-text heading span (so LLM level 1 nests under the heading).
		private int levelBase = 0;
		private TocEntry(String title, int level, String startMarker) {
			this.title = title;
			this.level = level;
			this.startMarker = startMarker;
		}
		public String getTitle() {
			return title;
		}
		public int getLevel() {
			return level;
		}
		public String getStartMarker() {
			return startMarker;
		}
	}

	/// Minimum heading-span body length (chars) worth an LLM sub-section TOC call; shorter spans are simply
	/// chunked under their heading.
	public static final int PAGEINDEX_SUBTOC_MIN_CHARS = 2000;
	/// How far back from a target window boundary to look for a paragraph / sentence / word break.
	public static final int PAGEINDEX_TOC_ALIGN_LOOKBACK = 1500;

	/**
	 * Prose split strategy (no markdown headers and no usable plain-text headings): ask the Chat client for a
	 * hierarchical table of contents, map each entry to a char span via its verbatim startMarker, and nest
	 * SECTION nodes by level via {@link #attachSections}. Returns true on success (real hierarchy attached to
	 * root); false when the LLM path is unavailable or unusable so the caller degrades to the flat fallback.
	 * Never throws on LLM issues.
	 *
	 * <p><b>Offset mapping:</b> each section is located by its startMarker ({@link #locateMarker}), searching
	 * forward from the previous located start but never outside the TOC window the entry came from. Markers
	 * that cannot be located are dropped (never fabricated). endOffset is the next located section's start
	 * (flat order), or end-of-text for the last.
	 *
	 * <p><b>Multi-group:</b> option (a) — windows ({@link #computeTocWindows}) are processed independently and
	 * their entries appended in document order. Windows are aligned to paragraph/sentence breaks, and an entry
	 * located exactly at a (non-first) window's first character is dropped unless that line is a real heading:
	 * it is the LLM labelling the window's opening fragment, not a section start.
	 */
	private static boolean buildLlmTocTree(PINode root, BaseRecord model, long orgId, long groupId, long ownerId, String content, BaseRecord user, BaseRecord chatConfig, AtomicInteger seq) throws FieldException {
		if(user == null || chatConfig == null) {
			return false;
		}
		List<int[]> windows = new ArrayList<>();
		for(int[] w : computeTocWindows(content, 0, content.length())) {
			windows.add(new int[] {w[0], w[1], 0});
		}
		List<TocEntry> entries = generateToc(content, windows, user, chatConfig);
		if(entries == null || entries.isEmpty()) {
			return false;
		}
		List<TocEntry> located = locateEntries(content, entries);
		if(located.isEmpty()) {
			return false;
		}
		List<SectionSpec> specs = new ArrayList<>();
		for(TocEntry e : located) {
			/// No heading line to skip: the marker is prose, so the body starts at the located start.
			specs.add(new SectionSpec(e.startOffset, e.levelBase + Math.max(1, e.level), e.title, e.startOffset));
		}
		attachSections(root, model, orgId, groupId, ownerId, content, specs, seq);
		return true;
	}

	/**
	 * Plain-text heading split: the detected heading lines become sections at their own levels (body after
	 * the heading line), and each heading span long enough to be worth it is sent through the LLM TOC to add
	 * sub-sections, with every marker search confined to that span's windows. LLM failure only means fewer
	 * sub-sections: the heading structure is deterministic and always attached.
	 */
	private static void buildHeadingTree(PINode root, BaseRecord model, long orgId, long groupId, long ownerId, String content, List<HeadingLine> headings, BaseRecord user, BaseRecord chatConfig, AtomicInteger seq) throws FieldException {
		List<SectionSpec> specs = new ArrayList<>();
		List<int[]> windows = new ArrayList<>();
		for(int i = 0; i < headings.size(); i++) {
			HeadingLine h = headings.get(i);
			int spanEnd = (i + 1 < headings.size() ? headings.get(i + 1).start : content.length());
			int bodyStart = Math.min(h.lineEnd, spanEnd);
			specs.add(new SectionSpec(h.start, h.level, h.title, bodyStart));
			if(user != null && chatConfig != null && spanEnd - bodyStart >= PAGEINDEX_SUBTOC_MIN_CHARS) {
				for(int[] w : computeTocWindows(content, bodyStart, spanEnd)) {
					windows.add(new int[] {w[0], w[1], h.level});
				}
			}
		}
		if(!windows.isEmpty()) {
			List<TocEntry> entries = generateToc(content, windows, user, chatConfig);
			List<TocEntry> located = locateEntries(content, entries);
			for(TocEntry e : located) {
				specs.add(new SectionSpec(e.startOffset, e.levelBase + Math.max(1, e.level), e.title, e.startOffset));
			}
			logger.info("Plain-text heading path: " + headings.size() + " heading section(s), " + located.size()
				+ " LLM sub-section(s) located from " + windows.size() + " TOC window(s)");
		}
		/// Stable sort: a sub-entry is always strictly inside its heading's body, so starts never tie with a heading.
		specs.sort(java.util.Comparator.comparingInt(s -> s.start));
		attachSections(root, model, orgId, groupId, ownerId, content, specs, seq);
	}

	/// Locate each entry's startMarker in document order. The forward cursor only moves past accepted
	/// entries, and each search is bounded by the entry's own window so a false far-ahead match is rejected
	/// instead of stranding every later entry. An entry located exactly at the first non-blank character of
	/// a window that does not start the document is the LLM labelling the window's opening fragment; it is
	/// dropped unless the line there is a real heading.
	private static List<TocEntry> locateEntries(String content, List<TocEntry> entries) {
		List<TocEntry> located = new ArrayList<>();
		if(entries == null) {
			return located;
		}
		int searchFrom = 0;
		int dropped = 0;
		int windowStartDrops = 0;
		for(TocEntry e : entries) {
			int from = Math.max(searchFrom, e.windowStart);
			int[] hit = locateMarker(content, e.startMarker, from, e.windowEnd);
			if(hit == null) {
				dropped++;
				logger.warn("Dropping TOC entry; startMarker not located in window [" + e.windowStart + "," + Math.min(e.windowEnd, content.length())
					+ ") from " + from + ": \"" + snippet(e.startMarker) + "\"");
				continue;
			}
			if(content.substring(0, Math.min(e.windowStart, content.length())).trim().length() > 0 && content.substring(e.windowStart, hit[0]).trim().length() == 0 && !isHeadingLineAt(content, hit[0])) {
				windowStartDrops++;
				logger.info("Dropping TOC entry \"" + snippet(e.title) + "\" located at its window's first character (" + hit[0]
					+ "); not a heading, so it labels the window's opening fragment rather than a section start");
				continue;
			}
			e.startOffset = hit[0];
			searchFrom = hit[0] + hit[1];
			located.add(e);
		}
		logger.info("LLM-TOC marker location: entries=" + entries.size() + " located=" + located.size()
			+ " notLocated=" + dropped + " windowStartFragments=" + windowStartDrops);
		return located;
	}

	/// Unbounded overload kept for TestPageIndexMarkerLocation (invoked reflectively).
	private static int[] locateMarker(String content, String marker, int searchFrom) {
		return locateMarker(content, marker, searchFrom, Integer.MAX_VALUE);
	}

	/**
	 * Locate {@code marker} in {@code content} within [searchFrom, searchLimit). Tries an exact substring match
	 * first, then a tolerant regex match ({@link #buildTolerantMarkerPattern}) that treats every quote style as
	 * one class, makes quote characters wrapping the marker optional, treats the dash family as one class and
	 * collapses whitespace runs. docx/PDF extraction and LLM "verbatim" echoing don't reliably agree on any of
	 * these (measured: source <code>"Aye," Ivor said</code>, marker <code>'Aye,' Ivor said</code>; source
	 * <code>She whispered an enticement. "</code>, marker <code>'She whispered an enticement.'</code>). Never
	 * fabricates a location: a paraphrased marker has no tolerant match either and returns null. A match that
	 * would extend past {@code searchLimit} is rejected. Returns {startOffset, matchedLength}; callers advance
	 * their cursor by matchedLength (the tolerant span can differ in length from the marker).
	 */
	public static int[] locateMarker(String content, String marker, int searchFrom, int searchLimit) {
		if(marker == null || marker.length() == 0 || content == null) {
			return null;
		}
		int limit = Math.min(searchLimit, content.length());
		int from = Math.max(0, searchFrom);
		if(from >= limit) {
			return null;
		}
		int idx = content.indexOf(marker, from);
		if(idx >= 0 && idx + marker.length() <= limit) {
			return new int[] {idx, marker.length()};
		}
		Pattern tolerant = buildTolerantMarkerPattern(marker);
		if(tolerant == null) {
			return null;
		}
		try {
			Matcher m = tolerant.matcher(content);
			m.region(from, limit);
			if(m.find()) {
				return new int[] {m.start(), m.end() - m.start()};
			}
		}
		catch(Exception e) {
			logger.warn("Tolerant marker match failed: " + e.getMessage());
		}
		return null;
	}

	/// Every quote-like character, single and double alike: an LLM routinely swaps ' for " (and drops or
	/// adds curly forms), so quote style must never decide whether a marker is found.
	private static final String QUOTE_CHARS = "'\"‘’“”`´«»‹›";
	private static final String QUOTE_CLASS = "['\"‘’“”`´«»‹›]";

	private static boolean isQuoteChar(char c) {
		return QUOTE_CHARS.indexOf(c) >= 0;
	}

	/// Builds a regex that matches `marker` literally except: whitespace runs become `\s+`; every quote
	/// character becomes one unified quote class; quote characters at either end of the marker (after trimming)
	/// become optional, so a marker the LLM wrapped in quotes the source lacks, or stripped quotes the source
	/// has, still matches; the dash family is one class; "…" matches "...". Every other character is literal.
	/// Returns null if nothing literal is left or the pattern fails to compile (never throws into the caller).
	private static Pattern buildTolerantMarkerPattern(String marker) {
		String core = marker.trim();
		while(core.length() > 0 && (isQuoteChar(core.charAt(0)) || Character.isWhitespace(core.charAt(0)))) {
			core = core.substring(1);
		}
		while(core.length() > 0 && (isQuoteChar(core.charAt(core.length() - 1)) || Character.isWhitespace(core.charAt(core.length() - 1)))) {
			core = core.substring(0, core.length() - 1);
		}
		if(core.length() == 0) {
			return null;
		}
		StringBuilder re = new StringBuilder();
		re.append("(?:").append(QUOTE_CLASS).append(")?");
		boolean lastWasSpace = false;
		for(int i = 0; i < core.length(); i++) {
			char c = core.charAt(i);
			if(Character.isWhitespace(c)) {
				if(!lastWasSpace) {
					re.append("\\s+");
					lastWasSpace = true;
				}
				continue;
			}
			lastWasSpace = false;
			if(isQuoteChar(c)) {
				re.append(QUOTE_CLASS);
			}
			else if(c == '-' || c == '‐' || c == '‑' || c == '‒' || c == '–' || c == '—' || c == '―' || c == '−') {
				re.append("[-‐‑‒–—―−]");
			}
			else if(c == '…') {
				re.append("(?:…|\\.\\.\\.)");
			}
			else if(c == '\uFFFD') {
				/// U+FFFD is an encoding loss in the LLM's echo (measured: "Duña" came back as "Du\uFFFDa"); it
				/// stands for exactly one source character (two for a decomposed accent), never for a word.
				re.append("\\S{1,2}?");
			}
			else {
				re.append(Pattern.quote(String.valueOf(c)));
			}
		}
		re.append("(?:").append(QUOTE_CLASS).append(")?");
		try {
			return Pattern.compile(re.toString());
		}
		catch(Exception e) {
			logger.warn("Could not build tolerant marker pattern: " + e.getMessage());
			return null;
		}
	}

	/// Call the Chat client once per TOC window ({start, end, levelBase}) and concatenate the entries in
	/// document order, tagging each with its window so location stays inside it. A window whose output cannot
	/// be used even after salvage ({@link #parseTocEntries}) is retried once; if the retry is unusable too, the
	/// window contributes nothing (logged). A window whose chat call returned no text at all is not retried
	/// (dead connection / timeout; retrying only doubles the wait).
	private static List<TocEntry> generateToc(String content, List<int[]> windows, BaseRecord user, BaseRecord chatConfig) throws PageIndexCancelledException {
		List<TocEntry> all = new ArrayList<>();
		setPhase("toc", 0, windows.size());
		int wi = 0;
		for(int[] w : windows) {
			wi++;
			checkCancelled("table of contents");
			advance();
			String text = content.substring(w[0], w[1]);
			String prompt = TOC_USER_PROMPT + text + TOC_USER_SUFFIX;
			String raw = callChat(user, chatConfig, TOC_SYSTEM_PROMPT, prompt);
			if(raw == null || raw.trim().length() == 0) {
				logger.warn("LLM-TOC: chat returned no text for window " + wi + "/" + windows.size() + " [" + w[0] + "," + w[1] + "); skipping it");
				continue;
			}
			List<TocEntry> entries = parseTocEntries(raw);
			if(entries == null) {
				checkCancelled("table of contents");
				logger.warn("LLM-TOC: window " + wi + "/" + windows.size() + " [" + w[0] + "," + w[1] + ") output unusable; retrying the chat call once");
				String retry = callChat(user, chatConfig, TOC_SYSTEM_PROMPT, prompt);
				entries = (retry != null && retry.trim().length() > 0 ? parseTocEntries(retry) : null);
				if(entries == null) {
					logger.warn("LLM-TOC: window " + wi + "/" + windows.size() + " [" + w[0] + "," + w[1] + ") still unusable after retry; "
						+ "it contributes no sections (its text stays in the enclosing section)");
					continue;
				}
				logger.info("LLM-TOC: window " + wi + "/" + windows.size() + " retry produced " + entries.size() + " entries");
			}
			for(TocEntry e : entries) {
				e.windowStart = w[0];
				e.windowEnd = w[1];
				e.levelBase = (w.length > 2 ? w[2] : 0);
			}
			all.addAll(entries);
		}
		return all;
	}

	/**
	 * Char windows over [spanStart, spanEnd) for LLM-TOC calls: one window when the span fits
	 * {@link #PAGEINDEX_TOC_GROUP_CHARS}, otherwise windows of about that size whose ends are aligned back to a
	 * paragraph break (else sentence end, else word break) within {@link #PAGEINDEX_TOC_ALIGN_LOOKBACK}, and
	 * whose successors start about {@link #PAGEINDEX_TOC_GROUP_OVERLAP} chars before the previous end, also
	 * aligned to a paragraph/sentence/word start, so no window opens mid-word or (normally) mid-sentence.
	 * Every window starts on a non-whitespace character; consecutive windows overlap and strictly advance;
	 * the union covers the span. A remainder shorter than the overlap is folded into the last window.
	 * Returns {start, end} pairs.
	 */
	public static List<int[]> computeTocWindows(String content, int spanStart, int spanEnd) {
		List<int[]> out = new ArrayList<>();
		int s0 = Math.max(0, spanStart);
		int e0 = Math.min(content.length(), spanEnd);
		if(e0 <= s0) {
			return out;
		}
		s0 = skipWhitespace(content, s0, e0);
		if(e0 - s0 <= PAGEINDEX_TOC_GROUP_CHARS) {
			out.add(new int[] {s0, e0});
			return out;
		}
		int pos = s0;
		while(pos < e0) {
			int target = pos + PAGEINDEX_TOC_GROUP_CHARS;
			if(target >= e0) {
				out.add(new int[] {pos, e0});
				break;
			}
			int end = alignBoundary(content, target, pos + PAGEINDEX_TOC_GROUP_CHARS / 2);
			if(e0 - end < PAGEINDEX_TOC_GROUP_OVERLAP) {
				out.add(new int[] {pos, e0});
				break;
			}
			out.add(new int[] {pos, end});
			int next = alignBoundary(content, end - PAGEINDEX_TOC_GROUP_OVERLAP, pos + 1);
			next = skipWhitespace(content, next, end);
			if(next <= pos || next >= end) {
				next = skipWhitespace(content, end, e0);
			}
			pos = next;
		}
		return out;
	}

	private static int skipWhitespace(String content, int from, int limit) {
		int i = from;
		while(i < limit && Character.isWhitespace(content.charAt(i))) {
			i++;
		}
		return i;
	}

	/// Best boundary b in (floor, target] (also no further back than the lookback) such that b starts a new
	/// paragraph (char before is '\n'); failing that, a new sentence (whitespace preceded by . ! ? optionally
	/// followed by a closing quote); failing that, a new word. Returns target when none exists.
	private static int alignBoundary(String content, int target, int floor) {
		int lo = Math.max(Math.max(floor, target - PAGEINDEX_TOC_ALIGN_LOOKBACK), 1);
		if(target >= content.length()) {
			return content.length();
		}
		for(int b = target; b > lo; b--) {
			if(content.charAt(b - 1) == '\n') {
				return b;
			}
		}
		for(int b = target; b > lo; b--) {
			if(Character.isWhitespace(content.charAt(b - 1)) && !Character.isWhitespace(content.charAt(b))) {
				int k = b - 1;
				while(k > 0 && Character.isWhitespace(content.charAt(k))) {
					k--;
				}
				char c = content.charAt(k);
				if(isQuoteChar(c) && k > 0) {
					c = content.charAt(k - 1);
				}
				if(c == '.' || c == '!' || c == '?') {
					return b;
				}
			}
		}
		for(int b = target; b > lo; b--) {
			if(Character.isWhitespace(content.charAt(b - 1)) && !Character.isWhitespace(content.charAt(b))) {
				return b;
			}
		}
		return target;
	}

	/**
	 * Parse the LLM's TOC output into ordered entries. Robust to ```json fences, prose around the JSON, a
	 * wrapping object ({"table_of_contents":[...]}), key variants ("start Marker", "startmarker",
	 * "start_marker") and, when the JSON is still invalid, salvages each {...} object independently
	 * ({@link #salvageTocEntries}) so one mangled entry does not discard the whole window. Returns null when
	 * nothing usable is found (caller retries/falls back). Entries without a usable startMarker are skipped.
	 */
	public static List<TocEntry> parseTocEntries(String raw) {
		String json = stripJsonFences(raw);
		List<TocEntry> entries = null;
		JsonNode node = readJsonLenient(json);
		if(node == null) {
			/// Prose before/after the JSON: retry on the outermost [...] slice.
			int a = json.indexOf('[');
			int b = json.lastIndexOf(']');
			if(a >= 0 && b > a) {
				node = readJsonLenient(json.substring(a, b + 1));
			}
		}
		if(node != null) {
			JsonNode arr = node;
			if(node.isObject()) {
				/// Tolerate a wrapping object: use the first array-valued field (e.g. table_of_contents).
				arr = null;
				java.util.Iterator<JsonNode> it = node.elements();
				while(it.hasNext()) {
					JsonNode v = it.next();
					if(v.isArray()) {
						arr = v;
						break;
					}
				}
			}
			if(arr != null && arr.isArray()) {
				entries = entriesFromArray(arr);
			}
		}
		if(entries == null || entries.isEmpty()) {
			List<TocEntry> salvaged = salvageTocEntries(json);
			if(!salvaged.isEmpty()) {
				logger.info("LLM-TOC: " + (node == null ? "invalid JSON" : "JSON without usable entries") + "; salvaged "
					+ salvaged.size() + " entr" + (salvaged.size() == 1 ? "y" : "ies") + " object-by-object. rawLen=" + (raw != null ? raw.length() : -1));
				return salvaged;
			}
			if(node == null) {
				logger.warn("LLM-TOC: could not parse JSON from chat output and no entry could be salvaged. rawLen=" + (raw != null ? raw.length() : -1)
					+ " rawHead=" + debugHead(raw) + " rawTail=" + debugTail(raw) + " strippedHead=" + debugHead(json));
			}
			else {
				/// A syntactically valid but EMPTY (or all-unusable-marker) result is a real, silent failure mode
				/// distinct from unparseable JSON; log it so "most content ended up in one section" is
				/// diagnosable from logs alone (see the catatone.docx investigation notes).
				logger.warn("LLM-TOC: parsed JSON had zero usable entries (all missing startMarker, not an array, or "
					+ "a genuinely empty array) for this window. rawLen=" + (raw != null ? raw.length() : -1)
					+ " rawHead=" + debugHead(raw));
			}
			return null;
		}
		return entries;
	}

	private static List<TocEntry> entriesFromArray(JsonNode arr) {
		List<TocEntry> entries = new ArrayList<>();
		for(JsonNode e : arr) {
			if(e == null || !e.isObject()) {
				continue;
			}
			String marker = textByLooseKey(e, "startmarker");
			if(marker == null || marker.trim().length() == 0) {
				continue;
			}
			String title = textByLooseKey(e, "title");
			JsonNode lv = nodeByLooseKey(e, "level");
			int level = 1;
			if(lv != null && lv.canConvertToInt()) {
				level = lv.asInt();
			}
			else if(lv != null && lv.isTextual() && lv.asText().trim().matches("\\d{1,2}")) {
				level = Integer.parseInt(lv.asText().trim());
			}
			if(title == null || title.trim().length() == 0) {
				title = "Section";
			}
			entries.add(new TocEntry(title.trim(), Math.max(1, level), marker.trim()));
		}
		return entries;
	}

	/// Field lookup ignoring case and any non-letter characters in the key ("start Marker", "start_marker").
	private static JsonNode nodeByLooseKey(JsonNode obj, String normalizedKey) {
		JsonNode direct = obj.get(normalizedKey);
		if(direct != null) {
			return direct;
		}
		java.util.Iterator<String> names = obj.fieldNames();
		while(names.hasNext()) {
			String n = names.next();
			if(n.replaceAll("[^A-Za-z]", "").equalsIgnoreCase(normalizedKey)) {
				return obj.get(n);
			}
		}
		return null;
	}

	private static String textByLooseKey(JsonNode obj, String normalizedKey) {
		JsonNode v = nodeByLooseKey(obj, normalizedKey);
		return (v != null && !v.isNull() && v.isValueNode() ? v.asText(null) : null);
	}

	/// One flat {...} object (no nested braces) - the innermost objects of whatever the LLM produced.
	private static final Pattern SALVAGE_OBJECT = Pattern.compile("\\{[^{}]*\\}");
	/// A string value under a (possibly mangled) startMarker key. The value ends at the quote that is followed
	/// by ',' or '}', so a value with stray unescaped quotes inside (<code>""Aye," Ivor said"</code>) survives.
	private static final Pattern SALVAGE_MARKER = Pattern.compile("(?is)\"?\\s*start[\\s_-]*marker\\s*\"?\\s*:\\s*\"(.*?)\"\\s*(?=,|\\})");
	private static final Pattern SALVAGE_TITLE = Pattern.compile("(?is)\"?\\s*title\\s*\"?\\s*:\\s*\"(.*?)\"\\s*(?=,|\\})");
	/// "level": 2, "level":"2", and the mangled "level:3" string form.
	private static final Pattern SALVAGE_LEVEL = Pattern.compile("(?i)\\blevel\\b[^0-9{}\\n]{0,4}(\\d{1,2})");

	/**
	 * Entry-level salvage for TOC output that is not valid JSON: extract every flat {...} object independently
	 * and read title / level / startMarker from it with tolerant patterns (key variants "start Marker",
	 * "startmarker", "start_marker"; mangled level forms like <code>"level:3"</code>; stray quotes in values).
	 * Objects without a startMarker (e.g. nested junk objects) are skipped; the valid ones are kept in order.
	 * Never invents a marker: every returned marker is text the LLM actually emitted (offsets are still only
	 * assigned when the marker is found in the source).
	 */
	public static List<TocEntry> salvageTocEntries(String text) {
		List<TocEntry> out = new ArrayList<>();
		if(text == null) {
			return out;
		}
		Matcher om = SALVAGE_OBJECT.matcher(text);
		while(om.find()) {
			String obj = om.group();
			Matcher mm = SALVAGE_MARKER.matcher(obj);
			if(!mm.find()) {
				continue;
			}
			String marker = unescapeJsonish(mm.group(1));
			if(marker.trim().length() == 0) {
				continue;
			}
			String title = null;
			Matcher tm = SALVAGE_TITLE.matcher(obj);
			if(tm.find()) {
				title = unescapeJsonish(tm.group(1));
			}
			int level = 1;
			Matcher lm = SALVAGE_LEVEL.matcher(obj);
			if(lm.find()) {
				level = Math.max(1, Integer.parseInt(lm.group(1)));
			}
			if(title == null || title.trim().length() == 0) {
				title = "Section";
			}
			out.add(new TocEntry(title.trim(), level, marker.trim()));
		}
		return out;
	}

	private static String unescapeJsonish(String s) {
		StringBuilder sb = new StringBuilder();
		for(int i = 0; i < s.length(); i++) {
			char c = s.charAt(i);
			if(c == '\\' && i + 1 < s.length()) {
				char n = s.charAt(++i);
				switch(n) {
					case 'n': case 'r': case 't': sb.append(' '); break;
					case 'u':
						if(i + 4 < s.length()) {
							try {
								sb.append((char)Integer.parseInt(s.substring(i + 1, i + 5), 16));
								i += 4;
								break;
							}
							catch(NumberFormatException nfe) {
								/// not a valid escape; keep it literally
							}
						}
						sb.append('\\').append(n);
						break;
					default: sb.append(n);
				}
			}
			else {
				sb.append(c);
			}
		}
		return sb.toString();
	}

	/* ------------------------------------------------------------- plain-text heading pre-pass ------------------------------------------------------------- */

	/// A detected standalone heading line: its char offset, the offset just past its line break, the
	/// trimmed text, its kind and (after selection) its nesting level.
	public static final class HeadingLine {
		private final int start;
		private final int lineEnd;
		private final String title;
		private final int kind;
		private final String keyword;
		private int level = 1;
		private HeadingLine(int start, int lineEnd, String title, int kind, String keyword) {
			this.start = start;
			this.lineEnd = lineEnd;
			this.title = title;
			this.kind = kind;
			this.keyword = keyword;
		}
		public int getStart() {
			return start;
		}
		public int getLineEnd() {
			return lineEnd;
		}
		public String getTitle() {
			return title;
		}
		public int getKind() {
			return kind;
		}
		public int getLevel() {
			return level;
		}
	}

	public static final int HEADING_KIND_KEYWORD = 1;
	public static final int HEADING_KIND_NUMERAL = 2;
	public static final int HEADING_KIND_CAPS = 3;

	/// Minimum number of headings (of the chosen kind) before the plain-text heading path is used.
	public static final int PAGEINDEX_MIN_PLAIN_HEADINGS = 3;
	/// Headings must be spread across the document: no gap between consecutive boundaries (document start,
	/// each heading, document end) may exceed this fraction of the document length.
	public static final double PAGEINDEX_MAX_HEADING_GAP_FRACTION = 0.6;
	private static final int HEADING_MAX_LINE = 80;
	private static final int HEADING_MAX_TAIL = 60;

	private static final String NUM_WORD = "(?:one|two|three|four|five|six|seven|eight|nine|ten|eleven|twelve|thirteen|fourteen|fifteen|sixteen"
		+ "|seventeen|eighteen|nineteen|twenty|thirty|forty|fifty|sixty|seventy|eighty|ninety|hundred)(?:[-\\s](?:one|two|three|four|five|six|seven|eight|nine))?";
	private static final Pattern HEADING_KEYWORD = Pattern.compile(
		"^(book|part|chapter|act|section|scene|prologue|epilogue|interlude|afterword|foreword|introduction|preface|appendix|conclusion)\\b(.*)$",
		Pattern.CASE_INSENSITIVE);
	private static final Pattern HEADING_LABEL = Pattern.compile(
		"^\\s+(" + NUM_WORD + "|\\d{1,4}[a-z]?|[ivxlcdm]{1,8}|[a-z])(?=$|[\\s\\-–—:.)])", Pattern.CASE_INSENSITIVE);
	private static final Pattern ROMAN = Pattern.compile("^M{0,3}(CM|CD|D?C{0,3})(XC|XL|L?X{0,3})(IX|IV|V?I{0,3})$", Pattern.CASE_INSENSITIVE);
	private static final Pattern HEADING_NUMERAL = Pattern.compile("^(\\d{1,3}|[IVXLCDM]{1,8})[.)]?$");
	private static final String HEADING_SEPARATORS = "-–—:.)";
	/// Keywords that are a complete heading on their own ("Prologue"); the others need a label ("Chapter 3").
	private static final java.util.Set<String> STANDALONE_KEYWORDS = java.util.Set.of(
		"prologue", "epilogue", "interlude", "afterword", "foreword", "introduction", "preface", "appendix", "conclusion");

	/// Classify one trimmed line. blankBefore/blankAfter say whether the neighbouring lines are blank (or the
	/// document edge). Returns 0 when it is not a heading. Guards: bounded length and word count; never a line
	/// opening with a quote (dialogue); keyword headings need a number / roman numeral / number word / single
	/// letter label unless the keyword stands alone (Prologue), and any trailing annotation must follow a
	/// separator or start non-lowercase and must not read as a long sentence; all-caps and bare numeral
	/// headings additionally need a blank neighbouring line and must not end in sentence punctuation.
	private static int classifyHeadingLine(String t, boolean blankBefore, boolean blankAfter) {
		if(t.length() == 0 || t.length() > HEADING_MAX_LINE || isQuoteChar(t.charAt(0))) {
			return 0;
		}
		char last = t.charAt(t.length() - 1);
		if(last == ',' || last == ';') {
			return 0;
		}
		String[] words = t.split("\\s+");
		if(words.length > 12) {
			return 0;
		}
		Matcher km = HEADING_KEYWORD.matcher(t);
		if(km.matches()) {
			String kw = km.group(1).toLowerCase();
			String rest = km.group(2);
			String tail;
			Matcher lm = HEADING_LABEL.matcher(rest);
			if(lm.find()) {
				String label = lm.group(1);
				if(label.length() > 1 && label.matches("(?i)[ivxlcdm]+") && !ROMAN.matcher(label).matches()) {
					return 0;
				}
				String after = rest.substring(lm.end());
				String at = after.trim();
				if(at.length() == 0) {
					return HEADING_KIND_KEYWORD;
				}
				if(HEADING_SEPARATORS.indexOf(at.charAt(0)) >= 0) {
					tail = at.substring(1).trim();
				}
				else if(after.length() > 0 && Character.isWhitespace(after.charAt(0)) && !Character.isLowerCase(at.charAt(0))) {
					tail = at;
				}
				else {
					return 0;
				}
			}
			else {
				if(!STANDALONE_KEYWORDS.contains(kw)) {
					return 0;
				}
				String at = rest.trim();
				if(at.length() == 0) {
					return HEADING_KIND_KEYWORD;
				}
				if(HEADING_SEPARATORS.indexOf(at.charAt(0)) < 0 || rest.length() == 0 || Character.isLetterOrDigit(rest.charAt(0))) {
					return 0;
				}
				tail = at.substring(1).trim();
			}
			if(tail.length() > HEADING_MAX_TAIL) {
				return 0;
			}
			if(tail.endsWith(".") && tail.split("\\s+").length > 5) {
				return 0;
			}
			return HEADING_KIND_KEYWORD;
		}
		if(!(blankBefore || blankAfter)) {
			return 0;
		}
		Matcher nm = HEADING_NUMERAL.matcher(t);
		if(nm.matches()) {
			String g = nm.group(1);
			if(Character.isDigit(g.charAt(0)) || ROMAN.matcher(g).matches()) {
				return HEADING_KIND_NUMERAL;
			}
			return 0;
		}
		if(t.length() > HEADING_MAX_TAIL || words.length > 8 || ".,;:!?".indexOf(last) >= 0) {
			return 0;
		}
		int letters = 0;
		int nonSpace = 0;
		for(int i = 0; i < t.length(); i++) {
			char c = t.charAt(i);
			if(Character.isLowerCase(c)) {
				return 0;
			}
			if(!Character.isWhitespace(c)) {
				nonSpace++;
			}
			if(Character.isLetter(c)) {
				letters++;
			}
		}
		if(letters >= 3 && letters >= 0.6 * nonSpace) {
			return HEADING_KIND_CAPS;
		}
		return 0;
	}

	/// Every heading-looking line in the text, in order, unfiltered by kind or count. Lines are split on
	/// '\n' (a trailing '\r' is ignored): docx extraction emits one line per paragraph, with empty
	/// paragraphs as blank lines, so a heading paragraph is a line on its own.
	public static List<HeadingLine> detectPlainHeadingCandidates(String content) {
		List<HeadingLine> out = new ArrayList<>();
		if(content == null || content.length() == 0) {
			return out;
		}
		List<int[]> lines = new ArrayList<>();
		int s = 0;
		int len = content.length();
		while(s <= len) {
			int nl = content.indexOf('\n', s);
			int e = (nl < 0 ? len : nl);
			lines.add(new int[] {s, e});
			if(nl < 0) {
				break;
			}
			s = nl + 1;
		}
		for(int i = 0; i < lines.size(); i++) {
			String raw = content.substring(lines.get(i)[0], lines.get(i)[1]);
			String t = raw.trim();
			if(t.length() == 0) {
				continue;
			}
			boolean blankBefore = (i == 0 || content.substring(lines.get(i - 1)[0], lines.get(i - 1)[1]).trim().length() == 0);
			boolean blankAfter = (i == lines.size() - 1 || content.substring(lines.get(i + 1)[0], lines.get(i + 1)[1]).trim().length() == 0);
			int kind = classifyHeadingLine(t, blankBefore, blankAfter);
			if(kind == 0) {
				continue;
			}
			int lead = 0;
			while(lead < raw.length() && Character.isWhitespace(raw.charAt(lead))) {
				lead++;
			}
			int lineEnd = (lines.get(i)[1] < len ? lines.get(i)[1] + 1 : len);
			String keyword = null;
			if(kind == HEADING_KIND_KEYWORD) {
				Matcher km = HEADING_KEYWORD.matcher(t);
				if(km.matches()) {
					keyword = km.group(1).toLowerCase();
				}
			}
			out.add(new HeadingLine(lines.get(i)[0] + lead, lineEnd, t, kind, keyword));
		}
		return out;
	}

	/// True when `offset` is the first non-blank character of a line that classifies as a heading.
	public static boolean isHeadingLineAt(String content, int offset) {
		if(content == null || offset < 0 || offset >= content.length()) {
			return false;
		}
		int ls = content.lastIndexOf('\n', offset - 1) + 1;
		if(content.substring(ls, offset).trim().length() > 0) {
			return false;
		}
		int le = content.indexOf('\n', offset);
		if(le < 0) {
			le = content.length();
		}
		int pe = ls - 1;
		boolean blankBefore = true;
		if(pe >= 0) {
			int ps = content.lastIndexOf('\n', pe - 1) + 1;
			blankBefore = content.substring(ps, pe).trim().length() == 0;
		}
		boolean blankAfter = true;
		if(le < content.length()) {
			int ne = content.indexOf('\n', le + 1);
			blankAfter = content.substring(le + 1, ne < 0 ? content.length() : ne).trim().length() == 0;
		}
		return classifyHeadingLine(content.substring(offset, le).trim(), blankBefore, blankAfter) != 0;
	}

	/// Structural tier of a labelled keyword heading (lower = outer). Front/back-matter keywords return -1.
	private static int keywordTier(String kw) {
		if(kw == null) {
			return -1;
		}
		switch(kw) {
			case "book": return 0;
			case "part": return 1;
			case "chapter": case "act": return 2;
			case "section": case "scene": return 3;
			default: return -1;
		}
	}

	/**
	 * The headings to use as the document's own top-level structure, or an empty list when there are not
	 * enough. Picks one dominant kind — keyword headings first ("Chapter 3"), then bare numerals ("IV", "12"),
	 * then all-caps lines — so an incidental all-caps line in a chaptered book is never promoted; for numeral
	 * or caps documents, keyword headings ("Prologue") are kept alongside. Levels: labelled keywords nest by
	 * tier (Book &gt; Part &gt; Chapter/Act &gt; Section/Scene, counting only tiers present), front/back matter is
	 * level 1, numeral/caps headings sit one below the deepest keyword tier present. A heading with no body
	 * that is immediately followed by a heading at the same or a shallower level (a printed table of contents,
	 * or an empty section) is dropped. Requires at least {@link #PAGEINDEX_MIN_PLAIN_HEADINGS} headings spread
	 * so that no gap exceeds {@link #PAGEINDEX_MAX_HEADING_GAP_FRACTION} of the document.
	 */
	public static List<HeadingLine> selectPlainHeadings(String content) {
		List<HeadingLine> none = new ArrayList<>();
		List<HeadingLine> all = detectPlainHeadingCandidates(content);
		if(all.size() < PAGEINDEX_MIN_PLAIN_HEADINGS) {
			return none;
		}
		int[] kinds = new int[] {HEADING_KIND_KEYWORD, HEADING_KIND_NUMERAL, HEADING_KIND_CAPS};
		for(int kind : kinds) {
			List<HeadingLine> chosen = new ArrayList<>();
			int ofKind = 0;
			for(HeadingLine h : all) {
				if(h.kind == kind) {
					ofKind++;
					chosen.add(h);
				}
				else if(h.kind == HEADING_KIND_KEYWORD) {
					chosen.add(h);
				}
			}
			if(ofKind < PAGEINDEX_MIN_PLAIN_HEADINGS) {
				continue;
			}
			assignHeadingLevels(chosen);
			List<HeadingLine> kept = dropEmptyHeadings(content, chosen, all);
			if(kept.size() >= PAGEINDEX_MIN_PLAIN_HEADINGS && headingsSpread(content, kept)) {
				return kept;
			}
		}
		return none;
	}

	private static void assignHeadingLevels(List<HeadingLine> hs) {
		java.util.TreeSet<Integer> tiers = new java.util.TreeSet<>();
		for(HeadingLine h : hs) {
			int t = (h.kind == HEADING_KIND_KEYWORD ? keywordTier(h.keyword) : -1);
			if(t >= 0) {
				tiers.add(t);
			}
		}
		List<Integer> order = new ArrayList<>(tiers);
		for(HeadingLine h : hs) {
			if(h.kind == HEADING_KIND_KEYWORD) {
				int t = keywordTier(h.keyword);
				h.level = (t >= 0 ? order.indexOf(t) + 1 : 1);
			}
			else {
				h.level = order.size() + 1;
			}
		}
	}

	/// Repeatedly drops headings whose body holds no prose (only blank lines or other heading-looking lines,
	/// as in a printed table of contents) and whose next kept heading is at the same or a shallower level.
	/// Repeats until stable, because dropping a listing line can expose the listing's outer entry ("Part One"
	/// followed only by listed chapters) as empty too.
	private static List<HeadingLine> dropEmptyHeadings(String content, List<HeadingLine> hs, List<HeadingLine> candidates) {
		java.util.Set<Integer> candidateStarts = new java.util.HashSet<>();
		for(HeadingLine c : candidates) {
			candidateStarts.add(c.start);
		}
		List<HeadingLine> kept = new ArrayList<>(hs);
		boolean changed = true;
		while(changed) {
			changed = false;
			List<HeadingLine> next = new ArrayList<>();
			for(int i = 0; i < kept.size(); i++) {
				HeadingLine h = kept.get(i);
				int end = (i + 1 < kept.size() ? kept.get(i + 1).start : content.length());
				boolean empty = !hasProse(content, Math.min(h.lineEnd, end), end, candidateStarts);
				boolean nextSameOrOuter = (i + 1 >= kept.size() || kept.get(i + 1).level <= h.level);
				if(empty && nextSameOrOuter) {
					changed = true;
					continue;
				}
				next.add(h);
			}
			kept = next;
		}
		return kept;
	}

	/// True when [from, to) contains a non-blank line that is not itself a heading candidate.
	private static boolean hasProse(String content, int from, int to, java.util.Set<Integer> candidateStarts) {
		int s = from;
		while(s < to) {
			int nl = content.indexOf('\n', s);
			int e = (nl < 0 || nl > to ? to : nl);
			int lead = s;
			while(lead < e && Character.isWhitespace(content.charAt(lead))) {
				lead++;
			}
			if(lead < e && !candidateStarts.contains(lead)) {
				return true;
			}
			s = e + 1;
		}
		return false;
	}

	private static boolean headingsSpread(String content, List<HeadingLine> hs) {
		int len = content.length();
		if(len == 0) {
			return false;
		}
		int prev = 0;
		int maxGap = 0;
		for(HeadingLine h : hs) {
			maxGap = Math.max(maxGap, h.start - prev);
			prev = h.start;
		}
		maxGap = Math.max(maxGap, len - prev);
		return maxGap <= PAGEINDEX_MAX_HEADING_GAP_FRACTION * len;
	}

	/// Lenient JSON read: try as-is, then retry after stripping trailing commas (ports the extract_json
	/// second-chance cleanup). Returns null if still unparseable.
	private static JsonNode readJsonLenient(String json) {
		ObjectMapper mapper = new ObjectMapper();
		mapper.enable(JsonReadFeature.ALLOW_UNQUOTED_FIELD_NAMES.mappedFeature());
		try {
			return mapper.readTree(json);
		}
		catch(Exception e1) {
			try {
				String cleaned = json.replace(",]", "]").replace(",}", "}");
				return mapper.readTree(cleaned);
			}
			catch(Exception e2) {
				return null;
			}
		}
	}

	/// Strip ```json ... ``` (or plain ``` ... ```) fences the way the reference get_json_content does:
	/// content after the opening fence, up to the last closing fence.
	private static String stripJsonFences(String content) {
		if(content == null) {
			return "";
		}
		String s = content.trim();
		int start = s.indexOf("```json");
		if(start != -1) {
			s = s.substring(start + 7);
		}
		else {
			int genericStart = s.indexOf("```");
			if(genericStart != -1) {
				s = s.substring(genericStart + 3);
			}
		}
		int end = s.lastIndexOf("```");
		if(end != -1) {
			s = s.substring(0, end);
		}
		return s.trim();
	}

	/// Wider head/tail previews (vs snippet()'s 60 chars) for the LLM-TOC parse-failure warning, so a
	/// genuine future failure (bad fences, truncation, unexpected model output) is diagnosable from logs
	/// alone instead of requiring a live re-run with ad hoc logging.
	private static String debugHead(String s) {
		if(s == null) {
			return "(null)";
		}
		return s.substring(0, Math.min(400, s.length())).replaceAll("\\s+", " ");
	}

	private static String debugTail(String s) {
		if(s == null) {
			return "(null)";
		}
		return s.substring(Math.max(0, s.length() - 200)).replaceAll("\\s+", " ");
	}

	private static String snippet(String s) {
		if(s == null) {
			return "";
		}
		return s.length() > 60 ? s.substring(0, 60) + "..." : s;
	}

	private static BaseRecord newNode(BaseRecord model, long orgId, long groupId, long ownerId, PageIndexNodeEnumType nodeType, String title, String content, int startOffset, int endOffset, int level, int ordinal, AtomicInteger seq) throws FieldException {
		try {
			BaseRecord node = RecordFactory.newInstance(ModelNames.MODEL_PAGE_INDEX_NODE);
			node.setValue(FieldNames.FIELD_NODE_TYPE, nodeType.toString());
			if(title != null) {
				node.setValue(FieldNames.FIELD_TITLE, title);
			}
			if(content != null) {
				node.setValue(FieldNames.FIELD_CONTENT, content);
			}
			node.setValue(FieldNames.FIELD_START_OFFSET, startOffset);
			node.setValue(FieldNames.FIELD_END_OFFSET, endOffset);
			node.setValue(FieldNames.FIELD_LEVEL, level);
			node.setValue(FieldNames.FIELD_ORDINAL, ordinal);
			node.setValue(FieldNames.FIELD_SOURCE_REFERENCE, model);
			node.setValue(FieldNames.FIELD_SOURCE_REFERENCE_TYPE, model.getSchema());
			if(orgId > 0L) {
				node.setValue(FieldNames.FIELD_ORGANIZATION_ID, orgId);
			}
			if(groupId > 0L) {
				node.setValue(FieldNames.FIELD_GROUP_ID, groupId);
			}
			if(ownerId > 0L) {
				node.setValue(FieldNames.FIELD_OWNER_ID, ownerId);
			}
			/// Unique per source document (and thus per group): sourceId + node sequence. Titles are kept in
			/// the title field; the name must satisfy the inherited data.directory uniqueness constraint.
			long sourceId = (model.hasField(FieldNames.FIELD_ID) ? (long)model.get(FieldNames.FIELD_ID) : 0L);
			node.setValue(FieldNames.FIELD_NAME, "pin-" + sourceId + "-" + seq.getAndIncrement());
			return node;
		}
		catch(ModelNotFoundException e) {
			throw new FieldException(e.getMessage());
		}
	}

	/// Reference summary prompt (pageindex/utils.py generate_node_summary), portable verbatim.
	private static final String SUMMARY_SYSTEM_PROMPT =
		"You are a document analysis assistant. Generate a concise description of the main points covered in "
		+ "the given partial document. Return only the description, with no other text.";
	private static final String SUMMARY_USER_PROMPT =
		"You are given a part of a document, your task is to generate a description of the partial document "
		+ "about what are main points covered in the partial document." + System.lineSeparator()
		+ System.lineSeparator() + "Partial Document Text:" + System.lineSeparator();
	private static final String SUMMARY_USER_SUFFIX =
		System.lineSeparator() + System.lineSeparator() + "Directly return the description, do not include any other text.";

	/// NEW LLM prompt path (prose TOC extraction). Plain structural instruction only — no policy/bias
	/// content. Mirrors the intent of the reference's no-TOC generate path (page_index.py generate_toc_init)
	/// but asks for strict JSON with a verbatim startMarker so offsets can be located in the extracted text.
	private static final String TOC_SYSTEM_PROMPT =
		"You are a document structure analysis assistant. You extract a hierarchical table of contents from "
		+ "prose text and return it as strict JSON. Return only the JSON, with no other text.";
	private static final String TOC_USER_PROMPT =
		"You are given the text of a document that has no explicit headings. Identify the natural hierarchical "
		+ "section structure of the document and return it as a table of contents." + System.lineSeparator()
		+ System.lineSeparator()
		+ "Return a STRICT JSON array. Each entry must be an object with exactly these keys:" + System.lineSeparator()
		+ "  \"title\": a short descriptive section title you compose (the document has no headings, so you "
		+ "invent a concise title)." + System.lineSeparator()
		+ "  \"level\": an integer nesting depth, where 1 is a top-level section, 2 is a subsection of the "
		+ "preceding level-1 section, and so on." + System.lineSeparator()
		+ "  \"startMarker\": a VERBATIM snippet of 5 to 12 words copied EXACTLY from the document text marking "
		+ "where this section begins. Copy the words exactly as they appear, including punctuation and casing. "
		+ "Do not paraphrase. The snippet MUST be findable by an exact substring search of the document." + System.lineSeparator()
		+ System.lineSeparator()
		+ "If the text does contain a heading line of its own (a short line such as a chapter or part title), use that "
		+ "heading's text as the title and start the section at the heading line." + System.lineSeparator()
		+ "Order the entries in the order the sections appear in the document. Produce a genuine hierarchy with "
		+ "subsections where the content supports it, not a flat list." + System.lineSeparator()
		+ System.lineSeparator() + "Document text:" + System.lineSeparator();
	private static final String TOC_USER_SUFFIX =
		System.lineSeparator() + System.lineSeparator() + "Return only the JSON array, do not include any other text.";

	/// Resolve a connection-configured chatConfig the same way ChatUtil does for summarization: the shared
	/// library "contentAnalysis" chat config. The Chat client resolves the actual connection (OpenAI or
	/// local) from it, so summarization is provider-agnostic. Returns null if it can't be resolved.
	/// LLM admission for a page index build (transport calls it after the caller is authorized, before submit /
	/// the sync build): tier 1 always; tier 2 against the contentAnalysis chatConfig this build will resolve,
	/// when one resolves. Read-only.
	public static void requireBuildLlmAdmission(BaseRecord user) {
		ChatUtil.requireLlmEnabledIfConfigured(user, resolveChatConfig(user));
	}

	private static BaseRecord resolveChatConfig(BaseRecord user) {
		if(user == null) {
			return null;
		}
		try {
			return ChatUtil.getLibraryConfig(user, OlioModelNames.MODEL_CHAT_CONFIG, "contentAnalysis");
		}
		catch(Exception e) {
			logger.warn("Could not resolve summarization chatConfig: " + e.getMessage());
			return null;
		}
	}

	/// Bottom-up: leaves keep their content; interior nodes (SECTION/ROOT) get a Chat-generated summary,
	/// degrading to a deterministic truncated leading excerpt if the Chat call errors or returns empty.
	private static String summarize(PINode node, BaseRecord user, BaseRecord chatConfig) throws PageIndexCancelledException {
		if(node.nodeType == PageIndexNodeEnumType.CHUNK) {
			return node.text != null ? node.text : "";
		}
		StringBuilder agg = new StringBuilder();
		String title = node.record.get(FieldNames.FIELD_TITLE);
		if(title != null) {
			agg.append(title).append(System.lineSeparator());
		}
		for(PINode child : node.children) {
			String childSummary = summarize(child, user, chatConfig);
			if(childSummary != null && childSummary.trim().length() > 0) {
				agg.append(childSummary).append(System.lineSeparator());
			}
		}
		String aggregated = agg.toString().trim();
		String summary = aggregated;
		checkCancelled("summarize");
		advance();
		if(aggregated.length() >= SUMMARY_CHAR_THRESHOLD) {
			/// Summarize via the connection-configured Chat / LLMConnectionManager client (NOT the local-only
			/// EmbeddingUtil.getSummary()); fall back to a truncated leading excerpt so a summary is never null.
			String svc = summarizeViaChat(user, chatConfig, aggregated);
			if(svc != null && svc.trim().length() > 0) {
				summary = svc.trim();
			}
			else {
				summary = aggregated.substring(0, SUMMARY_CHAR_THRESHOLD);
			}
		}
		node.record.setValue(FieldNames.FIELD_SUMMARY, summary);
		return summary;
	}

	/// Summary via the Chat client's STREAMING path, mirroring how ChatUtil.summarizeChunk invokes the
	/// connection-configured Chat (setLlmSystemPrompt -> newRequest -> newMessage -> chat) but consuming
	/// the SSE stream instead of buffer mode. Buffer/non-streaming mode returns empty content against
	/// Azure gpt-5.4 (the SSE reader treats the first empty delta as completion), so summaries silently
	/// fell back to deterministic excerpts. In streaming mode Chat.chat() returns null and forwards chunks
	/// to the listener; SummaryStreamListener accumulates them and yields the completed text synchronously
	/// via a latch. Returns null on any error or empty response so the caller can fall back to an excerpt.
	private static String summarizeViaChat(BaseRecord user, BaseRecord chatConfig, String content) {
		return callChat(user, chatConfig, SUMMARY_SYSTEM_PROMPT, SUMMARY_USER_PROMPT + content + SUMMARY_USER_SUFFIX);
	}

	/// Shared connection-configured Chat invocation used by BOTH summarization and LLM-TOC extraction.
	/// Mirrors ChatUtil's pattern (setLlmSystemPrompt -> newRequest -> newMessage -> chat), honoring the
	/// config-driven stream flag as the single source of truth (do NOT hardcode stream): in streaming mode
	/// chat() returns null and drives the listener asynchronously (accumulate via latch); in buffer mode it
	/// returns the completed response synchronously. Returns null on any error or empty response so callers
	/// can fall back (excerpt for summaries, flat tree for TOC). Never throws.
	private static String callChat(BaseRecord user, BaseRecord chatConfig, String systemPrompt, String userMessage) {
		if(user == null || chatConfig == null) {
			return null;
		}
		try {
			Chat chat = new Chat(user, chatConfig, null);
			chat.setLlmSystemPrompt(systemPrompt);
			SummaryStreamListener sl = new SummaryStreamListener();
			chat.setListener(sl);
			OpenAIRequest req = chat.newRequest(chat.getModel());
			/// Force reasoning off on hybrid-thinking Ollama models (e.g. qwen3), which otherwise default
			/// to thinking-on and prefix the response with unstructured chain-of-thought prose — breaking
			/// strict-JSON parsing (LLM-TOC) and polluting stored summaries. Explicitly populating "think"
			/// (vs leaving it untouched) is what lets Chat.chatInternal forward false onto the wire instead
			/// of pruning it; non-OLLAMA upstreams have the field pruned entirely.
			///
			/// KI-72 (site 6 of the family): keyed on the UPSTREAM MODEL-SERVER FAMILY via the Chat
			/// instance already in hand. It previously gated on the DEPRECATED chatConfig.serviceType,
			/// which is neither axis and which defaults to OPENAI — so a chatConfig repointed at the
			/// LiteLLM proxy exactly as dockerDevSetup.md §12.4 instructs (set the connection's dialect
			/// and upstream, leave serviceType alone) never fired this at all. On a config whose
			/// chatOptions turned thinking ON, ChatUtil.applyOllamaUpstreamOptions' think:true then rode
			/// the wire for these calls too, which is the exact failure the paragraph above describes.
			/// Measured off a socket capture, not inferred: TestUpstreamWireEmission caseI1/caseI2.
			///
			/// STRICTLY WIDER THAN THE OLD GATE, not a trade. ChatUtil.resolveServiceType falls back to
			/// chatConfig.serviceType, so a config claiming OLLAMA on an absent/unreadable connection
			/// still floors to upstream=OLLAMA (ChatUtil.applyUpstreamFloor) and still lands here. The
			/// two shapes where the old gate fired and this one does not — serviceType=OLLAMA on a
			/// connection whose dialect is OPENAI or OPENAI_COMPAT — are wire-inert either way, because
			/// Chat.chatInternal's keepThink requires getUpstream()==OLLAMA before `think` may ride at
			/// all, so setting it there never reached the wire.
			if(chat.getUpstream() == ConnectionUpstreamEnumType.OLLAMA) {
				req.set("think", false);
			}
			chat.newMessage(req, userMessage, Chat.userRole);
			OpenAIResponse resp = chat.chat(req);
			if(req.isStream()) {
				String streamed = stripThinking(sl.await(chat.getRequestTimeout()));
				if(streamed != null && streamed.trim().length() > 0) {
					return streamed;
				}
				logger.warn("LLM chat call (streaming) produced no usable text (timeout/empty stream) for model "
					+ chat.getModel());
			}
			else {
				if(resp != null && resp.getMessage() != null) {
					String buffered = stripThinking(resp.getMessage().get(FieldNames.FIELD_CONTENT));
					if(buffered != null && buffered.trim().length() > 0) {
						return buffered;
					}
				}
				/// Previously fell through here with NO log at all on a null resp/message or empty content
				/// (e.g. a request timeout that the Chat client swallows without throwing) — a whole
				/// LLM-TOC group (or a summarization call) would silently contribute nothing, with zero
				/// trace in the logs. Log it so that failure mode is diagnosable without re-instrumenting.
				logger.warn("LLM chat call (buffered) produced no usable text (null response/message, or empty "
					+ "content) for model " + chat.getModel());
			}
		}
		catch(Exception e) {
			logger.warn("Chat call failed: " + e.getMessage());
		}
		return null;
	}

	private static final Pattern THINK_PATTERN = Pattern.compile("<think>.*?</think>", Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
	private static final Pattern THOUGHT_PATTERN = Pattern.compile("<thought>.*?</thought>", Pattern.CASE_INSENSITIVE | Pattern.DOTALL);

	/// Reasoning models (e.g. Ollama qwen3) inline their chain-of-thought as literal <think>...</think>
	/// markers in the response content (Chat.chatInternal wraps thinking deltas this way for the UI to
	/// strip on display, per ChatUtil's THINK_PATTERN convention). Callers here consume raw chat text
	/// programmatically (JSON parsing for LLM-TOC, stored text for summaries), so strip it the same way
	/// before use — an un-stripped thinking preamble breaks strict-JSON parsing and pollutes summaries.
	private static String stripThinking(String content) {
		if(content == null) {
			return null;
		}
		String s = THINK_PATTERN.matcher(content).replaceAll("");
		s = THOUGHT_PATTERN.matcher(s).replaceAll("");
		return s.trim();
	}

	/// Minimal IChatListener that accumulates a streamed summary and exposes the completed text
	/// synchronously. Chunks arrive on onupdate(); the final accumulated message arrives on oncomplete().
	/// A CountDownLatch lets summarizeViaChat block until the stream finishes (or errors/times out).
	private static final class SummaryStreamListener implements IChatListener {
		private final StringBuilder sb = new StringBuilder();
		private final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
		private volatile String finalContent = null;
		private volatile String error = null;

		@Override
		public OpenAIRequest sendMessageToServer(BaseRecord user, ChatRequest request) { return null; }
		@Override
		public ChatRequest getMessage(BaseRecord user, ChatRequest messageRequest) { return null; }
		@Override
		public void onupdate(BaseRecord user, OpenAIRequest request, OpenAIResponse response, String message) {
			if(message != null) {
				sb.append(message);
			}
		}
		@Override
		public void oncomplete(BaseRecord user, OpenAIRequest request, OpenAIResponse response) {
			try {
				BaseRecord msg = (response != null ? response.getMessage() : null);
				if(msg != null) {
					String c = msg.get(FieldNames.FIELD_CONTENT);
					if(c != null && c.length() > 0) {
						finalContent = c;
					}
				}
			}
			catch(Exception e) {
				logger.warn("SummaryStreamListener.oncomplete: " + e.getMessage());
			}
			finally {
				latch.countDown();
			}
		}
		@Override
		public void onerror(BaseRecord user, OpenAIRequest request, OpenAIResponse response, String msg) {
			error = msg;
			latch.countDown();
		}
		@Override
		public boolean isStopStream(OpenAIRequest request) { return false; }
		@Override
		public void stopStream(OpenAIRequest request) { /* no-op */ }
		@Override
		public boolean isRequesting(OpenAIRequest request) { return false; }
		@Override
		public void addChatHandler(IChatHandler handler) { /* no-op */ }

		/// Block until the stream completes, errors, or times out; return the completed text
		/// (preferring the final accumulated message, else the chunk buffer), or null.
		String await(int timeoutSeconds) {
			try {
				int wait = timeoutSeconds > 0 ? timeoutSeconds + 5 : 300;
				/// Wait in one-second slices so a cancel is seen within a second even if the aborted stream
				/// never reaches oncomplete/onerror (the abort closes the socket; whether the reader reports it
				/// is the Chat client's business). Runs on the build thread, so BUILD_PROGRESS is the build's.
				SummarizeProgress p = BUILD_PROGRESS.get();
				long deadline = System.currentTimeMillis() + wait * 1000L;
				boolean done = false;
				while(!done) {
					done = latch.await(1, java.util.concurrent.TimeUnit.SECONDS);
					if(!done && p != null && p.isCancelled()) {
						logger.info("Summary stream wait abandoned: build cancelled");
						return null;
					}
					if(!done && System.currentTimeMillis() >= deadline) {
						logger.warn("Summary stream timed out after " + wait + "s");
						return sb.length() > 0 ? sb.toString() : null;
					}
				}
			}
			catch(InterruptedException e) {
				Thread.currentThread().interrupt();
				return null;
			}
			if(error != null) {
				logger.warn("Summary stream error: " + error);
			}
			if(finalContent != null && finalContent.trim().length() > 0) {
				return finalContent;
			}
			return sb.length() > 0 ? sb.toString() : null;
		}
	}

	private static void embed(PINode node, EmbeddingUtil eu) throws PageIndexCancelledException {
		checkCancelled("embed");
		advance();
		StringBuilder sb = new StringBuilder();
		String title = node.record.get(FieldNames.FIELD_TITLE);
		String summary = node.record.get(FieldNames.FIELD_SUMMARY);
		String content = node.record.get(FieldNames.FIELD_CONTENT);
		if(title != null) {
			sb.append(title).append(" ");
		}
		if(summary != null) {
			sb.append(summary);
		}
		else if(content != null) {
			sb.append(content);
		}
		String text = sb.toString().trim();
		if(text.length() > 0) {
			float[] emb = eu.getEmbedding(text);
			if(emb != null && emb.length > 0) {
				node.record.setValue(FieldNames.FIELD_EMBEDDING, emb);
			}
		}
		for(PINode child : node.children) {
			embed(child, eu);
		}
	}

	/// Level-order persist: write a level as a batch (which populates generated ids), then link the next
	/// level's parentId to the freshly generated ids. HierarchyValidator guards against cycles.
	private static List<BaseRecord> persist(PINode root) {
		List<BaseRecord> all = new ArrayList<>();
		List<PINode> level = Collections.singletonList(root);
		try {
			while(!level.isEmpty()) {
				List<BaseRecord> recs = new ArrayList<>();
				for(PINode n : level) {
					if(!HierarchyValidator.checkHierarchy(n.record, FieldNames.FIELD_PARENT_ID)) {
						logger.error("Hierarchy check failed for page index node; skipping");
						continue;
					}
					recs.add(n.record);
				}
				if(!recs.isEmpty()) {
					IOSystem.getActiveContext().getWriter().write(recs.toArray(new BaseRecord[0]));
					all.addAll(recs);
				}
				List<PINode> next = new ArrayList<>();
				for(PINode n : level) {
					long pid = n.record.get(FieldNames.FIELD_ID);
					for(PINode c : n.children) {
						c.record.setValue(FieldNames.FIELD_PARENT_ID, pid);
						next.add(c);
					}
				}
				level = next;
			}
		}
		catch(WriterException e) {
			logger.error(e);
		}
		return all;
	}

	private static void writeContainer(BaseRecord model, BaseRecord rootNode, int nodeCount, EmbeddingUtil eu) throws FieldException, ModelNotFoundException, WriterException {
		BaseRecord container = RecordFactory.newInstance(ModelNames.MODEL_PAGE_INDEX);
		container.setValue(FieldNames.FIELD_SOURCE_REFERENCE, model);
		container.setValue(FieldNames.FIELD_SOURCE_REFERENCE_TYPE, model.getSchema());
		container.setValue(FieldNames.FIELD_ROOT_NODE, rootNode);
		container.setValue(FieldNames.FIELD_NODE_COUNT, nodeCount);
		if(model.hasField(FieldNames.FIELD_ORGANIZATION_ID)) {
			container.setValue(FieldNames.FIELD_ORGANIZATION_ID, model.get(FieldNames.FIELD_ORGANIZATION_ID));
		}
		if(model.hasField(FieldNames.FIELD_GROUP_ID)) {
			container.setValue(FieldNames.FIELD_GROUP_ID, model.get(FieldNames.FIELD_GROUP_ID));
		}
		if(model.hasField(FieldNames.FIELD_OWNER_ID)) {
			container.setValue(FieldNames.FIELD_OWNER_ID, model.get(FieldNames.FIELD_OWNER_ID));
		}
		long sourceId = (model.hasField(FieldNames.FIELD_ID) ? (long)model.get(FieldNames.FIELD_ID) : 0L);
		container.setValue(FieldNames.FIELD_NAME, "pindex-" + sourceId);
		container.setValue(FieldNames.FIELD_GENERATED_DATE, ZonedDateTime.now());
		if(eu != null) {
			container.setValue(FieldNames.FIELD_GENERATION_MODEL, eu.getServiceType().toString());
		}
		IOSystem.getActiveContext().getWriter().write(container);
	}

	/* -------------------------------------------------------------------- dry run -------------------------------------------------------------------- */

	/// Fixed prose sample for dryRun: no markdown headers (so it exercises the LLM-TOC path real documents take),
	/// three clearly separated topics, and longer than SUMMARY_CHAR_THRESHOLD so the summary call is the real one.
	static final String DRY_RUN_SAMPLE =
		"The harbor town of Westmere grew up around a single deep-water pier built in the early years of the "
		+ "trading company. Fishing families settled along the northern shore, and within a generation the town "
		+ "had a chandlery, two inns and a small customs house that recorded every cargo landed at the pier.\n\n"
		+ "Trade changed the town quickly. Grain arrived from the inland farms each autumn and was shipped south, "
		+ "while timber, salt and dyed cloth came back in return. The customs house ledgers show the number of "
		+ "ships calling each year tripling over two decades, and the company added a second pier to keep up.\n\n"
		+ "The great storm of the thirty-first winter ended that growth. It destroyed both piers, flooded the "
		+ "lower streets and sank most of the fishing fleet at anchor. Rebuilding took nearly ten years, and when "
		+ "the new stone breakwater was finally finished the trading company had already moved its business to a "
		+ "larger port further down the coast, leaving Westmere a quiet fishing town once more.";

	/**
	 * Dry run of the page index pipeline for Service Status: resolves the org's shared {@code contentAnalysis}
	 * chatConfig exactly as a build does, then runs ONE table-of-contents call and ONE summary call over
	 * {@link #DRY_RUN_SAMPLE} and ONE embedding call. <b>Persists nothing</b> — no nodes, no container, no
	 * vectors — and touches no document. Never throws; every failure becomes a step with status {@code fail}.
	 *
	 * <p>Shape: {@code {status: ok|warn|fail, chatConfig, model, elapsedMs, steps:[{step, status, ms, detail}]}}.
	 * {@code fail} when the config is missing or the TOC and summary calls both fail (no build could produce
	 * structure or summaries); {@code warn} when only one of them fails or no embedding server is configured
	 * (a build would still complete, degraded). No server URLs are reported.
	 */
	public static java.util.Map<String, Object> dryRun(BaseRecord user) {
		long t0 = System.currentTimeMillis();
		java.util.Map<String, Object> out = new java.util.LinkedHashMap<>();
		List<java.util.Map<String, Object>> steps = new ArrayList<>();
		out.put("steps", steps);

		long s = System.currentTimeMillis();
		BaseRecord chatConfig = resolveChatConfig(user);
		if(chatConfig == null) {
			steps.add(dryStep("chatConfig", "fail", s, "No shared contentAnalysis chat config is readable (" + ChatLibraryUtil.LIBRARY_CHAT_CONFIGS + "/contentAnalysis)"));
			out.put("status", "fail");
			out.put("elapsedMs", System.currentTimeMillis() - t0);
			return out;
		}
		String model = chatConfig.get("model");
		out.put("chatConfig", chatConfig.get(FieldNames.FIELD_NAME));
		out.put("model", model);
		steps.add(dryStep("chatConfig", "ok", s, "contentAnalysis resolved (model " + model + ")"));

		s = System.currentTimeMillis();
		boolean tocOk = false;
		try {
			List<int[]> dryWindows = new ArrayList<>();
			for(int[] w : computeTocWindows(DRY_RUN_SAMPLE, 0, DRY_RUN_SAMPLE.length())) {
				dryWindows.add(new int[] {w[0], w[1], 0});
			}
			List<TocEntry> entries = generateToc(DRY_RUN_SAMPLE, dryWindows, user, chatConfig);
			int located = 0;
			int from = 0;
			if(entries != null) {
				for(TocEntry e : entries) {
					int[] hit = locateMarker(DRY_RUN_SAMPLE, e.startMarker, from);
					if(hit != null) {
						located++;
						from = hit[0] + hit[1];
					}
				}
			}
			int n = (entries == null ? 0 : entries.size());
			tocOk = located > 0;
			steps.add(dryStep("toc", tocOk ? "ok" : "fail", s, n == 0
				? "No table of contents parsed from the model's reply (empty, timed out, or not JSON) — documents without markdown headers fall back to flat chunks"
				: n + " entries parsed, " + located + " located in the text"));
		}
		catch(Exception e) {
			steps.add(dryStep("toc", "fail", s, "TOC call failed: " + e.getMessage()));
		}

		s = System.currentTimeMillis();
		String summary = null;
		try {
			summary = summarizeViaChat(user, chatConfig, DRY_RUN_SAMPLE);
		}
		catch(Exception e) {
			logger.warn("Dry-run summary failed: " + e.getMessage());
		}
		boolean sumOk = summary != null && summary.trim().length() > 0;
		steps.add(dryStep("summarize", sumOk ? "ok" : "fail", s, sumOk
			? summary.trim().length() + " chars"
			: "No summary returned — builds fall back to truncated excerpts"));

		s = System.currentTimeMillis();
		boolean embedOk = false;
		EmbeddingUtil eu = getEmbedUtil();
		if(eu == null) {
			steps.add(dryStep("embedding", "warn", s, "No embedding service configured — nodes are stored without embeddings and retrieval cannot rank them"));
		}
		else {
			try {
				float[] emb = eu.getEmbedding(DRY_RUN_SAMPLE.substring(0, 200));
				embedOk = emb != null && emb.length > 0;
				steps.add(dryStep("embedding", embedOk ? "ok" : "fail", s, embedOk ? "width " + emb.length : "Empty embedding returned"));
			}
			catch(Exception e) {
				steps.add(dryStep("embedding", "fail", s, "Embedding call failed: " + e.getMessage()));
			}
		}

		String status;
		if(!tocOk && !sumOk) {
			status = "fail";
		}
		else if(!tocOk || !sumOk || !embedOk) {
			status = "warn";
		}
		else {
			status = "ok";
		}
		out.put("status", status);
		out.put("elapsedMs", System.currentTimeMillis() - t0);
		return out;
	}

	private static java.util.Map<String, Object> dryStep(String step, String status, long start, String detail) {
		java.util.Map<String, Object> m = new java.util.LinkedHashMap<>();
		m.put("step", step);
		m.put("status", status);
		m.put("ms", System.currentTimeMillis() - start);
		m.put("detail", detail);
		return m;
	}

	/* -------------------------------------------------------------------- retrieve -------------------------------------------------------------------- */

	/**
	 * Reasoning-descent retrieval (embedding-cosine default). Loads the root node(s) for the model, embeds the
	 * query, then descends by scoring child title+summary embeddings (cosine) against the query, collecting up
	 * to <code>limit</code> relevant leaf CHUNK nodes.
	 */
	public static List<BaseRecord> retrieve(BaseRecord model, String query, int limit) {
		List<BaseRecord> results = new ArrayList<>();
		if(model == null || query == null || query.length() == 0) {
			return results;
		}
		EmbeddingUtil eu = getEmbedUtil();
		if(eu == null) {
			logger.error("Embedding utility is not initialized.");
			return results;
		}
		float[] queryEmbedding = eu.getEmbedding(query);
		if(queryEmbedding == null || queryEmbedding.length == 0) {
			logger.error("Query embedding is null or empty");
			return results;
		}

		long orgId = (model.hasField(FieldNames.FIELD_ORGANIZATION_ID) ? (long)model.get(FieldNames.FIELD_ORGANIZATION_ID) : 0L);
		List<BaseRecord> roots = loadRoots(model, orgId);
		for(BaseRecord root : roots) {
			descend(root, orgId, queryEmbedding, eu, limit, results);
		}
		results.sort((a, b) -> Double.compare(scoreOf(b), scoreOf(a)));
		return results.size() > limit ? new ArrayList<>(results.subList(0, limit)) : results;
	}

	private static double scoreOf(BaseRecord node) {
		Object s = node.get(FieldNames.FIELD_SCORE);
		return (s instanceof Double ? (Double)s : 0.0);
	}

	private static List<BaseRecord> loadRoots(BaseRecord model, long orgId) {
		Query q = QueryUtil.createQuery(ModelNames.MODEL_PAGE_INDEX_NODE, FieldNames.FIELD_SOURCE_REFERENCE, model.copyRecord(new String[] {FieldNames.FIELD_ID}));
		q.field(FieldNames.FIELD_SOURCE_REFERENCE_TYPE, model.getSchema());
		q.field(FieldNames.FIELD_ORGANIZATION_ID, orgId);
		q.field(FieldNames.FIELD_NODE_TYPE, PageIndexNodeEnumType.ROOT.toString());
		q.setCache(false);
		requestNodeFields(q);
		return runQuery(q);
	}

	private static List<BaseRecord> loadChildren(long parentId, long orgId) {
		Query q = QueryUtil.createQuery(ModelNames.MODEL_PAGE_INDEX_NODE, FieldNames.FIELD_PARENT_ID, parentId);
		q.field(FieldNames.FIELD_ORGANIZATION_ID, orgId);
		q.setCache(false);
		requestNodeFields(q);
		return runQuery(q);
	}

	/// Safe, non-embedding node fields (Defect #2: the standard Query/ISearch reader cannot project the
	/// pgvector VECTOR type — "Unhandled type: VECTOR" — VectorUtil only ever reads embeddings via raw
	/// pgvector SQL, never through a field projection; nodeEmbedding() re-derives it from title+summary
	/// when absent). Public so Service7's bespoke node-read endpoints can request the identical safe
	/// projection through AccessPoint.find/list — they must NEVER project FIELD_EMBEDDING either.
	public static String[] safeNodeRequestFields() {
		return new String[] {
			FieldNames.FIELD_ID, FieldNames.FIELD_OBJECT_ID, FieldNames.FIELD_PARENT_ID, FieldNames.FIELD_ORGANIZATION_ID,
			FieldNames.FIELD_GROUP_ID, FieldNames.FIELD_NODE_TYPE, FieldNames.FIELD_TITLE, FieldNames.FIELD_SUMMARY,
			FieldNames.FIELD_CONTENT, FieldNames.FIELD_LEVEL, FieldNames.FIELD_ORDINAL,
			FieldNames.FIELD_START_OFFSET, FieldNames.FIELD_END_OFFSET
		};
	}

	private static void requestNodeFields(Query q) {
		q.setRequest(safeNodeRequestFields());
	}

	private static List<BaseRecord> runQuery(Query q) {
		try {
			return new ArrayList<>(Arrays.asList(IOSystem.getActiveContext().getSearch().find(q).getResults()));
		}
		catch(ReaderException e) {
			logger.error(e);
			return new ArrayList<>();
		}
	}

	/// Score children by cosine, descend into the top-k relevant ones, collect leaf CHUNK nodes.
	private static void descend(BaseRecord node, long orgId, float[] queryEmbedding, EmbeddingUtil eu, int limit, List<BaseRecord> collected) {
		PageIndexNodeEnumType nt = node.getEnum(FieldNames.FIELD_NODE_TYPE);
		if(nt == PageIndexNodeEnumType.CHUNK) {
			node.setValue(FieldNames.FIELD_SCORE, cosine(nodeEmbedding(node, eu), queryEmbedding));
			collected.add(node);
			return;
		}
		long id = node.get(FieldNames.FIELD_ID);
		List<BaseRecord> children = loadChildren(id, orgId);
		if(children.isEmpty()) {
			return;
		}
		/// Score each child by cosine of its stored (or re-derived) embedding vs the query.
		for(BaseRecord child : children) {
			child.setValue(FieldNames.FIELD_SCORE, cosine(nodeEmbedding(child, eu), queryEmbedding));
		}
		children.sort((a, b) -> Double.compare(scoreOf(b), scoreOf(a)));
		/// Descend into the top-k relevant children (k bounded by the requested limit).
		int topK = Math.min(children.size(), Math.max(1, limit));
		for(int i = 0; i < topK; i++) {
			descend(children.get(i), orgId, queryEmbedding, eu, limit, collected);
		}
	}

	/// Prefer the persisted embedding; if absent, derive one from the node's title+summary/content.
	private static float[] nodeEmbedding(BaseRecord node, EmbeddingUtil eu) {
		float[] emb = node.get(FieldNames.FIELD_EMBEDDING);
		if(emb != null && emb.length > 0) {
			return emb;
		}
		StringBuilder sb = new StringBuilder();
		String title = node.get(FieldNames.FIELD_TITLE);
		String summary = node.get(FieldNames.FIELD_SUMMARY);
		String content = node.get(FieldNames.FIELD_CONTENT);
		if(title != null) {
			sb.append(title).append(" ");
		}
		if(summary != null) {
			sb.append(summary);
		}
		else if(content != null) {
			sb.append(content);
		}
		String text = sb.toString().trim();
		return (text.length() > 0 ? eu.getEmbedding(text) : new float[0]);
	}

	private static double cosine(float[] a, float[] b) {
		if(a == null || b == null || a.length == 0 || b.length == 0 || a.length != b.length) {
			return 0.0;
		}
		double dot = 0.0;
		double na = 0.0;
		double nb = 0.0;
		for(int i = 0; i < a.length; i++) {
			dot += a[i] * b[i];
			na += a[i] * a[i];
			nb += b[i] * b[i];
		}
		if(na == 0.0 || nb == 0.0) {
			return 0.0;
		}
		return dot / (Math.sqrt(na) * Math.sqrt(nb));
	}

	/**
	 * Returns every node for the given source as a flat, safely-projected list (never the VECTOR
	 * embedding field, via {@link #requestNodeFields(Query)}), ordered by level then ordinal so a
	 * caller can rebuild the ROOT -&gt; SECTION -&gt; CHUNK tree by walking {@code parentId} without a
	 * nested response shape. Callers (e.g. {@code AccessPoint.pageIndexTree}) are responsible for PBAC.
	 */
	public static List<BaseRecord> getTree(BaseRecord model) {
		long orgId = (model.hasField(FieldNames.FIELD_ORGANIZATION_ID) ? (long)model.get(FieldNames.FIELD_ORGANIZATION_ID) : 0L);
		Query q = QueryUtil.createQuery(ModelNames.MODEL_PAGE_INDEX_NODE, FieldNames.FIELD_SOURCE_REFERENCE, model.copyRecord(new String[] {FieldNames.FIELD_ID}));
		q.field(FieldNames.FIELD_SOURCE_REFERENCE_TYPE, model.getSchema());
		q.field(FieldNames.FIELD_ORGANIZATION_ID, orgId);
		q.setCache(false);
		q.setRequestRange(0, 20000);
		requestNodeFields(q);
		List<BaseRecord> nodes = runQuery(q);
		nodes.sort((a, b) -> {
			int la = a.get(FieldNames.FIELD_LEVEL);
			int lb = b.get(FieldNames.FIELD_LEVEL);
			if(la != lb) {
				return Integer.compare(la, lb);
			}
			int oa = a.get(FieldNames.FIELD_ORDINAL);
			int ob = b.get(FieldNames.FIELD_ORDINAL);
			return Integer.compare(oa, ob);
		});
		return nodes;
	}

	/* ------------------------------------------------------------------ count / delete ------------------------------------------------------------------ */

	public static int countPageIndex(BaseRecord model) {
		Query q = QueryUtil.createQuery(ModelNames.MODEL_PAGE_INDEX_NODE, FieldNames.FIELD_SOURCE_REFERENCE, model.copyRecord(new String[] {FieldNames.FIELD_ID}));
		q.field(FieldNames.FIELD_SOURCE_REFERENCE_TYPE, model.getSchema());
		q.field(FieldNames.FIELD_ORGANIZATION_ID, model.get(FieldNames.FIELD_ORGANIZATION_ID));
		q.setCache(false);
		return IOSystem.getActiveContext().getSearch().count(q);
	}

	public static int deletePageIndex(BaseRecord model) {
		int del = 0;
		try {
			Query nodeQ = QueryUtil.createQuery(ModelNames.MODEL_PAGE_INDEX_NODE, FieldNames.FIELD_SOURCE_REFERENCE, model.copyRecord(new String[] {FieldNames.FIELD_ID}));
			nodeQ.field(FieldNames.FIELD_SOURCE_REFERENCE_TYPE, model.getSchema());
			nodeQ.field(FieldNames.FIELD_ORGANIZATION_ID, model.get(FieldNames.FIELD_ORGANIZATION_ID));
			nodeQ.setCache(false);
			del = IOSystem.getActiveContext().getWriter().delete(nodeQ);

			Query contQ = QueryUtil.createQuery(ModelNames.MODEL_PAGE_INDEX, FieldNames.FIELD_SOURCE_REFERENCE, model.copyRecord(new String[] {FieldNames.FIELD_ID}));
			contQ.field(FieldNames.FIELD_SOURCE_REFERENCE_TYPE, model.getSchema());
			contQ.field(FieldNames.FIELD_ORGANIZATION_ID, model.get(FieldNames.FIELD_ORGANIZATION_ID));
			contQ.setCache(false);
			IOSystem.getActiveContext().getWriter().delete(contQ);
		}
		catch(WriterException e) {
			logger.error(e);
		}
		return del;
	}

}
