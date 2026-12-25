package org.cote.accountmanager.objects.tests;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.Map;

import org.cote.accountmanager.io.IOSystem;
import org.cote.accountmanager.io.ParameterList;
import org.cote.accountmanager.io.Query;
import org.cote.accountmanager.io.QueryUtil;
import org.cote.accountmanager.olio.OlioUtil;
import org.cote.accountmanager.olio.llm.Chat;
import org.cote.accountmanager.olio.llm.ChatRequest;
import org.cote.accountmanager.olio.llm.ChatUtil;
import org.cote.accountmanager.olio.llm.LLMServiceEnumType;
import org.cote.accountmanager.olio.llm.OpenAIRequest;
import org.cote.accountmanager.olio.picturebook.PictureBookUtil;
import org.cote.accountmanager.objects.tests.olio.OlioTestUtil;
import org.cote.accountmanager.olio.schema.OlioModelNames;
import org.cote.accountmanager.record.BaseRecord;
import org.cote.accountmanager.record.RecordFactory;
import org.cote.accountmanager.schema.FieldNames;
import org.cote.accountmanager.schema.ModelNames;
import org.cote.accountmanager.schema.type.ConnectionDialectEnumType;
import org.cote.accountmanager.schema.type.ConnectionUpstreamEnumType;
import org.cote.accountmanager.util.PageIndexUtil;
import org.junit.After;
import org.junit.Test;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;

/**
 * KI-72 ACCEPTANCE TEST. DETERMINISTIC, no GPU and no live LLM.
 *
 * <p>Drives the REAL {@code Chat.chat()} path against a local {@code com.sun.net.httpserver}
 * capture server (the pattern in {@code TestTierBTracingUnit#headerOverload_threeArgNoExtraS},
 * extended to record the request BODY off the socket) and asserts on the <b>exact bytes AM7 put
 * on the wire</b>. Asserting the captured body rather than the returned {@code OpenAIResponse} is
 * deliberate: the assertions then hold whatever the fake server answers, so a null/garbage
 * completion cannot mask a wire-level regression.</p>
 *
 * <p>The connections are PERSISTED (the pattern in
 * {@code TestLiteLLMOllamaProxy#createPersistedConnection}) and read back with {@code dialect} AND
 * {@code upstream} explicitly projected, because {@code Chat.configureChat} re-queries the
 * connection by FK id and resolves both axes from THAT row - a value set only on an in-memory
 * record would never be seen.</p>
 *
 * <pre>
 * Case A  dialect=OPENAI_COMPAT, upstream=OLLAMA  (the KI-72 fix: Ollama behind a LiteLLM proxy)
 * Case B  dialect=OPENAI_COMPAT, upstream unset   (the Azure case: nothing Ollama-only may be sent)
 * Case C  dialect=OLLAMA                          (native wire shape: sampling params INSIDE `options`,
 *                                                  `think` top-level - Ollama ignores top-level copies)
 * Case C2 dialect=OLLAMA, chatOptions at defaults (the default values must reach `options` too)
 * Case D  dialect=OLLAMA + an analyze/keyframe path that overrides the token value
 * </pre>
 *
 * <p><b>Case B is the non-vacuous half and matters as much as A.</b> If A passed and B also sent
 * the extensions, the change would simply be "always emit", which is the very thing KI-72
 * forbids: {@code OPENAI_COMPAT} also fronts Azure OpenAI, which rejects unknown parameters.</p>
 *
 * <p><b>Case D</b> guards the deliberate per-path overrides. {@code Chat.applyAnalyzeOptions}
 * calls {@code applyChatOptions} FIRST (which now emits {@code num_ctx} from chatOptions) and THEN
 * writes the analyze CONTEXT over the resolved token field. If the new {@code num_ctx} emission
 * landed after it, an analyze call would silently run at the full conversational context - a
 * regression in cost and latency that nothing else would surface. The per-call OUTPUT caps
 * (title 200, scene 256, keyframe {@code KEYFRAME_MAX_TOKENS}, the evaluators) go through
 * {@code ChatUtil.getOutputCapField} instead, which is empty on native Ollama: now that
 * {@code num_ctx} is honored inside {@code options}, writing a cap there would shrink the
 * context window. D asserts the keyframe cap leaves {@code num_ctx} alone on native Ollama and
 * still lands in {@code max_tokens} on the proxied dialect.</p>
 */
public class TestUpstreamWireEmission extends BaseTest {

	/// Distinctive on purpose: not the openaiRequest model default (2048), not the chatOptions
	/// default (8192), not Chat.ANALYZE_NUM_CTX (8192), and not the 40960 pinned on the LiteLLM
	/// model entry. If this exact number appears on the wire it can only have come from chatOptions.
	private static final int DISTINCT_NUM_CTX = 12288;
	private static final int DISTINCT_MAX_TOKENS = 1777;
	private static final int DISTINCT_TOP_K = 37;
	private static final int DISTINCT_REPEAT_LAST_N = 71;
	private static final int DISTINCT_NUM_GPU = 3;
	private static final double DISTINCT_REPEAT_PENALTY = 1.13;
	private static final double DISTINCT_TYPICAL_P = 0.83;
	private static final double DISTINCT_MIN_P = 0.07;

	/// Deliberately short: every case talks to a local socket that answers instantly, so the only
	/// thing this bounds is how long a broken case stalls before failing.
	private static final int REQUEST_TIMEOUT_SEC = 20;

	/// Every Ollama-only extension the KI-72 block emits. Case B asserts ALL of these are absent.
	private static final String[] OLLAMA_EXTENSIONS = {
		"num_ctx", "top_k", "repeat_penalty", "min_p", "repeat_last_n", "num_gpu"
	};
	/// The same list without num_ctx, which case A splits out into its own test (see caseA2).
	private static final String[] OLLAMA_EXTENSIONS_EXCEPT_NUM_CTX = {
		"top_k", "repeat_penalty", "min_p", "repeat_last_n", "num_gpu"
	};

	/// Parameters that must NEVER reach ANY wire, on ANY upstream — a strictly stronger rule than
	/// the OLLAMA_EXTENSIONS split above, which only says "Ollama yes, Azure no".
	///
	/// `typical_p` WAS an emitted Ollama extension and was removed 2026-09-23: Ollama deleted the
	/// parameter and Azure never accepted it, so no upstream tolerates it and there is no gate to
	/// key on.
	///
	/// WHERE IT ACTUALLY BREAKS (measured; the effect is not uniform, and an earlier revision of
	/// this comment overstated it): FATAL on the PROXIED path, where LiteLLM maps it into Ollama's
	/// native `options` object and 0.34.2 answers HTTP 400 "typical_p is no longer supported";
	/// IGNORED on the native path, where AM7 writes it as a top-level key on /api/chat. The native
	/// path was never at risk. These cases assert absence everywhere regardless, because the
	/// parameter is dead and the wire is the same either way.
	///
	/// It is asserted ABSENT in every case, including the Ollama-upstream ones that still receive
	/// the rest of the extensions. NOTE both fixtures deliberately still SET typical_p in
	/// chatOptions, and neutralizeSessionExtensions deliberately does NOT zero it — so a value is
	/// always available to leak and none of these assertions can pass vacuously.
	private static final String[] REMOVED_EXTENSIONS = { "typical_p" };

	/// Shared rationale for every REMOVED_EXTENSIONS assertion.
	private static final String WHY_REMOVED = "REMOVED PARAMETER: Ollama deleted `typical_p` and"
		+ " rejects the whole request with HTTP 400 \"typical_p is no longer supported\"; Azure rejects"
		+ " unknown parameters too. It must not reach any wire. Two things keep it off and BOTH are"
		+ " required: ChatUtil.applyOllamaUpstreamOptions no longer sets it, and Chat.chatInternal"
		+ " prunes it unconditionally so sessions PERSISTED BEFORE that change do not keep sending it.";

	private HttpServer server = null;
	/// path -> captured request body, exactly as read off the socket.
	private final Map<String, String> captured = new ConcurrentHashMap<>();

	@After
	public void stopCaptureServer() {
		if (server != null) {
			server.stop(0);
			server = null;
		}
	}

	/// Bind 127.0.0.1:<ephemeral> and serve BOTH transport routes Chat.getServiceUrl can build:
	/// /v1/chat/completions (OPENAI_COMPAT) and /api/chat (native OLLAMA). The response is the
	/// minimal terminating frame for each wire format so chat() returns promptly instead of
	/// waiting out the latch.
	private String startCaptureServer() throws Exception {
		server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
		server.createContext("/v1/chat/completions", ex -> {
			try {
				captured.put("/v1/chat/completions", readAll(ex.getRequestBody()));
				byte[] body = ("data: {\"choices\":[{\"delta\":{\"role\":\"assistant\",\"content\":\"OK\"}}]}\n"
					+ "data: [DONE]\n").getBytes(StandardCharsets.UTF_8);
				ex.getResponseHeaders().add("Content-Type", "text/event-stream");
				ex.sendResponseHeaders(200, body.length);
				ex.getResponseBody().write(body);
			} catch (Exception e) {
				logger.error("capture /v1/chat/completions handler error", e);
			} finally {
				ex.close();
			}
		});
		server.createContext("/api/chat", ex -> {
			try {
				captured.put("/api/chat", readAll(ex.getRequestBody()));
				/// Native Ollama streams bare JSON lines; done=true terminates processStreamChunk.
				byte[] body = ("{\"message\":{\"role\":\"assistant\",\"content\":\"OK\"},\"done\":true}\n")
					.getBytes(StandardCharsets.UTF_8);
				ex.getResponseHeaders().add("Content-Type", "application/x-ndjson");
				ex.sendResponseHeaders(200, body.length);
				ex.getResponseBody().write(body);
			} catch (Exception e) {
				logger.error("capture /api/chat handler error", e);
			} finally {
				ex.close();
			}
		});
		server.setExecutor(null);
		server.start();
		return "http://127.0.0.1:" + server.getAddress().getPort();
	}

	private static String readAll(InputStream in) {
		try (ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
			byte[] buf = new byte[4096];
			int r;
			while ((r = in.read(buf)) != -1) {
				bos.write(buf, 0, r);
			}
			return new String(bos.toByteArray(), StandardCharsets.UTF_8);
		} catch (Exception e) {
			return null;
		}
	}

	/// PERSIST a system.connection carrying BOTH axes, then read it back with both explicitly
	/// projected and assert they actually stored. Modeled on
	/// TestLiteLLMOllamaProxy.createPersistedConnection, which explains why persistence is required
	/// rather than incidental; `upstream` is added here for the same reason `dialect` is there.
	private BaseRecord persistConnection(BaseRecord user, String name, String serverUrl,
			ConnectionDialectEnumType dialect, ConnectionUpstreamEnumType upstream) throws Exception {
		ParameterList plist = ParameterList.newParameterList(FieldNames.FIELD_PATH, "~/Chat");
		plist.parameter(FieldNames.FIELD_NAME, name);
		BaseRecord c = IOSystem.getActiveContext().getFactory()
			.newInstance(ModelNames.MODEL_CONNECTION, user, null, plist);
		assertNotNull("connection factory newInstance returned null", c);
		c.set("serverUrl", serverUrl);
		c.set("requestTimeout", REQUEST_TIMEOUT_SEC);
		/// LLM tier 2: the test's own connection is enabled (the /System llm master is not auto-enabled).
		c.set(FieldNames.FIELD_ENABLED, true);
		c.set(FieldNames.FIELD_DIALECT, dialect);
		if (upstream != null) {
			c.set(FieldNames.FIELD_UPSTREAM, upstream);
		}
		BaseRecord created = IOSystem.getActiveContext().getAccessPoint().create(user, c);
		assertNotNull("AccessPoint.create returned null for system.connection '" + name + "'", created);

		long connId = created.get(FieldNames.FIELD_ID);
		Query cq = QueryUtil.createQuery(ModelNames.MODEL_CONNECTION, FieldNames.FIELD_ID, connId);
		cq.setRequest(new String[] { FieldNames.FIELD_ID, FieldNames.FIELD_GROUP_ID, "serverUrl",
			"requestTimeout", "apiKey", FieldNames.FIELD_DIALECT, FieldNames.FIELD_UPSTREAM });
		cq.setCache(false);
		BaseRecord back = IOSystem.getActiveContext().getAccessPoint().find(user, cq);
		assertNotNull("persisted connection id=" + connId + " could not be read back", back);
		assertEquals("system.connection.dialect did not persist", dialect, back.getEnum(FieldNames.FIELD_DIALECT));
		ConnectionUpstreamEnumType backUp = back.getEnum(FieldNames.FIELD_UPSTREAM);
		if (upstream != null) {
			assertEquals("system.connection.upstream did not persist - without it the connection"
				+ " falls back to the dialect inference and this test would prove the wrong path",
				upstream, backUp);
		}
		logger.info("[KI-72][WIRE] connection '" + name + "' id=" + connId + " dialect="
			+ back.getEnum(FieldNames.FIELD_DIALECT) + " upstream=" + backUp + " url=" + serverUrl);
		return back;
	}

	/// chatConfig IN MEMORY (Chat reads only its fields, never its id) with DISTINCTIVE chatOptions.
	/// serviceType is deliberately left at its schema default (OPENAI) so the connection's dialect
	/// is the only thing that can produce a working transport - the same self-enforcing setup
	/// TestLiteLLMOllamaProxy documents.
	private BaseRecord chatConfigWithDistinctOptions(BaseRecord user, String name) throws Exception {
		ParameterList plist = ParameterList.newParameterList(FieldNames.FIELD_PATH, "~/Chat");
		plist.parameter(FieldNames.FIELD_NAME, name);
		BaseRecord cfg = IOSystem.getActiveContext().getFactory()
			.newInstance(OlioModelNames.MODEL_CHAT_CONFIG, user, null, plist);
		assertNotNull("chatConfig factory newInstance returned null", cfg);
		/// A model name that trips none of getMaxTokenField's per-model nuances ("o..." ->
		/// max_completion_tokens, "gpt-5..." -> no token field at all).
		cfg.set("model", "qwen3:8b");
		cfg.set("stream", false);

		BaseRecord opts = cfg.get("chatOptions");
		if (opts == null) {
			opts = RecordFactory.newInstance(OlioModelNames.MODEL_CHAT_OPTIONS);
			cfg.set("chatOptions", opts);
		}
		opts.set("num_ctx", DISTINCT_NUM_CTX);
		opts.set("max_tokens", DISTINCT_MAX_TOKENS);
		opts.set("top_k", DISTINCT_TOP_K);
		opts.set("repeat_penalty", DISTINCT_REPEAT_PENALTY);
		opts.set("typical_p", DISTINCT_TYPICAL_P);
		opts.set("min_p", DISTINCT_MIN_P);
		opts.set("repeat_last_n", DISTINCT_REPEAT_LAST_N);
		opts.set("num_gpu", DISTINCT_NUM_GPU);
		opts.set("temperature", 0.61);
		return cfg;
	}

	/// The OpenAIRequest the last dispatchAndCapture() handed to chat(), i.e. the request state
	/// BEFORE Chat.chatInternal prunes it into the wire copy. Comparing this against the captured
	/// body is what distinguishes "applyChatOptions never set the field" from "chatInternal set it
	/// and then pruned it off the wire" - two very different defects with one identical symptom.
	private OpenAIRequest lastRequest = null;

	/// Run one real chat() against the capture server and return the parsed wire body.
	private JsonNode dispatchAndCapture(String path, BaseRecord user, BaseRecord cfg,
			LLMServiceEnumType expectService, ConnectionUpstreamEnumType expectUpstream) throws Exception {
		Chat chat = new Chat(user, cfg, null);
		assertEquals("Chat resolved the wrong wire dialect", expectService, chat.getServiceType());
		assertEquals("Chat resolved the wrong upstream family", expectUpstream, chat.getUpstream());

		OpenAIRequest req = chat.newRequest(chat.getModel());
		req.setStream(false); /// buffer mode: chat() blocks
		/// EXPLICITLY populate `think` with false. Chat.chatInternal's keepThink gate is
		/// (upstream == OLLAMA && req.hasField("think")), and applyOllamaUpstreamOptions only emits
		/// `think` when it is TRUE - so `think:false` reaching the wire depends entirely on the
		/// upstream half of that gate. This is exactly what a chatConfig that wants thinking OFF on a
		/// hybrid reasoning model (qwen3) does; see TestLiteLLMOllamaProxy testD.
		req.set("think", false);
		chat.newMessage(req, "ping", Chat.userRole);
		return dispatchPrepared(path, chat, req);
	}

	/// Dispatch a request the CALLER prepared (so cases that must NOT touch `think`, or that hand in a
	/// deserialized "resumed session" request, can share the capture/parse path).
	private JsonNode dispatchPrepared(String path, Chat chat, OpenAIRequest req) throws Exception {
		assertEquals("Chat built the wrong transport URL",
			chat.getServerUrl() + path, chat.getServiceUrl(req));

		lastRequest = req;
		captured.remove(path);
		chat.chat(req);

		String body = captured.get(path);
		assertNotNull("the capture server recorded NO request body at " + path
			+ " - AM7 never dispatched, so there is nothing to assert about the wire", body);
		logger.info("[KI-72][WIRE] " + path + " captured body = " + body);
		return new ObjectMapper().readTree(body);
	}

	private static void assertHas(JsonNode n, String field, String why) {
		assertTrue("wire body is MISSING `" + field + "` - " + why, n.has(field));
	}

	private static void assertHasNot(JsonNode n, String field, String why) {
		assertFalse("wire body CONTAINS `" + field + "` - " + why, n.has(field));
	}

	/// CASE A, part 1 - the KI-72 fix, everything EXCEPT num_ctx.
	/// dialect=OPENAI_COMPAT + upstream=OLLAMA: an Ollama reached through a LiteLLM proxy must
	/// receive think:false, every other Ollama extension, and max_tokens.
	///
	/// SPLIT FROM PART 2 DELIBERATELY, and not to make anything pass: JUnit stops a method at its
	/// first failed assertion, so a single combined case would report only `num_ctx` and say nothing
	/// about whether the other eight parameters landed. Split, the run states exactly which half of
	/// the fix reaches the wire. Both halves keep their full strength.
	@Test
	public void caseA1_openAiCompatWithOllamaUpstream_sendsExtensionsAndThink() throws Exception {
		String base = startCaptureServer();
		String nonce = UUID.randomUUID().toString().substring(0, 8);
		BaseRecord user = getCreateUser("ki72WireUserA");
		assertNotNull("test user is null", user);

		BaseRecord conn = persistConnection(user, "KI72 A1 Conn " + nonce, base,
			ConnectionDialectEnumType.OPENAI_COMPAT, ConnectionUpstreamEnumType.OLLAMA);
		BaseRecord cfg = chatConfigWithDistinctOptions(user, "KI72 A1 " + nonce);
		cfg.set("connection", conn);

		JsonNode body = dispatchAndCapture("/v1/chat/completions", user, cfg,
			LLMServiceEnumType.OPENAI_COMPAT, ConnectionUpstreamEnumType.OLLAMA);

		/// `think` must be present AND false. Present-and-true would be a different bug (thinking
		/// back on); absent means the upstream gate dropped it and a chatConfig that turned thinking
		/// off gets it back the moment it is repointed at a proxy.
		assertHas(body, "think", "KI-72: `think` is an Ollama extension and must survive on a proxied"
			+ " Ollama upstream, or a chatConfig that deliberately set think:false gets thinking back ON");
		assertFalse("`think` must be false, not true", body.get("think").asBoolean());

		for (String f : OLLAMA_EXTENSIONS_EXCEPT_NUM_CTX) {
			assertHas(body, f, "KI-72: every Ollama extension parameter must ride on a proxied Ollama upstream");
		}
		assertEquals(DISTINCT_TOP_K, body.get("top_k").asInt());
		assertEquals(DISTINCT_REPEAT_PENALTY, body.get("repeat_penalty").asDouble(), 0.0001);
		assertEquals(DISTINCT_MIN_P, body.get("min_p").asDouble(), 0.0001);
		assertEquals(DISTINCT_REPEAT_LAST_N, body.get("repeat_last_n").asInt());
		assertEquals(DISTINCT_NUM_GPU, body.get("num_gpu").asInt());

		/// max_tokens is the OPENAI_COMPAT token field AND is additionally emitted by the Ollama
		/// block so generation terminates at the user's cap rather than running unbounded.
		assertHas(body, "max_tokens", "the resolved token field for an OPENAI_COMPAT dialect");
		assertEquals(DISTINCT_MAX_TOKENS, body.get("max_tokens").asInt());

		/// ...but the REMOVED parameter must be absent even here, on the very path that receives
		/// every other extension. chatOptions carries typical_p=0.83, so this cannot pass vacuously.
		for (String f : REMOVED_EXTENSIONS) {
			assertHasNot(body, f, WHY_REMOVED);
		}

		/// The extensions must ride at the TOP LEVEL - there is no `options` sub-object on this wire.
		assertHasNot(body, "options", "the Ollama OpenAI-compatible endpoint has no `options`"
			+ " sub-object; applyOllamaUpstreamOptions strips it and promotes the extensions");
		logger.info("[KI-72][WIRE][A1] PASS");
	}

	/// CASE A, part 2 - THE HEADLINE KI-72 ACCEPTANCE CRITERION: `num_ctx` must reach the wire, at
	/// the chatOptions value, on a proxied Ollama upstream.
	///
	/// This is the parameter KI-72 is named for. It also pins the MECHANISM, so a failure here is
	/// self-diagnosing: it asserts that applyChatOptions DID put num_ctx on the OpenAIRequest and
	/// then asserts it survived onto the wire. If the first passes and the second fails, the value
	/// was set and then PRUNED, which points at Chat.chatInternal's token-field prune
	/// (`ignoreFields.addAll({num_ctx, max_tokens, max_completion_tokens} minus tokField)`) - a
	/// DIALECT-keyed filter that was not re-keyed on the upstream family. For an OPENAI_COMPAT
	/// dialect ChatUtil.getMaxTokenField resolves "max_tokens", so "num_ctx" lands in the prune
	/// list and applyOllamaUpstreamOptions' new `req.set("num_ctx", ...)` is stripped off the wire
	/// copy. Measured live: a body num_ctx ALWAYS wins over the value pinned on the LiteLLM model
	/// entry and is NOT dropped by drop_params, so the parameter genuinely is the working channel -
	/// AM7 just is not sending it.
	@Test
	public void caseA2_openAiCompatWithOllamaUpstream_sendsNumCtx() throws Exception {
		String base = startCaptureServer();
		String nonce = UUID.randomUUID().toString().substring(0, 8);
		BaseRecord user = getCreateUser("ki72WireUserA");
		assertNotNull("test user is null", user);

		BaseRecord conn = persistConnection(user, "KI72 A2 Conn " + nonce, base,
			ConnectionDialectEnumType.OPENAI_COMPAT, ConnectionUpstreamEnumType.OLLAMA);
		BaseRecord cfg = chatConfigWithDistinctOptions(user, "KI72 A2 " + nonce);
		cfg.set("connection", conn);

		JsonNode body = dispatchAndCapture("/v1/chat/completions", user, cfg,
			LLMServiceEnumType.OPENAI_COMPAT, ConnectionUpstreamEnumType.OLLAMA);

		/// Mechanism, half 1: the request AM7 built really does carry it.
		assertNotNull(lastRequest);
		assertTrue("applyChatOptions did not even put num_ctx on the OpenAIRequest for a proxied"
			+ " Ollama upstream - the defect is in ChatUtil.applyOllamaUpstreamOptions, not in the"
			+ " wire prune", lastRequest.hasField("num_ctx"));
		assertEquals("the request carries the wrong num_ctx", DISTINCT_NUM_CTX,
			(int) (Integer) lastRequest.get("num_ctx"));

		/// Mechanism, half 2: it must survive onto the wire.
		assertHas(body, "num_ctx", "KI-72 NOT MET: an Ollama upstream behind an OPENAI_COMPAT proxy"
			+ " must receive num_ctx. The value IS on the OpenAIRequest (asserted above) but is"
			+ " absent from the captured body, so Chat.chatInternal pruned it: its token-field"
			+ " ignore-list is keyed on the wire DIALECT (getMaxTokenField -> \"max_tokens\" for"
			+ " OPENAI_COMPAT) and therefore prunes \"num_ctx\", undoing"
			+ " applyOllamaUpstreamOptions. The model then silently runs at whatever the proxy or the"
			+ " server defaults to - which is the original KI-72 symptom, unfixed on the wire.");
		assertEquals("num_ctx must carry the chatOptions value, not a default",
			DISTINCT_NUM_CTX, body.get("num_ctx").asInt());
		logger.info("[KI-72][WIRE][A2] PASS");
	}

	/// CASE A3 - THE DEFAULT num_gpu ON THE PROXIED PATH. dialect=OPENAI_COMPAT + upstream=OLLAMA
	/// with chatOptions at its schema defaults: `num_gpu` must be ABSENT from the body while the
	/// other extensions still ride at their default values.
	///
	/// This is the exact configuration that ran the 2026-10-02 Ourselves.doc extraction on CPU: the
	/// org-3 contentAnalysis chatOptions never stored num_gpu, the row read back the then-default 1,
	/// applyOllamaUpstreamOptions emitted it, and LiteLLM copied it into Ollama `options` - one GPU
	/// layer for a 30b model. Unlike the native path there is no "top level is ignored" escape here.
	/// The precondition pins the schema default at 0, and the wire assertion pins that 0 means
	/// "nothing sent" rather than "send 0" (which Ollama would read as zero GPU layers).
	@Test
	public void caseA3_openAiCompatWithOllamaUpstream_defaultNumGpuIsAbsent() throws Exception {
		String base = startCaptureServer();
		String nonce = UUID.randomUUID().toString().substring(0, 8);
		BaseRecord user = getCreateUser("ki72WireUserA");
		assertNotNull("test user is null", user);

		BaseRecord conn = persistConnection(user, "KI72 A3 Conn " + nonce, base,
			ConnectionDialectEnumType.OPENAI_COMPAT, ConnectionUpstreamEnumType.OLLAMA);
		/// Built directly, NOT through chatConfigWithDistinctOptions: num_gpu must be the SCHEMA
		/// DEFAULT, untouched, or this proves nothing about what a persisted row reads back as.
		ParameterList plist = ParameterList.newParameterList(FieldNames.FIELD_PATH, "~/Chat");
		plist.parameter(FieldNames.FIELD_NAME, "KI72 A3 " + nonce);
		BaseRecord cfg = IOSystem.getActiveContext().getFactory()
			.newInstance(OlioModelNames.MODEL_CHAT_CONFIG, user, null, plist);
		assertNotNull("chatConfig factory newInstance returned null", cfg);
		cfg.set("model", "qwen3:8b");
		cfg.set("stream", false);
		cfg.set("connection", conn);
		BaseRecord opts = cfg.get("chatOptions");
		if (opts == null) {
			opts = RecordFactory.newInstance(OlioModelNames.MODEL_CHAT_OPTIONS);
			cfg.set("chatOptions", opts);
		}
		assertEquals("fixture precondition: chatOptions.num_gpu schema default must be 0 (unset) -"
			+ " a default of 1 is the one-GPU-layer trap this case exists to catch",
			0, (int) (Integer) opts.get("num_gpu"));
		assertEquals("fixture precondition: chatOptions.repeat_penalty must be the schema default",
			1.2, (double) (Double) opts.get("repeat_penalty"), 0.0001);

		JsonNode body = dispatchAndCapture("/v1/chat/completions", user, cfg,
			LLMServiceEnumType.OPENAI_COMPAT, ConnectionUpstreamEnumType.OLLAMA);

		assertHasNot(body, "num_gpu", "A3: " + WHY_DEFAULT_NUM_GPU_IS_ABSENT);
		/// Non-vacuity: the upstream gate is OPEN on this path, so the other extensions must still be
		/// there at their defaults. If they were missing too, the absence above would just mean the
		/// gate was closed, not that the default was fixed.
		assertHas(body, "think", "A3: the upstream gate must be open on this path - think:false was set"
			+ " on the request and upstream=OLLAMA keeps it");
		assertFalse("`think` must be false", body.get("think").asBoolean());
		assertHas(body, "repeat_penalty", "A3: the upstream gate must be open - repeat_penalty 1.2 is"
			+ " the chatOptions default and the default-value emission is what case C2 pins natively");
		assertEquals(1.2, body.get("repeat_penalty").asDouble(), 0.0001);
		assertHas(body, "num_ctx", "A3: num_ctx must still ride the proxied wire (caseA2)");
		assertEquals(8192, body.get("num_ctx").asInt());
		assertHas(body, "top_k", "A3: top_k 50 is the chatOptions default and must still be sent");
		assertEquals(50, body.get("top_k").asInt());
		for (String f : REMOVED_EXTENSIONS) {
			assertHasNot(body, f, WHY_REMOVED);
		}
		logger.info("[KI-72][WIRE][A3] PASS - default chatOptions put no num_gpu on the proxied wire");
	}

	/// CASE B - THE AZURE CASE, and the non-vacuous half. dialect=OPENAI_COMPAT with `upstream`
	/// unset: NOTHING Ollama-only may reach the wire. Azure OpenAI rejects unknown parameters
	/// outright ("Unknown parameter: 'think'"), so "just always emit them" is not an available fix.
	@Test
	public void caseB_openAiCompatWithNoUpstream_sendsNoOllamaExtensions() throws Exception {
		String base = startCaptureServer();
		String nonce = UUID.randomUUID().toString().substring(0, 8);
		BaseRecord user = getCreateUser("ki72WireUserB");
		assertNotNull("test user is null", user);

		/// upstream deliberately NOT asserted - the row keeps the schema default.
		BaseRecord conn = persistConnection(user, "KI72 B Conn " + nonce, base,
			ConnectionDialectEnumType.OPENAI_COMPAT, null);
		BaseRecord cfg = chatConfigWithDistinctOptions(user, "KI72 B " + nonce);
		cfg.set("connection", conn);

		JsonNode body = dispatchAndCapture("/v1/chat/completions", user, cfg,
			LLMServiceEnumType.OPENAI_COMPAT, ConnectionUpstreamEnumType.UNKNOWN);

		assertHasNot(body, "num_ctx", "KI-72 PROHIBITION: an OPENAI_COMPAT endpoint with no asserted"
			+ " upstream may be Azure OpenAI, which rejects num_ctx");
		assertHasNot(body, "think", "KI-72 PROHIBITION: `think` is Ollama-only and Azure rejects the"
			+ " parameter in ANY form - even though the request explicitly set think:false");
		for (String f : OLLAMA_EXTENSIONS) {
			assertHasNot(body, f, "KI-72 PROHIBITION: no Ollama extension may be sent to an"
				+ " OPENAI_COMPAT endpoint whose upstream is not asserted as Ollama");
		}
		for (String f : REMOVED_EXTENSIONS) {
			assertHasNot(body, f, WHY_REMOVED);
		}
		/// ...but the standard OpenAI parameters must still be there, or this case would pass
		/// vacuously by sending nothing at all.
		assertHas(body, "max_tokens", "the standard OpenAI token field must still be sent");
		assertEquals(DISTINCT_MAX_TOKENS, body.get("max_tokens").asInt());
		assertHas(body, "temperature", "standard OpenAI sampling parameters must still be sent");
		assertHas(body, "messages", "the request must still carry its messages");
		assertHas(body, "model", "the request must still carry the model");
		logger.info("[KI-72][WIRE][B] PASS");
	}

	/// The sampling/context keys native Ollama /api/chat reads ONLY from `options`. Case C asserts
	/// every one of these is INSIDE `options` at the configured value and NOT at the top level.
	/// `think` is deliberately not here: Ollama honors it at the top level and it stays there.
	/// `num_gpu` is deliberately not here either - see WHY_NUM_GPU_STAYS_TOP_LEVEL.
	private static final String[] NATIVE_OPTIONS_KEYS = {
		"num_ctx", "temperature", "top_k", "repeat_penalty", "min_p", "repeat_last_n"
	};

	/// The first cut of the wire-shape fix relocated num_gpu too, and that was a regression: inside
	/// `options` Ollama reads num_gpu as the number of layers to offload to the GPU, and chatOptions
	/// then defaulted it to 1, so every persisted row pinned the model to ONE GPU layer. Measured
	/// 2026-09-28 on the DGX Spark: gpt-oss:120b loaded 1.9 GiB of 61.9 GiB into VRAM and every
	/// PictureBook chunk aborted at the 305s latch. At the top level Ollama ignores it, which is
	/// exactly where it rode before the fix.
	///
	/// The PROXIED path had no such escape: LiteLLM copies a top-level num_gpu into Ollama `options`
	/// (measured 2026-10-02: qwen3:8b via LiteLLM at num_gpu:1 loaded 11% into VRAM; with the key
	/// ABSENT, 100%). The chatOptions default is therefore now 0, and 0 is never emitted - see
	/// caseA3 and caseC2 for the default-configuration assertions on both wires.
	private static final String WHY_NUM_GPU_STAYS_TOP_LEVEL = "`num_gpu` must NOT be nested into"
		+ " `options`: there Ollama honors it as a GPU layer count, and when chatOptions defaulted it"
		+ " to 1 that ran the model on CPU (gpt-oss:120b at 1.9 of 61.9 GiB in VRAM, 305s latch"
		+ " timeouts, 2026-09-28). An explicitly configured value stays at the top level, where native"
		+ " Ollama ignores it.";

	/// Why a chatOptions left at its defaults must put NO num_gpu on ANY wire. Ollama treats
	/// `num_gpu: 0` inside `options` as ZERO GPU layers (CPU-only), so the fix is not "send 0", it is
	/// "send nothing": ChatUtil.applyOllamaUpstreamOptions emits only when > 0, and openaiRequest's
	/// own num_gpu default is 0 so RecordSerializer's skip-when-default keeps the request's untouched
	/// field off the wire. Absent, Ollama offloads every layer that fits (measured 2026-10-02, 100%
	/// in VRAM vs 11% at num_gpu:1 through LiteLLM).
	private static final String WHY_DEFAULT_NUM_GPU_IS_ABSENT = "a chatOptions at its schema defaults"
		+ " must not put `num_gpu` on the wire AT ALL - not 1 (one GPU layer, CPU inference through"
		+ " LiteLLM, the 2026-10-02 Ourselves.doc extraction) and not 0 (Ollama reads options.num_gpu:0"
		+ " as zero layers). Absent is what lets Ollama offload everything that fits.";

	/// Assert the native /api/chat body shape: `options` is an object carrying every
	/// NATIVE_OPTIONS_KEYS member, none of them rides the top level, `think` is top-level, and the
	/// dead `typical_p` is nowhere (top level OR inside `options`, where Ollama 0.34.x would 400).
	private static JsonNode assertNativeOptionsShape(JsonNode body, String tag) {
		assertHas(body, "options", tag + ": native Ollama reads sampling/context params ONLY from the"
			+ " `options` sub-object (measured against Ollama 0.34.3, 2026-09-28); a body without it"
			+ " leaves the model running at its Modelfile defaults - JOSIEFIED ships repeat_penalty 1"
			+ " and loops");
		assertTrue(tag + ": `options` must be a JSON object", body.get("options").isObject());
		JsonNode options = body.get("options");
		for (String f : NATIVE_OPTIONS_KEYS) {
			assertHas(options, f, tag + ": native Ollama reads `" + f + "` only from `options`");
			assertHasNot(body, f, tag + ": `" + f + "` must not ALSO ride the top level - top-level"
				+ " copies are ignored by Ollama and only mislead the next reader of a captured body");
		}
		assertHas(body, "think", tag + ": `think` is honored at the TOP level of /api/chat and must stay there");
		assertHasNot(options, "think", tag + ": `think` must not be moved into `options` - this only"
			+ " applies to bodies where the caller did not put it there itself (see caseJ2)");
		assertHasNot(options, "num_gpu", tag + ": " + WHY_NUM_GPU_STAYS_TOP_LEVEL);
		/// Whether num_gpu rides the TOP level depends on the fixture: a configured value does (cases
		/// C, E1 assert presence AND value so the guard above cannot pass vacuously on a build that
		/// stopped emitting it); the schema default must not (case C2 asserts absence).
		for (String f : REMOVED_EXTENSIONS) {
			assertHasNot(body, f, WHY_REMOVED);
			assertHasNot(options, f, WHY_REMOVED + " Inside `options` Ollama 0.34.x rejects it with HTTP 400.");
		}
		return options;
	}

	/// CASE C - NATIVE WIRE SHAPE. dialect=OLLAMA. Every sampling/context parameter rides INSIDE
	/// `options` at the chatOptions value, none rides the top level, and `think` stays top-level.
	///
	/// Ollama 0.34.3 /api/chat honors num_ctx/temperature/top_k/top_p/repeat_penalty/... ONLY inside
	/// `options`; top-level copies are silently ignored (measured 2026-09-28 - the recorded AM7 body
	/// `{"num_ctx":8192,"options":{"think":false},"temperature":0.9,...}` ran the model at its
	/// Modelfile defaults, and JOSIEFIED's `repeat_penalty 1` looped). Before this fix this case
	/// pinned the top-level shape as the "native control"; that shape was the defect.
	@Test
	public void caseC_nativeOllamaDialect_nestsSamplingParamsInOptions() throws Exception {
		String base = startCaptureServer();
		String nonce = UUID.randomUUID().toString().substring(0, 8);
		BaseRecord user = getCreateUser("ki72WireUserC");
		assertNotNull("test user is null", user);

		BaseRecord conn = persistConnection(user, "KI72 C Conn " + nonce, base,
			ConnectionDialectEnumType.OLLAMA, null);
		BaseRecord cfg = chatConfigWithDistinctOptions(user, "KI72 C " + nonce);
		cfg.set("connection", conn);

		/// upstream unset + dialect OLLAMA must INFER an OLLAMA upstream, which is what keeps every
		/// pre-existing native connection (11 such rows in am7db, all with a NULL upstream column)
		/// behaving exactly as before.
		JsonNode body = dispatchAndCapture("/api/chat", user, cfg,
			LLMServiceEnumType.OLLAMA, ConnectionUpstreamEnumType.OLLAMA);

		JsonNode options = assertNativeOptionsShape(body, "C");
		assertEquals("options.num_ctx must carry the chatOptions value",
			DISTINCT_NUM_CTX, options.get("num_ctx").asInt());
		assertEquals("options.temperature must carry the chatOptions value",
			0.61, options.get("temperature").asDouble(), 0.0001);
		assertEquals(DISTINCT_TOP_K, options.get("top_k").asInt());
		assertEquals(DISTINCT_REPEAT_PENALTY, options.get("repeat_penalty").asDouble(), 0.0001);
		assertEquals(DISTINCT_MIN_P, options.get("min_p").asDouble(), 0.0001);
		assertEquals(DISTINCT_REPEAT_LAST_N, options.get("repeat_last_n").asInt());
		assertHas(body, "num_gpu", "C: a CONFIGURED num_gpu rides the top level (ignored there) - "
			+ WHY_NUM_GPU_STAYS_TOP_LEVEL);
		assertEquals("top-level num_gpu must still carry the chatOptions value - " + WHY_NUM_GPU_STAYS_TOP_LEVEL,
			DISTINCT_NUM_GPU, body.get("num_gpu").asInt());
		assertFalse("`think` must be false", body.get("think").asBoolean());

		/// KI-72 follow-up (2026-10-07, LLM lane item 7): the user-configured OUTPUT CAP now reaches
		/// native Ollama. Before, Chat.chatInternal's token-field prune stripped `max_tokens` from the
		/// native wire (tokField is num_ctx there) so generation ran unbounded (num_predict -1); the
		/// earlier revision of this case pinned that as "pre-existing behaviour, Stephen's call
		/// 2026-09-28". The parent lane's directive reversed it: chatInternal keeps `max_tokens` on
		/// the native wire COPY and ChatUtil.nestNativeOllamaOptions RENAMES it to Ollama's own
		/// `options.num_predict` - the identical translation LiteLLM performs for the proxied path
		/// (caseA2), so both Ollama paths now cap at chatOptions.max_tokens.
		assertHasNot(body, "max_tokens", "`max_tokens` is not an Ollama key; it must be RENAMED into"
			+ " options.num_predict, not left at the top level where Ollama ignores it");
		assertHasNot(options, "max_tokens", "`max_tokens` must not be moved under its own name -"
			+ " Ollama's output cap is `num_predict`");
		assertHas(options, "num_predict", "the chatOptions output cap must reach native Ollama as"
			+ " options.num_predict (KI-72 follow-up, item 7)");
		assertEquals("options.num_predict must carry the chatOptions max_tokens value",
			DISTINCT_MAX_TOKENS, options.get("num_predict").asInt());
		/// max_completion_tokens is the o-series field and must never be sent for this model.
		assertHasNot(body, "max_completion_tokens", "only the resolved token field may be sent");
		/// Non-vacuity: the body is still a real chat request.
		assertHas(body, "messages", "the request must still carry its messages");
		assertHas(body, "model", "the request must still carry the model");
		assertTrue("stream must still be forced true on the wire", body.get("stream").asBoolean());
		logger.info("[KI-72][WIRE][C] PASS options=" + options);
	}

	/// CASE C2 - THE DEFAULT-CONFIGURATION CASE, and the one that fails if the nesting is done by
	/// attaching a typed olio.llm.chatOptions record instead of on the serialized body.
	///
	/// RecordSerializer omits INT/DOUBLE fields equal to the model's SCHEMA default. A chatOptions
	/// left at its defaults carries num_ctx 8192, repeat_penalty 1.2, top_k 50 - so a nested
	/// chatOptions record would serialize as `"options":{}` and the wire would be exactly as broken
	/// as before, for exactly the configuration Stephen recorded (`"num_ctx":8192`). This case runs
	/// a chatOptions at its defaults and asserts those values reach `options`.
	@Test
	public void caseC2_nativeOllamaDialect_chatOptionsDefaultsReachOptions() throws Exception {
		String base = startCaptureServer();
		String nonce = UUID.randomUUID().toString().substring(0, 8);
		BaseRecord user = getCreateUser("ki72WireUserC");
		assertNotNull("test user is null", user);

		BaseRecord conn = persistConnection(user, "KI72 C2 Conn " + nonce, base,
			ConnectionDialectEnumType.OLLAMA, null);
		/// Built directly, NOT through chatConfigWithDistinctOptions: this fixture must carry the
		/// chatOptions SCHEMA DEFAULTS, untouched.
		ParameterList plist = ParameterList.newParameterList(FieldNames.FIELD_PATH, "~/Chat");
		plist.parameter(FieldNames.FIELD_NAME, "KI72 C2 " + nonce);
		BaseRecord cfg = IOSystem.getActiveContext().getFactory()
			.newInstance(OlioModelNames.MODEL_CHAT_CONFIG, user, null, plist);
		assertNotNull("chatConfig factory newInstance returned null", cfg);
		cfg.set("model", "qwen3:8b");
		cfg.set("stream", false);
		cfg.set("connection", conn);
		BaseRecord opts = cfg.get("chatOptions");
		if (opts == null) {
			opts = RecordFactory.newInstance(OlioModelNames.MODEL_CHAT_OPTIONS);
			cfg.set("chatOptions", opts);
		}
		/// PRECONDITION: the fixture really is at the chatOptions schema defaults, so the values
		/// asserted below can only be the defaults surviving the trip and not something this test set.
		assertEquals("fixture precondition: chatOptions.num_ctx must be the schema default",
			8192, (int) (Integer) opts.get("num_ctx"));
		assertEquals("fixture precondition: chatOptions.repeat_penalty must be the schema default",
			1.2, (double) (Double) opts.get("repeat_penalty"), 0.0001);
		assertEquals("fixture precondition: chatOptions.top_k must be the schema default",
			50, (int) (Integer) opts.get("top_k"));
		assertEquals("fixture precondition: chatOptions.num_gpu schema default must be 0 (unset) -"
			+ " a default of 1 is the one-GPU-layer trap", 0, (int) (Integer) opts.get("num_gpu"));

		JsonNode body = dispatchAndCapture("/api/chat", user, cfg,
			LLMServiceEnumType.OLLAMA, ConnectionUpstreamEnumType.OLLAMA);

		JsonNode options = assertNativeOptionsShape(body, "C2");
		assertHasNot(body, "num_gpu", "C2: " + WHY_DEFAULT_NUM_GPU_IS_ABSENT);
		assertEquals("options.num_ctx must carry the chatOptions DEFAULT (8192) - if this is missing the"
			+ " nesting was done through a typed record and RecordSerializer's skip-when-default dropped it",
			8192, options.get("num_ctx").asInt());
		assertEquals("options.repeat_penalty must carry the chatOptions DEFAULT (1.2) - the exact value"
			+ " whose absence made JOSIEFIED (Modelfile repeat_penalty 1) loop",
			1.2, options.get("repeat_penalty").asDouble(), 0.0001);
		assertEquals("options.top_k must carry the chatOptions DEFAULT (50)",
			50, options.get("top_k").asInt());
		assertEquals("options.temperature must carry the chatOptions DEFAULT (1.0)",
			1.0, options.get("temperature").asDouble(), 0.0001);
		/// Item 7: the chatOptions DEFAULT max_tokens (4096) differs from the openaiRequest schema
		/// default (2048), so it serializes and must arrive as options.num_predict.
		assertEquals("fixture precondition: chatOptions.max_tokens must be the schema default",
			4096, (int) (Integer) opts.get("max_tokens"));
		assertHas(options, "num_predict", "C2: the default chatOptions output cap must reach native Ollama");
		assertEquals(4096, options.get("num_predict").asInt());
		assertHasNot(body, "max_tokens", "C2: renamed, not duplicated");
		logger.info("[KI-72][WIRE][C2] PASS options=" + options);
	}

	/// CASE D - the deliberate per-path token overrides must SURVIVE the new num_ctx emission.
	///
	/// Exercises the REAL private Chat.applyAnalyzeOptions (reflection, the idiom
	/// TestTierBTracingUnit uses for buildTracingHeaders) and the REAL private
	/// Chat.buildKeyframeRequest. Both call applyChatOptions FIRST - which now emits num_ctx from
	/// chatOptions - and THEN write their own value over the resolved token field. On the native
	/// OLLAMA path that field IS num_ctx, so ordering is the whole question: if the new emission
	/// ran last, an analyze call would quietly run at the full conversational context.
	@Test
	public void caseD_nativeOllamaAnalyzeAndKeyframeOverridesSurvive() throws Exception {
		String base = startCaptureServer();
		String nonce = UUID.randomUUID().toString().substring(0, 8);
		BaseRecord user = getCreateUser("ki72WireUserD");
		assertNotNull("test user is null", user);

		BaseRecord conn = persistConnection(user, "KI72 D Conn " + nonce, base,
			ConnectionDialectEnumType.OLLAMA, null);
		BaseRecord cfg = chatConfigWithDistinctOptions(user, "KI72 D " + nonce);
		cfg.set("connection", conn);

		Chat chat = new Chat(user, cfg, null);
		assertEquals(LLMServiceEnumType.OLLAMA, chat.getServiceType());
		assertEquals(ConnectionUpstreamEnumType.OLLAMA, chat.getUpstream());
		assertEquals("precondition: the native token field must be num_ctx, which is what makes this"
			+ " test about the new emission at all", "num_ctx",
			ChatUtil.getMaxTokenField(cfg, LLMServiceEnumType.OLLAMA));

		/// A plain chat request first, to prove the fixture really does carry the distinctive value
		/// that the analyze path must then override (otherwise D could pass vacuously).
		OpenAIRequest plain = chat.newRequest(chat.getModel());
		chat.newMessage(plain, "hello there", Chat.userRole);
		chat.newMessage(plain, "hi, how can I help?", Chat.assistantRole);
		assertEquals("precondition: a normal request carries the chatOptions num_ctx",
			DISTINCT_NUM_CTX, (int) (Integer) plain.get("num_ctx"));

		/// --- analyze path ---
		OpenAIRequest areq = new OpenAIRequest();
		Method m = Chat.class.getDeclaredMethod("applyAnalyzeOptions", OpenAIRequest.class, OpenAIRequest.class);
		m.setAccessible(true);
		m.invoke(chat, plain, areq);
		int analyzeNumCtx = areq.get("num_ctx");
		logger.info("[KI-72][WIRE][D] analyze num_ctx=" + analyzeNumCtx
			+ " (ANALYZE_NUM_CTX=" + Chat.ANALYZE_NUM_CTX + ", chatOptions=" + DISTINCT_NUM_CTX + ")");
		assertEquals("the analyze num_ctx override was STOMPED by the new KI-72 num_ctx emission -"
			+ " analyze calls would silently run at the full conversational context",
			Chat.ANALYZE_NUM_CTX, analyzeNumCtx);
		assertEquals("applyAnalyzeOptions must also still pin its own temperature",
			Chat.ANALYZE_TEMPERATURE, (double) (Double) areq.get("temperature"), 0.0001);

		/// The analyze path also carries an OUTPUT cap now (item 5 parity): ANALYZE_MAX_TOKENS in the
		/// dialect's cap field, which on native Ollama is max_tokens (-> options.num_predict on the wire).
		assertEquals("analyze request must carry ANALYZE_MAX_TOKENS in max_tokens on native Ollama",
			Chat.ANALYZE_MAX_TOKENS, (int) (Integer) areq.get("max_tokens"));

		/// --- keyframe path: an OUTPUT cap, which must NOT shrink the context window ---
		/// Before the wire-shape fix the keyframe cap was written into num_ctx (the only token
		/// field getMaxTokenField resolves on native Ollama) and rode top-level, where Ollama ignored
		/// it. Once num_ctx was relocated into `options` and honored, that same write would have
		/// pinned the context window to KEYFRAME_MAX_TOKENS tokens, so for a while caps were kept INERT
		/// on native Ollama (getOutputCapField returned "" there; recorded 2026-09-28).
		/// KI-72 follow-up (2026-10-07, LLM lane item 7) reverses that: getOutputCapField resolves
		/// max_tokens on native Ollama too, Chat.chatInternal keeps it on the native wire copy, and
		/// nestNativeOllamaOptions renames it to options.num_predict. The invariant this case guards is
		/// unchanged: the cap lands in the OUTPUT field and num_ctx stays at the analyze context.
		assertEquals("precondition: on native Ollama the output-cap field is now max_tokens (item 7)",
			"max_tokens", ChatUtil.getOutputCapField(cfg, LLMServiceEnumType.OLLAMA));
		assertTrue("non-vacuity: the cap and the analyze context must differ or the assertion below"
			+ " could not tell a stomp from a no-op", Chat.KEYFRAME_MAX_TOKENS != Chat.ANALYZE_NUM_CTX);
		Method kf = Chat.class.getDeclaredMethod("buildKeyframeRequest", OpenAIRequest.class, int.class);
		kf.setAccessible(true);
		OpenAIRequest kfReq = (OpenAIRequest) kf.invoke(chat, plain, 0);
		assertNotNull("buildKeyframeRequest returned null - the fixture has no formattable history,"
			+ " so this half of case D did not exercise anything", kfReq);
		int kfNumCtx = kfReq.get("num_ctx");
		logger.info("[KI-72][WIRE][D] keyframe num_ctx=" + kfNumCtx + " max_tokens=" + kfReq.get("max_tokens")
			+ " (KEYFRAME_MAX_TOKENS=" + Chat.KEYFRAME_MAX_TOKENS + ", ANALYZE_NUM_CTX=" + Chat.ANALYZE_NUM_CTX + ")");
		assertEquals("the keyframe OUTPUT cap was written into num_ctx on native Ollama - that shrinks"
			+ " the model's context window to " + Chat.KEYFRAME_MAX_TOKENS + " tokens",
			Chat.ANALYZE_NUM_CTX, kfNumCtx);
		assertEquals("native keyframe request must carry its output cap in max_tokens (item 7)",
			Chat.KEYFRAME_MAX_TOKENS, (int) (Integer) kfReq.get("max_tokens"));

		/// CONTROL - the same keyframe builder on a PROXIED dialect (OPENAI_COMPAT, upstream OLLAMA)
		/// must apply the cap to max_tokens and leave num_ctx at the ANALYZE context. Item 5 parity:
		/// applyAnalyzeOptions now pins num_ctx = ANALYZE_NUM_CTX on EVERY Ollama upstream, so a
		/// proxied analyze/keyframe call no longer runs at the full conversational chatOptions.num_ctx
		/// (the earlier revision of this control asserted DISTINCT_NUM_CTX here - that was the
		/// native/proxied asymmetry item 5 removes).
		BaseRecord pconn = persistConnection(user, "KI72 D Proxied Conn " + nonce, base,
			ConnectionDialectEnumType.OPENAI_COMPAT, ConnectionUpstreamEnumType.OLLAMA);
		BaseRecord pcfg = chatConfigWithDistinctOptions(user, "KI72 D Proxied " + nonce);
		pcfg.set("connection", pconn);
		Chat pchat = new Chat(user, pcfg, null);
		assertEquals(LLMServiceEnumType.OPENAI_COMPAT, pchat.getServiceType());
		assertEquals("max_tokens", ChatUtil.getOutputCapField(pcfg, LLMServiceEnumType.OPENAI_COMPAT));
		OpenAIRequest pplain = pchat.newRequest(pchat.getModel());
		pchat.newMessage(pplain, "hello there", Chat.userRole);
		pchat.newMessage(pplain, "hi, how can I help?", Chat.assistantRole);
		assertEquals("precondition: a normal proxied request carries the chatOptions num_ctx",
			DISTINCT_NUM_CTX, (int) (Integer) pplain.get("num_ctx"));
		OpenAIRequest pkf = (OpenAIRequest) kf.invoke(pchat, pplain, 0);
		assertNotNull("proxied buildKeyframeRequest returned null", pkf);
		assertEquals("proxied keyframe request lost its output cap - the num_ctx guard must not"
			+ " suppress max_tokens on OPENAI_COMPAT", Chat.KEYFRAME_MAX_TOKENS, (int) (Integer) pkf.get("max_tokens"));
		assertEquals("proxied keyframe request's num_ctx must be the ANALYZE context (item 5 parity),"
			+ " not the conversational chatOptions value and not the cap",
			Chat.ANALYZE_NUM_CTX, (int) (Integer) pkf.get("num_ctx"));
		logger.info("[KI-72][WIRE][D] proxied keyframe max_tokens=" + pkf.get("max_tokens")
			+ " num_ctx=" + pkf.get("num_ctx"));

		/// The Ollama extensions must STILL be applied on the analyze request - the override is
		/// scoped to the token field only.
		/// typical_p is NOT in this list: it is no longer emitted (see REMOVED_EXTENSIONS). Nor would
		/// asserting its ABSENCE here mean anything - these are hasField() checks on the request, and
		/// openaiRequestModel.json declares typical_p with a default, which new OpenAIRequest()
		/// materialises into the fieldMap, so hasField is true whether or not anything set it (the
		/// same trap the `think` correction note in Chat.chatInternal records). The meaningful
		/// assertion is on the WIRE body, and cases A1/C/E1 make it.
		for (String f : new String[] { "top_k", "repeat_penalty", "min_p", "repeat_last_n", "num_gpu" }) {
			assertTrue("analyze request lost the Ollama extension `" + f + "`", areq.hasField(f));
		}
		assertEquals(DISTINCT_TOP_K, (int) (Integer) areq.get("top_k"));
		logger.info("[KI-72][WIRE][D] PASS");
	}

	/// CONTROL, so none of the negative assertions above can be vacuous: the SAME chatOptions and
	/// the SAME serializer, but with the upstream forced to OLLAMA on a Chat whose dialect is
	/// OPENAI_COMPAT, produce a body that DOES contain the extensions - while the identical setup
	/// with upstream UNKNOWN does not. This isolates the upstream axis as the only difference.
	@Test
	public void control_upstreamAxisIsTheOnlyDifference() throws Exception {
		BaseRecord user = getCreateUser("ki72WireUserCtl");
		BaseRecord cfg = chatConfigWithDistinctOptions(user, "KI72 CTL "
			+ UUID.randomUUID().toString().substring(0, 8));

		OpenAIRequest withOllama = new OpenAIRequest();
		ChatUtil.applyChatOptions(withOllama, cfg, LLMServiceEnumType.OPENAI_COMPAT,
			ConnectionUpstreamEnumType.OLLAMA);
		OpenAIRequest withUnknown = new OpenAIRequest();
		ChatUtil.applyChatOptions(withUnknown, cfg, LLMServiceEnumType.OPENAI_COMPAT,
			ConnectionUpstreamEnumType.UNKNOWN);

		assertEquals("upstream=OLLAMA must put the chatOptions num_ctx on the request",
			DISTINCT_NUM_CTX, (int) (Integer) withOllama.get("num_ctx"));
		assertEquals("upstream=OLLAMA must put the chatOptions top_k on the request",
			DISTINCT_TOP_K, (int) (Integer) withOllama.get("top_k"));

		/// PINS THE FIRST HALF OF THE typical_p REMOVAL, INDEPENDENTLY OF THE SECOND.
		/// The wire-level cases (A1/C/E1) cannot distinguish the two halves: Chat.chatInternal prunes
		/// typical_p unconditionally, so they would still pass even if applyChatOptions started
		/// emitting it again. This assertion is at the REQUEST level, below the prune, so it is the
		/// only thing that would notice the emission coming back.
		///
		/// Asserted by VALUE, not by hasField: openaiRequestModel.json declares typical_p with a
		/// default, which new OpenAIRequest() materialises into the fieldMap, so hasField is true
		/// regardless (the trap recorded in case D). What matters is that the chatOptions value
		/// (0.83) was NOT copied across - the field stays at the openaiRequest default.
		assertFalse("applyChatOptions must NOT copy the chatOptions typical_p onto the request even on"
			+ " an OLLAMA upstream - Ollama removed the parameter and 400s the request. " + WHY_REMOVED,
			DISTINCT_TYPICAL_P == (double) (Double) withOllama.get("typical_p"));

		/// With the upstream unasserted, applyChatOptions must not touch the extensions at all: they
		/// stay at the openaiRequest schema defaults (num_ctx 2048, top_k 0), NOT the chatOptions
		/// values. This is the in-memory counterpart of case B's wire assertion.
		assertFalse("upstream=UNKNOWN must NOT apply the chatOptions num_ctx",
			DISTINCT_NUM_CTX == (int) (Integer) withUnknown.get("num_ctx"));
		assertFalse("upstream=UNKNOWN must NOT apply the chatOptions top_k",
			DISTINCT_TOP_K == (int) (Integer) withUnknown.get("top_k"));
		logger.info("[KI-72][WIRE][CONTROL] PASS - upstream=OLLAMA num_ctx=" + withOllama.get("num_ctx")
			+ " top_k=" + withOllama.get("top_k") + " vs upstream=UNKNOWN num_ctx="
			+ withUnknown.get("num_ctx") + " top_k=" + withUnknown.get("top_k"));
	}

	// ─────────────────────── CASE E - the RESUMED-SESSION path ───────────────────────

	/// PERSIST a chatConfig (unlike chatConfigWithDistinctOptions, which is in-memory on purpose).
	/// The resumed-session branch of ChatUtil.getOpenAIRequest re-reads the chatConfig through
	/// OlioUtil.getFullRecord, i.e. BY ID, so an in-memory config resolves to null there and the
	/// branch is never even entered. `think` is set TRUE in chatOptions deliberately: the emission
	/// block only writes `think` when it is truthy, so its presence on the wire cannot come from
	/// anywhere else and is unambiguous proof the block ran.
	private BaseRecord persistChatConfigWithDistinctOptions(BaseRecord user, String name,
			BaseRecord conn, LLMServiceEnumType serviceType) throws Exception {
		ParameterList plist = ParameterList.newParameterList(FieldNames.FIELD_PATH, "~/Chat");
		plist.parameter(FieldNames.FIELD_NAME, name);
		BaseRecord cfg = IOSystem.getActiveContext().getFactory()
			.newInstance(OlioModelNames.MODEL_CHAT_CONFIG, user, null, plist);
		assertNotNull("chatConfig factory newInstance returned null", cfg);
		cfg.set("model", "qwen3:8b");
		cfg.set("stream", false);
		cfg.set("serviceType", serviceType);
		cfg.set("connection", conn);

		BaseRecord opts = cfg.get("chatOptions");
		if (opts == null) {
			opts = RecordFactory.newInstance(OlioModelNames.MODEL_CHAT_OPTIONS);
			cfg.set("chatOptions", opts);
		}
		opts.set("num_ctx", DISTINCT_NUM_CTX);
		opts.set("max_tokens", DISTINCT_MAX_TOKENS);
		opts.set("top_k", DISTINCT_TOP_K);
		opts.set("repeat_penalty", DISTINCT_REPEAT_PENALTY);
		opts.set("typical_p", DISTINCT_TYPICAL_P);
		opts.set("min_p", DISTINCT_MIN_P);
		opts.set("repeat_last_n", DISTINCT_REPEAT_LAST_N);
		opts.set("num_gpu", DISTINCT_NUM_GPU);
		opts.set("temperature", 0.61);
		opts.set("think", true);

		BaseRecord created = IOSystem.getActiveContext().getAccessPoint().create(user, cfg);
		assertNotNull("AccessPoint.create returned null for olio.llm.chatConfig " + name, created);
		BaseRecord back = OlioUtil.getFullRecord(created);
		assertNotNull("the persisted chatConfig could not be read back by id", back);
		BaseRecord backOpts = back.get("chatOptions");
		assertNotNull("chatOptions did not persist with the chatConfig - the whole fixture would then"
			+ " prove nothing, since every extension value would be a schema default", backOpts);
		assertEquals("the distinctive num_ctx did not persist onto chatOptions",
			DISTINCT_NUM_CTX, (int) (Integer) backOpts.get("num_ctx"));
		return back;
	}

	/// Build a PERSISTED chatRequest with a PERSISTED session, then hand it back re-read so its
	/// `session` FK is populated. ChatUtil.getCreateChatRequest is the production path that creates
	/// the session; AccessPoint.create returns identity fields only, so the SECOND call - which
	/// finds the existing record rather than creating one - is what yields a record carrying
	/// `session`, `chatConfig` and `promptConfig`.
	private ChatRequest persistedResumableChatRequest(BaseRecord user, String name, BaseRecord cfg) {
		BaseRecord pcfg = OlioTestUtil.getPromptConfig(user, name + " Prompt");
		assertNotNull("promptConfig is null - getOpenAIRequest requires promptConfig or"
			+ " promptTemplate alongside chatConfig, so the branch under test would be skipped", pcfg);

		BaseRecord created = ChatUtil.getCreateChatRequest(user, name, cfg, pcfg);
		assertNotNull("getCreateChatRequest returned null on the CREATE pass", created);
		BaseRecord found = ChatUtil.getCreateChatRequest(user, name, cfg, pcfg);
		assertNotNull("getCreateChatRequest returned null on the FIND pass", found);
		assertNotNull("the re-read chatRequest carries no session, so getOpenAIRequest would take"
			+ " the NEW-session branch and this test would silently exercise the wrong path",
			found.get("session"));
		return new ChatRequest(found);
	}

	/// Fields that ONLY the upstream-gated extension block writes, and which therefore discriminate
	/// "the resumed-session branch applied chat options" from "it did not".
	///
	/// num_ctx IS DELIBERATELY NOT IN THIS LIST, and that omission is the whole point. On a native
	/// OLLAMA dialect getMaxTokenField resolves "num_ctx", so applyChatOptions' shared token-field
	/// route (ChatUtil.java:2276-2279) sets it REGARDLESS of the upstream. Asserting num_ctx on this
	/// path therefore proves nothing about the upstream gate. Nor does max_tokens: on the native
	/// path the token-field prune strips it off the wire (see caseC).
	private static final String[] UPSTREAM_GATED_ONLY = {
		"top_k", "repeat_penalty", "min_p", "repeat_last_n", "num_gpu"
	};
	/// Split by SCHEMA TYPE, not by convenience: openaiRequest declares top_k/repeat_last_n/num_gpu
	/// as int and repeat_penalty/typical_p/min_p as double, and BaseRecord.set dispatches on the
	/// schema's type - handing an Integer to a double field throws ClassCastException inside
	/// DoubleValueType.setValue. (Hit while writing this test.)
	private static final String[] UPSTREAM_GATED_INT = { "top_k", "repeat_last_n", "num_gpu" };
	/// typical_p is DELIBERATELY EXCLUDED here and instead written to a REAL value by
	/// neutralizeSessionExtensions - the inverse of what this list does. Zeroing it would leave the
	/// session with nothing to leak, so case E1's "absent from the wire" assertion would prove
	/// nothing. See the note at that assignment for why the value has to be written explicitly.
	private static final String[] UPSTREAM_GATED_DOUBLE = { "repeat_penalty", "min_p" };

	/// Neutralize the extension values ON THE PERSISTED SESSION, then prove the neutralization
	/// actually stuck.
	///
	/// WITHOUT THIS THE TEST CANNOT FAIL. ChatUtil.getCreateChatRequest builds the session through
	/// the NEW-session path, which already applies chat options and then persists the request - so a
	/// resumed session arrives carrying the extension values from its creation, and the wire body
	/// shows them whether or not the resumed branch re-applied anything. The first version of this
	/// test asserted mere presence and passed against the known-broken code; it was a negative
	/// result from a setup incapable of exhibiting the condition. Zeroing these first makes the
	/// resumed-session apply the ONLY thing that can put the distinctive values back.
	///
	/// It also models the real scenario for the 113 live connections: a session persisted earlier,
	/// with chatOptions edited since.
	private void neutralizeSessionExtensions(BaseRecord user, ChatRequest chatReq) throws Exception {
		OpenAIRequest sess = new OpenAIRequest(OlioUtil.getFullRecord(chatReq.get("session"), false));
		for (String f : UPSTREAM_GATED_INT) {
			sess.set(f, 0);
		}
		for (String f : UPSTREAM_GATED_DOUBLE) {
			sess.set(f, 0.0);
		}
		sess.set("think", false);
		/// ...and typical_p goes the OTHER way: explicitly WRITTEN onto the session rather than
		/// zeroed. This is what manufactures the legacy row. It cannot arise from the production path
		/// any more - getCreateChatRequest builds the session through applyChatOptions, which no
		/// longer emits typical_p, so a session created today persists 0.0 (measured: this assertion
		/// first failed with expected:<0.83> but was:<0.0>, which is the fix working). Writing it here
		/// reproduces a session persisted BEFORE the removal, which is the only shape that can still
		/// leak the parameter and therefore the only shape that exercises the Chat.chatInternal prune.
		sess.set("typical_p", DISTINCT_TYPICAL_P);
		assertTrue("saveSession did not persist the neutralized session", ChatUtil.saveSession(user, sess));

		OpenAIRequest back = new OpenAIRequest(OlioUtil.getFullRecord(chatReq.get("session"), false));
		assertEquals("PRECONDITION FAILED: top_k was not neutralized on the persisted session, so a"
			+ " later assertion could be satisfied by the value the NEW-session path persisted at"
			+ " creation rather than by the resumed-session apply - i.e. this test would be unable to"
			+ " fail", 0, (int) (Integer) back.get("top_k"));
		assertFalse("PRECONDITION FAILED: think was not neutralized on the persisted session",
			(boolean) (Boolean) back.get("think"));
		/// The INVERSE precondition for typical_p: it must SURVIVE neutralization, because case E1
		/// asserts it is absent from the wire and that only means something if the session it was
		/// pruned from actually held a value. This is the legacy session shape - persisted while
		/// typical_p was still emitted.
		assertEquals("PRECONDITION FAILED: typical_p must remain on the persisted session so case E1's"
			+ " absence assertion is non-vacuous - if this is 0 the session has nothing to leak and"
			+ " the Chat.chatInternal prune is not actually being exercised",
			DISTINCT_TYPICAL_P, (double) (Double) back.get("typical_p"), 0.0001);
	}

	/// CASE E1 - THE REGRESSION GUARD. dialect UNKNOWN + chatConfig.serviceType OLLAMA, resumed
	/// session: the Ollama extensions and think MUST reach the wire.
	///
	/// WHY THIS SHAPE IS THE ONE THAT MATTERS. This is the shape of EVERY chatConfig-referenced
	/// connection on am7db - 113 of them carry serviceType OLLAMA with dialect NULL or UNKNOWN. The
	/// upstream family is therefore reachable only through the inference floor
	/// (ChatUtil.applyUpstreamFloor: explicit upstream -> dialect -> resolved serviceType). The
	/// resumed-session branch of getOpenAIRequest originally applied resolveUpstream(conn) WITHOUT
	/// that floor, so it resolved UNKNOWN, the extension block (gated on the upstream alone) was
	/// skipped, and every one of those 113 connections lost all nine parameters on resume - while
	/// the new-session path, which floors via Chat.getUpstream(), kept them. Same config, two
	/// different wire bodies depending on whether the user had chatted before.
	///
	/// Asserted on the CAPTURED WIRE BODY, not on the returned request: a request-level assertion
	/// would not have caught the token-field prune that removed num_ctx after it had been set.
	@Test
	public void caseE1_resumedSession_unknownDialectOllamaServiceType_sendsExtensions() throws Exception {
		String base = startCaptureServer();
		String nonce = UUID.randomUUID().toString().substring(0, 8);
		BaseRecord user = getCreateUser("ki72WireUserE1");
		assertNotNull("test user is null", user);

		/// dialect UNKNOWN and upstream UNSET - the live-data shape.
		BaseRecord conn = persistConnection(user, "KI72 E1 Conn " + nonce, base,
			ConnectionDialectEnumType.UNKNOWN, null);
		BaseRecord cfg = persistChatConfigWithDistinctOptions(user, "KI72 E1 " + nonce, conn,
			LLMServiceEnumType.OLLAMA);
		ChatRequest chatReq = persistedResumableChatRequest(user, "KI72 E1 Req " + nonce, cfg);
		/// Makes the resumed-session apply the only possible source of the distinctive values.
		neutralizeSessionExtensions(user, chatReq);

		/// THE BRANCH UNDER TEST.
		OpenAIRequest resumed = ChatUtil.getOpenAIRequest(user, chatReq);
		assertNotNull("getOpenAIRequest returned null for a resumed session", resumed);

		Chat chat = ChatUtil.getChat(user, chatReq, false);
		assertNotNull("ChatUtil.getChat returned null", chat);
		assertEquals("precondition: the dialect must resolve OLLAMA from chatConfig.serviceType,"
			+ " since the connection dialect is UNKNOWN", LLMServiceEnumType.OLLAMA, chat.getServiceType());
		assertEquals("precondition: the upstream must FLOOR to OLLAMA from the resolved serviceType;"
			+ " if this is UNKNOWN the floor is missing and E1 is testing nothing",
			ConnectionUpstreamEnumType.OLLAMA, chat.getUpstream());

		resumed.setStream(false);
		chat.newMessage(resumed, "ping", Chat.userRole);
		lastRequest = resumed;
		chat.chat(resumed);

		String raw = captured.get("/api/chat");
		assertNotNull("the capture server recorded NO body at /api/chat - nothing was dispatched", raw);
		logger.info("[KI-72][WIRE][E1] /api/chat captured body = " + raw);
		JsonNode body = new ObjectMapper().readTree(raw);

		String why = "REGRESSION: a RESUMED session on an Ollama upstream reached only via the"
			+ " inference floor (dialect UNKNOWN, serviceType OLLAMA) must still receive the Ollama"
			+ " extensions. The resumed-session branch of ChatUtil.getOpenAIRequest must resolve the"
			+ " upstream through ChatUtil.applyUpstreamFloor - the same floor Chat.getUpstream()"
			+ " applies on the new-session path - or the two paths disagree and 113 live connections"
			+ " lose this on resume. The session was neutralized first, so the value on the wire can"
			+ " ONLY have come from the resumed-session apply.";
		/// This is a NATIVE /api/chat wire, so the extensions ride INSIDE `options` (see caseC); the
		/// resumed-session path must land there too, since the nesting happens at wire time on the
		/// pruned copy regardless of how the request was built.
		JsonNode options = assertNativeOptionsShape(body, "E1");
		for (String f : UPSTREAM_GATED_ONLY) {
			/// num_gpu is upstream-gated like the rest but is the one member that stays top-level
			/// (see WHY_NUM_GPU_STAYS_TOP_LEVEL); assertNativeOptionsShape already pinned it there.
			assertHas("num_gpu".equals(f) ? body : options, f, why);
		}
		/// VALUES, not presence: neutralization leaves these fields present-but-zero, so a presence
		/// assertion would pass on the broken code.
		assertEquals("options.top_k must carry the chatOptions value - " + why,
			DISTINCT_TOP_K, options.get("top_k").asInt());
		assertEquals("options.repeat_last_n must carry the chatOptions value - " + why,
			DISTINCT_REPEAT_LAST_N, options.get("repeat_last_n").asInt());
		assertEquals("top-level num_gpu must carry the chatOptions value - " + why,
			DISTINCT_NUM_GPU, body.get("num_gpu").asInt());
		assertEquals("options.repeat_penalty must carry the chatOptions value - " + why,
			DISTINCT_REPEAT_PENALTY, options.get("repeat_penalty").asDouble(), 0.0001);
		/// THE LEGACY-SESSION CASE, and the reason the Chat.chatInternal prune is not redundant with
		/// the removed emission. This session was persisted carrying typical_p=0.83 (see
		/// neutralizeSessionExtensions, which deliberately leaves it alone) - so the resumed request
		/// really does hold a value that getPrunedRequest -> toFullString would otherwise serialize.
		/// It must still not reach the wire - and, now that the extensions are nested, it must not be
		/// carried INTO `options` either, where Ollama 0.34.x answers HTTP 400.
		for (String f : REMOVED_EXTENSIONS) {
			assertHasNot(body, f, WHY_REMOVED);
			assertHasNot(options, f, WHY_REMOVED);
		}
		assertEquals("options.min_p must carry the chatOptions value - " + why,
			DISTINCT_MIN_P, options.get("min_p").asDouble(), 0.0001);
		assertHas(body, "think", "think was neutralized to false on the session and ONLY the"
			+ " upstream-gated emission block sets it true - " + why);
		assertTrue("think must be TRUE on the wire - " + why, body.get("think").asBoolean());
		/// num_ctx is asserted only for its value, and only as a sanity check: on this native path
		/// the shared token-field route sets it regardless of the upstream, so it is NOT a
		/// discriminator (see UPSTREAM_GATED_ONLY).
		assertEquals("options.num_ctx must carry the chatOptions value on the resumed path",
			DISTINCT_NUM_CTX, options.get("num_ctx").asInt());
		logger.info("[KI-72][WIRE][E1] PASS - resumed session re-applied the upstream-gated"
			+ " extensions after neutralization: options.top_k=" + options.get("top_k").asInt()
			+ " num_gpu=" + body.get("num_gpu").asInt() + " think=" + body.get("think").asBoolean()
			+ " options.num_ctx=" + options.get("num_ctx").asInt());
	}

	/// CASE E2 - THE NEGATIVE ARM, and it is the KI-72 prohibition verified THROUGH the floor
	/// rather than assumed. dialect OPENAI_COMPAT with upstream unset, resumed session: nothing
	/// Ollama-only may be sent, EVEN THOUGH chatConfig.serviceType still says OLLAMA.
	///
	/// This is the case a careless floor would break. resolveServiceType gives the non-UNKNOWN
	/// dialect precedence over chatConfig.serviceType, so the resolved service is OPENAI_COMPAT and
	/// inferUpstream(OPENAI_COMPAT) is UNKNOWN - never OLLAMA. If the floor had instead fallen back
	/// to the raw chatConfig.serviceType, this endpoint (which may be Azure OpenAI) would be sent
	/// Ollama-only parameters and would reject the request.
	@Test
	public void caseE2_resumedSession_openAiCompatDialectWithOllamaServiceType_sendsNothing() throws Exception {
		String base = startCaptureServer();
		String nonce = UUID.randomUUID().toString().substring(0, 8);
		BaseRecord user = getCreateUser("ki72WireUserE2");
		assertNotNull("test user is null", user);

		BaseRecord conn = persistConnection(user, "KI72 E2 Conn " + nonce, base,
			ConnectionDialectEnumType.OPENAI_COMPAT, null);
		/// serviceType OLLAMA on purpose - the dialect must win.
		BaseRecord cfg = persistChatConfigWithDistinctOptions(user, "KI72 E2 " + nonce, conn,
			LLMServiceEnumType.OLLAMA);
		ChatRequest chatReq = persistedResumableChatRequest(user, "KI72 E2 Req " + nonce, cfg);

		OpenAIRequest resumed = ChatUtil.getOpenAIRequest(user, chatReq);
		assertNotNull("getOpenAIRequest returned null for a resumed session", resumed);

		Chat chat = ChatUtil.getChat(user, chatReq, false);
		assertNotNull("ChatUtil.getChat returned null", chat);
		assertEquals("precondition: a non-UNKNOWN dialect must beat chatConfig.serviceType",
			LLMServiceEnumType.OPENAI_COMPAT, chat.getServiceType());
		assertEquals("KI-72 PROHIBITION: an OPENAI_COMPAT connection with no asserted upstream must"
			+ " resolve UNKNOWN even when chatConfig.serviceType says OLLAMA - the floor must key off"
			+ " the RESOLVED service, which the dialect already won",
			ConnectionUpstreamEnumType.UNKNOWN, chat.getUpstream());

		resumed.setStream(false);
		chat.newMessage(resumed, "ping", Chat.userRole);
		lastRequest = resumed;
		chat.chat(resumed);

		String raw = captured.get("/v1/chat/completions");
		assertNotNull("the capture server recorded NO body at /v1/chat/completions", raw);
		logger.info("[KI-72][WIRE][E2] /v1/chat/completions captured body = " + raw);
		JsonNode body = new ObjectMapper().readTree(raw);

		for (String f : OLLAMA_EXTENSIONS) {
			assertHasNot(body, f, "KI-72 PROHIBITION BROKEN on the resumed path: an OPENAI_COMPAT"
				+ " endpoint with no asserted upstream may be Azure OpenAI, which rejects Ollama-only"
				+ " parameters. The inference floor must NOT promote chatConfig.serviceType=OLLAMA"
				+ " past a dialect that already resolved OPENAI_COMPAT.");
		}
		for (String f : REMOVED_EXTENSIONS) {
			assertHasNot(body, f, WHY_REMOVED);
		}
		assertHasNot(body, "think", "think is an Ollama-only extension and must not reach a"
			+ " possibly-Azure OPENAI_COMPAT endpoint");
		logger.info("[KI-72][WIRE][E2] PASS - resumed session on an unasserted OPENAI_COMPAT"
			+ " endpoint sent no Ollama-only parameters.");
	}

	// ──────────── CASE G3 - Guardrail 3 on the wire BODY, against production code ────────────

	/// Dispatch a real chat() with a given `user` value and return the captured wire body.
	/// OPENAI_COMPAT, because that is the ONLY dialect whose body is allowed to carry `user` at all
	/// (Azure and native Ollama prune it unconditionally) - so it is the only dialect where the
	/// opaqueness half of the gate is the deciding factor.
	private JsonNode dispatchWithUser(String caseTag, String userValue, ConnectionUpstreamEnumType upstream)
			throws Exception {
		String base = startCaptureServer();
		String nonce = UUID.randomUUID().toString().substring(0, 8);
		BaseRecord user = getCreateUser("ki72WireUserG3" + caseTag);
		assertNotNull("test user is null", user);

		BaseRecord conn = persistConnection(user, "KI72 G3" + caseTag + " Conn " + nonce, base,
			ConnectionDialectEnumType.OPENAI_COMPAT, upstream);
		BaseRecord cfg = chatConfigWithDistinctOptions(user, "KI72 G3" + caseTag + " " + nonce);
		cfg.set("connection", conn);

		Chat chat = new Chat(user, cfg, null);
		assertEquals("precondition: the body `user` gate only applies to OPENAI_COMPAT",
			LLMServiceEnumType.OPENAI_COMPAT, chat.getServiceType());

		OpenAIRequest req = chat.newRequest(chat.getModel());
		req.setStream(false);
		req.setValue("user", userValue);
		chat.newMessage(req, "ping", Chat.userRole);
		lastRequest = req;
		chat.chat(req);

		String raw = captured.get("/v1/chat/completions");
		assertNotNull("the capture server recorded NO body - nothing was dispatched", raw);
		logger.info("[KI-72][WIRE][G3" + caseTag + "] captured body = " + raw);
		return new ObjectMapper().readTree(raw);
	}

	/// CASE G3-NEG - a NON-OPAQUE `user` must not reach the wire body.
	///
	/// WHY THIS EXISTS AS A WIRE TEST. LiteLLM maps the request-body `user` onto the Langfuse
	/// trace.userId, so suppressing only the x-langfuse-user-id HEADER would still deliver PII to
	/// the trace store. The body half of Guardrail 3 was, until now, covered ONLY by a hand-written
	/// reimplementation of the gate inside TestTierBTracingUnit - a copy that had already gone stale
	/// once, and which would have stayed green if the TracingIdValidator call were deleted from
	/// Chat.chatInternal outright. This case asserts the REAL bytes from a REAL Chat.chat().
	///
	/// The value is an email address on the reserved example.com domain - never a real one, least of
	/// all in the fixtures of a PII guardrail.
	@Test
	public void caseG3neg_nonOpaqueUser_isAbsentFromTheWireBody() throws Exception {
		String pii = "someone@example.com";
		assertFalse("fixture check: the value under test must be non-opaque, or this case would be"
			+ " asserting nothing", org.cote.accountmanager.olio.llm.TracingIdValidator.isOpaque(pii));

		JsonNode body = dispatchWithUser("neg", pii, ConnectionUpstreamEnumType.OLLAMA);

		assertHasNot(body, "user", "GUARDRAIL 3: a non-opaque `user` must be pruned from the wire"
			+ " BODY even on OPENAI_COMPAT. LiteLLM maps the body `user` onto Langfuse trace.userId,"
			+ " and Langfuse already holds the full prompt and completion, so the identifier is what"
			+ " makes the trace attributable to a person.");
		/// session_id is pruned from the body for every dialect; asserted here too so this case also
		/// covers the unconditional half of the same gate.
		assertHasNot(body, "session_id", "session_id is not a valid OpenAI/Azure parameter and must"
			+ " be pruned from the body for every dialect; correlation rides the header instead");
		logger.info("[KI-72][WIRE][G3neg] PASS - a non-opaque user never reached the wire body.");
	}

	/// CASE G3-POS - the PAIRED POSITIVE, and it is what stops the negative case above from passing
	/// vacuously. If `user` were simply never serialized on this path, G3-NEG would pass for an
	/// entirely unrelated reason. With an OPAQUE value the SAME setup must put `user` on the wire.
	@Test
	public void caseG3pos_opaqueUser_isPresentOnTheWireBody() throws Exception {
		/// A dashed UUID: the canonical opaque correlation key the design tells callers to use.
		String opaque = UUID.randomUUID().toString();
		assertTrue("fixture check: the value under test must be opaque",
			org.cote.accountmanager.olio.llm.TracingIdValidator.isOpaque(opaque));

		JsonNode body = dispatchWithUser("pos", opaque, ConnectionUpstreamEnumType.OLLAMA);

		assertHas(body, "user", "an OPAQUE `user` MUST still reach the wire body on OPENAI_COMPAT -"
			+ " otherwise Guardrail 3 has broken LiteLLM/Langfuse user correlation entirely, and the"
			+ " negative case above would be passing for the wrong reason");
		assertEquals("the opaque `user` must reach the wire UNCHANGED", opaque, body.get("user").asText());
		logger.info("[KI-72][WIRE][G3pos] PASS - an opaque user reached the wire body unchanged.");
	}

	// ──────────── CASE N - Tier B4 completion: structured `metadata` object on the wire ────────────

	/// Dispatch a real chat() carrying BOTH tracing values on the request and return the wire body,
	/// for the given dialect. `session_id` is what the ISO engine sets (run objectId); `user` is the
	/// opaque correlation key the design mandates.
	private JsonNode dispatchWithTracing(String caseTag, ConnectionDialectEnumType dialect, String path,
			String userValue, String sessionValue) throws Exception {
		String base = startCaptureServer();
		String nonce = UUID.randomUUID().toString().substring(0, 8);
		BaseRecord user = getCreateUser("ki72WireUserN" + caseTag);
		assertNotNull("test user is null", user);
		BaseRecord conn = persistConnection(user, "B4 N" + caseTag + " Conn " + nonce, base, dialect,
			ConnectionUpstreamEnumType.OLLAMA);
		BaseRecord cfg = chatConfigWithDistinctOptions(user, "B4 N" + caseTag + " " + nonce);
		cfg.set("connection", conn);
		Chat chat = new Chat(user, cfg, null);
		OpenAIRequest req = chat.newRequest(chat.getModel());
		req.setStream(false);
		req.setValue("user", userValue);
		req.setValue("session_id", sessionValue);
		chat.newMessage(req, "ping", Chat.userRole);
		return dispatchPrepared(path, chat, req);
	}

	/// CASE N1 - OPENAI_COMPAT (LiteLLM): the body carries `metadata` as a JSON OBJECT with the two
	/// Langfuse-recognised keys, built from the opaque values; top-level `session_id` stays pruned and
	/// body `user` stays (the pre-existing emission points are unchanged by the addition).
	@Test
	public void caseN1_proxied_emitsStructuredMetadataObject() throws Exception {
		String opaqueUser = UUID.randomUUID().toString();
		String opaqueSession = UUID.randomUUID().toString();
		JsonNode body = dispatchWithTracing("1", ConnectionDialectEnumType.OPENAI_COMPAT, "/v1/chat/completions",
			opaqueUser, opaqueSession);

		assertHas(body, "metadata", "Tier B4: OPENAI_COMPAT must carry a structured metadata object -"
			+ " the only form Langfuse consumes as trace metadata (P3-2)");
		assertTrue("metadata must be a JSON OBJECT, not a string", body.get("metadata").isObject());
		assertEquals("metadata.session_id -> Langfuse trace.sessionId", opaqueSession,
			body.get("metadata").get("session_id").asText());
		assertEquals("metadata.trace_user_id -> Langfuse trace.userId", opaqueUser,
			body.get("metadata").get("trace_user_id").asText());
		assertEquals("no invented keys", 2, body.get("metadata").size());
		assertHasNot(body, "session_id", "top-level session_id is not a valid OpenAI parameter and stays pruned");
		assertEquals("body `user` is unchanged by the metadata addition", opaqueUser, body.get("user").asText());
		logger.info("[B4][WIRE][N1] PASS - structured metadata object reached the proxied wire.");
	}

	/// CASE N2 - GUARDRAIL 2 on the wire: the SAME request on a native OLLAMA connection carries no
	/// `metadata` at all (and, as before, neither tracing field).
	@Test
	public void caseN2_nativeOllama_emitsNoMetadata() throws Exception {
		String opaqueUser = UUID.randomUUID().toString();
		String opaqueSession = UUID.randomUUID().toString();
		JsonNode body = dispatchWithTracing("2", ConnectionDialectEnumType.OLLAMA, "/api/chat",
			opaqueUser, opaqueSession);
		assertHasNot(body, "metadata", "Guardrail 2: native Ollama must never receive the Langfuse metadata object");
		assertHasNot(body, "session_id", "session_id is pruned for every dialect");
		assertHasNot(body, "user", "user is pruned for every non-OPENAI_COMPAT dialect");
		logger.info("[B4][WIRE][N2] PASS - native Ollama wire carries no tracing metadata.");
	}

	/// CASE N3 - GUARDRAIL 3 on the wire: a non-opaque `user` on OPENAI_COMPAT is dropped from the
	/// metadata object too; the opaque session_id still arrives, so the object is present with one key.
	@Test
	public void caseN3_proxied_nonOpaqueUserDroppedFromMetadata() throws Exception {
		String pii = "someone@example.com";
		String opaqueSession = UUID.randomUUID().toString();
		JsonNode body = dispatchWithTracing("3", ConnectionDialectEnumType.OPENAI_COMPAT, "/v1/chat/completions",
			pii, opaqueSession);
		assertHas(body, "metadata", "the opaque session_id must still produce the metadata object");
		assertEquals(opaqueSession, body.get("metadata").get("session_id").asText());
		assertFalse("GUARDRAIL 3: a non-opaque user must not appear as metadata.trace_user_id",
			body.get("metadata").has("trace_user_id"));
		assertFalse("the PII value must not appear anywhere in the wire body",
			body.toString().contains(pii));
		logger.info("[B4][WIRE][N3] PASS - PII dropped from the metadata object, session kept.");
	}

	// ------------------------------------------------------------------------------------------
	// KI-72 residual family, site 5: ChatUtil.supportsSamplingParams
	// ------------------------------------------------------------------------------------------

	/// Values distinct from the SCHEMA defaults of both olio.llm.chatOptions and
	/// olio.llm.openai.openaiRequest, so a captured value can only have come from the config. Set
	/// per-case rather than in the shared helper to keep the blast radius of these additions to the
	/// two cases below.
	///
	/// NON-DEFAULT IS A CORRECTNESS REQUIREMENT HERE, NOT TIDINESS, and it cost a red run to learn:
	/// RecordSerializer OMITS any field whose value equals its schema default
	/// (RecordSerializer.java:193-200, FieldUtil.isDefault). frequency_penalty defaults to 0.0 in
	/// BOTH models, so with the default left in place it never appears on the wire no matter what
	/// the prune does - an assertion on its presence would be testing the serializer's compaction,
	/// and an assertion on its ABSENCE (caseH2) would pass vacuously.
	private static final double DISTINCT_TOP_P = 0.44;
	private static final double DISTINCT_FREQUENCY_PENALTY = 0.29;
	/// Non-default so the item 8 presence_penalty assertions (H1 absent / H3 present) are about the
	/// prune and not about RecordSerializer skipping a default-valued double.
	private static final double DISTINCT_PRESENCE_PENALTY = 0.17;

	/// chatConfig whose MODEL NAME is the variable under test. supportsSamplingParams' fallback
	/// heuristic fires on the model string ("gpt-5..." / "o..."), so the model name is what makes
	/// the difference between the two cases here - everything else is held constant.
	private BaseRecord chatConfigWithModel(BaseRecord user, String name, String modelName) throws Exception {
		BaseRecord cfg = chatConfigWithDistinctOptions(user, name);
		cfg.set("model", modelName);
		BaseRecord opts = cfg.get("chatOptions");
		assertNotNull("chatOptions is null", opts);
		opts.set("top_p", DISTINCT_TOP_P);
		opts.set("frequency_penalty", DISTINCT_FREQUENCY_PENALTY);
		opts.set("presence_penalty", DISTINCT_PRESENCE_PENALTY);
		return cfg;
	}

	/// CASE H1 - THE FIX. dialect=OPENAI_COMPAT + upstream=OLLAMA with a model tag that STARTS WITH
	/// "o" (openchat; olmo and orca-mini are the other real ones). An Ollama model accepts
	/// temperature/top_p/frequency_penalty whatever its tag happens to start with - the gpt-5 /
	/// o-series prohibition is a property of OpenAI's REASONING MODELS, not of a leading letter.
	///
	/// Keyed on the dialect (the pre-change state), supportsSamplingParams sees OPENAI_COMPAT,
	/// falls through to the model-prefix heuristic, matches "openchat".startsWith("o") and returns
	/// false - so Chat.chatInternal adds temperature/top_p/frequency_penalty to the ignore list and
	/// the proxied Ollama model runs at the server defaults instead of the user's settings, silently.
	///
	/// Asserted on the CAPTURED BYTES, not on supportsSamplingParams' return value: the boolean is
	/// a means, and a test that re-derived it would pass against the old code too.
	@Test
	public void caseH1_proxiedOllamaWithOPrefixModel_keepsSamplingParams() throws Exception {
		String base = startCaptureServer();
		String nonce = UUID.randomUUID().toString().substring(0, 8);
		BaseRecord user = getCreateUser("ki72WireUserH");
		assertNotNull("test user is null", user);

		BaseRecord conn = persistConnection(user, "KI72 H1 Conn " + nonce, base,
			ConnectionDialectEnumType.OPENAI_COMPAT, ConnectionUpstreamEnumType.OLLAMA);
		/// "openchat" is a real Ollama tag and it starts with the letter the o-series heuristic keys on.
		BaseRecord cfg = chatConfigWithModel(user, "KI72 H1 " + nonce, "openchat");
		cfg.set("connection", conn);

		JsonNode body = dispatchAndCapture("/v1/chat/completions", user, cfg,
			LLMServiceEnumType.OPENAI_COMPAT, ConnectionUpstreamEnumType.OLLAMA);

		assertHas(body, "temperature", "KI-72 residual site: a PROXIED Ollama model whose tag starts"
			+ " with \"o\" (openchat/olmo/orca-mini) must still receive temperature."
			+ " ChatUtil.supportsSamplingParams short-circuits on the wire DIALECT being OLLAMA, so on"
			+ " OPENAI_COMPAT it falls through to the gpt-5/o-series REASONING-MODEL heuristic, which"
			+ " matches the Ollama tag by accident and makes Chat.chatInternal prune the sampling"
			+ " parameters. Key it on the upstream family instead.");
		assertEquals("temperature must carry the chatOptions value", 0.61,
			body.get("temperature").asDouble(), 0.0001);
		assertHas(body, "top_p", "same site: top_p is pruned by the same boolean");
		assertEquals("top_p must carry the chatOptions value", DISTINCT_TOP_P,
			body.get("top_p").asDouble(), 0.0001);
		/// LLM lane item 8 (2026-10-07): frequency_penalty / presence_penalty are DELIBERATELY ABSENT on
		/// the PROXIED Ollama wire. LiteLLM's ollama_chat provider does not forward frequency_penalty as
		/// an OpenAI penalty - it MAPS it onto Ollama's options.repeat_penalty, so AM7's 0.0 default
		/// arrived as repeat_penalty 0.0 (reward repetition) and qwen3 looped in `<think>` (measured
		/// 2026-10-02). Chat.chatInternal prunes both on OPENAI_COMPAT + upstream OLLAMA and
		/// applyOllamaUpstreamOptions always emits an explicit repeat_penalty instead, so the proxy has
		/// nothing to derive. Earlier this case asserted frequency_penalty PRESENT as "the third member
		/// of the pruned triple" - the sampling-param gate still keeps it (caseH2 proves the gate), but
		/// the proxied-hijack prune removes it afterwards, and that is the behaviour wanted here.
		assertHasNot(body, "frequency_penalty", "item 8: on PROXIED Ollama frequency_penalty must NOT be"
			+ " emitted - LiteLLM maps it onto options.repeat_penalty");
		assertHasNot(body, "presence_penalty", "item 8: presence_penalty is pruned alongside it");
		assertHas(body, "repeat_penalty", "item 8: Ollama's own penalty must be sent explicitly so the"
			+ " proxy derives nothing");
		assertEquals("repeat_penalty must carry the chatOptions value", DISTINCT_REPEAT_PENALTY,
			body.get("repeat_penalty").asDouble(), 0.0001);
		logger.info("[KI-72][WIRE][H1] PASS");
	}

	/// CASE H3 - item 8 CONTROL: the NATIVE path keeps frequency_penalty / presence_penalty. Native
	/// /api/chat reads them inside `options` as genuine, independent penalties (not a repeat_penalty
	/// alias), so the proxied prune must be keyed on BOTH axes and leave this wire alone. Also pins
	/// that repeat_penalty is still emitted explicitly there.
	@Test
	public void caseH3_nativeOllamaKeepsOpenAIPenalties() throws Exception {
		String base = startCaptureServer();
		String nonce = UUID.randomUUID().toString().substring(0, 8);
		BaseRecord user = getCreateUser("ki72WireUserH");
		assertNotNull("test user is null", user);

		BaseRecord conn = persistConnection(user, "KI72 H3 Conn " + nonce, base,
			ConnectionDialectEnumType.OLLAMA, null);
		BaseRecord cfg = chatConfigWithModel(user, "KI72 H3 " + nonce, "openchat");
		cfg.set("connection", conn);

		JsonNode body = dispatchAndCapture("/api/chat", user, cfg,
			LLMServiceEnumType.OLLAMA, ConnectionUpstreamEnumType.OLLAMA);
		JsonNode options = assertNativeOptionsShape(body, "H3");
		assertEquals("native options.frequency_penalty must carry the chatOptions value (not pruned)",
			DISTINCT_FREQUENCY_PENALTY, options.get("frequency_penalty").asDouble(), 0.0001);
		assertHas(options, "presence_penalty", "native keeps presence_penalty too");
		assertEquals(DISTINCT_PRESENCE_PENALTY, options.get("presence_penalty").asDouble(), 0.0001);
		assertEquals(DISTINCT_REPEAT_PENALTY, options.get("repeat_penalty").asDouble(), 0.0001);
		logger.info("[KI-72][WIRE][H3] PASS");
	}

	/// CASE H4 - item 8, the DEFAULT-repeat_penalty half. A chatOptions whose repeat_penalty is 0
	/// (older rows pre-dating the field) used to send NOTHING, which on the proxied path let LiteLLM
	/// derive repeat_penalty from frequency_penalty. Now ChatUtil.OLLAMA_DEFAULT_REPEAT_PENALTY (1.1,
	/// Ollama's own default) is emitted explicitly.
	@Test
	public void caseH4_proxiedOllamaZeroRepeatPenaltyEmitsOllamaDefault() throws Exception {
		String base = startCaptureServer();
		String nonce = UUID.randomUUID().toString().substring(0, 8);
		BaseRecord user = getCreateUser("ki72WireUserH");
		assertNotNull("test user is null", user);

		BaseRecord conn = persistConnection(user, "KI72 H4 Conn " + nonce, base,
			ConnectionDialectEnumType.OPENAI_COMPAT, ConnectionUpstreamEnumType.OLLAMA);
		BaseRecord cfg = chatConfigWithDistinctOptions(user, "KI72 H4 " + nonce);
		BaseRecord opts = cfg.get("chatOptions");
		opts.set("repeat_penalty", 0.0);
		cfg.set("connection", conn);

		JsonNode body = dispatchAndCapture("/v1/chat/completions", user, cfg,
			LLMServiceEnumType.OPENAI_COMPAT, ConnectionUpstreamEnumType.OLLAMA);
		assertHas(body, "repeat_penalty", "item 8: an unset chatOptions.repeat_penalty must still produce"
			+ " an explicit wire value - otherwise LiteLLM derives it from frequency_penalty");
		assertEquals(ChatUtil.OLLAMA_DEFAULT_REPEAT_PENALTY, body.get("repeat_penalty").asDouble(), 0.0001);
		assertHasNot(body, "frequency_penalty", "item 8: never on the proxied Ollama wire");
		logger.info("[KI-72][WIRE][H4] PASS repeat_penalty=" + body.get("repeat_penalty"));
	}

	/// CASE H2 - THE PROHIBITION HALF, and it is what stops H1 from being satisfied by "always send
	/// them". dialect=OPENAI_COMPAT with upstream UNSET is the Azure case, and a gpt-5 deployment
	/// rejects a non-default temperature outright with HTTP 400
	/// ("Unsupported value: 'temperature' does not support 0.9 with this model").
	///
	/// Be precise about what this proves: it discriminates the fix from the forbidden shortcut of
	/// widening the test to include OPENAI_COMPAT, but it would ALSO pass with the fix reverted, so
	/// it is not evidence the fix works. H1 is that evidence.
	@Test
	public void caseH2_azureCompatGpt5Model_prunesSamplingParams() throws Exception {
		String base = startCaptureServer();
		String nonce = UUID.randomUUID().toString().substring(0, 8);
		BaseRecord user = getCreateUser("ki72WireUserH");
		assertNotNull("test user is null", user);

		/// upstream deliberately NOT asserted - the Azure-behind-LiteLLM shape.
		BaseRecord conn = persistConnection(user, "KI72 H2 Conn " + nonce, base,
			ConnectionDialectEnumType.OPENAI_COMPAT, null);
		BaseRecord cfg = chatConfigWithModel(user, "KI72 H2 " + nonce, "gpt-5.6-terra");
		cfg.set("connection", conn);

		JsonNode body = dispatchAndCapture("/v1/chat/completions", user, cfg,
			LLMServiceEnumType.OPENAI_COMPAT, ConnectionUpstreamEnumType.UNKNOWN);

		assertHasNot(body, "temperature", "an OPENAI_COMPAT endpoint with no asserted upstream may be"
			+ " an Azure gpt-5 deployment, which rejects a non-default temperature with HTTP 400");
		assertHasNot(body, "top_p", "same: gpt-5 accepts only the default top_p");
		assertHasNot(body, "frequency_penalty", "same: gpt-5 accepts only the default frequency_penalty");
		/// Non-vacuity: the request still went out and still carries its payload.
		assertHas(body, "messages", "the request must still carry its messages");
		assertHas(body, "model", "the request must still carry the model");
		logger.info("[KI-72][WIRE][H2] PASS");
	}

	// ------------------------------------------------------------------------------------------
	// KI-72 residual family, site 6: PageIndexUtil's `think` gate
	// ------------------------------------------------------------------------------------------

	/// chatConfig with THINKING TURNED ON in chatOptions, which is what makes the PageIndexUtil
	/// cases below non-vacuous - MEASURED, after a first fixture that was not.
	///
	/// With chatOptions.think left at its default (false) the gate under test changes NOTHING on the
	/// wire: olio.llm.openai.openaiRequest declares `think` with `"default": false`, `new
	/// OpenAIRequest()` materialises it into the fieldMap, and BaseRecord.hasField is
	/// `fieldMap.containsKey(name)` - so `req.hasField("think")` is already TRUE for a request nobody
	/// touched, Chat.chatInternal's keepThink is satisfied on any Ollama upstream, and `think:false`
	/// reaches the wire whether or not PageIndexUtil set it. I ran exactly that fixture against
	/// unmodified production code and it PASSED, which is the only reason this comment exists.
	///
	/// chatOptions.think=true is the configuration where the gate is load-bearing:
	/// ChatUtil.applyOllamaUpstreamOptions sets `think:true` on the request, and the gate is the only
	/// thing that forces it back off for LLM-TOC / summarization - the calls whose output is parsed
	/// as strict JSON or stored as a summary, and which a chain-of-thought preamble breaks.
	private BaseRecord chatConfigWithThinkingOn(BaseRecord user, String name) throws Exception {
		BaseRecord cfg = chatConfigWithDistinctOptions(user, name);
		BaseRecord opts = cfg.get("chatOptions");
		assertNotNull("chatOptions is null", opts);
		opts.set("think", true);
		return cfg;
	}

	/// Drive the REAL private PageIndexUtil.callChat - the shared invocation behind BOTH document
	/// summarization and LLM-TOC extraction - against the capture server, and return the parsed wire
	/// body. Reflection on the production method is the same idiom caseD uses for the private
	/// Chat.applyAnalyzeOptions, and it is the point: the `think` gate under test lives INSIDE
	/// callChat, so a test that called anything else would be asserting a copy of it.
	private JsonNode dispatchPageIndexChatAndCapture(BaseRecord user, BaseRecord cfg) throws Exception {
		Method m = PageIndexUtil.class.getDeclaredMethod("callChat", BaseRecord.class, BaseRecord.class,
			String.class, String.class);
		m.setAccessible(true);
		m.invoke(null, user, cfg, "You are a test assistant. Answer with one word.", "ping");

		String body = captured.get("/v1/chat/completions");
		assertNotNull("the capture server recorded NO request body - PageIndexUtil.callChat never"
			+ " dispatched, so there is nothing to assert about the wire", body);
		logger.info("[KI-72][WIRE][PAGEINDEX] captured body = " + body);
		return new ObjectMapper().readTree(body);
	}

	/// CASE I1 - THE FIX. A chatConfig repointed at the LiteLLM proxy exactly as dockerDevSetup.md
	/// 12.4 instructs an operator to do it: connection dialect=OPENAI_COMPAT with upstream=OLLAMA
	/// asserted, and chatConfig.serviceType LEFT ALONE at its schema default (OPENAI - verified in
	/// chatConfigModel.json).
	///
	/// PageIndexUtil gated req.set("think", false) on that deprecated chatConfig.serviceType, so
	/// following the documentation produced a config for which the gate NEVER FIRED - and on a
	/// chatConfig whose chatOptions turned thinking ON (the realistic case for a hybrid reasoning
	/// model like qwen3), ChatUtil.applyOllamaUpstreamOptions' `think:true` then rode the wire for
	/// the LLM-TOC and summarization calls too. That is the unstructured chain-of-thought prose that
	/// breaks strict-JSON TOC parsing and pollutes stored summaries - the failure that site's own
	/// comment exists to prevent.
	///
	/// SCOPE OF THE DEFECT, measured rather than assumed: with chatOptions.think left at its default
	/// the gate is a no-op either way (see chatConfigWithThinkingOn). So this is the configuration
	/// under which the two axes differ at all.
	///
	/// Note the old gate also failed to fire for a NATIVE dialect=OLLAMA connection whose
	/// serviceType is left at the default, since it never consulted the dialect either. The proxied
	/// shape is asserted here because it is the documented one.
	@Test
	public void caseI1_pageIndexThinkGate_proxiedOllamaUpstream_sendsThinkFalse() throws Exception {
		String base = startCaptureServer();
		String nonce = UUID.randomUUID().toString().substring(0, 8);
		BaseRecord user = getCreateUser("ki72WireUserI");
		assertNotNull("test user is null", user);

		BaseRecord conn = persistConnection(user, "KI72 I1 Conn " + nonce, base,
			ConnectionDialectEnumType.OPENAI_COMPAT, ConnectionUpstreamEnumType.OLLAMA);
		BaseRecord cfg = chatConfigWithThinkingOn(user, "KI72 I1 " + nonce);
		cfg.set("connection", conn);
		/// FIXTURE CHECK, and it is load-bearing: if serviceType were OLLAMA here the OLD gate would
		/// also fire and this case would prove nothing. It must be the schema default.
		assertEquals("fixture check: chatConfig.serviceType must be left at its schema default for"
			+ " this case to distinguish the two axes", LLMServiceEnumType.OPENAI,
			cfg.getEnum("serviceType"));

		JsonNode body = dispatchPageIndexChatAndCapture(user, cfg);

		assertHas(body, "think", "an Ollama upstream must receive an explicit `think` on this path");
		assertFalse("KI-72 residual site: `think` reached the wire as TRUE, so LLM-TOC and"
			+ " summarization ran with thinking ON. PageIndexUtil gated req.set(\"think\", false) on"
			+ " the DEPRECATED chatConfig.serviceType, which defaults to OPENAI - so a proxied Ollama"
			+ " config built by following dockerDevSetup.md 12.4 never fires that gate, and"
			+ " applyOllamaUpstreamOptions' think:true survives onto the wire for calls whose output"
			+ " is parsed as strict JSON or stored as a summary. Gate on chat.getUpstream() == OLLAMA"
			+ " instead - the Chat instance is already in hand at that call site.",
			body.get("think").asBoolean());
		logger.info("[KI-72][WIRE][I1] PASS");
	}

	/// CASE I2 - THE PROHIBITION HALF for the same site, with the SAME thinking-on chatConfig as I1
	/// so the connection's upstream axis is the only variable. dialect=OPENAI_COMPAT with upstream
	/// unset: `think` is an Ollama-only extension and Azure rejects the parameter in ANY form, even
	/// false. As with H2 this would also pass with the fix reverted; it exists to rule out the
	/// forbidden "just always set think" shortcut, not to evidence the fix.
	@Test
	public void caseI2_pageIndexThinkGate_azureCompat_sendsNoThink() throws Exception {
		String base = startCaptureServer();
		String nonce = UUID.randomUUID().toString().substring(0, 8);
		BaseRecord user = getCreateUser("ki72WireUserI");
		assertNotNull("test user is null", user);

		BaseRecord conn = persistConnection(user, "KI72 I2 Conn " + nonce, base,
			ConnectionDialectEnumType.OPENAI_COMPAT, null);
		BaseRecord cfg = chatConfigWithThinkingOn(user, "KI72 I2 " + nonce);
		cfg.set("connection", conn);

		JsonNode body = dispatchPageIndexChatAndCapture(user, cfg);

		assertHasNot(body, "think", "KI-72 PROHIBITION: `think` is Ollama-only and an OPENAI_COMPAT"
			+ " endpoint with no asserted upstream may be Azure, which rejects it in any form");
		assertHas(body, "messages", "the request must still carry its messages");
		assertHas(body, "model", "the request must still carry the model");
		logger.info("[KI-72][WIRE][I2] PASS");
	}

	// ------------------------------------------------------------------------------------------
	// PictureBook extraction path: the `options` sub-object
	// ------------------------------------------------------------------------------------------

	/// Drive the REAL private PictureBookUtil.callLlmInternal(user, cfg, promptName, vars,
	/// hardFailureOut, ResolvedPrompt) - the single invocation behind EVERY PictureBook/ChapBook
	/// LLM call (scene extraction, scene-image-prompt, landscape-prompt, ChapBook theme) - against
	/// the capture server and return the parsed wire body at `path`.
	///
	/// The 6-arg overload is chosen so the prompt is supplied directly instead of resolved through
	/// ChatUtil.resolveConfig + the classpath prompt resources; what is under test is the request
	/// construction at that site (it attaches an olio.llm.chatOptions instance as `options` on every
	/// request), not template resolution. ResolvedPrompt is a package-private nested class with a
	/// package-private constructor, so it is built by reflection too. Same idiom as caseI's
	/// PageIndexUtil.callChat: the code under test lives INSIDE the private method, so a test that
	/// called anything else would be asserting a copy of it.
	private JsonNode dispatchPictureBookLlmAndCapture(String path, BaseRecord user, BaseRecord cfg) throws Exception {
		Class<?> resolvedCls = Class.forName(PictureBookUtil.class.getName() + "$ResolvedPrompt");
		java.lang.reflect.Constructor<?> ctor = resolvedCls.getDeclaredConstructor(String.class, String.class);
		ctor.setAccessible(true);
		Object resolved = ctor.newInstance("You are a test assistant. Answer with one word.", "ping");

		Method m = PictureBookUtil.class.getDeclaredMethod("callLlmInternal", BaseRecord.class, BaseRecord.class,
			String.class, Map.class, boolean[].class, resolvedCls);
		m.setAccessible(true);
		boolean[] hardFailure = new boolean[1];
		Object out = m.invoke(null, user, cfg, "wireTest.prompt", null, hardFailure, resolved);

		String body = captured.get(path);
		assertNotNull("the capture server recorded NO request body at " + path
			+ " - PictureBookUtil.callLlmInternal never dispatched, so there is nothing to assert about"
			+ " the wire (hardFailure=" + hardFailure[0] + ")", body);
		assertFalse("PictureBookUtil.callLlmInternal reported a HARD failure although the capture server"
			+ " answered; the wire body is " + body, hardFailure[0]);
		assertEquals("the capture server's completion did not come back through callLlmInternal", "OK", out);
		logger.info("[KI-72][WIRE][PICTUREBOOK] " + path + " captured body = " + body);
		return new ObjectMapper().readTree(body);
	}

	/// CASE J1 - THE FIX. dialect=OPENAI_COMPAT, upstream unset: the Azure-behind-LiteLLM shape,
	/// with the very model group the failure was measured against.
	///
	/// MEASURED 2026-09-24 against azure/gpt-5.6-terra through LiteLLM: every PictureBook extraction
	/// call failed HTTP 400 "AzureException BadRequestError - Unknown parameter: 'options'". The site
	/// is PictureBookUtil.callLlmInternal, which - AFTER newRequest has run applyChatOptions - creates
	/// an olio.llm.chatOptions instance, sets think:false on it and attaches it as `options`, so the
	/// field is populated on every request that site sends. `options` is Ollama's NATIVE /api/chat
	/// sub-object and nothing else on any wire: an OpenAI-compatible body has no such member (LiteLLM
	/// builds Ollama's `options` itself from the recognised top-level params) and Azure/OpenAI reject
	/// the key outright. Chat.chatInternal pruned every other Ollama-only field off the
	/// OPENAI_COMPAT wire but never this one, because newRequest never sets it - so plain chat was
	/// unaffected and only this path broke.
	///
	/// The prune is keyed on the DIALECT, not the upstream: an OPENAI_COMPAT body has no `options`
	/// member whatever runs the model behind the proxy, so unlike `think` there is no upstream=OLLAMA
	/// case in which it should be sent.
	@Test
	public void caseJ1_pictureBookExtraction_azureCompat_sendsNoOptions() throws Exception {
		String base = startCaptureServer();
		String nonce = UUID.randomUUID().toString().substring(0, 8);
		BaseRecord user = getCreateUser("ki72WireUserJ");
		assertNotNull("test user is null", user);

		BaseRecord conn = persistConnection(user, "KI72 J1 Conn " + nonce, base,
			ConnectionDialectEnumType.OPENAI_COMPAT, null);
		BaseRecord cfg = chatConfigWithModel(user, "KI72 J1 " + nonce, "gpt-5.6-terra");
		cfg.set("connection", conn);

		JsonNode body = dispatchPictureBookLlmAndCapture("/v1/chat/completions", user, cfg);

		assertHasNot(body, "options", "`options` is Ollama's native /api/chat sub-object; an"
			+ " OPENAI_COMPAT endpoint has no such member and Azure rejects the whole request with"
			+ " HTTP 400 \"Unknown parameter: 'options'\" (measured 2026-09-24, azure/gpt-5.6-terra via"
			+ " LiteLLM). PictureBookUtil.callLlmInternal sets it on every request, so Chat.chatInternal"
			+ " must prune it off every non-OLLAMA wire.");
		assertHasNot(body, "think", "`think` is Ollama-only and must not ride an Azure wire either");
		/// Non-vacuity: the request still went out and still carries its payload.
		assertHas(body, "messages", "the request must still carry its messages");
		assertHas(body, "model", "the request must still carry the model");
		assertEquals("the model must be the one the chatConfig named", "gpt-5.6-terra", body.get("model").asText());
		logger.info("[KI-72][WIRE][J1] PASS");
	}

	/// CASE J2 - NATIVE CONTROL, and the half that makes J1 non-vacuous. dialect=OLLAMA: the SAME
	/// production path must still put `options` on the /api/chat wire, carrying the think:false that
	/// PictureBookUtil.callLlmInternal wrote into it. If this case passes, the site really does set
	/// `options`, so J1's absence can only be the prune and not "the field was never populated".
	///
	/// This pins the pre-existing native behaviour, not an endorsement of it: Ollama reads `think`
	/// at the TOP level of /api/chat, not inside `options`, so `options.think` has never disabled
	/// thinking there (the top-level `think:false` that also rides this body is what does). Fixing
	/// that site is a separate change; this case exists so the prune provably does not touch the
	/// native wire.
	@Test
	public void caseJ2_pictureBookExtraction_nativeOllama_keepsOptions() throws Exception {
		String base = startCaptureServer();
		String nonce = UUID.randomUUID().toString().substring(0, 8);
		BaseRecord user = getCreateUser("ki72WireUserJ");
		assertNotNull("test user is null", user);

		BaseRecord conn = persistConnection(user, "KI72 J2 Conn " + nonce, base,
			ConnectionDialectEnumType.OLLAMA, null);
		BaseRecord cfg = chatConfigWithDistinctOptions(user, "KI72 J2 " + nonce);
		cfg.set("connection", conn);

		JsonNode body = dispatchPictureBookLlmAndCapture("/api/chat", user, cfg);

		assertHas(body, "options", "NATIVE CONTROL: PictureBookUtil.callLlmInternal attaches `options`"
			+ " on every request and the prune must leave the native OLLAMA wire alone - if it is gone"
			+ " here, the prune was keyed on the wrong axis (or the site stopped setting it, in which"
			+ " case J1 proves nothing and this fixture must change)");
		assertTrue("`options` must be a JSON object (the serialised olio.llm.chatOptions)",
			body.get("options").isObject());
		assertHas(body.get("options"), "think", "the think:false the site wrote into `options` must survive");
		assertFalse("options.think must be false", body.get("options").get("think").asBoolean());
		assertHas(body, "think", "top-level think must still ride the native wire");
		assertFalse("top-level think must be false", body.get("think").asBoolean());
		assertHas(body, "messages", "the request must still carry its messages");
		assertHas(body, "model", "the request must still carry the model");

		/// THE MERGE. This is the one production path that already puts an `options` object on the
		/// request, so it is where the wire-time nesting must MERGE rather than replace: the site's
		/// think:false (asserted above) and the sampling params must share the one `options` object,
		/// and none of the sampling params may be left at the top level. This is exactly the recorded
		/// body `{"num_ctx":8192,"options":{"think":false},"temperature":0.9,...}` that ran JOSIEFIED
		/// at its Modelfile defaults.
		JsonNode options = body.get("options");
		for (String f : NATIVE_OPTIONS_KEYS) {
			assertHas(options, f, "J2: the sampling params must be merged INTO the `options` object the"
				+ " PictureBook site already attached, not dropped because it was already present");
			assertHasNot(body, f, "J2: `" + f + "` must not ALSO ride the top level");
		}
		assertHasNot(options, "num_gpu", "J2: " + WHY_NUM_GPU_STAYS_TOP_LEVEL);
		assertEquals("options.num_ctx must carry the chatOptions value",
			DISTINCT_NUM_CTX, options.get("num_ctx").asInt());
		assertEquals("options.repeat_penalty must carry the chatOptions value",
			DISTINCT_REPEAT_PENALTY, options.get("repeat_penalty").asDouble(), 0.0001);
		for (String f : REMOVED_EXTENSIONS) {
			assertHasNot(options, f, WHY_REMOVED);
		}
		logger.info("[KI-72][WIRE][J2] PASS options=" + options);
	}

	// ------------------------------------------------------------------------------------------
	// LLM lane 2026-10-07, item 10: chatConfig WITHOUT a chatOptions record
	// ------------------------------------------------------------------------------------------

	/// chatConfig IN MEMORY whose chatOptions is explicitly NULL - the shape a config created over
	/// REST without a nested chatOptions has. Nothing is persisted.
	private BaseRecord chatConfigWithoutOptions(BaseRecord user, String name, String model) throws Exception {
		ParameterList plist = ParameterList.newParameterList(FieldNames.FIELD_PATH, "~/Chat");
		plist.parameter(FieldNames.FIELD_NAME, name);
		BaseRecord cfg = IOSystem.getActiveContext().getFactory()
			.newInstance(OlioModelNames.MODEL_CHAT_CONFIG, user, null, plist);
		assertNotNull("chatConfig factory newInstance returned null", cfg);
		cfg.set("model", model);
		cfg.set("stream", false);
		cfg.set("chatOptions", null);
		assertNull("fixture precondition: chatOptions must be null", cfg.get("chatOptions"));
		return cfg;
	}

	/// CASE K1 - NATIVE Ollama with opts == null. Before item 10 applyChatOptions skipped the whole
	/// Ollama-extension block when chatOptions was null, so the wire carried none of
	/// top_k/repeat_penalty/min_p/repeat_last_n and no explicit think. Now an in-memory chatOptions
	/// at its schema defaults is materialised for the request only; the chatConfig is NOT mutated.
	@Test
	public void caseK1_nativeOllamaNullChatOptions_materialisesDefaultsWithoutMutatingConfig() throws Exception {
		String base = startCaptureServer();
		String nonce = UUID.randomUUID().toString().substring(0, 8);
		BaseRecord user = getCreateUser("ki72WireUserK");
		assertNotNull("test user is null", user);

		BaseRecord conn = persistConnection(user, "KI72 K1 Conn " + nonce, base,
			ConnectionDialectEnumType.OLLAMA, null);
		BaseRecord cfg = chatConfigWithoutOptions(user, "KI72 K1 " + nonce, "qwen3:8b");
		cfg.set("connection", conn);

		Chat chat = new Chat(user, cfg, null);
		assertEquals(LLMServiceEnumType.OLLAMA, chat.getServiceType());
		assertEquals(ConnectionUpstreamEnumType.OLLAMA, chat.getUpstream());
		OpenAIRequest req = chat.newRequest(chat.getModel());
		req.setStream(false);
		chat.newMessage(req, "ping", Chat.userRole);
		/// NOT setting think here - K1 proves the default path emits it on its own.
		JsonNode body = dispatchPrepared("/api/chat", chat, req);

		assertNull("item 10: the chatConfig record must NOT be mutated - defaults are in-memory only",
			cfg.get("chatOptions"));
		JsonNode options = assertNativeOptionsShape(body, "K1");
		assertEquals("chatOptions schema default num_ctx (8192) must reach options", 8192, options.get("num_ctx").asInt());
		assertEquals("chatOptions schema default top_k (50)", 50, options.get("top_k").asInt());
		assertEquals("chatOptions schema default repeat_penalty (1.2)", 1.2, options.get("repeat_penalty").asDouble(), 0.0001);
		assertEquals("chatOptions schema default min_p (0.1)", 0.1, options.get("min_p").asDouble(), 0.0001);
		assertEquals("chatOptions schema default repeat_last_n (64)", 64, options.get("repeat_last_n").asInt());
		assertEquals("chatOptions schema default max_tokens (4096) -> options.num_predict (item 7)",
			4096, options.get("num_predict").asInt());
		/// The OpenAI-shaped parameters keep their long-standing null-opts fallbacks (0.9 / 0.5),
		/// deliberately - item 10 is scoped to the Ollama extension block.
		assertEquals("null-opts temperature fallback is unchanged (0.9)", 0.9, options.get("temperature").asDouble(), 0.0001);
		/// top_p is NOT asserted: the null-opts fallback (0.5) equals openaiRequest's schema default,
		/// so RecordSerializer omits it - its absence here is compaction, not a prune.
		assertFalse("item 9: think must be an explicit false", body.get("think").asBoolean());
		assertHasNot(body, "num_gpu", "K1: " + WHY_DEFAULT_NUM_GPU_IS_ABSENT);
		logger.info("[KI-72][WIRE][K1] PASS options=" + options);
	}

	/// CASE K2 - the PROXIED half of K1 (OPENAI_COMPAT + upstream OLLAMA), plus the CONTROL: the
	/// same null-chatOptions config on an Azure-shaped connection (upstream UNKNOWN) must receive
	/// NONE of the Ollama extensions - materialising defaults must not leak them onto a wire that
	/// rejects unknown parameters.
	@Test
	public void caseK2_proxiedOllamaNullChatOptions_andAzureControl() throws Exception {
		String base = startCaptureServer();
		String nonce = UUID.randomUUID().toString().substring(0, 8);
		BaseRecord user = getCreateUser("ki72WireUserK");
		assertNotNull("test user is null", user);

		BaseRecord conn = persistConnection(user, "KI72 K2 Conn " + nonce, base,
			ConnectionDialectEnumType.OPENAI_COMPAT, ConnectionUpstreamEnumType.OLLAMA);
		BaseRecord cfg = chatConfigWithoutOptions(user, "KI72 K2 " + nonce, "qwen3:8b");
		cfg.set("connection", conn);
		Chat chat = new Chat(user, cfg, null);
		assertEquals(ConnectionUpstreamEnumType.OLLAMA, chat.getUpstream());
		OpenAIRequest req = chat.newRequest(chat.getModel());
		req.setStream(false);
		chat.newMessage(req, "ping", Chat.userRole);
		JsonNode body = dispatchPrepared("/v1/chat/completions", chat, req);

		assertNull("item 10: chatConfig not mutated", cfg.get("chatOptions"));
		assertEquals("proxied null-opts: num_ctx default must be sent", 8192, body.get("num_ctx").asInt());
		assertEquals(50, body.get("top_k").asInt());
		assertEquals(1.2, body.get("repeat_penalty").asDouble(), 0.0001);
		assertEquals(64, body.get("repeat_last_n").asInt());
		assertEquals("proxied cap stays max_tokens (LiteLLM maps it to num_predict)", 4096, body.get("max_tokens").asInt());
		assertHas(body, "think", "item 9: explicit think on the proxied wire");
		assertFalse(body.get("think").asBoolean());
		assertHasNot(body, "frequency_penalty", "item 8: never on proxied Ollama");
		assertHasNot(body, "options", "no native `options` object on an OPENAI_COMPAT body");

		/// CONTROL: Azure-shaped (OPENAI_COMPAT, upstream unset -> UNKNOWN).
		BaseRecord aconn = persistConnection(user, "KI72 K2 Azure Conn " + nonce, base,
			ConnectionDialectEnumType.OPENAI_COMPAT, null);
		BaseRecord acfg = chatConfigWithoutOptions(user, "KI72 K2 Azure " + nonce, "gpt-4.1");
		acfg.set("connection", aconn);
		Chat achat = new Chat(user, acfg, null);
		assertEquals(ConnectionUpstreamEnumType.UNKNOWN, achat.getUpstream());
		OpenAIRequest areq = achat.newRequest(achat.getModel());
		areq.setStream(false);
		achat.newMessage(areq, "ping", Chat.userRole);
		JsonNode abody = dispatchPrepared("/v1/chat/completions", achat, areq);
		for (String f : new String[] { "num_ctx", "top_k", "repeat_penalty", "min_p", "repeat_last_n", "num_gpu", "think", "options" }) {
			assertHasNot(abody, f, "K2 CONTROL: a null-chatOptions config on a NON-Ollama upstream must"
				+ " not receive the Ollama extension `" + f + "` - Azure rejects unknown parameters");
		}
		assertEquals("Azure control keeps the OpenAI-shaped fallbacks", 0.9, abody.get("temperature").asDouble(), 0.0001);
		assertEquals(4096, abody.get("max_tokens").asInt());
		logger.info("[KI-72][WIRE][K2] PASS");
	}

	// ------------------------------------------------------------------------------------------
	// LLM lane 2026-10-07, item 9: `think` explicit and deterministic on upstream=OLLAMA
	// ------------------------------------------------------------------------------------------

	/// CASE L1 - chatOptions.think=true must reach the wire as true, and =false as false, on BOTH
	/// Ollama paths. Before item 9 applyOllamaUpstreamOptions wrote `think` only when truthy.
	@Test
	public void caseL1_thinkIsEmittedExplicitlyTrueAndFalse() throws Exception {
		String base = startCaptureServer();
		String nonce = UUID.randomUUID().toString().substring(0, 8);
		BaseRecord user = getCreateUser("ki72WireUserL");
		assertNotNull("test user is null", user);

		BaseRecord nconn = persistConnection(user, "KI72 L1 Native Conn " + nonce, base,
			ConnectionDialectEnumType.OLLAMA, null);
		BaseRecord pconn = persistConnection(user, "KI72 L1 Proxied Conn " + nonce, base,
			ConnectionDialectEnumType.OPENAI_COMPAT, ConnectionUpstreamEnumType.OLLAMA);

		for (boolean thinkValue : new boolean[] { true, false }) {
			for (int i = 0; i < 2; i++) {
				boolean nativePath = (i == 0);
				BaseRecord cfg = chatConfigWithDistinctOptions(user, "KI72 L1 " + thinkValue + " " + i + " " + nonce);
				((BaseRecord) cfg.get("chatOptions")).set("think", thinkValue);
				cfg.set("connection", nativePath ? nconn : pconn);
				Chat chat = new Chat(user, cfg, null);
				OpenAIRequest req = chat.newRequest(chat.getModel());
				req.setStream(false);
				chat.newMessage(req, "ping", Chat.userRole);
				/// Precondition on the REQUEST: applyOllamaUpstreamOptions wrote the chatOptions value.
				assertTrue("applyOllamaUpstreamOptions must set think on the request", req.hasField("think"));
				assertEquals(thinkValue, (boolean) (Boolean) req.get("think"));
				String path = nativePath ? "/api/chat" : "/v1/chat/completions";
				JsonNode body = dispatchPrepared(path, chat, req);
				assertHas(body, "think", "item 9: think must ride every Ollama-upstream wire explicitly ("
					+ (nativePath ? "native" : "proxied") + ", value " + thinkValue + ")");
				assertEquals("item 9: the wire think must equal chatOptions.think (" + (nativePath ? "native" : "proxied") + ")",
					thinkValue, body.get("think").asBoolean());
			}
		}
		logger.info("[KI-72][WIRE][L1] PASS");
	}

	/// CASE L2 - the RESUMED-SESSION shape: a request DESERIALIZED from JSON that never carried
	/// `think`. RecordDeserializer only materialises the keys present in the JSON (no schema
	/// defaults), so hasField("think") is false and the pre-item-9 code sent nothing - the wire then
	/// depended on which code path built the request. Chat.chatInternal now sets an explicit
	/// think:false on the wire copy for exactly this case.
	@Test
	public void caseL2_resumedRequestWithoutThinkGetsExplicitFalse() throws Exception {
		String base = startCaptureServer();
		String nonce = UUID.randomUUID().toString().substring(0, 8);
		BaseRecord user = getCreateUser("ki72WireUserL");
		assertNotNull("test user is null", user);

		BaseRecord conn = persistConnection(user, "KI72 L2 Conn " + nonce, base,
			ConnectionDialectEnumType.OLLAMA, null);
		BaseRecord cfg = chatConfigWithDistinctOptions(user, "KI72 L2 " + nonce);
		cfg.set("connection", conn);
		Chat chat = new Chat(user, cfg, null);
		OpenAIRequest req = chat.newRequest(chat.getModel());
		req.setStream(false);
		chat.newMessage(req, "ping", Chat.userRole);

		/// Produce the deserialized shape by round-tripping through JSON WITHOUT the field.
		OpenAIRequest resumed = ChatUtil.getPrunedRequest(req, Arrays.asList("think"));
		assertFalse("fixture precondition: a request deserialized from JSON lacking `think` must NOT"
			+ " have the field materialised - if this fails the premise of L2 (and of Chat's keepThink"
			+ " note) is wrong and the test must be rethought, not patched", resumed.hasField("think"));
		assertEquals("round-trip kept the model", req.getModel(), resumed.getModel());

		JsonNode body = dispatchPrepared("/api/chat", chat, resumed);
		assertHas(body, "think", "item 9: a resumed request without `think` must still send an explicit value");
		assertFalse("item 9: ...and that value is false", body.get("think").asBoolean());
		assertFalse("the dispatched request object itself is left untouched (wire copy only)",
			resumed.hasField("think"));
		logger.info("[KI-72][WIRE][L2] PASS");
	}

	// ------------------------------------------------------------------------------------------
	// LLM lane 2026-10-07, items 5/7: caps on the native wire as options.num_predict
	// ------------------------------------------------------------------------------------------

	/// CASE M1 - the per-call OUTPUT CAP reaches native Ollama. Drives the REAL private
	/// Chat.buildKeyframeRequest and dispatches the result, asserting options.num_predict ==
	/// KEYFRAME_MAX_TOKENS and options.num_ctx == ANALYZE_NUM_CTX on the captured body. Before
	/// item 7 the keyframe request carried no cap at all on native Ollama (caseD pinned that).
	@Test
	public void caseM1_nativeKeyframeCapArrivesAsNumPredict() throws Exception {
		String base = startCaptureServer();
		String nonce = UUID.randomUUID().toString().substring(0, 8);
		BaseRecord user = getCreateUser("ki72WireUserM");
		assertNotNull("test user is null", user);

		BaseRecord conn = persistConnection(user, "KI72 M1 Conn " + nonce, base,
			ConnectionDialectEnumType.OLLAMA, null);
		BaseRecord cfg = chatConfigWithDistinctOptions(user, "KI72 M1 " + nonce);
		cfg.set("connection", conn);
		Chat chat = new Chat(user, cfg, null);
		OpenAIRequest plain = chat.newRequest(chat.getModel());
		plain.setStream(false);
		chat.newMessage(plain, "hello there", Chat.userRole);
		chat.newMessage(plain, "hi, how can I help?", Chat.assistantRole);

		Method kf = Chat.class.getDeclaredMethod("buildKeyframeRequest", OpenAIRequest.class, int.class);
		kf.setAccessible(true);
		OpenAIRequest kfReq = (OpenAIRequest) kf.invoke(chat, plain, 0);
		assertNotNull("buildKeyframeRequest returned null", kfReq);
		kfReq.setStream(false);
		JsonNode body = dispatchPrepared("/api/chat", chat, kfReq);
		JsonNode options = assertNativeOptionsShape(body, "M1");
		assertEquals("item 7: the keyframe output cap must arrive as options.num_predict",
			Chat.KEYFRAME_MAX_TOKENS, options.get("num_predict").asInt());
		assertEquals("item 5: the keyframe context is the analyze context, not shrunk by the cap",
			Chat.ANALYZE_NUM_CTX, options.get("num_ctx").asInt());
		assertHasNot(body, "max_tokens", "renamed, not duplicated");
		assertEquals("analyze temperature", Chat.ANALYZE_TEMPERATURE, options.get("temperature").asDouble(), 0.0001);
		logger.info("[KI-72][WIRE][M1] PASS options=" + options);
	}

	/// CASE M2 - the generic analyze request on the PROXIED path: num_ctx pinned to ANALYZE_NUM_CTX
	/// (item 5 parity), max_tokens = ANALYZE_MAX_TOKENS, frequency_penalty absent (item 8),
	/// repeat_penalty present, think explicit (item 9). Drives the REAL private applyAnalyzeOptions.
	@Test
	public void caseM2_proxiedAnalyzeRequestParity() throws Exception {
		String base = startCaptureServer();
		String nonce = UUID.randomUUID().toString().substring(0, 8);
		BaseRecord user = getCreateUser("ki72WireUserM");
		assertNotNull("test user is null", user);

		BaseRecord conn = persistConnection(user, "KI72 M2 Conn " + nonce, base,
			ConnectionDialectEnumType.OPENAI_COMPAT, ConnectionUpstreamEnumType.OLLAMA);
		BaseRecord cfg = chatConfigWithDistinctOptions(user, "KI72 M2 " + nonce);
		cfg.set("connection", conn);
		Chat chat = new Chat(user, cfg, null);
		OpenAIRequest plain = chat.newRequest(chat.getModel());
		plain.setStream(false);
		chat.newMessage(plain, "hello there", Chat.userRole);

		OpenAIRequest areq = new OpenAIRequest();
		Method m = Chat.class.getDeclaredMethod("applyAnalyzeOptions", OpenAIRequest.class, OpenAIRequest.class);
		m.setAccessible(true);
		m.invoke(chat, plain, areq);
		areq.setStream(false);
		chat.newMessage(areq, "summarize", Chat.userRole);
		JsonNode body = dispatchPrepared("/v1/chat/completions", chat, areq);

		assertEquals("item 5: proxied analyze num_ctx must be ANALYZE_NUM_CTX, not chatOptions.num_ctx",
			Chat.ANALYZE_NUM_CTX, body.get("num_ctx").asInt());
		assertEquals("item 5: proxied analyze output cap", Chat.ANALYZE_MAX_TOKENS, body.get("max_tokens").asInt());
		assertEquals(Chat.ANALYZE_TEMPERATURE, body.get("temperature").asDouble(), 0.0001);
		assertHasNot(body, "frequency_penalty", "item 8: never on proxied Ollama, analyze path included");
		assertHasNot(body, "presence_penalty", "item 8");
		assertEquals("Ollama extension survives the analyze overrides", DISTINCT_REPEAT_PENALTY,
			body.get("repeat_penalty").asDouble(), 0.0001);
		assertEquals(DISTINCT_TOP_K, body.get("top_k").asInt());
		assertHas(body, "think", "item 9: explicit think on the analyze wire");
		assertFalse(body.get("think").asBoolean());
		assertHasNot(body, "options", "no native options object on OPENAI_COMPAT");
		logger.info("[KI-72][WIRE][M2] PASS");
	}
}
