package org.cote.accountmanager.olio.llm.workflow;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.cote.accountmanager.olio.llm.Chat;
import org.cote.accountmanager.olio.llm.ChatRequest;
import org.cote.accountmanager.olio.llm.OpenAIRequest;
import org.cote.accountmanager.olio.llm.OpenAIResponse;
import org.cote.accountmanager.olio.llm.policy.ResponsePolicyEvaluator.PolicyEvaluationResult;
import org.cote.accountmanager.record.BaseRecord;

/// Everything one turn carries (ChatWorkflowDesign §3): the user, the Chat, the session request, the user's message,
/// the named slots steps exchange, and the trace. It travels on the call: no ThreadLocal, nothing pushed into a
/// process-global (architecture.md). PBAC needs no thread context because every AccessPoint call takes `user`.
///
/// A parallel step runs against a {@link #stepView step view}: the same turn state, but once the engine revokes the
/// view (the step timed out and was settled as failed) its writes — slots, accumulators, the response — are dropped,
/// so a step that ignores the interrupt cannot write turn state through this context after the engine has moved on.
/// Limits: the check is not atomic with the write (a write already past the check when the view is revoked lands), and
/// the view does not wrap the shared Chat or OpenAIRequest — a step that mutates those through getChat() /
/// getRequest() is not stopped. Parallel steps must not mutate them (today only rag.citations runs in parallel).
public final class TurnContext {
	private static final Logger logger = LogManager.getLogger(TurnContext.class);

	public enum Mode {
		/// REST turn (ChatTurnRunner BUFFER): POST runs on the request thread after generation.
		BUFFER,
		/// WebSocket turn (ChatTurnRunner STREAM): POST runs when the listener sees the stream complete.
		STREAM,
		/// Chat.continueChat called directly (Console, ChatOperation, tests): the shipped standard definition, the
		/// Chat's own memory params, no workflow instance.
		DIRECT,
		/// POST /chat/workflow/{oid}/dryrun: PRE only, nothing persisted, no LLM generation.
		DRY_RUN
	}

	/// STREAM-only hooks the WebSocket listener supplies for the POST phase.
	public interface PostTransport {
		void onPolicyViolation(OpenAIRequest req, OpenAIResponse resp, PolicyEvaluationResult result);
		/// The stream path's title: synchronous fallback, then an async LLM title under the pressure / slot gates.
		void runTitle(Chat chat, OpenAIRequest req);
	}

	/// The mutable turn state, shared by the turn's context and every step view of it.
	private static final class State {
		volatile PostTransport transport;
		/// The session chatRequest as admitted (REST / WebSocket / dry run); null in a DIRECT turn.
		volatile ChatRequest chatRequest;
		volatile BaseRecord workflow;
		volatile BaseRecord instance;
		volatile InstanceState instanceState;
		volatile int turn = 1;
		volatile boolean endTurn = false;
		volatile OpenAIResponse response;
		/// End-of-turn write result (WorkflowEngine.finish); null until the turn finished.
		volatile Boolean tracePersisted;
		final Map<String, Object> slots = new ConcurrentHashMap<>();
		/// Accumulator slots: values keyed by the writing step's ordinal, read back in ordinal order whatever order the
		/// writers completed in (§4.2.1 rule 2).
		final Map<String, TreeMap<Integer, List<Object>>> accumulators = new ConcurrentHashMap<>();
		final List<Map<String, Object>> trace = Collections.synchronizedList(new ArrayList<>());
	}

	private final BaseRecord user;
	private final Chat chat;
	private final OpenAIRequest request;
	private final String message;
	private final Mode mode;
	private final String chatRequestObjectId;
	private final State s;
	/// Step views only: the step's key (for the drop log) and the engine's revocation flag. Both null on the turn's own
	/// context, which is never revoked.
	private final String viewOf;
	private final AtomicBoolean revoked;

	public TurnContext(BaseRecord user, Chat chat, OpenAIRequest request, String message, Mode mode, String chatRequestObjectId) {
		this.user = user;
		this.chat = chat;
		this.request = request;
		this.message = message;
		this.mode = mode;
		this.chatRequestObjectId = chatRequestObjectId;
		this.s = new State();
		this.viewOf = null;
		this.revoked = null;
	}

	private TurnContext(TurnContext root, String stepKey, AtomicBoolean revoked) {
		this.user = root.user;
		this.chat = root.chat;
		this.request = root.request;
		this.message = root.message;
		this.mode = root.mode;
		this.chatRequestObjectId = root.chatRequestObjectId;
		this.s = root.s;
		this.viewOf = stepKey;
		this.revoked = revoked;
	}

	/// A view of this turn for one parallel step; writes through it are dropped once `revoked` is set.
	TurnContext stepView(String stepKey, AtomicBoolean revoked) {
		return new TurnContext(this, stepKey, revoked);
	}

	/// True (and logged) when this is a revoked step view, i.e. the write must be dropped.
	private boolean dropped(String what) {
		if (revoked != null && revoked.get()) {
			logger.warn("Dropped a write to " + what + " from step '" + viewOf + "' after it timed out");
			return true;
		}
		return false;
	}

	public BaseRecord getUser() { return user; }
	public Chat getChat() { return chat; }
	public OpenAIRequest getRequest() { return request; }
	/// The user's message as sent (no citations, no history prefix).
	public String getMessage() { return message; }
	public Mode getMode() { return mode; }
	public String getChatRequestObjectId() { return chatRequestObjectId; }
	public BaseRecord getChatConfig() { return chat != null ? chat.getChatConfig() : null; }
	/// task.defer.remote: the generation is handed to the system task worker (Chat.checkRemote), blocking.
	public boolean isDeferred() { return chat != null && chat.isDeferRemote(); }
	public PostTransport getTransport() { return s.transport; }
	public void setTransport(PostTransport transport) { s.transport = transport; }
	public ChatRequest getChatRequest() { return s.chatRequest; }
	public void setChatRequest(ChatRequest chatRequest) {
		if (dropped("chatRequest")) return;
		s.chatRequest = chatRequest;
	}
	public BaseRecord getWorkflow() { return s.workflow; }
	void setWorkflow(BaseRecord workflow) { s.workflow = workflow; }
	public BaseRecord getInstance() { return s.instance; }
	void setInstance(BaseRecord instance) { s.instance = instance; }
	public InstanceState getInstanceState() { return s.instanceState; }
	void setInstanceState(InstanceState st) { s.instanceState = st; }
	public int getTurn() { return s.turn; }
	void setTurn(int turn) { s.turn = turn; }
	public boolean isEndTurn() { return s.endTurn; }
	void setEndTurn(boolean endTurn) { s.endTurn = endTurn; }
	public OpenAIResponse getResponse() { return s.response; }
	public void setResponse(OpenAIResponse response) {
		if (dropped("the response")) return;
		s.response = response;
	}
	public boolean isDryRun() { return mode == Mode.DRY_RUN; }
	/// Whether the end-of-turn write (turnCount + lastTrace) landed; null before the turn finished or with no instance.
	public Boolean getTracePersisted() { return s.tracePersisted; }
	void setTracePersisted(boolean persisted) { s.tracePersisted = persisted; }

	public void put(String slot, Object value) {
		if (slot == null || dropped("slot " + slot)) return;
		if (value == null) s.slots.remove(slot); else s.slots.put(slot, value);
	}

	public Object get(String slot) { return s.slots.get(slot); }

	public String getText(String slot) {
		Object v = s.slots.get(slot);
		return v != null ? v.toString() : null;
	}

	public void accumulate(String slot, int ordinal, List<?> values) {
		if (slot == null || values == null || dropped("accumulator " + slot)) return;
		TreeMap<Integer, List<Object>> m = s.accumulators.computeIfAbsent(slot, k -> new TreeMap<>());
		synchronized (m) {
			m.computeIfAbsent(ordinal, k -> new ArrayList<>()).addAll(values);
		}
	}

	/// An accumulator slot's values in writer-ordinal order.
	public List<Object> getAccumulated(String slot) {
		TreeMap<Integer, List<Object>> m = s.accumulators.get(slot);
		List<Object> out = new ArrayList<>();
		if (m == null) return out;
		synchronized (m) {
			for (List<Object> l : m.values()) out.addAll(l);
		}
		return out;
	}

	public Map<String, Object> slotSnapshot() {
		Map<String, Object> out = new LinkedHashMap<>(new TreeMap<>(s.slots));
		for (String k : new TreeMap<>(s.accumulators).keySet()) out.put(k, getAccumulated(k));
		return out;
	}

	void addTrace(Map<String, Object> entry) { s.trace.add(entry); }

	/// Turn the latest trace entry for `key` into a failure. False when the step has no entry yet.
	boolean markTraceFailed(String key, String reason) {
		synchronized (s.trace) {
			for (int i = s.trace.size() - 1; i >= 0; i--) {
				Map<String, Object> e = s.trace.get(i);
				if (key.equals(e.get("key"))) {
					e.put("status", "failed");
					e.put("reason", reason);
					return true;
				}
			}
		}
		return false;
	}

	public List<Map<String, Object>> getTrace() {
		synchronized (s.trace) {
			return new ArrayList<>(s.trace);
		}
	}
}
