package org.cote.accountmanager.objects.tests;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.util.LinkedHashMap;
import java.util.Map;

import org.cote.accountmanager.data.security.UserPrincipal;
import org.cote.accountmanager.record.BaseRecord;
import org.cote.accountmanager.schema.FieldNames;
import org.cote.accountmanager.util.JSONUtil;
import org.cote.rest.services.PictureBookService;
import org.cote.service.util.ServiceUtil;
import org.junit.Before;
import org.junit.Test;

import jakarta.ws.rs.core.Response;

/// Transport contract of the two scene-authoring routes added 2026-12-02:
///   POST /{book}/scene                          -> PbServiceFacade.addScene
///   PUT  /{book}/scene/{scene}/characters       -> PbServiceFacade.setSceneCharacters
/// Body shape (400), principal (401) and an unknown book (404) are decided here or at the facade's first gate.
/// The behavior itself (insert/reindex, roster + actor sync, 403 for a read-only collaborator, 404 for a
/// character outside the book, 409 ChapBook) is proven against live books in the Objects7 TestPbSceneAuthoring.
public class TestPictureBookSceneAuthoringRoutes extends BaseTest {

	private static final String NIL_UUID = "00000000-0000-0000-0000-000000000000";
	private final PictureBookService service = new PictureBookService();
	private BaseRecord owner;

	@Override
	@Before
	public void setup() {
		super.setup();
		ServiceUtil.clearCache();
		owner = getCreateUser("pbsceneauthor");
		assertNotNull(owner);
	}

	private HttpServletRequestMock requestAs(BaseRecord u) {
		return new HttpServletRequestMock(new UserPrincipal((String) u.get(FieldNames.FIELD_NAME), organizationPath));
	}

	private void refused(Response r, int status, String contains, String what) {
		assertNotNull(what + ": response", r);
		assertEquals(what + ": status (" + r.getEntity() + ")", status, r.getStatus());
		if(contains != null) {
			assertNotNull(what + ": entity", r.getEntity());
			assertTrue(what + ": body must contain '" + contains + "' but was " + r.getEntity(), r.getEntity().toString().contains(contains));
		}
	}

	private static String json(String k, Object v) {
		Map<String, Object> m = new LinkedHashMap<>();
		m.put(k, v);
		return JSONUtil.exportObject(m);
	}

	@Test
	public void TestAddSceneBodyAndGates() {
		HttpServletRequestMock req = requestAs(owner);
		refused(service.addScene(NIL_UUID, "{not json", req), 400, null, "malformed body");
		refused(service.addScene(NIL_UUID, json("title", Integer.valueOf(5)), req), 400, "must be strings", "numeric title");
		refused(service.addScene(NIL_UUID, json("afterSceneObjectId", Boolean.TRUE), req), 400, "must be strings", "boolean after");
		refused(service.addScene(NIL_UUID, json("title", "x"), req), 404, null, "unknown book");
		refused(service.addScene(NIL_UUID, json("title", "x"), new HttpServletRequestMock()), 401, null, "anonymous");
	}

	@Test
	public void TestSetSceneCharactersBodyAndGates() {
		HttpServletRequestMock req = requestAs(owner);
		refused(service.setSceneCharacters(NIL_UUID, NIL_UUID, "{not json", req), 400, null, "malformed body");
		refused(service.setSceneCharacters(NIL_UUID, NIL_UUID, "{}", req), 400, "array of strings", "missing list");
		refused(service.setSceneCharacters(NIL_UUID, NIL_UUID, json("characterObjectIds", "abc"), req), 400, "array of strings", "not a list");
		refused(service.setSceneCharacters(NIL_UUID, NIL_UUID, "{\"characterObjectIds\":[1,2]}", req), 400, "array of strings", "numbers in list");
		refused(service.setSceneCharacters(NIL_UUID, NIL_UUID, "{\"characterObjectIds\":[]}", req), 404, null, "unknown book");
		refused(service.setSceneCharacters(NIL_UUID, NIL_UUID, "{\"characterObjectIds\":[]}", new HttpServletRequestMock()), 401, null, "anonymous");
	}
}
