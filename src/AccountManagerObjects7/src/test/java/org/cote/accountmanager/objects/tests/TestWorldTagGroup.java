package org.cote.accountmanager.objects.tests;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.List;
import java.util.UUID;

import org.cote.accountmanager.factory.Factory;
import org.cote.accountmanager.io.OrganizationContext;
import org.cote.accountmanager.io.ParameterList;
import org.cote.accountmanager.io.Query;
import org.cote.accountmanager.io.QueryUtil;
import org.cote.accountmanager.olio.schema.OlioFieldNames;
import org.cote.accountmanager.olio.schema.OlioModelNames;
import org.cote.accountmanager.record.BaseRecord;
import org.cote.accountmanager.schema.FieldNames;
import org.cote.accountmanager.schema.ModelNames;
import org.cote.accountmanager.schema.type.GroupEnumType;
import org.cote.accountmanager.util.DocumentUtil;
import org.cote.accountmanager.util.MembershipStatistic;
import org.junit.Test;

/**
 * Tags applied to an object inside a world land in that world's {@code tagsGroup}, not {@code ~/Tags}
 * (2026-12-02: PictureBook character portraits, stored under {@code .../Worlds/<book>/Gallery/Characters/<name>},
 * were tagged into the tagging user's home). And {@code DocumentUtil.deleteTag} removes the tag's
 * membership rows along with it.
 *
 * The world here is built by the real {@code WorldFactory} (via the factory's {@code olio.world} newInstance),
 * so the expected Tags group is the one the factory itself assigned to {@code tagsGroup} — the test fails
 * if the resolver's path convention ever drifts from the factory's.
 */
public class TestWorldTagGroup extends BaseTest {

	@Test
	public void TestWorldTagsPathConvention() {
		assertEquals("/O/Olio/Universes/Books/Worlds/my-book/Tags",
			DocumentUtil.worldTagsPath("/O/Olio/Universes/Books/Worlds/my-book/Gallery/Characters/Darby"));
		assertEquals("/home/u/Worlds/w1/Tags", DocumentUtil.worldTagsPath("/home/u/Worlds/w1"));
		assertEquals("/home/u/Worlds/w1/Tags", DocumentUtil.worldTagsPath("/home/u/Worlds/w1/Population"));
		assertNull(DocumentUtil.worldTagsPath("/home/u/Gallery/Characters/Darby"));
		assertNull(DocumentUtil.worldTagsPath("/home/u/Worlds/"));
		assertNull(DocumentUtil.worldTagsPath(null));
	}

	@Test
	public void TestTagLandsInWorldTagsGroup() throws Exception {
		OrganizationContext testOrgContext = getTestOrganization("/Development/WorldTagGroup");
		Factory mf = ioContext.getFactory();
		BaseRecord testUser = mf.getCreateUser(testOrgContext.getAdminUser(), "worldTagUser", testOrgContext.getOrganizationId());
		long orgId = testOrgContext.getOrganizationId();
		String testId = UUID.randomUUID().toString().substring(0, 8);

		/// A real world shape: WorldFactory.implement makes <path>/<name>/{Tags,Gallery,...}.
		ParameterList wplist = ParameterList.newParameterList(FieldNames.FIELD_PATH, "~/Worlds");
		wplist.parameter(FieldNames.FIELD_NAME, "tagworld-" + testId);
		BaseRecord world = mf.newInstance(OlioModelNames.MODEL_WORLD, testUser, null, wplist);
		BaseRecord worldTags = world.get(OlioFieldNames.FIELD_TAGS_GROUP);
		BaseRecord gallery = world.get(OlioFieldNames.FIELD_GALLERY);
		assertNotNull("WorldFactory did not create the Tags group", worldTags);
		assertNotNull("WorldFactory did not create the Gallery group", gallery);

		/// An image where a PB character portrait goes: <world>/Gallery/Characters/<name>.
		String imagePath = (String) gallery.get(FieldNames.FIELD_PATH) + "/Characters/Darby";
		ParameterList dplist = ParameterList.newParameterList(FieldNames.FIELD_PATH, imagePath);
		dplist.parameter(FieldNames.FIELD_NAME, "portrait-" + testId + ".png");
		BaseRecord image = ioContext.getAccessPoint().create(testUser, mf.newInstance(ModelNames.MODEL_DATA, testUser, null, dplist));
		assertNotNull("Failed to create the image record", image);

		String tagName = "worldtag-" + testId;
		assertTrue("applyTag failed", DocumentUtil.applyTag(testUser, tagName, ModelNames.MODEL_DATA, image, true));

		BaseRecord tag = findTag(tagName);
		assertNotNull("Tag was not created anywhere", tag);
		long tagGroupId = tag.get(FieldNames.FIELD_GROUP_ID);
		assertEquals("Tag must be in the world's tagsGroup", (long) worldTags.get(FieldNames.FIELD_ID), tagGroupId);

		BaseRecord homeTags = ioContext.getPathUtil().findPath(testUser, ModelNames.MODEL_GROUP, "~/Tags", GroupEnumType.DATA.toString(), orgId);
		if(homeTags != null) {
			assertTrue("Tag must not be in ~/Tags", (long) homeTags.get(FieldNames.FIELD_ID) != tagGroupId);
		}

		/// Re-applying reuses the world tag rather than creating a second one. applyTag returns false here
		/// by design: MemberUtil.member returns false ("Entry already exists") for an existing membership.
		DocumentUtil.applyTag(testUser, tagName, ModelNames.MODEL_DATA, image, true);
		Query cq = QueryUtil.createQuery(ModelNames.MODEL_TAG, FieldNames.FIELD_NAME, tagName);
		cq.field(FieldNames.FIELD_ORGANIZATION_ID, orgId);
		cq.setCache(false);
		assertEquals("Expected exactly one tag named " + tagName, 1, ioContext.getSearch().find(cq).getCount());

		/// The tag cloud for the world's Tags group shows it with one member.
		List<MembershipStatistic> cloud = ioContext.getMemberUtil().countMembers(ModelNames.MODEL_TAG, null, tagGroupId, orgId);
		assertTrue("World tag missing from the world tag cloud", cloud.stream().anyMatch(s -> tagName.equals(s.getName()) && s.getCount() == 1L));
	}

	@Test
	public void TestTagOutsideWorldStaysInHomeTags() throws Exception {
		OrganizationContext testOrgContext = getTestOrganization("/Development/WorldTagGroup");
		Factory mf = ioContext.getFactory();
		BaseRecord testUser = mf.getCreateUser(testOrgContext.getAdminUser(), "worldTagUser", testOrgContext.getOrganizationId());
		long orgId = testOrgContext.getOrganizationId();
		String testId = UUID.randomUUID().toString().substring(0, 8);

		ParameterList dplist = ParameterList.newParameterList(FieldNames.FIELD_PATH, "~/Gallery/NoWorld-" + testId);
		dplist.parameter(FieldNames.FIELD_NAME, "loose-" + testId + ".png");
		BaseRecord image = ioContext.getAccessPoint().create(testUser, mf.newInstance(ModelNames.MODEL_DATA, testUser, null, dplist));
		assertNotNull(image);

		String tagName = "hometag-" + testId;
		assertTrue(DocumentUtil.applyTag(testUser, tagName, ModelNames.MODEL_DATA, image, true));
		BaseRecord tag = findTag(tagName);
		assertNotNull(tag);
		BaseRecord homeTags = ioContext.getPathUtil().findPath(testUser, ModelNames.MODEL_GROUP, "~/Tags", GroupEnumType.DATA.toString(), orgId);
		assertNotNull(homeTags);
		assertEquals("A tag on an object outside any world stays in ~/Tags", (long) homeTags.get(FieldNames.FIELD_ID), (long) tag.get(FieldNames.FIELD_GROUP_ID));
	}

	@Test
	public void TestDeleteTagRemovesMemberships() throws Exception {
		OrganizationContext testOrgContext = getTestOrganization("/Development/WorldTagGroup");
		Factory mf = ioContext.getFactory();
		BaseRecord testUser = mf.getCreateUser(testOrgContext.getAdminUser(), "worldTagUser", testOrgContext.getOrganizationId());
		long orgId = testOrgContext.getOrganizationId();
		String testId = UUID.randomUUID().toString().substring(0, 8);

		String tagName = "junk-" + testId;
		BaseRecord tag = null;
		for(int i = 0; i < 3; i++) {
			ParameterList dplist = ParameterList.newParameterList(FieldNames.FIELD_PATH, "~/Gallery/Junk-" + testId);
			dplist.parameter(FieldNames.FIELD_NAME, "img" + i + ".png");
			BaseRecord image = ioContext.getAccessPoint().create(testUser, mf.newInstance(ModelNames.MODEL_DATA, testUser, null, dplist));
			assertNotNull(image);
			assertTrue(DocumentUtil.applyTag(testUser, tagName, ModelNames.MODEL_DATA, image, true));
		}
		tag = findTag(tagName);
		assertNotNull(tag);
		assertEquals("Precondition: 3 memberships", 3, ioContext.getMemberUtil().getMembers(tag, null, ModelNames.MODEL_DATA).size());

		int removed = DocumentUtil.deleteTag(testUser, tag);
		assertEquals("deleteTag must remove the 3 membership rows", 3, removed);
		assertNull("Tag record must be gone", findTag(tagName));
		List<MembershipStatistic> cloud = ioContext.getMemberUtil().countMembers(ModelNames.MODEL_TAG, null, (long) tag.get(FieldNames.FIELD_GROUP_ID), orgId);
		assertTrue(cloud.stream().noneMatch(s -> tagName.equals(s.getName())));

		/// A non-tag record is refused, not deleted.
		assertEquals(-1, DocumentUtil.deleteTag(testUser, testUser));
	}

	private BaseRecord findTag(String name) {
		Query q = QueryUtil.createQuery(ModelNames.MODEL_TAG, FieldNames.FIELD_NAME, name);
		q.setRequest(new String[] {FieldNames.FIELD_ID, FieldNames.FIELD_OBJECT_ID, FieldNames.FIELD_NAME, FieldNames.FIELD_GROUP_ID, FieldNames.FIELD_ORGANIZATION_ID, FieldNames.FIELD_TYPE});
		q.setCache(false);
		return ioContext.getSearch().findRecord(q);
	}
}
