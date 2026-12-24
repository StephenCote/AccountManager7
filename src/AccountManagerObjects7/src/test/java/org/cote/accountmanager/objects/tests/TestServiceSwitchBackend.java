package org.cote.accountmanager.objects.tests;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.cote.accountmanager.exceptions.ServiceDisabledException;
import org.cote.accountmanager.io.OrganizationContext;
import org.cote.accountmanager.io.ParameterList;
import org.cote.accountmanager.io.SystemTaskQueue;
import org.cote.accountmanager.olio.schema.OlioModelNames;
import org.cote.accountmanager.record.BaseRecord;
import org.cote.accountmanager.record.RecordFactory;
import org.cote.accountmanager.schema.FieldNames;
import org.cote.accountmanager.schema.ModelNames;
import org.cote.accountmanager.schema.type.ResponseEnumType;
import org.cote.accountmanager.schema.type.SystemTaskEnumType;
import org.cote.accountmanager.util.ServerConfigUtil;
import org.cote.accountmanager.util.VectorUtil;
import org.cote.accountmanager.util.VectorUtil.ChunkEnumType;
import org.junit.Test;

/// Focused backend tests for the deployment service switches (2026-12-24): the switch round-trip, the
/// requireEnabled refusal, AccessPoint.checkServiceAdmission ordering (a missing or unreadable record is never
/// refused by the gate, so existing 404/403 shapes survive), the silent VectorUtil skip, and the SystemTaskQueue
/// per-task refusal mapping. Live am7db.
///
/// Actors: svcSwitchUser (a plain user of /Development/ServiceSwitch) is the test subject; the /System
/// administrator is only the actor for the switch writes. The snapshot of every switch is restored in finally.
public class TestServiceSwitchBackend extends BaseTest {

	private static final String ORG = "/Development/ServiceSwitch";

	private BaseRecord user() {
		OrganizationContext o = getTestOrganization(ORG);
		assertNotNull(o);
		BaseRecord u = getCreateUser("svcSwitchUser", o);
		assertNotNull(u);
		return u;
	}

	private BaseRecord note(BaseRecord user) throws Exception {
		ParameterList plist = ParameterList.newParameterList(FieldNames.FIELD_PATH, "~/Notes");
		plist.parameter(FieldNames.FIELD_NAME, "svc-switch-" + UUID.randomUUID());
		BaseRecord n = ioContext.getFactory().newInstance(ModelNames.MODEL_NOTE, user, null, plist);
		n.set(FieldNames.FIELD_TEXT, "Service switch admission fixture.");
		BaseRecord created = ioContext.getAccessPoint().create(user, n);
		assertNotNull("note create", created);
		return created;
	}

	@Test
	public void TestSwitchRoundTripAndRequireEnabled() {
		Map<String, Boolean> snapshot = ServiceTestGate.snapshot();
		try {
			assertEquals(ServerConfigUtil.SERVICE_NAMES.length, snapshot.size());
			assertTrue(ServiceTestGate.setEnabled(ServerConfigUtil.SERVER_TAG, false));
			assertFalse(ServerConfigUtil.isEnabled(ServerConfigUtil.SERVER_TAG));
			try {
				ServerConfigUtil.requireEnabled(ServerConfigUtil.SERVER_TAG);
				fail("requireEnabled must refuse a switched-off service");
			}
			catch(ServiceDisabledException e) {
				assertEquals(ServerConfigUtil.SERVER_TAG, e.getService());
				assertEquals(503, ServiceDisabledException.STATUS);
				assertFalse("the message never carries a URL: " + e.getMessage(), e.getMessage().contains("://"));
			}
			assertTrue(ServiceTestGate.setEnabled(ServerConfigUtil.SERVER_TAG, true));
			assertTrue("setEnabled invalidates the cache, so the change is visible at once", ServerConfigUtil.isEnabled(ServerConfigUtil.SERVER_TAG));
			ServerConfigUtil.requireEnabled(ServerConfigUtil.SERVER_TAG);

			assertFalse("an unknown name is never enabled", ServerConfigUtil.isEnabled("not-a-service"));
			assertFalse("an unknown name is not written", ServiceTestGate.setEnabled("not-a-service", true));
			/// llm is a switch-only record: it has no URL and getServerUrl keeps returning the fallback.
			assertEquals("fallback", ServerConfigUtil.getServerUrl(ServerConfigUtil.SERVER_LLM, "fallback"));
		}
		finally {
			assertTrue(ServiceTestGate.restore(snapshot));
		}
	}

	@Test
	public void TestCheckServiceAdmissionOrdering() throws Exception {
		Map<String, Boolean> snapshot = ServiceTestGate.snapshot();
		try {
			BaseRecord u = user();
			BaseRecord n = note(u);
			String oid = n.get(FieldNames.FIELD_OBJECT_ID);
			assertTrue(ServiceTestGate.setEnabled(ServerConfigUtil.SERVER_EMBEDDING, false));

			/// Missing record: the gate refuses nothing and answers false; the caller's own 404 path runs.
			assertFalse(ioContext.getAccessPoint().checkServiceAdmission(u, ModelNames.MODEL_NOTE, UUID.randomUUID().toString(), false, ServerConfigUtil.SERVER_EMBEDDING));

			/// Existing, readable record with the service off: refused with the service name.
			try {
				ioContext.getAccessPoint().checkServiceAdmission(u, ModelNames.MODEL_NOTE, oid, false, ServerConfigUtil.SERVER_EMBEDDING);
				fail("a readable record with embedding off must be refused");
			}
			catch(ServiceDisabledException e) {
				assertEquals(ServerConfigUtil.SERVER_EMBEDDING, e.getService());
			}

			/// Service on: admitted.
			assertTrue(ServiceTestGate.setEnabled(ServerConfigUtil.SERVER_EMBEDDING, true));
			assertTrue(ioContext.getAccessPoint().checkServiceAdmission(u, ModelNames.MODEL_NOTE, oid, false, ServerConfigUtil.SERVER_EMBEDDING));
		}
		finally {
			assertTrue(ServiceTestGate.restore(snapshot));
		}
	}

	@Test
	public void TestVectorStoreSkipsWhenEmbeddingOff() throws Exception {
		Map<String, Boolean> snapshot = ServiceTestGate.snapshot();
		try {
			assertTrue(ServiceTestGate.setEnabled(ServerConfigUtil.SERVER_EMBEDDING, false));
			VectorUtil vu = ioContext.getVectorUtil();
			assertNotNull(vu);
			assertFalse(vu.isEmbeddingEnabled());
			BaseRecord n = note(user());
			List<BaseRecord> store = vu.createVectorStore(n, "Some content that would be embedded.", ChunkEnumType.UNKNOWN, 0);
			assertNotNull("never null", store);
			assertTrue("embedding off: the vector create is skipped", store.isEmpty());
		}
		finally {
			assertTrue(ServiceTestGate.restore(snapshot));
		}
	}

	private static BaseRecord task(SystemTaskEnumType type, String modelType) throws Exception {
		BaseRecord t = RecordFactory.newInstance(ModelNames.MODEL_TASK_REQUEST);
		t.set("id", UUID.randomUUID().toString());
		t.set("type", type);
		if(modelType != null) {
			t.set("taskModelType", modelType);
		}
		return t;
	}

	@Test
	public void TestTaskQueueRefusesPerTask() throws Exception {
		Map<String, Boolean> snapshot = ServiceTestGate.snapshot();
		try {
			assertArrayEquals(new String[] {ServerConfigUtil.SERVER_LLM}, SystemTaskQueue.servicesForTask(task(SystemTaskEnumType.CHAT, null)));
			assertArrayEquals(new String[] {ServerConfigUtil.SERVER_LLM}, SystemTaskQueue.servicesForTask(task(SystemTaskEnumType.UNKNOWN, OlioModelNames.MODEL_OPENAI_REQUEST)));
			assertArrayEquals(new String[] {ServerConfigUtil.SERVER_SD}, SystemTaskQueue.servicesForTask(task(SystemTaskEnumType.SD_AUTO1111, null)));
			assertArrayEquals(new String[] {ServerConfigUtil.SERVER_SD}, SystemTaskQueue.servicesForTask(task(SystemTaskEnumType.SD_SWARM, null)));
			assertArrayEquals(new String[] {ServerConfigUtil.SERVER_FACE}, SystemTaskQueue.servicesForTask(task(SystemTaskEnumType.PYTHON_FACE, null)));
			assertEquals(0, SystemTaskQueue.servicesForTask(task(SystemTaskEnumType.UNKNOWN, null)).length);

			assertTrue(ServiceTestGate.setEnabled(ServerConfigUtil.SERVER_SD, false));
			BaseRecord sdTask = task(SystemTaskEnumType.SD_SWARM, null);
			assertEquals(ServerConfigUtil.SERVER_SD, SystemTaskQueue.refusedService(sdTask));
			BaseRecord resp = SystemTaskQueue.refusedResponse(sdTask);
			assertNotNull(resp);
			String taskId = sdTask.get("id");
			String respId = resp.get("id");
			assertEquals(taskId, respId);
			assertEquals(ResponseEnumType.INVALID, resp.getEnum("responseType"));

			assertTrue(ServiceTestGate.setEnabled(ServerConfigUtil.SERVER_SD, true));
			assertNull("sd on: the task may run", SystemTaskQueue.refusedService(sdTask));
			assertNull("a task needing no service is never refused", SystemTaskQueue.refusedService(task(SystemTaskEnumType.UNKNOWN, null)));
		}
		finally {
			assertTrue(ServiceTestGate.restore(snapshot));
		}
	}
}
