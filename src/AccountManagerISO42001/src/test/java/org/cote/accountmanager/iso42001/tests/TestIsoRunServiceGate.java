package org.cote.accountmanager.iso42001.tests;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.cote.accountmanager.exceptions.ServiceDisabledException;
import org.cote.accountmanager.iso42001.schema.ISO42001ModelNames;
import org.cote.accountmanager.iso42001.service.ISO42001ServiceFacade;
import org.cote.accountmanager.objects.tests.ServiceTestGate;
import org.cote.accountmanager.objects.tests.olio.OlioTestUtil;
import org.cote.accountmanager.record.BaseRecord;
import org.cote.accountmanager.schema.FieldNames;
import org.cote.accountmanager.util.ServerConfigUtil;
import org.cote.accountmanager.olio.llm.ChatLibraryUtil;
import org.cote.accountmanager.olio.llm.ChatUtil;
import org.junit.Test;

/// ISO42001ServiceFacade.runFromConfig and the deployment llm switch (plan §Objects7 core 8), live am7isotestdb:
///
///  1. an unknown testConfig answers null FIRST, with llm OFF - resolution precedes the switch, so a missing/denied
///     campaign never yields a 503;
///  2. a config whose endpoint chatConfig does not resolve is also null with llm off;
///  3. a real, resolvable campaign throws ServiceDisabledException(llm) with llm off, and NO testRun is persisted;
///  4. tier 2: /System llm on but the endpoint chatConfig's connection disabled is refused the same way, naming it.
///
/// The "llm on" leg is a full bias run against the live LLM; it is covered by TestISO42001Lifecycle and is not repeated
/// here. Subject isoTester (ISO42001BaseTest). The /System admin of am7isotestdb only toggles the switch.
public class TestIsoRunServiceGate extends ISO42001BaseTest {

	private BaseRecord campaign(String endpointName) {
		BaseRecord tc = newRec(ISO42001ModelNames.MODEL_TEST_CONFIG);
		set(tc, FieldNames.FIELD_NAME, "svc-gate-campaign-" + UUID.randomUUID());
		set(tc, FieldNames.FIELD_GROUP_ID, sharedGroupId);
		set(tc, "moduleId", "BIAS");
		List<String> testIds = tc.get("testIds");
		testIds.add("BIAS-HIRE-001");
		set(tc, "testIds", testIds);
		set(tc, "endpointName", endpointName);
		set(tc, "endpointType", "ollama");
		set(tc, "samplesPerGroup", 2);
		set(tc, "tier", 1);
		BaseRecord c = ISO42001ServiceFacade.createConfig(isoTester, tc);
		assertNotNull("createConfig as isoTester", c);
		return c;
	}

	private String tierOf(BaseRecord campaign) {
		try {
			ISO42001ServiceFacade.runFromConfig(isoTester, campaign.get(FieldNames.FIELD_OBJECT_ID));
		}
		catch(ServiceDisabledException e) {
			return e.getTier();
		}
		fail("expected a refusal");
		return null;
	}

	private int countRuns() {
		org.cote.accountmanager.io.Query q = org.cote.accountmanager.io.QueryUtil.createQuery(ISO42001ModelNames.MODEL_TEST_RUN,
			FieldNames.FIELD_GROUP_ID, sharedGroupId);
		q.field(FieldNames.FIELD_ORGANIZATION_ID, orgId);
		q.setCache(false);
		return ioContext.getSearch().count(q);
	}

	@Test
	public void TestUnknownConfigIsNullFirstThenLlmOffThrows() {
		Map<String, Boolean> snapshot = ServiceTestGate.snapshot();
		try {
			assertTrue(ServiceTestGate.setEnabled(ServerConfigUtil.SERVER_LLM, false));

			assertNull("unknown testConfig: null before the switch", ISO42001ServiceFacade.runFromConfig(isoTester, UUID.randomUUID().toString()));

			BaseRecord noEndpoint = campaign("svc-gate-no-such-endpoint-" + UUID.randomUUID());
			assertNull("unresolvable endpoint: null before the switch",
				ISO42001ServiceFacade.runFromConfig(isoTester, noEndpoint.get(FieldNames.FIELD_OBJECT_ID)));

			String endpointName = "ISO42001 Service Gate Chat";
			assertNotNull(OlioTestUtil.getOllamaOpenAIConfig(isoTester, endpointName, testProperties));
			assertNotNull(ISO42001ServiceFacade.resolveChatConfig(isoTester, endpointName));
			BaseRecord real = campaign(endpointName);
			int before = countRuns();
			try {
				ISO42001ServiceFacade.runFromConfig(isoTester, real.get(FieldNames.FIELD_OBJECT_ID));
				fail("a resolvable campaign must be refused while llm is off");
			}
			catch(ServiceDisabledException e) {
				assertEquals(ServerConfigUtil.SERVER_LLM, e.getService());
			}
			assertEquals("the refused run persisted no testRun", before, countRuns());
			assertEquals(ServiceDisabledException.TIER_SYSTEM, tierOf(real));

			/// Tier 2: /System llm ON, the endpoint chatConfig's connection OFF -> refused naming the connection, and
			/// still no testRun. (Both on is the full bias run, covered by TestISO42001Lifecycle.)
			BaseRecord cfg = ISO42001ServiceFacade.resolveChatConfig(isoTester, endpointName);
			BaseRecord ref = cfg.get("connection");
			assertNotNull("endpoint chatConfig carries a connection", ref);
			BaseRecord conn = OlioTestUtil.readConnection(isoTester, (long) ref.get(FieldNames.FIELD_ID));
			assertNotNull(conn);
			assertTrue("the test helper enabled its own connection", ChatUtil.isConnectionEnabled(conn));
			assertTrue(ServiceTestGate.setEnabled(ServerConfigUtil.SERVER_LLM, true));
			assertTrue(ChatLibraryUtil.setConnectionEnabled(isoTester, conn, false));
			try {
				try {
					ISO42001ServiceFacade.runFromConfig(isoTester, real.get(FieldNames.FIELD_OBJECT_ID));
					fail("llm on, connection off: the campaign must be refused");
				}
				catch(ServiceDisabledException e) {
					assertEquals(ServerConfigUtil.SERVER_LLM, e.getService());
					assertEquals(ServiceDisabledException.TIER_CONNECTION, e.getTier());
					assertTrue(e.getMessage(), e.getMessage().contains("'" + conn.get(FieldNames.FIELD_NAME) + "'"));
				}
				assertEquals("the tier-2 refusal persisted no testRun", before, countRuns());
				/// Resolution still precedes the gate: an unknown campaign is null, not a 503, with the connection off.
				assertNull(ISO42001ServiceFacade.runFromConfig(isoTester, UUID.randomUUID().toString()));
			}
			finally {
				assertTrue(ChatLibraryUtil.setConnectionEnabled(isoTester, conn, true));
			}
		}
		finally {
			assertTrue(ServiceTestGate.restore(snapshot));
		}
	}
}
