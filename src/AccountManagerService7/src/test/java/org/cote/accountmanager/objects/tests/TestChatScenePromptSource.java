package org.cote.accountmanager.objects.tests;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import org.cote.accountmanager.data.security.UserPrincipal;
import org.cote.accountmanager.io.IOSystem;
import org.cote.accountmanager.io.ParameterList;
import org.cote.accountmanager.olio.schema.OlioModelNames;
import org.cote.accountmanager.record.BaseRecord;
import org.cote.accountmanager.schema.FieldNames;
import org.cote.accountmanager.util.JSONUtil;
import org.cote.rest.services.ChatService;
import org.cote.service.util.ServiceUtil;
import org.junit.Before;
import org.junit.Test;

import jakarta.ws.rs.core.Response;

/**
 * {@code POST /rest/chat/{objectId}/generateScene} accepts a chat whose prompt comes from a promptTemplate
 * instead of a promptConfig (2026-12-21). The route required a promptConfig and refused every template-based
 * chat with an immediate 400 "Missing chatConfig or promptConfig", although nothing below the check reads the
 * promptConfig and Chat / PromptUtil take either source.
 *
 * Real chatConfig / promptTemplate / promptConfig / chatRequest records created through AccessPoint as a plain
 * non-admin user on the H2 fixture. The chatConfig deliberately has no characters, so a request that passes the
 * prompt-source check stops at the NEXT check, "Both characters must be set" - deterministic, before any
 * ServletContext init-param, LLM or SD use. Same body convention as {@link TestChatSceneCompositeModeGate}
 * ({@code refinerModel} keeps init-param defaulting off the path in a direct call). Not covered here: a full
 * scene render for a template-based chat, which needs the live LLM + SD stack.
 */
public class TestChatScenePromptSource extends BaseTest {

	private static final String USER_NAME = "chatscenepromptsrcuser";
	private static final String BODY = "{\"schema\":\"olio.sd.config\",\"compositeMode\":\"classic\",\"refinerModel\":\"x\"}";
	private static final String MISSING = "Missing chatConfig, or neither promptConfig nor promptTemplate";
	private static final String NO_CHARS = "Both characters must be set";

	private final ChatService service = new ChatService();
	private BaseRecord user;
	private BaseRecord chatConfig;
	private String suffix;

	@Override
	@Before
	public void setup() {
		super.setup();
		ServiceUtil.clearCache();
		user = getCreateUser(USER_NAME);
		assertNotNull("User is null", user);
		suffix = UUID.randomUUID().toString().substring(0, 8);
		chatConfig = create(OlioModelNames.MODEL_CHAT_CONFIG, "~/Chat", "scenePromptSrcCfg-" + suffix);
	}

	/** The reported bug: template-only passes the prompt-source check (before the fix: 400 MISSING). */
	@Test
	public void TestPromptTemplateOnlyPassesThePromptCheck() throws Exception {
		BaseRecord tpl = create(OlioModelNames.MODEL_PROMPT_TEMPLATE, "~/Chat", "scenePromptSrcTpl-" + suffix);
		BaseRecord req = chatRequest("tplOnly-" + suffix, null, tpl);
		Response r = generate(req);
		assertEquals("template-only must not be refused for a missing promptConfig: " + r.getEntity(), NO_CHARS, body(r).get("error"));
		assertEquals(400, r.getStatus());
	}

	/** Unchanged: promptConfig-only still passes. */
	@Test
	public void TestPromptConfigOnlyStillPasses() throws Exception {
		BaseRecord pcfg = create(OlioModelNames.MODEL_PROMPT_CONFIG, "~/Chat", "scenePromptSrcPcfg-" + suffix);
		BaseRecord req = chatRequest("pcfgOnly-" + suffix, pcfg, null);
		Response r = generate(req);
		assertEquals(NO_CHARS, body(r).get("error"));
	}

	/** Neither source is still refused, with the corrected message. */
	@Test
	public void TestNeitherSourceIsRefused() throws Exception {
		BaseRecord req = chatRequest("neither-" + suffix, null, null);
		Response r = generate(req);
		assertEquals(400, r.getStatus());
		assertEquals(MISSING, body(r).get("error"));
	}

	private BaseRecord create(String model, String path, String name) {
		try {
			ParameterList plist = ParameterList.newParameterList(FieldNames.FIELD_PATH, path);
			plist.parameter(FieldNames.FIELD_NAME, name);
			BaseRecord rec = IOSystem.getActiveContext().getFactory().newInstance(model, user, null, plist);
			assertNotNull(model + " newInstance returned null", rec);
			BaseRecord created = IOSystem.getActiveContext().getAccessPoint().create(user, rec);
			assertNotNull("Failed to create " + model + " " + name, created);
			return created;
		} catch (Exception e) {
			throw new IllegalStateException("create " + model + " failed", e);
		}
	}

	private BaseRecord chatRequest(String name, BaseRecord pcfg, BaseRecord ptpl) throws Exception {
		ParameterList plist = ParameterList.newParameterList(FieldNames.FIELD_PATH, "~/ChatRequests");
		plist.parameter(FieldNames.FIELD_NAME, name);
		BaseRecord req = IOSystem.getActiveContext().getFactory().newInstance(OlioModelNames.MODEL_CHAT_REQUEST, user, null, plist);
		req.set("chatConfig", chatConfig);
		if (pcfg != null) req.set("promptConfig", pcfg);
		if (ptpl != null) req.set("promptTemplate", ptpl);
		BaseRecord created = IOSystem.getActiveContext().getAccessPoint().create(user, req);
		assertNotNull("Failed to create chatRequest " + name, created);
		return created;
	}

	private Response generate(BaseRecord req) {
		Response r = service.generateScene(BODY, (String) req.get(FieldNames.FIELD_OBJECT_ID),
			new HttpServletRequestMock(new UserPrincipal((String) user.get(FieldNames.FIELD_NAME), organizationPath)));
		assertNotNull("Response is null", r);
		return r;
	}

	@SuppressWarnings("unchecked")
	private Map<String, Object> body(Response r) {
		Object entity = r.getEntity();
		assertNotNull("Response entity is null", entity);
		Map<String, Object> m = JSONUtil.importObject(entity.toString(), LinkedHashMap.class);
		assertNotNull("Response body did not parse as JSON: " + entity, m);
		return m;
	}
}
