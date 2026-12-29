/**
 * ChatTokenRenderer — Token processing for LLM responses (ESM port)
 * Handles image tokens (${image.*}), audio tokens (${audio.text "..."}),
 * MCP context blocks, and display pruning.
 *
 * Image/audio resolution uses the ported am7imageTokens / am7audioTokens modules (imported below and
 * also registered on window for the older window.* checks). The placeholder branches only run when
 * those globals are absent, e.g. in a non-browser test environment.
 */
import m from 'mithril';
import { processWardrobeTokens, stripWardrobeTokens } from './wardrobeTokens.js';
import { LLMConnector } from './LLMConnector.js';
import { am7imageTokens } from './imageTokens.js';
import { am7audioTokens } from './audioTokens.js';

// Register on window for backward compat with existing window.am7imageTokens checks
if (typeof window !== "undefined") {
    window.am7imageTokens = am7imageTokens;
    window.am7audioTokens = am7audioTokens;
}

const IMAGE_TOKEN_RE = /\$\{image\.([^}]+)\}/g;

/// Tags whose content is hidden unless show-thoughts is toggled on. think/thought are model
/// reasoning; private is the character's internal dialog requested by the prompt config.
/// (*asterisk* emotes are deliberately NOT here — they are meant to stay visible.)
const THOUGHT_TAGS = ["think", "thought", "private"];
const THOUGHT_BLOCK_RE = /<(think|thought|private)>([\s\S]*?)<\/\1>/gi;
// Backend produces ${audio.TEXT} — arbitrary text after "audio." until closing }
const AUDIO_TOKEN_RE = /\$\{audio\.([^}]+)\}/g;
// Backend uses XML format: <mcp:context type="..." uri="..." ephemeral="true">...</mcp:context>
// Match the full tag and extract attributes in the handler function
const MCP_BLOCK_RE = /<mcp:context\s+([^>]*)>([\s\S]*?)<\/mcp:context>/g;
// Also match self-closing <mcp:resource uri="..." tags="..." /> for inline media
const MCP_RESOURCE_RE = /<mcp:resource\s+[^>]*?\/>/g;

function mcpAttr(attrs, name) {
    let re = new RegExp(name + '="([^"]*)"');
    let m = re.exec(attrs);
    return m ? m[1] : "";
}

function escapeHtmlAttr(str) {
    if (!str) return "";
    if (typeof str !== "string") str = String(str);
    return str.replace(/&/g, "&amp;").replace(/</g, "&lt;").replace(/>/g, "&gt;")
              .replace(/"/g, "&quot;").replace(/'/g, "&#39;");
}

/// Third-party character reference: @[Display Name](charPersonObjectId) — same grammar as the server's
/// ChatCharacterRefUtil.REF. Stored history keeps the token; the server swaps in the name and the character's
/// public description per LLM call.
const CHAR_REF = /@\[([^\]\r\n]{1,80})\]\(([0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12})\)/g;

const ChatTokenRenderer = {

    CHAR_REF: CHAR_REF,

    /// Build the token text for a character (name falls back to firstName / "Character"). "]" and newlines would
    /// end the token early, so they are removed from the display name.
    characterRefToken: function(name, objectId) {
        let n = String(name || "Character").replace(/[\]\r\n]/g, " ").trim().substring(0, 80) || "Character";
        return "@[" + n + "](" + objectId + ")";
    },

    /// Distinct references in a text: [{name, objectId}], first-seen order.
    parseCharacterRefs: function(content) {
        let out = [];
        if (!content || typeof content !== "string" || content.indexOf("@[") < 0) return out;
        let seen = {};
        content.replace(CHAR_REF, function(_, name, oid) {
            let k = oid.toLowerCase();
            if (!seen[k]) { seen[k] = true; out.push({ name: name.trim(), objectId: oid }); }
            return _;
        });
        return out;
    },

    /// Render each reference as a link chip to the character (opens its object view in a new tab). Runs before
    /// markdown: marked would otherwise turn "[Name](objectId)" into a relative link that the hash router follows.
    processCharacterRefs: function(content) {
        if (!content || typeof content !== "string" || content.indexOf("@[") < 0) return content;
        let base = (typeof window !== "undefined" && window.location) ? window.location.pathname : "";
        return content.replace(CHAR_REF, function(_, name, oid) {
            let n = escapeHtmlAttr(name.trim());
            return '<a class="am7-charref inline-flex items-center px-1.5 rounded-md bg-indigo-100 text-indigo-800 dark:bg-indigo-900/40 dark:text-indigo-200 no-underline hover:underline"'
                + ' data-charref="' + oid + '" href="' + base + '#!/view/olio.charPerson/' + oid + '" target="_blank" rel="noopener"'
                + ' title="Character reference: ' + n + '">@' + n + '</a>';
        });
    },

    /**
     * Parse image tokens from content string (Ux7 ChatTokenRenderer.js:25 — part of the OI-20 token
     * API, dropped in the first ESM port; the LLM test harness "Tokens" category exercises it).
     * Returns the am7imageTokens descriptors ({key, id, tags, start, end, ...}) or [].
     */
    parseImageTokens: function(content) {
        if (!content || typeof content !== "string") return [];
        return am7imageTokens.parse(content) || [];
    },

    /**
     * Parse audio tokens from content string (Ux7 ChatTokenRenderer.js:36). Returns the
     * am7audioTokens descriptors ({text, start, end, ...}) or [].
     */
    parseAudioTokens: function(content) {
        if (!content || typeof content !== "string") return [];
        return am7audioTokens.parse(content) || [];
    },

    /**
     * Process image tokens in content string.
     * With am7imageTokens loaded: resolves to <img> elements with cached URLs.
     * Without: renders placeholder spans.
     */
    /** Render ${outfit...}/${dress...}/${give...} as chips (chat/wardrobeTokens.js). */
    processWardrobeTokens: function(content) {
        return processWardrobeTokens(content);
    },

    processImageTokens: function(content, msgRole, msgIndex, characters, state, onResolve) {
        if (!content || typeof content !== "string" || content.indexOf("${image.") === -1) return content;

        // Full resolution when token library available
        if (typeof window !== "undefined" && window.am7imageTokens) {
            let tokens = window.am7imageTokens.parse(content);
            if (!tokens || !tokens.length) return content;
            let result = content;
            // Process in reverse to preserve indices
            for (let i = tokens.length - 1; i >= 0; i--) {
                let tok = tokens[i];
                /// DISPLAY looks up by objectId as well as the full key (as am7imageTokens.processContent
                /// does). A tag-only token is resolved, cached under the oid and its OLD key, and patched to
                /// ${image.<oid>.<tags>} — a key nothing caches — so a keyed lookup alone left the placeholder
                /// up until a page refresh (resolveChatImages skips a token whose oid is already cached).
                /// RESOLUTION is still triggered on a keyed miss, exactly as before: resolveChatImages also
                /// writes the per-message [image] note, and a token whose image another message already
                /// resolved (same oid, different tags) still needs its own note.
                let tcache = window.am7imageTokens.cache;
                let keyed = tcache ? tcache[tok.key] : null;
                let cached = keyed || (tcache && tok.id ? tcache[tok.id] : null);
                let replacement;
                if (cached && cached.url) {
                    replacement = '<img src="' + escapeHtmlAttr(cached.url) + '" '
                        + 'alt="' + escapeHtmlAttr(tok.tags) + '" '
                        + 'class="inline-block max-w-xs rounded shadow cursor-pointer" '
                        + 'data-token-key="' + escapeHtmlAttr(tok.key) + '" />';
                } else {
                    replacement = '<span class="inline-block bg-gray-200 dark:bg-gray-700 rounded px-2 py-1 text-xs text-gray-500">'
                        + '<span class="material-symbols-outlined" style="font-size:14px;vertical-align:middle;">image</span> '
                        + escapeHtmlAttr(tok.tags) + '</span>';
                }
                // Trigger async resolution (once per message content). Not once per token key: a tag-only
                // key ("casual") recurs across replies and within one, and each occurrence needs its own
                // image. A resolution that patches the message changes its content, so the follow-up pass
                // runs once and finds nothing pending; a failed one leaves the content and is not retried.
                let guardKey = "m" + msgIndex + ":" + content;
                if (!(keyed && keyed.url) && state && !state.resolvingImages[guardKey]) {
                    state.resolvingImages[guardKey] = true;
                    ChatTokenRenderer._resolveImages(msgIndex, characters, state, onResolve);
                }
                result = result.substring(0, tok.start) + replacement + result.substring(tok.end);
            }
            return result;
        }

        // Fallback: placeholder spans
        return content.replace(IMAGE_TOKEN_RE, function(match, tags) {
            return '<span class="inline-block bg-gray-200 dark:bg-gray-700 rounded px-2 py-1 text-xs text-gray-500">'
                + '<span class="material-symbols-outlined" style="font-size:14px;vertical-align:middle;">image</span> '
                + escapeHtmlAttr(tags) + '</span>';
        });
    },

    /**
     * Process audio tokens in content string.
     * With am7audioTokens loaded: creates interactive audio player buttons.
     * Without: renders placeholder spans.
     */
    processAudioTokens: function(content, msgRole, msgIndex, characters, sessionId) {
        if (!content || typeof content !== "string" || content.indexOf("${audio.") === -1) return content;

        // Full audio when token library available
        if (typeof window !== "undefined" && window.am7audioTokens) {
            let tokens = window.am7audioTokens.parse(content);
            if (!tokens || !tokens.length) return content;

            let profileId = null;
            if (characters) {
                if (msgRole === "assistant" && characters.system && characters.system.profile) {
                    profileId = characters.system.profile.objectId;
                } else if (characters.user && characters.user.profile) {
                    profileId = characters.user.profile.objectId;
                }
            }

            // Build unique audio IDs: charName + sessionId + role + msgIndex + tokenIndex + textHash
            // Prevents reuse across different sessions/messages (Ux7 pattern)
            let charName = '';
            if (characters) {
                let c = (msgRole === "assistant") ? characters.system : characters.user;
                if (c && c.name) charName = c.name.replace(/\W/g, '').substring(0, 20);
            }
            let sid = sessionId ? String(sessionId).substring(0, 8) : 'nosess';

            let result = content;
            for (let i = tokens.length - 1; i >= 0; i--) {
                let tok = tokens[i];
                let textHash = 0;
                for (let ci = 0; ci < tok.text.length; ci++) { textHash = ((textHash << 5) - textHash + tok.text.charCodeAt(ci)) | 0; }
                let btnId = charName + "-" + sid + "-" + msgRole + "-" + msgIndex + "-" + i + "-" + Math.abs(textHash);
                window.am7audioTokens.register(btnId, tok.text, profileId, sessionId);
                let state = window.am7audioTokens.state(btnId);
                let icon = state === "playing" ? "stop" : "volume_up";
                let replacement = '<button class="inline-flex items-center gap-1 bg-blue-100 dark:bg-blue-900 rounded px-2 py-0.5 text-xs cursor-pointer hover:bg-blue-200 dark:hover:bg-blue-800" '
                    + 'data-audio-id="' + escapeHtmlAttr(btnId) + '" '
                    + 'data-audio-text="' + escapeHtmlAttr(tok.text) + '">'
                    + '<span class="material-symbols-outlined" style="font-size:14px;">' + icon + '</span>'
                    + '<span>' + escapeHtmlAttr(tok.text) + '</span></button>';
                result = result.substring(0, tok.start) + replacement + result.substring(tok.end);
            }
            return result;
        }

        // Fallback: placeholder spans
        return content.replace(AUDIO_TOKEN_RE, function(match, text) {
            return '<span class="inline-flex items-center gap-1 bg-blue-100 dark:bg-blue-900 rounded px-2 py-0.5 text-xs">'
                + '<span class="material-symbols-outlined" style="font-size:14px;">volume_up</span>'
                + '<span>' + escapeHtmlAttr(text) + '</span></span>';
        });
    },

    /**
     * Process MCP context blocks in content.
     * In debug mode: render as collapsible cards with type/uri info.
     * In normal mode: strip all MCP blocks from display.
     */
    processMcpTokens: function(content, debugMode) {
        if (!content || (content.indexOf("<mcp:context") === -1 && content.indexOf("<mcp:resource") === -1)) return content;

        if (!debugMode) {
            return content.replace(MCP_BLOCK_RE, "").replace(MCP_RESOURCE_RE, "").trim();
        }

        // Strip inline resource tags in debug mode too (they render via image tokens)
        content = content.replace(MCP_RESOURCE_RE, "");

        return content.replace(MCP_BLOCK_RE, function(match, attrs, body) {
            let type = mcpAttr(attrs, "type");
            let uri = mcpAttr(attrs, "uri");
            let iconMap = {
                memory: "psychology",
                keyframe: "bookmark",
                reminder: "notifications",
                context: "description",
                directive: "policy",
                resource: "description",
                reasoning: "lightbulb"
            };
            let icon = iconMap[type] || "data_object";
            let headerText = type || "context";
            if (uri) headerText += " — " + uri;
            let preview = body.trim().substring(0, 200);
            if (body.trim().length > 200) preview += "...";

            return '<details class="my-1 rounded border border-gray-300 dark:border-gray-600 text-xs">'
                + '<summary class="flex items-center gap-1 px-2 py-1 bg-gray-100 dark:bg-gray-800 cursor-pointer">'
                + '<span class="material-symbols-outlined" style="font-size:14px;">' + icon + '</span>'
                + '<span class="text-gray-500">' + escapeHtmlAttr(headerText) + '</span>'
                + '</summary>'
                + '<div class="px-2 py-1 text-gray-600 dark:text-gray-400 whitespace-pre-wrap">'
                + escapeHtmlAttr(preview)
                + '</div></details>';
        });
    },

    /**
     * Hide or reveal thought blocks (<think>, <thought>, <private>).
     * hideThoughts=true strips them; otherwise each block is wrapped in a styled <details> so it is
     * actually visible (a raw unknown element passed to marked renders unstyled and blends in).
     */
    renderThoughts: function(content, hideThoughts) {
        if (!content) return "";
        if (hideThoughts) {
            return content.replace(THOUGHT_BLOCK_RE, "");
        }
        return content.replace(THOUGHT_BLOCK_RE, function(_m, tag, inner) {
            let escaped = String(inner)
                .replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;');
            let label = tag.toLowerCase() === "private" ? "private" : "thinking";
            return '<details class="chat-thoughts my-2 rounded border border-amber-300 dark:border-amber-700 bg-amber-50/40 dark:bg-amber-900/20 text-xs" open>'
                 + '<summary class="cursor-pointer px-2 py-1 text-amber-700 dark:text-amber-300 font-medium">' + label + '</summary>'
                 + '<div class="px-2 py-1 whitespace-pre-wrap text-gray-700 dark:text-gray-300">'
                 + escaped
                 + '</div></details>';
        });
    },

    /**
     * Prune content for display — removes LLM artifacts and metadata.
     * Optionally strips thinking/thought/private tags.
     */
    pruneForDisplay: function(content, hideThoughts) {
        if (!content) return "";
        if (hideThoughts) {
            THOUGHT_TAGS.forEach(function(t) { content = LLMConnector.pruneTag(content, t); });
        }
        content = LLMConnector.pruneToMark(content, "<|reserved_special_token");
        content = LLMConnector.pruneToMark(content, "(Metrics");
        content = LLMConnector.pruneToMark(content, "(Reminder");
        content = LLMConnector.pruneToMark(content, "(KeyFrame");
        content = LLMConnector.pruneOut(content, "--- INTERACTION HISTORY", "END INTERACTION HISTORY ---");
        content = LLMConnector.pruneOther(content);
        // Strip citation markers like [1], [2] etc.
        content = content.replace(/\[\d+\]/g, "");
        return content;
    },

    /**
     * Apply all standard display pruning and token processing to chat content.
     * Returns processed content with tokens rendered.
     */
    processContent: function(content, options) {
        if (!content) return "";
        if (typeof content !== "string") content = String(content);
        let opts = options || {};
        content = ChatTokenRenderer.processWardrobeTokens(content);   // before pruning: needs the [wardrobe] notes
        content = ChatTokenRenderer.pruneForDisplay(content, opts.hideThoughts !== false);
        content = ChatTokenRenderer.processMcpTokens(content, opts.debugMode);
        content = ChatTokenRenderer.processImageTokens(
            content, opts.msgRole, opts.msgIndex, opts.characters, opts.state, opts.onResolve
        );
        content = ChatTokenRenderer.processAudioTokens(
            content, opts.msgRole, opts.msgIndex, opts.characters, opts.sessionId
        );
        return content;
    },

    /**
     * Strip all tokens from content (for plain-text display).
     */
    stripTokens: function(content) {
        if (!content) return "";
        content = content.replace(IMAGE_TOKEN_RE, "");
        content = content.replace(AUDIO_TOKEN_RE, "");
        content = stripWardrobeTokens(content);
        content = content.replace(MCP_BLOCK_RE, "");
        content = content.replace(MCP_RESOURCE_RE, "");
        return content.trim();
    },

    /**
     * Internal: async image resolution pipeline.
     * Called when processImageTokens encounters unresolved tokens.
     */
    _resolveImages: function(msgIndex, characters, state, onResolve) {
        if (!window.am7imageTokens || !onResolve) return;
        Promise.resolve(onResolve(msgIndex, characters, state)).then(() => {
            m.redraw();
        }).catch(e => {
            console.warn("[ChatTokenRenderer] Image resolution failed:", e);
        });
    }
};

export { ChatTokenRenderer };
export default ChatTokenRenderer;
