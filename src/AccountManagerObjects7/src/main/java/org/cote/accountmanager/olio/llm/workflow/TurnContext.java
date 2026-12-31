package org.cote.accountmanager.olio.llm.workflow;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;

import org.cote.accountmanager.olio.llm.Chat;
import org.cote.accountmanager.olio.llm.ChatRequest;
import org.cote.accountmanager.olio.llm.OpenAIRequest;
import org.cote.accountmanager.olio.llm.OpenAIResponse;
import org.cote.accountmanager.olio.llm.policy.ResponsePolicyEvaluator.PolicyEvaluationResult;
import org.cote.accountmanager.record.BaseRecord;

/// Everything one turn carries (ChatWorkflowDesign §3): the user, the Chat, the session request, the user's message,
/// the named slots steps exchange, and the trace. It travels on the call: no ThreadLocal, nothing pushed into a
/// process-global (architecture.md). PBAC needs no thread context because every AccessPoint call takes `user`.
public final class TurnContext {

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

	private final BaseRecord user;
	private final Chat chat;
	private final OpenAIRequest request;
	private final String message;
	private final Mode mode;
	private final String chatRequestObjectId;
	private PostTransport transport;
	/// The session chatRequest as admitted (REST / WebSocket / dry run); null in a DIRECT turn.
	private ChatRequest chatRequest;
	private BaseRecord workflow;
	private BaseRecord instance;
	private InstanceState instanceState;
	private int turn = 1;
	private volatile boolean endTurn = false;
	private volatile OpenAIResponse response;

	private final Map<String, Object> slots = new ConcurrentHashMap<>();
	/// Accumulator slots: values keyed by the writing step's ordinal, read back in ordinal order whatever order the
	/// writers completed in (§4.2.1 rule 2).
	private final Map<String, TreeMap<Integer, List<Object>>> accumulators = new ConcurrentHashMap<>();
	private final List<Map<String, Object>> trace = Collections.synchronizedList(new ArrayList<>());

	public TurnContext(BaseRecord user, Chat chat, OpenAIRequest request, String message, Mode mode, String chatRequestObjectId) {
		this.user = user;
		this.chat = chat;
		this.request = request;
		this.message = message;
		this.mode = mode;
		this.chatRequestObjectId = chatRequestObjectId;
	}

	public BaseRecord getUser() { return user; }
	public Chat getChat() { return chat; }
	public OpenAIRequest getRequest() { return request; }
	/// The user's message as sent (no citations, no history prefix).
	public String getMessage() { return message; }
	public Mode getMode() { return mode; }
	public String getChatRequestObjectId() { return chatRequestObjectId; }
	public BaseRecord getChatConfig() { return chat != null ? chat.getChatConfig() : null; }
	public PostTransport getTransport() { return transport; }
	public void setTransport(PostTransport transport) { this.transport = transport; }
	public ChatRequest getChatRequest() { return chatRequest; }
	public void setChatRequest(ChatRequest chatRequest) { this.chatRequest = chatRequest; }
	public BaseRecord getWorkflow() { return workflow; }
	void setWorkflow(BaseRecord workflow) { this.workflow = workflow; }
	public BaseRecord getInstance() { return instance; }
	void setInstance(BaseRecord instance) { this.instance = instance; }
	public InstanceState getInstanceState() { return instanceState; }
	void setInstanceState(InstanceState s) { this.instanceState = s; }
	public int getTurn() { return turn; }
	void setTurn(int turn) { this.turn = turn; }
	public boolean isEndTurn() { return endTurn; }
	void setEndTurn(boolean endTurn) { this.endTurn = endTurn; }
	public OpenAIResponse getResponse() { return response; }
	public void setResponse(OpenAIResponse response) { this.response = response; }
	public boolean isDryRun() { return mode == Mode.DRY_RUN; }

	public void put(String slot, Object value) {
		if (slot == null) return;
		if (value == null) slots.remove(slot); else slots.put(slot, value);
	}

	public Object get(String slot) { return slots.get(slot); }

	public String getText(String slot) {
		Object v = slots.get(slot);
		return v != null ? v.toString() : null;
	}

	public void accumulate(String slot, int ordinal, List<?> values) {
		if (slot == null || values == null) return;
		TreeMap<Integer, List<Object>> m = accumulators.computeIfAbsent(slot, k -> new TreeMap<>());
		synchronized (m) {
			m.computeIfAbsent(ordinal, k -> new ArrayList<>()).addAll(values);
		}
	}

	/// An accumulator slot's values in writer-ordinal order.
	public List<Object> getAccumulated(String slot) {
		TreeMap<Integer, List<Object>> m = accumulators.get(slot);
		List<Object> out = new ArrayList<>();
		if (m == null) return out;
		synchronized (m) {
			for (List<Object> l : m.values()) out.addAll(l);
		}
		return out;
	}

	public Map<String, Object> slotSnapshot() {
		Map<String, Object> out = new LinkedHashMap<>(new TreeMap<>(slots));
		for (String k : new TreeMap<>(accumulators).keySet()) out.put(k, getAccumulated(k));
		return out;
	}

	void addTrace(Map<String, Object> entry) { trace.add(entry); }
	public List<Map<String, Object>> getTrace() {
		synchronized (trace) {
			return new ArrayList<>(trace);
		}
	}
}
