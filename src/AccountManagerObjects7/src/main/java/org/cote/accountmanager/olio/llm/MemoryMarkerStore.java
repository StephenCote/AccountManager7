package org.cote.accountmanager.olio.llm;

/// Holder of the memory-extraction cadence marker (the message index the last extraction covered).
///
/// Until the Chat Workflow change this was chatConfig.lastMemoryExtractionAt, which every session sharing the config
/// shared (ChatWorkflowDesign §2.1 "state problems"). A workflow turn binds the marker to the session's
/// olio.llm.workflowInstance state (per conversation, persisted as the user); a Chat used outside a workflow turn
/// keeps it for its own lifetime only.
public interface MemoryMarkerStore {

	int get();

	/// @return true when the value was stored (persisted, for a durable store). A false return is reported by the
	/// caller (the retry rollback says the window will not be retried); it is never thrown.
	boolean set(int value);

	/// In-memory, for a Chat that is not running a workflow turn.
	final class InMemory implements MemoryMarkerStore {
		private volatile int value = 0;
		@Override public int get() { return value; }
		@Override public boolean set(int value) { this.value = value; return true; }
	}
}
