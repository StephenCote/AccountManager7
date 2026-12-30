package org.cote.accountmanager.objects.tests;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.UUID;

import org.cote.accountmanager.factory.Factory;
import org.cote.accountmanager.io.IOSystem;
import org.cote.accountmanager.io.OrganizationContext;
import org.cote.accountmanager.objects.tests.olio.OlioTestUtil;
import org.cote.accountmanager.olio.llm.Chat;
import org.cote.accountmanager.olio.llm.ChatUtil;
import org.cote.accountmanager.olio.llm.LLMServiceEnumType;
import org.cote.accountmanager.olio.llm.OpenAIRequest;
import org.cote.accountmanager.olio.llm.OpenAIResponse;
import org.cote.accountmanager.record.BaseRecord;
import org.cote.accountmanager.record.RecordFactory;
import org.junit.Test;

/// Phase 8 Tests 40-45: LLM Config & ChatConfig Templates
public class TestChatOptions extends BaseTest {

	private static final String ORG_PATH = "/Development/Olio LLM Options Tests";

	private BaseRecord getTestUser() {
		OrganizationContext testOrgContext = getTestOrganization(ORG_PATH);
		Factory mf = ioContext.getFactory();
		return mf.getCreateUser(testOrgContext.getAdminUser(), "optionsTestUser1", testOrgContext.getOrganizationId());
	}

	/// Populate chatOptions on a config read from DB, creating if absent
	private BaseRecord ensureChatOptions(BaseRecord cfg) {
		IOSystem.getActiveContext().getReader().populate(cfg, new String[] {"chatOptions"});
		BaseRecord opts = cfg.get("chatOptions");
		if(opts == null) {
			try {
				opts = RecordFactory.newInstance("olio.llm.chatOptions");
				cfg.set("chatOptions", opts);
			} catch(Exception e) {
				logger.error("Failed to create chatOptions: " + e.getMessage());
			}
		}
		return opts;
	}

	/// Test 40: top_k accepts values > 1 (50, 200)
	@Test
	public void TestTopKRangeFixed() {
		logger.info("Test 40: top_k range fix - accepts values > 1");
		BaseRecord testUser = getTestUser();
		LLMServiceEnumType llmType = LLMServiceEnumType.valueOf(testProperties.getProperty("test.llm.type").toUpperCase());
		String cfgName = llmType.toString() + " TopK Test.chat";
		BaseRecord cfg = OlioTestUtil.getChatConfig(testUser, llmType, cfgName, testProperties);
		assertNotNull("Chat config is null", cfg);

		BaseRecord opts = ensureChatOptions(cfg);
		assertNotNull("chatOptions is null", opts);

		/// Verify top_k can be set to 50 (was blocked by maxValue=1)
		opts.setValue("top_k", 50);
		int val50 = opts.get("top_k");
		assertEquals("top_k should accept value 50", 50, val50);

		/// Verify top_k can be set to 200
		opts.setValue("top_k", 200);
		int val200 = opts.get("top_k");
		assertEquals("top_k should accept value 200", 200, val200);

		/// Verify top_k can be set to 500 (max)
		opts.setValue("top_k", 500);
		int val500 = opts.get("top_k");
		assertEquals("top_k should accept value 500", 500, val500);

		/// Verify the new fields exist on chatOptions
		opts.setValue("frequency_penalty", 0.5);
		double fp = opts.get("frequency_penalty");
		assertEquals("frequency_penalty should accept 0.5", 0.5, fp, 0.001);

		opts.setValue("presence_penalty", 0.3);
		double pp = opts.get("presence_penalty");
		assertEquals("presence_penalty should accept 0.3", 0.3, pp, 0.001);

		opts.setValue("max_tokens", 8192);
		int mt = opts.get("max_tokens");
		assertEquals("max_tokens should accept 8192", 8192, mt);

		opts.setValue("seed", 42);
		int seed = opts.get("seed");
		assertEquals("seed should accept 42", 42, seed);

		logger.info("Test 40 passed: top_k range and new fields verified");
	}

	/// Test 41: frequency_penalty and presence_penalty mapped correctly for OpenAI
	@Test
	public void TestApplyChatOptionsOpenAI() {
		logger.info("Test 41: applyChatOptions maps correctly for OpenAI");
		BaseRecord testUser = getTestUser();
		String cfgName = "OPENAI Options Mapping Test.chat";
		BaseRecord cfg = OlioTestUtil.getChatConfig(testUser, LLMServiceEnumType.OPENAI, cfgName, testProperties);
		assertNotNull("Chat config is null", cfg);

		BaseRecord opts = ensureChatOptions(cfg);
		assertNotNull("chatOptions is null", opts);

		/// Set specific values on chatOptions
		opts.setValue("temperature", 0.7);
		opts.setValue("top_p", 0.85);
		opts.setValue("frequency_penalty", 0.4);
		opts.setValue("presence_penalty", 0.2);
		opts.setValue("max_tokens", 2048);
		opts.setValue("seed", 99);
		IOSystem.getActiveContext().getAccessPoint().update(testUser, cfg);

		OpenAIRequest req = new OpenAIRequest();
		ChatUtil.applyChatOptions(req, cfg, cfg.getEnum("serviceType"), ChatUtil.inferUpstream(cfg.getEnum("serviceType")));

		/// Verify correct mapping: frequency_penalty comes from chatOptions.frequency_penalty (NOT repeat_penalty)
		double freqPen = req.get("frequency_penalty");
		assertEquals("frequency_penalty should be 0.4 (from chatOptions.frequency_penalty)", 0.4, freqPen, 0.001);

		/// Verify correct mapping: presence_penalty comes from chatOptions.presence_penalty (NOT typical_p)
		double presPen = req.get("presence_penalty");
		assertEquals("presence_penalty should be 0.2 (from chatOptions.presence_penalty)", 0.2, presPen, 0.001);

		/// Verify temperature and top_p pass through correctly
		double temp = req.get("temperature");
		assertEquals("temperature should be 0.7", 0.7, temp, 0.001);

		double topP = req.get("top_p");
		assertEquals("top_p should be 0.85", 0.85, topP, 0.001);

		/// Verify seed is set
		int seed = req.get("seed");
		assertEquals("seed should be 99", 99, seed);

		/// For OpenAI, max_tokens field should be used (not num_ctx)
		/// The exact field depends on getMaxTokenField() for the model
		String tokField = ChatUtil.getMaxTokenField(cfg, cfg.getEnum("serviceType"));
		int tokVal = req.get(tokField);
		assertEquals("max_tokens should be 2048 for OpenAI", 2048, tokVal);

		logger.info("Test 41 passed: OpenAI mapping verified");
	}

	/// Test 42: repeat_penalty and typical_p no longer incorrectly mapped for Ollama
	@Test
	public void TestApplyChatOptionsOllama() {
		logger.info("Test 42: applyChatOptions maps correctly for Ollama");
		BaseRecord testUser = getTestUser();
		String cfgName = "OLLAMA Options Mapping Test.chat";
		BaseRecord cfg = OlioTestUtil.getChatConfig(testUser, LLMServiceEnumType.OLLAMA, cfgName, testProperties);
		assertNotNull("Chat config is null", cfg);

		BaseRecord opts = ensureChatOptions(cfg);
		assertNotNull("chatOptions is null", opts);

		/// Set Ollama-native fields that WERE previously mis-mapped
		opts.setValue("repeat_penalty", 1.5);
		opts.setValue("typical_p", 0.9);
		/// Set OpenAI-compatible fields
		opts.setValue("frequency_penalty", 0.0);
		opts.setValue("presence_penalty", 0.0);
		opts.setValue("temperature", 0.8);
		opts.setValue("num_ctx", 16384);
		IOSystem.getActiveContext().getAccessPoint().update(testUser, cfg);

		OpenAIRequest req = new OpenAIRequest();
		ChatUtil.applyChatOptions(req, cfg, cfg.getEnum("serviceType"), ChatUtil.inferUpstream(cfg.getEnum("serviceType")));

		/// The key fix: frequency_penalty should now be 0.0 (from chatOptions.frequency_penalty)
		/// NOT 1.5 (which was the old bug mapping repeat_penalty -> frequency_penalty)
		double freqPen = req.get("frequency_penalty");
		assertEquals("frequency_penalty should be 0.0 (NOT the old repeat_penalty value of 1.5)", 0.0, freqPen, 0.001);

		/// presence_penalty should now be 0.0 (from chatOptions.presence_penalty)
		/// NOT 0.9 (which was the old bug mapping typical_p -> presence_penalty)
		double presPen = req.get("presence_penalty");
		assertEquals("presence_penalty should be 0.0 (NOT the old typical_p value of 0.9)", 0.0, presPen, 0.001);

		/// For Ollama, num_ctx should be used as the token field
		String tokField = ChatUtil.getMaxTokenField(cfg, cfg.getEnum("serviceType"));
		assertEquals("Ollama should use num_ctx field", "num_ctx", tokField);
		int numCtx = req.get("num_ctx");
		assertEquals("num_ctx should be 16384", 16384, numCtx);

		logger.info("Test 42 passed: Ollama mapping verified - no cross-contamination from repeat_penalty/typical_p");
	}

	/// Test 43: All 6 chatConfig templates deserialize correctly
	@Test
	public void TestChatConfigTemplateLoads() {
		logger.info("Test 43: chatConfig templates load and deserialize");
		String[] templateNames = ChatUtil.getChatConfigTemplateNames();
		assertNotNull("Template names should not be null", templateNames);
		assertEquals("Should have 6 templates", 6, templateNames.length);

		for(String name : templateNames) {
			BaseRecord template = ChatUtil.loadChatConfigTemplate(name);
			assertNotNull("Template '" + name + "' should load", template);

			/// Verify essential chatConfig fields exist
			assertNotNull("Template '" + name + "' should have rating", template.get("rating"));
			assertNotNull("Template '" + name + "' should have chatOptions", template.get("chatOptions"));

			BaseRecord opts = template.get("chatOptions");
			assertNotNull("Template '" + name + "' chatOptions should not be null", opts);

			/// Verify chatOptions has temperature
			double temp = opts.get("temperature");
			assertTrue("Template '" + name + "' temperature should be >= 0", temp >= 0.0);
			assertTrue("Template '" + name + "' temperature should be <= 2.0", temp <= 2.0);

			logger.info("Template '" + name + "' loaded: rating=" + template.get("rating") + ", temperature=" + temp);
		}

		logger.info("Test 43 passed: all 6 templates load correctly");
	}

	/// Test 44: Each template's chatOptions fields are within valid ranges
	@Test
	public void TestChatConfigTemplateDefaults() {
		logger.info("Test 44: chatConfig template field ranges");
		String[] templateNames = ChatUtil.getChatConfigTemplateNames();

		for(String name : templateNames) {
			BaseRecord template = ChatUtil.loadChatConfigTemplate(name);
			assertNotNull("Template '" + name + "' should load", template);

			BaseRecord opts = template.get("chatOptions");
			assertNotNull("Template '" + name + "' chatOptions should not be null", opts);

			/// Validate temperature: 0.0 - 2.0
			double temp = opts.get("temperature");
			assertTrue(name + ": temperature " + temp + " out of range", temp >= 0.0 && temp <= 2.0);

			/// Validate top_p: 0.0 - 1.0
			double topP = opts.get("top_p");
			assertTrue(name + ": top_p " + topP + " out of range", topP >= 0.0 && topP <= 1.0);

			/// Validate frequency_penalty: -2.0 - 2.0
			double fp = opts.get("frequency_penalty");
			assertTrue(name + ": frequency_penalty " + fp + " out of range", fp >= -2.0 && fp <= 2.0);

			/// Validate presence_penalty: -2.0 - 2.0
			double pp = opts.get("presence_penalty");
			assertTrue(name + ": presence_penalty " + pp + " out of range", pp >= -2.0 && pp <= 2.0);

			/// Validate max_tokens: > 0
			int mt = opts.get("max_tokens");
			assertTrue(name + ": max_tokens " + mt + " should be positive", mt > 0);

			/// Validate num_ctx: > 0
			int nc = opts.get("num_ctx");
			assertTrue(name + ": num_ctx " + nc + " should be positive", nc > 0);

			/// Validate top_k: 0 - 500
			int tk = opts.get("top_k");
			assertTrue(name + ": top_k " + tk + " out of range", tk >= 0 && tk <= 500);

			/// Validate seed: >= 0
			int seed = opts.get("seed");
			assertTrue(name + ": seed " + seed + " should be non-negative", seed >= 0);

			/// Validate chatConfig-level fields
			int msgTrim = template.get("messageTrim");
			assertTrue(name + ": messageTrim should be positive", msgTrim > 0);

			/// requestTimeout moved to the system.connection sub-record (ConnectionRefactorPlan)

			logger.info("Template '" + name + "' ranges validated");
		}

		logger.info("Test 44 passed: all template field ranges valid");
	}

	/// Test 45: Use corrected chatOptions with real LLM -> successful response
	@Test
	public void TestChatWithFixedOptions() {
		logger.info("Test 45: Chat with fixed chatOptions -> successful LLM response");
		BaseRecord testUser = getTestUser();
		LLMServiceEnumType llmType = LLMServiceEnumType.valueOf(testProperties.getProperty("test.llm.type").toUpperCase());
		String cfgName = llmType.toString() + " Fixed Options Test.chat";
		BaseRecord cfg = OlioTestUtil.getChatConfig(testUser, llmType, cfgName, testProperties);
		assertNotNull("Chat config is null", cfg);

		BaseRecord pcfg = OlioTestUtil.getObjectPromptConfig(testUser, "Fixed Options Test");
		java.util.List<String> system = pcfg.get("system");
		system.clear();
		system.add("You are a helpful test assistant. Respond briefly.");
		IOSystem.getActiveContext().getAccessPoint().update(testUser, pcfg);

		/// Populate chatOptions and apply the coding template (low temperature for deterministic output)
		ensureChatOptions(cfg);
		ChatUtil.applyChatConfigTemplate(cfg, "coding");
		cfg.setValue("stream", false);
		IOSystem.getActiveContext().getAccessPoint().update(testUser, cfg);

		/// Verify the template was applied
		BaseRecord opts = cfg.get("chatOptions");
		assertNotNull("chatOptions should not be null after template apply", opts);
		double temp = opts.get("temperature");
		assertEquals("Temperature should be 0.3 from coding template", 0.3, temp, 0.001);

		String chatName = "Fixed Options Test " + UUID.randomUUID().toString();
		BaseRecord creq = ChatUtil.getCreateChatRequest(testUser, chatName, cfg, pcfg);
		assertNotNull("Chat request is null", creq);

		Chat chat = new Chat(testUser, cfg, pcfg);
		OpenAIRequest req = chat.getChatPrompt();
		assertNotNull("OpenAI request is null", req);
		req.setStream(false);

		chat.newMessage(req, "Say exactly: OPTIONS_TEST_OK");
		OpenAIResponse resp = chat.chat(req);

		assertNotNull("Response should not be null", resp);
		assertNotNull("Response message should not be null", resp.getMessage());
		String content = resp.getMessage().getContent();
		assertNotNull("Response content should not be null", content);
		assertTrue("Response content should not be empty", content.length() > 0);
		logger.info("Fixed options response: " + content);

		logger.info("Test 45 passed: LLM responded with corrected chatOptions");
	}

	/// Verify openaiRequestModel.json defaults are corrected
	@Test
	public void TestRequestModelDefaults() {
		logger.info("Test: openaiRequestModel.json defaults verification");
		OpenAIRequest req = new OpenAIRequest();

		double fp = req.get("frequency_penalty");
		assertEquals("Default frequency_penalty should be 0.0 (was 1.3)", 0.0, fp, 0.001);

		double pp = req.get("presence_penalty");
		assertEquals("Default presence_penalty should be 0.0 (was 1.3)", 0.0, pp, 0.001);

		logger.info("Request model defaults verified: frequency_penalty=0.0, presence_penalty=0.0");
	}

	/// Test: think field exists on chatOptions, defaults FALSE, and is settable to false.
	///
	/// ASSERTION CORRECTED 2026-09-15 (was "think default should be true"). The assertion was stale,
	/// not the product: chatOptionsModel.json declares "default": false, and that false is
	/// DELIBERATE — ChatUtil.applyOllamaUpstreamOptions only emits `think` when it is truthy, because
	/// a model that does not support thinking rejects the request outright when `think` is present in
	/// ANY form, even false ("<model> does not support thinking"). A default of true would poison
	/// every request to a non-thinking model. The settable-to-false half of the test is unchanged.
	@Test
	public void TestThinkFieldExists() {
		logger.info("Test: think field on chatOptions - default false, settable to false");
		BaseRecord testUser = getTestUser();
		LLMServiceEnumType llmType = LLMServiceEnumType.valueOf(testProperties.getProperty("test.llm.type").toUpperCase());
		String cfgName = llmType.toString() + " Think Test.chat";
		BaseRecord cfg = OlioTestUtil.getChatConfig(testUser, llmType, cfgName, testProperties);
		assertNotNull("Chat config is null", cfg);

		BaseRecord opts = ensureChatOptions(cfg);
		assertNotNull("chatOptions is null", opts);

		// Default should be FALSE — see the note above; chatOptionsModel.json "default": false
		boolean thinkDefault = opts.get("think");
		assertEquals("think default should be false (chatOptionsModel.json declares default:false,"
			+ " deliberately — a default of true poisons every request to a non-thinking model)",
			false, thinkDefault);

		// Set to false
		opts.setValue("think", false);
		boolean thinkFalse = opts.get("think");
		assertEquals("think should accept false", false, thinkFalse);

		logger.info("Test passed: think field verified");
	}

	/// Test: think=false is propagated to the Ollama request at the TOP LEVEL.
	///
	/// Ollama runs via its OpenAI-compatible endpoint, so the body shape is
	/// OpenAI's — there is no `options` sub-object. The previous version of
	/// applyChatOptions created `options` via newInstance(MODEL_CHAT_OPTIONS),
	/// which auto-populated with the model's default values and then only
	/// copied a handful of fields. The result: user customizations of
	/// temperature, top_p, num_ctx, max_tokens, etc. were silently overridden
	/// by the defaults appearing in `options`.
	@Test
	public void TestThinkFalseAppliedToOllamaRequest() {
		logger.info("Test: think=false applied to Ollama request top-level");
		BaseRecord testUser = getTestUser();
		String cfgName = "OLLAMA Think False Test.chat";
		BaseRecord cfg = OlioTestUtil.getChatConfig(testUser, LLMServiceEnumType.OLLAMA, cfgName, testProperties);
		assertNotNull("Chat config is null", cfg);

		BaseRecord opts = ensureChatOptions(cfg);
		assertNotNull("chatOptions is null", opts);

		// Set think=false
		opts.setValue("think", false);
		opts.setValue("temperature", 0.5);
		IOSystem.getActiveContext().getAccessPoint().update(testUser, cfg);

		OpenAIRequest req = new OpenAIRequest();
		ChatUtil.applyChatOptions(req, cfg, cfg.getEnum("serviceType"), ChatUtil.inferUpstream(cfg.getEnum("serviceType")));

		// Verify think=false is at the request top level (Ollama OpenAI body shape).
		boolean thinkVal = req.get("think");
		assertEquals("think should be false at request top level", false, thinkVal);

		// And the noisy `options` sub-object should NOT be present.
		BaseRecord reqOpts = req.get("options");
		assertNull("Request must not carry an `options` sub-object for Ollama OpenAI", reqOpts);

		logger.info("Test passed: think=false at top level, no `options` sub-object");
	}

	/// Regression test for "chatConfig options don't seem to be getting applied"
	/// (user-reported, May 2026): user's custom temperature/top_p/num_ctx/
	/// max_tokens were correctly placed at the request top level for OpenAI,
	/// but a parallel `options` sub-object was being populated with the
	/// chatOptions model's DEFAULT values, overriding the user's values when
	/// Ollama-compatible endpoints saw the request.
	///
	/// Assert that, given user customizations:
	///   1. user values appear at the request top level (where OpenAI/Ollama OAI read them)
	///   2. NO `options` sub-object is created at all
	///   3. Ollama-specific extensions (top_k, min_p, etc.) ride at the top level
	@Test
	public void TestUserChatOptionsAppliedNotDefaults() {
		logger.info("Test: user chatOptions values reach the request (regression for default-override bug)");
		BaseRecord testUser = getTestUser();
		String cfgName = "OLLAMA User Custom Options Test.chat";
		BaseRecord cfg = OlioTestUtil.getChatConfig(testUser, LLMServiceEnumType.OLLAMA, cfgName, testProperties);
		assertNotNull("Chat config is null", cfg);

		BaseRecord opts = ensureChatOptions(cfg);
		assertNotNull("chatOptions is null", opts);

		// User customizations — distinct from the chatOptions model defaults.
		opts.setValue("temperature", 0.8);
		opts.setValue("top_p", 0.95);
		opts.setValue("num_ctx", 131072);
		opts.setValue("max_tokens", 16384);
		opts.setValue("top_k", 60);
		opts.setValue("min_p", 0.05);
		opts.setValue("repeat_penalty", 1.1);
		opts.setValue("typical_p", 0.95);
		opts.setValue("repeat_last_n", 100);
		opts.setValue("presence_penalty", 0.3);
		IOSystem.getActiveContext().getAccessPoint().update(testUser, cfg);

		OpenAIRequest req = new OpenAIRequest();
		ChatUtil.applyChatOptions(req, cfg, cfg.getEnum("serviceType"), ChatUtil.inferUpstream(cfg.getEnum("serviceType")));

		// (1) User values at the request top level.
		assertEquals("temperature reflects user value", 0.8, (double) req.get("temperature"), 0.001);
		assertEquals("top_p reflects user value", 0.95, (double) req.get("top_p"), 0.001);
		assertEquals("presence_penalty reflects user value", 0.3, (double) req.get("presence_penalty"), 0.001);

		// num_ctx (context window) is the token field for Ollama, and
		// max_tokens (response length cap) must additionally appear at top level.
		String tokField = ChatUtil.getMaxTokenField(cfg, cfg.getEnum("serviceType"));
		assertEquals("Ollama token field should be num_ctx", "num_ctx", tokField);
		assertEquals("num_ctx reflects user value", 131072, (int) req.get("num_ctx"));
		assertEquals("max_tokens (response cap) reflects user value for Ollama", 16384, (int) req.get("max_tokens"));

		// (2) No `options` sub-object.
		BaseRecord reqOpts = req.get("options");
		assertNull("Request must not carry an `options` sub-object", reqOpts);

		// (3) Ollama extensions at top level.
		assertEquals("top_k reflects user value", 60, (int) req.get("top_k"));
		assertEquals("min_p reflects user value", 0.05, (double) req.get("min_p"), 0.001);
		assertEquals("repeat_penalty reflects user value", 1.1, (double) req.get("repeat_penalty"), 0.001);
		assertEquals("repeat_last_n reflects user value", 100, (int) req.get("repeat_last_n"));

		/// typical_p is the ONE chatOptions value that must NOT reach the request, and this assertion
		/// is deliberately inverted from the ones above. Ollama REMOVED the parameter and Azure never
		/// accepted it, so ChatUtil.applyOllamaUpstreamOptions no longer emits it. Measured
		/// 2026-09-23: it is FATAL on the PROXIED path (LiteLLM maps it into Ollama's `options` and
		/// 0.34.2 answers HTTP 400 "typical_p is no longer supported") and merely IGNORED as a
		/// top-level key on native /api/chat. chatOptions above still SETS 0.95,
		/// so this cannot pass vacuously - the value exists and must simply not be copied across.
		/// Chat.chatInternal additionally prunes it from the wire, which covers sessions persisted
		/// before the removal; see TestUpstreamWireEmission REMOVED_EXTENSIONS for both halves.
		assertEquals("typical_p must NOT be applied - Ollama removed the parameter and 400s the"
			+ " request; the field stays at the openaiRequest default",
			0.0, (double) req.get("typical_p"), 0.001);

		logger.info("Test passed: user chatOptions reach the request, no defaults-in-options override");
	}

	/// Test: think=false with live LLM - response should not contain <think> tags
	@Test
	public void TestThinkFalseLiveCall() {
		logger.info("Test: think=false with live LLM call - no <think> tags in response");
		BaseRecord testUser = getTestUser();
		LLMServiceEnumType llmType = LLMServiceEnumType.valueOf(testProperties.getProperty("test.llm.type").toUpperCase());
		String cfgName = llmType.toString() + " Think False Live.chat";
		BaseRecord cfg = OlioTestUtil.getChatConfig(testUser, llmType, cfgName, testProperties);
		assertNotNull("Chat config is null", cfg);

		BaseRecord opts = ensureChatOptions(cfg);
		opts.setValue("think", false);
		opts.setValue("temperature", 0.3);
		cfg.setValue("stream", false);
		IOSystem.getActiveContext().getAccessPoint().update(testUser, cfg);

		Chat chat = new Chat(testUser, cfg, null);
		OpenAIRequest req = chat.newRequest(chat.getModel());
		req.setStream(false);
		chat.newMessage(req, "You are a brief assistant.", Chat.systemRole);
		chat.newMessage(req, "Say exactly: THINK_TEST_OK");
		OpenAIResponse resp = chat.chat(req);

		assertNotNull("Response should not be null", resp);
		assertNotNull("Response message should not be null", resp.getMessage());
		String content = resp.getMessage().getContent();
		assertNotNull("Response content should not be null", content);
		assertTrue("Response should not be empty", content.length() > 0);

		// With think=false, output should NOT contain thinking tags
		assertFalse("Output should not contain <think> tags when think=false",
			content.contains("<think>"));

		logger.info("Think=false live response: " + content);
		logger.info("Test passed: think=false suppresses thinking in live LLM call");
	}
}
