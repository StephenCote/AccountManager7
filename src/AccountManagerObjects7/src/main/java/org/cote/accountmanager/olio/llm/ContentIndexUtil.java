package org.cote.accountmanager.olio.llm;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.cote.accountmanager.io.IOSystem;
import org.cote.accountmanager.io.Query;
import org.cote.accountmanager.io.QueryUtil;
import org.cote.accountmanager.objects.generated.PolicyResponseType;
import org.cote.accountmanager.record.BaseRecord;
import org.cote.accountmanager.record.RecordFactory;
import org.cote.accountmanager.schema.ModelSchema;
import org.cote.accountmanager.schema.FieldNames;
import org.cote.accountmanager.schema.ModelNames;
import org.cote.accountmanager.schema.type.GroupEnumType;
import org.cote.accountmanager.schema.type.PolicyResponseEnumType;
import org.cote.accountmanager.util.PageIndexUtil;
import org.cote.accountmanager.util.VectorUtil;

/// Read-only status of the three content-indexing operations (embeddings, summary, PageIndex) for one object,
/// so a list or object view can show what already exists before the user re-runs anything (2026-12-28).
///
/// - Authorization: the object is resolved with AccessPoint.find (query-shape PBAC + canRead on the result), using a
///   narrow projection — never planMost, since a list page asks for many rows and data.data carries a byteStore.
///   Not readable / not found => null (the caller reports it as unavailable, it is not distinguishable on purpose).
/// - Embeddings: count of vector store rows for the object. Uncached (setCache(false)) because VectorUtil.deleteVectorStore
///   is a bulk delete, which does not invalidate CacheDBSearch, so a cached count would survive a rebuild.
/// - Summary: the requesting user's own note "~/Notes/Summaries/{ChatUtil.getSummaryName(ref)} - Summary" — summaries are
///   PER USER and keyed by the object's NAME (a rename orphans the note; known issue, not fixed here). The
///   "[summary-pending]" placeholder that a failed run saves counts as no summary. Looked up with findPath, never
///   ChatUtil.getSummary: that goes through DocumentUtil.getRecord -> makePath, which would CREATE the folder on a read.
/// - PageIndex: PageIndexUtil.countPageIndex (already uncached).
/// Writes nothing.
public class ContentIndexUtil {
	public static final Logger logger = LogManager.getLogger(ContentIndexUtil.class);

	private static final String SUMMARY_PATH = "~/Notes/Summaries";
	private static final String SUMMARY_SUFFIX = " - Summary";
	private static final String SUMMARY_PLACEHOLDER = "[summary-pending]";

	public static final String STATUS_EMBEDDINGS = "embeddings";
	public static final String STATUS_SUMMARY = "summary";
	public static final String STATUS_PAGE_INDEX = "pageIndex";

	private ContentIndexUtil() {}

	/// @return {embeddings: int, summary: boolean, pageIndex: int}, or null when the object cannot be read by the user.
	public static Map<String, Object> getStatus(BaseRecord user, String model, String objectId) {
		if(user == null || model == null || objectId == null) return null;
		BaseRecord rec = null;
		try {
			Query q = QueryUtil.createQuery(model, FieldNames.FIELD_OBJECT_ID, objectId);
			ModelSchema ms = RecordFactory.getSchema(model);
			if(ms != null && ms.hasField(FieldNames.FIELD_ORGANIZATION_ID)) {
				q.field(FieldNames.FIELD_ORGANIZATION_ID, user.get(FieldNames.FIELD_ORGANIZATION_ID));
			}
			q.setRequest(projection(model));
			q.setCache(false);
			rec = IOSystem.getActiveContext().getAccessPoint().find(user, q);
		}
		catch(Exception e) {
			logger.error("Content index status lookup failed for " + model + " " + objectId + ": " + e.getMessage());
			return null;
		}
		if(rec == null) return null;
		PolicyResponseType prt = IOSystem.getActiveContext().getAuthorizationUtil().canRead(user, user, rec);
		if(prt == null || prt.getType() != PolicyResponseEnumType.PERMIT) return null;

		Map<String, Object> status = new LinkedHashMap<>();
		status.put(STATUS_EMBEDDINGS, countVectors(rec));
		status.put(STATUS_SUMMARY, hasSummary(user, rec));
		status.put(STATUS_PAGE_INDEX, countPageIndex(rec));
		return status;
	}

	/// Identity + whatever of name/org/group/owner the model has (canRead needs groupId on directory models; the
	/// summary name is built from name, falling back to urn / objectId like ChatUtil.getSummaryName).
	private static String[] projection(String model) {
		ModelSchema ms = RecordFactory.getSchema(model);
		List<String> fields = new ArrayList<>();
		for(String f : new String[] {FieldNames.FIELD_ID, FieldNames.FIELD_OBJECT_ID, FieldNames.FIELD_URN, FieldNames.FIELD_NAME, FieldNames.FIELD_ORGANIZATION_ID, FieldNames.FIELD_GROUP_ID, FieldNames.FIELD_OWNER_ID}) {
			if(ms != null && ms.hasField(f)) fields.add(f);
		}
		return fields.toArray(new String[0]);
	}

	private static int countVectors(BaseRecord rec) {
		if(!VectorUtil.isVectorSupported()) return 0;
		try {
			Query q = QueryUtil.createQuery(ModelNames.MODEL_VECTOR_MODEL_STORE, FieldNames.FIELD_VECTOR_REFERENCE, rec.copyRecord(new String[] {FieldNames.FIELD_ID}));
			q.field(FieldNames.FIELD_VECTOR_REFERENCE_TYPE, rec.getSchema());
			q.field(FieldNames.FIELD_ORGANIZATION_ID, rec.get(FieldNames.FIELD_ORGANIZATION_ID));
			q.setCache(false);
			return IOSystem.getActiveContext().getSearch().count(q);
		}
		catch(Exception e) {
			logger.error("Vector count failed: " + e.getMessage());
			return 0;
		}
	}

	/// PageIndex nodes carry embeddings; without vector support (H2) their table does not exist.
	private static int countPageIndex(BaseRecord rec) {
		if(!VectorUtil.isVectorSupported()) return 0;
		try {
			return PageIndexUtil.countPageIndex(rec);
		}
		catch(Exception e) {
			logger.error("PageIndex count failed: " + e.getMessage());
			return 0;
		}
	}

	private static boolean hasSummary(BaseRecord user, BaseRecord rec) {
		try {
			long orgId = user.get(FieldNames.FIELD_ORGANIZATION_ID);
			BaseRecord dir = IOSystem.getActiveContext().getPathUtil().findPath(user, ModelNames.MODEL_GROUP, SUMMARY_PATH, GroupEnumType.DATA.toString(), orgId);
			if(dir == null) return false;
			Query q = QueryUtil.createQuery(ModelNames.MODEL_NOTE, FieldNames.FIELD_GROUP_ID, dir.get(FieldNames.FIELD_ID));
			q.field(FieldNames.FIELD_NAME, ChatUtil.getSummaryName(rec) + SUMMARY_SUFFIX);
			q.field(FieldNames.FIELD_ORGANIZATION_ID, orgId);
			q.setRequest(new String[] {FieldNames.FIELD_ID, FieldNames.FIELD_OBJECT_ID, FieldNames.FIELD_NAME, FieldNames.FIELD_GROUP_ID, FieldNames.FIELD_ORGANIZATION_ID, FieldNames.FIELD_TEXT});
			q.setCache(false);
			BaseRecord note = IOSystem.getActiveContext().getAccessPoint().find(user, q);
			if(note == null) return false;
			String text = note.get(FieldNames.FIELD_TEXT);
			return text != null && !text.isBlank() && !text.startsWith(SUMMARY_PLACEHOLDER);
		}
		catch(Exception e) {
			logger.error("Summary lookup failed: " + e.getMessage());
			return false;
		}
	}
}
