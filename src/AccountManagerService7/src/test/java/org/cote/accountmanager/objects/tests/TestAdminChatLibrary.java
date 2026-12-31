package org.cote.accountmanager.objects.tests;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.cote.accountmanager.data.security.UserPrincipal;
import org.cote.accountmanager.io.IOSystem;
import org.cote.accountmanager.io.OrganizationContext;
import org.cote.accountmanager.io.Query;
import org.cote.accountmanager.io.QueryUtil;
import org.cote.accountmanager.olio.llm.ChatLibraryUtil;
import org.cote.accountmanager.olio.llm.workflow.ChatWorkflowUtil;
import org.cote.accountmanager.olio.schema.OlioModelNames;
import org.cote.accountmanager.record.BaseRecord;
import org.cote.accountmanager.record.RecordFactory;
import org.cote.accountmanager.schema.AccessSchema;
import org.cote.accountmanager.schema.FieldNames;
import org.cote.accountmanager.schema.type.RoleEnumType;
import org.cote.accountmanager.util.AdminMaintenanceUtil;
import org.cote.accountmanager.util.JSONUtil;
import org.cote.rest.services.AdminService;
import org.cote.service.util.ServiceUtil;
import org.junit.Before;
import org.junit.Test;

import jakarta.ws.rs.core.Response;

/// Admin panel "Chat library" commands (2026-12-24): {@code GET /rest/admin/chat/library/check} and
/// {@code POST /rest/admin/chat/library/repair} (AdminMaintenanceUtil.checkChatLibrary / repairChatLibrary).
///
/// Same pattern and scope limit as TestAdminService: the service is called in-process, so the container's
/// @RolesAllowed is not run here; what is verified is AdminMaintenanceUtil's own role gate (a plain user is
/// 403), the all-organizations gate (a per-organization administrator is 403), that check writes nothing,
/// and that repair fills exactly the legacy gaps. H2, a dedicated organization; the subject is an
/// AccountAdministrators member, never the org admin user (which appears only as the fixture writer, since
/// it owns /Library).
public class TestAdminChatLibrary extends BaseTest {

	private static final String ORG = "/Development/AdminChatLibrary";
	private final AdminService service = new AdminService();
	private OrganizationContext org;
	private BaseRecord acct;
	private BaseRecord plain;

	@Override
	@Before
	public void setup() {
		super.setup();
		ServiceUtil.clearCache();
		org = getTestOrganization(ORG);
		assertNotNull(org);
		acct = getCreateUser("adminChatLibAcct", org);
		assertNotNull(acct);
		BaseRecord role = AccessSchema.getSystemRole(AccessSchema.ROLE_ACCOUNT_ADMINISTRATOR, RoleEnumType.USER.toString(), org.getOrganizationId());
		ioContext.getMemberUtil().member(org.getAdminUser(), role, acct, null, true);
		assertTrue(AdminMaintenanceUtil.isAdministrator(acct, org.getOrganizationId()));
		plain = getCreateUser("adminChatLibPlain", org);
		assertNotNull(plain);
		assertFalse(AdminMaintenanceUtil.isAdministrator(plain, org.getOrganizationId()));
		ChatLibraryUtil.populateDefaults(plain, "http://127.0.0.1:11435", "qwen3:8b", "ollama");
		assertTrue("library seeded", ChatLibraryUtil.isLibraryPopulated(plain));
	}

	@Test
	public void TestPlainUserIsRefused() {
		assertEquals(403, service.checkChatLibrary(false, as(plain)).getStatus());
		assertEquals(403, service.repairChatLibrary(false, as(plain)).getStatus());
	}

	@Test
	public void TestPerOrganizationAdminCannotUseAllOrganizations() {
		assertEquals(403, service.checkChatLibrary(true, as(acct)).getStatus());
		assertEquals(403, service.repairChatLibrary(true, as(acct)).getStatus());
	}

	@Test
	public void TestCheckReportsWithoutWritingAndRepairFillsTheGaps() throws Exception {
		/// Fixture: rpg back to the pre-2026-12-24, pre-Chat-Workflow seed state: no chatOptions and no workflow link
		/// (written as the org admin, the owner of /Library). The memoryExtractionEvery cadence repair went with the
		/// chatConfig memory fields; the repair now links a library config with no workflow to its shipped one.
		BaseRecord rpg = libraryConfig("rpg");
		BaseRecord p = RecordFactory.newInstance(OlioModelNames.MODEL_CHAT_CONFIG, new String[] {FieldNames.FIELD_ID, FieldNames.FIELD_OBJECT_ID, "chatOptions", "workflow"});
		p.set(FieldNames.FIELD_ID, rpg.get(FieldNames.FIELD_ID));
		p.set(FieldNames.FIELD_OBJECT_ID, rpg.get(FieldNames.FIELD_OBJECT_ID));
		p.set("chatOptions", null);
		p.set("workflow", null);
		assertNotNull(IOSystem.getActiveContext().getAccessPoint().update(org.getAdminUser(), p));

		Response c = service.checkChatLibrary(false, as(acct));
		assertEquals("" + c.getEntity(), 200, c.getStatus());
		Map<String, Object> cb = body(c);
		assertEquals(Boolean.TRUE, cb.get("dryRun"));
		Map<String, Object> row = onlyRow(cb);
		assertEquals(Boolean.TRUE, row.get("library"));
		assertTrue("check names rpg: " + row, list(row, "needsRepair").contains("rpg"));
		assertTrue(((Number) cb.get("total")).intValue() >= 1);
		BaseRecord still = libraryConfig("rpg");
		assertNull("check must not write", still.get("chatOptions"));
		assertEquals("check must not link the workflow", 0L, refId(still, "workflow"));

		Response r = service.repairChatLibrary(false, as(acct));
		assertEquals("" + r.getEntity(), 200, r.getStatus());
		Map<String, Object> rb = body(r);
		Map<String, Object> rrow = onlyRow(rb);
		assertTrue("repair names rpg: " + rrow, list(rrow, "repaired").contains("rpg"));
		assertTrue("nothing failed: " + rrow, list(rrow, "failed").isEmpty());
		BaseRecord fixed = libraryConfig("rpg");
		assertNotNull("rpg chatOptions restored from the template", fixed.get("chatOptions"));
		BaseRecord rpgWf = ChatWorkflowUtil.findLibraryWorkflow(plain, "rpg");
		assertNotNull("library rpg workflow", rpgWf);
		assertEquals("rpg linked to its shipped workflow", (long) rpgWf.get(FieldNames.FIELD_ID), refId(fixed, "workflow"));
		assertEquals("rpg cadence from the rpg workflow", 5, ChatWorkflowUtil.memoryParamsFor(plain, null, fixed).getExtractionEvery());

		Map<String, Object> again = body(service.checkChatLibrary(false, as(acct)));
		assertEquals("nothing left to repair: " + again, 0, ((Number) again.get("total")).intValue());
	}

	private static long refId(BaseRecord r, String f) {
		BaseRecord ref = r.get(f);
		if (ref == null || !ref.hasField(FieldNames.FIELD_ID)) return 0L;
		Long id = ref.get(FieldNames.FIELD_ID);
		return id != null ? id : 0L;
	}

	private BaseRecord libraryConfig(String name) {
		BaseRecord dir = ChatLibraryUtil.findLibraryDir(plain, ChatLibraryUtil.LIBRARY_CHAT_CONFIGS);
		assertNotNull(dir);
		Query q = QueryUtil.createQuery(OlioModelNames.MODEL_CHAT_CONFIG, FieldNames.FIELD_NAME, name);
		q.field(FieldNames.FIELD_GROUP_ID, dir.get(FieldNames.FIELD_ID));
		q.planMost(false);
		q.setCache(false);
		BaseRecord cfg = IOSystem.getActiveContext().getSearch().findRecord(q);
		assertNotNull(name, cfg);
		return cfg;
	}

	@SuppressWarnings("unchecked")
	private static Map<String, Object> onlyRow(Map<String, Object> b) {
		List<Object> rows = (List<Object>) b.get("organizations");
		assertNotNull(rows);
		assertEquals("this-organization scope has one row: " + rows, 1, rows.size());
		return (Map<String, Object>) rows.get(0);
	}

	@SuppressWarnings("unchecked")
	private static List<String> list(Map<String, Object> row, String key) {
		Object o = row.get(key);
		assertNotNull(key + " in " + row, o);
		return (List<String>) o;
	}

	private HttpServletRequestMock as(BaseRecord user) {
		return new HttpServletRequestMock(new UserPrincipal((String) user.get(FieldNames.FIELD_NAME), ORG));
	}

	@SuppressWarnings("unchecked")
	private Map<String, Object> body(Response r) {
		assertNotNull(r.getEntity());
		Object ent = r.getEntity();
		String json = (ent instanceof String) ? (String) ent : JSONUtil.exportObject(ent);
		Map<String, Object> m = JSONUtil.importObject(json, LinkedHashMap.class);
		assertNotNull("body must be valid JSON: " + ent, m);
		return m;
	}
}
