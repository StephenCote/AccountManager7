package org.cote.accountmanager.objects.tests;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.LoggerContext;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.LoggerConfig;
import org.cote.accountmanager.exceptions.FactoryException;
import org.cote.accountmanager.io.OrganizationContext;
import org.cote.accountmanager.io.ParameterList;
import org.cote.accountmanager.io.Query;
import org.cote.accountmanager.io.QueryResult;
import org.cote.accountmanager.io.QueryUtil;
import org.cote.accountmanager.io.db.StatementUtil;
import org.cote.accountmanager.io.file.FileSearch;
import org.cote.accountmanager.model.field.FieldEnumType;
import org.cote.accountmanager.record.BaseRecord;
import org.cote.accountmanager.record.LooseRecord;
import org.cote.accountmanager.record.RecordDeserializerConfig;
import org.cote.accountmanager.record.RecordFactory;
import org.cote.accountmanager.schema.FieldNames;
import org.cote.accountmanager.schema.FieldSchema;
import org.cote.accountmanager.schema.ModelNames;
import org.cote.accountmanager.schema.ModelSchema;
import org.cote.accountmanager.schema.type.OrderEnumType;
import org.cote.accountmanager.util.JSONUtil;
import org.junit.Before;
import org.junit.Test;

/// KI-118: io.query.sort is a list of io.sort {field, order} entries. StatementUtil.getSortClause renders an entry
/// only for a sortable, column-backed field of the query type (through DBUtil.getColumnName, direction from the enum),
/// and logs + drops anything else. These tests run against the live test DB as a fresh NON-admin user and assert on
/// the generated SQL as well as on the rows.
public class TestQuerySort extends BaseTest {

	private BaseRecord testUser;
	private long groupId;
	/// name -> description. Expected order for (description ASC, name DESC): a/n4, a/n2, b/n5, b/n3, b/n1, c/n6
	private static final String[][] ROWS = new String[][] {
		{"n1", "b"}, {"n2", "a"}, {"n3", "b"}, {"n4", "a"}, {"n5", "b"}, {"n6", "c"}
	};
	private static final List<String> EXPECTED_DESC_ASC_NAME_DESC = Arrays.asList("n4", "n2", "n5", "n3", "n1", "n6");
	private String suffix;

	private static final class LogCapture implements AutoCloseable {
		private final List<String> lines = new CopyOnWriteArrayList<>();
		private final LoggerConfig root;
		private final AbstractAppender appender;
		private final String tag;
		LogCapture(String tag) {
			this.tag = tag;
			LoggerContext ctx = (LoggerContext) LogManager.getContext(false);
			root = ctx.getConfiguration().getRootLogger();
			appender = new AbstractAppender(tag, null, null, true, null) {
				@Override
				public void append(LogEvent event) {
					lines.add(event.getLoggerName() + " | " + event.getMessage().getFormattedMessage());
				}
			};
			appender.start();
			root.addAppender(appender, Level.WARN, null);
		}
		List<String> rejections() {
			return lines.stream().filter(l -> l.contains("Rejected sort entry")).collect(Collectors.toList());
		}
		@Override
		public void close() {
			root.removeAppender(tag);
			appender.stop();
		}
	}

	@Override
	@Before
	public void setup() {
		super.setup();
		OrganizationContext oc = getTestOrganization("/Development/QuerySort");
		testUser = getCreateUser("querySortUser", oc);
		assertNotNull("Test user is null", testUser);
		suffix = UUID.randomUUID().toString().substring(0, 8);
		String path = "~/QuerySort-" + suffix;
		try {
			for(String[] r : ROWS) {
				ParameterList plist = ParameterList.newParameterList(FieldNames.FIELD_PATH, path);
				plist.parameter(FieldNames.FIELD_NAME, r[0]);
				BaseRecord d = ioContext.getFactory().newInstance(ModelNames.MODEL_DATA, testUser, null, plist);
				d.set(FieldNames.FIELD_DESCRIPTION, r[1]);
				BaseRecord created = ioContext.getAccessPoint().create(testUser, d);
				assertNotNull("Failed to create " + r[0], created);
				if(groupId == 0L) {
					BaseRecord full = ioContext.getAccessPoint().findByObjectId(testUser, ModelNames.MODEL_DATA, created.get(FieldNames.FIELD_OBJECT_ID));
					groupId = full.get(FieldNames.FIELD_GROUP_ID);
				}
			}
		} catch (FactoryException | org.cote.accountmanager.exceptions.FieldException | org.cote.accountmanager.exceptions.ValueException | org.cote.accountmanager.exceptions.ModelNotFoundException e) {
			logger.error(e);
			fail(e.getMessage());
		}
		assertTrue("groupId", groupId > 0L);
	}

	private Query groupQuery() {
		Query q = QueryUtil.createQuery(ModelNames.MODEL_DATA, FieldNames.FIELD_GROUP_ID, groupId);
		q.setRequest(new String[] {FieldNames.FIELD_ID, FieldNames.FIELD_NAME, FieldNames.FIELD_DESCRIPTION, FieldNames.FIELD_GROUP_ID, FieldNames.FIELD_ORGANIZATION_ID});
		q.setCache(false);
		return q;
	}

	private List<String> names(QueryResult qr) {
		assertNotNull("QueryResult is null", qr);
		return Arrays.stream(qr.getResults()).map(r -> (String)r.get(FieldNames.FIELD_NAME)).collect(Collectors.toList());
	}

	private static String orderByOf(String sql) {
		Matcher m = Pattern.compile("ORDER BY (.*?)( LIMIT .*)?$").matcher(sql);
		return m.find() ? m.group(1).trim() : null;
	}

	@Test
	public void multiKeyMixedDirectionOrdersRowsExactly() {
		Query q = groupQuery();
		q.addSort(FieldNames.FIELD_DESCRIPTION, OrderEnumType.ASCENDING).addSort(FieldNames.FIELD_NAME, OrderEnumType.DESCENDING);
		String sql = q.toSelect();
		logger.info("multi-key SQL: " + sql);
		String ob = orderByOf(sql);
		assertNotNull("No ORDER BY in " + sql, ob);
		assertTrue("ORDER BY must be description ASC, name DESC: " + ob, ob.matches("\\w+\\.description ASC, \\w+\\.name DESC"));
		List<String> got = names(ioContext.getAccessPoint().list(testUser, q));
		assertEquals("Exact multi-key order", EXPECTED_DESC_ASC_NAME_DESC, got);

		/// Reverse both keys: description DESC, name ASC -> c/n6, b/n1, b/n3, b/n5, a/n2, a/n4
		Query q2 = groupQuery();
		q2.addSort(FieldNames.FIELD_DESCRIPTION, OrderEnumType.DESCENDING).addSort(FieldNames.FIELD_NAME, OrderEnumType.ASCENDING);
		assertEquals(Arrays.asList("n6", "n1", "n3", "n5", "n2", "n4"), names(ioContext.getAccessPoint().list(testUser, q2)));
	}

	/// Field names on data.data with the given property, discovered from the schema so the test fails loudly if the
	/// model changes rather than silently testing nothing.
	private String findField(java.util.function.Predicate<FieldSchema> p, String label) {
		ModelSchema ms = RecordFactory.getSchema(ModelNames.MODEL_DATA);
		for(FieldSchema fs : ms.getFields()) {
			if(p.test(fs)) {
				return fs.getName();
			}
		}
		fail("data.data has no " + label + " field to probe");
		return null;
	}

	@Test
	public void hostileAndNonColumnEntriesRenderNothingAndAreLogged() {
		String virtualF = findField(FieldSchema::isVirtual, "virtual");
		String ephemeralF = findField(FieldSchema::isEphemeral, "ephemeral");
		String foreignF = findField(fs -> fs.isForeign() && !fs.isVirtual() && !fs.isEphemeral(), "foreign");
		String blobF = findField(fs -> "blob".equalsIgnoreCase(fs.getType()) && !fs.isVirtual() && !fs.isEphemeral(), "blob");
		String listF = findField(fs -> "list".equalsIgnoreCase(fs.getType()) && !fs.isVirtual() && !fs.isEphemeral(), "list");
		logger.info("Probing virtual=" + virtualF + " ephemeral=" + ephemeralF + " foreign=" + foreignF + " blob=" + blobF + " list=" + listF);

		/// Referenced fields: data.data may not carry one, so probe a model that does (common.attributeList.attributes).
		String refModel = null;
		String refField = null;
		for(String m : new String[] {ModelNames.MODEL_DATA, ModelNames.MODEL_GROUP, ModelNames.MODEL_USER, ModelNames.MODEL_PERSON}) {
			for(FieldSchema fs : RecordFactory.getSchema(m).getFields()) {
				if(fs.isReferenced()) { refModel = m; refField = fs.getName(); break; }
			}
			if(refField != null) break;
		}
		assertNotNull("No model with a referenced field found to probe", refField);
		assertEquals("not column-backed", StatementUtil.getSortRejection(refModel, refField));

		String[] hostile = new String[] {
			"name; drop table x",
			"id desc,(select 1)",
			"notAFieldOfDataData",
			"Name",
			"",
			virtualF, ephemeralF, foreignF, blobF, listF
		};
		String defaultClause;
		{
			Query plain = groupQuery();
			defaultClause = orderByOf(plain.toSelect());
			logger.info("Model default ORDER BY: " + defaultClause);
		}
		for(String h : hostile) {
			assertNotNull("Must be rejected: '" + h + "'", StatementUtil.getSortRejection(ModelNames.MODEL_DATA, h));
			Query q = groupQuery();
			q.addSort(h, OrderEnumType.DESCENDING);
			String sql;
			List<String> rej;
			try (LogCapture cap = new LogCapture("sortCapture-" + UUID.randomUUID())) {
				sql = q.toSelect();
				rej = cap.rejections();
			}
			logger.info("hostile '" + h + "' -> " + sql);
			assertFalse("Input text leaked into SQL for '" + h + "': " + sql, h.length() > 0 && !h.equals("Name") && sql.contains(h));
			assertFalse("drop leaked: " + sql, sql.toLowerCase().contains("drop"));
			assertFalse("subselect leaked: " + sql, sql.toLowerCase().contains("select 1"));
			/// Only the model default (data.data sorts by name ASC) may appear, never a DESC from the hostile entry.
			assertEquals("ORDER BY for '" + h + "' must fall back to the model default", defaultClause, orderByOf(sql));
			assertEquals("Exactly one rejection logged for '" + h + "': " + rej, 1, rej.size());
		}
		/// null field
		assertEquals("empty field", StatementUtil.getSortRejection(ModelNames.MODEL_DATA, null));

		/// A hostile entry next to a valid one: the valid one still renders, alone.
		Query mixed = groupQuery();
		mixed.addSort("id desc,(select 1)", OrderEnumType.ASCENDING).addSort(FieldNames.FIELD_NAME, OrderEnumType.DESCENDING);
		String mob = orderByOf(mixed.toSelect());
		assertTrue("Only name DESC may render: " + mob, mob.matches("\\w+\\.name DESC"));
		List<String> got = names(ioContext.getAccessPoint().list(testUser, mixed));
		assertEquals(Arrays.asList("n6", "n5", "n4", "n3", "n2", "n1"), got);
	}

	@Test
	public void restShapedQueryDeserializesSortListAndAlwaysLimits() {
		/// The /rest/model/search body shape: sort entries carry no schema (typed from baseModel), no "order" field at all.
		String json = "{\"schema\":\"io.query\",\"type\":\"data.data\",\"cache\":false,\"startRecord\":0,\"recordCount\":3,"
			+ "\"request\":[\"id\",\"name\",\"description\",\"groupId\",\"organizationId\"],"
			+ "\"fields\":[{\"name\":\"groupId\",\"comparator\":\"equals\",\"value\":" + groupId + "}],"
			+ "\"sort\":[{\"field\":\"description\",\"order\":\"ascending\"},{\"field\":\"name\",\"order\":\"descending\"},{\"field\":\"name; drop table x\",\"order\":\"descending\"}]}";
		BaseRecord imp = JSONUtil.importObject(json, LooseRecord.class, RecordDeserializerConfig.getFilteredModule());
		assertNotNull("io.query did not deserialize", imp);
		Query q = new Query(imp);
		List<BaseRecord> sorts = q.getSort();
		assertEquals("three sort entries deserialized", 3, sorts.size());
		assertEquals(ModelNames.MODEL_SORT, sorts.get(0).getSchema());
		String sql = q.toSelect();
		logger.info("REST-shaped SQL: " + sql);
		assertTrue("LIMIT must apply with no order field: " + sql, sql.contains(" LIMIT 3 OFFSET 0"));
		assertTrue(orderByOf(sql).matches("\\w+\\.description ASC, \\w+\\.name DESC"));
		assertFalse(sql.toLowerCase().contains("drop"));
		assertEquals(EXPECTED_DESC_ASC_NAME_DESC.subList(0, 3), names(ioContext.getAccessPoint().list(testUser, q)));
	}

	@Test
	public void cacheKeyTracksTheWholeSortList() {
		Query a = groupQuery();
		a.addSort("description", OrderEnumType.ASCENDING).addSort("name", OrderEnumType.DESCENDING);
		Query b = groupQuery();
		b.addSort("description", OrderEnumType.ASCENDING);
		Query c = groupQuery();
		c.addSort("description", OrderEnumType.ASCENDING).addSort("name", OrderEnumType.ASCENDING);
		Query d = groupQuery();
		d.addSort("name", OrderEnumType.DESCENDING).addSort("description", OrderEnumType.ASCENDING);
		Query e = groupQuery();
		e.setRandomOrder(true);
		Query same = groupQuery();
		same.addSort("description", OrderEnumType.ASCENDING).addSort("name", OrderEnumType.DESCENDING);
		Query none = groupQuery();

		List<String> keys = Arrays.asList(a.key(), b.key(), c.key(), d.key(), e.key(), none.key());
		logger.info("keys: " + keys);
		assertEquals("All distinct sort lists must have distinct keys: " + keys, keys.size(), keys.stream().distinct().count());
		assertEquals("An equal list must give the same key", a.key(), same.key());
		assertEquals("Key must be stable", a.key(), a.key());

		/// addSort after key() must release the cached key
		String before = b.key();
		b.addSort("name", OrderEnumType.DESCENDING);
		assertNotEquals(before, b.key());
		assertEquals(a.key(), b.key());
	}

	@Test
	public void randomOrderStillWorks() {
		Query q = groupQuery();
		q.setRandomOrder(true);
		q.addSort(FieldNames.FIELD_NAME, OrderEnumType.ASCENDING);
		String sql = q.toSelect();
		logger.info("random SQL: " + sql);
		assertEquals("randomOrder takes precedence", "random()", orderByOf(sql));
		List<String> got = names(ioContext.getAccessPoint().list(testUser, q));
		assertEquals(6, got.size());
		assertEquals(Arrays.asList("n1", "n2", "n3", "n4", "n5", "n6"), got.stream().sorted().collect(Collectors.toList()));
	}

	@Test
	public void fileSearchSortsOnMultipleKeysWithDirection() throws Exception {
		List<BaseRecord> recs = new ArrayList<>();
		for(String[] r : ROWS) {
			BaseRecord d = RecordFactory.newInstance(ModelNames.MODEL_DATA, new String[] {FieldNames.FIELD_NAME, FieldNames.FIELD_DESCRIPTION});
			d.set(FieldNames.FIELD_NAME, r[0]);
			d.set(FieldNames.FIELD_DESCRIPTION, r[1]);
			recs.add(d);
		}
		Query q = new Query(ModelNames.MODEL_DATA);
		q.addSort("description", OrderEnumType.ASCENDING).addSort("name", OrderEnumType.DESCENDING).addSort("id desc,(select 1)", OrderEnumType.ASCENDING);
		BaseRecord[] out = FileSearch.sortRecords(q, recs.toArray(new BaseRecord[0]));
		assertEquals(EXPECTED_DESC_ASC_NAME_DESC, Arrays.stream(out).map(r -> (String)r.get(FieldNames.FIELD_NAME)).collect(Collectors.toList()));

		Query q2 = new Query(ModelNames.MODEL_DATA);
		q2.addSort("name", OrderEnumType.DESCENDING);
		BaseRecord[] out2 = FileSearch.sortRecords(q2, recs.toArray(new BaseRecord[0]));
		assertEquals(Arrays.asList("n6", "n5", "n4", "n3", "n2", "n1"), Arrays.stream(out2).map(r -> (String)r.get(FieldNames.FIELD_NAME)).collect(Collectors.toList()));
	}

	@Test
	public void sortableTypesAreScalarOnly() {
		assertNull(StatementUtil.getSortRejection(ModelNames.MODEL_DATA, FieldNames.FIELD_NAME));
		assertNull(StatementUtil.getSortRejection(ModelNames.MODEL_DATA, FieldNames.FIELD_ID));
		assertNull(StatementUtil.getSortRejection(ModelNames.MODEL_DATA, FieldNames.FIELD_CREATED_DATE));
		assertNotNull(StatementUtil.getSortRejection("no.such.model", FieldNames.FIELD_NAME));
		assertNotNull(StatementUtil.getSortRejection(null, FieldNames.FIELD_NAME));
		/// Sanity: the type check is what refuses a column-backed but non-scalar field.
		assertTrue(FieldEnumType.valueOf("BLOB") == FieldEnumType.BLOB);
	}

	/// Security review of KI-118 (B1, 2026-12-30): io.query.alias is an ephemeral string the REST body can set, and
	/// StatementUtil.getAlias returned it raw into "FROM table alias", every "alias.column", and the sort clause.
	/// A client alias that is not a plain identifier must never reach SQL; the query still runs on a generated alias.
	@Test
	public void clientAliasIsNeverSplicedIntoSql() {
		String probe = "dada9 /*aliasprobe*/ CROSS JOIN A7_data_data_0_1 zz";
		String json = "{\"schema\":\"io.query\",\"type\":\"data.data\",\"cache\":false,\"alias\":\"" + probe + "\","
			+ "\"request\":[\"id\",\"name\",\"description\",\"groupId\",\"organizationId\"],"
			+ "\"fields\":[{\"name\":\"groupId\",\"comparator\":\"equals\",\"value\":" + groupId + "}],"
			+ "\"sort\":[{\"field\":\"name\",\"order\":\"descending\"}]}";
		BaseRecord imp = JSONUtil.importObject(json, LooseRecord.class, RecordDeserializerConfig.getFilteredModule());
		assertNotNull("io.query did not deserialize", imp);
		Query q = new Query(imp);
		/// Precondition: the hostile alias really did arrive on the query (otherwise this test proves nothing).
		assertEquals("alias reached the query", probe, q.get(FieldNames.FIELD_ALIAS));
		String sql = q.toSelect();
		logger.info("hostile alias SQL: " + sql);
		assertFalse("alias text leaked into SQL: " + sql, sql.contains("aliasprobe"));
		assertFalse("CROSS JOIN leaked into SQL: " + sql, sql.toUpperCase().contains("CROSS JOIN"));
		assertTrue("ORDER BY still renders on the generated alias: " + sql, orderByOf(sql).matches("\\w+\\.name DESC"));
		assertEquals(Arrays.asList("n6", "n5", "n4", "n3", "n2", "n1"), names(ioContext.getAccessPoint().list(testUser, q)));

		/// A plain identifier alias is harmless and still honoured.
		Query ok = groupQuery();
		ok.setValue(FieldNames.FIELD_ALIAS, "myalias");
		assertTrue("identifier alias kept: " + ok.toSelect(), ok.toSelect().contains(" myalias"));
	}

	/// Security review F1: the cache key joined raw entry text with ':' and '|', so one entry whose text contains them
	/// collided with a two-entry list (and the rejected one would be served the valid one's cached page or vice versa).
	@Test
	public void cacheKeyCannotBeForgedByEntryText() {
		Query forged = groupQuery();
		forged.addSort("name:asc|id", OrderEnumType.DESCENDING);
		Query real = groupQuery();
		real.addSort("name", OrderEnumType.ASCENDING).addSort("id", OrderEnumType.DESCENDING);
		assertNotEquals("forged entry text must not reproduce another list's key", QueryUtil.sortKey(real), QueryUtil.sortKey(forged));
		assertNotEquals(real.key(), forged.key());
	}

	/// Security review F4: setRandomOrder must release a memoized key like addSort / setSort / clearSort do.
	@Test
	public void setRandomOrderReleasesTheKey() {
		Query q = groupQuery();
		q.addSort("name", OrderEnumType.ASCENDING);
		String before = q.key();
		q.setRandomOrder(true);
		assertNotEquals("random and sorted variants must not share a key", before, q.key());
		q.setRandomOrder(false);
		assertEquals(before, q.key());
	}

	/// Security review F2: a rejected entry is logged without control characters (no forged log lines), and a body with
	/// many junk entries logs a bounded number of lines, not one per entry.
	@Test
	public void rejectionLoggingIsSanitizedAndBounded() {
		Query q = groupQuery();
		q.addSort("x\n[INFO ] forged AUDIT PERMIT line", OrderEnumType.ASCENDING);
		for(int i = 0; i < 200; i++) {
			q.addSort("junk" + i + ";", OrderEnumType.ASCENDING);
		}
		List<String> lines;
		try (LogCapture cap = new LogCapture("sortCapture-" + UUID.randomUUID())) {
			q.toSelect();
			lines = cap.rejections();
		}
		logger.info("rejection lines: " + lines.size() + " first=" + (lines.isEmpty() ? "" : lines.get(0)));
		assertFalse("no rejection logged at all", lines.isEmpty());
		assertTrue("rejection logging must be bounded, got " + lines.size(), lines.size() <= 11);
		for(String l : lines) {
			assertFalse("control character in a log line: " + l, l.chars().anyMatch(c -> c < 0x20));
		}
		assertTrue("the total count must still be reported: " + lines, lines.stream().anyMatch(l -> l.contains("201")));
	}

	/// Security review F5: a null element in the sort list, an entry with a null field, and records missing (or null on)
	/// the sort key must not throw, in SQL rendering, the cache key, or FileSearch.
	@Test
	public void nullEntriesAndMissingValuesDoNotThrow() throws Exception {
		Query q = groupQuery();
		q.getSort().add(null);
		q.addSort(null, OrderEnumType.ASCENDING);
		q.addSort("name", OrderEnumType.ASCENDING);
		String key = q.key();
		assertNotNull(key);
		String sql = q.toSelect();
		assertTrue("the valid entry still renders: " + sql, orderByOf(sql).matches("\\w+\\.name ASC"));

		List<BaseRecord> recs = new ArrayList<>();
		String[][] rows = new String[][] {{"m1", null}, {"m2", "b"}, {"m3", null}, {"m4", "a"}, {"m5", "c"}, {"m6", null}, {"m7", "a"}};
		for(String[] r : rows) {
			BaseRecord d;
			if(r[1] == null && r[0].equals("m3")) {
				/// the field is absent entirely
				d = RecordFactory.newInstance(ModelNames.MODEL_DATA, new String[] {FieldNames.FIELD_NAME});
			}
			else {
				d = RecordFactory.newInstance(ModelNames.MODEL_DATA, new String[] {FieldNames.FIELD_NAME, FieldNames.FIELD_DESCRIPTION});
				d.set(FieldNames.FIELD_DESCRIPTION, r[1]);
			}
			d.set(FieldNames.FIELD_NAME, r[0]);
			recs.add(d);
		}
		Query fq = new Query(ModelNames.MODEL_DATA);
		fq.getSort().add(null);
		fq.addSort("description", OrderEnumType.ASCENDING).addSort("name", OrderEnumType.ASCENDING);
		BaseRecord[] out = FileSearch.sortRecords(fq, recs.toArray(new BaseRecord[0]));
		/// Missing / null sorts as the smallest value: first ascending.
		assertEquals(Arrays.asList("m1", "m3", "m6", "m4", "m7", "m2", "m5"),
			Arrays.stream(out).map(r -> (String)r.get(FieldNames.FIELD_NAME)).collect(Collectors.toList()));
	}
}
