package org.cote.accountmanager.olio.llm;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/// The memory settings a Chat runs with for one turn (Chat Workflow, 2026-12-31).
///
/// These used to be chatConfig fields (memoryBudget, extractMemories, memoryExtractionEvery, ...). They are now the
/// params of the {@code memory.recall} and {@code memory.extract} workflow steps: the engine copies each step's params
/// in here before the turn runs (WorkflowEngine), and a workflow without an enabled recall / extract step turns that
/// half off. A Chat used outside a workflow turn (side-task calls, Console, tests) starts from {@link #defaults()},
/// which are exactly the old chatConfig model defaults, so the library {@code standard} workflow and a bare Chat agree.
///
/// Param names are the old chatConfig field names on purpose: they are what step forms, library workflow resources and
/// prompt-template conditions ({@code memoryBudget}) already say.
///
/// One instance belongs to one Chat; nothing here is static or thread-local.
public class ChatMemoryParams {

	/// Recommended Layer 3 cosine-similarity cutoff (2026-12-31). 0 (or unset) means this value: a column added by the
	/// boot DDL patch read 0 on pre-existing rows, and the rule moved with the field into the recall step's params.
	public static final double DEFAULT_RECALL_MIN_SIMILARITY = 0.45;

	public static final String P_BUDGET = "memoryBudget";
	public static final String P_HALF_LIFE = "memoryRecencyHalfLifeMinutes";
	public static final String P_MMR_LAMBDA = "memoryMmrLambda";
	public static final String P_ESSENTIAL = "memoryEssentialImportance";
	public static final String P_DEDUP = "memoryDedupSimilarity";
	public static final String P_MIN_SIMILARITY = "memoryRecallMinSimilarity";
	public static final String P_INJECTION_STYLE = "memoryInjectionStyle";
	public static final String P_RECALL_IN_SYSTEM = "memoryRecallInSystemPrompt";

	public static final String P_EVERY = "memoryExtractionEvery";
	public static final String P_SKIP_ECHO = "memorySkipEchoThreshold";
	public static final String P_PROMPT = "memoryExtractionPrompt";
	public static final String P_MAX_PER_SEGMENT = "memoryExtractionMaxPerSegment";
	public static final String P_TYPES = "memoryExtractionTypes";
	public static final String P_MAX_CONVERSATION = "maxConversationMemories";

	private static final Map<String, Object> RECALL_DEFAULTS;
	private static final Map<String, Object> EXTRACT_DEFAULTS;
	static {
		Map<String, Object> r = new LinkedHashMap<>();
		r.put(P_BUDGET, 800);
		r.put(P_HALF_LIFE, 30.0);
		r.put(P_MMR_LAMBDA, 0.5);
		r.put(P_ESSENTIAL, 8);
		r.put(P_DEDUP, 0.8);
		r.put(P_MIN_SIMILARITY, DEFAULT_RECALL_MIN_SIMILARITY);
		r.put(P_INJECTION_STYLE, "systemSection");
		r.put(P_RECALL_IN_SYSTEM, false);
		RECALL_DEFAULTS = Collections.unmodifiableMap(r);
		Map<String, Object> e = new LinkedHashMap<>();
		e.put(P_EVERY, 5);
		e.put(P_SKIP_ECHO, 0.7);
		e.put(P_PROMPT, ChatUtil.MEMORY_EXTRACTION_MULTI_ASPECT);
		e.put(P_MAX_PER_SEGMENT, 1);
		e.put(P_TYPES, "FACT,RELATIONSHIP,DISCOVERY,DECISION,INSIGHT");
		e.put(P_MAX_CONVERSATION, 100);
		EXTRACT_DEFAULTS = Collections.unmodifiableMap(e);
	}

	public static Map<String, Object> recallDefaults() { return RECALL_DEFAULTS; }
	public static Map<String, Object> extractDefaults() { return EXTRACT_DEFAULTS; }

	private final Map<String, Object> values = new LinkedHashMap<>();
	private boolean recallEnabled = true;
	private boolean extractEnabled = true;

	public ChatMemoryParams() {
		values.putAll(RECALL_DEFAULTS);
		values.putAll(EXTRACT_DEFAULTS);
	}

	public static ChatMemoryParams defaults() {
		return new ChatMemoryParams();
	}

	/// Recall runs only when enabled AND the budget is positive (a 0 budget always meant "off").
	public boolean isRecallEnabled() { return recallEnabled && getBudget() > 0; }
	public void setRecallEnabled(boolean recallEnabled) { this.recallEnabled = recallEnabled; }
	/// Replaces chatConfig.extractMemories.
	public boolean isExtractEnabled() { return extractEnabled; }
	public void setExtractEnabled(boolean extractEnabled) { this.extractEnabled = extractEnabled; }

	/// Unknown names are kept (a step may carry params this class does not read); known names are coerced to the
	/// default's type so a JSON integer for a double param (or "5" from a form) still reads correctly.
	public ChatMemoryParams set(String name, Object value) {
		if (name == null) return this;
		Object def = RECALL_DEFAULTS.containsKey(name) ? RECALL_DEFAULTS.get(name) : EXTRACT_DEFAULTS.get(name);
		values.put(name, coerce(value, def));
		return this;
	}

	public ChatMemoryParams setAll(Map<String, Object> params) {
		if (params != null) {
			for (Map.Entry<String, Object> e : params.entrySet()) set(e.getKey(), e.getValue());
		}
		return this;
	}

	public Object get(String name) { return values.get(name); }

	public Map<String, Object> asMap() {
		Map<String, Object> m = new LinkedHashMap<>(values);
		m.put("recallEnabled", recallEnabled);
		m.put("extractEnabled", extractEnabled);
		return m;
	}

	public int getInt(String name) {
		Object v = values.get(name);
		return (v instanceof Number) ? ((Number) v).intValue() : 0;
	}

	public double getDouble(String name) {
		Object v = values.get(name);
		return (v instanceof Number) ? ((Number) v).doubleValue() : 0.0;
	}

	public String getString(String name) {
		Object v = values.get(name);
		return v != null ? v.toString() : null;
	}

	public boolean getBoolean(String name) {
		Object v = values.get(name);
		return (v instanceof Boolean) ? (Boolean) v : false;
	}

	public int getBudget() { return getInt(P_BUDGET); }
	public int getExtractionEvery() { return getInt(P_EVERY); }

	/// The Layer 3 cutoff: 0 (or unset / negative) = DEFAULT_RECALL_MIN_SIMILARITY, otherwise capped at 1.0.
	public double getRecallMinSimilarity() {
		double v = getDouble(P_MIN_SIMILARITY);
		return (v > 0.0 ? Math.min(v, 1.0) : DEFAULT_RECALL_MIN_SIMILARITY);
	}

	static Object coerce(Object value, Object def) {
		if (value == null || def == null) return value;
		try {
			if (def instanceof Integer) {
				if (value instanceof Number) return ((Number) value).intValue();
				String s = value.toString().trim();
				return s.isEmpty() ? def : (int) Double.parseDouble(s);
			}
			if (def instanceof Double) {
				if (value instanceof Number) return ((Number) value).doubleValue();
				String s = value.toString().trim();
				return s.isEmpty() ? def : Double.parseDouble(s);
			}
			if (def instanceof Boolean) {
				if (value instanceof Boolean) return value;
				return Boolean.parseBoolean(value.toString().trim());
			}
			if (def instanceof String) {
				return value.toString();
			}
		}
		catch (NumberFormatException e) {
			return def;
		}
		return value;
	}
}
