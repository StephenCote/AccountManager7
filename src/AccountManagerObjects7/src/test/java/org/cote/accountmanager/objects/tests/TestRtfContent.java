package org.cote.accountmanager.objects.tests;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.List;

import org.cote.accountmanager.io.IOSystem;
import org.cote.accountmanager.objects.tests.olio.OlioTestUtil;
import org.cote.accountmanager.olio.llm.ChatUtil;
import org.cote.accountmanager.olio.llm.LLMServiceEnumType;
import org.cote.accountmanager.record.BaseRecord;
import org.cote.accountmanager.record.RecordFactory;
import org.cote.accountmanager.schema.FieldNames;
import org.cote.accountmanager.schema.ModelNames;
import org.cote.accountmanager.util.DocumentUtil;
import org.cote.accountmanager.util.VectorUtil;
import org.cote.accountmanager.util.VectorUtil.ChunkEnumType;
import org.junit.Test;

/// UAT 8 (2027-01-01): an .rtf attached mid-chat never reached the chat context and produced no summary.
///
/// Two defects, both pinned here. (1) ContentTypeUtil types .rtf as text/richtext and DocumentUtil.getStringContent read
/// every text/* as raw UTF-8 before its office (Tika) check, so the document's "text" was RTF control words and the
/// first vector chunk began "{\rtf1…". (2) ChatUtil.getCitationText treated any chunk content starting with "{" as a
/// serialized data.vectorChunk; the failed import returned null and the NPE that followed aborted loadChunks for the
/// whole document, so the summary was empty and a "[summary-pending]" placeholder was saved — which also blocks every
/// later auto-summary. The last case is live (embedding + LLM): quote the [LLM-GATE] line.
public class TestRtfContent extends BaseTest {

	/// A Cocoa-style RTF like the one in the report (SFRomanceNotes.rtf): font/colour tables, then prose.
	private static final String RTF =
		"{\\rtf1\\ansi\\ansicpg1252\\cocoartf1138\\cocoasubrtf470\n"
		+ "{\\fonttbl\\f0\\fswiss\\fcharset0 Helvetica;}\n"
		+ "{\\colortbl;\\red255\\green255\\blue255;}\n"
		+ "\\margl1440\\margr1440\\vieww10800\\viewh8400\\viewkind0\n"
		+ "\\pard\\tx720\\tx1440\\pardirnatural\n\n"
		+ "\\f0\\fs24 \\cf0 David has disappeared again, and when Sandra presses Bianca about the lighthouse on Corran Point, "
		+ "Bianca admits she saw him board the ferry to Hollin with a crate of brass fittings.\\\n"
		+ "Sandra follows him to the abandoned farm above Sallow Cove, where the Pell family left after the second failed harvest.}";

	private BaseRecord createRtfData(BaseRecord user, String name) throws Exception {
		BaseRecord datT = RecordFactory.newInstance(ModelNames.MODEL_DATA);
		datT.set(FieldNames.FIELD_NAME, name);
		datT.set(FieldNames.FIELD_GROUP_PATH, "~/Data/RtfContent");
		datT.set(FieldNames.FIELD_BYTE_STORE, RTF.getBytes(StandardCharsets.US_ASCII));
		/// What ContentTypeUtil assigns to an uploaded .rtf.
		datT.set(FieldNames.FIELD_CONTENT_TYPE, "text/richtext");
		BaseRecord dat = IOSystem.getActiveContext().getFactory().newInstance(ModelNames.MODEL_DATA, user, datT, null);
		dat = IOSystem.getActiveContext().getAccessPoint().create(user, dat);
		assertNotNull("rtf data record", dat);
		return DocumentUtil.getData(user, name, "~/Data/RtfContent");
	}

	@Test
	public void rtfTypedTextRichtextIsExtractedNotReadRaw() throws Exception {
		BaseRecord user = getCreateUser("testRtfContent");
		BaseRecord dat = createRtfData(user, "RtfContent extract " + System.currentTimeMillis());
		String text = DocumentUtil.getStringContent(dat);
		assertNotNull("content", text);
		assertTrue("prose is extracted: " + text, text.contains("David has disappeared again"));
		assertFalse("no RTF control words left: " + text, text.contains("\\rtf1") || text.contains("fonttbl") || text.contains("\\f0"));
		assertTrue("isRtf detects the signature", DocumentUtil.isRtf(RTF.getBytes(StandardCharsets.US_ASCII)));
		assertFalse("plain text is not RTF", DocumentUtil.isRtf("{\"a\":1}".getBytes(StandardCharsets.US_ASCII)));
	}

	@Test
	public void chunkContentStartingWithABraceIsTextNotACrash() throws Exception {
		BaseRecord store = RecordFactory.newInstance(ModelNames.MODEL_VECTOR_MODEL_STORE);
		store.set(FieldNames.FIELD_CONTENT, "{\\rtf1\\ansi raw text that merely starts with a brace");
		String cit = ChatUtil.getCitationText(store, "chunk", false);
		assertEquals("{\\rtf1\\ansi raw text that merely starts with a brace" + System.lineSeparator(), cit);

		/// A real serialized chunk (pretty-printed, as toFullString writes it) is still unwrapped.
		BaseRecord chunk = RecordFactory.newInstance(ModelNames.MODEL_VECTOR_CHUNK);
		chunk.set(FieldNames.FIELD_CONTENT, "the chunk's own text");
		BaseRecord store2 = RecordFactory.newInstance(ModelNames.MODEL_VECTOR_MODEL_STORE);
		store2.set(FieldNames.FIELD_CONTENT, chunk.toFullString());
		assertEquals("the chunk's own text" + System.lineSeparator(), ChatUtil.getCitationText(store2, "chunk", false));
	}

	@Test
	@RequiresService({"embedding", "llm"})
	public void rtfDocumentVectorizesAndSummarizes() throws Exception {
		BaseRecord user = getCreateUser("testRtfContent");
		assertTrue("vector support is required for this test", VectorUtil.isVectorSupported());
		VectorUtil vu = IOSystem.getActiveContext().getVectorUtil();
		BaseRecord dat = createRtfData(user, "RtfContent summary " + System.currentTimeMillis());

		List<BaseRecord> chunks = vu.createVectorStore(dat, ChunkEnumType.WORD, 500);
		assertTrue("expected chunks", chunks.size() > 0);
		for (BaseRecord c : vu.getVectorStore(dat, new String[] {FieldNames.FIELD_CONTENT})) {
			String cnt = c.get(FieldNames.FIELD_CONTENT);
			assertFalse("vector chunk holds RTF markup: " + cnt, cnt != null && cnt.contains("\\rtf1"));
		}

		BaseRecord cfg = OlioTestUtil.getChatConfig(user, LLMServiceEnumType.OLLAMA, "RtfContent Chat", testProperties);
		assertNotNull("chatConfig", cfg);
		BaseRecord summary = ChatUtil.summarizeDocument(user, cfg, dat, ChunkEnumType.WORD, 500, null);
		assertNotNull("summarizeDocument returned null (is the LLM reachable? see [LLM-GATE])", summary);
		String text = summary.get(FieldNames.FIELD_TEXT);
		assertFalse("summary is the failure placeholder: " + text, text != null && text.startsWith("[summary-pending]"));
		logger.info("[RtfContent] summary: " + (text == null ? null : text.substring(0, Math.min(200, text.length()))));
	}
}
