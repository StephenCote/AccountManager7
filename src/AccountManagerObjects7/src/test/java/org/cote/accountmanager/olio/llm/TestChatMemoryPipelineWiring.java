package org.cote.accountmanager.olio.llm;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.cote.accountmanager.factory.Factory;
import org.cote.accountmanager.io.IOSystem;
import org.cote.accountmanager.io.ParameterList;
import org.cote.accountmanager.io.Query;
import org.cote.accountmanager.io.QueryUtil;
import org.cote.accountmanager.olio.schema.OlioModelNames;
import org.cote.accountmanager.io.OrganizationContext;
import org.cote.accountmanager.objects.tests.BaseTest;
import org.cote.accountmanager.objects.tests.olio.OlioTestUtil;
import org.cote.accountmanager.record.BaseRecord;
import org.cote.accountmanager.schema.FieldNames;
import org.junit.Test;

/// MemoryKeyframeDecouplingPlan §3 — in-process integration test that
/// verifies the trigger / state-machine wiring without making any LLM
/// calls. Lives in the same package as Chat so it can call the
/// package-private `checkKeyframeTrigger` / `checkMemoryExtractionTrigger`
/// directly and assert on the pending-snapshot state.
///
/// Covers the 4 scenarios from the plan's behavior matrix:
///   keyframeEvery=0 + extractMemories=false   → neither pipeline fires
///   keyframeEvery=0 + extractMemories=true    → memory fires, keyframe does not
///   keyframeEvery=N + extractMemories=false   → keyframe fires, memory does not
///   keyframeEvery=N + extractMemories=true    → BOTH fire on their own cadences
public class TestChatMemoryPipelineWiring extends BaseTest {

	private static final String userRole = "user";
	private static final String assistantRole = "assistant";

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
	private BaseRecord makeConfig(BaseRecord testUser, int keyframeEvery,
			boolean extractMemories, int memoryExtractionEvery) {
		return makeConfig(testUser, keyframeEvery, extractMemories, memoryExtractionEvery, true);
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

	private BaseRecord makeConfig(BaseRecord testUser, int keyframeEvery,
			boolean extractMemories, int memoryExtractionEvery, boolean withPair) {
		String uniqueName = "MemWire-" + UUID.randomUUID().toString().substring(0, 8);
		BaseRecord cfg = ChatUtil.getCreateChatConfig(testUser, uniqueName);
		try {
			cfg.set("assist", false);
			cfg.set("prune", true);
			cfg.set("messageTrim", 20);
			cfg.set("keyframeEvery", keyframeEvery);
			cfg.set("extractMemories", extractMemories);
			cfg.set("memoryExtractionEvery", memoryExtractionEvery);
			cfg.set("memoryBudget", 0);  // disable retrieval — we're only testing triggers
			cfg.set("lastKeyframeAt", 0);
			cfg.set("lastMemoryExtractionAt", 0);
			if (withPair) {
				String sfx = UUID.randomUUID().toString().substring(0, 6);
				cfg.set("systemCharacter", makePerson(testUser, "MwSys" + sfx));
				cfg.set("userCharacter", makePerson(testUser, "MwUsr" + sfx));
			}
			IOSystem.getActiveContext().getAccessPoint().update(testUser, cfg);
		} catch (Exception e) {
			throw new RuntimeException("Failed to configure test chatConfig: " + e.getMessage(), e);
		}
		return cfg;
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
		/// Chat normally enters chatMode in continueChat; set it manually so
		/// the trigger gates (which check chatMode) don't short-circuit.
		chat.setChatMode(true);
		return chat;
	}

	// ── Scenario 1: keyframeEvery=0, extractMemories=false ─────────────

	@Test
	public void neitherPipelineTriggersWhenBothDisabled() {
		OrganizationContext ctx = setupOrg();
		BaseRecord testUser = getTestUser(ctx);
		BaseRecord cfg = makeConfig(testUser, 0, false, 5);
		Chat chat = newChat(testUser, cfg);

		assertEquals(0, chat.getKeyFrameEvery());
		assertEquals(5, chat.getMemoryExtractionEvery());

		/// Build a request big enough to trigger any cadence.
		OpenAIRequest req = makeRequest(20);
		chat.checkKeyframeTrigger(req);
		chat.checkMemoryExtractionTrigger(req);

		assertFalse("keyframe must NOT fire when keyframeEvery=0", chat.hasPendingKeyframeSnapshot());
		assertFalse("memory must NOT fire when extractMemories=false", chat.hasPendingMemorySnapshot());
	}

	// ── Scenario 2: keyframeEvery=0, extractMemories=true ──────────────

	@Test
	public void memoryFiresIndependentOfKeyframe() {
		OrganizationContext ctx = setupOrg();
		BaseRecord testUser = getTestUser(ctx);
		BaseRecord cfg = makeConfig(testUser, 0, true, 5);
		Chat chat = newChat(testUser, cfg);

		assertEquals("keyframe disabled", 0, chat.getKeyFrameEvery());
		assertEquals("memory every 5", 5, chat.getMemoryExtractionEvery());

		OpenAIRequest req = makeRequest(10);  // 10 - introOverhead(1) = 9 >= 5
		chat.checkKeyframeTrigger(req);
		chat.checkMemoryExtractionTrigger(req);

		assertFalse("keyframe still disabled", chat.hasPendingKeyframeSnapshot());
		assertTrue("memory MUST fire when extractMemories=true and threshold reached",
			chat.hasPendingMemorySnapshot());
	}

	// ── Scenario 3: keyframeEvery=N, extractMemories=false ─────────────

	@Test
	public void keyframeFiresWithoutMemoryWhenExtractDisabled() {
		OrganizationContext ctx = setupOrg();
		BaseRecord testUser = getTestUser(ctx);
		BaseRecord cfg = makeConfig(testUser, 5, false, 5);
		Chat chat = newChat(testUser, cfg);

		assertEquals(5, chat.getKeyFrameEvery());

		OpenAIRequest req = makeRequest(10);
		chat.checkKeyframeTrigger(req);
		chat.checkMemoryExtractionTrigger(req);

		assertTrue("keyframe MUST fire when keyframeEvery=5 and threshold reached",
			chat.hasPendingKeyframeSnapshot());
		assertFalse("memory must NOT fire when extractMemories=false even with keyframes",
			chat.hasPendingMemorySnapshot());
	}

	// ── Scenario 4: both enabled, independent cadences ─────────────────

	@Test
	public void bothFireWhenBothEnabledAndThresholdsMet() {
		OrganizationContext ctx = setupOrg();
		BaseRecord testUser = getTestUser(ctx);
		BaseRecord cfg = makeConfig(testUser, 5, true, 3);
		Chat chat = newChat(testUser, cfg);

		assertEquals(5, chat.getKeyFrameEvery());
		assertEquals(3, chat.getMemoryExtractionEvery());

		OpenAIRequest req = makeRequest(8);  // 8 - intro(1) = 7. Both thresholds met.
		chat.checkKeyframeTrigger(req);
		chat.checkMemoryExtractionTrigger(req);

		assertTrue("keyframe must fire on its own cadence", chat.hasPendingKeyframeSnapshot());
		assertTrue("memory must fire on its own cadence", chat.hasPendingMemorySnapshot());
	}

	// ── No keyframeEvery auto-upgrade for extractMemories=true ─────────

	@Test
	public void extractMemoriesTrueDoesNotForceKeyframeEvery() {
		/// Pre-MemoryKeyframeDecouplingPlan: configureChat would silently
		/// bump keyframeEvery to 5 when extractMemories=true and keyframeEvery=0.
		/// Post-plan: keyframeEvery stays at whatever the user set.
		OrganizationContext ctx = setupOrg();
		BaseRecord testUser = getTestUser(ctx);
		BaseRecord cfg = makeConfig(testUser, 0, true, 7);
		Chat chat = newChat(testUser, cfg);

		assertEquals("keyframeEvery must NOT be force-upgraded",
			0, chat.getKeyFrameEvery());
		assertEquals("memoryExtractionEvery preserved as-is",
			7, chat.getMemoryExtractionEvery());
	}

	// ── Memory trigger below threshold doesn't fire ────────────────────

	@Test
	public void memoryDoesNotFireBelowThreshold() {
		OrganizationContext ctx = setupOrg();
		BaseRecord testUser = getTestUser(ctx);
		BaseRecord cfg = makeConfig(testUser, 0, true, 5);
		Chat chat = newChat(testUser, cfg);

		/// 4 messages, intro=1, sinceLast=3, every=5 → no fire.
		OpenAIRequest req = makeRequest(4);
		chat.checkMemoryExtractionTrigger(req);
		assertFalse(chat.hasPendingMemorySnapshot());
	}

	// ── Cadences run on independent counters ───────────────────────────

	@Test
	public void cadencesAreIndependent() {
		OrganizationContext ctx = setupOrg();
		BaseRecord testUser = getTestUser(ctx);
		/// keyframeEvery=3, memoryExtractionEvery=5: at msg=7, sinceLast=6 →
		/// keyframe fires (6 >= 3), memory fires (6 >= 5). At msg=4, sinceLast=3 →
		/// keyframe fires (3 >= 3), memory does NOT fire (3 < 5).
		BaseRecord cfg = makeConfig(testUser, 3, true, 5);
		Chat chatA = newChat(testUser, cfg);

		OpenAIRequest req4 = makeRequest(4);
		chatA.checkKeyframeTrigger(req4);
		chatA.checkMemoryExtractionTrigger(req4);
		assertTrue("keyframe fires at msg=4 with every=3", chatA.hasPendingKeyframeSnapshot());
		assertFalse("memory does NOT fire at msg=4 with every=5", chatA.hasPendingMemorySnapshot());

		/// Fresh chat instance (each request is its own Chat), config reread.
		Chat chatB = newChat(testUser, ChatUtil.getCreateChatConfig(testUser,
			(String) cfg.get(FieldNames.FIELD_NAME)));
		OpenAIRequest req7 = makeRequest(7);
		chatB.checkKeyframeTrigger(req7);
		chatB.checkMemoryExtractionTrigger(req7);
		assertTrue("keyframe still fires at msg=7", chatB.hasPendingKeyframeSnapshot());
		assertTrue("memory fires at msg=7 with every=5", chatB.hasPendingMemorySnapshot());
	}

	// ── 2026-12-24: reasons + bounded retry ────────────────────────────

	private int persistedMarker(BaseRecord cfg) {
		Query q = QueryUtil.createQuery(OlioModelNames.MODEL_CHAT_CONFIG, FieldNames.FIELD_OBJECT_ID, cfg.get(FieldNames.FIELD_OBJECT_ID));
		q.setRequest(new String[] {FieldNames.FIELD_ID, FieldNames.FIELD_OBJECT_ID, "lastMemoryExtractionAt"});
		q.setCache(false);
		BaseRecord rec = IOSystem.getActiveContext().getSearch().findRecord(q);
		assertNotNull("re-read chatConfig", rec);
		return rec.get("lastMemoryExtractionAt");
	}

	/// No character pair: the trigger must not fire, must not move the marker, and must say why.
	@Test
	public void memoryDoesNotFireWithoutCharacterPairAndSaysWhy() {
		OrganizationContext ctx = setupOrg();
		BaseRecord testUser = getTestUser(ctx);
		BaseRecord cfg = makeConfig(testUser, 0, true, 5, false);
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
		BaseRecord cfg = makeConfig(testUser, 0, true, 0);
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

		BaseRecord noPair = makeConfig(testUser, 0, true, 5, false);
		Chat c1 = newChat(testUser, noPair);
		assertTrue(c1.forceExtractMemories(makeRequest(10)).isEmpty());
		assertNotNull(c1.getLastForceExtractReason());
		assertEquals(MemoryDiagnostics.NO_CHARACTER_PAIR, c1.getLastForceExtractReason()[0]);
		assertEquals("the outcome is recorded for the memory panel", MemoryDiagnostics.NO_CHARACTER_PAIR,
			MemoryDiagnostics.getLastOutcome(noPair.get(FieldNames.FIELD_OBJECT_ID)).getReason());

		BaseRecord paired = makeConfig(testUser, 0, true, 5);
		Chat c2 = newChat(testUser, paired);
		assertTrue(c2.forceExtractMemories(new OpenAIRequest()).isEmpty());
		assertEquals(MemoryDiagnostics.REASON_NO_SESSION, c2.getLastForceExtractReason()[0]);

		paired.setValue("lastKeyframeAt", 50);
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
		BaseRecord cfg = makeConfig(testUser, 0, true, 5);
		String oid = cfg.get(FieldNames.FIELD_OBJECT_ID);
		String name = cfg.get(FieldNames.FIELD_NAME);
		/// Hold the per-chat async slot as if a keyframe were running.
		Chat holder = newChat(testUser, cfg);
		assertTrue("test must hold the async slot", holder.tryAcquireAsyncLLMSlot("keyframe"));
		try {
			for (int attempt = 1; attempt <= Chat.MAX_MEMORY_RETRIES; attempt++) {
				Chat chat = newChat(testUser, ChatUtil.getCreateChatConfig(testUser, name));
				OpenAIRequest req = makeRequest(10);
				chat.checkMemoryExtractionTrigger(req);
				assertTrue("attempt " + attempt + " must trigger", chat.hasPendingMemorySnapshot());
				assertEquals("eager advance", 10, persistedMarker(cfg));
				chat.flushPendingMemory(req);
				assertEquals("attempt " + attempt + " must roll the marker back", 0, persistedMarker(cfg));
				assertEquals(attempt, Chat.getMemoryRetryCount(oid));
				MemoryDiagnostics.Outcome o = MemoryDiagnostics.getLastOutcome(oid);
				assertEquals(MemoryDiagnostics.REASON_SLOT_BUSY, o.getReason());
				assertTrue("message must say it will retry: " + o.getMessage(), o.getMessage().contains("will retry"));
			}
			Chat chat = newChat(testUser, ChatUtil.getCreateChatConfig(testUser, name));
			OpenAIRequest req = makeRequest(10);
			chat.checkMemoryExtractionTrigger(req);
			chat.flushPendingMemory(req);
			assertEquals("after the cap the window is abandoned; marker stays advanced", 10, persistedMarker(cfg));
			assertEquals("retry counter resets after giving up", 0, Chat.getMemoryRetryCount(oid));
			assertEquals(MemoryDiagnostics.OUTCOME_GAVE_UP, MemoryDiagnostics.getLastOutcome(oid).getOutcome());
		} finally {
			holder.releaseAsyncLLMSlot();
		}
	}
}
