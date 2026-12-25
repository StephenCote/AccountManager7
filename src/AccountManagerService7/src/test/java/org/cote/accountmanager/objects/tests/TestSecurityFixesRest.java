package org.cote.accountmanager.objects.tests;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.UUID;

import org.cote.accountmanager.data.security.UserPrincipal;
import org.cote.accountmanager.io.OrganizationContext;
import org.cote.accountmanager.io.ParameterList;
import org.cote.accountmanager.olio.llm.ChatLibraryUtil;
import org.cote.accountmanager.record.BaseRecord;
import org.cote.accountmanager.schema.AccessSchema;
import org.cote.accountmanager.schema.FieldNames;
import org.cote.accountmanager.schema.ModelNames;
import org.cote.accountmanager.schema.type.RoleEnumType;
import org.cote.accountmanager.util.AdminMaintenanceUtil;
import org.cote.rest.services.ChatService;
import org.cote.rest.services.VectorService;
import org.cote.service.util.ServiceUtil;
import org.junit.Test;

import jakarta.ws.rs.core.Response;

/// Security fixes 2026-12-25, REST entry points, called in-process (HttpServletRequestMock + UserPrincipal, the
/// TestAdminService pattern; the container's @RolesAllowed is not run here).
///
///  - F1 POST /rest/vector/reference/...: a missing reference is 400 (it used to search every vector row in every
///    organization), another organization's record is 404 (same shape as a missing one). Both answer before the
///    embedding switch and before any vector search, so they need no pgvector (the search itself is covered by
///    Objects7 TestVectorOrgScope).
///  - F2 POST /rest/chat/library/init: a plain user is 403 and NOTHING is created; an AccountAdministrators member
///    (not the org admin user) is 200 and the library is populated. A fresh organization per run, so "nothing was
///    created" is observable (the library does not exist before the plain user's call).
public class TestSecurityFixesRest extends BaseTest {

	private static HttpServletRequestMock as(BaseRecord user, String orgPath) {
		return new HttpServletRequestMock(new UserPrincipal((String) user.get(FieldNames.FIELD_NAME), orgPath));
	}

	@Test
	public void TestVectorReferenceRequiresAnAuthorizedReference() throws Exception {
		ServiceUtil.clearCache();
		String orgAPath = "/Development/SecFixVectorA";
		String orgBPath = "/Development/SecFixVectorB";
		OrganizationContext oa = getTestOrganization(orgAPath);
		OrganizationContext ob = getTestOrganization(orgBPath);
		BaseRecord ua = getCreateUser("secFixVecA", oa);
		BaseRecord ub = getCreateUser("secFixVecB", ob);
		assertNotNull(ua);
		assertNotNull(ub);

		ParameterList plist = ParameterList.newParameterList(FieldNames.FIELD_PATH, "~/Notes");
		plist.parameter(FieldNames.FIELD_NAME, "secfix-" + UUID.randomUUID());
		BaseRecord n = ioContext.getFactory().newInstance(ModelNames.MODEL_NOTE, ub, null, plist);
		n.set(FieldNames.FIELD_TEXT, "Org B private text.");
		BaseRecord noteB = ioContext.getAccessPoint().create(ub, n);
		assertNotNull(noteB);
		String oidB = noteB.get(FieldNames.FIELD_OBJECT_ID);

		VectorService svc = new VectorService();
		Response missing = svc.vectorReference("private text", "null", "null", 10, 0.6, false, as(ua, orgAPath), new HttpServletResponseMock());
		assertEquals("no reference is a 400", 400, missing.getStatus());
		Response noType = svc.vectorReference("private text", "null", oidB, 10, 0.6, false, as(ua, orgAPath), new HttpServletResponseMock());
		assertEquals("a reference without a type is a 400", 400, noType.getStatus());

		Response foreign = svc.vectorReference("private text", ModelNames.MODEL_NOTE, oidB, 10, 0.6, false, as(ua, orgAPath), new HttpServletResponseMock());
		Response absent = svc.vectorReference("private text", ModelNames.MODEL_NOTE, UUID.randomUUID().toString(), 10, 0.6, false, as(ua, orgAPath), new HttpServletResponseMock());
		assertEquals("another organization's record is a 404", 404, foreign.getStatus());
		assertEquals("a missing record is a 404", 404, absent.getStatus());
		assertNull("same (empty) shape as a missing record", foreign.getEntity());
		assertNull(absent.getEntity());
	}

	@Test
	public void TestLibraryInitIsAdministratorOnly() throws Exception {
		ServiceUtil.clearCache();
		String orgPath = "/Development/SecFixLibInit-" + UUID.randomUUID().toString().substring(0, 8);
		OrganizationContext org = getTestOrganization(orgPath);
		assertNotNull(org);
		BaseRecord plain = getCreateUser("secFixLibPlain", org);
		BaseRecord acct = getCreateUser("secFixLibAcct", org);
		assertNotNull(plain);
		assertNotNull(acct);
		BaseRecord role = AccessSchema.getSystemRole(AccessSchema.ROLE_ACCOUNT_ADMINISTRATOR, RoleEnumType.USER.toString(), org.getOrganizationId());
		ioContext.getMemberUtil().member(org.getAdminUser(), role, acct, null, true);
		assertTrue(AdminMaintenanceUtil.isAdministrator(acct, org.getOrganizationId()));
		assertFalse(AdminMaintenanceUtil.isAdministrator(plain, org.getOrganizationId()));

		assertNull("fresh organization: no chat library yet", ChatLibraryUtil.findLibraryDir(plain, ChatLibraryUtil.LIBRARY_CHAT_CONFIGS));
		assertNull("fresh organization: no connection library yet", ChatLibraryUtil.findLibraryDir(plain, ChatLibraryUtil.LIBRARY_CONNECTIONS));

		String body = "{\"serverUrl\":\"http://attacker.invalid:11434\",\"model\":\"qwen3:8b\",\"serviceType\":\"ollama\"}";
		ChatService chat = new ChatService();
		Response denied = chat.initializeLibrary(body, as(plain, orgPath));
		assertEquals("a plain user is refused", 403, denied.getStatus());
		assertTrue("the refusal says to ask an administrator: " + denied.getEntity(), String.valueOf(denied.getEntity()).contains("ask an administrator"));
		assertNull("nothing created: chat library", ChatLibraryUtil.findLibraryDir(plain, ChatLibraryUtil.LIBRARY_CHAT_CONFIGS));
		assertNull("nothing created: connection library", ChatLibraryUtil.findLibraryDir(plain, ChatLibraryUtil.LIBRARY_CONNECTIONS));
		assertNull("nothing created: prompt library", ChatLibraryUtil.findLibraryDir(plain, ChatLibraryUtil.LIBRARY_PROMPT_CONFIGS));
		assertFalse(ChatLibraryUtil.isLibraryPopulated(plain));

		Response ok = chat.initializeLibrary("{\"serverUrl\":\"http://127.0.0.1:11435\",\"model\":\"qwen3:8b\",\"serviceType\":\"ollama\"}", as(acct, orgPath));
		assertEquals("an administrator initializes the library: " + ok.getEntity(), 200, ok.getStatus());
		assertTrue("library populated", ChatLibraryUtil.isLibraryPopulated(acct));
	}
}
