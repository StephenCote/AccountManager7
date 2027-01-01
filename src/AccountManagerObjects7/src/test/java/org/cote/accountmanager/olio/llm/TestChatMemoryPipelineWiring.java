package org.cote.accountmanager.olio.llm;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import org.cote.accountmanager.factory.Factory;
import org.cote.accountmanager.io.IOSystem;
import org.cote.accountmanager.io.ParameterList;
import org.cote.accountmanager.olio.llm.workflow.ChatWorkflowUtil;
import org.cote.accountmanager.olio.schema.OlioModelNames;
import org.cote.accountmanager.olio.llm.workflow.InstanceState;
import org.cote.accountmanager.io.OrganizationContext;
import org.cote.accountmanager.objects.tests.BaseTest;
import org.cote.accountmanager.objects.tests.olio.OlioTestUtil;
import org.cote.accountmanager.record.BaseRecord;
import org.cote.accountmanager.schema.FieldNames;
import org.junit.Test;

/// MemoryKeyframeDecouplingPlan §3 — in-process integration test that
/// verifies the memory-extraction trigger / state-machine wiring without making
/// any LLM calls. Lives in the same package as Chat so it can call the
/// package-private `checkMemoryExtractionTrigger` directly and assert on the
/// pending-snapshot state.
///
/// The keyframe pipeline (and with it the keyframe half of the original
/// behavior matrix) was removed in Chat Workflow W2; what remains is the
/// memory.extract trigger:
///   extractMemories=false                     → does not fire
///   extractMemories=true, threshold reached   → fires on its own cadence
///   extractMemories=true, below threshold     → does not fire
public class TestChatMemoryPipelineWiring extends BaseTest {

	private static final String userRole = "user";
	private static final String assistantRole = "assistant";
	/// The memory.extract step key of the shipped workflows; its marker is state[extract].lastAt.
	private static final String EXTRACT_KEY = "extract";

	private OrganizationContext setupOrg() {
		OrganizationContext ctx = getTestOrganization("/Development/MemPipelineWiring");
		Factory mf = IOSystem.getActiveContext().getFactory();
		BaseRecord testUser = mf.getCreateUser(ctx.getAdminUser(), "memPipeWireUser",
			ctx.getOrganizationId());
		assertTrue("test user", testUser != null);
		return ctx;
	}

	private BaseRecord getTestUser(OrganizationContext ctx) {
		return IOSystem.getActiveContext().getFactory().getCreateUser(
			ctx.getAdminUser(), "memPipeWireUser", ctx.getOrganizationId());
	}

	/// Build a minimal chatConfig with the specified cadence settings.
	/// Persists it via the standard ChatUtil path so configureChat can
	/// re-read it normally.
	private BaseRecord makeConfig(BaseRecord testUser,
			boolean extractMemories, int memoryExtractionEvery) {
		return makeConfig(testUser, extractMemories, memoryExtractionEvery, true);
	}

	/// A charPerson in the user's ~/Characters. Memory extraction needs a (system, user) pair:
	/// since 2026-12-24 the trigger refuses to fire without one (NO_CHARACTER_PAIR).
	private BaseRecord makePerson(BaseRecord testUser, String first) {
		try {
			ParameterList plist = ParameterList.newParameterList(FieldNames.FIELD_PATH, "~/Characters");
			plist.parameter(FieldNames.FIELD_NAME, first);
			BaseRecord p = IOSystem.getActiveContext().getFactory().newInstance(OlioModelNames.MODEL_CHAR_PERSON, testUser, null, plist);
			p.set(FieldNames.FIELD_FIRST_NAME, first);
			BaseRecord created = IOSystem.getActiveContext().getAccessPoint().create(testUser, p);
			assertNotNull("create person " + first, created);
			return created;
		} catch (Exception e) {
			throw new RuntimeException("Failed to create person: " + e.getMessage(), e);
		}
	}

	private BaseRecord makeConfig(BaseRecord testUser,
			boolean extractMemories, int memoryExtractionEvery, boolean withPair) {
		String uniqueName = "MemWire-" + UUID.randomUUID().toString().substring(0, 8);
		BaseRecord cfg = ChatUtil.getCreateChatConfig(testUser, uniqueName);
		try {
			cfg.set("assist", false);
			cfg.set("prune", true);
			cfg.set("messageTrim", 20);
			if (withPair) {
				String sfx = UUID.randomUUID().toString().substring(0, 6);
				cfg.set("systemCharacter", makePerson(testUser, "MwSys" + sfx));
				cfg.set("userCharacter", makePerson(testUser, "MwUsr" + sfx));
			}
			IOSystem.getActiveContext().getAccessPoint().update(testUser, cfg);
		} catch (Exception e) {
			throw new RuntimeException("Failed to configure test chatConfig: " + e.getMessage(), e);
		}
		/// Chat Workflow: extractMemories / memoryExtractionEvery / memoryBudget are memory.extract / memory.recall
		/// step params, and the cadence marker is workflowInstance.state[extract].lastAt (no longer
		/// chatConfig.lastMemoryExtractionAt). Each config gets its params and a persisted conversation instance
		/// (fresh state, so the marker starts at 0); newChat binds both, the way the memory.extract step does.
		ChatMemoryParams mp = ChatMemoryParams.defaults();
		mp.setExtractEnabled(extractMemories);
		mp.set(ChatMemoryParams.P_EVERY, memoryExtractionEvery);
		mp.set(ChatMemoryParams.P_BUDGET, 0);  // disable retrieval — we're only testing triggers
		String oid = cfg.get(FieldNames.FIELD_OBJECT_ID);
		paramsByConfig.put(oid, mp);
		BaseRecord pcfg = ChatUtil.getCreatePromptConfig(testUser, "MemWirePrompt");
		assertNotNull("prompt config", pcfg);
		BaseRecord chatReq = ChatUtil.getCreateChatRequest(testUser, uniqueName + " session", cfg, pcfg);
		assertNotNull("chat request", chatReq);
		BaseRecord inst = ChatWorkflowUtil.getCreateInstance(testUser, chatReq, null);
		assertNotNull("workflow instance", inst);
		instanceByConfig.put(oid, (Long) inst.get(FieldNames.FIELD_ID));
		testUserByConfig.put(oid, testUser);
		return cfg;
	}

	private final Map<String, ChatMemoryParams> paramsByConfig = new ConcurrentHashMap<>();
	private final Map<String, Long> instanceByConfig = new ConcurrentHashMap<>();
	private final Map<String, BaseRecord> testUserByConfig = new ConcurrentHashMap<>();

	private BaseRecord readInstance(BaseRecord cfg) {
		String oid = cfg.get(FieldNames.FIELD_OBJECT_ID);
		Long id = instanceByConfig.get(oid);
		assertNotNull("an instance was created for " + oid, id);
		BaseRecord inst = ChatWorkflowUtil.findInstanceById(testUserByConfig.get(oid), id);
		assertNotNull("re-read workflow instance", inst);
		return inst;
	}

	/// Build a fake OpenAIRequest with `msgCount` alternating user/assistant
	/// messages — just enough structure for the trigger logic to count.
	private OpenAIRequest makeRequest(int msgCount) {
		OpenAIRequest req = new OpenAIRequest();
		req.setModel("test-model");
		List<OpenAIMessage> msgs = new ArrayList<>();
		for (int i = 0; i < msgCount; i++) {
			OpenAIMessage m = new OpenAIMessage();
			m.setRole(i % 2 == 0 ? userRole : assistantRole);
			m.setContent("msg-" + i + " content");
			msgs.add(m);
		}
		req.setMessages(msgs);
		return req;
	}

	private Chat newChat(BaseRecord testUser, BaseRecord cfg) {
		Chat chat = new Chat(testUser, cfg, null);
		ChatMemoryParams mp = paramsByConfig.get(cfg.get(FieldNames.FIELD_OBJECT_ID));
		assertNotNull("memory params recorded for the config", mp);
		chat.setMemoryParams(mp);
		/// Each Chat (each request) reads the persisted state at its start, as WorkflowEngine does for a turn.
		BaseRecord inst = readInstance(cfg);
		chat.setMemoryMarkerStore(new InstanceState(testUser, inst, ChatWorkflowUtil.parseObject(inst.get("state"))).markerStore(EXTRACT_KEY));
		/// Chat normally enters chatMode in continueChat; set it manually so
		/// the trigger gates (which check chatMode) don't short-circuit.
		chat.setChatMode(true);
		return chat;
	}

	// ── extractMemories=false ──────────────────────────────────────────

	@Test
	public void memoryDoesNotTriggerWhenDisabled() {
		OrganizationContext ctx = setupOrg();
		BaseRecord testUser = getTestUser(ctx);
		BaseRecord cfg = makeConfig(testUser, false, 5);
		Chat chat = newChat(testUser, cfg);

		assertEquals(5, chat.getMemoryExtractionEvery());

		/// Build a request big enough to trigger any cadence.
		OpenAIRequest req = makeRequest(20);
		chat.checkMemoryExtractionTrigger(req);

		assertFalse("memory must NOT fire when extractMemories=false", chat.hasPendingMemorySnapshot());
	}

	// ── extractMemories=true, threshold reached ────────────────────────

	@Test
	public void memoryFiresWhenEnabledAndThresholdReached() {
		OrganizationContext ctx = setupOrg();
		BaseRecord testUser = getTestUser(ctx);
		BaseRecord cfg = makeConfig(testUser, true, 5);
		Chat chat = newChat(testUser, cfg);

		assertEquals("memory every 5", 5, chat.getMemoryExtractionEvery());

		OpenAIRequest req = makeRequest(10);  // 10 - introOverhead(1) = 9 >= 5
		chat.checkMemoryExtractionTrigger(req);

		assertTrue("memory MUST fire when extractMemories=true and threshold reached",
			chat.hasPendingMemorySnapshot());
	}

	// ── a non-default cadence is honored ───────────────────────────────

	@Test
	public void memoryFiresOnItsConfiguredCadence() {
		OrganizationContext ctx = setupOrg();
		BaseRecord testUser = getTestUser(ctx);
		BaseRecord cfg = makeConfig(testUser, true, 3);
		Chat chat = newChat(testUser, cfg);

		assertEquals(3, chat.getMemoryExtractionEvery());

		OpenAIRequest req = makeRequest(8);  // 8 - intro(1) = 7 >= 3
		chat.checkMemoryExtractionTrigger(req);

		assertTrue("memory must fire on its own cadence", chat.hasPendingMemorySnapshot());
	}

	// ── memoryExtractionEvery is taken as-is ───────────────────────────

	@Test
	public void memoryExtractionEveryPreserved() {
		OrganizationContext ctx = setupOrg();
		BaseRecord testUser = getTestUser(ctx);
		BaseRecord cfg = makeConfig(testUser, true, 7);
		Chat chat = newChat(testUser, cfg);

		assertEquals("memoryExtractionEvery preserved as-is",
			7, chat.getMemoryExtractionEvery());
	}

	// ── Memory trigger below threshold doesn't fire ────────────────────

	@Test
	public void memoryDoesNotFireBelowThreshold() {
		OrganizationContext ctx = setupOrg();
		BaseRecord testUser = getTestUser(ctx);
		BaseRecord cfg = makeConfig(testUser, true, 5);
		Chat chat = newChat(testUser, cfg);

		/// 4 messages, intro=1, sinceLast=3, every=5 → no fire.
		OpenAIRequest req = makeRequest(4);
		chat.checkMemoryExtractionTrigger(req);
		assertFalse(chat.hasPendingMemorySnapshot());
	}

	// ── The cadence holds across requests (each request is its own Chat) ─

	@Test
	public void memoryCadenceAcrossRequests() {
		OrganizationContext ctx = setupOrg();
		BaseRecord testUser = getTestUser(ctx);
		/// memoryExtractionEvery=5: at msg=4, sinceLast=3 → does NOT fire (3 < 5).
		/// At msg=7, sinceLast=6 → fires (6 >= 5).
		BaseRecord cfg = makeConfig(testUser, true, 5);
		Chat chatA = newChat(testUser, cfg);

		OpenAIRequest req4 = makeRequest(4);
		chatA.checkMemoryExtractionTrigger(req4);
		assertFalse("memory does NOT fire at msg=4 with every=5", chatA.hasPendingMemorySnapshot());

		/// Fresh chat instance (each request is its own Chat), config reread.
		Chat chatB = newChat(testUser, ChatUtil.getCreateChatConfig(testUser,
			(String) cfg.get(FieldNames.FIELD_NAME)));
		OpenAIRequest req7 = makeRequest(7);
		chatB.checkMemoryExtractionTrigger(req7);
		assertTrue("memory fires at msg=7 with every=5", chatB.hasPendingMemorySnapshot());
	}

	// ── 2026-12-24: reasons + bounded retry ────────────────────────────

	/// workflowInstance.state[extract].lastAt, re-read uncached (0 when unset, as the old column defaulted).
	@SuppressWarnings("unchecked")
	private int persistedMarker(BaseRecord cfg) {
		Map<String, Object> st = ChatWorkflowUtil.parseObject(readInstance(cfg).get("state"));
		Object step = st.get(EXTRACT_KEY);
		Object v = (step instanceof Map) ? ((Map<String, Object>) step).get("lastAt") : null;
		return (v instanceof Number) ? ((Number) v).intValue() : 0;
	}

	/// No character pair: the trigger must not fire, must not move the marker, and must say why.
	@Test
	public void memoryDoesNotFireWithoutCharacterPairAndSaysWhy() {
		OrganizationContext ctx = setupOrg();
		BaseRecord testUser = getTestUser(ctx);
		BaseRecord cfg = makeConfig(testUser, true, 5, false);
		Chat chat = newChat(testUser, cfg);
		chat.checkMemoryExtractionTrigger(makeRequest(10));
		assertFalse("no pair -> no snapshot", chat.hasPendingMemorySnapshot());
		assertEquals("marker untouched", 0, persistedMarker(cfg));
		MemoryDiagnostics.Outcome o = MemoryDiagnostics.getLastOutcome(cfg.get(FieldNames.FIELD_OBJECT_ID));
		assertNotNull("an outcome must be recorded", o);
		assertEquals(MemoryDiagnostics.OUTCOME_SKIPPED, o.getOutcome());
		assertEquals(MemoryDiagnostics.NO_CHARACTER_PAIR, o.getReason());
	}

	/// extractMemories=true with memoryExtractionEvery=0 — the shipped generalChat/rpg default until
	/// 2026-12-24 — must be reported, not silently ignored.
	@Test
	public void cadenceZeroIsReported() {
		OrganizationContext ctx = setupOrg();
		BaseRecord testUser = getTestUser(ctx);
		BaseRecord cfg = makeConfig(testUser, true, 0);
		Chat chat = newChat(testUser, cfg);
		chat.checkMemoryExtractionTrigger(makeRequest(10));
		assertFalse(chat.hasPendingMemorySnapshot());
		MemoryDiagnostics.Outcome o = MemoryDiagnostics.getLastOutcome(cfg.get(FieldNames.FIELD_OBJECT_ID));
		assertNotNull(o);
		assertEquals(MemoryDiagnostics.CADENCE_ZERO, o.getReason());
	}

	/// Manual extraction (POST /rest/memory/extract) returned an empty list for every refusal, which read as
	/// "ran, found nothing". It now states the reason (MemoryService answers 409 {code, error} from it).
	/// None of these cases reach the LLM.
	@Test
	public void forceExtractStatesWhyNothingWasExtracted() {
		OrganizationContext ctx = setupOrg();
		BaseRecord testUser = getTestUser(ctx);

		BaseRecord noPair = makeConfig(testUser, true, 5, false);
		Chat c1 = newChat(testUser, noPair);
		assertTrue(c1.forceExtractMemories(makeRequest(10)).isEmpty());
		assertNotNull(c1.getLastForceExtractReason());
		assertEquals(MemoryDiagnostics.NO_CHARACTER_PAIR, c1.getLastForceExtractReason()[0]);
		assertEquals("the outcome is recorded for the memory panel", MemoryDiagnostics.NO_CHARACTER_PAIR,
			MemoryDiagnostics.getLastOutcome(noPair.get(FieldNames.FIELD_OBJECT_ID)).getReason());

		BaseRecord paired = makeConfig(testUser, true, 5);
		Chat c2 = newChat(testUser, paired);
		assertTrue(c2.forceExtractMemories(new OpenAIRequest()).isEmpty());
		assertEquals(MemoryDiagnostics.REASON_NO_SESSION, c2.getLastForceExtractReason()[0]);

		/// The manual path starts at the memory.extract marker (state[extract].lastAt, formerly lastKeyframeAt):
		/// a marker at the end of the session means there is nothing new to extract.
		BaseRecord pinst = readInstance(paired);
		assertTrue("fixture: set the extract marker to the session end",
			new InstanceState(testUser, pinst, ChatWorkflowUtil.parseObject(pinst.get("state"))).markerStore(EXTRACT_KEY).set(10));
		assertEquals("fixture: marker persisted", 10, persistedMarker(paired));
		Chat c3 = newChat(testUser, paired);
		assertTrue(c3.forceExtractMemories(makeRequest(10)).isEmpty());
		assertEquals(MemoryDiagnostics.REASON_NO_NEW_MESSAGES, c3.getLastForceExtractReason()[0]);
	}

	/// A launch skipped after the eager marker advance (here: another background task holds the
	/// chat's async-LLM slot) must roll the marker back so the window is retried — at most
	/// MAX_MEMORY_RETRIES times; the next skip abandons the window and leaves the marker advanced.
	@Test
	public void skippedLaunchRollsBackThenGivesUp() {
		OrganizationContext ctx = setupOrg();
		BaseRecord testUser = getTestUser(ctx);
		BaseRecord cfg = makeConfig(testUser, true, 5);
		String oid = cfg.get(FieldNames.FIELD_OBJECT_ID);
		String name = cfg.get(FieldNames.FIELD_NAME);
		/// Hold the per-chat async slot as if another background task were running.
		Chat holder = newChat(testUser, cfg);
		/// W2: the retry counter is keyed on the memory lock key (workflow instance + extract step), not the chatConfig objectId.
		String lockKey = holder.memoryLockKey();
		assertNotNull("lock key", lockKey);
		assertTrue("test must hold the async slot", holder.tryAcquireAsyncLLMSlot("episode"));
		try {
			for (int attempt = 1; attempt <= Chat.MAX_MEMORY_RETRIES; attempt++) {
				Chat chat = newChat(testUser, ChatUtil.getCreateChatConfig(testUser, name));
				OpenAIRequest req = makeRequest(10);
				chat.checkMemoryExtractionTrigger(req);
				assertTrue("attempt " + attempt + " must trigger", chat.hasPendingMemorySnapshot());
				assertEquals("eager advance", 10, persistedMarker(cfg));
				chat.flushPendingMemory(req);
				assertEquals("attempt " + attempt + " must roll the marker back", 0, persistedMarker(cfg));
				assertEquals(attempt, Chat.getMemoryRetryCount(lockKey));
				MemoryDiagnostics.Outcome o = MemoryDiagnostics.getLastOutcome(oid);
				assertEquals(MemoryDiagnostics.REASON_SLOT_BUSY, o.getReason());
				assertTrue("message must say it will retry: " + o.getMessage(), o.getMessage().contains("will retry"));
			}
			Chat chat = newChat(testUser, ChatUtil.getCreateChatConfig(testUser, name));
			OpenAIRequest req = makeRequest(10);
			chat.checkMemoryExtractionTrigger(req);
			chat.flushPendingMemory(req);
			assertEquals("after the cap the window is abandoned; marker stays advanced", 10, persistedMarker(cfg));
			assertEquals("retry counter resets after giving up", 0, Chat.getMemoryRetryCount(lockKey));
			assertEquals(MemoryDiagnostics.OUTCOME_GAVE_UP, MemoryDiagnostics.getLastOutcome(oid).getOutcome());
		} finally {
			holder.releaseAsyncLLMSlot();
		}
	}
}
