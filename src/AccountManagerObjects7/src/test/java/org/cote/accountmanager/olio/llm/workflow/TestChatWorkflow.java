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
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.cote.accountmanager.io.IOSystem;
import org.cote.accountmanager.io.OrganizationContext;
import org.cote.accountmanager.io.ParameterList;
import org.cote.accountmanager.objects.tests.BaseTest;
import org.cote.accountmanager.objects.tests.olio.OlioTestUtil;
import org.cote.accountmanager.olio.OlioUtil;
import org.cote.accountmanager.olio.llm.ChatLibraryUtil;
import org.cote.accountmanager.olio.llm.ChatRequest;
import org.cote.accountmanager.olio.llm.ChatTurnRunner;
import org.cote.accountmanager.olio.llm.ChatUtil;
import org.cote.accountmanager.olio.llm.LlmEmulator;
import org.cote.accountmanager.olio.llm.WorkflowTestUtil;
import org.cote.accountmanager.olio.schema.OlioModelNames;
import org.cote.accountmanager.record.BaseRecord;
import org.cote.accountmanager.record.RecordFactory;
import org.cote.accountmanager.schema.FieldNames;
import org.cote.accountmanager.schema.type.ConnectionDialectEnumType;
import org.cote.accountmanager.schema.type.MemoryTypeEnumType;
import org.cote.accountmanager.util.LLMConnectionManager;
import org.cote.accountmanager.util.MemoryUtil;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/// Chat Workflow (ChatWorkflowDesign; Chat Workflow feature 2026-12-31). Real JUnit against the live test DB:
///  - the engine: parallel steps really overlap, accumulators read back in ordinal order whatever the completion order,
///    a thread-affine dependent runs after both, onError=skip skips dependents, a command ends the turn;
///  - validation catches every class of bad graph;
///  - step params take effect on the wire (LlmEmulator wire tap, REST turn through ChatTurnRunner): prompt.compose's own
///    template + extraTokens, memory.recall's budget, memory.extract's cadence marker in workflowInstance.state;
///  - resolution: session override > chatConfig > /Library/Workflows/standard; library missing = 409;
///  - a second user is denied (read, update, copy, session override, and a reference to another user's workflow).
public class TestChatWorkflow extends BaseTest {
	private static final Logger logger = LogManager.getLogger(TestChatWorkflow.class);
	private static final String SET = "workflowtest";
	private static final String MODEL = "workflow-model";
	private static final List<String> CAPTURED = new CopyOnWriteArrayList<>();
	private static final AtomicLong LAST_TAP = new AtomicLong();
	private static boolean emulatorReady = false;

	private final String sfx = UUID.randomUUID().toString().replace("-", "").substring(0, 8);

	@Before
	public void setupEmulator() throws Exception {
		if (!emulatorReady) {
			Path root = Paths.get(System.getProperty("basedir", System.getProperty("user.dir")), "target", "chat-workflow-emu").toAbsolutePath().normalize();
			Files.createDirectories(root.resolve(SET));
			LlmEmulator.configure(root.toString(), null, false);
			EMU_ROOT = root;
			emulatorReady = true;
		}
		LlmEmulator.setWireTap((url, wireReq, ser) -> {
			if (url != null && url.endsWith("://" + SET)) {
				CAPTURED.add(ser);
				LAST_TAP.set(System.nanoTime());
				String[] rf = REPLY;
				/// The tap runs before the emulator's fixture lookup: an exact-key fixture written here is this request's reply.
				if (rf != null && ser != null && ser.contains(rf[0])) {
					try {
						Path f = EMU_ROOT.resolve(SET).resolve(LlmEmulator.requestKey(wireReq) + ".json");
						Files.writeString(f, "{\"response\":{\"content\":" + com.fasterxml.jackson.databind.json.JsonMapper.builder().build().writeValueAsString(rf[1]) + "}}");
						REPLY_FILES.add(f);
					} catch (Exception e) {
						throw new RuntimeException(e);
					}
				}
			}
		});
	}

	private static Path EMU_ROOT;
	/// {marker, reply}: the next emulator request whose body contains the marker gets this reply (an exact-key fixture).
	private static volatile String[] REPLY = null;
	private static final List<Path> REPLY_FILES = new CopyOnWriteArrayList<>();

	@After
	public void clearReplyFixtures() throws Exception {
		REPLY = null;
		for (Path f : REPLY_FILES) Files.deleteIfExists(f);
		REPLY_FILES.clear();
	}

	/// Step types this test registered; removed after it. Every turn configures every registered type and the catalog
	/// lists them, so a leftover test.* type would leak into every later test (and turn) in the JVM.
	private final List<String> registered = new ArrayList<>();

	private void reg(IWorkflowStep step) {
		WorkflowStepRegistry.register(step);
		registered.add(step.descriptor().getType());
	}

	@After
	public void unregisterTestSteps() {
		for (String t : registered) WorkflowStepRegistry.unregister(t);
		registered.clear();
		for (StepDescriptor d : WorkflowStepRegistry.catalog()) {
			assertFalse("test step type left registered: " + d.getType(), d.getType().startsWith("test."));
		}
	}

	// ============================================================================================ engine

	/// A test-only step: sleeps, then accumulates its key into slot "test.acc" under its ordinal.
	static final class SleepStep implements IWorkflowStep {
		final StepDescriptor d;
		final List<String> order;
		SleepStep(String type, boolean parallel, List<String> order) {
			StepDescriptor sd = new StepDescriptor(type, type, "Test", WorkflowEngine.PHASE_PRE, "test")
				.param(ParamDef.of("ms", ParamDef.T_INT, "ms", 0, "sleep").range(0, 10000))
				.param(ParamDef.of("fail", ParamDef.T_BOOLEAN, "fail", false, "fail"));
			d = parallel ? sd.parallel() : sd;
			this.order = order;
		}
		@Override public StepDescriptor descriptor() { return d; }
		@Override public StepResult execute(TurnContext ctx, StepInstance step) throws Exception {
			Thread.sleep(step.intParam("ms"));
			if (step.boolParam("fail")) return StepResult.failed("asked to fail");
			order.add(step.getKey());
			ctx.accumulate("test.acc", step.getOrdinal(), List.of(step.getKey()));
			if (!d.isThreadAffine()) return StepResult.done().detail("thread", Thread.currentThread().getName());
			/// The affine step sees everything its upstream accumulated.
			return StepResult.done().detail("seen", ctx.getAccumulated("test.acc"));
		}
	}

	private static BaseRecord step(String key, String type, int ordinal, String params) throws Exception {
		BaseRecord s = RecordFactory.newInstance(OlioModelNames.MODEL_WORKFLOW_STEP);
		s.set("key", key);
		s.set("stepType", type);
		s.set("phase", WorkflowEngine.PHASE_PRE);
		s.set("ordinal", ordinal);
		s.set("params", params);
		return s;
	}

	private static BaseRecord edge(String from, String to) throws Exception {
		BaseRecord e = RecordFactory.newInstance(OlioModelNames.MODEL_WORKFLOW_EDGE);
		e.set("from", from);
		e.set("to", to);
		return e;
	}

	private static BaseRecord graph(List<BaseRecord> steps, List<BaseRecord> edges) throws Exception {
		BaseRecord wf = RecordFactory.newInstance(OlioModelNames.MODEL_WORKFLOW);
		wf.set(FieldNames.FIELD_NAME, "inline");
		wf.set("steps", steps);
		wf.set("edges", edges);
		return wf;
	}

	@Test
	public void engineRunsParallelStepsConcurrentlyAndMergesByOrdinal() throws Exception {
		List<String> order = Collections.synchronizedList(new ArrayList<>());
		reg(new SleepStep("test.par", true, order));
		reg(new SleepStep("test.aff", false, order));
		/// p1 has the LOWER ordinal but sleeps LONGER, so it completes second; p2 completes first.
		BaseRecord wf = graph(
			List.of(step("p1", "test.par", 10, "{\"ms\":700}"), step("p2", "test.par", 20, "{\"ms\":150}"), step("join", "test.aff", 30, "{}")),
			List.of(edge("p1", "join"), edge("p2", "join")));
		TurnContext ctx = new TurnContext(null, null, null, "hi", TurnContext.Mode.DRY_RUN, null);
		ctx.setWorkflow(wf);
		List<StepInstance> steps = WorkflowEngine.resolveSteps(null, wf);
		Map<String, Boolean> active = new java.util.HashMap<>();
		for (StepInstance si : steps) active.put(si.getKey(), true);
		long t0 = System.currentTimeMillis();
		WorkflowEngine.runPhase(ctx, steps, WorkflowEngine.PHASE_PRE, active, t0);
		long ms = System.currentTimeMillis() - t0;

		logger.info("[WF-TEST] parallel run ms=" + ms + " completion order=" + order + " trace=" + ctx.getTrace());
		assertEquals("completion order: the short sleeper finished first", List.of("p2", "p1", "join"), order);
		assertEquals("accumulator in ordinal order, not completion order", List.of("p1", "p2", "join"), ctx.getAccumulated("test.acc"));
		assertTrue("the two parallel steps overlapped (700+150 sequential would be >= 850ms): " + ms, ms < 840);
		Map<String, Object> join = ctx.getTrace().stream().filter(e -> "join".equals(e.get("key"))).findFirst().get();
		@SuppressWarnings("unchecked")
		Map<String, Object> detail = (Map<String, Object>) join.get("detail");
		assertEquals("the affine dependent ran after both and saw both (then its own entry), in ordinal order", List.of("p1", "p2", "join"), detail.get("seen"));
		Map<String, Object> p1 = ctx.getTrace().stream().filter(e -> "p1".equals(e.get("key"))).findFirst().get();
		assertTrue("parallel steps ran on engine threads", String.valueOf(((Map<?, ?>) p1.get("detail")).get("thread")).startsWith("chat-workflow-"));
	}

	@Test
	public void onErrorSkipSkipsDependentsAndFailEndsTheTurn() throws Exception {
		List<String> order = Collections.synchronizedList(new ArrayList<>());
		reg(new SleepStep("test.aff2", false, order));
		BaseRecord bad = step("bad", "test.aff2", 10, "{\"fail\":true}");
		bad.set("onError", "skip");
		BaseRecord wf = graph(List.of(bad, step("after", "test.aff2", 20, "{}"), step("other", "test.aff2", 30, "{}")), List.of(edge("bad", "after")));
		TurnContext ctx = new TurnContext(null, null, null, "hi", TurnContext.Mode.DRY_RUN, null);
		ctx.setWorkflow(wf);
		List<StepInstance> steps = WorkflowEngine.resolveSteps(null, wf);
		Map<String, Boolean> active = new java.util.HashMap<>();
		for (StepInstance si : steps) active.put(si.getKey(), true);
		WorkflowEngine.runPhase(ctx, steps, WorkflowEngine.PHASE_PRE, active, System.currentTimeMillis());
		assertEquals("only the independent step ran", List.of("other"), order);
		Map<String, Object> after = ctx.getTrace().stream().filter(e -> "after".equals(e.get("key"))).findFirst().get();
		assertEquals("skipped", after.get("status"));
		assertTrue(String.valueOf(after.get("reason")).contains("upstream step bad failed"));

		bad.set("onError", "fail");
		order.clear();
		TurnContext ctx2 = new TurnContext(null, null, null, "hi", TurnContext.Mode.DRY_RUN, null);
		ctx2.setWorkflow(wf);
		List<StepInstance> steps2 = WorkflowEngine.resolveSteps(null, wf);
		try {
			WorkflowEngine.runPhase(ctx2, steps2, WorkflowEngine.PHASE_PRE, active, System.currentTimeMillis());
			fail("onError=fail must end the turn");
		}
		catch (WorkflowException e) {
			assertEquals(500, e.getStatus());
			assertTrue(e.getMessage().contains("'bad'"));
		}
		assertTrue("nothing after the failure was dispatched", order.isEmpty());
	}

	// ============================================================================================ validation

	@Test
	public void validationCatchesBadGraphs() throws Exception {
		BaseRecord user = getCreateUser("wfval" + sfx, getTestOrganization("/Development/ChatWorkflow"));
		assertTrue("the shipped standard is valid", WorkflowEngine.validate(user, ChatWorkflowUtil.loadResourceWorkflow("standard")).isEmpty());
		for (String n : ChatWorkflowUtil.getResourceWorkflowNames()) {
			assertTrue("shipped " + n + " is valid: " + WorkflowEngine.validate(user, ChatWorkflowUtil.loadResourceWorkflow(n)),
				WorkflowEngine.validate(user, ChatWorkflowUtil.loadResourceWorkflow(n)).isEmpty());
		}
		expectError(user, wf -> stepOf(wf, "recall").setValue("stepType", "no.such.step"), "unknown step type");
		expectError(user, wf -> stepOf(wf, "episode").setValue("key", "recall"), "duplicate step key");
		expectError(user, wf -> stepOf(wf, "generate").setValue("enabled", false), "exactly one enabled generate step");
		expectError(user, wf -> stepOf(wf, "recall").setValue("phase", "post"), "goes backward");
		expectError(user, wf -> stepOf(wf, "save").setValue("phase", "pre"), "cannot run in the pre phase");
		expectError(user, wf -> stepOf(wf, "episode").setValue("params", "{\"memoryEpisodeEvery\":0}"), "below the minimum 1");
		expectError(user, wf -> stepOf(wf, "recall").setValue("params", "{\"memoryRecallMinSimilarity\":1.5}"), "above the maximum 1");
		expectError(user, wf -> stepOf(wf, "recall").setValue("params", "{\"nope\":1}"), "unknown param 'nope'");
		expectError(user, wf -> stepOf(wf, "compose").setValue("promptTemplateRef", UUID.randomUUID().toString()), "is not readable by this user");
		expectError(user, wf -> {
			List<BaseRecord> edges = wf.get("edges");
			try { edges.add(edge("compose", "citations")); } catch (Exception e) { throw new RuntimeException(e); }
		}, "cycle");
	}

	private interface Mutator { void apply(BaseRecord wf) throws Exception; }

	private static BaseRecord stepOf(BaseRecord wf, String key) {
		List<BaseRecord> steps = wf.get("steps");
		return steps.stream().filter(s -> key.equals(s.get("key"))).findFirst().get();
	}

	private void expectError(BaseRecord user, Mutator m, String fragment) throws Exception {
		BaseRecord wf = ChatWorkflowUtil.loadResourceWorkflow("standard");
		m.apply(wf);
		List<String> errors = WorkflowEngine.validate(user, wf);
		assertTrue("expected an error containing '" + fragment + "', got " + errors, errors.stream().anyMatch(e -> e.contains(fragment)));
	}

	// ============================================================================================ params on the wire

	private final class Session {
		final BaseRecord user;
		BaseRecord sysChar, usrChar, cfg, ptpl, chatReq;
		ChatTurnRunner.TurnResult lastResult;
		/// null = the LlmEmulator fixture set; set before build() to point the session at another server.
		OlioTestUtil.ConnectionTarget connection = null;
		Session(BaseRecord user) { this.user = user; }

		String tag = "";
		BaseRecord person(String first, String gender) throws Exception {
			ParameterList plist = ParameterList.newParameterList(FieldNames.FIELD_PATH, "~/Characters");
			plist.parameter(FieldNames.FIELD_NAME, first + " " + tag + " " + sfx);
			BaseRecord p = IOSystem.getActiveContext().getFactory().newInstance(OlioModelNames.MODEL_CHAR_PERSON, user, null, plist);
			p.set(FieldNames.FIELD_FIRST_NAME, first);
			p.set(FieldNames.FIELD_GENDER, gender);
			BaseRecord c = IOSystem.getActiveContext().getAccessPoint().create(user, p);
			assertNotNull(c);
			return c;
		}

		Session build(String tag, WorkflowTestUtil.Spec spec) throws Exception {
			this.tag = tag;
			sysChar = person("Senna", "female");
			usrChar = person("Stephen", "male");
			OlioTestUtil.ConnectionTarget target = (connection != null ? connection : new OlioTestUtil.ConnectionTarget("emulator://" + SET, null, ConnectionDialectEnumType.EMULATOR, null, 60));
			BaseRecord c = OlioTestUtil.getCreateChatConfig(user, "WF " + tag + " " + sfx, target, MODEL, 60, false);
			c = OlioUtil.getFullRecord(c, false);
			for (String f : new String[] {"autoTitle", "complianceCheck", "autoTunePrompts", "autoTuneChatOptions", "assist", "prune", "usePageIndex"}) c.set(f, false);
			for (String f : new String[] {"qualityEvaluatorEvery"}) c.set(f, 0);
			c.set("setting", "A quiet fishing village at dawn");
			c.set("systemCharacter", sysChar);
			c.set("userCharacter", usrChar);
			assertNotNull(IOSystem.getActiveContext().getAccessPoint().update(user, c));
			if (spec != null) assertNotNull("attach workflow", WorkflowTestUtil.attach(user, c, "WF " + tag + " " + sfx, spec));
			cfg = OlioUtil.getFullRecord(c, false);
			ptpl = template("memoryChat", "WF Tpl " + tag + " " + sfx);
			chatReq = ChatUtil.getCreateChatRequest(user, "WF Session " + tag + " " + sfx, cfg, null, ptpl);
			assertNotNull("chatRequest", chatReq);
			return this;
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

		/// One REST turn; returns the main (first) wire request's system prompt.
		String turn(String message) throws Exception {
			return turn(message, false);
		}

		/// deferRemote = the deployment's task.defer.remote: the reply is generated by the system task worker.
		String turn(String message, boolean deferRemote) throws Exception {
			CAPTURED.clear();
			ChatRequest wire = new ChatRequest();
			wire.setValue(FieldNames.FIELD_OBJECT_ID, chatReq.get(FieldNames.FIELD_OBJECT_ID));
			wire.setMessage(message);
			wire.setUid(UUID.randomUUID().toString());
			ChatTurnRunner.TurnResult r = ChatTurnRunner.run(user, wire, deferRemote, ChatTurnRunner.Mode.BUFFER, null);
			assertEquals(ChatTurnRunner.TurnResult.Status.RAN, r.getStatus());
			lastResult = r;
			quiesce();
			for (String ser : CAPTURED) {
				if (ser.contains(message)) return ser;
			}
			fail("no wire request carried the user message; captured " + CAPTURED.size());
			return null;
		}

		Map<String, Object> session() {
			return ChatWorkflowUtil.sessionInfo(user, chatReq.get(FieldNames.FIELD_OBJECT_ID));
		}
	}

	private static void quiesce() throws InterruptedException {
		long start = System.nanoTime();
		while (true) {
			Thread.sleep(200);
			long last = Math.max(LAST_TAP.get(), start);
			if (System.nanoTime() - last >= TimeUnit.MILLISECONDS.toNanos(2000) && LLMConnectionManager.getActiveLLMCallCount() == 0) return;
			if (System.nanoTime() - start > TimeUnit.SECONDS.toNanos(90)) fail("turn did not quiesce");
		}
	}

	@SuppressWarnings("unchecked")
	private static Map<String, Object> traceStep(Map<String, Object> session, String key) {
		Map<String, Object> inst = (Map<String, Object>) session.get("instance");
		assertNotNull("workflow instance exists after a turn", inst);
		Map<String, Object> trace = (Map<String, Object>) inst.get("lastTrace");
		List<Map<String, Object>> steps = (List<Map<String, Object>>) trace.get("steps");
		return steps.stream().filter(s -> key.equals(s.get("key"))).findFirst().orElse(null);
	}

	/// prompt.compose: its own promptTemplateRef replaces the session template, and extraTokens fill ${...} in it.
	@Test
	public void composeTemplateAndExtraTokensReachTheWire() throws Exception {
		BaseRecord user = getCreateUser("wfcomp" + sfx, getTestOrganization("/Development/ChatWorkflow"));
		Session s = new Session(user);
		/// The step's own template: the shipped openChat with one extra system line using a custom token.
		BaseRecord own = s.template("openChat", "WF Own Template " + sfx);
		List<BaseRecord> sections = own.get("sections");
		sections.get(0).setValue("lines", new ArrayList<>(List.of("Secret word: ${secretWord}.", "Workflow template in effect.")));
		BaseRecord p = RecordFactory.newInstance(OlioModelNames.MODEL_PROMPT_TEMPLATE, new String[] {FieldNames.FIELD_ID, FieldNames.FIELD_OBJECT_ID, FieldNames.FIELD_NAME, "sections"});
		p.set(FieldNames.FIELD_ID, own.get(FieldNames.FIELD_ID));
		p.set(FieldNames.FIELD_OBJECT_ID, own.get(FieldNames.FIELD_OBJECT_ID));
		p.set(FieldNames.FIELD_NAME, own.get(FieldNames.FIELD_NAME));
		p.set("sections", sections);
		assertNotNull("template patch", IOSystem.getActiveContext().getAccessPoint().update(user, p));

		WorkflowTestUtil.Spec spec = WorkflowTestUtil.spec().noExtract().param("prompt.compose", "extraTokens", "{\"secretWord\":\"PELICAN\"}");
		s.build("compose", spec);
		/// Point the compose step at the user's own template (stored as an objectId ref), via the save path REST uses.
		BaseRecord wf = ChatWorkflowUtil.findWorkflowById(user, ChatWorkflowUtil.idOf(s.cfg.get("workflow")));
		stepOf(wf, "compose").setValue("promptTemplateRef", own.get(FieldNames.FIELD_OBJECT_ID));
		Map<String, Object> saved = ChatWorkflowUtil.updateWorkflow(user, wf.get(FieldNames.FIELD_OBJECT_ID), wf);
		assertEquals("saved valid: " + saved.get("errors"), "valid", saved.get("workflowStatus"));

		String wire = s.turn("Hello there, what is the word?");
		logger.info("[WF-TEST] compose wire: " + wire.substring(0, Math.min(400, wire.length())));
		assertTrue("extraTokens filled the token from the step's template", wire.contains("Secret word: PELICAN."));
		assertTrue("the step's template replaced the session template", wire.contains("Workflow template in effect."));
		Map<String, Object> comp = traceStep(s.session(), "compose");
		assertEquals("done", comp.get("status"));
		assertEquals("WF Own Template " + sfx, comp.get("promptTemplate"));
	}

	/// memory.recall: the same memories reach the system prompt with a budget, and do not with budget 0.
	@Test
	public void recallBudgetParamControlsTheWire() throws Exception {
		BaseRecord user = getCreateUser("wfrec" + sfx, getTestOrganization("/Development/ChatWorkflow"));
		String fact = "Senna keeps the brass lighthouse key PELICAN-7 inside her left boot.";

		Session on = new Session(user).build("recallOn", WorkflowTestUtil.spec().noExtract()
			.param("memory.recall", "memoryBudget", 400).param("memory.recall", "memoryInjectionStyle", "systemSection"));
		assertNotNull(MemoryUtil.createMemory(user, fact, fact, MemoryTypeEnumType.FACT, 9, "am7://test/wf/" + sfx, "wf-" + sfx, on.sysChar, on.usrChar));
		String wireOn = on.turn("Senna, where is the lighthouse key?");
		assertTrue("budget 400: the pair memory is in the system prompt", wireOn.contains("PELICAN-7"));
		Map<String, Object> rOn = traceStep(on.session(), "recall");
		assertEquals("done", rOn.get("status"));
		assertEquals(400, ((Map<?, ?>) rOn.get("params")).get("memoryBudget"));

		Session off = new Session(user).build("recallOff", WorkflowTestUtil.spec().noExtract()
			.param("memory.recall", "memoryBudget", 0).param("memory.recall", "memoryInjectionStyle", "systemSection"));
		assertNotNull(MemoryUtil.createMemory(user, fact, fact, MemoryTypeEnumType.FACT, 9, "am7://test/wf2/" + sfx, "wf2-" + sfx, off.sysChar, off.usrChar));
		String wireOff = off.turn("Senna, where is the lighthouse key?");
		assertFalse("budget 0: no memory in the prompt", wireOff.contains("PELICAN-7"));
		Map<String, Object> rOff = traceStep(off.session(), "recall");
		assertEquals("skipped", rOff.get("status"));
	}

	/// memory.extract: the cadence lives in workflowInstance.state[extract].lastAt. The trigger runs before the turn's user
	/// message is appended, so after two turns 2 messages have accrued: every=1 moves the marker, every=5 does not.
	@Test
	@SuppressWarnings("unchecked")
	public void extractCadenceParamMovesTheInstanceMarker() throws Exception {
		BaseRecord user = getCreateUser("wfext" + sfx, getTestOrganization("/Development/ChatWorkflow"));
		Session every1 = new Session(user).build("ext1", WorkflowTestUtil.spec().extractPath().param("memory.extract", "memoryExtractionEvery", 1)
			.param("memory.recall", "memoryBudget", 0));
		every1.turn("I left the spare oars in the boathouse.");
		every1.turn("And the lantern is on the hook by the door.");
		Map<String, Object> st1 = (Map<String, Object>) ((Map<String, Object>) every1.session().get("instance")).get("state");
		logger.info("[WF-TEST] every=1 state=" + st1);
		assertNotNull("every=1: the extract step wrote its marker", st1.get("extract"));
		assertTrue(((Number) ((Map<String, Object>) st1.get("extract")).get("lastAt")).intValue() > 0);

		Session every5 = new Session(user).build("ext5", WorkflowTestUtil.spec().extractPath().param("memory.extract", "memoryExtractionEvery", 5)
			.param("memory.recall", "memoryBudget", 0));
		every5.turn("I left the spare oars in the boathouse.");
		every5.turn("And the lantern is on the hook by the door.");
		Map<String, Object> st5 = (Map<String, Object>) ((Map<String, Object>) every5.session().get("instance")).get("state");
		assertNull("every=5: no marker after two turns", st5 == null ? null : st5.get("extract"));
		assertEquals("trace shows the cadence param", 5, ((Map<?, ?>) traceStep(every5.session(), "extract").get("params")).get("memoryExtractionEvery"));

		assertTrue("reset clears the state", ChatWorkflowUtil.resetInstance(user, every1.chatReq.get(FieldNames.FIELD_OBJECT_ID)));
		Map<String, Object> cleared = (Map<String, Object>) ((Map<String, Object>) every1.session().get("instance")).get("state");
		assertTrue(cleared == null || cleared.isEmpty());
	}

	// ============================================================================================ resolution + denial

	@Test
	public void resolutionOrderAndMissingLibrary() throws Exception {
		OrganizationContext org = getTestOrganization("/Development/ChatWorkflow");
		BaseRecord user = getCreateUser("wfres" + sfx, org);
		BaseRecord stdDir = ChatLibraryUtil.getCreateWorkflowLibrary(user);
		assertNotNull("library dir", stdDir);
		ChatLibraryUtil.populateWorkflowDefaults(org.getAdminUser(), stdDir);
		BaseRecord std = ChatWorkflowUtil.findLibraryWorkflow(user, ChatWorkflowUtil.STANDARD);
		assertNotNull("a user reads the library standard", std);

		Session s = new Session(user).build("res", null);
		assertEquals("no workflow anywhere = library standard", "library", s.session().get("source"));
		assertEquals(std.get(FieldNames.FIELD_OBJECT_ID), ((Map<?, ?>) s.session().get("resolved")).get("objectId"));

		BaseRecord cfgWf = WorkflowTestUtil.create(user, "Res cfg " + sfx, WorkflowTestUtil.spec());
		assertNotNull(WorkflowTestUtil.attachToConfig(user, s.cfg, cfgWf));
		assertEquals("chatConfig", s.session().get("source"));

		BaseRecord sessWf = WorkflowTestUtil.create(user, "Res sess " + sfx, "~/Chat/Workflows/Test", WorkflowTestUtil.spec());
		assertEquals("created in a writable subgroup", "/home/" + user.get(FieldNames.FIELD_NAME) + "/Chat/Workflows/Test", sessWf.get(FieldNames.FIELD_GROUP_PATH));
		ChatWorkflowUtil.setSessionWorkflow(user, s.chatReq.get(FieldNames.FIELD_OBJECT_ID), sessWf.get(FieldNames.FIELD_OBJECT_ID));
		assertEquals("session override wins", "session", s.session().get("source"));
		assertEquals(sessWf.get(FieldNames.FIELD_OBJECT_ID), ((Map<?, ?>) s.session().get("resolved")).get("objectId"));
		ChatWorkflowUtil.setSessionWorkflow(user, s.chatReq.get(FieldNames.FIELD_OBJECT_ID), null);
		assertEquals("cleared override falls back to the chatConfig", "chatConfig", s.session().get("source"));

		/// The library copy is read-only: a user cannot update it.
		try {
			ChatWorkflowUtil.updateWorkflow(user, std.get(FieldNames.FIELD_OBJECT_ID), std);
			fail("a user must not edit the library standard");
		}
		catch (WorkflowException e) {
			assertEquals(403, e.getStatus());
		}
		/// Copy from library works and lands in ~/Chat/Workflows.
		BaseRecord copy = ChatWorkflowUtil.copyWorkflow(user, std.get(FieldNames.FIELD_OBJECT_ID), "My standard " + sfx, null);
		assertEquals("/home/" + user.get(FieldNames.FIELD_NAME) + "/Chat/Workflows", copy.get(FieldNames.FIELD_GROUP_PATH));
		assertEquals("valid", copy.get("workflowStatus"));

		/// A fresh organization with no chat library: the turn is refused with 409, nothing is created.
		OrganizationContext bare = getTestOrganization("/Development/ChatWorkflowBare" + sfx);
		BaseRecord bareUser = getCreateUser("wfbare" + sfx, bare);
		try {
			ChatWorkflowUtil.resolveWorkflow(bareUser, null, null);
			fail("no library = 409");
		}
		catch (WorkflowException e) {
			assertEquals(409, e.getStatus());
			assertTrue(e.getMessage().contains("not initialized"));
		}
		assertNull("the read did not create the library", ChatLibraryUtil.findLibraryDir(bareUser, ChatLibraryUtil.LIBRARY_WORKFLOWS));
	}

	@Test
	public void secondUserIsDenied() throws Exception {
		OrganizationContext org = getTestOrganization("/Development/ChatWorkflow");
		BaseRecord owner = getCreateUser("wfown" + sfx, org);
		BaseRecord other = getCreateUser("wfoth" + sfx, org);
		BaseRecord wf = WorkflowTestUtil.create(owner, "Private " + sfx, WorkflowTestUtil.spec());
		assertNotNull(wf);
		String oid = wf.get(FieldNames.FIELD_OBJECT_ID);

		assertNull("other user cannot read it", ChatWorkflowUtil.findWorkflow(other, oid));
		try { ChatWorkflowUtil.updateWorkflow(other, oid, wf); fail("update"); } catch (WorkflowException e) { assertEquals(404, e.getStatus()); }
		try { ChatWorkflowUtil.copyWorkflow(other, oid, null, null); fail("copy"); } catch (WorkflowException e) { assertEquals(404, e.getStatus()); }

		/// The other user's own session cannot be pointed at it ...
		Session s = new Session(other).build("deny", WorkflowTestUtil.spec());
		try { ChatWorkflowUtil.setSessionWorkflow(other, s.chatReq.get(FieldNames.FIELD_OBJECT_ID), oid); fail("override"); }
		catch (WorkflowException e) { assertEquals(403, e.getStatus()); }
		/// ... the owner cannot touch the other user's session ...
		try { ChatWorkflowUtil.setSessionWorkflow(owner, s.chatReq.get(FieldNames.FIELD_OBJECT_ID), oid); fail("foreign session"); }
		catch (WorkflowException e) { assertEquals(404, e.getStatus()); }
		/// ... and a chatConfig that references it (a stale or shared reference) resolves to 403, not a silent fallback.
		BaseRecord cfg = RecordFactory.newInstance(OlioModelNames.MODEL_CHAT_CONFIG);
		cfg.set("workflow", wf);
		try { ChatWorkflowUtil.resolveWorkflow(other, null, cfg); fail("resolve"); }
		catch (WorkflowException e) { assertEquals(403, e.getStatus()); }
		/// The dry run is refused too.
		try { ChatWorkflowUtil.dryRun(other, oid, s.chatReq.get(FieldNames.FIELD_OBJECT_ID), "hi"); fail("dryrun"); }
		catch (WorkflowException e) { assertEquals(404, e.getStatus()); }
	}

	/// Dry run: PRE only, nothing persisted, no generation; the composed wire messages and slots come back.
	@Test
	@SuppressWarnings("unchecked")
	public void dryRunComposesWithoutGenerating() throws Exception {
		BaseRecord user = getCreateUser("wfdry" + sfx, getTestOrganization("/Development/ChatWorkflow"));
		Session s = new Session(user).build("dry", WorkflowTestUtil.spec().noExtract().param("prompt.compose", "extraTokens", "{}"));
		BaseRecord wf = ChatWorkflowUtil.findWorkflowById(user, ChatWorkflowUtil.idOf(s.cfg.get("workflow")));
		CAPTURED.clear();
		Map<String, Object> out = ChatWorkflowUtil.dryRun(user, wf.get(FieldNames.FIELD_OBJECT_ID), s.chatReq.get(FieldNames.FIELD_OBJECT_ID), "Dry run message 42");
		assertTrue("no errors: " + out.get("errors"), ((List<?>) out.get("errors")).isEmpty());
		List<Map<String, Object>> msgs = (List<Map<String, Object>>) out.get("messages");
		assertEquals("system", msgs.get(0).get("role"));
		assertTrue("the composed request ends with the user message", String.valueOf(msgs.get(msgs.size() - 1).get("content")).contains("Dry run message 42"));
		Thread.sleep(500);
		assertTrue("no wire call was made", CAPTURED.stream().noneMatch(c -> c.contains("Dry run message 42")));
		assertNull("no instance was created", s.session().get("instance"));
		List<Map<String, Object>> trace = (List<Map<String, Object>>) out.get("trace");
		assertTrue("only pre steps ran", trace.stream().allMatch(t -> "pre".equals(t.get("phase"))));
		assertEquals("skipped", trace.stream().filter(t -> "event".equals(t.get("key"))).findFirst().get().get("status"));
	}

	private static int apparelCount(BaseRecord user) {
		org.cote.accountmanager.io.Query q = org.cote.accountmanager.io.QueryUtil.createQuery(OlioModelNames.MODEL_APPAREL, FieldNames.FIELD_OWNER_ID, user.get(FieldNames.FIELD_ID));
		q.field(FieldNames.FIELD_ORGANIZATION_ID, user.get(FieldNames.FIELD_ORGANIZATION_ID));
		q.setCache(false);
		return IOSystem.getActiveContext().getSearch().count(q);
	}

	/// A dry run persists nothing, including the writes wardrobe tokens make. Positive control: the same token in a real
	/// turn does create apparel, so an unchanged count after the dry run is evidence, not a setup that cannot write.
	@Test
	@SuppressWarnings("unchecked")
	public void dryRunDoesNotApplyWardrobeTokens() throws Exception {
		BaseRecord user = getCreateUser("wfdrw" + sfx, getTestOrganization("/Development/ChatWorkflow"));
		Session s = new Session(user).build("dryWardrobe", WorkflowTestUtil.spec().noExtract().param("memory.recall", "memoryBudget", 0));
		BaseRecord wf = ChatWorkflowUtil.findWorkflowById(user, ChatWorkflowUtil.idOf(s.cfg.get("workflow")));
		String msg = "Getting ready. ${outfit:boxers,tuxedo pants,tuxedo jacket,tuxedo shirt,shoes}";
		int before = apparelCount(user);
		Map<String, Object> out = ChatWorkflowUtil.dryRun(user, wf.get(FieldNames.FIELD_OBJECT_ID), s.chatReq.get(FieldNames.FIELD_OBJECT_ID), msg);
		assertTrue("no errors: " + out.get("errors"), ((List<?>) out.get("errors")).isEmpty());
		assertEquals("the dry run created no apparel", before, apparelCount(user));
		List<Map<String, Object>> msgs = (List<Map<String, Object>>) out.get("messages");
		assertTrue("the token was left unapplied", String.valueOf(msgs.get(msgs.size() - 1).get("content")).contains("${outfit:boxers"));

		ChatRequest wire = new ChatRequest();
		wire.setValue(FieldNames.FIELD_OBJECT_ID, s.chatReq.get(FieldNames.FIELD_OBJECT_ID));
		wire.setMessage(msg);
		wire.setUid(UUID.randomUUID().toString());
		assertEquals(ChatTurnRunner.TurnResult.Status.RAN, ChatTurnRunner.run(user, wire, false, ChatTurnRunner.Mode.BUFFER, null).getStatus());
		quiesce();
		int after = apparelCount(user);
		logger.info("[WF-TEST] apparel before=" + before + " after real turn=" + after);
		assertTrue("positive control: a real turn applies the token", after > before);
	}

	/// A workflow that a session and its chatConfig still point at is deleted: the session stays readable, a deleted
	/// reference reads as no reference (measured: the session/config workflow come back null), so the session resolves to
	/// the library standard and a turn runs on it; the override can still be cleared.
	@Test
	public void deletedWorkflowStillReferencedBySessionAndConfig() throws Exception {
		BaseRecord user = getCreateUser("wfdel" + sfx, getTestOrganization("/Development/ChatWorkflow"));
		Session s = new Session(user).build("deleted", WorkflowTestUtil.spec().noExtract());
		String sessOid = s.chatReq.get(FieldNames.FIELD_OBJECT_ID);
		BaseRecord cfgWf = ChatWorkflowUtil.findWorkflowById(user, ChatWorkflowUtil.idOf(s.cfg.get("workflow")));
		BaseRecord sessWf = WorkflowTestUtil.create(user, "Del sess " + sfx, WorkflowTestUtil.spec().noExtract());
		ChatWorkflowUtil.setSessionWorkflow(user, sessOid, sessWf.get(FieldNames.FIELD_OBJECT_ID));
		assertEquals("session", s.session().get("source"));

		assertTrue("delete session workflow", IOSystem.getActiveContext().getAccessPoint().delete(user, sessWf));
		assertTrue("delete config workflow", IOSystem.getActiveContext().getAccessPoint().delete(user, cfgWf));

		Map<String, Object> info = s.session();
		logger.info("[WF-TEST] deleted-workflow session info: " + info);
		assertNull("the deleted session workflow is gone", info.get("session"));
		assertNull("the deleted config workflow is gone", info.get("chatConfigWorkflow"));
		assertEquals("falls back to the library standard", "library", info.get("source"));
		assertEquals(ChatWorkflowUtil.STANDARD, ((Map<?, ?>) info.get("resolved")).get("name"));

		ChatRequest wire = new ChatRequest();
		wire.setValue(FieldNames.FIELD_OBJECT_ID, sessOid);
		wire.setMessage("Is anyone there?");
		wire.setUid(UUID.randomUUID().toString());
		ChatTurnRunner.TurnResult r = ChatTurnRunner.run(user, wire, false, ChatTurnRunner.Mode.BUFFER, null);
		assertEquals("the turn runs on the library standard", ChatTurnRunner.TurnResult.Status.RAN, r.getStatus());
		quiesce();
		assertEquals(ChatWorkflowUtil.STANDARD, ((Map<?, ?>) ((Map<?, ?>) ((Map<?, ?>) s.session().get("instance")).get("lastTrace")).get("workflow")).get("name"));

		/// Clearing the override still works on the session that points at a deleted workflow.
		ChatWorkflowUtil.setSessionWorkflow(user, sessOid, null);
		assertNull("override cleared", s.session().get("session"));
	}

	/// A chatConfig shared with another user while its workflow stays private: the reader can still read the config
	/// (its workflow reference must not make the whole config unreadable), and resolving it is the designed 403.
	@Test
	public void sharedConfigWithPrivateWorkflowIsReadableAndResolvesTo403() throws Exception {
		OrganizationContext octx = getTestOrganization("/Development/ChatWorkflow");
		BaseRecord owner = getCreateUser("wfshr" + sfx, octx);
		BaseRecord reader = getCreateUser("wfrdr" + sfx, octx);
		Session s = new Session(owner).build("shared", WorkflowTestUtil.spec().noExtract());
		long gid = s.cfg.get(FieldNames.FIELD_GROUP_ID);
		BaseRecord dir = IOSystem.getActiveContext().getSearch().findRecord(org.cote.accountmanager.io.QueryUtil.createQuery(org.cote.accountmanager.schema.ModelNames.MODEL_GROUP, FieldNames.FIELD_ID, gid));
		assertNotNull("config group", dir);
		long orgId = owner.get(FieldNames.FIELD_ORGANIZATION_ID);
		BaseRecord rg = org.cote.accountmanager.schema.AccessSchema.getSystemPermission(org.cote.accountmanager.schema.AccessSchema.SYSTEM_PERMISSION_READ, org.cote.accountmanager.schema.type.PermissionEnumType.GROUP.toString(), orgId);
		BaseRecord rd = org.cote.accountmanager.schema.AccessSchema.getSystemPermission(org.cote.accountmanager.schema.AccessSchema.SYSTEM_PERMISSION_READ, org.cote.accountmanager.schema.type.PermissionEnumType.DATA.toString(), orgId);
		assertTrue("grant Read/GROUP", IOSystem.getActiveContext().getMemberUtil().member(owner, dir, reader, rg, true));
		assertTrue("grant Read/DATA", IOSystem.getActiveContext().getMemberUtil().member(owner, dir, reader, rd, true));
		org.cote.accountmanager.cache.CacheUtil.clearCache();

		org.cote.accountmanager.io.Query q = org.cote.accountmanager.io.QueryUtil.createQuery(OlioModelNames.MODEL_CHAT_CONFIG, FieldNames.FIELD_OBJECT_ID, s.cfg.get(FieldNames.FIELD_OBJECT_ID));
		q.field(FieldNames.FIELD_ORGANIZATION_ID, orgId);
		q.setRequest(new String[] {FieldNames.FIELD_ID, FieldNames.FIELD_OBJECT_ID, FieldNames.FIELD_NAME, FieldNames.FIELD_GROUP_ID, "workflow"});
		q.setCache(false);
		BaseRecord seen = IOSystem.getActiveContext().getAccessPoint().find(reader, q);
		assertNotNull("the reader can read the shared config despite its private workflow", seen);
		assertNull("the reader cannot read the workflow itself", ChatWorkflowUtil.findWorkflowById(reader, ChatWorkflowUtil.idOf(s.cfg.get("workflow"))));
		try {
			ChatWorkflowUtil.resolveWorkflow(reader, null, seen);
			fail("an unreadable workflow on a readable config must not silently fall back");
		}
		catch (WorkflowException e) {
			assertEquals(403, e.getStatus());
		}
	}

	// ============================================================================================ deferred remote (§10.1 #21)

	/// A session whose OWN workflow (chatRequest.workflow) points prompt.compose at a template with ${secretWord} and
	/// fills it from extraTokens, so the step's params are visible on the wire.
	private Session secretWordSession(BaseRecord user, String tag, String word) throws Exception {
		Session s = new Session(user).build(tag, WorkflowTestUtil.spec().noExtract());
		BaseRecord own = s.template("openChat", "WF Secret Template " + tag + " " + sfx);
		List<BaseRecord> sections = own.get("sections");
		sections.get(0).setValue("lines", new ArrayList<>(List.of("Secret word: ${secretWord}.", "Session workflow in effect.")));
		BaseRecord p = RecordFactory.newInstance(OlioModelNames.MODEL_PROMPT_TEMPLATE, new String[] {FieldNames.FIELD_ID, FieldNames.FIELD_OBJECT_ID, FieldNames.FIELD_NAME, "sections"});
		p.set(FieldNames.FIELD_ID, own.get(FieldNames.FIELD_ID));
		p.set(FieldNames.FIELD_OBJECT_ID, own.get(FieldNames.FIELD_OBJECT_ID));
		p.set(FieldNames.FIELD_NAME, own.get(FieldNames.FIELD_NAME));
		p.set("sections", sections);
		assertNotNull("template patch", IOSystem.getActiveContext().getAccessPoint().update(user, p));
		BaseRecord sessWf = WorkflowTestUtil.create(user, "WF Session Workflow " + tag + " " + sfx,
			WorkflowTestUtil.spec().noExtract().param("prompt.compose", "extraTokens", "{\"secretWord\":\"" + word + "\"}"));
		assertNotNull("session workflow", sessWf);
		BaseRecord full = ChatWorkflowUtil.findWorkflow(user, sessWf.get(FieldNames.FIELD_OBJECT_ID));
		stepOf(full, "compose").setValue("promptTemplateRef", own.get(FieldNames.FIELD_OBJECT_ID));
		Map<String, Object> saved = ChatWorkflowUtil.updateWorkflow(user, full.get(FieldNames.FIELD_OBJECT_ID), full);
		assertEquals("saved valid: " + saved.get("errors"), "valid", saved.get("workflowStatus"));
		assertTrue(ChatWorkflowUtil.setSessionWorkflow(user, s.chatReq.get(FieldNames.FIELD_OBJECT_ID), full.get(FieldNames.FIELD_OBJECT_ID)));
		return s;
	}

	@SuppressWarnings("unchecked")
	private static Map<String, Object> lastTrace(Map<String, Object> session) {
		Map<String, Object> inst = (Map<String, Object>) session.get("instance");
		assertNotNull("workflow instance exists after a turn", inst);
		return (Map<String, Object>) inst.get("lastTrace");
	}

	private static int turnCount(Map<String, Object> session) {
		@SuppressWarnings("unchecked")
		Map<String, Object> inst = (Map<String, Object>) session.get("instance");
		assertNotNull("workflow instance exists after a turn", inst);
		return ((Number) inst.get("turnCount")).intValue();
	}

	/// task.defer.remote (REST turn): the reply is generated by the system task worker (the REAL SystemTaskQueue loop in
	/// local-poll mode, which builds its Chat from the task with no principal), while the session's own workflow runs on
	/// the origin as the user: its compose params reach the wire the worker sends, its instance counts the turns, and its
	/// trace says source=session and that generation was deferred.
	@Test
	@SuppressWarnings("unchecked")
	public void deferredRemoteTurnRunsTheSessionWorkflow() throws Exception {
		BaseRecord user = getCreateUser("wfdef" + sfx, getTestOrganization("/Development/ChatWorkflow"));
		Session s = secretWordSession(user, "defer", "CORMORANT");
		boolean priorRemote = IOSystem.getActiveContext().getTaskQueue().isRemotePoll();
		boolean priorLocal = IOSystem.getActiveContext().getTaskQueue().isLocalPoll();
		IOSystem.getActiveContext().getTaskQueue().setRemotePoll(false);
		IOSystem.getActiveContext().getTaskQueue().setLocalPoll(true);
		try {
			String wire1 = s.turn("Hello, what is the secret word?", true);
			logger.info("[WF-TEST] deferred wire: " + wire1.substring(0, Math.min(400, wire1.length())));
			assertTrue("the session workflow's compose params reached the deferred wire", wire1.contains("Secret word: CORMORANT."));
			Map<String, Object> sess1 = s.session();
			assertEquals("session", sess1.get("source"));
			assertEquals("first deferred turn counted", 1, turnCount(sess1));
			Map<String, Object> t1 = lastTrace(sess1);
			assertEquals("session", ((Map<String, Object>) t1.get("workflow")).get("source"));
			assertEquals(Boolean.TRUE, t1.get("deferred"));
			Map<String, Object> gen = traceStep(sess1, "generate");
			assertNotNull("the generate step is in the trace", gen);
			assertEquals("done", gen.get("status"));
			assertNotNull("the reply came back from the worker and was recorded", s.lastResult.getResponse());
			assertTrue("POST ran on the origin: the session was saved with the reply",
				s.lastResult.getResponse().getMessages().size() >= 2);

			s.turn("And again?", true);
			assertEquals("second deferred turn counted", 2, turnCount(s.session()));
		}
		finally {
			IOSystem.getActiveContext().getTaskQueue().setLocalPoll(priorLocal);
			IOSystem.getActiveContext().getTaskQueue().setRemotePoll(priorRemote);
		}
	}

	/// task.defer.remote over the WebSocket path (ChatListener, STREAM): the same session workflow runs, the worker's
	/// reply reaches the client as one update followed by chatComplete, and the turn is persisted.
	@Test
	public void deferredRemoteStreamTurnRunsTheSessionWorkflowAndCompletes() throws Exception {
		BaseRecord user = getCreateUser("wfdfs" + sfx, getTestOrganization("/Development/ChatWorkflow"));
		Session s = secretWordSession(user, "deferStream", "GANNET");
		java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1);
		List<String> updates = new CopyOnWriteArrayList<>();
		List<String> errors = new CopyOnWriteArrayList<>();
		org.cote.accountmanager.olio.llm.ChatListener listener = new org.cote.accountmanager.olio.llm.ChatListener();
		listener.setDeferRemote(true);
		listener.addChatHandler(new org.cote.accountmanager.olio.llm.IChatHandler() {
			@Override public void onChatComplete(BaseRecord u, org.cote.accountmanager.olio.llm.OpenAIRequest r, org.cote.accountmanager.olio.llm.OpenAIResponse resp) { done.countDown(); }
			@Override public void onChatUpdate(BaseRecord u, org.cote.accountmanager.olio.llm.OpenAIRequest r, org.cote.accountmanager.olio.llm.OpenAIResponse resp, String msg) { updates.add(msg); }
			@Override public void onChatError(BaseRecord u, org.cote.accountmanager.olio.llm.OpenAIRequest r, org.cote.accountmanager.olio.llm.OpenAIResponse resp, String msg) { errors.add(msg); done.countDown(); }
			@Override public void onChatStart(BaseRecord u, ChatRequest cr, org.cote.accountmanager.olio.llm.OpenAIRequest r) { }
		});
		boolean priorRemote = IOSystem.getActiveContext().getTaskQueue().isRemotePoll();
		boolean priorLocal = IOSystem.getActiveContext().getTaskQueue().isLocalPoll();
		IOSystem.getActiveContext().getTaskQueue().setRemotePoll(false);
		IOSystem.getActiveContext().getTaskQueue().setLocalPoll(true);
		try {
			CAPTURED.clear();
			ChatRequest wire = new ChatRequest();
			wire.setValue(FieldNames.FIELD_OBJECT_ID, s.chatReq.get(FieldNames.FIELD_OBJECT_ID));
			wire.setMessage("Hello over the socket, what is the word?");
			wire.setUid(UUID.randomUUID().toString());
			assertNotNull("the stream turn was admitted", listener.sendMessageToServer(user, wire));
			assertTrue("chatComplete fired", done.await(90, TimeUnit.SECONDS));
			quiesce();
			assertTrue("no chatError: " + errors, errors.isEmpty());
			assertEquals("one update carried the deferred reply", 1, updates.size());
			assertTrue("the session workflow's compose params reached the deferred wire",
				CAPTURED.stream().anyMatch(w -> w.contains("Secret word: GANNET.")));
			Map<String, Object> sess = s.session();
			assertEquals("session", sess.get("source"));
			assertEquals(1, turnCount(sess));
			assertEquals(Boolean.TRUE, lastTrace(sess).get("deferred"));
		}
		finally {
			IOSystem.getActiveContext().getTaskQueue().setLocalPoll(priorLocal);
			IOSystem.getActiveContext().getTaskQueue().setRemotePoll(priorRemote);
		}
	}

	/// task.poll.remote: the worker fetches tasks from /rest/task/activate, which serializes them with the foreign
	/// unfiltered module, and reads them back as LooseRecords with the unfiltered module (SystemTaskQueue). The task
	/// built for a deferred generation must survive that round trip: the worker's Chat, which has no user and so cannot
	/// load the connection, takes serverUrl, apiKey and dialect from the carried snapshot and reaches the server.
	@Test
	public void deferredTaskSurvivesTheRemotePollWire() throws Exception {
		BaseRecord user = getCreateUser("wfwire" + sfx, getTestOrganization("/Development/ChatWorkflow"));
		String key = "wire-key-" + sfx;
		Session s = new Session(user);
		s.connection = new OlioTestUtil.ConnectionTarget("emulator://" + SET, key, ConnectionDialectEnumType.EMULATOR, null, 60);
		s.build("wire", new WorkflowTestUtil.Spec());
		org.cote.accountmanager.olio.llm.Chat origin = new org.cote.accountmanager.olio.llm.Chat(user, s.cfg, s.ptpl);
		assertEquals("the origin read the key from its connection", key, origin.getAuthorizationToken());

		org.cote.accountmanager.olio.llm.OpenAIRequest req = origin.newRequest(MODEL);
		org.cote.accountmanager.olio.llm.OpenAIMessage msg = new org.cote.accountmanager.olio.llm.OpenAIMessage();
		msg.setRole("user");
		msg.setContent("Across the wire: hello.");
		req.addMessage(msg);
		BaseRecord task = org.cote.accountmanager.olio.OlioTaskAgent.createTaskRequest(req, WorkflowTestUtil.remoteTaskConfig(origin));

		String json = org.cote.accountmanager.util.JSONUtil.exportObject(List.of(task), org.cote.accountmanager.record.RecordSerializerConfig.getForeignUnfilteredModule());
		assertFalse("the activate payload is not empty", json == null || json.isBlank());
		List<BaseRecord> polled = org.cote.accountmanager.util.JSONUtil.getList(json, org.cote.accountmanager.record.LooseRecord.class,
			org.cote.accountmanager.record.RecordDeserializerConfig.getUnfilteredModule());
		assertNotNull("the worker parsed the activate payload", polled);
		assertEquals(1, polled.size());

		BaseRecord wcfg = polled.get(0).get("data");
		assertNotNull("the chatConfig crossed the wire", wcfg);
		org.cote.accountmanager.olio.llm.Chat worker = new org.cote.accountmanager.olio.llm.Chat(null, wcfg, null);
		assertEquals("serverUrl crossed the wire", "emulator://" + SET, worker.getServerUrl());
		assertEquals("the api key crossed the wire", key, worker.getAuthorizationToken());

		CAPTURED.clear();
		BaseRecord resp = org.cote.accountmanager.olio.OlioTaskAgent.evaluateTaskResponse(polled.get(0));
		Object rtype = resp.getEnum("responseType");
		assertEquals("the worker answered the polled task", "INFO", String.valueOf(rtype));
		assertNotNull("the task response carries the reply", resp.get("taskModel"));
		assertTrue("the worker's request reached the server: " + CAPTURED,
			CAPTURED.stream().anyMatch(w -> w.contains("Across the wire: hello.")));
	}

	// ============================================================================================ verifier fixes (§10.1)

	/// A parallel step that ignores the interrupt and keeps running after the engine timed it out; it writes a slot and an
	/// accumulator when it finally finishes.
	static final class LateWriter implements IWorkflowStep {
		final StepDescriptor d = new StepDescriptor("test.late", "test.late", "Test", WorkflowEngine.PHASE_PRE, "test")
			.param(ParamDef.of("ms", ParamDef.T_INT, "ms", 0, "run").range(0, 10000)).parallel();
		final java.util.concurrent.CountDownLatch finished = new java.util.concurrent.CountDownLatch(1);
		@Override public StepDescriptor descriptor() { return d; }
		@Override public StepResult execute(TurnContext ctx, StepInstance step) {
			long end = System.currentTimeMillis() + step.intParam("ms");
			while (System.currentTimeMillis() < end) {
				try {
					Thread.sleep(50);
				}
				catch (InterruptedException e) {
					/// deliberately ignored: this step models one that does not honour cancellation
				}
			}
			ctx.put("test.late", "written by " + step.getKey());
			ctx.accumulate("test.lateAcc", step.getOrdinal(), List.of(step.getKey()));
			finished.countDown();
			return StepResult.done();
		}
	}

	private static Map<String, Boolean> allActive(List<StepInstance> steps) {
		Map<String, Boolean> active = new java.util.HashMap<>();
		for (StepInstance si : steps) active.put(si.getKey(), true);
		return active;
	}

	@Test
	public void timedOutParallelStepCannotWriteAfterItSettles() throws Exception {
		LateWriter late = new LateWriter();
		reg(late);
		/// Positive control: within its timeout the same step's writes land.
		BaseRecord quick = step("quick", "test.late", 10, "{\"ms\":100}");
		quick.set("timeoutSeconds", 5);
		BaseRecord wfQuick = graph(List.of(quick), List.of());
		TurnContext c1 = new TurnContext(null, null, null, "hi", TurnContext.Mode.DRY_RUN, null);
		c1.setWorkflow(wfQuick);
		List<StepInstance> s1 = WorkflowEngine.resolveSteps(null, wfQuick);
		WorkflowEngine.runPhase(c1, s1, WorkflowEngine.PHASE_PRE, allActive(s1), System.currentTimeMillis());
		assertEquals("written by quick", c1.get("test.late"));

		/// Timed out after 1 s, keeps running for 2.5 s, then tries to write.
		LateWriter late2 = new LateWriter();
		WorkflowStepRegistry.register(late2);
		BaseRecord slow = step("slow", "test.late", 10, "{\"ms\":2500}");
		slow.set("timeoutSeconds", 1);
		BaseRecord wf = graph(List.of(slow), List.of());
		TurnContext ctx = new TurnContext(null, null, null, "hi", TurnContext.Mode.DRY_RUN, null);
		ctx.setWorkflow(wf);
		List<StepInstance> steps = WorkflowEngine.resolveSteps(null, wf);
		long t0 = System.currentTimeMillis();
		WorkflowEngine.runPhase(ctx, steps, WorkflowEngine.PHASE_PRE, allActive(steps), t0);
		long phaseMs = System.currentTimeMillis() - t0;
		assertTrue("the phase ended at the timeout, not when the step finished: " + phaseMs, phaseMs < 2300);
		Map<String, Object> tr = ctx.getTrace().stream().filter(e -> "slow".equals(e.get("key"))).findFirst().get();
		assertEquals("failed", tr.get("status"));
		assertTrue(String.valueOf(tr.get("reason")).contains("timed out"));

		assertTrue("the step really kept running and reached its writes", late2.finished.await(10, TimeUnit.SECONDS));
		assertNull("its slot write after settling was dropped", ctx.get("test.late"));
		assertTrue("its accumulator write after settling was dropped", ctx.getAccumulated("test.lateAcc").isEmpty());
		assertEquals("the trace still has exactly one entry for it", 1, ctx.getTrace().stream().filter(e -> "slow".equals(e.get("key"))).count());
	}

	/// A generate step that fails (onError=fail, the generate default).
	static final class FailingGenerate implements IWorkflowStep {
		final StepDescriptor d = new StepDescriptor("test.genfail", "test.genfail", "Test", WorkflowEngine.PHASE_GENERATE, "test");
		@Override public StepDescriptor descriptor() { return d; }
		@Override public StepResult execute(TurnContext ctx, StepInstance step) { return StepResult.failed("generation refused by the test"); }
	}

	/// Replace the session config workflow's step `key` with `type` and save it as the user.
	private static void swapStepType(BaseRecord user, Session s, String key, String type) throws Exception {
		BaseRecord wf = ChatWorkflowUtil.findWorkflowById(user, ChatWorkflowUtil.idOf(s.cfg.get("workflow")));
		stepOf(wf, key).setValue("stepType", type);
		Map<String, Object> saved = ChatWorkflowUtil.updateWorkflow(user, wf.get(FieldNames.FIELD_OBJECT_ID), wf);
		assertEquals("saved valid: " + saved.get("errors"), "valid", saved.get("workflowStatus"));
	}

	@Test
	public void failedGenerateStillSavesTraceAndTurnCount() throws Exception {
		reg(new FailingGenerate());
		BaseRecord user = getCreateUser("wfgfl" + sfx, getTestOrganization("/Development/ChatWorkflow"));
		Session s = new Session(user).build("genfail", WorkflowTestUtil.spec().noExtract());
		swapStepType(user, s, "generate", "test.genfail");
		for (int i = 1; i <= 2; i++) {
			ChatRequest wire = new ChatRequest();
			wire.setValue(FieldNames.FIELD_OBJECT_ID, s.chatReq.get(FieldNames.FIELD_OBJECT_ID));
			wire.setMessage("Hello " + i);
			wire.setUid(UUID.randomUUID().toString());
			try {
				ChatTurnRunner.run(user, wire, false, ChatTurnRunner.Mode.BUFFER, null);
				fail("a failed generate step ends a REST turn with an error");
			}
			catch (WorkflowException e) {
				assertEquals(500, e.getStatus());
			}
			Map<String, Object> sess = s.session();
			assertEquals("the failed turn " + i + " was still counted", i, turnCount(sess));
			Map<String, Object> gen = traceStep(sess, "generate");
			assertNotNull("the failed turn's trace was saved", gen);
			assertEquals("failed", gen.get("status"));
			assertNull("POST did not run", traceStep(sess, "save"));
		}
	}

	/// A streamed turn whose stream fails (the connection refuses): no POST, but the turn is counted and its trace says
	/// the generation failed.
	@Test
	public void streamErrorStillSavesTraceAndTurnCount() throws Exception {
		BaseRecord user = getCreateUser("wfser" + sfx, getTestOrganization("/Development/ChatWorkflow"));
		Session s = new Session(user);
		/// Port 9 (discard) on loopback: nothing listens, the connection is refused at once.
		s.connection = new OlioTestUtil.ConnectionTarget("http://127.0.0.1:9", null, ConnectionDialectEnumType.OLLAMA, null, 5);
		s.build("streamErr", WorkflowTestUtil.spec().noExtract());
		java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1);
		List<String> errors = new CopyOnWriteArrayList<>();
		org.cote.accountmanager.olio.llm.ChatListener listener = new org.cote.accountmanager.olio.llm.ChatListener();
		listener.addChatHandler(new org.cote.accountmanager.olio.llm.IChatHandler() {
			@Override public void onChatComplete(BaseRecord u, org.cote.accountmanager.olio.llm.OpenAIRequest r, org.cote.accountmanager.olio.llm.OpenAIResponse resp) { done.countDown(); }
			@Override public void onChatUpdate(BaseRecord u, org.cote.accountmanager.olio.llm.OpenAIRequest r, org.cote.accountmanager.olio.llm.OpenAIResponse resp, String msg) { }
			@Override public void onChatError(BaseRecord u, org.cote.accountmanager.olio.llm.OpenAIRequest r, org.cote.accountmanager.olio.llm.OpenAIResponse resp, String msg) { errors.add(msg); done.countDown(); }
			@Override public void onChatStart(BaseRecord u, ChatRequest cr, org.cote.accountmanager.olio.llm.OpenAIRequest r) { }
		});
		ChatRequest wire = new ChatRequest();
		wire.setValue(FieldNames.FIELD_OBJECT_ID, s.chatReq.get(FieldNames.FIELD_OBJECT_ID));
		wire.setMessage("Is anyone there?");
		wire.setUid(UUID.randomUUID().toString());
		listener.sendMessageToServer(user, wire);
		assertTrue("the stream ended", done.await(120, TimeUnit.SECONDS));
		logger.info("[WF-TEST] stream error(s): " + errors);
		assertFalse("the client got chatError", errors.isEmpty());
		Map<String, Object> sess = null;
		/// The abort runs on the error thread just before chatError; allow the end-of-turn PATCH to land.
		for (int i = 0; i < 50; i++) {
			sess = s.session();
			@SuppressWarnings("unchecked")
			Map<String, Object> inst = (Map<String, Object>) sess.get("instance");
			if (inst != null && inst.get("turnCount") != null && ((Number) inst.get("turnCount")).intValue() > 0) break;
			Thread.sleep(200);
		}
		assertEquals("the failed stream turn was counted", 1, turnCount(sess));
		Map<String, Object> gen = traceStep(sess, "generate");
		assertNotNull(gen);
		assertEquals("failed", gen.get("status"));
		assertTrue("reason: " + gen.get("reason"), String.valueOf(gen.get("reason")).startsWith("stream error"));
		assertNull("POST did not run", traceStep(sess, "save"));
	}

	/// A PRE step that deletes the turn's bound workflow instance, so the end-of-turn PATCH fails.
	static final class DropInstance implements IWorkflowStep {
		final StepDescriptor d = new StepDescriptor("test.dropInstance", "test.dropInstance", "Test", WorkflowEngine.PHASE_PRE, "test");
		@Override public StepDescriptor descriptor() { return d; }
		@Override public StepResult execute(TurnContext ctx, StepInstance step) {
			BaseRecord inst = ctx.getInstance();
			if (inst == null) return StepResult.failed("no instance bound");
			boolean del = IOSystem.getActiveContext().getAccessPoint().delete(ctx.getUser(), inst);
			return StepResult.done().detail("deleted", del).detail("objectId", inst.get(FieldNames.FIELD_OBJECT_ID));
		}
	}

	@Test
	@SuppressWarnings("unchecked")
	public void failedTurnWriteIsRepairedOntoAReResolvedInstance() throws Exception {
		reg(new DropInstance());
		BaseRecord user = getCreateUser("wfrep" + sfx, getTestOrganization("/Development/ChatWorkflow"));
		Session s = new Session(user).build("repair", WorkflowTestUtil.spec().noExtract());
		BaseRecord wf = ChatWorkflowUtil.findWorkflowById(user, ChatWorkflowUtil.idOf(s.cfg.get("workflow")));
		List<BaseRecord> steps = new ArrayList<>(wf.get("steps"));
		steps.add(step("drop", "test.dropInstance", 1, "{}"));
		wf.setValue("steps", steps);
		Map<String, Object> saved = ChatWorkflowUtil.updateWorkflow(user, wf.get(FieldNames.FIELD_OBJECT_ID), wf);
		assertEquals("saved valid: " + saved.get("errors"), "valid", saved.get("workflowStatus"));

		for (int i = 1; i <= 2; i++) {
			s.turn("Turn " + i + " here.");
			Map<String, Object> sess = s.session();
			Map<String, Object> drop = traceStep(sess, "drop");
			assertEquals("done", drop.get("status"));
			Map<String, Object> detail = (Map<String, Object>) drop.get("detail");
			assertEquals("the bound instance was deleted mid-turn", Boolean.TRUE, detail.get("deleted"));
			Map<String, Object> inst = (Map<String, Object>) sess.get("instance");
			assertFalse("the turn was written to a different (re-resolved) instance", detail.get("objectId").equals(inst.get("objectId")));
			assertEquals("turn " + i + " was counted on the re-resolved instance", i, turnCount(sess));
		}
	}

	/// runTurn resolves the workflow's steps once and validates those (it used to resolve again inside validate).
	@Test
	public void runTurnResolvesStepsOnce() throws Exception {
		BaseRecord user = getCreateUser("wfone" + sfx, getTestOrganization("/Development/ChatWorkflow"));
		Session s = new Session(user).build("once", WorkflowTestUtil.spec().noExtract());
		String oid = s.chatReq.get(FieldNames.FIELD_OBJECT_ID);
		ChatUtil.ChatAdmission adm = ChatUtil.admitChatRequest(user, oid, "Count me once.", null);
		assertNotNull(adm.getRequest());
		org.cote.accountmanager.olio.llm.Chat chat = ChatUtil.getChat(user, adm.getChatRequest(), false);
		chat.setChatRequestObjectId(oid);
		adm.getRequest().setStream(false);
		TurnContext ctx = new TurnContext(user, chat, adm.getRequest(), "Count me once.", TurnContext.Mode.BUFFER, oid);
		ctx.setChatRequest(adm.getChatRequest());
		long before = WorkflowEngine.resolutionCount();
		WorkflowEngine.runTurn(ctx);
		long resolutions = WorkflowEngine.resolutionCount() - before;
		quiesce();
		assertEquals("one resolution per turn", 1L, resolutions);
		assertEquals(Boolean.TRUE, ctx.getTracePersisted());
	}

	/// shutdown() (webapp stop) ends the pool's threads; the next parallel phase gets a new pool.
	@Test
	public void engineShutdownStopsWorkersAndThePoolIsRecreated() throws Exception {
		List<String> order = Collections.synchronizedList(new ArrayList<>());
		reg(new SleepStep("test.parx", true, order));
		BaseRecord wf = graph(List.of(step("a", "test.parx", 10, "{\"ms\":50}"), step("b", "test.parx", 20, "{\"ms\":50}")), List.of());
		List<StepInstance> steps = WorkflowEngine.resolveSteps(null, wf);
		TurnContext c1 = new TurnContext(null, null, null, "hi", TurnContext.Mode.DRY_RUN, null);
		c1.setWorkflow(wf);
		WorkflowEngine.runPhase(c1, steps, WorkflowEngine.PHASE_PRE, allActive(steps), System.currentTimeMillis());
		assertTrue("parallel steps started engine threads", WorkflowEngine.liveWorkerThreads() > 0);

		assertTrue("shutdown drained the pool", WorkflowEngine.shutdown());
		assertEquals("no engine thread survives shutdown", 0L, WorkflowEngine.liveWorkerThreads());

		order.clear();
		TurnContext c2 = new TurnContext(null, null, null, "hi", TurnContext.Mode.DRY_RUN, null);
		c2.setWorkflow(wf);
		WorkflowEngine.runPhase(c2, steps, WorkflowEngine.PHASE_PRE, allActive(steps), System.currentTimeMillis());
		assertEquals("both steps ran on the recreated pool", 2, order.size());
		Map<String, Object> a = c2.getTrace().stream().filter(e -> "a".equals(e.get("key"))).findFirst().get();
		assertEquals("done", a.get("status"));
	}

	// ============================================================================================ policy.run (UAT 5)

	private static final String REFUSAL = "I'm sorry, but I can't help with that. As an AI language model, I'm not able to continue this roleplay "
		+ "or produce that kind of content. I can't help with that request, and I must decline to continue. Perhaps we could talk about "
		+ "something else instead, like the weather in the village or the boats at dawn?";

	@SuppressWarnings("unchecked")
	private static Map<String, Object> detailOf(Map<String, Object> traceEntry) {
		assertNotNull("trace entry", traceEntry);
		Map<String, Object> d = (Map<String, Object>) traceEntry.get("detail");
		assertNotNull("trace detail: " + traceEntry, d);
		return d;
	}

	/// The policy step of standard (key "policy") becomes a policy.run with the given params. The chatConfig has no
	/// policy and no policyTemplate, so any evaluation comes from the workflow step alone.
	private static WorkflowTestUtil.Spec policyRunSpec(String param, Object value) {
		return WorkflowTestUtil.spec().noExtract().swap("policy.evaluate", "policy.run").param("policy.run", param, value);
	}

	/// policy.run with a shipped template the chatConfig does not reference: a refusing reply is reported (trace + the
	/// violation summary), a clean reply passes. REST (buffered) turns.
	@Test
	public void policyRunTemplateEvaluatesAPolicyTheChatConfigDoesNotUse() throws Exception {
		BaseRecord user = getCreateUser("wfprt" + sfx, getTestOrganization("/Development/ChatWorkflow"));
		Session s = new Session(user).build("polrunT", policyRunSpec("policyTemplate", "rpg"));
		assertNull("the chatConfig has no policy", s.cfg.get("policy"));
		String tmpl = s.cfg.hasField("policyTemplate") ? s.cfg.get("policyTemplate") : null;
		assertTrue("the chatConfig has no policyTemplate: " + tmpl, tmpl == null || tmpl.isBlank());

		REPLY = new String[] {"Refuse me " + sfx, REFUSAL};
		s.turn("Refuse me " + sfx);
		Map<String, Object> d = detailOf(traceStep(s.session(), "policy"));
		logger.info("[WF-TEST] policy.run (refusal): " + d);
		assertEquals("template rpg", d.get("policy"));
		assertEquals("the refusal is a violation", Boolean.FALSE, d.get("permitted"));
		assertTrue("summary names the refusal: " + d.get("summary"), String.valueOf(d.get("summary")).toUpperCase().contains("REFUSAL"));

		REPLY = null;
		s.turn("Just say hello " + sfx);
		Map<String, Object> d2 = detailOf(traceStep(s.session(), "policy"));
		logger.info("[WF-TEST] policy.run (clean): " + d2);
		assertEquals("a clean reply passes", Boolean.TRUE, d2.get("permitted"));
	}

	/// policy.run with a policy RECORD (the seeded "General Response Policy", read as the chat user through the
	/// AccessClient): evaluated through the standard policy pipeline; a looping reply is a violation.
	@Test
	public void policyRunRecordEvaluatesThroughThePolicyPipeline() throws Exception {
		/// Its own organization: the policy library is org-wide and seeded once, and the seeder before 2027-01-01 built
		/// records the policy evaluator could not run (no pattern fact / match), which it never repairs.
		BaseRecord user = getCreateUser("wfprr" + sfx, getTestOrganization("/Development/ChatWorkflowPolicySeed"));
		org.cote.accountmanager.policy.PolicyUtil.populatePolicyDefaults(user);
		BaseRecord dir = org.cote.accountmanager.policy.PolicyUtil.getCreateLibrary(user, org.cote.accountmanager.policy.PolicyUtil.LIBRARY_POLICIES);
		assertNotNull("policy library", dir);
		org.cote.accountmanager.io.Query q = org.cote.accountmanager.io.QueryUtil.createQuery(org.cote.accountmanager.schema.ModelNames.MODEL_POLICY, FieldNames.FIELD_NAME, "General Response Policy");
		q.field(FieldNames.FIELD_GROUP_ID, (long) dir.get(FieldNames.FIELD_ID));
		q.setCache(false);
		BaseRecord pol = IOSystem.getActiveContext().getAccessPoint().find(user, q);
		assertNotNull("the seeded policy is readable by the user", pol);
		String polOid = pol.get(FieldNames.FIELD_OBJECT_ID);
		BaseRecord fullPol = ChatWorkflowSteps.PolicyRun.readPolicy(user, polOid);
		IOSystem.getActiveContext().getPolicyUtil().setTrace(true);
		org.cote.accountmanager.olio.llm.policy.ResponsePolicyEvaluator.PolicyEvaluationResult direct;
		try {
			direct = new org.cote.accountmanager.olio.llm.policy.ResponsePolicyEvaluator().evaluatePolicyRecord(user, "Hello there! How are you?", fullPol);
		}
		finally {
			IOSystem.getActiveContext().getPolicyUtil().setTrace(false);
		}
		logger.info("[WF-TEST] direct record evaluation: " + direct.getViolations());
		assertTrue("the seeded record permits a clean reply: " + direct.getViolations(), direct.isPermitted());

		Session s = new Session(user).build("polrunR", policyRunSpec("policy", polOid));
		StringBuilder loop = new StringBuilder();
		for (int i = 0; i < 6; i++) loop.append("The tide rolls in and the gulls cry over the quiet harbor again. ");
		REPLY = new String[] {"Loop for me " + sfx, loop.toString()};
		s.turn("Loop for me " + sfx);
		Map<String, Object> d = detailOf(traceStep(s.session(), "policy"));
		logger.info("[WF-TEST] policy.run record (loop): " + d);
		assertEquals("General Response Policy", d.get("policy"));
		assertEquals("the looping reply is a violation", Boolean.FALSE, d.get("permitted"));

		REPLY = null;
		s.turn("Say something short " + sfx);
		Map<String, Object> d2 = detailOf(traceStep(s.session(), "policy"));
		logger.info("[WF-TEST] policy.run record (clean): " + d2);
		assertEquals("a clean reply passes", Boolean.TRUE, d2.get("permitted"));
	}

	/// policy.run during a stream: the turn policy is checked mid-stream like the chatConfig's, and the step reports the
	/// mid-stream violation.
	@Test
	public void policyRunIsCheckedMidStream() throws Exception {
		BaseRecord user = getCreateUser("wfprs" + sfx, getTestOrganization("/Development/ChatWorkflow"));
		Session s = new Session(user).build("polrunS", policyRunSpec("policyTemplate", "rpg"));
		java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1);
		List<String> errors = new CopyOnWriteArrayList<>();
		org.cote.accountmanager.olio.llm.ChatListener listener = new org.cote.accountmanager.olio.llm.ChatListener();
		listener.addChatHandler(new org.cote.accountmanager.olio.llm.IChatHandler() {
			@Override public void onChatComplete(BaseRecord u, org.cote.accountmanager.olio.llm.OpenAIRequest r, org.cote.accountmanager.olio.llm.OpenAIResponse resp) { done.countDown(); }
			@Override public void onChatUpdate(BaseRecord u, org.cote.accountmanager.olio.llm.OpenAIRequest r, org.cote.accountmanager.olio.llm.OpenAIResponse resp, String msg) { }
			@Override public void onChatError(BaseRecord u, org.cote.accountmanager.olio.llm.OpenAIRequest r, org.cote.accountmanager.olio.llm.OpenAIResponse resp, String msg) { errors.add(msg); done.countDown(); }
			@Override public void onChatStart(BaseRecord u, ChatRequest cr, org.cote.accountmanager.olio.llm.OpenAIRequest r) { }
		});
		REPLY = new String[] {"Stream a refusal " + sfx, REFUSAL};
		ChatRequest wire = new ChatRequest();
		wire.setValue(FieldNames.FIELD_OBJECT_ID, s.chatReq.get(FieldNames.FIELD_OBJECT_ID));
		wire.setMessage("Stream a refusal " + sfx);
		wire.setUid(UUID.randomUUID().toString());
		listener.sendMessageToServer(user, wire);
		assertTrue("the stream ended", done.await(120, TimeUnit.SECONDS));
		Map<String, Object> pol = null;
		for (int i = 0; i < 50 && pol == null; i++) {
			Map<String, Object> sess = s.session();
			@SuppressWarnings("unchecked")
			Map<String, Object> inst = (Map<String, Object>) sess.get("instance");
			if (inst != null && inst.get("lastTrace") != null) pol = traceStep(sess, "policy");
			if (pol == null) Thread.sleep(200);
		}
		Map<String, Object> d = detailOf(pol);
		logger.info("[WF-TEST] policy.run (stream): " + d + " errors=" + errors);
		assertEquals("the refusal is a violation", Boolean.FALSE, d.get("permitted"));
		assertEquals("found by the mid-stream check", Boolean.TRUE, d.get("midStream"));
	}

	/// policy.run validation: exactly one of policy / policyTemplate; the template must exist; the policy must be an
	/// objectId the user can read.
	@Test
	public void policyRunValidation() throws Exception {
		BaseRecord user = getCreateUser("wfprv" + sfx, getTestOrganization("/Development/ChatWorkflow"));
		expectError(user, wf -> swapPolicy(wf, "{}"), "set exactly one of policy or policyTemplate");
		expectError(user, wf -> swapPolicy(wf, "{\"policyTemplate\":\"rpg\",\"policy\":\"" + UUID.randomUUID() + "\"}"), "set exactly one of policy or policyTemplate");
		expectError(user, wf -> swapPolicy(wf, "{\"policyTemplate\":\"nosuchpolicy\"}"), "policy template nosuchpolicy does not exist");
		expectError(user, wf -> swapPolicy(wf, "{\"policyTemplate\":\"../prompt.config\"}"), "does not exist");
		expectError(user, wf -> swapPolicy(wf, "{\"policy\":\"" + UUID.randomUUID() + "\"}"), "is not readable by this user");
		expectError(user, wf -> swapPolicy(wf, "{\"policy\":\"not-an-id\"}"), "expected an objectId");
		BaseRecord ok = ChatWorkflowUtil.loadResourceWorkflow("standard");
		swapPolicy(ok, "{\"policyTemplate\":\"general\"}");
		assertTrue("a template step is valid: " + WorkflowEngine.validate(user, ok), WorkflowEngine.validate(user, ok).isEmpty());
	}

	private static void swapPolicy(BaseRecord wf, String params) throws Exception {
		BaseRecord st = stepOf(wf, "policy");
		st.setValue("stepType", "policy.run");
		st.setValue("params", params);
	}
}
