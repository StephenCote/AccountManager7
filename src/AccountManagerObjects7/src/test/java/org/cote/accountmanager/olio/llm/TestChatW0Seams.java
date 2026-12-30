package org.cote.accountmanager.olio.llm;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.UUID;

import org.cote.accountmanager.objects.tests.BaseTest;
import org.cote.accountmanager.olio.schema.OlioModelNames;
import org.cote.accountmanager.record.BaseRecord;
import org.cote.accountmanager.record.RecordFactory;
import org.cote.accountmanager.schema.FieldNames;
import org.cote.accountmanager.schema.ModelNames;
import org.junit.Test;

/// Unit coverage for the three W0 seams that are not exercised end-to-end by TestChatGoldenWire on their own
/// (ChatWorkflowDesign §7 W0): the ChatParticipants accessor (F), ChatTurnRunner's non-LLM exits (E), and the
/// MODEL_CHAT_RESPONSE name fix (D). The LLM-bearing paths of ChatTurnRunner (BUFFER and STREAM turns) are
/// covered by the golden wire fixtures.
public class TestChatW0Seams extends BaseTest {

	private static BaseRecord person(String first) throws Exception {
		BaseRecord p = RecordFactory.newInstance(OlioModelNames.MODEL_CHAR_PERSON);
		p.set(FieldNames.FIELD_FIRST_NAME, first);
		return p;
	}

	// ---------------------------------------------------------------- F: ChatParticipants

	@Test
	public void participantsReadThroughTheChatConfigFields() throws Exception {
		BaseRecord cfg = RecordFactory.newInstance(OlioModelNames.MODEL_CHAT_CONFIG);
		BaseRecord sys = person("Senna");
		BaseRecord usr = person("Stephen");
		cfg.set(ChatParticipants.FIELD_SYSTEM_CHARACTER, sys);
		cfg.set(ChatParticipants.FIELD_USER_CHARACTER, usr);

		ChatParticipants cp = ChatParticipants.of(cfg);
		assertSame("system character is the chatConfig.systemCharacter record", sys, cp.systemCharacter());
		assertSame("user character is the chatConfig.userCharacter record", usr, cp.userCharacter());
		assertTrue(cp.hasBoth());
		assertEquals("same value as chatConfig.get(\"systemCharacter.firstName\")",
			(String) cfg.get("systemCharacter.firstName"), cp.firstName(true));
		assertEquals("Senna", cp.firstName(true));
		assertEquals("Stephen", cp.firstName(false));
	}

	@Test
	public void participantsAreNullWhenUnsetOrAbsent() throws Exception {
		BaseRecord cfg = RecordFactory.newInstance(OlioModelNames.MODEL_CHAT_CONFIG);
		ChatParticipants cp = ChatParticipants.of(cfg);
		assertNull(cp.systemCharacter());
		assertNull(cp.userCharacter());
		assertFalse(cp.hasBoth());
		assertNull(cp.firstName(true));

		cfg.set(ChatParticipants.FIELD_SYSTEM_CHARACTER, person("Only"));
		assertFalse("one character is not both", ChatParticipants.of(cfg).hasBoth());

		assertNull("null chatConfig", ChatParticipants.of(null).systemCharacter());
		assertNull("null chatConfig", ChatParticipants.of(null).firstName(false));

		/// A record without the fields at all (not a chatConfig): null, not an exception.
		BaseRecord other = RecordFactory.newInstance(ModelNames.MODEL_GROUP);
		assertNull(ChatParticipants.of(other).userCharacter());
		assertNull(ChatParticipants.of(other).firstName(true));
	}

	// ---------------------------------------------------------------- E: ChatTurnRunner exits

	@Test
	public void runnerRejectsMissingUidBeforeAdmission() {
		ChatRequest req = new ChatRequest();
		req.setMessage("hello");
		for (ChatTurnRunner.Mode m : ChatTurnRunner.Mode.values()) {
			ChatTurnRunner.TurnResult r = ChatTurnRunner.run(null, req, false, m, noopTransport());
			assertEquals(m + ": a missing uid is INVALID", ChatTurnRunner.TurnResult.Status.INVALID, r.getStatus());
			assertNull(r.getRequest());
		}
	}

	@Test
	public void runnerRejectsReusedUid() {
		String uid = UUID.randomUUID().toString();
		ChatUtil.getChatTrack().add(uid);
		ChatRequest req = new ChatRequest();
		req.setUid(uid);
		req.setMessage("hello");
		ChatTurnRunner.TurnResult r = ChatTurnRunner.run(null, req, false, ChatTurnRunner.Mode.BUFFER, null);
		assertEquals(ChatTurnRunner.TurnResult.Status.INVALID, r.getStatus());
	}

	@Test
	public void runnerStreamModeRequiresATransport() {
		ChatRequest req = new ChatRequest();
		req.setUid(UUID.randomUUID().toString());
		try {
			ChatTurnRunner.run(null, req, false, ChatTurnRunner.Mode.STREAM, null);
			fail("STREAM without a transport must be refused");
		} catch (IllegalArgumentException e) {
			// expected
		}
	}

	@Test
	public void runnerReportsNotFoundForAnUnknownChatRequestAndTracksNothing() {
		BaseRecord user = getCreateUser("w0seams" + UUID.randomUUID().toString().substring(0, 8));
		assertNotNull(user);
		for (ChatTurnRunner.Mode m : ChatTurnRunner.Mode.values()) {
			String uid = UUID.randomUUID().toString();
			ChatRequest req = new ChatRequest();
			req.setUid(uid);
			req.setValue(FieldNames.FIELD_OBJECT_ID, UUID.randomUUID().toString());
			req.setMessage("hello");
			ChatTurnRunner.TurnResult r = ChatTurnRunner.run(user, req, false, m, noopTransport());
			assertEquals(m + ": unknown chatRequest", ChatTurnRunner.TurnResult.Status.NOT_FOUND, r.getStatus());
			assertFalse(m + ": the uid is tracked only after admission", ChatUtil.getChatTrack().contains(uid));
		}
	}

	private static ChatTurnRunner.StreamTransport noopTransport() {
		return new ChatTurnRunner.StreamTransport() {
			public void onRefused(BaseRecord user, OpenAIRequest req, String message) { fail("onRefused"); }
			public void onAdmitted(String oid, ChatRequest storedChatRequest) { fail("onAdmitted"); }
			public void onStop(String oid) { fail("onStop"); }
			public void attach(Chat chat) { fail("attach"); }
			public void onChatReady(String oid, OpenAIRequest req, Chat chat) { fail("onChatReady"); }
			public void onChatStart(BaseRecord user, ChatRequest incoming, OpenAIRequest req) { fail("onChatStart"); }
		};
	}

	// ---------------------------------------------------------------- D: MODEL_CHAT_RESPONSE name fix

	@Test
	public void chatResponseModelNameMatchesItsConstant() {
		assertEquals("olio.llm.chatResponse", OlioModelNames.MODEL_CHAT_RESPONSE);
		assertEquals("the model JSON declares the same name the constant uses",
			OlioModelNames.MODEL_CHAT_RESPONSE, RecordFactory.getSchema(OlioModelNames.MODEL_CHAT_RESPONSE).getName());
		ChatResponse rep = new ChatResponse();
		assertEquals(OlioModelNames.MODEL_CHAT_RESPONSE, rep.getSchema());
		assertTrue("messages field resolves", rep.hasField("messages"));
	}
}
