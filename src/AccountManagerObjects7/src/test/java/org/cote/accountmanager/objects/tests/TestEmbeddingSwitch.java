package org.cote.accountmanager.objects.tests;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.cote.accountmanager.exceptions.ServiceDisabledException;
import org.cote.accountmanager.io.OrganizationContext;
import org.cote.accountmanager.io.ParameterList;
import org.cote.accountmanager.record.BaseRecord;
import org.cote.accountmanager.schema.FieldNames;
import org.cote.accountmanager.schema.ModelNames;
import org.cote.accountmanager.util.ServerConfigUtil;
import org.cote.accountmanager.util.VectorUtil;
import org.cote.accountmanager.util.VectorUtil.ChunkEnumType;
import org.junit.Assume;
import org.junit.Test;

/// The embedding switch against the LIVE embedding server (test.embedding.server) and am7db's pgvector column.
///
///  - embedding ON: createVectorStore really embeds and writes chunks (countVectorStore > 0), and find() returns them.
///  - embedding OFF: createVectorStore returns an EMPTY list (never null) and - the damage the guard exists to
///    prevent - the EXISTING store is NOT deleted (the replace-delete is below the guard); find() returns empty;
///    an explicit AccessPoint.vectorize is refused with ServiceDisabledException(embedding) after authorization,
///    and a stranger's vectorize of the same record is a plain false (never a 503).
///  - ON again: the store is still the original one and searchable.
///
/// Subject: svcEmbedUser (plain user of /Development/ServiceSwitch); stranger svcEmbedStranger. The /System admin
/// principal only toggles the switch. Switches snapshotted/restored in finally; the test's vectors are deleted.
public class TestEmbeddingSwitch extends BaseTest {

	private static final String ORG = "/Development/ServiceSwitch";
	private static final String TEXT = "The lighthouse keeper rowed out at dawn to repair the lantern. "
		+ "Gulls circled the rocks while the tide turned, and by noon the lamp was burning again over the harbour.";

	@Test
	public void TestEmbeddingOffSkipsWithoutDeletingAndOnWrites() throws Exception {
		Assume.assumeTrue("SKIPPED: pgvector is not enabled on this test DB. This is NOT a pass.", VectorUtil.isVectorSupported());
		Map<String, Boolean> snapshot = ServiceTestGate.snapshot();
		OrganizationContext o = getTestOrganization(ORG);
		BaseRecord u = getCreateUser("svcEmbedUser", o);
		BaseRecord stranger = getCreateUser("svcEmbedStranger", o);
		assertNotNull(u);
		assertNotNull(stranger);
		VectorUtil vu = ioContext.getVectorUtil();
		assertNotNull(vu);
		BaseRecord note = null;
		try {
			ParameterList plist = ParameterList.newParameterList(FieldNames.FIELD_PATH, "~/Notes");
			plist.parameter(FieldNames.FIELD_NAME, "svc-embed-" + UUID.randomUUID());
			BaseRecord n = ioContext.getFactory().newInstance(ModelNames.MODEL_NOTE, u, null, plist);
			n.set(FieldNames.FIELD_TEXT, TEXT);
			note = ioContext.getAccessPoint().create(u, n);
			assertNotNull("note", note);
			note = ioContext.getAccessPoint().findByObjectId(u, ModelNames.MODEL_NOTE, note.get(FieldNames.FIELD_OBJECT_ID));
			assertNotNull("note re-read", note);

			/// ON: real embeddings from the live server.
			assertTrue(ServiceTestGate.setEnabled(ServerConfigUtil.SERVER_EMBEDDING, true));
			assertTrue(VectorUtil.isEmbeddingEnabled());
			/// createVectorStore only BUILDS the chunk records; AccessPoint.vectorize is the production path that
			/// builds AND writes them, so the ON leg goes through it.
			assertTrue("embedding ON: the owner's vectorize embeds via the live server (" + testProperties.getProperty("test.embedding.server")
				+ ") and writes the store", ioContext.getAccessPoint().vectorize(u, ModelNames.MODEL_NOTE, (String) note.get(FieldNames.FIELD_OBJECT_ID), ChunkEnumType.WORD, 500));
			List<BaseRecord> built = vu.createVectorStore(note, TEXT, ChunkEnumType.WORD, 500);
			assertFalse("ON: createVectorStore builds embedded chunks", built.isEmpty());
			int stored = vu.countVectorStore(note);
			assertTrue("vectors persisted: " + stored, stored > 0);
			List<BaseRecord> foundOn = vu.find(note, "lighthouse lantern repair");
			assertFalse("ON: find returns the stored chunks", foundOn.isEmpty());

			/// OFF: skip, and the existing store survives (both overloads).
			assertTrue(ServiceTestGate.setEnabled(ServerConfigUtil.SERVER_EMBEDDING, false));
			assertFalse(VectorUtil.isEmbeddingEnabled());
			List<BaseRecord> skipped = vu.createVectorStore(note, ChunkEnumType.WORD, 500);
			assertNotNull("never null", skipped);
			assertTrue("OFF: skipped", skipped.isEmpty());
			assertEquals("OFF: the replace path did NOT delete the existing store", stored, vu.countVectorStore(note));
			List<BaseRecord> skipped2 = vu.createVectorStore(note, TEXT, ChunkEnumType.WORD, 500);
			assertTrue(skipped2.isEmpty());
			assertEquals("OFF: nothing appended", stored, vu.countVectorStore(note));
			assertTrue("OFF: find returns empty (no query embedding is made)", vu.find(note, "lighthouse lantern repair").isEmpty());

			/// OFF: explicit vectorize refused after authorization; a stranger is a plain false first.
			String oid = note.get(FieldNames.FIELD_OBJECT_ID);
			assertFalse("a stranger's vectorize is a plain false, never a 503",
				ioContext.getAccessPoint().vectorize(stranger, ModelNames.MODEL_NOTE, oid, ChunkEnumType.WORD, 500));
			assertFalse("a missing record is a plain false",
				ioContext.getAccessPoint().vectorize(u, ModelNames.MODEL_NOTE, UUID.randomUUID().toString(), ChunkEnumType.WORD, 500));
			try {
				ioContext.getAccessPoint().vectorize(u, ModelNames.MODEL_NOTE, oid, ChunkEnumType.WORD, 500);
				fail("the owner's explicit vectorize must be refused while embedding is off");
			}
			catch(ServiceDisabledException e) {
				assertEquals(ServerConfigUtil.SERVER_EMBEDDING, e.getService());
			}
			assertEquals("the refused vectorize deleted nothing", stored, vu.countVectorStore(note));

			/// ON again: the original store is intact and searchable.
			assertTrue(ServiceTestGate.setEnabled(ServerConfigUtil.SERVER_EMBEDDING, true));
			assertEquals(stored, vu.countVectorStore(note));
			assertFalse(vu.find(note, "harbour lamp").isEmpty());
		}
		finally {
			if(note != null) {
				try {
					vu.deleteVectorStore(note);
				}
				catch(Exception e) {
					logger.warn("vector cleanup: " + e.getMessage());
				}
			}
			assertTrue(ServiceTestGate.restore(snapshot));
		}
	}
}
