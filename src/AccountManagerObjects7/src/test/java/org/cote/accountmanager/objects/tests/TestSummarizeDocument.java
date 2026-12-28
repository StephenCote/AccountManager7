package org.cote.accountmanager.objects.tests;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicReference;

import org.cote.accountmanager.io.IOSystem;
import org.cote.accountmanager.objects.tests.olio.OlioTestUtil;
import org.cote.accountmanager.olio.llm.ChatUtil;
import org.cote.accountmanager.olio.llm.LLMServiceEnumType;
import org.cote.accountmanager.olio.llm.SummarizeProgress;
import org.cote.accountmanager.record.BaseRecord;
import org.cote.accountmanager.schema.FieldNames;
import org.cote.accountmanager.util.DocumentUtil;
import org.cote.accountmanager.util.VectorUtil;
import org.cote.accountmanager.util.VectorUtil.ChunkEnumType;
import org.junit.Test;

/// ChatUtil.summarizeDocument — the explicit re-summarize behind the object/list "Embeddings, Summary &
/// PageIndex" dialog (POST /rest/vector/summarize/document/{type}/{objectId}, 2026-12-28).
///
/// It always replaces the summary but must (a) reuse the document's vector store — the dialog rebuilds
/// embeddings only as its own, separate step — (b) replace, not accumulate, the summary chunk createSummary
/// appends to that store, and (c) keep the previous summary when a re-summarize is stopped (the old notes are
/// deleted only once a replacement exists; until 2026-12-28 recreate deleted them up front).
/// LLM-dependent; quote the [LLM-GATE] line with the result.
@RequiresService({"embedding", "llm"})
public class TestSummarizeDocument extends BaseTest {

	private static final String SHORT_TEXT =
		"Marla Venn keeps the lighthouse on Corran Point. Every winter she logs the ships that pass, "
		+ "and in the year of the long storm she logged a vessel called the Halcyon that never reached port. "
		+ "Her brother Teodor, a harbor clerk in Vell, found the Halcyon's manifest in a sealed drawer: "
		+ "forty barrels of lamp oil, two crates of brass fittings and one passenger listed only as 'the surveyor'.";

	private static String longText(String tag) {
		String[] s = new String[] {
			"The ferry from Hollin to the outer islands runs twice a week in summer and once in winter.",
			"Captain Idris Molloy has kept its log for nineteen years, noting weather, cargo and every passenger.",
			"In the spring of the flood year the log records a crate of seed potatoes that was never collected.",
			"The harbor master, Agnes Thrale, held it in the customs shed until the sacking rotted through.",
			"Her nephew Corwin claimed the potatoes were meant for the abandoned farm above Sallow Cove.",
			"No one had lived at Sallow Cove since the Pell family left after the second failed harvest."
		};
		StringBuilder b = new StringBuilder();
		int i = 0;
		/// ~1,600 words: WORD/500 gives several chunks, so a cancel can land mid-map.
		while (b.length() < 9500) {
			b.append(s[i % s.length]).append(" (").append(tag).append(" paragraph ").append(i).append(") ");
			i++;
		}
		return b.toString();
	}

	private Set<Long> vectorIds(VectorUtil vu, BaseRecord ref) {
		Set<Long> ids = new TreeSet<>();
		for (BaseRecord v : vu.getVectorStore(ref, new String[] {FieldNames.FIELD_ID})) {
			ids.add(v.get(FieldNames.FIELD_ID));
		}
		return ids;
	}

	private BaseRecord newVectorizedNote(BaseRecord user, VectorUtil vu, String label, String text) throws Exception {
		String name = "SummarizeDocument " + label + " " + System.currentTimeMillis();
		BaseRecord note = DocumentUtil.getCreateNote(user, name, "~/Notes/SummarizeDocument", text + " (" + name + ")");
		assertNotNull("note is null", note);
		List<BaseRecord> chunks = vu.createVectorStore(note, ChunkEnumType.WORD, 500);
		assertTrue("expected chunks", chunks.size() > 0);
		IOSystem.getActiveContext().getWriter().write(chunks.toArray(new BaseRecord[0]));
		IOSystem.getActiveContext().getWriter().flush();
		return note;
	}

	private BaseRecord chatConfig(BaseRecord user) {
		BaseRecord cfg = OlioTestUtil.getChatConfig(user, LLMServiceEnumType.OLLAMA, "SummarizeDocument Chat", testProperties);
		assertNotNull("chatConfig is null", cfg);
		return cfg;
	}

	private void assertRealSummary(BaseRecord summary) {
		assertNotNull("summarizeDocument returned null (is the LLM reachable? see [LLM-GATE])", summary);
		String text = summary.get(FieldNames.FIELD_TEXT);
		assertFalse("summary is the failure placeholder: " + text, text != null && text.startsWith("[summary-pending]"));
	}

	@Test
	public void testResummarizeReusesStoreAndReplacesSummaryChunk() throws Exception {
		BaseRecord user = getCreateUser("testSummarizeDocument");
		VectorUtil vu = IOSystem.getActiveContext().getVectorUtil();
		assertTrue("vector support is required for this test", VectorUtil.isVectorSupported());
		BaseRecord cfg = chatConfig(user);

		BaseRecord note = newVectorizedNote(user, vu, "reuse", SHORT_TEXT);
		Set<Long> docIds = vectorIds(vu, note);

		BaseRecord first = ChatUtil.summarizeDocument(user, cfg, note, ChunkEnumType.WORD, 500, null);
		assertRealSummary(first);
		Set<Long> afterFirst = vectorIds(vu, note);
		assertTrue("the document's own chunks must survive the first summary; doc=" + docIds + " after=" + afterFirst, afterFirst.containsAll(docIds));
		Set<Long> summary1 = new TreeSet<>(afterFirst);
		summary1.removeAll(docIds);
		assertFalse("the summary chunk is appended to the document's store", summary1.isEmpty());

		BaseRecord second = ChatUtil.summarizeDocument(user, cfg, note, ChunkEnumType.WORD, 500, null);
		assertRealSummary(second);
		assertNotEquals("re-summarize replaces the summary note", first.get(FieldNames.FIELD_OBJECT_ID), second.get(FieldNames.FIELD_OBJECT_ID));
		Set<Long> afterSecond = vectorIds(vu, note);
		assertTrue("re-summarize must reuse the store (document chunk ids kept); doc=" + docIds + " after=" + afterSecond, afterSecond.containsAll(docIds));
		assertTrue("the previous summary chunk(s) must be removed, not accumulated; old=" + summary1 + " after=" + afterSecond, Collections.disjoint(summary1, afterSecond));
		Set<Long> summary2 = new TreeSet<>(afterSecond);
		summary2.removeAll(docIds);
		assertFalse("the new summary chunk is present", summary2.isEmpty());
		logger.info("[SummarizeDocument] doc chunks=" + docIds.size() + " summary chunks first=" + summary1 + " second=" + summary2);
	}

	@Test
	public void testStoppedResummarizeKeepsPreviousSummary() throws Exception {
		BaseRecord user = getCreateUser("testSummarizeDocument");
		VectorUtil vu = IOSystem.getActiveContext().getVectorUtil();
		assertTrue("vector support is required for this test", VectorUtil.isVectorSupported());
		BaseRecord cfg = chatConfig(user);

		BaseRecord note = newVectorizedNote(user, vu, "stop", longText("stop"));
		BaseRecord first = ChatUtil.summarizeDocument(user, cfg, note, ChunkEnumType.WORD, 500, null);
		assertRealSummary(first);
		String firstId = first.get(FieldNames.FIELD_OBJECT_ID);

		SummarizeProgress progress = new SummarizeProgress();
		AtomicReference<BaseRecord> result = new AtomicReference<>();
		AtomicReference<Throwable> failure = new AtomicReference<>();
		Thread t = new Thread(() -> {
			try { result.set(ChatUtil.summarizeDocument(user, cfg, note, ChunkEnumType.WORD, 500, progress)); }
			catch (Throwable e) { failure.set(e); }
		});
		t.start();
		long deadline = System.currentTimeMillis() + 300_000;
		while (System.currentTimeMillis() < deadline && t.isAlive() && !("map".equals(progress.getPhase()) && progress.getCurrent() >= 1)) {
			Thread.sleep(250);
		}
		assertTrue("map phase never completed a chunk (phase=" + progress.getPhase() + " " + progress.getCurrent() + "/" + progress.getTotal() + ")",
			"map".equals(progress.getPhase()) && progress.getCurrent() >= 1);
		int doneAtCancel = progress.getCurrent();
		progress.cancel();
		t.join(600_000);

		assertNull("summarizeDocument threw: " + failure.get(), failure.get());
		assertTrue("cancel must land before every chunk is summarized (" + doneAtCancel + "/" + progress.getTotal() + ")", doneAtCancel < progress.getTotal());
		assertNull("a stopped re-summarize returns null", result.get());
		assertEquals("cancelled", progress.getPhase());
		BaseRecord kept = ChatUtil.getSummary(user, note);
		assertNotNull("the previous summary must survive a stopped re-summarize", kept);
		assertEquals("the previous summary note is the one kept", firstId, kept.get(FieldNames.FIELD_OBJECT_ID));
	}

	@Test
	public void testResolveSummaryChatConfigByName() throws Exception {
		BaseRecord user = getCreateUser("testSummarizeDocument");
		BaseRecord cfg = chatConfig(user);
		BaseRecord resolved = ChatUtil.resolveSummaryChatConfig(user, " " + cfg.get(FieldNames.FIELD_NAME) + " ");
		assertNotNull("a chat config in the user's ~/Chat resolves by name", resolved);
		assertEquals((Object) cfg.get(FieldNames.FIELD_OBJECT_ID), resolved.get(FieldNames.FIELD_OBJECT_ID));
		assertNotNull("the resolved config carries its connection (full record)", resolved.get("connection"));
		assertNull("an unknown name resolves to null", ChatUtil.resolveSummaryChatConfig(user, "no-such-config-" + System.currentTimeMillis()));
	}
}
