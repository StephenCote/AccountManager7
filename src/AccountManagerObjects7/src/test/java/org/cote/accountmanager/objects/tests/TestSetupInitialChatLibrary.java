package org.cote.accountmanager.objects.tests;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.Arrays;
import java.util.List;
import java.util.Map;

import org.cote.accountmanager.io.IOSystem;
import org.cote.accountmanager.io.OrganizationContext;
import org.cote.accountmanager.io.Query;
import org.cote.accountmanager.io.QueryUtil;
import org.cote.accountmanager.olio.llm.ChatLibraryUtil;
import org.cote.accountmanager.olio.llm.LLMServiceEnumType;
import org.cote.accountmanager.olio.schema.OlioModelNames;
import org.cote.accountmanager.record.BaseRecord;
import org.cote.accountmanager.schema.FieldNames;
import org.cote.accountmanager.schema.ModelNames;
import org.cote.accountmanager.util.SetupUtil;
import org.junit.Test;

/// Integration tests for the first-run setup chat-library step (SetupUtil.applyInitialChatLibrary,
/// validateChatLibrary) and the post-setup service status report (SetupUtil.postSetupSystemCheck), against
/// the live database. No Tomcat/Service7.
///
/// Like TestSetupInitialFeatures, this never calls runSetup: it writes the irreversible setup marker and can
/// run only once per database. runSetup's step 5b calls exactly applyInitialChatLibrary(orgAdmin, ...).
///
/// The org admin appears only as the WRITE actor, which is what runSetup passes. The assertion that the
/// library is usable reads it through a DIFFERENT plain user in the same organization via AccessPoint (PBAC),
/// which is how chat consumers (ChatUtil.getLibraryConfig) reach it.
///
/// populateDefaults is idempotent - an org that already has a library keeps it - so a stable org would only
/// prove anything on its first run. Each run therefore uses a fresh sub-organization.
public class TestSetupInitialChatLibrary extends BaseTest {

	private static final String ORG_PATH = "/Development/SetupChat" + System.currentTimeMillis();
	private static final String READER_NAME = "setupchatreader";

	private String llmUrl() {
		String u = testProperties.getProperty("test.llm.ollama.server");
		return (u != null && !u.isBlank()) ? u.trim() : "http://127.0.0.1:11434";
	}

	private String llmModel() {
		String m = testProperties.getProperty("test.llm.ollama.model");
		return (m != null && !m.isBlank()) ? m.trim() : "qwen3:8b";
	}

	private OrganizationContext org() {
		OrganizationContext octx = getTestOrganization(ORG_PATH);
		assertNotNull("Could not resolve " + ORG_PATH, octx);
		assertTrue(ORG_PATH + " is not initialized", octx.isInitialized());
		return octx;
	}

	@Test
	public void TestValidateChatLibrary() {
		assertNull("both blank is a skip, not an error", SetupUtil.validateChatLibrary(null, "  ", null));
		assertNull(SetupUtil.validateChatLibrary("http://h:11434", "qwen3:8b", "ollama"));
		assertNull(SetupUtil.validateChatLibrary("https://h/v1", "gpt-x", "OPENAI_COMPAT"));
		assertNull("blank type defaults to ollama", SetupUtil.validateChatLibrary("http://h:11434", "m", ""));
		assertNotNull("model without URL", SetupUtil.validateChatLibrary("", "m", "ollama"));
		assertNotNull("URL without model", SetupUtil.validateChatLibrary("http://h:11434", "", "ollama"));
		assertNotNull("non-http scheme", SetupUtil.validateChatLibrary("ftp://h", "m", "ollama"));
		assertNotNull("model with a space", SetupUtil.validateChatLibrary("http://h", "a b", "ollama"));
		/// The two values the old chat library wizard offers that are NOT LLMServiceEnumType values.
		assertNotNull("llamacpp is not an enum value", SetupUtil.validateChatLibrary("http://h", "m", "llamacpp"));
		assertNotNull("custom is not an enum value", SetupUtil.validateChatLibrary("http://h", "m", "custom"));
		assertNotNull("emulator is deliberately not offered", SetupUtil.validateChatLibrary("http://h", "m", "emulator"));
		assertEquals(LLMServiceEnumType.OLLAMA, SetupUtil.resolveChatServiceType(null));
		assertEquals(LLMServiceEnumType.OPENAI_COMPAT, SetupUtil.resolveChatServiceType("openai_compat"));
	}

	@Test
	public void TestNoOpAndInvalidAreNonFatal() {
		assertFalse("no org admin, even with blank settings (blank now seeds defaults)", SetupUtil.applyInitialChatLibrary(null, null, null, null));
		assertFalse("no org admin", SetupUtil.applyInitialChatLibrary(null, "http://h:11434", "m", "ollama"));
		BaseRecord admin = org().getAdminUser();
		assertFalse("invalid type must not seed", SetupUtil.applyInitialChatLibrary(admin, "http://h:11434", "m", "custom"));
		assertFalse("rejected settings left the library empty", ChatLibraryUtil.isLibraryPopulated(admin));
	}

	@Test
	public void TestSeedsLibraryReadableByPlainUserAndChecksIt() {
		/// The probe below runs only when BOTH llm tiers are on: this test turns the /System llm switch on for its
		/// own duration (snapshot/restore, deleting the row if it created it) and seeds as Setup does with llm
		/// ticked, so the seeded connection is created enabled.
		Map<String, Boolean> snapshot = ServiceTestGate.snapshot();
		try {
			assertTrue(ServiceTestGate.setEnabled(org.cote.accountmanager.util.ServerConfigUtil.SERVER_LLM, true));
			seedsLibraryReadableByPlainUserAndChecksIt();
		}
		finally {
			assertTrue(ServiceTestGate.restore(snapshot));
		}
	}

	private void seedsLibraryReadableByPlainUserAndChecksIt() {
		OrganizationContext octx = org();
		BaseRecord admin = octx.getAdminUser();
		assertNotNull(admin);

		assertTrue("seeding failed", SetupUtil.applyInitialChatLibrary(admin, " " + llmUrl() + " ", llmModel(), "OLLAMA", Boolean.TRUE));
		assertTrue(ChatLibraryUtil.isLibraryPopulated(admin));

		/// The connection carries the URL the operator entered (trimmed).
		BaseRecord connDir = ChatLibraryUtil.findLibraryDir(admin, ChatLibraryUtil.LIBRARY_CONNECTIONS);
		assertNotNull("no /Library/Connections", connDir);
		Query cq = QueryUtil.createQuery(ModelNames.MODEL_CONNECTION, FieldNames.FIELD_NAME, ChatLibraryUtil.DEFAULT_CONNECTION_NAME);
		cq.field(FieldNames.FIELD_GROUP_ID, connDir.get(FieldNames.FIELD_ID));
		cq.setRequest(new String[] {FieldNames.FIELD_ID, FieldNames.FIELD_NAME, "serverUrl", FieldNames.FIELD_ENABLED});
		BaseRecord conn = IOSystem.getActiveContext().getSearch().findRecord(cq);
		assertNotNull("library connection not created", conn);
		assertEquals(llmUrl(), conn.get("serverUrl"));
		assertTrue("Setup with llm ticked creates the seeded connection enabled", org.cote.accountmanager.olio.llm.ChatUtil.isConnectionEnabled(conn));

		/// A plain user in the org reads generalChat through PBAC and sees the model + service type.
		BaseRecord reader = getCreateUser(READER_NAME, octx);
		assertNotNull("reader is null - check $minLen5 against " + READER_NAME, reader);
		BaseRecord chatDir = ChatLibraryUtil.findLibraryDir(admin, ChatLibraryUtil.LIBRARY_CHAT_CONFIGS);
		assertNotNull("no /Library/ChatConfigs", chatDir);
		Query q = QueryUtil.createQuery(OlioModelNames.MODEL_CHAT_CONFIG, FieldNames.FIELD_NAME, "generalChat");
		q.field(FieldNames.FIELD_GROUP_ID, (long) chatDir.get(FieldNames.FIELD_ID));
		q.field(FieldNames.FIELD_ORGANIZATION_ID, (long) octx.getOrganizationId());
		q.setRequest(new String[] {FieldNames.FIELD_ID, FieldNames.FIELD_OBJECT_ID, FieldNames.FIELD_NAME,
			FieldNames.FIELD_GROUP_ID, FieldNames.FIELD_ORGANIZATION_ID, "model", "serviceType"});
		BaseRecord cfg = IOSystem.getActiveContext().getAccessPoint().find(reader, q);
		assertNotNull("plain user cannot read the seeded generalChat config", cfg);
		assertEquals(llmModel(), cfg.get("model"));
		assertEquals(LLMServiceEnumType.OLLAMA, cfg.getEnum("serviceType"));

		/// Post-setup report: deployment checks plus this org's connection rows, labelled.
		Map<String, Object> rep = SetupUtil.postSetupSystemCheck(null, Arrays.asList(ORG_PATH));
		assertNotNull("post-setup check returned null - see the log", rep);
		assertNotNull(rep.get("status"));
		@SuppressWarnings("unchecked")
		List<Map<String, Object>> checks = (List<Map<String, Object>>) rep.get("checks");
		assertNotNull(checks);
		assertTrue("no db check in " + checks, checks.stream().anyMatch(c -> "db".equals(c.get("name"))));
		@SuppressWarnings("unchecked")
		List<Map<String, Object>> conns = (List<Map<String, Object>>) rep.get("connections");
		assertNotNull(conns);
		Map<String, Object> row = conns.stream()
			.filter(c -> ORG_PATH.equals(c.get("organization")) && ChatLibraryUtil.DEFAULT_CONNECTION_NAME.equals(c.get("name")))
			.findFirst().orElse(null);
		assertNotNull("seeded connection not in the report: " + conns, row);
		logger.info("Post-setup check: overall=" + rep.get("status") + " seededConnection=" + row.get("status")
			+ " reason=" + row.get("reason") + " detail=" + row.get("detail"));
		assertTrue("seeded connection was not probed: " + row,
			Arrays.asList("ok", "warn", "fail").contains(String.valueOf(row.get("status"))));
	}

	/// Setup ALWAYS seeds the library (Stephen, 2026-12-25). With no chat URL/model it uses exactly what
	/// POST /rest/chat/library/init uses with no body - populateDefaults(user, null, null, null): the connection
	/// keeps the system.connection serverUrl model default and the chatConfigs keep the olio.llm.chatConfig model
	/// default. The connection's Enabled mirrors the operator's llm tick, both ways. Each leg uses its own fresh
	/// organization (populateDefaults is idempotent), separate from ORG_PATH so TestNoOpAndInvalidAreNonFatal's
	/// "left the library empty" assertion is unaffected.
	@Test
	public void TestBlankSettingsSeedDefaultsAndEnabledMirrorsTick() throws Exception {
		for(boolean ticked : new boolean[] { true, false }) {
			String path = ORG_PATH + "Defaults" + (ticked ? "On" : "Off");
			OrganizationContext octx = getTestOrganization(path);
			assertNotNull("Could not resolve " + path, octx);
			BaseRecord admin = octx.getAdminUser();
			assertTrue("setup with no chat URL/model must still seed", SetupUtil.applyInitialChatLibrary(admin, null, " ", null, ticked));
			assertTrue(ChatLibraryUtil.isLibraryPopulated(admin));

			BaseRecord connDir = ChatLibraryUtil.findLibraryDir(admin, ChatLibraryUtil.LIBRARY_CONNECTIONS);
			assertNotNull(connDir);
			Query cq = QueryUtil.createQuery(ModelNames.MODEL_CONNECTION, FieldNames.FIELD_NAME, ChatLibraryUtil.DEFAULT_CONNECTION_NAME);
			cq.field(FieldNames.FIELD_GROUP_ID, connDir.get(FieldNames.FIELD_ID));
			cq.setRequest(new String[] {FieldNames.FIELD_ID, FieldNames.FIELD_NAME, "serverUrl", FieldNames.FIELD_ENABLED});
			cq.setCache(false);
			BaseRecord conn = IOSystem.getActiveContext().getSearch().findRecord(cq);
			assertNotNull("library connection not created", conn);
			assertEquals("connection keeps the model-default serverUrl, as library init does",
				(String) org.cote.accountmanager.record.RecordFactory.newInstance(ModelNames.MODEL_CONNECTION).get("serverUrl"), (String) conn.get("serverUrl"));
			assertEquals("Enabled mirrors the llm tick", ticked, org.cote.accountmanager.olio.llm.ChatUtil.isConnectionEnabled(conn));

			BaseRecord chatDir = ChatLibraryUtil.findLibraryDir(admin, ChatLibraryUtil.LIBRARY_CHAT_CONFIGS);
			assertNotNull(chatDir);
			Query q = QueryUtil.createQuery(OlioModelNames.MODEL_CHAT_CONFIG, FieldNames.FIELD_NAME, "generalChat");
			q.field(FieldNames.FIELD_GROUP_ID, (long) chatDir.get(FieldNames.FIELD_ID));
			q.field(FieldNames.FIELD_ORGANIZATION_ID, (long) octx.getOrganizationId());
			q.setRequest(new String[] {FieldNames.FIELD_ID, FieldNames.FIELD_NAME, "model"});
			q.setCache(false);
			BaseRecord cfg = IOSystem.getActiveContext().getSearch().findRecord(q);
			assertNotNull("generalChat not seeded", cfg);
			assertEquals("chatConfig keeps the model-default model, as library init does",
				(String) org.cote.accountmanager.record.RecordFactory.newInstance(OlioModelNames.MODEL_CHAT_CONFIG).get("model"), (String) cfg.get("model"));
			logger.info("[SETUP-DEFAULTS] ticked=" + ticked + " serverUrl=" + conn.get("serverUrl") + " model=" + cfg.get("model")
				+ " enabled=" + org.cote.accountmanager.olio.llm.ChatUtil.isConnectionEnabled(conn));
		}
	}
}
