package org.cote.accountmanager.olio.llm;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.cote.accountmanager.io.IOSystem;
import org.cote.accountmanager.olio.llm.workflow.ChatWorkflowUtil;
import org.cote.accountmanager.olio.schema.OlioModelNames;
import org.cote.accountmanager.record.BaseRecord;
import org.cote.accountmanager.record.RecordFactory;
import org.cote.accountmanager.schema.FieldNames;

/// Test helper: a user workflow built from a shipped definition with per-step-type param overrides and enable flags,
/// created AS THE USER (the same ChatWorkflowUtil.createWorkflow path REST uses), and attached to a chatConfig or a
/// session. This is how tests that used to set chatConfig memory* fields configure memory now.
public final class WorkflowTestUtil {
	private WorkflowTestUtil() {}

	/// The self-contained chatConfig a deferred generation sends to the task worker (Chat.remoteTaskConfig is
	/// package-private).
	public static BaseRecord remoteTaskConfig(Chat chat) {
		return chat.remoteTaskConfig();
	}

	public static final class Spec {
		final Map<String, Map<String, Object>> params = new LinkedHashMap<>();
		final Map<String, Boolean> enabled = new LinkedHashMap<>();
		final Map<String, String> swaps = new LinkedHashMap<>();
		String base = ChatWorkflowUtil.STANDARD;

		public Spec base(String resourceName) { this.base = resourceName; return this; }
		public Spec param(String stepType, String name, Object value) {
			params.computeIfAbsent(stepType, k -> new LinkedHashMap<>()).put(name, value);
			return this;
		}
		public Spec enable(String stepType, boolean on) { enabled.put(stepType, on); return this; }
		/// Replace the step of type `fromType` with a step of type `toType` in place (same key, edges and ordinal; params
		/// reset to the new type's defaults before any param(toType, ...) overrides apply).
		public Spec swap(String fromType, String toType) { swaps.put(fromType, toType); return this; }
		boolean extractPath;
		/// Pin the pre-W2 extraction path: the library's memory.episode step becomes a memory.extract step keyed "extract"
		/// (edges follow), as standard shipped before W2. For tests about memory.extract cadence/params and the goldens.
		public Spec extractPath() { extractPath = true; return this; }
		/// Background extraction off: the extract path pinned and disabled (what most chat tests had as
		/// extractMemories=false and a default budget unless stated). Identical to the pre-W2 standard with extract off.
		public Spec noExtract() { return extractPath().enable("memory.extract", false); }
	}

	public static Spec spec() { return new Spec(); }

	/// The shipped definition with the spec applied (no identity), as a record template.
	public static BaseRecord template(Spec spec) throws Exception {
		BaseRecord tpl = ChatWorkflowUtil.loadResourceWorkflow(spec.base);
		List<BaseRecord> steps = tpl.get("steps");
		if (spec.extractPath) {
			for (BaseRecord s : steps) {
				if (!"memory.episode".equals(s.get("stepType"))) continue;
				String oldKey = s.get("key");
				s.setValue("stepType", "memory.extract");
				s.setValue("key", "extract");
				s.setValue("label", "Memory extraction");
				s.setValue("params", "{}");
				List<BaseRecord> edges = tpl.get("edges");
				for (BaseRecord e : edges) {
					if (oldKey.equals(e.get("from"))) e.setValue("from", "extract");
					if (oldKey.equals(e.get("to"))) e.setValue("to", "extract");
				}
			}
		}
		for (BaseRecord s : steps) {
			String type = s.get("stepType");
			String to = spec.swaps.get(type);
			if (to != null) {
				s.setValue("stepType", to);
				s.setValue("params", "{}");
				type = to;
			}
			Map<String, Object> over = spec.params.get(type);
			if (over != null) {
				Map<String, Object> p = ChatWorkflowUtil.parseObject(s.get("params"));
				p.putAll(over);
				s.setValue("params", ChatWorkflowUtil.toJson(p));
			}
			Boolean on = spec.enabled.get(type);
			if (on != null) s.setValue("enabled", on);
		}
		return tpl;
	}

	public static BaseRecord create(BaseRecord user, String name, Spec spec) throws Exception {
		return create(user, name, ChatWorkflowUtil.USER_WORKFLOW_PATH, spec);
	}

	public static BaseRecord create(BaseRecord user, String name, String groupPath, Spec spec) throws Exception {
		return ChatWorkflowUtil.createWorkflow(user, template(spec), name, groupPath);
	}

	/// PATCH chatConfig.workflow (identity + name + workflow) as the user. Returns the update result.
	public static BaseRecord attachToConfig(BaseRecord user, BaseRecord chatConfig, BaseRecord workflow) throws Exception {
		BaseRecord patch = RecordFactory.newInstance(OlioModelNames.MODEL_CHAT_CONFIG, new String[] {FieldNames.FIELD_ID, FieldNames.FIELD_OBJECT_ID, FieldNames.FIELD_NAME, "workflow"});
		patch.set(FieldNames.FIELD_ID, chatConfig.get(FieldNames.FIELD_ID));
		patch.set(FieldNames.FIELD_OBJECT_ID, chatConfig.get(FieldNames.FIELD_OBJECT_ID));
		patch.set(FieldNames.FIELD_NAME, chatConfig.get(FieldNames.FIELD_NAME));
		patch.set("workflow", workflow);
		chatConfig.setValue("workflow", workflow);
		return IOSystem.getActiveContext().getAccessPoint().update(user, patch);
	}

	/// Create and attach in one call; returns the workflow.
	public static BaseRecord attach(BaseRecord user, BaseRecord chatConfig, String name, Spec spec) throws Exception {
		BaseRecord wf = create(user, name, spec);
		if (wf == null || attachToConfig(user, chatConfig, wf) == null) return null;
		return wf;
	}

	/// The ChatMemoryParams a spec produces (for DIRECT-mode tests that build a Chat themselves).
	public static ChatMemoryParams memoryParams(Spec spec) throws Exception {
		return ChatWorkflowUtil.memoryParams(null, template(spec));
	}
}
