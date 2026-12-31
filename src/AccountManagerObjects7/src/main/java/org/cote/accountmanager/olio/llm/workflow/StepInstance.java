package org.cote.accountmanager.olio.llm.workflow;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.cote.accountmanager.record.BaseRecord;

/// A workflow step resolved for one turn: the embedded olio.llm.workflowStep (overlaid by its shared workflowStepDef,
/// if any), the effective params (schema defaults + stored values, coerced), and the step's own chatConfig /
/// promptTemplate read AS THE INVOKING USER.
public final class StepInstance {
	public static final String ON_ERROR_CONTINUE = "continue";
	public static final String ON_ERROR_SKIP = "skip";
	public static final String ON_ERROR_FAIL = "fail";

	String key;
	String label;
	String stepType;
	String phase;
	boolean enabled = true;
	String condition;
	final Map<String, Object> params = new LinkedHashMap<>();
	String chatConfigRef;
	String promptTemplateRef;
	String stepRef;
	String onError;
	int timeoutSeconds;
	int ordinal;
	BaseRecord chatConfig;
	BaseRecord promptTemplate;
	IWorkflowStep impl;
	final List<String> errors = new ArrayList<>();

	public String getKey() { return key; }
	public String getLabel() { return label; }
	public String getStepType() { return stepType; }
	public String getPhase() { return phase; }
	public boolean isEnabled() { return enabled; }
	public String getCondition() { return condition; }
	public Map<String, Object> getParams() { return params; }
	public String getChatConfigRef() { return chatConfigRef; }
	public String getPromptTemplateRef() { return promptTemplateRef; }
	public String getStepRef() { return stepRef; }
	public int getTimeoutSeconds() { return timeoutSeconds; }
	public int getOrdinal() { return ordinal; }
	/// The step's own chatConfig (chatConfigRef), read as the user; null = the session's.
	public BaseRecord getChatConfig() { return chatConfig; }
	/// The step's own promptTemplate (promptTemplateRef), read as the user; null = none.
	public BaseRecord getPromptTemplate() { return promptTemplate; }
	public List<String> getErrors() { return errors; }

	public String getOnError() {
		if (onError != null && !onError.isEmpty()) return onError;
		return WorkflowEngine.PHASE_GENERATE.equals(phase) ? ON_ERROR_FAIL : ON_ERROR_CONTINUE;
	}

	public Object param(String name) { return params.get(name); }

	public int intParam(String name) {
		Object v = params.get(name);
		return (v instanceof Number) ? ((Number) v).intValue() : 0;
	}

	public boolean boolParam(String name) {
		Object v = params.get(name);
		return (v instanceof Boolean) ? (Boolean) v : false;
	}

	public String stringParam(String name) {
		Object v = params.get(name);
		return v != null ? v.toString() : null;
	}
}
