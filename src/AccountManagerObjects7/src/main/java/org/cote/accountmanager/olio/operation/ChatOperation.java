package org.cote.accountmanager.olio.operation;

import java.security.SecureRandom;
import java.util.List;
import java.util.stream.Collectors;

import org.cote.accountmanager.io.IReader;
import org.cote.accountmanager.io.ISearch;
import org.cote.accountmanager.olio.OlioUtil;
import org.cote.accountmanager.olio.llm.Chat;
import org.cote.accountmanager.olio.llm.OpenAIRequest;
import org.cote.accountmanager.olio.schema.OlioModelNames;
import org.cote.accountmanager.policy.PolicyUtil;
import org.cote.accountmanager.policy.operation.Operation;
import org.cote.accountmanager.record.BaseRecord;
import org.cote.accountmanager.schema.FieldNames;
import org.cote.accountmanager.schema.type.OperationResponseEnumType;


	public class ChatOperation extends Operation {
		private SecureRandom random = new SecureRandom();
		
		public ChatOperation(IReader reader, ISearch search) {
			super(reader, search);
		}
		
		@Override
		public <T> T read(BaseRecord sourceFact, BaseRecord referenceFact) {
			return null;
		}
		
		@Override
		public OperationResponseEnumType operate(BaseRecord prt, BaseRecord prr, BaseRecord pattern, BaseRecord sourceFact, BaseRecord referenceFact) {
			
			logger.info("Operating on chat ...");
			OperationResponseEnumType ort = OperationResponseEnumType.FAILED;
			BaseRecord req = sourceFact.get("factReference");
			BaseRecord cfg = referenceFact.get("chatConfig");
			BaseRecord pcfg = referenceFact.get("promptConfig");
			if(req == null || !req.getSchema().equals(OlioModelNames.MODEL_OPENAI_REQUEST)) {
				logger.error("Fact reference is null");
				return ort;
			}
			if(cfg == null) {
				logger.error("Chat config is null");
				return ort;
			}
			if(pcfg == null) {
				logger.error("Prompt config is null");
				return ort;
			}
			String reqStr = sourceFact.get("factData");
			if(reqStr == null) {
				List<BaseRecord> msgs = ((List<BaseRecord>)req.get("messages")).stream().filter(m -> "user".equals(m.get("role"))).collect(Collectors.toList());
				BaseRecord lastMsg = null;
				if(msgs.size() > 0) {
					lastMsg = msgs.get(msgs.size() - 1);
					reqStr = lastMsg.get("content");
				}
			}
			
			
			logger.info("Invoking chat ...");
			BaseRecord fcfg = OlioUtil.getFullRecord(cfg);
			BaseRecord fpcfg = OlioUtil.getFullRecord(pcfg);
			// logger.info(fcfg.toFullString());
			// logger.info(fpcfg.toFullString());
			/// The chat runs as the user the policy is being evaluated for. Chat.configureChat loads the
			/// chatConfig's system.connection through AccessPoint.find(user, ...) (since 03ecee90, 2026-06-18),
			/// so a null user here NPE'd inside PBAC and failed every policy-driven chat operation.
			BaseRecord contextUser = prt.get(FieldNames.FIELD_CONTEXT_USER);
			if(contextUser == null) {
				logger.error("Policy request has no context user; the chat operation cannot run without one");
				return ort;
			}
			Chat chat = new Chat(contextUser, fcfg, fpcfg);
			chat.setPersistSession(false);
			OpenAIRequest nreq = chat.getChatPrompt();
			chat.continueChat(nreq, reqStr);
			List<BaseRecord> rmsgs = ((List<BaseRecord>)nreq.get("messages")).stream().filter(m -> "assistant".equals(m.get("role"))).collect(Collectors.toList());
			if(rmsgs.size() > 0) {
				BaseRecord lastMsg = rmsgs.get(rmsgs.size() - 1);
				String content = lastMsg.get("content");
				if(content != null && content.length() > 0) {
					PolicyUtil.addResponseMessage(prr, "Applied " + fpcfg.get(FieldNames.FIELD_NAME));
					sourceFact.setValue("factData", content);
					ort = OperationResponseEnumType.SUCCEEDED;
				} else {
					logger.error("Chat response is empty");
				}
			} else {
				logger.error("No chat response found");
			}	
			//logger.info(nreq.toFullString());
			

			
			return ort;
		}
	}
