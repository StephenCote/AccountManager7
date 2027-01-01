package org.cote.accountmanager.olio.llm.workflow;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/// One parameter of a workflow step type. Serialized into the step catalog (GET /rest/chat/workflow/steps) in the
/// field-descriptor shape the Ux form engine renders (name / label / type / default / description / limit), so a step
/// form is built from the catalog with no per-step UI code (ChatWorkflowDesign §4.3).
public final class ParamDef {
	public static final String T_INT = "int";
	public static final String T_DOUBLE = "double";
	public static final String T_BOOLEAN = "boolean";
	public static final String T_STRING = "string";
	/// Multi-line text (textarea).
	public static final String T_TEXT = "text";
	/// One of `options`.
	public static final String T_ENUM = "enum";
	/// A record reference by objectId (`baseModel` says which model); the editor renders the entity picker.
	public static final String T_OBJECT = "object";
	private static final java.util.regex.Pattern OBJECT_ID = java.util.regex.Pattern.compile("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$");

	private final String name;
	private final String type;
	private final String label;
	private final Object defaultValue;
	private final String description;
	private Double min = null;
	private Double max = null;
	private List<String> options = new ArrayList<>();
	private String baseModel = null;

	public ParamDef(String name, String type, String label, Object defaultValue, String description) {
		this.name = name;
		this.type = type;
		this.label = label;
		this.defaultValue = defaultValue;
		this.description = description;
	}

	public static ParamDef of(String name, String type, String label, Object def, String description) {
		return new ParamDef(name, type, label, def, description);
	}

	public ParamDef range(double min, double max) {
		this.min = min;
		this.max = max;
		return this;
	}

	public ParamDef options(String... opts) {
		this.options = new ArrayList<>(Arrays.asList(opts));
		return this;
	}

	/// For T_OBJECT: the model the objectId refers to.
	public ParamDef model(String model) {
		this.baseModel = model;
		return this;
	}

	public String getBaseModel() { return baseModel; }
	public String getName() { return name; }
	public String getType() { return type; }
	public String getLabel() { return label; }
	public Object getDefaultValue() { return defaultValue; }
	public String getDescription() { return description; }
	public Double getMin() { return min; }
	public Double getMax() { return max; }
	public List<String> getOptions() { return options; }

	/// Validate and coerce a raw value (JSON or form input). Returns an error message, or null when valid; on success
	/// the coerced value is written to out[0].
	public String coerce(Object raw, Object[] out) {
		Object v = raw;
		try {
			switch (type) {
				case T_INT:
					v = (raw instanceof Number) ? ((Number) raw).intValue() : (int) Double.parseDouble(raw.toString().trim());
					break;
				case T_DOUBLE:
					v = (raw instanceof Number) ? ((Number) raw).doubleValue() : Double.parseDouble(raw.toString().trim());
					break;
				case T_BOOLEAN:
					if (raw instanceof Boolean) { v = raw; }
					else {
						String s = raw.toString().trim().toLowerCase();
						if (!s.equals("true") && !s.equals("false")) return name + ": expected true or false";
						v = Boolean.valueOf(s);
					}
					break;
				case T_OBJECT:
					v = raw.toString().trim();
					if (!((String) v).isEmpty() && !OBJECT_ID.matcher((String) v).matches()) return name + ": expected an objectId";
					break;
				case T_ENUM:
					v = raw.toString();
					if (!options.isEmpty() && !options.contains(v)) return name + ": must be one of " + options;
					break;
				default:
					v = raw.toString();
			}
		}
		catch (NumberFormatException e) {
			return name + ": expected a number";
		}
		if (v instanceof Number && (min != null || max != null)) {
			double d = ((Number) v).doubleValue();
			if (min != null && d < min) return name + ": below the minimum " + fmt(min);
			if (max != null && d > max) return name + ": above the maximum " + fmt(max);
		}
		out[0] = v;
		return null;
	}

	private static String fmt(double d) {
		return (d == Math.rint(d)) ? Long.toString((long) d) : Double.toString(d);
	}

	public Map<String, Object> toMap() {
		Map<String, Object> m = new LinkedHashMap<>();
		m.put("name", name);
		m.put("type", type);
		m.put("label", label);
		m.put("default", defaultValue);
		m.put("description", description);
		if (min != null) m.put("min", min);
		if (max != null) m.put("max", max);
		if (!options.isEmpty()) m.put("limit", options);
		if (baseModel != null) m.put("baseModel", baseModel);
		return m;
	}
}
