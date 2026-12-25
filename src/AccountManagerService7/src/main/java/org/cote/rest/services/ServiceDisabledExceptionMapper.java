package org.cote.rest.services;

import java.util.LinkedHashMap;
import java.util.Map;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.cote.accountmanager.exceptions.ServiceDisabledException;
import org.cote.accountmanager.util.JSONUtil;

import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.ext.ExceptionMapper;
import jakarta.ws.rs.ext.Provider;

/// Transport mapping for the deployment service switches (ServerConfigUtil.SERVICE_NAMES): a
/// ServiceDisabledException thrown by an Objects7 gate becomes
///   503 {"error": <fixed per-service message>, "reason": "service_disabled", "service": <name>}
/// The message is fixed and URL-free (ServiceDisabledException.messageFor), so nothing about the
/// configured server leaks. Auto-registered by RestServiceConfig's package scan of org.cote.rest.services.
/// No business logic here: the decision was made in Objects7, after the caller's authorization and the
/// target's existence were established.
@Provider
public class ServiceDisabledExceptionMapper implements ExceptionMapper<ServiceDisabledException> {

	private static final Logger logger = LogManager.getLogger(ServiceDisabledExceptionMapper.class);

	@Override
	public Response toResponse(ServiceDisabledException e) {
		logger.info("[SERVICE-GATE] " + e.getService() + "=off (tier=" + e.getTier() + "): request refused (503)");
		return Response.status(ServiceDisabledException.STATUS)
			.type(MediaType.APPLICATION_JSON)
			.entity(toJson(e))
			.build();
	}

	/// Public so the transport tests can pin the exact body shape.
	public static String toJson(ServiceDisabledException e) {
		Map<String, Object> body = new LinkedHashMap<>();
		body.put("error", e.getMessage());
		body.put("reason", ServiceDisabledException.REASON);
		body.put("service", e.getService());
		body.put("tier", e.getTier());
		return JSONUtil.exportObject(body);
	}
}
