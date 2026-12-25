package org.cote.accountmanager.objects.tests;

import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Map;

import org.cote.accountmanager.util.JSONUtil;
import org.cote.accountmanager.util.ServerConfigUtil;
import org.junit.Test;

/// SCRATCH (switch-test-fixes slice, delete after use): turn the /System embedding + llm switches on for a separate
/// test JVM and put them back afterwards. Writes are made by ServiceTestGate as the /System administrator (never a
/// test subject). The snapshot (switch values + which /System records existed) is persisted to the slice's scratch
/// dir between the two JVMs; restore() deletes any record setEnabled created.
public class ScratchSwitchToggle extends BaseTest {
	private static final File SNAP = new File("../../scratch/switch-test-fixes/switch-snapshot.json");

	@Test
	public void enable() throws Exception {
		assertTrue("refusing to overwrite an existing snapshot " + SNAP.getCanonicalPath(), !SNAP.exists());
		ServiceTestGate.Snapshot snap = (ServiceTestGate.Snapshot) ServiceTestGate.snapshot();
		java.util.Map<String, Object> out = new java.util.LinkedHashMap<>();
		out.put("switches", new java.util.LinkedHashMap<>(snap));
		out.put("existing", new java.util.ArrayList<>(snap.getExisting()));
		Files.write(SNAP.toPath(), JSONUtil.exportObject(out).getBytes(StandardCharsets.UTF_8));
		logger.info("[SCRATCH] snapshot " + out + " -> " + SNAP.getCanonicalPath());
		for(String s : new String[] { ServerConfigUtil.SERVER_EMBEDDING, ServerConfigUtil.SERVER_LLM }) {
			assertTrue("switch " + s + " on", ServiceTestGate.setEnabled(s, true));
			assertTrue(s + " reads back on", ServerConfigUtil.isEnabled(s));
		}
		logger.info("[SCRATCH] now " + ServerConfigUtil.listServiceSwitches());
	}

	@SuppressWarnings("unchecked")
	@Test
	public void restore() throws Exception {
		assertTrue("no snapshot at " + SNAP.getCanonicalPath(), SNAP.exists());
		Map<String, Object> in = JSONUtil.importObject(new String(Files.readAllBytes(SNAP.toPath()), StandardCharsets.UTF_8), java.util.LinkedHashMap.class);
		assertNotNull("snapshot did not parse", in);
		ServiceTestGate.Snapshot snap = new ServiceTestGate.Snapshot();
		for(Map.Entry<String, Object> e : ((Map<String, Object>) in.get("switches")).entrySet()) {
			snap.put(e.getKey(), Boolean.TRUE.equals(e.getValue()));
		}
		Object ex = in.get("existing");
		if(ex instanceof java.util.List) {
			for(Object o : (java.util.List<Object>) ex) {
				snap.getExisting().add(String.valueOf(o));
			}
		}
		assertTrue("restore", ServiceTestGate.restore(snap));
		Map<String, Boolean> now = ServerConfigUtil.listServiceSwitches();
		for(Map.Entry<String, Boolean> e : snap.entrySet()) {
			assertTrue("switch " + e.getKey() + " restored to " + e.getValue(), Boolean.TRUE.equals(e.getValue()) == Boolean.TRUE.equals(now.get(e.getKey())));
		}
		logger.info("[SCRATCH] restored " + now);
		assertTrue("delete snapshot", SNAP.delete());
	}
}
