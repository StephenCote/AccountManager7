package org.cote.accountmanager.olio.llm;

import java.util.List;
import java.util.stream.Collectors;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.cote.accountmanager.io.IOSystem;
import org.cote.accountmanager.olio.GameUtil;
import org.cote.accountmanager.record.BaseRecord;
import org.cote.accountmanager.schema.FieldNames;
import org.cote.accountmanager.olio.llm.workflow.TurnContext;
import org.cote.accountmanager.olio.llm.workflow.WorkflowEngine;
import org.cote.accountmanager.olio.llm.workflow.WorkflowException;

/// The single chat-turn entry point (ChatWorkflowDesign §4.2, phase W0). REST ({@code ChatService.chat}) runs
/// it in {@link Mode#BUFFER}; the WebSocket path ({@code ChatListener.sendMessageToServer}, reached from
/// {@code WebSocketService.handleChatRequest}) runs it in {@link Mode#STREAM}.
///
/// <b>W0 is a pure move.</b> Each mode executes exactly the steps, in exactly the order, its transport ran
/// before the move; where the two transports differed, the difference is kept and marked below
/// ({@code mode == ...}). Known differences that later phases resolve deliberately, not here:
/// <ul>
///   <li>Interaction history ({@code GameUtil.getInteractionHistoryContext}) is prepended in STREAM only
///       (§4.2: becomes a workflow step, so REST gains it — Q6).</li>
///   <li>A refused (llm switch off) turn throws {@code ServiceDisabledException} in BUFFER (REST maps it to
///       503) and is reported on the transport's error channel in STREAM.</li>
///   <li>BUFFER handles a [stop] by admission status and returns the stored response; STREAM checks the
///       message text and signals the running stream.</li>
/// </ul>
/// No ThreadLocal is introduced here; everything a turn needs travels on the call.
public final class ChatTurnRunner {

	private static final Logger logger = LogManager.getLogger(ChatTurnRunner.class);

	public enum Mode {
		/// Blocking turn: forces stream off and returns the stored ChatResponse.
		BUFFER,
		/// Streaming turn: forces stream on; chunks and completion are delivered to the Chat listener.
		STREAM
	}

	/// STREAM-mode side effects that belong to the WebSocket transport (ChatListener's async maps and its
	/// handlers). BUFFER mode takes none.
	public interface StreamTransport {
		/// The llm switch is off: report on the request's own error channel.
		void onRefused(BaseRecord user, OpenAIRequest req, String message);
		/// Admitted and tracked: pre-fetch the chatRequest for async completion.
		void onAdmitted(String oid, ChatRequest storedChatRequest);
		/// A [stop] control message: signal the running stream (if any).
		void onStop(String oid);
		/// The Chat was just built: attach the transport's listener.
		void attach(Chat chat);
		/// Chat fully configured (chatRequest objectId, client zone): register the async request state.
		void onChatReady(String oid, OpenAIRequest req, Chat chat);
		/// Immediately before continueChat, so the client sees chatStart before the first chunk.
		void onChatStart(BaseRecord user, ChatRequest incoming, OpenAIRequest req);
	}

	public static final class TurnResult {
		public enum Status {
			/// uid missing or already used.
			INVALID,
			/// admission found no chatRequest for the caller.
			NOT_FOUND,
			/// STREAM: no OpenAIRequest, or one without an objectId.
			NO_REQUEST,
			/// STREAM: the llm switch is off (reported via StreamTransport.onRefused).
			REFUSED,
			/// a [stop] control message was handled; no LLM turn ran.
			STOPPED,
			/// ChatUtil.getChat returned no Chat (STREAM: reported via StreamTransport.onRefused); no LLM turn ran.
			NO_CHAT,
			/// the turn ran (BUFFER: completed; STREAM: started).
			RAN,
			/// STREAM: the workflow could not be resolved, was invalid, or a step with onError=fail failed (reported via
			/// StreamTransport.onRefused). BUFFER throws the WorkflowException instead.
			WORKFLOW_ERROR
		}
		private final Status status;
		private final OpenAIRequest request;
		private final ChatResponse response;
		private final WorkflowException error;
		TurnResult(Status status, OpenAIRequest request, ChatResponse response) {
			this(status, request, response, null);
		}
		TurnResult(Status status, OpenAIRequest request, ChatResponse response, WorkflowException error) {
			this.status = status;
			this.request = request;
			this.response = response;
			this.error = error;
		}
		/// WORKFLOW_ERROR only.
		public WorkflowException getError() { return error; }
		public Status getStatus() { return status; }
		/// The session OpenAIRequest (null for INVALID / NOT_FOUND and some NO_REQUEST cases).
		public OpenAIRequest getRequest() { return request; }
		/// BUFFER only: the stored ChatResponse after the turn (or for STOPPED, unchanged). May be null.
		public ChatResponse getResponse() { return response; }
	}

	private ChatTurnRunner() {}

	/// Run one turn.
	///
	/// @param user the requesting user (already authenticated by the transport)
	/// @param chatReq the incoming chatRequest as sent by the client (carries uid, message, client zone)
	/// @param deferRemote the deployment's remote-task deferral setting, passed to {@code ChatUtil.getChat}
	/// @param mode BUFFER (REST) or STREAM (WebSocket)
	/// @param transport required for STREAM, ignored for BUFFER
	/// @throws org.cote.accountmanager.exceptions.ServiceDisabledException BUFFER only, when the llm switch is off
	public static TurnResult run(BaseRecord user, ChatRequest chatReq, boolean deferRemote, Mode mode, StreamTransport transport) {
		if(mode == Mode.STREAM && transport == null) {
			throw new IllegalArgumentException("STREAM mode requires a StreamTransport");
		}
		if(chatReq.getUid() == null) {
			logger.warn("A uid is required for every chat");
			return new TurnResult(TurnResult.Status.INVALID, null, null);
		}
		if(ChatUtil.getChatTrack().contains(chatReq.getUid())) {
			logger.warn("Uid already used in a chat");
			return new TurnResult(TurnResult.Status.INVALID, null, null);
		}

		/// Shared admission (ChatUtil): find as caller -> not found -> OpenAIRequest -> [stop] exempt -> llm switch.
		/// Nothing is tracked (chat uid, async request records) until a request is admitted.
		ChatUtil.ChatAdmission adm = ChatUtil.admitChatRequest(user, chatReq.get(FieldNames.FIELD_OBJECT_ID),
			chatReq.get(FieldNames.FIELD_MESSAGE), chatReq.get(FieldNames.FIELD_DATA));
		if(adm.getStatus() == ChatUtil.ChatAdmission.Status.NOT_FOUND) {
			if(mode == Mode.STREAM) {
				logger.warn("Chat request not found");
			}
			return new TurnResult(TurnResult.Status.NOT_FOUND, null, null);
		}

		OpenAIRequest req = adm.getRequest();
		ChatRequest vChatReq = adm.getChatRequest();
		String oid = null;

		if(mode == Mode.BUFFER) {
			/// 503 via ServiceDisabledExceptionMapper. The uid is tracked only after admission.
			adm.throwIfRefused();
			ChatUtil.getChatTrack().add(chatReq.getUid());
			if(adm.getStatus() == ChatUtil.ChatAdmission.Status.STOP) {
				/// [stop] is a control signal: the blocking turn has nothing to stop and must not send
				/// "[stop]" to the model as a user message. Return the stored response unchanged.
				return new TurnResult(TurnResult.Status.STOPPED, req, ChatUtil.getChatResponse(user, req, vChatReq));
			}
			/// The blocking turn must wait for the response; streaming is the WebSocket path's job.
			/// Force buffer mode regardless of chatConfig.stream.
			if(req != null) {
				req.setStream(false);
			}
		}
		else {
			if(req == null) {
				logger.error("Failed to create OpenAIRequest from chat request.");
				return new TurnResult(TurnResult.Status.NO_REQUEST, null, null);
			}
			oid = req.get(FieldNames.FIELD_OBJECT_ID);
			if (oid == null || oid.length() == 0) {
				logger.warn("Request does not have an object id");
				return new TurnResult(TurnResult.Status.NO_REQUEST, req, null);
			}
			if(adm.getStatus() == ChatUtil.ChatAdmission.Status.DISABLED) {
				/// The llm switch is off: tell the client on the request's own error channel, start nothing.
				logger.warn("[SERVICE-GATE] llm=off: chat refused for " + oid);
				transport.onRefused(user, req, adm.getRefusal().getMessage());
				return new TurnResult(TurnResult.Status.REFUSED, req, null);
			}
			ChatUtil.getChatTrack().add(chatReq.getUid());
			logger.info("Chat request object id: " + oid);
			/// Pre-fetch chatRequest for async oncomplete — AccessPoint.find fails in ForkJoinPool
			transport.onAdmitted(oid, vChatReq);

			if(false == (boolean)req.get("stream")) {
				logger.warn("Chat request is not a stream request - forcing to stream");
				req.setValue("stream", true);
			}

			if(vChatReq.getMessage() != null && vChatReq.getMessage().equals("[stop]")) {
				/// [stop] is a control signal, not a chat message — never let it flow
				/// through to continueChat or it will be appended to history as a real
				/// user message and trigger an unwanted LLM turn.
				transport.onStop(oid);
				return new TurnResult(TurnResult.Status.STOPPED, req, null);
			}
		}

		Chat chat = ChatUtil.getChat(user, vChatReq, deferRemote);
		if(chat == null) {
			/// Until 2026-12-30 a null Chat threw a NullPointerException further down (STREAM at attach, BUFFER at
			/// wrapCitations). Now the turn ends: STREAM reports it to the handlers, REST answers 404.
			logger.error("No chat for " + vChatReq.get(FieldNames.FIELD_OBJECT_ID));
			if(mode == Mode.STREAM) {
				transport.onRefused(user, req, "Chat could not be created for this session");
			}
			return new TurnResult(TurnResult.Status.NO_CHAT, req, null);
		}
		if(mode == Mode.STREAM) {
			transport.attach(chat);
		}
		/// chatRequest objectId: lets auto-title persist to the chatRequest and routes title/icon events
		/// (different from the session/OpenAIRequest objectId).
		String chatReqOid = vChatReq.get(FieldNames.FIELD_OBJECT_ID);
		if (mode == Mode.STREAM || chatReqOid != null) {
			chat.setChatRequestObjectId(chatReqOid);
		}
		/// The browser's zone rides on the incoming (not the stored) request; display only.
		chat.setClientZone(ChatClock.zoneFor(chatReq));
		if(mode == Mode.STREAM) {
			transport.onChatReady(oid, req, chat);
		}

		String userMessage = vChatReq.getMessage();
		if(mode == Mode.STREAM) {
			/// Notify chatStart BEFORE the turn — streaming chunks arrive on an async
			/// thread and can reach the client before chatStart if it fires after.
			transport.onChatStart(user, chatReq, req);
		}

		if(chat.isDeferRemote()) {
			/// Remote-task deferral hands the whole turn to the remote worker (Chat.checkRemote), as before.
			String citDesc = wrapCitations(chat, getCitationReference(user, req, vChatReq), userMessage);
			String interactionCtx = (mode == Mode.STREAM) ? getInteractionHistory(chat) : "";
			chat.continueChat(req, interactionCtx + citDesc + (userMessage != null ? userMessage : ""));
			return new TurnResult(TurnResult.Status.RAN, req, mode == Mode.BUFFER ? ChatUtil.getChatResponse(user, req, vChatReq) : null);
		}

		/// Chat Workflow: the turn runs the session's resolved workflow (chatRequest.workflow, chatConfig.workflow, then
		/// /Library/Workflows/standard). Citations, interaction history and the citation wrapper are workflow steps now.
		TurnContext ctx = new TurnContext(user, chat, req, userMessage,
			mode == Mode.STREAM ? TurnContext.Mode.STREAM : TurnContext.Mode.BUFFER, chatReqOid);
		ctx.setChatRequest(vChatReq);
		if(chat.getListener() instanceof TurnContext.PostTransport) {
			ctx.setTransport((TurnContext.PostTransport) chat.getListener());
		}
		try {
			WorkflowEngine.runTurn(ctx);
		}
		catch(WorkflowException e) {
			logger.error("Workflow turn failed (" + e.getStatus() + ") for " + chatReqOid + ": " + e.getMessage());
			if(mode == Mode.STREAM) {
				transport.onRefused(user, req, e.getMessage());
				return new TurnResult(TurnResult.Status.WORKFLOW_ERROR, req, null, e);
			}
			throw e;
		}
		if(mode == Mode.STREAM) {
			return new TurnResult(TurnResult.Status.RAN, req, null);
		}
		return new TurnResult(TurnResult.Status.RAN, req, ChatUtil.getChatResponse(user, req, vChatReq));
	}

	/// RAG citations for the turn's message, joined one per line with a leading separator; "" when there are none.
	private static String getCitationReference(BaseRecord user, OpenAIRequest req, ChatRequest vChatReq) {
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
		return citRef;
	}

	/// Wrap the citation block with the promptConfig's user-citation template, if it has one.
	private static String wrapCitations(Chat chat, String citRef, String message) {
		String citDesc = "";
		if(citRef.length() > 0) {
			String citTpl = (chat.getPromptConfig() != null) ? PromptUtil.getUserCitationTemplate(chat.getPromptConfig(), chat.getChatConfig()) : null;
			if(citTpl == null || citTpl.length() == 0) {
				/// MCP blocks are self-describing; no wrapper needed
				citDesc = citRef + System.lineSeparator();
			}
			else {
				PromptBuilderContext ctx = new PromptBuilderContext(chat.getPromptConfig(), chat.getChatConfig(), citTpl, true);
				ctx.replace(TemplatePatternEnumType.USER_QUESTION, message);
				ctx.replace(TemplatePatternEnumType.USER_CITATION, citRef);
				citDesc = ctx.template.trim();
			}
		}
		return citDesc;
	}

	/// Prior interaction history between the chat's two characters (STREAM only in W0).
	private static String getInteractionHistory(Chat chat) {
		String interactionCtx = "";
		BaseRecord chatCfg = chat.getChatConfig();
		if (chatCfg != null) {
			BaseRecord sysChar = ChatParticipants.of(chatCfg).systemCharacter();
			BaseRecord userChar = ChatParticipants.of(chatCfg).userCharacter();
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
		return interactionCtx;
	}
}
