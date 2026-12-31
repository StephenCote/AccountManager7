package org.cote.accountmanager.olio.llm.workflow;

import java.util.LinkedHashMap;
import java.util.Map;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.cote.accountmanager.io.IOSystem;
import org.cote.accountmanager.olio.llm.MemoryMarkerStore;
import org.cote.accountmanager.olio.schema.OlioModelNames;
import org.cote.accountmanager.record.BaseRecord;
import org.cote.accountmanager.record.RecordFactory;
import org.cote.accountmanager.schema.FieldNames;

/// Per-step durable state of one conversation (olio.llm.workflowInstance.state), keyed by step key
/// (ChatWorkflowDesign §4.2.1 "Across turns" rule 3). One InstanceState per turn is the single in-process writer for
/// that turn: every write merges into the map and PATCHes identity + state AS THE USER, and the result is checked.
///
/// Stated bound: two turns of the same conversation running at once (a second browser tab, or a second JVM) each hold
/// their own InstanceState read at turn start, so the later PATCH wins for keys both wrote. The only writer today is
/// the memory-extraction marker, which the old chatConfig.lastMemoryExtractionAt had the same race on (and shared
/// across every session of the config, which this no longer does).
public final class InstanceState {
	private static final Logger logger = LogManager.getLogger(InstanceState.class);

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

	@SuppressWarnings("unchecked")
	public synchronized boolean set(String stepKey, String name, Object value) {
		Object s = state.get(stepKey);
		Map<String, Object> m = (s instanceof Map) ? (Map<String, Object>) s : new LinkedHashMap<>();
		m.put(name, value);
		state.put(stepKey, m);
		return persist();
	}

	public synchronized boolean clear() {
		state.clear();
		return persist();
	}

	private boolean persist() {
		if (instance == null || user == null) {
			return true;
		}
		try {
			BaseRecord patch = RecordFactory.newInstance(OlioModelNames.MODEL_WORKFLOW_INSTANCE, new String[] {FieldNames.FIELD_ID, FieldNames.FIELD_OBJECT_ID, "state"});
			patch.set(FieldNames.FIELD_ID, instance.get(FieldNames.FIELD_ID));
			patch.set(FieldNames.FIELD_OBJECT_ID, instance.get(FieldNames.FIELD_OBJECT_ID));
			patch.set("state", ChatWorkflowUtil.toJson(state));
			if (IOSystem.getActiveContext().getAccessPoint().update(user, patch) == null) {
				logger.error("Workflow instance state update was refused for " + instance.get(FieldNames.FIELD_OBJECT_ID));
				return false;
			}
			return true;
		}
		catch (Exception e) {
			logger.error("Workflow instance state update failed: " + e.getMessage());
			return false;
		}
	}

	/// The memory-extraction cadence marker of step `stepKey`, as a Chat MemoryMarkerStore.
	public MemoryMarkerStore markerStore(String stepKey) {
		return new MemoryMarkerStore() {
			@Override public int get() { return getInt(stepKey, "lastAt"); }
			@Override public boolean set(int value) { return InstanceState.this.set(stepKey, "lastAt", value); }
		};
	}
}
