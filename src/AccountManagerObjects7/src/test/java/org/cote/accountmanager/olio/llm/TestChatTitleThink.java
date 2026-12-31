package org.cote.accountmanager.olio.llm;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.LoggerContext;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Configuration;
import org.apache.logging.log4j.core.config.LoggerConfig;
import org.cote.accountmanager.objects.tests.BaseTest;
import org.cote.accountmanager.objects.tests.olio.OlioTestUtil;
import org.cote.accountmanager.olio.schema.OlioModelNames;
import org.cote.accountmanager.record.BaseRecord;
import org.cote.accountmanager.record.RecordFactory;
import org.junit.Test;

/// 2026-12-28: auto-title on a thinking model produced titles like "<think>The conversation seems to be about…"
/// (am72db chatRequest 156 and 9). Three causes, each pinned here:
///   1. the title LLM's reply was parsed by first line, so an inline <think> block became the title;
///   2. the title request inherited the chat's think option, and its 200-token cap left the block unclosed;
///   3. the assistant turn quoted into the title prompt was its first 200 chars — all reasoning.
/// Plus: an already-polluted title counts as missing, so the next exchange replaces it.
public class TestChatTitleThink extends BaseTest {
	public static final Logger logger = LogManager.getLogger(TestChatTitleThink.class);

	@Test
	public void a_parseStripsReasoning() {
		String[] r = Chat.parseTitleAndIcon("<think>Okay, let's break this down. The user asked about a table.</think>\nGrief Stages Table\npsychology");
		assertEquals("Grief Stages Table", r[0]);
		assertEquals("psychology", r[1]);

		/// Unclosed (cut off by the token cap): nothing usable, so null and the caller retries or falls back.
		r = Chat.parseTitleAndIcon("<think>The conversation seems to be about a book/story called");
		assertNull("unclosed reasoning must not become a title", r[0]);

		/// Orphan close tag (the opening tag went to a separate `thinking` field).
		r = Chat.parseTitleAndIcon("reasoning text\n</think>\n\nTitle: \"Journey Through Time\"\nIcon: menu_book");
		assertEquals("Journey Through Time", r[0]);
		assertEquals("menu_book", r[1]);

		/// The cases the old copied-in parser tests covered, now through the real method.
		r = Chat.parseTitleAndIcon("```\nExploring Medieval Defenses\nbook\n```");
		assertEquals("Exploring Medieval Defenses", r[0]);
		assertEquals("book", r[1]);
		r = Chat.parseTitleAndIcon("A Brief Chat About Weather");
		assertEquals("A Brief Chat About Weather", r[0]);
		assertNull(r[1]);
		r = Chat.parseTitleAndIcon("Some Title\nnot_a_real_icon_name");
		assertEquals("chat", r[1]);
	}

	@Test
	public void b_pollutedTitlesAreNotUsable() {
		/// The two titles actually stored in am72db.
		assertFalse(Chat.isUsableTitle("<think>The conversation seems to be about a book/story calle"));
		assertFalse(Chat.isUsableTitle("<think>Okay, let's break this down. The user asked about a t"));
		assertFalse(Chat.isUsableTitle("</think> Leftover"));
		assertFalse(Chat.isUsableTitle(null));
		assertFalse(Chat.isUsableTitle("   "));
		assertTrue(Chat.isUsableTitle("Five Stages of Grief"));
		assertTrue("a less-than sign alone is fine", Chat.isUsableTitle("x < y: Inequalities"));
	}

	/// Live, on a thinking model with think ON for the chat: the stored assistant turn carries <think>, and the
	/// generated title must be a real title — not reasoning, and not the fallback derived from the user message
	/// (which would mean the LLM path failed and only the guard saved it).
	@Test
	public void c_liveTitleOnThinkingModel() throws Exception {
		String dialect = testProperties.getProperty(OlioTestUtil.PROP_CONNECTION_DIALECT);
		String route = testProperties.getProperty(OlioTestUtil.PROP_ROUTE);
		logger.info("[TITLE-THINK-TEST] route=" + route + " dialect=" + dialect);
		assumeTrue("needs a native OLLAMA dialect route (got " + dialect + ")", "OLLAMA".equalsIgnoreCase(dialect));

		BaseRecord user = getCreateUser("titleThinkUser");
		assertNotNull(user);
		BaseRecord cfg = OlioTestUtil.getOllamaOpenAIConfig(user, "Title Think Cfg", testProperties);
		assertNotNull("chatConfig could not be created on the resolved route", cfg);
		BaseRecord conn = cfg.get("connection");
		assertNotNull(OlioTestUtil.reconcileConnection(user, conn, OlioTestUtil.ConnectionTarget.fromProperties(testProperties, 600)));
		BaseRecord pcfg = OlioTestUtil.getPromptConfig(user, "Title Think Prompt");
		assertNotNull(pcfg);

		cfg = org.cote.accountmanager.olio.OlioUtil.getFullRecord(cfg, false);
		assertNotNull(cfg);
		BaseRecord opts = cfg.get("chatOptions");
		if (opts == null) {
			opts = RecordFactory.newInstance(OlioModelNames.MODEL_CHAT_OPTIONS);
			cfg.set("chatOptions", opts);
		}
		opts.set("think", true);
		opts.set("max_tokens", 2048);
		cfg.set("prune", false);
		cfg.set("keyframeEvery", 0);
		cfg.set("autoTitle", false);
		cfg.set("assist", false);
		/// Titles use the secondary analyzeModel: give it a different installed model than the main one.
		String mainModel = cfg.get("model");
		String analyzeModel = testProperties.getProperty("test.llm.pb.model");
		assumeTrue("needs a second model distinct from the main one", analyzeModel != null && !analyzeModel.equals(mainModel));
		cfg.set("analyzeModel", analyzeModel);

		Chat chat = new Chat(user, cfg, pcfg);
		/// Memory extraction is a workflow step setting now (was chatConfig.extractMemories=false).
		chat.getMemoryParams().setExtractEnabled(false);
		assertEquals(analyzeModel, chat.resolveAnalyzeModel("unused"));
		OpenAIRequest req = chat.newRequest(chat.getModel());
		req.setStream(false);
		chat.newMessage(req, "Make a short table of the five stages of grief with one example each.", Chat.userRole);
		OpenAIResponse r1 = chat.chat(req);
		assertNotNull("turn 1 returned null", r1);
		chat.handleResponse(req, r1, false);
		String a1 = req.getMessages().get(req.getMessages().size() - 1).getContent();
		assertTrue("precondition: the stored assistant turn must carry <think> reasoning (model " + chat.getModel() + ")",
			a1 != null && a1.contains("<think>"));

		String[] t;
		List<String> modelLines;
		try (LogCapture cap = new LogCapture("titleModelCap")) {
			t = chat.generateChatTitleAndIcon(req);
			modelLines = cap.matching("generateTitleAndIcon: model=");
		}
		logger.info("[TITLE-THINK-TEST] title='" + t[0] + "' icon='" + t[1] + "' " + modelLines);
		assertEquals("the title request must go to analyzeModel: " + modelLines,
			List.of("generateTitleAndIcon: model=" + analyzeModel), modelLines);
		assertNotNull(t[0]);
		assertTrue("title must not carry reasoning: " + t[0], Chat.isUsableTitle(t[0]));
		assertFalse("title must not contain a tag: " + t[0], t[0].contains("<"));
		assertNotEquals("title came from the fallback, so the LLM path failed", chat.deriveFallbackTitle(req), t[0]);
		assertTrue(t[0].length() <= 60);

		/// Blank analyzeModel falls back to the config's main model.
		cfg.set("analyzeModel", "");
		assertEquals(mainModel, new Chat(user, cfg, pcfg).resolveAnalyzeModel("unused"));
		cfg.set("analyzeModel", null);
		assertEquals(mainModel, new Chat(user, cfg, pcfg).resolveAnalyzeModel("unused"));
	}

	/// Minimal log4j capture on Chat's logger (same approach as TestChatThinkHistoryStrip).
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
}
