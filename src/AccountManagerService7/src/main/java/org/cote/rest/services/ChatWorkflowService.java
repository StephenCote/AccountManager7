package org.cote.rest.services;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.cote.accountmanager.olio.llm.workflow.ChatWorkflowUtil;
import org.cote.accountmanager.olio.llm.workflow.StepDescriptor;
import org.cote.accountmanager.olio.llm.workflow.WorkflowEngine;
import org.cote.accountmanager.olio.llm.workflow.WorkflowException;
import org.cote.accountmanager.olio.llm.workflow.WorkflowStepRegistry;
import org.cote.accountmanager.record.BaseRecord;
import org.cote.accountmanager.schema.FieldNames;
import org.cote.accountmanager.util.JSONUtil;
import org.cote.service.util.ServiceUtil;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import jakarta.annotation.security.DeclareRoles;
import jakarta.annotation.security.RolesAllowed;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

/// Chat workflows (ChatWorkflowDesign §5). Transport only: every operation is ChatWorkflowUtil / WorkflowEngine in
/// Objects7, run AS THE CALLER through AccessPoint. List, read and delete use the generic /rest/model routes
/// (olio.llm.workflow); create, copy and save come here so the workflow is validated and its status recorded.
///
/// The per-session routes live under /chat/workflow/session/{chatRequestObjectId} rather than the design's
/// /chat/{oid}/workflow: ChatService owns the /chat root and JAX-RS picks one root resource per request, so a second
/// class cannot add children under /chat/{oid} (recorded in the design §10).
@DeclareRoles({"admin","user"})
@Path("/chat/workflow")
public class ChatWorkflowService {
	private static final Logger logger = LogManager.getLogger(ChatWorkflowService.class);
	private static final ObjectMapper MAPPER = new ObjectMapper();

	private static Response error(int status, String message) {
		return Response.status(status).entity(JSONUtil.exportObject(Map.of("error", String.valueOf(message)))).build();
	}

	/// Plain Jackson, not JSONUtil.exportObject: that mapper is NON_EMPTY and would drop an empty errors list.
	private static Response ok(Object body) {
		try {
			return Response.status(200).entity(MAPPER.writeValueAsString(body)).build();
		}
		catch (Exception e) {
			return error(500, "Could not serialize the response: " + e.getMessage());
		}
	}

	private static JsonNode body(String json) {
		try {
			JsonNode n = MAPPER.readTree(json == null || json.isBlank() ? "{}" : json);
			return n != null && n.isObject() ? n : null;
		}
		catch (Exception e) {
			return null;
		}
	}

	private static String text(JsonNode n, String f) {
		return n != null && n.has(f) && !n.get(f).isNull() ? n.get(f).asText() : null;
	}

	/// The step catalog: every registered step type with its phases, params (form field descriptors), slots and flags.
	@RolesAllowed({"admin","user"})
	@GET
	@Path("/steps")
	@Produces(MediaType.APPLICATION_JSON)
	public Response getSteps(@Context HttpServletRequest request) {
		List<Map<String, Object>> out = new ArrayList<>();
		for (StepDescriptor d : WorkflowStepRegistry.catalog()) out.add(d.toMap());
		Map<String, Object> m = new LinkedHashMap<>();
		m.put("phases", WorkflowEngine.PHASES);
		m.put("steps", out);
		m.put("userPath", ChatWorkflowUtil.USER_WORKFLOW_PATH);
		m.put("libraryPath", org.cote.accountmanager.olio.llm.ChatLibraryUtil.LIBRARY_PATH_WORKFLOW);
		return ok(m);
	}

	/// Body: an olio.llm.workflow JSON. Returns {valid, errors}; references are checked as the caller.
	@RolesAllowed({"admin","user"})
	@POST
	@Path("/validate")
	@Produces(MediaType.APPLICATION_JSON) @Consumes(MediaType.APPLICATION_JSON)
	public Response validate(String json, @Context HttpServletRequest request) {
		BaseRecord user = ServiceUtil.getPrincipalUser(request);
		BaseRecord wf = ChatWorkflowUtil.importWorkflow(json);
		if (wf == null) return error(400, "Body is not an olio.llm.workflow");
		List<String> errors = WorkflowEngine.validate(user, wf);
		Map<String, Object> m = new LinkedHashMap<>();
		m.put("valid", errors.isEmpty());
		m.put("errors", errors);
		return ok(m);
	}

	/// Body: {name, groupPath?, workflow?} — workflow is an olio.llm.workflow JSON template (steps / edges); without one
	/// the shipped standard definition is the starting point. groupPath defaults to ~/Chat/Workflows; a ~/ path is
	/// created as the caller, any other must exist and be writable by the caller.
	@RolesAllowed({"admin","user"})
	@POST
	@Path("/create")
	@Produces(MediaType.APPLICATION_JSON) @Consumes(MediaType.APPLICATION_JSON)
	public Response create(String json, @Context HttpServletRequest request) {
		BaseRecord user = ServiceUtil.getPrincipalUser(request);
		JsonNode b = body(json);
		if (b == null || text(b, "name") == null || text(b, "name").isBlank()) return error(400, "name is required");
		try {
			BaseRecord tpl = b.has("workflow") && b.get("workflow").isObject()
				? ChatWorkflowUtil.importWorkflow(b.get("workflow").toString())
				: ChatWorkflowUtil.loadResourceWorkflow(ChatWorkflowUtil.STANDARD);
			BaseRecord wf = ChatWorkflowUtil.createWorkflow(user, tpl, text(b, "name").trim(), text(b, "groupPath"));
			return Response.status(200).entity(wf.toFullString()).build();
		}
		catch (WorkflowException e) {
			return error(e.getStatus(), e.getMessage());
		}
	}

	/// Body: {sourceObjectId, name?, groupPath?} — copy any workflow the caller can read (library "copy from library").
	@RolesAllowed({"admin","user"})
	@POST
	@Path("/copy")
	@Produces(MediaType.APPLICATION_JSON) @Consumes(MediaType.APPLICATION_JSON)
	public Response copy(String json, @Context HttpServletRequest request) {
		BaseRecord user = ServiceUtil.getPrincipalUser(request);
		JsonNode b = body(json);
		if (b == null || text(b, "sourceObjectId") == null) return error(400, "sourceObjectId is required");
		try {
			BaseRecord wf = ChatWorkflowUtil.copyWorkflow(user, text(b, "sourceObjectId"), text(b, "name"), text(b, "groupPath"));
			return Response.status(200).entity(wf.toFullString()).build();
		}
		catch (WorkflowException e) {
			return error(e.getStatus(), e.getMessage());
		}
	}

	/// Save an edited workflow (name, description, steps, edges). Returns {objectId, graphVersion, workflowStatus, errors}.
	@RolesAllowed({"admin","user"})
	@PUT
	@Path("/{objectId:[A-Fa-f0-9\\-]+}")
	@Produces(MediaType.APPLICATION_JSON) @Consumes(MediaType.APPLICATION_JSON)
	public Response update(@PathParam("objectId") String objectId, String json, @Context HttpServletRequest request) {
		BaseRecord user = ServiceUtil.getPrincipalUser(request);
		BaseRecord wf = ChatWorkflowUtil.importWorkflow(json);
		if (wf == null) return error(400, "Body is not an olio.llm.workflow");
		try {
			return ok(ChatWorkflowUtil.updateWorkflow(user, objectId, wf));
		}
		catch (WorkflowException e) {
			return error(e.getStatus(), e.getMessage());
		}
	}

	/// What the caller may do with the workflow: {objectId, canUpdate, library}. 404 when it is not readable.
	@RolesAllowed({"admin","user"})
	@GET
	@Path("/{objectId:[A-Fa-f0-9\\-]+}/access")
	@Produces(MediaType.APPLICATION_JSON)
	public Response access(@PathParam("objectId") String objectId, @Context HttpServletRequest request) {
		BaseRecord user = ServiceUtil.getPrincipalUser(request);
		try {
			return ok(ChatWorkflowUtil.access(user, objectId));
		}
		catch (WorkflowException e) {
			return error(e.getStatus(), e.getMessage());
		}
	}

	/// Body: {chatRequestObjectId, message} — PRE only against that session; nothing persisted, no generation.
	@RolesAllowed({"admin","user"})
	@POST
	@Path("/{objectId:[A-Fa-f0-9\\-]+}/dryrun")
	@Produces(MediaType.APPLICATION_JSON) @Consumes(MediaType.APPLICATION_JSON)
	public Response dryRun(@PathParam("objectId") String objectId, String json, @Context HttpServletRequest request) {
		BaseRecord user = ServiceUtil.getPrincipalUser(request);
		JsonNode b = body(json);
		if (b == null || text(b, "chatRequestObjectId") == null) return error(400, "chatRequestObjectId is required");
		String message = text(b, "message");
		try {
			return ok(ChatWorkflowUtil.dryRun(user, objectId, text(b, "chatRequestObjectId"), message != null ? message : ""));
		}
		catch (WorkflowException e) {
			return error(e.getStatus(), e.getMessage());
		}
	}

	/// The session's workflow: override, chatConfig default, what it resolves to, and the instance (state, lastTrace).
	@RolesAllowed({"admin","user"})
	@GET
	@Path("/session/{chatRequestObjectId:[A-Fa-f0-9\\-]+}")
	@Produces(MediaType.APPLICATION_JSON)
	public Response getSession(@PathParam("chatRequestObjectId") String oid, @Context HttpServletRequest request) {
		BaseRecord user = ServiceUtil.getPrincipalUser(request);
		try {
			return ok(ChatWorkflowUtil.sessionInfo(user, oid));
		}
		catch (WorkflowException e) {
			return error(e.getStatus(), e.getMessage());
		}
	}

	/// Body: {workflowObjectId} (null / absent clears the override).
	@RolesAllowed({"admin","user"})
	@PUT
	@Path("/session/{chatRequestObjectId:[A-Fa-f0-9\\-]+}")
	@Produces(MediaType.APPLICATION_JSON) @Consumes(MediaType.APPLICATION_JSON)
	public Response setSession(@PathParam("chatRequestObjectId") String oid, String json, @Context HttpServletRequest request) {
		BaseRecord user = ServiceUtil.getPrincipalUser(request);
		JsonNode b = body(json);
		if (b == null) return error(400, "Body must be a JSON object");
		try {
			ChatWorkflowUtil.setSessionWorkflow(user, oid, text(b, "workflowObjectId"));
			return ok(ChatWorkflowUtil.sessionInfo(user, oid));
		}
		catch (WorkflowException e) {
			return error(e.getStatus(), e.getMessage());
		}
	}

	/// Clear the session's step state (cadence markers).
	@RolesAllowed({"admin","user"})
	@POST
	@Path("/session/{chatRequestObjectId:[A-Fa-f0-9\\-]+}/reset")
	@Produces(MediaType.APPLICATION_JSON)
	public Response reset(@PathParam("chatRequestObjectId") String oid, @Context HttpServletRequest request) {
		BaseRecord user = ServiceUtil.getPrincipalUser(request);
		boolean done = ChatWorkflowUtil.resetInstance(user, oid);
		if (!done) logger.warn("Workflow reset refused or no instance for " + oid);
		return done ? ok(Map.of("reset", true, FieldNames.FIELD_OBJECT_ID, oid)) : error(404, "No workflow state for this session, or not permitted");
	}

	/// The session's interaction history (W2 item 13): episodes in segment order with claims, outcomes, "N replies ago"
	/// and linked memories, plus the derived relationship. Read-only, as the caller.
	@RolesAllowed({"admin","user"})
	@GET
	@Path("/session/{chatRequestObjectId:[A-Fa-f0-9\\-]+}/interactions")
	@Produces(MediaType.APPLICATION_JSON)
	public Response interactions(@PathParam("chatRequestObjectId") String oid, @Context HttpServletRequest request) {
		BaseRecord user = ServiceUtil.getPrincipalUser(request);
		Map<String, Object> h = org.cote.accountmanager.olio.llm.ChatTimelineUtil.history(user, oid);
		return h != null ? ok(h) : error(404, "Chat session not found: " + oid);
	}
}
