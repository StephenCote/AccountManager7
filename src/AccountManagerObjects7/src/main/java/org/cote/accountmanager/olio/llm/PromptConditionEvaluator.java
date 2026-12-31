package org.cote.accountmanager.olio.llm;

import java.util.List;
import java.util.Map;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.cote.accountmanager.record.BaseRecord;

/**
 * Evaluates condition expressions against chatConfig state.
 * Supports simple boolean fields, comparisons, negation, and logical operators.
 *
 * Condition syntax:
 *   "fieldName"                  - truthy check (boolean true, non-null string, non-empty list)
 *   "!fieldName"                 - negated truthy check
 *   "field==value"               - equality comparison (string or enum)
 *   "field!=value"               - inequality
 *   "field.size>0"               - list size comparison
 *   "expr1&&expr2"               - logical AND
 *   "expr1||expr2"               - logical OR (evaluated after AND)
 *
 * Null/empty condition always returns true (unconditional section).
 */
public class PromptConditionEvaluator {
	private static final Logger logger = LogManager.getLogger(PromptConditionEvaluator.class);

	private PromptConditionEvaluator() {}

	public static boolean evaluate(String condition, BaseRecord chatConfig) {
		return evaluate(condition, chatConfig, null);
	}

	/// vars: turn-scoped condition variables that win over chatConfig fields of the same name. Chat passes the memory
	/// recall step's params here (memoryBudget, ...), which moved off chatConfig into the workflow (2026-12-31), so a
	/// template condition like "memoryBudget" keeps meaning "recall is on with a positive budget". A condition is still
	/// evaluated when chatConfig is null if vars are given.
	public static boolean evaluate(String condition, BaseRecord chatConfig, Map<String, Object> vars) {
		if (condition == null || condition.trim().isEmpty()) {
			return true;
		}
		if (chatConfig == null && (vars == null || vars.isEmpty())) {
			return false;
		}
		try {
			return evaluateExpression(condition.trim(), chatConfig, vars);
		} catch (Exception e) {
			logger.warn("Condition evaluation error for '" + condition + "': " + e.getMessage());
			return false;
		}
	}

	private static boolean evaluateExpression(String expr, BaseRecord chatConfig, Map<String, Object> vars) {
		// Handle OR (lowest precedence) — split on || not inside tokens
		int orIdx = findOperator(expr, "||");
		if (orIdx >= 0) {
			String left = expr.substring(0, orIdx).trim();
			String right = expr.substring(orIdx + 2).trim();
			return evaluateExpression(left, chatConfig, vars) || evaluateExpression(right, chatConfig, vars);
		}

		// Handle AND
		int andIdx = findOperator(expr, "&&");
		if (andIdx >= 0) {
			String left = expr.substring(0, andIdx).trim();
			String right = expr.substring(andIdx + 2).trim();
			return evaluateExpression(left, chatConfig, vars) && evaluateExpression(right, chatConfig, vars);
		}

		// Handle negation
		if (expr.startsWith("!")) {
			return !evaluateExpression(expr.substring(1).trim(), chatConfig, vars);
		}

		// Handle comparison operators
		int neqIdx = expr.indexOf("!=");
		if (neqIdx > 0) {
			String field = expr.substring(0, neqIdx).trim();
			String value = expr.substring(neqIdx + 2).trim();
			return !valueEquals(resolveValue(field, chatConfig, vars), value);
		}

		int eqIdx = expr.indexOf("==");
		if (eqIdx > 0) {
			String field = expr.substring(0, eqIdx).trim();
			String value = expr.substring(eqIdx + 2).trim();
			return valueEquals(resolveValue(field, chatConfig, vars), value);
		}

		// Handle .size>N comparison for lists
		int sizeIdx = expr.indexOf(".size>");
		if (sizeIdx > 0) {
			String field = expr.substring(0, sizeIdx).trim();
			String threshold = expr.substring(sizeIdx + 6).trim();
			return listSizeGreaterThan(chatConfig, vars, field, Integer.parseInt(threshold));
		}
		int sizeLtIdx = expr.indexOf(".size<");
		if (sizeLtIdx > 0) {
			String field = expr.substring(0, sizeLtIdx).trim();
			String threshold = expr.substring(sizeLtIdx + 6).trim();
			return listSizeLessThan(chatConfig, vars, field, Integer.parseInt(threshold));
		}

		// Simple truthy check on a field
		return isTruthy(resolveValue(expr, chatConfig, vars));
	}

	/**
	 * Find operator at top level (not inside nested expressions).
	 * Simple scan — no parenthesis support needed for current use cases.
	 */
	private static int findOperator(String expr, String op) {
		return expr.indexOf(op);
	}

	private static Object resolveValue(String fieldPath, BaseRecord chatConfig, Map<String, Object> vars) {
		if (vars != null && vars.containsKey(fieldPath)) {
			return vars.get(fieldPath);
		}
		if (chatConfig == null) {
			return null;
		}
		try {
			return chatConfig.get(fieldPath);
		} catch (Exception e) {
			return null;
		}
	}

	private static boolean isTruthy(Object value) {
		if (value == null) return false;
		if (value instanceof Boolean) return (Boolean) value;
		if (value instanceof String) return !((String) value).isEmpty();
		if (value instanceof List) return !((List<?>) value).isEmpty();
		if (value instanceof Number) return ((Number) value).doubleValue() != 0;
		// Enum values are truthy if not null
		return true;
	}

	private static boolean valueEquals(Object fieldValue, String compareValue) {
		if (fieldValue == null) return "null".equals(compareValue);
		String fieldStr = fieldValue.toString();
		return fieldStr.equalsIgnoreCase(compareValue);
	}

	private static boolean listSizeGreaterThan(BaseRecord chatConfig, Map<String, Object> vars, String field, int threshold) {
		Object val = resolveValue(field, chatConfig, vars);
		if (val instanceof List) {
			return ((List<?>) val).size() > threshold;
		}
		return false;
	}

	private static boolean listSizeLessThan(BaseRecord chatConfig, Map<String, Object> vars, String field, int threshold) {
		Object val = resolveValue(field, chatConfig, vars);
		if (val instanceof List) {
			return ((List<?>) val).size() < threshold;
		}
		return false;
	}
}
