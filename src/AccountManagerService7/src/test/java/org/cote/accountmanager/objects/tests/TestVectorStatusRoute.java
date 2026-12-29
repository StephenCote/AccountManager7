package org.cote.accountmanager.objects.tests;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.LinkedHashMap;
import java.util.Map;

import org.cote.accountmanager.data.security.UserPrincipal;
import org.cote.accountmanager.io.IOSystem;
import org.cote.accountmanager.olio.llm.ChatUtil;
import org.cote.accountmanager.record.BaseRecord;
import org.cote.accountmanager.schema.FieldNames;
import org.cote.accountmanager.schema.ModelNames;
import org.cote.accountmanager.util.DocumentUtil;
import org.cote.accountmanager.util.JSONUtil;
import org.cote.rest.services.VectorService;
import org.cote.service.util.ServiceUtil;
import org.junit.Before;
import org.junit.Test;

import jakarta.ws.rs.core.Response;

/// POST /rest/vector/status — batch content-index status for list/object indicators (2026-12-28).
/// Plain non-admin users; no LLM or embedding call is made (the summary note is written directly where
/// ChatUtil.createSummary saves it). Embedding / PageIndex counts are covered in Objects7 TestContentIndexStatus.
public class TestVectorStatusRoute extends BaseTest {

	private final VectorService svc = new VectorService();
	private BaseRecord owner;
	private BaseRecord other;

	@Override
	@Before
	public void setup() {
		super.setup();
		ServiceUtil.clearCache();
		owner = getCreateUser("vecStatusOwner");
		other = getCreateUser("vecStatusOther");
		assertNotNull(owner);
		assertNotNull(other);
	}

	private BaseRecord note(BaseRecord user, String label) {
		String name = "VecStatus " + label + " " + System.currentTimeMillis();
		BaseRecord n = DocumentUtil.getCreateNote(user, name, "~/Notes/VecStatus", "Some text for " + name);
		assertNotNull(n);
		return IOSystem.getActiveContext().getAccessPoint().findByObjectId(user, ModelNames.MODEL_NOTE, n.get(FieldNames.FIELD_OBJECT_ID));
	}

	private static String entry(BaseRecord r) {
		return "{\"type\":\"" + r.getSchema() + "\",\"objectId\":\"" + r.get(FieldNames.FIELD_OBJECT_ID) + "\"}";
	}

	@Test
	@SuppressWarnings("unchecked")
	public void TestBatchReportsSummaryAndHidesUnreadable() {
		BaseRecord plain = note(owner, "plain");
		BaseRecord summarized = note(owner, "summarized");
		assertNotNull(DocumentUtil.getCreateNote(owner, ChatUtil.getSummaryName(summarized) + " - Summary", "~/Notes/Summaries", "A short summary."));

		String body = "[" + entry(plain) + "," + entry(summarized) + ",{\"type\":\"data.note\",\"objectId\":\"00000000-0000-0000-0000-000000000000\"}]";
		Response r = svc.contentIndexStatus(body, as(owner));
		assertEquals("" + r.getEntity(), 200, r.getStatus());
		Map<String, Object> m = JSONUtil.importObject(r.getEntity().toString(), LinkedHashMap.class);
		assertNotNull(m);
		Map<String, Object> p = (Map<String, Object>) m.get(plain.get(FieldNames.FIELD_OBJECT_ID));
		Map<String, Object> s = (Map<String, Object>) m.get(summarized.get(FieldNames.FIELD_OBJECT_ID));
		assertNotNull("plain note status: " + m, p);
		assertEquals(Boolean.FALSE, p.get("summary"));
		assertEquals(0, ((Number) p.get("embeddings")).intValue());
		assertEquals(0, ((Number) p.get("pageIndex")).intValue());
		assertEquals(Boolean.TRUE, s.get("summary"));
		assertTrue("unknown id present as null: " + m, m.containsKey("00000000-0000-0000-0000-000000000000"));
		assertNull(m.get("00000000-0000-0000-0000-000000000000"));

		/// The other user cannot read the owner's notes: null, not counts.
		Response ro = svc.contentIndexStatus("[" + entry(summarized) + "]", as(other));
		assertEquals(200, ro.getStatus());
		Map<String, Object> mo = JSONUtil.importObject(ro.getEntity().toString(), LinkedHashMap.class);
		assertTrue(mo.containsKey(summarized.get(FieldNames.FIELD_OBJECT_ID)));
		assertNull("another user's object must not report status", mo.get(summarized.get(FieldNames.FIELD_OBJECT_ID)));
	}

	@Test
	public void TestBadBodiesAre400() {
		assertEquals(400, svc.contentIndexStatus("{\"type\":\"data.note\"}", as(owner)).getStatus());
		assertEquals(400, svc.contentIndexStatus("not json", as(owner)).getStatus());
		assertEquals(400, svc.contentIndexStatus("[{\"type\":\"data.note; drop\",\"objectId\":\"x\"}]", as(owner)).getStatus());
		StringBuilder big = new StringBuilder("[");
		for(int i = 0; i <= VectorService.STATUS_BATCH_MAX; i++) {
			if(i > 0) big.append(',');
			big.append("{\"type\":\"data.note\",\"objectId\":\"id").append(i).append("\"}");
		}
		big.append(']');
		assertEquals(400, svc.contentIndexStatus(big.toString(), as(owner)).getStatus());
	}

	private HttpServletRequestMock as(BaseRecord user) {
		return new HttpServletRequestMock(new UserPrincipal((String) user.get(FieldNames.FIELD_NAME), organizationPath));
	}
}
