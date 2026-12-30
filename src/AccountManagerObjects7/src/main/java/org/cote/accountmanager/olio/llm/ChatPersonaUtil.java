package org.cote.accountmanager.olio.llm;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.cote.accountmanager.io.IOSystem;
import org.cote.accountmanager.io.ParameterList;
import org.cote.accountmanager.io.Query;
import org.cote.accountmanager.io.QueryUtil;
import org.cote.accountmanager.olio.OlioUtil;
import org.cote.accountmanager.olio.schema.OlioFieldNames;
import org.cote.accountmanager.olio.schema.OlioModelNames;
import org.cote.accountmanager.record.BaseRecord;
import org.cote.accountmanager.schema.FieldNames;
import org.cote.accountmanager.schema.ModelNames;
import org.cote.accountmanager.schema.type.GroupEnumType;
import org.cote.accountmanager.util.ByteModelUtil;
import org.cote.accountmanager.util.JSONUtil;
import org.cote.accountmanager.util.ResourceUtil;

/// "Customize" for a chat that uses the shared, character-less system config: give the user a character
/// pair and a personal "Open Chat" config so memories can be created and recalled.
///
/// Everything is written as the requesting user through AccessPoint (PBAC applies) into the user's own
/// home — nothing is written to /Library and nothing runs as the org admin. The system default character
/// is a resource template (olio/llm/templates/charPerson.systemDefault.json + .png), instantiated into
/// the user's ~/Characters rather than shared from a library record: a charPerson's placeholder
/// sub-records are created in its creator's home (CharPersonFactory), so a library-owned character
/// would not be readable by other users.
///
/// Idempotent: existing records (by name) are reused, so a repeat call returns the same config.
public class ChatPersonaUtil {

	private static final Logger logger = LogManager.getLogger(ChatPersonaUtil.class);

	public static final String SYSTEM_CHARACTER_TEMPLATE = "olio/llm/templates/charPerson.systemDefault.json";
	public static final String CHARACTERS_PATH = "~/Characters";
	public static final String CHAT_PATH = "~/Chat";
	public static final String PORTRAIT_GALLERY_PATH = "~/GalleryHome/Characters";

	public static final String STATUS_CREATED = "created";
	public static final String STATUS_UPDATED = "updated";
	public static final String STATUS_EXISTS = "exists";

	/// Result of customizeOpenChat.
	public static final class Result {
		private final BaseRecord chatConfig;
		private final BaseRecord systemCharacter;
		private final BaseRecord userCharacter;
		private final String status;
		private final String error;
		Result(BaseRecord chatConfig, BaseRecord systemCharacter, BaseRecord userCharacter, String status, String error) {
			this.chatConfig = chatConfig;
			this.systemCharacter = systemCharacter;
			this.userCharacter = userCharacter;
			this.status = status;
			this.error = error;
		}
		public BaseRecord getChatConfig() { return chatConfig; }
		public BaseRecord getSystemCharacter() { return systemCharacter; }
		public BaseRecord getUserCharacter() { return userCharacter; }
		public String getStatus() { return status; }
		public String getError() { return error; }
		public boolean isOk() { return error == null && chatConfig != null; }
		public Map<String, Object> toMap() {
			Map<String, Object> m = new LinkedHashMap<>();
			m.put("status", error != null ? "error" : status);
			if (error != null) m.put("error", error);
			if (chatConfig != null) {
				m.put("chatConfigObjectId", chatConfig.get(FieldNames.FIELD_OBJECT_ID));
				m.put("chatConfigName", chatConfig.get(FieldNames.FIELD_NAME));
			}
			if (systemCharacter != null) m.put("systemCharacterObjectId", systemCharacter.get(FieldNames.FIELD_OBJECT_ID));
			if (userCharacter != null) m.put("userCharacterObjectId", userCharacter.get(FieldNames.FIELD_OBJECT_ID));
			return m;
		}
	}

	private static Result error(String msg) {
		logger.warn("customizeOpenChat: " + msg);
		return new Result(null, null, null, null, msg);
	}

	private static BaseRecord dir(BaseRecord user, String path) {
		return IOSystem.getActiveContext().getPathUtil().makePath(user, ModelNames.MODEL_GROUP, path, GroupEnumType.DATA.toString(), user.get(FieldNames.FIELD_ORGANIZATION_ID));
	}

	private static BaseRecord findInGroup(BaseRecord user, String model, BaseRecord group, String name) {
		Query q = QueryUtil.createQuery(model, FieldNames.FIELD_GROUP_ID, group.get(FieldNames.FIELD_ID));
		q.field(FieldNames.FIELD_ORGANIZATION_ID, user.get(FieldNames.FIELD_ORGANIZATION_ID));
		q.field(FieldNames.FIELD_NAME, name);
		q.setCache(false);
		return IOSystem.getActiveContext().getAccessPoint().find(user, q);
	}

	/// A chatConfig by name in a group, projecting the character references (not default query fields).
	static BaseRecord findChatConfig(BaseRecord user, BaseRecord group, String name) {
		Query q = QueryUtil.createQuery(OlioModelNames.MODEL_CHAT_CONFIG, FieldNames.FIELD_GROUP_ID, group.get(FieldNames.FIELD_ID));
		q.field(FieldNames.FIELD_ORGANIZATION_ID, user.get(FieldNames.FIELD_ORGANIZATION_ID));
		q.field(FieldNames.FIELD_NAME, name);
		q.setRequest(new String[] {FieldNames.FIELD_ID, FieldNames.FIELD_OBJECT_ID, FieldNames.FIELD_NAME,
			FieldNames.FIELD_GROUP_ID, FieldNames.FIELD_GROUP_PATH, "systemCharacter", "userCharacter"});
		q.setCache(false);
		return IOSystem.getActiveContext().getAccessPoint().find(user, q);
	}

	@SuppressWarnings("unchecked")
	static Map<String, Object> loadSystemCharacterTemplate() {
		String json = ResourceUtil.getInstance().getResource(SYSTEM_CHARACTER_TEMPLATE);
		if (json == null) return null;
		return JSONUtil.importObject(json, LinkedHashMap.class);
	}

	/// Display name for a person built from first/last.
	static String personName(String first, String last) {
		String n = (first != null ? first.trim() : "") + (last != null && !last.trim().isEmpty() ? " " + last.trim() : "");
		return n.trim();
	}

	/// The user character's first name: the user's account name with its first letter capitalized.
	static String userCharacterName(BaseRecord user) {
		String n = user.get(FieldNames.FIELD_NAME);
		if (n == null || n.isEmpty()) return "User";
		return Character.toUpperCase(n.charAt(0)) + n.substring(1);
	}

	/// Find or create the system default character in the user's ~/Characters.
	@SuppressWarnings("unchecked")
	static BaseRecord getCreateSystemCharacter(BaseRecord user, BaseRecord charDir) throws Exception {
		Map<String, Object> t = loadSystemCharacterTemplate();
		if (t == null) {
			logger.error("System character template not found: " + SYSTEM_CHARACTER_TEMPLATE);
			return null;
		}
		String first = (String) t.get("firstName");
		String last = (String) t.get("lastName");
		String name = personName(first, last);
		BaseRecord existing = findInGroup(user, OlioModelNames.MODEL_CHAR_PERSON, charDir, name);
		if (existing != null) {
			/// A system character created before the template carried statistics has all-zero stats.
			/// Fill them from the template only when every template statistic is still 0 (never overwrite edits).
			if (t.get(OlioFieldNames.FIELD_STATISTICS) instanceof Map) {
				Map<String, Object> tstats = (Map<String, Object>) t.get(OlioFieldNames.FIELD_STATISTICS);
				if (statisticsAllZero(user, existing, tstats.keySet())) {
					applyTemplateStatistics(user, existing, tstats, name);
				}
			}
			return existing;
		}

		ParameterList plist = ParameterList.newParameterList(FieldNames.FIELD_PATH, CHARACTERS_PATH);
		plist.parameter(FieldNames.FIELD_NAME, name);
		BaseRecord p = IOSystem.getActiveContext().getFactory().newInstance(OlioModelNames.MODEL_CHAR_PERSON, user, null, plist);
		p.set(FieldNames.FIELD_FIRST_NAME, first);
		if (last != null && !last.isEmpty()) p.set("lastName", last);
		if (t.get("gender") != null) p.set(FieldNames.FIELD_GENDER, t.get("gender"));
		if (t.get("age") instanceof Number) p.set(FieldNames.FIELD_AGE, ((Number) t.get("age")).intValue());
		if (t.get("race") instanceof List) {
			List<String> race = new ArrayList<>();
			for (Object r : (List<Object>) t.get("race")) race.add(String.valueOf(r));
			p.set(OlioFieldNames.FIELD_RACE, race);
		}
		if (t.get("raceLabel") != null) p.set("raceLabel", t.get("raceLabel"));
		if (t.get("description") != null) p.set(FieldNames.FIELD_DESCRIPTION, t.get("description"));
		BaseRecord created = IOSystem.getActiveContext().getAccessPoint().create(user, p);
		if (created == null) {
			logger.error("Failed to create system character " + name);
			return null;
		}
		BaseRecord full = findInGroup(user, OlioModelNames.MODEL_CHAR_PERSON, charDir, name);
		if (full != null && t.get(OlioFieldNames.FIELD_STATISTICS) instanceof Map) {
			applyTemplateStatistics(user, full, (Map<String, Object>) t.get(OlioFieldNames.FIELD_STATISTICS), name);
		}
		if (full != null && t.get("portrait") != null) {
			attachPortrait(user, full, (String) t.get("portrait"), name);
		}
		return full != null ? full : created;
	}

	/// The person's statistics reference (id + objectId), read fresh as the user.
	static BaseRecord statisticsRef(BaseRecord user, BaseRecord person) {
		Query pq = QueryUtil.createQuery(OlioModelNames.MODEL_CHAR_PERSON, FieldNames.FIELD_ID, person.get(FieldNames.FIELD_ID));
		pq.setRequest(new String[] {FieldNames.FIELD_ID, OlioFieldNames.FIELD_STATISTICS});
		pq.setCache(false);
		BaseRecord p = IOSystem.getActiveContext().getAccessPoint().find(user, pq);
		return p != null ? p.get(OlioFieldNames.FIELD_STATISTICS) : null;
	}

	/// True when the person's statistics record exists and every named int statistic reads 0 (fresh read, as the user).
	static boolean statisticsAllZero(BaseRecord user, BaseRecord person, java.util.Set<String> names) {
		try {
			BaseRecord sref = statisticsRef(user, person);
			if (sref == null || sref.get(FieldNames.FIELD_ID) == null) return false;
			org.cote.accountmanager.schema.ModelSchema ms = org.cote.accountmanager.record.RecordFactory.getSchema(OlioModelNames.MODEL_CHAR_STATISTICS);
			List<String> req = new ArrayList<>();
			req.add(FieldNames.FIELD_ID);
			for (String n : names) {
				org.cote.accountmanager.schema.FieldSchema fs = ms.getFieldSchema(n);
				if (fs != null && "int".equalsIgnoreCase(fs.getType())) req.add(n);
			}
			if (req.size() == 1) return false;
			Query sq = QueryUtil.createQuery(OlioModelNames.MODEL_CHAR_STATISTICS, FieldNames.FIELD_ID, sref.get(FieldNames.FIELD_ID));
			sq.setRequest(req.toArray(new String[0]));
			sq.setCache(false);
			BaseRecord s = IOSystem.getActiveContext().getAccessPoint().find(user, sq);
			if (s == null) return false;
			for (String n : req.subList(1, req.size())) {
				Object v = s.get(n);
				if (v instanceof Number && ((Number) v).intValue() != 0) return false;
			}
			return true;
		} catch (Exception e) {
			logger.warn("Could not read statistics for " + person.get(FieldNames.FIELD_NAME) + ": " + e.getMessage());
			return false;
		}
	}

	/// Write the template's default base statistics onto the character's olio.statistics record: a
	/// field-level patch on the statistics record itself, as the user (a parent-level create/patch does
	/// not carry nested field values — model-api.md "PATCH does not cascade"). Only int statistics the
	/// schema declares are applied. A failure is logged and never fails the customize.
	static boolean applyTemplateStatistics(BaseRecord user, BaseRecord person, Map<String, Object> values, String name) {
		try {
			BaseRecord stats = statisticsRef(user, person);
			if (stats == null || stats.get(FieldNames.FIELD_ID) == null) {
				logger.warn("Character " + name + " has no statistics record; template statistics not applied");
				return false;
			}
			org.cote.accountmanager.schema.ModelSchema ms = org.cote.accountmanager.record.RecordFactory.getSchema(OlioModelNames.MODEL_CHAR_STATISTICS);
			List<String> fields = new ArrayList<>();
			fields.add(FieldNames.FIELD_ID);
			fields.add(FieldNames.FIELD_OBJECT_ID);
			for (Map.Entry<String, Object> e : values.entrySet()) {
				org.cote.accountmanager.schema.FieldSchema fs = ms.getFieldSchema(e.getKey());
				if (e.getValue() instanceof Number && fs != null && "int".equalsIgnoreCase(fs.getType())) {
					fields.add(e.getKey());
				}
				else {
					logger.warn("Ignoring template statistic " + e.getKey() + " for " + name);
				}
			}
			if (fields.size() == 2) return false;
			BaseRecord patch = org.cote.accountmanager.record.RecordFactory.newInstance(OlioModelNames.MODEL_CHAR_STATISTICS, fields.toArray(new String[0]));
			patch.set(FieldNames.FIELD_ID, stats.get(FieldNames.FIELD_ID));
			patch.set(FieldNames.FIELD_OBJECT_ID, stats.get(FieldNames.FIELD_OBJECT_ID));
			for (String f : fields.subList(2, fields.size())) {
				patch.set(f, ((Number) values.get(f)).intValue());
			}
			if (IOSystem.getActiveContext().getAccessPoint().update(user, patch) == null) {
				logger.warn("Could not apply template statistics to " + name);
				return false;
			}
			return true;
		} catch (Exception e) {
			logger.warn("Template statistics failed for " + name + ": " + e.getMessage(), e);
			return false;
		}
	}

	/// Store the portrait resource as a data.data image in the user's gallery and link it to the
	/// character's profile.portrait (a field-level patch on the profile, as the user). A failed
	/// portrait never fails the customize — the character is usable without one; it is logged.
	static boolean attachPortrait(BaseRecord user, BaseRecord person, String resourcePath, String name) {
		try {
			byte[] bytes = ResourceUtil.getInstance().getBinaryResource(resourcePath);
			if (bytes == null || bytes.length == 0) {
				logger.warn("Portrait resource missing: " + resourcePath);
				return false;
			}
			String galleryPath = PORTRAIT_GALLERY_PATH + "/" + name;
			BaseRecord gdir = dir(user, galleryPath);
			if (gdir == null) {
				logger.warn("Could not create portrait gallery " + galleryPath);
				return false;
			}
			String dataName = name + " - portrait";
			BaseRecord img = findInGroup(user, ModelNames.MODEL_DATA, gdir, dataName);
			if (img == null) {
				ParameterList clist = ParameterList.newParameterList(FieldNames.FIELD_PATH, galleryPath);
				clist.parameter(FieldNames.FIELD_NAME, dataName);
				BaseRecord data = IOSystem.getActiveContext().getFactory().newInstance(ModelNames.MODEL_DATA, user, null, clist);
				data.set(FieldNames.FIELD_CONTENT_TYPE, "image/png");
				ByteModelUtil.setValue(data, bytes);
				if (IOSystem.getActiveContext().getAccessPoint().create(user, data) == null) {
					logger.warn("Could not store portrait for " + name);
					return false;
				}
				img = findInGroup(user, ModelNames.MODEL_DATA, gdir, dataName);
				if (img == null) return false;
			}
			BaseRecord profile = person.get(FieldNames.FIELD_PROFILE);
			if (profile == null) {
				IOSystem.getActiveContext().getReader().populate(person, new String[] {FieldNames.FIELD_PROFILE});
				profile = person.get(FieldNames.FIELD_PROFILE);
			}
			if (profile == null || profile.get(FieldNames.FIELD_ID) == null) {
				logger.warn("Character " + name + " has no profile to hold a portrait");
				return false;
			}
			BaseRecord patch = org.cote.accountmanager.record.RecordFactory.newInstance(ModelNames.MODEL_PROFILE,
				new String[] {FieldNames.FIELD_ID, FieldNames.FIELD_OBJECT_ID, "portrait"});
			patch.set(FieldNames.FIELD_ID, profile.get(FieldNames.FIELD_ID));
			patch.set(FieldNames.FIELD_OBJECT_ID, profile.get(FieldNames.FIELD_OBJECT_ID));
			patch.set("portrait", img);
			if (IOSystem.getActiveContext().getAccessPoint().update(user, patch) == null) {
				logger.warn("Could not link portrait to " + name);
				return false;
			}
			return true;
		} catch (Exception e) {
			logger.warn("Portrait attach failed for " + name + ": " + e.getMessage(), e);
			return false;
		}
	}

	/// Find or create the user's own character in ~/Characters, named after the account.
	static BaseRecord getCreateUserCharacter(BaseRecord user, BaseRecord charDir) throws Exception {
		String first = userCharacterName(user);
		BaseRecord existing = findInGroup(user, OlioModelNames.MODEL_CHAR_PERSON, charDir, first);
		if (existing != null) return existing;
		ParameterList plist = ParameterList.newParameterList(FieldNames.FIELD_PATH, CHARACTERS_PATH);
		plist.parameter(FieldNames.FIELD_NAME, first);
		BaseRecord p = IOSystem.getActiveContext().getFactory().newInstance(OlioModelNames.MODEL_CHAR_PERSON, user, null, plist);
		p.set(FieldNames.FIELD_FIRST_NAME, first);
		if (IOSystem.getActiveContext().getAccessPoint().create(user, p) == null) {
			logger.error("Failed to create user character " + first);
			return null;
		}
		return findInGroup(user, OlioModelNames.MODEL_CHAR_PERSON, charDir, first);
	}

	/// Resolve the shared library "Open Chat" config (full record), as the user.
	static BaseRecord findLibraryOpenChat(BaseRecord user) {
		BaseRecord libDir = ChatLibraryUtil.findLibraryDir(user, ChatLibraryUtil.LIBRARY_CHAT_CONFIGS);
		if (libDir == null) return null;
		BaseRecord cfg = findInGroup(user, OlioModelNames.MODEL_CHAT_CONFIG, libDir, ChatLibraryUtil.OPEN_CHAT_NAME);
		return cfg != null ? OlioUtil.getFullRecord(cfg) : null;
	}

	/// Give the user a character pair and a personal ~/Chat "Open Chat" config:
	///   1. Create (or reuse) the system default character and the user's own character in ~/Characters.
	///   2. If ~/Chat already has an "Open Chat", set any missing character on it; otherwise clone the
	///      library "Open Chat" into ~/Chat and set both characters on the copy.
	public static Result customizeOpenChat(BaseRecord user) {
		if (user == null) return error("No user");
		try {
			BaseRecord charDir = dir(user, CHARACTERS_PATH);
			BaseRecord chatDir = dir(user, CHAT_PATH);
			if (charDir == null || chatDir == null) return error("Could not create ~/Characters or ~/Chat");

			BaseRecord sysChar = getCreateSystemCharacter(user, charDir);
			if (sysChar == null) return error("Could not create the system default character");
			BaseRecord usrChar = getCreateUserCharacter(user, charDir);
			if (usrChar == null) return error("Could not create your user character");

			String status;
			BaseRecord cfg = findChatConfig(user, chatDir, ChatLibraryUtil.OPEN_CHAT_NAME);
			if (cfg == null) {
				BaseRecord lib = findLibraryOpenChat(user);
				if (lib == null) return error("The library \"Open Chat\" config was not found — initialize the chat library first");
				if (ChatUtil.cloneChatConfig(user, lib, chatDir, ChatLibraryUtil.OPEN_CHAT_NAME) == null) {
					return error("Could not copy the library \"Open Chat\" config into ~/Chat");
				}
				cfg = findChatConfig(user, chatDir, ChatLibraryUtil.OPEN_CHAT_NAME);
				if (cfg == null) return error("The copied \"Open Chat\" config could not be read back");
				status = STATUS_CREATED;
			}
			else {
				status = STATUS_EXISTS;
			}

			List<String> set = new ArrayList<>();
			if (ChatParticipants.of(cfg).systemCharacter() == null) {
				if (!ChatUtil.setConfigCharacter(user, cfg, "systemCharacter", sysChar)) return error("Could not set the system character");
				set.add("systemCharacter");
			}
			if (ChatParticipants.of(cfg).userCharacter() == null) {
				if (!ChatUtil.setConfigCharacter(user, cfg, "userCharacter", usrChar)) return error("Could not set the user character");
				set.add("userCharacter");
			}
			/// The copy inherits whatever the library config carries; a library seeded before 2026-12-24 has no
			/// chatOptions and memoryExtractionEvery=0, so the copy would still never extract. Fill those gaps on
			/// the user's own copy, as the user, from the Open Chat template (never overwrites a set value).
			String repair = ChatLibraryUtil.repairLibraryChatConfig(user, cfg,
				ChatLibraryUtil.libraryChatConfigTemplates().get(ChatLibraryUtil.OPEN_CHAT_NAME));
			if (ChatLibraryUtil.REPAIR_REPAIRED.equals(repair)) set.add("memory defaults");
			else if (ChatLibraryUtil.SEED_FAILED.equals(repair)) logger.warn("customizeOpenChat: could not fill memory defaults on ~/Chat/" + ChatLibraryUtil.OPEN_CHAT_NAME);
			if (STATUS_EXISTS.equals(status) && !set.isEmpty()) status = STATUS_UPDATED;
			logger.info("customizeOpenChat: " + status + " ~/Chat/" + ChatLibraryUtil.OPEN_CHAT_NAME + " for " + user.get(FieldNames.FIELD_NAME) + (set.isEmpty() ? "" : " (set " + set + ")"));
			return new Result(cfg, ChatParticipants.of(cfg).systemCharacter() != null ? (BaseRecord) ChatParticipants.of(cfg).systemCharacter() : sysChar,
				ChatParticipants.of(cfg).userCharacter() != null ? (BaseRecord) ChatParticipants.of(cfg).userCharacter() : usrChar, status, null);
		} catch (Exception e) {
			logger.error("customizeOpenChat failed: " + e.getMessage(), e);
			return error("Customize failed: " + e.getMessage());
		}
	}
}
