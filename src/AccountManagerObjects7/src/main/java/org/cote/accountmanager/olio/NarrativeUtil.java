package org.cote.accountmanager.olio;

import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.cote.accountmanager.exceptions.FactoryException;
import org.cote.accountmanager.exceptions.FieldException;
import org.cote.accountmanager.exceptions.ModelNotFoundException;
import org.cote.accountmanager.exceptions.ValueException;
import org.cote.accountmanager.io.IOSystem;
import org.cote.accountmanager.io.ParameterList;
import org.cote.accountmanager.io.Queue;
import org.cote.accountmanager.olio.personality.DarkTetradUtil;
import org.cote.accountmanager.olio.schema.OlioFieldNames;
import org.cote.accountmanager.olio.schema.OlioModelNames;
import org.cote.accountmanager.olio.sd.SDUtil;
import org.cote.accountmanager.personality.CompatibilityEnumType;
import org.cote.accountmanager.personality.MBTIUtil;
import org.cote.accountmanager.personality.OCEANUtil;
import org.cote.accountmanager.olio.llm.ChatParticipants;
import org.cote.accountmanager.record.BaseRecord;
import org.cote.accountmanager.record.RecordFactory;
import org.cote.accountmanager.schema.FieldNames;
import org.cote.accountmanager.schema.type.ComparatorEnumType;
import org.cote.accountmanager.schema.type.TerrainEnumType;
import org.cote.accountmanager.util.JSONUtil;
import org.cote.accountmanager.util.ResourceUtil;

public class NarrativeUtil {
	public static final Logger logger = LogManager.getLogger(NarrativeUtil.class);
	
	private static SecureRandom rand = new SecureRandom();
	private static boolean describePatterns = true;
	private static boolean describeFabrics = true;
	private static boolean describeApparelColors = true;
	private static boolean describeMagic = false;
	
	
	
	public static boolean isDescribeMagic() {
		return describeMagic;
	}

	public static void setDescribeMagic(boolean describeMagic) {
		NarrativeUtil.describeMagic = describeMagic;
	}

	public static boolean isDescribeApparelColors() {
		return describeApparelColors;
	}

	public static void setDescribeApparelColors(boolean describeApparelColors) {
		NarrativeUtil.describeApparelColors = describeApparelColors;
	}

	public static boolean isDescribeFabrics() {
		return describeFabrics;
	}

	public static void setDescribeFabrics(boolean describeFabrics) {
		NarrativeUtil.describeFabrics = describeFabrics;
	}

	public static boolean isDescribePatterns() {
		return describePatterns;
	}
	
	public static void setDescribePatterns(boolean describePatterns) {
		NarrativeUtil.describePatterns = describePatterns;
	}

	private static String[] settings = new String[0];
	public static String[] getSettings() {
		if(settings.length == 0) {
			settings = JSONUtil.importObject(ResourceUtil.getInstance().getResource("olio/settings.json"), String[].class);
		}
		return settings;
	}
	public static String getRandomSetting() {
		String[] aset = getSettings();
		String[] sets = aset[rand.nextInt(aset.length)].split("\\|");
		return sets[0] + ", circa " + sets[1] + ".";
	}
	
	
	public static String getDarkTetradDescription(PersonalityProfile prof) {
		StringBuilder desc = new StringBuilder();

		StringBuilder desc2 = new StringBuilder();

		String gender = prof.getGender();
		String pro = ("male".equals(gender) ? "He" : "She");
		if(prof.isAggressive()) {
			desc.append("is physically and verbally aggressive");
		}
		if(prof.isMachiavellian()) {
			if(desc.length() > 0) desc.append(", ");
			desc.append("may be manipulative, calculating, or be motivated by self-interest");
		}

		if(prof.isNarcissist()) {
			if(desc.length() > 0) desc.append(", ");
			desc.append("may show arrogance, entitlement, self-importance, or superiority");
		}
		if(prof.isPsychopath()) {
			if(desc.length() > 0) desc.append(", and ");
			desc.append("may be unemotional, impulsive, unempathetic, and thrill-seeking");
		}
		if(prof.isSadist()) {
			if(desc.length() > 0) desc.append(", and ");
			desc.append("may enjoy cruelty, and be reactive or petty");
		}
		String tetradName = DarkTetradUtil.getDarkTetradName(prof.getDarkTetradKey());
		if(tetradName != null) {
			desc2.append(pro + " is " + tetradName + ".");
		}
		if(desc.length() > 0) {
			desc2.append(" " + pro + " " + desc.toString() + ".");
		}
		return desc2.toString();
	}
	public static String getEthnicityDescription(List<String> eths, String other) {
		if(other != null && other.length() > 0) {
			return other;
		}
		StringBuilder desc = new StringBuilder();
		if(eths == null) return desc.toString();
		for(String rc: eths) {
			EthnicityEnumType ret = EthnicityEnumType.valueOf(rc);
			if(desc.length() > 0) desc.append(" and ");
			desc.append(EthnicityEnumType.valueOf(ret));
		}
		return desc.toString();
	}
	/**
	 * No-label overload: the Custom constant ({@code O}) is DROPPED, never rendered as the word
	 * "Custom". Callers that have the record's {@code raceLabel} should use the two-argument form.
	 */
	public static String getRaceDescription(List<String> races) {
		return getRaceDescription(races, null);
	}

	/**
	 * Human-readable race phrase for a {@code charPerson.race} list of {@link RaceEnumType}
	 * constant names, joined with " and ".
	 *
	 * <p>The Custom constant ({@code O}) is a sink for a race the enum does not name; its
	 * human-readable name is the record's {@code raceLabel}. Each {@code O} element is replaced by
	 * {@code customLabel} when that is {@link #isMeaningful meaningful}, and SKIPPED entirely
	 * otherwise — no dangling conjunction: {@code ["E","O"]} with a null label is exactly "White",
	 * {@code ["O"]} with a null label is "". The literal word "Custom" is never emitted into a
	 * narration, LLM prompt or SD prompt. Every other element renders via
	 * {@link RaceEnumType#valueOf(RaceEnumType)} exactly as before.
	 */
	public static String getRaceDescription(List<String> races, String customLabel) {
		return String.join(" and ", describeRaces(races, customLabel));
	}

	/**
	 * The element-wise form of {@link #getRaceDescription(List, String)}: a NEW list of
	 * human-readable race names in which each Custom constant ({@code O}) is substituted by
	 * {@code customLabel} (when meaningful) or dropped (when not). Non-custom constant names map to
	 * their {@link RaceEnumType} labels. Never returns null; the input list is not modified. This is
	 * what {@code QueryPlan.filterRecord(rec, decorate=true)} uses to decorate the LLM-facing
	 * character export, so the label substitution lives here with the rest of the race vocabulary
	 * rather than in the IO layer.
	 */
	public static List<String> describeRaces(List<String> races, String customLabel) {
		List<String> out = new ArrayList<>();
		if(races == null) return out;
		String label = cleanRaceLabel(customLabel);
		for(String rc: races) {
			if(RaceEnumType.isCustom(rc)) {
				if(label != null) out.add(label);
				continue;
			}
			RaceEnumType ret = RaceEnumType.valueOf(rc);
			out.add(RaceEnumType.valueOf(ret));
		}
		return out;
	}

	/**
	 * The record's {@code raceLabel}, or null when the record does not carry the field (an
	 * unprojected read) or the value is not {@link #isMeaningful meaningful}. Reads via
	 * {@code hasField} first so a projection that omitted the column is not auto-materialized as a
	 * null field on the record.
	 */
	public static String getRaceLabel(BaseRecord person) {
		if(person == null || !person.hasField(OlioFieldNames.FIELD_RACE_LABEL)) return null;
		return cleanRaceLabel(person.get(OlioFieldNames.FIELD_RACE_LABEL));
	}

	/// raceLabel is client-writable (PATCH, cast data) and is rendered straight into narration and
	/// SD prompts, so control characters (newlines, tabs, escapes) are replaced with a space before
	/// the value is used anywhere. Applied on both the write path (PictureBookUtil.resolveTextRaceLabel /
	/// normalizeCastRace) and every read. Null when nothing meaningful remains.
	public static String cleanRaceLabel(String label) {
		if(label == null) return null;
		String cleaned = label.replaceAll("\\p{Cntrl}+", " ").replaceAll("\\s{2,}", " ").trim();
		return isMeaningful(cleaned) ? cleaned : null;
	}
	
	public static List<String> describeVisibleTarget(BaseRecord targ, boolean all){
		List<String> desc = new ArrayList<>();
		boolean alive = targ.get("state.alive");
		
		if(targ.getSchema().equals(OlioModelNames.MODEL_CHAR_PERSON)) {
			int age = targ.get(FieldNames.FIELD_AGE);
			String gender = targ.get(FieldNames.FIELD_GENDER);
			desc.add("Race: " + NarrativeUtil.getRaceDescription(targ.get(OlioFieldNames.FIELD_RACE), getRaceLabel(targ)));
			desc.add("Age: " + age);
			desc.add("Gender: " + gender);
			desc.add("Eyes: " + targ.get("eyeColor.name"));
			String tStyle = targ.get(OlioFieldNames.FIELD_HAIR_STYLE);
			desc.add("Hair: " + tStyle + (isBald(tStyle) ? "" : " " + targ.get("hairColor.name")));
			List<BaseRecord> wearl = ApparelUtil.getWearing(targ);
			WearLevelEnumType wet = WearLevelEnumType.UNKNOWN;
			if(wearl.size() == 0) {
				desc.add("Wear: Naked");
			}

			for(BaseRecord w : wearl) {
				WearLevelEnumType wel = w.getEnum(OlioFieldNames.FIELD_LEVEL);
				if(wet == WearLevelEnumType.UNKNOWN) {
					wet = wel;
				}
				if(!all && WearLevelEnumType.valueOf(wel) < WearLevelEnumType.valueOf(WearLevelEnumType.SUIT)) {
					logger.warn("Stop looking at " + wel.toString());
					break;
				}
				/*
				if(!all && wet != wel && WearLevelEnumType.valueOf(wel) < WearLevelEnumType.valueOf(WearLevelEnumType.SUIT)) {
					logger.warn("Stop looking at " + wel.toString());
					break;
				}
				*/
				desc.add("Wear: " + NarrativeUtil.describeWearable(w));
			}

		}
		else if(targ.getSchema().equals(OlioModelNames.MODEL_ANIMAL)) {
			desc.add((alive ? "" : "Dead ") + targ.get(FieldNames.FIELD_NAME));
		}
		
		return desc;
	}
	
	public static String describeArmament(PersonalityProfile pp) {
		StringBuilder buff = new StringBuilder();
		if(pp.getRecord().get(OlioFieldNames.FIELD_STORE_ITEMS)  == null) {
			return buff.toString();
		}
		List<BaseRecord> items = ((List<BaseRecord>)pp.getRecord().get(OlioFieldNames.FIELD_STORE_ITEMS)).stream().filter(w -> ("weapon".equals(w.get(OlioFieldNames.FIELD_CATEGORY)) || "armor".equals(w.get(OlioFieldNames.FIELD_CATEGORY)))).collect(Collectors.toList());
		if(items.size() == 0) {
			buff.append("unarmed");
		}
		else {
			buff.append("armed with");
			String andl = "";
			//for(BaseRecord w: items) {
			for(int i = 0; i < items.size(); i++) {
				BaseRecord w = items.get(i);
				String mat = "plastic";
				List<String> mats = w.get(OlioFieldNames.FIELD_MATERIALS);
				if(mats.size() > 0) mat = mats.get(0);
				buff.append(andl + " " + mat + " " + w.get(FieldNames.FIELD_NAME));
				andl = ", " + (i == items.size() - 2 ? "and" : "");
			}
		}

		return buff.toString();
	}

	public static String describeOutfit(PersonalityProfile pp) {
		return describeOutfit(pp, false);
	}

	public static String describeWearable(BaseRecord w) {
		StringBuilder buff = new StringBuilder();

		BaseRecord q = null;
		List<BaseRecord> qs = w.get(OlioFieldNames.FIELD_QUALITIES);
		if(qs.size() > 0) {
			q = qs.get(0);
		}
		double opac = 1.0;
		double shin = 0.0;
		double smoo = 0.0;
		if(q != null) {
			opac = q.get(OlioFieldNames.FIELD_OPACITY);
			shin = q.get(OlioFieldNames.FIELD_GLOSSINESS);
			smoo = q.get(OlioFieldNames.FIELD_SMOOTHNESS);
		}
		
		String col = getColor(w, OlioFieldNames.FIELD_COLOR);
		// (w.get("color.name") != null ? " " + ((String)w.get("color.name")).toLowerCase() : "");
		/// Defence-in-depth: the colour FK can be null (e.g. a shadow clone whose shared-library colour was
		/// dropped), and getColor then returns null - appended unconditionally below, that renders as the
		/// literal four-character word "null" in the SD prompt. isMeaningful also screens the "null"/"n/a"/
		/// "unknown" strings an upstream extractor can leave. Normalise anything non-meaningful to empty.
		col = isMeaningful(col) ? col.replaceAll("\\([^()]*\\)", "") : "";
		String pat = (w.get("pattern.name") != null ? " " + ((String)w.get("pattern.name")).toLowerCase().replace(" pattern", "") : "");
		String fab = (w.get(OlioFieldNames.FIELD_FABRIC) != null ? " " + ((String)w.get(OlioFieldNames.FIELD_FABRIC)).toLowerCase() : "");
		List<String> locs = w.get(FieldNames.FIELD_LOCATION);
		String loc = (locs.size() > 0 ? " " + locs.get(0) : "");
		String name = w.get(FieldNames.FIELD_NAME);
		if(name.contains("pierc")) {
			name = "pierced" + loc + " ring";
			pat = "";
		}
		String opacs = "";
		if(opac > 0.0 && opac <= 0.25) {
			opacs = " see-through";
		}
		String shins = "";
		if(shin >= 0.7) {
			shins = " shiny";
		}

		buff.append(shins + opacs + " " + (describeApparelColors ? col : "") + (describePatterns ? pat : "") + (describeFabrics ? fab : "") + " " + name);

		return buff.toString();
	}
	public static String describeOutfit(PersonalityProfile pp, boolean includeOuterArms) {
		return describeOutfit(pp.getRecord(), includeOuterArms);
	}

	/**
	 * Plain-BaseRecord overload — lets callers describe a character's current outfit (e.g.
	 * PictureBookUtil.createCharPerson) without needing a full PersonalityProfile wrapper. Only
	 * ever calls plain-BaseRecord APIs (ApparelUtil.getWearing/describeWearable), so this is a
	 * mechanical extraction of the original PersonalityProfile-based body, not new prompt logic.
	 */
	public static String describeOutfit(BaseRecord person, boolean includeOuterArms) {

		StringBuilder buff = new StringBuilder();
		List<BaseRecord> wearl = ApparelUtil.getWearing(person);
		if(wearl.size() == 0) {
			buff.append("naked/nude, wearing no clothes");
		}
		else {
			buff.append("wearing");
			String andl = "";
			// for(BaseRecord w: wearl) {
			for(int i = 0; i < wearl.size(); i++) {
				BaseRecord w = wearl.get(i);
				WearLevelEnumType lvle = w.getEnum(OlioFieldNames.FIELD_LEVEL);
				int lvl = WearLevelEnumType.valueOf(lvle);
				if(!includeOuterArms && lvl >= WearLevelEnumType.valueOf(WearLevelEnumType.OUTER)) {
					continue;
				}
				buff.append(andl + describeWearable(w));
				andl = "," + (i == wearl.size() - 2 ? " and" : "");
			}
		}
		return buff.toString();
		
	}
	
	public static String describeInteraction(BaseRecord inter) {
		if(inter == null) {
			logger.warn("Null interaction");
			return "Nothing happened.";
		}
		IOSystem.getActiveContext().getReader().populate(inter, 2);
		String aname = inter.get("actor.firstName");
		InteractionEnumType type = inter.getEnum(FieldNames.FIELD_TYPE);
		AlignmentEnumType aalign = inter.getEnum(OlioFieldNames.FIELD_ACTOR_ALIGNMENT);
		ThreatEnumType athr = inter.getEnum(OlioFieldNames.FIELD_ACTOR_THREAT);
		CharacterRoleEnumType arol = inter.getEnum(OlioFieldNames.FIELD_ACTOR_ROLE);
		ReasonEnumType area = inter.getEnum(OlioFieldNames.FIELD_ACTOR_REASON);
		OutcomeEnumType aout = inter.getEnum("actorOutcome");
		String iname = inter.get("interactor.firstName");
		AlignmentEnumType ialign = inter.getEnum(OlioFieldNames.FIELD_INTERACTOR_ALIGNMENT);
		ThreatEnumType ithr = inter.getEnum(OlioFieldNames.FIELD_INTERACTOR_THREAT);
		CharacterRoleEnumType irol = inter.getEnum(OlioFieldNames.FIELD_INTERACTOR_ROLE);
		ReasonEnumType irea = inter.getEnum(OlioFieldNames.FIELD_INTERACTOR_REASON);
		OutcomeEnumType iout = inter.getEnum("interactorOutcome");
		StringBuilder  buff = new StringBuilder();
		String athreat = "";
		if(athr != ThreatEnumType.NONE) {
			//athreat = " and is a " + athr.toString().replace("_", " ").toLowerCase() + " threat to ";
			athreat = " is threatening";
		}
		String ithreat = "";
		if(ithr != ThreatEnumType.NONE) {
			//ithreat = " and is a " + ithr.toString().replace("_", " ").toLowerCase() + " threat to ";
			ithreat = " is threatening";
		}
		
		String actorGen = inter.get("actor.gender");
		String pro1 = ("male".equals(actorGen) ? "him" : "her");
		String pro12 = ("male".equals(actorGen) ? "he" : "she");
		String iactorGen = inter.get("interactor.gender");
		String pro2 = ("male".equals(iactorGen) ? "him" : "her");
		String pro22 = ("male".equals(iactorGen) ? "he" : "she");

		
		
		/*
		buff.append(aname + " acts like a " + arol.toString().replace("_", " ").toLowerCase() + athreat + iname + " due to " + area.toString().replace("_", " ").toLowerCase() + ".");
		buff.append(" " + iname + " reacts like a " + irol.toString().replace("_", " ").toLowerCase() + ithreat + aname + " due to " + irea.toString().replace("_", " ").toLowerCase() + ".");
		buff.append(" This " + type.toString().replace("_", " ").toLowerCase() + " interaction has a " + aout.toString().replace("_", " ").toLowerCase() + " outcome for " + aname + ", and a " + iout.toString().replace("_", " ").toLowerCase() + " outcome for " + iname + ".");
		*/
		buff.append(aname + athreat + " " + getRoleDescription(arol) + " " + iname + " and " + getOutcomeDescription(aout) + " to " + getInteractionDescription(type) + " " + pro2 + " because " + pro12 + " " + getReasonDescription(area) + ".");
		//buff.append(" " + iname + ithreat + " " + getRoleDescription(irol) + " " + aname + " and " + getOutcomeDescription(iout) + " to respond to " + aname + "'s attempt to " + getInteractionDescription(type) + " " + pro2 + " because " + pro22 + " " + getReasonDescription(irea));
		buff.append(" " + iname + ithreat + " " + getRoleDescription(irol) + " " + aname +  " and " + pro22 + " " + getOutcomeDescription(iout) + " because " + pro22 + " " + getReasonDescription(irea));
		buff.append(".");
		return buff.toString();
	}
	
	public static String getOutcomeDescription(OutcomeEnumType type) {
		String desc = "";
		switch(type) {
			case VERY_FAVORABLE:
				desc = "wildly succeeds";
				break;
			case FAVORABLE:
				desc = "succeeds";
				break;
			case EQUILIBRIUM:
				desc = "attempts without success";
				break;
			case UNFAVORABLE:
				desc = "fails";
				break;
			case VERY_UNFAVORABLE:
				desc = "miserably fails";
				break;
		}
		return desc;
	}
	
	public static String getRoleDescription(CharacterRoleEnumType type) {
		String desc = "wants to hang around";
		switch(type) {
			case ACQUAINTENCE:
				desc = "wants to get to know";
				break;
			case ANTAGONIST:
				desc = "works in opposition to";
				break;
			case ANTIHERO:
				desc = "behaves unexpectedly to";
				break;
			case CONFIDANT:
				desc = "wants to confide in";
				break;
			case CONTAGONIST:
				desc = "plots against";
				break;
			case DEUTERAGONIST:
				desc = "is ready to back-up";
				break;
			case ENEMY_INTEREST:
				desc = "is enemies with";
				break;
			case FOIL:
				desc = "challenges beliefs held by";
				break;
			case GUIDE:
				desc = "wants to chaperone";
				break;
			case HENCHMAN:
				desc = "contributes to any villainy of";
				break;
			case INDETERMINATE:
				break;
			case LOVE_INTEREST:
				desc = "wants an intimate relationship with";
				break;
			case STRANGER:
				desc = "doesn't know";
				break;
			case FRIEND_INTEREST:
				desc = "wants to become friends with";
				break;
			case COMPANION:
				desc = "is a friend and companion with";
				break;
			case PROTAGONIST:
				desc = "wants to do good works with";
				break;
			case TEMPTRESS:
				desc = "wants to use her mind and body to tempt";
				break;
		}
		return desc;
	}
	public static String getReasonDescription(ReasonEnumType type) {
		String desc = "no reason";
		switch(type) {
			case AGE:
				desc = "noticed a difference in age";
				break;
			case ALOOFNESS:
				desc = "doesn't want to engage";
				break;
			case AMORALITY:
				desc = "has no moral compunction";
				break;
			case ATTRACTION:
				desc = "is physically attracted";
				break;
			case ATTRACTIVE_NARCISSISM:
				desc = "is vane and is physically attracted";
				break;
			case AVARICE:
				desc = "is extremely greedy";
				break;
			case COERCION:
				desc = "wants to coerce";
				break;
			case COMMERCE:
				desc = "wants to conduct business";
				break;
			case COMMUNITY:
				desc = "wants to build a stronger community";
				break;
			case COMPANIONSHIP:
				desc = "wants to be good friends";
				break;
			case CONFIDENCE:
				desc = "is confident";
				break;
			case COWARDICE:
				desc = "is a coward";
				break;
			case EXTRAVERSION:
				desc = "likes being around people";
				break;
			case FRIENDSHIP:
				desc = "is a friend";
				break;
			case GENEROSITY:
				desc = "is generous";
				break;
			case GUARDIANSHIP:
				desc = "feels protective";
				break;
			case HOSTILITY:
				desc = "is hostile";
				break;
			case IMMATURITY:
				desc = "is immature";
				break;
			case INSTINCT:
				desc = "is driven by instinct";
				break;
			case INTIMACY:
				desc = "feels intimate";
				break;
			case INTIMIDATION:
				desc = "wants to intimidate";
				break;
			case INTRAVERSION:
				desc = "doesn't like being around people";
				break;
			case LESS_ATTRACTIVE:
				desc = "feels less attractive";
				break;
			case MACHIAVELLIANISM:
				desc = "wants to manipulate the situation";
				break;
			case MATURITY:
				desc = "has to show experience";
				break;
			case MORALITY:
				desc = "has a strong sense of morality";
				break;
			case NARCISSISM:
				desc = "is vane";
				break;
			case NONE:
				desc ="isn't really trying";
				break;
			case PEER_PRESSURE:
				desc = "feels peer pressure";
				break;
			case POLITICAL:
				desc = "is politically motivated";
				break;
			case PSYCHOPATHY:
				desc = "is a crazy psycho";
				break;
			case REVENGE:
				desc = "wants revenge";
				break;
			case REVULSION:
				desc = "is revolted";
				break;
			case SANITY:
				desc = "is being sensible";
				break;
			case SENILITY:
				desc = "is senile";
				break;
			case SENSUALITY:
				desc = "is sensual";
				break;
			case SPIRITUALITY:
				desc = "is spiritual";
				break;
			case SOCIALIZE:
				desc = "is social";
				break;
		}
		return desc;
	}
	
	public static String getInteractionGerund(InteractionEnumType type) {
		String desc = "loitering";
		switch(type) {
			case ACCOMMODATE:
				desc = "helping";
				break;
			case ALLY:
				desc = "forming alliances";
				break;
			case BARTER:
				desc = "trading";
				break;
			case BEFRIEND:
				desc = "making friends";
				break;
			case BETRAY:
				desc = "double crossing";
				break;
			case BREAK_UP:
				desc = "ending a relationship";
				break;
			case COERCE:
				desc = "coercing";
				break;
			case COMBAT:
				desc = "fighting";
				break;
			case COMMERCE:
				desc = "commercing";
				break;
			case COMMUNICATE:
				desc = "communicating";
				break;
			case COMPETE:
				desc = "competing";
				break;
			case CONFLICT:
				desc = "enflaming conflict";
				break;
			case CONGREGATE:
				desc = "gathering together";
				break;
			case COOPERATE:
				desc = "cooperating with others";
				break;
			case CORRESPOND:
				desc = "communicating";
				break;
			case CRITICIZE:
				desc = "criticizing";
				break;
			case DATE:
				desc = "dating";
				break;
			case DEBATE:
				desc = "arguing";
				break;
			case DEFEND:
				desc = "protecting themself";
				break;
			case ENTERTAIN:
				desc = "entertaining";
				break;
			case EXCHANGE:
				desc = "trading";
				break;
			case EXPRESS_GRATITUDE:
				desc = "giving thanks";
				break;
			case EXPRESS_INDIFFERENCE:
				desc = "being indifferent";
				break;
			case HELP:
				desc = "helping";
				break;
			case INTIMATE:
				desc = "being intimate";
				break;
			case INVESTIGATE:
				desc = "investigating";
				break;
			case MENTOR:
				desc = "teaching";
				break;
			case NEGOTIATE:
				desc = "negotiating";
				break;
			case OPPOSE:
				desc = "opposing something";
				break;
			case PEER_PRESSURE:
				desc = "pressuring others";
				break;
			case RECREATE:
				desc = "vacationing";
				break;
			case RELATE:
				desc = "building a relationship";
				break;
			case ROMANCE:
				desc = "romancing";
				break;
			case SHUN:
				desc = "ostracizing";
				break;
			case SEPARATE:
				desc ="separating people";
				break;
			case SOCIALIZE:
				desc = "socializing";
				break;
			case THREATEN:
				desc = "threating";
				break;
		}
		return desc;
	}
	
	public static String getInteractionDescription(InteractionEnumType type) {
		String desc = "loiter with";
		switch(type) {
			case ACCOMMODATE:
				desc = "accommodate";
				break;
			case ALLY:
				desc = "form an alliance with";
				break;
			case BARTER:
				desc = "trade with";
				break;
			case BEFRIEND:
				desc = "be friends with";
				break;
			case BETRAY:
				desc = "double cross";
				break;
			case BREAK_UP:
				desc = "end the relationship with";
				break;
			case COERCE:
				desc = "convince";
				break;
			case COMBAT:
				desc = "fight with";
				break;
			case COMMERCE:
				desc = "buy or sell with";
				break;
			case COMMUNICATE:
				desc = "talk to";
				break;
			case COMPETE:
				desc = "prove their better than";
				break;
			case CONFLICT:
				desc = "enflame conflict with";
				break;
			case CONGREGATE:
				desc = "get together with";
				break;
			case COOPERATE:
				desc = "work together with";
				break;
			case CORRESPOND:
				desc = "write a letter to";
				break;
			case CRITICIZE:
				desc = "give positive or negative feedback to";
				break;
			case DATE:
				desc = "attempt a romantic relationship";
				break;
			case DEBATE:
				desc = "challenge the ideas and beliefs of";
				break;
			case DEFEND:
				desc = "protect themselves against";
				break;
			case ENTERTAIN:
				desc = "entertain";
				break;
			case EXCHANGE:
				desc = "trade with";
				break;
			case EXPRESS_GRATITUDE:
				desc = "give thanks to";
				break;
			case EXPRESS_INDIFFERENCE:
				desc = "try to ignore";
				break;
			case HELP:
				desc = "help";
				break;
			case INTIMATE:
				desc = "become intimate with";
				break;
			case INVESTIGATE:
				desc = "investigate";
				break;
			case MENTOR:
				desc = "teach or coach";
				break;
			case NEGOTIATE:
				desc = "come to agreeable terms with";
				break;
			case OPPOSE:
				desc = "stand in opposition against";
				break;
			case PEER_PRESSURE:
				desc = "pressure and convince";
				break;
			case RECREATE:
				desc = "take a break and relax with";
				break;
			case RELATE:
				desc = "continue building a relationship with";
				break;
			case ROMANCE:
				desc = "engage in a romantic moment with";
				break;
			case SHUN:
				desc = "ostracize";
				break;
			case SEPARATE:
				desc ="put some distance between them and";
				break;
			case SOCIALIZE:
				desc = "spend time socializing with";
				break;
			case THREATEN:
				desc = "make verbal or physical threats against";
				break;
		}
		return desc;
	}
	private static String getColor(BaseRecord rec, String field) {
		BaseRecord col = rec.get(field);
		String clr = null;
		if(col != null && col.hasField(FieldNames.FIELD_NAME)) {
			clr = col.get(FieldNames.FIELD_NAME);
			clr = clr.toLowerCase().replaceAll("\\([^()]*\\)", "");
			/*
			int idx = clr.indexOf('(');
			if(idx > -1) {
				clr = clr.substring(0, idx);
			}
			*/
		}
		return clr;
	}
	
	/// Originally based on https://www.geeksforgeeks.org/convert-number-to-words/
	///
	private static String getNumberName(long n)
    {
        long limit = 1000000000000L, t = 0;
 
        // If zero return zero
        if (n == 0)
            return ("Zero");
 
        String multiplier[] = {"", "Trillion", "Billion", "Million", "Thousand" };
        String oneToTwenty[] = { "", "One", "Two", "Three", "Four", "Five", "Six", "Seven", "Eight", "Nine", "Ten", "Eleven", "Twelve", "Thirteen", "Fourteen", "Fifteen", "Sixteen", "Seventeen", "Eighteen", "Nineteen"};
        String tens[] = { "", "Twenty", "Thirty", "Forty",   "Fifty",  "Sixty", "Seventy", "Eighty", "Ninety" };
 
        if (n < 20L) {
            return (oneToTwenty[(int)n]);
        }

        String answer = "";
        for (long i = n; i > 0; i %= limit, limit /= 1000) {
            long curr_hun = i / limit;
            while (curr_hun == 0) {
                i %= limit;
                limit /= 1000;
                curr_hun = i / limit;
                ++t;
            }
            if (curr_hun > 99) {
                answer += (oneToTwenty[(int)curr_hun / 100] + " Hundred ");
            }
            curr_hun = curr_hun % 100;
 
            if (curr_hun > 0 && curr_hun < 20) {
                answer += (oneToTwenty[(int)curr_hun] + " ");
            }
            else if (curr_hun % 10 == 0 && curr_hun != 0) {
                answer += (tens[(int)curr_hun / 10 - 1] + " ");
            }
            else if (curr_hun > 20 && curr_hun < 100) {
                answer += (tens[(int)curr_hun / 10 - 1] + " " + oneToTwenty[(int)curr_hun % 10] + " ");
            }
            if (t < 4) {
                answer += (multiplier[(int)++t] + " ");
            }
        }
        return (answer);
    }
	
	public static String getGenderLabel(String gender, int age) {
		boolean isMale = gender.equals("male");
		String mof = isMale ? "man" : "woman";
		if(age < Rules.MAXIMUM_CHILD_AGE) {
			mof = (isMale ? "boy" : "girl") + " child";
		}
		else if(age <= Rules.MINIMUM_ADULT_AGE) {
			mof = "teenaged " + (isMale ? "boy" : "girl");
		}
		return mof;

	}

	/**
	 * True when the record carries no usable age. {@code age} is a plain int column, so a character
	 * whose age was never set reads 0 - a picture-book character the manuscript never aged, a
	 * character created through the generic editor with the field left blank. Non-positive is the
	 * only signal there is; {@code birthDate} is the epoch default on those same records.
	 *
	 * <p>Used by the two describers whose text drives IMAGE prompts ({@link #describePhysical},
	 * {@link #getSDMinPrompt}), where "0 year old boy child" is not a harmless placeholder: it told
	 * the diffusion model to draw an adult as a child (IssueLog-2026-09-22, muhpnuzi ch1, "Simon").
	 * Deliberately NOT applied to {@link #getGenderLabel} or {@link #describe}: in the Olio
	 * simulation a 0-year-old is a real newborn (EvolutionUtil recomputes age from birthDate), and
	 * the sim's narrative sentence keeps saying so.
	 */
	public static boolean isAgeUnstated(int age) {
		return age <= 0;
	}

	/**
	 * Gender noun for a described character: {@link #getGenderLabel} when the age is known, the
	 * adult noun when it is unstated ({@link #isAgeUnstated}) - an unaged character is drawn as an
	 * adult rather than as a child.
	 */
	public static String getDescribedGenderLabel(String gender, int age) {
		if(isAgeUnstated(age)) {
			return getGenderLabel(gender, Rules.MINIMUM_ADULT_AGE + 1);
		}
		return getGenderLabel(gender, age);
	}
	
	public static String getSDNegativePrompt(BaseRecord person) {

		List<RaceEnumType> fraces = new ArrayList<>(Arrays.asList(new RaceEnumType[] {RaceEnumType.A, RaceEnumType.B, RaceEnumType.C, RaceEnumType.D, RaceEnumType.E}));
		List<String> rs = person.get(OlioFieldNames.FIELD_RACE);
		String gender = person.get(FieldNames.FIELD_GENDER);
		String mod = ("male".equals(gender) ? "feminine" : "masculine");
		for(String r : rs) {
			fraces.remove(RaceEnumType.valueOf(r));
		}
		//  + ",((" + mod + "))"
		String negRaces = fraces.stream().map(r -> (RaceEnumType.valueOf(r) + " people")).collect(Collectors.joining(", "));
		return "Washed out colors, illogical, disgusting, dumb, illogical, bad anatomy, errors, glitches, mistakes, horrid, low resolution, pixilated, blurry, out of focus, low res, mutated, distorted, melting, cropped, disproportionate, wonky, low quality, compressed, muddy colors, overexposed, mosaic, rotten, fake, low poly, lacking detail, watermark, malformed, failed, failure, extra fingers, cloned face, missing legs, extra arms, fused fingers, too many fingers, poorly drawn face, " + negRaces;

	}
	public static String getSDPrompt(OlioContext ctx, BaseRecord person, String setting) {
		return getSDPrompt(ctx, ProfileUtil.getProfile(ctx, person), person, setting);
	}
	public static String getSDPrompt(OlioContext ctx, PersonalityProfile pp, BaseRecord person, String setting) {
		return getSDPrompt(ctx, pp, person, setting, "full body");
	}

	/// The former `pictureType` ("professional photograph" / "((DEPRECATED))") parameter was removed
	/// 2026-10-07: the prompt builder below had not read it for a long time (only a stale comment
	/// remained), so every caller was threading a value that never reached the model. Picture style
	/// now comes solely from the SD config (SDUtil.getSDConfigPrompt).
	public static String getSDPrompt(OlioContext ctx, PersonalityProfile pp, BaseRecord person, String setting, String bodyType) {
		return getSDPrompt(ctx, pp, person, SDUtil.randomSDConfig(), setting, bodyType);
	}

	public static String getSDPrompt(OlioContext ctx, PersonalityProfile pp, BaseRecord person, BaseRecord sdConfig, String setting, String bodyType) {
		return getSDPrompt(ctx, pp, person, sdConfig, setting, bodyType, null);
	}
	
	private static String[] verbs = new String[] {"running in", "walking in", "sitting in", "talking in", "dancing in", "working in", "playing in", "sleeping in", "bathing in", "dressing in", "swimming in", "skiing in"};

	public static String randomVerb() {
		return verbs[rand.nextInt(verbs.length)];
	}
	public static String getSDPrompt(OlioContext ctx, PersonalityProfile pp, BaseRecord person, BaseRecord sdConfig, String setting, String bodyType, String verb) {
		StringBuilder buff = new StringBuilder();

		if(verb == null) {
			verb = verbs[rand.nextInt(verbs.length)];
			if(rand.nextDouble() >= 0.5) {
				verb = getInteractionGerund(OlioUtil.getRandomInteraction()) + " in";
			}
		}

		int age = pp.getAge();
		String gender = person.get(FieldNames.FIELD_GENDER);
		String pro = ("male".equals(gender) ? "he" : "she");
		String cpro = pro.substring(0,1).toUpperCase() + pro.substring(1);
		String mof = getGenderLabel(gender, age);

		int m = Rules.MINIMUM_ADULT_AGE;
		buff.append("8k highly detailed ((highest quality)) ((ultra realistic)) ((" + bodyType + "))");
		
		buff.append(" of " + getSDMinPrompt(pp));
		
		BaseRecord cell = person.get(OlioFieldNames.FIELD_STATE_CURRENT_LOCATION);
		
		String ujobDesc = "";
		List<String> utrades = person.get(OlioFieldNames.FIELD_TRADES);
		if(utrades.size() > 0) {
			ujobDesc =" " + utrades.get(0).toLowerCase();
		}


		if(setting != null && setting.length() > 0) {
			if(setting.equalsIgnoreCase("random")) {
				setting = NarrativeUtil.getRandomSetting();
			}
			buff.append(getSDActionSettingClause(cpro, ujobDesc, verb, setting));
		}
		else {
			if(cell != null) {
				List<BaseRecord> acells = GeoLocationUtil.getAdjacentCells(ctx, cell, Rules.MAXIMUM_OBSERVATION_DISTANCE);
				TerrainEnumType tet = TerrainEnumType.valueOf((String)cell.get(FieldNames.FIELD_TERRAIN_TYPE));
				Set<String> stets = acells.stream().filter(c -> TerrainEnumType.valueOf((String)c.get(FieldNames.FIELD_TERRAIN_TYPE)) != tet).map(c -> ((String)c.get(FieldNames.FIELD_TERRAIN_TYPE)).toLowerCase()).collect(Collectors.toSet());
				String tdesc = "an expanse of " + tet.toString().toLowerCase();
				if(stets.size() > 0) {
					tdesc = "a patch of " + tet.toString().toLowerCase() + " near " + stets.stream().collect(Collectors.joining(","));
				}
				buff.append(getSDActionSettingClause(cpro, ujobDesc, verb, tdesc) + ".");
			}
		}

		buff.append(" " + SDUtil.getSDConfigPrompt(sdConfig));
		// TODO - move these settings to the config model
		// buff.append(" <lora:add-detail-xl:.5> <lora:xl_more_art-full_v1:1.2>");
		return buff.toString();
	}
	
	/// The action + setting clause of the SD prompt: " He is ((sitting in) a spaceship bridge)", or with a trade
	/// " He is (a smith (sitting in) a spaceship bridge)". The setting sits INSIDE the outer emphasis group with the
	/// action, so the weighting covers "action in place" as one phrase (was "((sitting in))  a spaceship bridge",
	/// which left the setting unweighted outside the group). jobDesc may be "" or carry a leading space.
	public static String getSDActionSettingClause(String pronoun, String jobDesc, String verb, String place) {
		String job = (jobDesc == null ? "" : jobDesc.trim());
		String p = (place == null ? "" : place.trim());
		return " " + pronoun + " is (" + (job.length() > 0 ? "a " + job + " " : "") + "(" + verb + ")" + (p.length() > 0 ? " " + p : "") + ")";
	}

	public static String getSDFigurinePrompt(PersonalityProfile pp) {
		return 	"((isometric model)) ((isometric view)) of ((realistic)) painted game ((figurine on plastic stand) of " + getSDMinPrompt(pp) + " ((white (#FFFFFF) background)), isolated view, one character, <lora:add-detail-xl:.5>  <lora:xl_more_art-full_v1:1.2>";
	}
	
	public static String getSDMinPrompt(PersonalityProfile pp) {
		StringBuilder buff = new StringBuilder();
		
		int age = pp.getAge();
		
		String gender = pp.getGender();
		String pro = ("male".equals(gender) ? "he" : "she");
		String cpro = pro.substring(0,1).toUpperCase() + pro.substring(1);
		String mof = getDescribedGenderLabel(gender, age);

		String buildDesc = describeBuild(pp.getRecord());
		String shapeDesc = describeBodyShape(pp.getRecord());

		buff.append("a " + getLooksPrettyUgly(pp));
		if(buildDesc.length() > 0 || shapeDesc.length() > 0) {
			buff.append(" (");
			if(buildDesc.length() > 0) buff.append(buildDesc);
			if(buildDesc.length() > 0 && shapeDesc.length() > 0) buff.append(", ");
			if(shapeDesc.length() > 0) buff.append(shapeDesc);
			buff.append(")");
		}
		buff.append(" " + getIsPrettyAthletic(pp));

		/// One weighted group: "((<age words>:1.5) (<age>yo:1.5) (<race>) (<ethnicity>) (<gender>))".
		/// An unstated age (see isAgeUnstated) contributes NO age token - "((zero:1.5) (0yo:1.5))"
		/// told the diffusion model, at weight 1.5, to draw a newborn.
		List<String> group = new ArrayList<>();
		if(!isAgeUnstated(age)) {
			group.add("(" + getNumberName(age).toLowerCase() + ":1.5)");
			group.add("(" + age + "yo:1.5)");
		}
		String raceDesc = getRaceDescription(pp.getRace(), pp.getRaceLabel());
		if(raceDesc.length() > 0) group.add("(" + raceDesc.toLowerCase() + ")");

		String ethDesc = getEthnicityDescription(pp.getEthnicity(), pp.getOtherEthnicity());
		if(ethDesc.length() > 0) group.add("(" + ethDesc.toLowerCase() + ")");

		group.add("(" + mof.toLowerCase() + ")");
		buff.append(" (" + String.join(" ", group) + ")");

		String hairColor = getColor(pp.getRecord(), OlioFieldNames.FIELD_HAIR_COLOR);
		String hairStyle = pp.getRecord().get(OlioFieldNames.FIELD_HAIR_STYLE);
		String eyeColor =  getColor(pp.getRecord(), OlioFieldNames.FIELD_EYE_COLOR);

		/// "((bald))" alone did not read as hairless to the diffusion model; say it explicitly. A comma, not
		/// a nested "(no hair)", so the phrase keeps one emphasis level.
		if(isBald(hairStyle)) buff.append(" with ((bald, no hair)) and (" + eyeColor + " eyes).");
		else buff.append(" with ((" + hairStyle + ") (" + hairColor + " hair)) and (" + eyeColor + " eyes).");
		buff.append(" " + cpro + " is (((" + describeOutfit(pp, false) + "))).");

		return buff.toString();
	}
	
	/// ── Chat prompt defaults ─────────────────────────────────────────────────────────────────────
	/// A character used in a chat prompt may be only partly filled in (created by hand, never rolled), and
	/// the prompt tokens used to print "null eyes and null null hair" or "a 0 year old". In PROMPT text an
	/// unset value is replaced: age by DEFAULT_PROMPT_AGE, everything else by a generic value picked
	/// stably per character (the system prompt is rebuilt every turn, so a per-call random pick would
	/// change the character's eyes between turns). The Olio simulation keeps the raw values — there a
	/// 0-year-old is a real newborn (see isAgeUnstated) — so describe(...) itself is unchanged and the chat
	/// paths call describeForPrompt(...).
	public static final int DEFAULT_PROMPT_AGE = 25;
	private static final String[] DEFAULT_EYE_COLORS = {"brown", "hazel", "blue", "green", "gray"};
	private static final String[] DEFAULT_HAIR_COLORS = {"brown", "black", "auburn", "blond", "chestnut"};
	private static final String[] DEFAULT_HAIR_STYLES = {"shoulder-length", "short", "wavy", "straight", "long"};
	private static final String[] DEFAULT_GENDERS = {"female", "male"};

	public static int promptAge(int age) {
		return isAgeUnstated(age) ? DEFAULT_PROMPT_AGE : age;
	}

	/// Deterministic per character and per field: the same character always gets the same default.
	static String stablePick(BaseRecord person, String salt, String[] options) {
		Object key = null;
		if(person != null) {
			key = person.hasField(FieldNames.FIELD_OBJECT_ID) ? person.get(FieldNames.FIELD_OBJECT_ID) : null;
			if(key == null && person.hasField(FieldNames.FIELD_NAME)) key = person.get(FieldNames.FIELD_NAME);
		}
		String k = (key != null ? key.toString() : "") + "/" + salt;
		return options[Math.floorMod(k.hashCode(), options.length)];
	}

	static String promptValue(String value, BaseRecord person, String salt, String[] options) {
		return isMeaningful(value) ? value.trim() : stablePick(person, salt, options);
	}

	public static String promptGender(BaseRecord person) {
		String g = (person != null && person.hasField(FieldNames.FIELD_GENDER)) ? person.get(FieldNames.FIELD_GENDER) : null;
		if(g != null && (g.equalsIgnoreCase("male") || g.equalsIgnoreCase("female"))) return g.toLowerCase();
		return stablePick(person, FieldNames.FIELD_GENDER, DEFAULT_GENDERS);
	}

	/// First name for prompt text: the first name, else the full name, else a generic label.
	public static String promptFirstName(BaseRecord person) {
		if(person == null) return "Someone";
		String f = person.hasField(FieldNames.FIELD_FIRST_NAME) ? person.get(FieldNames.FIELD_FIRST_NAME) : null;
		if(isMeaningful(f)) return f.trim();
		String n = person.hasField(FieldNames.FIELD_NAME) ? person.get(FieldNames.FIELD_NAME) : null;
		return isMeaningful(n) ? n.trim() : "Someone";
	}

	public static String promptFullName(BaseRecord person) {
		String n = (person != null && person.hasField(FieldNames.FIELD_NAME)) ? person.get(FieldNames.FIELD_NAME) : null;
		return isMeaningful(n) ? n.trim() : promptFirstName(person);
	}

	public static String describeForPrompt(BaseRecord person) {
		return describe(null, person, true, true, false, true);
	}
	public static String describeForPrompt(OlioContext ctx, BaseRecord person, boolean includeApparel, boolean includePersonality, boolean includeOuterArms) {
		return describe(ctx, person, includeApparel, includePersonality, includeOuterArms, true);
	}

	public static String describe(OlioContext ctx, BaseRecord person) {
		return describe(ctx, person, true, true, false);
	}
	public static String describe(OlioContext ctx, BaseRecord person, boolean includeApparel, boolean includePersonality, boolean includeOuterArms) {
		return describe(ctx, person, includeApparel, includePersonality, includeOuterArms, false);
	}
	private static String describe(OlioContext ctx, BaseRecord person, boolean includeApparel, boolean includePersonality, boolean includeOuterArms, boolean promptDefaults) {
		StringBuilder buff = new StringBuilder();
		PersonalityProfile pp = ProfileUtil.getProfile(ctx, person);

		String name = person.get(FieldNames.FIELD_NAME);
		String fname = person.get(FieldNames.FIELD_FIRST_NAME);
		int age = person.get(FieldNames.FIELD_AGE);

		String hairColor = getColor(person, OlioFieldNames.FIELD_HAIR_COLOR);
		String hairStyle = person.get(OlioFieldNames.FIELD_HAIR_STYLE);
		String eyeColor =  getColor(person, OlioFieldNames.FIELD_EYE_COLOR);

		String gender = person.get(FieldNames.FIELD_GENDER);
		if(promptDefaults) {
			fname = promptFirstName(person);
			age = promptAge(age);
			hairColor = promptValue(hairColor, person, OlioFieldNames.FIELD_HAIR_COLOR, DEFAULT_HAIR_COLORS);
			hairStyle = promptValue(hairStyle, person, OlioFieldNames.FIELD_HAIR_STYLE, DEFAULT_HAIR_STYLES);
			eyeColor = promptValue(eyeColor, person, OlioFieldNames.FIELD_EYE_COLOR, DEFAULT_EYE_COLORS);
			gender = promptGender(person);
		}
		String pro = ("male".equals(gender) ? "he" : "she");
		String cpro = pro.substring(0,1).toUpperCase() + pro.substring(1);
		String pos = ("male".equals(gender) ? "his" : "her");
		
		boolean uarm = NeedsUtil.isUnarmed(person);
		
		String raceDesc = getRaceDescription(person.get(OlioFieldNames.FIELD_RACE), getRaceLabel(person));
		String magicStr = (describeMagic ? ", has " + pp.getWisdom().toString().toLowerCase() + " wisdom, magic-wise " + getIsPrettyMagic(pp) : "");
		String bodyDesc = describeBodyShape(pp.getRecord());
		String buildDesc = describeBuild(pp.getRecord());
		String bodyInfo = (buildDesc.length() > 0 ? ", " + buildDesc : "") + (bodyDesc.length() > 0 ? " and " + bodyDesc : "");
		buff.append(fname + " is " + getIsPrettySmart(pp) + ", physically is " + getIsPrettyAthletic(pp) + bodyInfo + magicStr + ", and is a " + getLooksPrettyUgly(pp) + " looking " + age + " year old " + raceDesc + " " + getGenderLabel(gender, age) + ".");
		if(includePersonality) {
			buff.append(" " + cpro + " is " + pp.getMbti().getDescription() + ".");
			String morals = getActsLikeSatan(pp);
			/// "indescribable" is the unset-alignment fallback and has no verb ("Morally, she indescribable.")
			if(promptDefaults && "indescribable".equals(morals)) morals = "keeps " + pos + " moral compass to " + ("male".equals(gender) ? "himself" : "herself");
			buff.append(" Morally, " + pro + " " + morals + ".");
			buff.append(" " + getDarkTetradDescription(pp));
		}
		
		buff.append(" " + cpro + " has " + eyeColor + " eyes and " + (isBald(hairStyle) ? "" : hairColor + " ") + hairStyle + " hair.");
		// buff.append(" " + cpro + " is a '" + pp.getMbti().getName() + "' and is " + pp.getMbti().getDescription() + ".");
		if(includeApparel) {
			buff.append(" " + cpro + " is " + describeOutfit(pp, includeOuterArms) + ".");
			if(includeOuterArms) {
				buff.append(" " + cpro + " is " + describeArmament(pp) + ".");
			}
		}
		
		return buff.toString();
	}
	
	public static String describeStatistics(PersonalityProfile pp) {
		StringBuilder buff = new StringBuilder();
		String magicStr = (describeMagic ? "magic-wise " + getIsPrettyMagic(pp) + ", " : "");
		String bodyDesc = describeBodyShape(pp.getRecord());
		String buildDesc = describeBuild(pp.getRecord());
		String bodyInfo = (buildDesc.length() > 0 ? ", " + buildDesc : "") + (bodyDesc.length() > 0 ? " and " + bodyDesc : "");
		buff.append(getIsPrettySmart(pp) + ", physically is " + getIsPrettyRipped(pp) + " and " + getIsPrettyEndurable(pp) + bodyInfo + ", has " + pp.getWisdom().toString().toLowerCase() + " wisdom, " + magicStr + getIsPrettyLucky(pp) + ", and is " + getLooksPrettyUgly(pp) + " looking.");
		return buff.toString();
	}
	
	public static List<BaseRecord> getCreateNarrative(OlioContext ctx, List<BaseRecord> population, String setting) {

		List<BaseRecord> nar = new ArrayList<>();
		for(BaseRecord p: population) {
			IOSystem.getActiveContext().getReader().populate(p, new String[] {"narrative"});
			BaseRecord onarrative = p.get("narrative");
			BaseRecord narrative = getNarrative(ctx, p, setting);
		
			//	
			if(onarrative == null) {
				IOSystem.getActiveContext().getRecordUtil().createRecord(narrative);
				p.setValue("narrative", narrative);
				Queue.queueUpdate(p, new String[] {FieldNames.FIELD_ID, "narrative"});
			}
			else {
				IOSystem.getActiveContext().getRecordUtil().patch(narrative.copyDeidentifiedRecord(), onarrative);
				narrative = onarrative;
			}
			nar.add(narrative);
		}
		Queue.processQueue();
		return nar;
		
	}
	
	public static BaseRecord getNarrative(PersonalityProfile pp) {
		return getNarrative(null, pp, null);
	}
	public static BaseRecord getNarrative(OlioContext ctx, BaseRecord person, String setting) {
		return getNarrative(ctx, ProfileUtil.getProfile(ctx, person), setting);
	}
	public static BaseRecord getNarrative(OlioContext ctx, PersonalityProfile pp, String setting) {
			
		BaseRecord nar = null;
		try {
			if(ctx == null) {
				nar = RecordFactory.newInstance(OlioModelNames.MODEL_NARRATIVE);
			}
			else {
				try {
					nar = IOSystem.getActiveContext().getFactory().newInstance(OlioModelNames.MODEL_NARRATIVE, ctx.getOlioUser(), null, ParameterList.newParameterList(FieldNames.FIELD_PATH, ctx.getWorld().get("narratives.path")));
				} catch (FactoryException e) {
					logger.error(e);
					return null;
				}
			}
			nar.set(FieldNames.FIELD_NAME, pp.getRecord().get(FieldNames.FIELD_FIRST_NAME));
			nar.set("fullName", pp.getRecord().get(FieldNames.FIELD_NAME));
			nar.set("physicalDescription", describePhysical(pp));
			nar.set("outfitDescription", describeOutfit(pp));
			nar.set("armamentDescription", describeArmament(pp));
			nar.set("statisticsDescription", describeStatistics(pp));
			nar.set("beautyDescription", getLooksPrettyUgly(pp));
			nar.set("alignmentDescription", getActsLikeSatan(pp));
			nar.set("darkTetradDescription", getDarkTetradDescription(pp));
			nar.set("mbtiDescription", pp.getMbti().getDescription());
			nar.set("sloanDescription", pp.getSloanDescription());
			nar.set("sdPrompt", getSDPrompt(null, pp, pp.getRecord(), (setting != null && !setting.equals("random") ? setting : getRandomSetting())));;
			nar.set("sdNegativePrompt", getSDNegativePrompt(pp.getRecord()));
		} catch (FieldException | ModelNotFoundException | ValueException e) {
			logger.error(e);
		}
		return nar;
		
	}
	/**
	 * Appearance sentence for a character, built from the RECORD.
	 *
	 * <p>Every optional part is omitted when absent rather than interpolated.
	 * {@code hairStyle} is a nullable column and {@link #getColor} returns null for an unset colour
	 * reference, so the old unguarded concatenation emitted the LITERAL STRING "null" into the
	 * sentence — and since this text now drives picture-book image prompts, straight into the
	 * diffusion model. MEASURED on am72db 2026-09-18: the character "Veronique" (no hairStyle) was
	 * described as "dark brown eyes and dark brown <b>null</b> hair", and that reached the SD prompt.
	 * This is the same literal-"null" trap {@link #isMeaningful} exists for, on the record side of
	 * the fence rather than the LLM side.
	 *
	 * <p>Colours are also trimmed. {@link #getColor} strips a parenthesised qualifier
	 * ("Brown (Traditional)" &rarr; "brown ") and left the trailing space in, which is where the
	 * doubled space in "with brown&nbsp;&nbsp;eyes" came from.
	 *
	 * <p>Output for a fully-populated character is unchanged apart from that whitespace.
	 */
	public static String describePhysical(PersonalityProfile pp) {
		StringBuilder buff = new StringBuilder();

		int age = pp.getAge();

		String hairStyle = trimToNull(pp.getRecord().get(OlioFieldNames.FIELD_HAIR_STYLE));
		String hairColor = hairColorFor(pp.getRecord(), hairStyle);
		String eyeColor =  trimToNull(getColor(pp.getRecord(), OlioFieldNames.FIELD_EYE_COLOR));

		String gender = pp.getGender();

		String raceDesc = getRaceDescription(pp.getRace(), pp.getRaceLabel());
		String bodyDesc = describeBodyShape(pp.getRecord());
		String buildDesc = describeBuild(pp.getRecord());
		buff.append(buildDesc.length() > 0 ? buildDesc + ", " : "");
		buff.append(bodyDesc.length() > 0 ? bodyDesc + " " : "");
		/// An unstated age is omitted and the character is described as an adult - see
		/// isAgeUnstated. "0 year old boy child" reached the image prompts.
		if(!isAgeUnstated(age)) buff.append(age + " year old ");
		if(raceDesc != null && raceDesc.length() > 0) buff.append(raceDesc + " ");
		buff.append(getDescribedGenderLabel(gender, age));

		/// "with X eyes and Y Z hair" - assembled from whichever parts exist, so a missing hairStyle
		/// drops one word instead of inserting "null", and a character with no colours at all simply
		/// ends the sentence after the gender label.
		String eyePart = (eyeColor != null) ? eyeColor + " eyes" : null;
		StringBuilder hair = new StringBuilder();
		if(hairColor != null) hair.append(hairColor);
		if(hairStyle != null) {
			if(hair.length() > 0) hair.append(' ');
			hair.append(hairStyle);
		}
		String hairPart = (hair.length() > 0) ? hair + " hair" : null;
		if(eyePart != null && hairPart != null) buff.append(" with " + eyePart + " and " + hairPart);
		else if(eyePart != null) buff.append(" with " + eyePart);
		else if(hairPart != null) buff.append(" with " + hairPart);
		buff.append(".");
		return buff.toString();
	}

	/// True when the hairstyle is exactly "bald" (case-insensitive, trimmed). A bald character has no hair
	/// to colour, so every description omits the hair colour for it. "shaved" / "balding" are left alone.
	public static boolean isBald(String hairStyle) {
		return hairStyle != null && hairStyle.trim().equalsIgnoreCase("bald");
	}

	/// The trimmed hair colour, or null when it is unset or the character is bald (see isBald).
	static String hairColorFor(BaseRecord person, String hairStyle) {
		return isBald(hairStyle) ? null : trimToNull(getColor(person, OlioFieldNames.FIELD_HAIR_COLOR));
	}

	/// Trimmed, or null when there is nothing left - so a blank column reads as ABSENT rather than
	/// being interpolated as an empty or "null" token.
	private static String trimToNull(String s) {
		if(s == null) return null;
		String t = s.trim();
		return t.isEmpty() ? null : t;
	}
	
	public static String getIsPrettyMagic(PersonalityProfile prof) {
		
		String desc = "indescribable";
		HighEnumType charm = prof.getMagic();
		if(HighEnumType.compare(charm, HighEnumType.DIMINISHED, ComparatorEnumType.LESS_THAN_OR_EQUALS)) {
			desc = "has none";
		}
		else if(HighEnumType.compare(charm, HighEnumType.MODEST, ComparatorEnumType.LESS_THAN_OR_EQUALS)) {
			desc = "has fleeting sensations of something beyond";
		}
		else if(HighEnumType.compare(charm, HighEnumType.FAIR, ComparatorEnumType.LESS_THAN_OR_EQUALS)) {
			desc = "has innate perception and ability";
		}
		else if(HighEnumType.compare(charm, HighEnumType.ELEVATED, ComparatorEnumType.LESS_THAN_OR_EQUALS)) {
			desc = "is very capable and knows how to use it";
		}
		else if(HighEnumType.compare(charm, HighEnumType.STRONG, ComparatorEnumType.LESS_THAN_OR_EQUALS)) {
			desc = "is a legitimate wizard";
		}
		else if(HighEnumType.compare(charm, HighEnumType.EXTENSIVE, ComparatorEnumType.LESS_THAN_OR_EQUALS)) {
			desc = "is an extremely gifted wizard";
		}
		else {
			desc = "is a sorceror supreme";
		}
		return desc;
	}

	public static String getIsPrettySmart(PersonalityProfile prof) {
	
		String desc = "indescribable";
		HighEnumType charm = prof.getIntelligence();
		if(HighEnumType.compare(charm, HighEnumType.DIMINISHED, ComparatorEnumType.LESS_THAN_OR_EQUALS)) {
			desc = "retarded";
		}
		else if(HighEnumType.compare(charm, HighEnumType.MODEST, ComparatorEnumType.LESS_THAN_OR_EQUALS)) {
			desc = "dumb as a box of rocks";
		}
		else if(HighEnumType.compare(charm, HighEnumType.FAIR, ComparatorEnumType.LESS_THAN_OR_EQUALS)) {
			desc = "schooled in the essentials";
		}
		else if(HighEnumType.compare(charm, HighEnumType.ELEVATED, ComparatorEnumType.LESS_THAN_OR_EQUALS)) {
			desc = "fairly smart";
		}
		else if(HighEnumType.compare(charm, HighEnumType.STRONG, ComparatorEnumType.LESS_THAN_OR_EQUALS)) {
			desc = "really smart";
		}
		else if(HighEnumType.compare(charm, HighEnumType.EXTENSIVE, ComparatorEnumType.LESS_THAN_OR_EQUALS)) {
			desc = "extremely smart";
		}
		else {
			// desc = "pulchritudinous"
			desc = "a real genius";
		}
		return desc;
	}
	
	public static String getIsPrettyAthletic(PersonalityProfile prof) {
		String desc = "indescribable";
		HighEnumType charm = prof.getAthleticism();
		if(HighEnumType.compare(charm, HighEnumType.DIMINISHED, ComparatorEnumType.LESS_THAN_OR_EQUALS)) {
			desc = "frail";
		}
		else if(HighEnumType.compare(charm, HighEnumType.MODEST, ComparatorEnumType.LESS_THAN_OR_EQUALS)) {
			desc = "weak";
		}
		else if(HighEnumType.compare(charm, HighEnumType.FAIR, ComparatorEnumType.LESS_THAN_OR_EQUALS)) {
			desc = "in-shape";
		}
		else if(HighEnumType.compare(charm, HighEnumType.ELEVATED, ComparatorEnumType.LESS_THAN_OR_EQUALS)) {
			desc = "athletic";
		}
		else if(HighEnumType.compare(charm, HighEnumType.STRONG, ComparatorEnumType.LESS_THAN_OR_EQUALS)) {
			desc = "marathoner";
		}
		else if(HighEnumType.compare(charm, HighEnumType.EXTENSIVE, ComparatorEnumType.LESS_THAN_OR_EQUALS)) {
			desc = "trimarathoner";
		}
		else {
			desc = "olympian";
		}
		return desc;
	}
	
	public static String getIsPrettyRipped(PersonalityProfile prof) {
		String desc = "indescribable";
		HighEnumType charm = prof.getPhysicalStrength();
		if(HighEnumType.compare(charm, HighEnumType.DIMINISHED, ComparatorEnumType.LESS_THAN_OR_EQUALS)) {
			desc = "extremely weak";
		}
		else if(HighEnumType.compare(charm, HighEnumType.MODEST, ComparatorEnumType.LESS_THAN_OR_EQUALS)) {
			desc = "weak";
		}
		else if(HighEnumType.compare(charm, HighEnumType.FAIR, ComparatorEnumType.LESS_THAN_OR_EQUALS)) {
			desc = "able";
		}
		else if(HighEnumType.compare(charm, HighEnumType.ELEVATED, ComparatorEnumType.LESS_THAN_OR_EQUALS)) {
			desc = "athletic";
		}
		else if(HighEnumType.compare(charm, HighEnumType.STRONG, ComparatorEnumType.LESS_THAN_OR_EQUALS)) {
			desc = "carved in stone";
		}
		else if(HighEnumType.compare(charm, HighEnumType.EXTENSIVE, ComparatorEnumType.LESS_THAN_OR_EQUALS)) {
			desc = "olympian";
		}
		else {
			desc = "an Adonis";
		}
		return desc;
	}

	public static String getHighScale7(HighEnumType lvl, List<String> scale) {
		String desc = "indescribable";
		int score = -1;
		if(scale.size() != 7) {
			logger.error("Expected a seven point scale");
			return desc;
		}
		if(HighEnumType.compare(lvl, HighEnumType.DIMINISHED, ComparatorEnumType.LESS_THAN_OR_EQUALS)) {
			score = 0;
		}
		else if(HighEnumType.compare(lvl, HighEnumType.MODEST, ComparatorEnumType.LESS_THAN_OR_EQUALS)) {
			score = 1;
		}
		else if(HighEnumType.compare(lvl, HighEnumType.FAIR, ComparatorEnumType.LESS_THAN_OR_EQUALS)) {
			score = 2;
		}
		else if(HighEnumType.compare(lvl, HighEnumType.ELEVATED, ComparatorEnumType.LESS_THAN_OR_EQUALS)) {
			score = 3;
		}
		else if(HighEnumType.compare(lvl, HighEnumType.STRONG, ComparatorEnumType.LESS_THAN_OR_EQUALS)) {
			score = 4;
		}
		else if(HighEnumType.compare(lvl, HighEnumType.EXTENSIVE, ComparatorEnumType.LESS_THAN_OR_EQUALS)) {
			score = 5;
		}
		else {
			score = 6;
		}
		if(score >= 0 && score < scale.size()) {
			return scale.get(score);
		}
		return desc;
	}
	private static List<String> lucky7 = Arrays.asList(new String[] {
		"is catastrophically unlucky",
		"is severely unlucky",
		"is moderately unlucky",
		"is mildly unlucky",
		"is a little bit lucky",
		"is very lucky",
		"is extraordinarily lucky"
	});

	public static String getIsPrettyLucky(PersonalityProfile prof) {
		return getHighScale7(prof.getLuck(), lucky7);
	}
	
	private static List<String> physEd7 = Arrays.asList(new String[] {
		"is a couch potato",
		"can walk without getting winded",
		"could run a 5K race",
		"is a half-marathoner",
		"is an marathoner",
		"is a triathelete",
		"is an ultra-marathoner"
	});	
	public static String getIsPrettyEndurable(PersonalityProfile prof) {
		return getHighScale7(prof.getPhysicalEndurance(), physEd7);
	}
	
	
	
	public static String getOthersActLikeSatan(AlignmentEnumType align) {
		String desc = "indescribable";
		switch(align) {
			case CHAOTICEVIL:
				desc = "have no respect for rules, people's lives, or anything except their own selfish and cruel desire";
				break;
			case NEUTRALEVIL:
				desc = "are selfish, will turn on their own allies, and will harm others if it's a benefit";
				break;
			case LAWFULEVIL:
				desc = "see well-ordered systems as necessary to fulfill their personal needs and desires";
				break;
			case CHAOTICNEUTRAL:
				desc = "follow their own heart, shirk rules and traditions, and their freedoms come before good or evil";
				break;
			case NEUTRAL:
				desc = "do not identify as being good or evil";
				break;
			case LAWFULNEUTRAL:
				desc = "strongly believe in lawful concepts such as honor, in addition to personal codes";
				break;
			case CHAOTICGOOD:
				desc = "do what is needed to bring about change for the good, and dislike bureaucracy";
				break;
			case NEUTRALGOOD:
				desc = "act altruistically with regard for law, rules, and traditions";
				break;
			case LAWFULGOOD:
				desc = "always act with honor and a sense of duty";
				break;
			default:
				break;
		}
		return desc;
	}
	public static String getActsLikeSatan(PersonalityProfile prof) {
		String desc = "indescribable";
		String gender = prof.getGender();
		String pos = ("male".equals(gender) ? "his" : "her");
		
		switch(prof.getAlignment()) {
			case CHAOTICEVIL:
				desc = "has no respect for rules, people's lives, or anything except " + pos + " own selfish and cruel desire";
				break;
			case NEUTRALEVIL:
				desc = "is selfish, will turn on " + pos + " own allies, and will harm others if it's a benefit";
				break;
			case LAWFULEVIL:
				desc = "sees well-ordered systems as necessary to fulfill " + pos + " personal needs and desires";
				break;
			case CHAOTICNEUTRAL:
				desc = "follows " + pos + " own heart, shirks rules and traditions, and " + pos + " freedom comes before good or evil";
				break;
			case NEUTRAL:
				desc = "does not identify as being good or evil";
				break;
			case LAWFULNEUTRAL:
				desc = "strongly believes in lawful concepts such as honor, in addition to " + pos + " own personal code";
				break;
			case CHAOTICGOOD:
				desc = "does what is needed to bring about change for the good, and dislikes bureaucracy";
				break;
			case NEUTRALGOOD:
				desc = "acts altruistically with regard for law, rules, and traditions";
				break;
			case LAWFULGOOD:
				desc = "always acts with honor and a sense of duty";
				break;
			default:
				break;
		}
		return desc;
	}
	/// Beauty bands, keyed to the composite 'beauty' statistic
	/// (SAVG(physicalAppearance, charm, manualDexterity, mentalHealth, perception), 0-20).
	///
	/// Each boundary MUST be a HighEnumType that HighEnumType.valueOf(double) can actually return.
	/// valueOf formats through DecimalFormat("#.#"), so every .x5 constant - DIMINISHED, WEAK,
	/// MARGINAL, MODERATE, FAIR, BALANCED, SUBSTANTIAL, PROFOUND, PEAK - collapses onto a neighbour
	/// and can never be produced from a stat. The previous version used DIMINISHED and FAIR as two
	/// of its seven boundaries, so those two bands did not land where they read: FAIR (0.55) rounds
	/// up to ADEQUATE, which pushed 'bland' one bucket short and sent a beauty of 11 straight to
	/// 'comely'. Bands below are stated in reachable constants, with the neutral label centred on
	/// the middle of the scale.
	///
	/// Bands are placed so that no single label swallows the population: measured over 3000 rolled
	/// adults through the real provider chain, banding 'bland' all the way to INTERMEDIATE left it at
	/// 49% while 'gorgeous' sat at 0.7%. Splitting the middle puts the two mid labels either side of
	/// the population centre, which is where the resolution is actually needed.
	///
	/// beauty  0- 3  MINIMAL        hideous
	/// beauty  4- 5  INSIGNIFICANT  homely
	/// beauty  6- 7  MODEST         bland
	/// beauty  8-10  INTERMEDIATE   comely     (covers AVERAGE, INTERMEDIATE)
	/// beauty 11-12  ADEQUATE       pretty
	/// beauty 13-14  ELEVATED       beautiful
	/// beauty 15-20  above ELEVATED gorgeous   (covers STRONG, EXTENSIVE, MAXIMUM)
	public static String getLooksPrettyUgly(PersonalityProfile prof) {
		return getLooksPrettyUgly(prof.getBeauty());
	}

	/// Label a raw 0-20 beauty statistic, through the same conversion ProfileUtil uses when it builds
	/// a PersonalityProfile. Used by BodyStatsProvider to surface the band on olio.charPerson.
	public static String getBeautyLabel(int beautyStat) {
		return getLooksPrettyUgly(HighEnumType.valueOf((beautyStat * 5) / 100.0));
	}

	public static String getLooksPrettyUgly(HighEnumType beautyLevel) {
		String desc = "indescribable";
		if(beautyLevel == null) {
			return desc;
		}
		if(HighEnumType.compare(beautyLevel, HighEnumType.MINIMAL, ComparatorEnumType.LESS_THAN_OR_EQUALS)) {
			desc = "hideous";
		}
		else if(HighEnumType.compare(beautyLevel, HighEnumType.INSIGNIFICANT, ComparatorEnumType.LESS_THAN_OR_EQUALS)) {
			desc = "homely";
		}
		else if(HighEnumType.compare(beautyLevel, HighEnumType.MODEST, ComparatorEnumType.LESS_THAN_OR_EQUALS)) {
			desc = "bland";
		}
		else if(HighEnumType.compare(beautyLevel, HighEnumType.INTERMEDIATE, ComparatorEnumType.LESS_THAN_OR_EQUALS)) {
			desc = "comely";
		}
		else if(HighEnumType.compare(beautyLevel, HighEnumType.ADEQUATE, ComparatorEnumType.LESS_THAN_OR_EQUALS)) {
			desc = "pretty";
		}
		else if(HighEnumType.compare(beautyLevel, HighEnumType.ELEVATED, ComparatorEnumType.LESS_THAN_OR_EQUALS)) {
			desc = "beautiful";
		}
		else {
			desc = "gorgeous";
		}
		return desc;
	}

	/// Describe a character's body shape for narrative purposes.
	///
	public static String describeBodyShape(BaseRecord person) {
		if(person == null) return "";
		String bodyShape = null;
		String gender = person.get(FieldNames.FIELD_GENDER);
		if(person.hasField("bodyShape")) {
			bodyShape = person.get("bodyShape");
		}
		if(bodyShape == null || bodyShape.isEmpty()) return "";
		return BodyStatsProvider.getBodyShapeDescriptor(bodyShape, gender);
	}

	/// Describe a character's build using BMI-derived descriptors.
	///
	public static String describeBuild(BaseRecord person) {
		if(person == null) return "";
		double bmi = 22.0;
		if(person.hasField("bmi")) {
			bmi = person.get("bmi");
		}
		return BodyStatsProvider.getBmiDescriptor(bmi);
	}
	public static String describeAsthetics(PersonalityProfile prof) {
		StringBuilder buff = new StringBuilder();
		
		return buff.toString();
	}

	public static String lookaround(OlioContext ctx, BaseRecord realm, BaseRecord event, BaseRecord increment, List<BaseRecord> group, BaseRecord pov, Map<PersonalityProfile, Map<ThreatEnumType, List<BaseRecord>>> threatMap) {
		StringBuilder buff = new StringBuilder();
		PersonalityProfile pp = ProfileUtil.getProfile(ctx, pov);

		BaseRecord state = pov.get(FieldNames.FIELD_STATE);
		BaseRecord store = pov.get(FieldNames.FIELD_STORE);
		BaseRecord cell = state.get(OlioFieldNames.FIELD_CURRENT_LOCATION);
		List<Long> gids = group.stream().map(r -> ((long)r.get(FieldNames.FIELD_ID))).collect(Collectors.toList());

		String name = pov.get(FieldNames.FIELD_NAME);
		String fname = pov.get(FieldNames.FIELD_FIRST_NAME);
		int age = pov.get(FieldNames.FIELD_AGE);
		
		
		String hairColor =  getColor(pov, OlioFieldNames.FIELD_HAIR_COLOR);
		String hairStyle = pov.get(OlioFieldNames.FIELD_HAIR_STYLE);
		String eyeColor =  getColor(pov, OlioFieldNames.FIELD_EYE_COLOR);
		
		String gender = pov.get(FieldNames.FIELD_GENDER);
		String pro = ("male".equals(gender) ? "he" : "she");
		String pos = ("male".equals(gender) ? "him" : "her");
		boolean nak = NeedsUtil.isNaked(pov);
		boolean fod = NeedsUtil.needsFood(pov);
		boolean dri = NeedsUtil.needsWater(pov);
		
		List<BaseRecord> acells = GeoLocationUtil.getAdjacentCells(ctx, cell, Rules.MAXIMUM_OBSERVATION_DISTANCE);
		//Set<TerrainEnumType> stets = acells.stream().map(c -> TerrainEnumType.valueOf((String)c.get(FieldNames.FIELD_TERRAIN_TYPE))).collect(Collectors.toSet());
		TerrainEnumType tet = TerrainEnumType.valueOf((String)cell.get(FieldNames.FIELD_TERRAIN_TYPE));
		Set<String> stets = acells.stream().filter(c -> TerrainEnumType.valueOf((String)c.get(FieldNames.FIELD_TERRAIN_TYPE)) != tet).map(c -> ((String)c.get(FieldNames.FIELD_TERRAIN_TYPE)).toLowerCase()).collect(Collectors.toSet());
		
		String raceDesc = getRaceDescription(pov.get(OlioFieldNames.FIELD_RACE), getRaceLabel(pov));
		buff.append(fname + " is a " + age + " year old " + raceDesc + " " + getGenderLabel(gender, age) + ".");
		buff.append(" " + pro + " is a '" + pp.getMbti().getName() + "' and is " + pp.getMbti().getDescription() + ".");
		buff.append(" " + getDarkTetradDescription(pp));
		buff.append(" " + pro + " has " + eyeColor + " eyes and " + (isBald(hairStyle) ? "" : hairColor + " ") + hairStyle + " hair.");
		buff.append(" " + pro + " is");
		if(stets.size() > 0) {
			buff.append(" standing on a patch of " + tet.toString().toLowerCase() + " near " + stets.stream().collect(Collectors.joining(",")) + ".");
		}
		else {
			buff.append(" standing in an expanse of " + tet.toString().toLowerCase() + ".");
		}
		
		if(threatMap.keySet().size() > 0) {
			buff.append(" " + pro + " is threatened by some people or animals.");
		}
		
		List<String> needs = new ArrayList<>();
		if(nak) needs.add("clothing");
		if(fod) needs.add("food");
		if(dri) needs.add("water");
		if(needs.size() > 0) {
			buff.append(" " + pro + " needs " + needs.stream().collect(Collectors.joining(", ")));
			if(needs.size() >= 3) {
				buff.append(" (" + pro + " is naked and afraid)");
			}
			buff.append(".");
		}
		else {
			buff.append(" " + pro + " seems to be managing.");
		}


		String names = group.stream().filter(p -> !fname.equals(p.get(FieldNames.FIELD_FIRST_NAME))).map(p -> ((String)p.get(FieldNames.FIELD_FIRST_NAME) + " (" + p.get(FieldNames.FIELD_AGE) + " year old " + p.get(FieldNames.FIELD_GENDER) + ")")).collect(Collectors.joining(", "));
		buff.append(" " + pro + " is accompanied by " + names + ".");
		
		BaseRecord eloc = event.get(FieldNames.FIELD_LOCATION);
		//IOSystem.getActiveContext().getReader().populate(eloc);
		//logger.info(eloc.toFullString());
		List<BaseRecord> fpop = GeoLocationUtil.limitToAdjacent(ctx, ctx.getRealmPopulation(realm).stream().filter(r -> !gids.contains(r.get(FieldNames.FIELD_ID))).toList(), cell);
		List<BaseRecord> apop = GeoLocationUtil.limitToAdjacent(ctx, realm.get(OlioFieldNames.FIELD_ZOO), cell);
		String anames = apop.stream().map(a -> (String)a.get(FieldNames.FIELD_NAME)).collect(Collectors.toSet()).stream().collect(Collectors.joining(", "));
		if(fpop.size() > 0) {
			buff.append(" There are " + fpop.size() +" strangers nearby.");
		}
		else {
			buff.append(" No one else seems to be around.");
		}
		if(anames.length() > 0) {
			buff.append(" Some animals are close, including " + anames + ".");
		}
		else {
			buff.append(" There don't seem to be any animals.");
		}
		
		buff.append("\n" + fname + " (" + gender + ") compatibility with group:");
		long id = pov.get(FieldNames.FIELD_ID);
		for(BaseRecord p : group) {
			if(id == (long)p.get(FieldNames.FIELD_ID)) {
				continue;
			}
			PersonalityProfile pp2 = ProfileUtil.analyzePersonality(ctx, p);
			String compatKey = OCEANUtil.getCompatibilityKey(pov.get(FieldNames.FIELD_PERSONALITY), p.get(FieldNames.FIELD_PERSONALITY));
			CompatibilityEnumType mbtiCompat = MBTIUtil.getCompatibility(pov.get("personality.mbtiKey"), p.get("personality.mbtiKey"));
			buff.append("\n" + p.get(FieldNames.FIELD_FIRST_NAME) + " " + getRaceDescription(p.get(OlioFieldNames.FIELD_RACE), getRaceLabel(p)) + " (" + p.get(FieldNames.FIELD_AGE) + " year old " + p.get(FieldNames.FIELD_GENDER) + "): " + compatKey + " / " + mbtiCompat.toString() + " / " + getDarkTetradDescription(pp2));
		}
		
		return buff.toString();
	}
	
	public static String getTerrain(OlioContext ctx, BaseRecord person) {
		String tdesc = null;
		BaseRecord cell = person.get(OlioFieldNames.FIELD_STATE_CURRENT_LOCATION);
		if(cell != null) {
			List<BaseRecord> acells = GeoLocationUtil.getAdjacentCells(ctx, cell, Rules.MAXIMUM_OBSERVATION_DISTANCE);
			TerrainEnumType tet = TerrainEnumType.valueOf((String)cell.get(FieldNames.FIELD_TERRAIN_TYPE));
			Set<String> stets = acells.stream().filter(c -> TerrainEnumType.valueOf((String)c.get(FieldNames.FIELD_TERRAIN_TYPE)) != tet).map(c -> ((String)c.get(FieldNames.FIELD_TERRAIN_TYPE)).toLowerCase()).collect(Collectors.toSet());
			tdesc = "an expanse of " + tet.toString().toLowerCase();
			if(stets.size() > 0) {
				tdesc = "a patch of " + tet.toString().toLowerCase() + " near " + stets.stream().collect(Collectors.joining(","));
			}
		}
		return tdesc;
	}
	public static void describePopulation(OlioContext ctx, BaseRecord chatConfig) {
		String pdesc = "";
		BaseRecord user = ChatParticipants.of(chatConfig).userCharacter();
		BaseRecord systemUser = ChatParticipants.of(chatConfig).systemCharacter();
		BaseRecord cell = user.get(OlioFieldNames.FIELD_STATE_CURRENT_LOCATION);
		AlignmentEnumType align = AlignmentEnumType.NEUTRAL;
		/// chatConfig.event moved to chatRequest.event (2026-12-31); a config no longer carries a conversation event.
		BaseRecord evt = chatConfig.hasField("event") ? chatConfig.get("event") : null;

		if(evt != null) {

			BaseRecord realm = ctx.getRealm(evt.get(FieldNames.FIELD_LOCATION));
			if(realm == null) {
				logger.error("Failed to find realm");
			}

			List<BaseRecord> apop = GeoLocationUtil.limitToAdjacent(ctx, realm.get(OlioFieldNames.FIELD_ZOO), cell);
			String anames = apop.stream().map(a -> (String)a.get(FieldNames.FIELD_NAME)).collect(Collectors.toSet()).stream().collect(Collectors.joining(", "));
			List<Long> gids = Arrays.asList(new Long[] {user.get(FieldNames.FIELD_ID), systemUser.get(FieldNames.FIELD_ID)});
			List<BaseRecord> fpop = GeoLocationUtil.limitToAdjacent(ctx, ctx.getRealmPopulation(realm), cell);
			pdesc = "No one seems to be nearby.";
			if(fpop.size() > 0) {
				pdesc = "There are " + fpop.size() +" strangers nearby.";
			}

			String adesc = "No animals seem to be nearby.";
			if(anames.length() > 0) {
				adesc ="Some animals are close, including " + anames + ".";
			}
			
			chatConfig.setValue("populationDescription", pdesc);
			chatConfig.setValue("animalDescription", adesc);

		}

	}

	/// Generate a mannequin prompt for apparel at or below a given wear level.
	/// Shows cumulative clothing up to maxLevel on a retail mannequin.
	public static String getMannequinPrompt(BaseRecord apparel, WearLevelEnumType maxLevel, BaseRecord sdConfig) {
		StringBuilder buff = new StringBuilder();

		/// The mannequin's gender must reach the PROMPT, not just the init image. apparel.gender is
		/// populated from the wearing character by ApparelUtil.constructApparel (ApparelUtil.java:544)
		/// and SDUtil.generateMannequinImages already uses it to pick the male/female base asset — but
		/// the prompt said only "full body retail mannequin", so the text and the init image disagreed
		/// about the body being rendered, and a male character's outfit could come back on a female
		/// form (reported by Stephen 2026-08-09). Mirrors getMannequinBaseImage's own resolution
		/// exactly ("male" -> male, everything else -> female) so the two can never diverge.
		String mannequinGender = "male".equalsIgnoreCase((String) apparel.get(FieldNames.FIELD_GENDER))
			? "male" : "female";
		buff.append("8k highly detailed ((highest quality)) ((professional fashion photography)) ");
		buff.append("of a ((full body ").append(mannequinGender).append(" retail mannequin)) displaying: ");

		List<BaseRecord> wears = apparel.get(OlioFieldNames.FIELD_WEARABLES);
		int maxVal = WearLevelEnumType.valueOf(maxLevel);

		/// Filter wearables to those at or below maxLevel (cumulative)
		List<BaseRecord> filtered = wears.stream().filter(w -> {
			String levelStr = w.get(OlioFieldNames.FIELD_LEVEL);
			if(levelStr == null) return false;
			try {
				WearLevelEnumType wlvl = WearLevelEnumType.valueOf(levelStr);
				return WearLevelEnumType.valueOf(wlvl) <= maxVal;
			} catch(Exception e) {
				return false;
			}
		}).collect(Collectors.toList());

		if(filtered.isEmpty()) {
			buff.append("((nude mannequin, no clothing))");
		} else {
			buff.append("(((");
			buff.append(describeOutfitForMannequin(filtered));
			buff.append(")))");
		}

		buff.append(". ((white seamless background)), ");
		/// "((fashion catalog))" was here and had to go: it asks for a catalog PAGE, and that is what it
		/// produced - a flat grid of separate garments with colour swatches and no wearer, verified live
		/// 2026-08-07 (media/mannequin-live/00-no-init-image.png). The intent was "catalog-quality
		/// product shot", which "professional product photography" below already says without inviting
		/// the layout.
		buff.append("((studio lighting)), ");
		buff.append("((one single ").append(mannequinGender).append(" mannequin, centered, full length, wearing all of the garments)), ");
		buff.append("professional product photography, front view");

		/// The sdConfig style is deliberately NOT appended.
		///
		/// It appended the raw single-word style token, so a book pinned to "art" ended this prompt with
		/// ", art" - directly contradicting the "professional fashion photography" and "professional
		/// product photography" instructions in the same string, and rendering flat illustration instead
		/// of a photograph. A mannequin image is a wardrobe REFERENCE shot, not part of the book's
		/// visual style: the character portraits and scenes carry the art direction, while this exists to
		/// show what the clothes look like. Keeping it photographic regardless of the book style is the
		/// point, not an oversight. (sdConfig is still accepted for signature stability and future use.)

		return buff.toString();
	}

	/// Generate a negative prompt for mannequin images
	public static String getMannequinNegativePrompt() {
		return "human face, realistic skin, hair, eyes, hands, fingers, "
			+ "feet, toes, skin texture, portrait, headshot, "
			+ "deformed, blurry, low quality, text, watermark";
	}

	/// Describe an outfit for a mannequin prompt (clothing items only, no body description)
	private static String describeOutfitForMannequin(List<BaseRecord> wearables) {
		StringBuilder desc = new StringBuilder();
		boolean first = true;
		for(BaseRecord w : wearables) {
			String name = w.get(FieldNames.FIELD_NAME);
			if(name == null) continue;
			String fabric = w.get(OlioFieldNames.FIELD_FABRIC);
			BaseRecord color = w.get(OlioFieldNames.FIELD_COLOR);
			String colorName = (color != null ? (String) color.get(FieldNames.FIELD_NAME) : null);

			if(!first) desc.append(", ");
			first = false;

			if(colorName != null && !colorName.isEmpty()) {
				desc.append(colorName).append(" ");
			}
			if(fabric != null && !fabric.isEmpty() && describeFabrics) {
				desc.append(fabric).append(" ");
			}
			desc.append(name);
		}
		return desc.toString();
	}

	/// Terrain-to-description mapping for landscape generation
	private static Map<String, String> terrainDescriptions = new HashMap<>();
	static {
		terrainDescriptions.put("GLACIER", "vast frozen glacier with towering ice formations, deep blue crevasses, snow-covered peaks");
		terrainDescriptions.put("TUNDRA", "frozen tundra landscape with permafrost, sparse vegetation, lichens and mosses, distant snow-capped mountains");
		terrainDescriptions.put("OCEAN", "open ocean with rolling waves, deep blue water stretching to the horizon, scattered clouds");
		terrainDescriptions.put("SHORELINE", "sandy shoreline where land meets sea, gentle waves lapping at the beach, driftwood and seashells");
		terrainDescriptions.put("MARSH", "wetland marsh with tall reeds and grasses, shallow water pools, wading birds");
		terrainDescriptions.put("SWAMP", "murky swamp with cypress trees draped in moss, dark water, dense vegetation");
		terrainDescriptions.put("CLEAR", "open cleared land with low grass, scattered wildflowers, clear skies");
		terrainDescriptions.put("DESERT", "arid desert landscape with cracked earth, scattered rocks, distant heat shimmer");
		terrainDescriptions.put("DUNES", "rolling sand dunes with wind-carved ridges, golden sand stretching to the horizon");
		terrainDescriptions.put("OASIS", "lush desert oasis with palm trees, clear pool of water, green vegetation surrounded by sand");
		terrainDescriptions.put("POND", "tranquil pond with lily pads, reeds along the shore, reflective water surface");
		terrainDescriptions.put("PLAINS", "vast open plains with tall grass swaying in the wind, rolling hills in the distance");
		terrainDescriptions.put("GRASS", "grassy meadow with wildflowers, gentle rolling terrain, butterflies and bees");
		terrainDescriptions.put("SAVANNA", "African savanna with scattered acacia trees, golden grass, wide open spaces");
		terrainDescriptions.put("LAKE", "large freshwater lake with calm waters, forested shores, distant mountains reflected in the surface");
		terrainDescriptions.put("VALLEY", "lush green valley between hills, a stream running through, wildflowers and trees");
		terrainDescriptions.put("RIVER", "flowing river with rocky banks, clear rushing water, trees lining the shores");
		terrainDescriptions.put("JUNGLE", "dense tropical jungle with towering trees, thick undergrowth, vines and exotic plants");
		terrainDescriptions.put("FOREST", "temperate forest with tall deciduous trees, dappled sunlight, ferns and woodland plants");
		terrainDescriptions.put("STREAM", "babbling stream with smooth rocks, clear shallow water, moss-covered stones");
		terrainDescriptions.put("HILL", "rolling hills with grass and scattered trees, gentle slopes, wildflowers");
		terrainDescriptions.put("PLATEAU", "elevated plateau with flat rocky terrain, distant views, sparse vegetation");
		terrainDescriptions.put("MOUNTAIN", "majestic mountain landscape with rocky peaks, alpine meadows, pine forests below the treeline");
		terrainDescriptions.put("CAVE", "cave entrance with stalactites, dim natural lighting, rocky formations");
		terrainDescriptions.put("SHELTER", "natural rock shelter with overhanging cliff, protected area, scattered stones");
	}

	/// Generate a landscape prompt for a location based on terrain types.
	/// @param location The location record (can be a cell or parent location)
	/// @param adjacentTerrains Set of additional terrain types from nearby cells
	/// @return SD prompt for landscape generation
	public static String getLandscapePrompt(BaseRecord location, Set<String> adjacentTerrains) {
		StringBuilder buff = new StringBuilder();

		String mainTerrain = location.get(FieldNames.FIELD_TERRAIN_TYPE);
		if(mainTerrain == null) mainTerrain = "PLAINS";

		String featureName = location.get(FieldNames.FIELD_NAME);

		// Start with quality tags
		buff.append("8k highly detailed ((masterpiece)) ((best quality)) ((professional landscape photography)) ");
		buff.append("panoramic view of ");

		// Main terrain description
		String mainDesc = terrainDescriptions.getOrDefault(mainTerrain.toUpperCase(), "natural landscape");
		buff.append("((" + mainDesc + ")) ");

		// Add feature name if available
		if(featureName != null && !featureName.isEmpty()) {
			buff.append("known as " + featureName + ", ");
		}

		// Add variety from adjacent terrains
		if(adjacentTerrains != null && !adjacentTerrains.isEmpty()) {
			buff.append("with ");
			List<String> adjacentDescs = new ArrayList<>();
			for(String adj : adjacentTerrains) {
				if(!adj.equalsIgnoreCase(mainTerrain)) {
					String adjDesc = terrainDescriptions.get(adj.toUpperCase());
					if(adjDesc != null) {
						// Extract a shorter description for adjacent areas
						String shortDesc = adjDesc.split(",")[0];
						adjacentDescs.add(shortDesc + " in the distance");
					}
				}
			}
			if(!adjacentDescs.isEmpty()) {
				buff.append(String.join(", ", adjacentDescs.subList(0, Math.min(3, adjacentDescs.size()))));
				buff.append(", ");
			}
		}

		// Atmosphere and lighting
		buff.append("((natural lighting)), ((atmospheric perspective)), ");
		buff.append("((cinematic composition)), golden hour lighting, ");
		buff.append("volumetric fog, depth of field, ");
		buff.append("no people, no animals, no buildings, empty landscape");

		return buff.toString();
	}

	/// Get negative prompt for landscape generation
	public static String getLandscapeNegativePrompt() {
		return "people, humans, person, animals, buildings, structures, cars, vehicles, " +
			   "text, watermark, signature, logo, frame, border, " +
			   "low quality, blurry, distorted, deformed, ugly, " +
			   "cartoon, anime, illustration, painting, drawing";
	}

	/// Get a landscape description for use as a character/animal setting.
	/// Returns a shorter description suitable for embedding in character prompts.
	public static String getLandscapeSettingDescription(BaseRecord location, Set<String> adjacentTerrains) {
		String mainTerrain = location.get(FieldNames.FIELD_TERRAIN_TYPE);
		if(mainTerrain == null) mainTerrain = "PLAINS";

		String featureName = location.get(FieldNames.FIELD_NAME);

		StringBuilder buff = new StringBuilder();
		String mainDesc = terrainDescriptions.getOrDefault(mainTerrain.toUpperCase(), "natural landscape");

		// Build a concise setting description
		buff.append(mainDesc);

		if(featureName != null && !featureName.isEmpty()) {
			buff.append(" called " + featureName);
		}

		// Add one or two adjacent features for variety
		if(adjacentTerrains != null && !adjacentTerrains.isEmpty()) {
			for(String adj : adjacentTerrains) {
				if(!adj.equalsIgnoreCase(mainTerrain)) {
					String adjDesc = terrainDescriptions.get(adj.toUpperCase());
					if(adjDesc != null) {
						String shortDesc = adjDesc.split(",")[0];
						buff.append(", near " + shortDesc);
						break; // Just add one
					}
				}
			}
		}

		return buff.toString();
	}

	/// Generate an animal SD prompt with landscape setting
	public static String getAnimalPrompt(BaseRecord animal, String landscapeSetting, BaseRecord sdConfig) {
		StringBuilder buff = new StringBuilder();

		String animalName = animal.get(FieldNames.FIELD_NAME);
		String animalType = animal.get(FieldNames.FIELD_TYPE);
		String groupType = animal.get("groupName");

		buff.append("8k highly detailed ((masterpiece)) ((best quality)) ((wildlife photography)) ");
		buff.append("of a ");

		// Describe the animal
		if(animalType != null) {
			buff.append("((" + animalType + ")) ");
		}
		if(animalName != null && !animalName.equals(animalType)) {
			buff.append("named " + animalName + " ");
		}

		// Add behavior hint based on group type
		if(groupType != null) {
			switch(groupType.toUpperCase()) {
				case "PREDATOR":
					buff.append("((alert and watchful)), predatory stance, ");
					break;
				case "PREY":
					buff.append("((cautious)), grazing peacefully, ");
					break;
				case "DOMESTIC":
					buff.append("((calm and friendly)), relaxed pose, ");
					break;
				default:
					buff.append("in natural pose, ");
			}
		}

		// Add landscape setting
		if(landscapeSetting != null && !landscapeSetting.isEmpty()) {
			buff.append("in " + landscapeSetting + ", ");
		}

		buff.append("((natural lighting)), ((cinematic)), ");
		buff.append("sharp focus, detailed fur/feathers, ");
		buff.append("professional nature photography");

		return buff.toString();
	}

	/// Get a default negative prompt for general image generation (no person-specific exclusions).
	/// Covers quality and anatomy exclusions suitable for any subject type.
	public static String getDefaultNegativePrompt() {
		return "Washed out colors, illogical, disgusting, bad anatomy, errors, glitches, mistakes, "
			+ "low resolution, pixilated, blurry, out of focus, low res, mutated, distorted, melting, "
			+ "cropped, disproportionate, wonky, low quality, compressed, muddy colors, overexposed, "
			+ "mosaic, rotten, fake, low poly, lacking detail, watermark, malformed, failed, failure, "
			+ "extra fingers, cloned face, missing legs, extra arms, fused fingers, too many fingers, "
			+ "poorly drawn face";
	}

	/// Get negative prompt for animal generation
	public static String getAnimalNegativePrompt() {
		return "humans, people, person, text, watermark, signature, logo, " +
			   "low quality, blurry, distorted, deformed, ugly, mutated, " +
			   "extra limbs, missing limbs, cartoon, anime, illustration";
	}

	/**
	 * Treats common LLM placeholder tokens (literal "null", "n/a", "none", "unknown", "unspecified")
	 * as equivalent to blank/absent. LLM extraction pipelines frequently emit these literal strings
	 * for fields they could not determine, rather than omitting the key or returning a real blank
	 * string — a plain {@code != null && !isBlank()} check does not catch this.
	 *
	 * @param s value to check
	 * @return true if s is non-null, non-blank, and not a recognized placeholder token
	 */
	public static boolean isMeaningful(String s) {
		if (s == null) return false;
		String t = s.trim();
		if (t.isEmpty()) return false;
		String lower = t.toLowerCase();
		return !lower.equals("null") && !lower.equals("n/a") && !lower.equals("none") && !lower.equals("unknown") && !lower.equals("unspecified");
	}

	/**
	 * Build an SDXL-weighted portrait prompt from LLM-extracted character data.
	 * Used by PictureBookService for characters that don't have full Olio PersonalityProfile data.
	 * The extracted map is expected to contain: gender, age_approx, outfit_notes,
	 * and a nested "physical" map with keys: build, hair, eyes, skin.
	 *
	 * @param name Character name (for logging)
	 * @param charData Map of extracted LLM character data
	 * @return SDXL portrait prompt string, or null if charData is null/empty
	 */
	@SuppressWarnings("unchecked")
	/**
	 * Strip LLM-leaked reasoning/citations from an extracted field value before it goes into an
	 * SD prompt — confirmed live against a real document (catatone.docx): despite the
	 * pictureBook.extract-character system prompt saying "no prose, no commentary", a field value
	 * itself can still come back as e.g. {@code "broad shoulders, muscular (implied by 'balled his
	 * fists' and 'Spanish Legionnaire' background)"} instead of a short factual label. Strips
	 * parenthetical clauses (where this reasoning consistently showed up) and hard-caps length as
	 * a backstop for anything the parenthetical strip doesn't catch — legitimate physical/costume
	 * descriptors are always short phrases; multi-sentence prose is never a correct value here.
	 */
	private static String sanitizeExtractedField(String value, int maxLen) {
		if (value == null) return null;
		String v = value;
		// Run twice — handles one level of a clause containing its own parenthetical aside.
		v = v.replaceAll("\\([^()]*\\)", " ");
		v = v.replaceAll("\\([^()]*\\)", " ");
		v = v.replaceAll("\\s+", " ").trim();
		if (v.length() > maxLen) v = v.substring(0, maxLen).trim();
		// Trim a dangling trailing comma/semicolon left by truncation or clause removal.
		v = v.replaceAll("[,;:\\s]+$", "");
		return v;
	}

	@SuppressWarnings("unchecked")
	public static String buildPortraitPromptFromExtractedData(String name, Map<String, Object> charData) {
		if (charData == null || name == null) return null;
		Map<String, Object> phys = (Map<String, Object>) charData.get("physical");
		String gender     = (String) charData.getOrDefault("gender", "");
		Object ageObj     = charData.get("age_approx");
		String ageApprox  = sanitizeExtractedField(ageObj != null ? String.valueOf(ageObj) : "", 40);
		String build      = sanitizeExtractedField(phys != null ? (String) phys.getOrDefault("build", "") : "", 60);
		String hair       = sanitizeExtractedField(phys != null ? (String) phys.getOrDefault("hair", "") : "", 60);
		String eyes       = sanitizeExtractedField(phys != null ? (String) phys.getOrDefault("eyes", "") : "", 40);
		String skin       = sanitizeExtractedField(phys != null ? (String) phys.getOrDefault("skin", "") : "", 40);
		String outfitNotes = sanitizeExtractedField((String) charData.getOrDefault("outfit_notes", ""), 120);
		boolean isMale = isMeaningful(gender) && gender.toLowerCase().contains("male") && !gender.toLowerCase().contains("female");
		String pronoun = isMale ? "He" : "She";
		String label   = isMale ? "man" : "woman";
		if (!isMeaningful(outfitNotes)) {
			outfitNotes = "fully clothed in appropriate attire";
			logger.warn("buildPortraitPromptFromExtractedData: no outfit_notes for {} — using fallback", name);
		}
		if (!isMeaningful(ageApprox)) {
			ageApprox = "adult";
			logger.warn("buildPortraitPromptFromExtractedData: no age_approx for {} — using 'adult' fallback to prevent age-blind generation", name);
		}
		StringBuilder min = new StringBuilder();
		min.append("a");
		if (isMeaningful(build)) min.append(" (").append(build).append(")");
		min.append(" ((");
		min.append(ageApprox).append(":1.5) (");
		if (isMeaningful(skin)) min.append(skin.toLowerCase()).append(") (");
		min.append(label).append("))");
		if (isMeaningful(hair)) min.append(" with ((").append(hair).append("))");
		if (isMeaningful(eyes)) min.append(" and (").append(eyes).append(" eyes)");
		min.append(". ").append(pronoun).append(" is (((").append(outfitNotes).append("))).");
		return "8k highly detailed ((highest quality)) ((ultra realistic)) ((professional portrait)) of " + min;
	}

}
