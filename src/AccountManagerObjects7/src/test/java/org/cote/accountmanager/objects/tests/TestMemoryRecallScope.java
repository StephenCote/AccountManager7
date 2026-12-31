package org.cote.accountmanager.objects.tests;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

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

/// KI-119: semantic memory recall (Chat Layer 3) must rank only memories the caller can read. Before the fix,
/// MemoryUtil.searchMemories took an org-wide vector window of max(limit*5, 25) hits and only then dropped the
/// hits the caller could not read, so another user's closer matches crowded the caller's own memory out.
///
/// Deterministic regardless of what else is in the test DB: user B stores more than 30 memories whose text IS the
/// query sentence (strictly closer, semantically and by keyword, than A's paraphrase), user A stores one. Earlier
/// runs only add more B-like rows, which can only make the old behaviour fail harder; the scoped search depends on
/// A's freshly created memory group alone. Live DB + the configured embedder; fresh non-admin users per run.
public class TestMemoryRecallScope extends BaseTest {

	private static final String QUERY_SENTENCE =
		"Senna hid the brass orrery key inside the hollow lighthouse bell before the storm.";
	private static final String A_MEMORY =
		"Senna mentioned that the orrery key ended up tucked behind the old chapel organ pipes.";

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
	public void semanticRecallRanksOnlyTheCallersReadableMemories() throws Exception {
		assertTrue("embedding must be enabled for this test (vector support + embedding switch)", VectorUtil.isEmbeddingEnabled());
		String sfx = UUID.randomUUID().toString().substring(0, 8);

		BaseRecord userB = getCreateUser("memScopeB" + sfx);
		assertNotNull(userB);
		BaseRecord bSys = makePerson(userB, "Senna");
		BaseRecord bUsr = makePerson(userB, "Stephen");
		/// 35 > the 30-hit window Layer 3 uses (searchMemoriesByPersonAndQuery limit 2 -> searchMemories limit 6).
		int bCount = 35;
		for(int i = 0; i < bCount; i++) {
			assertNotNull("B memory " + i, MemoryUtil.createMemory(userB, QUERY_SENTENCE, "orrery key (B " + i + ")",
				MemoryTypeEnumType.FACT, 5, "am7://test/scope/" + sfx, "scopeB-" + sfx, bSys, bUsr));
		}

		BaseRecord userA = getCreateUser("memScopeA" + sfx);
		assertNotNull(userA);
		BaseRecord aSys = makePerson(userA, "Senna");
		BaseRecord aUsr = makePerson(userA, "Stephen");
		BaseRecord aMem = MemoryUtil.createMemory(userA, A_MEMORY, "orrery key (A)", MemoryTypeEnumType.FACT, 5,
			"am7://test/scope/" + sfx, "scopeA-" + sfx, aSys, aUsr);
		assertNotNull("A memory", aMem);
		long aMemId = aMem.get(FieldNames.FIELD_ID);

		/// Exactly Chat Layer 3's call shape (Chat.java: semanticLimit 2, threshold 0.6).
		List<BaseRecord> recalled = MemoryUtil.searchMemoriesByPersonAndQuery(userA, QUERY_SENTENCE, (long) aSys.get(FieldNames.FIELD_ID), 2, 0.6);
		logger.info("[MEM-SCOPE] A recalled=" + recalled.stream().map(r -> (long) r.get(FieldNames.FIELD_ID)).toList() + " want " + aMemId);
		assertEquals("A's semantic recall must return A's own memory (and nothing of B's)", 1, recalled.size());
		assertEquals(aMemId, (long) recalled.get(0).get(FieldNames.FIELD_ID));
		assertEquals(A_MEMORY, recalled.get(0).get("content"));

		/// The direct search the layer is built on: every result is A's.
		List<BaseRecord> direct = MemoryUtil.searchMemories(userA, QUERY_SENTENCE, 6, 0.6);
		assertEquals("searchMemories as A returns only A's one memory", 1, direct.size());
		assertEquals(aMemId, (long) direct.get(0).get(FieldNames.FIELD_ID));

		/// And B still finds B's own (the scope is the caller's, not a global narrowing).
		List<BaseRecord> bDirect = MemoryUtil.searchMemories(userB, QUERY_SENTENCE, 6, 0.6);
		assertEquals("searchMemories as B fills its limit with B's own memories", 6, bDirect.size());
		for(BaseRecord r : bDirect) {
			assertEquals("B result owned by B", (long) userB.get(FieldNames.FIELD_ID), (long) r.get(FieldNames.FIELD_OWNER_ID));
		}
	}
}
