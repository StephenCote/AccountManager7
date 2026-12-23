package org.cote.accountmanager.objects.tests;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.lang.reflect.Field;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import org.cote.accountmanager.data.security.UserPrincipal;
import org.cote.accountmanager.io.IOSystem;
import org.cote.accountmanager.io.ParameterList;
import org.cote.accountmanager.olio.llm.SummarizeProgress;
import org.cote.accountmanager.olio.schema.OlioModelNames;
import org.cote.accountmanager.record.BaseRecord;
import org.cote.accountmanager.schema.FieldNames;
import org.cote.accountmanager.util.JSONUtil;
import org.cote.rest.services.ChatService;
import org.cote.service.util.ServiceUtil;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import jakarta.ws.rs.core.Response;

/**
 * {@code POST /rest/chat/summarize/cancel} and {@code /summarize/retry} (2026-12-23).
 *
 * Both parsed their {@code {sessionId, objectId}} body with {@code RecordFactory.importRecord(ModelNames.MODEL_SELF, json)}.
 * "$self" is a foreign-field marker, not a model, and its '$' broke importRecord's replaceFirst ("Illegal group
 * reference"), so every call returned 500: no summarization could be stopped (a 21-chunk document held the LLM for
 * ~10 min) and "re-summarize" never ran. Cancel also never checked the caller could read the session.
 *
 * H2 fixture, real chatRequest records created through AccessPoint as plain non-admin users. The in-flight entry is
 * placed in ChatService's (private static) summarizingRefs map by reflection — starting a real summarization needs
 * the LLM; ChatUtil-side cancellation (no partial summary saved) is covered by Objects7 TestSummaryCancel.
 */
public class TestChatSummarizeCancel extends BaseTest {

	private final ChatService service = new ChatService();
	private BaseRecord owner;
	private BaseRecord other;
	private BaseRecord session;
	private String sessionId;

	@Override
	@Before
	public void setup() {
		super.setup();
		ServiceUtil.clearCache();
		owner = getCreateUser("summarizeCancelOwner");
		other = getCreateUser("summarizeCancelOther");
		assertNotNull(owner);
		assertNotNull(other);
		session = chatRequest(owner, "summarizeCancel-" + UUID.randomUUID().toString().substring(0, 8));
		sessionId = session.get(FieldNames.FIELD_OBJECT_ID);
	}

	@After
	public void cleanup() throws Exception {
		refs().remove(sessionId);
	}

	@Test
	public void TestCancelWithNothingRunningIs200NotServerError() {
		/// Before the fix: 500 "Illegal group reference".
		Response r = service.cancelSummarize("{\"sessionId\":\"" + sessionId + "\"}", as(owner));
		assertEquals("" + r.getEntity(), 200, r.getStatus());
		assertEquals(Boolean.FALSE, body(r).get("cancelled"));
	}

	@Test
	public void TestCancelStopsEveryInFlightSummarizationOfTheSession() throws Exception {
		SummarizeProgress a = new SummarizeProgress();
		SummarizeProgress b = new SummarizeProgress();
		Map<String, SummarizeProgress> m = new ConcurrentHashMap<>();
		m.put("doc-a", a);
		m.put("doc-b", b);
		refs().put(sessionId, m);

		/// objectId null (what the UI's "Stop" sends): cancel all for the session.
		Response r = service.cancelSummarize("{\"sessionId\":\"" + sessionId + "\",\"objectId\":null}", as(owner));
		assertEquals("" + r.getEntity(), 200, r.getStatus());
		assertEquals(Boolean.TRUE, body(r).get("cancelled"));
		assertEquals(2, ((Number) body(r).get("count")).intValue());
		assertTrue(a.isCancelled());
		assertTrue(b.isCancelled());
	}

	@Test
	public void TestCancelOneObjectLeavesTheOthersRunning() throws Exception {
		SummarizeProgress a = new SummarizeProgress();
		SummarizeProgress b = new SummarizeProgress();
		Map<String, SummarizeProgress> m = new ConcurrentHashMap<>();
		m.put("doc-a", a);
		m.put("doc-b", b);
		refs().put(sessionId, m);

		Response r = service.cancelSummarize("{\"sessionId\":\"" + sessionId + "\",\"objectId\":\"doc-a\"}", as(owner));
		assertEquals(200, r.getStatus());
		assertTrue(a.isCancelled());
		assertFalse(b.isCancelled());
	}

	@Test
	public void TestAnotherUserCannotCancelTheSession() throws Exception {
		SummarizeProgress a = new SummarizeProgress();
		Map<String, SummarizeProgress> m = new ConcurrentHashMap<>();
		m.put("doc-a", a);
		refs().put(sessionId, m);

		Response r = service.cancelSummarize("{\"sessionId\":\"" + sessionId + "\"}", as(other));
		assertEquals("" + r.getEntity(), 404, r.getStatus());
		assertFalse("a stranger must not stop the owner's summarization", a.isCancelled());
	}

	@Test
	public void TestBadBodiesAre400() {
		assertEquals(400, service.cancelSummarize("not json", as(owner)).getStatus());
		assertEquals(400, service.cancelSummarize("{}", as(owner)).getStatus());
		/// retry: before the fix this was also a 500 from the same parse.
		Response r = service.retrySummarize("{\"sessionId\":\"" + sessionId + "\"}", as(owner));
		assertEquals("" + r.getEntity(), 400, r.getStatus());
	}

	@Test
	public void TestRetryParsesItsBodyAndReachesTheSessionLookup() {
		/// A well-formed body now reaches the context lookup: the session has no such context object -> 404 (was 500).
		Response r = service.retrySummarize("{\"sessionId\":\"" + sessionId + "\",\"objectId\":\"no-such-doc\"}", as(owner));
		assertEquals("" + r.getEntity(), 404, r.getStatus());
		assertEquals("Context object not found in session", body(r).get("error"));
	}

	@SuppressWarnings("unchecked")
	private static Map<String, Map<String, SummarizeProgress>> refs() throws Exception {
		Field f = ChatService.class.getDeclaredField("summarizingRefs");
		f.setAccessible(true);
		return (Map<String, Map<String, SummarizeProgress>>) f.get(null);
	}

	private HttpServletRequestMock as(BaseRecord user) {
		return new HttpServletRequestMock(new UserPrincipal((String) user.get(FieldNames.FIELD_NAME), organizationPath));
	}

	private BaseRecord chatRequest(BaseRecord user, String name) {
		try {
			ParameterList cp = ParameterList.newParameterList(FieldNames.FIELD_PATH, "~/Chat");
			cp.parameter(FieldNames.FIELD_NAME, name + "-cfg");
			BaseRecord cfg = IOSystem.getActiveContext().getAccessPoint().create(user,
				IOSystem.getActiveContext().getFactory().newInstance(OlioModelNames.MODEL_CHAT_CONFIG, user, null, cp));
			assertNotNull("chatConfig create failed", cfg);
			ParameterList plist = ParameterList.newParameterList(FieldNames.FIELD_PATH, "~/ChatRequests");
			plist.parameter(FieldNames.FIELD_NAME, name);
			BaseRecord req = IOSystem.getActiveContext().getFactory().newInstance(OlioModelNames.MODEL_CHAT_REQUEST, user, null, plist);
			req.set("chatConfig", cfg);
			BaseRecord created = IOSystem.getActiveContext().getAccessPoint().create(user, req);
			assertNotNull("chatRequest create failed", created);
			return created;
		} catch (Exception e) {
			throw new IllegalStateException(e);
		}
	}

	@SuppressWarnings("unchecked")
	private Map<String, Object> body(Response r) {
		assertNotNull(r.getEntity());
		Map<String, Object> m = JSONUtil.importObject(r.getEntity().toString(), LinkedHashMap.class);
		assertNotNull("body must be valid JSON: " + r.getEntity(), m);
		return m;
	}
}
