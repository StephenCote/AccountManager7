package org.cote.accountmanager.olio.llm;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.util.Map;

import org.cote.accountmanager.objects.tests.BaseTest;
import org.cote.accountmanager.objects.tests.RequiresService;
import org.cote.accountmanager.objects.tests.olio.OlioTestUtil;
import org.cote.accountmanager.olio.schema.OlioModelNames;
import org.cote.accountmanager.record.BaseRecord;
import org.cote.accountmanager.record.RecordFactory;
import org.cote.accountmanager.schema.FieldNames;
import org.cote.accountmanager.schema.type.ConnectionDialectEnumType;
import org.junit.Test;

/// ModelCapabilityUtil ("Detect from model", 2026-12-28). The parser cases use trimmed copies of real
/// POST /api/show bodies captured from the .42 Ollama on 2026-12-28 (qwen3-27b:latest carries a Modelfile with
/// sampling defaults and num_ctx 32768 over a 262144 native window; the qwen3:8b copy is trimmed to no sampling
/// parameters, to cover a model without them - the live qwen3:8b does carry temperature/top_k/top_p/repeat_penalty).
/// The live cases detect through a connection AS ITS OWNER, and confirm a second user cannot use it.
public class TestModelCapability extends BaseTest {

	private static final String SHOW_27B = "{"
		+ "\"parameters\":\"min_p                          0\\nnum_ctx                        32768\\npresence_penalty               1.5\\n"
		+ "repeat_penalty                 1.05\\nstop                           \\\"<|im_start|>\\\"\\nstop                           \\\"<|im_end|>\\\"\\n"
		+ "temperature                    0.7\\ntop_k                          20\\ntop_p                          0.8\","
		+ "\"details\":{\"format\":\"gguf\",\"family\":\"qwen35\",\"parameter_size\":\"27.3B\",\"quantization_level\":\"Q8_0\"},"
		+ "\"model_info\":{\"general.architecture\":\"qwen35\",\"qwen35.context_length\":262144},"
		+ "\"capabilities\":[\"tools\",\"thinking\",\"completion\"],"
		+ "\"serving_context_length\":32768}";

	private static final String SHOW_8B = "{"
		+ "\"parameters\":\"stop                           \\\"<|im_start|>\\\"\","
		+ "\"details\":{\"family\":\"qwen3\",\"parameter_size\":\"8.2B\",\"quantization_level\":\"Q4_K_M\"},"
		+ "\"model_info\":{\"general.architecture\":\"qwen3\",\"qwen3.context_length\":40960},"
		+ "\"capabilities\":[\"completion\",\"tools\",\"thinking\"]}";

	private static final String SHOW_GPTOSS = "{"
		+ "\"model_info\":{\"general.architecture\":\"gptoss\",\"gptoss.context_length\":131072,"
		+ "\"gptoss.rope.scaling.original_context_length\":4096},\"details\":{\"parameter_size\":\"116.8B\"}}";

	@Test
	public void testParseOllamaShowWithModelfile() {
		ModelCapabilityUtil.ModelCapabilities c = ModelCapabilityUtil.parseOllamaShow("qwen3-27b:latest", SHOW_27B);
		assertTrue(c.isDetected());
		assertEquals(262144, c.getNativeContext());
		assertEquals(32768, c.getServingContext());
		assertEquals(262144, c.getContextLimit());
		assertEquals("the full window is capped at the num_ctx field max", 131072, c.getRecommendedNumCtx());
		Map<String, Object> o = c.getModelOptions();
		assertEquals(0.7, ((Number) o.get("temperature")).doubleValue(), 1e-9);
		assertEquals(0.8, ((Number) o.get("top_p")).doubleValue(), 1e-9);
		assertEquals(Integer.valueOf(20), o.get("top_k"));
		assertEquals(0.0, ((Number) o.get("min_p")).doubleValue(), 1e-9);
		assertEquals(1.5, ((Number) o.get("presence_penalty")).doubleValue(), 1e-9);
		assertEquals(1.05, ((Number) o.get("repeat_penalty")).doubleValue(), 1e-9);
		assertFalse("Modelfile num_ctx is the serving window, not a sampling default", o.containsKey("num_ctx"));
		assertFalse("stop is not a numeric chatOptions knob", o.containsKey("stop"));
		Map<String, Object> m = c.toMap();
		assertEquals("27.3B", m.get("parameterSize"));
		assertEquals("Q8_0", m.get("quantization"));
		@SuppressWarnings("unchecked")
		Map<String, Object> rec = (Map<String, Object>) m.get("recommended");
		assertEquals(131072, rec.get("num_ctx"));
		assertEquals(0.7, ((Number) rec.get("temperature")).doubleValue(), 1e-9);
	}

	@Test
	public void testParseOllamaShowWithoutModelfile() {
		ModelCapabilityUtil.ModelCapabilities c = ModelCapabilityUtil.parseOllamaShow("qwen3:8b", SHOW_8B);
		assertTrue(c.isDetected());
		assertEquals(40960, c.getNativeContext());
		assertEquals(0, c.getServingContext());
		assertEquals(40960, c.getRecommendedNumCtx());
		assertTrue(c.getModelOptions().isEmpty());

		ModelCapabilityUtil.ModelCapabilities g = ModelCapabilityUtil.parseOllamaShow("gpt-oss:120b", SHOW_GPTOSS);
		assertEquals("the architecture key wins over the rope original_context_length", 131072, g.getNativeContext());

		ModelCapabilityUtil.ModelCapabilities bad = ModelCapabilityUtil.parseOllamaShow("x", "not json");
		assertFalse(bad.isDetected());
		assertEquals(ModelCapabilityUtil.REASON_NO_INFO, bad.getReason());
	}

	@Test
	public void testParseLiteLlmAndOpenAiModels() {
		String info = "{\"data\":[{\"model_name\":\"gpt-5.6-terra\",\"model_info\":{\"max_input_tokens\":272000,\"max_output_tokens\":128000}},"
			+ "{\"model_name\":\"qwen3:8b\",\"model_info\":{\"max_input_tokens\":null,\"max_tokens\":40960}}]}";
		ModelCapabilityUtil.ModelCapabilities a = ModelCapabilityUtil.parseLiteLlmModelInfo("gpt-5.6-terra", info);
		assertTrue(a.isDetected());
		assertEquals(272000, a.getNativeContext());
		assertEquals(128000, a.getMaxOutput());
		assertEquals(131072, a.getRecommendedNumCtx());
		ModelCapabilityUtil.ModelCapabilities q = ModelCapabilityUtil.parseLiteLlmModelInfo("qwen3:8b", info);
		assertEquals("falls back to max_tokens when max_input_tokens is null", 40960, q.getNativeContext());
		assertEquals(ModelCapabilityUtil.REASON_MODEL_MISSING, ModelCapabilityUtil.parseLiteLlmModelInfo("nope", info).getReason());

		String llamacpp = "{\"data\":[{\"id\":\"qwen3-8b.gguf\",\"meta\":{\"n_ctx_train\":40960}}]}";
		ModelCapabilityUtil.ModelCapabilities l = ModelCapabilityUtil.parseOpenAiModels("qwen3-8b.gguf", llamacpp);
		assertTrue(l.isDetected());
		assertEquals(40960, l.getNativeContext());
		String vllm = "{\"data\":[{\"id\":\"Qwen/Qwen3-8B\",\"max_model_len\":32768}]}";
		assertEquals(32768, ModelCapabilityUtil.parseOpenAiModels("Qwen/Qwen3-8B", vllm).getNativeContext());
	}

	@Test
	public void testClampRulesAndTemplateLimits() throws Exception {
		assertEquals(40960, ModelCapabilityUtil.clampNumCtx(131072, 40960));
		assertEquals(16384, ModelCapabilityUtil.clampNumCtx(16384, 40960));
		assertEquals("unknown limit leaves the value", 131072, ModelCapabilityUtil.clampNumCtx(131072, 0));
		assertEquals(131072, ModelCapabilityUtil.clampNumCtx(131072, 262144));
		assertEquals(8192, ModelCapabilityUtil.clampMaxTokens(16384, 16384, 0));
		assertEquals(4096, ModelCapabilityUtil.clampMaxTokens(4096, 40960, 0));
		assertEquals(1000, ModelCapabilityUtil.clampMaxTokens(4096, 40960, 1000));

		/// The setup-wizard seed: the rpg template (131072 / 16384) on qwen3:8b becomes 40960 / 16384.
		BaseRecord rpg = RecordFactory.newInstance(OlioModelNames.MODEL_CHAT_CONFIG);
		ChatUtil.applyChatConfigTemplate(rpg, "rpg");
		BaseRecord opts = rpg.get("chatOptions");
		assertNotNull("rpg template carries chatOptions", opts);
		assertEquals(131072, (int) opts.get("num_ctx"));
		ModelCapabilityUtil.ModelCapabilities c8 = ModelCapabilityUtil.parseOllamaShow("qwen3:8b", SHOW_8B);
		assertTrue(ModelCapabilityUtil.applyLimits(opts, c8));
		assertEquals(40960, (int) opts.get("num_ctx"));
		assertEquals(16384, (int) opts.get("max_tokens"));
		/// generalChat (16384 / 4096) already fits: unchanged.
		BaseRecord gen = RecordFactory.newInstance(OlioModelNames.MODEL_CHAT_CONFIG);
		ChatUtil.applyChatConfigTemplate(gen, "generalChat");
		assertFalse(ModelCapabilityUtil.applyLimits(gen.get("chatOptions"), c8));
		assertEquals(16384, (int) ((BaseRecord) gen.get("chatOptions")).get("num_ctx"));
	}

	/// The setup wizard path (POST /rest/chat/library/init → populateDefaults): with a reachable server, each seeded
	/// library config is clamped to the model (rpg asks for 131072; qwen3:8b serves 40960). Dedicated organization so
	/// the seed is this test's own; seeding is idempotent, so a rerun reads the values the first run wrote.
	@RequiresService({"llm"})
	@Test
	public void testLibrarySeedClampsToModel() {
		String server = testProperties.getProperty("test.llm.ollama.server");
		org.cote.accountmanager.io.OrganizationContext org = getTestOrganization("/Development/ModelCapabilitySeed");
		assertNotNull(org);
		BaseRecord user = getCreateUser("testModelCapSeed", org);
		ChatLibraryUtil.populateDefaults(user, server, "qwen3:8b", "ollama");
		BaseRecord rpg = libraryChatConfig(user, "rpg");
		BaseRecord gen = libraryChatConfig(user, "generalChat");
		assertEquals("rpg num_ctx clamped to the model window", 40960, (int) ((BaseRecord) rpg.get("chatOptions")).get("num_ctx"));
		assertEquals(16384, (int) ((BaseRecord) rpg.get("chatOptions")).get("max_tokens"));
		assertEquals("generalChat already fits", 16384, (int) ((BaseRecord) gen.get("chatOptions")).get("num_ctx"));
	}

	private BaseRecord libraryChatConfig(BaseRecord user, String name) {
		BaseRecord dir = ChatLibraryUtil.findLibraryDir(user, ChatLibraryUtil.LIBRARY_CHAT_CONFIGS);
		assertNotNull(dir);
		org.cote.accountmanager.io.Query q = org.cote.accountmanager.io.QueryUtil.createQuery(OlioModelNames.MODEL_CHAT_CONFIG, FieldNames.FIELD_NAME, name);
		q.field(FieldNames.FIELD_GROUP_ID, dir.get(FieldNames.FIELD_ID));
		q.planMost(false);
		q.setCache(false);
		BaseRecord cfg = org.cote.accountmanager.io.IOSystem.getActiveContext().getSearch().findRecord(q);
		assertNotNull(name, cfg);
		if (cfg.get("chatOptions") != null) org.cote.accountmanager.io.IOSystem.getActiveContext().getReader().populate(cfg.get("chatOptions"));
		return cfg;
	}

	@RequiresService({"llm"})
	@Test
	public void testLiveDetectThroughOwnConnectionOnly() {
		String server = testProperties.getProperty("test.llm.ollama.server");
		assertNotNull("test.llm.ollama.server", server);
		BaseRecord owner = getCreateUser("testModelCapOwner");
		BaseRecord other = getCreateUser("testModelCapOther");
		BaseRecord conn = OlioTestUtil.getCreateConnection(owner, "ModelCapability Conn", server, null,
			ConnectionDialectEnumType.OLLAMA, null, 60);
		assertNotNull("connection", conn);
		long connId = conn.get(FieldNames.FIELD_ID);

		ModelCapabilityUtil.ModelCapabilities c = ModelCapabilityUtil.detect(owner, connId, null, "qwen3:8b", null);
		logger.info("[MODEL-DETECT] " + ModelCapabilityUtil.describe(c));
		assertTrue("detected: " + ModelCapabilityUtil.describe(c), c.isDetected());
		assertTrue(c.getNativeContext() > 0);
		assertNotNull(c.toMap().get("parameterSize"));

		ModelCapabilityUtil.ModelCapabilities missing = ModelCapabilityUtil.detect(owner, connId, null, "no-such-model-am7:1b", null);
		assertEquals(ModelCapabilityUtil.REASON_MODEL_MISSING, missing.getReason());

		ModelCapabilityUtil.ModelCapabilities denied = ModelCapabilityUtil.detect(other, connId, null, "qwen3:8b", null);
		assertEquals("another user cannot detect through the owner's connection", ModelCapabilityUtil.REASON_UNREADABLE, denied.getReason());
	}
}
