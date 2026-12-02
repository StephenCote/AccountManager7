package org.cote.accountmanager.olio.picturebook;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.cote.accountmanager.cache.CacheUtil;
import org.cote.accountmanager.io.IOContext;
import org.cote.accountmanager.io.IOSystem;
import org.cote.accountmanager.io.ParameterList;
import org.cote.accountmanager.io.Query;
import org.cote.accountmanager.io.QueryUtil;
import org.cote.accountmanager.objects.tests.BaseTest;
import org.cote.accountmanager.olio.OlioContext;
import org.cote.accountmanager.olio.OlioContextUtil;
import org.cote.accountmanager.olio.schema.OlioModelNames;
import org.cote.accountmanager.olio.sd.SDAPIEnumType;
import org.cote.accountmanager.olio.sd.SDUtil;
import org.cote.accountmanager.record.BaseRecord;
import org.cote.accountmanager.record.RecordFactory;
import org.cote.accountmanager.schema.FieldNames;
import org.cote.accountmanager.schema.ModelNames;
import org.cote.accountmanager.util.AttributeUtil;
import org.cote.accountmanager.util.ByteModelUtil;
import org.junit.Before;
import org.junit.Test;

/// Regression for 2026-12-02 (harlotseight-vol1-sm-docx): a character in a SERIES world got a new portrait that
/// its own series Writer could not view. resolveOwningBookContext always called getCreateBookContext, which checks
/// the non-existent ~/Roles/Olio/Books/{slug} pair and refused the Writer; the reimage fell back to the default
/// context, wrote into the series gallery as the olio principal, and SDUtil.grantCharacterImagePath's isolation
/// guard (correctly) refused to grant the default world's roles there. The health check did not see it because
/// its world tier stops at the world's own groups and never reached Gallery/Characters/{name}.
///
/// Real DB, no SD server (the image write is reproduced as the olio principal exactly as SDUtil writes it),
/// non-admin user.
public class TestPbSeriesCharacterImageGrants extends BaseTest {

	private static String shortId() {
		return UUID.randomUUID().toString().replace("-", "").substring(0, 8);
	}

	@Before
	public void setupEach() {
		OlioContextUtil.clearCache();
		IOSystem.getActiveContext().getAccessPoint().setPermitBulkContainerApproval(false);
	}

	private static List<Map<String, Object>> nestedGaps(PbOlioContextUtil.GrantAudit audit) {
		List<Map<String, Object>> out = new ArrayList<>();
		for(Map<String, Object> g : audit.missingGrants) {
			if("world-nested".equals(g.get("tier"))) {
				out.add(g);
			}
		}
		return out;
	}

	private static BaseRecord readAs(BaseRecord user, BaseRecord data) {
		Query q = QueryUtil.createQuery(ModelNames.MODEL_DATA, FieldNames.FIELD_OBJECT_ID, data.get(FieldNames.FIELD_OBJECT_ID));
		q.field(FieldNames.FIELD_GROUP_ID, data.get(FieldNames.FIELD_GROUP_ID));
		q.setRequest(new String[] {FieldNames.FIELD_ID, FieldNames.FIELD_OBJECT_ID, FieldNames.FIELD_NAME, FieldNames.FIELD_GROUP_ID});
		q.setCache(false);
		return IOSystem.getActiveContext().getAccessPoint().find(user, q);
	}

	@Test
	public void TestSeriesCharacterPortraitIsGrantedAndAudited() throws Exception {
		OlioModelNames.use();
		IOContext ioContext = IOSystem.getActiveContext();
		BaseRecord writer = getCreateUser("pbSeriesImgWriter");
		assertNotNull("writer", writer);
		long orgId = ((Number) writer.get(FieldNames.FIELD_ORGANIZATION_ID)).longValue();
		String dataPath = testProperties.getProperty("test.datagen.path");
		String seriesSlug = "sci" + shortId();

		BaseRecord series = PbSeriesUtil.getCreateSeries(writer, dataPath, seriesSlug, "Series Img " + seriesSlug);
		assertNotNull("series", series);
		BaseRecord olioUser = ioContext.getFactory().findUser(OlioContext.OLIO_USER_NAME, orgId);
		assertNotNull("olio principal", olioUser);

		OlioContext seriesCtx = PbOlioContextUtil.getCreateSeriesContext(writer, dataPath, seriesSlug);
		String galleryPath = seriesCtx.getWorld().get("gallery.path");
		assertNotNull("series world gallery path", galleryPath);
		assertEquals(PbOlioContextUtil.bookWorldPath() + "/" + seriesSlug + "/Gallery", galleryPath);

		/// A series character as the reimage flow sees it: carries the stamped gallery attribute.
		String charName = "Wingbearer " + shortId();
		BaseRecord per = RecordFactory.newInstance(OlioModelNames.MODEL_CHAR_PERSON);
		per.set(FieldNames.FIELD_NAME, charName);
		AttributeUtil.addAttribute(per, SDUtil.ATTR_IMAGE_GALLERY_PATH, galleryPath);

		assertTrue("slug is recognised as a series world", PbOlioContextUtil.isSeriesWorldSlug(writer, seriesSlug));

		/// 1) The fix: the owning context resolves for the series Writer. Before, this returned null after
		///    "Book '<slug>' already exists and <writer> is not entitled to it".
		OlioContextUtil.clearCache();
		OlioContext owning = PbOlioContextUtil.resolveOwningBookContext(writer, dataPath, per, seriesCtx);
		assertNotNull("owning (series) context resolved for the series Writer", owning);
		assertEquals(seriesSlug, owning.getWorld().get(FieldNames.FIELD_NAME));

		/// 2) Reproduce the image write as SDUtil.createPersonImage does: olio principal, makePath, data create.
		String imgPath = SDUtil.resolveCharacterImagePath(owning, per);
		assertEquals(galleryPath + "/Characters/" + charName, imgPath);
		BaseRecord dir = ioContext.getPathUtil().makePath(olioUser, ModelNames.MODEL_GROUP, imgPath, "DATA", orgId);
		assertNotNull("character image group", dir);
		ParameterList plist = ParameterList.newParameterList(FieldNames.FIELD_PATH, imgPath);
		plist.parameter(FieldNames.FIELD_NAME, charName + " - Photo Op - 1 - " + shortId());
		BaseRecord data = ioContext.getFactory().newInstance(ModelNames.MODEL_DATA, olioUser, null, plist);
		data.set(FieldNames.FIELD_CONTENT_TYPE, "image/png");
		ByteModelUtil.setValue(data, new byte[] {1, 2, 3, 4});
		BaseRecord created = ioContext.getAccessPoint().create(olioUser, data);
		assertNotNull("image created as olio principal", created);
		data.set(FieldNames.FIELD_GROUP_ID, dir.get(FieldNames.FIELD_ID));
		CacheUtil.clearCache();

		/// Precondition: freshly-made subgroups carry no grant, so the Writer cannot view the image.
		assertNull("writer cannot read the ungranted image (precondition)", readAs(writer, created));

		/// 3) Health detects it: world-nested gaps on Gallery/Characters and Gallery/Characters/<name>.
		PbOlioContextUtil.GrantAudit before = PbOlioContextUtil.checkGrants(writer, seriesSlug, true);
		List<Map<String, Object>> gaps = nestedGaps(before);
		boolean charGap = false;
		for(Map<String, Object> g : gaps) {
			if(("Gallery/Characters/" + charName).equals(g.get("group"))) {
				charGap = true;
				assertEquals(((Number) dir.get(FieldNames.FIELD_ID)).longValue(), ((Number) g.get("groupId")).longValue());
			}
		}
		assertTrue("health reports the character image group: " + gaps, charGap);
		CacheUtil.clearCache();
		assertNull("checkGrants granted nothing", readAs(writer, created));

		/// 4) The reimage path's own grant, now with the owning series context, repairs it.
		new SDUtil(SDAPIEnumType.SWARM).grantCharacterImagePath(owning, per);
		CacheUtil.clearCache();
		assertNotNull("writer can read the image after the grant", readAs(writer, created));
		PbOlioContextUtil.GrantAudit after = PbOlioContextUtil.checkGrants(writer, seriesSlug, true);
		assertTrue("no world-nested gaps after grant: " + nestedGaps(after), nestedGaps(after).isEmpty());
		assertTrue("series audit clean; error=" + after.error + " roles=" + after.missingRoles + " grants=" + after.missingGrants, after.clean());

		/// 5) The health heal route (evict + re-open the context, whose initialize() runs scanNestedWorldGroups)
		///    also repairs a nested gap - revoke-free check: a new sibling group created after the grant.
		BaseRecord dir2 = ioContext.getPathUtil().makePath(olioUser, ModelNames.MODEL_GROUP, galleryPath + "/Characters/Other " + shortId(), "DATA", orgId);
		assertNotNull("second character group", dir2);
		CacheUtil.clearCache();
		assertFalse("new sibling reported", nestedGaps(PbOlioContextUtil.checkGrants(writer, seriesSlug, true)).isEmpty());
		PbOlioContextUtil.evictBookContext(writer, seriesSlug);
		OlioContextUtil.evictByWorld(orgId, seriesCtx.getWorld().get(FieldNames.FIELD_OBJECT_ID));
		PbOlioContextUtil.getCreateSeriesContext(writer, dataPath, seriesSlug);
		CacheUtil.clearCache();
		assertTrue("re-open heals the nested gap", nestedGaps(PbOlioContextUtil.checkGrants(writer, seriesSlug, true)).isEmpty());

		assertEquals("no chapters torn down", 0, PbSeriesUtil.deleteSeries(writer, series.get(FieldNames.FIELD_OBJECT_ID)));
	}
}
