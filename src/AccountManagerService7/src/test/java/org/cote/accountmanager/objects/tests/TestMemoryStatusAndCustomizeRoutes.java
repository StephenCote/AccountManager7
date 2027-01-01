package org.cote.accountmanager.objects.tests;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.cote.accountmanager.data.security.UserPrincipal;
import org.cote.accountmanager.io.IOSystem;
import org.cote.accountmanager.io.ParameterList;
import org.cote.accountmanager.olio.llm.ChatLibraryUtil;
import org.cote.accountmanager.olio.llm.MemoryDiagnostics;
import org.cote.accountmanager.olio.llm.workflow.ChatWorkflowUtil;
import org.cote.accountmanager.olio.schema.OlioModelNames;
import org.cote.accountmanager.record.BaseRecord;
import org.cote.accountmanager.schema.FieldNames;
import org.cote.accountmanager.util.JSONUtil;
import org.cote.rest.services.ChatService;
import org.cote.rest.services.MemoryService;
import org.cote.service.util.ServiceUtil;
import org.junit.Before;
import org.junit.Test;

import jakarta.ws.rs.core.Response;

/**
 * Memory-extraction diagnostics routes (2026-12-24):
 * {@code GET /rest/memory/status/{chatConfigObjectId}} and {@code POST /rest/chat/customize}. The library repair is an
 * admin command (TestAdminChatLibrary).
 *
 * H2 fixture, plain non-admin users. The status route must explain why extraction will not run (a config
 * with extraction on and no character pair silently never extracted) and must not reveal another user's
 * config. Customize must give a user with only the shared library config a personal Open Chat carrying a
 * character pair, which the status route then reports as no longer missing one. No LLM is called.
 */
public class TestMemoryStatusAndCustomizeRoutes extends BaseTest {

	private final MemoryService memory = new MemoryService();
	private final ChatService chat = new ChatService();
	private BaseRecord owner;
	private BaseRecord other;

	@Override
	@Before
	public void setup() {
		super.setup();
		ServiceUtil.clearCache();
		owner = getCreateUser("memStatusOwner");
		other = getCreateUser("memStatusOther");
		assertNotNull(owner);
		assertNotNull(other);
	}

	@Test
	public void TestStatusNamesTheMissingPairAndOffersNothingToCustomizeOnAnOwnConfig() {
		BaseRecord cfg = ownConfig(owner, "memStatus-" + UUID.randomUUID().toString().substring(0, 8));
		Response r = memory.getMemoryStatus(cfg.get(FieldNames.FIELD_OBJECT_ID), as(owner));
		assertEquals("" + r.getEntity(), 200, r.getStatus());
		Map<String, Object> b = body(r);
		assertEquals("error", b.get("status"));
		assertTrue("NO_CHARACTER_PAIR reported: " + b.get("issues"), codes(b).contains(MemoryDiagnostics.NO_CHARACTER_PAIR));
		assertEquals("an own (non-library) config is fixed by setting characters, not Customize", Boolean.FALSE, b.get("canCustomize"));
		assertEquals(Boolean.FALSE, b.get("libraryConfig"));
		assertNotNull(b.get("settings"));
		@SuppressWarnings("unchecked")
		Map<String, Object> settings = (Map<String, Object>) b.get("settings");
		/// W2: the shipped standard workflow records episodes (memory.episode) instead of running memory.extract; the
		/// status must say so and must not report "no memories are created".
		assertEquals("memory.extract is off in standard since W2: " + settings, Boolean.FALSE, settings.get("extractMemories"));
		assertEquals("episodes on, from the config's workflow: " + settings, Boolean.TRUE, settings.get("episodes"));
		assertEquals("episode cadence from the config's workflow: " + settings, 6, ((Number) settings.get("memoryEpisodeEvery")).intValue());
		assertEquals("memoryEpisode", settings.get("memoryEpisodePrompt"));
		assertFalse("episodes count as creating memories: " + b.get("issues"), codes(b).contains(MemoryDiagnostics.EXTRACT_DISABLED));
		assertFalse("the shipped episode prompt resolves: " + b.get("issues"), codes(b).contains(MemoryDiagnostics.PROMPT_NOT_FOUND));
		assertFalse("the workflow resolved: " + b.get("issues"), codes(b).contains(MemoryDiagnostics.WORKFLOW_UNRESOLVED));
	}

	@Test
	public void TestStatusOfAnotherUsersConfigIs404() {
		BaseRecord cfg = ownConfig(owner, "memStatusPriv-" + UUID.randomUUID().toString().substring(0, 8));
		Response r = memory.getMemoryStatus(cfg.get(FieldNames.FIELD_OBJECT_ID), as(other));
		assertEquals("a stranger must not read another user's config diagnostics: " + r.getEntity(), 404, r.getStatus());
	}

	@Test
	public void TestCustomizeGivesAPersonalOpenChatWithACharacterPair() {
		seedLibrary(owner);

		Response r = chat.customizeOpenChat(as(owner));
		assertEquals("" + r.getEntity(), 200, r.getStatus());
		Map<String, Object> b = body(r);
		String cfgOid = (String) b.get("chatConfigObjectId");
		assertNotNull("customize returns the new config: " + b, cfgOid);
		assertEquals(ChatLibraryUtil.OPEN_CHAT_NAME, b.get("chatConfigName"));
		assertNotNull(b.get("systemCharacterObjectId"));
		assertNotNull(b.get("userCharacterObjectId"));

		Response s = memory.getMemoryStatus(cfgOid, as(owner));
		assertEquals("" + s.getEntity(), 200, s.getStatus());
		Map<String, Object> sb = body(s);
		assertFalse("the customized config has a pair: " + sb.get("issues"), codes(sb).contains(MemoryDiagnostics.NO_CHARACTER_PAIR));
		assertFalse("cadence comes from the fixed templates: " + sb.get("issues"), codes(sb).contains(MemoryDiagnostics.CADENCE_ZERO));
		assertEquals(Boolean.FALSE, sb.get("canCustomize"));

		/// Idempotent, and it never hands the stranger the owner's config.
		Response again = chat.customizeOpenChat(as(owner));
		assertEquals(200, again.getStatus());
		assertEquals(cfgOid, body(again).get("chatConfigObjectId"));
		assertEquals(404, memory.getMemoryStatus(cfgOid, as(other)).getStatus());
	}

	private void seedLibrary(BaseRecord user) {
		ChatLibraryUtil.populateDefaults(user, "http://127.0.0.1:11435", "qwen3:8b", "ollama");
	}

	@SuppressWarnings("unchecked")
	private static List<String> codes(Map<String, Object> report) {
		List<String> out = new java.util.ArrayList<>();
		Object issues = report.get("issues");
		if (issues instanceof List) {
			for (Object o : (List<Object>) issues) {
				if (o instanceof Map) out.add(String.valueOf(((Map<String, Object>) o).get("code")));
			}
		}
		return out;
	}

	private BaseRecord ownConfig(BaseRecord user, String name) {
		try {
			ParameterList cp = ParameterList.newParameterList(FieldNames.FIELD_PATH, "~/Chat");
			cp.parameter(FieldNames.FIELD_NAME, name);
			BaseRecord cfg = IOSystem.getActiveContext().getFactory().newInstance(OlioModelNames.MODEL_CHAT_CONFIG, user, null, cp);
			/// Chat Workflow: memory settings are workflow step settings (were chatConfig.extractMemories /
			/// memoryExtractionEvery). The config gets the user's own copy of the shipped standard workflow (memory.episode
			/// every 6 since W2), so the status route resolves its memory settings without a seeded library.
			BaseRecord wf = ChatWorkflowUtil.createWorkflow(user, ChatWorkflowUtil.loadResourceWorkflow(ChatWorkflowUtil.STANDARD), name + " workflow", ChatWorkflowUtil.USER_WORKFLOW_PATH);
			assertNotNull("workflow create failed", wf);
			cfg.set("workflow", wf);
			BaseRecord created = IOSystem.getActiveContext().getAccessPoint().create(user, cfg);
			assertNotNull("chatConfig create failed", created);
			return created;
		} catch (Exception e) {
			throw new IllegalStateException(e);
		}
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
