package org.cote.accountmanager.olio.llm;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.cote.accountmanager.factory.Factory;
import org.cote.accountmanager.io.IOSystem;
import org.cote.accountmanager.io.OrganizationContext;
import org.cote.accountmanager.io.ParameterList;
import org.cote.accountmanager.objects.tests.BaseTest;
import org.cote.accountmanager.olio.schema.OlioModelNames;
import org.cote.accountmanager.record.BaseRecord;
import org.cote.accountmanager.schema.FieldNames;
import org.cote.accountmanager.schema.type.MemoryTypeEnumType;
import org.cote.accountmanager.util.MemoryUtil;
import org.junit.Test;

/// Stored memory summaries are a fixed-length cut of the content (Chat.truncateToSentence: 100 chars for
/// extracted memories, often ending "..."). The system prompt must carry the full content, not that cut.
/// Real DB: persists a character pair and a memory, then rebuilds the system prompt via refreshSystemPrompt
/// with the shipped memoryChat template. No LLM call.
public class TestMemoryInjectionFullContent extends BaseTest {

	private static final String CONTENT =
		"Senna told Stephen the lighthouse keeper's ledger was forged, and that the real ledger is buried "
		+ "under the third flagstone of the chapel floor, wrapped in oilcloth beside her mother's ring.";

	private BaseRecord makePerson(BaseRecord user, String first) throws Exception {
		ParameterList plist = ParameterList.newParameterList(FieldNames.FIELD_PATH, "~/Characters");
		plist.parameter(FieldNames.FIELD_NAME, first);
		BaseRecord p = IOSystem.getActiveContext().getFactory().newInstance(OlioModelNames.MODEL_CHAR_PERSON, user, null, plist);
		p.set(FieldNames.FIELD_FIRST_NAME, first);
		BaseRecord created = IOSystem.getActiveContext().getAccessPoint().create(user, p);
		assertNotNull("create person " + first, created);
		return created;
	}

	@Test
	public void systemPromptCarriesFullMemoryContentNotCutSummary() throws Exception {
		OrganizationContext ctx = getTestOrganization("/Development/MemInjectFull");
		Factory mf = IOSystem.getActiveContext().getFactory();
		BaseRecord user = mf.getCreateUser(ctx.getAdminUser(), "memInjectFullUser", ctx.getOrganizationId());
		assertNotNull("test user", user);

		String sfx = UUID.randomUUID().toString().substring(0, 6);
		BaseRecord sys = makePerson(user, "MiSys" + sfx);
		BaseRecord usr = makePerson(user, "MiUsr" + sfx);

		/// The summary the multi-aspect path would have stored: first 100 chars + "..."
		String cutSummary = CONTENT.substring(0, 100) + "...";
		BaseRecord mem = MemoryUtil.createMemory(user, CONTENT, cutSummary, MemoryTypeEnumType.FACT, 9,
			"am7://test/meminject/" + sfx, "meminject-" + sfx, sys, usr);
		assertNotNull("memory created", mem);

		BaseRecord cfg = ChatUtil.getCreateChatConfig(user, "MemInject-" + sfx);
		cfg.set("assist", false);
		cfg.set("systemCharacter", sys);
		cfg.set("userCharacter", usr);
		IOSystem.getActiveContext().getAccessPoint().update(user, cfg);

		BaseRecord tmpl = ChatUtil.loadPromptTemplateTemplate("memoryChat");
		assertNotNull("memoryChat template resource", tmpl);

		Chat chat = new Chat(user, cfg, null, tmpl);
		/// memory.recall step params (Chat Workflow; were chatConfig.memoryBudget / memoryInjectionStyle).
		chat.getMemoryParams().set(ChatMemoryParams.P_BUDGET, 800);
		chat.getMemoryParams().set(ChatMemoryParams.P_INJECTION_STYLE, "systemSection");
		OpenAIRequest req = new OpenAIRequest();
		req.setModel("test-model");
		List<OpenAIMessage> msgs = new ArrayList<>();
		OpenAIMessage s = new OpenAIMessage();
		s.setRole("system");
		s.setContent("placeholder");
		msgs.add(s);
		req.setMessages(msgs);

		chat.refreshSystemPrompt(req);
		String prompt = chat.getLlmSystemPrompt();
		assertNotNull("system prompt built", prompt);
		logger.info("[MEM-INJECT-TEST] system prompt:\n" + prompt);

		assertTrue("full memory content must be in the system prompt", prompt.contains(CONTENT));
		assertFalse("cut summary (ending '...') must not be injected", prompt.contains(cutSummary));
	}
}
