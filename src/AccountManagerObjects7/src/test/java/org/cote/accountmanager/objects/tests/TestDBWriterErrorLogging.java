package org.cote.accountmanager.objects.tests;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.regex.Pattern;

import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.LoggerContext;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.LoggerConfig;
import org.cote.accountmanager.io.OrganizationContext;
import org.cote.accountmanager.io.db.SqlErrorUtil;
import org.cote.accountmanager.record.BaseRecord;
import org.junit.Test;

/// Regression coverage for DBWriter's failure logging (2026-12-01).
///
/// Before the fix, a failed batch insert logged pgjdbc's BatchUpdateException raw. Its message inlines every
/// bound value, so a duplicate-key insert of a 410 KB data.data upload (a double-submitted /mediaForm POST)
/// wrote the whole file into the application log as a bytea hex literal. This test performs that exact
/// failure against the live test database — the same data.data name inserted twice into one group — and
/// asserts on everything log4j received for it (formatted message AND any attached Throwable, rendered the
/// way a layout would render it):
///   - the failure is still diagnosable: the unique-violation SQLState (23505) and "duplicate key" appear;
///   - no long hex run (the payload) appears anywhere.
/// The payload is random, so compression cannot shrink it and a leak cannot hide below the hex threshold.
public class TestDBWriterErrorLogging extends BaseTest {

	/// Any hex run this long in captured output means bound binary data leaked. The sanitizer elides runs
	/// over 64; a 64 KB payload produces a 128K-char run, so 200 cannot be hit by a digest or UUID.
	private static final Pattern LEAK = Pattern.compile("[0-9a-fA-F]{200,}");

	private static final class LogCapture implements AutoCloseable {
		private final List<String> lines = new CopyOnWriteArrayList<>();
		private final LoggerConfig root;
		private final AbstractAppender appender;
		private final String tag;

		LogCapture(String tag) {
			this.tag = tag;
			LoggerContext ctx = (LoggerContext) LogManager.getContext(false);
			root = ctx.getConfiguration().getRootLogger();
			appender = new AbstractAppender(tag, null, null, true, null) {
				@Override
				public void append(LogEvent event) {
					StringBuilder b = new StringBuilder();
					b.append(event.getLoggerName()).append(" | ").append(event.getMessage().getFormattedMessage());
					/// A Throwable passed as the message object (the old logger.error(e)) is also attached as
					/// the event's thrown, which the console/file layout prints in full. Capture it too.
					Throwable t = event.getThrown() != null ? event.getThrown() : event.getMessage().getThrowable();
					if (t != null) {
						StringWriter sw = new StringWriter();
						t.printStackTrace(new PrintWriter(sw));
						b.append(" | thrown: ").append(sw);
					}
					lines.add(b.toString());
				}
			};
			appender.start();
			root.addAppender(appender, Level.ERROR, null);
		}

		@Override
		public void close() {
			root.removeAppender(tag);
			appender.stop();
		}
	}

	@Test
	public void duplicateDataInsertLogsDiagnosisWithoutPayload() throws Exception {
		OrganizationContext o = getTestOrganization("/Development/DBWriterErrorLog");
		String stamp = Long.toString(System.currentTimeMillis());
		BaseRecord user = getCreateUser("dbwelUser-" + stamp, o);
		assertNotNull("test user", user);

		byte[] payload = new byte[64 * 1024];
		new SecureRandom().nextBytes(payload);
		String name = "dbwel-" + stamp + ".bin";
		String path = "~/Data/DBWriterErrorLog";

		BaseRecord first = newData(user, name, "application/octet-stream", payload, path, o.getOrganizationId());
		assertTrue("first insert must succeed", ioContext.getRecordUtil().createRecord(first));

		List<String> captured = new ArrayList<>();
		boolean secondOk;
		try (LogCapture cap = new LogCapture("dbwel-" + stamp)) {
			BaseRecord dup = newData(user, name, "application/octet-stream", payload, path, o.getOrganizationId());
			secondOk = ioContext.getRecordUtil().createRecord(dup);
			captured.addAll(cap.lines);
		}
		finally {
			ioContext.getRecordUtil().deleteRecord(first);
		}

		assertFalse("duplicate (name, groupId, organizationId) insert must fail", secondOk);
		List<String> dbw = new ArrayList<>();
		for (String l : captured) {
			if (l.startsWith("org.cote.accountmanager.io.db.DBWriter")) dbw.add(l);
		}
		assertFalse("DBWriter must log the failure", dbw.isEmpty());
		for (String l : dbw) {
			logger.info("Captured DBWriter line (" + l.length() + " chars): "
				+ (l.length() > 400 ? l.substring(0, 400) + "…" : l));
		}

		String all = String.join("\n", captured);
		/// Leak check first: it is the regression this test exists for.
		assertFalse("bound payload must not appear in any captured log output", LEAK.matcher(all).find());
		assertTrue("unique-violation SQLState must be logged", all.contains("23505"));
		assertTrue("server error text must be logged", all.toLowerCase().contains("duplicate key"));
	}

	@Test
	public void sanitizeElidesHexAndCapsLength() {
		StringBuilder hex = new StringBuilder();
		for (int i = 0; i < 5000; i++) hex.append("ab");
		String s = SqlErrorUtil.sanitize("Failing row contains (\\x" + hex + ", 42).");
		assertFalse(LEAK.matcher(s).find());
		assertTrue(s, s.contains("<5000 bytes elided>"));
		assertTrue(s, s.contains(", 42)."));

		/// A SHA-256 digest (64 hex) must survive.
		String digest = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855";
		assertEquals("hash " + digest, SqlErrorUtil.sanitize("hash " + digest));

		StringBuilder longText = new StringBuilder();
		for (int i = 0; i < 10000; i++) longText.append("z ");
		String capped = SqlErrorUtil.sanitize(longText.toString());
		assertTrue(capped.length() < SqlErrorUtil.MAX_MESSAGE_LENGTH + 50);
		assertTrue(capped, capped.endsWith("chars truncated]"));
	}
}
