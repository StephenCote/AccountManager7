package org.cote.accountmanager.objects.tests;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.cote.accountmanager.io.IOSystem;
import org.cote.accountmanager.io.ParameterList;
import org.cote.accountmanager.olio.schema.OlioModelNames;
import org.cote.accountmanager.record.BaseRecord;
import org.cote.accountmanager.schema.FieldNames;
import org.cote.accountmanager.schema.type.MemoryTypeEnumType;
import org.cote.accountmanager.util.MemoryUtil;
import org.cote.accountmanager.util.VectorUtil;
import org.junit.Test;

/// MemoryUtil.findSemanticDuplicate's VECTOR branch (2026-12-31). From Phase 14 (b397b042) until this date it called
/// a VectorUtil.find overload that searched data.vectorModelStore for vectors referencing the USER record, so it never
/// returned a memory vector and dedup only ever worked through the word-set Jaccard fallback (>= 0.85).
///
/// The new content here is a close paraphrase of the stored memory whose Jaccard is below 0.85 (asserted, so the
/// fallback cannot be what matches) but whose meaning is the same. Red before the fix: null. Fresh non-admin user per
/// run, so earlier runs' memories cannot crowd the window. Live DB + the configured embedder.
public class TestMemoryDedupVector extends BaseTest {

	private static final String STORED = "Senna keeps the brass lighthouse key under the blue flowerpot beside the front door.";
	private static final String PARAPHRASE = "Senna keeps the brass lighthouse key beneath the blue flowerpot by the front door.";
	/// Same sentence, ONE key detail changed (blue -> red): a different fact that must NOT be merged into the stored one (a merge keeps
	/// the stored content, so a false positive loses the new fact).
	private static final String NEAR_MISS = "Senna keeps the brass lighthouse key under the red flowerpot beside the front door.";
	private static final String UNRELATED = "Marcus decided to attack the northern fortress at dawn with forty riders.";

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
	public void vectorBranchFindsAParaphraseJaccardMisses() throws Exception {
		assertTrue("embedding must be enabled for this test", VectorUtil.isEmbeddingEnabled());
		String sfx = UUID.randomUUID().toString().substring(0, 8);
		BaseRecord user = getCreateUser("memDedupV" + sfx);
		assertNotNull(user);
		BaseRecord sys = makePerson(user, "Senna");
		BaseRecord usr = makePerson(user, "Stephen");

		double jaccard = MemoryUtil.jaccardSimilarity(MemoryUtil.tokenize(STORED), MemoryUtil.tokenize(PARAPHRASE));
		logger.info("[MEM-DEDUP] jaccard(stored, paraphrase)=" + jaccard);
		assertTrue("premise: the paraphrase must be below the 0.85 Jaccard fallback (was " + jaccard + ")", jaccard < 0.85);

		BaseRecord mem = MemoryUtil.createMemory(user, STORED, "key location", MemoryTypeEnumType.FACT, 6,
			"am7://test/dedupv/" + sfx, "dedupV-" + sfx, sys, usr);
		assertNotNull("stored memory", mem);
		List<BaseRecord> existing = new ArrayList<>();
		existing.add(mem);

		BaseRecord dup = MemoryUtil.findSemanticDuplicate(user, PARAPHRASE, existing);
		logger.info("[MEM-DEDUP] paraphrase dup=" + (dup == null ? null : dup.get(FieldNames.FIELD_ID)) + " want " + mem.get(FieldNames.FIELD_ID));
		assertNotNull("a close paraphrase must be detected as a duplicate by the vector branch", dup);
		assertEquals((long) mem.get(FieldNames.FIELD_ID), (long) dup.get(FieldNames.FIELD_ID));

		MemoryUtil.searchMemories(user, NEAR_MISS, 1, 60, 0.0); /// logs the near-miss cosine (searchMemories: ... similarities=)
		BaseRecord near = MemoryUtil.findSemanticDuplicate(user, NEAR_MISS, existing);
		logger.info("[MEM-DEDUP] near-miss dup=" + (near == null ? null : near.get(FieldNames.FIELD_ID)));
		assertNull("the same sentence with one key detail changed (red, not blue, flowerpot; cosine 0.921 on 2026-12-31) must not be merged", near);

		assertNull("unrelated content must not be a duplicate", MemoryUtil.findSemanticDuplicate(user, UNRELATED, existing));

		/// A match outside the candidate list (another pair's memory) is not returned.
		assertNull("a match outside existingMemories is not a duplicate",
			MemoryUtil.findSemanticDuplicate(user, PARAPHRASE, new ArrayList<>(List.of(makeOther(user, sfx)))));
	}

	private BaseRecord makeOther(BaseRecord user, String sfx) throws Exception {
		BaseRecord a = makePerson(user, "Orla");
		BaseRecord b = makePerson(user, "Bram");
		BaseRecord other = MemoryUtil.createMemory(user, UNRELATED, "raid", MemoryTypeEnumType.FACT, 5,
			"am7://test/dedupv/" + sfx, "dedupV2-" + sfx, a, b);
		assertNotNull("other memory", other);
		return other;
	}
}
