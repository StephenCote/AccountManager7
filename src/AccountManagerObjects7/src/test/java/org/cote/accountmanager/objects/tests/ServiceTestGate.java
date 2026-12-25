package org.cote.accountmanager.objects.tests;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.cote.accountmanager.io.IOSystem;
import org.cote.accountmanager.io.OrganizationContext;
import org.cote.accountmanager.record.BaseRecord;
import org.cote.accountmanager.schema.type.OrganizationEnumType;
import org.cote.accountmanager.util.ServerConfigUtil;
import org.junit.Assume;

/// Deployment service switches for tests (llm, sd, face, tag, voice.tts, voice.stt, embedding).
///
/// Every service is OFF until a /System administrator switches it on, and nothing turns them on
/// automatically for tests (Stephen's decision). A test that needs a service either:
///   - declares it with {@link RequiresService} (checked by BaseTest after IO is open), or calls
///     {@link #require(String...)} itself, and is SKIPPED with a `[SERVICE-GATE] name=off` reason when
///     it is off — a skip, never a pass; or
///   - needs the switch ON to exercise a gated path, and flips it with {@link #setEnabled} as the
///     /System administrator inside the test, restoring the snapshot from {@link #snapshot()} in finally.
///
/// {@link #resolve(Properties)} runs once per JVM after IO is open: it logs one
/// `[SERVICE-GATE] llm=.. sd=.. ...` line and writes `test.service.<name>.enabled` into the shared test
/// properties (additive keys; nothing existing is renamed). {@link #require} reads the LIVE switch, not the
/// once-per-JVM snapshot, so a test that toggles a switch is seen by the next check.
public class ServiceTestGate {
	public static final Logger logger = LogManager.getLogger(ServiceTestGate.class);

	public static final String PROP_PREFIX = "test.service.";
	public static final String PROP_SUFFIX = ".enabled";

	private static volatile boolean resolved = false;

	public static String propertyName(String service) {
		return PROP_PREFIX + service + PROP_SUFFIX;
	}

	/// Once per JVM (IO must be open): log the switch line and publish test.service.<name>.enabled.
	public static synchronized void resolve(Properties testProperties) {
		if(resolved || IOSystem.getActiveContext() == null) {
			return;
		}
		resolved = true;
		Map<String, Boolean> switches = ServerConfigUtil.listServiceSwitches();
		StringBuilder line = new StringBuilder("[SERVICE-GATE]");
		for(String name : ServerConfigUtil.SERVICE_NAMES) {
			boolean on = Boolean.TRUE.equals(switches.get(name));
			line.append(" ").append(name).append("=").append(on ? "on" : "off");
			if(testProperties != null) {
				testProperties.setProperty(propertyName(name), Boolean.toString(on));
			}
		}
		logger.info(line.toString());
	}

	/// Skip (JUnit Assume) unless every named service is switched on for this deployment.
	public static void require(String... services) {
		if(services == null) {
			return;
		}
		List<String> off = new ArrayList<>();
		for(String s : services) {
			if(s != null && !ServerConfigUtil.isEnabled(s)) {
				off.add(s);
			}
		}
		if(!off.isEmpty()) {
			StringBuilder msg = new StringBuilder("SKIPPED:");
			for(String s : off) {
				msg.append(" [SERVICE-GATE] ").append(s).append("=off");
			}
			msg.append(" (turn it on in Admin > Service Status, or Console7 -serverConfig -serverConfigName <name>"
				+ " -serverConfigEnable true). This is NOT a pass.");
			logger.warn(msg.toString());
			Assume.assumeTrue(msg.toString(), false);
		}
	}

	/// The /System organization administrator — the only principal allowed to write a switch.
	public static BaseRecord systemAdmin() {
		OrganizationContext sysOctx = IOSystem.getActiveContext().getOrganizationContext(
			OrganizationContext.SYSTEM_ORGANIZATION, OrganizationEnumType.SYSTEM);
		return (sysOctx != null ? sysOctx.getAdminUser() : null);
	}

	/// A switch snapshot that also remembers WHICH of the seven /System records existed. setEnabled CREATES a
	/// missing record, so restoring the flags alone would leave rows behind that did not exist before the test
	/// (TestServerConfigUtil asserts the 'tag' record is absent) - restore() deletes those, the same approach
	/// TestServiceSwitch.removeCreatedRecords uses.
	public static final class Snapshot extends java.util.LinkedHashMap<String, Boolean> {
		private static final long serialVersionUID = 1L;
		private final java.util.Set<String> existing = new java.util.HashSet<>();
		public java.util.Set<String> getExisting() {
			return existing;
		}
	}

	/// Current state of all seven switches (and which records exist), for restore-in-finally.
	public static Map<String, Boolean> snapshot() {
		Snapshot s = new Snapshot();
		s.putAll(ServerConfigUtil.listServiceSwitches());
		for(String n : ServerConfigUtil.SERVICE_NAMES) {
			if(deploymentRecord(n) != null) {
				s.getExisting().add(n);
			}
		}
		return s;
	}

	/// The /System /Library/Connections record for one service name (identity fields only), or null. Uncached.
	public static BaseRecord deploymentRecord(String name) {
		BaseRecord admin = systemAdmin();
		if(admin == null) {
			return null;
		}
		BaseRecord dir = org.cote.accountmanager.olio.llm.ChatLibraryUtil.findLibraryDir(admin, org.cote.accountmanager.olio.llm.ChatLibraryUtil.LIBRARY_CONNECTIONS);
		if(dir == null) {
			return null;
		}
		org.cote.accountmanager.io.Query q = org.cote.accountmanager.io.QueryUtil.createQuery(org.cote.accountmanager.schema.ModelNames.MODEL_CONNECTION,
			org.cote.accountmanager.schema.FieldNames.FIELD_NAME, name);
		q.field(org.cote.accountmanager.schema.FieldNames.FIELD_GROUP_ID, dir.get(org.cote.accountmanager.schema.FieldNames.FIELD_ID));
		q.field(org.cote.accountmanager.schema.FieldNames.FIELD_ORGANIZATION_ID, admin.get(org.cote.accountmanager.schema.FieldNames.FIELD_ORGANIZATION_ID));
		q.setRequest(new String[] { org.cote.accountmanager.schema.FieldNames.FIELD_ID, org.cote.accountmanager.schema.FieldNames.FIELD_OBJECT_ID,
			org.cote.accountmanager.schema.FieldNames.FIELD_GROUP_ID, org.cote.accountmanager.schema.FieldNames.FIELD_ORGANIZATION_ID,
			org.cote.accountmanager.schema.FieldNames.FIELD_NAME });
		q.setCache(false);
		return IOSystem.getActiveContext().getSearch().findRecord(q);
	}

	/// Set one switch as the /System administrator. Returns the write result (callers assert on it).
	public static boolean setEnabled(String service, boolean enabled) {
		BaseRecord admin = systemAdmin();
		if(admin == null) {
			logger.error("Cannot set " + service + ": /System admin not resolved");
			return false;
		}
		return ServerConfigUtil.setEnabled(admin, service, enabled);
	}

	/// Restore every switch whose current value differs from the snapshot. Returns false if any write failed.
	public static boolean restore(Map<String, Boolean> snapshot) {
		if(snapshot == null) {
			return true;
		}
		boolean ok = true;
		Map<String, Boolean> now = ServerConfigUtil.listServiceSwitches();
		for(Map.Entry<String, Boolean> e : snapshot.entrySet()) {
			boolean want = Boolean.TRUE.equals(e.getValue());
			boolean have = Boolean.TRUE.equals(now.get(e.getKey()));
			if(want != have && !setEnabled(e.getKey(), want)) {
				logger.error("Failed to restore service switch " + e.getKey() + "=" + want);
				ok = false;
			}
		}
		/// Record existence: delete any /System service record setEnabled created during the test.
		if(snapshot instanceof Snapshot) {
			java.util.Set<String> pre = ((Snapshot) snapshot).getExisting();
			BaseRecord admin = systemAdmin();
			for(String n : ServerConfigUtil.SERVICE_NAMES) {
				if(pre.contains(n)) {
					continue;
				}
				BaseRecord rec = deploymentRecord(n);
				if(rec == null) {
					continue;
				}
				rec.setSchema(org.cote.accountmanager.schema.ModelNames.MODEL_CONNECTION);
				if(admin == null || !IOSystem.getActiveContext().getAccessPoint().delete(admin, rec)) {
					logger.error("Failed to delete the /System '" + n + "' record created during the test");
					ok = false;
				}
				else {
					logger.info("[SERVICE-GATE] removed the /System '" + n + "' record created during the test");
				}
				ServerConfigUtil.invalidate(n);
			}
			org.cote.accountmanager.util.SystemCheckUtil.invalidate();
		}
		return ok;
	}
}
