package org.cote.accountmanager.io.db;

import java.sql.BatchUpdateException;
import java.sql.SQLException;
import java.util.regex.Pattern;

/// Builds a log-safe description of a JDBC failure.
///
/// Why this exists (2026-12-01): with pgjdbc's default {@code logServerErrorDetail=true}, a failed batch
/// entry's {@link BatchUpdateException} message is {@code "Batch entry N <statement with every bound value
/// inlined> was aborted: <server error>"} (pgjdbc 42.7.5 {@code BatchResultHandler.handleError}). DBWriter
/// logged that message raw, so one duplicate-key insert of a 410 KB {@code data.data} wrote the whole file
/// into the application log as {@code '\x504b03…'::bytea} — user content in a log with no delete policy,
/// and ~820 KB of text per failure. The server error alone can still carry row data: a not-null or check
/// violation's {@code Detail: Failing row contains (…)} lists every column, bytea included.
///
/// So the description is built from the server error (the next exception), never from the batch message,
/// and every message is passed through {@link #sanitize}: long hex runs (bytea literals, with or without the
/// {@code \x} prefix) are elided and the result is capped at {@link #MAX_MESSAGE_LENGTH}. The SQLState and
/// the {@code Detail:} key text (e.g. {@code Key (name, groupid, organizationid)=(…) already exists}) are kept,
/// because they are what makes the failure diagnosable.
///
/// Callers must log the returned String, not the exception: log4j renders a Throwable passed as the message
/// object with its own (unsanitized) getMessage().
public final class SqlErrorUtil {

	/// Cap for any one message after hex elision. Large enough for a long Detail line, small enough that a
	/// wide row cannot flood the log.
	public static final int MAX_MESSAGE_LENGTH = 2048;

	/// Hex runs at least this long are treated as binary payload. Set just above 64 so a SHA-256 digest
	/// (64 hex chars, e.g. dataHash) or a dashless UUID (32) stays readable in the log.
	static final int MIN_HEX_RUN = 65;

	private static final Pattern HEX_RUN = Pattern.compile("(\\\\x)?[0-9a-fA-F]{" + MIN_HEX_RUN + ",}");

	/// Guards against a cyclic or very long getNextException chain.
	private static final int MAX_CHAIN = 5;

	private SqlErrorUtil() {
	}

	/// Log-safe one-line-per-error description of {@code e}. Never returns null.
	public static String describe(Throwable e) {
		if (e == null) {
			return "null";
		}
		StringBuilder buff = new StringBuilder();
		if (e instanceof BatchUpdateException) {
			BatchUpdateException be = (BatchUpdateException) e;
			buff.append("BatchUpdateException");
			appendState(buff, be);
			/// The batch message itself is never used: it embeds the statement with its bound values.
			SQLException next = be.getNextException();
			if (next == null && be.getCause() instanceof SQLException) {
				next = (SQLException) be.getCause();
			}
			if (next == null) {
				buff.append(": batch entry aborted (no server error available)");
			} else {
				int i = 0;
				for (SQLException n = next; n != null && n != be && i < MAX_CHAIN; n = n.getNextException(), i++) {
					buff.append(i == 0 ? ": " : " | next: ");
					buff.append(n.getClass().getSimpleName());
					appendState(buff, n);
					buff.append(" ").append(sanitize(n.getMessage()));
				}
			}
			return buff.toString();
		}
		buff.append(e.getClass().getSimpleName());
		if (e instanceof SQLException) {
			appendState(buff, (SQLException) e);
		}
		buff.append(": ").append(sanitize(e.getMessage()));
		return buff.toString();
	}

	/// Elide hex runs, then cap length. Null-safe.
	public static String sanitize(String msg) {
		if (msg == null) {
			return "";
		}
		String out = HEX_RUN.matcher(msg).replaceAll(mr -> {
			int hex = mr.group().length() - (mr.group(1) != null ? 2 : 0);
			return (mr.group(1) != null ? "\\\\x" : "") + "<" + (hex / 2) + " bytes elided>";
		});
		if (out.length() > MAX_MESSAGE_LENGTH) {
			int dropped = out.length() - MAX_MESSAGE_LENGTH;
			out = out.substring(0, MAX_MESSAGE_LENGTH) + "…[" + dropped + " chars truncated]";
		}
		return out;
	}

	private static void appendState(StringBuilder buff, SQLException e) {
		if (e.getSQLState() != null) {
			buff.append(" [SQLState ").append(e.getSQLState()).append("]");
		}
	}
}
