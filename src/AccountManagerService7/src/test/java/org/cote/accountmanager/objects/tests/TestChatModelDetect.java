package org.cote.accountmanager.objects.tests;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Properties;

import org.cote.accountmanager.data.security.UserPrincipal;
import org.cote.accountmanager.io.IOSystem;
import org.cote.accountmanager.io.OrganizationContext;
import org.cote.accountmanager.io.ParameterList;
import org.cote.accountmanager.record.BaseRecord;
import org.cote.accountmanager.schema.FieldNames;
import org.cote.accountmanager.schema.ModelNames;
import org.cote.accountmanager.schema.type.ConnectionDialectEnumType;
import org.cote.accountmanager.util.DocumentUtil;
import org.cote.accountmanager.util.JSONUtil;
import org.cote.rest.services.ChatService;
import org.cote.service.util.ServiceUtil;
import org.junit.Before;
import org.junit.Test;

import jakarta.ws.rs.core.Response;

/// POST /rest/chat/model/detect (ChatService.detectModel, 2026-12-28). Called in-process (the container's
/// @RolesAllowed is not run here): body validation (400s), a connection the caller cannot read is 404 like a missing
/// one, the response never carries the connection's apiKey, and a live detect through the caller's own Ollama
/// connection (test.llm.ollama.server) reports the model's window. The live case needs that server reachable.
public class TestChatModelDetect extends BaseTest {

	private static final String ORG = "/Development/ChatModelDetect";
	private static final String SECRET = "am7-detect-test-secret";
	private final ChatService service = new ChatService();
	private BaseRecord owner;
	private BaseRecord other;
	private BaseRecord conn;

	@Override
	@Before
	public void setup() {
		super.setup();
		ServiceUtil.clearCache();
		OrganizationContext org = getTestOrganization(ORG);
		assertNotNull(org);
		owner = getCreateUser("chatModelDetectOwner", org);
		other = getCreateUser("chatModelDetectOther", org);
		assertNotNull(owner);
		assertNotNull(other);
		String server = loadTestProperties().getProperty("test.llm.ollama.server");
		assertNotNull("test.llm.ollama.server", server);
		conn = ownConnection(owner, "ModelDetect Conn", server);
	}

	private BaseRecord ownConnection(BaseRecord u, String name, String server) {
		BaseRecord c = DocumentUtil.getRecord(u, ModelNames.MODEL_CONNECTION, name, "~/Chat");
		if (c != null) {
			return c;
		}
		try {
			ParameterList plist = ParameterList.newParameterList(FieldNames.FIELD_PATH, "~/Chat");
			plist.parameter(FieldNames.FIELD_NAME, name);
			BaseRecord n = IOSystem.getActiveContext().getFactory().newInstance(ModelNames.MODEL_CONNECTION, u, null, plist);
			n.set("serverUrl", server);
			n.set("apiKey", SECRET);
			n.set("dialect", ConnectionDialectEnumType.OLLAMA);
			n.set("requestTimeout", 30);
			BaseRecord created = IOSystem.getActiveContext().getAccessPoint().create(u, n);
			assertNotNull("create connection", created);
			return created;
		}
		catch (Exception e) {
			throw new IllegalStateException("create connection", e);
		}
	}

	@Test
	public void TestBodyValidation() {
		assertEquals(400, service.detectModel("not json", as(owner)).getStatus());
		assertEquals(400, service.detectModel("[]", as(owner)).getStatus());
		assertEquals(400, service.detectModel("{\"model\":\"qwen3:8b\"}", as(owner)).getStatus());
		assertEquals(400, service.detectModel("{\"connectionId\":" + id() + "}", as(owner)).getStatus());
		assertEquals(400, service.detectModel("{\"connectionId\":" + id() + ",\"model\":\"  \"}", as(owner)).getStatus());
	}

	@Test
	public void TestOtherUserAndMissingConnectionAre404() {
		assertEquals(404, service.detectModel("{\"connectionId\":" + id() + ",\"model\":\"qwen3:8b\"}", as(other)).getStatus());
		assertEquals(404, service.detectModel("{\"connectionObjectId\":\"" + conn.get(FieldNames.FIELD_OBJECT_ID) + "\",\"model\":\"qwen3:8b\"}", as(other)).getStatus());
		assertEquals(404, service.detectModel("{\"connectionId\":987654321,\"model\":\"qwen3:8b\"}", as(owner)).getStatus());
	}

	@Test
	public void TestLiveDetectThroughOwnConnection() {
		Response r = service.detectModel("{\"connectionObjectId\":\"" + conn.get(FieldNames.FIELD_OBJECT_ID) + "\",\"model\":\"qwen3:8b\"}", as(owner));
		assertEquals("" + r.getEntity(), 200, r.getStatus());
		String raw = "" + r.getEntity();
		assertFalse("the apiKey must never be returned", raw.contains(SECRET));
		Map<String, Object> b = body(r);
		logger.info("[MODEL-DETECT] " + raw);
		assertEquals("detected: " + raw, Boolean.TRUE, b.get("detected"));
		assertEquals("ollama", b.get("source"));
		assertTrue(((Number) b.get("nativeContext")).intValue() > 0);
		@SuppressWarnings("unchecked")
		Map<String, Object> rec = (Map<String, Object>) b.get("recommended");
		assertNotNull(rec);
		assertEquals(Math.min(((Number) b.get("contextLimit")).intValue(), 131072), ((Number) rec.get("num_ctx")).intValue());

		Response miss = service.detectModel("{\"connectionId\":" + id() + ",\"model\":\"no-such-model-am7:1b\"}", as(owner));
		assertEquals(200, miss.getStatus());
		Map<String, Object> mb = body(miss);
		assertEquals(Boolean.FALSE, mb.get("detected"));
		assertEquals("model_missing", mb.get("reason"));
		assertNull(((Map<?, ?>) mb.get("recommended")).get("num_ctx"));
	}

	private long id() {
		return conn.get(FieldNames.FIELD_ID);
	}

	private HttpServletRequestMock as(BaseRecord user) {
		return new HttpServletRequestMock(new UserPrincipal((String) user.get(FieldNames.FIELD_NAME), ORG));
	}

	@SuppressWarnings("unchecked")
	private Map<String, Object> body(Response r) {
		Object ent = r.getEntity();
		assertNotNull(ent);
		Map<String, Object> m = JSONUtil.importObject((String) ent, LinkedHashMap.class);
		assertNotNull("body must be valid JSON: " + ent, m);
		return m;
	}

	private static Properties loadTestProperties() {
		Properties p = new Properties();
		try (InputStream is = ClassLoader.getSystemResourceAsStream("./resource.properties")) {
			if (is != null) {
				p.load(is);
			}
		}
		catch (IOException e) {
			logger.error("Failed to load resource.properties: " + e.getMessage());
		}
		return p;
	}
}
