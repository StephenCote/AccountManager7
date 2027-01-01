package org.cote.accountmanager.olio.llm.workflow;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.cote.accountmanager.io.IOSystem;
import org.cote.accountmanager.olio.GameUtil;
import org.cote.accountmanager.olio.llm.Chat;
import org.cote.accountmanager.olio.llm.ChatEventUtil;
import org.cote.accountmanager.olio.llm.ChatMemoryParams;
import org.cote.accountmanager.olio.llm.ChatParticipants;
import org.cote.accountmanager.olio.llm.ChatRequest;
import org.cote.accountmanager.olio.llm.ChatTimelineUtil;
import org.cote.accountmanager.olio.llm.ChatUtil;
import org.cote.accountmanager.olio.llm.EpisodeExtractor;
import org.cote.accountmanager.olio.llm.MemoryTokens;
import org.cote.accountmanager.olio.llm.OpenAIMessage;
import org.cote.accountmanager.olio.llm.OpenAIRequest;
import org.cote.accountmanager.olio.llm.OpenAIResponse;
import org.cote.accountmanager.olio.llm.PromptBuilderContext;
import org.cote.accountmanager.olio.llm.PromptUtil;
import org.cote.accountmanager.olio.llm.TemplatePatternEnumType;
import org.cote.accountmanager.io.Query;
import org.cote.accountmanager.io.QueryUtil;
import org.cote.accountmanager.olio.llm.policy.ResponsePolicyEvaluator;
import org.cote.accountmanager.olio.llm.policy.ResponsePolicyEvaluator.PolicyEvaluationResult;
import org.cote.accountmanager.olio.llm.policy.TurnPolicy;
import org.cote.accountmanager.record.BaseRecord;
import org.cote.accountmanager.schema.FieldNames;
import org.cote.accountmanager.schema.ModelNames;

/// The built-in chat workflow steps (ChatWorkflowDesign §4.3). Each wraps one stage of the pre-workflow Chat turn
/// (Chat.turn* and the POST flushes), so the shipped `standard` workflow reproduces the old continueChat /
/// ChatTurnRunner / ChatListener.oncomplete sequence exactly (TestChatGoldenWire).
///
/// Slots: `input.citations` (accumulator, rag.citations), `input.pairHistory` (memory.pairHistory),
/// `input.composed` (the user message as sent to the model before compose-time rewriting: pair history + wrapped
/// citations + the raw message), `memory.recall` (the recall block), `memory.tokens` (the ${memory.*} token values,
/// MemoryTokens), `memory.relationship` (ChatTimelineUtil.Relationship), `prompt.wire` (set once prompt.compose has
/// appended the user message and pruned), `memory.timeline` (the timeline note), `policy.result`.
///
/// No step depends on a thread-local (W2 item 12): memory.recall and prompt.compose exchange the memory tokens through
/// the `memory.tokens` slot and may run on the engine executor.
public final class ChatWorkflowSteps {
	private static final Logger logger = LogManager.getLogger(ChatWorkflowSteps.class);

	public static final String SLOT_CITATIONS = "input.citations";
	public static final String SLOT_PAIR_HISTORY = "input.pairHistory";
	public static final String SLOT_COMPOSED = "input.composed";
	public static final String SLOT_RECALL = "memory.recall";
	public static final String SLOT_MEMORY_TOKENS = "memory.tokens";
	public static final String SLOT_RELATIONSHIP = "memory.relationship";
	public static final String SLOT_TIMELINE = "memory.timeline";
	public static final String SLOT_WIRE = "prompt.wire";
	public static final String SLOT_POLICY = "policy.result";
	/// policy.run writes its result to SLOT_POLICY_RUN + its step key.
	public static final String SLOT_POLICY_RUN = "policy.result.";

	public static final String CAT_INPUT = "Input";
	public static final String CAT_MEMORY = "Memory";
	public static final String CAT_PROMPT = "Prompt";
	public static final String CAT_LLM = "LLM";
	public static final String CAT_SESSION = "Session";
	public static final String CAT_POLICY = "Policy";

	private static volatile boolean registered = false;

	private ChatWorkflowSteps() {}

	public static void use() {
		if (registered) return;
		synchronized (ChatWorkflowSteps.class) {
			if (registered) return;
			/// The flag is set only after every step is registered: a concurrent caller that sees it true must find a full registry.
			WorkflowStepRegistry.register(new InputCommand());
			WorkflowStepRegistry.register(new RagCitations());
			WorkflowStepRegistry.register(new PairHistory());
			WorkflowStepRegistry.register(new MemoryRecall());
			WorkflowStepRegistry.register(new SessionEvent());
			WorkflowStepRegistry.register(new PromptCompose());
			WorkflowStepRegistry.register(new LlmGenerate());
			WorkflowStepRegistry.register(new PolicyEvaluate());
			WorkflowStepRegistry.register(new PolicyRun());
			WorkflowStepRegistry.register(new SessionSave());
			WorkflowStepRegistry.register(new MemoryRelationship());
			WorkflowStepRegistry.register(new MemoryTimeline());
			WorkflowStepRegistry.register(new MemoryExtract());
			WorkflowStepRegistry.register(new MemoryEpisode());
			WorkflowStepRegistry.register(new MemoryGossip());
			WorkflowStepRegistry.register(new SessionTitle());
			registered = true;
		}
	}

	// ============================================================================================ helpers

	private static boolean isStream(TurnContext ctx) {
		return ctx.getRequest() != null && Boolean.TRUE.equals(ctx.getRequest().get("stream"));
	}

	/// The user message the model receives, before compose-time rewriting (wardrobe tokens, image context): pair history
	/// + wrapped citations + the raw message, exactly as ChatTurnRunner built it. Computed once per turn, after every
	/// writer of its inputs has finished (memory.recall and prompt.compose both depend on rag.citations and
	/// memory.pairHistory in the shipped workflows). A DIRECT turn's message already is the composed input.
	static String composedInput(TurnContext ctx, String citationTemplate) {
		synchronized (ctx) {
			return composedInputLocked(ctx, citationTemplate);
		}
	}

	private static String composedInputLocked(TurnContext ctx, String citationTemplate) {
		String c = ctx.getText(SLOT_COMPOSED);
		if (c != null) return c;
		if (ctx.getMode() == TurnContext.Mode.DIRECT) {
			c = ctx.getMessage();
		}
		else {
			String raw = ctx.getMessage() != null ? ctx.getMessage() : "";
			String hist = ctx.getText(SLOT_PAIR_HISTORY);
			List<Object> cits = ctx.getAccumulated(SLOT_CITATIONS);
			String citRef = "";
			if (!cits.isEmpty()) {
				citRef = System.lineSeparator() + cits.stream().map(Object::toString).collect(Collectors.joining(System.lineSeparator()));
			}
			c = (hist != null ? hist : "") + wrapCitations(ctx.getChat(), citRef, raw, citationTemplate) + raw;
		}
		ctx.put(SLOT_COMPOSED, c);
		return c;
	}

	/// The citation wrapper (the old ChatTurnRunner.wrapCitations), with the prompt.compose step's citationTemplate override.
	static String wrapCitations(Chat chat, String citRef, String message, String override) {
		if (citRef.length() == 0) return "";
		String citTpl = (override != null && !override.isBlank()) ? override
			: ((chat.getPromptConfig() != null) ? PromptUtil.getUserCitationTemplate(chat.getPromptConfig(), chat.getChatConfig()) : null);
		if (citTpl == null || citTpl.length() == 0) {
			return citRef + System.lineSeparator();
		}
		PromptBuilderContext pctx = new PromptBuilderContext(chat.getPromptConfig(), chat.getChatConfig(), citTpl, true);
		pctx.replace(TemplatePatternEnumType.USER_QUESTION, message);
		pctx.replace(TemplatePatternEnumType.USER_CITATION, citRef);
		return pctx.template.trim();
	}

	private static String citationTemplateParam(TurnContext ctx) {
		Object v = ctx.get("prompt.citationTemplate");
		return v != null ? v.toString() : null;
	}

	// ============================================================================================ PRE

	/// Slash commands (/save, /analyze, /narrate ...). A consumed command ends the turn.
	static final class InputCommand implements IWorkflowStep {
		private final StepDescriptor d = new StepDescriptor("input.command", "Slash commands", CAT_INPUT, WorkflowEngine.PHASE_PRE,
			"Runs chat slash commands (/save, /analyze, /narrate, ...). A command that consumes the message ends the turn.").singleton();
		@Override public StepDescriptor descriptor() { return d; }
		@Override public StepResult execute(TurnContext ctx, StepInstance step) {
			if (ctx.isDryRun()) return StepResult.skipped("dry run");
			String raw = ctx.getMessage();
			if (!ctx.getChat().turnCommand(ctx.getRequest(), ctx.getMode() == TurnContext.Mode.DIRECT ? raw : composedOrRaw(ctx))) {
				return StepResult.done().detail("consumed", true).endTurn();
			}
			return StepResult.done().detail("consumed", false);
		}
		/// The old continueChat checked commands on the message as received from the transport (citations prefixed);
		/// command detection keys on the message's leading "/", which a citation prefix would hide, so the raw message
		/// is what actually matched. Keep the raw message.
		private static String composedOrRaw(TurnContext ctx) {
			return ctx.getMessage() != null ? ctx.getMessage() : "";
		}
	}

	/// RAG citations for the turn (ChatUtil.getDataCitations). Parallel: reads the request and the vector store only.
	static final class RagCitations implements IWorkflowStep {
		private final StepDescriptor d = new StepDescriptor("rag.citations", "Document citations", CAT_INPUT, WorkflowEngine.PHASE_PRE,
			"Finds citations for the message in the session's attached documents (RAG) and adds them to the user message.")
			.writes(SLOT_CITATIONS).parallel();
		@Override public StepDescriptor descriptor() { return d; }
		@Override public StepResult execute(TurnContext ctx, StepInstance step) {
			ChatRequest creq = ctx.getChatRequest();
			if (creq == null || ctx.getMode() == TurnContext.Mode.DIRECT) return StepResult.skipped("no session request");
			String msg = creq.getMessage();
			if (msg == null || msg.length() == 0) {
				logger.warn("Chat message is null for " + creq.get(FieldNames.FIELD_NAME));
				return StepResult.skipped("no message");
			}
			List<String> cits = ChatUtil.getDataCitations(ctx.getUser(), ctx.getRequest(), creq);
			ctx.accumulate(SLOT_CITATIONS, step.getOrdinal(), cits);
			return StepResult.done().detail("citations", cits.size());
		}
	}

	/// Prior interactions between the session's two characters, prefixed to the user message.
	static final class PairHistory implements IWorkflowStep {
		private final StepDescriptor d = new StepDescriptor("memory.pairHistory", "Interaction history", CAT_MEMORY, WorkflowEngine.PHASE_PRE,
			"Prefixes the user message with the recorded interactions between the two characters.")
			.param(ParamDef.of("modes", ParamDef.T_ENUM, "Transports", "all", "Which transports get the history: all, stream (WebSocket) or buffer (REST).").options("all", "stream", "buffer"))
			.writes(SLOT_PAIR_HISTORY).singleton();
		@Override public StepDescriptor descriptor() { return d; }
		@Override public StepResult execute(TurnContext ctx, StepInstance step) {
			if (ctx.getMode() == TurnContext.Mode.DIRECT) return StepResult.skipped("direct turn");
			String modes = step.stringParam("modes");
			boolean stream = isStream(ctx);
			if (("stream".equals(modes) && !stream) || ("buffer".equals(modes) && stream)) {
				return StepResult.skipped("not for this transport");
			}
			BaseRecord chatCfg = ctx.getChatConfig();
			if (chatCfg == null) return StepResult.skipped("no chatConfig");
			BaseRecord sysChar = ChatParticipants.of(chatCfg).systemCharacter();
			BaseRecord userChar = ChatParticipants.of(chatCfg).userCharacter();
			if (sysChar == null || userChar == null) return StepResult.skipped("no character pair");
			IOSystem.getActiveContext().getReader().populate(sysChar, new String[] {FieldNames.FIELD_FIRST_NAME, FieldNames.FIELD_OBJECT_ID});
			IOSystem.getActiveContext().getReader().populate(userChar, new String[] {FieldNames.FIELD_FIRST_NAME, FieldNames.FIELD_OBJECT_ID});
			String h = GameUtil.getInteractionHistoryContext(ctx.getUser(), userChar, sysChar);
			if (h.length() > 0) {
				h = h + System.lineSeparator() + System.lineSeparator();
				ctx.put(SLOT_PAIR_HISTORY, h);
			}
			return StepResult.done().detail("chars", h.length());
		}
	}

	private static ParamDef[] recallParams() {
		return new ParamDef[] {
			ParamDef.of(ChatMemoryParams.P_BUDGET, ParamDef.T_INT, "Token budget", 800, "Approximate tokens of recalled memory per turn. 0 turns recall off.").range(0, 20000),
			ParamDef.of(ChatMemoryParams.P_MIN_SIMILARITY, ParamDef.T_DOUBLE, "Minimum similarity", ChatMemoryParams.DEFAULT_RECALL_MIN_SIMILARITY, "Semantic matches below this cosine similarity are dropped. 0 = 0.45.").range(0, 1),
			ParamDef.of(ChatMemoryParams.P_HALF_LIFE, ParamDef.T_DOUBLE, "Recency half-life (minutes)", 30.0, "How fast a memory's recency weight halves.").range(0, 1000000),
			ParamDef.of(ChatMemoryParams.P_MMR_LAMBDA, ParamDef.T_DOUBLE, "MMR lambda", 0.5, "Relevance vs diversity (1 = relevance only).").range(0, 1),
			ParamDef.of(ChatMemoryParams.P_ESSENTIAL, ParamDef.T_INT, "Essential importance", 8, "Memories at or above this importance are always considered.").range(0, 10),
			ParamDef.of(ChatMemoryParams.P_DEDUP, ParamDef.T_DOUBLE, "Dedup similarity", 0.8, "Recalled memories more similar than this to one already chosen are dropped.").range(0, 1),
			ParamDef.of(ChatMemoryParams.P_INJECTION_STYLE, ParamDef.T_ENUM, "Injection style", "systemSection", "How recalled memories are formatted: a markdown section (systemSection) or an MCP context block (mcp).").options("systemSection", "mcp"),
			ParamDef.of(ChatMemoryParams.P_RECALL_IN_SYSTEM, ParamDef.T_BOOLEAN, "Recall in system prompt", false, "Also place the recall block in the system prompt."),
			ParamDef.of(ChatMemoryParams.P_EPISODE_HALF_LIFE, ParamDef.T_DOUBLE, "Recency half-life (episodes)", 2.0, "For memories linked to an episode of this conversation: how many later episodes until their recency weight reaches ~0.63. Wall-clock half-life applies to the rest.").range(0, 1000)
		};
	}

	private static ParamDef[] extractParams() {
		return new ParamDef[] {
			ParamDef.of(ChatMemoryParams.P_EVERY, ParamDef.T_INT, "Extract every N turns", 5, "Run memory extraction after every N user turns.").range(1, 1000),
			ParamDef.of(ChatMemoryParams.P_SKIP_ECHO, ParamDef.T_DOUBLE, "Skip-echo threshold", 0.7, "Skip extraction when the exchange mostly echoes recalled memories.").range(0, 1),
			ParamDef.of(ChatMemoryParams.P_PROMPT, ParamDef.T_STRING, "Extraction prompt", "memoryExtractionMultiAspect", "Name of the extraction prompt in the chat operations prompts."),
			ParamDef.of(ChatMemoryParams.P_TYPES, ParamDef.T_STRING, "Memory types", "FACT,RELATIONSHIP,DISCOVERY,DECISION,INSIGHT", "Comma-separated memory types to extract."),
			ParamDef.of(ChatMemoryParams.P_MAX_CONVERSATION, ParamDef.T_INT, "Max per conversation", 100, "Cap on memories extracted from one conversation.").range(0, 100000)
		};
	}

	/// Layer 1-3 memory recall for the character pair; its params are the former chatConfig memory recall fields.
	static final class MemoryRecall implements IWorkflowStep {
		private final StepDescriptor d;
		MemoryRecall() {
			d = new StepDescriptor("memory.recall", "Memory recall", CAT_MEMORY, WorkflowEngine.PHASE_PRE,
				"Recalls memories for the character pair and feeds them to the prompt (${memory.*} tokens, memoryBudget sections, or a note on the message).")
				.reads(SLOT_COMPOSED).writes(SLOT_RECALL, SLOT_MEMORY_TOKENS).singleton().parallel();
			for (ParamDef p : recallParams()) d.param(p);
		}
		@Override public StepDescriptor descriptor() { return d; }
		@Override public void configure(TurnContext ctx, StepInstance step, boolean active) {
			/// DIRECT: the Chat's own params (set by its caller) stand.
			if (ctx.getMode() == TurnContext.Mode.DIRECT) return;
			ChatMemoryParams mp = ctx.getChat().getMemoryParams();
			mp.setAll(step.getParams());
			mp.setRecallEnabled(active);
		}
		@Override public StepResult execute(TurnContext ctx, StepInstance step) {
			ChatMemoryParams mp = ctx.getChat().getMemoryParams();
			String r = ctx.getChat().turnRecall(composedInput(ctx, citationTemplateParam(ctx)));
			if (!mp.isRecallEnabled()) {
				return StepResult.skipped("budget is 0");
			}
			if (r != null && !r.isEmpty()) ctx.put(SLOT_RECALL, r);
			ctx.put(SLOT_MEMORY_TOKENS, ctx.getChat().getRecallTokens());
			return StepResult.done().detail("recallChars", r != null ? r.length() : 0)
				.detail("budget", mp.getBudget()).detail("minSimilarity", mp.getRecallMinSimilarity());
		}
	}

	/// The conversation's olio.event (on the chatRequest; created as the user in ~/Events on the first turn).
	static final class SessionEvent implements IWorkflowStep {
		private final StepDescriptor d = new StepDescriptor("session.event", "Conversation event", CAT_SESSION, WorkflowEngine.PHASE_PRE,
			"Creates the conversation's event (owned by you, in ~/Events) on the first turn and links it to the session.").singleton();
		@Override public StepDescriptor descriptor() { return d; }
		@Override public StepResult execute(TurnContext ctx, StepInstance step) {
			if (ctx.isDryRun()) return StepResult.skipped("dry run");
			if (ctx.getChatConfig() == null) return StepResult.skipped("no chatConfig");
			String oid = ctx.getChatRequestObjectId();
			if (oid == null) return StepResult.skipped("no session request");
			BaseRecord ev = ChatEventUtil.getOrCreateChatEvent(ctx.getUser(), oid, ctx.getChatConfig());
			return ev != null ? StepResult.done().detail("event", ev.get(FieldNames.FIELD_OBJECT_ID)) : StepResult.failed("event not created");
		}
	}

	/// Template and token handling: system prompt / intro refresh from the template, wardrobe and image tokens, then the
	/// user message is appended.
	static final class PromptCompose implements IWorkflowStep {
		private final StepDescriptor d = new StepDescriptor("prompt.compose", "Compose prompt", CAT_PROMPT, WorkflowEngine.PHASE_PRE,
			"Builds the system prompt and intros from the prompt template and token values, applies message tokens, and appends the user message.")
			.param(ParamDef.of("refreshEachTurn", ParamDef.T_BOOLEAN, "Refresh each turn", true, "Rebuild the system prompt and intros from the template every turn (fresh memory, scene and episode tokens)."))
			.param(ParamDef.of("memoryTokens", ParamDef.T_BOOLEAN, "Memory tokens", true, "Fill ${memory.*} tokens and memoryBudget-conditioned sections from memory recall."))
			.param(ParamDef.of("wardrobeTokens", ParamDef.T_BOOLEAN, "Wardrobe tokens", true, "Apply ${outfit...}, ${dress...}, ${give...} tokens in the user's message."))
			.param(ParamDef.of("imageTokens", ParamDef.T_BOOLEAN, "Image tokens", true, "Add the description and tags of images referenced in the message."))
			.param(ParamDef.of("citationTemplate", ParamDef.T_TEXT, "Citation template", "", "Wraps document citations (${userQuestion}, ${userCitation}). Empty = the prompt config's."))
			.param(ParamDef.of("extraTokens", ParamDef.T_TEXT, "Extra tokens (JSON)", "{}", "A JSON object of ${name} -> value replacements applied to the composed system prompt and intros."))
			.reads(SLOT_COMPOSED, SLOT_RECALL, SLOT_MEMORY_TOKENS, SLOT_RELATIONSHIP).writes(SLOT_WIRE).singleton().parallel().ownTemplate();
		@Override public StepDescriptor descriptor() { return d; }
		@Override public void configure(TurnContext ctx, StepInstance step, boolean active) {
			String ct = step.stringParam("citationTemplate");
			if (active && ct != null && !ct.isBlank()) ctx.put("prompt.citationTemplate", ct);
		}
		@Override public StepResult execute(TurnContext ctx, StepInstance step) {
			Chat.PromptOptions o = new Chat.PromptOptions();
			o.refresh = step.boolParam("refreshEachTurn");
			o.memoryTokens = step.boolParam("memoryTokens");
			/// Wardrobe tokens write (apparel records, memberships, inUse) — never in a dry run, which persists nothing.
			o.wardrobeTokens = step.boolParam("wardrobeTokens") && !ctx.isDryRun();
			o.imageTokens = step.boolParam("imageTokens");
			o.template = step.getPromptTemplate();
			Map<String, Object> extra;
			try {
				extra = ChatWorkflowUtil.parseObject(step.stringParam("extraTokens"));
			}
			catch (IllegalArgumentException e) {
				return StepResult.failed("extraTokens is not a JSON object: " + e.getMessage());
			}
			Map<String, String> tokens = new LinkedHashMap<>();
			Object relo = ctx.get(SLOT_RELATIONSHIP);
			if (relo instanceof ChatTimelineUtil.Relationship) {
				ChatTimelineUtil.Relationship rel = (ChatTimelineUtil.Relationship) relo;
				/// ${relationship.*} first, so an explicit extraTokens entry of the same name wins.
				tokens.putAll(ChatTimelineUtil.relationshipTokens(rel));
				if (rel.episodes > 0) o.relationshipSummary = String.join("; ", rel.lines);
			}
			for (Map.Entry<String, Object> e : extra.entrySet()) {
				tokens.put(e.getKey(), e.getValue() != null ? e.getValue().toString() : "");
			}
			o.extraTokens = tokens;
			Object mto = ctx.get(SLOT_MEMORY_TOKENS);
			if (mto instanceof MemoryTokens) o.memory = (MemoryTokens) mto;
			String msg = composedInput(ctx, step.stringParam("citationTemplate"));
			ctx.getChat().turnCompose(ctx.getRequest(), msg, o);
			ctx.put(SLOT_WIRE, Boolean.TRUE);
			StepResult r = StepResult.done().detail("messageChars", msg != null ? msg.length() : 0);
			if (o.template != null) r.detail("template", o.template.get(FieldNames.FIELD_NAME));
			if (!extra.isEmpty()) r.detail("extraTokens", extra.keySet());
			return r;
		}
	}

	// ============================================================================================ GENERATE

	static final class LlmGenerate implements IWorkflowStep {
		private final StepDescriptor d = new StepDescriptor("llm.generate", "Generate reply", CAT_LLM, WorkflowEngine.PHASE_GENERATE,
			"Sends the composed conversation to the session's model and records the reply (streamed over WebSocket, buffered over REST).").singleton();
		@Override public StepDescriptor descriptor() { return d; }
		@Override public StepResult execute(TurnContext ctx, StepInstance step) {
			OpenAIResponse resp = ctx.getChat().turnGenerate(ctx.getRequest());
			if (ctx.isDeferred()) {
				/// The task worker generated the reply (blocking, buffered, whatever the transport).
				ctx.setResponse(resp);
				StepResult r = StepResult.done().detail("deferred", true);
				return resp != null ? r : r.detail("response", "none");
			}
			if (!isStream(ctx)) {
				ctx.setResponse(resp);
				return resp != null ? StepResult.done() : StepResult.done().detail("response", "none");
			}
			return StepResult.done().detail("stream", true);
		}
	}

	// ============================================================================================ POST

	static final class PolicyEvaluate implements IWorkflowStep {
		private final StepDescriptor d = new StepDescriptor("policy.evaluate", "Response policy", CAT_POLICY, WorkflowEngine.PHASE_POST,
			"Evaluates the reply against the chatConfig's policy (and a mid-stream violation), reports a violation and runs auto-tuning.")
			.writes(SLOT_POLICY).singleton();
		@Override public StepDescriptor descriptor() { return d; }
		@Override public StepResult execute(TurnContext ctx, StepInstance step) {
			Chat chat = ctx.getChat();
			boolean stream = isStream(ctx);
			PolicyEvaluationResult mid = stream ? chat.getMidStreamViolation() : null;
			PolicyEvaluationResult res;
			if (mid != null) {
				logger.info("Using mid-stream policy violation result: " + mid.getViolationSummary());
				res = mid;
			}
			else {
				res = chat.evaluateResponsePolicy(ctx.getRequest(), ctx.getResponse());
			}
			if (res == null) return StepResult.done().detail("policy", "none");
			ctx.put(SLOT_POLICY, res);
			if (!res.isPermitted()) {
				if (stream) {
					logger.warn("Policy violation in stream response: " + res.getViolationSummary());
					if (ctx.getTransport() != null) ctx.getTransport().onPolicyViolation(ctx.getRequest(), ctx.getResponse(), res);
				}
				chat.handleAutotuning(ctx.getRequest(), res);
				return StepResult.done().detail("permitted", false).detail("summary", res.getViolationSummary());
			}
			return StepResult.done().detail("permitted", true);
		}
	}

	/// Runs one explicitly named policy on the reply (UAT 5), independent of the chatConfig's policy: a shipped policy
	/// template (olio/llm/policy.<name>.json) or a policy.policy the chat user can read. Evaluated the same way as the
	/// chatConfig's policy: during streaming (Chat's mid-stream check) and on the finished reply. Reports only; auto-tuning
	/// stays with policy.evaluate, which tunes the chatConfig's own prompt.
	static final class PolicyRun implements IWorkflowStep {
		private final StepDescriptor d = new StepDescriptor("policy.run", "Run policy", CAT_POLICY, WorkflowEngine.PHASE_POST,
			"Evaluates the reply against one named policy (a policy record or a policy template), whether or not the chatConfig uses it. Reports a violation; does not auto-tune.")
			.param(ParamDef.of("policy", ParamDef.T_OBJECT, "Policy", "", "The policy record to run (read as the chat user).").model(ModelNames.MODEL_POLICY))
			.param(ParamDef.of("policyTemplate", ParamDef.T_STRING, "Policy template", "", "Or a shipped policy template name (olio/llm/policy.<name>.json), e.g. rpg."));
		@Override public StepDescriptor descriptor() { return d; }

		@Override public void validate(BaseRecord user, StepInstance step, List<String> errors) {
			String oid = step.stringParam("policy");
			String tmpl = step.stringParam("policyTemplate");
			boolean hasOid = oid != null && !oid.isBlank();
			boolean hasTmpl = tmpl != null && !tmpl.isBlank();
			if (hasOid == hasTmpl) {
				errors.add("policy.run: set exactly one of policy or policyTemplate");
				return;
			}
			if (hasTmpl && !ResponsePolicyEvaluator.templateExists(tmpl.trim())) {
				errors.add("policy.run: policy template " + tmpl.trim() + " does not exist");
			}
			if (hasOid && user != null && readPolicy(user, oid.trim()) == null) {
				errors.add("policy.run: policy " + oid.trim() + " is not readable by this user");
			}
		}

		@Override public void configure(TurnContext ctx, StepInstance step, boolean active) {
			if (!active || ctx.getChat() == null) return;
			String oid = step.stringParam("policy");
			String tmpl = step.stringParam("policyTemplate");
			if (tmpl != null && !tmpl.isBlank()) {
				ctx.getChat().addTurnPolicy(new TurnPolicy(step.getKey(), tmpl, null));
			}
			else if (oid != null && !oid.isBlank() && ctx.getUser() != null) {
				BaseRecord rec = readPolicy(ctx.getUser(), oid.trim());
				if (rec != null) ctx.getChat().addTurnPolicy(new TurnPolicy(step.getKey(), null, rec));
				else logger.warn("policy.run " + step.getKey() + ": policy " + oid + " is not readable");
			}
		}

		/// The policy as the user through the AccessClient (PBAC decides), fully planned for the policy evaluator.
		static BaseRecord readPolicy(BaseRecord user, String objectId) {
			Query q = QueryUtil.createQuery(ModelNames.MODEL_POLICY, FieldNames.FIELD_OBJECT_ID, objectId);
			q.field(FieldNames.FIELD_ORGANIZATION_ID, (long) user.get(FieldNames.FIELD_ORGANIZATION_ID));
			q.planMost(true);
			q.setCache(false);
			return IOSystem.getActiveContext().getAccessPoint().find(user, q);
		}

		@Override public StepResult execute(TurnContext ctx, StepInstance step) {
			Chat chat = ctx.getChat();
			TurnPolicy tp = null;
			for (TurnPolicy t : chat.getTurnPolicies()) {
				if (step.getKey().equals(t.getKey())) { tp = t; break; }
			}
			if (tp == null) return StepResult.done().detail("policy", "none");
			boolean stream = isStream(ctx);
			PolicyEvaluationResult mid = stream ? chat.getMidStreamTurnViolation(step.getKey()) : null;
			PolicyEvaluationResult res = (mid != null) ? mid : chat.evaluateTurnPolicy(tp, ctx.getRequest(), ctx.getResponse());
			if (res == null) return StepResult.done().detail("policy", tp.getLabel()).detail("result", "none");
			ctx.put(SLOT_POLICY_RUN + step.getKey(), res);
			StepResult r = StepResult.done().detail("policy", tp.getLabel()).detail("permitted", res.isPermitted());
			if (mid != null) r.detail("midStream", true);
			if (!res.isPermitted()) {
				if (stream && ctx.getTransport() != null) ctx.getTransport().onPolicyViolation(ctx.getRequest(), ctx.getResponse(), res);
				r.detail("summary", res.getViolationSummary());
			}
			return r;
		}
	}

	static final class SessionSave implements IWorkflowStep {
		private final StepDescriptor d = new StepDescriptor("session.save", "Save session", CAT_SESSION, WorkflowEngine.PHASE_POST,
			"Saves the conversation (and its narrative vectors).").singleton();
		@Override public StepDescriptor descriptor() { return d; }
		@Override public StepResult execute(TurnContext ctx, StepInstance step) {
			ctx.getChat().saveSession(ctx.getRequest());
			return StepResult.done();
		}
	}

	/// Memory extraction; its params are the former chatConfig memory extraction fields. Its cadence marker lives in
	/// the conversation's workflowInstance.state[stepKey].lastAt.
	static final class MemoryExtract implements IWorkflowStep {
		private final StepDescriptor d;
		MemoryExtract() {
			d = new StepDescriptor("memory.extract", "Memory extraction", CAT_MEMORY, WorkflowEngine.PHASE_POST,
				"Extracts memories from the conversation every N turns, after the reply.").singleton();
			for (ParamDef p : extractParams()) d.param(p);
		}
		@Override public StepDescriptor descriptor() { return d; }
		@Override public void configure(TurnContext ctx, StepInstance step, boolean active) {
			if (ctx.getMode() == TurnContext.Mode.DIRECT) return;
			ChatMemoryParams mp = ctx.getChat().getMemoryParams();
			mp.setAll(step.getParams());
			mp.setExtractEnabled(active);
			if (active && ctx.getInstanceState() != null) {
				ctx.getChat().setMemoryMarkerStore(ctx.getInstanceState().markerStore(step.getKey()));
			}
		}
		@Override public StepResult execute(TurnContext ctx, StepInstance step) {
			ctx.getChat().flushPendingMemory(ctx.getRequest());
			ChatMemoryParams mp = ctx.getChat().getMemoryParams();
			return StepResult.done().detail("every", mp.getExtractionEvery());
		}
	}

	// ============================================================================================ W2 memory steps

	/// The relationship between the two characters, derived on the fly from this conversation's episodes (valence,
	/// trend, last betrayal / threat, counts; never persisted). Replaces recall's RELATIONSHIP budget slice and fills
	/// ${memory.relationship} and the ${relationship.*} tokens (through prompt.compose).
	static final class MemoryRelationship implements IWorkflowStep {
		private final StepDescriptor d = new StepDescriptor("memory.relationship", "Relationship", CAT_MEMORY, WorkflowEngine.PHASE_PRE,
			"Derives the relationship between the characters from this conversation's episodes (valence, trend, last betrayal or threat) and feeds it to the prompt (${relationship.*}, ${memory.relationship}).")
			.param(ParamDef.of("halfLifeEpisodes", ParamDef.T_INT, "Half-life (episodes)", 3, "An episode's weight halves every N later episodes.").range(1, 100))
			.writes(SLOT_RELATIONSHIP).singleton().parallel();
		@Override public StepDescriptor descriptor() { return d; }
		@Override public void configure(TurnContext ctx, StepInstance step, boolean active) {
			if (ctx.getMode() == TurnContext.Mode.DIRECT) return;
			ctx.getChat().getMemoryParams().setRelationshipDerived(active);
		}
		@Override public StepResult execute(TurnContext ctx, StepInstance step) {
			String oid = ctx.getChatRequestObjectId();
			if (oid == null || ctx.getChatConfig() == null) return StepResult.skipped("no session");
			List<ChatTimelineUtil.Episode> eps = ChatTimelineUtil.listEpisodes(ctx.getUser(), oid);
			List<OpenAIMessage> msgs = ctx.getRequest() != null ? ctx.getRequest().getMessages() : null;
			ChatTimelineUtil.Relationship rel = ChatTimelineUtil.relationship(eps,
				ChatTimelineUtil.characterName(ChatParticipants.of(ctx.getChatConfig()).systemCharacter()),
				ChatTimelineUtil.characterName(ChatParticipants.of(ctx.getChatConfig()).userCharacter()),
				msgs != null ? msgs.size() : 0, msgs, step.intParam("halfLifeEpisodes"));
			ctx.put(SLOT_RELATIONSHIP, rel);
			return StepResult.done().detail("episodes", rel.episodes).detail("valence", rel.valence).detail("trend", rel.trend)
				.detail("lines", rel.lines);
		}
	}

	/// Episodes that scrolled out of the wire window, rendered deterministically into a note placed before the latest
	/// user message on the wire only. Runs after prompt.compose (reads prompt.wire), when this turn's pruning is known.
	static final class MemoryTimeline implements IWorkflowStep {
		private final StepDescriptor d = new StepDescriptor("memory.timeline", "Episode timeline", CAT_MEMORY, WorkflowEngine.PHASE_PRE,
			"Reminds the model of episodes (betrayals, threats, bargains...) that are no longer in the visible history, with a note before your message.")
			.param(ParamDef.of("header", ParamDef.T_TEXT, "Header", ChatTimelineUtil.DEFAULT_HEADER, "First line of the note."))
			.param(ParamDef.of("entryTemplate", ParamDef.T_TEXT, "Entry template", ChatTimelineUtil.DEFAULT_ENTRY,
				"One line per episode: ${ago}, ${type}, ${description}, ${actor}, ${interactor}, ${actorClaim}, ${interactorClaim}, ${actorOutcome}, ${interactorOutcome}, ${threat}, ${claims}, ${outcomes}."))
			.param(ParamDef.of("maxEntries", ParamDef.T_INT, "Most entries", 8, "Only the newest N scrolled-out episodes.").range(1, 100))
			.reads(SLOT_WIRE).writes(SLOT_TIMELINE).singleton().parallel();
		@Override public StepDescriptor descriptor() { return d; }
		@Override public StepResult execute(TurnContext ctx, StepInstance step) {
			String oid = ctx.getChatRequestObjectId();
			OpenAIRequest req = ctx.getRequest();
			if (oid == null || req == null || ctx.getChatConfig() == null) return StepResult.skipped("no session");
			List<ChatTimelineUtil.Episode> eps = ChatTimelineUtil.listEpisodes(ctx.getUser(), oid);
			List<OpenAIMessage> msgs = req.getMessages();
			int wireStart = ChatTimelineUtil.wireStart(msgs, ctx.getChat().getMessageOffset(req));
			List<ChatTimelineUtil.Episode> out = ChatTimelineUtil.scrolledOut(eps, wireStart);
			int max = step.intParam("maxEntries");
			String note = ChatTimelineUtil.renderTimeline(out, step.stringParam("header"), step.stringParam("entryTemplate"),
				ChatTimelineUtil.characterName(ChatParticipants.of(ctx.getChatConfig()).systemCharacter()),
				ChatTimelineUtil.characterName(ChatParticipants.of(ctx.getChatConfig()).userCharacter()),
				msgs.size(), msgs, max);
			ctx.getChat().setTimelineNote(req, note);
			if (!note.isEmpty()) ctx.put(SLOT_TIMELINE, note);
			return StepResult.done().detail("episodes", eps.size()).detail("wireStart", wireStart)
				.detail("entries", Math.min(out.size(), max > 0 ? max : out.size())).detail("note", note);
		}
	}

	/// Episodes in flight in this JVM (instance + step key + range) and their failed attempts: a replay skips the first
	/// and gives up after MAX_EPISODE_ATTEMPTS of the second.
	private static final java.util.Set<String> inFlightEpisodes = java.util.concurrent.ConcurrentHashMap.newKeySet();
	private static final Map<String, Integer> episodeAttempts = new java.util.concurrent.ConcurrentHashMap<>();
	static final int MAX_EPISODE_ATTEMPTS = 3;

	/// One combined LLM call per cadence window: the episodes (olio.interaction, one or more, with claims, drivers and
	/// threat) and, under each, the memories it produced (linked to it). Runs after the reply, off the turn thread, and
	/// records its window in workflowInstance.state[key].pending first, so a window lost to a restart is replayed on
	/// the next turn (idempotent per range: EpisodeExtractor skips a range that already has episodes).
	static final class MemoryEpisode implements IWorkflowStep {
		private final StepDescriptor d = new StepDescriptor("memory.episode", "Episodes", CAT_MEMORY, WorkflowEngine.PHASE_POST,
			"Every N messages, records what happened between the characters (betrayals, threats, bargains, help...) as episodes, with the memories each one produced.")
			.param(ParamDef.of("memoryEpisodeEvery", ParamDef.T_INT, "Every N messages", 6, "Run after every N new messages (user and assistant).").range(1, 1000))
			.param(ParamDef.of("memoryEpisodeMax", ParamDef.T_INT, "Most episodes per window", 3, "At most this many episodes from one window.").range(1, EpisodeExtractor.MAX_EPISODES_CAP))
			.param(ParamDef.of("memoryEpisodePrompt", ParamDef.T_STRING, "Episode prompt", ChatUtil.MEMORY_EPISODE, "Name of the episode prompt template (PromptTemplates library, then the shipped one)."))
			.param(ParamDef.of(ChatMemoryParams.P_TYPES, ParamDef.T_STRING, "Memory types", EpisodeExtractor.DEFAULT_TYPES, "Comma-separated memory types an episode may produce."))
			.singleton().ownConfig();
		@Override public StepDescriptor descriptor() { return d; }
		/// Tells recall whether episodes are being produced (ChatMemoryParams.dropsRelationshipSlice).
		@Override public void configure(TurnContext ctx, StepInstance step, boolean active) {
			if (ctx.getMode() == TurnContext.Mode.DIRECT || ctx.getChat() == null) return;
			ctx.getChat().getMemoryParams().setEpisodeEnabled(active);
		}
		@Override public StepResult execute(TurnContext ctx, StepInstance step) {
			if (ctx.isDryRun()) return StepResult.skipped("dry run");
			Chat chat = ctx.getChat();
			OpenAIRequest req = ctx.getRequest();
			String oid = ctx.getChatRequestObjectId();
			if (oid == null || req == null || ctx.getChatConfig() == null) return StepResult.skipped("no session");
			if (!org.cote.accountmanager.olio.llm.MemoryDiagnostics.hasCharacterPair(ctx.getChatConfig())) return StepResult.skipped("no character pair");
			InstanceState st = ctx.getInstanceState();
			String key = step.getKey();
			String lockBase = (st.getInstanceObjectId() != null ? st.getInstanceObjectId() : oid) + ":" + key;
			List<OpenAIMessage> msgs = new java.util.ArrayList<>(req.getMessages());
			int size = msgs.size();
			int every = step.intParam("memoryEpisodeEvery");
			int lastAt = st.getInt(key, InstanceState.K_LAST_AT);
			if (lastAt > size) lastAt = 0;
			int start = lastAt > 0 ? lastAt : chat.getMessageOffset(req);
			if (every > 0 && size - start >= every) {
				if (!st.addPending(key, start, size)) logger.warn("memory.episode: could not record window " + start + "-" + size);
				st.set(key, InstanceState.K_LAST_AT, size);
			}
			List<int[]> work = new java.util.ArrayList<>();
			for (int[] r : st.pending(key)) {
				if (r[1] > size) { st.removePending(key, r[0], r[1]); continue; }
				if (inFlightEpisodes.add(lockBase + ":" + r[0] + "-" + r[1])) work.add(r);
			}
			if (work.isEmpty()) {
				return StepResult.done().detail("every", every).detail("lastAt", Math.max(lastAt, 0)).detail("windows", 0);
			}
			Chat llmChat = step.getChatConfig() != null ? new Chat(ctx.getUser(), step.getChatConfig(), chat.getPromptConfig()) : chat;
			String prompt = step.stringParam("memoryEpisodePrompt");
			int max = step.intParam("memoryEpisodeMax");
			String types = step.stringParam(ChatMemoryParams.P_TYPES);
			org.cote.accountmanager.record.BaseRecord user = ctx.getUser();
			java.util.concurrent.CompletableFuture.runAsync(() -> {
				for (int[] r : work) {
					String k = lockBase + ":" + r[0] + "-" + r[1];
					boolean slot = false;
					try {
						slot = chat.tryAcquireAsyncLLMSlot("episode");
						if (!slot) {
							logger.info("memory.episode: LLM slot busy; window " + r[0] + "-" + r[1] + " stays pending for the next turn");
							continue;
						}
						EpisodeExtractor.Result res = EpisodeExtractor.extract(user, chat, llmChat, msgs, r[0], r[1], oid, prompt, max, types);
						if (res.failure == null) {
							st.removePending(key, r[0], r[1]);
							episodeAttempts.remove(k);
							if (!res.skipped) chat.notifyMemoryEvent(req, "extracted", "episode|" + res.interactions.size() + " episode(s), " + res.memories.size() + " memories");
						}
						else {
							episodeFailed(st, key, r, k, res.failure, chat, req);
						}
					}
					catch (Exception e) {
						logger.warn("memory.episode: window " + r[0] + "-" + r[1] + " errored: " + e.getMessage(), e);
						/// An exception counts as a failed attempt too, or a throwing extractor replays every turn forever.
						episodeFailed(st, key, r, k, String.valueOf(e.getMessage()), chat, req);
					}
					finally {
						if (slot) chat.releaseAsyncLLMSlot();
						inFlightEpisodes.remove(k);
					}
				}
			});
			return StepResult.done().detail("every", every).detail("lastAt", st.getInt(key, InstanceState.K_LAST_AT)).detail("windows", work.size());
		}
	}

	/// One failed attempt of an episode window; after MAX_EPISODE_ATTEMPTS the window is dropped from pending.
	private static void episodeFailed(InstanceState st, String key, int[] r, String k, String failure, Chat chat, OpenAIRequest req) {
		int n = episodeAttempts.merge(k, 1, Integer::sum);
		logger.warn("memory.episode: window " + r[0] + "-" + r[1] + " failed (" + failure + "), attempt " + n + "/" + MAX_EPISODE_ATTEMPTS);
		if (n >= MAX_EPISODE_ATTEMPTS) {
			st.removePending(key, r[0], r[1]);
			episodeAttempts.remove(k);
			chat.notifyMemoryEvent(req, "gaveup", "episode|" + failure);
		}
	}

	/// Cross-character gossip suggestions (POST /memory/gossip). Has no turn work: the session info (sessionInfo.gossip)
	/// reports whether the workflow enables it and with which settings, and the Ux passes them to /memory/gossip.
	static final class MemoryGossip implements IWorkflowStep {
		private final StepDescriptor d = new StepDescriptor("memory.gossip", "Gossip suggestions", CAT_MEMORY, WorkflowEngine.PHASE_POST,
			"Offers memories other characters hold about the subject (the gossip button in the chat composer). No work during the turn.")
			.param(ParamDef.of("gossipThreshold", ParamDef.T_DOUBLE, "Minimum relevance", 0.65, "Suggestions scoring below this are not offered.").range(0, 1))
			.param(ParamDef.of("gossipMaxSuggestions", ParamDef.T_INT, "Most suggestions", 5, "At most this many suggestions.").range(1, 50))
			.singleton().parallel();
		@Override public StepDescriptor descriptor() { return d; }
		@Override public StepResult execute(TurnContext ctx, StepInstance step) {
			return StepResult.skipped("settings only");
		}
	}

	static final class SessionTitle implements IWorkflowStep {
		private final StepDescriptor d = new StepDescriptor("session.title", "Title and icon", CAT_SESSION, WorkflowEngine.PHASE_POST,
			"Sets a title and icon for the conversation after the first exchange (when the chatConfig's autoTitle is on).").singleton();
		@Override public StepDescriptor descriptor() { return d; }
		@Override public StepResult execute(TurnContext ctx, StepInstance step) {
			if (isStream(ctx)) {
				if (ctx.getTransport() == null) return StepResult.skipped("no stream transport");
				ctx.getTransport().runTitle(ctx.getChat(), ctx.getRequest());
				return StepResult.done();
			}
			ctx.getChat().turnTitleBuffer(ctx.getRequest());
			return StepResult.done();
		}
	}
}
