package org.cote.accountmanager.objects.tests;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.cote.accountmanager.io.OrganizationContext;
import org.cote.accountmanager.io.ParameterList;
import org.cote.accountmanager.io.Query;
import org.cote.accountmanager.io.QueryUtil;
import org.cote.accountmanager.olio.llm.ChatLibraryUtil;
import org.cote.accountmanager.olio.llm.ChatUtil;
import org.cote.accountmanager.olio.schema.OlioModelNames;
import org.cote.accountmanager.record.BaseRecord;
import org.cote.accountmanager.record.RecordFactory;
import org.cote.accountmanager.schema.AccessSchema;
import org.cote.accountmanager.schema.FieldNames;
import org.cote.accountmanager.schema.type.RoleEnumType;
import org.cote.accountmanager.util.AdminMaintenanceException;
import org.cote.accountmanager.util.AdminMaintenanceUtil;
import org.junit.Test;

/// Refresh of the organization prompt library from the shipped resources (2026-12-30, template-driven character slice):
/// AdminMaintenanceUtil.seedPromptLibrary(user, false, true), the code behind POST /rest/chat/library/prompt/init?refresh=true.
///
/// A fresh organization per run, so the starting state is known. The library is seeded create-only, then two shipped
/// entries are deliberately made stale through AccessPoint as the org admin, the way an old seed or an admin edit leaves them:
/// promptTemplate openChat gets one unconditioned "scene" section (what am7test's memoryChat still carries) and
/// promptConfig default gets a different system array. The test then checks:
///   - a plain user is refused (403) by both entry points, and nothing in the library changes;
///   - an AccountAdministrators member (not the org admin user) refreshes: the two stale entries are reported refreshed,
///     every other shipped entry unchanged, nothing failed, and the stored content (re-read with cache off) equals the
///     shipped resource field for field - the stale section is gone and the conditioned sections are back;
///   - a second refresh writes nothing (everything unchanged).
public class TestPromptLibraryRefresh extends BaseTest {

	private BaseRecord readLibraryRecord(String model, BaseRecord user, String libName, String name) {
		BaseRecord dir = ChatLibraryUtil.findLibraryDir(user, libName);
		assertNotNull("library directory " + libName, dir);
		Query q = QueryUtil.createQuery(model, FieldNames.FIELD_NAME, name);
		q.field(FieldNames.FIELD_GROUP_ID, dir.get(FieldNames.FIELD_ID));
		q.field(FieldNames.FIELD_ORGANIZATION_ID, dir.get(FieldNames.FIELD_ORGANIZATION_ID));
		List<String> req = new ArrayList<>(List.of(FieldNames.FIELD_ID, FieldNames.FIELD_OBJECT_ID, FieldNames.FIELD_NAME));
		req.addAll(ChatLibraryUtil.promptContentFields(model));
		q.setRequest(req.toArray(new String[0]));
		q.setCache(false);
		return ioContext.getSearch().findRecord(q);
	}

	/// Every content field of the stored record equals the shipped resource. The expectation is the resource applied to a
	/// fresh instance by the model factory (the call the create-only seed makes), so a field the resource omits is expected
	/// at its model default - e.g. an absent enum reads back UNKNOWN - rather than at whatever the stale record held.
	private void assertMatchesResource(String model, BaseRecord stored, BaseRecord resourceTemplate, OrganizationContext org, String libName) throws Exception {
		BaseRecord dir = ChatLibraryUtil.findLibraryDir(org.getAdminUser(), libName);
		ParameterList plist = ParameterList.newParameterList(FieldNames.FIELD_PATH, dir.get("path"));
		plist.parameter(FieldNames.FIELD_NAME, (String) stored.get(FieldNames.FIELD_NAME));
		BaseRecord resource = ioContext.getFactory().newInstance(model, org.getAdminUser(), resourceTemplate, plist);
		for (String f : ChatLibraryUtil.promptContentFields(model)) {
			Object want = ChatLibraryUtil.canonicalContent(resource.hasField(f) ? resource.get(f) : null);
			Object have = ChatLibraryUtil.canonicalContent(stored.hasField(f) ? stored.get(f) : null);
			assertEquals(model + " " + stored.get(FieldNames.FIELD_NAME) + "." + f + " equals the shipped resource", want, have);
		}
	}

	private static String blank(Object o) {
		return o == null ? "" : o.toString();
	}

	@SuppressWarnings("unchecked")
	private static List<String> list(Map<String, Object> out, String key) {
		Object o = out.get(key);
		assertNotNull("result carries " + key + ": " + out, o);
		return (List<String>) o;
	}

	@Test
	public void refreshOverwritesShippedEntriesForAdministratorsOnly() throws Exception {
		String orgPath = "/Development/PromptRefresh-" + UUID.randomUUID().toString().substring(0, 8);
		OrganizationContext org = getTestOrganization(orgPath);
		assertNotNull(org);
		BaseRecord plain = getCreateUser("promptRefreshPlain", org);
		BaseRecord acct = getCreateUser("promptRefreshAcct", org);
		assertNotNull(plain);
		assertNotNull(acct);
		BaseRecord role = AccessSchema.getSystemRole(AccessSchema.ROLE_ACCOUNT_ADMINISTRATOR, RoleEnumType.USER.toString(), org.getOrganizationId());
		ioContext.getMemberUtil().member(org.getAdminUser(), role, acct, null, true);
		assertTrue(AdminMaintenanceUtil.isAdministrator(acct, org.getOrganizationId()));
		assertFalse(AdminMaintenanceUtil.isAdministrator(plain, org.getOrganizationId()));

		/// Create-only seed by the administrator.
		Map<String, Object> seeded = AdminMaintenanceUtil.seedPromptLibrary(acct, false, false);
		assertEquals("create-only seed: " + seeded, "ok", seeded.get("status"));
		assertTrue(list(seeded, ChatLibraryUtil.SEED_CREATED).contains("promptTemplate:openChat"));

		/// Make two entries stale, as the org admin (the /Library owner), through AccessPoint.
		String tplLib = ChatLibraryUtil.LIBRARY_PROMPT_TEMPLATES;
		String cfgLib = ChatLibraryUtil.LIBRARY_PROMPT_CONFIGS;
		String tplModel = OlioModelNames.MODEL_PROMPT_TEMPLATE;
		String cfgModel = OlioModelNames.MODEL_PROMPT_CONFIG;
		BaseRecord openChat = readLibraryRecord(tplModel, acct, tplLib, "openChat");
		assertNotNull(openChat);
		BaseRecord stale = RecordFactory.newInstance(OlioModelNames.MODEL_PROMPT_SECTION);
		stale.set("sectionName", "scene");
		stale.set("lines", new ArrayList<>(List.of("Stale unconditioned line for ${user.firstName}.")));
		BaseRecord tplPatch = RecordFactory.newInstance(tplModel, new String[] {FieldNames.FIELD_ID, FieldNames.FIELD_OBJECT_ID, FieldNames.FIELD_NAME, "sections", "sectionOrder", "extends", "outputFormat"});
		tplPatch.set(FieldNames.FIELD_ID, openChat.get(FieldNames.FIELD_ID));
		tplPatch.set(FieldNames.FIELD_OBJECT_ID, openChat.get(FieldNames.FIELD_OBJECT_ID));
		tplPatch.set(FieldNames.FIELD_NAME, "openChat");
		tplPatch.set("sections", new ArrayList<>(List.of(stale)));
		tplPatch.set("sectionOrder", new ArrayList<>(List.of("scene")));
		/// Fields the openChat resource does not set: the refresh has to CLEAR them, not skip them.
		tplPatch.set("extends", "rpg");
		tplPatch.set("outputFormat", "array");
		assertNotNull("stale openChat written", ioContext.getAccessPoint().update(org.getAdminUser(), tplPatch));

		BaseRecord defCfg = readLibraryRecord(cfgModel, acct, cfgLib, "default");
		assertNotNull(defCfg);
		BaseRecord cfgPatch = RecordFactory.newInstance(cfgModel, new String[] {FieldNames.FIELD_ID, FieldNames.FIELD_OBJECT_ID, FieldNames.FIELD_NAME, "system", "outfit"});
		cfgPatch.set(FieldNames.FIELD_ID, defCfg.get(FieldNames.FIELD_ID));
		cfgPatch.set(FieldNames.FIELD_OBJECT_ID, defCfg.get(FieldNames.FIELD_OBJECT_ID));
		cfgPatch.set(FieldNames.FIELD_NAME, "default");
		cfgPatch.set("system", new ArrayList<>(List.of("Stale system line for ${system.fullName}.")));
		/// outfit is empty in the default resource: the refresh has to clear the list.
		cfgPatch.set("outfit", new ArrayList<>(List.of("Stale outfit line.")));
		assertNotNull("stale default config written", ioContext.getAccessPoint().update(org.getAdminUser(), cfgPatch));

		BaseRecord staleRead = readLibraryRecord(tplModel, acct, tplLib, "openChat");
		List<BaseRecord> staleSections = staleRead.get("sections");
		assertEquals("precondition: openChat is stale (one section)", 1, staleSections.size());
		assertEquals("scene", staleSections.get(0).get("sectionName"));
		assertEquals("precondition: stale extends stored", "rpg", staleRead.get("extends"));
		List<String> staleOutfit = readLibraryRecord(cfgModel, acct, cfgLib, "default").get("outfit");
		assertEquals("precondition: stale outfit stored", List.of("Stale outfit line."), staleOutfit);

		/// A plain user is refused by both entry points, before anything is written.
		try {
			AdminMaintenanceUtil.seedPromptLibrary(plain, false, true);
			fail("a plain user must not refresh the prompt library");
		}
		catch (AdminMaintenanceException e) {
			assertEquals(403, e.getStatus());
		}
		try {
			ChatLibraryUtil.populatePromptDefaults(plain, true);
			fail("a plain user must not refresh through ChatLibraryUtil either");
		}
		catch (AdminMaintenanceException e) {
			assertEquals(403, e.getStatus());
		}
		List<BaseRecord> afterDenied = readLibraryRecord(tplModel, acct, tplLib, "openChat").get("sections");
		assertEquals("denied refresh changed nothing", 1, afterDenied.size());

		/// The administrator refreshes.
		Map<String, Object> out = AdminMaintenanceUtil.seedPromptLibrary(acct, false, true);
		assertEquals("refresh status: " + out, "ok", out.get("status"));
		assertEquals(Boolean.TRUE, out.get("refresh"));
		List<String> refreshed = list(out, ChatLibraryUtil.SEED_REFRESHED);
		List<String> unchanged = list(out, ChatLibraryUtil.SEED_UNCHANGED);
		assertTrue("nothing failed: " + out, list(out, ChatLibraryUtil.SEED_FAILED).isEmpty());
		assertTrue("nothing created (seeded above): " + out, list(out, ChatLibraryUtil.SEED_CREATED).isEmpty());
		assertTrue("refresh reports no bare exists[]: " + out, list(out, ChatLibraryUtil.SEED_EXISTS).isEmpty());
		assertEquals("exactly the two stale entries were overwritten: " + refreshed, 2, refreshed.size());
		assertTrue(refreshed.contains("promptTemplate:openChat"));
		assertTrue(refreshed.contains("promptConfig:default"));
		int shipped = ChatUtil.getPromptConfigTemplateNames().length + ChatUtil.getPromptTemplateTemplateNames().length;
		assertEquals("every other shipped entry already matched: " + unchanged, shipped - 2, unchanged.size());
		assertTrue(unchanged.contains("promptTemplate:memoryChat"));

		/// Stored content equals the shipped resource.
		BaseRecord fresh = readLibraryRecord(tplModel, acct, tplLib, "openChat");
		assertEquals("identity kept", (Object) openChat.get(FieldNames.FIELD_OBJECT_ID), fresh.get(FieldNames.FIELD_OBJECT_ID));
		assertMatchesResource(tplModel, fresh, ChatUtil.loadPromptTemplateTemplate("openChat"), org, tplLib);
		List<BaseRecord> freshSections = fresh.get("sections");
		assertTrue("shipped openChat has several sections", freshSections.size() > 1);
		boolean conditioned = false;
		for (BaseRecord s : freshSections) {
			assertFalse("the stale scene section is gone", "scene".equals(s.get("sectionName")));
			conditioned |= "systemCharacter&&userCharacter".equals(s.get("condition"));
		}
		assertTrue("the character-conditioned sections are back", conditioned);
		assertMatchesResource(cfgModel, readLibraryRecord(cfgModel, acct, cfgLib, "default"), ChatUtil.loadPromptConfigTemplate("default"), org, cfgLib);

		/// The same, checked independently of ChatLibraryUtil.canonicalContent: against the raw resource JSON.
		BaseRecord rawOpen = ChatUtil.loadPromptTemplateTemplate("openChat");
		List<BaseRecord> rawSections = rawOpen.get("sections");
		assertEquals("section count equals the resource", rawSections.size(), freshSections.size());
		for (int i = 0; i < rawSections.size(); i++) {
			BaseRecord want = rawSections.get(i);
			BaseRecord have = freshSections.get(i);
			String where = "openChat section " + i + " (" + want.get("sectionName") + ")";
			assertEquals(where + " name", (Object) want.get("sectionName"), have.get("sectionName"));
			assertEquals(where + " role", (Object) want.get("role"), have.get("role"));
			assertEquals(where + " condition", blank(want.get("condition")), blank(have.get("condition")));
			assertEquals(where + " lines", (Object) want.get("lines"), have.get("lines"));
		}
		assertEquals("sectionOrder equals the resource", (Object) rawOpen.get("sectionOrder"), fresh.get("sectionOrder"));
		assertEquals("extends cleared (absent in the resource)", "", blank(fresh.get("extends")));
		assertEquals("outputFormat cleared (absent in the resource)", "", blank(fresh.get("outputFormat")));
		BaseRecord freshCfg = readLibraryRecord(cfgModel, acct, cfgLib, "default");
		assertEquals("default.system equals the resource", (Object) ChatUtil.loadPromptConfigTemplate("default").get("system"), freshCfg.get("system"));
		List<String> freshOutfit = freshCfg.get("outfit");
		assertTrue("default.outfit cleared (empty in the resource): " + freshOutfit, freshOutfit == null || freshOutfit.isEmpty());

		/// Idempotent: a second refresh writes nothing.
		Map<String, Object> again = AdminMaintenanceUtil.seedPromptLibrary(acct, false, true);
		assertEquals("second refresh status: " + again, "ok", again.get("status"));
		assertTrue("second refresh overwrote nothing: " + again, list(again, ChatLibraryUtil.SEED_REFRESHED).isEmpty());
		assertEquals("second refresh: everything unchanged", shipped, list(again, ChatLibraryUtil.SEED_UNCHANGED).size());
		assertNull("org-wide scope is not requested", again.get("allOrganizations"));
	}
}
