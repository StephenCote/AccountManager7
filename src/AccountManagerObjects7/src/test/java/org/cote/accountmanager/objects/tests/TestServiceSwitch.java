package org.cote.accountmanager.objects.tests;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import org.cote.accountmanager.exceptions.ServiceDisabledException;
import org.cote.accountmanager.io.IOSystem;
import org.cote.accountmanager.io.OrganizationContext;
import org.cote.accountmanager.io.ParameterList;
import org.cote.accountmanager.io.Query;
import org.cote.accountmanager.io.QueryUtil;
import org.cote.accountmanager.objects.tests.olio.OlioTestUtil;
import org.cote.accountmanager.olio.llm.ChatLibraryUtil;
import org.cote.accountmanager.olio.llm.ChatUtil;
import org.cote.accountmanager.olio.schema.OlioModelNames;
import org.cote.accountmanager.record.BaseRecord;
import org.cote.accountmanager.record.RecordFactory;
import org.cote.accountmanager.schema.FieldNames;
import org.cote.accountmanager.schema.ModelNames;
import org.cote.accountmanager.schema.type.ConnectionDialectEnumType;
import org.cote.accountmanager.schema.type.GroupEnumType;
import org.cote.accountmanager.util.ServerConfigUtil;
import org.junit.Test;

/// Deployment service switches against the live am7db (scratch/service-switches/plan.md, Tests).
///
///  1. A MISSING /System record reads OFF (fail-closed); setEnabled creates it, turns it on, then off.
///     Exercised on `face`, and only when its record is blank (no URL, no key) - otherwise Assume-skipped - so
///     deleting and recreating it loses nothing but its row identity. The pre-test state is restored in finally.
///     (Originally on `llm`; moved off it 2026-12-24 because the llm switch semantics are being redesigned.)
///  2. Switching OFF (and a URL edit through putConnection) keeps serverUrl / apiKey / dialect: proven with a RAW
///     column read that bypasses ServerConfigUtil's cache and EncryptFieldProvider (as TestServerConfigUtil does).
///     Exercised on `tag`; the record is deleted and recreated to its exact pre-test state (blank URL, no key,
///     enabled as before) in finally - the same restore TestServerConfigUtil uses, so its identity changes.
///  3. requireEnabled throws ServiceDisabledException (status 503, reason service_disabled) carrying the service
///     name, for the six non-llm names.
///  The former llm-specific cases (llm not a server name; per-org connection `enabled` inert) were REMOVED
///  2026-12-24 on hold: llm is moving to a per-connection switch owned by the org admin.
///
/// Actors: svcSwitchUser2 (plain user of /Development/ServiceSwitch) is the only test subject. The /System
/// organization admin principal is used only to write the deployment records - the structurally mandated actor for
/// those writes (ServiceTestGate.systemAdmin(), as TestServerConfigUtil.systemAdmin()). Every switch is
/// snapshotted and restored in finally.
public class TestServiceSwitch extends BaseTest {

	private static final String ORG = "/Development/ServiceSwitch";
	private static final String USER = "svcSwitchUser2";

	private BaseRecord user() {
		OrganizationContext o = getTestOrganization(ORG);
		assertNotNull(o);
		BaseRecord u = getCreateUser(USER, o);
		assertNotNull(u);
		return u;
	}

	private BaseRecord sysAdmin() {
		BaseRecord a = ServiceTestGate.systemAdmin();
		assertNotNull("/System admin principal", a);
		return a;
	}

	private BaseRecord libDir() {
		BaseRecord admin = sysAdmin();
		long orgId = admin.get(FieldNames.FIELD_ORGANIZATION_ID);
		return ioContext.getPathUtil().findPath(admin, ModelNames.MODEL_GROUP, ChatLibraryUtil.LIBRARY_PATH_CONNECTION,
			GroupEnumType.DATA.toString(), orgId);
	}

	/// Fresh, uncached read of the /System deployment record (identity only), or null when absent.
	private BaseRecord deploymentRecord(String name) {
		BaseRecord dir = libDir();
		if(dir == null) {
			return null;
		}
		BaseRecord admin = sysAdmin();
		Query q = QueryUtil.createQuery(ModelNames.MODEL_CONNECTION, FieldNames.FIELD_NAME, name);
		q.field(FieldNames.FIELD_GROUP_ID, dir.get(FieldNames.FIELD_ID));
		q.field(FieldNames.FIELD_ORGANIZATION_ID, admin.get(FieldNames.FIELD_ORGANIZATION_ID));
		q.setRequest(new String[] { FieldNames.FIELD_ID, FieldNames.FIELD_OBJECT_ID, FieldNames.FIELD_GROUP_ID,
			FieldNames.FIELD_ORGANIZATION_ID, FieldNames.FIELD_NAME });
		q.setCache(false);
		return ioContext.getSearch().findRecord(q);
	}

	/// Raw row read: no ServerConfigUtil cache, no EncryptFieldProvider. Column name -> string value (null = SQL NULL).
	private Map<String, String> rawRow(long id) {
		String table = ioContext.getDbUtil().getTableName(ModelNames.MODEL_CONNECTION);
		String sql = "SELECT serverurl, apikey, dialect, enabled FROM " + table + " WHERE id = " + id;
		Map<String, String> out = new LinkedHashMap<>();
		try (java.sql.Connection con = ioContext.getDbUtil().getDataSource().getConnection();
				java.sql.Statement st = con.createStatement();
				java.sql.ResultSet rs = st.executeQuery(sql)) {
			assertTrue("row " + id + " must exist", rs.next());
			out.put("serverurl", rs.getString(1));
			out.put("apikey", rs.getString(2));
			out.put("dialect", rs.getString(3));
			out.put("enabled", rs.getString(4));
		}
		catch(java.sql.SQLException e) {
			throw new RuntimeException("Raw connection read failed: " + e.getMessage(), e);
		}
		return out;
	}

	private static boolean rawEnabled(Map<String, String> row) {
		String v = row.get("enabled");
		return "t".equalsIgnoreCase(v) || "true".equalsIgnoreCase(v);
	}

	private void deleteDeploymentRecord(String name) {
		BaseRecord rec = deploymentRecord(name);
		if(rec != null) {
			rec.setSchema(ModelNames.MODEL_CONNECTION);
			assertTrue("delete /System " + name, ioContext.getAccessPoint().delete(sysAdmin(), rec));
		}
		ServerConfigUtil.invalidate(name);
	}

	/// Which of the seven /System records exist now. setEnabled CREATES a missing record, so a test that toggles a
	/// switch would otherwise leave rows behind that did not exist before it ran - TestServerConfigUtil asserts the
	/// 'tag' record is absent, so record existence is restored too, not just the switch values.
	private java.util.Set<String> existingRecords() {
		java.util.Set<String> out = new java.util.HashSet<>();
		for(String n : ServerConfigUtil.SERVICE_NAMES) {
			if(deploymentRecord(n) != null) {
				out.add(n);
			}
		}
		return out;
	}

	private void removeCreatedRecords(java.util.Set<String> pre) {
		for(String n : ServerConfigUtil.SERVICE_NAMES) {
			if(!pre.contains(n) && deploymentRecord(n) != null) {
				deleteDeploymentRecord(n);
			}
		}
	}

	// ─────────────────────────────── 1. missing -> off; create / on / off ───────────────────────────────

	@Test
	public void TestMissingRecordReadsOffAndSetEnabledCreatesOnOff() {
		Map<String, Boolean> snapshot = ServiceTestGate.snapshot();
		java.util.Set<String> preRecords = existingRecords();
		BaseRecord pre = deploymentRecord(ServerConfigUtil.SERVER_FACE);
		boolean preExisted = (pre != null);
		Map<String, String> preRow = (pre != null ? rawRow(((Number) pre.get(FieldNames.FIELD_ID)).longValue()) : null);
		boolean preBlank = (preRow == null)
			|| ((preRow.get("serverurl") == null || preRow.get("serverurl").isEmpty()) && preRow.get("apikey") == null);
		org.junit.Assume.assumeTrue("SKIPPED: the /System 'face' record carries a real URL or key on this DB, which this test"
			+ " will not delete. This is NOT a pass.", preBlank);
		try {
			deleteDeploymentRecord(ServerConfigUtil.SERVER_FACE);
			assertNull("precondition: the face record is gone", deploymentRecord(ServerConfigUtil.SERVER_FACE));
			assertFalse("a MISSING record reads off (fail-closed)", ServerConfigUtil.isEnabled(ServerConfigUtil.SERVER_FACE));
			assertEquals("listServiceSwitches agrees", Boolean.FALSE, ServerConfigUtil.listServiceSwitches().get(ServerConfigUtil.SERVER_FACE));
			assertNull("listServiceSwitches is read-only: it never creates the record", deploymentRecord(ServerConfigUtil.SERVER_FACE));
			try {
				ServerConfigUtil.requireEnabled(ServerConfigUtil.SERVER_FACE);
				fail("a missing record must refuse");
			}
			catch(ServiceDisabledException e) {
				assertEquals(ServerConfigUtil.SERVER_FACE, e.getService());
			}

			/// create + on
			assertTrue(ServiceTestGate.setEnabled(ServerConfigUtil.SERVER_FACE, true));
			BaseRecord created = deploymentRecord(ServerConfigUtil.SERVER_FACE);
			assertNotNull("setEnabled creates the missing record", created);
			Map<String, String> row = rawRow(((Number) created.get(FieldNames.FIELD_ID)).longValue());
			assertTrue("enabled column is true after on: " + row, rawEnabled(row));
			String url = row.get("serverurl");
			assertTrue("setEnabled creates a missing record with an EMPTY url, never the model default: " + row,
				url == null || url.isEmpty());
			assertTrue(ServerConfigUtil.isEnabled(ServerConfigUtil.SERVER_FACE));
			ServerConfigUtil.requireEnabled(ServerConfigUtil.SERVER_FACE);

			/// off, same row (idempotent get, no second record)
			assertTrue(ServiceTestGate.setEnabled(ServerConfigUtil.SERVER_FACE, false));
			BaseRecord again = deploymentRecord(ServerConfigUtil.SERVER_FACE);
			assertEquals("off updates the same row", (Object) created.get(FieldNames.FIELD_ID), (Object) again.get(FieldNames.FIELD_ID));
			assertFalse("enabled column is false after off", rawEnabled(rawRow(((Number) again.get(FieldNames.FIELD_ID)).longValue())));
			assertFalse(ServerConfigUtil.isEnabled(ServerConfigUtil.SERVER_FACE));
		}
		finally {
			if(!preExisted) {
				deleteDeploymentRecord(ServerConfigUtil.SERVER_FACE);
			}
			else if(deploymentRecord(ServerConfigUtil.SERVER_FACE) == null) {
				assertTrue(ServiceTestGate.setEnabled(ServerConfigUtil.SERVER_FACE, Boolean.TRUE.equals(snapshot.get(ServerConfigUtil.SERVER_FACE))));
			}
			assertTrue(ServiceTestGate.restore(snapshot));
			removeCreatedRecords(preRecords);
		}
	}

	// ─────────────────────────────── 2. off keeps url / key / dialect ───────────────────────────────

	@Test
	public void TestSwitchOffKeepsServerUrlApiKeyAndDialect() throws Exception {
		final String name = ServerConfigUtil.SERVER_TAG;
		Map<String, Boolean> snapshot = ServiceTestGate.snapshot();
		java.util.Set<String> preRecords = existingRecords();
		BaseRecord pre = deploymentRecord(name);
		Map<String, String> preRow = (pre != null ? rawRow(((Number) pre.get(FieldNames.FIELD_ID)).longValue()) : null);
		boolean preBlank = (preRow == null)
			|| ((preRow.get("serverurl") == null || preRow.get("serverurl").isEmpty()) && preRow.get("apikey") == null);
		org.junit.Assume.assumeTrue("SKIPPED: the /System '" + name + "' record carries a real URL or key on this DB, which this test"
			+ " will not overwrite. This is NOT a pass.", preBlank);
		String testUrl = "http://192.0.2.17:8000";
		String testKey = "svc-switch-key-" + UUID.randomUUID();
		try {
			BaseRecord admin = sysAdmin();
			assertTrue("putConnection tag", ServerConfigUtil.putConnection(admin, name, testUrl, testKey));
			BaseRecord rec = deploymentRecord(name);
			assertNotNull(rec);
			long id = ((Number) rec.get(FieldNames.FIELD_ID)).longValue();

			/// dialect via an explicit field-name patch (identity + name + dialect)
			BaseRecord patch = RecordFactory.newInstance(ModelNames.MODEL_CONNECTION, new String[] { FieldNames.FIELD_ID,
				FieldNames.FIELD_OBJECT_ID, FieldNames.FIELD_GROUP_ID, FieldNames.FIELD_ORGANIZATION_ID, FieldNames.FIELD_NAME,
				FieldNames.FIELD_DIALECT });
			patch.set(FieldNames.FIELD_ID, rec.get(FieldNames.FIELD_ID));
			patch.set(FieldNames.FIELD_OBJECT_ID, rec.get(FieldNames.FIELD_OBJECT_ID));
			patch.set(FieldNames.FIELD_GROUP_ID, rec.get(FieldNames.FIELD_GROUP_ID));
			patch.set(FieldNames.FIELD_ORGANIZATION_ID, rec.get(FieldNames.FIELD_ORGANIZATION_ID));
			patch.set(FieldNames.FIELD_NAME, name);
			patch.set(FieldNames.FIELD_DIALECT, ConnectionDialectEnumType.OPENAI_COMPAT);
			assertNotNull("dialect patch", IOSystem.getActiveContext().getAccessPoint().update(admin, patch));

			Map<String, String> before = rawRow(id);
			assertEquals(testUrl, before.get("serverurl"));
			assertNotNull("apiKey stored", before.get("apikey"));
			assertFalse("apiKey is not plaintext in the column", before.get("apikey").contains(testKey));
			assertEquals("OPENAI_COMPAT", before.get("dialect"));

			assertTrue(ServiceTestGate.setEnabled(name, true));
			Map<String, String> on = rawRow(id);
			assertTrue("on: " + on, rawEnabled(on));
			assertEquals("on keeps serverUrl", before.get("serverurl"), on.get("serverurl"));
			assertEquals("on keeps the apiKey ciphertext", before.get("apikey"), on.get("apikey"));
			assertEquals("on keeps dialect", before.get("dialect"), on.get("dialect"));

			/// a URL edit through putConnection must not reset the switch either
			String testUrl2 = "http://192.0.2.18:8000";
			assertTrue(ServerConfigUtil.putConnection(admin, name, testUrl2, null));
			Map<String, String> edited = rawRow(id);
			assertEquals(testUrl2, edited.get("serverurl"));
			assertTrue("a URL edit keeps enabled=true: " + edited, rawEnabled(edited));
			assertEquals("a URL-only edit keeps the key", before.get("apikey"), edited.get("apikey"));
			assertTrue(ServerConfigUtil.isEnabled(name));

			assertTrue(ServiceTestGate.setEnabled(name, false));
			Map<String, String> off = rawRow(id);
			assertFalse("off: " + off, rawEnabled(off));
			assertEquals("off keeps serverUrl", testUrl2, off.get("serverurl"));
			assertEquals("off keeps the apiKey ciphertext", before.get("apikey"), off.get("apikey"));
			assertEquals("off keeps dialect", "OPENAI_COMPAT", off.get("dialect"));
			assertFalse(ServerConfigUtil.isEnabled(name));
			/// The URL still resolves while the service is off (the switch gates use, not configuration).
			assertEquals(testUrl2, ServerConfigUtil.getServerUrl(name, "fallback"));
			assertEquals("the decrypted key still resolves in process", testKey, ServerConfigUtil.getAuthorizationToken(name, null));
		}
		finally {
			/// Back to the exact pre-test state: blank URL, no key, UNKNOWN dialect, the snapshot's enabled value.
			deleteDeploymentRecord(name);
			if(pre != null) {
				assertTrue(ServiceTestGate.setEnabled(name, rawEnabled(preRow)));
				BaseRecord back = deploymentRecord(name);
				assertNotNull(back);
				Map<String, String> r = rawRow(((Number) back.get(FieldNames.FIELD_ID)).longValue());
				assertTrue("restored blank URL: " + r, r.get("serverurl") == null || r.get("serverurl").isEmpty());
				assertNull("restored without a key", r.get("apikey"));
			}
			ServerConfigUtil.invalidate(null);
			assertTrue(ServiceTestGate.restore(snapshot));
			removeCreatedRecords(preRecords);
		}
	}

	// ─────────────────────────────── 3. requireEnabled, all seven ───────────────────────────────

	@Test
	public void TestRequireEnabledRefusesEveryServiceWith503AndItsName() {
		Map<String, Boolean> snapshot = ServiceTestGate.snapshot();
		java.util.Set<String> preRecords = existingRecords();
		try {
			/// llm excluded (on hold: its switch is being redesigned as per-connection).
			for(String n : ServerConfigUtil.SERVICE_NAMES) {
				if(ServerConfigUtil.SERVER_LLM.equals(n)) continue;
				assertTrue(ServerConfigUtil.isServiceName(n));
				assertTrue(ServiceTestGate.setEnabled(n, false));
				try {
					ServerConfigUtil.requireEnabled(n);
					fail(n + " off must refuse");
				}
				catch(ServiceDisabledException e) {
					assertEquals(n, e.getService());
					assertEquals(503, e.getStatus());
					assertEquals("service_disabled", e.getReason());
					assertFalse("URL-free: " + e.getMessage(), e.getMessage().contains("://"));
					assertEquals(ServiceDisabledException.messageFor(n), e.getMessage());
				}
			}
			/// The varargs form reports the first service found off.
			assertTrue(ServiceTestGate.setEnabled(ServerConfigUtil.SERVER_FACE, true));
			try {
				ServerConfigUtil.requireEnabled(ServerConfigUtil.SERVER_FACE, ServerConfigUtil.SERVER_SD);
				fail("sd off must refuse the pair");
			}
			catch(ServiceDisabledException e) {
				assertEquals(ServerConfigUtil.SERVER_SD, e.getService());
			}
			assertFalse(ServerConfigUtil.isServiceName("word"));
			assertFalse(ServerConfigUtil.isServiceName(null));
			assertFalse("isEnabled never throws on null", ServerConfigUtil.isEnabled(null));
		}
		finally {
			assertTrue(ServiceTestGate.restore(snapshot));
			removeCreatedRecords(preRecords);
		}
	}

}
