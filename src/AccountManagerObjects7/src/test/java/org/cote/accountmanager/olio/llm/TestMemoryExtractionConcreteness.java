package org.cote.accountmanager.olio.llm;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeTrue;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.cote.accountmanager.objects.tests.BaseTest;
import org.cote.accountmanager.util.JSONUtil;
import org.junit.Test;

/// 2026-12-29 — extracted memories came out as abstractions ("A's relationship with B deteriorated") instead of
/// what happened ("A yelled at B for ..."). Both shipped extraction templates now carry a "specificity" section
/// (and the multi-aspect relationship_change aspect no longer asks for "warmer, cooler, more guarded").
///
/// Live LLM: composes each SHIPPED template exactly as extraction does without a user (MemoryExtractionPrompt.resolve
/// -> templates/ resource), fills the same tokens Chat.extractMemoriesFromText fills, and sends one segment in
/// which one character yells at another over a concrete wrong. The memory text must name the act or its object.
/// Reads the direct test.llm.ollama.server / test.llm.ollama.model keys (as TestPromptTemplate does). Skips when
/// no server is configured.
public class TestMemoryExtractionConcreteness extends BaseTest {

	private static final Logger logger = LogManager.getLogger(TestMemoryExtractionConcreteness.class);

	/// Names and situation deliberately differ from the prompts' own examples (Mara/Tomas/letters, Elena/Marcus),
	/// so a copied example cannot pass.
	private static final String SEGMENT = String.join("\n",
		"Doran: I only moved your telescope to dust the shelf. I didn't think it would fall.",
		"Rhea: (yelling) You broke the lens my father ground by hand! Get out of my tower, Doran!",
		"Doran: Rhea, please, I'll pay to have it fixed -",
		"Rhea: (throwing his coat down the stairs) I said get out! And don't come back up here.",
		"Doran: (quietly, from the stairs) I'm sorry.");

	/// The act or its object. Any of these means the memory says what happened.
	private static final String[] CONCRETE = {"yell", "shout", "scream", "telescope", "lens", "coat", "threw", "throw", "get out", "ordered", "told him to leave", "kicked"};

	private String chat(String server, String model, String system, String user) throws Exception {
		Map<String, Object> body = new LinkedHashMap<>();
		body.put("model", model);
		body.put("stream", false);
		body.put("think", false);
		Map<String, Object> options = new LinkedHashMap<>();
		options.put("temperature", 0.3);
		options.put("num_ctx", 8192);
		body.put("options", options);
		List<Map<String, Object>> msgs = new ArrayList<>();
		msgs.add(Map.of("role", "system", "content", system));
		msgs.add(Map.of("role", "user", "content", user));
		body.put("messages", msgs);
		HttpRequest req = HttpRequest.newBuilder(URI.create(server.replaceAll("/+$", "") + "/api/chat"))
			.timeout(Duration.ofSeconds(240))
			.header("Content-Type", "application/json")
			.POST(HttpRequest.BodyPublishers.ofString(JSONUtil.exportObject(body)))
			.build();
		HttpResponse<String> resp = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).build()
			.send(req, HttpResponse.BodyHandlers.ofString());
		assertTrue("LLM HTTP " + resp.statusCode() + ": " + resp.body(), resp.statusCode() == 200);
		Map<String, Object> out = JSONUtil.getMap(resp.body().getBytes(), String.class, Object.class);
		@SuppressWarnings("unchecked")
		Map<String, Object> message = (Map<String, Object>) out.get("message");
		String content = message != null ? (String) message.get("content") : null;
		assertNotNull("LLM returned no message: " + resp.body(), content);
		return content.replaceAll("(?s)<think>.*?</think>", "").trim();
	}

	private void checkTemplate(String promptName) throws Exception {
		String server = testProperties.getProperty("test.llm.ollama.server");
		String model = testProperties.getProperty("test.llm.ollama.model");
		assumeTrue("no test.llm.ollama.server configured", server != null && !server.isBlank() && model != null && !model.isBlank());

		MemoryExtractionPrompt p = MemoryExtractionPrompt.resolve(null, promptName, null, null);
		assertNotNull(promptName + " resolves from the shipped resource", p);
		String sys = p.getSystemPrompt();
		assertTrue(promptName + " carries the specificity rules", sys.contains("Never replace an event with an abstract characterization"));
		sys = PromptResourceUtil.replaceToken(sys, "systemCharName", "Rhea");
		sys = PromptResourceUtil.replaceToken(sys, "userCharName", "Doran");
		sys = PromptResourceUtil.replaceToken(sys, "setting", "an old observatory tower");
		sys = PromptResourceUtil.replaceToken(sys, "memoryExtractionTypes", "FACT,RELATIONSHIP,DISCOVERY,DECISION,INSIGHT");

		String raw = chat(server, model, sys, SEGMENT);
		logger.info("[" + promptName + "] model=" + model + " server=" + server + " raw=" + raw);
		String lc = raw.toLowerCase();
		assertFalse(promptName + " extracted nothing from a segment with a clear event: " + raw,
			lc.equals("[]") || lc.replaceAll("\\s", "").equals("{\"new_fact\":null,\"decision\":null,\"tension\":null,\"relationship_change\":null}"));
		boolean concrete = false;
		for (String c : CONCRETE) {
			if (lc.contains(c)) { concrete = true; break; }
		}
		assertTrue(promptName + " memory must say what happened (yelling, the telescope, being thrown out), not only that the relationship changed: " + raw, concrete);
	}

	@Test
	public void v2NamesTheAct() throws Exception {
		checkTemplate(ChatUtil.MEMORY_EXTRACTION_V2);
	}

	@Test
	public void multiAspectNamesTheAct() throws Exception {
		checkTemplate(ChatUtil.MEMORY_EXTRACTION_MULTI_ASPECT);
	}
}
