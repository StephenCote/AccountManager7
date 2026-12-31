package org.cote.accountmanager.objects.tests;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.LoggerContext;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.LoggerConfig;
import org.cote.accountmanager.data.security.UserPrincipal;
import org.cote.accountmanager.io.ParameterList;
import org.cote.accountmanager.record.BaseRecord;
import org.cote.accountmanager.schema.FieldNames;
import org.cote.accountmanager.schema.ModelNames;
import org.cote.accountmanager.util.JSONUtil;
import org.cote.rest.services.ModelService;
import org.cote.service.util.ServiceUtil;
import org.junit.Before;
import org.junit.Test;

import jakarta.ws.rs.core.Response;

/// KI-118 at the REST boundary: POST /rest/model/search takes io.query.sort as a list of {field, order}. A valid
/// multi-key, mixed-direction sort orders the rows exactly; hostile entries are logged, dropped and never reach the
/// SQL (the query falls back to the model default and the table is intact). Real ModelService.search, real
/// AccessPoint/PBAC, real database; the acting user is a fresh non-admin user.
public class TestModelSearchSortRest extends BaseTest {

	private final ModelService service = new ModelService();
	private BaseRecord user;
	private long groupId;
	private static final String[][] ROWS = new String[][] {
		{"n1", "b"}, {"n2", "a"}, {"n3", "b"}, {"n4", "a"}, {"n5", "b"}, {"n6", "c"}
	};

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
					lines.add(event.getMessage().getFormattedMessage());
				}
			};
			appender.start();
			root.addAppender(appender, Level.WARN, null);
		}
		long rejections() {
			return lines.stream().filter(l -> l.contains("Rejected sort entry")).count();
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
		ServiceUtil.clearCache();
		user = getCreateUser("searchSortUser");
		assertNotNull(user);
		String path = "~/SearchSort-" + UUID.randomUUID().toString().substring(0, 8);
		try {
			for(String[] r : ROWS) {
				ParameterList plist = ParameterList.newParameterList(FieldNames.FIELD_PATH, path);
				plist.parameter(FieldNames.FIELD_NAME, r[0]);
				BaseRecord d = ioContext.getFactory().newInstance(ModelNames.MODEL_DATA, user, null, plist);
				d.set(FieldNames.FIELD_DESCRIPTION, r[1]);
				BaseRecord created = ioContext.getAccessPoint().create(user, d);
				assertNotNull("create " + r[0], created);
				if(groupId == 0L) {
					BaseRecord full = ioContext.getAccessPoint().findByObjectId(user, ModelNames.MODEL_DATA, created.get(FieldNames.FIELD_OBJECT_ID));
					groupId = full.get(FieldNames.FIELD_GROUP_ID);
				}
			}
		}
		catch(Exception e) {
			throw new RuntimeException(e);
		}
		assertTrue(groupId > 0L);
	}

	private String body(String sortJson, String extra) {
		return "{\"schema\":\"io.query\",\"type\":\"data.data\",\"cache\":false,\"startRecord\":0,\"recordCount\":20,"
			+ "\"request\":[\"id\",\"name\",\"description\",\"groupId\",\"organizationId\"],"
			+ "\"fields\":[{\"name\":\"groupId\",\"comparator\":\"equals\",\"value\":" + groupId + "},"
			+ "{\"name\":\"organizationId\",\"comparator\":\"equals\",\"value\":" + orgContext.getOrganizationId() + "}]"
			+ (sortJson != null ? ",\"sort\":" + sortJson : "")
			+ (extra != null ? "," + extra : "")
			+ "}";
	}

	@SuppressWarnings("unchecked")
	private List<String> search(String json) {
		HttpServletRequestMock req = new HttpServletRequestMock(new UserPrincipal((String) user.get(FieldNames.FIELD_NAME), organizationPath));
		Response r = service.search(json, req, new HttpServletResponseMock());
		assertEquals("search status", 200, r.getStatus());
		assertNotNull("search returned no body for " + json, r.getEntity());
		Map<String, Object> m = JSONUtil.importObject(r.getEntity().toString(), LinkedHashMap.class);
		List<Map<String, Object>> results = (List<Map<String, Object>>) m.get("results");
		assertNotNull("no results in " + r.getEntity(), results);
		List<String> names = new ArrayList<>();
		for(Map<String, Object> x : results) {
			names.add((String) x.get(FieldNames.FIELD_NAME));
		}
		return names;
	}

	@Test
	public void validMultiKeySortOrdersExactly() {
		List<String> got = search(body("[{\"field\":\"description\",\"order\":\"ascending\"},{\"field\":\"name\",\"order\":\"descending\"}]", null));
		logger.info("description ASC, name DESC -> " + got);
		assertEquals(Arrays.asList("n4", "n2", "n5", "n3", "n1", "n6"), got);

		List<String> got2 = search(body("[{\"field\":\"description\",\"order\":\"descending\"},{\"field\":\"name\",\"order\":\"ascending\"}]", null));
		assertEquals(Arrays.asList("n6", "n1", "n3", "n5", "n2", "n4"), got2);
	}

	@Test
	public void hostileSortEntriesAreDroppedNotInjected() {
		String hostile = "[{\"field\":\"name; drop table A7_data_data_0_1\",\"order\":\"descending\"},"
			+ "{\"field\":\"id desc,(select pg_sleep(5))\",\"order\":\"descending\"},"
			+ "{\"field\":\"groupPath\",\"order\":\"descending\"},"
			+ "{\"field\":\"dataBytesStore\",\"order\":\"descending\"}]";
		long start = System.currentTimeMillis();
		List<String> got;
		long rej;
		try (LogCapture cap = new LogCapture("restSortCapture-" + UUID.randomUUID())) {
			got = search(body(hostile, null));
			rej = cap.rejections();
		}
		long ms = System.currentTimeMillis() - start;
		logger.info("hostile sort -> " + got + " in " + ms + "ms, rejections=" + rej);
		/// Every entry was rejected, so the model default (data.data: name ASC) applies - no DESC from any entry.
		assertEquals(Arrays.asList("n1", "n2", "n3", "n4", "n5", "n6"), got);
		assertTrue("pg_sleep must not have run (" + ms + "ms)", ms < 5000);
		assertTrue("each hostile entry logs a rejection (" + rej + ")", rej >= 4);
		/// The table is intact: the same group still lists all six rows.
		assertEquals(6, search(body(null, null)).size());
	}

	/// Security review of KI-118 (B1, 2026-12-30): io.query.alias is client-settable and was spliced raw into the FROM
	/// clause, every alias.column and the ORDER BY. A non-identifier alias must be replaced, not executed: the search still
	/// returns exactly the caller's six rows in the default order, and the embedded pg_sleep never runs.
	@Test
	public void hostileAliasIsReplacedNotInjected() {
		String alias = "\"alias\":\"dada1, (select pg_sleep(5)) zz\"";
		long start = System.currentTimeMillis();
		List<String> got;
		long rej;
		try (LogCapture cap = new LogCapture("restAliasCapture-" + UUID.randomUUID())) {
			got = search(body("[{\"field\":\"name\",\"order\":\"descending\"}]", alias));
			rej = cap.lines.stream().filter(l -> l.contains("Rejected query alias")).count();
		}
		long ms = System.currentTimeMillis() - start;
		logger.info("hostile alias -> " + got + " in " + ms + "ms, aliasRejections=" + rej);
		assertEquals(Arrays.asList("n6", "n5", "n4", "n3", "n2", "n1"), got);
		assertTrue("pg_sleep must not have run (" + ms + "ms)", ms < 5000);
		assertTrue("the alias rejection is logged (" + rej + ")", rej >= 1);
	}

	@Test
	public void legacySortFieldAndOrderAreIgnored() {
		/// A stale client still sending sortField/order: both are unknown io.query fields now, logged by the
		/// deserializer and ignored. The query still runs (default order), and the text never reaches SQL.
		List<String> got = search(body(null, "\"sortField\":\"name; drop table A7_data_data_0_1\",\"order\":\"descending\""));
		assertEquals(Arrays.asList("n1", "n2", "n3", "n4", "n5", "n6"), got);
		assertEquals(6, search(body(null, null)).size());
	}
}
