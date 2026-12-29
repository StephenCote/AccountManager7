package org.cote.accountmanager.objects.tests;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.List;
import java.util.Map;

import org.cote.accountmanager.io.IOSystem;
import org.cote.accountmanager.olio.llm.ChatUtil;
import org.cote.accountmanager.olio.llm.ContentIndexUtil;
import org.cote.accountmanager.record.BaseRecord;
import org.cote.accountmanager.schema.FieldNames;
import org.cote.accountmanager.schema.ModelNames;
import org.cote.accountmanager.schema.type.GroupEnumType;
import org.cote.accountmanager.util.DocumentUtil;
import org.cote.accountmanager.util.PageIndexUtil;
import org.cote.accountmanager.util.VectorUtil;
import org.cote.accountmanager.util.VectorUtil.ChunkEnumType;
import org.junit.Test;

/// ContentIndexUtil.getStatus — the read-only "does this object already have embeddings / a summary / a PageIndex"
/// lookup behind POST /rest/vector/status and the Ux752 list/object indicators (2026-12-28).
public class TestContentIndexStatus extends BaseTest {

	private static final String TEXT =
		"Chapter One. The ferry to Osk ran twice a week, and Ilse Marr took it every Thursday to visit the archive. "
		+ "The archivist, a patient man named Bertil, kept the harbor ledgers in a cold room under the customs house. "
		+ "Chapter Two. In the ledgers Ilse found a ship that had been entered twice, under two names, on the same night. "
		+ "Bertil said the second entry was in his predecessor's hand, and that his predecessor had left Osk that winter.";

	private BaseRecord newNote(BaseRecord user, String label) {
		String name = "ContentIndexStatus " + label + " " + System.currentTimeMillis();
		BaseRecord note = DocumentUtil.getCreateNote(user, name, "~/Notes/ContentIndexStatus", TEXT + " (" + name + ")");
		assertNotNull("note is null", note);
		return note;
	}

	private static String oid(BaseRecord r) { return r.get(FieldNames.FIELD_OBJECT_ID); }

	/// The summary note lives at ~/Notes/Summaries under ChatUtil.getSummaryName(ref) + " - Summary"; write it there directly,
	/// exactly where ChatUtil.createSummary saves it, without spending an LLM call.
	private void writeSummaryNote(BaseRecord user, BaseRecord ref, String text) {
		BaseRecord full = IOSystem.getActiveContext().getAccessPoint().findByObjectId(user, ModelNames.MODEL_NOTE, oid(ref));
		assertNotNull(full);
		BaseRecord s = DocumentUtil.getCreateNote(user, ChatUtil.getSummaryName(full) + " - Summary", "~/Notes/Summaries", text);
		assertNotNull("summary note not created", s);
	}

	@Test
	public void testFreshDocumentHasNothing() {
		BaseRecord user = getCreateUser("testContentIndexStatus");
		BaseRecord note = newNote(user, "fresh");
		Map<String, Object> st = ContentIndexUtil.getStatus(user, ModelNames.MODEL_NOTE, oid(note));
		assertNotNull("status is null for the owner", st);
		assertEquals(0, st.get(ContentIndexUtil.STATUS_EMBEDDINGS));
		assertEquals(false, st.get(ContentIndexUtil.STATUS_SUMMARY));
		assertEquals(0, st.get(ContentIndexUtil.STATUS_PAGE_INDEX));
	}

	@Test
	public void testSummaryNoteIsDetectedAndPlaceholderIsNot() {
		BaseRecord user = getCreateUser("testContentIndexStatus");
		BaseRecord done = newNote(user, "summarized");
		writeSummaryNote(user, done, "Ilse finds a ship entered twice in the Osk harbor ledgers.");
		assertEquals(true, ContentIndexUtil.getStatus(user, ModelNames.MODEL_NOTE, oid(done)).get(ContentIndexUtil.STATUS_SUMMARY));

		BaseRecord failed = newNote(user, "placeholder");
		writeSummaryNote(user, failed, "[summary-pending] the LLM returned nothing");
		assertEquals("the failure placeholder is not a summary", false, ContentIndexUtil.getStatus(user, ModelNames.MODEL_NOTE, oid(failed)).get(ContentIndexUtil.STATUS_SUMMARY));
	}

	/// Summaries are per user: a second user with no ~/Notes/Summaries folder reads "no summary", and the read must not
	/// create that folder (ChatUtil.getSummary would, via DocumentUtil.getRecord -> makePath).
	@Test
	public void testStatusReadDoesNotCreateSummaryFolder() {
		BaseRecord user = getCreateUser("testContentIndexStatusNoFolder" + System.currentTimeMillis());
		BaseRecord note = newNote(user, "nofolder");
		long orgId = user.get(FieldNames.FIELD_ORGANIZATION_ID);
		assertNull("precondition: fresh user has no summary folder", IOSystem.getActiveContext().getPathUtil().findPath(user, ModelNames.MODEL_GROUP, "~/Notes/Summaries", GroupEnumType.DATA.toString(), orgId));
		Map<String, Object> st = ContentIndexUtil.getStatus(user, ModelNames.MODEL_NOTE, oid(note));
		assertEquals(false, st.get(ContentIndexUtil.STATUS_SUMMARY));
		assertNull("status read created ~/Notes/Summaries", IOSystem.getActiveContext().getPathUtil().findPath(user, ModelNames.MODEL_GROUP, "~/Notes/Summaries", GroupEnumType.DATA.toString(), orgId));
	}

	@Test
	public void testOtherUserCannotReadStatus() {
		BaseRecord owner = getCreateUser("testContentIndexStatus");
		BaseRecord other = getCreateUser("testContentIndexStatusOther");
		BaseRecord note = newNote(owner, "private");
		assertNull("a user who cannot read the object gets no status", ContentIndexUtil.getStatus(other, ModelNames.MODEL_NOTE, oid(note)));
		assertNull("unknown object", ContentIndexUtil.getStatus(owner, ModelNames.MODEL_NOTE, "00000000-0000-0000-0000-000000000000"));
	}

	@Test
	@RequiresService({"embedding"})
	public void testEmbeddingsCountedAndUncachedAcrossRebuild() throws Exception {
		BaseRecord user = getCreateUser("testContentIndexStatus");
		VectorUtil vu = IOSystem.getActiveContext().getVectorUtil();
		assertTrue("vector support is required for this test", VectorUtil.isVectorSupported());
		BaseRecord note = newNote(user, "embedded");
		BaseRecord full = note;
		assertEquals(0, ContentIndexUtil.getStatus(user, ModelNames.MODEL_NOTE, oid(note)).get(ContentIndexUtil.STATUS_EMBEDDINGS));

		List<BaseRecord> chunks = vu.createVectorStore(full, ChunkEnumType.WORD, 20);
		assertTrue("expected chunks", chunks.size() > 1);
		IOSystem.getActiveContext().getWriter().write(chunks.toArray(new BaseRecord[0]));
		IOSystem.getActiveContext().getWriter().flush();
		int n = (int) ContentIndexUtil.getStatus(user, ModelNames.MODEL_NOTE, oid(note)).get(ContentIndexUtil.STATUS_EMBEDDINGS);
		assertEquals(chunks.size(), n);

		/// Bulk delete does not invalidate the query cache; the status count must still drop to 0.
		vu.deleteVectorStore(full);
		assertEquals(0, ContentIndexUtil.getStatus(user, ModelNames.MODEL_NOTE, oid(note)).get(ContentIndexUtil.STATUS_EMBEDDINGS));
	}

	/// Builds a real, persisted PageIndex. The test user has no chat config, so createPageIndex takes its non-LLM
	/// "flat ROOT->CHUNK fallback" (logged) — the nodes are still real rows, embedded, which is all the count needs.
	@Test
	@RequiresService({"embedding"})
	public void testPageIndexCounted() throws Exception {
		BaseRecord user = getCreateUser("testContentIndexStatus");
		BaseRecord note = newNote(user, "indexed");
		BaseRecord full = note;
		List<BaseRecord> nodes = PageIndexUtil.createPageIndex(user, full);
		assertNotNull("createPageIndex returned null", nodes);
		assertTrue("expected PageIndex nodes", nodes.size() > 0);
		assertEquals(PageIndexUtil.countPageIndex(full), ContentIndexUtil.getStatus(user, ModelNames.MODEL_NOTE, oid(note)).get(ContentIndexUtil.STATUS_PAGE_INDEX));
	}
}
