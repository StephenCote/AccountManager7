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
		/// No system character and rating E: no rule follows the header, so it is gated off (Stephen, G3 hand-back 2026-12-30).
		assertFalse("rpg: no bare RULES header without a rule under it: " + rNone, rNone.contains("RULES:"));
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
			public void onDeferredReply(BaseRecord user, OpenAIRequest req, OpenAIResponse resp) { fail("onDeferredReply"); }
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

	/// Character text also reaches a prompt through promptConfig content behind template tokens (${nlp}, ${nlpWarn},
	/// ${episodeRule}, ${scene.auto}, ${dynamicRules}...), not only through ${system.*}/${user.*} in the template itself.
	/// findUnreplacedTokens cannot see those - an absent side's tokens are blanked by design - so this test takes every
	/// promptConfig line that names a side, keeps its longest literal fragment, and asserts no fragment for an ABSENT side
	/// appears in any shipped chat template, role or presence combination, with NLP, an AO rating and an episode switched
	/// on (the switches that pull in that content). The control at the end proves the fragments are visible when both
	/// characters are set. Found by the verifier, 2026-12-30: rpg's ${nlp} / ${nlpWarn} / ${episodeRule} / ${scene.auto}.
	@Test
	public void absentSideLeavesNoPromptConfigCharacterText() throws Exception {
		Fixture f = fixture("W0 PromptConfig Characters");
		/// Both promptConfigs a session can carry: the test fixture (olio/llm/prompt.config.json via OlioTestUtil) and the
		/// shipped library default (templates/promptConfig.default.json), which is what a refreshed org library holds.
		BaseRecord libraryDefault = ChatUtil.loadPromptConfigTemplate("default");
		assertNotNull("templates/promptConfig.default.json", libraryDefault);
		sweepPromptConfigCharacterText(f, f.pcfg, "fixture");
		sweepPromptConfigCharacterText(f, libraryDefault, "libraryDefault");
	}

	private static final String[] SHORT_USER_PROBES = { "My name is", "Hey, it's" };
	private static final String[] SHORT_SYSTEM_PROBES = { "My name is" };

	private void sweepPromptConfigCharacterText(Fixture f, BaseRecord pcfg, String label) throws Exception {
		java.util.Set<String> sysFrags = new java.util.LinkedHashSet<>();
		java.util.Set<String> usrFrags = new java.util.LinkedHashSet<>();
		java.util.Set<String> neutral = new java.util.LinkedHashSet<>();
		for (org.cote.accountmanager.schema.FieldSchema fs : RecordFactory.getSchema(pcfg.getSchema()).getFields()) {
			if (fs.getFieldType() != org.cote.accountmanager.model.field.FieldEnumType.LIST || !"string".equals(fs.getBaseType())) continue;
			java.util.List<String> lines = pcfg.get(fs.getName());
			if (lines == null) continue;
			for (String line : lines) {
				boolean sys = line.contains("${system."), usr = line.contains("${user.");
				for (String frag : line.split("\\$\\{[^}]+\\}")) {
					String t = frag.trim();
					if (t.length() < 12) continue;
					if (sys) sysFrags.add(t);
					if (usr) usrFrags.add(t);
					if (!sys && !usr) neutral.add(t);
				}
			}
		}
		/// A fragment that also occurs in a line naming nobody (or the other side) proves nothing about its own side.
		sysFrags.removeIf(fr -> neutral.stream().anyMatch(n -> n.contains(fr)));
		usrFrags.removeIf(fr -> neutral.stream().anyMatch(n -> n.contains(fr)));
		assertTrue("the default promptConfig names the user character somewhere", usrFrags.size() > 3);
		assertTrue("the default promptConfig names the system character somewhere", sysFrags.size() > 3);

		BaseRecord ep = RecordFactory.newInstance(OlioModelNames.MODEL_EPISODE);
		ep.set(FieldNames.FIELD_NAME, "W0 Episode");
		ep.set("number", 1);
		ep.set("completed", false);
		ep.set("theme", "A storm closes the harbor road");
		ep.set("stages", new java.util.ArrayList<>(java.util.List.of("The storm arrives", "Shelter is found")));

		String[] names = { "openChat", "rpg", "memoryChat", "sms" };
		boolean[][] combos = { { false, false }, { true, false }, { false, true }, { true, true } };
		String rpgBothSystem = null;
		String rpgBothAssistant = null;
		for (org.cote.accountmanager.olio.llm.ESRBEnumType rating : new org.cote.accountmanager.olio.llm.ESRBEnumType[] { org.cote.accountmanager.olio.llm.ESRBEnumType.AO, org.cote.accountmanager.olio.llm.ESRBEnumType.E }) {
		for (int memoryBudget : new int[] { 0, 200 }) {
		for (boolean episode : new boolean[] { false, true }) {
			for (boolean[] combo : combos) {
				BaseRecord c = f.with(combo[0], combo[1]);
				c.setValue("useNLP", true);
				/// memoryBudget is a memory.recall step param (Chat Workflow), passed to the composer as a condition variable.
				java.util.Map<String, Object> condVars = java.util.Map.of("memoryBudget", memoryBudget);
				c.setValue("nlpCommand", "trade the lighthouse key");
				c.setValue("includeScene", true);
				c.set("rating", rating);
				java.util.List<BaseRecord> eps = new java.util.ArrayList<>();
				if (episode) eps.add(ep);
				c.setValue("episodes", eps);
				for (String n : names) {
					BaseRecord t = ChatUtil.loadPromptTemplateTemplate(n);
					assertNotNull(n, t);
					for (String role : new String[] { "system", "user", "assistant" }) {
						String text = PromptTemplateComposer.compose(t, pcfg, c, role, condVars);
						String where = n + "/" + role + " system=" + combo[0] + " user=" + combo[1] + " episode=" + episode + " rating=" + rating + " memoryBudget=" + memoryBudget + " pcfg=" + label;
						if (!combo[0]) {
							for (String fr : sysFrags) assertFalse(where + ": system-character text without a system character: \"" + fr + "\"\n" + text, text.contains(fr));
						}
						if (!combo[1]) {
							for (String fr : usrFrags) assertFalse(where + ": user-character text without a user character: \"" + fr + "\"\n" + text, text.contains(fr));
						}
						/// The 12-character fragment rule cannot see short intro lines, so probe them explicitly: the user intro
						/// ("My name is ${user.firstName}", sms "Hey, it's ${user.firstName}") and the assistant intro
						/// ("My name is ${system.firstName}") must not survive without their character.
						if (!combo[1] && "user".equals(role)) {
							for (String pr : SHORT_USER_PROBES) assertFalse(where + ": short user-intro line without a user character: \"" + pr + "\"\n" + text, text.contains(pr));
						}
						if (!combo[0] && "assistant".equals(role)) {
							for (String pr : SHORT_SYSTEM_PROBES) assertFalse(where + ": short assistant-intro line without a system character: \"" + pr + "\"\n" + text, text.contains(pr));
						}
						if (memoryBudget > 0 && !(combo[0] && combo[1])) {
							assertFalse(where + ": memory heading names both characters, so it needs both\n" + text, text.contains("has the following memories of"));
						}
						if (combo[0] && combo[1] && !episode && memoryBudget == 0 && rating == org.cote.accountmanager.olio.llm.ESRBEnumType.AO && "rpg".equals(n) && "system".equals(role)) rpgBothSystem = text;
						if (combo[0] && combo[1] && !episode && memoryBudget == 0 && rating == org.cote.accountmanager.olio.llm.ESRBEnumType.AO && "rpg".equals(n) && "assistant".equals(role)) rpgBothAssistant = text;
					}
				}
			}
		}
		}
		}
		/// Control: with both characters the same switches DO bring that promptConfig text in, so the absent-side checks
		/// above are looking at text that really appears.
		final String sysText = rpgBothSystem;
		final String asstText = rpgBothAssistant;
		assertTrue("control: rpg system prompt with both characters carries user-naming promptConfig text (${nlp})",
			usrFrags.stream().anyMatch(fr -> sysText.contains(fr)));
		assertTrue("control: rpg assistant intro with both characters carries user-naming promptConfig text (${nlpWarn})",
			usrFrags.stream().anyMatch(fr -> asstText.contains(fr)));
		assertTrue("control: the user character is named", sysText.contains("Ashby"));
	}
	/// rpg's RULES block must keep "1) Always stay in character" for a session where the LLM plays a character, with or
	/// without a user character, while the episode rule (which names both characters) stays behind both. With the
	/// censor warning blank (rating E) the block must not collapse to a bare header for those sessions. And the header
	/// itself appears only when a rule follows it (Stephen, G3 hand-back 2026-12-30): episodeRule / soloRule need a system
	/// character, the censor line needs rating AO or RC, so no system character at rating E means no "RULES:" at all.
	/// The "6) Format your response…" rule carries the same gate (Stephen, G4 hand-back 2026-12-31): it appears exactly
	/// when the RULES block does, once, after the header.
	@Test
	public void rpgRulesKeepStayInCharacterPerPresence() throws Exception {
		final String formatRule = "6) Format your response";
		Fixture f = fixture("W0 Rpg Rules");
		BaseRecord t = ChatUtil.loadPromptTemplateTemplate("rpg");
		assertNotNull(t);
		boolean[][] combos = { { false, false }, { true, false }, { false, true }, { true, true } };
		for (boolean[] combo : combos) {
			BaseRecord c = f.with(combo[0], combo[1]);
			c.set("rating", org.cote.accountmanager.olio.llm.ESRBEnumType.E);
			c.setValue("episodes", new java.util.ArrayList<>());
			String text = PromptTemplateComposer.compose(t, f.pcfg, c, "system");
			String where = "rpg/system system=" + combo[0] + " user=" + combo[1];
			if (combo[0]) {
				assertTrue(where + ": RULES header\n" + text, text.contains("RULES:"));
				assertTrue(where + ": stay-in-character rule\n" + text, text.contains("1) Always stay in character"));
				assertTrue(where + ": the rule follows the header\n" + text, text.indexOf("1) Always stay in character") > text.indexOf("RULES:"));
				assertEquals(where + ": exactly one stay-in-character rule\n" + text, text.indexOf("1) Always stay in character"), text.lastIndexOf("1) Always stay in character"));
				assertTrue(where + ": format rule follows the header\n" + text, text.indexOf(formatRule) > text.indexOf("RULES:"));
				assertEquals(where + ": format rule once\n" + text, text.indexOf(formatRule), text.lastIndexOf(formatRule));
			}
			else {
				assertFalse(where + ": no character to stay in\n" + text, text.contains("Always stay in character"));
				assertFalse(where + ": no bare RULES header when no rule follows it\n" + text, text.contains("RULES:"));
				assertFalse(where + ": no format rule without the RULES block\n" + text, text.contains(formatRule));
			}
		}
		/// No system character, AO or RC: the header is followed by the censor warning, once.
		String censorHead = PromptUtil.composeTemplate(f.pcfg.get("systemCensorWarning")).trim();
		censorHead = censorHead.substring(0, Math.min(40, censorHead.length()));
		assertTrue("fixture promptConfig has a censor warning", censorHead.length() > 0);
		for (org.cote.accountmanager.olio.llm.ESRBEnumType r : new org.cote.accountmanager.olio.llm.ESRBEnumType[] { org.cote.accountmanager.olio.llm.ESRBEnumType.AO, org.cote.accountmanager.olio.llm.ESRBEnumType.RC }) {
			for (boolean user : new boolean[] { false, true }) {
				BaseRecord c = f.with(false, user);
				c.set("rating", r);
				c.setValue("episodes", new java.util.ArrayList<>());
				String text = PromptTemplateComposer.compose(t, f.pcfg, c, "system");
				String where = "rpg/system system=false user=" + user + " rating=" + r;
				int hdr = text.indexOf("RULES:");
				assertTrue(where + ": RULES header when the censor line follows\n" + text, hdr >= 0);
				assertEquals(where + ": one RULES header\n" + text, hdr, text.lastIndexOf("RULES:"));
				int cen = text.indexOf(censorHead);
				assertTrue(where + ": censor warning follows the header\n" + text, cen > hdr);
				assertEquals(where + ": censor warning once\n" + text, cen, text.lastIndexOf(censorHead));
				assertTrue(where + ": format rule follows the header\n" + text, text.indexOf(formatRule) > hdr);
				assertEquals(where + ": format rule once\n" + text, text.indexOf(formatRule), text.lastIndexOf(formatRule));
			}
		}
		/// AO, both characters: G2 order is header, numbered rule, then the censor warning.
		BaseRecord c = f.with(true, true);
		c.set("rating", org.cote.accountmanager.olio.llm.ESRBEnumType.AO);
		c.setValue("episodes", new java.util.ArrayList<>());
		String text = PromptTemplateComposer.compose(t, f.pcfg, c, "system");
		String censor = PromptUtil.composeTemplate(f.pcfg.get("systemCensorWarning")).trim();
		int rule = text.indexOf("1) Always stay in character");
		assertTrue("AO pair: rule present\n" + text, rule > 0);
		assertTrue("AO pair: censor text present\n" + text, censor.length() > 0 && text.contains(censor.substring(0, Math.min(40, censor.length()))));
		assertTrue("AO pair: censor warning comes after the numbered rule\n" + text, text.indexOf(censor.substring(0, Math.min(40, censor.length()))) > rule);
	}

	/// The system censor warning appears exactly once per shipped chat template at AO, whoever is present (Stephen, G3
	/// hand-back 2026-12-30). openChat's intro carries ${censorWarn} unconditioned, so its pair rules select every default
	/// ${dynamicRules} part except censor; memoryChat carries censor only through its rules sections; rpg only through its
	/// censor section; sms has no censor warning at all.
	@Test
	public void censorWarningAppearsOncePerTemplate() throws Exception {
		Fixture f = fixture("W0 Censor Once");
		String censorHead = PromptUtil.composeTemplate(f.pcfg.get("systemCensorWarning")).trim();
		censorHead = censorHead.substring(0, Math.min(40, censorHead.length()));
		assertTrue("fixture promptConfig has a censor warning", censorHead.length() > 0);
		java.util.Map<String, Integer> expected = new java.util.LinkedHashMap<>();
		expected.put("openChat", 1);
		expected.put("memoryChat", 1);
		expected.put("rpg", 1);
		expected.put("sms", 0);
		boolean[][] combos = { { false, false }, { true, false }, { false, true }, { true, true } };
		for (java.util.Map.Entry<String, Integer> e : expected.entrySet()) {
			BaseRecord t = ChatUtil.loadPromptTemplateTemplate(e.getKey());
			assertNotNull(e.getKey(), t);
			for (boolean[] combo : combos) {
				BaseRecord c = f.with(combo[0], combo[1]);
				c.set("rating", org.cote.accountmanager.olio.llm.ESRBEnumType.AO);
				c.setValue("episodes", new java.util.ArrayList<>());
				String text = PromptTemplateComposer.compose(t, f.pcfg, c, "system");
				int n = 0;
				for (int i = text.indexOf(censorHead); i >= 0; i = text.indexOf(censorHead, i + 1)) n++;
				assertEquals(e.getKey() + "/system system=" + combo[0] + " user=" + combo[1] + " AO: censor warning count\n" + text, (int) e.getValue(), n);
			}
		}
		/// openChat with both characters still carries every other default part, numbered without a gap.
		BaseRecord oc = ChatUtil.loadPromptTemplateTemplate("openChat");
		BaseRecord both = f.with(true, true);
		both.set("rating", org.cote.accountmanager.olio.llm.ESRBEnumType.AO);
		both.setValue("episodes", new java.util.ArrayList<>());
		String sBoth = PromptTemplateComposer.composeSystem(oc, f.pcfg, both);
		assertTrue("openChat pair: rule 1 is stay-in-character\n" + sBoth, sBoth.contains("1. Always stay in character."));
		assertTrue("openChat pair: rule 2 is the response rules (censor no longer takes a number)\n" + sBoth, sBoth.contains("2. Create a response for Wren"));
	}

}
