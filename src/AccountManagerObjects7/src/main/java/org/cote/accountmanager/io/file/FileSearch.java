package org.cote.accountmanager.io.file;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.cote.accountmanager.exceptions.FieldException;
import org.cote.accountmanager.exceptions.IndexException;
import org.cote.accountmanager.exceptions.ModelNotFoundException;
import org.cote.accountmanager.exceptions.ReaderException;
import org.cote.accountmanager.exceptions.ValueException;
import org.cote.accountmanager.io.IOSystem;
import org.cote.accountmanager.io.Query;
import org.cote.accountmanager.io.QueryResult;
import org.cote.accountmanager.io.SearchBase;
import org.cote.accountmanager.model.field.FieldType;
import org.cote.accountmanager.record.BaseRecord;
import org.cote.accountmanager.record.RecordFactory;
import org.cote.accountmanager.schema.FieldNames;
import org.cote.accountmanager.schema.type.OrderEnumType;

public class FileSearch extends SearchBase {
	public static final Logger logger = LogManager.getLogger(FileSearch.class);
	private final FileReader reader;

	public FileSearch(FileReader reader) {
		this.reader = reader;
	}

	public int count(Query query) {
		return findRecords(query).length;
	}
	
	public QueryResult find(Query query) throws ReaderException {
		
		if(useAlternateIO(query)) {
			return findAlternate(query);
		}
		
		BaseRecord[] recs = new BaseRecord[0];

		try {
			recs = findByIndex(IOSystem.getActiveContext().getIndexManager().getInstance(query.get(FieldNames.FIELD_TYPE)).findIndexEntries(query));
			query.set(FieldNames.FIELD_EXECUTED, true);
		} catch (FieldException | ValueException | ModelNotFoundException | IndexException e) {
			logger.error(e);
		}

		recs = sortRecords(query, recs);
		
		long startRecord = query.get(FieldNames.FIELD_START_RECORD);
		int istart = Math.toIntExact(startRecord);
		int recordCount = query.get(FieldNames.FIELD_RECORD_COUNT);
		long totalCount = recs.length;
		if(recordCount > 0) {
			int limit = Math.min(istart + recordCount, recs.length);
			int start = Math.min(Math.max(istart, 0), recs.length);
			recs = Arrays.copyOfRange(recs, start, limit);
		}
		BaseRecord[] urecs = recs;
		List<String> requestFields = query.get(FieldNames.FIELD_REQUEST);
		if(requestFields.size() > 0) {
			logger.debug("Restricting response field count to " + requestFields.size() + " - " + String.join(", ",  requestFields));
			urecs = new BaseRecord[recs.length];
			for(int i = 0; i < recs.length; i++) {
				try {
					urecs[i] = RecordFactory.newInstance(recs[i].getSchema(), requestFields.toArray(new String[0]));
					List<FieldType> ufields = recs[i].getFields().stream().filter(o -> {
						return requestFields.contains(o.getName());
					}).collect(Collectors.toList());
					urecs[i].setFields(ufields);
				}
				catch(ModelNotFoundException | FieldException e) {
					logger.error(e);
					
				}
			}
		}
		QueryResult res = new QueryResult(query, urecs);
		res.setTotalCount(totalCount);
		return res;
	}
	
	/// KI-118: multi-key, direction-aware in-memory sort over the same validated entries the SQL path renders
	/// (StatementUtil.getSortRejection). randomOrder shuffles. Previously a single key that ignored the order.
	public static BaseRecord[] sortRecords(Query query, BaseRecord[] recs) {
		if(recs.length < 2) {
			return recs;
		}
		List<BaseRecord> qrecs = new ArrayList<>(Arrays.asList(recs));
		if(query.hasField(FieldNames.FIELD_RANDOM_ORDER) && (boolean)query.get(FieldNames.FIELD_RANDOM_ORDER)) {
			java.util.Collections.shuffle(qrecs);
			return qrecs.toArray(new BaseRecord[0]);
		}
		if(!query.hasField(FieldNames.FIELD_SORT)) {
			return recs;
		}
		List<BaseRecord> sorts = query.get(FieldNames.FIELD_SORT);
		List<String> fields = new ArrayList<>();
		List<Boolean> desc = new ArrayList<>();
		int rejected = 0;
		for(BaseRecord s : sorts) {
			String f = (s != null && s.hasField(FieldNames.FIELD_SORT_ENTRY_FIELD) ? s.get(FieldNames.FIELD_SORT_ENTRY_FIELD) : null);
			String reason = org.cote.accountmanager.io.db.StatementUtil.getSortRejection(query.getType(), f);
			if(reason != null) {
				org.cote.accountmanager.io.db.StatementUtil.logSortRejection(query.getType(), f, reason, ++rejected);
				continue;
			}
			fields.add(f);
			desc.add(s.hasField(FieldNames.FIELD_ORDER) && s.getEnum(FieldNames.FIELD_ORDER) == OrderEnumType.DESCENDING);
		}
		org.cote.accountmanager.io.db.StatementUtil.logSortRejectionTotal(query.getType(), rejected);
		if(fields.isEmpty()) {
			return recs;
		}
		qrecs.sort((f1, f2) -> {
			for(int i = 0; i < fields.size(); i++) {
				String sf = fields.get(i);
				int comp = 0;
				/// A missing field or a null value sorts as the smallest value (first ascending, last descending), so the
				/// comparator stays a total order; returning 0 for "missing" broke transitivity (TimSort may throw).
				Object v1 = (f1.hasField(sf) ? f1.get(sf) : null);
				Object v2 = (f2.hasField(sf) ? f2.get(sf) : null);
				if(v1 == null || v2 == null) {
					comp = (v1 == null ? (v2 == null ? 0 : -1) : 1);
				}
				else {
					FieldType ft1 = f1.getField(sf);
					FieldType ft2 = f2.getField(sf);
					/// FieldUtil.compareTo(c, f) compares f against c - the reverse of Comparable's convention - and
					/// RuleUtil depends on that, so swap the operands here rather than change FieldUtil. Before KI-118
					/// this comparator used ft1.compareTo(ft2) and its "ascending" sort was in fact descending.
					comp = ft2.compareTo(ft1);
				}
				if(comp != 0) {
					return (desc.get(i) ? -comp : comp);
				}
			}
			return 0;
		});
		return qrecs.toArray(new BaseRecord[0]);
	}

	protected BaseRecord[] findByIndex(IndexEntry[] entries) throws ReaderException {
		List<BaseRecord> records = new ArrayList<>();
		if(entries.length == 0) {
			return records.toArray(new BaseRecord[0]);
		}
		for(IndexEntry entry : entries) {
			BaseRecord record = reader.read(entry);
			if(record != null) {
				records.add(record);
			}
			else {
				logger.error("Error loading " + entry.getObjectId());
			}
		}
		return records.toArray(new BaseRecord[0]);
	}
	

}
