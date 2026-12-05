package org.cote.accountmanager.objects.tests;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Proxy;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;

import org.cote.accountmanager.data.security.UserPrincipal;
import org.cote.accountmanager.olio.OlioContext;
import org.cote.accountmanager.olio.OlioContextConfiguration;
import org.cote.accountmanager.olio.WorldUtil;
import org.cote.accountmanager.olio.picturebook.PbOlioContextUtil;
import org.cote.accountmanager.olio.picturebook.PbSeriesUtil;
import org.cote.accountmanager.record.BaseRecord;
import org.cote.accountmanager.schema.FieldNames;
import org.cote.accountmanager.schema.ModelNames;
import org.cote.accountmanager.schema.type.PermissionEnumType;
import org.cote.accountmanager.util.JSONUtil;
import org.cote.rest.services.PictureBookService;
import org.cote.service.util.ServiceUtil;
import org.junit.Before;
import org.junit.Test;

import jakarta.servlet.ServletContext;
import jakarta.ws.rs.core.Response;

/// Series-level style (2026-12-04): the four new routes on PictureBookService - GET/PUT /series/{id}/style,
/// POST /series/{id}/style/lock, POST /{book}/style/clear - through the real service methods -> PbServiceFacade ->
/// real AccessPoint/PBAC -> the real (H2) database, with HttpServletRequestMock + UserPrincipal as
/// TestPictureBookStyleRoutes does. The series fixture goes through POST /series + POST /chapter as the owner
/// (TestPictureBookCoverRoutes' P10-A 7 fixture, which needs the Olio corpus at test.datagen.path). No actor is the
/// admin or the olio principal; the admin is used only to bootstrap the Olio root exactly as that fixture does.
/// outsider is an org member with no Olio role: the series row is not readable to it, so every series route is 404.
///
/// WIRE NOTE: JSONUtil.exportObject is Include.NON_EMPTY, so null / empty values are absent on the wire.
public class TestPictureBookSeriesStyleRoutes extends BaseTest {

	private static final String OWNER_NAME = "pbserstyrtowner";
	private static final String OUTSIDER_NAME = "pbserstyrtoutsider";
	private static final String NIL = "00000000-0000-0000-0000-000000000000";
	private static final String[] DATA_AND_GROUP = new String[] { PermissionEnumType.DATA.toString(), PermissionEnumType.GROUP.toString() };

	private static final Properties TEST_PROPS = loadTestProperties();
	private static final ServletContext DATA_CONTEXT = initParams(dataParams());

	private final PictureBookService service = new PictureBookService();
	private final OlioContextConfiguration olioCfg = new OlioContextConfiguration();

	private BaseRecord admin;
	private BaseRecord olioUser;
	private BaseRecord owner;
	private BaseRecord outsider;
	private long orgId;

	@Override
	@Before
	public void setup() {
		super.setup();
		ServiceUtil.clearCache();
		orgId = orgContext.getOrganizationId();
		admin = orgContext.getAdminUser();
		owner = getCreateUser(OWNER_NAME);
		outsider = getCreateUser(OUTSIDER_NAME);
		assertNotNull(owner);
		assertNotNull(outsider);
		olioUser = ioContext.getFactory().getCreateUser(admin, OlioContext.OLIO_USER_NAME, orgId);
		assertNotNull(olioUser);
		BaseRecord rootDir = ioContext.getPathUtil().makePath(admin, ModelNames.MODEL_GROUP, olioCfg.getBasePath(), "DATA", orgId);
		assertNotNull(rootDir);
		ioContext.getAuthorizationUtil().setEntitlement(admin, olioUser, new BaseRecord[] { rootDir }, new String[] { "Read", "Update", "Create" }, DATA_AND_GROUP);
		assertNotNull(ioContext.getPathUtil().makePath(olioUser, ModelNames.MODEL_GROUP, olioCfg.getUniversePath(), "DATA", orgId));
		assertNotNull(WorldUtil.getCreateWorld(olioUser, olioCfg.getUniversePath(), PbOlioContextUtil.BOOKS_UNIVERSE, new String[0]));
	}

	// ─────────────────────────────── helpers ───────────────────────────────

	private static Properties loadTestProperties() {
		Properties p = new Properties();
		try (InputStream is = ClassLoader.getSystemResourceAsStream("./resource.properties")) {
			if(is != null) {
				p.load(is);
			}
		}
		catch(IOException e) {
			logger.error("Failed to load resource.properties: " + e.getMessage());
		}
		return p;
	}

	private static String dataPath() {
		String s = TEST_PROPS.getProperty("test.datagen.path");
		return (s != null && !s.trim().isEmpty() ? s.trim() : null);
	}

	private static Map<String, String> dataParams() {
		Map<String, String> m = new HashMap<>();
		m.put("datagen.path", dataPath());
		m.put("sd.server.apiType", "SWARM");
		m.put("sd.server", "http://127.0.0.1:1");
		return m;
	}

	private static ServletContext initParams(Map<String, String> params) {
		return (ServletContext) Proxy.newProxyInstance(TestPictureBookSeriesStyleRoutes.class.getClassLoader(),
			new Class<?>[] { ServletContext.class },
			(proxy, method, args) -> {
				if("getInitParameter".equals(method.getName()) && args != null && args.length == 1) {
					return params.get(String.valueOf(args[0]));
				}
				Class<?> rt = method.getReturnType();
				if(rt == boolean.class) return false;
				if(rt == int.class) return 0;
				if(rt == long.class) return 0L;
				if(rt.equals(java.util.Enumeration.class)) return Collections.emptyEnumeration();
				return null;
			});
	}

	private HttpServletRequestMock requestAs(BaseRecord u) {
		return new HttpServletRequestMock(new UserPrincipal((String) u.get(FieldNames.FIELD_NAME), organizationPath));
	}

	private static String json(Object... kv) {
		Map<String, Object> m = new LinkedHashMap<>();
		for(int i = 0; i + 1 < kv.length; i += 2) {
			m.put(String.valueOf(kv[i]), kv[i + 1]);
		}
		return JSONUtil.exportObject(m);
	}

	@SuppressWarnings("unchecked")
	private Map<String, Object> body(Response r) {
		assertNotNull("Response is null", r);
		Object entity = r.getEntity();
		assertNotNull("Response entity is null", entity);
		Map<String, Object> m = JSONUtil.importObject(entity.toString(), LinkedHashMap.class);
		assertNotNull("Response body did not parse as JSON: " + entity, m);
		return m;
	}

	private Map<String, Object> ok(Response r, String what) {
		assertEquals(what + " must be 200, body: " + r.getEntity(), 200, r.getStatus());
		return body(r);
	}

	private void status(Response r, int want, String what) {
		assertEquals(what + ", body: " + r.getEntity(), want, r.getStatus());
	}

	@SuppressWarnings("unchecked")
	private static Map<String, Object> map(Map<String, Object> m, String key) {
		Object o = (m != null ? m.get(key) : null);
		return (o instanceof Map ? (Map<String, Object>) o : Collections.emptyMap());
	}

	@SuppressWarnings("unchecked")
	private static List<Map<String, Object>> list(Map<String, Object> m, String key) {
		Object o = (m != null ? m.get(key) : null);
		return (o instanceof List ? (List<Map<String, Object>>) o : Collections.emptyList());
	}

	private static String str(Map<String, Object> m, String key) {
		Object o = (m != null ? m.get(key) : null);
		return (o != null ? String.valueOf(o) : null);
	}

	// ─────────────────────────────── the case ───────────────────────────────

	@Test
	public void TestSeriesStyleRoutes() {
		assertNotNull("test.datagen.path must be set: POST /series initializes the series world from the Olio corpus", dataPath());
		assertTrue("The Olio corpus is not at " + dataPath(), WorldUtil.isOlioDataPresent(dataPath()));
		String tag = UUID.randomUUID().toString().substring(0, 8);
		String seriesSlug = "pssr-" + tag;
		Map<String, Object> created = ok(service.createSeries(json("seriesSlug", seriesSlug, "title", "Series style routes " + tag),
			requestAs(owner), DATA_CONTEXT), "POST /series");
		String sid = str(created, "seriesObjectId");
		assertNotNull(sid);
		try {
			Map<String, Object> ch = ok(service.createChapter(json("seriesObjectId", sid, "slug", "pssa-" + tag, "title", "Chapter A", "chapter", 1),
				requestAs(owner), DATA_CONTEXT), "POST /chapter");
			String bookA = str(ch, "bookObjectId");
			assertNotNull(bookA);
			ServiceUtil.clearCache();

			/// GET: 401 / 404 / 200 shape.
			status(service.getSeriesStyle(sid, new HttpServletRequestMock()), 401, "GET no principal");
			status(service.getSeriesStyle(NIL, requestAs(owner)), 404, "GET unknown series");
			status(service.getSeriesStyle(sid, requestAs(outsider)), 404, "GET by an org member who cannot read the series");
			Map<String, Object> g0 = ok(service.getSeriesStyle(sid, requestAs(owner)), "GET as owner");
			assertEquals(sid, g0.get("seriesObjectId"));
			assertEquals(Boolean.TRUE, g0.get("canEdit"));
			assertNull("no series style yet (absent on the wire)", g0.get("own"));
			assertEquals("one readable chapter", 1, list(g0, "chapters").size());
			assertEquals(bookA, list(g0, "chapters").get(0).get("bookObjectId"));

			/// PUT: transport 400 → facade 404 → 400 → 200 create.
			status(service.putSeriesStyle(sid, "not json", requestAs(owner)), 400, "PUT malformed body");
			status(service.putSeriesStyle(sid, json("description", "x"), requestAs(outsider)), 404, "PUT outsider");
			status(service.putSeriesStyle(sid, json("nope", "x"), requestAs(owner)), 400, "PUT unknown key");
			status(service.putSeriesStyle(sid, json("description", "x"), new HttpServletRequestMock()), 401, "PUT no principal");
			Map<String, Object> p1 = ok(service.putSeriesStyle(sid, json("description", "Ink and wash", "palette", "slate"), requestAs(owner)), "PUT create");
			assertEquals("SERIES", str(map(p1, "own"), "scope"));
			assertEquals(seriesSlug + "-series-style", str(map(p1, "own"), "name"));
			assertEquals("Ink and wash", str(map(map(p1, "effective"), "fields"), "description"));
			assertEquals("SERIES", str(map(map(p1, "effective"), "origins"), "description"));
			assertEquals("SERIES", str(list(p1, "chain").get(0), "origin"));
			String styleOid = str(map(p1, "own"), "objectId");
			BaseRecord series = PbSeriesUtil.readSeries(owner, sid, orgId);
			BaseRecord ref = series.get("style");
			assertEquals("series.style points at the new style", styleOid, ref.get(FieldNames.FIELD_OBJECT_ID));

			/// The chapter's own style DTO carries the additive fields.
			Map<String, Object> cs = ok(service.getStyle(bookA, requestAs(owner)), "GET chapter style");
			assertEquals(sid, cs.get("seriesObjectId"));
			assertEquals(styleOid, cs.get("seriesStyleObjectId"));
			assertEquals("SERIES", str(map(map(cs, "effective"), "origins"), "description"));

			/// lock: 400 non-boolean → 404 outsider → 200 → PUT 409 → unlock 200.
			status(service.lockSeriesStyle(sid, json("locked", "yes"), requestAs(owner)), 400, "lock non-boolean");
			status(service.lockSeriesStyle(sid, "", requestAs(owner)), 400, "lock no body");
			status(service.lockSeriesStyle(sid, json("locked", true), new HttpServletRequestMock()), 401, "lock no principal");
			status(service.lockSeriesStyle(sid, json("locked", true), requestAs(outsider)), 404, "lock outsider");
			Map<String, Object> l1 = ok(service.lockSeriesStyle(sid, json("locked", true), requestAs(owner)), "lock");
			assertEquals(styleOid, l1.get("lockedBy"));
			status(service.putSeriesStyle(sid, json("palette", "red"), requestAs(owner)), 409, "PUT while locked");
			status(service.putStyle(bookA, json("palette", "red"), requestAs(owner)), 409, "chapter PUT while the series is locked");

			/// clear: allowed under the series lock (only an own lock blocks it).
			status(service.clearStyleOverride(bookA, "not json", requestAs(owner)), 400, "clear malformed");
			status(service.clearStyleOverride(bookA, json("fields", "description"), requestAs(owner)), 400, "clear fields not an array");
			status(service.clearStyleOverride(bookA, "{\"fields\":[1]}", requestAs(owner)), 400, "clear non-string field");
			status(service.clearStyleOverride(bookA, "{}", new HttpServletRequestMock()), 401, "clear no principal");
			status(service.clearStyleOverride(NIL, "{}", requestAs(owner)), 404, "clear unknown book");
			status(service.clearStyleOverride(bookA, "{}", requestAs(outsider)), 404, "clear outsider");
			Map<String, Object> c0 = ok(service.clearStyleOverride(bookA, "{}", requestAs(owner)), "clear without own style");
			assertNull("no own style - nothing created", c0.get("own"));
			ok(service.lockSeriesStyle(sid, json("locked", false), requestAs(owner)), "unlock");
			Map<String, Object> ps = ok(service.putStyle(bookA, json("description", "Chapter A look"), requestAs(owner)), "chapter PUT after unlock");
			assertEquals("BOOK", str(map(map(ps, "effective"), "origins"), "description"));
			status(service.clearStyleOverride(bookA, "{\"fields\":[\"bogus\"]}", requestAs(owner)), 400, "clear unknown field");
			Map<String, Object> c1 = ok(service.clearStyleOverride(bookA, "{\"fields\":[\"description\"]}", requestAs(owner)), "clear description");
			assertEquals("description", String.valueOf(((List<?>) c1.get("cleared")).get(0)));
			assertEquals("Chapter A look", str(map(c1, "previous"), "description"));
			assertEquals("Ink and wash", str(map(map(c1, "effective"), "fields"), "description"));
			ok(service.lockStyle(bookA, json("locked", true), requestAs(owner)), "lock chapter own style");
			status(service.clearStyleOverride(bookA, null, requestAs(owner)), 409, "clear with the own style locked");
			ok(service.lockStyle(bookA, json("locked", false), requestAs(owner)), "unlock chapter own style");

			/// GET after: chapters[] reports the chapter's own style.
			Map<String, Object> g1 = ok(service.getSeriesStyle(sid, requestAs(owner)), "GET after");
			Map<String, Object> a = list(g1, "chapters").get(0);
			assertNotNull(a.get("ownStyleObjectId"));
			assertEquals(Boolean.TRUE, a.get("photorealPinned"));
		}
		finally {
			try {
				PbSeriesUtil.deleteSeries(owner, sid);
			}
			catch(Exception e) {
				logger.error("Cleanup: series " + seriesSlug + ": " + e.getMessage());
			}
		}
	}
}
