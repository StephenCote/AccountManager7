package org.cote.accountmanager.olio.llm;

import java.time.ZonedDateTime;
import java.util.List;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.cote.accountmanager.io.IOSystem;
import org.cote.accountmanager.io.ParameterList;
import org.cote.accountmanager.io.Query;
import org.cote.accountmanager.io.QueryUtil;
import org.cote.accountmanager.olio.schema.OlioFieldNames;
import org.cote.accountmanager.olio.schema.OlioModelNames;
import org.cote.accountmanager.record.BaseRecord;
import org.cote.accountmanager.record.RecordFactory;
import org.cote.accountmanager.schema.FieldNames;
import org.cote.accountmanager.schema.type.ActionResultEnumType;
import org.cote.accountmanager.schema.type.EventEnumType;

/// Manages the olio.event of a chat conversation (Phase 4, MemoryRefactor2; rebound 2026-12-31).
///
/// The event belongs to the CONVERSATION (olio.llm.chatRequest.event), not to the chatConfig. Until 2026-12-31 it was
/// stored on chatConfig.event and written with RecordUtil.updateRecord(chatConfig): a PBAC bypass that wrote onto a
/// possibly shared or library config, so every session on that config shared one event, and a user who could not read
/// the bound event re-created "Conversation: <config name>" in their ~/Events on every turn, which failed with a
/// duplicate key from the second turn on (am72db chatConfig 7 "Open Chat" held steve's event 66).
///
/// Now: the event is created AS THE USER through AccessPoint, named after the chatRequest objectId (unique per
/// conversation), and attached to the chatRequest with an AccessPoint PATCH (identity + event). Its actor / participant /
/// interaction lists are participations written with AccessPoint.member as the user. No RecordUtil write, and no
/// chatConfig is ever written.
public class ChatEventUtil {

	private static final Logger logger = LogManager.getLogger(ChatEventUtil.class);
	public static final String EVENT_GROUP_PATH = "~/Events";
	public static final String EVENT_NAME_PREFIX = "Conversation ";

	private ChatEventUtil() {}

	/// The chatRequest with its event reference, read fresh as the user. Null when not readable.
	private static BaseRecord findChatRequest(BaseRecord user, String chatRequestObjectId) {
		if (user == null || chatRequestObjectId == null) return null;
		Query q = QueryUtil.createQuery(OlioModelNames.MODEL_CHAT_REQUEST, FieldNames.FIELD_OBJECT_ID, chatRequestObjectId);
		q.field(FieldNames.FIELD_ORGANIZATION_ID, user.get(FieldNames.FIELD_ORGANIZATION_ID));
		q.setRequest(new String[] {FieldNames.FIELD_ID, FieldNames.FIELD_OBJECT_ID, FieldNames.FIELD_NAME, FieldNames.FIELD_GROUP_ID, FieldNames.FIELD_ORGANIZATION_ID, FieldNames.FIELD_OWNER_ID, "event"});
		q.setCache(false);
		return IOSystem.getActiveContext().getAccessPoint().find(user, q);
	}

	private static long idOf(BaseRecord rec) {
		if (rec == null) return 0L;
		try {
			Long id = rec.get(FieldNames.FIELD_ID);
			return id != null ? id : 0L;
		}
		catch (Exception e) {
			return 0L;
		}
	}

	/// The conversation's event, read as the user; null when the conversation has none (or it is not readable).
	public static BaseRecord getChatEvent(BaseRecord user, String chatRequestObjectId) {
		BaseRecord chatReq = findChatRequest(user, chatRequestObjectId);
		if (chatReq == null) return null;
		BaseRecord ref = chatReq.get("event");
		if (idOf(ref) <= 0L) return null;
		Query q = QueryUtil.createQuery(OlioModelNames.MODEL_EVENT, FieldNames.FIELD_ID, idOf(ref));
		q.planMost(false);
		q.setCache(false);
		return IOSystem.getActiveContext().getAccessPoint().find(user, q);
	}

	/// Get or create the conversation's olio.event (INTERACT; system character = actor, user character = participant).
	/// Idempotent per chatRequest. Write path: called from the turn (session.event step), as the user.
	///
	/// @param chatConfig only read, for the characters; never written
	/// @return the event, or null when the chatRequest is not readable / the create was refused (logged, not thrown)
	public static BaseRecord getOrCreateChatEvent(BaseRecord user, String chatRequestObjectId, BaseRecord chatConfig) {
		BaseRecord chatReq = findChatRequest(user, chatRequestObjectId);
		if (chatReq == null) {
			logger.warn("ChatEventUtil: chatRequest " + chatRequestObjectId + " is not readable; no event");
			return null;
		}
		BaseRecord existing = chatReq.get("event");
		if (idOf(existing) > 0L) {
			return existing;
		}

		BaseRecord systemChar = chatConfig != null ? ChatParticipants.of(chatConfig).systemCharacter() : null;
		BaseRecord userChar = chatConfig != null ? ChatParticipants.of(chatConfig).userCharacter() : null;
		String eventName = EVENT_NAME_PREFIX + chatRequestObjectId;

		try {
			/// A previous turn may have created the event and then failed to attach it: reuse it rather than collide.
			BaseRecord event = findOwnEvent(user, eventName);
			if (event == null) {
				ParameterList plist = ParameterList.newParameterList(FieldNames.FIELD_PATH, EVENT_GROUP_PATH);
				plist.parameter(FieldNames.FIELD_NAME, eventName);
				BaseRecord nevent = IOSystem.getActiveContext().getFactory().newInstance(OlioModelNames.MODEL_EVENT, user, null, plist);
				nevent.set(FieldNames.FIELD_DESCRIPTION, "Conversation: " + chatReq.get(FieldNames.FIELD_NAME));
				nevent.set(FieldNames.FIELD_TYPE, EventEnumType.INTERACT);
				nevent.set(FieldNames.FIELD_STATE, ActionResultEnumType.IN_PROGRESS);
				nevent.set(OlioFieldNames.FIELD_EVENT_START, ZonedDateTime.now());
				nevent.set(OlioFieldNames.FIELD_EVENT_PROGRESS, ZonedDateTime.now());
				event = IOSystem.getActiveContext().getAccessPoint().create(user, nevent);
				if (event == null) {
					logger.error("ChatEventUtil: failed to create event " + eventName);
					return null;
				}
				/// Actor / participant are participation lists on the event the user just created and owns, written as the
				/// user through AccessPoint.member (PBAC: read the character, update the event).
				if (systemChar != null && !IOSystem.getActiveContext().getAccessPoint().member(user, event, OlioFieldNames.FIELD_ACTORS, systemChar, null, true)) {
					logger.warn("ChatEventUtil: could not add the system character as actor of " + eventName);
				}
				if (userChar != null && !IOSystem.getActiveContext().getAccessPoint().member(user, event, OlioFieldNames.FIELD_PARTICIPANTS, userChar, null, true)) {
					logger.warn("ChatEventUtil: could not add the user character as participant of " + eventName);
				}
			}

			BaseRecord patch = RecordFactory.newInstance(OlioModelNames.MODEL_CHAT_REQUEST, new String[] {FieldNames.FIELD_ID, FieldNames.FIELD_OBJECT_ID, "event"});
			patch.set(FieldNames.FIELD_ID, chatReq.get(FieldNames.FIELD_ID));
			patch.set(FieldNames.FIELD_OBJECT_ID, chatReq.get(FieldNames.FIELD_OBJECT_ID));
			patch.set("event", event);
			if (IOSystem.getActiveContext().getAccessPoint().update(user, patch) == null) {
				logger.error("ChatEventUtil: created event " + eventName + " but could not attach it to chatRequest " + chatRequestObjectId);
				return event;
			}
			logger.info("ChatEventUtil: event " + event.get(FieldNames.FIELD_OBJECT_ID) + " bound to chatRequest " + chatRequestObjectId);
			return event;
		}
		catch (Exception e) {
			logger.error("ChatEventUtil: error creating event: " + e.getMessage());
			return null;
		}
	}

	private static BaseRecord findOwnEvent(BaseRecord user, String name) {
		BaseRecord dir = IOSystem.getActiveContext().getPathUtil().findPath(user, org.cote.accountmanager.schema.ModelNames.MODEL_GROUP, EVENT_GROUP_PATH, "DATA", user.get(FieldNames.FIELD_ORGANIZATION_ID));
		if (dir == null) return null;
		Query q = QueryUtil.createQuery(OlioModelNames.MODEL_EVENT, FieldNames.FIELD_NAME, name);
		q.field(FieldNames.FIELD_GROUP_ID, dir.get(FieldNames.FIELD_ID));
		q.setRequest(new String[] {FieldNames.FIELD_ID, FieldNames.FIELD_OBJECT_ID, FieldNames.FIELD_NAME, FieldNames.FIELD_GROUP_ID, FieldNames.FIELD_ORGANIZATION_ID});
		q.setCache(false);
		return IOSystem.getActiveContext().getAccessPoint().find(user, q);
	}

	/// Close the conversation's event: state=COMPLETE, eventEnd=now.
	public static void closeChatEvent(BaseRecord user, String chatRequestObjectId) {
		BaseRecord event = getChatEvent(user, chatRequestObjectId);
		if (event == null) return;
		try {
			BaseRecord patch = RecordFactory.newInstance(OlioModelNames.MODEL_EVENT, new String[] {FieldNames.FIELD_ID, FieldNames.FIELD_OBJECT_ID, FieldNames.FIELD_STATE, OlioFieldNames.FIELD_EVENT_END});
			patch.set(FieldNames.FIELD_ID, event.get(FieldNames.FIELD_ID));
			patch.set(FieldNames.FIELD_OBJECT_ID, event.get(FieldNames.FIELD_OBJECT_ID));
			patch.set(FieldNames.FIELD_STATE, ActionResultEnumType.COMPLETE);
			patch.set(OlioFieldNames.FIELD_EVENT_END, ZonedDateTime.now());
			if (IOSystem.getActiveContext().getAccessPoint().update(user, patch) == null) {
				logger.warn("ChatEventUtil: could not close event " + event.get(FieldNames.FIELD_OBJECT_ID));
				return;
			}
			logger.info("ChatEventUtil: closed event id=" + event.get(FieldNames.FIELD_OBJECT_ID));
		}
		catch (Exception e) {
			logger.error("ChatEventUtil: error closing event: " + e.getMessage());
		}
	}

	/// Add an interaction to the conversation's event. The event is the user's own (created by getOrCreateChatEvent);
	/// the interactions list is a participation list, written on that event only.
	public static void addInteractionToEvent(BaseRecord user, String chatRequestObjectId, BaseRecord interaction) {
		if (interaction == null) return;
		BaseRecord event = getChatEvent(user, chatRequestObjectId);
		if (event == null) return;
		if (event.get(FieldNames.FIELD_OWNER_ID) != null && !event.get(FieldNames.FIELD_OWNER_ID).equals(user.get(FieldNames.FIELD_ID))) {
			logger.warn("ChatEventUtil: event " + event.get(FieldNames.FIELD_OBJECT_ID) + " is not owned by the user; interaction not added");
			return;
		}
		try {
			/// A participation on the user's own event, written as the user (until 2026-12-31 a RecordUtil.updateRecord of the
			/// in-memory list, which did not persist the participation: TestChatEvent.interactionAndClose).
			if (IOSystem.getActiveContext().getAccessPoint().member(user, event, OlioFieldNames.FIELD_INTERACTIONS, interaction, null, true)) {
				logger.info("ChatEventUtil: added interaction " + interaction.get(FieldNames.FIELD_OBJECT_ID) + " to event " + event.get(FieldNames.FIELD_OBJECT_ID));
			}
			else {
				logger.warn("ChatEventUtil: interaction not added to event " + event.get(FieldNames.FIELD_OBJECT_ID));
			}
		}
		catch (Exception e) {
			logger.error("ChatEventUtil: error adding interaction to event: " + e.getMessage());
		}
	}
}
