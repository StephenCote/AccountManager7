package org.cote.accountmanager.objects.tests;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.UUID;

import org.cote.accountmanager.data.security.UserPrincipal;
import org.cote.accountmanager.io.OrganizationContext;
import org.cote.accountmanager.io.Query;
import org.cote.accountmanager.io.QueryUtil;
import org.cote.accountmanager.olio.schema.OlioModelNames;
import org.cote.accountmanager.schema.type.OrganizationEnumType;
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
		Response denied = chat.initializePromptLibrary(false, as(plain, orgPath));
		assertEquals("a plain user is refused", 403, denied.getStatus());
		String deniedBody = String.valueOf(denied.getEntity());
		assertTrue("the refusal is a JSON {error} naming the admin panel: " + deniedBody,
			deniedBody.contains("\"error\"") && deniedBody.contains("Admin > System"));
		ServiceUtil.clearCache();
		assertNull("nothing created: prompt config library", ChatLibraryUtil.findLibraryDir(plain, ChatLibraryUtil.LIBRARY_PROMPT_CONFIGS));
		assertNull("nothing created: prompt template library", ChatLibraryUtil.findLibraryDir(plain, ChatLibraryUtil.LIBRARY_PROMPT_TEMPLATES));
		assertFalse(ChatLibraryUtil.isPromptLibraryPopulated(plain));
		assertFalse(ChatLibraryUtil.isPromptTemplateLibraryPopulated(plain));

		Response ok = chat.initializePromptLibrary(false, as(acct, orgPath));
		String okBody = String.valueOf(ok.getEntity());
		assertEquals("an administrator seeds the prompt library: " + okBody, 200, ok.getStatus());
		assertTrue("seed reports ok: " + okBody, okBody.contains("\"status\":\"ok\""));
		assertTrue("something was created in a fresh organization: " + okBody, okBody.contains("promptTemplate:"));
		assertTrue("prompt config library populated", ChatLibraryUtil.isPromptLibraryPopulated(acct));
		assertTrue("prompt template library populated", ChatLibraryUtil.isPromptTemplateLibraryPopulated(acct));
	}

	private boolean libraryTemplateExists(BaseRecord orgUser, String name) {
		BaseRecord dir = ChatLibraryUtil.findLibraryDir(orgUser, ChatLibraryUtil.LIBRARY_PROMPT_TEMPLATES);
		if (dir == null) return false;
		Query q = QueryUtil.createQuery(OlioModelNames.MODEL_PROMPT_TEMPLATE, FieldNames.FIELD_NAME, name);
		q.field(FieldNames.FIELD_GROUP_ID, dir.get(FieldNames.FIELD_ID));
		q.setCache(false);
		return ioContext.getSearch().findRecord(q) != null;
	}

	/// 2026-12-29: ?allOrganizations=true seeds EVERY organization's prompt library (memory extraction templates
	/// included), and only for an administrator of /System — a per-organization administrator gets 403 and nothing is
	/// created. The /System administrator is a test user given AccountAdministrators in /System (TestAdminService's
	/// fixture), never the admin user. Note the all-organizations call is create-only across every organization in the
	/// test database, which is exactly what the command is for.
	@Test
	public void TestAllOrganizationsSeedIsSystemAdministratorOnlyAndReachesEveryOrganization() throws Exception {
		ServiceUtil.clearCache();
		String orgPath = "/Development/PromptInitAll-" + UUID.randomUUID().toString().substring(0, 8);
		OrganizationContext org = getTestOrganization(orgPath);
		assertNotNull(org);
		BaseRecord acct = getCreateUser("promptAllAcct", org);
		assertNotNull(acct);
		BaseRecord role = AccessSchema.getSystemRole(AccessSchema.ROLE_ACCOUNT_ADMINISTRATOR, RoleEnumType.USER.toString(), org.getOrganizationId());
		ioContext.getMemberUtil().member(org.getAdminUser(), role, acct, null, true);
		assertTrue(AdminMaintenanceUtil.isAdministrator(acct, org.getOrganizationId()));
		assertNull("fresh organization: no prompt template library yet", ChatLibraryUtil.findLibraryDir(acct, ChatLibraryUtil.LIBRARY_PROMPT_TEMPLATES));

		ChatService chat = new ChatService();
		Response denied = chat.initializePromptLibrary(true, as(acct, orgPath));
		String deniedBody = String.valueOf(denied.getEntity());
		assertEquals("a per-organization administrator cannot seed every organization: " + deniedBody, 403, denied.getStatus());
		assertTrue("the refusal names /System: " + deniedBody, deniedBody.contains("/System"));
		ServiceUtil.clearCache();
		assertNull("nothing created by the refused call", ChatLibraryUtil.findLibraryDir(acct, ChatLibraryUtil.LIBRARY_PROMPT_TEMPLATES));

		OrganizationContext systemOrg = ioContext.getOrganizationContext(OrganizationContext.SYSTEM_ORGANIZATION, OrganizationEnumType.SYSTEM);
		assertNotNull(systemOrg);
		BaseRecord sysAdmin = getCreateUser("promptAllSysAdmin", systemOrg);
		assertNotNull(sysAdmin);
		BaseRecord sysRole = AccessSchema.getSystemRole(AccessSchema.ROLE_ACCOUNT_ADMINISTRATOR, RoleEnumType.USER.toString(), systemOrg.getOrganizationId());
		ioContext.getMemberUtil().member(systemOrg.getAdminUser(), sysRole, sysAdmin, null, true);
		assertTrue(AdminMaintenanceUtil.isSystemOrganizationAdministrator(sysAdmin, systemOrg.getOrganizationId()));

		Response ok = chat.initializePromptLibrary(true, as(sysAdmin, OrganizationContext.SYSTEM_ORGANIZATION));
		String okBody = String.valueOf(ok.getEntity());
		assertEquals("a /System administrator seeds every organization: " + okBody.substring(0, Math.min(400, okBody.length())), 200, ok.getStatus());
		assertTrue("scope is all: " + okBody.substring(0, Math.min(400, okBody.length())), okBody.contains("\"scope\":\"all\""));
		assertTrue("the fresh organization has its own row", okBody.contains("\"path\":\"" + orgPath + "\""));
		ServiceUtil.clearCache();
		assertTrue("the fresh organization's prompt template library was populated", ChatLibraryUtil.isPromptTemplateLibraryPopulated(acct));
		assertTrue("memoryExtractionV2 seeded into the other organization", libraryTemplateExists(acct, "memoryExtractionV2"));
		assertTrue("memoryExtractionMultiAspect seeded into the other organization", libraryTemplateExists(acct, "memoryExtractionMultiAspect"));
		assertTrue("and into /System itself", libraryTemplateExists(sysAdmin, "memoryExtractionV2"));
	}
}
