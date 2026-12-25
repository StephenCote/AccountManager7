package org.cote.accountmanager.objects.tests;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.util.List;
import java.util.Set;
import java.util.TreeSet;

import org.cote.accountmanager.io.IOSystem;
import org.cote.accountmanager.objects.tests.olio.OlioTestUtil;
import org.cote.accountmanager.olio.llm.ChatUtil;
import org.cote.accountmanager.olio.llm.LLMServiceEnumType;
import org.cote.accountmanager.record.BaseRecord;
import org.cote.accountmanager.schema.FieldNames;
import org.cote.accountmanager.util.DocumentUtil;
import org.cote.accountmanager.util.VectorUtil;
import org.cote.accountmanager.util.VectorUtil.ChunkEnumType;
import org.junit.Test;

/// ChatUtil.createSummary must reuse a reference's existing vector store, not replace it.
///
/// Until 2026-12-23 createSummary called VectorUtil.createVectorStore(ref, ...) unconditionally, and that call
/// REPLACES an existing store (delete + re-embed). So the first summary of any document — triggered by a chat
/// context attach (ChatService.autoSummarize) right after autoVectorize had confirmed the vectors existed —
/// wiped and rebuilt its embeddings, and a chat retrieving citations during the rebuild found nothing.
///
/// The check is on vector RECORD IDS: a replaced store has new ids even when the chunk count is the same.
/// LLM-dependent (the summary itself is a real LLM call); quote the [LLM-GATE] line with the result.
/// Needs both /System switches: embedding (the vector store) and llm (the summary). Off = SKIPPED with a
/// `[SERVICE-GATE] name=off` reason (BaseTest + ServiceTestGate), never a pass.
@RequiresService({"embedding", "llm"})
public class TestSummaryVectorReuse extends BaseTest {

	private static final String TEXT =
		"Marla Venn keeps the lighthouse on Corran Point. Every winter she logs the ships that pass, "
		+ "and in the year of the long storm she logged a vessel called the Halcyon that never reached port. "
		+ "Her brother Teodor, a harbor clerk in Vell, found the Halcyon's manifest in a sealed drawer: "
		+ "forty barrels of lamp oil, two crates of brass fittings and one passenger listed only as 'the surveyor'. "
		+ "Marla and Teodor spend the spring tracing the surveyor through tide records and tavern ledgers, "
		+ "and conclude he left the ship at the Corran shoals in a skiff the night before it vanished.";

	private BaseRecord newNote(BaseRecord user, String label) {
		String name = "SummaryVectorReuse " + label + " " + System.currentTimeMillis();
		BaseRecord note = DocumentUtil.getCreateNote(user, name, "~/Notes/SummaryVectorReuse", TEXT + " (" + name + ")");
		assertNotNull("note is null", note);
		return note;
	}

	private Set<Long> vectorIds(VectorUtil vu, BaseRecord ref) {
		Set<Long> ids = new TreeSet<>();
		for (BaseRecord v : vu.getVectorStore(ref, new String[] {FieldNames.FIELD_ID})) {
			ids.add(v.get(FieldNames.FIELD_ID));
		}
		return ids;
	}

	private void vectorize(VectorUtil vu, BaseRecord ref) throws Exception {
		List<BaseRecord> chunks = vu.createVectorStore(ref, ChunkEnumType.WORD, 500);
		assertTrue("expected chunks", chunks.size() > 0);
		IOSystem.getActiveContext().getWriter().write(chunks.toArray(new BaseRecord[0]));
		IOSystem.getActiveContext().getWriter().flush();
	}

	private BaseRecord[] configs(BaseRecord user) {
		BaseRecord chatConfig = OlioTestUtil.getChatConfig(user, LLMServiceEnumType.OLLAMA, "SummaryVectorReuse Chat", testProperties);
		BaseRecord promptConfig = OlioTestUtil.getPromptConfig(user, "SummaryVectorReuse Prompt");
		assertNotNull("chatConfig is null", chatConfig);
		assertNotNull("promptConfig is null", promptConfig);
		return new BaseRecord[] {chatConfig, promptConfig};
	}

	@Test
	public void testExistingVectorStoreIsReusedNotReplaced() throws Exception {
		BaseRecord user = getCreateUser("testSummaryVectorReuse");
		VectorUtil vu = IOSystem.getActiveContext().getVectorUtil();
		assertNotNull("VectorUtil is null", vu);
		assertTrue("vector support is required for this test", VectorUtil.isVectorSupported());

		BaseRecord note = newNote(user, "reuse");
		vectorize(vu, note);
		Set<Long> before = vectorIds(vu, note);
		assertFalse("vector store should exist before summarizing", before.isEmpty());
		assertTrue("no summary yet", ChatUtil.getSummary(user, note) == null);

		BaseRecord[] cfg = configs(user);
		BaseRecord summary = ChatUtil.createSummary(user, cfg[0], cfg[1], note, false);
		assertNotNull("createSummary returned null (is the LLM reachable? see [LLM-GATE])", summary);
		String text = summary.get(FieldNames.FIELD_TEXT);
		assertFalse("summary is the failure placeholder: " + text, text != null && text.startsWith("[summary-pending]"));

		Set<Long> after = vectorIds(vu, note);
		/// The original document chunks must survive untouched (no delete + re-embed). createSummary then
		/// deliberately appends the final summary as extra chunk(s) on the reference (ChatUtil "Vectorize the
		/// last summary and associate with the reference"), so the store grows rather than staying identical.
		assertTrue("createSummary must reuse the existing vector store (original vector ids kept); before=" + before + " after=" + after, after.containsAll(before));
		assertTrue("createSummary appends the summary chunk(s) to the reference store; before=" + before + " after=" + after, after.size() > before.size());
	}

	@Test
	public void testMissingVectorStoreIsCreated() throws Exception {
		BaseRecord user = getCreateUser("testSummaryVectorReuse");
		VectorUtil vu = IOSystem.getActiveContext().getVectorUtil();
		assertTrue("vector support is required for this test", VectorUtil.isVectorSupported());

		BaseRecord note = newNote(user, "create");
		assertEquals("fresh note has no vectors", 0, vu.countVectorStore(note));

		BaseRecord[] cfg = configs(user);
		BaseRecord summary = ChatUtil.createSummary(user, cfg[0], cfg[1], note, false);
		assertNotNull("createSummary returned null (is the LLM reachable? see [LLM-GATE])", summary);
		assertTrue("createSummary must still vectorize a reference that has no store", vu.countVectorStore(note) > 0);
	}

	@Test
	public void testRecreateStillRebuildsTheStore() throws Exception {
		BaseRecord user = getCreateUser("testSummaryVectorReuse");
		VectorUtil vu = IOSystem.getActiveContext().getVectorUtil();
		assertTrue("vector support is required for this test", VectorUtil.isVectorSupported());

		BaseRecord note = newNote(user, "recreate");
		vectorize(vu, note);
		Set<Long> before = vectorIds(vu, note);

		BaseRecord[] cfg = configs(user);
		BaseRecord summary = ChatUtil.createSummary(user, cfg[0], cfg[1], note, true);
		assertNotNull("createSummary returned null (is the LLM reachable? see [LLM-GATE])", summary);
		Set<Long> after = vectorIds(vu, note);
		assertFalse("recreate=true rebuilds the store", after.isEmpty());
		assertTrue("recreate=true must produce new vector records", java.util.Collections.disjoint(before, after));
	}
}
