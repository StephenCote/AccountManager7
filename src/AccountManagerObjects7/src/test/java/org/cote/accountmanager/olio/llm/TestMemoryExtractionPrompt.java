package org.cote.accountmanager.olio.llm;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.List;
import java.util.UUID;

import org.cote.accountmanager.io.IOSystem;
import org.cote.accountmanager.io.OrganizationContext;
import org.cote.accountmanager.io.ParameterList;
import org.cote.accountmanager.objects.tests.BaseTest;
import org.cote.accountmanager.olio.schema.OlioModelNames;
import org.cote.accountmanager.record.BaseRecord;
import org.cote.accountmanager.record.RecordFactory;
import org.cote.accountmanager.schema.FieldNames;
import org.junit.Test;

/// 2026-12-29 — memory extraction prompts are resolved library-first (MemoryExtractionPrompt), so an org can
/// customize them like memoryChat. Before this change Chat.extractMemoriesFromText read only the classpath
/// olio/llm/prompts/<name>.json, and chose the multi-aspect parser by the exact name
/// "memoryExtractionMultiAspect" — a library copy was never read, and a renamed copy could not parse.
///
/// Runs as a plain (non-admin) org user against the live DB. The one org-admin write is the fixture that puts a
/// customized template into the shared /Library/PromptTemplates (owned by the org admin, as the seeder does).
public class TestMemoryExtractionPrompt extends BaseTest {

	private static final String ORG = "/Development/MemExtractPrompt";

	private BaseRecord seededUser(OrganizationContext ctx) {
		BaseRecord u = IOSystem.getActiveContext().getFactory().getCreateUser(ctx.getAdminUser(), "memExtractPromptUser", ctx.getOrganizationId());
		assertNotNull("test user", u);
		ChatLibraryUtil.populateDefaults(u, "http://127.0.0.1:11435", "qwen3:8b", "ollama");
		/// populateDefaults is create-if-missing per name, so an org seeded before the extraction templates were
		/// added to the list gets them from this call (the same path existing orgs use).
		ChatLibraryUtil.populatePromptDefaults(u);
		return u;
	}

	@Test
	public void shippedResourceIsUsedWithoutAUser() {
		MemoryExtractionPrompt ep = MemoryExtractionPrompt.resolve(null, ChatUtil.MEMORY_EPISODE, null, null);
		assertNotNull("memoryEpisode resolves", ep);
		assertEquals(MemoryExtractionPrompt.SOURCE_RESOURCE, ep.getSource());
		assertEquals(MemoryExtractionPrompt.FORMAT_EPISODES, ep.getOutputFormat());
		assertTrue("episode outputFormat comes from the template", ep.isEpisodes());

		MemoryExtractionPrompt ma = MemoryExtractionPrompt.resolve(null, ChatUtil.MEMORY_EXTRACTION_MULTI_ASPECT, null, null);
		assertNotNull("multi-aspect resolves", ma);
		assertEquals(MemoryExtractionPrompt.SOURCE_RESOURCE, ma.getSource());
		assertTrue("multi-aspect outputFormat comes from the template", ma.isMultiAspect());

		MemoryExtractionPrompt blank = MemoryExtractionPrompt.resolve(null, null, null, null);
		assertNotNull("a blank name defaults to multi-aspect", blank);
		assertEquals(ChatUtil.MEMORY_EXTRACTION_MULTI_ASPECT, blank.getName());
		assertTrue(blank.isMultiAspect());
	}

	@Test
	public void legacyPromptNoLongerResolves() {
		/// W0 (§11.1) removed the LEGACY prompts/ step and prompts/memoryExtraction.json with it.
		assertNull("the removed legacy memoryExtraction prompt resolves to nothing", MemoryExtractionPrompt.resolve(null, "memoryExtraction", null, null));
		/// W2 removed the V2 array template (promptTemplate.memoryExtractionV2.json).
		assertNull("the removed memoryExtractionV2 template resolves to nothing", MemoryExtractionPrompt.resolve(null, "memoryExtractionV2", null, null));
		assertNull("an unknown name resolves to nothing", MemoryExtractionPrompt.resolve(null, "noSuchExtraction-" + UUID.randomUUID(), null, null));
	}

	@Test
	public void seededLibraryCopyIsReadFirst() {
		OrganizationContext ctx = getTestOrganization(ORG);
		BaseRecord u = seededUser(ctx);
		MemoryExtractionPrompt ma = MemoryExtractionPrompt.resolve(u, ChatUtil.MEMORY_EXTRACTION_MULTI_ASPECT, null, null);
		assertNotNull(ma);
		assertEquals("the seeded library copy is used, not the classpath", MemoryExtractionPrompt.SOURCE_LIBRARY, ma.getSource());
		assertTrue("the seeded copy carries outputFormat=multiAspect", ma.isMultiAspect());

		MemoryExtractionPrompt ep = MemoryExtractionPrompt.resolve(u, ChatUtil.MEMORY_EPISODE, null, null);
		assertNotNull(ep);
		assertEquals(MemoryExtractionPrompt.SOURCE_LIBRARY, ep.getSource());
		assertEquals(MemoryExtractionPrompt.FORMAT_EPISODES, ep.getOutputFormat());
	}

	@Test
	public void renamedCustomizedLibraryCopyIsUsedAndParsesAsItsOutputFormat() throws Exception {
		OrganizationContext ctx = getTestOrganization(ORG);
		BaseRecord u = seededUser(ctx);
		BaseRecord admin = ctx.getAdminUser();
		BaseRecord libDir = ChatLibraryUtil.findLibraryDir(u, ChatLibraryUtil.LIBRARY_PROMPT_TEMPLATES);
		assertNotNull("prompt template library", libDir);

		String name = "customExtract-" + UUID.randomUUID().toString().substring(0, 8);
		String marker = "CUSTOM-EXTRACTION-MARKER-" + UUID.randomUUID();
		BaseRecord template = RecordFactory.importRecord(ChatUtil.getPromptTemplateResource(ChatUtil.MEMORY_EXTRACTION_MULTI_ASPECT));
		template.set(FieldNames.FIELD_NAME, name);
		List<BaseRecord> sections = template.get("sections");
		List<String> lines = sections.get(0).get("lines");
		lines.add(0, marker);

		ParameterList plist = ParameterList.newParameterList(FieldNames.FIELD_PATH, libDir.get("path"));
		plist.parameter(FieldNames.FIELD_NAME, name);
		BaseRecord rec = IOSystem.getActiveContext().getFactory().newInstance(OlioModelNames.MODEL_PROMPT_TEMPLATE, admin, template, plist);
		BaseRecord created = IOSystem.getActiveContext().getAccessPoint().create(admin, rec);
		assertNotNull("fixture: custom library template created", created);
		try {
			MemoryExtractionPrompt p = MemoryExtractionPrompt.resolve(u, name, null, null);
			assertNotNull("a custom name resolves from the library", p);
			assertEquals(MemoryExtractionPrompt.SOURCE_LIBRARY, p.getSource());
			assertTrue("the customized text is used", p.getSystemPrompt().contains(marker));
			assertTrue("a renamed copy keeps the multi-aspect parser via outputFormat", p.isMultiAspect());
		}
		finally {
			IOSystem.getActiveContext().getAccessPoint().delete(admin, created);
		}
	}
}
