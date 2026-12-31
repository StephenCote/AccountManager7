package org.cote.accountmanager.console.actions;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.Random;

import org.apache.commons.cli.CommandLine;
import org.apache.commons.cli.Options;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.cote.accountmanager.exceptions.FieldException;
import org.cote.accountmanager.exceptions.ModelNotFoundException;
import org.cote.accountmanager.exceptions.ReaderException;
import org.cote.accountmanager.exceptions.ValueException;
import org.cote.accountmanager.io.IOSystem;
import org.cote.accountmanager.io.Query;
import org.cote.accountmanager.io.QueryUtil;
import org.cote.accountmanager.io.Queue;
import org.cote.accountmanager.olio.ApparelUtil;
import org.cote.accountmanager.olio.InteractionUtil;
import org.cote.accountmanager.olio.ItemUtil;
import org.cote.accountmanager.olio.NarrativeUtil;
import org.cote.accountmanager.olio.OlioContext;
import org.cote.accountmanager.olio.OlioContextUtil;
import org.cote.accountmanager.olio.OlioException;
import org.cote.accountmanager.olio.OlioUtil;
import org.cote.accountmanager.olio.ProfileUtil;
import org.cote.accountmanager.olio.WorldUtil;
import org.cote.accountmanager.olio.llm.Chat;
import org.cote.accountmanager.olio.llm.ChatParticipants;
import org.cote.accountmanager.olio.llm.ChatLibraryUtil;
import org.cote.accountmanager.olio.llm.ChatUtil;
import org.cote.accountmanager.olio.llm.ESRBEnumType;
import org.cote.accountmanager.olio.llm.LLMServiceEnumType;
import org.cote.accountmanager.olio.llm.OpenAIRequest;
import org.cote.accountmanager.olio.llm.PromptUtil;
import org.cote.accountmanager.olio.schema.OlioFieldNames;
import org.cote.accountmanager.olio.schema.OlioModelNames;
import org.cote.accountmanager.olio.sd.SDAPIEnumType;
import org.cote.accountmanager.olio.sd.SDUtil;
import org.cote.accountmanager.personality.CompatibilityEnumType;
import org.cote.accountmanager.personality.MBTIUtil;
import org.cote.accountmanager.record.BaseRecord;
import org.cote.accountmanager.record.RecordFactory;
import org.cote.accountmanager.schema.FieldNames;
import org.cote.accountmanager.schema.ModelNames;
import org.cote.accountmanager.schema.type.ConnectionDialectEnumType;
import org.cote.accountmanager.schema.type.RoleEnumType;
import org.cote.accountmanager.util.FileUtil;
import org.cote.accountmanager.util.JSONUtil;
import org.cote.accountmanager.util.LibraryUtil;
import org.cote.accountmanager.util.ServerConfigUtil;
import org.cote.accountmanager.exceptions.ServiceDisabledException;

public class OlioAction extends CommonAction implements IAction{
	public static final Logger logger = LogManager.getLogger(OlioAction.class);
	public OlioAction() {
		
	}
	public void addOptions(Options options) {
		
		options.addOption("episode", true, "Episodic configuration");
		options.addOption("episodeNumber", true, "Episodic configuration");
		options.addOption("reimage", true, "Bit to regenerate SD images");
		options.addOption("refigure", true, "Bit to regenerate SD figurines");
		options.addOption("style", true, "Bit used to adjust style elements, such as image generation style");
		options.addOption("bodyStyle", true, "Bit used to adjust image generation style for body camera");
		options.addOption("hires", false, "Bit to generate a higher resolution SD image");
		options.addOption("seed", true, "Seed to be used for SD images");
		options.addOption("wearable", true, "Wearables");
		options.addOption(OlioFieldNames.FIELD_QUALITIES, true, "Qualities");
		options.addOption(OlioFieldNames.FIELD_STATISTICS, true, "Statistics");
		options.addOption(FieldNames.FIELD_PERSONALITY, true, "Personality");
		options.addOption("person", true, "Person");
		options.addOption("chat", false, "Start chat console");
		options.addOption("chat2", false, "Start chat console");
		options.addOption("session", true, "Name of a session to use with a chat conversation");
		options.addOption("outfit", true, "Create outfit");
		options.addOption("olio", false, "Load the Olio Context");
		options.addOption("party", false, "Generic bit to restrict parties");
		options.addOption("show", false, "Generic bit");
		options.addOption("showSD", false, "Generic bit to show stable-diffusion prompt");
		options.addOption("checkpoint", true, "Name of SD Model Checkpoint");
		options.addOption("vae", true, "Name of SD Modeler VAE");
		options.addOption("refiner", true, "Name of SD Refiner");
		options.addOption("scheduler", true, "Name of SD Scheduler");
		options.addOption("sampler", true, "Name of SD Sampler");
		options.addOption("detailed", false, "Generic bit used to enable pattern and fabric descriptions of clothes.");
		options.addOption("setting", true, "Generic bit to create a random setting instead of the character's context location");
		options.addOption("scene", false, "Generic bit to include a basic scene guidance (including any interaction)");
		options.addOption("prompt", true, "Chat prompt");
		options.addOption("duel", true, "Dualing chat prompts (-dual #)");
		options.addOption("prune", false, "Bit indicating to auto-prune conversation threads.");
		options.addOption("auto", false, "Bit indicating to auto generate (create a brief narrative) of the starting scene");
		//options.addOption("promptConfig", true, "Prompt configuration file");
		options.addOption("chatConfig", true, "Chat configuration");
		options.addOption("promptConfig", true, "Name of user's prompt configuration file - default will be used to create it if it doesn't exist.");
		options.addOption("iprompt", true, "Chat prompt for interactions");
		options.addOption("model", true, "Generic name for a model");
		options.addOption("analyzeModel", true, "Generic name for a model to use for analysis");
		options.addOption("interact", false, "Generic bit to create a random interaction between two characters.  The -scene option must be also enabled.");
		options.addOption("character1", true, "Name of character");
		options.addOption("character2", true, "Name of character");
		//options.addOption("remind", true, "Bit indicating to include instruction reminders every n exchanges");
		options.addOption("rating", true, "ESRB rating guidance for generated content (E, E10, T, M)");
		//options.addOption("rpg", false, "Bit indicating to use the RPG prompt template");
		options.addOption("nlp", true, "Brief command to give via NLP to reinforce immersion");
		options.addOption("jailbreak", false, "Bit indicating to use any JailBreak configuration from a paired prompt configuration");
		options.addOption("assist", false, "Bit indicating to add additional guidance to the assistant");
		options.addOption("scan", false, "Bit indicating to perform a scan of the gallery");
		options.addOption("verb", true, "Verb phrase to use when generating images");
		
		options.addOption("serviceType", true, "Deprecated fallback LLM dialect on the chat config (OLLAMA, OPENAI, OPENAI_COMPAT); the connection's dialect wins when set");
		options.addOption("connection", true, "Name of the system.connection in /Library/Connections to attach to -chatConfig (default '" + ChatLibraryUtil.DEFAULT_CONNECTION_NAME + "'); created if absent");
		options.addOption("serverUrl", true, "LLM server URL written to the -connection record (created or updated)");
		options.addOption("apiVersion", true, "API Version to use with the connection's server URL");
		options.addOption("apiKey", true, "Authorization key written to the -connection record (created or updated)");

	}
	@Override
	public void handleCommand(CommandLine cmd) {

	}

	/// serverUrl/apiKey/requestTimeout live on system.connection, not olio.llm.chatConfig, so the
	/// chat config is pointed at a library connection (the same /Library/Connections record the UI
	/// and ChatLibraryUtil.populateDefaults use). An explicit -serverUrl/-apiKey updates that record.
	BaseRecord resolveConnection(CommandLine cmd, BaseRecord user) {
		String name = cmd.getOptionValue("connection", ChatLibraryUtil.DEFAULT_CONNECTION_NAME);
		String serverUrl = cmd.getOptionValue("serverUrl");
		String apiKey = cmd.getOptionValue("apiKey");
		BaseRecord libDir = ChatLibraryUtil.getCreateConnectionLibrary(user);
		if(libDir == null) {
			logger.error("Unable to resolve the " + ChatLibraryUtil.LIBRARY_CONNECTIONS + " library");
			return null;
		}
		Query q = QueryUtil.createQuery(ModelNames.MODEL_CONNECTION, FieldNames.FIELD_NAME, name);
		q.field(FieldNames.FIELD_GROUP_ID, libDir.get(FieldNames.FIELD_ID));
		q.setRequest(new String[] {FieldNames.FIELD_ID, FieldNames.FIELD_OBJECT_ID, FieldNames.FIELD_NAME, FieldNames.FIELD_GROUP_ID, FieldNames.FIELD_ORGANIZATION_ID, "serverUrl", "dialect", FieldNames.FIELD_ENABLED});
		BaseRecord conn = IOSystem.getActiveContext().getAccessPoint().find(user, q);
		if(conn == null) {
			/// A newly created library connection mirrors the /System llm switch at creation (same rule as library init).
			boolean createEnabled = ChatLibraryUtil.libraryConnectionEnabledOnCreate(null);
			conn = ChatLibraryUtil.createLibraryConnection(user, libDir, name, serverUrl, 120, createEnabled);
			if(conn == null) {
				logger.error("Failed to create connection '" + name + "'");
				return null;
			}
			logger.info("Created connection '" + name + "'" + (serverUrl != null ? " at " + serverUrl : ""));
			if(!createEnabled) {
				logger.warn("[SERVICE-GATE] Connection '" + name + "' is created disabled (enabled=false, because the /System llm switch is off). LLM calls through it are refused"
					+ " until someone who can edit it sets enabled=true (Ux connection editor, or PATCH /rest/model with id, objectId, name, enabled).");
			}
			serverUrl = null;
		}
		else if(!ChatUtil.isConnectionEnabled(conn)) {
			logger.warn("[SERVICE-GATE] Connection '" + name + "' is disabled (enabled=false); LLM calls through it are refused until it is enabled.");
		}
		String dialect = null;
		if(cmd.hasOption("serviceType")) {
			String st = cmd.getOptionValue("serviceType").toUpperCase();
			if(Arrays.stream(ConnectionDialectEnumType.values()).anyMatch(d -> d.name().equals(st))) {
				dialect = st;
			}
		}
		if(serverUrl == null && apiKey == null && dialect == null) {
			return conn;
		}
		try {
			BaseRecord patch = RecordFactory.newInstance(ModelNames.MODEL_CONNECTION, new String[] {FieldNames.FIELD_ID, FieldNames.FIELD_OBJECT_ID, FieldNames.FIELD_NAME, "serverUrl", "apiKey", "dialect"});
			patch.set(FieldNames.FIELD_ID, conn.get(FieldNames.FIELD_ID));
			patch.set(FieldNames.FIELD_OBJECT_ID, conn.get(FieldNames.FIELD_OBJECT_ID));
			patch.set(FieldNames.FIELD_NAME, name);
			if(serverUrl != null) patch.set("serverUrl", serverUrl);
			if(apiKey != null) patch.set("apiKey", apiKey);
			if(dialect != null) patch.set("dialect", ConnectionDialectEnumType.valueOf(dialect));
			if(IOSystem.getActiveContext().getAccessPoint().update(user, patch) == null) {
				logger.error("Failed to update connection '" + name + "'");
			}
			else {
				logger.info("Updated connection '" + name + "'" + (serverUrl != null ? " serverUrl=" + serverUrl : "") + (apiKey != null ? " (apiKey set)" : "") + (dialect != null ? " dialect=" + dialect : ""));
			}
		} catch (FieldException | ValueException | ModelNotFoundException e) {
			logger.error("Failed to patch connection '" + name + "': " + e.getMessage());
		}
		return conn;
	}
	/// Deployment service switch check for the console's direct SD / LLM calls. Logs a clear refusal and
	/// returns false when the service is off, so the action is skipped rather than reaching the server.
	private boolean serviceOn(String service, String what) {
		if(ServerConfigUtil.isEnabled(service)) {
			return true;
		}
		logger.error("[SERVICE-GATE] " + what + " refused: " + ServiceDisabledException.messageFor(service)
			+ " (Console7: -serverConfig -serverConfigName " + service + " -serverConfigEnable true)");
		return false;
	}

	/// Both llm tiers for a console LLM call that uses chatConfig: the /System llm switch and the `enabled`
	/// flag on the chatConfig's connection (ChatUtil.requireLlmEnabled). Logs the refusal and returns false.
	private boolean llmOn(BaseRecord user, BaseRecord chatConfig, String what) {
		if(!serviceOn(ServerConfigUtil.SERVER_LLM, what)) {
			return false;
		}
		try {
			ChatUtil.requireLlmEnabled(user, chatConfig);
			return true;
		}
		catch(ServiceDisabledException e) {
			logger.error("[SERVICE-GATE] " + what + " refused: " + e.getMessage());
			return false;
		}
	}

	@Override
	public void handleCommand(CommandLine cmd, BaseRecord user) {

		OlioContext octx = null;
		BaseRecord epoch = null;
		List<BaseRecord> pop = new ArrayList<>();
		// List<BaseRecord> party1 = new ArrayList<>();
		// List<BaseRecord> party2 = new ArrayList<>();
		BaseRecord char1 = null;
		BaseRecord char2 = null;
		List<BaseRecord> inters = new ArrayList<>();
		BaseRecord inter = null;
		BaseRecord evt = null;
		BaseRecord cevt = null;
		String genSet = null;
		int seed = 0;
		SDUtil sdu = new SDUtil(SDAPIEnumType.valueOf(this.getProperties().getProperty("sd.server.apiType")), this.getProperties().getProperty("sd.server"));
		if(cmd.hasOption("checkpoint")) sdu.setModelCheckpoint(cmd.getOptionValue("checkpoint"));
		if(cmd.hasOption("vae")) sdu.setModelVae(cmd.getOptionValue("vae"));
		if(cmd.hasOption("refiner")) sdu.setRefiner(cmd.getOptionValue("refiner"));
		if(cmd.hasOption("scheduler")) sdu.setScheduler(cmd.getOptionValue("scheduler"));
		if(cmd.hasOption("sampler")) sdu.setSampler(cmd.getOptionValue("sampler"));
		
		if(cmd.hasOption("seed")) {
			seed = Integer.parseInt(cmd.getOptionValue("seed"));
		}
		if(cmd.hasOption("setting") && cmd.hasOption("reimage")) {
			genSet = cmd.getOptionValue("setting");
			if(genSet.equals("random")) {
				genSet = NarrativeUtil.getRandomSetting();
			}
		}
		
		if(cmd.hasOption("import") && cmd.hasOption(FieldNames.FIELD_PATH)) {
			if(cmd.hasOption("chatConfig") && cmd.hasOption("promptConfig") && cmd.hasOption("session")) {
				logger.info("Import session " + cmd.getOptionValue(FieldNames.FIELD_PATH));
				BaseRecord cfg = ChatUtil.getCreateChatConfig(user, cmd.getOptionValue("chatConfig"));
				BaseRecord prompt = ChatUtil.getCreatePromptConfig(user, cmd.getOptionValue("promptConfig"));
				OpenAIRequest req = OpenAIRequest.importRecord(FileUtil.getFileAsString(cmd.getOptionValue(FieldNames.FIELD_PATH)));
				ChatUtil.saveSession(user, req);
			}
			else if(cmd.hasOption("chatConfig")) {
				logger.info("Import chat config " + cmd.getOptionValue(FieldNames.FIELD_PATH));
				BaseRecord cfg = ChatUtil.getCreateChatConfig(user, cmd.getOptionValue("chatConfig"));
				String patch = FileUtil.getFileAsString(cmd.getOptionValue(FieldNames.FIELD_PATH));
				IOSystem.getActiveContext().getRecordUtil().patch(RecordFactory.importRecord(OlioModelNames.MODEL_CHAT_CONFIG, patch), cfg);
			}
			else if(cmd.hasOption("promptConfig")) {
				logger.info("Import prompt config " + cmd.getOptionValue(FieldNames.FIELD_PATH));
				BaseRecord prompt = ChatUtil.getCreatePromptConfig(user, cmd.getOptionValue("promptConfig"));
				String patch = FileUtil.getFileAsString(cmd.getOptionValue(FieldNames.FIELD_PATH));
				BaseRecord opatch = RecordFactory.importRecord(OlioModelNames.MODEL_PROMPT_CONFIG, patch);
				IOSystem.getActiveContext().getRecordUtil().patch(opatch, prompt);
			}
		}
		
		if(cmd.hasOption("delete")) {
			if(cmd.hasOption("chatConfig") && cmd.hasOption("promptConfig") && cmd.hasOption("session")) {
				logger.info("Delete session " + cmd.getOptionValue("session"));
				BaseRecord cfg = ChatUtil.getCreateChatConfig(user, cmd.getOptionValue("chatConfig"));
				BaseRecord prompt = ChatUtil.getCreatePromptConfig(user, cmd.getOptionValue("promptConfig"));
				BaseRecord chat = ChatUtil.getChatSession(user, cmd.getOptionValue("session"), cfg, prompt);
				if(chat != null) {
					IOSystem.getActiveContext().getAccessPoint().delete(user, chat);
				}
			}
			else if(cmd.hasOption("chatConfig")) {
				logger.info("Delete chat config " + cmd.getOptionValue("chatConfig"));
				BaseRecord cfg = ChatUtil.getCreateChatConfig(user, cmd.getOptionValue("chatConfig"));
				if(cfg != null) {
					IOSystem.getActiveContext().getAccessPoint().delete(user, cfg);
				}
			}
			else if(cmd.hasOption("promptConfig")) {
				logger.info("Delete prompt config " + cmd.getOptionValue("promptConfig"));
				BaseRecord prompt = ChatUtil.getCreatePromptConfig(user, cmd.getOptionValue("promptConfig"));
				if(prompt != null) {
					IOSystem.getActiveContext().getAccessPoint().delete(user, prompt);
				}

			}
		}
		
		NarrativeUtil.setDescribeApparelColors(cmd.hasOption("detailed"));
		NarrativeUtil.setDescribePatterns(cmd.hasOption("detailed"));
		NarrativeUtil.setDescribeFabrics(cmd.hasOption("detailed"));
		String universeName = "My Grid Universe";
		String worldName = "My Grid World";
		
		if(cmd.hasOption("chatConfig")) {
			
			BaseRecord cfg = ChatUtil.getCreateChatConfig(user, cmd.getOptionValue("chatConfig"));

			if(cmd.hasOption("list") && cmd.hasOption("episode")) {
				logger.info("List episodes");	
				List<BaseRecord> eps = cfg.get("episodes");
				eps.forEach(e -> {
					int number = e.get("number");
					String theme = e.get("theme");
					logger.info("Episode #" + number + " - " + theme);
					List<String> stages = e.get("stages");
					
					stages.forEach(s -> {
						logger.info("Stage - " + s);	
					});
					logger.info("JSON: " + e.toString());
				});
			}
			
			if(cmd.hasOption("reset") && cmd.hasOption("episode")) {
				logger.info("Reset episode");
				List<BaseRecord> eps = cfg.get("episodes");
				eps.forEach(e -> {
					e.setValue("completed", false);
					e.setValue("summary", null);
				});
				cfg = IOSystem.getActiveContext().getAccessPoint().update(user, cfg);
			}
			
			if(cmd.hasOption("update") && cmd.hasOption("episode")) {
				BaseRecord ep = RecordFactory.importRecord(OlioModelNames.MODEL_EPISODE, cmd.getOptionValue("episode"));
				int number = ep.get("number");
				BaseRecord mep = null;
				if(number > 0) mep = PromptUtil.getEpisode(cfg, number);
				if(mep != null) {
					logger.info("Patching episode #" + number);
					if(ep.hasField("theme")) mep.setValue("theme", ep.get("theme"));
					if(ep.hasField("summary")) mep.setValue("summary", ep.get("summary"));
					if(ep.hasField("stages")) mep.setValue("stages", ep.get("stages"));
					if(ep.hasField("episodeAssist")) mep.setValue("episodeAssist", ep.get("episodeAssist"));
					
				}
				else {
					logger.info("Create episode");
					List<BaseRecord> eps = cfg.get("episodes");
					//BaseRecord lep = PromptUtil.getLastEpisode(cfg);
					number = eps.size() + 1;
					logger.info("Adding episode #" + number);
					ep.setValue("number", number);
					
					eps.add(ep);
				}
				cfg = IOSystem.getActiveContext().getAccessPoint().update(user, cfg);
			}
			
			if(cmd.hasOption("auto") && cmd.hasOption("update")) {
				String set = cmd.getOptionValue("setting");
				List<BaseRecord> ainters = cfg.get(OlioFieldNames.FIELD_INTERACTIONS);
	
				if(ChatParticipants.of(cfg).hasBoth()) {
			
					if(ainters.size() > 0) {
						if(set == null || set.equals("random")) {
							set = NarrativeUtil.getRandomSetting();
						}
						logger.info("Generating the chat scene...");
						BaseRecord i2 = ainters.get((new Random()).nextInt(ainters.size()));
						BaseRecord pcfg = null;
						if(cmd.hasOption("promptConfig")) {
							pcfg = ChatUtil.getCreatePromptConfig(user, cmd.getOptionValue("promptConfig"));
						}
						if(llmOn(user, cfg, "auto-scene")) ChatUtil.generateAutoScene(octx, cfg, pcfg, i2, set, true);
						logger.info("Scene: " + cfg.get("scene"));
						// cfg.setValue("scene", scene);
						//Queue.queueUpdate(cfg, new String[] {"scene"});
						//Queue.processQueue(user);
						
					}
					else {
						logger.warn("Chat config doesn't define any interactions");
					}
				}
				else {
					logger.warn("Chat config doesn't define both characters");
				}
			}
		}
		if(cmd.hasOption("olio")) {
			octx = OlioContextUtil.getGridContext(user, getProperties().getProperty("test.datagen.path"), universeName, worldName, cmd.hasOption("reset"));
			/// Make sure user is an enrolled Olio reader. registerUser authorizes the actor (an Olio admin or
			/// the org admin) and audits the enrolment; a console user who is neither is refused (KI-115).
			try {
				if(!octx.registerUser(user, user, false)) {
					logger.error("Failed to enrol " + user.get(FieldNames.FIELD_NAME) + " as an Olio reader");
					return;
				}
			}
			catch(OlioException e) {
				logger.error("Olio reader enrolment refused: " + e.getMessage());
				return;
			}
			List<BaseRecord> rlms = octx.getRealms();
			for(BaseRecord r : rlms) {
				if(cmd.hasOption("party")) {
					List<BaseRecord> party1  = OlioUtil.listGroupPopulation(octx, OlioUtil.getCreatePopulationGroup(octx, "Arena Party 1"));
					List<BaseRecord> party2  = OlioUtil.listGroupPopulation(octx, OlioUtil.getCreatePopulationGroup(octx, "Arena Party 2"));
					pop.addAll(party1);
					pop.addAll(party2);
				}
				else {
					pop.addAll(octx.getRealmPopulation(r));
					/// Depending on the staging rule, the population may not yet be dressed or have possessions
					///
					ApparelUtil.outfitAndStage(octx, null, pop);
					ItemUtil.showerWithMoney(octx, pop);
					Queue.processQueue();
				}
			}
			
			BaseRecord olioAdminRole = IOSystem.getActiveContext().getPathUtil().makePath(octx.getOlioUser(), ModelNames.MODEL_ROLE, "~/Roles/Olio Admin", RoleEnumType.USER.toString(), user.get(FieldNames.FIELD_ORGANIZATION_ID));
			if(!IOSystem.getActiveContext().getMemberUtil().isMember(user, olioAdminRole,  null)) {
				boolean enabled = IOSystem.getActiveContext().getMemberUtil().member(octx.getOlioUser(), olioAdminRole, user, null, true);
				logger.info("Configuring user for olio world access: " + enabled);
			}
			if (cmd.hasOption("scan")) {
				//octx.scanNestedGroups(octx.getWorld(), OlioFieldNames.FIELD_GALLERY, true);
				// IOSystem.getActiveContext().getAuthorizationUtil().setTrace(true);
				try {
					//BaseRecord ugroup = IOSystem.getActiveContext().getReader().read(ModelNames.MODEL_GROUP, octx.getUniverse().get(FieldNames.FIELD_ID));
					BaseRecord wgroup = IOSystem.getActiveContext().getReader().read(ModelNames.MODEL_GROUP, (long)octx.getWorld().get(FieldNames.FIELD_GROUP_ID));
					//octx.scanNestedGroups(wgroup, false);
					octx.scanNestedGroups(wgroup, true);
					LibraryUtil.configureLibraryRootReader(user);
					for(String s : WorldUtil.SHARED_LIBRARY_NAMES) {
						LibraryUtil.configureLibraryReader(user, s);
					}
				} catch (ReaderException e) {
					logger.error(e);
					e.printStackTrace();
				}

				// IOSystem.getActiveContext().getAuthorizationUtil().setTrace(false);
			}
			if(cmd.hasOption("list")) {
				if(cmd.hasOption("reimage")) {
					BaseRecord sdConfig = SDUtil.randomSDConfig();
					if(serviceOn(ServerConfigUtil.SERVER_SD, "image generation")) sdu.generateSDImages(octx, pop, sdConfig, genSet, cmd.getOptionValue("style"), cmd.getOptionValue("bodyStyle"), cmd.getOptionValue("verb"), Integer.parseInt(cmd.getOptionValue("reimage")), cmd.hasOption("export"), cmd.hasOption("hires"), seed);
					octx.scanNestedGroups(octx.getWorld(), OlioFieldNames.FIELD_GALLERY, true);
				}
				if(cmd.hasOption("refigure")) {
					if(serviceOn(ServerConfigUtil.SERVER_SD, "image generation")) sdu.generateSDFigurines(octx, pop, Integer.parseInt(cmd.getOptionValue("refigure")), cmd.hasOption("export"), cmd.hasOption("hires"), seed);
					octx.scanNestedGroups(octx.getWorld(), OlioFieldNames.FIELD_GALLERY, true);
				}
				for(BaseRecord p: pop) {
					logger.info(NarrativeUtil.describe(octx, p));
				}
			}
			
			if(cmd.hasOption("character1")) {
				Optional<BaseRecord> brec = pop.stream().filter(r -> cmd.getOptionValue("character1").equals(r.get(FieldNames.FIELD_FIRST_NAME))).findFirst();
				if(brec.isPresent()) {
					char1 = brec.get();
				}
			}
			if(cmd.hasOption("character2")) {
				Optional<BaseRecord> brec = pop.stream().filter(r -> cmd.getOptionValue("character2").equals(r.get(FieldNames.FIELD_FIRST_NAME))).findFirst();
				if(brec.isPresent()) {
					char2 = brec.get();
				}
			}
			
			if(char1 != null) {

				if(cmd.hasOption("outfit") && !"auto".equals(cmd.getOptionValue("outfit"))) {
					String[] outfit = cmd.getOptionValue("outfit").split(",");
					ApparelUtil.applyAutfit(octx, char1, outfit);
				}
				if(cmd.hasOption("update")) {
					if(cmd.hasOption("wearable") && cmd.hasOption(FieldNames.FIELD_NAME)) {
						BaseRecord item = ItemUtil.findStoredItemByName(char1, cmd.getOptionValue(FieldNames.FIELD_NAME));
						if(item != null) {
							IOSystem.getActiveContext().getRecordUtil().patch(RecordFactory.importRecord(OlioModelNames.MODEL_WEARABLE, cmd.getOptionValue("wearable")), item);		
						}
					}
					if(cmd.hasOption(OlioFieldNames.FIELD_QUALITIES) && cmd.hasOption(FieldNames.FIELD_NAME)) {
						BaseRecord item = ItemUtil.findStoredItemByName(char1, cmd.getOptionValue(FieldNames.FIELD_NAME));
						if(item != null) {
							List<BaseRecord> qs = item.get(OlioFieldNames.FIELD_QUALITIES);
							if(qs.size() > 0) {
								IOSystem.getActiveContext().getRecordUtil().patch(RecordFactory.importRecord(OlioModelNames.MODEL_QUALITY, cmd.getOptionValue(OlioFieldNames.FIELD_QUALITIES)), qs.get(0));		
							}
						}
					}
					if(cmd.hasOption(OlioFieldNames.FIELD_STATISTICS)) {
						/// Patch the full record because some attributes feed into computed values so the computed values won't correctly reflect the dependent update
						IOSystem.getActiveContext().getRecordUtil().patch(RecordFactory.importRecord(OlioModelNames.MODEL_CHAR_STATISTICS, cmd.getOptionValue(OlioFieldNames.FIELD_STATISTICS)), char1.get(OlioFieldNames.FIELD_STATISTICS), true);
					}
					if(cmd.hasOption(FieldNames.FIELD_PERSONALITY)) {
						/// Patch the full record because some attributes feed into computed values so the computed values won't correctly reflect the dependent update
						IOSystem.getActiveContext().getRecordUtil().patch(RecordFactory.importRecord(ModelNames.MODEL_PERSONALITY, cmd.getOptionValue(FieldNames.FIELD_PERSONALITY)), char1.get(FieldNames.FIELD_PERSONALITY), true);
					}
					if(cmd.hasOption("person")) {
						IOSystem.getActiveContext().getRecordUtil().patch(RecordFactory.importRecord(OlioModelNames.MODEL_CHAR_PERSON, cmd.getOptionValue("person")), char1);
					}


				}
				if(cmd.hasOption("reimage") && !cmd.hasOption("chatConfig")) {
					/// Need to overwrite the 'narrative', not just add another one
					//char1.setValue("narrative", null);
					BaseRecord sdConfig = SDUtil.randomSDConfig();
					if(serviceOn(ServerConfigUtil.SERVER_SD, "image generation")) sdu.generateSDImages(octx, Arrays.asList(char1), sdConfig, genSet, cmd.getOptionValue("style"), cmd.getOptionValue("bodyStyle"), cmd.getOptionValue("verb"), Integer.parseInt(cmd.getOptionValue("reimage")), cmd.hasOption("export"), cmd.hasOption("hires"), seed);
					octx.scanNestedGroups(octx.getWorld(), OlioFieldNames.FIELD_GALLERY, true);
				}
				if(cmd.hasOption("refigure") && !cmd.hasOption("chatConfig")) {
					if(serviceOn(ServerConfigUtil.SERVER_SD, "image generation")) sdu.generateSDFigurines(octx, Arrays.asList(char1), Integer.parseInt(cmd.getOptionValue("refigure")), cmd.hasOption("export"), cmd.hasOption("hires"), seed);
				}
				if(cmd.hasOption("show")) {
					logger.info("Describe " + char1.get(FieldNames.FIELD_NAME));;
					logger.info(NarrativeUtil.describe(octx, char1));
				}
				if(cmd.hasOption("showSD")) {
					logger.info("Stable Diffusion Prompts for " + char1.get(FieldNames.FIELD_NAME));
					logger.info("Positive:");
					logger.info(NarrativeUtil.getSDPrompt(octx, char1, cmd.getOptionValue("setting")));
					logger.info("Negative");;
					logger.info(NarrativeUtil.getSDNegativePrompt(char1));
					logger.info("Figurine:");;
					logger.info(NarrativeUtil.getSDFigurinePrompt(ProfileUtil.getProfile(octx, char1)));

				}
				if(cmd.hasOption("inspect")) {
					logger.info(char1.toFullString());
				}
			}
			if(char2 != null) {
				if(cmd.hasOption("reimage") && !cmd.hasOption("chatConfig")) {
					/// Need to overwrite the 'narrative', not just add another one
					//char2.setValue("narrative", null);
					if(serviceOn(ServerConfigUtil.SERVER_SD, "image generation")) sdu.generateSDImages(octx, Arrays.asList(char2), genSet, cmd.getOptionValue("style"), cmd.getOptionValue("bodyStyle"), cmd.getOptionValue("verb"), Integer.parseInt(cmd.getOptionValue("reimage")), cmd.hasOption("export"), cmd.hasOption("hires"), seed);
					octx.scanNestedGroups(octx.getWorld(), OlioFieldNames.FIELD_GALLERY, true);
				}
				if(cmd.hasOption("show")) {
					logger.info(NarrativeUtil.describe(octx, char2));
				}
				if(cmd.hasOption("showSD")) {
					logger.info(NarrativeUtil.getSDPrompt(octx, char2, cmd.getOptionValue("setting")));
					logger.info(NarrativeUtil.getSDNegativePrompt(char2));
				}
				if(cmd.hasOption("inspect")) {
					logger.info(char2.toFullString());
				}

			}
			
			if(char1 != null && char2 != null && cmd.hasOption("promptConfig") && "auto".equals(cmd.getOptionValue("outfit")) && cmd.hasOption("model") && serviceOn(ServerConfigUtil.SERVER_LLM, "auto-outfit")) {
				String[] settings = NarrativeUtil.getSettings();
				BaseRecord pcfg = ChatUtil.getCreatePromptConfig(user, cmd.getOptionValue("promptConfig"));
				logger.info("Generating outfits for all settings - it's suggested you use one male and one female character");
				List<String> outs = new ArrayList<>();
				for(String set : settings) {
					long start = System.currentTimeMillis();
					String[] aset = set.split("\\|");
					String dset = aset[0] + ", circa " + aset[1] + ".";
					outs.add(set);
					String out1 = char1.get(FieldNames.FIELD_GENDER) + ":" + ChatUtil.getAutoOutfit(pcfg, char1, cmd.getOptionValue("model"), dset);
					outs.add(out1);
					String out2 = char2.get(FieldNames.FIELD_GENDER) + ":" + ChatUtil.getAutoOutfit(pcfg, char2, cmd.getOptionValue("model"), dset);
					outs.add(out2);
					long stop = System.currentTimeMillis();
					logger.info(dset + " (" + (stop - start) + "ms)");
					logger.info(out1);
					logger.info(out2);
				}
				for(String o : outs) {
					System.out.println(o);
				}
				
				
				
				return;
				
			}
			if(char1 != null && char2 != null) {
				if(cmd.hasOption("show")) {	
					CompatibilityEnumType mbtiCompat = MBTIUtil.getCompatibility(char1.get("personality.mbtiKey"), char2.get("personality.mbtiKey"));
					logger.info(char1.get(FieldNames.FIELD_FIRST_NAME) + " has " + mbtiCompat.toString() + " compatability with " + char2.get(FieldNames.FIELD_FIRST_NAME));
				}
				
				if(cmd.hasOption("interact")) {
					for(int i = 0; i < 10; i++) {
						inter = InteractionUtil.randomInteraction(octx, char1, char2);
						if(inter != null) {
							inters.add(inter);
							//break;
						}
					}
					IOSystem.getActiveContext().getRecordUtil().createRecords(inters.toArray(new BaseRecord[0]));
				}
				
				if(cmd.hasOption("show")) {
					logger.info(NarrativeUtil.describeInteraction(inter));
				}
			}
			
			if(cmd.hasOption("chatConfig")) {
				logger.info("Configure chat");
				BaseRecord cfg = ChatUtil.getCreateChatConfig(user, cmd.getOptionValue("chatConfig"));
				String set = cmd.getOptionValue("setting");
				List<BaseRecord> ainters = cfg.get(OlioFieldNames.FIELD_INTERACTIONS);

				try {
					/// Chat Workflow: the conversation event lives on the chatRequest now (session.event step), not the chatConfig.
					cfg.set("universeName", universeName);
					cfg.set("worldName", worldName);
					cfg.set("startMode", "system");
					cfg.set("assist", cmd.hasOption("assist"));
					cfg.set("useNLP", cmd.hasOption("nlp"));
					cfg.set("nlpCommand", cmd.getOptionValue("nlp"));
					cfg.set("useJailBreak", cmd.hasOption("jailbreak"));
					
					cfg.set("setting", set);
					cfg.set("includeScene", cmd.hasOption("scene"));
					cfg.set("prune", cmd.hasOption("prune"));
					if(cmd.hasOption("rating")) {
						cfg.set("rating", ESRBEnumType.valueOf(cmd.getOptionValue("rating")));
					}
					cfg.set("model", cmd.getOptionValue("model"));
					cfg.set("analyzeModel", cmd.getOptionValue("analyzeModel"));
					
					if(cmd.hasOption("serviceType")) {
						cfg.setValue("serviceType", LLMServiceEnumType.valueOf(cmd.getOptionValue("serviceType")));
					}
					cfg.setValue("apiVersion", cmd.getOptionValue("apiVersion"));
					if(cmd.hasOption("connection") || cmd.hasOption("serverUrl") || cmd.hasOption("apiKey")) {
						BaseRecord conn = resolveConnection(cmd, user);
						if(conn != null) {
							cfg.set("connection", conn);
						}
					}

					if(char1 != null && char2 != null) {
						cfg.set("systemCharacter", char1);
						cfg.set("userCharacter", char2);
						for(BaseRecord i : inters) {
							if(i != null) {
								IOSystem.getActiveContext().getMemberUtil().member(user, cfg, OlioFieldNames.FIELD_INTERACTIONS, i, null, false);
							}
						}
						cfg.set(OlioFieldNames.FIELD_INTERACTIONS, inters);
						for(BaseRecord i : inters) {
							if(i != null) {
								IOSystem.getActiveContext().getMemberUtil().member(user, cfg, OlioFieldNames.FIELD_INTERACTIONS, i, null, true);
							}
						}
						if(inters.size() > 0 && cmd.hasOption("auto")) {
							if(set != null && set.equals("random")) {
								set = NarrativeUtil.getRandomSetting();
								logger.info("Random setting: " + set);
								//cfg.set("setting", set);
							}
							logger.info("Generating the chat scene...");
							BaseRecord i2 = inters.get((new Random()).nextInt(inters.size()));
							BaseRecord pcfg = null;
							if(cmd.hasOption("promptConfig")) {
								pcfg = ChatUtil.getCreatePromptConfig(user, cmd.getOptionValue("promptConfig"));
							}

							if(llmOn(user, cfg, "auto-scene")) ChatUtil.generateAutoScene(octx, cfg, pcfg, i2, set, true);
							logger.info("Scene: " + cfg.get("scene"));
							
						}
						if(cmd.hasOption("reimage")) {
							// char1.setValue("narrative", null);
							// char2.setValue("narrative", null);
							
							if(serviceOn(ServerConfigUtil.SERVER_SD, "image generation")) sdu.generateSDImages(octx, Arrays.asList(char1, char2), cmd.getOptionValue("setting"), cmd.getOptionValue("style"), cmd.getOptionValue("bodyStyle"), cmd.getOptionValue("verb"), Integer.parseInt(cmd.getOptionValue("reimage")), cmd.hasOption("export"), cmd.hasOption("hires"), seed);
							octx.scanNestedGroups(octx.getWorld(), OlioFieldNames.FIELD_GALLERY, true);

						}
					}
					cfg.set(FieldNames.FIELD_TERRAIN, NarrativeUtil.getTerrain(octx, char2));
					// cfg.set("systemNarrative", NarrativeUtil.getNarrative(octx, char1, cmd.getOptionValue("setting")));
					// cfg.set("userNarrative", NarrativeUtil.getNarrative(octx, char2, cmd.getOptionValue("setting")));
					NarrativeUtil.describePopulation(octx, cfg);
					cfg = IOSystem.getActiveContext().getAccessPoint().update(user, cfg);

				
				}
				catch(ModelNotFoundException | FieldException | ValueException e) {
					logger.error(e);
				}

			}
			

		}
		if(cmd.hasOption("export") && cmd.hasOption(FieldNames.FIELD_PATH)) {
			if(cmd.hasOption("chatConfig") && cmd.hasOption("promptConfig") && cmd.hasOption("session")) {
				logger.info("Export chat request " + cmd.getOptionValue("session") + " to "+ cmd.getOptionValue(FieldNames.FIELD_PATH));
				BaseRecord cfg = ChatUtil.getCreateChatConfig(user, cmd.getOptionValue("chatConfig"));
				BaseRecord prompt = ChatUtil.getCreatePromptConfig(user, cmd.getOptionValue("promptConfig"));
				BaseRecord req = ChatUtil.getCreateChatSession(user, cmd.getOptionValue("session"), cfg, prompt);
				FileUtil.emitFile(cmd.getOptionValue(FieldNames.FIELD_PATH), JSONUtil.exportObject(req));
			}
			else if(cmd.hasOption("chatConfig")) {
				logger.info("Export chat config " + cmd.getOptionValue("chatConfig") + " to "+ cmd.getOptionValue(FieldNames.FIELD_PATH));
				BaseRecord cfg = ChatUtil.getCreateChatConfig(user, cmd.getOptionValue("chatConfig"));
				FileUtil.emitFile(cmd.getOptionValue(FieldNames.FIELD_PATH), cfg.toForeignFilteredString());
			}
			else if(cmd.hasOption("promptConfig")) {
				logger.info("Export prompt config " + cmd.getOptionValue("promptConfig") + " to "+ cmd.getOptionValue(FieldNames.FIELD_PATH));
				BaseRecord prompt = ChatUtil.getCreatePromptConfig(user, cmd.getOptionValue("promptConfig"));
				FileUtil.emitFile(cmd.getOptionValue(FieldNames.FIELD_PATH), prompt.copyDeidentifiedRecord().toFullString());
			}
		}
		
		if(cmd.hasOption("chat") && serviceOn(ServerConfigUtil.SERVER_LLM, "chat")) {
			
			BaseRecord promptConfig = ChatUtil.getCreatePromptConfig(user, cmd.getOptionValue("promptConfig"));
			BaseRecord chatConfig = ChatUtil.getCreateChatConfig(user, cmd.getOptionValue("chatConfig"));

			/// Tier 2 against the resolved chatConfig's connection (tier 1 was checked above).
			if(llmOn(user, chatConfig, "chat")) {
				Chat chat = new Chat(user, chatConfig, promptConfig);

				OpenAIRequest req = null;
				if(cmd.hasOption("session")) {
					OpenAIRequest oreq = ChatUtil.getCreateChatSession(user, cmd.getOptionValue("session"), chatConfig, promptConfig);
					if(oreq != null) {
						req = oreq;
					}
					else {
						logger.warn("Null request for " + cmd.getOptionValue("session"));
					}
				}
				if(req == null) {
					req = chat.getChatPrompt();
				}
				chat.chatConsole(req);
			}
		}
		
		if(cmd.hasOption("duel") && serviceOn(ServerConfigUtil.SERVER_LLM, "chat duel")) {
			int iter = Integer.parseInt(cmd.getOptionValue("duel"));
			BaseRecord promptConfig = ChatUtil.getCreatePromptConfig(user, cmd.getOptionValue("promptConfig"));
			BaseRecord chatConfig = ChatUtil.getCreateChatConfig(user, cmd.getOptionValue("chatConfig"));
			/// Tier 2 against the resolved chatConfig's connection (the duel block is the method's last statement).
			if(!llmOn(user, chatConfig, "chat duel")) {
				return;
			}
			BaseRecord chatConfig2 = chatConfig.copyRecord();
			chatConfig2.setValue("systemCharacter", ChatParticipants.of(chatConfig).userCharacter());
			//chatConfig2.setValue("systemNarrative", chatConfig.get("userNarrative"));
			//chatConfig2.setValue("userNarrative", chatConfig.get("systemNarrative"));
			chatConfig2.setValue("userCharacter", ChatParticipants.of(chatConfig).systemCharacter());
			chatConfig2.setValue("startMode", "user");
			String setting = chatConfig.get("setting");
			if(setting != null && setting.equals("random")) {
				setting = NarrativeUtil.getRandomSetting();
				chatConfig.setValue("setting", setting);
				chatConfig2.setValue("setting", setting);
			}
			chatConfig2.setValue("useNLP", false);
			Chat chat = new Chat(user, chatConfig, promptConfig);
			Chat chat2 = new Chat(user, chatConfig2, promptConfig);
			OpenAIRequest req1 = chat.getChatPrompt();
			OpenAIRequest req2 = chat2.getChatPrompt();
			if(cmd.hasOption("debug")) {
				logger.info(ChatParticipants.of(chatConfig).firstName(true) + ":");
				logger.info(JSONUtil.exportObject(req1));
				logger.info(ChatParticipants.of(chatConfig2).firstName(true) + ":");
				logger.info(JSONUtil.exportObject(req2));
			}
			String message1 = null;
			String message2 = null;
			logger.info("Chat Duel: " + ChatParticipants.of(chatConfig).firstName(true) + " vs " + ChatParticipants.of(chatConfig).firstName(false));
			for(int i = 0; i < iter; i++) {
				chat.continueChat(req1, message1);

				if(cmd.hasOption("debug")) {
					FileUtil.emitFile("./chat1.json", JSONUtil.exportObject(req1));
				}
				
				message2 = req1.getMessages().get(req1.getMessages().size() - 1).getContent();
				System.out.println(ChatParticipants.of(chatConfig).firstName(true) + " - " + message2);
				/*
				if(message1 == null) {
					chat2.continueChat(req2, null);	
				}
				*/
				chat2.continueChat(req2, message2);
				if(cmd.hasOption("debug")) {
					FileUtil.emitFile("./chat2.json", JSONUtil.exportObject(req2));
				}

				message1 = req2.getMessages().get(req2.getMessages().size() - 1).getContent();
				System.out.println(ChatParticipants.of(chatConfig).firstName(false) + " - " + message1);
				
			}

		}
		
	}
	

	
	
	
}
