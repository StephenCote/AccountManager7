package org.cote.accountmanager.olio.llm;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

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

/// 2026-12-26: a reasoning model's `thinking` is saved into the assistant message as `<think>…</think>`
/// and was re-sent verbatim as prompt on every later turn, so long-form chat on a thinking model ran out
/// of num_ctx after a few exchanges and replies were cut off. Native Ollama's done_reason / token counts
/// were also never read, so the cut-off was silent.
///
///  a  stripHistoricalReasoning edge cases on records built the way the wire copy carries them.
///  b  LIVE, two real turns on the resolved Ollama with think:true: turn 1's stored assistant message
///     carries <think>; turn 2 goes through Chat.chatInternal, which must log [THINK-STRIP] for that
///     message (wire only — the stored session still has it) and [CHAT-TOKENS] with done_reason.
///     Read the [LLM-GATE] line for the route. Non-admin user.
public class TestChatThinkHistoryStrip extends BaseTest {
	public static final Logger logger = LogManager.getLogger(TestChatThinkHistoryStrip.class);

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

	private static BaseRecord msg(String role, String content) throws Exception {
		BaseRecord m = RecordFactory.newInstance(OlioModelNames.MODEL_OPENAI_MESSAGE);
		m.set("role", role);
		m.set("content", content);
		return m;
	}

	@Test
	public void a_stripHistoricalReasoning_edgeCases() throws Exception {
		List<BaseRecord> msgs = new ArrayList<>();
		msgs.add(msg("system", "sys <think>keep</think>"));
		msgs.add(msg("user", "user <think>keep</think>"));
		msgs.add(msg("assistant", "<think>long reasoning here</think>The answer."));
		msgs.add(msg("assistant", "No reasoning at all."));
		msgs.add(msg("assistant", "<THINK>cut off mid-reasoning"));
		int[] r = Chat.stripHistoricalReasoning(msgs);
		assertEquals("system untouched", "sys <think>keep</think>", msgs.get(0).get("content"));
		assertEquals("user untouched", "user <think>keep</think>", msgs.get(1).get("content"));
		assertEquals("paired block stripped to the answer", "The answer.", msgs.get(2).get("content"));
		assertEquals("plain assistant untouched", "No reasoning at all.", msgs.get(3).get("content"));
		assertEquals("unclosed reasoning leaves nothing", "", msgs.get(4).get("content"));
		assertEquals("two assistant messages changed", 2, r[0]);
		assertEquals("chars removed", "<think>long reasoning here</think>".length() + "<THINK>cut off mid-reasoning".length(), r[1]);
	}

	@Test
	public void b_liveTwoTurns_reasoningStrippedFromWireHistory_andTokensLogged() throws Exception {
		String dialect = testProperties.getProperty(OlioTestUtil.PROP_CONNECTION_DIALECT);
		String route = testProperties.getProperty(OlioTestUtil.PROP_ROUTE);
		logger.info("[THINK-STRIP-TEST] route=" + route + " dialect=" + dialect);
		/// Native Ollama is the path that saves `thinking` as <think> and the one carrying done_reason.
		assumeTrue("needs a native OLLAMA dialect route (got " + dialect + ")", "OLLAMA".equalsIgnoreCase(dialect));

		BaseRecord user = getCreateUser("thinkStripUser");
		assertNotNull(user);
		BaseRecord cfg = OlioTestUtil.getOllamaOpenAIConfig(user, "Think Strip Cfg", testProperties);
		assertNotNull("chatConfig could not be created on the resolved route", cfg);
		BaseRecord conn = cfg.get("connection");
		assertNotNull(OlioTestUtil.reconcileConnection(user, conn, OlioTestUtil.ConnectionTarget.fromProperties(testProperties, 600)));
		BaseRecord pcfg = OlioTestUtil.getPromptConfig(user, "Think Strip Prompt");
		assertNotNull(pcfg);

		/// In-memory only: think on, no pruning, no background memory/keyframe/title work.
		cfg = org.cote.accountmanager.olio.OlioUtil.getFullRecord(cfg, false);
		assertNotNull("full chatConfig could not be read", cfg);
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

		Chat chat = new Chat(user, cfg, pcfg);
		/// Memory extraction is a workflow step setting now (was chatConfig.extractMemories=false).
		chat.getMemoryParams().setExtractEnabled(false);
		OpenAIRequest req = chat.newRequest(chat.getModel());
		req.setStream(false);

		chat.newMessage(req, "What is 17 times 23? Think it through, then give only the number.", Chat.userRole);
		OpenAIResponse r1 = chat.chat(req);
		assertNotNull("turn 1 returned null", r1);
		chat.handleResponse(req, r1, false);
		OpenAIMessage a1 = req.getMessages().get(req.getMessages().size() - 1);
		assertEquals("assistant", a1.getRole());
		int a1Idx = req.getMessages().size() - 1;
		String a1c = a1.getContent();
		logger.info("[THINK-STRIP-TEST] turn1 stored chars=" + (a1c == null ? 0 : a1c.length()));
		assertTrue("turn 1 must have produced reasoning saved as <think> (model " + chat.getModel() + ")",
			a1c != null && a1c.contains("<think>") && a1c.contains("</think>"));

		try (LogCapture cap = new LogCapture("thinkStripCap")) {
			chat.newMessage(req, "Now add 9 to that. Give only the number.", Chat.userRole);
			OpenAIResponse r2 = chat.chat(req);
			assertNotNull("turn 2 returned null", r2);
			String c2 = r2.getMessage() != null ? r2.getMessage().getContent() : null;
			logger.info("[THINK-STRIP-TEST] turn2 content=" + c2);
			assertTrue("turn 2 content empty", c2 != null && !MultiAspectMemoryParser.stripThink(c2).isEmpty());

			List<String> strip = cap.matching("[THINK-STRIP] removed");
			assertEquals("chatInternal must strip prior reasoning exactly once for turn 2: " + strip, 1, strip.size());
			Matcher mm = Pattern.compile("removed (\\d+) chars of prior reasoning from (\\d+) ").matcher(strip.get(0));
			assertTrue(strip.get(0), mm.find());
			int removed = Integer.parseInt(mm.group(1));
			int count = Integer.parseInt(mm.group(2));
			assertEquals("exactly the one prior assistant message", 1, count);
			int expected = a1c.length() - MultiAspectMemoryParser.stripThink(a1c).length();
			assertEquals("chars removed must equal turn 1's reasoning block", expected, removed);

			List<String> tok = cap.matching("[CHAT-TOKENS]");
			assertTrue("native Ollama final chunk must log token usage: " + cap.messages.size() + " lines captured", !tok.isEmpty());
			String last = tok.get(tok.size() - 1);
			logger.info("[THINK-STRIP-TEST] " + last);
			assertTrue("done_reason must be read off the final chunk: " + last, last.contains("done_reason=stop") || last.contains("done_reason=length"));
			assertTrue("prompt token count must be read: " + last, !last.contains("prompt_tokens=null"));
			assertEquals("LAST_CALL_FINISH_REASON must carry done_reason", last.contains("done_reason=stop") ? "stop" : "length", Chat.getLastCallFinishReason());
		}
		/// Wire-only: the in-memory session still holds turn 1's reasoning.
		assertTrue("stored history must keep the <think> block", req.getMessages().get(a1Idx).getContent().contains("<think>"));
	}
}
