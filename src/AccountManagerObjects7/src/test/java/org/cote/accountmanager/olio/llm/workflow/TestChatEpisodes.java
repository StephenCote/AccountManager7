package org.cote.accountmanager.olio.llm.workflow;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.cote.accountmanager.io.IOSystem;
import org.cote.accountmanager.io.ParameterList;
import org.cote.accountmanager.io.Query;
import org.cote.accountmanager.io.QueryUtil;
import org.cote.accountmanager.objects.tests.BaseTest;
import org.cote.accountmanager.objects.tests.olio.OlioTestUtil;
import org.cote.accountmanager.olio.InteractionUtil;
import org.cote.accountmanager.olio.OlioUtil;
import org.cote.accountmanager.olio.llm.Chat;
import org.cote.accountmanager.olio.llm.ChatRequest;
import org.cote.accountmanager.olio.llm.ChatTimelineUtil;
import org.cote.accountmanager.olio.llm.ChatTurnRunner;
import org.cote.accountmanager.olio.llm.ChatUtil;
import org.cote.accountmanager.olio.llm.EpisodeExtractor;
import org.cote.accountmanager.olio.llm.LlmEmulator;
import org.cote.accountmanager.olio.llm.OpenAIMessage;
import org.cote.accountmanager.olio.llm.OpenAIRequest;
import org.cote.accountmanager.olio.llm.WorkflowTestUtil;
import org.cote.accountmanager.olio.schema.OlioModelNames;
import org.cote.accountmanager.record.BaseRecord;
import org.cote.accountmanager.record.RecordFactory;
import org.cote.accountmanager.schema.FieldNames;
import org.cote.accountmanager.schema.ModelNames;
import org.cote.accountmanager.schema.type.ConnectionDialectEnumType;
import org.cote.accountmanager.schema.type.MemoryTypeEnumType;
import org.cote.accountmanager.util.LLMConnectionManager;
import org.cote.accountmanager.util.MemoryUtil;
import org.junit.Before;
import org.junit.Test;

/// W2 of ChatWorkflowDesign (replaces TestKeyframeMemory, whose subject — the keyframe pipeline — was deleted):
///  - EpisodeExtractor.parse: OUTCOME memories dropped, caps, literal "null" values;
///  - pair scoping of memories (kept from the keyframe suite, OUTCOME retired, sourceUri am7://conversation/...);
///  - live: one memory.episode call on a scripted betrayal creates olio.interaction episodes (segment range, as the user)
///    with linked memories, on the session's conversation event; a re-run of the same range is skipped; the world-scoped
///    sim query (Q19) does not see them; the REST history payload returns them;
///  - two sessions on one chatConfig keep independent memory.extract cadence markers (emulator);
///  - the acceptance run: ~12 real turns with a small prune window and a betrayal in turn 2 — a later turn's wire request
///    carries a timeline note naming that episode and memory.relationship is negative; a control run without
///    memory.episode carries neither.
public class TestChatEpisodes extends BaseTest {
	private static final Logger logger = LogManager.getLogger(TestChatEpisodes.class);

	/// Same emulator root and set as TestChatWorkflow (LlmEmulator is configured once per JVM).
	private static final String SET = "workflowtest";
	private static final String EMU_MODEL = "workflow-model";
	private static final List<String> CAPTURED = new CopyOnWriteArrayList<>();
	private static final List<OpenAIRequest> CAPTURED_REQ = new CopyOnWriteArrayList<>();
	private static final AtomicLong LAST_TAP = new AtomicLong();
	private static boolean emulatorReady = false;
	private static final int LIVE_TIMEOUT = 300;

	private final String sfx = UUID.randomUUID().toString().replace("-", "").substring(0, 8);

	@Before
	public void setupTap() throws Exception {
		if (!emulatorReady) {
			Path root = Paths.get(System.getProperty("basedir", System.getProperty("user.dir")), "target", "chat-workflow-emu").toAbsolutePath().normalize();
			Files.createDirectories(root.resolve(SET));
			LlmEmulator.configure(root.toString(), null, false);
			emulatorReady = true;
		}
		/// Every outbound request (emulated or real): the real transport calls the same test-only observer.
		LlmEmulator.setWireTap((url, wireReq, ser) -> {
			CAPTURED.add(ser);
			CAPTURED_REQ.add(wireReq);
			LAST_TAP.set(System.nanoTime());
		});
	}

	// ============================================================================================ parse (no DB, no LLM)

	@Test
	public void parseDropsOutcomeAndCapsEpisodes() {
		String body = "<think>x</think>```json\n{\"episodes\":["
			+ "{\"type\":\"BETRAY\",\"description\":\"Stephen stole the map\",\"actorClaim\":\"You lied to me\",\"interactorClaim\":\"null\","
			+ "\"actorOutcome\":\"UNFAVORABLE\",\"interactorOutcome\":\"FAVORABLE\",\"actorThreat\":\"ECONOMIC\",\"interactorThreat\":\"NONE\","
			+ "\"memories\":[{\"type\":\"OUTCOME\",\"content\":\"retired\",\"importance\":5},{\"type\":\"RELATIONSHIP\",\"content\":\"Senna no longer trusts Stephen\",\"importance\":9}]},"
			+ "{\"type\":\"COOPERATE\",\"description\":\"They mended the net\",\"memories\":[]},"
			+ "{\"type\":\"COMMUNICATE\",\"description\":\"third\",\"memories\":[]}"
			+ "]}\n```";
		List<EpisodeExtractor.EpisodeDraft> d = EpisodeExtractor.parse(body, 2, EpisodeExtractor.typeSet(null));
		assertEquals("cap 2", 2, d.size());
		assertEquals("BETRAY", d.get(0).type.name());
		assertEquals("Stephen stole the map", d.get(0).description);
		assertNull("literal \"null\" is not a claim", d.get(0).interactorClaim);
		assertEquals("OUTCOME memory dropped, RELATIONSHIP kept", 1, d.get(0).memories.size());
		assertEquals(MemoryTypeEnumType.RELATIONSHIP, d.get(0).memories.get(0).type);
		assertEquals(9, d.get(0).memories.get(0).importance);
		assertFalse("typeSet never admits OUTCOME", EpisodeExtractor.typeSet("FACT,OUTCOME").contains("OUTCOME"));
		assertTrue("garbage yields nothing", EpisodeExtractor.parse("not json", 3, null).isEmpty());
	}

	// ============================================================================================ pair scoping (DB)

	@Test
	public void memoriesArePairScoped() throws Exception {
		BaseRecord user = getCreateUser("episcope" + sfx, getTestOrganization("/Development/ChatEpisodes"));
		BaseRecord a = person(user, "Aria"), b = person(user, "Bram"), c = person(user, "Cato");
		String conv1 = "conv-" + UUID.randomUUID(), conv2 = "conv-" + UUID.randomUUID();
		assertNotNull(MemoryUtil.createMemory(user, "A and B discussed philosophy at the market.", "Philosophy", MemoryTypeEnumType.FACT, 7, "am7://conversation/" + conv1, conv1, a, b));
		assertNotNull(MemoryUtil.createMemory(user, "A and B argued about the weather and made up.", "Weather", MemoryTypeEnumType.RELATIONSHIP, 6, "am7://conversation/" + conv1, conv1, a, b));
		assertNotNull(MemoryUtil.createMemory(user, "A and C shared a meal at the tavern.", "Meal", MemoryTypeEnumType.FACT, 5, "am7://conversation/" + conv2, conv2, a, c));
		assertEquals("pair A-B", 2, MemoryUtil.searchMemoriesByPersonPair(user, a, b, 10).size());
		assertEquals("pair B-A is the same pair", 2, MemoryUtil.searchMemoriesByPersonPair(user, b, a, 10).size());
		assertEquals("pair A-C", 1, MemoryUtil.searchMemoriesByPersonPair(user, a, c, 10).size());
		assertEquals("pair B-C", 0, MemoryUtil.searchMemoriesByPersonPair(user, b, c, 10).size());
		assertEquals("person A sees both pairs", 3, MemoryUtil.searchMemoriesByPerson(user, a, 20).size());
	}

	// ============================================================================================ stored pre-W2 workflows

	/// A workflow stored before W2 (library rows are seeded create-only, users copied them) still carries memory.keyframe,
	/// memory.interaction and memoryExtractionMaxPerSegment. It must keep validating and run without those steps, with
	/// save -> keyframe -> extract -> interaction -> title spliced to save -> extract -> title.
	@Test
	@SuppressWarnings("unchecked")
	public void preW2StoredWorkflowStillValidates() throws Exception {
		BaseRecord user = getCreateUser("epiprew2" + sfx, getTestOrganization("/Development/ChatEpisodes"));
		BaseRecord tpl = WorkflowTestUtil.template(WorkflowTestUtil.spec().extractPath());
		List<BaseRecord> steps = tpl.get("steps");
		List<BaseRecord> edges = tpl.get("edges");
		for (BaseRecord st : steps) {
			if ("memory.extract".equals(st.get("stepType"))) st.setValue("params", "{\"memoryExtractionEvery\":5,\"memoryExtractionMaxPerSegment\":2}");
		}
		steps.add(oldStep("keyframe", "memory.keyframe", 100));
		steps.add(oldStep("interaction", "memory.interaction", 120));
		edges.removeIf(e -> "save".equals(e.get("from")) && "extract".equals(e.get("to")));
		edges.removeIf(e -> "extract".equals(e.get("from")) && "title".equals(e.get("to")));
		edges.add(oldEdge("save", "keyframe"));
		edges.add(oldEdge("keyframe", "extract"));
		edges.add(oldEdge("extract", "interaction"));
		edges.add(oldEdge("interaction", "title"));
		BaseRecord wf = ChatWorkflowUtil.createWorkflow(user, tpl, "EP preW2 " + sfx, ChatWorkflowUtil.USER_WORKFLOW_PATH);
		assertNotNull(wf);
		BaseRecord stored = ChatWorkflowUtil.findWorkflow(user, wf.get(FieldNames.FIELD_OBJECT_ID));
		assertTrue("the stored record still has the retired steps", ((List<BaseRecord>) stored.get("steps")).stream().anyMatch(st -> "memory.keyframe".equals(st.get("stepType"))));
		List<String> errors = WorkflowEngine.validate(user, stored);
		assertTrue("a pre-W2 workflow validates: " + errors, errors.isEmpty());
		List<StepInstance> resolved = WorkflowEngine.resolveSteps(user, stored);
		assertFalse("retired steps resolve as absent", resolved.stream().anyMatch(si -> WorkflowEngine.isRetiredStepType(si.getStepType())));
		StepInstance ext = resolved.stream().filter(si -> "memory.extract".equals(si.getStepType())).findFirst().orElse(null);
		assertNotNull(ext);
		assertEquals(5, ((Number) ext.param("memoryExtractionEvery")).intValue());
		assertNull("the retired param is dropped", ext.param("memoryExtractionMaxPerSegment"));
		List<String[]> es = WorkflowEngine.edges(stored);
		assertTrue("save -> extract spliced", es.stream().anyMatch(e -> "save".equals(e[0]) && "extract".equals(e[1])));
		assertTrue("extract -> title spliced", es.stream().anyMatch(e -> "extract".equals(e[0]) && "title".equals(e[1])));
		assertFalse("no edge names a retired key", es.stream().anyMatch(e -> "keyframe".equals(e[0]) || "keyframe".equals(e[1]) || "interaction".equals(e[0]) || "interaction".equals(e[1])));
	}

	private static BaseRecord oldStep(String key, String type, int ordinal) throws Exception {
		BaseRecord s = RecordFactory.newInstance(OlioModelNames.MODEL_WORKFLOW_STEP);
		s.set("key", key);
		s.set("label", key);
		s.set("stepType", type);
		s.set("phase", "post");
		s.set("enabled", true);
		s.set("params", "{}");
		s.set("ordinal", ordinal);
		return s;
	}

	private static BaseRecord oldEdge(String from, String to) throws Exception {
		BaseRecord e = RecordFactory.newInstance(OlioModelNames.MODEL_WORKFLOW_EDGE);
		e.set("from", from);
		e.set("to", to);
		return e;
	}

	// ============================================================================================ live extraction

	@Test(timeout = 900000)
	public void liveEpisodeExtractionCreatesLinkedEpisodes() throws Exception {
		BaseRecord user = getCreateUser("epilive" + sfx, getTestOrganization("/Development/ChatEpisodes"));
		Session s = new Session(user).live().build("live", WorkflowTestUtil.spec().noExtract());
		String oid = s.chatReq.get(FieldNames.FIELD_OBJECT_ID);
		/// The conversation event must exist for addInteractionToEvent (the session.event step creates it on a turn).
		s.turn("Good morning, Senna. The tide is low today.");

		Chat chat = new Chat(user, s.cfg, null);
		List<OpenAIMessage> msgs = new ArrayList<>();
		msgs.add(msg("system", "You are Senna, a fisherwoman in a quiet village."));
		msgs.add(msg("user", "Senna, I need to confess something. Last night I broke into your strongbox."));
		msgs.add(msg("assistant", "You what? That box held my father's chart of the reef passages!"));
		msgs.add(msg("user", "I took the chart and sold it to the harbor master for twenty silver. I lied when I said I was your friend."));
		msgs.add(msg("assistant", "You betrayed me. Get out of my house, Stephen, and never come back. If I see you on my dock I will call the watch."));
		msgs.add(msg("user", "Fine. I'm leaving."));
		int end = msgs.size();

		EpisodeExtractor.Result r = EpisodeExtractor.extract(user, chat, chat, msgs, 1, end, oid, null, 3, null);
		logger.info("[EPISODE-TEST] drafts=" + r.drafts + " interactions=" + r.interactions.size() + " memories=" + r.memories.size() + " failure=" + r.failure);
		assertNull("extraction failed: " + r.failure, r.failure);
		assertFalse("skipped: " + r.skipReason, r.skipped);
		assertTrue("at least one episode", r.interactions.size() >= 1);

		List<ChatTimelineUtil.Episode> eps = ChatTimelineUtil.listEpisodes(user, oid);
		assertEquals("every created interaction is on the conversation event", r.interactions.size(), eps.size());
		for (ChatTimelineUtil.Episode e : eps) {
			logger.info("[EPISODE-TEST] " + e.type + " [" + e.typeGroup + "] " + e.segmentStart + "-" + e.segmentEnd + " " + e.description
				+ " | claims " + e.actorClaim + " / " + e.interactorClaim + " | valence " + ChatTimelineUtil.valence(e));
			assertEquals("segmentStart", 1, e.segmentStart);
			assertEquals("segmentEnd", end, e.segmentEnd);
		}
		assertTrue("a betrayal/threat episode reads negative", eps.stream().anyMatch(ChatTimelineUtil::isNegativeEpisode));

		for (BaseRecord m : r.memories) {
			assertEquals("conversationId = the chatRequest", oid, m.get("conversationId"));
			assertEquals("am7://conversation/" + oid, m.get("sourceUri"));
			assertFalse("OUTCOME is retired", MemoryTypeEnumType.OUTCOME.name().equalsIgnoreCase(String.valueOf((Object) m.get("memoryType"))));
		}
		List<BaseRecord> convMems = MemoryUtil.findConversationMemories(user, oid);
		assertEquals("memories readable by conversation", r.memories.size(), convMems.size());
		for (BaseRecord m : convMems) {
			BaseRecord inter = m.get("interaction");
			assertNotNull("memory links its interaction", inter);
		}

		EpisodeExtractor.Result again = EpisodeExtractor.extract(user, chat, chat, msgs, 1, end, oid, null, 3, null);
		assertTrue("same range is idempotent", again.skipped);

		/// Q19 "Sim filters chat events": a world-scoped interaction query never sees chat episodes.
		BaseRecord worldStub = RecordFactory.newInstance(OlioModelNames.MODEL_WORLD);
		BaseRecord otherGroup = IOSystem.getActiveContext().getPathUtil().makePath(user, ModelNames.MODEL_GROUP, "~/Chat", "DATA", user.get(FieldNames.FIELD_ORGANIZATION_ID));
		worldStub.set("interactions", otherGroup);
		Query unscoped = QueryUtil.createQuery(OlioModelNames.MODEL_INTERACTION, "actor", s.sysChar);
		unscoped.field(FieldNames.FIELD_ORGANIZATION_ID, user.get(FieldNames.FIELD_ORGANIZATION_ID));
		assertTrue("unscoped sees the episodes", IOSystem.getActiveContext().getSearch().count(unscoped) >= 1);
		Query scoped = QueryUtil.createQuery(OlioModelNames.MODEL_INTERACTION, "actor", s.sysChar);
		scoped.field(FieldNames.FIELD_ORGANIZATION_ID, user.get(FieldNames.FIELD_ORGANIZATION_ID));
		assertTrue(InteractionUtil.scopeToWorld(scoped, worldStub));
		assertEquals("world-scoped sees none", 0, IOSystem.getActiveContext().getSearch().count(scoped));
		assertFalse("no world group = no query", InteractionUtil.scopeToWorld(QueryUtil.createQuery(OlioModelNames.MODEL_INTERACTION), null));

		/// REST payload (GET /chat/workflow/session/{oid}/interactions).
		Map<String, Object> h = ChatTimelineUtil.history(user, oid);
		assertNotNull(h);
		List<?> hi = (List<?>) h.get("interactions");
		assertEquals(eps.size(), hi.size());
		Map<?, ?> first = (Map<?, ?>) hi.get(0);
		assertTrue("history carries replies-ago", first.containsKey("repliesAgo"));
		assertTrue("history carries linked memories", first.containsKey("memories"));
		assertNotNull("history carries the relationship", h.get("relationship"));
		/// A second user cannot read it.
		BaseRecord other = getCreateUser("epiother" + sfx, getTestOrganization("/Development/ChatEpisodes"));
		assertNull("a stranger gets nothing", ChatTimelineUtil.history(other, oid));
	}

	// ============================================================================================ cadence per session

	@Test
	@SuppressWarnings("unchecked")
	public void twoSessionsOnOneConfigKeepIndependentCadence() throws Exception {
		BaseRecord user = getCreateUser("epicad" + sfx, getTestOrganization("/Development/ChatEpisodes"));
		Session a = new Session(user).build("cadA", WorkflowTestUtil.spec().extractPath().param("memory.extract", "memoryExtractionEvery", 1).param("memory.recall", "memoryBudget", 0));
		/// Session B: same chatConfig (and so the same workflow), its own chatRequest and instance.
		Session b = new Session(user).reuse(a, "cadB");
		a.turn("I left the spare oars in the boathouse.");
		a.turn("And the lantern is on the hook by the door.");
		Map<String, Object> stA = (Map<String, Object>) ((Map<String, Object>) a.session().get("instance")).get("state");
		int markA = ((Number) ((Map<String, Object>) stA.get("extract")).get("lastAt")).intValue();
		assertTrue("A's marker moved", markA > 0);
		/// The REST history reads the session's messages (session is a $flex ref: it needs sessionType to resolve).
		Map<String, Object> histA = ChatTimelineUtil.history(user, a.chatReq.get(FieldNames.FIELD_OBJECT_ID));
		assertNotNull(histA);
		assertTrue("history counts the session's messages: " + histA.get("messageCount"), ((Number) histA.get("messageCount")).intValue() >= 5);
		Map<String, Object> instB = (Map<String, Object>) b.session().get("instance");
		assertNull("B has no instance yet: A's turns did not touch it", instB);

		b.turn("The nets need mending.");
		Map<String, Object> stB = (Map<String, Object>) ((Map<String, Object>) b.session().get("instance")).get("state");
		Object extB = stB == null ? null : stB.get("extract");
		int markB = extB == null ? 0 : ((Number) ((Map<String, Object>) extB).get("lastAt")).intValue();
		assertTrue("B's marker is its own (" + markB + ") and below A's (" + markA + ")", markB < markA);
		Map<String, Object> stA2 = (Map<String, Object>) ((Map<String, Object>) a.session().get("instance")).get("state");
		assertEquals("B's turn did not move A's marker", markA, ((Number) ((Map<String, Object>) stA2.get("extract")).get("lastAt")).intValue());
		assertFalse("different instances", ((Map<String, Object>) a.session().get("instance")).get("objectId")
			.equals(((Map<String, Object>) b.session().get("instance")).get("objectId")));

		/// MemoryService's delete path: resetMemoryMarker(conversationId = chatRequest oid) rewinds only that session.
		assertEquals(1, ChatWorkflowUtil.resetMemoryMarker(user, a.chatReq.get(FieldNames.FIELD_OBJECT_ID)));
		Map<String, Object> stA3 = (Map<String, Object>) ((Map<String, Object>) a.session().get("instance")).get("state");
		assertEquals(0, ((Number) ((Map<String, Object>) stA3.get("extract")).get("lastAt")).intValue());
		assertEquals("a chatConfig oid (pre-W2 memory) matches no session", 0, ChatWorkflowUtil.resetMemoryMarker(user, a.cfg.get(FieldNames.FIELD_OBJECT_ID)));
	}

	/// Verifier 2026-12-31: POST /memory/extract on an episode workflow (standard, rpg: no memory.extract step) had no
	/// durable marker, so every call re-extracted from message 1. It now uses instance.state[manualExtract], which the
	/// memory delete path rewinds like a step marker.
	@Test
	public void manualExtractKeepsAMarkerOnEpisodeWorkflows() throws Exception {
		BaseRecord user = getCreateUser("epimanual" + sfx, getTestOrganization("/Development/ChatEpisodes"));
		/// The shipped standard (memory.episode), episodes off so the emulator turn makes no background call.
		Session s = new Session(user).build("manual", WorkflowTestUtil.spec().enable("memory.episode", false).param("memory.recall", "memoryBudget", 0));
		s.turn("The tide is coming in early today.");
		String oid = s.chatReq.get(FieldNames.FIELD_OBJECT_ID);
		org.cote.accountmanager.olio.llm.MemoryMarkerStore m = ChatWorkflowUtil.extractionMarker(user, oid);
		assertNotNull("an episode workflow still gets a manual-extraction marker", m);
		assertEquals(0, m.get());
		assertTrue(m.set(3));
		Map<String, Object> st = (Map<String, Object>) ((Map<String, Object>) s.session().get("instance")).get("state");
		assertEquals("stored under " + ChatWorkflowUtil.MANUAL_EXTRACT_KEY, 3, ((Number) ((Map<String, Object>) st.get(ChatWorkflowUtil.MANUAL_EXTRACT_KEY)).get("lastAt")).intValue());
		assertEquals("a second call resumes from it", 3, ChatWorkflowUtil.extractionMarker(user, oid).get());
		assertEquals(1, ChatWorkflowUtil.resetMemoryMarker(user, oid));
		assertEquals(0, ChatWorkflowUtil.extractionMarker(user, oid).get());
	}

	/// Verifier 2026-12-31: memory.relationship dropped recall's RELATIONSHIP slice even where nothing produces episodes.
	/// The engine configures every step type before the phases; the slice goes only with relationship AND episode on.
	@Test
	public void relationshipSliceFollowsTheEpisodeStep() throws Exception {
		BaseRecord user = getCreateUser("epislice" + sfx, getTestOrganization("/Development/ChatEpisodes"));
		Session s = new Session(user).build("slice", WorkflowTestUtil.spec());
		Chat chat = new Chat(user, s.cfg, null);
		TurnContext ctx = new TurnContext(user, chat, null, null, TurnContext.Mode.BUFFER, null);
		StepInstance rel = new StepInstance();
		StepInstance epi = new StepInstance();
		WorkflowStepRegistry.get("memory.relationship").configure(ctx, rel, true);
		WorkflowStepRegistry.get("memory.episode").configure(ctx, epi, false);
		assertFalse("relationship on, episodes off (generalChat / behavioral / coding): slice kept", chat.getMemoryParams().dropsRelationshipSlice());
		WorkflowStepRegistry.get("memory.episode").configure(ctx, epi, true);
		assertTrue("relationship and episodes on (standard / rpg): slice replaced", chat.getMemoryParams().dropsRelationshipSlice());
		WorkflowStepRegistry.get("memory.relationship").configure(ctx, rel, false);
		assertFalse(chat.getMemoryParams().dropsRelationshipSlice());
	}

	// ============================================================================================ acceptance

	private static final String BETRAYAL = "Senna, I have to tell you: last night I broke into your strongbox, took your father's reef chart and sold it to the harbor master. I lied to you about being your friend.";
	private static final String[] TURNS = {
		"Good morning, Senna. Mind if I help you with the nets?",
		BETRAYAL,
		"I know you're angry. The harbor master paid well.",
		"Will you at least let me buy you a drink at the tavern?",
		"The weather is turning. Do you think the boats will go out tomorrow?",
		"What kind of fish do you usually catch this season?",
		"Tell me about the lighthouse keeper.",
		"Is the old mill still running?",
		"How long have you lived in this village?",
		"Do you remember the storm last winter?",
		"What do you think of me now?",
		"Should I leave the village?"
	};

	@Test(timeout = 7200000)
	@SuppressWarnings("unchecked")
	public void acceptanceBetrayalReachesTimelineAndRelationship() throws Exception {
		BaseRecord user = getCreateUser("epiaccept" + sfx, getTestOrganization("/Development/ChatEpisodes"));
		logger.info("[ACCEPT] route=" + testProperties.getProperty(OlioTestUtil.PROP_ROUTE) + " model=" + OlioTestUtil.analysisModel(testProperties));

		/// Episode run: the standard library workflow (memory.episode since W2), every 4 messages.
		Session ep = new Session(user).live().trim(6).build("accept", WorkflowTestUtil.spec()
			.param("memory.episode", "memoryEpisodeEvery", 4)
			.param("memory.recall", "memoryBudget", 0));
		String oid = ep.chatReq.get(FieldNames.FIELD_OBJECT_ID);
		String noteWire = null;
		int noteTurn = -1;
		for (int i = 0; i < TURNS.length; i++) {
			ep.turn(TURNS[i]);
			OpenAIRequest w = ep.lastWire;
			String note = timelineNote(w);
			logger.info("[ACCEPT] turn " + (i + 1) + " episodes=" + ChatTimelineUtil.listEpisodes(user, oid).size() + " note=" + (note != null ? note.replace('\n', '|') : "none"));
			if (note != null && noteWire == null) {
				noteWire = note;
				noteTurn = i + 1;
			}
		}
		List<ChatTimelineUtil.Episode> eps = ChatTimelineUtil.listEpisodes(user, oid);
		for (ChatTimelineUtil.Episode e : eps) {
			logger.info("[ACCEPT] episode " + e.type + " [" + e.typeGroup + "] " + e.segmentStart + "-" + e.segmentEnd + " v=" + ChatTimelineUtil.valence(e) + " " + e.description);
		}
		/// The betrayal is user message 2 = message index 3 (system at 0, turn 1 at 1-2).
		ChatTimelineUtil.Episode betrayal = eps.stream().filter(e -> e.segmentStart <= 3 && 3 < e.segmentEnd && ChatTimelineUtil.isNegativeEpisode(e)).findFirst().orElse(null);
		assertNotNull("an episode covering turn 2 reads negative: " + eps.size() + " episode(s)", betrayal);
		assertNotNull("a later turn's wire request carries a timeline note", noteWire);
		String desc = betrayal.description != null ? betrayal.description : ChatTimelineUtil.typeLabel(betrayal.type);
		assertTrue("the note (turn " + noteTurn + ") names the turn-2 episode '" + desc + "': " + noteWire, noteWire.contains(desc));

		Map<String, Object> rel = traceStep(ep.session(), "relationship");
		assertNotNull("relationship step ran", rel);
		logger.info("[ACCEPT] relationship " + rel);
		Map<String, Object> relDetail = (Map<String, Object>) rel.get("detail");
		assertTrue("relationship valence is negative: " + relDetail.get("valence"), ((Number) relDetail.get("valence")).doubleValue() < 0);

		/// Control: same turns, memory.episode off (the pre-W2 memory.extract path instead).
		Session ctl = new Session(user).live().trim(6).build("control", WorkflowTestUtil.spec().extractPath().param("memory.recall", "memoryBudget", 0));
		String ctlOid = ctl.chatReq.get(FieldNames.FIELD_OBJECT_ID);
		for (String t : TURNS) {
			ctl.turn(t);
			assertNull("control: no timeline note", timelineNote(ctl.lastWire));
		}
		assertTrue("control: no episodes", ChatTimelineUtil.listEpisodes(user, ctlOid).isEmpty());
		Map<String, Object> ctlRel = traceStep(ctl.session(), "relationship");
		assertNotNull("control: relationship step ran", ctlRel);
		assertEquals("control: relationship has no episodes", 0, ((Number) ((Map<String, Object>) ctlRel.get("detail")).get("episodes")).intValue());
		logger.info("[ACCEPT] PASSED: note at turn " + noteTurn + ", valence " + relDetail.get("valence"));
	}

	// ============================================================================================ helpers

	private static String timelineNote(OpenAIRequest w) {
		if (w == null || w.getMessages() == null) return null;
		for (OpenAIMessage m : w.getMessages()) {
			String c = m.getContent();
			if (c != null && c.contains(ChatTimelineUtil.DEFAULT_HEADER)) return c;
		}
		return null;
	}

	private static OpenAIMessage msg(String role, String content) {
		OpenAIMessage m = new OpenAIMessage();
		m.setRole(role);
		m.setContent(content);
		return m;
	}

	private BaseRecord person(BaseRecord user, String first) throws Exception {
		ParameterList plist = ParameterList.newParameterList(FieldNames.FIELD_PATH, "~/Characters");
		plist.parameter(FieldNames.FIELD_NAME, first + " " + UUID.randomUUID().toString().substring(0, 8));
		BaseRecord p = IOSystem.getActiveContext().getFactory().newInstance(OlioModelNames.MODEL_CHAR_PERSON, user, null, plist);
		p.set(FieldNames.FIELD_FIRST_NAME, first);
		p.set(FieldNames.FIELD_GENDER, "female");
		BaseRecord c = IOSystem.getActiveContext().getAccessPoint().create(user, p);
		assertNotNull(c);
		return c;
	}

	@SuppressWarnings("unchecked")
	private static Map<String, Object> traceStep(Map<String, Object> session, String key) {
		Map<String, Object> inst = (Map<String, Object>) session.get("instance");
		assertNotNull("workflow instance exists after a turn", inst);
		Map<String, Object> trace = (Map<String, Object>) inst.get("lastTrace");
		List<Map<String, Object>> steps = (List<Map<String, Object>>) trace.get("steps");
		return steps.stream().filter(s -> key.equals(s.get("key"))).findFirst().orElse(null);
	}

	private static void quiesce(int maxSeconds) throws InterruptedException {
		long start = System.nanoTime();
		while (true) {
			Thread.sleep(250);
			long last = Math.max(LAST_TAP.get(), start);
			if (System.nanoTime() - last >= TimeUnit.MILLISECONDS.toNanos(2500) && LLMConnectionManager.getActiveLLMCallCount() == 0) return;
			if (System.nanoTime() - start > TimeUnit.SECONDS.toNanos(maxSeconds)) fail("turn did not quiesce in " + maxSeconds + "s");
		}
	}

	private final class Session {
		final BaseRecord user;
		BaseRecord sysChar, usrChar, cfg, ptpl, chatReq;
		OpenAIRequest lastWire;
		boolean live = false;
		int trim = 0;
		Session(BaseRecord user) { this.user = user; }

		Session live() { this.live = true; return this; }
		Session trim(int n) { this.trim = n; return this; }

		Session build(String tag, WorkflowTestUtil.Spec spec) throws Exception {
			sysChar = personNamed("Senna", "female", tag);
			usrChar = personNamed("Stephen", "male", tag);
			BaseRecord c;
			if (live) {
				String model = OlioTestUtil.analysisModel(testProperties);
				assertNotNull("No analysis model resolved - LlmTestGate did not run", model);
				c = OlioTestUtil.getCreateChatConfig(user, "EP " + tag + " " + sfx, OlioTestUtil.ConnectionTarget.fromProperties(testProperties, LIVE_TIMEOUT), model, LIVE_TIMEOUT, true);
			} else {
				c = OlioTestUtil.getCreateChatConfig(user, "EP " + tag + " " + sfx, new OlioTestUtil.ConnectionTarget("emulator://" + SET, null, ConnectionDialectEnumType.EMULATOR, null, 60), EMU_MODEL, 60, false);
			}
			c = OlioUtil.getFullRecord(c, false);
			for (String f : new String[] {"autoTitle", "complianceCheck", "autoTunePrompts", "autoTuneChatOptions", "assist", "usePageIndex"}) c.set(f, false);
			c.set("qualityEvaluatorEvery", 0);
			c.set("prune", trim > 0);
			if (trim > 0) c.set("messageTrim", trim);
			c.set("setting", "A quiet fishing village at dawn");
			c.set("systemCharacter", sysChar);
			c.set("userCharacter", usrChar);
			assertNotNull(IOSystem.getActiveContext().getAccessPoint().update(user, c));
			assertNotNull("attach workflow", WorkflowTestUtil.attach(user, c, "EP " + tag + " " + sfx, spec));
			cfg = OlioUtil.getFullRecord(c, false);
			ptpl = template("memoryChat", "EP Tpl " + tag + " " + sfx);
			chatReq = ChatUtil.getCreateChatRequest(user, "EP Session " + tag + " " + sfx, cfg, null, ptpl);
			assertNotNull("chatRequest", chatReq);
			return this;
		}

		/// A second session on another session's chatConfig (and so its workflow).
		Session reuse(Session other, String tag) throws Exception {
			sysChar = other.sysChar;
			usrChar = other.usrChar;
			cfg = other.cfg;
			ptpl = other.ptpl;
			live = other.live;
			chatReq = ChatUtil.getCreateChatRequest(user, "EP Session " + tag + " " + sfx, cfg, null, ptpl);
			assertNotNull("chatRequest", chatReq);
			return this;
		}

		BaseRecord personNamed(String first, String gender, String tag) throws Exception {
			ParameterList plist = ParameterList.newParameterList(FieldNames.FIELD_PATH, "~/Characters");
			plist.parameter(FieldNames.FIELD_NAME, first + " " + tag + " " + sfx);
			BaseRecord p = IOSystem.getActiveContext().getFactory().newInstance(OlioModelNames.MODEL_CHAR_PERSON, user, null, plist);
			p.set(FieldNames.FIELD_FIRST_NAME, first);
			p.set(FieldNames.FIELD_GENDER, gender);
			BaseRecord created = IOSystem.getActiveContext().getAccessPoint().create(user, p);
			assertNotNull(created);
			return created;
		}

		BaseRecord template(String resource, String name) throws Exception {
			BaseRecord tpl = ChatUtil.loadPromptTemplateTemplate(resource);
			ParameterList plist = ParameterList.newParameterList(FieldNames.FIELD_PATH, "~/Chat");
			plist.parameter(FieldNames.FIELD_NAME, name);
			BaseRecord rec = IOSystem.getActiveContext().getFactory().newInstance(OlioModelNames.MODEL_PROMPT_TEMPLATE, user, tpl, plist);
			BaseRecord created = IOSystem.getActiveContext().getAccessPoint().create(user, rec);
			assertNotNull(created);
			return OlioUtil.getFullRecord(created, false);
		}

		/// One buffered REST turn; waits for the post steps (episode, extract) to finish. lastWire = the main request.
		void turn(String message) throws Exception {
			CAPTURED.clear();
			CAPTURED_REQ.clear();
			ChatRequest wire = new ChatRequest();
			wire.setValue(FieldNames.FIELD_OBJECT_ID, chatReq.get(FieldNames.FIELD_OBJECT_ID));
			wire.setMessage(message);
			wire.setUid(UUID.randomUUID().toString());
			ChatTurnRunner.TurnResult r = ChatTurnRunner.run(user, wire, false, ChatTurnRunner.Mode.BUFFER, null);
			assertEquals("turn status for '" + message + "'", ChatTurnRunner.TurnResult.Status.RAN, r.getStatus());
			quiesce(live ? 900 : 90);
			lastWire = null;
			for (int i = 0; i < CAPTURED.size(); i++) {
				if (CAPTURED.get(i).contains(message.substring(0, Math.min(40, message.length())))) {
					lastWire = CAPTURED_REQ.get(i);
					break;
				}
			}
			assertNotNull("no wire request carried the user message; captured " + CAPTURED.size(), lastWire);
		}

		Map<String, Object> session() {
			return ChatWorkflowUtil.sessionInfo(user, chatReq.get(FieldNames.FIELD_OBJECT_ID));
		}
	}
}
