
package org.cote.rest.services;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.cote.accountmanager.analysis.FaceAnalysis;
import org.cote.accountmanager.analysis.FaceRequest;
import org.cote.accountmanager.analysis.FaceResponse;
import org.cote.accountmanager.io.SystemTaskAgent;
import org.cote.accountmanager.record.BaseRecord;
import org.cote.accountmanager.util.JSONUtil;
import org.cote.accountmanager.util.ServerConfigUtil;

import jakarta.annotation.security.DeclareRoles;
import jakarta.annotation.security.RolesAllowed;
import jakarta.servlet.ServletContext;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.SecurityContext;

@DeclareRoles({"admin","user"})
@Path("/face")
public class FaceService {

	@Context
	ServletContext context;
	
	@Context
	SecurityContext securityCtx;
	
	private static final Logger logger = LogManager.getLogger(FaceService.class);

	@RolesAllowed({"admin","user"})
	@GET
	@Path("/")
	@Produces(MediaType.APPLICATION_JSON) @Consumes(MediaType.APPLICATION_JSON)
	public Response analyzeFace(@Context HttpServletRequest request){

		return Response.status(200).entity("Ping").build();
	}	

	@RolesAllowed({"admin","user"})
	@POST
	@Path("/analyze")
	@Produces(MediaType.APPLICATION_JSON) @Consumes(MediaType.APPLICATION_JSON)
	public Response analyzeFace(String json, @Context HttpServletRequest request){
		// logger.info("Received face request");
		/// No record to resolve (the role check is the authorization): the face switch comes first, before the
		/// direct call and before a deferred task is queued.
		ServerConfigUtil.requireEnabled(ServerConfigUtil.SERVER_FACE);
		FaceRequest req = JSONUtil.importObject(json, FaceRequest.class);
		FaceResponse fr = null;
		boolean defer = Boolean.parseBoolean(context.getInitParameter("task.defer.remote"));
		if (defer) {
			BaseRecord task = FaceAnalysis.createTaskRequest(req);
			BaseRecord rtask = SystemTaskAgent.executeTask(task);
			if (rtask != null) {
				String resp = rtask.get("taskModelData");
				if (resp != null) {
					fr = JSONUtil.importObject(resp, FaceResponse.class);
				} else {
					logger.error("Task response was null");
				}
			}
		}
		else {
			fr = FaceAnalysis.postFaceRequest(req, ServerConfigUtil.getServerUrl(ServerConfigUtil.SERVER_FACE, context.getInitParameter("face.server")), "analyze");
		}
		return Response.status((fr != null ? 200 : 404)).entity(fr != null ? JSONUtil.exportObject(fr) : null).build();
	}

	

	
	
}



