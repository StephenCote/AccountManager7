package org.cote.accountmanager.olio.llm.workflow;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.cote.accountmanager.io.IOSystem;
import org.cote.accountmanager.olio.llm.MemoryMarkerStore;
import org.cote.accountmanager.olio.schema.OlioModelNames;
import org.cote.accountmanager.record.BaseRecord;
import org.cote.accountmanager.record.RecordFactory;
import org.cote.accountmanager.schema.FieldNames;

/// Per-step durable state of one conversation (olio.llm.workflowInstance.state), keyed by step key
/// (ChatWorkflowDesign §4.2.1 "Across turns" rule 3). Every write PATCHes identity + state AS THE USER, and the result
/// is checked.
///
/// Writes are read-modify-write (W2, §10.1 #38): a write re-reads the instance's current state as the user, applies
/// only its own change to it, and PATCHes that. Post steps run asynchronously (memory.extract, memory.episode) and can
/// finish after the NEXT turn has started and advanced its own marker; until W2 the late write PATCHed this turn's
/// stale copy of the whole map and rolled the newer marker back. Stated bound: the re-read and the PATCH are two
/// statements, so two writers interleaving between them (a second browser tab, or a second JVM) can still lose one
/// change; a lost pending-range removal only costs an idempotent replay, and a lost marker advance one re-extraction.
public final class InstanceState {
	private static final Logger logger = LogManager.getLogger(InstanceState.class);

	public static final String K_LAST_AT = "lastAt";
	public static final String K_PENDING = "pending";

	private final BaseRecord user;
	/// null = not persisted (DIRECT / DRY_RUN turns).
	private final BaseRecord instance;
	private final Map<String, Object> state;

	public InstanceState(BaseRecord user, BaseRecord instance, Map<String, Object> initial) {
		this.user = user;
		this.instance = instance;
		this.state = new LinkedHashMap<>(initial != null ? initial : new LinkedHashMap<>());
	}

	public static InstanceState transientState() {
		return new InstanceState(null, null, null);
	}

	/// The instance's objectId, or null for a transient state.
	public String getInstanceObjectId() {
		return instance != null ? instance.get(FieldNames.FIELD_OBJECT_ID) : null;
	}

	public synchronized Map<String, Object> snapshot() {
		return ChatWorkflowUtil.deepCopy(state);
	}

	@SuppressWarnings("unchecked")
	public synchronized Object get(String stepKey, String name) {
		Object s = state.get(stepKey);
		return (s instanceof Map) ? ((Map<String, Object>) s).get(name) : null;
	}

	public synchronized int getInt(String stepKey, String name) {
		Object v = get(stepKey, name);
		return (v instanceof Number) ? ((Number) v).intValue() : 0;
	}

	public synchronized boolean set(String stepKey, String name, Object value) {
		return mutate(m -> stepMap(m, stepKey).put(name, value));
	}

	public synchronized boolean clear() {
		return mutate(Map::clear);
	}

	@SuppressWarnings("unchecked")
	private static Map<String, Object> stepMap(Map<String, Object> m, String stepKey) {
		Object s = m.get(stepKey);
		Map<String, Object> sm;
		if (s instanceof Map) {
			sm = (Map<String, Object>) s;
		}
		else {
			sm = new LinkedHashMap<>();
			m.put(stepKey, sm);
		}
		return sm;
	}

	/// Message ranges [start, end) a post step took on but has not finished (R7): "start-end" strings.
	@SuppressWarnings("unchecked")
	public synchronized List<int[]> pending(String stepKey) {
		List<int[]> out = new ArrayList<>();
		Object v = get(stepKey, K_PENDING);
		if (v instanceof List) {
			for (Object o : (List<Object>) v) {
				int[] r = parseRange(o);
				if (r != null) out.add(r);
			}
		}
		return out;
	}

	public synchronized boolean addPending(String stepKey, int start, int end) {
		String r = start + "-" + end;
		return mutate(m -> {
			List<Object> l = pendingList(m, stepKey);
			if (!l.contains(r)) l.add(r);
		});
	}

	public synchronized boolean removePending(String stepKey, int start, int end) {
		String r = start + "-" + end;
		return mutate(m -> pendingList(m, stepKey).remove(r));
	}

	@SuppressWarnings("unchecked")
	private static List<Object> pendingList(Map<String, Object> m, String stepKey) {
		Map<String, Object> sm = stepMap(m, stepKey);
		Object v = sm.get(K_PENDING);
		List<Object> l;
		if (v instanceof List) {
			l = new ArrayList<>((List<Object>) v);
		}
		else {
			l = new ArrayList<>();
		}
		sm.put(K_PENDING, l);
		return l;
	}

	static int[] parseRange(Object o) {
		if (o == null) return null;
		String s = o.toString();
		int d = s.indexOf('-');
		if (d <= 0) return null;
		try {
			int a = Integer.parseInt(s.substring(0, d).trim());
			int b = Integer.parseInt(s.substring(d + 1).trim());
			return (a >= 0 && b > a) ? new int[] {a, b} : null;
		}
		catch (NumberFormatException e) {
			return null;
		}
	}

	/// Apply `op` to the state re-read as the user and PATCH that; the local copy takes the stored result only when the
	/// write succeeded, so a refused or failed write never leaves local state (a marker, a pending range) the store lacks.
	/// A transient instance (no user / record) mutates the local copy only.
	private boolean mutate(Consumer<Map<String, Object>> op) {
		if (instance == null || user == null) {
			op.accept(state);
			return true;
		}
		try {
			Map<String, Object> fresh = readFresh();
			if (fresh == null) {
				logger.error("Workflow instance " + instance.get(FieldNames.FIELD_OBJECT_ID) + " could not be re-read; state not written");
				return false;
			}
			op.accept(fresh);
			BaseRecord patch = RecordFactory.newInstance(OlioModelNames.MODEL_WORKFLOW_INSTANCE, new String[] {FieldNames.FIELD_ID, FieldNames.FIELD_OBJECT_ID, "state"});
			patch.set(FieldNames.FIELD_ID, instance.get(FieldNames.FIELD_ID));
			patch.set(FieldNames.FIELD_OBJECT_ID, instance.get(FieldNames.FIELD_OBJECT_ID));
			patch.set("state", ChatWorkflowUtil.toJson(fresh));
			if (IOSystem.getActiveContext().getAccessPoint().update(user, patch) == null) {
				logger.error("Workflow instance state update was refused for " + instance.get(FieldNames.FIELD_OBJECT_ID));
				return false;
			}
			/// Keep the local view in step with what was stored (other writers' keys included).
			state.clear();
			state.putAll(fresh);
			return true;
		}
		catch (Exception e) {
			logger.error("Workflow instance state update failed: " + e.getMessage());
			return false;
		}
	}

	private Map<String, Object> readFresh() {
		Long id = instance.get(FieldNames.FIELD_ID);
		BaseRecord cur = ChatWorkflowUtil.findInstanceById(user, id != null ? id : 0L);
		if (cur == null) return null;
		try {
			return ChatWorkflowUtil.parseObject(cur.get("state"));
		}
		catch (IllegalArgumentException e) {
			logger.warn("Workflow instance state is not JSON; rewriting from empty: " + e.getMessage());
			return new LinkedHashMap<>();
		}
	}

	/// The cadence marker and pending ranges of step `stepKey`, as a Chat MemoryMarkerStore.
	public MemoryMarkerStore markerStore(String stepKey) {
		String lockKey = (getInstanceObjectId() != null ? getInstanceObjectId() + ":" + stepKey : null);
		return new MemoryMarkerStore() {
			@Override public int get() { return getInt(stepKey, K_LAST_AT); }
			@Override public boolean set(int value) { return InstanceState.this.set(stepKey, K_LAST_AT, value); }
			@Override public List<int[]> pending() { return InstanceState.this.pending(stepKey); }
			@Override public boolean addPending(int start, int end) { return InstanceState.this.addPending(stepKey, start, end); }
			@Override public boolean removePending(int start, int end) { return InstanceState.this.removePending(stepKey, start, end); }
			@Override public String lockKey() { return lockKey; }
		};
	}
}
