package org.cote.accountmanager.objects.tests;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.cote.accountmanager.io.OrganizationContext;
import org.cote.accountmanager.io.ParameterList;
import org.cote.accountmanager.mcp.server.Am7ToolProvider;
import org.cote.accountmanager.mcp.server.McpJsonRpc;
import org.cote.accountmanager.mcp.server.McpSession;
import org.cote.accountmanager.record.BaseRecord;
import org.cote.accountmanager.schema.FieldNames;
import org.cote.accountmanager.schema.ModelNames;
import org.cote.accountmanager.util.ServerConfigUtil;
import org.cote.accountmanager.util.VectorUtil;
import org.cote.accountmanager.util.VectorUtil.ChunkEnumType;
import org.junit.Assume;
import org.junit.Test;

/// F1 (2026-12-25): vector search is bound to one organization. Two organizations, one plain user each, each
/// owning a vectorized data.note with distinctive text (live embedding server, am7db pgvector).
///
/// Before the fix HYBRID_SQL had no organizationId condition and a null reference set id=0 / type=null, which
/// matches EVERY row in EVERY org: the unscoped search below returned org B's chunk to org A (its text contains
/// the query's keywords, so the keyword CTE alone matches it), the reference-less find(null, ...) overload
/// returned rows instead of nothing, and am7_vector_search with no / a foreign reference printed org B's content.
/// Every assertion marked [old: fails] would fail on that code.
///
/// Subjects: vscopeUserA (/Development/VectorScopeA), vscopeUserB (/Development/VectorScopeB). Never the admin.
public class TestVectorOrgScope extends BaseTest {

	private static final String ORG_A = "/Development/VectorScopeA";
	private static final String ORG_B = "/Development/VectorScopeB";

	private BaseRecord note(BaseRecord u, String text) throws Exception {
		ParameterList plist = ParameterList.newParameterList(FieldNames.FIELD_PATH, "~/Notes");
		plist.parameter(FieldNames.FIELD_NAME, "vscope-" + UUID.randomUUID());
		BaseRecord n = ioContext.getFactory().newInstance(ModelNames.MODEL_NOTE, u, null, plist);
		n.set(FieldNames.FIELD_TEXT, text);
		BaseRecord created = ioContext.getAccessPoint().create(u, n);
		assertNotNull("note", created);
		BaseRecord rec = ioContext.getAccessPoint().findByObjectId(u, ModelNames.MODEL_NOTE, created.get(FieldNames.FIELD_OBJECT_ID));
		assertNotNull("note re-read", rec);
		assertTrue("vectorize " + rec.get(FieldNames.FIELD_NAME), ioContext.getAccessPoint().vectorize(u, ModelNames.MODEL_NOTE, (String) rec.get(FieldNames.FIELD_OBJECT_ID), ChunkEnumType.WORD, 500));
		return rec;
	}

	private static boolean anyFromOrg(List<BaseRecord> hits, long orgId) {
		return hits.stream().anyMatch(h -> VectorUtil.getOrganizationId(h) == orgId);
	}

	private static String text(McpJsonRpc.ToolResult r) {
		assertNotNull(r);
		return r.getContent().isEmpty() ? "" : r.getContent().get(0).getText();
	}

	@Test
	public void TestVectorSearchNeverCrossesOrganizations() throws Exception {
		Assume.assumeTrue("SKIPPED: pgvector is not enabled on this test DB. This is NOT a pass.", VectorUtil.isVectorSupported());
		Map<String, Boolean> snapshot = ServiceTestGate.snapshot();
		assertTrue(ServiceTestGate.setEnabled(ServerConfigUtil.SERVER_EMBEDDING, true));
		OrganizationContext oa = getTestOrganization(ORG_A);
		OrganizationContext ob = getTestOrganization(ORG_B);
		BaseRecord ua = getCreateUser("vscopeUserA", oa);
		BaseRecord ub = getCreateUser("vscopeUserB", ob);
		assertNotNull(ua);
		assertNotNull(ub);
		long orgA = oa.getOrganizationId();
		long orgB = ob.getOrganizationId();
		assertTrue(orgA != orgB);
		VectorUtil vu = ioContext.getVectorUtil();
		assertNotNull(vu);

		String query = "periwinkle zeppelin cartographer";
		BaseRecord noteA = null;
		BaseRecord noteB = null;
		try {
			noteA = note(ua, "The lighthouse keeper rowed out at dawn to repair the lantern over the harbour.");
			noteB = note(ub, "The periwinkle zeppelin cartographer mapped the northern glaciers for the secret survey of Velmora.");

			/// Control: org B's chunk exists and is found by an org-B scoped search, so its absence below is the scope.
			List<BaseRecord> bOwn = vu.find(orgB, null, null, new BaseRecord[0], new String[] {ModelNames.MODEL_VECTOR_MODEL_STORE}, query, 50, 60, false);
			assertTrue("control: org B finds its own chunk", anyFromOrg(bOwn, orgB));

			/// [old: fails] A reference-less search scoped to org A never returns an org-B row.
			List<BaseRecord> aUnref = vu.find(orgA, null, null, new BaseRecord[0], new String[] {ModelNames.MODEL_VECTOR_MODEL_STORE}, query, 50, 60, false);
			assertFalse("org A's unscoped-reference search returned an org B chunk", anyFromOrg(aUnref, orgB));
			assertFalse("org A's search returned nothing outside org A", aUnref.stream().anyMatch(h -> VectorUtil.getOrganizationId(h) != orgA));

			/// [old: fails] A null reference with no explicit organization is refused (empty), not searched globally.
			assertTrue("find(null, ...) with no organization is refused",
				vu.find(null, null, new BaseRecord[0], new String[] {ModelNames.MODEL_VECTOR_MODEL_STORE}, query, 50, 60, false).isEmpty());
			assertTrue("find(null, query) is refused", vu.find((BaseRecord) null, query).isEmpty());

			/// A foreign reference with the caller's organization is refused (organization mismatch).
			assertTrue("org A cannot search org B's note by reference", vu.find(orgA, noteB, ModelNames.MODEL_NOTE, query, 50, 60, false).isEmpty());

			/// Org A still retrieves its own.
			List<BaseRecord> aOwn = vu.find(orgA, noteA, ModelNames.MODEL_NOTE, "lighthouse lantern harbour", 10, 60, false);
			assertFalse("org A finds its own chunk", aOwn.isEmpty());
			assertFalse(anyFromOrg(aOwn, orgB));
			/// The DISTINCT wrapper (two extra bind parameters after the org-bound HYBRID_SQL; MemoryUtil's path).
			/// k=0 makes the score 1/rank, so the wrapper's `score >= k` keeps every hit.
			List<BaseRecord> aDistinct = vu.find(orgA, noteA, ModelNames.MODEL_NOTE, "lighthouse lantern harbour", 10, 0.0, true);
			assertFalse("distinct search binds and returns org A's chunk", aDistinct.isEmpty());
			assertFalse(anyFromOrg(aDistinct, orgB));
			List<BaseRecord> unrefDistinct = vu.find(orgA, null, ModelNames.MODEL_NOTE, query, 50, 0.0, true);
			assertFalse("distinct reference-less search never returns org B", anyFromOrg(unrefDistinct, orgB));

			/// MCP am7_vector_search, as org A's user.
			Am7ToolProvider provider = new Am7ToolProvider();
			McpSession session = new McpSession("vscope-" + UUID.randomUUID(), ua);

			/// [old: fails] no reference -> error, and no content printed
			Map<String, Object> noRef = new HashMap<>();
			noRef.put("query", query);
			McpJsonRpc.ToolResult r1 = provider.callTool(session, "am7_vector_search", noRef);
			assertTrue("no reference is an error", r1.isError());
			assertFalse("no org B content", text(r1).contains("Velmora"));

			/// [old: fails] org B's note as the reference -> the same error as a missing record, no content
			Map<String, Object> foreign = new HashMap<>();
			foreign.put("query", query);
			foreign.put("type", ModelNames.MODEL_NOTE);
			foreign.put("objectId", noteB.get(FieldNames.FIELD_OBJECT_ID));
			McpJsonRpc.ToolResult r2 = provider.callTool(session, "am7_vector_search", foreign);
			assertTrue("foreign reference is an error", r2.isError());
			assertFalse("no org B content", text(r2).contains("Velmora"));
			Map<String, Object> missing = new HashMap<>(foreign);
			missing.put("objectId", UUID.randomUUID().toString());
			McpJsonRpc.ToolResult r3 = provider.callTool(session, "am7_vector_search", missing);
			assertTrue(r3.isError());
			assertTrue("denied and absent read the same (no existence oracle): '" + text(r2) + "' vs '" + text(r3) + "'", text(r2).equals(text(r3)));

			/// own reference -> success with org A's content
			Map<String, Object> own = new HashMap<>();
			own.put("query", "lighthouse lantern harbour");
			own.put("type", ModelNames.MODEL_NOTE);
			own.put("objectId", noteA.get(FieldNames.FIELD_OBJECT_ID));
			McpJsonRpc.ToolResult r4 = provider.callTool(session, "am7_vector_search", own);
			assertFalse("own reference succeeds: " + text(r4), r4.isError());
			assertTrue("own content returned: " + text(r4), text(r4).contains("lighthouse"));
			assertFalse(text(r4).contains("Velmora"));
		}
		finally {
			for(BaseRecord n : new BaseRecord[] {noteA, noteB}) {
				if(n != null) {
					try {
						vu.deleteVectorStore(n);
					}
					catch(Exception e) {
						logger.warn("vector cleanup: " + e.getMessage());
					}
				}
			}
			assertTrue(ServiceTestGate.restore(snapshot));
		}
	}
}
