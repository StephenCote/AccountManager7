package org.cote.accountmanager.objects.tests;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.lang.reflect.Proxy;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.cote.accountmanager.data.security.UserPrincipal;
import org.cote.accountmanager.io.OrganizationContext;
import org.cote.accountmanager.record.BaseRecord;
import org.cote.accountmanager.schema.AccessSchema;
import org.cote.accountmanager.schema.FieldNames;
import org.cote.accountmanager.schema.type.OrganizationEnumType;
import org.cote.accountmanager.schema.type.RoleEnumType;
import org.cote.accountmanager.util.AdminMaintenanceUtil;
import org.cote.accountmanager.util.JSONUtil;
import org.cote.accountmanager.util.ServerConfigUtil;
import org.cote.accountmanager.util.SystemCheckUtil;
import org.cote.rest.services.SystemCheckService;
import org.cote.service.util.ServiceUtil;
import org.junit.Before;
import org.junit.Test;

import jakarta.servlet.ServletContext;
import jakarta.ws.rs.core.Response;

/// The switch REST contract across ALL SEVEN names, through the real SystemCheckService methods, the real
/// SystemCheckUtil / ServerConfigUtil and the Service7 H2 fixture (TestSystemCheckService's harness). Complements
/// TestSystemCheckService (which pins the 401/403/400 matrix on one name):
///
///  - GET /services: `names` is exactly SERVICE_NAMES in order, every switch a boolean, `propagation` non-empty,
///    canEdit true only for the /System admin;
///  - PUT /service/{name}: a round trip for every one of the seven, each visible at once in GET /services, in the
///    /summary `disabled` list (exactly the off set, never `degraded`) and in the report's `switches` block;
///  - every deployment check row whose service is off reads status=disabled, reason=disabled, latency 0 (no probe);
///  - POST /pageIndex answers disabled (no LLM call) while llm or embedding is off.
///
/// Actors (never the built-in admin as a subject): ssRestAdmin (AccountAdministrators of /Development/ServiceStatus),
/// ssRestPlain (no admin role), ssRestSysAdmin (AccountAdministrators of /System). All seven switches are snapshotted
/// and restored in finally.
public class TestServiceSwitchRest extends BaseTest {

	private static final String ORG = "/Development/ServiceStatus";
	private static final String CLOSED_URL = "http://127.0.0.1:9";

	private final SystemCheckService service = new SystemCheckService();
	private final ServletContext context = initParams(Map.of("sd.server", CLOSED_URL, "face.server", CLOSED_URL,
		"tag.server", CLOSED_URL, "voice.server", CLOSED_URL));

	private BaseRecord admin;
	private BaseRecord plain;
	private BaseRecord sysAdmin;

	@Override
	@Before
	public void setup() {
		super.setup();
		ServiceUtil.clearCache();
		SystemCheckUtil.invalidate();
		OrganizationContext org = getTestOrganization(ORG);
		assertNotNull(org);
		admin = withRole(org, "ssRestAdmin", AccessSchema.ROLE_ACCOUNT_ADMINISTRATOR);
		plain = getCreateUser("ssRestPlain", org);
		assertNotNull(plain);
		OrganizationContext sys = ioContext.getOrganizationContext(OrganizationContext.SYSTEM_ORGANIZATION, OrganizationEnumType.SYSTEM);
		assertTrue(sys.isInitialized());
		sysAdmin = withRole(sys, "ssRestSysAdmin", AccessSchema.ROLE_ACCOUNT_ADMINISTRATOR);
		assertTrue(AdminMaintenanceUtil.isSystemOrganizationAdministrator(sysAdmin, sys.getOrganizationId()));
	}

	private BaseRecord withRole(OrganizationContext o, String userName, String roleName) {
		BaseRecord u = getCreateUser(userName, o);
		assertNotNull(u);
		BaseRecord role = AccessSchema.getSystemRole(roleName, RoleEnumType.USER.toString(), o.getOrganizationId());
		ioContext.getMemberUtil().member(o.getAdminUser(), role, u, null, true);
		assertTrue(ioContext.getMemberUtil().isMember(u, role, null));
		return u;
	}

	private static ServletContext initParams(Map<String, String> params) {
		return (ServletContext) Proxy.newProxyInstance(TestServiceSwitchRest.class.getClassLoader(), new Class<?>[] { ServletContext.class },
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

	private HttpServletRequestMock as(BaseRecord user) {
		String orgPath = (user == sysAdmin ? OrganizationContext.SYSTEM_ORGANIZATION : ORG);
		return new HttpServletRequestMock(new UserPrincipal((String) user.get(FieldNames.FIELD_NAME), orgPath));
	}

	@SuppressWarnings("unchecked")
	private static Map<String, Object> body(Response r) {
		assertNotNull(r);
		assertNotNull(r.getEntity());
		Map<String, Object> m = JSONUtil.importObject(r.getEntity().toString(), LinkedHashMap.class);
		assertNotNull("not JSON: " + r.getEntity(), m);
		return m;
	}

	private void put(String name, boolean enabled) {
		Response r = service.setService(name, "{\"enabled\":" + enabled + "}", as(sysAdmin));
		assertEquals("PUT " + name + "=" + enabled + ": " + r.getEntity(), 200, r.getStatus());
		Map<String, Object> b = body(r);
		assertEquals(name, b.get("name"));
		assertEquals(enabled, b.get("enabled"));
		assertEquals(enabled, ((Map<?, ?>) b.get("switches")).get(name));
	}

	private void restore(Map<String, Boolean> snapshot) {
		Map<String, Boolean> now = ServerConfigUtil.listServiceSwitches();
		for(Map.Entry<String, Boolean> e : snapshot.entrySet()) {
			if(!e.getValue().equals(now.get(e.getKey()))) {
				put(e.getKey(), e.getValue());
			}
		}
		SystemCheckUtil.invalidate();
	}

	@SuppressWarnings("unchecked")
	private static Map<String, Object> row(Map<String, Object> rep, String name) {
		for(Object o : (List<Object>) rep.get("checks")) {
			Map<String, Object> c = (Map<String, Object>) o;
			if(name.equals(c.get("name"))) {
				return c;
			}
		}
		return null;
	}

	@Test
	public void TestServicesPayloadShape() {
		Map<String, Object> sys = body(service.services(as(sysAdmin)));
		assertEquals(Arrays.asList(ServerConfigUtil.SERVICE_NAMES), sys.get("names"));
		Map<?, ?> sw = (Map<?, ?>) sys.get("switches");
		assertEquals(7, sw.size());
		for(String n : ServerConfigUtil.SERVICE_NAMES) {
			assertTrue(n + " is a boolean", sw.get(n) instanceof Boolean);
		}
		assertEquals(Boolean.TRUE, sys.get("canEdit"));
		assertFalse(String.valueOf(sys.get("propagation")).isBlank());
		assertEquals(Boolean.FALSE, body(service.services(as(admin))).get("canEdit"));
		assertEquals(403, service.services(as(plain)).getStatus());
		assertFalse("no URL in the switch payload", service.services(as(sysAdmin)).getEntity().toString().contains("://"));
	}

	@Test
	public void TestEverySwitchRoundTripsAndDrivesSummaryReportAndRows() {
		Map<String, Boolean> snapshot = ServerConfigUtil.listServiceSwitches();
		try {
			for(String n : ServerConfigUtil.SERVICE_NAMES) {
				put(n, false);
			}
			for(String n : ServerConfigUtil.SERVICE_NAMES) {
				/// n ON, every other service OFF.
				put(n, true);
				assertEquals(Boolean.TRUE, ((Map<?, ?>) body(service.services(as(sysAdmin))).get("switches")).get(n));
				SystemCheckUtil.invalidate();
				Map<String, Object> sum = body(service.summary(as(plain), context));
				List<?> disabled = (List<?>) sum.get("disabled");
				List<?> degraded = (List<?>) sum.get("degraded");
				for(String m : ServerConfigUtil.SERVICE_NAMES) {
					if(m.equals(n)) {
						assertFalse(n + " is on, not disabled: " + sum, disabled.contains(m));
					}
					else {
						assertTrue(m + " is off -> disabled (" + n + " on): " + sum, disabled.contains(m));
						assertFalse(m + " is off -> never degraded: " + sum, degraded.contains(m));
					}
				}
				put(n, false);
			}

			/// All off: the report carries `switches` and every mapped check row is disabled with no probe.
			SystemCheckUtil.invalidate();
			Map<String, Object> rep = body(service.runCheck(false, as(sysAdmin), context));
			Map<?, ?> sw = (Map<?, ?>) rep.get("switches");
			assertNotNull("the report carries `switches`", sw);
			for(String n : ServerConfigUtil.SERVICE_NAMES) {
				assertEquals(n, Boolean.FALSE, sw.get(n));
			}
			for(String n : new String[] { "sd", "face", "tag", "voice.tts", "embedding" }) {
				Map<String, Object> c = row(rep, n);
				assertNotNull("report row " + n + ": " + rep.get("checks"), c);
				assertEquals(n + " row: " + c, SystemCheckUtil.STATUS_DISABLED, c.get("status"));
				assertEquals(n + " row reason: " + c, SystemCheckUtil.REASON_DISABLED, c.get("reason"));
				Object lat = c.get("latencyMs");
				if(lat != null) {
					assertEquals(n + " no probe, latency 0: " + c, 0L, ((Number) lat).longValue());
				}
			}
			assertEquals("db is unaffected by the switches", "ok", row(rep, "db").get("status"));
			assertTrue("overall is not degraded by disabled services: " + rep.get("overall"),
				!"fail".equals(String.valueOf(rep.get("overall"))));

			/// Single-row test of a disabled server: disabled, never probed.
			Map<String, Object> one = body(service.testServer("sd", false, as(sysAdmin), context));
			assertEquals(SystemCheckUtil.STATUS_DISABLED, one.get("status"));

			/// Page index dry run: disabled with no LLM call while llm/embedding are off.
			Response pi = service.testPageIndex(as(admin));
			assertEquals(200, pi.getStatus());
			assertEquals(SystemCheckUtil.STATUS_DISABLED, body(pi).get("status"));
		}
		finally {
			restore(snapshot);
		}
	}
}
