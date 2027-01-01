package org.cote.accountmanager.olio.llm.policy;

import org.cote.accountmanager.olio.llm.policy.ResponsePolicyEvaluator.PolicyEvaluationResult;
import org.cote.accountmanager.record.BaseRecord;
import org.cote.accountmanager.schema.FieldNames;

/// A policy a workflow's policy.run step adds to one turn (UAT 5, 2027-01-01), independent of the chatConfig's policy.
/// Exactly one of templateName (a shipped olio/llm/policy.<name>.json) or policyRecord (a policy.policy the chat user
/// read through the AccessClient) is set. Chat evaluates every turn policy the same way as the chatConfig's policy:
/// during streaming (the mid-stream check) and on the finished reply.
public final class TurnPolicy {
	private final String key;
	private final String templateName;
	private final BaseRecord policyRecord;

	public TurnPolicy(String key, String templateName, BaseRecord policyRecord) {
		this.key = key;
		this.templateName = (templateName != null && !templateName.isBlank()) ? templateName.trim() : null;
		this.policyRecord = policyRecord;
	}

	/// The policy.run step key (the slot / trace / mid-stream result are keyed by it).
	public String getKey() { return key; }
	public String getTemplateName() { return templateName; }
	public BaseRecord getPolicyRecord() { return policyRecord; }

	/// "template rpg" or the policy record's name, for logs and the trace.
	public String getLabel() {
		if (templateName != null) return "template " + templateName;
		if (policyRecord != null && policyRecord.hasField(FieldNames.FIELD_NAME)) return String.valueOf((Object) policyRecord.get(FieldNames.FIELD_NAME));
		return key;
	}

	/// participants: the chatConfig whose characters give template operations their character context (may be null).
	public PolicyEvaluationResult evaluate(BaseRecord user, String content, BaseRecord participants, String requestId) {
		ResponsePolicyEvaluator rpe = new ResponsePolicyEvaluator();
		if (templateName != null) return rpe.evaluateTemplate(user, content, templateName, participants, requestId);
		return rpe.evaluatePolicyRecord(user, content, policyRecord);
	}
}
