package org.cote.accountmanager.objects.tests;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.List;

import org.cote.accountmanager.util.PageIndexUtil;
import org.cote.accountmanager.util.PageIndexUtil.HeadingLine;
import org.cote.accountmanager.util.PageIndexUtil.TocEntry;
import org.junit.Test;

/// Pure, deterministic unit tests (no DB / no LLM) for the PageIndex structure fixes found on a ~407K-char
/// docx novel (job e1ca3236): (1) markers dropped because the LLM echoed ' where the source has " or wrapped
/// a marker in quotes the source lacks; (2) whole TOC windows discarded on malformed JSON; (3) junk sections
/// at window start offsets because windows opened mid-sentence; (4) the document's own "Chapter N" heading
/// lines ignored in favour of LLM-invented scene titles. The live end-to-end counterpart is
/// TestPageIndex#TestPageIndexPlainHeadingChapters. No manuscript text is used here: the marker strings
/// quoted below are the short failing fragments from the job log, placed in synthetic sentences.
public class TestPageIndexStructure {

	/* ------------------------------------------------------------------ (1) tolerant marker ------------------------------------------------------------------ */

	@Test
	public void singleQuoteMarkerMatchesDoubleQuoteSource() {
		String content = "The fire had burned low.\n\"Aye,\" Ivor said after a while. \"It will rain.\"\n";
		int[] hit = PageIndexUtil.locateMarker(content, "'Aye,' Ivor said after a while", 0, Integer.MAX_VALUE);
		assertNotNull("single-quoted marker must match the double-quoted source", hit);
		assertEquals("match must start at the source's opening quote", content.indexOf("\"Aye,\""), hit[0]);
		assertTrue(content.substring(hit[0], hit[0] + hit[1]).startsWith("\"Aye,\" Ivor said after a while"));
	}

	@Test
	public void doubleQuoteMarkerMatchesCurlyAndSingleSource() {
		String content = "He paused. ‘Aye,’ Ivor said after a while.";
		int[] hit = PageIndexUtil.locateMarker(content, "\"Aye,\" Ivor said after a while", 0, Integer.MAX_VALUE);
		assertNotNull(hit);
		assertEquals(content.indexOf("‘Aye"), hit[0]);
	}

	@Test
	public void wrappingQuotesTheSourceLacksAreOptional() {
		String content = "She leaned close. She whispered an enticement. \"Come with me,\" she said.";
		int[] hit = PageIndexUtil.locateMarker(content, "'She whispered an enticement.'", 0, Integer.MAX_VALUE);
		assertNotNull("quotes wrapping the marker must be optional", hit);
		assertEquals(content.indexOf("She whispered"), hit[0]);
	}

	@Test
	public void paraphrasedMarkerStillDrops() {
		String content = "Cameras were bolted to every intersection, and the patrols never stopped.";
		assertNull("a paraphrase is not in the text and must never be located",
			PageIndexUtil.locateMarker(content, "There are cameras up on each street corner", 0, Integer.MAX_VALUE));
		assertNull("a marker made only of quotes must not match anything",
			PageIndexUtil.locateMarker(content, "\"''\"", 0, Integer.MAX_VALUE));
	}

	@Test
	public void replacementCharacterStandsForOneSourceCharacterOnly() {
		String content = "The car hummed. Duña touched his wrist and then the window.";
		int[] hit = PageIndexUtil.locateMarker(content, "Du\uFFFDa touched his wrist and then the window", 0, Integer.MAX_VALUE);
		assertNotNull("an encoding-lost character in the marker must still match the source character", hit);
		assertEquals(content.indexOf("Duña"), hit[0]);
		assertNull("U+FFFD must not stand in for a whole word",
			PageIndexUtil.locateMarker(content, "The \uFFFD hummed", 0, Integer.MAX_VALUE));
		/// A rewritten subject is a paraphrase, not an encoding loss: still dropped.
		assertNull(PageIndexUtil.locateMarker("Jideon pointed to the ceiling.", "He pointed to the ceiling.", 0, Integer.MAX_VALUE));
	}

	@Test
	public void matchBeyondSearchLimitIsRejected() {
		String content = "alpha beta gamma. delta epsilon. alpha beta gamma again.";
		int second = content.lastIndexOf("alpha beta");
		/// Only the later occurrence is after the cursor, but it lies past the window end: reject it.
		assertNull(PageIndexUtil.locateMarker(content, "alpha beta", 5, second));
		assertNull("tolerant path must honour the limit too", PageIndexUtil.locateMarker(content, "'alpha  beta'", 5, second));
		int[] hit = PageIndexUtil.locateMarker(content, "alpha beta", 5, content.length());
		assertNotNull(hit);
		assertEquals(second, hit[0]);
		/// A match that starts inside the window but runs past its end is rejected as well.
		assertNull(PageIndexUtil.locateMarker(content, "delta epsilon", 0, content.indexOf("epsilon") + 3));
	}

	/* ------------------------------------------------------------------ (2) JSON salvage ------------------------------------------------------------------ */

	@Test
	public void salvagesEntriesFromMalformedTocJson() {
		/// The malformed shapes from the job log: a mangled "level:3" member, a "start Marker" key, and a nested
		/// junk object, inside an array that is not valid JSON.
		String raw = "```json\n[\n"
			+ "  {\"title\":\"The Alley\",\"level:3\", \"startMarker\":\"Mark stumbled through the back door\"},\n"
			+ "  {\"title\":\"The Stranger\",\"level\":2,\"start Marker\":\"a man dressed in a long rain coat\"},\n"
			+ "  {\"notes\": {\"junk\": true, \"x\": [1,2]}},\n"
			+ "  {\"title\":\"Waking\", \"level\": 1, \"startMarker\": \"\"Aye,\" Ivor said after a while\"}\n"
			+ "]\n```";
		List<TocEntry> entries = PageIndexUtil.parseTocEntries(raw);
		assertNotNull("salvage must keep the valid entries instead of failing the whole window", entries);
		assertEquals(3, entries.size());
		assertEquals("The Alley", entries.get(0).getTitle());
		assertEquals(3, entries.get(0).getLevel());
		assertEquals("Mark stumbled through the back door", entries.get(0).getStartMarker());
		assertEquals("a man dressed in a long rain coat", entries.get(1).getStartMarker());
		assertEquals(2, entries.get(1).getLevel());
		assertEquals("stray unescaped quotes inside a value survive", "\"Aye,\" Ivor said after a while", entries.get(2).getStartMarker());
	}

	@Test
	public void validJsonWithKeyVariantsAndProseAround() {
		String raw = "Here is the table of contents:\n[{\"title\":\"One\",\"level\":\"2\",\"start Marker\":\"first words here\"},"
			+ "{\"title\":\"Two\",\"level\":1,\"startmarker\":\"second words here\"}]\nHope this helps.";
		List<TocEntry> entries = PageIndexUtil.parseTocEntries(raw);
		assertNotNull(entries);
		assertEquals(2, entries.size());
		assertEquals("first words here", entries.get(0).getStartMarker());
		assertEquals(2, entries.get(0).getLevel());
		assertEquals("second words here", entries.get(1).getStartMarker());
	}

	@Test
	public void unusableOutputReturnsNull() {
		assertNull(PageIndexUtil.parseTocEntries("I'm sorry, I can't produce a table of contents for this text."));
		assertNull(PageIndexUtil.parseTocEntries("[{\"title\":\"No marker\",\"level\":1}]"));
		assertNull(PageIndexUtil.parseTocEntries("[]"));
	}

	/* ------------------------------------------------------------------ (3) window alignment ------------------------------------------------------------------ */

	private static String longProse(int paragraphs) {
		StringBuilder sb = new StringBuilder();
		for(int p = 0; p < paragraphs; p++) {
			for(int s = 0; s < 6; s++) {
				sb.append("Paragraph ").append(p).append(" sentence ").append(s)
					.append(" walks along the wet street past shuttered shops and humming signs");
				sb.append(s % 3 == 2 ? "? " : ". ");
			}
			sb.append("\n");
		}
		return sb.toString();
	}

	@Test
	public void windowsAlignToParagraphStartsAndOverlap() {
		String content = longProse(200);
		assertTrue(content.length() > PageIndexUtil.PAGEINDEX_TOC_GROUP_CHARS * 3);
		List<int[]> ws = PageIndexUtil.computeTocWindows(content, 0, content.length());
		assertTrue("expected several windows, got " + ws.size(), ws.size() >= 3);
		assertEquals(0, ws.get(0)[0]);
		assertEquals("windows must cover the whole span", content.length(), ws.get(ws.size() - 1)[1]);
		for(int i = 0; i < ws.size(); i++) {
			int[] w = ws.get(i);
			assertTrue(w[1] > w[0]);
			assertTrue("window must not exceed group size + overlap", w[1] - w[0] <= PageIndexUtil.PAGEINDEX_TOC_GROUP_CHARS + PageIndexUtil.PAGEINDEX_TOC_GROUP_OVERLAP);
			if(i > 0) {
				int[] prev = ws.get(i - 1);
				assertTrue("windows strictly advance", w[0] > prev[0]);
				assertTrue("consecutive windows overlap", w[0] < prev[1]);
				assertEquals("window " + i + " must open at a paragraph start", '\n', content.charAt(w[0] - 1));
				assertFalse(Character.isWhitespace(content.charAt(w[0])));
			}
			if(i < ws.size() - 1) {
				assertEquals("window " + i + " must end at a paragraph break", '\n', content.charAt(w[1] - 1));
			}
		}
	}

	@Test
	public void windowsFallBackToSentenceThenWordBreaks() {
		/// One giant paragraph (no newline at all): windows must open at a sentence start, never mid-word.
		String content = longProse(200).replace('\n', ' ');
		List<int[]> ws = PageIndexUtil.computeTocWindows(content, 0, content.length());
		assertTrue(ws.size() >= 3);
		for(int i = 1; i < ws.size(); i++) {
			int s = ws.get(i)[0];
			assertTrue("window " + i + " must start after whitespace", Character.isWhitespace(content.charAt(s - 1)));
			String before = content.substring(0, s).trim();
			char c = before.charAt(before.length() - 1);
			assertTrue("window " + i + " must start a sentence, preceded by '" + c + "'", c == '.' || c == '?' || c == '!');
		}
	}

	@Test
	public void windowsRespectASubSpan() {
		String content = longProse(200);
		int a = content.indexOf("Paragraph 10 ");
		int b = content.indexOf("Paragraph 150 ");
		List<int[]> ws = PageIndexUtil.computeTocWindows(content, a, b);
		assertEquals(a, ws.get(0)[0]);
		assertEquals(b, ws.get(ws.size() - 1)[1]);
		for(int[] w : ws) {
			assertTrue(w[0] >= a && w[1] <= b);
		}
		List<int[]> one = PageIndexUtil.computeTocWindows(content, a, a + 500);
		assertEquals(1, one.size());
	}

	/* ------------------------------------------------------------------ (4) heading pre-pass ------------------------------------------------------------------ */

	/// Mimics DocumentUtil (Tika) docx extraction: one line per paragraph, empty paragraphs as blank lines, a
	/// run of blank lines before each chapter heading, no markdown.
	private static String docxLikeNovel() {
		StringBuilder sb = new StringBuilder();
		sb.append("/ THE GREY CITY / DRAFT\n\n\n\n");
		String[] heads = {"Chapter 1 - 100%", "Chapter 2 - 99.99%", "Chapter Three: The Docks", "CHAPTER IV", "Chapter 5 - 97.12%"};
		for(int c = 0; c < heads.length; c++) {
			sb.append("\n\n\n").append(heads[c]).append("\n\n");
			for(int p = 0; p < 12; p++) {
				sb.append("In chapter ").append(c + 1).append(" paragraph ").append(p)
					.append(" the rain kept falling on the docks while the watchmen argued about the ledger. ")
					.append("Nobody trusted the harbourmaster, and nobody said so aloud.\n");
				if(p == 3) {
					/// Negatives that must never be headings: dialogue, short sentences, keyword-led prose lines.
					sb.append("\"Chapter two was the worst,\" she said.\n");
					sb.append("Mark hesitated.\n");
					sb.append("This isn't the first time.\n");
					sb.append("Part of me wanted to leave.\n");
					sb.append("Section 3 of the charter forbids it, the clerk insisted.\n");
					sb.append("STOP\n");
					sb.append("Introduction to the guild was brief.\n");
				}
			}
		}
		return sb.toString();
	}

	@Test
	public void detectsDocxStyleChapterHeadings() {
		String content = docxLikeNovel();
		List<HeadingLine> hs = PageIndexUtil.selectPlainHeadings(content);
		List<String> titles = new ArrayList<>();
		for(HeadingLine h : hs) {
			titles.add(h.getTitle());
		}
		assertEquals("exactly the five chapter headings: " + titles, 5, hs.size());
		assertEquals("Chapter 1 - 100%", titles.get(0));
		assertEquals("Chapter 2 - 99.99%", titles.get(1));
		assertEquals("Chapter Three: The Docks", titles.get(2));
		assertEquals("CHAPTER IV", titles.get(3));
		assertEquals("Chapter 5 - 97.12%", titles.get(4));
		for(HeadingLine h : hs) {
			assertEquals(1, h.getLevel());
			assertEquals("offset must point at the heading text", h.getTitle(), content.substring(h.getStart(), h.getStart() + h.getTitle().length()));
			assertTrue(PageIndexUtil.isHeadingLineAt(content, h.getStart()));
		}
		assertFalse(PageIndexUtil.isHeadingLineAt(content, content.indexOf("Mark hesitated.")));
		assertFalse(PageIndexUtil.isHeadingLineAt(content, content.indexOf("\"Chapter two")));
		assertFalse(PageIndexUtil.isHeadingLineAt(content, content.indexOf("Part of me")));
		assertFalse(PageIndexUtil.isHeadingLineAt(content, content.indexOf("Section 3 of")));
		assertFalse(PageIndexUtil.isHeadingLineAt(content, content.indexOf("Introduction to the guild")));
		assertFalse("all-caps line inside a paragraph run (no blank neighbour)", PageIndexUtil.isHeadingLineAt(content, content.indexOf("STOP\n")));
	}

	@Test
	public void partsAndChaptersNestAndPrintedTocIsDropped() {
		StringBuilder sb = new StringBuilder();
		/// A printed table of contents at the front: heading-looking lines with no bodies.
		sb.append("Contents\n\nPrologue\nPart One\nChapter 1\nChapter 2\nPart Two\nChapter 3\n\n");
		String body = "The wind came off the moor and rattled every shutter in the village until dawn.\n";
		sb.append("\nPrologue\n\n").append(body.repeat(8));
		sb.append("\nPart One\n\n");
		sb.append("\nChapter 1\n\n").append(body.repeat(8));
		sb.append("\nChapter 2\n\n").append(body.repeat(8));
		sb.append("\nPart Two\n\n");
		sb.append("\nChapter 3\n\n").append(body.repeat(8));
		String content = sb.toString();
		List<HeadingLine> hs = PageIndexUtil.selectPlainHeadings(content);
		List<String> got = new ArrayList<>();
		for(HeadingLine h : hs) {
			got.add(h.getTitle() + "@" + h.getLevel());
		}
		int bodyStart = content.indexOf("\nPrologue\n\n");
		for(HeadingLine h : hs) {
			assertTrue("printed-TOC line kept: " + got, h.getStart() > bodyStart);
		}
		assertEquals(List.of("Prologue@1", "Part One@1", "Chapter 1@2", "Chapter 2@2", "Part Two@1", "Chapter 3@2"), got);
	}

	@Test
	public void bareNumeralHeadingsWithPrologue() {
		String body = "Smoke hung over the river and the ferrymen waited for a signal that never came.\n";
		StringBuilder sb = new StringBuilder("Prologue\n\n").append(body.repeat(5));
		for(String n : new String[] {"I", "II", "III", "IV"}) {
			sb.append("\n").append(n).append("\n\n").append(body.repeat(5));
		}
		List<HeadingLine> hs = PageIndexUtil.selectPlainHeadings(sb.toString());
		List<String> got = new ArrayList<>();
		for(HeadingLine h : hs) {
			got.add(h.getTitle());
		}
		assertEquals(List.of("Prologue", "I", "II", "III", "IV"), got);
	}

	@Test
	public void plainProseHasNoHeadings() {
		/// Dialogue, short sentences, and a couple of keyword-ish lines: none qualify, so the LLM-only path runs.
		StringBuilder sb = new StringBuilder();
		for(int i = 0; i < 30; i++) {
			sb.append("\"Where are you going?\" he asked.\n");
			sb.append("She shrugged.\n\n");
			sb.append("The tram rattled past the market and the vendors packed their crates for the night.\n\n");
		}
		sb.append("Book a table for two.\n\nPart of the problem was the rain.\n\nTHE END.\n");
		assertTrue(PageIndexUtil.selectPlainHeadings(sb.toString()).isEmpty());
	}

	@Test
	public void tooFewOrClusteredHeadingsAreNotUsed() {
		String body = "The archive smelled of dust and lamp oil and nobody had opened it in years.\n";
		/// Only two headings.
		String two = "Chapter 1\n\n" + body.repeat(10) + "\nChapter 2\n\n" + body.repeat(10);
		assertTrue(PageIndexUtil.selectPlainHeadings(two).isEmpty());
		/// Three headings, all in the first tenth of the document: not spread across it.
		String clustered = "Chapter 1\n\n" + body + "\nChapter 2\n\n" + body + "\nChapter 3\n\n" + body.repeat(60);
		assertTrue(PageIndexUtil.selectPlainHeadings(clustered).isEmpty());
	}
}
