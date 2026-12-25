package org.cote.accountmanager.olio.picturebook;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.cote.accountmanager.client.AccessPoint;
import org.cote.accountmanager.exceptions.FieldException;
import org.cote.accountmanager.exceptions.ModelNotFoundException;
import org.cote.accountmanager.exceptions.ValueException;
import org.cote.accountmanager.io.IOSystem;
import org.cote.accountmanager.io.Query;
import org.cote.accountmanager.io.QueryUtil;
import org.cote.accountmanager.objects.generated.PolicyResponseType;
import org.cote.accountmanager.olio.OlioContext;
import org.cote.accountmanager.olio.illustration.DeploymentModelDefaults;
import org.cote.accountmanager.olio.illustration.ModelInventory;
import org.cote.accountmanager.olio.illustration.ModelResolver;
import org.cote.accountmanager.olio.illustration.ModelTaskKeys;
import org.cote.accountmanager.olio.illustration.QaReport;
import org.cote.accountmanager.olio.illustration.RenderEstimate;
import org.cote.accountmanager.olio.illustration.RenderPlan;
import org.cote.accountmanager.olio.illustration.RendererCapabilities;
import org.cote.accountmanager.olio.illustration.SwarmModelInventory;
import org.cote.accountmanager.olio.NarrativeUtil;
import org.cote.accountmanager.olio.llm.SummarizeProgress;
import org.cote.accountmanager.olio.schema.OlioFieldNames;
import org.cote.accountmanager.olio.llm.ChatUtil;
import org.cote.accountmanager.olio.schema.OlioModelNames;
import org.cote.accountmanager.olio.sd.PbCalibrationUtil;
import org.cote.accountmanager.olio.sd.SDAPIEnumType;
import org.cote.accountmanager.olio.sd.SDUtil;
import org.cote.accountmanager.record.BaseRecord;
import org.cote.accountmanager.record.RecordFactory;
import org.cote.accountmanager.schema.FieldNames;
import org.cote.accountmanager.schema.ModelNames;
import org.cote.accountmanager.schema.type.ComparatorEnumType;
import org.cote.accountmanager.schema.type.OrderEnumType;
import org.cote.accountmanager.schema.type.PbArtifactTypeEnumType;
import org.cote.accountmanager.schema.type.PbBookTypeEnumType;
import org.cote.accountmanager.schema.type.PbCompositionPurposeEnumType;
import org.cote.accountmanager.schema.type.PbModelTaskEnumType;
import org.cote.accountmanager.schema.type.PbNodeStatusEnumType;
import org.cote.accountmanager.schema.type.PbNodeTypeEnumType;
import org.cote.accountmanager.util.ServerConfigUtil;
import org.cote.accountmanager.schema.type.PbPageFormatEnumType;
import org.cote.accountmanager.schema.type.PbProposalStatusEnumType;
import org.cote.accountmanager.schema.type.PbQualityPresetEnumType;
import org.cote.accountmanager.schema.type.PbReviewStatusEnumType;
import org.cote.accountmanager.schema.type.PbRunStatusEnumType;
import org.cote.accountmanager.schema.type.PbStyleScopeEnumType;
import org.cote.accountmanager.schema.type.PolicyResponseEnumType;
import org.cote.accountmanager.util.JSONUtil;

/**
 * The one resolution layer phase 4's REST endpoints delegate to - the PictureBook equivalent of
 * {@code ISO42001ServiceFacade}, and the reason Service7 gains no authorization logic.
 * <p>
 * <b>Every entry point here starts from a book objectId and reads that book with
 * {@code AccessPoint.find}.</b> That is not a convenience, it is the KI-67 disposition made structural.
 * {@code AccessPoint.find} runs {@code canRead} on the record it returns ({@code AccessPoint.java:511-517}),
 * so a book objectId the caller may not read resolves to null and the request 404s before any list runs.
 * Every subsequent list is then reached from that authorized root and constrained by the book's own
 * workflow - never by a caller-supplied {@code groupId} or {@code organizationId}, and never through the
 * generic {@code /rest/model/search} over an {@code olio.pb.*} model. §5.6b's root-reference principle:
 * authorize the root by identity, then read inside its compartment.
 * <p>
 * This is also why nothing here post-filters a result set. {@code AccessPoint.list} authorizes the records
 * its query is <b>constrained by</b> ({@code authorizeQuery} -> {@code evaluateQueryToReadPolicyResponses},
 * {@code PolicyUtil.java:266-297}), so a list constrained inside an authorized book's compartment is already
 * authorized. KI-67's measurement was of a query constrained only by {@code organizationId} - a query-shape
 * problem, which this class avoids by construction.
 * <p>
 * <b>Cross-book addressing is refused, not merely unauthorized.</b> A node/artifact objectId that belongs
 * to a different book than the one in the path is a 404 even when the caller can read both, so a client
 * cannot use one book's grant to address another's graph.
 * <p>
 * <b>Returns DTO maps, not records.</b> This is the "DTO seam" half of phase 4: the wire shape is a small
 * map of primitives and nested maps, assembled here, so that adding a field to a model does not silently
 * widen the API and Service7 never has to know a projection. Mirrors
 * {@code PictureBookUtil.listScenes}/{@code listCharacters}, which already return
 * {@code List<Map<String, Object>>}.
 * <p>
 * <b>One bookless entry point: {@link #listModelsForTask}.</b> The illustration models-by-task read
 * (V3 §16/§27, P2-2) has no book: its root is the <i>optional</i> style, authorized by identity through
 * {@code AccessPoint.find} exactly as a book is, and with no style it reads only deployment config and the
 * SD server's inventory. It reads no book and writes nothing, so the root-reference principle is kept in
 * the only form it can take here.
 */
public class PbServiceFacade {
	public static final Logger logger = LogManager.getLogger(PbServiceFacade.class);

	private PbServiceFacade() {
		/// static utility
	}

	// ─────────────────────────────── bridge: PB1 group → PB2 book ───────────────────────────────

	/**
	 * Resolve a PB1 book group (auth.group) objectId to the corresponding olio.pb.book objectId.
	 * Returns {pb2BookObjectId, slug, bookName}, or 404 when no PB2 book has been created for the group.
	 */
	public static Map<String, Object> bookInfo(BaseRecord user, String bookGroupObjectId) {
		if(user == null) throw new PictureBookException(401, "No authenticated principal");
		if(bookGroupObjectId == null || bookGroupObjectId.trim().isEmpty())
			throw new PictureBookException(400, "A book group objectId is required");
		long orgId = orgOf(user);
		BaseRecord group = IOSystem.getActiveContext().getAccessPoint()
			.findByObjectId(user, ModelNames.MODEL_GROUP, bookGroupObjectId);
		if(group == null) throw new PictureBookException(404, "Book group not found");
		String groupName = group.get(FieldNames.FIELD_NAME);
		String slug = PbPipelineUtil.deriveSlug(groupName);
		if(slug == null)
			throw new PictureBookException(404, "Could not derive a PB2 slug from group name '" + groupName + "'");
		BaseRecord book = PbBookUtil.findBookBySlug(user, slug, orgId);
		if(book == null)
			throw new PictureBookException(404, "No PB2 workflow book found for '" + groupName + "'");
		Map<String, Object> out = new LinkedHashMap<>();
		out.put("pb2BookObjectId", book.get(FieldNames.FIELD_OBJECT_ID));
		out.put("slug", book.get(OlioFieldNames.FIELD_PB_SLUG));
		out.put("bookName", groupName);
		return out;
	}

	// ─────────────────────────────── illustration: models by task (V3 §16/§27) ───────────────────────────────

	/**
	 * The installed checkpoints the SD server reports, each with its renderer family and whether it can
	 * serve {@code task}, plus what {@code ModelResolver} would pick for that task today — through the
	 * optional style's {@code taskModels}/{@code sdConfig} (steps 2–3) and the boot-pinned deployment
	 * defaults (step 4). There is no override step here: a per-request override is the render call's,
	 * and this read reports the policy underneath it.
	 * <p>
	 * {@code sdApiType} and {@code sdServer} are the deployment's values, passed in by the caller
	 * (Service7 reads them from its init-params and {@code ServerConfigUtil}); nothing here reads
	 * process-global state. The inventory is a per-server snapshot with a TTL
	 * ({@code SwarmModelInventory.TTL_MS}); a failed read is reported as {@code inventory.error} and
	 * {@code resolution.reason = INVENTORY_UNAVAILABLE}, never as "nothing installed". The wire shape
	 * omits the SD server URL on purpose (§6.C 152 f) - as a field and inside any error text; the URL
	 * and the raw API-type init-param are logged, not returned.
	 *
	 * @throws PictureBookException 401 no principal; 400 unknown task; 404 the style does not exist or the
	 *         caller may not read it; 500 the SD server is not configured or its API type is not recognised.
	 */
	public static Map<String, Object> listModelsForTask(BaseRecord user, String task, String sdApiType, String sdServer, String styleObjectId) {
		if(user == null) throw new PictureBookException(401, "No authenticated principal");
		PbModelTaskEnumType taskType = ModelTaskKeys.task(task);
		if(taskType == PbModelTaskEnumType.UNKNOWN) {
			throw new PictureBookException(400, "Unknown model task '" + task + "'");
		}
		if(sdServer == null || sdServer.isBlank()) {
			throw new PictureBookException(500, "SD server is not configured");
		}
		SDAPIEnumType apiType;
		try {
			apiType = SDAPIEnumType.valueOf(sdApiType == null ? "" : sdApiType.trim().toUpperCase());
		}
		catch(IllegalArgumentException e) {
			logger.error("SD server API type '" + sdApiType + "' is not recognised");
			throw new PictureBookException(500, "SD server API type is not recognised");
		}

		ModelResolver.Request.Builder req = ModelResolver.Request.builder(taskType);
		if(styleObjectId != null && !styleObjectId.isBlank()) {
			BaseRecord style = PbStyleUtil.readStyle(user, styleObjectId, orgOf(user));
			if(style == null) throw new PictureBookException(404, "Style not found");
			req.taskModels(ModelTaskKeys.parseTaskModels(style.get(OlioFieldNames.FIELD_PB_TASK_MODELS)));
			BaseRecord cfg = PbStyleUtil.readSdConfigModels(user, style);
			if(cfg != null) {
				req.styleModel(cfg.get(OlioFieldNames.FIELD_SD_MODEL));
				req.styleFlux2Model(cfg.get(OlioFieldNames.FIELD_SD_FLUX2_MODEL));
			}
		}
		DeploymentModelDefaults.Defaults defaults = DeploymentModelDefaults.current();
		req.deploymentModel(defaults.getModel()).deploymentFlux2Model(defaults.getFlux2Model());

		/// After the 400 task / style 404 checks, before the SwarmUI inventory request.
		requireService(ServerConfigUtil.SERVER_SD);
		ModelInventory inventory = SwarmModelInventory.forServer(apiType, sdServer);
		ModelResolver.Resolution resolution = ModelResolver.resolve(req.build(), inventory);

		Map<String, Object> out = new LinkedHashMap<>();
		out.put("task", ModelTaskKeys.key(taskType));
		Map<String, Object> inv = new LinkedHashMap<>();
		inv.put("fetchedAt", inventory.fetchedAt());
		inv.put("error", inventory.error());
		inv.put("count", inventory.installedModels().size());
		out.put("inventory", inv);
		Map<String, Object> dep = new LinkedHashMap<>();
		dep.put("model", defaults.getModel());
		dep.put("flux2Model", defaults.getFlux2Model());
		out.put("deploymentDefault", dep);
		out.put("resolution", resolutionDto(resolution));
		List<Map<String, Object>> models = new ArrayList<>();
		for(String name : inventory.installedModels()) {
			RendererCapabilities rc = RendererCapabilities.forModel(name);
			ModelResolver.Reason reason = ModelResolver.supportsTask(rc, taskType, false);
			Map<String, Object> m = new LinkedHashMap<>();
			m.put("listedName", name);
			m.put("family", rc != null ? rc.getPattern() : null);
			m.put("enabled", rc != null && rc.isEnabled());
			m.put("supportedForTask", reason == ModelResolver.Reason.OK);
			m.put("reason", reason.name());
			models.add(m);
		}
		out.put("models", models);
		return out;
	}

	private static Map<String, Object> resolutionDto(ModelResolver.Resolution r) {
		Map<String, Object> out = new LinkedHashMap<>();
		out.put("model", r.getModel());
		out.put("family", r.getFamily());
		out.put("step", r.getStep() != null ? r.getStep().name() : null);
		out.put("reason", r.getReason().name());
		out.put("degraded", r.isDegraded());
		out.put("degradationCode", r.getDegradationCode());
		out.put("degradationText", r.getDegradationText());
		out.put("inventoryFetchedAt", r.getInventoryFetchedAt());
		out.put("inventoryError", r.getInventoryError());
		List<Map<String, Object>> cands = new ArrayList<>();
		for(ModelResolver.Candidate c : r.getCandidates()) {
			Map<String, Object> cm = new LinkedHashMap<>();
			cm.put("step", c.getStep().name());
			cm.put("requested", c.getRequested());
			cm.put("listedName", c.getListedName());
			cm.put("family", c.getFamily());
			cm.put("reason", c.getReason().name());
			cands.add(cm);
		}
		out.put("candidates", cands);
		return out;
	}

	// ─────────────────────────────── the authorized root ───────────────────────────────

	/**
	 * The book, read by objectId through {@code AccessPoint.find}, or a 404.
	 * <p>
	 * Absent and PBAC-denied collapse to the same 404 deliberately - the convention
	 * {@code PictureBookUtil.findBookGroup} already uses - so the response discloses nothing about books
	 * the caller may not see.
	 */
	private static BaseRecord requireBook(BaseRecord user, String bookObjectId) {
		if(user == null) {
			throw new PictureBookException(401, "No authenticated principal");
		}
		if(bookObjectId == null || bookObjectId.trim().length() == 0) {
			throw new PictureBookException(400, "A book objectId is required");
		}
		long orgId = orgOf(user);
		BaseRecord book = PbBookUtil.readBook(user, bookObjectId, orgId);
		if(book == null) {
			throw new PictureBookException(404, "Book not found");
		}
		return book;
	}

	/**
	 * {@code canUpdate} on an already-read book, or a 403 - the gate every write-producing action must
	 * pass <b>before</b> any SD/LLM work or privileged write is reached, so a denial costs nothing and
	 * generates nothing (the v1 {@code authorizeSceneAccess(WRITE)} invariant). Reading the book, the
	 * workflow and the node proves only that the caller may <i>see</i> them.
	 */
	private static void requireBookUpdate(BaseRecord user, BaseRecord book, String what) {
		/// Evaluated on the authorizing view (no linkage FKs): the question is Update on THIS book row, never on
		/// the series row or the manuscript the chapter points at (PbBookUtil.authorizingView; §6.A).
		PolicyResponseType prr = IOSystem.getActiveContext().getAuthorizationUtil().canUpdate(user, user, PbBookUtil.authorizingView(book));
		if(prr == null || prr.getType() != PolicyResponseEnumType.PERMIT) {
			throw new PictureBookException(403, "Not authorized to " + what + " in this book");
		}
	}

	/** The book's workflow, or a 404 - a book with no workflow has never been generated. */
	private static BaseRecord requireWorkflow(BaseRecord user, BaseRecord book) {
		BaseRecord workflow = PbGraphUtil.findWorkflow(user, book);
		if(workflow == null) {
			throw new PictureBookException(404, "This book has no workflow yet - generate a scene first");
		}
		return workflow;
	}

	/**
	 * The 409 a PictureBook scene render answers when the book's <b>effective</b> style (book → series → library,
	 * {@link PbStyleResolver#resolve}) has no description. Shown verbatim by the UI. The style is a required
	 * predicate for rendering scenes: without it a book rendered under the hardcoded preset fallback (2 variants
	 * plus VLM QA per scene) with no look at all.
	 */
	public static final String STYLE_REQUIRED_MESSAGE = "Set the book style before rendering: the book's style has no description (open Book style).";

	/**
	 * True when {@code book}'s effective style, resolved as {@code user}, carries a meaningful description - the
	 * same predicate as the Ux752 {@code styleHasDescription} check ({@code effective.fields.description}
	 * non-blank, which the style DTO fills from {@code es.value(description)}). Reads only.
	 */
	static boolean hasRenderableStyle(BaseRecord user, BaseRecord book) {
		Object d = PbStyleResolver.resolve(user, book).value(FieldNames.FIELD_DESCRIPTION);
		return (d instanceof String && !((String) d).isBlank());
	}

	/**
	 * The style predicate of the PictureBook scene render entry points: a 409 {@link #STYLE_REQUIRED_MESSAGE}
	 * unless the book's effective style has a description. Called only <b>after</b> the book is read, the
	 * caller is authorized to update it and the scene / node is resolved as one of its own, so a stranger
	 * still gets the 403 / 404 and never a 409 that confirms the record exists (architecture.md, "Feature /
	 * product gates sit after authorization and existence checks"). ChapBooks are exempt
	 * ({@link PbNodeExecutor#isChapBook}): a ChapBook takes its look from the effective non-flux
	 * {@code olio.sd.config} (book config, then the page's {@code configOverride}) through ChapBookStraightGen, and a
	 * book-style description would override that ({@code bookStyleDescribed()} drops the config's style clause), so
	 * requiring one would break per-page style overrides. The generic scene route also re-renders ChapBook pages.
	 */
	private static void requireRenderableStyle(BaseRecord user, BaseRecord book, String what) {
		if(PbNodeExecutor.isChapBook(book)) {
			return;
		}
		if(!hasRenderableStyle(user, book)) {
			logger.warn("Refusing to " + what + " in book " + book.get(FieldNames.FIELD_OBJECT_ID) + ": no effective style description");
			throw new PictureBookException(409, STYLE_REQUIRED_MESSAGE);
		}
	}

	private static long orgOf(BaseRecord user) {
		Long id = user.get(FieldNames.FIELD_ORGANIZATION_ID);
		if(id == null) {
			throw new PictureBookException(500, "The principal carries no organizationId");
		}
		return id.longValue();
	}

	/**
	 * A node addressed within a book: read by objectId (so {@code canRead} applies), then confirmed to
	 * belong to <b>this</b> book's workflow.
	 */
	private static BaseRecord requireNodeOfBook(BaseRecord user, BaseRecord workflow, String nodeObjectId) {
		if(nodeObjectId == null || nodeObjectId.trim().length() == 0) {
			throw new PictureBookException(400, "A node objectId is required");
		}
		BaseRecord node = PbGraphUtil.readNode(user, nodeObjectId, (long) workflow.get(FieldNames.FIELD_ORGANIZATION_ID));
		if(node == null) {
			throw new PictureBookException(404, "Node not found");
		}
		BaseRecord nodeWorkflow = node.get(OlioFieldNames.FIELD_PB_WORKFLOW);
		Long nodeWorkflowId = (nodeWorkflow != null ? nodeWorkflow.get(FieldNames.FIELD_ID) : null);
		Long workflowId = workflow.get(FieldNames.FIELD_ID);
		if(nodeWorkflowId == null || workflowId == null || nodeWorkflowId.longValue() != workflowId.longValue()) {
			/// 404, not 403: the caller addressed this book and the node is not in it. Saying "forbidden"
			/// would confirm the node exists somewhere else.
			throw new PictureBookException(404, "Node not found in this book");
		}
		return node;
	}

	/**
	 * An artifact addressed within a book: read by objectId (so {@code canRead} applies, with
	 * {@code artifactRequest()} projected so its chain can be resolved), then its producing node confirmed
	 * to belong to <b>this</b> book's workflow through {@link #requireNodeOfBook}. Cross-book addressing
	 * is a 404 for the same reason a foreign node is.
	 */
	private static BaseRecord requireArtifactOfBook(BaseRecord user, BaseRecord workflow, String artifactObjectId) {
		if(artifactObjectId == null || artifactObjectId.trim().length() == 0) {
			throw new PictureBookException(400, "An artifact objectId is required");
		}
		BaseRecord artifact = PbArtifactUtil.readArtifact(user, artifactObjectId, (long) workflow.get(FieldNames.FIELD_ORGANIZATION_ID));
		if(artifact == null) {
			throw new PictureBookException(404, "Artifact not found");
		}
		BaseRecord producedBy = artifact.get(OlioFieldNames.FIELD_PB_PRODUCED_BY_NODE);
		if(producedBy == null || producedBy.get(FieldNames.FIELD_OBJECT_ID) == null) {
			throw new PictureBookException(404, "Artifact not found in this book");
		}
		requireNodeOfBook(user, workflow, (String) producedBy.get(FieldNames.FIELD_OBJECT_ID));
		return artifact;
	}

	/**
	 * A LOCATION node's render is promoted onto the location record on approve, and cleared from it on reject,
	 * so the record it would write must belong to this book's world. A node whose {@code scopeRef} points at
	 * another world's location (a re-pointed row, a shared-world mix-up) is "not found" here, and nothing is
	 * promoted. The same answer for a location {@code user} cannot read at all: it exists (checked as the olio
	 * principal), so its lock still protects it. Nodes of every other type have no subject and pass.
	 */
	private static void requireSubjectInBookWorld(BaseRecord user, BaseRecord book, BaseRecord workflow, BaseRecord artifact) {
		BaseRecord producedBy = artifact.get(OlioFieldNames.FIELD_PB_PRODUCED_BY_NODE);
		BaseRecord node = requireNodeOfBook(user, workflow, (String) producedBy.get(FieldNames.FIELD_OBJECT_ID));
		PbLocationUtil.NodeSubject subject;
		try {
			subject = PbLocationUtil.subjectOf(user, node);
		}
		catch(PictureBookException e) {
			if(e.getStatus() == 404) {
				if(PbLocationUtil.subjectExists(node)) {
					throw new PictureBookException(404, "Location not found in this book's world");
				}
				/// a dangling scopeRef has no record to protect; PbArtifactUtil decides whether the action needs one
				return;
			}
			throw e;
		}
		if(subject != null && !PbLocationUtil.sameWorld(book, subject.location)) {
			throw new PictureBookException(404, "Location not found in this book's world");
		}
	}

	// ─────────────────────────────── reads ───────────────────────────────

	/**
	 * The whole graph for one book: the workflow, its nodes with a recomputed status, and the edges.
	 * <p>
	 * Statuses come from one {@link PbStaleUtil#scan} per book (cached ~30 s, invalidated by every PB graph
	 * write in this JVM), which also sees an edit to a <i>bound record</i> - a character's age - that
	 * {@code recomputeStatus} alone cannot (V3 §11.1). The scan persists STALE, and only STALE, as the
	 * viewer; a viewer who cannot update the nodes still gets the statuses, with {@code markPersisted=false}
	 * on the stale entries. The <b>persisted</b> status is returned alongside as {@code storedStatus} so a
	 * client can see when the two disagree.
	 */
	/// COST: one node list plus one binding read per node for the scan, then one more binding read per node
	/// here for the edges (listBindings is uncached by design). At ~7 nodes per scene a 41-scene book is
	/// ~287 nodes, so ~574 binding queries on a cold scan and ~287 within the TTL. The second read goes away
	/// when the scan starts retaining its bindings, which it deliberately does not do yet (no BaseRecords
	/// in the cache).
	public static Map<String, Object> workflowView(BaseRecord user, String bookObjectId) {
		BaseRecord book = requireBook(user, bookObjectId);
		BaseRecord workflow = requireWorkflow(user, book);
		PbStaleUtil.Scan scan = PbStaleUtil.scan(user, book, workflow, false);

		Map<String, Object> out = new LinkedHashMap<>();
		out.put("bookObjectId", book.get(FieldNames.FIELD_OBJECT_ID));
		out.put("slug", book.get(OlioFieldNames.FIELD_PB_SLUG));
		out.put("bookName", book.get(FieldNames.FIELD_NAME));
		/// N4 whole-series view: the client needs THIS chapter's series (and its ordinal) to call
		/// listSeriesBooks and render the whole-series canvas. Both come from the same bookRequest()
		/// projection requireBook already loaded as the acting user - null when the book is standalone
		/// (not part of a series). Transport-only: no new read, no business logic.
		out.put("seriesObjectId", fkObjectId(book, OlioFieldNames.FIELD_PB_SERIES, null));
		out.put("chapter", book.get(OlioFieldNames.FIELD_PB_CHAPTER));
		out.put("workflowObjectId", workflow.get(FieldNames.FIELD_OBJECT_ID));
		out.put("graphVersion", workflow.get(OlioFieldNames.FIELD_PB_GRAPH_VERSION));
		out.put("graphStatus", enumString(workflow, OlioFieldNames.FIELD_PB_GRAPH_STATUS));
		out.put("nodeCount", workflow.get(OlioFieldNames.FIELD_PB_NODE_COUNT));
		out.put("autoApprove", autoApproveOf(book));
		out.put("lastRunObjectId", lastRunObjectIdOf(user, workflow));

		List<BaseRecord> nodes = PbGraphUtil.listNodes(user, workflow);
		List<Map<String, Object>> nodeViews = new ArrayList<>();
		List<Map<String, Object>> edges = new ArrayList<>();
		for(BaseRecord n : nodes) {
			nodeViews.add(nodeSummary(user, n, book, scan));
			for(BaseRecord b : PbGraphUtil.listBindings(user, n)) {
				edges.add(edgeSummary(b, n));
			}
		}
		out.put("nodes", nodeViews);
		out.put("edges", edges);
		out.put("staleCount", scan.entries.size());
		out.put("staleMarkPersisted", scan.markPersisted);
		out.put("staleUndeterminedRefs", scan.undeterminedRefs.size());
		out.put("scanComplete", scan.complete);
		out.put("styleTruncatedAt", scan.styleTruncatedAt);
		out.put("styleCycleDetected", scan.styleCycleDetected);
		out.put("scanAt", scan.at);
		return out;
	}

	/**
	 * One node in detail: its summary, its bindings, and the full artifact revision chain per role. A judged
	 * image summary carries its newest visual-QA report as {@code qa} ({@link #attachQa}).
	 * <p>
	 * The status comes from the book's cached drift scan, so a cold cache costs a whole-book scan here;
	 * within the TTL it is one node read plus this node's own bindings and artifacts.
	 */
	public static Map<String, Object> nodeView(BaseRecord user, String bookObjectId, String nodeObjectId) {
		BaseRecord book = requireBook(user, bookObjectId);
		BaseRecord workflow = requireWorkflow(user, book);
		BaseRecord node = requireNodeOfBook(user, workflow, nodeObjectId);
		PbStaleUtil.Scan scan = PbStaleUtil.scan(user, book, workflow, false);

		Map<String, Object> out = nodeSummary(user, node, book, scan);
		List<Map<String, Object>> bindings = new ArrayList<>();
		for(BaseRecord b : PbGraphUtil.sortedBindings(PbGraphUtil.listBindings(user, node))) {
			bindings.add(edgeSummary(b, node));
		}
		out.put("bindings", bindings);

		/// The revision history, per role, newest first - what the Ux workflow view needs to offer
		/// "restore this revision". Roles are discovered from the artifacts themselves rather than from a
		/// hardcoded list, so a role added to the pipeline shows up here without an edit.
		Map<String, List<BaseRecord>> records = new LinkedHashMap<>();
		for(String role : artifactRoles(user, node)) {
			records.put(role, PbArtifactUtil.listChain(user, node, role));
		}
		/// §17 / P8-5: the newest QA verdict per judged image rides on the image's own summary as {@code qa}, read
		/// off the {@code qa} chain this view already lists - no second read, and an unjudged image carries no key.
		Map<String, QaReport> latestQa = latestReports(records.get(PbPipelineUtil.ROLE_QA));
		Map<String, List<Map<String, Object>>> chains = new LinkedHashMap<>();
		for(Map.Entry<String, List<BaseRecord>> e : records.entrySet()) {
			List<Map<String, Object>> chain = new ArrayList<>();
			for(BaseRecord a : e.getValue()) {
				chain.add(attachQa(artifactSummary(a), latestQa));
			}
			chains.put(e.getKey(), chain);
		}
		out.put("artifacts", chains);
		return out;
	}

	/** The newest parseable report per judged image in one {@code qa} chain (ascending by revision), keyed by image objectId. */
	private static Map<String, QaReport> latestReports(List<BaseRecord> qaChain) {
		if(qaChain == null || qaChain.isEmpty()) {
			return Collections.emptyMap();
		}
		Map<String, QaReport> out = new LinkedHashMap<>();
		for(BaseRecord a : qaChain) {
			QaReport r = PbQaUtil.readReport(a);
			if(r != null && r.getImageArtifactObjectId() != null) {
				out.put(r.getImageArtifactObjectId(), r);
			}
		}
		return out;
	}

	/**
	 * {@code summary} with the image's newest QA report (design §17) under {@code qa} - the report's full map
	 * ({@code result}, {@code provider}, {@code model}, {@code checks[]}, {@code durationMs}, {@code note},
	 * {@code imageArtifactObjectId}), the same key the run DTO's {@code variants[].qa} uses. Absent when the image
	 * was never judged, and never placed on a bookkeeping artifact (a report does not judge a report).
	 */
	private static Map<String, Object> attachQa(Map<String, Object> summary, Map<String, QaReport> latestQa) {
		if(latestQa == null || latestQa.isEmpty()) {
			return summary;
		}
		String role = (summary.get("role") != null ? summary.get("role").toString() : null);
		if(PbPipelineUtil.ROLE_QA.equals(role) || PbPipelineUtil.ROLE_RENDER_PLAN.equals(role)) {
			return summary;
		}
		Object oid = summary.get("objectId");
		QaReport r = (oid != null ? latestQa.get(oid.toString()) : null);
		if(r != null) {
			summary.put(PbNodeExecutor.KEY_VARIANT_QA, r.toMap());
		}
		return summary;
	}

	/**
	 * One artifact, addressed within a book. The bytes are NOT returned - {@code data.objectId} is, and the
	 * existing {@code ResourceService} route serves the bytes for it. An artifact JSON carrying a base64
	 * payload is how a 1.6 MB response gets into a list view.
	 */
	public static Map<String, Object> artifactView(BaseRecord user, String bookObjectId, String artifactObjectId) {
		BaseRecord book = requireBook(user, bookObjectId);
		BaseRecord workflow = requireWorkflow(user, book);
		BaseRecord artifact = requireArtifactOfBook(user, workflow, artifactObjectId);

		Map<String, Object> out = artifactSummary(artifact);
		out.put("generatorRequest", artifact.get(OlioFieldNames.FIELD_PB_GENERATOR_REQUEST));
		out.put("sdConfigSnapshot", artifact.get(OlioFieldNames.FIELD_PB_SD_CONFIG_SNAPSHOT));
		out.put("artifactText", artifact.get(OlioFieldNames.FIELD_PB_ARTIFACT_TEXT));
		return out;
	}

	/**
	 * Every stale node of the book, i.e. what a "regenerate what changed" run would touch, from a
	 * <b>fresh</b> {@link PbStaleUtil#scan} (never the cached one - this is the "re-check" call).
	 * <p>
	 * Each entry is the node summary plus {@code reason} ({@code hashChanged} / {@code refDrift} /
	 * {@code marked} / {@code propagated}), {@code driftedBindings} (the bound records whose watched fields
	 * changed), {@code affectedSceneIndexes} (the rendered scene-scope nodes downstream, itself included)
	 * and {@code markPersisted}. The scan persists STALE on what it finds, as the caller, so the stored
	 * status agrees with the report for everyone who views the book next - unless the caller cannot update
	 * the nodes, in which case {@code markPersisted} is false and the stored status is untouched.
	 * <p>
	 * <b>A node that has never succeeded is not stale.</b> {@code inputHash} is null until a node's first
	 * success, so such a node is PENDING/READY - reporting it as stale would tell a user that work needs
	 * redoing when it has never been done. FAILED, SKIPPED and RUNNING nodes are likewise never marked.
	 */
	public static List<Map<String, Object>> listStale(BaseRecord user, String bookObjectId) {
		BaseRecord book = requireBook(user, bookObjectId);
		BaseRecord workflow = requireWorkflow(user, book);
		PbStaleUtil.Scan scan = PbStaleUtil.scan(user, book, workflow, true);
		List<Map<String, Object>> out = new ArrayList<>();
		if(scan.entries.isEmpty()) {
			return out;
		}
		/// Re-list after the scan so storedStatus reflects what it persisted.
		for(BaseRecord n : PbGraphUtil.listNodes(user, workflow)) {
			Long id = n.get(FieldNames.FIELD_ID);
			if(id != null && scan.entries.containsKey(id)) {
				out.add(nodeSummary(user, n, book, scan));
			}
		}
		return out;
	}

	/**
	 * What an edit to one bound record ({@code refModel/refObjectId}, e.g. a charPerson) touches in this
	 * book: the nodes bound to it, whether the scan currently sees it as drifted, and the rendered scenes
	 * downstream of those nodes - the number behind "affected scenes: N". Always a fresh scan.
	 */
	public static Map<String, Object> affectedByRecord(BaseRecord user, String bookObjectId, String refModel, String refObjectId) {
		/// Principal first, so an unauthenticated caller learns nothing about model registration.
		if(user == null) {
			throw new PictureBookException(401, "No authenticated principal");
		}
		if(refModel == null || refModel.trim().length() == 0 || refObjectId == null || refObjectId.trim().length() == 0) {
			throw new PictureBookException(400, "A refModel and refObjectId are required");
		}
		/// The route's path regex only shapes the segment; an unregistered model name must not reach the
		/// scan (a fresh scan is the one permitted read-path write), so it is refused here as well. The
		/// registered-name set is consulted before the schema resolver: a miss in RecordFactory.getSchema
		/// is a DB query plus a classpath probe plus a logged stack trace, repeatable per request.
		String model = refModel.trim();
		if(!ModelNames.MODELS.contains(model) || !AccessPoint.isResolvableModel(model)) {
			throw new PictureBookException(400, "Unknown refModel " + refModel);
		}
		BaseRecord book = requireBook(user, bookObjectId);
		BaseRecord workflow = requireWorkflow(user, book);
		PbStaleUtil.Scan scan = PbStaleUtil.scan(user, book, workflow, true);

		Set<Long> bound = scan.boundNodes(refModel, refObjectId);
		List<PbStaleUtil.Entry> drifted = scan.driftedEntriesFor(refModel, refObjectId);
		Set<Integer> staleScenes = new java.util.TreeSet<>();
		List<String> driftedHandles = new ArrayList<>();
		for(PbStaleUtil.Entry e : drifted) {
			staleScenes.addAll(e.affectedSceneIndexes);
			driftedHandles.add(e.handle);
		}

		Map<String, Object> out = new LinkedHashMap<>();
		out.put("bookObjectId", book.get(FieldNames.FIELD_OBJECT_ID));
		out.put("refModel", refModel);
		out.put("refObjectId", refObjectId);
		out.put("boundNodes", bound.size());
		out.put("drifted", !drifted.isEmpty());
		out.put("driftedHandles", driftedHandles);
		out.put("affectedSceneIndexes", new ArrayList<>(scan.affectedScenes(bound)));
		out.put("staleSceneIndexes", new ArrayList<>(staleScenes));
		out.put("markPersisted", scan.markPersisted);
		return out;
	}

	// ─────────────────────────────── writes ───────────────────────────────

	/**
	 * Regenerate a node: submit an {@code olio.pb.run} for exactly this node and execute it synchronously
	 * through {@link PbNodeExecutor#executeNodeRun}, producing a new artifact revision (V3 §20, P1-3).
	 * <p>
	 * Until P1-3 this only marked the node STALE and relied on the next scene generation to do the work.
	 * It now executes: the node is stamped RUNNING for the duration, closes DONE (PORTRAIT) or
	 * DONE_UNVERIFIED (the other executable types) with its downstream marked STALE, or FAILED with
	 * {@code lastError} when the executor throws — in which case the exception propagates with its own
	 * status. There is no STALE pre-mark: a node that is about to be re-rendered does not need to be
	 * declared out of date first, and a refused request (pinned, non-executable, no SD backend) leaves
	 * the node exactly as it was.
	 * <p>
	 * Gate order: 404 (book/workflow/node not readable), then <b>403 unless the caller may update the
	 * book</b> - rendering writes a run, the node, an artifact and (as the olio principal) the character's
	 * narrative, so read access alone must not reach it - then 409 PINNED, then the executor's own 501/500
	 * gates. All of these fire before anything is written or any GPU time is spent. The SD backend is the
	 * {@code (sdApiType, sdServer)} pair the transport resolved from its deployment config, the same way
	 * {@code generateSceneImage} receives it; a missing server is a 500 for the SD-backed types.
	 *
	 * @return the executor's artifact + run DTO, plus {@code executed=true}
	 */
	// ─── deployment service gates ───────────────────────────────────────────────

	/**
	 * Refuse with {@link org.cote.accountmanager.exceptions.ServiceDisabledException} (503) when any named
	 * deployment service switch is off. Each facade entry calls it with its OWN explicit service set, AFTER
	 * requireBook / requireBookUpdate / requireSceneOfBook / config resolution / requireRenderableStyle and
	 * BEFORE ensureWorkflow or any submit (architecture.md "gates sit after authorization and existence
	 * checks"); never inside a job body or node executor, so a switch flipped mid-run does not abort admitted work.
	 */
	static void requireService(String... services) {
		ServerConfigUtil.requireEnabled(services);
	}

	/**
	 * {@link #requireService} for a set that may include {@code llm}: {@code llm} is checked on BOTH tiers
	 * ({@link ChatUtil#requireLlmEnabled}) against the chatConfig the operation will actually use - {@code chatConfig}
	 * when the caller resolved one, otherwise the {@code generalChat} fallback every PictureBook LLM call applies
	 * to a null config ({@code PictureBookUtil.callLlm}); every other service is tier 1 only. Services are checked
	 * in the given order, so the first one off is the one reported.
	 */
	static void requireServiceFor(BaseRecord user, BaseRecord chatConfig, String... services) {
		if(services == null) {
			return;
		}
		for(String s : services) {
			if(ServerConfigUtil.SERVER_LLM.equals(s)) {
				ChatUtil.requireLlmEnabled(user, (chatConfig != null ? chatConfig : PictureBookUtil.resolveExtractionChatConfig(user, null)));
			}
			else {
				ServerConfigUtil.requireEnabled(s);
			}
		}
	}

	/**
	 * LLM-only gate for an entry point that resolves its chatConfig BY NAME later (its own 404 for an unknown
	 * name). A name that resolves is checked on both tiers; no name means generalChat; a name that does not
	 * resolve is checked on tier 1 only so the entry point's own 404 still answers (a 503 never pre-empts it).
	 */
	static void requireLlmServiceByName(BaseRecord user, String chatConfigName) {
		ServerConfigUtil.requireEnabled(ServerConfigUtil.SERVER_LLM);
		if(chatConfigName != null && !chatConfigName.trim().isEmpty()) {
			BaseRecord cfg = ChatUtil.resolveConfig(user, OlioModelNames.MODEL_CHAT_CONFIG, chatConfigName.trim(), null);
			if(cfg == null) {
				return;
			}
			ChatUtil.requireLlmEnabled(user, cfg);
			return;
		}
		requireServiceFor(user, null, ServerConfigUtil.SERVER_LLM);
	}

	/**
	 * The services one node kind needs when it is executed on its own (requestRegenerate, testNode): the prompt
	 * nodes are LLM calls; the image nodes are SD renders. Any other kind is refused later by the executor's
	 * own 501, so it needs no service here.
	 */
	static String[] servicesForNode(BaseRecord node) {
		PbNodeTypeEnumType t = (node != null && node.hasField(OlioFieldNames.FIELD_PB_NODE_TYPE) ? node.getEnum(OlioFieldNames.FIELD_PB_NODE_TYPE) : null);
		if(t == null) {
			return new String[0];
		}
		switch(t) {
			case SCENE_PROMPT:
			case LANDSCAPE_PROMPT:
				return new String[] { ServerConfigUtil.SERVER_LLM };
			case PORTRAIT:
			case LANDSCAPE:
			case RENDER_PLAN:
			case LOCATION:
			case COMPOSITE:
				return new String[] { ServerConfigUtil.SERVER_SD };
			default:
				return new String[0];
		}
	}

	public static Map<String, Object> requestRegenerate(BaseRecord user, String bookObjectId, String nodeObjectId,
			String sdApiType, String sdServer) {
		BaseRecord book = requireBook(user, bookObjectId);
		requireBookUpdate(user, book, "regenerate a node");
		BaseRecord workflow = requireWorkflow(user, book);
		BaseRecord node = requireNodeOfBook(user, workflow, nodeObjectId);
		requireServiceFor(user, null, servicesForNode(node));
		/// Only a scene render node (V3 RENDER_PLAN, PB1 COMPOSITE) needs the style; a portrait, prompt or location
		/// regenerate does not render a scene.
		PbNodeTypeEnumType regenType = (node.hasField(OlioFieldNames.FIELD_PB_NODE_TYPE) ? node.getEnum(OlioFieldNames.FIELD_PB_NODE_TYPE) : null);
		if(regenType == PbNodeTypeEnumType.RENDER_PLAN || regenType == PbNodeTypeEnumType.COMPOSITE) {
			requireRenderableStyle(user, book, "regenerate a scene node");
		}

		Boolean pinned = node.get(OlioFieldNames.FIELD_PB_PINNED);
		if(pinned != null && pinned.booleanValue()) {
			throw new PictureBookException(409, "Node " + node.get(OlioFieldNames.FIELD_PB_HANDLE)
				+ " is pinned. Unpin it first - pinning means do not replace this artifact.");
		}

		/// The synchronous path claims the node too (architect ruling Q4): an async run that already holds
		/// it is a 409 here, and a sync regenerate holds it against async submits until it returns. The run
		/// is opened inside executeNodeRun, so the claim is keyed by a request token rather than a run id.
		List<Long> nodeIds = List.of((Long) node.get(FieldNames.FIELD_ID));
		String claimKey = "sync:" + UUID.randomUUID();
		Long conflict = PbNodeInflight.tryClaim(nodeIds, claimKey);
		if(conflict != null) {
			throw new PictureBookException(409, "Node " + node.get(OlioFieldNames.FIELD_PB_HANDLE)
				+ " is being rendered by run " + PbNodeInflight.runOf(conflict.longValue()));
		}
		try {
			Map<String, Object> out = new LinkedHashMap<>(
				PbNodeExecutor.executeNodeRun(user, book, workflow, node, sdApiType, sdServer));
			out.put("executed", Boolean.TRUE);
			return out;
		}
		finally {
			PbNodeInflight.release(nodeIds, claimKey);
		}
	}

	/**
	 * Render one scene from its render plan, synchronously (V3 §12, §16, §20, P2-5): the scene's RENDER_PLAN
	 * node is created on first use (one per scene, beside its landscape / composite nodes; {@code scene.sceneNode}
	 * is not touched), then executed exactly as {@link #requestRegenerate} executes a node - same pin check,
	 * same in-flight claim, same executor. The plan is persisted as the node's {@code renderPlan} artifact
	 * before anything is sent; a scene whose BASE stage has no installed model is refused with the resolver's
	 * reason (409, or 503 when the renderer's inventory could not be read) and no render happens.
	 *
	 * @return the executor's artifact + run DTO (plus {@code planArtifactObjectId}, {@code planContentHash},
	 *         {@code strategy}, {@code stagesPlanned}, {@code stagesRendered}), {@code sceneObjectId},
	 *         {@code sceneIndex}, {@code renderPath=v3} and {@code executed=true}
	 */
	public static Map<String, Object> requestRenderPlanScene(BaseRecord user, String bookObjectId, String sceneObjectId,
			String sdApiType, String sdServer) {
		return requestRenderPlanScene(user, bookObjectId, sceneObjectId, sdApiType, sdServer, null);
	}

	/**
	 * {@link #requestRenderPlanScene(BaseRecord, String, String, String, String)} with the {@code chatConfigName}
	 * the run is opened with (§6.C 226 a; the {@code pbChatConfig.js} convention, 267): resolved as the caller
	 * after the book and scene gates ({@code PbComposeJobUtil.resolveChatConfig}: null / blank = the user's
	 * default analysis config, unknown = 404) and carried on {@link PbRenderPlanUtil.PlanOptions} to the run's
	 * {@code chatConfig} FK, which the visual-QA hook reads (220 e). The response's {@code run.chatConfig}
	 * ({@code {objectId, name}}) says which config the run got.
	 */
	public static Map<String, Object> requestRenderPlanScene(BaseRecord user, String bookObjectId, String sceneObjectId,
			String sdApiType, String sdServer, String chatConfigName) {
		return requestRenderPlanScene(user, bookObjectId, sceneObjectId, sdApiType, sdServer, chatConfigName, null);
	}

	/**
	 * {@link #requestRenderPlanScene(BaseRecord, String, String, String, String, String)} with the request's
	 * {@code variants} override (§24 I-6, 212 c): null = the effective preset's own count; otherwise validated by
	 * {@link #validateVariants} after the book / update / scene gates and before any node or run is written -
	 * out of range is a 400 naming the range and the preset, never a silent clamp.
	 */
	public static Map<String, Object> requestRenderPlanScene(BaseRecord user, String bookObjectId, String sceneObjectId,
			String sdApiType, String sdServer, String chatConfigName, Integer variants) {
		if(user == null) {
			throw new PictureBookException(401, "No authenticated principal");
		}
		org.cote.accountmanager.olio.sd.SDUtil sdu = null;
		if(sdServer != null && !sdServer.isBlank()) {
			/// Same refusal planScene gives a misconfigured backend; a blank server stays null so the executor's
			/// own gate answers 500 "SD server not configured" for this SD-backed node type.
			try {
				sdu = new org.cote.accountmanager.olio.sd.SDUtil(SDAPIEnumType.valueOf(sdApiType == null ? "" : sdApiType.trim().toUpperCase()), sdServer);
			}
			catch(IllegalArgumentException e) {
				logger.error("SD server API type '" + sdApiType + "' is not recognised");
				throw new PictureBookException(500, "SD server API type is not recognised");
			}
		}
		return requestRenderPlanScene(user, bookObjectId, sceneObjectId, sdu, chatConfigName, variants);
	}

	/** {@link #requestRenderPlanScene} over an {@link org.cote.accountmanager.olio.sd.SDUtil} the caller built (test seam). */
	static Map<String, Object> requestRenderPlanScene(BaseRecord user, String bookObjectId, String sceneObjectId,
			org.cote.accountmanager.olio.sd.SDUtil sdu) {
		return requestRenderPlanScene(user, bookObjectId, sceneObjectId, sdu, null, null);
	}

	/** The test seam with {@code chatConfigName} (§6.C 226 a); gate order 404 book, 403 update, 404 scene, 404 config. */
	static Map<String, Object> requestRenderPlanScene(BaseRecord user, String bookObjectId, String sceneObjectId,
			org.cote.accountmanager.olio.sd.SDUtil sdu, String chatConfigName) {
		return requestRenderPlanScene(user, bookObjectId, sceneObjectId, sdu, chatConfigName, null);
	}

	/** The test seam with {@code variants} (§24 I-6); gate order 404 book, 403 update, 404 scene, 404 config, 400 variants. */
	static Map<String, Object> requestRenderPlanScene(BaseRecord user, String bookObjectId, String sceneObjectId,
			org.cote.accountmanager.olio.sd.SDUtil sdu, String chatConfigName, Integer variants) {
		BaseRecord book = requireBook(user, bookObjectId);
		requireBookUpdate(user, book, "render a scene plan");
		BaseRecord scene = requireSceneOfBook(user, book, sceneObjectId);
		BaseRecord cfg = PbComposeJobUtil.resolveChatConfig(user, chatConfigName);
		PbRenderPlanUtil.PlanOptions opts = new PbRenderPlanUtil.PlanOptions(null, false, null, null, cfg,
			validateVariants(user, book, null, variants));
		/// After the book / update / scene gates and the request's own 404 / 400, before any node or run is written.
		requireRenderableStyle(user, book, "render a scene plan");
		requireService(ServerConfigUtil.SERVER_SD);
		return executePlanScene(user, book, scene, sdu, opts, null);
	}

	/**
	 * The request's {@code variants} override checked against the preset the attempt will render with (§24 I-6,
	 * 212 c): null is "no override" and returns null; otherwise the value must be an integer from 1 to the
	 * preset's declared {@code maxVariants} ({@code qualityPresets.json}), else a 400 whose message names the
	 * range, the preset and the value - the count is never clamped silently. The preset is the one
	 * {@link PbRenderPlanUtil#effectivePreset} resolves for the book (its style chain, or {@code presetOverride}
	 * when the caller names one), so the ceiling checked here is the ceiling the plan is built under. Runs after
	 * the caller has authorized the book, and before anything is written.
	 */
	static Integer validateVariants(BaseRecord user, BaseRecord book, PbQualityPresetEnumType presetOverride, Integer variants) {
		if(variants == null) {
			return null;
		}
		org.cote.accountmanager.olio.illustration.QualityPresets.Preset preset = PbRenderPlanUtil.effectivePreset(user, book,
			new PbRenderPlanUtil.PlanOptions(null, false, presetOverride, null));
		int max = preset.getMaxVariants();
		int n = variants.intValue();
		if(n < 1 || n > max) {
			throw new PictureBookException(400, "variants must be an integer from 1 to " + max + " for preset "
				+ preset.getName().name() + "; got " + n);
		}
		return Integer.valueOf(n);
	}

	/**
	 * The body of {@link #requestRenderPlanScene} after the book and scene are authorized: find-or-create the
	 * scene's RENDER_PLAN node, refuse a pinned one (409), claim it for the duration (409 when another run of
	 * this JVM holds it) and execute it on a fresh run. Shared with the compose job's Quick-start DRAFT render
	 * (V3 §9.1, P4-4), which passes a preset override and the job's cancel token; the caller has already
	 * authorized {@code book} for update and {@code scene} as one of its scenes.
	 */
	static Map<String, Object> executePlanScene(BaseRecord user, BaseRecord book, BaseRecord scene,
			org.cote.accountmanager.olio.sd.SDUtil sdu, PbRenderPlanUtil.PlanOptions opts, SummarizeProgress cancelToken) {
		BaseRecord workflow = ensureWorkflow(user, book);
		BaseRecord node = ensureRenderPlanNode(user, book, workflow, scene);

		Boolean pinned = node.get(OlioFieldNames.FIELD_PB_PINNED);
		if(pinned != null && pinned.booleanValue()) {
			throw new PictureBookException(409, "Node " + node.get(OlioFieldNames.FIELD_PB_HANDLE)
				+ " is pinned. Unpin it first - pinning means do not replace this artifact.");
		}

		List<Long> nodeIds = List.of((Long) node.get(FieldNames.FIELD_ID));
		String claimKey = "sync:" + UUID.randomUUID();
		Long conflict = PbNodeInflight.tryClaim(nodeIds, claimKey);
		if(conflict != null) {
			throw new PictureBookException(409, "Node " + node.get(OlioFieldNames.FIELD_PB_HANDLE)
				+ " is being rendered by run " + PbNodeInflight.runOf(conflict.longValue()));
		}
		try {
			Map<String, Object> out = new LinkedHashMap<>();
			out.put("sceneObjectId", scene.get(FieldNames.FIELD_OBJECT_ID));
			out.put("sceneIndex", scene.get(OlioFieldNames.FIELD_PB_SCENE_INDEX));
			out.put("renderPath", "v3");
			out.putAll(PbNodeExecutor.executeNodeRun(user, book, workflow, node, sdu, opts, cancelToken));
			out.put("executed", Boolean.TRUE);
			return out;
		}
		finally {
			PbNodeInflight.release(nodeIds, claimKey);
		}
	}

	/**
	 * Submit an asynchronous render of one scene (V3 §21, P1-6): the scene's graph node is the terminal,
	 * its upstream closure the plan, and the request returns as soon as the run is opened and the job
	 * queued. See {@link PbRenderJobUtil#submit} for what is planned, executed, reused and refused.
	 * <p>
	 * Gate order: 404 book / scene (a scene of another book is a 404, not a 403 - the book in the path is
	 * the only compartment the caller addressed), 403 unless the caller may update the book, then the
	 * workflow and the scene's terminal node are created on first use (P10-B 1; until then a wizard-made
	 * book answered 409 "has no graph node yet" from the reader's Render with nothing in the UI able to
	 * build one), 409 when that node is pinned, then the planner's own 409 / 429 / 500.
	 *
	 * @return {@code jobId}, {@code runObjectId} and the plan summary, plus {@code nodeObjectId} /
	 *         {@code nodeMaterialized}; poll {@code GET /rest/job/{jobId}} or read the run
	 */
	public static Map<String, Object> requestSceneRender(BaseRecord user, String bookObjectId, String sceneObjectId,
			String sdApiType, String sdServer) {
		return requestSceneRender(user, bookObjectId, sceneObjectId, sdApiType, sdServer, false);
	}

	/**
	 * {@link #requestSceneRender(BaseRecord, String, String, String, String)} with the planner's
	 * {@code force} flag. An explicit per-scene (re-)render from the reader is a re-roll of that scene's
	 * node even when it is current (the same contract the ChapBook page path uses, §21); without
	 * {@code force} a current node is reused and the planner refuses with a 409. {@code force} never
	 * overrides a pin: a pinned scene node is the same 409 "is pinned" that {@link #requestRegenerate}
	 * and {@link #requestChapBookPageRender} give, with or without {@code force}, until the caller
	 * unpins it (§10). This refusal is the facade's, not the planner's: the planner skips a pinned
	 * terminal and would still execute a STALE upstream (a drifted portrait), so without it a
	 * single-scene render of a pinned scene whose character changed was accepted (202) and re-rendered
	 * the portrait while leaving the scene pinned and stale (P7-5 Scenario D). The bulk
	 * {@link #requestRenderAll} does not force and relies on the planner skipping pinned nodes.
	 */
	public static Map<String, Object> requestSceneRender(BaseRecord user, String bookObjectId, String sceneObjectId,
			String sdApiType, String sdServer, boolean force) {
		return requestSceneRender(user, bookObjectId, sceneObjectId, sdApiType, sdServer, force, null);
	}

	/**
	 * {@link #requestSceneRender(BaseRecord, String, String, String, String, boolean)} with the
	 * {@code chatConfigName} the run is opened with (§6.C 226 a): resolved as the caller after the book and
	 * scene gates (null / blank = the user's default analysis config, unknown = 404) and written to the run's
	 * {@code chatConfig} FK by {@link PbRenderJobUtil#submit}; the visual-QA hook reads it (220 e). The
	 * response and {@code GET /run/{id}} carry {@code chatConfig {objectId, name}}.
	 */
	public static Map<String, Object> requestSceneRender(BaseRecord user, String bookObjectId, String sceneObjectId,
			String sdApiType, String sdServer, boolean force, String chatConfigName) {
		return requestSceneRender(user, bookObjectId, sceneObjectId, sdApiType, sdServer, force, chatConfigName, null);
	}

	/**
	 * {@link #requestSceneRender(BaseRecord, String, String, String, String, boolean, String)} with the request's
	 * {@code variants} override (§24 I-6): validated by {@link #validateVariants} after the book / update / scene
	 * / config gates and before the workflow or node is materialized, then carried to the job on
	 * {@link PbRenderPlanUtil.PlanOptions} so every node graph the run opens plans that count.
	 */
	public static Map<String, Object> requestSceneRender(BaseRecord user, String bookObjectId, String sceneObjectId,
			String sdApiType, String sdServer, boolean force, String chatConfigName, Integer variants) {
		BaseRecord book = requireBook(user, bookObjectId);
		requireBookUpdate(user, book, "render a scene");
		BaseRecord scene = requireSceneOfBook(user, book, sceneObjectId);
		BaseRecord cfg = PbComposeJobUtil.resolveChatConfig(user, chatConfigName);
		PbRenderPlanUtil.PlanOptions opts = new PbRenderPlanUtil.PlanOptions(null, false, null, null, cfg,
			validateVariants(user, book, null, variants));
		/// After the book / update / scene gates and the request's own 404 / 400, before the workflow or node is written.
		requireRenderableStyle(user, book, "render a scene");
		/// The submitted run plans the terminal's upstream closure, which can include SCENE_PROMPT /
		/// LANDSCAPE_PROMPT (LLM) nodes as well as the SD renders.
		requireServiceFor(user, cfg, ServerConfigUtil.SERVER_LLM, ServerConfigUtil.SERVER_SD);
		/// After the gates: the workflow and the scene's terminal are created on first use (P10-B 1), as the
		/// book's updater - the same pattern executePlanScene has always followed for Plan & generate.
		BaseRecord workflow = ensureWorkflow(user, book);
		Map<String, Object> out = new LinkedHashMap<>();
		out.put("sceneObjectId", scene.get(FieldNames.FIELD_OBJECT_ID));
		out.put("sceneIndex", scene.get(OlioFieldNames.FIELD_PB_SCENE_INDEX));
		BaseRecord node = sceneTerminal(user, book, workflow, scene, out);
		Boolean pinned = node.get(OlioFieldNames.FIELD_PB_PINNED);
		if(pinned != null && pinned.booleanValue()) {
			throw new PictureBookException(409, "Node " + node.get(OlioFieldNames.FIELD_PB_HANDLE)
				+ " is pinned. Unpin it first - pinning means do not replace this artifact.");
		}
		Long nodeId = node.get(FieldNames.FIELD_ID);
		out.putAll(PbRenderJobUtil.submit(user, book, workflow, List.of(nodeId), sdApiType, sdServer,
			PbRenderJobUtil.KIND_RENDER, force, opts));
		return out;
	}

	/**
	 * Submit a background-only regenerate of one scene (design §22, §24 I-8): the scene's RENDER_PLAN node is
	 * re-executed, forced, with {@link PbRenderPlanUtil.PlanOptions#withBackgroundRegen} set, so the executor
	 * renders a new BASE (new seed) and re-runs each actor's ACTOR_REGION pass with the seed it had on the scene's
	 * selected final ({@link PbNodeExecutor#findBackgroundRegen}); the new final supersedes the selected one and
	 * takes the selection like any single-scene re-render. One variant, whatever the preset says.
	 * <p>
	 * Gate order, the same as {@link #requestSceneRender} up to the pin: 404 book / scene, 403 unless the caller
	 * may update the book, config 404, then the workflow and terminal are resolved, 409 pinned, then two
	 * refusals of this route's own: 409 when the scene's node is not a V3 RENDER_PLAN node (a PB1 COMPOSITE /
	 * ChapBook LANDSCAPE linked through {@code sceneNode} has no actor passes to keep - render it with the scene
	 * route), and 409 when that node has no selected {@code base} final yet (nothing to regenerate the background
	 * of - render first). The executor repeats the last check at run time (the selection may have been deleted
	 * between submit and execute) and the job then fails with the same message.
	 *
	 * @return as {@link #requestSceneRender}, plus {@code regenerate: "background"}
	 */
	public static Map<String, Object> requestRegenerateBackground(BaseRecord user, String bookObjectId, String sceneObjectId,
			String sdApiType, String sdServer, String chatConfigName) {
		BaseRecord book = requireBook(user, bookObjectId);
		requireBookUpdate(user, book, "regenerate a scene background");
		BaseRecord scene = requireSceneOfBook(user, book, sceneObjectId);
		BaseRecord cfg = PbComposeJobUtil.resolveChatConfig(user, chatConfigName);
		PbRenderPlanUtil.PlanOptions opts = new PbRenderPlanUtil.PlanOptions(null, false, null, null, cfg, null)
			.withBackgroundRegen(true);
		requireRenderableStyle(user, book, "regenerate a scene background");
		requireService(ServerConfigUtil.SERVER_SD);
		BaseRecord workflow = ensureWorkflow(user, book);
		Map<String, Object> out = new LinkedHashMap<>();
		out.put("sceneObjectId", scene.get(FieldNames.FIELD_OBJECT_ID));
		out.put("sceneIndex", scene.get(OlioFieldNames.FIELD_PB_SCENE_INDEX));
		BaseRecord node = sceneTerminal(user, book, workflow, scene, out);
		Boolean pinned = node.get(OlioFieldNames.FIELD_PB_PINNED);
		if(pinned != null && pinned.booleanValue()) {
			throw new PictureBookException(409, "Node " + node.get(OlioFieldNames.FIELD_PB_HANDLE)
				+ " is pinned. Unpin it first - pinning means do not replace this artifact.");
		}
		PbNodeTypeEnumType nodeType = (node.hasField(OlioFieldNames.FIELD_PB_NODE_TYPE) ? node.getEnum(OlioFieldNames.FIELD_PB_NODE_TYPE) : null);
		if(nodeType != PbNodeTypeEnumType.RENDER_PLAN) {
			throw new PictureBookException(409, "Scene node " + node.get(OlioFieldNames.FIELD_PB_HANDLE) + " is a "
				+ (nodeType != null ? nodeType.name() : "node of unknown type") + ", not a RENDER_PLAN node: it has no actor passes to keep. Render the scene instead.");
		}
		if(PbArtifactUtil.findSelected(user, node, PbPipelineUtil.ROLE_BASE) == null) {
			throw new PictureBookException(409, "Scene has no selected render to regenerate the background of; render it first");
		}
		Long nodeId = node.get(FieldNames.FIELD_ID);
		out.putAll(PbRenderJobUtil.submit(user, book, workflow, List.of(nodeId), sdApiType, sdServer,
			PbRenderJobUtil.KIND_REGENERATE_BACKGROUND, true, opts));
		out.put(PbNodeExecutor.KEY_REGENERATE, PbNodeExecutor.REGENERATE_BACKGROUND);
		return out;
	}

	/**
	 * The node a render of {@code scene} targets (P10-B 1): the scene's linked {@code sceneNode} when the
	 * PB1 pipeline or the ChapBook page path set one (a COMPOSITE / LANDSCAPE node, read for its pin flag),
	 * else the scene's RENDER_PLAN node, created on first use by {@link #ensureRenderPlanNode} - exactly the
	 * node Plan & generate executes, so a book made by the wizard renders from the reader without any
	 * separate "build the graph" step. {@code scene.sceneNode} is never written here: its readers
	 * ({@code PbBookUtil}, {@code PbComposeUtil}, {@code PbHealthUtil}, {@code PbLocationUtil}) assume the
	 * PB1 / LANDSCAPE shape, and the reader's page view already resolves the RENDER_PLAN node by handle.
	 * {@code out} receives {@code nodeObjectId} and {@code nodeMaterialized}; a linked node that cannot be
	 * read is a 404 naming it rather than a null that the planner would silently drop.
	 */
	private static BaseRecord sceneTerminal(BaseRecord user, BaseRecord book, BaseRecord workflow, BaseRecord scene,
			Map<String, Object> out) {
		BaseRecord sceneNode = scene.get(OlioFieldNames.FIELD_PB_SCENE_NODE);
		Long linkedId = (sceneNode != null ? sceneNode.get(FieldNames.FIELD_ID) : null);
		BaseRecord node = null;
		boolean materialized = false;
		if(linkedId != null && linkedId.longValue() > 0L) {
			/// scene.sceneNode is an id-only FK; read the node for its pin flag before anything is planned.
			node = PbGraphUtil.readNodeById(user, linkedId.longValue(), (long) workflow.get(FieldNames.FIELD_ORGANIZATION_ID));
			if(node == null) {
				throw new PictureBookException(404, "Scene " + scene.get(FieldNames.FIELD_NAME) + " links graph node "
					+ linkedId + " which could not be read");
			}
		}
		else {
			Map<String, Object> ensured = new LinkedHashMap<>();
			node = ensureRenderPlanNode(user, book, workflow, scene, ensured);
			materialized = Boolean.TRUE.equals(ensured.get("nodeMaterialized"));
		}
		if(out != null) {
			out.put("nodeObjectId", node.get(FieldNames.FIELD_OBJECT_ID));
			out.put("nodeMaterialized", Boolean.valueOf(materialized));
		}
		return node;
	}

	/**
	 * Build the book's graph without rendering anything (P10-B 1): the workflow and every scene's terminal
	 * node through {@link #sceneTerminal}, so the canvas and the reader see one node per scene as soon as the
	 * scenes exist. Idempotent - every node is found by its deterministic handle - and a no-op on a PB1-built
	 * book whose scenes already link a node. Gates: 404 book, 409 unless V3, 403 unless the caller may update
	 * the book; the workflow and nodes are then created as that updater. This is what the workflow canvas
	 * offers a book that was imported before the graph was built at import.
	 *
	 * @return {@code bookObjectId}, {@code workflowObjectId}, {@code sceneCount} and {@code nodesMaterialized}
	 *         (the nodes created now)
	 */
	public static Map<String, Object> requestBuildGraph(BaseRecord user, String bookObjectId) {
		BaseRecord book = requireBook(user, bookObjectId);
		requireBookUpdate(user, book, "build the book's graph");
		Map<String, Object> out = new LinkedHashMap<>();
		out.put("bookObjectId", book.get(FieldNames.FIELD_OBJECT_ID));
		out.putAll(buildSceneGraph(user, book));
		return out;
	}

	/** The body of {@link #requestBuildGraph} after the gates; also run by {@link #createFromScenesAndCompose}. */
	static Map<String, Object> buildSceneGraph(BaseRecord user, BaseRecord book) {
		List<BaseRecord> scenes = PbBookUtil.listScenes(user, book);
		BaseRecord workflow = ensureWorkflow(user, book);
		int materialized = 0;
		for(BaseRecord scene : scenes) {
			Map<String, Object> one = new LinkedHashMap<>();
			sceneTerminal(user, book, workflow, scene, one);
			if(Boolean.TRUE.equals(one.get("nodeMaterialized"))) {
				materialized++;
			}
		}
		Map<String, Object> out = new LinkedHashMap<>();
		out.put("workflowObjectId", workflow.get(FieldNames.FIELD_OBJECT_ID));
		out.put("sceneCount", Integer.valueOf(scenes.size()));
		out.put("nodesMaterialized", Integer.valueOf(materialized));
		return out;
	}

	/**
	 * Submit one asynchronous render run for every scene of the book (V3 §21, P1-6; P10-B 1). The terminals
	 * are the scenes' nodes - a scene's linked {@code sceneNode} where the PB1 pipeline or the ChapBook page
	 * path set one, else its RENDER_PLAN node, created on first use ({@link #sceneTerminal}) - so a book made
	 * by the wizard renders every scene without a separate graph build. The upstream closure (portraits,
	 * prompts, locations) is planned once and shared, so a character rendered for scene 1 is reused by scene 7
	 * within the same run. {@code scenesWithoutNode} is kept on the result for the reader (always empty now:
	 * every scene gets a node here); {@code nodesMaterialized} counts the RENDER_PLAN nodes this call created.
	 * A book with no scenes at all is a 409.
	 */
	public static Map<String, Object> requestRenderAll(BaseRecord user, String bookObjectId, String sdApiType,
			String sdServer) {
		return requestRenderAll(user, bookObjectId, sdApiType, sdServer, null);
	}

	/**
	 * {@link #requestRenderAll(BaseRecord, String, String, String)} with the {@code chatConfigName} the one run
	 * is opened with (§6.C 226 a): resolved as the caller after the book gates and before any node is
	 * materialized (null / blank = the user's default analysis config, unknown = 404), written to
	 * {@code run.chatConfig} by {@link PbRenderJobUtil#submit} for the visual-QA hook (220 e).
	 */
	public static Map<String, Object> requestRenderAll(BaseRecord user, String bookObjectId, String sdApiType,
			String sdServer, String chatConfigName) {
		return requestRenderAll(user, bookObjectId, sdApiType, sdServer, chatConfigName, null);
	}

	/**
	 * {@link #requestRenderAll(BaseRecord, String, String, String, String)} with the request's {@code variants}
	 * override (§24 I-6): one count for every scene of the run, validated by {@link #validateVariants} after the
	 * book gates and before any node is materialized.
	 */
	public static Map<String, Object> requestRenderAll(BaseRecord user, String bookObjectId, String sdApiType,
			String sdServer, String chatConfigName, Integer variants) {
		BaseRecord book = requireBook(user, bookObjectId);
		requireBookUpdate(user, book, "render the book");
		List<BaseRecord> scenes = PbBookUtil.listScenes(user, book);
		if(scenes.isEmpty()) {
			throw new PictureBookException(409, "This book has no scenes yet; extract or add scenes before rendering it");
		}
		BaseRecord cfg = PbComposeJobUtil.resolveChatConfig(user, chatConfigName);
		PbRenderPlanUtil.PlanOptions opts = new PbRenderPlanUtil.PlanOptions(null, false, null, null, cfg,
			validateVariants(user, book, null, variants));
		/// After the book gates, the no-scenes 409 and the request's own 404 / 400, before any node is materialized.
		requireRenderableStyle(user, book, "render the book");
		requireServiceFor(user, cfg, ServerConfigUtil.SERVER_LLM, ServerConfigUtil.SERVER_SD);
		BaseRecord workflow = ensureWorkflow(user, book);
		List<Long> terminals = new ArrayList<>();
		int materialized = 0;
		for(BaseRecord scene : scenes) {
			Map<String, Object> one = new LinkedHashMap<>();
			BaseRecord node = sceneTerminal(user, book, workflow, scene, one);
			if(Boolean.TRUE.equals(one.get("nodeMaterialized"))) {
				materialized++;
			}
			terminals.add(node.get(FieldNames.FIELD_ID));
		}
		Map<String, Object> out = new LinkedHashMap<>();
		out.put("sceneCount", Integer.valueOf(terminals.size()));
		out.put("scenesWithoutNode", new ArrayList<String>());
		out.put("nodesMaterialized", Integer.valueOf(materialized));
		out.putAll(PbRenderJobUtil.submit(user, book, workflow, terminals, sdApiType, sdServer,
			PbRenderJobUtil.KIND_RENDER_ALL, false, opts));
		return out;
	}

	/*
	 * ---------------------------------------------------------------------------------------------
	 * ChapBook pages on the Phase 1 path (V3 §24, P1-9)
	 * ---------------------------------------------------------------------------------------------
	 * A ChapBook page is one olio.pb.scene whose prompt is the scene's own sdPrompt. On the v3 path the
	 * page is a LANDSCAPE node of the book's workflow (handle landscapeHandle(sceneObjectId), scope
	 * "scene"), its image a "landscape" artifact of that node, and the render the same pb.render /
	 * pb.renderAll job the PictureBook scene path submits. The ChapBookUtil entry points call these; the
	 * old render path is untouched and stays the v1 default.
	 */

	/**
	 * The read-only gate of {@link #requestChapBookPageRender}: 404 book / page, 409 unless the book is on
	 * the v3 path, 403 unless the caller may update the book, 403 unless the book is a ChapBook. Nothing is
	 * written, so a refused request leaves no workflow or node behind (architect P1-9 B4).
	 *
	 * @return the scene, with its {@code book} FK confirmed to be the addressed book
	 */
	public static BaseRecord checkChapBookPageRender(BaseRecord user, String bookObjectId, String sceneObjectId) {
		BaseRecord book = requireBook(user, bookObjectId);
		requireChapBook(book);
		requireBookUpdate(user, book, "render a page");
		return requireSceneOfBook(user, book, sceneObjectId);
	}

	/**
	 * Submit an asynchronous render of one ChapBook page (V3 §24, P1-9).
	 * <p>
	 * Gates first ({@link #checkChapBookPageRender}), then the lazy writes: the book's workflow is created
	 * if it has none (ChapBooks created before the workflow block existed have none), the page's LANDSCAPE
	 * node is created if missing and linked as {@code scene.sceneNode}, and the scene's {@code sdPrompt} /
	 * {@code configOverride} are mirrored onto the node. A page with no prompt is a 409 - there is nothing
	 * to render and no node is created for it. A pinned node is a 409 (approved pages are not replaced
	 * until unpinned). The job is submitted with {@code force=true}: a ChapBook page render is an explicit
	 * "render this page" and re-rolls a current node too, exactly as the v1 path always re-rendered.
	 *
	 * @return {@code sceneObjectId}, {@code sceneIndex}, {@code nodeObjectId}, plus {@link PbRenderJobUtil#submit}'s
	 *         {@code jobId} / {@code runObjectId} / plan summary
	 */
	public static Map<String, Object> requestChapBookPageRender(BaseRecord user, String bookObjectId,
			String sceneObjectId, String sdApiType, String sdServer) {
		return requestChapBookPageRender(user, bookObjectId, sceneObjectId,
			PbNodeExecutor.toSdUtil(sdApiType, sdServer), sdServer);
	}

	/** {@link #requestChapBookPageRender} over an {@link org.cote.accountmanager.olio.sd.SDUtil} the caller built (test seam). */
	static Map<String, Object> requestChapBookPageRender(BaseRecord user, String bookObjectId, String sceneObjectId,
			org.cote.accountmanager.olio.sd.SDUtil sdu, String sdServer) {
		BaseRecord book = requireBook(user, bookObjectId);
		requireChapBook(book);
		requireBookUpdate(user, book, "render a page");
		BaseRecord scene = requireSceneOfBook(user, book, sceneObjectId);
		String prompt = effectivePagePrompt(user, book, scene);
		if(prompt == null || prompt.isBlank()) {
			throw new PictureBookException(409, "Page " + scene.get(OlioFieldNames.FIELD_PB_SCENE_INDEX)
				+ " has no prompt; set or generate its landscape prompt before rendering it");
		}
		/// The page renders its existing prompt: SD only.
		requireService(ServerConfigUtil.SERVER_SD);
		BaseRecord workflow = requireChapBookWorkflow(user, book);
		BaseRecord node = ensureChapBookPageNode(user, book, workflow, scene);
		Boolean pinned = node.get(OlioFieldNames.FIELD_PB_PINNED);
		if(pinned != null && pinned.booleanValue()) {
			throw new PictureBookException(409, "Node " + node.get(OlioFieldNames.FIELD_PB_HANDLE)
				+ " is pinned. Unpin it first - pinning means do not replace this artifact.");
		}
		Map<String, Object> out = new LinkedHashMap<>();
		out.put("sceneObjectId", scene.get(FieldNames.FIELD_OBJECT_ID));
		out.put("sceneIndex", scene.get(OlioFieldNames.FIELD_PB_SCENE_INDEX));
		out.put("nodeObjectId", node.get(FieldNames.FIELD_OBJECT_ID));
		out.putAll(PbRenderJobUtil.submit(user, book, workflow, List.of((Long) node.get(FieldNames.FIELD_ID)),
			sdu, sdServer, PbRenderJobUtil.KIND_RENDER, true));
		return out;
	}

	/**
	 * Submit one asynchronous {@code pb.renderAll} run for every prompted page of a ChapBook (V3 §24,
	 * P1-9) - the bulk render as one job, never one job per page (architect P1-9 B1). Pages without a
	 * prompt are reported in {@code scenesWithoutPrompt} and get no node; a book with no prompted page is
	 * a 409. Submitted with {@code force=true} like the single-page render; pinned pages are skipped by the
	 * planner and reported in {@code pinnedNodeCount}, and a book whose every prompted page is pinned is the
	 * planner's 409.
	 *
	 * @return {@code sceneCount} (pages submitted), {@code scenesWithoutPrompt}, {@code nodeObjectIds} (in
	 *         page order), plus {@link PbRenderJobUtil#submit}'s {@code jobId} / {@code runObjectId} / summary
	 */
	public static Map<String, Object> requestChapBookRenderAll(BaseRecord user, String bookObjectId,
			String sdApiType, String sdServer) {
		return requestChapBookRenderAll(user, bookObjectId, PbNodeExecutor.toSdUtil(sdApiType, sdServer), sdServer);
	}

	/** {@link #requestChapBookRenderAll} over an {@link org.cote.accountmanager.olio.sd.SDUtil} the caller built (test seam). */
	static Map<String, Object> requestChapBookRenderAll(BaseRecord user, String bookObjectId,
			org.cote.accountmanager.olio.sd.SDUtil sdu, String sdServer) {
		BaseRecord book = requireBook(user, bookObjectId);
		requireChapBook(book);
		requireBookUpdate(user, book, "render the book");
		List<BaseRecord> scenes = PbBookUtil.listScenes(user, book);
		List<BaseRecord> prompted = new ArrayList<>();
		List<String> withoutPrompt = new ArrayList<>();
		for(BaseRecord scene : scenes) {
			String prompt = effectivePagePrompt(user, book, scene);
			if(prompt == null || prompt.isBlank()) {
				withoutPrompt.add(scene.get(FieldNames.FIELD_OBJECT_ID));
				continue;
			}
			prompted.add(scene);
		}
		if(prompted.isEmpty()) {
			throw new PictureBookException(409, "No page of this book has a prompt yet; set or generate the landscape prompts before rendering it");
		}
		/// Pages render their existing prompt: SD only.
		requireService(ServerConfigUtil.SERVER_SD);
		BaseRecord workflow = requireChapBookWorkflow(user, book);
		List<Long> terminals = new ArrayList<>();
		List<String> nodeObjectIds = new ArrayList<>();
		for(BaseRecord scene : prompted) {
			BaseRecord node = ensureChapBookPageNode(user, book, workflow, scene);
			terminals.add((Long) node.get(FieldNames.FIELD_ID));
			nodeObjectIds.add(node.get(FieldNames.FIELD_OBJECT_ID));
		}
		Map<String, Object> out = new LinkedHashMap<>();
		out.put("sceneCount", Integer.valueOf(terminals.size()));
		out.put("scenesWithoutPrompt", withoutPrompt);
		out.put("nodeObjectIds", nodeObjectIds);
		out.putAll(PbRenderJobUtil.submit(user, book, workflow, terminals, sdu, sdServer,
			PbRenderJobUtil.KIND_RENDER_ALL, true));
		return out;
	}

	/**
	 * The prompt a ChapBook page would render with (V3 §24, P4-10): the page composition's
	 * {@code promptOverride} when the page has a CHAPBOOK_PAGE composition carrying a meaningful one, else the
	 * scene's mirrored {@code sdPrompt}. The composition lookup never throws (a failed lookup falls back to
	 * the scene). This is the same order {@code PbNodeExecutor.executeChapBookPage} resolves, so the render
	 * gate here and the executor's 409 agree.
	 */
	private static String effectivePagePrompt(BaseRecord user, BaseRecord book, BaseRecord scene) {
		BaseRecord comp = PbBookUtil.findSceneComposition(user, scene, book);
		if(comp != null) {
			String compPrompt = (comp.hasField(OlioFieldNames.FIELD_PB_PROMPT_OVERRIDE) ? comp.get(OlioFieldNames.FIELD_PB_PROMPT_OVERRIDE) : null);
			if(NarrativeUtil.isMeaningful(compPrompt)) {
				return compPrompt;
			}
		}
		return scene.get(OlioFieldNames.FIELD_CB_SD_PROMPT);
	}

	/** 403 unless the book is a ChapBook - same status and wording as {@code ChapBookUtil}'s guard. */
	private static void requireChapBook(BaseRecord book) {
		// Typed as Object on purpose: String.valueOf(record.get(..)) resolves to valueOf(char[]) and throws ClassCastException
		Object rawType = (book.hasField(OlioFieldNames.FIELD_PB_BOOK_TYPE) ? book.get(OlioFieldNames.FIELD_PB_BOOK_TYPE) : null);
		String bookType = (rawType != null ? rawType.toString() : null);
		if(bookType == null || !"CHAPBOOK".equalsIgnoreCase(bookType)) {
			throw new PictureBookException(403, "Book " + book.get(FieldNames.FIELD_OBJECT_ID) + " is not a CHAPBOOK");
		}
	}

	/**
	 * The ChapBook's workflow, created on first use: {@code createChapBook} has made one since the workflow
	 * block was added, but older ChapBooks have none and a page render is the natural moment to add it.
	 * Reached only after the gates, so the create is an authorized write by the book's updater.
	 */
	private static BaseRecord requireChapBookWorkflow(BaseRecord user, BaseRecord book) {
		String slug = book.get(OlioFieldNames.FIELD_PB_SLUG);
		if(slug == null || slug.isBlank()) {
			throw new PictureBookException(500, "ChapBook " + book.get(FieldNames.FIELD_OBJECT_ID) + " carries no slug");
		}
		BaseRecord workflow = PbGraphUtil.getCreateWorkflow(user, book, PbBookUtil.workflowGroupPath(slug));
		if(workflow == null) {
			throw new PictureBookException(500, "Failed to create the workflow for ChapBook " + slug);
		}
		return workflow;
	}

	/**
	 * The page's LANDSCAPE node, created and linked on first use and brought up to date after that:
	 * <ol>
	 * <li>found by handle ({@link PbPipelineUtil#landscapeHandle} of the scene objectId - deterministic, so
	 *     this is idempotent) or created with {@code scope=scene}, {@code scopeRef=} the scene objectId and
	 *     {@code sceneIndex} / ordinal = the page index;</li>
	 * <li>the page's effective prompt mirrored to {@code node.promptText} and its effective
	 *     {@code configOverride} to {@code node.configOverride} when they differ
	 *     ({@link PbBookUtil#mirrorSceneOntoNode}) - the page composition is the authority, the scene its
	 *     mirror (V3 §24, P4-10), and the node carries the copy the review views show and
	 *     {@code PbConfigUtil.mergeTiers} reads as the node tier;</li>
	 * <li>{@code scene.sceneNode} patched to the node when it is not already that node.</li>
	 * </ol>
	 * Every write is a PATCH as the request user; a failed write is a 500 naming it, never silent.
	 */
	private static BaseRecord ensureChapBookPageNode(BaseRecord user, BaseRecord book, BaseRecord workflow, BaseRecord scene) {
		String sceneOid = scene.get(FieldNames.FIELD_OBJECT_ID);
		Integer sceneIndex = scene.get(OlioFieldNames.FIELD_PB_SCENE_INDEX);
		int idx = (sceneIndex != null ? sceneIndex.intValue() : 0);
		String handle = PbPipelineUtil.landscapeHandle(sceneOid);
		BaseRecord node = ensurePlanNode(user, book, workflow, PbNodeTypeEnumType.LANDSCAPE, PbPipelineUtil.SCOPE_SCENE, sceneOid, handle, idx, "page").node();

		if(!PbBookUtil.mirrorSceneOntoNode(user, scene, node, book)) {
			throw new PictureBookException(500, "Failed to mirror the page prompt / config override onto node " + handle);
		}

		BaseRecord sceneNodeRef = scene.get(OlioFieldNames.FIELD_PB_SCENE_NODE);
		Long linked = (sceneNodeRef != null ? sceneNodeRef.get(FieldNames.FIELD_ID) : null);
		Long nodeId = node.get(FieldNames.FIELD_ID);
		if(linked == null || !linked.equals(nodeId)) {
			BaseRecord patch = PbGraphUtil.patchOf(scene, OlioModelNames.MODEL_PB_SCENE, OlioFieldNames.FIELD_PB_SCENE_NODE);
			try {
				patch.set(OlioFieldNames.FIELD_PB_SCENE_NODE, node);
			}
			catch(FieldException | ValueException | ModelNotFoundException e) {
				throw new PictureBookException(500, "Failed to assemble the sceneNode patch: " + e.getMessage());
			}
			if(IOSystem.getActiveContext().getAccessPoint().update(user, patch) == null) {
				throw new PictureBookException(500, "Failed to link page " + idx + " to node " + handle);
			}
		}
		/// Re-read so the caller sees the mirrored fields and the current status / pin, not the pre-patch copy.
		BaseRecord fresh = PbGraphUtil.readNode(user, node.get(FieldNames.FIELD_OBJECT_ID), PbGraphUtil.orgId(node));
		return (fresh != null ? fresh : node);
	}

	/**
	 * The book's workflow, created on first use (P2-5): a plain PictureBook whose scenes were planned but never
	 * generated has none, and the first render-plan execution is the natural moment to add it. Reached only
	 * after the gates, so the create is an authorized write by the book's updater.
	 */
	private static BaseRecord ensureWorkflow(BaseRecord user, BaseRecord book) {
		String slug = book.get(OlioFieldNames.FIELD_PB_SLUG);
		if(slug == null || slug.isBlank()) {
			throw new PictureBookException(500, "Book " + book.get(FieldNames.FIELD_OBJECT_ID) + " carries no slug");
		}
		BaseRecord workflow = PbGraphUtil.getCreateWorkflow(user, book, PbBookUtil.workflowGroupPath(slug));
		if(workflow == null) {
			throw new PictureBookException(500, "Failed to create the workflow for book " + slug);
		}
		return workflow;
	}

	/**
	 * The scene's RENDER_PLAN node (V3 §12, P2-5), created on first use: found by handle
	 * ({@link PbPipelineUtil#renderPlanHandle} of the scene objectId - deterministic, so this is idempotent) or
	 * created with {@code scope=scene}, {@code scopeRef=} the scene objectId and {@code sceneIndex} / ordinal =
	 * the scene index. Unlike {@link #ensureChapBookPageNode} nothing is mirrored onto it and
	 * {@code scene.sceneNode} is left alone: the executor reads the scene and the plan is the record.
	 */
	private static BaseRecord ensureRenderPlanNode(BaseRecord user, BaseRecord book, BaseRecord workflow, BaseRecord scene) {
		return ensureRenderPlanNode(user, book, workflow, scene, null);
	}

	/**
	 * {@link #ensureRenderPlanNode(BaseRecord, BaseRecord, BaseRecord, BaseRecord)}; {@code out}, when given,
	 * receives {@code nodeObjectId} and {@code nodeMaterialized} (whether this call created the node), the
	 * shape {@link #ensureCompositionPlanNode} reports.
	 */
	private static BaseRecord ensureRenderPlanNode(BaseRecord user, BaseRecord book, BaseRecord workflow, BaseRecord scene,
			Map<String, Object> out) {
		String sceneOid = scene.get(FieldNames.FIELD_OBJECT_ID);
		Integer sceneIndex = scene.get(OlioFieldNames.FIELD_PB_SCENE_INDEX);
		int idx = (sceneIndex != null ? sceneIndex.intValue() : 0);
		String handle = PbPipelineUtil.renderPlanHandle(sceneOid);
		Ensured e = ensurePlanNode(user, book, workflow, PbNodeTypeEnumType.RENDER_PLAN, PbPipelineUtil.SCOPE_SCENE, sceneOid, handle, idx, "render-plan");
		BaseRecord fresh = PbGraphUtil.readNode(user, e.node().get(FieldNames.FIELD_OBJECT_ID), PbGraphUtil.orgId(e.node()));
		BaseRecord node = (fresh != null ? fresh : e.node());
		if(out != null) {
			out.put("nodeObjectId", node.get(FieldNames.FIELD_OBJECT_ID));
			out.put("nodeMaterialized", Boolean.valueOf(e.created()));
		}
		return node;
	}

	/**
	 * The RENDER_PLAN node of a cover-type composition (V3 §40, P9-2), created on first use: found by handle
	 * ({@link PbPipelineUtil#compositionPlanHandle} of the composition objectId - deterministic, so this is
	 * idempotent) or created with {@code scope=composition}, {@code scopeRef=} the composition objectId and
	 * ordinal 0 (a cover has no scene index). Nothing is mirrored onto it: the executor reads the composition and
	 * the plan is the record. {@code out}, when given, receives {@code nodeObjectId} and {@code nodeMaterialized}.
	 * Package-private for the P9-2 executor test; the P9-3 render route is its caller.
	 */
	static BaseRecord ensureCompositionPlanNode(BaseRecord user, BaseRecord book, BaseRecord workflow, BaseRecord composition,
			Map<String, Object> out) {
		String compOid = composition.get(FieldNames.FIELD_OBJECT_ID);
		String handle = PbPipelineUtil.compositionPlanHandle(compOid);
		Ensured e = ensurePlanNode(user, book, workflow, PbNodeTypeEnumType.RENDER_PLAN, PbPipelineUtil.SCOPE_COMPOSITION, compOid, handle, 0, "composition-plan");
		BaseRecord fresh = PbGraphUtil.readNode(user, e.node().get(FieldNames.FIELD_OBJECT_ID), PbGraphUtil.orgId(e.node()));
		BaseRecord node = (fresh != null ? fresh : e.node());
		if(out != null) {
			out.put("nodeObjectId", node.get(FieldNames.FIELD_OBJECT_ID));
			out.put("nodeMaterialized", Boolean.valueOf(e.created()));
		}
		return node;
	}

	/** What {@link #ensurePlanNode} found or made: the node as found / created (not re-read) and whether it was created now. */
	private record Ensured(BaseRecord node, boolean created) {}

	/**
	 * Find-or-create of one node by its deterministic {@code handle} (P9-2; the shape every ensure*Node shares):
	 * found by handle in {@code workflow}, else added as {@code type} in the book's workflow group at
	 * {@code ordinal} and patched with {@code scope} / {@code scopeRef} / {@code ordinal} as its sceneIndex. Reached
	 * only after the gates, so the create is an authorized write by the book's updater; a failed create or scope
	 * patch is a 500 naming {@code what} and the handle, never silent.
	 */
	private static Ensured ensurePlanNode(BaseRecord user, BaseRecord book, BaseRecord workflow, PbNodeTypeEnumType type,
			String scope, String scopeRef, String handle, int ordinal, String what) {
		BaseRecord node = PbPipelineUtil.findNodeByHandle(user, workflow, handle);
		if(node != null) {
			return new Ensured(node, false);
		}
		String slug = book.get(OlioFieldNames.FIELD_PB_SLUG);
		node = PbGraphUtil.addNode(user, workflow, handle, type, PbBookUtil.workflowGroupPath(slug), ordinal);
		if(node == null) {
			throw new PictureBookException(500, "Failed to create the " + what + " node " + handle);
		}
		if(!PbPipelineUtil.patchNodeScope(user, workflow, node, scope, scopeRef, ordinal)) {
			throw new PictureBookException(500, "Failed to record the " + scope + " scope on node " + handle);
		}
		return new Ensured(node, true);
	}

	/**
	 * Request cooperative cancellation of a render run (V3 §21, P1-6).
	 * <p>
	 * The run is addressed through the book: 404 unless the caller can read the book and the run is a run
	 * of that book's workflow; 403 unless the caller may update the book (cancelling is a write to the run
	 * and its nodes). The cancel flips the job's own token ({@link PbRunCancelRegistry}); an in-flight LLM
	 * stream is aborted, an in-flight SD call runs to completion and its bytes are discarded, and the run
	 * closes CANCELLED at the next stage boundary - this call returns before that happens, so the caller
	 * reads the run (or polls the job) to see the terminal state.
	 * <p>
	 * A run this JVM is not executing cannot be cancelled from here: a run already terminal is a 409 naming
	 * its status; a RUNNING / PENDING run with no in-flight job in this process (another JVM's, or one
	 * orphaned by a restart) is a 409 too, telling the caller it is waiting on restart recovery (P1-7).
	 *
	 * @return {@code runObjectId}, {@code runStatus} as read before the cancel, {@code cancelRequested=true}
	 */
	public static Map<String, Object> cancelRun(BaseRecord user, String bookObjectId, String runObjectId) {
		BaseRecord book = requireBook(user, bookObjectId);
		requireBookUpdate(user, book, "cancel a run");
		BaseRecord workflow = requireWorkflow(user, book);
		BaseRecord run = requireRunOfBook(user, workflow, runObjectId);
		String runOid = run.get(FieldNames.FIELD_OBJECT_ID);
		PbRunStatusEnumType status = run.getEnum(OlioFieldNames.FIELD_PB_RUN_STATUS);
		boolean inFlight = (status == PbRunStatusEnumType.PENDING || status == PbRunStatusEnumType.RUNNING);
		if(!inFlight) {
			throw new PictureBookException(409, "Run " + run.get(FieldNames.FIELD_NAME) + " is " + status
				+ " and cannot be cancelled");
		}
		if(!PbRunCancelRegistry.cancel(runOid)) {
			if(PbRunCancelRegistry.peek(runOid) != null) {
				throw new PictureBookException(409, "Run " + run.get(FieldNames.FIELD_NAME) + " is already being cancelled");
			}
			throw new PictureBookException(409, "Run " + run.get(FieldNames.FIELD_NAME) + " is " + status
				+ " but no job for it is in flight in this process; it will be reconciled by restart recovery");
		}
		Map<String, Object> out = new LinkedHashMap<>();
		out.put("runObjectId", runOid);
		out.put("runStatus", status.name());
		out.put("cancelRequested", Boolean.TRUE);
		return out;
	}

	/**
	 * Read one run of a book (V3 §21, P1-7): the run row plus, per node of the workflow, its current
	 * status - what the Ux needs to show stage progress after the submitting page is gone and to offer
	 * "Resume" on an INTERRUPTED run.
	 * <p>
	 * 404 unless the caller can read the book and the run belongs to the book's workflow. No update grant
	 * is needed: this is a read. {@code inFlightInThisProcess} says whether a job for the run exists in
	 * this JVM right now; {@code resumable} is the exact predicate {@link #resumeRun} applies (INTERRUPTED
	 * with a recorded execution set), so a client that keys "Resume" on it never gets a 409 it could have
	 * predicted. The node list is one read ({@link PbGraphUtil#nodesById}), not one per requested id.
	 */
	public static Map<String, Object> getRun(BaseRecord user, String bookObjectId, String runObjectId) {
		BaseRecord book = requireBook(user, bookObjectId);
		BaseRecord workflow = requireWorkflow(user, book);
		BaseRecord run = requireRunOfBook(user, workflow, runObjectId);
		return runDto(user, workflow, run);
	}

	/**
	 * Resume an INTERRUPTED run (V3 §21, P1-7) by submitting a new one for its {@code requestedNodeIds};
	 * see {@link PbRenderJobUtil#resume} for what is reused and refused.
	 * <p>
	 * Gate order: 404 book / workflow / run, 403 unless the caller may update the book (a resume renders),
	 * then 409 unless the run is INTERRUPTED, 409 when it carries no execution set (opened before P1-6),
	 * then the planner's own 409 (everything already current) / 429 / 500.
	 */
	public static Map<String, Object> resumeRun(BaseRecord user, String bookObjectId, String runObjectId,
			String sdApiType, String sdServer) {
		BaseRecord book = requireBook(user, bookObjectId);
		requireBookUpdate(user, book, "resume a run");
		BaseRecord workflow = requireWorkflow(user, book);
		BaseRecord run = requireRunOfBook(user, workflow, runObjectId);
		/// A resume is a NEW admission (the interrupted run's switches were checked when it was first submitted).
		requireServiceFor(user, (run.hasField(OlioFieldNames.FIELD_PB_CHAT_CONFIG) ? run.get(OlioFieldNames.FIELD_PB_CHAT_CONFIG) : null), ServerConfigUtil.SERVER_LLM, ServerConfigUtil.SERVER_SD);
		return PbRenderJobUtil.resume(user, book, workflow, run, sdApiType, sdServer);
	}

	private static Map<String, Object> runDto(BaseRecord user, BaseRecord workflow, BaseRecord run) {
		String runOid = run.get(FieldNames.FIELD_OBJECT_ID);
		PbRunStatusEnumType status = run.getEnum(OlioFieldNames.FIELD_PB_RUN_STATUS);
		List<Long> requested = PbRenderJobUtil.requestedNodeIdsOf(run);
		Map<String, Object> out = new LinkedHashMap<>();
		out.put("runObjectId", runOid);
		out.put("name", run.get(FieldNames.FIELD_NAME));
		out.put("runStatus", (status != null ? status.name() : null));
		/// ZonedDateTime is not serializable by JSONUtil.exportObject (no JavaTimeModule): a raw value makes
		/// the whole DTO export null and the route answer 200 with an empty body.
		Object startedAt = run.get(OlioFieldNames.FIELD_PB_STARTED_AT);
		Object completedAt = run.get(OlioFieldNames.FIELD_PB_COMPLETED_AT);
		out.put("startedAt", (startedAt != null ? startedAt.toString() : null));
		out.put("completedAt", (completedAt != null ? completedAt.toString() : null));
		out.put("requestedNodeIds", requested);
		out.put("executedNodeCount", run.get(OlioFieldNames.FIELD_PB_EXECUTED_NODE_COUNT));
		out.put("failedNodeCount", run.get(OlioFieldNames.FIELD_PB_FAILED_NODE_COUNT));
		out.put("error", run.get(OlioFieldNames.FIELD_PB_ERROR));
		out.put("inFlightInThisProcess", Boolean.valueOf(runOid != null && PbRunCancelRegistry.peek(runOid) != null));
		out.put("jobId", (runOid != null ? PbRunCancelRegistry.jobIdOf(runOid) : null));
		out.put("resumable", Boolean.valueOf(status == PbRunStatusEnumType.INTERRUPTED && !requested.isEmpty()));
		/// §6.C 226 a: which chatConfig the run was opened with ({objectId, name}); absent when it names none.
		Map<String, Object> cfgRef = PbGraphUtil.chatConfigRef(run);
		if(cfgRef != null) {
			out.put("chatConfig", cfgRef);
		}
		List<Map<String, Object>> nodes = new ArrayList<>();
		Map<Long, BaseRecord> byId = PbGraphUtil.nodesById(user, workflow);
		for(Long id : requested) {
			BaseRecord node = byId.get(id);
			Map<String, Object> n = new LinkedHashMap<>();
			n.put("nodeId", id);
			if(node != null) {
				n.put("nodeObjectId", node.get(FieldNames.FIELD_OBJECT_ID));
				n.put("handle", node.get(OlioFieldNames.FIELD_PB_HANDLE));
				Object ns = node.get(OlioFieldNames.FIELD_PB_NODE_STATUS);
				n.put("nodeStatus", (ns != null ? String.valueOf(ns) : null));
			}
			else {
				n.put("nodeStatus", "MISSING");
			}
			nodes.add(n);
		}
		out.put("nodes", nodes);
		return out;
	}

	/** A scene readable by {@code user} that belongs to {@code book}; 404 otherwise. */
	private static BaseRecord requireSceneOfBook(BaseRecord user, BaseRecord book, String sceneObjectId) {
		if(sceneObjectId == null || sceneObjectId.isBlank()) {
			throw new PictureBookException(400, "A scene objectId is required");
		}
		BaseRecord scene = PbBookUtil.readScene(user, sceneObjectId, orgOf(user));
		BaseRecord sceneBook = (scene != null ? scene.get(OlioFieldNames.FIELD_PB_BOOK) : null);
		Long sceneBookId = (sceneBook != null ? sceneBook.get(FieldNames.FIELD_ID) : null);
		Long bookId = book.get(FieldNames.FIELD_ID);
		if(scene == null || sceneBookId == null || !sceneBookId.equals(bookId)) {
			throw new PictureBookException(404, "Scene " + sceneObjectId + " not found in this book");
		}
		return scene;
	}

	/** A run readable by {@code user} that belongs to {@code workflow}; 404 otherwise. */
	private static BaseRecord requireRunOfBook(BaseRecord user, BaseRecord workflow, String runObjectId) {
		if(runObjectId == null || runObjectId.isBlank()) {
			throw new PictureBookException(400, "A run objectId is required");
		}
		BaseRecord run = PbGraphUtil.readRun(user, runObjectId, orgOf(user));
		BaseRecord runWorkflow = (run != null ? run.get(OlioFieldNames.FIELD_PB_WORKFLOW) : null);
		Long runWorkflowId = (runWorkflow != null ? runWorkflow.get(FieldNames.FIELD_ID) : null);
		Long workflowId = workflow.get(FieldNames.FIELD_ID);
		if(run == null || runWorkflowId == null || !runWorkflowId.equals(workflowId)) {
			throw new PictureBookException(404, "Run " + runObjectId + " not found in this book");
		}
		return run;
	}

	/** Pin or unpin a node. A pinned node's artifact is not replaced by a regeneration. */
	public static Map<String, Object> setPinned(BaseRecord user, String bookObjectId, String nodeObjectId,
			boolean pinned) {
		BaseRecord book = requireBook(user, bookObjectId);
		BaseRecord workflow = requireWorkflow(user, book);
		BaseRecord node = requireNodeOfBook(user, workflow, nodeObjectId);

		if(!PbGraphUtil.setPinned(user, node, pinned)) {
			throw new PictureBookException(500, "Failed to " + (pinned ? "pin" : "unpin") + " node "
				+ node.get(OlioFieldNames.FIELD_PB_HANDLE));
		}
		Map<String, Object> out = new LinkedHashMap<>();
		out.put("nodeObjectId", node.get(FieldNames.FIELD_OBJECT_ID));
		out.put("handle", node.get(OlioFieldNames.FIELD_PB_HANDLE));
		out.put("pinned", Boolean.valueOf(pinned));
		return out;
	}

	/**
	 * Enrol users in a book, in both tiers, through {@code PbSharingUtil.shareBook}.
	 * <p>
	 * The book is resolved from its objectId here, so the caller cannot name a slug it never authorized;
	 * {@code shareBook}'s own authorization ({@code OlioContext.register}, the book <b>Admin</b> tier) is
	 * what decides. Measured in phase 2c and worth restating because it surprises: <b>a book Writer cannot
	 * enrol anyone</b> - it takes the org admin or an explicit Admin grant.
	 * <p>
	 * Per-target outcomes are reported individually. A partial success is the truth when three names are
	 * submitted and the second is not a user, and collapsing that into one boolean would hide it.
	 */
	public static Map<String, Object> addMembers(BaseRecord user, String dataPath, String bookObjectId,
			List<String> userNames, boolean asAdmin) {
		BaseRecord book = requireBook(user, bookObjectId);
		String slug = book.get(OlioFieldNames.FIELD_PB_SLUG);
		if(slug == null) {
			throw new PictureBookException(500, "Book " + bookObjectId + " carries no slug");
		}
		if(userNames == null || userNames.isEmpty()) {
			throw new PictureBookException(400, "At least one user name is required");
		}

		long orgId = orgOf(user);
		List<Map<String, Object>> results = new ArrayList<>();
		int enrolled = 0;
		for(String name : userNames) {
			Map<String, Object> r = new LinkedHashMap<>();
			r.put("userName", name);
			BaseRecord target = IOSystem.getActiveContext().getFactory().findUser(name, orgId);
			if(target == null) {
				r.put("enrolled", Boolean.FALSE);
				r.put("error", "No such user in this organization");
				results.add(r);
				continue;
			}
			try {
				boolean ok = PbSharingUtil.shareBook(user, target, dataPath, slug, asAdmin);
				r.put("enrolled", Boolean.valueOf(ok));
				if(ok) {
					enrolled++;
				}
			}
			catch(PictureBookException e) {
				/// Reported, not swallowed and not fatal to the other targets. shareBook is both-or-fail per
				/// target, so a throw here means THAT target is not enrolled in either tier - except for the
				/// case its own message names, where the book tier landed and the universe tier did not.
				r.put("enrolled", Boolean.FALSE);
				r.put("status", Integer.valueOf(e.getStatus()));
				r.put("error", e.getMessage());
			}
			results.add(r);
		}

		Map<String, Object> out = new LinkedHashMap<>();
		out.put("bookObjectId", book.get(FieldNames.FIELD_OBJECT_ID));
		out.put("slug", slug);
		out.put("asAdmin", Boolean.valueOf(asAdmin));
		out.put("enrolled", Integer.valueOf(enrolled));
		out.put("requested", Integer.valueOf(userNames.size()));
		out.put("results", results);
		return out;
	}

	/**
	 * Get-or-create the series for {@code seriesSlug} and return the two objectIds the N-series client
	 * needs to launch per-chapter creation: the series objectId and its ONE shared world's objectId
	 * (every chapter's {@code book.world} = this series' {@code universe}).
	 * <p>
	 * <b>All resolution and authorization live in {@link PbSeriesUtil#getCreateSeries}.</b> This is the
	 * DTO seam only: it calls that get-or-create and projects the two objectIds off the returned series
	 * record (re-read as the acting user through {@code AccessPoint}). The acting {@code user} is passed
	 * straight through — {@code getCreateSeries} resolves the olio principal ITSELF for the privileged
	 * writes (the series row in the universe's Read-only Book group, and the {@code universe} link) and
	 * then re-reads as the caller to prove the universe Read grant landed. Service7 neither knows nor
	 * assumes the olio principal.
	 * <p>
	 * <b>Get-or-create, therefore POST-only.</b> An existing readable series is returned as-is (so
	 * chapter 2+ reuses chapter 1's world instead of colliding with it), but the create branch performs
	 * privileged writes — so this must never be reachable from a GET/read handler.
	 *
	 * @return {@code { seriesObjectId, worldObjectId }}; {@code worldObjectId} is the shared series
	 *         world ({@code universe} FK), or null if somehow unlinked.
	 */
	public static Map<String, Object> createSeries(BaseRecord user, String dataPath, String seriesSlug, String title) {
		if(user == null) {
			throw new PictureBookException(401, "No authenticated principal");
		}
		BaseRecord series = PbSeriesUtil.getCreateSeries(user, dataPath, seriesSlug, title);
		Map<String, Object> out = new LinkedHashMap<>();
		out.put("seriesObjectId", series.get(FieldNames.FIELD_OBJECT_ID));
		out.put("worldObjectId", fkObjectId(series, OlioFieldNames.FIELD_PB_UNIVERSE, null));
		return out;
	}

	/**
	 * Create the next chapter of a series (or a standalone book when no series is given), persisting the
	 * chapter's linkage and source provenance and, optionally, seeding its shadow cast from the series
	 * baseline.
	 * <p>
	 * <b>World creation goes through {@link PbBookUtil#createBook(BaseRecord, String, String, String,
	 * BaseRecord, Integer)}, never hand-rolled here.</b> When {@code seriesObjectId} is given the chapter
	 * shares the series' ONE world ({@code book.world = series.universe}) and carries its {@code series} FK
	 * and {@code chapter} ordinal - no per-chapter world is created (Q6). When it is absent the unchanged
	 * 4-arg {@code createBook} makes a standalone book with its own world, exactly as before.
	 * <p>
	 * <b>Source provenance (Q8).</b> {@code sourceDataObjectId} links the chapter to the manuscript
	 * ({@code data.data}) it was cut from; {@code sourceRange} narrows that to one span
	 * ({@code startOffset}/{@code endOffset}/{@code title}) as a dedicated {@code olio.pb.sourceRange}
	 * sub-record. {@code createBook} sets neither, so both are patched onto the book here.
	 * <p>
	 * <b>Copy is REDIRECTED to the shadow model on the series path (Q6).</b> {@code copyRecordObjectIds}
	 * naming baseline {@code charPerson}s are cloned into the ONE series world's Population group and
	 * enrolled into this chapter's book-scoped shadow cast group, so each chapter gets its own overwritable
	 * shadow of a shared baseline. On the standalone path the legacy {@link PbSharingUtil#copyToChapter}
	 * (per-book membership, sub-record re-homing into the chapter's own world) is used unchanged, honouring
	 * §3.5's COPY-not-reference choice so deleting one book never destroys another's data.
	 */
	public static Map<String, Object> createChapter(BaseRecord user, String dataPath, String seriesObjectId,
			String fromBookObjectId, String toSlug, String toTitle, Integer chapter, String sourceDataObjectId,
			Map<String, Object> sourceRange, List<String> copyRecordObjectIds, String copyRecordModel) {
		if(toSlug == null || toSlug.trim().length() == 0) {
			throw new PictureBookException(400, "A slug is required for the new chapter");
		}
		long orgId = orgOf(user);

		/// The series this chapter belongs to, when given. Read as the ACTING user through AccessPoint - a
		/// series objectId the caller cannot read collapses to 404, never a leak. createBook does the
		/// entitlement check itself; this only proves the series is real and visible.
		BaseRecord series = null;
		if(seriesObjectId != null && seriesObjectId.trim().length() > 0) {
			series = PbSeriesUtil.readSeries(user, seriesObjectId.trim(), orgId);
			if(series == null) {
				throw new PictureBookException(404, "Series not found: " + seriesObjectId);
			}
		}

		/// null/empty fromBookObjectId means "no explicit predecessor". A non-null value must be readable;
		/// it is recorded as provenance (and, on the standalone path, gates the copy membership check) - the
		/// series FK is the real chapter linkage now.
		BaseRecord fromBook = (fromBookObjectId != null && !fromBookObjectId.trim().isEmpty())
				? requireBook(user, fromBookObjectId) : null;
		String fromSlug = (fromBook != null ? (String) fromBook.get(OlioFieldNames.FIELD_PB_SLUG) : null);

		PbBookUtil.requireSlugFree(user, toSlug, orgId);

		/// The manuscript this chapter is cut from, when given. Read as the acting user so canRead applies -
		/// linking a chapter to a document the caller cannot read is a 404, not a silent FK.
		BaseRecord sourceData = null;
		if(sourceDataObjectId != null && sourceDataObjectId.trim().length() > 0) {
			sourceData = IOSystem.getActiveContext().getAccessPoint()
				.findByObjectId(user, ModelNames.MODEL_DATA, sourceDataObjectId.trim());
			if(sourceData == null) {
				throw new PictureBookException(404, "Source document not found: " + sourceDataObjectId);
			}
		}

		String title = (toTitle != null && toTitle.trim().length() > 0) ? toTitle : toSlug;
		BaseRecord toBook = (series != null)
				? PbBookUtil.createBook(user, dataPath, toSlug, title, series, chapter)
				: PbBookUtil.createBook(user, dataPath, toSlug, title);
		if(toBook == null) {
			throw new PictureBookException(500, "Failed to create chapter '" + toSlug + "'");
		}

		/// Persist source provenance the creation path does not: the sourceData FK and, when a span is
		/// given, a dedicated sourceRange sub-record.
		persistSourceProvenance(user, orgId, toBook, sourceData, sourceRange);

		Map<String, Object> out = new LinkedHashMap<>();
		out.put("seriesObjectId", series != null ? series.get(FieldNames.FIELD_OBJECT_ID) : null);
		out.put("fromBookObjectId", fromBook != null ? fromBook.get(FieldNames.FIELD_OBJECT_ID) : null);
		out.put("fromSlug", fromSlug);
		out.put("bookObjectId", toBook.get(FieldNames.FIELD_OBJECT_ID));
		out.put("slug", toSlug);
		out.put("chapter", toBook.get(OlioFieldNames.FIELD_PB_CHAPTER));
		out.put("sourceDataObjectId", sourceData != null ? sourceData.get(FieldNames.FIELD_OBJECT_ID) : null);
		out.put("copied", Integer.valueOf(0));

		if(copyRecordObjectIds == null || copyRecordObjectIds.isEmpty()) {
			return out;
		}
		if(copyRecordModel == null || copyRecordModel.trim().length() == 0) {
			throw new PictureBookException(400, "copyRecordModel is required when copyRecordObjectIds is given"
				+ " - the destination group depends on the model");
		}

		BookContext toCtx = PbBookUtil.openBookContext(user, toBook);
		if(toCtx == null) {
			throw new PictureBookException(500, "Chapter '" + toSlug + "' has no assemblable world to copy into");
		}

		List<BaseRecord> sources = new ArrayList<>();
		for(String oid : copyRecordObjectIds) {
			BaseRecord src = IOSystem.getActiveContext().getAccessPoint().findByObjectId(user, copyRecordModel, oid);
			if(src == null) {
				throw new PictureBookException(404, "Cannot copy " + copyRecordModel + " " + oid
					+ " - not found or not readable");
			}
			sources.add(src);
		}

		List<BaseRecord> copies;
		if(series != null) {
			/// SERIES PATH (Q6): seed this chapter's SHADOW cast from the baseline. Only charPerson is a cast
			/// member; the shadow clones land in the ONE series world's Population group (not a fresh per-book
			/// world) and are tagged by this chapter's book-scoped shadow cast group. Overwriting a shadow
			/// later, or deleting this chapter, touches only these tagged clones - never the baseline and
			/// never another chapter's shadows.
			if(!OlioModelNames.MODEL_CHAR_PERSON.equals(copyRecordModel)) {
				throw new PictureBookException(400, "Only " + OlioModelNames.MODEL_CHAR_PERSON
					+ " may be seeded as chapter shadows on a series chapter; got " + copyRecordModel);
			}
			/// The series world's baseline Population group path is the anchor for this chapter's shadow
			/// character group (a SIBLING of it). Shadows must NOT land in Population itself: a baseline
			/// character and its per-chapter shadows share the same load-bearing name by design, so the
			/// (name, groupId, organizationId) constraint would collide (Defect 1).
			String populationPath = toCtx.getGroupPath("population");
			if(populationPath == null) {
				throw new PictureBookException(500,
					"The series world has no population group to anchor the chapter shadow group");
			}
			BaseRecord seriesWorld = series.get(OlioFieldNames.FIELD_PB_UNIVERSE);
			String seriesSlug = (seriesWorld != null ? (String) seriesWorld.get(FieldNames.FIELD_NAME) : null);
			if(seriesSlug == null) {
				throw new PictureBookException(500, "The series' shared world has no name to scope the cast group by");
			}
			/// The chapter's own shadow character group: distinct groupId (no name collision), names
			/// preserved, inside the series world's group tree, granted to the series role pair and proven
			/// readable by the creator. The shadow clones and their re-homed render-state sub-records land
			/// here; the book-scoped shadow cast group only TAGS them by chapter.
			BaseRecord shadowCharGroup = PbBookUtil.getCreateChapterShadowCharGroup(user, seriesSlug,
				populationPath, toSlug, orgId);
			BaseRecord shadowCast = PbCastUtil.getCreateShadowCastGroup(user, toBook, toSlug,
				PbBookUtil.bookGroupPath(seriesSlug), orgId);
			copies = PbSharingUtil.copyToChapterShadow(user, sources, shadowCharGroup, shadowCast, null, null, null);
		}
		else {
			/// STANDALONE PATH: unchanged legacy copy into the chapter's OWN world, keyed by the model's world
			/// group and gated by per-book membership of both slugs.
			String destField = PbSubRecordUtil.WORLD_GROUP_FIELD.get(copyRecordModel);
			BaseRecord destGroup = (destField != null ? toCtx.getGroup(destField) : null);
			if(destGroup == null) {
				throw new PictureBookException(400, "No chapter destination group is declared for " + copyRecordModel
					+ " - copyable models are " + PbSubRecordUtil.WORLD_GROUP_FIELD.keySet());
			}
			copies = PbSharingUtil.copyToChapter(user, fromSlug, toSlug, sources, destGroup, null, null, null);
		}

		out.put("copied", Integer.valueOf(copies.size()));
		List<String> copiedIds = new ArrayList<>();
		for(BaseRecord c : copies) {
			copiedIds.add((String) c.get(FieldNames.FIELD_OBJECT_ID));
		}
		out.put("copiedObjectIds", copiedIds);
		return out;
	}

	// ─────────────────────────────── shadow-cast sync ops (Q6: recopy / merge) ───────────────────────────────

	/**
	 * <b>Recopy</b> a chapter's shadow cast from the series baseline: discard this chapter's shadow edits and
	 * reseed each shadow wholesale from its baseline counterpart (Q6 sync op "recopy"). The counterpart of
	 * {@link #mergeChapter}, which keeps the chapter's edits and only overlays shared attributes.
	 * <p>
	 * <b>Authorized as an UPDATE of the chapter, as the acting user.</b> {@link #requireBook} 404s a book the
	 * caller cannot read; {@code AuthorizationUtil.canUpdate} then gates the write so a read-but-not-update
	 * caller gets a 403 (mirrors {@code teardownBookWorld}'s {@code canDelete} gate).
	 * <p>
	 * <b>Clear then reseed, both scoped to THIS chapter's slug.</b> The clear reuses
	 * {@code PictureBookUtil.dropChapterShadowGroups} - the exact teardown a chapter-delete runs (#3e) - so the
	 * series baseline and every OTHER chapter's shadows are untouched; the physical deletes run as the olio
	 * principal (the shadow records' owner). The reseed recreates the (now empty) shadow character and cast
	 * groups and calls {@link PbSharingUtil#copyToChapterShadow}, exactly as first-time seeding does in
	 * {@link #createChapter}.
	 * <p>
	 * <b>Reseeds the chapter's CURRENT cast, by name.</b> Only baseline characters whose name matches an
	 * existing shadow are reseeded, so recopy rebuilds the cast this chapter had rather than pulling in
	 * characters it never included. When the chapter has no shadows yet, the whole baseline is seeded
	 * (first-time semantics). Scene-to-character links resolve BY NAME at render time, so reseeding the same
	 * names auto-relinks the chapter's scenes - no participation is re-pointed.
	 *
	 * @return {bookObjectId, slug, seriesObjectId, recopied (count), recopiedObjectIds}
	 */
	public static Map<String, Object> recopyChapter(BaseRecord user, String bookObjectId) {
		BaseRecord book = requireBook(user, bookObjectId);
		long orgId = orgOf(user);
		PolicyResponseType prr = IOSystem.getActiveContext().getAuthorizationUtil().canUpdate(user, user, PbBookUtil.authorizingView(book));
		if(prr == null || prr.getType() != PolicyResponseEnumType.PERMIT) {
			throw new PictureBookException(403, "Not authorized to recopy this chapter's cast");
		}

		SeriesScope scope = requireSeriesScope(user, book, orgId);

		/// The baseline cast and its members - the canonical characters to reseed from.
		BaseRecord baselineCast = PbCastUtil.findCastGroup(user, PbCastUtil.baselineCastGroupName(scope.seriesSlug),
			scope.castGroupPath, orgId);
		if(baselineCast == null) {
			throw new PictureBookException(404, "The series has no baseline cast to recopy from");
		}
		List<BaseRecord> baselineMembers = PbCastUtil.listCastMembers(user, baselineCast);
		if(baselineMembers.isEmpty()) {
			throw new PictureBookException(404, "The series baseline cast is empty; nothing to recopy");
		}

		/// Capture the names of THIS chapter's current shadows BEFORE the clear so the reseed restores exactly
		/// the same cast (and no more). Read now - after dropChapterShadowGroups the shadow cast is gone.
		Set<String> keepNames = new HashSet<>();
		BaseRecord shadowCast = PbCastUtil.findCastGroup(user, PbCastUtil.shadowCastGroupName(scope.slug),
			scope.castGroupPath, orgId);
		if(shadowCast != null) {
			for(BaseRecord m : PbCastUtil.listCastMembers(user, shadowCast)) {
				String nm = m.get(FieldNames.FIELD_NAME);
				if(nm != null && nm.trim().length() > 0) {
					keepNames.add(nm.trim().toLowerCase());
				}
			}
		}

		/// Select baseline members to reseed: those matching an existing shadow (rebuild the current cast), or
		/// the whole baseline when the chapter has no shadows yet (first-time seed).
		List<BaseRecord> toSeed = new ArrayList<>();
		for(BaseRecord b : baselineMembers) {
			String nm = b.get(FieldNames.FIELD_NAME);
			String key = (nm != null ? nm.trim().toLowerCase() : null);
			if(keepNames.isEmpty() || (key != null && keepNames.contains(key))) {
				toSeed.add(b);
			}
		}
		if(toSeed.isEmpty()) {
			throw new PictureBookException(404, "No baseline characters match this chapter's cast; nothing to recopy");
		}

		/// Clear this chapter's existing shadows as the olio principal, scoped to THIS chapter's slug - the same
		/// teardown a chapter delete runs. Leaves the shared Population group and baseline intact.
		BaseRecord olioUser = IOSystem.getActiveContext().getFactory().findUser(OlioContext.OLIO_USER_NAME, orgId);
		if(olioUser == null) {
			throw new PictureBookException(500, "No olio principal in organization " + orgId);
		}
		if(!PictureBookUtil.dropChapterShadowGroups(olioUser, book, scope.slug, orgId)) {
			throw new PictureBookException(500,
				"Failed to clear this chapter's existing shadows before recopy; see server log");
		}

		/// Recreate the (now empty) shadow character + cast groups and reseed from baseline, exactly as
		/// first-time seeding does in createChapter's series path.
		BookContext ctx = PbBookUtil.openBookContext(user, book);
		if(ctx == null) {
			throw new PictureBookException(500, "This chapter has no assemblable world to reseed shadows into");
		}
		String populationPath = ctx.getGroupPath("population");
		if(populationPath == null) {
			throw new PictureBookException(500,
				"The series world has no population group to anchor the chapter shadow group");
		}
		BaseRecord shadowCharGroup = PbBookUtil.getCreateChapterShadowCharGroup(user, scope.seriesSlug,
			populationPath, scope.slug, orgId);
		BaseRecord newShadowCast = PbCastUtil.getCreateShadowCastGroup(user, book, scope.slug, scope.castGroupPath, orgId);
		List<BaseRecord> copies = PbSharingUtil.copyToChapterShadow(user, toSeed, shadowCharGroup, newShadowCast,
			null, null, null);
		/// Shadows were deleted and re-created: whatever the book's scan knew about its bound records is gone.
		PbStaleUtil.touchBook(user, book);

		Map<String, Object> out = new LinkedHashMap<>();
		out.put("bookObjectId", book.get(FieldNames.FIELD_OBJECT_ID));
		out.put("slug", scope.slug);
		out.put("seriesObjectId", scope.series.get(FieldNames.FIELD_OBJECT_ID));
		out.put("recopied", Integer.valueOf(copies.size()));
		List<String> ids = new ArrayList<>();
		for(BaseRecord c : copies) {
			ids.add((String) c.get(FieldNames.FIELD_OBJECT_ID));
		}
		out.put("recopiedObjectIds", ids);
		return out;
	}

	/**
	 * <b>Merge</b> series baseline updates into a chapter's existing shadows: pull the baseline's shared scalar
	 * attributes into each shadow while KEEPING the chapter's own overrides - apparel, state/pose, narrative,
	 * portrait (Q6 sync op "merge"). The non-destructive counterpart of {@link #recopyChapter}.
	 * <p>
	 * <b>Authorized as an UPDATE of the chapter, as the acting user</b> (same gate as {@link #recopyChapter}).
	 * The pull itself is {@link PbSharingUtil#mergeChapterShadows}, which matches shadow to baseline by name,
	 * overwrites only non-null baseline scalars, and leaves every foreign/nested override standing. Nothing is
	 * cleared or re-created, and no scene link is re-pointed (the shadow keeps its identity and name).
	 *
	 * @return {bookObjectId, slug, seriesObjectId, merged (count)}
	 */
	public static Map<String, Object> mergeChapter(BaseRecord user, String bookObjectId) {
		BaseRecord book = requireBook(user, bookObjectId);
		long orgId = orgOf(user);
		PolicyResponseType prr = IOSystem.getActiveContext().getAuthorizationUtil().canUpdate(user, user, PbBookUtil.authorizingView(book));
		if(prr == null || prr.getType() != PolicyResponseEnumType.PERMIT) {
			throw new PictureBookException(403, "Not authorized to merge this chapter's cast");
		}

		SeriesScope scope = requireSeriesScope(user, book, orgId);

		BaseRecord baselineCast = PbCastUtil.findCastGroup(user, PbCastUtil.baselineCastGroupName(scope.seriesSlug),
			scope.castGroupPath, orgId);
		if(baselineCast == null) {
			throw new PictureBookException(404, "The series has no baseline cast to merge from");
		}
		BaseRecord shadowCast = PbCastUtil.findCastGroup(user, PbCastUtil.shadowCastGroupName(scope.slug),
			scope.castGroupPath, orgId);
		if(shadowCast == null) {
			throw new PictureBookException(404, "This chapter has no shadow cast to merge into; seed it first");
		}
		List<BaseRecord> baselineMembers = PbCastUtil.listCastMembers(user, baselineCast);
		List<BaseRecord> shadowMembers = PbCastUtil.listCastMembers(user, shadowCast);
		int merged = PbSharingUtil.mergeChapterShadows(user, shadowMembers, baselineMembers);
		if(merged > 0) {
			/// List results may carry schema only on the first element; the members are charPersons by construction.
			for(BaseRecord s : shadowMembers) {
				PbStaleUtil.touch(OlioModelNames.MODEL_CHAR_PERSON, s.get(FieldNames.FIELD_OBJECT_ID));
			}
		}

		Map<String, Object> out = new LinkedHashMap<>();
		out.put("bookObjectId", book.get(FieldNames.FIELD_OBJECT_ID));
		out.put("slug", scope.slug);
		out.put("seriesObjectId", scope.series.get(FieldNames.FIELD_OBJECT_ID));
		out.put("merged", Integer.valueOf(merged));
		return out;
	}

	/**
	 * The series-scoped facts both sync ops need, resolved once and validated: the book must be a series
	 * chapter (carry a {@code series} FK), the series must be readable, and the shared world must have a name.
	 * Mirrors {@code createChapter}'s series-path resolution so recopy/merge target exactly the groups seeding
	 * created.
	 */
	private static SeriesScope requireSeriesScope(BaseRecord user, BaseRecord book, long orgId) {
		BaseRecord seriesRef = book.get(OlioFieldNames.FIELD_PB_SERIES);
		if(seriesRef == null) {
			throw new PictureBookException(400,
				"This book is not a series chapter; there is no baseline cast to sync from");
		}
		String seriesObjectId = seriesRef.get(FieldNames.FIELD_OBJECT_ID);
		BaseRecord series = PbSeriesUtil.readSeries(user, seriesObjectId, orgId);
		if(series == null) {
			throw new PictureBookException(404, "The series this chapter belongs to is not readable");
		}
		String slug = book.get(OlioFieldNames.FIELD_PB_SLUG);
		if(slug == null || slug.trim().length() == 0) {
			throw new PictureBookException(500, "This chapter has no slug to scope its shadows by");
		}
		BaseRecord seriesWorld = series.get(OlioFieldNames.FIELD_PB_UNIVERSE);
		String seriesSlug = (seriesWorld != null ? (String) seriesWorld.get(FieldNames.FIELD_NAME) : null);
		if(seriesSlug == null) {
			throw new PictureBookException(500, "The series' shared world has no name to scope the cast group by");
		}
		SeriesScope scope = new SeriesScope();
		scope.series = series;
		scope.slug = slug;
		scope.seriesSlug = seriesSlug;
		scope.castGroupPath = PbBookUtil.bookGroupPath(seriesSlug);
		return scope;
	}

	/** Resolved series-scoped facts for a chapter sync op. */
	private static final class SeriesScope {
		private BaseRecord series;
		private String slug;
		private String seriesSlug;
		private String castGroupPath;
	}

	/**
	 * Patch the chapter's {@code sourceData} FK and, when a range is supplied, create and link a dedicated
	 * {@code olio.pb.sourceRange} sub-record (Q8).
	 * <p>
	 * The sourceRange is groupless provenance ({@code common.baseLight}); it is created owned by the acting
	 * user via {@code RecordUtil} (its FK is then read back through the authorized book projection) and its
	 * reference is patched onto the book as the acting user, PATCH-shaped (identity + name + only the fields
	 * being set) and result-asserted so a silent write failure cannot pass for success. Only the fields
	 * actually being set are included in the patch, so a range-only call never blanks an existing
	 * {@code sourceData} and vice versa.
	 */
	private static void persistSourceProvenance(BaseRecord user, long orgId, BaseRecord book,
			BaseRecord sourceData, Map<String, Object> sourceRange) {
		boolean haveRange = (sourceRange != null && !sourceRange.isEmpty());
		if(sourceData == null && !haveRange) {
			return;
		}

		BaseRecord rangeRec = null;
		if(haveRange) {
			try {
				rangeRec = RecordFactory.newInstance(OlioModelNames.MODEL_PB_SOURCE_RANGE);
				IOSystem.getActiveContext().getRecordUtil().applyOwnership(user, rangeRec, orgId);
				Object so = sourceRange.get(OlioFieldNames.FIELD_PB_START_OFFSET);
				Object eo = sourceRange.get(OlioFieldNames.FIELD_PB_END_OFFSET);
				if(so instanceof Number) {
					rangeRec.set(OlioFieldNames.FIELD_PB_START_OFFSET, Integer.valueOf(((Number) so).intValue()));
				}
				if(eo instanceof Number) {
					rangeRec.set(OlioFieldNames.FIELD_PB_END_OFFSET, Integer.valueOf(((Number) eo).intValue()));
				}
				Object rt = sourceRange.get(OlioFieldNames.FIELD_PB_TITLE);
				if(rt != null && rt.toString().trim().length() > 0) {
					rangeRec.set(OlioFieldNames.FIELD_PB_TITLE, rt.toString());
				}
				/// The span's own back-reference to the manuscript, when known - the book keeps its own
				/// sourceData FK too, but the range records which document its offsets index into.
				if(sourceData != null) {
					rangeRec.set(OlioFieldNames.FIELD_PB_SOURCE_DATA, sourceData);
				}
			}
			catch(FieldException | ValueException | ModelNotFoundException e) {
				throw new PictureBookException(500, "Failed to assemble the chapter source range: " + e.getMessage());
			}
			if(!IOSystem.getActiveContext().getRecordUtil().createRecord(rangeRec)) {
				throw new PictureBookException(500, "Failed to persist the chapter source range");
			}
		}

		List<String> patchFields = new ArrayList<>();
		if(sourceData != null) {
			patchFields.add(OlioFieldNames.FIELD_PB_SOURCE_DATA);
		}
		if(rangeRec != null) {
			patchFields.add(OlioFieldNames.FIELD_PB_SOURCE_RANGE);
		}
		BaseRecord patch = PbGraphUtil.patchOf(book, OlioModelNames.MODEL_PB_BOOK,
			patchFields.toArray(new String[0]));
		try {
			if(sourceData != null) {
				patch.set(OlioFieldNames.FIELD_PB_SOURCE_DATA, sourceData);
			}
			if(rangeRec != null) {
				patch.set(OlioFieldNames.FIELD_PB_SOURCE_RANGE, rangeRec);
			}
		}
		catch(FieldException | ValueException | ModelNotFoundException e) {
			throw new PictureBookException(500, "Failed to assemble the chapter source patch: " + e.getMessage());
		}
		if(IOSystem.getActiveContext().getAccessPoint().update(user, patch) == null) {
			throw new PictureBookException(500, "Chapter '" + book.get(OlioFieldNames.FIELD_PB_SLUG)
				+ "' was created but its source provenance could not be linked");
		}
	}

	/**
	 * Detect chapter boundaries in a manuscript ({@code data.data}) and return them as character-offset
	 * ranges shaped to feed {@link #createChapter}'s {@code sourceRange} argument (N3).
	 * <p>
	 * <b>Read-only.</b> Nothing is written. The manuscript is resolved as the ACTING user through
	 * {@code AccessPoint.find} - a manuscript uploaded by the user is user-owned, so it resolves under the
	 * caller's own PBAC and an objectId the caller cannot read collapses to a 404, never a leak. Text is
	 * extracted with the repo's bounded, content-type-aware office-doc path
	 * ({@link ChapBookUtil#extractPoemText(BaseRecord)}, which reads the byteStore via
	 * {@code ByteModelUtil.getValue} and routes to {@code DocumentUtil.readDocument(bytes, cap, ct)} - never
	 * a raw byteStore read and never Tika in Service7). Detection is the pure, side-effect-free
	 * {@link PbChapterBoundaryUtil#detectBoundaries(String)} (no DB, no embedding, unlike
	 * {@code VectorUtil.chunkByChapter}).
	 * <p>
	 * Returns one ordered map per range: {@code {startOffset, endOffset, title}} - exactly the shape the
	 * {@code POST /chapter} body's {@code sourceRange} accepts, so a chosen (or hand-edited) range can be
	 * handed straight back to {@link #createChapter}. {@code title} is {@code null} for a leading
	 * front-matter or no-heading range. An empty list means the document extracted to no usable text.
	 */
	public static List<Map<String, Object>> detectSourceBoundaries(BaseRecord user, String sourceDataObjectId) {
		if(user == null) {
			throw new PictureBookException(401, "No authenticated principal");
		}
		if(sourceDataObjectId == null || sourceDataObjectId.trim().length() == 0) {
			throw new PictureBookException(400, "A sourceDataObjectId is required");
		}
		long orgId = orgOf(user);

		/// Resolve the manuscript as the acting user so canRead applies. planMost(true) + no cache so the
		/// byteStore is populated with fresh bytes - a minimal findByObjectId projection would omit it.
		Query q = QueryUtil.createQuery(ModelNames.MODEL_DATA, FieldNames.FIELD_OBJECT_ID, sourceDataObjectId.trim());
		q.field(FieldNames.FIELD_ORGANIZATION_ID, orgId);
		q.planMost(true);
		q.setCache(false);
		BaseRecord data = IOSystem.getActiveContext().getAccessPoint().find(user, q);
		if(data == null) {
			throw new PictureBookException(404, "Source document not found: " + sourceDataObjectId);
		}

		/// Bounded, content-type-aware extraction (16MB cap, POI/Tika routing) - the repo's canonical
		/// office-doc text path. Throws PictureBookException(400) on unsupported type / extraction failure.
		String text = ChapBookUtil.extractPoemText(data);

		List<Map<String, Object>> out = new ArrayList<>();
		if(text == null || text.isBlank()) {
			return out;
		}
		for(PbChapterBoundaryUtil.ChapterRange r : PbChapterBoundaryUtil.detectBoundaries(text)) {
			Map<String, Object> m = new LinkedHashMap<>();
			m.put(OlioFieldNames.FIELD_PB_START_OFFSET, Integer.valueOf(r.getStartOffset()));
			m.put(OlioFieldNames.FIELD_PB_END_OFFSET, Integer.valueOf(r.getEndOffset()));
			m.put(OlioFieldNames.FIELD_PB_TITLE, r.getTitle());
			out.add(m);
		}
		return out;
	}

	// ─────────────────────────────── DTO assembly ───────────────────────────────

	/**
	 * Node summary with {@code status} taken from the book's drift scan (falling back to a per-node
	 * recompute when the scan does not know the node), plus the scan's stale entry fields
	 * ({@code reason}, {@code driftedBindings}, {@code affectedSceneIndexes}, {@code markPersisted}) when
	 * the node is in it.
	 */
	private static Map<String, Object> nodeSummary(BaseRecord user, BaseRecord node, BaseRecord book, PbStaleUtil.Scan scan) {
		Map<String, Object> m = new LinkedHashMap<>();
		m.put("objectId", node.get(FieldNames.FIELD_OBJECT_ID));
		m.put("handle", node.get(OlioFieldNames.FIELD_PB_HANDLE));
		m.put("nodeType", enumString(node, OlioFieldNames.FIELD_PB_NODE_TYPE));
		/// Whether POST .../node/{oid}/test has an executor for this type (PbNodeExecutor.EXECUTABLE_TYPES).
		/// The canvas only offers "Test" when this is true; otherwise the route answers 501.
		m.put("executable", Boolean.valueOf(PbNodeExecutor.isExecutable(node)));
		m.put("storedStatus", enumString(node, OlioFieldNames.FIELD_PB_NODE_STATUS));
		Long nodeId = node.get(FieldNames.FIELD_ID);
		PbNodeStatusEnumType status = (scan != null && nodeId != null ? scan.statuses.get(nodeId) : null);
		PbStaleUtil.Entry stale = (scan != null && nodeId != null ? scan.entries.get(nodeId) : null);
		if(stale != null) {
			/// The scan's view: a drifted or propagated node is STALE whatever the hash says.
			status = PbNodeStatusEnumType.STALE;
		}
		else if(status == null) {
			status = PbGraphUtil.recomputeStatus(user, node, book);
		}
		m.put("status", String.valueOf(status));
		if(stale != null) {
			m.put("reason", stale.reason);
			List<Map<String, Object>> drifted = new ArrayList<>();
			for(PbStaleUtil.DriftedRef d : stale.driftedBindings) {
				Map<String, Object> dm = new LinkedHashMap<>();
				dm.put("role", d.role);
				dm.put("refModel", d.refModel);
				dm.put("refObjectId", d.refObjectId);
				drifted.add(dm);
			}
			m.put("driftedBindings", drifted);
			m.put("affectedSceneIndexes", new ArrayList<>(stale.affectedSceneIndexes));
			m.put("markPersisted", Boolean.valueOf(stale.persisted));
		}
		m.put("pinned", node.get(OlioFieldNames.FIELD_PB_PINNED));
		m.put("ordinal", node.get(OlioFieldNames.FIELD_PB_ORDINAL));
		m.put("sceneIndex", node.get(OlioFieldNames.FIELD_PB_SCENE_INDEX));
		m.put("scope", node.get(OlioFieldNames.FIELD_PB_SCOPE));
		m.put("scopeRef", node.get(OlioFieldNames.FIELD_PB_SCOPE_REF));
		m.put("promptText", node.get(OlioFieldNames.FIELD_PB_PROMPT_TEXT));
		m.put("configOverride", node.get(OlioFieldNames.FIELD_PB_CONFIG_OVERRIDE));
		m.put("inputHash", node.get(OlioFieldNames.FIELD_PB_INPUT_HASH));
		m.put("configHash", node.get(OlioFieldNames.FIELD_PB_CONFIG_HASH));
		m.put("lastError", scrubHosts(node.get(OlioFieldNames.FIELD_PB_LAST_ERROR)));
		/// The int columns carry DDL default 0 and are read without wasNull (StatementUtil), so "never
		/// placed" is 0 on the wire, not null; null only when the node was projected without them.
		m.put("canvasX", node.get(OlioFieldNames.FIELD_PB_CANVAS_X, null));
		m.put("canvasY", node.get(OlioFieldNames.FIELD_PB_CANVAS_Y, null));
		m.put("canvasW", node.get(OlioFieldNames.FIELD_PB_CANVAS_W, null));
		m.put("canvasH", node.get(OlioFieldNames.FIELD_PB_CANVAS_H, null));
		return m;
	}

	private static Map<String, Object> edgeSummary(BaseRecord binding, BaseRecord consumer) {
		Map<String, Object> m = new LinkedHashMap<>();
		m.put("objectId", binding.get(FieldNames.FIELD_OBJECT_ID));
		m.put("consumerObjectId", consumer.get(FieldNames.FIELD_OBJECT_ID));
		m.put("role", binding.get(OlioFieldNames.FIELD_PB_ROLE));
		m.put("bindingOrdinal", binding.get(OlioFieldNames.FIELD_PB_BINDING_ORDINAL));
		m.put("required", binding.get(OlioFieldNames.FIELD_PB_REQUIRED));
		BaseRecord src = binding.get(OlioFieldNames.FIELD_PB_SOURCE_NODE);
		m.put("sourceNodeObjectId", (src != null ? src.get(FieldNames.FIELD_OBJECT_ID) : null));
		BaseRecord art = binding.get(OlioFieldNames.FIELD_PB_SOURCE_ARTIFACT);
		m.put("sourceArtifactObjectId", (art != null ? art.get(FieldNames.FIELD_OBJECT_ID) : null));
		m.put("refModel", binding.get(OlioFieldNames.FIELD_PB_REF_MODEL));
		m.put("refObjectId", binding.get(OlioFieldNames.FIELD_PB_REF_OBJECT_ID));
		m.put("refHash", binding.get(OlioFieldNames.FIELD_PB_REF_HASH));
		m.put("valueHash", binding.get(OlioFieldNames.FIELD_PB_VALUE_HASH));
		return m;
	}

	private static Map<String, Object> artifactSummary(BaseRecord artifact) {
		Map<String, Object> m = new LinkedHashMap<>();
		m.put("objectId", artifact.get(FieldNames.FIELD_OBJECT_ID));
		m.put("artifactType", enumString(artifact, OlioFieldNames.FIELD_PB_ARTIFACT_TYPE));
		m.put("role", artifact.get(OlioFieldNames.FIELD_PB_ROLE));
		m.put("revision", artifact.get(OlioFieldNames.FIELD_PB_REVISION));
		m.put("selected", artifact.get(OlioFieldNames.FIELD_PB_SELECTED));
		m.put("seed", artifact.get(OlioFieldNames.FIELD_PB_SEED));
		m.put("contentHash", artifact.get(OlioFieldNames.FIELD_PB_CONTENT_HASH));
		m.put("mimeType", artifact.get(OlioFieldNames.FIELD_PB_MIME_TYPE));
		m.put("imageWidth", artifact.get(OlioFieldNames.FIELD_PB_IMAGE_WIDTH));
		m.put("imageHeight", artifact.get(OlioFieldNames.FIELD_PB_IMAGE_HEIGHT));
		m.put("byteLength", artifact.get(OlioFieldNames.FIELD_PB_BYTE_LENGTH));
		m.put("backend", enumString(artifact, OlioFieldNames.FIELD_PB_BACKEND));
		/// The objectId of the bytes, never the bytes. ResourceService already serves data.data content.
		BaseRecord data = artifact.get(OlioFieldNames.FIELD_PB_DATA);
		m.put("dataObjectId", (data != null ? data.get(FieldNames.FIELD_OBJECT_ID) : null));
		BaseRecord supersedes = artifact.get(OlioFieldNames.FIELD_PB_SUPERSEDES);
		m.put("supersedesObjectId", (supersedes != null ? supersedes.get(FieldNames.FIELD_OBJECT_ID) : null));
		PbReviewStatusEnumType rs = PbArtifactUtil.reviewStatusOf(artifact);
		m.put("reviewStatus", rs.name());
		/// approvedAt is never NULL in the column (DDL default now(); epoch-0 on a bare newInstance) and a
		/// demoted/rejected artifact keeps its old stamp, so neither is emitted unless the status says APPROVED.
		if(rs == PbReviewStatusEnumType.APPROVED) {
			m.put("approvedBy", artifact.get(OlioFieldNames.FIELD_PB_APPROVED_BY));
			Object at = artifact.get(OlioFieldNames.FIELD_PB_APPROVED_AT);
			m.put("approvedAt", (at != null ? at.toString() : null));
		}
		Long duration = artifact.get(OlioFieldNames.FIELD_PB_DURATION_MS);
		m.put("durationMs", (duration != null && duration.longValue() > 0 ? duration : null));
		/// §23 variants: attempt (run objectId, null for Test-mode / pre-Phase-6 rows) and the variant's slot.
		/// archivedAt has the approvedAt trap (never NULL in the column) and is emitted only when ARCHIVED.
		m.put("attempt", PbArtifactUtil.attemptOf(artifact));
		m.put("variantIndex", PbArtifactUtil.variantIndexOf(artifact));
		if(rs == PbReviewStatusEnumType.ARCHIVED) {
			java.time.ZonedDateTime archivedAt = PbArtifactUtil.archivedAtOf(artifact);
			m.put("archivedAt", (archivedAt != null ? archivedAt.toString() : null));
			/// Bytes deleted by retention: the data FK is cleared, the metrics stay as provenance.
			m.put("bytesDeleted", data == null && artifact.get(OlioFieldNames.FIELD_PB_BYTE_LENGTH) != null
				&& ((Long) artifact.get(OlioFieldNames.FIELD_PB_BYTE_LENGTH)).longValue() > 0L);
		}
		return m;
	}

	/**
	 * Every artifact role present on a node, in first-seen order.
	 * <p>
	 * Read off the artifacts rather than a hardcoded role list, so a role the pipeline starts producing is
	 * visible here without an edit. Uses one org-scoped list constrained by the node - the node itself is
	 * already authorized by {@code requireNodeOfBook}.
	 */
	private static List<String> artifactRoles(BaseRecord user, BaseRecord node) {
		List<String> roles = new ArrayList<>();
		org.cote.accountmanager.io.Query q = org.cote.accountmanager.io.QueryUtil.createQuery(
			OlioModelNames.MODEL_PB_ARTIFACT, OlioFieldNames.FIELD_PB_PRODUCED_BY_NODE, node);
		q.field(FieldNames.FIELD_ORGANIZATION_ID, node.get(FieldNames.FIELD_ORGANIZATION_ID));
		q.setRequest(new String[] { FieldNames.FIELD_ID, FieldNames.FIELD_OBJECT_ID, FieldNames.FIELD_NAME,
			OlioFieldNames.FIELD_PB_ROLE });
		q.setCache(false);
		BaseRecord[] recs = IOSystem.getActiveContext().getAccessPoint().list(user, q).getResults();
		if(recs == null) {
			return roles;
		}
		for(BaseRecord r : recs) {
			String role = r.get(OlioFieldNames.FIELD_PB_ROLE);
			if(role != null && !roles.contains(role)) {
				roles.add(role);
			}
		}
		return roles;
	}

	// ─────────────────────────────── Phase 5b: book list + page view ───────────────────────────────

	/**
	 * The requesting user's story {@code olio.pb.book} records in their organisation, sorted by name, as
	 * lightweight DTOs — objectId, slug, name, bookStatus — to populate the PB2 book selector.
	 * <p>
	 * <b>Why not {@code ownerId}.</b> Every {@code olio.pb.book} row is owned uniformly by the OLIO
	 * PRINCIPAL ({@link PbBookUtil#createBook} writes the row as {@code olioUser}), so an {@code ownerId =
	 * user.id} condition can never match and this list was always empty — which is how a book whose
	 * extraction failed became invisible in the Ux while its row still blocked a same-name retry with 409.
	 * The creator is recorded on the row itself as {@code createdByObjectId}, so that is the candidate key.
	 * <p>
	 * Same shape as {@link #listSeriesBooks(BaseRecord, String)}: {@code createdByObjectId} + {@code
	 * organizationId} only <i>enumerate a bounded candidate set</i> via raw search, and each candidate is
	 * then read as the ACTING user through {@link PbBookUtil#readBook(BaseRecord, String, long)}
	 * ({@code AccessPoint.find} -> per-record {@code canRead}), which is the authorization boundary —
	 * {@code AccessPoint.list} authorizes only the query shape (model-api.md), and a book whose grants were
	 * never applied is dropped here rather than leaked. Books created by other users are not candidates;
	 * shared books reached through collaboration roles are opened by objectId directly.
	 * <p>
	 * {@code CHAPBOOK} rows are excluded: they belong to the ChapBook list ({@code ChapBookUtil.listChapBooks})
	 * and the PB2 selector routes each entry into the story workflow. The exclusion is a condition of the
	 * candidate query itself, not only the per-row skip below, so a user with more ChapBooks than
	 * {@link #LIST_BOOKS_CANDIDATE_CAP} still sees every story book (P3-8 run 5: 550 ChapBooks hid all of them).
	 */
	public static List<Map<String, Object>> listBooks(BaseRecord user) {
		return listBooks(user, LIST_BOOKS_CANDIDATE_CAP);
	}

	/** Upper bound on candidate rows enumerated per call; every chapter of a series is its own row. */
	static final int LIST_BOOKS_CANDIDATE_CAP = 400;

	static List<Map<String, Object>> listBooks(BaseRecord user, int candidateCap) {
		if(user == null) throw new PictureBookException(401, "No authenticated principal");
		long orgId = orgOf(user);
		String userObjectId = user.get(FieldNames.FIELD_OBJECT_ID);
		List<Map<String, Object>> out = new ArrayList<>();
		if(userObjectId == null) return out;

		Query q = QueryUtil.createQuery(OlioModelNames.MODEL_PB_BOOK, FieldNames.FIELD_ORGANIZATION_ID, orgId);
		q.field(OlioFieldNames.FIELD_PB_CREATED_BY_OBJECT_ID, userObjectId);
		q.setRequest(new String[] { FieldNames.FIELD_ID, FieldNames.FIELD_OBJECT_ID });
		q.setCache(false);
		q.setValue(FieldNames.FIELD_SORT_FIELD, FieldNames.FIELD_NAME);
		q.setValue(FieldNames.FIELD_ORDER, OrderEnumType.ASCENDING.toString());
		/// "NOT bookType = 'CHAPBOOK'" also drops a SQL-NULL bookType (IS_NULL is not implemented by StatementUtil).
		/// Measured 2026-10-18 on am7db and the Docker stack DB: no NULL rows; rows from before the column existed
		/// hold the literal UNKNOWN. A NULL row would be missing from this list, not mis-typed.
		q.field(OlioFieldNames.FIELD_PB_BOOK_TYPE, ComparatorEnumType.NOT_EQUALS, PbBookTypeEnumType.CHAPBOOK.toString());
		q.setRequestRange(0, candidateCap);
		BaseRecord[] candidates = IOSystem.getActiveContext().getSearch().findRecords(q);
		if(candidates == null) return out;

		/// Series rows are olio-principal-owned (see listSeriesBooks), so their titles are resolved as
		/// that principal — once per distinct series, not once per chapter.
		BaseRecord olioUser = null;
		Map<String, String> seriesTitles = new HashMap<>();
		for(BaseRecord cand : candidates) {
			String candObjectId = cand.get(FieldNames.FIELD_OBJECT_ID);
			if(candObjectId == null) continue;
			BaseRecord b = PbBookUtil.readBook(user, candObjectId, orgId);
			if(b == null) continue;
			if("CHAPBOOK".equalsIgnoreCase(enumString(b, OlioFieldNames.FIELD_PB_BOOK_TYPE))) continue;
			Map<String, Object> dto = new LinkedHashMap<>();
			dto.put("objectId", b.get(FieldNames.FIELD_OBJECT_ID));
			dto.put("name", b.get(FieldNames.FIELD_NAME));
			dto.put("slug", b.get(OlioFieldNames.FIELD_PB_SLUG));
			dto.put("title", b.get(FieldNames.FIELD_DESCRIPTION));
			dto.put("bookStatus", enumString(b, OlioFieldNames.FIELD_PB_BOOK_STATUS));
			dto.put("chapter", b.get(OlioFieldNames.FIELD_PB_CHAPTER));
			dto.put("sceneCount", PictureBookUtil.countScenesForBook(user, b));
			dto.put("worldObjectId", fkObjectId(b, OlioFieldNames.FIELD_PB_WORLD, null));
			String seriesOid = fkObjectId(b, OlioFieldNames.FIELD_PB_SERIES, null);
			dto.put("seriesObjectId", seriesOid);
			if(seriesOid != null) {
				if(!seriesTitles.containsKey(seriesOid)) {
					if(olioUser == null) {
						olioUser = IOSystem.getActiveContext().getFactory().findUser(OlioContext.OLIO_USER_NAME, orgId);
					}
					BaseRecord series = (olioUser != null) ? PbSeriesUtil.readSeries(olioUser, seriesOid, orgId) : null;
					String st = (series != null) ? series.get(FieldNames.FIELD_DESCRIPTION) : null;
					if(st == null && series != null) st = series.get(FieldNames.FIELD_NAME);
					seriesTitles.put(seriesOid, st);
				}
				dto.put("seriesName", seriesTitles.get(seriesOid));
			}
			out.add(dto);
		}
		return out;
	}

	/**
	 * All chapter books of ONE series (N4), each carrying its series/chapter/world linkage, so the canvas
	 * can render a whole-series view and order chapters within it. This is a SERIES-scoped listing, NOT the
	 * owner-filtered {@link #listBooks(BaseRecord)} selector: it deliberately does <b>not</b> filter by
	 * {@code ownerId}, because a series' chapters are owned by the olio principal (or another collaborator)
	 * and must be visible to an <i>entitled non-owner</i> - a caller who holds the series {@code Writer} or
	 * {@code Admin} role. Authorization is the series role inheritance that already exists
	 * ({@link PbBookUtil#grantSeriesRolesOnChapterGroups}, which grants the series role pair CRUD on every
	 * chapter's {@code Book}/{@code Workflow}/{@code Artifacts} group); nothing new is added here.
	 * <p>
	 * <b>Why this is not {@code AccessPoint.list} over a {@code series} FK.</b> {@code AccessPoint.list}
	 * authorizes the query <i>shape</i>, not each record (see {@code model-api.md}: "AccessPoint.list is NOT
	 * a per-record authorization boundary"), and a series' chapters each live in their OWN {@code Book} group
	 * with no shared, policy-driving constrained field - the only row-level link to the series is the
	 * {@code series} FK, which is not a dynamic-policy field, so a {@code list} scoped by it would authorize
	 * on {@code organizationId} alone and return the series' chapters to any org member, entitled or not.
	 * So the {@code series} FK is used only to <b>enumerate the candidate chapters</b> (a bounded set - this
	 * series, never the whole org), and each candidate is then <b>read as the ACTING user</b> through
	 * {@link PbBookUtil#readBook(BaseRecord, String, long)} ({@code AccessPoint.find} -> per-record
	 * {@code canRead}), which is where the series-role entitlement is actually enforced: an entitled caller
	 * gets the projected chapter, a non-entitled caller gets {@code null} and the chapter is dropped. This is
	 * "constrain the candidate set, then filter per record itself", the model-api.md-endorsed compensating
	 * control - not an org-wide list post-filtered client-side.
	 * <p>
	 * <b>The series record is resolved as the olio principal, not the acting user.</b> Series rows are
	 * olio-principal-owned; resolving them as the request user can return {@code null} even for an entitled
	 * caller. This lookup only supplies the {@code series} RECORD the FK candidate query needs (a
	 * {@code foreign model} condition takes the record, never its id - {@code model-api.md}); it is never an
	 * authorization decision - that stays on the per-chapter {@code readBook} as the acting user.
	 *
	 * @return one DTO per readable chapter, ascending by {@code chapter} ordinal, each with
	 *         {@code objectId, name, slug, bookStatus, seriesObjectId, chapter, worldObjectId}
	 */
	public static List<Map<String, Object>> listSeriesBooks(BaseRecord user, String seriesObjectId) {
		if(user == null) {
			throw new PictureBookException(401, "No authenticated principal");
		}
		if(seriesObjectId == null || seriesObjectId.trim().length() == 0) {
			throw new PictureBookException(400, "A seriesObjectId is required");
		}
		long orgId = orgOf(user);

		/// Resolve the series as the OLIO principal - it owns the series row, and this record is used only to
		/// key the FK candidate query, never to authorize anything.
		BaseRecord olioUser = IOSystem.getActiveContext().getFactory().findUser(OlioContext.OLIO_USER_NAME, orgId);
		if(olioUser == null) {
			throw new PictureBookException(500, "No olio principal in organization " + orgId);
		}
		BaseRecord series = PbSeriesUtil.readSeries(olioUser, seriesObjectId.trim(), orgId);
		if(series == null) {
			throw new PictureBookException(404, "Series not found: " + seriesObjectId);
		}
		String resolvedSeriesObjectId = series.get(FieldNames.FIELD_OBJECT_ID);

		/// Candidate enumeration: the series' chapter rows, keyed by the series FK RECORD (a foreign model
		/// condition takes the record, not its id) and scoped to this organization. Raw search (PBAC bypass)
		/// as an internal, reliable decision - exactly PbSeriesUtil.findSeriesByWorld's rationale - so every
		/// chapter is a candidate regardless of the acting user's per-group grants; the per-chapter readBook
		/// below is the real authorization boundary. Ascending by chapter ordinal, uncached so a
		/// just-created chapter is visible. Only id/objectId/chapter are needed here.
		/// The authorization boundary is inside readableChapters: each candidate is read as the ACTING user. An
		/// entitled caller (series Writer/Admin role on this chapter's Book group) gets the projected book; a
		/// non-entitled caller gets null and the chapter is dropped - so the entitlement is load-bearing, not
		/// decorative. Uncapped here (cap 0), as this route always was.
		List<Map<String, Object>> out = new ArrayList<>();
		for(BaseRecord book : readableChapters(user, series, orgId, 0).books) {
			Map<String, Object> dto = new LinkedHashMap<>();
			dto.put("objectId", book.get(FieldNames.FIELD_OBJECT_ID));
			dto.put("name", book.get(FieldNames.FIELD_NAME));
			dto.put("slug", book.get(OlioFieldNames.FIELD_PB_SLUG));
			dto.put("bookStatus", enumString(book, OlioFieldNames.FIELD_PB_BOOK_STATUS));
			dto.put("chapter", book.get(OlioFieldNames.FIELD_PB_CHAPTER));
			dto.put("sceneCount", PictureBookUtil.countScenesForBook(user, book));
			dto.put("seriesObjectId", fkObjectId(book, OlioFieldNames.FIELD_PB_SERIES, resolvedSeriesObjectId));
			dto.put("worldObjectId", fkObjectId(book, OlioFieldNames.FIELD_PB_WORLD, null));
			out.add(dto);
		}
		return out;
	}

	/**
	 * The {@code objectId} of a projected foreign-model FK, or {@code fallback} when the FK is null. A book
	 * projected through {@link PbBookUtil#bookRequest()} carries its {@code series}/{@code world} FKs as a
	 * minimal ref that includes {@code objectId} (see {@code requireSeriesScope}, which reads
	 * {@code series.objectId} exactly this way).
	 */
	private static String fkObjectId(BaseRecord rec, String field, String fallback) {
		BaseRecord fk = rec.get(field);
		if(fk == null) {
			return fallback;
		}
		String oid = fk.get(FieldNames.FIELD_OBJECT_ID);
		return (oid != null ? oid : fallback);
	}

	/// The FK stub's name when it carries one; null for an absent or nameless reference.
	private static String fkName(BaseRecord rec, String field) {
		if(!rec.hasField(field)) {
			return null;
		}
		BaseRecord fk = rec.get(field);
		return (fk != null && fk.hasField(FieldNames.FIELD_NAME) ? fk.get(FieldNames.FIELD_NAME) : null);
	}

	/**
	 * The objectId of {@code workflow.lastRun}, or null when no run has ever been submitted.
	 * <p>
	 * {@code PbGraphUtil.workflowRequest()} deliberately omits {@code lastRun} (one half of the
	 * workflow <-> run cycle), so the record {@code requireWorkflow} hands out never carries it and
	 * {@link #fkObjectId} on it would always be null. The pointer is re-read here, as the caller, with a
	 * projection that names {@code lastRun}; the nested run arrives with its common fields (which include
	 * {@code objectId}), and if a build ever trims that to the bare id the run is read by id instead.
	 */
	private static String lastRunObjectIdOf(BaseRecord user, BaseRecord workflow) {
		String wfOid = workflow.get(FieldNames.FIELD_OBJECT_ID);
		if(wfOid == null) {
			return null;
		}
		long orgId = (long) workflow.get(FieldNames.FIELD_ORGANIZATION_ID);
		Query q = QueryUtil.createQuery(OlioModelNames.MODEL_PB_WORKFLOW, FieldNames.FIELD_OBJECT_ID, wfOid);
		q.field(FieldNames.FIELD_ORGANIZATION_ID, orgId);
		q.setRequest(new String[] { FieldNames.FIELD_ID, FieldNames.FIELD_OBJECT_ID, FieldNames.FIELD_NAME,
			FieldNames.FIELD_GROUP_ID, FieldNames.FIELD_ORGANIZATION_ID, FieldNames.FIELD_OWNER_ID,
			OlioFieldNames.FIELD_PB_LAST_RUN });
		q.setCache(false);
		BaseRecord fresh = IOSystem.getActiveContext().getAccessPoint().find(user, q);
		if(fresh == null || !fresh.hasField(OlioFieldNames.FIELD_PB_LAST_RUN)) {
			return null;
		}
		BaseRecord lastRun = fresh.get(OlioFieldNames.FIELD_PB_LAST_RUN);
		if(lastRun == null) {
			return null;
		}
		String oid = (lastRun.hasField(FieldNames.FIELD_OBJECT_ID) ? lastRun.get(FieldNames.FIELD_OBJECT_ID) : null);
		if(oid != null) {
			return oid;
		}
		Object id = (lastRun.hasField(FieldNames.FIELD_ID) ? lastRun.get(FieldNames.FIELD_ID) : null);
		if(!(id instanceof Number) || ((Number) id).longValue() <= 0L) {
			return null;
		}
		Query rq = QueryUtil.createQuery(OlioModelNames.MODEL_PB_RUN, FieldNames.FIELD_ID, ((Number) id).longValue());
		rq.field(FieldNames.FIELD_ORGANIZATION_ID, orgId);
		rq.setRequest(new String[] { FieldNames.FIELD_ID, FieldNames.FIELD_OBJECT_ID, FieldNames.FIELD_NAME,
			FieldNames.FIELD_GROUP_ID, FieldNames.FIELD_ORGANIZATION_ID, FieldNames.FIELD_OWNER_ID });
		rq.setCache(false);
		BaseRecord run = IOSystem.getActiveContext().getAccessPoint().find(user, rq);
		return (run != null ? run.get(FieldNames.FIELD_OBJECT_ID) : null);
	}

	/**
	 * Ordered scene pages for a PB2 book, each with scene metadata and the composite artifact's
	 * data objectId (or null when no composite has been generated yet).
	 * <p>
	 * Authorized via {@code requireBook} before anything else — KI-67 pattern. Scenes are listed
	 * ordered by {@code sceneIndex}. For each scene the page image is resolved in this order (V3 P10-A 2):
	 * the selected {@code base} of the scene's RENDER_PLAN node ({@link PbPipelineUtil#renderPlanHandle},
	 * what a V3 scene render writes); else the {@code sceneNode} FK's selected artifact
	 * ({@link #pageArtifactRole}: PB1 composite / ChapBook landscape); else {@code scene.imageObjectId}.
	 * Migrated scenes with none of these return {@code dataObjectId: null} — correct, since migration
	 * does not produce artifacts.
	 */
	public static List<Map<String, Object>> bookPageView(BaseRecord user, String bookObjectId) {
		BaseRecord book = requireBook(user, bookObjectId);
		long orgId = orgOf(user);
		List<BaseRecord> scenes = PbBookUtil.listScenes(user, book);
		if(scenes.isEmpty()) {
			return new ArrayList<>();
		}

		Map<Long, BaseRecord> nodeMap = new HashMap<>();
		try {
			BaseRecord workflow = requireWorkflow(user, book);
			nodeMap = PbGraphUtil.nodesById(user, workflow);
		}
		catch(PictureBookException e) {
			// no workflow yet — pages have null dataObjectId
		}
		/// V3 P10-A 2 (213 e): a scene's RENDER_PLAN node is keyed by handle, not by a scene FK, so index the
		/// one node list by handle too. Same read as nodesById - nodeRequest() already projects the handle.
		Map<String, BaseRecord> nodeByHandle = new HashMap<>();
		for(BaseRecord n : nodeMap.values()) {
			String h = n.get(OlioFieldNames.FIELD_PB_HANDLE);
			if(h != null) {
				nodeByHandle.put(h, n);
			}
		}

		List<Map<String, Object>> out = new ArrayList<>();
		for(BaseRecord scene : scenes) {
			Map<String, Object> p = new LinkedHashMap<>();
			p.put("objectId", scene.get(FieldNames.FIELD_OBJECT_ID));
			p.put("sceneIndex", scene.get(OlioFieldNames.FIELD_PB_SCENE_INDEX));
			p.put("title", scene.get(OlioFieldNames.FIELD_PB_TITLE));
			p.put("blurb", scene.get(OlioFieldNames.FIELD_PB_BLURB));
			p.put("summary", scene.get(OlioFieldNames.FIELD_PB_SUMMARY));
			p.put("poemStanza", scene.get(OlioFieldNames.FIELD_CB_POEM_STANZA));
			// Per-page style + staleness — the reader (loadReaderBook → /pages → renderChapBookPage) has no
			// other source for these, so without them the reader falls back to the historical hardcoded look
			// (white text / Georgia serif / center) and the author's chosen Text color / Font / Bg / Align
			// never render. listScenes already projects them via PbBookUtil.sceneRequest(); just surface them.
			p.put("pageFont", scene.get(OlioFieldNames.FIELD_PB_PAGE_FONT));
			p.put("pageBgColor", scene.get(OlioFieldNames.FIELD_PB_PAGE_BG_COLOR));
			p.put("pageBgOpacity", scene.get(OlioFieldNames.FIELD_PB_PAGE_BG_OPACITY));
			p.put("pageTextAlign", scene.get(OlioFieldNames.FIELD_PB_PAGE_TEXT_ALIGN));
			p.put("pageTextColor", scene.get(OlioFieldNames.FIELD_PB_PAGE_TEXT_COLOR));
			p.put("imageStale", scene.get(OlioFieldNames.FIELD_PB_IMAGE_STALE));
			// V3 §7.2 / §26: the page's location pointer. sceneRequest() projects both FKs bare, which
			// materializes the sub-model's common fields (objectId, name) - no further read per page.
			BaseRecord pageLoc = scene.get(FieldNames.FIELD_LOCATION);
			BaseRecord pageVar = scene.get(OlioFieldNames.FIELD_PB_LOCATION_VARIANT);
			p.put("locationObjectId", (pageLoc != null ? pageLoc.get(FieldNames.FIELD_OBJECT_ID) : null));
			p.put("locationName", (pageLoc != null ? pageLoc.get(FieldNames.FIELD_NAME) : null));
			p.put("locationVariantObjectId", (pageVar != null ? pageVar.get(FieldNames.FIELD_OBJECT_ID) : null));
			p.put("locationVariantName", (pageVar != null ? pageVar.get(FieldNames.FIELD_NAME) : null));

			String dataObjectId = null;
			BaseRecord node = null;
			BaseRecord artifact = null;
			if(!nodeMap.isEmpty()) {
				/// V3 P10-A 2 (213 e / 219 f / 240 f): a V3 scene render (requestRenderPlanScene) lands as the
				/// selected 'base' of the scene's RENDER_PLAN node and links neither sceneNode nor imageObjectId,
				/// so look there first. A selected base wins over the PB1 composite / ChapBook landscape below:
				/// in a both-case the RENDER_PLAN render is the newer one by construction and the composite path
				/// is what Phase 10 removes. A RENDER_PLAN node with no selected base yet (render in flight or
				/// failed) is still the page's node when the scene has no sceneNode, so its status reaches the
				/// reader; when a sceneNode exists it keeps the page.
				String sceneOid = scene.get(FieldNames.FIELD_OBJECT_ID);
				BaseRecord planNode = nodeByHandle.get(PbPipelineUtil.renderPlanHandle(sceneOid));
				if(planNode != null) {
					BaseRecord base = PbArtifactUtil.findSelected(user, planNode, PbPipelineUtil.ROLE_BASE);
					BaseRecord baseData = (base != null ? base.get(OlioFieldNames.FIELD_PB_DATA) : null);
					if(baseData != null && baseData.get(FieldNames.FIELD_OBJECT_ID) != null) {
						node = planNode;
						artifact = base;
						dataObjectId = baseData.get(FieldNames.FIELD_OBJECT_ID);
					}
				}
				BaseRecord sceneNodeRef = scene.get(OlioFieldNames.FIELD_PB_SCENE_NODE);
				if(node == null && sceneNodeRef != null) {
					Object nodeIdObj = sceneNodeRef.get(FieldNames.FIELD_ID);
					Long nodeId = (nodeIdObj instanceof Number) ? ((Number) nodeIdObj).longValue() : null;
					if(nodeId != null) {
						node = nodeMap.get(nodeId);
						if(node != null) {
							artifact = PbArtifactUtil.findSelected(user, node, pageArtifactRole(node));
							if(artifact != null) {
								BaseRecord data = artifact.get(OlioFieldNames.FIELD_PB_DATA);
								if(data != null) {
									dataObjectId = data.get(FieldNames.FIELD_OBJECT_ID);
								}
							}
						}
					}
				}
				if(node == null && planNode != null) {
					node = planNode;
				}
			}
			// For ChapBook scenes with no workflow node, fall back to the directly-generated image
			if (dataObjectId == null) {
				dataObjectId = (String) scene.get(OlioFieldNames.FIELD_PB_IMAGE_OBJECT_ID);
			}
			p.put("dataObjectId", dataObjectId);
			/// Phase-1 per-page controls (V3 P1-10): the node this page shows, its STORED status (no scan
			/// here - the page list must stay one read per page), and the selected artifact's review state.
			/// reviewStatusOf folds a null artifact to GENERATED, so "no artifact" is emitted as null here.
			p.put("sceneNodeObjectId", (node != null ? node.get(FieldNames.FIELD_OBJECT_ID) : null));
			p.put("nodeStatus", (node != null ? enumString(node, OlioFieldNames.FIELD_PB_NODE_STATUS) : null));
			p.put("pinned", Boolean.valueOf(node != null && Boolean.TRUE.equals(node.get(OlioFieldNames.FIELD_PB_PINNED, null))));
			p.put("reviewStatus", (artifact != null ? PbArtifactUtil.reviewStatusOf(artifact).name() : null));
			p.put("artifactObjectId", (artifact != null ? artifact.get(FieldNames.FIELD_OBJECT_ID) : null));

			// The viewer builds a MediaServlet URL (/media/{dotPath}/data.data{groupPath}/{name}),
			// which is path-based, not objectId-based. Neither path above yields those fields: the
			// composite artifact projects its 'data' FK id-only (PbArtifactUtil.artifactRequest), and
			// the ChapBook fallback carries only the objectId string. So resolve the data.data record
			// explicitly, projecting the path fields the URL needs. Foreign/non-query fields are NOT
			// auto-populated — they must be requested.
			String imageGroupPath = null;
			String imageName = null;
			String imageContentType = null;
			if (dataObjectId != null) {
				BaseRecord data = resolveImageData(user, dataObjectId, orgId);
				if (data != null) {
					imageGroupPath = data.get(FieldNames.FIELD_GROUP_PATH);
					imageName = data.get(FieldNames.FIELD_NAME);
					imageContentType = data.get(FieldNames.FIELD_CONTENT_TYPE);
				}
			}
			p.put("imageGroupPath", imageGroupPath);
			p.put("imageName", imageName);
			p.put("imageContentType", imageContentType);
			out.add(p);
		}
		return out;
	}

	/**
	 * The artifact role a page shows for its {@code sceneNode}: a PictureBook scene's node is the
	 * COMPOSITE ({@code composite}); a ChapBook page's node (V3 P1-9) is a LANDSCAPE
	 * ({@link PbPipelineUtil#ROLE_LANDSCAPE}). Anything else keeps the historical default. The scene's
	 * RENDER_PLAN node is not reached through {@code sceneNode} at all - {@link #bookPageView} finds it by
	 * handle and reads its {@link PbPipelineUtil#ROLE_BASE} before consulting this.
	 */
	static String pageArtifactRole(BaseRecord node) {
		PbNodeTypeEnumType t = (node != null && node.hasField(OlioFieldNames.FIELD_PB_NODE_TYPE)
			? node.getEnum(OlioFieldNames.FIELD_PB_NODE_TYPE) : null);
		if(t == PbNodeTypeEnumType.LANDSCAPE) {
			return PbPipelineUtil.ROLE_LANDSCAPE;
		}
		return "composite";
	}

	/**
	 * Load the {@code data.data} image record for a scene by objectId, projecting only the fields a
	 * MediaServlet/ThumbnailServlet URL needs ({@code groupPath}, {@code name}, {@code contentType}).
	 * <p>
	 * Read through {@code AccessPoint.find} so {@code canRead} applies to the image record itself, and
	 * constrained by {@code organizationId} so the objectId is resolved within the caller's tenant.
	 * Returns {@code null} when the objectId does not resolve to a readable {@code data.data}.
	 */
	private static BaseRecord resolveImageData(BaseRecord user, String dataObjectId, long orgId) {
		if(dataObjectId == null || dataObjectId.trim().length() == 0) {
			return null;
		}
		Query q = QueryUtil.createQuery(ModelNames.MODEL_DATA, FieldNames.FIELD_OBJECT_ID, dataObjectId);
		q.field(FieldNames.FIELD_ORGANIZATION_ID, orgId);
		// groupPath is a virtual field computed by PathProvider from groupId — it must be projected too,
		// or the provider has no baseProperty to walk and groupPath comes back null.
		q.setRequest(new String[] {
			FieldNames.FIELD_ID, FieldNames.FIELD_OBJECT_ID, FieldNames.FIELD_NAME,
			FieldNames.FIELD_GROUP_ID, FieldNames.FIELD_GROUP_PATH, FieldNames.FIELD_CONTENT_TYPE,
			FieldNames.FIELD_ORGANIZATION_ID
		});
		q.setCache(false);
		return IOSystem.getActiveContext().getAccessPoint().find(user, q);
	}

	// ─────────────────────────────── canvas writes ───────────────────────────────

	/**
	 * "Use this image" (V3 §10 rule 2): mark an artifact as the selected revision in its (node, role) chain.
	 * <p>
	 * Gate order: book 404 → {@link #requireBookUpdate} 403 → workflow 404 → artifact/cross-book 404 →
	 * {@code PbArtifactUtil.select}, which refuses with 409 when the chain's current selection is APPROVED
	 * (approve the other variant, or reject the approved one) and otherwise patches all siblings.
	 */
	public static Map<String, Object> selectArtifact(BaseRecord user, String bookObjectId, String artifactObjectId) {
		BaseRecord book = requireBook(user, bookObjectId);
		requireBookUpdate(user, book, "select an artifact");
		BaseRecord workflow = requireWorkflow(user, book);
		BaseRecord artifact = requireArtifactOfBook(user, workflow, artifactObjectId);
		BaseRecord selected = PbArtifactUtil.select(user, artifact);
		return reviewResult(selected);
	}

	/**
	 * Approve (V3 §10 rule 2): the artifact ends selected, APPROVED with {@code approvedBy} = the caller's
	 * objectId, and its node pinned. Same gate order as {@link #selectArtifact}; the state machine is
	 * {@code PbArtifactUtil.approve}.
	 */
	public static Map<String, Object> approveArtifact(BaseRecord user, String bookObjectId, String artifactObjectId) {
		BaseRecord book = requireBook(user, bookObjectId);
		requireBookUpdate(user, book, "approve an artifact");
		BaseRecord workflow = requireWorkflow(user, book);
		BaseRecord artifact = requireArtifactOfBook(user, workflow, artifactObjectId);
		requireSubjectInBookWorld(user, book, workflow, artifact);
		BaseRecord approved = PbArtifactUtil.approve(user, artifact, user.get(FieldNames.FIELD_OBJECT_ID));
		return reviewResult(approved);
	}

	/**
	 * Reject (V3 §10 rule 4): the artifact is marked REJECTED and kept; if it was the selection the newest
	 * non-rejected sibling takes over. The node's pin is not touched. Same gate order as
	 * {@link #selectArtifact}; the state machine is {@code PbArtifactUtil.reject}.
	 */
	public static Map<String, Object> rejectArtifact(BaseRecord user, String bookObjectId, String artifactObjectId) {
		BaseRecord book = requireBook(user, bookObjectId);
		requireBookUpdate(user, book, "reject an artifact");
		BaseRecord workflow = requireWorkflow(user, book);
		BaseRecord artifact = requireArtifactOfBook(user, workflow, artifactObjectId);
		requireSubjectInBookWorld(user, book, workflow, artifact);
		BaseRecord rejected = PbArtifactUtil.reject(user, artifact);
		return reviewResult(rejected);
	}

	/** The post-action state of the artifact (its summary) plus the node's current pin. */
	private static Map<String, Object> reviewResult(BaseRecord artifact) {
		Map<String, Object> out = artifactSummary(artifact);
		BaseRecord producedBy = artifact.get(OlioFieldNames.FIELD_PB_PRODUCED_BY_NODE);
		out.put("nodeObjectId", (producedBy != null ? producedBy.get(FieldNames.FIELD_OBJECT_ID) : null));
		return out;
	}

	/** Review-queue filters accepted by {@link #listReviewQueue}. */
	public static final String REVIEW_FILTER_ALL = "all";
	public static final String REVIEW_FILTER_AUTO_APPROVED = "auto-approved";

	/**
	 * The book's review queue: every artifact of every node, grouped by node, with its review state - what
	 * the Ux review view and the "Auto-approved" filter (§10 rule 5) read.
	 * <p>
	 * {@code filter} is {@code all} (default; GENERATED, IN_REVIEW, APPROVED and REJECTED - ARCHIVED is
	 * history and is left out) or {@code auto-approved} (only artifacts whose {@code approvedBy} is
	 * {@link PbArtifactUtil#APPROVED_BY_AUTO}); anything else is a 400 here, so REST and MCP share one
	 * validation. Nodes with no artifacts are omitted. One uncached chain read per (node, role). The
	 * {@code renderPlan} role is left out: a plan artifact is the record of what a render decided (§12),
	 * not an output anyone reviews, and a plan-driven node always carries one beside its image. The
	 * {@code renderGraph} role is left out for the same reason (ledger §6.C 221 a, P9-1): the compiled Comfy
	 * graph a raw-graph stage posted (§38.3) is bookkeeping beside the image, not a reviewable output. The
	 * {@code qa} role is left out the same way, but a judged image carries its newest report as {@code qa}
	 * ({@link #attachQa}).
	 */
	public static Map<String, Object> listReviewQueue(BaseRecord user, String bookObjectId, String filter) {
		String f = (filter == null || filter.trim().length() == 0 ? REVIEW_FILTER_ALL : filter.trim().toLowerCase());
		if(!REVIEW_FILTER_ALL.equals(f) && !REVIEW_FILTER_AUTO_APPROVED.equals(f)) {
			/// The caller's value is deliberately not echoed (P1-4 security finding 4).
			throw new PictureBookException(400, "Unknown review filter - use "
				+ REVIEW_FILTER_ALL + " or " + REVIEW_FILTER_AUTO_APPROVED);
		}
		BaseRecord book = requireBook(user, bookObjectId);
		BaseRecord workflow = requireWorkflow(user, book);

		List<Map<String, Object>> nodes = new ArrayList<>();
		int artifactCount = 0;
		int pendingCount = 0;
		for(BaseRecord node : PbGraphUtil.listNodes(user, workflow)) {
			List<Map<String, Object>> arts = new ArrayList<>();
			List<String> roles = artifactRoles(user, node);
			/// §17 / P8-5: the newest verdict per judged image rides on its summary as {@code qa} (one uncached read
			/// of the node's qa chain, only when the node carries one) - the queue is where a FAIL / WARN is resolved.
			Map<String, QaReport> latestQa = (roles.contains(PbPipelineUtil.ROLE_QA)
				? PbQaUtil.latestReportsOf(user, node) : Collections.emptyMap());
			for(String role : roles) {
				/// Bookkeeping artifacts are never reviewed: the plan is the recipe, the compiled graph is what the stage
				/// posted, a qa report judges an image (§17; renderGraph per ledger §6.C 221 a).
				if(PbPipelineUtil.ROLE_RENDER_PLAN.equals(role) || PbPipelineUtil.ROLE_RENDER_GRAPH.equals(role)
						|| PbPipelineUtil.ROLE_QA.equals(role)) {
					continue;
				}
				for(BaseRecord a : PbArtifactUtil.listChain(user, node, role)) {
					PbReviewStatusEnumType rs = PbArtifactUtil.reviewStatusOf(a);
					if(rs == PbReviewStatusEnumType.ARCHIVED) {
						continue;
					}
					if(REVIEW_FILTER_AUTO_APPROVED.equals(f)
							&& !(rs == PbReviewStatusEnumType.APPROVED
								&& PbArtifactUtil.APPROVED_BY_AUTO.equals(a.get(OlioFieldNames.FIELD_PB_APPROVED_BY)))) {
						continue;
					}
					arts.add(attachQa(artifactSummary(a), latestQa));
					artifactCount++;
					if(rs == PbReviewStatusEnumType.GENERATED || rs == PbReviewStatusEnumType.IN_REVIEW) {
						pendingCount++;
					}
				}
			}
			if(arts.isEmpty()) {
				continue;
			}
			Map<String, Object> n = new LinkedHashMap<>();
			n.put("nodeObjectId", node.get(FieldNames.FIELD_OBJECT_ID));
			n.put("handle", node.get(OlioFieldNames.FIELD_PB_HANDLE));
			n.put("nodeType", enumString(node, OlioFieldNames.FIELD_PB_NODE_TYPE));
			n.put("nodeStatus", enumString(node, OlioFieldNames.FIELD_PB_NODE_STATUS));
			n.put("sceneIndex", node.get(OlioFieldNames.FIELD_PB_SCENE_INDEX));
			n.put("pinned", node.get(OlioFieldNames.FIELD_PB_PINNED));
			n.put("artifacts", arts);
			nodes.add(n);
		}
		Map<String, Object> out = new LinkedHashMap<>();
		out.put("bookObjectId", book.get(FieldNames.FIELD_OBJECT_ID));
		out.put("filter", f);
		out.put("autoApprove", autoApproveOf(book));
		out.put("artifactCount", Integer.valueOf(artifactCount));
		out.put("pendingCount", Integer.valueOf(pendingCount));
		out.put("nodes", nodes);
		return out;
	}

	// ─────────────────────────────── auto-approve (V3 §10 rule 5) ───────────────────────────────

	/** The book's {@code autoApprove} switch with the null-means-off rule (a pre-Phase-1 row reads SQL NULL, the DDL default is false). */
	private static Boolean autoApproveOf(BaseRecord book) {
		Boolean on = (book != null && book.hasField(OlioFieldNames.FIELD_PB_AUTO_APPROVE)
			? book.get(OlioFieldNames.FIELD_PB_AUTO_APPROVE) : null);
		return Boolean.valueOf(on != null && on.booleanValue());
	}

	private static Map<String, Object> autoApproveResult(BaseRecord book) {
		Map<String, Object> out = new LinkedHashMap<>();
		out.put("bookObjectId", book.get(FieldNames.FIELD_OBJECT_ID));
		out.put("autoApprove", autoApproveOf(book));
		return out;
	}

	/** Read the book's auto-approve switch: {@code {bookObjectId, autoApprove}}. Book 404 only - any reader of the book may see it. */
	public static Map<String, Object> getAutoApprove(BaseRecord user, String bookObjectId) {
		BaseRecord book = requireBook(user, bookObjectId);
		return autoApproveResult(book);
	}

	/**
	 * Set the book's auto-approve switch (§10 rule 5) and return the re-read state. Gate order: book 404 →
	 * {@link #requireBookUpdate} 403 → {@code PbBookUtil.setAutoApprove} (500 when the patch is refused).
	 * Switching it off never un-approves anything; it governs future attempts only.
	 */
	public static Map<String, Object> setAutoApprove(BaseRecord user, String bookObjectId, boolean on) {
		BaseRecord book = requireBook(user, bookObjectId);
		requireBookUpdate(user, book, "change auto-approve");
		if(!PbBookUtil.setAutoApprove(user, book, on)) {
			throw new PictureBookException(500, "Failed to persist autoApprove=" + on + " on book "
				+ book.get(FieldNames.FIELD_NAME) + " - AccessPoint.update returned null (PBAC denial or validation failure; check the audit log)");
		}
		BaseRecord fresh = PbBookUtil.readBook(user, bookObjectId, orgOf(user));
		return autoApproveResult(fresh != null ? fresh : book);
	}

	// ─────────────────────────────── style (V3 §4 / §4.1, P2-3) ───────────────────────────────

	/**
	 * The body keys {@code PUT /{book}/style} accepts: the §4.1 style-field set
	 * ({@link PbStyleResolver#STYLE_FIELDS}) plus {@code parent}. Never {@code name}, {@code scope} or
	 * {@code locked} - the first two are the book style's fixed identity ({@code <slug>-style}, BOOK) and the
	 * lock has its own route.
	 */
	public static final List<String> STYLE_PUT_FIELDS;
	static {
		List<String> f = new ArrayList<>(PbStyleResolver.STYLE_FIELDS);
		f.add(OlioFieldNames.FIELD_PB_PARENT);
		STYLE_PUT_FIELDS = Collections.unmodifiableList(f);
	}

	/**
	 * Read the book's style: its own {@code olio.pb.style} (null when it has none), the §4.1 effective
	 * values with the hop that supplied each, and the chain that was walked. Book 404 only - any reader of the
	 * book may see its look. Not gated on the render path: the one model policy (§16) applies the style's
	 * task pins to PB1 renders too, so a PB1 book's style must be readable and editable.
	 */
	public static Map<String, Object> getStyle(BaseRecord user, String bookObjectId) {
		BaseRecord book = requireBook(user, bookObjectId);
		return styleDto(user, book, PbStyleResolver.resolve(user, book));
	}

	/**
	 * Create or update the book's own BOOK-scope style from a sparse body of {@link #STYLE_PUT_FIELDS} - the
	 * single write path for book defaults (§4.1 "no step writes to its parent"). Gate order: book 404 →
	 * {@link #requireBookUpdate} 403 → body validation 400 → lock 409 → write.
	 * <p>
	 * Body rules: unknown keys are a 400; a JSON {@code null} clears the field; {@code sdConfig} is
	 * {@code {"objectId"}} / {@code {"id"}} of an {@code olio.sd.config} the caller can read (404 otherwise);
	 * {@code parent} is the objectId of a readable style (404 otherwise) that is not the book's own style and
	 * whose chain does not lead back to it (400), and whose own chain plus this style fits in
	 * {@link PbStyleResolver#MAX_DEPTH}; {@code taskModels} is an object (or a JSON-object string) keyed by
	 * §16 task names, canonicalised through {@code ModelTaskKeys} - an unknown task or a non-string value is a
	 * 400; {@code pageFormat}/{@code qualityPreset} are enum names (case-insensitive); {@code customWidth}/
	 * {@code customHeight} are non-negative integers (0 = unset); {@code photoreal} is a boolean.
	 * <p>
	 * Lock: when any hop of the effective chain is locked - the book's own style or an inherited one - the
	 * write is refused with 409 naming that style, because the §4 table reads "Approved identity. Edits
	 * require unlock" and a nearer hop overriding a locked ancestor would defeat the lock. {@code parent} is
	 * covered by the same refusal (re-parenting is an edit).
	 * <p>
	 * Write: no {@code book.style} → a new style named {@code <slug>-style} in the book's own group
	 * ({@code book.groupId}, which {@code PbBookUtil.createBook} placed at {@code bookGroupPath(slug)}),
	 * {@code scope = BOOK}, created as the caller through {@code AccessPoint.create}, then the book FK patched
	 * with {@code PbGraphUtil.patchOf}; otherwise a patch of exactly the changed fields on the existing style.
	 * Every update result is asserted (500 on null). The workflow's cached scan is dropped afterwards so the
	 * next read re-hashes against the new style (156 g). Clearing {@code book.style} itself is not routed; it
	 * is the generic {@code PATCH /rest/model} seam (§10.1); the orphan it leaves behind is not re-adopted by
	 * the next PUT (see {@link #createOwnStyle}).
	 * <p>
	 * The read → resolve → create/patch → FK sequence runs under {@link #styleWriteLock} for the book, so two
	 * concurrent first PUTs cannot both create (the second sees the first's {@code book.style} and patches it)
	 * and a PUT cannot slip between a concurrent lock's check and its write. In-process only: the generic
	 * {@code PATCH /rest/model} seam and a second JVM are outside it (§6.C 161).
	 * <p>
	 * On a series chapter the write also holds the <b>series</b> stripe ({@link #underChapterStripes}), so a
	 * chapter PUT and a series PUT/lock of its series are serialized: a series lock cannot land between this
	 * PUT's lock check and its write.
	 */
	public static Map<String, Object> putStyle(BaseRecord user, String bookObjectId, Map<String, Object> body) {
		return underChapterStripes(user, bookObjectId, () -> putStyleLocked(user, bookObjectId, body));
	}

	/// Striped so the table is bounded; an unrelated book on the same stripe waits for one short write.
	private static final Object[] STYLE_WRITE_LOCKS = new Object[64];
	static {
		for(int i = 0; i < STYLE_WRITE_LOCKS.length; i++) {
			STYLE_WRITE_LOCKS[i] = new Object();
		}
	}

	private static int styleWriteSlot(String objectId) {
		int h = (objectId == null ? 0 : objectId.trim().hashCode());
		return Math.floorMod(h, STYLE_WRITE_LOCKS.length);
	}

	/** The stripe for a book or a series objectId - one table, so a book and a series key can collide (harmless: one short wait). */
	private static Object styleWriteLock(String objectId) {
		return STYLE_WRITE_LOCKS[styleWriteSlot(objectId)];
	}

	/**
	 * Run {@code body} holding the stripes of {@code a} and (when non-null) {@code b}, always acquired in
	 * ascending slot order and once when both keys land on the same slot - so no two callers can take the same
	 * pair in opposite orders. A caller holding one stripe never takes a second outside this method.
	 */
	private static <T> T underStyleStripes(String a, String b, java.util.function.Supplier<T> body) {
		int sa = styleWriteSlot(a);
		if(b == null || styleWriteSlot(b) == sa) {
			synchronized(STYLE_WRITE_LOCKS[sa]) {
				return body.get();
			}
		}
		int sb = styleWriteSlot(b);
		Object first = STYLE_WRITE_LOCKS[Math.min(sa, sb)];
		Object second = STYLE_WRITE_LOCKS[Math.max(sa, sb)];
		synchronized(first) {
			synchronized(second) {
				return body.get();
			}
		}
	}

	/**
	 * Chapter-path style writes ({@link #putStyle}, {@link #lockStyle}, {@link #clearStyleOverride}): the book's
	 * stripe plus, for a series chapter, the series' stripe ({@link #underStyleStripes}). The series stripe is
	 * derived from the {@link #requireBook} read made <b>before</b> locking (401/400/404 therefore precede any
	 * lock, exactly the gate order the locked body repeats). A chapter's {@code series} FK is immutable - written
	 * once by {@code PbBookUtil.createBook} - so it is deliberately not re-read inside the lock to re-derive the
	 * stripe. Races this does NOT cover: an edit of the LIBRARY style (no library stripe exists), and an edit of a
	 * style that is the locked {@code parent} of some other book (that book's stripe is not taken); both are
	 * bounded by the next write's lock check, not prevented.
	 */
	private static <T> T underChapterStripes(BaseRecord user, String bookObjectId, java.util.function.Supplier<T> body) {
		BaseRecord book = requireBook(user, bookObjectId);
		String bookKey = book.get(FieldNames.FIELD_OBJECT_ID);
		String seriesKey = fkObjectId(book, OlioFieldNames.FIELD_PB_SERIES, null);
		return underStyleStripes(bookKey != null ? bookKey : bookObjectId, seriesKey, body);
	}

	private static Map<String, Object> putStyleLocked(BaseRecord user, String bookObjectId, Map<String, Object> body) {
		BaseRecord book = requireBook(user, bookObjectId);
		requireBookUpdate(user, book, "edit the style");
		if(body == null || body.isEmpty()) {
			throw new PictureBookException(400, "A JSON object with at least one style field is required; accepted: " + STYLE_PUT_FIELDS);
		}
		for(String key : body.keySet()) {
			if(!STYLE_PUT_FIELDS.contains(key)) {
				throw new PictureBookException(400, "Unknown style field '" + key + "'; accepted: " + STYLE_PUT_FIELDS);
			}
		}
		long orgId = orgOf(user);
		Map<String, Object> values = new LinkedHashMap<>();
		for(Map.Entry<String, Object> e : body.entrySet()) {
			values.put(e.getKey(), styleValue(user, orgId, e.getKey(), e.getValue()));
		}

		PbStyleResolver.EffectiveStyle es = PbStyleResolver.resolve(user, book);
		BaseRecord own = ownStyle(book, es);
		BaseRecord lockedBy = es.lockedBy();
		if(lockedBy != null) {
			throw new PictureBookException(409, "Style '" + lockedBy.get(FieldNames.FIELD_NAME) + "' ("
				+ enumString(lockedBy, OlioFieldNames.FIELD_PB_SCOPE) + ", " + lockedBy.get(FieldNames.FIELD_OBJECT_ID)
				+ ") is locked - unlock it before editing" + (own != null && own == lockedBy ? " (POST /{book}/style/lock {\"locked\":false})" : ""));
		}
		if(values.containsKey(OlioFieldNames.FIELD_PB_PARENT)) {
			requireValidParent(user, own, (BaseRecord) values.get(OlioFieldNames.FIELD_PB_PARENT));
		}

		if(own == null) {
			createOwnStyle(user, book, orgId, values);
		}
		else {
			BaseRecord patch = PbGraphUtil.patchOf(own, OlioModelNames.MODEL_PB_STYLE, values.keySet().toArray(new String[0]));
			try {
				for(Map.Entry<String, Object> e : values.entrySet()) {
					patch.set(e.getKey(), e.getValue());
				}
			}
			catch(Exception e) {
				throw new PictureBookException(500, "Failed to assemble style patch: " + e.getMessage());
			}
			if(IOSystem.getActiveContext().getAccessPoint().update(user, patch) == null) {
				throw new PictureBookException(500, "Failed to update style " + own.get(FieldNames.FIELD_NAME)
					+ " - AccessPoint.update returned null (PBAC denial or validation failure; check the audit log)");
			}
			/// The style may be another book's parent: drop every cached scan whose chain read it.
			PbStaleUtil.touch(OlioModelNames.MODEL_PB_STYLE, own.get(FieldNames.FIELD_OBJECT_ID));
		}
		PbStaleUtil.touchBook(user, book);
		BaseRecord fresh = PbBookUtil.readBook(user, bookObjectId, orgId);
		if(fresh == null) {
			fresh = book;
		}
		return styleDto(user, fresh, PbStyleResolver.resolve(user, fresh));
	}

	/**
	 * Set or clear the lock on the book's OWN style (§4.1). Gate order: book 404 → {@link #requireBookUpdate}
	 * 403 → no own style 404 (an inherited style is locked from its own book or the library, never through a
	 * chapter) → patch of {@code locked} alone, result asserted. Unlocking changes no value, so nothing goes
	 * stale by itself; the first edit after it does, through the normal hash path. Runs under the book's
	 * {@link #styleWriteLock} like {@link #putStyle}.
	 */
	public static Map<String, Object> lockStyle(BaseRecord user, String bookObjectId, boolean locked) {
		return underChapterStripes(user, bookObjectId, () -> lockStyleLocked(user, bookObjectId, locked));
	}

	private static Map<String, Object> lockStyleLocked(BaseRecord user, String bookObjectId, boolean locked) {
		BaseRecord book = requireBook(user, bookObjectId);
		requireBookUpdate(user, book, "lock the style");
		PbStyleResolver.EffectiveStyle es = PbStyleResolver.resolve(user, book);
		BaseRecord own = ownStyle(book, es);
		if(own == null) {
			throw new PictureBookException(404, "The book has no style of its own to lock; PUT /{book}/style creates one");
		}
		BaseRecord patch = PbGraphUtil.patchOf(own, OlioModelNames.MODEL_PB_STYLE, OlioFieldNames.FIELD_PB_LOCKED);
		try {
			patch.set(OlioFieldNames.FIELD_PB_LOCKED, Boolean.valueOf(locked));
		}
		catch(Exception e) {
			throw new PictureBookException(500, "Failed to assemble lock patch: " + e.getMessage());
		}
		if(IOSystem.getActiveContext().getAccessPoint().update(user, patch) == null) {
			throw new PictureBookException(500, "Failed to persist locked=" + locked + " on style " + own.get(FieldNames.FIELD_NAME)
				+ " - AccessPoint.update returned null (PBAC denial or validation failure; check the audit log)");
		}
		return styleDto(user, book, PbStyleResolver.resolve(user, book));
	}

	// ─────────────────────────────── series style (series-level PictureBook style, 2026-12-04) ───────────────────────────────

	/** The style-field names {@link #clearStyleOverride} clears when no list is given: every PUT field except {@code photoreal}. */
	static final List<String> CLEARABLE_STYLE_FIELDS;
	static {
		List<String> f = new ArrayList<>(STYLE_PUT_FIELDS);
		f.remove(OlioFieldNames.FIELD_PB_PHOTOREAL);
		CLEARABLE_STYLE_FIELDS = Collections.unmodifiableList(f);
	}

	/** A series resolved for a series-style route: existence proven as the olio principal, the record itself read as the caller. */
	private static final class SeriesRef {
		/** The series row as the acting user read it - the only series data any DTO is built from. */
		private BaseRecord series;
		private String seriesObjectId;
		private String seriesSlug;
		/** {@code series.universe.name} from the existence read; null when the series has no world. */
		private String worldSlug;
		private long orgId;
		private org.cote.accountmanager.io.OrganizationContext octx;
	}

	/**
	 * The series, or a refusal: no principal 401 → blank id 400 → absent 404 (resolved as the olio principal, the
	 * series row's owner, purely to establish existence) → not readable by the caller 404 (same body, so a
	 * non-reader learns nothing). The slug is {@link PbSeriesUtil#seriesSlug} of the caller's read and must equal
	 * the name of the series' shared world when it has one (500 otherwise - the role and group paths are keyed by
	 * that slug).
	 */
	private static SeriesRef requireSeries(BaseRecord user, String seriesObjectId) {
		if(user == null) {
			throw new PictureBookException(401, "No authenticated principal");
		}
		if(seriesObjectId == null || seriesObjectId.trim().length() == 0) {
			throw new PictureBookException(400, "A seriesObjectId is required");
		}
		String oid = seriesObjectId.trim();
		long orgId = orgOf(user);
		org.cote.accountmanager.io.OrganizationContext octx = IOSystem.getActiveContext().findOrganizationContext(user);
		if(octx == null) {
			throw new PictureBookException(500, "Failed to find an organization context");
		}
		BaseRecord olioUser = IOSystem.getActiveContext().getFactory().findUser(OlioContext.OLIO_USER_NAME, orgId);
		if(olioUser == null) {
			throw new PictureBookException(500, "No olio principal in organization " + orgId);
		}
		BaseRecord existing = PbSeriesUtil.readSeries(olioUser, oid, orgId);
		if(existing == null) {
			throw new PictureBookException(404, "Series not found: " + oid);
		}
		BaseRecord series = PbSeriesUtil.readSeries(user, oid, orgId);
		if(series == null) {
			throw new PictureBookException(404, "Series not found: " + oid);
		}
		String slug = PbSeriesUtil.seriesSlug(series);
		if(slug == null || slug.isBlank()) {
			throw new PictureBookException(500, "Series " + oid + " has no slug in its name");
		}
		BaseRecord world = (existing.hasField(OlioFieldNames.FIELD_PB_UNIVERSE) ? existing.get(OlioFieldNames.FIELD_PB_UNIVERSE) : null);
		String worldSlug = (world != null && world.hasField(FieldNames.FIELD_NAME) ? (String) world.get(FieldNames.FIELD_NAME) : null);
		if(worldSlug != null && !worldSlug.equals(slug)) {
			throw new PictureBookException(500, "Series " + oid + " is named for slug '" + slug + "' but its shared world is '" + worldSlug + "'");
		}
		SeriesRef r = new SeriesRef();
		r.series = series;
		r.seriesObjectId = series.get(FieldNames.FIELD_OBJECT_ID);
		r.seriesSlug = slug;
		r.worldSlug = worldSlug;
		r.orgId = orgId;
		r.octx = octx;
		return r;
	}

	/**
	 * {@link #requireSeries} plus 403 unless the caller is entitled to the series
	 * ({@link PbOlioContextUtil#isEntitledToSeries}: org admin or a member of the series Writer/Admin role), and
	 * 500 when the series has no shared world (its style group lives in that world).
	 */
	private static SeriesRef requireSeriesUpdate(BaseRecord user, String seriesObjectId, String what) {
		SeriesRef r = requireSeries(user, seriesObjectId);
		if(!PbOlioContextUtil.isEntitledToSeries(user, r.octx, r.seriesSlug)) {
			throw new PictureBookException(403, "Not authorized to " + what + " of this series");
		}
		if(r.worldSlug == null) {
			throw new PictureBookException(500, "Series '" + r.seriesSlug + "' has no shared world to hold its style");
		}
		return r;
	}

	/** The chapters of a series the caller can read, ascending by ordinal, and whether the candidate cap cut the list. */
	static final class ReadableChapters {
		final List<BaseRecord> books = new ArrayList<>();
		boolean truncated;
	}

	/**
	 * The series' chapter books readable by {@code user}: candidates enumerated by the {@code series} FK RECORD
	 * through the raw search (a bounded, internal enumeration - this series, never the org), each then read as
	 * the acting user through {@link PbBookUtil#readBook} (the real authorization boundary; an unreadable chapter
	 * is dropped). Ascending by {@code chapter}, uncached. {@code cap > 0} limits the candidates and sets
	 * {@link ReadableChapters#truncated} when more exist; {@code cap <= 0} is uncapped (what
	 * {@link #listSeriesBooks} uses, unchanged). See {@link #listSeriesBooks} for why the series FK only scopes.
	 */
	static ReadableChapters readableChapters(BaseRecord user, BaseRecord series, long orgId, int cap) {
		Query q = QueryUtil.createQuery(OlioModelNames.MODEL_PB_BOOK, OlioFieldNames.FIELD_PB_SERIES, series);
		q.field(FieldNames.FIELD_ORGANIZATION_ID, orgId);
		q.setRequest(new String[] { FieldNames.FIELD_ID, FieldNames.FIELD_OBJECT_ID, OlioFieldNames.FIELD_PB_CHAPTER });
		q.setValue(FieldNames.FIELD_SORT_FIELD, OlioFieldNames.FIELD_PB_CHAPTER);
		q.setValue(FieldNames.FIELD_ORDER, OrderEnumType.ASCENDING.toString());
		if(cap > 0) {
			q.setRequestRange(0L, cap + 1);
		}
		q.setCache(false);
		BaseRecord[] candidates = IOSystem.getActiveContext().getSearch().findRecords(q);
		ReadableChapters out = new ReadableChapters();
		if(candidates == null) {
			return out;
		}
		int n = 0;
		for(BaseRecord cand : candidates) {
			if(cap > 0 && n >= cap) {
				out.truncated = true;
				break;
			}
			n++;
			String candObjectId = cand.get(FieldNames.FIELD_OBJECT_ID);
			if(candObjectId == null) {
				continue;
			}
			BaseRecord book = PbBookUtil.readBook(user, candObjectId, orgId);
			if(book != null) {
				out.books.add(book);
			}
		}
		return out;
	}

	/**
	 * Read a series' style: {@code GET /series/{seriesObjectId}/style}. Find-only - never creates a style, a group
	 * or an FK. Gate order: 401 → 400 → 404 (absent, or not readable by the caller). Every value in the DTO comes
	 * from reads made as the caller ({@link PbStyleResolver#resolveSeries}, per-chapter {@code readBook} /
	 * {@code readStyle}); the olio-principal read only proves existence. Who can read the series row: any universe
	 * Reader, whether or not a style is set - {@code olio.pb.series.style} is {@code followReference: false}
	 * (Stephen, 2026-12-04), so PBAC no longer requires read on the style to read the row. The style is authorized
	 * on its own read inside the resolver: a universe Reader not entitled to the series world gets 200 with the
	 * series identity, {@code canEdit:false}, {@code chapters: []}, an empty chain, no effective values from the
	 * series style, {@code truncatedAt} = the series style's objectId and {@code truncatedModel} =
	 * {@code olio.pb.style}; a caller with no universe role gets 404 ({@code TestPbSeriesStyle} case05). Shape: {@code {seriesObjectId, seriesName, seriesTitle, canEdit, own,
	 * styleGroupId, effective:{fields, taskModels, taskModelSources, qualityPreset, pageFormat, sdConfigName,
	 * sources, origins}, chain:[{objectId, name, scope, locked, origin}], lockedBy, truncatedAt, truncatedModel,
	 * cycleDetected, complete, chapters:[{bookObjectId, name, slug, chapter, ownStyleObjectId, ownLocked,
	 * ownUnreadable, overrides[], taskModelOverrides[], parent, photorealPinned}], chaptersTruncated}}.
	 * {@code canEdit} is informational (the write routes re-check); chapters are capped at
	 * {@link #LIST_BOOKS_CANDIDATE_CAP} candidates.
	 */
	public static Map<String, Object> getSeriesStyle(BaseRecord user, String seriesObjectId) {
		SeriesRef sr = requireSeries(user, seriesObjectId);
		PbStyleResolver.EffectiveStyle es = PbStyleResolver.resolveSeries(user, sr.series);
		ReadableChapters rc = readableChapters(user, sr.series, sr.orgId, LIST_BOOKS_CANDIDATE_CAP);
		return seriesStyleDto(user, sr, es, rc);
	}

	/**
	 * Create or update the series' own SERIES-scope style: {@code PUT /series/{seriesObjectId}/style}, under the
	 * series' {@link #styleWriteLock stripe}. Gate order: 404 ({@link #requireSeries}) → 403
	 * ({@link #requireSeriesUpdate}) → 400 (body: {@link #STYLE_PUT_FIELDS} and {@link #styleValue}, exactly as
	 * {@link #putStyle}) → 409 when any hop of the series chain is locked → 409 when {@code series.style} is set but
	 * unreadable → write.
	 * <p>
	 * {@code parent}: {@link #requireValidParent} (not itself, no cycle back, the resulting chain - series style +
	 * parent chain + library chain - within {@link PbStyleResolver#MAX_DEPTH}) and the parent's scope must be
	 * SERIES or LIBRARY (400). Chapters whose chain becomes truncated by the write are reported in
	 * {@code chaptersNowTruncated} (readable chapters only).
	 * <p>
	 * Create (no series style yet): the group is {@code PbBookUtil.bookGroupPath(seriesSlug)} - the series world's
	 * Book group - found with {@code findPath} only (500 when missing; never {@code makePath}). A readable style
	 * named {@code <seriesSlug>-series-style} in that group is <b>adopted</b> only when its name matches exactly, its
	 * {@code groupId} is that group, its scope is SERIES, the caller may update it, and it passes the same lock /
	 * parent / depth validation as this PUT; otherwise a new style is created - suffixed like {@link #createOwnStyle}
	 * when the name is taken - through {@code AccessPoint.create} as the caller. Then {@code series.style} is
	 * written as the olio principal (see the comment at the write - a deliberate PBAC bypass). Update: a patch of
	 * exactly the changed fields through {@code AccessPoint.update} as the caller, result asserted; the FK is never
	 * re-pointed.
	 * <p>
	 * Response: the GET DTO plus {@code affectedLockedChapters[{bookObjectId, name}]} - readable chapters whose own
	 * style is locked and whose effective values changed (before/after resolve as the caller; readable chapters
	 * only, capped at {@link #LIST_BOOKS_CANDIDATE_CAP}) - and {@code chaptersNowTruncated}. Then the cached drift
	 * scans that read the series or its style are dropped ({@code PbStaleUtil.touch}). <b>Cross-JVM bound:</b> the
	 * stripe and the scan invalidation are in-process; a second Service7 or Console7 sees the change on its next
	 * read after at most the 30 s scan TTL, and is not serialized against this write.
	 */
	public static Map<String, Object> putSeriesStyle(BaseRecord user, String seriesObjectId, Map<String, Object> body) {
		synchronized(styleWriteLock(seriesObjectId)) {
			return putSeriesStyleLocked(user, seriesObjectId, body);
		}
	}

	private static Map<String, Object> putSeriesStyleLocked(BaseRecord user, String seriesObjectId, Map<String, Object> body) {
		SeriesRef sr = requireSeriesUpdate(user, seriesObjectId, "edit the style");
		if(body == null || body.isEmpty()) {
			throw new PictureBookException(400, "A JSON object with at least one style field is required; accepted: " + STYLE_PUT_FIELDS);
		}
		for(String key : body.keySet()) {
			if(!STYLE_PUT_FIELDS.contains(key)) {
				throw new PictureBookException(400, "Unknown style field '" + key + "'; accepted: " + STYLE_PUT_FIELDS);
			}
		}
		long orgId = sr.orgId;
		Map<String, Object> values = new LinkedHashMap<>();
		for(Map.Entry<String, Object> e : body.entrySet()) {
			values.put(e.getKey(), styleValue(user, orgId, e.getKey(), e.getValue()));
		}

		PbStyleResolver.EffectiveStyle es = PbStyleResolver.resolveSeries(user, sr.series);
		BaseRecord lockedBy = es.lockedBy();
		if(lockedBy != null) {
			throw new PictureBookException(409, "Style '" + lockedBy.get(FieldNames.FIELD_NAME) + "' ("
				+ enumString(lockedBy, OlioFieldNames.FIELD_PB_SCOPE) + ", " + lockedBy.get(FieldNames.FIELD_OBJECT_ID)
				+ ") is locked - unlock it before editing the series style");
		}
		BaseRecord own = ownStyleOf(sr.series, es, "series");
		if(values.containsKey(OlioFieldNames.FIELD_PB_PARENT)) {
			requireSeriesParent(user, own, (BaseRecord) values.get(OlioFieldNames.FIELD_PB_PARENT));
		}

		/// Before: every readable chapter's effective values, to report locked chapters whose look this write moves.
		ReadableChapters rc = readableChapters(user, sr.series, orgId, LIST_BOOKS_CANDIDATE_CAP);
		Map<String, String> beforeFp = new HashMap<>();
		Map<String, Boolean> beforeComplete = new HashMap<>();
		for(BaseRecord b : rc.books) {
			PbStyleResolver.EffectiveStyle bes = PbStyleResolver.resolve(user, b);
			beforeFp.put(b.get(FieldNames.FIELD_OBJECT_ID), styleFingerprint(bes));
			beforeComplete.put(b.get(FieldNames.FIELD_OBJECT_ID), Boolean.valueOf(bes.isComplete()));
		}

		String styleOid;
		String adopted = null;
		if(own == null) {
			CreatedOrAdopted ca = createOrAdoptSeriesStyle(user, sr, values);
			styleOid = ca.style.get(FieldNames.FIELD_OBJECT_ID);
			if(ca.adopted) {
				adopted = styleOid;
			}
			writeSeriesStyleFk(user, sr, ca.style);
		}
		else {
			styleOid = own.get(FieldNames.FIELD_OBJECT_ID);
			patchStyleValues(user, own, values);
		}
		PbStaleUtil.touch(OlioModelNames.MODEL_PB_SERIES, sr.seriesObjectId);
		PbStaleUtil.touch(OlioModelNames.MODEL_PB_STYLE, styleOid);

		SeriesRef fresh = requireSeries(user, sr.seriesObjectId);
		PbStyleResolver.EffectiveStyle after = PbStyleResolver.resolveSeries(user, fresh.series);
		List<Map<String, Object>> affected = new ArrayList<>();
		List<Map<String, Object>> nowTruncated = new ArrayList<>();
		for(BaseRecord b : rc.books) {
			String boid = b.get(FieldNames.FIELD_OBJECT_ID);
			PbStyleResolver.EffectiveStyle aes = PbStyleResolver.resolve(user, b);
			BaseRecord bown = ownStyleOrNull(b, aes);
			boolean ownLocked = (bown != null && Boolean.TRUE.equals(bown.get(OlioFieldNames.FIELD_PB_LOCKED)));
			if(ownLocked && !styleFingerprint(aes).equals(beforeFp.get(boid))) {
				Map<String, Object> m = new LinkedHashMap<>();
				m.put("bookObjectId", boid);
				m.put("name", b.get(FieldNames.FIELD_NAME));
				affected.add(m);
			}
			if(Boolean.TRUE.equals(beforeComplete.get(boid)) && !aes.isComplete()) {
				Map<String, Object> m = new LinkedHashMap<>();
				m.put("bookObjectId", boid);
				m.put("name", b.get(FieldNames.FIELD_NAME));
				m.put("truncatedAt", aes.truncatedAt());
				m.put("cycleDetected", Boolean.valueOf(aes.cycleDetected()));
				nowTruncated.add(m);
			}
		}
		Map<String, Object> out = seriesStyleDto(user, fresh, after, rc);
		out.put("affectedLockedChapters", affected);
		out.put("chaptersNowTruncated", nowTruncated);
		out.put("adoptedStyleObjectId", adopted);
		return out;
	}

	/// What createOrAdoptSeriesStyle settled on: the style (re-read as the caller) and whether it pre-existed.
	private static final class CreatedOrAdopted {
		private final BaseRecord style;
		private final boolean adopted;

		private CreatedOrAdopted(BaseRecord style, boolean adopted) {
			this.style = style;
			this.adopted = adopted;
		}
	}

	/**
	 * Lock or unlock the series' own style: {@code POST /series/{seriesObjectId}/style/lock}, under the series'
	 * stripe. Gate order: 404 → 403 → 409 when {@code series.style} is set but unreadable → 404 when the series has
	 * no style → patch of {@code locked} alone as the caller, result asserted. No drift-scan touch: a lock changes
	 * no value.
	 */
	public static Map<String, Object> lockSeriesStyle(BaseRecord user, String seriesObjectId, boolean locked) {
		synchronized(styleWriteLock(seriesObjectId)) {
			SeriesRef sr = requireSeriesUpdate(user, seriesObjectId, "lock the style");
			PbStyleResolver.EffectiveStyle es = PbStyleResolver.resolveSeries(user, sr.series);
			BaseRecord own = ownStyleOf(sr.series, es, "series");
			if(own == null) {
				throw new PictureBookException(404, "The series has no style to lock; PUT /series/{seriesObjectId}/style creates one");
			}
			BaseRecord patch = PbGraphUtil.patchOf(own, OlioModelNames.MODEL_PB_STYLE, OlioFieldNames.FIELD_PB_LOCKED);
			try {
				patch.set(OlioFieldNames.FIELD_PB_LOCKED, Boolean.valueOf(locked));
			}
			catch(Exception e) {
				throw new PictureBookException(500, "Failed to assemble lock patch: " + e.getMessage());
			}
			if(IOSystem.getActiveContext().getAccessPoint().update(user, patch) == null) {
				throw new PictureBookException(500, "Failed to persist locked=" + locked + " on series style " + own.get(FieldNames.FIELD_NAME)
					+ " - AccessPoint.update returned null (PBAC denial or validation failure; check the audit log)");
			}
			SeriesRef fresh = requireSeries(user, sr.seriesObjectId);
			return seriesStyleDto(user, fresh, PbStyleResolver.resolveSeries(user, fresh.series),
				readableChapters(user, fresh.series, fresh.orgId, LIST_BOOKS_CANDIDATE_CAP));
		}
	}

	/**
	 * Clear fields of a chapter's OWN style so they inherit again: {@code POST /{bookObjectId}/style/clear}
	 * {@code {fields?: [...]}}. Gate order: book 404 → {@link #requireBookUpdate} 403 → 400 for an empty list or a
	 * field outside {@link #STYLE_PUT_FIELDS} → no own style: the unchanged DTO, no write and <b>no create</b> → 409
	 * when the own style itself is locked (an inherited lock - series or library - does not block clearing an
	 * override; Stephen 2026-12-04) → patch, as the caller, of exactly the requested fields the own style actually
	 * sets ({@code styleValue(user, orgId, f, null)}), result asserted. {@code fields} null = every
	 * {@link #CLEARABLE_STYLE_FIELDS} field ({@code STYLE_FIELDS} + {@code parent}; never {@code name}).
	 * {@code photoreal} cannot be cleared - it is a boolean with no unset state - so it is left as stored and named
	 * in {@code notCleared} when asked for. Nothing to clear is a no-op: no write, no scan touch. Otherwise the
	 * book's scan and every scan that read the style are dropped. Returns the style DTO plus {@code cleared[]} and
	 * {@code previous{field: own value before}} (photoreal excluded). Holds the book and series stripes
	 * ({@link #underChapterStripes}).
	 */
	public static Map<String, Object> clearStyleOverride(BaseRecord user, String bookObjectId, List<String> fields) {
		return underChapterStripes(user, bookObjectId, () -> clearStyleOverrideLocked(user, bookObjectId, fields));
	}

	private static Map<String, Object> clearStyleOverrideLocked(BaseRecord user, String bookObjectId, List<String> fields) {
		BaseRecord book = requireBook(user, bookObjectId);
		requireBookUpdate(user, book, "clear style overrides");
		List<String> requested;
		List<String> notCleared = new ArrayList<>();
		if(fields == null) {
			requested = new ArrayList<>(CLEARABLE_STYLE_FIELDS);
		}
		else {
			if(fields.isEmpty()) {
				throw new PictureBookException(400, "fields must name at least one style field, or be omitted to clear every override; accepted: " + STYLE_PUT_FIELDS);
			}
			requested = new ArrayList<>();
			for(String f : fields) {
				if(f == null || !STYLE_PUT_FIELDS.contains(f)) {
					throw new PictureBookException(400, "Unknown style field '" + f + "'; accepted: " + STYLE_PUT_FIELDS);
				}
				if(OlioFieldNames.FIELD_PB_PHOTOREAL.equals(f)) {
					if(!notCleared.contains(f)) {
						notCleared.add(f);
					}
					continue;
				}
				if(!requested.contains(f)) {
					requested.add(f);
				}
			}
		}
		long orgId = orgOf(user);
		PbStyleResolver.EffectiveStyle es = PbStyleResolver.resolve(user, book);
		BaseRecord own = ownStyle(book, es);
		if(own == null) {
			Map<String, Object> dto = styleDto(user, book, es);
			dto.put("cleared", new ArrayList<>());
			dto.put("previous", new LinkedHashMap<>());
			dto.put("notCleared", notCleared);
			return dto;
		}
		if(Boolean.TRUE.equals(own.get(OlioFieldNames.FIELD_PB_LOCKED))) {
			throw new PictureBookException(409, "This book's own style '" + own.get(FieldNames.FIELD_NAME) + "' ("
				+ own.get(FieldNames.FIELD_OBJECT_ID) + ") is locked - unlock it before clearing overrides"
				+ " (POST /{book}/style/lock {\"locked\":false})");
		}
		List<String> toClear = new ArrayList<>();
		for(String f : requested) {
			if(storedSet(own, f)) {
				toClear.add(f);
			}
		}
		Map<String, Object> previous = new LinkedHashMap<>();
		if(!toClear.isEmpty()) {
			Map<String, Object> ownDto = ownStyleDto(own);
			@SuppressWarnings("unchecked")
			Map<String, Object> ownFields = (Map<String, Object>) ownDto.get("fields");
			for(String f : toClear) {
				previous.put(f, OlioFieldNames.FIELD_PB_PARENT.equals(f) ? ownDto.get("parent") : ownFields.get(f));
			}
			Map<String, Object> values = new LinkedHashMap<>();
			for(String f : toClear) {
				values.put(f, styleValue(user, orgId, f, null));
			}
			patchStyleValues(user, own, values);
			PbStaleUtil.touchBook(user, book);
			PbStaleUtil.touch(OlioModelNames.MODEL_PB_STYLE, own.get(FieldNames.FIELD_OBJECT_ID));
		}
		BaseRecord fresh = PbBookUtil.readBook(user, bookObjectId, orgId);
		if(fresh == null) {
			fresh = book;
		}
		Map<String, Object> dto = styleDto(user, fresh, toClear.isEmpty() ? es : PbStyleResolver.resolve(user, fresh));
		dto.put("cleared", toClear);
		dto.put("previous", previous);
		dto.put("notCleared", notCleared);
		return dto;
	}

	/** Whether the stored own style carries a value for {@code field} that clearing would change. */
	private static boolean storedSet(BaseRecord style, String field) {
		if(!style.hasField(field)) {
			return false;
		}
		switch(field) {
			case OlioFieldNames.FIELD_PB_SD_CONFIG:
				return PbStyleUtil.sdConfigId(style) > 0L;
			case OlioFieldNames.FIELD_PB_PARENT:
				return PbStyleResolver.identity(style.get(field)) != null;
			case OlioFieldNames.FIELD_PB_CUSTOM_WIDTH:
			case OlioFieldNames.FIELD_PB_CUSTOM_HEIGHT: {
				Object v = style.get(field);
				return v instanceof Number && ((Number) v).intValue() > 0;
			}
			case OlioFieldNames.FIELD_PB_PAGE_FORMAT:
			case OlioFieldNames.FIELD_PB_QUALITY_PRESET: {
				String s = enumString(style, field);
				return s != null && !s.isBlank() && !"UNKNOWN".equalsIgnoreCase(s);
			}
			default: {
				Object v = style.get(field);
				return v != null && !v.toString().isEmpty();
			}
		}
	}

	/// A patch of exactly {@code values} on {@code style}, as the caller; a null update result is a 500.
	private static void patchStyleValues(BaseRecord user, BaseRecord style, Map<String, Object> values) {
		BaseRecord patch = PbGraphUtil.patchOf(style, OlioModelNames.MODEL_PB_STYLE, values.keySet().toArray(new String[0]));
		try {
			for(Map.Entry<String, Object> e : values.entrySet()) {
				patch.set(e.getKey(), e.getValue());
			}
		}
		catch(Exception e) {
			throw new PictureBookException(500, "Failed to assemble style patch: " + e.getMessage());
		}
		if(IOSystem.getActiveContext().getAccessPoint().update(user, patch) == null) {
			throw new PictureBookException(500, "Failed to update style " + style.get(FieldNames.FIELD_NAME)
				+ " - AccessPoint.update returned null (PBAC denial or validation failure; check the audit log)");
		}
	}

	/** {@link #requireValidParent} plus the series rule: a series style inherits only from a SERIES or LIBRARY style. */
	private static void requireSeriesParent(BaseRecord user, BaseRecord own, BaseRecord parent) {
		if(parent == null) {
			return;
		}
		String scope = enumString(parent, OlioFieldNames.FIELD_PB_SCOPE);
		if(scope == null || !(PbStyleScopeEnumType.SERIES.name().equalsIgnoreCase(scope) || PbStyleScopeEnumType.LIBRARY.name().equalsIgnoreCase(scope))) {
			throw new PictureBookException(400, "A series style's parent must be a SERIES or LIBRARY style; "
				+ parent.get(FieldNames.FIELD_OBJECT_ID) + " is " + scope);
		}
		/// Not itself, no cycle back, and series style + parent chain + library chain + 1 within MAX_DEPTH (the
		/// parent's resolveFromStyle chain already includes the library tail).
		requireValidParent(user, own, parent);
	}

	/**
	 * Create the series' SERIES-scope style, or adopt an existing one, in the series world's Book group. Returns the
	 * style re-read as the caller and whether it was adopted (pre-existed) rather than created.
	 */
	private static CreatedOrAdopted createOrAdoptSeriesStyle(BaseRecord user, SeriesRef sr, Map<String, Object> values) {
		long orgId = sr.orgId;
		String groupPath = PbBookUtil.bookGroupPath(sr.seriesSlug);
		BaseRecord group = IOSystem.getActiveContext().getPathUtil().findPath(user, ModelNames.MODEL_GROUP, groupPath,
			org.cote.accountmanager.schema.type.GroupEnumType.DATA.toString(), orgId);
		if(group == null || group.get(FieldNames.FIELD_ID) == null) {
			throw new PictureBookException(500, "The series style group " + groupPath + " does not exist (it is created with the series world, never by a style write)");
		}
		long groupId = ((Number) group.get(FieldNames.FIELD_ID)).longValue();
		String baseName = sr.seriesSlug + "-series-style";
		BaseRecord taken = PbStyleUtil.findStyleByName(user, baseName, groupId, orgId);
		if(taken != null && adoptable(user, taken, baseName, groupId, values)) {
			logger.info("Adopting existing series style " + taken.get(FieldNames.FIELD_OBJECT_ID) + " ('" + baseName
				+ "') for series " + sr.seriesObjectId);
			patchStyleValues(user, taken, values);
			BaseRecord read = PbStyleUtil.readStyle(user, (String) taken.get(FieldNames.FIELD_OBJECT_ID), orgId);
			if(read == null) {
				throw new PictureBookException(500, "Adopted series style " + taken.get(FieldNames.FIELD_OBJECT_ID) + " cannot be read back");
			}
			return new CreatedOrAdopted(read, true);
		}
		String name = baseName;
		if(taken != null) {
			name = baseName + "-" + UUID.randomUUID().toString().substring(0, 8);
			logger.info("Style '" + baseName + "' already exists in the series group as " + taken.get(FieldNames.FIELD_OBJECT_ID)
				+ " but is not adoptable - creating '" + name + "' instead");
		}
		BaseRecord style;
		try {
			style = RecordFactory.newInstance(OlioModelNames.MODEL_PB_STYLE);
			style.set(FieldNames.FIELD_NAME, name);
			style.set(FieldNames.FIELD_GROUP_ID, Long.valueOf(groupId));
			IOSystem.getActiveContext().getRecordUtil().applyOwnership(user, style, orgId);
			style.set(OlioFieldNames.FIELD_PB_SCOPE, PbStyleScopeEnumType.SERIES.toString());
			for(Map.Entry<String, Object> e : values.entrySet()) {
				style.set(e.getKey(), e.getValue());
			}
		}
		catch(Exception e) {
			throw new PictureBookException(500, "Failed to assemble the series style: " + e.getMessage());
		}
		BaseRecord created = IOSystem.getActiveContext().getAccessPoint().create(user, style);
		if(created == null) {
			throw new PictureBookException(500, "Failed to create style '" + name + "' in the series group"
				+ " - AccessPoint.create returned null (PBAC denial, validation failure, or a style this user cannot read"
				+ " already holds that name in the group; check the audit log)");
		}
		String styleOid = created.get(FieldNames.FIELD_OBJECT_ID);
		BaseRecord fresh = PbStyleUtil.readStyle(user, styleOid, orgId);
		if(fresh == null) {
			throw new PictureBookException(500, "Series style '" + name + "' was created as " + styleOid + " but cannot be read back");
		}
		return new CreatedOrAdopted(fresh, false);
	}

	/**
	 * Whether a same-named style in the series group may become the series style: exact name, that group, scope
	 * SERIES, the caller may update it, and it passes the PUT's own validation - nothing in its chain locked, its
	 * chain complete and within depth, its stored parent (or the body's new one) a valid SERIES/LIBRARY parent.
	 */
	private static boolean adoptable(BaseRecord user, BaseRecord taken, String name, long groupId, Map<String, Object> values) {
		if(!name.equals(taken.get(FieldNames.FIELD_NAME))) {
			return false;
		}
		Object gid = taken.get(FieldNames.FIELD_GROUP_ID);
		if(!(gid instanceof Number) || ((Number) gid).longValue() != groupId) {
			return false;
		}
		if(!PbStyleScopeEnumType.SERIES.name().equalsIgnoreCase(enumString(taken, OlioFieldNames.FIELD_PB_SCOPE))) {
			return false;
		}
		PolicyResponseType prr = IOSystem.getActiveContext().getAuthorizationUtil().canUpdate(user, user, taken);
		if(prr == null || prr.getType() != PolicyResponseEnumType.PERMIT) {
			return false;
		}
		PbStyleResolver.EffectiveStyle tes = PbStyleResolver.resolveFromStyle(user, taken);
		if(!tes.isComplete() || tes.lockedBy() != null) {
			return false;
		}
		try {
			if(values.containsKey(OlioFieldNames.FIELD_PB_PARENT)) {
				requireSeriesParent(user, taken, (BaseRecord) values.get(OlioFieldNames.FIELD_PB_PARENT));
			}
			else {
				BaseRecord pref = (taken.hasField(OlioFieldNames.FIELD_PB_PARENT) ? taken.get(OlioFieldNames.FIELD_PB_PARENT) : null);
				if(PbStyleResolver.identity(pref) != null) {
					BaseRecord parent = PbStyleUtil.readStyle(user, pref, orgOf(user));
					if(parent == null) {
						return false;
					}
					requireSeriesParent(user, taken, parent);
				}
			}
		}
		catch(PictureBookException e) {
			logger.info("Not adopting " + taken.get(FieldNames.FIELD_OBJECT_ID) + ": " + e.getMessage());
			return false;
		}
		return true;
	}

	/**
	 * Point {@code series.style} at the style this call created or adopted, then prove it by re-reading the series
	 * as the caller.
	 */
	private static void writeSeriesStyleFk(BaseRecord user, SeriesRef sr, BaseRecord style) {
		/// DELIBERATE PBAC BYPASS. The series row lives in the universe's own Book group
		/// (PbOlioContextUtil.seriesRowGroupPath), where the universe Reader role holds Read only, so no acting user -
		/// not even a series Writer - can update it through AccessPoint. Every series-row write is therefore the olio
		/// principal's, through RecordUtil, exactly as PbSeriesUtil.getCreateSeries links series.universe
		/// (PbSeriesUtil.java:144-146) and incrementBookCount maintains bookCount. Preconditions enforced here:
		///  (i)  only reached after requireSeriesUpdate passed - the caller is entitled to this series;
		///  (ii) the value is the style created or adopted (and validated) in THIS call, never a client-supplied
		///       objectId; the update path never re-points the FK;
		///  (iii) PATCH-shaped through PbGraphUtil.patchOf (identity + name + style only);
		///  (iv) the boolean is checked (500 on false) and the FK is re-read as the caller and asserted.
		BaseRecord patch = PbGraphUtil.patchOf(sr.series, OlioModelNames.MODEL_PB_SERIES, OlioFieldNames.FIELD_STYLE);
		try {
			patch.set(OlioFieldNames.FIELD_STYLE, style);
		}
		catch(Exception e) {
			throw new PictureBookException(500, "Failed to assemble the series.style patch: " + e.getMessage());
		}
		String styleOid = style.get(FieldNames.FIELD_OBJECT_ID);
		if(!IOSystem.getActiveContext().getRecordUtil().updateRecord(patch)) {
			throw new PictureBookException(500, "Series style " + styleOid + " exists but series.style could not be written");
		}
		BaseRecord back = PbSeriesUtil.readSeries(user, sr.seriesObjectId, sr.orgId);
		BaseRecord ref = (back != null && back.hasField(OlioFieldNames.FIELD_STYLE) ? back.get(OlioFieldNames.FIELD_STYLE) : null);
		String got = (ref != null && ref.hasField(FieldNames.FIELD_OBJECT_ID) ? ref.get(FieldNames.FIELD_OBJECT_ID) : null);
		if(!styleOid.equals(got)) {
			throw new PictureBookException(500, "series.style reads back as " + got + ", expected " + styleOid);
		}
	}

	/**
	 * The holder's own style ({@code book.style} / {@code series.style}) matched against hop 0, null when it names
	 * none, 409 when it names one the caller could not read (see {@link #ownStyle}).
	 */
	private static BaseRecord ownStyleOf(BaseRecord holder, PbStyleResolver.EffectiveStyle es, String what) {
		BaseRecord ref = (holder.hasField(OlioFieldNames.FIELD_STYLE) ? holder.get(OlioFieldNames.FIELD_STYLE) : null);
		String key = PbStyleResolver.identity(ref);
		if(key == null) {
			return null;
		}
		if(!es.chain().isEmpty()) {
			BaseRecord first = es.chain().get(0);
			if(key.equals(first.get(FieldNames.FIELD_OBJECT_ID)) || key.equals(PbStyleResolver.identity(first))) {
				return first;
			}
		}
		throw new PictureBookException(409, "The " + what + "'s style " + key + " could not be read"
			+ (es.truncatedAt() != null ? " (chain truncated at " + es.truncatedAt() + ")" : "")
			+ "; repair or clear " + what + ".style before editing");
	}

	private static BaseRecord ownStyleOrNull(BaseRecord holder, PbStyleResolver.EffectiveStyle es) {
		try {
			return ownStyleOf(holder, es, "book");
		}
		catch(PictureBookException e) {
			return null;
		}
	}

	/// Everything that makes a chapter look different: the hashed style values plus the nearest config id.
	private static String styleFingerprint(PbStyleResolver.EffectiveStyle es) {
		return es.canonicalStyle() + "|sdConfig=" + es.value(OlioFieldNames.FIELD_PB_SD_CONFIG) + "|complete=" + es.isComplete();
	}

	private static Map<String, Object> seriesStyleDto(BaseRecord user, SeriesRef sr, PbStyleResolver.EffectiveStyle es, ReadableChapters rc) {
		Map<String, Object> out = new LinkedHashMap<>();
		BaseRecord series = sr.series;
		out.put("seriesObjectId", sr.seriesObjectId);
		out.put("seriesName", series.get(FieldNames.FIELD_NAME));
		out.put("seriesTitle", series.get(FieldNames.FIELD_DESCRIPTION));
		boolean canEdit = PbOlioContextUtil.isEntitledToSeries(user, sr.octx, sr.seriesSlug);
		out.put("canEdit", Boolean.valueOf(canEdit));
		BaseRecord own = null;
		try {
			own = ownStyleOf(series, es, "series");
		}
		catch(PictureBookException e) {
			own = null;
		}
		out.put("own", (own != null ? ownStyleDto(own) : null));
		Object styleGroupId = null;
		if(own != null) {
			styleGroupId = own.get(FieldNames.FIELD_GROUP_ID);
		}
		else if(canEdit) {
			BaseRecord g = IOSystem.getActiveContext().getPathUtil().findPath(user, ModelNames.MODEL_GROUP,
				PbBookUtil.bookGroupPath(sr.seriesSlug), org.cote.accountmanager.schema.type.GroupEnumType.DATA.toString(), sr.orgId);
			styleGroupId = (g != null ? g.get(FieldNames.FIELD_ID) : null);
		}
		out.put("styleGroupId", styleGroupId);
		out.put("effective", effectiveDto(es));
		out.put("chain", chainDto(es));
		out.put("lockedBy", (es.lockedBy() != null ? es.lockedBy().get(FieldNames.FIELD_OBJECT_ID) : null));
		out.put("truncatedAt", es.truncatedAt());
		out.put("truncatedModel", es.truncatedModel());
		out.put("cycleDetected", Boolean.valueOf(es.cycleDetected()));
		out.put("complete", Boolean.valueOf(es.isComplete()));
		List<Map<String, Object>> chapters = new ArrayList<>();
		for(BaseRecord b : rc.books) {
			chapters.add(chapterStyleDto(user, b, sr.orgId));
		}
		out.put("chapters", chapters);
		out.put("chaptersTruncated", Boolean.valueOf(rc.truncated));
		return out;
	}

	/// One chapter's own-style summary for the series DTO, read as the caller; an unreadable own style is reported.
	private static Map<String, Object> chapterStyleDto(BaseRecord user, BaseRecord book, long orgId) {
		Map<String, Object> m = new LinkedHashMap<>();
		m.put("bookObjectId", book.get(FieldNames.FIELD_OBJECT_ID));
		m.put("name", book.get(FieldNames.FIELD_NAME));
		m.put("slug", book.get(OlioFieldNames.FIELD_PB_SLUG));
		m.put("chapter", book.get(OlioFieldNames.FIELD_PB_CHAPTER));
		BaseRecord ref = (book.hasField(OlioFieldNames.FIELD_STYLE) ? book.get(OlioFieldNames.FIELD_STYLE) : null);
		String key = PbStyleResolver.identity(ref);
		BaseRecord own = (key != null ? PbStyleUtil.readStyle(user, ref, orgId) : null);
		List<String> overrides = new ArrayList<>();
		List<String> taskOverrides = new ArrayList<>();
		String parent = null;
		if(own != null) {
			for(String f : PbStyleResolver.STYLE_FIELDS) {
				if(OlioFieldNames.FIELD_PB_SD_CONFIG.equals(f)) {
					if(PbStyleUtil.sdConfigId(own) > 0L) {
						overrides.add(f);
					}
				}
				else if(OlioFieldNames.FIELD_PB_TASK_MODELS.equals(f)) {
					Map<PbModelTaskEnumType, String> tm = ModelTaskKeys.parseTaskModels(
						own.hasField(f) ? (String) own.get(f) : null);
					for(PbModelTaskEnumType t : tm.keySet()) {
						String k = ModelTaskKeys.key(t);
						if(k != null) {
							taskOverrides.add(k);
						}
					}
					if(!taskOverrides.isEmpty()) {
						overrides.add(f);
					}
				}
				else if(OlioFieldNames.FIELD_PB_PHOTOREAL.equals(f)) {
					continue;
				}
				else if(PbStyleResolver.setValueOf(own, f) != null) {
					overrides.add(f);
				}
			}
			parent = fkObjectId(own, OlioFieldNames.FIELD_PB_PARENT, null);
		}
		m.put("ownStyleObjectId", (own != null ? own.get(FieldNames.FIELD_OBJECT_ID) : (key != null && !key.startsWith("id:") ? key : null)));
		m.put("ownLocked", Boolean.valueOf(own != null && Boolean.TRUE.equals(own.get(OlioFieldNames.FIELD_PB_LOCKED))));
		m.put("ownUnreadable", Boolean.valueOf(key != null && own == null));
		m.put("overrides", overrides);
		m.put("taskModelOverrides", taskOverrides);
		m.put("parent", parent);
		/// photoreal is a BOOLEAN with no unset state, so an own style always pins it (PbStyleResolver class comment).
		m.put("photorealPinned", Boolean.valueOf(own != null));
		return m;
	}

	// ─── render plan (V3 §12-§15, §18; P2-4 plan inspector) ─────────────────────

	/**
	 * The RenderPlan for one scene as the caller would render it, plus the estimate and the plan's
	 * content hash. A READ: nothing is persisted and nothing is sent to the renderer. Body keys (all
	 * optional): {@code promptOverride}, {@code raw}, {@code preset} (DRAFT/STANDARD/FINAL), {@code model}.
	 * Gate order: book 401/400/404 → scene 400/404 → SD server unconfigured 500 → API type 500 → preset 400
	 * → style chain partial 409. The SD server URL is never part of the response.
	 */
	public static Map<String, Object> planScene(BaseRecord user, String bookObjectId, String sceneObjectId,
			Map<String, Object> body, String sdApiType, String sdServer) {
		BaseRecord book = requireBook(user, bookObjectId);
		BaseRecord scene = requireSceneOfBook(user, book, sceneObjectId);
		SDAPIEnumType apiType = requireSdApiType(sdApiType, sdServer);
		PbRenderPlanUtil.PlanOptions opts = planOptionsOf(body);
		RenderPlan plan = PbRenderPlanUtil.buildScenePlan(user, book, scene, opts, apiType, sdServer);
		return planDto(user, plan, sdServer);
	}

	/// 500 when the SD server is unconfigured or its API type is not an SDAPIEnumType; the plan routes share it.
	private static SDAPIEnumType requireSdApiType(String sdApiType, String sdServer) {
		if(sdServer == null || sdServer.isBlank()) {
			throw new PictureBookException(500, "SD server is not configured");
		}
		try {
			return SDAPIEnumType.valueOf(sdApiType == null ? "" : sdApiType.trim().toUpperCase());
		}
		catch(IllegalArgumentException e) {
			logger.error("SD server API type '" + sdApiType + "' is not recognised");
			throw new PictureBookException(500, "SD server API type is not recognised");
		}
	}

	/// The plan body's optional keys as PlanOptions: promptOverride, raw, preset (400 when unknown), model.
	private static PbRenderPlanUtil.PlanOptions planOptionsOf(Map<String, Object> body) {
		Map<String, Object> in = (body != null ? body : Collections.emptyMap());
		Object presetIn = in.get("preset");
		PbQualityPresetEnumType preset = null;
		if(presetIn != null && !presetIn.toString().isBlank()) {
			for(PbQualityPresetEnumType p : PbQualityPresetEnumType.values()) {
				if(p != PbQualityPresetEnumType.UNKNOWN && p.name().equalsIgnoreCase(presetIn.toString().trim())) {
					preset = p;
					break;
				}
			}
			if(preset == null) {
				throw new PictureBookException(400, "Unknown quality preset '" + presetIn + "'");
			}
		}
		Object promptIn = in.get("promptOverride");
		Object modelIn = in.get("model");
		return new PbRenderPlanUtil.PlanOptions(
			promptIn == null || promptIn.toString().isBlank() ? null : promptIn.toString(),
			Boolean.TRUE.equals(in.get("raw")) || "true".equalsIgnoreCase(String.valueOf(in.get("raw"))),
			preset,
			modelIn == null || modelIn.toString().isBlank() ? null : modelIn.toString());
	}

	/// plan.toMap() + estimate + contentHash + planSummary - the shape every plan route returns.
	private static Map<String, Object> planDto(BaseRecord user, RenderPlan plan, String sdServer) {
		Map<String, Object> out = new LinkedHashMap<>(plan.toMap());
		out.put("estimate", RenderEstimate.estimate(plan, PbCalibrationUtil.samplesFor(user, sdServer, plan)));
		out.put("contentHash", plan.contentHash());
		out.put("planSummary", plan.actorSummary());
		return out;
	}

	/**
	 * The book's own style as the resolver read it: {@code book.style} matched against hop 0 of the chain.
	 * Null when the book names no style. A named style the resolver could not read (hop 0 is the truncation)
	 * is a 409, not "none": creating a second style over it would orphan the first and silently swap the
	 * book's look, and the chain the caller sees is already flagged {@code truncatedAt}.
	 */
	private static BaseRecord ownStyle(BaseRecord book, PbStyleResolver.EffectiveStyle es) {
		BaseRecord ref = (book.hasField(OlioFieldNames.FIELD_STYLE) ? book.get(OlioFieldNames.FIELD_STYLE) : null);
		String key = PbStyleResolver.identity(ref);
		if(key == null) {
			return null;
		}
		if(!es.chain().isEmpty()) {
			BaseRecord first = es.chain().get(0);
			if(key.equals(first.get(FieldNames.FIELD_OBJECT_ID)) || key.equals(PbStyleResolver.identity(first))) {
				return first;
			}
		}
		throw new PictureBookException(409, "The book's style " + key + " could not be read"
			+ (es.truncatedAt() != null ? " (chain truncated at " + es.truncatedAt() + ")" : "")
			+ "; repair or clear book.style before editing");
	}

	/** One validated PUT value: the Java value to set on the style record (null clears), or a 400/404. */
	private static Object styleValue(BaseRecord user, long orgId, String field, Object raw) {
		if(raw == null) {
			switch(field) {
				case OlioFieldNames.FIELD_PB_CUSTOM_WIDTH:
				case OlioFieldNames.FIELD_PB_CUSTOM_HEIGHT:
					return Integer.valueOf(0);
				case OlioFieldNames.FIELD_PB_PHOTOREAL:
					return Boolean.FALSE;
				default:
					return null;
			}
		}
		switch(field) {
			case FieldNames.FIELD_DESCRIPTION:
			case OlioFieldNames.FIELD_PB_EXCLUSIONS:
			case OlioFieldNames.FIELD_PB_PALETTE:
				if(!(raw instanceof String)) {
					throw new PictureBookException(400, field + " must be a string");
				}
				return raw;
			case OlioFieldNames.FIELD_PB_PHOTOREAL:
				if(!(raw instanceof Boolean)) {
					throw new PictureBookException(400, field + " must be a JSON boolean");
				}
				return raw;
			case OlioFieldNames.FIELD_PB_CUSTOM_WIDTH:
			case OlioFieldNames.FIELD_PB_CUSTOM_HEIGHT: {
				if(!(raw instanceof Number) || ((Number) raw).doubleValue() != Math.floor(((Number) raw).doubleValue())
					|| ((Number) raw).intValue() < 0) {
					throw new PictureBookException(400, field + " must be a non-negative integer (0 = unset)");
				}
				return Integer.valueOf(((Number) raw).intValue());
			}
			case OlioFieldNames.FIELD_PB_PAGE_FORMAT: {
				PbPageFormatEnumType v = PbStyleResolver.enumOf(PbPageFormatEnumType.class, raw);
				if(v == null) {
					throw new PictureBookException(400, field + " must be one of " + enumNames(PbPageFormatEnumType.values()));
				}
				return (v == PbPageFormatEnumType.UNKNOWN ? null : v.toString());
			}
			case OlioFieldNames.FIELD_PB_QUALITY_PRESET: {
				PbQualityPresetEnumType v = PbStyleResolver.enumOf(PbQualityPresetEnumType.class, raw);
				if(v == null) {
					throw new PictureBookException(400, field + " must be one of " + enumNames(PbQualityPresetEnumType.values()));
				}
				return (v == PbQualityPresetEnumType.UNKNOWN ? null : v.toString());
			}
			case OlioFieldNames.FIELD_PB_TASK_MODELS:
				return canonicalTaskModelsOf(raw);
			case OlioFieldNames.FIELD_PB_SD_CONFIG:
				return requireSdConfig(user, orgId, raw);
			case OlioFieldNames.FIELD_PB_PARENT: {
				String oid = refObjectId(raw);
				if(oid == null) {
					throw new PictureBookException(400, "parent must be a style objectId (string or {\"objectId\"}) or null");
				}
				BaseRecord parent = PbStyleUtil.readStyle(user, oid, orgId);
				if(parent == null) {
					throw new PictureBookException(404, "Parent style " + oid + " not found");
				}
				return parent;
			}
			default:
				throw new PictureBookException(400, "Unknown style field '" + field + "'");
		}
	}

	/** The objectId named by a JSON string or a {@code {"objectId": …}} object, else null. */
	private static String refObjectId(Object raw) {
		if(raw instanceof String) {
			String s = ((String) raw).trim();
			return (s.isEmpty() ? null : s);
		}
		if(raw instanceof Map) {
			Object o = ((Map<?, ?>) raw).get(FieldNames.FIELD_OBJECT_ID);
			return (o instanceof String && !((String) o).isBlank() ? ((String) o).trim() : null);
		}
		return null;
	}

	/**
	 * The {@code olio.sd.config} a PUT names by {@code {"objectId"}} or {@code {"id"}}, read as the caller
	 * (404 when absent or unreadable - a config the caller cannot read cannot become the book's default).
	 */
	private static BaseRecord requireSdConfig(BaseRecord user, long orgId, Object raw) {
		String oid = refObjectId(raw);
		Long id = null;
		if(oid == null && raw instanceof Map) {
			Object o = ((Map<?, ?>) raw).get(FieldNames.FIELD_ID);
			if(o instanceof Number && ((Number) o).longValue() > 0L) {
				id = Long.valueOf(((Number) o).longValue());
			}
		}
		if(oid == null && id == null) {
			throw new PictureBookException(400, "sdConfig must be {\"objectId\": …} or {\"id\": …} of an olio.sd.config, or null");
		}
		Query q = (oid != null
			? QueryUtil.createQuery(OlioModelNames.MODEL_SD_CONFIG, FieldNames.FIELD_OBJECT_ID, oid)
			: QueryUtil.createQuery(OlioModelNames.MODEL_SD_CONFIG, FieldNames.FIELD_ID, id));
		q.field(FieldNames.FIELD_ORGANIZATION_ID, orgId);
		q.setRequest(new String[] {FieldNames.FIELD_ID, FieldNames.FIELD_OBJECT_ID, FieldNames.FIELD_NAME, FieldNames.FIELD_GROUP_ID, FieldNames.FIELD_ORGANIZATION_ID});
		q.setCache(false);
		BaseRecord cfg = IOSystem.getActiveContext().getAccessPoint().find(user, q);
		if(cfg == null) {
			throw new PictureBookException(404, "sdConfig " + (oid != null ? oid : "#" + id) + " not found");
		}
		return cfg;
	}

	/**
	 * {@code taskModels} from a PUT - a JSON object, or a string holding one - as the canonical JSON the
	 * resolver stores. Every key must name a §16 task and every value must be a non-blank string; an empty
	 * object clears the field.
	 */
	private static String canonicalTaskModelsOf(Object raw) {
		Map<String, Object> map = null;
		if(raw instanceof Map) {
			@SuppressWarnings("unchecked")
			Map<String, Object> m = (Map<String, Object>) raw;
			map = m;
		}
		else if(raw instanceof String) {
			try {
				map = JSONUtil.getMap(((String) raw).getBytes(StandardCharsets.UTF_8), String.class, Object.class);
			}
			catch(Exception e) {
				map = null;
			}
			if(map == null) {
				throw new PictureBookException(400, "taskModels must be a JSON object keyed by task (" + taskKeyNames() + ")");
			}
		}
		else {
			throw new PictureBookException(400, "taskModels must be a JSON object keyed by task (" + taskKeyNames() + ") or null");
		}
		Map<PbModelTaskEnumType, String> tm = new HashMap<>();
		for(Map.Entry<String, Object> e : map.entrySet()) {
			PbModelTaskEnumType t = ModelTaskKeys.task(e.getKey());
			if(t == PbModelTaskEnumType.UNKNOWN) {
				throw new PictureBookException(400, "taskModels key '" + e.getKey() + "' is not a model task; accepted: " + taskKeyNames());
			}
			Object v = e.getValue();
			if(v == null) {
				continue;
			}
			if(!(v instanceof String) || ((String) v).isBlank()) {
				throw new PictureBookException(400, "taskModels." + e.getKey() + " must be a non-blank checkpoint name or null");
			}
			tm.put(t, ((String) v).trim());
		}
		return PbStyleResolver.canonicalTaskModels(tm);
	}

	private static String taskKeyNames() {
		List<String> keys = new ArrayList<>();
		for(PbModelTaskEnumType t : PbModelTaskEnumType.values()) {
			String k = ModelTaskKeys.key(t);
			if(k != null) {
				keys.add(k);
			}
		}
		return String.join(", ", keys);
	}

	private static String enumNames(Enum<?>[] values) {
		List<String> names = new ArrayList<>();
		for(Enum<?> e : values) {
			if(!"UNKNOWN".equals(e.name())) {
				names.add(e.name());
			}
		}
		return String.join(", ", names);
	}

	/**
	 * A new {@code parent} must not be the book's own style, must not lead back to it, and must leave the
	 * resulting chain (parent's complete chain + this style) within {@link PbStyleResolver#MAX_DEPTH}.
	 * {@code parent == null} (clearing) is always valid.
	 */
	private static void requireValidParent(BaseRecord user, BaseRecord own, BaseRecord parent) {
		if(parent == null) {
			return;
		}
		String ownKey = (own != null ? PbStyleResolver.identity(own) : null);
		if(ownKey != null && ownKey.equals(PbStyleResolver.identity(parent))) {
			throw new PictureBookException(400, "A style cannot be its own parent");
		}
		PbStyleResolver.EffectiveStyle pes = PbStyleResolver.resolveFromStyle(user, parent);
		if(!pes.isComplete()) {
			throw new PictureBookException(400, "Parent style " + parent.get(FieldNames.FIELD_OBJECT_ID) + " has an unresolvable chain ("
				+ (pes.cycleDetected() ? "cycle" : "truncated at " + pes.truncatedAt()) + ")");
		}
		if(ownKey != null) {
			for(BaseRecord hop : pes.chain()) {
				if(ownKey.equals(PbStyleResolver.identity(hop))) {
					throw new PictureBookException(400, "Parent style " + parent.get(FieldNames.FIELD_OBJECT_ID) + " already inherits from this book's style - that would be a cycle");
				}
			}
		}
		if(pes.chain().size() + 1 > PbStyleResolver.MAX_DEPTH) {
			throw new PictureBookException(400, "Parent style " + parent.get(FieldNames.FIELD_OBJECT_ID) + " would make the chain deeper than " + PbStyleResolver.MAX_DEPTH);
		}
	}

	/**
	 * The one authorized create: a BOOK-scope style named {@code <slug>-style} in the book's own group, as the
	 * caller, then the book FK. {@code applyOwnership} rather than {@code applyNameGroupOwnership} because the
	 * group already exists ({@code book.groupId}) and a facade write must not run a {@code makePath}.
	 * <p>
	 * {@code styleModel.json} constrains {@code (name, groupId, organizationId)}, and clearing {@code book.style}
	 * through the generic {@code PATCH /rest/model} seam (§10.1) leaves the previous own style in the group as an
	 * orphan under that very name. The orphan is never re-adopted (it may be locked, and the lock route can no
	 * longer reach it once the FK is gone), so when a readable style already holds {@code <slug>-style} the new
	 * one is named {@code <slug>-style-<8 hex>} instead (§6.C 160). The name check is a find-only read as the
	 * caller; the one write stays {@code AccessPoint.create}.
	 */
	private static void createOwnStyle(BaseRecord user, BaseRecord book, long orgId, Map<String, Object> values) {
		String slug = book.get(OlioFieldNames.FIELD_PB_SLUG);
		Object groupId = book.get(FieldNames.FIELD_GROUP_ID);
		if(slug == null || slug.isBlank() || groupId == null) {
			throw new PictureBookException(500, "Book " + book.get(FieldNames.FIELD_NAME) + " carries no slug/groupId - read it through PbBookUtil.bookRequest()");
		}
		String name = slug + "-style";
		BaseRecord taken = PbStyleUtil.findStyleByName(user, name, ((Number) groupId).longValue(), orgId);
		if(taken != null) {
			name = name + "-" + UUID.randomUUID().toString().substring(0, 8);
			logger.info("Style '" + slug + "-style' already exists in the book's group as " + taken.get(FieldNames.FIELD_OBJECT_ID)
				+ " (an orphan of a cleared book.style) - creating '" + name + "' instead");
		}
		BaseRecord style = null;
		try {
			style = RecordFactory.newInstance(OlioModelNames.MODEL_PB_STYLE);
			style.set(FieldNames.FIELD_NAME, name);
			style.set(FieldNames.FIELD_GROUP_ID, groupId);
			IOSystem.getActiveContext().getRecordUtil().applyOwnership(user, style, orgId);
			style.set(OlioFieldNames.FIELD_PB_SCOPE, PbStyleScopeEnumType.BOOK.toString());
			for(Map.Entry<String, Object> e : values.entrySet()) {
				style.set(e.getKey(), e.getValue());
			}
		}
		catch(Exception e) {
			throw new PictureBookException(500, "Failed to assemble the book style: " + e.getMessage());
		}
		BaseRecord created = IOSystem.getActiveContext().getAccessPoint().create(user, style);
		if(created == null) {
			throw new PictureBookException(500, "Failed to create style '" + name + "' in the book's group"
				+ " - AccessPoint.create returned null (PBAC denial, validation failure, or a style this user cannot read"
				+ " already holds that name in the group; check the audit log)");
		}
		String styleOid = created.get(FieldNames.FIELD_OBJECT_ID);
		BaseRecord fresh = PbStyleUtil.readStyle(user, styleOid, orgId);
		if(fresh == null) {
			throw new PictureBookException(500, "Style '" + name + "' was created as " + styleOid + " but cannot be read back");
		}
		BaseRecord patch = PbGraphUtil.patchOf(book, OlioModelNames.MODEL_PB_BOOK, OlioFieldNames.FIELD_STYLE);
		try {
			patch.set(OlioFieldNames.FIELD_STYLE, fresh);
		}
		catch(Exception e) {
			throw new PictureBookException(500, "Failed to assemble the book.style patch: " + e.getMessage());
		}
		if(IOSystem.getActiveContext().getAccessPoint().update(user, patch) == null) {
			throw new PictureBookException(500, "Style " + styleOid + " was created but the book FK could not be written"
				+ " - AccessPoint.update returned null (PBAC denial or validation failure; check the audit log)");
		}
	}

	/**
	 * The style DTO: {@code {bookObjectId, seriesObjectId, seriesStyleObjectId, own, effective:{fields, taskModels,
	 * taskModelSources, qualityPreset, pageFormat, sdConfigName, sources, origins}, chain:[{objectId, name, scope,
	 * locked, origin}], lockedBy, truncatedAt, truncatedModel, cycleDetected, complete}} ({@code seriesObjectId},
	 * {@code seriesStyleObjectId}, {@code origins} and {@code chain[].origin} added 2026-12-04, additive). {@code own} is the book's own style with its stored (not effective) values, or null;
	 * {@code effective.sources} maps each resolved field to the objectId of the hop that supplied it, which is
	 * what a style editor needs to show "inherited from …". Reference images are not included - they are a
	 * participation list read on demand through {@code PbStyleUtil.listReferenceImages}.
	 */
	private static Map<String, Object> styleDto(BaseRecord user, BaseRecord book, PbStyleResolver.EffectiveStyle es) {
		Map<String, Object> out = new LinkedHashMap<>();
		out.put("bookObjectId", book.get(FieldNames.FIELD_OBJECT_ID));
		/// Additive (series-level style): the chapter's series and the series style its chain was given.
		out.put("seriesObjectId", fkObjectId(book, OlioFieldNames.FIELD_PB_SERIES, null));
		String seriesStyleKey = es.seriesStyleKey();
		out.put("seriesStyleObjectId", (seriesStyleKey != null && !seriesStyleKey.startsWith("id:") ? seriesStyleKey : null));

		BaseRecord own = null;
		try {
			own = ownStyle(book, es);
		}
		catch(PictureBookException e) {
			/// Unreadable own style: reported through truncatedAt below, never as a read failure.
			own = null;
		}
		out.put("own", (own != null ? ownStyleDto(own) : null));
		out.put("effective", effectiveDto(es));
		out.put("chain", chainDto(es));
		out.put("lockedBy", (es.lockedBy() != null ? es.lockedBy().get(FieldNames.FIELD_OBJECT_ID) : null));
		out.put("truncatedAt", es.truncatedAt());
		out.put("truncatedModel", es.truncatedModel());
		out.put("cycleDetected", Boolean.valueOf(es.cycleDetected()));
		out.put("complete", Boolean.valueOf(es.isComplete()));
		return out;
	}

	/**
	 * {@code effective:{fields, taskModels, taskModelSources, qualityPreset, pageFormat, sdConfigName, sources,
	 * origins}} - {@code origins} maps each resolved field to the {@link PbStyleResolver.Origin} (BOOK / SERIES /
	 * LIBRARY) of the hop that supplied it.
	 */
	private static Map<String, Object> effectiveDto(PbStyleResolver.EffectiveStyle es) {
		Map<String, Object> effective = new LinkedHashMap<>();
		Map<String, Object> fields = new LinkedHashMap<>();
		Map<String, Object> sources = new LinkedHashMap<>();
		for(String f : PbStyleResolver.STYLE_FIELDS) {
			Object v;
			if(OlioFieldNames.FIELD_PB_SD_CONFIG.equals(f)) {
				BaseRecord cfg = es.sdConfig();
				v = (cfg != null ? cfg.get(FieldNames.FIELD_OBJECT_ID) : null);
			}
			else if(OlioFieldNames.FIELD_PB_TASK_MODELS.equals(f)) {
				continue;
			}
			else {
				v = es.value(f);
			}
			fields.put(f, v);
			BaseRecord src = es.source(f);
			if(src != null) {
				sources.put(f, src.get(FieldNames.FIELD_OBJECT_ID));
			}
		}
		effective.put("fields", fields);
		Map<String, Object> taskModels = new LinkedHashMap<>();
		Map<String, Object> taskModelSources = new LinkedHashMap<>();
		for(Map.Entry<PbModelTaskEnumType, String> e : es.taskModels().entrySet()) {
			String k = ModelTaskKeys.key(e.getKey());
			if(k == null) {
				continue;
			}
			taskModels.put(k, e.getValue());
			BaseRecord src = es.taskModelSource(e.getKey());
			if(src != null) {
				taskModelSources.put(k, src.get(FieldNames.FIELD_OBJECT_ID));
			}
		}
		effective.put("taskModels", taskModels);
		effective.put("taskModelSources", taskModelSources);
		effective.put("qualityPreset", es.qualityPreset().toString());
		effective.put("pageFormat", es.pageFormat().toString());
		BaseRecord cfg = es.sdConfig();
		effective.put("sdConfigName", (cfg != null ? cfg.get(FieldNames.FIELD_NAME) : null));
		effective.put("sources", sources);
		Map<String, Object> origins = new LinkedHashMap<>();
		for(Map.Entry<String, PbStyleResolver.Origin> e : es.fieldOrigins().entrySet()) {
			origins.put(e.getKey(), e.getValue().name());
		}
		effective.put("origins", origins);
		return effective;
	}

	/** {@code chain:[{objectId, name, scope, locked, origin}]} - {@code scope} is the stored column, {@code origin} the resolver's identity-based origin. */
	private static List<Map<String, Object>> chainDto(PbStyleResolver.EffectiveStyle es) {
		List<Map<String, Object>> chain = new ArrayList<>();
		List<PbStyleResolver.Origin> origins = es.origins();
		for(int i = 0; i < es.chain().size(); i++) {
			BaseRecord s = es.chain().get(i);
			Map<String, Object> hop = new LinkedHashMap<>();
			hop.put("objectId", s.get(FieldNames.FIELD_OBJECT_ID));
			hop.put("name", s.get(FieldNames.FIELD_NAME));
			hop.put("scope", enumString(s, OlioFieldNames.FIELD_PB_SCOPE));
			hop.put("locked", Boolean.valueOf(s.hasField(OlioFieldNames.FIELD_PB_LOCKED) && Boolean.TRUE.equals(s.get(OlioFieldNames.FIELD_PB_LOCKED))));
			hop.put("origin", (i < origins.size() ? origins.get(i).name() : null));
			chain.add(hop);
		}
		return chain;
	}

	/** The own style's identity, wiring and stored values - what a PUT edits, as distinct from what is in effect. */
	private static Map<String, Object> ownStyleDto(BaseRecord own) {
		Map<String, Object> o = new LinkedHashMap<>();
		o.put("objectId", own.get(FieldNames.FIELD_OBJECT_ID));
		o.put("name", own.get(FieldNames.FIELD_NAME));
		o.put("scope", enumString(own, OlioFieldNames.FIELD_PB_SCOPE));
		o.put("locked", Boolean.valueOf(own.hasField(OlioFieldNames.FIELD_PB_LOCKED) && Boolean.TRUE.equals(own.get(OlioFieldNames.FIELD_PB_LOCKED))));
		o.put("parent", (own.hasField(OlioFieldNames.FIELD_PB_PARENT) ? fkObjectId(own, OlioFieldNames.FIELD_PB_PARENT, null) : null));
		Map<String, Object> fields = new LinkedHashMap<>();
		for(String f : PbStyleResolver.STYLE_FIELDS) {
			if(!own.hasField(f)) {
				fields.put(f, null);
				continue;
			}
			if(OlioFieldNames.FIELD_PB_SD_CONFIG.equals(f)) {
				fields.put(f, fkObjectId(own, f, null));
			}
			else if(OlioFieldNames.FIELD_PB_TASK_MODELS.equals(f)) {
				Map<String, Object> tm = new LinkedHashMap<>();
				for(Map.Entry<PbModelTaskEnumType, String> e : ModelTaskKeys.parseTaskModels((String) own.get(f)).entrySet()) {
					tm.put(ModelTaskKeys.key(e.getKey()), e.getValue());
				}
				fields.put(f, tm);
			}
			else if(OlioFieldNames.FIELD_PB_PAGE_FORMAT.equals(f) || OlioFieldNames.FIELD_PB_QUALITY_PRESET.equals(f)) {
				String s = enumString(own, f);
				fields.put(f, (s != null && !"UNKNOWN".equalsIgnoreCase(s) ? s.toUpperCase() : null));
			}
			else {
				fields.put(f, own.get(f));
			}
		}
		o.put("fields", fields);
		return o;
	}

	/**
	 * Persist canvas geometry ({@code canvasX, canvasY, canvasW, canvasH}) on a node.
	 * <p>
	 * Any combination of the four keys is accepted; a null argument is an absent key and is not touched
	 * (PATCH semantics) - only the supplied values enter the patch. A null can never be <i>written</i>
	 * through this path: the canvas columns are {@code int} and {@code RecordValidator} auto-unboxes the
	 * field value ({@code RecordValidator:88}), which is exactly how the 212 p 500 arose when the transport
	 * handed four nulls down. The response is the merged state - supplied values plus the node's stored
	 * values for the keys not supplied - so a partial body reads back the whole position. No keys at all
	 * is a no-op that returns the stored position without writing.
	 */
	public static Map<String, Object> saveCanvas(BaseRecord user, String bookObjectId, String nodeObjectId,
			Integer x, Integer y, Integer w, Integer h) {
		BaseRecord book = requireBook(user, bookObjectId);
		BaseRecord workflow = requireWorkflow(user, book);
		BaseRecord node = requireNodeOfBook(user, workflow, nodeObjectId);

		Map<String, Integer> supplied = new LinkedHashMap<>();
		if(x != null) supplied.put(OlioFieldNames.FIELD_PB_CANVAS_X, x);
		if(y != null) supplied.put(OlioFieldNames.FIELD_PB_CANVAS_Y, y);
		if(w != null) supplied.put(OlioFieldNames.FIELD_PB_CANVAS_W, w);
		if(h != null) supplied.put(OlioFieldNames.FIELD_PB_CANVAS_H, h);

		if(!supplied.isEmpty()) {
			BaseRecord patch = PbGraphUtil.patchOf(node, OlioModelNames.MODEL_PB_NODE,
				supplied.keySet().toArray(new String[0]));
			try {
				for(Map.Entry<String, Integer> e : supplied.entrySet()) {
					patch.set(e.getKey(), e.getValue());
				}
			}
			catch(Exception e) {
				throw new PictureBookException(500, "Failed to assemble canvas patch: " + e.getMessage());
			}
			if(IOSystem.getActiveContext().getAccessPoint().update(user, patch) == null) {
				throw new PictureBookException(500, "Failed to save canvas geometry for node " + nodeObjectId);
			}
		}
		Map<String, Object> out = new LinkedHashMap<>();
		out.put("nodeObjectId", nodeObjectId);
		out.put("canvasX", supplied.getOrDefault(OlioFieldNames.FIELD_PB_CANVAS_X, node.get(OlioFieldNames.FIELD_PB_CANVAS_X)));
		out.put("canvasY", supplied.getOrDefault(OlioFieldNames.FIELD_PB_CANVAS_Y, node.get(OlioFieldNames.FIELD_PB_CANVAS_Y)));
		out.put("canvasW", supplied.getOrDefault(OlioFieldNames.FIELD_PB_CANVAS_W, node.get(OlioFieldNames.FIELD_PB_CANVAS_W)));
		out.put("canvasH", supplied.getOrDefault(OlioFieldNames.FIELD_PB_CANVAS_H, node.get(OlioFieldNames.FIELD_PB_CANVAS_H)));
		return out;
	}

	/**
	 * Rename a node's handle (and its derived {@code name}, since name = handle-based unique key).
	 * <p>
	 * The handle is the stable human-readable token used in prompt templates ({@code @handle}); the
	 * derived name is what the URN provider composes from. Both are updated atomically.
	 */
	public static Map<String, Object> renameHandle(BaseRecord user, String bookObjectId,
			String nodeObjectId, String newHandle) {
		if(newHandle == null || newHandle.trim().length() == 0) {
			throw new PictureBookException(400, "A non-blank handle is required");
		}
		BaseRecord book = requireBook(user, bookObjectId);
		BaseRecord workflow = requireWorkflow(user, book);
		BaseRecord node = requireNodeOfBook(user, workflow, nodeObjectId);

		String newName = PbGraphUtil.nodeName(newHandle);
		BaseRecord patch = PbGraphUtil.patchOf(node, OlioModelNames.MODEL_PB_NODE,
			OlioFieldNames.FIELD_PB_HANDLE, FieldNames.FIELD_NAME);
		try {
			patch.set(OlioFieldNames.FIELD_PB_HANDLE, newHandle);
			patch.set(FieldNames.FIELD_NAME, newName);
		}
		catch(Exception e) {
			throw new PictureBookException(500, "Failed to assemble handle patch: " + e.getMessage());
		}
		if(IOSystem.getActiveContext().getAccessPoint().update(user, patch) == null) {
			throw new PictureBookException(500, "Failed to rename handle for node " + nodeObjectId);
		}
		/// The scan carries handles; canvas geometry (saveCanvas) it does not, so that path leaves it alone.
		PbGraphUtil.invalidateScan(workflow);
		Map<String, Object> out = new LinkedHashMap<>();
		out.put("nodeObjectId", nodeObjectId);
		out.put("handle", newHandle);
		out.put("name", newName);
		return out;
	}

	/**
	 * Execute a single node synchronously against the SD backend and persist a new artifact revision,
	 * <b>without</b> opening a run — the canvas "Test" action. Use {@link #requestRegenerate} when the
	 * execution should be a tracked {@code olio.pb.run}.
	 * <p>
	 * The SD backend is the {@code (sdApiType, sdServer)} pair the transport resolved from its deployment
	 * config ({@code sd.server.apiType} + {@code ServerConfigUtil.SERVER_SD} with the {@code sd.server}
	 * init-param as fallback — exactly what the v1 scene-generate route passes). Before P1-3 this method
	 * resolved the server itself with a null fallback, which silently ignored the init-param tier and
	 * assumed SWARM. A missing server is a 500 at the executor for the SD-backed types, before the graph
	 * is touched.
	 * <p>
	 * Only the types in {@link PbNodeExecutor#EXECUTABLE_TYPES} are implemented; any other node type is a
	 * 501 naming the supported types. The graph DTO's per-node {@code executable} flag tells the canvas
	 * which nodes to offer "Test" on, so the 501 is reachable only by a hand-built request.
	 * <p>
	 * Same {@code canUpdate} gate as {@link #requestRegenerate}: "Test" opens no run but still renders,
	 * writes an artifact and refreshes the character's narrative, so a reader of the book is refused (403)
	 * before any of that.
	 */
	public static Map<String, Object> testNode(BaseRecord user, String bookObjectId, String nodeObjectId,
			String sdApiType, String sdServer) {
		BaseRecord book = requireBook(user, bookObjectId);
		requireBookUpdate(user, book, "test a node");
		BaseRecord workflow = requireWorkflow(user, book);
		BaseRecord node = requireNodeOfBook(user, workflow, nodeObjectId);
		requireServiceFor(user, null, servicesForNode(node));
		return PbNodeExecutor.executeNode(user, book, workflow, node, sdApiType, sdServer);
	}

	// ─────────────────────────────── Phase D: binding writes ───────────────────────────────

	/**
	 * Add an edge from {@code sourceNodeObjectId} to {@code consumerNodeObjectId} with the given role.
	 * <p>
	 * <b>Both nodes are verified as belonging to this book's workflow</b> (architect requirement): a node
	 * from another book cannot be named as the source, and a node from another book cannot be named as
	 * the consumer. Cross-book addressing is a 404, not an authorization decision, so it discloses nothing
	 * about the other book.
	 * <p>
	 * The binding ordinal is derived from the consumer node's current binding count, so subsequent calls
	 * with different roles produce distinct ordinals. {@code PbGraphUtil.addBinding} runs
	 * {@link PbGraphUtil#validateAcyclic} before persisting, so a cycle is a 400.
	 */
	public static Map<String, Object> addBinding(BaseRecord user, String bookObjectId,
			String consumerNodeObjectId, String role, String sourceNodeObjectId) {
		if(role == null || role.trim().length() == 0) {
			throw new PictureBookException(400, "A role is required for the binding");
		}
		if(sourceNodeObjectId == null || sourceNodeObjectId.trim().length() == 0) {
			throw new PictureBookException(400, "A sourceNodeObjectId is required for the binding");
		}
		BaseRecord book = requireBook(user, bookObjectId);
		BaseRecord workflow = requireWorkflow(user, book);
		/// ARCHITECT REQUIRED: verify BOTH nodes belong to this book's workflow.
		BaseRecord consumerNode = requireNodeOfBook(user, workflow, consumerNodeObjectId);
		BaseRecord sourceNode = requireNodeOfBook(user, workflow, sourceNodeObjectId);

		int ordinal = PbGraphUtil.listBindings(user, consumerNode).size();
		String groupPath = PbBookUtil.workflowGroupPath((String) book.get(OlioFieldNames.FIELD_PB_SLUG));
		BaseRecord binding = PbGraphUtil.addBinding(user, workflow, consumerNode, role, ordinal, sourceNode, null, groupPath);

		Map<String, Object> out = new LinkedHashMap<>();
		out.put("bindingObjectId", binding.get(FieldNames.FIELD_OBJECT_ID));
		out.put("consumerNodeObjectId", consumerNodeObjectId);
		out.put("sourceNodeObjectId", sourceNodeObjectId);
		out.put("role", role);
		out.put("ordinal", Integer.valueOf(ordinal));
		return out;
	}

	/**
	 * Delete a binding, after verifying it belongs to this book's workflow.
	 * <p>
	 * <b>The consumer node is resolved from the binding and verified</b> (architect requirement): a
	 * binding not reachable from this book's workflow is a 404 — the same cross-book refusal as
	 * {@link #requireNodeOfBook}.
	 */
	public static Map<String, Object> deleteBinding(BaseRecord user, String bookObjectId, String bindingObjectId) {
		if(bindingObjectId == null || bindingObjectId.trim().length() == 0) {
			throw new PictureBookException(400, "A bindingObjectId is required");
		}
		BaseRecord book = requireBook(user, bookObjectId);
		BaseRecord workflow = requireWorkflow(user, book);

		long orgId = orgOf(user);
		/// Read the binding so we can resolve its consumer node and verify book membership.
		BaseRecord binding = PbGraphUtil.readBinding(user, bindingObjectId, orgId);
		if(binding == null) {
			throw new PictureBookException(404, "Binding not found");
		}

		/// The binding's node FK carries at least its numeric id. Look up the full node from this
		/// workflow's node map so we have its objectId for requireNodeOfBook.
		BaseRecord nodeRef = binding.get(OlioFieldNames.FIELD_PB_NODE);
		Long nodeId = (nodeRef != null) ? (Long) nodeRef.get(FieldNames.FIELD_ID) : null;
		Map<Long, BaseRecord> nodes = PbGraphUtil.nodesById(user, workflow);
		BaseRecord consumerNode = (nodeId != null) ? nodes.get(nodeId) : null;
		if(consumerNode == null) {
			/// The binding's consumer node is not in this book's workflow — cross-book addressing.
			throw new PictureBookException(404, "Binding does not belong to this book's workflow");
		}
		/// ARCHITECT REQUIRED: verify via requireNodeOfBook (reads by objectId and checks workflow FK).
		String consumerNodeObjectId = consumerNode.get(FieldNames.FIELD_OBJECT_ID);
		requireNodeOfBook(user, workflow, consumerNodeObjectId);

		boolean deleted = IOSystem.getActiveContext().getAccessPoint().delete(user, binding);
		if(!deleted) {
			throw new PictureBookException(500, "Failed to delete binding " + bindingObjectId);
		}
		PbGraphUtil.invalidateScan(workflow);

		Map<String, Object> out = new LinkedHashMap<>();
		out.put("deleted", Boolean.TRUE);
		out.put("bindingObjectId", bindingObjectId);
		return out;
	}

	// ─────────────────────────────── locations (V3 §7, §7.1, §10, §26; P3-4) ───────────────────────────────

	/**
	 * The book's location library (V3 §26 "Locations"): every {@code olio.pb.location} of the book's world
	 * with its variants, the scenes of <b>this</b> book that use it, and - when this book's workflow already
	 * carries a LOCATION node for it - that node's landscape chain. Read-only: nothing is materialized here
	 * (a LOCATION node is created only by a render or a proposal accept, never by a GET), and every read
	 * is the caller's own through {@code AccessPoint}, so a location the caller may not see is simply absent.
	 * <p>
	 * Book-scoped (404 book, 409 when the book has no resolvable world) rather than the bare
	 * {@code /location/{id}} of design §27: the book in the path is the compartment the caller addressed, and
	 * a location of a series world is reachable through any chapter that shares it.
	 *
	 * @return {@code bookObjectId}, {@code worldObjectId}, {@code locations:[locationDto]}
	 */
	public static Map<String, Object> listLocations(BaseRecord user, String bookObjectId) {
		BaseRecord book = requireBook(user, bookObjectId);
		BookContext bctx = PbLocationUtil.requireBookContext(user, book);
		BaseRecord workflow = PbGraphUtil.findWorkflow(user, book);
		List<BaseRecord> locations = PbLocationUtil.listLocations(user, bctx);
		Map<Long, List<BaseRecord>> variants = variantsByLocation(user, bctx);
		List<BaseRecord> scenes = PbBookUtil.listScenes(user, book);

		List<Map<String, Object>> dtos = new ArrayList<>();
		for(BaseRecord loc : locations) {
			long locId = PbHealthUtil.idOf(loc);
			dtos.add(locationDto(user, workflow, loc, variants.getOrDefault(Long.valueOf(locId), Collections.emptyList()), scenes));
		}
		Map<String, Object> out = new LinkedHashMap<>();
		out.put("bookObjectId", book.get(FieldNames.FIELD_OBJECT_ID));
		out.put("worldObjectId", bctx.getWorld().get(FieldNames.FIELD_OBJECT_ID));
		out.put("locations", dtos);
		return out;
	}

	/** One location of the book's world, same shape as an entry of {@link #listLocations}; 404 when it is not in that world. */
	public static Map<String, Object> getLocation(BaseRecord user, String bookObjectId, String locationObjectId) {
		BaseRecord book = requireBook(user, bookObjectId);
		BookContext bctx = PbLocationUtil.requireBookContext(user, book);
		BaseRecord loc = PbLocationUtil.requireLocationOfBook(user, book, locationObjectId);
		BaseRecord workflow = PbGraphUtil.findWorkflow(user, book);
		List<BaseRecord> variants = variantsByLocation(user, bctx).getOrDefault(Long.valueOf(PbHealthUtil.idOf(loc)), Collections.emptyList());
		return locationDto(user, workflow, loc, variants, PbBookUtil.listScenes(user, book));
	}

	/**
	 * Create (or resolve by name/alias) a location in the book's world (V3 §7). {@code kind} is parsed
	 * case-insensitively ({@code PbLocationKindEnumType}; null/blank is UNKNOWN, anything else unknown is a
	 * 400). The write is the olio principal's through {@code PbLocationUtil} after the caller's update grant
	 * on the book is proven; a name that already resolves returns the existing record untouched. No LOCATION
	 * node is materialized - the first render does that.
	 */
	public static Map<String, Object> createLocation(BaseRecord user, String bookObjectId, String name, String description,
			String kind, List<String> aliases) {
		BaseRecord book = requireBook(user, bookObjectId);
		requireBookUpdate(user, book, "add a location");
		BaseRecord loc = PbLocationUtil.getCreateLocation(user, book, name, description, PbLocationUtil.parseKind(kind), aliases);
		return getLocation(user, bookObjectId, loc.get(FieldNames.FIELD_OBJECT_ID));
	}

	/**
	 * Edit {@code description} / {@code kind} / {@code aliases} of a location (the editable set; {@code name}
	 * is not editable - a rename is a merge, §7.1). 400 on any other key, 404 outside the book's world, 409
	 * while the location is locked.
	 */
	public static Map<String, Object> updateLocation(BaseRecord user, String bookObjectId, String locationObjectId,
			Map<String, Object> changes) {
		BaseRecord book = requireBook(user, bookObjectId);
		requireBookUpdate(user, book, "edit a location");
		PbLocationUtil.updateLocation(user, book, locationObjectId, changes);
		return getLocation(user, bookObjectId, locationObjectId);
	}

	/**
	 * "Describe this location visually" (V3 §14): an LLM-proposed prose description of the location from the setting
	 * text of this book's scenes set there. <b>Nothing is written</b> ({@code persisted:false}); the editor shows the
	 * text for review and the user's save is the ordinary {@link #updateLocation}. Same gates as an edit (book update,
	 * location of the book's world, 409 while locked); 404 for an unknown {@code chatConfigName}; 502 when the LLM
	 * fails or answers nothing usable.
	 */
	public static Map<String, Object> describeLocation(BaseRecord user, String bookObjectId, String locationObjectId,
			String chatConfigName) {
		BaseRecord book = requireBook(user, bookObjectId);
		requireBookUpdate(user, book, "describe a location");
		requireLlmServiceByName(user, chatConfigName);
		PbLocationUtil.DescribeResult r = PbLocationUtil.describeLocation(user, book, locationObjectId, chatConfigName);
		Map<String, Object> out = new LinkedHashMap<>();
		out.put("bookObjectId", book.get(FieldNames.FIELD_OBJECT_ID));
		out.put("locationObjectId", locationObjectId);
		out.put("description", r.description);
		out.put("scenesUsed", Integer.valueOf(r.scenesUsed));
		out.put("scenesReferencing", Integer.valueOf(r.scenesReferencing));
		out.put("persisted", Boolean.FALSE);
		return out;
	}

	/**
	 * Delete a location, its variants, this book's LOCATION nodes for them and (in a book world) the POI +
	 * store the §7.2 link created. 409 while locked or while any scene - of any book sharing the world - still
	 * references it or a variant; the steps are returned as the delete audit.
	 */
	public static Map<String, Object> deleteLocation(BaseRecord user, String bookObjectId, String locationObjectId) {
		BaseRecord book = requireBook(user, bookObjectId);
		requireBookUpdate(user, book, "delete a location");
		PictureBookUtil.DeleteResult dr = PbLocationUtil.deleteLocation(user, book, locationObjectId);
		Map<String, Object> out = new LinkedHashMap<>();
		out.put("deleted", Boolean.valueOf(dr.deleted));
		out.put("locationObjectId", locationObjectId);
		if(dr.reason != null) {
			out.put("reason", dr.reason);
		}
		out.put("steps", dr.steps);
		return out;
	}

	/**
	 * Add a variant (time of day / weather / season / viewpoint / extra) to a location (V3 §7). At least one
	 * delta is required (400); the name defaults to {@code <location> - <deltas>}; a duplicate name is a 409,
	 * as is a locked location.
	 */
	public static Map<String, Object> createLocationVariant(BaseRecord user, String bookObjectId, String locationObjectId,
			String name, String timeOfDay, String weather, String season, String viewpoint, String extra) {
		BaseRecord book = requireBook(user, bookObjectId);
		requireBookUpdate(user, book, "add a location variant");
		BaseRecord variant = PbLocationUtil.createVariant(user, book, locationObjectId, name, timeOfDay, weather, season, viewpoint, extra);
		BaseRecord workflow = PbGraphUtil.findWorkflow(user, book);
		Map<String, Object> out = variantDto(user, workflow, variant, PbBookUtil.listScenes(user, book));
		out.put("locationObjectId", locationObjectId);
		return out;
	}

	/**
	 * Lock or unlock a location (V3 §10, "whole asset"): while locked, edits, approving or clearing the
	 * approved render of the location or any variant, new renders, new variants, delete and merge are all
	 * refused with 409. Locking itself is never refused by the lock - this is the one way out. Facade-only:
	 * generic {@code PATCH /rest/model} does not consult the flag.
	 */
	public static Map<String, Object> lockLocation(BaseRecord user, String bookObjectId, String locationObjectId, boolean locked) {
		BaseRecord book = requireBook(user, bookObjectId);
		requireBookUpdate(user, book, (locked ? "lock" : "unlock") + " a location");
		BaseRecord loc = PbLocationUtil.setLocked(user, book, locationObjectId, locked);
		Map<String, Object> out = new LinkedHashMap<>();
		out.put("locationObjectId", loc.get(FieldNames.FIELD_OBJECT_ID));
		out.put("locked", Boolean.valueOf(PbLocationUtil.isLocked(loc)));
		return out;
	}

	/**
	 * Submit an asynchronous render of one location or variant (V3 §7, §21; design §27
	 * {@code POST .../location/{id}/render?variant=}). The subject's LOCATION node is materialized on first
	 * use (and, for a location, seeded with the selected landscape of every scene of this book that uses it -
	 * unapproved, so the reviewer picks), then handed to {@link PbRenderJobUtil#submit} as the one terminal.
	 * <p>
	 * Gate order: 404 book / location / variant (a location of another world is a 404), 403 unless the caller
	 * may update the book, 409 while the location is locked or its node is pinned, then the planner's own
	 * 409 / 429 / 500. <b>No {@code renderPath} check</b>: the LOCATION node is V3-only machinery with no PB1
	 * counterpart, and a PictureBook still rendering its scenes on {@code v1} must be able to build its
	 * library (the §30 exit criterion "scenes 3/7/12 share one approved tavern").
	 *
	 * @param variantObjectId null for the location itself
	 * @return {@code locationObjectId}, {@code variantObjectId}, {@code nodeObjectId}, {@code seeded} /
	 *         {@code seedSkipped} when the node was just materialized, then {@code jobId}, {@code runObjectId}
	 *         and the plan summary
	 */
	public static Map<String, Object> requestLocationRender(BaseRecord user, String bookObjectId, String locationObjectId,
			String variantObjectId, String sdApiType, String sdServer, boolean force) {
		BaseRecord book = requireBook(user, bookObjectId);
		requireBookUpdate(user, book, "render a location");
		BaseRecord[] subject = requireLocationSubject(user, book, locationObjectId, variantObjectId);
		PbLocationUtil.requireUnlocked(subject[0], "render it");
		requireService(ServerConfigUtil.SERVER_SD);
		BaseRecord workflow = ensureWorkflow(user, book);
		Map<String, Object> out = new LinkedHashMap<>();
		BaseRecord node = ensureLocationNode(user, book, workflow, subject[0], subject[1], out);
		requireNotPinned(node);
		Long nodeId = node.get(FieldNames.FIELD_ID);
		out.putAll(PbRenderJobUtil.submit(user, book, workflow, List.of(nodeId), sdApiType, sdServer,
			PbRenderJobUtil.KIND_RENDER, force));
		return out;
	}

	/**
	 * Synchronous counterpart of {@link #requestLocationRender} over an {@code SDUtil} the caller built (test
	 * seam, the {@link #requestRenderPlanScene(BaseRecord, String, String, org.cote.accountmanager.olio.sd.SDUtil)}
	 * shape): same gates, same materialization, then {@link PbNodeExecutor#executeNodeRun} under the in-flight
	 * claim so a concurrent job cannot double-render the node.
	 */
	static Map<String, Object> renderLocation(BaseRecord user, String bookObjectId, String locationObjectId,
			String variantObjectId, org.cote.accountmanager.olio.sd.SDUtil sdu) {
		BaseRecord book = requireBook(user, bookObjectId);
		requireBookUpdate(user, book, "render a location");
		BaseRecord[] subject = requireLocationSubject(user, book, locationObjectId, variantObjectId);
		PbLocationUtil.requireUnlocked(subject[0], "render it");
		requireService(ServerConfigUtil.SERVER_SD);
		BaseRecord workflow = ensureWorkflow(user, book);
		Map<String, Object> out = new LinkedHashMap<>();
		BaseRecord node = ensureLocationNode(user, book, workflow, subject[0], subject[1], out);
		requireNotPinned(node);

		List<Long> nodeIds = List.of((Long) node.get(FieldNames.FIELD_ID));
		String claimKey = "sync:" + UUID.randomUUID();
		Long conflict = PbNodeInflight.tryClaim(nodeIds, claimKey);
		if(conflict != null) {
			throw new PictureBookException(409, "Node " + node.get(OlioFieldNames.FIELD_PB_HANDLE)
				+ " is being rendered by run " + PbNodeInflight.runOf(conflict.longValue()));
		}
		try {
			out.putAll(PbNodeExecutor.executeNodeRun(user, book, workflow, node, sdu));
			out.put("executed", Boolean.TRUE);
			return out;
		}
		finally {
			PbNodeInflight.release(nodeIds, claimKey);
		}
	}

	/**
	 * Run the whole-book location pass (V3 §7.1, §28 step 3) on demand: every scene's setting is clustered
	 * by the LLM into {@code olio.pb.locationProposal} rows for the reviewer. Synchronous and LLM-bound
	 * (one call per 40 scenes); a hard LLM failure is reported on the result ({@code hardFailure}), never
	 * thrown. {@code chatConfigName} null means the book's resolved config.
	 */
	public static Map<String, Object> proposeLocations(BaseRecord user, String bookObjectId, String chatConfigName) {
		BaseRecord book = requireBook(user, bookObjectId);
		requireBookUpdate(user, book, "propose locations");
		requireLlmServiceByName(user, chatConfigName);
		PbLocationUtil.LocationPassResult r = PbLocationUtil.proposeLocations(user, book, chatConfigName);
		Map<String, Object> out = new LinkedHashMap<>();
		out.put("bookObjectId", book.get(FieldNames.FIELD_OBJECT_ID));
		out.putAll(locationPassDto(r));
		return out;
	}

	/**
	 * Submit the whole-book location pass as a job (V3 §9.1, §21, P4-4; ruling 182 (9)) - the asynchronous
	 * form of {@link #proposeLocations}: returns as soon as the job is queued; poll {@code GET /rest/job/{jobId}}
	 * for the {@link #locationPassDto} result. See {@link PbComposeJobUtil#submitProposeLocations} for what is
	 * reused and refused.
	 */
	public static Map<String, Object> requestProposeLocations(BaseRecord user, String bookObjectId, String chatConfigName) {
		BaseRecord book = requireBook(user, bookObjectId);
		requireBookUpdate(user, book, "propose locations");
		requireLlmServiceByName(user, chatConfigName);
		return PbComposeJobUtil.submitProposeLocations(user, book, chatConfigName);
	}

	// ─────────────────────────────── compose (V3 §9.1, P4-4) ───────────────────────────────

	/**
	 * Submit the whole-book compose job (V3 §9.1 ratified A, §21, P4-4): every scene without a current
	 * composition is composed in story order, then the whole-book location pass runs; with {@code quickStart}
	 * each newly composed scene is also rendered once at the DRAFT preset. Idempotent on a composed book - the
	 * answer is {@code submitted:false} and nothing is queued - so a client may call it on every V3 open.
	 * {@code force} re-composes every scene, user-edited ones included. V3 books only (409 otherwise).
	 *
	 * @return {@link PbComposeJobUtil#submitCompose}'s map: {@code submitted}, {@code jobId}, {@code jobStatus},
	 *         {@code reused}, the scene tally and the echoed options
	 */
	public static Map<String, Object> requestCompose(BaseRecord user, String bookObjectId, boolean quickStart, boolean force,
			String chatConfigName, String sdApiType, String sdServer) {
		return requestCompose(user, bookObjectId, quickStart, force, chatConfigName, sdApiType, sdServer, null);
	}

	/**
	 * {@link #requestCompose(BaseRecord, String, boolean, boolean, String, String, String)} with the deployment's
	 * {@code datagen.path}, which lets the job build a wardrobe alternate when the LLM reports an outfit change
	 * (V3 §6.1, P4-5); without it an outfit is honoured only when the book world is already open in this JVM.
	 */
	public static Map<String, Object> requestCompose(BaseRecord user, String bookObjectId, boolean quickStart, boolean force,
			String chatConfigName, String sdApiType, String sdServer, String dataPath) {
		BaseRecord book = requireBook(user, bookObjectId);
		requireBookUpdate(user, book, "compose scenes");
		/// Quick-start renders every composed scene on the SD server (PbComposeJobUtil -> executePlanScene, below the
		/// scene-render gates), so it carries the same style predicate; a plain compose renders nothing and is not gated.
		/// Decided once, at admission: the job never re-checks mid-run (architecture.md, gates never live in a job).
		if(quickStart) {
			requireRenderableStyle(user, book, "quick-start render");
		}
		/// Compose is an LLM pass; a quick start also renders the composed scenes (SD).
		if(quickStart) {
			requireLlmServiceByName(user, chatConfigName);
			requireService(ServerConfigUtil.SERVER_SD);
		}
		else {
			requireLlmServiceByName(user, chatConfigName);
		}
		return PbComposeJobUtil.submitCompose(user, book, quickStart, force, chatConfigName, sdApiType, sdServer, dataPath);
	}

	/**
	 * Compose one scene synchronously (V3 §9.1 lazy / explicit re-compose, P4-4): one LLM call, the result as
	 * {@link #composeResultDto}. Refused with 409 while a compose job holds the book in this JVM, so a
	 * per-scene call never races the job on the same rows. Without {@code force} a user-edited composition is
	 * left alone ({@code skippedUserEdited}); with it, every existing composition of the scene is replaced. A
	 * scene with no composition is migrated first, as under the job ({@link PbComposeUtil#composeSceneMigratedFirst}),
	 * and a written compose marks the scene's render node STALE ({@code nodeStale} / {@code nodeStatus}).
	 */
	public static Map<String, Object> composeScene(BaseRecord user, String bookObjectId, String sceneObjectId,
			String chatConfigName, boolean force) {
		return composeScene(user, bookObjectId, sceneObjectId, chatConfigName, force, null);
	}

	/** {@link #composeScene(BaseRecord, String, String, String, boolean)} with {@code datagen.path} for outfit changes (§6.1). */
	public static Map<String, Object> composeScene(BaseRecord user, String bookObjectId, String sceneObjectId,
			String chatConfigName, boolean force, String dataPath) {
		BaseRecord book = requireBook(user, bookObjectId);
		requireBookUpdate(user, book, "compose scenes");
		BaseRecord scene = requireSceneOfBook(user, book, sceneObjectId);
		PbComposeJobUtil.requireNotComposing(bookObjectId);
		BaseRecord cfg = PbComposeJobUtil.resolveChatConfig(user, chatConfigName);
		requireServiceFor(user, cfg, ServerConfigUtil.SERVER_LLM);
		PbComposeUtil.ComposeResult r = PbComposeUtil.composeSceneMigratedFirst(user, book, scene, cfg, force, null, dataPath);
		PbComposeUtil.staleAfterCompose(user, scene, r);
		Map<String, Object> out = new LinkedHashMap<>();
		out.put("bookObjectId", book.get(FieldNames.FIELD_OBJECT_ID));
		out.put("sceneObjectId", scene.get(FieldNames.FIELD_OBJECT_ID));
		out.put("sceneIndex", scene.get(OlioFieldNames.FIELD_PB_SCENE_INDEX));
		out.putAll(composeResultDto(r));
		return out;
	}

	/**
	 * Import extracted scenes into the V3 book identified by {@code pb2BookObjectId} and submit its compose
	 * job (V3 §9.1 "composed up front", P4-4). The import's own result ({@code pictureBookMeta}, with the
	 * top-level {@code bookObjectId} / {@code pb2BookObjectId} / {@code scenes} the client reads) is returned
	 * unchanged with {@code composeJob} (the submit result) or {@code composeJobError} ({@code status},
	 * {@code message}) added. A compose that cannot be queued never fails the import - the scenes are saved;
	 * the client can submit the compose again from the book.
	 * <p>
	 * Every import is bound to a book (I-1 / KI-89 (b), 2026-11-13): a blank {@code pb2BookObjectId} is a 400,
	 * an unknown or unreadable book a 404 and a book the caller may not update a 403 - all raised BEFORE
	 * {@code PictureBookUtil.createFromScenes} writes anything, in the facade's usual
	 * {@code requireBook} -> {@code requireBookUpdate} order. The former bookless import (group + meta only,
	 * {@code composeJobSkipped: "no PictureBook was bound to the import"}) is gone with the PB1 reader that
	 * was the only surface able to show it.
	 * <p>
	 * The book's graph is built here too (P10-B 1): the workflow and one RENDER_PLAN node per imported scene,
	 * created as the book's updater after the same gates, so the reader and the workflow canvas show a graph
	 * the moment the wizard hands off instead of a "no workflow yet" state that nothing in the UI could leave.
	 * Reported as {@code graph} ({@code workflowObjectId}, {@code sceneCount}, {@code nodesMaterialized}) or
	 * {@code graphError}; a graph that could not be built never fails the import either - the render routes
	 * create the same nodes on first use.
	 */
	public static Map<String, Object> createFromScenesAndCompose(BaseRecord user, String workObjectId, String chatConfigName,
			String genre, String bookName, List<Map<String, Object>> sceneList, List<Map<String, Object>> charDataList,
			String dataPath, String pb2BookObjectId) {
		if(pb2BookObjectId == null || pb2BookObjectId.isBlank()) {
			throw new PictureBookException(400, "pb2BookObjectId is required: every import must be bound to a PictureBook"
				+ " (the bookless PB1 import was removed - KI-89)");
		}
		BaseRecord book = requireBook(user, pb2BookObjectId);
		requireBookUpdate(user, book, "import scenes");
		/// The work's existence comes first (404), then the switch, then the import's writes.
		if(PictureBookUtil.findWork(user, workObjectId) == null) {
			throw new PictureBookException(404, "Work not found");
		}
		requireLlmServiceByName(user, chatConfigName);
		BaseRecord meta = PictureBookUtil.createFromScenes(user, workObjectId, chatConfigName, genre, bookName, sceneList,
			charDataList, dataPath, pb2BookObjectId);
		Map<String, Object> out = new LinkedHashMap<>();
		if(meta != null) {
			Map<String, Object> m = JSONUtil.getMap(meta.toFullString().getBytes(StandardCharsets.UTF_8), String.class, Object.class);
			if(m != null) {
				out.putAll(m);
			}
		}
		try {
			try {
				out.put("graph", buildSceneGraph(user, book));
			}
			catch(PictureBookException e) {
				Map<String, Object> err = new LinkedHashMap<>();
				err.put("status", Integer.valueOf(e.getStatus()));
				err.put("message", e.getMessage());
				out.put("graphError", err);
				logger.warn("createFromScenes: scenes imported but the graph was not built: " + e.getStatus() + " " + e.getMessage());
			}
			catch(RuntimeException e) {
				Map<String, Object> err = new LinkedHashMap<>();
				err.put("status", Integer.valueOf(500));
				err.put("message", curatedMessage(e));
				out.put("graphError", err);
				logger.error("createFromScenes: scenes imported but the graph was not built", e);
			}
			out.put("composeJob", PbComposeJobUtil.submitCompose(user, book, false, false, chatConfigName, null, null, dataPath));
		}
		catch(PictureBookException e) {
			Map<String, Object> err = new LinkedHashMap<>();
			err.put("status", Integer.valueOf(e.getStatus()));
			err.put("message", e.getMessage());
			out.put("composeJobError", err);
			logger.warn("createFromScenes: scenes imported but the compose job was not queued: " + e.getStatus() + " " + e.getMessage());
		}
		catch(RuntimeException e) {
			Map<String, Object> err = new LinkedHashMap<>();
			err.put("status", Integer.valueOf(500));
			err.put("message", curatedMessage(e));
			out.put("composeJobError", err);
			logger.error("createFromScenes: scenes imported but the compose job was not queued", e);
		}
		return out;
	}

	/** The wire shape of one {@link PbComposeUtil.ComposeResult}: the outcome flags, the composition and its rows. */
	public static Map<String, Object> composeResultDto(PbComposeUtil.ComposeResult r) {
		Map<String, Object> m = new LinkedHashMap<>();
		if(r == null) {
			return m;
		}
		m.put("written", Boolean.valueOf(r.isWritten()));
		m.put("cancelled", Boolean.valueOf(r.cancelled));
		m.put("skippedUserEdited", Boolean.valueOf(r.skippedUserEdited));
		m.put("migratedFallback", Boolean.valueOf(r.migratedFallback));
		m.put("migratedFirst", Boolean.valueOf(r.migratedFirst));
		m.put("hardFailure", Boolean.valueOf(r.hardFailure));
		m.put("failureReason", r.failureReason);
		m.put("nodeStale", Boolean.valueOf(r.nodeStale));
		m.put("nodeStatus", r.nodeStatus);
		m.put("source", (r.source != null ? r.source.name() : null));
		m.put("castTier", (r.castTier != null ? r.castTier.name() : null));
		m.put("warnings", stripRaw(r.warnings));
		m.put("unresolvedNames", (r.unresolvedNames != null ? new ArrayList<>(r.unresolvedNames) : new ArrayList<>()));
		m.put("unrecognizedPlacements", (r.unrecognizedPlacements != null ? new ArrayList<>(r.unrecognizedPlacements) : new ArrayList<>()));
		m.put("locationHint", r.locationHint);
		m.put("outfitsCreated", Integer.valueOf(r.outfitsCreated));
		m.put("outfitsReused", Integer.valueOf(r.outfitsReused));
		m.put("outfitsSkipped", Integer.valueOf(r.outfitsSkipped));
		m.put("pinsPreserved", Integer.valueOf(r.pinsPreserved));
		m.put("elapsedMs", Long.valueOf(r.elapsedMs));
		m.put("compositionObjectId", (r.composition != null ? r.composition.get(FieldNames.FIELD_OBJECT_ID) : null));
		m.put("composition", (r.composition != null ? compositionDto(r.composition) : null));
		List<Map<String, Object>> actors = new ArrayList<>();
		if(r.actors != null) {
			for(BaseRecord a : r.actors) {
				actors.add(actorDto(a));
			}
		}
		m.put("actors", actors);
		List<Map<String, Object>> elements = new ArrayList<>();
		if(r.elements != null) {
			for(BaseRecord e : r.elements) {
				elements.add(elementDto(e));
			}
		}
		m.put("elements", elements);
		return m;
	}

	private static Map<String, Object> compositionDto(BaseRecord c) {
		Map<String, Object> m = new LinkedHashMap<>();
		m.put("objectId", c.get(FieldNames.FIELD_OBJECT_ID));
		m.put("name", c.get(FieldNames.FIELD_NAME));
		m.put("source", enumString(c, OlioFieldNames.FIELD_PB_SOURCE));
		m.put("purpose", enumString(c, OlioFieldNames.FIELD_PB_PURPOSE));
		m.put("shotType", enumString(c, OlioFieldNames.FIELD_PB_SHOT_TYPE));
		m.put("viewpoint", enumString(c, OlioFieldNames.FIELD_PB_VIEWPOINT));
		m.put("cameraText", c.get(OlioFieldNames.FIELD_PB_CAMERA_TEXT));
		m.put("mood", c.get(OlioFieldNames.FIELD_PB_MOOD));
		m.put("settingText", c.get(OlioFieldNames.FIELD_PB_SETTING_TEXT));
		m.put("action", c.get(OlioFieldNames.FIELD_PB_ACTION));
		m.put("locationObjectId", fkObjectId(c, FieldNames.FIELD_LOCATION, null));
		m.put("locationVariant", c.get(OlioFieldNames.FIELD_PB_LOCATION_VARIANT));
		m.put("focalActorObjectId", fkObjectId(c, OlioFieldNames.FIELD_PB_FOCAL_ACTOR, null));
		m.put("userEdited", c.get(OlioFieldNames.FIELD_PB_USER_EDITED));
		m.put("revision", c.get(OlioFieldNames.FIELD_PB_REVISION));
		m.put("promptLocked", c.get(OlioFieldNames.FIELD_PB_PROMPT_LOCKED));
		m.put("promptOverride", (c.hasField(OlioFieldNames.FIELD_PB_PROMPT_OVERRIDE) ? c.get(OlioFieldNames.FIELD_PB_PROMPT_OVERRIDE) : null));
		return m;
	}

	private static Map<String, Object> actorDto(BaseRecord a) {
		Map<String, Object> m = new LinkedHashMap<>();
		m.put("objectId", a.get(FieldNames.FIELD_OBJECT_ID));
		m.put("name", a.get(FieldNames.FIELD_NAME));
		m.put("characterObjectId", fkObjectId(a, OlioFieldNames.FIELD_PB_CHARACTER, null));
		m.put("characterName", fkName(a, OlioFieldNames.FIELD_PB_CHARACTER));
		m.put("apparelObjectId", fkObjectId(a, OlioFieldNames.FIELD_APPAREL, null));
		m.put("role", enumString(a, OlioFieldNames.FIELD_PB_ROLE));
		m.put("priority", a.get(OlioFieldNames.FIELD_PB_PRIORITY));
		m.put("pose", a.get(OlioFieldNames.FIELD_PB_POSE));
		m.put("expression", a.get(FieldNames.FIELD_EXPRESSION));
		m.put("action", a.get(OlioFieldNames.FIELD_PB_ACTION));
		m.put("facing", a.get(OlioFieldNames.FIELD_PB_FACING));
		m.put("x", a.get(OlioFieldNames.FIELD_PB_X));
		m.put("y", a.get(OlioFieldNames.FIELD_PB_Y));
		m.put("w", a.get(OlioFieldNames.FIELD_PB_W));
		m.put("h", a.get(OlioFieldNames.FIELD_PB_H));
		m.put("depth", a.get(OlioFieldNames.FIELD_PB_DEPTH));
		m.put("count", a.get(FieldNames.FIELD_COUNT));
		m.put("description", a.get(FieldNames.FIELD_DESCRIPTION));
		m.put("referencePolicy", enumString(a, OlioFieldNames.FIELD_PB_REFERENCE_POLICY));
		return m;
	}

	private static Map<String, Object> elementDto(BaseRecord e) {
		Map<String, Object> m = new LinkedHashMap<>();
		m.put("objectId", e.get(FieldNames.FIELD_OBJECT_ID));
		m.put("elementType", enumString(e, OlioFieldNames.FIELD_PB_ELEMENT_TYPE));
		m.put("description", e.get(FieldNames.FIELD_DESCRIPTION));
		m.put("x", e.get(OlioFieldNames.FIELD_PB_X));
		m.put("y", e.get(OlioFieldNames.FIELD_PB_Y));
		m.put("w", e.get(OlioFieldNames.FIELD_PB_W));
		m.put("h", e.get(OlioFieldNames.FIELD_PB_H));
		m.put("depth", e.get(OlioFieldNames.FIELD_PB_DEPTH));
		m.put("importance", enumString(e, OlioFieldNames.FIELD_PB_IMPORTANCE));
		m.put("itemObjectId", fkObjectId(e, OlioFieldNames.FIELD_ITEM, null));
		return m;
	}

	/**
	 * The book's location proposals, newest pass first as stored; {@code status} filters case-insensitively
	 * on {@code PbProposalStatusEnumType} (null = all; unknown = 400).
	 */
	public static Map<String, Object> listLocationProposals(BaseRecord user, String bookObjectId, String status) {
		BaseRecord book = requireBook(user, bookObjectId);
		PbProposalStatusEnumType st = null;
		if(status != null && !status.isBlank()) {
			for(PbProposalStatusEnumType s : PbProposalStatusEnumType.values()) {
				if(s.name().equalsIgnoreCase(status.trim())) {
					st = s;
				}
			}
			if(st == null) {
				throw new PictureBookException(400, "Unknown proposal status; one of proposed, accepted, rejected");
			}
		}
		List<Map<String, Object>> dtos = new ArrayList<>();
		for(BaseRecord p : PbLocationUtil.listProposals(user, book, st)) {
			dtos.add(proposalDto(p));
		}
		Map<String, Object> out = new LinkedHashMap<>();
		out.put("bookObjectId", book.get(FieldNames.FIELD_OBJECT_ID));
		out.put("proposals", dtos);
		return out;
	}

	/**
	 * Accept a proposal (V3 §7.1): resolve or create the location, re-point the proposal's scenes
	 * ({@code overwriteSceneLocation} also moves scenes that already point elsewhere), fold aliases, and -
	 * when this book already has a workflow - materialize the location's LOCATION node, seeded from the
	 * scenes' selected landscapes. A book with no workflow yet gets its node at the first render instead.
	 * 404 proposal not in this book, 409 unless it is PROPOSED.
	 */
	public static Map<String, Object> acceptLocationProposal(BaseRecord user, String bookObjectId, String proposalObjectId,
			boolean overwriteSceneLocation) {
		BaseRecord book = requireBook(user, bookObjectId);
		requireBookUpdate(user, book, "accept a location proposal");
		BaseRecord proposal = requireProposalOfBook(user, book, proposalObjectId);
		PbLocationUtil.ProposalAcceptResult r = PbLocationUtil.acceptProposal(user, book, proposal, overwriteSceneLocation);
		Map<String, Object> out = new LinkedHashMap<>();
		out.put("proposal", (r.proposal != null ? proposalDto(r.proposal) : null));
		out.put("locationObjectId", (r.location != null ? r.location.get(FieldNames.FIELD_OBJECT_ID) : null));
		out.put("locationCreated", Boolean.valueOf(r.locationCreated));
		out.put("scenesRepointed", Integer.valueOf(r.scenesRepointed));
		out.put("scenesSkipped", Integer.valueOf(r.scenesSkipped));
		out.put("nodesMarkedStale", Integer.valueOf(r.nodesMarkedStale));
		out.put("aliasesFolded", Integer.valueOf(r.aliasesFolded));
		out.put("warnings", stripRaw(r.warnings));
		BaseRecord workflow = PbGraphUtil.findWorkflow(user, book);
		if(workflow != null && r.location != null && !PbLocationUtil.isLocked(r.location)) {
			BaseRecord node = ensureLocationNode(user, book, workflow, r.location, null, out);
			out.put("nodeObjectId", node.get(FieldNames.FIELD_OBJECT_ID));
		}
		return out;
	}

	/** Reject a proposal with an optional reason; 404 not in this book, 409 unless PROPOSED. */
	public static Map<String, Object> rejectLocationProposal(BaseRecord user, String bookObjectId, String proposalObjectId, String reason) {
		BaseRecord book = requireBook(user, bookObjectId);
		requireBookUpdate(user, book, "reject a location proposal");
		BaseRecord proposal = requireProposalOfBook(user, book, proposalObjectId);
		BaseRecord rejected = PbLocationUtil.rejectProposal(user, book, proposal, reason);
		return proposalDto(rejected != null ? rejected : proposal);
	}

	/**
	 * Merge {@code duplicate} into {@code survivor} (V3 §7.1 "sameAs"): scenes, variants and graph bindings
	 * re-pointed, aliases folded, the duplicate (and its orphan POI) deleted. 404 either side outside the
	 * world, 400 same record, 409 while either is locked, 403 when a scene re-point is not permitted.
	 */
	public static Map<String, Object> mergeLocations(BaseRecord user, String bookObjectId, String duplicateObjectId,
			String survivorObjectId) {
		BaseRecord book = requireBook(user, bookObjectId);
		requireBookUpdate(user, book, "merge locations");
		BaseRecord dup = PbLocationUtil.requireLocationOfBook(user, book, duplicateObjectId);
		BaseRecord sur = PbLocationUtil.requireLocationOfBook(user, book, survivorObjectId);
		if(!PbLocationUtil.mergeLocations(user, book, dup, sur)) {
			throw new PictureBookException(403, "Not permitted to merge these locations");
		}
		Map<String, Object> out = new LinkedHashMap<>();
		out.put("merged", Boolean.TRUE);
		out.put("duplicateObjectId", duplicateObjectId);
		out.put("survivorObjectId", survivorObjectId);
		out.put("survivor", getLocation(user, bookObjectId, survivorObjectId));
		return out;
	}

	/**
	 * Point a scene or ChapBook page of {@code book} at a library location / variant, or clear the pointer
	 * (V3 §7.2, §24 P3-6 as-built, §26; design §27 {@code PUT /{book}/scene/{scene}/location}). The one
	 * pointing path with a staleness event: {@link PbBookUtil#setSceneLocation} patches the two FKs as the
	 * caller and then marks the scene's node STALE, which generic {@code PATCH /rest/model} cannot do.
	 * <p>
	 * Gate order: 404 book, 403 unless the caller may update the book, 404 scene outside the book, then the
	 * subject through {@link #requireLocationSubject} - a location of another world is a 404 (D4), a variant
	 * under a different location than the one named is a 404; naming only the variant resolves its parent.
	 * Both ids blank clears both pointers. A pinned node is <b>not</b> a conflict: the pointer is scene
	 * data, and a pin only stops the runner from replacing the node's artifact ({@code PbGraphUtil#setPinned}),
	 * so the scene is re-pointed, the node is marked STALE like any other, and {@code pinned:true} is echoed
	 * so the Ux can say "unpin to re-render". A RUNNING node is left alone by the mark ({@code nodeStale:false}).
	 *
	 * @return {@code sceneObjectId}, {@code locationObjectId} / {@code locationName} / {@code variantObjectId} /
	 *         {@code variantName} as persisted (null when cleared), {@code updated:true}, {@code nodeStale},
	 *         {@code pinned} and {@code nodeStatus} (null when the scene has no node)
	 */
	public static Map<String, Object> setSceneLocation(BaseRecord user, String bookObjectId, String sceneObjectId,
		String locationObjectId, String variantObjectId) {
		BaseRecord book = requireBook(user, bookObjectId);
		requireBookUpdate(user, book, "point a scene at a location");
		BaseRecord scene = requireSceneOfBook(user, book, sceneObjectId);
		BaseRecord location = null;
		BaseRecord variant = null;
		boolean hasLocation = (locationObjectId != null && !locationObjectId.isBlank());
		boolean hasVariant = (variantObjectId != null && !variantObjectId.isBlank());
		if(hasLocation || hasVariant) {
			BaseRecord[] subject = requireLocationSubject(user, book, (hasLocation ? locationObjectId.trim() : null),
				(hasVariant ? variantObjectId.trim() : null));
			location = subject[0];
			variant = subject[1];
		}
		boolean nodeStale = PbBookUtil.setSceneLocation(user, scene, location, variant);
		Map<String, Object> out = new LinkedHashMap<>();
		out.put("sceneObjectId", scene.get(FieldNames.FIELD_OBJECT_ID));
		out.put("locationObjectId", (location != null ? location.get(FieldNames.FIELD_OBJECT_ID) : null));
		out.put("locationName", (location != null ? location.get(FieldNames.FIELD_NAME) : null));
		out.put("variantObjectId", (variant != null ? variant.get(FieldNames.FIELD_OBJECT_ID) : null));
		out.put("variantName", (variant != null ? variant.get(FieldNames.FIELD_NAME) : null));
		out.put("updated", Boolean.TRUE);
		out.put("nodeStale", Boolean.valueOf(nodeStale));
		BaseRecord nodeRef = scene.get(OlioFieldNames.FIELD_PB_SCENE_NODE);
		Long nodeId = (nodeRef != null ? nodeRef.get(FieldNames.FIELD_ID) : null);
		BaseRecord node = (nodeId != null && nodeId.longValue() > 0L ? PbGraphUtil.readNodeById(user, nodeId.longValue(), orgOf(user)) : null);
		out.put("pinned", Boolean.valueOf(node != null && Boolean.TRUE.equals(node.get(OlioFieldNames.FIELD_PB_PINNED, null))));
		out.put("nodeStatus", (node != null ? enumString(node, OlioFieldNames.FIELD_PB_NODE_STATUS) : null));
		return out;
	}

	// ─── scene authoring (2026-12-02): add a scene to an existing book, set a scene's cast ───

	/** Longest title {@link #addScene} accepts. */
	public static final int MAX_SCENE_TITLE = 256;

	/**
	 * Add a blank scene to an existing PictureBook ({@code POST /{book}/scene}). Until now a scene could only
	 * come from extraction or the creation wizard's Step 2 - Edit › Pages had no way to add one.
	 * <p>
	 * The scene is created as the caller in the group its sibling scenes live in (a series chapter's scenes
	 * are not under {@code bookGroupPath(slug)}), falling back to {@link PbBookUtil#bookGroupPath} for a book
	 * with no scenes. Its {@code name} is {@link PbBookUtil#sceneName} at the first free index (names are fixed
	 * at create, as {@code ChapBookUtil.splitScene} does), it is marked {@code userEdited}, seated directly
	 * after {@code afterSceneObjectId} (or appended when absent) and the book reindexed {@code 0..n-1}. No node,
	 * composition or cast is made here: the first render creates the scene's terminal
	 * ({@link #requestSceneRender}) and composes it lazily from {@code scene.characters}
	 * ({@code PbComposeUtil.ensureComposition}).
	 * <p>
	 * Gate order: 404 book, 403 unless the caller may update the book, 409 on a ChapBook (pages come from
	 * New Poem / Split / Add from Data, and a page needs a stanza), 404 {@code afterSceneObjectId} outside
	 * the book, 400 title too long. A failed reindex removes the new scene again.
	 *
	 * @return {@code sceneObjectId}, {@code sceneIndex} (after the reindex), {@code name}, {@code title}, {@code created:true}
	 */
	public static Map<String, Object> addScene(BaseRecord user, String bookObjectId, String afterSceneObjectId, String title) {
		BaseRecord book = requireBook(user, bookObjectId);
		requireBookUpdate(user, book, "add a scene");
		if(PbNodeExecutor.isChapBook(book)) {
			throw new PictureBookException(409, "ChapBook pages are added with New Poem, Add from Data or Split, not as scenes");
		}
		String afterOid = (afterSceneObjectId != null && !afterSceneObjectId.isBlank() ? afterSceneObjectId.trim() : null);
		if(afterOid != null) {
			requireSceneOfBook(user, book, afterOid);
		}
		String t = (title != null && !title.isBlank() ? title.trim() : "New scene");
		if(t.length() > MAX_SCENE_TITLE) {
			throw new PictureBookException(400, "Scene title is longer than " + MAX_SCENE_TITLE + " characters");
		}

		List<BaseRecord> scenes = PbBookUtil.listScenes(user, book);
		/// A book whose extracted scene list is longer than its olio.pb.scene rows still creates rows lazily BY INDEX
		/// on first render (PbPipelineUtil.getCreateSceneRow, the PB1-recording path). Inserting a row and reindexing
		/// there would make a later render of extracted scene N pick up the wrong row, so refuse rather than corrupt.
		/// Books imported through createFromScenes have a row for every scene (dualWriteImportedScenes).
		int extracted = extractedSceneCount(user, bookObjectId);
		if(extracted > scenes.size()) {
			throw new PictureBookException(409, "This book has " + extracted + " extracted scenes but only " + scenes.size()
				+ " scene records; render (or repair) the book so every extracted scene has its record before adding scenes");
		}
		int insertAt = scenes.size();
		List<String> taken = new ArrayList<>(scenes.size());
		Long siblingGroupId = null;
		for(int i = 0; i < scenes.size(); i++) {
			BaseRecord s = scenes.get(i);
			taken.add(s.get(FieldNames.FIELD_NAME));
			if(afterOid != null && afterOid.equals(s.get(FieldNames.FIELD_OBJECT_ID))) {
				insertAt = i + 1;
			}
			if(siblingGroupId == null) {
				Long gid = s.get(FieldNames.FIELD_GROUP_ID);
				if(gid != null && gid.longValue() > 0L) siblingGroupId = gid;
			}
		}
		int newIndex = scenes.size();
		while(taken.contains(PbBookUtil.sceneName(book, newIndex))) {
			newIndex++;
		}
		String groupPath = null;
		if(siblingGroupId != null) {
			BaseRecord grp = IOSystem.getActiveContext().getAccessPoint().findById(user, ModelNames.MODEL_GROUP, siblingGroupId.longValue());
			groupPath = (grp != null ? grp.get(FieldNames.FIELD_PATH) : null);
		}
		if(groupPath == null) {
			String slug = book.get(OlioFieldNames.FIELD_PB_SLUG);
			if(slug == null || slug.isBlank()) {
				throw new PictureBookException(500, "Book " + book.get(FieldNames.FIELD_OBJECT_ID) + " carries no slug");
			}
			groupPath = PbBookUtil.bookGroupPath(slug);
		}

		BaseRecord created = PbBookUtil.createScene(user, book, newIndex, t, groupPath);
		String newOid = created.get(FieldNames.FIELD_OBJECT_ID);
		BaseRecord patch = PbGraphUtil.patchOf(created, OlioModelNames.MODEL_PB_SCENE, OlioFieldNames.FIELD_PB_USER_EDITED);
		try {
			patch.set(OlioFieldNames.FIELD_PB_USER_EDITED, Boolean.TRUE);
		}
		catch(FieldException | ValueException | ModelNotFoundException e) {
			IOSystem.getActiveContext().getAccessPoint().delete(user, created);
			throw new PictureBookException(500, "Failed to assemble the new scene patch: " + e.getMessage());
		}
		if(IOSystem.getActiveContext().getAccessPoint().update(user, patch) == null) {
			IOSystem.getActiveContext().getAccessPoint().delete(user, created);
			throw new PictureBookException(500, "Failed to mark the new scene " + newOid + " as user-authored");
		}

		List<String> ordered = new ArrayList<>(scenes.size() + 1);
		for(BaseRecord s : scenes) {
			ordered.add(s.get(FieldNames.FIELD_OBJECT_ID));
		}
		ordered.add(insertAt, newOid);
		try {
			PbBookUtil.reorderScenes(user, book, ordered);
		}
		catch(RuntimeException e) {
			IOSystem.getActiveContext().getAccessPoint().delete(user, created);
			throw e;
		}
		BaseRecord fresh = PbBookUtil.readScene(user, newOid, orgOf(user));
		Map<String, Object> out = new LinkedHashMap<>();
		out.put("sceneObjectId", newOid);
		out.put("sceneIndex", (fresh != null ? fresh.get(OlioFieldNames.FIELD_PB_SCENE_INDEX) : Integer.valueOf(insertAt)));
		out.put("name", created.get(FieldNames.FIELD_NAME));
		out.put("title", t);
		out.put("created", Boolean.TRUE);
		return out;
	}

	/**
	 * Replace a scene's cast with {@code characterObjectIds} ({@code PUT /{book}/scene/{scene}/characters}).
	 * <p>
	 * Writes the two places the V3 renderer reads a cast from, so the edit actually changes the next render:
	 * <ol>
	 * <li>{@code olio.pb.scene.characters} participations, added / removed as the caller through
	 *     {@code AccessPoint.member} - the roster {@code PbComposeUtil.collectCast} composes from (tier a);</li>
	 * <li>when the scene already has a SCENE composition, its {@code olio.pb.sceneActor} rows - which is what
	 *     {@code PbRenderPlanUtil.actorsOf} renders: an added character gets an actor row
	 *     ({@code PbComposeUtil.createActorRow}, default SUPPORTING placement), a removed one loses every row that
	 *     names it ({@code deleteActorRow}), and the composition is marked user-edited through
	 *     {@code touchEdited} (so a later compose never overwrites the cast) which also marks the node STALE.</li>
	 * </ol>
	 * With no composition the scene's node is marked STALE directly; the next render composes from the new roster.
	 * The legacy scene notes / book meta lists are not touched: no V3 reader consults them for a cast.
	 * <p>
	 * Gate order: 404 book, 403 unless the caller may update the book, 404 scene outside the book, 404 a character
	 * that is not a character of this book ({@code PbWardrobeUtil.requireCharacterOfBook}), then the writes. Every
	 * id is validated before anything is written. A refused write is a 500 naming it.
	 *
	 * @return {@code sceneObjectId}, {@code characters} [{objectId, name}] as persisted, {@code added} / {@code removed}
	 *         (objectIds), {@code actorsAdded} / {@code actorsRemoved}, {@code compositionUpdated}, {@code nodeStale}
	 */
	public static Map<String, Object> setSceneCharacters(BaseRecord user, String bookObjectId, String sceneObjectId, List<String> characterObjectIds) {
		BaseRecord book = requireBook(user, bookObjectId);
		requireBookUpdate(user, book, "edit a scene's characters");
		BaseRecord scene = requireSceneOfBook(user, book, sceneObjectId);
		if(characterObjectIds == null) {
			throw new PictureBookException(400, "characterObjectIds is required (an empty list clears the cast)");
		}
		LinkedHashMap<String, BaseRecord> wanted = new LinkedHashMap<>();
		for(String oid : characterObjectIds) {
			if(oid == null || oid.isBlank() || wanted.containsKey(oid.trim())) continue;
			wanted.put(oid.trim(), PbWardrobeUtil.requireCharacterOfBook(user, book, oid.trim()));
		}

		LinkedHashMap<Long, BaseRecord> current = new LinkedHashMap<>();
		for(BaseRecord c : sceneCast(user, scene)) {
			current.put(PbHealthUtil.idOf(c), c);
		}
		Set<Long> wantedIds = new HashSet<>();
		for(BaseRecord c : wanted.values()) wantedIds.add(PbHealthUtil.idOf(c));

		List<BaseRecord> toAdd = new ArrayList<>();
		for(BaseRecord c : wanted.values()) {
			if(!current.containsKey(PbHealthUtil.idOf(c))) toAdd.add(c);
		}
		List<BaseRecord> toRemove = new ArrayList<>();
		for(BaseRecord c : current.values()) {
			if(!wantedIds.contains(PbHealthUtil.idOf(c))) toRemove.add(c);
		}

		for(BaseRecord c : toRemove) {
			if(!IOSystem.getActiveContext().getAccessPoint().member(user, scene, OlioFieldNames.FIELD_PB_CHARACTERS, c, null, false)) {
				throw new PictureBookException(500, "Failed to remove " + c.get(FieldNames.FIELD_NAME) + " from scene " + sceneObjectId);
			}
		}
		for(BaseRecord c : toAdd) {
			if(!IOSystem.getActiveContext().getAccessPoint().member(user, scene, OlioFieldNames.FIELD_PB_CHARACTERS, c, null, true)
				&& !IOSystem.getActiveContext().getMemberUtil().isMember(c, scene, OlioFieldNames.FIELD_PB_CHARACTERS)) {
				throw new PictureBookException(500, "Failed to add " + c.get(FieldNames.FIELD_NAME) + " to scene " + sceneObjectId);
			}
		}

		int actorsAdded = 0;
		int actorsRemoved = 0;
		boolean compositionUpdated = false;
		boolean nodeStale = false;
		boolean changed = !toAdd.isEmpty() || !toRemove.isEmpty();
		Object gid = book.get(FieldNames.FIELD_GROUP_ID);
		long groupId = (gid instanceof Number ? ((Number) gid).longValue() : 0L);
		BaseRecord comp = (groupId > 0L ? PbComposeUtil.findSceneComposition(user, scene, groupId, orgOf(user)) : null);
		if(comp != null && changed) {
			Set<Long> removeIds = new HashSet<>();
			for(BaseRecord c : toRemove) removeIds.add(PbHealthUtil.idOf(c));
			Set<Long> actorChars = new HashSet<>();
			for(BaseRecord actor : PbComposeUtil.listActors(user, comp)) {
				long cid = PbHealthUtil.fkId(actor, OlioFieldNames.FIELD_PB_CHARACTER);
				if(cid > 0L && removeIds.contains(cid)) {
					PbComposeUtil.deleteActorRow(user, comp, actor);
					actorsRemoved++;
				}
				else if(cid > 0L) {
					actorChars.add(cid);
				}
			}
			for(BaseRecord c : toAdd) {
				if(actorChars.contains(PbHealthUtil.idOf(c))) continue;
				Map<String, Object> body = new LinkedHashMap<>();
				body.put("characterObjectId", c.get(FieldNames.FIELD_OBJECT_ID));
				PbComposeUtil.createActorRow(user, book, comp, body);
				actorsAdded++;
			}
			PbComposeUtil.EditResult r = PbComposeUtil.touchEdited(user, comp, scene);
			compositionUpdated = true;
			nodeStale = r.nodeStale;
		}
		else if(changed) {
			nodeStale = PbBookUtil.markSceneNodeStale(user, scene);
		}
		if(changed) {
			PbStaleUtil.touch(scene);
		}

		Map<String, Object> out = new LinkedHashMap<>();
		out.put("sceneObjectId", scene.get(FieldNames.FIELD_OBJECT_ID));
		List<Map<String, Object>> cast = new ArrayList<>();
		for(BaseRecord c : sceneCast(user, scene)) {
			Map<String, Object> m = new LinkedHashMap<>();
			m.put("objectId", c.get(FieldNames.FIELD_OBJECT_ID));
			m.put("name", c.get(FieldNames.FIELD_NAME));
			cast.add(m);
		}
		out.put("characters", cast);
		List<String> added = new ArrayList<>();
		for(BaseRecord c : toAdd) added.add(c.get(FieldNames.FIELD_OBJECT_ID));
		List<String> removed = new ArrayList<>();
		for(BaseRecord c : toRemove) removed.add(c.get(FieldNames.FIELD_OBJECT_ID));
		out.put("added", added);
		out.put("removed", removed);
		out.put("actorsAdded", Integer.valueOf(actorsAdded));
		out.put("actorsRemoved", Integer.valueOf(actorsRemoved));
		out.put("compositionUpdated", Boolean.valueOf(compositionUpdated));
		out.put("nodeStale", Boolean.valueOf(nodeStale));
		return out;
	}

	/** Length of the book's extracted scene list ({@code GET /{book}/scenes}), or 0 when it has none / cannot be read. */
	private static int extractedSceneCount(BaseRecord user, String bookObjectId) {
		try {
			List<Map<String, Object>> extracted = PictureBookUtil.listScenes(user, bookObjectId);
			return (extracted != null ? extracted.size() : 0);
		}
		catch(PictureBookException e) {
			return 0;
		}
	}

	/** The scene's {@code characters} roster as charPerson rows readable by {@code user} (uncached participations, then one IN read). */
	private static List<BaseRecord> sceneCast(BaseRecord user, BaseRecord scene) {
		List<BaseRecord> parts;
		try {
			parts = IOSystem.getActiveContext().getMemberUtil().findMembers(scene,
				OlioFieldNames.FIELD_PB_CHARACTERS, OlioModelNames.MODEL_CHAR_PERSON, 0L);
		}
		catch(Exception e) {
			throw new PictureBookException(500, "Failed to read the cast of scene " + scene.get(FieldNames.FIELD_OBJECT_ID) + ": " + e.getMessage());
		}
		if(parts == null || parts.isEmpty()) return Collections.emptyList();
		List<String> ids = new ArrayList<>();
		for(BaseRecord part : parts) {
			Object pid = part.get(FieldNames.FIELD_PARTICIPANT_ID);
			if(pid instanceof Number) ids.add(Long.toString(((Number) pid).longValue()));
		}
		if(ids.isEmpty()) return Collections.emptyList();
		Query q = QueryUtil.createQuery(OlioModelNames.MODEL_CHAR_PERSON);
		q.field(FieldNames.FIELD_ID, ComparatorEnumType.IN, String.join(",", ids));
		q.field(FieldNames.FIELD_ORGANIZATION_ID, orgOf(user));
		q.setRequest(new String[] { FieldNames.FIELD_ID, FieldNames.FIELD_OBJECT_ID, FieldNames.FIELD_NAME, FieldNames.FIELD_GROUP_ID, FieldNames.FIELD_ORGANIZATION_ID });
		q.setCache(false);
		BaseRecord[] recs = IOSystem.getActiveContext().getAccessPoint().list(user, q).getResults();
		return (recs != null ? PbGraphUtil.restoreSchema(Arrays.asList(recs), OlioModelNames.MODEL_CHAR_PERSON) : Collections.emptyList());
	}

	/** {@code [location, variant|null]} of the book's world, or the util's 404. */
	private static BaseRecord[] requireLocationSubject(BaseRecord user, BaseRecord book, String locationObjectId, String variantObjectId) {
		if(variantObjectId != null && !variantObjectId.isBlank()) {
			BaseRecord[] parent = new BaseRecord[1];
			BaseRecord variant = PbLocationUtil.requireVariantOfBook(user, book, variantObjectId, parent);
			if(locationObjectId != null && !locationObjectId.isBlank()
				&& !locationObjectId.trim().equals(parent[0].get(FieldNames.FIELD_OBJECT_ID))) {
				throw new PictureBookException(404, "Location variant not found under that location");
			}
			return new BaseRecord[] { parent[0], variant };
		}
		return new BaseRecord[] { PbLocationUtil.requireLocationOfBook(user, book, locationObjectId), null };
	}

	private static void requireNotPinned(BaseRecord node) {
		Boolean pinned = node.get(OlioFieldNames.FIELD_PB_PINNED);
		if(pinned != null && pinned.booleanValue()) {
			throw new PictureBookException(409, "Node " + node.get(OlioFieldNames.FIELD_PB_HANDLE)
				+ " is pinned. Unpin it first - pinning means do not replace this artifact.");
		}
	}

	private static BaseRecord requireProposalOfBook(BaseRecord user, BaseRecord book, String proposalObjectId) {
		if(proposalObjectId == null || proposalObjectId.isBlank()) {
			throw new PictureBookException(400, "A proposal objectId is required");
		}
		BaseRecord p = PbLocationUtil.readProposal(user, proposalObjectId, PbGraphUtil.orgId(book));
		if(p == null || PbHealthUtil.fkId(p, OlioFieldNames.FIELD_PB_BOOK) != PbHealthUtil.idOf(book)) {
			throw new PictureBookException(404, "Proposal not found in this book");
		}
		return p;
	}

	/**
	 * The LOCATION node of this book's workflow for {@code location} (or {@code variant}), created on first use
	 * - the {@link #ensureRenderPlanNode} shape: found by the deterministic handle
	 * ({@link PbPipelineUtil#locationHandle} / {@link PbPipelineUtil#locationVariantHandle}), else added with
	 * {@code scope=location|locationVariant}, {@code scopeRef=} the record objectId and ordinal 0.
	 * <p>
	 * <b>First materialization of a location node seeds its landscape chain</b> (design §28 step 3): the
	 * selected {@code landscape} artifact of every scene of this book that already points at the location is
	 * copied in as a candidate - same bytes, new artifact row on the LOCATION node, provenance in
	 * {@code refModel=olio.pb.artifact} / {@code refObjectId=<source>} - unapproved and with the node left
	 * PENDING, so a plain render still runs and the reviewer may approve a seeded candidate instead. Variant
	 * nodes are not seeded (a variant's render is a delta the scene landscapes never carried). A scene whose
	 * landscape cannot be read or copied is skipped and counted, never fatal. {@code out} receives
	 * {@code nodeObjectId}, {@code nodeMaterialized}, and {@code seeded} / {@code seedSkipped} on creation.
	 */
	private static BaseRecord ensureLocationNode(BaseRecord user, BaseRecord book, BaseRecord workflow, BaseRecord location,
			BaseRecord variant, Map<String, Object> out) {
		String locOid = location.get(FieldNames.FIELD_OBJECT_ID);
		String subjectOid = (variant != null ? variant.get(FieldNames.FIELD_OBJECT_ID) : locOid);
		String scope = (variant != null ? PbPipelineUtil.SCOPE_LOCATION_VARIANT : PbPipelineUtil.SCOPE_LOCATION);
		String handle = (variant != null ? PbPipelineUtil.locationVariantHandle(subjectOid) : PbPipelineUtil.locationHandle(locOid));
		Ensured e = ensurePlanNode(user, book, workflow, PbNodeTypeEnumType.LOCATION, scope, subjectOid, handle, 0, "location");
		BaseRecord node = e.node();
		boolean created = e.created();
		BaseRecord fresh = PbGraphUtil.readNode(user, node.get(FieldNames.FIELD_OBJECT_ID), PbGraphUtil.orgId(node));
		node = (fresh != null ? fresh : node);
		if(out != null) {
			out.put("locationObjectId", locOid);
			out.put("variantObjectId", (variant != null ? subjectOid : null));
			out.put("nodeObjectId", node.get(FieldNames.FIELD_OBJECT_ID));
			out.put("nodeMaterialized", Boolean.valueOf(created));
		}
		if(created && variant == null) {
			int[] seeded = seedLocationNode(user, book, workflow, location, node);
			if(out != null) {
				out.put("seeded", Integer.valueOf(seeded[0]));
				out.put("seedSkipped", Integer.valueOf(seeded[1]));
			}
		}
		return node;
	}

	/** @return {@code {seeded, skipped}} */
	private static int[] seedLocationNode(BaseRecord user, BaseRecord book, BaseRecord workflow, BaseRecord location, BaseRecord node) {
		int seeded = 0;
		int skipped = 0;
		String slug = book.get(OlioFieldNames.FIELD_PB_SLUG);
		String groupPath = PbBookUtil.artifactGroupPath(slug);
		for(BaseRecord scene : PbLocationUtil.scenesOfBookReferencing(user, book, location)) {
			String sceneOid = scene.get(FieldNames.FIELD_OBJECT_ID);
			try {
				BaseRecord landscapeNode = PbPipelineUtil.findNodeByHandle(user, workflow, PbPipelineUtil.landscapeHandle(sceneOid));
				BaseRecord source = (landscapeNode != null ? PbArtifactUtil.findSelected(user, landscapeNode, PbPipelineUtil.ROLE_LANDSCAPE) : null);
				BaseRecord data = (source != null ? source.get(OlioFieldNames.FIELD_PB_DATA) : null);
				if(data == null || PbHealthUtil.idOf(data) <= 0L) {
					skipped++;
					continue;
				}
				BaseRecord copy = PbArtifactUtil.persistArtifact(user, node, PbPipelineUtil.ROLE_LANDSCAPE,
					PbArtifactTypeEnumType.IMAGE, groupPath, data, null, null, null);
				/// Only the metrics the source actually carries - a present-but-null field in the patch writes NULL.
				List<String> carried = new ArrayList<>();
				carried.add(OlioFieldNames.FIELD_PB_REF_MODEL);
				carried.add(OlioFieldNames.FIELD_PB_REF_OBJECT_ID);
				for(String f : new String[] { OlioFieldNames.FIELD_PB_CONTENT_HASH, OlioFieldNames.FIELD_PB_MIME_TYPE,
						OlioFieldNames.FIELD_PB_IMAGE_WIDTH, OlioFieldNames.FIELD_PB_IMAGE_HEIGHT,
						OlioFieldNames.FIELD_PB_BYTE_LENGTH, OlioFieldNames.FIELD_PB_SEED }) {
					if(source.hasField(f) && source.get(f) != null) {
						carried.add(f);
					}
				}
				BaseRecord patch = PbGraphUtil.patchOf(copy, OlioModelNames.MODEL_PB_ARTIFACT, carried.toArray(new String[0]));
				patch.set(OlioFieldNames.FIELD_PB_REF_MODEL, OlioModelNames.MODEL_PB_ARTIFACT);
				patch.set(OlioFieldNames.FIELD_PB_REF_OBJECT_ID, source.get(FieldNames.FIELD_OBJECT_ID));
				for(String f : carried.subList(2, carried.size())) {
					patch.set(f, source.get(f));
				}
				if(IOSystem.getActiveContext().getAccessPoint().update(user, patch) == null) {
					logger.warn("Seeded artifact " + copy.get(FieldNames.FIELD_NAME) + " kept without provenance: patch refused");
				}
				seeded++;
			}
			catch(PictureBookException | FieldException | ValueException | ModelNotFoundException e) {
				logger.warn("Location node " + node.get(OlioFieldNames.FIELD_PB_HANDLE) + ": landscape of scene " + sceneOid
					+ " not seeded: " + e.getMessage());
				skipped++;
			}
		}
		return new int[] { seeded, skipped };
	}

	/** Every variant of the world's Locations group, read as the caller, keyed by parent location id. */
	private static Map<Long, List<BaseRecord>> variantsByLocation(BaseRecord user, BookContext bctx) {
		Map<Long, List<BaseRecord>> byLoc = new HashMap<>();
		BaseRecord grp = bctx.getGroup(FieldNames.FIELD_LOCATIONS);
		if(grp == null) {
			return byLoc;
		}
		Query q = QueryUtil.createQuery(OlioModelNames.MODEL_PB_LOCATION_VARIANT, FieldNames.FIELD_GROUP_ID, (long) grp.get(FieldNames.FIELD_ID));
		q.field(FieldNames.FIELD_ORGANIZATION_ID, bctx.getOrganizationId());
		q.setRequest(PbBookUtil.locationVariantRequest());
		q.setCache(false);
		BaseRecord[] recs = IOSystem.getActiveContext().getAccessPoint().list(user, q).getResults();
		if(recs == null) {
			return byLoc;
		}
		for(BaseRecord v : PbGraphUtil.restoreSchema(new ArrayList<>(List.of(recs)), OlioModelNames.MODEL_PB_LOCATION_VARIANT)) {
			long locId = PbHealthUtil.fkId(v, FieldNames.FIELD_LOCATION);
			byLoc.computeIfAbsent(Long.valueOf(locId), k -> new ArrayList<>()).add(v);
		}
		return byLoc;
	}

	private static Map<String, Object> locationDto(BaseRecord user, BaseRecord workflow, BaseRecord loc, List<BaseRecord> variants,
			List<BaseRecord> scenes) {
		Map<String, Object> m = new LinkedHashMap<>();
		String oid = loc.get(FieldNames.FIELD_OBJECT_ID);
		m.put("objectId", oid);
		m.put("name", loc.get(FieldNames.FIELD_NAME));
		m.put("description", loc.get(FieldNames.FIELD_DESCRIPTION));
		m.put("kind", enumString(loc, OlioFieldNames.FIELD_PB_KIND));
		List<String> aliases = loc.get(OlioFieldNames.FIELD_PB_ALIASES);
		m.put("aliases", (aliases != null ? new ArrayList<>(aliases) : new ArrayList<>()));
		m.put("locked", Boolean.valueOf(PbLocationUtil.isLocked(loc)));
		m.put("approvedRenderObjectId", fkObjectId(loc, OlioFieldNames.FIELD_PB_APPROVED_RENDER, null));
		m.put("poiObjectId", fkObjectId(loc, OlioFieldNames.FIELD_PB_POI, null));
		m.put("worldObjectId", fkObjectId(loc, OlioFieldNames.FIELD_PB_WORLD, null));
		long locId = PbHealthUtil.idOf(loc);
		List<Map<String, Object>> used = new ArrayList<>();
		for(BaseRecord s : scenes) {
			if(PbHealthUtil.fkId(s, FieldNames.FIELD_LOCATION) == locId) {
				Map<String, Object> u = new LinkedHashMap<>();
				u.put("sceneObjectId", s.get(FieldNames.FIELD_OBJECT_ID));
				u.put("sceneIndex", s.get(OlioFieldNames.FIELD_PB_SCENE_INDEX));
				u.put("variantObjectId", fkObjectId(s, OlioFieldNames.FIELD_PB_LOCATION_VARIANT, null));
				used.add(u);
			}
		}
		m.put("usedByScenes", used);
		m.put("node", locationNodeDto(user, workflow, PbPipelineUtil.locationHandle(oid)));
		List<Map<String, Object>> vs = new ArrayList<>();
		for(BaseRecord v : variants) {
			vs.add(variantDto(user, workflow, v, scenes));
		}
		m.put("variants", vs);
		return m;
	}

	private static Map<String, Object> variantDto(BaseRecord user, BaseRecord workflow, BaseRecord v, List<BaseRecord> scenes) {
		Map<String, Object> m = new LinkedHashMap<>();
		String oid = v.get(FieldNames.FIELD_OBJECT_ID);
		m.put("objectId", oid);
		m.put("name", v.get(FieldNames.FIELD_NAME));
		m.put("locationObjectId", fkObjectId(v, FieldNames.FIELD_LOCATION, null));
		m.put("timeOfDay", v.get(OlioFieldNames.FIELD_PB_TIME_OF_DAY));
		m.put("weather", v.get(OlioFieldNames.FIELD_PB_WEATHER));
		m.put("season", v.get(OlioFieldNames.FIELD_PB_SEASON));
		m.put("viewpoint", v.get(OlioFieldNames.FIELD_PB_VIEWPOINT));
		m.put("extra", v.get(OlioFieldNames.FIELD_PB_EXTRA));
		m.put("approvedRenderObjectId", fkObjectId(v, OlioFieldNames.FIELD_PB_APPROVED_RENDER, null));
		long vid = PbHealthUtil.idOf(v);
		List<Map<String, Object>> used = new ArrayList<>();
		for(BaseRecord s : scenes) {
			if(PbHealthUtil.fkId(s, OlioFieldNames.FIELD_PB_LOCATION_VARIANT) == vid) {
				Map<String, Object> u = new LinkedHashMap<>();
				u.put("sceneObjectId", s.get(FieldNames.FIELD_OBJECT_ID));
				u.put("sceneIndex", s.get(OlioFieldNames.FIELD_PB_SCENE_INDEX));
				used.add(u);
			}
		}
		m.put("usedByScenes", used);
		m.put("node", locationNodeDto(user, workflow, PbPipelineUtil.locationVariantHandle(oid)));
		return m;
	}

	/**
	 * This book's LOCATION node for a handle with its landscape chain, or null when none has been materialized
	 * (nothing is created here). Stored status only - no drift scan, the canvas view does that.
	 */
	private static Map<String, Object> locationNodeDto(BaseRecord user, BaseRecord workflow, String handle) {
		if(workflow == null) {
			return null;
		}
		BaseRecord node = PbPipelineUtil.findNodeByHandle(user, workflow, handle);
		if(node == null) {
			return null;
		}
		Map<String, Object> m = new LinkedHashMap<>();
		m.put("objectId", node.get(FieldNames.FIELD_OBJECT_ID));
		m.put("handle", node.get(OlioFieldNames.FIELD_PB_HANDLE));
		m.put("storedStatus", enumString(node, OlioFieldNames.FIELD_PB_NODE_STATUS));
		m.put("pinned", node.get(OlioFieldNames.FIELD_PB_PINNED));
		m.put("lastError", scrubHosts(node.get(OlioFieldNames.FIELD_PB_LAST_ERROR)));
		List<Map<String, Object>> chain = new ArrayList<>();
		for(BaseRecord a : PbArtifactUtil.listChain(user, node, PbPipelineUtil.ROLE_LANDSCAPE)) {
			Map<String, Object> am = artifactSummary(a);
			am.put("refModel", a.get(OlioFieldNames.FIELD_PB_REF_MODEL));
			am.put("refObjectId", a.get(OlioFieldNames.FIELD_PB_REF_OBJECT_ID));
			chain.add(am);
		}
		m.put("chain", chain);
		return m;
	}

	private static Map<String, Object> proposalDto(BaseRecord p) {
		Map<String, Object> m = new LinkedHashMap<>();
		m.put("objectId", p.get(FieldNames.FIELD_OBJECT_ID));
		m.put("name", p.get(FieldNames.FIELD_NAME));
		m.put("proposedName", p.get(OlioFieldNames.FIELD_PB_PROPOSED_NAME));
		m.put("description", p.get(FieldNames.FIELD_DESCRIPTION));
		m.put("kind", enumString(p, OlioFieldNames.FIELD_PB_KIND));
		List<String> aliases = p.get(OlioFieldNames.FIELD_PB_ALIASES);
		m.put("aliases", (aliases != null ? new ArrayList<>(aliases) : new ArrayList<>()));
		List<String> sceneIds = p.get(OlioFieldNames.FIELD_PB_SCENE_OBJECT_IDS);
		m.put("sceneObjectIds", (sceneIds != null ? new ArrayList<>(sceneIds) : new ArrayList<>()));
		m.put("sameAs", p.get(OlioFieldNames.FIELD_PB_SAME_AS));
		m.put("proposalStatus", PbLocationUtil.statusOf(p).name());
		m.put("locationObjectId", fkObjectId(p, FieldNames.FIELD_LOCATION, null));
		m.put("reason", p.get(OlioFieldNames.FIELD_PB_REASON));
		m.put("passRun", p.get(OlioFieldNames.FIELD_PB_PASS_RUN));
		return m;
	}

	public static Map<String, Object> locationPassDto(PbLocationUtil.LocationPassResult r) {
		Map<String, Object> m = new LinkedHashMap<>();
		if(r == null) {
			return m;
		}
		m.put("passRun", r.passRun);
		m.put("scenesConsidered", Integer.valueOf(r.scenesConsidered));
		m.put("scenesSkipped", Integer.valueOf(r.scenesSkipped));
		m.put("chunks", Integer.valueOf(r.chunks));
		m.put("chunksParsed", Integer.valueOf(r.chunksParsed));
		m.put("folded", Integer.valueOf(r.folded));
		m.put("proposed", Integer.valueOf(r.proposed));
		m.put("updated", Integer.valueOf(r.updated));
		m.put("settled", Integer.valueOf(r.settled));
		m.put("retired", Integer.valueOf(r.retired));
		m.put("hardFailure", Boolean.valueOf(r.hardFailure));
		m.put("cancelled", Boolean.valueOf(r.cancelled));
		m.put("warnings", stripRaw(r.warnings));
		List<Map<String, Object>> dtos = new ArrayList<>();
		for(BaseRecord p : r.proposals) {
			dtos.add(proposalDto(p));
		}
		m.put("proposals", dtos);
		return m;
	}

	/** What an owner-visible result says when a non-curated exception is the cause; the detail is in the server log. */
	public static final String INTERNAL_ERROR_MESSAGE = "internal error; the server log has the detail";

	/**
	 * Error text for the wire. Only {@link PictureBookException} and the executor's cancel marker carry text written
	 * for the owner; any other exception (a client library, a driver, a bare runtime failure) is replaced by
	 * {@link #INTERNAL_ERROR_MESSAGE} so an upstream URL, host name or credential fragment in its message never
	 * reaches the job result. The caller logs the real exception.
	 */
	public static String curatedMessage(RuntimeException e) {
		if(e instanceof PictureBookException || e instanceof PbNodeExecutor.PbStageCancelledException) {
			String m = e.getMessage();
			return (m != null && !m.isBlank() ? m : e.getClass().getSimpleName());
		}
		return INTERNAL_ERROR_MESSAGE;
	}

	/** What a {@code scheme://host[:port]} in a node's error text is replaced with on the wire. */
	public static final String SD_SERVER_MARKER = "<sd-server>";

	/// scheme "://" authority - the authority (userinfo, host, port) ends at the path, query, fragment,
	/// whitespace, a quote or a bracket; the path is kept, it names an API route, not a host.
	private static final Pattern URL_AUTHORITY = Pattern.compile("(?i)[a-z][a-z0-9+.-]*://[^\\s/?#\"'<>()\\[\\]]+");

	/**
	 * A node's {@code lastError} for a Reader's DTO (§6.C 237 l): every {@code scheme://host[:port]} in the
	 * text - with any port and any userinfo - becomes {@link #SD_SERVER_MARKER}; the rest of the message, a
	 * URL path after the authority, and a message carrying no URL are returned unchanged (null stays null).
	 * A failed render's message can quote the SD server it could not reach, and the three node DTOs
	 * ({@code nodeSummary}, {@code locationNodeDto}, {@code coverEntryDto}) all copy the stored field; this
	 * is the one scrub they share. The stored field itself is never rewritten.
	 */
	public static String scrubHosts(String text) {
		if(text == null || text.isEmpty() || text.indexOf("://") < 0) {
			return text;
		}
		return URL_AUTHORITY.matcher(text).replaceAll(Matcher.quoteReplacement(SD_SERVER_MARKER));
	}

	/**
	 * Warnings for the wire: an extraction-failure entry ({@code {context, error, rawResponse, failedAt}} JSON
	 * from {@code PictureBookUtil.recordFailedExtraction}) loses its {@code rawResponse} - the whole LLM reply,
	 * which can be kilobytes of the source text - and keeps its length. Plain-text warnings pass through.
	 */
	public static List<String> stripRaw(List<String> warnings) {
		List<String> out = new ArrayList<>();
		if(warnings == null) {
			return out;
		}
		for(String w : warnings) {
			if(w == null) {
				continue;
			}
			String t = w.trim();
			if(t.startsWith("{") && t.contains("rawResponse")) {
				try {
					Map<String, Object> m = JSONUtil.getMap(t.getBytes(StandardCharsets.UTF_8), String.class, Object.class);
					if(m != null && m.containsKey("rawResponse")) {
						Object raw = m.remove("rawResponse");
						m.put("rawResponseLength", Integer.valueOf(raw != null ? raw.toString().length() : 0));
						out.add(JSONUtil.exportObject(m));
						continue;
					}
				}
				catch(Exception e) {
					/// Not JSON after all - pass the text through as it is.
				}
			}
			out.add(w);
		}
		return out;
	}

	// ─────────────────────────────── wardrobe (V3 §6, §6.1, §6.2; P4-5) ───────────────────────────────

	/**
	 * A character's wardrobe as the caller reads it (V3 §6): every apparel of the character's store with its
	 * wearables and reference gallery, which one is the default ({@code inuse}), and the legacy {@code sceneIndex}
	 * tag when one is still carried. The character must belong to the book (404 otherwise).
	 */
	public static Map<String, Object> listWardrobe(BaseRecord user, String bookObjectId, String characterObjectId) {
		BaseRecord book = requireBook(user, bookObjectId);
		PbWardrobeUtil.Wardrobe w = PbWardrobeUtil.listWardrobe(user, book, characterObjectId);
		Map<String, Object> out = new LinkedHashMap<>();
		out.put("bookObjectId", book.get(FieldNames.FIELD_OBJECT_ID));
		out.put("characterObjectId", w.character.get(FieldNames.FIELD_OBJECT_ID));
		out.put("characterName", w.character.get(FieldNames.FIELD_NAME));
		out.put("storeObjectId", (w.store != null ? w.store.get(FieldNames.FIELD_OBJECT_ID) : null));
		out.put("defaultApparelObjectId", (w.defaultEntry != null ? w.defaultEntry.apparel.get(FieldNames.FIELD_OBJECT_ID) : null));
		List<Map<String, Object>> entries = new ArrayList<>();
		for(PbWardrobeUtil.WardrobeEntry e : w.entries) {
			entries.add(wardrobeEntryDto(e));
		}
		out.put("entries", entries);
		out.put("entryCount", Integer.valueOf(entries.size()));
		out.put("warnings", new ArrayList<>(w.warnings));
		return out;
	}

	/**
	 * Add an alternate outfit to a character's wardrobe from a free-text description (V3 §6.1 user-created
	 * alternate): the LLM picks catalog items, the apparel generator builds the apparel as the olio principal with
	 * {@code inuse = false}, and the store membership is written as the caller. A description already in the
	 * wardrobe is reused ({@code reused:true}), not duplicated.
	 *
	 * @param dataPath the deployment's {@code datagen.path}; the book's world is opened with it (409 without one)
	 * @throws PictureBookException 400 blank description; 403 no update grant; 404 character; 409 wardrobe full or
	 *                              no world context; 502 the LLM produced nothing usable
	 */
	public static Map<String, Object> createAlternate(BaseRecord user, String bookObjectId, String characterObjectId, String description,
			String chatConfigName, String dataPath) {
		BaseRecord book = requireBook(user, bookObjectId);
		requireBookUpdate(user, book, "modify the wardrobe");
		requireLlmServiceByName(user, chatConfigName);
		PbWardrobeUtil.CreateResult r = PbWardrobeUtil.createAlternate(user, book, characterObjectId, description, chatConfigName, dataPath);
		Map<String, Object> out = new LinkedHashMap<>();
		out.put("bookObjectId", book.get(FieldNames.FIELD_OBJECT_ID));
		out.put("characterObjectId", characterObjectId);
		out.put("apparelObjectId", (r.apparel != null ? r.apparel.get(FieldNames.FIELD_OBJECT_ID) : null));
		out.put("name", (r.apparel != null ? r.apparel.get(FieldNames.FIELD_NAME) : null));
		out.put("description", r.description);
		out.put("reused", Boolean.valueOf(r.reused));
		out.put("items", new ArrayList<>(r.items));
		out.put("unmatched", new ArrayList<>(r.unmatched));
		out.put("wearables", Integer.valueOf(r.wearables));
		out.put("colorsResolved", Integer.valueOf(r.colorsResolved));
		out.put("elapsedMs", Long.valueOf(r.elapsedMs));
		return out;
	}

	/**
	 * Make one wardrobe entry the character's default (V3 §6.1): {@code inuse} moves to it as the caller, and only
	 * the scenes whose outfit for this character resolved to the default - not pinned, not carried from a pin -
	 * are marked stale. Rendering never changes the default.
	 */
	public static Map<String, Object> setDefaultApparel(BaseRecord user, String bookObjectId, String characterObjectId, String apparelObjectId) {
		BaseRecord book = requireBook(user, bookObjectId);
		requireBookUpdate(user, book, "modify the wardrobe");
		PbWardrobeUtil.SetDefaultResult r = PbWardrobeUtil.setDefault(user, book, characterObjectId, apparelObjectId);
		Map<String, Object> out = new LinkedHashMap<>();
		out.put("bookObjectId", book.get(FieldNames.FIELD_OBJECT_ID));
		out.put("characterObjectId", characterObjectId);
		out.put("apparelObjectId", (r.apparel != null ? r.apparel.get(FieldNames.FIELD_OBJECT_ID) : null));
		List<String> prev = new ArrayList<>();
		for(BaseRecord p : r.previous) {
			prev.add(p.get(FieldNames.FIELD_OBJECT_ID));
		}
		out.put("previousApparelObjectIds", prev);
		out.put("changed", Boolean.valueOf(r.changed));
		out.put("scenesScanned", Integer.valueOf(r.scenesScanned));
		out.put("staled", Integer.valueOf(r.staled));
		out.put("warnings", new ArrayList<>(r.warnings));
		return out;
	}

	/**
	 * Queue the reference-image job for one wardrobe entry (V3 §6.2, 182 (12)): the apparel's wearables are
	 * rendered on a mannequin by the book's effective style at the PORTRAIT task and linked into
	 * {@code apparel.gallery}. The character and the apparel are checked against the book <b>before</b> the
	 * job is claimed, so a wrong id answers 404/400 here rather than as a failed job. One live job per apparel
	 * (409 while it runs); the result is the job's.
	 *
	 * @return {@link PbComposeJobUtil#submitApparelReference}'s map ({@code jobId}, {@code jobStatus}, {@code reused})
	 * @throws PictureBookException 403 no update grant; 404 character / apparel; 400 apparel of another character;
	 *                              409 a live job; 500 no SD backend
	 */
	public static Map<String, Object> requestApparelReference(BaseRecord user, String bookObjectId, String characterObjectId,
			String apparelObjectId, String sdApiType, String sdServer) {
		BaseRecord book = requireBook(user, bookObjectId);
		requireBookUpdate(user, book, "render a wardrobe reference");
		BaseRecord cp = PbWardrobeUtil.requireCharacterOfBook(user, book, characterObjectId);
		BaseRecord apparel = PbWardrobeUtil.requireApparelOfCharacter(user, cp, apparelObjectId);
		SDUtil sdu;
		try {
			sdu = PbNodeExecutor.toSdUtil(sdApiType, sdServer);
		}
		catch(IllegalArgumentException e) {
			logger.error("SD server API type '" + sdApiType + "' is not recognised");
			throw new PictureBookException(500, "SD server API type is not recognised");
		}
		if(sdu == null) {
			throw new PictureBookException(500, "SD server not configured; a wardrobe reference is rendered by the SD backend");
		}
		requireService(ServerConfigUtil.SERVER_SD);
		return PbComposeJobUtil.submitApparelReference(user, book, cp.get(FieldNames.FIELD_OBJECT_ID), apparel.get(FieldNames.FIELD_OBJECT_ID), sdu, sdServer);
	}

	/**
	 * Pin ({@code apparelObjectId}) or unpin (null / blank) a scene actor's outfit (V3 §6.1): the apparel must be in
	 * the actor's character's wardrobe (400 otherwise); the scene and every later scene that carried from it are
	 * marked stale. A pin does not mark the composition user-edited and survives a recompose.
	 */
	public static Map<String, Object> pinActorApparel(BaseRecord user, String bookObjectId, String compositionObjectId, String actorObjectId,
			String apparelObjectId) {
		BaseRecord book = requireBook(user, bookObjectId);
		requireBookUpdate(user, book, "pin an outfit");
		if(compositionObjectId == null || compositionObjectId.isBlank()) {
			throw new PictureBookException(400, "A composition objectId is required");
		}
		if(actorObjectId == null || actorObjectId.isBlank()) {
			throw new PictureBookException(400, "An actor objectId is required");
		}
		String target = (apparelObjectId != null && !apparelObjectId.isBlank() ? apparelObjectId.trim() : null);
		PbWardrobeUtil.PinResult r = PbWardrobeUtil.pinActorApparel(user, book, compositionObjectId.trim(), actorObjectId.trim(), target);
		Map<String, Object> out = new LinkedHashMap<>();
		out.put("bookObjectId", book.get(FieldNames.FIELD_OBJECT_ID));
		out.put("compositionObjectId", compositionObjectId.trim());
		out.put("actorObjectId", (r.actor != null ? r.actor.get(FieldNames.FIELD_OBJECT_ID) : actorObjectId.trim()));
		out.put("apparelObjectId", (r.apparel != null ? r.apparel.get(FieldNames.FIELD_OBJECT_ID) : null));
		out.put("pinned", Boolean.valueOf(r.pinned));
		out.put("staled", Integer.valueOf(r.staled));
		out.put("affectedSceneIndexes", new ArrayList<>(r.affectedSceneIndexes));
		return out;
	}

	/**
	 * The resolved outfit of every actor of one composition (V3 §6.1 carry-forward, read-only): pinned, carried
	 * from an earlier scene's pin, the character's default, or none - with the label the board shows
	 * ({@code (pinned)}, {@code (from scene N)}, {@code (default)}, {@code (none)}). The composition must belong
	 * to the book (404 otherwise).
	 */
	public static Map<String, Object> compositionOutfits(BaseRecord user, String bookObjectId, String compositionObjectId) {
		BaseRecord book = requireBook(user, bookObjectId);
		BaseRecord comp = requireCompositionOfBook(user, book, compositionObjectId);
		Map<String, Object> out = new LinkedHashMap<>();
		out.put("bookObjectId", book.get(FieldNames.FIELD_OBJECT_ID));
		out.put("compositionObjectId", comp.get(FieldNames.FIELD_OBJECT_ID));
		BaseRecord scene = comp.get(OlioFieldNames.FIELD_PB_SCENE);
		out.put("sceneObjectId", (scene != null ? scene.get(FieldNames.FIELD_OBJECT_ID) : null));
		List<Map<String, Object>> actors = new ArrayList<>();
		for(PbWardrobeUtil.ResolvedOutfit ro : PbWardrobeUtil.resolveOutfits(user, book, comp)) {
			actors.add(resolvedOutfitDto(ro));
		}
		out.put("actors", actors);
		return out;
	}

	/**
	 * Turn the legacy {@code sceneIndex} apparel tags of the book's characters into pins on the matching scene
	 * actors (V3 §6.1 migration, P4-5; the compose job's first-open migration calls the same utility). Idempotent;
	 * an existing pin is never overwritten; the tag attribute is kept.
	 */
	public static Map<String, Object> migrateSceneTags(BaseRecord user, String bookObjectId) {
		BaseRecord book = requireBook(user, bookObjectId);
		requireBookUpdate(user, book, "migrate wardrobe tags");
		PbWardrobeUtil.MigrationResult r = PbWardrobeUtil.migrateSceneTags(user, book);
		Map<String, Object> out = new LinkedHashMap<>();
		out.put("bookObjectId", book.get(FieldNames.FIELD_OBJECT_ID));
		out.put("scanned", Integer.valueOf(r.scanned));
		out.put("pinned", Integer.valueOf(r.pinned));
		out.put("skippedPinned", Integer.valueOf(r.skippedPinned));
		out.put("skippedNoActor", Integer.valueOf(r.skippedNoActor));
		out.put("skippedNoScene", Integer.valueOf(r.skippedNoScene));
		out.put("skippedNoComposition", Integer.valueOf(r.skippedNoComposition));
		out.put("ambiguous", Integer.valueOf(r.ambiguous));
		out.put("warnings", new ArrayList<>(r.warnings));
		return out;
	}

	/**
	 * Promote a scene element to an {@code olio.item} held by the scene's location (V3 §7.2 rule 4, P4-6):
	 * the item is written as the olio principal after the book authorization, enrolled in the location's POI
	 * store as the caller, and the element is linked to it. Idempotent for an already-promoted element. The
	 * composition must belong to the book and the element to the composition (404 otherwise); a composition
	 * with no location or no POI store is a 409 and writes nothing.
	 */
	public static Map<String, Object> promoteElement(BaseRecord user, String bookObjectId, String compositionObjectId, String elementObjectId) {
		BaseRecord book = requireBook(user, bookObjectId);
		requireBookUpdate(user, book, "promote an element");
		if(compositionObjectId == null || compositionObjectId.isBlank()) {
			throw new PictureBookException(400, "A composition objectId is required");
		}
		if(elementObjectId == null || elementObjectId.isBlank()) {
			throw new PictureBookException(400, "An element objectId is required");
		}
		PbComposeUtil.PromoteResult r = PbComposeUtil.promoteElement(user, book, compositionObjectId.trim(), elementObjectId.trim());
		Map<String, Object> out = new LinkedHashMap<>();
		out.put("bookObjectId", book.get(FieldNames.FIELD_OBJECT_ID));
		out.put("compositionObjectId", compositionObjectId.trim());
		out.put("elementObjectId", (r.element != null ? r.element.get(FieldNames.FIELD_OBJECT_ID) : elementObjectId.trim()));
		out.put("promoted", Boolean.valueOf(r.promoted));
		out.put("created", Boolean.valueOf(r.created));
		out.put("reused", Boolean.valueOf(r.reused));
		out.put("itemObjectId", (r.item != null ? r.item.get(FieldNames.FIELD_OBJECT_ID) : null));
		out.put("itemName", (r.item != null ? r.item.get(FieldNames.FIELD_NAME) : null));
		out.put("elementText", r.elementText);
		out.put("staled", Integer.valueOf(r.staled));
		out.put("warnings", new ArrayList<>(r.warnings));
		return out;
	}

	// ─────────────────────────────── composition board (V3 §8, §24, §27; P4-8) ───────────────────────────────

	/**
	 * The scene's composition and its rows for the board: the SCENE composition of a PictureBook scene, the
	 * CHAPBOOK_PAGE composition of a ChapBook page. A read needs only the book; rows are listed within the
	 * book's group (189 d). {@code locationObjectId}/{@code variantObjectId} are the SCENE's pointers - the
	 * composition's own FK is not patchable here and the scene's is what the plan resolves.
	 *
	 * @throws PictureBookException 404 when the scene has no composition yet
	 */
	public static Map<String, Object> getSceneComposition(BaseRecord user, String bookObjectId, String sceneObjectId) {
		BaseRecord book = requireBook(user, bookObjectId);
		BaseRecord scene = requireSceneOfBook(user, book, sceneObjectId);
		BaseRecord comp = findCompositionOfScene(user, book, scene);
		Map<String, Object> out = new LinkedHashMap<>();
		out.put("bookObjectId", book.get(FieldNames.FIELD_OBJECT_ID));
		out.put("sceneObjectId", scene.get(FieldNames.FIELD_OBJECT_ID));
		out.put("compositionObjectId", comp.get(FieldNames.FIELD_OBJECT_ID));
		out.put("composition", boardCompositionDto(comp, scene));
		List<Map<String, Object>> actors = new ArrayList<>();
		for(BaseRecord a : PbComposeUtil.listActors(user, comp)) {
			actors.add(actorDto(a));
		}
		out.put("actors", actors);
		List<Map<String, Object>> elements = new ArrayList<>();
		for(BaseRecord e : PbComposeUtil.listElements(user, comp)) {
			elements.add(elementDto(e));
		}
		out.put("elements", elements);
		return out;
	}

	/**
	 * Row-level edit of the scene's composition fields (settingText, action, mood, shotType, viewpoint,
	 * cameraText, props, configOverride, promptOverride, promptLocked, focalActorObjectId). Writes land on a
	 * RUNNING node too; the result says whether the node went STALE.
	 * <p>
	 * <b>The composition is the authority; the scene is its mirror (V3 §24, P4-10).</b> After the composition
	 * patch, the mirrored scene fields are brought in step through {@link PbBookUtil#mirrorCompositionOntoScene}:
	 * a {@code configOverride} in the body mirrors onto {@code scene.configOverride} for either purpose; a
	 * {@code promptOverride} / {@code promptLocked} in the body mirrors onto {@code scene.sdPrompt} /
	 * {@code scene.promptLocked} for a CHAPBOOK_PAGE composition only - a SCENE composition's
	 * {@code promptOverride} is a board-level direction the planner feeds the STORY prompt node, never the
	 * scene text. The response carries {@code sceneMirrored}: {@code true} when the scene matches the
	 * composition on return (mirrored, already equal, or nothing in the body is mirrored), {@code false} when
	 * a mirror write was refused - in which case {@code sceneMirrorError} names it and the composition still
	 * carries the value every engine reader consults first. A refused mirror is never a failure of the edit.
	 */
	public static Map<String, Object> patchSceneComposition(BaseRecord user, String bookObjectId, String sceneObjectId, Map<String, Object> body) {
		BaseRecord book = requireBook(user, bookObjectId);
		requireBookUpdate(user, book, "edit the composition");
		BaseRecord scene = requireSceneOfBook(user, book, sceneObjectId);
		BaseRecord comp = findCompositionOfScene(user, book, scene);
		PbComposeUtil.patchCompositionFields(user, comp, body);
		boolean mirrorConfig = (body != null && body.containsKey(OlioFieldNames.FIELD_PB_CONFIG_OVERRIDE));
		boolean mirrorPrompt = (body != null && PbNodeExecutor.isChapBook(book)
			&& (body.containsKey(OlioFieldNames.FIELD_PB_PROMPT_OVERRIDE) || body.containsKey(OlioFieldNames.FIELD_PB_PROMPT_LOCKED)));
		boolean sceneMirrored = true;
		String sceneMirrorError = null;
		if(mirrorConfig && !PbBookUtil.mirrorCompositionOntoScene(user, scene, comp, false, true)) {
			sceneMirrored = false;
			sceneMirrorError = "scene configOverride could not be mirrored from the composition";
		}
		if(mirrorPrompt && !PbBookUtil.mirrorCompositionOntoScene(user, scene, comp, true, false)) {
			sceneMirrored = false;
			sceneMirrorError = (sceneMirrorError == null ? "" : sceneMirrorError + "; ") + "scene sdPrompt/promptLocked could not be mirrored from the composition";
		}
		if(sceneMirrorError != null) {
			logger.error("Partial composition edit on scene " + sceneObjectId + ": " + sceneMirrorError);
		}
		PbComposeUtil.EditResult r = PbComposeUtil.touchEdited(user, comp, scene);
		Map<String, Object> out = editResultDto(book, scene, comp, r);
		out.put("updated", Boolean.TRUE);
		out.put("sceneMirrored", Boolean.valueOf(sceneMirrored));
		if(sceneMirrorError != null) {
			out.put("sceneMirrorError", sceneMirrorError);
		}
		return out;
	}

	/** Add an actor row to a composition of the book; 409 on a ChapBook page (G-35). */
	public static Map<String, Object> addActor(BaseRecord user, String bookObjectId, String compositionObjectId, Map<String, Object> body) {
		BaseRecord book = requireBook(user, bookObjectId);
		requireBookUpdate(user, book, "edit the composition");
		BaseRecord comp = requireCompositionOfBook(user, book, compositionObjectId);
		BaseRecord scene = sceneOfComposition(user, comp);
		BaseRecord actor = PbComposeUtil.createActorRow(user, book, comp, body);
		PbComposeUtil.EditResult r = PbComposeUtil.touchEdited(user, comp, scene);
		Map<String, Object> out = editResultDto(book, scene, comp, r);
		out.put("actorObjectId", actor.get(FieldNames.FIELD_OBJECT_ID));
		out.put("actor", actorDto(actor));
		out.put("created", Boolean.TRUE);
		return out;
	}

	public static Map<String, Object> patchActor(BaseRecord user, String bookObjectId, String compositionObjectId, String actorObjectId, Map<String, Object> body) {
		BaseRecord book = requireBook(user, bookObjectId);
		requireBookUpdate(user, book, "edit the composition");
		BaseRecord comp = requireCompositionOfBook(user, book, compositionObjectId);
		BaseRecord actor = requireActorOfComposition(user, comp, actorObjectId);
		BaseRecord scene = sceneOfComposition(user, comp);
		PbComposeUtil.patchActorRow(user, actor, body);
		PbComposeUtil.EditResult r = PbComposeUtil.touchEdited(user, comp, scene);
		Map<String, Object> out = editResultDto(book, scene, comp, r);
		out.put("actorObjectId", actor.get(FieldNames.FIELD_OBJECT_ID));
		out.put("actor", actorDto(actor));
		out.put("updated", Boolean.TRUE);
		return out;
	}

	/** Remove an actor row; a focal actor is un-set from the composition first ({@code focalActorCleared}). */
	public static Map<String, Object> deleteActor(BaseRecord user, String bookObjectId, String compositionObjectId, String actorObjectId) {
		BaseRecord book = requireBook(user, bookObjectId);
		requireBookUpdate(user, book, "edit the composition");
		BaseRecord comp = requireCompositionOfBook(user, book, compositionObjectId);
		BaseRecord actor = requireActorOfComposition(user, comp, actorObjectId);
		BaseRecord scene = sceneOfComposition(user, comp);
		boolean cleared = PbComposeUtil.deleteActorRow(user, comp, actor);
		PbComposeUtil.EditResult r = PbComposeUtil.touchEdited(user, comp, scene);
		Map<String, Object> out = editResultDto(book, scene, comp, r);
		out.put("actorObjectId", actor.get(FieldNames.FIELD_OBJECT_ID));
		out.put("deleted", Boolean.TRUE);
		out.put("focalActorCleared", Boolean.valueOf(cleared));
		return out;
	}

	public static Map<String, Object> addElement(BaseRecord user, String bookObjectId, String compositionObjectId, Map<String, Object> body) {
		BaseRecord book = requireBook(user, bookObjectId);
		requireBookUpdate(user, book, "edit the composition");
		BaseRecord comp = requireCompositionOfBook(user, book, compositionObjectId);
		BaseRecord scene = sceneOfComposition(user, comp);
		BaseRecord element = PbComposeUtil.createElementRow(user, comp, body);
		PbComposeUtil.EditResult r = PbComposeUtil.touchEdited(user, comp, scene);
		Map<String, Object> out = editResultDto(book, scene, comp, r);
		out.put("elementObjectId", element.get(FieldNames.FIELD_OBJECT_ID));
		out.put("element", elementDto(element));
		out.put("created", Boolean.TRUE);
		return out;
	}

	public static Map<String, Object> patchElement(BaseRecord user, String bookObjectId, String compositionObjectId, String elementObjectId, Map<String, Object> body) {
		BaseRecord book = requireBook(user, bookObjectId);
		requireBookUpdate(user, book, "edit the composition");
		BaseRecord comp = requireCompositionOfBook(user, book, compositionObjectId);
		BaseRecord element = requireElementOfComposition(user, comp, elementObjectId);
		BaseRecord scene = sceneOfComposition(user, comp);
		PbComposeUtil.patchElementRow(user, element, body);
		PbComposeUtil.EditResult r = PbComposeUtil.touchEdited(user, comp, scene);
		Map<String, Object> out = editResultDto(book, scene, comp, r);
		out.put("elementObjectId", element.get(FieldNames.FIELD_OBJECT_ID));
		out.put("element", elementDto(element));
		out.put("updated", Boolean.TRUE);
		return out;
	}

	public static Map<String, Object> deleteElement(BaseRecord user, String bookObjectId, String compositionObjectId, String elementObjectId) {
		BaseRecord book = requireBook(user, bookObjectId);
		requireBookUpdate(user, book, "edit the composition");
		BaseRecord comp = requireCompositionOfBook(user, book, compositionObjectId);
		BaseRecord element = requireElementOfComposition(user, comp, elementObjectId);
		BaseRecord scene = sceneOfComposition(user, comp);
		PbComposeUtil.deleteElementRow(user, element);
		PbComposeUtil.EditResult r = PbComposeUtil.touchEdited(user, comp, scene);
		Map<String, Object> out = editResultDto(book, scene, comp, r);
		out.put("elementObjectId", element.get(FieldNames.FIELD_OBJECT_ID));
		out.put("deleted", Boolean.TRUE);
		return out;
	}

	/// The composition the board edits: CHAPBOOK_PAGE for a ChapBook page, SCENE otherwise; 404 when absent.
	private static BaseRecord findCompositionOfScene(BaseRecord user, BaseRecord book, BaseRecord scene) {
		boolean page = PbNodeExecutor.isChapBook(book);
		PbCompositionPurposeEnumType purpose = (page ? PbCompositionPurposeEnumType.CHAPBOOK_PAGE : PbCompositionPurposeEnumType.SCENE);
		Object gid = book.get(FieldNames.FIELD_GROUP_ID);
		long groupId = (gid instanceof Number ? ((Number) gid).longValue() : 0L);
		BaseRecord comp = (groupId > 0L ? PbComposeUtil.findSceneComposition(user, scene, groupId, orgOf(user), purpose) : null);
		if(comp == null) {
			String oid = scene.get(FieldNames.FIELD_OBJECT_ID);
			throw new PictureBookException(404, page
				? "Page " + oid + " has no composition; set its prompt first"
				: "Scene " + oid + " has no composition; compose it first");
		}
		return comp;
	}

	/// The composition's scene re-read as the caller, or null for a composition without one (no node to stale).
	private static BaseRecord sceneOfComposition(BaseRecord user, BaseRecord comp) {
		String sceneOid = fkObjectId(comp, OlioFieldNames.FIELD_PB_SCENE, null);
		return (sceneOid != null ? PbBookUtil.readScene(user, sceneOid, orgOf(user)) : null);
	}

	/** An actor row readable by {@code user} that belongs to {@code comp}; 404 otherwise. */
	private static BaseRecord requireActorOfComposition(BaseRecord user, BaseRecord comp, String actorObjectId) {
		if(actorObjectId == null || actorObjectId.isBlank()) {
			throw new PictureBookException(400, "An actor objectId is required");
		}
		BaseRecord actor = PbComposeUtil.readActor(user, actorObjectId.trim(), orgOf(user));
		if(actor == null || PbHealthUtil.fkId(actor, OlioFieldNames.FIELD_PB_COMPOSITION) != PbHealthUtil.idOf(comp)) {
			throw new PictureBookException(404, "Actor " + actorObjectId + " not found in this composition");
		}
		return actor;
	}

	/** An element row readable by {@code user} that belongs to {@code comp}; 404 otherwise. */
	private static BaseRecord requireElementOfComposition(BaseRecord user, BaseRecord comp, String elementObjectId) {
		if(elementObjectId == null || elementObjectId.isBlank()) {
			throw new PictureBookException(400, "An element objectId is required");
		}
		BaseRecord element = PbComposeUtil.readElement(user, elementObjectId.trim(), orgOf(user));
		if(element == null || PbHealthUtil.fkId(element, OlioFieldNames.FIELD_PB_COMPOSITION) != PbHealthUtil.idOf(comp)) {
			throw new PictureBookException(404, "Element " + elementObjectId + " not found in this composition");
		}
		return element;
	}

	private static Map<String, Object> editResultDto(BaseRecord book, BaseRecord scene, BaseRecord comp, PbComposeUtil.EditResult r) {
		Map<String, Object> out = new LinkedHashMap<>();
		out.put("bookObjectId", book.get(FieldNames.FIELD_OBJECT_ID));
		out.put("sceneObjectId", (scene != null ? scene.get(FieldNames.FIELD_OBJECT_ID) : null));
		out.put("compositionObjectId", comp.get(FieldNames.FIELD_OBJECT_ID));
		out.put("revision", Integer.valueOf(r.revision));
		out.put("nodeStale", Boolean.valueOf(r.nodeStale));
		out.put("nodeStatus", r.nodeStatus);
		return out;
	}

	/// The compose-result composition DTO plus the editable text/config fields, with the SCENE's location pointers.
	/// A cover-type composition (V3 §40, P9-3) has no scene: its location pointers are the composition's own, and
	/// it carries the cover-only fields {@code titleSafeBand} (§40.3) and {@code seriesObjectId} (SERIES_ART).
	private static Map<String, Object> boardCompositionDto(BaseRecord c, BaseRecord scene) {
		Map<String, Object> m = compositionDto(c);
		m.put("props", c.get(OlioFieldNames.FIELD_PB_PROPS));
		m.put("promptOverride", c.get(OlioFieldNames.FIELD_PB_PROMPT_OVERRIDE));
		m.put("configOverride", c.get(OlioFieldNames.FIELD_PB_CONFIG_OVERRIDE));
		m.put("locationObjectId", fkObjectId((scene != null ? scene : c), FieldNames.FIELD_LOCATION, null));
		m.put("variantObjectId", (scene != null ? fkObjectId(scene, OlioFieldNames.FIELD_PB_LOCATION_VARIANT, null) : null));
		m.remove("locationVariant");
		m.put("titleSafeBand", (c.hasField(OlioFieldNames.FIELD_PB_TITLE_SAFE_BAND) ? enumString(c, OlioFieldNames.FIELD_PB_TITLE_SAFE_BAND) : null));
		m.put("seriesObjectId", (c.hasField(OlioFieldNames.FIELD_PB_SERIES) ? fkObjectId(c, OlioFieldNames.FIELD_PB_SERIES, null) : null));
		return m;
	}

	/** A composition readable by {@code user} that belongs to {@code book}; 404 otherwise. */
	private static BaseRecord requireCompositionOfBook(BaseRecord user, BaseRecord book, String compositionObjectId) {
		if(compositionObjectId == null || compositionObjectId.isBlank()) {
			throw new PictureBookException(400, "A composition objectId is required");
		}
		BaseRecord comp = PbComposeUtil.readComposition(user, compositionObjectId.trim(), PbGraphUtil.orgId(book));
		BaseRecord compBook = (comp != null ? comp.get(OlioFieldNames.FIELD_PB_BOOK) : null);
		Long compBookId = (compBook != null ? compBook.get(FieldNames.FIELD_ID) : null);
		Long bookId = book.get(FieldNames.FIELD_ID);
		if(comp == null || compBookId == null || !compBookId.equals(bookId)) {
			throw new PictureBookException(404, "Composition " + compositionObjectId + " not found in this book");
		}
		return comp;
	}

	private static Map<String, Object> wardrobeEntryDto(PbWardrobeUtil.WardrobeEntry e) {
		Map<String, Object> m = new LinkedHashMap<>();
		m.put("objectId", e.apparel.get(FieldNames.FIELD_OBJECT_ID));
		m.put("name", e.apparel.get(FieldNames.FIELD_NAME));
		m.put("description", e.apparel.get(FieldNames.FIELD_DESCRIPTION));
		m.put("isDefault", Boolean.valueOf(e.isDefault));
		m.put("sceneIndex", e.sceneIndex);
		List<Map<String, Object>> wears = new ArrayList<>();
		for(BaseRecord w : e.wearables) {
			Map<String, Object> wm = new LinkedHashMap<>();
			wm.put("objectId", (w.hasField(FieldNames.FIELD_OBJECT_ID) ? w.get(FieldNames.FIELD_OBJECT_ID) : null));
			wm.put("name", (w.hasField(FieldNames.FIELD_NAME) ? w.get(FieldNames.FIELD_NAME) : null));
			wm.put("level", (w.hasField(OlioFieldNames.FIELD_LEVEL) ? enumString(w, OlioFieldNames.FIELD_LEVEL) : null));
			wm.put("fabric", (w.hasField(OlioFieldNames.FIELD_FABRIC) ? w.get(OlioFieldNames.FIELD_FABRIC) : null));
			wears.add(wm);
		}
		m.put("wearables", wears);
		List<Map<String, Object>> gallery = new ArrayList<>();
		for(BaseRecord g : e.gallery) {
			Map<String, Object> gm = new LinkedHashMap<>();
			gm.put("objectId", g.get(FieldNames.FIELD_OBJECT_ID));
			gm.put("name", g.get(FieldNames.FIELD_NAME));
			gallery.add(gm);
		}
		m.put("gallery", gallery);
		m.put("referenceObjectId", (gallery.isEmpty() ? null : gallery.get(gallery.size() - 1).get("objectId")));
		return m;
	}

	private static Map<String, Object> resolvedOutfitDto(PbWardrobeUtil.ResolvedOutfit ro) {
		Map<String, Object> m = new LinkedHashMap<>();
		m.put("actorObjectId", (ro.actor != null ? ro.actor.get(FieldNames.FIELD_OBJECT_ID) : null));
		m.put("actorName", (ro.actor != null ? ro.actor.get(FieldNames.FIELD_NAME) : null));
		m.put("characterObjectId", (ro.character != null ? ro.character.get(FieldNames.FIELD_OBJECT_ID) : null));
		m.put("apparelObjectId", (ro.apparel != null ? ro.apparel.get(FieldNames.FIELD_OBJECT_ID) : null));
		m.put("apparelName", (ro.apparel != null ? ro.apparel.get(FieldNames.FIELD_NAME) : null));
		m.put("apparelDescription", (ro.apparel != null && ro.apparel.hasField(FieldNames.FIELD_DESCRIPTION) ? ro.apparel.get(FieldNames.FIELD_DESCRIPTION) : null));
		m.put("source", ro.source.name().toLowerCase());
		m.put("fromSceneIndex", Integer.valueOf(ro.fromSceneIndex));
		m.put("label", ro.label());
		m.put("warning", ro.warning);
		return m;
	}

	// ─────────────────────────────── covers (V3 §40, P9-3) ───────────────────────────────

	/** The {@code what} of the cover 403s, one per write so the message names the refused act. */
	private static final String WHAT_CREATE_COVER = "create cover art";
	private static final String WHAT_RENDER_COVER = "render cover art";
	private static final String WHAT_EDIT_COVER = "edit cover art";

	/**
	 * The book's cover-type compositions and their render state (V3 §40, P9-3), keyed by purpose:
	 * {@code { bookObjectId, covers: { COVER: e | null, TITLE_PAGE, CHAPTER_OPENER, SERIES_ART } }}. <b>Find-only</b>
	 * (232 c H3): the compositions through {@link PbCoverUtil#listCovers}, the workflow through
	 * {@link PbGraphUtil#findWorkflow} (null tolerated - a book that has never rendered has none), each node by its
	 * deterministic handle through {@link PbPipelineUtil#findNodeByHandle}. Nothing is created, never
	 * {@link #ensureWorkflow}, never an {@code ensure…Node}, never {@code getCreate}. Readable by anyone who can read
	 * the book; the render path is not gated here, a v1 book's view just reports what exists.
	 * <p>
	 * One entry: {@code compositionObjectId, nodeObjectId, nodeStatus, pinned, reviewStatus, titleSafeBand,
	 * approved, latest}. {@code approved} is the APPROVED artifact of the node's {@code base} chain (the selected one
	 * when several are - a chain holds at most one, {@code PbArtifactUtil.approve} demotes the rest), {@code latest}
	 * the highest-revision artifact that is not ARCHIVED; each is {@code { artifactObjectId, dataObjectId,
	 * imageGroupPath, imageName, imageContentType }} (the page-view image ref, 232 f 4) or null. {@code reviewStatus}
	 * is the selected artifact's, null when the node has none. A null entry means the purpose has no composition.
	 * <p>
	 * {@code seriesObjectId} is the book's own {@code series} FK (null for a standalone book) - P10-A 7: the compose
	 * board offers the SERIES_ART purpose only to a chapter, and {@link PbCoverUtil#getCreate} refuses it (409) on a
	 * standalone, so the view says up front which kind of book this is. The SERIES_ART entry, when present, is the
	 * series' one shared row as seen from this chapter (237 f / 237 j: the row lives in the host chapter's group and
	 * is listed here only when the caller can read it), and its render state is the HOST chapter's: every entry
	 * carries {@code hostBookObjectId}, the book whose workflow holds the composition's node (the queried book itself
	 * for a book-level cover), and a sibling chapter's entry resolves the node, {@code approved} and {@code latest}
	 * through that host (§6.C 257) - so chapter B reports the render made from chapter A.
	 */
	public static Map<String, Object> coverView(BaseRecord user, String bookObjectId) {
		BaseRecord book = requireBook(user, bookObjectId);
		Map<PbCompositionPurposeEnumType, BaseRecord> covers = PbCoverUtil.listCovers(user, book);
		BaseRecord workflow = PbGraphUtil.findWorkflow(user, book);
		Map<String, Object> entries = new LinkedHashMap<>();
		for(PbCompositionPurposeEnumType p : PbCompositionPurposeEnumType.values()) {
			if(!PbCoverUtil.isCoverPurpose(p)) {
				continue;
			}
			BaseRecord comp = covers.get(p);
			entries.put(p.name(), (comp != null ? coverEntryDto(user, book, workflow, comp) : null));
		}
		Map<String, Object> out = new LinkedHashMap<>();
		out.put("bookObjectId", book.get(FieldNames.FIELD_OBJECT_ID));
		out.put("workflowObjectId", (workflow != null ? workflow.get(FieldNames.FIELD_OBJECT_ID) : null));
		out.put("seriesObjectId", fkObjectId(book, OlioFieldNames.FIELD_PB_SERIES, null));
		out.put("covers", entries);
		return out;
	}

	/// One cover-view entry as seen from {@code book}; the node lookup is find-only and tolerates a book with no
	/// workflow. A SERIES_ART row is hosted by the chapter it was first made in (237 f), and its render pipeline - the
	/// composition_plan@ node, the run, the artifacts - lives in THAT chapter's workflow: when the row's book is not
	/// the queried one, the node is resolved through the host (PbBookUtil.findCompositionNode, as far as the caller may
	/// read the host and its workflow), so every chapter reports the same node, approved and latest render.
	private static Map<String, Object> coverEntryDto(BaseRecord user, BaseRecord book, BaseRecord workflow, BaseRecord comp) {
		long orgId = PbGraphUtil.orgId(book);
		String compOid = comp.get(FieldNames.FIELD_OBJECT_ID);
		BaseRecord node;
		if(isHostedElsewhere(book, comp)) {
			node = PbBookUtil.findCompositionNode(user, comp);
		}
		else {
			node = (workflow != null ? PbPipelineUtil.findNodeByHandle(user, workflow, PbPipelineUtil.compositionPlanHandle(compOid)) : null);
		}
		Map<String, Object> m = new LinkedHashMap<>();
		m.put("compositionObjectId", compOid);
		m.put("purpose", enumString(comp, OlioFieldNames.FIELD_PB_PURPOSE));
		m.put("source", enumString(comp, OlioFieldNames.FIELD_PB_SOURCE));
		m.put("titleSafeBand", (comp.hasField(OlioFieldNames.FIELD_PB_TITLE_SAFE_BAND) ? enumString(comp, OlioFieldNames.FIELD_PB_TITLE_SAFE_BAND) : null));
		m.put("seriesObjectId", (comp.hasField(OlioFieldNames.FIELD_PB_SERIES) ? fkObjectId(comp, OlioFieldNames.FIELD_PB_SERIES, null) : null));
		m.put("hostBookObjectId", hostBookObjectId(book, comp));
		m.put("nodeObjectId", (node != null ? node.get(FieldNames.FIELD_OBJECT_ID) : null));
		m.put("nodeStatus", (node != null ? enumString(node, OlioFieldNames.FIELD_PB_NODE_STATUS) : null));
		m.put("pinned", Boolean.valueOf(node != null && Boolean.TRUE.equals(node.get(OlioFieldNames.FIELD_PB_PINNED, null))));
		m.put("lastError", (node != null ? scrubHosts(node.get(OlioFieldNames.FIELD_PB_LAST_ERROR)) : null));
		BaseRecord selected = null;
		BaseRecord approved = null;
		BaseRecord latest = null;
		int chainLength = 0;
		if(node != null) {
			for(BaseRecord a : PbArtifactUtil.listChain(user, node, PbPipelineUtil.ROLE_BASE)) {
				chainLength++;
				PbReviewStatusEnumType rs = PbArtifactUtil.reviewStatusOf(a);
				boolean sel = Boolean.TRUE.equals(a.get(OlioFieldNames.FIELD_PB_SELECTED, null));
				if(sel) {
					selected = a;
				}
				if(rs == PbReviewStatusEnumType.APPROVED && (approved == null || sel)) {
					approved = a;
				}
				// listChain is ascending by revision, so the last non-ARCHIVED one wins
				if(rs != PbReviewStatusEnumType.ARCHIVED) {
					latest = a;
				}
			}
		}
		m.put("chainLength", Integer.valueOf(chainLength));
		m.put("reviewStatus", (selected != null ? PbArtifactUtil.reviewStatusOf(selected).name() : null));
		m.put("selectedArtifactObjectId", (selected != null ? selected.get(FieldNames.FIELD_OBJECT_ID) : null));
		m.put("approved", (approved != null ? coverImageRef(user, approved, orgId) : null));
		m.put("latest", (latest != null ? coverImageRef(user, latest, orgId) : null));
		return m;
	}

	/// The page-view image ref of one artifact: its objectId, the bytes' objectId and the MediaServlet path fields.
	private static Map<String, Object> coverImageRef(BaseRecord user, BaseRecord artifact, long orgId) {
		Map<String, Object> m = new LinkedHashMap<>();
		m.put("artifactObjectId", artifact.get(FieldNames.FIELD_OBJECT_ID));
		m.put("revision", artifact.get(OlioFieldNames.FIELD_PB_REVISION));
		m.put("reviewStatus", PbArtifactUtil.reviewStatusOf(artifact).name());
		BaseRecord dataRef = artifact.get(OlioFieldNames.FIELD_PB_DATA);
		String dataObjectId = (dataRef != null ? dataRef.get(FieldNames.FIELD_OBJECT_ID) : null);
		m.put("dataObjectId", dataObjectId);
		String imageGroupPath = null;
		String imageName = null;
		String imageContentType = null;
		if(dataObjectId != null) {
			BaseRecord data = resolveImageData(user, dataObjectId, orgId);
			if(data != null) {
				imageGroupPath = data.get(FieldNames.FIELD_GROUP_PATH);
				imageName = data.get(FieldNames.FIELD_NAME);
				imageContentType = data.get(FieldNames.FIELD_CONTENT_TYPE);
			}
		}
		m.put("imageGroupPath", imageGroupPath);
		m.put("imageName", imageName);
		m.put("imageContentType", imageContentType);
		return m;
	}

	/**
	 * Get-or-create the book's cover-type composition of {@code purposeWord} (V3 §40, P9-3): idempotent, an
	 * existing row is returned untouched ({@code existingReturned}), never a 409. Gate order (232 d M6):
	 * {@link #requireBook} 404 → {@link #requireBookUpdate} 403 → purpose /
	 * mode words 400 → FROM_SCENE {@link #requireSceneOfBook} 404 → AUTO chat-config resolution → the util.
	 * AUTO is LLM-bound and synchronous; an LLM failure is reported on the result ({@code llmFailure},
	 * {@code hardFailure}, {@code failureReason}) with nothing written, never thrown.
	 *
	 * @param modeWord       {@code auto} (default), {@code from_scene}, {@code manual}
	 * @param sceneObjectId  FROM_SCENE only: the scene whose SCENE composition is cloned
	 * @param chatConfigName AUTO only; null means the book's resolved config
	 * @param dataPath       the deployment's {@code datagen.path}, may be null
	 */
	public static Map<String, Object> createCover(BaseRecord user, String bookObjectId, String purposeWord, String modeWord,
			String sceneObjectId, String chatConfigName, String dataPath) {
		BaseRecord book = requireBook(user, bookObjectId);
		requireBookUpdate(user, book, WHAT_CREATE_COVER);
		PbCompositionPurposeEnumType purpose = PbCoverUtil.purposeOf(purposeWord);
		PbCoverUtil.Mode mode = PbCoverUtil.modeOf(modeWord);
		BaseRecord cfg = null;
		if(mode == PbCoverUtil.Mode.FROM_SCENE) {
			requireSceneOfBook(user, book, sceneObjectId);
		}
		else if(mode == PbCoverUtil.Mode.AUTO) {
			cfg = PbComposeJobUtil.resolveChatConfig(user, chatConfigName);
			/// Only the AUTO mode composes the cover with the LLM; FROM_SCENE / BLANK are DB-only.
			requireServiceFor(user, cfg, ServerConfigUtil.SERVER_LLM);
		}
		PbCoverUtil.CoverResult r = PbCoverUtil.getCreate(user, book, purpose, mode, sceneObjectId, cfg, dataPath);
		Map<String, Object> out = new LinkedHashMap<>();
		out.put("bookObjectId", book.get(FieldNames.FIELD_OBJECT_ID));
		out.put("purpose", purpose.name());
		out.put("mode", (r.mode != null ? r.mode.name() : mode.name()));
		out.put("created", Boolean.valueOf(r.created));
		out.put("existingReturned", Boolean.valueOf(r.existingReturned));
		out.put("written", Boolean.valueOf(r.isWritten()));
		out.put("source", (r.source != null ? r.source.name() : null));
		out.put("castTier", (r.castTier != null ? r.castTier.name() : null));
		out.put("heroCast", (r.heroCast != null ? new ArrayList<>(r.heroCast) : new ArrayList<>()));
		out.put("llmFailure", Boolean.valueOf(r.llmFailure));
		out.put("hardFailure", Boolean.valueOf(r.hardFailure));
		out.put("failureReason", r.failureReason);
		out.put("warnings", stripRaw(r.warnings));
		out.put("unresolvedNames", (r.unresolvedNames != null ? new ArrayList<>(r.unresolvedNames) : new ArrayList<>()));
		out.put("unrecognizedPlacements", (r.unrecognizedPlacements != null ? new ArrayList<>(r.unrecognizedPlacements) : new ArrayList<>()));
		out.put("locationHint", r.locationHint);
		out.put("sourceSceneObjectId", r.sourceSceneObjectId);
		out.put("elapsedMs", Long.valueOf(r.elapsedMs));
		out.put("compositionObjectId", (r.composition != null ? r.composition.get(FieldNames.FIELD_OBJECT_ID) : null));
		out.put("composition", (r.composition != null ? boardCompositionDto(r.composition, null) : null));
		List<Map<String, Object>> actors = new ArrayList<>();
		if(r.actors != null) {
			for(BaseRecord a : r.actors) {
				actors.add(actorDto(a));
			}
		}
		out.put("actors", actors);
		List<Map<String, Object>> elements = new ArrayList<>();
		if(r.elements != null) {
			for(BaseRecord e : r.elements) {
				elements.add(elementDto(e));
			}
		}
		out.put("elements", elements);
		return out;
	}

	/**
	 * Queue a render of the book's cover-type composition of {@code purposeWord} (V3 §40, P9-3): the
	 * {@link #requestLocationRender} shape over the composition's RENDER_PLAN node. Gate order: {@link #requireBook}
	 * 404 → {@link #requireBookUpdate} 403 → purpose word 400 → the composition
	 * must already exist (404 naming the purpose: the render path never creates one - make it through
	 * {@link #createCover} first) → {@link #requireCoverHost} 409 (a SERIES_ART row addressed from a sibling chapter
	 * renders from its host, §6.C 257) → {@link #ensureWorkflow} → {@link #ensureCompositionPlanNode} (the one write a
	 * render may make, an authorized one by the book's updater) → {@link #requireNotPinned} 409 →
	 * {@link PbRenderJobUtil#submit} (409 when the node is current and {@code force} is false, 429 at the
	 * per-principal job cap, 500 when no SD server is configured).
	 *
	 * @return {@code compositionObjectId}, {@code purpose}, {@code nodeObjectId}, {@code nodeMaterialized}, then
	 *         {@code jobId}, {@code runObjectId} and the plan summary
	 */
	public static Map<String, Object> requestCoverRender(BaseRecord user, String bookObjectId, String purposeWord,
			String sdApiType, String sdServer, boolean force) {
		BaseRecord book = requireBook(user, bookObjectId);
		requireBookUpdate(user, book, WHAT_RENDER_COVER);
		PbCompositionPurposeEnumType purpose = PbCoverUtil.purposeOf(purposeWord);
		BaseRecord comp = requireCover(user, book, purpose);
		requireCoverHost(book, comp, purpose);
		requireService(ServerConfigUtil.SERVER_SD);
		BaseRecord workflow = ensureWorkflow(user, book);
		Map<String, Object> out = new LinkedHashMap<>();
		out.put("bookObjectId", book.get(FieldNames.FIELD_OBJECT_ID));
		out.put("purpose", purpose.name());
		out.put("compositionObjectId", comp.get(FieldNames.FIELD_OBJECT_ID));
		BaseRecord node = ensureCompositionPlanNode(user, book, workflow, comp, out);
		requireNotPinned(node);
		Long nodeId = node.get(FieldNames.FIELD_ID);
		out.putAll(PbRenderJobUtil.submit(user, book, workflow, List.of(nodeId), sdApiType, sdServer,
			PbRenderJobUtil.KIND_RENDER, force));
		return out;
	}

	/**
	 * Synchronous counterpart of {@link #requestCoverRender} over an {@code SDUtil} the caller built (test seam,
	 * the {@link #renderLocation} shape): same gates, same materialization, then {@link PbNodeExecutor#executeNodeRun}
	 * under the in-flight claim so a concurrent job cannot double-render the node.
	 */
	static Map<String, Object> renderCover(BaseRecord user, String bookObjectId, String purposeWord,
			org.cote.accountmanager.olio.sd.SDUtil sdu) {
		BaseRecord book = requireBook(user, bookObjectId);
		requireBookUpdate(user, book, WHAT_RENDER_COVER);
		PbCompositionPurposeEnumType purpose = PbCoverUtil.purposeOf(purposeWord);
		BaseRecord comp = requireCover(user, book, purpose);
		requireCoverHost(book, comp, purpose);
		requireService(ServerConfigUtil.SERVER_SD);
		BaseRecord workflow = ensureWorkflow(user, book);
		Map<String, Object> out = new LinkedHashMap<>();
		out.put("bookObjectId", book.get(FieldNames.FIELD_OBJECT_ID));
		out.put("purpose", purpose.name());
		out.put("compositionObjectId", comp.get(FieldNames.FIELD_OBJECT_ID));
		BaseRecord node = ensureCompositionPlanNode(user, book, workflow, comp, out);
		requireNotPinned(node);

		List<Long> nodeIds = List.of((Long) node.get(FieldNames.FIELD_ID));
		String claimKey = "sync:" + UUID.randomUUID();
		Long conflict = PbNodeInflight.tryClaim(nodeIds, claimKey);
		if(conflict != null) {
			throw new PictureBookException(409, "Node " + node.get(OlioFieldNames.FIELD_PB_HANDLE)
				+ " is being rendered by run " + PbNodeInflight.runOf(conflict.longValue()));
		}
		try {
			out.putAll(PbNodeExecutor.executeNodeRun(user, book, workflow, node, sdu));
			out.put("executed", Boolean.TRUE);
			return out;
		}
		finally {
			PbNodeInflight.release(nodeIds, claimKey);
		}
	}

	/**
	 * The board of one cover-type composition (V3 §40, P9-4): the {@link #getSceneComposition} shape keyed by purpose
	 * instead of scene, plus the {@link #coverView} entry for its render state. {@code { bookObjectId, purpose,
	 * compositionObjectId, composition, actors, elements, cover }}. A READ, find-only like {@link #coverView}: a book
	 * that has never rendered has no workflow and {@code cover.nodeObjectId} is null. Readable by anyone who can read
	 * the book; not gated on the render path. Gate order: book 401/400/404 → purpose word 400 → 404 naming the
	 * purpose when the book has no such composition.
	 */
	public static Map<String, Object> getCover(BaseRecord user, String bookObjectId, String purposeWord) {
		BaseRecord book = requireBook(user, bookObjectId);
		PbCompositionPurposeEnumType purpose = PbCoverUtil.purposeOf(purposeWord);
		BaseRecord comp = requireCover(user, book, purpose);
		Map<String, Object> out = new LinkedHashMap<>();
		out.put("bookObjectId", book.get(FieldNames.FIELD_OBJECT_ID));
		out.put("purpose", purpose.name());
		out.put("compositionObjectId", comp.get(FieldNames.FIELD_OBJECT_ID));
		out.put("composition", boardCompositionDto(comp, null));
		List<Map<String, Object>> actors = new ArrayList<>();
		for(BaseRecord a : PbComposeUtil.listActors(user, comp)) {
			actors.add(actorDto(a));
		}
		out.put("actors", actors);
		List<Map<String, Object>> elements = new ArrayList<>();
		for(BaseRecord e : PbComposeUtil.listElements(user, comp)) {
			elements.add(elementDto(e));
		}
		out.put("elements", elements);
		out.put("cover", coverEntryDto(user, book, PbGraphUtil.findWorkflow(user, book), comp));
		return out;
	}

	/**
	 * Row-level edit of a cover-type composition's fields (V3 §40, P9-4): the {@link #patchSceneComposition} shape
	 * keyed by purpose, with {@code titleSafeBand} among the patchable keys and nothing to mirror (a cover has no
	 * scene). The edit lands through {@link PbComposeUtil#patchCompositionFields} (400 on an unknown key) and
	 * {@link PbComposeUtil#touchEdited} with no scene, which marks the composition's own {@code composition_plan@}
	 * node STALE when one exists so a DONE cover re-renders without {@code force}. Gate order: book 404 →
	 * {@link #requireBookUpdate} 403 → purpose word 400 → 404 when the book
	 * has no such composition → body 400.
	 *
	 * @return {@link #editResultDto} ({@code sceneObjectId} absent) + {@code purpose}, {@code updated: true} and the
	 *         re-read {@code composition}
	 */
	public static Map<String, Object> patchCover(BaseRecord user, String bookObjectId, String purposeWord, Map<String, Object> body) {
		BaseRecord book = requireBook(user, bookObjectId);
		requireBookUpdate(user, book, WHAT_EDIT_COVER);
		PbCompositionPurposeEnumType purpose = PbCoverUtil.purposeOf(purposeWord);
		BaseRecord comp = requireCover(user, book, purpose);
		PbComposeUtil.patchCompositionFields(user, comp, body);
		PbComposeUtil.EditResult r = PbComposeUtil.touchEdited(user, comp, null);
		Map<String, Object> out = editResultDto(book, null, comp, r);
		out.put("purpose", purpose.name());
		out.put("updated", Boolean.TRUE);
		out.put("composition", boardCompositionDto(comp, null));
		return out;
	}

	/**
	 * The RenderPlan for a cover-type composition as the caller would render it (V3 §40, P9-4): the
	 * {@link #planScene} shape over {@link PbRenderPlanUtil#buildCompositionPlan}. A READ: nothing is persisted and
	 * nothing is sent to the renderer; the SD server URL is never part of the response. Same body keys as
	 * {@code planScene}. Gate order: book 401/400/404 → purpose word 400 → 404 when the book has no such composition
	 * → SD server unconfigured 500 → API type 500 → preset 400 → 400 when the composition has no description to
	 * render from (an empty MANUAL cover - fill it in first) → style chain partial 409.
	 */
	public static Map<String, Object> planCover(BaseRecord user, String bookObjectId, String purposeWord,
			Map<String, Object> body, String sdApiType, String sdServer) {
		BaseRecord book = requireBook(user, bookObjectId);
		PbCompositionPurposeEnumType purpose = PbCoverUtil.purposeOf(purposeWord);
		BaseRecord comp = requireCover(user, book, purpose);
		SDAPIEnumType apiType = requireSdApiType(sdApiType, sdServer);
		PbRenderPlanUtil.PlanOptions opts = planOptionsOf(body);
		BaseRecord node = PbBookUtil.findCompositionNode(user, comp);
		RenderPlan plan = PbRenderPlanUtil.buildCompositionPlan(user, book, comp, node, opts, apiType, sdServer);
		Map<String, Object> out = planDto(user, plan, sdServer);
		out.put("purpose", purpose.name());
		out.put("compositionObjectId", comp.get(FieldNames.FIELD_OBJECT_ID));
		return out;
	}

	/**
	 * The book's existing composition of a cover {@code purpose} as {@code user} reads it; 404 naming the purpose
	 * when there is none. Read-only ({@link PbCoverUtil#findCover}): the render path never creates a composition.
	 */
	private static BaseRecord requireCover(BaseRecord user, BaseRecord book, PbCompositionPurposeEnumType purpose) {
		BaseRecord comp = PbCoverUtil.findCover(user, book, purpose);
		if(comp == null) {
			throw new PictureBookException(404, "Book " + book.get(OlioFieldNames.FIELD_PB_SLUG) + " has no " + purpose.name()
				+ " composition - create it first");
		}
		return comp;
	}

	/// True when the composition's own {@code book} is a different book than {@code book}: a SERIES_ART row addressed
	/// from a sibling chapter (237 f - the row is never relocated). A row carrying no book stub is treated as the
	/// queried book's own.
	private static boolean isHostedElsewhere(BaseRecord book, BaseRecord comp) {
		long compBookId = PbHealthUtil.fkId(comp, OlioFieldNames.FIELD_PB_BOOK);
		Long bookId = book.get(FieldNames.FIELD_ID);
		return compBookId > 0L && bookId != null && compBookId != bookId.longValue();
	}

	/// The objectId of the book whose workflow holds the composition's render node: the composition's own book, or the
	/// queried book when the row carries no book stub.
	private static String hostBookObjectId(BaseRecord book, BaseRecord comp) {
		String hostOid = (comp.hasField(OlioFieldNames.FIELD_PB_BOOK) ? fkObjectId(comp, OlioFieldNames.FIELD_PB_BOOK, null) : null);
		return (hostOid != null ? hostOid : book.get(FieldNames.FIELD_OBJECT_ID));
	}

	/**
	 * The render pipeline of a SERIES_ART composition belongs to its host chapter (§6.C 257): a render addressed
	 * from a sibling chapter is the 409 that names the host, so no second {@code composition_plan@} node is ever
	 * materialized in the sibling's workflow and the one node, run chain and approvals stay where every chapter's
	 * view resolves them ({@link #coverEntryDto}). After {@link #requireCover}: the caller already reads the row,
	 * so the host it names is nothing new to them.
	 */
	private static void requireCoverHost(BaseRecord book, BaseRecord comp, PbCompositionPurposeEnumType purpose) {
		if(!isHostedElsewhere(book, comp)) {
			return;
		}
		/// the book stub carries the query fields only (name = "Book <slug>", never slug)
		String hostName = fkName(comp, OlioFieldNames.FIELD_PB_BOOK);
		String hostOid = hostBookObjectId(book, comp);
		throw new PictureBookException(409, purpose.name() + " of book " + book.get(OlioFieldNames.FIELD_PB_SLUG)
			+ " is rendered from its host chapter " + (hostName != null ? hostName : hostOid) + " (" + hostOid + ")");
	}

	// ─────────────────────────────── health check + self-heal ───────────────────────────────

	/**
	 * Read-only health report for every book the caller created in their organization plus the
	 * organization-level checks (checkpoints, prompt templates, orphan counts). Creates nothing.
	 */
	public static Map<String, Object> orgHealth(BaseRecord user) {
		if(user == null) throw new PictureBookException(401, "No authenticated principal");
		return PbHealthUtil.checkOrg(user);
	}

	/**
	 * Repair the organization view: every healable finding on the caller's books that the caller may update,
	 * then the organization-level findings. {@code codes} null means every healable code;
	 * {@code overwriteTemplates} is the explicit opt-in for overwriting drifted prompt templates.
	 */
	public static Map<String, Object> healOrg(BaseRecord user, String dataPath, Set<String> codes, boolean overwriteTemplates) {
		if(user == null) throw new PictureBookException(401, "No authenticated principal");
		return PbHealthUtil.healOrg(user, dataPath, codes, overwriteTemplates);
	}

	/**
	 * Read-only health report for one book; 404 when the caller cannot read it. {@code PbHealthUtil} reads
	 * the book through {@code PbBookUtil.readBook} itself, so it is not re-read here.
	 */
	public static Map<String, Object> bookHealth(BaseRecord user, String bookObjectId) {
		return PbHealthUtil.checkBook(user, bookObjectId);
	}

	/**
	 * Repair one book; 404 when the caller cannot read it, 403 when the caller may not update it. Prompt
	 * templates are organization-level, so there is no {@code overwriteTemplates} at book scope - see
	 * {@link #healOrg}.
	 */
	public static Map<String, Object> healBook(BaseRecord user, String dataPath, String bookObjectId, Set<String> codes) {
		return PbHealthUtil.healBook(user, dataPath, bookObjectId, codes);
	}

	// ─────────────────────────────── orphan cleanup ───────────────────────────────

	/**
	 * Dry run: the stray PictureBook records the caller may remove. {@code orgWide} widens the scan to the
	 * whole organization and is refused (403) unless the caller is in AccountAdministrators.
	 */
	public static Map<String, Object> scanOrphans(BaseRecord user, boolean orgWide) {
		if(user == null) throw new PictureBookException(401, "No authenticated principal");
		return PbOrphanUtil.scan(user, orgWide);
	}

	/**
	 * Remove the orphans a fresh scan reports, optionally limited to {@code codes}. Same scope rule and 403
	 * as {@link #scanOrphans}.
	 */
	public static Map<String, Object> purgeOrphans(BaseRecord user, boolean orgWide, List<String> codes) {
		if(user == null) throw new PictureBookException(401, "No authenticated principal");
		return PbOrphanUtil.purge(user, orgWide, codes);
	}

	// ─────────────────────────────── retention (§23) ───────────────────────────────

	/**
	 * Dry run of the retention policy over one book: every artifact with the action the policy would take
	 * (KEEP / ARCHIVE / DELETE_BYTES / NONE). Nothing is written. 404 when the caller cannot read the book or
	 * it has no workflow; 400 when {@code keepAttempts} / {@code deleteBytesAfterDays} are out of range (null
	 * means the {@link PbRetentionSelector} default).
	 */
	public static Map<String, Object> scanRetention(BaseRecord user, String bookObjectId, Integer keepAttempts, Integer deleteBytesAfterDays) {
		BaseRecord book = requireBook(user, bookObjectId);
		BaseRecord workflow = requireWorkflow(user, book);
		return PbRetentionUtil.scanBook(user, book, workflow, PbRetentionUtil.Policy.of(keepAttempts, deleteBytesAfterDays));
	}

	/**
	 * Apply the retention policy over one book as the caller: archive what a fresh scan says to archive and
	 * delete the bytes it says are due. 403 when the caller may not update the book; per artifact, a PBAC
	 * denial or a 409 from {@link PbArtifactUtil#archive} is reported on the item, never thrown.
	 */
	public static Map<String, Object> applyRetention(BaseRecord user, String bookObjectId, Integer keepAttempts, Integer deleteBytesAfterDays) {
		BaseRecord book = requireBook(user, bookObjectId);
		requireBookUpdate(user, book, "apply retention to");
		BaseRecord workflow = requireWorkflow(user, book);
		return PbRetentionUtil.applyBook(user, book, workflow, PbRetentionUtil.Policy.of(keepAttempts, deleteBytesAfterDays));
	}

	/** Organization-wide {@link #scanRetention}; 403 unless the caller is in AccountAdministrators. */
	public static Map<String, Object> scanRetentionOrg(BaseRecord user, Integer keepAttempts, Integer deleteBytesAfterDays) {
		if(user == null) throw new PictureBookException(401, "No authenticated principal");
		return PbRetentionUtil.scanOrg(user, PbRetentionUtil.Policy.of(keepAttempts, deleteBytesAfterDays));
	}

	/** Organization-wide {@link #applyRetention}; 403 unless the caller is in AccountAdministrators. */
	public static Map<String, Object> applyRetentionOrg(BaseRecord user, Integer keepAttempts, Integer deleteBytesAfterDays) {
		if(user == null) throw new PictureBookException(401, "No authenticated principal");
		return PbRetentionUtil.applyOrg(user, PbRetentionUtil.Policy.of(keepAttempts, deleteBytesAfterDays));
	}

	/**
	 * An enum field as a string, tolerant of the wire/Java case split.
	 * <p>
	 * Enums serialize lowercase on the wire and read back UPPERCASE in Java, and a list projection can
	 * return the raw lowercase. {@code getEnum} normalises; a null enum stays null rather than becoming the
	 * string "null".
	 */
	private static String enumString(BaseRecord rec, String field) {
		try {
			Object e = rec.getEnum(field);
			return (e != null ? e.toString() : null);
		}
		catch(Exception ex) {
			Object raw = rec.get(field);
			return (raw != null ? raw.toString() : null);
		}
	}
}
