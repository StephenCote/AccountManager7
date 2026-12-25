package org.cote.accountmanager.objects.tests;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.Map;
import java.util.UUID;

import org.cote.accountmanager.io.IOSystem;
import org.cote.accountmanager.io.OrganizationContext;
import org.cote.accountmanager.io.SystemTaskQueue;
import org.cote.accountmanager.objects.tests.olio.OlioTestUtil;
import org.cote.accountmanager.objects.tests.olio.OlioTestUtil.ConnectionTarget;
import org.cote.accountmanager.olio.GameUtil;
import org.cote.accountmanager.olio.llm.ChatUtil;
import org.cote.accountmanager.olio.schema.OlioModelNames;
import org.cote.accountmanager.record.BaseRecord;
import org.cote.accountmanager.record.RecordFactory;
import org.cote.accountmanager.schema.AccessSchema;
import org.cote.accountmanager.schema.FieldNames;
import org.cote.accountmanager.schema.ModelNames;
import org.cote.accountmanager.schema.type.ConnectionDialectEnumType;
import org.cote.accountmanager.schema.type.ConnectionUpstreamEnumType;
import org.cote.accountmanager.schema.type.OrganizationEnumType;
import org.cote.accountmanager.schema.type.RoleEnumType;
import org.cote.accountmanager.schema.type.SystemTaskEnumType;
import org.cote.accountmanager.util.AdminMaintenanceUtil;
import org.cote.accountmanager.util.AuditUtil;
import org.cote.accountmanager.util.ServerConfigUtil;
import org.cote.accountmanager.util.SystemCheckUtil;
import org.junit.Test;

/// Security fixes 2026-12-25, Objects7 side of F5 / F6 / F8.
///
///  F5 the worker's tier-2 read is pinned to the task chatConfig's organization (and the connection objectId):
///     a chatConfig of org A whose connection reference names org B's ENABLED connection is refused [old: admitted,
///     the connection was read by id alone]; a remotely-polled task skips tier 2 but keeps tier 1.
///  F6 GameUtil.findChatConfig(user, objectId) resolves through AccessPoint: another org's chatConfig is null
///     [old: the unauthenticated lookup returned it, and the tier-2 message then named it].
///  F8 a service switch toggle audits the switch's system.connection record (identity only) as the resource,
///     with the caller as subject [old: the caller was both].
///
/// Subjects: secFixGateA (/Development/SecFixGateA), secFixGateB (/Development/SecFixGateB), secFixSysAdmin
/// (AccountAdministrators of /System, the TestSystemCheckService pattern). Never the admin user as a subject.
public class TestSecurityFixesGates extends BaseTest {

	private static final String DEAD_URL = "http://192.0.2.1:11434";

	private static BaseRecord task(BaseRecord cfg) throws Exception {
		BaseRecord task = RecordFactory.newInstance(ModelNames.MODEL_TASK_REQUEST);
		task.set("id", UUID.randomUUID().toString());
		task.set("type", SystemTaskEnumType.CHAT);
		task.set("taskModelType", OlioModelNames.MODEL_OPENAI_REQUEST);
		task.set("dataType", OlioModelNames.MODEL_CHAT_CONFIG);
		task.set("data", cfg);
		return task;
	}

	private static BaseRecord connRef(long id, String objectId) throws Exception {
		BaseRecord r = RecordFactory.newInstance(ModelNames.MODEL_CONNECTION, new String[] { FieldNames.FIELD_ID, FieldNames.FIELD_OBJECT_ID });
		r.set(FieldNames.FIELD_ID, id);
		r.set(FieldNames.FIELD_OBJECT_ID, objectId);
		return r;
	}

	@Test
	public void TestTaskTierTwoAndGameChatConfigAreOrganizationScoped() throws Exception {
		Map<String, Boolean> snapshot = ServiceTestGate.snapshot();
		OrganizationContext oa = getTestOrganization("/Development/SecFixGateA");
		OrganizationContext ob = getTestOrganization("/Development/SecFixGateB");
		BaseRecord ua = getCreateUser("secFixGateA", oa);
		BaseRecord ub = getCreateUser("secFixGateB", ob);
		assertNotNull(ua);
		assertNotNull(ub);
		String sfx = UUID.randomUUID().toString().substring(0, 8);
		try {
			assertTrue(ServiceTestGate.setEnabled(ServerConfigUtil.SERVER_LLM, true));
			ConnectionTarget dead = new ConnectionTarget(DEAD_URL, null, ConnectionDialectEnumType.OLLAMA, ConnectionUpstreamEnumType.OLLAMA, 10);
			BaseRecord cfgA = OlioTestUtil.getCreateChatConfig(ua, "SecFix A " + sfx, dead, "qwen3:8b", 10, false);
			BaseRecord cfgB = OlioTestUtil.getCreateChatConfig(ub, "SecFix B " + sfx, dead, "qwen3:8b", 10, false);
			assertNotNull(cfgA);
			assertNotNull(cfgB);
			BaseRecord connA = OlioTestUtil.readConnection(ua, (long) ((BaseRecord) cfgA.get("connection")).get(FieldNames.FIELD_ID));
			BaseRecord connB = OlioTestUtil.readConnection(ub, (long) ((BaseRecord) cfgB.get("connection")).get(FieldNames.FIELD_ID));
			assertTrue("org A's connection is enabled", ChatUtil.isConnectionEnabled(connA));
			assertTrue("org B's connection is enabled", ChatUtil.isConnectionEnabled(connB));

			/// F5 control: org A's own task is admitted on both tiers (the helper's record carries no
			/// organizationId, so this is the re-read path).
			assertNull("own chatConfig admitted", SystemTaskQueue.refusedService(task(cfgA)));
			BaseRecord fullA = cfgA.copyRecord();
			fullA.set(FieldNames.FIELD_ORGANIZATION_ID, oa.getOrganizationId());
			assertNull("own full chatConfig admitted", SystemTaskQueue.refusedService(task(fullA)));

			/// F5 [old: admitted]: org A's chatConfig (carrying its organizationId) pointing at org B's enabled
			/// connection id is refused.
			BaseRecord forged = fullA.copyRecord();
			forged.set("connection", connRef((long) connB.get(FieldNames.FIELD_ID), null));
			assertEquals("a foreign connection id is refused", ServerConfigUtil.SERVER_LLM, SystemTaskQueue.refusedService(task(forged)));

			/// F5: the right id with the wrong objectId is refused too.
			BaseRecord forgedOid = fullA.copyRecord();
			forgedOid.set("connection", connRef((long) connA.get(FieldNames.FIELD_ID), UUID.randomUUID().toString()));
			assertEquals("a mismatched connection objectId is refused", ServerConfigUtil.SERVER_LLM, SystemTaskQueue.refusedService(task(forgedOid)));

			/// F5: a chatConfig with no organizationId is re-read from its own row (pinned to its id/objectId), so a
			/// forged connection reference on it is replaced by the stored one: the stored (org A, enabled) one is checked.
			BaseRecord partialForged = cfgA.copyRecord();
			partialForged.set("connection", connRef((long) connB.get(FieldNames.FIELD_ID), null));
			assertNull("partial chatConfig is checked against its stored connection", SystemTaskQueue.refusedService(task(partialForged)));
			assertTrue("owner turns its connection off", org.cote.accountmanager.olio.llm.ChatLibraryUtil.setConnectionEnabled(ua, connA, false));
			assertEquals("... and the partial chatConfig is now refused (the stored connection, not org B's)", ServerConfigUtil.SERVER_LLM, SystemTaskQueue.refusedService(task(partialForged)));
			assertTrue(org.cote.accountmanager.olio.llm.ChatLibraryUtil.setConnectionEnabled(ua, connA, true));

			/// F5: a remotely-polled task skips tier 2 (its ids are the origin's) but keeps tier 1.
			assertNull("remote task: tier 2 skipped", SystemTaskQueue.refusedService(task(forged), true));
			assertTrue(ServiceTestGate.setEnabled(ServerConfigUtil.SERVER_LLM, false));
			assertEquals("remote task: tier 1 still enforced", ServerConfigUtil.SERVER_LLM, SystemTaskQueue.refusedService(task(forged), true));
			assertTrue(ServiceTestGate.setEnabled(ServerConfigUtil.SERVER_LLM, true));

			/// F6: the game chatConfig lookup is the caller's view.
			assertNotNull("owner resolves its own chatConfig", GameUtil.findChatConfig(ua, cfgA.get(FieldNames.FIELD_OBJECT_ID)));
			assertNull("another organization's chatConfig is not found", GameUtil.findChatConfig(ua, cfgB.get(FieldNames.FIELD_OBJECT_ID)));
			assertNull("a missing chatConfig is not found", GameUtil.findChatConfig(ua, UUID.randomUUID().toString()));
		}
		finally {
			assertTrue(ServiceTestGate.restore(snapshot));
		}
	}

	@Test
	public void TestServiceSwitchAuditTargetsTheConnection() throws Exception {
		Map<String, Boolean> snapshot = ServiceTestGate.snapshot();
		OrganizationContext sys = IOSystem.getActiveContext().getOrganizationContext(OrganizationContext.SYSTEM_ORGANIZATION, OrganizationEnumType.SYSTEM);
		assertNotNull(sys);
		BaseRecord sysAdmin = getCreateUser("secFixSysAdmin", sys);
		assertNotNull(sysAdmin);
		BaseRecord role = AccessSchema.getSystemRole(AccessSchema.ROLE_ACCOUNT_ADMINISTRATOR, RoleEnumType.USER.toString(), sys.getOrganizationId());
		ioContext.getMemberUtil().member(sys.getAdminUser(), role, sysAdmin, null, true);
		assertTrue(AdminMaintenanceUtil.isSystemOrganizationAdministrator(sysAdmin, sys.getOrganizationId()));
		try {
			boolean current = ServerConfigUtil.isEnabled(ServerConfigUtil.SERVER_TAG);
			AuditUtil.clearLastAudit();
			SystemCheckUtil.setServiceEnabled(sysAdmin, ServerConfigUtil.SERVER_TAG, current);
			BaseRecord audit = AuditUtil.getLastAudit();
			assertNotNull("the toggle closed an audit", audit);
			assertEquals(ModelNames.MODEL_CONNECTION, audit.get(FieldNames.FIELD_RESOURCE_TYPE));
			BaseRecord res = audit.get(FieldNames.FIELD_RESOURCE);
			assertNotNull("resource is the switch record", res);
			assertEquals(ServerConfigUtil.SERVER_TAG, res.get(FieldNames.FIELD_NAME));
			assertFalse("the audit target carries no apiKey", res.hasField("apiKey"));
			assertFalse("the audit target carries no serverUrl", res.hasField("serverUrl"));
			BaseRecord subj = audit.get(FieldNames.FIELD_SUBJECT);
			assertNotNull(subj);
			assertEquals("the caller is the actor", (long) sysAdmin.get(FieldNames.FIELD_ID), (long) subj.get(FieldNames.FIELD_ID));
		}
		finally {
			assertTrue(ServiceTestGate.restore(snapshot));
		}
	}
}
