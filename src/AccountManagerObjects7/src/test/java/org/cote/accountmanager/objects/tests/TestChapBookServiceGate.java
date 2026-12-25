package org.cote.accountmanager.objects.tests;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.Arrays;
import java.util.Map;
import java.util.UUID;

import org.cote.accountmanager.exceptions.ServiceDisabledException;
import org.cote.accountmanager.io.IOSystem;
import org.cote.accountmanager.io.OrganizationContext;
import org.cote.accountmanager.io.ParameterList;
import org.cote.accountmanager.olio.picturebook.ChapBookUtil;
import org.cote.accountmanager.olio.picturebook.PictureBookException;
import org.cote.accountmanager.olio.picturebook.PictureBookUtil;
import org.cote.accountmanager.olio.schema.OlioModelNames;
import org.cote.accountmanager.record.BaseRecord;
import org.cote.accountmanager.schema.FieldNames;
import org.cote.accountmanager.schema.ModelNames;
import org.cote.accountmanager.schema.type.GroupEnumType;
import org.cote.accountmanager.util.ServerConfigUtil;
import org.cote.accountmanager.objects.tests.olio.OlioTestUtil;
import org.cote.accountmanager.olio.llm.ChatLibraryUtil;
import org.cote.accountmanager.schema.type.ConnectionDialectEnumType;
import org.cote.accountmanager.schema.type.ConnectionUpstreamEnumType;
import org.junit.Test;

/// Gate ORDER on the three Objects7 admission helpers the ChapBook / PictureBook transports call FIRST, before any
/// checkpoint clear, job submit or synchronous LLM call (plan §Objects7 core 6), plus the blurb entry. Live am7db; no
/// LLM call is made on any path asserted here.
///
///  - ChapBookUtil.checkCreateAdmission(user, poemIds, chatConfig) and the extraction / blurb admissions check BOTH llm
///    tiers against the chatConfig in use (the owner's own test config; its connection off is refused naming it).
///  - ChapBookUtil.checkCreateAdmission: a stranger's (or unknown) poem ids are 404 with llm OFF; the
///    owner's readable poem is ServiceDisabledException(llm); with llm ON it returns normally (the create proceeds).
///  - PictureBookUtil.checkExtractAdmission(user, workOid, llm): unknown / stranger work is 404 with llm off; the
///    owner is refused (503); with llm on it returns the resolved work.
///  - PictureBookUtil.regenerateBlurb(user, sceneOid, cfg): a stranger is denied by authorizeSceneAccess with llm off
///    (a PictureBookException, never a 503); the owner is refused with ServiceDisabledException(llm).
///
/// Subjects svcCbOwner / svcCbStranger (plain users, /Development/ServiceSwitch). Snapshot restored in finally.
public class TestChapBookServiceGate extends BaseTest {

	private static final String ORG = "/Development/ServiceSwitch";

	private BaseRecord createIn(BaseRecord u, String model, String path, String name, String field, String value) throws Exception {
		ParameterList plist = ParameterList.newParameterList(FieldNames.FIELD_PATH, path);
		plist.parameter(FieldNames.FIELD_NAME, name);
		BaseRecord rec = IOSystem.getActiveContext().getFactory().newInstance(model, u, null, plist);
		if(field != null) {
			rec.set(field, value);
		}
		BaseRecord created = IOSystem.getActiveContext().getAccessPoint().create(u, rec);
		assertNotNull("create " + model + " " + name, created);
		return created;
	}

	private static int status(Runnable r) {
		try {
			r.run();
		}
		catch(PictureBookException e) {
			return e.getStatus();
		}
		catch(ServiceDisabledException e) {
			return 503;
		}
		return 200;
	}

	private static void expectRefused(String what, String service, Runnable r) {
		try {
			r.run();
		}
		catch(ServiceDisabledException e) {
			assertEquals(what, service, e.getService());
			return;
		}
		catch(PictureBookException e) {
			fail(what + ": expected ServiceDisabledException, got " + e.getStatus() + " " + e.getMessage());
		}
		fail(what + ": expected ServiceDisabledException, the call completed");
	}

	@Test
	public void TestCreateExtractAndBlurbAdmissionOrder() throws Exception {
		Map<String, Boolean> snapshot = ServiceTestGate.snapshot();
		OrganizationContext o = getTestOrganization(ORG);
		BaseRecord owner = getCreateUser("svcCbOwner", o);
		BaseRecord stranger = getCreateUser("svcCbStranger", o);
		assertNotNull(owner);
		assertNotNull(stranger);
		String sfx = UUID.randomUUID().toString().substring(0, 8);
		final BaseRecord[] cfgHolder = new BaseRecord[1];
		try {
			BaseRecord poem = createIn(owner, OlioModelNames.MODEL_CB_POEM, "~/Data/SvcGatePoems-" + sfx, "Gate Poem " + sfx,
				"text", "The gate is shut,\nthe lamp is out.");
			String poemOid = poem.get(FieldNames.FIELD_OBJECT_ID);
			BaseRecord work = createIn(owner, ModelNames.MODEL_NOTE, "~/Notes", "svc-gate-work-" + sfx,
				FieldNames.FIELD_TEXT, "Chapter one. A door. Chapter two. A key.");
			String workOid = work.get(FieldNames.FIELD_OBJECT_ID);

			/// PB1-shaped scene note under ~/Data/PictureBooks/{book}/Scenes (TestPictureBookSceneAuthz.makeBook).
			long orgId = ((Number) owner.get(FieldNames.FIELD_ORGANIZATION_ID)).longValue();
			String bookPath = "~/Data/PictureBooks/svcgate-" + sfx;
			assertNotNull(ioContext.getPathUtil().makePath(owner, ModelNames.MODEL_GROUP, bookPath, GroupEnumType.DATA.toString(), orgId));
			assertNotNull(ioContext.getPathUtil().makePath(owner, ModelNames.MODEL_GROUP, bookPath + "/Scenes", GroupEnumType.DATA.toString(), orgId));
			BaseRecord scene = createIn(owner, ModelNames.MODEL_NOTE, bookPath + "/Scenes", "Scene 1", "text",
				"{\"title\":\"Scene 1\",\"setting\":\"a gatehouse\",\"action\":\"a key turns\",\"mood\":\"tense\"}");
			String sceneOid = scene.get(FieldNames.FIELD_OBJECT_ID);

			/// The owner's own test chatConfig: its connection is the test's object, enabled by the helper (tier 2).
			final String cfgName = "CB Gate " + sfx;
			final BaseRecord cfg = OlioTestUtil.getCreateChatConfig(owner, cfgName,
				new OlioTestUtil.ConnectionTarget("http://192.0.2.1:11434", null, ConnectionDialectEnumType.OLLAMA, ConnectionUpstreamEnumType.OLLAMA, 10), "qwen3:8b", 10, false);
			assertNotNull(cfg);
			cfgHolder[0] = cfg;

			assertTrue(ServiceTestGate.setEnabled(ServerConfigUtil.SERVER_LLM, false));

			/// --- checkCreateAdmission ---
			assertEquals("stranger's view of the owner's poem: 404", 404, status(() -> ChapBookUtil.checkCreateAdmission(stranger, Arrays.asList(poemOid), cfg)));
			assertEquals("unknown poem: 404", 404, status(() -> ChapBookUtil.checkCreateAdmission(owner, Arrays.asList(UUID.randomUUID().toString()), cfg)));
			assertEquals("no poems: 400", 400, status(() -> ChapBookUtil.checkCreateAdmission(owner, Arrays.asList(), cfg)));
			expectRefused("owner create, llm off", ServerConfigUtil.SERVER_LLM, () -> ChapBookUtil.checkCreateAdmission(owner, Arrays.asList(poemOid), cfg));

			/// --- checkExtractAdmission ---
			assertEquals("stranger work: 404", 404, status(() -> PictureBookUtil.checkExtractLlmAdmission(stranger, workOid, cfgName)));
			assertEquals("unknown work: 404", 404, status(() -> PictureBookUtil.checkExtractLlmAdmission(owner, UUID.randomUUID().toString(), cfgName)));
			expectRefused("owner extract, llm off", ServerConfigUtil.SERVER_LLM, () -> PictureBookUtil.checkExtractLlmAdmission(owner, workOid, cfgName));

			/// --- regenerateBlurb ---
			int strangerBlurb = status(() -> PictureBookUtil.regenerateBlurb(stranger, sceneOid, cfgName));
			assertTrue("stranger blurb is an authorization denial (403/404), never 503: " + strangerBlurb, strangerBlurb == 403 || strangerBlurb == 404);
			expectRefused("owner blurb, llm off", ServerConfigUtil.SERVER_LLM, () -> PictureBookUtil.regenerateBlurb(owner, sceneOid, cfgName));

			/// --- llm ON: the admissions pass ---
			assertTrue(ServiceTestGate.setEnabled(ServerConfigUtil.SERVER_LLM, true));
			ChapBookUtil.checkCreateAdmission(owner, Arrays.asList(UUID.randomUUID().toString(), poemOid), cfg);
			BaseRecord admitted = PictureBookUtil.checkExtractLlmAdmission(owner, workOid, cfgName);
			assertEquals("llm on: the resolved work is returned", workOid, admitted.get(FieldNames.FIELD_OBJECT_ID));
			assertEquals("llm on: the stranger is still 404", 404, status(() -> ChapBookUtil.checkCreateAdmission(stranger, Arrays.asList(poemOid), cfg)));
			/// --- tier 2: /System llm on, the chatConfig's connection OFF -> refused naming the connection; the
			/// stranger is still 404, never 503. A null chatConfig on create is tier 1 only (no LLM call is made then).
			BaseRecord tconn = OlioTestUtil.readConnection(owner, (long) ((BaseRecord) cfg.get("connection")).get(FieldNames.FIELD_ID));
			assertTrue(ChatLibraryUtil.setConnectionEnabled(owner, tconn, false));
			expectRefused("owner create, connection off", ServerConfigUtil.SERVER_LLM, () -> ChapBookUtil.checkCreateAdmission(owner, Arrays.asList(poemOid), cfg));
			expectRefused("owner extract, connection off", ServerConfigUtil.SERVER_LLM, () -> PictureBookUtil.checkExtractLlmAdmission(owner, workOid, cfgName));
			expectRefused("owner blurb, connection off", ServerConfigUtil.SERVER_LLM, () -> PictureBookUtil.regenerateBlurb(owner, sceneOid, cfgName));
			try {
				PictureBookUtil.checkExtractLlmAdmission(owner, workOid, cfgName);
				fail("connection off: extract admission must refuse");
			}
			catch(ServiceDisabledException e) {
				assertEquals(ServiceDisabledException.TIER_CONNECTION, e.getTier());
				assertTrue(e.getMessage(), e.getMessage().contains("'" + tconn.get(FieldNames.FIELD_NAME) + "'"));
			}
			assertEquals("connection off: the stranger is still 404", 404, status(() -> PictureBookUtil.checkExtractLlmAdmission(stranger, workOid, cfgName)));
			ChapBookUtil.checkCreateAdmission(owner, Arrays.asList(poemOid), null);
			assertTrue(ChatLibraryUtil.setConnectionEnabled(owner, tconn, true));

			/// A second service in the set still gates when off (sd is not touched by the snapshot; force it off).
			assertTrue(ServiceTestGate.setEnabled(ServerConfigUtil.SERVER_SD, false));
			expectRefused("llm on, sd off", ServerConfigUtil.SERVER_SD,
				() -> PictureBookUtil.checkExtractAdmission(owner, workOid, ServerConfigUtil.SERVER_LLM, ServerConfigUtil.SERVER_SD));
		}
		finally {
			if(cfgHolder[0] != null) {
				try {
					BaseRecord tc = cfgHolder[0].get("connection");
					ioContext.getAccessPoint().delete(owner, cfgHolder[0]);
					if(tc != null) {
						tc.setSchema(ModelNames.MODEL_CONNECTION);
						ioContext.getAccessPoint().delete(owner, tc);
					}
				}
				catch(Exception e) {
					logger.error("chatConfig cleanup failed: " + e.getMessage());
				}
			}
			assertTrue(ServiceTestGate.restore(snapshot));
		}
	}
}
