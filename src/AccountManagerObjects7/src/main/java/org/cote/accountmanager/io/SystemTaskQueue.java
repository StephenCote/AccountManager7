package org.cote.accountmanager.io;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.cote.accountmanager.olio.OlioTaskAgent;
import org.cote.accountmanager.olio.schema.OlioModelNames;
import org.cote.accountmanager.record.BaseRecord;
import org.cote.accountmanager.record.LooseRecord;
import org.cote.accountmanager.record.RecordDeserializerConfig;
import org.cote.accountmanager.record.RecordSerializerConfig;
import org.cote.accountmanager.schema.type.SystemTaskEnumType;
import org.cote.accountmanager.thread.Threaded;
import org.cote.accountmanager.util.ClientUtil;
import org.cote.accountmanager.util.JSONUtil;
import org.cote.accountmanager.util.ServerConfigUtil;
import org.cote.accountmanager.util.SystemTaskUtil;
import org.cote.accountmanager.record.RecordFactory;
import org.cote.accountmanager.schema.ModelNames;
import org.cote.accountmanager.schema.type.ResponseEnumType;

import jakarta.ws.rs.client.Entity;
import jakarta.ws.rs.client.Invocation.Builder;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

public class SystemTaskQueue extends Threaded {
	public static final Logger logger = LogManager.getLogger(SystemTaskQueue.class);
	private int threadDelay = 5000;
	private String serverUrl = null;
	private String authorizationToken = null;
	private boolean remotePoll = false;
	private boolean localPoll = false;
	private int failureCount = 0;
	private int maxFailureCount = 10;
	private int maxFailureDelay = 30000;
	
	private final Map<String, List<BaseRecord>> createQueue = new ConcurrentHashMap<>();
	private final Map<String, List<BaseRecord>> updateQueue = new ConcurrentHashMap<>();
	
	public SystemTaskQueue(){
		this.setThreadDelay(threadDelay);
	}


	
	public String getServerUrl() {
		return serverUrl;
	}



	public void setServerUrl(String serverUrl) {
		this.serverUrl = serverUrl;
	}



	public String getAuthorizationToken() {
		return authorizationToken;
	}

	public void setAuthorizationToken(String authorizationToken) {
		this.authorizationToken = authorizationToken;
	}

	public boolean isLocalPoll() {
		return localPoll;
	}

	public void setLocalPoll(boolean localPoll) {
		this.localPoll = localPoll;
	}

	public boolean isRemotePoll() {
		return remotePoll;
	}

	public void setRemotePoll(boolean remotePoll) {
		this.remotePoll = remotePoll;
	}



	@Override
	public void execute(){
		

		if(failureCount == 0 && getThreadDelay() == maxFailureDelay) {
			setThreadDelay(threadDelay);
			logger.warn("Existing failure delay");
		}
		List<BaseRecord> tasks = new ArrayList<>();
		List<BaseRecord> rtasks = new ArrayList<>();
		/// Get the tasks from the remote server
		if(remotePoll) {
			// logger.info("Polling remote server:" + serverUrl);
			if(serverUrl == null) {
				logger.warn("Null server");
			}
			
			Builder bld = ClientUtil.getRequestBuilder(ClientUtil.getResource(serverUrl + "/rest/task/activate")).accept(MediaType.APPLICATION_JSON);
			if(authorizationToken != null) {
				bld.header("Authorization", "Bearer " + new String(authorizationToken));
			}
			Response response = bld.get();

			String json = null;
			if(response != null) {
				if(response.getStatus() == 200){
					json = response.readEntity(String.class);
					tasks = JSONUtil.getList(json, LooseRecord.class, RecordDeserializerConfig.getUnfilteredModule());
				}
				else {
					logger.warn("Received response: " + response.getStatus());
					logger.warn(response.readEntity(String.class));
					failureCount++;
				}
			}
			else {
				logger.warn("Null response");
			}
		}
		else if(localPoll){
			// logger.info("Processing local queue");
			tasks = SystemTaskUtil.activateTasks();
		}
		
		if(tasks.size() > 0) {
			logger.info("Processing " + tasks.size() + " tasks");
			for(BaseRecord task : tasks) {
				/// Per-task deployment service gate, evaluated against THIS worker's switches (the deployment
				/// that would make the outbound call). A refused task is completed with an INVALID response —
				/// locally via completeTasks, or returned to the remote as an rtask — never left active.
				/// A remotely-polled task skips tier 2 (its ids are the origin's); see refusedService(task, remoteTask).
				String refusedService = refusedService(task, remotePoll);
				if(refusedService != null) {
					logger.warn("[SERVICE-GATE] task " + task.get("id") + " refused: " + refusedService + " is turned off (the deployment switch, or for llm the connection of the task chatConfig)");
					BaseRecord resp = refusedResponse(task);
					if(localPoll) {
						SystemTaskUtil.completeTasks(resp);
					}
					else if(remotePoll && resp != null) {
						rtasks.add(resp);
					}
					continue;
				}
				if(OlioModelNames.MODEL_OPENAI_REQUEST.equals(task.get("taskModelType"))) {
					BaseRecord resp = OlioTaskAgent.evaluateTaskResponse(task);
					if(localPoll) {
						SystemTaskUtil.completeTasks(resp);
					}
					else if(remotePoll && resp != null) {
						rtasks.add(resp);
					}
				}
				else if(SystemTaskEnumType.SD_AUTO1111.toString().equals(task.get("type"))) {
					BaseRecord resp = OlioTaskAgent.evaluateTaskResponse(task);
					if(localPoll) {
						SystemTaskUtil.completeTasks(resp);
					}
					else if(remotePoll && resp != null) {
						rtasks.add(resp);
					}
				}
				else {
					BaseRecord resp = SystemTaskAgent.evaluateTaskResponse(task);
					if(localPoll) {
						SystemTaskUtil.completeTasks(resp);
					}
					else if(remotePoll && resp != null) {
						rtasks.add(resp);
					}
				}
			}
		}
		if(rtasks.size() > 0) {
			logger.info("Returning " + rtasks.size() + " responses");
			Builder bld = ClientUtil.getRequestBuilder(ClientUtil.getResource(serverUrl + "/rest/task/complete")).accept(MediaType.APPLICATION_JSON);
			if(authorizationToken != null) {
				bld.header("Authorization", "Bearer " + new String(authorizationToken));
			}
			String ser = JSONUtil.exportObject(rtasks, RecordSerializerConfig.getUnfilteredModule());
			Response response = bld.post(Entity.text(ser));
			if(response.getStatus() != 200) {
				logger.warn("Received status " + response.getStatus());
			}
		}
		if(failureCount >= maxFailureCount) {
			logger.warn("Entering failure delay");
			setThreadDelay(maxFailureDelay);
			failureCount = 0;
		}
	}

	/// Deployment services a task needs: CHAT (or any openai request payload) -> llm; SD_AUTO1111 / SD_SWARM -> sd;
	/// PYTHON_FACE -> face. Unknown task types need nothing.
	public static String[] servicesForTask(BaseRecord task) {
		if(task == null) {
			return new String[0];
		}
		if(OlioModelNames.MODEL_OPENAI_REQUEST.equals(task.get("taskModelType"))) {
			return new String[] {ServerConfigUtil.SERVER_LLM};
		}
		SystemTaskEnumType type = null;
		try {
			type = task.getEnum("type");
		}
		catch(Exception e) {
			type = null;
		}
		if(type == null) {
			return new String[0];
		}
		switch(type) {
			case CHAT:
				return new String[] {ServerConfigUtil.SERVER_LLM};
			case SD_AUTO1111:
			case SD_SWARM:
				return new String[] {ServerConfigUtil.SERVER_SD};
			case PYTHON_FACE:
				return new String[] {ServerConfigUtil.SERVER_FACE};
			default:
				return new String[0];
		}
	}

	/// First required service that is switched off for this deployment, or null when the task may run.
	/// llm is checked on BOTH tiers: the /System llm switch, then the `enabled` flag on the connection of the
	/// chatConfig the task carries in `data` (OlioTaskAgent builds its Chat from exactly that record). A task with
	/// no chatConfig, or whose chatConfig has no connection, is refused. The worker has no request principal (the
	/// Chat it would build is `new Chat(null, config, null)`), so the connection flag is read with the internal
	/// search; nothing but the flag and the name reaches the log.
	///
	/// remoteTask (F5, 2026-12-25): a task fetched from a REMOTE server (remotePoll) skips tier 2. Its chatConfig
	/// and connection ids belong to the ORIGIN's database, not this one, so reading them here would check an
	/// unrelated local row (or nothing); the origin already enforced tier 2 when it admitted the request, before
	/// it pended the task. Tier 1 (this worker's own deployment switch) is still checked. A LOCAL task's tier 2
	/// is read pinned to the chatConfig's organizationId / objectId (ChatUtil.requireTaskLlmConnectionEnabled).
	public static String refusedService(BaseRecord task, boolean remoteTask) {
		for(String s : servicesForTask(task)) {
			if(!ServerConfigUtil.isEnabled(s)) {
				return s;
			}
			if(ServerConfigUtil.SERVER_LLM.equals(s) && !remoteTask) {
				BaseRecord cfg = null;
				try {
					Object d = (task.hasField("data") ? task.get("data") : null);
					cfg = (d instanceof BaseRecord ? (BaseRecord) d : null);
				}
				catch(Exception e) {
					cfg = null;
				}
				try {
					org.cote.accountmanager.olio.llm.ChatUtil.requireTaskLlmConnectionEnabled(cfg);
				}
				catch(org.cote.accountmanager.exceptions.ServiceDisabledException e) {
					logger.warn("[SERVICE-GATE] task " + task.get("id") + " llm connection tier: " + e.getMessage());
					return s;
				}
			}
		}
		return null;
	}

	/// A LOCAL task (both tiers). See refusedService(task, remoteTask).
	public static String refusedService(BaseRecord task) {
		return refusedService(task, false);
	}

	/// An INVALID task response carrying the task id and type, used to complete a refused task.
	public static BaseRecord refusedResponse(BaseRecord task) {
		BaseRecord tr = null;
		try {
			tr = RecordFactory.newInstance(ModelNames.MODEL_TASK_RESPONSE);
			tr.setValue("id", task.get("id"));
			tr.setValue("type", task.get("type"));
			tr.setValue("responseType", ResponseEnumType.INVALID);
		}
		catch(Exception e) {
			logger.error("Failed to build a refused task response: " + e.getMessage());
		}
		return tr;
	}

	
	
}
