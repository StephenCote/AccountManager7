package org.cote.accountmanager.objects.tests;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.util.List;
import java.util.UUID;

import org.cote.accountmanager.io.IOSystem;
import org.cote.accountmanager.io.ParameterList;
import org.cote.accountmanager.olio.llm.Chat;
import org.cote.accountmanager.olio.schema.OlioModelNames;
import org.cote.accountmanager.record.BaseRecord;
import org.cote.accountmanager.record.RecordFactory;
import org.cote.accountmanager.schema.FieldNames;
import org.cote.accountmanager.schema.ModelNames;
import org.cote.accountmanager.schema.type.MemoryTypeEnumType;
import org.cote.accountmanager.util.MemoryUtil;
import org.cote.accountmanager.util.VectorUtil;
import org.junit.Test;

/// Layer 3 recall cutoff (chatConfig.memoryRecallMinSimilarity, 2026-12-31). After KI-119 scoped recall to the
/// caller's own memories, the RRF window was always filled, so unrelated memories were recalled when nothing relevant
/// existed (f03: "Senna grew up on a goat farm" at cosine 0.316 next to the ledger at 0.688). The cutoff keeps only hits
/// with cosine similarity >= the configured value. This is new API, so there is no red run before it; the "no cutoff"
/// half of each assertion shows the behaviour it replaces. Fresh non-admin user per run; live DB + embedder.
public class TestMemoryRecallCutoff extends BaseTest {

	private static final String QUERY = "Where did Senna hide the brass orrery key before the storm?";
	private static final String RELATED = "Senna hid the brass orrery key inside the hollow lighthouse bell before the storm.";
	private static final String UNRELATED_1 = "Bram repaired the mill wheel after the spring flood.";
	private static final String UNRELATED_2 = "Orla prefers her tea without honey.";

	private BaseRecord makePerson(BaseRecord user, String first) throws Exception {
		ParameterList plist = ParameterList.newParameterList(FieldNames.FIELD_PATH, "~/Characters");
		plist.parameter(FieldNames.FIELD_NAME, first + " " + UUID.randomUUID().toString().substring(0, 6));
		BaseRecord p = IOSystem.getActiveContext().getFactory().newInstance(OlioModelNames.MODEL_CHAR_PERSON, user, null, plist);
		p.set(FieldNames.FIELD_FIRST_NAME, first);
		BaseRecord created = IOSystem.getActiveContext().getAccessPoint().create(user, p);
		assertNotNull("create person " + first, created);
		return created;
	}

	@Test
	public void cutoffDropsUnrelatedMemoriesAndKeepsRelatedOnes() throws Exception {
		assertTrue("embedding must be enabled for this test", VectorUtil.isEmbeddingEnabled());
		String sfx = UUID.randomUUID().toString().substring(0, 8);
		BaseRecord user = getCreateUser("memCut" + sfx);
		assertNotNull(user);
		BaseRecord sys = makePerson(user, "Senna");
		BaseRecord usr = makePerson(user, "Stephen");
		long sysId = sys.get(FieldNames.FIELD_ID);
		for(String t : new String[] {UNRELATED_1, UNRELATED_2}) {
			assertNotNull(MemoryUtil.createMemory(user, t, "filler", MemoryTypeEnumType.FACT, 5, "am7://test/cut/" + sfx, "cut-" + sfx, sys, usr));
		}
		double def = Chat.DEFAULT_RECALL_MIN_SIMILARITY;

		/// Only unrelated memories: no cutoff fills the slots with them, the default cutoff recalls nothing.
		List<BaseRecord> none = MemoryUtil.searchMemoriesByPersonAndQuery(user, QUERY, sysId, 2, 0.6, 0.0);
		List<BaseRecord> cut = MemoryUtil.searchMemoriesByPersonAndQuery(user, QUERY, sysId, 2, 0.6, def);
		logger.info("[MEM-CUT] unrelated-only: noCutoff=" + none.size() + " cutoff(" + def + ")=" + cut.size());
		assertEquals("without a cutoff the two unrelated memories fill the slots", 2, none.size());
		assertEquals("with the default cutoff nothing unrelated is recalled", 0, cut.size());

		/// Add the related memory: the cutoff recalls exactly it.
		BaseRecord rel = MemoryUtil.createMemory(user, RELATED, "key", MemoryTypeEnumType.FACT, 5, "am7://test/cut/" + sfx, "cut-" + sfx, sys, usr);
		assertNotNull(rel);
		cut = MemoryUtil.searchMemoriesByPersonAndQuery(user, QUERY, sysId, 2, 0.6, def);
		logger.info("[MEM-CUT] with related: cutoff(" + def + ")=" + cut.stream().map(r -> (long) r.get(FieldNames.FIELD_ID)).toList() + " want " + rel.get(FieldNames.FIELD_ID));
		assertEquals(1, cut.size());
		assertEquals((long) rel.get(FieldNames.FIELD_ID), (long) cut.get(0).get(FieldNames.FIELD_ID));

		/// The DISTINCT wrapper (VectorService's distinct=true path) selects the new similarity column too: it must run and
		/// carry a similarity on every hit. (It orders by vectorReference over the whole organization, not by score, and k
		/// doubles as its score floor; both predate this change, so only the column is asserted here.)
		List<BaseRecord> dv = IOSystem.getActiveContext().getVectorUtil().find(VectorUtil.getOrganizationId(user), null, ModelNames.MODEL_MEMORY,
			new BaseRecord[0], new String[] {ModelNames.MODEL_VECTOR_MEMORY}, RELATED, 5, 0.01, true);
		logger.info("[MEM-CUT] distinct path hits=" + dv.size() + " similarities=" + dv.stream().map(v -> String.valueOf((Object) v.get(VectorUtil.FIELD_SIMILARITY))).toList());
		assertTrue("distinct path returns hits", dv.size() > 0);
		assertTrue("every distinct hit carries a similarity", dv.stream().allMatch(v -> v.get(VectorUtil.FIELD_SIMILARITY) != null));
	}

	@Test
	public void configValueZeroOrUnsetMeansTheRecommendedDefault() throws Exception {
		BaseRecord cfg = RecordFactory.newInstance(OlioModelNames.MODEL_CHAT_CONFIG);
		assertEquals("a new chatConfig carries the recommended default", Chat.DEFAULT_RECALL_MIN_SIMILARITY, (double) cfg.get("memoryRecallMinSimilarity"), 0.0);
		cfg.set("memoryRecallMinSimilarity", 0.0);
		assertEquals("0 (what a pre-existing row reads after the boot DDL patch) means the default", Chat.DEFAULT_RECALL_MIN_SIMILARITY, Chat.getRecallMinSimilarity(cfg), 0.0);
		cfg.set("memoryRecallMinSimilarity", 0.7);
		assertEquals(0.7, Chat.getRecallMinSimilarity(cfg), 0.0);
		cfg.set("memoryRecallMinSimilarity", 0.01);
		assertEquals("a tiny value effectively turns the cutoff off", 0.01, Chat.getRecallMinSimilarity(cfg), 0.0);
		assertEquals(Chat.DEFAULT_RECALL_MIN_SIMILARITY, Chat.getRecallMinSimilarity(null), 0.0);
	}
}
