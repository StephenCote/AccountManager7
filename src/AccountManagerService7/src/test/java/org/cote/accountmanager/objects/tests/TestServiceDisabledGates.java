package org.cote.accountmanager.objects.tests;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;

import org.cote.accountmanager.data.security.UserPrincipal;
import org.cote.accountmanager.exceptions.ServiceDisabledException;
import org.cote.accountmanager.io.IOSystem;
import org.cote.accountmanager.io.OrganizationContext;
import org.cote.accountmanager.io.ParameterList;
import org.cote.accountmanager.olio.schema.OlioModelNames;
import org.cote.accountmanager.olio.llm.ChatLibraryUtil;
import org.cote.accountmanager.olio.llm.ChatUtil;
import org.cote.accountmanager.record.BaseRecord;
import org.cote.accountmanager.schema.AccessSchema;
import org.cote.accountmanager.schema.FieldNames;
import org.cote.accountmanager.schema.ModelNames;
import org.cote.accountmanager.schema.type.OrganizationEnumType;
import org.cote.accountmanager.schema.type.RoleEnumType;
import org.cote.accountmanager.util.ByteModelUtil;
import org.cote.accountmanager.util.JSONUtil;
import org.cote.accountmanager.util.ServerConfigUtil;
import org.cote.rest.services.ChatService;
import org.cote.rest.services.FaceService;
import org.cote.rest.services.IllustrationService;
import org.cote.rest.services.OlioService;
import org.cote.rest.services.PageIndexService;
import org.cote.rest.services.ServiceDisabledExceptionMapper;
import org.cote.rest.services.TagService;
import org.cote.rest.services.VectorService;
import org.cote.rest.services.VoiceService;
import org.cote.service.util.ServiceUtil;
import org.junit.Before;
import org.junit.Test;

import jakarta.servlet.ServletContext;
import jakarta.ws.rs.core.Response;

/// The Service7 gate ORDER for the transport-level gates (plan §Service7), through the real service methods on the H2
/// fixture with real records. Every refusal is converted by the real ServiceDisabledExceptionMapper, so "503" below
/// is the response the container would send:
///
///   existence / authorization answer FIRST (404 / 200-empty) with the service OFF, then 503 for the entitled
///   caller, and the refused call leaves no "already handled" state behind.
///
/// Not covered in-process, stated plainly: the 401 for an anonymous caller on these routes comes from the
/// container's @RolesAllowed, which a direct method call does not run (FaceService and the sd model lists have no
/// record to resolve, so their gate is the first statement: in-process only the 503 itself is observable). The
/// HTTP-level 401/503 is pinned by e2e/serviceSwitches.spec.js against the Docker stack. Vectorize's 503 is pinned
/// in Objects7 (TestEmbeddingSwitch) because the H2 fixture has no VectorUtil.
///
/// Actors: svcGateOwner / svcGateStranger (plain users of /Development); ssGateSysAdmin (AccountAdministrators of
/// /System) only toggles switches through the real PUT route. All seven switches are restored in finally.
public class TestServiceDisabledGates extends BaseTest {

	private final ServiceDisabledExceptionMapper mapper = new ServiceDisabledExceptionMapper();
	private final org.cote.rest.services.SystemCheckService checkService = new org.cote.rest.services.SystemCheckService();
	private static final ServletContext CTX = initParams(Map.of(
		"sd.server.apiType", "SWARM",
		"sd.server", "http://127.0.0.1:1",
		"sd.refinerModel", "no-such-refiner.safetensors",
		"task.defer.remote", "false"));

	private BaseRecord owner;
	private BaseRecord stranger;
	private BaseRecord sysAdmin;
	private String sfx;

	@Override
	@Before
	public void setup() {
		super.setup();
		ServiceUtil.clearCache();
		owner = getCreateUser("svcGateOwner");
		stranger = getCreateUser("svcGateStranger");
		assertNotNull(owner);
		assertNotNull(stranger);
		OrganizationContext sys = ioContext.getOrganizationContext(OrganizationContext.SYSTEM_ORGANIZATION, OrganizationEnumType.SYSTEM);
		sysAdmin = getCreateUser("ssGateSysAdmin", sys);
		BaseRecord role = AccessSchema.getSystemRole(AccessSchema.ROLE_ACCOUNT_ADMINISTRATOR, RoleEnumType.USER.toString(), sys.getOrganizationId());
		ioContext.getMemberUtil().member(sys.getAdminUser(), role, sysAdmin, null, true);
		sfx = UUID.randomUUID().toString().substring(0, 8);
	}

	// ─────────────────────────────── harness ───────────────────────────────

	private static ServletContext initParams(Map<String, String> params) {
		return (ServletContext) Proxy.newProxyInstance(TestServiceDisabledGates.class.getClassLoader(), new Class<?>[] { ServletContext.class },
			(proxy, method, args) -> {
				if("getInitParameter".equals(method.getName()) && args != null && args.length == 1) {
					return params.get(String.valueOf(args[0]));
				}
				Class<?> rt = method.getReturnType();
				if(rt == boolean.class) return false;
				if(rt == int.class) return 0;
				if(rt == long.class) return 0L;
				if(rt.equals(java.util.Enumeration.class)) return Collections.emptyEnumeration();
				return null;
			});
	}

	private static <T> T inject(T svc) {
		for(Class<?> c = svc.getClass(); c != null; c = c.getSuperclass()) {
			try {
				Field f = c.getDeclaredField("context");
				if(ServletContext.class.isAssignableFrom(f.getType())) {
					f.setAccessible(true);
					f.set(svc, CTX);
				}
				return svc;
			}
			catch(NoSuchFieldException e) {
				/// try the superclass
			}
			catch(ReflectiveOperationException e) {
				throw new IllegalStateException(e);
			}
		}
		return svc;
	}

	private HttpServletRequestMock as(BaseRecord u) {
		return new HttpServletRequestMock(new UserPrincipal((String) u.get(FieldNames.FIELD_NAME), organizationPath));
	}

	private void setSwitch(String name, boolean on) {
		Response r = checkService.setService(name, "{\"enabled\":" + on + "}",
			new HttpServletRequestMock(new UserPrincipal((String) sysAdmin.get(FieldNames.FIELD_NAME), OrganizationContext.SYSTEM_ORGANIZATION)));
		assertEquals("PUT " + name + ": " + r.getEntity(), 200, r.getStatus());
	}

	private void restore(Map<String, Boolean> snap) {
		Map<String, Boolean> now = ServerConfigUtil.listServiceSwitches();
		for(Map.Entry<String, Boolean> e : snap.entrySet()) {
			if(!e.getValue().equals(now.get(e.getKey()))) {
				setSwitch(e.getKey(), e.getValue());
			}
		}
	}

	/// Run a route the way the container does: a ServiceDisabledException becomes the mapper's response.
	private Response call(Supplier<Response> route) {
		try {
			Response r = route.get();
			assertNotNull("route returned null", r);
			return r;
		}
		catch(ServiceDisabledException e) {
			return mapper.toResponse(e);
		}
	}

	@SuppressWarnings("unchecked")
	private static Map<String, Object> body(Response r) {
		assertNotNull("no entity", r.getEntity());
		Map<String, Object> m = JSONUtil.importObject(r.getEntity().toString(), LinkedHashMap.class);
		assertNotNull("not JSON: " + r.getEntity(), m);
		return m;
	}

	private void assert503(String what, String service, Response r) {
		assertEquals(what + ": " + r.getEntity(), 503, r.getStatus());
		Map<String, Object> b = body(r);
		assertEquals(what, "service_disabled", b.get("reason"));
		assertEquals(what, service, b.get("service"));
		assertFalse(what + " URL-free", String.valueOf(b.get("error")).contains("://"));
	}

	private BaseRecord create(BaseRecord u, String model, String path, String name) {
		try {
			ParameterList plist = ParameterList.newParameterList(FieldNames.FIELD_PATH, path);
			plist.parameter(FieldNames.FIELD_NAME, name);
			BaseRecord rec = IOSystem.getActiveContext().getFactory().newInstance(model, u, null, plist);
			BaseRecord created = IOSystem.getActiveContext().getAccessPoint().create(u, rec);
			assertNotNull("create " + model + " " + name, created);
			return created;
		}
		catch(Exception e) {
			throw new IllegalStateException("create " + model, e);
		}
	}

	private BaseRecord data(BaseRecord u, String path, String name, String contentType, byte[] bytes) {
		try {
			ParameterList plist = ParameterList.newParameterList(FieldNames.FIELD_PATH, path);
			plist.parameter(FieldNames.FIELD_NAME, name);
			BaseRecord d = IOSystem.getActiveContext().getFactory().newInstance(ModelNames.MODEL_DATA, u, null, plist);
			d.set(FieldNames.FIELD_CONTENT_TYPE, contentType);
			ByteModelUtil.setValue(d, bytes);
			BaseRecord created = IOSystem.getActiveContext().getAccessPoint().create(u, d);
			assertNotNull("create data " + name, created);
			return created;
		}
		catch(Exception e) {
			throw new IllegalStateException("create data", e);
		}
	}

	private static final byte[] PNG_1x1 = java.util.Base64.getDecoder().decode(
		"iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg==");

	// ─────────────────────────────── tests ───────────────────────────────

	@Test
	public void TestFaceAndSdModelListsRefuseWhenOff() {
		Map<String, Boolean> snap = ServerConfigUtil.listServiceSwitches();
		try {
			setSwitch(ServerConfigUtil.SERVER_FACE, false);
			setSwitch(ServerConfigUtil.SERVER_SD, false);
			FaceService face = inject(new FaceService());
			assert503("face analyze", ServerConfigUtil.SERVER_FACE, call(() -> face.analyzeFace("{}", as(owner))));
			OlioService olio = inject(new OlioService());
			assert503("sdModels", ServerConfigUtil.SERVER_SD, call(() -> olio.listSDModels(as(owner), new HttpServletResponseMock())));
			assert503("sdLoras", ServerConfigUtil.SERVER_SD, call(() -> olio.listSDLoras(as(owner), new HttpServletResponseMock())));
		}
		finally {
			restore(snap);
		}
	}

	@Test
	public void TestTagImageIs404BeforeTheSwitch() {
		Map<String, Boolean> snap = ServerConfigUtil.listServiceSwitches();
		try {
			setSwitch(ServerConfigUtil.SERVER_TAG, false);
			BaseRecord img = data(owner, "~/Gallery/SvcGate", "svc-gate-" + sfx + ".png", "image/png", PNG_1x1);
			String oid = img.get(FieldNames.FIELD_OBJECT_ID);
			TagService tag = inject(new TagService());
			assertEquals("unknown image: 404", 404, call(() -> tag.getImageTags(null, UUID.randomUUID().toString(), as(owner))).getStatus());
			assertEquals("stranger: 404, never 503", 404, call(() -> tag.getImageTags(null, oid, as(stranger))).getStatus());
			assert503("owner GET /tag", ServerConfigUtil.SERVER_TAG, call(() -> tag.getImageTags(null, oid, as(owner))));
			assert503("owner /tag/apply", ServerConfigUtil.SERVER_TAG, call(() -> tag.applyImageTags(null, oid, as(owner))));
		}
		finally {
			restore(snap);
		}
	}

	@Test
	public void TestVoiceTtsCachedServedUncachedRefusedAndSttRetryable() {
		Map<String, Boolean> snap = ServerConfigUtil.listServiceSwitches();
		try {
			setSwitch(ServerConfigUtil.SERVER_VOICE_TTS, false);
			setSwitch(ServerConfigUtil.SERVER_VOICE_STT, false);
			VoiceService voice = inject(new VoiceService());
			String cachedRef = "svcgate-cached-" + sfx;
			data(owner, "~/Data/Synthesis", "Voice - " + cachedRef + ".mp3", "audio/mpeg3", new byte[] { 1, 2, 3, 4 });
			String body = "{\"text\":\"hello there\"}";
			Response cached = call(() -> voice.synthesizeVoice(body, cachedRef, as(owner)));
			assertEquals("a cached synthesis is served while TTS is off (no TTS call): " + cached.getEntity(), 200, cached.getStatus());

			String freshRef = "svcgate-fresh-" + sfx;
			assert503("uncached TTS", ServerConfigUtil.SERVER_VOICE_TTS, call(() -> voice.synthesizeVoice(body, freshRef, as(owner))));
			assert503("uncached TTS again: the refusal left no 'already synthesized' mark (not a 400)",
				ServerConfigUtil.SERVER_VOICE_TTS, call(() -> voice.synthesizeVoice(body, freshRef, as(owner))));

			String uid = "svcgate-stt-" + sfx;
			String stt = "{\"uid\":\"" + uid + "\",\"audio_sample\":\"AAEC\"}";
			assert503("STT", ServerConfigUtil.SERVER_VOICE_STT, call(() -> voice.speechToText(stt, as(owner))));
			assert503("STT same uid again: the refused uid was not recorded (not a 400)",
				ServerConfigUtil.SERVER_VOICE_STT, call(() -> voice.speechToText(stt, as(owner))));
			assertEquals("a missing uid is still the 400 before the switch", 400,
				call(() -> voice.speechToText("{\"audio_sample\":\"AAEC\"}", as(owner))).getStatus());
		}
		finally {
			restore(snap);
		}
	}

	@Test
	public void TestVectorReferenceAndPageIndexSearchOrder() {
		Map<String, Boolean> snap = ServerConfigUtil.listServiceSwitches();
		try {
			setSwitch(ServerConfigUtil.SERVER_EMBEDDING, false);
			BaseRecord note = create(owner, ModelNames.MODEL_NOTE, "~/Notes", "svc-gate-note-" + sfx);
			String oid = note.get(FieldNames.FIELD_OBJECT_ID);
			VectorService vec = inject(new VectorService());
			assertEquals("vector reference to an unknown record: 404 first", 404,
				call(() -> vec.vectorReference("q", ModelNames.MODEL_NOTE, UUID.randomUUID().toString(), 5, 0.5, false, as(owner), new HttpServletResponseMock())).getStatus());
			assertEquals("vector reference to the owner's note as a stranger: 404 first", 404,
				call(() -> vec.vectorReference("q", ModelNames.MODEL_NOTE, oid, 5, 0.5, false, as(stranger), new HttpServletResponseMock())).getStatus());
			assert503("vector reference, owner", ServerConfigUtil.SERVER_EMBEDDING,
				call(() -> vec.vectorReference("q", ModelNames.MODEL_NOTE, oid, 5, 0.5, false, as(owner), new HttpServletResponseMock())));
			/// F1 (2026-12-25): an unscoped search is no longer a search at all - a missing reference is a 400,
			/// answered before the embedding gate like the 404s above (it used to reach the gate, then search every org).
			assertEquals("unscoped vector search: 400 before the gate", 400,
				call(() -> vec.vectorReference("q", "null", "null", 5, 0.5, false, as(owner), new HttpServletResponseMock())).getStatus());

			PageIndexService pi = inject(new PageIndexService());
			Response strangerPi = call(() -> pi.retrieve("q", ModelNames.MODEL_NOTE, oid, 5, as(stranger), new HttpServletResponseMock()));
			assertEquals("page index search by a stranger: the existing path (200), never 503: " + strangerPi.getEntity(), 200, strangerPi.getStatus());
			Response missingPi = call(() -> pi.retrieve("q", ModelNames.MODEL_NOTE, UUID.randomUUID().toString(), 5, as(owner), new HttpServletResponseMock()));
			assertEquals("page index search of a missing record: 200, never 503", 200, missingPi.getStatus());
			assert503("page index search, owner", ServerConfigUtil.SERVER_EMBEDDING,
				call(() -> pi.retrieve("q", ModelNames.MODEL_NOTE, oid, 5, as(owner), new HttpServletResponseMock())));
		}
		finally {
			restore(snap);
		}
	}

	@Test
	public void TestIllustrationModelsOrder() {
		Map<String, Boolean> snap = ServerConfigUtil.listServiceSwitches();
		try {
			setSwitch(ServerConfigUtil.SERVER_SD, false);
			IllustrationService ill = new IllustrationService();
			assertEquals("unknown task: 400 first", 400, call(() -> ill.listModels("no-such-task", null, as(owner), CTX)).getStatus());
			assertEquals("unreadable style: 404 first", 404, call(() -> ill.listModels("portrait", UUID.randomUUID().toString(), as(owner), CTX)).getStatus());
			assert503("models, valid task", ServerConfigUtil.SERVER_SD, call(() -> ill.listModels("portrait", null, as(owner), CTX)));
		}
		finally {
			restore(snap);
		}
	}

	@Test
	public void TestOlioReimageIs404BeforeTheSwitch() {
		Map<String, Boolean> snap = ServerConfigUtil.listServiceSwitches();
		try {
			setSwitch(ServerConfigUtil.SERVER_SD, false);
			OlioService olio = inject(new OlioService());
			String cfg = "{\"schema\":\"olio.sd.config\",\"imageAction\":\"portrait\",\"refinerModel\":\"x\"}";
			Response ch = call(() -> olio.reimageWithConfig(cfg, OlioModelNames.MODEL_CHAR_PERSON, UUID.randomUUID().toString(), as(owner), new HttpServletResponseMock()));
			assertEquals("unknown character: 404 with sd off", 404, ch.getStatus());
			BaseRecord img = data(owner, "~/Gallery/SvcGate", "svc-gate-reimage-" + sfx + ".png", "image/png", PNG_1x1);
			String oid = img.get(FieldNames.FIELD_OBJECT_ID);
			assertEquals("unknown data: 404 with sd off", 404,
				call(() -> olio.reimageWithConfig(cfg, ModelNames.MODEL_DATA, UUID.randomUUID().toString(), as(owner), new HttpServletResponseMock())).getStatus());
			assertEquals("stranger's data: 404 with sd off", 404,
				call(() -> olio.reimageWithConfig(cfg, ModelNames.MODEL_DATA, oid, as(stranger), new HttpServletResponseMock())).getStatus());
			assert503("owner's data reimage", ServerConfigUtil.SERVER_SD,
				call(() -> olio.reimageWithConfig(cfg, ModelNames.MODEL_DATA, oid, as(owner), new HttpServletResponseMock())));
		}
		finally {
			restore(snap);
		}
	}

	private BaseRecord chatRequest(BaseRecord u, String name, BaseRecord cfg) {
		try {
			BaseRecord pcfg = create(u, OlioModelNames.MODEL_PROMPT_CONFIG, "~/Chat", name + "-prompt");
			ParameterList plist = ParameterList.newParameterList(FieldNames.FIELD_PATH, "~/ChatRequests");
			plist.parameter(FieldNames.FIELD_NAME, name);
			BaseRecord req = IOSystem.getActiveContext().getFactory().newInstance(OlioModelNames.MODEL_CHAT_REQUEST, u, null, plist);
			req.set("chatConfig", cfg);
			req.set("promptConfig", pcfg);
			BaseRecord created = IOSystem.getActiveContext().getAccessPoint().create(u, req);
			assertNotNull("chatRequest " + name, created);
			return created;
		}
		catch(Exception e) {
			throw new IllegalStateException(e);
		}
	}

	@Test
	public void TestChatTextOrderUidAndStop() {
		Map<String, Boolean> snap = ServerConfigUtil.listServiceSwitches();
		try {
			setSwitch(ServerConfigUtil.SERVER_LLM, false);
			BaseRecord cfg = create(owner, OlioModelNames.MODEL_CHAT_CONFIG, "~/Chat", "svc-gate-cfg-" + sfx);
			BaseRecord req = chatRequest(owner, "svc-gate-req-" + sfx, cfg);
			String oid = req.get(FieldNames.FIELD_OBJECT_ID);
			ChatService chat = inject(new ChatService());
			String uid1 = "svcgate-" + UUID.randomUUID();
			String msg = "{\"schema\":\"olio.llm.chatRequest\",\"objectId\":\"%s\",\"uid\":\"%s\",\"message\":\"%s\"}";

			assertEquals("unknown request: 404 first", 404, call(() -> chat.chat(String.format(msg, UUID.randomUUID(), "svcgate-" + UUID.randomUUID(), "hi"), as(owner))).getStatus());
			assertEquals("stranger: 404, never 503", 404, call(() -> chat.chat(String.format(msg, oid, "svcgate-" + UUID.randomUUID(), "hi"), as(stranger))).getStatus());
			assert503("owner /text, llm off", ServerConfigUtil.SERVER_LLM, call(() -> chat.chat(String.format(msg, oid, uid1, "hi"), as(owner))));
			assert503("owner /text, SAME uid: the refused uid was not tracked (not the 404 'uid already used')", ServerConfigUtil.SERVER_LLM,
				call(() -> chat.chat(String.format(msg, oid, uid1, "hi"), as(owner))));
			Response stop = call(() -> chat.chat(String.format(msg, oid, "svcgate-" + UUID.randomUUID(), "[stop]"), as(owner)));
			assertTrue("[stop] is exempt from the switch (never 503): " + stop.getStatus(), stop.getStatus() != 503);
			assertEquals("tier 1 refusal", ServiceDisabledException.TIER_SYSTEM, body(call(() -> chat.chat(String.format(msg, oid, "svcgate-" + UUID.randomUUID(), "hi"), as(owner)))).get("tier"));

			/// ── Tier 2 (llm on): the chatConfig in use must reference an ENABLED connection. ──
			setSwitch(ServerConfigUtil.SERVER_LLM, true);
			/// (d) this chatConfig has no connection at all.
			Response nc = call(() -> chat.chat(String.format(msg, oid, "svcgate-" + UUID.randomUUID(), "hi"), as(owner)));
			assert503("llm on, chatConfig without a connection", ServerConfigUtil.SERVER_LLM, nc);
			assertEquals("connection", body(nc).get("tier"));
			assertTrue(String.valueOf(body(nc).get("error")), String.valueOf(body(nc).get("error")).contains("has no connection; link a system.connection and enable it."));
			assertEquals("stranger still 404 with llm on", 404, call(() -> chat.chat(String.format(msg, oid, "svcgate-" + UUID.randomUUID(), "hi"), as(stranger))).getStatus());

			/// (a) a connection that exists but is off (the model default): refused, the message names it.
			String connName = "svc-gate-conn-" + sfx;
			BaseRecord conn = connection(owner, connName, false);
			BaseRecord cfg2 = create(owner, OlioModelNames.MODEL_CHAT_CONFIG, "~/Chat", "svc-gate-cfg2-" + sfx);
			patchConnectionRef(owner, cfg2, "svc-gate-cfg2-" + sfx, conn);
			BaseRecord req2 = chatRequest(owner, "svc-gate-req2-" + sfx, cfg2);
			String oid2 = req2.get(FieldNames.FIELD_OBJECT_ID);
			String uid2 = "svcgate-" + UUID.randomUUID();
			Response off = call(() -> chat.chat(String.format(msg, oid2, uid2, "hi"), as(owner)));
			assert503("llm on, connection off", ServerConfigUtil.SERVER_LLM, off);
			assertEquals("connection", body(off).get("tier"));
			assertTrue(String.valueOf(body(off).get("error")), String.valueOf(body(off).get("error")).contains("'" + connName + "'"));
			assert503("connection off, SAME uid: the refused uid was not tracked", ServerConfigUtil.SERVER_LLM,
				call(() -> chat.chat(String.format(msg, oid2, uid2, "hi"), as(owner))));

			/// (b) the owner enables it through normal PBAC (identity + name + enabled): admission now ADMITS (asserted
			/// on the admission itself, so no LLM call is made by this test).
			assertTrue("owner enables the connection", ChatLibraryUtil.setConnectionEnabled(owner, conn, true));
			assertFalse("a stranger cannot turn it back off", ChatLibraryUtil.setConnectionEnabled(stranger, conn, false));
			ChatUtil.ChatAdmission adm = ChatUtil.admitChatRequest(owner, oid2, "hi", null);
			assertEquals("both tiers on: admitted", ChatUtil.ChatAdmission.Status.ADMITTED, adm.getStatus());
			/// (c) /System off again with the connection on: tier 1 refuses.
			setSwitch(ServerConfigUtil.SERVER_LLM, false);
			Response sysOff = call(() -> chat.chat(String.format(msg, oid2, "svcgate-" + UUID.randomUUID(), "hi"), as(owner)));
			assert503("llm off, connection on", ServerConfigUtil.SERVER_LLM, sysOff);
			assertEquals("system", body(sysOff).get("tier"));
		}
		finally {
			restore(snap);
		}
	}

	/// A system.connection in ~/Chat owned by u; created with the model default (enabled=false) and then, when
	/// `enabled`, switched on through ChatLibraryUtil.setConnectionEnabled. Returns a row carrying id/objectId/name.
	private BaseRecord connection(BaseRecord u, String name, boolean enabled) {
		try {
			ParameterList plist = ParameterList.newParameterList(FieldNames.FIELD_PATH, "~/Chat");
			plist.parameter(FieldNames.FIELD_NAME, name);
			BaseRecord c = IOSystem.getActiveContext().getFactory().newInstance(ModelNames.MODEL_CONNECTION, u, null, plist);
			c.set("serverUrl", "http://192.0.2.1:11434");
			c.set("requestTimeout", 5);
			BaseRecord created = IOSystem.getActiveContext().getAccessPoint().create(u, c);
			assertNotNull("create connection " + name, created);
			org.cote.accountmanager.io.Query q = org.cote.accountmanager.io.QueryUtil.createQuery(ModelNames.MODEL_CONNECTION, FieldNames.FIELD_ID, (long) created.get(FieldNames.FIELD_ID));
			q.setRequest(new String[] { FieldNames.FIELD_ID, FieldNames.FIELD_OBJECT_ID, FieldNames.FIELD_NAME, FieldNames.FIELD_GROUP_ID, FieldNames.FIELD_ENABLED });
			q.setCache(false);
			BaseRecord back = IOSystem.getActiveContext().getAccessPoint().find(u, q);
			assertNotNull(back);
			assertFalse("a new connection defaults to enabled=false", ChatUtil.isConnectionEnabled(back));
			if(enabled) {
				assertTrue(ChatLibraryUtil.setConnectionEnabled(u, back, true));
			}
			return back;
		}
		catch(Exception e) {
			throw new IllegalStateException("create connection", e);
		}
	}

	private void patchConnectionRef(BaseRecord u, BaseRecord cfg, String cfgName, BaseRecord conn) {
		try {
			BaseRecord patch = org.cote.accountmanager.record.RecordFactory.newInstance(OlioModelNames.MODEL_CHAT_CONFIG,
				new String[] { FieldNames.FIELD_ID, FieldNames.FIELD_OBJECT_ID, FieldNames.FIELD_NAME, "connection" });
			patch.set(FieldNames.FIELD_ID, cfg.get(FieldNames.FIELD_ID));
			patch.set(FieldNames.FIELD_OBJECT_ID, cfg.get(FieldNames.FIELD_OBJECT_ID));
			patch.set(FieldNames.FIELD_NAME, cfgName);
			patch.set("connection", conn);
			assertNotNull("link the chatConfig to the connection", IOSystem.getActiveContext().getAccessPoint().update(u, patch));
		}
		catch(Exception e) {
			throw new IllegalStateException("patch chatConfig connection", e);
		}
	}

	@Test
	public void TestGenerateSceneIs404BeforeTheSwitch() {
		Map<String, Boolean> snap = ServerConfigUtil.listServiceSwitches();
		try {
			setSwitch(ServerConfigUtil.SERVER_LLM, false);
			setSwitch(ServerConfigUtil.SERVER_SD, false);
			ChatService chat = inject(new ChatService());
			String body = "{\"schema\":\"olio.sd.config\",\"compositeMode\":\"classic\",\"refinerModel\":\"x\"}";
			Response r = call(() -> chat.generateScene(body, UUID.randomUUID().toString(), as(owner)));
			assertEquals("unknown session: 404 with llm+sd off", 404, r.getStatus());
			assertEquals("an unsupported mode: 400 with llm+sd off", 400,
				call(() -> chat.generateScene("{\"schema\":\"olio.sd.config\",\"compositeMode\":\"bogus\",\"refinerModel\":\"x\"}", UUID.randomUUID().toString(), as(owner))).getStatus());
			/// A session whose config has no characters: the 400 'Both characters must be set' precedes the gate.
			BaseRecord cfg = create(owner, OlioModelNames.MODEL_CHAT_CONFIG, "~/Chat", "svc-gate-scene-cfg-" + sfx);
			BaseRecord req = chatRequest(owner, "svc-gate-scene-req-" + sfx, cfg);
			Response nc = call(() -> chat.generateScene(body, (String) req.get(FieldNames.FIELD_OBJECT_ID), as(owner)));
			assertEquals("no characters: the 400 precedes the gate: " + nc.getEntity(), 400, nc.getStatus());
			assertEquals("a stranger on the owner's session: 404", 404,
				call(() -> chat.generateScene(body, (String) req.get(FieldNames.FIELD_OBJECT_ID), as(stranger))).getStatus());
		}
		finally {
			restore(snap);
		}
	}
}
