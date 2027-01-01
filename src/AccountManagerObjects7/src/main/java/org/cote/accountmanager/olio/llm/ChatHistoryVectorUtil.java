package org.cote.accountmanager.olio.llm;


import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.cote.accountmanager.io.IOSystem;
import org.cote.accountmanager.io.Query;
import org.cote.accountmanager.io.QueryResult;
import org.cote.accountmanager.io.QueryUtil;
import org.cote.accountmanager.olio.schema.OlioModelNames;
import org.cote.accountmanager.record.BaseRecord;
import org.cote.accountmanager.schema.FieldNames;
import org.cote.accountmanager.schema.type.ComparatorEnumType;
import org.cote.accountmanager.schema.type.OrderEnumType;

/// Incremental chat-history vectorization (ChatWorkflowDesign R3, W2 item 9). Every olio.llm.vectorChatHistory chunk
/// carries the message range it was embedded from (messageStart inclusive, messageEnd exclusive). A turn embeds only
/// [highest messageEnd, message count). A store holding any chunk without a range (messageEnd <= 0: written before R3,
/// when every turn deleted and re-embedded the whole history) or whose highest messageEnd exceeds the current message
/// count (history was trimmed or rewritten) is rebuilt once from the start, after which it is incremental again.
public final class ChatHistoryVectorUtil {
	private static final Logger logger = LogManager.getLogger(ChatHistoryVectorUtil.class);

	public static final String FIELD_MESSAGE_START = "messageStart";
	public static final String FIELD_MESSAGE_END = "messageEnd";

	/// Striped locks keyed by the vector reference id, so a buffered turn and a concurrent save cannot both embed the same
	/// range (a fixed array: nothing to evict per session).
	private static final Object[] LOCKS = new Object[64];
	static {
		for (int i = 0; i < LOCKS.length; i++) LOCKS[i] = new Object();
	}

	/// indexedThrough could not read the store: embed nothing this turn (never rebuild on a read error).
	public static final int UNKNOWN = Integer.MIN_VALUE;

	private ChatHistoryVectorUtil() {
	}

	/// What a turn must do. `rebuild` = delete the store first; `from`/`to` = the message range to embed (empty when
	/// from >= to).
	public static final class Plan {
		public final boolean rebuild;
		public final int from;
		public final int to;

		Plan(boolean rebuild, int from, int to) {
			this.rebuild = rebuild;
			this.from = from;
			this.to = to;
		}

		public boolean isEmpty() {
			return from >= to;
		}

		@Override
		public String toString() {
			return (rebuild ? "rebuild " : "") + from + "-" + to;
		}
	}

	/// Pure planning step. `indexedThrough` is the highest stored messageEnd (0 = empty store), or -1 when the store holds
	/// unranged (legacy) chunks. `offset` is the first conversational message (after the preamble).
	public static Plan plan(int indexedThrough, int offset, int messageCount) {
		if (indexedThrough == UNKNOWN) return new Plan(false, messageCount, messageCount);
		int start = Math.max(0, offset);
		if (indexedThrough < 0 || indexedThrough > messageCount) {
			return new Plan(true, start, messageCount);
		}
		return new Plan(false, Math.max(start, indexedThrough), messageCount);
	}

	/// -1 when the store holds any unranged chunk; otherwise the highest messageEnd (0 for an empty store); UNKNOWN when
	/// the store could not be read.
	public static int indexedThrough(BaseRecord req) {
		if (req == null) return 0;
		try {
			Query legacy = baseQuery(req);
			legacy.field(FIELD_MESSAGE_END, ComparatorEnumType.LESS_THAN_OR_EQUALS, 0);
			if (IOSystem.getActiveContext().getSearch().count(legacy) > 0) {
				return -1;
			}
			Query q = baseQuery(req);
			q.setRequest(new String[] {FieldNames.FIELD_ID, FIELD_MESSAGE_END});
			q.setSort(FIELD_MESSAGE_END, OrderEnumType.DESCENDING);
			q.setRequestRange(0L, 1);
			QueryResult qr = IOSystem.getActiveContext().getSearch().find(q);
			if (qr == null || qr.getResults().length == 0) return 0;
			Integer end = qr.getResults()[0].get(FIELD_MESSAGE_END);
			return end != null ? end : 0;
		}
		catch (Exception e) {
			logger.warn("Could not read the chat history vector range; not embedding this turn: " + e.getMessage());
			return UNKNOWN;
		}
	}

	public static Object lockFor(BaseRecord req) {
		Object id = req != null ? req.get(FieldNames.FIELD_ID) : null;
		return LOCKS[Math.floorMod(String.valueOf(id).hashCode(), LOCKS.length)];
	}

	private static Query baseQuery(BaseRecord req) {
		Query q = QueryUtil.createQuery(OlioModelNames.MODEL_VECTOR_CHAT_HISTORY, FieldNames.FIELD_VECTOR_REFERENCE, req.copyRecord(new String[] {FieldNames.FIELD_ID}));
		q.field(FieldNames.FIELD_VECTOR_REFERENCE_TYPE, req.getSchema());
		q.field(FieldNames.FIELD_ORGANIZATION_ID, req.get(FieldNames.FIELD_ORGANIZATION_ID));
		q.setCache(false);
		return q;
	}
}
