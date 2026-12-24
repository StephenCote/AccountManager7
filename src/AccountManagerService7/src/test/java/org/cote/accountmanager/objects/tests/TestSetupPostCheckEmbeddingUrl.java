package org.cote.accountmanager.objects.tests;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.util.Arrays;
import java.util.List;
import java.util.Map;

import org.cote.accountmanager.io.IOSystem;
import org.cote.accountmanager.io.OrganizationContext;
import org.cote.accountmanager.io.Query;
import org.cote.accountmanager.io.QueryUtil;
import org.cote.accountmanager.olio.llm.ChatLibraryUtil;
import org.cote.accountmanager.olio.llm.LLMServiceEnumType;
import org.cote.accountmanager.record.BaseRecord;
import org.cote.accountmanager.schema.FieldNames;
import org.cote.accountmanager.schema.ModelNames;
import org.cote.accountmanager.schema.type.OrganizationEnumType;
import org.cote.accountmanager.util.VectorUtil;
import org.cote.accountmanager.util.ServerConfigUtil;
import org.cote.accountmanager.util.SetupUtil;
import org.cote.accountmanager.util.SystemCheckUtil;
import org.junit.Test;

/// Regression for the first-run setup results screen (2026-11-28, found on the DGX Spark): setup writes the
/// /System `embedding` connection record (ServerConfigUtil.putConnection, which invalidates its cache entry),
/// but the embedding checks probe the LIVE EmbeddingUtil, which only ServerConfigRefreshThread repoints at
/// the record - on its next tick. The post-setup report therefore showed the boot web.xml URL instead of
/// the one the operator had just entered. SetupUtil.postSetupSystemCheck must re-resolve the bound servers
/// before it reports.
///
/// Runs on the disposable Service7 H2 fixture, because it has to write the deployment-global /System
/// embedding record; the record is removed again (or restored) afterwards. The live VectorUtil is likewise
/// replaced for the test and put back. The /System admin is only the actor setup itself uses for that write.
public class TestSetupPostCheckEmbeddingUrl extends BaseTest {

	private static final String BOOT_URL = "http://127.0.0.1:1";
	private static final String ENTERED_URL = "http://127.0.0.1:2";

	private BaseRecord findRecord(BaseRecord sysAdmin, long orgId) {
		BaseRecord dir = ChatLibraryUtil.findLibraryDir(sysAdmin, ChatLibraryUtil.LIBRARY_CONNECTIONS);
		if(dir == null) {
			return null;
		}
		Query q = QueryUtil.createQuery(ModelNames.MODEL_CONNECTION, FieldNames.FIELD_NAME, ServerConfigUtil.SERVER_EMBEDDING);
		q.field(FieldNames.FIELD_GROUP_ID, dir.get(FieldNames.FIELD_ID));
		q.field(FieldNames.FIELD_ORGANIZATION_ID, orgId);
		q.setRequest(new String[] {FieldNames.FIELD_ID, FieldNames.FIELD_OBJECT_ID, FieldNames.FIELD_NAME,
			FieldNames.FIELD_GROUP_ID, FieldNames.FIELD_ORGANIZATION_ID, "serverUrl"});
		q.setCache(false);
		return IOSystem.getActiveContext().getSearch().findRecord(q);
	}

	@Test
	public void TestPostSetupCheckReportsTheEnteredEmbeddingUrl() {
		OrganizationContext sys = ioContext.getOrganizationContext(OrganizationContext.SYSTEM_ORGANIZATION, OrganizationEnumType.SYSTEM);
		assertTrue(sys.isInitialized());
		BaseRecord sysAdmin = sys.getAdminUser();
		assertNotNull(sysAdmin);

		BaseRecord existing = findRecord(sysAdmin, sys.getOrganizationId());
		String priorUrl = (existing != null ? existing.get("serverUrl") : null);
		VectorUtil priorVu = ioContext.getVectorUtil();
		/// Service switches default OFF; with embedding off the check is `disabled` and never probes. This
		/// test is about the URL the probe uses, so it switches embedding ON as the /System admin (the
		/// only principal allowed to) and restores the snapshot in finally.
		Map<String, Boolean> switches = ServerConfigUtil.listServiceSwitches();
		try {
			assertTrue("could not switch embedding on", ServerConfigUtil.setEnabled(sysAdmin, ServerConfigUtil.SERVER_EMBEDDING, true));
			/// Boot state: the live client holds the web.xml value.
			ioContext.setVectorUtil(new VectorUtil(LLMServiceEnumType.LOCAL, BOOT_URL, null));
			ServerConfigUtil.invalidate(ServerConfigUtil.SERVER_EMBEDDING);
			/// Setup step 4: the operator's URL is written to the /System record.
			assertTrue("putConnection failed", ServerConfigUtil.putConnection(sysAdmin, ServerConfigUtil.SERVER_EMBEDDING, ENTERED_URL, null));
			assertEquals("precondition: the live client still holds the boot URL",
				BOOT_URL, ioContext.getVectorUtil().getEmbedUtil().getServerUrl());

			Map<String, Object> rep = SetupUtil.postSetupSystemCheck(null, Arrays.asList(OrganizationContext.PUBLIC_ORGANIZATION));
			assertNotNull("post-setup check returned null - see the log", rep);
			@SuppressWarnings("unchecked")
			List<Map<String, Object>> checks = (List<Map<String, Object>>) rep.get("checks");
			Map<String, Object> emb = checks.stream().filter(c -> "embedding".equals(c.get("name"))).findFirst().orElse(null);
			assertNotNull("no embedding check in " + checks, emb);
			@SuppressWarnings("unchecked")
			Map<String, Object> target = (Map<String, Object>) emb.get("target");
			logger.info("embedding check url=" + target.get("url") + " status=" + emb.get("status") + " reason=" + emb.get("reason"));
			assertEquals("the report probed the stale boot URL, not the one setup stored", ENTERED_URL, target.get("url"));
			assertTrue("embedding is on, so the check must have probed (not be disabled): " + emb,
				!SystemCheckUtil.STATUS_DISABLED.equals(emb.get("status")));
			/// voice.stt is no longer a deployment check (STT is the browser's Web Speech API).
			assertTrue("voice.stt is still checked: " + checks, checks.stream().noneMatch(c -> "voice.stt".equals(c.get("name"))));
			assertTrue("voice.tts check missing", checks.stream().anyMatch(c -> "voice.tts".equals(c.get("name"))));
		}
		finally {
			ioContext.setVectorUtil(priorVu);
			ServerConfigUtil.setEnabled(sysAdmin, ServerConfigUtil.SERVER_EMBEDDING, Boolean.TRUE.equals(switches.get(ServerConfigUtil.SERVER_EMBEDDING)));
			if(priorUrl != null) {
				ServerConfigUtil.putConnection(sysAdmin, ServerConfigUtil.SERVER_EMBEDDING, priorUrl, null);
			}
			else {
				BaseRecord created = findRecord(sysAdmin, sys.getOrganizationId());
				if(created != null) {
					ioContext.getRecordUtil().deleteRecord(created);
				}
			}
			ServerConfigUtil.invalidate(null);
			SystemCheckUtil.invalidate();
		}
	}

	/// New default (service switches, 2026-12-24): with embedding OFF the post-setup report shows the
	/// embedding check as `disabled` with zero latency, and no probe is made.
	@Test
	public void TestPostSetupCheckReportsEmbeddingDisabledWhenOff() {
		OrganizationContext sys = ioContext.getOrganizationContext(OrganizationContext.SYSTEM_ORGANIZATION, OrganizationEnumType.SYSTEM);
		assertTrue(sys.isInitialized());
		BaseRecord sysAdmin = sys.getAdminUser();
		assertNotNull(sysAdmin);
		Map<String, Boolean> switches = ServerConfigUtil.listServiceSwitches();
		boolean hadRecord = (findRecord(sysAdmin, sys.getOrganizationId()) != null);
		try {
			assertTrue("could not switch embedding off", ServerConfigUtil.setEnabled(sysAdmin, ServerConfigUtil.SERVER_EMBEDDING, false));
			assertTrue(!ServerConfigUtil.isEnabled(ServerConfigUtil.SERVER_EMBEDDING));
			Map<String, Object> rep = SetupUtil.postSetupSystemCheck(null, Arrays.asList(OrganizationContext.PUBLIC_ORGANIZATION));
			assertNotNull("post-setup check returned null - see the log", rep);
			@SuppressWarnings("unchecked")
			List<Map<String, Object>> checks = (List<Map<String, Object>>) rep.get("checks");
			Map<String, Object> emb = checks.stream().filter(c -> "embedding".equals(c.get("name"))).findFirst().orElse(null);
			assertNotNull("no embedding check in " + checks, emb);
			logger.info("embedding check (off) status=" + emb.get("status") + " reason=" + emb.get("reason"));
			assertEquals(SystemCheckUtil.STATUS_DISABLED, emb.get("status"));
			assertEquals(SystemCheckUtil.REASON_DISABLED, emb.get("reason"));
		}
		finally {
			if(hadRecord) {
				ServerConfigUtil.setEnabled(sysAdmin, ServerConfigUtil.SERVER_EMBEDDING, Boolean.TRUE.equals(switches.get(ServerConfigUtil.SERVER_EMBEDDING)));
			}
			else {
				/// setEnabled created a URL-less record; remove it so the fixture is left as found.
				BaseRecord created = findRecord(sysAdmin, sys.getOrganizationId());
				if(created != null) {
					ioContext.getRecordUtil().deleteRecord(created);
				}
			}
			ServerConfigUtil.invalidate(null);
			SystemCheckUtil.invalidate();
		}
	}
}
