package org.cote.accountmanager.olio.llm.workflow;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/// What a step type is: its registry key, the phases it may run in, its params and the slots it reads and writes
/// (ChatWorkflowDesign §4.3). Served as the step catalog.
public final class StepDescriptor {
	private final String type;
	private final String label;
	private final String category;
	private final String description;
	private final String defaultPhase;
	private final Set<String> phases = new LinkedHashSet<>();
	private final List<ParamDef> params = new ArrayList<>();
	private final List<String> reads = new ArrayList<>();
	private final List<String> writes = new ArrayList<>();
	/// Runs on the turn's own thread, in dispatch order, never on the engine executor. True for every step that touches
	/// the Chat's per-turn state or the PromptUtil memory-token thread-locals (ChatWorkflowDesign §7 W1: adapters that
	/// still depend on those thread-locals are thread-affine until they are replaced by slots).
	private boolean threadAffine = true;
	/// At most one enabled step of this type per workflow (llm.generate, prompt.compose, the memory steps).
	private boolean singleton = false;
	/// The step may name its own chatConfig (chatConfigRef).
	private boolean ownConfig = false;
	/// The step may name its own promptTemplate (promptTemplateRef).
	private boolean ownTemplate = false;

	public StepDescriptor(String type, String label, String category, String defaultPhase, String description) {
		this.type = type;
		this.label = label;
		this.category = category;
		this.defaultPhase = defaultPhase;
		this.description = description;
		this.phases.add(defaultPhase);
	}

	public StepDescriptor phases(String... p) { phases.clear(); phases.addAll(Arrays.asList(p)); return this; }
	public StepDescriptor param(ParamDef p) { params.add(p); return this; }
	public StepDescriptor reads(String... s) { reads.addAll(Arrays.asList(s)); return this; }
	public StepDescriptor writes(String... s) { writes.addAll(Arrays.asList(s)); return this; }
	public StepDescriptor parallel() { threadAffine = false; return this; }
	public StepDescriptor singleton() { singleton = true; return this; }
	public StepDescriptor ownConfig() { ownConfig = true; return this; }
	public StepDescriptor ownTemplate() { ownTemplate = true; return this; }

	public String getType() { return type; }
	public String getLabel() { return label; }
	public String getCategory() { return category; }
	public String getDescription() { return description; }
	public String getDefaultPhase() { return defaultPhase; }
	public Set<String> getPhases() { return phases; }
	public List<ParamDef> getParams() { return params; }
	public List<String> getReads() { return reads; }
	public List<String> getWrites() { return writes; }
	public boolean isThreadAffine() { return threadAffine; }
	public boolean isSingleton() { return singleton; }
	public boolean isOwnConfig() { return ownConfig; }
	public boolean isOwnTemplate() { return ownTemplate; }

	public ParamDef getParam(String name) {
		for (ParamDef p : params) if (p.getName().equals(name)) return p;
		return null;
	}

	public Map<String, Object> defaultParams() {
		Map<String, Object> m = new LinkedHashMap<>();
		for (ParamDef p : params) m.put(p.getName(), p.getDefaultValue());
		return m;
	}

	public Map<String, Object> toMap() {
		Map<String, Object> m = new LinkedHashMap<>();
		m.put("type", type);
		m.put("label", label);
		m.put("category", category);
		m.put("description", description);
		m.put("defaultPhase", defaultPhase);
		m.put("phases", new ArrayList<>(phases));
		List<Map<String, Object>> ps = new ArrayList<>();
		for (ParamDef p : params) ps.add(p.toMap());
		m.put("params", ps);
		m.put("reads", reads);
		m.put("writes", writes);
		m.put("parallel", !threadAffine);
		m.put("singleton", singleton);
		m.put("ownConfig", ownConfig);
		m.put("ownTemplate", ownTemplate);
		return m;
	}
}
