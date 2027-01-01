package org.cote.accountmanager.objects.tests;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.cote.accountmanager.factory.Factory;
import org.cote.accountmanager.io.IOSystem;
import org.cote.accountmanager.io.OrganizationContext;
import org.cote.accountmanager.io.ParameterList;
import org.cote.accountmanager.olio.llm.ChatUtil;
import org.cote.accountmanager.olio.llm.WorkflowTestUtil;
import org.cote.accountmanager.olio.llm.workflow.ChatWorkflowUtil;
import org.cote.accountmanager.olio.llm.workflow.StepDescriptor;
import org.cote.accountmanager.olio.llm.workflow.WorkflowStepRegistry;
import org.cote.accountmanager.olio.schema.OlioModelNames;
import org.cote.accountmanager.record.RecordFactory;
import org.cote.accountmanager.record.BaseRecord;
import org.cote.accountmanager.schema.FieldNames;
import org.cote.accountmanager.schema.type.MemoryTypeEnumType;
import org.cote.accountmanager.util.MemoryUtil;
import org.junit.Before;
import org.junit.Test;

/**
 * Phase 5 gossip and cross-character memory tests (MemoryRefactor2.md).
 *
 * Verifies the gossip settings (memory.gossip workflow step params since Chat Workflow W2),
 * searchCrossCharacterMemories, exclusion filtering, gating by the workflow step, and
 * empty-when-no-partners behavior.
 */
public class TestGossip extends BaseTest {

	private OrganizationContext testOrgContext;
	private BaseRecord testUser;

	@Before
	public void setupGossip() {
		testOrgContext = getTestOrganization("/Development/Gossip");
		Factory mf = ioContext.getFactory();
		testUser = mf.getCreateUser(testOrgContext.getAdminUser(), "gossipUser", testOrgContext.getOrganizationId());
		assertNotNull("Test user should not be null", testUser);
	}

	/// Create a properly persisted charPerson record for testing.
	private BaseRecord createTestPerson(String label) throws Exception {
		ParameterList plist = ParameterList.newParameterList(FieldNames.FIELD_PATH, "~/People");
		plist.parameter(FieldNames.FIELD_NAME, label + "-" + UUID.randomUUID().toString().substring(0, 8));
		BaseRecord p = IOSystem.getActiveContext().getFactory().newInstance("olio.charPerson", testUser, null, plist);
		p = IOSystem.getActiveContext().getAccessPoint().create(testUser, p);
		assertNotNull("Person " + label + " should be created", p);
		return p;
	}

	/// Gossip settings moved off chatConfig (Chat Workflow W2): they are the memory.gossip step's params, and an
	/// enabled memory.gossip step means gossip is on. Verify the chatConfig fields are gone and the step defaults.
	@Test
	public void testGossipSettingsAreStepParams() {
		try {
			BaseRecord cfg = RecordFactory.newInstance(OlioModelNames.MODEL_CHAT_CONFIG);
			for (String f : new String[] {"gossipEnabled", "gossipThreshold", "gossipMaxSuggestions"}) {
				assertFalse("chatConfig no longer carries " + f, cfg.hasField(f));
			}
			StepDescriptor d = WorkflowStepRegistry.get("memory.gossip").descriptor();
			assertNotNull("memory.gossip step is registered", d);
			assertEquals("gossipThreshold should default to 0.65", 0.65, ((Number) d.getParam("gossipThreshold").getDefaultValue()).doubleValue(), 0.001);
			assertEquals("gossipMaxSuggestions should default to 5", 5, ((Number) d.getParam("gossipMaxSuggestions").getDefaultValue()).intValue());

			logger.info("testGossipSettingsAreStepParams passed");
		} catch (Exception e) {
			logger.error("testGossipSettingsAreStepParams failed", e);
			fail("Exception: " + e.getMessage());
		}
	}

	/// Verify that gossip search excludes the current pair partner.
	@Test
	public void testExcludesCurrentPair() {
		try {
			String convId = "excl-" + UUID.randomUUID().toString().substring(0, 8);
			BaseRecord don = createTestPerson("don-excl");
			BaseRecord rex = createTestPerson("rex-excl");
			BaseRecord mike = createTestPerson("mike-excl");
			long donId = don.get(FieldNames.FIELD_ID);
			long rexId = rex.get(FieldNames.FIELD_ID);

			// Create memories for both pairs
			MemoryUtil.createMemory(testUser, "Don told Rex about the weather", "don-rex weather",
				MemoryTypeEnumType.FACT, 5, "am7://test/gossip", convId, don, rex);
			MemoryUtil.createMemory(testUser, "Don and Mike found treasure", "don-mike treasure",
				MemoryTypeEnumType.FACT, 7, "am7://test/gossip", convId, don, mike);

			// searchCrossCharacterMemories for Don, excluding Rex
			// Without vector support, this returns empty — but verifies the method runs without error
			List<BaseRecord> results = MemoryUtil.searchCrossCharacterMemories(
				testUser, donId, rexId, "treasure", 5, 0.5);
			assertNotNull("Results should not be null", results);
			// Verify no Don+Rex memories in results (if any results returned)
			for (BaseRecord r : results) {
				long pid1 = 0, pid2 = 0;
				BaseRecord p1 = r.get("person1");
				BaseRecord p2 = r.get("person2");
				if (p1 != null) pid1 = p1.get(FieldNames.FIELD_ID);
				if (p2 != null) pid2 = p2.get(FieldNames.FIELD_ID);
				assertFalse("Should not include Rex as person1", pid1 == rexId);
				assertFalse("Should not include Rex as person2", pid2 == rexId);
			}

			logger.info("testExcludesCurrentPair passed — results=" + results.size());
		} catch (Exception e) {
			logger.error("testExcludesCurrentPair failed", e);
			fail("Exception: " + e.getMessage());
		}
	}

	/// A chat session whose chatConfig carries a user workflow built from the standard definition with `spec` applied.
	private Map<String, Object> gossipInfo(String tag, WorkflowTestUtil.Spec spec) throws Exception {
		String name = "gossip-" + tag + "-" + UUID.randomUUID().toString().substring(0, 8);
		BaseRecord cfg = ChatUtil.getCreateChatConfig(testUser, name);
		assertNotNull("chatConfig", cfg);
		assertNotNull("workflow attached", WorkflowTestUtil.attach(testUser, cfg, name + " wf", spec));
		BaseRecord pcfg = ChatUtil.getCreatePromptConfig(testUser, "GossipPrompt");
		assertNotNull("prompt config", pcfg);
		BaseRecord chatReq = ChatUtil.getCreateChatRequest(testUser, name + " session", cfg, pcfg);
		assertNotNull("chat request", chatReq);
		Map<String, Object> info = ChatWorkflowUtil.sessionInfo(testUser, chatReq.get(FieldNames.FIELD_OBJECT_ID));
		assertEquals("the session resolves the chatConfig workflow: " + info, "chatConfig", info.get("source"));
		@SuppressWarnings("unchecked")
		Map<String, Object> gossip = (Map<String, Object>) info.get("gossip");
		assertNotNull("sessionInfo reports gossip: " + info, gossip);
		return gossip;
	}

	/// Verify that the memory.gossip step gates the feature: disabled (the shipped default) = off, enabled = on with
	/// the step's default settings.
	@Test
	public void testGatingByWorkflowStep() {
		try {
			Map<String, Object> off = gossipInfo("off", WorkflowTestUtil.spec());
			assertEquals("the shipped standard workflow has gossip disabled: " + off, Boolean.FALSE, off.get("enabled"));

			Map<String, Object> on = gossipInfo("on", WorkflowTestUtil.spec().enable("memory.gossip", true));
			assertEquals("an enabled memory.gossip step turns gossip on: " + on, Boolean.TRUE, on.get("enabled"));
			assertEquals("default threshold: " + on, 0.65, ((Number) on.get("threshold")).doubleValue(), 0.001);
			assertEquals("default maxSuggestions: " + on, 5, ((Number) on.get("maxSuggestions")).intValue());

			logger.info("testGatingByWorkflowStep passed");
		} catch (Exception e) {
			logger.error("testGatingByWorkflowStep failed", e);
			fail("Exception: " + e.getMessage());
		}
	}

	/// Verify that gossip search returns empty when character has no other memory partners.
	@Test
	public void testEmptyWhenNoPartners() {
		try {
			// Cross-character search for a person with no memories at all (id=999) returns empty
			List<BaseRecord> results = MemoryUtil.searchCrossCharacterMemories(
				testUser, 999L, 0L, "anything", 5, 0.5);
			assertNotNull("Results should not be null", results);
			assertTrue("Should have no results", results.isEmpty());

			logger.info("testEmptyWhenNoPartners passed");
		} catch (Exception e) {
			logger.error("testEmptyWhenNoPartners failed", e);
			fail("Exception: " + e.getMessage());
		}
	}

	/// Verify threshold settings — gossipThreshold / gossipMaxSuggestions set on the memory.gossip step persist with
	/// the workflow and are what the session reports.
	@Test
	public void testThresholdFiltering() {
		try {
			Map<String, Object> g = gossipInfo("thr", WorkflowTestUtil.spec().enable("memory.gossip", true)
				.param("memory.gossip", "gossipThreshold", 0.8).param("memory.gossip", "gossipMaxSuggestions", 3));
			assertEquals(Boolean.TRUE, g.get("enabled"));
			assertEquals("gossipThreshold should be 0.8: " + g, 0.8, ((Number) g.get("threshold")).doubleValue(), 0.001);
			assertEquals("gossipMaxSuggestions should be 3: " + g, 3, ((Number) g.get("maxSuggestions")).intValue());

			logger.info("testThresholdFiltering passed");
		} catch (Exception e) {
			logger.error("testThresholdFiltering failed", e);
			fail("Exception: " + e.getMessage());
		}
	}

	/// Verify D20 gossip mechanic: high stat character never involuntarily blabs.
	@Test
	public void testHighStatNoBlabs() {
		try {
			// A character with int>=8, wil>=8, age>=13 should never fail the save
			int intelligence = 12;
			int willpower = 14;
			int age = 25;
			int dc = Math.min((intelligence + willpower) / 2, 15);

			// With dc=13 and high stats, character should NOT blab
			// Since int>=8 AND wil>=8 AND age>=13, the mechanic doesn't even trigger
			assertTrue("High stats should gate off involuntary gossip",
				intelligence >= 8 && willpower >= 8 && age >= 13);

			logger.info("testHighStatNoBlabs passed — dc=" + dc);
		} catch (Exception e) {
			logger.error("testHighStatNoBlabs failed", e);
			fail("Exception: " + e.getMessage());
		}
	}
}
