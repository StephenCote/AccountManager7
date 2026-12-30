package org.cote.accountmanager.olio.llm;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.cote.accountmanager.io.IOSystem;
import org.cote.accountmanager.io.ParameterList;
import org.cote.accountmanager.objects.tests.BaseTest;
import org.cote.accountmanager.objects.tests.olio.OlioTestUtil;
import org.cote.accountmanager.olio.OlioUtil;
import org.cote.accountmanager.olio.schema.OlioModelNames;
import org.cote.accountmanager.record.BaseRecord;
import org.cote.accountmanager.schema.FieldNames;
import org.cote.accountmanager.schema.type.ConnectionDialectEnumType;
import org.cote.accountmanager.util.VectorUtil.ChunkEnumType;
import org.junit.AfterClass;
import org.junit.Before;
import org.junit.Test;

/// KI-112: the chat-history citations for an attached character must come only from conversations the requesting
/// user may read, and only from conversations that involve that character.
///
/// Two users of one organization. User B has a conversation with character X (owned by A, so A can attach it).
/// User A has one conversation with X and one with a different character Y. All three conversations' history
/// chunks say nearly the same thing, so a raw similarity search ranks every one of them above the 0.6 threshold.
/// A then attaches X as context and asks about it. Expected: A's own X conversation is cited; B's conversation
/// (which A cannot read) and A's Y conversation (which is not about X) are not.
///
/// The history rows are written exactly the way Chat.createNarrativeVector writes them (the
/// olio.llm.vectorChatHistoryList factory, then the writer), with the session's request record as the vector
/// reference. No LLM call is made; the embeddings come from the configured embedding server.
public class TestChatHistoryCitationAuthz extends BaseTest {

	public static final Logger logger = LogManager.getLogger(TestChatHistoryCitationAuthz.class);
	private static final String SET = "ki112";
	private static final String HISTORY = "The lighthouse keeper hid the brass key inside the red boot beside the north stairs before the storm.";
	private static final String QUESTION = "Where did the lighthouse keeper hide the brass key before the storm?";

	@Before
	public void setupEmulator() throws Exception {
		Path root = Paths.get(System.getProperty("basedir", System.getProperty("user.dir")), "target", "ki112-emu").toAbsolutePath().normalize();
		Files.createDirectories(root.resolve(SET));
		LlmEmulator.configure(root.toString(), null, false);
	}

	@AfterClass
	public static void teardownEmulator() {
		LlmEmulator.configure(null, null);
	}

	private static BaseRecord person(BaseRecord owner, String first) throws Exception {
		ParameterList plist = ParameterList.newParameterList(FieldNames.FIELD_PATH, "~/Characters");
		plist.parameter(FieldNames.FIELD_NAME, first);
		BaseRecord p = IOSystem.getActiveContext().getFactory().newInstance(OlioModelNames.MODEL_CHAR_PERSON, owner, null, plist);
		p.set(FieldNames.FIELD_FIRST_NAME, first);
		p.set(FieldNames.FIELD_GENDER, "female");
		BaseRecord created = IOSystem.getActiveContext().getAccessPoint().create(owner, p);
		assertNotNull("create person " + first, created);
		return created;
	}

	/// An EMULATOR chatConfig plus a session on it; returns the stored chatRequest record.
	private static BaseRecord session(BaseRecord owner, String name) throws Exception {
		OlioTestUtil.ConnectionTarget target = new OlioTestUtil.ConnectionTarget("emulator://" + SET, null, ConnectionDialectEnumType.EMULATOR, null, 60);
		BaseRecord cfg = OlioTestUtil.getCreateChatConfig(owner, "KI112 " + name, target, "ki112-model", 60, false);
		assertNotNull("chatConfig " + name, cfg);
		BaseRecord pcfg = OlioTestUtil.getPromptConfig(owner, "KI112 Prompt " + name);
		BaseRecord creq = ChatUtil.getCreateChatRequest(owner, "KI112 Session " + name, OlioUtil.getFullRecord(cfg, false), pcfg, null);
		assertNotNull("chatRequest " + name, creq);
		return creq;
	}

	/// The session's request record (what Chat.createNarrativeVector uses as the vector reference).
	private static OpenAIRequest sessionRequest(BaseRecord owner, BaseRecord chatReq) {
		OpenAIRequest oreq = ChatUtil.getOpenAIRequest(owner, new ChatRequest(chatReq));
		assertNotNull("session request", oreq);
		assertNotNull("session request id", oreq.get(FieldNames.FIELD_ID));
		return oreq;
	}

	/// Write one conversation's history chunk as `owner`, tagged with the conversation's character pair.
	private static void history(BaseRecord owner, OpenAIRequest source, BaseRecord sysChar, BaseRecord usrChar, String content) throws Exception {
		ParameterList plist = ParameterList.newParameterList(FieldNames.FIELD_VECTOR_REFERENCE, source);
		plist.parameter(FieldNames.FIELD_CHUNK, ChunkEnumType.WORD);
		plist.parameter(FieldNames.FIELD_CHUNK_COUNT, 1000);
		plist.parameter("content", content);
		plist.parameter("systemCharacter", sysChar);
		plist.parameter("userCharacter", usrChar);
		BaseRecord vlist = IOSystem.getActiveContext().getFactory().newInstance(OlioModelNames.MODEL_VECTOR_CHAT_HISTORY_LIST, owner, null, plist);
		List<BaseRecord> vects = vlist.get(FieldNames.FIELD_VECTORS);
		assertTrue("history chunks for " + content.substring(0, 12), vects.size() > 0);
		IOSystem.getActiveContext().getWriter().write(vects.toArray(new BaseRecord[0]));
	}

	private static String ref(BaseRecord rec) {
		return "{\"schema\":\"" + rec.getSchema() + "\",\"objectId\":\"" + rec.get(FieldNames.FIELD_OBJECT_ID) + "\"}";
	}

	@Test
	public void attachedCharacterHistoryIsOwnReadableAndAboutThatCharacter() throws Exception {
		String sfx = UUID.randomUUID().toString().replace("-", "").substring(0, 8);
		BaseRecord userA = getCreateUser("ki112a" + sfx);
		BaseRecord userB = getCreateUser("ki112b" + sfx);
		assertNotNull("user A", userA);
		assertNotNull("user B", userB);

		BaseRecord charX = person(userA, "Ardent" + sfx);
		BaseRecord charY = person(userA, "Briar" + sfx);
		BaseRecord partnerA = person(userA, "Corin" + sfx);
		BaseRecord partnerB = person(userB, "Dace" + sfx);

		String markA = "KIA" + sfx;
		String markB = "KIB" + sfx;
		String markY = "KIY" + sfx;

		/// B's conversation with X: B's own session, so A cannot read it.
		OpenAIRequest srcB = sessionRequest(userB, session(userB, "B " + sfx));
		history(userB, srcB, charX, partnerB, markB + " " + HISTORY);

		/// A's conversation with X, and A's conversation with Y.
		OpenAIRequest srcAX = sessionRequest(userA, session(userA, "AX " + sfx));
		history(userA, srcAX, charX, partnerA, markA + " " + HISTORY);
		OpenAIRequest srcAY = sessionRequest(userA, session(userA, "AY " + sfx));
		history(userA, srcAY, charY, partnerA, markY + " " + HISTORY);

		/// A's current session, with X attached as context.
		BaseRecord current = session(userA, "current " + sfx);
		ChatRequest creq = new ChatRequest(current);
		creq.setValue("contextRefs", new ArrayList<>(Arrays.asList(ref(charX))));
		creq.setMessage(QUESTION);
		OpenAIRequest oreq = sessionRequest(userA, current);

		List<String> cits = ChatUtil.getDataCitations(userA, oreq, creq);
		String all = String.join("\n", cits);
		logger.info("[KI-112] " + cits.size() + " citation block(s); A-own=" + all.contains(markA) + " B=" + all.contains(markB) + " A-other-character=" + all.contains(markY));

		assertTrue("A's own conversation with the attached character must be cited", all.contains(markA));
		assertFalse("B's conversation (not readable by A) must not be cited", all.contains(markB));
		assertFalse("A's conversation with a different character must not be cited for the attached character", all.contains(markY));
	}
}
