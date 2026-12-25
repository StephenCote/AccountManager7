package org.cote.accountmanager.objects.tests;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.UUID;

import org.cote.accountmanager.data.security.UserPrincipal;
import org.cote.accountmanager.io.OrganizationContext;
import org.cote.accountmanager.olio.llm.ChatLibraryUtil;
import org.cote.accountmanager.record.BaseRecord;
import org.cote.accountmanager.schema.AccessSchema;
import org.cote.accountmanager.schema.FieldNames;
import org.cote.accountmanager.schema.type.RoleEnumType;
import org.cote.accountmanager.util.AdminMaintenanceUtil;
import org.cote.rest.services.ChatService;
import org.cote.service.util.ServiceUtil;
import org.junit.Test;

import jakarta.ws.rs.core.Response;

/// POST /rest/chat/library/prompt/init (2026-12-25) is administrator-only, like POST /rest/chat/library/init
/// (TestSecurityFixesRest F2). Called in-process (HttpServletRequestMock + UserPrincipal); the container's
/// @RolesAllowed is not run here, so this exercises the in-method AdminMaintenanceUtil.requireAdministrator gate.
///
/// A fresh organization per run, so "nothing was created" is observable: the prompt libraries do not exist before
/// the plain user's call. A plain user is 403 with the administrator-only message and NOTHING is created; an
/// AccountAdministrators member (not the org admin user) is 200 and both prompt libraries are populated.
public class TestPromptLibraryInitRest extends BaseTest {

	private static HttpServletRequestMock as(BaseRecord user, String orgPath) {
		return new HttpServletRequestMock(new UserPrincipal((String) user.get(FieldNames.FIELD_NAME), orgPath));
	}

	@Test
	public void TestPromptLibraryInitIsAdministratorOnly() throws Exception {
		ServiceUtil.clearCache();
		String orgPath = "/Development/PromptInit-" + UUID.randomUUID().toString().substring(0, 8);
		OrganizationContext org = getTestOrganization(orgPath);
		assertNotNull(org);
		BaseRecord plain = getCreateUser("promptInitPlain", org);
		BaseRecord acct = getCreateUser("promptInitAcct", org);
		assertNotNull(plain);
		assertNotNull(acct);
		BaseRecord role = AccessSchema.getSystemRole(AccessSchema.ROLE_ACCOUNT_ADMINISTRATOR, RoleEnumType.USER.toString(), org.getOrganizationId());
		ioContext.getMemberUtil().member(org.getAdminUser(), role, acct, null, true);
		assertTrue(AdminMaintenanceUtil.isAdministrator(acct, org.getOrganizationId()));
		assertFalse(AdminMaintenanceUtil.isAdministrator(plain, org.getOrganizationId()));

		assertNull("fresh organization: no prompt config library yet", ChatLibraryUtil.findLibraryDir(plain, ChatLibraryUtil.LIBRARY_PROMPT_CONFIGS));
		assertNull("fresh organization: no prompt template library yet", ChatLibraryUtil.findLibraryDir(plain, ChatLibraryUtil.LIBRARY_PROMPT_TEMPLATES));

		ChatService chat = new ChatService();
		Response denied = chat.initializePromptLibrary(as(plain, orgPath));
		assertEquals("a plain user is refused", 403, denied.getStatus());
		String deniedBody = String.valueOf(denied.getEntity());
		assertTrue("the refusal is a JSON {error} naming the admin panel: " + deniedBody,
			deniedBody.contains("\"error\"") && deniedBody.contains("Admin > System"));
		ServiceUtil.clearCache();
		assertNull("nothing created: prompt config library", ChatLibraryUtil.findLibraryDir(plain, ChatLibraryUtil.LIBRARY_PROMPT_CONFIGS));
		assertNull("nothing created: prompt template library", ChatLibraryUtil.findLibraryDir(plain, ChatLibraryUtil.LIBRARY_PROMPT_TEMPLATES));
		assertFalse(ChatLibraryUtil.isPromptLibraryPopulated(plain));
		assertFalse(ChatLibraryUtil.isPromptTemplateLibraryPopulated(plain));

		Response ok = chat.initializePromptLibrary(as(acct, orgPath));
		String okBody = String.valueOf(ok.getEntity());
		assertEquals("an administrator seeds the prompt library: " + okBody, 200, ok.getStatus());
		assertTrue("seed reports ok: " + okBody, okBody.contains("\"status\":\"ok\""));
		assertTrue("something was created in a fresh organization: " + okBody, okBody.contains("promptTemplate:"));
		assertTrue("prompt config library populated", ChatLibraryUtil.isPromptLibraryPopulated(acct));
		assertTrue("prompt template library populated", ChatLibraryUtil.isPromptTemplateLibraryPopulated(acct));
	}
}
