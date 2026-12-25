package org.cote.accountmanager.objects.tests;

import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;

import org.junit.Test;

/// Gate-coverage INVENTORY for the deployment service switches (scratch/service-switches/plan.md, Tests). A fixed,
/// hand-maintained list of every gated entry point; for each one this test locates the method in the SOURCE file,
/// extracts its body by brace matching, and fails if
///   (a) the method can no longer be found (renamed/moved - update the list deliberately), or
///   (b) the body no longer contains its gate token (someone removed the check), or
///   (c) an ordering anchor is out of place: `before` must appear ahead of the gate (the existence / authorization
///       check the gate must follow) and `after` must appear behind it (the work the gate must precede).
///
/// It is a static guard against regressions, NOT evidence the gates behave correctly - the behaviour is exercised by
/// TestServiceDisabledGates / TestServiceSwitchRest (Service7), TestPbServiceGate / TestChapBookServiceGate /
/// TestEmbeddingSwitch / TestTaskQueueServiceGate / TestServiceSwitch (Objects7) and TestIsoRunServiceGate (ISO).
/// Sources are read relative to this module's working directory (Maven runs tests in AccountManagerService7/).
public class TestServiceGateInventory {

	private static final String O7 = "../AccountManagerObjects7/src/main/java/org/cote/accountmanager/";
	private static final String S7 = "src/main/java/org/cote/";
	private static final String ISO = "../AccountManagerISO42001/src/main/java/org/cote/accountmanager/iso42001/";
	private static final String C7 = "../AccountManagerConsole7/src/main/java/org/cote/accountmanager/console/";

	private static final class Entry {
		final String file, decl, gate, before, after;
		Entry(String file, String decl, String gate, String before, String after) {
			this.file = file; this.decl = decl; this.gate = gate; this.before = before; this.after = after;
		}
		@Override public String toString() { return file.substring(file.lastIndexOf('/') + 1) + " :: " + decl; }
	}

	private static Entry e(String file, String decl, String gate, String before, String after) {
		return new Entry(file, decl, gate, before, after);
	}

	private static final String REQ = "requireEnabled(";
	private static final String SVC = "requireService(";
	private static final String PBF = O7 + "olio/picturebook/PbServiceFacade.java";
	/// LLM two-tier gates (tier 1 /System llm + tier 2 the chatConfig connection's enabled flag).
	private static final String LLM = "requireLlmEnabled(";
	private static final String LLMOPT = "requireLlmEnabledIfConfigured(";
	private static final String SVCF = "requireServiceFor(";
	private static final String LLMN = "requireLlmServiceByName(";

	private static final List<Entry> INVENTORY = List.of(
		/// ── Objects7 core ──
		e(O7 + "util/VectorUtil.java", "public List<BaseRecord> createVectorStore(BaseRecord model, ChunkEnumType chunkType, int chunkSize)",
			"isEnabled(ServerConfigUtil.SERVER_EMBEDDING)", null, "deleteVectorStore(model)"),
		e(O7 + "util/VectorUtil.java", "public List<BaseRecord> createVectorStore(BaseRecord model, String content, ChunkEnumType chunkType, int chunkSize)",
			"isEnabled(ServerConfigUtil.SERVER_EMBEDDING)", null, "generateEmbeddings("),
		e(O7 + "util/VectorUtil.java", "private List<BaseRecord> findByEmbedding(", "isEnabled(ServerConfigUtil.SERVER_EMBEDDING)", null, null),
		e(O7 + "client/AccessPoint.java", "public boolean vectorize(", "ServiceDisabledException", "canUpdate(", "createVectorStore("),
		e(O7 + "client/AccessPoint.java", "public boolean checkServiceAdmission(", REQ, "canRead(", null),
		e(O7 + "olio/llm/ChatUtil.java", "public static ChatAdmission admitChatRequest(", LLM, "\"[stop]\".equals(message)", null),
		e(O7 + "io/SystemTaskQueue.java", "public void execute()", "refusedService(task, remotePoll)", "activateTasks()", "OlioTaskAgent.evaluateTaskResponse("),
		e(O7 + "olio/picturebook/PictureBookUtil.java", "public static BaseRecord checkExtractAdmission(", REQ, "findWork(", null),
		e(O7 + "olio/picturebook/PictureBookUtil.java", "public static BaseRecord regenerateBlurb(", LLM, "authorizeSceneAccess(", null),
		e(O7 + "olio/picturebook/ChapBookUtil.java", "public static void checkCreateAdmission(", LLMOPT, "loadPoem(", null),
		e(O7 + "olio/picturebook/ChapBookUtil.java", "public static void analyzePoemTheme(", LLM, null, "analyzeThemeMoodKeywords("),
		e(O7 + "olio/picturebook/ChapBookUtil.java", "public static String analyzeSceneTheme(", LLM, null, "analyzeThemeMoodKeywords("),
		e(O7 + "olio/picturebook/ChapBookUtil.java", "private static ChapBookRenderSummary renderChapBookSummary(", LLMOPT, null, "listScenes("),
		e(O7 + "olio/picturebook/ChapBookUtil.java", "\tstatic SceneRenderResult renderChapBookScene(", LLMOPT, null, null),
		e(O7 + "olio/picturebook/ChapBookUtil.java", "public static PromptWriteResult regenerateSceneLandscapePromptResult(", LLM, null, null),
		e(O7 + "mcp/server/Am7ToolProvider.java", "private McpJsonRpc.ToolResult vectorSearch(", "serviceDisabled(ServerConfigUtil.SERVER_EMBEDDING)", null, "vu.find("),
		e(O7 + "mcp/server/Am7ToolProvider.java", "private McpJsonRpc.ToolResult pageIndexSearch(", "serviceDisabled(", null, null),
		/// ── PbServiceFacade (each after its book / update / existence checks, before ensureWorkflow / submit) ──
		e(PBF, "public static Map<String, Object> listModelsForTask(", SVC, "Unknown model task", "SwarmModelInventory.forServer("),
		e(PBF, "public static Map<String, Object> requestRegenerate(", SVCF, "requireNodeOfBook(", null),
		e(PBF, "\tstatic Map<String, Object> requestRenderPlanScene(BaseRecord user, String bookObjectId, String sceneObjectId,\n\t\t\torg.cote.accountmanager.olio.sd.SDUtil sdu, String chatConfigName, Integer variants) {", SVC, "requireRenderableStyle(", "executePlanScene("),
		e(PBF, "String sdApiType, String sdServer, boolean force, String chatConfigName, Integer variants) {", SVCF, "requireRenderableStyle(", "ensureWorkflow("),
		e(PBF, "public static Map<String, Object> requestRegenerateBackground(", SVC, "requireRenderableStyle(", "ensureWorkflow("),
		e(PBF, "\t\t\tString sdServer, String chatConfigName, Integer variants) {",
			SVCF, "requireRenderableStyle(", "ensureWorkflow("),
		e(PBF, "\tstatic Map<String, Object> requestChapBookPageRender(", SVC, null, "requireChapBookWorkflow("),
		e(PBF, "\tstatic Map<String, Object> requestChapBookRenderAll(", SVC, null, "requireChapBookWorkflow("),
		e(PBF, "public static Map<String, Object> resumeRun(", SVCF, "requireRunOfBook(", "PbRenderJobUtil.resume("),
		e(PBF, "public static Map<String, Object> testNode(", SVCF, "requireNodeOfBook(", "executeNode("),
		e(PBF, "public static Map<String, Object> describeLocation(", LLMN, "requireBookUpdate(", "PbLocationUtil.describeLocation("),
		e(PBF, "public static Map<String, Object> requestLocationRender(", SVC, "requireLocationSubject(", "ensureWorkflow("),
		e(PBF, "static Map<String, Object> renderLocation(", SVC, "requireLocationSubject(", "ensureWorkflow("),
		e(PBF, "public static Map<String, Object> proposeLocations(", LLMN, "requireBookUpdate(", "PbLocationUtil.proposeLocations("),
		e(PBF, "public static Map<String, Object> requestProposeLocations(", LLMN, "requireBookUpdate(", "submitProposeLocations("),
		e(PBF, "public static Map<String, Object> composeScene(BaseRecord user, String bookObjectId, String sceneObjectId,\n\t\t\tString chatConfigName, boolean force, String dataPath) {", SVCF, "requireSceneOfBook(", "composeSceneMigratedFirst("),
		e(PBF, "public static Map<String, Object> createFromScenesAndCompose(", LLMN, "findWork(", "PictureBookUtil.createFromScenes("),
		e(PBF, "public static Map<String, Object> createAlternate(", LLMN, "requireBookUpdate(", "PbWardrobeUtil.createAlternate("),
		e(PBF, "public static Map<String, Object> requestApparelReference(", SVC, null, "submitApparelReference("),
		e(PBF, "public static Map<String, Object> createCover(", SVCF, "resolveChatConfig(", "PbCoverUtil.getCreate("),
		e(PBF, "public static Map<String, Object> requestCoverRender(", SVC, "requireCover(", "ensureWorkflow("),
		e(PBF, "static Map<String, Object> renderCover(", SVC, "requireCover(", null),
		/// ── LLM tier 2 (2026-12-24): the chatConfig in use, after resolution, before the call / submit ──
		e(O7 + "olio/llm/ChatUtil.java", "public static BaseRecord requireLlmEnabled(", "requireEnabled(ServerConfigUtil.SERVER_LLM)", null, "requireLlmConnectionEnabled("),
		e(O7 + "olio/llm/ChatUtil.java", "public static BaseRecord requireLlmConnectionEnabled(", "isConnectionEnabled(", "loadConnectionSwitch(", null),
		e(O7 + "olio/llm/ChatUtil.java", "public static BaseRecord createSummary(BaseRecord user, BaseRecord chatConfig, BaseRecord promptTemplate, BaseRecord promptConfig, BaseRecord ref, ChunkEnumType chunkType, int chunkCount, boolean recreate, boolean remote, SummarizeProgress progress)", LLM, null, "getNote("),
		e(O7 + "olio/picturebook/PictureBookUtil.java", "public static BaseRecord checkExtractLlmAdmission(", LLM, "checkExtractAdmission(", null),
		e(O7 + "olio/picturebook/PbServiceFacade.java", "public static Map<String, Object> requestCompose(BaseRecord user, String bookObjectId, boolean quickStart, boolean force,\n\t\t\tString chatConfigName, String sdApiType, String sdServer, String dataPath) {", LLMN, "requireBookUpdate(", "submitCompose("),
		e(O7 + "io/SystemTaskQueue.java", "public static String refusedService(", "requireTaskLlmConnectionEnabled(", "isEnabled(s)", null),
		e(O7 + "util/PageIndexUtil.java", "public static void requireBuildLlmAdmission(", LLMOPT, null, null),
		e(O7 + "olio/illustration/SwarmModelInventory.java", "public static ModelInventory forServer(", "isEnabled(ServerConfigUtil.SERVER_SD)", null, "listModelsOrNull("),
		e(C7 + "actions/OlioAction.java", "private boolean llmOn(", LLM, "serviceOn(", null),
		e(S7 + "rest/services/ChatService.java", "public Response retrySummarize(", LLM, "Context object not found in session", "autoSummarize("),
		e(S7 + "rest/services/ChatService.java", "private boolean autoSummarize(BaseRecord user, BaseRecord chatReq, BaseRecord contextObj, boolean recreate)", "isLlmEnabled(", "chatConfig not available on session", "runAsync("),
		e(S7 + "rest/services/VectorService.java", "public Response summarize(", LLM, "if(frec != null)", "ChatUtil.createSummary("),
		e(S7 + "rest/services/PageIndexService.java", "public Response build(", "requireBuildLlmAdmission(", "checkServiceAdmission(", "AsyncJobRegistry.submit("),
		/// ── ISO42001 ──
		e(ISO + "service/ISO42001ServiceFacade.java", "public static BaseRecord runFromConfig(", LLM, "BiasModuleRegistry.resolve(", "new TestRunner("),
		/// ── Console7 ──
		e(C7 + "actions/OlioAction.java", "private boolean serviceOn(", "ServerConfigUtil.isEnabled(", null, null),
		/// ── Service7 transport ──
		e(S7 + "rest/services/ChatService.java", "public Response chat(String json, @Context HttpServletRequest request)", "admitChatRequest(", null, "getChatTrack().add("),
		e(S7 + "rest/services/ChatService.java", "public Response generateScene(", LLM, "Both characters must be set", "ChatUtil.getChat("),
		e(S7 + "rest/services/ChatService.java", "public Response chain(", LLM, null, "AsyncJobRegistry.submit("),
		e(S7 + "rest/services/ChatService.java", "public Response retrySummarize(", REQ, "Context object not found in session", "autoSummarize("),
		e(S7 + "rest/services/ChatService.java", "private boolean autoSummarize(BaseRecord user, BaseRecord chatReq, BaseRecord contextObj, boolean recreate)", "isEnabled(ServerConfigUtil.SERVER_EMBEDDING)", null, "runAsync("),
		e(S7 + "rest/services/FaceService.java", "public Response analyzeFace(String json", REQ, null, null),
		e(S7 + "rest/services/TagService.java", "private ImageTagResponse getTagResponse(", REQ, "getFullData(", "getCreateThumbnail("),
		e(S7 + "rest/services/VoiceService.java", "public Response synthesizeVoice(", REQ, "find(user, q)", "synthesized.add("),
		e(S7 + "rest/services/VoiceService.java", "public Response speechToText(", REQ, "textToSpeech.contains(uid)", "textToSpeech.add("),
		e(S7 + "rest/services/VectorService.java", "public Response vectorReference(", REQ, "status(404)", "getVectorUtil()"),
		e(S7 + "rest/services/VectorService.java", "public Response summarize(", REQ, "if(frec != null)", "ChatUtil.createSummary("),
		e(S7 + "rest/services/VectorService.java", "public Response vectorize(", "catch(ServiceDisabledException e)", null, null),
		e(S7 + "rest/services/PageIndexService.java", "public Response build(", "checkServiceAdmission(", null, null),
		e(S7 + "rest/services/PageIndexService.java", "public Response retrieve(", "checkServiceAdmission(", null, "pageIndexRetrieve("),
		e(S7 + "rest/services/MemoryService.java", "public Response searchMemories(", REQ, null, null),
		e(S7 + "rest/services/MemoryService.java", "public Response forceExtractMemories(", LLM, "No conversation session found", "ChatUtil.getChat("),
		e(S7 + "rest/services/MemoryService.java", "public Response searchGossipMemories(", REQ, null, null),
		e(S7 + "rest/services/GameService.java", "public Response chat(", LLM, "Character not found", "GameUtil.chat("),
		e(S7 + "rest/services/GameService.java", "public Response concludeChat(", LLM, "Target not found", "GameUtil.concludeChat("),
		e(S7 + "rest/services/OlioService.java", "public Response listSDModels(", REQ, null, "new SDUtil("),
		e(S7 + "rest/services/OlioService.java", "public Response listSDLoras(", REQ, null, "new SDUtil("),
		e(S7 + "rest/services/OlioService.java", "public Response reimageWithConfig(", REQ, "status(404)", "applyWithoutBook("),
		e(S7 + "rest/services/OlioService.java", "public Response reimageApparel(", REQ, "status(404)", "applyWithoutBook("),
		e(S7 + "rest/services/OlioService.java", "public Response reimageLandscape(", REQ, "status(404)", "applyWithoutBook("),
		e(S7 + "rest/services/OlioService.java", "public Response reimageAnimal(", REQ, "status(404)", "applyWithoutBook("),
		e(S7 + "rest/services/PictureBookService.java", "public Response extractScenesOnly(", "checkExtractLlmAdmission(", "parseParams(", "clearExtractCheckpoint("),
		e(S7 + "rest/services/PictureBookService.java", "public Response extractRetryFailed(", "checkExtractLlmAdmission(", "parseParams(", "AsyncJobRegistry"),
		e(S7 + "rest/services/PictureBookService.java", "public Response extractChunked(", "checkExtractLlmAdmission(", "parseParams(", "PictureBookUtil.extractChunked("),
		e(S7 + "rest/services/ChapBookService.java", "public Response createChapBook(", "checkCreateAdmission(", "resolveDefaultChatConfig(", "AsyncJobRegistry"),
		e(S7 + "sockets/WebSocketService.java", "private void handleChainRequest(", LLM, "chatConfigObjectId", "runAsync("),
		e(S7 + "sockets/WebSocketService.java", "public void handleAudioStream(", "isEnabled(ServerConfigUtil.SERVER_VOICE_STT)", null, "getServerSTTUrl(")
	);

	/// The method body (from the declaration through its matching closing brace), or null if not found.
	static String body(String src, String decl) {
		int d = src.indexOf(decl);
		if(d < 0) {
			return null;
		}
		int open = src.indexOf('{', d + decl.length() - (decl.endsWith("{") ? 1 : 0));
		if(open < 0) {
			return null;
		}
		int depth = 0;
		boolean inStr = false, inChar = false, lineComment = false, blockComment = false;
		for(int i = open; i < src.length(); i++) {
			char c = src.charAt(i);
			char n = (i + 1 < src.length() ? src.charAt(i + 1) : '\0');
			if(lineComment) { if(c == '\n') lineComment = false; continue; }
			if(blockComment) { if(c == '*' && n == '/') { blockComment = false; i++; } continue; }
			if(inStr) { if(c == '\\') { i++; } else if(c == '"') inStr = false; continue; }
			if(inChar) { if(c == '\\') { i++; } else if(c == '\'') inChar = false; continue; }
			if(c == '/' && n == '/') { lineComment = true; i++; continue; }
			if(c == '/' && n == '*') { blockComment = true; i++; continue; }
			if(c == '"') { inStr = true; continue; }
			if(c == '\'') { inChar = true; continue; }
			if(c == '{') depth++;
			else if(c == '}') {
				depth--;
				if(depth == 0) {
					return src.substring(d, i + 1);
				}
			}
		}
		return null;
	}

	/// Index of `token` in code, ignoring `///`/`//` comment lines so a comment mentioning a call cannot satisfy it.
	static int codeIndexOf(String body, String token, int from) {
		int idx = body.indexOf(token, from);
		while(idx >= 0) {
			int ls = body.lastIndexOf('\n', idx) + 1;
			String line = body.substring(ls, idx).trim();
			if(!line.startsWith("//")) {
				return idx;
			}
			idx = body.indexOf(token, idx + 1);
		}
		return -1;
	}

	@Test
	public void TestEveryListedEntryStillCarriesItsGateInOrder() throws IOException {
		List<String> problems = new ArrayList<>();
		for(Entry en : INVENTORY) {
			Path p = Paths.get(en.file);
			if(!Files.exists(p)) {
				problems.add(en + ": source file not found at " + p.toAbsolutePath());
				continue;
			}
			String src = Files.readString(p, StandardCharsets.UTF_8).replace("\r\n", "\n");
			String b = body(src, en.decl);
			if(b == null) {
				problems.add(en + ": method not found (renamed or moved? update the inventory deliberately)");
				continue;
			}
			int g = codeIndexOf(b, en.gate, 0);
			if(g < 0) {
				problems.add(en + ": gate '" + en.gate + "' is MISSING from the method body");
				continue;
			}
			if(en.before != null) {
				int bi = codeIndexOf(b, en.before, 0);
				if(bi < 0) {
					problems.add(en + ": ordering anchor (before) '" + en.before + "' not found");
				}
				else if(bi > g) {
					problems.add(en + ": gate runs BEFORE '" + en.before + "' (the check it must follow)");
				}
			}
			if(en.after != null) {
				int ai = codeIndexOf(b, en.after, g);
				int firstAi = codeIndexOf(b, en.after, 0);
				if(firstAi < 0) {
					problems.add(en + ": ordering anchor (after) '" + en.after + "' not found");
				}
				else if(ai < 0 || firstAi < g) {
					problems.add(en + ": '" + en.after + "' is reached BEFORE the gate (the work it must precede)");
				}
			}
		}
		if(!problems.isEmpty()) {
			fail("Service-gate inventory: " + problems.size() + " problem(s) of " + INVENTORY.size() + " entries\n  " + String.join("\n  ", problems));
		}
		assertTrue(INVENTORY.size() >= 70);
	}

	/// The scanner itself must be able to fail: a body without the gate, and a gate behind its anchor, are reported.
	@Test
	public void TestScannerDetectsMissingAndMisorderedGates() {
		String src = "class X {\n\tpublic void a() {\n\t\t/// requireEnabled( in a comment does not count\n\t\tdoWork();\n\t}\n"
			+ "\tpublic void b() {\n\t\trequireEnabled(\"sd\");\n\t\tfind();\n\t}\n}\n";
		String a = body(src, "public void a()");
		assertTrue(a != null && codeIndexOf(a, REQ, 0) < 0);
		String b = body(src, "public void b()");
		assertTrue(b != null && codeIndexOf(b, REQ, 0) < codeIndexOf(b, "find(", 0));
	}
}
