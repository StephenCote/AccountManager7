package org.cote.accountmanager.objects.tests;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.cote.accountmanager.data.security.UserPrincipal;
import org.cote.accountmanager.io.ParameterList;
import org.cote.accountmanager.io.Query;
import org.cote.accountmanager.io.QueryUtil;
import org.cote.accountmanager.olio.schema.OlioFieldNames;
import org.cote.accountmanager.olio.schema.OlioModelNames;
import org.cote.accountmanager.record.BaseRecord;
import org.cote.accountmanager.schema.FieldNames;
import org.cote.accountmanager.schema.ModelNames;
import org.cote.accountmanager.util.DocumentUtil;
import org.cote.accountmanager.util.JSONUtil;
import org.cote.rest.services.TagService;
import org.cote.service.util.ServiceUtil;
import org.junit.Before;
import org.junit.Test;

import jakarta.ws.rs.core.Response;

/// TagService.resolveTag (POST /rest/tag/resolve/{type}/{objectId}) and TagService.deleteTags
/// (POST /rest/tag/delete), 2026-12-02. Same in-process pattern as TestModelServicePatch: real service
/// method, real AccessPoint/PBAC, real database, non-admin users only.
///
/// resolveTag: a tag for an image inside a world is created in that world's tagsGroup (the
/// PictureBook portrait case), a caller who cannot read the target gets 404 and nothing is created.
/// deleteTags: the tag and its memberships go; a caller who may not delete the tag gets it back in
/// `failed` and the tag survives.
public class TestTagServiceResolveDelete extends BaseTest {

	private final TagService service = new TagService();
	private BaseRecord owner;
	private BaseRecord stranger;

	@Override
	@Before
	public void setup() {
		super.setup();
		ServiceUtil.clearCache();
		owner = getCreateUser("tagSvcOwner");
		stranger = getCreateUser("tagSvcStranger");
		assertNotNull(owner);
		assertNotNull(stranger);
	}

	private HttpServletRequestMock requestAs(BaseRecord user) {
		return new HttpServletRequestMock(new UserPrincipal((String) user.get(FieldNames.FIELD_NAME), organizationPath));
	}

	private Response resolve(BaseRecord user, String objectId, String name, String type) {
		Map<String, Object> body = new LinkedHashMap<>();
		if(name != null) body.put("name", name);
		if(type != null) body.put("type", type);
		return service.resolveTag(ModelNames.MODEL_DATA, objectId, JSONUtil.exportObject(body), requestAs(user));
	}

	private BaseRecord createImage(BaseRecord user, String path, String name) throws Exception {
		ParameterList plist = ParameterList.newParameterList(FieldNames.FIELD_PATH, path);
		plist.parameter(FieldNames.FIELD_NAME, name);
		BaseRecord img = ioContext.getAccessPoint().create(user, ioContext.getFactory().newInstance(ModelNames.MODEL_DATA, user, null, plist));
		assertNotNull("image create failed", img);
		return img;
	}

	private BaseRecord findTag(String name) {
		Query q = QueryUtil.createQuery(ModelNames.MODEL_TAG, FieldNames.FIELD_NAME, name);
		q.setRequest(new String[] {FieldNames.FIELD_ID, FieldNames.FIELD_OBJECT_ID, FieldNames.FIELD_NAME, FieldNames.FIELD_GROUP_ID, FieldNames.FIELD_ORGANIZATION_ID});
		q.setCache(false);
		return ioContext.getSearch().findRecord(q);
	}

	@Test
	public void TestResolveCreatesTagInWorldTagsGroup() throws Exception {
		String id = UUID.randomUUID().toString().substring(0, 8);
		ParameterList wplist = ParameterList.newParameterList(FieldNames.FIELD_PATH, "~/Worlds");
		wplist.parameter(FieldNames.FIELD_NAME, "svcworld-" + id);
		BaseRecord world = ioContext.getFactory().newInstance(OlioModelNames.MODEL_WORLD, owner, null, wplist);
		BaseRecord worldTags = world.get(OlioFieldNames.FIELD_TAGS_GROUP);
		BaseRecord gallery = world.get(OlioFieldNames.FIELD_GALLERY);
		assertNotNull(worldTags);
		BaseRecord img = createImage(owner, gallery.get(FieldNames.FIELD_PATH) + "/Characters/Darby", "p-" + id + ".png");
		String oid = img.get(FieldNames.FIELD_OBJECT_ID);

		String tagName = "svc-nude-" + id;
		Response r = resolve(owner, oid, tagName, ModelNames.MODEL_DATA);
		assertEquals("resolve as owner: " + r.getEntity(), 200, r.getStatus());
		BaseRecord tag = findTag(tagName);
		assertNotNull(tag);
		assertEquals("tag must be in the world's tagsGroup", (long) worldTags.get(FieldNames.FIELD_ID), (long) tag.get(FieldNames.FIELD_GROUP_ID));

		/// A second resolve returns the same tag, not a duplicate.
		Response r2 = resolve(owner, oid, tagName, ModelNames.MODEL_DATA);
		assertEquals(200, r2.getStatus());
		assertTrue("second resolve must return the same tag", r2.getEntity().toString().contains((String) tag.get(FieldNames.FIELD_OBJECT_ID)));

		/// A stranger who cannot read the image gets 404, and nothing is created.
		String strangerTag = "svc-stranger-" + id;
		Response r3 = resolve(stranger, oid, strangerTag, ModelNames.MODEL_DATA);
		assertEquals(404, r3.getStatus());
		assertNull("no tag may be created for an unreadable target", findTag(strangerTag));

		/// Bad input.
		assertEquals(400, resolve(owner, oid, null, ModelNames.MODEL_DATA).getStatus());
		assertEquals(400, resolve(owner, oid, "x-" + id, "no.such.model").getStatus());
	}

	@Test
	@SuppressWarnings("unchecked")
	public void TestDeleteTagsRemovesTagAndMemberships() throws Exception {
		String id = UUID.randomUUID().toString().substring(0, 8);
		String tagName = "svc-junk-" + id;
		BaseRecord tag = null;
		for(int i = 0; i < 2; i++) {
			BaseRecord img = createImage(owner, "~/Gallery/TagSvc-" + id, "i" + i + ".png");
			assertTrue(DocumentUtil.applyTag(owner, tagName, ModelNames.MODEL_DATA, img, true));
		}
		tag = findTag(tagName);
		assertNotNull(tag);
		String tagOid = tag.get(FieldNames.FIELD_OBJECT_ID);

		/// Stranger: denied, reported in failed, tag survives.
		Response rs = service.deleteTags(JSONUtil.exportObject(new String[] {tagOid}), requestAs(stranger));
		assertEquals(200, rs.getStatus());
		Map<String, Object> outS = JSONUtil.importObject(rs.getEntity().toString(), LinkedHashMap.class);
		assertEquals(0, ((Number) outS.get("deleted")).intValue());
		assertTrue(((List<String>) outS.get("failed")).contains(tagOid));
		assertNotNull("stranger must not be able to delete the tag", findTag(tagName));

		/// Owner: tag and both memberships removed.
		Response ro = service.deleteTags(JSONUtil.exportObject(new String[] {tagOid}), requestAs(owner));
		assertEquals(200, ro.getStatus());
		Map<String, Object> outO = JSONUtil.importObject(ro.getEntity().toString(), LinkedHashMap.class);
		assertEquals("deleted: " + ro.getEntity(), 1, ((Number) outO.get("deleted")).intValue());
		assertEquals("memberships: " + ro.getEntity(), 2, ((Number) outO.get("memberships")).intValue());
		assertNull(findTag(tagName));

		/// Not an array.
		assertEquals(400, service.deleteTags("{\"x\":1}", requestAs(owner)).getStatus());
	}
}
