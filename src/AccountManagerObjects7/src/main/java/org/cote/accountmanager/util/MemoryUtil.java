package org.cote.accountmanager.util;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.cote.accountmanager.exceptions.FactoryException;
import org.cote.accountmanager.exceptions.FieldException;
import org.cote.accountmanager.exceptions.ModelNotFoundException;

import org.cote.accountmanager.exceptions.ValueException;
import org.cote.accountmanager.io.IOSystem;
import org.cote.accountmanager.io.ParameterList;
import org.cote.accountmanager.io.Query;
import org.cote.accountmanager.io.QueryUtil;
import org.cote.accountmanager.mcp.McpContextBuilder;
import org.cote.accountmanager.record.BaseRecord;
import org.cote.accountmanager.schema.FieldNames;
import org.cote.accountmanager.schema.type.OrderEnumType;
import org.cote.accountmanager.schema.ModelNames;
import org.cote.accountmanager.schema.type.GroupEnumType;
import org.cote.accountmanager.schema.type.MemoryTypeEnumType;
import org.cote.accountmanager.util.VectorUtil.ChunkEnumType;

public class MemoryUtil {
	public static final Logger logger = LogManager.getLogger(MemoryUtil.class);

	private static final String MEMORY_GROUP_PATH = "~/Memories";

	/// Returns canonical person pair IDs with the lower ID first.
	/// This ensures that the same pair always produces the same (id1, id2)
	/// regardless of which person is system vs user.
	public static long[] canonicalPersonIds(long id1, long id2) {
		if (id1 <= id2) {
			return new long[] { id1, id2 };
		}
		return new long[] { id2, id1 };
	}

	/// Returns two person records in canonical order (lower ID first).
	public static BaseRecord[] canonicalPersonOrder(BaseRecord p1, BaseRecord p2) {
		long id1 = p1.get(FieldNames.FIELD_ID);
		long id2 = p2.get(FieldNames.FIELD_ID);
		if (id1 <= id2) {
			return new BaseRecord[] { p1, p2 };
		}
		return new BaseRecord[] { p2, p1 };
	}

	public static BaseRecord createMemory(BaseRecord user, String content, String summary,
			MemoryTypeEnumType type, int importance, String sourceUri, String conversationId) {
		return createMemory(user, content, summary, type, importance, sourceUri, conversationId, (BaseRecord) null, (BaseRecord) null);
	}

	public static BaseRecord createMemory(BaseRecord user, String content, String summary,
			MemoryTypeEnumType type, int importance, String sourceUri, String conversationId,
			BaseRecord person1, BaseRecord person2) {
		return createMemory(user, content, summary, type, importance, sourceUri, conversationId, null, person1, person2, null);
	}

	/// sourceContext: where in the conversation the memory came from ("messages:<start>-<end>", the chat step's
	/// idempotency key for a replayed range). interaction: the olio.interaction (episode) the memory belongs to; set
	/// in the same phase-2 update as the person refs (the §4.11 item 5 $flex pattern), never through AccessPoint.
	public static BaseRecord createMemory(BaseRecord user, String content, String summary,
			MemoryTypeEnumType type, int importance, String sourceUri, String conversationId, String sourceContext,
			BaseRecord person1, BaseRecord person2, BaseRecord interaction) {

		BaseRecord memory = null;
		try {
			ParameterList plist = ParameterList.newParameterList(FieldNames.FIELD_PATH, MEMORY_GROUP_PATH);
			String baseName = summary != null ? summary.substring(0, Math.min(summary.length(), 48)) : "Memory";
			plist.parameter(FieldNames.FIELD_NAME, baseName + " " + UUID.randomUUID().toString().substring(0, 8));

			memory = IOSystem.getActiveContext().getFactory().newInstance(ModelNames.MODEL_MEMORY, user, null, plist);
			memory.set("content", content);
			memory.set("summary", summary);
			memory.set("memoryType", type);
			memory.set("importance", importance);
			if (sourceUri != null) {
				memory.set("sourceUri", sourceUri);
			}
			if (conversationId != null) {
				memory.set("conversationId", conversationId);
			}
			if (sourceContext != null) {
				memory.set("sourceContext", sourceContext);
			}

			/// Phase 1: Create the memory WITHOUT person fields to avoid policy
			/// evaluation on foreign refs (stubs without group/org will fail policy checks).
			memory = IOSystem.getActiveContext().getAccessPoint().create(user, memory);
			if (memory == null) {
				logger.error("Failed to persist memory record");
				return null;
			}

			/// Phase 2: Set person fields and persist via RecordUtil (bypasses policy).
			long pid1 = 0L, pid2 = 0L;
			if (interaction != null) {
				memory.set("interactionModel", interaction.getSchema());
				memory.set("interaction", interaction);
			}
			if (person1 != null && person2 != null) {
				BaseRecord[] canon = canonicalPersonOrder(person1, person2);
				memory.set("person1Model", canon[0].getSchema());
				memory.set("person1", canon[0]);
				memory.set("person2Model", canon[1].getSchema());
				memory.set("person2", canon[1]);
			}
			if (interaction != null || (person1 != null && person2 != null)) {
				IOSystem.getActiveContext().getRecordUtil().updateRecord(memory);
			}
			if (person1 != null && person2 != null) {

				long[] canonIds = canonicalPersonIds(
					person1.get(FieldNames.FIELD_ID),
					person2.get(FieldNames.FIELD_ID)
				);
				pid1 = canonIds[0];
				pid2 = canonIds[1];
			}

			// Create vector embeddings for semantic search
			createMemoryVectors(user, memory, content, type, conversationId, pid1, pid2);

		} catch (FieldException | ModelNotFoundException | ValueException | FactoryException e) {
			logger.error("Error creating memory: " + e.getMessage());
		}
		return memory;
	}

	private static void createMemoryVectors(BaseRecord user, BaseRecord memory, String content,
			MemoryTypeEnumType type, String conversationId, long personId1, long personId2) {

		VectorUtil vu = IOSystem.getActiveContext().getVectorUtil();
		if (vu == null || !VectorUtil.isEmbeddingEnabled()) {
			logger.warn("Vector support not available, skipping memory vectorization");
			return;
		}

		try {
			ParameterList plist = ParameterList.newParameterList(FieldNames.FIELD_VECTOR_REFERENCE, memory);
			plist.parameter(FieldNames.FIELD_CHUNK, ChunkEnumType.WORD);
			plist.parameter(FieldNames.FIELD_CHUNK_COUNT, 500);
			plist.parameter("content", content);
			plist.parameter("memoryType", type != null ? type.value() : "NOTE");
			plist.parameter("conversationId", conversationId);
			if (personId1 > 0L && personId2 > 0L) {
				plist.parameter("personId1", personId1);
				plist.parameter("personId2", personId2);
			}

			BaseRecord vlist = IOSystem.getActiveContext().getFactory()
				.newInstance(ModelNames.MODEL_VECTOR_MEMORY_LIST, user, null, plist);

			List<BaseRecord> vects = vlist.get(FieldNames.FIELD_VECTORS);
			if (vects != null && !vects.isEmpty()) {
				IOSystem.getActiveContext().getWriter().write(vects.toArray(new BaseRecord[0]));
				logger.info("Created " + vects.size() + " vector chunks for memory");
			}
		} catch (Exception e) {
			logger.error("Error creating memory vectors: " + e.getMessage());
		}
	}

	/// Hybrid (vector + keyword) search over memory embeddings; returns the matching tool.memory records the
	/// caller can READ, best match first, at most `limit`.
	///
	/// Memory vectors live in tool.vectorMemory and reference their tool.memory (createMemoryVectors). Until
	/// 2026-12-26 this searched data.vectorModelStore for vectors referencing the USER record, which no memory
	/// vector does, so it always returned nothing (and returned vector rows, not memories, had it matched).
	///
	/// KI-119 (Stephen 2026-12-31: "what's the point of looking org-wide if they can't read it?"): the vector window is
	/// ranked only among the caller's own memory group (`~/Memories`, the group createMemory writes to and the pair /
	/// person layers query by groupId). Before this the SQL was org-scoped, so other users' closer matches filled the
	/// window and the caller's own memory was dropped (`readable=0 notReadable=30` in a polluted org). The group is
	/// resolved find-only: a caller with no memory group has no memories, and a read creates nothing. Each hit's memory
	/// is still read through AccessPoint as `user` and dropped when that read is refused. Memories the caller can read
	/// in OTHER groups (shared to them) are not ranked; same scope as Layers 1 and 2.
	///
	/// `threshold` is passed to VectorUtil as its `k`, the reciprocal-rank-fusion constant in the score
	/// (1/(k+rank)); it is not a similarity cutoff. The cutoff is `minSimilarity` on the overload below.
	public static List<BaseRecord> searchMemories(BaseRecord user, String query, int limit, double threshold) {
		return searchMemories(user, query, limit, threshold, 0.0);
	}

	/// As above, ranking only memories whose cosine similarity to `query` is >= `minSimilarity` (<= 0: no cutoff).
	/// Without a cutoff the window is always filled, with unrelated memories when nothing relevant exists.
	public static List<BaseRecord> searchMemories(BaseRecord user, String query, int limit, double threshold, double minSimilarity) {
		List<BaseRecord> out = new ArrayList<>();
		VectorUtil vu = IOSystem.getActiveContext().getVectorUtil();
		if (vu == null || !VectorUtil.isEmbeddingEnabled()) {
			logger.warn("Vector support not available for memory search");
			return out;
		}
		if (user == null || query == null || query.trim().isEmpty() || limit <= 0) {
			return out;
		}
		long orgId = VectorUtil.getOrganizationId(user);
		BaseRecord group = findMemoryGroup(user, orgId);
		if (group == null) {
			logger.info("searchMemories: no memory group for the caller; nothing to search");
			return out;
		}
		int window = Math.max(limit * 5, 25);
		List<BaseRecord> hits = vu.findInReferenceGroup(orgId, ModelNames.MODEL_MEMORY, group.get(FieldNames.FIELD_ID),
			new String[] {ModelNames.MODEL_VECTOR_MEMORY}, query, window, threshold, minSimilarity);

		/// Hits are score-ordered chunks; several chunks can point at one memory.
		Set<Long> seen = new HashSet<>();
		int denied = 0;
		for (BaseRecord h : hits) {
			BaseRecord ref = h.get(FieldNames.FIELD_VECTOR_REFERENCE);
			if (ref == null) continue;
			long mid = ref.get(FieldNames.FIELD_ID);
			if (mid <= 0L || !seen.add(mid)) continue;
			BaseRecord mem = findReadableMemory(user, mid, orgId);
			if (mem == null) {
				denied++;
				continue;
			}
			out.add(mem);
			if (out.size() >= limit) break;
		}
		logger.info("searchMemories: hits=" + hits.size() + " memories=" + seen.size() + " readable=" + out.size()
			+ " notReadable=" + denied + " minSimilarity=" + minSimilarity
			+ " similarities=" + hits.stream().limit(10).map(h -> h.hasField(VectorUtil.FIELD_SIMILARITY) && h.get(VectorUtil.FIELD_SIMILARITY) != null ? String.format("%.3f", (double) h.get(VectorUtil.FIELD_SIMILARITY)) : "-").collect(java.util.stream.Collectors.joining(",")));
		return out;
	}

	/// The memory, read as `user` through AccessPoint (PBAC), with person1/person2 populated; null when
	/// absent or not readable by `user`.
	private static BaseRecord findReadableMemory(BaseRecord user, long memoryId, long orgId) {
		try {
			Query q = QueryUtil.createQuery(ModelNames.MODEL_MEMORY, FieldNames.FIELD_ID, memoryId);
			q.field(FieldNames.FIELD_ORGANIZATION_ID, orgId);
			q.planMost(true);
			return IOSystem.getActiveContext().getAccessPoint().find(user, q);
		} catch (Exception e) {
			logger.warn("findReadableMemory " + memoryId + ": " + e.getMessage());
			return null;
		}
	}

	/// Find-only lookup of the caller's memory group (no create, unlike getMemoryGroup); null when it does not exist.
	private static BaseRecord findMemoryGroup(BaseRecord user, long orgId) {
		try {
			return IOSystem.getActiveContext().getPathUtil().findPath(user, ModelNames.MODEL_GROUP, MEMORY_GROUP_PATH,
				GroupEnumType.DATA.toString(), orgId);
		} catch (Exception e) {
			logger.warn("findMemoryGroup: " + e.getMessage());
			return null;
		}
	}

	/// Resolve the memory group for the given user, returning null if unavailable.
	/// The user's ~/Memories group if it exists; never creates it (read paths).
	public static BaseRecord findMemoryGroup(BaseRecord user) {
		if (user == null) return null;
		return IOSystem.getActiveContext().getPathUtil().findPath(
			user, ModelNames.MODEL_GROUP, MEMORY_GROUP_PATH,
			GroupEnumType.DATA.toString(), user.get(FieldNames.FIELD_ORGANIZATION_ID));
	}

	/// Memories of one conversation, read-only (no group is created): the chat timeline's linked memories.
	public static List<BaseRecord> findConversationMemories(BaseRecord user, String conversationId) {
		List<BaseRecord> results = new ArrayList<>();
		if (conversationId == null) return results;
		try {
			BaseRecord group = findMemoryGroup(user);
			if (group == null) return results;
			Query q = QueryUtil.createQuery(ModelNames.MODEL_MEMORY, FieldNames.FIELD_GROUP_ID, group.get(FieldNames.FIELD_ID));
			q.field("conversationId", conversationId);
			q.setRequest(new String[] {FieldNames.FIELD_ID, FieldNames.FIELD_OBJECT_ID, "summary", "content", "memoryType", "importance", "sourceContext", "interaction", "interactionModel", FieldNames.FIELD_CREATED_DATE});
			q.setCache(false);
			org.cote.accountmanager.io.QueryResult qr = IOSystem.getActiveContext().getAccessPoint().list(user, q);
			BaseRecord[] recs = (qr != null ? qr.getResults() : null);
			if (recs != null) results.addAll(Arrays.asList(recs));
		} catch (Exception e) {
			logger.warn("findConversationMemories: " + e.getMessage());
		}
		return results;
	}

	private static BaseRecord getMemoryGroup(BaseRecord user) {
		if (user == null) {
			logger.warn("Cannot resolve memory group: user is null");
			return null;
		}
		return IOSystem.getActiveContext().getPathUtil().makePath(
			user, ModelNames.MODEL_GROUP, MEMORY_GROUP_PATH,
			GroupEnumType.DATA.toString(), user.get(FieldNames.FIELD_ORGANIZATION_ID)
		);
	}

	/// Whether the user's memory group already holds a memory of this conversation with this sourceContext (the replay
	/// idempotency check of the chat memory steps, keyed "messages:<start>-<end>"). Fresh read, never cached.
	public static boolean hasConversationMemoryForContext(BaseRecord user, String conversationId, String sourceContext) {
		if (user == null || conversationId == null || sourceContext == null) return false;
		try {
			BaseRecord group = findMemoryGroup(user);
			if (group == null) return false;
			Query q = QueryUtil.createQuery(ModelNames.MODEL_MEMORY, FieldNames.FIELD_GROUP_ID, group.get(FieldNames.FIELD_ID));
			q.field("conversationId", conversationId);
			q.field("sourceContext", sourceContext);
			q.setRequest(new String[] {FieldNames.FIELD_ID});
			q.setCache(false);
			BaseRecord[] recs = IOSystem.getActiveContext().getSearch().findRecords(q);
			return recs != null && recs.length > 0;
		} catch (Exception e) {
			logger.warn("hasConversationMemoryForContext: " + e.getMessage());
			return false;
		}
	}

	public static List<BaseRecord> getConversationMemories(BaseRecord user, String conversationId) {
		List<BaseRecord> results = new ArrayList<>();
		try {
			BaseRecord group = getMemoryGroup(user);
			if (group == null) {
				return results;
			}
			Query q = QueryUtil.createQuery(ModelNames.MODEL_MEMORY, FieldNames.FIELD_GROUP_ID, group.get(FieldNames.FIELD_ID));
			q.field("conversationId", conversationId);
			q.planMost(true);
			/// Disable cache. CacheDBSearch keys by query hash and
			/// MemoryUtil.createMemory does NOT invalidate matching cache
			/// entries — so a UI/code path that calls this AFTER an early
			/// extract+cache then again after later extracts will keep
			/// receiving the stale early count. Memory views need fresh
			/// reads.
			q.setCache(false);
			BaseRecord[] recs = IOSystem.getActiveContext().getSearch().findRecords(q);
			if (recs != null) {
				results.addAll(Arrays.asList(recs));
			}
		} catch (Exception e) {
			logger.error("Error querying conversation memories: " + e.getMessage());
		}
		return results;
	}

	/// KI-117 (Stephen 2026-12-30): recall layers select importance DESC, then id DESC (newest first among equals), so the
	/// same memories come back for the same data on every run. Before this the pair/person queries were LIMIT n with no
	/// ORDER BY and returned Postgres heap order.
	private static void sortByRecallOrder(Query q) {
		q.addSort("importance", OrderEnumType.DESCENDING).addSort(FieldNames.FIELD_ID, OrderEnumType.DESCENDING);
	}

	private static final java.util.Comparator<BaseRecord> RECALL_ORDER = (a, b) -> {
		int c = Integer.compare(recallNumber(b, "importance").intValue(), recallNumber(a, "importance").intValue());
		return (c != 0 ? c : Long.compare(recallNumber(b, FieldNames.FIELD_ID).longValue(), recallNumber(a, FieldNames.FIELD_ID).longValue()));
	};

	/// Null-safe numeric read for RECALL_ORDER: an absent or null value sorts as 0 (never an NPE mid-sort).
	private static Number recallNumber(BaseRecord r, String field) {
		Object v = (r != null && r.hasField(field) ? r.get(field) : null);
		return (v instanceof Number ? (Number) v : Integer.valueOf(0));
	}

	/// Search for memories belonging to a specific person pair.
	/// Person records are canonicalized so the order doesn't matter.
	public static List<BaseRecord> searchMemoriesByPersonPair(BaseRecord user, BaseRecord person1, BaseRecord person2, int limit) {
		List<BaseRecord> results = new ArrayList<>();
		try {
			BaseRecord group = getMemoryGroup(user);
			if (group == null) {
				return results;
			}
			BaseRecord[] canon = canonicalPersonOrder(person1, person2);
			Query q = QueryUtil.createQuery(ModelNames.MODEL_MEMORY, FieldNames.FIELD_GROUP_ID, group.get(FieldNames.FIELD_ID));
			q.field("person1", canon[0]);
			q.field("person2", canon[1]);
			q.planMost(true);
			sortByRecallOrder(q);
			q.setRequestRange(0L, limit);
			BaseRecord[] recs = IOSystem.getActiveContext().getSearch().findRecords(q);
			if (recs != null) {
				results.addAll(Arrays.asList(recs));
			}
		} catch (Exception e) {
			logger.error("Error querying person pair memories: " + e.getMessage());
		}
		return results;
	}

	/// Search for all memories involving a specific person (as either person1 or person2).
	public static List<BaseRecord> searchMemoriesByPerson(BaseRecord user, BaseRecord person, int limit) {
		List<BaseRecord> results = new ArrayList<>();
		try {
			BaseRecord group = getMemoryGroup(user);
			if (group == null) {
				return results;
			}
			Query q1 = QueryUtil.createQuery(ModelNames.MODEL_MEMORY, FieldNames.FIELD_GROUP_ID, group.get(FieldNames.FIELD_ID));
			q1.field("person1", person);
			q1.planMost(true);
			sortByRecallOrder(q1);
			q1.setRequestRange(0L, limit);
			BaseRecord[] recs1 = IOSystem.getActiveContext().getSearch().findRecords(q1);
			if (recs1 != null) {
				results.addAll(Arrays.asList(recs1));
			}

			Query q2 = QueryUtil.createQuery(ModelNames.MODEL_MEMORY, FieldNames.FIELD_GROUP_ID, group.get(FieldNames.FIELD_ID));
			q2.field("person2", person);
			q2.planMost(true);
			sortByRecallOrder(q2);
			q2.setRequestRange(0L, limit);
			BaseRecord[] recs2 = IOSystem.getActiveContext().getSearch().findRecords(q2);
			if (recs2 != null) {
				for (BaseRecord r : recs2) {
					long rid = r.get(FieldNames.FIELD_ID);
					boolean dup = results.stream().anyMatch(existing -> (long) existing.get(FieldNames.FIELD_ID) == rid);
					if (!dup) {
						results.add(r);
					}
				}
			}

			/// Each half above is already its own top-limit in recall order, so the merged top-limit is among them.
			results.sort(RECALL_ORDER);
			if (results.size() > limit) {
				results = new ArrayList<>(results.subList(0, limit));
			}
		} catch (Exception e) {
			logger.error("Error querying person memories: " + e.getMessage());
		}
		return results;
	}

	/// Phase 3 (chatRefactor2): Search memories by person AND semantic query.
	/// Combines person-filtered retrieval with vector similarity matching.
	/// Returns memories where person matches AND vector similarity > threshold.
	public static List<BaseRecord> searchMemoriesByPersonAndQuery(BaseRecord user, String queryText, long personId, int limit, double threshold) {
		return searchMemoriesByPersonAndQuery(user, queryText, personId, limit, threshold, 0.0);
	}

	/// As above with a cosine-similarity cutoff (see searchMemories(user, query, limit, threshold, minSimilarity)).
	public static List<BaseRecord> searchMemoriesByPersonAndQuery(BaseRecord user, String queryText, long personId, int limit, double threshold, double minSimilarity) {
		List<BaseRecord> results = new ArrayList<>();
		if (queryText == null || queryText.isEmpty()) {
			return results;
		}
		try {
			/// First get vector-similar memories
			List<BaseRecord> vectorResults = searchMemories(user, queryText, limit * 3, threshold, minSimilarity);
			if (vectorResults.isEmpty()) {
				return results;
			}

			/// Filter to only those involving the specified person
			for (BaseRecord mem : vectorResults) {
				long pid1 = getPersonId(mem, "person1");
				long pid2 = getPersonId(mem, "person2");
				if (pid1 == personId || pid2 == personId) {
					results.add(mem);
					if (results.size() >= limit) break;
				}
			}
		} catch (Exception e) {
			logger.error("Error in searchMemoriesByPersonAndQuery: " + e.getMessage());
		}
		return results;
	}

	/// Extract the database ID from a foreign model field on a memory record.
	private static long getPersonId(BaseRecord memory, String fieldName) {
		try {
			BaseRecord person = memory.get(fieldName);
			if (person != null) {
				return person.get(FieldNames.FIELD_ID);
			}
		} catch (Exception e) {
			// field might not be populated
		}
		return 0L;
	}

	/// Search memories across all partners except the excluded one.
	/// Used for gossip/cross-character recall — finds memories involving personId
	/// with anyone OTHER than excludePartnerId, filtered by semantic relevance.
	public static List<BaseRecord> searchCrossCharacterMemories(
			BaseRecord user, long personId, long excludePartnerId,
			String query, int limit, double threshold) {

		List<BaseRecord> results = new ArrayList<>();
		if (query == null || query.isEmpty()) return results;

		try {
			// Get all vector-similar memories
			List<BaseRecord> vectorResults = searchMemories(user, query, limit * 5, threshold);
			if (vectorResults.isEmpty()) return results;

			// Filter: must involve personId but NOT the excluded partner
			for (BaseRecord mem : vectorResults) {
				long pid1 = getPersonId(mem, "person1");
				long pid2 = getPersonId(mem, "person2");
				boolean involvesTarget = (pid1 == personId || pid2 == personId);
				boolean involvesExcluded = (pid1 == excludePartnerId || pid2 == excludePartnerId);
				if (involvesTarget && !involvesExcluded) {
					results.add(mem);
					if (results.size() >= limit) break;
				}
			}
		} catch (Exception e) {
			logger.error("Error in searchCrossCharacterMemories: " + e.getMessage());
		}
		return results;
	}

	public static String formatMemoriesAsContext(List<BaseRecord> memories) {
		if (memories == null || memories.isEmpty()) {
			return "";
		}

		McpContextBuilder ctxBuilder = new McpContextBuilder();
		for (BaseRecord memory : memories) {
			String content = memory.get("content");
			if (content == null) continue;

			String summary = memory.get("summary");
			String memoryType = "NOTE";
			if (memory.hasField("memoryType")) {
				Object mt = memory.get("memoryType");
				if (mt != null) memoryType = mt.toString();
			}

			String uri = "am7://memory/" + (memory.hasField(FieldNames.FIELD_OBJECT_ID)
				? memory.get(FieldNames.FIELD_OBJECT_ID) : "unknown");

			ctxBuilder.addResource(
				uri,
				"urn:am7:tool:memory",
				Map.of(
					"content", content,
					"summary", summary != null ? summary : "",
					"memoryType", memoryType,
					"importance", memory.hasField("importance") ? memory.get("importance") : 5
				),
				true
			);
		}
		return ctxBuilder.build();
	}

	public static List<BaseRecord> extractMemoriesFromResponse(BaseRecord user, String llmResponse,
			String sourceUri, String conversationId) {
		return extractMemoriesFromResponse(user, llmResponse, sourceUri, conversationId, null, null);
	}

	/// OI-3: Overload with person pair records so LLM-extracted memories
	/// are tagged with the character pair for cross-conversation retrieval.
	/// Phase 14d: Includes deduplication — checks for semantically similar existing
	/// memories and merges instead of creating duplicates.
	public static List<BaseRecord> extractMemoriesFromResponse(BaseRecord user, String llmResponse,
			String sourceUri, String conversationId, BaseRecord person1, BaseRecord person2) {

		List<BaseRecord> memories = new ArrayList<>();
		try {
			// Strip markdown code fences if the LLM wrapped the JSON in them
			String cleaned = llmResponse.trim();
			if (cleaned.startsWith("```")) {
				int firstNewline = cleaned.indexOf('\n');
				if (firstNewline > 0) cleaned = cleaned.substring(firstNewline + 1);
				if (cleaned.endsWith("```")) cleaned = cleaned.substring(0, cleaned.length() - 3);
				cleaned = cleaned.trim();
			}

			/// Phase 14d: Pre-fetch existing memories for the person pair to enable dedup
			List<BaseRecord> existingMemories = null;
			if (person1 != null && person2 != null) {
				existingMemories = searchMemoriesByPersonPair(user, person1, person2, 50);
			}

			// Try JSON array parsing first
			int jsonStart = cleaned.indexOf("[");
			int jsonEnd = cleaned.lastIndexOf("]");
			if (jsonStart >= 0 && jsonEnd > jsonStart) {
				try {
					String jsonStr = cleaned.substring(jsonStart, jsonEnd + 1);
					org.json.JSONArray arr = new org.json.JSONArray(jsonStr);
					for (int i = 0; i < arr.length(); i++) {
						org.json.JSONObject obj = arr.getJSONObject(i);
						String content = obj.optString("content", null);
						String summary = obj.optString("summary", null);
						String typeStr = obj.optString("memoryType", "NOTE");
						int importance = obj.optInt("importance", 5);
						if (content == null || content.trim().isEmpty()) continue;
						addOrMergeMemory(user, memories, existingMemories, content, summary, typeStr,
							importance, sourceUri, conversationId, person1, person2);
					}
					return memories;
				} catch (org.json.JSONException je) {
					logger.warn("Memory extraction returned non-JSON response: " + je.getMessage());
				}
			}

			/// JSON is the only supported extraction format.
			/// If the LLM didn't return valid JSON, log full response for diagnosis.
			if (memories.isEmpty()) {
				logger.warn("No memories extracted from response (length=" + cleaned.length() + "): " + cleaned.substring(0, Math.min(500, cleaned.length())));
				if (cleaned.length() > 500) {
					logger.debug("Full extraction response: " + cleaned);
				}
			}
		} catch (Exception e) {
			logger.error("Error parsing memory extraction response: " + e.getMessage());
		}
		return memories;
	}

	/// Phase 2 (MemoryRefactor2): Overload with max-per-segment limit.
	/// Delegates to the 6-arg overload, then truncates to maxPerSegment.
	/// maxPerSegment <= 0 means unlimited (backward compat).
	public static List<BaseRecord> extractMemoriesFromResponse(BaseRecord user, String llmResponse,
			String sourceUri, String conversationId, BaseRecord person1, BaseRecord person2, int maxPerSegment) {

		List<BaseRecord> results = extractMemoriesFromResponse(user, llmResponse, sourceUri, conversationId, person1, person2);
		if (maxPerSegment > 0 && results.size() > maxPerSegment) {
			return new ArrayList<>(results.subList(0, maxPerSegment));
		}
		return results;
	}

	/// Phase 2 (MemoryRefactor2): Filter memories to only those whose memoryType
	/// is in the comma-separated allowedTypes string.
	/// If allowedTypes is null or empty, returns the full list (no filtering).
	public static List<BaseRecord> filterByTypes(List<BaseRecord> memories, String allowedTypes) {
		if (memories == null || memories.isEmpty()) {
			return memories != null ? memories : new ArrayList<>();
		}
		if (allowedTypes == null || allowedTypes.trim().isEmpty()) {
			return memories;
		}
		Set<String> allowed = new HashSet<>();
		for (String t : allowedTypes.split(",")) {
			String trimmed = t.trim();
			if (!trimmed.isEmpty()) {
				allowed.add(trimmed);
			}
		}
		if (allowed.isEmpty()) {
			return memories;
		}
		List<BaseRecord> filtered = new ArrayList<>();
		for (BaseRecord mem : memories) {
			Object mt = mem.get("memoryType");
			if (mt != null && allowed.contains(mt.toString())) {
				filtered.add(mem);
			}
		}
		return filtered;
	}

	/// Shared helper for extractMemoriesFromResponse: dedup-check, then create or merge.
	private static void addOrMergeMemory(BaseRecord user, List<BaseRecord> memories,
			List<BaseRecord> existingMemories, String content, String summary, String typeStr,
			int importance, String sourceUri, String conversationId,
			BaseRecord person1, BaseRecord person2) {
		MemoryTypeEnumType type;
		try {
			type = MemoryTypeEnumType.fromValue(typeStr);
		} catch (IllegalArgumentException e) {
			type = MemoryTypeEnumType.NOTE;
		}

		BaseRecord duplicate = findSemanticDuplicate(user, content, existingMemories);
		if (duplicate != null) {
			BaseRecord merged = mergeMemory(user, duplicate, content, summary, type, importance, sourceUri);
			if (merged != null) {
				memories.add(merged);
				logger.info("Merged duplicate memory (id=" + duplicate.get(FieldNames.FIELD_ID) + ")");
			}
			return;
		}

		BaseRecord mem = createMemory(user, content, summary, type, importance, sourceUri, conversationId,
			person1, person2);
		if (mem != null) {
			memories.add(mem);
			if (existingMemories != null) {
				existingMemories.add(mem);
			}
		}
	}

	/// Cosine similarity at or above which a new memory is treated as a duplicate of an existing one (vector branch).
	/// 0.94 (2026-12-31; the Phase 14 design said 0.92 but the branch never ran): measured with the stack embedder, real
	/// duplicates scored 0.988 / 0.985 / 0.956 while the same sentence with ONE key detail changed scored 0.921 and with
	/// two 0.911. A merge keeps the stored content, so a false positive loses the new fact; 0.92 would have merged it.
	public static final double DEDUP_VECTOR_SIMILARITY = 0.94;

	/// Phase 14d: Find a semantically duplicate memory from the existing list.
	/// Uses vector similarity search if available, falls back to text-based Jaccard similarity.
	/// Threshold: DEDUP_VECTOR_SIMILARITY (0.94) cosine similarity (vector) or 0.85 Jaccard (text fallback).
	public static BaseRecord findSemanticDuplicate(BaseRecord user, String newContent, List<BaseRecord> existingMemories) {
		if (existingMemories == null || existingMemories.isEmpty() || newContent == null) {
			return null;
		}

		/// Vector-based similarity first: the caller's own memory vectors (tool.vectorMemory over ~/Memories) whose cosine
		/// similarity to the new content is >= DEDUP_VECTOR_SIMILARITY, restricted to the candidate list (same person pair).
		/// Until 2026-12-31 this called vu.find(org, user, "tool.vectorMemory", ..., 1, 0.92, true), an overload that
		/// searches data.vectorModelStore for vectors referencing the USER record and uses 0.92 as the RRF constant, so it
		/// could never return a memory vector: dedup only ever ran on the Jaccard fallback (since Phase 14, b397b042).
		VectorUtil vu = IOSystem.getActiveContext().getVectorUtil();
		if (vu != null && VectorUtil.isEmbeddingEnabled()) {
			try {
				long orgId = VectorUtil.getOrganizationId(user);
				BaseRecord group = findMemoryGroup(user, orgId);
				if (group != null) {
					java.util.Map<Long, BaseRecord> byId = new java.util.HashMap<>();
					for (BaseRecord existing : existingMemories) {
						byId.put((long) existing.get(FieldNames.FIELD_ID), existing);
					}
					List<BaseRecord> similar = vu.findInReferenceGroup(orgId, ModelNames.MODEL_MEMORY, group.get(FieldNames.FIELD_ID),
						new String[] {ModelNames.MODEL_VECTOR_MEMORY}, newContent, 10, 60, DEDUP_VECTOR_SIMILARITY);
					for (BaseRecord match : similar) {
						BaseRecord vectorRef = match.get(FieldNames.FIELD_VECTOR_REFERENCE);
						if (vectorRef == null) continue;
						BaseRecord existing = byId.get((long) vectorRef.get(FieldNames.FIELD_ID));
						if (existing != null) {
							logger.info("findSemanticDuplicate: vector match memory id=" + vectorRef.get(FieldNames.FIELD_ID)
								+ " similarity=" + match.get(VectorUtil.FIELD_SIMILARITY));
							return existing;
						}
					}
				}
			} catch (Exception e) {
				logger.debug("Vector dedup check failed, falling back to text: " + e.getMessage());
			}
		}

		/// Fallback: text-based Jaccard similarity on word sets
		java.util.Set<String> newWords = tokenize(newContent);
		for (BaseRecord existing : existingMemories) {
			String existingContent = existing.get("content");
			if (existingContent == null) continue;
			java.util.Set<String> existingWords = tokenize(existingContent);
			double jaccard = jaccardSimilarity(newWords, existingWords);
			if (jaccard >= 0.85) {
				return existing;
			}
		}

		return null;
	}

	/// Phase 14d: Merge a new memory into an existing duplicate.
	/// Keeps the higher importance value and appends the new sourceUri.
	private static BaseRecord mergeMemory(BaseRecord user, BaseRecord existing, String newContent,
			String newSummary, MemoryTypeEnumType newType, int newImportance, String newSourceUri) {
		try {
			int existingImportance = existing.get("importance");
			if (newImportance > existingImportance) {
				existing.set("importance", newImportance);
			}

			/// Combine sourceUris (append new if different)
			String existingUri = existing.get("sourceUri");
			if (newSourceUri != null && (existingUri == null || !existingUri.contains(newSourceUri))) {
				String combined = (existingUri != null ? existingUri + "; " : "") + newSourceUri;
				/// Cap at 512 chars to avoid field overflow
				if (combined.length() > 512) {
					combined = combined.substring(0, 512);
				}
				existing.set("sourceUri", combined);
			}

			/// If the new summary is longer/more specific, use it
			String existingSummary = existing.get("summary");
			if (newSummary != null && (existingSummary == null || newSummary.length() > existingSummary.length())) {
				existing.set("summary", newSummary);
			}

			IOSystem.getActiveContext().getAccessPoint().update(user, existing);
			return existing;
		} catch (Exception e) {
			logger.error("Error merging memory: " + e.getMessage());
			return null;
		}
	}

	/// Tokenize text into a set of lowercased words for Jaccard similarity.
	public static java.util.Set<String> tokenize(String text) {
		java.util.Set<String> words = new java.util.HashSet<>();
		if (text == null) return words;
		for (String w : text.toLowerCase().split("\\W+")) {
			if (w.length() > 2) {
				words.add(w);
			}
		}
		return words;
	}

	/// Jaccard similarity between two word sets: |intersection| / |union|.
	public static double jaccardSimilarity(java.util.Set<String> a, java.util.Set<String> b) {
		if (a.isEmpty() && b.isEmpty()) return 1.0;
		if (a.isEmpty() || b.isEmpty()) return 0.0;
		java.util.Set<String> intersection = new java.util.HashSet<>(a);
		intersection.retainAll(b);
		java.util.Set<String> union = new java.util.HashSet<>(a);
		union.addAll(b);
		return (double) intersection.size() / union.size();
	}

	/// Phase 6 (MemoryRefactor2): Cascade delete vector records for a memory.
	/// Returns the number of vector records deleted.
	public static int cascadeDeleteVectors(BaseRecord memoryRecord) {
		VectorUtil vu = IOSystem.getActiveContext().getVectorUtil();
		if (vu == null) return 0;
		try {
			return vu.deleteVectorStore(memoryRecord, ModelNames.MODEL_VECTOR_MEMORY);
		} catch (Exception e) {
			logger.warn("cascadeDeleteVectors failed: " + e.getMessage());
			return 0;
		}
	}

	/// Phase 6: Delete a memory and its associated vector records.
	/// Returns true if the memory was deleted.
	public static boolean deleteMemoryWithCascade(BaseRecord user, BaseRecord memoryRecord) {
		if (user == null || memoryRecord == null) return false;
		cascadeDeleteVectors(memoryRecord);
		return IOSystem.getActiveContext().getAccessPoint().delete(user, memoryRecord);
	}

}
