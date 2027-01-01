package org.cote.accountmanager.olio.llm;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.cote.accountmanager.exceptions.FactoryException;
import org.cote.accountmanager.exceptions.FieldException;
import org.cote.accountmanager.exceptions.ModelNotFoundException;
import org.cote.accountmanager.exceptions.ValueException;
import org.cote.accountmanager.exceptions.WriterException;
import org.cote.accountmanager.io.IOContext;
import org.cote.accountmanager.io.IOSystem;
import org.cote.accountmanager.io.ParameterList;
import org.cote.accountmanager.io.Query;
import org.cote.accountmanager.io.QueryUtil;
import org.cote.accountmanager.olio.NarrativeUtil;
import org.cote.accountmanager.olio.sd.SDUtil;
import org.cote.accountmanager.olio.OlioUtil;
import org.cote.accountmanager.olio.OlioTaskAgent;
import org.cote.accountmanager.olio.PersonalityProfile;
import org.cote.accountmanager.olio.ProfileUtil;
import org.cote.accountmanager.olio.schema.OlioFieldNames;
import org.cote.accountmanager.olio.schema.OlioModelNames;
import org.cote.accountmanager.record.BaseRecord;
import org.cote.accountmanager.record.RecordFactory;
import org.cote.accountmanager.record.RecordSerializerConfig;
import org.cote.accountmanager.schema.FieldNames;
import org.cote.accountmanager.schema.ModelNames;
import org.cote.accountmanager.util.AuditUtil;
import org.cote.accountmanager.util.ClientUtil;
import org.cote.accountmanager.util.FileUtil;
import org.cote.accountmanager.util.JSONUtil;
import org.cote.accountmanager.util.ResourceUtil;
import org.cote.accountmanager.util.MemoryUtil;
import org.cote.accountmanager.util.BinaryUtil;
import org.cote.accountmanager.util.LLMConnectionManager;
import org.cote.accountmanager.util.ByteModelUtil;
import org.cote.accountmanager.util.ThumbnailUtil;
import org.cote.accountmanager.tools.ImageTagUtil;
import org.cote.accountmanager.tools.ImageTagResponse;
import org.cote.accountmanager.mcp.McpContextBuilder;
import org.cote.accountmanager.util.VectorUtil;
import org.cote.accountmanager.util.VectorUtil.ChunkEnumType;
import org.cote.accountmanager.schema.type.ConnectionDialectEnumType;
import org.cote.accountmanager.schema.type.ConnectionUpstreamEnumType;
import org.cote.accountmanager.schema.type.MemoryTypeEnumType;
import org.cote.accountmanager.olio.llm.policy.ChatAutotuner;
import org.cote.accountmanager.olio.llm.policy.ChatAutotuner.AutotuneResult;
import org.cote.accountmanager.olio.llm.policy.ResponseComplianceEvaluator;
import org.cote.accountmanager.olio.llm.policy.ResponsePolicyEvaluator;
import org.cote.accountmanager.olio.llm.policy.ResponsePolicyEvaluator.PolicyEvaluationResult;
import org.cote.accountmanager.olio.llm.policy.ResponsePolicyEvaluator.PolicyViolation;

public class Chat {

	public static final String userRole = "user";
	public static final String assistantRole = "assistant";
	public static final String systemRole = "system";
	private static final String CHAT_OPS_RESOURCE = "chatOperations";

	/// Whitelist of Material Symbols icon names the chat title generator may return.
	/// Kept in sync with the allowed list in chatOperations.json titleSystem.
	/// LLMs hallucinate non-existent icon names; anything not in this set falls back to "chat".
	private static final java.util.Set<String> ALLOWED_CHAT_ICONS = java.util.Set.of(
		"chat", "forum", "mail", "sms", "call", "group", "person", "support_agent",
		"psychology", "school", "science", "book", "library_books", "menu_book", "article", "edit_note", "lightbulb", "quiz",
		"code", "terminal", "smart_toy", "computer", "web", "settings", "memory", "bug_report",
		"palette", "brush", "image", "photo_camera", "music_note", "theater_comedy", "draw", "movie",
		"hiking", "sports_esports", "sports_baseball", "fitness_center", "restaurant", "travel_explore", "flight", "directions_car", "pets",
		"work", "business_center", "task", "event", "schedule", "list_alt", "fact_check",
		"home", "bed", "kitchen", "shopping_cart", "family_restroom", "child_care",
		"payments", "savings", "account_balance", "attach_money",
		"medical_services", "healing", "favorite", "monitor_heart",
		"park", "eco", "water_drop", "wb_sunny",
		"build", "construction", "handyman",
		"star", "help", "info", "lock", "public", "question_mark", "warning"
	);
	
	protected IOContext ioContext = null;
	public static final Logger logger = LogManager.getLogger(Chat.class);

	/// Recommended Layer 3 cosine-similarity cutoff; see ChatMemoryParams (memory.recall step param, 0 = this value).
	public static final double DEFAULT_RECALL_MIN_SIMILARITY = ChatMemoryParams.DEFAULT_RECALL_MIN_SIMILARITY;

	/// Memory recall / extraction settings for this Chat (formerly chatConfig memory* fields). A workflow turn sets them
	/// from its memory.recall / memory.extract step params; otherwise they are the old model defaults.
	private ChatMemoryParams memoryParams = ChatMemoryParams.defaults();
	/// Where the memory-extraction cadence marker lives (formerly chatConfig.lastMemoryExtractionAt). A workflow turn
	/// binds it to the session's olio.llm.workflowInstance state; a bare Chat keeps it in memory for its own lifetime.
	private MemoryMarkerStore memoryMarkerStore = new MemoryMarkerStore.InMemory();

	public ChatMemoryParams getMemoryParams() { return memoryParams; }
	public void setMemoryParams(ChatMemoryParams memoryParams) { this.memoryParams = (memoryParams != null ? memoryParams : ChatMemoryParams.defaults()); }
	public MemoryMarkerStore getMemoryMarkerStore() { return memoryMarkerStore; }
	public void setMemoryMarkerStore(MemoryMarkerStore store) { this.memoryMarkerStore = (store != null ? store : new MemoryMarkerStore.InMemory()); }
	private BaseRecord promptConfig = null;
	private BaseRecord promptTemplate = null;
	private BaseRecord chatConfig = null;
	private boolean chatMode = true;
	private boolean includeMessageHistory = chatMode;
	private boolean persistSession = true;

	private static int contextSize = 8192;

	private String saveName = "chat.json";
	private BaseRecord user = null;
	private int pruneSkip = 1;
	private boolean forceJailbreak = false;
	private boolean streamMode = false;
	private int remind = 6;
	private int messageTrim = 20;
	private int keyFrameEvery = 20;
	private LLMServiceEnumType serviceType = LLMServiceEnumType.OPENAI;
	/// KI-72: upstream MODEL-SERVER FAMILY, resolved once in configureChat from
	/// system.connection.upstream. Left UNKNOWN for an instance that was never configured from a
	/// connection (every `new Chat(); setServiceType(...)` in the tests) - getUpstream() infers in
	/// that case, which is what preserves the pre-KI-72 behaviour for those instances.
	private ConnectionUpstreamEnumType upstream = ConnectionUpstreamEnumType.UNKNOWN;
	private String model = null;
	private String serverUrl = null;
	private String apiVersion = null;
	private String authorizationToken = null;
	private boolean deferRemote = false;
	/// Phase 3 (chatRefactor2): Stash the incoming user message so Layer 3 semantic recall
	/// can use it during refreshSystemPrompt() before the message is added to the request.
	private String pendingUserMessage = null;
	/// Memories recalled by similarity to the latest user message (Layer 3), formatted as a note that
	/// chatInternal places just before that message on the WIRE only (chatConfig.memoryRecallInSystemPrompt
	/// false, the default). Built by retrieveRelevantMemories; bound to the request refreshSystemPrompt
	/// rebuilt (recallNoteRequest) so it never lands on an unrelated call made by this Chat instance
	/// (memory extraction, keyframes, titles). Never persisted to the session.
	private String pendingRecallNote = null;
	private OpenAIRequest recallNoteRequest = null;
	/// Phase 0 (ConversationQualityPlan): snapshot of memory `summary`
	/// strings that were injected on the most recent turn. Read by tests
	/// and (in later phases) by quality evaluators to compute memUtil —
	/// how much of the injected memory content the LLM actually echoed
	/// back in its response. Reset on each call to retrieveRelevantMemories.
	private volatile List<String> lastInjectedMemorySummaries = new ArrayList<>();
	/// Phase 1 (ConversationQualityPlan): rolling window of recent
	/// assistant response contents. Used to detect echo before the next
	/// LLM call so a one-shot steering message can be injected.
	/// Most-recent-first. Capped at RECENT_ASSISTANT_WINDOW entries.
	private final java.util.LinkedList<String> recentAssistantContent = new java.util.LinkedList<>();
	private static final int RECENT_ASSISTANT_WINDOW = 3;
	/// Tracks whether the LAST detection cycle decided we're echoing.
	/// Exposed for test / observability via wasEchoingLastTurn().
	private volatile boolean lastEchoDetected = false;
	private volatile double lastEchoScore = 0.0;
	private boolean enableKeyFrame = true;
	private IChatListener listener = null;
	/// The chatRequest objectId — different from the session/OpenAIRequest objectId.
	/// Set by ChatListener.sendMessageToServer for use in title/icon event routing.
	private String chatRequestObjectId = null;
	/// The sender's zone for this turn, from the ephemeral chatRequest.clientTimeZone the browser sends. Display only
	/// (${now.*}, ${chat.*}, memory ages); null means the server zone.
	private volatile java.time.ZoneId clientZone = null;
	private int requestTimeout = 120;
	/// Phase 14: Separate timeout for internal analyze/memory extraction LLM calls.
	/// Default 120s. Legacy configs without the field keep this default.
	private int analyzeTimeout = 120;

	/**
	 * Why the most recent buffer-mode call on THIS thread returned null.
	 *
	 * <p>Buffer mode returns a bare null for every failure — a non-200, a timeout, an interrupt —
	 * so the caller cannot tell them apart, and the one piece of information that actually matters
	 * is discarded. Measured 2026-09-14: a user mistyped a model name, Ollama answered
	 * {@code HTTP 404 {"error":"model 'qweb3:8b' not found"}} in 12ms, the message was logged here
	 * and then dropped, and the extraction reported "the model server appears to be down". The
	 * server was fine; the name had a typo.
	 *
	 * <p>A ThreadLocal, NOT a shared field: the value describes the call one thread just made, and
	 * the bounded job pool plus ordinary request threads run these concurrently. A shared field
	 * would hand one caller another's error — the cross-tenant hazard {@code architecture.md}
	 * warns about. Callers should clear it before a call and read it immediately after a null.
	 */
	private static final ThreadLocal<String> LAST_CALL_ERROR = new ThreadLocal<>();

	/**
	 * Whether the most recent buffer-mode call on THIS thread failed because the model server could
	 * not be reached at all (connect timeout, connection refused, unknown host, no route) — as
	 * opposed to a server that accepted the request and was slow, or answered with an error.
	 *
	 * <p>Typed, not a string match: HttpConnectTimeoutException is a subclass of HttpTimeoutException,
	 * so until this existed a host that had dropped off the network was reported as
	 * "Request timed out after 900 seconds" after 10s, and the extraction loop — which treats a slow
	 * failure as "the model is alive, keep going" — burned through every chunk of a chapter in 140s and
	 * reported the run complete with zero scenes. Measured 2026-09-25 when the Ollama host went down
	 * mid-run.
	 */
	private static final ThreadLocal<Boolean> LAST_CALL_UNREACHABLE = new ThreadLocal<>();

	/**
	 * Whether the most recent buffer-mode call on THIS thread was cut off MID-REPLY: the server had
	 * started answering and then stopped. Two shapes, both set here and nowhere else:
	 * <ul>
	 *   <li>the mid-stream idle watchdog ({@code chatConfig.streamIdleTimeoutSeconds}) force-closed
	 *       the body after no data arrived for the configured interval — the call returns null and
	 *       {@link #getLastCallError()} says so;</li>
	 *   <li>the stream ended WITHOUT its terminator ({@code [DONE]} / {@code finish_reason} /
	 *       {@code done:true}) — the call returns whatever content had arrived, which for a JSON
	 *       reply is a truncated object.</li>
	 * </ul>
	 * Distinct from a request timeout (the server never finished within the deadline) and from an
	 * unreachable host, because the right response differs: a stalled proxy stream is worth one
	 * re-attempt, a timeout is not. Before this existed a LiteLLM stall landed in the extraction
	 * loop as a slow "Error during streaming chat response: ... closed" that was never retried.
	 */
	private static final ThreadLocal<Boolean> LAST_CALL_STALLED = new ThreadLocal<>();

	/**
	 * Whether the most recent buffer-mode call on THIS thread was cut short by the runaway detector:
	 * the model kept generating, but its output had started repeating itself verbatim (see
	 * {@link RunawayDetector}). The exchange is torn down, the content is truncated at the point
	 * where the repetition began and returned, and {@link #LAST_CALL_STALLED} is ALSO set so the
	 * existing "unfinished reply, worth one re-attempt" handling applies unchanged. This flag exists
	 * so a caller that wants to word its re-attempt differently (a loop is not a cut-off) can tell
	 * the two apart without matching on the reason string.
	 *
	 * <p>Measured 2026-10-05 (Ourselves.doc, extract-scenes-chunk 6/10): after 12 distinct scenes
	 * the model alternated two scene objects verbatim 45 times at a steady 34 tok/s until the 300s
	 * deadline — 48,710 characters for a chunk whose healthy neighbours answered in ~600 tokens.
	 * Nothing in the stream reader could tell that from a long legitimate reply, so the call ran to
	 * the full timeout and the chunk was then NOT retried (a timeout is never retried).
	 */
	private static final ThreadLocal<Boolean> LAST_CALL_RUNAWAY = new ThreadLocal<>();

	/**
	 * The {@code finish_reason} the model server put on the LAST streamed choice of the most recent
	 * buffer-mode call on THIS thread ({@code stop}, {@code length}, {@code content_filter}, ...), or
	 * null when the stream ended without one (Ollama's native format, a torn-down exchange, or a call
	 * that never got past the preamble). {@link #processStreamChunk} runs on the HttpClient worker that
	 * completes the stream future — NOT on the calling thread — so it writes the reason into a per-call
	 * holder ({@code finishReasonOut}) and {@link #chatInternal} publishes that into this ThreadLocal on
	 * the calling thread after the buffer latch, next to {@code LAST_CALL_STALLED} / {@code LAST_CALL_RUNAWAY}
	 * (the same hand-off {@code sawTerminator} / {@code runawayFired} use). The first UAT-5 fix set the
	 * ThreadLocal inside the consumer; it passed under an emulator that completed inline and never fired
	 * in Tomcat (ledger §6.C 313). Cleared at the start of every {@link #chatInternal}.
	 *
	 * <p>Why it exists (UAT-5, measured 2026-11-15 on the fan-out set through LiteLLM → Azure): the
	 * provider's completion-side content filter withholds a completion the model already wrote — the
	 * stream ends {@code finish_reason: content_filter} with the content empty or a {@code {"} fragment
	 * while usage bills the full generation (1204 completion tokens). Before this field the only
	 * evidence was the absence of content, which {@code PictureBookUtil.callLlmInternal} classified as
	 * an infrastructure failure ("Null LLM response" → "the model did not finish within the request
	 * timeout") or, for the fragment, as a successful reply with no scenes. Neither is what happened:
	 * the model answered and the route declined to deliver it, which is a refusal — retryable with a
	 * different model, never with the same one.
	 */
	private static final ThreadLocal<String> LAST_CALL_FINISH_REASON = new ThreadLocal<>();

	/**
	 * The reason the last buffer-mode call on this thread returned null — or, when the runaway
	 * detector cut the reply short, why the returned content was truncated. Null if unknown.
	 */
	public static String getLastCallError() {
		return LAST_CALL_ERROR.get();
	}

	/** True when the last buffer-mode call on this thread was cut short by the runaway detector (see {@link #LAST_CALL_RUNAWAY}). */
	public static boolean isLastCallRunaway() {
		return Boolean.TRUE.equals(LAST_CALL_RUNAWAY.get());
	}

	/** True when the last buffer-mode call on this thread could not connect to the model server. */
	public static boolean isLastCallUnreachable() {
		return Boolean.TRUE.equals(LAST_CALL_UNREACHABLE.get());
	}

	/** True when the last buffer-mode call on this thread was cut off mid-reply (see {@link #LAST_CALL_STALLED}). */
	public static boolean isLastCallStalled() {
		return Boolean.TRUE.equals(LAST_CALL_STALLED.get());
	}

	/** The {@code finish_reason} of the last buffer-mode call on this thread, or null (see {@link #LAST_CALL_FINISH_REASON}). */
	public static String getLastCallFinishReason() {
		return LAST_CALL_FINISH_REASON.get();
	}

	/** True when the last buffer-mode call on this thread ended {@code finish_reason: content_filter} — the provider withheld the completion (see {@link #LAST_CALL_FINISH_REASON}). */
	public static boolean isLastCallContentFiltered() {
		return "content_filter".equalsIgnoreCase(LAST_CALL_FINISH_REASON.get());
	}

	/** Clear before issuing a call, so a stale reason from earlier work on a pooled thread is never read back. */
	public static void clearLastCallError() {
		LAST_CALL_ERROR.remove();
		LAST_CALL_UNREACHABLE.remove();
		LAST_CALL_STALLED.remove();
		LAST_CALL_RUNAWAY.remove();
		LAST_CALL_FINISH_REASON.remove();
	}

	/**
	 * Runaway-generation detector for buffer-mode replies: fires when the reply has become
	 * PERIODIC — its tail is at least {@link #MIN_REPEATS} consecutive verbatim copies of one block
	 * of text (the period), covering at least {@link #MIN_LOOP_CHARS} characters — or, for a long
	 * period, just two copies covering {@link #LONG_LOOP_CHARS}. The period is found from the
	 * trailing {@link #WINDOW_CHARS} characters: wherever they last occurred before is one period back.
	 *
	 * <p>Deliberately model-agnostic and prompt-agnostic: it reads nothing but the text. Requiring the
	 * whole period to repeat — not just a recurring window — is what separates a sampler stuck in a
	 * cycle from legitimate repetition: a poem's refrain, a repeated JSON key, or a list of distinct
	 * items that each carry the same long boilerplate (an SD style suffix, say) all recur, but the
	 * text BETWEEN the copies differs, so no period repeats and nothing fires. Sampling/penalty
	 * settings that make cycles less likely belong on the chatConfig; this is the backstop for when
	 * they fail.
	 *
	 * <p>{@link #firstRepeatIndex} is the earliest point at which the reply first said (a window of)
	 * what it then kept saying — the first occurrence of any {@link #WINDOW_CHARS}-character stretch
	 * of the looped block. The caller truncates there, so what survives is everything the model
	 * produced before it began repeating itself, including the lead-in where it was converging on the
	 * loop with near-copies.
	 */
	public static final class RunawayDetector {
		public static final int WINDOW_CHARS = 300;
		/// Was 5: on a 4.8K-char period that is ~24K chars (~4 min at 30 tok/s) of GPU before the cut
		/// (Ourselves.doc chunks 3 and 10, 2026-10-05). Three consecutive verbatim copies is still not
		/// something a refrain or a boilerplate-sharing list produces (the text between differs).
		public static final int MIN_REPEATS = 3;
		/// The loop must cover at least this much of the tail however many copies that takes, so a
		/// short line repeated three times is not a runaway.
		public static final int MIN_LOOP_CHARS = 1500;
		/// Two consecutive verbatim copies that together cover this much ARE a runaway: nothing
		/// legitimate repeats 4K+ characters back to back, and waiting for a third is another minute.
		public static final int LONG_LOOP_CHARS = 8000;
		/// Re-check only after this much new text — indexOf over a 50K-char reply per token is wasteful.
		public static final int CHECK_STRIDE_CHARS = 64;
		/// Spacing of the loop-block windows probed when locating the cut; bounds the cost of a fire
		/// and is how far past the loop's first copy the cut can land (salvage drops the partial item).
		public static final int CUT_PROBE_STRIDE_CHARS = 50;

		private int lastCheckedLength = 0;
		/// Non-overlapping occurrences of the trailing window in the whole reply (for the message).
		public int repeats = 0;
		/// Length of the repeating block and how many consecutive verbatim copies end the reply.
		public int period = 0;
		public int periodCopies = 0;
		public int firstRepeatIndex = -1;

		/// Returns true when the content is judged a runaway. Cheap when nothing new has arrived.
		public boolean check(String content) {
			if (content == null) return false;
			int len = content.length();
			if (len < MIN_LOOP_CHARS || len - lastCheckedLength < CHECK_STRIDE_CHARS) return false;
			lastCheckedLength = len;
			int tailStart = len - WINDOW_CHARS;
			String tail = content.substring(tailStart);

			/// Each earlier occurrence of the tail, nearest first, is a candidate period. The nearest
			/// usually is the period; it is not when the window happens to fall on text two loop
			/// items share (the same JSON keys in both scenes), so keep looking outward.
			int d = 0;
			int copies = 0;
			for (int prev = content.lastIndexOf(tail, tailStart - 1); prev >= 0; prev = content.lastIndexOf(tail, prev - 1)) {
				int cand = tailStart - prev;
				int n = 1;
				int pos = len - cand;
				while (pos - cand >= 0 && content.regionMatches(pos - cand, content, pos, cand)) {
					pos -= cand;
					n++;
				}
				boolean loop = (n >= MIN_REPEATS && n * cand >= MIN_LOOP_CHARS)
					|| (n >= 2 && n * cand >= LONG_LOOP_CHARS);
				if (loop) {
					d = cand;
					copies = n;
					break;
				}
			}
			if (d == 0) return false;

			int count = 1;
			int first = -1;
			int idx = content.indexOf(tail);
			while (idx >= 0 && idx < tailStart) {
				if (first < 0) first = idx;
				count++;
				idx = content.indexOf(tail, idx + WINDOW_CHARS);
			}
			/// The cut: the earliest first occurrence of any WINDOW_CHARS-long window of the looped
			/// block (probed at a stride). The block is read circularly — it is aligned to the end of
			/// the reply, not to where the model's loop happens to start — and unrolled far enough
			/// that every probe is a full window even when the period is shorter than one. Never
			/// later than the tail's own first occurrence.
			int cut = first;
			String block = content.substring(len - d);
			StringBuilder unrolled = new StringBuilder(block);
			while (unrolled.length() < d + WINDOW_CHARS) unrolled.append(block);
			int probeStride = Math.max(1, Math.min(CUT_PROBE_STRIDE_CHARS, d));
			for (int off = 0; off < d; off += probeStride) {
				int at = content.indexOf(unrolled.substring(off, off + WINDOW_CHARS));
				if (at >= 0 && at < cut) cut = at;
			}
			repeats = count;
			period = d;
			periodCopies = copies;
			firstRepeatIndex = cut;
			return true;
		}
	}

	/// Kill switch for the runaway detector (buffer mode only). Default on; -Dllm.runaway.detect=false
	/// turns it off for a JVM, setRunawayDetectionEnabled(false) for a test.
	private static volatile boolean runawayDetectionEnabled =
		!"false".equalsIgnoreCase(System.getProperty("llm.runaway.detect", "true"));

	public static void setRunawayDetectionEnabled(boolean enabled) {
		runawayDetectionEnabled = enabled;
	}

	/// Test-only seam, paired with setLastCallErrorForTest: reproduces the unreachable-host failure shape.
	public static void setLastCallUnreachableForTest(boolean unreachable) {
		LAST_CALL_UNREACHABLE.set(unreachable);
	}

	/// Test-only seam: reproduces the mid-reply stall shape (idle watchdog close / missing terminator).
	public static void setLastCallStalledForTest(boolean stalled) {
		LAST_CALL_STALLED.set(stalled);
	}

	/// Test-only seam: reproduces the runaway-detector shape (a stall whose cause was verbatim repetition).
	public static void setLastCallRunawayForTest(boolean runaway) {
		LAST_CALL_RUNAWAY.set(runaway);
	}

	/** True when any throwable in the cause chain says the remote host could not be connected to. */
	static boolean isConnectivityFailure(Throwable t) {
		Throwable cur = t;
		int guard = 0;
		while (cur != null && guard++ < 16) {
			if (cur instanceof java.net.http.HttpConnectTimeoutException
					|| cur instanceof java.net.ConnectException
					|| cur instanceof java.net.UnknownHostException
					|| cur instanceof java.net.NoRouteToHostException) {
				return true;
			}
			cur = cur.getCause();
		}
		return false;
	}

	/// Test-only seam: lets a scripted LLM reproduce the exact failure shape Chat produces on a
	/// 404, so the consumer's reporting can be tested without a live model server.
	public static void setLastCallErrorForTest(String err) {
		setLastCallError(err);
	}

	/**
	 * Abort an outbound LLM exchange we have stopped waiting for.
	 *
	 * <p>Giving up on our own wait only abandons OUR side: without this, the request keeps
	 * generating on the model server, and the caller's retry queues a second one behind the first.
	 * Two clients doing that turn a slow server into a permanently saturated one (measured
	 * 2026-09-14).
	 *
	 * <p>There are two distinct shapes to abort and they need two different primitives, so this
	 * does BOTH phases in the same order as {@link LLMConnectionManager#stopAllStreams()}:
	 * <ol>
	 *   <li><b>Headers already arrived, generation still streaming.</b> {@code BodyHandlers.ofLines()}
	 *       completes the future as soon as the response headers are read, so the future is already
	 *       done and {@code cancel()} is a no-op. The primitive that works here is closing the
	 *       response body — that closes the socket. Handled by
	 *       {@link LLMConnectionManager#closeHttpResponse(String)}.</li>
	 *   <li><b>Request queued upstream, headers never arrived.</b> Nothing is registered to close;
	 *       the primitive that works is cancelling the RAW {@code sendAsync} future (a future
	 *       derived from it is "not necessarily cancelable" per the JDK's own implNote, which is why
	 *       {@code ClientUtil.postToRecordAndStream} now returns the raw one).</li>
	 * </ol>
	 *
	 * <p>Both phases are idempotent — {@code closeHttpResponse} removes the entry before closing, and
	 * {@code cancel()} on an already-completed/cancelled future returns false and does nothing — so
	 * calling this twice for the same exchange is safe.
	 *
	 * <p>Best-effort by design: an abort that fails must never replace the error the caller is
	 * already handling, so every step is individually wrapped and nothing is rethrown.
	 *
	 * @param streamId  the LLMConnectionManager stream id for THIS exchange (may be null)
	 * @param rawFuture the RAW cancelable sendAsync future for THIS exchange (may be null)
	 * @param why       diagnostic reason, logged
	 */
	private static void abortOutbound(String streamId, CompletableFuture<HttpResponse<Stream<String>>> rawFuture, String why) {
		boolean closed = false;
		try {
			closed = LLMConnectionManager.closeHttpResponse(streamId);
		}
		catch (Exception e) {
			logger.warn("Failed to close the outbound LLM response body (" + why + "): " + e.getMessage());
		}
		boolean cancelled = false;
		try {
			if (rawFuture != null && !rawFuture.isDone()) {
				cancelled = rawFuture.cancel(true);
			}
		}
		catch (Exception e) {
			logger.warn("Failed to cancel the outbound LLM request (" + why + "): " + e.getMessage());
		}
		logger.warn("Aborted the outbound LLM exchange (" + why + "): closedResponseBody=" + closed
			+ " cancelledFuture=" + cancelled + " streamId=" + streamId);
	}

	private static void setLastCallError(String err) {
		if (err != null) {
			LAST_CALL_ERROR.set(err);
		}
	}
	/// Thread-local override so background analyze/extract threads don't mutate the shared requestTimeout field.
	private ThreadLocal<Integer> analyzeTimeoutOverride = new ThreadLocal<>();
	/// Guard against duplicate async keyframe generation when messages arrive faster than analysis completes.
	private volatile boolean asyncKeyframeInProgress = false;
	/// Global per-chat keyframe lock: prevents multiple concurrent keyframes for the same chat
	/// across request boundaries (each request creates a new Chat instance, so instance-level
	/// guards don't protect against simultaneous requests). Key is chatConfig objectId,
	/// value is acquisition timestamp (ms) for leak detection.
	private static final ConcurrentHashMap<String, Long> activeKeyframes = new ConcurrentHashMap<>();
	/// Maximum time (ms) a keyframe lock can be held before it's considered leaked and forcibly removed.
	private static final long KEYFRAME_LOCK_TIMEOUT_MS = 5 * 60 * 1000; // 5 minutes
	/// Stream tracking delegated to LLMConnectionManager for unified shutdown.

	/// Deferred keyframe: snapshot saved by pruneCount, launched after main response completes.
	private volatile List<OpenAIMessage> pendingKeyframeSnapshot = null;
	/// The message index at which the previous keyframe was created (0 if first keyframe).
	/// Used to scope the keyframe content window to only new messages since the last keyframe.
	private volatile int pendingKeyframeStartIdx = 0;
	private int responseCount = 0;

	/// Deferred interaction: snapshot saved by checkInteractionTrigger, launched after main response completes.
	private volatile List<OpenAIMessage> pendingInteractionSnapshot = null;
	/// Guard against duplicate async interaction extraction.
	private volatile boolean asyncInteractionInProgress = false;
	/// Global per-chat interaction lock: prevents concurrent extractions for the same chat config.
	private static final ConcurrentHashMap<String, Long> activeInteractions = new ConcurrentHashMap<>();
	/// Maximum time (ms) an interaction lock can be held before forced removal.
	private static final long INTERACTION_LOCK_TIMEOUT_MS = 5 * 60 * 1000; // 5 minutes

	/// MemoryKeyframeDecouplingPlan: independent memory extraction cadence.
	/// Mirrors the keyframe deferral pattern but runs on its own per-message
	/// cadence (memoryExtractionEvery, default 5) — NOT tied to keyframeEvery.
	/// (memoryExtractionEvery now lives in memoryParams.)
	private volatile List<OpenAIMessage> pendingMemorySnapshot = null;
	private volatile int pendingMemoryStartIdx = 0;
	private volatile boolean asyncMemoryInProgress = false;
	private static final ConcurrentHashMap<String, Long> activeMemoryExtractions = new ConcurrentHashMap<>();
	private static final long MEMORY_LOCK_TIMEOUT_MS = 5 * 60 * 1000; // 5 minutes

	/// Phase 5.2 (ConversationQualityPlan): unified per-chatConfig async-LLM slot.
	/// All five async LLM call types (keyframe, interaction, compliance, autotune,
	/// titleIcon) acquire this slot before starting. Only one async LLM call per
	/// chatConfig may be in flight at a time when chatConfig.asyncLLMSerializeAllPerChat
	/// is true (default). Prevents stacked LLM calls on single-slot Ollama.
	private static final long ASYNC_LLM_SLOT_TIMEOUT_MS = 5 * 60 * 1000; // 5 minutes
	private static final AsyncLLMSlotRegistry asyncLLMSlots = new AsyncLLMSlotRegistry(ASYNC_LLM_SLOT_TIMEOUT_MS);

	/// Per-stream mid-stream idle watchdog. Caller touches it on each chunk;
	/// if `streamIdleTimeoutSeconds` of silence elapses, the watchdog forces
	/// the HTTP response body closed which unblocks the iterator. Whatever
	/// content was already buffered into `aresp` is preserved as a normal
	/// (partial) response.
	private static final StreamIdleWatchdog streamIdleWatchdog = new StreamIdleWatchdog();

	/// Phase 6 (ConversationQualityPlan): periodic quality evaluator state,
	/// keyed by chatConfig objectId so the rolling history + cadence counter
	/// survive across Chat instances (each duel turn creates a new Chat).
	private static final java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicInteger>
		qualityEvalCounters = new java.util.concurrent.ConcurrentHashMap<>();
	private static final java.util.concurrent.ConcurrentHashMap<String, org.cote.accountmanager.olio.llm.policy.ConversationQualityEvaluator>
		qualityEvaluators = new java.util.concurrent.ConcurrentHashMap<>();
	/// Configured interaction extraction cadence (from chatConfig).
	private int interactionEvery = 0;

	/// Mid-stream policy evaluation tracking
	private static final int MID_STREAM_CHECK_INTERVAL = 200;
	private int lastMidStreamCheckLength = 0;
	private PolicyEvaluationResult midStreamViolation = null;

	/// Tracks whether we have an open `<think>` tag in the accumulated
	/// content that still needs a closing `</think>` when content arrives.
	/// Per-Chat-instance (per-request) state — reset by chatInternal.
	private boolean thinkBlockOpen = false;

	private String llmSystemPrompt = """
			You play the role of an assistant named Siren.
			Begin conversationally.
			""";

	/// Stop all active LLM streams globally — delegates to LLMConnectionManager.
	public static void stopAllActive() {
		LLMConnectionManager.stopAllStreams();
	}

	/// Full shutdown — stop all streams and clear static caches.
	/// Called from RestServiceEventListener on server shutdown.
	public static void shutdown() {
		LLMConnectionManager.stopAllStreams();
		activeKeyframes.clear();
		activeInteractions.clear();
		activeMemoryExtractions.clear();
	}

	/// Get count of all active LLM streams — delegates to LLMConnectionManager.
	public static int getActiveStreamCount() {
		return LLMConnectionManager.getActiveStreamCount();
	}

	public Chat() {

	}
	
	public Chat(BaseRecord user, BaseRecord chatConfig, BaseRecord promptConfig) {
		this(user, chatConfig, promptConfig, null);
	}

	public Chat(BaseRecord user, BaseRecord chatConfig, BaseRecord promptConfig, BaseRecord promptTemplate) {
		this.user = user;
		this.chatConfig = chatConfig;
		this.promptConfig = promptConfig;
		this.promptTemplate = promptTemplate;
		configureChat();
		if (logger.isInfoEnabled()) {
			String amodel = chatConfig != null ? chatConfig.get("analyzeModel") : null;
			boolean hasPromptCfg = promptConfig != null;
			boolean hasPromptTpl = promptTemplate != null;
			/// Backward compat: also check chatConfig.promptTemplate (deprecated)
			if (!hasPromptTpl && chatConfig != null && chatConfig.get("promptTemplate") != null) {
				hasPromptTpl = true;
			}
			logger.info("Chat config: model=" + model + " analyzeModel=" + amodel
				+ " promptConfig=" + hasPromptCfg + " promptTemplate=" + hasPromptTpl
				+ " analyzeTimeout=" + analyzeTimeout + " keyFrameEvery=" + keyFrameEvery
				+ " streamMode=" + streamMode + " serverUrl=" + serverUrl + " serviceType=" + serviceType);
		}
	}



	public void setPersistSession(boolean persistSession) {
		this.persistSession = persistSession;
	}

	public BaseRecord getPromptConfig() {
		return promptConfig;
	}

	public BaseRecord getChatConfig() {
		return chatConfig;
	}

	public BaseRecord getUser() {
		return user;
	}

	public IChatListener getListener() {
		return listener;
	}



	public void setListener(IChatListener listener) {
		this.listener = listener;
	}



	public void setEnableKeyFrame(boolean enableKeyFrame) {
		this.enableKeyFrame = enableKeyFrame;
	}



	public boolean isDeferRemote() {
		return deferRemote;
	}

	public void setDeferRemote(boolean deferRemote) {
		this.deferRemote = deferRemote;
	}

	public String getChatRequestObjectId() {
		return chatRequestObjectId;
	}

	public java.time.ZoneId getClientZone() {
		return clientZone != null ? clientZone : java.time.ZoneId.systemDefault();
	}

	public void setClientZone(java.time.ZoneId clientZone) {
		this.clientZone = clientZone;
	}

	public void setChatRequestObjectId(String chatRequestObjectId) {
		this.chatRequestObjectId = chatRequestObjectId;
	}

	public int getRequestTimeout() {
		return requestTimeout;
	}

	public void setRequestTimeout(int requestTimeout) {
		this.requestTimeout = requestTimeout;
	}

	private void configureChat() {
		if (chatConfig != null) {
			/// Connection info (serverUrl, apiKey, requestTimeout) moved into the system.connection sub-record.
			/// Clean break: no inline fallback — log clearly if the connection is missing/unpopulated.
			/// connection is foreign with followReference=false, so the chatConfig query only carries
			/// the FK id (chatConfig is huge — recursing into connection would overflow the query).
			/// Load the connection by reference for just the fields we need (id/groupId are required
			/// for authZ; apiKey is requested so EncryptFieldProvider looks up vault metadata and decrypts).
			BaseRecord conn = chatConfig.get("connection");
			long connId = (conn != null ? conn.get(FieldNames.FIELD_ID) : 0L);
			/// Kept in scope past the load block so it (with its projected "dialect") can feed the
			/// single P3-1 protocol-resolution convergence point below.
			BaseRecord fullConn = null;
			if (user == null && conn != null && conn.hasField("serverUrl") && conn.get("serverUrl") != null) {
				/// The system task worker (OlioTaskAgent): no principal to read the connection as, and on a remote
				/// worker the id belongs to another database. Use the snapshot the origin resolved as its user
				/// (Chat.remoteTaskConfig). Only a principal-less Chat takes this branch.
				fullConn = conn;
				setServerUrl(conn.get("serverUrl"));
				Integer connTimeout = conn.get("requestTimeout");
				if (connTimeout != null) {
					requestTimeout = connTimeout;
				}
				setAuthorizationToken(conn.get("apiKey"));
			}
			else if (connId > 0L) {
				Query cq = QueryUtil.createQuery(ModelNames.MODEL_CONNECTION, FieldNames.FIELD_ID, connId);
				/// "dialect" is projected here (P3-1) so fullConn carries the authoritative transport
				/// protocol; without this it would be FK-only and the resolver would silently read null.
				/// "upstream" is projected for exactly the same reason (KI-72) and carries exactly the
				/// same contract: ChatUtil.resolveUpstream MUST be handed a record on which the field is
				/// PROVABLY populated. Drop it from this projection and the resolver reads null, silently
				/// collapses to the dialect inference, and an Ollama behind an OPENAI_COMPAT proxy loses
				/// every extension parameter again - cosmetically fine, functionally the original defect.
				cq.setRequest(new String[] { FieldNames.FIELD_ID, FieldNames.FIELD_GROUP_ID, "serverUrl", "requestTimeout", "apiKey", "dialect", FieldNames.FIELD_UPSTREAM });
				fullConn = IOSystem.getActiveContext().getAccessPoint().find(user, cq);
				if (fullConn != null) {
					setServerUrl(fullConn.get("serverUrl"));
					int connTimeout = fullConn.get("requestTimeout");
					requestTimeout = connTimeout;
					setAuthorizationToken(fullConn.get("apiKey"));
				}
				else {
					logger.warn("chatConfig '" + chatConfig.get(FieldNames.FIELD_NAME) + "' connection (id=" + connId + ") could not be loaded; serverUrl/apiKey/requestTimeout are unset.");
				}
			}
			else {
				logger.warn("chatConfig '" + chatConfig.get(FieldNames.FIELD_NAME) + "' has no connection reference; serverUrl/apiKey/requestTimeout are unset. Link a system.connection record.");
			}
			setApiVersion(chatConfig.get("apiVersion"));
			setModel(chatConfig.get("model"));
			/// P3-1 (LiteLLM/Langfuse convergence) — the SINGLE authoritative resolution of the LLM
			/// transport protocol. system.connection.dialect wins when non-UNKNOWN (mapped by name onto
			/// LLMServiceEnumType); the deprecated chatConfig.serviceType is only the derived fallback
			/// when dialect is UNKNOWN or the connection is absent (also preserving LOCAL, which has no
			/// dialect peer). Everything downstream reads this resolved instance field (getServiceType()):
			/// getServiceUrl, isOpenAiCompatible, buildTracingHeaders, the wire-body leakage gate, the
			/// OLLAMA token floor, and the ChatUtil.getMaxTokenField two-arg / applyChatOptions four-arg /
			/// supportsSamplingParams three-arg overloads (the latter two take BOTH axes) — so there is
			/// exactly one resolution, done here, and never a second authority.
			setServiceType(ChatUtil.resolveServiceType(fullConn, chatConfig));
			/// KI-72 — the SECOND, INDEPENDENT axis: the upstream MODEL-SERVER FAMILY. The dialect
			/// above answers "what protocol do we speak"; this answers "what actually runs the model".
			/// They are not the same question and conflating them was the defect: a LiteLLM proxy in
			/// front of the LAN Ollama makes the dialect OPENAI_COMPAT while the upstream is still
			/// Ollama. Resolved once, here, from system.connection.upstream (falling back to a
			/// dialect-derived inference that NEVER infers OLLAMA from OPENAI_COMPAT), and read
			/// downstream via getUpstream().
			setUpstream(ChatUtil.resolveUpstream(fullConn));
			/// Discoverability (C1-h): the one combination where a silently-degraded setup is likely -
			/// an OpenAI-compatible proxy with no upstream asserted. Per Chat construction, not per
			/// request.
			if (fullConn != null
					&& serviceType == LLMServiceEnumType.OPENAI_COMPAT
					&& upstream == ConnectionUpstreamEnumType.UNKNOWN) {
				logger.warn("chatConfig '" + chatConfig.get(FieldNames.FIELD_NAME) + "' uses an OPENAI_COMPAT connection with"
					+ " system.connection.upstream unset (UNKNOWN): the Ollama extension parameters (num_ctx, top_k,"
					+ " repeat_penalty, min_p, repeat_last_n, num_gpu) and `think` are SUPPRESSED, and the"
					+ " memory-extraction token floor is halved. If this endpoint proxies Ollama, set"
					+ " system.connection.upstream = OLLAMA on it; if it fronts Azure/OpenAI, this is correct and"
					+ " setting upstream = OPENAI silences this warning.");
			}
			remind = chatConfig.get("remindEvery");
			keyFrameEvery = chatConfig.get("keyframeEvery");
			messageTrim = chatConfig.get("messageTrim");
			streamMode = chatConfig.get("stream");
			/// Phase 14: Configure analyzeTimeout — separate from requestTimeout for background LLM calls.
			/// A non-positive value keeps the field default (120s).
			int cfgAnalyzeTimeout = chatConfig.get("analyzeTimeout");
			if (cfgAnalyzeTimeout > 0) {
				analyzeTimeout = cfgAnalyzeTimeout;
			}

			/// Read interaction extraction cadence (independent of keyframes).
			boolean extractInteractions = chatConfig.get("extractInteractions");
			if (extractInteractions) {
				interactionEvery = chatConfig.get("interactionEvery");
			}

		}
	}

	public String getModel() {
		return model;
	}

	public void setModel(String model) {
		this.model = model;
	}

	public String getServerUrl() {
		return serverUrl;
	}

	public void setServerUrl(String serverUrl) {
		this.serverUrl = serverUrl;
	}

	public void setApiVersion(String apiVersion) {
		this.apiVersion = apiVersion;
	}

	public String getAuthorizationToken() {
		return authorizationToken;
	}

	public void setAuthorizationToken(String authorizationToken) {
		this.authorizationToken = authorizationToken;
	}

	public LLMServiceEnumType getServiceType() {
		return serviceType;
	}

	public void setServiceType(LLMServiceEnumType serviceType) {
		this.serviceType = serviceType;
	}

	/// KI-72 — INFERENCE-AWARE getter, and the inference is load-bearing, not a convenience.
	/// configureChat() is the only thing that ever sets a real upstream, and a large amount of
	/// existing code (and every existing test) builds a Chat with `new Chat(); setServiceType(OLLAMA)`
	/// and never calls configureChat. Returning the bare field for those instances would report
	/// UNKNOWN and silently strip the Ollama extension parameters from paths that have always had
	/// them - a regression dressed as a rename. So: an explicitly asserted upstream wins; otherwise
	/// derive it from the resolved service type, which reproduces the pre-KI-72 behaviour exactly.
	///
	/// THE FLOOR ITSELF LIVES IN ChatUtil.applyUpstreamFloor, NOT HERE, and must stay there. When it
	/// was inlined in this method, the second call site that needed it (the resumed-session branch
	/// of ChatUtil.getOpenAIRequest) re-derived the upstream without it and the two paths diverged —
	/// 113 native-Ollama connections on am7db emitted the extensions on a new session and not on a
	/// resumed one. Both sites now share one definition.
	public ConnectionUpstreamEnumType getUpstream() {
		return ChatUtil.applyUpstreamFloor(upstream, serviceType);
	}

	public void setUpstream(ConnectionUpstreamEnumType upstream) {
		this.upstream = upstream;
	}

	public void setPruneSkip(int pruneSkip) {
		this.pruneSkip = pruneSkip;
	}

	private void setMode(boolean chat) {
		chatMode = chat;
		includeMessageHistory = chatMode;
	}

	public void setChatMode(boolean chatMode) {
		this.chatMode = chatMode;
	}

	public void setIncludeMessageHistory(boolean includeMessageHistory) {
		this.includeMessageHistory = includeMessageHistory;
	}

	public String getLlmSystemPrompt() {
		return llmSystemPrompt;
	}

	public void setLlmSystemPrompt(String llmSystemPrompt) {
		this.llmSystemPrompt = llmSystemPrompt;
	}

	public void chatConsole() {
		chatConsole(newRequest(chatConfig.get("model")));
	}

	/// Remote task deferral (task.defer.remote): ONE generation is handed to the system task worker and its response
	/// returned; nothing else. The worker is `OlioTaskAgent.evaluateTaskResponse`, which builds `new Chat(null, config,
	/// null)` with no principal and calls `chat(req)` — on this JVM (local poll) or on another deployment that polls
	/// this one (/rest/task/activate), whose database does not hold this one's records. So the task carries everything
	/// that one call needs and nothing it would have to look up: the wire request as composed by the turn (stream off:
	/// the worker has no client to stream to) and remoteTaskConfig(). The workflow, recall, history, session, memory
	/// and the trace stay here, run as the user by the engine (ChatWorkflowDesign §10.1 #21).
	public OpenAIResponse checkRemote(OpenAIRequest req) {
		if (!deferRemote || req == null) {
			return null;
		}
		OpenAIResponse oresp = null;
		Boolean wasStream = req.get("stream");
		req.setStream(false);
		try {
			BaseRecord task = OlioTaskAgent.createTaskRequest(req, remoteTaskConfig());
			BaseRecord rtask = OlioTaskAgent.executeTask(task);
			if (rtask != null) {
				BaseRecord resp = rtask.get("taskModel");
				if (resp != null) {
					oresp = new OpenAIResponse(resp);
				} else {
					logger.error("Task response was null (" + rtask.get("responseType") + ")");
				}
			}
		}
		finally {
			req.setValue("stream", wasStream != null ? wasStream : false);
		}
		return oresp;
	}

	/// The chatConfig a remote task carries: identity + organizationId (the local worker's tier-2 switch check pins the
	/// connection to them, SystemTaskQueue.refusedService), the model and options, the resolved service type, and a
	/// connection SNAPSHOT of what configureChat already resolved as the user (serverUrl, requestTimeout, the decrypted
	/// apiKey, dialect, upstream) plus its id / objectId for that tier-2 check. Before 2026-12-31 the copy had no
	/// organizationId (so a local worker refused every chat task) and an FK-only connection (so a remote worker,
	/// with no principal and another database, had no server URL).
	BaseRecord remoteTaskConfig() {
		BaseRecord remoteCfg = chatConfig.copyRecord(new String[] { FieldNames.FIELD_ID, FieldNames.FIELD_OBJECT_ID, FieldNames.FIELD_ORGANIZATION_ID, FieldNames.FIELD_NAME, "apiVersion", "serviceType", "model", "chatOptions" });
		try {
			remoteCfg.setValue("serviceType", serviceType);
			BaseRecord ref = chatConfig.get("connection");
			BaseRecord conn = RecordFactory.newInstance(ModelNames.MODEL_CONNECTION, new String[] { FieldNames.FIELD_ID, FieldNames.FIELD_OBJECT_ID, "serverUrl", "requestTimeout", "apiKey", "dialect", FieldNames.FIELD_UPSTREAM });
			if (ref != null) {
				conn.set(FieldNames.FIELD_ID, ref.get(FieldNames.FIELD_ID));
				if (ref.hasField(FieldNames.FIELD_OBJECT_ID)) {
					conn.set(FieldNames.FIELD_OBJECT_ID, ref.get(FieldNames.FIELD_OBJECT_ID));
				}
			}
			conn.set("serverUrl", serverUrl);
			conn.set("requestTimeout", requestTimeout);
			conn.set("apiKey", authorizationToken);
			ConnectionDialectEnumType dialect = ConnectionDialectEnumType.UNKNOWN;
			if (serviceType != null) {
				try {
					dialect = ConnectionDialectEnumType.valueOf(serviceType.name());
				}
				catch (IllegalArgumentException e) {
					/// LOCAL has no dialect peer: UNKNOWN makes the worker fall back to the carried serviceType.
				}
			}
			conn.set("dialect", dialect);
			conn.set(FieldNames.FIELD_UPSTREAM, upstream != null ? upstream : ConnectionUpstreamEnumType.UNKNOWN);
			remoteCfg.setValue("connection", conn);
		}
		catch (Exception e) {
			logger.error("Could not build the remote task connection: " + e.getMessage());
		}
		return remoteCfg;
	}
	
	/// Phase 7 (MemoryRefactor2): Overload accepting chatRequestObjectId to ensure
	/// it's available in buffer mode for title/icon persistence.
	public void continueChat(OpenAIRequest req, String message, String chatReqOid) {
		if (chatReqOid != null) this.chatRequestObjectId = chatReqOid;
		continueChat(req, message);
	}

	public void continueChat(OpenAIRequest req, String message) {
		/// Chat Workflow (2026-12-31): every conversational turn runs through the workflow engine. A direct call (Console,
		/// ChatOperation, tests) runs the shipped standard workflow definition with this Chat's own memory params; the
		/// REST / WebSocket turn (ChatTurnRunner) runs the session's resolved workflow instead. With task.defer.remote only
		/// the generation is deferred (turnGenerate -> checkRemote); the rest of the turn still runs here.
		org.cote.accountmanager.olio.llm.workflow.WorkflowEngine.runDirect(this, req, message);
	}

	// ------------------------------------------------------------------------------------------------------------
	// Workflow turn stages (ChatWorkflowDesign §4.4). Each is code continueChat used to run inline, called by the step
	// classes in org.cote.accountmanager.olio.llm.workflow in the order the workflow schedules them. Per-turn state
	// stays on this (per-turn) Chat instance; nothing here is static or thread-local.
	// ------------------------------------------------------------------------------------------------------------

	/// Memory recall computed by the memory.recall step for this turn (null when the step did not run).
	private String turnRecallCtx = null;
	private boolean turnRecallDone = false;
	/// Dry run (POST /chat/workflow/{oid}/dryrun): newMessage must not move cadence markers or snapshot work.
	private boolean suppressTriggers = false;
	/// The engine's POST phase for a streamed turn, run by the transport's listener when the stream completes.
	private volatile java.util.function.BiConsumer<OpenAIRequest, OpenAIResponse> turnCompletion = null;

	public void setSuppressTriggers(boolean suppressTriggers) { this.suppressTriggers = suppressTriggers; }
	public void setTurnCompletion(java.util.function.BiConsumer<OpenAIRequest, OpenAIResponse> completion) { this.turnCompletion = completion; }
	public java.util.function.BiConsumer<OpenAIRequest, OpenAIResponse> getTurnCompletion() { return turnCompletion; }
	/// The engine's end of a streamed turn whose stream FAILED (no POST; the turn is still counted and traced), run by
	/// the transport's listener on error. Exactly one of turnCompletion / turnAbort ends a turn.
	private volatile java.util.function.Consumer<String> turnAbort = null;
	public void setTurnAbort(java.util.function.Consumer<String> abort) { this.turnAbort = abort; }
	public java.util.function.Consumer<String> getTurnAbort() { return turnAbort; }

	/// input.command: slash commands (/save, /analyze, /narrate, ...). Returns false when the command consumed the turn
	/// (the old BREAK / CONTINUE / SAVE_AND_CONTINUE early return), true to proceed with the turn.
	public boolean turnCommand(OpenAIRequest req, String message) {
		LineAction act = checkAction(req, message);
		if (act == LineAction.BREAK || act == LineAction.CONTINUE || act == LineAction.SAVE_AND_CONTINUE) {
			if (act == LineAction.SAVE_AND_CONTINUE) {
				ChatUtil.saveSession(user, req);
				if (chatConfig != null) {
					ChatUtil.applyTags(user, chatConfig, req);
				}
				createNarrativeVector(user, req);
			}
			logger.info("Continue...");
			return false;
		}
		return true;
	}

	/// memory.recall: Layer 1-3 memory recall for the character pair, against this turn's user message, with
	/// memoryParams (the step's params). Sets the ${memory.*} token values for prompt.compose and the wire-only recall
	/// note. Must run on the same thread as prompt.compose (the token values are PromptUtil thread-locals consumed on
	/// read), which is why the step is thread-affine.
	public String turnRecall(String message) {
		pendingUserMessage = message;
		turnRecallDone = true;
		turnRecallCtx = null;
		if (chatConfig == null) {
			return "";
		}
		turnRecallCtx = retrieveRelevantMemories(ChatParticipants.of(chatConfig).systemCharacter(), ChatParticipants.of(chatConfig).userCharacter());
		return turnRecallCtx;
	}

	/// Options of the prompt.compose step (its params). Defaults reproduce the pre-workflow pipeline exactly.
	public static final class PromptOptions {
		/// Rebuild the system prompt and intros from the template every turn.
		public boolean refresh = true;
		/// Feed recalled memories into ${memory.*} tokens and memoryBudget-conditioned sections.
		public boolean memoryTokens = true;
		/// Apply ${outfit...} / ${dress...} / ${give...} wardrobe tokens in the user's message.
		public boolean wardrobeTokens = true;
		/// Enrich image tokens in the user's message with MCP context (description + tags).
		public boolean imageTokens = true;
		/// Template used instead of the session's (the step's promptTemplateRef), or null.
		public BaseRecord template = null;
		/// Extra ${name} -> value replacements applied to the composed system prompt and intros.
		public Map<String, String> extraTokens = new java.util.LinkedHashMap<>();
	}

	/// prompt.compose: wardrobe tokens, system prompt / intro refresh, image context, and appending the user message
	/// (newMessage also runs reminders, pruning and the cadence triggers).
	public void turnCompose(OpenAIRequest req, String message, PromptOptions opts) {
		PromptOptions o = (opts != null ? opts : new PromptOptions());
		if (pendingUserMessage == null) {
			pendingUserMessage = message;
		}
		/// Wardrobe tokens in the user's message (${outfit...}, ${dress...}, ${give...}) are applied on receipt,
		/// BEFORE the prompt is rebuilt, so this turn's character descriptions already show the change.
		/// aiDocs/ChatWardrobeTokensDesign.md §3.2.
		if (o.wardrobeTokens) {
			message = applyWardrobeTokens(message, true);
			/// What the assistant's tokens did to the user character lands in the user's own message
			if (message != null && message.length() > 0) {
				String floated = takeWardrobePending(req, "user");
				if (!floated.isEmpty()) {
					message = floated + message;
				}
			}
		}

		/// Rebuild the system prompt (and intros) from current state each turn.
		/// This ensures dynamic tokens (memory, scene, episode, etc.) are always fresh.
		if (o.refresh) {
			refreshSystemPrompt(req, o);
		}
		else if (!o.memoryTokens || !turnRecallDone) {
			PromptUtil.clearMemoryThreadLocals();
		}

		if (message != null && message.length() > 0) {
			/// Phase 2 (chatRefactor2): Enrich image tokens with MCP context (description + tags)
			if (o.imageTokens) {
				String imageCtx = buildImageMcpContext(user, message);
				if (imageCtx != null && !imageCtx.isEmpty()) {
					message = message + "\n" + imageCtx;
				}
			}
			newMessage(req, message);
		}
	}

	/// llm.generate: the main LLM call. Buffer: returns the response after handleResponse. Stream: starts the stream and
	/// returns null; the listener's oncomplete runs turnCompletion (the engine's POST phase).
	public OpenAIResponse turnGenerate(OpenAIRequest req) {
		if (deferRemote) {
			/// The system task worker generates the reply (buffered, whatever the transport); the engine runs POST on
			/// this thread afterwards, and a streamed turn delivers the reply when the turn ends (ChatTurnRunner).
			OpenAIResponse rep = checkRemote(req);
			if (rep != null) {
				handleResponse(req, rep, false);
			} else {
				logger.warn("The deferred (remote task) generation returned no response");
			}
			return rep;
		}
		boolean stream = req.get("stream");
		if (!stream) {
			OpenAIResponse lastRep = chat(req);
			if (lastRep != null) {
				handleResponse(req, lastRep, false);
			} else {
				logger.warn("Last rep is null");
			}
			return lastRep;
		}
		logger.info("Defer to async processing");
		chat(req);
		return null;
	}

	/// session.title (buffer turn): fallback title, then an LLM title / icon, after the first real exchange.
	public void turnTitleBuffer(OpenAIRequest req) {
		/// Phase 13g: Auto-generate title and icon after first real exchange (buffer mode)
		/// Phase 7 (MemoryRefactor2): Read autoTitle defensively, defaulting to true
		boolean autoTitle = true;
		try { autoTitle = chatConfig != null && (boolean) chatConfig.get("autoTitle"); } catch (Exception e) { /* default true */ }
		int offset = getMessageOffset(req);
		List<OpenAIMessage> allMsgs = req.getMessages();
		int userMsgCount = 0;
		for (int i = offset; i < allMsgs.size(); i++) {
			if (userRole.equals(allMsgs.get(i).getRole())) userMsgCount++;
		}
		logger.info("Auto-title check: autoTitle=" + autoTitle + " userMsgCount=" + userMsgCount);
		if (autoTitle && userMsgCount >= 1) {
			/// OI-97: Check if title already exists before generating (retry-safe)
			/// Use chatRequestObjectId (set by ChatListener) — the session objectId
			/// is different from the chatRequest objectId.
			String chatReqOid = chatRequestObjectId;
			BaseRecord chatReqRec = null;
			boolean titleExists = false;
			if (chatReqOid != null) {
				try {
					Query cq = QueryUtil.createQuery(OlioModelNames.MODEL_CHAT_REQUEST, FieldNames.FIELD_OBJECT_ID, chatReqOid);
					cq.field(FieldNames.FIELD_ORGANIZATION_ID, user.get(FieldNames.FIELD_ORGANIZATION_ID));
					cq.planMost(false);
					chatReqRec = IOSystem.getActiveContext().getAccessPoint().find(user, cq);
					if (chatReqRec != null) {
						String existingTitle = chatReqRec.get("chatTitle");
						titleExists = isUsableTitle(existingTitle);
					}
				} catch (Exception e) {
					// attribute not found — proceed with generation
				}
			} else {
				logger.warn("chatRequestObjectId not set — cannot persist title (buffer mode)");
			}
			if (!titleExists) {
				/// Step 1: Set synchronous fallback title from first user message.
				/// Guarantees a title exists even if LLM call fails/times out.
				String fallbackTitle = deriveFallbackTitle(req);
				if (fallbackTitle != null && chatReqRec != null) {
					setChatTitle(chatReqRec, fallbackTitle);
					setChatIcon(chatReqRec, "chat");
					if (listener != null && chatReqOid != null) {
						listener.onChatTitle(user, req, chatReqOid, fallbackTitle);
						listener.onChatIcon(user, req, chatReqOid, "chat");
					}
				}
				/// Step 2: Generate LLM title to override fallback.
				String[] titleAndIcon = generateChatTitleAndIcon(req);
				String title = titleAndIcon[0];
				String icon = titleAndIcon[1];
				logger.info("Title generation result: title=" + title + " icon=" + icon);
				if (chatReqRec != null) {
					if (title != null && !title.equals(fallbackTitle)) setChatTitle(chatReqRec, title);
					if (icon != null && !"chat".equals(icon)) setChatIcon(chatReqRec, icon);
				}
				/// Notify listener for real-time client update (only if different from fallback)
				if (listener != null && chatReqOid != null) {
					if (title != null && !title.equals(fallbackTitle)) listener.onChatTitle(user, req, chatReqOid, title);
					if (icon != null && !"chat".equals(icon)) listener.onChatIcon(user, req, chatReqOid, icon);
				}
			}
		}
	}

	/// Phase 9: Evaluate the LLM response against the chatConfig's policy.
	/// Uses the existing PolicyEvaluator pipeline via ResponsePolicyEvaluator.
	/// Also runs LLM-based compliance check when complianceCheck is enabled.
	/// Returns the evaluation result (or null if no policy configured).
	public PolicyEvaluationResult evaluateResponsePolicy(OpenAIRequest req, OpenAIResponse resp) {
		if (chatConfig == null || user == null) {
			logger.warn("evaluateResponsePolicy: chatConfig=" + (chatConfig != null) + " user=" + (user != null) + " — skipping");
			return null;
		}

		String responseContent = null;
		if (resp != null) {
			BaseRecord msg = resp.get("message");
			if (msg != null) {
				responseContent = msg.get("content");
			}
			if (responseContent == null) {
				List<BaseRecord> choices = resp.get("choices");
				if (choices != null && !choices.isEmpty()) {
					BaseRecord choice = choices.get(0);
					BaseRecord cmsg = choice.get("message");
					if (cmsg != null) {
						responseContent = cmsg.get("content");
					}
				}
			}
		}

		responseCount++;

		/// Heuristic policy evaluation (fast)
		PolicyEvaluationResult result = null;
		BaseRecord policyRef = chatConfig.get("policy");
		String policyTemplate = chatConfig.hasField("policyTemplate") ? chatConfig.get("policyTemplate") : null;
		boolean hasPolicyConfig = policyRef != null || (policyTemplate != null && !policyTemplate.isEmpty());
		logger.info("evaluateResponsePolicy: responseCount=" + responseCount
			+ " policyRef=" + (policyRef != null ? "loaded" : "NULL")
			+ " policyTemplate=" + (policyTemplate != null ? policyTemplate : "NULL")
			+ " responseLen=" + (responseContent != null ? responseContent.length() : 0)
			+ " listener=" + (listener != null));
		if (hasPolicyConfig) {
			if (listener != null) {
				listener.onEvalProgress(user, req, "policy", "Evaluating response policy: timeout, recursive loop, wrong character, refusal");
			}
			String reqOid = req != null ? req.get(FieldNames.FIELD_OBJECT_ID) : null;
			ResponsePolicyEvaluator rpe = new ResponsePolicyEvaluator();
			result = rpe.evaluate(user, responseContent, chatConfig, promptConfig, reqOid);
			if (listener != null) {
				listener.onEvalProgress(user, req, "policyDone", result != null && !result.isPermitted() ? result.getViolationSummary() : "passed");
			}
			if (result != null && !result.isPermitted()) {
				logger.warn("Policy violation detected: " + result.getViolationSummary());
			}
		}

		/// LLM-based compliance evaluation (async, runs every Nth response)
		boolean complianceEnabled = (boolean) chatConfig.get("complianceCheck");
		int complianceEvery = chatConfig.get("complianceCheckEvery");
		if (complianceEnabled && complianceEvery > 0 && responseCount % complianceEvery == 0 && responseContent != null) {
			/// Phase 5.3 (ConversationQualityPlan): skip compliance check when
			/// Ollama is under pressure. Safety signal loss vs chat responsiveness —
			/// chat wins. Compliance runs again on the next eligible turn.
			/// Phase 5.2: also skip when another async LLM task holds the unified slot.
			if (shouldDeferForPressure("compliance") || !tryAcquireAsyncLLMSlot("compliance")) {
				if (listener != null) {
					listener.onEvalProgress(user, req, "complianceDone", "deferred");
				}
			} else {
			if (listener != null) {
				listener.onEvalProgress(user, req, "compliance", "Running compliance check: character identity, gendered voice, profile adherence, age adherence, equal treatment, personality consistency");
			}
			final String content = responseContent;
			final PolicyEvaluationResult heuristicResult = result;
			CompletableFuture.runAsync(() -> {
				LLMConnectionManager.setCurrentCallLabel("compliance");
				try {
					ResponseComplianceEvaluator rce = new ResponseComplianceEvaluator();
					List<PolicyViolation> complianceViolations = rce.evaluate(user, content, chatConfig);
					if (!complianceViolations.isEmpty()) {
						logger.warn("Compliance violations: " + complianceViolations.size());
						/// Merge into heuristic result if available, or create new result
						if (heuristicResult != null) {
							complianceViolations.forEach(v -> heuristicResult.addViolation(v.getRuleType(), v.getDetails()));
						}
						/// Notify listener of compliance violations
						if (listener != null) {
							StringBuilder summary = new StringBuilder();
							for (PolicyViolation v : complianceViolations) {
								if (summary.length() > 0) summary.append("; ");
								summary.append(v.getRuleType()).append(": ").append(v.getDetails());
							}
							listener.onAutotuneEvent(user, req, "complianceViolation", summary.toString());
						}
					}
					if (listener != null) {
						listener.onEvalProgress(user, req, "complianceDone", complianceViolations.isEmpty() ? "passed" : complianceViolations.size() + " violation(s)");
					}
				} catch (Exception e) {
					logger.warn("Compliance evaluation failed: " + e.getMessage());
					if (listener != null) {
						listener.onEvalProgress(user, req, "complianceDone", "error");
					}
				} finally {
					/// Phase 5.2: release unified slot acquired before launch.
					releaseAsyncLLMSlot();
					LLMConnectionManager.clearCurrentCallLabel();
				}
			});
			} // close Phase 5.3 pressure-deferral else
		}

		return result;
	}

	/// Mid-stream policy evaluation — runs heuristic-only policy checks on partial response content.
	/// Called periodically from accumulateChunk() during streaming. Does NOT run LLM-based compliance.
	/// Returns the evaluation result if a violation is found, null if content passes or no policy configured.
	private PolicyEvaluationResult evaluateMidStreamPolicy(OpenAIRequest req, OpenAIResponse resp) {
		if (chatConfig == null || user == null) {
			return null;
		}
		BaseRecord policyRef = chatConfig.get("policy");
		String policyTmpl = chatConfig.hasField("policyTemplate") ? chatConfig.get("policyTemplate") : null;
		if (policyRef == null && (policyTmpl == null || policyTmpl.isEmpty())) {
			return null;
		}

		String responseContent = null;
		BaseRecord msg = resp.get("message");
		if (msg != null) {
			responseContent = msg.get("content");
		}
		if (responseContent == null || responseContent.isEmpty()) {
			return null;
		}

		String reqOid = req != null ? req.get(FieldNames.FIELD_OBJECT_ID) : null;
		ResponsePolicyEvaluator rpe = new ResponsePolicyEvaluator();
		PolicyEvaluationResult result = rpe.evaluate(user, responseContent, chatConfig, promptConfig, reqOid);
		return (result != null && !result.isPermitted()) ? result : null;
	}

	/// Accessor for mid-stream violation result — used by oncomplete to report pre-detected violations.
	public PolicyEvaluationResult getMidStreamViolation() {
		return midStreamViolation;
	}

	/// Phase 13g: Handle auto-tuning after a policy violation.
	/// Runs prompt analysis (autoTunePrompts) and/or options rebalancing (autoTuneChatOptions).
	/// Prompt analysis returns a suggestion (variant name + analysis text) to the listener; nothing is persisted.
	/// Options rebalancing updates the chatConfig chatOptions in place.
	public void handleAutotuning(OpenAIRequest req, PolicyEvaluationResult policyResult) {
		if (chatConfig == null || policyResult == null || policyResult.isPermitted()) {
			return;
		}
		List<PolicyViolation> violations = policyResult.getViolations();
		if (violations == null || violations.isEmpty()) {
			return;
		}

		boolean tunePrompts = (boolean) chatConfig.get("autoTunePrompts");
		boolean tuneOptions = (boolean) chatConfig.get("autoTuneChatOptions");

		if (tunePrompts && promptConfig != null && !shouldDeferForPressure("autotune") && tryAcquireAsyncLLMSlot("autotune")) {
			CompletableFuture.runAsync(() -> {
				LLMConnectionManager.setCurrentCallLabel("autotune");
				try {
					ChatAutotuner autotuner = new ChatAutotuner();
					AutotuneResult atResult = autotuner.autotune(user, chatConfig, promptConfig, violations);
					if (atResult.isSuccess()) {
						logger.info("Autotune prompt analysis complete: " + atResult.getAutotunedPromptName());
						if (listener != null) {
							listener.onAutotuneEvent(user, req, "promptSuggestion", atResult.getAnalysisResponse());
						}
					}
				} catch (Exception e) {
					logger.warn("Autotune prompt analysis failed: " + e.getMessage());
				} finally {
					releaseAsyncLLMSlot();
					LLMConnectionManager.clearCurrentCallLabel();
				}
			});
		}

		if (tuneOptions) {
			CompletableFuture.runAsync(() -> {
				try {
					rebalanceChatOptions(req, violations);
				} catch (Exception e) {
					logger.warn("Options rebalance failed: " + e.getMessage());
				}
			});
		}
	}

	/// Phase 13g: Rebalance chatOptions based on violation types.
	/// Applies adjustments directly to the chatConfig and persists.
	private void rebalanceChatOptions(OpenAIRequest req, List<PolicyViolation> violations) {
		BaseRecord opts = chatConfig.get("chatOptions");
		if (opts == null) {
			logger.warn("No chatOptions found on chatConfig for rebalancing");
			return;
		}

		boolean changed = false;
		StringBuilder adjustments = new StringBuilder();

		for (PolicyViolation v : violations) {
			String type = v.getRuleType();
			if (type == null) continue;

			if (type.contains("REFUSAL") || type.contains("refusal")) {
				double temp = opts.get("temperature");
				double topP = opts.get("top_p");
				if (temp > 0.3) {
					double newTemp = Math.round((temp - 0.1) * 100.0) / 100.0;
					opts.setValue("temperature", newTemp);
					adjustments.append("temperature: ").append(temp).append(" -> ").append(newTemp).append("; ");
					changed = true;
				}
				if (topP > 0.7) {
					double newTopP = Math.round((topP - 0.05) * 100.0) / 100.0;
					opts.setValue("top_p", newTopP);
					adjustments.append("top_p: ").append(topP).append(" -> ").append(newTopP).append("; ");
					changed = true;
				}
			}
			else if (type.contains("RECURSIVE") || type.contains("recursive") || type.contains("LOOP") || type.contains("loop")) {
				double freqPen = opts.get("frequency_penalty");
				double presPen = opts.get("presence_penalty");
				if (freqPen < 1.5) {
					double newFreq = Math.round((freqPen + 0.2) * 100.0) / 100.0;
					opts.setValue("frequency_penalty", newFreq);
					adjustments.append("frequency_penalty: ").append(freqPen).append(" -> ").append(newFreq).append("; ");
					changed = true;
				}
				if (presPen < 1.0) {
					double newPres = Math.round((presPen + 0.1) * 100.0) / 100.0;
					opts.setValue("presence_penalty", newPres);
					adjustments.append("presence_penalty: ").append(presPen).append(" -> ").append(newPres).append("; ");
					changed = true;
				}
			}
		}

		if (changed) {
			try {
				IOSystem.getActiveContext().getAccessPoint().update(user, chatConfig);
				logger.info("Chat options rebalanced: " + adjustments.toString());
				if (listener != null) {
					listener.onAutotuneEvent(user, req, "optionsRebalance", adjustments.toString());
				}
			} catch (Exception e) {
				logger.warn("Failed to persist rebalanced chatOptions: " + e.getMessage());
			}
		}
	}

	public void saveSession(OpenAIRequest req) {
		if(!persistSession) {
			return;
		}
		ChatUtil.saveSession(user, req);
		/// The last reply's time, for ${chat.lastReply} / ${chat.span} / ${chat.sinceLast} (2026-12-28).
		if (chatRequestObjectId != null) {
			ChatUtil.touchChatRequest(user, chatRequestObjectId);
		}
		if (chatConfig != null) {
			ChatUtil.applyTags(user, chatConfig, req);
		}
		createNarrativeVector(user, req);
	}

	/// Phase 13g: Auto-generate a concise chat title and Material Symbols icon from the first exchange.
	/// Returns a String[] with [0]=title, [1]=icon. Either may be null on failure.
	/// Phase 7 (MemoryRefactor2): Added retry with backoff and fallback title from first user message.
	public String[] generateChatTitleAndIcon(OpenAIRequest req) {
		int offset = getMessageOffset(req);
		List<OpenAIMessage> msgs = req.getMessages();
		logger.info("generateTitleAndIcon: offset=" + offset + " totalMsgs=" + msgs.size());
		if (msgs.size() < offset + 2) {
			logger.info("generateTitleAndIcon: not enough messages (need " + (offset + 2) + ", have " + msgs.size() + ")");
			return new String[] { deriveFallbackTitle(req), "chat" };
		}

		String userMsg = msgs.get(offset).getContent();
		String assistMsg = msgs.get(offset + 1).getContent();
		logger.info("generateTitleAndIcon: userMsg=" + (userMsg != null ? userMsg.substring(0, Math.min(50, userMsg.length())) : "null") + " assistMsg=" + (assistMsg != null ? "present" : "null"));
		if (userMsg == null || assistMsg == null) return new String[] { deriveFallbackTitle(req), "chat" };

		/// A thinking model's stored reply starts with its <think> reasoning, so the first 200 chars were all
		/// reasoning and the title described (or echoed) that. Title from the visible answer and the user's own
		/// words only (MCP context blocks are ephemeral data, not what the chat is about).
		userMsg = userMsg.replaceAll("(?s)<mcp:context[^>]*>.*?</mcp:context>", "").trim();
		String visibleAssist = MultiAspectMemoryParser.stripThink(assistMsg);
		if (!visibleAssist.isEmpty()) assistMsg = visibleAssist;
		if (userMsg.isEmpty()) return new String[] { deriveFallbackTitle(req), "chat" };

		if (userMsg.length() > 200) userMsg = userMsg.substring(0, 200) + "...";
		if (assistMsg.length() > 200) assistMsg = assistMsg.substring(0, 200) + "...";

		OpenAIRequest titleReq = new OpenAIRequest();
		titleReq.setStream(false);
		applyChatOptions(titleReq);
		/// Titles use the config's secondary analyzeModel (blank = the main model), set AFTER applyChatOptions,
		/// which overwrites the model with the primary one. Same chatConfig, same connection.
		titleReq.setModel(resolveAnalyzeModel(req.getModel()));
		logger.info("generateTitleAndIcon: model=" + titleReq.getModel());
		try {
			titleReq.set("temperature", 0.3);
			String tokField = ChatUtil.getOutputCapField(chatConfig, serviceType);
			if (tokField != null && tokField.length() > 0) {
				titleReq.set(tokField, 200);
			}
		} catch (Exception e) { /* ignore */ }
		/// A title needs no reasoning, and with a 200-token cap a thinking model often never closes <think>.
		/// applyChatOptions copied the chat's think setting; force it off (same as memory extraction). Reaches
		/// the wire only on an Ollama upstream — parseTitleAndIcon strips inline <think> for the others.
		try { titleReq.set("think", false); } catch (Exception e) { /* field may not exist */ }

		OpenAIMessage sysMsg = new OpenAIMessage();
		sysMsg.setRole(systemRole);
		String titleSys = PromptResourceUtil.getLines(CHAT_OPS_RESOURCE, "titleSystem");
		sysMsg.setContent(titleSys != null ? titleSys : "Given a conversation, generate a short chat title (5-8 words max) and a Google Material Symbols icon name. Return exactly two lines.");
		titleReq.addMessage(sysMsg);

		OpenAIMessage userPrompt = new OpenAIMessage();
		userPrompt.setRole(userRole);
		String titleFmt = PromptResourceUtil.getString(CHAT_OPS_RESOURCE, "titleUserFormat");
		if (titleFmt != null) {
			titleFmt = PromptResourceUtil.replaceToken(titleFmt, "userMsg", userMsg);
			titleFmt = PromptResourceUtil.replaceToken(titleFmt, "assistMsg", assistMsg);
			userPrompt.setContent(titleFmt);
		} else {
			userPrompt.setContent("User said: " + userMsg + "\nAssistant replied: " + assistMsg);
		}
		titleReq.addMessage(userPrompt);

		/// Phase 7: Retry with backoff (2 attempts)
		for (int attempt = 0; attempt < 2; attempt++) {
			String title = null;
			String icon = null;
			try {
				OpenAIResponse resp = chat(titleReq);
				logger.info("generateTitleAndIcon: attempt " + (attempt + 1) + " chat() returned " + (resp != null ? "response" : "null"));
				if (resp != null) {
					String content = null;
					BaseRecord msg = resp.get("message");
					if (msg != null) content = msg.get("content");
					if (content == null) {
						List<BaseRecord> choices = resp.get("choices");
						if (choices != null && !choices.isEmpty()) {
							BaseRecord cmsg = choices.get(0).get("message");
							if (cmsg != null) content = cmsg.get("content");
						}
					}
					logger.info("generateTitleAndIcon: LLM raw content=" + (content != null ? content.substring(0, Math.min(200, content.length())) : "null"));
					if (content != null) {
						String[] parsed = parseTitleAndIcon(content);
						title = parsed[0];
						icon = parsed[1];
						logger.info("generateTitleAndIcon: parsed title='" + title + "' icon='" + icon + "'");
					}
				}
				if (title != null) return new String[] { title, icon };
			} catch (Exception e) {
				logger.warn("Title/icon generation attempt " + (attempt + 1) + " failed: " + e.getMessage());
			}
			if (attempt == 0) {
				try { Thread.sleep(1000); } catch (InterruptedException ie) { break; }
			}
		}
		/// Phase 7: Fallback title from first user message when LLM fails
		return new String[] { deriveFallbackTitle(req), "chat" };
	}

	/// The config's secondary analyzeModel; blank falls back to the config's main model, then to `fallback`
	/// (the request's model). Package-visible for tests.
	String resolveAnalyzeModel(String fallback) {
		String m = chatConfig != null ? chatConfig.get("analyzeModel") : null;
		if (m == null || m.trim().isEmpty()) m = chatConfig != null ? chatConfig.get("model") : null;
		if (m == null || m.trim().isEmpty()) m = fallback;
		return m;
	}

	/// Parse the title LLM's reply into {title, icon}; either may be null. Reasoning is removed first: a thinking
	/// model behind an upstream that ignores `think` puts `<think>…</think>` ahead of the answer, and the old
	/// parser took its first line ("<think>") as the title. An unclosed block (cut off by the token cap) leaves
	/// nothing usable, so the title is null and the caller retries or falls back. Package-visible for tests.
	static String[] parseTitleAndIcon(String content) {
		String title = null;
		String icon = null;
		if (content == null) return new String[] { null, null };
		String c = MultiAspectMemoryParser.stripThink(content);
		/// Strip markdown code fences if present
		c = c.replaceAll("(?s)^```[a-z]*\\s*", "").replaceAll("(?s)\\s*```$", "").trim();
		java.util.List<String> nonEmpty = new java.util.ArrayList<>();
		for (String l : c.split("\\r?\\n")) {
			String trimmed = l.trim();
			if (!trimmed.isEmpty()) nonEmpty.add(trimmed);
		}
		if (!nonEmpty.isEmpty()) {
			/// Label first, then quotes: `Title: "X"` must yield X, not "X (the quote strip only sees line ends).
			title = nonEmpty.get(0).replaceAll("^(?i)Title:\\s*", "").replaceAll("^\"|\"$", "").trim();
			if (title.length() > 60) title = title.substring(0, 60);
			if (!isUsableTitle(title)) title = null;
		}
		if (nonEmpty.size() >= 2) {
			icon = nonEmpty.get(1).replaceAll("^(?i)Icon:\\s*", "").trim().toLowerCase().replaceAll("[^a-z0-9_]", "");
			if (icon.isEmpty()) icon = null;
		}
		if (icon != null && !ALLOWED_CHAT_ICONS.contains(icon)) {
			logger.info("generateTitleAndIcon: LLM returned non-whitelisted icon '" + icon + "', falling back to 'chat'");
			icon = "chat";
		}
		return new String[] { title, icon };
	}

	/// False for blank titles and for reasoning-tag leakage ("<think>Okay, let's…"), which earlier builds
	/// persisted. The auto-title "already titled" checks use this too, so such a title is regenerated on the
	/// next exchange instead of being kept forever.
	static boolean isUsableTitle(String title) {
		if (title == null || title.trim().isEmpty()) return false;
		String l = title.toLowerCase();
		return !(l.contains("<think") || l.contains("</think") || l.contains("<thought") || l.contains("<reasoning"));
	}

	/// Phase 7 (MemoryRefactor2): Derive a fallback title from the first user message.
	/// Truncates at word boundary to ~40 chars.
	public String deriveFallbackTitle(OpenAIRequest req) {
		try {
			int offset = getMessageOffset(req);
			List<OpenAIMessage> msgs = req.getMessages();
			if (msgs.size() > offset) {
				String firstMsg = msgs.get(offset).getContent();
				if (firstMsg != null && !firstMsg.isEmpty()) {
					firstMsg = firstMsg.trim();
					/// Strip MCP context blocks — they are ephemeral and not suitable for titles
					firstMsg = firstMsg.replaceAll("(?s)<mcp:context[^>]*>.*?</mcp:context>", "").trim();
					if (firstMsg.isEmpty()) return "Chat";
					if (firstMsg.length() <= 40) return firstMsg;
					int lastSpace = firstMsg.lastIndexOf(' ', 40);
					if (lastSpace > 10) return firstMsg.substring(0, lastSpace);
					return firstMsg.substring(0, 40);
				}
			}
		} catch (Exception e) {
			// ignore
		}
		return null;
	}

	/// Phase 13: Set the chatTitle on a chatRequest record and persist.
	/// Stores as a direct field on the record for efficient list queries.
	public void setChatTitle(BaseRecord chatRequest, String title) {
		try {
			chatRequest.set("chatTitle", title);
			IOSystem.getActiveContext().getRecordUtil().updateRecord(chatRequest);
			logger.info("Chat title set: " + title);
		} catch (Exception e) {
			logger.warn("Failed to set chatTitle: " + e.getMessage());
		}
	}

	/// Phase 13g: Set the chatIcon on a chatRequest record and persist.
	/// Stores as a direct field on the record for efficient list queries.
	public void setChatIcon(BaseRecord chatRequest, String icon) {
		try {
			chatRequest.set("chatIcon", icon);
			IOSystem.getActiveContext().getRecordUtil().updateRecord(chatRequest);
			logger.info("Chat icon set: " + icon);
		} catch (Exception e) {
			logger.warn("Failed to set chatIcon: " + e.getMessage());
		}
	}

	private String getNarrativeForVector(OpenAIMessage msg) {

		if (chatConfig == null) {
			return msg.getContent();
		}

		BaseRecord vchar = ChatParticipants.of(chatConfig).systemCharacter();
		if (userRole.equals(msg.getRole())) {
			vchar = ChatParticipants.of(chatConfig).userCharacter();
		}
		String ujobDesc = "";
		if (vchar != null) {
			List<String> utrades = vchar.get(OlioFieldNames.FIELD_TRADES);
			if (utrades.size() > 0) {
				ujobDesc = " " + utrades.get(0).toLowerCase();
			}
		}
		return ("* " + (vchar == null ? msg.getRole()
				: vchar.get(FieldNames.FIELD_FIRST_NAME) + " (" + vchar.get(FieldNames.FIELD_AGE) + " year-old "
						+ NarrativeUtil.getRaceDescription(vchar.get(OlioFieldNames.FIELD_RACE), NarrativeUtil.getRaceLabel(vchar)) + " "
						+ vchar.get(FieldNames.FIELD_GENDER) + ujobDesc + ")")
				+ " *: " + msg.getContent());

	}

	/// Rebuild the system prompt (and user/assistant intros) from the current chatConfig state.
	/// Replaces the preamble messages in-place so dynamic tokens (memory, scene, episode, etc.)
	/// are always freshly resolved. Call at the start of each turn before adding the user message.
	public void refreshSystemPrompt(OpenAIRequest req) {
		refreshSystemPrompt(req, null);
	}

	public void refreshSystemPrompt(OpenAIRequest req, PromptOptions opts) {
		/// ${now.*} / ${chat.*} (2026-12-28): one zone and one timeline for the system prompt and both intros.
		java.util.Date[] timeline = ChatUtil.getChatTimeline(user, chatRequestObjectId);
		PromptUtil.setChatTime(getClientZone(), timeline != null ? timeline[0] : null, timeline != null ? timeline[1] : null);
		try {
			refreshSystemPromptInner(req, opts != null ? opts : new PromptOptions());
		} finally {
			PromptUtil.clearChatTime();
		}
	}

	/// Template-section condition variables for this turn: the recall step's budget replaces chatConfig.memoryBudget
	/// (0 when recall is off or prompt.compose has memoryTokens off, so memoryBudget-conditioned sections drop).
	Map<String, Object> promptConditionVars(boolean memoryTokens) {
		Map<String, Object> vars = new java.util.HashMap<>();
		vars.put(ChatMemoryParams.P_BUDGET, (memoryTokens && memoryParams.isRecallEnabled()) ? memoryParams.getBudget() : 0);
		return vars;
	}

	private static String applyExtraTokens(String text, Map<String, String> extra) {
		if (text == null || extra == null || extra.isEmpty()) return text;
		String out = text;
		for (Map.Entry<String, String> e : extra.entrySet()) {
			if (e.getKey() == null || e.getKey().isEmpty()) continue;
			out = out.replace("${" + e.getKey() + "}", e.getValue() != null ? e.getValue() : "");
		}
		return out;
	}

	private void refreshSystemPromptInner(OpenAIRequest req, PromptOptions opts) {
		BaseRecord overrideTemplate = opts.template;
		if ((promptConfig == null && promptTemplate == null && overrideTemplate == null) || req == null) return;

		BaseRecord systemChar = null;
		BaseRecord userChar = null;
		boolean useAssist = false;
		String memoryCtx = null;

		if (chatConfig != null) {
			useAssist = chatConfig.get("assist");
			systemChar = ChatParticipants.of(chatConfig).systemCharacter();
			userChar = ChatParticipants.of(chatConfig).userCharacter();
			/// A workflow turn recalled already (memory.recall); otherwise (a direct refresh) recall here as before.
			memoryCtx = turnRecallDone ? turnRecallCtx : retrieveRelevantMemories(systemChar, userChar);
		}
		if (!opts.memoryTokens) {
			memoryCtx = null;
			PromptUtil.clearMemoryThreadLocals();
		}
		Map<String, Object> condVars = promptConditionVars(opts.memoryTokens);
		/// The recall note (if any) belongs to THIS request's next wire call only.
		recallNoteRequest = (pendingRecallNote != null && !pendingRecallNote.isEmpty()) ? req : null;

		/// prompt.compose's template (promptTemplateRef) wins; then the instance promptTemplate (from chatRequest);
		/// then chatConfig for backward compat
		BaseRecord effectivePromptTemplate = (overrideTemplate != null ? overrideTemplate : this.promptTemplate);
		if (effectivePromptTemplate == null && chatConfig != null) {
			effectivePromptTemplate = chatConfig.get("promptTemplate");
		}
		if (effectivePromptTemplate != null) {
			IOSystem.getActiveContext().getReader().populate(effectivePromptTemplate);
		}

		String sysTemp = null;
		String assistTemp = null;
		String userTemp = null;

		if (effectivePromptTemplate != null) {
			/// The chatConfig always goes to the composer. Which character text appears is decided by the template's
			/// section conditions; tokens for an absent character resolve blank (PromptBuilderContext). Passing null
			/// instead skipped every replacement stage, so rating, episode, memory and rule tokens reached the wire raw.
			injectMemoryThreadLocals(memoryCtx);
			sysTemp = PromptTemplateComposer.composeSystem(effectivePromptTemplate, promptConfig, chatConfig, condVars);
			if (useAssist) {
				injectMemoryThreadLocals(memoryCtx);
				assistTemp = PromptTemplateComposer.composeAssistant(effectivePromptTemplate, promptConfig, chatConfig, condVars);
				warnEmptyAssistantIntro(effectivePromptTemplate, assistTemp);
				injectMemoryThreadLocals(memoryCtx);
				userTemp = PromptTemplateComposer.composeUser(effectivePromptTemplate, promptConfig, chatConfig, condVars);
			}
		} else if (promptConfig != null) {
			injectMemoryThreadLocals(memoryCtx);
			sysTemp = PromptUtil.getSystemChatPromptTemplate(promptConfig, chatConfig);
			if (useAssist) {
				injectMemoryThreadLocals(memoryCtx);
				assistTemp = PromptUtil.getAssistChatPromptTemplate(promptConfig, chatConfig);
				injectMemoryThreadLocals(memoryCtx);
				userTemp = PromptUtil.getUserChatPromptTemplate(promptConfig, chatConfig);
			}
		}
		sysTemp = applyExtraTokens(sysTemp, opts.extraTokens);
		assistTemp = applyExtraTokens(assistTemp, opts.extraTokens);
		userTemp = applyExtraTokens(userTemp, opts.extraTokens);

		/// Replace preamble messages in-place.
		/// Messages may be BaseRecord (loaded from DB) or OpenAIMessage (fresh), so use BaseRecord API.
		List<BaseRecord> msgs = req.get("messages");
		if (msgs.isEmpty()) return;

		/// [0] = system prompt — always replace
		if (sysTemp != null) {
			msgs.get(0).setValue("content", sysTemp.trim());
			setLlmSystemPrompt(sysTemp);
		}

		/// [1] = user intro, [2] = assistant intro (when assist=true)
		if (useAssist && msgs.size() >= 3) {
			if (userTemp != null && !userTemp.isEmpty()) {
				msgs.get(1).setValue("content", userTemp.trim());
			}
			if (assistTemp != null && !assistTemp.isEmpty()) {
				msgs.get(2).setValue("content", assistTemp.trim());
			}
		} else if (!useAssist && msgs.size() >= 2) {
			/// [1] = user intro only (no assistant intro)
			if (userTemp != null && !userTemp.isEmpty()) {
				msgs.get(1).setValue("content", userTemp.trim());
			}
		}
	}

	/// With assist on, getMessageOffset(req) assumes the preamble ends with an assistant intro. A template whose
	/// assistant sections all sit behind conditions that are false for this session composes none, so the first real
	/// turn would be read as the intro. Templates decide character text, so this is the template author's to fix; say so.
	private void warnEmptyAssistantIntro(BaseRecord template, String assistantIntro) {
		if (assistantIntro == null || assistantIntro.isBlank()) {
			logger.warn("Prompt template '" + (template != null ? template.get(FieldNames.FIELD_NAME) : null) + "' composed an empty assistant intro"
				+ " with assist enabled; give it an unconditioned assistant section or a fallback, or the message offset will be wrong");
		}
	}

	public int getMessageOffset() {
		int idx = 1;
		if (chatConfig != null) {
			boolean useAssist = chatConfig.get("assist");
			idx = (useAssist ? 3 : 1);
		}
		return idx;
	}

	/// Overload that checks the actual session messages to detect when the
	/// user-consent template resolved to empty (e.g. rating "E" with assist=true).
	/// In that case the session has only system + assistant-template = 2 base messages.
	///
	/// Preamble layouts:
	///   assist=false:  [system] → offset=1
	///   assist=true:   [system, user-consent, assistant-template] → offset=3
	///   assist=true with empty consent: [system, assistant-template] → offset=2
	public int getMessageOffset(OpenAIRequest req) {
		if (req == null) return getMessageOffset();
		List<OpenAIMessage> msgs = req.getMessages();
		if (msgs.size() < 2) return msgs.isEmpty() ? 0 : 1;

		int idx = 1; // always skip system at [0]
		if (chatConfig != null) {
			boolean useAssist = chatConfig.get("assist");
			if (useAssist) {
				// Expected: system, [user-consent], assistant-template
				// Detect empty consent: if msg[1] is assistant, consent was skipped
				if (assistantRole.equals(msgs.get(1).getRole())) {
					idx = 2; // system + assistant-template (no consent)
				} else {
					idx = 3; // system + user-consent + assistant-template
				}
			}
			// assist=false: idx stays 1 (only system prompt)
		}
		return idx;
	}

	/// Phase 2 (chatRefactor2): Regex for ${image.OBJECTID.TAGS} tokens in user messages.
	/// Group 1 = objectId (UUID), Group 2 = comma-separated tags.
	private static final Pattern IMAGE_TOKEN_PATTERN = Pattern.compile(
		"\\$\\{image\\.([a-fA-F0-9\\-]+)\\.([^}]+)\\}"
	);

	/// Phase 2 (chatRefactor2): Scan a user message for image tokens and build MCP context
	/// blocks containing the image description and tags from ImageTagUtil.
	/// Returns empty string if no tokens found or if the tagging service is unavailable.
	public String buildImageMcpContext(BaseRecord user, String message) {
		if (message == null || !message.contains("${image.")) {
			return "";
		}
		java.util.regex.Matcher matcher = IMAGE_TOKEN_PATTERN.matcher(message);
		McpContextBuilder ctxBuilder = new McpContextBuilder();
		while (matcher.find()) {
			String objectId = matcher.group(1);
			String tags = matcher.group(2);
			try {
				Query q = QueryUtil.createQuery("data.data", FieldNames.FIELD_OBJECT_ID, objectId);
				q.planMost(false);
				q.getRequest().add(FieldNames.FIELD_BYTE_STORE);
				BaseRecord data = IOSystem.getActiveContext().getAccessPoint().find(user, q);
				if (data == null) {
					logger.warn("buildImageMcpContext: data.data not found for objectId=" + objectId);
					continue;
				}
				String contentType = data.get(FieldNames.FIELD_CONTENT_TYPE);
				if (contentType == null || !contentType.startsWith("image/")) {
					continue;
				}

				/// Create thumbnail for tagging (768x768 matches TagService pattern)
				BaseRecord thumb = ThumbnailUtil.getCreateThumbnail(data, 768, 768);
				if (thumb == null) {
					logger.warn("buildImageMcpContext: thumbnail generation failed for " + objectId);
					continue;
				}
				String tid = thumb.get(FieldNames.FIELD_OBJECT_ID);
				Query tq = QueryUtil.createQuery("data.thumbnail", FieldNames.FIELD_OBJECT_ID, tid);
				tq.planMost(false);
				tq.getRequest().add(FieldNames.FIELD_BYTE_STORE);
				thumb = IOSystem.getActiveContext().getAccessPoint().find(user, tq);
				if (thumb == null) {
					logger.warn("buildImageMcpContext: thumbnail retrieval failed for " + tid);
					continue;
				}

				String base64 = BinaryUtil.toBase64Str(ByteModelUtil.getValue(thumb));
				ImageTagUtil itu = new ImageTagUtil();
				ImageTagResponse resp = itu.tagImageBase64(base64);
				if (resp == null) {
					logger.warn("buildImageMcpContext: tagging failed for " + objectId);
					continue;
				}

				String caption = "";
				if (resp.getCaptions() != null && !resp.getCaptions().isEmpty()) {
					caption = resp.getCaptions().get(0);
				}
				List<String> tagList = resp.getTagStrings() != null ? resp.getTagStrings() : List.of();

				ctxBuilder.addResource(
					"am7://image/" + objectId,
					"urn:am7:media:image-description",
					Map.of(
						"objectId", objectId,
						"tags", tags,
						"caption", caption,
						"extractedTags", tagList
					),
					true
				);
			} catch (Exception e) {
				logger.warn("buildImageMcpContext: error processing image " + objectId + ": " + e.getMessage());
			}
		}
		return ctxBuilder.size() > 0 ? ctxBuilder.build() : "";
	}

	/// Force-run memory extraction on the current conversation without sending a new message.
	/// Use case: testing prompt changes for analysis by triggering memory creation directly.
	/// Respects lastKeyframeAt (starts from there) and keyframeEvery (chunk size).
	/// Submits 1..N extraction calls to avoid overwhelming the LLM with the full conversation.
	public List<BaseRecord> forceExtractMemories(OpenAIRequest req) {
		lastForceExtractReason = null;
		memoryExtractionFailure.remove();
		try {
			List<BaseRecord> out = forceExtractMemoriesInternal(req);
			String[] failure = memoryExtractionFailure.get();
			if (out.isEmpty() && lastForceExtractReason == null && failure != null) {
				lastForceExtractReason = failure;
			}
			if (lastForceExtractReason != null) {
				reportMemoryOutcome(req, MemoryDiagnostics.OUTCOME_SKIPPED, lastForceExtractReason[0], "Manual extraction: " + lastForceExtractReason[1]);
			}
			else {
				reportMemoryOutcome(req, MemoryDiagnostics.OUTCOME_EXTRACTED, out.isEmpty() ? "NONE" : "OK",
					out.isEmpty() ? "Manual extraction ran but the LLM found nothing new worth remembering" : "Manual extraction: " + out.size() + " memories extracted");
			}
			return out;
		} finally {
			memoryExtractionFailure.remove();
		}
	}

	private List<BaseRecord> forceExtractMemoriesInternal(OpenAIRequest req) {
		if (chatConfig == null || req == null || req.getMessages() == null || req.getMessages().isEmpty()) {
			logger.warn("forceExtractMemories: missing chatConfig or empty session");
			lastForceExtractReason = new String[] {MemoryDiagnostics.REASON_NO_SESSION, "This chat has no conversation yet"};
			return java.util.Collections.emptyList();
		}

		BaseRecord systemChar = ChatParticipants.of(chatConfig).systemCharacter();
		BaseRecord userChar = ChatParticipants.of(chatConfig).userCharacter();
		if (systemChar == null || userChar == null) {
			logger.warn("forceExtractMemories: systemCharacter or userCharacter is null");
			lastForceExtractReason = new String[] {MemoryDiagnostics.NO_CHARACTER_PAIR,
				"No character pair — memories are stored per system/user character pair. Set both characters (or use Customize) first."};
			return java.util.Collections.emptyList();
		}

		String cfgObjId = chatConfig.get(FieldNames.FIELD_OBJECT_ID);

		/// Total conversation memory cap — prevent unbounded memory growth.
		/// Hard cap of 100 memories per conversation to avoid resource exhaustion.
		int maxConversationMemories = 100;
		int configMax = memoryParams.getInt(ChatMemoryParams.P_MAX_CONVERSATION);
		if (configMax > 0) maxConversationMemories = configMax;
		if (cfgObjId != null) {
			List<BaseRecord> existingMemories = MemoryUtil.getConversationMemories(user, cfgObjId);
			if (existingMemories.size() >= maxConversationMemories) {
				logger.info("forceExtractMemories: conversation memory cap reached (" + existingMemories.size() + "/" + maxConversationMemories + ") — skipping extraction");
				lastForceExtractReason = new String[] {MemoryDiagnostics.REASON_CAP_REACHED,
					"This conversation already has " + existingMemories.size() + " memories (cap " + maxConversationMemories + ")"};
				return java.util.Collections.emptyList();
			}
		}

		int lastKeyframeAt = 0;
		try { lastKeyframeAt = chatConfig.get("lastKeyframeAt"); } catch (Exception e) { /* default 0 */ }
		/// Use keyFrameEvery (the chatConfig keyframeEvery value; no minimum is enforced) as the chunk size.
		int chunkSize = keyFrameEvery;

		int totalMessages = req.getMessages().size();
		boolean useAssist = false;
		try { useAssist = chatConfig.get("assist"); } catch (Exception e) { /* default false */ }
		int startIdx = lastKeyframeAt > 0 ? lastKeyframeAt : (useAssist ? pruneSkip : 0) + 1;

		if (startIdx >= totalMessages) {
			logger.info("forceExtractMemories: no new messages since lastKeyframeAt=" + lastKeyframeAt);
			lastForceExtractReason = new String[] {MemoryDiagnostics.REASON_NO_NEW_MESSAGES,
				"No messages since the last keyframe (message " + lastKeyframeAt + ")"};
			return java.util.Collections.emptyList();
		}

		logger.info("forceExtractMemories: " + totalMessages + " messages, startIdx=" + startIdx
			+ ", chunkSize=" + chunkSize
			+ " for " + systemChar.get("firstName") + " / " + userChar.get("firstName"));

		int remaining = totalMessages - startIdx;

		/// If chunkSize is 0 or covers the remaining messages, extract in one shot
		if (chunkSize <= 0 || remaining <= chunkSize) {
			logger.info("forceExtractMemories: chunk 1 of 1 containing " + remaining + " messages");
			return extractMemoriesFromSegment(req, cfgObjId, systemChar, userChar, startIdx);
		}

		/// Chunk the conversation and extract from each chunk
		int totalChunks = (int) Math.ceil((double) remaining / chunkSize);
		List<BaseRecord> allMemories = new ArrayList<>();
		int chunkStart = startIdx;
		int chunkNum = 0;
		while (chunkStart < totalMessages) {
			int chunkEnd = Math.min(chunkStart + chunkSize, totalMessages);
			chunkNum++;
			int msgCount = chunkEnd - chunkStart;
			logger.info("forceExtractMemories: chunk " + chunkNum + " of " + totalChunks + " containing " + msgCount + " messages [" + chunkStart + ".." + chunkEnd + ")");
			List<BaseRecord> chunkMemories = extractMemoriesFromRange(req, cfgObjId, systemChar, userChar, chunkStart, chunkEnd);
			allMemories.addAll(chunkMemories);
			chunkStart = chunkEnd;
		}

		logger.info("forceExtractMemories: extracted " + allMemories.size() + " memories from " + chunkNum + " chunks");
		return allMemories;
	}

	private List<BaseRecord> createNarrativeVector(BaseRecord user, OpenAIRequest req) {
		List<BaseRecord> vect = new ArrayList<>();
		int rmc = req.getMessages().size();

		if (VectorUtil.isEmbeddingEnabled() && rmc > 2) {
			int idx = getMessageOffset(req);
			List<String> buff = new ArrayList<>();
			for (int i = idx; i < rmc; i++) {
				buff.add(getNarrativeForVector(req.getMessages().get(i)));
			}
			String cnt = buff.stream().collect(Collectors.joining(System.lineSeparator()));
			try {

				int del = IOSystem.getActiveContext().getVectorUtil().deleteVectorStore(req,
						OlioModelNames.MODEL_VECTOR_CHAT_HISTORY);
				if (del > 0) {
					logger.info("Cleaned up previous store with " + del + " chunks");
				}
				ParameterList plist = ParameterList.newParameterList(FieldNames.FIELD_VECTOR_REFERENCE, req);
				plist.parameter(FieldNames.FIELD_CHUNK, ChunkEnumType.WORD);
				plist.parameter(FieldNames.FIELD_CHUNK_COUNT, 1000);
				plist.parameter("chatConfig", chatConfig);
				plist.parameter("content", cnt);
				plist.parameter("promptConfig", promptConfig);
				plist.parameter("systemCharacter", ChatParticipants.of(chatConfig).systemCharacter());
				plist.parameter("userCharacter", ChatParticipants.of(chatConfig).userCharacter());
				BaseRecord vlist = IOSystem.getActiveContext().getFactory()
						.newInstance(OlioModelNames.MODEL_VECTOR_CHAT_HISTORY_LIST, user, null, plist);
				vect = vlist.get(FieldNames.FIELD_VECTORS);

				if (vect.size() > 0) {
					IOSystem.getActiveContext().getWriter().write(vect.toArray(new BaseRecord[0]));
				}
			} catch (WriterException | FactoryException e) {
				logger.error(e);
			}
		}
		return vect;
	}

	public OpenAIRequest getAnalyzePrompt(OpenAIRequest req, String command, int offset, int count, boolean full) {
		List<String> lines = ChatUtil.getFormattedChatHistory(req, chatConfig, pruneSkip, full);
		if (count == 0) {
			count = lines.size();
		}
		int max = Math.min(offset + count, lines.size());
		if (lines.size() == 0 || offset >= lines.size()) {
			return null;
		}

		String assistantAnalyze = PromptUtil.getAssistantAnalyzeTemplate(promptConfig, chatConfig);
		String systemAnalyze = PromptUtil.getSystemAnalyzeTemplate(promptConfig, chatConfig);
		String userAnalyze = PromptUtil.getUserAnalyzeTemplate(promptConfig, chatConfig);
		if (command == null || command.length() == 0) {
			if (userAnalyze != null && userAnalyze.length() > 0) {
				command = userAnalyze;
			} else {
				String defaultCmd = PromptResourceUtil.getString(CHAT_OPS_RESOURCE, "analyzeUserDefault");
				command = defaultCmd != null ? defaultCmd : "Summarize the following chat history.";
			}
		}

		OpenAIRequest areq = new OpenAIRequest();
		applyAnalyzeOptions(req, areq);

		OpenAIMessage sysMsg = new OpenAIMessage();
		sysMsg.setRole(systemRole);
		String sys = PromptResourceUtil.getString(CHAT_OPS_RESOURCE, "analyzeSystem");
		if (sys == null) {
			sys = "You are an objective and introspective analyst. You create succinct, accurate and objective plot and text summaries.";
		}
		if (systemAnalyze != null && systemAnalyze.length() > 0) {
			sys = systemAnalyze;
		}

		sysMsg.setContent(sys);
		areq.addMessage(sysMsg);

		if (assistantAnalyze != null && assistantAnalyze.length() > 0) {
			OpenAIMessage aaMsg = new OpenAIMessage();
			aaMsg.setRole(assistantRole);
			aaMsg.setContent(assistantAnalyze);
			areq.addMessage(aaMsg);
		}

		StringBuilder msg = new StringBuilder();

		String instrHeader = PromptResourceUtil.getString(CHAT_OPS_RESOURCE, "analyzeInstructionHeader");
		String instrBody = PromptResourceUtil.getString(CHAT_OPS_RESOURCE, "analyzeInstructionBody");
		String instrFooter = PromptResourceUtil.getString(CHAT_OPS_RESOURCE, "analyzeInstructionFooter");
		msg.append(instrHeader != null ? instrHeader : "--- ANALYSIS INSTRUCTIONS ---").append(System.lineSeparator());
		msg.append(instrBody != null ? instrBody : "Use the following content to create a response for the request: ").append(command);

		msg.append(lines.subList(offset, max).stream().collect(Collectors.joining(System.lineSeparator()))
				+ System.lineSeparator());
		msg.append(instrFooter != null ? instrFooter : "--- END CONTENT FOR ANALYSIS ---").append(System.lineSeparator());
		msg.append(command);
		String cont = msg.toString();
		boolean useJB = chatConfig.get("useJailBreak");
		if (useJB || forceJailbreak) {
			String jbt = PromptUtil.getJailBreakTemplate(promptConfig);
			if (jbt != null && jbt.length() > 0) {
				cont = embeddedMessage.matcher(jbt).replaceAll(msg.toString());
			}
		}

		OpenAIMessage anMsg = new OpenAIMessage();
		anMsg.setRole(userRole);
		anMsg.setContent(cont);
		areq.addMessage(anMsg);
		// logger.info(areq.toFullString());
		return areq;
	}

	/// Phase 12: OI-30 — Analyze operations intentionally use conservative settings for
	/// deterministic output (summaries, keyframes, narration). These override chatOptions values.
	public static final double ANALYZE_TEMPERATURE = 0.4;
	public static final double ANALYZE_TOP_P = 0.5;
	public static final double ANALYZE_FREQUENCY_PENALTY = 0.0;
	public static final double ANALYZE_PRESENCE_PENALTY = 0.0;
	public static final int ANALYZE_NUM_CTX = 8192;
	/// Output budget for a generic analyze call (narrate/summarize). Historically this was the same
	/// 8192 written into the dialect's token field — which on OpenAI/Azure/proxied dialects IS the
	/// output cap (max_tokens), so the value is unchanged there. Specific builders (scene 256,
	/// keyframe 1024, title 200, evaluator caps) override it through getOutputCapField.
	public static final int ANALYZE_MAX_TOKENS = 8192;

	/// Analyze-request options, with the SAME two-axis handling as the main path (2026-10-07,
	/// parity pass): applyChatOptions (upstream-aware) first, then the conservative overrides.
	///  - num_ctx (context window) is an Ollama extension and is keyed on the UPSTREAM: an Ollama
	///    behind a LiteLLM proxy gets ANALYZE_NUM_CTX exactly like a native one. Before this pass only
	///    the native path got it (via the dialect-derived token field), and a proxied analyze call ran
	///    at the full conversational chatOptions.num_ctx.
	///  - the output cap is keyed on the DIALECT through getOutputCapField (max_tokens /
	///    max_completion_tokens / "" for gpt-5). On native Ollama that now resolves to max_tokens,
	///    which Chat.chatInternal keeps on the wire and nestNativeOllamaOptions turns into
	///    options.num_predict — so an analyze call is bounded on every path instead of only the
	///    OpenAI-shaped ones.
	///  - think / frequency_penalty / presence_penalty / options are handled at
	///    chatInternal's prune, which every analyze request passes through (chat(areq)).
	/// TestUpstreamWireEmission caseD / caseM1 / caseM2.
	private void applyAnalyzeOptions(OpenAIRequest req, OpenAIRequest areq) {
		String amodel = chatConfig.get("analyzeModel");
		if (amodel == null) {
			amodel = req.getModel();
		}
		areq.setModel(amodel);
		applyChatOptions(areq);
		double temperature = ANALYZE_TEMPERATURE;
		double top_p = ANALYZE_TOP_P;
		double frequency_penalty = ANALYZE_FREQUENCY_PENALTY;
		double presence_penalty = ANALYZE_PRESENCE_PENALTY;
		int num_ctx = ANALYZE_NUM_CTX;
		try {
			areq.set("temperature", temperature);
			areq.set("top_p", top_p);
			areq.set("frequency_penalty", frequency_penalty);
			areq.set("presence_penalty", presence_penalty);
			if (getUpstream() == ConnectionUpstreamEnumType.OLLAMA) {
				areq.set("num_ctx", num_ctx);
			}
			String capField = ChatUtil.getOutputCapField(chatConfig, serviceType);
			if(capField != null && capField.length() > 0) {
				areq.set(capField, ANALYZE_MAX_TOKENS);
			}
		} catch (FieldException | ValueException | ModelNotFoundException e) {
			logger.error(e);
		}

	}

	private static Pattern embeddedMessage = Pattern.compile("\\$\\{embmsg\\}");

	public OpenAIRequest getNarratePrompt(OpenAIRequest req, String command, int offset, int count, boolean full) {
		List<String> lines = ChatUtil.getFormattedChatHistory(req, chatConfig, pruneSkip, full);
		if (count == 0) {
			count = lines.size();
		}
		int max = Math.min(offset + count, lines.size());
		if (lines.size() == 0 || offset >= lines.size()) {
			logger.info("There is no chat history to to narrate");
			return null;
		}

		String assistantNarrate = PromptUtil.getAssistantNarrateTemplate(promptConfig, chatConfig);
		String systemNarrate = PromptUtil.getSystemNarrateTemplate(promptConfig, chatConfig);
		String userNarrate = PromptUtil.getUserNarrateTemplate(promptConfig, chatConfig);
		if (command == null || command.length() == 0) {
			if (userNarrate != null && userNarrate.length() > 0) {
				command = userNarrate;
			} else {
				String defaultCmd = PromptResourceUtil.getString(CHAT_OPS_RESOURCE, "narrateUserDefault");
				command = defaultCmd != null ? defaultCmd : "Summarize the following chat history.";
			}
		}

		OpenAIRequest areq = new OpenAIRequest();
		applyAnalyzeOptions(req, areq);
		/// Phase 12: Removed redundant applyChatOptions(areq) — applyAnalyzeOptions already calls it (OI-31/OI-34)

		OpenAIMessage sysMsg = new OpenAIMessage();
		sysMsg.setRole(systemRole);
		String sys = PromptResourceUtil.getString(CHAT_OPS_RESOURCE, "analyzeSystem");
		if (sys == null) {
			sys = "You are an objective and introspective analyst. You create succinct, accurate and objective plot and text summaries.";
		}
		if (systemNarrate != null && systemNarrate.length() > 0) {
			sys = systemNarrate;
		}
		sysMsg.setContent(sys);
		areq.addMessage(sysMsg);

		if (assistantNarrate != null) {
			OpenAIMessage aaMsg = new OpenAIMessage();
			aaMsg.setRole(assistantRole);
			aaMsg.setContent(assistantNarrate);
			areq.addMessage(aaMsg);
		}

		StringBuilder msg = new StringBuilder();
		msg.append(command + System.lineSeparator());
		msg.append(lines.subList(offset, max).stream().collect(Collectors.joining(System.lineSeparator()))
				+ System.lineSeparator());

		String cont = msg.toString();
		boolean useJB = chatConfig.get("useJailBreak");
		if (useJB || forceJailbreak) {
			String jbt = PromptUtil.getJailBreakTemplate(promptConfig);
			if (jbt != null && jbt.length() > 0) {
				cont = embeddedMessage.matcher(jbt).replaceAll(cont);
			}
		}

		OpenAIMessage anMsg = new OpenAIMessage();
		anMsg.setRole(userRole);
		anMsg.setContent(cont);
		areq.addMessage(anMsg);
		return areq;
	}

	/// Generate a contextual scene image prompt from the current chat.
	/// Returns a ScenePromptResult with the composite SD prompt, negative prompt,
	/// and portrait bytes for IP-Adapter face references. Returns null on failure.
	public ScenePromptResult generateScenePrompt(OpenAIRequest req, BaseRecord sdConfig) {
		if (chatConfig == null) {
			logger.warn("generateScenePrompt: chatConfig is null");
			return null;
		}

		BaseRecord systemChar = ChatParticipants.of(chatConfig).systemCharacter();
		BaseRecord userChar = ChatParticipants.of(chatConfig).userCharacter();
		if (systemChar == null || userChar == null) {
			logger.warn("generateScenePrompt: systemCharacter or userCharacter is null");
			return null;
		}

		/// Ensure characters are fully populated — chatConfig's nested foreign refs
		/// may be stubs without hair/eye/outfit detail needed for SD prompts.
		systemChar = OlioUtil.getFullRecord(systemChar);
		userChar = OlioUtil.getFullRecord(userChar);
		if (systemChar == null || userChar == null) {
			logger.warn("generateScenePrompt: failed to resolve full character records");
			return null;
		}

		/// Step 1: Use LLM to generate a scene description from recent chat
		String sceneDesc = generateSceneDescription(req);
		if (sceneDesc == null || sceneDesc.isBlank()) {
			sceneDesc = "two people facing each other";
		}
		logger.info("Scene description: " + sceneDesc);

		/// Step 2: Get SD-optimized character descriptions via PersonalityProfile
		PersonalityProfile sysPP = ProfileUtil.getProfile(null, systemChar);
		PersonalityProfile usrPP = ProfileUtil.getProfile(null, userChar);
		String sysDesc = sysPP != null ? NarrativeUtil.getSDMinPrompt(sysPP) : buildMinimalCharDesc(systemChar);
		String usrDesc = usrPP != null ? NarrativeUtil.getSDMinPrompt(usrPP) : buildMinimalCharDesc(userChar);
		logger.info("Scene sysDesc: " + sysDesc);
		logger.info("Scene usrDesc: " + usrDesc);

		/// Step 3: Get setting/terrain from chatConfig
		String setting = null;
		try { setting = chatConfig.get("setting"); } catch (Exception e) { /* ignore */ }
		String terrain = null;
		try { terrain = chatConfig.get("terrain"); } catch (Exception e) { /* ignore */ }
		String settingDesc = "";
		if (setting != null && !setting.isEmpty() && !"random".equalsIgnoreCase(setting)) {
			settingDesc = setting;
		} else if (terrain != null && !terrain.isEmpty()) {
			settingDesc = terrain;
		}

		/// Step 4: Assemble composite prompt with strong character emphasis.
		/// Character weighting is critical — without it, img2img from a landscape
		/// will suppress the figures entirely.
		StringBuilder prompt = new StringBuilder();
		prompt.append("8k highly detailed ((highest quality)) ((ultra realistic)) ");
		prompt.append("((two people in scene)) ");
		prompt.append(sceneDesc);
		prompt.append(", ((").append(sysDesc).append(")) on the left");
		prompt.append(", ((").append(usrDesc).append(")) on the right");
		if (!settingDesc.isEmpty()) {
			prompt.append(", ").append(settingDesc);
		}
		if (sdConfig != null) {
			String styleSuffix = SDUtil.getSDConfigPrompt(sdConfig);
			if (styleSuffix != null && !styleSuffix.isEmpty()) {
				prompt.append(". ").append(styleSuffix);
			}
		}

		/// Step 4b: Load the portraits — the bytes feed the renderer as reference images and the
		/// portrait record's objectId is the reference's provenance (RenderPlan.Identity.portraitArtifactId).
		BaseRecord sysPortrait = getPortrait(systemChar);
		BaseRecord usrPortrait = getPortrait(userChar);
		byte[] sysPortraitBytes = getPortraitBytes(systemChar, sysPortrait);
		byte[] usrPortraitBytes = getPortraitBytes(userChar, usrPortrait);

		/// Step 5: Build negative prompt
		String negPrompt = "text, watermark, signature, blurry, bad anatomy, extra limbs, deformed, disfigured, duplicate, error";
		String sysNeg = NarrativeUtil.getSDNegativePrompt(systemChar);
		if (sysNeg != null && !sysNeg.isEmpty()) negPrompt = sysNeg;

		ScenePromptResult result = new ScenePromptResult();
		result.prompt = prompt.toString();
		result.negativePrompt = negPrompt;
		result.sysPortraitBytes = sysPortraitBytes;
		result.usrPortraitBytes = usrPortraitBytes;
		result.sysPortraitObjectId = (sysPortraitBytes != null && sysPortrait != null ? sysPortrait.get(FieldNames.FIELD_OBJECT_ID) : null);
		result.usrPortraitObjectId = (usrPortraitBytes != null && usrPortrait != null ? usrPortrait.get(FieldNames.FIELD_OBJECT_ID) : null);
		result.label = systemChar.get("firstName") + " and " + userChar.get("firstName");
		result.sysCharDesc = sysDesc;
		result.usrCharDesc = usrDesc;
		result.sceneDesc = sceneDesc;
		result.settingDesc = settingDesc;
		result.charNegativePrompt = (sysNeg != null && !sysNeg.isEmpty() ? sysNeg : null);
		result.sysFirstName = systemChar.get("firstName");
		result.usrFirstName = userChar.get("firstName");
		logger.info("Scene prompt assembled: " + result.prompt.substring(0, Math.min(200, result.prompt.length())) + "...");
		return result;
	}

	/// Build a minimal SD-usable character description from direct record fields
	/// when PersonalityProfile is unavailable. Provides enough detail for SD to
	/// differentiate two characters instead of falling back to just a first name.
	private String buildMinimalCharDesc(BaseRecord character) {
		String name = character.get("firstName");
		String gender = character.get(FieldNames.FIELD_GENDER);
		int age = 0;
		try { age = character.get(FieldNames.FIELD_AGE); } catch (Exception e) { /* ignore */ }
		String genderLabel = "person";
		if (gender != null) {
			if (age > 0 && age < 18) {
				genderLabel = gender.equals("male") ? "boy" : "girl";
			} else {
				genderLabel = gender.equals("male") ? "man" : "woman";
			}
		}
		if (age > 0) {
			return "a " + age + " year old " + genderLabel + " named " + name;
		}
		return "a " + genderLabel + " named " + name;
	}

	/// LLM call to generate a concise scene verb phrase from the most recent exchange.
	/// Only uses the last 2 messages (user + assistant) to produce a short action phrase
	/// suitable for an image prompt (e.g. "walking together through a meadow").
	private String generateSceneDescription(OpenAIRequest req) {
		/// Only take the last 2 messages (most recent exchange)
		List<String> allLines = ChatUtil.getFormattedChatHistory(req, chatConfig, pruneSkip, false);
		if (allLines.isEmpty()) return null;
		int start = Math.max(0, allLines.size() - 2);
		List<String> lines = allLines.subList(start, allLines.size());

		String sys = PromptResourceUtil.getString(CHAT_OPS_RESOURCE, "sceneSystem");
		if (sys == null) sys = "You generate very short Stable Diffusion scene descriptions. Output ONLY a brief verb phrase describing the action and setting, 10-15 words max. No character names or physical descriptions.";
		String cmd = PromptResourceUtil.getString(CHAT_OPS_RESOURCE, "sceneUser");
		if (cmd == null) cmd = "Based on this exchange, output a short verb phrase describing what the two people are doing and where (e.g. 'arguing on a rain-soaked rooftop at night'):";

		OpenAIRequest sceneReq = new OpenAIRequest();
		String amodel = chatConfig.get("analyzeModel");
		if (amodel == null || amodel.isEmpty()) amodel = chatConfig.get("model");
		sceneReq.setModel(amodel);
		sceneReq.setStream(false);
		applyAnalyzeOptions(req, sceneReq);
		try { sceneReq.set("temperature", 0.4); } catch (Exception e) { /* ignore */ }
		String tokField = ChatUtil.getOutputCapField(chatConfig, serviceType);
		if (tokField != null && !tokField.isEmpty()) {
			try { sceneReq.set(tokField, 256); } catch (Exception e) { /* ignore */ }
		}

		OpenAIMessage sysMsg = new OpenAIMessage();
		sysMsg.setRole(systemRole);
		sysMsg.setContent(sys);
		sceneReq.addMessage(sysMsg);

		OpenAIMessage usrMsg = new OpenAIMessage();
		usrMsg.setRole(userRole);
		usrMsg.setContent(cmd + System.lineSeparator() + lines.stream().collect(Collectors.joining(System.lineSeparator())));
		sceneReq.addMessage(usrMsg);

		analyzeTimeoutOverride.set(analyzeTimeout);
		try {
			OpenAIResponse resp = chat(sceneReq);
			if (resp != null && resp.getMessage() != null) {
				return resp.getMessage().getContent();
			}
		} catch (Exception e) {
			logger.warn("Scene description generation failed: " + e.getMessage());
		} finally {
			analyzeTimeoutOverride.remove();
		}
		return null;
	}

	/// Resolve a character's profile.portrait record (identity fields; the bytes are loaded separately).
	/// getFullRecord() leaves nested foreign refs as stubs, so populate each step explicitly.
	private BaseRecord getPortrait(BaseRecord character) {
		try {
			BaseRecord profile = character.get("profile");
			if (profile == null) {
				IOSystem.getActiveContext().getReader().populate(character, new String[] {"profile"});
				profile = character.get("profile");
			}
			if (profile == null) return null;

			BaseRecord portrait = profile.get("portrait");
			if (portrait == null) {
				IOSystem.getActiveContext().getReader().populate(profile, new String[] {"portrait"});
				portrait = profile.get("portrait");
			}
			return portrait;
		} catch (Exception e) {
			logger.debug("Could not resolve portrait for " + character.get("firstName") + ": " + e.getMessage());
		}
		return null;
	}

	/// Load the portrait's image bytes. The FULL_PLAN_FILTER excludes FIELD_BYTE_STORE, so the
	/// binary is never present after getFullRecord(): populate it, then read through ByteModelUtil
	/// (byteStore may be compressed/encrypted at rest — a raw field read hands ciphertext to the renderer).
	private byte[] getPortraitBytes(BaseRecord character, BaseRecord portrait) {
		if (portrait == null) return null;
		try {
			if (!portrait.hasField(FieldNames.FIELD_BYTE_STORE) || portrait.get(FieldNames.FIELD_BYTE_STORE) == null) {
				IOSystem.getActiveContext().getReader().populate(portrait, new String[] {FieldNames.FIELD_BYTE_STORE});
			}
			byte[] bytes = ByteModelUtil.getValue(portrait);
			if (bytes != null && bytes.length > 0) return bytes;
		} catch (Exception e) {
			logger.debug("Could not load portrait for " + character.get("firstName") + ": " + e.getMessage());
		}
		return null;
	}

	/// Result container for scene prompt generation.
	public static class ScenePromptResult {
		public String prompt;
		public String negativePrompt;
		public byte[] sysPortraitBytes;
		public byte[] usrPortraitBytes;
		/// objectId of the data.data portrait record each byte array came from (null when no portrait);
		/// the v3 render path records it as the reference image's provenance.
		public String sysPortraitObjectId;
		public String usrPortraitObjectId;
		public String label;
		/// Individual components the composite builders (SceneCompositeUtil) consume
		public String sysCharDesc;
		public String usrCharDesc;
		public String sceneDesc;
		/// The setting (else terrain) text the v1 prompt appends; empty when the setting is "random" and no terrain is set.
		public String settingDesc;
		/// The system character's narrative SD negative when it has one; null means the v1 default negative applied.
		public String charNegativePrompt;
		public String sysFirstName;
		public String usrFirstName;
	}

	public String analyze(OpenAIRequest req, String command, boolean narrate, boolean reduce, boolean full) {
		List<String> resp = new ArrayList<>();
		int offset = 0;
		int count = (reduce ? 20 : 0);
		OpenAIRequest oreq = null;
		if (narrate) {
			oreq = getNarratePrompt(req, command, offset, count, full);
		} else {
			oreq = getAnalyzePrompt(req, command, offset, count, full);
		}
		String lbl = "Analyzing";
		if (narrate) {
			lbl = "Narrating";
		} else if (reduce) {
			lbl = "Reducing";
		}
		while (oreq != null) {
			logger.info(lbl + " ... " + offset);
			OpenAIResponse oresp = null;
			if (deferRemote) {
				oresp = checkRemote(oreq);
			} else {
				oresp = chat(oreq);
			}
			if (oresp == null || oresp.getMessage() == null) {
				logger.error("Unexpected response");
				if (oresp != null) {
					logger.error(oresp.toFullString());
				}

				break;
			}
			resp.add(oresp.getMessage().getContent());
			if (!reduce || count == 0) {
				break;
			}
			offset += count;
			oreq = getAnalyzePrompt(req, command, offset, count, full);
		}
		if (reduce) {
			return reduce(req, resp);
		}
		return resp.stream().collect(Collectors.joining(System.lineSeparator()));
	}

	public OpenAIRequest getReducePrompt(OpenAIRequest req, String text) {
		String systemAnalyze = PromptUtil.getSystemAnalyzeTemplate(promptConfig, chatConfig);
		String assistantAnalyze = PromptUtil.getAssistantAnalyzeTemplate(promptConfig, chatConfig);
		String userAnalyze = PromptUtil.getUserReduceTemplate(promptConfig, chatConfig);
		if (userAnalyze == null) {
			String defaultCmd = PromptResourceUtil.getString(CHAT_OPS_RESOURCE, "reduceUserDefault");
			userAnalyze = defaultCmd != null ? defaultCmd : "Merge and reduce the following summaries.";
		}
		OpenAIRequest areq = new OpenAIRequest();
		areq.setModel(req.getModel());

		applyChatOptions(areq);

		OpenAIMessage sysMsg = new OpenAIMessage();
		sysMsg.setRole(systemRole);
		String sys = PromptResourceUtil.getString(CHAT_OPS_RESOURCE, "analyzeSystem");
		if (sys == null) {
			sys = "You are an objective and introspective analyst. You create succinct, accurate and objective plot and text summaries.";
		}
		if (systemAnalyze != null && systemAnalyze.length() > 0) {
			sys = systemAnalyze;
		}
		sysMsg.setContent(sys);
		areq.addMessage(sysMsg);

		if (assistantAnalyze != null) {
			OpenAIMessage aaMsg = new OpenAIMessage();
			aaMsg.setRole(assistantRole);
			aaMsg.setContent(assistantAnalyze);
			areq.addMessage(aaMsg);
		}

		StringBuilder msg = new StringBuilder();
		msg.append(userAnalyze + System.lineSeparator());
		msg.append(text);

		OpenAIMessage anMsg = new OpenAIMessage();
		anMsg.setRole(userRole);
		anMsg.setContent(msg.toString());
		areq.addMessage(anMsg);

		return areq;
	}

	public String reduce(OpenAIRequest req, List<String> summaries) {

		int size = summaries.size();
		if (size == 0) {
			logger.warn("No summaries to reduce");
			return null;
		}
		int count = 1;
		if (size > 1) {
			count = Math.max(2, size / 5);
		}
		List<String> rsum = new ArrayList<>();

		if (size > 1) {
			for (int i = 0; i < size; i += count) {
				logger.info("Reducing ... " + i + " of " + summaries.size());
				String sumBlock = summaries.subList(i, Math.min(size, i + count)).stream()
						.map(s -> "(Analysis Segment)" + System.lineSeparator() + s)
						.collect(Collectors.joining(System.lineSeparator()));
				OpenAIRequest rreq = getReducePrompt(req, sumBlock);
				OpenAIResponse oresp = chat(rreq);
				if (oresp == null || oresp.getMessage() == null) {
					logger.warn("Invalid response");
					break;
				}
				rsum.add(oresp.getMessage().getContent());
			}
		} else {
			rsum.add(summaries.get(0));
		}
		String summary = null;
		if (rsum.size() > 1) {
			logger.info("Summarizing ... " + rsum.size());
			String sumBlock = rsum.stream().collect(Collectors.joining(System.lineSeparator()));
			OpenAIResponse oresp = chat(getReducePrompt(req, sumBlock));
			if (oresp == null || oresp.getMessage() == null) {
				logger.warn("Invalid response");
			} else {
				summary = oresp.getMessage().getContent();
			}
		} else {
			summary = rsum.stream().collect(Collectors.joining(System.lineSeparator()));
		}
		return summary;
	}

	enum LineAction {
		UNKNOWN, CONTINUE, SAVE_AND_CONTINUE, BREAK
	}

	private LineAction checkAction(OpenAIRequest req, String line) {
		LineAction oact = LineAction.UNKNOWN;
		if (line == null || line.equalsIgnoreCase("/bye")) {
			return LineAction.BREAK;
		}

		else if (line.startsWith("/jailbreak")) {
			forceJailbreak = !forceJailbreak;
			logger.info("Jailbreak " + (forceJailbreak ? "enabled" : "disabled"));
			oact = LineAction.CONTINUE;
		} else if (line.startsWith("/analyzeAll")) {
			logger.info(analyze(req, line.substring(11).trim(), false, false, true));
			oact = LineAction.CONTINUE;
		} else if (line.startsWith("/analyze")) {
			logger.info(analyze(req, line.substring(8).trim(), false, false, false));
			oact = LineAction.CONTINUE;
		} else if (line.startsWith("/reduceAll")) {
			logger.info(analyze(req, line.substring(10).trim(), false, true, true));
			oact = LineAction.CONTINUE;
		} else if (line.startsWith("/reduce")) {
			logger.info(analyze(req, line.substring(7).trim(), false, true, false));
			oact = LineAction.CONTINUE;
		} else if (line.startsWith("/narrateAll")) {
			logger.info(analyze(req, line.substring(11).trim(), true, false, true));
			oact = LineAction.CONTINUE;
		} else if (line.startsWith("/narrate")) {
			logger.info(analyze(req, line.substring(8).trim(), true, false, false));
			oact = LineAction.CONTINUE;
		} else if (line.startsWith("/sdprompt")) {
			logger.error("Feature currently disabled");
			oact = LineAction.CONTINUE;
		} else if (line.equals("/look")) {

			String char1 = NarrativeUtil.describeForPrompt(ChatParticipants.of(chatConfig).systemCharacter());
			String char2 = NarrativeUtil.describeForPrompt(ChatParticipants.of(chatConfig).userCharacter());
			logger.info("Character 1: " + char1);
			logger.info("Character 2: " + char2);
			if (req != null && req.getMessages().size() > 3) {
				OpenAIResponse oresp = chat(getNarratePrompt(req,
						"Write a brief narrative description of the following two characters. Include all physical, behavioral, and personality details."
								+ System.lineSeparator() + char1 + System.lineSeparator() + char2,
						0, 0, false));
				if (oresp != null && oresp.getMessage() != null) {
					logger.info(oresp.getMessage().getContent());
				}
			}
			oact = LineAction.CONTINUE;
		} else if (line.equals("/story")) {
			String snar = chatConfig.get("systemNarrative.sceneDescription");
			String unar = chatConfig.get("userNarrative.sceneDescription");
			if (snar != null && unar != null) {
				logger.info(snar);
				logger.info(unar);
			}
			oact = LineAction.CONTINUE;
		} else if (line.equals("/next")) {
			BaseRecord nextEp = PromptUtil.moveToNextEpisode(chatConfig);
			if (req.getMessages().size() == 0) {
				logger.error("No system message to replace!");
			} else if (nextEp != null) {
				if (req.getMessages().size() > 4) {
					logger.info("Summarizing current episode...");
					OpenAIResponse oresp = chat(getNarratePrompt(req,
							"Write a brief narrative description of the following content with respect to the described episode. Include all physical, behavioral, and personality details.",
							0, 0, false));
					String summary = null;
					if (oresp != null && oresp.getMessage() != null) {
						summary = oresp.getMessage().getContent();
						logger.info("Summary: " + summary);
					}
					nextEp.setValue("summary", summary);
				}
				IOSystem.getActiveContext().getAccessPoint().update(user, chatConfig.copyRecord(new String[] {
						FieldNames.FIELD_ID, FieldNames.FIELD_OWNER_ID, FieldNames.FIELD_GROUP_ID, "episodes" }));
				String newSys = PromptUtil.getSystemChatPromptTemplate(promptConfig, chatConfig);
				req.getMessages().get(0).setContent(newSys);
				logger.info("Begin episode #" + nextEp.get("number") + " " + nextEp.get("theme"));
			} else {
				logger.warn("No further episodes");
			}
			oact = LineAction.SAVE_AND_CONTINUE;

		} else if (line.equals("/prune")) {
			pruneCount(req, messageTrim);
			oact = LineAction.CONTINUE;
		} else if (line.equals("/prompt")) {
			if (line.length() > 7) {
				String newPrompt = line.substring(8).trim();
				req.getMessages().get(0).setContent(newPrompt);
				logger.info("New prompt: " + newPrompt);
			} else {
				logger.info("Current prompt: " + req.getMessages().get(0).getContent());
			}
			oact = LineAction.CONTINUE;
		}

		return oact;
	}

	public void chatConsole(OpenAIRequest req) {
		BufferedReader is = new BufferedReader(new InputStreamReader(System.in));
		try {
			AuditUtil.setLogToConsole(false);
			String prompt = "> ";
			String line = "";
			OpenAIResponse lastRep = null;
			while (line != null && line.equalsIgnoreCase("/quit") == false && line.equalsIgnoreCase("/exit") == false
					&& line.equalsIgnoreCase("/bye") == false) {
				if (lastRep == null && req.getMessages().size() > 0) {
					logger.info("Initializing ...");
					String iscene = chatConfig.get("userNarrative.interactionDescription");
					String cscene = chatConfig.get("scene");
					if (cscene == null) {
						cscene = iscene;
					}
					if (cscene != null) {
						logger.info(cscene);
					} else if (!"random".equals(chatConfig.get("setting"))) {
						logger.info((String) chatConfig.get("setting"));
					}
					BaseRecord nextEp = PromptUtil.getNextEpisode(chatConfig);
					if (nextEp != null) {
						logger.info("Episode #" + nextEp.get("number") + " " + nextEp.get("theme"));
					}
					lastRep = chat(req);
					if (lastRep != null) {
						handleResponse(req, lastRep, true);
					} else {
						logger.warn("Null response");
					}
				}
				System.out.print(prompt);
				line = is.readLine();

				LineAction act = checkAction(req, line);
				if (act == LineAction.BREAK) {
					break;
				}
				if (act == LineAction.CONTINUE || act == LineAction.SAVE_AND_CONTINUE) {
					continue;
				}

				if (line.equals("/new")) {
					req = newRequest(chatConfig.get("model"));
					continue;
				}

				if (line.equals("/truncate")) {
					lastRep = null;
					boolean useAssist = chatConfig.get("assist");
					req.setMessages(req.getMessages().subList(0, useAssist ? 3 : 2));
					continue;
				}

				if (line.equals("/save")) {
					System.out.println("Saving ...");
					FileUtil.emitFile("./" + saveName, JSONUtil.exportObject(req));
					continue;
				}
				if (line.equals("/load")) {
					System.out.println("Loading ...");
					String sav = FileUtil.getFileAsString("./" + saveName);
					if (sav != null && sav.length() > 0) {
						req = OpenAIRequest.importRecord(sav);
					}
					continue;
				}

				newMessage(req, line);

				lastRep = chat(req);
				if (lastRep != null) {
					handleResponse(req, lastRep, true);
				}

				ChatUtil.saveSession(user, req);
				if (chatConfig != null) {
					ChatUtil.applyTags(user, chatConfig, req);
				}
				createNarrativeVector(user, req);

			}
			AuditUtil.setLogToConsole(true);
			is.close();
		} catch (IOException e) {
			logger.error(e.getMessage());
		}
	}

	/// Keyframe-specific max tokens — much lower than generic analyze (8192).
	/// Keyframes only need ~150 words / ~300 tokens.
	public static final int KEYFRAME_MAX_TOKENS = 1024;

	/// Build a focused keyframe analysis request with condensed prompts and low token cap.
	private OpenAIRequest buildKeyframeRequest(OpenAIRequest snapshotReq, int previousKeyframeAt) {
		/// Scope content window: read backwards from the end.
		/// Start at previousKeyframeAt if set, otherwise skip system prompt (+1)
		/// and assist intro messages (pruneSkip if assist mode).
		boolean useAssist = false;
		try { useAssist = chatConfig.get("assist"); } catch (Exception e) { /* default false */ }
		int startIdx = previousKeyframeAt > 0 ? previousKeyframeAt : (useAssist ? pruneSkip : 0) + 1;
		int msgCount = snapshotReq.getMessages().size();
		logger.info("buildKeyframeRequest: startIdx=" + startIdx + " msgCount=" + msgCount
			+ " previousKeyframeAt=" + previousKeyframeAt + " assist=" + useAssist);
		List<String> lines = ChatUtil.getFormattedChatHistory(snapshotReq, chatConfig, startIdx);
		if (lines.isEmpty()) return null;

		/// Use promptConfig.systemAnalyze if available — this carries the user's
		/// CDA/CRA directives and overcorrection training. Fall back to the generic
		/// chatOperations keyframe prompt only when no analysis config is set.
		String sys = null;
		if (promptConfig != null) {
			sys = PromptUtil.getSystemAnalyzeTemplate(promptConfig, chatConfig);
		}
		if (sys == null || sys.isBlank()) {
			sys = PromptResourceUtil.getString(CHAT_OPS_RESOURCE, "keyframeSystem");
		}
		if (sys == null) sys = "You produce brief, factual conversation summaries. Limit to 150 words.";
		String cmd = null;
		if (promptConfig != null) {
			cmd = PromptUtil.getUserAnalyzeTemplate(promptConfig, chatConfig);
		}
		if (cmd == null || cmd.isBlank()) {
			cmd = PromptResourceUtil.getString(CHAT_OPS_RESOURCE, "keyframeUser");
		}
		if (cmd == null) cmd = "Summarize this conversation segment: who, what happened, key emotional beats, unresolved tensions.";

		OpenAIRequest kfReq = new OpenAIRequest();
		applyAnalyzeOptions(snapshotReq, kfReq);

		OpenAIMessage sysMsg = new OpenAIMessage();
		sysMsg.setRole(systemRole);
		sysMsg.setContent(sys);
		kfReq.addMessage(sysMsg);

		StringBuilder body = new StringBuilder();
		body.append(cmd).append(System.lineSeparator());
		body.append(lines.stream().collect(Collectors.joining(System.lineSeparator())));
		OpenAIMessage userMsg = new OpenAIMessage();
		userMsg.setRole(userRole);
		userMsg.setContent(body.toString());
		kfReq.addMessage(userMsg);

		/// Override max tokens to keyframe cap
		try {
			String tokField = ChatUtil.getOutputCapField(chatConfig, serviceType);
			if (tokField != null && !tokField.isEmpty()) {
				kfReq.set(tokField, KEYFRAME_MAX_TOKENS);
			}
		} catch (Exception e) {
			logger.warn("Failed to set keyframe max tokens", e);
		}

		return kfReq;
	}

	/// Phase 14: Async keyframe pipeline (OI-86, OI-87).
	/// Runs on a background thread. Uses the snapshot for analysis to avoid
	/// concurrent modification, then persists the result as a durable memory.
	/// OI-98: No longer injects keyframe messages into the chat history.
	private void addKeyFrameAsync(OpenAIRequest req, List<OpenAIMessage> snapshot, int previousKeyframeAt) {
		logger.info("addKeyFrameAsync: START — snapshot size=" + snapshot.size() + " previousKeyframeAt=" + previousKeyframeAt);
		BaseRecord systemChar = ChatParticipants.of(chatConfig).systemCharacter();
		BaseRecord userChar = ChatParticipants.of(chatConfig).userCharacter();
		if (systemChar == null || userChar == null) {
			logger.warn("addKeyFrameAsync: systemCharacter or userCharacter is null — aborting");
			return;
		}

		String lab = systemChar.get("firstName") + " and " + userChar.get("firstName");
		logger.info("addKeyFrameAsync: characters=" + lab);

		/// Step 1: Build a snapshot request for analysis (avoids concurrent modification)
		OpenAIRequest snapshotReq = new OpenAIRequest();
		snapshotReq.setModel(req.getModel());
		snapshotReq.setMessages(new ArrayList<>(snapshot));
		applyChatOptions(snapshotReq);

		/// Step 1a: Build focused keyframe request and call with analyzeTimeout
		OpenAIRequest kfReq = buildKeyframeRequest(snapshotReq, previousKeyframeAt);
		logger.info(kfReq.toFullString());
		String analysisText = null;
		if (kfReq == null) {
			logger.warn("addKeyFrameAsync: buildKeyframeRequest returned null");
		} else {
			logger.info("addKeyFrameAsync: calling LLM for keyframe analysis (timeout=" + analyzeTimeout + "s, model=" + kfReq.getModel() + ")");
			analyzeTimeoutOverride.set(analyzeTimeout);
			LLMConnectionManager.setCurrentCallLabel("memory:keyframe");
			try {
				OpenAIResponse kfResp = chat(kfReq);
				if (kfResp == null) {
					logger.warn("addKeyFrameAsync: chat() returned null");
				} else if (kfResp.getMessage() == null) {
					logger.warn("addKeyFrameAsync: chat() response has no message");
				} else {
					analysisText = kfResp.getMessage().getContent();
					logger.info("addKeyFrameAsync: analysis received, length=" + (analysisText != null ? analysisText.length() : 0));
				}
			} catch (Exception e) {
				logger.warn("Keyframe analysis failed: " + e.getMessage(), e);
			} finally {
				analyzeTimeoutOverride.remove();
				LLMConnectionManager.clearCurrentCallLabel();
			}
		}

		boolean analysisOk = analysisText != null && !analysisText.isBlank();
		if (!analysisOk) {
			logger.warn("Keyframe analysis returned empty — will skip memory extraction, rolling back lastKeyframeAt for retry");
			/// Roll back lastKeyframeAt so the next message can re-trigger the keyframe.
			/// Without this, a failed analysis consumes the keyframe slot and memories
			/// are never created until keyFrameEvery more messages accumulate.
			try {
				chatConfig.setValue("lastKeyframeAt", 0);
				IOSystem.getActiveContext().getAccessPoint().update(user, chatConfig.copyRecord(new String[] {
					FieldNames.FIELD_ID, FieldNames.FIELD_OWNER_ID, FieldNames.FIELD_GROUP_ID, "lastKeyframeAt" }));
			} catch (Exception e) {
				logger.warn("Failed to roll back lastKeyframeAt: " + e.getMessage());
			}
		}

		/// OI-98: Keyframes are now memory-only. The MCP keyframe message is no longer
		/// injected into the chat history. The lastKeyframeAt counter was already
		/// eagerly updated in pruneCount to prevent duplicate triggers across requests.
		String cfgObjId = chatConfig.get(FieldNames.FIELD_OBJECT_ID);

		/// Step 2: Persist keyframe analysis as a durable memory
		if (analysisOk) {
			persistKeyframeAsMemory(req, analysisText, lab, cfgObjId, systemChar, userChar);
		}

		/// Phase 13f: Emit keyframe event (OI-72)
		if (listener != null) {
			listener.onMemoryEvent(user, req, "keyframe", lab);
		}

		/// MemoryKeyframeDecouplingPlan: typed-memory extraction is now a
		/// standalone pipeline (checkMemoryExtractionTrigger / flushPendingMemory /
		/// extractMemoriesAsync), driven by extractMemories + memoryExtractionEvery,
		/// independent of keyframe firings. Keyframe pipeline now only persists
		/// the OUTCOME summary memory.
		///
		/// Step 5 removed: Interaction extraction is also independent
		/// (checkInteractionTrigger / flushPendingInteraction).
	}

	/// MemoryKeyframeDecouplingPlan §2.3 #6: the keyframe-coupled
	/// extractMemoriesIfEnabled(...) wrapper was superseded by extractMemoriesAsync and
	/// removed 2026-10-07 (it had no remaining callers).

	/// Phase 14b: Dedicated memory extraction — uses a structured prompt to extract
	/// categorized engrams (FACT, RELATIONSHIP, EMOTION, DECISION, DISCOVERY) from
	/// the conversation segment, instead of relying on the generic analyze() output.
	private List<BaseRecord> extractMemoriesFromSegment(OpenAIRequest snapshotReq,
			String conversationId, BaseRecord systemChar, BaseRecord userChar, int previousKeyframeAt) {

		/// Build the conversation segment text from the snapshot, scoped to new content
		boolean useAssist = false;
		try { useAssist = chatConfig.get("assist"); } catch (Exception e) { /* default false */ }
		int startIdx = previousKeyframeAt > 0 ? previousKeyframeAt : (useAssist ? pruneSkip : 0) + 1;
		String segment = ChatUtil.getFormattedChatHistory(snapshotReq, chatConfig, startIdx)
			.stream().collect(Collectors.joining(System.lineSeparator()));

		return extractMemoriesFromText(segment, conversationId, systemChar, userChar);
	}

	/// Range-bounded variant: extracts memories from messages [startIdx, endIdx).
	private List<BaseRecord> extractMemoriesFromRange(OpenAIRequest snapshotReq,
			String conversationId, BaseRecord systemChar, BaseRecord userChar, int startIdx, int endIdx) {

		String segment = ChatUtil.getFormattedChatHistory(snapshotReq, chatConfig, startIdx, endIdx)
			.stream().collect(Collectors.joining(System.lineSeparator()));

		return extractMemoriesFromText(segment, conversationId, systemChar, userChar);
	}

	/// Core extraction: takes pre-built segment text and runs the LLM extraction call.
	private List<BaseRecord> extractMemoriesFromText(String segment,
			String conversationId, BaseRecord systemChar, BaseRecord userChar) {

		if (segment == null || segment.trim().isEmpty()) {
			return java.util.Collections.emptyList();
		}

		/// Load the extraction prompt from resources
		String promptName = memoryParams.getString(ChatMemoryParams.P_PROMPT);
		if (promptName == null || promptName.isEmpty()) {
			promptName = "memoryExtractionV2";
		}

		/// Phase 2 (MemoryRefactor2): Read extraction config fields
		int maxPerSegment = 1;
		int maxVal = memoryParams.getInt(ChatMemoryParams.P_MAX_PER_SEGMENT);
		if (maxVal > 0) maxPerSegment = Math.min(maxVal, 10);

		String extractionTypes = "FACT,RELATIONSHIP,DISCOVERY,DECISION,INSIGHT";
		String typesVal = memoryParams.getString(ChatMemoryParams.P_TYPES);
		if (typesVal != null && !typesVal.isEmpty()) extractionTypes = typesVal;

		/// Library template first (customizable per org), then the shipped resource, then the legacy prompts/ file.
		MemoryExtractionPrompt extraction = MemoryExtractionPrompt.resolve(user, promptName, promptConfig, chatConfig);
		String systemPrompt = (extraction != null ? extraction.getSystemPrompt() : null);
		if (extraction != null) {
			logger.info("Memory extraction prompt '" + promptName + "' from " + extraction.getSource() + " (outputFormat=" + extraction.getOutputFormat() + ")");
		}
		if (systemPrompt == null) {
			logger.warn("Memory extraction prompt not found: " + promptName);
			memoryExtractionFailure.set(new String[] {MemoryDiagnostics.PROMPT_NOT_FOUND,
				"Memory extraction prompt '" + promptName + "' was not found"});
			return java.util.Collections.emptyList();
		}

		/// Prepend the user's analysis framework (systemAnalyze) to the extraction
		/// prompt so memory extraction is informed by CDA/CRA or other custom
		/// analysis directives. The extraction format instructions remain at the end.
		if (promptConfig != null) {
			String analyzeDirective = PromptUtil.getSystemAnalyzeTemplate(promptConfig, chatConfig);
			if (analyzeDirective != null && !analyzeDirective.isBlank()) {
				systemPrompt = analyzeDirective + System.lineSeparator() + System.lineSeparator() + systemPrompt;
			}
		}

		/// Replace template tokens in the prompt
		String sysCharName = systemChar.get("firstName");
		String usrCharName = userChar.get("firstName");
		String setting = "unknown";
		try {
			setting = chatConfig.get("setting");
			if (setting == null) setting = "unknown";
		} catch (Exception e) {
			// ignore
		}

		systemPrompt = PromptResourceUtil.replaceToken(systemPrompt, "systemCharName", sysCharName);
		systemPrompt = PromptResourceUtil.replaceToken(systemPrompt, "userCharName", usrCharName);
		systemPrompt = PromptResourceUtil.replaceToken(systemPrompt, "setting", setting);
		systemPrompt = PromptResourceUtil.replaceToken(systemPrompt, "memoryExtractionTypes", extractionTypes);

		/// Use analyzeModel if configured, otherwise main model
		String amodel = chatConfig.get("analyzeModel");
		if (amodel == null || amodel.isEmpty()) {
			amodel = chatConfig.get("model");
		}

		/// Build extraction request
		OpenAIRequest extractReq = new OpenAIRequest();
		applyChatOptions(extractReq);
		/// Restore analyzeModel AFTER applyChatOptions (which overwrites model to primary)
		extractReq.setModel(amodel);
		/// Lower temperature for factual extraction
		try { extractReq.set("temperature", 0.3); } catch (Exception e) { /* ignore */ }
		/// Extraction is structured JSON output; reasoning only spends the output budget and
		/// prefixes the JSON with a <think> block. applyChatOptions copied the CHAT's
		/// chatOptions.think (an RPG config with thinking on made every extraction think), so
		/// force it off here. Only reaches the wire on an Ollama upstream (Chat.chatInternal
		/// prunes `think` elsewhere) — the parser strips <think> for the other upstreams.
		try { extractReq.set("think", false); } catch (Exception e) { /* field may not exist */ }

		/// Ensure enough output room for extraction responses.
		/// The default num_ctx/max_tokens from chatOptions may be too small, causing truncated output.
		/// Set floor on ALL token fields to cover model differences (o-series uses
		/// max_completion_tokens, Ollama uses num_ctx, others use max_tokens).
		/// KI-72: keyed on the upstream MODEL-SERVER FAMILY, not the wire dialect. The floor exists
		/// because Ollama's context handling truncates extraction output, which is a property of the
		/// upstream server - so it must still apply to an Ollama reached through an OpenAI-compatible
		/// proxy, where the dialect is OPENAI_COMPAT and the floor used to silently halve.
		int minTokens = (getUpstream() == ConnectionUpstreamEnumType.OLLAMA) ? 16384 : 8192;
		String[] tokenFields = {"max_tokens", "max_completion_tokens", "num_ctx"};
		for (String tf : tokenFields) {
			try {
				int current = extractReq.get(tf);
				if (current < minTokens) {
					extractReq.set(tf, minTokens);
				}
			} catch (Exception e) {
				// ignore — field may not exist on request
			}
		}

		logger.info("Memory extraction: model=" + amodel + ", temperature=0.3, minTokens=" + minTokens);

		OpenAIMessage sysMsg = new OpenAIMessage();
		sysMsg.setRole(systemRole);
		sysMsg.setContent(systemPrompt);
		extractReq.addMessage(sysMsg);

		OpenAIMessage usrMsg = new OpenAIMessage();
		usrMsg.setRole(userRole);
		usrMsg.setContent(segment);
		extractReq.addMessage(usrMsg);

		/// Use analyzeTimeout for the extraction call via thread-local override (thread-safe)
		analyzeTimeoutOverride.set(analyzeTimeout);
		LLMConnectionManager.setCurrentCallLabel("memory:extract");
		OpenAIResponse resp;
		try {
			resp = chat(extractReq);
		} finally {
			analyzeTimeoutOverride.remove();
			LLMConnectionManager.clearCurrentCallLabel();
		}

		if (resp == null || resp.getMessage() == null) {
			logger.warn("No response from memory extraction LLM call");
			memoryExtractionFailure.set(new String[] {MemoryDiagnostics.REASON_NO_RESPONSE,
				"The memory extraction call to model '" + amodel + "' returned no response (timeout " + analyzeTimeout + "s, or the server refused)"});
			return java.util.Collections.emptyList();
		}

		String sourceUri = "am7://keyframe/" + (conversationId != null ? conversationId : "default");

		/// Phase 3 (ConversationQualityPlan): the multi-aspect prompt
		/// returns a JSON OBJECT with up to 4 typed slots rather than
		/// the V2 JSON ARRAY of one memory. Parse + create independently.
		List<BaseRecord> created;
		if (extraction.isMultiAspect()) {
			created = parseMultiAspectAndCreateMemories(
				resp.getMessage().getContent(),
				sourceUri, conversationId, systemChar, userChar);
		}
		else {
			/// Phase 2 (MemoryRefactor2): Use 7-arg overload with maxPerSegment limit,
			/// then filter to only allowed memory types.
			List<BaseRecord> extracted = MemoryUtil.extractMemoriesFromResponse(
				user, resp.getMessage().getContent(), sourceUri, conversationId,
				systemChar, userChar, maxPerSegment
			);
			created = MemoryUtil.filterByTypes(extracted, extractionTypes);
		}
		/// Third-party characters referenced in this segment (@[Name](objectId)) and readable by the user are
		/// recorded on each memory, so a memory carries which real characters it involved.
		int tagged = ChatCharacterRefUtil.tagMemories(user, created, segment);
		if (tagged > 0) {
			logger.info("[CHAR-REF] referencedPersons recorded on " + tagged + " memory record(s)");
		}
		return created;
	}

	/// Phase 3 (ConversationQualityPlan): parse a multi-aspect extraction
	/// JSON object via MultiAspectMemoryParser and create up to 4 typed
	/// memories from the returned drafts. Each draft → one
	/// MemoryUtil.createMemory call with the matching
	/// MemoryTypeEnumType. Parser-level failures (bad JSON etc.)
	/// short-circuit to an empty list rather than failing the turn.
	private List<BaseRecord> parseMultiAspectAndCreateMemories(
			String responseBody, String sourceUri, String conversationId,
			BaseRecord systemChar, BaseRecord userChar) {

		List<MultiAspectMemoryParser.AspectDraft> drafts =
			MultiAspectMemoryParser.parse(responseBody);
		List<BaseRecord> out = new ArrayList<>();

		if (drafts.isEmpty()) {
			logger.info("multi-aspect extraction: 0 drafts (empty / malformed / all-null) — response: " + safeTruncate(responseBody, 300));
			return out;
		}

		for (MultiAspectMemoryParser.AspectDraft d : drafts) {
			org.cote.accountmanager.schema.type.MemoryTypeEnumType memType;
			try {
				memType = org.cote.accountmanager.schema.type.MemoryTypeEnumType
					.valueOf(d.memoryTypeName);
			} catch (IllegalArgumentException iae) {
				logger.warn("multi-aspect: unknown memory type " + d.memoryTypeName);
				continue;
			}

			String summary = truncateToSentence(d.content, 100);
			BaseRecord mem = org.cote.accountmanager.util.MemoryUtil.createMemory(
				user, d.content, summary, memType, d.importance,
				sourceUri, conversationId, systemChar, userChar);
			if (mem != null) {
				out.add(mem);
				logger.info("multi-aspect: created " + d.memoryTypeName
					+ " (" + d.aspectKey + ") importance=" + d.importance
					+ " content=" + safeTruncate(d.content, 80));
			}
		}
		logger.info("multi-aspect extraction: " + out.size() + " memories created");
		return out;
	}

	private static String safeTruncate(String s, int maxLen) {
		if (s == null) return "null";
		return s.length() <= maxLen ? s : s.substring(0, maxLen) + "...";
	}

	/// Phase 3: Persist the keyframe analysis text as a durable OUTCOME memory
	/// tagged with both character IDs in canonical order for cross-conversation retrieval.
	private void persistKeyframeAsMemory(OpenAIRequest req, String analysisText, String characterLabel,
			String cfgObjId, BaseRecord systemChar, BaseRecord userChar) {

		logger.info("persistKeyframeAsMemory: START for " + characterLabel);
		if (analysisText == null || analysisText.trim().isEmpty()) {
			logger.warn("persistKeyframeAsMemory: analysisText is empty — aborting");
			return;
		}

		boolean extractMemories = memoryParams.isExtractEnabled();
		if (!extractMemories) {
			logger.info("persistKeyframeAsMemory: extractMemories=false — skipping");
			return;
		}

		/// MemoryKeyframeDecouplingPlan: the old "every Nth keyframe" gate
		/// (counted existing OUTCOME memories) is removed. Keyframe cadence
		/// is now solely controlled by keyframeEvery — every keyframe that
		/// fires persists an OUTCOME summary. memoryExtractionEvery now
		/// governs the independent typed-memory pipeline, not this one.

		try {
			long sysId = systemChar.get(FieldNames.FIELD_ID);
			long usrId = userChar.get(FieldNames.FIELD_ID);
			logger.info("persistKeyframeAsMemory: sysId=" + sysId + " usrId=" + usrId
				+ " canonPair=[" + Math.min(sysId, usrId) + "," + Math.max(sysId, usrId) + "]"
				+ " cfgObjId=" + cfgObjId);

			/// Truncate analysis to a summary (first 200 chars, ending at sentence boundary)
			String summary = truncateToSentence(analysisText, 200);

			String sourceUri = "am7://keyframe/" + (cfgObjId != null ? cfgObjId : "default");
			String conversationId = cfgObjId;

			BaseRecord memory = MemoryUtil.createMemory(
				user,
				analysisText,
				summary,
				MemoryTypeEnumType.OUTCOME,
				7,  // Keyframe summaries are moderately important
				sourceUri,
				conversationId,
				systemChar,
				userChar
			);

			if (memory != null) {
				logger.info("Persisted keyframe as memory for " + characterLabel);
				/// Phase 13f: Emit extracted event (OI-71)
				if (listener != null) {
					listener.onMemoryEvent(user, req, "extracted", summary);
				}
			} else {
				logger.warn("Failed to persist keyframe as memory for " + characterLabel);
			}
		} catch (Exception e) {
			logger.warn("Error persisting keyframe as memory: " + e.getMessage());
		}
	}

	/// Truncate text to maxLen characters, ending at a sentence boundary if possible.
	private String truncateToSentence(String text, int maxLen) {
		if (text == null || text.length() <= maxLen) {
			return text;
		}
		String truncated = text.substring(0, maxLen);
		int lastPeriod = truncated.lastIndexOf('.');
		int lastExcl = truncated.lastIndexOf('!');
		int lastQ = truncated.lastIndexOf('?');
		int lastSentEnd = Math.max(lastPeriod, Math.max(lastExcl, lastQ));
		if (lastSentEnd > maxLen / 2) {
			return truncated.substring(0, lastSentEnd + 1);
		}
		return truncated + "...";
	}

	/// Apply wardrobe tokens in one message. fromUser: the user character is the speaker ("me"), the system
	/// character is "you"; otherwise the reverse. After a change the in-memory chatConfig characters are replaced
	/// by fresh full records so the next refreshSystemPrompt describes the new outfits.
	public String applyWardrobeTokens(String content, boolean fromUser) {
		if (chatConfig == null || user == null || !ChatWardrobeTokenUtil.hasTokens(content)) {
			return content;
		}
		BaseRecord sys = ChatParticipants.of(chatConfig).systemCharacter();
		BaseRecord usr = ChatParticipants.of(chatConfig).userCharacter();
		if (sys == null || usr == null) {
			return content;
		}
		ChatWardrobeTokenUtil.Result r = ChatWardrobeTokenUtil.process(user, fromUser ? usr : sys, fromUser ? sys : usr, content, fromUser ? "user" : "assistant");
		if (r.isChanged()) {
			chatConfig.setValue("userCharacter", fromUser ? r.getSpeaker() : r.getOther());
			chatConfig.setValue("systemCharacter", fromUser ? r.getOther() : r.getSpeaker());
		}
		if (r.getApplied() > 0 || r.getFailed() > 0) {
			logger.info("[WARDROBE] " + (fromUser ? "user" : "assistant") + " message: applied=" + r.getApplied() + " failed=" + r.getFailed());
		}
		return r.getContent();
	}

	/// Floating wardrobe results (ChatWardrobeTokenUtil.takePending): results of the OTHER character's
	/// cross-character tokens, addressed to targetRole, are removed from the stored messages that carried them
	/// and returned as <private>[wardrobe] ...</private> notes for targetRole's own new message.
	public String takeWardrobePending(OpenAIRequest req, String targetRole) {
		if (req == null) return "";
		List<BaseRecord> raw = req.get("messages");
		if (raw == null || raw.isEmpty()) return "";
		List<String> contents = new ArrayList<>();
		boolean any = false;
		for (BaseRecord m : raw) {
			String c = m.get("content");
			contents.add(c);
			if (ChatWardrobeTokenUtil.hasPending(c)) any = true;
		}
		if (!any) return "";
		return ChatWardrobeTokenUtil.takePending(contents, targetRole, (i, c) -> raw.get(i).setValue("content", c));
	}

	public void handleResponse(OpenAIRequest req, OpenAIResponse rep, boolean emitResponse) {
		List<BaseRecord> msgs = new ArrayList<>();
		BaseRecord msg = rep.get("message");
		if (msg == null) {
			List<BaseRecord> choices = rep.get("choices");
			for (BaseRecord c : choices) {
				BaseRecord m = c.get("message");
				msgs.add(m);
			}
		} else {
			msgs.add(msg);
		}
		for (BaseRecord m : msgs) {
			/// Wardrobe tokens in the reply are applied once, here, before the reply enters history and is saved
			/// (both the buffered path and ChatListener's stream completion come through handleResponse).
			String raw = m.get("content");
			String resolved = raw;
			if (ChatWardrobeTokenUtil.hasTokens(raw)) {
				resolved = applyWardrobeTokens(raw, false);
			}
			/// What the user's tokens did to the system character lands in the system character's own reply
			String floated = takeWardrobePending(req, "assistant");
			if (!floated.isEmpty() && resolved != null) {
				resolved = floated + resolved;
			}
			if (resolved != null && !resolved.equals(raw)) {
				m.setValue("content", resolved);
			}
			if (includeMessageHistory) {
				req.addMessage(new OpenAIMessage(m));
			}
			String cont = m.get("content");
			if (emitResponse && cont != null) {
				System.out.println(cont);
			}
			/// Phase 1 (ConversationQualityPlan): feed echo-detection
			/// window with each new assistant response.
			recordAssistantResponse(cont);
			/// Phase 6 (ConversationQualityPlan): periodic quality eval.
			maybeEmitQualityScore(req, cont);
		}

	}

	/// Phase 6 (ConversationQualityPlan): run the local-metric quality
	/// evaluator every Nth response when chatConfig.qualityEvaluatorEvery>0.
	/// Emits a [QUALITY] log line and a listener event so the UI / tests
	/// can react. Pure local — no extra LLM calls.
	private void maybeEmitQualityScore(OpenAIRequest req, String latestResponse) {
		if (chatConfig == null) return;
		int every = 0;
		try {
			Object v = chatConfig.get("qualityEvaluatorEvery");
			if (v instanceof Number) every = ((Number) v).intValue();
		} catch (Exception ignore) { /* default 0 */ }
		if (every <= 0) return;

		String cfgOid = chatConfig.get(FieldNames.FIELD_OBJECT_ID);
		if (cfgOid == null) return;
		/// Cross-instance turn count for this chatConfig. Increments first so
		/// the modulo represents "this is response #N" — works whether Chat
		/// is recreated per-turn (duel) or persists (production session).
		int turnIdx = qualityEvalCounters
			.computeIfAbsent(cfgOid, k -> new java.util.concurrent.atomic.AtomicInteger(0))
			.incrementAndGet();
		if (turnIdx % every != 0) return;

		try {
			List<String> recent = new ArrayList<>(recentAssistantContent);
			List<String> injected = this.lastInjectedMemorySummaries != null
				? this.lastInjectedMemorySummaries
				: new ArrayList<>();
			/// Per-chatConfig evaluator so trend history persists across
			/// Chat instances (each duel turn creates a new Chat).
			org.cote.accountmanager.olio.llm.policy.ConversationQualityEvaluator ev =
				qualityEvaluators.computeIfAbsent(cfgOid,
					k -> new org.cote.accountmanager.olio.llm.policy.ConversationQualityEvaluator());
			org.cote.accountmanager.olio.llm.policy.ConversationQualityEvaluator.QualityResult q =
				ev.evaluate(turnIdx, recent, injected, latestResponse);
			logger.info("[QUALITY] " + q.toString());
			if (listener != null) {
				listener.onEvalProgress(user, req, "qualityScore", q.toString());
			}
		} catch (Exception e) {
			logger.warn("Quality evaluator failed: " + e.getMessage());
		}
	}

	/// Phase 1 (ConversationQualityPlan): append to rolling window of
	/// recent assistant responses. Most-recent-first. Capped at
	/// RECENT_ASSISTANT_WINDOW. Ignores null/empty content.
	private void recordAssistantResponse(String content) {
		if (content == null || content.isEmpty()) return;
		recentAssistantContent.addFirst(content);
		while (recentAssistantContent.size() > RECENT_ASSISTANT_WINDOW) {
			recentAssistantContent.removeLast();
		}
	}

	/// Phase 1 (ConversationQualityPlan): true if the most recent
	/// detection cycle decided we're echoing. Useful for tests and
	/// observability — does not by itself trigger any behavior.
	public boolean wasEchoingLastTurn() { return lastEchoDetected; }

	/// Phase 1 (ConversationQualityPlan): the steering message text we
	/// prepend when echo is detected. Public-ish so tests can assert on
	/// presence without depending on the exact wording.
	public static final String ECHO_STEERING_MARKER = "ECHO_STEER";
	private static final String ECHO_STEERING_CONTENT =
		"[" + ECHO_STEERING_MARKER + "] Recent responses have been very similar. "
		+ "Vary your direction: introduce a new observation, ask an unanswered "
		+ "question, change the scene, or build on something said earlier. "
		+ "Do not repeat your previous responses.";

	/// Phase 1 (ConversationQualityPlan): inspect the rolling window of
	/// recent assistant responses; if avg pairwise shingle Jaccard exceeds
	/// chatConfig.echoSuppressionThreshold (default 0.6), inject a
	/// transient system steering message into wireReq AND bump
	/// temperature by chatConfig.echoSuppressionTempBoost (default 0.2)
	/// for this turn only. Detection is local string math — no LLM cost.
	///
	/// Gating:
	///   - chatMode == false → skip (utility/analyze/extract paths)
	///   - wireReq has fewer than 4 messages → skip (likely a
	///     fresh-request utility call, not a main conversation)
	///   - threshold <= 0 → disabled
	///   - <2 recent assistant responses recorded → not enough signal
	///
	/// Placement: steering message is appended LAST (after the most
	/// recent user message) so it's the FRESHEST instruction the LLM
	/// sees. Earlier placement (after system prompt at index 1) was
	/// buried by 20+ messages of context and qwen3:8b ignored it.
	///
	/// The wire request is a freshly pruned copy (see chatInternal); the
	/// session req is untouched, so the steering does NOT persist into
	/// chat history.
	private void maybeInjectEchoSteering(OpenAIRequest wireReq) {
		if (chatConfig == null) {
			lastEchoDetected = false;
			lastEchoScore = 0.0;
			return;
		}
		if (!chatMode) {
			/// Utility / analyze / extract paths: do not steer.
			return;
		}
		List<OpenAIMessage> msgs = wireReq.getMessages();
		if (msgs == null || msgs.size() < 4) {
			/// Fresh utility request (system + one user, etc.) — not a
			/// main conversation. Don't waste a steering message here.
			return;
		}
		double threshold = 0.35;
		try {
			Object v = chatConfig.get("echoSuppressionThreshold");
			if (v instanceof Number) threshold = ((Number) v).doubleValue();
		} catch (Exception ignore) { /* not set, use default */ }
		if (threshold <= 0.0) {
			lastEchoDetected = false;
			lastEchoScore = 0.0;
			return; /// disabled
		}
		if (recentAssistantContent.size() < 2) {
			lastEchoDetected = false;
			lastEchoScore = 0.0;
			return; /// not enough signal yet
		}

		double avgSim = ConversationQualityMetrics
			.avgPairwiseShingleJaccard(new ArrayList<>(recentAssistantContent), 3);
		lastEchoScore = avgSim;
		lastEchoDetected = avgSim > threshold;

		if (!lastEchoDetected) return;

		double tempBoost = 0.2;
		try {
			Object v = chatConfig.get("echoSuppressionTempBoost");
			if (v instanceof Number) tempBoost = ((Number) v).doubleValue();
		} catch (Exception ignore) { /* use default */ }

		/// Insert steering as a system message RIGHT BEFORE the last
		/// user message. Placement matters:
		///   - Position 1 (right after main system) → buried by 20+
		///     messages of context; qwen3:8b ignores it
		///   - APPEND at end → conversation ends with `system`, not
		///     `user`; this breaks the standard chat-completion shape
		///     and we observed qwen3:8b respond by ECHOING harder
		///     (0.55 echoMean vs 0.02 with no suppression at all)
		///   - Just before last user → fresh in context AND the
		///     conversation still ends naturally on `user` so the
		///     model generates its assistant turn as expected
		int lastUserIdx = -1;
		for (int i = msgs.size() - 1; i >= 0; i--) {
			if (userRole.equals(msgs.get(i).getRole())) {
				lastUserIdx = i;
				break;
			}
		}
		if (lastUserIdx < 0) {
			/// No user message yet — nothing meaningful to steer for
			return;
		}
		OpenAIMessage steer = new OpenAIMessage();
		steer.setRole(systemRole);
		steer.setContent(ECHO_STEERING_CONTENT);
		msgs.add(lastUserIdx, steer);
		wireReq.setMessages(msgs);

		/// Bump temperature for this wire request only.
		try {
			Object curr = wireReq.get("temperature");
			double t = (curr instanceof Number) ? ((Number) curr).doubleValue() : 0.8;
			double newT = Math.min(1.5, t + tempBoost);
			wireReq.set("temperature", newT);
		} catch (Exception e) {
			logger.warn("[ECHO] temp bump failed: " + e.getMessage());
		}

		logger.info("[ECHO] steering injected (insertAt=" + lastUserIdx
			+ " msgsBefore=" + (msgs.size() - 1)
			+ "): avgSim=" + String.format("%.3f", avgSim)
			+ " threshold=" + threshold + " tempBoost=" + tempBoost);
	}

	public OpenAIRequest newRequest(String model) {
		OpenAIRequest req = new OpenAIRequest();
		req.setModel(model);
		req.setStream(streamMode);
		applyChatOptions(req);
		if (llmSystemPrompt != null) {
			OpenAIMessage msg = new OpenAIMessage();
			msg.setRole(systemRole);
			msg.setContent(llmSystemPrompt.trim());
			List<OpenAIMessage> msgs = req.get("messages");
			msgs.add(msg);
		}

		return req;
	}

	private void pruneCount(OpenAIRequest req, int messageCount) {
		boolean enablePrune = chatConfig.get("prune");
		if (messageCount > 0 && enablePrune && chatMode) {
			/// Target count = system + pruneSkip
			int idx = getMessageOffset(req);
			int len = req.getMessages().size() - messageCount;
			for (int i = idx; i < len; i++) {
				OpenAIMessage msg = req.getMessages().get(i);
				msg.setPruned(true);
			}
		}

		/// A dry run composes the wire request only: it must not move cadence markers or snapshot work.
		if (suppressTriggers) {
			return;
		}
		/// Keyframe trigger — legacy OUTCOME summary path. Runs independently of memory extraction.
		checkKeyframeTrigger(req);
		/// MemoryKeyframeDecouplingPlan: independent memory extraction trigger.
		checkMemoryExtractionTrigger(req);
		/// Interaction trigger — independent cadence from keyframes.
		checkInteractionTrigger(req);
	}

	/// OI-98: Keyframes are now memory-only — no longer embedded in the message
	/// history, so there are no keyframe messages to preserve during pruning.
	/// Instead, use the lastKeyframeAt counter on chatConfig to determine when
	/// the next keyframe is due.
	/// Package-private for direct test access.
	void checkKeyframeTrigger(OpenAIRequest req) {
		if (!chatMode || keyFrameEvery <= 0) {
			return;
		}
		int lastKfAt = chatConfig.get("lastKeyframeAt");
		int msgSize = req.getMessages().size();
		/// Guard: if lastKeyframeAt exceeds current message count (e.g. messages were
		/// pruned or chat was reset), reset the marker so keyframes can trigger again.
		if (lastKfAt > msgSize) {
			logger.warn("lastKeyframeAt (" + lastKfAt + ") > msgSize (" + msgSize + ") — resetting stale marker");
			lastKfAt = 0;
			try {
				chatConfig.setValue("lastKeyframeAt", 0);
				IOSystem.getActiveContext().getAccessPoint().update(user, chatConfig.copyRecord(new String[] {
					FieldNames.FIELD_ID, FieldNames.FIELD_OWNER_ID, FieldNames.FIELD_GROUP_ID, "lastKeyframeAt" }));
			} catch (Exception e) {
				logger.warn("Failed to reset lastKeyframeAt: " + e.getMessage());
			}
		}
		/// Account for intro overhead on first keyframe: system prompt (+1) and
		/// assist intro messages (pruneSkip if assist mode) aren't real conversation.
		boolean useAssist = false;
		try { useAssist = chatConfig.get("assist"); } catch (Exception e) { /* default false */ }
		int introOverhead = (useAssist ? pruneSkip : 0) + 1;
		int effectiveStart = lastKfAt > 0 ? lastKfAt : introOverhead;
		int sinceLastKF = msgSize - effectiveStart;
		logger.info("Keyframe check: keyFrameEvery=" + keyFrameEvery
			+ " msgSize=" + msgSize + " lastKeyframeAt=" + lastKfAt
			+ " effectiveStart=" + effectiveStart + " sinceLastKF=" + sinceLastKF
			+ " assist=" + useAssist);
		if (sinceLastKF >= keyFrameEvery) {
			/// Guard: skip if a previous async keyframe is still in progress (instance-level)
			if (asyncKeyframeInProgress) {
				logger.info("Skipping keyframe — async keyframe already in progress (instance)");
				return;
			}
			/// Guard: skip if another request already has a keyframe in flight for this chat
			String cfgOid = chatConfig.get(FieldNames.FIELD_OBJECT_ID);
			if (cfgOid != null) {
				Long lockTime = activeKeyframes.get(cfgOid);
				if (lockTime != null) {
					long held = System.currentTimeMillis() - lockTime;
					if (held > KEYFRAME_LOCK_TIMEOUT_MS) {
						logger.warn("Forcing expired keyframe lock for chat " + cfgOid + " (held " + held + "ms)");
						activeKeyframes.remove(cfgOid);
					} else {
						logger.info("Skipping keyframe — global keyframe already active for chat " + cfgOid + " (" + held + "ms)");
						return;
					}
				}
			}
			/// Eagerly update lastKeyframeAt BEFORE launching the async pipeline.
			/// Each HTTP request creates a new Chat instance, so the per-instance
			/// asyncKeyframeInProgress guard doesn't protect across requests.
			/// By persisting the counter now, a fast second request will see the
			/// updated value and skip the keyframe trigger.
			try {
				chatConfig.setValue("lastKeyframeAt", msgSize);
				IOSystem.getActiveContext().getAccessPoint().update(user, chatConfig.copyRecord(new String[] {
					FieldNames.FIELD_ID, FieldNames.FIELD_OWNER_ID, FieldNames.FIELD_GROUP_ID, "lastKeyframeAt" }));
			} catch (Exception e) {
				logger.warn("Failed to eagerly update lastKeyframeAt: " + e.getMessage());
			}
			/// Phase 3 (ConversationQualityPlan): skip if the segment
			/// we'd analyze is itself an echo. A faithful summary of
			/// an echo loop just produces a memory describing the loop —
			/// pollutes the pool with low-signal entries AND burns an
			/// LLM call. Gate on chatConfig.keyframeSkipEchoThreshold
			/// (default 0.7; set to 1.0 to disable the skip).
			double skipThreshold = 0.7;
			try {
				Object v = chatConfig.get("keyframeSkipEchoThreshold");
				if (v instanceof Number) skipThreshold = ((Number) v).doubleValue();
			} catch (Exception ignore) { /* default */ }
			if (skipThreshold < 1.0) {
				List<OpenAIMessage> allMsgs = req.getMessages();
				int segStart = Math.max(0, lastKfAt);
				int segEnd = Math.min(allMsgs.size(), msgSize);
				if (segEnd > segStart) {
					List<String> assistantInSegment = new ArrayList<>();
					for (int i = segStart; i < segEnd; i++) {
						OpenAIMessage m = allMsgs.get(i);
						if (assistantRole.equals(m.getRole())) {
							String c = m.getContent();
							if (c != null && !c.isEmpty()) assistantInSegment.add(c);
						}
					}
					if (assistantInSegment.size() >= 2) {
						double segEcho = ConversationQualityMetrics
							.avgPairwiseShingleJaccard(assistantInSegment, 3);
						if (segEcho > skipThreshold) {
							logger.info("Skipping keyframe — segment echo="
								+ String.format("%.3f", segEcho)
								+ " > threshold=" + skipThreshold
								+ " (no new content worth extracting)");
							/// Still advance lastKeyframeAt so we don't
							/// reconsider this same segment every turn.
							return;
						}
					}
				}
			}

			/// Defer keyframe launch: save snapshot now, launch AFTER main response completes.
			/// This prevents the keyframe LLM call from competing with the main response
			/// for LLM resources (critical for single-slot LLMs like Ollama).
			logger.info("(Deferring keyframe — will launch after main response)");
			pendingKeyframeSnapshot = new ArrayList<>(req.getMessages());
			/// Save the previous lastKeyframeAt so the keyframe only analyzes new messages
			/// since the last keyframe, not the entire conversation from the top.
			pendingKeyframeStartIdx = lastKfAt;
		}
	}

	/// MemoryKeyframeDecouplingPlan: independent memory extraction trigger.
	/// Fires every `memoryExtractionEvery` messages when `extractMemories=true`,
	/// independent of keyframeEvery. Captures a snapshot for deferred async
	/// launch (flushPendingMemory) after the main response completes — same
	/// deferral pattern as keyframes to avoid contending for LLM resources.
	/// Package-private for direct test access.
	void checkMemoryExtractionTrigger(OpenAIRequest req) {
		if (!chatMode) return;
		boolean extractMemories = memoryParams.isExtractEnabled();
		int memoryExtractionEvery = memoryParams.getExtractionEvery();

		boolean useAssist = false;
		try { useAssist = chatConfig.get("assist"); } catch (Exception e) { /* default false */ }
		int introOverhead = (useAssist ? pruneSkip : 0) + 1;

		int lastMemAt = memoryMarkerStore.get();

		int msgSize = req.getMessages().size();
		/// Stale-state guard: if lastMemoryExtractionAt exceeds current message
		/// count (messages pruned / chat reset), reset the counter.
		if (lastMemAt > msgSize) {
			logger.warn("lastMemoryExtractionAt (" + lastMemAt + ") > msgSize (" + msgSize + ") — resetting stale marker");
			if (!memoryMarkerStore.set(0)) {
				logger.warn("Failed to reset lastMemoryExtractionAt");
			}
			lastMemAt = 0;
		}

		logger.info("Memory check: extractMemories=" + extractMemories
			+ " memoryExtractionEvery=" + memoryExtractionEvery
			+ " msgSize=" + msgSize + " lastMemoryExtractionAt=" + lastMemAt
			+ " introOverhead=" + introOverhead);

		/// Config-level blockers are reported every turn (log + memoryEvent) so the UX status line
		/// reflects them; they are not "attempts", so nothing is retried and the marker is not touched.
		if (!extractMemories) {
			reportMemoryOutcome(req, MemoryDiagnostics.OUTCOME_SKIPPED, MemoryDiagnostics.EXTRACT_DISABLED,
				"There is no enabled memory.extract step in this chat's workflow");
			return;
		}
		if (memoryExtractionEvery <= 0) {
			reportMemoryOutcome(req, MemoryDiagnostics.OUTCOME_SKIPPED, MemoryDiagnostics.CADENCE_ZERO,
				"The memory.extract step's memoryExtractionEvery is 0, which disables automatic extraction");
			return;
		}
		if (!shouldExtractMemory(extractMemories, memoryExtractionEvery, msgSize, lastMemAt, introOverhead)) {
			return;
		}

		/// No character pair: memories are filed under the (system, user) pair, so there is nothing to
		/// extract into. Checked BEFORE the marker moves, so once a pair is assigned the accumulated
		/// messages are extracted rather than skipped.
		if (!MemoryDiagnostics.hasCharacterPair(chatConfig)) {
			reportMemoryOutcome(req, MemoryDiagnostics.OUTCOME_SKIPPED, MemoryDiagnostics.NO_CHARACTER_PAIR,
				"No character pair — memories are stored per system/user character pair");
			return;
		}

		/// Guard: skip if a previous async memory extraction is still running (instance).
		/// The marker has not moved yet, so the next turn re-checks naturally.
		if (asyncMemoryInProgress) {
			reportMemoryOutcome(req, MemoryDiagnostics.OUTCOME_SKIPPED, MemoryDiagnostics.REASON_ALREADY_RUNNING,
				"A memory extraction for this chat is still running; will check again next turn");
			return;
		}
		/// Guard: skip if another request already has a memory extraction in flight for this chat.
		String cfgOid = chatConfig.get(FieldNames.FIELD_OBJECT_ID);
		if (cfgOid != null) {
			Long lockTime = activeMemoryExtractions.get(cfgOid);
			if (lockTime != null) {
				long held = System.currentTimeMillis() - lockTime;
				if (held > MEMORY_LOCK_TIMEOUT_MS) {
					logger.warn("Forcing expired memory lock for chat " + cfgOid + " (held " + held + "ms)");
					activeMemoryExtractions.remove(cfgOid);
				} else {
					reportMemoryOutcome(req, MemoryDiagnostics.OUTCOME_SKIPPED, MemoryDiagnostics.REASON_ALREADY_RUNNING,
						"Another request is already extracting memories for this chat (" + held + "ms); will check again next turn");
					return;
				}
			}
		}

		/// Eagerly update lastMemoryExtractionAt BEFORE launching the async pipeline.
		/// Each HTTP request creates a new Chat instance, so the per-instance
		/// asyncMemoryInProgress guard doesn't protect across requests. If the deferred
		/// launch is skipped, flushPendingMemory rolls this back (retryOrGiveUp).
		if (!persistMemoryMarker(msgSize)) {
			logger.warn("Failed to eagerly update lastMemoryExtractionAt to " + msgSize);
		}

		/// Defer memory launch: save snapshot now, launch AFTER main response completes.
		/// Same rationale as the keyframe deferral — avoid LLM contention.
		logger.info("(Deferring memory extraction — will launch after main response)");
		pendingMemorySnapshot = new ArrayList<>(req.getMessages());
		/// Save the previous lastMemoryExtractionAt so the extraction only analyzes new
		/// messages since the last extraction, not the entire conversation from the top.
		pendingMemoryStartIdx = lastMemAt;
	}

	/// Check if interaction extraction should trigger based on message count.
	/// Captures a message snapshot for deferred async launch if threshold reached.
	private void checkInteractionTrigger(OpenAIRequest req) {
		if (!chatMode || interactionEvery <= 0) {
			return;
		}
		int lastIntAt = chatConfig.get("lastInteractionAt");
		int msgSize = req.getMessages().size();

		if (lastIntAt > msgSize) {
			logger.warn("lastInteractionAt (" + lastIntAt + ") > msgSize (" + msgSize + ") — resetting stale marker");
			lastIntAt = 0;
			try {
				chatConfig.setValue("lastInteractionAt", 0);
				IOSystem.getActiveContext().getAccessPoint().update(user, chatConfig.copyRecord(new String[] {
					FieldNames.FIELD_ID, FieldNames.FIELD_OWNER_ID, FieldNames.FIELD_GROUP_ID, "lastInteractionAt" }));
			} catch (Exception e) {
				logger.warn("Failed to reset lastInteractionAt: " + e.getMessage());
			}
		}

		boolean useAssist = false;
		try { useAssist = chatConfig.get("assist"); } catch (Exception e) { /* default false */ }
		int introOverhead = (useAssist ? pruneSkip : 0) + 1;
		int effectiveStart = lastIntAt > 0 ? lastIntAt : introOverhead;
		int sinceLastInt = msgSize - effectiveStart;

		logger.info("Interaction check: interactionEvery=" + interactionEvery
			+ " msgSize=" + msgSize + " lastInteractionAt=" + lastIntAt
			+ " effectiveStart=" + effectiveStart + " sinceLastInt=" + sinceLastInt);

		if (sinceLastInt >= interactionEvery) {
			if (asyncInteractionInProgress) {
				logger.info("Skipping interaction — async interaction already in progress (instance)");
				return;
			}
			String cfgOid = chatConfig.get(FieldNames.FIELD_OBJECT_ID);
			if (cfgOid != null) {
				Long lockTime = activeInteractions.get(cfgOid);
				if (lockTime != null) {
					long held = System.currentTimeMillis() - lockTime;
					if (held > INTERACTION_LOCK_TIMEOUT_MS) {
						logger.warn("Forcing expired interaction lock for chat " + cfgOid + " (held " + held + "ms)");
						activeInteractions.remove(cfgOid);
					} else {
						logger.info("Skipping interaction — global interaction already active for chat " + cfgOid + " (" + held + "ms)");
						return;
					}
				}
			}
			try {
				chatConfig.setValue("lastInteractionAt", msgSize);
				IOSystem.getActiveContext().getAccessPoint().update(user, chatConfig.copyRecord(new String[] {
					FieldNames.FIELD_ID, FieldNames.FIELD_OWNER_ID, FieldNames.FIELD_GROUP_ID, "lastInteractionAt" }));
			} catch (Exception e) {
				logger.warn("Failed to eagerly update lastInteractionAt: " + e.getMessage());
			}
			logger.info("(Deferring interaction extraction — will launch after main response)");
			pendingInteractionSnapshot = new ArrayList<>(req.getMessages());
		}
	}

	/// Flush a deferred keyframe: launch the async pipeline now that the main response is complete.
	/// Called from continueChat (buffer mode) and ChatListener.oncomplete (streaming mode).
	public void flushPendingKeyframe(OpenAIRequest req) {
		List<OpenAIMessage> snapshot = pendingKeyframeSnapshot;
		int startIdx = pendingKeyframeStartIdx;
		pendingKeyframeSnapshot = null;
		pendingKeyframeStartIdx = 0;
		if (snapshot == null) {
			return;
		}
		if (asyncKeyframeInProgress) {
			logger.info("Skipping deferred keyframe — async keyframe already in progress (instance)");
			return;
		}
		/// Phase 5.3 (ConversationQualityPlan): skip keyframe extraction when
		/// Ollama is under pressure. Better to lose a memory than make the
		/// next chat response wait.
		if (shouldDeferForPressure("keyframe")) return;
		/// Global per-chat CAS gate: only one keyframe in flight per chat config.
		/// putIfAbsent returns null on success (slot was empty), non-null if already taken.
		String cfgOid = chatConfig != null ? chatConfig.get(FieldNames.FIELD_OBJECT_ID) : null;
		if (cfgOid != null) {
			Long existingLock = activeKeyframes.get(cfgOid);
			if (existingLock != null) {
				long held = System.currentTimeMillis() - existingLock;
				if (held > KEYFRAME_LOCK_TIMEOUT_MS) {
					logger.warn("Forcing expired keyframe lock in flush for chat " + cfgOid + " (held " + held + "ms)");
					activeKeyframes.remove(cfgOid);
				} else {
					logger.info("Skipping deferred keyframe — global keyframe already active for chat " + cfgOid + " (" + held + "ms)");
					return;
				}
			}
			if (activeKeyframes.putIfAbsent(cfgOid, System.currentTimeMillis()) != null) {
				logger.info("Skipping deferred keyframe — lost CAS race for chat " + cfgOid);
				return;
			}
		}
		/// Phase 5.2 (ConversationQualityPlan): acquire the unified async-LLM
		/// slot last (after all type-specific gates have passed) so we don't
		/// leak the slot on inner-gate failures.
		if (!tryAcquireAsyncLLMSlot("keyframe")) {
			asyncKeyframeInProgress = false;
			if (cfgOid != null) activeKeyframes.remove(cfgOid);
			return;
		}

		logger.info("(Launching deferred keyframe — main response complete) chat=" + cfgOid);
		asyncKeyframeInProgress = true;

		if (listener != null) {
			listener.onEvalProgress(user, req, "keyframe", "Generating keyframe summary...");
		}

		final String lockKey = cfgOid;
		final int kfStartIdx = startIdx;
		CompletableFuture.runAsync(() -> {
			try {
				addKeyFrameAsync(req, snapshot, kfStartIdx);
			} catch (Exception e) {
				logger.warn("Async keyframe generation failed: " + e.getMessage(), e);
			} finally {
				asyncKeyframeInProgress = false;
				if (lockKey != null) activeKeyframes.remove(lockKey);
				releaseAsyncLLMSlot();
			}
			if (listener != null) {
				listener.onEvalProgress(user, req, "keyframeDone", "Keyframe complete");
			}
		}).exceptionally(ex -> {
			logger.error("Async keyframe CompletableFuture failed: " + ex.getMessage(), ex);
			asyncKeyframeInProgress = false;
			if (lockKey != null) activeKeyframes.remove(lockKey);
			releaseAsyncLLMSlot();
			return null;
		});
	}

	/// MemoryKeyframeDecouplingPlan: flush a deferred memory extraction.
	/// Launches the standalone memory pipeline now that the main response is
	/// complete. Independent of keyframe pipeline.
	/// Called from continueChat (buffer mode) and ChatListener.oncomplete (streaming).
	public void flushPendingMemory(OpenAIRequest req) {
		List<OpenAIMessage> snapshot = pendingMemorySnapshot;
		int startIdx = pendingMemoryStartIdx;
		pendingMemorySnapshot = null;
		pendingMemoryStartIdx = 0;
		if (snapshot == null) {
			return;
		}
		/// Every skip below happens AFTER checkMemoryExtractionTrigger advanced lastMemoryExtractionAt,
		/// so each one rolls the marker back (bounded) instead of silently losing the window.
		if (asyncMemoryInProgress) {
			retryOrGiveUp(req, startIdx, MemoryDiagnostics.REASON_ALREADY_RUNNING,
				"Memory extraction skipped — a previous extraction for this chat is still running", false);
			return;
		}
		/// Phase 5.3 (ConversationQualityPlan): defer when Ollama under pressure.
		if (shouldDeferForPressure("memory")) {
			retryOrGiveUp(req, startIdx, MemoryDiagnostics.REASON_LLM_BUSY,
				"Memory extraction skipped — the LLM is busy (" + LLMConnectionManager.getActiveLLMCallCount() + " active calls)", false);
			return;
		}

		String cfgOid = chatConfig != null ? chatConfig.get(FieldNames.FIELD_OBJECT_ID) : null;
		if (cfgOid != null) {
			Long existingLock = activeMemoryExtractions.get(cfgOid);
			if (existingLock != null) {
				long held = System.currentTimeMillis() - existingLock;
				if (held > MEMORY_LOCK_TIMEOUT_MS) {
					logger.warn("Forcing expired memory lock in flush for chat " + cfgOid + " (held " + held + "ms)");
					activeMemoryExtractions.remove(cfgOid);
				} else {
					retryOrGiveUp(req, startIdx, MemoryDiagnostics.REASON_ALREADY_RUNNING,
						"Memory extraction skipped — another request is extracting for this chat (" + held + "ms)", false);
					return;
				}
			}
			if (activeMemoryExtractions.putIfAbsent(cfgOid, System.currentTimeMillis()) != null) {
				retryOrGiveUp(req, startIdx, MemoryDiagnostics.REASON_ALREADY_RUNNING,
					"Memory extraction skipped — another request started extracting for this chat first", false);
				return;
			}
		}

		/// Phase 5.2: acquire the unified async-LLM slot last so we don't leak it
		/// on the type-specific gate failures above.
		if (!tryAcquireAsyncLLMSlot("memory")) {
			asyncMemoryInProgress = false;
			if (cfgOid != null) activeMemoryExtractions.remove(cfgOid);
			String holder = cfgOid != null ? asyncLLMSlots.currentHolder(cfgOid) : null;
			retryOrGiveUp(req, startIdx, MemoryDiagnostics.REASON_SLOT_BUSY,
				"Memory extraction skipped — another background task (" + (holder != null ? holder : "unknown") + ") holds this chat's LLM slot", false);
			return;
		}

		logger.info("(Launching deferred memory extraction — main response complete) chat=" + cfgOid);
		asyncMemoryInProgress = true;

		if (listener != null) {
			listener.onEvalProgress(user, req, "memoryExtract", "Extracting memories...");
		}

		final String lockKey = cfgOid;
		final int memStartIdx = startIdx;
		CompletableFuture.runAsync(() -> {
			try {
				extractMemoriesAsync(req, snapshot, memStartIdx);
			} catch (Exception e) {
				logger.warn("Async memory extraction failed: " + e.getMessage(), e);
				retryOrGiveUp(req, memStartIdx, MemoryDiagnostics.REASON_ERROR, "Memory extraction failed: " + e.getMessage(), true);
				if (listener != null) listener.onEvalProgress(user, req, "memoryExtractDone", "error");
			} finally {
				asyncMemoryInProgress = false;
				if (lockKey != null) activeMemoryExtractions.remove(lockKey);
				releaseAsyncLLMSlot();
			}
		}).exceptionally(ex -> {
			logger.error("Async memory CompletableFuture failed: " + ex.getMessage(), ex);
			asyncMemoryInProgress = false;
			if (lockKey != null) activeMemoryExtractions.remove(lockKey);
			releaseAsyncLLMSlot();
			return null;
		});
	}

	/// MemoryKeyframeDecouplingPlan: standalone memory extraction (no
	/// keyframe analysis call). Builds a snapshot request from the deferred
	/// snapshot and runs the multi-aspect (or V2) extraction LLM call on
	/// messages since `previousMemAt`. Persists typed memories.
	private void extractMemoriesAsync(OpenAIRequest req, List<OpenAIMessage> snapshot, int previousMemAt) {
		logger.info("extractMemoriesAsync: START — snapshot size=" + snapshot.size() + " previousMemAt=" + previousMemAt);
		BaseRecord systemChar = ChatParticipants.of(chatConfig).systemCharacter();
		BaseRecord userChar = ChatParticipants.of(chatConfig).userCharacter();
		if (systemChar == null || userChar == null) {
			/// The trigger already checks this; reaching here means the pair was removed mid-flight.
			reportMemoryOutcome(req, MemoryDiagnostics.OUTCOME_SKIPPED, MemoryDiagnostics.NO_CHARACTER_PAIR,
				"No character pair — memories are stored per system/user character pair");
			if (listener != null) listener.onEvalProgress(user, req, "memoryExtractDone", "skipped");
			return;
		}

		String cfgObjId = chatConfig.get(FieldNames.FIELD_OBJECT_ID);

		/// Build a snapshot request for analysis (avoids concurrent modification).
		OpenAIRequest snapshotReq = new OpenAIRequest();
		snapshotReq.setModel(req.getModel());
		snapshotReq.setMessages(new ArrayList<>(snapshot));
		applyChatOptions(snapshotReq);

		/// Phase 5.3 echo gate: skip the extraction if the segment is itself
		/// an echo. Uses the INDEPENDENT memorySkipEchoThreshold so memory
		/// can be tuned separately from keyframe.
		double memSkipThreshold = memoryParams.getDouble(ChatMemoryParams.P_SKIP_ECHO);
		if (memSkipThreshold < 1.0) {
			try {
				List<String> assistantContent = new ArrayList<>();
				int start = previousMemAt > 0 ? previousMemAt : 0;
				List<OpenAIMessage> msgs = snapshotReq.getMessages();
				for (int i = start; i < msgs.size(); i++) {
					OpenAIMessage m = msgs.get(i);
					if (assistantRole.equals(m.getRole())) {
						String c = m.getContent();
						if (c != null && !c.isEmpty()) assistantContent.add(c);
					}
				}
				if (assistantContent.size() >= 2) {
					double segEcho = ConversationQualityMetrics
						.avgPairwiseShingleJaccard(assistantContent, 3);
					if (segEcho > memSkipThreshold) {
						clearMemoryRetries();
						reportMemoryOutcome(req, MemoryDiagnostics.OUTCOME_SKIPPED, MemoryDiagnostics.REASON_ECHO,
							String.format("The assistant's replies in this segment repeat each other (echo %.2f > Memory Skip-on-Echo %.2f), so nothing new was extracted", segEcho, memSkipThreshold));
						if (listener != null) listener.onEvalProgress(user, req, "memoryExtractDone", "skipped");
						return;
					}
				}
			} catch (Exception e) {
				logger.warn("Memory echo gate check failed (continuing): " + e.getMessage());
			}
		}

		if (listener != null) {
			listener.onEvalProgress(user, req, "memoryExtract", "Extracting memories...");
		}

		analyzeTimeoutOverride.set(analyzeTimeout);
		memoryExtractionFailure.remove();
		try {
			List<BaseRecord> memories = extractMemoriesFromRange(snapshotReq, cfgObjId,
				systemChar, userChar, previousMemAt > 0 ? previousMemAt : 1,
				snapshotReq.getMessages().size());
			String[] failure = memoryExtractionFailure.get();
			if (failure != null && memories.isEmpty()) {
				if (MemoryDiagnostics.PROMPT_NOT_FOUND.equals(failure[0])) {
					/// Deterministic: retrying cannot help until the config changes.
					clearMemoryRetries();
					reportMemoryOutcome(req, MemoryDiagnostics.OUTCOME_FAILED, failure[0], failure[1]);
				} else {
					retryOrGiveUp(req, previousMemAt, failure[0], failure[1], true);
				}
				if (listener != null) listener.onEvalProgress(user, req, "memoryExtractDone", "error");
				return;
			}
			clearMemoryRetries();
			String countMsg = memories.size() + " memories extracted";
			reportMemoryOutcome(req, MemoryDiagnostics.OUTCOME_EXTRACTED, memories.isEmpty() ? "NONE" : "OK",
				memories.isEmpty() ? "The extraction ran but the LLM found nothing new worth remembering in these messages" : countMsg);
			if (listener != null) {
				listener.onEvalProgress(user, req, "memoryExtractDone", countMsg);
			}
		} catch (Exception e) {
			logger.warn("Memory extraction failed: " + e.getMessage(), e);
			retryOrGiveUp(req, previousMemAt, MemoryDiagnostics.REASON_ERROR, "Memory extraction failed: " + e.getMessage(), true);
			if (listener != null) {
				listener.onEvalProgress(user, req, "memoryExtractDone", "error");
			}
		} finally {
			analyzeTimeoutOverride.remove();
			memoryExtractionFailure.remove();
		}
	}

	/// Flush a deferred interaction extraction: launch the async pipeline now that
	/// the main response is complete. Independent of keyframe pipeline.
	/// Called from continueChat (buffer mode) and ChatListener.oncomplete (streaming mode).
	public void flushPendingInteraction(OpenAIRequest req) {
		List<OpenAIMessage> snapshot = pendingInteractionSnapshot;
		pendingInteractionSnapshot = null;
		if (snapshot == null) {
			return;
		}
		if (asyncInteractionInProgress) {
			logger.info("Skipping deferred interaction — async interaction already in progress (instance)");
			return;
		}
		/// Phase 5.3 (ConversationQualityPlan): defer interaction extraction
		/// when Ollama is under pressure.
		if (shouldDeferForPressure("interaction")) return;
		String cfgOid = chatConfig != null ? chatConfig.get(FieldNames.FIELD_OBJECT_ID) : null;
		if (cfgOid != null) {
			Long existingLock = activeInteractions.get(cfgOid);
			if (existingLock != null) {
				long held = System.currentTimeMillis() - existingLock;
				if (held > INTERACTION_LOCK_TIMEOUT_MS) {
					logger.warn("Forcing expired interaction lock in flush for chat " + cfgOid + " (held " + held + "ms)");
					activeInteractions.remove(cfgOid);
				} else {
					logger.info("Skipping deferred interaction — global interaction already active for chat " + cfgOid + " (" + held + "ms)");
					return;
				}
			}
			if (activeInteractions.putIfAbsent(cfgOid, System.currentTimeMillis()) != null) {
				logger.info("Skipping deferred interaction — lost CAS race for chat " + cfgOid);
				return;
			}
		}
		/// Phase 5.2 (ConversationQualityPlan): acquire unified async-LLM slot.
		if (!tryAcquireAsyncLLMSlot("interaction")) {
			asyncInteractionInProgress = false;
			if (cfgOid != null) activeInteractions.remove(cfgOid);
			return;
		}

		logger.info("(Launching deferred interaction extraction — main response complete) chat=" + cfgOid);
		asyncInteractionInProgress = true;

		if (listener != null) {
			listener.onEvalProgress(user, req, "interaction", "Extracting interaction...");
		}

		final String lockKey = cfgOid;
		CompletableFuture.runAsync(() -> {
			try {
				extractInteractionAsync(req, snapshot);
			} catch (Exception e) {
				logger.warn("Async interaction extraction failed: " + e.getMessage(), e);
			} finally {
				asyncInteractionInProgress = false;
				if (lockKey != null) activeInteractions.remove(lockKey);
				releaseAsyncLLMSlot();
			}
		}).exceptionally(ex -> {
			logger.error("Async interaction CompletableFuture failed: " + ex.getMessage(), ex);
			asyncInteractionInProgress = false;
			if (lockKey != null) activeInteractions.remove(lockKey);
			releaseAsyncLLMSlot();
			return null;
		});
	}

	/// Standalone async interaction extraction pipeline.
	/// Runs on a background thread. Calls InteractionExtractor, links memories if available,
	/// adds to chat event, and emits chirp.
	private void extractInteractionAsync(OpenAIRequest req, List<OpenAIMessage> snapshot) {
		logger.info("extractInteractionAsync: START — snapshot size=" + snapshot.size());
		BaseRecord systemChar = ChatParticipants.of(chatConfig).systemCharacter();
		BaseRecord userChar = ChatParticipants.of(chatConfig).userCharacter();
		if (systemChar == null || userChar == null) {
			logger.warn("extractInteractionAsync: systemCharacter or userCharacter is null — aborting");
			return;
		}

		String cfgObjId = chatConfig.get(FieldNames.FIELD_OBJECT_ID);

		OpenAIRequest snapshotReq = new OpenAIRequest();
		snapshotReq.setModel(req.getModel());
		snapshotReq.setMessages(new ArrayList<>(snapshot));

		LLMConnectionManager.setCurrentCallLabel("interaction");
		try {
			BaseRecord interaction = InteractionExtractor.extractInteraction(
				user, chatConfig, systemChar, userChar, snapshotReq.getMessages(), cfgObjId);
			if (interaction != null) {
				// Best-effort: link recently-extracted unlinked memories for this conversation
				List<BaseRecord> recentMemories = findRecentUnlinkedMemories(cfgObjId);
				if (recentMemories != null && !recentMemories.isEmpty()) {
					InteractionExtractor.linkMemoriesToInteraction(recentMemories, interaction);
				}

				ChatEventUtil.addInteractionToEvent(user, chatRequestObjectId, interaction);

				if (listener != null) {
					String chirp = InteractionExtractor.buildInteractionChirp(interaction);
					listener.onInteractionEvent(user, req, chirp);
				}
			}
			if (listener != null) {
				listener.onEvalProgress(user, req, "interactionDone",
					interaction != null ? "complete" : "no interaction");
			}
		} catch (Exception e) {
			logger.warn("Interaction extraction failed: " + e.getMessage());
			if (listener != null) {
				listener.onEvalProgress(user, req, "interactionDone", "error");
			}
		} finally {
			LLMConnectionManager.clearCurrentCallLabel();
		}
	}

	/// Find memories recently extracted for this conversation that have no interaction link yet.
	/// Queries by conversationId and filters for null interactionModel in-memory.
	private List<BaseRecord> findRecentUnlinkedMemories(String conversationId) {
		if (conversationId == null) return new ArrayList<>();
		try {
			Query q = QueryUtil.createQuery("tool.memory", "conversationId", conversationId);
			q.field(FieldNames.FIELD_ORGANIZATION_ID, user.get(FieldNames.FIELD_ORGANIZATION_ID));
			q.setRequestRange(0, 20);
			BaseRecord[] results = IOSystem.getActiveContext().getSearch().findRecords(q);
			if (results == null || results.length == 0) return new ArrayList<>();

			List<BaseRecord> unlinked = new ArrayList<>();
			for (BaseRecord mem : results) {
				String intModel = mem.get("interactionModel");
				if (intModel == null || intModel.isEmpty()) {
					unlinked.add(mem);
				}
			}
			if (!unlinked.isEmpty()) {
				logger.info("findRecentUnlinkedMemories: found " + unlinked.size() + " unlinked memories for conversation " + conversationId);
			}
			return unlinked;
		} catch (Exception e) {
			logger.warn("findRecentUnlinkedMemories: query failed: " + e.getMessage());
			return new ArrayList<>();
		}
	}

	/// OI-14: MCP-only reminder detection.
	/// Keyframe detection removed (OI-98) — keyframes are now memory-only.

	/// Check if an exception (or its cause chain) indicates a deliberate cancellation/abort.
	/// Used to downgrade logging from ERROR to INFO when stopAllStreams() terminates active requests.
	private static boolean isCancellationCause(Throwable t) {
		Throwable cur = t;
		while (cur != null) {
			if (cur instanceof java.util.concurrent.CancellationException) return true;
			String msg = cur.getMessage();
			if (msg != null && (msg.contains("closed") || msg.contains("cancelled") || msg.contains("selector manager closed"))) return true;
			cur = cur.getCause();
		}
		return false;
	}

	private static boolean isMcpReminder(String content) {
		return content != null && content.contains("<mcp:context") && content.contains("/reminder/");
	}

	/// Count messages backwards from the end to the last MCP block matching the given URI fragment.
	/// Replaces the old countBackTo() which checked both old text and MCP formats.
	private int countBackToMcp(OpenAIRequest req, String uriFragment) {
		int idx = getMessageOffset(req);
		int eidx = req.getMessages().size() - 1;
		int qual = 0;
		for (int i = eidx; i >= idx; i--) {
			OpenAIMessage imsg = req.getMessages().get(i);
			if(systemRole.equals(imsg.getRole())) {
				continue;
			}
			if(imsg.getContent() == null) continue;
			if(imsg.getContent().contains("<mcp:context") && imsg.getContent().contains(uriFragment)) {
				break;
			}
			qual++;
		}
		return qual;
	}
	
	public OpenAIMessage newMessage(OpenAIRequest req, String message) {
		return newMessage(req, message, userRole);
	}

	public OpenAIMessage newMessage(OpenAIRequest req, String message, String role) {
		OpenAIMessage msg = new OpenAIMessage();
		msg.setRole(role);
		StringBuilder msgBuff = new StringBuilder();
		msgBuff.append(message);
		if (chatConfig != null && role.equals(userRole)) {
			ESRBEnumType rating = chatConfig.getEnum("rating");
			boolean useAssist = chatConfig.get("assist");
			int qual = countBackToMcp(req, "/reminder/");

			if (useAssist && promptConfig != null && qual >= remind && remind > 0) {
				boolean assistantReminderInjected = false;
				if (req.getMessages().size() > 0) {
					OpenAIMessage amsg = req.getMessages().get(req.getMessages().size() - 1);
					if (amsg.getRole().equals(assistantRole)) {
						OpenAIMessage anmsg = new OpenAIMessage();
						List<String> arem = promptConfig.get("assistantReminder");
						String rem = arem.stream().collect(Collectors.joining(System.lineSeparator()));
						if (chatConfig != null) {
							rem = PromptUtil.getChatPromptTemplate(promptConfig, chatConfig, rem, false);
						}
						if(rem.length() > 0) {
							anmsg.setRole(assistantRole);
							anmsg.setContent(rem);
							req.addMessage(anmsg);
							assistantReminderInjected = true;
						}
					}
				}

				/// Inject the user reminder as MCP block
				List<String> urem = promptConfig.get("userReminder");
				String rem = urem.stream().collect(Collectors.joining(System.lineSeparator()));
				if (chatConfig != null) {
					rem = PromptUtil.getChatPromptTemplate(promptConfig, chatConfig, rem, false);
				}

				/// IMPORTANT: Always emit the MCP marker when the reminder trip
				/// fires — even if the userReminder text rendered to empty (the
				/// default template references ${episodeReminder}/${nlpReminder}
				/// which are empty when no episode/NLP is active). Without the
				/// marker on the user message, countBackToMcp can never detect
				/// the trip, qual keeps growing past `remind` every turn, and
				/// the assistantReminder injection repeats every message.
				boolean userReminderHasText = rem.length() > 0;
				if (userReminderHasText || assistantReminderInjected) {
					String cfgObjId = chatConfig.get(FieldNames.FIELD_OBJECT_ID);
					McpContextBuilder remBuilder = new McpContextBuilder();
					List<Map<String, String>> items = userReminderHasText
						? List.of(Map.of("key", "user-reminder", "value", rem))
						: List.<Map<String, String>>of();
					remBuilder.addReminder(
						"am7://reminder/" + (cfgObjId != null ? cfgObjId : "default"),
						items
					);
					msgBuff.append(System.lineSeparator() + remBuilder.build());
				}
			}
		}
		msg.setContent(msgBuff.toString());

		if (chatConfig != null) {
			pruneCount(req, messageTrim);
		}

		req.addMessage(msg);

		return msg;
	}

	/// Phase 7: Always-stream from LLM. The stream flag controls whether chunks
	/// are forwarded to the client listener or buffered internally.
	/// When stream=false, this method blocks until the response is complete and returns it.
	/// When stream=true, chunks are forwarded via the listener and the method returns null (async).
	public OpenAIResponse chat(OpenAIRequest req) {
		if (req == null) {
			logger.warn("[DIAG] chat() called with null req");
			return null;
		}

		try {
			return chatInternal(req);
		} catch (Exception e) {
			logger.error("[DIAG] chat() UNCAUGHT EXCEPTION: " + e.getClass().getName() + ": " + e.getMessage(), e);
			return null;
		}
	}

	/// The Tier B tracing wire-BODY prune decision, extracted so it can be asserted directly against
	/// PRODUCTION code instead of a copy.
	///
	/// WHY IT IS A METHOD: while this logic was inline in chatInternal, the only unit coverage of it
	/// was a hand-written reimplementation in the test, which had ALREADY gone stale once — it
	/// mirrored the old dialect-only gate and silently omitted the Guardrail 3 opaqueness half. A
	/// copy that can drift is not coverage: deleting the TracingIdValidator call below, or widening
	/// its dialect test, would have left the suite green. Package-visible on purpose; the test
	/// reaches it reflectively, the same idiom it uses for buildTracingHeaders.
	///
	///  - `session_id` is pruned from the wire body for EVERY dialect. It is not a valid
	///    OpenAI/Azure parameter; correlation rides the x-langfuse-session-id header instead.
	///  - `user` IS a standard OpenAI parameter and LiteLLM maps the BODY value onto Langfuse
	///    trace.userId, so it is kept ONLY when BOTH (a) the dialect is OPENAI_COMPAT — the
	///    pre-existing leakage gate, so Azure and native Ollama never see it — AND (b) the value is
	///    opaque (Guardrail 3). The header alone is not sufficient: suppressing only the header would
	///    still let a human identifier reach the trace store through the body.
	///
	/// DROP + WARN, never reject: a tracing field must not be able to fail a chat, and a reject path
	/// would hand any client that can write openai.openaiRequest.user through the generic
	/// /rest/model routes a way to break every chat.
	List<String> buildTracingIgnoreFields(OpenAIRequest req) {
		List<String> out = new ArrayList<>();
		out.add("session_id");
		boolean keepUser = (serviceType == LLMServiceEnumType.OPENAI_COMPAT
			&& req != null
			&& req.hasField("user")
			&& TracingIdValidator.opaqueOrNull("user", (String) req.get("user")) != null);
		if (!keepUser) {
			out.add("user");
		}
		return out;
	}

	private OpenAIResponse chatInternal(OpenAIRequest req) {
		/// Reset mid-stream policy tracking for this request
		lastMidStreamCheckLength = 0;
		midStreamViolation = null;
		thinkBlockOpen = false;
		/// This call's finish_reason only — never a stale one from earlier work on a pooled thread.
		LAST_CALL_FINISH_REASON.remove();

		List<String> ignoreFields = new ArrayList<>(ChatUtil.IGNORE_FIELDS);
		String tokField = ChatUtil.getMaxTokenField(chatConfig, serviceType);
		List<String> tokenFieldPrunes = new ArrayList<>(Arrays.asList("num_ctx", "max_tokens", "max_completion_tokens"));
		tokenFieldPrunes.remove(tokField);
		/// KI-72 (fourth re-key site): on an OLLAMA UPSTREAM, `num_ctx` is an Ollama extension in its
		/// own right — the context window — and NOT merely whichever field happens to carry the token
		/// cap. `tokField` is dialect-derived and resolves to "max_tokens" on OPENAI_COMPAT, so
		/// without this line "num_ctx" lands in the prune list and getPrunedRequest strips the value
		/// that ChatUtil.applyOllamaUpstreamOptions just set — leaving the model to run at whatever
		/// the proxy or server defaults to, which is the original KI-72 symptom surviving on the wire.
		/// Measured: the captured body carried eight of the nine extensions and no num_ctx, and a live
		/// proxied call reported /api/ps context_length=40960 (the LiteLLM pin) instead of AM7's value.
		///
		/// Native OLLAMA is unaffected — tokField is already "num_ctx" there, so the remove() above
		/// has already taken it out. An Azure-fronting OPENAI_COMPAT connection keeps upstream
		/// UNKNOWN and still prunes num_ctx, which is the KI-72 prohibition: that dialect also fronts
		/// Azure, which rejects the parameter.
		///
		/// ALSO RE-KEYED ONTO THE UPSTREAM, in a later pass (site 5 of the KI-72 family):
		///  - ChatUtil.supportsSamplingParams, whose short-circuit now tests the UPSTREAM rather than
		///    `service == OLLAMA`. It gates the temperature/top_p/frequency_penalty prune a few lines
		///    below, so while it was dialect-keyed a PROXIED Ollama model whose tag starts with "o"
		///    (olmo, openchat, orca-mini) or "gpt-5" had those three parameters stripped by the
		///    gpt-5/o-series REASONING-MODEL heuristic and ran at the server defaults. The call below
		///    passes getUpstream(); the two-arg overload still infers from the dialect, so callers
		///    that hold no upstream are unchanged. TestUpstreamWireEmission caseH1/caseH2.
		///
		/// DELIBERATELY NOT RE-KEYED (seen, considered, left — do not "complete" these):
		///  - getMaxTokenField and the tokValue line: they genuinely decide the wire token-field NAME
		///    from the dialect and are correct. Only this prune changes.
		///
		/// The native-Ollama `max_tokens` prune (KI-72 follow-up, 2026-10-07): on a native OLLAMA
		/// dialect tokField IS "num_ctx", so "max_tokens" used to stay in the prune list and defeat
		/// applyOllamaUpstreamOptions' max_tokens set — the user-configured output cap never reached
		/// Ollama and generation ran unbounded (num_predict -1). It now stays on the native wire COPY
		/// and ChatUtil.nestNativeOllamaOptions renames it to options.num_predict, which is the same
		/// translation LiteLLM performs on the proxied path. max_completion_tokens is still pruned.
		if (getUpstream() == ConnectionUpstreamEnumType.OLLAMA) {
			tokenFieldPrunes.remove("num_ctx");
		}
		if (serviceType == LLMServiceEnumType.OLLAMA) {
			tokenFieldPrunes.remove("max_tokens");
		}
		ignoreFields.addAll(tokenFieldPrunes);

		String penField = ChatUtil.getPresencePenaltyField(chatConfig);
		ignoreFields.addAll(Arrays.asList(new String[] {"presence_penalty"}).stream().filter(f -> !f.equals(penField)).collect(Collectors.toList()));

		/// gpt-5 and o-series reasoning models reject non-default sampling params
		/// (temperature/top_p/frequency_penalty) with HTTP 400 "unsupported_value".
		/// Strip them from the wire request only — the persisted request/chatOptions
		/// are left intact. Mirrors the gpt-5 handling in getMaxTokenField /
		/// getPresencePenaltyField.
		if (!ChatUtil.supportsSamplingParams(chatConfig, serviceType, getUpstream())) {
			ignoreFields.addAll(Arrays.asList("temperature", "top_p", "frequency_penalty"));
		}

		/// PROXIED Ollama (OPENAI_COMPAT dialect + upstream OLLAMA), 2026-10-07: do NOT emit
		/// frequency_penalty / presence_penalty. LiteLLM's ollama_chat provider does not pass them
		/// through as the OpenAI penalties Ollama also understands; it MAPS frequency_penalty onto
		/// Ollama's options.repeat_penalty — so AM7's default frequency_penalty 0.0 arrived as
		/// repeat_penalty 0.0 (reward repetition) and the model fell into `<think>` loops (measured
		/// 2026-10-02; see memory "project-litellm-ollama-param-hijack"). Ollama's own penalty is
		/// repeat_penalty, which applyOllamaUpstreamOptions now always emits explicitly for an Ollama
		/// upstream, so the proxy has nothing left to derive. The NATIVE path is untouched: /api/chat
		/// reads frequency_penalty / presence_penalty inside `options` as genuine, independent
		/// penalties, and nestNativeOllamaOptions relocates them there. Keyed on BOTH axes because the
		/// hijack is a property of the proxy translating for an Ollama upstream — an Azure model behind
		/// the same OPENAI_COMPAT endpoint keeps its OpenAI penalties. TestUpstreamWireEmission caseH1.
		if (serviceType == LLMServiceEnumType.OPENAI_COMPAT && getUpstream() == ConnectionUpstreamEnumType.OLLAMA) {
			ignoreFields.addAll(Arrays.asList("frequency_penalty", "presence_penalty"));
		}

		/// Defect #1: olio.llm.openai.openaiRequest declares `think` with default false, and
		/// getPrunedRequest -> toFullString serializes it onto the wire. Azure/OpenAI reject any
		/// unknown parameter ("Unknown parameter: 'think'") and non-thinking Ollama models reject
		/// `think` in ANY form. `think` is an Ollama-only extension, so prune it from the wire
		/// request unless the caller EXPLICITLY populated it (req.hasField, not just the schema
		/// default) on an OLLAMA request — true to request thinking, or false to force it off on a
		/// hybrid reasoning model (e.g. qwen3) that otherwise defaults to thinking-on. A caller that
		/// never touches the field gets the old safe-omit behavior.
		///
		/// KI-72: keyed on the upstream MODEL-SERVER FAMILY, not the wire dialect. `think` is an
		/// Ollama extension, so what matters is whether Ollama is running the model - not which door
		/// we knocked on. Keyed on the dialect, a chatConfig that deliberately set think:false got
		/// thinking back ON the moment it was repointed at a LiteLLM proxy (confirmed live: a
		/// max_tokens:20 proxied request returned pure reasoning_content with finish_reason "length"
		/// and empty content).
		///
		/// CORRECTION (measured 2026-09-15, off a socket capture): the claim previously made here —
		/// that the req.hasField() half "does the real work of not emitting a schema-default `think`"
		/// — is FALSE for any request built by new OpenAIRequest(). openaiRequestModel.json declares
		/// `think` with "default": false and the constructor materialises it into the fieldMap, while
		/// BaseRecord.hasField is just fieldMap.containsKey(name) — so hasField("think") is already
		/// true for a request nobody touched, and on an Ollama upstream `think:false` rides the wire
		/// whether or not a caller set it. The hasField half only bit a request DESERIALIZED without
		/// the field (e.g. a resumed session), and there it made the wire depend on which code path
		/// built the request. Recorded because a comment asserting an effect the code does not produce
		/// is what let the num_ctx prune go unnoticed; it also made a first PageIndexUtil test pass
		/// against unfixed code.
		///
		/// 2026-10-07: the hasField half is REMOVED so emission is deterministic on the upstream axis
		/// alone. Upstream OLLAMA (native or proxied) always sends `think` with an explicit boolean —
		/// ChatUtil.applyOllamaUpstreamOptions writes the chatOptions value (false by default) on every
		/// request it builds, and for a request that reaches here WITHOUT the field (a session
		/// deserialized from JSON only carries the keys that were in the JSON — RecordDeserializer does
		/// not materialise schema defaults, and neither does getPrunedRequest's re-import) the wire copy
		/// is given an explicit think:false below, so "false is sent as false" on every path. Any other
		/// upstream never sees the key. TestUpstreamWireEmission caseL1 / caseL2.
		boolean keepThink = (getUpstream() == ConnectionUpstreamEnumType.OLLAMA);
		if(!keepThink) {
			ignoreFields.add("think");
		}

		/// `typical_p` is no longer a field of olio.llm.chatOptions or olio.llm.openai.openaiRequest (removed
		/// 2026-12-30: Ollama removed the parameter and no other upstream accepts it), so no request can carry it.

		/// `options` (olio.llm.request, a nested olio.llm.chatOptions) is the NATIVE Ollama /api/chat
		/// sub-object and nothing else on any wire. It is keyed on the DIALECT, not the upstream: an
		/// OPENAI_COMPAT body has no `options` member regardless of what runs the model — LiteLLM builds
		/// Ollama's `options` itself from the recognised top-level params, and Azure/OpenAI reject the
		/// key outright. Measured 2026-09-24: PictureBookUtil's extraction path sets `options` (to carry
		/// think:false) on every request, and against azure/gpt-5.6-terra through LiteLLM the whole
		/// call failed HTTP 400 "Unknown parameter: 'options'". newRequest() never sets the field, so
		/// plain chat was unaffected and only the PictureBook path broke. Native OLLAMA keeps it as-is.
		if (serviceType != LLMServiceEnumType.OLLAMA) {
			ignoreFields.add("options");
		}

		/// Tier B (LiteLLM/Langfuse) tracing — leakage gate (Guardrail 2).
		/// The tracing fields have two different wire destinations, proven by live AM7 ->
		/// LiteLLM -> Azure round-trip:
		///  - `session_id` is NOT a valid OpenAI/Azure chat-completion parameter. LiteLLM forwards the
		///    request body verbatim to Azure (or drops it, depending on drop_params) — either way it is
		///    never consumed as Langfuse metadata from the body, and an un-dropped one makes Azure 400
		///    ("Unknown parameter: 'session_id'"). Correlation rides the x-langfuse-session-id HEADER
		///    instead (see buildTracingHeaders), which THIS LiteLLM promotes to the Langfuse
		///    trace.sessionId. So prune session_id from the wire BODY for EVERY dialect, including
		///    OPENAI_COMPAT. Pruning operates on the wireReq COPY that getPrunedRequest returns and does
		///    NOT clear the value on `req`, so the header hook still reads
		///    req.get("session_id")/req.get("user").
		///  - `user` IS a standard OpenAI chat parameter: Azure accepts it and LiteLLM maps it to the
		///    Langfuse trace.userId. Keep it in the body, but ONLY for the OPENAI_COMPAT dialect
		///    (LiteLLM); for OLLAMA (native) and Azure OPENAI prune it. The negative case is the
		///    guardrail — these fields have no default, so an unset field is already absent, but a caller
		///    that set one still must not leak it into a body that would reject it.
		///
		/// P3-2 (empirically settled 2026-09-03 against the live LiteLLM+Langfuse stack): a `metadata`
		/// request field was REMOVED here, not emitted. The ONLY form Langfuse consumes as real
		/// metadata is a structured JSON OBJECT in the request body (recognized keys — trace_name,
		/// session_id, tags — are promoted to first-class trace fields and arbitrary custom keys are
		/// preserved in the metadata blob; drop_params keeps Azure from 400ing). A plain STRING body
		/// value (what a string-typed field would emit) is silently dropped and lands nowhere; an
		/// x-langfuse-metadata HEADER is not honored as structured metadata (only an incidental
		/// raw-header echo). The former field was string-typed, so shipping it would have been dead
		/// schema — hence removed from the model and from this prune. The follow-up landed 2026-10-07
		/// (Tier B4 completion): the structured object is injected into the SERIALIZED body below
		/// (buildTracingMetadata + ChatUtil.injectTracingMetadata), OPENAI_COMPAT only, with no model
		/// field involved.
		/// Mirrors the `think` gate above.
		ignoreFields.addAll(buildTracingIgnoreFields(req));

		boolean forwardToClient = (boolean) req.get("stream");
		logger.info("[DIAG] chatInternal() entered: streamMode=" + streamMode + " forwardToClient=" + forwardToClient
			+ " model=" + req.getModel() + " msgCount=" + (req.getMessages() != null ? req.getMessages().size() : 0));

		/// Always set stream=true on the wire request so the LLM always streams
		OpenAIRequest wireReq = ChatUtil.getPrunedRequest(req, ignoreFields);
		wireReq.setStream(true);
		/// Deterministic `think` on an Ollama upstream (see the keepThink note above): a request that
		/// arrived without the field still sends an explicit false. Wire copy only; `req` is untouched.
		if (keepThink && !wireReq.hasField("think")) {
			try { wireReq.set("think", false); } catch (Exception e) { logger.warn("Could not set explicit think:false on the wire request: " + e.getMessage()); }
		}
		/// Phase 1 (ConversationQualityPlan): if the last few assistant
		/// responses are too similar to each other, inject a one-shot
		/// system-level steering message into THIS turn's wire request
		/// (not persisted to the session). Also optionally bump
		/// temperature for this turn only. Detection uses pure local
		/// string math via ConversationQualityMetrics — no LLM cost.
		maybeInjectEchoSteering(wireReq);
		/// Memories recalled for the latest user message: a system note just before it, wire copy only.
		if (req == recallNoteRequest && pendingRecallNote != null && !pendingRecallNote.isEmpty()) {
			List<OpenAIMessage> wm = wireReq.getMessages();
			int at = insertBeforeLastUser(wm, systemRole, pendingRecallNote);
			if (at >= 0) {
				wireReq.setMessages(wm);
				logger.info("[MEM-RECALL] note injected at wire index " + at + " (" + pendingRecallNote.length() + " chars; stored session unchanged)");
			}
		}
		/// One-shot: the note was built for this turn's user message only.
		if (req == recallNoteRequest) {
			recallNoteRequest = null;
			pendingRecallNote = null;
		}
		/// Third-party character references (@[Name](objectId)): names in place of tokens and a "Referenced
		/// characters" block on the system message. Wire copy only — stored history keeps the tokens. Covers chat
		/// turns and every utility call (memory extraction, keyframes, summaries) that goes through here.
		int charRefs = ChatCharacterRefUtil.applyToWire(user, wireReq, systemRole);
		if (charRefs > 0) {
			logger.info("[CHAR-REF] " + charRefs + " referenced character(s) described on the wire (stored session unchanged)");
		}
		/// Floating wardrobe results: "this is happening to you now" for the assistant; none of the user's.
		/// Wire copy only — the stored session keeps the pending blocks until takeWardrobePending moves them.
		List<BaseRecord> wireMsgs = wireReq.get("messages");
		if (wireMsgs != null) {
			for (BaseRecord wm : wireMsgs) {
				String wc = wm.get("content");
				if (ChatWardrobeTokenUtil.hasPending(wc)) {
					wm.setValue("content", ChatWardrobeTokenUtil.filterPendingForWire(wc, "assistant"));
				}
			}
			int[] strip = stripHistoricalReasoning(wireMsgs);
			if (strip[0] > 0) {
				logger.info("[THINK-STRIP] removed " + strip[1] + " chars of prior reasoning from " + strip[0]
					+ " assistant history message(s) on the wire (stored session unchanged)");
			}
		}
		String ser = JSONUtil.exportObject(wireReq, RecordSerializerConfig.getHiddenForeignUnfilteredModule());
		/// Native Ollama ignores sampling/context params outside `options` — see
		/// ChatUtil.nestNativeOllamaOptions. Must run after maybeInjectEchoSteering.
		if (serviceType == LLMServiceEnumType.OLLAMA) {
			ser = ChatUtil.nestNativeOllamaOptions(ser);
		}
		/// Tier B4 completion (2026-10-07): structured Langfuse `metadata` OBJECT on the wire body,
		/// OPENAI_COMPAT only (Guardrail 2). Built from the same opaque-validated values as the
		/// headers (Guardrail 3) and injected into the serialized JSON rather than carried as a model
		/// field, because (P3-2 above) only a JSON object is consumed as metadata and the request model
		/// has no object-typed field for it — a string field would be dead schema. Returns `ser`
		/// unchanged when there is nothing to emit, so a request with no tracing fields is byte-identical.
		if (serviceType == LLMServiceEnumType.OPENAI_COMPAT) {
			ser = ChatUtil.injectTracingMetadata(ser, buildTracingMetadata(req));
		}

		String serviceUrl = getServiceUrl(req);
		/// Track (server, model) usage for every request whose model-server family is Ollama, chat
		/// or not, so non-chat callers (PictureBook, summarization, ISO 42001 bias trials) can later
		/// flush idle models before GPU-heavy work via OllamaModelUtil.unloadAll(). Live chat never
		/// calls unloadAll() itself, but recording here is unconditional — the registry should
		/// always reflect reality regardless of who loaded a given model. Record the bare server
		/// base URL (getServerUrl()), NOT serviceUrl — serviceUrl already has "/api/chat" (or
		/// "/api/generate") appended, and unloadAll() appends its own "/api/generate" suffix.
		///
		/// KI-72 follow-up (2026-10-07): BOTH axes are passed. OllamaModelUtil keys its registry on
		/// them — dialect OLLAMA is a native server unloadAll() can POST to; dialect OPENAI_COMPAT
		/// with upstream OLLAMA (LiteLLM) is recorded as PROXIED and unloadAll() SKIPS it with a WARN
		/// (or routes to a direct URL registered via OllamaModelUtil.registerDirectUrl) instead of
		/// POSTing /api/generate at the proxy, which does not serve that route. This closes the
		/// former "ACCEPTED GAP" where proxied loads were simply invisible to the registry; the
		/// remaining gap is that nothing in AM7 populates registerDirectUrl yet (needs a
		/// per-connection value — see the item 11 DECISION in the LLM lane report).
		OllamaModelUtil.recordUsage(getServerUrl(), req.getModel(), serviceType, getUpstream());
		if (!forwardToClient) {
			logger.info("[DIAG] chat() buffer mode: url=" + serviceUrl + " model=" + req.getModel()
				+ " serLength=" + (ser != null ? ser.length() : "null")
				+ " authToken=" + (authorizationToken != null ? "present(" + authorizationToken.length() + ")" : "null"));
		}

		OpenAIResponse aresp = new OpenAIResponse();
		CountDownLatch latch = forwardToClient ? null : new CountDownLatch(1);
		final OpenAIResponse[] bufferResult = new OpenAIResponse[] { null };
		final String[] bufferError = new String[] { null };
		final boolean[] errorHandled = new boolean[] { false };
		/// Shape A give-up marker: the stage completed EXCEPTIONALLY with a timeout, so the latch is
		/// counted down and latch.await() returns true — meaning the `if (!latch.await(...))` abort
		/// below is skipped entirely. Set here so the bufferError branch can abort instead. Typed
		/// detection, not a string match on errMsg.
		final boolean[] bufferTimedOut = new boolean[] { false };
		final boolean[] bufferUnreachable = new boolean[] { false };
		/// Mid-reply stall markers (see LAST_CALL_STALLED). idleFired: the idle watchdog closed the
		/// body. sawTerminator: the stream delivered its own end marker. stoppedByListener: a user
		/// stop ended it, which is neither. Content received before the stall is counted so the
		/// reason can say how far the reply got.
		final boolean[] idleFired = new boolean[] { false };
		final boolean[] sawTerminator = new boolean[] { false };
		final boolean[] stoppedByListener = new boolean[] { false };
		final int[] idleSecUsed = new int[] { 0 };
		/// Shape C markers (buffer mode). bodyStarted: headers arrived and the body was being read,
		/// so a later over-budget error is "still generating", not "never answered". deadlineFired:
		/// the hard deadline below closed the body because generation ran past effectiveTimeout.
		final boolean[] bodyStarted = new boolean[] { false };
		final boolean[] deadlineFired = new boolean[] { false };
		/// Runaway marker (buffer mode): the read loop itself closed the body because the reply had
		/// started repeating verbatim (see RunawayDetector / LAST_CALL_RUNAWAY). runawayMsg carries the
		/// reason so the completion stage can report it without recomputing anything.
		final boolean[] runawayFired = new boolean[] { false };
		final String[] runawayMsg = new String[] { null };
		/// finish_reason of the last streamed choice, written by the consumer (worker thread) and
		/// published into LAST_CALL_FINISH_REASON by THIS thread after the latch — see that field.
		final String[] finishReasonOut = new String[] { null };
		final long callStartMs = System.currentTimeMillis();
		logger.info(ser);
		/// Tier B (LiteLLM/Langfuse) tracing — per-call header-injection hook (Guardrail 1).
		/// Build the x-langfuse-* header map ONLY for the OPENAI_COMPAT dialect, here at the call
		/// site, and pass it together with the url in the one postToRecordAndStream call — url and
		/// headers move as arguments of the same call so there is no torn url/header pair. The map is
		/// a local (per-call) value, never a field on Chat or ClientUtil. For every other dialect the
		/// headers argument is null and the transport is byte-identical to today's behavior.
		/// Objects7 stays ISO-agnostic: the values are generic tracing strings a caller placed on the
		/// request (session_id/user); this layer neither invents nor interprets them.
		Map<String,String> traceHeaders = buildTracingHeaders(req);

		/// Apply effective timeout: thread-local override (background analyze/extract) or requestTimeout (normal calls)
		final int effectiveTimeout = analyzeTimeoutOverride.get() != null ? analyzeTimeoutOverride.get() : requestTimeout;

		/// How long buffer mode is prepared to wait in total. Computed once and used for BOTH the
		/// latch below and the transport backstop, so the transport can never outlive the caller.
		final int bufferWaitSeconds = effectiveTimeout > 0 ? effectiveTimeout + 5 : 300;

		/// TRANSPORT BACKSTOP — per-call argument, BUFFER MODE ONLY.
		///
		/// Until now the only bound on the exchange was ClientUtil's 10s CONNECT timeout, which says
		/// nothing about how long the model may take to answer; everything else was orTimeout, which
		/// abandons OUR wait and leaves the exchange — and the server-side generation — running.
		/// HttpRequest.timeout() is enforced by the JDK, which aborts the exchange itself, so it
		/// guarantees no exchange outlives the caller's budget even if the explicit abort below
		/// fails. It is set to bufferWaitSeconds, NOT effectiveTimeout: AM7's own abort must be the
		/// normal path and this only the backstop, and matching the latch keeps the give-up
		/// wall-clock exactly what it was.
		///
		/// NOT set for interactive streaming (forwardToClient). MEASURED 2026-09-14
		/// (TestLLMAbortOnTimeout#testRequestTimeoutBoundsTheWholeExchangeNotJustHeaders): the JDK
		/// request timeout bounds the WHOLE exchange, not just the wait for response headers — a
		/// response actively delivering a chunk every 800ms was killed at 4.1s under a 4s request
		/// timeout, mid-stream, after 5 chunks. Applying it to interactive chat would therefore cut
		/// off any conversation that streams for longer than requestTimeout (default 120s) even
		/// while tokens are flowing. Interactive streaming keeps its existing bounds: the mid-stream
		/// idle watchdog and the ChatListener cancel path.
		final int transportTimeout = forwardToClient ? 0 : bufferWaitSeconds;

		/// EMULATOR fail-fast: the dialect was selected but this deployment never configured a fixture
		/// root (Console7 never does; Service7 only when llm.emulator.fixtureRoot is set). Surface the
		/// exact reason through the same last-call channel a provider error uses, and return null the
		/// way a buffer-mode error does. LAST_CALL_UNREACHABLE stays false: this is a configuration
		/// miss, not a connectivity failure, and the chunk loop must not treat it as "server down".
		if (serviceType == LLMServiceEnumType.EMULATOR && !LlmEmulator.isConfigured()) {
			String msg = "LLM emulator not configured on this deployment";
			logger.error(msg + " (connection serverUrl=" + serverUrl + ")");
			setLastCallError(msg);
			LAST_CALL_UNREACHABLE.set(false);
			if (listener != null) {
				listener.onerror(user, req, new OpenAIResponse(), msg);
			}
			return null;
		}

		final CompletableFuture<HttpResponse<Stream<String>>> rawStreamFuture =
			openOutboundStream(serviceUrl, authorizationToken, ser, wireReq, traceHeaders, transportTimeout);

		CompletableFuture<HttpResponse<Stream<String>>> streamFuture = rawStreamFuture;
		if (effectiveTimeout > 0) {
			/// .copy() FIRST — deliberately NOT rawStreamFuture.orTimeout(...).
			/// CompletableFuture.orTimeout returns `this` and completes `this` exceptionally, so
			/// applying it straight to the raw sendAsync future would leave that future already DONE
			/// the moment the timeout fires — making cancel(true) on it a guaranteed no-op and the
			/// abort path below dead on arrival. Timing out a COPY leaves the raw exchange pending
			/// and therefore genuinely cancelable, while the stage this method consumes still fails
			/// with the same CompletionException(TimeoutException), at the same moment, as before.
			streamFuture = rawStreamFuture.copy().orTimeout(effectiveTimeout, TimeUnit.SECONDS);
		}

		/// Phase 9: Register stream future with listener for failover cancellation
		if (forwardToClient && listener instanceof ChatListener) {
			String oid = req.get(FieldNames.FIELD_OBJECT_ID);
			if (oid != null) {
				((ChatListener) listener).registerStreamFuture(oid, streamFuture);
			}
		}

		/// Global registry: track ALL active streams (interactive + buffer mode).
		/// Register the RAW future, not the timeout copy: this registry is what stopAllStreams()
		/// cancels, and per the JDK sendAsync implNote a future DERIVED from a cancelable future is
		/// "not necessarily cancelable" — so registering a derived stage made that cancel a no-op.
		final String streamId = LLMConnectionManager.registerStream(rawStreamFuture);

		streamFuture.thenAccept(response -> {
			try {
				if (response == null || response.body() == null) {
					logger.warn("Null response from streaming chat");
					return;
				}
				if (!forwardToClient) {
					logger.info("[DIAG] Buffer mode LLM call HTTP status: " + response.statusCode()
						+ " headers: " + response.headers().map());
				}
				/// Global registry: track HTTP response for abort
				LLMConnectionManager.registerHttpResponse(streamId, response);
				/// Phase 12: OI-27 — Register HTTP response for server-side abort on cancel
				if (forwardToClient && listener instanceof ChatListener) {
					String oid2 = req.get(FieldNames.FIELD_OBJECT_ID);
					if (oid2 != null) {
						((ChatListener) listener).registerHttpResponse(oid2, response);
					}
				}
				/// HTTP error (non-200): the body is a single JSON error object
				/// (e.g. {"error":{"message":"Unsupported value: 'temperature'...",
				/// "code":"unsupported_value"}}) pretty-printed across several lines —
				/// NOT an SSE chunk stream. Feeding it line-by-line to processStreamChunk
				/// spams one parse failure per line and never surfaces the error, leaving
				/// the caller with a null message (contentLength=null) and a null summary
				/// downstream. Drain the whole body, extract the provider error, and
				/// surface it once via onerror (interactive) or bufferError (buffer mode).
				if (response.statusCode() != 200) {
					String body = response.body().collect(Collectors.joining("\n"));
					String errMsg = ChatUtil.extractLLMError(body, response.statusCode());
					logger.error("LLM call returned HTTP " + response.statusCode() + ": " + errMsg);
					errorHandled[0] = true;
					if (forwardToClient && listener != null) {
						listener.onerror(user, req, aresp, errMsg);
					} else {
						bufferError[0] = errMsg;
					}
					return;
				}
				boolean hasListener = listener != null;
				bodyStarted[0] = true;
				java.util.Iterator<String> streamIt = response.body().iterator();
				int lineCount = 0;
				/// Mid-stream idle watchdog: if no chunk arrives for
				/// chatConfig.streamIdleTimeoutSeconds, force-close the
				/// response body so the iterator unwinds. Whatever already
				/// streamed into `aresp` is preserved.
				int idleSec = 30;
				if (chatConfig != null) {
					try {
						Object v = chatConfig.get("streamIdleTimeoutSeconds");
						if (v instanceof Number) idleSec = ((Number) v).intValue();
					} catch (Exception ignore) { /* default */ }
				}
				idleSecUsed[0] = idleSec;
				if (idleSec > 0) {
					final HttpResponse<Stream<String>> respRef = response;
					final String streamIdRef = streamId;
					String idleLabel = LLMConnectionManager.getCurrentCallLabel();
					if (idleLabel == null) idleLabel = "chat";
					streamIdleWatchdog.start(streamId, idleLabel, idleSec * 1000L, sid -> {
						idleFired[0] = true;
						try {
							logger.warn("[STREAM-IDLE] forcing close of stream " + sid + " after idle timeout");
							respRef.body().close();
						} catch (Exception ce) {
							logger.debug("[STREAM-IDLE] close threw " + ce.getClass().getSimpleName() + ": " + ce.getMessage());
						}
					});
				}
				/// SHAPE C — hard deadline, BUFFER MODE ONLY. orTimeout above bounds only the wait for
				/// headers, and the idle watchdog only fires when the stream goes silent; a model that
				/// keeps producing tokens past effectiveTimeout was bounded by nothing but the transport
				/// backstop at effectiveTimeout+5s, whose abort surfaced as "IOException: closed" — a
				/// non-explanation. Measured 2026-09-30 (pictureBookRetryFailed R2): every chunk ran
				/// ~13s under requestTimeout=8 and was reported as a transport error, not a timeout.
				/// Close the body at the configured budget, measured from call start, and say so. Never
				/// for interactive streaming: a conversation that streams longer than requestTimeout
				/// while tokens flow must not be cut off.
				java.util.concurrent.ScheduledFuture<?> deadlineTask = null;
				if (!forwardToClient && effectiveTimeout > 0) {
					final HttpResponse<Stream<String>> respRef = response;
					long remainingMs = effectiveTimeout * 1000L - (System.currentTimeMillis() - callStartMs);
					deadlineTask = streamIdleWatchdog.deadline(streamId, LLMConnectionManager.getCurrentCallLabel(), remainingMs, sid -> {
						deadlineFired[0] = true;
						try {
							respRef.body().close();
						} catch (Exception ce) {
							logger.debug("[STREAM-DEADLINE] close threw " + ce.getClass().getSimpleName() + ": " + ce.getMessage());
						}
					});
				}
				/// Runaway detector, BUFFER MODE ONLY. The deadline above bounds how long a reply may
				/// take; nothing bounded what it was allowed to be. A reply that has started repeating
				/// itself verbatim is not going to finish — it runs to the deadline, which is then
				/// reported as a timeout and never retried. Checked on the accumulated text after each
				/// chunk; when it fires, the content is cut back to where the repetition began, the
				/// body is closed (the same primitive the idle watchdog uses, so the model server
				/// stops generating), and the reply is returned as a stalled partial so the caller
				/// can salvage it or re-attempt once. Not applied to interactive streaming: a user
				/// watching the reply has a stop button, and a heuristic must not end a conversation.
				final RunawayDetector runaway = (!forwardToClient && runawayDetectionEnabled) ? new RunawayDetector() : null;
				try {
					while (!deadlineFired[0] && streamIt.hasNext()) {
						if (hasListener && listener.isStopStream(req)) { stoppedByListener[0] = true; break; }
						String line = streamIt.next();
						lineCount++;
						streamIdleWatchdog.touch(streamId);
						boolean done = processStreamChunk(line, req, aresp, forwardToClient, finishReasonOut);
						if (done) { sawTerminator[0] = true; break; }
						if (runaway != null) {
							BaseRecord rmsg = aresp.get("message");
							String rcontent = rmsg != null ? rmsg.get("content") : null;
							if (runaway.check(rcontent)) {
								runawayFired[0] = true;
								int fullLen = rcontent.length();
								int cut = Math.max(0, runaway.firstRepeatIndex);
								rmsg.setValue("content", rcontent.substring(0, cut));
								runawayMsg[0] = "The model's output started repeating itself (the reply ends in "
									+ runaway.periodCopies + " verbatim copies of the same " + runaway.period
									+ " characters; the last " + RunawayDetector.WINDOW_CHARS + " had already appeared "
									+ (runaway.repeats - 1) + " times); generation was stopped after " + fullLen
									+ " characters and the reply truncated to " + cut + " characters, where the repetition began";
								logger.warn("[STREAM-RUNAWAY] " + runawayMsg[0] + " (stream " + streamId + ", "
									+ (System.currentTimeMillis() - callStartMs) + "ms)");
								try {
									response.body().close();
								} catch (Exception ce) {
									logger.debug("[STREAM-RUNAWAY] close threw " + ce.getClass().getSimpleName() + ": " + ce.getMessage());
								}
								break;
							}
						}
					}
				} finally {
					streamIdleWatchdog.stop(streamId);
					if (deadlineTask != null) deadlineTask.cancel(false);
				}
				if (!forwardToClient) {
					BaseRecord bufMsg = aresp.get("message");
					String bufContent = bufMsg != null ? bufMsg.get("content") : null;
					logger.info("[DIAG] Buffer mode stream complete: lines=" + lineCount + " contentLength=" + (bufContent != null ? bufContent.length() : "null"));
				}
			} catch (RuntimeException streamEx) {
				/// Closed/cancelled exceptions are expected when stopAllStreams() aborts active requests
				if (isCancellationCause(streamEx)) {
					logger.info("Stream aborted (expected during stop): " + streamEx.getClass().getSimpleName());
				} else {
					logger.error("[DIAG] thenAccept EXCEPTION during stream processing: " + streamEx.getClass().getName() + ": " + streamEx.getMessage(), streamEx);
				}
				throw streamEx;
			} catch (Exception streamEx) {
				if (isCancellationCause(streamEx)) {
					logger.info("Stream aborted (expected during stop): " + streamEx.getClass().getSimpleName());
				} else {
					logger.error("[DIAG] thenAccept CHECKED EXCEPTION during stream processing: " + streamEx.getClass().getName() + ": " + streamEx.getMessage(), streamEx);
				}
				throw new RuntimeException(streamEx);
			}
		}).whenComplete((result, error) -> {
			/// Global registry cleanup
			LLMConnectionManager.unregisterStream(streamId);
			/// Shape C: the body was being read and the call is over its budget — either our deadline
			/// closed it, or the transport backstop got there first. Both are the configured timeout,
			/// not a transport fault, and the message must say so (and keep the "Request timed out
			/// after N seconds" prefix that callers match on). Guarded on bodyStarted so a stage that
			/// timed out BEFORE headers (Shape A) is not described as "still generating".
			boolean overBudgetMidBody = !forwardToClient && effectiveTimeout > 0 && bodyStarted[0]
				&& (deadlineFired[0] || (System.currentTimeMillis() - callStartMs) >= effectiveTimeout * 1000L);
			String overBudgetMsg = "Request timed out after " + effectiveTimeout
				+ " seconds while the model was still generating; " + streamedLength(aresp) + " characters had been received";
			if (error != null) {
				String errMsg;
				Throwable rootCause = error.getCause() != null ? error.getCause() : error;
				/// Two different timeout types now reach here and BOTH mean "we gave up waiting":
				///  - TimeoutException     — our own orTimeout on the copy fired.
				///  - HttpTimeoutException — the JDK request timeout fired (an IOException subtype,
				///    NOT a java.util.concurrent.TimeoutException, so it must be named explicitly or
				///    a real timeout would be reported as a generic transport error).
				/// Connectivity failures are checked FIRST: HttpConnectTimeoutException is a subclass of
				/// HttpTimeoutException, so a host that is simply not there (10s TCP connect timeout)
				/// would otherwise be reported as a 900s request timeout, and callers that treat a slow
				/// server as "alive, keep going" would keep going against a dead one.
				if (isConnectivityFailure(error)) {
					bufferUnreachable[0] = true;
					errMsg = "Could not connect to the model server at " + serviceUrl + " (" + rootCause.getClass().getSimpleName() + ": " + rootCause.getMessage() + ") — it is unreachable";
				} else if (idleFired[0]) {
					/// The idle watchdog closed the body: the server was answering and then went
					/// silent mid-reply. Whatever streamed before the stall is still in aresp, but it is
					/// an unfinished reply, not a complete one, and the caller must not treat it as
					/// either "the model said nothing" or "the model is down".
					errMsg = "The model stopped sending data mid-reply (no data for " + idleSecUsed[0] + "s); "
						+ streamedLength(aresp) + " characters had been received before the stream stalled";
				} else if (runawayFired[0]) {
					/// The read loop breaks before touching the iterator again, so the close it issued
					/// should not surface here; if the transport does throw anyway, say what happened.
					errMsg = runawayMsg[0];
				} else if (overBudgetMidBody) {
					bufferTimedOut[0] = true;
					errMsg = overBudgetMsg;
				} else if (rootCause instanceof TimeoutException || rootCause instanceof java.net.http.HttpTimeoutException) {
					bufferTimedOut[0] = true;
					errMsg = "Request timed out after " + effectiveTimeout + " seconds";
				} else {
					errMsg = "Error during streaming chat response: " + error.getClass().getName() + ": " + error.getMessage();
				}
				if (isCancellationCause(error)) {
					logger.info("Stream cancelled (expected during stop): " + rootCause.getClass().getSimpleName());
				} else {
					logger.error("[DIAG] whenComplete error: " + errMsg + " rootCause=" + rootCause.getClass().getName() + ": " + rootCause.getMessage(), error);
				}
				if (forwardToClient && listener != null) {
					listener.onerror(user, req, aresp, errMsg);
				} else {
					bufferError[0] = errMsg;
				}
			} else {
				if (errorHandled[0]) {
					/// HTTP error already surfaced via onerror/bufferError in
					/// thenAccept — don't also fire the success completion path
					/// (which would run handleResponse on an empty response).
					logger.debug("Skipping completion callback — HTTP error already handled");
				} else if (!forwardToClient && deadlineFired[0] && !runawayFired[0]) {
					/// The deadline closed the body and the iterator unwound without throwing. The
					/// partial text is not a reply; report the timeout, not a truncated success.
					/// A runaway that fired first wins: the detector already cut and closed the
					/// reply, and the deadline may still land between its close and the cancel above.
					bufferTimedOut[0] = true;
					logger.error("[DIAG] whenComplete: " + overBudgetMsg);
					bufferError[0] = overBudgetMsg;
				} else if (forwardToClient && listener != null) {
					listener.oncomplete(user, req, aresp);
				} else {
					bufferResult[0] = aresp;
				}
			}
			if (latch != null) {
				latch.countDown();
			}
		});

		if (!forwardToClient) {
			/// Buffer mode: block until streaming completes
			try {
				int waitSeconds = bufferWaitSeconds;
				logger.info("[DIAG] chat() buffer mode: awaiting latch (timeout=" + waitSeconds + "s)");
				if (!latch.await(waitSeconds, TimeUnit.SECONDS)) {
					logger.error("Buffer mode timed out waiting for stream completion");
					/// ABORT THE OUTBOUND EXCHANGE. Giving up on the latch only abandons OUR wait —
					/// without this the request keeps generating on the model server, and the
					/// caller's retry queues a second one behind the first. Two clients doing that
					/// turn a slow server into a permanently saturated one: measured 2026-09-14,
					/// two request threads each looping timeout->retry every 305s left Ollama
					/// unable to answer even a trivial "Say OK" within 90s while the model sat
					/// resident in VRAM and /api/tags replied in 23ms. unregisterStream() below
					/// only clears bookkeeping; it does not cancel anything.
					abortOutbound(streamId, rawStreamFuture, "latch timed out after " + waitSeconds + "s");
					setLastCallError("The model did not respond within " + waitSeconds
						+ "s. It may be loading, overloaded, or too large for this hardware.");
					return null;
				}
			} catch (InterruptedException e) {
				logger.error("Buffer mode interrupted", e);
				abortOutbound(streamId, rawStreamFuture, "interrupted");
				setLastCallError("The call was interrupted (the server is shutting down).");
				Thread.currentThread().interrupt();
				return null;
			}
			if (bufferError[0] != null) {
				logger.error("[DIAG] chat() buffer mode: stream error: " + bufferError[0]);
				/// SHAPE A — the give-up path the old code missed entirely.
				///
				/// When the request is queued upstream and the response headers never arrive, the
				/// timeout completes the stage EXCEPTIONALLY, whenComplete runs, and latch.countDown()
				/// fires — so latch.await() above returns TRUE, the `if (!latch.await(...))` abort is
				/// skipped, and flow lands here instead. The exchange was still live and nothing ever
				/// aborted it: the model server kept the generation slot busy for a caller that was
				/// already gone, and the caller's retry queued a second one behind it.
				///
				/// Only abort on a TIMEOUT. A provider error (HTTP 4xx/5xx, a bad model name) means
				/// the exchange already completed on its own and there is nothing to tear down.
				if (bufferTimedOut[0]) {
					abortOutbound(streamId, rawStreamFuture, "buffer-mode timeout after " + effectiveTimeout + "s");
				}
				/// Carries the LLM's own message — e.g. "model 'x' not found" — to a caller that
				/// otherwise only sees null.
				setLastCallError(bufferError[0]);
				LAST_CALL_UNREACHABLE.set(bufferUnreachable[0]);
				LAST_CALL_STALLED.set(idleFired[0] || runawayFired[0]);
				LAST_CALL_RUNAWAY.set(runawayFired[0]);
				LAST_CALL_FINISH_REASON.set(finishReasonOut[0]);
				if (listener != null) {
					listener.onerror(user, req, aresp, bufferError[0]);
				}
				return null;
			}
			BaseRecord bufMsg = bufferResult[0] != null ? bufferResult[0].get("message") : null;
			/// A stream that ended without its terminator ([DONE] / finish_reason / done:true) and
			/// was not stopped by the listener was cut off upstream — most often a proxy closing a
			/// queued-then-abandoned response, or the idle watchdog closing a silent body without
			/// the iterator throwing — or cut short by the runaway detector. The partial content is
			/// returned as-is so the caller can try to salvage it, but it is flagged so a parse
			/// failure is retried as a stall rather than blamed on the model.
			boolean truncated = bufferResult[0] != null && !sawTerminator[0] && !stoppedByListener[0];
			LAST_CALL_STALLED.set(truncated);
			LAST_CALL_RUNAWAY.set(runawayFired[0]);
			LAST_CALL_FINISH_REASON.set(finishReasonOut[0]);
			if (runawayFired[0]) {
				setLastCallError(runawayMsg[0]);
			}
			if (truncated) {
				logger.warn("[DIAG] chat() buffer mode: stream ended without a terminator after "
					+ streamedLength(aresp) + " characters" + (idleFired[0] ? " (idle watchdog fired)" : "")
					+ (runawayFired[0] ? " (runaway detector fired)" : ""));
			}
			logger.info("[DIAG] chat() buffer mode: returning result=" + (bufferResult[0] != null ? "present" : "null")
				+ " message=" + (bufMsg != null ? "present" : "null")
				+ " finishReason=" + (finishReasonOut[0] != null ? finishReasonOut[0] : "none"));
			/// Emulator RECORDER (fixture capture). Only when the deployment set llm.emulator.recordDir,
			/// and never for the emulator's own answers (replaying a synthesized answer into a fixture
			/// would launder it into "recorded truth"). The content captured is the RAW assistant text
			/// exactly as accumulated from the stream — before the consumer's stripThink — so a replay
			/// re-exercises the consumer's own post-processing. Keyed on wireReq (the pruned request that
			/// actually went out), the same object LlmEmulator.respond keys on. Writes request messages
			/// and response content only: no auth token, no headers, no server URL. Any failure inside
			/// record() is a WARN; it cannot affect the result we are about to return.
			if (LlmEmulator.recordDir() != null && serviceType != LLMServiceEnumType.EMULATOR && bufMsg != null) {
				try {
					String rawContent = bufMsg.get(FieldNames.FIELD_CONTENT);
					LlmEmulator.record(wireReq, rawContent);
				} catch (Exception recEx) {
					logger.warn("LLM emulator recorder skipped: " + recEx.getMessage());
				}
			}
			return bufferResult[0];
		}

		/// Streaming mode: return null, caller uses listener callbacks
		return null;
	}

	/// Phase 7: Shared stream chunk processing — eliminates duplicated parsing logic
	/// between Ollama (message-based) and OpenAI (choices/delta-based) response formats.
	/// Returns true when the stream is complete ([DONE], done:true, or empty message).
	private static int streamedLength(OpenAIResponse aresp) {
		try {
			BaseRecord msg = aresp != null ? aresp.get("message") : null;
			String content = msg != null ? msg.get("content") : null;
			return content != null ? content.length() : 0;
		} catch (Exception e) {
			return 0;
		}
	}

	/// Remove `<think>…</think>` reasoning from assistant messages already in the history, on the WIRE copy only.
	///
	/// The stream parser saves a reasoning model's `thinking` into the assistant message content wrapped in
	/// `<think>` (so the show-thoughts toggle has something to reveal), and getPrunedRequest copies content
	/// verbatim. So every earlier turn's full chain-of-thought was being re-sent as prompt on every later turn.
	/// For long-form fiction on a thinking model that is thousands of tokens per turn, and it compounds:
	/// message-count pruning (messageTrim) does not bound it, so after a few exchanges prompt + reply no
	/// longer fit num_ctx and the reply is cut off. Reasoning-model guidance (Qwen3+) is that history should
	/// carry only the final answer. The current turn is not in the list yet (it is being generated), so
	/// every assistant message here is history. User/system messages are never touched.
	///
	/// Returns {messagesChanged, charsRemoved}. Package-visible for TestChatThinkHistoryStrip.
	/// Insert a message with the given role and content immediately before the last user message.
	/// Same placement as maybeInjectEchoSteering and for the same reason: fresh in context while the
	/// conversation still ends on the user turn. Returns the insert index, or -1 when there is no user message.
	static int insertBeforeLastUser(List<OpenAIMessage> msgs, String role, String content) {
		if (msgs == null || content == null || content.isEmpty()) return -1;
		int lastUserIdx = -1;
		for (int i = msgs.size() - 1; i >= 0; i--) {
			if (userRole.equals(msgs.get(i).getRole())) {
				lastUserIdx = i;
				break;
			}
		}
		if (lastUserIdx < 0) return -1;
		OpenAIMessage note = new OpenAIMessage();
		note.setRole(role);
		note.setContent(content);
		msgs.add(lastUserIdx, note);
		return lastUserIdx;
	}

	static int[] stripHistoricalReasoning(List<BaseRecord> wireMsgs) {
		int changed = 0;
		int removed = 0;
		if (wireMsgs == null) return new int[] { 0, 0 };
		for (BaseRecord wm : wireMsgs) {
			String role = wm.get("role");
			if (!assistantRole.equals(role)) continue;
			String c = wm.get("content");
			if (c == null || !c.toLowerCase().contains("think>")) continue;
			String s = MultiAspectMemoryParser.stripThink(c);
			if (s.length() < c.length()) {
				wm.setValue("content", s);
				changed++;
				removed += c.length() - s.length();
			}
		}
		return new int[] { changed, removed };
	}

	/// Log the native-Ollama token accounting from the final stream chunk. INFO for a normal stop, WARN for
	/// anything else (in practice "length": the reply hit num_predict, or prompt + reply filled num_ctx).
	/// Reasoning tokens count against both, so a thinking model can be cut off well before its visible
	/// answer looks long.
	private void logOllamaTokenUsage(BaseRecord asyncResp, String doneReason, OpenAIRequest req, OpenAIResponse aresp) {
		Integer promptTok = asyncResp.hasField("prompt_eval_count") ? asyncResp.get("prompt_eval_count") : null;
		Integer evalTok = asyncResp.hasField("eval_count") ? asyncResp.get("eval_count") : null;
		Object numCtx = (req != null && req.hasField("num_ctx")) ? req.get("num_ctx") : null;
		Object maxTok = (req != null && req.hasField("max_tokens")) ? req.get("max_tokens") : null;
		String line = "[CHAT-TOKENS] done_reason=" + (doneReason != null ? doneReason : "none")
			+ " prompt_tokens=" + promptTok + " completion_tokens=" + evalTok
			+ " num_ctx=" + numCtx + " max_tokens=" + maxTok
			+ " content_chars=" + streamedLength(aresp);
		if (doneReason != null && !doneReason.isEmpty() && !"stop".equalsIgnoreCase(doneReason)) {
			logger.warn(line + " — reply was cut off (raise max_tokens/num_ctx, or reduce history/reasoning)");
		} else {
			logger.info(line);
		}
	}

	/// finishReasonOut: per-call holder for the choice's finish_reason (this runs on the stream worker,
	/// so a ThreadLocal write here would be invisible to the caller — see LAST_CALL_FINISH_REASON).
	private boolean processStreamChunk(String line, OpenAIRequest req, OpenAIResponse aresp, boolean forwardToClient, String[] finishReasonOut) {
		if (line == null || line.isEmpty()) {
			return false;
		}

		String json = line;
		if (isOpenAiCompatible() && line.startsWith("data: ")) {
			json = line.substring(6);
		}
		if ("[DONE]".equals(json)) {
			return true;
		}

		BaseRecord asyncResp = RecordFactory.importRecord(OlioModelNames.MODEL_OPENAI_RESPONSE, json);
		if (asyncResp == null) {
			String errMsg = "Failed to import response object from: " + json;
			if (forwardToClient && listener != null) {
				listener.onerror(user, req, aresp, errMsg);
			} else {
				logger.warn("processStreamChunk (buffer mode): " + errMsg);
			}
			return false;
		}
		if (asyncResp.get("error") != null) {
			String errMsg = "Received an error: " + asyncResp.get("error");
			if (forwardToClient && listener != null) {
				listener.onerror(user, req, aresp, errMsg);
			} else {
				logger.warn("processStreamChunk (buffer mode): " + errMsg);
			}
			return false;
		}

		List<BaseRecord> choices = asyncResp.get("choices");
		if (choices.isEmpty()) {
			/// OpenAI/Azure: the FIRST streamed SSE event is a content-filter PREAMBLE
			/// with an empty `choices` array (e.g. {"choices":[],"prompt_filter_results":[...]}).
			/// This is NOT end-of-stream — skip this chunk and keep reading. Real OpenAI/Azure
			/// termination is signaled elsewhere and is preserved: the `data: [DONE]` sentinel
			/// (handled above at the top of this method) and/or a `finish_reason` on the last
			/// choice (handled in the else branch below). Returning true here — as the old code
			/// did — terminated every Azure/OpenAI stream after one line with zero content,
			/// breaking all chat completions (empty message=null). OPENAI_COMPAT (LiteLLM)
			/// emits the same empty-choices preamble, so it must skip it identically.
			if (isOpenAiCompatible()) {
				return false;
			}
			/// Ollama format: message at top level
			BaseRecord deltaMessage = asyncResp.get("message");
			if (deltaMessage == null) {
				logger.info("Received empty message ... treat as completed");
				return true;
			}
			String contentChunk = deltaMessage.get("content");
			boolean done = asyncResp.get("done");
			/// Capture reasoning-model `thinking` field so it lands in the
			/// saved request (wrapped in <think>…</think>). The UI strips
			/// the wrapping when hideThoughts=true, so visually nothing
			/// changes for users who don't care — but the show/hide toggle
			/// finally has content to reveal, and the saved transcript no
			/// longer silently loses tokens the server actually paid for.
			String thinkChunk = deltaMessage.hasField("thinking") ? (String) deltaMessage.get("thinking") : null;
			if (thinkChunk != null && !thinkChunk.isEmpty()) {
				if (!thinkBlockOpen) {
					accumulateChunk(aresp, deltaMessage, "<think>", forwardToClient, req);
					thinkBlockOpen = true;
				}
				accumulateChunk(aresp, deltaMessage, thinkChunk, forwardToClient, req);
			}
			/// Accumulate content BEFORE checking done flag — Ollama may include
			/// content on the final done=true chunk (e.g. single-token responses).
			if (contentChunk != null && contentChunk.length() > 0) {
				if (thinkBlockOpen) {
					accumulateChunk(aresp, deltaMessage, "</think>", forwardToClient, req);
					thinkBlockOpen = false;
				}
				accumulateChunk(aresp, deltaMessage, contentChunk, forwardToClient, req);
			}
			if (done) {
				if (thinkBlockOpen) {
					accumulateChunk(aresp, deltaMessage, "</think>", forwardToClient, req);
					thinkBlockOpen = false;
				}
				/// Native Ollama puts its finish reason and token counts on the final done:true chunk
				/// (done_reason / prompt_eval_count / eval_count). Until 2026-12-26 none of them were read,
				/// so a reply cut at num_predict or by a full context window ended exactly like a normal
				/// one — no log line, no LAST_CALL_FINISH_REASON. Publish done_reason the same way the
				/// OpenAI branch publishes finish_reason, and log the counts so a cut-off is diagnosable.
				String doneReason = asyncResp.hasField("done_reason") ? asyncResp.get("done_reason") : null;
				if (doneReason != null && !doneReason.isEmpty() && finishReasonOut != null) {
					finishReasonOut[0] = doneReason;
				}
				logOllamaTokenUsage(asyncResp, doneReason, req, aresp);
				return true;
			}
		} else {
			/// OpenAI format: choices array with delta objects
			for (BaseRecord choice : choices) {
				BaseRecord delta = choice.get("delta");
				if (delta != null && delta.hasField("content")) {
					String contentChunk = delta.get("content");
					if (contentChunk != null) {
						accumulateChunk(aresp, delta, contentChunk, forwardToClient, req);
					}
				}
				String finishReason = choice.get("finish_reason");
				if (finishReason != null && !finishReason.isEmpty()) {
					if (finishReasonOut != null) {
						finishReasonOut[0] = finishReason;
					}
					if (!"stop".equalsIgnoreCase(finishReason)) {
						BaseRecord amsg = aresp.get("message");
						String got = (amsg != null) ? amsg.get("content") : null;
						int gotLen = (got != null) ? got.length() : 0;
						/// UAT-5: a non-stop finish is the only evidence the stream carries that the content is
						/// not the model's answer (content_filter: withheld; length: cut at max_tokens). Name it.
						logger.warn("Stream finished with finish_reason=" + finishReason + " (" + gotLen + " chars of content received)");
					}
					return true;
				}
			}
		}
		return false;
	}

	/// Accumulate a content chunk into the response and optionally forward to listener.
	/// Includes periodic mid-stream policy evaluation to detect violations early and stop generation.
	private void accumulateChunk(OpenAIResponse aresp, BaseRecord delta, String contentChunk, boolean forwardToClient, OpenAIRequest req) {
		BaseRecord amsg = aresp.get("message");
		if (amsg == null) {
			if (delta.get("role") == null) {
				delta.setValue("role", "assistant");
			}
			/// The first chunk adopts the delta record as the message, so its content must BE contentChunk.
			/// They differ when the chunk is synthetic: the Ollama branch of processStreamChunk injects
			/// "<think>" ahead of a reasoning model's first `thinking` delta, whose own `content` is empty.
			/// Adopting the delta as-is dropped that opening tag while every later chunk (the reasoning,
			/// then "</think>") was appended — so the saved message had a bare `</think>` and the thoughts
			/// rendered as part of the reply (2026-12-21, chatRequest "Senna and Stephen"). The live stream
			/// never showed it: listener.onupdate below is handed contentChunk directly.
			delta.setValue("content", contentChunk);
			aresp.setValue("message", delta);
		} else {
			amsg.setValue("content", (String) amsg.get("content") + contentChunk);
		}
		if (forwardToClient && listener != null) {
			listener.onupdate(user, req, aresp, contentChunk);
		}

		/// Mid-stream policy evaluation: check accumulated content at intervals
		/// Only runs in streaming mode (forwardToClient) and only if no violation already found
		if (forwardToClient && midStreamViolation == null) {
			BaseRecord msg = aresp.get("message");
			if (msg != null) {
				String accumulated = msg.get("content");
				int len = accumulated != null ? accumulated.length() : 0;
				if (len - lastMidStreamCheckLength >= MID_STREAM_CHECK_INTERVAL) {
					lastMidStreamCheckLength = len;
					PolicyEvaluationResult result = evaluateMidStreamPolicy(req, aresp);
					if (result != null) {
						midStreamViolation = result;
						logger.warn("Mid-stream policy violation at " + len + " chars: " + result.getViolationSummary());
						if (listener != null) {
							listener.onEvalProgress(user, req, "midStreamViolation", result.getViolationSummary());
							listener.stopStream(req);
						}
					}
				}
			}
		}
	}

	/// True when the active service speaks the standard OpenAI wire protocol — either
	/// Azure OpenAI (OPENAI) or a generic OpenAI-compatible proxy such as LiteLLM
	/// (OPENAI_COMPAT). Both use the same SSE `data:` framing and choices/delta shape,
	/// so the stream parser must treat them identically. Only the URL assembly differs
	/// (see getServiceUrl), which is why that branch stays OPENAI-specific.
	/// EMULATOR is included on purpose: LlmEmulator answers in the OpenAI-compatible SSE framing
	/// (`data:` lines, choices/delta, `[DONE]`) precisely so that this parser path is reused
	/// verbatim and the emulated exchange is indistinguishable downstream.
	private boolean isOpenAiCompatible() {
		return serviceType == LLMServiceEnumType.OPENAI
			|| serviceType == LLMServiceEnumType.OPENAI_COMPAT
			|| serviceType == LLMServiceEnumType.EMULATOR;
	}

	/// The ONE outbound seam. Every dialect that speaks to a real server goes through
	/// ClientUtil.postToRecordAndStream with the url/token/headers/timeout moving as arguments of the
	/// same call. EMULATOR never touches the network: LlmEmulator.respond returns a completed (or
	/// failed) future carrying a fake HttpResponse<Stream<String>> in the same OpenAI-compatible SSE
	/// shape, which the consumer below reads through statusCode()/headers()/body() exactly as it
	/// would a real one. The token is deliberately NOT passed to the emulator — it has no use for it
	/// and must never see it. Callers have already verified LlmEmulator.isConfigured() for EMULATOR.
	private CompletableFuture<HttpResponse<Stream<String>>> openOutboundStream(String serviceUrl, String token, String ser,
			OpenAIRequest wireReq, Map<String,String> traceHeaders, int transportTimeoutSeconds) {
		if (serviceType == LLMServiceEnumType.EMULATOR) {
			return LlmEmulator.respond(serviceUrl, wireReq, ser);
		}
		return ClientUtil.postToRecordAndStream(serviceUrl, token, ser, traceHeaders, transportTimeoutSeconds);
	}

	public String getServiceUrl(OpenAIRequest req) {

		String url = null;
		if (serviceType == LLMServiceEnumType.OLLAMA) {
			url = serverUrl + "/api/" + (chatMode ? "chat" : "generate");
		} else if (serviceType == LLMServiceEnumType.OPENAI) {
			url = serverUrl + "/openai/deployments/" + req.getModel() + "/chat/completions"
					+ (apiVersion != null ? "?api-version=" + apiVersion : "");
		} else if (serviceType == LLMServiceEnumType.OPENAI_COMPAT) {
			/// Standard OpenAI-compatible endpoint (e.g. LiteLLM). Unlike the Azure
			/// OPENAI deployment scheme above, this is the plain /v1/chat/completions
			/// route; the request body, Bearer auth, and choices/delta SSE parser are
			/// reused unchanged.
			url = serverUrl + "/v1/chat/completions";
		} else if (serviceType == LLMServiceEnumType.EMULATOR) {
			/// Pass the emulator://<set> pseudo-URL through UNCHANGED. It is not a URL that gets
			/// fetched; LlmEmulator parses the set name out of it and never treats it as a path.
			url = serverUrl;
		}
		return url;
	}

	/// Tier B (LiteLLM/Langfuse) tracing — per-call x-langfuse-* header builder (Guardrail 1).
	/// Returns null for every dialect except OPENAI_COMPAT, so the transport for OLLAMA/Azure OPENAI
	/// is byte-identical to the pre-Tier-B 3-arg path (postToRecordAndStream delegates null -> no
	/// extra headers). For OPENAI_COMPAT it derives headers from generic tracing strings the caller
	/// placed on the request (`user`, `session_id`); Objects7 stays ISO-agnostic and neither invents
	/// nor interprets the values. Returns null (not an empty map) when nothing is set, so the request
	/// builder path is unchanged when there is nothing to inject. The returned map is a fresh, local
	/// per-call value — never stored on this instance or on ClientUtil.
	private Map<String,String> buildTracingHeaders(OpenAIRequest req) {
		if (serviceType != LLMServiceEnumType.OPENAI_COMPAT || req == null) {
			return null;
		}
		/// Guardrail 3 enforcement (emission point 1 of 2 — the HEADER). DROP + WARN, never reject:
		/// TracingIdValidator.opaqueOrNull returns null for a value that is not an objectId/URN or a
		/// generated nonce, and the header is simply omitted. A tracing field must not be able to
		/// fail a chat, and a reject path would let any client that can write
		/// openai.openaiRequest.user through the generic /rest/model routes break every chat.
		/// Enforcing it here rather than at every caller is the point — both fields are persisted
		/// and ChatService.chatHistory rebuilds the request from the DB-loaded session record.
		Map<String,String> headers = new java.util.HashMap<>();
		String userVal = req.hasField("user") ? TracingIdValidator.opaqueOrNull("user", (String) req.get("user")) : null;
		if (userVal != null) {
			headers.put("x-langfuse-user-id", userVal);
		}
		String sessionVal = req.hasField("session_id") ? TracingIdValidator.opaqueOrNull("session_id", (String) req.get("session_id")) : null;
		if (sessionVal != null) {
			headers.put("x-langfuse-session-id", sessionVal);
		}
		return headers.isEmpty() ? null : headers;
	}

	/// Tier B4 (2026-10-07) — the structured Langfuse `metadata` body object, the third emission point
	/// of the tracing values after the header map and the body `user`. Returns null for every dialect
	/// except OPENAI_COMPAT (Guardrail 2: Azure and native Ollama never see it) and null when nothing
	/// opaque is set, so a request that carries no tracing fields leaves the body untouched.
	///
	/// Keys are the ones LiteLLM's Langfuse callback promotes to first-class trace fields when they
	/// arrive as a JSON OBJECT under `metadata` (settled empirically 2026-09-03, see the P3-2 note in
	/// chatInternal): `session_id` -> trace.sessionId and `trace_user_id` -> trace.userId. Values go
	/// through TracingIdValidator exactly like the headers (Guardrail 3, DROP + WARN, never reject), so
	/// a human identifier placed on `user` is dropped from all three emission points at once. Nothing
	/// else is added: Objects7 neither invents trace names nor interprets the values. A LinkedHashMap
	/// so the emitted key order is stable for wire assertions. Package-visible for the unit test, the
	/// same idiom as buildTracingIgnoreFields.
	Map<String,String> buildTracingMetadata(OpenAIRequest req) {
		if (serviceType != LLMServiceEnumType.OPENAI_COMPAT || req == null) {
			return null;
		}
		Map<String,String> meta = new java.util.LinkedHashMap<>();
		String sessionVal = req.hasField("session_id") ? TracingIdValidator.opaqueOrNull("session_id", (String) req.get("session_id")) : null;
		if (sessionVal != null) {
			meta.put("session_id", sessionVal);
		}
		String userVal = req.hasField("user") ? TracingIdValidator.opaqueOrNull("user", (String) req.get("user")) : null;
		if (userVal != null) {
			meta.put("trace_user_id", userVal);
		}
		return meta.isEmpty() ? null : meta;
	}

	/// Phase 14c: Enhanced memory reconstitution with budget-allocated type-prioritized
	/// retrieval, cross-chat layered queries, and freshness decay (OI-90).
	///
	/// Budget allocation:
	///   40% RELATIONSHIP — most important for character consistency
	///   25% FACT — concrete details that prevent contradiction
	///   20% DECISION/DISCOVERY — plot-relevant choices
	///   15% EMOTION — emotional continuity
	///
	/// Query layers:
	///   Layer 1 (50%): Pair-specific (this exact character pair)
	///   Layer 2 (30%): Character-specific (either character with anyone)
	///   Layer 3 (20%): Semantic (topic-relevant from any source)
	private String retrieveRelevantMemories(BaseRecord systemChar, BaseRecord userChar) {
		pendingRecallNote = null;
		if (chatConfig == null || systemChar == null || userChar == null) {
			logger.info("retrieveRelevantMemories: skipping — chatConfig=" + (chatConfig != null) + " sys=" + (systemChar != null) + " usr=" + (userChar != null));
			return "";
		}
		int memoryBudget = memoryParams.getBudget();
		if (!memoryParams.isRecallEnabled()) {
			logger.info("retrieveRelevantMemories: memoryBudget=" + memoryBudget + " recallEnabled=false (disabled) — chatConfig.objectId=" + chatConfig.get(FieldNames.FIELD_OBJECT_ID));
			return "";
		}

		try {
			long sysId = systemChar.get(FieldNames.FIELD_ID);
			long usrId = userChar.get(FieldNames.FIELD_ID);
			String sysName = systemChar.get(FieldNames.FIELD_FIRST_NAME);
			String usrName = userChar.get(FieldNames.FIELD_FIRST_NAME);
			long canonId1 = Math.min(sysId, usrId);
			long canonId2 = Math.max(sysId, usrId);
			logger.info("retrieveRelevantMemories: budget=" + memoryBudget
				+ " sys=" + sysName + "(id=" + sysId + ")"
				+ " usr=" + usrName + "(id=" + usrId + ")"
				+ " canonPair=[" + canonId1 + "," + canonId2 + "]"
				+ " chatCfg=" + chatConfig.get(FieldNames.FIELD_OBJECT_ID));

			int maxPerLayer = Math.max(3, memoryBudget / 50);

			/// Layer 1: Pair-specific memories (50% of budget)
			List<BaseRecord> pairMemories = MemoryUtil.searchMemoriesByPersonPair(user, systemChar, userChar, maxPerLayer);
			logger.info("retrieveRelevantMemories: pairMemories=" + pairMemories.size());

			/// Layer 2: System character's cross-pair memories (30% of budget)
			/// Only retrieve memories involving the SYSTEM character (the one the LLM plays).
			/// User character's memories with other characters are private to the user character
			/// and should NOT be presented to the system character as its own knowledge.
			List<BaseRecord> charMemories = MemoryUtil.searchMemoriesByPerson(user, systemChar, maxPerLayer);
			/// Remove any that are already in pair results
			java.util.Set<Long> pairIds = new java.util.HashSet<>();
			for (BaseRecord pm : pairMemories) {
				pairIds.add((long) pm.get(FieldNames.FIELD_ID));
			}
			charMemories.removeIf(m -> pairIds.contains((long) m.get(FieldNames.FIELD_ID)));

			/// Layer 3 (chatRefactor2 Phase 3): Semantic relevance — vector similarity search
			/// using the last user message to find contextually relevant memories.
			/// Budget: 10% stolen from Layer 2.
			List<BaseRecord> semanticMemories = new ArrayList<>();
			try {
				String lastMsg = pendingUserMessage;
				if (lastMsg != null && !lastMsg.isEmpty() && VectorUtil.isEmbeddingEnabled()) {
					int semanticLimit = Math.max(2, maxPerLayer / 3);
					double recallMinSim = memoryParams.getRecallMinSimilarity();
					semanticMemories = MemoryUtil.searchMemoriesByPersonAndQuery(user, lastMsg, sysId, semanticLimit, 0.6, recallMinSim);
					/// Deduplicate against Layer 1 + Layer 2
					java.util.Set<Long> existingIds = new java.util.HashSet<>(pairIds);
					for (BaseRecord cm : charMemories) {
						existingIds.add((long) cm.get(FieldNames.FIELD_ID));
					}
					semanticMemories.removeIf(m -> existingIds.contains((long) m.get(FieldNames.FIELD_ID)));
					logger.info("retrieveRelevantMemories: semanticMemories=" + semanticMemories.size() + " minSimilarity=" + recallMinSim
						+ " (query: " + lastMsg.substring(0, Math.min(50, lastMsg.length())) + ")");
				}
			} catch (Exception e) {
				logger.debug("retrieveRelevantMemories: semantic search failed: " + e.getMessage());
			}

			/// Combine all memories with freshness decay applied
			List<MemoryWithScore> scored = new ArrayList<>();
			String cfgObjId = chatConfig.get(FieldNames.FIELD_OBJECT_ID);
			for (BaseRecord mem : pairMemories) {
				scored.add(new MemoryWithScore(mem, applyFreshnessDecay(mem, cfgObjId), 1));
			}
			for (BaseRecord mem : charMemories) {
				scored.add(new MemoryWithScore(mem, applyFreshnessDecay(mem, cfgObjId), 2));
			}
			for (BaseRecord mem : semanticMemories) {
				scored.add(new MemoryWithScore(mem, applyFreshnessDecay(mem, cfgObjId), 3));
			}

			/// Sort by effective importance descending
			scored.sort((a, b) -> Double.compare(b.effectiveImportance, a.effectiveImportance));

			/// Phase 2 (ConversationQualityPlan): recency penalty + MMR rerank + dedup.
			/// - Recency penalty down-weights memories created within the last
			///   memoryRecencyHalfLifeMinutes (still likely on the wire, no need to re-inject).
			///   Memories with importance >= memoryEssentialImportance are exempt.
			/// - MMR rerank prefers diverse candidates over near-duplicates of already-picked ones.
			/// - Dedup drops any final near-duplicate that survived MMR.
			scored = applyPhase2Rescoring(scored);

			/// Budget-allocated type-prioritized injection
			java.util.Map<String, Double> typeBudgetRatios = new java.util.LinkedHashMap<>();
			typeBudgetRatios.put("RELATIONSHIP", 0.40);
			typeBudgetRatios.put("FACT", 0.25);
			typeBudgetRatios.put("DECISION", 0.10);
			typeBudgetRatios.put("DISCOVERY", 0.10);
			typeBudgetRatios.put("EMOTION", 0.15);

			McpContextBuilder ctxBuilder = new McpContextBuilder();
			List<String> relationshipSummaries = new ArrayList<>();
			List<String> factSummaries = new ArrayList<>();
			List<String> decisionSummaries = new ArrayList<>();
			List<String> emotionSummaries = new ArrayList<>();
			/// Phase 0 (ConversationQualityPlan): every memory that ends up
			/// in the wire context gets its `summary` (or `content` fallback)
			/// captured here. getLastInjectedMemorySummaries() exposes this
			/// so tests/evaluators can compute memUtil after the LLM turn.
			List<String> injectedThisTurn = new ArrayList<>();
			/// Phase 4 (ConversationQualityPlan): parallel list of included
			/// memories in pick order — fed to MemoryFormatter.asSystemSection
			/// when the memory.recall step's memoryInjectionStyle == "systemSection".
			List<MemoryFormatter.MemoryDraft> injectedDrafts = new ArrayList<>();
			String lastSessionText = "";
			int totalIncluded = 0;
			int tokensUsed = 0;
			/// Layer 3 (similarity to the latest user message) goes into a wire-only note just before that
			/// message unless chatConfig.memoryRecallInSystemPrompt is true. Keeps per-turn recall next to
			/// the turn it informs and keeps the system prompt stable across turns.
			boolean recallInSystem = memoryParams.getBoolean(ChatMemoryParams.P_RECALL_IN_SYSTEM);
			List<MemoryFormatter.MemoryDraft> recallDrafts = new ArrayList<>();
			int systemIncluded = 0;

			long id1 = Math.min(sysId, usrId);
			long id2 = Math.max(sysId, usrId);
			/// Dates and ages on recalled memories are shown in the sender's browser zone (ChatClock, 2026-12-28).
			java.time.ZoneId memZone = getClientZone();

			logger.info("Memory budget allocation: total=" + memoryBudget + " tokens, scored=" + scored.size() + " memories");

			/// First pass: allocate by type budget
			for (java.util.Map.Entry<String, Double> entry : typeBudgetRatios.entrySet()) {
				String targetType = entry.getKey();
				int typeBudget = (int)(memoryBudget * entry.getValue());
				int typeTokensUsed = 0;

				for (MemoryWithScore ms : scored) {
					if (ms.included) continue;
					String memType = getMemoryType(ms.memory);
					if (!targetType.equals(memType)) continue;

					String content = ms.memory.get("content");
					if (content == null) continue;

					int memTokens = estimateTokens(content);
					if (typeTokensUsed + memTokens > typeBudget || tokensUsed + memTokens > memoryBudget) {
						logger.info("Memory skipped: type=" + memType + " memTokens=" + memTokens + " typeBudget=" + typeBudget + " totalBudget=" + memoryBudget);
						continue;
					}

					ms.included = true;
					typeTokensUsed += memTokens;
					tokensUsed += memTokens;
					totalIncluded++;
					recordInjectedSummary(injectedThisTurn, ms.memory);
					if (!recallInSystem && ms.layer == 3) {
						recallDrafts.add(toMemoryDraft(ms.memory, memType));
						continue;
					}
					systemIncluded++;

					addMemoryToContext(ctxBuilder, ms.memory, id1, id2, memZone);
					categorizeMemory(ms.memory, memType, relationshipSummaries, factSummaries,
						decisionSummaries, emotionSummaries);
					injectedDrafts.add(toMemoryDraft(ms.memory, memType));
				}
			}

			/// Second pass: fill remaining budget with any unclaimed memories by importance
			for (MemoryWithScore ms : scored) {
				if (ms.included) continue;
				String content = ms.memory.get("content");
				if (content == null) continue;
				int memTokens = estimateTokens(content);
				if (tokensUsed + memTokens > memoryBudget) continue;

				ms.included = true;
				tokensUsed += memTokens;
				totalIncluded++;

				String memType = getMemoryType(ms.memory);
				recordInjectedSummary(injectedThisTurn, ms.memory);
				if (!recallInSystem && ms.layer == 3) {
					recallDrafts.add(toMemoryDraft(ms.memory, memType));
					continue;
				}
				systemIncluded++;
				addMemoryToContext(ctxBuilder, ms.memory, id1, id2, memZone);
				categorizeMemory(ms.memory, memType, relationshipSummaries, factSummaries,
					decisionSummaries, emotionSummaries);
				injectedDrafts.add(toMemoryDraft(ms.memory, memType));

				if ("OUTCOME".equals(memType) || "EVENT".equals(memType)) {
					String summary = ms.memory.get("summary");
					String displayText = content != null && !content.isEmpty() ? content : summary;
					lastSessionText = displayText;
				}
			}

			// Set categorized memory thread-locals for PromptUtil template variables
			PromptUtil.setMemoryRelationship(String.join("; ", relationshipSummaries));
			PromptUtil.setMemoryFacts(String.join("; ", factSummaries));
			PromptUtil.setMemoryDecisions(String.join("; ", decisionSummaries));
			PromptUtil.setMemoryEmotions(String.join("; ", emotionSummaries));
			PromptUtil.setMemoryLastSession(lastSessionText);
			/// Count only what the system prompt carries, so it does not change with per-turn recall.
			PromptUtil.setMemoryCount(systemIncluded);

			pendingRecallNote = MemoryFormatter.asRecallNote(recallDrafts, memZone);
			if (!recallDrafts.isEmpty()) {
				logger.info("[MEM-RECALL] " + recallDrafts.size() + " memory(ies) recalled for the latest message go in a wire-only note ("
					+ pendingRecallNote.length() + " chars), not the system prompt");
			}

			/// Phase 13f: Emit recalled event (OI-71)
			logger.info("Recalled " + totalIncluded + " memories (" + tokensUsed + " tokens) for " + id1 + "/" + id2
				+ " (system prompt " + systemIncluded + ", latest-message note " + recallDrafts.size() + ")");
			if (listener != null) {
				listener.onMemoryEvent(user, null, "recalled", String.valueOf(totalIncluded));
			}

			/// Phase 0 (ConversationQualityPlan): publish this turn's
			/// injected summaries. Snapshot to an immutable list so any
			/// concurrent reader sees a consistent view.
			this.lastInjectedMemorySummaries = java.util.Collections.unmodifiableList(
				new ArrayList<>(injectedThisTurn));

			/// Phase 4 (ConversationQualityPlan): select wire format based on
			/// the memory.recall step's memoryInjectionStyle. "systemSection" lands the
			/// retrieved memories as a structured markdown block in the
			/// system prompt; the default "mcp" path emits the MCP context
			/// block (current behaviour).
			String style = memoryParams.getString(ChatMemoryParams.P_INJECTION_STYLE);
			if (style == null || style.isEmpty()) style = "mcp";
			if ("systemSection".equalsIgnoreCase(style)) {
				String section = MemoryFormatter.asSystemSection(injectedDrafts, MemoryFormatter.DEFAULT_GUIDANCE, memZone);
				logger.info("[RETRIEVAL] systemSection: drafts=" + injectedDrafts.size()
					+ " bytes=" + section.length());
				return section;
			}
			return ctxBuilder.build();
		} catch (Exception e) {
			logger.warn("Error retrieving memories: " + e.getMessage());
			return "";
		}
	}

	/// Phase 5.3 (ConversationQualityPlan): pure pressure-deferral decision.
	/// Exposed for unit testing. threshold <= 0 disables the gate.
	public static boolean isUnderPressure(int activeStreamCount, int threshold) {
		return threshold > 0 && activeStreamCount >= threshold;
	}

	/// Package-private accessors for tests — let TestChatMemoryPipeline assert
	/// that the trigger captured (or didn't capture) a deferred snapshot
	/// without needing reflection.
	boolean hasPendingMemorySnapshot() { return pendingMemorySnapshot != null; }
	boolean hasPendingKeyframeSnapshot() { return pendingKeyframeSnapshot != null; }
	int getMemoryExtractionEvery() { return memoryParams.getExtractionEvery(); }
	int getKeyFrameEvery() { return keyFrameEvery; }

	/// MemoryKeyframeDecouplingPlan: pure trigger decision for the independent
	/// memory extraction pipeline. Exposed as a static helper so it can be
	/// unit tested without standing up a full Chat instance.
	///
	///   enabled        — the memory.extract step is present and active (false disables outright)
	///   every          — that step's memoryExtractionEvery param (0 disables; n>0 fires
	///                    when msgsSinceLast >= n)
	///   msgSize        — current request.getMessages().size()
	///   lastAt         — workflowInstance.state[step key].lastAt (MemoryMarkerStore; 0 if never run)
	///   introOverhead  — system prompt + assist intro messages to discount
	///                    from the first-trigger calculation (e.g. (assist ? pruneSkip : 0) + 1)
	///
	/// Semantics:
	///   - Disabled (enabled=false OR every<=0) → never trigger.
	///   - Stale state (lastAt > msgSize, e.g. messages pruned) → treat lastAt as 0
	///     so the trigger can fire again rather than getting stuck.
	///   - First trigger uses introOverhead as the effective start so the system
	///     prompt and assist-intro don't get counted as user turns.
	///   - Decision is pure on the comparator (msgSize - effectiveStart) >= every.
	/// ── Memory outcome reporting + bounded retry (2026-12-24) ─────────────────────────────────────
	///
	/// Every way an extraction attempt can end is reported through reportMemoryOutcome: one
	/// "[MEMORY] outcome=… reason=… chat=…" log line, the in-process MemoryDiagnostics last-outcome
	/// map (read by GET /rest/memory/status), and a memoryEvent chirp to the UX ("<reason>|<message>").
	///
	/// checkMemoryExtractionTrigger advances lastMemoryExtractionAt eagerly (other requests run their
	/// own Chat instances, so the in-memory guard cannot stop them). When the deferred launch is then
	/// skipped (LLM under pressure, the async slot or the per-chat lock is held) or the extraction call
	/// fails transiently, retryOrGiveUp rolls the marker back to where the window started so the same
	/// messages are retried on the next turn — at most MAX_MEMORY_RETRIES times per chat config. After
	/// that the window is abandoned (outcome "gaveup") and the counter resets, so a persistent failure
	/// costs one extra attempt per turn for three turns, never a loop. A retry only ever happens on a
	/// later user turn (the trigger runs once per turn), never back-to-back. Deterministic skips (echo,
	/// no character pair, missing prompt) are not retried. The counter is per JVM.
	static final int MAX_MEMORY_RETRIES = 3;
	private static final Map<String, Integer> memoryRetryCounts = new ConcurrentHashMap<>();
	/// Set by extractMemoriesFromText when the extraction produced nothing because of a failure
	/// rather than because the LLM found nothing memorable: {reasonCode, message}.
	private static final ThreadLocal<String[]> memoryExtractionFailure = new ThreadLocal<>();
	/// Why the last forceExtractMemories call on this instance returned nothing: {reasonCode, message}.
	private String[] lastForceExtractReason = null;

	public String[] getLastForceExtractReason() { return lastForceExtractReason; }

	static int getMemoryRetryCount(String chatConfigObjectId) {
		Integer c = chatConfigObjectId == null ? null : memoryRetryCounts.get(chatConfigObjectId);
		return c == null ? 0 : c;
	}

	private String memoryChatOid() {
		return chatConfig != null ? chatConfig.get(FieldNames.FIELD_OBJECT_ID) : null;
	}

	void reportMemoryOutcome(OpenAIRequest req, String outcome, String reason, String message) {
		String oid = memoryChatOid();
		String line = "[MEMORY] outcome=" + outcome + " reason=" + reason + " chat=" + oid + " — " + message;
		if (MemoryDiagnostics.OUTCOME_FAILED.equals(outcome) || MemoryDiagnostics.OUTCOME_GAVE_UP.equals(outcome)) {
			logger.warn(line);
		} else {
			logger.info(line);
		}
		MemoryDiagnostics.recordOutcome(oid, outcome, reason, message);
		if (listener != null) {
			try {
				listener.onMemoryEvent(user, req, outcome, reason + "|" + message);
			} catch (Exception e) {
				logger.warn("memoryEvent notify failed: " + e.getMessage());
			}
		}
	}

	private boolean persistMemoryMarker(int value) {
		try {
			return memoryMarkerStore.set(value);
		} catch (Exception e) {
			logger.warn("Failed to persist the memory extraction marker=" + value + ": " + e.getMessage());
			return false;
		}
	}

	/// Roll the marker back for a retry, or abandon the window after MAX_MEMORY_RETRIES attempts.
	/// Returns true when the window will be retried.
	boolean retryOrGiveUp(OpenAIRequest req, int startIdx, String reason, String message, boolean failure) {
		String oid = memoryChatOid();
		int attempt = (oid != null) ? memoryRetryCounts.merge(oid, 1, Integer::sum) : MAX_MEMORY_RETRIES + 1;
		if (attempt <= MAX_MEMORY_RETRIES) {
			boolean rolled = persistMemoryMarker(startIdx);
			reportMemoryOutcome(req, failure ? MemoryDiagnostics.OUTCOME_FAILED : MemoryDiagnostics.OUTCOME_SKIPPED, reason,
				message + (rolled ? " — will retry these messages next turn (attempt " + attempt + "/" + MAX_MEMORY_RETRIES + ")"
					: " — could not roll the extraction marker back, so these messages will not be retried"));
			return rolled;
		}
		if (oid != null) memoryRetryCounts.remove(oid);
		reportMemoryOutcome(req, MemoryDiagnostics.OUTCOME_GAVE_UP, reason,
			message + " — gave up on these messages after " + MAX_MEMORY_RETRIES + " attempts; extraction continues with the next window");
		return false;
	}

	private void clearMemoryRetries() {
		String oid = memoryChatOid();
		if (oid != null) memoryRetryCounts.remove(oid);
	}

	public static boolean shouldExtractMemory(boolean enabled, int every, int msgSize, int lastAt, int introOverhead) {
		if (!enabled) return false;
		if (every <= 0) return false;
		if (msgSize <= 0) return false;
		int saneLastAt = (lastAt < 0 || lastAt > msgSize) ? 0 : lastAt;
		int safeIntro = introOverhead < 0 ? 0 : introOverhead;
		int effectiveStart = saneLastAt > 0 ? saneLastAt : safeIntro;
		int sinceLast = msgSize - effectiveStart;
		return sinceLast >= every;
	}

	/// Phase 5.2 (ConversationQualityPlan): attempt to acquire the unified
	/// async-LLM slot for this chatConfig. Returns true if acquired (caller
	/// MUST release in a finally block), false if another type is already
	/// running or the gate is disabled by config.
	///
	/// When chatConfig.asyncLLMSerializeAllPerChat is false, the slot is
	/// not used and this returns true unconditionally (each call type's
	/// own lock still protects against intra-type duplication).
	public boolean tryAcquireAsyncLLMSlot(String kind) {
		boolean serialize = true;
		if (chatConfig != null) {
			try {
				Object v = chatConfig.get("asyncLLMSerializeAllPerChat");
				if (v instanceof Boolean) serialize = (Boolean) v;
			} catch (Exception ignore) { /* default true */ }
		}
		if (!serialize) return true;
		String cfgOid = chatConfig != null ? chatConfig.get(FieldNames.FIELD_OBJECT_ID) : null;
		if (cfgOid == null) return true;
		boolean acquired = asyncLLMSlots.tryAcquire(cfgOid, kind, System.currentTimeMillis());
		if (!acquired) {
			String holder = asyncLLMSlots.currentHolder(cfgOid);
			logger.info("[ASYNC-SLOT] " + kind + " blocked — held by " + holder + " (chat " + cfgOid + ")");
		}
		return acquired;
	}

	/// Phase 5.2: release the unified async-LLM slot for this chatConfig.
	/// Safe to call even if the slot wasn't held.
	public void releaseAsyncLLMSlot() {
		String cfgOid = chatConfig != null ? chatConfig.get(FieldNames.FIELD_OBJECT_ID) : null;
		asyncLLMSlots.release(cfgOid);
	}

	/// Phase 5.3 (ConversationQualityPlan): defer async extraction work when
	/// Ollama is busy. Returns true if the caller should bail out.
	/// `kind` is just for log identification — "keyframe" / "interaction" /
	/// "compliance" / "autotune" / "titleIcon".
	///
	/// Uses `getActiveLLMCallCount()` so the threshold sees BOTH streaming
	/// chat/extraction calls AND synchronous embedding / keyword / topic
	/// calls. Previously only streams were counted, so embedding pressure
	/// was invisible to the deferral gate.
	public boolean shouldDeferForPressure(String kind) {
		int threshold = 4;
		if (chatConfig != null) {
			try {
				Object v = chatConfig.get("deferralPressureThreshold");
				if (v instanceof Number) threshold = ((Number) v).intValue();
			} catch (Exception ignore) { /* default */ }
		}
		int active = LLMConnectionManager.getActiveLLMCallCount();
		if (isUnderPressure(active, threshold)) {
			logger.info("[DEFER] " + kind + " skipped — LLM under pressure (active="
				+ active + " >= threshold=" + threshold + ", labels="
				+ LLMConnectionManager.snapshotActiveLLMCalls().values() + ")");
			return true;
		}
		return false;
	}

	/// Phase 4 (ConversationQualityPlan): adapt a memory BaseRecord to the
	/// pure MemoryFormatter.MemoryDraft shape. Safe against missing fields.
	private static MemoryFormatter.MemoryDraft toMemoryDraft(BaseRecord memory, String memType) {
		String summary = null;
		String content = null;
		int importance = 5;
		try { summary = memory.get("summary"); } catch (Exception ignore) {}
		try { content = memory.get("content"); } catch (Exception ignore) {}
		java.util.Date created = null;
		try { created = memory.get(FieldNames.FIELD_CREATED_DATE); } catch (Exception ignore) {}
		try {
			Object imp = memory.get("importance");
			if (imp instanceof Number) importance = ((Number) imp).intValue();
		} catch (Exception ignore) {}
		return new MemoryFormatter.MemoryDraft(memType, summary, content, importance, created);
	}

	/// Phase 0 (ConversationQualityPlan): record the summary (preferred)
	/// or content (fallback) of an injected memory.
	private static void recordInjectedSummary(List<String> out, BaseRecord memory) {
		if (memory == null) return;
		String s = null;
		try { s = memory.get("summary"); } catch (Exception ignore) {}
		if (s == null || s.isEmpty()) {
			try { s = memory.get("content"); } catch (Exception ignore) {}
		}
		if (s != null && !s.isEmpty()) out.add(s);
	}

	/// Phase 0 (ConversationQualityPlan): snapshot of summaries that were
	/// injected on the most recent retrieveRelevantMemories call.
	/// Returns empty list if no retrieval has run or no memories matched.
	public List<String> getLastInjectedMemorySummaries() {
		return lastInjectedMemorySummaries;
	}

	/// Phase 2 (ConversationQualityPlan): apply recency penalty, MMR
	/// reranking, and similarity-based dedup to a freshness-adjusted
	/// candidate list. Returns a new list ordered for type-budget pickup.
	/// All three steps are individually disable-able via chatConfig fields.
	private List<MemoryWithScore> applyPhase2Rescoring(List<MemoryWithScore> scored) {
		if (scored == null || scored.isEmpty()) return scored;

		double halfLifeMin = memoryParams.getDouble(ChatMemoryParams.P_HALF_LIFE);
		double mmrLambda = memoryParams.getDouble(ChatMemoryParams.P_MMR_LAMBDA);
		int essentialImp = memoryParams.getInt(ChatMemoryParams.P_ESSENTIAL);
		double dedupSim = memoryParams.getDouble(ChatMemoryParams.P_DEDUP);

		/// Fully disabled — return as-is.
		if (halfLifeMin <= 0.0 && mmrLambda >= 1.0 && dedupSim >= 1.0) return scored;

		long nowMs = System.currentTimeMillis();
		List<MemoryRetrievalScorer.ScoredMemory> sm = new ArrayList<>();
		for (MemoryWithScore ms : scored) {
			String content = null;
			try { content = ms.memory.get("content"); } catch (Exception ignore) {}
			if (content == null) content = "";
			int impv = 5;
			try {
				Object imp = ms.memory.get("importance");
				if (imp instanceof Number) impv = ((Number) imp).intValue();
			} catch (Exception ignore) {}
			long created = 0L;
			try {
				java.util.Date d = ms.memory.get(FieldNames.FIELD_CREATED_DATE);
				if (d != null) created = d.getTime();
			} catch (Exception ignore) {}
			sm.add(new MemoryRetrievalScorer.ScoredMemory(
				content, impv, created, ms.effectiveImportance, ms));
		}

		MemoryRetrievalScorer.applyRecencyPenalty(sm, nowMs, halfLifeMin, essentialImp);

		java.util.function.BiFunction<String, String, Double> simFn =
			(a, b) -> ConversationQualityMetrics.shingleJaccard(a, b, 3);
		String qText = pendingUserMessage != null ? pendingUserMessage : "";

		List<MemoryRetrievalScorer.ScoredMemory> reranked = MemoryRetrievalScorer.mmrRerank(
			sm, qText, sm.size(), mmrLambda, simFn);

		List<MemoryRetrievalScorer.ScoredMemory> deduped = MemoryRetrievalScorer.dedupBySimilarity(
			reranked, dedupSim, simFn);

		List<MemoryWithScore> out = new ArrayList<>();
		for (MemoryRetrievalScorer.ScoredMemory s : deduped) {
			MemoryWithScore orig = (MemoryWithScore) s.payload;
			out.add(new MemoryWithScore(orig.memory, s.score, orig.layer));
		}
		logger.info("[RETRIEVAL] phase2: before=" + scored.size()
			+ " afterDedup=" + out.size()
			+ " halfLife=" + halfLifeMin
			+ " lambda=" + mmrLambda
			+ " essentialImp=" + essentialImp
			+ " dedupSim=" + dedupSim);
		return out;
	}

	/// Helper: get memoryType string from a memory record, defaulting to "NOTE".
	private static String getMemoryType(BaseRecord memory) {
		Object mt = memory.get("memoryType");
		return mt != null ? mt.toString() : "NOTE";
	}

	/// Helper: add a memory record to the MCP context builder.
	private static void addMemoryToContext(McpContextBuilder ctxBuilder, BaseRecord memory, long id1, long id2, java.time.ZoneId zone) {
		String content = memory.get("content");
		String summary = memory.get("summary");
		String memoryType = getMemoryType(memory);
		String objId = memory.hasField(FieldNames.FIELD_OBJECT_ID) ? memory.get(FieldNames.FIELD_OBJECT_ID) : null;
		String uri = "am7://memory/" + id1 + "/" + id2 + (objId != null ? "/" + objId : "");
		/// HashMap, not Map.of: Map.of throws on a null value (importance can be absent).
		Map<String, Object> data = new HashMap<>();
		data.put("content", content != null ? content : "");
		data.put("summary", summary != null ? summary : "");
		data.put("memoryType", memoryType);
		data.put("importance", memory.get("importance"));
		/// When it was recorded, absolute and relative to now (2026-12-28), so the model can order and age it.
		java.util.Date created = null;
		try { created = memory.get(FieldNames.FIELD_CREATED_DATE); } catch (Exception ignore) {}
		if (created != null) {
			data.put("createdDate", java.time.ZonedDateTime.ofInstant(created.toInstant(), zone).toLocalDate().toString());
			data.put("when", ChatClock.whenLabel(created, zone));
		}
		ctxBuilder.addResource(uri, "urn:am7:narrative:memory", data, true);
	}

	/// Helper: categorize a memory into the appropriate summary list for template variables.
	private static void categorizeMemory(BaseRecord memory, String memoryType,
			List<String> relationship, List<String> facts, List<String> decisions, List<String> emotions) {
		String summary = memory.get("summary");
		String content = memory.get("content");
		/// Full content first (summary is a fixed-length cut of it); see MemoryFormatter.MemoryDraft.displayText.
		String displayText = content != null && !content.isEmpty() ? content : (summary != null ? summary : "");
		if (displayText.isEmpty()) return;

		switch (memoryType) {
			case "RELATIONSHIP":
				relationship.add(displayText);
				break;
			case "FACT":
			case "NOTE":
			case "INSIGHT":
				facts.add(displayText);
				break;
			case "DECISION":
				decisions.add(displayText);
				break;
			case "DISCOVERY":
				decisions.add(displayText);
				break;
			case "EMOTION":
				emotions.add(displayText);
				break;
			default:
				facts.add(displayText);
				break;
		}
	}

	/// Phase 14c: Apply freshness decay to memory importance at query time.
	/// Memories are not modified — decay is applied only for ranking during reconstitution.
	/// - Recent (same conversation): Full importance
	/// - Moderate (< 7 days): importance × 0.7
	/// - Old (> 30 days): importance × 0.4
	/// - Pinned (importance = 10): Never decay
	private double applyFreshnessDecay(BaseRecord memory, String currentConversationId) {
		int importance = memory.get("importance");
		if (importance >= 10) {
			return importance; // Pinned — never decay
		}

		String memConvId = memory.get("conversationId");
		if (memConvId != null && memConvId.equals(currentConversationId)) {
			return importance; // Same conversation — full weight
		}

		/// Use createdDate to approximate age
		try {
			java.util.Date created = memory.get(FieldNames.FIELD_CREATED_DATE);
			if (created != null) {
				long ageMs = System.currentTimeMillis() - created.getTime();
				long ageDays = ageMs / (1000L * 60 * 60 * 24);
				if (ageDays > 30) {
					return importance * 0.4; // Old
				} else if (ageDays > 7) {
					return importance * 0.7; // Moderate
				}
			}
		} catch (Exception e) {
			// Fall through to default
		}

		return importance;
	}

	/// Phase 14c: Rough token estimate — ~4 chars per token for English text.
	private static int estimateTokens(String text) {
		if (text == null) return 0;
		return Math.max(1, text.length() / 4);
	}

	/// Phase 14c: Internal scoring wrapper for memory budget allocation.
	private static class MemoryWithScore {
		final BaseRecord memory;
		final double effectiveImportance;
		final int layer; // 1=pair, 2=character, 3=semantic
		boolean included = false;

		MemoryWithScore(BaseRecord memory, double effectiveImportance, int layer) {
			this.memory = memory;
			this.effectiveImportance = effectiveImportance;
			this.layer = layer;
		}
	}

	public OpenAIRequest getChatPrompt() {
		String model = null;
		if (chatConfig != null) {
			model = chatConfig.get("model");
		}
		return getChatPrompt(model);
	}

	/// Re-inject memory thread-locals before each template processing call.
	/// buildMemoryReplacements() consumes (removes) thread-locals on first use,
	/// so they must be re-set before each PromptUtil/PromptTemplateComposer call.
	private void injectMemoryThreadLocals(String memoryCtx) {
		if (memoryCtx != null && !memoryCtx.isEmpty()) {
			PromptUtil.setMemoryContext(memoryCtx);
		}
	}

	public OpenAIRequest getChatPrompt(String model) {

		OpenAIRequest req = newRequest(model);
		BaseRecord systemChar = null;
		BaseRecord userChar = null;
		String assist = null;
		String userTemp = null;
		String sysTemp = null;
		boolean useAssist = false;
		/// Memory context string saved locally — thread-locals are consumed on first use,
		/// so we must re-inject before each template processing call.
		String memoryCtx = null;
		if (chatConfig != null) {
			useAssist = chatConfig.get("assist");
			systemChar = ChatParticipants.of(chatConfig).systemCharacter();
			userChar = ChatParticipants.of(chatConfig).userCharacter();

			// Phase 2: Retrieve memory context before template processing
			memoryCtx = retrieveRelevantMemories(systemChar, userChar);
			logger.info("getChatPrompt: memoryCtx length=" + (memoryCtx != null ? memoryCtx.length() : "null"));
		}
		/// Use instance promptTemplate (from chatRequest); fall back to chatConfig for backward compat
		BaseRecord effectivePromptTemplate = this.promptTemplate;
		if (effectivePromptTemplate == null && chatConfig != null) {
			effectivePromptTemplate = chatConfig.get("promptTemplate");
		}
		if (effectivePromptTemplate != null) {
			IOSystem.getActiveContext().getReader().populate(effectivePromptTemplate);
		}

		if (effectivePromptTemplate != null) {
			/// Use structured template format via PromptTemplateComposer
			/// The chatConfig always goes to the composer (see refreshSystemPrompt); templates decide character text.
			/// System template first — inject memory thread-locals before each call
			Map<String, Object> condVars = promptConditionVars(true);
			injectMemoryThreadLocals(memoryCtx);
			sysTemp = PromptTemplateComposer.composeSystem(effectivePromptTemplate, promptConfig, chatConfig, condVars);
			if (useAssist) {
				injectMemoryThreadLocals(memoryCtx);
				assist = PromptTemplateComposer.composeAssistant(effectivePromptTemplate, promptConfig, chatConfig, condVars);
				warnEmptyAssistantIntro(effectivePromptTemplate, assist);
				injectMemoryThreadLocals(memoryCtx);
				userTemp = PromptTemplateComposer.composeUser(effectivePromptTemplate, promptConfig, chatConfig, condVars);
			}
		} else if (promptConfig != null) {
			/// System template FIRST so ${memory.context} resolves before thread-local is consumed
			injectMemoryThreadLocals(memoryCtx);
			sysTemp = PromptUtil.getSystemChatPromptTemplate(promptConfig, chatConfig);
			if (useAssist) {
				injectMemoryThreadLocals(memoryCtx);
				assist = PromptUtil.getAssistChatPromptTemplate(promptConfig, chatConfig);
				injectMemoryThreadLocals(memoryCtx);
				userTemp = PromptUtil.getUserChatPromptTemplate(promptConfig, chatConfig);
			}
		}

		setLlmSystemPrompt(sysTemp);
		req = newRequest(model);
		setPruneSkip(2);
		if (userTemp != null && userTemp.length() > 0) {
			newMessage(req, userTemp);
		}
		if (assist != null && assist.length() > 0) {
			setPruneSkip(3);
			newMessage(req, assist, assistantRole);
		}

		return req;
	}

	public void applyChatOptions(OpenAIRequest req) {
		/// KI-72: hand over BOTH axes. serviceType keeps owning the transport-shaped decisions; the
		/// upstream family owns the Ollama extension parameters. getUpstream() (not the bare field)
		/// so an instance configured only via setServiceType still behaves as it always did.
		ChatUtil.applyChatOptions(req, chatConfig, serviceType, getUpstream());
	}

}
