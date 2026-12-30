package org.cote.accountmanager.olio.llm;

import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.cote.accountmanager.io.IOSystem;
import org.cote.accountmanager.io.Queue;
import org.cote.accountmanager.olio.ItemUtil;
import org.cote.accountmanager.olio.NarrativeUtil;
import org.cote.accountmanager.olio.PersonalityProfile;
import org.cote.accountmanager.olio.Rules;
import org.cote.accountmanager.olio.personality.GroupDynamicUtil;
import org.cote.accountmanager.olio.personality.PersonalityUtil;
import org.cote.accountmanager.olio.schema.OlioFieldNames;
import org.cote.accountmanager.personality.CompatibilityEnumType;
import org.cote.accountmanager.mcp.McpContextBuilder;
import org.cote.accountmanager.record.BaseRecord;
import org.cote.accountmanager.schema.FieldNames;
import org.cote.accountmanager.schema.type.ComparatorEnumType;

public class PromptUtil {
	public static final Logger logger = LogManager.getLogger(PromptUtil.class);

	private static SecureRandom rand = new SecureRandom();

	/// Thread-local memory context set by Chat.java before template processing.
	/// Consumed and cleared by buildMemoryReplacements().
	private static final ThreadLocal<String> pendingMemoryContext = new ThreadLocal<>();
	private static final ThreadLocal<String> pendingMemoryRelationship = new ThreadLocal<>();
	private static final ThreadLocal<String> pendingMemoryFacts = new ThreadLocal<>();
	private static final ThreadLocal<String> pendingMemoryDecisions = new ThreadLocal<>();
	private static final ThreadLocal<String> pendingMemoryEmotions = new ThreadLocal<>();
	private static final ThreadLocal<String> pendingMemoryLastSession = new ThreadLocal<>();
	private static final ThreadLocal<Integer> pendingMemoryCount = new ThreadLocal<>();

	public static void setMemoryContext(String memoryContext) {
		pendingMemoryContext.set(memoryContext);
	}

	public static void setMemoryRelationship(String value) {
		pendingMemoryRelationship.set(value);
	}

	public static void setMemoryFacts(String value) {
		pendingMemoryFacts.set(value);
	}

	public static void setMemoryDecisions(String value) {
		pendingMemoryDecisions.set(value);
	}

	public static void setMemoryEmotions(String value) {
		pendingMemoryEmotions.set(value);
	}

	public static void setMemoryLastSession(String value) {
		pendingMemoryLastSession.set(value);
	}

	public static void setMemoryCount(int count) {
		pendingMemoryCount.set(count);
	}
	
	public static String composeTemplate(List<String> list) {
		return list.stream().collect(Collectors.joining(System.lineSeparator()));
	}

	public static String getSystemChatPromptTemplate(BaseRecord promptConfig, BaseRecord chatConfig) {
		return getChatPromptTemplate(promptConfig, chatConfig, ((List<String>)promptConfig.get(Chat.systemRole)).stream().collect(Collectors.joining(System.lineSeparator())));
	}
	public static String getUserChatPromptTemplate(BaseRecord promptConfig, BaseRecord chatConfig) {
		return getChatPromptTemplate(promptConfig, chatConfig, ((List<String>)promptConfig.get(Chat.userRole)).stream().collect(Collectors.joining(System.lineSeparator())), true);
	}

	public static String getAssistChatPromptTemplate(BaseRecord promptConfig, BaseRecord chatConfig) {
		return getChatPromptTemplate(promptConfig, chatConfig, ((List<String>)promptConfig.get(Chat.assistantRole)).stream().collect(Collectors.joining(System.lineSeparator())), true);
	}
	
	public static String getSystemNarrateTemplate(BaseRecord promptConfig, BaseRecord chatConfig) {
		return getChatPromptTemplate(promptConfig, chatConfig, ((List<String>)promptConfig.get("systemNarrate")).stream().collect(Collectors.joining(System.lineSeparator())), true);
	}
	public static String getAssistantNarrateTemplate(BaseRecord promptConfig, BaseRecord chatConfig) {
		return getChatPromptTemplate(promptConfig, chatConfig, ((List<String>)promptConfig.get("assistantNarrate")).stream().collect(Collectors.joining(System.lineSeparator())), true);
	}
	public static String getJailBreakTemplate(BaseRecord promptConfig) {
		return ((List<String>)promptConfig.get("jailBreak")).stream().collect(Collectors.joining(System.lineSeparator()));
	}
	public static String getUserNarrateTemplate(BaseRecord promptConfig, BaseRecord chatConfig) {
		return getChatPromptTemplate(promptConfig, chatConfig, ((List<String>)promptConfig.get("userNarrate")).stream().collect(Collectors.joining(System.lineSeparator())), true);
	}
	public static String getSystemSDTemplate(BaseRecord promptConfig, BaseRecord chatConfig) {
		return getChatPromptTemplate(promptConfig, chatConfig, ((List<String>)promptConfig.get("systemSDPrompt")).stream().collect(Collectors.joining(System.lineSeparator())), true);
	}

	public static String getSystemAnalyzeTemplate(BaseRecord promptConfig, BaseRecord chatConfig) {
		return getChatPromptTemplate(promptConfig, chatConfig, ((List<String>)promptConfig.get("systemAnalyze")).stream().collect(Collectors.joining(System.lineSeparator())), true);
	}
	public static String getAssistantAnalyzeTemplate(BaseRecord promptConfig, BaseRecord chatConfig) {
		return getChatPromptTemplate(promptConfig, chatConfig, ((List<String>)promptConfig.get("assistantAnalyze")).stream().collect(Collectors.joining(System.lineSeparator())), true);
	}
	public static String getUserReduceTemplate(BaseRecord promptConfig, BaseRecord chatConfig) {
		return getChatPromptTemplate(promptConfig, chatConfig, ((List<String>)promptConfig.get("userReduce")).stream().collect(Collectors.joining(System.lineSeparator())), true);
	}

	public static String getUserAnalyzeTemplate(BaseRecord promptConfig, BaseRecord chatConfig) {
		return getChatPromptTemplate(promptConfig, chatConfig, ((List<String>)promptConfig.get("userAnalyze")).stream().collect(Collectors.joining(System.lineSeparator())), true);
	}
	
	public static String getUserCitationTemplate(BaseRecord promptConfig, BaseRecord chatConfig) {
		return getChatPromptTemplate(promptConfig, chatConfig, ((List<String>)promptConfig.get("userCitation")).stream().collect(Collectors.joining(System.lineSeparator())), true);
	}

	public static String getChatPromptTemplate(BaseRecord promptConfig, BaseRecord chatConfig, String templ) {
		return getChatPromptTemplate(promptConfig, chatConfig, templ, false);
	}
	
	public static BaseRecord moveToNextEpisode(BaseRecord chatConfig) {
		BaseRecord nextEp = PromptUtil.getNextEpisode(chatConfig);
		BaseRecord nextEp2 = null;
		if(nextEp != null) {
			// logger.info("Current episode " + nextEp.get("number") + " " + nextEp.get("theme"));
			nextEp2 = PromptUtil.getEpisode(chatConfig, (int)nextEp.get("number") + 1);
			if(nextEp2 != null) {
				// logger.info("Move to episode " + nextEp2.get("number") + " " + nextEp2.get("theme"));
				nextEp.setValue("completed", true);
			}
			else {
				logger.warn("End of episodes");
			}
		}
		else {
			logger.warn("No further episodes");
		}
		return nextEp2;
	}
	
	public static BaseRecord getNextEpisode(BaseRecord chatConfig) {
		BaseRecord lastEp = getLastEpisode(chatConfig);
		if(lastEp != null) {
			BaseRecord afterLast = getEpisode(chatConfig, (int)lastEp.get("number") + 1);
			if(afterLast != null) {
				return afterLast;
			}
		}
		return getEpisode(chatConfig, 1);
	}
	
	public static BaseRecord getEpisode(BaseRecord chatConfig, int number) {
		List<BaseRecord> eps = chatConfig.get("episodes");
		eps.sort((e1, e2) -> ((Integer)e1.get("number")).compareTo(((Integer)e2.get("number"))));
		List<BaseRecord> ceps = eps.stream().filter(e -> (int)e.get("number") == number).collect(Collectors.toList());
		if(ceps.size() > 0) {
			return ceps.get(0);
		}
		return null;
		
	}
	public static BaseRecord getLastEpisode(BaseRecord chatConfig) {
		List<BaseRecord> eps = chatConfig.get("episodes");
		eps.sort((e1, e2) -> ((Integer)e1.get("number")).compareTo(((Integer)e2.get("number"))));
		List<BaseRecord> ceps = eps.stream().filter(e -> (boolean)e.get("completed")).collect(Collectors.toList());
		int size = ceps.size();
		if(size > 0) {
			return ceps.get(size - 1);
		}
		return null;
	}
	
	public static String getChatPromptTemplate(BaseRecord promptConfig, BaseRecord chatConfig, String templ, boolean firstPerson) {
		if(promptConfig == null && chatConfig == null) {
			logger.warn("Both prompt configuration and chat configuration are null");
			return templ;
		}
		if(chatConfig == null) {
			/// No chat config (characters unset): the other stages need one, but the time tokens do not.
			return replaceTimeTokens(templ, null);
		}

	    PromptBuilderContext ctx = new PromptBuilderContext(promptConfig, chatConfig, templ, firstPerson);

	    // === TEMPLATE REPLACEMENT PIPELINE ===
	    // Stages MUST execute in this order due to data dependencies:
	    //
	    // Stage 1: buildRaceReplacements        - ${system.race}, ${user.race}
	    //   No dependencies
	    //
	    // Stage 2: buildSceneReplacements       - ${scene}
	    //   Sets ctx.cscene, ctx.scenel for Stage 4
	    //
	    // Stage 3: buildSettingReplacements     - ${setting}, ${location.terrains}
	    //   Sets ctx.setting for Stage 4
	    //
	    // Stage 4: buildEpisodeReplacements     - ${episode}, ${episodeRule}, ${scene.auto}
	    //   Depends on: ctx.cscene (Stage 2), ctx.scenel (Stage 2), ctx.setting (Stage 3)
	    //   Sets ctx.episode for Stage 7
	    //
	    // Stage 5: buildMemoryReplacements      - ${memory.context}, ${memory.relationship}, etc.
	    //   Consumes thread-local pendingMemoryContext set by Chat.java
	    //
	    // Stage 6: buildRatingNlpConsentReplacements - ${censorWarn}, ${nlp}, ${user.consent}
	    //   Depends on: rating from chatConfig
	    //
	    // Stage 7: buildDynamicRulesReplacement  - ${dynamicRules}
	    //   Depends on: ctx.episode (Stage 4), ctx.rating, useNLP (Stage 6 conditions)
	    //   Output contains unresolved ${...} tokens resolved by Stages 8-12
	    //
	    // Stage 8: buildPronounAgeTradeReplacements - names, pronouns, ${perspective}
	    //   Resolves tokens embedded in dynamic rules output
	    //
	    // Stage 9: buildRatingReplacements      - ${rating}, ${ratingMpa}, etc.
	    // Stage 10: buildCharacterDescriptionReplacements - ${system.characterDesc}, etc.
	    // Stage 11: buildProfileReplacements    - ${profile.*} compatibility
	    // Stage 12: buildInteractionReplacements - ${interaction.description}
	    //
	    // Stage 0 (runs first): buildDateTimeReplacements - ${now.date}, ${now.day}, ${now.time}, ${now.dateTime},
	    //   ${now.iso}, ${chat.started}, ${chat.lastReply}, ${chat.span}, ${chat.sinceLast}. No dependencies; the
	    //   values contain no tokens. Zone: the browser's chatRequest.clientTimeZone, else the server zone (see
	    //   replaceTimeTokens). Usage example: aiDocs/chatRefactor.md Appendix A, "Date / time tokens".

	    buildDateTimeReplacements(ctx);
	    buildRaceReplacements(ctx);
	    buildSceneReplacements(ctx);
	    buildSettingReplacements(ctx);
	    buildEpisodeReplacements(ctx);
	    buildMemoryReplacements(ctx);
	    buildRatingNlpConsentReplacements(ctx);
	    buildDynamicRulesReplacement(ctx);
	    /// OI-15: Re-apply ${nlp.command} after Stage 7 since buildDynamicRulesReplacement
	    /// can reintroduce ${nlp.command} tokens via NLP rules from promptConfig.
	    reapplyNlpCommand(ctx);
	    buildPronounAgeTradeReplacements(ctx);
	    buildRatingReplacements(ctx);
	    buildCharacterDescriptionReplacements(ctx);
	    buildProfileReplacements(ctx);
	    buildInteractionReplacements(ctx);
	    return ctx.template.trim();

	}
	
	/// Chat time context for the ${now.*} / ${chat.*} tokens, set by Chat.refreshSystemPrompt for the duration of
	/// one turn's prompt composition (system prompt and both intros) and cleared in its finally: the display zone
	/// (the sender's browser zone, chatRequest.clientTimeZone — carried here rather than read from the config,
	/// which the pipeline may be handed as null when characters are unset) and the chat request's
	/// createdDate / modifiedDate. Not consumed on read, unlike the memory thread-locals.
	private static final ThreadLocal<Object[]> chatTime = new ThreadLocal<>();

	public static void setChatTime(java.time.ZoneId zone, java.util.Date started, java.util.Date lastReply) {
		chatTime.set(new Object[] {zone, started, lastReply});
	}

	public static void clearChatTime() {
		chatTime.remove();
	}

	/// Replace the time tokens in `templ` (2026-12-28):
	///   ${now.date} "Monday, December 28, 2026"  ${now.day} "Monday"  ${now.time} "11:42 AM CST"
	///   ${now.dateTime} date + time               ${now.iso} "2026-12-28T11:42-06:00"
	///   ${chat.started}   when this chat began (date + time)
	///   ${chat.lastReply} when the last reply was saved (date + time), "no replies yet" on the first turn
	///   ${chat.span}      start to last reply, "3 days, 4 hours"
	///   ${chat.sinceLast} last reply to now, "2 hours"
	/// ${chat.*} are "" when the chat request's dates are unknown (buffer-mode and analysis calls have none).
	/// Zone: the turn's chat time context (the browser's clientTimeZone) if set, else the server zone.
	static String replaceTimeTokens(String templ, BaseRecord chatConfig) {
		if (templ == null || (templ.indexOf("${now.") < 0 && templ.indexOf("${chat.") < 0)) return templ;
		Object[] ct = chatTime.get();
		java.time.ZoneId zone = (ct != null && ct[0] != null) ? (java.time.ZoneId) ct[0] : java.time.ZoneId.systemDefault();
		java.time.ZonedDateTime now = ChatClock.nowIn(zone);
		String t = templ;
		t = TemplatePatternEnumType.NOW_DATETIME.replace(t, ChatClock.dateTime(now));
		t = TemplatePatternEnumType.NOW_DATE.replace(t, ChatClock.date(now));
		t = TemplatePatternEnumType.NOW_DAY.replace(t, ChatClock.day(now));
		t = TemplatePatternEnumType.NOW_TIME.replace(t, ChatClock.time(now));
		t = TemplatePatternEnumType.NOW_ISO.replace(t, ChatClock.iso(now));

		java.util.Date started = ct != null ? (java.util.Date) ct[1] : null;
		java.util.Date last = ct != null ? (java.util.Date) ct[2] : null;
		/// A reply stamps modifiedDate; until then it equals createdDate (both set by DateTimeFactory at create).
		boolean replied = started != null && last != null && last.getTime() - started.getTime() >= 1000L;
		t = TemplatePatternEnumType.CHAT_STARTED.replace(t, started != null ? ChatClock.dateTime(java.time.ZonedDateTime.ofInstant(started.toInstant(), zone)) : "");
		t = TemplatePatternEnumType.CHAT_LAST_REPLY.replace(t, replied ? ChatClock.dateTime(java.time.ZonedDateTime.ofInstant(last.toInstant(), zone)) : (started != null ? "no replies yet" : ""));
		t = TemplatePatternEnumType.CHAT_SPAN.replace(t, replied ? ChatClock.span(started.toInstant(), last.toInstant()) : "");
		t = TemplatePatternEnumType.CHAT_SINCE_LAST.replace(t, replied ? ChatClock.span(last.toInstant(), ChatClock.now()) : "");
		return t;
	}

	private static void buildDateTimeReplacements(PromptBuilderContext ctx) {
		ctx.template = replaceTimeTokens(ctx.template, ctx.chatConfig);
	}

	private static void buildMemoryReplacements(PromptBuilderContext ctx) {
		// Consume thread-local memory context set by Chat.java
		String memCtx = pendingMemoryContext.get();
		if (memCtx != null) {
			ctx.memoryContext = memCtx;
			pendingMemoryContext.remove();
		}

		// Consume categorized memory thread-locals
		String relationship = pendingMemoryRelationship.get();
		String facts = pendingMemoryFacts.get();
		String decisions = pendingMemoryDecisions.get();
		String emotions = pendingMemoryEmotions.get();
		String lastSession = pendingMemoryLastSession.get();
		Integer count = pendingMemoryCount.get();

		pendingMemoryRelationship.remove();
		pendingMemoryFacts.remove();
		pendingMemoryDecisions.remove();
		pendingMemoryEmotions.remove();
		pendingMemoryLastSession.remove();
		pendingMemoryCount.remove();

		ctx.replace(TemplatePatternEnumType.MEMORY_CONTEXT, ctx.memoryContext != null ? ctx.memoryContext : "");
		ctx.replace(TemplatePatternEnumType.MEMORY_RELATIONSHIP, relationship != null ? relationship : "");
		ctx.replace(TemplatePatternEnumType.MEMORY_FACTS, facts != null ? facts : "");
		ctx.replace(TemplatePatternEnumType.MEMORY_DECISIONS, decisions != null ? decisions : "");
		ctx.replace(TemplatePatternEnumType.MEMORY_EMOTIONS, emotions != null ? emotions : "");
		ctx.replace(TemplatePatternEnumType.MEMORY_LAST_SESSION, lastSession != null ? lastSession : "");
		ctx.replace(TemplatePatternEnumType.MEMORY_COUNT, count != null ? String.valueOf(count) : "0");
	}

	private static void buildInteractionReplacements(PromptBuilderContext ctx) {
		BaseRecord interaction = ctx.chatConfig.get(OlioFieldNames.FIELD_INTERACTION);
		if(interaction == null) {
			List<BaseRecord> interactions = ctx.chatConfig.get(OlioFieldNames.FIELD_INTERACTIONS);
		
			if(interactions.size() > 0) {
				interaction = interactions.get(rand.nextInt(interactions.size()));
				IOSystem.getActiveContext().getReader().populate(interaction);
			}
			if(interaction != null) {
				ctx.chatConfig.setValue(OlioFieldNames.FIELD_INTERACTION, interaction);
				Queue.queueUpdate(ctx.chatConfig, new String[] {OlioFieldNames.FIELD_INTERACTION});
				Queue.processQueue();
			}
		}

		ctx.replace(TemplatePatternEnumType.INTERACTION_DESCRIPTION, (interaction != null ? NarrativeUtil.describeInteraction(interaction) : ""));

	}
	
	private static void buildProfileReplacements(PromptBuilderContext ctx) {
		if(ctx.profComp == null) {
			/// No character pair, so nothing to compare: the comparison tokens go empty rather than reach the wire.
			ctx.replace(TemplatePatternEnumType.PROFILE_AGE_COMPATIBILITY, "");
			ctx.replace(TemplatePatternEnumType.PROFILE_RACE_COMPATIBILITY, "");
			ctx.replace(TemplatePatternEnumType.PROFILE_ROMANCE_COMPATIBILITY, "");
			ctx.replace(TemplatePatternEnumType.PROFILE_LEADER, "");
			ctx.replace(TemplatePatternEnumType.PROFILE_COMPARISON, "");
			return;
		}
		
		String ageCompat = "about the same age";
		if(ctx.profComp.doesAgeCrossBoundary()) {
			ageCompat = "aware of the difference in our ages";
		}
		ctx.replace(TemplatePatternEnumType.PROFILE_AGE_COMPATIBILITY, "We are " + ageCompat + ".");
		
		String raceCompat = "not compatible";
		if(CompatibilityEnumType.compare(ctx.profComp.getRacialCompatibility(), CompatibilityEnumType.NOT_IDEAL, ComparatorEnumType.GREATER_THAN_OR_EQUALS)) {
			raceCompat = "compatible";
		}
		ctx.replace(TemplatePatternEnumType.PROFILE_RACE_COMPATIBILITY, "We are racially " + raceCompat + ".");
		
		String romCompat = null;
		int sage = NarrativeUtil.promptAge(ctx.systemChar.get(FieldNames.FIELD_AGE));
		int uage = NarrativeUtil.promptAge(ctx.userChar.get(FieldNames.FIELD_AGE));
		String sgen = NarrativeUtil.promptGender(ctx.systemChar);
		String ugen = NarrativeUtil.promptGender(ctx.userChar);

		if(uage >= Rules.MINIMUM_ADULT_AGE && sage >= Rules.MINIMUM_ADULT_AGE && (ctx.rating == ESRBEnumType.AO || ctx.rating == ESRBEnumType.RC || !sgen.equals(ugen))) {
			romCompat = "we'd be doomed to fail";
			if(CompatibilityEnumType.compare(ctx.profComp.getRomanticCompatibility(), CompatibilityEnumType.NOT_IDEAL, ComparatorEnumType.GREATER_THAN_OR_EQUALS)) {
				romCompat = "there could be something between us";
			}
		}
		ctx.replace(TemplatePatternEnumType.PROFILE_ROMANCE_COMPATIBILITY, (romCompat != null ? "Romantically, " + romCompat + "." : ""));
		
		String leadDesc = "Neither one of us is in charge.";
		
		PersonalityProfile outLead = PersonalityUtil.identifyLeaderPersonality(Arrays.asList(ctx.sysProf, ctx.usrProf));
		boolean isLeaderContest = false;
		String contest = "I";
		
		leadDesc = outLead.getRecord().get(FieldNames.FIELD_FIRST_NAME) + " is the leader.";
		if(outLead.getId() == ctx.sysProf.getId()) {
			isLeaderContest = GroupDynamicUtil.contestLeadership(null, null, Arrays.asList(ctx.usrProf), ctx.sysProf).size() > 0;
			contest = ctx.usrProf.getRecord().get(FieldNames.FIELD_FIRST_NAME);
		}
		else {
			isLeaderContest = GroupDynamicUtil.contestLeadership(null, null, Arrays.asList(ctx.sysProf), ctx.usrProf).size() > 0;
		}
		if(isLeaderContest) {
			leadDesc += " " + contest + " may challenge who is leading.";
		}
		ctx.replace(TemplatePatternEnumType.PROFILE_LEADER, leadDesc);

		/// Phase 13g: ${profileComparison} — relative measurements from system character's POV
		/// Includes stat diffs, racial/romance/age compatibility as statistical guidelines
		String uname = NarrativeUtil.promptFirstName(ctx.userChar);
		StringBuilder comp = new StringBuilder();
		int strDiff = ctx.profComp.getPhysicalStrengthDiff();
		int intDiff = ctx.profComp.getIntelligenceDiff();
		int chrDiff = ctx.profComp.getCharismaDiff();
		int wisDiff = ctx.profComp.getWisdomDiff();
		comp.append("You are ").append(relativeLabel(strDiff, "stronger than", "weaker than", "about as strong as")).append(" ").append(uname).append(". ");
		comp.append("You are ").append(relativeLabel(intDiff, "smarter than", "less intelligent than", "about as intelligent as")).append(" ").append(uname).append(". ");
		comp.append("You are ").append(relativeLabel(chrDiff, "more attractive than", "less attractive than", "about as attractive as")).append(" ").append(uname).append(". ");
		comp.append("You are ").append(relativeLabel(wisDiff, "wiser than", "less wise than", "about as wise as")).append(" ").append(uname).append(". ");
		double wealth1 = ItemUtil.countMoney(ctx.sysProf.getRecord());
		double wealth2 = ItemUtil.countMoney(ctx.usrProf.getRecord());
		if (wealth1 > 0 || wealth2 > 0) {
			double wDiff = wealth1 - wealth2;
			comp.append("You are ").append(relativeLabel((int)Math.signum(wDiff) * (int)Math.ceil(Math.abs(wDiff) / Math.max(1, Math.max(wealth1, wealth2)) * 5), "wealthier than", "poorer than", "about as wealthy as")).append(" ").append(uname).append(". ");
		}
		/// Racial compatibility as statistical guideline
		CompatibilityEnumType raceComp = ctx.profComp.getRacialCompatibility();
		comp.append("Racial compatibility with ").append(uname).append(": ").append(raceComp.toString().toLowerCase().replace('_', ' ')).append(". ");
		/// Romance compatibility as statistical guideline
		CompatibilityEnumType romComp = ctx.profComp.getRomanticCompatibility();
		comp.append("Romantic compatibility: ").append(romComp.toString().toLowerCase().replace('_', ' ')).append(". ");
		/// Age boundary
		if (ctx.profComp.doesAgeCrossBoundary()) {
			comp.append("There is an age disparity between you and ").append(uname).append(".");
		} else {
			comp.append("You and ").append(uname).append(" are in a similar age range.");
		}
		ctx.replace(TemplatePatternEnumType.PROFILE_COMPARISON, comp.toString().trim());
	}

	/// Phase 13g: Helper — converts a stat diff to a relative descriptor
	private static String relativeLabel(int diff, String higher, String lower, String equal) {
		if (diff > 3) return "much " + higher;
		if (diff > 0) return higher;
		if (diff < -3) return "much " + lower;
		if (diff < 0) return lower;
		return equal;
	}
	
	private static void buildRaceReplacements(PromptBuilderContext ctx) {
		String asupp = "";
		String srace = "";
		String urace = "";
		List<BaseRecord> races = (ctx.promptConfig != null) ? ctx.promptConfig.get("races") : null;
		if (races == null) races = new ArrayList<>();
		if(ctx.sysProf != null) {
			List<String> sysRaces = ctx.sysProf.getRace();
	
			if(sysRaces.contains("L") || sysRaces.contains("S") || sysRaces.contains("V") || sysRaces.contains("R") || sysRaces.contains("W") || sysRaces.contains("X") || sysRaces.contains("Y") || sysRaces.contains("Z") || sysRaces.contains("O")) {
				Optional<BaseRecord> osupp = races.stream().filter(r -> sysRaces.contains(r.get("raceType"))).findFirst();
				if(osupp.isPresent()) {
					srace = composeTemplate(osupp.get().get(OlioFieldNames.FIELD_RACE));
				}
			}
		}
		if(ctx.usrProf != null) {
			List<String> usrRaces = ctx.usrProf.getRace();
			if(usrRaces.contains("L") || usrRaces.contains("S") || usrRaces.contains("V") || usrRaces.contains("R") || usrRaces.contains("W") || usrRaces.contains("X") || usrRaces.contains("Y") || usrRaces.contains("Z") || usrRaces.contains("O")) {
				Optional<BaseRecord> osupp = races.stream().filter(r -> usrRaces.contains(r.get("raceType"))).findFirst();
				if(osupp.isPresent()) {
					urace = composeTemplate(osupp.get().get(OlioFieldNames.FIELD_RACE));
				}
			}
		}
		ctx.replace(TemplatePatternEnumType.USER_RACE, urace);
		ctx.replace(TemplatePatternEnumType.SYSTEM_RACE, srace);
		ctx.replace(TemplatePatternEnumType.ANNOTATE_SUPPLEMENT, asupp);
	}
	
	private static void buildSceneReplacements(PromptBuilderContext ctx) {
		String scenel = "";
		String iscene = ctx.chatConfig.get("userNarrative.interactionDescription");
		String cscene = ctx.chatConfig.get("scene");
		if(cscene == null) {
			cscene = iscene;
		}
		boolean auto = (cscene != null && cscene.length() > 0);
		if((boolean)ctx.chatConfig.get("includeScene") && ctx.promptConfig != null) {
			scenel = ((List<String>)ctx.promptConfig.get("scene")).stream().collect(Collectors.joining(System.lineSeparator()));
		}
		ctx.replace(TemplatePatternEnumType.SCENE, scenel);
        ctx.cscene = cscene;
        ctx.scenel = scenel;
	}
	
	private static void buildSettingReplacements(PromptBuilderContext ctx) {

		String setting = ctx.chatConfig.get("setting");
		if(setting != null && setting.length() > 0) {
			if(setting.equalsIgnoreCase("random")) {
				setting = NarrativeUtil.getRandomSetting();
			}
			ctx.replace(TemplatePatternEnumType.SETTING, "The setting is: " + setting);
			ctx.setting = setting;
		}
		else {
			ctx.replace(TemplatePatternEnumType.SETTING, "");
			String tdesc = ctx.chatConfig.get(FieldNames.FIELD_TERRAIN);
			if(tdesc == null) tdesc = "";
			ctx.replace(TemplatePatternEnumType.LOCATION_TERRAINS, tdesc);
		}
		if(ctx.userChar != null) {
			BaseRecord loc = ctx.userChar.get(OlioFieldNames.FIELD_STATE_CURRENT_LOCATION);
			if(loc != null) {
				ctx.replace(TemplatePatternEnumType.LOCATION_TERRAIN, loc.getEnum(FieldNames.FIELD_TERRAIN_TYPE).toString().toLowerCase());
			}
		}


	}
	
	private static void addRuleIfPresent(List<String> rules, BaseRecord promptConfig, String fieldName) {
		List<String> field = promptConfig.get(fieldName);
		if(field != null && !field.isEmpty()) {
			rules.add(composeTemplate(field));
		}
	}

	private static void buildDynamicRulesReplacement(PromptBuilderContext ctx) {
		List<String> rules = new ArrayList<>();
		boolean useNLP = ctx.chatConfig.get("useNLP");

		// Episode rules (conditional) or default "stay in character"
		if(ctx.episode && ctx.promptConfig != null) {
			addRuleIfPresent(rules, ctx.promptConfig, "episodeRule");
		}
		else {
			rules.add("Always stay in character.");
		}

		if (ctx.promptConfig != null) {
			// Censor warning (conditional on AO/RC rating)
			if(ctx.rating == ESRBEnumType.AO || ctx.rating == ESRBEnumType.RC) {
				addRuleIfPresent(rules, ctx.promptConfig, "systemCensorWarning");
			}

			// Response rules (always present when defined)
			addRuleIfPresent(rules, ctx.promptConfig, "responseRules");

			// NLP rules (conditional on useNLP)
			if(useNLP) {
				addRuleIfPresent(rules, ctx.promptConfig, "systemNlp");
			}

			// Revision rules (always present when defined)
			addRuleIfPresent(rules, ctx.promptConfig, "revisionRules");

			// Clarification rules (always present when defined)
			addRuleIfPresent(rules, ctx.promptConfig, "clarificationRules");
		}

		// Number dynamically
		StringBuilder sb = new StringBuilder();
		for(int i = 0; i < rules.size(); i++) {
			if(i > 0) sb.append(System.lineSeparator());
			sb.append((i + 1) + ". " + rules.get(i));
		}
		ctx.replace(TemplatePatternEnumType.DYNAMIC_RULES, sb.toString());
	}

	/// OI-15: Re-apply ${nlp.command} replacement after Stage 7 (buildDynamicRulesReplacement).
	/// Stage 7 can reintroduce ${nlp.command} tokens via NLP rules from promptConfig
	/// (e.g. systemNlp contains "${nlp.command}"). Stage 6 already replaced ${nlp.command}
	/// in the main template, but Stage 7 output may contain new instances.
	private static void reapplyNlpCommand(PromptBuilderContext ctx) {
		if (ctx.nlpCommand != null && ctx.template.contains("${nlp.command}")) {
			ctx.replace(TemplatePatternEnumType.NLP_COMMAND, ctx.nlpCommand);
		}
	}

	private static void buildEpisodeReplacements(PromptBuilderContext ctx) {
		BaseRecord episodeRec = getNextEpisode(ctx.chatConfig);
		String episodicLabel = "";
		String episodeText = "";
		String episodeReminderText = "";
		String episodeRuleText = "Always stay in character";
		String episodeAssistText = "";
		// boolean isEpisode = false;
		if(episodeRec != null) {
			// isEpisode = true;
			ctx.episode = true;
			episodeAssistText = episodeRec.get("episodeAssist");
			if(episodeAssistText == null) episodeAssistText = "";
			episodicLabel = " episodic";
			if (ctx.promptConfig != null) {
				List<String> epRules = ctx.promptConfig.get("episodeRule");
				if (epRules != null && !epRules.isEmpty()) {
					episodeRuleText = epRules.stream().collect(Collectors.joining(System.lineSeparator()));
				}
			}
			StringBuilder elBuff = new StringBuilder();
			StringBuilder epBuff = new StringBuilder(); 
			elBuff.append("EPISODE GUIDANCE:" + System.lineSeparator());
			
			epBuff.append("* Theme: " + episodeRec.get("theme") + System.lineSeparator());
			List<String> stages = episodeRec.get("stages");
			for(String st: stages) {
				epBuff.append("* Stage: " + st + System.lineSeparator());	
			}
			BaseRecord lastEp = getLastEpisode(ctx.chatConfig);
			if(lastEp != null) {
				String sum = lastEp.get("summary");
				if(sum != null) {
					epBuff.append("* Previous Episode: " + sum + System.lineSeparator());
				}
			}
			elBuff.append(epBuff.toString());
			episodeText = elBuff.toString();
			McpContextBuilder epRemBuilder = new McpContextBuilder();
			epRemBuilder.addReminder("am7://reminder/episode", List.of(Map.of("key", "episode-stages", "value", "Follow Episode Stages: " + System.lineSeparator() + epBuff.toString())));
			episodeReminderText = epRemBuilder.build();
		}
		
		
		if(ctx.episode) {
			ctx.replace(TemplatePatternEnumType.AUTO_SCENE, "");
		}
		else {
			boolean auto = (ctx.cscene != null && ctx.cscene.length() > 0);
			if(!auto) {
				ctx.replace(TemplatePatternEnumType.AUTO_SCENE, "Scene: " + ctx.scenel + (ctx.setting != null ? " " + ctx.setting : ""));
	
			}
			else {
				ctx.replace(TemplatePatternEnumType.AUTO_SCENE, "Scene: " + ctx.cscene);
			}
		}
		
		ctx.replace(TemplatePatternEnumType.EPISODIC, episodicLabel);
		ctx.replace(TemplatePatternEnumType.EPISODE_ASSIST, episodeAssistText);
		ctx.replace(TemplatePatternEnumType.EPISODE, episodeText);
		ctx.replace(TemplatePatternEnumType.EPISODE_REMINDER, episodeReminderText);
		ctx.replace(TemplatePatternEnumType.EPISODE_RULE, episodeRuleText);

		
	}

	
	private static void buildRatingNlpConsentReplacements(PromptBuilderContext ctx) {

		String sysNlp = "";
		String assistNlp = "";
		boolean useNLP = ctx.chatConfig.get("useNLP");

		String nlpCommand = null;
		if(useNLP) {
			nlpCommand = ctx.chatConfig.get("nlpCommand");
			if (ctx.promptConfig != null) {
				sysNlp = composeTemplate(ctx.promptConfig.get("systemNlp"));
				assistNlp = composeTemplate(ctx.promptConfig.get("assistantNlp"));
			}
		}

		ctx.replace(TemplatePatternEnumType.NLP, sysNlp);
		ctx.replace(TemplatePatternEnumType.NLP_WARN, assistNlp);

		String sysCens = "";
		String assistCens = "";
		ESRBEnumType rating = ctx.chatConfig.getEnum("rating");
		if((rating == ESRBEnumType.AO || rating == ESRBEnumType.RC) && ctx.promptConfig != null) {
			sysCens = composeTemplate(ctx.promptConfig.get("systemCensorWarning"));
			assistCens = composeTemplate(ctx.promptConfig.get("assistantCensorWarning"));

		}

		String uconpref = (ctx.promptConfig != null) ? composeTemplate(ctx.promptConfig.get("userConsentPrefix")) : "";
		String ucons = "";
		if(rating == ESRBEnumType.M || rating == ESRBEnumType.AO || rating == ESRBEnumType.RC) {
			ucons = (ctx.promptConfig != null) ? composeTemplate(ctx.promptConfig.get("userConsentRating")) : "";
		}
		if(useNLP) {
			if(ucons.length() > 0) ucons += " and ";
			ucons += (ctx.promptConfig != null) ? composeTemplate(ctx.promptConfig.get("userConsentNlp")) : "";
		}
		String nlpReminderBlock = "";
		if(useNLP) {
			McpContextBuilder nlpRemBuilder = new McpContextBuilder();
			nlpRemBuilder.addReminder("am7://reminder/nlp", List.of(Map.of("key", "nlp-command", "value", "${nlp.command}")));
			nlpReminderBlock = nlpRemBuilder.build();
		}
		ctx.replace(TemplatePatternEnumType.NLP_REMINDER, nlpReminderBlock);
		ctx.replace(TemplatePatternEnumType.USER_CONSENT, ucons.length() > 0 ? uconpref + ucons + ".": "");
		ctx.nlpCommand = nlpCommand;
		ctx.replace(TemplatePatternEnumType.NLP_COMMAND, nlpCommand);
		ctx.replace(TemplatePatternEnumType.CENSOR_WARN, sysCens);
		ctx.replace(TemplatePatternEnumType.ASSISTANT_CENSOR_WARN, assistCens);
	}
	
	private static void buildPronounAgeTradeReplacements(PromptBuilderContext ctx) {
		if(ctx.userChar == null || ctx.systemChar == null) {
			/// No character pair: the point-of-view tokens do not depend on a character, the rest go neutral.
			String who = "I'll start" + (ctx.episode ? " the episode" : "") + ":";
			if(!"system".equals(ctx.chatConfig.get("startMode"))) {
				who = "You start" + (ctx.episode ? " the episode" : "") + ".";
			}
			ctx.replace(TemplatePatternEnumType.FIRST_SECOND_POSSESSIVE, ctx.firstPerson ? "my" : "your");
			ctx.replace(TemplatePatternEnumType.FIRST_SECOND_WHO, who);
			ctx.replace(TemplatePatternEnumType.FIRST_SECOND_TO_BE, ctx.firstPerson ? "I am" : "You are");
			ctx.replace(TemplatePatternEnumType.FIRST_SECOND_NAME, ctx.firstPerson ? NO_SYSTEM_NAME : NO_USER_NAME);
			ctx.replace(TemplatePatternEnumType.PERSPECTIVE, "");
			ctx.replace(TemplatePatternEnumType.AGE_GUIDANCE, "");
			replaceMissingCharacter(ctx, true);
			replaceMissingCharacter(ctx, false);
			return;
		}

		String ugen = NarrativeUtil.promptGender(ctx.userChar);
		String sgen = NarrativeUtil.promptGender(ctx.systemChar);
		String ucppro = "His";
		String uppro = "his";
		String ucpro = "He";
		String upro = "he";

		if(ugen.equals("female")) {
			ucppro = "Her";
			ucpro = "She";
			uppro = "her";
			upro = "she";
		}
		
		String scppro = "His";
		String sppro = "his";
		String scpro = "He";
		String spro = "he";

		if(sgen.equals("female")) {
			scppro = "Her";
			scpro = "She";
			sppro = "her";
			spro = "she";
		}

		String ujobDesc = "";
		List<String> utrades = ctx.userChar.get(OlioFieldNames.FIELD_TRADES);
		if(utrades.size() > 0) {
			ujobDesc =" " + utrades.get(0).toLowerCase();
		}
		
		String sjobDesc = "";
		List<String> strades = ctx.systemChar.get(OlioFieldNames.FIELD_TRADES);
		if(strades.size() > 0) {
			sjobDesc =" " + strades.get(0).toLowerCase();
		}		
		int sage = NarrativeUtil.promptAge(ctx.systemChar.get(FieldNames.FIELD_AGE));
		int uage = NarrativeUtil.promptAge(ctx.userChar.get(FieldNames.FIELD_AGE));

		String sper = "";
		if((sgen.equals("male") || sgen.equals("female")) && ctx.promptConfig != null) {
			List<String> per = ctx.promptConfig.get(sgen + "Perspective");
			if(per != null && per.size() > 0) {
				// Matcher.quoteReplacement(
				sper = per.stream().collect(Collectors.joining(System.lineSeparator()));
			}
		}

		
		String whoStart = "I'll start" + (ctx.episode ? " the episode" : "") + ":";
		if(!"system".equals(ctx.chatConfig.get("startMode"))) {
			whoStart = "You start" + (ctx.episode ? " the episode" : "") + ".";
		}

		ctx.replace(TemplatePatternEnumType.FIRST_SECOND_POSSESSIVE, ctx.firstPerson ? "my" : "your");
		ctx.replace(TemplatePatternEnumType.FIRST_SECOND_WHO, whoStart);
		ctx.replace(TemplatePatternEnumType.FIRST_SECOND_TO_BE, ctx.firstPerson ? "I am" : "You are");
		ctx.replace(TemplatePatternEnumType.FIRST_SECOND_NAME, NarrativeUtil.promptFirstName(ctx.firstPerson ? ctx.systemChar : ctx.userChar));
		ctx.replace(TemplatePatternEnumType.USER_GENDER, ugen);
		ctx.replace(TemplatePatternEnumType.SYSTEM_GENDER, sgen);

		ctx.replace(TemplatePatternEnumType.PERSPECTIVE, sper);
		ctx.replace(TemplatePatternEnumType.SYSTEM_ASG, sage + " year old " + sgen + sjobDesc);
		ctx.replace(TemplatePatternEnumType.USER_ASG, uage + " year old " + ugen + ujobDesc);

		ctx.replace(TemplatePatternEnumType.USER_CAPITAL_PRONOUN, ucpro);
		ctx.replace(TemplatePatternEnumType.USER_PRONOUN, upro);
		ctx.replace(TemplatePatternEnumType.USER_POSSESSIVE_PRONOUN, uppro);
		ctx.replace(TemplatePatternEnumType.USER_CAPITAL_POSSESSIVE_PRONOUN, ucppro);

		ctx.replace(TemplatePatternEnumType.SYSTEM_CAPITAL_PRONOUN, scpro);
		ctx.replace(TemplatePatternEnumType.SYSTEM_PRONOUN, spro);
		ctx.replace(TemplatePatternEnumType.SYSTEM_POSSESSIVE_PRONOUN, sppro);
		ctx.replace(TemplatePatternEnumType.SYSTEM_CAPITAL_POSSESSIVE_PRONOUN, scppro);
		
		ctx.replace(TemplatePatternEnumType.SYSTEM_TRADE, (sjobDesc.length() > 0 ? sjobDesc : "unemployed"));
		ctx.replace(TemplatePatternEnumType.USER_TRADE, (ujobDesc.length() > 0 ? ujobDesc : "unemployed"));

		/// Phase 13g: ${ageGuidance} — explicit age-appropriate behavior guidance for system character
		String sname = NarrativeUtil.promptFirstName(ctx.systemChar);
		ctx.replace(TemplatePatternEnumType.AGE_GUIDANCE, buildAgeGuidance(sage, sname, sgen));
	}

	/// Phase 13g: Generate age-appropriate behavior guidance for the system character.
	/// Ensures the LLM portrays the character at their actual age level.
	private static String buildAgeGuidance(int age, String name, String gender) {
		String pro = "male".equals(gender) ? "he" : "she";
		String capPro = pro.substring(0, 1).toUpperCase() + pro.substring(1);
		String pos = "male".equals(gender) ? "his" : "her";

		String bracket;
		if (age <= 5) bracket = "child_0_5";
		else if (age <= 9) bracket = "child_6_9";
		else if (age <= 12) bracket = "preteen_10_12";
		else if (age <= 15) bracket = "teen_13_15";
		else if (age <= 17) bracket = "teen_16_17";
		else if (age <= 25) bracket = "youngAdult_18_25";
		else if (age >= 70) bracket = "elderly_70_plus";
		else if (age >= 55) bracket = "middleAged_55_69";
		else return "";

		String template = PromptResourceUtil.getEntry("ageGuidance", bracket, "text");
		if (template == null) return "";

		template = PromptResourceUtil.replaceToken(template, "name", name);
		template = PromptResourceUtil.replaceToken(template, "age", String.valueOf(age));
		template = PromptResourceUtil.replaceToken(template, "pro", pro);
		template = PromptResourceUtil.replaceToken(template, "capPro", capPro);
		template = PromptResourceUtil.replaceToken(template, "pos", pos);
		return template;
	}
	
	private static void buildRatingReplacements(PromptBuilderContext ctx) {
		ESRBEnumType rating = ctx.chatConfig.getEnum("rating");
		ctx.replace(TemplatePatternEnumType.RATING_NAME, ESRBEnumType.getESRBName(rating));
		ctx.replace(TemplatePatternEnumType.RATING, rating.toString());
		ctx.replace(TemplatePatternEnumType.RATING_DESCRIPTION, ESRBEnumType.getESRBShortDescription(rating));
		ctx.replace(TemplatePatternEnumType.RATING_RESTRICT, ESRBEnumType.getESRBRestriction(rating));
		ctx.replace(TemplatePatternEnumType.RATING_MPA, ESRBEnumType.getESRBMPA(rating));
	}
	
	private static void buildCharacterDescriptionReplacements(PromptBuilderContext ctx) {
		if(ctx.userChar != null) {
			ctx.replace(TemplatePatternEnumType.USER_FIRST_NAME, NarrativeUtil.promptFirstName(ctx.userChar));
			ctx.replace(TemplatePatternEnumType.USER_FULL_NAME, NarrativeUtil.promptFullName(ctx.userChar));
			ctx.replace(TemplatePatternEnumType.USER_CHARACTER_DESCRIPTION, NarrativeUtil.describeForPrompt(ctx.userChar));
			ctx.replace(TemplatePatternEnumType.USER_CHARACTER_DESCRIPTION_PUBLIC, NarrativeUtil.describeForPrompt(null, ctx.userChar, true, false, false));
			ctx.replace(TemplatePatternEnumType.USER_CHARACTER_DESCRIPTION_LIGHT, NarrativeUtil.describeForPrompt(null, ctx.userChar, false, true, false));			
		}
		if(ctx.systemChar != null) {
			ctx.replace(TemplatePatternEnumType.SYSTEM_FIRST_NAME, NarrativeUtil.promptFirstName(ctx.systemChar));
			ctx.replace(TemplatePatternEnumType.SYSTEM_FULL_NAME, NarrativeUtil.promptFullName(ctx.systemChar));
			ctx.replace(TemplatePatternEnumType.SYSTEM_CHARACTER_DESCRIPTION, NarrativeUtil.describeForPrompt(ctx.systemChar));
			ctx.replace(TemplatePatternEnumType.SYSTEM_CHARACTER_DESCRIPTION_PUBLIC, NarrativeUtil.describeForPrompt(null, ctx.systemChar, true, false, false));
			ctx.replace(TemplatePatternEnumType.SYSTEM_CHARACTER_DESCRIPTION_LIGHT, NarrativeUtil.describeForPrompt(null, ctx.systemChar, false, true, false));
		}
		else {
			replaceMissingCharacter(ctx, true);
		}
		if(ctx.userChar == null) {
			replaceMissingCharacter(ctx, false);
		}
	}

	/// Names used for a missing character pair, so a template sentence such as "You are ${system.firstName}" still
	/// reads as English instead of shipping the raw token.
	static final String NO_SYSTEM_NAME = "the assistant";
	static final String NO_USER_NAME = "the user";

	/// Neutral values for every token of one character side when the session has no character pair (see
	/// PromptBuilderContext): names become the role, pronouns become they/their, descriptive tokens become empty.
	static void replaceMissingCharacter(PromptBuilderContext ctx, boolean system) {
		if(system) {
			ctx.replace(TemplatePatternEnumType.SYSTEM_FIRST_NAME, NO_SYSTEM_NAME);
			ctx.replace(TemplatePatternEnumType.SYSTEM_FULL_NAME, NO_SYSTEM_NAME);
			ctx.replace(TemplatePatternEnumType.SYSTEM_CHARACTER_DESCRIPTION, "");
			ctx.replace(TemplatePatternEnumType.SYSTEM_CHARACTER_DESCRIPTION_PUBLIC, "");
			ctx.replace(TemplatePatternEnumType.SYSTEM_CHARACTER_DESCRIPTION_LIGHT, "");
			ctx.replace(TemplatePatternEnumType.SYSTEM_GENDER, "");
			ctx.replace(TemplatePatternEnumType.SYSTEM_ASG, "");
			ctx.replace(TemplatePatternEnumType.SYSTEM_RACE, "");
			ctx.replace(TemplatePatternEnumType.SYSTEM_TRADE, "");
			ctx.replace(TemplatePatternEnumType.SYSTEM_CAPITAL_PRONOUN, "They");
			ctx.replace(TemplatePatternEnumType.SYSTEM_PRONOUN, "they");
			ctx.replace(TemplatePatternEnumType.SYSTEM_POSSESSIVE_PRONOUN, "their");
			ctx.replace(TemplatePatternEnumType.SYSTEM_CAPITAL_POSSESSIVE_PRONOUN, "Their");
		}
		else {
			ctx.replace(TemplatePatternEnumType.USER_FIRST_NAME, NO_USER_NAME);
			ctx.replace(TemplatePatternEnumType.USER_FULL_NAME, NO_USER_NAME);
			ctx.replace(TemplatePatternEnumType.USER_CHARACTER_DESCRIPTION, "");
			ctx.replace(TemplatePatternEnumType.USER_CHARACTER_DESCRIPTION_PUBLIC, "");
			ctx.replace(TemplatePatternEnumType.USER_CHARACTER_DESCRIPTION_LIGHT, "");
			ctx.replace(TemplatePatternEnumType.USER_GENDER, "");
			ctx.replace(TemplatePatternEnumType.USER_ASG, "");
			ctx.replace(TemplatePatternEnumType.USER_RACE, "");
			ctx.replace(TemplatePatternEnumType.USER_TRADE, "");
			ctx.replace(TemplatePatternEnumType.USER_CAPITAL_PRONOUN, "They");
			ctx.replace(TemplatePatternEnumType.USER_PRONOUN, "they");
			ctx.replace(TemplatePatternEnumType.USER_POSSESSIVE_PRONOUN, "their");
			ctx.replace(TemplatePatternEnumType.USER_CAPITAL_POSSESSIVE_PRONOUN, "Their");
		}
	}

	
}
