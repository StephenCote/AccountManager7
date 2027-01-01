package org.cote.accountmanager.olio.llm;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.cote.accountmanager.io.IOSystem;
import org.cote.accountmanager.olio.schema.OlioModelNames;
import org.cote.accountmanager.record.BaseRecord;
import org.cote.accountmanager.record.RecordFactory;
import org.cote.accountmanager.schema.FieldNames;

/// Resolves the memory extraction system prompt (2026-12-29). Until then Chat.extractMemoriesFromText read the
/// prompt from the classpath only, so an organization could not customize it the way it can memoryChat.
///
/// Chain, first hit wins:
///   1. LIBRARY  — the named olio.llm.promptTemplate in the org's shared /Library/PromptTemplates (seeded from
///      the resource below; editable), read as the requesting user through AccessPoint (PBAC applies).
///   2. RESOURCE — the shipped olio/llm/templates/promptTemplate.<name>.json.
/// (A third, LEGACY step that read olio/llm/prompts/<name>.json was removed in W0, ChatWorkflowDesign §11.1:
/// it resolved only for "memoryExtraction", a name nothing sets.)
///
/// The response parser is chosen by the template's outputFormat ("multiAspect", "episodes", or the retired "array"),
/// so a customized copy saved under another name still parses correctly. A template with no outputFormat (a library
/// copy seeded before the field existed) falls back to the name: memoryExtractionMultiAspect means multiAspect,
/// memoryEpisode means episodes, anything else means array — which memory.extract refuses since W2 (the V2 array
/// extraction was removed; ChatWorkflowDesign §10.1).
public class MemoryExtractionPrompt {

	private static final Logger logger = LogManager.getLogger(MemoryExtractionPrompt.class);

	public static final String FORMAT_ARRAY = "array";
	public static final String FORMAT_MULTI_ASPECT = "multiAspect";
	/// The memory.episode step's combined episodes + memories object (promptTemplate.memoryEpisode).
	public static final String FORMAT_EPISODES = "episodes";

	public static final String SOURCE_LIBRARY = "library";
	public static final String SOURCE_RESOURCE = "resource";

	private final String name;
	private final String systemPrompt;
	private final String outputFormat;
	private final String source;

	private MemoryExtractionPrompt(String name, String systemPrompt, String outputFormat, String source) {
		this.name = name;
		this.systemPrompt = systemPrompt;
		this.outputFormat = outputFormat;
		this.source = source;
	}

	public String getName() { return name; }
	public String getSystemPrompt() { return systemPrompt; }
	public String getOutputFormat() { return outputFormat; }
	public String getSource() { return source; }
	public boolean isMultiAspect() { return FORMAT_MULTI_ASPECT.equalsIgnoreCase(outputFormat); }
	public boolean isEpisodes() { return FORMAT_EPISODES.equalsIgnoreCase(outputFormat); }

	/// Null when no step yields a non-blank system prompt. user may be null (skips the library step).
	public static MemoryExtractionPrompt resolve(BaseRecord user, String promptName, BaseRecord promptConfig, BaseRecord chatConfig) {
		if (promptName == null || promptName.isBlank()) promptName = ChatUtil.MEMORY_EXTRACTION_MULTI_ASPECT;

		/// 1. Library
		if (user != null) {
			try {
				BaseRecord lib = ChatUtil.getLibraryConfig(user, OlioModelNames.MODEL_PROMPT_TEMPLATE, promptName);
				if (lib != null) {
					IOSystem.getActiveContext().getReader().populate(lib);
					String sys = PromptTemplateComposer.composeSystem(lib, promptConfig, chatConfig);
					if (sys != null && !sys.isBlank()) {
						return new MemoryExtractionPrompt(promptName, sys, formatOf(lib, promptName), SOURCE_LIBRARY);
					}
					logger.warn("Library extraction template '" + promptName + "' (" + lib.get(FieldNames.FIELD_OBJECT_ID) + ") composed to a blank system prompt; using the shipped resource");
				}
			}
			catch (Exception e) {
				logger.warn("Library lookup for extraction template '" + promptName + "' failed: " + e.getMessage());
			}
		}

		/// 2. Shipped template resource
		MemoryExtractionPrompt p = fromRecordJson(promptName, ChatUtil.getPromptTemplateResource(promptName), promptConfig, chatConfig, SOURCE_RESOURCE);
		return p;
	}

	private static MemoryExtractionPrompt fromRecordJson(String promptName, String json, BaseRecord promptConfig, BaseRecord chatConfig, String source) {
		/// A flat {"system": [...]} file has no schema key; importing it only logs deserializer errors.
		if (json == null || !json.contains("\"schema\"")) return null;
		BaseRecord rec = null;
		try {
			rec = RecordFactory.importRecord(json);
		}
		catch (Exception e) {
			logger.debug("Extraction prompt " + promptName + " (" + source + ") is not a record");
		}
		if (rec == null || !OlioModelNames.MODEL_PROMPT_TEMPLATE.equals(rec.getSchema())) return null;
		String sys = PromptTemplateComposer.composeSystem(rec, promptConfig, chatConfig);
		if (sys == null || sys.isBlank()) return null;
		return new MemoryExtractionPrompt(promptName, sys, formatOf(rec, promptName), source);
	}

	static String formatOf(BaseRecord template, String promptName) {
		String f = null;
		try {
			if (template.hasField("outputFormat")) f = template.get("outputFormat");
		}
		catch (Exception e) { /* treat as unset */ }
		if (f == null || f.isBlank()) return defaultFormat(promptName);
		if (FORMAT_MULTI_ASPECT.equalsIgnoreCase(f.trim())) return FORMAT_MULTI_ASPECT;
		if (FORMAT_EPISODES.equalsIgnoreCase(f.trim())) return FORMAT_EPISODES;
		return FORMAT_ARRAY;
	}

	static String defaultFormat(String promptName) {
		if (ChatUtil.MEMORY_EXTRACTION_MULTI_ASPECT.equals(promptName)) return FORMAT_MULTI_ASPECT;
		if (ChatUtil.MEMORY_EPISODE.equals(promptName)) return FORMAT_EPISODES;
		return FORMAT_ARRAY;
	}
}
