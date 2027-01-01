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
import org.cote.accountmanager.olio.llm.ChatUtil;
import org.cote.accountmanager.olio.llm.OpenAIResponse;
import org.cote.accountmanager.olio.llm.PromptBuilderContext;
import org.cote.accountmanager.olio.llm.PromptUtil;
import org.cote.accountmanager.olio.llm.TemplatePatternEnumType;
import org.cote.accountmanager.olio.llm.policy.ResponsePolicyEvaluator.PolicyEvaluationResult;
import org.cote.accountmanager.record.BaseRecord;
import org.cote.accountmanager.schema.FieldNames;

/// The built-in chat workflow steps (ChatWorkflowDesign §4.3). Each wraps one stage of the pre-workflow Chat turn
/// (Chat.turn* and the POST flushes), so the shipped `standard` workflow reproduces the old continueChat /
/// ChatTurnRunner / ChatListener.oncomplete sequence exactly (TestChatGoldenWire).
///
/// Slots: `input.citations` (accumulator, rag.citations), `input.pairHistory` (memory.pairHistory),
/// `input.composed` (the user message as sent to the model before compose-time rewriting: pair history + wrapped
/// citations + the raw message), `memory.recall` (the recall block), `policy.result`.
public final class ChatWorkflowSteps {
	private static final Logger logger = LogManager.getLogger(ChatWorkflowSteps.class);

	public static final String SLOT_CITATIONS = "input.citations";
	public static final String SLOT_PAIR_HISTORY = "input.pairHistory";
	public static final String SLOT_COMPOSED = "input.composed";
	public static final String SLOT_RECALL = "memory.recall";
	public static final String SLOT_POLICY = "policy.result";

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
			WorkflowStepRegistry.register(new SessionSave());
			WorkflowStepRegistry.register(new MemoryKeyframe());
			WorkflowStepRegistry.register(new MemoryExtract());
			WorkflowStepRegistry.register(new MemoryInteraction());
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
			String h = GameUtil.getInteractionHistoryContext(userChar, sysChar);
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
			ParamDef.of(ChatMemoryParams.P_RECALL_IN_SYSTEM, ParamDef.T_BOOLEAN, "Recall in system prompt", false, "Also place the recall block in the system prompt.")
		};
	}

	private static ParamDef[] extractParams() {
		return new ParamDef[] {
			ParamDef.of(ChatMemoryParams.P_EVERY, ParamDef.T_INT, "Extract every N turns", 5, "Run memory extraction after every N user turns.").range(1, 1000),
			ParamDef.of(ChatMemoryParams.P_SKIP_ECHO, ParamDef.T_DOUBLE, "Skip-echo threshold", 0.7, "Skip extraction when the exchange mostly echoes recalled memories.").range(0, 1),
			ParamDef.of(ChatMemoryParams.P_PROMPT, ParamDef.T_STRING, "Extraction prompt", "memoryExtractionMultiAspect", "Name of the extraction prompt in the chat operations prompts."),
			ParamDef.of(ChatMemoryParams.P_MAX_PER_SEGMENT, ParamDef.T_INT, "Max per segment", 1, "Most memories extracted from one segment.").range(1, 50),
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
				.reads(SLOT_COMPOSED).writes(SLOT_RECALL).singleton();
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
			.reads(SLOT_COMPOSED, SLOT_RECALL).singleton().ownTemplate();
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
			for (Map.Entry<String, Object> e : extra.entrySet()) {
				tokens.put(e.getKey(), e.getValue() != null ? e.getValue().toString() : "");
			}
			o.extraTokens = tokens;
			String msg = composedInput(ctx, step.stringParam("citationTemplate"));
			ctx.getChat().turnCompose(ctx.getRequest(), msg, o);
			StepResult r = StepResult.done().detail("messageChars", msg != null ? msg.length() : 0);
			if (o.template != null) r.detail("template", o.template.get(FieldNames.FIELD_NAME));
			if (!tokens.isEmpty()) r.detail("extraTokens", tokens.keySet());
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

	static final class SessionSave implements IWorkflowStep {
		private final StepDescriptor d = new StepDescriptor("session.save", "Save session", CAT_SESSION, WorkflowEngine.PHASE_POST,
			"Saves the conversation (and its narrative vectors).").singleton();
		@Override public StepDescriptor descriptor() { return d; }
		@Override public StepResult execute(TurnContext ctx, StepInstance step) {
			ctx.getChat().saveSession(ctx.getRequest());
			return StepResult.done();
		}
	}

	static final class MemoryKeyframe implements IWorkflowStep {
		private final StepDescriptor d = new StepDescriptor("memory.keyframe", "Keyframe", CAT_MEMORY, WorkflowEngine.PHASE_POST,
			"Runs the keyframe (conversation summary) queued during the turn, after the reply.").singleton();
		@Override public StepDescriptor descriptor() { return d; }
		@Override public StepResult execute(TurnContext ctx, StepInstance step) {
			ctx.getChat().flushPendingKeyframe(ctx.getRequest());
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

	static final class MemoryInteraction implements IWorkflowStep {
		private final StepDescriptor d = new StepDescriptor("memory.interaction", "Interaction extraction", CAT_MEMORY, WorkflowEngine.PHASE_POST,
			"Records the interaction between the characters queued during the turn.").singleton();
		@Override public StepDescriptor descriptor() { return d; }
		@Override public StepResult execute(TurnContext ctx, StepInstance step) {
			ctx.getChat().flushPendingInteraction(ctx.getRequest());
			return StepResult.done();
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
