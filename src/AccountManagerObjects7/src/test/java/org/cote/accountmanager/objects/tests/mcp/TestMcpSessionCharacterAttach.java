package org.cote.accountmanager.objects.tests.mcp;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.util.HashMap;
import java.util.Map;

import org.cote.accountmanager.io.OrganizationContext;
import org.cote.accountmanager.io.ParameterList;
import org.cote.accountmanager.io.Query;
import org.cote.accountmanager.io.QueryUtil;
import org.cote.accountmanager.mcp.server.Am7ToolProvider;
import org.cote.accountmanager.mcp.server.McpJsonRpc;
import org.cote.accountmanager.mcp.server.McpSession;
import org.cote.accountmanager.objects.tests.BaseTest;
import org.cote.accountmanager.olio.schema.OlioModelNames;
import org.cote.accountmanager.record.BaseRecord;
import org.cote.accountmanager.schema.FieldNames;
import org.junit.Test;

/// MCP am7_session_attach / am7_session_detach for systemCharacter / userCharacter must change the session's
/// own chat config copy (ChatUtil.getOrForkSessionChatConfig), never the shared config the session points at.
/// Before 2026-12-30 the MCP path wrote the character straight onto the shared config, unlike ChatService
/// /context/attach. Runs against the live DB through the real callTool dispatch, as a test user (never admin),
/// and re-reads every effect with the cache off.
public class TestMcpSessionCharacterAttach extends BaseTest {

	private BaseRecord newPerson(BaseRecord user, String first, String gender) throws Exception {
		ParameterList plist = ParameterList.newParameterList(FieldNames.FIELD_PATH, "~/Characters");
		plist.parameter(FieldNames.FIELD_NAME, first + " McpAttach " + System.nanoTime());
		BaseRecord p = ioContext.getFactory().newInstance(OlioModelNames.MODEL_CHAR_PERSON, user, null, plist);
		p.set(FieldNames.FIELD_FIRST_NAME, first);
		p.set(FieldNames.FIELD_GENDER, gender);
		p.set(FieldNames.FIELD_AGE, 30);
		BaseRecord created = ioContext.getAccessPoint().create(user, p);
		assertNotNull("create " + first, created);
		return created;
	}

	private BaseRecord findSession(BaseRecord user, String objectId) {
		Query q = QueryUtil.createQuery(OlioModelNames.MODEL_CHAT_REQUEST, FieldNames.FIELD_OBJECT_ID, objectId);
		q.field(FieldNames.FIELD_ORGANIZATION_ID, user.get(FieldNames.FIELD_ORGANIZATION_ID));
		q.planMost(false);
		q.setCache(false);
		return ioContext.getAccessPoint().find(user, q);
	}

	private BaseRecord fullConfig(String objectId) {
		Query q = QueryUtil.createQuery(OlioModelNames.MODEL_CHAT_CONFIG, FieldNames.FIELD_OBJECT_ID, objectId);
		q.planMost(true);
		q.setCache(false);
		return ioContext.getSearch().findRecord(q);
	}

	private static long refId(BaseRecord r) {
		if (r == null) return 0L;
		Long id = r.get(FieldNames.FIELD_ID);
		return id == null ? 0L : id;
	}

	private String ok(McpJsonRpc.ToolResult result) {
		assertNotNull("ToolResult is null", result);
		String text = result.getContent().isEmpty() ? "(no text)" : result.getContent().get(0).getText();
		assertFalse("ToolResult reported an error: " + text, result.isError());
		return text;
	}

	@Test
	public void TestCharacterAttachDetachForksNeverMutatesSharedConfig() throws Exception {
		OrganizationContext org = getTestOrganization("/Development/McpSessionAttach");
		BaseRecord user = ioContext.getFactory().getCreateUser(org.getAdminUser(), "mcpAttachUser", org.getOrganizationId());
		assertNotNull(user);

		BaseRecord mara = newPerson(user, "Mara", "female");
		BaseRecord tom = newPerson(user, "Tom", "male");

		long stamp = System.nanoTime();
		ParameterList cpl = ParameterList.newParameterList(FieldNames.FIELD_PATH, "~/Chat");
		cpl.parameter(FieldNames.FIELD_NAME, "Mcp Shared Cfg " + stamp);
		BaseRecord cfg = ioContext.getFactory().newInstance(OlioModelNames.MODEL_CHAT_CONFIG, user, null, cpl);
		cfg.set("model", "mcp-attach-model");
		cfg.set("systemCharacter", mara);
		BaseRecord cfgC = ioContext.getAccessPoint().create(user, cfg);
		assertNotNull("create shared config", cfgC);
		String sharedOid = cfgC.get(FieldNames.FIELD_OBJECT_ID);

		ParameterList rpl = ParameterList.newParameterList(FieldNames.FIELD_PATH, "~/ChatRequests");
		rpl.parameter(FieldNames.FIELD_NAME, "Mcp Session " + stamp);
		BaseRecord req = ioContext.getFactory().newInstance(OlioModelNames.MODEL_CHAT_REQUEST, user, null, rpl);
		req.set("chatConfig", cfgC);
		BaseRecord reqC = ioContext.getAccessPoint().create(user, req);
		assertNotNull("create session", reqC);
		String sessOid = reqC.get(FieldNames.FIELD_OBJECT_ID);

		Am7ToolProvider provider = new Am7ToolProvider();
		McpSession mcp = new McpSession("mcp-attach-" + stamp, user);

		/// 1. Attach userCharacter through MCP: the session is repointed at its own fork, which gets Tom
		Map<String, Object> attach = new HashMap<>();
		attach.put("sessionId", sessOid);
		attach.put("attachType", "userCharacter");
		attach.put("objectId", tom.get(FieldNames.FIELD_OBJECT_ID));
		logger.info("attach: " + ok(provider.callTool(mcp, "am7_session_attach", attach)));

		BaseRecord sess = findSession(user, sessOid);
		String forkOid = ((BaseRecord) sess.get("chatConfig")).get(FieldNames.FIELD_OBJECT_ID);
		assertNotEquals("session repointed at its own copy", sharedOid, forkOid);

		BaseRecord shared = fullConfig(sharedOid);
		assertEquals("shared config gets NO user character", 0L, refId(shared.get("userCharacter")));
		assertEquals("shared config keeps its assistant character", refId(mara), refId(shared.get("systemCharacter")));

		BaseRecord fork = fullConfig(forkOid);
		assertEquals("fork has the attached user character", refId(tom), refId(fork.get("userCharacter")));
		assertEquals("fork shares the assistant character", refId(mara), refId(fork.get("systemCharacter")));
		assertEquals("fork carries the model", "mcp-attach-model", fork.get("model"));

		/// 2. Detach systemCharacter through MCP: cleared on the fork (reused, not re-forked), shared untouched
		Map<String, Object> detach = new HashMap<>();
		detach.put("sessionId", sessOid);
		detach.put("detachType", "systemCharacter");
		logger.info("detach: " + ok(provider.callTool(mcp, "am7_session_detach", detach)));

		assertEquals("same fork reused", forkOid, ((BaseRecord) findSession(user, sessOid).get("chatConfig")).get(FieldNames.FIELD_OBJECT_ID));
		fork = fullConfig(forkOid);
		assertEquals("fork assistant character cleared", 0L, refId(fork.get("systemCharacter")));
		assertEquals("fork keeps the user character", refId(tom), refId(fork.get("userCharacter")));
		shared = fullConfig(sharedOid);
		assertEquals("shared config still has its assistant character", refId(mara), refId(shared.get("systemCharacter")));
		assertEquals("shared config still has no user character", 0L, refId(shared.get("userCharacter")));

		/// 3. A character the user cannot resolve is an error, and changes nothing
		Map<String, Object> bad = new HashMap<>();
		bad.put("sessionId", sessOid);
		bad.put("attachType", "userCharacter");
		bad.put("objectId", "00000000-0000-0000-0000-000000000000");
		McpJsonRpc.ToolResult badResult = provider.callTool(mcp, "am7_session_attach", bad);
		assertTrue("unknown character is an error", badResult.isError());
		assertEquals("fork user character unchanged", refId(tom), refId(fullConfig(forkOid).get("userCharacter")));
	}
}
