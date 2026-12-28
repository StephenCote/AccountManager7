package org.cote.accountmanager.olio.llm;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.cote.accountmanager.io.IOSystem;
import org.cote.accountmanager.io.Query;
import org.cote.accountmanager.io.QueryUtil;
import org.cote.accountmanager.record.BaseRecord;
import org.cote.accountmanager.schema.FieldNames;
import org.cote.accountmanager.schema.ModelNames;
import org.cote.accountmanager.util.ConnectionProbeUtil;
import org.cote.accountmanager.util.JSONUtil;

/// "Detect from model" (2026-12-28): ask the model server what it knows about a model, so chat-config defaults can
/// follow the model instead of one-size templates.
///
/// What each server reports:
///   - Ollama POST /api/show: model_info["<arch>.context_length"] (the trained/native window), serving_context_length
///     (newer Ollama: the window it serves by default, e.g. a Modelfile num_ctx), the Modelfile `parameters` (the
///     publisher's sampling defaults: temperature, top_p, top_k, min_p, repeat_penalty, presence_penalty, ...),
///     details.parameter_size / quantization_level / family and capabilities.
///   - LiteLLM GET /model/info: model_info.max_input_tokens / max_output_tokens for the alias.
///   - llama.cpp-style OpenAI-compatible servers GET /v1/models: data[].meta.n_ctx_train.
///   - Azure OpenAI: nothing usable; reported as unsupported.
///
/// How the result is used: the model's window is a CEILING. num_ctx is never set above it (Ollama truncates past the
/// trained window, and it only costs memory), and max_tokens is kept to at most half the window so the prompt has room.
/// The task presets (chatConfig templates / the UX "Apply LLM Options Preset" list) still choose how much of that
/// window a task wants; detection only clamps them. "Model defaults" (the Modelfile sampling + the full window) is a
/// separate choice the UX offers alongside the presets.
///
/// Transport is ConnectionProbeUtil (5 s timeouts, no redirects, default trust store). The connection is read AS THE
/// CALLER through AccessPoint; its apiKey is used only for the one request and never returned.
public final class ModelCapabilityUtil {

	private static final Logger logger = LogManager.getLogger(ModelCapabilityUtil.class);

	/// olio.llm.chatOptions num_ctx maxValue.
	public static final int NUM_CTX_MAX = 131072;

	public static final String REASON_OK = "ok";
	public static final String REASON_UNSUPPORTED = "unsupported";
	public static final String REASON_NO_MODEL = "no_model";
	public static final String REASON_MODEL_MISSING = "model_missing";
	public static final String REASON_NO_INFO = "no_info";
	public static final String REASON_UNREADABLE = "connection_unreadable";

	/// Modelfile parameters that map 1:1 onto olio.llm.chatOptions fields.
	static final List<String> OPTION_KEYS = Arrays.asList(
		"temperature", "top_p", "top_k", "min_p", "repeat_penalty", "repeat_last_n",
		"presence_penalty", "frequency_penalty", "seed", "num_ctx"
	);
	private static final List<String> INT_KEYS = Arrays.asList("top_k", "repeat_last_n", "seed", "num_ctx");

	private static final String[] CONN_FIELDS = new String[] {
		FieldNames.FIELD_ID, FieldNames.FIELD_OBJECT_ID, FieldNames.FIELD_GROUP_ID, FieldNames.FIELD_OWNER_ID,
		FieldNames.FIELD_ORGANIZATION_ID, "serverUrl", "apiKey", FieldNames.FIELD_DIALECT, FieldNames.FIELD_UPSTREAM
	};

	private ModelCapabilityUtil() {
	}

	public static final class ModelCapabilities {
		String model;
		String reason = REASON_NO_INFO;
		String source;
		int nativeContext;
		int servingContext;
		int maxOutput;
		String parameterSize;
		String quantization;
		String family;
		List<String> capabilities = new ArrayList<>();
		Map<String, Object> modelOptions = new LinkedHashMap<>();

		public boolean isDetected() {
			return REASON_OK.equals(reason);
		}

		public String getReason() {
			return reason;
		}

		public int getNativeContext() {
			return nativeContext;
		}

		public int getServingContext() {
			return servingContext;
		}

		public int getMaxOutput() {
			return maxOutput;
		}

		public Map<String, Object> getModelOptions() {
			return modelOptions;
		}

		/// The most context the model can use: the trained window, else what the server serves. 0 = unknown.
		public int getContextLimit() {
			return nativeContext > 0 ? nativeContext : servingContext;
		}

		/// The full usable window, within the chatOptions field range. 0 = unknown.
		public int getRecommendedNumCtx() {
			int lim = getContextLimit();
			return lim > 0 ? Math.min(lim, NUM_CTX_MAX) : 0;
		}

		public Map<String, Object> toMap() {
			Map<String, Object> m = new LinkedHashMap<>();
			m.put("detected", isDetected());
			m.put("reason", reason);
			m.put("source", source);
			m.put("model", model);
			m.put("nativeContext", nativeContext);
			m.put("servingContext", servingContext);
			m.put("maxOutput", maxOutput);
			m.put("contextLimit", getContextLimit());
			m.put("parameterSize", parameterSize);
			m.put("quantization", quantization);
			m.put("family", family);
			m.put("capabilities", capabilities);
			m.put("modelOptions", modelOptions);
			/// "Model defaults": the publisher's sampling with the full window and an answer budget that fits.
			Map<String, Object> rec = new LinkedHashMap<>(modelOptions);
			int ctx = getRecommendedNumCtx();
			if (ctx > 0) {
				rec.put("num_ctx", ctx);
			}
			else {
				rec.remove("num_ctx");
			}
			m.put("recommended", rec);
			return m;
		}
	}

	// ─── clamping (shared rule with the UX preset dialog, formDef.js clampToModel) ─────────────────────

	/// num_ctx never above the model's window. limit <= 0 (unknown) leaves the value alone.
	public static int clampNumCtx(int numCtx, int contextLimit) {
		if (contextLimit <= 0 || numCtx <= 0) return numCtx;
		return Math.min(numCtx, Math.min(contextLimit, NUM_CTX_MAX));
	}

	/// max_tokens at most half the window (room for the prompt) and never above a reported output limit.
	public static int clampMaxTokens(int maxTokens, int numCtx, int maxOutput) {
		int v = maxTokens;
		if (numCtx > 0 && v > numCtx / 2) v = numCtx / 2;
		if (maxOutput > 0 && v > maxOutput) v = maxOutput;
		return v;
	}

	/// Clamp a chatOptions record in place to the detected limits. Returns true when something changed.
	public static boolean applyLimits(BaseRecord chatOptions, ModelCapabilities caps) {
		if (chatOptions == null || caps == null || !caps.isDetected()) return false;
		boolean changed = false;
		try {
			int ctx = chatOptions.get("num_ctx");
			int nctx = clampNumCtx(ctx, caps.getContextLimit());
			if (nctx != ctx) {
				chatOptions.set("num_ctx", nctx);
				changed = true;
			}
			int mt = chatOptions.get("max_tokens");
			int nmt = clampMaxTokens(mt, nctx, caps.maxOutput);
			if (nmt != mt) {
				chatOptions.set("max_tokens", nmt);
				changed = true;
			}
		}
		catch (Exception e) {
			logger.warn("applyLimits: " + e.getMessage());
		}
		return changed;
	}

	// ─── detection ──────────────────────────────────────────────────────────────────────────────────

	/// Detect for a connection the CALLER can read (by id or objectId). PBAC: a connection the caller cannot read is
	/// reported as REASON_UNREADABLE, the same as one that does not exist.
	public static ModelCapabilities detect(BaseRecord user, Long connectionId, String connectionObjectId, String model, String apiVersion) {
		BaseRecord conn = findConnection(user, connectionId, connectionObjectId);
		if (conn == null) {
			ModelCapabilities c = new ModelCapabilities();
			c.model = model;
			c.reason = REASON_UNREADABLE;
			return c;
		}
		LLMServiceEnumType svc = ChatUtil.resolveServiceType(conn, null);
		String key = null;
		try {
			key = conn.get("apiKey");
		}
		catch (Exception e) {
			logger.warn("detect: apiKey could not be resolved (" + e.getClass().getSimpleName() + ")");
		}
		return detect(svc, conn.get("serverUrl"), key, model, apiVersion);
	}

	private static BaseRecord findConnection(BaseRecord user, Long id, String objectId) {
		if (user == null || ((id == null || id <= 0L) && (objectId == null || objectId.isBlank()))) return null;
		Query q = (objectId != null && !objectId.isBlank())
			? QueryUtil.createQuery(ModelNames.MODEL_CONNECTION, FieldNames.FIELD_OBJECT_ID, objectId.trim())
			: QueryUtil.createQuery(ModelNames.MODEL_CONNECTION, FieldNames.FIELD_ID, id);
		q.field(FieldNames.FIELD_ORGANIZATION_ID, user.get(FieldNames.FIELD_ORGANIZATION_ID));
		q.setRequest(CONN_FIELDS);
		q.setCache(false);
		return IOSystem.getActiveContext().getAccessPoint().find(user, q);
	}

	/// Detect against a server directly (setup seeding, where the connection is being created from these values).
	public static ModelCapabilities detect(LLMServiceEnumType svc, String serverUrl, String apiKey, String model, String apiVersion) {
		ModelCapabilities none = new ModelCapabilities();
		none.model = model;
		if (model == null || model.isBlank()) {
			none.reason = REASON_NO_MODEL;
			return none;
		}
		if (serverUrl == null || serverUrl.isBlank()) {
			none.reason = ConnectionProbeUtil.REASON_NOT_CONFIGURED;
			return none;
		}
		LLMServiceEnumType s = svc != null ? svc : LLMServiceEnumType.UNKNOWN;
		Map<String, String> h = new HashMap<>();
		switch (s) {
			case OLLAMA: {
				ConnectionProbeUtil.Probe p = ConnectionProbeUtil.postJson(ConnectionProbeUtil.join(serverUrl, "/api/show"), null,
					JSONUtil.exportObject(Map.of("model", model.trim())));
				return fromProbe(p, model, body -> parseOllamaShow(model, body), true);
			}
			case OPENAI_COMPAT: {
				if (apiKey != null && !apiKey.isBlank()) h.put("Authorization", "Bearer " + apiKey);
				/// LiteLLM first; a server without /model/info (llama.cpp, vLLM) answers 404 and gets /v1/models.
				ConnectionProbeUtil.Probe p = ConnectionProbeUtil.get(ConnectionProbeUtil.join(serverUrl, "/model/info"), h);
				if (p.isAnswered() && p.getHttpStatus() == 200) {
					ModelCapabilities c = parseLiteLlmModelInfo(model, p.getBody());
					if (c.isDetected() || REASON_MODEL_MISSING.equals(c.reason)) return c;
				}
				ConnectionProbeUtil.Probe p2 = ConnectionProbeUtil.get(ConnectionProbeUtil.join(serverUrl, "/v1/models"), h);
				return fromProbe(p2, model, body -> parseOpenAiModels(model, body), false);
			}
			default:
				none.reason = REASON_UNSUPPORTED;
				none.source = s.name().toLowerCase();
				return none;
		}
	}

	private interface BodyParser {
		ModelCapabilities parse(String body);
	}

	private static ModelCapabilities fromProbe(ConnectionProbeUtil.Probe p, String model, BodyParser parser, boolean notFoundIsMissing) {
		if (p.isAnswered() && p.getHttpStatus() == 200) {
			return parser.parse(p.getBody());
		}
		ModelCapabilities c = new ModelCapabilities();
		c.model = model;
		if (!p.isAnswered()) {
			c.reason = p.getReason();
		}
		else if (p.getHttpStatus() == 401 || p.getHttpStatus() == 403) {
			c.reason = ConnectionProbeUtil.REASON_AUTH;
		}
		else if (notFoundIsMissing && p.getHttpStatus() == 404) {
			/// Ollama /api/show answers 404 for a model that is not pulled.
			c.reason = REASON_MODEL_MISSING;
		}
		else {
			c.reason = p.statusReason();
		}
		return c;
	}

	// ─── parsers (pure; unit-tested against captured bodies) ────────────────────────────────────────

	@SuppressWarnings("unchecked")
	static ModelCapabilities parseOllamaShow(String model, String body) {
		ModelCapabilities c = new ModelCapabilities();
		c.model = model;
		c.source = "ollama";
		Map<String, Object> m = map(body);
		if (m == null) {
			return c;
		}
		Object mi = m.get("model_info");
		if (mi instanceof Map) {
			Map<String, Object> info = (Map<String, Object>) mi;
			Object arch = info.get("general.architecture");
			if (arch != null) {
				c.nativeContext = intOf(info.get(arch + ".context_length"));
			}
			if (c.nativeContext <= 0) {
				for (Map.Entry<String, Object> e : info.entrySet()) {
					if (e.getKey().endsWith(".context_length") && !e.getKey().contains("original")) {
						c.nativeContext = Math.max(c.nativeContext, intOf(e.getValue()));
					}
				}
			}
		}
		Object d = m.get("details");
		if (d instanceof Map) {
			Map<String, Object> det = (Map<String, Object>) d;
			c.parameterSize = str(det.get("parameter_size"));
			c.quantization = str(det.get("quantization_level"));
			c.family = str(det.get("family"));
		}
		Object caps = m.get("capabilities");
		if (caps instanceof List) {
			for (Object o : (List<?>) caps) if (o != null) c.capabilities.add(o.toString());
		}
		c.modelOptions.putAll(parseModelfileParameters(str(m.get("parameters"))));
		c.servingContext = intOf(m.get("serving_context_length"));
		if (c.servingContext <= 0 && c.modelOptions.get("num_ctx") instanceof Number) {
			c.servingContext = ((Number) c.modelOptions.get("num_ctx")).intValue();
		}
		/// The Modelfile's num_ctx is the serving window, not a sampling default; the window is reported separately.
		c.modelOptions.remove("num_ctx");
		c.reason = (c.getContextLimit() > 0 || !c.modelOptions.isEmpty()) ? REASON_OK : REASON_NO_INFO;
		return c;
	}

	/// Ollama `parameters`: one "name   value" per line; repeated names (stop) are lists. Only the numeric chatOptions
	/// knobs are kept.
	static Map<String, Object> parseModelfileParameters(String text) {
		Map<String, Object> out = new LinkedHashMap<>();
		if (text == null) return out;
		for (String line : text.split("\\r?\\n")) {
			String t = line.trim();
			if (t.isEmpty()) continue;
			String[] kv = t.split("\\s+", 2);
			if (kv.length < 2 || !OPTION_KEYS.contains(kv[0])) continue;
			try {
				if (INT_KEYS.contains(kv[0])) {
					out.put(kv[0], (int) Double.parseDouble(kv[1].trim()));
				}
				else {
					out.put(kv[0], Double.parseDouble(kv[1].trim()));
				}
			}
			catch (NumberFormatException e) {
				/// not numeric; ignore
			}
		}
		return out;
	}

	@SuppressWarnings("unchecked")
	static ModelCapabilities parseLiteLlmModelInfo(String model, String body) {
		ModelCapabilities c = new ModelCapabilities();
		c.model = model;
		c.source = "litellm";
		Map<String, Object> m = map(body);
		if (m == null || !(m.get("data") instanceof List)) {
			return c;
		}
		for (Object o : (List<?>) m.get("data")) {
			if (!(o instanceof Map)) continue;
			Map<String, Object> e = (Map<String, Object>) o;
			if (!sameModel(str(e.get("model_name")), model)) continue;
			Object mi = e.get("model_info");
			if (mi instanceof Map) {
				Map<String, Object> info = (Map<String, Object>) mi;
				c.nativeContext = intOf(info.get("max_input_tokens"));
				if (c.nativeContext <= 0) c.nativeContext = intOf(info.get("max_tokens"));
				c.maxOutput = intOf(info.get("max_output_tokens"));
			}
			c.reason = c.getContextLimit() > 0 ? REASON_OK : REASON_NO_INFO;
			return c;
		}
		c.reason = REASON_MODEL_MISSING;
		return c;
	}

	@SuppressWarnings("unchecked")
	static ModelCapabilities parseOpenAiModels(String model, String body) {
		ModelCapabilities c = new ModelCapabilities();
		c.model = model;
		c.source = "openai_compat";
		Map<String, Object> m = map(body);
		if (m == null || !(m.get("data") instanceof List)) {
			return c;
		}
		for (Object o : (List<?>) m.get("data")) {
			if (!(o instanceof Map)) continue;
			Map<String, Object> e = (Map<String, Object>) o;
			if (!sameModel(str(e.get("id")), model)) continue;
			Object meta = e.get("meta");
			if (meta instanceof Map) {
				c.nativeContext = intOf(((Map<String, Object>) meta).get("n_ctx_train"));
			}
			int mml = intOf(e.get("max_model_len"));
			if (c.nativeContext <= 0 && mml > 0) c.nativeContext = mml;
			c.reason = c.getContextLimit() > 0 ? REASON_OK : REASON_NO_INFO;
			return c;
		}
		c.reason = REASON_MODEL_MISSING;
		return c;
	}

	private static boolean sameModel(String a, String b) {
		if (a == null || b == null) return false;
		return ConnectionProbeUtil.stripLatest(a.trim()).equals(ConnectionProbeUtil.stripLatest(b.trim()));
	}

	private static Map<String, Object> map(String body) {
		if (body == null || body.isBlank()) return null;
		try {
			return JSONUtil.getMap(body.getBytes(StandardCharsets.UTF_8), String.class, Object.class);
		}
		catch (Exception e) {
			logger.warn("Model info was not JSON: " + e.getClass().getSimpleName());
			return null;
		}
	}

	private static int intOf(Object o) {
		if (o instanceof Number) return ((Number) o).intValue();
		if (o instanceof String) {
			try {
				return (int) Double.parseDouble((String) o);
			}
			catch (NumberFormatException e) {
				return 0;
			}
		}
		return 0;
	}

	private static String str(Object o) {
		return o == null ? null : o.toString();
	}

	/// For log lines only (never includes the key).
	static String describe(ModelCapabilities c) {
		return "model=" + c.model + " reason=" + c.reason + " native=" + c.nativeContext + " serving=" + c.servingContext
			+ " maxOutput=" + c.maxOutput + " options=" + c.modelOptions.keySet();
	}
}
