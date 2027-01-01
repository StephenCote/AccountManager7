package org.cote.accountmanager.objects.tests;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.cote.accountmanager.data.security.UserPrincipal;
import org.cote.accountmanager.io.IOSystem;
import org.cote.accountmanager.io.ParameterList;
import org.cote.accountmanager.olio.llm.ChatLibraryUtil;
import org.cote.accountmanager.olio.llm.ChatMemoryParams;
import org.cote.accountmanager.olio.llm.ChatUtil;
import org.cote.accountmanager.olio.llm.workflow.ChatWorkflowUtil;
import org.cote.accountmanager.olio.schema.OlioModelNames;
import org.cote.accountmanager.record.BaseRecord;
import org.cote.accountmanager.schema.FieldNames;
import org.cote.accountmanager.util.JSONUtil;
import org.cote.rest.services.ChatWorkflowService;
import org.cote.service.util.ServiceUtil;
import org.junit.Before;
import org.junit.Test;

import jakarta.ws.rs.core.Response;

/**
 * ChatWorkflowService (/rest/chat/workflow, ChatWorkflowDesign §5) on the H2 fixture with plain non-admin users.
 * Exercises the real service methods: catalog, create in a ~/ subgroup, save with a changed step param (and that the
 * param is what the engine resolves), save of an invalid graph, validate, copy from the library, read-only library,
 * the per-session override and its resolution, and a second user denied on every route that names another user's
 * record. No LLM is called.
 */
public class TestChatWorkflowService extends BaseTest {

	private final ChatWorkflowService svc = new ChatWorkflowService();
	private BaseRecord owner;
	private BaseRecord other;
	private String sfx;

	@Override
	@Before
	public void setup() {
		super.setup();
		ServiceUtil.clearCache();
		owner = getCreateUser("wfSvcOwner");
		other = getCreateUser("wfSvcOther");
		assertNotNull(owner);
		assertNotNull(other);
		sfx = UUID.randomUUID().toString().substring(0, 8);
	}

	@Test
	@SuppressWarnings("unchecked")
	public void TestCatalogDescribesTheMemoryAndComposeSteps() {
		Response r = svc.getSteps(as(owner));
		assertEquals("" + r.getEntity(), 200, r.getStatus());
		Map<String, Object> b = body(r);
		assertEquals(List.of("pre", "generate", "post"), b.get("phases"));
		Map<String, Object> recall = step(b, "memory.recall");
		Map<String, Object> sim = param(recall, "memoryRecallMinSimilarity");
		assertEquals(0.45, ((Number) sim.get("default")).doubleValue(), 1e-9);
		assertTrue("0 = 0.45 is documented on the param: " + sim, String.valueOf(sim.get("description")).contains("0.45"));
		assertNotNull(param(recall, "memoryBudget"));
		Map<String, Object> compose = step(b, "prompt.compose");
		assertEquals(Boolean.TRUE, compose.get("ownTemplate"));
		assertNotNull(param(compose, "extraTokens"));
		assertNotNull(param(step(b, "memory.extract"), "memoryExtractionEvery"));
		assertEquals(ChatWorkflowUtil.USER_WORKFLOW_PATH, b.get("userPath"));
	}

	@Test
	public void TestCreateInSubgroupSaveParamsAndResolve() {
		String name = "svcWf-" + sfx;
		Response c = svc.create("{\"name\":\"" + name + "\",\"groupPath\":\"~/Chat/Workflows/Test\"}", as(owner));
		assertEquals("" + c.getEntity(), 200, c.getStatus());
		Map<String, Object> created = body(c);
		String oid = (String) created.get(FieldNames.FIELD_OBJECT_ID);
		assertNotNull(oid);
		assertTrue("created under ~/Chat/Workflows/Test: " + created.get(FieldNames.FIELD_GROUP_PATH),
			String.valueOf(created.get(FieldNames.FIELD_GROUP_PATH)).endsWith("/Chat/Workflows/Test"));

		/// Change the recall budget and similarity cutoff, then save through PUT.
		BaseRecord wf = ChatWorkflowUtil.findWorkflow(owner, oid);
		setParams(wf, "memory.recall", "{\"memoryBudget\":250,\"memoryRecallMinSimilarity\":0.3}");
		String json = wf.toFullString();
		Response u = svc.update(oid, json, as(owner));
		assertEquals("" + u.getEntity(), 200, u.getStatus());
		Map<String, Object> ub = body(u);
		assertEquals("valid", ub.get("workflowStatus"));
		assertEquals(2, ((Number) ub.get("graphVersion")).intValue());
		assertTrue("no errors: " + ub.get("errors"), ((List<?>) ub.get("errors")).isEmpty());

		ChatMemoryParams mp = ChatWorkflowUtil.memoryParams(owner, ChatWorkflowUtil.findWorkflow(owner, oid));
		assertEquals("the saved step param is what the engine resolves", 250, mp.getBudget());
		assertEquals(0.3, mp.getRecallMinSimilarity(), 1e-9);
	}

	@Test
	public void TestInvalidGraphIsSavedAsInvalidAndValidateExplains() {
		String oid = createOwn("svcInvalid-" + sfx);
		BaseRecord wf = ChatWorkflowUtil.findWorkflow(owner, oid);
		/// Drop the generate step: exactly one enabled generate step is required.
		String json = wf.toFullString().replace("\"llm.generate\"", "\"no.such.step\"");
		Response v = svc.validate(json, as(owner));
		assertEquals(200, v.getStatus());
		Map<String, Object> vb = body(v);
		assertEquals(Boolean.FALSE, vb.get("valid"));
		assertFalse(((List<?>) vb.get("errors")).isEmpty());

		Response u = svc.update(oid, json, as(owner));
		assertEquals("" + u.getEntity(), 200, u.getStatus());
		assertEquals("invalid", body(u).get("workflowStatus"));
	}

	@Test
	public void TestCopyFromLibraryAndLibraryIsReadOnly() {
		ChatLibraryUtil.populateDefaults(owner, "http://127.0.0.1:11435", "qwen3:8b", "ollama");
		BaseRecord lib = ChatWorkflowUtil.findLibraryWorkflow(owner, ChatWorkflowUtil.STANDARD);
		assertNotNull("library standard seeded", lib);
		String libOid = lib.get(FieldNames.FIELD_OBJECT_ID);

		Response c = svc.copy("{\"sourceObjectId\":\"" + libOid + "\",\"name\":\"fromLib-" + sfx + "\"}", as(other));
		assertEquals("" + c.getEntity(), 200, c.getStatus());
		Map<String, Object> cb = body(c);
		assertTrue("copy lands in the caller's ~/Chat/Workflows: " + cb.get(FieldNames.FIELD_GROUP_PATH),
			String.valueOf(cb.get(FieldNames.FIELD_GROUP_PATH)).endsWith("/Chat/Workflows"));

		Response u = svc.update(libOid, lib.toFullString(), as(other));
		assertTrue("a plain user cannot save a library workflow: " + u.getStatus() + " " + u.getEntity(), u.getStatus() == 403 || u.getStatus() == 404);
	}

	@Test
	public void TestSecondUserIsDenied() {
		String oid = createOwn("svcPriv-" + sfx);
		BaseRecord wf = ChatWorkflowUtil.findWorkflow(owner, oid);
		int put = svc.update(oid, wf.toFullString(), as(other)).getStatus();
		assertTrue("stranger PUT refused: " + put, put == 403 || put == 404);
		int copy = svc.copy("{\"sourceObjectId\":\"" + oid + "\"}", as(other)).getStatus();
		assertTrue("stranger copy refused: " + copy, copy == 403 || copy == 404);
		assertNull("stranger cannot read it", ChatWorkflowUtil.findWorkflow(other, oid));

		BaseRecord req = chatRequest(owner, "svcPrivReq-" + sfx);
		String reqOid = req.get(FieldNames.FIELD_OBJECT_ID);
		int get = svc.getSession(reqOid, as(other)).getStatus();
		assertTrue("stranger session read refused: " + get, get == 403 || get == 404);
		int set = svc.setSession(reqOid, "{\"workflowObjectId\":\"" + oid + "\"}", as(other)).getStatus();
		assertTrue("stranger session override refused: " + set, set == 403 || set == 404);

		/// And the owner cannot point a session at a workflow they cannot read.
		String strangerWf = createFor(other, "svcStrangerWf-" + sfx);
		int cross = svc.setSession(reqOid, "{\"workflowObjectId\":\"" + strangerWf + "\"}", as(owner)).getStatus();
		assertTrue("override to an unreadable workflow refused: " + cross, cross == 403 || cross == 404);
	}

	@Test
	@SuppressWarnings("unchecked")
	public void TestSessionOverrideResolution() {
		String cfgWf = createOwn("svcCfgWf-" + sfx);
		String sessWf = createOwn("svcSessWf-" + sfx);
		BaseRecord req = chatRequest(owner, "svcSess-" + sfx, cfgWf);
		String reqOid = req.get(FieldNames.FIELD_OBJECT_ID);

		Map<String, Object> s0 = body(svc.getSession(reqOid, as(owner)));
		assertEquals("chatConfig", s0.get("source"));
		assertEquals(cfgWf, ((Map<String, Object>) s0.get("resolved")).get(FieldNames.FIELD_OBJECT_ID));
		assertNull("no override yet", s0.get("session"));

		Response set = svc.setSession(reqOid, "{\"workflowObjectId\":\"" + sessWf + "\"}", as(owner));
		assertEquals("" + set.getEntity(), 200, set.getStatus());
		Map<String, Object> s1 = body(set);
		assertEquals("session", s1.get("source"));
		assertEquals(sessWf, ((Map<String, Object>) s1.get("resolved")).get(FieldNames.FIELD_OBJECT_ID));
		assertEquals(cfgWf, ((Map<String, Object>) s1.get("chatConfigWorkflow")).get(FieldNames.FIELD_OBJECT_ID));

		Response clear = svc.setSession(reqOid, "{}", as(owner));
		assertEquals(200, clear.getStatus());
		assertEquals("chatConfig", body(clear).get("source"));
	}

	/// The workflow JSON with graphVersion set explicitly, as the Ux752 saveBody does.
	private static String withVersion(BaseRecord wf) {
		Object v = wf.get("graphVersion");
		String json = wf.toFullString().trim();
		json = json.replaceFirst("\\n?\\s*\"graphVersion\"\\s*:\\s*\\d+\\s*,?", "");
		return "{\"graphVersion\":" + (v != null ? v : 1) + "," + json.substring(1);
	}

	/// Optimistic version check: a save edited from an older graphVersion is refused 409 and changes nothing; a save
	/// from the current version lands and bumps it.
	@Test
	public void TestStaleSaveIs409() {
		String oid = createOwn("svcStale-" + sfx);
		BaseRecord loadedA = ChatWorkflowUtil.findWorkflow(owner, oid);
		BaseRecord loadedB = ChatWorkflowUtil.findWorkflow(owner, oid);
		assertEquals(1, ((Number) loadedA.get("graphVersion")).intValue());

		setParams(loadedA, "memory.recall", "{\"memoryBudget\":111}");
		/// The bodies carry graphVersion the way the editor sends them (saveBody): the serializer omits a default-valued
		/// field, so a record at version 1 serializes without it and the client supplies 1.
		Response first = svc.update(oid, withVersion(loadedA), as(owner));
		assertEquals("" + first.getEntity(), 200, first.getStatus());
		assertEquals(2, ((Number) body(first).get("graphVersion")).intValue());

		setParams(loadedB, "memory.recall", "{\"memoryBudget\":222}");
		Response stale = svc.update(oid, withVersion(loadedB), as(owner));
		assertEquals("a save from version 1 after version 2 landed: " + stale.getEntity(), 409, stale.getStatus());
		assertTrue("the 409 says to reload: " + stale.getEntity(), String.valueOf(stale.getEntity()).contains("Reload"));
		BaseRecord now = ChatWorkflowUtil.findWorkflow(owner, oid);
		assertEquals("the stale save changed nothing", 2, ((Number) now.get("graphVersion")).intValue());
		assertEquals(111, ChatWorkflowUtil.memoryParams(owner, now).getBudget());

		setParams(now, "memory.recall", "{\"memoryBudget\":333}");
		Response fresh = svc.update(oid, withVersion(now), as(owner));
		assertEquals("" + fresh.getEntity(), 200, fresh.getStatus());
		assertEquals(3, ((Number) body(fresh).get("graphVersion")).intValue());
	}

	/// GET /chat/workflow/{oid}/access: the owner may update their workflow; a plain user may read but not update the
	/// library standard; a stranger cannot read another user's private workflow (404).
	@Test
	public void TestAccessReportsCanUpdate() {
		String oid = createOwn("svcAccess-" + sfx);
		Response mine = svc.access(oid, as(owner));
		assertEquals("" + mine.getEntity(), 200, mine.getStatus());
		assertEquals(Boolean.TRUE, body(mine).get("canUpdate"));
		assertEquals(Boolean.FALSE, body(mine).get("library"));

		ChatLibraryUtil.populateDefaults(owner, "http://127.0.0.1:11435", "qwen3:8b", "ollama");
		BaseRecord lib = ChatWorkflowUtil.findLibraryWorkflow(other, ChatWorkflowUtil.STANDARD);
		assertNotNull("library standard readable", lib);
		Response libAccess = svc.access((String) lib.get(FieldNames.FIELD_OBJECT_ID), as(other));
		assertEquals("" + libAccess.getEntity(), 200, libAccess.getStatus());
		assertEquals("a plain user cannot update the library standard", Boolean.FALSE, body(libAccess).get("canUpdate"));
		assertEquals(Boolean.TRUE, body(libAccess).get("library"));

		assertEquals("a stranger cannot read a private workflow", 404, svc.access(oid, as(other)).getStatus());
	}

	// ── fixtures ──

	/// W2: GET /chat/workflow/session/{oid}/interactions (the session's episode history) and the gossip settings that
	/// sessionInfo now carries from the memory.gossip step. The owner reads both; a stranger gets 404.
	@Test
	@SuppressWarnings("unchecked")
	public void TestInteractionsHistoryAndGossipSettings() {
		String wfOid = createOwn("svcGossip-" + sfx);
		BaseRecord req = chatRequest(owner, "svcHist-" + sfx, wfOid);
		String reqOid = req.get(FieldNames.FIELD_OBJECT_ID);

		Response h = svc.interactions(reqOid, as(owner));
		assertEquals("" + h.getEntity(), 200, h.getStatus());
		Map<String, Object> hb = body(h);
		assertEquals("no episodes yet", 0, ((List<Object>) hb.get("interactions")).size());
		assertNotNull("relationship block present", hb.get("relationship"));
		assertEquals("a stranger cannot read the history", 404, svc.interactions(reqOid, as(other)).getStatus());

		Map<String, Object> g0 = (Map<String, Object>) body(svc.getSession(reqOid, as(owner))).get("gossip");
		assertNotNull("sessionInfo carries gossip", g0);
		assertEquals("library default: gossip off", Boolean.FALSE, g0.get("enabled"));

		BaseRecord wf = ChatWorkflowUtil.findWorkflow(owner, wfOid);
		List<BaseRecord> steps = wf.get("steps");
		BaseRecord gossip = steps.stream().filter(st -> "memory.gossip".equals(st.get("stepType"))).findFirst().orElse(null);
		assertNotNull("the standard workflow ships a memory.gossip step", gossip);
		gossip.setValue("enabled", true);
		gossip.setValue("params", "{\"gossipThreshold\":0.8,\"gossipMaxSuggestions\":3}");
		Map<String, Object> saved = ChatWorkflowUtil.updateWorkflow(owner, wfOid, wf);
		assertEquals("saved valid: " + saved.get("errors"), "valid", saved.get("workflowStatus"));

		Map<String, Object> g1 = (Map<String, Object>) body(svc.getSession(reqOid, as(owner))).get("gossip");
		assertEquals(Boolean.TRUE, g1.get("enabled"));
		assertEquals(0.8, ((Number) g1.get("threshold")).doubleValue(), 1e-9);
		assertEquals(3, ((Number) g1.get("maxSuggestions")).intValue());
	}

	private String createOwn(String name) {
		return createFor(owner, name);
	}

	private String createFor(BaseRecord user, String name) {
		Response c = svc.create("{\"name\":\"" + name + "\"}", as(user));
		assertEquals("" + c.getEntity(), 200, c.getStatus());
		return (String) body(c).get(FieldNames.FIELD_OBJECT_ID);
	}

	private BaseRecord chatRequest(BaseRecord user, String name) {
		return chatRequest(user, name, null);
	}

	private BaseRecord chatRequest(BaseRecord user, String name, String workflowOid) {
		try {
			ParameterList cp = ParameterList.newParameterList(FieldNames.FIELD_PATH, "~/Chat");
			cp.parameter(FieldNames.FIELD_NAME, name + "-cfg");
			BaseRecord cfg = IOSystem.getActiveContext().getFactory().newInstance(OlioModelNames.MODEL_CHAT_CONFIG, user, null, cp);
			if (workflowOid != null) cfg.set("workflow", ChatWorkflowUtil.findWorkflow(user, workflowOid));
			BaseRecord created = IOSystem.getActiveContext().getAccessPoint().create(user, cfg);
			assertNotNull("chatConfig create failed", created);
			BaseRecord req = ChatUtil.getCreateChatRequest(user, name, created, null);
			assertNotNull("chatRequest create failed", req);
			return req;
		} catch (Exception e) {
			throw new IllegalStateException(e);
		}
	}

	private static void setParams(BaseRecord wf, String stepType, String params) {
		List<BaseRecord> steps = wf.get("steps");
		for (BaseRecord st : steps) {
			if (stepType.equals(st.get("stepType"))) { st.setValue("params", params); return; }
		}
		throw new AssertionError("no " + stepType + " step");
	}

	@SuppressWarnings("unchecked")
	private static Map<String, Object> step(Map<String, Object> catalog, String type) {
		for (Object o : (List<Object>) catalog.get("steps")) {
			Map<String, Object> d = (Map<String, Object>) o;
			if (type.equals(d.get("type"))) return d;
		}
		throw new AssertionError("catalog has no " + type);
	}

	@SuppressWarnings("unchecked")
	private static Map<String, Object> param(Map<String, Object> desc, String name) {
		for (Object o : (List<Object>) desc.get("params")) {
			Map<String, Object> p = (Map<String, Object>) o;
			if (name.equals(p.get("name"))) return p;
		}
		throw new AssertionError(desc.get("type") + " has no param " + name);
	}

	private HttpServletRequestMock as(BaseRecord user) {
		return new HttpServletRequestMock(new UserPrincipal((String) user.get(FieldNames.FIELD_NAME), organizationPath));
	}

	@SuppressWarnings("unchecked")
	private Map<String, Object> body(Response r) {
		assertNotNull(r.getEntity());
		Map<String, Object> m = JSONUtil.importObject(r.getEntity().toString(), LinkedHashMap.class);
		assertNotNull("body must be valid JSON: " + r.getEntity(), m);
		return m;
	}
}
