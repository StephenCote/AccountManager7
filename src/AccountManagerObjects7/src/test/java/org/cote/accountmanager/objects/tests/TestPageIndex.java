package org.cote.accountmanager.objects.tests;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeTrue;

import java.io.File;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.cote.accountmanager.factory.Factory;
import org.cote.accountmanager.io.IOSystem;
import org.cote.accountmanager.io.OrganizationContext;
import org.cote.accountmanager.io.ParameterList;
import org.cote.accountmanager.io.Query;
import org.cote.accountmanager.io.QueryResult;
import org.cote.accountmanager.io.QueryUtil;
import org.cote.accountmanager.olio.llm.Chat;
import org.cote.accountmanager.olio.llm.ChatLibraryUtil;
import org.cote.accountmanager.olio.llm.ChatUtil;
import org.cote.accountmanager.olio.llm.LLMServiceEnumType;
import org.cote.accountmanager.olio.llm.OpenAIRequest;
import org.cote.accountmanager.olio.llm.OpenAIResponse;
import org.cote.accountmanager.olio.schema.OlioModelNames;
import org.cote.accountmanager.objects.tests.olio.OlioTestUtil;
import org.cote.accountmanager.record.BaseRecord;
import org.cote.accountmanager.schema.FieldNames;
import org.cote.accountmanager.schema.ModelNames;
import org.cote.accountmanager.schema.type.PageIndexNodeEnumType;
import org.cote.accountmanager.util.DocumentUtil;
import org.cote.accountmanager.util.PageIndexUtil;
import org.cote.accountmanager.util.ServerConfigUtil;
import org.junit.Test;

/// Real end-to-end integration test for the PageIndex capability (AccountManagerObjects7).
///
/// Exercises the ACTUAL pipeline against the live backend:
///   - live PostgreSQL/pgvector (new additive tables A7_data_pageIndexNode_0 / A7_data_pageIndex_0)
///   - live Ollama chat on the DGX Spark (qwen3:8b, summarization/LLM-TOC) and the local
///     embedding light-service (cosine retrieval)
///
/// Never uses the admin user as the acting user: a non-admin "testUser1" is created (via the admin
/// user, as every other Objects7 test does) and is the actor for pageIndex/retrieve. The admin user is
/// only used for shared-library fixture seeding (as production seeding does).
///
/// Gated behind the PAGEINDEX_LLM env flag so it never fires in the default parallel suite; run
/// single-threaded (it makes live LLM calls). Enable with PAGEINDEX_LLM=1.
public class TestPageIndex extends BaseTest {

	private static final String LIB_CONTENT_ANALYSIS = "contentAnalysis";

	/// Set by ensureOllamaContentAnalysis: whether the LIVE Ollama summarization call actually returned
	/// text. When false, PageIndexUtil summaries come from the deterministic excerpt/aggregate fallback
	/// (NOT the LLM) — we must not claim LLM summarization was exercised.
	private boolean summarizationLive = false;
	private String summarizationFinding = "(not evaluated)";

	private boolean llmEnabled() {
		return System.getenv("PAGEINDEX_LLM") != null;
	}

	/* ------------------------------------------------------------------ STEP 0 ------------------------------------------------------------------ */

	/// Report + verify what ChatUtil.getLibraryConfig(user, MODEL_CHAT_CONFIG, "contentAnalysis")
	/// resolves to, and repoint it at the working Ollama (DGX Spark) chat connection (mirroring
	/// OlioTestUtil.getOllamaOpenAIConfig) so PageIndexUtil's summarization path genuinely hits Ollama.
	/// Then instantiate the exact Chat client PageIndexUtil uses and make one real Ollama call.
	private BaseRecord ensureOllamaContentAnalysis(OrganizationContext octx, BaseRecord testUser) {
		BaseRecord adminUser = octx.getAdminUser();
		String server = testProperties.getProperty("test.llm.ollama.server");
		String model = testProperties.getProperty("test.llm.ollama.model");

		/// --- STEP 0 report: what does contentAnalysis resolve to BEFORE any fixture change? ---
		BaseRecord before = ChatUtil.getLibraryConfig(testUser, OlioModelNames.MODEL_CHAT_CONFIG, LIB_CONTENT_ANALYSIS);
		if(before == null) {
			logger.info("[STEP0] Library 'contentAnalysis' chat config does NOT exist in this test DB (would fall back to excerpt).");
		}
		else {
			Object st = before.getEnum("serviceType");
			BaseRecord conn = before.get("connection");
			String curl = describeConnectionUrl(testUser, conn);
			logger.info("[STEP0] Existing 'contentAnalysis' config: serviceType=" + st + " model=" + before.get("model")
				+ " connectionUrl=" + curl);
		}

		/// --- Ensure shared libraries exist, then repoint contentAnalysis at Ollama (DGX Spark) ---
		ChatLibraryUtil.getCreateChatConfigLibrary(adminUser);
		ChatLibraryUtil.getCreateConnectionLibrary(adminUser);

		/// Ollama connection owned by the test user (so the non-admin actor can read it), mirroring
		/// OlioTestUtil.getOllamaOpenAIConfig / getCreateConnection. No API key/token — Ollama is
		/// unauthenticated on the local network. getCreateConnection is idempotent.
		BaseRecord ollamaConn = OlioTestUtil.getCreateConnection(testUser, "Ollama PageIndex Conn", server, null, 120);
		assertNotNull("Ollama connection could not be created", ollamaConn);

		BaseRecord cfg = ChatUtil.getLibraryConfig(testUser, OlioModelNames.MODEL_CHAT_CONFIG, LIB_CONTENT_ANALYSIS);
		try {
			if(cfg == null) {
				BaseRecord chatLibDir = ChatLibraryUtil.findLibraryDir(adminUser, ChatLibraryUtil.LIBRARY_CHAT_CONFIGS);
				assertNotNull("Chat config library dir is null", chatLibDir);
				ParameterList plist = ParameterList.newParameterList(FieldNames.FIELD_PATH, chatLibDir.get("path"));
				plist.parameter(FieldNames.FIELD_NAME, LIB_CONTENT_ANALYSIS);
				cfg = IOSystem.getActiveContext().getFactory().newInstance(OlioModelNames.MODEL_CHAT_CONFIG, adminUser, null, plist);
				ChatUtil.applyChatConfigTemplate(cfg, LIB_CONTENT_ANALYSIS);
				cfg.set("connection", ollamaConn);
				cfg.set("serviceType", LLMServiceEnumType.OLLAMA);
				cfg.set("model", model);
				cfg = IOSystem.getActiveContext().getAccessPoint().create(adminUser, cfg);
				logger.info("[STEP0] Created 'contentAnalysis' library config pointed at Ollama (DGX Spark).");
			}
			else {
				cfg.set("connection", ollamaConn);
				cfg.set("serviceType", LLMServiceEnumType.OLLAMA);
				cfg.set("model", model);
				cfg = IOSystem.getActiveContext().getAccessPoint().update(adminUser, cfg);
				logger.info("[STEP0] Repointed existing 'contentAnalysis' library config at Ollama (DGX Spark).");
			}
		}
		catch(Exception e) {
			logger.error("[STEP0] Failed to configure contentAnalysis at Ollama", e);
		}

		/// Re-fetch as the test user (the exact resolution PageIndexUtil.resolveChatConfig performs).
		BaseRecord resolved = ChatUtil.getLibraryConfig(testUser, OlioModelNames.MODEL_CHAT_CONFIG, LIB_CONTENT_ANALYSIS);
		assertNotNull("contentAnalysis config did not resolve after setup", resolved);
		logger.info("[STEP0] Resolved 'contentAnalysis' (as testUser): serviceType=" + resolved.getEnum("serviceType")
			+ " model=" + resolved.get("model") + " connectionUrl=" + describeConnectionUrl(testUser, resolved.get("connection")));

		/// --- Independent live proof: use the EXACT Chat client PageIndexUtil uses, hit Ollama once. ---
		String live = liveSummaryCall(testUser, resolved,
			"The station's electricity is produced by a geothermal turbine drawing heat from a deep magma vent.");
		summarizationLive = (live != null && live.trim().length() > 0);
		if(summarizationLive) {
			summarizationFinding = "LLM summarization LIVE against Ollama (DGX Spark) — sample: \"" + live.trim() + "\"";
			logger.info("[STEP0] " + summarizationFinding);
		}
		else {
			summarizationFinding = "LLM summarization NOT exercised: the live Ollama Chat call returned no text (see HTTP "
				+ "status/error above). PageIndexUtil summaries therefore come from the deterministic excerpt/aggregate "
				+ "fallback, NOT the LLM. Do NOT claim LLM summarization was tested.";
			logger.error("[STEP0][FINDING] " + summarizationFinding);
		}

		return resolved;
	}

	private String describeConnectionUrl(BaseRecord user, BaseRecord conn) {
		if(conn == null) {
			return "(no connection FK)";
		}
		try {
			long cid = conn.get(FieldNames.FIELD_ID);
			Query cq = QueryUtil.createQuery(ModelNames.MODEL_CONNECTION, FieldNames.FIELD_ID, cid);
			cq.field(FieldNames.FIELD_ORGANIZATION_ID, (long) user.get(FieldNames.FIELD_ORGANIZATION_ID));
			cq.setRequest(new String[] { FieldNames.FIELD_ID, FieldNames.FIELD_GROUP_ID, "serverUrl", "requestTimeout" });
			BaseRecord full = IOSystem.getActiveContext().getAccessPoint().find(user, cq);
			return (full != null ? String.valueOf(full.get("serverUrl")) : "(connection id=" + cid + " not readable)");
		}
		catch(Exception e) {
			return "(error reading connection: " + e.getMessage() + ")";
		}
	}

	/// Replicates PageIndexUtil.summarizeViaChat exactly (that method is private) so STEP 0 proves the
	/// same client/config path is live. Returns null on any error/empty, matching the util's fallback trigger.
	private String liveSummaryCall(BaseRecord user, BaseRecord chatConfig, String content) {
		if(user == null || chatConfig == null) {
			return null;
		}
		try {
			Chat chat = new Chat(user, chatConfig, null);
			chat.setLlmSystemPrompt("You are a document analysis assistant. Generate a concise description of the main "
				+ "points covered in the given partial document. Return only the description, with no other text.");
			OpenAIRequest req = chat.newRequest(chat.getModel());
			req.setStream(false);
			chat.newMessage(req, "You are given a part of a document, your task is to generate a description of the "
				+ "partial document about what are main points covered.\n\nPartial Document Text:\n" + content
				+ "\n\nDirectly return the description, do not include any other text.", Chat.userRole);
			OpenAIResponse resp = chat.chat(req);
			if(resp != null && resp.getMessage() != null) {
				return resp.getMessage().getContent();
			}
		}
		catch(Exception e) {
			logger.warn("[STEP0] Live summary call failed: " + e.getMessage());
		}
		return null;
	}

	/* --------------------------------------------------------------- structured MD --------------------------------------------------------------- */

	@Test
	public void TestPageIndexMarkdownHierarchy() {
		assumeTrue("PAGEINDEX_LLM not set — skipping live LLM PageIndex test", llmEnabled());
		logger.info("=== TestPageIndexMarkdownHierarchy (structured markdown; real hierarchy + LLM summarization) ===");

		Factory mf = ioContext.getFactory();
		OrganizationContext octx = getTestOrganization("/Development/PageIndex");
		BaseRecord testUser = mf.getCreateUser(octx.getAdminUser(), "testUser1", octx.getOrganizationId());
		assertNotNull("Test user is null", testUser);

		BaseRecord cfg = ensureOllamaContentAnalysis(octx, testUser);
		assertNotNull("contentAnalysis not resolved", cfg);

		String md = buildMarkdownDoc();
		assertTrue("Authored markdown too short to force LLM summarization", md.length() > 3000);
		BaseRecord doc = getCreateData(testUser, "Kestrel-Station-Overview.md", "text/plain", md.getBytes(), "~/PageIndex", octx.getOrganizationId());
		assertNotNull("Source doc is null", doc);

		PageIndexStats stats = buildAndInspect(testUser, doc, "MARKDOWN kestrel-station");

		/// Structural expectations UNIQUE to markdown: a real multi-level tree.
		assertTrue("Expected a ROOT node", stats.roots == 1);
		assertTrue("Expected >=1 SECTION node for structured markdown (got " + stats.sections + ")", stats.sections >= 1);
		assertTrue("Expected >=1 CHUNK leaf (got " + stats.chunks + ")", stats.chunks >= 1);
		assertTrue("Expected tree depth > 1 (root->section->chunk), got maxLevel=" + stats.maxLevel, stats.maxLevel >= 2);

		/// Content-specific retrieval targeting exactly ONE section (Power Systems / geothermal). The answer
		/// to "how is electricity generated" lives only in the Power Systems body ("geothermal turbine ...").
		String q = "How is the station's electricity generated?";
		List<BaseRecord> hits = PageIndexUtil.retrieve(doc, q, 5);
		reportRetrieval(hits, q);
		assertAllChunks(hits, "MARKDOWN");
		assertTrue("[MARKDOWN] retrieve returned no leaves — retrieval regressed (build/persist is correct; see [DIAG])",
			!hits.isEmpty());
		/// Top-ranked leaf must be the Power Systems passage, not merely any leaf.
		assertTopChunkContains(hits, "MARKDOWN", "geothermal", "turbine", "power");
		/// Real cosine ranking: the best-scored leaf outranks the worst-scored returned leaf.
		assertDescendingScores(hits, "MARKDOWN");
	}

	/* ------------------------------------------------------------------ media docs ------------------------------------------------------------------ */

	/// Prose PDF (AIME.pdf): an avant-garde Valentine's Day story about attending "The AI And Me" singles
	/// event where your date is your own AI assistant / phone. No markdown headers → the NEW LLM-TOC path
	/// must synthesize a real section hierarchy. Content-specific retrieval targets the one passage that
	/// restricts enabling the AI assistant's "share nearby" mode.
	@Test
	public void TestPageIndexAimePdf() {
		assumeTrue("PAGEINDEX_LLM not set — skipping live LLM PageIndex test", llmEnabled());
		logger.info("=== TestPageIndex AIME.pdf (prose PDF; LLM-TOC hierarchy + content retrieval) ===");

		BaseRecord testUser = pageIndexTestUser();
		OrganizationContext octx = getTestOrganization("/Development/PageIndex");
		ensureOllamaContentAnalysis(octx, testUser);

		MediaBuild mb = buildMediaDoc(testUser, "./media/AIME.pdf", "AIME");

		/// (2) Real LLM-TOC hierarchy on a prose doc: a genuine tree, not flat.
		assertTrue("[AIME] expected the LLM-TOC path to produce >=1 SECTION node (got " + mb.stats.sections
			+ ") — prose hierarchy did not build", mb.stats.sections > 0);
		assertTrue("[AIME] expected tree depth maxLevel >= 2 (root->section->chunk), got " + mb.stats.maxLevel,
			mb.stats.maxLevel >= 2);

		/// (1) Content-specific retrieval: the answer ("enabling ... share nearby mode is strongly discouraged,
		/// nay, restricted, and will lead to being excused from the event") lives in ONE passage. The query
		/// targets that unique restriction/"excused" concept (avoiding the generic "singles event" phrase that
		/// collides with the event-intro chunk).
		String q = "Are attendees allowed to enable their AI assistant's share nearby mode?";
		List<BaseRecord> hits = retrieveReport(mb.doc, "AIME", q);
		assertTopChunkContains(hits, "AIME", "share nearby", "nearby");
		assertDescendingScores(hits, "AIME");
	}

	/// Prose DOCX (Vore.docx): a dystopian story set in the Lawrencium Arcology; its distinctive concept is
	/// the "cybervore" (a human overruled by cybernetic implants that consumes implants). Its extracted prose
	/// exceeds one LLM-TOC group (PAGEINDEX_TOC_GROUP_CHARS=16000), so this case exercises MULTI-GROUP LLM-TOC
	/// live and asserts the resulting multi-group tree is still one connected ROOT with resolvable parents.
	@Test
	public void TestPageIndexVoreDocx() {
		assumeTrue("PAGEINDEX_LLM not set — skipping live LLM PageIndex test", llmEnabled());
		logger.info("=== TestPageIndex Vore.docx (multi-group prose LLM-TOC + content retrieval) ===");

		BaseRecord testUser = pageIndexTestUser();
		OrganizationContext octx = getTestOrganization("/Development/PageIndex");
		ensureOllamaContentAnalysis(octx, testUser);

		MediaBuild mb = buildMediaDoc(testUser, "./media/Vore.docx", "VORE");

		/// (3) Multi-group LLM-TOC executed live: the extracted text must exceed one TOC group so
		/// splitIntoGroups produced >1 group. This closes the "multi-group not executed live" gap.
		int expectedGroups = expectedTocGroups(mb.extractedLen);
		logger.info("[VORE] extractedLen=" + mb.extractedLen + " PAGEINDEX_TOC_GROUP_CHARS="
			+ PageIndexUtil.PAGEINDEX_TOC_GROUP_CHARS + " overlap=" + PageIndexUtil.PAGEINDEX_TOC_GROUP_OVERLAP
			+ " => computed LLM-TOC groups=" + expectedGroups);
		assertTrue("[VORE] extracted text (" + mb.extractedLen + " chars) must exceed one TOC group ("
			+ PageIndexUtil.PAGEINDEX_TOC_GROUP_CHARS + ") to genuinely exercise multi-group LLM-TOC",
			mb.extractedLen > PageIndexUtil.PAGEINDEX_TOC_GROUP_CHARS);
		assertTrue("[VORE] expected multi-group (>1) TOC processing, computed " + expectedGroups, expectedGroups > 1);

		/// (2) A valid connected tree with real hierarchy (buildAndInspect already asserted single ROOT +
		/// parentId resolution + leaf offsets/content).
		assertTrue("[VORE] expected the LLM-TOC path to produce >=1 SECTION node (got " + mb.stats.sections + ")",
			mb.stats.sections > 0);
		assertTrue("[VORE] expected tree depth maxLevel >= 2, got " + mb.stats.maxLevel, mb.stats.maxLevel >= 2);

		/// (1) Content-specific retrieval: the "cybervore" definition passage.
		String q = "What is a cybervore and what does it consume?";
		List<BaseRecord> hits = retrieveReport(mb.doc, "VORE", q);
		assertTopChunkContains(hits, "VORE", "cybervore");
		assertDescendingScores(hits, "VORE");
	}

	/// Regression test for the "everything collapses into one trailing section, breakdown reflects only
	/// front matter" bug: prose DOCX (catatone.docx) whose extracted text contains un-normalized
	/// typographic characters (a left single quote U+2018 used as a possessive apostrophe - "Duña‘s" -
	/// plus other curly punctuation) that an LLM's "verbatim" startMarker echo will not reproduce
	/// byte-for-byte, causing buildLlmTocTree's exact-match marker location to fail and drop entries en
	/// masse for a whole 16000-char TOC group, leaving that entire span as flat leaf CHUNKs directly on
	/// ROOT (the "preamble" bucket) instead of nested under real SECTION nodes. Root-caused by live
	/// reproduction (see aiDocs/KnownIssues.md investigation notes): DocumentUtil.replaceSmartQuotes was
	/// only normalizing right single/double curly quotes, not left single quotes/en-dashes/em-dashes/
	/// ellipsis, AND buildLlmTocTree's marker search was a strict String.indexOf with no tolerance for
	/// the punctuation/whitespace drift an LLM's "verbatim" echo commonly introduces even when told not
	/// to paraphrase. Fixed on both sides: DocumentUtil.replaceSmartQuotes now normalizes the additional
	/// characters, and PageIndexUtil.locateMarker adds a tolerant regex fallback (widened
	/// quote/dash character classes + collapsed whitespace runs) before a marker is dropped.
	///
	/// Assertion strategy (not a rigid section-count expectation, since an 8B local model's per-group
	/// TOC output is genuinely non-deterministic run to run - proven live during this investigation: the
	/// same group produced a rich ~15-entry hierarchy on one call and an empty/timed-out response on
	/// another): assert that the document's leaf CHUNK content is NOT overwhelmingly concentrated as
	/// flat "preamble" children directly on ROOT (the exact shape of the reported bug - nearly the whole
	/// document past a single successfully-located marker collapsing into one bucket). A healthy build,
	/// LLM-TOC or flat-fallback alike, either nests most content under real SECTION nodes, or - if the
	/// model genuinely produced no usable structure for this run - degrades to the FLAT fallback (zero
	/// SECTION nodes, per buildTree's design), which is a legitimate, already-tested outcome distinct
	/// from the bug (partial, lopsided structure with most content silently orphaned as ROOT preamble).
	@Test
	public void TestPageIndexCatatoneDocxContentDistribution() {
		assumeTrue("PAGEINDEX_LLM not set — skipping live LLM PageIndex test", llmEnabled());
		logger.info("=== TestPageIndexCatatoneDocxContentDistribution (prose DOCX with un-normalized typography) ===");

		BaseRecord testUser = pageIndexTestUser();
		OrganizationContext octx = getTestOrganization("/Development/PageIndex");
		ensureOllamaContentAnalysis(octx, testUser);

		MediaBuild mb = buildMediaDoc(testUser, "./media/catatone.docx", "CATATONE");

		long orgId = mb.doc.get(FieldNames.FIELD_ORGANIZATION_ID);
		Query q = QueryUtil.createQuery(ModelNames.MODEL_PAGE_INDEX_NODE, FieldNames.FIELD_SOURCE_REFERENCE,
			mb.doc.copyRecord(new String[] { FieldNames.FIELD_ID }));
		q.field(FieldNames.FIELD_SOURCE_REFERENCE_TYPE, mb.doc.getSchema());
		q.field(FieldNames.FIELD_ORGANIZATION_ID, orgId);
		q.setRequest(new String[] { FieldNames.FIELD_ID, FieldNames.FIELD_PARENT_ID, FieldNames.FIELD_NODE_TYPE,
			FieldNames.FIELD_START_OFFSET, FieldNames.FIELD_END_OFFSET });
		q.setRequestRange(0, 20000);
		QueryResult qr = null;
		try {
			qr = IOSystem.getActiveContext().getSearch().find(q);
		}
		catch(Exception e) {
			logger.error("[CATATONE] node query failed", e);
		}
		assertNotNull("[CATATONE] node query returned null", qr);
		List<BaseRecord> nodes = new ArrayList<>(java.util.Arrays.asList(qr.getResults()));
		assertTrue("[CATATONE] no nodes persisted", !nodes.isEmpty());

		long rootId = -1L;
		for(BaseRecord n : nodes) {
			if(n.getEnum(FieldNames.FIELD_NODE_TYPE) == PageIndexNodeEnumType.ROOT) {
				rootId = n.get(FieldNames.FIELD_ID);
			}
		}
		assertTrue("[CATATONE] no ROOT node found", rootId >= 0L);

		long totalChunkLen = 0L;
		long rootDirectChunkLen = 0L;
		for(BaseRecord n : nodes) {
			if(n.getEnum(FieldNames.FIELD_NODE_TYPE) != PageIndexNodeEnumType.CHUNK) {
				continue;
			}
			int so = n.get(FieldNames.FIELD_START_OFFSET);
			int eo = n.get(FieldNames.FIELD_END_OFFSET);
			long len = Math.max(0, eo - so);
			totalChunkLen += len;
			long pid = (n.get(FieldNames.FIELD_PARENT_ID) != null ? (long) n.get(FieldNames.FIELD_PARENT_ID) : -1L);
			if(pid == rootId) {
				rootDirectChunkLen += len;
			}
		}
		assertTrue("[CATATONE] total leaf CHUNK content is zero", totalChunkLen > 0);
		double rootDirectPct = 100.0 * rootDirectChunkLen / totalChunkLen;
		logger.info("[CATATONE] sections=" + mb.stats.sections + " totalChunkLen=" + totalChunkLen
			+ " rootDirectChunkLen(preamble bucket)=" + rootDirectChunkLen
			+ " rootDirectPct=" + String.format("%.1f", rootDirectPct) + "%");

		if(mb.stats.sections == 0) {
			/// Legitimate flat fallback for this run (LLM produced no usable structure at all) - by
			/// buildTree's design every leaf is then a ROOT-direct preamble chunk, which is the expected,
			/// already-covered-by-other-tests shape, not the bug under test here.
			logger.info("[CATATONE] LLM-TOC produced zero SECTION nodes this run (flat fallback) - "
				+ "content-collapse assertion N/A, this is the legitimate flat shape, not the reported bug");
			return;
		}
		/// The reported bug: SOME structure exists (sections > 0) but it's a thin sliver (e.g. only the
		/// back-matter/"About the Author" tail) while nearly all real body content silently piled up as
		/// ROOT-direct preamble. 85% is deliberately generous (a document can legitimately have a longer
		/// unstructured lead-in before its first real section) - the bug reproduced live at ~88%+.
		assertTrue("[CATATONE] " + String.format("%.1f", rootDirectPct) + "% of leaf content is ROOT-direct "
			+ "preamble despite " + mb.stats.sections + " SECTION node(s) existing — content is collapsing "
			+ "outside the structure almost entirely, the exact shape of the reported bug",
			rootDirectPct < 85.0);
	}

	/// The Verse.docx (~407K chars) is very expensive: many LLM-TOC groups + ~1200 embeddings (~7min+). Gate
	/// it behind an explicit heavy flag so the default PAGEINDEX_LLM run stays reasonable. Enable with
	/// PAGEINDEX_HEAVY=1 (in addition to PAGEINDEX_LLM=1).
	@Test
	public void TestPageIndexVerseDocx() {
		assumeTrue("PAGEINDEX_LLM not set — skipping live LLM PageIndex test", llmEnabled());
		assumeTrue("PAGEINDEX_HEAVY not set — skipping the expensive The Verse.docx case", heavyEnabled());
		logger.info("=== TestPageIndex The Verse.docx (HEAVY: multi-group prose LLM-TOC + content retrieval) ===");

		BaseRecord testUser = pageIndexTestUser();
		OrganizationContext octx = getTestOrganization("/Development/PageIndex");
		ensureOllamaContentAnalysis(octx, testUser);

		MediaBuild mb = buildMediaDoc(testUser, "./media/The Verse.docx", "VERSE");

		assertTrue("[VERSE] expected the LLM-TOC path to produce >=1 SECTION node (got " + mb.stats.sections + ")",
			mb.stats.sections > 0);
		assertTrue("[VERSE] expected tree depth maxLevel >= 2, got " + mb.stats.maxLevel, mb.stats.maxLevel >= 2);

		String q = "Who is Mark Lucean?";
		List<BaseRecord> hits = retrieveReport(mb.doc, "VERSE", q);
		assertTopChunkContains(hits, "VERSE", "lucean", "mark");
		assertDescendingScores(hits, "VERSE");
	}

	/// Plain-text heading pre-pass, end to end against the live LLM. A generated docx-style document (one line
	/// per paragraph, blank lines around standalone "Chapter N - xx%" headings, no markdown) must produce one
	/// level-1 SECTION per chapter heading, titled with the document's own heading text, with every chapter
	/// span ending at the next heading; the LLM TOC only adds deeper sub-sections inside those spans. Before
	/// the pre-pass, the LLM chose its own scene titles and most chapter headings never became sections.
	private void plainHeadingChapters() {
		assumeTrue("PAGEINDEX_LLM not set — skipping live LLM PageIndex test", llmEnabled());
		logger.info("=== TestPageIndex plain-text chapter headings (heading pre-pass + per-chapter LLM sub-TOC) === server="
			+ testProperties.getProperty("test.llm.ollama.server") + " route=" + testProperties.getProperty("test.llm.route")
			+ " tier=" + testProperties.getProperty("test.llm.resolvedTier"));

		BaseRecord testUser = pageIndexTestUser();
		OrganizationContext octx = getTestOrganization("/Development/PageIndex");
		ensureOllamaContentAnalysis(octx, testUser);
		/// Both LLM tiers must admit the build the REST route would admit: the /System llm switch and the
		/// Enabled flag of the contentAnalysis config's connection (this test's own, created enabled).
		PageIndexUtil.requireBuildLlmAdmission(testUser);
		logger.info("[SERVICE-GATE] [CHAPTERS] PageIndex build admitted on both llm tiers (system + connection)");

		String[] heads = {"Chapter 1 - 100%", "Chapter 2 - 98.5%", "Chapter 3 - 91%", "Chapter 4 - 87.25%"};
		String text = buildChapteredPlainDoc(heads);
		BaseRecord doc = getCreateData(testUser, "Chaptered-Plain-" + Integer.toHexString(text.hashCode()) + ".txt", "text/plain", text.getBytes(), "~/PageIndex", octx.getOrganizationId());
		assertNotNull("[CHAPTERS] source doc is null", doc);

		PageIndexStats stats = buildAndInspect(testUser, doc, "CHAPTERS");

		Query q = QueryUtil.createQuery(ModelNames.MODEL_PAGE_INDEX_NODE, FieldNames.FIELD_SOURCE_REFERENCE,
			doc.copyRecord(new String[] { FieldNames.FIELD_ID }));
		q.field(FieldNames.FIELD_SOURCE_REFERENCE_TYPE, doc.getSchema());
		q.field(FieldNames.FIELD_ORGANIZATION_ID, (long) doc.get(FieldNames.FIELD_ORGANIZATION_ID));
		q.field(FieldNames.FIELD_NODE_TYPE, PageIndexNodeEnumType.SECTION.toString());
		q.setRequest(new String[] { FieldNames.FIELD_ID, FieldNames.FIELD_TITLE, FieldNames.FIELD_LEVEL,
			FieldNames.FIELD_START_OFFSET, FieldNames.FIELD_END_OFFSET });
		q.setRequestRange(0, 5000);
		q.setCache(false);
		List<BaseRecord> sections = new ArrayList<>();
		try {
			for(BaseRecord r : IOSystem.getActiveContext().getSearch().find(q).getResults()) {
				sections.add(r);
			}
		}
		catch(Exception e) {
			logger.error("[CHAPTERS] section query failed", e);
		}
		Map<String, BaseRecord> byTitle = new HashMap<>();
		int subSections = 0;
		for(BaseRecord s : sections) {
			int level = s.get(FieldNames.FIELD_LEVEL);
			String title = s.get(FieldNames.FIELD_TITLE);
			logger.info("[CHAPTERS] SECTION level=" + level + " [" + s.get(FieldNames.FIELD_START_OFFSET) + ","
				+ s.get(FieldNames.FIELD_END_OFFSET) + ") \"" + title + "\"");
			if(level == 1) {
				byTitle.put(title, s);
			}
			else {
				subSections++;
			}
		}
		logger.info("[CHAPTERS] level-1 sections=" + byTitle.size() + " LLM sub-sections=" + subSections + " total SECTION=" + stats.sections);

		assertEquals("[CHAPTERS] expected exactly one level-1 section per chapter heading, got " + byTitle.keySet(), heads.length, byTitle.size());
		int[] headStarts = new int[heads.length + 1];
		for(int i = 0; i < heads.length; i++) {
			BaseRecord s = byTitle.get(heads[i]);
			assertNotNull("[CHAPTERS] no level-1 section titled \"" + heads[i] + "\"", s);
			int so = s.get(FieldNames.FIELD_START_OFFSET);
			assertEquals("[CHAPTERS] section must start at its heading line", text.indexOf(heads[i]), so);
			headStarts[i] = so;
		}
		headStarts[heads.length] = text.length();
		/// A section's endOffset is the next flat entry (the shared builder's semantics, as for markdown), so a
		/// chapter with sub-sections ends at its first child. What must hold is confinement: every deeper
		/// section lies wholly inside one chapter span [heading i, heading i+1) and after that chapter's heading.
		for(BaseRecord s : sections) {
			int level = s.get(FieldNames.FIELD_LEVEL);
			if(level == 1) {
				continue;
			}
			int so = s.get(FieldNames.FIELD_START_OFFSET);
			int eo = s.get(FieldNames.FIELD_END_OFFSET);
			int ch = -1;
			for(int i = 0; i < heads.length; i++) {
				if(so > headStarts[i] && so < headStarts[i + 1]) {
					ch = i;
				}
			}
			assertTrue("[CHAPTERS] sub-section at " + so + " is not inside any chapter span", ch >= 0);
			assertTrue("[CHAPTERS] sub-section [" + so + "," + eo + ") crosses the next chapter heading at " + headStarts[ch + 1],
				eo <= headStarts[ch + 1]);
		}
	}

	/// Skips with a logged reason when the /System llm switch is off (the service-switch test policy). Set
	/// PAGEINDEX_SWITCH_LLM=1 to have THIS test turn llm on for its own duration (snapshot, then restore in
	/// finally, deleting the /System row if the test created it) instead of skipping.
	@Test
	public void TestPageIndexPlainHeadingChapters() {
		assumeTrue("PAGEINDEX_LLM not set — skipping live LLM PageIndex test", llmEnabled());
		Map<String, Boolean> snapshot = ServiceTestGate.snapshot();
		try {
			if(System.getenv("PAGEINDEX_SWITCH_LLM") != null) {
				assertTrue("turn llm on for this test", ServiceTestGate.setEnabled(ServerConfigUtil.SERVER_LLM, true));
			}
			ServiceTestGate.require(ServerConfigUtil.SERVER_LLM);
			plainHeadingChapters();
		}
		finally {
			ServiceTestGate.restore(snapshot);
		}
	}

	/// Docx-extraction-shaped chaptered prose: paragraphs one per line, blank lines around each heading, each
	/// chapter ~3.5K chars (above PAGEINDEX_SUBTOC_MIN_CHARS) in two distinct scenes so a sub-TOC is plausible.
	private String buildChapteredPlainDoc(String[] heads) {
		String[][] scenes = {
			{"Rhea Calder waited at the ferry dock while the fog rolled over the harbour and the bell buoy clanged.",
			 "Later that night Rhea climbed to the lighthouse gallery and found the keeper's logbook torn open."},
			{"The council chamber was crowded when the magistrate announced that the salt mines would close.",
			 "After the meeting the miners gathered in the tavern and argued about marching on the capital."},
			{"Snow buried the mountain pass, and the caravan's guide refused to go a step further without pay.",
			 "At the monastery gate a young novice offered the travellers bread, a fire, and a warning about wolves."},
			{"The trial began at dawn, and the prosecutor laid the torn logbook on the table before the judges.",
			 "When the verdict was read Rhea walked out into the square and finally watched the fog lift."}
		};
		StringBuilder sb = new StringBuilder("/ THE SALT COAST /\n\n\n");
		for(int c = 0; c < heads.length; c++) {
			sb.append("\n\n\n").append(heads[c]).append("\n\n");
			String[] filler = {
				"The wind changed direction twice before anyone noticed.",
				"Somewhere a dog barked and was hushed.",
				"\"Keep moving,\" someone said, and nobody argued.",
				"A cart creaked past loaded with barrels of brine.",
				"The light was the colour of old pewter.",
				"Rhea counted the coins in her pocket again and frowned.",
				"Gulls wheeled overhead, loud and indifferent.",
				"An old woman sold roasted chestnuts from a tin drum.",
				"The clock in the square was eleven minutes slow, as always."
			};
			for(int s = 0; s < 2; s++) {
				for(int p = 0; p < 9; p++) {
					if(p == 0) {
						sb.append(scenes[c][s]).append(" ");
					}
					sb.append(filler[(p + c + s) % filler.length]).append(" ")
						.append(filler[(p * 4 + c + 1) % filler.length]).append(" ")
						.append(filler[(p * 7 + s + 2) % filler.length]).append("\n");
				}
			}
		}
		return sb.toString();
	}

	/// (4) Fallback-to-flat path exercised LIVE (not inspection-only). Point the 'contentAnalysis' chat config
	/// at an unreachable (connection-refused) endpoint so callChat fails for every TOC group and summarization
	/// call: buildLlmTocTree returns false and the build degrades to the flat ROOT->CHUNK tree WITHOUT hard
	/// failing. Asserts a valid flat tree (one ROOT, CHUNK leaves, zero SECTION, maxLevel 1).
	@Test
	public void TestPageIndexFlatFallbackWhenLlmTocUnavailable() {
		assumeTrue("PAGEINDEX_LLM not set — skipping live LLM PageIndex test", llmEnabled());
		logger.info("=== TestPageIndex flat-fallback (LLM-TOC forced to fail via dead chat connection) ===");

		BaseRecord testUser = pageIndexTestUser();
		OrganizationContext octx = getTestOrganization("/Development/PageIndex");

		BaseRecord dead = pointContentAnalysisAtDead(octx, testUser);
		assertNotNull("[FALLBACK] contentAnalysis config did not resolve after repointing at dead connection", dead);

		String prose = buildProseDoc();
		assertTrue("[FALLBACK] prose fixture too short to produce multiple leaf chunks", prose.length() > 1000);
		BaseRecord doc = getCreateData(testUser, "Fallback-Prose.txt", "text/plain", prose.getBytes(), "~/PageIndex", octx.getOrganizationId());
		assertNotNull("[FALLBACK] source doc is null", doc);

		PageIndexStats stats = buildAndInspect(testUser, doc, "FALLBACK");

		assertTrue("[FALLBACK] expected exactly one ROOT (got " + stats.roots + ")", stats.roots == 1);
		assertTrue("[FALLBACK] expected multiple CHUNK leaves in the flat tree (got " + stats.chunks + ")", stats.chunks > 1);
		assertTrue("[FALLBACK] expected ZERO SECTION nodes (flat tree) but the LLM-TOC path produced "
			+ stats.sections + " — the dead connection did NOT force the flat fallback", stats.sections == 0);
		assertTrue("[FALLBACK] flat tree should be shallow (root->chunk => maxLevel 1), got maxLevel="
			+ stats.maxLevel, stats.maxLevel == 1);
		logger.info("[FALLBACK] flat ROOT->CHUNK tree built without hard-fail: ROOT=" + stats.roots
			+ " SECTION=" + stats.sections + " CHUNK=" + stats.chunks + " maxLevel=" + stats.maxLevel);
	}

	/// Regression test for a live crash surfaced while investigating Bug 1 (catatone.docx): a real
	/// PostgreSQL "duplicate key value violates unique constraint ..._ne_gd_od_2_idx" thrown from a batch
	/// INSERT into A7_data_pageIndexNode, colliding on (name, groupId, organizationId) for a node named
	/// "pin-<sourceId>-1" - i.e. TWO createPageIndex builds for the SAME source, each starting its own
	/// AtomicInteger seq at 0 (see buildTree), generated identically-named nodes and raced through the
	/// count-check/delete/insert sequence. Confirmed this can't come from this investigation's own JUnit
	/// runs (those talk to the DB directly, single-threaded, never through Tomcat) - it's a genuine
	/// concurrency gap: two overlapping createPageIndex calls for the same source (a double-submitted UI
	/// click, a retried REST call, two independent processes targeting the same document) had no
	/// serialization point at all. Fixed with a per-source lock (PageIndexUtil.buildLockFor/BUILD_LOCKS).
	/// This test drives two threads to build the SAME source concurrently and asserts: (a) neither throws
	/// (the crash reproduced live), and (b) the final persisted state is exactly one coherent index (no
	/// duplicate/orphaned rows from an interleaved half-build) - proving the lock actually serializes them
	/// rather than merely happening not to collide. Uses the dead-connection flat-fallback path (like
	/// TestPageIndexFlatFallbackWhenLlmTocUnavailable) so this is fast and deterministic, not dependent on
	/// live LLM timing - the race is in the count/delete/insert sequence, not in anything LLM-specific.
	@Test
	public void TestPageIndexConcurrentRebuildDoesNotCollide() throws Exception {
		assumeTrue("PAGEINDEX_LLM not set — skipping live LLM PageIndex test", llmEnabled());
		logger.info("=== TestPageIndexConcurrentRebuildDoesNotCollide (per-source build lock regression) ===");

		BaseRecord testUser = pageIndexTestUser();
		OrganizationContext octx = getTestOrganization("/Development/PageIndex");
		pointContentAnalysisAtDead(octx, testUser);

		String prose = buildProseDoc();
		BaseRecord doc = getCreateData(testUser, "Concurrent-Rebuild-Prose.txt", "text/plain", prose.getBytes(), "~/PageIndex", octx.getOrganizationId());
		assertNotNull("[CONCURRENT] source doc is null", doc);
		String objectId = doc.get(FieldNames.FIELD_OBJECT_ID);

		int threadCount = 4;
		java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(threadCount);
		java.util.concurrent.CountDownLatch startLatch = new java.util.concurrent.CountDownLatch(1);
		List<java.util.concurrent.Future<Boolean>> futures = new ArrayList<>();
		List<Throwable> failures = new java.util.concurrent.CopyOnWriteArrayList<>();
		for(int i = 0; i < threadCount; i++) {
			futures.add(pool.submit(() -> {
				try {
					startLatch.await();
					return IOSystem.getActiveContext().getAccessPoint().pageIndex(testUser, "data.data", objectId);
				}
				catch(Throwable t) {
					failures.add(t);
					return false;
				}
			}));
		}
		startLatch.countDown();
		int trueCount = 0;
		for(java.util.concurrent.Future<Boolean> f : futures) {
			if(Boolean.TRUE.equals(f.get(120, java.util.concurrent.TimeUnit.SECONDS))) {
				trueCount++;
			}
		}
		pool.shutdown();

		for(Throwable t : failures) {
			logger.error("[CONCURRENT] a concurrent pageIndex() call threw", t);
		}
		assertTrue("[CONCURRENT] " + failures.size() + " of " + threadCount + " concurrent pageIndex() calls threw "
			+ "(the exact live crash under test - see logged stack traces above) instead of serializing via the "
			+ "per-source build lock", failures.isEmpty());
		assertTrue("[CONCURRENT] expected at least one concurrent build to report success, got " + trueCount, trueCount > 0);

		/// The final state must be exactly ONE coherent index - no duplicate-named rows (which the DB
		/// would have rejected anyway) and no orphaned partial tree from an interleaved half-build.
		PageIndexStats stats = buildAndInspect(testUser, doc, "CONCURRENT-final");
		assertTrue("[CONCURRENT] expected exactly one ROOT in the final state, got " + stats.roots, stats.roots == 1);
		logger.info("[CONCURRENT] " + threadCount + " concurrent pageIndex() calls for the same source completed "
			+ "with 0 exceptions, " + trueCount + " reporting success, final state: ROOT=" + stats.roots
			+ " SECTION=" + stats.sections + " CHUNK=" + stats.chunks);
	}

	/* ------------------------------------------------------------- AccessPoint PBAC gate (prerequisite) ------------------------------------------------------------- */

	/// Verifies the integration-plan PREREQUISITE: AccessPoint.pageIndexRetrieve/pageIndexTree/pageIndexDelete
	/// authorize against the SOURCE record (canRead for retrieve/tree, canUpdate for delete) before touching
	/// PageIndexUtil, which itself has no user/authorization concept. Positive: the owning user (testUser1)
	/// can read/retrieve/delete. Negative: an unrelated same-org user (testUser2, no membership on testUser1's
	/// home group) is denied and gets back an empty list / false rather than data or an exception.
	@Test
	public void TestPageIndexAccessPointGate() {
		assumeTrue("PAGEINDEX_LLM not set — skipping live LLM PageIndex test", llmEnabled());
		logger.info("=== TestPageIndexAccessPointGate (AccessPoint.pageIndexRetrieve/Tree/Delete PBAC) ===");

		Factory mf = ioContext.getFactory();
		OrganizationContext octx = getTestOrganization("/Development/PageIndex");
		BaseRecord testUser1 = pageIndexTestUser();
		BaseRecord testUser2 = mf.getCreateUser(octx.getAdminUser(), "testUser2", octx.getOrganizationId());
		assertNotNull("Second test user is null", testUser2);

		String prose = buildProseDoc();
		BaseRecord doc = getCreateData(testUser1, "Gate-Prose.txt", "text/plain", prose.getBytes(), "~/PageIndex", octx.getOrganizationId());
		assertNotNull("[GATE] source doc is null", doc);
		String objectId = doc.get(FieldNames.FIELD_OBJECT_ID);

		buildAndInspect(testUser1, doc, "GATE");
		int builtCount = PageIndexUtil.countPageIndex(doc);
		assertTrue("[GATE] expected a built index prior to gate checks", builtCount > 0);

		/// --- Positive: owner reads/retrieves through the PBAC-gated AccessPoint wrappers. ---
		List<BaseRecord> tree = IOSystem.getActiveContext().getAccessPoint().pageIndexTree(testUser1, "data.data", objectId);
		assertTrue("[GATE] owner pageIndexTree returned no nodes", !tree.isEmpty());
		assertTrue("[GATE] pageIndexTree node count (" + tree.size() + ") does not match countPageIndex (" + builtCount + ")",
			tree.size() == builtCount);

		String q = "lighthouse keeper";
		List<BaseRecord> hits = IOSystem.getActiveContext().getAccessPoint().pageIndexRetrieve(testUser1, "data.data", objectId, q, 5);
		assertTrue("[GATE] owner pageIndexRetrieve returned no results", !hits.isEmpty());
		assertAllChunks(hits, "GATE-owner");

		/// --- Negative: an unrelated user in the same org is denied (empty list / false), not an exception,
		/// and cannot read or delete the index. ---
		List<BaseRecord> deniedTree = IOSystem.getActiveContext().getAccessPoint().pageIndexTree(testUser2, "data.data", objectId);
		assertTrue("[GATE] second user's pageIndexTree should be denied (empty), got " + deniedTree.size() + " node(s)",
			deniedTree.isEmpty());

		List<BaseRecord> deniedHits = IOSystem.getActiveContext().getAccessPoint().pageIndexRetrieve(testUser2, "data.data", objectId, q, 5);
		assertTrue("[GATE] second user's pageIndexRetrieve should be denied (empty), got " + deniedHits.size() + " result(s)",
			deniedHits.isEmpty());

		boolean deniedDelete = IOSystem.getActiveContext().getAccessPoint().pageIndexDelete(testUser2, "data.data", objectId);
		assertTrue("[GATE] second user's pageIndexDelete should be denied (false)", !deniedDelete);
		assertTrue("[GATE] second user's denied delete must not have removed nodes",
			PageIndexUtil.countPageIndex(doc) == builtCount);

		/// --- Positive: owner can delete (mirrors build's canUpdate gate). ---
		boolean ownerDelete = IOSystem.getActiveContext().getAccessPoint().pageIndexDelete(testUser1, "data.data", objectId);
		assertTrue("[GATE] owner pageIndexDelete should succeed", ownerDelete);
		assertTrue("[GATE] index should be empty after owner delete", PageIndexUtil.countPageIndex(doc) == 0);
	}

	/* ------------------------------------------------------------- cancel + dry run (2026-12-23) ------------------------------------------------------------- */

	/// Stop a page index rebuild mid-flight through the SAME path ?async=true uses (AsyncJobRegistry ->
	/// AccessPoint.pageIndex(user, type, objectId, progress)), with an LLM call in flight, and prove:
	/// (1) the job ends CANCELLED, (2) it ends promptly — the in-flight call is aborted / the stream wait polls the
	/// flag, rather than every remaining TOC/summary call running to completion — and (3) the PREVIOUS index is
	/// intact, node for node (the build deletes the old index only right before persisting the new one).
	@Test
	public void TestPageIndexCancelKeepsExistingIndex() throws Exception {
		assumeTrue("PAGEINDEX_LLM not set — skipping live LLM PageIndex test", llmEnabled());
		logger.info("=== TestPageIndexCancelKeepsExistingIndex ===");

		OrganizationContext octx = getTestOrganization("/Development/PageIndex");
		BaseRecord testUser = pageIndexTestUser();
		assertNotNull("contentAnalysis not resolved", ensureOllamaContentAnalysis(octx, testUser));

		String prose = buildProseDoc();
		BaseRecord doc = getCreateData(testUser, "Cancel-Rebuild-Prose.txt", "text/plain", prose.getBytes(), "~/PageIndex", octx.getOrganizationId());
		assertNotNull("[CANCEL] source doc is null", doc);
		String objectId = doc.get(FieldNames.FIELD_OBJECT_ID);

		assertTrue("[CANCEL] initial build failed", IOSystem.getActiveContext().getAccessPoint().pageIndex(testUser, "data.data", objectId));
		Set<Long> before = nodeIds(doc);
		assertTrue("[CANCEL] initial build persisted no nodes", !before.isEmpty());
		logger.info("[CANCEL] initial index: " + before.size() + " nodes");

		org.cote.accountmanager.thread.AsyncJob job = org.cote.accountmanager.thread.AsyncJobRegistry.submit(testUser, "pageIndex.build", objectId,
			j -> "{\"built\":" + IOSystem.getActiveContext().getAccessPoint().pageIndex(testUser, "data.data", objectId, j.getProgress()) + "}");
		assertNotNull("[CANCEL] job not submitted", job);

		/// Wait until the rebuild is inside an LLM phase, so the cancel has a live call to abort.
		long waitUntil = System.currentTimeMillis() + 120000L;
		String phase = null;
		while(System.currentTimeMillis() < waitUntil && !job.isTerminal()) {
			phase = job.getProgress().getPhase();
			if("toc".equals(phase) || "summarize".equals(phase)) {
				break;
			}
			Thread.sleep(100);
		}
		assertTrue("[CANCEL] rebuild never reached an LLM phase before finishing (phase=" + phase + ", status=" + job.getStatus()
			+ ") — the document is too small to cancel mid-flight, so this run proves nothing", !job.isTerminal()
			&& ("toc".equals(phase) || "summarize".equals(phase)));
		Thread.sleep(1500); /// let the first chat request actually leave
		logger.info("[CANCEL] cancelling in phase " + job.getProgress().getPhase() + " (" + job.getProgress().getCurrent() + "/" + job.getProgress().getTotal() + ")");

		long t0 = System.currentTimeMillis();
		assertTrue("[CANCEL] cancel() returned false for a running job", org.cote.accountmanager.thread.AsyncJobRegistry.cancel(testUser, job.getJobId()));
		while(!job.isTerminal() && System.currentTimeMillis() - t0 < 60000L) {
			Thread.sleep(100);
		}
		long stopMs = System.currentTimeMillis() - t0;
		logger.info("[CANCEL] job " + job.getStatus() + " " + stopMs + "ms after cancel; result=" + job.getResult());
		assertTrue("[CANCEL] job did not reach a terminal state within 60s of cancel", job.isTerminal());
		assertTrue("[CANCEL] expected CANCELLED, got " + job.getStatus() + " (error=" + job.getError() + ")",
			job.getStatus() == org.cote.accountmanager.thread.AsyncJob.Status.CANCELLED);
		assertTrue("[CANCEL] took " + stopMs + "ms to stop — the in-flight LLM call was not aborted promptly", stopMs < 15000L);

		Set<Long> after = nodeIds(doc);
		assertTrue("[CANCEL] previous index was not preserved: before=" + before.size() + " nodes, after=" + after.size()
			+ " (ids equal=" + before.equals(after) + ")", before.equals(after));
		logger.info("[CANCEL] previous index intact: " + after.size() + " nodes, identical ids");
	}

	/// Service Status dry run: reports each step and persists NOTHING (no page index node or container rows).
	@Test
	public void TestPageIndexDryRunPersistsNothing() {
		assumeTrue("PAGEINDEX_LLM not set — skipping live LLM PageIndex test", llmEnabled());
		logger.info("=== TestPageIndexDryRunPersistsNothing ===");

		OrganizationContext octx = getTestOrganization("/Development/PageIndex");
		BaseRecord testUser = pageIndexTestUser();
		assertNotNull("contentAnalysis not resolved", ensureOllamaContentAnalysis(octx, testUser));

		long orgId = octx.getOrganizationId();
		int nodesBefore = countInOrg(ModelNames.MODEL_PAGE_INDEX_NODE, orgId);
		int containersBefore = countInOrg(ModelNames.MODEL_PAGE_INDEX, orgId);

		Map<String, Object> r = PageIndexUtil.dryRun(testUser);
		logger.info("[DRYRUN] " + r);

		assertTrue("[DRYRUN] page index nodes were written", countInOrg(ModelNames.MODEL_PAGE_INDEX_NODE, orgId) == nodesBefore);
		assertTrue("[DRYRUN] a page index container was written", countInOrg(ModelNames.MODEL_PAGE_INDEX, orgId) == containersBefore);

		@SuppressWarnings("unchecked")
		List<Map<String, Object>> steps = (List<Map<String, Object>>) r.get("steps");
		Map<String, String> byStep = new HashMap<>();
		for(Map<String, Object> s : steps) {
			byStep.put((String) s.get("step"), (String) s.get("status"));
		}
		assertTrue("[DRYRUN] expected chatConfig/toc/summarize/embedding steps, got " + byStep.keySet(),
			byStep.keySet().containsAll(java.util.Arrays.asList("chatConfig", "toc", "summarize", "embedding")));
		assertTrue("[DRYRUN] chatConfig step should be ok against the fixture config", "ok".equals(byStep.get("chatConfig")));
		assertTrue("[DRYRUN] summarize step failed against the live LLM: " + r, "ok".equals(byStep.get("summarize")));
		assertTrue("[DRYRUN] overall status fail: " + r, !"fail".equals(r.get("status")));
	}

	private Set<Long> nodeIds(BaseRecord doc) {
		Query q = QueryUtil.createQuery(ModelNames.MODEL_PAGE_INDEX_NODE, FieldNames.FIELD_SOURCE_REFERENCE, doc.copyRecord(new String[] {FieldNames.FIELD_ID}));
		q.field(FieldNames.FIELD_SOURCE_REFERENCE_TYPE, doc.getSchema());
		q.field(FieldNames.FIELD_ORGANIZATION_ID, doc.get(FieldNames.FIELD_ORGANIZATION_ID));
		q.setRequest(new String[] {FieldNames.FIELD_ID});
		q.setRequestRange(0L, 10000);
		q.setCache(false);
		Set<Long> ids = new HashSet<>();
		try {
			QueryResult qr = IOSystem.getActiveContext().getSearch().find(q);
			if(qr != null) {
				for(BaseRecord n : qr.getResults()) {
					ids.add((long) n.get(FieldNames.FIELD_ID));
				}
			}
		}
		catch(Exception e) {
			throw new IllegalStateException("[CANCEL] could not list page index nodes: " + e.getMessage(), e);
		}
		return ids;
	}

	private int countInOrg(String model, long orgId) {
		Query q = QueryUtil.createQuery(model, FieldNames.FIELD_ORGANIZATION_ID, orgId);
		q.setCache(false);
		return IOSystem.getActiveContext().getSearch().count(q);
	}

	/* ---------------------------------------------------------- media build + retrieval helpers ---------------------------------------------------------- */

	private boolean heavyEnabled() {
		return System.getenv("PAGEINDEX_HEAVY") != null;
	}

	private BaseRecord pageIndexTestUser() {
		Factory mf = ioContext.getFactory();
		OrganizationContext octx = getTestOrganization("/Development/PageIndex");
		BaseRecord testUser = mf.getCreateUser(octx.getAdminUser(), "testUser1", octx.getOrganizationId());
		assertNotNull("Test user is null", testUser);
		return testUser;
	}

	/// Holder for a built media index: the source doc, its shape stats, and the extracted-text length.
	private static class MediaBuild {
		BaseRecord doc;
		PageIndexStats stats;
		long extractedLen;
	}

	/// Extract + store the media doc, build the index through AccessPoint.pageIndex, inspect shared invariants,
	/// and report the actual split path taken (LLM-TOC hierarchy vs flat fallback). Returns shape stats.
	private MediaBuild buildMediaDoc(BaseRecord testUser, String path, String label) {
		File f = new File(path);
		assumeTrue("Media file not present: " + path, f.exists());

		/// Honesty check: report extraction result up front.
		String extracted = path.endsWith(".pdf") ? DocumentUtil.readPDF(path) : DocumentUtil.readDocument(path);
		long extractedLen = (extracted != null ? extracted.length() : 0);
		logger.info("[MEDIA][" + label + "] extracted text length=" + extractedLen);
		if(extracted == null || extracted.trim().length() == 0) {
			logger.error("[MEDIA][" + label + "] FINDING: DocumentUtil failed to extract any text from " + path);
		}
		assertTrue("[MEDIA][" + label + "] no text extracted from " + path + " — genuine extraction failure", extractedLen > 0);

		/// getCreateDocument extracts + stores as text/plain data (no markdown headers survive → LLM-TOC path).
		BaseRecord doc = getCreateDocument(testUser, path);
		assertNotNull("Source doc is null for " + path, doc);

		long t0 = System.currentTimeMillis();
		PageIndexStats stats = buildAndInspect(testUser, doc, label + " " + f.getName());
		long buildMs = System.currentTimeMillis() - t0;
		logger.info("[MEDIA][" + label + "] build+persist+embed elapsed=" + buildMs + "ms");

		assertTrue("[MEDIA][" + label + "] expected exactly one ROOT (got " + stats.roots + ")", stats.roots == 1);
		assertTrue("[MEDIA][" + label + "] expected >=1 CHUNK leaf (got " + stats.chunks + ")", stats.chunks >= 1);

		/// Correct path-taken reporting (fixes the prior mislabeled '#' header-line log). Extracted PDF/DOCX
		/// prose has NO ATX markdown headers, so a hierarchy here is the LLM-TOC path; zero SECTION is the flat
		/// fallback. It is never the markdown-header path for these docs.
		String pathTaken = (stats.sections > 0
			? "LLM-TOC hierarchy (prose split synthesized " + stats.sections + " SECTION node(s), maxLevel " + stats.maxLevel + ")"
			: "FLAT ROOT->CHUNK fallback (LLM-TOC produced no usable sections)");
		logger.info("[MEDIA][" + label + "] tree shape: ROOT=" + stats.roots + " SECTION=" + stats.sections
			+ " CHUNK=" + stats.chunks + " maxLevel=" + stats.maxLevel + "  => " + pathTaken);

		MediaBuild mb = new MediaBuild();
		mb.doc = doc;
		mb.stats = stats;
		mb.extractedLen = extractedLen;
		return mb;
	}

	/// Run retrieve(), log elapsed + hits, assert the shortlist is non-empty and all CHUNK leaves. Returns hits.
	private List<BaseRecord> retrieveReport(BaseRecord doc, String label, String query) {
		long r0 = System.currentTimeMillis();
		List<BaseRecord> hits = PageIndexUtil.retrieve(doc, query, 5);
		logger.info("[MEDIA][" + label + "] retrieve elapsed=" + (System.currentTimeMillis() - r0) + "ms");
		reportRetrieval(hits, query);
		assertAllChunks(hits, label);
		assertTrue("[" + label + "] retrieve returned no leaves — retrieval regressed (build/persist correct; see [DIAG])",
			!hits.isEmpty());
		return hits;
	}

	private void assertAllChunks(List<BaseRecord> hits, String label) {
		for(BaseRecord h : hits) {
			assertTrue("[" + label + "] retrieve returned a non-CHUNK node",
				h.getEnum(FieldNames.FIELD_NODE_TYPE) == PageIndexNodeEnumType.CHUNK);
		}
	}

	/// Relevance assertion: the TOP-ranked returned CHUNK must actually contain the expected answer text (any
	/// of the given key terms, case-insensitive) — not merely that some leaf came back.
	private void assertTopChunkContains(List<BaseRecord> hits, String label, String... terms) {
		assertTrue("[" + label + "] retrieve returned no leaves — cannot assert relevance", !hits.isEmpty());
		BaseRecord top = hits.get(0);
		String content = top.get(FieldNames.FIELD_CONTENT);
		String lc = (content == null ? "" : content.toLowerCase());
		boolean match = false;
		StringBuilder ts = new StringBuilder();
		for(String t : terms) {
			ts.append(" \"").append(t).append("\"");
			if(t != null && lc.contains(t.toLowerCase())) {
				match = true;
			}
		}
		String snip = (content == null ? "(null)" : content.substring(0, Math.min(300, content.length())).replaceAll("\\s+", " "));
		logger.info("[RETRIEVE][" + label + "] top chunk (score=" + scoreOf(top) + ") vs expected term(s)" + ts + " => matched=" + match);
		logger.info("[RETRIEVE][" + label + "] top chunk text: " + snip);
		assertTrue("[" + label + "] top-ranked CHUNK does not contain any expected term" + ts
			+ " — retrieval returned an irrelevant passage. Top chunk was: \"" + snip + "\"", match);
	}

	/// Real descending order: with >=2 results the best-scored leaf must strictly outrank the worst-scored
	/// returned leaf (scores are the ephemeral cosine doubles set during descent), proving ranking is not
	/// degenerate/all-equal.
	private void assertDescendingScores(List<BaseRecord> hits, String label) {
		if(hits.size() < 2) {
			logger.info("[RETRIEVE][" + label + "] only " + hits.size() + " result(s); descending-score assertion N/A");
			return;
		}
		double first = scoreOf(hits.get(0));
		double last = scoreOf(hits.get(hits.size() - 1));
		logger.info("[RETRIEVE][" + label + "] descending-score check: first=" + first + " > last=" + last);
		assertTrue("[" + label + "] returned scores are NOT in real descending order (first " + first
			+ " !> last " + last + ") — cosine ranking is degenerate/all-equal", first > last);
	}

	private double scoreOf(BaseRecord node) {
		Object s = node.get(FieldNames.FIELD_SCORE);
		return (s instanceof Double ? (Double) s : 0.0);
	}

	/// Mirror of PageIndexUtil.splitIntoGroups so the test can assert (and report) how many LLM-TOC groups a
	/// document of the given extracted length produces — the deterministic proof multi-group code ran.
	private int expectedTocGroups(long len) {
		int group = PageIndexUtil.PAGEINDEX_TOC_GROUP_CHARS;
		int overlap = PageIndexUtil.PAGEINDEX_TOC_GROUP_OVERLAP;
		if(len <= group) {
			return 1;
		}
		int groups = 0;
		long pos = 0;
		while(pos < len) {
			long end = Math.min(pos + group, len);
			groups++;
			if(end >= len) {
				break;
			}
			long nextPos = end - overlap;
			pos = (nextPos > pos ? nextPos : end);
		}
		return groups;
	}

	/// Point the shared 'contentAnalysis' chat config at an unreachable (connection-refused) endpoint so both
	/// the LLM-TOC extraction and summarization Chat calls fail fast, deterministically forcing the flat
	/// fallback. Mirrors ensureOllamaContentAnalysis's create/update pattern but with a dead connection and no
	/// live proof. (Every other test re-points contentAnalysis at Ollama at its start, so this does not leak.)
	private BaseRecord pointContentAnalysisAtDead(OrganizationContext octx, BaseRecord testUser) {
		BaseRecord adminUser = octx.getAdminUser();
		String model = testProperties.getProperty("test.llm.openai.model");
		String version = testProperties.getProperty("test.llm.openai.version");

		ChatLibraryUtil.getCreateChatConfigLibrary(adminUser);
		ChatLibraryUtil.getCreateConnectionLibrary(adminUser);

		/// Connection-refused target (localhost port 1) => callChat throws/errors immediately and returns null.
		BaseRecord deadConn = OlioTestUtil.getCreateConnection(testUser, "Dead PageIndex Conn", "http://127.0.0.1:1", "dead-key", 20);
		assertNotNull("[FALLBACK] dead connection could not be created", deadConn);

		BaseRecord cfg = ChatUtil.getLibraryConfig(testUser, OlioModelNames.MODEL_CHAT_CONFIG, LIB_CONTENT_ANALYSIS);
		try {
			if(cfg == null) {
				BaseRecord chatLibDir = ChatLibraryUtil.findLibraryDir(adminUser, ChatLibraryUtil.LIBRARY_CHAT_CONFIGS);
				assertNotNull("[FALLBACK] chat config library dir is null", chatLibDir);
				ParameterList plist = ParameterList.newParameterList(FieldNames.FIELD_PATH, chatLibDir.get("path"));
				plist.parameter(FieldNames.FIELD_NAME, LIB_CONTENT_ANALYSIS);
				cfg = IOSystem.getActiveContext().getFactory().newInstance(OlioModelNames.MODEL_CHAT_CONFIG, adminUser, null, plist);
				ChatUtil.applyChatConfigTemplate(cfg, LIB_CONTENT_ANALYSIS);
				cfg.set("connection", deadConn);
				cfg.set("serviceType", LLMServiceEnumType.OPENAI);
				cfg.set("apiVersion", version);
				cfg.set("model", model);
				cfg = IOSystem.getActiveContext().getAccessPoint().create(adminUser, cfg);
			}
			else {
				cfg.set("connection", deadConn);
				cfg.set("serviceType", LLMServiceEnumType.OPENAI);
				cfg.set("apiVersion", version);
				cfg.set("model", model);
				cfg = IOSystem.getActiveContext().getAccessPoint().update(adminUser, cfg);
			}
		}
		catch(Exception e) {
			logger.error("[FALLBACK] Failed to point contentAnalysis at dead connection", e);
		}

		BaseRecord resolved = ChatUtil.getLibraryConfig(testUser, OlioModelNames.MODEL_CHAT_CONFIG, LIB_CONTENT_ANALYSIS);
		logger.info("[FALLBACK] contentAnalysis repointed at dead connection: url="
			+ describeConnectionUrl(testUser, resolved != null ? resolved.get("connection") : null));
		return resolved;
	}

	/// Plain prose (NO markdown headers) for the fallback test: several paragraphs so the flat tree has
	/// multiple leaf chunks and the ROOT summary exercises the excerpt fallback.
	private String buildProseDoc() {
		StringBuilder sb = new StringBuilder();
		sb.append("The lighthouse keeper woke before dawn, as he had every morning for thirty years. ")
			.append("He climbed the spiral stair, checked the great lamp, and wiped the salt film from the glass. ")
			.append("The sea beyond the rocks was grey and restless, and a low fog pressed against the shore. ")
			.append("He noted the wind in his logbook and set a kettle to boil on the small iron stove.\n\n");
		sb.append("By midmorning a fishing boat limped into the cove with a torn sail and a cracked rudder. ")
			.append("The keeper rowed out to meet it and towed the two exhausted fishermen back to the pier. ")
			.append("He gave them dry blankets and hot broth and listened while they described the sudden squall ")
			.append("that had caught them far past the headland where the charts warned of shifting sandbars.\n\n");
		sb.append("In the afternoon the keeper repaired the boat's rudder with spare oak from the boathouse. ")
			.append("He explained that the currents near the headland changed with the season and that no map ")
			.append("could be fully trusted after a storm. The younger fisherman wrote down every word, ")
			.append("determined never to be caught unprepared by the treacherous water again.\n\n");
		sb.append("That night the fog lifted and the stars burned cold and clear above the tower. ")
			.append("The keeper lit the lamp, watched its beam sweep the black water, and felt the old ")
			.append("satisfaction of a light held steady against the dark. The fishermen slept soundly, ")
			.append("and in the morning they sailed home with a mended boat and a hard-won lesson.\n\n");
		return sb.toString();
	}

	/* ------------------------------------------------------------------ shared core ------------------------------------------------------------------ */

	/// Build the index via the PBAC-gated AccessPoint.pageIndex, then query the persisted tree and assert
	/// structural invariants shared by ALL documents (identity, parentId resolution, leaf offsets/content,
	/// interior summaries). Returns the shape stats for per-test expectations.
	private PageIndexStats buildAndInspect(BaseRecord testUser, BaseRecord doc, String label) {
		long orgId = doc.get(FieldNames.FIELD_ORGANIZATION_ID);
		String objectId = doc.get(FieldNames.FIELD_OBJECT_ID);

		boolean built = IOSystem.getActiveContext().getAccessPoint().pageIndex(testUser, "data.data", objectId);
		assertTrue("[" + label + "] AccessPoint.pageIndex returned false", built);

		int count = PageIndexUtil.countPageIndex(doc);
		logger.info("[" + label + "] countPageIndex=" + count);
		assertTrue("[" + label + "] countPageIndex not > 0", count > 0);

		/// Load every node for this source (explicit numeric organizationId — data.directory PBAC requires it).
		Query q = QueryUtil.createQuery(ModelNames.MODEL_PAGE_INDEX_NODE, FieldNames.FIELD_SOURCE_REFERENCE,
			doc.copyRecord(new String[] { FieldNames.FIELD_ID }));
		q.field(FieldNames.FIELD_SOURCE_REFERENCE_TYPE, doc.getSchema());
		q.field(FieldNames.FIELD_ORGANIZATION_ID, orgId);
		q.setRequest(new String[] {
			FieldNames.FIELD_ID, FieldNames.FIELD_OBJECT_ID, FieldNames.FIELD_PARENT_ID, FieldNames.FIELD_ORGANIZATION_ID,
			FieldNames.FIELD_NODE_TYPE, FieldNames.FIELD_TITLE, FieldNames.FIELD_SUMMARY, FieldNames.FIELD_CONTENT,
			FieldNames.FIELD_LEVEL, FieldNames.FIELD_ORDINAL, FieldNames.FIELD_START_OFFSET, FieldNames.FIELD_END_OFFSET
		});
		q.setRequestRange(0, 20000);

		List<BaseRecord> nodes = new ArrayList<>();
		try {
			QueryResult qr = IOSystem.getActiveContext().getSearch().find(q);
			for(BaseRecord r : qr.getResults()) {
				nodes.add(r);
			}
		}
		catch(Exception e) {
			logger.error("[" + label + "] node query failed", e);
		}
		assertTrue("[" + label + "] no nodes queried back", !nodes.isEmpty());

		PageIndexStats stats = new PageIndexStats();
		Set<Long> ids = new HashSet<>();
		Map<Long, PageIndexNodeEnumType> typeById = new HashMap<>();
		for(BaseRecord n : nodes) {
			long id = n.get(FieldNames.FIELD_ID);
			ids.add(id);
			PageIndexNodeEnumType nt = n.getEnum(FieldNames.FIELD_NODE_TYPE);
			typeById.put(id, nt);
			int level = n.get(FieldNames.FIELD_LEVEL);
			if(level > stats.maxLevel) {
				stats.maxLevel = level;
			}
			if(nt == PageIndexNodeEnumType.ROOT) {
				stats.roots++;
			}
			else if(nt == PageIndexNodeEnumType.SECTION) {
				stats.sections++;
			}
			else if(nt == PageIndexNodeEnumType.CHUNK) {
				stats.chunks++;
			}
		}
		logger.info("[" + label + "] persisted nodes=" + nodes.size() + " ROOT=" + stats.roots
			+ " SECTION=" + stats.sections + " CHUNK=" + stats.chunks + " maxLevel=" + stats.maxLevel);

		/// Exactly one ROOT for every document.
		assertTrue("[" + label + "] expected exactly one ROOT, got " + stats.roots, stats.roots == 1);

		/// parentId links: every non-root node's parent must exist in the node set.
		int leafWithOffsets = 0;
		int leafWithContent = 0;
		int interiorWithSummary = 0;
		int interiorCount = 0;
		List<String> interiorSummaryReport = new ArrayList<>();
		for(BaseRecord n : nodes) {
			PageIndexNodeEnumType nt = n.getEnum(FieldNames.FIELD_NODE_TYPE);
			long pid = (n.get(FieldNames.FIELD_PARENT_ID) != null ? (long) n.get(FieldNames.FIELD_PARENT_ID) : 0L);
			if(nt == PageIndexNodeEnumType.ROOT) {
				continue;
			}
			assertTrue("[" + label + "] non-root node has no parentId", pid != 0L);
			assertTrue("[" + label + "] parentId " + pid + " does not resolve to a node in the set", ids.contains(pid));

			if(nt == PageIndexNodeEnumType.CHUNK) {
				int so = n.get(FieldNames.FIELD_START_OFFSET);
				int eo = n.get(FieldNames.FIELD_END_OFFSET);
				String content = n.get(FieldNames.FIELD_CONTENT);
				if(eo > so) {
					leafWithOffsets++;
				}
				if(content != null && content.trim().length() > 0) {
					leafWithContent++;
				}
			}
		}

		/// Interior (ROOT + SECTION) nodes must carry a non-empty summary.
		for(BaseRecord n : nodes) {
			PageIndexNodeEnumType nt = n.getEnum(FieldNames.FIELD_NODE_TYPE);
			if(nt == PageIndexNodeEnumType.CHUNK) {
				continue;
			}
			interiorCount++;
			String summary = n.get(FieldNames.FIELD_SUMMARY);
			if(summary != null && summary.trim().length() > 0) {
				interiorWithSummary++;
			}
			String title = n.get(FieldNames.FIELD_TITLE);
			String cls = classifySummary(summary, title);
			String snip = (summary == null ? "(null)" : summary.substring(0, Math.min(160, summary.length())).replaceAll("\\s+", " "));
			interiorSummaryReport.add("    [" + nt + "] title=\"" + title + "\" summaryLen=" + (summary == null ? 0 : summary.length())
				+ " class=" + cls + " :: " + snip);
		}

		logger.info("[" + label + "] leaves(CHUNK): total=" + stats.chunks + " withOffsets(end>start)=" + leafWithOffsets
			+ " withNonEmptyContent=" + leafWithContent);
		logger.info("[" + label + "] interior nodes=" + interiorCount + " withNonEmptySummary=" + interiorWithSummary);
		logger.info("[" + label + "] SUMMARIZATION MODE: " + (summarizationLive ? "LLM (Ollama Chat, verified live in STEP0)"
			: "FALLBACK excerpt/aggregate (LLM path NOT exercised) -- " + summarizationFinding));

		/// Diagnostic: localize any retrieve() gap by mirroring PageIndexUtil.loadRoots (nodeType="ROOT"
		/// filter) and loadChildren (by parentId). Informative logging only; not an assertion.
		try {
			Query rootQ = QueryUtil.createQuery(ModelNames.MODEL_PAGE_INDEX_NODE, FieldNames.FIELD_SOURCE_REFERENCE, doc.copyRecord(new String[] { FieldNames.FIELD_ID }));
			rootQ.field(FieldNames.FIELD_SOURCE_REFERENCE_TYPE, doc.getSchema());
			rootQ.field(FieldNames.FIELD_ORGANIZATION_ID, orgId);
			rootQ.field(FieldNames.FIELD_NODE_TYPE, PageIndexNodeEnumType.ROOT.toString());
			int rootByFilter = IOSystem.getActiveContext().getSearch().count(rootQ);
			long rootId = 0L;
			for(BaseRecord n : nodes) {
				if(n.getEnum(FieldNames.FIELD_NODE_TYPE) == PageIndexNodeEnumType.ROOT) {
					rootId = n.get(FieldNames.FIELD_ID);
				}
			}
			int childrenOfRoot = 0;
			if(rootId > 0L) {
				Query childQ = QueryUtil.createQuery(ModelNames.MODEL_PAGE_INDEX_NODE, FieldNames.FIELD_PARENT_ID, rootId);
				childQ.field(FieldNames.FIELD_ORGANIZATION_ID, orgId);
				childrenOfRoot = IOSystem.getActiveContext().getSearch().count(childQ);
			}
			logger.info("[" + label + "][DIAG] loadRoots(nodeType=\"ROOT\") count=" + rootByFilter
				+ " ; rootId=" + rootId + " ; loadChildren(parentId=rootId) count=" + childrenOfRoot);

			/// Full BFS from root using parentId queries (mirrors descend's traversal) — counts reachable
			/// nodes and CHUNK leaves so we can see exactly where retrieve()'s walk terminates.
			if(rootId > 0L) {
				int reachable = 0;
				int reachableChunks = 0;
				List<Long> frontier = new ArrayList<>();
				frontier.add(rootId);
				int depth = 0;
				while(!frontier.isEmpty() && depth < 12) {
					List<Long> next = new ArrayList<>();
					for(Long pid : frontier) {
						Query cq = QueryUtil.createQuery(ModelNames.MODEL_PAGE_INDEX_NODE, FieldNames.FIELD_PARENT_ID, pid);
						cq.field(FieldNames.FIELD_ORGANIZATION_ID, orgId);
						cq.setRequest(new String[] { FieldNames.FIELD_ID, FieldNames.FIELD_NODE_TYPE });
						cq.setRequestRange(0, 20000);
						QueryResult cr = IOSystem.getActiveContext().getSearch().find(cq);
						for(BaseRecord c : cr.getResults()) {
							reachable++;
							if(c.getEnum(FieldNames.FIELD_NODE_TYPE) == PageIndexNodeEnumType.CHUNK) {
								reachableChunks++;
							}
							next.add((long) c.get(FieldNames.FIELD_ID));
						}
					}
					frontier = next;
					depth++;
				}
				logger.info("[" + label + "][DIAG] BFS-from-root reachable nodes=" + reachable
					+ " reachableChunks=" + reachableChunks + " maxDepthWalked=" + depth);
			}
		}
		catch(Exception e) {
			logger.warn("[" + label + "][DIAG] retrieve-localization probe failed: " + e.getMessage());
		}
		for(String line : interiorSummaryReport) {
			logger.info("[" + label + "] summary" + System.lineSeparator() + line);
		}

		/// Assertions: leaves carry offsets + content; interior nodes carry summaries.
		assertTrue("[" + label + "] no CHUNK leaf carried a positive offset range", leafWithOffsets > 0);
		assertTrue("[" + label + "] not all CHUNK leaves carried content (" + leafWithContent + "/" + stats.chunks + ")",
			leafWithContent == stats.chunks);
		assertTrue("[" + label + "] not all interior nodes carried a summary (" + interiorWithSummary + "/" + interiorCount + ")",
			interiorWithSummary == interiorCount);

		return stats;
	}

	/// Heuristic classification for honesty reporting only (not an assertion): the excerpt fallback is
	/// exactly SUMMARY_CHAR_THRESHOLD (800) chars and begins with the node's aggregated content (title
	/// first); a genuine LLM description is shorter and does not start verbatim with the title.
	private String classifySummary(String summary, String title) {
		if(summary == null || summary.trim().length() == 0) {
			return "EMPTY";
		}
		if(summary.length() == PageIndexUtil.SUMMARY_CHAR_THRESHOLD) {
			return "FALLBACK-EXCERPT? (len==threshold 800)";
		}
		if(title != null && title.trim().length() > 0 && summary.startsWith(title.trim())) {
			return "VERBATIM/UNDER-THRESHOLD (aggregated stored raw)";
		}
		return "LLM-SUMMARY (likely)";
	}

	private void reportRetrieval(List<BaseRecord> hits, String question) {
		logger.info("[RETRIEVE] q=\"" + question + "\" returned " + hits.size() + " leaf CHUNK node(s):");
		int i = 0;
		for(BaseRecord h : hits) {
			Object score = h.get(FieldNames.FIELD_SCORE);
			String content = h.get(FieldNames.FIELD_CONTENT);
			String snip = (content == null ? "(null)" : content.substring(0, Math.min(180, content.length())).replaceAll("\\s+", " "));
			logger.info("    #" + (i++) + " score=" + score + " :: " + snip);
		}
	}

	private static class PageIndexStats {
		int roots = 0;
		int sections = 0;
		int chunks = 0;
		int maxLevel = 0;
	}

	private String buildMarkdownDoc() {
		StringBuilder sb = new StringBuilder();
		sb.append("# Kestrel Deep Research Station\n\n");
		sb.append("Kestrel is a manned deep-ocean research station anchored to the floor of the Aleutian Trench. ")
			.append("This overview describes its power generation, the marine biology laboratory, the crew rotation ")
			.append("schedule, and the emergency protocols that keep the station operational at extreme depth. ")
			.append("Each section can be read independently by visiting engineers and relief crew.\n\n");

		sb.append("## Power Systems\n\n");
		sb.append("Kestrel's primary electricity is produced by a closed-loop geothermal turbine that draws heat from a ")
			.append("nearby magma vent through an armored heat exchanger. The turbine spins a pair of redundant generators ")
			.append("rated at four megawatts each, and the hot brine is returned to the vent field after passing through the ")
			.append("desalination stack. Because the vent temperature fluctuates, an automated governor throttles the working ")
			.append("fluid to hold output steady. If the geothermal loop is taken offline for maintenance, a bank of lithium ")
			.append("titanate batteries carries critical loads for up to eighteen hours, and a sealed diesel generator provides ")
			.append("a final backup for the life-support scrubbers and the ballast pumps. All three sources feed a common ")
			.append("direct-current bus that is monitored continuously from the control cupola.\n\n");

		sb.append("## Marine Biology Laboratory\n\n");
		sb.append("The wet lab occupies the lowest pressure module and specializes in the study of bioluminescent cephalopods ")
			.append("that congregate around the vent field. Specimens are captured with a soft-actuator manipulator arm and held ")
			.append("in chilled pressure aquaria that mimic the ambient conditions of the trench. Researchers catalogue the ")
			.append("light-organ chemistry of each animal and sequence the symbiotic bacteria responsible for the glow. The lab ")
			.append("also maintains a long-term sediment core archive used to reconstruct the history of chemosynthetic ")
			.append("communities. Data collected here is transmitted to the surface tender twice per day over an acoustic modem.\n\n");

		sb.append("## Crew and Rotations\n\n");
		sb.append("Kestrel is home to twelve permanent crew: a station chief, two power engineers, three biologists, two ")
			.append("medics, a systems technician, and three general operators. Crew serve ninety-day rotations, after which a ")
			.append("relief team arrives aboard the surface tender and a saturation-diving transfer bell. Overlap between the ")
			.append("outgoing and incoming teams lasts three days to hand over ongoing experiments and maintenance logs. Morale ")
			.append("is managed with a strict day-night lighting cycle, a shared galley, and scheduled contact with families ")
			.append("through the acoustic link.\n\n");

		sb.append("## Emergency Protocols\n\n");
		sb.append("If the hull integrity monitor detects a breach, the affected module is automatically isolated by fast-acting ")
			.append("pressure doors and the crew musters at the escape trunk. Two free-ascent evacuation pods are kept pressurized ")
			.append("at all times; each carries six people and enough scrubber capacity for a slow, staged ascent to avoid ")
			.append("decompression injury. Fire is handled by flooding the affected space with an inert gas mixture rather than ")
			.append("water, because seawater intrusion at depth is more dangerous than the fire itself. Every drill is logged and ")
			.append("reviewed by the station chief and the surface operations director.\n\n");

		return sb.toString();
	}
}
