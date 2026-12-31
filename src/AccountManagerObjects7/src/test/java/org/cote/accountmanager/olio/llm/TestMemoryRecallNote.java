package org.cote.accountmanager.olio.llm;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.LoggerContext;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Configuration;
import org.apache.logging.log4j.core.config.LoggerConfig;
import org.cote.accountmanager.io.IOSystem;
import org.cote.accountmanager.io.ParameterList;
import org.cote.accountmanager.objects.tests.BaseTest;
import org.cote.accountmanager.objects.tests.olio.OlioTestUtil;
import org.cote.accountmanager.olio.OlioUtil;
import org.cote.accountmanager.olio.schema.OlioModelNames;
import org.cote.accountmanager.record.BaseRecord;
import org.cote.accountmanager.schema.FieldNames;
import org.cote.accountmanager.schema.type.MemoryTypeEnumType;
import org.cote.accountmanager.util.MemoryUtil;
import org.junit.Test;

/// 2026-12-26: memories recalled by similarity to the latest user message (retrieval Layer 3) go into a
/// wire-only system note just before that message, not into the system prompt
/// (memory.recall memoryRecallInSystemPrompt=false, the default; a chatConfig field before the Chat Workflow). The system prompt keeps the pair/character
/// memories and stays stable across turns.
///
///  a  MemoryFormatter.asRecallNote shape.
///  b  Chat.insertBeforeLastUser placement.
///  c  LIVE (real DB, real embeddings, real LLM on the resolved route; read the [LLM-GATE] line): 8 filler
///     memories fill the pair/character layers, a 9th "ledger" memory is reachable only by similarity to the
///     user's message. Default mode: the note is injected on the wire, the system prompt does not carry the
///     ledger memory, the stored session carries no note, and the model's reply uses the ledger memory.
///  d  LIVE, memoryRecallInSystemPrompt=true: the ledger memory is in the system prompt and no note is injected.
/// Fresh non-admin user per run so the similarity search only sees this run's memories.
public class TestMemoryRecallNote extends BaseTest {
	public static final Logger logger = LogManager.getLogger(TestMemoryRecallNote.class);

	private static final String LEDGER =
		"Senna told Stephen the lighthouse keeper's ledger was forged, and that the real ledger is buried "
		+ "under the third flagstone of the chapel floor, wrapped in oilcloth.";
	private static final String[] FILLERS = {
		"Stephen prefers his tea black and strong in the mornings.",
		"Senna grew up on a goat farm two valleys north of the harbor.",
		"The harbor market closes early on rainy Thursdays.",
		"Stephen once broke his left wrist falling from a hayloft.",
		"Senna plays a battered fiddle when she cannot sleep.",
		"Their rented cottage has a leaking roof over the pantry.",
		"Stephen owes the blacksmith eleven silver for a new hinge.",
		"Senna dislikes the smell of tar from the boatyard."
	};
	private static final String QUESTION =
		"Senna, remind me: where did you say the real lighthouse keeper's ledger is buried?";

	private static final class LogCapture implements AutoCloseable {
		private final List<String> messages = new CopyOnWriteArrayList<>();
		private final List<LoggerConfig> targets = new ArrayList<>();
		private final AbstractAppender appender;
		private final String tag;

		LogCapture(String tag) {
			this.tag = tag;
			LoggerContext ctx = (LoggerContext) LogManager.getContext(false);
			Configuration cfg = ctx.getConfiguration();
			appender = new AbstractAppender(tag, null, null, true, null) {
				@Override
				public void append(LogEvent event) {
					messages.add(event.getMessage().getFormattedMessage());
				}
			};
			appender.start();
			LoggerConfig root = cfg.getRootLogger();
			LoggerConfig chatCfg = cfg.getLoggerConfig(Chat.class.getName());
			targets.add(root);
			if (chatCfg != null && chatCfg != root) targets.add(chatCfg);
			for (LoggerConfig lc : targets) lc.addAppender(appender, Level.INFO, null);
		}

		List<String> matching(String needle) {
			List<String> out = new ArrayList<>();
			for (String m : messages) if (m.contains(needle)) out.add(m);
			return out;
		}

		@Override
		public void close() {
			for (LoggerConfig lc : targets) lc.removeAppender(tag);
			appender.stop();
		}
	}

	private static OpenAIMessage om(String role, String content) {
		OpenAIMessage m = new OpenAIMessage();
		m.setRole(role);
		m.setContent(content);
		return m;
	}

	@Test
	public void a_recallNoteFormat() {
		assertEquals("", MemoryFormatter.asRecallNote(null));
		assertEquals("", MemoryFormatter.asRecallNote(new ArrayList<>()));
		assertEquals("", MemoryFormatter.asRecallNote(Arrays.asList(new MemoryFormatter.MemoryDraft("FACT", " ", "", 5))));
		String cut = LEDGER.substring(0, 100) + "...";
		String note = MemoryFormatter.asRecallNote(Arrays.asList(
			new MemoryFormatter.MemoryDraft("FACT", cut, LEDGER, 9),
			null,
			new MemoryFormatter.MemoryDraft("EMOTION", "only a summary", null, 5)));
		assertTrue(note, note.startsWith(MemoryFormatter.RECALL_NOTE_HEADER + "\n"));
		assertTrue("full content, not the cut summary: " + note, note.contains("- " + LEDGER + "\n"));
		assertFalse(note, note.contains(cut));
		assertTrue("summary fallback: " + note, note.contains("- only a summary\n"));
	}

	@Test
	public void b_insertBeforeLastUser() {
		List<OpenAIMessage> msgs = new ArrayList<>(Arrays.asList(
			om("system", "sys"), om("user", "u1"), om("assistant", "a1"), om("user", "u2")));
		assertEquals(3, Chat.insertBeforeLastUser(msgs, Chat.systemRole, "NOTE"));
		assertEquals(5, msgs.size());
		assertEquals("system", msgs.get(3).getRole());
		assertEquals("NOTE", msgs.get(3).getContent());
		assertEquals("conversation still ends on the user turn", "u2", msgs.get(4).getContent());

		List<OpenAIMessage> none = new ArrayList<>(Arrays.asList(om("system", "sys"), om("assistant", "a")));
		assertEquals(-1, Chat.insertBeforeLastUser(none, Chat.systemRole, "NOTE"));
		assertEquals(2, none.size());
		assertEquals(-1, Chat.insertBeforeLastUser(msgs, Chat.systemRole, ""));
		assertEquals(-1, Chat.insertBeforeLastUser(null, Chat.systemRole, "NOTE"));
	}

	@Test
	public void c_live_recallNoteOnWire_notInSystemPrompt() throws Exception {
		runLive(false);
	}

	@Test
	public void d_live_recallInSystemPrompt_whenConfigured() throws Exception {
		runLive(true);
	}

	/// Two users in one organization, near-identical memory text. The vector SQL is org-scoped only, so this is
	/// the case where another user's memory would be found; each hit is read through AccessPoint as the caller
	/// and must be dropped when it is not the caller's.
	@Test
	public void e_searchMemories_returnsOnlyReadableMemories() throws Exception {
		String sfx = UUID.randomUUID().toString().substring(0, 8);
		BaseRecord owner = getCreateUser("memSrchA" + sfx);
		BaseRecord other = getCreateUser("memSrchB" + sfx);
		assertNotNull(owner);
		assertNotNull(other);
		assertEquals("same organization", (long) owner.get(FieldNames.FIELD_ORGANIZATION_ID), (long) other.get(FieldNames.FIELD_ORGANIZATION_ID));

		BaseRecord oSys = makePerson(owner, "Senna");
		BaseRecord oUsr = makePerson(owner, "Stephen");
		BaseRecord xSys = makePerson(other, "Senna");
		BaseRecord xUsr = makePerson(other, "Stephen");
		BaseRecord mine = MemoryUtil.createMemory(owner, LEDGER, "ledger (owner)", MemoryTypeEnumType.FACT, 9, null, "srch-" + sfx, oSys, oUsr);
		BaseRecord theirs = MemoryUtil.createMemory(other, LEDGER + " Only the other user knows this.", "ledger (other)", MemoryTypeEnumType.FACT, 9, null, "srch-" + sfx, xSys, xUsr);
		assertNotNull(mine);
		assertNotNull(theirs);
		long mineId = mine.get(FieldNames.FIELD_ID);
		long theirsId = theirs.get(FieldNames.FIELD_ID);

		List<BaseRecord> found = MemoryUtil.searchMemories(owner, QUESTION, 10, 0.6);
		List<Long> ids = new ArrayList<>();
		for (BaseRecord m : found) {
			assertEquals("results are memory records", "tool.memory", m.getSchema());
			ids.add((long) m.get(FieldNames.FIELD_ID));
		}
		logger.info("[MEM-SEARCH-TEST] owner found ids=" + ids + " mine=" + mineId + " theirs=" + theirsId);
		assertTrue("the caller's own matching memory must be found", ids.contains(mineId));
		assertFalse("another user's memory must never be returned", ids.contains(theirsId));
		BaseRecord m0 = found.get(ids.indexOf(mineId));
		assertEquals(LEDGER, m0.get("content"));

		List<BaseRecord> byPerson = MemoryUtil.searchMemoriesByPersonAndQuery(owner, QUESTION, oSys.get(FieldNames.FIELD_ID), 5, 0.6);
		assertTrue("person filter must keep the caller's memory: " + byPerson.size(),
			byPerson.stream().anyMatch(m -> (long) m.get(FieldNames.FIELD_ID) == mineId));

		List<BaseRecord> otherFound = MemoryUtil.searchMemories(other, QUESTION, 10, 0.6);
		assertTrue("the other user still finds their own", otherFound.stream().anyMatch(m -> (long) m.get(FieldNames.FIELD_ID) == theirsId));
		assertFalse("and never the owner's", otherFound.stream().anyMatch(m -> (long) m.get(FieldNames.FIELD_ID) == mineId));
	}

	private BaseRecord makePerson(BaseRecord user, String first) throws Exception {
		ParameterList plist = ParameterList.newParameterList(FieldNames.FIELD_PATH, "~/Characters");
		plist.parameter(FieldNames.FIELD_NAME, first);
		BaseRecord p = IOSystem.getActiveContext().getFactory().newInstance(OlioModelNames.MODEL_CHAR_PERSON, user, null, plist);
		p.set(FieldNames.FIELD_FIRST_NAME, first);
		BaseRecord created = IOSystem.getActiveContext().getAccessPoint().create(user, p);
		assertNotNull("create person " + first, created);
		return created;
	}

	private void runLive(boolean inSystem) throws Exception {
		String sfx = UUID.randomUUID().toString().substring(0, 8);
		BaseRecord user = getCreateUser("memRecall" + sfx);
		assertNotNull(user);
		logger.info("[MEM-RECALL-TEST] inSystem=" + inSystem + " route=" + testProperties.getProperty(OlioTestUtil.PROP_ROUTE)
			+ " dialect=" + testProperties.getProperty(OlioTestUtil.PROP_CONNECTION_DIALECT));

		/// System character first, so it is person1 (lower id) on every memory.
		BaseRecord sys = makePerson(user, "Senna");
		BaseRecord usr = makePerson(user, "Stephen");
		for (String f : FILLERS) {
			assertNotNull("filler memory", MemoryUtil.createMemory(user, f, f, MemoryTypeEnumType.FACT, 3,
				"am7://test/recall/" + sfx, "recall-" + sfx, sys, usr));
		}
		/// Beyond the pair/character layers' limit (memoryBudget 200 => 4 per layer). Those layers select importance DESC,
		/// id DESC (KI-117), so the ledger is reachable only by similarity because it is LESS important than the eight
		/// fillers (2 < 3), not because it was created last. 2, not the tool.memory default 5: tried 2026-12-31, at 5 the
		/// ledger outranks the fillers, takes a pair-layer slot, and c_ fails "ledger memory must NOT be in the system prompt".
		assertNotNull("ledger memory", MemoryUtil.createMemory(user, LEDGER, LEDGER.substring(0, 100) + "...",
			MemoryTypeEnumType.FACT, 2, "am7://test/recall/" + sfx, "recall-" + sfx, sys, usr));

		BaseRecord cfg = OlioTestUtil.getOllamaOpenAIConfig(user, "Recall Cfg " + sfx, testProperties);
		assertNotNull("chatConfig could not be created on the resolved route", cfg);
		BaseRecord conn = cfg.get("connection");
		assertNotNull(OlioTestUtil.reconcileConnection(user, conn, OlioTestUtil.ConnectionTarget.fromProperties(testProperties, 600)));
		cfg = OlioUtil.getFullRecord(cfg, false);
		assertNotNull("full chatConfig could not be read", cfg);
		cfg.set("assist", false);
		cfg.set("prune", false);
		cfg.set("keyframeEvery", 0);
		cfg.set("autoTitle", false);
		cfg.set("systemCharacter", sys);
		cfg.set("userCharacter", usr);
		BaseRecord opts = cfg.get("chatOptions");
		if (opts != null) {
			opts.set("think", false);
		}

		BaseRecord tmpl = ChatUtil.loadPromptTemplateTemplate("memoryChat");
		assertNotNull(tmpl);
		Chat chat = new Chat(user, cfg, null, tmpl);
		/// memory.extract / memory.recall step params (Chat Workflow; were chatConfig fields). A DIRECT continueChat runs
		/// the standard workflow with the Chat's own params.
		chat.getMemoryParams().setExtractEnabled(false);
		chat.getMemoryParams().set(ChatMemoryParams.P_BUDGET, 200);
		chat.getMemoryParams().set(ChatMemoryParams.P_INJECTION_STYLE, "systemSection");
		chat.getMemoryParams().set(ChatMemoryParams.P_RECALL_IN_SYSTEM, inSystem);
		/// In-memory request: no persisted chatRequest to save or tag.
		chat.setPersistSession(false);
		OpenAIRequest req = chat.getChatPrompt();
		assertNotNull("chat prompt", req);
		req.setStream(false);

		try (LogCapture cap = new LogCapture("memRecallCap" + sfx)) {
			chat.continueChat(req, QUESTION);

			String sysPrompt = chat.getLlmSystemPrompt();
			assertNotNull(sysPrompt);
			logger.info("[MEM-RECALL-TEST] system prompt:\n" + sysPrompt);
			for (String l : cap.matching("Recalled ")) logger.info("[MEM-RECALL-TEST] " + l);
			for (String l : cap.matching("retrieveRelevantMemories: semanticMemories")) logger.info("[MEM-RECALL-TEST] " + l);
			assertTrue("filler memories must be in the system prompt", Arrays.stream(FILLERS).anyMatch(sysPrompt::contains));

			List<String> injected = cap.matching("[MEM-RECALL] note injected");
			if (inSystem) {
				assertTrue("memoryRecallInSystemPrompt=true: ledger memory must be in the system prompt", sysPrompt.contains(LEDGER));
				assertTrue("memoryRecallInSystemPrompt=true: no wire note: " + injected, injected.isEmpty());
			} else {
				assertFalse("ledger memory must NOT be in the system prompt", sysPrompt.contains(LEDGER));
				assertEquals("the recall note must be injected exactly once: " + injected, 1, injected.size());
			}

			List<OpenAIMessage> stored = req.getMessages();
			for (OpenAIMessage m : stored) {
				String c = m.getContent();
				assertFalse("the stored session must not carry the note", c != null && c.contains(MemoryFormatter.RECALL_NOTE_HEADER));
			}
			OpenAIMessage last = stored.get(stored.size() - 1);
			assertEquals("assistant", last.getRole());
			String reply = MultiAspectMemoryParser.stripThink(last.getContent() == null ? "" : last.getContent());
			logger.info("[MEM-RECALL-TEST] reply: " + reply);
			String lc = reply.toLowerCase();
			assertTrue("the reply must use the recalled ledger memory (flagstone/chapel): " + reply,
				lc.contains("flagstone") || lc.contains("chapel"));
		}
	}
}
