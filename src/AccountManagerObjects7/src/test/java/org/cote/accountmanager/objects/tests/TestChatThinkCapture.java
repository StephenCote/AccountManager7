package org.cote.accountmanager.objects.tests;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.cote.accountmanager.factory.Factory;
import org.cote.accountmanager.io.IOSystem;
import org.cote.accountmanager.io.OrganizationContext;
import org.cote.accountmanager.objects.tests.olio.OlioTestUtil;
import org.cote.accountmanager.olio.llm.Chat;
import org.cote.accountmanager.olio.llm.OpenAIRequest;
import org.cote.accountmanager.olio.llm.OpenAIResponse;
import org.cote.accountmanager.record.BaseRecord;
import org.cote.accountmanager.schema.type.ConnectionDialectEnumType;
import org.cote.accountmanager.schema.type.ConnectionUpstreamEnumType;
import org.junit.Assume;
import org.junit.Test;

/// A reasoning model's thoughts must reach the saved message wrapped in a COMPLETE <think>…</think>.
///
/// Ollama returns reasoning in a separate `thinking` field; Chat.processStreamChunk wraps it by injecting a
/// synthetic "<think>" chunk ahead of the first thinking delta and "</think>" when content starts. Until
/// 2026-12-21 Chat.accumulateChunk adopted the FIRST delta record as the message without setting its content
/// to that chunk, so the synthetic "<think>" (the thinking delta's own content is empty) was dropped while the
/// reasoning and "</think>" were appended. The saved transcript then carried a bare `</think>` and the UI
/// rendered the thoughts as part of the reply (chatRequest "Senna and Stephen", am72db, session 8 msg 5).
///
/// Live: native Ollama (dialect + upstream OLLAMA, no proxy — through LiteLLM reasoning arrives on the OpenAI
/// branch instead) at the gate's direct server, with the analysis model (qwen3:8b, a hybrid reasoning model)
/// and think:true. Buffer mode (stream=false) is used because it drives the same processStreamChunk /
/// accumulateChunk path and returns the accumulated message.
public class TestChatThinkCapture extends BaseTest {

	private static final String ORG_PATH = "/Development/Olio LLM Think Tests";
	private static final int TEST_TIMEOUT = 180;
	private static final Pattern OPEN = Pattern.compile("<think>", Pattern.CASE_INSENSITIVE);
	private static final Pattern CLOSE = Pattern.compile("</think>", Pattern.CASE_INSENSITIVE);

	private static int count(Pattern p, String s) {
		Matcher m = p.matcher(s);
		int n = 0;
		while (m.find()) n++;
		return n;
	}

	@Test
	public void TestThinkingWrappedInSavedMessage() {
		String server = testProperties.getProperty("test.llm.ollama.server");
		String model = testProperties.getProperty("test.llm.ollama.model");
		Assume.assumeTrue("needs a direct Ollama server (test.llm.ollama.server)", server != null && !server.isBlank());
		Assume.assumeTrue("needs test.llm.ollama.model", model != null && !model.isBlank());
		logger.warn("[LLM-LIVE] TestThinkingWrappedInSavedMessage: native Ollama " + server + " model=" + model + " think=true");

		OrganizationContext org = getTestOrganization(ORG_PATH);
		Factory mf = ioContext.getFactory();
		BaseRecord testUser = mf.getCreateUser(org.getAdminUser(), "thinkTestUser1", org.getOrganizationId());
		assertNotNull("test user", testUser);

		OlioTestUtil.ConnectionTarget target = new OlioTestUtil.ConnectionTarget(server.trim(), null,
			ConnectionDialectEnumType.OLLAMA, ConnectionUpstreamEnumType.OLLAMA, TEST_TIMEOUT);
		BaseRecord cfg = OlioTestUtil.getCreateChatConfig(testUser, "Native Ollama Think Test.chat", target, model.trim(), TEST_TIMEOUT, false);
		assertNotNull("chat config", cfg);

		BaseRecord pcfg = OlioTestUtil.getObjectPromptConfig(testUser, "Think Capture Test");
		List<String> system = pcfg.get("system");
		system.clear();
		system.add("You are a helpful assistant. Think the problem through, then answer in one short sentence.");
		IOSystem.getActiveContext().getAccessPoint().update(testUser, pcfg);

		Chat chat = new Chat(testUser, cfg, pcfg);
		chat.setRequestTimeout(TEST_TIMEOUT);
		OpenAIRequest req = chat.getChatPrompt();
		assertNotNull("request", req);
		req.setStream(false);
		req.setValue("think", true);
		chat.newMessage(req, "A train leaves at 3:40 and the trip takes 95 minutes. What time does it arrive?");

		OpenAIResponse resp = chat.chat(req);
		assertNotNull("response (buffer mode)", resp);
		assertNotNull("response message", resp.getMessage());
		String content = resp.getMessage().getContent();
		assertNotNull("content", content);
		logger.info("Think capture content (" + content.length() + " chars): "
			+ content.substring(0, Math.min(300, content.length())).replace("\n", "\\n"));

		int opens = count(OPEN, content);
		int closes = count(CLOSE, content);
		/// If the model produced reasoning at all, `</think>` is present — that is the case the bug corrupted.
		Assume.assumeTrue("model returned no reasoning this run (no </think>); nothing to check", closes > 0);
		assertEquals("every </think> needs its <think> (opens=" + opens + " closes=" + closes + ")", closes, opens);
		assertTrue("saved message must START with <think> (reasoning precedes the answer)", content.trim().toLowerCase().startsWith("<think>"));
		String answer = CLOSE.split(content, 2)[1].trim();
		assertTrue("an answer follows </think>", answer.length() > 0);
	}
}
