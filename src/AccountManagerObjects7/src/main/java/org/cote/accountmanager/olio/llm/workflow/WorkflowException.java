package org.cote.accountmanager.olio.llm.workflow;

/// A workflow could not be resolved, validated or run. `status` is the HTTP-like class the transport reports
/// (403 a referenced record is not readable, 404 not found, 409 invalid workflow / library not initialized, 500 a step
/// with onError=fail failed).
public class WorkflowException extends RuntimeException {
	private static final long serialVersionUID = 1L;
	private final int status;

	public WorkflowException(int status, String message) {
		super(message);
		this.status = status;
	}

	public WorkflowException(int status, String message, Throwable cause) {
		super(message, cause);
		this.status = status;
	}

	public int getStatus() { return status; }
}
