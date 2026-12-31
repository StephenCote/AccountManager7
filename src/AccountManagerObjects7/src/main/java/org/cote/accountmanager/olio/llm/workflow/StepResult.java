package org.cote.accountmanager.olio.llm.workflow;

import java.util.LinkedHashMap;
import java.util.Map;

/// What a step did. `detail` lands in the turn trace (instance.lastTrace) next to the step's timing and params.
public final class StepResult {
	public enum Status { DONE, SKIPPED, FAILED }

	private final Status status;
	private final String reason;
	private final Map<String, Object> detail = new LinkedHashMap<>();
	/// The step consumed the turn (a slash command): the rest of PRE, GENERATE and POST do not run.
	private boolean endTurn = false;

	private StepResult(Status status, String reason) {
		this.status = status;
		this.reason = reason;
	}

	public static StepResult done() { return new StepResult(Status.DONE, null); }
	public static StepResult skipped(String reason) { return new StepResult(Status.SKIPPED, reason); }
	public static StepResult failed(String reason) { return new StepResult(Status.FAILED, reason); }

	public StepResult detail(String k, Object v) { detail.put(k, v); return this; }
	public StepResult endTurn() { endTurn = true; return this; }

	public Status getStatus() { return status; }
	public String getReason() { return reason; }
	public Map<String, Object> getDetail() { return detail; }
	public boolean isEndTurn() { return endTurn; }
}
