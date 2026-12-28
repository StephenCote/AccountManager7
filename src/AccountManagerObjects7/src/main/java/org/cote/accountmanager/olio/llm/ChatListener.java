package org.cote.accountmanager.olio.llm;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.cote.accountmanager.io.IOSystem;
import org.cote.accountmanager.io.Query;
import org.cote.accountmanager.io.QueryUtil;
import org.cote.accountmanager.olio.GameUtil;
import org.cote.accountmanager.olio.llm.policy.ResponsePolicyEvaluator.PolicyEvaluationResult;
import org.cote.accountmanager.olio.schema.OlioModelNames;
import org.cote.accountmanager.record.BaseRecord;
import org.cote.accountmanager.schema.FieldNames;

public class ChatListener implements IChatListener {
	private static final Logger logger = LogManager.getLogger(ChatListener.class);
	private static Map<String, Chat> asyncChats = new ConcurrentHashMap<>();
	private static Map<String, OpenAIRequest> asyncRequests = new ConcurrentHashMap<>();
	private static Map<String, Integer> asyncRequestCount = new ConcurrentHashMap<>();
	private static Map<String, Boolean> asyncRequestStop = new ConcurrentHashMap<>();
	/// Pre-fetched chatRequest records for use in async oncomplete (where AccessPoint.find fails)
	private static Map<String, BaseRecord> asyncChatRequestRecords = new ConcurrentHashMap<>();
	/// Phase 9: Track stream futures for forced cancellation failover
	private static Map<String, CompletableFuture<?>> asyncStreamFutures = new ConcurrentHashMap<>();
	/// Phase 12: OI-27 — Track response body streams for server-side abort on cancel
	private static Map<String, java.net.http.HttpResponse<?>> asyncHttpResponses = new ConcurrentHashMap<>();
	/// Dedupe per-oid "not found in async requests" warnings — stream callbacks
	/// (onupdate especially) can fire many times for a single stale oid, which
	/// otherwise floods the log with N copies of the same WARN. The set is
	/// cleared along with the rest of the per-oid state in clearCache.
	private static java.util.Set<String> warnedMissingOids = java.util.concurrent.ConcurrentHashMap.newKeySet();
	private static final int FAILOVER_SECONDS = 5;

	private static void warnMissingOidOnce(String location, String oid) {
		if (warnedMissingOids.add(oid)) {
			logger.warn("OpenAIRequest object id not found in async requests (" + location + "): " + oid);
		}
	}
	private boolean deferRemote = false;
	private int maximumResponseTokens = -1;
	private List<IChatHandler> handlers = new CopyOnWriteArrayList<>();
	
	public ChatListener() {
		
	}
	
	@Override
	public void addChatHandler(IChatHandler handler) {
		handlers.add(handler);
	}
	
	
	public boolean isDeferRemote() {
		return deferRemote;
	}



	public void setDeferRemote(boolean deferRemote) {
		this.deferRemote = deferRemote;
	}

	private void clearCache(String oid) {
		asyncRequests.remove(oid);
		asyncRequestCount.remove(oid);
		asyncRequestStop.remove(oid);
		asyncChats.remove(oid);
		asyncStreamFutures.remove(oid);
		asyncHttpResponses.remove(oid);
		asyncChatRequestRecords.remove(oid);
		warnedMissingOids.remove(oid);
	}

	/// Phase 9: Register a stream future for failover cancellation
	public void registerStreamFuture(String oid, CompletableFuture<?> future) {
		if (oid != null && future != null) {
			asyncStreamFutures.put(oid, future);
		}
	}

	/// Phase 12: OI-27 — Register HTTP response for server-side abort on cancel
	public void registerHttpResponse(String oid, java.net.http.HttpResponse<?> response) {
		if (oid != null && response != null) {
			asyncHttpResponses.put(oid, response);
		}
	}


	@Override
	public OpenAIRequest sendMessageToServer(BaseRecord user, ChatRequest chatReq) {
		logger.info("sendMessageToServer");
		if(chatReq.getUid() == null) {
			logger.warn("A uid is required for every chat");
			return null;
		}
		if(ChatUtil.getChatTrack().contains(chatReq.getUid())) {
			logger.warn("Uid already used in a chat");
			return null;
		}

		/// Admission FIRST: find as the caller -> not found -> OpenAIRequest -> [stop] exempt -> llm switch.
		/// Nothing is tracked (chat uid, async request records) until a request is admitted.
		ChatUtil.ChatAdmission adm = ChatUtil.admitChatRequest(user, chatReq.get(FieldNames.FIELD_OBJECT_ID),
			chatReq.get(FieldNames.FIELD_MESSAGE), chatReq.get(FieldNames.FIELD_DATA));
		if(adm.getStatus() == ChatUtil.ChatAdmission.Status.NOT_FOUND) {
			logger.warn("Chat request not found");
			return null;
		}
		OpenAIRequest req = adm.getRequest();
		if(req == null) {
			logger.error("Failed to create OpenAIRequest from chat request.");
			return null;
		}
		ChatRequest vChatReq = adm.getChatRequest();

		String oid = req.get(FieldNames.FIELD_OBJECT_ID);
		if (oid == null || oid.length() == 0) {
			logger.warn("Request does not have an object id");
			return null;
		}
		if(adm.getStatus() == ChatUtil.ChatAdmission.Status.DISABLED) {
			/// The llm switch is off: tell the client on the request's own error channel, start nothing.
			logger.warn("[SERVICE-GATE] llm=off: chat refused for " + oid);
			String emsg = adm.getRefusal().getMessage();
			handlers.forEach(h -> h.onChatError(user, req, null, emsg));
			return null;
		}
		ChatUtil.getChatTrack().add(chatReq.getUid());
		logger.info("Chat request object id: " + oid);
		/// Pre-fetch chatRequest for async oncomplete — AccessPoint.find fails in ForkJoinPool
		asyncChatRequestRecords.put(oid, vChatReq);

		if(false == (boolean)req.get("stream")) {
			logger.warn("Chat request is not a stream request - forcing to stream");
			req.setValue("stream", true);
		}
		
		if(vChatReq.getMessage() != null && vChatReq.getMessage().equals("[stop]")) {
			/// [stop] is a control signal, not a chat message — never let it flow
			/// through to continueChat or it will be appended to history as a real
			/// user message and trigger an unwanted LLM turn.
			if (asyncRequests.containsKey(oid)) {
				logger.info("Stopping chat request: " + oid);
				asyncRequestStop.put(oid, true);
			} else {
				logger.info("Stop signal received but no active request for " + oid + " — ignoring");
			}
			return req;
		}
		
		String citRef = "";
		if(vChatReq.getMessage() != null && vChatReq.getMessage().length() > 0) {
			List<String> cits = ChatUtil.getDataCitations(user, req, vChatReq);
			if(cits.size() > 0) {
				citRef = System.lineSeparator() + cits.stream().collect(Collectors.joining(System.lineSeparator()));
			}
		}
		else {
			logger.warn("Chat message is null for " + vChatReq.get(FieldNames.FIELD_NAME));
		}
		
		Chat chat = ChatUtil.getChat(user, vChatReq, deferRemote);
		chat.setListener(this);
		/// Pass chatRequest objectId for title/icon event routing (different from session objectId)
		String chatReqOid = vChatReq.get(FieldNames.FIELD_OBJECT_ID);
		chat.setChatRequestObjectId(chatReqOid);
		/// The browser's zone rides on the incoming (not the stored) request; display only.
		chat.setClientZone(ChatClock.zoneFor(chatReq));

		asyncRequests.put(oid, req);
		asyncRequestCount.put(oid, 0);
		asyncRequestStop.put(oid, false);
		asyncChats.put(oid, chat);

		String citDesc = "";
		if(citRef.length() > 0) {
			String citTpl = (chat.getPromptConfig() != null) ? PromptUtil.getUserCitationTemplate(chat.getPromptConfig(), chat.getChatConfig()) : null;
			if(citTpl == null || citTpl.length() == 0) {
				/// MCP blocks are self-describing; no wrapper needed
				citDesc = citRef + System.lineSeparator();
			}
			else {
			    PromptBuilderContext ctx = new PromptBuilderContext(chat.getPromptConfig(), chat.getChatConfig(), citTpl, true);
			    ctx.replace(TemplatePatternEnumType.USER_QUESTION, vChatReq.getMessage());
			    ctx.replace(TemplatePatternEnumType.USER_CITATION, citRef);
			    citDesc = ctx.template.trim();
			}
		}

		// Inject prior interaction history between the chat characters
		String interactionCtx = "";
		BaseRecord chatCfg = chat.getChatConfig();
		if (chatCfg != null) {
			BaseRecord sysChar = chatCfg.get("systemCharacter");
			BaseRecord userChar = chatCfg.get("userCharacter");
			if (sysChar != null && userChar != null) {
				// Ensure characters are populated enough for history query and formatting
				IOSystem.getActiveContext().getReader().populate(sysChar, new String[] {FieldNames.FIELD_FIRST_NAME, FieldNames.FIELD_OBJECT_ID});
				IOSystem.getActiveContext().getReader().populate(userChar, new String[] {FieldNames.FIELD_FIRST_NAME, FieldNames.FIELD_OBJECT_ID});
				interactionCtx = GameUtil.getInteractionHistoryContext(userChar, sysChar);
				if (interactionCtx.length() > 0) {
					interactionCtx = interactionCtx + System.lineSeparator() + System.lineSeparator();
				}
			}
		}

		String userMessage = vChatReq.getMessage();
		/// Notify chatStart BEFORE continueChat — streaming chunks arrive on an async
		/// thread and can reach the client before chatStart if it fires after.
		handlers.forEach(h -> h.onChatStart(user, chatReq, req));

		chat.continueChat(req, interactionCtx + citDesc + (userMessage != null ? userMessage : ""));
		
		return req;
	}

	@Override
	public ChatRequest getMessage(BaseRecord user, ChatRequest messageRequest) {
		System.out.println("MockWebSocket.getMessage: " + messageRequest);
		return messageRequest;
	}

	@Override
	public boolean isStopStream(OpenAIRequest request) {
		String oid = getRequestId(request);
		if(oid == null) {
			return false;
		}

		if(!asyncRequests.containsKey(oid)) {
            warnMissingOidOnce("isStopStream", oid);
            return false;
        }
		return asyncRequestStop.get(oid);
	}

	@Override
	public void stopStream(OpenAIRequest request) {
		String oid = getRequestId(request);
		if(oid == null) {
			return;
		}

		if(!asyncRequests.containsKey(oid)) {
            warnMissingOidOnce("stopStream", oid);
            return;
        }
		/// Phase 1: Set graceful stop flag (existing behavior)
		asyncRequestStop.put(oid, true);

		/// Phase 12: OI-27 — Close HTTP response body to signal server-side abort
		/// Closing the response body stream closes the TCP connection, which tells
		/// Ollama to stop generation (best-effort — no /api/abort endpoint exists)
		java.net.http.HttpResponse<?> httpResponse = asyncHttpResponses.get(oid);
		if (httpResponse != null && httpResponse.body() instanceof java.util.stream.BaseStream) {
			try {
				((java.util.stream.BaseStream<?, ?>) httpResponse.body()).close();
				logger.info("Closed HTTP response body stream for server-side abort: " + oid);
			} catch (Exception e) {
				logger.warn("Error closing HTTP response body: " + e.getMessage());
			}
		}

		/// Phase 9: Phase 2 — Schedule forced cancellation after failover window
		CompletableFuture<?> streamFuture = asyncStreamFutures.get(oid);
		if (streamFuture != null) {
			CompletableFuture.delayedExecutor(FAILOVER_SECONDS, TimeUnit.SECONDS)
				.execute(() -> {
					if (!streamFuture.isDone()) {
						logger.warn("Force-cancelling hung stream: " + oid);
						streamFuture.cancel(true);
					}
				});
		}
	}
	
	private Set<Integer> warnedRequests = Collections.synchronizedSet(new HashSet<>());
	private String getRequestId(OpenAIRequest request) {
		if (request == null) {
			logger.warn("OpenAIRequest is null");
			return null;
		}

		String oid = request.get(FieldNames.FIELD_OBJECT_ID);
		if(oid == null) {
			int reqHash = System.identityHashCode(request);
			if (warnedRequests.add(reqHash)) {
				logger.warn("OpenAIRequest does not have an object id");
			}
			return null;
		}
		return oid;
	}

	@Override
	public void onupdate(BaseRecord user, OpenAIRequest request, OpenAIResponse response, String message) {
		// logger.info("sendMessageToClient: '" + message + "'");
		String oid = getRequestId(request);
		if(oid == null) {
			return;
		}
		int tokenCount = 0;
		if (!asyncRequests.containsKey(oid)) {
			warnMissingOidOnce("onupdate", oid);
		}
		else {
			tokenCount = asyncRequestCount.get(oid) + 1;
		}
		asyncRequestCount.put(oid, tokenCount);
		if (maximumResponseTokens > -1 && tokenCount >= maximumResponseTokens) {
			logger.info("Maximum response tokens reached for request: " + oid + " (" + tokenCount + ") - Stopping stream");
			stopStream(request);
		}
		handlers.forEach(h -> h.onChatUpdate(user, request, response, message));

	}

	@Override
	public void oncomplete(BaseRecord user, OpenAIRequest request, OpenAIResponse response) {

		String oid = getRequestId(request);
		if(oid == null) {
			return;
		}

		if (!asyncRequests.containsKey(oid)) {
			warnMissingOidOnce("oncomplete", oid);
			return;
		}
		Chat chat = asyncChats.get(oid);

		/// Wrap ALL post-processing in try-finally to guarantee chatComplete always fires.
		/// handleResponse is inside the try block so that even if response parsing fails,
		/// the client's pending state is still cleared via the finally block.
		try {
			chat.handleResponse(request, response, false);

			if(asyncRequestStop.containsKey(oid) && asyncRequestStop.get(oid) == true) {
				List<BaseRecord> msgs = request.get("messages");
				if(msgs != null && msgs.size() > 0) {
					BaseRecord lastMsg = msgs.get(msgs.size() - 1);
					if(lastMsg.get("content") != null) {
						lastMsg.setValue("content", lastMsg.get("content") + System.lineSeparator() + "[interrupted]");
					}
				}
			}

			/// Phase 9: Post-response policy evaluation (streaming mode)
			/// If a mid-stream violation already stopped the stream, use that result;
			/// otherwise run the full post-stream evaluation (heuristic + compliance).
			PolicyEvaluationResult midViolation = chat.getMidStreamViolation();
			PolicyEvaluationResult policyResult;
			if (midViolation != null) {
				logger.info("Using mid-stream policy violation result: " + midViolation.getViolationSummary());
				policyResult = midViolation;
			} else {
				policyResult = chat.evaluateResponsePolicy(request, response);
			}
			if (policyResult != null && !policyResult.isPermitted()) {
				logger.warn("Policy violation in stream response: " + policyResult.getViolationSummary());
				handlers.forEach(h -> h.onPolicyViolation(user, request, response, policyResult));
				/// Phase 13g: Auto-tune after policy violation (streaming mode)
				chat.handleAutotuning(request, policyResult);
			}

			chat.saveSession(request);
			logger.info("Chat session saved for request: " + oid);

			/// Flush deferred keyframe AFTER main response completes (streaming mode).
			/// This prevents the keyframe LLM call from competing with the main response.
			chat.flushPendingKeyframe(request);
			/// MemoryKeyframeDecouplingPlan: flush independent memory extraction.
			chat.flushPendingMemory(request);
			/// Flush deferred interaction extraction (independent of keyframes).
			chat.flushPendingInteraction(request);

			/// Phase 13g: Auto-generate title and icon after first real user+assistant exchange.
			/// Strategy: set a SYNCHRONOUS fallback title immediately (from first user message),
			/// then launch an async LLM call to generate a better title that overrides the fallback.
			/// This guarantees a title is always visible even if the LLM call fails or times out.
			boolean autoTitle = false;
			BaseRecord titleChatCfg = chat.getChatConfig();
			if (titleChatCfg != null) {
				autoTitle = (boolean) titleChatCfg.get("autoTitle");
			}
			int offset = chat.getMessageOffset(request);
			List<BaseRecord> allMsgs = request.get("messages");
			int userMsgCount = 0;
			for (int i = offset; i < allMsgs.size(); i++) {
				String role = allMsgs.get(i).get("role");
				if ("user".equals(role)) userMsgCount++;
			}
			logger.info("Auto-title check (stream): autoTitle=" + autoTitle + " userMsgCount=" + userMsgCount + " offset=" + offset + " totalMsgs=" + allMsgs.size() + " oid=" + oid);
			if (autoTitle && userMsgCount >= 1) {
				/// Use chatRequest pre-fetched in sendMessageToServer (main thread) —
				/// AccessPoint.find fails in ForkJoinPool async threads (AUDIT INVALID)
				BaseRecord chatReqRec = asyncChatRequestRecords.get(oid);
				if (chatReqRec == null) {
					logger.warn("Pre-fetched chatRequest not found for auto-title: " + oid);
				}
				/// OI-97: Skip if title already exists — prevents redundant generation on every exchange.
				/// The check fires on userMsgCount >= 1 (not just == 1) so that if the first attempt
				/// fails (LLM timeout, network error), subsequent exchanges will retry.
				if (chatReqRec != null) {
					String existingTitle = chatReqRec.get("chatTitle");
					if (existingTitle != null && !existingTitle.isEmpty()) {
						logger.info("Title already exists, skipping generation: " + existingTitle);
						chatReqRec = null; // signal to skip
					}
				}
				final BaseRecord titleChatReqRec = chatReqRec;
				if (titleChatReqRec != null) {
					final String chatReqOid = titleChatReqRec.get(FieldNames.FIELD_OBJECT_ID);

					/// Step 1: Set a SYNCHRONOUS fallback title immediately.
					/// This runs on the current thread (before chatComplete fires),
					/// guaranteeing the UX always gets a title even if the LLM call fails.
					String fallbackTitle = chat.deriveFallbackTitle(request);
					String fallbackIcon = "chat";
					logger.info("Setting synchronous fallback title: '" + fallbackTitle + "' icon='" + fallbackIcon + "' chatReqOid=" + chatReqOid);
					if (fallbackTitle != null) {
						try {
							chat.setChatTitle(titleChatReqRec, fallbackTitle);
						} catch (Exception e) {
							logger.warn("Failed to persist fallback title: " + e.getMessage());
						}
						handlers.forEach(h -> h.onChatTitle(user, request, chatReqOid, fallbackTitle));
					}
					try {
						chat.setChatIcon(titleChatReqRec, fallbackIcon);
					} catch (Exception e) {
						logger.warn("Failed to persist fallback icon: " + e.getMessage());
					}
					handlers.forEach(h -> h.onChatIcon(user, request, chatReqOid, fallbackIcon));

					/// Step 2: Launch async LLM call to generate a better title.
					/// If it succeeds, it overrides the fallback. If it fails, the fallback remains.
					/// Phase 5.3 (ConversationQualityPlan): skip when Ollama is under pressure.
					/// Phase 5.2: also skip when another async LLM task holds the unified slot.
					/// The fallback title/icon were already set, so skipping just means the
					/// chat keeps the simpler heuristic naming this round.
					if (!chat.shouldDeferForPressure("titleIcon") && chat.tryAcquireAsyncLLMSlot("titleIcon")) {
					CompletableFuture.runAsync(() -> {
						org.cote.accountmanager.util.LLMConnectionManager.setCurrentCallLabel("titleIcon");
						try {
							logger.info("Generating LLM title/icon for: " + oid + " chatReqOid=" + chatReqOid);
							String[] titleAndIcon = chat.generateChatTitleAndIcon(request);
							String title = titleAndIcon[0];
							String icon = titleAndIcon[1];
							logger.info("LLM title generation result: title='" + title + "' icon='" + icon + "' chatReqOid=" + chatReqOid);
							/// Only override if LLM produced something different from fallback
							if (title != null && !title.equals(fallbackTitle)) {
								chat.setChatTitle(titleChatReqRec, title);
								handlers.forEach(h -> h.onChatTitle(user, request, chatReqOid, title));
							}
							if (icon != null && !icon.equals(fallbackIcon)) {
								chat.setChatIcon(titleChatReqRec, icon);
								handlers.forEach(h -> h.onChatIcon(user, request, chatReqOid, icon));
							}
						} catch (Exception e) {
							logger.warn("Async LLM title/icon generation failed (fallback already set): " + e.getMessage());
						} finally {
							chat.releaseAsyncLLMSlot();
							org.cote.accountmanager.util.LLMConnectionManager.clearCurrentCallLabel();
						}
					});
					}
				}
			}
		} catch (Exception e) {
			logger.error("Post-processing failed in oncomplete for " + oid + ": " + e.getMessage(), e);
		} finally {
			handlers.forEach(h -> h.onChatComplete(user, request, response));
			clearCache(oid);
		}
	}


	@Override
	public boolean isRequesting(OpenAIRequest request) {
		if (request == null) {
			logger.warn("OpenAIRequest is null");
			return false;
		}
		
		String oid = request.get(FieldNames.FIELD_OBJECT_ID);
		if(oid == null) {
			logger.warn("OpenAIRequest does not have an object id");
			return false;
		}
		return asyncRequests.containsKey(oid);
	}



	@Override
	public void onerror(BaseRecord user, OpenAIRequest request, OpenAIResponse response, String msg) {
		logger.error("Error received: " + msg);
		if (request == null) {
			logger.warn("OpenAIRequest is null");
			return;
		}

		String oid = request.get(FieldNames.FIELD_OBJECT_ID);
		if(oid == null) {
			logger.warn("OpenAIRequest does not have an object id");
			return;
		}

		/// Persist the session BEFORE clearing tracking state. The user
		/// message was appended to `request` by Chat.newMessage() right
		/// before the LLM call — if we don't save here, that message is
		/// only in memory and is lost on the next session load (user
		/// reports messages "forgotten" after a timeout in long chats).
		/// If a partial assistant response streamed in before the error,
		/// include it via handleResponse so the conversation has the
		/// content that did arrive.
		try {
			Chat chat = asyncChats.get(oid);
			if (chat != null) {
				if (response != null) {
					BaseRecord respMsg = response.get("message");
					String partial = (respMsg != null) ? respMsg.get("content") : null;
					if (partial != null && !partial.isEmpty()) {
						try { chat.handleResponse(request, response, false); }
						catch (Exception he) { logger.warn("onerror: handleResponse failed: " + he.getMessage()); }
					}
				}
				chat.saveSession(request);
				logger.info("onerror: session saved after error for " + oid);
			} else {
				logger.warn("onerror: no Chat tracked for " + oid + " — cannot save session");
			}
		} catch (Exception saveEx) {
			logger.warn("onerror: failed to save session for " + oid + ": " + saveEx.getMessage(), saveEx);
		}

		handlers.forEach(h -> h.onChatError(user, request, response, msg));
		clearCache(oid);
	}

	/// Phase 13g: Forward title events to handlers (buffer-mode path)
	@Override
	public void onChatTitle(BaseRecord user, OpenAIRequest request, String chatRequestId, String title) {
		handlers.forEach(h -> h.onChatTitle(user, request, chatRequestId, title));
	}

	/// Phase 13g: Forward icon events to handlers
	@Override
	public void onChatIcon(BaseRecord user, OpenAIRequest request, String chatRequestId, String icon) {
		handlers.forEach(h -> h.onChatIcon(user, request, chatRequestId, icon));
	}

	/// Phase 13g: Forward autotune events to handlers
	@Override
	public void onAutotuneEvent(BaseRecord user, OpenAIRequest request, String type, String data) {
		handlers.forEach(h -> h.onAutotuneEvent(user, request, type, data));
	}

	/// Phase 13f: Forward memory events to handlers (OI-71, OI-72)
	@Override
	public void onMemoryEvent(BaseRecord user, OpenAIRequest request, String type, String data) {
		handlers.forEach(h -> h.onMemoryEvent(user, request, type, data));
	}

	/// Forward interaction evaluation events to handlers
	@Override
	public void onInteractionEvent(BaseRecord user, OpenAIRequest request, String data) {
		handlers.forEach(h -> h.onInteractionEvent(user, request, data));
	}

	/// Forward evaluation progress events to handlers
	@Override
	public void onEvalProgress(BaseRecord user, OpenAIRequest request, String phase, String detail) {
		handlers.forEach(h -> h.onEvalProgress(user, request, phase, detail));
	}

	// ── Public static accessors for LLM debug/abort ─────────────────────

	/// Returns the set of all active request OIDs.
	public static Set<String> getActiveRequestIds() {
		return Collections.unmodifiableSet(asyncRequests.keySet());
	}

	/// Returns metadata about an active request for debug display.
	public static Map<String, Object> getRequestInfo(String oid) {
		if (oid == null || !asyncRequests.containsKey(oid)) return null;
		Map<String, Object> info = new HashMap<>();
		info.put("requestId", oid);

		OpenAIRequest req = asyncRequests.get(oid);
		if (req != null) {
			info.put("model", req.getModel());
			info.put("stream", req.isStream());
		}
		Chat chat = asyncChats.get(oid);
		if (chat != null) {
			info.put("serviceType", chat.getServiceType().toString());
		}
		Integer tokenCount = asyncRequestCount.get(oid);
		info.put("tokenCount", tokenCount != null ? tokenCount : 0);

		Boolean stopped = asyncRequestStop.get(oid);
		info.put("stopped", stopped != null && stopped);

		return info;
	}

	/// Returns info for all active requests.
	public static List<Map<String, Object>> getAllActiveRequestInfo() {
		List<Map<String, Object>> result = new ArrayList<>();
		for (String oid : asyncRequests.keySet()) {
			Map<String, Object> info = getRequestInfo(oid);
			if (info != null) result.add(info);
		}
		return result;
	}

	/// Stop all active streams — sets graceful stop flag, closes HTTP connections,
	/// and schedules forced cancellation for each.
	public static void stopAllStreams() {
		Set<String> oids = new HashSet<>(asyncRequests.keySet());
		logger.info("stopAllStreams: aborting " + oids.size() + " listener-tracked request(s)");
		for (String oid : oids) {
			OpenAIRequest req = asyncRequests.get(oid);
			if (req != null) {
				/// Phase 1: Set graceful stop flag
				asyncRequestStop.put(oid, true);

				/// Phase 2: Close HTTP response body stream
				java.net.http.HttpResponse<?> httpResponse = asyncHttpResponses.get(oid);
				if (httpResponse != null && httpResponse.body() instanceof java.util.stream.BaseStream) {
					try {
						((java.util.stream.BaseStream<?, ?>) httpResponse.body()).close();
					} catch (Exception e) {
						logger.warn("stopAllStreams: error closing HTTP body for " + oid + ": " + e.getMessage());
					}
				}

				/// Phase 3: Force-cancel future after failover window
				CompletableFuture<?> streamFuture = asyncStreamFutures.get(oid);
				if (streamFuture != null) {
					CompletableFuture.delayedExecutor(FAILOVER_SECONDS, TimeUnit.SECONDS)
						.execute(() -> {
							if (!streamFuture.isDone()) {
								logger.warn("stopAllStreams: force-cancelling hung stream: " + oid);
								streamFuture.cancel(true);
							}
						});
				}
			}
		}
		/// Also stop all buffer-mode streams (summarization, analysis, etc.)
		Chat.stopAllActive();
	}

	/// Full shutdown — stop all streams and clear all static tracking maps.
	/// Called from RestServiceEventListener on server shutdown.
	public static void shutdown() {
		stopAllStreams();
		asyncChats.clear();
		asyncRequests.clear();
		asyncRequestCount.clear();
		asyncRequestStop.clear();
		asyncChatRequestRecords.clear();
		asyncStreamFutures.clear();
		asyncHttpResponses.clear();
		Chat.shutdown();
	}

}
