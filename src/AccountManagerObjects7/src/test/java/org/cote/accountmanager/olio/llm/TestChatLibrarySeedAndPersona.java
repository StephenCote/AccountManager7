package org.cote.accountmanager.olio.llm;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.cote.accountmanager.io.IOSystem;
import org.cote.accountmanager.io.OrganizationContext;
import org.cote.accountmanager.io.Query;
import org.cote.accountmanager.io.QueryUtil;
import org.cote.accountmanager.objects.tests.BaseTest;
import org.cote.accountmanager.olio.OlioUtil;
import org.cote.accountmanager.olio.llm.workflow.ChatWorkflowUtil;
import org.cote.accountmanager.olio.schema.OlioFieldNames;
import org.cote.accountmanager.olio.schema.OlioModelNames;
import org.cote.accountmanager.record.BaseRecord;
import org.cote.accountmanager.record.RecordFactory;
import org.cote.accountmanager.schema.FieldNames;
import org.junit.Test;

/// 2026-12-24 — chat library seeding, its repair, the memory diagnostic, and "Customize".
///
///  - Seeding used to drop every template's chatOptions (applyChatConfigTemplate only copied them onto
///    an existing sub-record, and a factory-new config has none) and the generalChat/rpg/coding templates
///    shipped memoryExtractionEvery=0 with extractMemories=true, which disables extraction.
///  - repairLibraryChatConfigs fills exactly those two gaps on already-seeded configs, never a set value.
///  - 2026-12-31 (Chat Workflow): the memory settings moved off chatConfig into the shipped workflows; seeding links
///    each library config to its workflow and the repair links one that has none (the cadence repair is gone).
///  - MemoryDiagnostics names every condition that silently stops extraction.
///  - ChatPersonaUtil.customizeOpenChat gives a user a character pair + a personal "Open Chat".
///
/// Runs as a plain (non-admin) test user. The one org-admin write is the repair test's fixture, which
/// has to put a library config (owned by the org admin) into the broken legacy state to repair it.
public class TestChatLibrarySeedAndPersona extends BaseTest {

	private static final String ORG = "/Development/ChatSeedPersona";

	private OrganizationContext org() {
		return getTestOrganization(ORG);
	}

	private BaseRecord user(OrganizationContext ctx, String name) {
		BaseRecord u = IOSystem.getActiveContext().getFactory().getCreateUser(ctx.getAdminUser(), name, ctx.getOrganizationId());
		assertNotNull("test user " + name, u);
		return u;
	}

	private BaseRecord seededUser() {
		OrganizationContext ctx = org();
		BaseRecord u = user(ctx, "chatSeedUser");
		ChatLibraryUtil.populateDefaults(u, "http://127.0.0.1:11435", "qwen3:8b", "ollama");
		assertTrue("library must be populated", ChatLibraryUtil.isLibraryPopulated(u));
		return u;
	}

	private BaseRecord libraryConfig(BaseRecord user, String name) {
		BaseRecord dir = ChatLibraryUtil.findLibraryDir(user, ChatLibraryUtil.LIBRARY_CHAT_CONFIGS);
		assertNotNull("library dir", dir);
		Query q = QueryUtil.createQuery(OlioModelNames.MODEL_CHAT_CONFIG, FieldNames.FIELD_NAME, name);
		q.field(FieldNames.FIELD_GROUP_ID, dir.get(FieldNames.FIELD_ID));
		q.planMost(false);
		q.setCache(false);
		BaseRecord cfg = IOSystem.getActiveContext().getSearch().findRecord(q);
		assertNotNull("library config " + name, cfg);
		return cfg;
	}

	private static double dbl(BaseRecord r, String f) {
		return ((Number) r.get(f)).doubleValue();
	}

	private static int num(BaseRecord r, String f) {
		return ((Number) r.get(f)).intValue();
	}

	private static long refId(BaseRecord r, String f) {
		BaseRecord ref = r.get(f);
		if (ref == null || !ref.hasField(FieldNames.FIELD_ID)) return 0L;
		Long id = ref.get(FieldNames.FIELD_ID);
		return id != null ? id : 0L;
	}

	/// The library workflow a chat config template is linked to (Chat Workflow: the memory settings live there now).
	private static long libraryWorkflowId(BaseRecord user, String workflowName) {
		BaseRecord wf = ChatWorkflowUtil.findLibraryWorkflow(user, workflowName);
		assertNotNull("library workflow " + workflowName, wf);
		return wf.get(FieldNames.FIELD_ID);
	}

	/// Fixture patch as the org admin (owner of /Library): identity + the named fields set to null.
	private static void nullFields(OrganizationContext ctx, BaseRecord cfg, String... fields) throws Exception {
		String[] all = new String[fields.length + 2];
		all[0] = FieldNames.FIELD_ID;
		all[1] = FieldNames.FIELD_OBJECT_ID;
		System.arraycopy(fields, 0, all, 2, fields.length);
		BaseRecord p = RecordFactory.newInstance(OlioModelNames.MODEL_CHAT_CONFIG, all);
		p.set(FieldNames.FIELD_ID, cfg.get(FieldNames.FIELD_ID));
		p.set(FieldNames.FIELD_OBJECT_ID, cfg.get(FieldNames.FIELD_OBJECT_ID));
		for (String fl : fields) p.set(fl, null);
		assertNotNull("fixture patch " + cfg.get(FieldNames.FIELD_NAME), IOSystem.getActiveContext().getAccessPoint().update(ctx.getAdminUser(), p));
	}

	@Test
	public void seedCarriesTemplateOptionsAndANonZeroMemoryCadence() {
		BaseRecord u = seededUser();
		for (String name : new String[] {"generalChat", ChatLibraryUtil.OPEN_CHAT_NAME}) {
			BaseRecord cfg = libraryConfig(u, name);
			BaseRecord opts = cfg.get("chatOptions");
			assertNotNull(name + " must carry the template's chatOptions", opts);
			assertEquals(name + " temperature (generalChat template)", 0.8, dbl(opts, "temperature"), 0.0001);
			assertEquals(name + " num_ctx (generalChat template)", 16384, num(opts, "num_ctx"));
			assertEquals(name + " repeat_penalty", 1.15, dbl(opts, "repeat_penalty"), 0.0001);
			/// Chat Workflow: the memory settings are no longer chatConfig fields; the config is linked to its shipped
			/// workflow (Open Chat uses the generalChat template, so the generalChat workflow), which carries them.
			assertFalse(name + " has no extractMemories field", cfg.hasField("extractMemories"));
			assertEquals(name + " linked to the generalChat workflow", libraryWorkflowId(u, "generalChat"), refId(cfg, "workflow"));
			ChatMemoryParams mp = ChatWorkflowUtil.memoryParamsFor(u, null, cfg);
			assertNotNull(name + " memory params resolve", mp);
			assertTrue(name + " extractMemories", mp.isExtractEnabled());
			assertEquals(name + " memoryExtractionEvery", 5, mp.getExtractionEvery());
		}
		BaseRecord rpg = libraryConfig(u, "rpg");
		assertNotNull("rpg chatOptions", rpg.get("chatOptions"));
		assertEquals("rpg top_k", 60, num(rpg.get("chatOptions"), "top_k"));
		assertEquals("rpg linked to the rpg workflow", libraryWorkflowId(u, "rpg"), refId(rpg, "workflow"));
		assertEquals("rpg memoryExtractionEvery", 5, ChatWorkflowUtil.memoryParamsFor(u, null, rpg).getExtractionEvery());
	}

	/// Open Chat seeds with usePageIndex on (a built document PageIndex is used); generalChat, which shares
	/// its template, keeps it off; a Customize copy inherits it.
	@Test
	public void openChatSeedsWithPageIndexOn() {
		BaseRecord u = seededUser();
		OrganizationContext ctx = org();
		/// Fixture: this org's library predates the change and seeding never touches an existing config, so
		/// remove Open Chat (as the org admin, the owner of /Library) and seed again to exercise the create path.
		BaseRecord old = libraryConfig(u, ChatLibraryUtil.OPEN_CHAT_NAME);
		assertTrue("fixture delete", IOSystem.getActiveContext().getAccessPoint().delete(ctx.getAdminUser(), old));
		ChatLibraryUtil.populateDefaults(u, "http://127.0.0.1:11435", "qwen3:8b", "ollama");

		BaseRecord open = libraryConfig(u, ChatLibraryUtil.OPEN_CHAT_NAME);
		assertEquals("Open Chat uses PageIndex", Boolean.TRUE, open.get("usePageIndex"));
		assertFalse("generalChat keeps the off default", Boolean.TRUE.equals(libraryConfig(u, "generalChat").get("usePageIndex")));

		BaseRecord fresh = user(ctx, "chatSeedPageIdx" + UUID.randomUUID().toString().substring(0, 6));
		ChatPersonaUtil.Result r = ChatPersonaUtil.customizeOpenChat(fresh);
		assertTrue("customize: " + r.toMap(), r.isOk());
		Query q = QueryUtil.createQuery(OlioModelNames.MODEL_CHAT_CONFIG, FieldNames.FIELD_OBJECT_ID, r.getChatConfig().get(FieldNames.FIELD_OBJECT_ID));
		q.planMost(false);
		q.setCache(false);
		BaseRecord copy = IOSystem.getActiveContext().getAccessPoint().find(fresh, q);
		assertNotNull(copy);
		assertEquals("the personal copy inherits it", Boolean.TRUE, copy.get("usePageIndex"));
	}

	/// The cadence repair (memoryExtractionEvery 0 → 5) went with the chatConfig memory fields (Chat Workflow); the
	/// repair now fills the chatOptions gap and links a library config with no workflow to its shipped workflow,
	/// never replacing a workflow someone chose.
	@Test
	public void repairFillsOnlyTheLegacyGaps() throws Exception {
		BaseRecord u = seededUser();
		OrganizationContext ctx = org();
		BaseRecord rpg = libraryConfig(u, "rpg");
		BaseRecord coding = libraryConfig(u, "coding");
		long stdId = libraryWorkflowId(u, ChatWorkflowUtil.STANDARD);
		long codingWfId = libraryWorkflowId(u, "coding");

		/// Fixture (org admin owns /Library): rpg back to the legacy (pre-workflow) seed state, coding linked to a
		/// deliberately chosen workflow the repair must not touch.
		nullFields(ctx, rpg, "chatOptions", "workflow");
		BaseRecord p2 = RecordFactory.newInstance(OlioModelNames.MODEL_CHAT_CONFIG, new String[] {FieldNames.FIELD_ID, FieldNames.FIELD_OBJECT_ID, "workflow"});
		p2.set(FieldNames.FIELD_ID, coding.get(FieldNames.FIELD_ID));
		p2.set(FieldNames.FIELD_OBJECT_ID, coding.get(FieldNames.FIELD_OBJECT_ID));
		p2.set("workflow", ChatWorkflowUtil.findLibraryWorkflow(u, ChatWorkflowUtil.STANDARD));
		assertNotNull("fixture patch coding", IOSystem.getActiveContext().getAccessPoint().update(ctx.getAdminUser(), p2));
		try {
			BaseRecord broken = libraryConfig(u, "rpg");
			assertNull("fixture must have removed rpg chatOptions", broken.get("chatOptions"));
			assertEquals("fixture must have unlinked the rpg workflow", 0L, refId(broken, "workflow"));
			assertEquals(stdId, refId(libraryConfig(u, "coding"), "workflow"));

			Map<String, List<String>> res = ChatLibraryUtil.repairLibraryChatConfigs(u);
			assertTrue("rpg must be repaired: " + res, res.get(ChatLibraryUtil.REPAIR_REPAIRED).contains("rpg"));
			assertTrue("coding needs no repair: " + res, res.get(ChatLibraryUtil.REPAIR_OK).contains("coding"));
			assertTrue("nothing failed: " + res, res.get(ChatLibraryUtil.SEED_FAILED).isEmpty());

			BaseRecord fixed = libraryConfig(u, "rpg");
			assertNotNull("rpg chatOptions restored", fixed.get("chatOptions"));
			assertEquals("rpg top_k from template", 60, num(fixed.get("chatOptions"), "top_k"));
			assertEquals("rpg linked to its shipped workflow", libraryWorkflowId(u, "rpg"), refId(fixed, "workflow"));
			assertEquals("rpg cadence from the rpg workflow", 5, ChatWorkflowUtil.memoryParamsFor(u, null, fixed).getExtractionEvery());
			assertEquals("coding's chosen workflow untouched", stdId, refId(libraryConfig(u, "coding"), "workflow"));

			/// Idempotent
			Map<String, List<String>> again = ChatLibraryUtil.repairLibraryChatConfigs(u);
			assertTrue("second repair finds nothing to do: " + again, again.get(ChatLibraryUtil.REPAIR_REPAIRED).isEmpty());
		} finally {
			/// Leave the shared fixture library as the other tests expect it: coding back on its own workflow.
			BaseRecord p3 = RecordFactory.newInstance(OlioModelNames.MODEL_CHAT_CONFIG, new String[] {FieldNames.FIELD_ID, FieldNames.FIELD_OBJECT_ID, "workflow"});
			p3.set(FieldNames.FIELD_ID, coding.get(FieldNames.FIELD_ID));
			p3.set(FieldNames.FIELD_OBJECT_ID, coding.get(FieldNames.FIELD_OBJECT_ID));
			p3.set("workflow", ChatWorkflowUtil.findWorkflowById(u, codingWfId));
			IOSystem.getActiveContext().getAccessPoint().update(ctx.getAdminUser(), p3);
		}
	}

	@Test
	public void diagnosticNamesEverySilentBlocker() {
		BaseRecord u = seededUser();
		BaseRecord lib = libraryConfig(u, ChatLibraryUtil.OPEN_CHAT_NAME);
		List<MemoryDiagnostics.Issue> issues = MemoryDiagnostics.diagnose(u, lib);
		assertTrue("library Open Chat has no character pair: " + codes(issues), codes(issues).contains(MemoryDiagnostics.NO_CHARACTER_PAIR));
		assertFalse("seeded cadence is non-zero: " + codes(issues), codes(issues).contains(MemoryDiagnostics.CADENCE_ZERO));
		assertFalse("seeded config has chatOptions: " + codes(issues), codes(issues).contains(MemoryDiagnostics.NO_CHAT_OPTIONS));
		assertFalse("the workflow resolves for the user: " + codes(issues), codes(issues).contains(MemoryDiagnostics.WORKFLOW_UNRESOLVED));
		assertEquals(MemoryDiagnostics.LEVEL_ERROR, MemoryDiagnostics.status(issues));
		Map<String, Object> report = MemoryDiagnostics.report(u, lib);
		assertEquals(Boolean.TRUE, report.get("libraryConfig"));
		assertEquals("customize is offered for a character-less system config", Boolean.TRUE, report.get("canCustomize"));

		/// No user: the workflow (and so every memory setting) cannot be resolved, and the diagnostic says so.
		assertEquals(List.of(MemoryDiagnostics.WORKFLOW_UNRESOLVED), codes(MemoryDiagnostics.diagnose(lib)));

		/// The memory settings are the workflow's step params (Chat Workflow), so the blockers are driven through them.
		ChatMemoryParams mp = ChatWorkflowUtil.memoryParamsFor(u, null, lib);
		assertNotNull(mp);
		mp.set(ChatMemoryParams.P_EVERY, 0);
		lib.setValue("chatOptions", null);
		mp.set(ChatMemoryParams.P_BUDGET, 0);
		List<String> c = codes(MemoryDiagnostics.diagnose(u, lib, mp));
		assertTrue(c.toString(), c.contains(MemoryDiagnostics.CADENCE_ZERO));
		assertTrue(c.toString(), c.contains(MemoryDiagnostics.NO_CHAT_OPTIONS));
		assertTrue(c.toString(), c.contains(MemoryDiagnostics.RECALL_DISABLED));
		mp.setExtractEnabled(false);
		c = codes(MemoryDiagnostics.diagnose(u, lib, mp));
		assertTrue(c.toString(), c.contains(MemoryDiagnostics.EXTRACT_DISABLED));
		assertFalse("disabled supersedes cadence: " + c, c.contains(MemoryDiagnostics.CADENCE_ZERO));
	}

	/// 2026-12-29: the status check looked only for the legacy prompts/<name>.json, so both shipped extraction
	/// templates (templates/promptTemplate.<name>.json, seeded into the PromptTemplates library) were reported
	/// PROMPT_NOT_FOUND ("every extraction returns nothing") while extraction resolved and used them. The check
	/// must follow MemoryExtractionPrompt.resolve: library (as the user), then the shipped resource.
	@Test
	public void diagnosticFindsExtractionTemplatesWhereExtractionDoes() {
		BaseRecord u = seededUser();
		BaseRecord lib = libraryConfig(u, ChatLibraryUtil.OPEN_CHAT_NAME);
		/// The extraction prompt is a memory.extract step param (Chat Workflow), handed to the diagnostic as mp.
		ChatMemoryParams mp = ChatWorkflowUtil.memoryParamsFor(u, null, lib);
		assertNotNull(mp);
		mp.setExtractEnabled(true);
		for (String name : new String[] {ChatUtil.MEMORY_EXTRACTION_V2, ChatUtil.MEMORY_EXTRACTION_MULTI_ASPECT}) {
			mp.set(ChatMemoryParams.P_PROMPT, name);
			List<String> c = codes(MemoryDiagnostics.diagnose(u, lib, mp));
			assertFalse(name + " resolves for extraction, so it is not PROMPT_NOT_FOUND: " + c, c.contains(MemoryDiagnostics.PROMPT_NOT_FOUND));
			@SuppressWarnings("unchecked")
			Map<String, Object> settings = (Map<String, Object>) MemoryDiagnostics.report(u, lib, mp).get("settings");
			assertEquals(name, settings.get("memoryExtractionPrompt"));
			assertEquals(name + " is read from the seeded library first", MemoryExtractionPrompt.SOURCE_LIBRARY, settings.get("memoryExtractionPromptSource"));
			/// No user: the library step is skipped and the shipped templates/ resource answers.
			List<String> noUser = codes(MemoryDiagnostics.diagnose(null, lib, mp));
			assertFalse(name + " without a user: " + noUser, noUser.contains(MemoryDiagnostics.PROMPT_NOT_FOUND));
			assertEquals(MemoryExtractionPrompt.SOURCE_RESOURCE, MemoryDiagnostics.promptSource(null, name, lib));
		}
		mp.set(ChatMemoryParams.P_PROMPT, "noSuchExtractionPrompt" + System.currentTimeMillis());
		assertTrue("an unknown prompt is still reported", codes(MemoryDiagnostics.diagnose(u, lib, mp)).contains(MemoryDiagnostics.PROMPT_NOT_FOUND));
	}

	/// Customize copies the library Open Chat. On a library seeded before 2026-12-24 (no chatOptions) and before the
	/// Chat Workflow (no workflow link) a plain copy would lack both; the copy must come out with the template's
	/// options and linked to the shipped generalChat workflow (whose memory.extract cadence is 5), written as the user,
	/// while the library config itself is left alone.
	@Test
	public void customizeOnAnUnrepairedLibraryStillYieldsAWorkingCopy() throws Exception {
		BaseRecord seeder = seededUser();
		OrganizationContext ctx = org();
		BaseRecord lib = libraryConfig(seeder, ChatLibraryUtil.OPEN_CHAT_NAME);
		/// A user with no ~/Chat/Open Chat yet, so customize clones the (broken) library config.
		BaseRecord u = user(ctx, "chatSeedLegacy" + UUID.randomUUID().toString().substring(0, 6));
		try {
			nullFields(ctx, lib, "chatOptions", "workflow");
			BaseRecord broken = libraryConfig(seeder, ChatLibraryUtil.OPEN_CHAT_NAME);
			assertNull(broken.get("chatOptions"));
			assertEquals(0L, refId(broken, "workflow"));

			ChatPersonaUtil.Result r = ChatPersonaUtil.customizeOpenChat(u);
			assertTrue("customize must succeed: " + r.toMap(), r.isOk());
			Query q = QueryUtil.createQuery(OlioModelNames.MODEL_CHAT_CONFIG, FieldNames.FIELD_OBJECT_ID, r.getChatConfig().get(FieldNames.FIELD_OBJECT_ID));
			q.planMost(false);
			q.setCache(false);
			BaseRecord copy = IOSystem.getActiveContext().getAccessPoint().find(u, q);
			assertNotNull(copy);
			assertNotNull("copy gets the template's chatOptions", copy.get("chatOptions"));
			assertEquals("copy num_ctx from the generalChat template", 16384, num(copy.get("chatOptions"), "num_ctx"));
			assertEquals("copy linked to the generalChat workflow", libraryWorkflowId(u, "generalChat"), refId(copy, "workflow"));
			assertEquals("copy cadence from the workflow", 5, ChatWorkflowUtil.memoryParamsFor(u, null, copy).getExtractionEvery());
			List<String> c = codes(MemoryDiagnostics.diagnose(u, copy));
			assertFalse(c.toString(), c.contains(MemoryDiagnostics.WORKFLOW_UNRESOLVED));
			assertFalse(c.toString(), c.contains(MemoryDiagnostics.CADENCE_ZERO));
			assertFalse(c.toString(), c.contains(MemoryDiagnostics.NO_CHAT_OPTIONS));
			assertFalse(c.toString(), c.contains(MemoryDiagnostics.NO_CHARACTER_PAIR));

			BaseRecord libAfter = libraryConfig(seeder, ChatLibraryUtil.OPEN_CHAT_NAME);
			assertNull("the library config is not touched by a user's customize", libAfter.get("chatOptions"));
			assertEquals(0L, refId(libAfter, "workflow"));
		} finally {
			/// Leave the shared fixture library as the other tests expect it.
			ChatLibraryUtil.repairLibraryChatConfigs(seeder);
		}
	}

	private static List<String> codes(List<MemoryDiagnostics.Issue> issues) {
		return issues.stream().map(MemoryDiagnostics.Issue::getCode).collect(java.util.stream.Collectors.toList());
	}

	@Test
	public void customizeCreatesTheDragonPairAndAPersonalOpenChat() throws Exception {
		BaseRecord u = seededUser();
		/// Start from "no personal Open Chat" (like chatMemoryStatus.spec.js), so a copy left by an earlier run —
		/// possibly pointing at a previous default character — is not reused and the create path is exercised.
		BaseRecord chatDir = IOSystem.getActiveContext().getPathUtil().findPath(u, org.cote.accountmanager.schema.ModelNames.MODEL_GROUP,
			ChatPersonaUtil.CHAT_PATH, "DATA", u.get(FieldNames.FIELD_ORGANIZATION_ID));
		if (chatDir != null) {
			BaseRecord prior = ChatPersonaUtil.findChatConfig(u, chatDir, ChatLibraryUtil.OPEN_CHAT_NAME);
			if (prior != null) assertTrue("fixture delete of prior ~/Chat Open Chat", IOSystem.getActiveContext().getAccessPoint().delete(u, prior));
		}
		ChatPersonaUtil.Result r = ChatPersonaUtil.customizeOpenChat(u);
		assertTrue("customize must succeed: " + r.toMap(), r.isOk());
		String cfgOid = r.getChatConfig().get(FieldNames.FIELD_OBJECT_ID);

		/// The personal config: in ~/Chat, owned by the user, both characters set, template options copied.
		Query q = QueryUtil.createQuery(OlioModelNames.MODEL_CHAT_CONFIG, FieldNames.FIELD_OBJECT_ID, cfgOid);
		q.planMost(false);
		q.setCache(false);
		BaseRecord cfg = IOSystem.getActiveContext().getAccessPoint().find(u, q);
		assertNotNull("user can read their Open Chat", cfg);
		assertEquals(ChatLibraryUtil.OPEN_CHAT_NAME, cfg.get(FieldNames.FIELD_NAME));
		assertTrue("lives in the user's ~/Chat: " + cfg.get(FieldNames.FIELD_GROUP_PATH), ((String) cfg.get(FieldNames.FIELD_GROUP_PATH)).endsWith("/Chat"));
		assertEquals("owned by the user", (long) u.get(FieldNames.FIELD_ID), (long) cfg.get(FieldNames.FIELD_OWNER_ID));
		assertNotNull("systemCharacter set", cfg.get("systemCharacter"));
		assertNotNull("userCharacter set", cfg.get("userCharacter"));
		assertNotNull("chatOptions copied from the library config", cfg.get("chatOptions"));
		List<String> c = codes(MemoryDiagnostics.diagnose(u, cfg));
		assertFalse("no longer missing a pair: " + c, c.contains(MemoryDiagnostics.NO_CHARACTER_PAIR));
		assertEquals("customized config is not offered customize again", Boolean.FALSE, MemoryDiagnostics.report(u, cfg).get("canCustomize"));

		/// The system default character: female basilisk (custom race O), 25, with the portrait.
		BaseRecord sysRef = cfg.get("systemCharacter");
		Query pq = QueryUtil.createQuery(OlioModelNames.MODEL_CHAR_PERSON, FieldNames.FIELD_ID, sysRef.get(FieldNames.FIELD_ID));
		OlioUtil.planMost(pq);
		pq.setCache(false);
		BaseRecord sys = IOSystem.getActiveContext().getAccessPoint().find(u, pq);
		assertNotNull("user can read the system character", sys);
		assertEquals("Basi", sys.get(FieldNames.FIELD_FIRST_NAME));
		assertEquals("Lisk", sys.get("lastName"));
		assertEquals("female", sys.get(FieldNames.FIELD_GENDER));
		assertEquals(25, num(sys, FieldNames.FIELD_AGE));
		List<String> race = sys.get("race");
		assertTrue("custom race O: " + race, race != null && race.contains("O"));
		assertEquals("basilisk", sys.get("raceLabel"));
		/// The template's default statistics, not zeros. Read the statistics record itself, fresh.
		BaseRecord statRef = sys.get(OlioFieldNames.FIELD_STATISTICS);
		assertNotNull("statistics", statRef);
		Query sq = QueryUtil.createQuery(OlioModelNames.MODEL_CHAR_STATISTICS, FieldNames.FIELD_ID, statRef.get(FieldNames.FIELD_ID));
		sq.setRequest(new String[] {FieldNames.FIELD_ID, "intelligence", "physicalStrength", "agility", "charisma", "luck"});
		sq.setCache(false);
		BaseRecord stats = IOSystem.getActiveContext().getAccessPoint().find(u, sq);
		assertNotNull("statistics readable", stats);
		assertEquals(18, num(stats, "intelligence"));
		assertEquals(12, num(stats, "physicalStrength"));
		assertEquals(16, num(stats, "agility"));
		assertEquals(18, num(stats, "charisma"));
		assertEquals(4, num(stats, "luck"));
		BaseRecord profRef = sys.get(FieldNames.FIELD_PROFILE);
		assertNotNull("profile", profRef);
		/// Read the profile itself, fresh: the charPerson plan does not carry profile.portrait.
		Query prq = QueryUtil.createQuery(org.cote.accountmanager.schema.ModelNames.MODEL_PROFILE, FieldNames.FIELD_ID, profRef.get(FieldNames.FIELD_ID));
		prq.setRequest(new String[] {FieldNames.FIELD_ID, FieldNames.FIELD_OBJECT_ID, "portrait"});
		prq.setCache(false);
		BaseRecord profile = IOSystem.getActiveContext().getAccessPoint().find(u, prq);
		assertNotNull("profile readable", profile);
		BaseRecord portrait = profile.get("portrait");
		assertNotNull("portrait linked to profile", portrait);

		/// The portrait bytes are the shipped PNG.
		Query iq = QueryUtil.createQuery(org.cote.accountmanager.schema.ModelNames.MODEL_DATA, FieldNames.FIELD_ID, portrait.get(FieldNames.FIELD_ID));
		iq.planMost(false);
		iq.setCache(false);
		BaseRecord img = IOSystem.getActiveContext().getAccessPoint().find(u, iq);
		assertNotNull("portrait image readable", img);
		assertEquals("image/png", img.get(FieldNames.FIELD_CONTENT_TYPE));
		byte[] bytes = org.cote.accountmanager.util.ByteModelUtil.getValue(img);
		byte[] shipped = org.cote.accountmanager.util.ResourceUtil.getInstance().getBinaryResource("olio/llm/templates/charPerson.systemDefault.png");
		assertNotNull(shipped);
		assertEquals("portrait bytes are the shipped resource", shipped.length, bytes.length);

		/// Idempotent: a second call reuses everything.
		ChatPersonaUtil.Result r2 = ChatPersonaUtil.customizeOpenChat(u);
		assertTrue(r2.isOk());
		assertEquals(ChatPersonaUtil.STATUS_EXISTS, r2.getStatus());
		String cfgOid2 = r2.getChatConfig().get(FieldNames.FIELD_OBJECT_ID);
		assertEquals("same config", cfgOid, cfgOid2);
		String sysOid = sysRef.get(FieldNames.FIELD_OBJECT_ID);
		BaseRecord sys2 = r2.getChatConfig().get("systemCharacter");
		String sysOid2 = sys2.get(FieldNames.FIELD_OBJECT_ID);
		assertEquals("same system character", sysOid, sysOid2);
	}
}
