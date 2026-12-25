package org.cote.accountmanager.objects.tests;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.cote.accountmanager.io.IOSystem;
import org.cote.accountmanager.io.OrganizationContext;
import org.cote.accountmanager.io.ParameterList;
import org.cote.accountmanager.io.Query;
import org.cote.accountmanager.io.QueryUtil;
import org.cote.accountmanager.olio.llm.ChatLibraryUtil;
import org.cote.accountmanager.olio.llm.ChatUtil;
import org.cote.accountmanager.olio.schema.OlioModelNames;
import org.cote.accountmanager.record.BaseRecord;
import org.cote.accountmanager.record.RecordFactory;
import org.cote.accountmanager.schema.FieldNames;
import org.cote.accountmanager.schema.ModelNames;
import org.cote.accountmanager.schema.type.OrganizationEnumType;
import org.cote.accountmanager.util.ServerConfigUtil;
import org.cote.accountmanager.util.SystemCheckUtil;

/// Service7 twin of Objects7's ServiceTestGate snapshot/restore (Service7 does not depend on the Objects7
/// test-jar, and both modules declare a BaseTest in this package, so the class cannot be shared).
///
/// Route tests that pin a state-error ORDER (409 bare book, 500 worldless, 429 job cap, 409 style-less) do not
/// need a live service, but every deployment switch is off on the H2 harness, so the gate - which correctly sits
/// before those later state checks - answers 503 first. Such a test switches on EXACTLY the services its routes
/// gate on, in @Before, and restores in @After:
///
///   snap = ServiceSwitchFixture.enable("llm", "sd");     // asserts every write
///   ...
///   assertTrue(ServiceSwitchFixture.restore(snap));       // flags back AND /System rows setEnabled created removed
///
/// The writer is the /System organization administrator (the only principal ServerConfigUtil.setEnabled
/// accepts); it is never a test subject. Tier 2 (llm): an LLM route also needs the chatConfig it will use to
/// reference an ENABLED system.connection - {@link #enabledConnection} + {@link #chatConfigWithConnection}.
public final class ServiceSwitchFixture {
	private static final Logger logger = LogManager.getLogger(ServiceSwitchFixture.class);

	private ServiceSwitchFixture() {
	}

	/// The seven switch values plus which /System service records existed before the test.
	public static final class Snapshot {
		private final Map<String, Boolean> switches = new LinkedHashMap<>();
		private final Set<String> existing = new HashSet<>();
		public Map<String, Boolean> getSwitches() {
			return switches;
		}
		public Set<String> getExisting() {
			return existing;
		}
	}

	public static BaseRecord systemAdmin() {
		OrganizationContext sys = IOSystem.getActiveContext().getOrganizationContext(OrganizationContext.SYSTEM_ORGANIZATION, OrganizationEnumType.SYSTEM);
		return (sys != null ? sys.getAdminUser() : null);
	}

	/// The /System /Library/Connections record for one service (identity only), uncached; null when absent.
	public static BaseRecord deploymentRecord(String name) {
		BaseRecord admin = systemAdmin();
		if(admin == null) {
			return null;
		}
		BaseRecord dir = ChatLibraryUtil.findLibraryDir(admin, ChatLibraryUtil.LIBRARY_CONNECTIONS);
		if(dir == null) {
			return null;
		}
		Query q = QueryUtil.createQuery(ModelNames.MODEL_CONNECTION, FieldNames.FIELD_NAME, name);
		q.field(FieldNames.FIELD_GROUP_ID, dir.get(FieldNames.FIELD_ID));
		q.field(FieldNames.FIELD_ORGANIZATION_ID, admin.get(FieldNames.FIELD_ORGANIZATION_ID));
		q.setRequest(new String[] { FieldNames.FIELD_ID, FieldNames.FIELD_OBJECT_ID, FieldNames.FIELD_GROUP_ID, FieldNames.FIELD_ORGANIZATION_ID, FieldNames.FIELD_NAME });
		q.setCache(false);
		return IOSystem.getActiveContext().getSearch().findRecord(q);
	}

	public static Snapshot snapshot() {
		Snapshot s = new Snapshot();
		s.getSwitches().putAll(ServerConfigUtil.listServiceSwitches());
		for(String n : ServerConfigUtil.SERVICE_NAMES) {
			if(deploymentRecord(n) != null) {
				s.getExisting().add(n);
			}
		}
		return s;
	}

	public static boolean setEnabled(String service, boolean on) {
		BaseRecord admin = systemAdmin();
		if(admin == null) {
			logger.error("Cannot set " + service + ": /System admin not resolved");
			return false;
		}
		return ServerConfigUtil.setEnabled(admin, service, on);
	}

	/// Snapshot, then switch on exactly the named services (each write asserted, each read back asserted).
	public static Snapshot enable(String... services) {
		Snapshot snap = snapshot();
		for(String s : services) {
			assertTrue("could not switch " + s + " on", setEnabled(s, true));
			assertTrue(s + " must read back on", ServerConfigUtil.isEnabled(s));
		}
		return snap;
	}

	/// Put every switch back and delete any /System service record created since the snapshot. False if any write failed.
	public static boolean restore(Snapshot snap) {
		if(snap == null) {
			return true;
		}
		boolean ok = true;
		Map<String, Boolean> now = ServerConfigUtil.listServiceSwitches();
		for(Map.Entry<String, Boolean> e : snap.getSwitches().entrySet()) {
			boolean want = Boolean.TRUE.equals(e.getValue());
			boolean have = Boolean.TRUE.equals(now.get(e.getKey()));
			if(want != have && !setEnabled(e.getKey(), want)) {
				logger.error("Failed to restore service switch " + e.getKey() + "=" + want);
				ok = false;
			}
		}
		BaseRecord admin = systemAdmin();
		for(String n : ServerConfigUtil.SERVICE_NAMES) {
			if(snap.getExisting().contains(n)) {
				continue;
			}
			BaseRecord rec = deploymentRecord(n);
			if(rec == null) {
				continue;
			}
			rec.setSchema(ModelNames.MODEL_CONNECTION);
			if(admin == null || !IOSystem.getActiveContext().getAccessPoint().delete(admin, rec)) {
				logger.error("Failed to delete the /System '" + n + "' record created during the test");
				ok = false;
			}
			ServerConfigUtil.invalidate(n);
		}
		SystemCheckUtil.invalidate();
		/// Verify, not assume: every switch reads back as snapshotted, and no new /System row survived.
		Map<String, Boolean> after = ServerConfigUtil.listServiceSwitches();
		for(Map.Entry<String, Boolean> e : snap.getSwitches().entrySet()) {
			if(Boolean.TRUE.equals(e.getValue()) != Boolean.TRUE.equals(after.get(e.getKey()))) {
				logger.error("Service switch " + e.getKey() + " did not restore to " + e.getValue());
				ok = false;
			}
		}
		for(String n : ServerConfigUtil.SERVICE_NAMES) {
			if(!snap.getExisting().contains(n) && deploymentRecord(n) != null) {
				logger.error("The /System '" + n + "' record created during the test still exists");
				ok = false;
			}
		}
		return ok;
	}

	/// A system.connection in u's ~/Chat, switched ON through ChatLibraryUtil.setConnectionEnabled (normal PBAC, as u).
	/// The URL is unroutable-by-design (127.0.0.1:1 refuses at once), so nothing that reaches it can make a real call.
	public static BaseRecord enabledConnection(BaseRecord u, String name) {
		try {
			ParameterList plist = ParameterList.newParameterList(FieldNames.FIELD_PATH, "~/Chat");
			plist.parameter(FieldNames.FIELD_NAME, name);
			BaseRecord c = IOSystem.getActiveContext().getFactory().newInstance(ModelNames.MODEL_CONNECTION, u, null, plist);
			c.set("serverUrl", "http://127.0.0.1:1");
			c.set("requestTimeout", 5);
			BaseRecord created = IOSystem.getActiveContext().getAccessPoint().create(u, c);
			assertNotNull("create connection " + name, created);
			Query q = QueryUtil.createQuery(ModelNames.MODEL_CONNECTION, FieldNames.FIELD_ID, (long) created.get(FieldNames.FIELD_ID));
			q.setRequest(new String[] { FieldNames.FIELD_ID, FieldNames.FIELD_OBJECT_ID, FieldNames.FIELD_NAME, FieldNames.FIELD_GROUP_ID, FieldNames.FIELD_ENABLED });
			q.setCache(false);
			BaseRecord back = IOSystem.getActiveContext().getAccessPoint().find(u, q);
			assertNotNull("connection " + name + " reads back", back);
			assertFalse("a new connection defaults to enabled=false", ChatUtil.isConnectionEnabled(back));
			assertTrue("enable connection " + name, ChatLibraryUtil.setConnectionEnabled(u, back, true));
			return back;
		}
		catch(Exception e) {
			throw new IllegalStateException("create connection " + name, e);
		}
	}

	/// A chatConfig named cfgName in u's ~/Chat that references conn (an FK-only PATCH, identity + name + connection).
	/// The URL is the connection's (unroutable), so an LLM call made with it fails at once (a HARD failure, no reply).
	public static BaseRecord chatConfigWithConnection(BaseRecord u, String cfgName, BaseRecord conn) {
		try {
			/// A same-named config u still owns (an earlier run that died before its @After) is replaced, never reused.
			BaseRecord stale = ChatUtil.getConfig(u, OlioModelNames.MODEL_CHAT_CONFIG, null, cfgName);
			if(stale != null) {
				assertTrue("remove stale owned chatConfig " + cfgName, IOSystem.getActiveContext().getAccessPoint().delete(u, stale));
			}
			ParameterList plist = ParameterList.newParameterList(FieldNames.FIELD_PATH, "~/Chat");
			plist.parameter(FieldNames.FIELD_NAME, cfgName);
			BaseRecord cfg = IOSystem.getActiveContext().getFactory().newInstance(OlioModelNames.MODEL_CHAT_CONFIG, u, null, plist);
			BaseRecord created = IOSystem.getActiveContext().getAccessPoint().create(u, cfg);
			assertNotNull("create chatConfig " + cfgName, created);
			BaseRecord patch = RecordFactory.newInstance(OlioModelNames.MODEL_CHAT_CONFIG,
				new String[] { FieldNames.FIELD_ID, FieldNames.FIELD_OBJECT_ID, FieldNames.FIELD_NAME, "connection" });
			patch.set(FieldNames.FIELD_ID, created.get(FieldNames.FIELD_ID));
			patch.set(FieldNames.FIELD_OBJECT_ID, created.get(FieldNames.FIELD_OBJECT_ID));
			patch.set(FieldNames.FIELD_NAME, cfgName);
			patch.set("connection", conn);
			assertNotNull("link chatConfig " + cfgName + " to its connection", IOSystem.getActiveContext().getAccessPoint().update(u, patch));
			BaseRecord resolved = ChatUtil.resolveConfig(u, OlioModelNames.MODEL_CHAT_CONFIG, cfgName, null);
			assertNotNull("chatConfig " + cfgName + " resolves by name for its owner", resolved);
			/// The OWNED one must win (resolveConfig tries ~/Chat before the shared library), or a shared-library config of
			/// the same name - e.g. a seeded generalChat with a disabled connection - would be what the route sees.
			String createdOid = created.get(FieldNames.FIELD_OBJECT_ID);
			String resolvedOid = resolved.get(FieldNames.FIELD_OBJECT_ID);
			org.junit.Assert.assertEquals("chatConfig " + cfgName + " resolves to the owner's own record", createdOid, resolvedOid);
			/// Tier 2 must actually admit it - otherwise the fixture would silently become a 503 fixture.
			assertNotNull("tier 2 admits chatConfig " + cfgName, ChatUtil.requireLlmConnectionEnabled(u, resolved));
			return resolved;
		}
		catch(RuntimeException e) {
			throw e;
		}
		catch(Exception e) {
			throw new IllegalStateException("create chatConfig " + cfgName, e);
		}
	}

	/// The PictureBook LLM fallback name: PbServiceFacade.requireServiceFor / PictureBookUtil.resolveExtractionChatConfig use
	/// it when a request names no chatConfig.
	public static final String GENERAL_CHAT = "generalChat";

	/// u's OWN chatConfig `cfgName` on a fresh, enabled, unroutable connection. Returns {chatConfig, connection}; pass both
	/// to deleteQuietly in @After. With cfgName = GENERAL_CHAT it shadows any shared-library generalChat for u only.
	public static BaseRecord[] ownChatConfig(BaseRecord u, String cfgName) {
		String sfx = java.util.UUID.randomUUID().toString().substring(0, 8);
		BaseRecord conn = enabledConnection(u, "fixture-conn-" + sfx);
		BaseRecord cfg = chatConfigWithConnection(u, cfgName, conn);
		return new BaseRecord[] { cfg, conn };
	}

	/// One test's switch admission: the named services switched on and, when llm is among them, u's own generalChat on an
	/// enabled unroutable connection (tier 2 for every PictureBook route that falls back to generalChat). close() removes
	/// the config pair and restores the switches; it returns the restore result for the caller to assert.
	public static final class Admission {
		private final Snapshot snapshot;
		private final java.util.List<BaseRecord> users = new java.util.ArrayList<>();
		private final java.util.List<BaseRecord[]> llm = new java.util.ArrayList<>();
		private Admission(Snapshot snapshot) {
			this.snapshot = snapshot;
		}
		/// The first admitted user's own generalChat (null when llm was not admitted).
		public BaseRecord getGeneralChat() {
			return (llm.isEmpty() ? null : llm.get(0)[0]);
		}
		/// A second actor who also reaches an llm gate (tier 2 is checked as the CALLER) gets its own generalChat too.
		public Admission alsoFor(BaseRecord u) {
			users.add(u);
			llm.add(ownChatConfig(u, GENERAL_CHAT));
			return this;
		}
		public boolean close() {
			for(int i = 0; i < llm.size(); i++) {
				deleteQuietly(users.get(i), llm.get(i));
			}
			return restore(snapshot);
		}
	}

	public static Admission admit(BaseRecord u, String... services) {
		Admission a = new Admission(enable(services));
		if(java.util.Arrays.asList(services).contains(ServerConfigUtil.SERVER_LLM)) {
			try {
				a.alsoFor(u);
			}
			catch(RuntimeException | AssertionError e) {
				/// Never leak the switches when the config fixture fails: the caller has no Admission to close.
				a.close();
				throw e;
			}
		}
		return a;
	}

	/// Run a route the way the container does: a ServiceDisabledException becomes the real mapper's response.
	public static jakarta.ws.rs.core.Response call(java.util.function.Supplier<jakarta.ws.rs.core.Response> route) {
		try {
			return route.get();
		}
		catch(org.cote.accountmanager.exceptions.ServiceDisabledException e) {
			return new org.cote.rest.services.ServiceDisabledExceptionMapper().toResponse(e);
		}
	}

	/// The 503 a switched-off service answers: status, reason=service_disabled, the named service.
	@SuppressWarnings("unchecked")
	public static void assert503(String what, String service, jakarta.ws.rs.core.Response r) {
		org.junit.Assert.assertNotNull(what + ": null response", r);
		org.junit.Assert.assertEquals(what + ": " + r.getEntity(), 503, r.getStatus());
		Map<String, Object> b = org.cote.accountmanager.util.JSONUtil.importObject(String.valueOf(r.getEntity()), LinkedHashMap.class);
		org.junit.Assert.assertNotNull(what + ": body is not JSON: " + r.getEntity(), b);
		org.junit.Assert.assertEquals(what, "service_disabled", b.get("reason"));
		org.junit.Assert.assertEquals(what, service, b.get("service"));
	}

	/// Run a route with one switch temporarily OFF (restored to on before returning, write asserted).
	public static jakarta.ws.rs.core.Response callWithOff(String service, java.util.function.Supplier<jakarta.ws.rs.core.Response> route) {
		assertTrue("switch " + service + " off", setEnabled(service, false));
		try {
			return call(route);
		}
		finally {
			assertTrue("switch " + service + " back on", setEnabled(service, true));
		}
	}

	/// Best-effort removal of a chatConfig / connection pair made by the two helpers above (logged, never asserted).
	public static void deleteQuietly(BaseRecord u, BaseRecord... recs) {
		for(BaseRecord r : recs) {
			if(r != null && !IOSystem.getActiveContext().getAccessPoint().delete(u, r)) {
				logger.warn("Fixture record was not deleted: " + r.getSchema() + " " + r.get(FieldNames.FIELD_OBJECT_ID));
			}
		}
	}
}
