package org.cote.accountmanager.mcp;

import java.util.List;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * Filters MCP context blocks from message content, categorizing them
 * and removing ephemeral and inline-resource blocks from the display content.
 * (The showEphemeral / renderResources toggles were test-only and were removed in W0, ChatWorkflowDesign §11.1.)
 *
 * Replaces ad-hoc filtering functions like:
 *   pruneOut(cnt, "--- CITATION", "END CITATIONS ---")
 *   pruneTag(cnt, "think")
 *   pruneToMark(cnt, "(Reminder")
 */
public class McpContextFilter {

	private static final Logger logger = LogManager.getLogger(McpContextFilter.class);

	public McpContextFilter() {}

	/**
	 * Filter content, categorizing MCP blocks and stripping ephemeral and inline-resource blocks.
	 *
	 * @param content The raw message content
	 * @return McpFilterResult with cleaned content and categorized contexts
	 */
	public McpFilterResult filter(String content) {
		McpFilterResult result = new McpFilterResult();

		if (content == null || content.isEmpty()) {
			result.setContent(content != null ? content : "");
			return result;
		}

		List<McpContext> contexts = McpContextParser.parse(content);

		// Categorize each context
		for (McpContext ctx : contexts) {
			categorize(ctx, result);
		}

		// Build filtered content: remove in reverse order to preserve positions
		StringBuilder filtered = new StringBuilder(content);
		for (int i = contexts.size() - 1; i >= 0; i--) {
			McpContext ctx = contexts.get(i);
			if (ctx.isEphemeral() || ctx.isInline()) {
				filtered.replace(ctx.getStart(), ctx.getEnd(), "");
			}
		}
		result.setContent(filtered.toString());

		return result;
	}

	/**
	 * Categorize a context block based on its URI and type.
	 */
	private void categorize(McpContext ctx, McpFilterResult result) {
		String uri = ctx.getUri();
		String type = ctx.getType();

		if (uri != null && uri.contains("/citations/")) {
			result.getCitations().add(ctx);
		} else if (uri != null && uri.contains("/reminder/")) {
			result.getReminders().add(ctx);
		} else if (uri != null && uri.contains("/keyframe/")) {
			result.getKeyframes().add(ctx);
		} else if (uri != null && uri.contains("/metrics/")) {
			result.getMetrics().add(ctx);
		} else if ("reasoning".equals(type)) {
			result.getReasoning().add(ctx);
		} else if (ctx.isInline() || (uri != null && uri.contains("/media/"))) {
			result.getMedia().add(ctx);
		}
	}

}
