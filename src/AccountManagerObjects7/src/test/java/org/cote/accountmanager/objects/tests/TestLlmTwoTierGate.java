package org.cote.accountmanager.objects.tests;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.Map;
import java.util.UUID;

import org.cote.accountmanager.exceptions.ServiceDisabledException;
import org.cote.accountmanager.io.IOSystem;
import org.cote.accountmanager.io.OrganizationContext;
import org.cote.accountmanager.io.Query;
import org.cote.accountmanager.io.QueryUtil;
import org.cote.accountmanager.io.SystemTaskQueue;
import org.cote.accountmanager.objects.tests.olio.OlioTestUtil;
import org.cote.accountmanager.objects.tests.olio.OlioTestUtil.ConnectionTarget;
import org.cote.accountmanager.olio.llm.ChatLibraryUtil;
import org.cote.accountmanager.olio.llm.ChatUtil;
import org.cote.accountmanager.olio.schema.OlioModelNames;
import org.cote.accountmanager.record.BaseRecord;
import org.cote.accountmanager.record.RecordFactory;
import org.cote.accountmanager.schema.AccessSchema;
import org.cote.accountmanager.schema.FieldNames;
import org.cote.accountmanager.schema.ModelNames;
import org.cote.accountmanager.schema.type.ConnectionDialectEnumType;
import org.cote.accountmanager.schema.type.ConnectionUpstreamEnumType;
import org.cote.accountmanager.schema.type.RoleEnumType;
import org.cote.accountmanager.schema.type.SystemTaskEnumType;
import org.cote.accountmanager.util.AdminMaintenanceUtil;
import org.cote.accountmanager.util.ServerConfigUtil;
import org.cote.accountmanager.util.SetupUtil;
import org.cote.accountmanager.util.SystemCheckUtil;
import org.junit.Test;

/// LLM two-tier admission (Stephen, 2026-12-24), live DB, no LLM call is ever made:
///   tier 1 = the /System `llm` switch; tier 2 = `enabled` on the system.connection the chatConfig references.
///
///  (a) /System llm on + connection off  -> refused, tier=connection, the message NAMES the connection (no URL);
///  (b) both on                          -> admitted (the projected connection is returned);
///  (c) /System llm off + connection on  -> refused, tier=system;
///  (d) a chatConfig with no connection  -> refused with the "has no connection; link ... and enable it" message;
///  (e) PBAC: the connection's OWNER can patch enabled; a different non-admin user in the same org cannot (false,
///      the stored value is unchanged);
///  (f) SystemCheckUtil reports a disabled connection row `disabled` with the connection-tier text and 0 latency
///      (no probe), and the /System-off text when tier 1 is off;
///  plus the SystemTaskQueue worker predicate on both tiers for a CHAT task carrying the chatConfig.
///
/// Subjects: t2Owner / t2Stranger (plain users) and t2Admin (AccountAdministrators of the test org, NOT the org's
/// admin principal) in /Development/LlmTier2. The /System admin principal only toggles the llm switch; the snapshot
/// (values AND record existence) is restored in finally. The connection URL is a TEST-NET address that is never
/// contacted (nothing here gets past a gate into a call).
public class TestLlmTwoTierGate extends BaseTest {

	private static final String ORG = "/Development/LlmTier2";
	private static final String DEAD_URL = "http://192.0.2.1:11434";

	private OrganizationContext org() {
		OrganizationContext o = getTestOrganization(ORG);
		assertNotNull(o);
		return o;
	}

	private BaseRecord user(String name) {
		BaseRecord u = getCreateUser(name, org());
		assertNotNull(name, u);
		return u;
	}

	private BaseRecord orgAdminRoleUser(String name) {
		OrganizationContext o = org();
		BaseRecord u = user(name);
		BaseRecord role = AccessSchema.getSystemRole(AccessSchema.ROLE_ACCOUNT_ADMINISTRATOR, RoleEnumType.USER.toString(), o.getOrganizationId());
		assertNotNull(role);
		/// The grant is an admin act: the org admin principal is the setup actor only, never the subject.
		ioContext.getMemberUtil().member(o.getAdminUser(), role, u, null, true);
		assertTrue(AdminMaintenanceUtil.isAdministrator(u, o.getOrganizationId()));
		return u;
	}

	private static ServiceDisabledException refused(Runnable r) {
		try {
			r.run();
		}
		catch(ServiceDisabledException e) {
			return e;
		}
		fail("expected ServiceDisabledException, the call was admitted");
		return null;
	}

	private BaseRecord connOf(BaseRecord owner, BaseRecord cfg) {
		BaseRecord ref = cfg.get("connection");
		assertNotNull("test chatConfig carries a connection", ref);
		BaseRecord c = OlioTestUtil.readConnection(owner, (long) ref.get(FieldNames.FIELD_ID));
		assertNotNull(c);
		return c;
	}

	private void delete(BaseRecord owner, BaseRecord rec, String model) {
		if(rec == null) return;
		try {
			rec.setSchema(model);
			IOSystem.getActiveContext().getAccessPoint().delete(owner, rec);
		}
		catch(Exception e) {
			logger.warn("cleanup " + model + ": " + e.getMessage());
		}
	}

	@Test
	public void TestTwoTiers() throws Exception {
		Map<String, Boolean> snapshot = ServiceTestGate.snapshot();
		BaseRecord owner = user("t2Owner");
		BaseRecord stranger = user("t2Stranger");
		String sfx = UUID.randomUUID().toString().substring(0, 8);
		String cfgName = "T2 Gate " + sfx;
		BaseRecord cfg = null;
		BaseRecord conn = null;
		BaseRecord noConnCfg = null;
		try {
			cfg = OlioTestUtil.getCreateChatConfig(owner, cfgName,
				new ConnectionTarget(DEAD_URL, null, ConnectionDialectEnumType.OLLAMA, ConnectionUpstreamEnumType.OLLAMA, 10), "qwen3:8b", 10, false);
			assertNotNull(cfg);
			conn = connOf(owner, cfg);
			String connName = conn.get(FieldNames.FIELD_NAME);
			assertTrue("the test helper enables its own connection", ChatUtil.isConnectionEnabled(conn));

			/// (b) both on -> admitted.
			assertTrue(ServiceTestGate.setEnabled(ServerConfigUtil.SERVER_LLM, true));
			BaseRecord admitted = ChatUtil.requireLlmEnabled(owner, cfg);
			assertNotNull("both tiers on: admitted", admitted);
			assertEquals((Object) conn.get(FieldNames.FIELD_ID), (Object) admitted.get(FieldNames.FIELD_ID));
			assertTrue(ChatUtil.isLlmEnabled(owner, cfg));

			/// (a) /System on, connection off -> refused, names the connection, never the URL.
			assertTrue("owner can turn their connection off", ChatLibraryUtil.setConnectionEnabled(owner, conn, false));
			assertFalse(ChatUtil.isConnectionEnabled(OlioTestUtil.readConnection(owner, (long) conn.get(FieldNames.FIELD_ID))));
			final BaseRecord fcfg = cfg;
			ServiceDisabledException a = refused(() -> ChatUtil.requireLlmEnabled(owner, fcfg));
			assertEquals(ServerConfigUtil.SERVER_LLM, a.getService());
			assertEquals(ServiceDisabledException.TIER_CONNECTION, a.getTier());
			assertTrue("message names the connection: " + a.getMessage(), a.getMessage().contains("'" + connName + "'"));
			assertFalse("message carries no URL: " + a.getMessage(), a.getMessage().contains("://") || a.getMessage().contains("192.0.2.1"));
			assertFalse("quiet twin", ChatUtil.isLlmEnabled(owner, cfg));
			/// The gate re-reads fresh every admission: the PATCH above was seen immediately (no cache to wait out).
			/// A partial chatConfig (common fields only, no `connection` field) is re-read for its FK and gated the same.
			BaseRecord partial = RecordFactory.newInstance(OlioModelNames.MODEL_CHAT_CONFIG, new String[] { FieldNames.FIELD_ID, FieldNames.FIELD_NAME });
			partial.set(FieldNames.FIELD_ID, cfg.get(FieldNames.FIELD_ID));
			partial.set(FieldNames.FIELD_NAME, cfgName);
			assertEquals(ServiceDisabledException.TIER_CONNECTION, refused(() -> ChatUtil.requireLlmEnabled(owner, partial)).getTier());

			/// Worker predicate: a CHAT task carrying this chatConfig is refused on tier 2, admitted once it is on.
			BaseRecord task = RecordFactory.newInstance(ModelNames.MODEL_TASK_REQUEST);
			task.set("id", UUID.randomUUID().toString());
			task.set("type", SystemTaskEnumType.CHAT);
			task.set("taskModelType", OlioModelNames.MODEL_OPENAI_REQUEST);
			task.set("dataType", OlioModelNames.MODEL_CHAT_CONFIG);
			task.set("data", cfg);
			assertEquals("task refused: connection off", ServerConfigUtil.SERVER_LLM, SystemTaskQueue.refusedService(task));

			/// (e) PBAC: a different non-admin user may not flip it; the value is unchanged.
			assertFalse("stranger cannot enable someone else's connection", ChatLibraryUtil.setConnectionEnabled(stranger, conn, true));
			assertFalse("value unchanged after the denied write",
				ChatUtil.isConnectionEnabled(OlioTestUtil.readConnection(owner, (long) conn.get(FieldNames.FIELD_ID))));
			assertTrue("the owner can turn it back on", ChatLibraryUtil.setConnectionEnabled(owner, conn, true));
			assertTrue(ChatUtil.isConnectionEnabled(OlioTestUtil.readConnection(owner, (long) conn.get(FieldNames.FIELD_ID))));
			assertFalse("stranger cannot disable it either", ChatLibraryUtil.setConnectionEnabled(stranger, conn, false));
			assertTrue("still on", ChatUtil.isConnectionEnabled(OlioTestUtil.readConnection(owner, (long) conn.get(FieldNames.FIELD_ID))));
			assertNull("task admitted: both tiers on", SystemTaskQueue.refusedService(task));

			/// (c) /System off, connection on -> refused on tier 1.
			assertTrue(ServiceTestGate.setEnabled(ServerConfigUtil.SERVER_LLM, false));
			ServiceDisabledException c = refused(() -> ChatUtil.requireLlmEnabled(owner, fcfg));
			assertEquals(ServerConfigUtil.SERVER_LLM, c.getService());
			assertEquals(ServiceDisabledException.TIER_SYSTEM, c.getTier());
			assertEquals("task refused: /System llm off", ServerConfigUtil.SERVER_LLM, SystemTaskQueue.refusedService(task));

			/// (d) a chatConfig with no connection -> refused with the link-and-enable message (tier 1 on).
			assertTrue(ServiceTestGate.setEnabled(ServerConfigUtil.SERVER_LLM, true));
			noConnCfg = ChatUtil.getCreateChatConfig(owner, "T2 NoConn " + sfx);
			assertNotNull(noConnCfg);
			final BaseRecord fnc = noConnCfg;
			ServiceDisabledException d = refused(() -> ChatUtil.requireLlmEnabled(owner, fnc));
			assertEquals(ServiceDisabledException.TIER_CONNECTION, d.getTier());
			assertTrue("no-connection message: " + d.getMessage(), d.getMessage().contains("has no connection; link a system.connection and enable it."));
			ServiceDisabledException nul = refused(() -> ChatUtil.requireLlmEnabled(owner, null));
			assertEquals(ChatUtil.MSG_NO_CHAT_CONFIG, nul.getMessage());
		}
		finally {
			delete(owner, noConnCfg, OlioModelNames.MODEL_CHAT_CONFIG);
			delete(owner, cfg, OlioModelNames.MODEL_CHAT_CONFIG);
			delete(owner, conn, ModelNames.MODEL_CONNECTION);
			assertTrue(ServiceTestGate.restore(snapshot));
		}
	}

	/// (f) Service Status: a connection whose own Enabled flag is off is `disabled`, not probed, with the
	/// connection-tier text; with /System llm off the row says so instead.
	@Test
	public void TestSystemCheckReportsDisabledConnectionWithoutProbe() throws Exception {
		Map<String, Boolean> snapshot = ServiceTestGate.snapshot();
		BaseRecord admin = orgAdminRoleUser("t2Admin");
		String sfx = UUID.randomUUID().toString().substring(0, 8);
		BaseRecord conn = OlioTestUtil.getCreateConnection(admin, "T2 Probe " + sfx, DEAD_URL, null, ConnectionDialectEnumType.OLLAMA, ConnectionUpstreamEnumType.OLLAMA, 10);
		assertNotNull(conn);
		conn = OlioTestUtil.readConnection(admin, (long) conn.get(FieldNames.FIELD_ID));
		String oid = conn.get(FieldNames.FIELD_OBJECT_ID);
		try {
			assertTrue(ServiceTestGate.setEnabled(ServerConfigUtil.SERVER_LLM, true));
			assertTrue(ChatLibraryUtil.setConnectionEnabled(admin, conn, false));
			SystemCheckUtil.invalidate();
			long t0 = System.currentTimeMillis();
			Map<String, Object> row = SystemCheckUtil.testConnection(admin, oid, false);
			long took = System.currentTimeMillis() - t0;
			assertEquals("connection off: disabled " + row, SystemCheckUtil.STATUS_DISABLED, row.get("status"));
			assertEquals(SystemCheckUtil.REASON_DISABLED, row.get("reason"));
			assertEquals(SystemCheckUtil.DETAIL_LLM_CONNECTION_OFF, row.get("detail"));
			assertEquals(0L, ((Number) row.get("latencyMs")).longValue());
			assertEquals(Boolean.FALSE, row.get("enabled"));
			/// A probe of the TEST-NET address would block for the probe timeout; the disabled row returns at once.
			assertTrue("no probe was made (took " + took + " ms)", took < 2500L);

			/// The full report row says the same.
			Map<String, Object> report = SystemCheckUtil.report(admin, new java.util.LinkedHashMap<String, String>(), true, false);
			Map<String, Object> r2 = null;
			for(Object o : (java.util.List<?>) report.get("connections")) {
				@SuppressWarnings("unchecked") Map<String, Object> m = (Map<String, Object>) o;
				if(oid.equals(m.get("objectId"))) r2 = m;
			}
			assertNotNull("row in report", r2);
			assertEquals(SystemCheckUtil.STATUS_DISABLED, r2.get("status"));
			assertEquals(SystemCheckUtil.DETAIL_LLM_CONNECTION_OFF, r2.get("detail"));

			/// Tier 1 off: the row names the /System tier.
			assertTrue(ChatLibraryUtil.setConnectionEnabled(admin, conn, true));
			assertTrue(ServiceTestGate.setEnabled(ServerConfigUtil.SERVER_LLM, false));
			row = SystemCheckUtil.testConnection(admin, oid, false);
			assertEquals(SystemCheckUtil.STATUS_DISABLED, row.get("status"));
			assertEquals(SystemCheckUtil.DETAIL_LLM_SYSTEM_OFF, row.get("detail"));
		}
		finally {
			delete(admin, conn, ModelNames.MODEL_CONNECTION);
			SystemCheckUtil.invalidate();
			assertTrue(ServiceTestGate.restore(snapshot));
		}
	}

	/// Library init (Stephen, 2026-12-25): the shared library's default connection ('Local Ollama') is created with
	/// Enabled = the LLM feature switch AT CREATION. (1) POST /rest/chat/library/init's populateDefaults with llm ON
	/// creates it enabled; (2) with llm OFF, disabled; (3) Setup's applyInitialChatLibrary passes the operator's tick
	/// explicitly, so a ticked llm creates it enabled even while the switch still reads off; (4) an EXISTING connection
	/// is never touched by a re-seed. Runs in its own org; the org admin is the seeding actor only (that is who
	/// populateDefaults and Setup act as) and never the subject of a switch read. Switches are snapshot/restored and the
	/// created connection plus the library chatConfigs that reference it are deleted between and after legs.
	@Test
	public void TestLibraryInitConnectionMirrorsLlmSwitch() throws Exception {
		Map<String, Boolean> snapshot = ServiceTestGate.snapshot();
		OrganizationContext o = getTestOrganization("/Development/LlmTier2LibInit");
		assertNotNull(o);
		BaseRecord admin = o.getAdminUser();
		try {
			removeSeededLibrary(admin);

			assertTrue(ServiceTestGate.setEnabled(ServerConfigUtil.SERVER_LLM, true));
			assertTrue(ChatLibraryUtil.libraryConnectionEnabledOnCreate(null));
			ChatLibraryUtil.populateDefaults(admin, DEAD_URL, "qwen3:8b", "ollama");
			assertTrue("library init with llm ON creates the connection enabled", seededEnabled(admin));

			/// (4) existing connection untouched by a re-seed with llm off.
			assertTrue(ServiceTestGate.setEnabled(ServerConfigUtil.SERVER_LLM, false));
			ChatLibraryUtil.populateDefaults(admin, DEAD_URL, "qwen3:8b", "ollama");
			assertTrue("an existing connection is not changed by a later init", seededEnabled(admin));
			removeSeededLibrary(admin);

			assertFalse(ChatLibraryUtil.libraryConnectionEnabledOnCreate(null));
			ChatLibraryUtil.populateDefaults(admin, DEAD_URL, "qwen3:8b", "ollama");
			assertFalse("library init with llm OFF creates the connection disabled", seededEnabled(admin));
			removeSeededLibrary(admin);

			/// (3) Setup: the operator's tick is explicit and wins over the (still off) switch, both ways.
			assertTrue(SetupUtil.applyInitialChatLibrary(admin, DEAD_URL, "qwen3:8b", "ollama", Boolean.TRUE));
			assertTrue("setup with llm ticked creates the connection enabled", seededEnabled(admin));
			removeSeededLibrary(admin);
			assertTrue(ServiceTestGate.setEnabled(ServerConfigUtil.SERVER_LLM, true));
			assertTrue(SetupUtil.applyInitialChatLibrary(admin, DEAD_URL, "qwen3:8b", "ollama", Boolean.FALSE));
			assertFalse("setup with llm unticked creates the connection disabled", seededEnabled(admin));
		}
		finally {
			removeSeededLibrary(admin);
			assertTrue(ServiceTestGate.restore(snapshot));
		}
	}

	private BaseRecord seededConnection(BaseRecord admin) throws Exception {
		BaseRecord libDir = ChatLibraryUtil.findLibraryDir(admin, ChatLibraryUtil.LIBRARY_CONNECTIONS);
		if(libDir == null) {
			return null;
		}
		Query q = QueryUtil.createQuery(ModelNames.MODEL_CONNECTION, FieldNames.FIELD_NAME, ChatLibraryUtil.DEFAULT_CONNECTION_NAME);
		q.field(FieldNames.FIELD_GROUP_ID, libDir.get(FieldNames.FIELD_ID));
		q.setRequest(new String[] { FieldNames.FIELD_ID, FieldNames.FIELD_OBJECT_ID, FieldNames.FIELD_NAME, FieldNames.FIELD_GROUP_ID, FieldNames.FIELD_ENABLED });
		q.setCache(false);
		return IOSystem.getActiveContext().getSearch().findRecord(q);
	}

	private boolean seededEnabled(BaseRecord admin) throws Exception {
		BaseRecord c = seededConnection(admin);
		assertNotNull("library init created '" + ChatLibraryUtil.DEFAULT_CONNECTION_NAME + "'", c);
		return ChatUtil.isConnectionEnabled(c);
	}

	/// Delete the seeded connection and the library chatConfigs that reference it (so the next leg creates both
	/// afresh and no chatConfig is left pointing at a deleted connection). Prompt configs/templates do not reference
	/// the connection and are left as ordinary idempotent library content.
	private void removeSeededLibrary(BaseRecord admin) throws Exception {
		BaseRecord chatDir = ChatLibraryUtil.findLibraryDir(admin, ChatLibraryUtil.LIBRARY_CHAT_CONFIGS);
		if(chatDir != null) {
			Query q = QueryUtil.createQuery(OlioModelNames.MODEL_CHAT_CONFIG, FieldNames.FIELD_GROUP_ID, chatDir.get(FieldNames.FIELD_ID));
			q.field(FieldNames.FIELD_ORGANIZATION_ID, (long) admin.get(FieldNames.FIELD_ORGANIZATION_ID));
			q.setRequest(new String[] { FieldNames.FIELD_ID, FieldNames.FIELD_OBJECT_ID, FieldNames.FIELD_NAME, FieldNames.FIELD_GROUP_ID });
			q.setRequestRange(0, 500);
			q.setCache(false);
			for(BaseRecord r : IOSystem.getActiveContext().getSearch().find(q).getResults()) {
				delete(admin, r, OlioModelNames.MODEL_CHAT_CONFIG);
			}
		}
		BaseRecord c = seededConnection(admin);
		if(c != null) {
			delete(admin, c, ModelNames.MODEL_CONNECTION);
		}
		assertNull("seeded connection removed", seededConnection(admin));
	}
}
