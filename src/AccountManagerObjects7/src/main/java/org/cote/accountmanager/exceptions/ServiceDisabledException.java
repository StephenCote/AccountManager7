package org.cote.accountmanager.exceptions;

/// Thrown when a deployment service switch (ServerConfigUtil.SERVICE_NAMES) is off.
///
/// Carries a FIXED, per-service, URL-free message: nothing about the configured server (URL, host,
/// token) ever reaches a caller through it. Service7 maps it to HTTP 503
/// {"error": message, "reason": "service_disabled", "service": name}
/// (org.cote.rest.services.ServiceDisabledExceptionMapper).
///
/// Unchecked on purpose: the gates sit in many call chains whose `catch(Exception)` blocks must
/// rethrow it rather than swallow it (see `rethrowIfDisabled`).
public class ServiceDisabledException extends RuntimeException {

	private static final long serialVersionUID = 1L;

	public static final int STATUS = 503;
	public static final String REASON = "service_disabled";

	/// Which switch refused. TIER_SYSTEM: the /System deployment record (all seven services).
	/// TIER_CONNECTION: the object-level `enabled` on the system.connection a chatConfig references
	/// (llm only, ChatUtil.requireLlmEnabled). Both tiers must be on for an LLM call.
	public static final String TIER_SYSTEM = "system";
	public static final String TIER_CONNECTION = "connection";

	private final String service;
	private final String tier;

	public ServiceDisabledException(String service) {
		super(messageFor(service));
		this.service = service;
		this.tier = TIER_SYSTEM;
	}

	/// Refusal with a caller-supplied message (tier 2: names the connection). The message may name the
	/// connection but must NEVER carry its URL, host or token.
	public ServiceDisabledException(String service, String tier, String message) {
		super(message != null ? message : messageFor(service));
		this.service = service;
		this.tier = (tier != null ? tier : TIER_SYSTEM);
	}

	public String getService() {
		return service;
	}

	public String getTier() {
		return tier;
	}

	public int getStatus() {
		return STATUS;
	}

	public String getReason() {
		return REASON;
	}

	/// Fixed text per service. Never a URL.
	public static String messageFor(String service) {
		String label;
		if(service == null) {
			label = "This service";
		}
		else {
			switch(service) {
				case "llm": label = "The language model service (LLM)"; break;
				case "sd": label = "Image generation (SwarmUI)"; break;
				case "face": label = "Face analysis"; break;
				case "tag": label = "Image tagging"; break;
				case "voice.tts": label = "Text to speech"; break;
				case "voice.stt": label = "Speech to text"; break;
				case "embedding": label = "Embeddings (vector search and indexing)"; break;
				default: label = "This service"; break;
			}
		}
		return label + " is turned off for this deployment. A /System administrator can turn it on in Admin > Service Status.";
	}

	/// Find a ServiceDisabledException anywhere in a cause chain (async wrappers, ExecutionException,
	/// RuntimeException wrappers), or null.
	public static ServiceDisabledException find(Throwable t) {
		int depth = 0;
		while(t != null && depth++ < 16) {
			if(t instanceof ServiceDisabledException) {
				return (ServiceDisabledException) t;
			}
			t = t.getCause();
		}
		return null;
	}

	/// For `catch(Exception e)` blocks on gated paths: rethrow when the cause chain carries a
	/// ServiceDisabledException, otherwise return so the caller's existing handling runs.
	public static void rethrowIfDisabled(Throwable t) {
		ServiceDisabledException sde = find(t);
		if(sde != null) {
			throw sde;
		}
	}
}
