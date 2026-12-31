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

	/// A real persisted character (populate + ProfileUtil run on it once it reaches PromptBuilderContext).
	private static BaseRecord savedPerson(BaseRecord owner, String first, String gender) throws Exception {
		org.cote.accountmanager.io.ParameterList plist = org.cote.accountmanager.io.ParameterList.newParameterList(FieldNames.FIELD_PATH, "~/Characters");
		plist.parameter(FieldNames.FIELD_NAME, first + "-" + UUID.randomUUID().toString().substring(0, 6));
		BaseRecord p = org.cote.accountmanager.io.IOSystem.getActiveContext().getFactory().newInstance(OlioModelNames.MODEL_CHAR_PERSON, owner, null, plist);
		p.set(FieldNames.FIELD_FIRST_NAME, first);
		p.set(FieldNames.FIELD_GENDER, gender);
		BaseRecord created = org.cote.accountmanager.io.IOSystem.getActiveContext().getAccessPoint().create(owner, p);
		assertNotNull("create person " + first, created);
		return OlioUtil.getFullRecord(created, false);
	}

	private static final class Fixture {
		BaseRecord cfg;
		BaseRecord pcfg;
		BaseRecord sys;
		BaseRecord usr;
		BaseRecord with(boolean system, boolean user) {
			BaseRecord c = cfg.copyRecord();
			c.setValue("systemCharacter", system ? sys : null);
			c.setValue("userCharacter", user ? usr : null);
			return c;
		}
	}

	private Fixture fixture(String label) throws Exception {
		BaseRecord owner = getCreateUser("w0seams" + UUID.randomUUID().toString().substring(0, 8));
		assertNotNull(owner);
		OlioTestUtil.ConnectionTarget target = new OlioTestUtil.ConnectionTarget("emulator://w0seams", null, ConnectionDialectEnumType.EMULATOR, null, 60);
		Fixture f = new Fixture();
		f.cfg = OlioUtil.getFullRecord(OlioTestUtil.getCreateChatConfig(owner, label, target, "w0-model", 60, false));
		assertNotNull("chatConfig", f.cfg);
		f.pcfg = OlioUtil.getFullRecord(OlioTestUtil.getPromptConfig(owner, label + " Prompt"));
		assertNotNull("promptConfig", f.pcfg);
		assertNull("fixture: no system character", f.cfg.get("systemCharacter"));
		assertNull("fixture: no user character", f.cfg.get("userCharacter"));
		f.sys = savedPerson(owner, "Wren", "female");
		f.usr = savedPerson(owner, "Ashby", "male");
		return f;
	}

	/// Character references are template driven (Stephen, 2026-12-30). The code never decides whether character text
	/// appears: each side loads on its own (no pair rule), and a token for an absent character resolves to BLANK, with
	/// no neutral filler ("the assistant" / "the user"). A session that used to be composed with a null chatConfig
	/// shipped ${rating}, ${memory.context}, ${user.*}... raw (goldens f01/f04/f05/f08/f12); every stage still runs.
	/// This covers the legacy promptConfig path, which has no conditions, so its bare tokens simply go blank.
	@Test
	public void legacyPromptConfigResolvesAbsentCharacterTokensBlank() throws Exception {
		Fixture f = fixture("W0 Legacy");
		BaseRecord none = f.with(false, false);
		String sys = PromptUtil.getSystemChatPromptTemplate(f.pcfg, none);
		assertNoTokens("system (no characters)", sys);
		assertNoTokens("assistant (no characters)", PromptUtil.getAssistChatPromptTemplate(f.pcfg, none));
		assertNoTokens("user (no characters)", PromptUtil.getUserChatPromptTemplate(f.pcfg, none));
		assertFalse("no neutral filler name", sys.contains("the assistant"));

		BaseRecord one = f.with(true, false);
		String sysOne = PromptUtil.getSystemChatPromptTemplate(f.pcfg, one);
		assertNoTokens("system (system character only)", sysOne);
		assertNoTokens("user (system character only)", PromptUtil.getUserChatPromptTemplate(f.pcfg, one));
		assertTrue("a lone system character is used: there is no pair rule", sysOne.contains("Wren"));
		assertFalse("the absent user character contributes nothing", sysOne.contains("Ashby"));
	}

	/// Shipped chat templates gate every character-bearing section on a condition naming the side(s) it uses.
	@Test
	public void templateConditionsDecideCharacterText() throws Exception {
		Fixture f = fixture("W0 Conditions");
		BaseRecord open = ChatUtil.loadPromptTemplateTemplate("openChat");
		BaseRecord rpg = ChatUtil.loadPromptTemplateTemplate("rpg");
		assertNotNull("openChat", open);
		assertNotNull("rpg", rpg);

		BaseRecord none = f.with(false, false);
		BaseRecord sysOnly = f.with(true, false);
		BaseRecord usrOnly = f.with(false, true);
		BaseRecord both = f.with(true, true);
		BaseRecord mem = ChatUtil.loadPromptTemplateTemplate("memoryChat");
		assertNotNull("memoryChat", mem);

		for (BaseRecord c : new BaseRecord[] { none, sysOnly, usrOnly, both }) {
			for (BaseRecord t : new BaseRecord[] { open, rpg, mem }) {
				for (String role : new String[] { "system", "user", "assistant" }) {
					/// Runtime tokens (${image.*}, ${audio.*}, wardrobe) resolve per message, not at composition.
					String text = PromptTemplateComposer.compose(t, f.pcfg, c, role);
					assertNotNull(text);
					assertEquals(t.get(FieldNames.FIELD_NAME) + "/" + role + " unreplaced tokens", "[]", PromptTemplateComposer.findUnreplacedTokens(text).toString());
				}
			}
		}

		/// openChat: intros carry the character line only when that character is set; the common lines always ship.
		String noneUser = PromptTemplateComposer.composeUser(open, f.pcfg, none);
		String noneAssist = PromptTemplateComposer.composeAssistant(open, f.pcfg, none);
		assertFalse("openChat user intro: no character, no name line", noneUser.contains("My name is"));
		assertFalse("openChat assistant intro: no character, no name line", noneAssist.contains("My name is"));
		for (String filler : new String[] { "the assistant", "the user", "They ", "their " }) {
			assertFalse("no neutral filler \"" + filler + "\" in the user intro", noneUser.contains(filler));
			assertFalse("no neutral filler \"" + filler + "\" in the assistant intro", noneAssist.contains(filler));
		}
		assertFalse("the common assistant lines still ship without characters", noneAssist.isBlank());
		String sysAssist = PromptTemplateComposer.composeAssistant(open, f.pcfg, sysOnly);
		assertTrue("openChat assistant intro names the system character: " + sysAssist, sysAssist.contains("My name is Wren"));
		assertFalse("openChat user intro: user character absent", PromptTemplateComposer.composeUser(open, f.pcfg, sysOnly).contains("My name is"));
		assertTrue("openChat user intro names the user character", PromptTemplateComposer.composeUser(open, f.pcfg, both).contains("My name is Ashby"));
		assertTrue("openChat user intro, user character only", PromptTemplateComposer.composeUser(open, f.pcfg, usrOnly).contains("My name is Ashby"));
		assertFalse("openChat assistant intro, user character only: no system name line", PromptTemplateComposer.composeAssistant(open, f.pcfg, usrOnly).contains("My name is"));

		/// memoryChat: same shape as openChat for the intros; the character section needs the system character.
		assertFalse("memoryChat: no character section without a system character", PromptTemplateComposer.composeSystem(mem, f.pcfg, usrOnly).contains("You (the LLM) control"));
		assertTrue("memoryChat: user intro with the user character", PromptTemplateComposer.composeUser(mem, f.pcfg, usrOnly).contains("My name is Ashby"));
		assertFalse("memoryChat: no user intro without the user character", PromptTemplateComposer.composeUser(mem, f.pcfg, sysOnly).contains("My name is"));
		assertTrue("memoryChat: assistant intro with the system character", PromptTemplateComposer.composeAssistant(mem, f.pcfg, sysOnly).contains("My name is Wren"));

		/// rpg: the character section needs the system character; the rules and wardrobe need both.
		String rNone = PromptTemplateComposer.composeSystem(rpg, f.pcfg, none);
		assertFalse("rpg: no character section without a system character", rNone.contains("You (the LLM) control"));
		assertFalse("rpg: no character rules without the pair", rNone.contains("Create a response for"));
		assertTrue("rpg: the general rules header still ships", rNone.contains("RULES:"));
		String rSys = PromptTemplateComposer.composeSystem(rpg, f.pcfg, sysOnly);
		assertTrue("rpg: character section with the system character", rSys.contains("You (the LLM) control Wren"));
		assertFalse("rpg: character rules reference the user character, so they wait for it", rSys.contains("Create a response for"));
		assertFalse("rpg: wardrobe waits for both", rSys.contains("WARDROBE"));
		String rBoth = PromptTemplateComposer.composeSystem(rpg, f.pcfg, both);
		assertTrue("rpg: character rules with both characters", rBoth.contains("Create a response for Wren"));
		assertFalse("rpg: user character only: no system character section", PromptTemplateComposer.composeSystem(rpg, f.pcfg, usrOnly).contains("You (the LLM) control"));
		assertTrue("rpg: wardrobe with both characters", rBoth.contains("WARDROBE"));
		assertTrue("rpg: the user character is named", rBoth.contains("Ashby"));
	}

	/// ${dynamicRules} is built in code, so a template cannot condition its parts unless it can select them:
	/// ${dynamicRules:part,...} (PromptUtil.DYNAMIC_RULE_PARTS). openChat / memoryChat ship the full list only with both
	/// characters and the character-free parts otherwise. sms keeps an assistant intro without a user character so
	/// Chat.getMessageOffset's assist-mode layout holds.
	@Test
	public void dynamicRulePartsAreTemplateSelectable() throws Exception {
		Fixture f = fixture("W0 Rules");
		BaseRecord none = f.with(false, false);
		BaseRecord both = f.with(true, true);

		String all = String.join(",", PromptUtil.DYNAMIC_RULE_PARTS);
		for (BaseRecord c : new BaseRecord[] { none, both }) {
			assertEquals("${dynamicRules} is the full default part list, unchanged",
				PromptUtil.getChatPromptTemplate(f.pcfg, c, "${dynamicRules}"),
				PromptUtil.getChatPromptTemplate(f.pcfg, c, "${dynamicRules:" + all + "}"));
		}
		String sel = PromptUtil.getChatPromptTemplate(f.pcfg, both, "${dynamicRules:clarification,response}");
		assertTrue("a selection is numbered from 1 in the order given: " + sel, sel.startsWith("1. ADD QUESTIONS"));
		assertTrue("second part numbered 2", sel.contains("2. Create a response for Wren"));
		assertFalse("unselected parts are absent", sel.contains("Always stay in character"));

		for (String name : new String[] { "openChat", "memoryChat" }) {
			BaseRecord t = ChatUtil.loadPromptTemplateTemplate(name);
			String sNone = PromptTemplateComposer.composeSystem(t, f.pcfg, none);
			assertTrue(name + ": rules header without characters", sNone.contains("RULES:"));
			assertTrue(name + ": character-free rule without characters", sNone.contains("ADD QUESTIONS"));
			assertFalse(name + ": no character-bearing response rules without characters: " + sNone, sNone.contains("Respond ONLY FOR"));
			assertFalse(name + ": no stay-in-character rule without characters", sNone.contains("Always stay in character"));
			String sBoth = PromptTemplateComposer.composeSystem(t, f.pcfg, both);
			assertTrue(name + ": full rules with both characters", sBoth.contains("Respond ONLY FOR Wren") && sBoth.contains("1. Always stay in character."));
			assertEquals(name + ": exactly one RULES header with both characters", sBoth.indexOf("RULES:"), sBoth.lastIndexOf("RULES:"));
		}

		BaseRecord sms = ChatUtil.loadPromptTemplateTemplate("sms");
		String aNone = PromptTemplateComposer.composeAssistant(sms, f.pcfg, none);
		assertEquals("sms keeps an assistant intro without a user character", "Hey! What's up?", aNone);
		assertEquals("sms names the user character when set", "Hey Ashby! What's up?", PromptTemplateComposer.composeAssistant(sms, f.pcfg, both));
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
