package org.cote.accountmanager.io.db;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

import javax.sql.DataSource;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.cote.accountmanager.cache.CacheUtil;
import org.cote.accountmanager.exceptions.DatabaseException;
import org.cote.accountmanager.exceptions.FieldException;
import org.cote.accountmanager.exceptions.ModelException;
import org.cote.accountmanager.exceptions.ModelNotFoundException;
import org.cote.accountmanager.exceptions.ValueException;
import org.cote.accountmanager.exceptions.WriterException;
import org.cote.accountmanager.io.IOSystem;
import org.cote.accountmanager.io.MemoryWriter;
import org.cote.accountmanager.io.Query;
import org.cote.accountmanager.model.field.FieldEnumType;
import org.cote.accountmanager.model.field.FieldType;
import org.cote.accountmanager.record.BaseRecord;
import org.cote.accountmanager.record.RecordFactory;
import org.cote.accountmanager.record.RecordIO;
import org.cote.accountmanager.record.RecordOperation;
import org.cote.accountmanager.schema.FieldNames;
import org.cote.accountmanager.schema.FieldSchema;
import org.cote.accountmanager.schema.ModelNames;
import org.cote.accountmanager.schema.ModelSchema;
import org.cote.accountmanager.util.FieldUtil;
import org.cote.accountmanager.util.RecordUtil;

public class DBWriter extends MemoryWriter {
	public static final Logger logger = LogManager.getLogger(DBWriter.class);

	private DataSource dataSource = null;
	private int maxBatchSize = 2000;
	private boolean deleteForeignReferences = false;
	
	public static boolean ENABLE_STATISTICS = false;
	public static Map<String, Integer> CACHE_STATISTICS = new ConcurrentHashMap<>();
	
	public DBWriter(DataSource dsource) {
		super();
		this.recordIo = RecordIO.DATABASE;
		this.dataSource = dsource;
	}
	
	

	public boolean isDeleteForeignReferences() {
		return deleteForeignReferences;
	}



	public void setDeleteForeignReferences(boolean deleteForeignReferences) {
		this.deleteForeignReferences = deleteForeignReferences;
	}



	@Override
	public void flush() {

	}

	@Override
	public synchronized int delete(Query query) throws WriterException {
		
		int deleted = 0;
		CacheUtil.clearCache(query);
	    try (Connection con = dataSource.getConnection()){
			DBStatementMeta meta = StatementUtil.getDeleteTemplate(query);
			if(meta == null) {
				return deleted;
			}

	    	PreparedStatement statement = con.prepareStatement(meta.getSql());
			StatementUtil.setStatementParameters(query, statement);
	    	deleted = statement.executeUpdate();

	    	statement.close();
		} catch (SQLException | DatabaseException | ModelException | FieldException e) {
			logger.error(SqlErrorUtil.describe(e));
	    }
		

		return deleted;
	}

	@Override
	public synchronized boolean delete(BaseRecord model) throws WriterException {
		//RecordOperation op = RecordOperation.DELETE;
		boolean success = false;
		CacheUtil.clearCache(model);
		DBStatementMeta meta = StatementUtil.getDeleteTemplate(model);
		if(meta == null) {
			return false;
		}
    	String fsql = null;
    	if(deleteForeignReferences) {
    		fsql = StatementUtil.getForeignDeleteTemplate(model);
    	}
	    try (Connection con = dataSource.getConnection()){

	    	PreparedStatement st = con.prepareStatement(meta.getSql());
	    	StatementUtil.applyPreparedStatement(model, meta, st);
	    	int update = st.executeUpdate();
	    	if(update > 0) {
	    		success = true;
	    	}
			st.close();
		} catch (SQLException | DatabaseException e) {
			logger.error(SqlErrorUtil.describe(e));
	    }
	    
		if(deleteForeignReferences) {
			fsql = StatementUtil.getForeignDeleteTemplate(model);
			if(fsql != null && fsql.length() > 0) {
				try (
					Connection con = dataSource.getConnection();
					Statement fst = con.createStatement();
				){
					fst.executeUpdate(fsql);
					fst.close();
				} catch (SQLException e) {
					logger.error(e);
			    }
			}
		}
		

		return success;
	}
	
	public synchronized int write(BaseRecord[] models) throws WriterException {
		int writeCount = 0;
		int batch = 0;
		if(models.length == 0) {
			return 0;
		}
		
		if(!IOSystem.getActiveContext().getRecordUtil().isSimilar(models)) {
			logger.error("Model list must be consistent and with the same model name");
		}
		
		RecordOperation op = RecordOperation.CREATE;
		BaseRecord firstModel = models[0];
		ModelSchema schema = RecordFactory.getSchema(firstModel.getSchema());
		String objectId = (firstModel.hasField(FieldNames.FIELD_OBJECT_ID) ? firstModel.get(FieldNames.FIELD_OBJECT_ID) : null);
		long id = (firstModel.hasField(FieldNames.FIELD_ID) ? firstModel.get(FieldNames.FIELD_ID) : 0L);
		if(id > 0L || objectId != null) {
			op = RecordOperation.UPDATE;
		}

		Map<String, List<BaseRecord>> autoCreate = new HashMap<>();
		
		for(BaseRecord rec : models) {
			// NOTE: applyAutoCreateList SHOULD NOT be used with bulk operations, because this method was created for inserting single complex objects, while bulk objects are inserted in parts, and will lead to constraint violations
			// applyAutoCreateList(rec, op, autoCreate);
			if(op == RecordOperation.UPDATE) {
				CacheUtil.clearCache(rec);
			}
			super.write(rec);
		}
		
		if(!RecordUtil.isIdentityRecord(firstModel) && (op != RecordOperation.CREATE || !RecordUtil.isIdentityModel(schema))) { 
			throw new WriterException("Model " + firstModel.getSchema() + " does not define an identity field");
		}
		DBUtil dbUtil = IOSystem.getActiveContext().getDbUtil();

		DBStatementMeta meta = null;
    	List<Long> ids = new ArrayList<>();
    	if(op == RecordOperation.CREATE) {
    		try {
    			ids = dbUtil.getNextIds(firstModel.getSchema(), models.length);
    			if(ids.size() != models.length) {
    				throw new WriterException("Failed to obtain next identifier");
    			}
    		}
    		catch(DatabaseException e) {
    			logger.error(e);
    			throw new WriterException(e.getMessage());
    		}
	    }

    	Connection con = null;
    	boolean lastCommit = true;
	    try{
	    	con = dataSource.getConnection();
			lastCommit = con.getAutoCommit();
			con.setAutoCommit(false);
	    	
	    	meta = null;
	    	if(op == RecordOperation.CREATE) {
	    		meta = StatementUtil.getInsertTemplate(firstModel);
	    	}
	    	else {
	    		meta = StatementUtil.getUpdateTemplate(firstModel);
	    	}
	    	
	    	for(int i = 0; i < models.length; i++) {
	    		BaseRecord model = models[i];
	    		if(op == RecordOperation.CREATE) {
	    			applyAutoCreateList(model, op, autoCreate);
	    		}
	    	}
	    	processAutoCreate(autoCreate);
	    	
	    	PreparedStatement st = con.prepareStatement(meta.getSql());
	    	for(int i = 0; i < models.length; i++) {
	    		BaseRecord model = models[i];
	    		
	    		if(op == RecordOperation.CREATE) {
	    			long rid = ids.get(i);
	    			model.set(FieldNames.FIELD_ID, rid);
	    			updateAutoCreateReference(op, schema, model, autoCreate);
	    		}
	    		
		    	StatementUtil.applyPreparedStatement(model, meta, st);
				st.addBatch();
				batch++;
				if(batch >= maxBatchSize || (batch > 0 && i == (models.length - 1))){
					processAutoCreate(autoCreate);
					/// TODO: Report back successfully updated record count
					int[] writs = st.executeBatch();
					st.clearBatch();
					for(int x = 0; x < writs.length; x++) {
						writeCount += writs[x];
					}
					//writeCount += batch;
					batch=0;
				}
	    	}
	    	if(batch > 0) {
	    		logger.error("Lost batch in update: " + batch);
	    	}
			st.close();
			con.commit();
			/// 2026-11-27: a CREATE must invalidate the model's cached query results. clearCache(rec) (the
			/// UPDATE path above) only evicts entries that already CONTAIN the record, and a new record is in
			/// none of them — so a non-empty result cached before the insert (CacheDBSearch keeps them up to
			/// 360s) would keep omitting it. That broke both plain list re-fetches and PBAC: the name-only
			/// inspection sub-query in PolicyUtil.evaluateQueryToReadPolicyResponses is cached under a key
			/// shared by every user, so a record created after any user warmed it was denied to its own owner.
			/// Cleared after commit, so no read issued after the clear can cache the pre-insert state (a read
			/// already in flight before the commit can still put its older result back; the TTL bounds that). Scoped to the
			/// one model (CacheDBSearch keys its maps by query type); auto-created children and participations
			/// go back through this method via RecordUtil.createRecords and clear their own model.
			/// Regression test: TestCreateCacheInvalidation.
			if(op == RecordOperation.CREATE && writeCount > 0) {
				CacheUtil.clearCacheByModel(firstModel.getSchema());
			}


		}
	    catch (SQLException | DatabaseException | FieldException | ValueException | ModelNotFoundException e) {
			/// Never log e itself: pgjdbc's batch message inlines every bound value (a whole bytea upload).
			/// See SqlErrorUtil. meta.getSql() below is the ?-placeholder template and is safe.
			logger.error(SqlErrorUtil.describe(e));
			if(meta != null) {
				logger.error(meta.getSql());
			}
	    }
	    finally {
	    	if(con != null) {
				try {
					con.setAutoCommit(lastCommit);
				} catch (SQLException e) {
					logger.error(e);
				}
				try {
					con.close();
				} catch (SQLException e) {
					logger.error(e);
				};
	    	}
	    }

	    return writeCount;
	}
	
	private void updateAutoCreateReference(RecordOperation op, ModelSchema schema, BaseRecord model, Map<String, List<BaseRecord>> autoCreate) throws FieldException, ValueException, ModelNotFoundException {
		List<BaseRecord> parts = StatementUtil.getForeignParticipations(model);
		if(!autoCreate.containsKey(ModelNames.MODEL_PARTICIPATION)) {
			autoCreate.put(ModelNames.MODEL_PARTICIPATION, new ArrayList<>());
		}
		autoCreate.get(ModelNames.MODEL_PARTICIPATION).addAll(parts);
		List<FieldType> refList = model.getFields().stream().filter(o -> {
			FieldSchema fs = schema.getFieldSchema(o.getName());
			boolean refd = false;
			if(fs.getBaseModel() != null && !fs.getBaseModel().equals(ModelNames.MODEL_FLEX) && fs.isForeign()) {
				ModelSchema fsm = RecordFactory.getSchema(fs.getBaseModel());
				if(fsm != null && fsm.getIoConstraints().size() == 0) {
					refd = fsm.inherits(ModelNames.MODEL_REFERENCE);
				}
				else {
					//logger.error(schema.getName() + "." + o.getName() + "->" + fs.getBaseModel() + " could not be found");
				}
			}
			return (fs.isReferenced() || refd);

		}).collect(Collectors.toList());
		long rid = model.get(FieldNames.FIELD_ID);
		if(refList.size() > 0) {
			for(FieldType f : refList) {
				if(f.getValueType() != FieldEnumType.LIST && f.getValueType() != FieldEnumType.MODEL) {
					logger.warn("Unhandled reference type: " + f.getValueType().toString());
					continue;
				}
				List<BaseRecord> vals = new ArrayList<>();
				FieldSchema fs = schema.getFieldSchema(f.getName());
				if(!fs.isForeign() && !fs.isReferenced()) {
					continue;
				}
				if(f.getValueType() == FieldEnumType.LIST) {
					
					if(!fs.getBaseType().equals(ModelNames.MODEL_MODEL)) {
						continue;
					}
					vals = model.get(f.getName());
				}
				else {
					BaseRecord rec = model.get(f.getName());
					if(rec != null) {
						vals = Arrays.asList(new BaseRecord[] {rec});
					}
				}

				for(BaseRecord erec : vals) {
					if(!erec.inherits(ModelNames.MODEL_REFERENCE)) {
						logger.error("Model " + erec.getSchema() + " does not inherit from the reference model");
						continue;
					}
					if(FieldUtil.isNullOrEmpty(erec.getSchema(), erec.getField(FieldNames.FIELD_REFERENCE_ID))) {
						erec.set(FieldNames.FIELD_REFERENCE_ID, rid);
						erec.set(FieldNames.FIELD_REFERENCE_TYPE, model.getSchema());
						if(erec.inherits(ModelNames.MODEL_ORGANIZATION_EXT)) {
							erec.set(FieldNames.FIELD_ORGANIZATION_ID, model.get(FieldNames.FIELD_ORGANIZATION_ID));
						}
						if(!autoCreate.containsKey(erec.getSchema())) {
							autoCreate.put(erec.getSchema(), new ArrayList<>());
						}
						autoCreate.get(erec.getSchema()).add(erec);
					}
					else {
						logger.info("Field " + erec.getSchema() + ".referenceId is not null or empty");
					}
				}

			}
    	}
	}
	
	private void processAutoCreate(Map<String, List<BaseRecord>> autoCreate) {
	    autoCreate.forEach((k ,v) -> {
	    	if(v.size() > 0) {
	    		int created = IOSystem.getActiveContext().getRecordUtil().createRecords(v.toArray(new BaseRecord[0]));
	    		if(created != v.size()) {
	    			logger.error("Failed to auto create: " + k + " " + v.size() + ". Only created: " + created);
	    		}
	    	}
	    });
	    autoCreate.clear();
	}
	
	protected Map<String, List<BaseRecord>> getAutoCreateList(BaseRecord model, RecordOperation op){
		Map<String, List<BaseRecord>> autoCreate = new HashMap<>();
		applyAutoCreateList(model, op ,autoCreate);
		return autoCreate;
	}
	
	protected void applyAutoCreateList(BaseRecord model, RecordOperation op, Map<String, List<BaseRecord>> autoCreate){
		ModelSchema schema = RecordFactory.getSchema(model.getSchema());
		if(schema.isAutoCreateForeignReference()) {
			for(FieldType f : model.getFields()) {
				FieldSchema fs = schema.getFieldSchema(f.getName());
				List<BaseRecord> bfs = new ArrayList<>();
				if(fs.isForeign()) {
					if(f.getValueType() == FieldEnumType.MODEL) {
						bfs.add(model.get(f.getName()));
					}
					else if(f.getValueType() == FieldEnumType.LIST) {
						bfs = model.get(f.getName());
					}
					for(BaseRecord bf : bfs) {
						if(bf != null && !RecordUtil.isIdentityRecord(bf)) {
							if(op == RecordOperation.CREATE) {
								try {
									bf.set(FieldNames.FIELD_OWNER_ID, model.get(FieldNames.FIELD_OWNER_ID));
									bf.set(FieldNames.FIELD_ORGANIZATION_ID, model.get(FieldNames.FIELD_ORGANIZATION_ID));
									if(!autoCreate.containsKey(bf.getSchema())) {
										autoCreate.put(bf.getSchema(), new ArrayList<>());
									}
									autoCreate.get(bf.getSchema()).add(bf);
								}
								catch(ValueException | FieldException | ModelNotFoundException e) {
									logger.error(e);
								}
							}
							else {
								logger.error("Will not update " + model.getSchema() + " foreign child " + f.getName() + " without an identity reference");
							}
						}
					}
				}
				
			}
		}
	}
	
	public synchronized boolean write(BaseRecord model) throws WriterException {
		return (write(new BaseRecord[] {model}) == 1);
	}
	


}
