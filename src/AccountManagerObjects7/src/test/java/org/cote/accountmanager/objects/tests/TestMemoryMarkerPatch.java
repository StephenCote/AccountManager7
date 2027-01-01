package org.cote.accountmanager.objects.tests;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.util.Map;

import org.cote.accountmanager.io.IOSystem;
import org.cote.accountmanager.io.Query;
import org.cote.accountmanager.io.QueryUtil;
import org.cote.accountmanager.olio.llm.ChatUtil;
import org.cote.accountmanager.olio.llm.MemoryMarkerStore;
import org.cote.accountmanager.olio.llm.workflow.ChatWorkflowUtil;
import org.cote.accountmanager.olio.llm.workflow.InstanceState;
import org.cote.accountmanager.olio.schema.OlioModelNames;
import org.cote.accountmanager.record.BaseRecord;
import org.cote.accountmanager.schema.FieldNames;
import org.junit.Test;

/// MemoryKeyframeDecouplingPlan §2.3 #4 / #5 bookkeeping, after the Chat Workflow move.
///
/// The memory-extraction cadence marker is no longer chatConfig.lastMemoryExtractionAt (removed): it is
/// workflowInstance.state[<extract step key>].lastAt, written through InstanceState.markerStore(stepKey), which the
/// memory.extract step hands to the Chat (Chat.setMemoryMarkerStore). Each write PATCHes identity + state as the user
/// and reports the result. If that write does not persist, every extraction cadence silently degrades to "fire on
/// every message past the threshold", so this pins the real round trip against the live DB with a non-admin user:
/// write through the marker store, re-read the instance with a fresh uncached Query, assert the marker landed, and
/// assert a new InstanceState built from the persisted state (as WorkflowEngine does at turn start) reads it back.
///
/// The keyframe / interaction chatConfig markers (lastKeyframeAt / lastInteractionAt) were removed with those pipelines in
/// Chat Workflow W2, so the chatConfig half of the original test is gone; the instance marker is the only one left.
/// DB only — no LLM.
public class TestMemoryMarkerPatch extends BaseTest {

	private static final String TEST_USER = "memMarkerPatchUser";
	private static final String CFG_NAME = "memMarkerPatch-cfg";
	private static final String PCFG_NAME = "memMarkerPatch-pcfg";
	private static final String REQ_NAME = "memMarkerPatch-session";
	private static final String STEP_KEY = "extract";

	@Test
	public void markerPatchWithoutNamePersists() throws Exception {
		BaseRecord user = getCreateUser(TEST_USER);
		assertNotNull("non-admin test user", user);

		@SuppressWarnings("deprecation")
		BaseRecord cfg = ChatUtil.getCreateChatConfig(user, CFG_NAME);
		assertNotNull("chatConfig", cfg);
		assertFalse("chatConfig no longer carries lastMemoryExtractionAt", cfg.hasField("lastMemoryExtractionAt"));
		assertFalse("chatConfig no longer carries lastKeyframeAt", cfg.hasField("lastKeyframeAt"));
		assertFalse("chatConfig no longer carries lastInteractionAt", cfg.hasField("lastInteractionAt"));

		BaseRecord pcfg = ChatUtil.getCreatePromptConfig(user, PCFG_NAME);
		assertNotNull("promptConfig", pcfg);
		BaseRecord chatReq = ChatUtil.getCreateChatRequest(user, REQ_NAME, cfg, pcfg);
		assertNotNull("chatRequest", chatReq);

		BaseRecord inst = ChatWorkflowUtil.getCreateInstance(user, chatReq, null);
		assertNotNull("the user creates the conversation's workflow instance", inst);
		long instId = inst.get(FieldNames.FIELD_ID);

		/// Start from a known state so a stale row from a previous run cannot mask a no-op.
		assertTrue("clearing the instance state persisted", new InstanceState(user, inst, null).clear());
		assertEquals(-1, readStateMarker(user, instId));

		/// The production shape: the store the memory.extract step installs on the Chat.
		InstanceState state = new InstanceState(user, inst, ChatWorkflowUtil.parseObject(inst.get("state")));
		MemoryMarkerStore store = state.markerStore(STEP_KEY);
		assertTrue("markerStore.set(7) reported the state PATCH as refused", store.set(7));
		assertEquals(7, store.get());
		assertEquals("state[extract].lastAt must round-trip through the identity+state patch", 7, readStateMarker(user, instId));

		/// A new turn reads the persisted state (WorkflowEngine: parseObject(inst.state) -> new InstanceState).
		BaseRecord reread = ChatWorkflowUtil.findInstanceById(user, instId);
		assertNotNull(reread);
		MemoryMarkerStore nextTurn = new InstanceState(user, reread, ChatWorkflowUtil.parseObject(reread.get("state"))).markerStore(STEP_KEY);
		assertEquals("the next turn's store sees the persisted marker", 7, nextTurn.get());

		/// Stale-marker reset path (checkMemoryExtractionTrigger resets to 0 when lastAt > msgSize).
		assertTrue(nextTurn.set(0));
		assertEquals(0, readStateMarker(user, instId));
	}

	/// state[extract].lastAt of the persisted instance, re-read uncached; -1 when absent.
	@SuppressWarnings("unchecked")
	private int readStateMarker(BaseRecord user, long instId) {
		Query q = QueryUtil.createQuery(OlioModelNames.MODEL_WORKFLOW_INSTANCE, FieldNames.FIELD_ID, instId);
		q.field(FieldNames.FIELD_ORGANIZATION_ID, user.get(FieldNames.FIELD_ORGANIZATION_ID));
		q.setRequest(new String[] { FieldNames.FIELD_ID, FieldNames.FIELD_OBJECT_ID, FieldNames.FIELD_GROUP_ID, "state" });
		q.setCache(false);
		BaseRecord rec = IOSystem.getActiveContext().getAccessPoint().find(user, q);
		assertNotNull("re-read of workflowInstance " + instId, rec);
		Map<String, Object> st = ChatWorkflowUtil.parseObject(rec.get("state"));
		Object step = st.get(STEP_KEY);
		if (!(step instanceof Map)) return -1;
		Object v = ((Map<String, Object>) step).get("lastAt");
		return v instanceof Number ? ((Number) v).intValue() : -1;
	}
}
