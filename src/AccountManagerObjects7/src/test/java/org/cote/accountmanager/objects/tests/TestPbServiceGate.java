package org.cote.accountmanager.objects.tests;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.Map;
import java.util.UUID;

import org.cote.accountmanager.exceptions.ServiceDisabledException;
import org.cote.accountmanager.io.OrganizationContext;
import org.cote.accountmanager.olio.OlioContextUtil;
import org.cote.accountmanager.olio.picturebook.PbBookUtil;
import org.cote.accountmanager.olio.picturebook.PbDeleteUtil;
import org.cote.accountmanager.olio.picturebook.PbGraphUtil;
import org.cote.accountmanager.olio.picturebook.PbLocationUtil;
import org.cote.accountmanager.olio.picturebook.PbServiceFacade;
import org.cote.accountmanager.olio.picturebook.PictureBookException;
import org.cote.accountmanager.olio.schema.OlioModelNames;
import org.cote.accountmanager.record.BaseRecord;
import org.cote.accountmanager.schema.FieldNames;
import org.cote.accountmanager.schema.type.PbLocationKindEnumType;
import org.cote.accountmanager.util.ServerConfigUtil;
import org.cote.accountmanager.objects.tests.olio.OlioTestUtil;
import org.cote.accountmanager.olio.llm.ChatLibraryUtil;
import org.cote.accountmanager.schema.ModelNames;
import org.cote.accountmanager.schema.type.ConnectionDialectEnumType;
import org.cote.accountmanager.schema.type.ConnectionUpstreamEnumType;
import org.junit.Before;
import org.junit.Test;

/// Gate ORDER on the PbServiceFacade (architecture.md "Feature / product gates sit after authorization and existence
/// checks"), live am7db, no LLM or SD call is ever made:
///
///  - a STRANGER (same org, entitled to nothing) gets the book's 404 with the service OFF - never a 503 that would
///    confirm the book exists;
///  - the OWNER gets ServiceDisabledException(service) with the service off, and the refusal happens BEFORE any
///    write (no workflow is created by a refused location render);
///  - the owner's own existence checks still come first (unknown location 404, no-scenes 409) with the service off;
///  - with the service ON the call proceeds PAST the gate - proven by reaching the next, service-free check
///    (describeLocation's location 404).
///
/// Subject testUser1 / stranger svcPbStranger in /Development/World Building (TestPbLocationUtil's fixture shape);
/// the /System admin principal only toggles switches; snapshot restored and the book deleted in finally.
public class TestPbServiceGate extends BaseTest {

	private static final String ORG_A = "/Development/World Building";

	@Before
	public void setupEach() {
		OlioModelNames.use();
		OlioContextUtil.clearCache();
	}

	private String dataPath() {
		String p = testProperties.getProperty("test.datagen.path");
		assertNotNull("test.datagen.path must be configured", p);
		return p;
	}

	private BaseRecord user(String name) {
		OrganizationContext org = getTestOrganization(ORG_A);
		BaseRecord u = ioContext.getFactory().getCreateUser(org.getAdminUser(), name, org.getOrganizationId());
		assertNotNull(name, u);
		return u;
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

	private static String refusedService(Runnable r) {
		try {
			r.run();
		}
		catch(ServiceDisabledException e) {
			return e.getService();
		}
		catch(PictureBookException e) {
			fail("expected ServiceDisabledException, got PictureBookException " + e.getStatus() + " " + e.getMessage());
		}
		fail("expected ServiceDisabledException, the call completed");
		return null;
	}

	@Test
	public void TestStrangerFirstThenOwnerRefusedThenProceedsWhenOn() {
		Map<String, Boolean> snapshot = ServiceTestGate.snapshot();
		BaseRecord owner = user("testUser1");
		BaseRecord stranger = user("svcPbStranger");
		BaseRecord book = null;
		BaseRecord testCfg = null;
		try {
			String slug = "svcgate" + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
			book = PbBookUtil.createBook(owner, dataPath(), slug, "Service gate " + slug);
			assertNotNull(book);
			String bookOid = book.get(FieldNames.FIELD_OBJECT_ID);
			BaseRecord loc = PbLocationUtil.getCreateLocation(owner, book, "Gate Tower " + slug, "A squat stone tower", PbLocationKindEnumType.EXTERIOR, null);
			assertNotNull(loc);
			String locOid = loc.get(FieldNames.FIELD_OBJECT_ID);
			String sdApi = "SWARM";
			String sdServer = "http://192.0.2.39:7801";

			assertTrue(ServiceTestGate.setEnabled(ServerConfigUtil.SERVER_LLM, false));
			assertTrue(ServiceTestGate.setEnabled(ServerConfigUtil.SERVER_SD, false));

			/// Stranger: 404, both services off, for every gated entry exercised here.
			assertEquals("stranger proposeLocations", 404, status(() -> PbServiceFacade.proposeLocations(stranger, bookOid, null)));
			assertEquals("stranger requestProposeLocations", 404, status(() -> PbServiceFacade.requestProposeLocations(stranger, bookOid, null)));
			assertEquals("stranger describeLocation", 404, status(() -> PbServiceFacade.describeLocation(stranger, bookOid, locOid, null)));
			assertEquals("stranger requestLocationRender", 404, status(() -> PbServiceFacade.requestLocationRender(stranger, bookOid, locOid, null, sdApi, sdServer, false)));
			assertEquals("stranger requestRenderAll", 404, status(() -> PbServiceFacade.requestRenderAll(stranger, bookOid, sdApi, sdServer)));

			/// Owner: the owner's own existence checks first.
			assertEquals("owner, unknown location, sd off: 404 before the gate", 404,
				status(() -> PbServiceFacade.requestLocationRender(owner, bookOid, UUID.randomUUID().toString(), null, sdApi, sdServer, false)));
			assertEquals("owner, a book with no scenes, sd off: the 409 comes before the gate", 409,
				status(() -> PbServiceFacade.requestRenderAll(owner, bookOid, sdApi, sdServer)));

			/// Owner: refused with the service name, before any write.
			assertNull("precondition: no workflow yet", PbGraphUtil.findWorkflow(owner, book));
			assertEquals(ServerConfigUtil.SERVER_SD, refusedService(() -> PbServiceFacade.requestLocationRender(owner, bookOid, locOid, null, sdApi, sdServer, false)));
			assertNull("the refused render created no workflow (ensureWorkflow is after the gate)", PbGraphUtil.findWorkflow(owner, book));
			assertEquals(ServerConfigUtil.SERVER_LLM, refusedService(() -> PbServiceFacade.proposeLocations(owner, bookOid, null)));
			assertEquals(ServerConfigUtil.SERVER_LLM, refusedService(() -> PbServiceFacade.requestProposeLocations(owner, bookOid, null)));
			assertEquals(ServerConfigUtil.SERVER_LLM, refusedService(() -> PbServiceFacade.describeLocation(owner, bookOid, locOid, null)));

			/// llm ON (both tiers): the owner's own test chatConfig, whose connection the helper enables (tier 2).
			/// describeLocation proceeds past the gate to its next, service-free check (location 404).
			assertTrue(ServiceTestGate.setEnabled(ServerConfigUtil.SERVER_LLM, true));
			final String cfgName = "PB Gate " + slug;
			testCfg = OlioTestUtil.getCreateChatConfig(owner, cfgName,
				new OlioTestUtil.ConnectionTarget("http://192.0.2.1:11434", null, ConnectionDialectEnumType.OLLAMA, ConnectionUpstreamEnumType.OLLAMA, 10), "qwen3:8b", 10, false);
			assertNotNull(testCfg);
			int past = status(() -> PbServiceFacade.describeLocation(owner, bookOid, UUID.randomUUID().toString(), cfgName));
			assertEquals("llm on, connection on: the call passes the gate and reaches the location lookup (404)", 404, past);
			/// Tier 2 off: /System llm on, the chatConfig's connection disabled -> refused naming the connection.
			BaseRecord tconn = OlioTestUtil.readConnection(owner, (long) ((BaseRecord) testCfg.get("connection")).get(FieldNames.FIELD_ID));
			assertTrue(ChatLibraryUtil.setConnectionEnabled(owner, tconn, false));
			try {
				PbServiceFacade.describeLocation(owner, bookOid, locOid, cfgName);
				fail("connection off: describeLocation must be refused");
			}
			catch(ServiceDisabledException e) {
				assertEquals(ServerConfigUtil.SERVER_LLM, e.getService());
				assertEquals(ServiceDisabledException.TIER_CONNECTION, e.getTier());
				assertTrue(e.getMessage(), e.getMessage().contains("'" + tconn.get(FieldNames.FIELD_NAME) + "'"));
			}
			/// The stranger is still 404 (not 503) with the connection off.
			assertEquals(404, status(() -> PbServiceFacade.describeLocation(stranger, bookOid, locOid, cfgName)));
			assertTrue(ChatLibraryUtil.setConnectionEnabled(owner, tconn, true));
			/// ...and the stranger is still 404 with it on.
			assertEquals(404, status(() -> PbServiceFacade.describeLocation(stranger, bookOid, locOid, null)));
			/// sd is still off: the location render is still refused, llm on does not open it.
			assertEquals(ServerConfigUtil.SERVER_SD, refusedService(() -> PbServiceFacade.requestLocationRender(owner, bookOid, locOid, null, sdApi, sdServer, false)));
		}
		finally {
			if(book != null) {
				try {
					PbDeleteUtil.deleteBookComplete(owner, book.get(FieldNames.FIELD_OBJECT_ID));
				}
				catch(Exception e) {
					logger.error("book cleanup failed: " + e.getMessage());
				}
			}
			if(testCfg != null) {
				try {
					BaseRecord tc = testCfg.get("connection");
					ioContext.getAccessPoint().delete(owner, testCfg);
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
