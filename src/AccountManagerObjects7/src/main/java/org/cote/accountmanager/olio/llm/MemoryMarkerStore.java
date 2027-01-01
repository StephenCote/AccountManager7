package org.cote.accountmanager.olio.llm;

import java.util.ArrayList;
import java.util.List;

/// Holder of a post step's cadence marker (the message index the last run covered) and of the message ranges it took
/// on but has not finished (R7, ChatWorkflowDesign §10.1 #38).
///
/// Until the Chat Workflow change the marker was chatConfig.lastMemoryExtractionAt, which every session sharing the
/// config shared (§2.1 "state problems"). A workflow turn binds it to the session's olio.llm.workflowInstance state
/// (per conversation and step, persisted as the user); a Chat used outside a workflow turn keeps it for its own
/// lifetime only.
public interface MemoryMarkerStore {

	int get();

	/// @return true when the value was stored (persisted, for a durable store). A false return is reported by the
	/// caller (the retry rollback says the window will not be retried); it is never thrown.
	boolean set(int value);

	/// Ranges [start, end) recorded by addPending and not yet removed: work the step owes. A durable store survives a
	/// restart, so the next turn replays them; replays must be idempotent per range.
	default List<int[]> pending() { return new ArrayList<>(); }

	default boolean addPending(int start, int end) { return true; }

	default boolean removePending(int start, int end) { return true; }

	/// Key for in-flight locks and retry counters: the workflow instance + step key, or null outside a workflow turn.
	default String lockKey() { return null; }

	/// In-memory, for a Chat that is not running a workflow turn.
	final class InMemory implements MemoryMarkerStore {
		private volatile int value = 0;
		private final List<int[]> ranges = new ArrayList<>();
		@Override public int get() { return value; }
		@Override public boolean set(int value) { this.value = value; return true; }
		@Override public synchronized List<int[]> pending() { return new ArrayList<>(ranges); }
		@Override public synchronized boolean addPending(int start, int end) {
			for (int[] r : ranges) if (r[0] == start && r[1] == end) return true;
			ranges.add(new int[] {start, end});
			return true;
		}
		@Override public synchronized boolean removePending(int start, int end) {
			ranges.removeIf(r -> r[0] == start && r[1] == end);
			return true;
		}
	}
}
