package org.cote.accountmanager.client;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.cote.accountmanager.exceptions.FactoryException;
import org.cote.accountmanager.exceptions.FieldException;
import org.cote.accountmanager.exceptions.ModelNotFoundException;
import org.cote.accountmanager.exceptions.ReaderException;
import org.cote.accountmanager.exceptions.ValueException;
import org.cote.accountmanager.exceptions.WriterException;
import org.cote.accountmanager.io.IOContext;
import org.cote.accountmanager.io.IOSystem;
import org.cote.accountmanager.io.Query;
import org.cote.accountmanager.io.QueryResult;
import org.cote.accountmanager.io.QueryUtil;
import org.cote.accountmanager.model.field.FieldType;
import org.cote.accountmanager.objects.generated.PolicyResponseType;
import org.cote.accountmanager.record.BaseRecord;
import org.cote.accountmanager.record.RecordFactory;
import org.cote.accountmanager.schema.FieldNames;
import org.cote.accountmanager.schema.ModelNames;
import org.cote.accountmanager.schema.type.ActionEnumType;
import org.cote.accountmanager.schema.type.OperationResponseEnumType;
import org.cote.accountmanager.schema.type.PolicyResponseEnumType;
import org.cote.accountmanager.schema.type.ResponseEnumType;
import org.cote.accountmanager.util.AuditUtil;
import org.cote.accountmanager.util.FieldLockUtil;
import org.cote.accountmanager.util.FieldUtil;
import org.cote.accountmanager.util.GroupExportUtil;
import org.cote.accountmanager.util.PageIndexUtil;
import org.cote.accountmanager.util.ParameterUtil;
import org.cote.accountmanager.util.RecordUtil;
import org.cote.accountmanager.util.VectorUtil;
import org.cote.accountmanager.util.VectorUtil.ChunkEnumType;

public class AccessPoint {
	public static final Logger logger = LogManager.getLogger(AccessPoint.class);
	private boolean permitBulkContainerApproval = false;
	private int maximumBatchSize = 2000;
	
	/// If no authorization policies are applied, then is the decision to reject or accept.
	/// This is obviously an issue to resolve.
	private boolean itsAllGood = true;
	
	private IOContext context = null;
	
	public AccessPoint(IOContext context) {
		this.context = context; 
	}
	
	
	
	public boolean isPermitBulkContainerApproval() {
		return permitBulkContainerApproval;
	}



	public void setPermitBulkContainerApproval(boolean permitBulkContainerApproval) {
		this.permitBulkContainerApproval = permitBulkContainerApproval;
	}



	public int countMembers(BaseRecord user, BaseRecord container, String model, BaseRecord effect) {
		Query q = QueryUtil.createQuery(model);
		q.filterParticipation(container, null, model, effect);
		return count(user, q);
	}
	
	public List<BaseRecord> listMembers(BaseRecord user, BaseRecord container, String model, BaseRecord effect, long startIndex, int recordCount) {
		Query q = QueryUtil.createQuery(model);
		q.filterParticipation(container, null, model, effect);
		q.setRequestRange(startIndex, recordCount);
		q.planCommon(false);
		QueryResult qr = list(user, q);
		if(qr == null) {
			return new ArrayList<>();
		}

		return Arrays.asList(qr.getResults());
	}
	
	public boolean isMember(BaseRecord user, BaseRecord object, BaseRecord actor) {
		return isMember(user, object, actor, false);
	}
	public boolean isMember(BaseRecord user, BaseRecord object, BaseRecord actor, boolean browseHierarchy) {
		ActionEnumType aet = ActionEnumType.READ;
		BaseRecord audit = AuditUtil.startAudit(user, aet, user, object);
		boolean outBool = false;
		PolicyResponseType prr2 = IOSystem.getActiveContext().getAuthorizationUtil().canRead(user, user, actor);
		if(prr2.getType() != PolicyResponseEnumType.PERMIT) {
			AuditUtil.closeAudit(audit, prr2, "Not authorized to read actor");
		}
		else {
			PolicyResponseType prr = IOSystem.getActiveContext().getAuthorizationUtil().canRead(user, user, object);
			if(prr.getType() == PolicyResponseEnumType.PERMIT) {
				outBool = IOSystem.getActiveContext().getMemberUtil().isMember(actor, object, null, browseHierarchy);
				if(outBool) {
					AuditUtil.closeAudit(audit, prr, null);	
				}
			}
			else {
				AuditUtil.closeAudit(audit, prr2, "Not authorized to read object");	
			}
		}
		
		return outBool;
	}
	public boolean member(BaseRecord user, BaseRecord object, BaseRecord actor, BaseRecord effect, boolean enable) {
		return member(user, object, null, actor, effect, enable);
	}
	public boolean member(BaseRecord user, BaseRecord object, String fieldName, BaseRecord actor, BaseRecord effect, boolean enable) {
		ActionEnumType aet = ActionEnumType.MODIFY;
		BaseRecord audit = AuditUtil.startAudit(user, aet, user, object);
		boolean outBool = false;
		PolicyResponseType prr2 = IOSystem.getActiveContext().getAuthorizationUtil().canRead(user, user, actor);
		if(prr2.getType() != PolicyResponseEnumType.PERMIT) {
			AuditUtil.closeAudit(audit, prr2, "Not authorized to read actor");
		}
		else {
			PolicyResponseType prr = IOSystem.getActiveContext().getAuthorizationUtil().canUpdate(user, user, object);
			if(prr.getType() == PolicyResponseEnumType.PERMIT) {
				outBool = IOSystem.getActiveContext().getMemberUtil().member(user, object, fieldName, actor, effect, enable);
				if(outBool) {
					AuditUtil.closeAudit(audit, prr, null);	
				}
				else {
					AuditUtil.closeAudit(audit, ResponseEnumType.INVALID, "No change made");
				}
			}
			else {
				AuditUtil.closeAudit(audit, prr2, "Not authorized to update object");	
			}
		}
		
		return outBool;
	}

	/// Update semantics: locked only if a locked field is PRESENT on the record being written.
	public boolean isLocked(BaseRecord contextUser, BaseRecord object) {
		List<String> fields = FieldLockUtil.getFieldLocks(contextUser, object);
		List<FieldType> locked = object.getFields().stream().filter(f -> fields.contains(f.getName())).collect(Collectors.toList());
		return (locked.size() > 0);
	}
	/// Delete semantics: locked if ANY enabled lock exists on the record, whatever the projection carries.
	public boolean hasFieldLocks(BaseRecord contextUser, BaseRecord object) {
		if(!object.hasField(FieldNames.FIELD_ID) || ((long)object.get(FieldNames.FIELD_ID)) <= 0L) {
			return false;
		}
		return FieldLockUtil.getFieldLocks(contextUser, object).size() > 0;
	}
	public int create(BaseRecord contextUser, BaseRecord[] objects) {
		return update(contextUser, objects);
	}
	public int create(BaseRecord contextUser, BaseRecord[] objects, boolean permitBulkApproval) {
		return update(contextUser, objects, permitBulkApproval);
	}
	
	public int update(BaseRecord contextUser, BaseRecord[] objects) {
		return update(contextUser, objects, permitBulkContainerApproval);
	}
	
	public int update(BaseRecord contextUser, BaseRecord[] objects, boolean permitBulkApproval) {
		BaseRecord outObj = null;
		if(objects.length == 0) {
			return 0;
		}
		BaseRecord firstObject = objects[0];
		ActionEnumType aet = ActionEnumType.ADD;
		if(RecordUtil.isIdentityRecord(firstObject)) {
			aet = ActionEnumType.MODIFY;
		}


		List<BaseRecord> records = new ArrayList<>();

		/// permitBulkContainerApproval will stash the first approval for a model type at the container level, and skip checking individual authorizations for remaining items
		/// this will improve performance on large data loads, but at the risk of unintentionally allowing or denying bulk operations that might otherwise evaluate differently
		///
		Map<String, PolicyResponseType> containerSet = new HashMap<>();
		int writeCount = 0;
		for(BaseRecord obj : objects) {
			BaseRecord audit = AuditUtil.startAudit(contextUser, aet, contextUser, obj);

			PolicyResponseType prr = null;
			
			String setKey = null;
			
			boolean hideClose = false;
			if(permitBulkApproval) {
				
				long setId = 0L;
				boolean useParent = false;
				if(obj.inherits(ModelNames.MODEL_PARENT) && !FieldUtil.isNullOrEmpty(obj.getSchema(), obj.getField(FieldNames.FIELD_PARENT_ID))) {
					setId = obj.get(FieldNames.FIELD_PARENT_ID);
					setKey = obj.getSchema() + "-parent-" + aet.toString() + "-" + Long.toString(setId);
					useParent = true;
					
				}
				else if(obj.inherits(ModelNames.MODEL_DIRECTORY) && !FieldUtil.isNullOrEmpty(obj.getSchema(), obj.getField(FieldNames.FIELD_GROUP_ID))) {
					setId = obj.get(FieldNames.FIELD_GROUP_ID);
					setKey = obj.getSchema() + "-group-" + aet.toString() + "-" + Long.toString(setId);
					
				}
				if(setKey != null) {
					if(!containerSet.containsKey(setKey)) {
						if(IOSystem.getActiveContext().getPolicyUtil().isTrace()) {
							logger.warn("Find - " + (useParent ? obj.getSchema() : ModelNames.MODEL_GROUP) + " " + setId);
						}
						BaseRecord cont = findById(contextUser, (useParent ? obj.getSchema() : ModelNames.MODEL_GROUP), setId);
						if(cont != null) {
							prr = IOSystem.getActiveContext().getAuthorizationUtil().canUpdate(contextUser, contextUser, cont);
							containerSet.put(setKey, prr);
							if(IOSystem.getActiveContext().getPolicyUtil().isTrace()) {
								logger.warn("Container-level bulk approval will be used for " + setKey);
							}
						}
						else {
							logger.warn("Failed to read container: falling out of bulk approval");
							permitBulkApproval = false;
						}
					}
					else {
						prr = containerSet.get(setKey);
						hideClose = true;
					}
				}
				else {
					logger.warn("Model " + obj.getSchema() + " not able to use bulk approvals");
					// permitBulkApproval = false;
				}
			}

			if(aet == ActionEnumType.MODIFY) {
				if(isLocked(contextUser, obj)) {
					AuditUtil.closeAudit(audit, ResponseEnumType.DENY, "One or more fields are locked");
					continue;
				}
				if(prr == null) {
					prr = IOSystem.getActiveContext().getAuthorizationUtil().canUpdate(contextUser, contextUser, obj);
				}
			}
			else if(prr == null){
				prr = IOSystem.getActiveContext().getAuthorizationUtil().canCreate(contextUser, contextUser, obj);
			}

			if(prr.getType() == PolicyResponseEnumType.PERMIT) {
				// records.add(obj.copyRecord());
				records.add(obj);
				if(!hideClose) {
					AuditUtil.closeAudit(audit, ResponseEnumType.PERMIT, null);
				}
			}
			else {
				if(!hideClose) {
					AuditUtil.closeAudit(audit, prr, null);
				}
			}
			if(records.size() >= maximumBatchSize) {
				writeCount += context.getRecordUtil().updateRecords(records.toArray(new BaseRecord[0]));
				// logger.info("Send batch: " + records.size() + "/" + writeCount +" of " + objects.length);
				records.clear();
			}
		}
		if(records.size() > 0) {
			writeCount += context.getRecordUtil().updateRecords(records.toArray(new BaseRecord[0]));
			// logger.info("Send batch: " + records.size() + "/" + writeCount +" of " + objects.length);
			records.clear();
		}

		return writeCount;
	}
	
	
	public BaseRecord update(BaseRecord contextUser, BaseRecord object) {
		BaseRecord outObj = null;
		BaseRecord cobj = object;
		
		ActionEnumType aet = ActionEnumType.ADD;
		if(RecordUtil.isIdentityRecord(cobj)) {
			aet = ActionEnumType.MODIFY;
		}

		BaseRecord audit = AuditUtil.startAudit(contextUser, aet, contextUser, cobj);

		PolicyResponseType prr = null;
		if(aet == ActionEnumType.MODIFY) {
			if(isLocked(contextUser, object)) {
				AuditUtil.closeAudit(audit, ResponseEnumType.DENY, "One or more fields are locked");
				return outObj;
			}

			prr = IOSystem.getActiveContext().getAuthorizationUtil().canUpdate(contextUser, contextUser, cobj);
		}
		else {
			prr = IOSystem.getActiveContext().getAuthorizationUtil().canCreate(contextUser, contextUser, cobj);
		}
		if(prr.getType() == PolicyResponseEnumType.PERMIT) {
			if(
				(aet == ActionEnumType.MODIFY && context.getRecordUtil().updateRecord(cobj))
				||
				(aet == ActionEnumType.ADD && context.getRecordUtil().createRecord(cobj))
			) {
				AuditUtil.closeAudit(audit, ResponseEnumType.PERMIT, null);
				outObj = cobj;
			}
			else {
				AuditUtil.closeAudit(audit, ResponseEnumType.INVALID, "Failed to " + (aet.toString().toLowerCase()) + " record");
			}
		}
		else {
			AuditUtil.closeAudit(audit, prr, null);
		}
		return outObj;
	}
	
	public BaseRecord create(BaseRecord contextUser, BaseRecord object) {
		return update(contextUser, object);
	}
	
	public boolean delete(BaseRecord contextUser, BaseRecord object) {
		boolean outBool = false;

		ActionEnumType aet = ActionEnumType.DELETE;
		BaseRecord audit = AuditUtil.startAudit(contextUser, aet, contextUser, object);
		if(contextUser == null || object == null) {
			AuditUtil.closeAudit(audit, ResponseEnumType.INVALID, "One or more required parameters was null");
			return outBool;
			
		}
		/// Any enabled lock blocks deletion, not only locks on fields the caller's record happens to carry:
		/// deletion destroys every field, and callers routinely pass identity-only records (REST DELETE
		/// projects id/objectId/urn/groupId/organizationId - none of which can be locked), so the
		/// present-fields check isLocked() uses for updates would never fire here.
		if(hasFieldLocks(contextUser, object)) {
			AuditUtil.closeAudit(audit, ResponseEnumType.DENY, "One or more fields are locked");
			return outBool;
		}

		PolicyResponseType prr = IOSystem.getActiveContext().getAuthorizationUtil().canDelete(contextUser, contextUser, object);
		if(prr.getType() == PolicyResponseEnumType.PERMIT) {
			if(context.getRecordUtil().deleteRecord(object)) {
				AuditUtil.closeAudit(audit, ResponseEnumType.PERMIT, null);
				outBool = true;
			}
			else {
				AuditUtil.closeAudit(audit, ResponseEnumType.INVALID, "Failed to delete record");
			}
		}
		else {
			AuditUtil.closeAudit(audit, prr, null);
		}
		return outBool;
		
	}
	
	public boolean delete(BaseRecord contextUser, Query query) {
		boolean outBool = false;

		ActionEnumType aet = ActionEnumType.DELETE;

		BaseRecord audit = AuditUtil.startAudit(contextUser, aet, contextUser, null);
		PolicyResponseType prr = null;

		if(contextUser == null || query == null) {
			AuditUtil.closeAudit(audit, ResponseEnumType.INVALID, "One or more required parameters was null");
			return outBool;
		}

		if((prr = authorizeQuery(contextUser, query)) == null || prr.getType() != PolicyResponseEnumType.PERMIT) {
			String emsg = "One or more query fields were not or could not be authorized: " + query.key();
			logger.error(emsg);
			if(prr != null) {
				logger.error(prr.toFullString());
			}
			
			AuditUtil.closeAudit(audit, prr, emsg);
			return false;
		}
		
		/// Delete-by-query is all-or-nothing. The query shape above only proves the caller may SEARCH
		/// this shape; deletion is decided per matched record, exactly as delete(user, object) does,
		/// and a single locked or unauthorized match denies the whole batch so a query can never be used
		/// to slip a record past the per-record gate. The matches are materialized with their common
		/// fields (identity + owner/group/organization) so canDelete has a concrete record to evaluate,
		/// and the writer is driven per record (not writer.delete(Query)) so nothing matched AFTER this
		/// evaluation is deleted and the per-record cache invalidation still runs.
		Query dq = new Query(query.copyRecord());
		dq.setRequest(RecordUtil.getCommonFields(dq.getType()));
		dq.setCache(false);
		dq.setRequestRange(0L, 0);
		QueryResult qr = search(contextUser, dq);
		AuditUtil.query(audit, dq.key());
		if(qr == null || qr.getCount() == 0) {
			AuditUtil.closeAudit(audit, ResponseEnumType.INVALID, "No records matched the query");
			return false;
		}
		BaseRecord[] matches = qr.getResults();
		for(BaseRecord match : matches) {
			/// Any enabled lock on the record blocks deletion: deleting destroys every field, including
			/// the locked one, whether or not the projection happened to carry it.
			if(FieldLockUtil.getFieldLocks(contextUser, match).size() > 0) {
				AuditUtil.auditResource(audit, match);
				AuditUtil.closeAudit(audit, ResponseEnumType.DENY, "One or more fields are locked");
				return false;
			}
			PolicyResponseType dprr = IOSystem.getActiveContext().getAuthorizationUtil().canDelete(contextUser, contextUser, match);
			if(dprr == null || dprr.getType() != PolicyResponseEnumType.PERMIT) {
				AuditUtil.auditResource(audit, match);
				AuditUtil.closeAudit(audit, dprr, "Not authorized to delete one or more matched records");
				return false;
			}
		}
		int deleted = 0;
		for(BaseRecord match : matches) {
			if(context.getRecordUtil().deleteRecord(match)) {
				deleted++;
			}
			else {
				logger.error("Failed to delete " + match.getSchema() + " #" + match.get(FieldNames.FIELD_ID));
			}
		}
		if(deleted == matches.length) {
			AuditUtil.closeAudit(audit, ResponseEnumType.PERMIT, "Deleted " + deleted + " record(s)");
			outBool = true;
		}
		else {
			AuditUtil.closeAudit(audit, ResponseEnumType.INVALID, "Deleted " + deleted + " of " + matches.length + " matched record(s)");
		}
		return outBool;
	}
	
	/// KI-36: a caller-supplied model name that resolves to no schema (e.g. the literal string
	/// "undefined" sent by a buggy client) used to reach RecordUtil.getCommonFields, whose
	/// `ms.getQuery()` dereferences the null ModelSchema and throws a raw NullPointerException all
	/// the way out to the default exception mapper as a 500. Treat it as the bad input it is:
	/// same INVALID audit + null return as a null model name, so every caller (REST or otherwise)
	/// gets one predictable "not resolvable" signal instead of a stack trace.
	public static boolean isResolvableModel(String model) {
		return model != null && RecordFactory.getSchema(model) != null;
	}

	public BaseRecord findByObjectId(BaseRecord contextUser, String model, String objectId) {
		if(!isResolvableModel(model) || objectId == null) {
			failAudit(ActionEnumType.READ, ResponseEnumType.INVALID, contextUser, null, null, "Invalid model or objectId");
			return null;
		}
		return find(contextUser, QueryUtil.createQuery(model, FieldNames.FIELD_OBJECT_ID, objectId));
	}

	public BaseRecord findById(BaseRecord contextUser, String model, long id) {
		if(!isResolvableModel(model) || id <= 0L) {
			failAudit(ActionEnumType.READ, ResponseEnumType.INVALID, contextUser, null, null, "Invalid model or id");
			return null;
		}
		return find(contextUser, QueryUtil.createQuery(model, FieldNames.FIELD_ID, id));
	}

	public BaseRecord findByUrn(BaseRecord contextUser, String model, String urn) {
		if(!isResolvableModel(model) || urn == null) {
			failAudit(ActionEnumType.READ, ResponseEnumType.INVALID, contextUser, contextUser, null, "Invalid model or urn");
			return null;
		}
		return find(contextUser, QueryUtil.createQuery(model, FieldNames.FIELD_URN, urn));
	}
	
	public BaseRecord find(BaseRecord contextUser, String model, String path, String type) {
		return makeFind(contextUser, model, path, type, false);
	}
	
	public BaseRecord make(BaseRecord contextUser, String model, String path, String type) {
		return makeFind(contextUser, model, path, type, true);
	}
	
	protected BaseRecord makeFind(BaseRecord contextUser, String model, String path, String type, boolean make) {

		BaseRecord rec = null;
		ActionEnumType aet = ActionEnumType.READ;
		BaseRecord audit = AuditUtil.startAudit(contextUser, aet, contextUser, null);
		AuditUtil.query(audit, model + " " + path + " " + type + " in " + contextUser.get(FieldNames.FIELD_ORGANIZATION_ID));
		BaseRecord chkRec = null;
		if(!make) {
			chkRec = IOSystem.getActiveContext().getPathUtil().findPath(contextUser, model, path, type, contextUser.get(FieldNames.FIELD_ORGANIZATION_ID));
		}
		else {
			chkRec = IOSystem.getActiveContext().getPathUtil().makePath(contextUser, model, path, type, contextUser.get(FieldNames.FIELD_ORGANIZATION_ID));
		}
		if(chkRec != null) {
			
			PolicyResponseType prr = IOSystem.getActiveContext().getAuthorizationUtil().canRead(contextUser, contextUser, chkRec);
			if(prr.getType() == PolicyResponseEnumType.PERMIT) {
				AuditUtil.auditResource(audit, chkRec);
				rec = chkRec;
			}
			AuditUtil.closeAudit(audit, prr, null);
		}
		else {
			// failAudit(aet, ResponseEnumType.INVALID, contextUser, contextUser, null, "No results");
			AuditUtil.closeAudit(audit, ResponseEnumType.INVALID, "No results");
		}

		return rec;
	}

	public BaseRecord find(BaseRecord contextUser, Query query) {
		BaseRecord rec = null;
		ActionEnumType aet = ActionEnumType.READ;
		BaseRecord audit = AuditUtil.startAudit(contextUser, aet, contextUser, null);
		PolicyResponseType prr = null;
		
		
		if(query.getRequest().size() == 0) {
			query.setRequest(RecordUtil.getCommonFields(query.getType()));
		}
		
		if((prr = authorizeQuery(contextUser, query)) == null || prr.getType() != PolicyResponseEnumType.PERMIT) {
			String emsg = "One or more query fields were not or could not be authorized: " + query.key();
			logger.error(emsg);
			// logger.error(query.toFullString());
			if(prr != null) {
				logger.error(prr.toFullString());
			}
			
			AuditUtil.closeAudit(audit, prr, emsg);
			return rec;
		}
		QueryResult qr = search(contextUser, query);
		AuditUtil.query(audit, query.key());
		if(qr != null && qr.getCount() > 0) {
			BaseRecord chkRec = qr.getResults()[0];
			AuditUtil.auditResource(audit, rec);
			/// Evaluating authorization on the object will
			if(IOSystem.getActiveContext().getPolicyUtil().isTrace()) {
				logger.warn(chkRec.toFullString());
			}
			prr = IOSystem.getActiveContext().getAuthorizationUtil().canRead(contextUser, contextUser, chkRec);
			
			if(prr.getType() == PolicyResponseEnumType.PERMIT) {
				rec = chkRec;
			}
			AuditUtil.closeAudit(audit, prr, null);
		}
		else {
			AuditUtil.closeAudit(audit, ResponseEnumType.INVALID, "No results");
		}

		return rec;
	}

	protected <T> Query getIdQuery(BaseRecord contextUser, String model, String identityField, T identityValue) {
		Query q = QueryUtil.createQuery(model, identityField, identityValue);
		q.setRequest(new String[] {FieldNames.FIELD_ID, FieldNames.FIELD_URN, FieldNames.FIELD_ORGANIZATION_ID});
		return q;
	}
	public BaseRecord findByNameInGroup(BaseRecord contextUser, String model, long groupId, String name) {
		return findByNameInHierarchy(contextUser, FieldNames.FIELD_GROUP_ID, groupId, model, name, null);
	}
	public BaseRecord findByNameInParent(BaseRecord contextUser, String model, long parentId, String name, String type) {
		return findByNameInHierarchy(contextUser, FieldNames.FIELD_PARENT_ID, parentId, model, name, type);
	}
	
	public BaseRecord findByNameInGroup(BaseRecord contextUser, String model, String groupObjectId, String name) {
		Query groupq = getIdQuery(contextUser, ModelNames.MODEL_GROUP, FieldNames.FIELD_OBJECT_ID, groupObjectId);
		/// Read the group without checking access because the user may have access the object, while not having access to the parent group
		///
		//BaseRecord group = find(contextUser, groupq);
		BaseRecord group = null;
		QueryResult qr = search(contextUser, groupq);
		if(qr != null && qr.getResults().length > 0) {
			group = qr.getResults()[0];
		}
		BaseRecord rec = null;
		if(group != null) {
			rec = findByNameInHierarchy(contextUser, group, FieldNames.FIELD_GROUP_ID, model, name, null);
		}
		else {
			logger.error("Failed to find group: " + groupObjectId);
		}
		return rec;
	}
	
	public BaseRecord findByNameInParent(BaseRecord contextUser, String model, String parentObjectId, String name, String type) {
		BaseRecord parent = findByObjectId(contextUser, model, parentObjectId);
		BaseRecord rec = null;
		if(parent != null) {
			rec = findByNameInHierarchy(contextUser, parent, FieldNames.FIELD_PARENT_ID, model, name, type);
		}
		else {
			logger.error("Failed to find parent: " + parentObjectId);
		}
		return rec;
	}
	
	private BaseRecord findByNameInHierarchy(BaseRecord contextUser, BaseRecord parent, String hierarchyFieldName, String model, String name, String type) {
		return findByNameInHierarchy(contextUser, hierarchyFieldName, (long)parent.get(FieldNames.FIELD_ID), model, name, type);
	}
	private <T> BaseRecord findByNameInHierarchy(BaseRecord contextUser, String hierarchyFieldName, T hierarchyFieldValue, String model, String name, String type) {
		Query query = QueryUtil.createQuery(model, hierarchyFieldName, hierarchyFieldValue);
		query.field(FieldNames.FIELD_NAME, name);
		if(type != null) {
			query.field(FieldNames.FIELD_TYPE, type);
		}
		return find(contextUser, query);
	}
	


	
	private QueryResult search(BaseRecord contextUser, Query query) {
		QueryResult qr = null;
		try {
			query.setContextUser(contextUser);
			if(!query.hasField(FieldNames.FIELD_ORGANIZATION_ID)) {
				query.field(FieldNames.FIELD_ORGANIZATION_ID, contextUser.get(FieldNames.FIELD_ORGANIZATION_ID));
			}
			qr = IOSystem.getActiveContext().getSearch().find(query);
		} catch (ReaderException e) {
			logger.error(e);
		}
		return qr;
	}
	
	
	/// COUNT and LIST - 
	///		The AccountManager 5 security model was to restrict lists to the parent or group, or (in 6) use a very elaborate dynamic sql statement to evaluate the authorization rules
	///		A special set of functions are written for PostgreSQL to handle this.  However, while testing directly against a file-based or H2-based persistence layer, I want to avoid the tight coupling before
	///		the general approach is nailed down.  Because I wanted AM 7 to be primarily PBAC at the core, authorization decisions should follow the policy
	///		At the moment, the count and list methods inspect the query and dynamically assemble a policy based on what is being requested, so that at least one policy check becomes required to perform the action
	///		When trying to view models and including the foreign column reference in a single result, the policy will expand to include that reference, so the context user must have entitlement to that object
	///		The model can explicitly define roles by system permission (create, read, update, delete, execute) at the model and field level.  For example, to allow a user in the AccountUserReadersRole to read another user, the user model defines that access at the model level, as well as on the two foreign key properties so that the user is able to read them.
	///
	public int count(BaseRecord contextUser, Query query) {

		ActionEnumType aet = ActionEnumType.READ;
		BaseRecord audit = AuditUtil.startAudit(contextUser, aet, contextUser, null);
		//query.field(FieldNames.FIELD_ORGANIZATION_ID, null)
		AuditUtil.query(audit, query.key());
		PolicyResponseType prr = null;
		if((prr = authorizeQuery(contextUser, query)) == null || prr.getType() != PolicyResponseEnumType.PERMIT) {
			AuditUtil.closeAudit(audit, prr, "One or more query fields were not or could not be authorized: " + query.key());
			return 0;
		}
		int count = IOSystem.getActiveContext().getSearch().count(query);
		AuditUtil.closeAudit(audit, ResponseEnumType.PERMIT, null);

		return count;
	}	
	public QueryResult list(BaseRecord contextUser, Query query) {
		QueryResult qr = null;
		ActionEnumType aet = ActionEnumType.READ;
		BaseRecord audit = AuditUtil.startAudit(contextUser, aet, contextUser, null);
		AuditUtil.query(audit, query.key());
		PolicyResponseType prr = null;
		if((prr = authorizeQuery(contextUser, query)) == null || prr.getType() != PolicyResponseEnumType.PERMIT) {
			AuditUtil.closeAudit(audit, prr, "One or more query fields were not or could not be authorized: " + query.key());
			return getFailedResponse(query, "Query not authorized");
		}
		qr = search(contextUser, query);
		/// list authorizes the query shape, not each record. Content projected through a followReference:false
		/// field (e.g. style.description on olio.pb.series) is the linked record's content and needs its READ.
		PolicyResponseType pref = context.getPolicyUtil().authorizeProjectedReferences(contextUser, query, qr);
		if(pref != null && pref.getType() != PolicyResponseEnumType.PERMIT) {
			AuditUtil.closeAudit(audit, pref, "Projected reference not authorized: " + query.key());
			return getFailedResponse(query, "Query not authorized");
		}
		AuditUtil.closeAudit(audit, prr, null);
		return qr;
	}
	
	private QueryResult getFailedResponse(Query query, String message) {
		QueryResult qr = new QueryResult(query);
		qr.setResponse(OperationResponseEnumType.FAILED, message);
		return qr;
	}
	
	private void failAudit(ActionEnumType act, ResponseEnumType ret, BaseRecord contextUser, BaseRecord actor, BaseRecord resource, String msg) {
		BaseRecord audit = null;
		try {
			audit = IOSystem.getActiveContext().getFactory().newInstance(ModelNames.MODEL_AUDIT, contextUser, null, ParameterUtil.newParameterList(FieldNames.FIELD_ACTION, act), actor, resource);
			audit.set(FieldNames.FIELD_ORGANIZATION_PATH, contextUser.get(FieldNames.FIELD_ORGANIZATION_PATH));
		} catch (FactoryException | FieldException | ValueException | ModelNotFoundException e) {
			logger.error(e);
		}
		AuditUtil.closeAudit(audit, ret, msg);
	}
	
	private PolicyResponseType getNewResponseType(PolicyResponseEnumType type, String message) {
		PolicyResponseType prr = new PolicyResponseType();
		prr.setType(type);
		return prr;
	}
	
	public PolicyResponseType authorizeQuery(BaseRecord contextUser, Query query) {
		
		if(query == null) {
			logger.error("Null query or user");
			return null;
		}
		
		if(IOSystem.getActiveContext().getPolicyUtil().isTrace()) {
			logger.warn("Authorize query: " + query.toString());
		}
		
		PolicyResponseType[] prrs = context.getPolicyUtil().evaluateQueryToReadPolicyResponses(contextUser, query);
		PolicyResponseType prr = null;
		if (prrs.length == 0) {
			logger.warn("No policy responses");
			if(itsAllGood) {
				return getNewResponseType(PolicyResponseEnumType.PERMIT, "No policy responses");
            }
		}
		for(PolicyResponseType pr : prrs) {
			prr = pr;
			if(pr.getType() == PolicyResponseEnumType.PERMIT) {
				break;
			}
			logger.error(pr.toFullString());
		}
		return prr;
	}
	public boolean vectorize(BaseRecord user, String model, String objectId, ChunkEnumType chunkType, int chunkSize) {

		logger.info("Request to vectorize " + model + " " + objectId);
		VectorUtil vu = IOSystem.getActiveContext().getVectorUtil();
		if(vu == null) {
			logger.error("Vector utility is not initialized.");
			return false;
		}
		Query q = QueryUtil.createQuery(model, FieldNames.FIELD_OBJECT_ID, objectId);

		/// contactInformation is left out of the projection because it is not content to vectorize (a contact /
		/// address graph hanging off a person or account), not for authorization reasons. This filter, and its
		/// five copies in the pageIndex* methods below, originally worked around a real gap: the nested dynamic
		/// policy evaluated a populated contactInformation as its own resource instead of honouring its
		/// access.policies.bind, so a reader entitled to the parent was denied the moment the field was planned.
		/// That gap was closed on 2026-10-07 in PolicyUtil.getForeignPatterns / resolveBoundTarget (see
		/// TestNestedBindAuthorization); planning the field would now authorize correctly.
		q.planMost(false, Arrays.asList(new String[] {FieldNames.FIELD_CONTACT_INFORMATION}));
		BaseRecord rec = find(user, q);
		
		//BaseRecord rec = IOSystem.getActiveContext().getAccessPoint().findByObjectId(user, model, objectId);
		ActionEnumType aet = ActionEnumType.VECTORIZE;
		BaseRecord audit = AuditUtil.startAudit(user, aet, user, rec);
		AuditUtil.query(audit, q.key());
		if(rec == null) {
			audit.setValue(FieldNames.FIELD_RESOURCE_TYPE, model);
			AuditUtil.closeAudit(audit, ResponseEnumType.INVALID, "Object " + objectId + " could not be read");
			return false;
		}

		PolicyResponseType prt = IOSystem.getActiveContext().getAuthorizationUtil().canUpdate(user, user, rec);
		if(prt.getType() != PolicyResponseEnumType.PERMIT) {
			AuditUtil.closeAudit(audit, prt, "Not authorized to modify object");
			return false;
		}
		/// An explicit vectorize is an embedding operation: refused (503) when the embedding switch is off,
		/// after the record is resolved and the caller authorized.
		if(!org.cote.accountmanager.util.ServerConfigUtil.isEnabled(org.cote.accountmanager.util.ServerConfigUtil.SERVER_EMBEDDING)) {
			AuditUtil.closeAudit(audit, ResponseEnumType.INVALID, "The embedding service is turned off for this deployment");
			throw new org.cote.accountmanager.exceptions.ServiceDisabledException(org.cote.accountmanager.util.ServerConfigUtil.SERVER_EMBEDDING);
		}
		
		boolean outBool = false;
		try {
			logger.info("Creating vector store for " + objectId);
			List<BaseRecord> chunks = vu.createVectorStore(rec, chunkType, chunkSize);
			if(chunks.size() > 0) {
				IOSystem.getActiveContext().getWriter().write(chunks.toArray(new BaseRecord[0]));
				AuditUtil.closeAudit(audit, ResponseEnumType.PERMIT, "Created vector store");
				outBool = true;
			}
			else {
				AuditUtil.closeAudit(audit, ResponseEnumType.INVALID, "Failed to create vector store");
			}
		} catch (FieldException | WriterException e) {
			logger.error(e);
			e.printStackTrace();
		}
	
		return outBool;
	}

	public boolean pageIndex(BaseRecord user, String model, String objectId) {
		return pageIndex(user, model, objectId, null);
	}

	/// Read-only service admission for a transport entry point whose own authorization runs later (e.g. inside
	/// an async job): resolves the record AS THE CALLER and checks canUpdate (forUpdate) or canRead. When the
	/// record is missing or the caller is not permitted it returns false and refuses NOTHING, so the caller's
	/// existing path produces its existing not-found / denied answer (a stranger never learns from a 503 that the
	/// record exists). Only for an authorized caller does it require the named deployment service switches
	/// (ServiceDisabledException, 503). Writes nothing and opens no audit.
	public boolean checkServiceAdmission(BaseRecord user, String model, String objectId, boolean forUpdate, String... services) {
		if(user == null || model == null || objectId == null) {
			return false;
		}
		Query q = QueryUtil.createQuery(model, FieldNames.FIELD_OBJECT_ID, objectId);
		/// The same query shape pageIndex()/vectorize() resolve with, so admission and the worker agree.
		q.planMost(false, Arrays.asList(new String[] {FieldNames.FIELD_CONTACT_INFORMATION}));
		BaseRecord rec = null;
		try {
			rec = find(user, q);
		}
		catch(Exception e) {
			/// A model without one of the projected fields, etc.: leave the decision to the normal path.
			logger.warn("Service admission could not resolve " + model + " " + objectId + ": " + e.getMessage());
			return false;
		}
		if(rec == null) {
			return false;
		}
		PolicyResponseType prt = (forUpdate
			? IOSystem.getActiveContext().getAuthorizationUtil().canUpdate(user, user, rec)
			: IOSystem.getActiveContext().getAuthorizationUtil().canRead(user, user, rec));
		if(prt == null || prt.getType() != PolicyResponseEnumType.PERMIT) {
			return false;
		}
		org.cote.accountmanager.util.ServerConfigUtil.requireEnabled(services);
		return true;
	}

	/// Cancellable form: {@code progress} (nullable) is the async job's token — see
	/// PageIndexUtil.createPageIndex(user, model, progress). A cancelled build returns false with the audit
	/// closed INVALID "Page index build cancelled"; the previous index is left intact.
	public boolean pageIndex(BaseRecord user, String model, String objectId, org.cote.accountmanager.olio.llm.SummarizeProgress progress) {

		logger.info("Request to page index " + model + " " + objectId);
		Query q = QueryUtil.createQuery(model, FieldNames.FIELD_OBJECT_ID, objectId);

		/// Mirror vectorize(): avoid re-persisting the older-style groupless contactInformation graph.
		q.planMost(false, Arrays.asList(new String[] {FieldNames.FIELD_CONTACT_INFORMATION}));
		BaseRecord rec = find(user, q);

		ActionEnumType aet = ActionEnumType.PAGE_INDEX;
		BaseRecord audit = AuditUtil.startAudit(user, aet, user, rec);
		AuditUtil.query(audit, q.key());
		if(rec == null) {
			audit.setValue(FieldNames.FIELD_RESOURCE_TYPE, model);
			AuditUtil.closeAudit(audit, ResponseEnumType.INVALID, "Object " + objectId + " could not be read");
			return false;
		}

		PolicyResponseType prt = IOSystem.getActiveContext().getAuthorizationUtil().canUpdate(user, user, rec);
		if(prt.getType() != PolicyResponseEnumType.PERMIT) {
			AuditUtil.closeAudit(audit, prt, "Not authorized to modify object");
			return false;
		}

		boolean outBool = false;
		try {
			logger.info("Creating page index for " + objectId);
			/// Unlike flat vectors, PageIndexUtil.createPageIndex persists the tree itself (level-order, so
			/// child parentId can reference the generated parent id); it returns the persisted node list.
			List<BaseRecord> nodes = PageIndexUtil.createPageIndex(user, rec, progress);
			if(nodes.size() > 0) {
				AuditUtil.closeAudit(audit, ResponseEnumType.PERMIT, "Created page index");
				outBool = true;
			}
			else {
				AuditUtil.closeAudit(audit, ResponseEnumType.INVALID, "Failed to create page index");
			}
		} catch (PageIndexUtil.PageIndexCancelledException e) {
			logger.info(e.getMessage());
			AuditUtil.closeAudit(audit, ResponseEnumType.INVALID, "Page index build cancelled");
		} catch (FieldException e) {
			logger.error(e);
			AuditUtil.closeAudit(audit, ResponseEnumType.INVALID, e.getMessage());
		}

		return outBool;
	}

	/// PBAC-gated retrieval: resolves + authorizes (canRead) the source record before running
	/// PageIndexUtil.retrieve, which itself has no user/authorization concept (utility bypass).
	/// Authorizing the source doc once is sufficient because nodes live in the source's group.
	public List<BaseRecord> pageIndexRetrieve(BaseRecord user, String model, String objectId, String query, int limit) {
		List<BaseRecord> results = new ArrayList<>();
		Query q = QueryUtil.createQuery(model, FieldNames.FIELD_OBJECT_ID, objectId);
		q.planMost(false, Arrays.asList(new String[] {FieldNames.FIELD_CONTACT_INFORMATION}));
		BaseRecord rec = find(user, q);

		ActionEnumType aet = ActionEnumType.READ;
		BaseRecord audit = AuditUtil.startAudit(user, aet, user, rec);
		AuditUtil.query(audit, q.key());
		if(rec == null) {
			audit.setValue(FieldNames.FIELD_RESOURCE_TYPE, model);
			AuditUtil.closeAudit(audit, ResponseEnumType.INVALID, "Object " + objectId + " could not be read");
			return results;
		}

		PolicyResponseType prt = IOSystem.getActiveContext().getAuthorizationUtil().canRead(user, user, rec);
		if(prt.getType() != PolicyResponseEnumType.PERMIT) {
			AuditUtil.closeAudit(audit, prt, "Not authorized to read object");
			return results;
		}

		results = PageIndexUtil.retrieve(rec, query, limit);
		AuditUtil.closeAudit(audit, ResponseEnumType.PERMIT, "Retrieved " + results.size() + " page index result(s)");
		return results;
	}

	/// PBAC-gated tree read: mirrors pageIndexRetrieve's authorization, backing the tree-viewer surface.
	public List<BaseRecord> pageIndexTree(BaseRecord user, String model, String objectId) {
		List<BaseRecord> results = new ArrayList<>();
		Query q = QueryUtil.createQuery(model, FieldNames.FIELD_OBJECT_ID, objectId);
		q.planMost(false, Arrays.asList(new String[] {FieldNames.FIELD_CONTACT_INFORMATION}));
		BaseRecord rec = find(user, q);

		ActionEnumType aet = ActionEnumType.READ;
		BaseRecord audit = AuditUtil.startAudit(user, aet, user, rec);
		AuditUtil.query(audit, q.key());
		if(rec == null) {
			audit.setValue(FieldNames.FIELD_RESOURCE_TYPE, model);
			AuditUtil.closeAudit(audit, ResponseEnumType.INVALID, "Object " + objectId + " could not be read");
			return results;
		}

		PolicyResponseType prt = IOSystem.getActiveContext().getAuthorizationUtil().canRead(user, user, rec);
		if(prt.getType() != PolicyResponseEnumType.PERMIT) {
			AuditUtil.closeAudit(audit, prt, "Not authorized to read object");
			return results;
		}

		results = PageIndexUtil.getTree(rec);
		AuditUtil.closeAudit(audit, ResponseEnumType.PERMIT, "Retrieved " + results.size() + " page index node(s)");
		return results;
	}

	/// PBAC-gated count (mirrors pageIndexTree's canRead gate) — backs the REST rebuild-flow "does an
	/// index already exist" check without exposing the unauthenticated PageIndexUtil.countPageIndex directly.
	public int pageIndexCount(BaseRecord user, String model, String objectId) {
		Query q = QueryUtil.createQuery(model, FieldNames.FIELD_OBJECT_ID, objectId);
		q.planMost(false, Arrays.asList(new String[] {FieldNames.FIELD_CONTACT_INFORMATION}));
		BaseRecord rec = find(user, q);

		ActionEnumType aet = ActionEnumType.READ;
		BaseRecord audit = AuditUtil.startAudit(user, aet, user, rec);
		AuditUtil.query(audit, q.key());
		if(rec == null) {
			audit.setValue(FieldNames.FIELD_RESOURCE_TYPE, model);
			AuditUtil.closeAudit(audit, ResponseEnumType.INVALID, "Object " + objectId + " could not be read");
			return 0;
		}

		PolicyResponseType prt = IOSystem.getActiveContext().getAuthorizationUtil().canRead(user, user, rec);
		if(prt.getType() != PolicyResponseEnumType.PERMIT) {
			AuditUtil.closeAudit(audit, prt, "Not authorized to read object");
			return 0;
		}

		int count = PageIndexUtil.countPageIndex(rec);
		AuditUtil.closeAudit(audit, ResponseEnumType.PERMIT, "Counted " + count + " page index node(s)");
		return count;
	}

	/// PBAC-gated delete: canUpdate (not canDelete) is deliberate — the index is derived data on the
	/// source doc, so its removal is gated on modify-rights to the source, consistent with build (pageIndex
	/// also uses canUpdate).
	public boolean pageIndexDelete(BaseRecord user, String model, String objectId) {
		Query q = QueryUtil.createQuery(model, FieldNames.FIELD_OBJECT_ID, objectId);
		q.planMost(false, Arrays.asList(new String[] {FieldNames.FIELD_CONTACT_INFORMATION}));
		BaseRecord rec = find(user, q);

		ActionEnumType aet = ActionEnumType.PAGE_INDEX;
		BaseRecord audit = AuditUtil.startAudit(user, aet, user, rec);
		AuditUtil.query(audit, q.key());
		if(rec == null) {
			audit.setValue(FieldNames.FIELD_RESOURCE_TYPE, model);
			AuditUtil.closeAudit(audit, ResponseEnumType.INVALID, "Object " + objectId + " could not be read");
			return false;
		}

		PolicyResponseType prt = IOSystem.getActiveContext().getAuthorizationUtil().canUpdate(user, user, rec);
		if(prt.getType() != PolicyResponseEnumType.PERMIT) {
			AuditUtil.closeAudit(audit, prt, "Not authorized to modify object");
			return false;
		}

		int deleted = PageIndexUtil.deletePageIndex(rec);
		AuditUtil.closeAudit(audit, ResponseEnumType.PERMIT, "Deleted " + deleted + " page index node(s)");
		return true;
	}

	/// PBAC-gated group export (KI-17): resolves + authorizes (canUpdate — mirrors pageIndex()/vectorize(),
	/// a derived artifact is being created on the group) the source group before calling into
	/// GroupExportUtil, which has no user/authorization concept of its own.
	public BaseRecord exportGroup(BaseRecord user, String groupObjectId, String type) {
		Query q = QueryUtil.createQuery(ModelNames.MODEL_GROUP, FieldNames.FIELD_OBJECT_ID, groupObjectId);
		BaseRecord group = find(user, q);

		ActionEnumType aet = ActionEnumType.EXPORT;
		BaseRecord audit = AuditUtil.startAudit(user, aet, user, group);
		AuditUtil.query(audit, q.key());
		if(group == null) {
			audit.setValue(FieldNames.FIELD_RESOURCE_TYPE, ModelNames.MODEL_GROUP);
			AuditUtil.closeAudit(audit, ResponseEnumType.INVALID, "Group " + groupObjectId + " could not be read");
			return null;
		}

		PolicyResponseType prt = IOSystem.getActiveContext().getAuthorizationUtil().canUpdate(user, user, group);
		if(prt.getType() != PolicyResponseEnumType.PERMIT) {
			AuditUtil.closeAudit(audit, prt, "Not authorized to modify group");
			return null;
		}

		BaseRecord container = null;
		try {
			container = GroupExportUtil.exportGroup(user, group, type);
			if(container != null) {
				AuditUtil.closeAudit(audit, ResponseEnumType.PERMIT, "Exported group");
			}
			else {
				AuditUtil.closeAudit(audit, ResponseEnumType.INVALID, "Nothing to export (no " + type + " children)");
			}
		}
		catch(Exception e) {
			logger.error(e);
			AuditUtil.closeAudit(audit, ResponseEnumType.INVALID, e.getMessage());
		}
		return container;
	}

	/// PBAC-gated export lookup (canRead — this is a read, unlike the canUpdate-gated build above) —
	/// backs the "does an export already exist, show the download link" check.
	public BaseRecord findGroupExport(BaseRecord user, String groupObjectId) {
		Query q = QueryUtil.createQuery(ModelNames.MODEL_GROUP, FieldNames.FIELD_OBJECT_ID, groupObjectId);
		BaseRecord group = find(user, q);
		if(group == null) {
			return null;
		}
		PolicyResponseType prt = IOSystem.getActiveContext().getAuthorizationUtil().canRead(user, user, group);
		if(prt.getType() != PolicyResponseEnumType.PERMIT) {
			return null;
		}
		return GroupExportUtil.findGroupExport(group);
	}

}
