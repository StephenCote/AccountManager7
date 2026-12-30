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
import org.cote.accountmanager.objects.tests.olio.OlioTestUtil;
import org.cote.accountmanager.olio.OlioUtil;
import org.cote.accountmanager.olio.schema.OlioModelNames;
import org.cote.accountmanager.record.BaseRecord;
import org.cote.accountmanager.record.RecordFactory;
import org.cote.accountmanager.schema.FieldNames;
import org.cote.accountmanager.schema.ModelNames;
import org.cote.accountmanager.schema.type.ConnectionDialectEnumType;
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

	/// Latent defect fixed 2026-12-30: a session whose chatRequest carries a chatConfig but neither a promptConfig nor a
	/// promptTemplate gets no Chat from ChatUtil.getChat. BUFFER (REST) used to fall through and return RAN with a null
	/// response, which ChatService.chat dereferenced (NullPointerException, HTTP 500). It now ends as NO_CHAT, which
	/// the REST layer answers with 404.
	///
	/// The same session in STREAM mode stops earlier, at NO_REQUEST, because ChatUtil.getOpenAIRequest checks the same
	/// chatConfig + (promptConfig | promptTemplate) condition as getChat. STREAM's NO_CHAT branch (transport.onRefused)
	/// is therefore reachable only if the configs change between admission and getChat, and this test cannot stage
	/// that race; it pins that STREAM refuses this session without touching the transport.
	@Test
	public void runnerEndsWithNoChatWhenTheSessionHasNoPromptConfig() throws Exception {
		BaseRecord user = getCreateUser("w0seams" + UUID.randomUUID().toString().substring(0, 8));
		assertNotNull(user);
		OlioTestUtil.ConnectionTarget target = new OlioTestUtil.ConnectionTarget("emulator://w0seams", null, ConnectionDialectEnumType.EMULATOR, null, 60);
		BaseRecord cfg = OlioTestUtil.getCreateChatConfig(user, "W0 NoChat", target, "w0-model", 60, false);
		assertNotNull("chatConfig", cfg);
		BaseRecord creq = ChatUtil.getCreateChatRequest(user, "W0 NoChat Session", OlioUtil.getFullRecord(cfg, false), null, null);
		assertNotNull("chatRequest without promptConfig or promptTemplate", creq);
		String creqOid = creq.get(FieldNames.FIELD_OBJECT_ID);

		ChatRequest buf = new ChatRequest();
		buf.setUid(UUID.randomUUID().toString());
		buf.setValue(FieldNames.FIELD_OBJECT_ID, creqOid);
		buf.setMessage("hello");
		ChatTurnRunner.TurnResult r = ChatTurnRunner.run(user, buf, false, ChatTurnRunner.Mode.BUFFER, null);
		assertEquals("BUFFER: no Chat for this session", ChatTurnRunner.TurnResult.Status.NO_CHAT, r.getStatus());
		assertNull("BUFFER: no response to return", r.getResponse());

		ChatRequest str = new ChatRequest();
		str.setUid(UUID.randomUUID().toString());
		str.setValue(FieldNames.FIELD_OBJECT_ID, creqOid);
		str.setMessage("hello");
		ChatTurnRunner.TurnResult s = ChatTurnRunner.run(user, str, false, ChatTurnRunner.Mode.STREAM, noopTransport());
		assertEquals("STREAM: refused before any transport callback", ChatTurnRunner.TurnResult.Status.NO_REQUEST, s.getStatus());
	}

	private static final java.util.regex.Pattern TOKEN = java.util.regex.Pattern.compile("\\$\\{[A-Za-z][A-Za-z0-9.,_]*\\}");

	private static void assertNoTokens(String label, String text) {
		assertNotNull(label, text);
		java.util.regex.Matcher m = TOKEN.matcher(text);
		assertFalse(label + " left an unreplaced token: " + (m.find() ? m.group() : ""), TOKEN.matcher(text).find());
	}

	/// Latent defect fixed 2026-12-30: a session without a character pair used to be composed with a null chatConfig,
	/// which skipped every replacement stage, so ${rating}, ${episode}, ${memory.context}, ${dynamicRules}, ${user.*}
	/// and the rest reached the model raw (goldens f01/f04/f05/f08/f12 recorded them). Characters are used only as a
	/// pair (PromptBuilderContext); without one the character tokens resolve to neutral values and every other stage
	/// still runs. Covers both "no characters" and "only the system character".
	@Test
	public void promptResolvesEveryTokenWithoutACharacterPair() throws Exception {
		BaseRecord user = getCreateUser("w0seams" + UUID.randomUUID().toString().substring(0, 8));
		assertNotNull(user);
		OlioTestUtil.ConnectionTarget target = new OlioTestUtil.ConnectionTarget("emulator://w0seams", null, ConnectionDialectEnumType.EMULATOR, null, 60);
		BaseRecord cfg = OlioUtil.getFullRecord(OlioTestUtil.getCreateChatConfig(user, "W0 Tokens", target, "w0-model", 60, false));
		assertNotNull("chatConfig", cfg);
		BaseRecord pcfg = OlioUtil.getFullRecord(OlioTestUtil.getPromptConfig(user, "W0 Tokens Prompt"));
		assertNotNull("promptConfig", pcfg);
		assertNull("fixture: no system character", cfg.get("systemCharacter"));
		assertNull("fixture: no user character", cfg.get("userCharacter"));

		assertNoTokens("system (no characters)", PromptUtil.getSystemChatPromptTemplate(pcfg, cfg));
		assertNoTokens("assistant (no characters)", PromptUtil.getAssistChatPromptTemplate(pcfg, cfg));
		assertNoTokens("user (no characters)", PromptUtil.getUserChatPromptTemplate(pcfg, cfg));
		assertTrue("the system prompt names the neutral role", PromptUtil.getSystemChatPromptTemplate(pcfg, cfg).contains(PromptUtil.NO_SYSTEM_NAME));

		BaseRecord one = cfg.copyRecord();
		one.set("systemCharacter", person("Solo"));
		String sys = PromptUtil.getSystemChatPromptTemplate(pcfg, one);
		assertNoTokens("system (system character only)", sys);
		assertNoTokens("user (system character only)", PromptUtil.getUserChatPromptTemplate(pcfg, one));
		assertFalse("a lone character is not used: the pair rule applies", sys.contains("Solo"));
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
