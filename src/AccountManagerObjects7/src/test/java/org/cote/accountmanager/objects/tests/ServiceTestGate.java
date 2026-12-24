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

	/// Current state of all seven switches, for restore-in-finally.
	public static Map<String, Boolean> snapshot() {
		return ServerConfigUtil.listServiceSwitches();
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
		return ok;
	}
}
