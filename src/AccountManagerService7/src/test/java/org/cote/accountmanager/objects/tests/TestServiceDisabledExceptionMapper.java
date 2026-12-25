package org.cote.accountmanager.objects.tests;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;

import java.util.LinkedHashMap;
import java.util.Map;

import org.cote.accountmanager.exceptions.ServiceDisabledException;
import org.cote.accountmanager.util.JSONUtil;
import org.cote.accountmanager.util.ServerConfigUtil;
import org.cote.rest.services.ServiceDisabledExceptionMapper;
import org.junit.Test;

import jakarta.ws.rs.core.Response;

/// Pins the REST refusal contract for a switched-off deployment service (consumed by Ux752):
///   503 {"error": <fixed, URL-free message>, "reason": "service_disabled", "service": <name>}
/// for every service name, including a refusal wrapped in another exception (the PictureBook/ChapBook
/// catch blocks rethrow the cause via ServiceDisabledException.rethrowIfDisabled).
public class TestServiceDisabledExceptionMapper {

	@SuppressWarnings("unchecked")
	@Test
	public void TestEveryServiceMapsTo503WithStableShape() {
		ServiceDisabledExceptionMapper mapper = new ServiceDisabledExceptionMapper();
		for(String name : ServerConfigUtil.SERVICE_NAMES) {
			Response r = mapper.toResponse(new ServiceDisabledException(name));
			assertEquals(503, r.getStatus());
			assertNotNull(r.getEntity());
			Map<String, Object> body = JSONUtil.importObject(r.getEntity().toString(), LinkedHashMap.class);
			assertNotNull("not JSON: " + r.getEntity(), body);
			assertEquals(4, body.size());
			assertEquals(ServiceDisabledException.TIER_SYSTEM, body.get("tier"));
			assertEquals("service_disabled", body.get("reason"));
			assertEquals(name, body.get("service"));
			String err = String.valueOf(body.get("error"));
			assertFalse("message for " + name + " is blank", err.isBlank());
			assertFalse("message for " + name + " carries a URL: " + err, err.contains("://"));
		}
	}

	@Test
	public void TestWrappedRefusalIsFoundAndRethrown() {
		RuntimeException wrapped = new RuntimeException("job failed", new IllegalStateException("inner", new ServiceDisabledException(ServerConfigUtil.SERVER_SD)));
		ServiceDisabledException found = ServiceDisabledException.find(wrapped);
		assertNotNull(found);
		assertEquals(ServerConfigUtil.SERVER_SD, found.getService());
		try {
			ServiceDisabledException.rethrowIfDisabled(wrapped);
			org.junit.Assert.fail("rethrowIfDisabled must rethrow the wrapped refusal");
		}
		catch(ServiceDisabledException e) {
			assertEquals(ServerConfigUtil.SERVER_SD, e.getService());
		}
		/// A plain failure is left alone.
		ServiceDisabledException.rethrowIfDisabled(new RuntimeException("plain"));
	}

	@SuppressWarnings("unchecked")
	@Test
	public void TestConnectionTierBodyCarriesTierAndMessage() {
		ServiceDisabledExceptionMapper mapper = new ServiceDisabledExceptionMapper();
		String msg = "The LLM connection 'My Conn' is turned off.";
		Response r = mapper.toResponse(new ServiceDisabledException(ServerConfigUtil.SERVER_LLM, ServiceDisabledException.TIER_CONNECTION, msg));
		assertEquals(503, r.getStatus());
		Map<String, Object> body = JSONUtil.importObject(r.getEntity().toString(), LinkedHashMap.class);
		assertEquals("service_disabled", body.get("reason"));
		assertEquals("llm", body.get("service"));
		assertEquals("connection", body.get("tier"));
		assertEquals(msg, body.get("error"));
	}
}
