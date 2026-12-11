package org.cote.accountmanager.olio.picturebook;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.Locale;
import java.util.Map;
import java.util.UUID;

import org.cote.accountmanager.io.OrganizationContext;
import org.cote.accountmanager.io.Query;
import org.cote.accountmanager.io.QueryUtil;
import org.cote.accountmanager.objects.tests.BaseTest;
import org.cote.accountmanager.objects.tests.olio.OlioTestUtil;
import org.cote.accountmanager.olio.OlioContextUtil;
import org.cote.accountmanager.olio.picturebook.PictureBookUtil.DeleteResult;
import org.cote.accountmanager.olio.schema.OlioFieldNames;
import org.cote.accountmanager.olio.schema.OlioModelNames;
import org.cote.accountmanager.record.BaseRecord;
import org.cote.accountmanager.schema.FieldNames;
import org.cote.accountmanager.schema.type.PbLocationKindEnumType;
import org.junit.Before;
import org.junit.Test;

/**
 * "Describe visually" (V3 §14 location description authoring) against the LIVE LLM on the gate's route.
 * <ul>
 *  <li>the owner gets a non-empty prose description written from the scenes set at the location, through the
 *      facade (so the chat config is resolved by name), and <b>nothing is persisted</b> - the stored description
 *      is unchanged on a cache-free re-read;</li>
 *  <li>a stranger in the same organization is refused 404 (cannot read the book) and no LLM call is made for them;</li>
 *  <li>a locked location is refused 409;</li>
 *  <li>an unknown chat config name is refused 404.</li>
 * </ul>
 * The description's wording is the model's and is logged; only "mentions the place" is asserted.
 */
public class TestPbLocationDescribeLive extends BaseTest {

	private static final String ORG_A = "/Development/World Building";
	private static final String TEST_USER = "testUser1";
	private static final String STRANGER_USER = "pbDescribeStranger";
	private static final String CFG_NAME = "PB Describe Live Cfg";
	private static final String STORED_DESC = "A tavern.";

	@Before
	public void setupEach() throws Exception {
		OlioModelNames.use();
		OlioContextUtil.clearCache();
		ioContext.getAccessPoint().setPermitBulkContainerApproval(false);
	}

	@Test
	public void describeProposesWithoutPersistingAndIsGated() throws Exception {
		OrganizationContext org = getTestOrganization(ORG_A);
		assertNotNull(org);
		BaseRecord u = ioContext.getFactory().getCreateUser(org.getAdminUser(), TEST_USER, org.getOrganizationId());
		BaseRecord stranger = ioContext.getFactory().getCreateUser(org.getAdminUser(), STRANGER_USER, org.getOrganizationId());
		assertNotNull(u);
		assertNotNull(stranger);
		long orgId = ((Number) u.get(FieldNames.FIELD_ORGANIZATION_ID)).longValue();
		BaseRecord bk = null;
		BaseRecord cfg = null;
		try {
			cfg = OlioTestUtil.getOllamaOpenAIConfig(u, CFG_NAME, testProperties);
			assertNotNull("chatConfig " + CFG_NAME, cfg);
			logger.info("[pb-describe] route=" + testProperties.getProperty("test.llm.route") + " tier=" + testProperties.getProperty("test.llm.resolvedTier")
				+ " server=" + testProperties.getProperty("test.llm.connection.server") + " model=" + (Object) cfg.get("model"));

			String slug = "pbdesc" + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
			String path = testProperties.getProperty("test.datagen.path");
			assertNotNull("test.datagen.path", path);
			bk = PbBookUtil.createBook(u, path, slug, "PB describe " + slug);
			assertNotNull("createBook", bk);
			String bookOid = bk.get(FieldNames.FIELD_OBJECT_ID);

			BaseRecord loc = PbLocationUtil.getCreateLocation(u, bk, "The Gilded Tankard", STORED_DESC, PbLocationKindEnumType.INTERIOR, null);
			assertNotNull("location", loc);
			String locOid = loc.get(FieldNames.FIELD_OBJECT_ID);

			bindScene(u, bk, slug, 1, "Arrival", "The Gilded Tankard, a low-beamed tavern by the quay, smoke-dark rafters and a long oak bar", loc);
			bindScene(u, bk, slug, 2, "The Taproom", "Inside the Gilded Tankard: ale-stained tables, a wide stone hearth, the fire low", loc);

			/// Owner, through the facade: a real description from the two scenes, nothing written
			long t0 = System.currentTimeMillis();
			Map<String, Object> r = PbServiceFacade.describeLocation(u, bookOid, locOid, CFG_NAME);
			String desc = (String) r.get("description");
			logger.info("[pb-describe] owner (" + (System.currentTimeMillis() - t0) + " ms) scenesUsed=" + r.get("scenesUsed")
				+ " scenesReferencing=" + r.get("scenesReferencing") + " description='" + desc + "'");
			assertNotNull(desc);
			assertTrue("description must be meaningful prose: " + desc, desc.trim().length() > 40);
			assertNotEquals("description must not be the stored text", STORED_DESC, desc.trim());
			assertEquals(2, ((Number) r.get("scenesUsed")).intValue());
			assertEquals(2, ((Number) r.get("scenesReferencing")).intValue());
			assertEquals(Boolean.FALSE, r.get("persisted"));
			String low = desc.toLowerCase(Locale.ROOT);
			assertTrue("description should be about the tavern: " + desc,
				low.contains("tavern") || low.contains("tankard") || low.contains("bar") || low.contains("hearth") || low.contains("rafter") || low.contains("taproom"));
			assertEquals("describe must not persist", STORED_DESC, storedDescription(u, locOid, orgId));

			/// Stranger: cannot read the book, refused 404 before any LLM call
			try {
				PbServiceFacade.describeLocation(stranger, bookOid, locOid, null);
				fail("a stranger must not describe a location in someone else's book");
			}
			catch(PictureBookException e) {
				assertEquals("stranger refused: " + e.getMessage(), 404, e.getStatus());
			}

			/// Unknown chat config name: 404
			try {
				PbServiceFacade.describeLocation(u, bookOid, locOid, "no-such-config-" + slug);
				fail("an unknown chat config must be refused");
			}
			catch(PictureBookException e) {
				assertEquals("unknown config: " + e.getMessage(), 404, e.getStatus());
			}

			/// Locked: 409
			PbLocationUtil.setLocked(u, bk, locOid, true);
			try {
				PbServiceFacade.describeLocation(u, bookOid, locOid, CFG_NAME);
				fail("a locked location must not be described");
			}
			catch(PictureBookException e) {
				assertEquals("locked: " + e.getMessage(), 409, e.getStatus());
			}
			assertEquals("still unchanged", STORED_DESC, storedDescription(u, locOid, orgId));
		}
		finally {
			if(bk != null) {
				try {
					DeleteResult res = PbDeleteUtil.deleteBookComplete(u, bk.get(FieldNames.FIELD_OBJECT_ID));
					logger.info("cleanup: deleted=" + res.deleted + " reason=" + res.reason);
				}
				catch(Exception e) {
					logger.error("cleanup failed: " + e.getMessage());
				}
			}
			if(cfg != null) {
				BaseRecord conn = cfg.get("connection");
				try { ioContext.getAccessPoint().delete(u, cfg); } catch(Exception e) { logger.error(e.getMessage()); }
				if(conn != null) {
					try { ioContext.getAccessPoint().delete(u, conn); } catch(Exception e) { logger.error(e.getMessage()); }
				}
			}
		}
	}

	private void bindScene(BaseRecord u, BaseRecord bk, String slug, int index, String title, String setting, BaseRecord loc) throws Exception {
		BaseRecord scene = PbBookUtil.createScene(u, bk, index, title, PbBookUtil.bookGroupPath(slug));
		assertNotNull("createScene " + index, scene);
		BaseRecord patch = PbGraphUtil.patchOf(scene, OlioModelNames.MODEL_PB_SCENE, OlioFieldNames.FIELD_PB_SETTING, FieldNames.FIELD_LOCATION);
		patch.set(OlioFieldNames.FIELD_PB_SETTING, setting);
		patch.set(FieldNames.FIELD_LOCATION, loc);
		assertNotNull("bind scene " + index, ioContext.getAccessPoint().update(u, patch));
	}

	private String storedDescription(BaseRecord u, String locOid, long orgId) {
		Query q = QueryUtil.createQuery(OlioModelNames.MODEL_PB_LOCATION, FieldNames.FIELD_OBJECT_ID, locOid);
		q.field(FieldNames.FIELD_ORGANIZATION_ID, orgId);
		q.setRequest(new String[] {FieldNames.FIELD_ID, FieldNames.FIELD_OBJECT_ID, FieldNames.FIELD_DESCRIPTION});
		q.setCache(false);
		BaseRecord rec = ioContext.getAccessPoint().find(u, q);
		assertNotNull("location readable by owner", rec);
		return rec.get(FieldNames.FIELD_DESCRIPTION);
	}
}
