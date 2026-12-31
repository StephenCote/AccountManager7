package org.cote.accountmanager.objects.tests;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.List;
import java.util.UUID;

import org.cote.accountmanager.factory.Factory;
import org.cote.accountmanager.io.IOSystem;
import org.cote.accountmanager.io.OrganizationContext;
import org.cote.accountmanager.io.ParameterList;
import org.cote.accountmanager.io.Query;
import org.cote.accountmanager.io.QueryUtil;
import org.cote.accountmanager.objects.tests.olio.OlioTestUtil;
import org.cote.accountmanager.olio.InteractionEnumType;
import org.cote.accountmanager.olio.OutcomeEnumType;
import org.cote.accountmanager.olio.llm.ChatEventUtil;
import org.cote.accountmanager.olio.llm.ChatUtil;
import org.cote.accountmanager.olio.schema.OlioFieldNames;
import org.cote.accountmanager.olio.schema.OlioModelNames;
import org.cote.accountmanager.record.BaseRecord;
import org.cote.accountmanager.record.RecordFactory;
import org.cote.accountmanager.schema.FieldNames;
import org.junit.Before;
import org.junit.Test;

/// The conversation event (Chat Workflow fix, 2026-12-31). The event used to live on chatConfig.event and was written
/// through RecordUtil, so every session (and every user) of a shared config wrote one event onto a config they did not
/// own; am72db chatConfig 7 (admin's "Open Chat") carried steve's event 66 and every turn hit a duplicate key.
/// Now: the event is chatRequest.event, one per conversation, created as the user in ~/Events and attached with a PATCH
/// of the chatRequest; the chatConfig has no event field and is never written.
public class TestChatEvent extends BaseTest {

	private OrganizationContext testOrgContext;
	private BaseRecord testUser;
	private BaseRecord otherUser;

	@Before
	public void setupChatEvent() {
		testOrgContext = getTestOrganization("/Development/ChatEvent");
		Factory mf = ioContext.getFactory();
		testUser = mf.getCreateUser(testOrgContext.getAdminUser(), "chatEventUser", testOrgContext.getOrganizationId());
		otherUser = mf.getCreateUser(testOrgContext.getAdminUser(), "chatEventOther", testOrgContext.getOrganizationId());
		assertNotNull("Test user should not be null", testUser);
		assertNotNull("Second user should not be null", otherUser);
	}

	private BaseRecord createTestChatConfig(BaseRecord user, String suffix) throws Exception {
		ParameterList plist = ParameterList.newParameterList(FieldNames.FIELD_PATH, "~/ChatConfigs");
		plist.parameter(FieldNames.FIELD_NAME, "testChatCfg-" + suffix);
		BaseRecord cfg = IOSystem.getActiveContext().getFactory().newInstance(OlioModelNames.MODEL_CHAT_CONFIG, user, null, plist);
		return IOSystem.getActiveContext().getAccessPoint().create(user, cfg);
	}

	private BaseRecord session(BaseRecord user, BaseRecord cfg, String suffix) {
		BaseRecord pcfg = OlioTestUtil.getPromptConfig(user, "evtPrompt-" + suffix);
		assertNotNull("promptConfig", pcfg);
		BaseRecord req = ChatUtil.getCreateChatRequest(user, "evtSession-" + suffix, cfg, pcfg);
		assertNotNull("chatRequest", req);
		return req;
	}

	private BaseRecord readRequestEvent(BaseRecord user, BaseRecord chatReq) {
		Query q = QueryUtil.createQuery(OlioModelNames.MODEL_CHAT_REQUEST, FieldNames.FIELD_ID, chatReq.get(FieldNames.FIELD_ID));
		q.field(FieldNames.FIELD_ORGANIZATION_ID, user.get(FieldNames.FIELD_ORGANIZATION_ID));
		q.setRequest(new String[] {FieldNames.FIELD_ID, FieldNames.FIELD_OBJECT_ID, "event"});
		q.setCache(false);
		BaseRecord r = IOSystem.getActiveContext().getAccessPoint().find(user, q);
		assertNotNull("chatRequest re-read", r);
		return r.get("event");
	}

	@Test
	public void chatConfigHasNoEventField() throws Exception {
		assertFalse("chatConfig no longer carries an event", RecordFactory.newInstance(OlioModelNames.MODEL_CHAT_CONFIG).hasField("event"));
		assertTrue("chatRequest carries the event", RecordFactory.newInstance(OlioModelNames.MODEL_CHAT_REQUEST).hasField("event"));
	}

	/// First call creates the event (owned by the user, in ~/Events) and attaches it to the chatRequest; the second call
	/// returns the same event (no second create, no duplicate key).
	@Test
	public void eventLivesOnChatRequestAndIsIdempotent() throws Exception {
		String sfx = UUID.randomUUID().toString().substring(0, 8);
		BaseRecord cfg = createTestChatConfig(testUser, "idem-" + sfx);
		BaseRecord req = session(testUser, cfg, "idem-" + sfx);
		String reqOid = req.get(FieldNames.FIELD_OBJECT_ID);

		BaseRecord e1 = ChatEventUtil.getOrCreateChatEvent(testUser, reqOid, cfg);
		assertNotNull("event created", e1);
		BaseRecord attached = readRequestEvent(testUser, req);
		assertNotNull("chatRequest.event set", attached);
		assertEquals("chatRequest.event is the created event", (long) e1.get(FieldNames.FIELD_ID), (long) attached.get(FieldNames.FIELD_ID));

		BaseRecord e2 = ChatEventUtil.getOrCreateChatEvent(testUser, reqOid, cfg);
		assertNotNull(e2);
		assertEquals("second call reuses the event", (long) e1.get(FieldNames.FIELD_ID), (long) e2.get(FieldNames.FIELD_ID));

		BaseRecord full = ChatEventUtil.getChatEvent(testUser, reqOid);
		assertNotNull("event readable by its owner", full);
		assertEquals("owned by the user", (long) testUser.get(FieldNames.FIELD_ID), (long) full.get(FieldNames.FIELD_OWNER_ID));
		assertEquals("INTERACT", String.valueOf((Object) full.get(FieldNames.FIELD_TYPE)));
		assertEquals("IN_PROGRESS", String.valueOf((Object) full.get(FieldNames.FIELD_STATE)));
	}

	/// The am72db shape: two conversations of ONE chatConfig. Each gets its own event; neither touches the config.
	@Test
	public void twoSessionsOfOneConfigGetTwoEvents() throws Exception {
		String sfx = UUID.randomUUID().toString().substring(0, 8);
		BaseRecord cfg = createTestChatConfig(testUser, "two-" + sfx);
		BaseRecord r1 = session(testUser, cfg, "two-a-" + sfx);
		BaseRecord r2 = session(testUser, cfg, "two-b-" + sfx);
		BaseRecord e1 = ChatEventUtil.getOrCreateChatEvent(testUser, r1.get(FieldNames.FIELD_OBJECT_ID), cfg);
		BaseRecord e2 = ChatEventUtil.getOrCreateChatEvent(testUser, r2.get(FieldNames.FIELD_OBJECT_ID), cfg);
		assertNotNull(e1);
		assertNotNull(e2);
		assertNotEquals("one event per conversation", (long) e1.get(FieldNames.FIELD_ID), (long) e2.get(FieldNames.FIELD_ID));
	}

	/// A second user can neither read nor create an event on a conversation that is not theirs.
	@Test
	public void secondUserIsDenied() throws Exception {
		String sfx = UUID.randomUUID().toString().substring(0, 8);
		BaseRecord cfg = createTestChatConfig(testUser, "deny-" + sfx);
		BaseRecord req = session(testUser, cfg, "deny-" + sfx);
		String reqOid = req.get(FieldNames.FIELD_OBJECT_ID);

		assertNull("stranger cannot create an event on another user's conversation", ChatEventUtil.getOrCreateChatEvent(otherUser, reqOid, cfg));
		assertNull("nothing was attached", readRequestEvent(testUser, req));

		assertNotNull(ChatEventUtil.getOrCreateChatEvent(testUser, reqOid, cfg));
		assertNull("stranger cannot read the owner's event", ChatEventUtil.getChatEvent(otherUser, reqOid));
	}

	@Test
	public void interactionAndClose() throws Exception {
		String sfx = UUID.randomUUID().toString().substring(0, 8);
		BaseRecord cfg = createTestChatConfig(testUser, "inter-" + sfx);
		BaseRecord req = session(testUser, cfg, "inter-" + sfx);
		String reqOid = req.get(FieldNames.FIELD_OBJECT_ID);
		assertNotNull(ChatEventUtil.getOrCreateChatEvent(testUser, reqOid, cfg));

		ParameterList plist = ParameterList.newParameterList(FieldNames.FIELD_PATH, "~/Interactions");
		plist.parameter(FieldNames.FIELD_NAME, "evtInter-" + sfx);
		BaseRecord inter = IOSystem.getActiveContext().getFactory().newInstance(OlioModelNames.MODEL_INTERACTION, testUser, null, plist);
		inter.set(FieldNames.FIELD_TYPE, InteractionEnumType.SOCIALIZE);
		inter.set("state", org.cote.accountmanager.schema.type.ActionResultEnumType.COMPLETE);
		inter.set("actorOutcome", OutcomeEnumType.FAVORABLE);
		inter.set("interactorOutcome", OutcomeEnumType.EQUILIBRIUM);
		inter = IOSystem.getActiveContext().getAccessPoint().create(testUser, inter);
		assertNotNull("interaction", inter);

		ChatEventUtil.addInteractionToEvent(testUser, reqOid, inter);
		BaseRecord ev = ChatEventUtil.getChatEvent(testUser, reqOid);
		/// interactions is a participation list: project it explicitly, uncached (model-api.md).
		Query eq = QueryUtil.createQuery(OlioModelNames.MODEL_EVENT, FieldNames.FIELD_ID, ev.get(FieldNames.FIELD_ID));
		eq.setRequest(new String[] {FieldNames.FIELD_ID, FieldNames.FIELD_OBJECT_ID, OlioFieldNames.FIELD_INTERACTIONS});
		eq.setCache(false);
		BaseRecord evi = IOSystem.getActiveContext().getAccessPoint().find(testUser, eq);
		assertNotNull("event re-read", evi);
		List<BaseRecord> inters = evi.get(OlioFieldNames.FIELD_INTERACTIONS);
		long interId = inter.get(FieldNames.FIELD_ID);
		assertTrue("interaction attached to the conversation event", inters.stream().anyMatch(i -> ((long) i.get(FieldNames.FIELD_ID)) == interId));

		ChatEventUtil.closeChatEvent(testUser, reqOid);
		BaseRecord closed = ChatEventUtil.getChatEvent(testUser, reqOid);
		assertEquals("COMPLETE", String.valueOf((Object) closed.get(FieldNames.FIELD_STATE)));
	}
}
