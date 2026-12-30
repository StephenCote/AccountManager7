package org.cote.accountmanager.olio.llm;

import org.cote.accountmanager.record.BaseRecord;

/// Read-through accessor for a chatConfig's two participants (ChatWorkflowDesign §4.7, phase W0).
///
/// Every READ of chatConfig.systemCharacter / chatConfig.userCharacter goes through here, so the W6 schema swap
/// (systemCharacter / userCharacter -> systemPersona / userPersona) changes this one file instead of ~40 call
/// sites. W0 changes no model and no behaviour: each method returns exactly what the direct
/// {@code chatConfig.get(...)} returned, with one exception — a null chatConfig, or one that does not carry the
/// field, yields null here instead of whatever {@code BaseRecord.get} does for a missing field.
///
/// Naming: {@code systemCharacter()} / {@code userCharacter()} return the olio.charPerson (or null). In W6 the
/// persona becomes {@code system()} / {@code user()}, and these keep returning the persona's charPerson, so their
/// callers do not change meaning.
///
/// Writes (attach / detach, {@code ChatUtil.setConfigCharacter}, the MCP and REST attach paths) are NOT routed
/// here; they change with the schema in W6.
public final class ChatParticipants {

	public static final String FIELD_SYSTEM_CHARACTER = "systemCharacter";
	public static final String FIELD_USER_CHARACTER = "userCharacter";

	private final BaseRecord chatConfig;

	private ChatParticipants(BaseRecord chatConfig) {
		this.chatConfig = chatConfig;
	}

	public static ChatParticipants of(BaseRecord chatConfig) {
		return new ChatParticipants(chatConfig);
	}

	/// The system-side (assistant / NPC) character, or null.
	public BaseRecord systemCharacter() {
		return read(FIELD_SYSTEM_CHARACTER);
	}

	/// The user-side (player) character, or null.
	public BaseRecord userCharacter() {
		return read(FIELD_USER_CHARACTER);
	}

	/// True when both characters are set.
	public boolean hasBoth() {
		return systemCharacter() != null && userCharacter() != null;
	}

	/// The first name of the system (true) or user (false) character via the record's dotted-path read,
	/// exactly as {@code chatConfig.get("systemCharacter.firstName")} resolved it. Null when unset.
	public String firstName(boolean system) {
		String field = system ? FIELD_SYSTEM_CHARACTER : FIELD_USER_CHARACTER;
		if (chatConfig == null || !chatConfig.hasField(field)) {
			return null;
		}
		return chatConfig.get(field + ".firstName");
	}

	private BaseRecord read(String field) {
		if (chatConfig == null || !chatConfig.hasField(field)) {
			return null;
		}
		return chatConfig.get(field);
	}
}
