package org.cote.accountmanager.objects.tests;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.Map;
import java.util.UUID;

import org.cote.accountmanager.io.SystemTaskQueue;
import org.cote.accountmanager.olio.schema.OlioModelNames;
import org.cote.accountmanager.record.BaseRecord;
import org.cote.accountmanager.record.RecordFactory;
import org.cote.accountmanager.schema.ModelNames;
import org.cote.accountmanager.schema.type.ResponseEnumType;
import org.cote.accountmanager.schema.type.SystemTaskEnumType;
import org.cote.accountmanager.util.ServerConfigUtil;
import org.cote.accountmanager.util.SystemTaskUtil;
import org.junit.Test;

/// The worker-side per-task gate, driven through the REAL SystemTaskQueue.execute() loop in local-poll mode (not the
/// static helpers): a task is pended, execute() activates it, and with its service switched off the worker must
/// complete it with an INVALID response carrying the task id - it must never stay in the active set (where it would
/// be stuck forever) and must never reach the outbound SD / LLM / face call.
///
/// "Still active?" is probed with SystemTaskUtil.completeTasks(response): it returns how many ACTIVE tasks matched, so
/// 0 after execute() proves the worker already removed it.
///
/// The SystemTaskUtil queues are process-static; this JVM runs no other poller. The /System admin principal only
/// toggles switches; the snapshot is restored in finally.
public class TestTaskQueueServiceGate extends BaseTest {

	private static BaseRecord task(SystemTaskEnumType type, String modelType) throws Exception {
		BaseRecord t = RecordFactory.newInstance(ModelNames.MODEL_TASK_REQUEST);
		t.set("id", UUID.randomUUID().toString());
		t.set("type", type);
		if(modelType != null) {
			t.set("taskModelType", modelType);
		}
		return t;
	}

	private static void assertRefusedAndCompleted(SystemTaskQueue q, BaseRecord t, String label) throws Exception {
		String id = t.get("id");
		assertTrue("pend " + label, SystemTaskUtil.pendTask(t));
		q.execute();
		BaseRecord resp = SystemTaskUtil.getResponse(id);
		assertNotNull(label + ": the refused task has a response", resp);
		assertEquals(label + ": response carries the task id", id, resp.get("id"));
		assertEquals(label + ": INVALID", ResponseEnumType.INVALID, resp.getEnum("responseType"));
		BaseRecord probe = RecordFactory.newInstance(ModelNames.MODEL_TASK_RESPONSE);
		probe.setValue("id", id);
		assertEquals(label + ": the task is no longer active", 0, SystemTaskUtil.completeTasks(probe));
		/// and it was not left pending either: a second execute processes nothing for it
		assertTrue(label + ": nothing left pending", SystemTaskUtil.activateTasks().stream().noneMatch(x -> id.equals(x.get("id"))));
	}

	@Test
	public void TestRefusedTasksCompleteInvalidAndNeverStayActive() throws Exception {
		Map<String, Boolean> snapshot = ServiceTestGate.snapshot();
		SystemTaskQueue q = new SystemTaskQueue();
		q.setLocalPoll(true);
		try {
			SystemTaskUtil.clear();
			assertTrue(ServiceTestGate.setEnabled(ServerConfigUtil.SERVER_SD, false));
			assertTrue(ServiceTestGate.setEnabled(ServerConfigUtil.SERVER_LLM, false));
			assertTrue(ServiceTestGate.setEnabled(ServerConfigUtil.SERVER_FACE, false));

			assertRefusedAndCompleted(q, task(SystemTaskEnumType.SD_SWARM, null), "SD_SWARM, sd off");
			assertRefusedAndCompleted(q, task(SystemTaskEnumType.SD_AUTO1111, null), "SD_AUTO1111, sd off");
			assertRefusedAndCompleted(q, task(SystemTaskEnumType.CHAT, OlioModelNames.MODEL_OPENAI_REQUEST), "openai request, llm off");
			assertRefusedAndCompleted(q, task(SystemTaskEnumType.PYTHON_FACE, null), "PYTHON_FACE, face off");

			/// Two tasks in ONE batch: both refused, both completed.
			BaseRecord a = task(SystemTaskEnumType.SD_SWARM, null);
			BaseRecord b = task(SystemTaskEnumType.PYTHON_FACE, null);
			SystemTaskUtil.pendTask(a);
			SystemTaskUtil.pendTask(b);
			q.execute();
			assertEquals(ResponseEnumType.INVALID, SystemTaskUtil.getResponse((String) a.get("id")).getEnum("responseType"));
			assertEquals(ResponseEnumType.INVALID, SystemTaskUtil.getResponse((String) b.get("id")).getEnum("responseType"));

			/// The refusal is per task and per service: with sd on, an SD task is no longer refused by the gate.
			/// (Not executed - that would call SwarmUI; refusedService is the exact predicate execute() uses.)
			assertTrue(ServiceTestGate.setEnabled(ServerConfigUtil.SERVER_SD, true));
			assertNull(SystemTaskQueue.refusedService(task(SystemTaskEnumType.SD_SWARM, null)));
			assertEquals(ServerConfigUtil.SERVER_FACE, SystemTaskQueue.refusedService(task(SystemTaskEnumType.PYTHON_FACE, null)));
		}
		finally {
			SystemTaskUtil.clear();
			assertTrue(ServiceTestGate.restore(snapshot));
		}
	}
}
