package org.cote.accountmanager.olio.llm;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import org.cote.accountmanager.io.IOSystem;
import org.cote.accountmanager.objects.tests.BaseTest;
import org.cote.accountmanager.objects.tests.RequiresService;
import org.cote.accountmanager.objects.tests.olio.OlioTestUtil;
import org.cote.accountmanager.olio.schema.OlioModelNames;
import org.cote.accountmanager.record.BaseRecord;
import org.cote.accountmanager.record.RecordFactory;
import org.cote.accountmanager.schema.FieldNames;
import org.cote.accountmanager.io.ParameterList;
import org.cote.accountmanager.model.field.FieldType;
import org.junit.Test;

/// Summary map-piece sizing (2026-12-28): ChatUtil.summaryChunkChars scales the piece with num_ctx, packPieces
/// fills pieces with whole chunks up to that size (until then a piece was flushed at 300 characters, i.e. about one
/// embedding chunk per map call), and resolveSummarizePrompts carries the picked config's num_ctx onto a COPY of the
/// library contentAnalysis config, never onto the (possibly query-cached) library record itself.
public class TestSummaryChunkSizing extends BaseTest {

	@Test
	public void testChunkCharsScalesWithContext() {
		/// Unknown context = the old fixed ceiling.
		assertEquals(4000, ChatUtil.summaryChunkChars(0, 2000, 4096));
		/// 8K: the same 4000 characters as before.
		assertEquals(4000, ChatUtil.summaryChunkChars(8192, 2000, 4096));
		/// Larger windows scale proportionally while the answer and the prompt still fit.
		assertEquals(16000, ChatUtil.summaryChunkChars(32768, 2000, 4096));
		assertEquals(32000, ChatUtil.summaryChunkChars(65536, 2000, 4096));
		/// 4K with a 4096 max_tokens: the reserve is capped at half the window, and the fit cap wins.
		int small = ChatUtil.summaryChunkChars(4096, 2000, 4096);
		assertTrue("4K piece should be under the 8K size: " + small, small < 4000);
		assertTrue("piece never drops below the floor: " + small, small >= ChatUtil.SUMMARY_MIN_CHARS);
		/// A huge system prompt in a small window is floored rather than going to zero or negative.
		assertEquals(ChatUtil.SUMMARY_MIN_CHARS, ChatUtil.summaryChunkChars(2048, 20000, 4096));
	}

	@Test
	public void testPackPiecesFillsToLimit() {
		String c = "x".repeat(900);
		List<String> texts = new ArrayList<>(Arrays.asList(c, c, c, c, c, c, c, c, c, c));
		/// 10 x 900 chars at 4000: four chunks per piece (4 x (900 + separator) < 4000), not one.
		List<String> p4k = ChatUtil.packPieces(texts, 4000);
		assertEquals(3, p4k.size());
		for (String p : p4k) assertTrue("piece over the limit: " + p.length(), p.length() <= 4000);
		/// At 16000 everything is one piece.
		assertEquals(1, ChatUtil.packPieces(texts, 16000).size());
		/// A single chunk bigger than the limit is kept whole, as its own piece.
		List<String> big = ChatUtil.packPieces(Arrays.asList("a".repeat(5000), "b".repeat(100)), 4000);
		assertEquals(2, big.size());
		assertTrue(big.get(0).startsWith("a".repeat(5000)));
		/// Blank and null chunks are skipped.
		assertEquals(0, ChatUtil.packPieces(Arrays.asList("", null), 4000).size());
	}

	private static BaseRecord copyOf(BaseRecord rec) {
		return rec.copyRecord(rec.getFields().stream().map(FieldType::getName).toArray(String[]::new));
	}

	@RequiresService({"llm"})
	@Test
	public void testPickedContextCarriedOntoCopyOfLibraryConfig() throws Exception {
		BaseRecord user = getCreateUser("testSummaryChunkSizing");
		BaseRecord stored = OlioTestUtil.getChatConfig(user, LLMServiceEnumType.OLLAMA, "SummaryChunkSizing Chat", testProperties);
		assertNotNull("chatConfig is null", stored);

		/// The library contentAnalysis config is what the summary runs on. The test org may not have one (no library
		/// seed); create it the way TestPageIndex does, from the template, and delete it afterwards if this test made it.
		BaseRecord adminUser = orgContext.getAdminUser();
		BaseRecord created = null;
		BaseRecord lib = ChatUtil.getLibraryConfig(user, OlioModelNames.MODEL_CHAT_CONFIG, ChatUtil.DEFAULT_ANALYSIS_CHAT_CONFIG_NAME);
		if (lib == null) {
			BaseRecord chatLibDir = ChatLibraryUtil.getCreateChatConfigLibrary(adminUser);
			assertNotNull("chat config library dir is null", chatLibDir);
			ParameterList plist = ParameterList.newParameterList(FieldNames.FIELD_PATH, chatLibDir.get(FieldNames.FIELD_PATH));
			plist.parameter(FieldNames.FIELD_NAME, ChatUtil.DEFAULT_ANALYSIS_CHAT_CONFIG_NAME);
			BaseRecord nc = IOSystem.getActiveContext().getFactory().newInstance(OlioModelNames.MODEL_CHAT_CONFIG, adminUser, null, plist);
			ChatUtil.applyChatConfigTemplate(nc, ChatUtil.DEFAULT_ANALYSIS_CHAT_CONFIG_NAME);
			nc.set("connection", stored.get("connection"));
			nc.set("serviceType", LLMServiceEnumType.OLLAMA);
			nc.set("model", stored.get("model"));
			created = IOSystem.getActiveContext().getAccessPoint().create(adminUser, nc);
			assertNotNull("could not create the library contentAnalysis config", created);
			lib = ChatUtil.getLibraryConfig(user, OlioModelNames.MODEL_CHAT_CONFIG, ChatUtil.DEFAULT_ANALYSIS_CHAT_CONFIG_NAME);
		}
		try {
		assertNotNull("library contentAnalysis config did not resolve", lib);
		IOSystem.getActiveContext().getReader().populate(lib);
		int libCtxBefore = ChatUtil.numCtx(lib);

		/// A picked config for a 32K model; work on an in-memory copy so nothing is persisted.
		int picked = (libCtxBefore == 32768) ? 24576 : 32768;
		BaseRecord cfg = copyOf(stored);
		BaseRecord opts = cfg.get("chatOptions") != null ? copyOf(cfg.get("chatOptions")) : RecordFactory.newInstance(OlioModelNames.MODEL_CHAT_OPTIONS);
		opts.set("num_ctx", picked);
		cfg.set("chatOptions", opts);

		ChatUtil.SummarizePrompts prompts = ChatUtil.resolveSummarizePrompts(user, null, cfg, null);
		assertNotNull(prompts.chatConfig);
		assertEquals("the picked config's num_ctx is what the map calls run with", picked, ChatUtil.numCtx(prompts.chatConfig));
		int expected = ChatUtil.summaryChunkChars(picked, prompts.mapSystem.length(), ChatUtil.chatOptionInt(prompts.chatConfig, "max_tokens"));
		assertEquals(expected, ChatUtil.summaryPieceChars(prompts, cfg));
		assertTrue("a 24K+ window must give a bigger piece than the 8K size: " + expected, expected > 4000);

		/// The fetched library record (possibly the query cache's shared instance) is untouched.
		assertNotSame(lib, prompts.chatConfig);
		assertEquals("library record num_ctx must not change", libCtxBefore, ChatUtil.numCtx(lib));
		BaseRecord libAgain = ChatUtil.getLibraryConfig(user, OlioModelNames.MODEL_CHAT_CONFIG, ChatUtil.DEFAULT_ANALYSIS_CHAT_CONFIG_NAME);
		IOSystem.getActiveContext().getReader().populate(libAgain);
		assertEquals("re-fetched library num_ctx must not change", libCtxBefore, ChatUtil.numCtx(libAgain));
		}
		finally {
			if (created != null) {
				IOSystem.getActiveContext().getAccessPoint().delete(adminUser, created);
			}
		}
	}
}
