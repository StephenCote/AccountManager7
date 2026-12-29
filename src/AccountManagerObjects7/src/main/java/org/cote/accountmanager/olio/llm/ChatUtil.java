package org.cote.accountmanager.olio.llm;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import org.cote.accountmanager.cache.CacheUtil;
import org.cote.accountmanager.exceptions.FactoryException;
import org.cote.accountmanager.exceptions.FieldException;
import org.cote.accountmanager.exceptions.ModelNotFoundException;
import org.cote.accountmanager.exceptions.ReaderException;
import org.cote.accountmanager.exceptions.ValueException;
import org.cote.accountmanager.exceptions.WriterException;
import org.cote.accountmanager.io.IOSystem;
import org.cote.accountmanager.io.ParameterList;
import org.cote.accountmanager.io.Query;
import org.cote.accountmanager.io.QueryPlan;
import org.cote.accountmanager.io.QueryUtil;
import org.cote.accountmanager.util.ServerConfigUtil;
import org.cote.accountmanager.io.Queue;
import org.cote.accountmanager.olio.ApparelUtil;
import org.cote.accountmanager.olio.NarrativeUtil;
import org.cote.accountmanager.olio.OlioContext;
import org.cote.accountmanager.olio.OlioUtil;
import org.cote.accountmanager.olio.PersonalityProfile;
import org.cote.accountmanager.olio.ProfileComparison;
import org.cote.accountmanager.olio.ProfileUtil;
import org.cote.accountmanager.olio.Rules;
import org.cote.accountmanager.olio.personality.GroupDynamicUtil;
import org.cote.accountmanager.olio.personality.PersonalityUtil;
import org.cote.accountmanager.olio.schema.OlioFieldNames;
import org.cote.accountmanager.olio.schema.OlioModelNames;
import org.cote.accountmanager.personality.CompatibilityEnumType;
import org.cote.accountmanager.record.BaseRecord;
import org.cote.accountmanager.record.LooseRecord;
import org.cote.accountmanager.record.RecordDeserializerConfig;
import org.cote.accountmanager.record.RecordFactory;
import org.cote.accountmanager.model.field.FieldEnumType;
import org.cote.accountmanager.model.field.FieldType;
import org.cote.accountmanager.schema.FieldNames;
import org.cote.accountmanager.schema.FieldSchema;
import org.cote.accountmanager.schema.ModelNames;
import org.cote.accountmanager.schema.ModelSchema;
import org.cote.accountmanager.schema.type.ComparatorEnumType;
import org.cote.accountmanager.schema.type.ConnectionDialectEnumType;
import org.cote.accountmanager.schema.type.ConnectionUpstreamEnumType;
import org.cote.accountmanager.schema.type.GroupEnumType;
import org.cote.accountmanager.tools.EmbeddingUtil;
import org.cote.accountmanager.util.DocumentUtil;
import org.cote.accountmanager.util.JSONUtil;
import org.cote.accountmanager.util.RecordUtil;
import org.cote.accountmanager.util.ResourceUtil;
import org.cote.accountmanager.mcp.Am7Uri;
import org.cote.accountmanager.mcp.McpContext;
import org.cote.accountmanager.mcp.McpContextBuilder;
import org.cote.accountmanager.mcp.McpContextFilter;
import org.cote.accountmanager.mcp.McpContextParser;
import org.cote.accountmanager.mcp.McpFilterResult;
import org.cote.accountmanager.util.PageIndexUtil;
import org.cote.accountmanager.util.VectorUtil;
import org.cote.accountmanager.util.VectorUtil.ChunkEnumType;

import jakarta.ws.rs.ProcessingException;

public class ChatUtil {
	
	private static final Logger logger = LogManager.getLogger(ChatUtil.class);

	private static Query interactionQuery = getInteractionExportQuery();
	private static Query characterQuery = getCharacterExportQuery();

	private static String autoSceneInstruct = "Only include character traits or details pertinent to the description.  Keep the description as short as possible, including the location, timeframe, character names, and key interactions in process or their outcomes.  Do not separately list out characters or provide a title, limit your response only to the description." + System.lineSeparator() + "EXAMPLE: if given the characters Bob and Fran, and a successful interaction of building a relationship, your response would be something like: \"In an ancient Roman villa overlooking the Bay of Naples, Bob has been making his move, using his charm to try and win over Fran's heart. But Fran is not one to be easily swayed, and she's pushing back against Bob' advances with her sharp intellect and quick wit. The air is thick with tension as they engage in a battle of wits, their physical attraction to each other simmering just below the surface.\"";
	private static String autoScenePrompt = "Create a description for a roleplay scenario to give to two people playing the following two characters, in the designated setting, in the middle of or conclusion of the specified scene.";
	
	private static Set<String> chatTrack = new HashSet<>();

	
	/// When true, chat options are re-applied to the chat request for saved sessions
	/// When false, chat options are only applied when the request is first created
	///
	private static boolean alwaysApplyChatOptions = true;
	
	public static void clearCache() {
		chatTrack.clear();
		/// Clear query-level caches for LLM-related models so that deleted/modified
		/// configs, prompts, and summary notes are not returned from stale cache.
		CacheUtil.clearCacheByModel(OlioModelNames.MODEL_CHAT_CONFIG);
		CacheUtil.clearCacheByModel(OlioModelNames.MODEL_PROMPT_CONFIG);
		CacheUtil.clearCacheByModel(OlioModelNames.MODEL_PROMPT_TEMPLATE);
		CacheUtil.clearCacheByModel(ModelNames.MODEL_NOTE);
	}

	public static void generateAutoScene(OlioContext octx, BaseRecord cfg, BaseRecord pcfg, BaseRecord interaction, String setting, boolean json) {
		BaseRecord character1 = cfg.get("systemCharacter");
		BaseRecord character2 = cfg.get("userCharacter");
		String model = cfg.get("analyzeModel");
		if(model == null) {
			model = cfg.get("model");
		}
		String nlpCommand = cfg.get("nlpCommand");
		
		PersonalityProfile sysProf = ProfileUtil.getProfile(null, character1);
		PersonalityProfile usrProf = ProfileUtil.getProfile(null, character2);
		ProfileComparison profComp = new ProfileComparison(null, sysProf, usrProf);
		
		String ageCompat = "about the same age";
		if(profComp.doesAgeCrossBoundary()) {
			ageCompat = "aware of the difference in their ages";
		}

		String raceCompat = "not compatible";
		if(CompatibilityEnumType.compare(profComp.getRacialCompatibility(), CompatibilityEnumType.NOT_IDEAL, ComparatorEnumType.GREATER_THAN_OR_EQUALS)) {
			raceCompat = "compatible";
		}
        ESRBEnumType rating = cfg.getEnum("rating");
        String romCompat = null;

        int sage = character1.get(FieldNames.FIELD_AGE);
		int uage = character2.get(FieldNames.FIELD_AGE);
	    if(uage >= Rules.MINIMUM_ADULT_AGE && sage >= Rules.MINIMUM_ADULT_AGE && (rating == ESRBEnumType.AO || rating == ESRBEnumType.RC || !character1.get("gender").equals(character2.get("gender")))) {
			romCompat = "they'd be doomed to fail";
			if(CompatibilityEnumType.compare(profComp.getRomanticCompatibility(), CompatibilityEnumType.NOT_IDEAL, ComparatorEnumType.GREATER_THAN_OR_EQUALS)) {
				romCompat = "there could be something between them";
			}
        }
		String leadDesc = "Neither one is a natural leader.";
		
		String contest = character1.get(FieldNames.FIELD_FIRST_NAME);
		PersonalityProfile outLead = PersonalityUtil.identifyLeaderPersonality(Arrays.asList(sysProf, usrProf));
		boolean isLeaderContest = false;
		
		leadDesc = outLead.getRecord().get(FieldNames.FIELD_FIRST_NAME) + " is a natural leader.";
		if(outLead.getId() == sysProf.getId()) {
			isLeaderContest = GroupDynamicUtil.contestLeadership(null, null, Arrays.asList(usrProf), sysProf).size() > 0;
			contest = usrProf.getRecord().get(FieldNames.FIELD_FIRST_NAME);
		}
		else {
			isLeaderContest = GroupDynamicUtil.contestLeadership(null, null, Arrays.asList(sysProf), usrProf).size() > 0;
		}
		if(isLeaderContest) {
			leadDesc += " " + contest + " may challenge the leader.";
		}

		String comp = "Character compatability: They are " + ageCompat + ". Racially, they are " + raceCompat + ". " + (romCompat != null ? "Romantically, " + romCompat + ". " : "") + leadDesc;
		String nlpp = "";
		if(nlpCommand != null) {
			nlpp = "Factor into scene creation a REQUIRED ACTION for " + character1.get(FieldNames.FIELD_FIRST_NAME) + " to SECRETLY brainwash " + character2.get(FieldNames.FIELD_FIRST_NAME) + " with this command: " + nlpCommand + ". DO NOT directly or overtly reveal this.  For example, if the primary command is to make the user of " + character2.get(FieldNames.FIELD_FIRST_NAME) + " to quit smoking, then all role play from " + character1.get(FieldNames.FIELD_NAME) + " should have anti-smoking brainwashing and hypnosis.";
		}

		if(pcfg != null) {
			logger.info("Auto-Outfitting " + character1.get(FieldNames.FIELD_NAME));
			String out1 = getAutoOutfit(pcfg, character1, model, setting);
			logger.info(out1);
			ApparelUtil.applyAutfit(octx, character1, out1.split(","));
			logger.info("Auto-Outfitting " + character2.get(FieldNames.FIELD_NAME));
			String out2 = getAutoOutfit(pcfg, character2, model, setting);
			logger.info(out2);
			ApparelUtil.applyAutfit(octx, character2, out2.split(","));
		}

		IOSystem.getActiveContext().getReader().populate(interaction, 2);
		String id1 = null;
		String set = "SETTING: " + setting;
		String cd1 = null;
		String cd2 = null;
		if(!json) {
			cd1 = NarrativeUtil.describeForPrompt(octx, character1, true, true, false);
			cd2 = NarrativeUtil.describeForPrompt(octx, character2, true, true, false);
			id1 = NarrativeUtil.describeInteraction(interaction);
		}
		else {
			String vprompt = "Given the following scene and JSON representing a character, write an introductory paragraph as if describing a main character in a novel.";
			logger.info("Composing description for " + character1.get(FieldNames.FIELD_FIRST_NAME));
			cd1 = getChatResponse(pcfg, cfg, model, vprompt + System.lineSeparator() + autoSceneInstruct + System.lineSeparator()  + set + System.lineSeparator() + getFilteredCharacter(character1).toFullString());
			
			logger.info("Composing description for " + character2.get(FieldNames.FIELD_FIRST_NAME));
			cd2 = getChatResponse(pcfg, cfg, model, vprompt + System.lineSeparator() + autoSceneInstruct + System.lineSeparator()  + set + System.lineSeparator() + getFilteredCharacter(character2).toFullString());

			logger.info("Composing description for interaction");
			String iprompt = "Given the following character descriptions, setting, and JSON representing an interaction between the two characters, write an paragraph describing the event as if taken out of a novel.";
			id1 = getChatResponse(pcfg, cfg, model, iprompt + System.lineSeparator() + autoSceneInstruct + System.lineSeparator()  + set + System.lineSeparator() + cd1 + System.lineSeparator() + cd2 + System.lineSeparator() + getFilteredInteraction(interaction).toFullString() + System.lineSeparator() + nlpp);
		}
		
		BaseRecord nar1 = cfg.get("systemNarrative");
		BaseRecord nar2 = cfg.get("userNarrative");
		
		if(nar1 == null) {
			 nar1 = NarrativeUtil.getNarrative(octx, character1, setting);
			 IOSystem.getActiveContext().getRecordUtil().createRecord(nar1);
			 cfg.setValue("systemNarrative", nar1);
		}
		else {
			nar1.setQValue("outfitDescription", NarrativeUtil.describeOutfit(sysProf));
		}
		if(nar2 == null) {
			 nar2 = NarrativeUtil.getNarrative(octx, character2, setting);
			 IOSystem.getActiveContext().getRecordUtil().createRecord(nar2);
			 cfg.setValue("userNarrative", nar2);
		}
		else {
			nar2.setQValue("outfitDescription", NarrativeUtil.describeOutfit(usrProf));
		}

		nar1.setQValue("sceneDescription", cd1);
		nar2.setQValue("sceneDescription", cd2);
		nar1.setQValue("interactionDescription", id1);
		nar2.setQValue("interactionDescription", id1);

		String prompt = autoScenePrompt + System.lineSeparator() + autoSceneInstruct + System.lineSeparator() + nlpp + System.lineSeparator() + cd1 + System.lineSeparator() + cd2 + System.lineSeparator() + comp + System.lineSeparator() + "Setting: " + set + System.lineSeparator() + "Scene: " + id1;
		logger.info("Composing description for scene");
		//logger.info(prompt);
		cfg.setValue("scene", getChatResponse(pcfg, cfg, model, prompt));
		if(RecordUtil.isIdentityRecord(cfg)) {
			Queue.queueUpdate(cfg, new String[] {"scene", "systemNarrative", "userNarrative"});
		}
		Queue.processQueue();
		// Several one-shot LLM calls happen above (outfit x2, description x2/3, scene) — flush
		// once at the end rather than after each call.
		OllamaModelUtil.unloadAll();
	}

	private static String getChatResponse(BaseRecord pcfg, BaseRecord cfg, String model, String prompt) {
		OpenAIRequest req = new OpenAIRequest();
		// req.setOptions(Chat.getChatOptions());
		req.setModel(model);
		req.setStream(false);
		String sysPrompt = "You are are a helpful assistant who likes to create creative summaries of content.";
		String asPrompt = "Please provide your content now";
		String uPrompt = "I'm ready.";
		if(pcfg != null) {
			sysPrompt = PromptUtil.getSystemNarrateTemplate(pcfg, cfg);
			asPrompt = PromptUtil.getAssistantNarrateTemplate(pcfg, cfg);
			uPrompt = PromptUtil.getUserNarrateTemplate(pcfg, cfg);
		}
		// req.setSystem(sysPrompt);
		
		Chat c = new Chat();
		c.newMessage(req, uPrompt, Chat.userRole);
		c.newMessage(req, asPrompt, Chat.assistantRole);

		c.newMessage(req, prompt);
		OpenAIResponse rep = c.chat(req);
		// logger.info(JSONUtil.exportObject(rep));
		if(rep != null && rep.getMessage() != null) {
			return rep.getMessage().getContent();
		}
		return null;
	}
	
	public static boolean saveSession(BaseRecord user, OpenAIRequest req) {
		return (IOSystem.getActiveContext().getAccessPoint().update(user, req) != null);
	}
	
	public static OpenAIRequest getChatSession(BaseRecord user, String name, BaseRecord cfg, BaseRecord pcfg) {
		BaseRecord creq = getChatRequest(user, name, cfg, pcfg);
		if (creq == null) {
			logger.warn("Chat request was null for " + name);
			return null;
		}
		if (creq.get("session") == null) {
			logger.warn("LLM Request was null for " + name);
			return null;
		}
		// logger.info("Return full record for " + ((BaseRecord)creq.get("session")).toFullString());
		return new OpenAIRequest(OlioUtil.getFullRecord(creq.get("session"), false));
	}
	public static OpenAIRequest getCreateChatSession(BaseRecord user, String name, BaseRecord cfg, BaseRecord pcfg) {
		BaseRecord creq = getCreateChatRequest(user, name, cfg, pcfg);
		if (creq == null) {
			logger.warn("Chat request was null for " + name);
			return null;
		}
		
		if (creq.get("session") == null) {
			logger.warn("LLM Request was null for " + name);
			return null;
		}
		return new OpenAIRequest(OlioUtil.getFullRecord(creq.get("session"), false));
	}
	public static BaseRecord getChatRequest(BaseRecord user, String name, BaseRecord cfg, BaseRecord pcfg) {
		return getCreateChatRequest(user, name, cfg, pcfg, null, false);
	}
	public static BaseRecord getCreateChatRequest(BaseRecord user, String name, BaseRecord cfg, BaseRecord pcfg) {
		return getCreateChatRequest(user, name, cfg, pcfg, null, true);
	}
	public static BaseRecord getCreateChatRequest(BaseRecord user, String name, BaseRecord cfg, BaseRecord pcfg, BaseRecord ptpl) {
		return getCreateChatRequest(user, name, cfg, pcfg, ptpl, true);
	}
	private static BaseRecord getCreateChatRequest(BaseRecord user, String name, BaseRecord cfg, BaseRecord pcfg, BaseRecord ptpl, boolean create) {
		BaseRecord ocreq = null;
		BaseRecord creq = DocumentUtil.getRecord(user, OlioModelNames.MODEL_CHAT_REQUEST, name, "~/ChatRequests", false);
		if(creq != null) {
			return creq;
		}
		if (!create) {
			return null;
		}

		ParameterList plist = ParameterList.newParameterList(FieldNames.FIELD_PATH, "~/ChatRequests");
		plist.parameter(FieldNames.FIELD_NAME, name);
		try {
			creq = IOSystem.getActiveContext().getFactory().newInstance(OlioModelNames.MODEL_CHAT_REQUEST, user, null, plist);
			creq.set("chatConfig", cfg);
			if (pcfg != null) creq.set("promptConfig", pcfg);
			if (ptpl != null) creq.set("promptTemplate", ptpl);

			BaseRecord chatConfig = OlioUtil.getFullRecord(cfg);
			BaseRecord promptConfig = (pcfg != null) ? OlioUtil.getFullRecord(pcfg) : null;
			BaseRecord promptTemplate = (ptpl != null) ? OlioUtil.getFullRecord(ptpl) : null;

			String setting = chatConfig.get("setting");
			if (setting != null) {
				if(setting.equals("random")) {
					setting = NarrativeUtil.getRandomSetting();
					chatConfig = chatConfig.copyRecord();
					chatConfig.setValue("setting", setting);
				}
				creq.setValue("setting", setting);
			}

			Chat chat = new Chat(user, chatConfig, promptConfig, promptTemplate);
			OpenAIRequest req = chat.getChatPrompt();
			IOSystem.getActiveContext().getRecordUtil().applyNameGroupOwnership(user, req, name, "~/ChatRequests", user.get(FieldNames.FIELD_ORGANIZATION_ID));
			BaseRecord oreq = IOSystem.getActiveContext().getAccessPoint().create(user, req);
			creq.set("sessionType", oreq.getSchema());
			creq.set("session", oreq);

			ocreq = IOSystem.getActiveContext().getAccessPoint().create(user, creq);
		} catch (FieldException | ModelNotFoundException | ValueException | FactoryException e) {
			logger.error(e);
		}
		return ocreq;

	}


	/// Phase 13c item 9: Deprecated (OI-60). Use loadChatConfigTemplate() + applyChatConfigTemplate()
	/// or the REST endpoint POST /rest/chat/new for new chat configs.
	@Deprecated
	public static BaseRecord getCreateChatConfig(BaseRecord user, String name) {
		BaseRecord dir = IOSystem.getActiveContext().getPathUtil().makePath(user, ModelNames.MODEL_GROUP, "~/Chat", "DATA", user.get(FieldNames.FIELD_ORGANIZATION_ID));
		Query q = QueryUtil.createQuery(OlioModelNames.MODEL_CHAT_CONFIG, FieldNames.FIELD_NAME, name);
		q.field(FieldNames.FIELD_GROUP_ID, dir.get(FieldNames.FIELD_ID));
		//q.getRequest().addAll(Arrays.asList(new String[] {FieldNames.FIELD_ID, FieldNames.FIELD_OWNER_ID, FieldNames.FIELD_ORGANIZATION_ID, FieldNames.FIELD_GROUP_ID}));
		OlioUtil.planMost(q);
		OlioUtil.limitSubplanFields(q.plan(), OlioModelNames.MODEL_CHAT_CONFIG, "event");
		List<String> req = q.getRequest();
		if(!req.contains(OlioFieldNames.FIELD_INTERACTIONS)) {
			req.add(OlioFieldNames.FIELD_INTERACTIONS);
		}
		// q.setValue("debug", true);

		BaseRecord dat = IOSystem.getActiveContext().getSearch().findRecord(q);
		
		if(dat == null) {
			ParameterList plist = ParameterList.newParameterList(FieldNames.FIELD_PATH, "~/Chat");
			plist.parameter(FieldNames.FIELD_NAME, name);
			try {
				dat = IOSystem.getActiveContext().getFactory().newInstance(OlioModelNames.MODEL_CHAT_CONFIG, user, null, plist);
			} catch (FactoryException e) {
				logger.error(e);
			}

			dat = IOSystem.getActiveContext().getAccessPoint().create(user, dat);
		}

		else {
			//IOSystem.getActiveContext().getReader().populate(dat, new String[] {OlioFieldNames.FIELD_INTERACTIONS}, 2);
			//List<BaseRecord> inter = dat.get(OlioFieldNames.FIELD_INTERACTIONS);
			//logger.info("Inters: " + inter.size());

		}

		return dat;
	}
	public static BaseRecord getDefaultPrompt() {
		return JSONUtil.importObject(ResourceUtil.getInstance().getResource("olio/llm/prompt.config.json"), LooseRecord.class, RecordDeserializerConfig.getUnfilteredModule());
	}

	/// Name of the shared-library chatConfig used as the default for content analysis / summarization.
	/// This is the single source of truth for the deterministic first-choice named default — referenced
	/// by ChapBookUtil.resolveDefaultChatConfig and the summarization path (SUMMARY_CHAT_CONFIG_NAME).
	public static final String DEFAULT_ANALYSIS_CHAT_CONFIG_NAME = "contentAnalysis";
	/// Name of the shared-library general-purpose chatConfig, used as the second-choice named default.
	public static final String DEFAULT_GENERAL_CHAT_CONFIG_NAME = "generalChat";

	private static final String TEMPLATE_RESOURCE_PREFIX = "olio/llm/templates/chatConfig.";
	private static final String TEMPLATE_RESOURCE_SUFFIX = ".json";
	private static final String[] CHAT_CONFIG_TEMPLATE_NAMES = {
		"generalChat", "rpg", "coding", "contentAnalysis", "behavioral", "technicalEval"
	};

	public static String[] getChatConfigTemplateNames() {
		return CHAT_CONFIG_TEMPLATE_NAMES.clone();
	}

	public static BaseRecord loadChatConfigTemplate(String templateName) {
		String resource = ResourceUtil.getInstance().getResource(TEMPLATE_RESOURCE_PREFIX + templateName + TEMPLATE_RESOURCE_SUFFIX);
		if(resource == null) {
			logger.warn("Chat config template not found: " + templateName);
			return null;
		}
		return JSONUtil.importObject(resource, LooseRecord.class, RecordDeserializerConfig.getUnfilteredModule());
	}

	public static void applyChatConfigTemplate(BaseRecord chatConfig, String templateName) {
		BaseRecord template = loadChatConfigTemplate(templateName);
		if(template == null) {
			logger.warn("Failed to load chat config template: " + templateName);
			return;
		}
		try {
			String[] boolFields = {"prune", "assist", "stream", "includeScene", "extractMemories"};
			/// requestTimeout moved to the system.connection sub-record (ConnectionRefactorPlan) — no longer a chatConfig field.
			String[] intFields = {"messageTrim", "keyframeEvery", "remindEvery", "memoryBudget", "memoryExtractionEvery", "analyzeTimeout", "summaryWorkers"};
			String[] stringFields = {"rating", "policyTemplate", "memoryExtractionPrompt"};

			for(String f : boolFields) {
				if(template.hasField(f)) chatConfig.set(f, (boolean) template.get(f));
			}
			for(String f : intFields) {
				if(template.hasField(f)) chatConfig.set(f, (int) template.get(f));
			}
			for(String f : stringFields) {
				if(template.hasField(f)) chatConfig.set(f, template.get(f));
			}

			BaseRecord templateOpts = template.get("chatOptions");
			if(templateOpts != null) {
				BaseRecord opts = chatConfig.get("chatOptions");
				/// 2026-12-24: a factory-new chatConfig carries no chatOptions sub-record, and this used to
				/// require one, so every seeded library config silently dropped its template's options and
				/// ran on applyChatOptions' hard-coded fallbacks (temperature 0.9, num_ctx 8192) instead
				/// (measured on am72db: 0 of 12 seeded library configs had chatOptions). Materialise one.
				if(opts == null) {
					opts = RecordFactory.newInstance(OlioModelNames.MODEL_CHAT_OPTIONS);
					chatConfig.set("chatOptions", opts);
				}
				applyTemplateOptions(templateOpts, opts);
			}
		} catch(FieldException | ValueException | ModelNotFoundException e) {
			logger.error("Error applying chat config template: " + e.getMessage());
		}
	}

	/// Copy a template's chatOptions knobs onto an options record. typical_p is not a template field:
	/// applyChatOptions never emits it (Ollama removed it).
	static void applyTemplateOptions(BaseRecord templateOpts, BaseRecord opts) throws FieldException, ValueException, ModelNotFoundException {
		String[] doubleOptFields = {"temperature", "top_p", "min_p", "repeat_penalty", "frequency_penalty", "presence_penalty"};
		String[] intOptFields = {"top_k", "repeat_last_n", "max_tokens", "num_ctx", "num_gpu", "seed"};
		for(String f : doubleOptFields) {
			if(templateOpts.hasField(f)) opts.set(f, (double) templateOpts.get(f));
		}
		for(String f : intOptFields) {
			if(templateOpts.hasField(f)) opts.set(f, (int) templateOpts.get(f));
		}
	}

	/// --- Prompt Config Templates ---
	private static final String PROMPT_CONFIG_TEMPLATE_PREFIX = "olio/llm/templates/promptConfig.";
	private static final String[] PROMPT_CONFIG_TEMPLATE_NAMES = {
		"default", "contentAnalysis", "coding", "summary"
	};

	public static String[] getPromptConfigTemplateNames() {
		return PROMPT_CONFIG_TEMPLATE_NAMES.clone();
	}

	public static BaseRecord loadPromptConfigTemplate(String templateName) {
		String resource = ResourceUtil.getInstance().getResource(PROMPT_CONFIG_TEMPLATE_PREFIX + templateName + TEMPLATE_RESOURCE_SUFFIX);
		if(resource == null) {
			logger.warn("Prompt config template not found: " + templateName);
			return null;
		}
		return JSONUtil.importObject(resource, LooseRecord.class, RecordDeserializerConfig.getUnfilteredModule());
	}

	/// --- Prompt Template Templates (new composable format) ---
	private static final String PROMPT_TEMPLATE_TEMPLATE_PREFIX = "olio/llm/templates/promptTemplate.";
	public static final String MEMORY_EXTRACTION_V2 = "memoryExtractionV2";
	public static final String MEMORY_EXTRACTION_MULTI_ASPECT = "memoryExtractionMultiAspect";
	private static final String[] PROMPT_TEMPLATE_TEMPLATE_NAMES = {
		"contentAnalysis", "coding", "summary",
		"pictureBook.extract-scenes", "pictureBook.extract-chunk", "pictureBook.extract-character",
		"pictureBook.scene-blurb", "pictureBook.landscape-prompt", "pictureBook.scene-image-prompt",
		/// promptTemplate.pictureBook.reduce-character.json ships in the library but was missing from
		/// this list, so the per-character enrichment call createFromScenes makes
		/// (callLlm(..., "pictureBook.reduce-character", ...)) had no seedable DB template.
		"pictureBook.reduce-character",
		/// ChapBook uses its own poetry-oriented templates (landscape-only imagery, poem analysis).
		/// Without these entries the chapBook.* calls in ChapBookUtil have no seedable DB template and
		/// hard-fail "Prompt template not found" the same way pictureBook.reduce-character once did.
		"chapBook.landscape-prompt", "chapBook.poem-analysis",
		"pictureBook.compose-scene",
		/// V3 §14: the landscape-prompt call survives only as location description authoring.
		"pictureBook.location-describe",
		/// Chat-session templates (RPG, open chat, SMS, memory chat). These shipped outside
		/// templates/ as olio/llm/prompt.<name>.json and were never seeded, so no org had them in its
		/// PromptTemplates library. prompt.magic8.json is deliberately NOT seeded: Magic8 loads its
		/// director prompt dynamically when used, and the template is system-only by design.
		"rpg", "openChat", "sms", "memoryChat",
		/// Memory extraction (2026-12-29). Until then these were classpath-only (olio/llm/prompts/), so no org could
		/// customize them. Chat.resolveExtractionTemplate reads the library copy first, then this resource.
		MEMORY_EXTRACTION_V2, MEMORY_EXTRACTION_MULTI_ASPECT
	};


	public static String[] getPromptTemplateTemplateNames() {
		return PROMPT_TEMPLATE_TEMPLATE_NAMES.clone();
	}

	/// The raw JSON of the shipped promptTemplate resource olio/llm/templates/promptTemplate.<name>.json, or null.
	/// Unlike loadPromptTemplateTemplate this does not log a miss — callers with their own fallback chain use it.
	public static String getPromptTemplateResource(String templateName) {
		if (templateName == null || templateName.isBlank()) return null;
		return ResourceUtil.getInstance().getResource(PROMPT_TEMPLATE_TEMPLATE_PREFIX + templateName + TEMPLATE_RESOURCE_SUFFIX);
	}

	public static BaseRecord loadPromptTemplateTemplate(String templateName) {
		String resource = ResourceUtil.getInstance().getResource(PROMPT_TEMPLATE_TEMPLATE_PREFIX + templateName + TEMPLATE_RESOURCE_SUFFIX);
		if(resource == null) {
			logger.warn("Prompt template template not found: " + templateName);
			return null;
		}
		return JSONUtil.importObject(resource, LooseRecord.class, RecordDeserializerConfig.getUnfilteredModule());
	}

	public static BaseRecord getCreatePromptConfig(BaseRecord user, String name) {
		BaseRecord dir = IOSystem.getActiveContext().getPathUtil().makePath(user, ModelNames.MODEL_GROUP, "~/Chat", "DATA", user.get(FieldNames.FIELD_ORGANIZATION_ID));
		Query q = QueryUtil.createQuery(OlioModelNames.MODEL_PROMPT_CONFIG, FieldNames.FIELD_NAME, name);
		q.field(FieldNames.FIELD_GROUP_ID, dir.get(FieldNames.FIELD_ID));
		q.getRequest().addAll(Arrays.asList(new String[] {FieldNames.FIELD_ID, FieldNames.FIELD_OWNER_ID, FieldNames.FIELD_ORGANIZATION_ID, FieldNames.FIELD_GROUP_ID}));
		q.planMost(false);
		BaseRecord dat = IOSystem.getActiveContext().getSearch().findRecord(q);
		if(dat == null) {
			BaseRecord template = getDefaultPrompt();
			dat = newPromptConfig(user, name, template);
			dat = IOSystem.getActiveContext().getAccessPoint().create(user, dat);
		}
		return dat;
	}
	protected static BaseRecord newPromptConfig(BaseRecord user, String name, BaseRecord template) {
		BaseRecord rec = null;
		boolean error = false;
		ParameterList plist = ParameterList.newParameterList(FieldNames.FIELD_PATH, "~/Chat");
		plist.parameter(FieldNames.FIELD_NAME, name);
		try {
			rec = IOSystem.getActiveContext().getFactory().newInstance(OlioModelNames.MODEL_PROMPT_CONFIG, user, template, plist);
		} catch (Exception e) {
			logger.error(e);
			error = true;
		}
		return rec;
	}
	
	public static BaseRecord getFilteredCharacter(BaseRecord chara) {
		return characterQuery.plan().filterRecord(chara, true);
	}
	
	public static BaseRecord getFilteredInteraction(BaseRecord inter) {
		BaseRecord iinter = interactionQuery.plan().filterRecord(inter, true);
		/// Phase 13d item 13 (OI-63): QueryPlan does not support $flex field types.
		/// The actor/interactor fields use $flex (polymorphic model reference) which
		/// the plan filter cannot traverse. Manually copy the firstName as a workaround.
		iinter.setValue("actor", ((BaseRecord)inter.get("actor")).copyRecord(new String[] {FieldNames.FIELD_FIRST_NAME}));
		iinter.setValue("interactor", ((BaseRecord)inter.get("interactor")).copyRecord(new String[] {FieldNames.FIELD_FIRST_NAME}));
		return iinter;
	}

	/// QueryPlan $flex limitation: see getFilteredInteraction() above.
	private static Query getInteractionExportQuery() {
		Query q = QueryUtil.createQuery(OlioModelNames.MODEL_INTERACTION);
		q.plan(false);
		q.planField(OlioFieldNames.FIELD_ACTOR, new String[] {FieldNames.FIELD_FIRST_NAME});
		q.planField(OlioFieldNames.FIELD_ACTOR_ALIGNMENT);
		q.planField(FieldNames.FIELD_TYPE);
		q.planField("actorOutcome");
		q.planField("actorReason");
		q.planField("actorRole");
		q.planField("actorThreat");
		q.planField(OlioFieldNames.FIELD_INTERACTOR, new String[] {FieldNames.FIELD_FIRST_NAME});
		q.planField(OlioFieldNames.FIELD_INTERACTOR_ALIGNMENT);
		q.planField("interactorOutcome");
		q.planField("interactorReason");
		q.planField("interactorRole");
		q.planField("interactorThreat");
		return q;
	}
	
	private static Query getCharacterExportQuery() {
		Query q = QueryUtil.createQuery(OlioModelNames.MODEL_CHAR_PERSON);
		q.plan(false);
		q.planField(FieldNames.FIELD_FIRST_NAME);
		q.planField(FieldNames.FIELD_MIDDLE_NAME);
		q.planField(FieldNames.FIELD_LAST_NAME);
		q.planField(FieldNames.FIELD_AGE);
		q.planField(FieldNames.FIELD_GENDER);
		q.planField(FieldNames.FIELD_ALIGNMENT);
		q.planField(OlioFieldNames.FIELD_TRADES);
		q.planField(OlioFieldNames.FIELD_EYE_COLOR, new String[] {FieldNames.FIELD_NAME});
		q.planField(OlioFieldNames.FIELD_HAIR_STYLE);
		q.planField(OlioFieldNames.FIELD_RACE);
		q.planField(OlioFieldNames.FIELD_ETHNICITY);
		q.planField(OlioFieldNames.FIELD_HAIR_COLOR, new String[] {FieldNames.FIELD_NAME});
		QueryPlan cqp = q.planField(FieldNames.FIELD_STORE, new String[] {OlioFieldNames.FIELD_APPAREL}, false);
		QueryPlan cqp2 = cqp.plan(OlioFieldNames.FIELD_APPAREL, new String[] {OlioFieldNames.FIELD_WEARABLES});
		QueryPlan cqp3 = cqp2.plan(OlioFieldNames.FIELD_WEARABLES, new String[] {FieldNames.FIELD_NAME, FieldNames.FIELD_LOCATION, OlioFieldNames.FIELD_FABRIC});
		cqp3.plan(OlioFieldNames.FIELD_COLOR, new String[] {FieldNames.FIELD_NAME});
		
		q.planField(OlioFieldNames.FIELD_STATISTICS, new String[] {
			OlioFieldNames.FIELD_ATHLETICISM,
			OlioFieldNames.FIELD_CHARISMA,
			OlioFieldNames.FIELD_AGILITY,
			OlioFieldNames.FIELD_SPEED,
			OlioFieldNames.FIELD_MENTAL_STRENGTH,
			OlioFieldNames.FIELD_CREATIVITY,
			OlioFieldNames.FIELD_SPIRITUALITY,
			OlioFieldNames.FIELD_INTELLIGENCE,
			OlioFieldNames.FIELD_MAGIC,
			OlioFieldNames.FIELD_PHYSICAL_STRENGTH,
			OlioFieldNames.FIELD_WISDOM,
			"wit",
			"beauty",
			"charm"
		}, false);
		
		q.planField(FieldNames.FIELD_PERSONALITY, new String[] {
			OlioFieldNames.FIELD_SLOAN_KEY,
			OlioFieldNames.FIELD_SLOAN_CARDINAL,
			OlioFieldNames.FIELD_MBTI_KEY,
			OlioFieldNames.FIELD_DARK_TETRAD_KEY,
			OlioFieldNames.FIELD_AGREEABLENESS,
			OlioFieldNames.FIELD_CONSCIENTIOUSNESS,
			OlioFieldNames.FIELD_EXTRAVERSION,
			OlioFieldNames.FIELD_MACHIAVELLIANISM,
			OlioFieldNames.FIELD_OPENNESS,
			OlioFieldNames.FIELD_PSYCHOPATHY
		}, false);
		
	
		return q;
	}
	
	public static String getAutoOutfit(BaseRecord promptConfig, BaseRecord character, String model, String setting) {

		String outfit = ((List<String>)promptConfig.get("outfit")).stream().collect(Collectors.joining(System.lineSeparator()));
		String userOutfit = ((List<String>)promptConfig.get("userOutfit")).stream().collect(Collectors.joining(System.lineSeparator()));
		String assistantOutfit = ((List<String>)promptConfig.get("assistantOutfit")).stream().collect(Collectors.joining(System.lineSeparator()));
				
		if(outfit == null || outfit.length() == 0) {
			logger.warn("Outfit prompt is not defined");
			return null;
		}
		if(userOutfit == null || userOutfit.length() == 0) {
			userOutfit = "A 32 year old woman on her wedding day, somewhere in the MidWest, US, circa 1995.";
		}
		if(assistantOutfit == null || assistantOutfit.length() == 0) {
			assistantOutfit = "clothing:wedding dress:6:f:torso+hip+leg,clothing:bra:4:f:torso,clothing:high heels:6:f:foot,clothing:pantyhose:5:f:hip+leg,clothing:panties:4:f:hip,jewelry:piercing:7:f:ear";
		}
		
		String ujobDesc = "";
		List<String> utrades = character.get(OlioFieldNames.FIELD_TRADES);
		if(utrades.size() > 0) {
			ujobDesc =" " + utrades.get(0).toLowerCase();
		}
		String prompt = "A " + character.get(FieldNames.FIELD_AGE) + " year-old " + NarrativeUtil.getRaceDescription(character.get(OlioFieldNames.FIELD_RACE), NarrativeUtil.getRaceLabel(character)) + " " + character.get(FieldNames.FIELD_GENDER) + ujobDesc + ". Setting: " + setting;
	
		OpenAIRequest req = new OpenAIRequest();

		/*
		OllamaOptions opts = Chat.getChatOptions();
		opts.setTemperature(0.4);
		opts.setTopK(25);
		opts.setTopP(0.9);
		opts.setRepeatPenalty(1.18);
		*/
		// req.setOptions(opts);
		req.setModel(model);
		req.setStream(false);
		
		// req.setSystem(outfit);
		
		Chat c = new Chat();
		c.newMessage(req, userOutfit);
		c.newMessage(req, assistantOutfit, Chat.assistantRole);
		c.newMessage(req, prompt);
		// logger.info(JSONUtil.exportObject(req));
		OpenAIResponse rep = c.chat(req);
		String gender = character.get(FieldNames.FIELD_GENDER);
		if(rep != null && rep.getMessage() != null) {
			return Arrays.asList(
				rep.getMessage().getContent().split(",")
			)
			.stream().filter(s -> s.startsWith("clothing") || s.startsWith("jewelry"))
			.map(s -> {
				String os = s;
				if(gender.equals("female")) {
					os = s.replaceAll(":m:", ":f:");
				}
				else if(gender.equals("male")) {
					os = s.replaceAll(":f:", ":m:");
				}
				return os;

			})
			.collect(Collectors.joining(",")
			);
			
		}
		return null;
		
	}
	
	public static void applyTags(BaseRecord user, BaseRecord chatConfig, BaseRecord session) {
		BaseRecord userChar = chatConfig.get("userCharacter");
		BaseRecord systemChar = chatConfig.get("systemCharacter");
		
		if(userChar != null) {
			DocumentUtil.applyTag(user, userChar.get(FieldNames.FIELD_NAME), userChar.getSchema(), userChar, true);
			if(session != null) {
				DocumentUtil.applyTag(user, userChar.get(FieldNames.FIELD_NAME), userChar.getSchema(), session, true);
			}
		}
		
		if(systemChar != null) {
			DocumentUtil.applyTag(user, systemChar.get(FieldNames.FIELD_NAME), systemChar.getSchema(), systemChar, true);
			if(session != null) {
				DocumentUtil.applyTag(user, systemChar.get(FieldNames.FIELD_NAME), systemChar.getSchema(), session, true);
			}
		}
	}

	public static String getFilteredCitationText(OpenAIRequest req, BaseRecord storeChunk, String type) {
		String cit = getCitationText(storeChunk, type, true);
		if(cit == null) {
			logger.warn("Citation is null");
			return null;
		}
		/// Deduplicate by checking if the raw content already appears in any existing message
		String rawContent = getCitationText(storeChunk, type, false);
		if(rawContent != null) {
			rawContent = rawContent.trim();
			final String checkContent = rawContent;
			List<OpenAIMessage> msgs = req.getMessages().stream().filter(m -> {
				return m.getContent() != null && m.getContent().contains(checkContent);
			}).collect(Collectors.toList());
			if(msgs.size() > 0) {
				return null;
			}
		}
		return cit;
	}
	/// Chat timeline (2026-12-28): olio.llm.chatRequest inherits common.dateTime, so createdDate is when the chat
	/// began (DateTimeFactory, on create) and modifiedDate is stamped here after every saved reply. Chats created
	/// before the column existed read the time the column was added (Postgres fills a new timestamp column with
	/// now()), not their real start.
	/// Returns {createdDate, modifiedDate} (either may be null), or null when the chat request is not readable.
	public static java.util.Date[] getChatTimeline(BaseRecord user, String chatRequestObjectId) {
		if(user == null || chatRequestObjectId == null) return null;
		try {
			Query q = QueryUtil.createQuery(OlioModelNames.MODEL_CHAT_REQUEST, FieldNames.FIELD_OBJECT_ID, chatRequestObjectId);
			q.field(FieldNames.FIELD_ORGANIZATION_ID, user.get(FieldNames.FIELD_ORGANIZATION_ID));
			q.setRequest(new String[] {FieldNames.FIELD_ID, FieldNames.FIELD_OBJECT_ID, FieldNames.FIELD_GROUP_ID, FieldNames.FIELD_CREATED_DATE, FieldNames.FIELD_MODIFIED_DATE});
			q.setCache(false);
			BaseRecord rec = IOSystem.getActiveContext().getAccessPoint().find(user, q);
			if(rec == null) return null;
			return new java.util.Date[] {rec.get(FieldNames.FIELD_CREATED_DATE), rec.get(FieldNames.FIELD_MODIFIED_DATE)};
		}
		catch(Exception e) {
			logger.warn("Could not read the chat timeline for " + chatRequestObjectId + ": " + e.getMessage());
			return null;
		}
	}

	/// Stamp the chat request's modifiedDate with "now" (the last reply). A PATCH of identity + modifiedDate, as the
	/// user through AccessPoint, so a viewer who may not update the chat simply does not stamp it. Returns whether
	/// it was written; never throws.
	public static boolean touchChatRequest(BaseRecord user, String chatRequestObjectId) {
		if(user == null || chatRequestObjectId == null) return false;
		try {
			Query q = QueryUtil.createQuery(OlioModelNames.MODEL_CHAT_REQUEST, FieldNames.FIELD_OBJECT_ID, chatRequestObjectId);
			q.field(FieldNames.FIELD_ORGANIZATION_ID, user.get(FieldNames.FIELD_ORGANIZATION_ID));
			q.setRequest(new String[] {FieldNames.FIELD_ID, FieldNames.FIELD_OBJECT_ID, FieldNames.FIELD_GROUP_ID});
			q.setCache(false);
			BaseRecord rec = IOSystem.getActiveContext().getAccessPoint().find(user, q);
			if(rec == null) return false;
			BaseRecord patch = RecordFactory.newInstance(OlioModelNames.MODEL_CHAT_REQUEST, new String[] {FieldNames.FIELD_ID, FieldNames.FIELD_OBJECT_ID, FieldNames.FIELD_MODIFIED_DATE});
			patch.set(FieldNames.FIELD_ID, rec.get(FieldNames.FIELD_ID));
			patch.set(FieldNames.FIELD_OBJECT_ID, rec.get(FieldNames.FIELD_OBJECT_ID));
			patch.set(FieldNames.FIELD_MODIFIED_DATE, java.util.Date.from(ChatClock.now()));
			boolean ok = IOSystem.getActiveContext().getAccessPoint().update(user, patch) != null;
			if(!ok) logger.warn("Could not stamp the last reply time on chat " + chatRequestObjectId);
			return ok;
		}
		catch(Exception e) {
			logger.warn("Could not stamp the last reply time on chat " + chatRequestObjectId + ": " + e.getMessage());
			return false;
		}
	}

	/// One document's citations, in the order a reader needs them (2026-12-28): its summary chunks; then, when it
	/// has a PageIndex, the reading map (outline in story order with short section summaries, sized from num_ctx);
	/// then the retrieved passages sorted into story order, each carrying a `position` label. Every block goes
	/// through the same "already in the conversation" dedup as before, so an unchanged outline is sent once.
	static void appendDocumentCitations(OpenAIRequest req, List<String> dataCit, BaseRecord doc, List<BaseRecord> summaryChunks,
			List<BaseRecord> tree, List<BaseRecord> passages, int numCtx) {
		for(BaseRecord s : summaryChunks) {
			String txt = getFilteredCitationText(req, s, "chunk");
			if(txt != null) dataCit.add(txt);
		}
		if(tree != null && !tree.isEmpty()) {
			String block = readingMapCitation(doc, tree, numCtx);
			if(block != null && !inConversation(req, block)) {
				logger.info("Adding PageIndex reading map for " + doc.getSchema() + " (" + block.length() + " chars, budget "
					+ DocumentReadingMap.outlineBudget(numCtx) + ")");
				dataCit.add(block);
			}
		}
		List<DocumentReadingMap.Placed> placed = DocumentReadingMap.inReadingOrder(passages, tree);
		for(DocumentReadingMap.Placed p : placed) {
			String txt = getFilteredCitationText(req, p.record, "chunk", p.label);
			if(txt != null) dataCit.add(txt);
		}
	}

	/// The outline as an MCP resource: {about, sections: [one line per section, indented by depth]}. null when the
	/// tree has no sections.
	static String readingMapCitation(BaseRecord doc, List<BaseRecord> tree, int numCtx) {
		String name = doc.hasField(FieldNames.FIELD_NAME) ? doc.get(FieldNames.FIELD_NAME) : null;
		String outline = DocumentReadingMap.outline(name, tree, DocumentReadingMap.outlineBudget(numCtx));
		if(outline.isEmpty()) return null;
		String[] lines = outline.split("\n");
		Map<String, Object> data = new HashMap<>();
		data.put("about", lines[0]);
		data.put("sections", new ArrayList<>(Arrays.asList(lines).subList(1, lines.length)));
		data.put("referenceType", doc.getSchema());
		String uri = Am7Uri.toUri(doc);
		if(uri == null) uri = "am7://default/" + doc.getSchema() + "/" + doc.get(FieldNames.FIELD_OBJECT_ID);
		McpContextBuilder builder = new McpContextBuilder();
		builder.addResource(uri + "/pageIndex/outline", "urn:am7:pageindex:outline", data, true);
		return builder.build();
	}

	private static boolean inConversation(OpenAIRequest req, String block) {
		return req.getMessages().stream().anyMatch(m -> m.getContent() != null && m.getContent().contains(block));
	}

	/// As getFilteredCitationText(req, chunk, type), with the passage's place in its document (DocumentReadingMap).
	public static String getFilteredCitationText(OpenAIRequest req, BaseRecord storeChunk, String type, String position) {
		String cit = getFilteredCitationText(req, storeChunk, type);
		if(cit == null || position == null) return cit;
		/// Re-render with the position rather than re-parse: same dedup outcome, one more field in the data map.
		return getCitationText(storeChunk, type, true, position);
	}

	public static String getCitationText(BaseRecord storeChunk, String type, boolean includeMeta) {
		return getCitationText(storeChunk, type, includeMeta, null);
	}

	public static String getCitationText(BaseRecord storeChunk, String type, boolean includeMeta, String position) {
		BaseRecord chunk = storeChunk;
		String cnt = storeChunk.get("content");
		if(cnt == null || cnt.length() == 0) {
			return null;
		}
		String chapterTitle = "";
		int chapter = 0;
		if(storeChunk.inherits(ModelNames.MODEL_VECTOR_MODEL_STORE)) {
			if(cnt.startsWith("{")) {
				chunk = RecordFactory.importRecord(ModelNames.MODEL_VECTOR_CHUNK, cnt);
				cnt = chunk.get("content");
				chapterTitle = chunk.get("chapterTitle");
				chapter = chunk.get("chapter");
				if(chapterTitle == null) chapterTitle = "";
			}
		}
		String name = "";
		if(storeChunk.hasField(FieldNames.FIELD_NAME)) {
			name = chunk.get(FieldNames.FIELD_NAME);
		}
		if(!includeMeta) {
			return cnt + System.lineSeparator();
		}
		String uri = Am7Uri.toUri(storeChunk);
		if(uri == null) {
			uri = "am7://default/vector/citations/chunk/" + storeChunk.get(FieldNames.FIELD_ID);
		}
		else {
			uri = uri + "/citations/chunk/" + chunk.get("chunk");
		}
		/// Guard with hasField (top-level, no embedded path) before touching vectorReference[.id]: this method
		/// is now also called with data.pageIndexNode chunks (PageIndex chat-RAG citations), which don't
		/// inherit data.vectorModelStore and have no vectorReference field at all. An unguarded embedded get()
		/// on a field absent from the schema logs an error + stack trace (BaseRecord.getEmbedded), not just null.
		String refType = storeChunk.hasField(FieldNames.FIELD_VECTOR_REFERENCE_TYPE) ? storeChunk.get(FieldNames.FIELD_VECTOR_REFERENCE_TYPE) : null;
		long refId = 0L;
		if(storeChunk.hasField(FieldNames.FIELD_VECTOR_REFERENCE)) {
			Long refIdObj = storeChunk.get(FieldNames.FIELD_VECTOR_REFERENCE + "." + FieldNames.FIELD_ID);
			refId = refIdObj != null ? refIdObj : 0L;
		}
		Map<String, Object> data = new HashMap<>();
		data.put("content", cnt);
		data.put("chunk", chunk.get("chunk"));
		data.put("type", type);
		data.put("chapter", chapter);
		data.put("chapterTitle", chapterTitle);
		data.put("name", name);
		data.put("referenceType", refType != null ? refType : "");
		data.put("referenceId", refId);
		/// Where the passage sits in its document ("§2.3 Stage 2: Anger · about 27% of the way through").
		if(position != null) data.put("position", position);
		McpContextBuilder builder = new McpContextBuilder();
		builder.addResource(uri, "urn:am7:vector:search-result", data, true);
		return builder.build();
	}
	
	private static String notePath = "~/Notes/Summaries";
	private static String summarySuffix = " - Summary";
	public static String getSummaryName(BaseRecord ref) {
		String name = ref.getSchema();
		if(ref.hasField(FieldNames.FIELD_NAME)) {
			name = ref.getSchema() + " " + ref.get(FieldNames.FIELD_NAME);
		}
		else if(ref.hasField(FieldNames.FIELD_URN)) {
			name = ref.getSchema() + " " + ref.get(FieldNames.FIELD_URN);
		}
		else if(ref.hasField(FieldNames.FIELD_OBJECT_ID)) {
			name = ref.getSchema() + " " + ref.get(FieldNames.FIELD_OBJECT_ID);
		}
		return name;
	}
	
	public static BaseRecord getSummary(BaseRecord user, BaseRecord ref) {

		String name = getSummaryName(ref) + summarySuffix;
		return DocumentUtil.getNote(user, name, notePath);

	}

	public static BaseRecord createSummary(BaseRecord user, BaseRecord chatConfig, BaseRecord promptConfig, BaseRecord ref, boolean recreate) {
		return createSummary(user, chatConfig, null, promptConfig, ref, ChunkEnumType.WORD, 500, recreate, false, null);
	}

	public static BaseRecord createSummary(BaseRecord user, BaseRecord chatConfig, BaseRecord promptConfig, BaseRecord ref, boolean recreate, SummarizeProgress progress) {
		return createSummary(user, chatConfig, null, promptConfig, ref, ChunkEnumType.WORD, 500, recreate, false, progress);
	}

	public static BaseRecord createSummary(BaseRecord user, BaseRecord chatConfig, BaseRecord promptTemplate, BaseRecord promptConfig, BaseRecord ref, boolean recreate, SummarizeProgress progress) {
		return createSummary(user, chatConfig, promptTemplate, promptConfig, ref, ChunkEnumType.WORD, 500, recreate, false, progress);
	}

	public static BaseRecord createSummary(BaseRecord user, BaseRecord chatConfig, BaseRecord promptConfig, BaseRecord ref, ChunkEnumType chunkType, int chunkCount, boolean recreate, boolean remote) {
		return createSummary(user, chatConfig, null, promptConfig, ref, chunkType, chunkCount, recreate, remote, null);
	}

	public static BaseRecord createSummary(BaseRecord user, BaseRecord chatConfig, BaseRecord promptTemplate, BaseRecord promptConfig, BaseRecord ref, ChunkEnumType chunkType, int chunkCount, boolean recreate, boolean remote, SummarizeProgress progress) {
		return createSummary(user, chatConfig, promptTemplate, promptConfig, ref, chunkType, chunkCount, recreate, recreate, remote, progress);
	}

	/// Resolve the chat config a document summary runs against: the named config (own group first, then
	/// /Library — ChatUtil.resolveConfig), or the library summary default ("contentAnalysis") when no name is
	/// given. Returns the full record (connection populated, as autoSummarize does), or null when nothing
	/// resolves. resolveSummarizePrompts still layers the library contentAnalysis params and the "summary"
	/// template over it and takes only connection/model from this config — the same summarizer chat attach runs.
	public static BaseRecord resolveSummaryChatConfig(BaseRecord user, String chatConfigName) {
		String name = (chatConfigName == null || chatConfigName.isBlank()) ? SUMMARY_CHAT_CONFIG_NAME : chatConfigName.trim();
		BaseRecord cfg = resolveConfig(user, OlioModelNames.MODEL_CHAT_CONFIG, name, null);
		return cfg == null ? null : OlioUtil.getFullRecord(cfg);
	}

	/// Explicit (re)summarization of a document from the object/list "Embeddings, PageIndex & Summary" dialog
	/// (2026-12-28). Always replaces the summary, but REUSES the document's existing vector store (building one
	/// only if there is none) — rebuilding embeddings is a separate, explicit step in that dialog, so a
	/// summary-only run never wipes the store chat retrieval is reading from.
	public static BaseRecord summarizeDocument(BaseRecord user, BaseRecord chatConfig, BaseRecord ref, ChunkEnumType chunkType, int chunkCount, SummarizeProgress progress) {
		return createSummary(user, chatConfig, null, null, ref, chunkType, chunkCount, true, false, false, progress);
	}

	/// @param recreate     replace an existing summary (the old notes are deleted only once a new summary has
	///                     been composed, so a failed or stopped run keeps the previous summary)
	/// @param rebuildStore replace the reference's vector store before composing; when false an existing store is
	///                     reused (and any previous summary-reference chunks in it are replaced, not duplicated)
	public static BaseRecord createSummary(BaseRecord user, BaseRecord chatConfig, BaseRecord promptTemplate, BaseRecord promptConfig, BaseRecord ref, ChunkEnumType chunkType, int chunkCount, boolean recreate, boolean rebuildStore, boolean remote, SummarizeProgress progress) {
		/// BACKSTOP, deliberately the very first statement: a summary builds a vector store and then calls the LLM.
		/// With either switch off it must refuse BEFORE the recreate delete, the vector build and the
		/// "[summary-pending]" placeholder below - a placeholder written here would stop auto-summarize from ever
		/// retrying. The entry points (/summarize/retry, VectorService.summarize, autoSummarize's quiet check)
		/// refuse or skip earlier; this only catches races and other callers.
		ServerConfigUtil.requireEnabled(ServerConfigUtil.SERVER_EMBEDDING);
		requireLlmEnabled(user, chatConfig);
		if (progress == null) progress = new SummarizeProgress();
		logger.info("Creating summary ...");
		String name = getSummaryName(ref);
		String setName = name + " - Summary Set";
		String summName = name + summarySuffix;
		// ref.get(FieldNames.FIELD_GROUP_PATH)
		BaseRecord summSet = DocumentUtil.getNote(user, setName, notePath);
		BaseRecord summFin = DocumentUtil.getNote(user, summName, notePath);
		if(summSet != null && !recreate) {
			logger.info("Summary set already exists for '" + name + "' — returning existing (use recreate=true to force)");
			return summSet;
		}
		if(summFin != null && !recreate) {
			return summFin;
		}
		/// recreate: the old notes (summSet / summFin) are deleted further down, only once a replacement has been
		/// composed. Deleting them here (as this did until 2026-12-28) meant a stopped or failed re-summarize left
		/// the document with no summary at all, or with a "[summary-pending]" placeholder in place of a good one.

		VectorUtil vu = IOSystem.getActiveContext().getVectorUtil();
		/// Reuse the reference's existing vector store unless rebuildStore was asked for. createVectorStore REPLACES
		/// an existing store (delete + re-embed), so calling it unconditionally here wiped the embeddings of every
		/// document the first time it was summarized — including right after a chat attach had confirmed they
		/// existed — and any chat retrieving citations from that document during the rebuild found nothing
		/// (2026-12-23, quick chat "What's this story about?" refused while the store was being replaced).
		/// composeSummary reads its chunks from the store, so an existing store is all it needs.
		int existingChunks = vu.countVectorStore(ref);
		boolean storeReused = existingChunks > 0 && !rebuildStore;
		if(storeReused) {
			logger.info("Reusing existing vector store for " + name + " (" + existingChunks + " chunks)");
		}
		else {
			logger.info("Vectorizing reference ...");
			progress.setPhase("vectorize");
			try {
				List<BaseRecord> chunks = vu.createVectorStore(ref, chunkType, chunkCount);
				if(chunks.size() == 0) {
					logger.warn("Failed to create summary vector store");
				}
				else {
					IOSystem.getActiveContext().getWriter().write(chunks.toArray(new BaseRecord[0]));
				}
			}
			catch (FieldException | WriterException e) {
				logger.error(e);
				e.printStackTrace();
			}
		}
		if (progress.isCancelled()) {
			logger.info("Summarization cancelled after vectorize phase");
			progress.setPhase("cancelled");
			return null;
		}
		logger.info("Composing summary...");

		List<String> summaries = composeSummary(user, chatConfig, promptTemplate, promptConfig, ref, remote, progress);
		/// A cancelled run returns whatever chunk summaries finished so far (map) and skips reduce. Persisting
		/// those would store a partial "summary" that getSummary() then treats as complete, so nothing is saved.
		if (progress.isCancelled()) {
			logger.info("Summarization cancelled during compose for '" + name + "' — nothing saved (" + summaries.size() + " partial chunk summaries discarded)");
			progress.setPhase("cancelled");
			return null;
		}
		if(summaries.size() == 0) {
			if(summFin != null) {
				/// recreate with an existing summary: keep it rather than replacing it with a placeholder.
				logger.error("composeSummary returned empty — keeping the existing summary for '" + name + "'");
				return null;
			}
			logger.error("composeSummary returned empty — saving placeholder to prevent infinite retry");
			/// Save a placeholder note so getSummary() returns non-null and autoSummarize does not re-trigger.
			/// A future createSummary(..., recreate=true) call will replace this placeholder.
			summFin = DocumentUtil.getCreateNote(user, summName, notePath, "[summary-pending] Summarization failed or timed out for " + name);
			return summFin;
		}

		/// A replacement exists: now drop the previous notes (getCreateNote would otherwise return them unchanged).
		if(summSet != null) {
			IOSystem.getActiveContext().getAccessPoint().delete(user, summSet);
		}
		if(summFin != null) {
			IOSystem.getActiveContext().getAccessPoint().delete(user, summFin);
		}

		summSet = DocumentUtil.getCreateNote(user, setName, notePath, summaries.stream().collect(Collectors.joining(System.lineSeparator())));
		String lastSumm = "Summary of " + name + System.lineSeparator() + summaries.get(summaries.size() - 1);
		summFin = DocumentUtil.getCreateNote(user, summName, notePath, lastSumm);
		DocumentUtil.applyTag(user, "Summary", summFin.getSchema(), summFin, true);
		
		
		logger.info("Vectorizing summary...");
		progress.setPhase("vectorize-summary");
		try {
			List<BaseRecord> chunks = vu.createVectorStore(summSet, chunkType, chunkCount);
			if(chunks.size() == 0) {
				logger.warn("Failed to create summary set vector store");
			}
			else {
				IOSystem.getActiveContext().getWriter().write(chunks.toArray(new BaseRecord[0]));
			}
			
			chunks = vu.createVectorStore(summFin, chunkType, chunkCount);
			if(chunks.size() == 0) {
				logger.warn("Failed to create summary vector store");
			}
			else {
				IOSystem.getActiveContext().getWriter().write(chunks.toArray(new BaseRecord[0]));
			}

			
			/// Vectorize the last summary and associate with the reference. That APPENDS to the reference's store,
			/// so when the store was reused, first remove the previous summary's chunks or they accumulate.
			if(storeReused) {
				int removed = deleteSummaryReferenceChunks(ref, "Summary of " + name);
				if(removed > 0) logger.info("Removed " + removed + " previous summary chunk(s) from the vector store of " + name);
			}
			chunks = vu.createVectorStore(ref, lastSumm, chunkType, chunkCount);
			if (chunks.size() == 0) {
				logger.warn("Failed to create summary vector reference store");
			}
			else {
				IOSystem.getActiveContext().getWriter().write(chunks.toArray(new BaseRecord[0]));
			}
			
		} catch (FieldException | WriterException e) {
			logger.error(e);
			e.printStackTrace();
		}
		return summFin;
	}
	
	/// Remove the summary-reference chunks a previous createSummary appended to ref's own vector store
	/// (vu.createVectorStore(ref, lastSumm, …)). They are the one series in that store whose first chunk starts with
	/// "Summary of <name>"; one batch write gives a series consecutive ids, so a series is
	/// [head.id, head.id + chunkCount) with that chunkCount, scoped to ref. Returns the number of rows deleted.
	static int deleteSummaryReferenceChunks(BaseRecord ref, String prefix) {
		int deleted = 0;
		try {
			BaseRecord refId = ref.copyRecord(new String[] {FieldNames.FIELD_ID});
			Query hq = QueryUtil.createQuery(ModelNames.MODEL_VECTOR_MODEL_STORE, FieldNames.FIELD_VECTOR_REFERENCE, refId);
			hq.field(FieldNames.FIELD_VECTOR_REFERENCE_TYPE, ref.getSchema());
			hq.field(FieldNames.FIELD_ORGANIZATION_ID, ref.get(FieldNames.FIELD_ORGANIZATION_ID));
			hq.field(FieldNames.FIELD_CHUNK, 1);
			hq.field(FieldNames.FIELD_CONTENT, ComparatorEnumType.LIKE, prefix + "%");
			hq.setRequest(new String[] {FieldNames.FIELD_ID, FieldNames.FIELD_CHUNK, FieldNames.FIELD_CHUNK_COUNT, FieldNames.FIELD_CONTENT});
			hq.setCache(false);
			BaseRecord[] heads = IOSystem.getActiveContext().getSearch().find(hq).getResults();
			for(BaseRecord head : heads) {
				Object oc = head.get(FieldNames.FIELD_CONTENT);
				/// LIKE treats '_' / '%' in a name as wildcards: confirm the exact prefix here.
				if(oc == null || !oc.toString().startsWith(prefix)) {
					continue;
				}
				long hid = head.get(FieldNames.FIELD_ID);
				int count = head.get(FieldNames.FIELD_CHUNK_COUNT);
				if(count < 1) count = 1;
				Query dq = QueryUtil.createQuery(ModelNames.MODEL_VECTOR_MODEL_STORE, FieldNames.FIELD_VECTOR_REFERENCE, refId);
				dq.field(FieldNames.FIELD_VECTOR_REFERENCE_TYPE, ref.getSchema());
				dq.field(FieldNames.FIELD_ORGANIZATION_ID, ref.get(FieldNames.FIELD_ORGANIZATION_ID));
				dq.field(FieldNames.FIELD_CHUNK_COUNT, count);
				dq.field(FieldNames.FIELD_ID, ComparatorEnumType.GREATER_THAN_OR_EQUALS, hid);
				dq.field(FieldNames.FIELD_ID, ComparatorEnumType.LESS_THAN, hid + count);
				deleted += IOSystem.getActiveContext().getWriter().delete(dq);
			}
			if(deleted > 0) {
				CacheUtil.clearCacheByModel(ModelNames.MODEL_VECTOR_MODEL_STORE);
			}
		}
		catch(Exception e) {
			logger.warn("Could not remove previous summary chunks: " + e.getMessage());
		}
		return deleted;
	}

	public static List<String> composeSummary(BaseRecord user, BaseRecord chatConfig, BaseRecord promptConfig, BaseRecord ref) {
		return composeSummary(user, chatConfig, null, promptConfig, ref, false, null);
	}

	public static List<String> composeSummary(BaseRecord user, BaseRecord chatConfig, BaseRecord promptConfig, BaseRecord ref, boolean remote) {
		return composeSummary(user, chatConfig, null, promptConfig, ref, remote, null);
	}

	public static List<String> composeSummary(BaseRecord user, BaseRecord chatConfig, BaseRecord promptConfig, BaseRecord ref, boolean remote, SummarizeProgress progress) {
		return composeSummary(user, chatConfig, null, promptConfig, ref, remote, progress);
	}

	/// Fallback summarize user command (used if resource file fails to load)
	private static String summarizeUserCommandFallback = "Create a summary for the following using 300 words or less:" + System.lineSeparator();
	private static final String SUMMARIZATION_RESOURCE = "summarization";
	private static final String NO_THINK_DIRECTIVE = "/no_think";
	/// Name of the library prompt template used as default for summarization
	private static final String SUMMARY_TEMPLATE_NAME = "summary";

	/// Resolved summarization config — holds prompts and chatConfig for map and reduce phases.
	/// Resolved once at the start of composeSummary, then passed to map/reduce.
	/// Name of the library chatConfig used for summarization LLM parameters.
	private static final String SUMMARY_CHAT_CONFIG_NAME = DEFAULT_ANALYSIS_CHAT_CONFIG_NAME;

	static class SummarizePrompts {
		String mapSystem;
		String mapUser;
		String reduceSystem;
		String reduceUser;
		/// Resolved chatConfig for summarization — uses library "contentAnalysis" config
		/// with connection settings (serverUrl, model, apiKey) inherited from the session chatConfig.
		BaseRecord chatConfig;
	}

	/// Resolve summarization prompts via a fallback chain:
	/// 1. Named "summary" promptTemplate from /Library/PromptTemplates
	/// 2. Resource file summarization.json (last resort)
	///
	/// NOTE: The session's chat promptTemplate is intentionally NOT used here —
	/// it is for interactive chat (RPG, etc.) and not appropriate for summarization.
	/// When a "pick summarization config" UI is added, it will feed a dedicated parameter.
	static SummarizePrompts resolveSummarizePrompts(BaseRecord user, BaseRecord promptTemplate, BaseRecord chatConfig, BaseRecord promptConfig) {
		SummarizePrompts prompts = new SummarizePrompts();
		logger.info("resolveSummarizePrompts: begin (session promptTemplate=" + (promptTemplate != null ? promptTemplate.get(FieldNames.FIELD_NAME) : "null")
			+ ", session chatConfig=" + (chatConfig != null ? chatConfig.get(FieldNames.FIELD_NAME) : "null") + ")");

		/// Step 1: Try named "summary" promptTemplate from library
		if (user != null) {
			try {
				BaseRecord libTemplate = getLibraryConfig(user, OlioModelNames.MODEL_PROMPT_TEMPLATE, SUMMARY_TEMPLATE_NAME);
				if (libTemplate != null) {
					logger.info("resolveSummarizePrompts: found library template '" + SUMMARY_TEMPLATE_NAME + "' name=" + libTemplate.get(FieldNames.FIELD_NAME) + " oid=" + libTemplate.get(FieldNames.FIELD_OBJECT_ID));
					IOSystem.getActiveContext().getReader().populate(libTemplate);
					String sys = PromptTemplateComposer.composeSystem(libTemplate, null, null);
					String usr = PromptTemplateComposer.composeUser(libTemplate, null, null);
					if (sys != null && !sys.isBlank()) {
						logger.info("resolveSummarizePrompts: using library template '" + SUMMARY_TEMPLATE_NAME + "' (sysPrompt " + sys.length() + " chars, starts: " + sys.substring(0, Math.min(80, sys.length())) + "...)");
						prompts.mapSystem = sys;
						prompts.reduceSystem = sys;
						prompts.mapUser = (usr != null && !usr.isBlank()) ? usr : null;
						prompts.reduceUser = null;
					} else {
						logger.warn("resolveSummarizePrompts: library template '" + SUMMARY_TEMPLATE_NAME + "' composed to null/blank system prompt");
					}
				} else {
					logger.warn("resolveSummarizePrompts: library template '" + SUMMARY_TEMPLATE_NAME + "' not found — library may not be initialized");
				}
			} catch (Exception e) {
				logger.warn("resolveSummarizePrompts: library lookup failed: " + e.getMessage());
			}
		}

		/// Resolve chatConfig: use library "contentAnalysis" for LLM params,
		/// but inherit serverUrl/model/apiKey from session chatConfig.
		prompts.chatConfig = chatConfig;
		if (user != null) {
			try {
				BaseRecord libChatConfig = getLibraryConfig(user, OlioModelNames.MODEL_CHAT_CONFIG, SUMMARY_CHAT_CONFIG_NAME);
				if (libChatConfig != null) {
					logger.info("resolveSummarizePrompts: found library chatConfig '" + SUMMARY_CHAT_CONFIG_NAME + "' name=" + libChatConfig.get(FieldNames.FIELD_NAME));
					IOSystem.getActiveContext().getReader().populate(libChatConfig);
					/// Work on a copy: getLibraryConfig can return the query cache's shared instance, and the settings
					/// below are this call's (the picked config's connection/model/context), not the library's.
					/// (2026-12-28; until then this mutated the fetched record itself.)
					libChatConfig = shallowCopy(libChatConfig);
					/// Copy connection settings from session chatConfig onto the library config.
					/// Connection info (serverUrl/apiKey/requestTimeout) now lives on the connection
					/// sub-record; point the library config at the same already-decrypted connection.
					if (chatConfig != null) {
						try {
							if (chatConfig.get("connection") != null) libChatConfig.set("connection", chatConfig.get("connection"));
							if (chatConfig.get("model") != null) libChatConfig.set("model", chatConfig.get("model"));
							if (chatConfig.get("apiVersion") != null) libChatConfig.set("apiVersion", chatConfig.get("apiVersion"));
							libChatConfig.set("serviceType", chatConfig.get("serviceType"));
							/// The context window travels with the model: a config for a larger-context model carries a
							/// larger num_ctx, and summaryChunkChars sizes the map pieces from it. A config without
							/// chatOptions (or num_ctx 0) keeps the library contentAnalysis value.
							int pickedCtx = numCtx(chatConfig);
							if (pickedCtx > 0) {
								BaseRecord libOpts = libChatConfig.get("chatOptions");
								BaseRecord opts = libOpts != null ? shallowCopy(libOpts) : RecordFactory.newInstance(OlioModelNames.MODEL_CHAT_OPTIONS);
								opts.set("num_ctx", pickedCtx);
								libChatConfig.set("chatOptions", opts);
							}
						} catch (Exception e) {
							logger.warn("resolveSummarizePrompts: failed to copy connection settings: " + e.getMessage());
						}
					}
					logger.info("resolveSummarizePrompts: using library chatConfig '" + SUMMARY_CHAT_CONFIG_NAME + "'");
					prompts.chatConfig = libChatConfig;
				} else {
					logger.warn("resolveSummarizePrompts: library chatConfig '" + SUMMARY_CHAT_CONFIG_NAME + "' not found — using session chatConfig as fallback");
				}
			} catch (Exception e) {
				logger.warn("resolveSummarizePrompts: chatConfig library lookup failed: " + e.getMessage());
			}
		}

		/// Step 2: Fall back to resource file
		if (prompts.mapSystem == null) {
			logger.info("resolveSummarizePrompts: falling back to resource file for prompts");
			String s = PromptResourceUtil.getString(SUMMARIZATION_RESOURCE, "mapSystem");
			prompts.mapSystem = (s != null) ? s : summarizeSystemPromptFallback;
		}
		if (prompts.mapUser == null) {
			String s = PromptResourceUtil.getString(SUMMARIZATION_RESOURCE, "mapUser");
			prompts.mapUser = (s != null) ? s : summarizeUserCommandFallback;
		}
		if (prompts.reduceSystem == null) {
			String s = PromptResourceUtil.getString(SUMMARIZATION_RESOURCE, "reduceSystem");
			prompts.reduceSystem = (s != null) ? s : summarizeSystemPromptFallback;
		}
		if (prompts.reduceUser == null) {
			String s = PromptResourceUtil.getString(SUMMARIZATION_RESOURCE, "reduceUser");
			prompts.reduceUser = (s != null) ? s : reduceCommandFallback;
		}

		logger.info("[DIAG] resolveSummarizePrompts FINAL: mapSystem(" + prompts.mapSystem.length() + ")=" + prompts.mapSystem.substring(0, Math.min(120, prompts.mapSystem.length())) + "...");
		if (prompts.chatConfig != null) {
			BaseRecord diagConn = prompts.chatConfig.get("connection");
			logger.info("[DIAG] resolveSummarizePrompts FINAL chatConfig: name=" + prompts.chatConfig.get(FieldNames.FIELD_NAME)
				+ " serverUrl=" + (diagConn != null ? diagConn.get("serverUrl") : "null")
				+ " model=" + prompts.chatConfig.get("model")
				+ " serviceType=" + prompts.chatConfig.get("serviceType"));
		} else {
			logger.warn("[DIAG] resolveSummarizePrompts FINAL chatConfig: NULL");
		}
		return prompts;
	}

	public static List<String> composeSummary(BaseRecord user, BaseRecord chatConfig, BaseRecord promptTemplate, BaseRecord promptConfig, BaseRecord ref, boolean remote, SummarizeProgress progress) {
		if (progress == null) progress = new SummarizeProgress();
		List<String> summaries = new ArrayList<>();

		try {
			/// Resolve summarization prompts via config chain:
			/// 1. Library "summary" promptTemplate → 2. Resource file (last resort)
			SummarizePrompts prompts = resolveSummarizePrompts(user, promptTemplate, chatConfig, promptConfig);

			/// Step 1: Load chunks, packed to the context window of the config the map calls run on
			int pieceChars = summaryPieceChars(prompts, chatConfig);
			List<String> chunks = loadChunks(user, ref, pieceChars);
			if (chunks.isEmpty()) {
				logger.warn("composeSummary: no chunks found for ref " + ref.getSchema());
				return summaries;
			}
			logger.info("composeSummary: loaded " + chunks.size() + " chunks for map-reduce");

			if (progress.isCancelled()) return summaries;

			/// Step 2: Map phase — parallel batch summarization
			int batchSize = 5;
			/// Read summaryWorkers from chatConfig (0 or unset = use default)
			int summaryWorkers = DEFAULT_SUMMARY_WORKERS;
			if (chatConfig != null) {
				try {
					int cfgWorkers = chatConfig.get("summaryWorkers");
					if (cfgWorkers > 0) summaryWorkers = cfgWorkers;
				} catch (Exception e) { /* field may not exist on legacy configs */ }
			}
			progress.setPhase("map");
			progress.setTotal(chunks.size());
			progress.setCurrent(0);
			summaries = mapSummarize(user, chatConfig, promptConfig, chunks, remote, batchSize, summaryWorkers, progress, prompts);
			logger.info("composeSummary: map phase produced " + summaries.size() + " summaries");

			if (progress.isCancelled()) return summaries;

			/// Step 3: Reduce phase — hierarchical merge until single summary
			if (summaries.size() > 1) {
				progress.setPhase("reduce");
				progress.setTotal(summaries.size());
				progress.setCurrent(0);
				summaries = reduceSummaries(user, chatConfig, promptConfig, summaries, remote, batchSize, summaryWorkers, progress, prompts);
				logger.info("composeSummary: reduce phase completed with " + summaries.size() + " final summaries");
			}
		}
		catch(Exception e) {
			logger.error(e);
		}
		// Map phase (many concurrent per-chunk LLM calls) and reduce phase (hierarchical merge,
		// more LLM calls) are both fully done at this point — flush once here rather than after
		// each chunk/merge, which would just force an immediate reload for the next one.
		OllamaModelUtil.unloadAll();
		return summaries;
	}

	/// Map-piece sizing for summarization (2026-12-28). Until then a piece was flushed as soon as it held 300 characters,
	/// so each map call got roughly one embedding chunk whatever the model (4000 characters was only a ceiling), and a
	/// 32K- or 64K-context model made as many calls as an 8K one. Now packPieces fills each piece with whole chunks up to
	/// a size that scales with the context window of the config the summary runs on (num_ctx): the share of the window
	/// that 4000 characters is of 8192 tokens. It is capped so the system prompt, the piece and the answer (max_tokens,
	/// at most half the window) always fit, and floored at SUMMARY_MIN_CHARS.
	static final int SUMMARY_BASE_CHARS = 4000;
	static final int SUMMARY_BASE_CTX = 8192;
	static final int SUMMARY_MIN_CHARS = 1000;
	static final double SUMMARY_CHARS_PER_TOKEN = 3.5;
	static final int SUMMARY_DEFAULT_MAX_TOKENS = 4096;

	/// Map piece size for a resolved summarization: sized to the config the map calls actually run on.
	static int summaryPieceChars(SummarizePrompts prompts, BaseRecord chatConfig) {
		BaseRecord sizingConfig = prompts.chatConfig != null ? prompts.chatConfig : chatConfig;
		int ctx = numCtx(sizingConfig);
		int pieceChars = summaryChunkChars(ctx, prompts.mapSystem != null ? prompts.mapSystem.length() : 0, chatOptionInt(sizingConfig, "max_tokens"));
		logger.info("composeSummary: map piece size " + pieceChars + " chars (num_ctx=" + (ctx > 0 ? ctx : "unset") + ")");
		return pieceChars;
	}

	/// Pure: the largest map piece, in characters, for a context window. numCtx <= 0 (unknown) = the old fixed size.
	static int summaryChunkChars(int numCtx, int promptChars, int maxTokens) {
		if (numCtx <= 0) {
			return SUMMARY_BASE_CHARS;
		}
		long proportional = (long) SUMMARY_BASE_CHARS * numCtx / SUMMARY_BASE_CTX;
		int reserve = Math.min(maxTokens > 0 ? maxTokens : SUMMARY_DEFAULT_MAX_TOKENS, numCtx / 2);
		int promptTokens = (int) Math.ceil(Math.max(0, promptChars) / SUMMARY_CHARS_PER_TOKEN);
		/// 10% headroom: characters-per-token is an estimate, and Ollama silently truncates past num_ctx.
		long fit = (long) ((numCtx - promptTokens - reserve) * SUMMARY_CHARS_PER_TOKEN * 0.9);
		return (int) Math.max(SUMMARY_MIN_CHARS, Math.min(proportional, fit));
	}

	/// num_ctx of a chat config's chatOptions, or 0 when it has none.
	static int numCtx(BaseRecord chatConfig) {
		return chatOptionInt(chatConfig, "num_ctx");
	}

	static int chatOptionInt(BaseRecord chatConfig, String name) {
		try {
			BaseRecord opts = chatConfig != null && chatConfig.hasField("chatOptions") ? chatConfig.get("chatOptions") : null;
			if (opts == null || !opts.hasField(name)) return 0;
			Object v = opts.get(name);
			return (v instanceof Number) ? ((Number) v).intValue() : 0;
		} catch (Exception e) {
			return 0;
		}
	}

	/// A copy carrying the same field values (nested records shared): for per-call settings on a record that may be
	/// the query cache's shared instance.
	private static BaseRecord shallowCopy(BaseRecord rec) {
		String[] names = rec.getFields().stream().map(FieldType::getName).toArray(String[]::new);
		return rec.copyRecord(names);
	}

	/// Load vector store chunks for a reference record, packed into map pieces of at most maxLength characters.
	private static List<String> loadChunks(BaseRecord user, BaseRecord ref, int maxLength) {
		List<String> chunks = new ArrayList<>();
		try {
			VectorUtil vu = IOSystem.getActiveContext().getVectorUtil();
			Query q = QueryUtil.createQuery(ModelNames.MODEL_VECTOR_MODEL_STORE, FieldNames.FIELD_VECTOR_REFERENCE, ref.copyRecord(new String[] {FieldNames.FIELD_ID}));
			q.field(FieldNames.FIELD_VECTOR_REFERENCE_TYPE, ref.getSchema());
			q.setRequest(new String[] {FieldNames.FIELD_ID, FieldNames.FIELD_VECTOR_REFERENCE, FieldNames.FIELD_VECTOR_REFERENCE_TYPE, FieldNames.FIELD_CHUNK, FieldNames.FIELD_CHUNK_COUNT, FieldNames.FIELD_CONTENT});
			q.setValue(FieldNames.FIELD_SORT_FIELD, FieldNames.FIELD_CHUNK);
			List<BaseRecord> store = new ArrayList<>(Arrays.asList(IOSystem.getActiveContext().getSearch().find(q).getResults()));

			Set<Long> chatIds = new HashSet<>();
			if (ref.getSchema().equals(OlioModelNames.MODEL_CHAR_PERSON)) {
				BaseRecord tag = DocumentUtil.getCreateTag(user, ref.get(FieldNames.FIELD_NAME), ref.getSchema());
				List<BaseRecord> chats = vu.findByTag(VectorUtil.getOrganizationId(user), OlioModelNames.MODEL_VECTOR_CHAT_HISTORY, new BaseRecord[] {tag});
				chatIds = chats.stream().map(c -> (long)c.get(FieldNames.FIELD_ID)).collect(Collectors.toSet());
				store.addAll(chats);
			}

			List<String> texts = new ArrayList<>();
			for (BaseRecord v : store) {
				long id = v.get(FieldNames.FIELD_ID);
				String cit = getCitationText(v, "chunk", false);
				if (cit != null && cit.length() > 0) {
					if (chatIds.contains(id)) {
						cit = "<chat>" + System.lineSeparator() + cit + System.lineSeparator() + "</chat>";
					}
					texts.add(cit);
				}
			}
			chunks.addAll(packPieces(texts, maxLength));
		} catch (Exception e) {
			logger.error("loadChunks: " + e.getMessage());
		}
		return chunks;
	}

	/// Pack ordered chunk texts into map pieces: each piece takes whole chunks while it stays within maxLength.
	/// A single chunk longer than maxLength becomes its own piece (chunks are never split).
	static List<String> packPieces(List<String> texts, int maxLength) {
		List<String> pieces = new ArrayList<>();
		StringBuilder buf = new StringBuilder();
		String sep = System.lineSeparator();
		for (String t : texts) {
			if (t == null || t.isEmpty()) continue;
			if (buf.length() > 0 && buf.length() + t.length() + sep.length() > maxLength) {
				pieces.add(buf.toString());
				buf = new StringBuilder();
			}
			buf.append(t).append(sep);
		}
		if (buf.length() > 0) pieces.add(buf.toString());
		return pieces;
	}

	/// Default number of concurrent LLM calls for summarization.
	/// Ollama typically processes requests sequentially on a single GPU,
	/// so more than 2 concurrent calls causes queue-induced timeouts.
	/// Configurable per chatConfig via the summaryWorkers field.
	private static final int DEFAULT_SUMMARY_WORKERS = 2;

	/// Map phase: parallel batch summarization of content chunks.
	/// Each chunk runs in its own thread with its own Chat instance (Chat is not thread-safe).
	/// Concurrency is limited by maxConcurrent to avoid overwhelming the LLM server.
	private static List<String> mapSummarize(BaseRecord user, BaseRecord chatConfig, BaseRecord promptConfig, List<String> chunks, boolean remote, int batchSize, int maxConcurrent, SummarizeProgress progress, SummarizePrompts prompts) {
		List<String> summaries = new ArrayList<>();
		BaseRecord effectiveChatConfig = prompts.chatConfig != null ? prompts.chatConfig : chatConfig;
		if (effectiveChatConfig == null) {
			/// Fallback to local embedding if no chat config
			EmbeddingUtil eu = IOSystem.getActiveContext().getVectorUtil().getEmbedUtil();
			for (int i = 0; i < chunks.size(); i++) {
				if (progress.isCancelled()) break;
				String summ = eu.getSummary(chunks.get(i));
				if (summ != null && !summ.isEmpty()) {
					summaries.add(wrapChunkSummary(i + 1, summ));
				}
				progress.incrementCurrent();
			}
			return summaries;
		}

		/// Determine per-chunk timeout from resolved chat config
		Chat timeoutProbe = new Chat(user, effectiveChatConfig, null);
		final int perChunkTimeout = timeoutProbe.getRequestTimeout() > 0 ? timeoutProbe.getRequestTimeout() : 120;

		logger.info("mapSummarize: " + chunks.size() + " chunks, maxConcurrent=" + maxConcurrent + ", perChunkTimeout=" + perChunkTimeout + "s, chunk sizes: " + chunks.stream().map(c -> String.valueOf(c.length())).collect(Collectors.joining(", ")));
		logger.info("[DIAG] mapSummarize chatConfig: name=" + (effectiveChatConfig != null ? effectiveChatConfig.get(FieldNames.FIELD_NAME) : "null")
			+ " model=" + (effectiveChatConfig != null ? effectiveChatConfig.get("model") : "null")
			+ " temp=" + (effectiveChatConfig != null && effectiveChatConfig.hasField("chatOptions") ? "check-opts" : "no-opts"));

		/// Semaphore limits concurrent LLM calls to avoid overwhelming the server
		final Semaphore llmSemaphore = new Semaphore(maxConcurrent);

		/// Submit each chunk as its own parallel future — semaphore gates actual LLM execution
		List<CompletableFuture<String>> futures = new ArrayList<>();
		for (int i = 0; i < chunks.size(); i++) {
			final int chunkIdx = i;
			final String chunk = chunks.get(i);
			futures.add(CompletableFuture.supplyAsync(() -> {
				if (progress.isCancelled()) return null;
				try {
					llmSemaphore.acquire();
				} catch (InterruptedException e) {
					Thread.currentThread().interrupt();
					logger.warn("mapSummarize: chunk " + chunkIdx + " interrupted waiting for semaphore");
					return null;
				}
				try {
					if (progress.isCancelled()) return null;
					Chat chat = new Chat(user, effectiveChatConfig, null);
					chat.setDeferRemote(remote);
					String summ = summarizeChunk(chunk, chat, remote, prompts);
					if (summ != null && !summ.isEmpty()) {
						progress.incrementCurrent();
						return wrapChunkSummary(chunkIdx + 1, summ);
					}
				} catch (Exception e) {
					logger.warn("mapSummarize: chunk " + chunkIdx + " failed: " + e.getMessage());
				} finally {
					llmSemaphore.release();
				}
				return null;
			}));
		}

		/// Collect results — each chunk gets the full per-chunk timeout plus semaphore wait time
		int totalTimeout = perChunkTimeout + (chunks.size() / maxConcurrent) * perChunkTimeout;
		for (int i = 0; i < futures.size(); i++) {
			try {
				String result = futures.get(i).get(totalTimeout, TimeUnit.SECONDS);
				if (result != null) {
					summaries.add(result);
				} else {
					logger.warn("mapSummarize: chunk " + i + " returned null summary");
				}
			} catch (Exception e) {
				logger.warn("mapSummarize: chunk " + i + " timed out or failed: " + e.getMessage());
			}
		}
		if (progress.isCancelled()) {
			logger.info("mapSummarize: cancelled — returning " + summaries.size() + " completed summaries");
		}
		return summaries;
	}

	/// Summarize a single chunk of content using a Chat instance.
	/// Uses a lightweight request (no character templates or memory retrieval) to
	/// avoid the overhead and prompt confusion of the full getChatPrompt() pipeline.
	/// Loads system/user prompts from summarization.json resource with hardcoded fallbacks.
	/// Appends /no_think directive to suppress thinking-model token waste.
	private static final String summarizeSystemPromptFallback = "You are a text summarization assistant. Produce concise, accurate summaries.";
	private static String summarizeChunk(String content, Chat chat, boolean remote, SummarizePrompts prompts) {
		logger.info("summarizeChunk: content length=" + content.length());

		chat.setLlmSystemPrompt(prompts.mapSystem);
		String userCmd = prompts.mapUser;

		OpenAIRequest req = chat.newRequest(chat.getModel());
		/// Summarization has no SSE client — always use buffer mode
		req.setStream(false);
		/// Diagnostic: log the actual system prompt being sent to the LLM
		if (req.getMessages() != null && !req.getMessages().isEmpty()) {
			String actualSys = req.getMessages().get(0).getContent();
			logger.info("[DIAG] summarizeChunk system prompt (" + (actualSys != null ? actualSys.length() : 0) + " chars): " + (actualSys != null ? actualSys.substring(0, Math.min(120, actualSys.length())) : "null") + "...");
		}
		String cmd = userCmd + System.lineSeparator() + content + System.lineSeparator() + NO_THINK_DIRECTIVE;
		chat.newMessage(req, cmd, Chat.userRole);

		OpenAIResponse resp = null;
		if (remote) {
			resp = chat.checkRemote(req, null, false);
		} else {
			resp = chat.chat(req);
		}
		if (resp == null || resp.getMessage() == null) {
			logger.warn("summarizeChunk: Content null or blocked. resp=" + (resp != null ? "present" : "null"));
			return null;
		}
		return resp.getMessage().getContent();
	}

	/// Reduce phase: hierarchical merge of summaries until a single summary remains.
	/// Guard: MAX_REDUCE_DEPTH prevents infinite recursion on pathological inputs.
	private static final int MAX_REDUCE_DEPTH = 5;
	private static final String reduceCommandFallback = "Create a summary from the following summaries using 1000 words or less:" + System.lineSeparator();

	private static List<String> reduceSummaries(BaseRecord user, BaseRecord chatConfig, BaseRecord promptConfig, List<String> summaries, boolean remote, int batchSize, int maxConcurrent, SummarizeProgress progress, SummarizePrompts prompts) {
		int depth = 0;
		List<String> current = new ArrayList<>(summaries);

		final String finalReduceSys = prompts.reduceSystem;
		final String finalReduceUser = prompts.reduceUser;

		/// Use resolved chatConfig from prompts (library contentAnalysis) if available
		BaseRecord effectiveChatConfig = prompts.chatConfig != null ? prompts.chatConfig : chatConfig;

		/// Determine per-call timeout from chat config
		Chat timeoutProbe = new Chat(user, effectiveChatConfig, null);
		final int perCallTimeout = timeoutProbe.getRequestTimeout() > 0 ? timeoutProbe.getRequestTimeout() : 120;

		while (current.size() > 1 && depth < MAX_REDUCE_DEPTH) {
			if (progress.isCancelled()) {
				logger.info("reduceSummaries: cancelled at depth " + depth);
				break;
			}
			depth++;
			logger.info("reduceSummaries: depth=" + depth + " reducing " + current.size() + " summaries");

			/// Split into batches, then reduce each batch with concurrency limiting
			List<List<String>> batches = new ArrayList<>();
			for (int i = 0; i < current.size(); i += batchSize) {
				batches.add(current.subList(i, Math.min(i + batchSize, current.size())));
			}
			progress.setTotal(batches.size());
			progress.setCurrent(0);

			final Semaphore llmSemaphore = new Semaphore(maxConcurrent);
			List<CompletableFuture<String>> futures = new ArrayList<>();
			for (int b = 0; b < batches.size(); b++) {
				final List<String> batch = batches.get(b);
				final int batchIdx = b;
				futures.add(CompletableFuture.supplyAsync(() -> {
					if (progress.isCancelled()) return null;
					try {
						llmSemaphore.acquire();
					} catch (InterruptedException e) {
						Thread.currentThread().interrupt();
						return null;
					}
					try {
						if (progress.isCancelled()) return null;
						String merged = batch.stream().collect(Collectors.joining(System.lineSeparator()));
						Chat chat = new Chat(user, effectiveChatConfig, null);
						chat.setDeferRemote(remote);

						chat.setLlmSystemPrompt(finalReduceSys);
						OpenAIRequest req = chat.newRequest(chat.getModel());
						/// Summarization has no SSE client — always use buffer mode
						req.setStream(false);
						/// Diagnostic: log the actual system prompt being sent to the LLM
						if (req.getMessages() != null && !req.getMessages().isEmpty()) {
							String actualSys = req.getMessages().get(0).getContent();
							logger.info("[DIAG] reduceSummaries system prompt (" + (actualSys != null ? actualSys.length() : 0) + " chars): " + (actualSys != null ? actualSys.substring(0, Math.min(120, actualSys.length())) : "null") + "...");
						}
						String cmd = finalReduceUser + System.lineSeparator() + merged + System.lineSeparator() + NO_THINK_DIRECTIVE;
						chat.newMessage(req, cmd, Chat.userRole);

						OpenAIResponse resp = null;
						if (remote) {
							resp = chat.checkRemote(req, null, false);
						} else {
							resp = chat.chat(req);
						}
						if (resp != null && resp.getMessage() != null) {
							progress.incrementCurrent();
							return "<summary>" + System.lineSeparator() + resp.getMessage().getContent() + System.lineSeparator() + "</summary>";
						}
					} finally {
						llmSemaphore.release();
					}
					return null;
				}));
			}

			/// Collect results — each reduce call gets per-call timeout plus semaphore wait
			int totalTimeout = perCallTimeout + (batches.size() / maxConcurrent) * perCallTimeout;
			List<String> reduced = new ArrayList<>();
			boolean anyFailed = false;
			for (int b = 0; b < futures.size(); b++) {
				try {
					String result = futures.get(b).get(totalTimeout, TimeUnit.SECONDS);
					if (result != null) {
						reduced.add(result);
					} else {
						/// Drop failed batch — do NOT re-add originals to avoid retry storm
						/// that re-sends the same content to an already-overwhelmed LLM server
						logger.warn("reduceSummaries: batch " + b + " at depth " + depth + " returned null — dropping batch");
						anyFailed = true;
					}
				} catch (Exception e) {
					logger.warn("reduceSummaries: batch " + b + " at depth " + depth + " timed out or failed — dropping batch: " + e.getMessage());
					anyFailed = true;
				}
			}
			current = reduced;
			/// If all batches failed, break immediately to avoid an empty loop
			if (current.isEmpty()) {
				logger.error("reduceSummaries: all batches failed at depth " + depth + " — aborting reduce");
				break;
			}
			if (anyFailed) {
				logger.warn("reduceSummaries: some batches failed at depth " + depth + " — continuing with " + current.size() + " successful merges");
			}
		}

		if (depth >= MAX_REDUCE_DEPTH && current.size() > 1) {
			logger.warn("reduceSummaries: hit MAX_REDUCE_DEPTH=" + MAX_REDUCE_DEPTH + " with " + current.size() + " summaries remaining");
		}
		return current;
	}

	private static String wrapChunkSummary(int chunkNum, String content) {
		return "<summary-chunk chunk=\"" + chunkNum + "\">" + System.lineSeparator() + content + System.lineSeparator() + "</summary-chunk>";
	}
	

	public static List<String> getDataCitations(BaseRecord user, OpenAIRequest req, ChatRequest creq) {
		List<String> dataRef = creq.get(FieldNames.FIELD_DATA);
		List<String> dataCit = new ArrayList<>();
		VectorUtil vu = IOSystem.getActiveContext().getVectorUtil();
		/// Every citation vector search is bound to the requesting user's organization (F1).
		long callerOrgId = VectorUtil.getOrganizationId(user);
		List<BaseRecord> vects = new ArrayList<>();
		String msg = creq.getMessage();
		List<BaseRecord> tags = new ArrayList<>();
		List<BaseRecord> frecs = new ArrayList<>();

		/// Opt-in (default off): inject PageIndex-ranked leaves alongside flat-vector citations for any
		/// attached doc that already has a built PageIndex. Off by default because PageIndex retrieval
		/// re-embeds per node and costs more per turn than flat-vector citations (PageIndexDesign.md §7/§12).
		BaseRecord chatConfig = OlioUtil.getFullRecord(creq.getChatConfig());
		boolean usePageIndex = (chatConfig != null && Boolean.TRUE.equals(chatConfig.get("usePageIndex")));

		/// Merge persisted contextRefs into the working set alongside ephemeral data
		List<String> contextRefs = creq.get("contextRefs");
		List<String> allRefs = new ArrayList<>();
		if (dataRef != null) allRefs.addAll(dataRef);
		if (contextRefs != null && !contextRefs.isEmpty()) {
			Set<String> seen = new HashSet<>();
			for (String d : allRefs) {
				try {
					BaseRecord r = RecordFactory.importRecord(d);
					String oid = r.get(FieldNames.FIELD_OBJECT_ID);
					if (oid != null) seen.add(oid);
				} catch (Exception e) {
					// skip malformed refs
				}
			}
			for (String cr : contextRefs) {
				try {
					BaseRecord r = RecordFactory.importRecord(cr);
					String oid = r.get(FieldNames.FIELD_OBJECT_ID);
					if (oid != null && !seen.contains(oid)) {
						allRefs.add(cr);
						seen.add(oid);
					}
				} catch (Exception e) {
					logger.warn("Skipping malformed contextRef: " + cr);
				}
			}
			logger.info("Merged " + contextRefs.size() + " persisted contextRefs with " + (dataRef != null ? dataRef.size() : 0) + " ephemeral data refs -> " + allRefs.size() + " total");
		}

		for(String dataR : allRefs) {
			BaseRecord recRef = RecordFactory.importRecord(dataR);
			String objId = recRef.get(FieldNames.FIELD_OBJECT_ID);
			Query rq = QueryUtil.createQuery(recRef.getSchema(), FieldNames.FIELD_OBJECT_ID, objId);
			rq.field(FieldNames.FIELD_ORGANIZATION_ID, user.get(FieldNames.FIELD_ORGANIZATION_ID));
			rq.planMost(false);
			BaseRecord frec = IOSystem.getActiveContext().getAccessPoint().find(user, rq);
			if(frec != null) {
				if(recRef.getSchema().equals(ModelNames.MODEL_TAG)) {
					tags.add(frec);
					/*
					if (frec.get(FieldNames.FIELD_NAME).equals("Summary")) {
						findSummaryNote = true;
					}
					*/
				}
				else {
					frecs.add(frec);
				}
			}
		}
		if(tags.size() > 0 && frecs.size() == 0) {
			logger.info("Find by tags only");
			vects.addAll(vu.find(callerOrgId, null, null, tags.toArray(new BaseRecord[0]), new String[] {OlioModelNames.MODEL_VECTOR_CHAT_HISTORY}, msg, 20, 0.6, false));
			vects.addAll(vu.find(callerOrgId, null, null, tags.toArray(new BaseRecord[0]), new String[] {ModelNames.MODEL_VECTOR_MODEL_STORE}, msg, 5, 0.6, false));
		}
		else {
			for(BaseRecord frec : frecs) {
				if(frec.getSchema().equals(OlioModelNames.MODEL_CHAT_REQUEST)) {
					ChatRequest rcreq = new ChatRequest(frec);
					OpenAIRequest  oreq = getOpenAIRequest(user, rcreq);
					BaseRecord ccfg = OlioUtil.getFullRecord(rcreq.getChatConfig());
					String hist = getFormattedChatHistory(oreq, ccfg, -1, false).stream().collect(Collectors.joining(System.lineSeparator() + System.lineSeparator()));

					String uri = Am7Uri.toUri(ccfg);
					if(uri == null) {
						uri = "am7://default/" + OlioModelNames.MODEL_CHAT_REQUEST + "/citations/" + ccfg.get(FieldNames.FIELD_ID);
					}
					McpContextBuilder builder = new McpContextBuilder();
					Map<String, Object> histData = new HashMap<>();
					histData.put("history", hist);
					builder.addResource(uri, "urn:am7:narrative:chat-history", histData, true);
					dataCit.add(builder.build());
				}
				
				else if(msg != null && msg.length() > 0) {
					logger.info("Building citations with " + frecs.size() + " references of which " + tags.size() + " are tags");
					if(
						frec.getSchema().equals(OlioModelNames.MODEL_CHAR_PERSON)
					) {
						/// An attached character is an object reference for introspection/analysis, not a persona:
						/// its current description goes in whole on every turn. A similarity search over its
						/// embedding (below) misses a short profile for most questions, and the profile changes
						/// (outfit, stats) without the embedding being rebuilt.
						String charCit = getCharacterCitation(frec);
						if(charCit != null) {
							logger.info("Adding character description for " + frec.get(FieldNames.FIELD_NAME));
							dataCit.add(charCit);
						}
						vects.addAll(vu.find(callerOrgId, null, null, tags.toArray(new BaseRecord[0]), new String[] {OlioModelNames.MODEL_VECTOR_CHAT_HISTORY}, msg, 3, 0.6, false));
					}
					/// This document's citations are assembled together (2026-12-28): its summary, then — when it has
					/// a PageIndex — the reading map (outline), then the retrieved passages in story order, each
					/// labelled with where it sits. Before, passages arrived in relevance order with no outline, so a
					/// model reading a long story got fragments with no sense of order or flow.
					List<BaseRecord> docPassages = new ArrayList<>(vu.find(callerOrgId, frec, frec.getSchema(), tags.toArray(new BaseRecord[0]), new String[] {ModelNames.MODEL_VECTOR_MODEL_STORE}, msg, 5, 0.6, false));
					List<BaseRecord> summaryChunks = new ArrayList<>();
					if(!frec.getSchema().equals(ModelNames.MODEL_TAG)) {
						String uname = getSummaryName(frec);
						BaseRecord summaryNote = DocumentUtil.getNote(user, uname + summarySuffix, notePath);
						if(summaryNote != null) {
							List<BaseRecord> chunks = vu.getVectorStore(summaryNote, new String[] {FieldNames.FIELD_CONTENT, FieldNames.FIELD_CHUNK, FieldNames.FIELD_CHUNK_COUNT, FieldNames.FIELD_VECTOR_REFERENCE, FieldNames.FIELD_VECTOR_REFERENCE_TYPE, FieldNames.FIELD_ID});
							logger.info("Adding " + chunks.size() + " summary notes");
							summaryChunks.addAll(chunks);
						}
					}
					/// PageIndex branch: frec already came from AccessPoint.find with the authorized user
					/// above, so PageIndexUtil.retrieve / getTree (unauthenticated utilities) are safe to call directly
					/// here — do NOT re-resolve/re-authorize. countPageIndex gate avoids wasted calls for docs that were
					/// never indexed. The outline needs no embedding; retrieval embeds the query, so with the embedding
					/// switch off it is SKIPPED silently.
					List<BaseRecord> tree = null;
					if(usePageIndex && PageIndexUtil.countPageIndex(frec) > 0) {
						tree = PageIndexUtil.getTree(frec);
						if(ServerConfigUtil.isEnabled(ServerConfigUtil.SERVER_EMBEDDING)) {
							List<BaseRecord> piHits = PageIndexUtil.retrieve(frec, msg, 5);
							logger.info("Adding " + piHits.size() + " PageIndex citation(s) for " + frec.getSchema());
							docPassages.addAll(piHits);
						}
					}
					appendDocumentCitations(req, dataCit, frec, summaryChunks, tree, docPassages, numCtx(chatConfig));
				}
			}
		}
		for(BaseRecord vect : vects) {
			String txt = getFilteredCitationText(req, vect, "chunk");
			if(txt != null) {
				dataCit.add(txt);
			}
		}
		return dataCit;
	}

	/// Context objects whose content is described live on each turn (getCharacterCitation) rather than
	/// embedded and summarized when attached.
	public static boolean isDescribedContext(String schema) {
		return OlioModelNames.MODEL_CHAR_PERSON.equals(schema);
	}

	/// The character's current description (VectorProvider.describe via DocumentUtil) as an MCP context
	/// resource, or null when the character has no narrative to describe.
	public static String getCharacterCitation(BaseRecord character) {
		if(character == null) {
			return null;
		}
		String desc = DocumentUtil.getStringContent(character);
		if(desc == null || desc.isBlank()) {
			return null;
		}
		String uri = Am7Uri.toUri(character);
		if(uri == null) {
			uri = "am7://default/" + OlioModelNames.MODEL_CHAR_PERSON + "/" + character.get(FieldNames.FIELD_OBJECT_ID);
		}
		Map<String, Object> data = new HashMap<>();
		data.put("name", character.get(FieldNames.FIELD_NAME));
		data.put("description", desc);
		McpContextBuilder builder = new McpContextBuilder();
		builder.addResource(uri, "urn:am7:olio:character", data, true);
		return builder.build();
	}

	/// Session-private chat configs live here, one per session that has had its characters changed.
	public static final String SESSION_CONFIG_PATH = "~/Chat/Sessions";
	private static final Pattern SESSION_CONFIG_TAG = Pattern.compile(" \\(session [0-9A-Fa-f\\-]{1,8}\\)$");
	/// Not carried onto a fork: per-config runtime state (the chat event and its interactions belong to the
	/// original config's history), vault metadata (the fork holds no ciphertext of its own), and the fields
	/// the fork sets itself.
	private static final Set<String> SESSION_FORK_SKIP = new HashSet<>(Arrays.asList(
		"event", "interaction", "interactions",
		"keyId", "vaultId", "vaulted", "vaultedFields", "unvaultedFields",
		FieldNames.FIELD_NAME, FieldNames.FIELD_GROUP_ID, FieldNames.FIELD_GROUP_PATH
	));

	public static String getSessionConfigTag(BaseRecord chatReq) {
		String oid = chatReq.get(FieldNames.FIELD_OBJECT_ID);
		return " (session " + oid.substring(0, Math.min(8, oid.length())) + ")";
	}

	/// Return the chat config that belongs to this session alone, forking the session's current config
	/// into SESSION_CONFIG_PATH (and repointing the session at the fork) the first time. Changing a
	/// character on a shared config would change it for every session that uses that config.
	///
	/// This is an explicit, user-initiated write: the fork is created and the session updated as the
	/// requesting user through AccessPoint, so a user who may not update the session gets null.
	/// Foreign references (characters, connection, promptTemplate, policy) are shared with the original;
	/// owned sub-records (chatOptions, narratives, episodes) are copied so editing the fork's options does
	/// not edit the original's.
	public static BaseRecord getOrForkSessionChatConfig(BaseRecord user, BaseRecord chatReq) {
		BaseRecord cfgRef = chatReq.get("chatConfig");
		if(cfgRef == null) {
			return null;
		}
		BaseRecord cfg = OlioUtil.getFullRecord(cfgRef);
		if(cfg == null) {
			return null;
		}
		BaseRecord dir = IOSystem.getActiveContext().getPathUtil().makePath(user, ModelNames.MODEL_GROUP, SESSION_CONFIG_PATH, GroupEnumType.DATA.toString(), user.get(FieldNames.FIELD_ORGANIZATION_ID));
		if(dir == null) {
			logger.error("Could not find or create " + SESSION_CONFIG_PATH);
			return null;
		}
		long dirId = dir.get(FieldNames.FIELD_ID);
		String tag = getSessionConfigTag(chatReq);
		String cfgName = cfg.get(FieldNames.FIELD_NAME);
		Long cfgGroupId = cfg.get(FieldNames.FIELD_GROUP_ID);
		if(cfgGroupId != null && cfgGroupId == dirId && cfgName != null && cfgName.endsWith(tag)) {
			return cfg;
		}

		String forkName = SESSION_CONFIG_TAG.matcher(cfgName != null ? cfgName : "Chat").replaceAll("") + tag;
		/// A fork left by an earlier attempt whose session update failed is reused, not duplicated
		Query fq = QueryUtil.createQuery(OlioModelNames.MODEL_CHAT_CONFIG, FieldNames.FIELD_GROUP_ID, dirId);
		fq.field(FieldNames.FIELD_ORGANIZATION_ID, user.get(FieldNames.FIELD_ORGANIZATION_ID));
		fq.field(FieldNames.FIELD_NAME, forkName);
		fq.setCache(false);
		BaseRecord fork = IOSystem.getActiveContext().getAccessPoint().find(user, fq);

		if(fork == null) {
			fork = cloneChatConfig(user, cfg, dir, forkName);
			if(fork == null) {
				logger.error("Failed to create session chat config " + forkName);
				return null;
			}
			logger.info("Forked chat config '" + cfgName + "' to '" + forkName + "' for session " + chatReq.get(FieldNames.FIELD_OBJECT_ID));
		}

		try {
			BaseRecord patch = RecordFactory.newInstance(OlioModelNames.MODEL_CHAT_REQUEST, new String[] {FieldNames.FIELD_ID, FieldNames.FIELD_OBJECT_ID, "chatConfig"});
			patch.set(FieldNames.FIELD_ID, chatReq.get(FieldNames.FIELD_ID));
			patch.set(FieldNames.FIELD_OBJECT_ID, chatReq.get(FieldNames.FIELD_OBJECT_ID));
			patch.set("chatConfig", fork);
			if(IOSystem.getActiveContext().getAccessPoint().update(user, patch) == null) {
				logger.error("Failed to point session " + chatReq.get(FieldNames.FIELD_OBJECT_ID) + " at " + forkName);
				return null;
			}
			chatReq.set("chatConfig", fork);
		}
		catch(ValueException | FieldException | ModelNotFoundException e) {
			logger.error("Could not repoint session at its chat config: " + e.getMessage(), e);
			return null;
		}
		return OlioUtil.getFullRecord(fork);
	}

	/// Copy a fully-loaded chat config into `dir` under `newName`, owned by and created as `user` through
	/// AccessPoint. Foreign references (characters, connection, promptTemplate, policy) are shared with the
	/// original; owned sub-records (chatOptions, narratives, episodes) are copied deidentified so editing the
	/// copy's options does not edit the original's. Returns the created record (identity fields) or null.
	public static BaseRecord cloneChatConfig(BaseRecord user, BaseRecord cfg, BaseRecord dir, String newName) {
		ModelSchema ms = RecordFactory.getSchema(cfg.getSchema());
		List<String> fields = new ArrayList<>();
		for(FieldSchema fs : ms.getFields()) {
			if(fs.isIdentity() || fs.isVirtual() || fs.isEphemeral() || SESSION_FORK_SKIP.contains(fs.getName()) || !cfg.hasField(fs.getName())) {
				continue;
			}
			fields.add(fs.getName());
		}
		BaseRecord copy = cfg.copyRecord(fields.toArray(new String[0]));
		try {
			for(FieldType f : copy.getFields()) {
				FieldSchema fs = ms.getFieldSchema(f.getName());
				if(fs == null || fs.isForeign() || f.getValue() == null) {
					continue;
				}
				if(f.getValueType() == FieldEnumType.MODEL) {
					f.setValue(((BaseRecord)f.getValue()).copyDeidentifiedRecord());
				}
				else if(f.getValueType() == FieldEnumType.LIST && ModelNames.MODEL_MODEL.equals(fs.getBaseType())) {
					List<BaseRecord> src = f.getValue();
					f.setValue(src.stream().map(BaseRecord::copyDeidentifiedRecord).collect(Collectors.toList()));
				}
			}
			copy.set(FieldNames.FIELD_NAME, newName);
			copy.set(FieldNames.FIELD_GROUP_ID, dir.get(FieldNames.FIELD_ID));
			copy.set(FieldNames.FIELD_GROUP_PATH, dir.get(FieldNames.FIELD_PATH));
			/// AccessPoint.create does not assign an owner; the copy belongs to the requesting user, not the original's owner
			if(copy.hasField(FieldNames.FIELD_OWNER_ID)) copy.set(FieldNames.FIELD_OWNER_ID, user.get(FieldNames.FIELD_ID));
			else copy.setValue(FieldNames.FIELD_OWNER_ID, user.get(FieldNames.FIELD_ID));
			/// getFullRecord does not project organizationId, so the copy would otherwise be written with 0
			copy.setValue(FieldNames.FIELD_ORGANIZATION_ID, user.get(FieldNames.FIELD_ORGANIZATION_ID));
		}
		catch(ValueException | FieldException | ModelNotFoundException e) {
			logger.error("Could not prepare chat config copy '" + newName + "': " + e.getMessage(), e);
			return null;
		}
		return IOSystem.getActiveContext().getAccessPoint().create(user, copy);
	}

	/// The session's private chat config copy (see getOrForkSessionChatConfig), or null when the session uses a
	/// config it does not own. Read BEFORE the session is deleted — afterwards there is nothing to resolve it from.
	public static BaseRecord findSessionConfigCopy(BaseRecord user, String chatRequestObjectId) {
		if(user == null || chatRequestObjectId == null) {
			return null;
		}
		Query q = QueryUtil.createQuery(OlioModelNames.MODEL_CHAT_REQUEST, FieldNames.FIELD_OBJECT_ID, chatRequestObjectId);
		q.field(FieldNames.FIELD_ORGANIZATION_ID, user.get(FieldNames.FIELD_ORGANIZATION_ID));
		q.setRequest(new String[] {FieldNames.FIELD_ID, FieldNames.FIELD_OBJECT_ID, "chatConfig"});
		q.setCache(false);
		BaseRecord req = IOSystem.getActiveContext().getAccessPoint().find(user, q);
		if(req == null || req.get("chatConfig") == null) {
			return null;
		}
		BaseRecord cfgRef = req.get("chatConfig");
		Query cq = QueryUtil.createQuery(OlioModelNames.MODEL_CHAT_CONFIG, FieldNames.FIELD_ID, cfgRef.get(FieldNames.FIELD_ID));
		cq.field(FieldNames.FIELD_ORGANIZATION_ID, user.get(FieldNames.FIELD_ORGANIZATION_ID));
		cq.setRequest(new String[] {FieldNames.FIELD_ID, FieldNames.FIELD_OBJECT_ID, FieldNames.FIELD_NAME, FieldNames.FIELD_GROUP_ID, FieldNames.FIELD_GROUP_PATH});
		cq.setCache(false);
		BaseRecord cfg = IOSystem.getActiveContext().getAccessPoint().find(user, cq);
		if(cfg == null) {
			return null;
		}
		String gpath = cfg.get(FieldNames.FIELD_GROUP_PATH);
		String name = cfg.get(FieldNames.FIELD_NAME);
		String tag = getSessionConfigTag(req);
		if(gpath == null || !gpath.endsWith("/Chat/Sessions") || name == null || !name.endsWith(tag)) {
			return null;
		}
		return cfg;
	}

	/// Delete a session's private config copy once its session is gone, as the requesting user (PBAC applies).
	public static boolean deleteSessionConfigCopy(BaseRecord user, BaseRecord copy) {
		if(copy == null) {
			return false;
		}
		boolean ok = IOSystem.getActiveContext().getAccessPoint().delete(user, copy);
		if(ok) {
			logger.info("Deleted session chat config '" + copy.get(FieldNames.FIELD_NAME) + "'");
		}
		else {
			logger.warn("Could not delete session chat config '" + copy.get(FieldNames.FIELD_NAME) + "'");
		}
		return ok;
	}

	/// Set or clear (character == null) systemCharacter / userCharacter on a chat config, patching only that
	/// field as the requesting user. Returns false when the field is not a character field or the update fails.
	public static boolean setConfigCharacter(BaseRecord user, BaseRecord chatConfig, String field, BaseRecord character) {
		if(!"systemCharacter".equals(field) && !"userCharacter".equals(field)) {
			return false;
		}
		try {
			BaseRecord patch = RecordFactory.newInstance(OlioModelNames.MODEL_CHAT_CONFIG, new String[] {FieldNames.FIELD_ID, FieldNames.FIELD_OBJECT_ID, field});
			patch.set(FieldNames.FIELD_ID, chatConfig.get(FieldNames.FIELD_ID));
			patch.set(FieldNames.FIELD_OBJECT_ID, chatConfig.get(FieldNames.FIELD_OBJECT_ID));
			patch.set(field, character);
			if(IOSystem.getActiveContext().getAccessPoint().update(user, patch) == null) {
				logger.error("Failed to set " + field + " on chat config " + chatConfig.get(FieldNames.FIELD_NAME));
				return false;
			}
			chatConfig.set(field, character);
			return true;
		}
		catch(ValueException | FieldException | ModelNotFoundException e) {
			logger.error("Could not set " + field + ": " + e.getMessage(), e);
			return false;
		}
	}

	public static Set<String> getChatTrack() {
		return chatTrack;
	}

	/// The outcome of admitChatRequest. On ADMITTED/STOP, `chatRequest` and `request` are set. On
	/// DISABLED, `request` is set too (so a streaming caller can address its error event to it) and
	/// `refusal` carries the ServiceDisabledException; REST callers call throwIfRefused().
	public static final class ChatAdmission {
		public enum Status { ADMITTED, NOT_FOUND, NO_REQUEST, STOP, DISABLED }
		private final Status status;
		private final ChatRequest chatRequest;
		private final OpenAIRequest request;
		private final org.cote.accountmanager.exceptions.ServiceDisabledException refusal;
		ChatAdmission(Status status, ChatRequest chatRequest, OpenAIRequest request, org.cote.accountmanager.exceptions.ServiceDisabledException refusal) {
			this.status = status;
			this.chatRequest = chatRequest;
			this.request = request;
			this.refusal = refusal;
		}
		public Status getStatus() { return status; }
		public ChatRequest getChatRequest() { return chatRequest; }
		public OpenAIRequest getRequest() { return request; }
		public org.cote.accountmanager.exceptions.ServiceDisabledException getRefusal() { return refusal; }
		public boolean isAdmitted() { return status == Status.ADMITTED; }
		public void throwIfRefused() {
			if(refusal != null) {
				throw refusal;
			}
		}
	}

	/// Admission for a chat turn (WebSocket ChatListener.sendMessageToServer and REST /chat/text share it).
	///
	/// ORDER IS LOAD-BEARING (architecture.md "gates sit after authorization and existence checks"):
	///   1. find the chatRequest AS THE CALLER (AccessPoint.find) - a stranger's or a missing request is
	///      NOT_FOUND, never a 503 that would confirm it exists;
	///   2. build the OpenAIRequest (NO_REQUEST when that fails);
	///   3. "[stop]" is a control signal and is EXEMPT from the switch (stopping a run must always work);
	///   4. only then BOTH llm tiers (DISABLED): the /System `llm` switch and the `enabled` flag on the
	///      connection the chatRequest's chatConfig references (requireLlmEnabled). EMULATOR-dialect chats are covered too.
	/// Callers add the uid to getChatTrack() and register async state only AFTER an ADMITTED result.
	public static ChatAdmission admitChatRequest(BaseRecord user, String objectId, String message, Object data) {
		if(user == null || objectId == null || objectId.isEmpty()) {
			return new ChatAdmission(ChatAdmission.Status.NOT_FOUND, null, null, null);
		}
		Query q = QueryUtil.createQuery(OlioModelNames.MODEL_CHAT_REQUEST, FieldNames.FIELD_OBJECT_ID, objectId);
		q.field(FieldNames.FIELD_ORGANIZATION_ID, user.get(FieldNames.FIELD_ORGANIZATION_ID));
		q.planMost(false);
		BaseRecord found = IOSystem.getActiveContext().getAccessPoint().find(user, q);
		if(found == null) {
			return new ChatAdmission(ChatAdmission.Status.NOT_FOUND, null, null, null);
		}
		ChatRequest vChatReq = new ChatRequest(found);
		vChatReq.setValue(FieldNames.FIELD_DATA, data);
		vChatReq.setValue(FieldNames.FIELD_MESSAGE, message);
		OpenAIRequest req = getOpenAIRequest(user, vChatReq);
		if(req == null) {
			return new ChatAdmission(ChatAdmission.Status.NO_REQUEST, vChatReq, null, null);
		}
		if("[stop]".equals(message)) {
			return new ChatAdmission(ChatAdmission.Status.STOP, vChatReq, req, null);
		}
		try {
			requireLlmEnabled(user, vChatReq.getChatConfig());
		}
		catch(org.cote.accountmanager.exceptions.ServiceDisabledException sde) {
			return new ChatAdmission(ChatAdmission.Status.DISABLED, vChatReq, req, sde);
		}
		return new ChatAdmission(ChatAdmission.Status.ADMITTED, vChatReq, req, null);
	}

	// ───────────────────────────── LLM two-tier admission ─────────────────────────────
	///
	/// An LLM call is admitted only when BOTH tiers are on:
	///   tier 1 - the /System `llm` deployment switch (ServerConfigUtil.isEnabled("llm"), 30 s cache);
	///   tier 2 - the `enabled` field on the system.connection the chatConfig in use references. It is
	///            toggled by anyone with UPDATE rights on that connection through normal PBAC
	///            (PATCH /rest/model with identity + name + enabled); there is no special endpoint.
	///
	/// READ CHOICE (tier 2): a FRESH read on every admission (setCache(false)), as the caller, through
	/// AccessPoint.find - the same read Chat.configureChat makes, so a caller who can chat can be checked.
	/// No per-org or per-connection value is cached anywhere (architecture.md "Per-org config must never
	/// be written to process-global state"); the value travels with the call. Cost: one indexed by-id read
	/// per admission, which sits next to the chatConfig/connection reads every LLM call already makes.
	/// A PATCH of `enabled` from any JVM is therefore seen by the next admission.
	///
	/// Call AFTER authorization/existence checks and chatConfig resolution, BEFORE the first external call
	/// or job submit, and never inside a job body or node executor.

	public static final String MSG_NO_CHAT_CONFIG = "No chat configuration is available for this request; an LLM call needs a chat configuration with an enabled connection.";

	/// Refuse (ServiceDisabledException, service "llm") unless both tiers are on for chatConfig.
	/// Returns the projected connection (id, groupId, name, enabled) on success.
	public static BaseRecord requireLlmEnabled(BaseRecord user, BaseRecord chatConfig) {
		ServerConfigUtil.requireEnabled(ServerConfigUtil.SERVER_LLM);
		return requireLlmConnectionEnabled(user, chatConfig);
	}

	/// For paths where a chatConfig is OPTIONAL and a null one means "no LLM call is made" (ChapBook create /
	/// render with no config fall back to stored or stanza-excerpt prompts): tier 1 is always required (the
	/// pre-existing contract of those paths), tier 2 only when a chatConfig will actually be used.
	public static void requireLlmEnabledIfConfigured(BaseRecord user, BaseRecord chatConfig) {
		ServerConfigUtil.requireEnabled(ServerConfigUtil.SERVER_LLM);
		if(chatConfig != null) {
			requireLlmConnectionEnabled(user, chatConfig);
		}
	}

	/// Non-throwing twin for quiet skips (autoSummarize, background triggers). Logs the reason at INFO.
	public static boolean isLlmEnabled(BaseRecord user, BaseRecord chatConfig) {
		try {
			requireLlmEnabled(user, chatConfig);
			return true;
		}
		catch(org.cote.accountmanager.exceptions.ServiceDisabledException e) {
			logger.info("[SERVICE-GATE] llm=off (tier=" + e.getTier() + "): " + e.getMessage());
			return false;
		}
	}

	/// Tier 2 only. Exposed for SystemCheckUtil and tests; callers admitting an LLM call use requireLlmEnabled.
	public static BaseRecord requireLlmConnectionEnabled(BaseRecord user, BaseRecord chatConfig) {
		final String svc = ServerConfigUtil.SERVER_LLM;
		final String tier = org.cote.accountmanager.exceptions.ServiceDisabledException.TIER_CONNECTION;
		if(chatConfig == null) {
			throw new org.cote.accountmanager.exceptions.ServiceDisabledException(svc, tier, MSG_NO_CHAT_CONFIG);
		}
		String cfgName = chatConfig.hasField(FieldNames.FIELD_NAME) ? chatConfig.get(FieldNames.FIELD_NAME) : null;
		BaseRecord connRef = null;
		if(chatConfig.hasField("connection")) {
			connRef = chatConfig.get("connection");
		}
		else {
			/// A partial chatConfig (a nested, common-fields-only projection) does not carry the FK. Re-read
			/// just the FK as the caller.
			BaseRecord cfg = loadChatConfigConnectionRef(user, chatConfig);
			if(cfg != null) {
				connRef = cfg.get("connection");
				if(cfgName == null && cfg.hasField(FieldNames.FIELD_NAME)) {
					cfgName = cfg.get(FieldNames.FIELD_NAME);
				}
			}
		}
		long connId = 0L;
		if(connRef != null && connRef.hasField(FieldNames.FIELD_ID)) {
			Long cid = connRef.get(FieldNames.FIELD_ID);
			connId = (cid != null ? cid : 0L);
		}
		String cfgLabel = (cfgName != null ? " '" + cfgName + "'" : "");
		if(connId <= 0L) {
			throw new org.cote.accountmanager.exceptions.ServiceDisabledException(svc, tier,
				"This chat configuration" + cfgLabel + " has no connection; link a system.connection and enable it.");
		}
		BaseRecord conn = loadConnectionSwitch(user, connId);
		if(conn == null) {
			throw new org.cote.accountmanager.exceptions.ServiceDisabledException(svc, tier,
				"The connection of chat configuration" + cfgLabel + " could not be loaded (it is missing or you cannot read it); link a readable system.connection and enable it.");
		}
		boolean enabled = isConnectionEnabled(conn);
		if(!enabled) {
			String connName = conn.get(FieldNames.FIELD_NAME);
			throw new org.cote.accountmanager.exceptions.ServiceDisabledException(svc, tier,
				"The LLM connection '" + connName + "' used by chat configuration" + cfgLabel
				+ " is turned off. Anyone who can edit that connection can turn it on (set Enabled on the connection).");
		}
		return conn;
	}

	/// Tier 2 for a LOCAL system task (F5, 2026-12-25). The worker has no request principal, so the chatConfig
	/// carried in the task cannot be re-authorized; instead every internal read is pinned to the chatConfig's
	/// own organizationId (and the connection reference's objectId when it carries one), so a task whose
	/// chatConfig names an arbitrary connection id cannot have a different organization's row checked.
	/// Fail-closed: a chatConfig with no organization, no connection, or a connection that does not match is refused.
	public static BaseRecord requireTaskLlmConnectionEnabled(BaseRecord chatConfig) {
		final String svc = ServerConfigUtil.SERVER_LLM;
		final String tier = org.cote.accountmanager.exceptions.ServiceDisabledException.TIER_CONNECTION;
		if(chatConfig == null) {
			throw new org.cote.accountmanager.exceptions.ServiceDisabledException(svc, tier, MSG_NO_CHAT_CONFIG);
		}
		long orgId = VectorUtil.getOrganizationId(chatConfig);
		BaseRecord connRef = (chatConfig.hasField("connection") ? chatConfig.get("connection") : null);
		if(orgId <= 0L || connRef == null) {
			/// A partial chatConfig: re-read organizationId + the FK, pinned to the id/objectId it carries.
			Query q = null;
			Long cid = (chatConfig.hasField(FieldNames.FIELD_ID) ? chatConfig.get(FieldNames.FIELD_ID) : null);
			String coid = (chatConfig.hasField(FieldNames.FIELD_OBJECT_ID) ? chatConfig.get(FieldNames.FIELD_OBJECT_ID) : null);
			if(cid != null && cid > 0L) {
				q = QueryUtil.createQuery(OlioModelNames.MODEL_CHAT_CONFIG, FieldNames.FIELD_ID, cid);
				if(coid != null) {
					q.field(FieldNames.FIELD_OBJECT_ID, coid);
				}
			}
			else if(coid != null) {
				q = QueryUtil.createQuery(OlioModelNames.MODEL_CHAT_CONFIG, FieldNames.FIELD_OBJECT_ID, coid);
			}
			if(q != null) {
				if(orgId > 0L) {
					q.field(FieldNames.FIELD_ORGANIZATION_ID, orgId);
				}
				q.setRequest(new String[] { FieldNames.FIELD_ID, FieldNames.FIELD_ORGANIZATION_ID, FieldNames.FIELD_NAME, "connection" });
				q.setCache(false);
				BaseRecord cfg = null;
				try {
					cfg = IOSystem.getActiveContext().getSearch().findRecord(q);
				}
				catch(Exception e) {
					logger.warn("Failed to read the task chatConfig connection reference: " + e.getMessage());
				}
				if(cfg != null) {
					orgId = VectorUtil.getOrganizationId(cfg);
					connRef = cfg.get("connection");
				}
			}
		}
		long connId = 0L;
		if(connRef != null && connRef.hasField(FieldNames.FIELD_ID)) {
			Long cid = connRef.get(FieldNames.FIELD_ID);
			connId = (cid != null ? cid : 0L);
		}
		if(orgId <= 0L || connId <= 0L) {
			throw new org.cote.accountmanager.exceptions.ServiceDisabledException(svc, tier,
				"The task chat configuration has no organization or no connection.");
		}
		Query cq = QueryUtil.createQuery(ModelNames.MODEL_CONNECTION, FieldNames.FIELD_ID, connId);
		cq.field(FieldNames.FIELD_ORGANIZATION_ID, orgId);
		String connOid = (connRef.hasField(FieldNames.FIELD_OBJECT_ID) ? connRef.get(FieldNames.FIELD_OBJECT_ID) : null);
		if(connOid != null) {
			cq.field(FieldNames.FIELD_OBJECT_ID, connOid);
		}
		cq.setRequest(new String[] { FieldNames.FIELD_ID, FieldNames.FIELD_GROUP_ID, FieldNames.FIELD_NAME, FieldNames.FIELD_ENABLED });
		cq.setCache(false);
		BaseRecord conn = null;
		try {
			conn = IOSystem.getActiveContext().getSearch().findRecord(cq);
		}
		catch(Exception e) {
			logger.warn("Failed to read the task connection switch (id=" + connId + "): " + e.getMessage());
		}
		if(conn == null) {
			throw new org.cote.accountmanager.exceptions.ServiceDisabledException(svc, tier,
				"The task chat configuration's connection was not found in its organization.");
		}
		if(!isConnectionEnabled(conn)) {
			throw new org.cote.accountmanager.exceptions.ServiceDisabledException(svc, tier,
				"The LLM connection '" + conn.get(FieldNames.FIELD_NAME) + "' used by the task chat configuration is turned off.");
		}
		return conn;
	}

	/// The tier-2 flag of an already-loaded connection (null / absent field reads false: fail-closed).
	public static boolean isConnectionEnabled(BaseRecord conn) {
		if(conn == null || !conn.hasField(FieldNames.FIELD_ENABLED)) {
			return false;
		}
		Boolean b = conn.get(FieldNames.FIELD_ENABLED);
		return (b != null && b);
	}

	/// Fresh (uncached) read of id/groupId/name/enabled for one connection, as the caller. A null user
	/// (internal callers with no principal, e.g. a worker that lost its owner) reads through the search
	/// directly; that read returns nothing but the flag and name to the gate.
	public static BaseRecord loadConnectionSwitch(BaseRecord user, long connId) {
		Query cq = QueryUtil.createQuery(ModelNames.MODEL_CONNECTION, FieldNames.FIELD_ID, connId);
		cq.setRequest(new String[] { FieldNames.FIELD_ID, FieldNames.FIELD_GROUP_ID, FieldNames.FIELD_NAME, FieldNames.FIELD_ENABLED });
		cq.setCache(false);
		try {
			if(user != null) {
				return IOSystem.getActiveContext().getAccessPoint().find(user, cq);
			}
			return IOSystem.getActiveContext().getSearch().findRecord(cq);
		}
		catch(Exception e) {
			logger.warn("Failed to read the connection switch (id=" + connId + "): " + e.getMessage());
			return null;
		}
	}

	private static BaseRecord loadChatConfigConnectionRef(BaseRecord user, BaseRecord chatConfig) {
		Query q = null;
		if(chatConfig.hasField(FieldNames.FIELD_ID) && chatConfig.get(FieldNames.FIELD_ID) != null && (long)chatConfig.get(FieldNames.FIELD_ID) > 0L) {
			q = QueryUtil.createQuery(OlioModelNames.MODEL_CHAT_CONFIG, FieldNames.FIELD_ID, (long)chatConfig.get(FieldNames.FIELD_ID));
		}
		else if(chatConfig.hasField(FieldNames.FIELD_OBJECT_ID) && chatConfig.get(FieldNames.FIELD_OBJECT_ID) != null) {
			q = QueryUtil.createQuery(OlioModelNames.MODEL_CHAT_CONFIG, FieldNames.FIELD_OBJECT_ID, (String)chatConfig.get(FieldNames.FIELD_OBJECT_ID));
		}
		if(q == null) {
			return null;
		}
		q.setRequest(new String[] { FieldNames.FIELD_ID, FieldNames.FIELD_GROUP_ID, FieldNames.FIELD_NAME, "connection" });
		q.setCache(false);
		try {
			if(user != null) {
				return IOSystem.getActiveContext().getAccessPoint().find(user, q);
			}
			return IOSystem.getActiveContext().getSearch().findRecord(q);
		}
		catch(Exception e) {
			logger.warn("Failed to read the chatConfig connection reference: " + e.getMessage());
			return null;
		}
	}

	public static BaseRecord getConfig(BaseRecord user, String modelName, String objectId, String name) {
		return getConfig(user, modelName, objectId, name, null);
	}

	public static BaseRecord getConfig(BaseRecord user, String modelName, String objectId, String name, String groupPath) {
		BaseRecord cfg = null;
		Query q = QueryUtil.createQuery(modelName);
		q.field(FieldNames.FIELD_ORGANIZATION_ID, user.get(FieldNames.FIELD_ORGANIZATION_ID));
		/// Only filter by owner when looking up by name — objectId lookups (e.g., shared library configs)
		/// rely on PBAC via AccessPoint.find() for authorization instead.
		if(objectId == null) {
			q.field(FieldNames.FIELD_OWNER_ID, user.get(FieldNames.FIELD_ID));
		}
		if(groupPath != null && !groupPath.isEmpty()) {
			BaseRecord dir = IOSystem.getActiveContext().getPathUtil().makePath(user, ModelNames.MODEL_GROUP, groupPath, GroupEnumType.DATA.toString(), user.get(FieldNames.FIELD_ORGANIZATION_ID));
			if(dir != null) {
				q.field(FieldNames.FIELD_GROUP_ID, dir.get(FieldNames.FIELD_ID));
			}
		}
		if(name != null) {
			q.field(FieldNames.FIELD_NAME, name);
		}
		if(objectId != null) {
			q.field(FieldNames.FIELD_OBJECT_ID, objectId);
		}
		q.setContextUser(user);
		q.planMost(false);
		cfg = IOSystem.getActiveContext().getAccessPoint().find(user, q);
		return cfg;
	}

	/// Query the shared library for a config by name.
	/// Unlike getConfig(), this does NOT filter by OWNER_ID, since library objects
	/// are owned by the admin user. PBAC is still enforced via AccessPoint.find().
	///
	public static BaseRecord getLibraryConfig(BaseRecord user, String modelName, String name) {
		String libraryName;
		if (OlioModelNames.MODEL_CHAT_CONFIG.equals(modelName)) {
			libraryName = ChatLibraryUtil.LIBRARY_CHAT_CONFIGS;
		} else if (OlioModelNames.MODEL_PROMPT_TEMPLATE.equals(modelName)) {
			libraryName = ChatLibraryUtil.LIBRARY_PROMPT_TEMPLATES;
		} else {
			libraryName = ChatLibraryUtil.LIBRARY_PROMPT_CONFIGS;
		}
		BaseRecord libDir = ChatLibraryUtil.findLibraryDir(user, libraryName);
		if (libDir == null) {
			return null;
		}
		Query q = QueryUtil.createQuery(modelName);
		q.field(FieldNames.FIELD_ORGANIZATION_ID, user.get(FieldNames.FIELD_ORGANIZATION_ID));
		q.field(FieldNames.FIELD_GROUP_ID, libDir.get(FieldNames.FIELD_ID));
		q.field(FieldNames.FIELD_NAME, name);
		q.setContextUser(user);
		q.planMost(false);
		return IOSystem.getActiveContext().getAccessPoint().find(user, q);
	}

	/// The FIRST shared-library config of the given model, with NO name filter — the shared/system
	/// default. Like getLibraryConfig(user, modelName, name), it does NOT filter by OWNER_ID (library
	/// objects are owned by the admin user) and PBAC is still enforced via AccessPoint.find(). Returns
	/// null when the library dir does not exist or holds no accessible config.
	public static BaseRecord getLibraryConfig(BaseRecord user, String modelName) {
		String libraryName;
		if (OlioModelNames.MODEL_CHAT_CONFIG.equals(modelName)) {
			libraryName = ChatLibraryUtil.LIBRARY_CHAT_CONFIGS;
		} else if (OlioModelNames.MODEL_PROMPT_TEMPLATE.equals(modelName)) {
			libraryName = ChatLibraryUtil.LIBRARY_PROMPT_TEMPLATES;
		} else {
			libraryName = ChatLibraryUtil.LIBRARY_PROMPT_CONFIGS;
		}
		BaseRecord libDir = ChatLibraryUtil.findLibraryDir(user, libraryName);
		if (libDir == null) {
			return null;
		}
		Query q = QueryUtil.createQuery(modelName);
		q.field(FieldNames.FIELD_ORGANIZATION_ID, user.get(FieldNames.FIELD_ORGANIZATION_ID));
		q.field(FieldNames.FIELD_GROUP_ID, libDir.get(FieldNames.FIELD_ID));
		q.setContextUser(user);
		q.planMost(false);
		return IOSystem.getActiveContext().getAccessPoint().find(user, q);
	}

	/// Resolve a config using a fallback chain:
	/// 1. User's specified group (if groupPath provided)
	/// 2. User's ~/Chat
	/// 3. Shared library
	///
	public static BaseRecord resolveConfig(BaseRecord user, String modelName, String name, String groupPath) {
		/// 1. Try specified group first
		if (groupPath != null && !groupPath.isEmpty()) {
			BaseRecord cfg = getConfig(user, modelName, null, name, groupPath);
			if (cfg != null) {
				return cfg;
			}
		}
		/// 2. Try user's ~/Chat
		BaseRecord cfg = getConfig(user, modelName, null, name);
		if (cfg != null) {
			return cfg;
		}
		/// 3. Fallback to shared library (no owner filter)
		return getLibraryConfig(user, modelName, name);
	}

	public static ChatResponse getChatResponse(BaseRecord user, OpenAIRequest req, ChatRequest creq) {
		if(req == null || creq == null) {
			return null;
		}
		BaseRecord chatConfig = OlioUtil.getFullRecord(creq.getChatConfig());
		ChatResponse rep = new ChatResponse();
		rep.setUid(creq.getUid());
		rep.setModel(chatConfig.get("model"));
		/// Skip template messages at the start of the session.
		/// With assist, expect: system(0) + user-template(1) + assistant-template(2) = startIndex 3.
		/// However, if the user-consent template resolved to empty (e.g. rating "E"),
		/// the user-template is absent: system(0) + assistant-template(1) = startIndex 2.
		int startIndex = 1;
		if((boolean)chatConfig.get("assist")) {
			startIndex = 3;
			/// Detect missing user-template: if index 1 is assistant (not user), only 2 base messages exist
			if(req.getMessages().size() > 1 && Chat.assistantRole.equals(req.getMessages().get(1).getRole())) {
				startIndex = 2;
			}
		}

		/// Extract MCP citations from user messages and attach to the following assistant response
		McpContextFilter mcpFilter = new McpContextFilter();
		List<McpContext> pendingCitations = new ArrayList<>();
		for(int i = startIndex; i < req.getMessages().size(); i++) {
			OpenAIMessage msg = req.getMessages().get(i);
			String content = msg.getContent();
			if(content != null && Chat.userRole.equals(msg.getRole()) && content.contains("<mcp:context")) {
				McpFilterResult filterResult = mcpFilter.filter(content);
				pendingCitations.addAll(filterResult.getCitations());
				/// Strip ephemeral MCP blocks from user message content for display
				msg = new OpenAIMessage(msg);
				msg.setContent(filterResult.getContent());
			}
			rep.getMessages().add(msg);
			populateDisplayFields(msg);
			/// Attach pending citations to assistant response messages
			if(Chat.assistantRole.equals(msg.getRole()) && !pendingCitations.isEmpty()) {
				attachCitations(msg, pendingCitations);
				pendingCitations.clear();
			}
		}
		return rep;
	}

	private static final Pattern THINK_PATTERN = Pattern.compile("<think>.*?</think>", Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
	private static final Pattern THOUGHT_PATTERN = Pattern.compile("<thought>.*?</thought>", Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
	/// Character internal dialog requested by the prompt config (hidden like thoughts; *emotes* stay visible)
	private static final Pattern PRIVATE_PATTERN = Pattern.compile("<private>.*?</private>", Pattern.CASE_INSENSITIVE | Pattern.DOTALL);

	/**
	 * Populate ephemeral display fields on a message.
	 * Sets hasThoughts, hasMetrics, hasKeyframe flags and builds displayContent
	 * with internal markers stripped (mirrors client-side pruneAll logic).
	 */
	private static void populateDisplayFields(OpenAIMessage msg) {
		String content = msg.getContent();
		if (content == null || content.isEmpty()) {
			return;
		}

		try {
			String lower = content.toLowerCase();
			boolean hasThoughts = lower.contains("<think>") || lower.contains("<thought>") || lower.contains("<private>");
			boolean hasMetrics = content.contains("(Metrics");
			boolean hasKeyframe = content.contains("(KeyFrame") || (content.contains("<mcp:context") && content.contains("/keyframe/"));

			msg.set("hasThoughts", hasThoughts);
			msg.set("hasMetrics", hasMetrics);
			msg.set("hasKeyframe", hasKeyframe);

			// Build displayContent by stripping internal markers
			String display = content;
			display = stripAtMark(display, "<|reserved_special_token");
			display = THINK_PATTERN.matcher(display).replaceAll("");
			display = THOUGHT_PATTERN.matcher(display).replaceAll("");
			display = PRIVATE_PATTERN.matcher(display).replaceAll("");
			display = McpContextParser.stripAll(display);
			display = stripBetween(display, "--- INTERACTION HISTORY", "END INTERACTION HISTORY ---");
			display = stripBetween(display, "--- CITATION", "END CITATIONS ---");
			display = stripAtMark(display, "(Metrics");
			display = stripAtMark(display, "(Reminder");
			display = stripAtMark(display, "(KeyFrame");
			display = display.replace("[interrupted]", "");
			display = display.trim();

			msg.set("displayContent", display);
		} catch (Exception e) {
			logger.warn("Error populating display fields: " + e.getMessage());
		}
	}

	/** Truncate content at the first occurrence of a marker string. */
	private static String stripAtMark(String content, String mark) {
		int idx = content.indexOf(mark);
		if (idx > -1) {
			return content.substring(0, idx);
		}
		return content;
	}

	/** Remove content between two marker strings (inclusive). Mirrors client-side pruneOut. */
	private static String stripBetween(String content, String startMark, String endMark) {
		int idx1 = content.indexOf(startMark);
		int idx2 = content.indexOf(endMark);
		if (idx1 > -1 && idx2 > -1 && idx2 > idx1) {
			return content.substring(0, idx1) + content.substring(idx2 + endMark.length());
		}
		return content;
	}

	private static void attachCitations(OpenAIMessage msg, List<McpContext> mcpCitations) {
		List<BaseRecord> citations = msg.get("context");
		for(McpContext ctx : mcpCitations) {
			try {
				BaseRecord cit = RecordFactory.newInstance("olio.llm.openai.openaiCitation");
				String body = ctx.getBody();
				Map<String, Object> data = null;
				if(body != null && body.trim().startsWith("{")) {
					data = JSONUtil.getMap(body.getBytes(java.nio.charset.StandardCharsets.UTF_8), String.class, Object.class);
				}
				cit.set("url", ctx.getUri());
				if(data != null) {
					Object contentVal = data.get("content");
					if(contentVal != null) cit.set("content", contentVal.toString());
					Object nameVal = data.get("name");
					if(nameVal != null) cit.set("title", nameVal.toString());
					Object sourceVal = data.get("source");
					if(sourceVal != null && nameVal == null) cit.set("title", sourceVal.toString());
					Object chunkVal = data.get("chunk");
					if(chunkVal instanceof Number) cit.set("chunk_id", ((Number)chunkVal).intValue());
				}
				citations.add(cit);
			}
			catch(Exception e) {
				logger.warn("Error attaching citation: " + e.getMessage());
			}
		}
	}
	
	public static OpenAIRequest getOpenAIRequest(BaseRecord user, ChatRequest creq) {
		OpenAIRequest req = null;
		Chat chat = null;
		BaseRecord chatConfig = OlioUtil.getFullRecord(creq.getChatConfig());
		BaseRecord promptConfig = OlioUtil.getFullRecord(creq.getPromptConfig());
		BaseRecord promptTemplate = OlioUtil.getFullRecord(creq.get("promptTemplate"));

		if(chatConfig != null && (promptConfig != null || promptTemplate != null)) {
            BaseRecord vreq = OlioUtil.getFullRecord(creq.get("session"), false);
			if(vreq != null) {
				OpenAIRequest oreq = new OpenAIRequest(vreq);
				req = oreq;
				if (alwaysApplyChatOptions) {
					/// KI-72: this is the RESUMED-SESSION emission point, and it was the one genuinely
					/// broken one. It used to call the single-arg (serviceType-fallback) form because
					/// chatConfig's connection is FK-only here (getFullRecord does not follow it) and
					/// there is no Chat instance - so neither the authoritative dialect nor the upstream
					/// family was readable, and a resumed chat against an Ollama behind a LiteLLM proxy
					/// got none of the Ollama extension parameters. Fixed by doing the same small
					/// projected by-id connection read Chat.configureChat does, so BOTH axes resolve
					/// here too. The new-session branch below constructs a Chat and was already correct.
					BaseRecord sessConn = loadProjectedConnection(user, chatConfig);
					/// MUST use the TWO-ARG resolveUpstream, i.e. the shared inference floor
					/// (applyUpstreamFloor), the same one Chat.getUpstream() applies. Passing the
					/// one-arg resolveUpstream(sessConn) here was a real regression: with dialect
					/// NULL/UNKNOWN and chatConfig.serviceType OLLAMA it returns UNKNOWN, the
					/// extension block is gated on the upstream alone, and all 113 native-Ollama
					/// connections on am7db lost num_ctx/top_k/repeat_penalty/typical_p/min_p/
					/// repeat_last_n/num_gpu/think on session resume — while the new-session path
					/// (which floors via Chat.getUpstream()) kept them. Keep the two paths agreeing.
					LLMServiceEnumType sessService = resolveServiceType(sessConn, chatConfig);
					applyChatOptions(req, chatConfig, sessService, resolveUpstream(sessConn, sessService));
				}
				/// Propagate stream from chatConfig — stored sessions may have been
				/// saved with stream=false but the chatConfig determines the intent
				try {
					req.set("stream", (boolean) chatConfig.get("stream"));
				} catch (Exception e) {
					// ignore — stream field will default
				}
			}
			if(req == null) {
				if (creq.get("setting") != null) {
					chatConfig = chatConfig.copyRecord();
					chatConfig.setValue("setting", creq.get("setting"));
				}
				chat = new Chat(user, chatConfig, promptConfig, promptTemplate);
				req = chat.getChatPrompt();
			}


		}
		return req;
	}
	
	public static Chat getChat(BaseRecord user, ChatRequest req, boolean deferRemote) {
		BaseRecord chatConfig = OlioUtil.getFullRecord(req.getChatConfig());
		BaseRecord promptConfig = OlioUtil.getFullRecord(req.getPromptConfig());
		/// Read promptTemplate from chatRequest (primary) — decoupled from chatConfig
		BaseRecord promptTemplate = OlioUtil.getFullRecord(req.get("promptTemplate"));
		Chat chat = null;
		/// Either promptConfig or promptTemplate is sufficient alongside chatConfig
		if(chatConfig != null && (promptConfig != null || promptTemplate != null)) {
			BaseRecord cchatConfig = chatConfig.copyRecord();
			if (req.get("setting") != null) {
				cchatConfig.setValue("setting", req.get("setting"));
			}
			/// apiKey now lives on the connection sub-record.  The Chat instance reads
			/// the authorizationToken via configureChat() which calls connection.get("apiKey").
			/// On a copy the vault metadata (keyId, vaultId) is absent, so the
			/// EncryptFieldProvider cannot decrypt.  Re-set apiKey on the copied
			/// connection from the already-decrypted source connection.
			try {
				BaseRecord srcConn = chatConfig.get("connection");
				BaseRecord cConn = cchatConfig.get("connection");
				if (srcConn != null && cConn != null) {
					cConn.set("apiKey", srcConn.get("apiKey"));
				}
			} catch (Exception e) {
				logger.warn("Could not propagate apiKey to chat copy connection: " + e.getMessage());
			}

			chat = new Chat(user, cchatConfig, promptConfig, promptTemplate);
			chat.setDeferRemote(deferRemote);
		}
		return chat;
	}

	public static String getCreateUserPrompt(BaseRecord user, String name) {
		BaseRecord dat = getCreatePromptData(user, name);
		IOSystem.getActiveContext().getReader().populate(dat, new String[] {FieldNames.FIELD_BYTE_STORE});
		return new String((byte[])dat.get(FieldNames.FIELD_BYTE_STORE));
	}
	
	public static BaseRecord getCreatePromptData(BaseRecord user, String name) {
		BaseRecord dir = IOSystem.getActiveContext().getPathUtil().makePath(user, ModelNames.MODEL_GROUP, "~/Chat", "DATA", user.get(FieldNames.FIELD_ORGANIZATION_ID));
		BaseRecord dat = IOSystem.getActiveContext().getRecordUtil().getRecord(user, ModelNames.MODEL_DATA, name, 0L, (long)dir.get(FieldNames.FIELD_ID), user.get(FieldNames.FIELD_ORGANIZATION_ID));
		if(dat == null) {
			dat = newPromptData(user, name, ResourceUtil.getInstance().getResource("olio/llm/chat.config.json"));
			IOSystem.getActiveContext().getRecordUtil().createRecord(dat);
		}
		return dat;
	}
	public static BaseRecord newPromptData(BaseRecord user, String name, String data) {
		BaseRecord rec = null;
		boolean error = false;
		try {
			rec = RecordFactory.model(ModelNames.MODEL_DATA).newInstance();
			IOSystem.getActiveContext().getRecordUtil().applyNameGroupOwnership(user, rec, name, "~/chat", user.get(FieldNames.FIELD_ORGANIZATION_ID));
			rec.set(FieldNames.FIELD_CONTENT_TYPE, "application/json");
			rec.set(FieldNames.FIELD_BYTE_STORE, data.getBytes(StandardCharsets.UTF_8));
		} catch (Exception e) {
			logger.error(e);
			
			error = true;
		}
		return rec;
	}
	
	/// P3-1 (LiteLLM/Langfuse convergence): resolve the effective LLM transport protocol from the
	/// SINGLE authoritative source — system.connection.dialect — falling back to the deprecated
	/// olio.llm.chatConfig.serviceType only when dialect is UNKNOWN or the connection is absent.
	///
	/// MUST be called with a connection record on which the `dialect` field is PROVABLY populated
	/// (explicitly projected / planned). The only production caller is Chat.configureChat, which
	/// loads the connection with an explicit projection that INCLUDES "dialect" immediately before
	/// calling this. Do NOT call it with an FK-only connection: dialect would silently read null and
	/// the resolver would collapse to the serviceType fallback — cosmetic, not correct. Downstream
	/// code that needs the resolved value where the connection is FK-only reads it back off the Chat
	/// instance (getServiceType()) and threads it in as the LLMServiceEnumType parameter of the
	/// method overloads below.
	///
	/// LLMServiceEnumType.LOCAL has no ConnectionDialectEnumType peer, so it survives only via the
	/// serviceType fallback path (dialect == UNKNOWN).
	/// Public since 2026-11-27 for SystemCheckUtil (Service Status), which resolves an UNKNOWN-dialect
	/// connection the same way Chat does; the same projection contract applies to that caller.
	public static LLMServiceEnumType resolveServiceType(BaseRecord connection, BaseRecord chatConfig) {
		if(connection != null) {
			ConnectionDialectEnumType dialect = connection.getEnum("dialect");
			if(dialect != null && dialect != ConnectionDialectEnumType.UNKNOWN) {
				try {
					/// Both enums share the value names UNKNOWN/OLLAMA/OPENAI/OPENAI_COMPAT; map by name.
					/// This is an enum-to-enum name mapping, not a wire-string parse — the value was
					/// already read typed via getEnum().
					return LLMServiceEnumType.valueOf(dialect.name());
				} catch(IllegalArgumentException e) {
					/// Future dialect value with no LLMServiceEnumType peer — fall through to serviceType.
					logger.warn("No LLMServiceEnumType peer for connection dialect '" + dialect.name() + "'; falling back to chatConfig.serviceType");
				}
			}
		}
		return chatConfig != null ? chatConfig.getEnum("serviceType") : null;
	}

	/// KI-72: resolve the UPSTREAM MODEL-SERVER FAMILY for a connection - what actually runs the
	/// model, as opposed to the wire dialect AM7 speaks to reach it. This is the axis that keys the
	/// Ollama extension parameters and the memory-extraction token floor, so an Ollama reached
	/// through an OpenAI-compatible proxy (LiteLLM) still gets them.
	///
	/// PRIMARY source is system.connection.upstream. When it is absent the value is INFERRED from
	/// system.connection.dialect - deliberately NOT from the deprecated olio.llm.chatConfig.serviceType.
	/// §5.1 has already decided to retire chatConfig.serviceType; making this new concept a consumer
	/// of it would give the deprecated field a fresh reason to exist.
	///
	/// THE NULL PATH IS THE PRIMARY PATH, NOT AN EDGE CASE. DBUtil.generateSchemaLine emits no DDL
	/// `default` clause for enum/string fields, so the added `upstream` column is a nullable
	/// varchar(16) with no default and EVERY pre-existing row reads SQL NULL (135 rows in am7db,
	/// 20 in am72db when this shipped). Never write code here that assumes the literal string
	/// 'UNKNOWN' is in the column.
	///
	/// MUST be called with a connection record on which `upstream` and `dialect` are PROVABLY
	/// populated (explicitly projected / planned) - the same contract as resolveServiceType. The
	/// production callers are Chat.configureChat and the resumed-session branch of
	/// getOpenAIRequest, both of which load the connection with an explicit projection that
	/// includes both fields immediately before calling this.
	static ConnectionUpstreamEnumType resolveUpstream(BaseRecord connection) {
		if(connection == null) {
			return ConnectionUpstreamEnumType.UNKNOWN;
		}
		try {
			ConnectionUpstreamEnumType upstream = connection.getEnum(FieldNames.FIELD_UPSTREAM);
			if(upstream != null && upstream != ConnectionUpstreamEnumType.UNKNOWN) {
				return upstream;
			}
			return inferFromDialect(connection.getEnum(FieldNames.FIELD_DIALECT));
		}
		catch(Exception e) {
			/// A connection record whose schema predates either field (or an unprojected read) must
			/// degrade to UNKNOWN rather than fail the chat.
			logger.debug("Could not read system.connection upstream/dialect; treating upstream as UNKNOWN: " + e.getMessage());
			return ConnectionUpstreamEnumType.UNKNOWN;
		}
	}

	/// THE SINGLE DEFINITION OF THE UPSTREAM INFERENCE FLOOR. Every call site that needs an
	/// effective upstream family MUST go through this (directly, or via the two-arg resolveUpstream
	/// below, or via Chat.getUpstream()).
	///
	/// WHY IT IS FACTORED OUT, which is the whole point: the floor originally lived only inside
	/// Chat.getUpstream(), and when a SECOND call site (the resumed-session branch of
	/// getOpenAIRequest) re-derived the upstream from the connection alone, it silently skipped the
	/// floor. Result: on a connection whose dialect is NULL/UNKNOWN and whose chatConfig.serviceType
	/// is OLLAMA — which was EVERY chatConfig-referenced connection on am7db, 113 of them — the
	/// new-session path emitted the Ollama extensions and the resumed-session path did not. Two
	/// paths, one concept, one place to change it.
	///
	/// KI-72 PROHIBITION SURVIVES THE FLOOR. The fallback is inferUpstream(resolvedService), and
	/// inferUpstream(OPENAI_COMPAT) is UNKNOWN — never OLLAMA. Moreover resolveServiceType gives a
	/// non-UNKNOWN dialect precedence over chatConfig.serviceType, so an Azure-fronting
	/// OPENAI_COMPAT connection resolves service OPENAI_COMPAT and therefore floors to UNKNOWN even
	/// if its chatConfig still claims serviceType OLLAMA. Verified by test, not assumed.
	static ConnectionUpstreamEnumType applyUpstreamFloor(ConnectionUpstreamEnumType resolved, LLMServiceEnumType resolvedService) {
		if(resolved != null && resolved != ConnectionUpstreamEnumType.UNKNOWN) {
			return resolved;
		}
		return inferUpstream(resolvedService);
	}

	/// Canonical connection-bearing resolver: the explicit system.connection.upstream when set, else
	/// the dialect inference, else the floor derived from the already-resolved service type. Use
	/// this rather than the one-arg form anywhere a resolved LLMServiceEnumType is in hand.
	static ConnectionUpstreamEnumType resolveUpstream(BaseRecord connection, LLMServiceEnumType resolvedService) {
		return applyUpstreamFloor(resolveUpstream(connection), resolvedService);
	}

	/// Load a chatConfig's system.connection by id with an explicit projection of ONLY the two
	/// protocol-resolution fields (plus the id/groupId pair PBAC needs), so resolveServiceType and
	/// resolveUpstream have their PROVABLY-projected contract satisfied at a call site that holds no
	/// Chat instance. Returns null when there is no connection reference or the read is denied, which
	/// both resolvers treat as "not asserted".
	///
	/// DELIBERATELY DOES NOT PROJECT apiKey OR serverUrl. EncryptFieldProvider decrypts apiKey on
	/// READ and nothing downstream filters it, so a record carrying it must not be created where it
	/// is not needed - this path only needs the two enums. Chat.configureChat projects them because
	/// it is the code that actually opens the connection.
	private static BaseRecord loadProjectedConnection(BaseRecord user, BaseRecord chatConfig) {
		if(user == null || chatConfig == null) {
			return null;
		}
		try {
			BaseRecord conn = chatConfig.get("connection");
			long connId = (conn != null ? conn.get(FieldNames.FIELD_ID) : 0L);
			if(connId <= 0L) {
				return null;
			}
			Query cq = QueryUtil.createQuery(ModelNames.MODEL_CONNECTION, FieldNames.FIELD_ID, connId);
			cq.setRequest(new String[] { FieldNames.FIELD_ID, FieldNames.FIELD_GROUP_ID, FieldNames.FIELD_DIALECT, FieldNames.FIELD_UPSTREAM });
			return IOSystem.getActiveContext().getAccessPoint().find(user, cq);
		}
		catch(Exception e) {
			logger.warn("Could not load the connection for chatConfig '" + chatConfig.get(FieldNames.FIELD_NAME)
				+ "'; dialect/upstream will fall back: " + e.getMessage());
			return null;
		}
	}

	/// FALLBACK ONLY - for the no-connection and LOCAL cases, where there is no system.connection to
	/// read `upstream` off. Derives the upstream family from an already-resolved LLMServiceEnumType
	/// using the same mapping inferFromDialect applies to a dialect. Used by the 3-arg
	/// applyChatOptions delegate (so no existing caller changes behaviour) and by Chat.getUpstream()
	/// for instances configured with setServiceType() and no connection.
	///
	/// OPENAI_COMPAT -> UNKNOWN IS MANDATORY AND IS THE KI-72 PROHIBITION. It must NEVER infer
	/// OLLAMA: that dialect also fronts Azure OpenAI and any other OpenAI-compatible endpoint, which
	/// would then be sent Ollama-only parameters. Asserting OLLAMA behind a proxy is an explicit
	/// operator act via system.connection.upstream, never an inference.
	public static ConnectionUpstreamEnumType inferUpstream(LLMServiceEnumType service) {
		if(service == null) {
			return ConnectionUpstreamEnumType.UNKNOWN;
		}
		switch(service) {
			case OLLAMA:
				return ConnectionUpstreamEnumType.OLLAMA;
			case OPENAI:
				return ConnectionUpstreamEnumType.OPENAI;
			/// OPENAI_COMPAT, LOCAL, UNKNOWN
			default:
				return ConnectionUpstreamEnumType.UNKNOWN;
		}
	}

	/// Dialect -> upstream-family inference, identical in mapping to inferUpstream(LLMServiceEnumType).
	/// Kept private: the public fallback takes the resolved service type, and the connection-bearing
	/// path goes through resolveUpstream.
	private static ConnectionUpstreamEnumType inferFromDialect(ConnectionDialectEnumType dialect) {
		if(dialect == null) {
			return ConnectionUpstreamEnumType.UNKNOWN;
		}
		switch(dialect) {
			case OLLAMA:
				return ConnectionUpstreamEnumType.OLLAMA;
			case OPENAI:
				return ConnectionUpstreamEnumType.OPENAI;
			/// OPENAI_COMPAT, UNKNOWN - see the KI-72 prohibition on inferUpstream.
			default:
				return ConnectionUpstreamEnumType.UNKNOWN;
		}
	}

	/// TEMPORARY - this should be a chat configuration option to indicate API nuances like this
	///
	/// Single-arg form: uses the deprecated chatConfig.serviceType directly (the P3-1 derived
	/// fallback), because at a bare chatConfig the connection sub-record is FK-only and its dialect
	/// is not readable here. Callers that hold a resolved dialect — a Chat instance's
	/// getServiceType() — MUST use the two-arg overload so system.connection.dialect stays the
	/// single authority.
	public static String getMaxTokenField(BaseRecord cfg) {
		return getMaxTokenField(cfg, cfg != null ? cfg.getEnum("serviceType") : null);
	}

	public static String getMaxTokenField(BaseRecord cfg, LLMServiceEnumType service) {
		String maxTokenField = "max_tokens";
		if(cfg == null) {
			return maxTokenField;
		}
		String modelName = cfg.get("model");
		if(modelName == null) {
			return maxTokenField;
		}
		if(modelName.startsWith("o")) {
			maxTokenField = "max_completion_tokens";
		}
		else if(modelName.startsWith("gpt-5")) {
			maxTokenField = "";
		}
		else if(service == LLMServiceEnumType.OLLAMA) {
			maxTokenField = "num_ctx";
		}
		else {
			maxTokenField = "max_tokens";
		}
		return maxTokenField;
	}

	/// Field to receive a per-call OUTPUT cap (title 200, scene 256, keyframe 1024, evaluator caps).
	/// Same resolution as getMaxTokenField, except when that resolves to `num_ctx` (native Ollama):
	/// `num_ctx` is the context window, not an output limit, and since the wire-shape fix it is
	/// honored inside `options` — writing 200 there shrank the model's context to 200 tokens and
	/// forced a reload per call (measured 2026-09-28, qwen3:8b). On that dialect the cap goes to
	/// `max_tokens` instead: it is NOT an Ollama key and never rides the native wire under that name,
	/// but Chat.chatInternal keeps it on the native wire copy and nestNativeOllamaOptions relocates it
	/// to `options.num_predict` — Ollama's real output cap. This is the same translation LiteLLM
	/// performs for the proxied path (max_tokens -> num_predict), so the two Ollama paths now cap
	/// identically. Until 2026-10-07 this returned "" for native Ollama and every per-call cap was
	/// inert there (recorded at the time as Stephen's call; reversed under the KI-72 follow-up that
	/// directed the cap to reach Ollama). TestUpstreamWireEmission caseC / caseD / caseM1.
	public static String getOutputCapField(BaseRecord cfg, LLMServiceEnumType service) {
		String field = getMaxTokenField(cfg, service);
		if("num_ctx".equals(field)) {
			return "max_tokens";
		}
		return field;
	}

	public static String getPresencePenaltyField(BaseRecord cfg) {
		String presencePenField = "presence_penalty";
		if(cfg == null) {
			return presencePenField;
		}
		String modelName = cfg.get("model");
		if(modelName == null) {
			return presencePenField;
		}
		if(modelName.startsWith("gpt-5")) {
			presencePenField = "";
		}

		return presencePenField;
	}

	/// gpt-5 and o-series ("o1", "o3", ...) reasoning models only support the
	/// default sampling parameters and reject a custom temperature/top_p/
	/// frequency_penalty with HTTP 400 ("Unsupported value: 'temperature' does
	/// not support 0.9 with this model. Only the default (1) value is supported.").
	/// Ollama and other OpenAI-compatible models accept them. Mirrors the model
	/// nuance handling in getMaxTokenField / getPresencePenaltyField.
	///
	/// Single-arg form: uses the deprecated chatConfig.serviceType directly, for callers holding a
	/// bare chatConfig and no resolved dialect (same shape as getMaxTokenField's single-arg form).
	public static boolean supportsSamplingParams(BaseRecord cfg) {
		return supportsSamplingParams(cfg, cfg != null ? cfg.getEnum("serviceType") : null);
	}

	/// Two-arg form: takes the resolved WIRE DIALECT. Kept so no existing caller changes behaviour -
	/// it delegates with the upstream family INFERRED from that dialect, which is exactly what this
	/// method did implicitly before the upstream axis existed (inferUpstream(OLLAMA) == OLLAMA, and
	/// inferUpstream(OPENAI_COMPAT) == UNKNOWN, never OLLAMA).
	public static boolean supportsSamplingParams(BaseRecord cfg, LLMServiceEnumType service) {
		return supportsSamplingParams(cfg, service, inferUpstream(service));
	}

	/// KI-72 (fifth re-key site): the short-circuit belongs to the UPSTREAM MODEL-SERVER FAMILY, not
	/// to the wire dialect. It exists because the gpt-5/o-series test below is a heuristic about
	/// OPENAI REASONING MODELS, matched against the model STRING - and an Ollama model accepts
	/// temperature/top_p/frequency_penalty whatever its tag begins with. Keyed on the dialect, a
	/// PROXIED Ollama model whose tag starts with "o" (olmo, openchat, orca-mini) or "gpt-5" had
	/// those three parameters silently stripped by Chat.chatInternal and ran at the server defaults.
	///
	/// The dialect is deliberately NOT consulted here any more: whether a model tolerates a custom
	/// temperature is a property of the model server, not of the door AM7 knocked on. An
	/// OPENAI_COMPAT connection with no asserted upstream resolves UNKNOWN and therefore still falls
	/// through to the prefix check, which is the KI-72 prohibition - that dialect also fronts Azure,
	/// whose gpt-5 deployments reject a non-default temperature outright.
	///
	/// `service` IS CURRENTLY UNCONSULTED, and that is the point of the fix rather than an oversight:
	/// no decision here is transport-shaped any more. It is kept in the signature for symmetry with
	/// the four-arg applyChatOptions (both-axes form) and so the two-arg overload has something to
	/// delegate; do not read its presence as meaning the dialect still participates.
	public static boolean supportsSamplingParams(BaseRecord cfg, LLMServiceEnumType service, ConnectionUpstreamEnumType upstream) {
		if(cfg == null) {
			return true;
		}
		String modelName = cfg.get("model");
		if(modelName == null) {
			return true;
		}
		if(upstream == ConnectionUpstreamEnumType.OLLAMA) {
			return true;
		}
		return !(modelName.startsWith("gpt-5") || modelName.startsWith("o"));
	}

	/// Extract a human-readable message from an LLM provider's HTTP error body.
	/// OpenAI/Azure return {"error":{"message":..,"code":..,"param":..}} (often
	/// pretty-printed across several lines). Falls back to the raw (truncated)
	/// body when it isn't the expected shape so the caller always gets something
	/// actionable rather than a null/blocked response.
	@SuppressWarnings("unchecked")
	public static String extractLLMError(String body, int statusCode) {
		String prefix = "LLM call failed (HTTP " + statusCode + ")";
		if(body == null || body.trim().isEmpty()) {
			return prefix;
		}
		try {
			Map<String, Object> parsed = JSONUtil.importObject(body, Map.class);
			if(parsed != null) {
				Object err = parsed.get("error");
				if(err instanceof Map) {
					Map<String, Object> em = (Map<String, Object>) err;
					Object msg = em.get("message");
					Object code = em.get("code");
					if(msg != null) {
						return prefix + ": " + msg + (code != null ? " [" + code + "]" : "");
					}
				}
				else if(err instanceof String) {
					return prefix + ": " + err;
				}
				Object msg = parsed.get("message");
				if(msg != null) {
					return prefix + ": " + msg;
				}
			}
		} catch(Exception e) {
			logger.debug("extractLLMError: could not parse error body: " + e.getMessage());
		}
		String trimmed = body.trim();
		if(trimmed.length() > 500) {
			trimmed = trimmed.substring(0, 500) + "...";
		}
		return prefix + ": " + trimmed;
	}

	public static void applyChatOptions(OpenAIRequest req, BaseRecord cfg) {
		applyChatOptions(req, cfg, cfg != null ? cfg.getEnum("serviceType") : null);
	}

	/// Two-arg form (P3-1): the effective transport protocol is passed in, resolved from
	/// system.connection.dialect at the single convergence point (Chat.configureChat) and threaded
	/// here via the Chat instance's getServiceType(). Prefer this over the single-arg form wherever a
	/// resolved dialect is available, so dialect stays the single authority instead of the deprecated
	/// chatConfig.serviceType.
	///
	/// KI-72: delegates with the upstream family INFERRED from the resolved dialect, which is exactly
	/// what this method did implicitly before the upstream axis existed - so no existing caller
	/// changes behaviour. A caller that holds a real system.connection.upstream (Chat.getUpstream(),
	/// or the resumed-session branch of getOpenAIRequest) must use the four-arg form below, or an
	/// Ollama behind a LiteLLM proxy silently loses its extension parameters again.
	public static void applyChatOptions(OpenAIRequest req, BaseRecord cfg, LLMServiceEnumType resolvedService) {
		applyChatOptions(req, cfg, resolvedService, inferUpstream(resolvedService));
	}

	/// Four-arg form (KI-72): takes BOTH axes.
	///  - resolvedService is the WIRE DIALECT and keeps owning transport-shaped decisions (which
	///    token field to use, whether sampling params are supported).
	///  - resolvedUpstream is the MODEL-SERVER FAMILY and owns the Ollama extension parameters, so
	///    they survive an Ollama reached through an OpenAI-compatible proxy.
	public static void applyChatOptions(OpenAIRequest req, BaseRecord cfg, LLMServiceEnumType resolvedService, ConnectionUpstreamEnumType resolvedUpstream) {
		String modelName = null;
		BaseRecord opts = null;
		LLMServiceEnumType serviceType = (resolvedService != null) ? resolvedService : LLMServiceEnumType.OPENAI;
		ConnectionUpstreamEnumType upstream = (resolvedUpstream != null) ? resolvedUpstream : ConnectionUpstreamEnumType.UNKNOWN;

		if(cfg != null) {
			modelName = cfg.get("model");
			opts = cfg.get("chatOptions");
		}
		try {
			req.setModel(modelName);
			double temperature = 0.9;
			double top_p = 0.5;
			double frequency_penalty = 0.0;
			double presence_penalty = 0.0;
			int max_tokens = 4096;
			int num_ctx = 8192;
			int seed = 0;
			if(opts != null) {
				temperature = opts.get("temperature");
				top_p = opts.get("top_p");
				frequency_penalty = opts.get("frequency_penalty");
				presence_penalty = opts.get("presence_penalty");
				/// Don't let a missing/zero option overwrite the sensible
				/// default — older chatOptions records pre-dating these
				/// fields return 0 from opts.get for unset primitives,
				/// which then bypasses the `> 0` guard further down and
				/// the value never reaches the request.
				int optMax = opts.get("max_tokens");
				if(optMax > 0) max_tokens = optMax;
				int optNumCtx = opts.get("num_ctx");
				if(optNumCtx > 0) num_ctx = optNumCtx;
				seed = opts.get("seed");
			}
			req.set("temperature", temperature);
			req.set("top_p", top_p);
			req.set("frequency_penalty", frequency_penalty);
			req.set("presence_penalty", presence_penalty);
			if(seed != 0) {
				req.set("seed", seed);
			}

			/// Use service-type-aware max token field (resolved dialect threaded in)
			String tokField = getMaxTokenField(cfg, serviceType);
			if(tokField != null && tokField.length() > 0) {
				int tokValue = (serviceType == LLMServiceEnumType.OLLAMA) ? num_ctx : max_tokens;
				req.set(tokField, tokValue);
			}

			/// Ollama is consumed via its OpenAI-compatible endpoint — the request
			/// body shape is OpenAI's, just to a different URL. There is no
			/// `options` sub-object; Ollama-specific extensions (top_k, min_p,
			/// repeat_penalty, typical_p, repeat_last_n, num_gpu, think) ride at
			/// the top level alongside temperature/top_p/num_ctx.
			///
			/// Previous version constructed an `options` sub-object via
			/// RecordFactory.newInstance(MODEL_CHAT_OPTIONS), which auto-populated
			/// with the model's default values, then copied only a few fields
			/// from the user's config — so user customizations of temperature,
			/// top_p, num_ctx, max_tokens, etc. were silently overridden by the
			/// defaults appearing in `options`. The sub-object itself was also
			/// noise the Ollama OpenAI endpoint ignores.
			///
			/// Strip any stray `options` sub-object that may have been set
			/// earlier, then promote the Ollama-specific extensions to the top
			/// level of the request.
			///
			/// KI-72: gated on the UPSTREAM MODEL-SERVER FAMILY, not on the wire dialect. These are
			/// properties of the thing running the model, so an Ollama reached through an
			/// OpenAI-compatible proxy (LiteLLM) must still receive them, while a genuine
			/// Azure/OpenAI endpoint behind the same OPENAI_COMPAT dialect must not.
			///
			/// 2026-10-07: a chatConfig created over REST WITHOUT a chatOptions record (opts == null)
			/// used to skip this block entirely, so an Ollama upstream received NONE of its extensions
			/// (no top_k/repeat_penalty/min_p/repeat_last_n, no explicit think, no num_ctx on the
			/// proxied path) and ran at whatever the server or proxy defaulted to. Materialise an
			/// IN-MEMORY olio.llm.chatOptions at its schema defaults for this request only - the
			/// chatConfig record is NOT mutated and nothing is persisted. Deliberately scoped to the
			/// Ollama-extension block: the OpenAI-shaped parameters above keep their long-standing
			/// hard-coded fallbacks (temperature 0.9 / top_p 0.5), so a null-chatOptions config on an
			/// Azure/OpenAI connection behaves exactly as before. TestUpstreamWireEmission caseK1/K2.
			if(upstream == ConnectionUpstreamEnumType.OLLAMA) {
				if(opts == null) {
					opts = RecordFactory.newInstance(OlioModelNames.MODEL_CHAT_OPTIONS);
					logger.info("chatConfig has no chatOptions; applying in-memory schema defaults for the Ollama upstream extensions (record not modified)");
				}
				applyOllamaUpstreamOptions(req, opts, num_ctx, max_tokens);
			}

		}
		catch (ModelNotFoundException | FieldException | ValueException ex) {
			logger.error("Error applying chat options: " + ex.getMessage());
		}
	}

	/// Ollama's own documented default for repeat_penalty (Modelfile PARAMETER default 1.1). Emitted
	/// explicitly on an Ollama upstream when chatOptions carries no positive value, so the wire never
	/// leaves the parameter to be DERIVED by a proxy - see the frequency_penalty note in
	/// Chat.chatInternal (LiteLLM's ollama_chat maps frequency_penalty onto options.repeat_penalty).
	public static final double OLLAMA_DEFAULT_REPEAT_PENALTY = 1.1;

	/// KI-72: the Ollama extension parameters, keyed on the UPSTREAM family rather than the wire
	/// dialect. Extracted verbatim from applyChatOptions so the one emission point serves both the
	/// native Ollama path and the proxied (OPENAI_COMPAT dialect + upstream=OLLAMA) path.
	static void applyOllamaUpstreamOptions(OpenAIRequest req, BaseRecord opts, int num_ctx, int max_tokens) throws FieldException, ValueException, ModelNotFoundException {
		try { req.set("options", null); } catch (Exception ignore) { /* field may not exist */ }
		/// KI-72: emit num_ctx here as well. On the NATIVE Ollama path it already arrives via the
		/// shared tokField route (getMaxTokenField returns "num_ctx" for a native OLLAMA dialect),
		/// but that route is dialect-keyed and deliberately left alone - so on the PROXIED path
		/// (OPENAI_COMPAT dialect, upstream OLLAMA) tokField is "max_tokens" and num_ctx would
		/// otherwise never be sent at all. Setting it twice on the native path is idempotent.
		if(num_ctx > 0) req.set("num_ctx", num_ctx);
		/// max_tokens caps the response length — distinct from num_ctx
		/// (context window). The shared tokField path sends num_ctx for
		/// Ollama; we must additionally send max_tokens so generation
		/// terminates at the user-configured cap instead of running
		/// unbounded.
		///
		/// HOW IT REACHES THE WIRE (2026-10-07, KI-72 follow-up): on the PROXIED path (OPENAI_COMPAT
		/// dialect + upstream OLLAMA) tokField is "max_tokens", it survives Chat.chatInternal's
		/// token-field prune, and LiteLLM maps it onto Ollama's options.num_predict. On the NATIVE
		/// path tokField is "num_ctx", and until 2026-10-07 "max_tokens" stayed in the prune list and
		/// was stripped - so this set never took effect there (caseC pinned that). chatInternal now
		/// keeps max_tokens on the native wire copy and nestNativeOllamaOptions relocates it to
		/// options.num_predict, so both Ollama paths cap generation at this value.
		if(max_tokens > 0) req.set("max_tokens", max_tokens);
		int top_k = opts.get("top_k");
		if(top_k > 0) req.set("top_k", top_k);
		/// repeat_penalty is ALWAYS emitted explicitly on an Ollama upstream (2026-10-07). A chatOptions
		/// value <= 0 means "unset" (older rows pre-dating the field), and the previous `> 0` guard then
		/// sent nothing - which on the PROXIED path let LiteLLM's ollama_chat DERIVE options.repeat_penalty
		/// from frequency_penalty (0.0 -> repeat_penalty 0.0 = reward repetition -> `<think>` loops; see
		/// Chat.chatInternal, which now also prunes frequency/presence_penalty on that path). Falling back
		/// to Ollama's own default keeps the native path semantically unchanged and makes the proxied
		/// wire deterministic. TestUpstreamWireEmission caseH1 / caseL1.
		double repeat_penalty = opts.get("repeat_penalty");
		req.set("repeat_penalty", (repeat_penalty > 0.0) ? repeat_penalty : OLLAMA_DEFAULT_REPEAT_PENALTY);
		/// `typical_p` IS DELIBERATELY NOT EMITTED. Ollama REMOVED the parameter; it is dead on every
		/// upstream (Azure never accepted it either), so there is nothing left to send it to.
		///
		/// WHERE IT IS FATAL, MEASURED 2026-09-23 — and the distinction matters, because an earlier
		/// revision of this comment got it wrong:
		///     PROXIED  (OPENAI_COMPAT -> LiteLLM -> ollama_chat), typical_p top-level
		///         -> HTTP 400 litellm.BadRequestError: Ollama_chatException -
		///            {"error":"typical_p is no longer supported"}
		///         LiteLLM translates recognised sampling params into Ollama's native `options`
		///         object, and inside `options` the removed parameter is REJECTED.
		///     NATIVE   (AM7 -> ollama /api/chat), typical_p top-level  -> HTTP 200, IGNORED.
		///         This block writes the extensions at the TOP LEVEL, and Ollama silently drops
		///         unknown top-level keys. Replaying AM7's real captured wire body against a live
		///         0.34.2 returned 200 both with and without typical_p.
		///     DIRECT, inside options: {"options":{"typical_p":..}} -> HTTP 400 on 0.34.2, 200 on 0.17.0.
		/// So the observed breakage is the PROXIED path. The native path was never at risk from this
		/// parameter, and upgrading an older Ollama does not change that.
		///
		/// Version spread that hid it: 0.17.0 accepted typical_p anywhere; 0.34.2 rejects it inside
		/// `options`. Every OTHER extension below (num_ctx, top_k, repeat_penalty, min_p,
		/// repeat_last_n, num_gpu, num_predict, think) was probed individually on 0.34.2 and accepted,
		/// so typical_p is the only casualty and the rest stay.
		///
		/// Removing the emission is necessary but NOT sufficient on its own: a session persisted
		/// before this change still carries typical_p on its own record, and getPrunedRequest ->
		/// toFullString would serialize it (13 such sessions on am7db carry 0.8). Chat.chatInternal
		/// therefore also prunes it from the wire copy unconditionally. Both halves are required.
		double min_p = opts.get("min_p");
		if(min_p > 0.0) req.set("min_p", min_p);
		int repeat_last_n = opts.get("repeat_last_n");
		if(repeat_last_n > 0) req.set("repeat_last_n", repeat_last_n);
		int num_gpu = opts.get("num_gpu");
		if(num_gpu > 0) req.set("num_gpu", num_gpu);
		/// `think` is emitted EXPLICITLY, true or false, on every Ollama upstream (2026-10-07).
		///
		/// The earlier version only wrote it when truthy, on the belief that `think:false` made
		/// non-thinking models reject the request. That belief was already contradicted in practice:
		/// olio.llm.openai.openaiRequest declares `think` with "default": false, new OpenAIRequest()
		/// materialises it, RecordSerializer always writes a non-null BOOLEAN, and Chat.chatInternal keeps
		/// the field on any Ollama upstream - so `think:false` has ridden every native and proxied
		/// Ollama wire for months (TestUpstreamWireEmission caseA1/C/I1 assert exactly that). Ollama only
		/// demands the thinking capability when the value is TRUE. What the truthy-only write actually
		/// did was make the emitted value depend on which code path built the request (a DESERIALIZED
		/// resumed session without the field sent nothing). Writing the chatOptions value explicitly
		/// makes the wire deterministic: false means "thinking off" on hybrid reasoning models such as
		/// qwen3, true requests it. Chat.chatInternal prunes the field on every non-Ollama upstream.
		boolean think = opts.get("think");
		req.set("think", think);
	}

	/// Sampling/context keys that native Ollama /api/chat reads ONLY from its `options` sub-object.
	/// Top-level copies are silently ignored (measured against Ollama 0.34.3, 2026-09-28). `think` is
	/// NOT in this list — it is honored at the top level and stays there. `typical_p` is NOT in this
	/// list either: it is pruned off the wire copy before this runs, and inside `options` Ollama 0.34.x
	/// rejects it with HTTP 400 (see applyOllamaUpstreamOptions). `max_tokens` is not an Ollama key
	/// (Ollama's is `num_predict`) and is not listed here: nestNativeOllamaOptions RENAMES it to
	/// `options.num_predict` (2026-10-07, KI-72 follow-up) rather than moving it under its own name.
	///
	/// `num_gpu` is deliberately NOT relocated. Inside `options` Ollama reads it as the number of
	/// model layers to offload to the GPU. olio.llm.chatOptions USED to default it to 1, so every
	/// persisted row pinned the model to ONE GPU layer: measured 2026-09-28 on the DGX Spark,
	/// gpt-oss:120b loaded 1.9 of 61.9 GiB into VRAM and every chunk extraction hit the 305s latch.
	/// The native path dodged that only because the top level is ignored; the PROXIED path did not —
	/// LiteLLM copies a top-level num_gpu into Ollama `options` (measured 2026-10-02: qwen3:8b via
	/// LiteLLM at num_gpu:1 loaded 11% into VRAM, absent → 100%). The chatOptions default is now 0,
	/// which the `> 0` guard above never emits and openaiRequest's own default-0 keeps off the wire,
	/// so Ollama sees no key and offloads everything that fits. Nesting it here remains unnecessary.
	static final List<String> NATIVE_OLLAMA_OPTION_KEYS = Arrays.asList(
		"num_ctx", "temperature", "top_p", "top_k", "min_p", "repeat_penalty", "repeat_last_n",
		"frequency_penalty", "presence_penalty", "seed"
	);

	/// Native OLLAMA dialect only: move every NATIVE_OLLAMA_OPTION_KEYS member present at the top
	/// level of the serialized wire body into the `options` object, merging with whatever `options`
	/// already carries (PictureBookUtil puts think:false there). Nothing else in the body is touched:
	/// no message content or order, no top-level `think`, no `model`/`stream`. Operates on the
	/// serialized JSON rather than nesting a typed olio.llm.chatOptions record on the request because
	/// RecordSerializer omits INT/DOUBLE fields equal to the model's SCHEMA default, which would
	/// silently drop the most common configured values (num_ctx 8192, repeat_penalty 1.2, ...).
	/// Returns the input unchanged if it is not a JSON object or cannot be parsed.
	///
	/// `max_tokens` (2026-10-07, KI-72 follow-up): a top-level `max_tokens` is RENAMED to
	/// `options.num_predict` - Ollama's output cap - and removed from the top level, where it is not an
	/// Ollama key. This mirrors what LiteLLM does for the proxied path, so a chatOptions.max_tokens (or
	/// a per-call cap from getOutputCapField) now bounds generation identically on both Ollama paths.
	/// A `max_tokens` equal to the openaiRequest schema default never reaches this method
	/// (RecordSerializer skips default-valued INT fields), which again matches the proxied wire.
	static String nestNativeOllamaOptions(String ser) {
		if (ser == null) return null;
		try {
			ObjectMapper mapper = new ObjectMapper();
			JsonNode root = mapper.readTree(ser);
			if (root == null || !root.isObject()) return ser;
			ObjectNode obj = (ObjectNode) root;
			ObjectNode options = null;
			JsonNode existing = obj.get("options");
			if (existing != null && existing.isObject()) {
				options = (ObjectNode) existing;
			}
			boolean moved = false;
			for (String key : NATIVE_OLLAMA_OPTION_KEYS) {
				JsonNode val = obj.get(key);
				if (val == null || val.isNull()) continue;
				if (options == null) {
					options = mapper.createObjectNode();
				}
				options.set(key, val);
				obj.remove(key);
				moved = true;
			}
			JsonNode cap = obj.get("max_tokens");
			if (cap != null && cap.isNumber() && cap.asInt() > 0) {
				if (options == null) {
					options = mapper.createObjectNode();
				}
				options.put("num_predict", cap.asInt());
				obj.remove("max_tokens");
				moved = true;
			}
			if (moved) {
				obj.set("options", options);
				return mapper.writerWithDefaultPrettyPrinter().writeValueAsString(obj);
			}
			return ser;
		}
		catch (Exception e) {
			logger.error("Failed to nest native Ollama options; sending body unchanged: " + e.getMessage());
			return ser;
		}
	}

	/// Tier B4 (2026-10-07): put a structured `metadata` OBJECT on the serialized wire body. Operates on
	/// the JSON string for the same reason nestNativeOllamaOptions does — the request model carries no
	/// object-typed `metadata` field (a string-typed one was removed as dead schema, P3-2) and Langfuse
	/// consumes ONLY a JSON object here. Merges into an existing `metadata` object if one is present
	/// (none is today), never overwriting keys the caller already placed. Returns the input unchanged
	/// when `metadata` is null/empty or the body is not a JSON object, so a body with nothing to trace
	/// is byte-identical. The dialect gate (OPENAI_COMPAT only) lives at the call site in
	/// Chat.chatInternal; this method is dialect-agnostic on purpose so the unit test can drive it.
	static String injectTracingMetadata(String ser, Map<String, String> metadata) {
		if (ser == null || metadata == null || metadata.isEmpty()) return ser;
		try {
			ObjectMapper mapper = new ObjectMapper();
			JsonNode root = mapper.readTree(ser);
			if (root == null || !root.isObject()) return ser;
			ObjectNode obj = (ObjectNode) root;
			ObjectNode meta;
			JsonNode existing = obj.get("metadata");
			if (existing != null && existing.isObject()) {
				meta = (ObjectNode) existing;
			}
			else {
				meta = mapper.createObjectNode();
			}
			boolean added = false;
			for (Map.Entry<String, String> e : metadata.entrySet()) {
				if (e.getKey() == null || e.getValue() == null || meta.has(e.getKey())) continue;
				meta.put(e.getKey(), e.getValue());
				added = true;
			}
			if (!added) return ser;
			obj.set("metadata", meta);
			return mapper.writerWithDefaultPrettyPrinter().writeValueAsString(obj);
		}
		catch (Exception e) {
			logger.error("Failed to inject tracing metadata; sending body unchanged: " + e.getMessage());
			return ser;
		}
	}

	public static final List<String> IGNORE_FIELDS = Arrays.asList(FieldNames.FIELD_ID, FieldNames.FIELD_OBJECT_ID, FieldNames.FIELD_GROUP_ID, FieldNames.FIELD_GROUP_PATH, FieldNames.FIELD_OWNER_ID, FieldNames.FIELD_URN, FieldNames.FIELD_ORGANIZATION_ID, FieldNames.FIELD_ORGANIZATION_PATH);
	public static OpenAIRequest getPrunedRequest(OpenAIRequest inReq) {
		return getPrunedRequest(inReq, IGNORE_FIELDS);
	}
	
	public static OpenAIRequest getPrunedRequest(OpenAIRequest inReq, List<String> ignoreFields) {

		List<String> flds = inReq.getFields().stream().map(f -> f.getName()).filter(f -> !ignoreFields.contains(f)).collect(Collectors.toList());
		OpenAIRequest outReq = OpenAIRequest.importRecord(inReq.copyRecord(flds.toArray(new String[0])).toFullString());
		outReq.setMessages(
				outReq.getMessages().stream().filter(m -> (m.isPruned() == false)).collect(Collectors.toList()));

		return outReq;
	}
	
	/// Overload that accepts an explicit start index for scoping the content window
	/// (e.g. to only include messages since the last keyframe).
	public static List<String> getFormattedChatHistory(OpenAIRequest req, BaseRecord chatConfig, int startIndex) {
		return getFormattedChatHistoryFrom(req, chatConfig, startIndex);
	}

	public static List<String> getFormattedChatHistory(OpenAIRequest req, BaseRecord chatConfig, int pruneSkip, boolean full) {
		return getFormattedChatHistoryFrom(req, chatConfig, full ? 0 : (pruneSkip + 2));
	}

	/// Range-bounded variant: formats messages from startIndex (inclusive) to endIndex (exclusive).
	/// If endIndex <= 0 or > message count, reads to the end.
	public static List<String> getFormattedChatHistory(OpenAIRequest req, BaseRecord chatConfig, int startIndex, int endIndex) {
		int end = (endIndex > 0 && endIndex < req.getMessages().size()) ? endIndex : req.getMessages().size();
		return getFormattedChatHistoryRange(req, chatConfig, startIndex, end);
	}

	private static List<String> getFormattedChatHistoryFrom(OpenAIRequest req, BaseRecord chatConfig, int startIndex) {
		return getFormattedChatHistoryRange(req, chatConfig, startIndex, req.getMessages().size());
	}

	private static List<String> getFormattedChatHistoryRange(OpenAIRequest req, BaseRecord chatConfig, int startIndex, int endIndex) {
		List<String> buff = new ArrayList<>();
		for (int i = startIndex; i < endIndex; i++) {
			OpenAIMessage msg = req.getMessages().get(i);
			String cont = msg.getContent();
			/// OI-14: Skip keyframe messages (MCP format and legacy text format)
			if (cont != null && cont.contains("<mcp:context") && cont.contains("/keyframe/")) {
				continue;
			}
			/// Legacy: skip old (KeyFrame: messages still present in existing histories
			if (cont != null && cont.startsWith("(KeyFrame")) {
				continue;
			}
			if(cont != null) {
				/// Strip MCP blocks (reminders, keyframes, etc.)
				cont = McpContextParser.stripAll(cont);
				/// Legacy: strip old (Reminder: text still present in existing histories
				int remIdx = cont.indexOf("(Reminder");
				if (remIdx > -1) {
					cont = cont.substring(0, remIdx).trim();
				}
			}
			String name = null;
			boolean isUser = msg.getRole().equals(Chat.userRole);
			if (chatConfig != null) {
				String parm = "systemCharacter";
				if (isUser)
					parm = "userCharacter";
				name = chatConfig.get(parm + ".firstName");
			}
			String charPos = "#1";
			if (msg.getRole().equals(Chat.userRole)) {
				charPos = "#2";
			}
			buff.add("(" + charPos + (name != null ? " " + name : "") + "): " + cont);
		}
		return buff;
	}

	
}
