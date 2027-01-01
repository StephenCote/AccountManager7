package org.cote.accountmanager.olio.llm.workflow;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/// Step types by registry key (ChatWorkflowDesign §4.3). Explicit registration, no reflection: Objects7 registers its
/// built-ins with ChatWorkflowSteps.use(); another module registers its own from its own use() call, so the dependency
/// direction stays downward.
public final class WorkflowStepRegistry {
	private static final Map<String, IWorkflowStep> STEPS = new ConcurrentHashMap<>();
	/// Registration order, for a stable catalog.
	private static final List<String> ORDER = new java.util.concurrent.CopyOnWriteArrayList<>();

	private WorkflowStepRegistry() {}

	public static void register(IWorkflowStep step) {
		String type = step.descriptor().getType();
		if (STEPS.put(type, step) == null) {
			ORDER.add(type);
		}
	}

	/// Remove a step type (a test's own types after the test). Every turn configures every registered type, and the
	/// catalog lists them, so a leftover registration is visible to every later turn in the JVM. Returns true when the
	/// type was registered.
	public static boolean unregister(String type) {
		if (type == null) return false;
		ORDER.remove(type);
		return STEPS.remove(type) != null;
	}

	public static IWorkflowStep get(String type) {
		ChatWorkflowSteps.use();
		return type == null ? null : STEPS.get(type);
	}

	public static List<StepDescriptor> catalog() {
		ChatWorkflowSteps.use();
		List<StepDescriptor> out = new ArrayList<>();
		for (String t : ORDER) {
			IWorkflowStep s = STEPS.get(t);
			if (s != null) out.add(s.descriptor());
		}
		return out;
	}
}
