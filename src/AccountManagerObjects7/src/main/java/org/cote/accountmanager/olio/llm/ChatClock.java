package org.cote.accountmanager.olio.llm;

import java.time.Clock;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.TextStyle;
import java.time.temporal.ChronoUnit;
import java.util.Date;
import java.util.Locale;

import org.cote.accountmanager.record.BaseRecord;

/// "Now" and the display zone for chat prompts (2026-12-28): the ${now.*} template tokens and the age shown on
/// recalled memories both read from here, so a memory marked "3 days ago" and a prompt saying today's date agree.
///
/// The zone comes from the sender's browser: each chat message carries an ephemeral `clientTimeZone` (an IANA id
/// such as "America/Chicago") that is never stored. Absent (background/analysis calls) or invalid falls back to
/// the server's default zone — UTC in the Docker image. Stored times stay instants (common.dateTime); only their
/// display uses the zone. Per call, never process-global state (architecture.md).
public final class ChatClock {

	private ChatClock() { /* static */ }

	private static volatile Clock clock = Clock.systemUTC();

	public static Instant now() {
		return clock.instant();
	}

	/// Tests only: pin "now". null restores the system clock.
	static void setClock(Clock c) {
		clock = (c == null ? Clock.systemUTC() : c);
	}

	/// The ephemeral chatRequest field the browser fills with its IANA zone on each message.
	public static final String FIELD_CLIENT_TIME_ZONE = "clientTimeZone";

	/// The zone a chat request carries (clientTimeZone), else the server default. Never throws.
	public static ZoneId zoneFor(BaseRecord chatRequest) {
		String id = null;
		if (chatRequest != null && chatRequest.hasField(FIELD_CLIENT_TIME_ZONE)) {
			Object v = chatRequest.get(FIELD_CLIENT_TIME_ZONE);
			if (v != null) id = v.toString();
		}
		return parseZone(id);
	}

	/// IANA id → zone; blank or invalid → the server default. Never throws.
	public static ZoneId parseZone(String id) {
		if (id != null) id = id.trim();
		if (id != null && !id.isEmpty()) {
			try {
				return ZoneId.of(id);
			} catch (DateTimeException e) {
				/// Invalid id: fall through to the server zone rather than fail a chat turn over a display setting.
			}
		}
		return ZoneId.systemDefault();
	}

	public static ZonedDateTime nowIn(ZoneId zone) {
		return ZonedDateTime.ofInstant(now(), zone);
	}

	private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("EEEE, MMMM d, yyyy", Locale.US);
	private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("h:mm a", Locale.US);
	private static final DateTimeFormatter SHORT_DATE = DateTimeFormatter.ofPattern("MMM d, yyyy", Locale.US);
	private static final DateTimeFormatter ISO_MINUTE = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mmxxx", Locale.US);

	/// "Monday, December 28, 2026"
	public static String date(ZonedDateTime t) { return DATE.format(t); }
	/// "Monday"
	public static String day(ZonedDateTime t) { return t.getDayOfWeek().getDisplayName(TextStyle.FULL, Locale.US); }
	/// "11:42 AM CST" — the zone name is always printed so the model never has to guess it.
	public static String time(ZonedDateTime t) { return TIME.format(t) + " " + zoneName(t); }
	/// "Monday, December 28, 2026, 11:42 AM CST"
	public static String dateTime(ZonedDateTime t) { return date(t) + ", " + time(t); }
	/// "2026-12-28T11:42-06:00"
	public static String iso(ZonedDateTime t) { return ISO_MINUTE.format(t); }

	private static final DateTimeFormatter ZONE = DateTimeFormatter.ofPattern("zzz", Locale.US);

	private static String zoneName(ZonedDateTime t) {
		return ZONE.format(t);
	}

	/// When something happened, relative to now, in the given zone: "today", "yesterday", "3 days ago",
	/// "2 weeks ago", "5 months ago", "2 years ago" — with the calendar date: "Dec 25, 2026 (3 days ago)".
	/// Calendar-day based (not 24-hour based), so last night at 11 PM is "yesterday" at 1 AM. A date in the future
	/// (clock skew) reads as the plain date. null in, null out.
	public static String whenLabel(Date when, ZoneId zone) {
		if (when == null) return null;
		ZonedDateTime then = ZonedDateTime.ofInstant(when.toInstant(), zone);
		ZonedDateTime now = nowIn(zone);
		String date = SHORT_DATE.format(then);
		long days = ChronoUnit.DAYS.between(then.toLocalDate(), now.toLocalDate());
		if (days < 0) return date;
		return date + " (" + relative(days, then.toLocalDate(), now.toLocalDate()) + ")";
	}

	/// Elapsed time between two instants, two largest units: "3 days, 4 hours", "2 hours, 5 minutes", "12 minutes",
	/// "less than a minute". A negative span (clock skew) reads as "less than a minute".
	public static String span(Instant from, Instant to) {
		long mins = java.time.Duration.between(from, to).toMinutes();
		if (mins < 1) return "less than a minute";
		long days = mins / (60 * 24);
		long hours = (mins / 60) % 24;
		long m = mins % 60;
		if (days > 0) return unit(days, "day") + (hours > 0 ? ", " + unit(hours, "hour") : "");
		if (hours > 0) return unit(hours, "hour") + (m > 0 ? ", " + unit(m, "minute") : "");
		return unit(m, "minute");
	}

	private static String unit(long n, String name) {
		return n + " " + name + (n == 1 ? "" : "s");
	}

	static String relative(long days, LocalDate then, LocalDate now) {
		if (days == 0) return "today";
		if (days == 1) return "yesterday";
		if (days < 14) return days + " days ago";
		if (days < 60) return (days / 7) + " weeks ago";
		long months = ChronoUnit.MONTHS.between(then, now);
		if (months < 24) return Math.max(2, months) + " months ago";
		return ChronoUnit.YEARS.between(then, now) + " years ago";
	}
}
