package org.cote.accountmanager.objects.tests;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import org.cote.accountmanager.io.IOSystem;
import org.cote.accountmanager.objects.tests.olio.OlioTestUtil;
import org.cote.accountmanager.olio.llm.ChatUtil;
import org.cote.accountmanager.olio.llm.LLMServiceEnumType;
import org.cote.accountmanager.olio.llm.SummarizeProgress;
import org.cote.accountmanager.record.BaseRecord;
import org.cote.accountmanager.util.DocumentUtil;
import org.cote.accountmanager.util.VectorUtil;
import org.cote.accountmanager.util.VectorUtil.ChunkEnumType;
import org.junit.Test;

/// Stopping a summarization (POST /rest/chat/summarize/cancel → SummarizeProgress.cancel()).
///
/// Found 2026-12-23 while a 21-chunk document ("Strains.docx") tied up the LLM (the REST cancel itself was also
/// broken — see Service7 TestChatSummarizeCancel). A cancel that did arrive mid-map made composeSummary return the
/// chunk summaries finished so far, and createSummary then saved them (or, with none finished, a "[summary-pending]"
/// placeholder) as THE summary — which getSummary() treats as complete, so the document would never be summarized
/// properly afterwards. LLM-dependent (runs real map calls); quote the [LLM-GATE] line with the result.
public class TestSummaryCancel extends BaseTest {

	private static String longText(String tag) {
		String[] s = new String[] {
			"The ferry from Hollin to the outer islands runs twice a week in summer and once in winter.",
			"Captain Idris Molloy has kept its log for nineteen years, noting weather, cargo and every passenger.",
			"In the spring of the flood year the log records a crate of seed potatoes that was never collected.",
			"The harbor master, Agnes Thrale, held it in the customs shed until the sacking rotted through.",
			"Her nephew Corwin claimed the potatoes were meant for the abandoned farm above Sallow Cove.",
			"No one had lived at Sallow Cove since the Pell family left after the second failed harvest.",
			"Corwin walked up the cliff path in June and found the farmhouse roof newly mended with slate.",
			"Inside were a cot, a lantern, a ledger of tide times and a map of the island marked in red ink."
		};
		StringBuilder b = new StringBuilder();
		int i = 0;
		/// ~2,200 words so ChunkEnumType.WORD/500 yields several chunks (and several map calls to cancel between).
		while (b.length() < 13000) {
			b.append(s[i % s.length]).append(" (").append(tag).append(" paragraph ").append(i).append(") ");
			if (i % 8 == 7) b.append(System.lineSeparator()).append(System.lineSeparator());
			i++;
		}
		return b.toString();
	}

	@Test
	public void testCancelDuringMapSavesNothing() throws Exception {
		BaseRecord user = getCreateUser("testSummaryCancel");
		VectorUtil vu = IOSystem.getActiveContext().getVectorUtil();
		assertNotNull("VectorUtil is null", vu);
		assertTrue("vector support is required for this test", VectorUtil.isVectorSupported());

		String name = "SummaryCancel " + System.currentTimeMillis();
		BaseRecord note = DocumentUtil.getCreateNote(user, name, "~/Notes/SummaryCancel", longText(name));
		assertNotNull("note is null", note);
		List<BaseRecord> chunks = vu.createVectorStore(note, ChunkEnumType.WORD, 500);
		assertTrue("expected at least 3 chunks, got " + chunks.size(), chunks.size() >= 3);
		IOSystem.getActiveContext().getWriter().write(chunks.toArray(new BaseRecord[0]));
		IOSystem.getActiveContext().getWriter().flush();

		BaseRecord chatConfig = OlioTestUtil.getChatConfig(user, LLMServiceEnumType.OLLAMA, "SummaryCancel Chat", testProperties);
		BaseRecord promptConfig = OlioTestUtil.getPromptConfig(user, "SummaryCancel Prompt");
		assertNotNull(chatConfig);
		assertNotNull(promptConfig);

		SummarizeProgress progress = new SummarizeProgress();
		AtomicReference<BaseRecord> result = new AtomicReference<>();
		AtomicReference<Throwable> failure = new AtomicReference<>();
		Thread t = new Thread(() -> {
			try { result.set(ChatUtil.createSummary(user, chatConfig, promptConfig, note, false, progress)); }
			catch (Throwable e) { failure.set(e); }
		});
		t.start();

		/// Cancel once the map phase has finished at least one chunk (a real LLM call), i.e. mid-map with partial results.
		long deadline = System.currentTimeMillis() + 300_000;
		while (System.currentTimeMillis() < deadline && t.isAlive() && !("map".equals(progress.getPhase()) && progress.getCurrent() >= 1)) {
			Thread.sleep(250);
		}
		assertTrue("map phase never completed a chunk before the deadline (phase=" + progress.getPhase() + " current=" + progress.getCurrent() + "/" + progress.getTotal() + ") — is the LLM reachable? see [LLM-GATE]",
			"map".equals(progress.getPhase()) && progress.getCurrent() >= 1);
		int doneAtCancel = progress.getCurrent();
		int total = progress.getTotal();
		progress.cancel();
		long cancelledAt = System.currentTimeMillis();
		t.join(600_000);
		logger.info("[SummaryCancel] cancelled at " + doneAtCancel + "/" + total + " chunks; createSummary returned after " + (System.currentTimeMillis() - cancelledAt) + " ms; phase=" + progress.getPhase());

		assertNull("createSummary threw: " + failure.get(), failure.get());
		assertTrue("cancel must stop the run before every chunk is summarized (" + doneAtCancel + "/" + total + ")", doneAtCancel < total);
		assertNull("a cancelled createSummary returns null", result.get());
		assertEquals("cancelled", progress.getPhase());
		assertNull("no summary note may be saved for a cancelled run", ChatUtil.getSummary(user, note));
		assertNull("no summary-set note may be saved for a cancelled run",
			DocumentUtil.getNote(user, ChatUtil.getSummaryName(note) + " - Summary Set", "~/Notes/Summaries"));
	}
}
