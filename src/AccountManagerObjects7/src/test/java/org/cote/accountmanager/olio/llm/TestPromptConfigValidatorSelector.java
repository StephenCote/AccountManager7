package org.cote.accountmanager.olio.llm;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.cote.accountmanager.objects.tests.BaseTest;
import org.cote.accountmanager.olio.schema.OlioModelNames;
import org.cote.accountmanager.record.BaseRecord;
import org.cote.accountmanager.record.RecordFactory;
import org.junit.Test;

/// PromptConfigValidator and the ${dynamicRules:part,...} selector (2026-12-30). The validator must accept exactly what
/// PromptUtil.buildDynamicRulesReplacement replaces in full: the bare ${dynamicRules}, and a selector in the composer's
/// form (letters and commas, no spaces) whose every part is in PromptUtil.DYNAMIC_RULE_PARTS. Anything else is flagged:
/// an unknown part (the composer drops it with a WARN), an empty selector, and a spaced selector (the composer never
/// matches it, so it would reach the LLM as raw ${...} text). In-memory promptConfig; no DB or LLM.
public class TestPromptConfigValidatorSelector extends BaseTest {

	private static Set<String> flagged(String... systemLines) throws Exception {
		BaseRecord cfg = RecordFactory.newInstance(OlioModelNames.MODEL_PROMPT_CONFIG);
		List<String> system = new ArrayList<>();
		for (String l : systemLines) system.add(l);
		cfg.set("system", system);
		ValidationResult r = PromptConfigValidator.validate(cfg);
		Set<String> out = new HashSet<>();
		for (ValidationResult.UnknownToken t : r.getUnknownTokens()) {
			assertEquals("flagged in the field it came from", "system", t.getFieldName());
			out.add(t.getToken());
		}
		assertEquals("isValid agrees with the flag list", out.isEmpty(), r.isValid());
		return out;
	}

	@Test
	public void knownSelectorsPass() throws Exception {
		assertTrue(flagged("RULES:", "${dynamicRules}").isEmpty());
		assertTrue(flagged("${dynamicRules:censor,clarification}").isEmpty());
		for (String part : PromptUtil.DYNAMIC_RULE_PARTS) {
			assertTrue("single part " + part, flagged("${dynamicRules:" + part + "}").isEmpty());
		}
		assertTrue("every part, in reverse order", flagged("${dynamicRules:clarification,revision,nlp,response,censor,stayInCharacter,episode}").isEmpty());
	}

	@Test
	public void unknownOrMalformedSelectorsAreFlagged() throws Exception {
		Set<String> f = flagged(
			"${dynamicRules:censor,bogus}",
			"${dynamicRules:}",
			"${dynamicRules: censor, clarification}",
			"${dynamicRules:Censor}",
			"${dynamicRules:censor,,clarification}",
			"${dynamicRules:clarification}");
		assertTrue("unknown part: " + f, f.contains("dynamicRules:censor,bogus"));
		assertTrue("empty selector: " + f, f.contains("dynamicRules:"));
		assertTrue("spaced selector (never replaced by the composer): " + f, f.contains("dynamicRules: censor, clarification"));
		assertTrue("parts are case-sensitive: " + f, f.contains("dynamicRules:Censor"));
		assertTrue("empty part: " + f, f.contains("dynamicRules:censor,,clarification"));
		assertFalse("the valid selector on the same config is not flagged: " + f, f.contains("dynamicRules:clarification"));
		assertEquals("exactly the five bad selectors: " + f, 5, f.size());
	}

	@Test
	public void sharedPredicateMatchesTheComposer() {
		assertTrue(PromptUtil.isKnownDynamicRuleSelector("dynamicRules:censor"));
		assertFalse(PromptUtil.isKnownDynamicRuleSelector("dynamicRules: censor"));
		assertFalse(PromptUtil.isKnownDynamicRuleSelector("dynamicRules:bogus"));
		assertFalse("the bare token is not a selector", PromptUtil.isKnownDynamicRuleSelector("dynamicRules"));
		assertFalse(PromptUtil.isKnownDynamicRuleSelector(null));
	}
}
