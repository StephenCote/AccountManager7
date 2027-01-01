package org.cote.accountmanager.olio.llm.workflow;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletionService;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.cote.accountmanager.olio.llm.Chat;
import org.cote.accountmanager.olio.llm.ChatRequest;
import org.cote.accountmanager.olio.llm.OpenAIRequest;
import org.cote.accountmanager.olio.llm.PromptConditionEvaluator;
import org.cote.accountmanager.record.BaseRecord;
import org.cote.accountmanager.schema.FieldNames;

/// Runs a chat turn as a workflow (ChatWorkflowDesign §4.2): the steps of the PRE phase, the one GENERATE step, then
/// the POST phase, each phase as a ready-set over its edges.
///
/// Scheduling (§4.2.1): a step is ready when every inbound edge from a step of the same phase has reached a terminal
/// state (an edge from an earlier phase is satisfied by phase order). Ready steps whose descriptor is `parallel` are
/// dispatched at once onto a bounded executor; thread-affine steps run on the turn's own thread, one at a time, in
/// ordinal order. Step results that feed an accumulator slot are read back in writer-ordinal order, so completion order
/// never changes the composed prompt.
///
/// Failure: onError=fail ends the turn with a WorkflowException once running siblings finish; onError=skip skips the
/// step's dependents; onError=continue (the PRE/POST default) records the failure and carries on. A step whose condition
/// is false or that is disabled is SKIPPED and does not block its dependents.
///
/// No ThreadLocal is introduced: the TurnContext travels on the call and every AccessPoint call takes the user.
public final class WorkflowEngine {
	private static final Logger logger = LogManager.getLogger(WorkflowEngine.class);

	public static final String PHASE_PRE = "pre";
	public static final String PHASE_GENERATE = "generate";
	public static final String PHASE_POST = "post";
	public static final List<String> PHASES = List.of(PHASE_PRE, PHASE_GENERATE, PHASE_POST);

	/// Validation caps for user-authored workflows (§4.2.1 "fan-out caps").
	public static final int MAX_STEPS = 60;
	public static final int MAX_STEPS_PER_PHASE = 30;
	/// At most this many parallel steps of one turn run at once; the JVM-wide executor bounds all turns together.
	public static final int MAX_PARALLEL_PER_TURN = 4;
	private static final int EXECUTOR_THREADS = 8;
	private static final int DEFAULT_PARALLEL_TIMEOUT_SECONDS = 120;

	private static final AtomicInteger THREAD_SEQ = new AtomicInteger();
	/// The engine's worker pool, created on demand and discarded by shutdown() — recreatable for the same reason as
	/// AsyncJobRegistry's: a Tomcat context redeploy, or any close / reopen in one JVM, must not leave every later
	/// parallel step with a RejectedExecutionException. Worker threads take this class's loader as context loader: a
	/// pool thread with the wrong loader (the ForkJoin common pool under Tomcat) cannot load model resources, which
	/// shows up as AccessPoint returning nothing.
	private static ThreadPoolExecutor executor = null;
	/// resolveSteps calls, for the "resolve once per turn" regression test.
	private static final java.util.concurrent.atomic.AtomicLong RESOLUTIONS = new java.util.concurrent.atomic.AtomicLong();

	private WorkflowEngine() {}

	static synchronized ThreadPoolExecutor executor() {
		if (executor == null || executor.isShutdown()) {
			ThreadPoolExecutor ex = new ThreadPoolExecutor(EXECUTOR_THREADS, EXECUTOR_THREADS, 60L, TimeUnit.SECONDS,
				new LinkedBlockingQueue<>(), r -> {
					Thread t = new Thread(r, "chat-workflow-" + THREAD_SEQ.incrementAndGet());
					t.setDaemon(true);
					t.setContextClassLoader(WorkflowEngine.class.getClassLoader());
					return t;
				});
			ex.allowCoreThreadTimeOut(true);
			executor = ex;
		}
		return executor;
	}

	/// Webapp stop (RestServiceEventListener.shutdown): interrupt running steps and drop the pool. Daemon threads, and a
	/// bounded wait, so a stuck LLM call never holds Tomcat up. The next turn creates a new pool. Returns true when the
	/// pool's threads have all exited (or there was no pool).
	public static boolean shutdown() {
		ThreadPoolExecutor ex;
		synchronized (WorkflowEngine.class) {
			ex = executor;
			executor = null;
		}
		if (ex == null) return true;
		ex.shutdownNow();
		try {
			return ex.awaitTermination(5, TimeUnit.SECONDS);
		}
		catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			return false;
		}
	}

	/// Live engine worker threads (named chat-workflow-*), for the shutdown test.
	static long liveWorkerThreads() {
		return Thread.getAllStackTraces().keySet().stream().filter(t -> t.isAlive() && t.getName().startsWith("chat-workflow-")).count();
	}

	static long resolutionCount() {
		return RESOLUTIONS.get();
	}

	// ============================================================================================ resolution + validation

	public static int phaseIndex(String phase) {
		int i = PHASES.indexOf(phase);
		return i < 0 ? 99 : i;
	}

	/// Resolve the steps of `workflow` for `user`: shared step definitions and the steps' own chatConfig / promptTemplate
	/// are read AS THE USER (user null = no reads: the shipped definition in a DIRECT turn). Problems are collected on
	/// each StepInstance (getErrors), never thrown.
	/// Step types removed by W2 (ChatWorkflowDesign §10.1 #29-#30). Stored workflows written before W2 (library rows
	/// seeded create-only, user copies) still carry them; they resolve as absent — no step, edges spliced around them —
	/// so those workflows keep running without rewriting stored data.
	static final Set<String> RETIRED_STEP_TYPES = Set.of("memory.keyframe", "memory.interaction");
	/// Params removed by W2 (#41), ignored when a stored step still carries them.
	static final Map<String, Set<String>> RETIRED_PARAMS = Map.of("memory.extract", Set.of("memoryExtractionMaxPerSegment"));

	public static boolean isRetiredStepType(String stepType) {
		return stepType != null && RETIRED_STEP_TYPES.contains(stepType);
	}

	public static List<StepInstance> resolveSteps(BaseRecord user, BaseRecord workflow) {
		RESOLUTIONS.incrementAndGet();
		List<StepInstance> out = new ArrayList<>();
		if (workflow == null || !workflow.hasField("steps")) return out;
		List<BaseRecord> steps = workflow.get("steps");
		if (steps == null) return out;
		int idx = 0;
		for (BaseRecord s : steps) {
			if (isRetiredStepType(str(s, "stepType"))) {
				continue;
			}
			StepInstance si = new StepInstance();
			si.key = str(s, "key");
			si.label = str(s, "label");
			si.stepType = str(s, "stepType");
			si.phase = str(s, "phase");
			si.enabled = !Boolean.FALSE.equals(val(s, "enabled"));
			si.condition = str(s, "condition");
			si.chatConfigRef = str(s, "chatConfigRef");
			si.promptTemplateRef = str(s, "promptTemplateRef");
			si.stepRef = str(s, "stepRef");
			si.onError = str(s, "onError");
			si.timeoutSeconds = intVal(s, "timeoutSeconds");
			Object ord = val(s, "ordinal");
			si.ordinal = (ord instanceof Number && ((Number) ord).intValue() != 0) ? ((Number) ord).intValue() : (idx + 1) * 10;
			String rawParams = str(s, "params");
			idx++;
			if (si.key == null || si.key.isBlank()) {
				si.errors.add("a step has no key");
				si.key = "step" + idx;
			}

			if (si.stepRef != null && !si.stepRef.isBlank()) {
				BaseRecord def = (user != null) ? ChatWorkflowUtil.findStepDef(user, si.stepRef) : null;
				if (def == null) {
					si.errors.add("shared step " + si.stepRef + " is not readable by this user");
				}
				else {
					if (nonBlank(str(def, "stepType"))) si.stepType = str(def, "stepType");
					if (nonBlank(str(def, "phase"))) si.phase = str(def, "phase");
					if (nonBlank(str(def, "condition"))) si.condition = str(def, "condition");
					if (nonBlank(str(def, "params"))) rawParams = str(def, "params");
					if (nonBlank(str(def, "chatConfigRef"))) si.chatConfigRef = str(def, "chatConfigRef");
					if (nonBlank(str(def, "promptTemplateRef"))) si.promptTemplateRef = str(def, "promptTemplateRef");
					if (nonBlank(str(def, "onError"))) si.onError = str(def, "onError");
					if (intVal(def, "timeoutSeconds") > 0) si.timeoutSeconds = intVal(def, "timeoutSeconds");
				}
			}

			si.impl = WorkflowStepRegistry.get(si.stepType);
			if (si.impl == null) {
				si.errors.add("unknown step type '" + si.stepType + "'");
				out.add(si);
				continue;
			}
			StepDescriptor d = si.impl.descriptor();
			if (si.phase == null || si.phase.isBlank()) si.phase = d.getDefaultPhase();
			si.phase = si.phase.toLowerCase();
			if (!PHASES.contains(si.phase)) {
				si.errors.add("unknown phase '" + si.phase + "'");
			}
			else if (!d.getPhases().contains(si.phase)) {
				si.errors.add(si.stepType + " cannot run in the " + si.phase + " phase (allowed: " + d.getPhases() + ")");
			}
			if (si.onError != null && !si.onError.isBlank()
				&& !List.of(StepInstance.ON_ERROR_CONTINUE, StepInstance.ON_ERROR_SKIP, StepInstance.ON_ERROR_FAIL).contains(si.onError)) {
				si.errors.add("onError must be continue, skip or fail");
			}

			/// Params: schema defaults, overlaid by the stored values, each validated / coerced against its ParamDef.
			si.params.putAll(d.defaultParams());
			Map<String, Object> stored;
			try {
				stored = ChatWorkflowUtil.parseObject(rawParams);
			}
			catch (IllegalArgumentException e) {
				si.errors.add("params: " + e.getMessage());
				stored = new LinkedHashMap<>();
			}
			for (Map.Entry<String, Object> e : stored.entrySet()) {
				ParamDef pd = d.getParam(e.getKey());
				if (pd == null && RETIRED_PARAMS.getOrDefault(si.stepType, Set.of()).contains(e.getKey())) {
					continue;
				}
				if (pd == null) {
					si.errors.add("unknown param '" + e.getKey() + "' for " + si.stepType);
					continue;
				}
				if (e.getValue() == null) continue;
				Object[] outv = new Object[1];
				String err = pd.coerce(e.getValue(), outv);
				if (err != null) si.errors.add(err);
				else si.params.put(e.getKey(), outv[0]);
			}

			if (nonBlank(si.chatConfigRef)) {
				if (!d.isOwnConfig()) {
					si.errors.add(si.stepType + " does not take its own chatConfig");
				}
				else if (user != null) {
					si.chatConfig = ChatWorkflowUtil.findChatConfig(user, si.chatConfigRef);
					if (si.chatConfig == null) si.errors.add("chatConfig " + si.chatConfigRef + " is not readable by this user");
				}
			}
			if (nonBlank(si.promptTemplateRef)) {
				if (!d.isOwnTemplate()) {
					si.errors.add(si.stepType + " does not take its own promptTemplate");
				}
				else if (user != null) {
					si.promptTemplate = ChatWorkflowUtil.findPromptTemplate(user, si.promptTemplateRef);
					if (si.promptTemplate == null) si.errors.add("promptTemplate " + si.promptTemplateRef + " is not readable by this user");
				}
			}
			si.impl.validate(user, si, si.errors);
			out.add(si);
		}
		out.sort(Comparator.comparingInt(StepInstance::getOrdinal));
		return out;
	}

	/// Validate a workflow for `user` (POST /rest/chat/workflow/validate, on create, and before every turn). Returns the
	/// problems; empty = valid. Covers unknown types and params, phases, the single generate step, singletons, edges
	/// (unknown keys, backward cross-phase), cycles, caps, and references the user cannot read.
	public static List<String> validate(BaseRecord user, BaseRecord workflow) {
		return validate(user, workflow, workflow != null ? resolveSteps(user, workflow) : null);
	}

	/// validate() over steps the caller already resolved for `user` (a turn resolves once and validates those).
	static List<String> validate(BaseRecord user, BaseRecord workflow, List<StepInstance> steps) {
		List<String> errors = new ArrayList<>();
		if (workflow == null || steps == null) {
			errors.add("no workflow");
			return errors;
		}
		if (steps.size() > MAX_STEPS) errors.add("too many steps (" + steps.size() + " > " + MAX_STEPS + ")");
		Map<String, StepInstance> byKey = new HashMap<>();
		Map<String, Integer> perPhase = new HashMap<>();
		Map<String, Integer> singletons = new HashMap<>();
		int generate = 0;
		for (StepInstance si : steps) {
			for (String e : si.errors) errors.add(si.key + ": " + e);
			if (byKey.put(si.key, si) != null) errors.add("duplicate step key '" + si.key + "'");
			if (!si.enabled) continue;
			perPhase.merge(si.phase, 1, Integer::sum);
			if (PHASE_GENERATE.equals(si.phase)) generate++;
			if (si.impl != null && si.impl.descriptor().isSingleton()) singletons.merge(si.stepType, 1, Integer::sum);
		}
		for (Map.Entry<String, Integer> e : perPhase.entrySet()) {
			if (e.getValue() > MAX_STEPS_PER_PHASE) errors.add("too many steps in " + e.getKey() + " (" + e.getValue() + " > " + MAX_STEPS_PER_PHASE + ")");
		}
		for (Map.Entry<String, Integer> e : singletons.entrySet()) {
			if (e.getValue() > 1) errors.add("only one enabled " + e.getKey() + " step is allowed (found " + e.getValue() + ")");
		}
		if (generate != 1) errors.add("a workflow needs exactly one enabled generate step (found " + generate + ")");

		Map<String, Set<String>> adj = new HashMap<>();
		for (String[] e : edges(workflow)) {
			StepInstance a = byKey.get(e[0]);
			StepInstance b = byKey.get(e[1]);
			if (a == null || b == null) {
				errors.add("edge " + e[0] + " -> " + e[1] + " names an unknown step");
				continue;
			}
			if (e[0].equals(e[1])) {
				errors.add("edge " + e[0] + " -> " + e[1] + " is a self-loop");
				continue;
			}
			if (phaseIndex(a.phase) > phaseIndex(b.phase)) {
				errors.add("edge " + e[0] + " -> " + e[1] + " goes backward (" + a.phase + " -> " + b.phase + ")");
				continue;
			}
			adj.computeIfAbsent(e[0], k -> new LinkedHashSet<>()).add(e[1]);
		}
		String cycle = findCycle(byKey.keySet(), adj);
		if (cycle != null) errors.add("cycle: " + cycle);
		return errors;
	}

	static List<String[]> edges(BaseRecord workflow) {
		List<String[]> out = new ArrayList<>();
		if (workflow == null || !workflow.hasField("edges")) return out;
		List<BaseRecord> es = workflow.get("edges");
		if (es == null) return out;
		for (BaseRecord e : es) {
			out.add(new String[] {str(e, "from"), str(e, "to")});
		}
		/// Splice around retired steps: a -> retired -> b becomes a -> b.
		Set<String> retired = new HashSet<>();
		List<BaseRecord> steps = workflow.hasField("steps") ? workflow.get("steps") : null;
		if (steps != null) {
			for (BaseRecord st : steps) {
				if (isRetiredStepType(str(st, "stepType")) && str(st, "key") != null) retired.add(str(st, "key"));
			}
		}
		for (String r : retired) {
			List<String> ins = new ArrayList<>();
			List<String> outs = new ArrayList<>();
			List<String[]> kept = new ArrayList<>();
			for (String[] e : out) {
				if (r.equals(e[1])) ins.add(e[0]);
				else if (r.equals(e[0])) outs.add(e[1]);
				else kept.add(e);
			}
			for (String a : ins) {
				for (String b : outs) {
					if (a.equals(b)) continue;
					boolean dup = false;
					for (String[] k : kept) if (k[0].equals(a) && k[1].equals(b)) { dup = true; break; }
					if (!dup) kept.add(new String[] {a, b});
				}
			}
			out = kept;
		}
		return out;
	}

	/// Three-colour DFS (the PbGraphUtil algorithm). Returns the cycle as "a -> b -> a", or null.
	static String findCycle(Set<String> nodes, Map<String, Set<String>> adj) {
		Map<String, Integer> colour = new HashMap<>();
		for (String n : nodes) {
			List<String> path = new ArrayList<>();
			String c = dfs(n, adj, colour, path);
			if (c != null) return c;
		}
		return null;
	}

	private static String dfs(String n, Map<String, Set<String>> adj, Map<String, Integer> colour, List<String> path) {
		Integer c = colour.get(n);
		if (c != null && c == 2) return null;
		if (c != null && c == 1) {
			int i = path.indexOf(n);
			List<String> cyc = new ArrayList<>(path.subList(i < 0 ? 0 : i, path.size()));
			cyc.add(n);
			return String.join(" -> ", cyc);
		}
		colour.put(n, 1);
		path.add(n);
		for (String m : adj.getOrDefault(n, Set.of())) {
			String r = dfs(m, adj, colour, path);
			if (r != null) return r;
		}
		path.remove(path.size() - 1);
		colour.put(n, 2);
		return null;
	}

	// ============================================================================================ entry points

	/// Chat.continueChat: run the shipped standard definition with the Chat's own memory params (DIRECT).
	public static void runDirect(Chat chat, OpenAIRequest req, String message) {
		TurnContext ctx = new TurnContext(chat.getUser(), chat, req, message, TurnContext.Mode.DIRECT, chat.getChatRequestObjectId());
		if (chat.getListener() instanceof TurnContext.PostTransport) {
			ctx.setTransport((TurnContext.PostTransport) chat.getListener());
		}
		BaseRecord wf = ChatWorkflowUtil.getResourceWorkflow(ChatWorkflowUtil.STANDARD);
		ctx.setWorkflow(wf);
		ctx.setInstanceState(InstanceState.transientState());
		run(ctx, resolveSteps(null, wf), "resource");
	}

	/// A REST / WebSocket turn (ChatTurnRunner): resolve the session's workflow as the user, validate it, bind the
	/// conversation's instance, run it. Throws WorkflowException (403 / 409) before anything runs when the workflow is not
	/// readable, not initialized, or invalid.
	public static void runTurn(TurnContext ctx) {
		BaseRecord user = ctx.getUser();
		BaseRecord chatReq = ChatWorkflowUtil.findChatRequest(user, ctx.getChatRequestObjectId());
		BaseRecord wf = ChatWorkflowUtil.resolveWorkflow(user, chatReq, ctx.getChatConfig());
		String source = ChatWorkflowUtil.resolutionSource(chatReq, ctx.getChatConfig());
		/// Resolved once: the shared step definitions and the steps' configs / templates are read as the user here, and
		/// both validation and the run use the same StepInstances.
		List<StepInstance> steps = resolveSteps(user, wf);
		List<String> errors = validate(user, wf, steps);
		if (!errors.isEmpty()) {
			throw new WorkflowException(409, "Workflow '" + wf.get(FieldNames.FIELD_NAME) + "' is invalid: " + String.join("; ", errors));
		}
		ctx.setWorkflow(wf);
		BaseRecord inst = ChatWorkflowUtil.getCreateInstance(user, chatReq, wf);
		ctx.setInstance(inst);
		Map<String, Object> state = new LinkedHashMap<>();
		int turn = 1;
		if (inst != null) {
			try {
				state = ChatWorkflowUtil.parseObject(inst.get("state"));
			}
			catch (IllegalArgumentException e) {
				logger.warn("Workflow instance state is not JSON; starting empty: " + e.getMessage());
			}
			Integer tc = inst.get("turnCount");
			turn = (tc != null ? tc : 0) + 1;
		}
		ctx.setTurn(turn);
		ctx.setInstanceState(inst != null ? new InstanceState(user, inst, state) : InstanceState.transientState());
		run(ctx, steps, source);
	}

	/// POST /chat/workflow/{oid}/dryrun: PRE only against a chat session, nothing persisted (no instance, transient
	/// marker, triggers suppressed, input.command / session.event skipped), no generation.
	public static Map<String, Object> dryRun(BaseRecord user, BaseRecord workflow, Chat chat, OpenAIRequest req, ChatRequest chatRequest, String message) {
		List<String> errors = validate(user, workflow);
		Map<String, Object> out = new LinkedHashMap<>();
		out.put("errors", errors);
		if (!errors.isEmpty()) return out;
		TurnContext ctx = new TurnContext(user, chat, req, message, TurnContext.Mode.DRY_RUN, chatRequest != null ? chatRequest.get(FieldNames.FIELD_OBJECT_ID) : null);
		ctx.setChatRequest(chatRequest);
		ctx.setWorkflow(workflow);
		ctx.setInstanceState(InstanceState.transientState());
		chat.setSuppressTriggers(true);
		run(ctx, resolveSteps(user, workflow), "dryrun");
		out.put("slots", ctx.slotSnapshot());
		List<Object> wire = new ArrayList<>();
		for (org.cote.accountmanager.olio.llm.OpenAIMessage m : req.getMessages()) {
			Map<String, Object> mm = new LinkedHashMap<>();
			mm.put("role", m.getRole());
			mm.put("content", m.getContent());
			wire.add(mm);
		}
		out.put("messages", wire);
		out.put("trace", ctx.getTrace());
		return out;
	}

	// ============================================================================================ turn

	private static void run(TurnContext ctx, List<StepInstance> steps, String source) {
		long t0 = System.currentTimeMillis();
		Map<String, Object> condVars = new HashMap<>();
		condVars.put("turn", ctx.getTurn());
		condVars.put("stream", ctx.getMode() == TurnContext.Mode.STREAM);
		condVars.put("mode", ctx.getMode().name().toLowerCase());

		Map<String, Boolean> active = new HashMap<>();
		for (StepInstance si : steps) {
			boolean on = si.enabled && si.impl != null && si.errors.isEmpty()
				&& PromptConditionEvaluator.evaluate(si.condition, ctx.getChatConfig(), condVars);
			active.put(si.key, on);
		}
		/// configure every registered step type the workflow does NOT contain too, so an absent memory step turns its
		/// feature off rather than leaving the Chat's defaults on.
		if (ctx.getChat() != null) ctx.getChat().clearTurnPolicies();
		Set<String> present = new HashSet<>();
		for (StepInstance si : steps) {
			if (si.impl != null) {
				present.add(si.stepType);
				si.impl.configure(ctx, si, active.get(si.key));
			}
		}
		for (StepDescriptor d : WorkflowStepRegistry.catalog()) {
			if (!present.contains(d.getType())) {
				IWorkflowStep impl = WorkflowStepRegistry.get(d.getType());
				if (impl == null) continue;
				StepInstance absent = new StepInstance();
				absent.key = d.getType();
				absent.stepType = d.getType();
				absent.phase = d.getDefaultPhase();
				absent.enabled = false;
				absent.impl = impl;
				absent.params.putAll(d.defaultParams());
				impl.configure(ctx, absent, false);
			}
		}

		runPhase(ctx, steps, PHASE_PRE, active, t0);
		if (ctx.isEndTurn() || ctx.isDryRun()) {
			finish(ctx, source, t0, false);
			return;
		}
		/// A deferred (task.defer.remote) generation is a blocking call to the task worker, so the turn runs POST on this
		/// thread like a buffered one, whatever the transport (ChatTurnRunner delivers a STREAM turn's reply afterwards).
		boolean stream = ctx.getRequest() != null && Boolean.TRUE.equals(ctx.getRequest().get("stream")) && !ctx.isDeferred();
		if (stream) {
			Chat chat = ctx.getChat();
			/// Exactly one of completion / abort ends the turn.
			java.util.concurrent.atomic.AtomicBoolean settled = new java.util.concurrent.atomic.AtomicBoolean();
			/// An abort that arrives while the generate step is still executing (a refused connection fails inside
			/// turnGenerate) is finished by this thread after the step has been recorded, so the trace keeps it.
			Object genLock = new Object();
			boolean[] generating = {true};
			String[] abortReason = {null};
			/// The reply streams on another thread; POST runs when the listener sees it complete (ChatListener.oncomplete).
			/// Registered BEFORE generation starts: a fast stream can complete before turnGenerate returns.
			chat.setTurnCompletion((req, resp) -> {
				if (!settled.compareAndSet(false, true)) return;
				chat.setTurnAbort(null);
				ctx.setResponse(resp);
				try {
					runPhase(ctx, steps, PHASE_POST, active, t0);
				}
				finally {
					finish(ctx, source, t0, false);
				}
			});
			/// The stream failed (ChatListener.onerror): no POST, but the turn is still counted and its trace saved.
			chat.setTurnAbort(reason -> {
				if (!settled.compareAndSet(false, true)) return;
				chat.setTurnCompletion(null);
				synchronized (genLock) {
					if (generating[0]) {
						abortReason[0] = (reason != null ? reason : "stream error");
						return;
					}
				}
				failGenerate(ctx, steps, reason, t0);
				finish(ctx, source, t0, false);
			});
			try {
				runPhase(ctx, steps, PHASE_GENERATE, active, t0);
			}
			catch (RuntimeException e) {
				settled.set(true);
				chat.setTurnCompletion(null);
				chat.setTurnAbort(null);
				finish(ctx, source, t0, false);
				throw e;
			}
			String pendingAbort;
			synchronized (genLock) {
				generating[0] = false;
				pendingAbort = abortReason[0];
			}
			if (pendingAbort != null) {
				failGenerate(ctx, steps, pendingAbort, t0);
				finish(ctx, source, t0, false);
			}
			return;
		}
		try {
			runPhase(ctx, steps, PHASE_GENERATE, active, t0);
		}
		catch (RuntimeException e) {
			/// A failed generation (onError=fail) still counts the turn and saves its trace.
			finish(ctx, source, t0, false);
			throw e;
		}
		try {
			runPhase(ctx, steps, PHASE_POST, active, t0);
		}
		finally {
			finish(ctx, source, t0, false);
		}
	}

	private static final class Running {
		final StepInstance step;
		final long startedAt;
		/// Revoked when the engine gives up on the step (timeout): its view of the turn context then drops writes.
		final java.util.concurrent.atomic.AtomicBoolean revoked;
		Running(StepInstance step, long startedAt, java.util.concurrent.atomic.AtomicBoolean revoked) {
			this.step = step;
			this.startedAt = startedAt;
			this.revoked = revoked;
		}
	}

	private static final class Outcome {
		final StepInstance step;
		final StepResult result;
		final long startedAt;
		final long endedAt;
		Outcome(StepInstance step, StepResult result, long startedAt, long endedAt) {
			this.step = step;
			this.result = result;
			this.startedAt = startedAt;
			this.endedAt = endedAt;
		}
	}

	static void runPhase(TurnContext ctx, List<StepInstance> all, String phase, Map<String, Boolean> active, long t0) {
		List<StepInstance> steps = new ArrayList<>();
		for (StepInstance si : all) if (phase.equals(si.phase)) steps.add(si);
		if (steps.isEmpty()) return;
		Set<String> keys = new HashSet<>();
		for (StepInstance si : steps) keys.add(si.key);
		Map<String, Set<String>> deps = new HashMap<>();
		for (StepInstance si : steps) deps.put(si.key, new HashSet<>());
		for (String[] e : edges(ctx.getWorkflow())) {
			if (keys.contains(e[0]) && keys.contains(e[1])) deps.get(e[1]).add(e[0]);
		}

		Map<String, StepResult.Status> done = new HashMap<>();
		/// keys whose dependents must be skipped (onError=skip failure, or skipped by such propagation)
		Set<String> poisoned = new HashSet<>();
		List<StepInstance> pending = new ArrayList<>(steps);
		CompletionService<Outcome> cs = new ExecutorCompletionService<>(executor());
		Map<Future<Outcome>, Running> running = new HashMap<>();
		WorkflowException failure = null;

		while (!pending.isEmpty() || !running.isEmpty()) {
			boolean progressed = false;
			if (failure == null && !ctx.isEndTurn()) {
				List<StepInstance> ready = new ArrayList<>();
				for (StepInstance si : pending) {
					if (done.keySet().containsAll(deps.get(si.key))) ready.add(si);
				}
				for (StepInstance si : ready) {
					String poisonedBy = null;
					for (String d : deps.get(si.key)) if (poisoned.contains(d)) { poisonedBy = d; break; }
					if (poisonedBy != null) {
						pending.remove(si);
						done.put(si.key, StepResult.Status.SKIPPED);
						poisoned.add(si.key);
						record(ctx, si, StepResult.skipped("upstream step " + poisonedBy + " failed"), t0, now(), now());
						progressed = true;
						continue;
					}
					if (!Boolean.TRUE.equals(active.get(si.key))) {
						pending.remove(si);
						done.put(si.key, StepResult.Status.SKIPPED);
						record(ctx, si, StepResult.skipped(!si.enabled ? "disabled" : (!si.errors.isEmpty() ? String.join("; ", si.errors) : "condition false")), t0, now(), now());
						progressed = true;
						continue;
					}
					if (!si.impl.descriptor().isThreadAffine() && running.size() < MAX_PARALLEL_PER_TURN) {
						pending.remove(si);
						long start = now();
						java.util.concurrent.atomic.AtomicBoolean revoked = new java.util.concurrent.atomic.AtomicBoolean();
						TurnContext view = ctx.stepView(si.key, revoked);
						Future<Outcome> f = cs.submit(() -> {
							long s = now();
							StepResult r = execute(view, si);
							return new Outcome(si, r, s, now());
						});
						running.put(f, new Running(si, start, revoked));
						progressed = true;
					}
				}
				/// Thread-affine ready steps: on this thread, one at a time, lowest ordinal first.
				for (StepInstance si : ready) {
					if (!pending.contains(si) || !si.impl.descriptor().isThreadAffine()) continue;
					if (failure != null || ctx.isEndTurn()) break;
					pending.remove(si);
					long s = now();
					StepResult r = execute(ctx, si);
					failure = settle(ctx, si, r, s, now(), t0, done, poisoned, failure);
					progressed = true;
				}
			}
			else if (!pending.isEmpty()) {
				/// Ending (failure or a command consumed the turn): nothing else is dispatched.
				String why = failure != null ? "turn failed" : "turn ended by a command";
				for (StepInstance si : new ArrayList<>(pending)) {
					pending.remove(si);
					done.put(si.key, StepResult.Status.SKIPPED);
					record(ctx, si, StepResult.skipped(why), t0, now(), now());
				}
				progressed = true;
			}

			if (!running.isEmpty() && !progressed) {
				Outcome o = null;
				try {
					long wait = nextTimeout(running);
					Future<Outcome> f = cs.poll(Math.max(1L, wait), TimeUnit.MILLISECONDS);
					/// A future that is no longer in `running` belongs to a step already settled as timed out: ignore it.
					if (f != null && running.remove(f) != null) {
						try {
							o = f.get();
						}
						catch (Exception e) {
							logger.error("Workflow step future failed: " + e.getMessage());
						}
					}
					else if (f == null) {
						/// expire any step past its timeout
						for (Map.Entry<Future<Outcome>, Running> e : new ArrayList<>(running.entrySet())) {
							Running r = e.getValue();
							int to = r.step.timeoutSeconds > 0 ? r.step.timeoutSeconds : DEFAULT_PARALLEL_TIMEOUT_SECONDS;
							if (now() - r.startedAt > to * 1000L) {
								/// Revoke first: a step that ignores the interrupt and keeps running must not write into the
								/// turn context after it has been settled as failed.
								r.revoked.set(true);
								e.getKey().cancel(true);
								running.remove(e.getKey());
								failure = settle(ctx, r.step, StepResult.failed("timed out after " + to + "s"), r.startedAt, now(), t0, done, poisoned, failure);
							}
						}
					}
				}
				catch (InterruptedException ie) {
					Thread.currentThread().interrupt();
					for (Future<Outcome> f : running.keySet()) f.cancel(true);
					throw new WorkflowException(500, "Workflow turn interrupted");
				}
				if (o != null) {
					failure = settle(ctx, o.step, o.result, o.startedAt, o.endedAt, t0, done, poisoned, failure);
				}
			}
			else if (running.isEmpty() && !progressed) {
				/// Nothing can become ready (validation rejects cycles; this guards a workflow validated elsewhere).
				for (StepInstance si : new ArrayList<>(pending)) {
					pending.remove(si);
					done.put(si.key, StepResult.Status.SKIPPED);
					record(ctx, si, StepResult.skipped("unsatisfiable dependencies"), t0, now(), now());
				}
			}
		}
		if (failure != null) throw failure;
	}

	private static long nextTimeout(Map<Future<Outcome>, Running> running) {
		long min = Long.MAX_VALUE;
		for (Running r : running.values()) {
			int to = r.step.timeoutSeconds > 0 ? r.step.timeoutSeconds : DEFAULT_PARALLEL_TIMEOUT_SECONDS;
			min = Math.min(min, (r.startedAt + to * 1000L) - now());
		}
		return Math.min(min, 1000L);
	}

	private static StepResult execute(TurnContext ctx, StepInstance si) {
		try {
			StepResult r = si.impl.execute(ctx, si);
			return r != null ? r : StepResult.done();
		}
		catch (WorkflowException e) {
			return StepResult.failed(e.getMessage());
		}
		catch (Exception e) {
			logger.error("Workflow step " + si.key + " (" + si.stepType + ") failed: " + e.getMessage(), e);
			return StepResult.failed(e.getClass().getSimpleName() + ": " + e.getMessage());
		}
	}

	private static WorkflowException settle(TurnContext ctx, StepInstance si, StepResult r, long started, long ended, long t0,
			Map<String, StepResult.Status> done, Set<String> poisoned, WorkflowException failure) {
		done.put(si.key, r.getStatus());
		record(ctx, si, r, t0, started, ended);
		if (r.isEndTurn()) {
			ctx.setEndTurn(true);
		}
		if (r.getStatus() == StepResult.Status.FAILED) {
			String oe = si.getOnError();
			if (StepInstance.ON_ERROR_SKIP.equals(oe)) {
				poisoned.add(si.key);
			}
			else if (StepInstance.ON_ERROR_FAIL.equals(oe) && failure == null) {
				return new WorkflowException(500, "Workflow step '" + si.key + "' failed: " + r.getReason());
			}
		}
		return failure;
	}

	private static long now() { return System.currentTimeMillis(); }

	private static void record(TurnContext ctx, StepInstance si, StepResult r, long t0, long started, long ended) {
		Map<String, Object> e = new LinkedHashMap<>();
		e.put("key", si.key);
		e.put("stepType", si.stepType);
		e.put("label", si.label);
		e.put("phase", si.phase);
		e.put("status", r.getStatus().name().toLowerCase());
		e.put("startMs", started - t0);
		e.put("ms", ended - started);
		if (r.getReason() != null) e.put("reason", r.getReason());
		e.put("parallel", si.impl != null && !si.impl.descriptor().isThreadAffine());
		e.put("params", new LinkedHashMap<>(si.params));
		if (si.chatConfig != null) e.put("chatConfig", si.chatConfig.get(FieldNames.FIELD_NAME));
		if (si.promptTemplate != null) e.put("promptTemplate", si.promptTemplate.get(FieldNames.FIELD_NAME));
		if (si.stepRef != null && !si.stepRef.isBlank()) e.put("stepRef", si.stepRef);
		if (!r.getDetail().isEmpty()) e.put("detail", r.getDetail());
		ctx.addTrace(e);
	}

	private static void finish(TurnContext ctx, String source, long t0, boolean streaming) {
		Map<String, Object> t = new LinkedHashMap<>();
		BaseRecord wf = ctx.getWorkflow();
		Map<String, Object> w = new LinkedHashMap<>();
		if (wf != null) {
			w.put("objectId", wf.hasField(FieldNames.FIELD_OBJECT_ID) ? wf.get(FieldNames.FIELD_OBJECT_ID) : null);
			w.put("name", wf.hasField(FieldNames.FIELD_NAME) ? wf.get(FieldNames.FIELD_NAME) : null);
			w.put("graphVersion", wf.hasField("graphVersion") ? wf.get("graphVersion") : null);
		}
		w.put("source", source);
		t.put("workflow", w);
		t.put("turn", ctx.getTurn());
		t.put("mode", ctx.getMode().name().toLowerCase());
		t.put("streaming", streaming);
		t.put("deferred", ctx.isDeferred());
		t.put("endedByCommand", ctx.isEndTurn());
		t.put("totalMs", now() - t0);
		t.put("finishedAt", java.time.Instant.now().toString());
		t.put("memoryParams", ctx.getChat() != null ? ctx.getChat().getMemoryParams().asMap() : null);
		t.put("steps", ctx.getTrace());
		String json = ChatWorkflowUtil.toJson(t);
		StringBuilder line = new StringBuilder();
		for (Map<String, Object> s : ctx.getTrace()) {
			line.append(' ').append(s.get("key")).append('=').append(s.get("status"));
		}
		logger.info("[WORKFLOW] chatRequest=" + ctx.getChatRequestObjectId() + " workflow=" + w.get("name") + " source=" + source + " turn=" + ctx.getTurn()
			+ " mode=" + t.get("mode") + (streaming ? " (post pending)" : "") + " totalMs=" + t.get("totalMs") + " steps:" + line);
		if (ctx.getInstance() != null && !ctx.isDryRun()) {
			boolean persisted = ChatWorkflowUtil.persistTurn(ctx.getUser(), ctx.getInstance(), wf, ctx.getTurn(), json);
			if (!persisted) {
				/// The bound instance could not be updated (deleted mid-turn, or no longer writable): re-resolve the
				/// session's instance as the user (getCreateInstance re-reads the chatRequest's reference, creates and
				/// re-attaches one when it is gone) and write the turn there.
				BaseRecord inst = ChatWorkflowUtil.repairInstance(ctx.getUser(), ctx.getChatRequestObjectId(), wf);
				if (inst != null) {
					ctx.setInstance(inst);
					persisted = ChatWorkflowUtil.persistTurn(ctx.getUser(), inst, wf, ctx.getTurn(), json);
				}
				if (persisted) {
					logger.warn("[WORKFLOW] chatRequest=" + ctx.getChatRequestObjectId() + " turn " + ctx.getTurn() + " was written to a re-resolved instance " + inst.get(FieldNames.FIELD_OBJECT_ID));
				}
				else {
					logger.error("[WORKFLOW] chatRequest=" + ctx.getChatRequestObjectId() + " turn " + ctx.getTurn() + ": the trace and turn count could not be saved");
				}
			}
			ctx.setTracePersisted(persisted);
		}
	}

	/// A streamed generation that failed after the generate step returned (ChatListener.onerror): its trace entry becomes
	/// failed (or is added, when the failure came first).
	private static void failGenerate(TurnContext ctx, List<StepInstance> steps, String reason, long t0) {
		String why = "stream error: " + (reason != null ? reason : "unknown");
		for (StepInstance si : steps) {
			if (PHASE_GENERATE.equals(si.phase) && si.enabled) {
				if (!ctx.markTraceFailed(si.key, why)) {
					record(ctx, si, StepResult.failed(why), t0, now(), now());
				}
				return;
			}
		}
	}

	private static Object val(BaseRecord r, String f) {
		try {
			return r.hasField(f) ? r.get(f) : null;
		}
		catch (Exception e) {
			return null;
		}
	}

	private static String str(BaseRecord r, String f) {
		Object v = val(r, f);
		return v != null ? v.toString() : null;
	}

	private static int intVal(BaseRecord r, String f) {
		Object v = val(r, f);
		return (v instanceof Number) ? ((Number) v).intValue() : 0;
	}

	private static boolean nonBlank(String s) {
		return s != null && !s.isBlank();
	}
}
