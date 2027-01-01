package org.cote.accountmanager.policy;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.cote.accountmanager.exceptions.FactoryException;
import org.cote.accountmanager.exceptions.FieldException;
import org.cote.accountmanager.exceptions.IndexException;
import org.cote.accountmanager.exceptions.ModelException;
import org.cote.accountmanager.exceptions.ModelNotFoundException;
import org.cote.accountmanager.exceptions.ReaderException;
import org.cote.accountmanager.exceptions.ScriptException;
import org.cote.accountmanager.exceptions.ValueException;
import org.cote.accountmanager.io.IOContext;
import org.cote.accountmanager.io.IOFactory;
import org.cote.accountmanager.io.IOSystem;
import org.cote.accountmanager.io.IPath;
import org.cote.accountmanager.io.IReader;
import org.cote.accountmanager.io.ISearch;
import org.cote.accountmanager.io.IWriter;
import org.cote.accountmanager.io.OrganizationContext;
import org.cote.accountmanager.io.ParameterList;
import org.cote.accountmanager.io.Query;
import org.cote.accountmanager.io.QueryResult;
import org.cote.accountmanager.io.QueryUtil;
import org.cote.accountmanager.model.field.FieldEnumType;
import org.cote.accountmanager.model.field.FieldType;
import org.cote.accountmanager.objects.generated.FactType;
import org.cote.accountmanager.objects.generated.OperationType;
import org.cote.accountmanager.objects.generated.PatternType;
import org.cote.accountmanager.objects.generated.PolicyDefinitionType;
import org.cote.accountmanager.objects.generated.PolicyRequestType;
import org.cote.accountmanager.objects.generated.PolicyResponseType;
import org.cote.accountmanager.objects.generated.PolicyType;
import org.cote.accountmanager.objects.generated.RuleType;
import org.cote.accountmanager.record.BaseRecord;
import org.cote.accountmanager.record.LooseRecord;
import org.cote.accountmanager.record.RecordDeserializerConfig;
import org.cote.accountmanager.record.RecordFactory;
import org.cote.accountmanager.schema.FieldNames;
import org.cote.accountmanager.schema.FieldSchema;
import org.cote.accountmanager.schema.ModelAccess;
import org.cote.accountmanager.schema.ModelAccessPolicies;
import org.cote.accountmanager.schema.ModelAccessPolicyBind;
import org.cote.accountmanager.schema.ModelAccessRoles;
import org.cote.accountmanager.schema.ModelNames;
import org.cote.accountmanager.schema.ModelSchema;
import org.cote.accountmanager.schema.type.FactEnumType;
import org.cote.accountmanager.schema.type.GroupEnumType;
import org.cote.accountmanager.schema.type.PatternEnumType;
import org.cote.accountmanager.schema.type.PolicyResponseEnumType;
import org.cote.accountmanager.schema.type.SystemPermissionEnumType;
import org.cote.accountmanager.security.AuthorizationUtil;
import org.cote.accountmanager.util.BinaryUtil;
import org.cote.accountmanager.util.ErrorUtil;
import org.cote.accountmanager.util.FieldUtil;
import org.cote.accountmanager.util.JSONUtil;
import org.cote.accountmanager.util.LibraryUtil;
import org.cote.accountmanager.util.RecordUtil;
import org.cote.accountmanager.util.ResourceUtil;

public class PolicyUtil {
	public static final Logger logger = LogManager.getLogger(PolicyUtil.class);
	
	/*
	 * Resource Tokens:
	 * 	${contextUser} - urn - addressed in FactUtil for Pattern.fact.sourceUrn
	 *  ${actorUrn} - urn
	 *  ${actorType} - modelType
	 *  ${modelRole} - role access defined at the model schema level
	 *  ${modelRoleType} - role type
	 *  ${resourceUrn} - urn
	 *  ${resourceType} - modelType
	 *  ${resourceGroupUrn} - group urn
	 *  ${resourceParentUrn} - parent urn
	 *  ${rule.name} - normalized relative resource reference
	 *  ${pattern.name} - normalized relative resource reference
	 *  ${fact.name} - normalized relative resource reference
	 *  ${error} - marker used to track issues with dynamic policy construction via resource
	 */

	private Pattern permissionExp = Pattern.compile("\"\\$\\{permission\\}\"");
	private Pattern tokenExp = Pattern.compile("\"\\$\\{token\\}\"");
	private Pattern binaryTokenExp = Pattern.compile("\"\\$\\{binaryToken\\}\"");
	private Pattern actorExp = Pattern.compile("\\$\\{actorUrn\\}");
	private Pattern modelRoleExp = Pattern.compile("\\$\\{modelRole\\}");
	private Pattern actorTypeExp = Pattern.compile("\\$\\{actorType\\}");
	private Pattern resourceExp = Pattern.compile("\"\\$\\{resource\\}\"");
	private Pattern resourceParentExp = Pattern.compile("\"\\$\\{resourceParent\\}\"");
	private Pattern resourceGroupExp = Pattern.compile("\"\\$\\{resourceGroup\\}\"");
	private Pattern resourceUrnExp = Pattern.compile("\\$\\{resourceUrn\\}");
	private Pattern resourceTypeExp = Pattern.compile("\\$\\{resourceType\\}");
	private Pattern resourceGroupUrnExp = Pattern.compile("\\$\\{resourceGroupUrn\\}");
	private Pattern resourceParentUrnExp = Pattern.compile("\\$\\{resourceParentUrn\\}");
	private Pattern ruleResourceExp = Pattern.compile("\"\\$\\{rule\\.([A-Za-z0-9]+)\\}\"");
	private Pattern patternResourceExp = Pattern.compile("\"\\$\\{pattern\\.([A-Za-z0-9]+)\\}\"");
	private Pattern factResourceExp = Pattern.compile("\"\\$\\{fact\\.([A-Za-z0-9]+)\\}\"");
	private Pattern errorExp = Pattern.compile("\\$\\{error\\}");
	
	public static final String POLICY_SYSTEM_CREATE_OBJECT = "systemCreateObject";
	public static final String POLICY_SYSTEM_READ_OBJECT = "systemReadObject";
	public static final String POLICY_SYSTEM_UPDATE_OBJECT = "systemUpdateObject";
	public static final String POLICY_SYSTEM_DELETE_OBJECT = "systemDeleteObject";
	public static final String POLICY_SYSTEM_EXECUTE_OBJECT = "systemExecuteObject";
	
	
	private static Map<String, SystemPermissionEnumType> policyNameMap = new ConcurrentHashMap<>();
	private static Map<SystemPermissionEnumType, String> permissionNameMap = new ConcurrentHashMap<>();
	
	static {
		policyNameMap.put(POLICY_SYSTEM_DELETE_OBJECT, SystemPermissionEnumType.DELETE);
		policyNameMap.put(POLICY_SYSTEM_CREATE_OBJECT, SystemPermissionEnumType.CREATE);
		policyNameMap.put(POLICY_SYSTEM_READ_OBJECT, SystemPermissionEnumType.READ);
		policyNameMap.put(POLICY_SYSTEM_EXECUTE_OBJECT, SystemPermissionEnumType.EXECUTE);
		policyNameMap.put(POLICY_SYSTEM_UPDATE_OBJECT, SystemPermissionEnumType.UPDATE);
		permissionNameMap = policyNameMap.entrySet().stream().collect(Collectors.toMap(Map.Entry::getValue, Map.Entry::getKey));
	}
	
	private Map<String, String> policyBaseMap = new ConcurrentHashMap<>();
	
	private final IReader reader;
	private final IWriter writer;
	private final ISearch search;
	private final IPath pathUtil;
	
	private enum ResourceType {
		FACT,
		PATTERN,
		RULE
	};
	
	private boolean trace = false;

	/// ThreadLocal depth counter for getForeignPatterns recursion.
	/// Prevents StackOverflowError when deeply nested foreign references (e.g., character → apparel → references)
	/// cause unbounded recursive policy evaluation via getSchemaRules → getForeignPatterns → getResourcePolicy.
	private static final ThreadLocal<Integer> foreignPolicyDepth = ThreadLocal.withInitial(() -> 0);
	private static final int MAX_FOREIGN_POLICY_DEPTH = 2;
	
	public PolicyUtil(IReader reader, IWriter writer, ISearch search) {
		this.reader = reader;
		this.writer = writer;
		this.search = search;
		this.pathUtil = IOFactory.getPathUtil(reader, writer, search);
	}
	
	public PolicyUtil(IOContext context) {
		this.reader = context.getReader();
		this.writer = context.getWriter();
		this.search = context.getSearch();
		this.pathUtil = context.getPathUtil();
	}
	
	
	public boolean isTrace() {
		return trace;
	}

	public void setTrace(boolean trace) {
		IOSystem.getActiveContext().getPolicyEvaluator().setTrace(trace);
		IOSystem.getActiveContext().getAuthorizationUtil().setTrace(trace);
		this.trace = trace;
	}
	
	public void close() {
		
	}
	
	public static boolean isPermit(BaseRecord prt) {
		return (prt != null && prt.getEnum(FieldNames.FIELD_TYPE) == PolicyResponseEnumType.PERMIT);
	}
	
	public static void addResponseMessage(BaseRecord prt, String msg) {
		List<String> messages = prt.get("messages");
		messages.add(msg);
	}
	
	public boolean getPolicyResponseExpired(BaseRecord policyResponse) {
		boolean outBool = true;
		if(policyResponse == null) {
			logger.error("Invalid policy response object");
			return outBool;
		}
		long now = System.currentTimeMillis();
		Date expiryDate = policyResponse.get(FieldNames.FIELD_EXPIRY_DATE);
		if(expiryDate == null) {
			logger.error("Invalid expiry date");
			return outBool;
		}
		if(expiryDate.getTime() <= now) {
			logger.warn("Policy response has expired");
		}
		else {
			outBool = false;
		}
		return outBool;
	}
	
	public PolicyRequestType getPolicyRequest(PolicyType policy, BaseRecord contextUser) {
		return getPolicyRequest(policy, contextUser, null);
	}
	public PolicyRequestType getPolicyRequest(PolicyType policy, BaseRecord contextUser, BaseRecord param1) {
		PolicyRequestType preq = null;
		PolicyDefinitionUtil pdu = new PolicyDefinitionUtil(reader, search);
		try {
			PolicyDefinitionType pdef = pdu.generatePolicyDefinition(policy).toConcrete();
			preq = new PolicyRequestType(pdu.generatePolicyRequest(pdef));
			preq.setContextUser(contextUser);
			if(param1 != null) {
				preq.getFacts().get(0).setSourceUrn(param1.get("urn"));
			}
		}
		catch(ModelNotFoundException | FieldException | ValueException e) {
			logger.error(e);
			
		}
		return preq;
	}
	
	public boolean evaluateQueryToReadPolicy(BaseRecord contextUser, Query query) {
		boolean outBool = true;
		PolicyResponseType[] prrs = evaluateQueryToReadPolicyResponses(contextUser, query);
		if(prrs.length == 0) {
			logger.warn("No policy responses for " + query.key());
			outBool = false;
		}
		else {
			for(PolicyResponseType prr : prrs) {
				if(prr.getType() != PolicyResponseEnumType.PERMIT) {
					logger.error("Policy response was not permitted for " + query.key());
					logger.error(prr.toString());
					outBool = false;
				}
			}
		}
		return outBool;
	}
	
	/// TODO: Need to check that the query plan associated with a query matches the query fields
	///
	public PolicyResponseType[] evaluateQueryToReadPolicyResponses(BaseRecord contextUser, Query query) {
		List<PolicyResponseType> prrs = new ArrayList<>();
		ModelSchema ms = RecordFactory.getSchema(query.get(FieldNames.FIELD_TYPE));
		try {
			Set<String> querySet = new HashSet<>();
			/// Look through fields with an access model or identity fields and compare against the values being searched for
			/// 
			for(FieldSchema fs : ms.getFields()) {
				if((fs.isIndex() && RecordUtil.isConstrainedByField(query, fs.getName()) && fs.isDynamicPolicy()) || (fs.getAccess() != null && fs.getAccess().getRoles() != null) || fs.isIdentity() || fs.isRecursive()) {
					List<?> vals = QueryUtil.findFieldValues(query, fs.getName(), null);
					String propName = fs.getName();
					String type = query.get(FieldNames.FIELD_TYPE);
					if(fs.getBaseModel() != null && !fs.getBaseModel().equals(ModelNames.MODEL_SELF) && !fs.getBaseModel().equals(ModelNames.MODEL_FLEX)) {
						type = fs.getBaseModel();
						if(fs.getBaseProperty() != null) {
							propName = fs.getBaseProperty();
						}
					}
					
					for(Object x : vals) {
						Query sq = QueryUtil.createQuery(type, propName, x);
						sq.setRequest(RecordUtil.getPossibleFields(type, PolicyEvaluator.FIELD_POPULATION));
						if(fs.isIndex()) {
							List<String> constraints = RecordUtil.getConstraints(query, propName);
							if(constraints.size() > 0) {
								if(trace) {
									logger.info("Checking constrained indexed field " + fs.getName() + " / " + propName + " / " + constraints.stream().collect(Collectors.joining(",")));
								}
								for(String c : constraints) {
									if(trace) {
										logger.info("Constraining: " + c + " = " + QueryUtil.findFieldValue(query, c, null));
									}
									sq.field(c, QueryUtil.findFieldValue(query, c, null));
								}
							}
							else {
								if(trace) {
									logger.info("Skipping unconstrained check on indexed field " + fs.getName());
								}
							}
						}
						sq.set(FieldNames.FIELD_INSPECT, true);
						if(!querySet.contains(sq.key())) {
							querySet.add(sq.key());
							if(trace) {
								logger.info("Scanning (" + fs.getName() + ") " + query.key() + " --> " + sq.key() + " from " + type + "." + propName + "=" + x);
							}
							QueryResult qr = search.find(sq);
							for(BaseRecord cr : qr.getResults()) {
								prrs.add(evaluateResourcePolicy(contextUser, POLICY_SYSTEM_READ_OBJECT, contextUser, query.get(FieldNames.FIELD_TOKEN), cr));
							}
						}
					}
				}

			}
			
			if(prrs.size() == 0 && RecordUtil.isConstrained(query)) {
				logger.warn("**** Try direct testing for a constrained query");
			}
			
			if(prrs.size() == 0) {
				if(getSchemaRoles(ms.getAccess(), SystemPermissionEnumType.READ).size() > 0) {
					if(trace) {
						logger.warn("*** Evaluate system policy for coarse model level read");
					}
					BaseRecord tmpRec = IOSystem.getActiveContext().getFactory().newInstance(query.get(FieldNames.FIELD_TYPE));
					prrs.add(evaluateResourcePolicy(contextUser, POLICY_SYSTEM_READ_OBJECT, contextUser, null, tmpRec));
				}
				else {
					if(trace) {
						logger.info("Zero PRRs found");
						logger.info(query.toFullString());
					}
				}
			}
			else {
				if(trace) {
					logger.info("PRR Count: " + prrs.size());
				}
			}

		}
		catch(ReaderException | FieldException | ValueException | ModelNotFoundException | FactoryException e) {
			logger.error(e);
		}
		return prrs.toArray(new PolicyResponseType[0]);
	}
	
	public boolean executePermitted(BaseRecord contextUser, BaseRecord actor, String token, BaseRecord resource) {
		return evaluateResourcePolicy(contextUser, POLICY_SYSTEM_EXECUTE_OBJECT, actor, token, resource).getType() == PolicyResponseEnumType.PERMIT;
	}
	public boolean deletePermitted(BaseRecord contextUser, BaseRecord actor, String token, BaseRecord resource) {
		return evaluateResourcePolicy(contextUser, POLICY_SYSTEM_DELETE_OBJECT, actor, token, resource).getType() == PolicyResponseEnumType.PERMIT;
	}
	public boolean updatePermitted(BaseRecord contextUser, BaseRecord actor, String token, BaseRecord resource) {
		return evaluateResourcePolicy(contextUser, POLICY_SYSTEM_UPDATE_OBJECT, actor, token, resource).getType() == PolicyResponseEnumType.PERMIT;
	}
	public boolean createPermitted(BaseRecord contextUser, BaseRecord actor, String token, BaseRecord resource) {
		return evaluateResourcePolicy(contextUser, POLICY_SYSTEM_CREATE_OBJECT, actor, token, resource).getType() == PolicyResponseEnumType.PERMIT;
	}
	public boolean readPermitted(BaseRecord contextUser, BaseRecord actor, String token, BaseRecord resource) {
		return evaluateResourcePolicy(contextUser, POLICY_SYSTEM_READ_OBJECT, actor, token, resource).getType() == PolicyResponseEnumType.PERMIT;
	}
	
	public PolicyResponseType evaluateResourcePolicy(BaseRecord contextUser, String policyName, String actorType, String actorUrn, String token, String resourceType, String resourceUrn) {
		BaseRecord actor = null;
		BaseRecord resource = null;
		try {
			actor = reader.readByUrn(actorType, actorUrn);
			resource = reader.readByUrn(resourceType, resourceUrn);
		} catch (ReaderException e) {
			logger.error(e);
			
		}
		return evaluateResourcePolicy(contextUser, policyName, actor, token, resource);
	}
	public PolicyResponseType evaluateResourcePolicy(BaseRecord contextUser, String policyName, BaseRecord actor, BaseRecord resource) {
		return evaluateResourcePolicy(contextUser, policyName, actor, null, resource);
	
	}
	public PolicyResponseType evaluateResourcePolicy(BaseRecord contextUser, String policyName, BaseRecord actor, String accessToken, BaseRecord resource) {
		PolicyType pol = null;
		PolicyRequestType preq = null;
		PolicyResponseType prr = null;
		PolicyEvaluator pe = IOSystem.getActiveContext().getPolicyEvaluator();

		try {
			pol = getResourcePolicy(policyName, actor, accessToken, resource).toConcrete();
			preq = getPolicyRequest(pol, contextUser, actor);
			prr = pe.evaluatePolicyRequest(preq, pol).toConcrete();
		}
		catch(ReaderException | FieldException | ModelNotFoundException | ValueException | ScriptException | IndexException | ModelException e) {
			logger.error(e);
			
		}
		return prr;
	}
	public SystemPermissionEnumType getSystemPermissionFromPolicyName(String name) {
		if(policyNameMap.containsKey(name)) {
			return policyNameMap.get(name);
		}
		return SystemPermissionEnumType.CREATE;
	}
	
	public String getPolicyName(FieldSchema fs, SystemPermissionEnumType spet) {
		return permissionNameMap.get(spet);
	}
	/**
	 * Patterns for a populated foreign field of {@code object}: the read-policy patterns of each linked record,
	 * so that reading the parent also requires being able to read what it links to.
	 * <p>
	 * A linked record whose model declares {@code access.policies.bind} is NOT evaluated as its own resource.
	 * The bind means "my authorization is the authorization of the record I reference" - the same contract
	 * {@link org.cote.accountmanager.security.AuthorizationUtil#canDo} applies at the top level - so the
	 * patterns come from the bound record instead. When the bound record is {@code object} itself (the common
	 * case: a person's {@code contactInformation} references that person), the field adds no constraint at all,
	 * because the enclosing evaluation is already deciding exactly that question. Until 2026-10-07 the bind was
	 * ignored here, so a user entitled to the parent but neither owning the contact record nor holding the field
	 * role was denied the parent whenever the field was projected; that is the gap the
	 * {@code planMost(false, [contactInformation])} filters in {@code AccessPoint} were working around.
	 *
	 * @return the patterns to OR into the field's rule, or {@code null} when every linked record is bound to
	 *         {@code object} itself and the field therefore needs no rule
	 */
	private List<PatternType> getForeignPatterns(BaseRecord actor, SystemPermissionEnumType spet, BaseRecord object, FieldType f, FieldSchema fs){
		List<PatternType> patterns = new ArrayList<>();
		if(spet == SystemPermissionEnumType.DELETE) {
			logger.debug("Skip policy check for deleting object with foreign reference");
		}
		else {
			int depth = foreignPolicyDepth.get();
			if(depth >= MAX_FOREIGN_POLICY_DEPTH) {
				if(trace) {
					logger.info("Skip foreign policy evaluation for " + fs.getName() + " - depth limit reached (" + depth + ")");
				}
				return patterns;
			}
			foreignPolicyDepth.set(depth + 1);
			try {
				List<BaseRecord> objects = new ArrayList<>();
				if(fs.getFieldType() == FieldEnumType.LIST) {
					objects = object.get(f.getName());
				}
				else if(fs.getFieldType() == FieldEnumType.MODEL) {
					objects.add(object.get(f.getName()));
				}
				else {
					logger.error("Unhandled field type: " + fs.getFieldType().toString());
				}
				int boundToEnclosing = 0;
				int considered = 0;
				for(BaseRecord linkedObj : objects) {
					if(linkedObj == null) {
						continue;
					}
					considered++;
					if(!linkedObj.hasField(FieldNames.FIELD_URN) || linkedObj.get(FieldNames.FIELD_URN) == null) {
						reader.populate(linkedObj, RecordUtil.getPossibleFields(linkedObj.getSchema(), PolicyEvaluator.FIELD_POPULATION));
					}

					BaseRecord target = resolveBoundTarget(actor, object, linkedObj);
					if(target == object) {
						boundToEnclosing++;
						if(trace) {
							logger.info(fs.getName() + " is bound to the enclosing " + object.getSchema() + "; no additional pattern");
						}
						continue;
					}

					if(RecordUtil.isIdentityRecord(target)) {
						try {
							PolicyType recPolicy = this.getResourcePolicy(POLICY_SYSTEM_READ_OBJECT, actor, null, target).toConcrete();
							patterns.addAll(recPolicy.getRules().get(0).getPatterns());
						}
						catch(ReaderException e) {
							logger.error(e);
						}
					}
					else {
						logger.debug("Skip " + fs.getName() + " because it does not have an identity value and therefore cannot be checked for system level read access.");
					}
				}
				if(considered > 0 && boundToEnclosing == considered) {
					return null;
				}
			}
			finally {
				foreignPolicyDepth.set(depth);
			}
		}
		return patterns;
	}

	/**
	 * The persisted values of a record's {@code access.policies.bind} fields, read fresh from storage
	 * (uncached, no PBAC) so that an authorization decision is made against where the record IS bound
	 * rather than where a caller's copy says it is bound.
	 *
	 * @return a record holding only the bind fields, or {@code null} when {@code rec} carries no usable
	 *         identity or no such row exists
	 */
	public static BaseRecord readStoredBindFields(BaseRecord rec, ModelAccessPolicyBind bind) {
		if(rec == null || bind == null || bind.getObjectId() == null) {
			return null;
		}
		List<String> fields = new ArrayList<>();
		fields.add(FieldNames.FIELD_ID);
		fields.add(bind.getObjectId());
		if(bind.getObjectSchema() != null) {
			fields.add(bind.getObjectSchema());
		}
		/// Every identity the caller supplied must name the same row: the writer keys its WHERE on
		/// whichever identity field it meets first, so a record carrying a bogus id and a real objectId
		/// must not be authorized through one and written through the other.
		Query q = null;
		if(rec.hasField(FieldNames.FIELD_ID) && rec.get(FieldNames.FIELD_ID) != null && ((long) rec.get(FieldNames.FIELD_ID)) > 0L) {
			q = QueryUtil.createQuery(rec.getSchema(), FieldNames.FIELD_ID, (long) rec.get(FieldNames.FIELD_ID));
		}
		if(rec.hasField(FieldNames.FIELD_OBJECT_ID) && rec.get(FieldNames.FIELD_OBJECT_ID) != null && !((String) rec.get(FieldNames.FIELD_OBJECT_ID)).isEmpty()) {
			if(q == null) {
				q = QueryUtil.createQuery(rec.getSchema(), FieldNames.FIELD_OBJECT_ID, (String) rec.get(FieldNames.FIELD_OBJECT_ID));
			}
			else {
				q.field(FieldNames.FIELD_OBJECT_ID, (String) rec.get(FieldNames.FIELD_OBJECT_ID));
			}
		}
		if(rec.hasField(FieldNames.FIELD_URN) && rec.get(FieldNames.FIELD_URN) != null && !((String) rec.get(FieldNames.FIELD_URN)).isEmpty()) {
			if(q == null) {
				q = QueryUtil.createQuery(rec.getSchema(), FieldNames.FIELD_URN, (String) rec.get(FieldNames.FIELD_URN));
			}
			else {
				q.field(FieldNames.FIELD_URN, (String) rec.get(FieldNames.FIELD_URN));
			}
		}
		if(q == null) {
			return null;
		}
		q.setRequest(RecordUtil.getPossibleFields(rec.getSchema(), fields.toArray(new String[0])));
		q.setCache(false);
		return IOSystem.getActiveContext().getSearch().findRecord(q);
	}

	/** True when {@code requested} carries a bind value (objectId or objectSchema field) that differs from {@code stored}. */
	public static boolean bindDiffers(ModelAccessPolicyBind bind, BaseRecord stored, BaseRecord requested) {
		if(bind == null || stored == null || requested == null) {
			return false;
		}
		return fieldDiffers(bind.getObjectId(), stored, requested) || fieldDiffers(bind.getObjectSchema(), stored, requested);
	}

	private static boolean fieldDiffers(String fieldName, BaseRecord stored, BaseRecord requested) {
		if(fieldName == null || !requested.hasField(fieldName)) {
			return false;
		}
		Object req = requested.get(fieldName);
		if(req == null || (req instanceof Long && ((Long) req) <= 0L) || (req instanceof String && ((String) req).isEmpty())) {
			return false;
		}
		Object cur = (stored.hasField(fieldName) ? stored.get(fieldName) : null);
		return !req.equals(cur);
	}

	/**
	 * Apply a linked record's {@code access.policies.bind}, if it declares one, mirroring
	 * {@code AuthorizationUtil.canDo}: resolve the record named by the bind's objectId / objectSchema fields.
	 *
	 * @return {@code enclosing} when the bind points at the enclosing record itself; the bound record when it
	 *         points elsewhere and is readable by {@code actor}; otherwise {@code linkedObj} unchanged (no bind,
	 *         or an orphan / unreadable binding, which then falls back to the linked record's own policy exactly
	 *         as before).
	 */
	private BaseRecord resolveBoundTarget(BaseRecord actor, BaseRecord enclosing, BaseRecord linkedObj) {
		ModelSchema lms = RecordFactory.getSchema(linkedObj.getSchema());
		ModelAccessPolicyBind bind = Optional.ofNullable(lms)
			.map(ModelSchema::getAccess)
			.map(ModelAccess::getPolicies)
			.map(ModelAccessPolicies::getBind)
			.orElse(null);
		if(bind == null || bind.getObjectId() == null) {
			return linkedObj;
		}
		FieldSchema idfs = lms.getFieldSchema(bind.getObjectId());
		if(idfs == null) {
			logger.warn("Bind on " + linkedObj.getSchema() + " names unknown field " + bind.getObjectId());
			return linkedObj;
		}
		/// For a persisted record the bind values must come from the row, never from the caller's copy:
		/// the caller may be the one asking to change them, and a patch that re-points referenceId at a
		/// record the caller controls would otherwise authorize itself.
		BaseRecord bindSource = linkedObj;
		if(RecordUtil.isIdentityRecord(linkedObj)) {
			bindSource = readStoredBindFields(linkedObj, bind);
			if(bindSource == null) {
				logger.warn("Bound " + linkedObj.getSchema() + " does not exist; no bind target to resolve");
				return linkedObj;
			}
		}

		long lobjId = 0L;
		String objId = null;
		Object idVal = (bindSource.hasField(bind.getObjectId()) ? bindSource.get(bind.getObjectId()) : null);
		if(idVal == null) {
			return linkedObj;
		}
		if("long".equals(idfs.getType())) {
			lobjId = (Long) idVal;
		}
		else {
			objId = idVal.toString();
		}
		String model = bind.getSchema();
		if(bind.getObjectSchema() != null && bindSource.hasField(bind.getObjectSchema()) && bindSource.get(bind.getObjectSchema()) != null) {
			model = bindSource.get(bind.getObjectSchema());
		}
		if(model == null || (lobjId <= 0L && objId == null)) {
			return linkedObj;
		}

		if(enclosing != null && model.equals(enclosing.getSchema())) {
			if(lobjId > 0L && enclosing.hasField(FieldNames.FIELD_ID) && enclosing.get(FieldNames.FIELD_ID) != null && lobjId == (long) enclosing.get(FieldNames.FIELD_ID)) {
				return enclosing;
			}
			if(objId != null && enclosing.hasField(FieldNames.FIELD_OBJECT_ID) && objId.equals(enclosing.get(FieldNames.FIELD_OBJECT_ID))) {
				return enclosing;
			}
		}

		BaseRecord ref = null;
		if(objId != null) {
			ref = IOSystem.getActiveContext().getAccessPoint().findByObjectId(actor, model, objId);
		}
		else {
			ref = IOSystem.getActiveContext().getAccessPoint().findById(actor, model, lobjId);
		}
		if(ref == null) {
			if(trace) {
				logger.info("Bound " + model + " " + (objId != null ? objId : Long.toString(lobjId)) + " behind nested " + linkedObj.getSchema() + " is not readable by the actor or does not exist; falling back to the nested record's own policy");
			}
			return linkedObj;
		}
		return ref;
	}
	
	/**
	 * True when the record(s) linked through foreign field {@code f} carry any non-empty field outside the linked
	 * model's identity and common ({@code query}) fields. A plain followReference:false reference is materialized
	 * with exactly that common shape (name, ownerId, groupId, groupPath, organization - measured 2026-12-11 on
	 * olio.pb.series.style), and that shape is the reference itself. Anything beyond it - a requested
	 * {@code style.description}, or a nested model's wider fields - is the linked record's content.
	 */
	public static boolean carriesReferencedContent(BaseRecord object, FieldType f, FieldSchema fs) {
		if(!fs.isForeign()) {
			return false;
		}
		List<BaseRecord> linked = new ArrayList<>();
		if(fs.getFieldType() == FieldEnumType.LIST) {
			List<BaseRecord> lst = object.get(f.getName());
			if(lst != null) {
				linked.addAll(lst);
			}
		}
		else if(fs.getFieldType() == FieldEnumType.MODEL) {
			BaseRecord lo = object.get(f.getName());
			if(lo != null) {
				linked.add(lo);
			}
		}
		for(BaseRecord lo : linked) {
			if(lo == null || lo.getSchema() == null) {
				continue;
			}
			ModelSchema lms = RecordFactory.getSchema(lo.getSchema());
			if(lms == null) {
				continue;
			}
			Set<String> common = new HashSet<>(Arrays.asList(RecordUtil.getCommonFields(lo.getSchema())));
			for(FieldType lf : lo.getFields()) {
				FieldSchema lfs = lms.getFieldSchema(lf.getName());
				/// Virtual fields (organizationPath) are computed from fields already on the record, so any content
				/// behind them is caught on the source field.
				if(lfs != null && !lfs.isIdentity() && !lfs.isVirtual() && !common.contains(lf.getName()) && !lf.isNullOrEmpty(lo.getSchema())) {
					return true;
				}
			}
		}
		return false;
	}

	/**
	 * List-path counterpart of the {@link #getSchemaRules} followReference:false rule. {@code AccessPoint.list}
	 * authorizes the query shape only, so a projection such as {@code style.description} through a
	 * followReference:false field would return the linked record's content to anyone who can read the parent.
	 * For every result, every followReference:false foreign field whose linked record carries non-identity
	 * content is checked with {@code canRead} on that linked record (canDo copies it, so results are not mutated).
	 *
	 * @return the first non-PERMIT response, or {@code null} when nothing content-bearing was projected or every
	 *         projected linked record was readable
	 */
	public PolicyResponseType authorizeProjectedReferences(BaseRecord contextUser, Query query, QueryResult qr) {
		if(qr == null || qr.getResults() == null || qr.getResults().length == 0) {
			return null;
		}
		AuthorizationUtil authUtil = IOSystem.getActiveContext().getAuthorizationUtil();
		for(BaseRecord rec : qr.getResults()) {
			if(rec == null) {
				continue;
			}
			String model = rec.getSchema() != null ? rec.getSchema() : query.getType();
			ModelSchema ms = RecordFactory.getSchema(model);
			if(ms == null) {
				continue;
			}
			for(FieldType f : rec.getFields()) {
				FieldSchema fs = ms.getFieldSchema(f.getName());
				if(fs == null || !fs.isForeign() || fs.isFollowReference() || !carriesReferencedContent(rec, f, fs)) {
					continue;
				}
				List<BaseRecord> linked = new ArrayList<>();
				if(fs.getFieldType() == FieldEnumType.LIST) {
					List<BaseRecord> lst = rec.get(f.getName());
					linked.addAll(lst);
				}
				else {
					linked.add(rec.get(f.getName()));
				}
				for(BaseRecord lo : linked) {
					if(lo == null) {
						continue;
					}
					PolicyResponseType prr = authUtil.canRead(contextUser, contextUser, lo);
					if(prr == null || prr.getType() != PolicyResponseEnumType.PERMIT) {
						if(prr == null) {
							prr = new PolicyResponseType();
							prr.setType(PolicyResponseEnumType.DENY);
						}
						logger.warn("Projected " + model + "." + f.getName() + " (" + lo.getSchema() + ") is not readable by " + contextUser.get(FieldNames.FIELD_NAME));
						return prr;
					}
				}
			}
		}
		return null;
	}

	public List<BaseRecord> getSchemaRules(BaseRecord actor, SystemPermissionEnumType spet, BaseRecord object){
		List<BaseRecord> rules = new ArrayList<>();
		if(object == null) {
			return rules;
		}
		
		/// Look through the supplied object schema
		/// If it's foreign, or defines a modelAccess, then create a rule that includes a modelAccess pattern for that specific role or permission
		ModelSchema schema = RecordFactory.getSchema(object.getSchema());
		for(int i = 0; i < object.getFields().size(); i++) {
			FieldType f = object.getFields().get(i);
			List<BaseRecord> patterns = new ArrayList<>(); 
			FieldSchema fs = schema.getFieldSchema(f.getName());
			List<String> roles = getSchemaRoles(fs.getAccess(), spet);
			/// A followReference:false field is not followed for authorization - its linked record is treated as
			/// a pointer - but only while it IS just a pointer. If the linked record carries anything beyond its
			/// identity + common fields (because a request projection materialized nested fields through it), the
			/// parent's read discloses the linked record's content, so the linked record's own READ policy applies.
			/// Evaluated before getForeignPatterns populates the linked record with policy fields. READ only: this is
			/// about what a read discloses; CREATE/UPDATE linking semantics for followReference:false are unchanged.
			boolean followed = fs.isForeign() && (fs.isFollowReference()
				|| (spet == SystemPermissionEnumType.READ && carriesReferencedContent(object, f, fs)));
			if(
				(followed || roles.size() > 0)
				&&
				!f.isNullOrEmpty(object.getSchema())
			){
				if(trace) {
					logger.info("Add rule for " + fs.getName());
				}
				if(fs.isForeign()) {
					if(spet == SystemPermissionEnumType.DELETE) {
						logger.debug("Skip policy check for deleting object with foreign reference");
					}
					else {
						if(trace) {
							logger.info("Add " + spet.toString() + " foreign access pattern for " + object.getSchema() + "." + f.getName());
						}
						List<PatternType> foreignPatterns = getForeignPatterns(actor, spet, object, f, fs);
						if(foreignPatterns == null) {
							/// Every linked record is bound (access.policies.bind) to this very object: its access IS this
							/// evaluation, so the field imposes no further rule - including the field roles, which are
							/// only an alternative route to the same answer.
							if(trace) {
								logger.info("Skip rule for " + object.getSchema() + "." + f.getName() + ": bound to the enclosing object");
							}
							continue;
						}
						patterns.addAll(foreignPatterns);
					}
				}
				if(trace) {
					logger.info("Add " + spet.toString() + " " + roles.size() + " roles to access pattern for " + object.getSchema() + "." + f.getName());
				}
				for(String r : roles) {
					if(trace) {
						logger.info("Add " + spet.toString() + " role " + r + " access pattern for " + object.getSchema() + "." + f.getName());
					}
					BaseRecord pattern = getModelAccessPattern(actor, r);
					if(pattern != null) {
						patterns.add(pattern);
					}
				}
				if(patterns.size() > 0) {
					String ruleTemplate = ResourceUtil.getInstance().getRuleResource("genericOr");
					BaseRecord rule = JSONUtil.importObject(ruleTemplate, LooseRecord.class, RecordDeserializerConfig.getUnfilteredModule());
					List<BaseRecord> rpats = rule.get(FieldNames.FIELD_PATTERNS);
					rpats.addAll(patterns);
					rules.add(rule);
				}
			}
			else {
				if(trace) {
					// logger.warn("Ignore sub-schema rule because " + spet.toString() + " " + fs.getName() + " = " + fs.isForeign() + " / " + roles.size() + " / " + f.isNullOrEmpty(object.getModel()));
				}
			}
		}
		return rules;
	}
	
	public List<String> getSchemaRoles(ModelAccess access, SystemPermissionEnumType spet){
		List<String> roles = new ArrayList<>();
		if(access != null && access.getRoles() != null) {
			ModelAccessRoles mar = access.getRoles();
			switch(spet) {
				case CREATE:
					roles = mar.getCreate();
					break;
				case READ:
					roles = mar.getRead();
					break;
				case UPDATE:
					roles = mar.getUpdate();
					break;
				case DELETE:
					roles = mar.getDelete();
					break;
				case EXECUTE:
					roles = mar.getExecute();
					break;
				default:
					break;
			}
		}
		return roles;
	}
	private BaseRecord getModelAccessPattern(BaseRecord actor, String roleName) {
		String accessPattern = ResourceUtil.getInstance().getPatternResource("modelAccess");

		accessPattern = applyResourcePattern(ResourceUtil.getInstance(), factResourceExp, ResourceType.FACT, accessPattern);
		if(!roleName.startsWith("/")) {
			roleName = "/" + roleName;
		}
		accessPattern = applyActorPattern(accessPattern, actor);
		Matcher	m = modelRoleExp.matcher(accessPattern);
		accessPattern = m.replaceAll(roleName);
		
		BaseRecord rec = JSONUtil.importObject(accessPattern, LooseRecord.class, RecordDeserializerConfig.getUnfilteredModule());
		if(rec == null) {
			logger.error("Warning: Failed to parse pattern");
			logger.error(accessPattern);
		}
		return rec;
	}
	public List<BaseRecord> getModelAccessPatternList(BaseRecord actor, SystemPermissionEnumType spet, BaseRecord object) {
		List<BaseRecord> patterns = new ArrayList<>();
		if(object == null) {
			return patterns;
		}
		ModelSchema schema = RecordFactory.getSchema(object.getSchema());
		List<String> roles = getSchemaRoles(schema.getAccess(), spet);
		if(roles.size() > 0) {
			for(String r : roles) {
				BaseRecord pattern = getModelAccessPattern(actor, r);
				if(pattern != null) {
					patterns.add(pattern);
				}
			}
		}
		
		
		return patterns;
	}
	
	private String applyResourcePattern(ResourceUtil resourceUtil, Pattern p, ResourceType recType, String content) {
		String outStr = content;
		Matcher f = p.matcher(outStr);
		while(f.find()) {
			if(f.groupCount() > 0) {
				String recName = f.group(1);
				String str = null;
				if(recType == ResourceType.FACT) {
					str = resourceUtil.getFactResource(recName);
				}
				else if(recType == ResourceType.PATTERN) {
					str = resourceUtil.getPatternResource(recName);
				}
				else if(recType == ResourceType.RULE) {
					str = resourceUtil.getRuleResource(recName);
				}
				if(str == null) {
					str = "${error}";
				}
				outStr = f.replaceFirst(Matcher.quoteReplacement(str));
				f = p.matcher(outStr);
			}
			else {
				logger.error("Error on match: " + f.toMatchResult().toString());
			}
			
		}
		return outStr;

	}

	private String applyPermissionPattern(String contents, String name) {
		
		SystemPermissionEnumType spet = getSystemPermissionFromPolicyName(name);

		Matcher m = permissionExp.matcher(contents);
		String outStr = null;
		if(spet != SystemPermissionEnumType.UNKNOWN) {
			String perm1 = spet.toString();
			outStr = m.replaceAll("\"/" + perm1.substring(0,1) + perm1.toLowerCase().substring(1) + "\"");
		}
		else {
			outStr = m.replaceAll("null");
		}
		return outStr;
	}
	
	private String applyTokenPattern(String contents, String token) {
		Matcher m = tokenExp.matcher(contents);
		String outStr = null;
		if(token != null && token.length() > 0) {
			outStr = m.replaceAll("\"" + token + "\"");
		}
		else {
			outStr = m.replaceAll("null");
		}
		
		m = binaryTokenExp.matcher(outStr);
		if(token != null && token.length() > 0) {
			outStr = m.replaceAll("\"" + BinaryUtil.toBase64Str(token) + "\"");
		}
		else {
			outStr = m.replaceAll("\"\"");
		}
		return outStr;
	}
	
	private String applyActorPattern(String contents, BaseRecord actor) {
		String outStr = contents;
		if(actor.hasField(FieldNames.FIELD_URN)) {
			Matcher m1 = actorExp.matcher(contents);
			String actUrn = actor.get(FieldNames.FIELD_URN);
			outStr = m1.replaceAll(actUrn);
		}
		Matcher m2 = actorTypeExp.matcher(outStr);
		outStr = m2.replaceAll(actor.getSchema());
		
		return outStr;
	}
	
	private String applyResourcePattern(String contents, BaseRecord resource) {
		Matcher m = resourceExp.matcher(contents);
		String outStr = m.replaceAll("null");
		
		m = resourceUrnExp.matcher(outStr);
		String recUrn = null;
		if(resource != null) {
			if(resource.hasField(FieldNames.FIELD_URN)) {
				recUrn = resource.get(FieldNames.FIELD_URN);
			}
			else if(resource.hasField(FieldNames.FIELD_ID) && ((long)resource.get(FieldNames.FIELD_ID)) > 0L) {
				recUrn = Long.toString(resource.get(FieldNames.FIELD_ID));
			}
		}
		outStr = m.replaceAll((recUrn != null ? recUrn : ""));
		
		m = resourceTypeExp.matcher(outStr);
		outStr = m.replaceAll((resource != null ? resource.getSchema() : ""));
		
		return outStr;

	}
	public String getPolicyBase(String resourceName) {
		return getPolicyBase(ResourceUtil.getInstance(), resourceName);
	}
	public String getPolicyBase(ResourceUtil resourceUtil, String resourceName) {
		if(policyBaseMap.containsKey(resourceName)) {
			return policyBaseMap.get(resourceName);
		}
		
		String policyBase = resourceUtil.getPolicyResource(resourceName);
		if(policyBase == null) {
			return null;
		}
		policyBase = applyResourcePattern(resourceUtil, ruleResourceExp, ResourceType.RULE, policyBase);
		policyBase = applyResourcePattern(resourceUtil, patternResourceExp, ResourceType.PATTERN, policyBase);
		policyBase = applyResourcePattern(resourceUtil, factResourceExp, ResourceType.FACT, policyBase);
		
		policyBaseMap.put(resourceName, policyBase);
		
		return policyBase;
	}
	
	/**
	 * Describe an unresolved resource for the "Group could not be found" diagnostic.
	 *
	 * <p>This used to be an inline {@code resource.copyRecord(new String[]{... FIELD_URN ...})
	 * .toFullString()}. {@code copyRecord} returns NULL when the record's model does not define one
	 * of the requested fields, so for anything inheriting {@code common.baseLight} — which has no
	 * {@code urn} — the DIAGNOSTIC ITSELF threw a NullPointerException. That turned an ordinary
	 * authorization outcome on models like {@code olio.narrative} and {@code olio.wearable} into an
	 * uncaught NPE propagating out of {@code AuthorizationUtil.canUpdate}, masking the real
	 * condition (this is the latent defect noted alongside KI-42).
	 *
	 * <p>Asks only for fields the model actually has, and never lets logging throw.
	 */
	private static String describeUnresolvedResource(BaseRecord resource) {
		if(resource == null) {
			return "(null resource)";
		}
		try {
			List<String> present = new ArrayList<>();
			for(String f : new String[] {
					FieldNames.FIELD_ID, FieldNames.FIELD_OBJECT_ID, FieldNames.FIELD_URN,
					FieldNames.FIELD_NAME, FieldNames.FIELD_GROUP_ID, FieldNames.FIELD_GROUP_PATH,
					FieldNames.FIELD_ORGANIZATION_ID, FieldNames.FIELD_ORGANIZATION_PATH
				}) {
				if(resource.hasField(f)) {
					present.add(f);
				}
			}
			BaseRecord copy = resource.copyRecord(present.toArray(new String[0]));
			return resource.getSchema() + " " + (copy != null ? copy.toFullString() : "(copyRecord returned null)");
		}
		catch(Exception e) {
			return resource.getSchema() + " (could not be described: " + e.getMessage() + ")";
		}
	}

	/// Note: actor is for object types other than the contextUser, including other users, persons, and accounts.
	///
	public BaseRecord getResourcePolicy(String name, BaseRecord actor, String token, BaseRecord resource) throws ReaderException {
		return getResourcePolicy(ResourceUtil.getInstance(), name, actor, token, resource);
	}
	
	public BaseRecord getResourcePolicy(ResourceUtil resourceUtil, String name, BaseRecord actor, String token, BaseRecord resource) throws ReaderException {
		String policyBase = getPolicyBase(resourceUtil, name);
		BaseRecord rec = null;
		if(policyBase == null) {
			logger.error("Invalid policy resource name: " + name);
			return rec;
		}

		policyBase = applyActorPattern(policyBase, actor);
		policyBase = applyResourcePattern(policyBase, resource);
		policyBase = applyTokenPattern(policyBase, token);
		policyBase = applyPermissionPattern(policyBase, name);
		
		Matcher m = resourceGroupExp.matcher(policyBase);
		policyBase = m.replaceAll("null");
		
		m = resourceParentExp.matcher(policyBase);
		policyBase = m.replaceAll("null");

		Matcher g = resourceGroupUrnExp.matcher(policyBase);
		
		boolean removeGroupUrn = true;
		boolean removeParentUrn = false;
		
		if(resource != null && g.find()) {
			if(resource.inherits(ModelNames.MODEL_DIRECTORY)) {
				//IOSystem.getActiveContext().getReader().populate(rec, new String[] {FieldNames.FIELD_ID, FieldNames.FIELD_GROUP_ID, FieldNames.FIELD_GROUP_PATH, FieldNames.FIELD_ORGANIZATION_ID});
				BaseRecord grp = null;
				String dbgRoute = null;
				//IOSystem.getActiveContext().getPathUtil().setTrace(true);
				if(resource.hasField(FieldNames.FIELD_GROUP_ID) && ((long)resource.get(FieldNames.FIELD_GROUP_ID)) > 0L) {
					dbgRoute = "Resolve resource by groupId: " + resource.get(FieldNames.FIELD_GROUP_ID);
					grp = reader.read(ModelNames.MODEL_GROUP, (long)resource.get(FieldNames.FIELD_GROUP_ID));
				}
				else if(resource.hasField(FieldNames.FIELD_GROUP_PATH) && resource.get(FieldNames.FIELD_GROUP_PATH) != null) {
					dbgRoute = "Resolve resource by groupPath: " + resource.get(FieldNames.FIELD_GROUP_PATH);
					grp = pathUtil.findPath(null, ModelNames.MODEL_GROUP, resource.get(FieldNames.FIELD_GROUP_PATH), GroupEnumType.DATA.toString().intern(), resource.get(FieldNames.FIELD_ORGANIZATION_ID));
				}

				if(grp != null) {
					policyBase = g.replaceAll((String)grp.get(FieldNames.FIELD_URN));
				}
				else {
					logger.error("Group could not be found");
					logger.error(dbgRoute);
					logger.error(describeUnresolvedResource(resource));
					ErrorUtil.printStackTrace();
				}
				//IOSystem.getActiveContext().getPathUtil().setTrace(false);
			}
			else {
				removeGroupUrn = true;
			}
		}
		else {
			removeGroupUrn = true;
		}
		
		Matcher p = resourceParentUrnExp.matcher(policyBase);
		
		if(resource != null && p.find()) {
			if(resource.inherits(ModelNames.MODEL_PARENT)) {
	
				BaseRecord par = null;
				if(resource.hasField(FieldNames.FIELD_PARENT_ID)) {
					par = reader.read(resource.getSchema(), (long)resource.get(FieldNames.FIELD_PARENT_ID));
				}
				else if(resource.inherits(ModelNames.MODEL_PATH) && resource.hasField(FieldNames.FIELD_PATH)) {
					String path = resource.get(FieldNames.FIELD_PATH);
					if(path != null && path.lastIndexOf("/") > 0) {
						path = path.substring(path.lastIndexOf("/"));
						par = pathUtil.findPath(null, resource.getSchema(), path, null, resource.get(FieldNames.FIELD_ORGANIZATION_ID));
					}
				}
				if(par != null && resource.hasField(FieldNames.FIELD_URN) && !FieldUtil.isNullOrEmpty(par.getSchema(), par.getField(FieldNames.FIELD_URN))) {
					policyBase = p.replaceAll((String)par.get(FieldNames.FIELD_URN));
				}
				else {
					removeParentUrn = true;					
				}
			}
			else {
				removeParentUrn = true;
			}
		}
		
		Matcher e = errorExp.matcher(policyBase);
		if(e.find()) {
			logger.error("Policy contains one or more errors and cannot be processed");
			logger.error(policyBase);
			return null;
		}
		
		rec = JSONUtil.importObject(policyBase, LooseRecord.class, RecordDeserializerConfig.getUnfilteredModule());
		
		if(rec == null) {
			logger.error("Failed to import policy");
			logger.error(policyBase);
			return null;			
		}
		
		SystemPermissionEnumType spet = getSystemPermissionFromPolicyName(name);

		List<BaseRecord> modelPatterns = getModelAccessPatternList(actor, spet, resource);
		if(modelPatterns.size() > 0) {
			List<BaseRecord> rules = rec.get(FieldNames.FIELD_RULES);
			if(rules.size() > 0) {
				List<BaseRecord> patterns = rules.get(0).get(FieldNames.FIELD_PATTERNS);
				patterns.addAll(modelPatterns);
			}
		}

		List<BaseRecord> rules = rec.get(FieldNames.FIELD_RULES);
		
		List<BaseRecord> schemaRules = getSchemaRules(actor, spet, resource);
		if(trace) {
			logger.info("Adding " + schemaRules.size() + " dynamic rules");
		}
		rules.addAll(schemaRules);
		
		if(removeGroupUrn || removeParentUrn || token == null) {
			removeUnusedRules(rules, removeGroupUrn, removeParentUrn, (token == null));
		}

		return rec;
		
	}
	
	public BaseRecord getInferredOwnerPolicyFunction() {
		PolicyType record = JSONUtil.importObject(ResourceUtil.getInstance().getPolicyResource("ownerFunction"), LooseRecord.class, RecordDeserializerConfig.getUnfilteredModule()).toConcrete();
		FactType match = record.getRules().get(0).getPatterns().get(0).getMatch();
		String policyFunction = ResourceUtil.getInstance().getFunctionResource("ownerPolicy");
		if(policyFunction == null) {
			logger.error("Failed to load ownerPolicyFunction.js");
		}
		else {
			match.setSourceData(policyFunction.getBytes());
		}
		return record;
	}

	public BaseRecord getReadPolicy(String urn) {
		PolicyType record = JSONUtil.importObject(ResourceUtil.getInstance().getPolicyResource("readObject"), LooseRecord.class, RecordDeserializerConfig.getUnfilteredModule()).toConcrete();
		FactType match = record.getRules().get(0).getPatterns().get(0).getMatch();
		match.setSourceUrn(urn);
		return record;
	}

	public BaseRecord getAdminPolicy(String urn) {
		PolicyType record = JSONUtil.importObject(ResourceUtil.getInstance().getPolicyResource("adminRole"), LooseRecord.class, RecordDeserializerConfig.getUnfilteredModule()).toConcrete();
		FactType match = record.getRules().get(0).getPatterns().get(0).getMatch();
		match.setSourceUrn(urn);
		return record;
	}
	
	
	private void removeUnusedRules(List<BaseRecord> prules, boolean removeGroupUrn, boolean removeParentUrn, boolean removeToken) {
		for(BaseRecord r : prules) {
			List<BaseRecord> rules = r.get(FieldNames.FIELD_RULES);
			List<BaseRecord> patterns = r.get(FieldNames.FIELD_PATTERNS);
			removeUnusedRules(rules, removeGroupUrn, removeParentUrn, removeToken);
			List<BaseRecord> npatterns = patterns.stream().filter(o -> filterUnusedPattern(o, removeGroupUrn, removeParentUrn, removeToken)).collect(Collectors.toList());
			patterns.clear();
			patterns.addAll(npatterns);
		}
	}
	
	private boolean filterUnusedPattern(BaseRecord pattern, boolean removeGroupUrn, boolean removeParentUrn, boolean removeToken) {
		BaseRecord fact = pattern.get(FieldNames.FIELD_FACT);
		BaseRecord match = pattern.get(FieldNames.FIELD_MATCH);
		return (filterFact(fact, removeGroupUrn, removeParentUrn, removeToken) && filterFact(match, removeGroupUrn, removeParentUrn, removeToken));
	}
	
	private boolean filterFact(BaseRecord fact, boolean removeGroupUrn, boolean removeParentUrn, boolean removeToken) {
		boolean outBool = true;
		if(fact == null) {
			return outBool;
		}
		if(fact.hasField(FieldNames.FIELD_SOURCE_URN)) {
			String fsurn = fact.get(FieldNames.FIELD_SOURCE_URN);
			if(
				fsurn != null && (
						(removeGroupUrn && resourceGroupUrnExp.matcher(fsurn).find())
						||
						(removeParentUrn && resourceParentUrnExp.matcher(fsurn).find())
				)
			) {
				outBool = false;
			}
		}
		if(fact.hasField(FieldNames.FIELD_FACT_DATA_TYPE)) {
			String fdt = fact.get(FieldNames.FIELD_FACT_DATA_TYPE);
			if(removeToken && fdt != null && fdt.equals("token")) {
				outBool = false;
			}
			
		}
		return outBool;
	}
	
	public String printPattern(PatternType pattern, int depth) {
		StringBuilder buff = new StringBuilder();
		StringBuilder baseTabBuff = new StringBuilder();
		for(int i = 0; i < depth; i++) baseTabBuff.append("\t");
		String baseTab = baseTabBuff.toString();
		String tab = baseTab.toString() + "\t";
		String subTab = tab + "\t";
		reader.populate(pattern);
		buff.append(baseTab + "PATTERN " + pattern.getName()+ "\n");
		buff.append(tab + "urn\t" + pattern.getUrn()+ "\n");
		buff.append(tab + "type\t" + pattern.getType()+ "\n");
		buff.append(tab + "order\t" + pattern.get(FieldNames.FIELD_ORDER) + "\n");
		if(pattern.getOperationUrn() != null) buff.append(tab + "operation\t" + pattern.getOperationUrn()+ "\n");
		FactType srcFact = pattern.getFact();
		FactType mFact = pattern.getMatch();
		buff.append(tab + "SOURCE FACT " + (srcFact != null ? srcFact.getName() : "IS NULL")+ "\n");
		if(srcFact != null){
			buff.append(subTab + "urn\t" + srcFact.getUrn()+ "\n");
			buff.append(subTab + "type\t" + srcFact.getFactType()+ "\n");
			buff.append(subTab + "factoryType\t" + srcFact.getModelType() + "\n");
			buff.append(subTab + "sourceUrl\t" + srcFact.getSourceUrl()+ "\n");
			buff.append(subTab + "sourceUrn\t" + srcFact.getSourceUrn()+ "\n");
			buff.append(subTab + "sourceType\t" + srcFact.getSourceType()+ "\n");
			buff.append(subTab + "sourceDataType\t" + srcFact.getSourceDataType().toString()+ "\n");
			buff.append(subTab + "factData\t" + srcFact.getFactData()+ "\n");
		}
		buff.append(tab + "COMPARATOR " + pattern.getComparator()+ "\n");
		buff.append(tab + "MATCH FACT " + (mFact != null ? mFact.getName() : "IS NULL")+ "\n");
		if(mFact != null){
			buff.append(subTab + "urn\t" + mFact.getUrn()+ "\n");
			buff.append(subTab + "type\t" + mFact.getFactType()+ "\n");
			buff.append(subTab + "factoryType\t" + mFact.getModelType()+ "\n");
			buff.append(subTab + "sourceUrl\t" + mFact.getSourceUrl()+ "\n");
			buff.append(subTab + "sourceUrn\t" + mFact.getSourceUrn()+ "\n");
			buff.append(subTab + "sourceType\t" + mFact.getSourceType()+ "\n");
			buff.append(subTab + "sourceDataType\t" + mFact.getSourceDataType().toString()+ "\n");
			buff.append(subTab + "factData\t" + mFact.getFactData()+ "\n");
			if(mFact.getType() == FactEnumType.OPERATION){
				buff.append(subTab + "OPERATION\t" + (mFact.getSourceUrl() != null ? mFact.getSourceUrl() : "IS NULL")+ "\n");
				if(mFact.getSourceUrl() != null){
					try {
						OperationType op = new OperationType(reader.readByUrn(ModelNames.MODEL_OPERATION, mFact.getSourceUrl()));
						buff.append(subTab + "urn\t" + op.getUrn()+ "\n");
						buff.append(subTab + "operationType\t" + op.getType()+ "\n");
						buff.append(subTab + "operation\t" + op.getOperation()+ "\n");
					}
					catch(ReaderException e) {
						logger.error(e);
					}
				}
				
			}
		}
		return buff.toString();
	}
	public String printRule(RuleType rule, int depth) {
		
		reader.populate(rule);
		StringBuilder buff = new StringBuilder();
		StringBuilder baseTabBuff = new StringBuilder();
		for(int i = 0; i < depth; i++) baseTabBuff.append("\t");
		String baseTab = baseTabBuff.toString();
		String tab = baseTab.toString() + "\t";

		buff.append(baseTab + "RULE " + rule.getName()+ "\n");
		buff.append(tab + "urn\t" + rule.getUrn()+ "\n");
		buff.append(tab + "type\t" + rule.getType()+ "\n");
		buff.append(tab + "condition\t" + rule.getCondition()+ "\n");
		buff.append(tab + "order\t" + rule.get(FieldNames.FIELD_ORDER) + "\n");
		
		List<RuleType> rules = rule.getRules();
		for(int p = 0; p < rules.size();p++){
			RuleType crule = rules.get(p);
			buff.append(printRule(crule,depth+1));
		}
		
		List<PatternType> patterns = rule.getPatterns();
		for(int p = 0; p < patterns.size();p++){
			PatternType pattern = patterns.get(p);
			buff.append(printPattern(pattern,depth+1));
		}
		return buff.toString();
	}
	public String printPolicy(PolicyType pol) {
		StringBuilder buff = new StringBuilder();
		reader.populate(pol);
		buff.append("\nPOLICY " + pol.getName()+ "\n");
		buff.append("\turn\t" + pol.getUrn()+ "\n");
		buff.append("\tenabled\t" + pol.getEnabled()+ "\n");
		buff.append("\tcondition\t" + pol.getCondition()+ "\n");
		buff.append("\tcreated\t" + pol.getCreatedDate().toString()+ "\n");
		buff.append("\texpires\t" + pol.getExpiryDate().toString()+ "\n");
		List<RuleType> rules = pol.getRules();
		for(int i = 0; i < rules.size();i++){
			RuleType rule = rules.get(i);
			buff.append(printRule(rule, 1));
		}
		return buff.toString();
	}

	// ── Shared Library Support ─────────────────────────────────────────

	public static final String LIBRARY_POLICIES = "Policies";
	public static final String LIBRARY_RULES = "Rules";
	public static final String LIBRARY_PATTERNS = "Patterns";
	public static final String LIBRARY_FACTS = "Facts";
	public static final String LIBRARY_OPERATIONS = "Operations";
	public static final String LIBRARY_FUNCTIONS = "Functions";

	public static final String LIBRARY_PATH_POLICIES = LibraryUtil.basePath + "/" + LIBRARY_POLICIES;
	public static final String LIBRARY_PATH_RULES = LibraryUtil.basePath + "/" + LIBRARY_RULES;
	public static final String LIBRARY_PATH_PATTERNS = LibraryUtil.basePath + "/" + LIBRARY_PATTERNS;
	public static final String LIBRARY_PATH_FACTS = LibraryUtil.basePath + "/" + LIBRARY_FACTS;
	public static final String LIBRARY_PATH_OPERATIONS = LibraryUtil.basePath + "/" + LIBRARY_OPERATIONS;
	public static final String LIBRARY_PATH_FUNCTIONS = LibraryUtil.basePath + "/" + LIBRARY_FUNCTIONS;

	private static final Map<String, String> LIBRARY_TYPE_MAP = Map.ofEntries(
		Map.entry("policy", LIBRARY_POLICIES),
		Map.entry("rule", LIBRARY_RULES),
		Map.entry("pattern", LIBRARY_PATTERNS),
		Map.entry("fact", LIBRARY_FACTS),
		Map.entry("operation", LIBRARY_OPERATIONS),
		Map.entry("function", LIBRARY_FUNCTIONS)
	);

	public static String resolveLibraryName(String typeKey) {
		return LIBRARY_TYPE_MAP.get(typeKey);
	}

	public static BaseRecord getCreateLibrary(BaseRecord user, String libraryName) {
		LibraryUtil.configureLibraryRootReader(user);
		return LibraryUtil.getCreateSharedLibrary(user, libraryName, true);
	}

	public static BaseRecord findPolicyLibraryDir(BaseRecord user, String name) {
		IOContext ctx = IOSystem.getActiveContext();
		OrganizationContext octx = ctx.getOrganizationContext(user.get(FieldNames.FIELD_ORGANIZATION_PATH), null);
		if (octx == null) {
			return null;
		}
		return ctx.getPathUtil().findPath(octx.getAdminUser(), ModelNames.MODEL_GROUP, LibraryUtil.basePath + "/" + name, GroupEnumType.DATA.toString(), octx.getOrganizationId());
	}

	public static boolean isPolicyLibraryPopulated(BaseRecord user) {
		BaseRecord dir = findPolicyLibraryDir(user, LIBRARY_POLICIES);
		if (dir == null) {
			return false;
		}
		Query q = QueryUtil.createQuery(ModelNames.MODEL_POLICY, FieldNames.FIELD_NAME, "RPG Response Policy");
		q.field(FieldNames.FIELD_GROUP_ID, dir.get(FieldNames.FIELD_ID));
		q.field(FieldNames.FIELD_ORGANIZATION_ID, user.get(FieldNames.FIELD_ORGANIZATION_ID));
		return IOSystem.getActiveContext().getSearch().findRecord(q) != null;
	}

	public static void populatePolicyDefaults(BaseRecord user) {
		IOContext ctx = IOSystem.getActiveContext();
		OrganizationContext octx = ctx.getOrganizationContext(user.get(FieldNames.FIELD_ORGANIZATION_PATH), null);
		if (octx == null) {
			logger.error("Failed to find organization context");
			return;
		}
		BaseRecord adminUser = octx.getAdminUser();

		BaseRecord policyDir = getCreateLibrary(user, LIBRARY_POLICIES);
		BaseRecord ruleDir = getCreateLibrary(user, LIBRARY_RULES);
		BaseRecord patternDir = getCreateLibrary(user, LIBRARY_PATTERNS);
		BaseRecord factDir = getCreateLibrary(user, LIBRARY_FACTS);
		BaseRecord operationDir = getCreateLibrary(user, LIBRARY_OPERATIONS);
		getCreateLibrary(user, LIBRARY_FUNCTIONS);

		if (policyDir == null || ruleDir == null || patternDir == null || factDir == null || operationDir == null) {
			logger.error("Failed to create policy library directories");
			return;
		}

		String[] templateNames = {"rpg", "general", "rpg.bias"};
		for (String templateName : templateNames) {
			createPolicyFromTemplate(adminUser, user, templateName, policyDir, ruleDir, patternDir, factDir, operationDir);
		}
	}

	private static void createPolicyFromTemplate(BaseRecord adminUser, BaseRecord user,
			String templateName, BaseRecord policyDir, BaseRecord ruleDir,
			BaseRecord patternDir, BaseRecord factDir, BaseRecord operationDir) {

		String resourcePath = "olio/llm/policy." + templateName + ".json";
		String json = null;
		try {
			json = ResourceUtil.getInstance().getResource(resourcePath);
		} catch (Exception e) {
			logger.warn("Policy template not found: " + resourcePath);
			return;
		}
		if (json == null || json.isEmpty()) return;

		try {
			com.fasterxml.jackson.databind.ObjectMapper om = new com.fasterxml.jackson.databind.ObjectMapper();
			com.fasterxml.jackson.databind.JsonNode tpl = om.readTree(json);

			String policyName = tpl.has("name") ? tpl.get("name").asText() : templateName;
			String policyDesc = tpl.has("description") ? tpl.get("description").asText() : "";

			/// Check if policy already exists (idempotent)
			Query pq = QueryUtil.createQuery(ModelNames.MODEL_POLICY, FieldNames.FIELD_NAME, policyName);
			pq.field(FieldNames.FIELD_GROUP_ID, policyDir.get(FieldNames.FIELD_ID));
			if (IOSystem.getActiveContext().getSearch().findRecord(pq) != null) {
				return;
			}

			/// Operation records are shared by name across templates (an operation is only its class). Facts and patterns are
			/// per policy ("<policy> - <op> ..."), because their parameters differ between templates: before 2027-01-01 they
			/// were shared by op name too, so a later template found them existing, skipped them and got a rule with none of
			/// them ("General Response Policy" had zero patterns and denied every input; "RPG + Bias" had only its bias four,
			/// without their operations).
			List<BaseRecord> patternRecs = new ArrayList<>();
			if (tpl.has("operations")) {
				for (com.fasterxml.jackson.databind.JsonNode opNode : tpl.get("operations")) {
					String opName = opNode.has("name") ? opNode.get("name").asText() : "unnamed";
					String opClass = opNode.has("operationClass") ? opNode.get("operationClass").asText() : "";
					String opDesc = opNode.has("description") ? opNode.get("description").asText() : "";
					String scoped = policyName + " - " + opName;

					BaseRecord op = createLibraryRecord(adminUser, operationDir, ModelNames.MODEL_OPERATION, opName);
					if (op != null) {
						op.set("operation", opClass);
						op.set(FieldNames.FIELD_DESCRIPTION, opDesc);
						IOSystem.getActiveContext().getAccessPoint().create(adminUser, op);
					}
					BaseRecord fetchedOp = findLibraryRecord(operationDir, ModelNames.MODEL_OPERATION, opName);

					/// The pattern's match (reference) fact carries the operation's parameters; its fact is a PARAMETER fact the
					/// evaluator fills with the content under test. Without both, PolicyEvaluator throws "Pattern fact is null"
					/// and the policy denies every input (hidden until 2027-01-01 while chatConfig policies were matched to a
					/// template by name instead of being evaluated as records).
					String factData = opNode.has("parameters") ? opNode.get("parameters").toString() : "";
					BaseRecord fact = createLibraryRecord(adminUser, factDir, ModelNames.MODEL_FACT, scoped + " Fact");
					if (fact != null) {
						fact.set(FieldNames.FIELD_TYPE, FactEnumType.STATIC.toString());
						if (!factData.isEmpty()) fact.set("factData", factData);
						fact.set(FieldNames.FIELD_DESCRIPTION, "Parameters for " + opName);
						IOSystem.getActiveContext().getAccessPoint().create(adminUser, fact);
					}
					BaseRecord paramFact = createLibraryRecord(adminUser, factDir, ModelNames.MODEL_FACT, scoped + " Param");
					if (paramFact != null) {
						paramFact.set(FieldNames.FIELD_TYPE, FactEnumType.PARAMETER.toString());
						paramFact.set(FieldNames.FIELD_DESCRIPTION, "Content evaluated by " + opName);
						IOSystem.getActiveContext().getAccessPoint().create(adminUser, paramFact);
					}

					BaseRecord pattern = createLibraryRecord(adminUser, patternDir, ModelNames.MODEL_PATTERN, scoped + " Pattern");
					if (pattern != null) {
						pattern.set(FieldNames.FIELD_DESCRIPTION, "Pattern for " + opName);
						pattern.set(FieldNames.FIELD_TYPE, PatternEnumType.OPERATION.toString());
						pattern.set(FieldNames.FIELD_FACT, findLibraryRecord(factDir, ModelNames.MODEL_FACT, scoped + " Param"));
						pattern.set(FieldNames.FIELD_MATCH, findLibraryRecord(factDir, ModelNames.MODEL_FACT, scoped + " Fact"));
						if (fetchedOp != null) pattern.set("operation", fetchedOp);
						IOSystem.getActiveContext().getAccessPoint().create(adminUser, pattern);
					}
					BaseRecord fetchedPt = findLibraryRecord(patternDir, ModelNames.MODEL_PATTERN, scoped + " Pattern");
					if (fetchedPt != null) patternRecs.add(fetchedPt);
				}
			}

			/// Create rule linking all patterns
			BaseRecord rule = createLibraryRecord(adminUser, ruleDir, ModelNames.MODEL_RULE, policyName + " Rule");
			if (rule != null) {
				rule.set(FieldNames.FIELD_DESCRIPTION, "Main rule for " + policyName);
				if (tpl.has("ruleType")) {
					try { rule.set("type", tpl.get("ruleType").asText()); } catch (Exception e) { /* ignore */ }
				}
				if (tpl.has("condition")) {
					try { rule.set("condition", tpl.get("condition").asText()); } catch (Exception e) { /* ignore */ }
				}
				rule.set("patterns", patternRecs);
				IOSystem.getActiveContext().getAccessPoint().create(adminUser, rule);
			}

			/// Fetch the rule back to link to policy
			Query rq = QueryUtil.createQuery(ModelNames.MODEL_RULE, FieldNames.FIELD_NAME, policyName + " Rule");
			rq.field(FieldNames.FIELD_GROUP_ID, ruleDir.get(FieldNames.FIELD_ID));
			BaseRecord fetchedRule = IOSystem.getActiveContext().getSearch().findRecord(rq);

			/// Create policy record
			BaseRecord policy = createLibraryRecord(adminUser, policyDir, ModelNames.MODEL_POLICY, policyName);
			if (policy != null) {
				policy.set(FieldNames.FIELD_DESCRIPTION, policyDesc);
				policy.set("enabled", true);
				if (tpl.has("condition")) {
					try { policy.set("condition", tpl.get("condition").asText()); } catch (Exception e) { /* ignore */ }
				}
				if (fetchedRule != null) {
					List<BaseRecord> policyRules = new ArrayList<>();
					policyRules.add(fetchedRule);
					policy.set("rules", policyRules);
				}
				IOSystem.getActiveContext().getAccessPoint().create(adminUser, policy);
				logger.info("Created library policy: " + policyName);
			}

		} catch (Exception e) {
			logger.error("Failed to create policy from template '" + templateName + "': " + e.getMessage(), e);
		}
	}

	private static BaseRecord findLibraryRecord(BaseRecord libDir, String modelName, String name) {
		Query q = QueryUtil.createQuery(modelName, FieldNames.FIELD_NAME, name);
		q.field(FieldNames.FIELD_GROUP_ID, libDir.get(FieldNames.FIELD_ID));
		q.setCache(false);
		return IOSystem.getActiveContext().getSearch().findRecord(q);
	}

	private static BaseRecord createLibraryRecord(BaseRecord adminUser, BaseRecord libDir, String modelName, String name) {
		Query q = QueryUtil.createQuery(modelName, FieldNames.FIELD_NAME, name);
		q.field(FieldNames.FIELD_GROUP_ID, libDir.get(FieldNames.FIELD_ID));
		if (IOSystem.getActiveContext().getSearch().findRecord(q) != null) {
			return null;
		}
		try {
			ParameterList plist = ParameterList.newParameterList(FieldNames.FIELD_PATH, libDir.get("path"));
			plist.parameter(FieldNames.FIELD_NAME, name);
			return IOSystem.getActiveContext().getFactory().newInstance(modelName, adminUser, null, plist);
		} catch (FactoryException e) {
			logger.error("Failed to create library record '" + name + "' (" + modelName + "): " + e.getMessage());
			return null;
		}
	}
}
