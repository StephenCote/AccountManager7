package org.cote.accountmanager.olio.llm;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.List;

import org.cote.accountmanager.io.OrganizationContext;
import org.cote.accountmanager.objects.tests.BaseTest;
import org.cote.accountmanager.objects.tests.olio.OlioTestUtil;
import org.cote.accountmanager.olio.schema.OlioModelNames;
import org.cote.accountmanager.record.BaseRecord;
import org.cote.accountmanager.record.RecordFactory;
import org.cote.accountmanager.schema.FieldNames;
import org.cote.accountmanager.schema.ModelNames;
import org.junit.After;
import org.junit.Test;

/// 2026-12-28: time context for chat prompts and reading order for long-document citations.
///   - ChatClock: dates, ages, spans in the sender's browser zone (chatRequest.clientTimeZone).
///   - PromptUtil time tokens: ${now.*} and ${chat.*} through the real template pipeline.
///   - MemoryFormatter: dated memories carry their date and age, oldest first; undated render as before.
///   - DocumentReadingMap: outline in reading order within a budget; passages labelled and sorted by position.
///   - Live DB: a chat request gets createdDate on create, touchChatRequest stamps modifiedDate, and
///     getChatTimeline reads both — as a non-admin user, never the org admin.
public class TestChatTimeAndReadingOrder extends BaseTest {

	private static final ZoneId CHICAGO = ZoneId.of("America/Chicago");
	/// Monday, December 28, 2026, 11:42 AM CST (17:42 UTC)
	private static final Instant NOW = ZonedDateTime.of(2026, 12, 28, 11, 42, 0, 0, CHICAGO).toInstant();

	private void pinClock() {
		ChatClock.setClock(Clock.fixed(NOW, ZoneId.of("UTC")));
	}

	@After
	public void unpin() {
		ChatClock.setClock(null);
		PromptUtil.clearChatTime();
	}

	private static Date at(int y, int mo, int d, int h, int mi) {
		return Date.from(ZonedDateTime.of(y, mo, d, h, mi, 0, 0, CHICAGO).toInstant());
	}

	/* ------------------------------------------------------------------ clock ------------------------------------------------------------------ */

	@Test
	public void clockFormatsInTheConfiguredZoneNotTheServers() throws Exception {
		pinClock();
		ZonedDateTime now = ChatClock.nowIn(CHICAGO);
		assertEquals("Monday, December 28, 2026", ChatClock.date(now));
		assertEquals("Monday", ChatClock.day(now));
		assertEquals("11:42 AM CST", ChatClock.time(now));
		assertEquals("2026-12-28T11:42-06:00", ChatClock.iso(now));
		/// The same instant in UTC is a different time of day — the reason the zone setting exists.
		assertEquals("5:42 PM UTC", ChatClock.time(ChatClock.nowIn(ZoneId.of("UTC"))));
	}

	/// The zone comes from the browser on the request JSON (ephemeral chatRequest.clientTimeZone). Both entry
	/// points (REST /chat/text and the WebSocket "chat" message) build the request with ChatRequest.importRecord,
	/// so this is the exact parse path. Tokyo is used because it is unlikely to be the test JVM's own zone.
	@Test
	public void clientZoneRidesOnTheRequestJson() throws Exception {
		ZoneId tokyo = ZoneId.of("Asia/Tokyo");
		ChatRequest req = ChatRequest.importRecord(
			"{\"schema\":\"olio.llm.chatRequest\",\"objectId\":\"x\",\"uid\":\"u1\",\"message\":\"hi\",\"clientTimeZone\":\"Asia/Tokyo\"}");
		assertNotNull(req);
		assertEquals("Asia/Tokyo", req.get(ChatClock.FIELD_CLIENT_TIME_ZONE));
		assertEquals(tokyo, ChatClock.zoneFor(req));

		/// Absent (background calls, old clients), invalid, or blank -> the server zone.
		ChatRequest none = ChatRequest.importRecord("{\"schema\":\"olio.llm.chatRequest\",\"objectId\":\"x\",\"uid\":\"u2\"}");
		assertEquals(ZoneId.systemDefault(), ChatClock.zoneFor(none));
		assertEquals(ZoneId.systemDefault(), ChatClock.zoneFor(null));
		assertEquals(ZoneId.systemDefault(), ChatClock.parseZone("Not/AZone"));
		assertEquals(ZoneId.systemDefault(), ChatClock.parseZone("  "));
		assertEquals(CHICAGO, ChatClock.parseZone(" America/Chicago "));

		/// Chat carries it for the turn; unset means the server zone.
		Chat chat = new Chat();
		assertEquals(ZoneId.systemDefault(), chat.getClientZone());
		chat.setClientZone(ChatClock.zoneFor(req));
		assertEquals(tokyo, chat.getClientZone());

		/// And it is what the ${now.*} tokens render in: 11:42 AM CST is 2:42 AM JST the next day.
		pinClock();
		PromptUtil.setChatTime(chat.getClientZone(), null, null);
		assertEquals("Tuesday, December 29, 2026 2:42 AM JST",
			PromptUtil.replaceTimeTokens("${now.date} ${now.time}", null));
	}

	@Test
	public void whenLabelIsCalendarDayBased() throws Exception {
		pinClock();
		assertEquals("Dec 28, 2026 (today)", ChatClock.whenLabel(at(2026, 12, 28, 0, 5), CHICAGO));
		/// 11 PM last night is "yesterday" even though it is under 24 hours ago.
		assertEquals("Dec 27, 2026 (yesterday)", ChatClock.whenLabel(at(2026, 12, 27, 23, 0), CHICAGO));
		assertEquals("Dec 25, 2026 (3 days ago)", ChatClock.whenLabel(at(2026, 12, 25, 9, 0), CHICAGO));
		assertEquals("Nov 30, 2026 (4 weeks ago)", ChatClock.whenLabel(at(2026, 11, 30, 9, 0), CHICAGO));
		assertEquals("Jul 1, 2026 (5 months ago)", ChatClock.whenLabel(at(2026, 7, 1, 9, 0), CHICAGO));
		assertEquals("Jan 2, 2023 (3 years ago)", ChatClock.whenLabel(at(2023, 1, 2, 9, 0), CHICAGO));
		/// Clock skew: a future date is just the date.
		assertEquals("Dec 30, 2026", ChatClock.whenLabel(at(2026, 12, 30, 9, 0), CHICAGO));
		assertNull(ChatClock.whenLabel(null, CHICAGO));
	}

	@Test
	public void spanUsesTheTwoLargestUnits() throws Exception {
		Instant a = NOW;
		assertEquals("less than a minute", ChatClock.span(a, a.plusSeconds(30)));
		assertEquals("1 minute", ChatClock.span(a, a.plusSeconds(60)));
		assertEquals("2 hours, 5 minutes", ChatClock.span(a, a.plusSeconds(2 * 3600 + 5 * 60)));
		assertEquals("3 days, 4 hours", ChatClock.span(a, a.plusSeconds(3 * 86400 + 4 * 3600 + 59)));
		assertEquals("1 day", ChatClock.span(a, a.plusSeconds(86400)));
		assertEquals("less than a minute", ChatClock.span(a, a.minusSeconds(600)));
	}

	/* ------------------------------------------------------------------ prompt tokens ------------------------------------------------------------------ */

	@Test
	public void timeTokensResolveThroughThePipelineIncludingWithoutAChatConfig() throws Exception {
		pinClock();
		String templ = "Today is ${now.date} (${now.day}), ${now.time}. Stamp ${now.iso}. Full ${now.dateTime}.";
		PromptUtil.setChatTime(CHICAGO, null, null);
		/// chatConfig null = characters unset: the pipeline's early return must still resolve the time tokens.
		BaseRecord promptConfig = RecordFactory.newInstance(OlioModelNames.MODEL_PROMPT_CONFIG);
		String out = PromptUtil.getChatPromptTemplate(promptConfig, null, templ, false);
		assertEquals("Today is Monday, December 28, 2026 (Monday), 11:42 AM CST. Stamp 2026-12-28T11:42-06:00. "
			+ "Full Monday, December 28, 2026, 11:42 AM CST.", out);
	}

	@Test
	public void chatTimelineTokens() throws Exception {
		pinClock();
		String templ = "Started ${chat.started}; last reply ${chat.lastReply}; span ${chat.span}; since ${chat.sinceLast}.";
		BaseRecord promptConfig = RecordFactory.newInstance(OlioModelNames.MODEL_PROMPT_CONFIG);

		PromptUtil.setChatTime(CHICAGO, at(2026, 12, 23, 16, 10), at(2026, 12, 28, 9, 30));
		assertEquals("Started Wednesday, December 23, 2026, 4:10 PM CST; last reply Monday, December 28, 2026, 9:30 AM CST; "
			+ "span 4 days, 17 hours; since 2 hours, 12 minutes.", PromptUtil.getChatPromptTemplate(promptConfig, null, templ, false));

		/// First turn: modifiedDate == createdDate (both stamped at create) — no reply yet.
		Date created = at(2026, 12, 28, 11, 40);
		PromptUtil.setChatTime(CHICAGO, created, created);
		assertEquals("Started Monday, December 28, 2026, 11:40 AM CST; last reply no replies yet; span ; since .",
			PromptUtil.getChatPromptTemplate(promptConfig, null, templ, false));

		/// Unknown timeline (buffer-mode / analysis calls): empty.
		PromptUtil.clearChatTime();
		assertEquals("Started ; last reply ; span ; since .", PromptUtil.getChatPromptTemplate(promptConfig, null, templ, false));
	}

	@Test
	public void newTokensAreKnownToTheValidator() throws Exception {
		for (String k : new String[] {"now.date", "now.day", "now.time", "now.dateTime", "now.iso",
				"chat.started", "chat.lastReply", "chat.span", "chat.sinceLast"}) {
			boolean found = false;
			for (TemplatePatternEnumType t : TemplatePatternEnumType.values()) {
				if (t.getKey().equals(k)) found = true;
			}
			assertTrue(k + " is a known token", found);
		}
	}

	/* ------------------------------------------------------------------ memories ------------------------------------------------------------------ */

	@Test
	public void datedMemoriesCarryDateAndAgeOldestFirst() throws Exception {
		pinClock();
		List<MemoryFormatter.MemoryDraft> drafts = Arrays.asList(
			new MemoryFormatter.MemoryDraft("FACT", null, "Meena is a cybervore.", 7, at(2026, 12, 27, 20, 0)),
			new MemoryFormatter.MemoryDraft("FACT", null, "Kristof is human.", 6, at(2026, 12, 2, 10, 0)),
			new MemoryFormatter.MemoryDraft("FACT", null, "An undated fact.", 5),
			new MemoryFormatter.MemoryDraft("RELATIONSHIP", null, "Nora trusts Meena.", 5, at(2026, 12, 28, 8, 0)));
		String out = MemoryFormatter.asSystemSection(drafts, MemoryFormatter.DEFAULT_GUIDANCE, CHICAGO);
		logger.info("[MEM-SECTION]\n" + out);
		assertTrue(out.contains("Dated memories are listed oldest first; today is Monday, December 28, 2026."));
		int undated = out.indexOf("- An undated fact.");
		int older = out.indexOf("- [Dec 2, 2026 (3 weeks ago)] Kristof is human.");
		int newer = out.indexOf("- [Dec 27, 2026 (yesterday)] Meena is a cybervore.");
		assertTrue("undated first, in input order: " + out, undated >= 0 && undated < older);
		assertTrue("then oldest to newest: " + out, older >= 0 && older < newer);
		assertTrue(out.contains("## Relationships\n- [Dec 28, 2026 (today)] Nora trusts Meena."));

		String note = MemoryFormatter.asRecallNote(drafts, CHICAGO);
		assertTrue(note.startsWith(MemoryFormatter.RECALL_NOTE_HEADER + "\nDated memories are listed oldest first"));
		assertTrue(note.indexOf("Kristof") < note.indexOf("Meena is"));
	}

	@Test
	public void undatedMemoriesRenderExactlyAsBefore() throws Exception {
		List<MemoryFormatter.MemoryDraft> drafts = Arrays.asList(
			new MemoryFormatter.MemoryDraft("FACT", null, "b", 5), new MemoryFormatter.MemoryDraft("FACT", null, "a", 5));
		assertEquals("# What you know\n\n## Facts\n- b\n- a\n\n" + MemoryFormatter.DEFAULT_GUIDANCE + "\n",
			MemoryFormatter.asSystemSection(drafts));
		assertEquals(MemoryFormatter.RECALL_NOTE_HEADER + "\n- b\n- a\n", MemoryFormatter.asRecallNote(drafts));
	}

	/* ------------------------------------------------------------------ reading order ------------------------------------------------------------------ */

	private static BaseRecord node(long id, long parentId, String type, String title, String summary, int ordinal, int start, int end) throws Exception {
		BaseRecord n = RecordFactory.newInstance(ModelNames.MODEL_PAGE_INDEX_NODE);
		n.setValue(FieldNames.FIELD_ID, id);
		n.setValue(FieldNames.FIELD_PARENT_ID, parentId);
		n.setValue(FieldNames.FIELD_NODE_TYPE, type);
		n.setValue(FieldNames.FIELD_TITLE, title);
		n.setValue(FieldNames.FIELD_SUMMARY, summary);
		n.setValue(FieldNames.FIELD_ORDINAL, ordinal);
		n.setValue(FieldNames.FIELD_START_OFFSET, start);
		n.setValue(FieldNames.FIELD_END_OFFSET, end);
		return n;
	}

	/// Root -> Part One (Denial, Anger) / Part Two (Bargaining); chunks under the stages. Listed out of order on
	/// purpose: the outline must come out in reading order regardless.
	private static List<BaseRecord> tree() throws Exception {
		return new ArrayList<>(Arrays.asList(
			node(10, 1, "SECTION", "Part Two", "The ranch.", 1, 5000, 10000),
			node(1, 0, "ROOT", "Story", null, 0, 0, 10000),
			node(12, 11, "SECTION", "Stage 2: Anger", "Nora rages at the implant.", 1, 2500, 5000),
			node(11, 1, "SECTION", "Part One", "Matriculation.", 0, 0, 5000),
			node(13, 11, "SECTION", "Stage 1: Denial", "Nora insists she is a botanist.", 0, 0, 2500),
			node(14, 10, "SECTION", "Stage 3: Bargaining", "Lily and the cyber cloth.", 0, 5000, 10000),
			node(100, 13, "CHUNK", null, null, 0, 300, 900),
			node(101, 12, "CHUNK", null, null, 0, 2700, 3300),
			node(102, 14, "CHUNK", null, null, 0, 9900, 10000)));
	}

	@Test
	public void outlineIsInReadingOrderWithSummaries() throws Exception {
		String out = DocumentReadingMap.outline("Vore", tree(), 4000);
		logger.info("[OUTLINE]\n" + out);
		String[] lines = out.split("\n");
		assertTrue(lines[0].startsWith("Reading order of \"Vore\""));
		assertEquals("1 Part One — Matriculation.", lines[1]);
		assertEquals("  1.1 Stage 1: Denial — Nora insists she is a botanist.", lines[2]);
		assertEquals("  1.2 Stage 2: Anger — Nora rages at the implant.", lines[3]);
		assertEquals("2 Part Two — The ranch.", lines[4]);
		assertEquals("  2.1 Stage 3: Bargaining — Lily and the cyber cloth.", lines[5]);
		assertEquals("chunks are never outlined", 6, lines.length);
	}

	@Test
	public void outlineShrinksToFitItsBudget() throws Exception {
		String full = DocumentReadingMap.outline("Vore", tree(), 4000);
		/// Too small for summaries: titles only, still all levels.
		String titles = DocumentReadingMap.outline("Vore", tree(), full.split("\n")[0].length() + 110);
		logger.info("[OUTLINE-SMALL]\n" + titles);
		assertFalse(titles.contains(" — "));
		assertTrue(titles.contains("1.2 Stage 2: Anger"));
		assertTrue(titles.length() <= full.split("\n")[0].length() + 110);
		assertEquals(DocumentReadingMap.OUTLINE_MIN_CHARS, DocumentReadingMap.outlineBudget(2048));
		assertEquals(DocumentReadingMap.OUTLINE_MAX_CHARS, DocumentReadingMap.outlineBudget(32768));
		assertEquals("", DocumentReadingMap.outline("x", new ArrayList<>(), 4000));
	}

	private static BaseRecord vectorChunk(int chunk, int count, String text) throws Exception {
		BaseRecord v = RecordFactory.newInstance(ModelNames.MODEL_VECTOR_MODEL_STORE);
		v.setValue(FieldNames.FIELD_CONTENT, text);
		v.setValue(FieldNames.FIELD_CHUNK, chunk);
		v.setValue(FieldNames.FIELD_CHUNK_COUNT, count);
		return v;
	}

	@Test
	public void passagesAreLabelledAndSortedByPosition() throws Exception {
		List<BaseRecord> t = tree();
		BaseRecord late = t.get(8);   // chunk 102, Bargaining, offset 9900
		BaseRecord early = t.get(6);  // chunk 100, Denial, offset 300
		BaseRecord mid = t.get(7);    // chunk 101, Anger, offset 2700
		BaseRecord vMid = vectorChunk(14, 20, "passage text");   // (14-1)/20 = 65%
		/// Relevance order as retrieved: late, vector, early, mid.
		List<DocumentReadingMap.Placed> placed = DocumentReadingMap.inReadingOrder(Arrays.asList(late, vMid, early, mid), t);
		List<String> labels = new ArrayList<>();
		for (DocumentReadingMap.Placed p : placed) labels.add(p.label);
		logger.info("[PLACED] " + labels);
		assertEquals(Arrays.asList(
			"§1 Part One › §1.1 Stage 1: Denial · about 3% of the way through",
			"§1 Part One › §1.2 Stage 2: Anger · about 27% of the way through",
			"passage 14 of 20 · about 65% of the way through",
			"§2 Part Two › §2.1 Stage 3: Bargaining · near the end"), labels);
		assertEquals(early, placed.get(0).record);
		assertEquals(late, placed.get(3).record);
	}

	@Test
	public void withoutATreeEmbeddingChunksAreStillOrdered() throws Exception {
		BaseRecord unknown = RecordFactory.newInstance(ModelNames.MODEL_VECTOR_MODEL_STORE);
		unknown.setValue(FieldNames.FIELD_CONTENT, "no chunk numbers");
		List<DocumentReadingMap.Placed> placed = DocumentReadingMap.inReadingOrder(
			Arrays.asList(vectorChunk(9, 10, "c"), unknown, vectorChunk(1, 10, "a")), null);
		assertEquals("passage 1 of 10 · near the start", placed.get(0).label);
		assertEquals("passage 9 of 10 · about 80% of the way through", placed.get(1).label);
		assertNull("unknown position goes last", placed.get(2).label);
	}

	@Test
	public void readingMapCitationIsAnMcpBlockWithOneLinePerSection() throws Exception {
		BaseRecord doc = RecordFactory.newInstance(ModelNames.MODEL_DATA);
		doc.setValue(FieldNames.FIELD_NAME, "Vore");
		doc.setValue(FieldNames.FIELD_OBJECT_ID, "doc-1");
		String block = ChatUtil.readingMapCitation(doc, tree(), 32768);
		logger.info("[READING-MAP]\n" + block);
		assertNotNull(block);
		assertTrue(block.contains("urn:am7:pageindex:outline"));
		assertTrue(block.contains("\"  1.2 Stage 2: Anger — Nora rages at the implant.\""));
		assertTrue(block.contains("/pageIndex/outline"));
	}

	/* ------------------------------------------------------------------ live: chat timeline ------------------------------------------------------------------ */

	@Test
	public void chatRequestTimelineIsStampedOnCreateAndOnReply() throws Exception {
		OrganizationContext octx = getTestOrganization("/Development/ChatTimeline");
		BaseRecord user = ioContext.getFactory().getCreateUser(octx.getAdminUser(), "chatTimelineUser", octx.getOrganizationId());
		assertNotNull(user);
		BaseRecord cfg = OlioTestUtil.getChatConfig(user, LLMServiceEnumType.OLLAMA, "ChatTimeline Chat", testProperties);
		BaseRecord pcfg = OlioTestUtil.getPromptConfig(user, "ChatTimeline Prompt");
		String name = "ChatTimeline " + System.currentTimeMillis();
		BaseRecord creq = ChatUtil.getCreateChatRequest(user, name, cfg, pcfg);
		assertNotNull("chat request created", creq);
		String oid = creq.get(FieldNames.FIELD_OBJECT_ID);

		Date[] t0 = ChatUtil.getChatTimeline(user, oid);
		assertNotNull("timeline readable by its owner", t0);
		assertNotNull("createdDate stamped at create", t0[0]);
		logger.info("[TIMELINE] created=" + t0[0] + " modified=" + t0[1]);
		assertTrue("created within the last minute", Math.abs(System.currentTimeMillis() - t0[0].getTime()) < 60000);

		Thread.sleep(1500);
		assertTrue("touch writes as the owner", ChatUtil.touchChatRequest(user, oid));
		Date[] t1 = ChatUtil.getChatTimeline(user, oid);
		logger.info("[TIMELINE] after reply created=" + t1[0] + " modified=" + t1[1]);
		assertEquals("createdDate unchanged by a reply", t0[0].getTime(), t1[0].getTime());
		assertTrue("modifiedDate moved forward by at least a second", t1[1].getTime() - t1[0].getTime() >= 1000L);

		/// Another user in the org can neither read the timeline nor stamp it.
		BaseRecord other = ioContext.getFactory().getCreateUser(octx.getAdminUser(), "chatTimelineOther", octx.getOrganizationId());
		assertNull("other user cannot read it", ChatUtil.getChatTimeline(other, oid));
		assertFalse("other user cannot stamp it", ChatUtil.touchChatRequest(other, oid));

		/// And the tokens read it the way Chat.refreshSystemPrompt sets them.
		PromptUtil.setChatTime(CHICAGO, t1[0], t1[1]);
		String out = PromptUtil.getChatPromptTemplate(pcfg, null, "since ${chat.started}, last ${chat.lastReply}, span ${chat.span}", false);
		logger.info("[TIMELINE-TOKENS] " + out);
		assertFalse(out.contains("${"));
		assertTrue(out.contains("span less than a minute") || out.contains("span 1 minute"));
	}
}
