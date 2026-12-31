package org.cote.accountmanager.objects.tests;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;

import org.cote.accountmanager.io.IOSystem;
import org.cote.accountmanager.io.ParameterList;
import org.cote.accountmanager.olio.schema.OlioModelNames;
import org.cote.accountmanager.record.BaseRecord;
import org.cote.accountmanager.schema.FieldNames;
import org.cote.accountmanager.schema.type.MemoryTypeEnumType;
import org.cote.accountmanager.util.MemoryUtil;
import org.junit.Test;

/// KI-117: the pair and person memory layers must select a deterministic set, ordered importance DESC then id DESC.
/// Before the fix both queries were LIMIT n with no ORDER BY, so which rows came back was Postgres heap order.
/// Live DB (memories also write vectors through the configured embedder); fresh non-admin user per run.
public class TestMemoryRecallOrder extends BaseTest {

	private static final Comparator<long[]> IMPORTANCE_THEN_ID = (a, b) -> {
		int c = Long.compare(b[1], a[1]);
		return (c != 0 ? c : Long.compare(b[0], a[0]));
	};

	private BaseRecord makePerson(BaseRecord user, String first) throws Exception {
		ParameterList plist = ParameterList.newParameterList(FieldNames.FIELD_PATH, "~/Characters");
		plist.parameter(FieldNames.FIELD_NAME, first + " " + UUID.randomUUID().toString().substring(0, 6));
		BaseRecord p = IOSystem.getActiveContext().getFactory().newInstance(OlioModelNames.MODEL_CHAR_PERSON, user, null, plist);
		p.set(FieldNames.FIELD_FIRST_NAME, first);
		BaseRecord created = IOSystem.getActiveContext().getAccessPoint().create(user, p);
		assertNotNull("create person " + first, created);
		return created;
	}

	private long[] mem(BaseRecord user, String text, int importance, BaseRecord a, BaseRecord b, String sfx) {
		BaseRecord m = MemoryUtil.createMemory(user, text, text, MemoryTypeEnumType.FACT, importance, "am7://test/order/" + sfx, "order-" + sfx, a, b);
		assertNotNull("memory " + text, m);
		return new long[] {(long) m.get(FieldNames.FIELD_ID), importance};
	}

	private static List<Long> expected(List<long[]> all, int limit) {
		return all.stream().sorted(IMPORTANCE_THEN_ID).limit(limit).map(x -> x[0]).collect(Collectors.toList());
	}

	private static List<Long> ids(List<BaseRecord> recs) {
		List<Long> out = new ArrayList<>();
		for(BaseRecord r : recs) {
			out.add((long) r.get(FieldNames.FIELD_ID));
		}
		return out;
	}

	@Test
	public void pairAndPersonLayersOrderByImportanceThenIdDesc() throws Exception {
		String sfx = UUID.randomUUID().toString().substring(0, 8);
		BaseRecord user = getCreateUser("memOrder" + sfx);
		assertNotNull(user);
		/// Created first, so it has the lowest id: in (other, sys) memories other is person1 and sys is person2,
		/// which exercises searchMemoriesByPerson's second (person2) query.
		BaseRecord other = makePerson(user, "Ilse");
		BaseRecord sys = makePerson(user, "Senna");
		BaseRecord usr = makePerson(user, "Stephen");

		/// Nine pair memories, ties at 9, 5 and 3. Pair limit 4 => the three 9s (newest first), then the 7.
		int[] pairImp = {3, 9, 5, 9, 3, 7, 5, 9, 3};
		List<long[]> pair = new ArrayList<>();
		for(int i = 0; i < pairImp.length; i++) {
			pair.add(mem(user, "pair fact " + i + " " + sfx, pairImp[i], sys, usr, sfx));
		}
		/// Three (other, sys) memories; sys is person2 on these.
		int[] otherImp = {9, 5, 10};
		List<long[]> withOther = new ArrayList<>();
		for(int i = 0; i < otherImp.length; i++) {
			withOther.add(mem(user, "other fact " + i + " " + sfx, otherImp[i], other, sys, sfx));
		}

		List<Long> wantPair = expected(pair, 4);
		List<Long> gotPair = ids(MemoryUtil.searchMemoriesByPersonPair(user, sys, usr, 4));
		logger.info("[MEM-ORDER] pair want=" + wantPair + " got=" + gotPair);
		assertEquals("pair layer: importance DESC, id DESC, limit 4", wantPair, gotPair);
		/// Argument order must not matter (canonicalized).
		assertEquals(wantPair, ids(MemoryUtil.searchMemoriesByPersonPair(user, usr, sys, 4)));

		List<long[]> allSys = new ArrayList<>(pair);
		allSys.addAll(withOther);
		List<Long> wantPerson = expected(allSys, 5);
		List<Long> gotPerson = ids(MemoryUtil.searchMemoriesByPerson(user, sys, 5));
		logger.info("[MEM-ORDER] person want=" + wantPerson + " got=" + gotPerson);
		assertEquals("person layer: merged, de-duplicated, importance DESC, id DESC, limit 5", wantPerson, gotPerson);
	}
}
