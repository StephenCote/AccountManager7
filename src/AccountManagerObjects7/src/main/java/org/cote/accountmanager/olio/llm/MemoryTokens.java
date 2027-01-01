package org.cote.accountmanager.olio.llm;

/// The values of the ${memory.*} template tokens for one prompt composition (ChatWorkflowDesign §10.1 #35).
///
/// Replaces the seven PromptUtil memory ThreadLocals (W2 item 12). Those were set by memory recall on the turn
/// thread and consumed by the first template call on the same thread, which pinned memory.recall and prompt.compose to
/// the turn thread and leaked values to the next request served by a pooled thread whenever nothing consumed them.
/// Now memory recall returns one immutable MemoryTokens (published on the `memory.tokens` slot), and the composer is
/// handed it explicitly — PromptUtil.getChatPromptTemplate(..., MemoryTokens) — so neither step is thread-affine.
///
/// Consumption semantics are kept on purpose (the golden wire fixtures depend on them): the categorized values
/// (relationship, facts, decisions, emotions, last session, count) reach only the SYSTEM composition — the ThreadLocals
/// were cleared by the first call, which was always the system one — while the context block reached every call,
/// because Chat re-set it before each. contextOnly() is what the assistant / user intro compositions receive.
public final class MemoryTokens {
	public static final MemoryTokens EMPTY = new MemoryTokens(null, null, null, null, null, null, 0);

	private final String context;
	private final String relationship;
	private final String facts;
	private final String decisions;
	private final String emotions;
	private final String lastSession;
	private final int count;

	public MemoryTokens(String context, String relationship, String facts, String decisions, String emotions, String lastSession, int count) {
		this.context = context;
		this.relationship = relationship;
		this.facts = facts;
		this.decisions = decisions;
		this.emotions = emotions;
		this.lastSession = lastSession;
		this.count = count;
	}

	public static MemoryTokens ofContext(String context) {
		return new MemoryTokens(context, null, null, null, null, null, 0);
	}

	public MemoryTokens withRelationship(String rel) {
		return new MemoryTokens(context, rel, facts, decisions, emotions, lastSession, count);
	}

	public MemoryTokens withContext(String ctx) {
		return new MemoryTokens(ctx, relationship, facts, decisions, emotions, lastSession, count);
	}

	/// Same context block, categorized values blank (what a non-system composition received before).
	public MemoryTokens contextOnly() {
		return ofContext(context);
	}

	public String getContext() { return context; }
	public String getRelationship() { return relationship; }
	public String getFacts() { return facts; }
	public String getDecisions() { return decisions; }
	public String getEmotions() { return emotions; }
	public String getLastSession() { return lastSession; }
	public int getCount() { return count; }
}
