package org.cote.accountmanager.olio.llm.workflow;

/// A chat workflow step type (ChatWorkflowDesign §4.3). Registered explicitly (WorkflowStepRegistry), no reflection.
public interface IWorkflowStep {
	StepDescriptor descriptor();

	/// Called for EVERY step of the workflow (enabled or not) before the PRE phase, on the turn's thread, so a step can
	/// hand its params to the Chat (the memory steps set ChatMemoryParams; an absent or disabled step turns its feature
	/// off). `active` is false when the step is disabled or its condition is false for this turn.
	default void configure(TurnContext ctx, StepInstance step, boolean active) {
	}

	StepResult execute(TurnContext ctx, StepInstance step) throws Exception;
}
