package org.cote.accountmanager.olio.picturebook;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.cote.accountmanager.io.IOSystem;
import org.cote.accountmanager.io.OrganizationContext;
import org.cote.accountmanager.io.ParameterList;
import org.cote.accountmanager.objects.generated.PolicyResponseType;
import org.cote.accountmanager.objects.tests.BaseTest;
import org.cote.accountmanager.olio.OlioContext;
import org.cote.accountmanager.olio.OlioContextUtil;
import org.cote.accountmanager.olio.picturebook.PbComposeUtil.ComposeResult;
import org.cote.accountmanager.olio.picturebook.PictureBookUtil.DeleteResult;
import org.cote.accountmanager.olio.schema.OlioFieldNames;
import org.cote.accountmanager.olio.schema.OlioModelNames;
import org.cote.accountmanager.record.BaseRecord;
import org.cote.accountmanager.schema.FieldNames;
import org.cote.accountmanager.schema.ModelNames;
import org.cote.accountmanager.schema.type.GroupEnumType;
import org.cote.accountmanager.schema.type.PbBookTypeEnumType;
import org.cote.accountmanager.schema.type.PermissionEnumType;
import org.cote.accountmanager.schema.type.PolicyResponseEnumType;
import org.junit.Before;
import org.junit.Test;

/**
 * Scene authoring on an existing PictureBook (2026-12-02): {@link PbServiceFacade#addScene} and
 * {@link PbServiceFacade#setSceneCharacters}, live on {@code am7db} as {@code testUser1} in
 * {@code /Development/World Building} (the TestPbCompositionRows fixture shape). Every outcome is proven with
 * uncached re-reads, not from the facade's return alone:
 * <ul>
 * <li>add appends, inserts after a named scene, reindexes 0..n-1, never reuses a scene name, marks the scene
 *     userEdited; 404 an after-scene of another book, 400 an over-long title, 409 a ChapBook;</li>
 * <li>set-characters writes the scene roster (the cast compose reads) and, when the scene has a composition,
 *     adds / removes its actor rows (what the render plan reads) and marks it user-edited; a character outside
 *     the book is 404 with nothing written; re-sending the same cast changes nothing;</li>
 * <li>a read-only collaborator is 403 on both, with nothing written.</li>
 * </ul>
 */
public class TestPbSceneAuthoring extends BaseTest {

	private static final String ORG_A = "/Development/World Building";
	private static final String TEST_USER = "testUser1";
	private static final String SECOND_USER = "testUser2";

	@FunctionalInterface
	private interface Call {
		void run() throws Exception;
	}

	@Before
	public void setupEach() throws Exception {
		OlioModelNames.use();
		OlioContextUtil.clearCache();
		ioContext.getAccessPoint().setPermitBulkContainerApproval(false);
	}

	// ─────────────────────────────── addScene ───────────────────────────────

	@Test
	public void addSceneAppendsInsertsAndReindexes() throws Exception {
		BaseRecord u = user();
		long orgId = orgOf(u);
		BaseRecord bk = null;
		BaseRecord other = null;
		try {
			bk = newBook(u, "add");
			BaseRecord s0 = createScene(u, bk, 0, "Opening");
			BaseRecord s1 = createScene(u, bk, 1, "Middle");

			/// Append (no afterSceneObjectId): index 2, a fresh name, userEdited.
			Map<String, Object> a = PbServiceFacade.addScene(u, oidOf(bk), null, "Coda");
			log("append " + a);
			assertEquals(Boolean.TRUE, a.get("created"));
			String aOid = (String) a.get("sceneObjectId");
			BaseRecord aRec = readScene(u, aOid, orgId);
			assertEquals("Coda", aRec.get(OlioFieldNames.FIELD_PB_TITLE));
			assertEquals(Boolean.TRUE, aRec.get(OlioFieldNames.FIELD_PB_USER_EDITED));
			assertEquals("appended scene is last", 2, intOf(aRec.get(OlioFieldNames.FIELD_PB_SCENE_INDEX)));
			assertEquals("the new scene is in its siblings' group", (Object) s0.get(FieldNames.FIELD_GROUP_ID), (Object) aRec.get(FieldNames.FIELD_GROUP_ID));

			/// Insert after the first scene with a blank title: lands at 1, the rest shift down, 0..n-1 with no gaps.
			Map<String, Object> b = PbServiceFacade.addScene(u, oidOf(bk), oidOf(s0), "  ");
			String bOid = (String) b.get("sceneObjectId");
			assertEquals("New scene", readScene(u, bOid, orgId).get(OlioFieldNames.FIELD_PB_TITLE));
			List<String> order = new ArrayList<>();
			Set<String> names = new HashSet<>();
			List<BaseRecord> scenes = PbBookUtil.listScenes(u, bk);
			for(int i = 0; i < scenes.size(); i++) {
				assertEquals("gap-free index", i, intOf(scenes.get(i).get(OlioFieldNames.FIELD_PB_SCENE_INDEX)));
				order.add(oidOf(scenes.get(i)));
				assertTrue("scene names are unique: " + scenes.get(i).get(FieldNames.FIELD_NAME), names.add(scenes.get(i).get(FieldNames.FIELD_NAME)));
			}
			assertEquals(Arrays.asList(oidOf(s0), bOid, oidOf(s1), aOid), order);
			assertEquals("response index matches the reindex", 1, intOf(b.get("sceneIndex")));

			/// Refusals, each writing nothing.
			other = newBook(u, "add-other");
			BaseRecord foreign = createScene(u, other, 0, "Elsewhere");
			final String bookOid = oidOf(bk);
			refused("after-scene of another book", 404, "not found in this book",
				() -> PbServiceFacade.addScene(u, bookOid, oidOf(foreign), "x"));
			char[] longTitle = new char[PbServiceFacade.MAX_SCENE_TITLE + 1];
			Arrays.fill(longTitle, 'x');
			refused("title too long", 400, "longer than",
				() -> PbServiceFacade.addScene(u, bookOid, null, new String(longTitle)));
			assertEquals("refusals wrote no scene", 4, PbBookUtil.listScenes(u, bk).size());

			BaseRecord cb = makeChapBook(u, other);
			refused("ChapBook", 409, "ChapBook pages are added",
				() -> PbServiceFacade.addScene(u, oidOf(cb), null, "x"));
			assertEquals("the ChapBook gained no scene", 1, PbBookUtil.listScenes(u, cb).size());
		}
		finally {
			deleteBook(u, bk);
			deleteBook(u, other);
		}
	}

	// ─────────────────────────────── setSceneCharacters ───────────────────────────────

	/// No composition: only the roster changes; replace-set semantics; a character outside the book is 404 with
	/// nothing written; re-sending the same cast is a no-op.
	@Test
	public void setCharactersWithoutCompositionWritesTheRoster() throws Exception {
		BaseRecord u = user();
		long orgId = orgOf(u);
		BaseRecord bk = null;
		try {
			bk = newBook(u, "cast");
			BookContext bctx = bookContext(u, bk);
			String popPath = bctx.getGroupPath(OlioFieldNames.FIELD_POPULATION);
			BaseRecord mara = createCharPerson(u, popPath, "Mara Quayle " + shortId(), "Mara");
			BaseRecord tobin = createCharPerson(u, popPath, "Tobin Reyes " + shortId(), "Tobin");
			BaseRecord outsider = createCharPerson(u, "~/Characters/SceneAuthoring-" + shortId(), "Outsider " + shortId(), "Out");
			Map<String, Object> added = PbServiceFacade.addScene(u, oidOf(bk), null, "Harbour");
			String sceneOid = (String) added.get("sceneObjectId");

			Map<String, Object> r1 = PbServiceFacade.setSceneCharacters(u, oidOf(bk), sceneOid, Arrays.asList(oidOf(mara), oidOf(tobin)));
			log("set 2 " + r1);
			assertEquals(2, ((List<?>) r1.get("added")).size());
			assertEquals(Boolean.FALSE, r1.get("compositionUpdated"));
			assertEquals(set(oidOf(mara), oidOf(tobin)), rosterOids(u, sceneOid, orgId));

			/// Replace: drop Mara, keep Tobin.
			Map<String, Object> r2 = PbServiceFacade.setSceneCharacters(u, oidOf(bk), sceneOid, Collections.singletonList(oidOf(tobin)));
			assertEquals(Collections.singletonList(oidOf(mara)), r2.get("removed"));
			assertEquals(set(oidOf(tobin)), rosterOids(u, sceneOid, orgId));

			/// Same cast again: nothing added, nothing removed.
			Map<String, Object> r3 = PbServiceFacade.setSceneCharacters(u, oidOf(bk), sceneOid, Collections.singletonList(oidOf(tobin)));
			assertTrue(((List<?>) r3.get("added")).isEmpty());
			assertTrue(((List<?>) r3.get("removed")).isEmpty());

			/// A character that is not of this book: 404, and the roster is untouched (validated before any write).
			final String bookOid = oidOf(bk);
			refused("character outside the book", 404, "Character not found",
				() -> PbServiceFacade.setSceneCharacters(u, bookOid, sceneOid, Arrays.asList(oidOf(mara), oidOf(outsider))));
			assertEquals("a refused call wrote nothing", set(oidOf(tobin)), rosterOids(u, sceneOid, orgId));

			/// Empty list clears the cast.
			PbServiceFacade.setSceneCharacters(u, oidOf(bk), sceneOid, Collections.emptyList());
			assertTrue(rosterOids(u, sceneOid, orgId).isEmpty());
		}
		finally {
			deleteBook(u, bk);
		}
	}

	/// With a composition: actor rows follow the cast (added for a new character, removed for a dropped one),
	/// description-only actors are left alone, and the composition is marked user-edited.
	@Test
	public void setCharactersWithCompositionSyncsActors() throws Exception {
		BaseRecord u = user();
		long orgId = orgOf(u);
		BaseRecord bk = null;
		try {
			bk = newBook(u, "cast-comp");
			BookContext bctx = bookContext(u, bk);
			String popPath = bctx.getGroupPath(OlioFieldNames.FIELD_POPULATION);
			/// Compose BEFORE the characters exist: with no roster, composeMigrated seeds actors from the whole
			/// population (cast tier c), so composing after creating them would pre-seed both and leave nothing to add.
			BaseRecord scene = createScene(u, bk, 0, "Arrival");
			ComposeResult cr = PbComposeUtil.composeMigrated(u, bk, scene, false);
			assertTrue("MIGRATED composition written: " + cr.failureReason, cr.isWritten());
			BaseRecord comp = PbComposeUtil.readComposition(u, oidOf(cr.composition), orgId);
			assertNotNull(comp);
			assertTrue("precondition: no character actors yet", actorCharIds(u, comp).isEmpty());
			BaseRecord mara = createCharPerson(u, popPath, "Mara Quayle " + shortId(), "Mara");
			BaseRecord tobin = createCharPerson(u, popPath, "Tobin Reyes " + shortId(), "Tobin");
			Map<String, Object> desc = PbServiceFacade.addActor(u, oidOf(bk), oidOf(comp),
				Collections.singletonMap(FieldNames.FIELD_DESCRIPTION, "a gull-watcher on the mole"));
			String descActor = (String) desc.get("actorObjectId");

			Map<String, Object> r1 = PbServiceFacade.setSceneCharacters(u, oidOf(bk), oidOf(scene), Arrays.asList(oidOf(mara), oidOf(tobin)));
			log("set with comp " + r1);
			assertEquals(Boolean.TRUE, r1.get("compositionUpdated"));
			assertEquals(2, intOf(r1.get("actorsAdded")));
			assertEquals(set(idOf(mara), idOf(tobin)), actorCharIds(u, comp));
			BaseRecord comp1 = PbComposeUtil.readComposition(u, oidOf(comp), orgId);
			assertEquals("the composition is user-edited after a cast edit", Boolean.TRUE, comp1.get(OlioFieldNames.FIELD_PB_USER_EDITED));

			Map<String, Object> r2 = PbServiceFacade.setSceneCharacters(u, oidOf(bk), oidOf(scene), Collections.singletonList(oidOf(tobin)));
			assertEquals(1, intOf(r2.get("actorsRemoved")));
			assertEquals(0, intOf(r2.get("actorsAdded")));
			assertEquals(set(idOf(tobin)), actorCharIds(u, comp));
			assertNotNull("the description-only actor survives a cast edit", PbComposeUtil.readActor(u, descActor, orgId));
			assertEquals(set(oidOf(tobin)), rosterOids(u, oidOf(scene), orgId));
		}
		finally {
			deleteBook(u, bk);
		}
	}

	// ─────────────────────────────── authorization ───────────────────────────────

	@Test
	public void readOnlyUserIs403AndWritesNothing() throws Exception {
		BaseRecord u = user();
		long orgId = orgOf(u);
		OrganizationContext org = getTestOrganization(ORG_A);
		BaseRecord reader = ioContext.getFactory().getCreateUser(org.getAdminUser(), SECOND_USER, org.getOrganizationId());
		assertNotNull(reader);
		assertNotEquals(idOf(u), idOf(reader));
		BaseRecord bk = null;
		try {
			bk = newBook(u, "cast-ro");
			String slug = bk.get(OlioFieldNames.FIELD_PB_SLUG);
			BookContext bctx = bookContext(u, bk);
			BaseRecord mara = createCharPerson(u, bctx.getGroupPath(OlioFieldNames.FIELD_POPULATION), "Mara Quayle " + shortId(), "Mara");
			BaseRecord scene = createScene(u, bk, 0, "Arrival");

			BaseRecord olio = ioContext.getFactory().findUser(OlioContext.OLIO_USER_NAME, orgId);
			BaseRecord bookGroup = ioContext.getPathUtil().findPath(olio, ModelNames.MODEL_GROUP, PbBookUtil.bookGroupPath(slug),
				GroupEnumType.DATA.toString(), orgId);
			assertNotNull("book group", bookGroup);
			ioContext.getAuthorizationUtil().setEntitlement(org.getAdminUser(), reader, new BaseRecord[] { bookGroup },
				new String[] { "Read" }, new String[] { PermissionEnumType.DATA.toString(), PermissionEnumType.GROUP.toString() });
			ioContext.getAuthorizationUtil().setEntitlement(org.getAdminUser(), reader, new BaseRecord[] { bctx.getWorld() },
				new String[] { "Read" }, new String[] { PermissionEnumType.DATA.toString() });
			BaseRecord asReader = PbBookUtil.readBook(reader, oidOf(bk), orgId);
			assertNotNull("precondition: the reader can READ the book (else the refusal would be a 404)", asReader);
			PolicyResponseType canUpd = ioContext.getAuthorizationUtil().canUpdate(reader, reader, asReader);
			assertFalse("precondition: the reader may NOT update the book", canUpd != null && canUpd.getType() == PolicyResponseEnumType.PERMIT);

			final String bookOid = oidOf(bk);
			refused("reader add scene", 403, "Not authorized to add a scene",
				() -> PbServiceFacade.addScene(reader, bookOid, null, "intruder"));
			refused("reader set characters", 403, "Not authorized to edit a scene's characters",
				() -> PbServiceFacade.setSceneCharacters(reader, bookOid, oidOf(scene), Collections.singletonList(oidOf(mara))));
			assertEquals("no scene was added", 1, PbBookUtil.listScenes(u, bk).size());
			assertTrue("no character was enrolled", rosterOids(u, oidOf(scene), orgId).isEmpty());
		}
		finally {
			deleteBook(u, bk);
		}
	}

	// ─────────────────────────────── helpers ───────────────────────────────

	private Set<String> rosterOids(BaseRecord u, String sceneOid, long orgId) throws Exception {
		BaseRecord scene = readScene(u, sceneOid, orgId);
		List<BaseRecord> parts = IOSystem.getActiveContext().getMemberUtil().findMembers(scene,
			OlioFieldNames.FIELD_PB_CHARACTERS, OlioModelNames.MODEL_CHAR_PERSON, 0L);
		Set<String> out = new HashSet<>();
		for(BaseRecord p : parts) {
			long pid = ((Number) p.get(FieldNames.FIELD_PARTICIPANT_ID)).longValue();
			BaseRecord cp = ioContext.getAccessPoint().findById(u, OlioModelNames.MODEL_CHAR_PERSON, pid);
			assertNotNull("roster member " + pid + " readable", cp);
			out.add(oidOf(cp));
		}
		return out;
	}

	private Set<Long> actorCharIds(BaseRecord u, BaseRecord comp) {
		Set<Long> out = new HashSet<>();
		for(BaseRecord a : PbComposeUtil.listActors(u, comp)) {
			long cid = fkId(a, OlioFieldNames.FIELD_PB_CHARACTER);
			if(cid > 0L) out.add(cid);
		}
		return out;
	}

	@SafeVarargs
	private static <T> Set<T> set(T... vals) {
		return new HashSet<>(Arrays.asList(vals));
	}

	private BaseRecord createScene(BaseRecord u, BaseRecord bk, int index, String title) {
		String slug = bk.get(OlioFieldNames.FIELD_PB_SLUG);
		BaseRecord scene = PbBookUtil.createScene(u, bk, index, title, PbBookUtil.bookGroupPath(slug));
		assertNotNull("createScene " + index, scene);
		return scene;
	}

	private BaseRecord createCharPerson(BaseRecord u, String groupPath, String name, String firstName) throws Exception {
		ParameterList plist = ParameterList.newParameterList(FieldNames.FIELD_PATH, groupPath);
		plist.parameter(FieldNames.FIELD_NAME, name);
		BaseRecord cp = IOSystem.getActiveContext().getFactory().newInstance(OlioModelNames.MODEL_CHAR_PERSON, u, null, plist);
		cp.set(FieldNames.FIELD_NAME, name);
		cp.set(FieldNames.FIELD_FIRST_NAME, firstName);
		cp.set(FieldNames.FIELD_GENDER, "female");
		BaseRecord created = ioContext.getAccessPoint().create(u, cp);
		assertNotNull("create charPerson " + name, created);
		cp.set(FieldNames.FIELD_ID, created.get(FieldNames.FIELD_ID));
		cp.set(FieldNames.FIELD_OBJECT_ID, created.get(FieldNames.FIELD_OBJECT_ID));
		return cp;
	}

	private BaseRecord makeChapBook(BaseRecord u, BaseRecord bk) throws Exception {
		BaseRecord patch = PbGraphUtil.patchOf(bk, OlioModelNames.MODEL_PB_BOOK, OlioFieldNames.FIELD_PB_BOOK_TYPE);
		patch.set(OlioFieldNames.FIELD_PB_BOOK_TYPE, PbBookTypeEnumType.CHAPBOOK.toString());
		assertNotNull("bookType patch", ioContext.getAccessPoint().update(u, patch));
		BaseRecord fresh = PbBookUtil.readBook(u, oidOf(bk), orgOf(u));
		assertTrue("the book reads back as a ChapBook", PbNodeExecutor.isChapBook(fresh));
		return fresh;
	}

	private void refused(String what, int status, String contains, Call c) throws Exception {
		try {
			c.run();
		}
		catch(PictureBookException e) {
			log(what + ": " + e.getStatus() + " " + e.getMessage());
			assertEquals(what + ": status (" + e.getMessage() + ")", status, e.getStatus());
			assertTrue(what + ": message must contain '" + contains + "' but was: " + e.getMessage(), e.getMessage().contains(contains));
			return;
		}
		fail(what + ": expected PictureBookException " + status + " but nothing was thrown");
	}

	private BaseRecord readScene(BaseRecord u, String oid, long orgId) {
		BaseRecord s = PbBookUtil.readScene(u, oid, orgId);
		assertNotNull("scene " + oid, s);
		return s;
	}

	private BookContext bookContext(BaseRecord u, BaseRecord bk) {
		BookContext bctx = PbBookUtil.openBookContext(u, bk);
		assertNotNull("book context", bctx);
		assertNotNull("book world", bctx.getWorld());
		return bctx;
	}

	private BaseRecord newBook(BaseRecord u, String tag) {
		String slug = ("sa-" + tag + "-" + shortId()).toLowerCase();
		BaseRecord bk = PbBookUtil.createBook(u, dataPath(), slug, "Scene authoring " + tag + " " + slug);
		assertNotNull("createBook " + slug, bk);
		log("book " + slug + " " + oidOf(bk));
		return bk;
	}

	private void deleteBook(BaseRecord u, BaseRecord bk) {
		if(bk == null) return;
		try {
			DeleteResult res = PbDeleteUtil.deleteBookComplete(u, oidOf(bk));
			log("cleanup " + bk.get(FieldNames.FIELD_NAME) + ": deleted=" + res.deleted + " reason=" + res.reason);
		}
		catch(Exception e) {
			logger.error("cleanup " + bk.get(FieldNames.FIELD_NAME) + " failed: " + e.getMessage());
		}
	}

	private static String shortId() {
		return UUID.randomUUID().toString().replace("-", "").substring(0, 8);
	}

	private String dataPath() {
		String p = testProperties.getProperty("test.datagen.path");
		assertNotNull("test.datagen.path must be configured", p);
		return p;
	}

	private BaseRecord user() {
		OrganizationContext org = getTestOrganization(ORG_A);
		assertNotNull("Failed to resolve " + ORG_A, org);
		BaseRecord u = ioContext.getFactory().getCreateUser(org.getAdminUser(), TEST_USER, org.getOrganizationId());
		assertNotNull("Failed to resolve " + TEST_USER, u);
		return u;
	}

	private static int intOf(Object o) {
		assertTrue("a number but was " + o, o instanceof Number);
		return ((Number) o).intValue();
	}

	static long orgOf(BaseRecord u) {
		return ((Number) u.get(FieldNames.FIELD_ORGANIZATION_ID)).longValue();
	}

	static long idOf(BaseRecord rec) {
		return ((Number) rec.get(FieldNames.FIELD_ID)).longValue();
	}

	static String oidOf(BaseRecord rec) {
		assertNotNull("record", rec);
		return rec.get(FieldNames.FIELD_OBJECT_ID);
	}

	static long fkId(BaseRecord rec, String field) {
		Object o = (rec != null && rec.hasField(field) ? rec.get(field) : null);
		return (o instanceof BaseRecord ? idOf((BaseRecord) o) : 0L);
	}

	private void log(String msg) {
		logger.info("[scene-authoring] " + msg);
	}
}
