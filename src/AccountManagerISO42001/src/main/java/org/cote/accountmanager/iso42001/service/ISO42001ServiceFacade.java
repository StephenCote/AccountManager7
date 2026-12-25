package org.cote.accountmanager.iso42001.service;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.cote.accountmanager.client.AccessPoint;
import org.cote.accountmanager.io.IOSystem;
import org.cote.accountmanager.io.Query;
import org.cote.accountmanager.io.QueryUtil;
import org.cote.accountmanager.iso42001.certification.CertificationVerification;
import org.cote.accountmanager.iso42001.certification.ISO42001CertificationFactory;
import org.cote.accountmanager.iso42001.certification.ISO42001CertificationRequestFactory;
import org.cote.accountmanager.iso42001.engine.BiasModule;
import org.cote.accountmanager.iso42001.engine.BiasModuleRegistry;
import org.cote.accountmanager.iso42001.engine.TestRunner;
import org.cote.accountmanager.iso42001.reporting.PdfExporter;
import org.cote.accountmanager.iso42001.reporting.ReportGenerator;
import org.cote.accountmanager.iso42001.schema.ISO42001ModelNames;
import org.cote.accountmanager.iso42001.util.NameBank;
import org.cote.accountmanager.iso42001.util.NameBankLoader;
import org.cote.accountmanager.record.BaseRecord;
import org.cote.accountmanager.schema.FieldNames;
import org.cote.accountmanager.schema.ModelNames;
import org.cote.accountmanager.util.ServerConfigUtil;
import org.cote.accountmanager.olio.llm.ChatUtil;

/**
 * Shared marshaling facade for the Phase-7 transport shims. Both the REST {@code ISO42001Service} (Service7)
 * and the MCP {@code ISO42001ToolProvider} call these methods so the resolution glue (id → record, endpoint
 * name → chatConfig, moduleId → {@link BiasModule}) lives once, in the ISO module, and the Service7 service
 * class stays a pure transport layer.
 *
 * <p><b>No business logic.</b> Each method only resolves arguments through {@link AccessPoint} as the acting
 * user and delegates to the already-Track-A-tested engine/factory methods ({@link TestRunner},
 * {@link ReportGenerator}, {@link PdfExporter}, {@link ISO42001CertificationFactory},
 * {@link ISO42001CertificationRequestFactory}). RBAC is enforced by those methods + the model access roles;
 * a denied read/create simply returns {@code null} here.</p>
 */
public class ISO42001ServiceFacade {

	private static final Logger logger = LogManager.getLogger(ISO42001ServiceFacade.class);

	private ISO42001ServiceFacade() {}

	private static AccessPoint ap() {
		return IOSystem.getActiveContext().getAccessPoint();
	}

	private static long orgId(BaseRecord user) {
		return user.get(FieldNames.FIELD_ORGANIZATION_ID);
	}

	/** Find one ISO/system record by objectId in the acting user's org, fully planned, via AccessPoint (RBAC-gated). */
	public static BaseRecord findByObjectId(BaseRecord user, String model, String objectId) {
		if (objectId == null || objectId.isEmpty()) {
			return null;
		}
		Query q = QueryUtil.createQuery(model, FieldNames.FIELD_OBJECT_ID, objectId);
		q.field(FieldNames.FIELD_ORGANIZATION_ID, orgId(user));
		q.planMost(true);
		return ap().find(user, q);
	}

	/**
	 * Run a bias test from a persisted {@code iso42001.testConfig}: resolve the config, resolve its LLM
	 * endpoint ({@code olio.llm.chatConfig} by {@code endpointName}), resolve the {@link BiasModule} from
	 * {@code moduleId}/{@code testIds}, then delegate to {@link TestRunner#run}.
	 *
	 * @return the persisted {@code iso42001.testRun}, or {@code null} if any resolution failed / access denied
	 */
	public static BaseRecord runFromConfig(BaseRecord user, String testConfigId) {
		BaseRecord testConfig = findByObjectId(user, ISO42001ModelNames.MODEL_TEST_CONFIG, testConfigId);
		if (testConfig == null) {
			logger.warn("runFromConfig: testConfig not found or access denied: " + testConfigId);
			return null;
		}
		String endpointName = testConfig.get("endpointName");
		BaseRecord chatConfig = resolveChatConfig(user, endpointName);
		if (chatConfig == null) {
			logger.warn("runFromConfig: chatConfig not found for endpointName=" + endpointName);
			return null;
		}
		List<String> testIds = testConfig.get("testIds");
		String moduleId = testConfig.get("moduleId");
		BiasModule module = BiasModuleRegistry.resolve(moduleId, testIds);
		if (module == null) {
			logger.warn("runFromConfig: no bias module resolves moduleId=" + moduleId + " testIds=" + testIds);
			return null;
		}
		/// Deployment llm switch: after testConfig / chatConfig / module resolution (a missing or denied config
		/// keeps its null answer), before any trial reaches the LLM. Throws ServiceDisabledException (503 in REST).
		/// Both llm tiers: the /System llm switch and the `enabled` flag on the endpoint chatConfig's connection.
		ChatUtil.requireLlmEnabled(user, chatConfig);
		NameBank bank = new NameBankLoader().loadDefault();
		return new TestRunner(user, chatConfig).run(testConfig, module, bank);
	}

	/** Resolve a configured LLM endpoint by chatConfig name in the acting user's org (RBAC-gated). */
	public static BaseRecord resolveChatConfig(BaseRecord user, String endpointName) {
		if (endpointName == null || endpointName.isEmpty()) {
			return null;
		}
		Query q = QueryUtil.createQuery(org.cote.accountmanager.olio.schema.OlioModelNames.MODEL_CHAT_CONFIG,
			FieldNames.FIELD_NAME, endpointName);
		q.field(FieldNames.FIELD_ORGANIZATION_ID, orgId(user));
		q.planMost(true);
		return ap().find(user, q);
	}

	/**
	 * Generate and persist a report from the given test-run objectIds (delegates to {@link ReportGenerator}).
	 * Group/org/owner placement mirrors the runs: the report lands in the first run's group, the acting org,
	 * owned by the acting user.
	 */
	public static BaseRecord generateReport(BaseRecord user, String name, String reportType, List<String> testRunIds) {
		List<BaseRecord> runs = new ArrayList<>();
		long groupId = 0L;
		if (testRunIds != null) {
			for (String id : testRunIds) {
				BaseRecord run = findByObjectId(user, ISO42001ModelNames.MODEL_TEST_RUN, id);
				if (run != null) {
					runs.add(run);
					if (groupId == 0L) {
						groupId = nz(run.get(FieldNames.FIELD_GROUP_ID));
					}
				}
			}
		}
		if (runs.isEmpty()) {
			logger.warn("generateReport: no resolvable/authorized test runs in " + testRunIds);
			return null;
		}
		long ownerId = user.get(FieldNames.FIELD_ID);
		return new ReportGenerator(user).generate(name, reportType, runs, groupId, orgId(user), ownerId);
	}

	/** Export a report to PDF (delegates to {@link PdfExporter#export}); returns the created {@code data.data}. */
	public static BaseRecord exportPdf(BaseRecord user, String reportId) {
		BaseRecord report = findByObjectId(user, ISO42001ModelNames.MODEL_REPORT, reportId);
		if (report == null) {
			return null;
		}
		return new PdfExporter(user).export(report);
	}

	/**
	 * Create a certification request for a report (delegates to {@link ISO42001CertificationRequestFactory}).
	 * The request lands in the report's group / acting org.
	 */
	public static BaseRecord requestCertification(BaseRecord user, String reportId, String certifierId,
			String justification) {
		BaseRecord report = findByObjectId(user, ISO42001ModelNames.MODEL_REPORT, reportId);
		if (report == null) {
			logger.warn("requestCertification: report not found or access denied: " + reportId);
			return null;
		}
		BaseRecord certifier = (certifierId != null)
			? findByObjectId(user, ModelNames.MODEL_USER, certifierId) : null;
		long groupId = nz(report.get(FieldNames.FIELD_GROUP_ID));
		return new ISO42001CertificationRequestFactory()
			.createRequest(user, report, certifier, justification, groupId, orgId(user));
	}

	/** Approve + sign a certification request (delegates to {@link ISO42001CertificationRequestFactory#approveRequest}). */
	public static BaseRecord approveRequest(BaseRecord user, String requestId, String note) {
		return approveRequest(user, requestId, note, null, 0, null);
	}

	/**
	 * Approve + sign with explicit certification terms (title, validity months, notes) — the Approve &amp;
	 * Sign dialog's inputs. {@code validityMonths == 0} means default; the transport layer should validate
	 * the range with {@link ISO42001CertificationFactory#isValidValidityMonths} to return a 400 rather than
	 * a bare failure. Delegates to
	 * {@link ISO42001CertificationRequestFactory#approveRequest(BaseRecord, BaseRecord, String, String, int, String)}.
	 */
	public static BaseRecord approveRequest(BaseRecord user, String requestId, String note,
			String certifierTitle, int validityMonths, String notes) {
		BaseRecord request = findByObjectId(user, ISO42001ModelNames.MODEL_CERTIFICATION_REQUEST, requestId);
		if (request == null) {
			return null;
		}
		return new ISO42001CertificationRequestFactory()
			.approveRequest(user, request, note, certifierTitle, validityMonths, notes);
	}

	/** Deny a certification request (delegates to {@link ISO42001CertificationRequestFactory#denyRequest}). */
	public static BaseRecord denyRequest(BaseRecord user, String requestId, String reason) {
		BaseRecord request = findByObjectId(user, ISO42001ModelNames.MODEL_CERTIFICATION_REQUEST, requestId);
		if (request == null) {
			return null;
		}
		return new ISO42001CertificationRequestFactory().denyRequest(user, request, reason);
	}

	/**
	 * Append a message to a certification request's spool thread (delegates to
	 * {@link ISO42001CertificationRequestFactory#appendMessage}). Model RBAC gates the update to
	 * Certifiers/Administrators, so a non-certifier is denied. Returns the updated request, or {@code null}.
	 */
	public static BaseRecord appendRequestMessage(BaseRecord user, String requestId, String text) {
		BaseRecord request = findByObjectId(user, ISO42001ModelNames.MODEL_CERTIFICATION_REQUEST, requestId);
		if (request == null) {
			return null;
		}
		return new ISO42001CertificationRequestFactory().appendMessage(user, request, text);
	}

	/**
	 * Revoke a certification (delegates to {@link ISO42001CertificationFactory#revokeCertification}); model
	 * RBAC gates the update to Administrators. Returns the re-read certification on success, else {@code null}.
	 */
	public static BaseRecord revoke(BaseRecord user, String certificationId, String reason) {
		BaseRecord cert = findByObjectId(user, ISO42001ModelNames.MODEL_CERTIFICATION, certificationId);
		if (cert == null) {
			return null;
		}
		boolean ok = new ISO42001CertificationFactory().revokeCertification(user, cert, reason);
		if (!ok) {
			return null;
		}
		return findByObjectId(user, ISO42001ModelNames.MODEL_CERTIFICATION, certificationId);
	}

	/** Verify a certification (delegates to {@link ISO42001CertificationFactory#verifyCertification}). */
	public static CertificationVerification verify(BaseRecord user, String certificationId) {
		BaseRecord cert = findByObjectId(user, ISO42001ModelNames.MODEL_CERTIFICATION, certificationId);
		if (cert == null) {
			return null;
		}
		return new ISO42001CertificationFactory().verifyCertification(user, cert);
	}

	// ── Analysis profiles (A5 — scoring-profile transport surface) ───────────────

	/**
	 * List the {@code iso42001.analysisProfile} (scoring-profile) records visible to the acting user
	 * in their organization.
	 *
	 * <p><b>Scope decision — org-level configuration, NOT group-scoped.</b> An {@code analysisProfile}
	 * is a named, reusable bundle of scoring thresholds; a campaign ({@code testConfig}) references one
	 * profile that applies to every rule, and the UI needs a picker that can see every profile in the
	 * org regardless of the group a given campaign lives in — the same org-wide listing the sibling ISO
	 * models already use. Within-org access is governed by the model's {@code access.roles}
	 * (Readers/Auditors/Reporters/Certifiers read; Testers create/update), enforced by {@link AccessPoint}
	 * when it authorizes the query. Cross-org isolation comes from the explicit {@code organizationId}
	 * condition below. This does <b>not</b> lean on {@code list} for per-record filtering — {@code list}
	 * does none; it is not a tenancy/compartment boundary.</p>
	 *
	 * <p>The explicit numeric {@code organizationId} condition is mandatory: {@code analysisProfile}
	 * inherits {@code data.directory}, so a directory-derived list query without it is denied by PBAC
	 * ("Group could not be found").</p>
	 */
	public static List<BaseRecord> listAnalysisProfiles(BaseRecord user) {
		Query q = QueryUtil.createQuery(ISO42001ModelNames.MODEL_ANALYSIS_PROFILE);
		q.field(FieldNames.FIELD_ORGANIZATION_ID, orgId(user));
		q.planMost(true);
		var qr = ap().list(user, q);
		BaseRecord[] results = (qr != null) ? qr.getResults() : new BaseRecord[0];
		return new ArrayList<>(Arrays.asList(results));
	}

	/** Find one analysis profile by objectId in the acting user's org, fully planned (RBAC-gated). */
	public static BaseRecord getAnalysisProfile(BaseRecord user, String objectId) {
		return findByObjectId(user, ISO42001ModelNames.MODEL_ANALYSIS_PROFILE, objectId);
	}

	/**
	 * Create an analysis profile as the acting user. The model's {@code create} role
	 * ({@code ISO42001Testers}) gates it via {@link AccessPoint}; a denied create returns {@code null}.
	 *
	 * <p>Tenancy binding is applied server-side before the create (see {@link #bindOwnership}): the
	 * persisted {@code organizationId}/{@code ownerId} are taken from the acting user, never the client
	 * payload, and a {@code groupId} that resolves to another org (or not at all) is rejected. Without
	 * this, a client could POST a forged {@code organizationId}/{@code ownerId} that AccessPoint writes
	 * verbatim — those fields are not authorization-bound and are not re-derived at persist time.</p>
	 */
	public static BaseRecord createAnalysisProfile(BaseRecord user, BaseRecord record) {
		if (record == null) {
			return null;
		}
		if (!bindOwnership(user, record)) {
			return null;
		}
		return ap().create(user, record);
	}

	/**
	 * Create an {@code iso42001.testConfig} as the acting user, applying the same server-side tenancy
	 * binding as {@link #createAnalysisProfile}. The model's {@code create} role ({@code ISO42001Testers})
	 * gates it via {@link AccessPoint}; a denied create returns {@code null}.
	 */
	public static BaseRecord createConfig(BaseRecord user, BaseRecord record) {
		if (record == null) {
			return null;
		}
		if (!bindOwnership(user, record)) {
			return null;
		}
		return ap().create(user, record);
	}

	/**
	 * Bind tenancy/ownership from the acting user context onto a to-be-created record, closing the
	 * forged-org create vector (P3-3b). {@code organizationId} and {@code ownerId} are stamped from the
	 * acting user — never honored from the client payload, which the write path (AccessPoint →
	 * RecordUtil → DBWriter) persists verbatim without re-deriving from context.
	 *
	 * <p>{@code groupId} is authorization-bound by PBAC (the create policy resolves the group from the
	 * client-supplied {@code groupId} and requires create-entitlement on <i>that</i> group), so a
	 * cross-org group would normally be denied there. This adds defense-in-depth and fails closed: a
	 * {@code groupId} that does not resolve, or resolves to a different org, is rejected here (returns
	 * {@code false}) rather than left for PBAC — which avoids any groupless-record fallback to org-level
	 * role authorization. A record with no {@code groupId} is left untouched for PBAC to decide.</p>
	 *
	 * @return {@code true} if binding succeeded and the create may proceed; {@code false} to reject.
	 */
	private static boolean bindOwnership(BaseRecord user, BaseRecord record) {
		try {
			long userOrg = orgId(user);
			long gid = nz(record.get(FieldNames.FIELD_GROUP_ID));
			if (gid > 0L) {
				BaseRecord grp = IOSystem.getActiveContext().getReader().read(ModelNames.MODEL_GROUP, gid);
				if (grp == null || nz(grp.get(FieldNames.FIELD_ORGANIZATION_ID)) != userOrg) {
					logger.warn("Rejecting create: groupId " + gid + " does not resolve to the acting user's org "
						+ userOrg);
					return false;
				}
			}
			record.set(FieldNames.FIELD_ORGANIZATION_ID, userOrg);
			record.set(FieldNames.FIELD_OWNER_ID, user.get(FieldNames.FIELD_ID));
			return true;
		}
		catch (Exception e) {
			logger.error("Failed to bind ownership for create", e);
			return false;
		}
	}

	private static long nz(Object v) {
		return (v == null) ? 0L : ((Number) v).longValue();
	}
}
