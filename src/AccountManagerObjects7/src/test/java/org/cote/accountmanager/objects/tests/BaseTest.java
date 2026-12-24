package org.cote.accountmanager.objects.tests;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.util.Properties;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.cote.accountmanager.exceptions.FactoryException;
import org.cote.accountmanager.exceptions.FieldException;
import org.cote.accountmanager.exceptions.IndexException;
import org.cote.accountmanager.exceptions.ModelException;
import org.cote.accountmanager.exceptions.ModelNotFoundException;
import org.cote.accountmanager.exceptions.ReaderException;
import org.cote.accountmanager.exceptions.SystemException;
import org.cote.accountmanager.exceptions.ValueException;
import org.cote.accountmanager.factory.Factory;
import org.cote.accountmanager.io.IOContext;
import org.cote.accountmanager.io.IOFactory;
import org.cote.accountmanager.io.IOProperties;
import org.cote.accountmanager.io.IOSystem;
import org.cote.accountmanager.io.OrganizationContext;
import org.cote.accountmanager.io.ParameterList;
import org.cote.accountmanager.io.Query;
import org.cote.accountmanager.io.QueryUtil;
import org.cote.accountmanager.io.db.DBUtil;
import org.cote.accountmanager.objects.generated.FactType;
import org.cote.accountmanager.objects.generated.PolicyType;
import org.cote.accountmanager.olio.llm.LLMServiceEnumType;
import org.cote.accountmanager.olio.llm.OllamaModelUtil;
import org.cote.accountmanager.olio.schema.OlioModelNames;
import org.cote.accountmanager.record.BaseRecord;
import org.cote.accountmanager.record.LooseRecord;
import org.cote.accountmanager.record.RecordDeserializerConfig;
import org.cote.accountmanager.record.RecordFactory;
import org.cote.accountmanager.record.RecordIO;
import org.cote.accountmanager.schema.FieldNames;
import org.cote.accountmanager.schema.ModelNames;
import org.cote.accountmanager.schema.type.GroupEnumType;
import org.cote.accountmanager.schema.type.OrganizationEnumType;
import org.cote.accountmanager.schema.type.StreamEnumType;
import org.cote.accountmanager.util.ByteModelUtil;
import org.cote.accountmanager.util.ContentTypeUtil;
import org.cote.accountmanager.util.DocumentUtil;
import org.cote.accountmanager.util.FileUtil;
import org.cote.accountmanager.util.JSONUtil;
import org.cote.accountmanager.util.ResourceUtil;
import org.cote.accountmanager.util.StreamUtil;
import org.cote.accountmanager.util.ThumbnailUtil;
import org.cote.accountmanager.util.VectorUtil;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.rules.TestWatcher;
import org.junit.runner.Description;

public class BaseTest {
	public static final Logger logger = LogManager.getLogger(BaseTest.class);
	protected IOContext ioContext = null;
	protected OrganizationContext orgContext = null;
	protected String organizationPath = "/Development";
	protected DBUtil dbUtil = null;
	
	/// Configured via property definition
	protected static boolean resetDataSchema = false;
	private static boolean checkReset = false;
	protected static Properties testProperties = null;
	protected String testDataPath = null;

	/// Deployment services the current test declared with @RequiresService (method + class values).
	/// Captured by the rule before @Before runs; checked in setup() once IO is open.
	private String[] requiredServices = new String[0];

	@Rule
	public final TestWatcher requiresServiceRule = new TestWatcher() {
		@Override
		protected void starting(Description d) {
			java.util.LinkedHashSet<String> names = new java.util.LinkedHashSet<>();
			RequiresService c = (d.getTestClass() != null ? d.getTestClass().getAnnotation(RequiresService.class) : null);
			if(c != null) names.addAll(java.util.Arrays.asList(c.value()));
			RequiresService m = d.getAnnotation(RequiresService.class);
			if(m != null) names.addAll(java.util.Arrays.asList(m.value()));
			requiredServices = names.toArray(new String[0]);
		}
	};
	
	@Before
	public void setup() {
		
		if(testProperties == null){
			testProperties = new Properties();
			try {
				InputStream fis = ClassLoader.getSystemResourceAsStream("./resource.properties"); 
				testProperties.load(fis);
				fis.close();
			} catch (IOException e) {
				logger.error(e);
				return;
			}
		}
		OlioModelNames.use();
		if(!checkReset) {
			checkReset = true;
			resetDataSchema = Boolean.parseBoolean(testProperties.getProperty("test.db.reset"));
		}
		testDataPath = testProperties.getProperty("test.data.path");
		/// Credentials (KI-11): the tracked resource.properties keeps every *.authorizationToken blank.
		/// Fill those same keys from -D / AM7_* env / a gitignored resource.local.properties so no
		/// consumer changes and nothing secret is ever committed. Must run before anything reads a
		/// token (LlmTestGate below, the VectorUtil in resetIO). Values are never logged.
		SecretTestGate.resolve(testProperties);
		/// Opportunistic Ollama unload before GPU-heavy work. OFF unless the test properties turn it
		/// on — a large model (gpt-oss:120b) costs more to reload than the freed VRAM saves, and the
		/// picture-book tests alternate LLM and SD work repeatedly. TestPictureBookFull's
		/// unload-verification test calls unloadAll(true) directly, so it is unaffected.
		OllamaModelUtil.setUnloadEnabled(Boolean.parseBoolean(testProperties.getProperty(OllamaModelUtil.CONFIG_KEY)));
		/// Checkpoints come from the Swarm node's own model list, not from names pinned in
		/// resource.properties (inventory is per-node; Stephen roams between two Swarm boxes). Resolved
		/// once per JVM and written back into test.swarm.model / test.swarm.refinerModel, then re-used as
		/// the fallback checkpoint so nothing drifts from what this node actually has (KI-39).
		SdTestGate.resolveInstalledCheckpoints(testProperties);
		org.cote.accountmanager.olio.sd.SDUtil.setDefaultModel(testProperties.getProperty(SdTestGate.PROP_SWARM_MODEL));
		/// Chat render-path switch (P2-7; chat-only since Phase 10 P10-1): the test properties pin chat to v3.
		/// Re-pinned on every @Before, so a test that flips it and dies before its finally cannot leak v1
		/// into the next class.
		org.cote.accountmanager.olio.picturebook.PbRenderPath.configure(
			testProperties.getProperty(org.cote.accountmanager.olio.picturebook.PbRenderPath.CHAT_CONFIG_KEY));
		/// LLM route/tier: local Ollama container first, then Azure via LiteLLM (LITELLM_LIVE only), then
		/// the LAN Spark. Resolved once per JVM; rewrites test.llm.ollama.server to the tier's direct URL
		/// and adds test.llm.route / test.llm.resolvedTier / test.llm.connection.* / test.llm.model.*.
		/// One `[LLM-GATE] ...` line in the log says what was chosen. See LlmTestGate.
		LlmTestGate.resolve(testProperties);
		/// Must precede any HTTP call (the shared Client caches it). The old 360s default killed every
		/// FLUX.2 composite mid-generation on the local iGPU - see ClientUtil.
		String readTo = testProperties.getProperty(org.cote.accountmanager.util.ClientUtil.READ_TIMEOUT_CONFIG_KEY);
		if(readTo != null && !readTo.isBlank()) {
			try { org.cote.accountmanager.util.ClientUtil.setReadTimeoutSeconds(Integer.parseInt(readTo.trim())); }
			catch(NumberFormatException nfe) { logger.warn("Invalid http.read.timeout='" + readTo + "'"); }
		}
		
		/// NOTE: The current setup will throw an error if trying to deserialize a model whose schema has not yet been loaded.  This was done intentionally to only support intentionally loaded schemas
		
		IOFactory.addPermittedPath("c:\\tmp\\xpic");

		/// USE FILE
		// resetIO(null);
		
		/// USE FILE ARCHIVE (7z)
		/// There are some latent bugs in using the File Archive format, plus it's incredibly slow
		/// resetIO("./test.7z");

		/// USE POSTGRESQL or H2
		/// A -Dtest.db.* on the mvn command line wins over resource.properties, so a run can target a
		/// different test database (e.g. the Docker stack's am7-pg) without editing a tracked file.
		resetIO(dbProperty("test.db.url"), dbProperty("test.db.user"), dbProperty("test.db.password"));

		/// Deployment service switches: one `[SERVICE-GATE] llm=.. sd=..` line per JVM, published as
		/// test.service.<name>.enabled; then skip (never pass) when a @RequiresService service is off.
		ServiceTestGate.resolve(testProperties);
		ServiceTestGate.require(requiredServices);
	}
	
	private String dbProperty(String key) {
		String sys = System.getProperty(key);
		return (sys != null && !sys.isBlank()) ? sys : testProperties.getProperty(key);
	}

	@After
	public void tearDown() throws Exception{
		logger.info("Shutting down");
		IOSystem.close();
		ioContext = null;
		orgContext = null;
	}
	
	//protected void resetIO(FileStore store, boolean follow) {
	protected void resetIO(String storeName) {
		IOProperties props = new IOProperties();
		props.setDataSourceName(storeName);

		resetIO(RecordIO.FILE, props);
	}
	protected void resetIO(String dataUrl, String dataUser, String dataPassword) {
		IOProperties props = new IOProperties();
		props.setDataSourceUrl(dataUrl);
		props.setDataSourceUserName(dataUser);
		props.setDataSourcePassword(dataPassword);
		
		
		// Force schema rebuild
		//   - This will destroy all tables and sequences, remove all stream data, and delete all keystores
		props.setReset(resetDataSchema);
		resetDataSchema = false;
		props.setSchemaCheck(false);
		props.setDropColumns(Boolean.parseBoolean(testProperties.getProperty("db.schema.dropColumns")));
		props.setRepairColumnTypes(Boolean.parseBoolean(testProperties.getProperty("db.schema.repairColumnTypes")));
		resetIO(RecordIO.DATABASE, props);
	}
	protected void resetIO(RecordIO ioType, IOProperties properties) {
		logger.info("Reset IO");
		clearIO();
		
		boolean error = false;
		OrganizationContext octx = null;
		try {
			ioContext = IOSystem.open(ioType, properties);
			octx = ioContext.getOrganizationContext(organizationPath, OrganizationEnumType.DEVELOPMENT);
			assertNotNull("Context was null", octx);
			if(!octx.isInitialized()) {
				logger.info("Creating organization " + organizationPath);
				octx.createOrganization();
			}
			else {
				logger.debug("Working with existing organization " + organizationPath);
			}
			VectorUtil vectorUtil = new VectorUtil(LLMServiceEnumType.valueOf(testProperties.getProperty("test.embedding.type").toUpperCase()), testProperties.getProperty("test.embedding.server"), testProperties.getProperty("test.embedding.authorizationToken"));
			/// Configurable embedding dimensions, synced to the common.vectorExt.embedding column
			/// (setEmbeddingDimensions enforces the match and throws on mismatch).
			int embeddingDimensions = Integer.parseInt(testProperties.getProperty("test.embedding.dimensions", String.valueOf(org.cote.accountmanager.tools.EmbeddingUtil.DEFAULT_EMBEDDING_DIMENSIONS)));
			vectorUtil.getEmbedUtil().setEmbeddingDimensions(embeddingDimensions);
			/// Model name for OpenAI-shaped embedding endpoints (Ollama /v1/embeddings, LiteLLM). Blank
			/// keeps the LOCAL .42:8123 service, which takes no model - the setter normalizes blank to null.
			String embeddingModel = testProperties.getProperty("test.embedding.model");
			if(embeddingModel != null && !embeddingModel.isBlank()) {
				vectorUtil.getEmbedUtil().setEmbeddingModel(embeddingModel);
			}
			ioContext.setVectorUtil(vectorUtil);
		} catch (StackOverflowError | Exception e) {
			logger.error(e);
			e.printStackTrace();
			error = true;
		}
		
		assertFalse("Error encountered", error);

		assertTrue("Expected org to be initialized", octx.isInitialized());
		orgContext = octx;
	}
	
	protected void clearIO() {
		IOSystem.close();
		ioContext = null;
		orgContext = null;
	}
	
	
	protected BaseRecord getCreateData(BaseRecord user, String name, String contentType, byte[] data, String path, long organizationId) {
		BaseRecord dir = ioContext.getPathUtil().makePath(user, ModelNames.MODEL_GROUP, path, "DATA", organizationId);
		BaseRecord dat = ioContext.getRecordUtil().getRecord(user, ModelNames.MODEL_DATA, name, 0L, (long)dir.get(FieldNames.FIELD_ID), organizationId);
		if(dat == null) {
			dat = newData(user, name, contentType, data, path, organizationId);
			ioContext.getRecordUtil().createRecord(dat);
		}
		return dat;
	}
	protected BaseRecord newData(BaseRecord user, String name, String contentType, byte[] data, String path, long organizationId) {
		BaseRecord rec = null;
		boolean error = false;
		try {
			rec = RecordFactory.model(ModelNames.MODEL_DATA).newInstance();
			ioContext.getRecordUtil().applyNameGroupOwnership(user, rec, name, path, organizationId);
			rec.set(FieldNames.FIELD_CONTENT_TYPE, contentType);
			rec.set(FieldNames.FIELD_BYTE_STORE, data);
		} catch (Exception e) {
			logger.error(e);
			
			error = true;
		}
		assertNotNull("Record is null", rec);
		assertFalse("Encountered an error", error);
		return rec;
	}

	protected BaseRecord getInferredOwnerPolicyFunction() {
		PolicyType record = JSONUtil.importObject(ResourceUtil.getInstance().getPolicyResource("ownerFunction"), LooseRecord.class, RecordDeserializerConfig.getUnfilteredModule()).toConcrete();
		FactType match = record.getRules().get(0).getPatterns().get(0).getMatch();
		//match.setSourceData(ownerPolicyFunction.getBytes());
		String policyFunction = ResourceUtil.getInstance().getFunctionResource("ownerPolicy");
		if(policyFunction == null) {
			logger.error("Failed to load ownerPolicyFunction.js");
		}
		match.setSourceData(policyFunction.getBytes());
		return record;
	}
	

	protected OrganizationContext getTestOrganization(String path) {
		OrganizationContext orgContext = ioContext.getOrganizationContext(path, OrganizationEnumType.DEVELOPMENT);
		if(!orgContext.isInitialized()) {
			try {
				orgContext.createOrganization();
			} catch (SystemException e) {
				logger.error(e);
			}
		}
		return orgContext;
	}
	protected BaseRecord getCreateUser(String name) {
		return getCreateUser(name, orgContext);
	}
	protected BaseRecord getCreateUser(String name, OrganizationContext org) {
		Factory mf = ioContext.getFactory();
		return mf.getCreateUser(org.getAdminUser(), name, org.getOrganizationId());
	}
	protected BaseRecord getData(BaseRecord owner, String name, String path) {
		BaseRecord dat = null;
		BaseRecord group = ioContext.getPathUtil().makePath(owner, ModelNames.MODEL_GROUP, path, GroupEnumType.DATA.toString(), owner.get(FieldNames.FIELD_ORGANIZATION_ID));
		if(group != null) {
			Query q = QueryUtil.createQuery(ModelNames.MODEL_DATA, FieldNames.FIELD_GROUP_ID, group.get(FieldNames.FIELD_ID));
			q.field(FieldNames.FIELD_NAME,  name);
			q.planMost(true);
			dat = ioContext.getSearch().findRecord(q);
			//dat = ioContext.getRecordUtil().getRecord(owner, ModelNames.MODEL_DATA, name, 0, group.get(FieldNames.FIELD_ID), owner.get(FieldNames.FIELD_ORGANIZATION_ID));

		}
		else {
			logger.warn("Group is null: " + path);
		}
		return dat;
	}
	protected BaseRecord getCreateData(BaseRecord owner, String name, String path, String textContents) {
		BaseRecord dat = getData(owner, name, path);
		BaseRecord datT = null;

		if(dat == null) {
			try {
				datT = RecordFactory.newInstance(ModelNames.MODEL_DATA);
				datT.set(FieldNames.FIELD_NAME, name);
				datT.set(FieldNames.FIELD_GROUP_PATH, path);
				datT.set(FieldNames.FIELD_BYTE_STORE, textContents.getBytes());
				datT.set(FieldNames.FIELD_CONTENT_TYPE, "text/plain");
				dat = ioContext.getFactory().newInstance(ModelNames.MODEL_DATA, owner, datT, null);
				ioContext.getRecordUtil().createRecord(dat);
	
			} catch (FieldException | ModelNotFoundException | ValueException | FactoryException e) {
				logger.error(e);
			}
		}
		return dat;
	}
	
	protected BaseRecord getCreateDocument(BaseRecord user, String path) {
		File f = new File(path);
		String content = null;
		if(path.endsWith(".pdf")) {
			content = DocumentUtil.readPDF(path);
		}
		else {
			content = DocumentUtil.readDocument(path);
		}
		assertTrue("Content was null", content != null && content.trim().length() > 0);
		return getCreateData(user, f.getName(), "~/Data", content);
	}
	
	protected BaseRecord getCreateFileData(BaseRecord user, String groupPath, String filePath) throws FieldException, ValueException, ModelNotFoundException, FactoryException, IndexException, ReaderException, IOException, ModelException {
		String dataName = filePath.replaceAll("\\\\", "/");
		dataName = dataName.substring(dataName.lastIndexOf("/") + 1);
        return getCreateFileData(user, groupPath, filePath, dataName);
	}
	
	protected BaseRecord getCreateFileData(BaseRecord user, String groupPath, String filePath, String dataName) throws FieldException, ValueException, ModelNotFoundException, FactoryException, IndexException, ReaderException, IOException, ModelException {
		BaseRecord data = null;
		BaseRecord dir = ioContext.getPathUtil().findPath(user, ModelNames.MODEL_GROUP, groupPath, GroupEnumType.DATA.toString(), user.get(FieldNames.FIELD_ORGANIZATION_ID));
		if(dir != null) {
			data = ioContext.getAccessPoint().findByNameInGroup(user, ModelNames.MODEL_DATA, dir.get(FieldNames.FIELD_OBJECT_ID), dataName);
			if(data != null) {
				return data;
			}
		}
		
		byte[] fdata = FileUtil.getFile(filePath);

		ParameterList plist = ParameterList.newParameterList(FieldNames.FIELD_PATH, groupPath);
		plist.parameter(FieldNames.FIELD_NAME, dataName);

		data = ioContext.getFactory().newInstance(ModelNames.MODEL_DATA, user, null, plist);
		data.set(FieldNames.FIELD_NAME, dataName);
		data.set(FieldNames.FIELD_CONTENT_TYPE, ContentTypeUtil.getTypeFromExtension(dataName));
		
		BaseRecord stream = null;
		if(fdata.length == 0) {
			throw new ValueException("Invalid file: " + filePath);
		}
		if(fdata.length > ByteModelUtil.MAXIMUM_BYTE_LENGTH) {
			/// NOTE: When creating a stream, and creating segments separately, and then attaching that stream to another object
			/// The size re-calculation done in the segment writer will affect the persistence layer, not the instance of the stream object
			/// If the size is needed in the current context, such as below where a data object is stored as a stream, and then a thumbnail created, then:
			///		a) set the size on the stream, if known
			///		b) or, if all segments are present, write the segments with the stream
			///		c) or, re-read the stream after writing the segment
			///	Both (a) and (c) are done below
			stream = ioContext.getFactory().newInstance(ModelNames.MODEL_STREAM, user, null, plist);
			stream.set(FieldNames.FIELD_CONTENT_TYPE, data.get(FieldNames.FIELD_CONTENT_TYPE));
			stream.set(FieldNames.FIELD_SIZE, (long)fdata.length);
			stream.set(FieldNames.FIELD_TYPE, StreamEnumType.FILE);
			//List<BaseRecord> segs = stream.get(FieldNames.FIELD_SEGMENTS);
			logger.info("Invoke create on stream");
			stream = ioContext.getAccessPoint().create(user, stream);
			
			//logger.info(stream.toFullString());
			
			BaseRecord seg = RecordFactory.newInstance(ModelNames.MODEL_STREAM_SEGMENT);
			seg.set(FieldNames.FIELD_STREAM, fdata);
			seg.set(FieldNames.FIELD_STREAM_ID, stream.get(FieldNames.FIELD_OBJECT_ID));
			logger.info("Invoke create on segment");
			ioContext.getRecordUtil().createRecord(seg);

			
			stream = ioContext.getAccessPoint().findByObjectId(user, ModelNames.MODEL_STREAM, stream.get(FieldNames.FIELD_OBJECT_ID));
			data.set(FieldNames.FIELD_STREAM, stream);
			data.set(FieldNames.FIELD_SIZE, stream.get(FieldNames.FIELD_SIZE));
		}
		else {
			data.set(FieldNames.FIELD_BYTE_STORE, fdata);
		}
		logger.info("Invoke create on data");
		data = ioContext.getAccessPoint().create(user, data);
		if (stream != null) {
			StreamUtil.boxStream(stream, false);
			StreamUtil.clearUnboxedStream(stream);
			//StreamUtil.clearAllUnboxedStreams();
		}
		if(ThumbnailUtil.canCreateThumbnail(data)) {
			BaseRecord trec = ThumbnailUtil.getCreateThumbnail(data, 50, 50);
			assertNotNull("Thumbnail record is null", trec);
			assertTrue("Failed to emit file", FileUtil.emitFile("./thumb.png", (byte[])trec.get(FieldNames.FIELD_BYTE_STORE)));
		}
		else {
			logger.error("Cannot create thumbnail from data");
		}
		return data;
	}
	
}


