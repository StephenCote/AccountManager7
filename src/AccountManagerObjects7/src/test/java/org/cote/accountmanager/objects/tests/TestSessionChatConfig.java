package org.cote.accountmanager.objects.tests;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.List;

import org.cote.accountmanager.io.ParameterList;
import org.cote.accountmanager.io.Query;
import org.cote.accountmanager.io.QueryResult;
import org.cote.accountmanager.io.QueryUtil;
import org.cote.accountmanager.olio.NarrativeUtil;
import org.cote.accountmanager.olio.OlioUtil;
import org.cote.accountmanager.olio.llm.ChatRequest;
import org.cote.accountmanager.olio.llm.ChatUtil;
import org.cote.accountmanager.olio.llm.OpenAIRequest;
import org.cote.accountmanager.olio.schema.OlioModelNames;
import org.cote.accountmanager.record.BaseRecord;
import org.cote.accountmanager.record.RecordFactory;
import org.cote.accountmanager.schema.FieldNames;
import org.cote.accountmanager.schema.ModelNames;
import org.cote.accountmanager.io.OrganizationContext;
import org.junit.Test;

/// Session-scoped persona and character-as-context (Ux752 Characters tab / attach menu, 2026-12-23).
/// Runs against the live DB as a test user (never admin) through the same ChatUtil entry points ChatService calls,
/// and re-reads every effect from the DB with the cache off.
public class TestSessionChatConfig extends BaseTest {

	private BaseRecord newNarrative(BaseRecord user, String fullName) throws Exception {
		ParameterList plist = ParameterList.newParameterList(FieldNames.FIELD_PATH, "~/Narratives");
		plist.parameter(FieldNames.FIELD_NAME, fullName + " narrative " + System.nanoTime());
		BaseRecord n = ioContext.getFactory().newInstance(OlioModelNames.MODEL_NARRATIVE, user, null, plist);
		n.set("fullName", fullName);
		n.set("physicalDescription", "tall woman with copper hair and a scar over her left eyebrow");
		n.set("statisticsDescription", "quick and very perceptive");
		n.set("outfitDescription", "a green oilskin coat");
		BaseRecord c = ioContext.getAccessPoint().create(user, n);
		assertNotNull("create narrative", c);
		return c;
	}

	private BaseRecord newPerson(BaseRecord user, String first, String gender, BaseRecord narrative) throws Exception {
		ParameterList plist = ParameterList.newParameterList(FieldNames.FIELD_PATH, "~/Characters");
		plist.parameter(FieldNames.FIELD_NAME, first + " SessionCfg " + System.nanoTime());
		BaseRecord p = ioContext.getFactory().newInstance(OlioModelNames.MODEL_CHAR_PERSON, user, null, plist);
		p.set(FieldNames.FIELD_FIRST_NAME, first);
		p.set(FieldNames.FIELD_GENDER, gender);
		p.set(FieldNames.FIELD_AGE, 30);
		if(narrative != null) {
			p.set("narrative", narrative);
		}
		BaseRecord created = ioContext.getAccessPoint().create(user, p);
		assertNotNull("create " + first, created);
		Query q = QueryUtil.createQuery(OlioModelNames.MODEL_CHAR_PERSON, FieldNames.FIELD_OBJECT_ID, created.get(FieldNames.FIELD_OBJECT_ID));
		q.field(FieldNames.FIELD_ORGANIZATION_ID, user.get(FieldNames.FIELD_ORGANIZATION_ID));
		q.planMost(false);
		q.setCache(false);
		BaseRecord r = ioContext.getAccessPoint().find(user, q);
		assertNotNull("reload " + first, r);
		return r;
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

	private static Long refId(BaseRecord r) {
		return r == null ? null : (Long) r.get(FieldNames.FIELD_ID);
	}

	@Test
	public void TestForkSetClearAndCitation() throws Exception {
		OrganizationContext org = getTestOrganization("/Development/SessionChatConfig");
		BaseRecord user = ioContext.getFactory().getCreateUser(org.getAdminUser(), "sessionCfgUser", org.getOrganizationId());
		assertNotNull(user);

		BaseRecord nar = newNarrative(user, "Mara Quell");
		BaseRecord mara = newPerson(user, "Mara", "female", nar);
		BaseRecord tom = newPerson(user, "Tom", "male", null);

		/// A shared config with an assistant character and non-default options
		long stamp = System.nanoTime();
		ParameterList cpl = ParameterList.newParameterList(FieldNames.FIELD_PATH, "~/Chat");
		cpl.parameter(FieldNames.FIELD_NAME, "Shared Cfg " + stamp);
		BaseRecord cfg = ioContext.getFactory().newInstance(OlioModelNames.MODEL_CHAT_CONFIG, user, null, cpl);
		cfg.set("model", "fork-test-model");
		cfg.set("systemCharacter", mara);
		BaseRecord opts = cfg.get("chatOptions");
		if(opts == null) {
			opts = RecordFactory.newInstance(OlioModelNames.MODEL_CHAT_OPTIONS);
			cfg.set("chatOptions", opts);
		}
		opts.set("temperature", 0.33);
		BaseRecord cfgC = ioContext.getAccessPoint().create(user, cfg);
		assertNotNull("create shared config", cfgC);
		String origOid = cfgC.get(FieldNames.FIELD_OBJECT_ID);

		ParameterList rpl = ParameterList.newParameterList(FieldNames.FIELD_PATH, "~/ChatRequests");
		rpl.parameter(FieldNames.FIELD_NAME, "Session " + stamp);
		BaseRecord req = ioContext.getFactory().newInstance(OlioModelNames.MODEL_CHAT_REQUEST, user, null, rpl);
		req.set("chatConfig", cfgC);
		BaseRecord reqC = ioContext.getAccessPoint().create(user, req);
		assertNotNull("create session", reqC);
		String sessOid = reqC.get(FieldNames.FIELD_OBJECT_ID);

		/// 1. First call forks into ~/Chat/Sessions and repoints the session
		BaseRecord sess = findSession(user, sessOid);
		BaseRecord fork = ChatUtil.getOrForkSessionChatConfig(user, sess);
		assertNotNull("fork", fork);
		String forkOid = fork.get(FieldNames.FIELD_OBJECT_ID);
		logger.info("Forked " + origOid + " -> " + forkOid + " '" + fork.get(FieldNames.FIELD_NAME) + "' at " + fork.get(FieldNames.FIELD_GROUP_PATH));
		assertNotEquals("fork is a new record", origOid, forkOid);
		assertEquals("named for the session", "Shared Cfg " + stamp + ChatUtil.getSessionConfigTag(sess), fork.get(FieldNames.FIELD_NAME));
		assertTrue("lives in ~/Chat/Sessions: " + fork.get(FieldNames.FIELD_GROUP_PATH), ((String) fork.get(FieldNames.FIELD_GROUP_PATH)).endsWith("/Chat/Sessions"));
		Query oq = QueryUtil.createQuery(OlioModelNames.MODEL_CHAT_CONFIG, FieldNames.FIELD_OBJECT_ID, forkOid);
		oq.setRequest(new String[] {FieldNames.FIELD_ID, FieldNames.FIELD_OWNER_ID, FieldNames.FIELD_ORGANIZATION_ID});
		oq.setCache(false);
		BaseRecord own = ioContext.getSearch().findRecord(oq);
		assertEquals("owned by the user", refId(user), own.get(FieldNames.FIELD_OWNER_ID));
		assertEquals("in the user's organization", (long) user.get(FieldNames.FIELD_ORGANIZATION_ID), (long) own.get(FieldNames.FIELD_ORGANIZATION_ID));

		BaseRecord forkFull = fullConfig(forkOid);
		assertEquals("model carried", "fork-test-model", forkFull.get("model"));
		assertEquals("assistant character shared by reference", refId(mara), refId(forkFull.get("systemCharacter")));
		BaseRecord fopts = forkFull.get("chatOptions");
		assertNotNull("chatOptions carried", fopts);
		assertEquals("temperature carried", 0.33, (double) fopts.get("temperature"), 0.0001);

		assertEquals("session now points at the fork", forkOid, ((BaseRecord) findSession(user, sessOid).get("chatConfig")).get(FieldNames.FIELD_OBJECT_ID));

		/// 2. A second call reuses the fork — no duplicate
		BaseRecord again = ChatUtil.getOrForkSessionChatConfig(user, findSession(user, sessOid));
		assertEquals("same fork", forkOid, again.get(FieldNames.FIELD_OBJECT_ID));
		Query dq = QueryUtil.createQuery(OlioModelNames.MODEL_CHAT_CONFIG, FieldNames.FIELD_GROUP_ID, forkFull.get(FieldNames.FIELD_GROUP_ID));
		dq.field(FieldNames.FIELD_ORGANIZATION_ID, user.get(FieldNames.FIELD_ORGANIZATION_ID));
		dq.field(FieldNames.FIELD_NAME, fork.get(FieldNames.FIELD_NAME));
		dq.setCache(false);
		QueryResult qr = ioContext.getAccessPoint().list(user, dq);
		assertEquals("exactly one fork", 1, qr.getResults().length);

		/// 3. Set and clear on the fork patch only that field; the shared config is untouched
		assertTrue("set user character", ChatUtil.setConfigCharacter(user, again, "userCharacter", tom));
		assertTrue("clear assistant character", ChatUtil.setConfigCharacter(user, again, "systemCharacter", null));
		assertFalse("only character fields", ChatUtil.setConfigCharacter(user, again, "model", tom));
		forkFull = fullConfig(forkOid);
		assertEquals("fork user character set", refId(tom), refId(forkFull.get("userCharacter")));
		Long forkSys = refId(forkFull.get("systemCharacter"));
		assertTrue("fork assistant character cleared: " + forkSys, forkSys == null || forkSys == 0L);
		assertEquals("fork model unchanged by the patch", "fork-test-model", forkFull.get("model"));

		BaseRecord orig = fullConfig(origOid);
		assertEquals("shared config keeps its assistant character", refId(mara), refId(orig.get("systemCharacter")));
		Long origUser = refId(orig.get("userCharacter"));
		assertTrue("shared config has no user character", origUser == null || origUser == 0L);

		/// 4. A character attached as context is described in full on the turn
		String cit = ChatUtil.getCharacterCitation(mara);
		logger.info("Character citation: " + cit);
		assertNotNull("citation for a character with a narrative", cit);
		assertTrue(cit, cit.contains("urn:am7:olio:character"));
		assertTrue(cit, cit.contains("Mara Quell") && cit.contains("copper hair"));
		assertNull("no narrative, nothing to describe", ChatUtil.getCharacterCitation(tom));
		assertTrue(ChatUtil.isDescribedContext(OlioModelNames.MODEL_CHAR_PERSON));
		assertFalse(ChatUtil.isDescribedContext(ModelNames.MODEL_DATA));

		/// ... and through getDataCitations, the path every chat turn takes, as a persisted contextRef
		BaseRecord withRef = findSession(user, sessOid);
		List<String> refs = withRef.get("contextRefs");
		refs.add("{\"schema\":\"" + OlioModelNames.MODEL_CHAR_PERSON + "\",\"objectId\":\"" + mara.get(FieldNames.FIELD_OBJECT_ID) + "\"}");
		ChatRequest creq = new ChatRequest(withRef);
		creq.setValue(FieldNames.FIELD_MESSAGE, "What colour is her hair?");
		List<String> cits = ChatUtil.getDataCitations(user, new OpenAIRequest(), creq);
		logger.info("getDataCitations returned " + cits.size());
		assertTrue("turn context carries the description: " + cits, cits.stream().anyMatch(c -> c.contains("copper hair")));

		/// 5. Deleting the session removes its private config copy (the ModelService DELETE path), never a shared one
		assertEquals("the session's copy is found", forkOid, ChatUtil.findSessionConfigCopy(user, sessOid).get(FieldNames.FIELD_OBJECT_ID));
		ParameterList rpl2 = ParameterList.newParameterList(FieldNames.FIELD_PATH, "~/ChatRequests");
		rpl2.parameter(FieldNames.FIELD_NAME, "Session shared " + stamp);
		BaseRecord req2 = ioContext.getFactory().newInstance(OlioModelNames.MODEL_CHAT_REQUEST, user, null, rpl2);
		req2.set("chatConfig", cfgC);
		BaseRecord req2C = ioContext.getAccessPoint().create(user, req2);
		assertNull("a session on a shared config has no copy", ChatUtil.findSessionConfigCopy(user, req2C.get(FieldNames.FIELD_OBJECT_ID)));

		BaseRecord copy = ChatUtil.findSessionConfigCopy(user, sessOid);
		assertTrue("session deleted", ioContext.getAccessPoint().delete(user, findSession(user, sessOid)));
		assertTrue("copy deleted", ChatUtil.deleteSessionConfigCopy(user, copy));
		assertNull("copy is gone", fullConfig(forkOid));
		assertNotNull("shared config survives", fullConfig(origOid));
		ioContext.getAccessPoint().delete(user, findSession(user, req2C.get(FieldNames.FIELD_OBJECT_ID)));
	}

	@Test
	public void TestPromptDefaultsForUnsetFields() throws Exception {
		OrganizationContext org = getTestOrganization("/Development/SessionChatConfig");
		BaseRecord user = ioContext.getFactory().getCreateUser(org.getAdminUser(), "sessionCfgUser", org.getOrganizationId());
		assertNotNull(user);

		/// A hand-made character: no age, no eye/hair colour or style, no alignment
		ParameterList plist = ParameterList.newParameterList(FieldNames.FIELD_PATH, "~/Characters");
		plist.parameter(FieldNames.FIELD_NAME, "Bare Defaults " + System.nanoTime());
		BaseRecord p = ioContext.getFactory().newInstance(OlioModelNames.MODEL_CHAR_PERSON, user, null, plist);
		p.set(FieldNames.FIELD_FIRST_NAME, "Wren");
		p.set(FieldNames.FIELD_GENDER, "female");
		BaseRecord created = ioContext.getAccessPoint().create(user, p);
		assertNotNull(created);
		BaseRecord bare = OlioUtil.getFullRecord(created);
		assertNotNull(bare);
		assertEquals("age left unset", 0, (int) bare.get(FieldNames.FIELD_AGE));

		String sim = NarrativeUtil.describe(null, bare);
		String prompt = NarrativeUtil.describeForPrompt(bare);
		logger.info("Simulation describe: " + sim);
		logger.info("Prompt describe:     " + prompt);

		assertTrue("simulation keeps the raw age: " + sim, sim.contains(" 0 year old"));
		assertTrue("prompt uses 25 for an unset age: " + prompt, prompt.contains(" 25 year old "));
		assertFalse("no literal null in prompt text: " + prompt, prompt.toLowerCase().contains("null"));
		assertFalse("no verbless unset-alignment clause: " + prompt, prompt.contains("Morally, she indescribable"));
		assertTrue("names her: " + prompt, prompt.startsWith("Wren is "));
		assertEquals("defaults are stable turn to turn", prompt, NarrativeUtil.describeForPrompt(bare));
		assertEquals(25, NarrativeUtil.promptAge(0));
		assertEquals(40, NarrativeUtil.promptAge(40));

		ioContext.getAccessPoint().delete(user, created);
	}
}
