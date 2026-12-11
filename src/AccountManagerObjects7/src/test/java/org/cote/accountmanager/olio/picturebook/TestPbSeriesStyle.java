package org.cote.accountmanager.olio.picturebook;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.cote.accountmanager.cache.CacheUtil;
import org.cote.accountmanager.io.IOContext;
import org.cote.accountmanager.io.IOSystem;
import org.cote.accountmanager.io.Query;
import org.cote.accountmanager.io.QueryUtil;
import org.cote.accountmanager.objects.tests.BaseTest;
import org.cote.accountmanager.olio.OlioContext;
import org.cote.accountmanager.olio.OlioContextUtil;
import org.cote.accountmanager.olio.schema.OlioFieldNames;
import org.cote.accountmanager.olio.schema.OlioModelNames;
import org.cote.accountmanager.record.BaseRecord;
import org.cote.accountmanager.record.RecordFactory;
import org.cote.accountmanager.schema.FieldNames;
import org.cote.accountmanager.schema.ModelNames;
import org.cote.accountmanager.schema.type.GroupEnumType;
import org.cote.accountmanager.schema.type.PbStyleScopeEnumType;
import org.cote.accountmanager.schema.type.RoleEnumType;
import org.junit.Before;
import org.junit.FixMethodOrder;
import org.junit.Test;
import org.junit.runners.MethodSorters;

/// Series-level PictureBook style (2026-12-04): PbServiceFacade.getSeriesStyle / putSeriesStyle / lockSeriesStyle /
/// clearStyleOverride, PbStyleResolver origins + segment joins + resolveSeries, and the PbStaleUtil style tier, against
/// the live am7db as non-admin users. Real series + real chapters (PbSeriesUtil.getCreateSeries + PbServiceFacade.createChapter,
/// no manuscript, no LLM) created ONCE per JVM run (lazy static fixture; the cases run in name order and each restores
/// the locks it sets).
///
/// USERS. owner creates the series and both chapters (getCreateSeries enrols it in the series Writer + universe Reader).
/// writer2 is enrolled in the series Writer role and the universe Reader role by the org admin - FIXTURE-ONLY: there is
/// no production shareSeries route yet, this is the same enrolment TestPbListSeriesBooks uses. stranger owns a
/// standalone book of its own, which is how production makes a user a universe Reader (so it can read the series row,
/// which lives in the universe's Book group, but nothing in the series world). noRole is an org member with no Olio
/// role at all (control).
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
public class TestPbSeriesStyle extends BaseTest {
	private static final Logger logger = LogManager.getLogger(TestPbSeriesStyle.class);

	private static final String OWNER = "pbSerStyOwner";
	private static final String WRITER2 = "pbSerStyWriter2";
	private static final String STRANGER = "pbSerStyStranger";
	private static final String NOROLE = "pbSerStyNoRole";
	private static final String STRANGER_BOOK = "pbserstystr";
	private static final String SCRATCH = "~/PbSeriesStyleScratch";

	/// The lazily-created per-JVM fixture.
	private static String seriesSlug;
	private static String seriesOid;
	private static String chapterA;
	private static String chapterB;
	private static String slugA;
	private static String slugB;

	private BaseRecord owner;
	private BaseRecord writer2;
	private BaseRecord stranger;
	private BaseRecord noRole;
	private long orgId;

	@Before
	public void seriesStyleSetup() {
		OlioModelNames.use();
		OlioContextUtil.clearCache();
		owner = getCreateUser(OWNER);
		writer2 = getCreateUser(WRITER2);
		stranger = getCreateUser(STRANGER);
		noRole = getCreateUser(NOROLE);
		assertNotNull(owner);
		assertNotNull(writer2);
		assertNotNull(stranger);
		assertNotNull(noRole);
		orgId = ((Number) owner.get(FieldNames.FIELD_ORGANIZATION_ID)).longValue();
		if(seriesOid == null) {
			buildFixture();
		}
	}

	// ─────────────────────────────── fixture ───────────────────────────────

	private static String shortId() {
		return UUID.randomUUID().toString().replace("-", "").substring(0, 8);
	}

	private String dataPath() {
		String p = testProperties.getProperty("test.datagen.path");
		assertNotNull("test.datagen.path must be configured", p);
		return p;
	}

	private void buildFixture() {
		IOContext io = IOSystem.getActiveContext();
		String tag = shortId();
		String slug = "sst" + tag;
		BaseRecord series = PbSeriesUtil.getCreateSeries(owner, dataPath(), slug, "Series style " + tag);
		assertNotNull("series", series);
		String oid = series.get(FieldNames.FIELD_OBJECT_ID);
		String sa = "ssa" + tag;
		String sb = "ssb" + tag;
		Map<String, Object> a = PbServiceFacade.createChapter(owner, dataPath(), oid, null, sa, "Chapter A " + tag, Integer.valueOf(1), null, null, null, null);
		Map<String, Object> b = PbServiceFacade.createChapter(owner, dataPath(), oid, null, sb, "Chapter B " + tag, Integer.valueOf(2), null, null, null, null);
		BaseRecord olio = io.getFactory().findUser(OlioContext.OLIO_USER_NAME, orgId);
		assertNotNull("olio principal", olio);
		/// FIXTURE-ONLY enrolment (no production shareSeries exists): series Writer + universe Reader, by the org admin.
		BaseRecord writerRole = io.getPathUtil().findPath(olio, ModelNames.MODEL_ROLE, PbOlioContextUtil.seriesWriterRolePath(slug), RoleEnumType.USER.toString(), orgId);
		assertNotNull("series Writer role", writerRole);
		io.getMemberUtil().member(orgContext.getAdminUser(), writerRole, writer2, null, true);
		assertTrue("writer2 is a series Writer", io.getMemberUtil().isMember(writer2, writerRole, null));
		BaseRecord uReader = io.getPathUtil().findPath(olio, ModelNames.MODEL_ROLE, PbOlioContextUtil.universeReaderRolePath(), RoleEnumType.USER.toString(), orgId);
		assertNotNull("universe Reader role", uReader);
		/// member() answers false when the membership already exists (a re-run), so assert the membership itself.
		io.getMemberUtil().member(orgContext.getAdminUser(), uReader, writer2, null, true);
		assertTrue("writer2 is a universe Reader", io.getMemberUtil().isMember(writer2, uReader, null));
		/// The stranger becomes a universe Reader the production way: by owning a standalone book.
		if(PbBookUtil.findBookBySlug(stranger, STRANGER_BOOK, orgId) == null) {
			assertNotNull("stranger's own book", PbBookUtil.createBook(stranger, dataPath(), STRANGER_BOOK, "Stranger's book"));
		}
		CacheUtil.clearCache();
		seriesSlug = slug;
		seriesOid = oid;
		chapterA = (String) a.get("bookObjectId");
		chapterB = (String) b.get("bookObjectId");
		slugA = sa;
		slugB = sb;
		logger.info("Series style fixture: series " + slug + " " + oid + ", chapters " + chapterA + " / " + chapterB);
	}

	// ─────────────────────────────── helpers ───────────────────────────────

	private static Map<String, Object> body(Object... kv) {
		Map<String, Object> m = new LinkedHashMap<>();
		for(int i = 0; i + 1 < kv.length; i += 2) {
			m.put((String) kv[i], kv[i + 1]);
		}
		return m;
	}

	@SuppressWarnings("unchecked")
	private static Map<String, Object> map(Map<String, Object> m, String key) {
		Object o = m.get(key);
		return (o instanceof Map ? (Map<String, Object>) o : Collections.emptyMap());
	}

	@SuppressWarnings("unchecked")
	private static List<Map<String, Object>> list(Map<String, Object> m, String key) {
		Object o = m.get(key);
		return (o instanceof List ? (List<Map<String, Object>>) o : Collections.emptyList());
	}

	private static Map<String, Object> fields(Map<String, Object> dto) {
		return map(map(dto, "effective"), "fields");
	}

	private static Map<String, Object> origins(Map<String, Object> dto) {
		return map(map(dto, "effective"), "origins");
	}

	private static Map<String, Object> chapter(Map<String, Object> seriesDto, String bookOid) {
		for(Map<String, Object> c : list(seriesDto, "chapters")) {
			if(bookOid.equals(c.get("bookObjectId"))) {
				return c;
			}
		}
		fail("chapter " + bookOid + " missing from " + seriesDto.get("chapters"));
		return null;
	}

	private static int status(Runnable r) {
		try {
			r.run();
			return 200;
		}
		catch(PictureBookException e) {
			return e.getStatus();
		}
	}

	/// The series row's style FK by a RAW, uncached, PBAC-free read - test instrumentation independent of who may read it.
	private String rawSeriesStyleOid() {
		Query q = QueryUtil.createQuery(OlioModelNames.MODEL_PB_SERIES, FieldNames.FIELD_OBJECT_ID, seriesOid);
		q.field(FieldNames.FIELD_ORGANIZATION_ID, orgId);
		q.setRequest(new String[] {FieldNames.FIELD_ID, FieldNames.FIELD_OBJECT_ID, OlioFieldNames.FIELD_STYLE});
		q.setCache(false);
		BaseRecord s = IOSystem.getActiveContext().getSearch().findRecord(q);
		assertNotNull("raw series read", s);
		BaseRecord ref = s.get(OlioFieldNames.FIELD_STYLE);
		return (ref != null && ref.hasField(FieldNames.FIELD_OBJECT_ID) ? ref.get(FieldNames.FIELD_OBJECT_ID) : null);
	}

	private long seriesGroupId() {
		BaseRecord g = IOSystem.getActiveContext().getPathUtil().findPath(owner, ModelNames.MODEL_GROUP,
			PbBookUtil.bookGroupPath(seriesSlug), GroupEnumType.DATA.toString(), orgId);
		assertNotNull("series Book group", g);
		return ((Number) g.get(FieldNames.FIELD_ID)).longValue();
	}

	/// Raw count of olio.pb.style rows in a group (instrumentation for "nothing was created").
	private int rawStyleCount(long groupId) {
		Query q = QueryUtil.createQuery(OlioModelNames.MODEL_PB_STYLE, FieldNames.FIELD_GROUP_ID, groupId);
		q.field(FieldNames.FIELD_ORGANIZATION_ID, orgId);
		q.setRequest(new String[] {FieldNames.FIELD_ID, FieldNames.FIELD_OBJECT_ID});
		q.setCache(false);
		BaseRecord[] r = IOSystem.getActiveContext().getSearch().findRecords(q);
		return (r != null ? r.length : 0);
	}

	/// FIXTURE-ONLY: point series.style (or clear it) as the olio principal, the way TestPbStyleResolver.setSeriesStyle does,
	/// so the creation/adoption paths can be exercised again on the one series. Verified by the raw re-read.
	private void fixtureSetSeriesStyle(BaseRecord styleOrNull) throws Exception {
		BaseRecord series = PbSeriesUtil.readSeries(owner, seriesOid, orgId);
		BaseRecord patch = RecordFactory.newInstance(OlioModelNames.MODEL_PB_SERIES, new String[] {
			FieldNames.FIELD_ID, FieldNames.FIELD_OBJECT_ID, FieldNames.FIELD_NAME, OlioFieldNames.FIELD_STYLE});
		patch.set(FieldNames.FIELD_ID, series.get(FieldNames.FIELD_ID));
		patch.set(FieldNames.FIELD_OBJECT_ID, seriesOid);
		patch.set(FieldNames.FIELD_NAME, series.get(FieldNames.FIELD_NAME));
		patch.set(OlioFieldNames.FIELD_STYLE, styleOrNull);
		assertTrue("fixture series.style write", IOSystem.getActiveContext().getRecordUtil().updateRecord(patch));
		CacheUtil.clearCache();
		String want = (styleOrNull != null ? styleOrNull.get(FieldNames.FIELD_OBJECT_ID) : null);
		assertEquals("fixture series.style raw re-read", want, rawSeriesStyleOid());
	}

	private BaseRecord seriesStyle() {
		String oid = rawSeriesStyleOid();
		assertNotNull("series has a style", oid);
		BaseRecord s = PbStyleUtil.readStyle(owner, oid, orgId);
		assertNotNull("owner reads the series style", s);
		return s;
	}

	/// The series style exists with a description (creates it through the facade when an earlier case did not).
	private BaseRecord ensureSeriesStyle() {
		if(rawSeriesStyleOid() == null) {
			PbServiceFacade.putSeriesStyle(owner, seriesOid, body(FieldNames.FIELD_DESCRIPTION, "Series look A",
				OlioFieldNames.FIELD_PB_PALETTE, "teal and sand"));
		}
		return seriesStyle();
	}

	private BaseRecord scratchStyle(String name, PbStyleScopeEnumType scope, String groupPath) throws Exception {
		IOContext io = IOSystem.getActiveContext();
		BaseRecord s = RecordFactory.newInstance(OlioModelNames.MODEL_PB_STYLE);
		io.getRecordUtil().applyNameGroupOwnership(owner, s, name, groupPath, orgId);
		s.set(FieldNames.FIELD_NAME, name);
		s.set(OlioFieldNames.FIELD_PB_SCOPE, scope.toString());
		BaseRecord c = io.getAccessPoint().create(owner, s);
		assertNotNull("create style " + name, c);
		BaseRecord r = PbStyleUtil.readStyle(owner, (String) c.get(FieldNames.FIELD_OBJECT_ID), orgId);
		assertNotNull(r);
		return r;
	}

	private void patchStyle(BaseRecord style, String field, Object value) throws Exception {
		BaseRecord p = RecordFactory.newInstance(OlioModelNames.MODEL_PB_STYLE, new String[] {
			FieldNames.FIELD_ID, FieldNames.FIELD_OBJECT_ID, FieldNames.FIELD_NAME, field});
		p.set(FieldNames.FIELD_ID, style.get(FieldNames.FIELD_ID));
		p.set(FieldNames.FIELD_OBJECT_ID, style.get(FieldNames.FIELD_OBJECT_ID));
		p.set(FieldNames.FIELD_NAME, style.get(FieldNames.FIELD_NAME));
		p.set(field, value);
		assertNotNull("fixture patch " + field, IOSystem.getActiveContext().getAccessPoint().update(owner, p));
	}

	// ─────────────────────────────── cases ───────────────────────────────

	/// First PUT creates a SERIES-scope style in the series world's Book group, sets series.style, and GET reads it.
	@Test
	public void case01FirstPutCreatesSeriesStyle() {
		Map<String, Object> before = PbServiceFacade.getSeriesStyle(owner, seriesOid);
		if(rawSeriesStyleOid() == null) {
			assertNull("no own style before the first PUT", before.get("own"));
			int count = rawStyleCount(seriesGroupId());
			Map<String, Object> put = PbServiceFacade.putSeriesStyle(owner, seriesOid, body(FieldNames.FIELD_DESCRIPTION, "Series look A",
				OlioFieldNames.FIELD_PB_PALETTE, "teal and sand"));
			Map<String, Object> own = map(put, "own");
			assertEquals("SERIES", own.get("scope"));
			assertEquals(seriesSlug + "-series-style", own.get("name"));
			assertNull("created, not adopted", put.get("adoptedStyleObjectId"));
			assertEquals("one style created in the series group", count + 1, rawStyleCount(seriesGroupId()));
			assertEquals("series.style is the new style", own.get("objectId"), rawSeriesStyleOid());
		}
		BaseRecord s = seriesStyle();
		assertEquals("the style lives in the series world's Book group", seriesGroupId(), ((Number) s.get(FieldNames.FIELD_GROUP_ID)).longValue());
		Map<String, Object> got = PbServiceFacade.getSeriesStyle(owner, seriesOid);
		assertEquals(s.get(FieldNames.FIELD_OBJECT_ID), map(got, "own").get("objectId"));
		assertEquals("Series look A", fields(got).get(FieldNames.FIELD_DESCRIPTION));
		assertEquals("SERIES", origins(got).get(FieldNames.FIELD_DESCRIPTION));
		assertEquals(Boolean.TRUE, got.get("canEdit"));
		assertEquals(Boolean.TRUE, got.get("complete"));
		assertEquals("SERIES", list(got, "chain").get(0).get("origin"));
		assertEquals(2, list(got, "chapters").size());
		assertEquals(Boolean.FALSE, got.get("chaptersTruncated"));
	}

	/// A chapter with no style of its own inherits from the series, origin SERIES.
	@Test
	public void case02ChapterWithoutOwnStyleInherits() {
		ensureSeriesStyle();
		Map<String, Object> dto = PbServiceFacade.getStyle(owner, chapterB);
		assertNull("chapter B has no own style", dto.get("own"));
		assertEquals("Series look A", fields(dto).get(FieldNames.FIELD_DESCRIPTION));
		assertEquals("SERIES", origins(dto).get(FieldNames.FIELD_DESCRIPTION));
		assertEquals(seriesOid, dto.get("seriesObjectId"));
		assertEquals(rawSeriesStyleOid(), dto.get("seriesStyleObjectId"));
		assertEquals("SERIES", list(dto, "chain").get(0).get("origin"));
		assertEquals("SERIES", list(dto, "chain").get(0).get("scope"));
	}

	/// A chapter that sets its own description keeps it (origin BOOK), inherits the rest, and the series DTO lists the override.
	@Test
	public void case03ChapterOverrideIsListed() {
		ensureSeriesStyle();
		Map<String, Object> dto = PbServiceFacade.putStyle(owner, chapterA, body(FieldNames.FIELD_DESCRIPTION, "Chapter A look"));
		assertEquals("Chapter A look", fields(dto).get(FieldNames.FIELD_DESCRIPTION));
		assertEquals("BOOK", origins(dto).get(FieldNames.FIELD_DESCRIPTION));
		assertEquals("teal and sand", fields(dto).get(OlioFieldNames.FIELD_PB_PALETTE));
		assertEquals("SERIES", origins(dto).get(OlioFieldNames.FIELD_PB_PALETTE));
		Map<String, Object> s = PbServiceFacade.getSeriesStyle(owner, seriesOid);
		Map<String, Object> a = chapter(s, chapterA);
		assertNotNull(a.get("ownStyleObjectId"));
		assertTrue("description override listed: " + a, ((List<?>) a.get("overrides")).contains(FieldNames.FIELD_DESCRIPTION));
		assertFalse(((List<?>) a.get("overrides")).contains(OlioFieldNames.FIELD_PB_PALETTE));
		assertEquals(Boolean.TRUE, a.get("photorealPinned"));
		assertEquals(Boolean.FALSE, a.get("ownUnreadable"));
		Map<String, Object> b = chapter(s, chapterB);
		assertNull(b.get("ownStyleObjectId"));
		assertTrue(((List<?>) b.get("overrides")).isEmpty());
		assertEquals(Boolean.FALSE, b.get("photorealPinned"));
	}

	/// writer2 (series Writer, fixture-enrolled) can update the series style.
	@Test
	public void case04Writer2CanUpdate() {
		ensureSeriesStyle();
		Map<String, Object> dto = PbServiceFacade.putSeriesStyle(writer2, seriesOid, body(OlioFieldNames.FIELD_PB_EXCLUSIONS, "no text, no logos"));
		assertEquals("no text, no logos", fields(dto).get(OlioFieldNames.FIELD_PB_EXCLUSIONS));
		assertEquals(Boolean.TRUE, dto.get("canEdit"));
		assertEquals("no text, no logos", fields(PbServiceFacade.getSeriesStyle(owner, seriesOid)).get(OlioFieldNames.FIELD_PB_EXCLUSIONS));
	}

	/// listSeriesBooks after its candidate loop moved into readableChapters: unchanged contract (uncapped, ascending by
	/// ordinal, per-chapter readBook as the caller). Covered here because TestPbListSeriesBooks needs a manuscript
	/// (media/HarlotsEight_Vol1_SM.docx) that is not in this checkout.
	@Test
	public void case04bListSeriesBooksUnchanged() {
		List<Map<String, Object>> asWriter = PbServiceFacade.listSeriesBooks(writer2, seriesOid);
		assertEquals("entitled non-owner sees both chapters", 2, asWriter.size());
		assertEquals(chapterA, asWriter.get(0).get("objectId"));
		assertEquals(chapterB, asWriter.get(1).get("objectId"));
		assertEquals(Integer.valueOf(1), asWriter.get(0).get("chapter"));
		assertEquals(seriesOid, asWriter.get(0).get("seriesObjectId"));
		assertEquals(2, PbServiceFacade.listSeriesBooks(owner, seriesOid).size());
		assertEquals("non-entitled stranger sees none", 0, PbServiceFacade.listSeriesBooks(stranger, seriesOid).size());
		assertEquals("org member with no role sees none", 0, PbServiceFacade.listSeriesBooks(noRole, seriesOid).size());
		assertEquals(404, status(() -> PbServiceFacade.listSeriesBooks(owner, "00000000-0000-0000-0000-000000000000")));
	}

	/// olio.pb.series.style is `followReference: false` (Stephen, 2026-12-04). Before that change PolicyUtil followed
	/// the non-null `style` ref on every series-row read, and the style sits in the series world's Book group, which
	/// only the series role pair can read - so once a style was set, a universe Reader not entitled to the series got
	/// AUDIT DENY on the ROW itself (getSeriesStyle 404, readSeries / findSeriesBySlug null). Now the row is
	/// authorized on its own, and the style is authorized on its own read (PbStyleUtil.readStyle in the resolver):
	/// the stranger sees the series identity and a chain truncated AT the series style, with none of its values.
	@Test
	public void case05StrangerSeesIdentityOnlyNoRoleIs404() throws Exception {
		BaseRecord s = ensureSeriesStyle();
		String styleOid = s.get(FieldNames.FIELD_OBJECT_ID);
		String seriesDescription = fields(PbServiceFacade.getSeriesStyle(owner, seriesOid)).get(FieldNames.FIELD_DESCRIPTION) + "";
		assertEquals("fixture: the series style is set", styleOid, rawSeriesStyleOid());

		/// Regression (failed before followReference:false): the series row itself is readable to the stranger
		/// while a series style is set.
		assertNotNull("readSeries as the universe-Reader stranger with a series style set",
			PbSeriesUtil.readSeries(stranger, seriesOid, orgId));
		BaseRecord bySlug = PbSeriesUtil.findSeriesBySlug(stranger, seriesSlug, orgId);
		assertNotNull("findSeriesBySlug as the universe-Reader stranger with a series style set", bySlug);
		assertEquals(seriesOid, bySlug.get(FieldNames.FIELD_OBJECT_ID));
		/// ...while the style is still refused on its own read.
		assertNull("the style itself is still unreadable to the stranger", PbStyleUtil.readStyle(stranger, styleOid, orgId));

		Map<String, Object> dto = PbServiceFacade.getSeriesStyle(stranger, seriesOid);
		assertEquals(seriesOid, dto.get("seriesObjectId"));
		assertNotNull("series identity: name", dto.get("seriesName"));
		assertEquals(Boolean.FALSE, dto.get("canEdit"));
		assertNull("no own style disclosed", dto.get("own"));
		assertNull("no style group disclosed to a non-editor", dto.get("styleGroupId"));
		assertTrue("no chapters visible", list(dto, "chapters").isEmpty());
		assertEquals("truncated AT the series style", styleOid, dto.get("truncatedAt"));
		assertEquals("truncated on an olio.pb.style", OlioModelNames.MODEL_PB_STYLE, dto.get("truncatedModel"));
		assertEquals(Boolean.FALSE, dto.get("complete"));
		assertTrue("no hop walked past the truncation: " + dto.get("chain"), list(dto, "chain").isEmpty());
		Map<String, Object> eff = fields(dto);
		assertNotEquals("no series-style value leaks: " + eff, seriesDescription, String.valueOf(eff.get(FieldNames.FIELD_DESCRIPTION)));
		/// The Java map carries every style field key; all are null (absent on the wire, NON_EMPTY).
		assertTrue("no effective field values at all from a chain truncated at its first hop: " + eff,
			eff.values().stream().allMatch(v -> v == null));
		assertTrue("no field sourced from the series: " + dto.get("effective"), ((Map<?, ?>) ((Map<?, ?>) dto.get("effective")).get("origins")).isEmpty());

		assertEquals("noRole control (no universe role): 404", 404, status(() -> PbServiceFacade.getSeriesStyle(noRole, seriesOid)));
		assertNull("noRole cannot read the series row", PbSeriesUtil.readSeries(noRole, seriesOid, orgId));
		assertEquals(404, status(() -> PbServiceFacade.getSeriesStyle(owner, "00000000-0000-0000-0000-000000000000")));
		assertEquals(400, status(() -> PbServiceFacade.getSeriesStyle(owner, " ")));
		assertEquals(401, status(() -> PbServiceFacade.getSeriesStyle(null, seriesOid)));
	}

	/// Refusals in gate order, and nothing is created, re-pointed or patched. With followReference:false the stranger
	/// can read the series row whether or not a style is set, so its PUT and lock are the 403 (entitlement before body
	/// validation) in both states; noRole cannot read the row and gets the non-disclosing 404.
	private Query seriesProjection(String... request) {
		Query q = QueryUtil.createQuery(OlioModelNames.MODEL_PB_SERIES, FieldNames.FIELD_OBJECT_ID, seriesOid);
		q.field(FieldNames.FIELD_ORGANIZATION_ID, orgId);
		q.setRequest(request);
		q.expandRequestPaths();
		q.setCache(false);
		return q;
	}

	/// Core PBAC (PolicyUtil.getSchemaRules + AccessPoint.list): content projected THROUGH the followReference:false
	/// series.style field is the style's content and needs the style's READ. Before the fix the stranger's list with
	/// style.description returned the description (live probe 2026-12-10: "Smoke: ink and wash") while a direct style
	/// read was 404. An identity-only stub (readSeries) still reads, which is what followReference:false is for.
	@Test
	public void case05bProjectionThroughStyleNeedsStyleRead() throws Exception {
		BaseRecord s = ensureSeriesStyle();
		String styleOid = s.get(FieldNames.FIELD_OBJECT_ID);
		String desc = s.get(FieldNames.FIELD_DESCRIPTION);
		assertNotNull("fixture: the series style has a description", desc);
		IOContext io = IOSystem.getActiveContext();
		CacheUtil.clearCache();

		/// Owner: entitled to the style, so the projection is returned.
		BaseRecord[] own = io.getAccessPoint().list(owner, seriesProjection(FieldNames.FIELD_ID, FieldNames.FIELD_OBJECT_ID, FieldNames.FIELD_NAME, "style.description")).getResults();
		assertEquals("owner list with style.description", 1, own.length);
		BaseRecord ownStyle = own[0].get(OlioFieldNames.FIELD_STYLE);
		assertNotNull("owner sees the projected style", ownStyle);
		assertEquals("owner sees the style description", desc, ownStyle.get(FieldNames.FIELD_DESCRIPTION));
		assertNotNull("owner find with style.description", io.getAccessPoint().find(owner, seriesProjection(FieldNames.FIELD_ID, FieldNames.FIELD_OBJECT_ID, FieldNames.FIELD_NAME, "style.description")));

		/// Stranger (universe Reader, not entitled to the style): the projection is refused, list and find.
		QueryResultHolder.check(io.getAccessPoint().list(stranger, seriesProjection(FieldNames.FIELD_ID, FieldNames.FIELD_OBJECT_ID, FieldNames.FIELD_NAME, "style.description")), desc);
		assertNull("stranger find with style.description is refused",
			io.getAccessPoint().find(stranger, seriesProjection(FieldNames.FIELD_ID, FieldNames.FIELD_OBJECT_ID, FieldNames.FIELD_NAME, "style.description")));

		/// planMost (what /rest/model/{type}/{oid}/full does) does not nest a followReference:false field at all
		/// (measured 2026-12-11: the row carries only style_FK), so the stranger keeps the row and gets no style content.
		Query full = QueryUtil.createQuery(OlioModelNames.MODEL_PB_SERIES, FieldNames.FIELD_OBJECT_ID, seriesOid);
		full.field(FieldNames.FIELD_ORGANIZATION_ID, orgId);
		full.planMost(true);
		full.setCache(false);
		BaseRecord strangerFull = io.getAccessPoint().find(stranger, full);
		assertNotNull("stranger planMost find keeps the series row", strangerFull);
		BaseRecord fullStyle = strangerFull.hasField(OlioFieldNames.FIELD_STYLE) ? strangerFull.get(OlioFieldNames.FIELD_STYLE) : null;
		assertTrue("planMost discloses no style content to the stranger: " + fullStyle,
			fullStyle == null || !fullStyle.hasField(FieldNames.FIELD_DESCRIPTION) || fullStyle.get(FieldNames.FIELD_DESCRIPTION) == null);
		Query fullOwn = QueryUtil.createQuery(OlioModelNames.MODEL_PB_SERIES, FieldNames.FIELD_OBJECT_ID, seriesOid);
		fullOwn.field(FieldNames.FIELD_ORGANIZATION_ID, orgId);
		fullOwn.planMost(true);
		fullOwn.setCache(false);
		assertNotNull("owner planMost find", io.getAccessPoint().find(owner, fullOwn));

		/// Identity-only stub still reads for the stranger: list, find, readSeries.
		BaseRecord[] stub = io.getAccessPoint().list(stranger, seriesProjection(FieldNames.FIELD_ID, FieldNames.FIELD_OBJECT_ID, FieldNames.FIELD_NAME, OlioFieldNames.FIELD_STYLE)).getResults();
		BaseRecord[] ownStub = io.getAccessPoint().list(owner, seriesProjection(FieldNames.FIELD_ID, FieldNames.FIELD_OBJECT_ID, FieldNames.FIELD_NAME, OlioFieldNames.FIELD_STYLE)).getResults();
		String stubShape = (ownStub.length == 1 && ownStub[0].get(OlioFieldNames.FIELD_STYLE) != null ? ((BaseRecord) ownStub[0].get(OlioFieldNames.FIELD_STYLE)).toString() : "none");
		assertEquals("stranger list with the bare style ref; owner's stub = " + stubShape, 1, stub.length);
		BaseRecord stubStyle = stub[0].get(OlioFieldNames.FIELD_STYLE);
		if(stubStyle != null) {
			assertEquals("the stub carries the style identity", styleOid, stubStyle.get(FieldNames.FIELD_OBJECT_ID));
			assertNull("the stub carries no description", stubStyle.hasField(FieldNames.FIELD_DESCRIPTION) ? stubStyle.get(FieldNames.FIELD_DESCRIPTION) : null);
		}
		assertNotNull("stranger find with the bare style ref",
			io.getAccessPoint().find(stranger, seriesProjection(FieldNames.FIELD_ID, FieldNames.FIELD_OBJECT_ID, FieldNames.FIELD_NAME, OlioFieldNames.FIELD_STYLE)));
		assertNotNull("readSeries as the stranger", PbSeriesUtil.readSeries(stranger, seriesOid, orgId));
	}

	/// Small holder so the stranger list assertion reads as one line and reports what leaked.
	private static final class QueryResultHolder {
		static void check(org.cote.accountmanager.io.QueryResult qr, String desc) {
			assertNotNull("list returns a result object", qr);
			BaseRecord[] r = qr.getResults();
			if(r != null) {
				for(BaseRecord x : r) {
					BaseRecord st = x.get(OlioFieldNames.FIELD_STYLE);
					String leaked = (st != null && st.hasField(FieldNames.FIELD_DESCRIPTION) ? st.get(FieldNames.FIELD_DESCRIPTION) : null);
					assertNotEquals("style description leaked to the stranger", desc, leaked);
				}
			}
			assertTrue("stranger list with style.description is refused (got " + (r == null ? 0 : r.length) + " rows)", r == null || r.length == 0);
		}
	}

	@Test
	public void case06StrangerAndNoRoleWritesRefused() throws Exception {
		BaseRecord styleRec = ensureSeriesStyle();
		String styleBefore = styleRec.get(FieldNames.FIELD_OBJECT_ID);
		long gid = seriesGroupId();
		int count = rawStyleCount(gid);
		Map<String, Object> b = body(FieldNames.FIELD_DESCRIPTION, "hijack");
		String descBefore = fields(PbServiceFacade.getSeriesStyle(owner, seriesOid)).get(FieldNames.FIELD_DESCRIPTION) + "";
		Object lockedBefore = PbStyleUtil.readStyle(owner, styleBefore, orgId).get(OlioFieldNames.FIELD_PB_LOCKED);

		/// Style set.
		assertEquals("stranger PUT 403 (readable, not entitled)", 403, status(() -> PbServiceFacade.putSeriesStyle(stranger, seriesOid, b)));
		assertEquals("stranger PUT with a bad body is still 403 (403 before 400)", 403,
			status(() -> PbServiceFacade.putSeriesStyle(stranger, seriesOid, body("nope", "x"))));
		assertEquals("stranger lock 403", 403, status(() -> PbServiceFacade.lockSeriesStyle(stranger, seriesOid, true)));
		assertEquals("stranger unlock 403", 403, status(() -> PbServiceFacade.lockSeriesStyle(stranger, seriesOid, false)));
		assertEquals("stranger clear on a chapter it cannot read is 404", 404, status(() -> PbServiceFacade.clearStyleOverride(stranger, chapterA, java.util.Arrays.asList(FieldNames.FIELD_DESCRIPTION))));
		assertEquals("noRole PUT 404 (not readable)", 404, status(() -> PbServiceFacade.putSeriesStyle(noRole, seriesOid, b)));
		assertEquals(404, status(() -> PbServiceFacade.lockSeriesStyle(noRole, seriesOid, true)));
		assertEquals(404, status(() -> PbServiceFacade.clearStyleOverride(noRole, chapterA, java.util.Arrays.asList(FieldNames.FIELD_DESCRIPTION))));

		/// Style cleared (labelled fixture step): the refused first PUT creates nothing and sets no FK.
		fixtureSetSeriesStyle(null);
		try {
			assertEquals("stranger first PUT 403", 403, status(() -> PbServiceFacade.putSeriesStyle(stranger, seriesOid, b)));
			assertEquals(403, status(() -> PbServiceFacade.lockSeriesStyle(stranger, seriesOid, true)));
			assertNull("the refused first PUT set no FK", rawSeriesStyleOid());
			assertEquals("the refused first PUT created no style", count, rawStyleCount(gid));
		}
		finally {
			fixtureSetSeriesStyle(styleRec);
		}

		assertEquals("owner bad body 400", 400, status(() -> PbServiceFacade.putSeriesStyle(owner, seriesOid, body("nope", "x"))));
		assertEquals("owner empty body 400", 400, status(() -> PbServiceFacade.putSeriesStyle(owner, seriesOid, body())));
		assertEquals("series.style unchanged (uncached raw re-read)", styleBefore, rawSeriesStyleOid());
		assertEquals("nothing created in the series group", count, rawStyleCount(gid));
		BaseRecord after = PbStyleUtil.readStyle(owner, styleBefore, orgId);
		assertEquals("lock flag unchanged", lockedBefore, after.get(OlioFieldNames.FIELD_PB_LOCKED));
		assertEquals("series description unchanged", descBefore, fields(PbServiceFacade.getSeriesStyle(owner, seriesOid)).get(FieldNames.FIELD_DESCRIPTION) + "");
	}

	/// A locked series style blocks chapter and series PUTs; clearing a chapter override is still allowed; an own lock blocks clear.
	@Test
	public void case07LocksAndClear() {
		ensureSeriesStyle();
		PbServiceFacade.putStyle(owner, chapterA, body(FieldNames.FIELD_DESCRIPTION, "Chapter A look"));
		try {
			Map<String, Object> locked = PbServiceFacade.lockSeriesStyle(owner, seriesOid, true);
			assertNotNull(locked.get("lockedBy"));
			assertEquals("chapter putStyle 409 under the series lock", 409,
				status(() -> PbServiceFacade.putStyle(owner, chapterB, body(OlioFieldNames.FIELD_PB_PALETTE, "red"))));
			assertEquals("series PUT 409 while locked", 409,
				status(() -> PbServiceFacade.putSeriesStyle(owner, seriesOid, body(OlioFieldNames.FIELD_PB_PALETTE, "red"))));
			Map<String, Object> cleared = PbServiceFacade.clearStyleOverride(owner, chapterA, Arrays.asList(FieldNames.FIELD_DESCRIPTION));
			assertEquals(Arrays.asList(FieldNames.FIELD_DESCRIPTION), cleared.get("cleared"));
			assertEquals("Chapter A look", map(cleared, "previous").get(FieldNames.FIELD_DESCRIPTION));
			assertEquals("A inherits the series description again", "Series look A", fields(cleared).get(FieldNames.FIELD_DESCRIPTION));
			assertEquals("SERIES", origins(cleared).get(FieldNames.FIELD_DESCRIPTION));
		}
		finally {
			PbServiceFacade.lockSeriesStyle(owner, seriesOid, false);
		}
		assertEquals("unlock restores series PUT", 200, status(() -> PbServiceFacade.putSeriesStyle(owner, seriesOid, body(OlioFieldNames.FIELD_PB_PALETTE, "teal and sand"))));
		assertEquals("unlock restores chapter PUT", 200, status(() -> PbServiceFacade.putStyle(owner, chapterA, body(FieldNames.FIELD_DESCRIPTION, "Chapter A look"))));
		PbServiceFacade.lockStyle(owner, chapterA, true);
		try {
			assertEquals("clear 409 when the chapter's own style is locked", 409,
				status(() -> PbServiceFacade.clearStyleOverride(owner, chapterA, null)));
			assertEquals("unknown field 400 (before the lock check)", 400,
				status(() -> PbServiceFacade.clearStyleOverride(owner, chapterA, Arrays.asList("bogus"))));
		}
		finally {
			PbServiceFacade.lockStyle(owner, chapterA, false);
		}
		Map<String, Object> noop = PbServiceFacade.clearStyleOverride(owner, chapterA, Arrays.asList(OlioFieldNames.FIELD_PB_CUSTOM_WIDTH));
		assertTrue("clearing an unset field is a no-op", ((List<?>) noop.get("cleared")).isEmpty());
		Map<String, Object> pr = PbServiceFacade.clearStyleOverride(owner, chapterA, Arrays.asList(OlioFieldNames.FIELD_PB_PHOTOREAL));
		assertEquals(Arrays.asList(OlioFieldNames.FIELD_PB_PHOTOREAL), pr.get("notCleared"));
	}

	/// Clearing a chapter that has no style of its own creates nothing.
	@Test
	public void case08ClearWithoutOwnStyleCreatesNothing() {
		ensureSeriesStyle();
		BaseRecord before = PbBookUtil.readBook(owner, chapterB, orgId);
		assertNull("chapter B has no own style", before.get(OlioFieldNames.FIELD_STYLE));
		long gid = ((Number) before.get(FieldNames.FIELD_GROUP_ID)).longValue();
		int count = rawStyleCount(gid);
		Map<String, Object> dto = PbServiceFacade.clearStyleOverride(owner, chapterB, null);
		assertTrue(((List<?>) dto.get("cleared")).isEmpty());
		assertNull(dto.get("own"));
		assertNull("still no own style", PbBookUtil.readBook(owner, chapterB, orgId).get(OlioFieldNames.FIELD_STYLE));
		assertEquals("no style created in the chapter group", count, rawStyleCount(gid));
	}

	/// A chapter whose own parent IS the series style: the series segment joins quietly - complete, no cycle, origin SERIES.
	@Test
	public void case09ChapterParentIsSeriesStyleJoinsQuietly() {
		String s = ensureSeriesStyle().get(FieldNames.FIELD_OBJECT_ID);
		PbServiceFacade.putStyle(owner, chapterA, body(OlioFieldNames.FIELD_PB_PARENT, s));
		try {
			BaseRecord book = PbBookUtil.readBook(owner, chapterA, orgId);
			PbStyleResolver.EffectiveStyle es = PbStyleResolver.resolve(owner, book);
			assertTrue("complete: " + es, es.isComplete());
			assertFalse("not a cycle", es.cycleDetected());
			assertEquals(PbStyleResolver.Origin.BOOK, es.origins().get(0));
			assertEquals(s, es.chain().get(1).get(FieldNames.FIELD_OBJECT_ID));
			assertEquals("the series style reached through the chapter's parent is SERIES", PbStyleResolver.Origin.SERIES, es.origins().get(1));
			int seen = 0;
			for(BaseRecord hop : es.chain()) {
				if(s.equals(hop.get(FieldNames.FIELD_OBJECT_ID))) {
					seen++;
				}
			}
			assertEquals("the series style is in the chain once", 1, seen);
			assertEquals(PbStyleResolver.Origin.SERIES, es.fieldOrigin(OlioFieldNames.FIELD_PB_PALETTE));
		}
		finally {
			PbServiceFacade.clearStyleOverride(owner, chapterA, Arrays.asList(OlioFieldNames.FIELD_PB_PARENT));
		}
		String own = chapterStyleOid();
		assertNotNull("chapter A has its own style", own);
		BaseRecord ownRec = PbStyleUtil.readStyle(owner, own, orgId);
		assertNotNull(ownRec);
		assertNull("parent cleared", PbStyleResolver.identity(ownRec.get(OlioFieldNames.FIELD_PB_PARENT)));
	}

	private String chapterStyleOid() {
		BaseRecord ref = PbBookUtil.readBook(owner, chapterA, orgId).get(OlioFieldNames.FIELD_STYLE);
		return (ref != null ? ref.get(FieldNames.FIELD_OBJECT_ID) : null);
	}

	/// A series style whose parent chain loops back to itself is a cycle; the PUT path refuses to build that loop (400).
	@Test
	public void case10SeriesParentLoopIsCycle() throws Exception {
		BaseRecord s = ensureSeriesStyle();
		BaseRecord x = scratchStyle("loop-" + shortId(), PbStyleScopeEnumType.SERIES, PbBookUtil.bookGroupPath(seriesSlug));
		patchStyle(x, OlioFieldNames.FIELD_PB_PARENT, s);
		assertEquals("PUT parent X (whose chain leads back to the series style) is 400", 400,
			status(() -> PbServiceFacade.putSeriesStyle(owner, seriesOid, body(OlioFieldNames.FIELD_PB_PARENT, x.get(FieldNames.FIELD_OBJECT_ID)))));
		try {
			/// Build the loop as a fixture (bypassing the PUT's validation) to prove the resolver reports it.
			patchStyle(s, OlioFieldNames.FIELD_PB_PARENT, x);
			Map<String, Object> dto = PbServiceFacade.getSeriesStyle(owner, seriesOid);
			assertEquals(Boolean.TRUE, dto.get("cycleDetected"));
			assertEquals(Boolean.FALSE, dto.get("complete"));
		}
		finally {
			patchStyle(s, OlioFieldNames.FIELD_PB_PARENT, null);
			IOSystem.getActiveContext().getAccessPoint().delete(owner, x);
		}
		assertEquals(Boolean.TRUE, PbServiceFacade.getSeriesStyle(owner, seriesOid).get("complete"));
	}

	/// A BOOK-scope style may not be the series style's parent.
	@Test
	public void case11BookScopeParentIs400() throws Exception {
		ensureSeriesStyle();
		BaseRecord bk = scratchStyle("bookscope-" + shortId(), PbStyleScopeEnumType.BOOK, SCRATCH);
		try {
			assertEquals(400, status(() -> PbServiceFacade.putSeriesStyle(owner, seriesOid, body(OlioFieldNames.FIELD_PB_PARENT, bk.get(FieldNames.FIELD_OBJECT_ID)))));
		}
		finally {
			IOSystem.getActiveContext().getAccessPoint().delete(owner, bk);
		}
	}

	/// Adoption: an other-group same-named style is never adopted; a same-group SERIES one is; a same-group BOOK one is not (suffixed new).
	@Test
	public void case12Adoption() throws Exception {
		BaseRecord original = ensureSeriesStyle();
		String base = seriesSlug + "-series-style";
		BaseRecord other = null;
		try {
			/// (a) a style with the exact name but in another group: not even a candidate.
			fixtureSetSeriesStyle(null);
			assertTrue("the original holds the base name in the group", base.equals(original.get(FieldNames.FIELD_NAME)));
			/// Rename the original out of the way so (a) starts with the base name free in the series group.
			patchStyle(original, FieldNames.FIELD_DESCRIPTION, "Series look A");
			BaseRecord rn = RecordFactory.newInstance(OlioModelNames.MODEL_PB_STYLE, new String[] {FieldNames.FIELD_ID, FieldNames.FIELD_OBJECT_ID, FieldNames.FIELD_NAME});
			rn.set(FieldNames.FIELD_ID, original.get(FieldNames.FIELD_ID));
			rn.set(FieldNames.FIELD_OBJECT_ID, original.get(FieldNames.FIELD_OBJECT_ID));
			rn.set(FieldNames.FIELD_NAME, base + "-orig-" + shortId());
			assertNotNull(IOSystem.getActiveContext().getAccessPoint().update(owner, rn));
			other = scratchStyle(base, PbStyleScopeEnumType.SERIES, SCRATCH);
			Map<String, Object> a = PbServiceFacade.putSeriesStyle(owner, seriesOid, body(FieldNames.FIELD_DESCRIPTION, "Series look A"));
			String aOid = (String) map(a, "own").get("objectId");
			assertNotEquals("the other-group style is not adopted", other.get(FieldNames.FIELD_OBJECT_ID), aOid);
			assertNull(a.get("adoptedStyleObjectId"));
			assertEquals(base, map(a, "own").get("name"));
			assertEquals(aOid, rawSeriesStyleOid());

			/// (b) the FK is cleared again: the same-group, same-name SERIES style is adopted.
			fixtureSetSeriesStyle(null);
			Map<String, Object> b = PbServiceFacade.putSeriesStyle(owner, seriesOid, body(OlioFieldNames.FIELD_PB_PALETTE, "teal and sand"));
			assertEquals("adopted", aOid, b.get("adoptedStyleObjectId"));
			assertEquals(aOid, rawSeriesStyleOid());

			/// (c) the same-named style is BOOK-scoped: not adopted; a suffixed new style is created and the FK points at it.
			fixtureSetSeriesStyle(null);
			BaseRecord aRec = PbStyleUtil.readStyle(owner, aOid, orgId);
			patchStyle(aRec, OlioFieldNames.FIELD_PB_SCOPE, PbStyleScopeEnumType.BOOK.toString());
			Map<String, Object> c = PbServiceFacade.putSeriesStyle(owner, seriesOid, body(FieldNames.FIELD_DESCRIPTION, "Series look A",
				OlioFieldNames.FIELD_PB_PALETTE, "teal and sand", OlioFieldNames.FIELD_PB_EXCLUSIONS, "no text, no logos"));
			String cOid = (String) map(c, "own").get("objectId");
			assertNull("BOOK-scope same-name style not adopted", c.get("adoptedStyleObjectId"));
			assertNotEquals(aOid, cOid);
			String cName = (String) map(c, "own").get("name");
			assertTrue("suffixed name: " + cName, cName.startsWith(base + "-") && cName.length() == base.length() + 9);
			assertEquals("SERIES", map(c, "own").get("scope"));
			assertEquals("FK to the new style", cOid, rawSeriesStyleOid());
		}
		finally {
			if(other != null) {
				IOSystem.getActiveContext().getAccessPoint().delete(owner, other);
			}
		}
	}

	/// affectedLockedChapters names a readable chapter whose own style is locked and whose effective values moved.
	@Test
	public void case13AffectedLockedChapters() {
		ensureSeriesStyle();
		PbServiceFacade.putStyle(owner, chapterA, body(FieldNames.FIELD_DESCRIPTION, "Chapter A look"));
		PbServiceFacade.lockStyle(owner, chapterA, true);
		try {
			Map<String, Object> dto = PbServiceFacade.putSeriesStyle(owner, seriesOid, body(OlioFieldNames.FIELD_PB_PALETTE, "crimson " + shortId()));
			List<Map<String, Object>> affected = list(dto, "affectedLockedChapters");
			assertEquals("exactly chapter A: " + affected, 1, affected.size());
			assertEquals(chapterA, affected.get(0).get("bookObjectId"));
			/// A write that moves nothing A inherits (A sets description itself) lists nothing.
			Map<String, Object> dto2 = PbServiceFacade.putSeriesStyle(owner, seriesOid, body(FieldNames.FIELD_DESCRIPTION, "Series look A"));
			assertTrue("A overrides description, so its values did not move: " + dto2.get("affectedLockedChapters"),
				list(dto2, "affectedLockedChapters").isEmpty());
		}
		finally {
			PbServiceFacade.lockStyle(owner, chapterA, false);
			PbServiceFacade.putSeriesStyle(owner, seriesOid, body(OlioFieldNames.FIELD_PB_PALETTE, "teal and sand"));
		}
	}

	/// Staleness: a series PUT that lands between a scan's style resolve and its put is not cached over; after a series PUT
	/// every chapter's cached scan is dropped.
	@Test
	public void case14StaleInterleaveAndInvalidation() {
		ensureSeriesStyle();
		BaseRecord bookA = PbBookUtil.readBook(owner, chapterA, orgId);
		BaseRecord bookB = PbBookUtil.readBook(owner, chapterB, orgId);
		BaseRecord wfA = PbGraphUtil.getCreateWorkflow(owner, bookA, PbBookUtil.workflowGroupPath(slugA));
		BaseRecord wfB = PbGraphUtil.getCreateWorkflow(owner, bookB, PbBookUtil.workflowGroupPath(slugB));
		assertNotNull(wfA);
		assertNotNull(wfB);
		long idA = ((Number) wfA.get(FieldNames.FIELD_ID)).longValue();
		long idB = ((Number) wfB.get(FieldNames.FIELD_ID)).longValue();
		PbStaleUtil.clear();

		/// Control: with no interleaved write the scan is cached.
		PbStaleUtil.Scan control = PbStaleUtil.scan(owner, bookA, wfA, true);
		assertTrue("control scan complete: undetermined=" + control.undeterminedRefs, control.complete);
		assertNotNull("control scan is cached", PbStaleUtil.cached(idA));
		assertTrue("refKeys carry the series", control.refKeys.contains(PbStaleUtil.refKey(OlioModelNames.MODEL_PB_SERIES, seriesOid)));
		assertTrue("refKeys carry the series style", control.refKeys.contains(PbStaleUtil.refKey(OlioModelNames.MODEL_PB_STYLE, rawSeriesStyleOid())));
		PbStaleUtil.clear();

		AtomicBoolean fired = new AtomicBoolean(false);
		PbStaleUtil.afterStyleResolveForTest = () -> {
			if(fired.compareAndSet(false, true)) {
				PbServiceFacade.putSeriesStyle(owner, seriesOid, body(OlioFieldNames.FIELD_PB_PALETTE, "interleave " + shortId()));
			}
		};
		try {
			PbStaleUtil.Scan s = PbStaleUtil.scan(owner, bookA, wfA, true);
			assertTrue("the seam ran", fired.get());
			assertTrue("the interleaved scan itself was complete", s.complete);
			assertNull("a scan overtaken by a series PUT must not be cached", PbStaleUtil.cached(idA));
		}
		finally {
			PbStaleUtil.afterStyleResolveForTest = null;
		}

		PbStaleUtil.scan(owner, bookA, wfA, true);
		PbStaleUtil.scan(owner, bookB, wfB, true);
		assertNotNull(PbStaleUtil.cached(idA));
		assertNotNull(PbStaleUtil.cached(idB));
		PbServiceFacade.putSeriesStyle(owner, seriesOid, body(OlioFieldNames.FIELD_PB_PALETTE, "teal and sand"));
		assertNull("chapter A's cached scan dropped by the series PUT", PbStaleUtil.cached(idA));
		assertNull("chapter B's cached scan dropped by the series PUT", PbStaleUtil.cached(idB));
	}
}
