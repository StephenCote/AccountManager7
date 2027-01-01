package org.cote.accountmanager.olio.llm;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.cote.accountmanager.io.IOSystem;
import org.cote.accountmanager.io.ParameterList;
import org.cote.accountmanager.objects.tests.BaseTest;
import org.cote.accountmanager.olio.GameUtil;
import org.cote.accountmanager.olio.InteractionEnumType;
import org.cote.accountmanager.olio.ThreatEnumType;
import org.cote.accountmanager.olio.llm.workflow.InstanceState;
import org.cote.accountmanager.olio.schema.OlioModelNames;
import org.cote.accountmanager.record.BaseRecord;
import org.cote.accountmanager.record.RecordFactory;
import org.cote.accountmanager.schema.FieldNames;
import org.junit.Test;

/// W2 of ChatWorkflowDesign: the pieces the acceptance run only touches end to end (valence, the relationship
/// derivation and its trend, the timeline render and the scrolled-out window, episode-distance recency and salience,
/// the incremental vector plan) pinned as units, plus the verifier's findings of 2026-12-31: memory.pairHistory read
/// another user's episodes for a shared character pair; a failed InstanceState write left local state the store lacked;
/// a vector-store read error planned a rebuild (delete everything); recall dropped its RELATIONSHIP slice on workflows
/// that produce no episodes.
public class TestChatW2Units extends BaseTest {

	private final String sfx = UUID.randomUUID().toString().replace("-", "").substring(0, 8);

	// ============================================================================================ pure

	private static ChatTimelineUtil.Episode ep(String type, String group, int start, int end, String actorOutcome, String interactorOutcome, String threat) {
		ChatTimelineUtil.Episode e = new ChatTimelineUtil.Episode();
		e.type = type;
		e.typeGroup = group;
		e.description = type.toLowerCase() + " " + start;
		e.segmentStart = start;
		e.segmentEnd = end;
		e.actorOutcome = actorOutcome;
		e.interactorOutcome = interactorOutcome;
		e.actorThreat = "NONE";
		e.interactorThreat = threat;
		e.valence = ChatTimelineUtil.valence(e);
		return e;
	}

	@Test
	public void valenceAndRelationshipDerivation() {
		ChatTimelineUtil.Episode help = ep("COOPERATE", ChatTimelineUtil.GROUP_POSITIVE, 1, 3, "FAVORABLE", "FAVORABLE", "NONE");
		ChatTimelineUtil.Episode betray = ep("BETRAY", ChatTimelineUtil.GROUP_HOSTILE, 3, 5, "FAVORABLE", "UNFAVORABLE", "ECONOMIC");
		ChatTimelineUtil.Episode talk = ep("COMMUNICATE", ChatTimelineUtil.GROUP_NEUTRAL, 5, 7, "EQUILIBRIUM", "EQUILIBRIUM", "NONE");
		assertTrue("help is positive: " + help.valence, help.valence > 0.5);
		assertEquals("a paid-off betrayal with a threat is still fully hostile", -1.0, betray.valence, 1e-9);
		assertTrue(ChatTimelineUtil.isNegativeEpisode(betray));
		assertFalse(ChatTimelineUtil.isNegativeEpisode(help));

		List<ChatTimelineUtil.Episode> eps = List.of(help, betray, talk);
		ChatTimelineUtil.Relationship r = ChatTimelineUtil.relationship(eps, "Senna", "Stephen", 9, null, 3);
		assertEquals(3, r.episodes);
		assertEquals(1, r.positive);
		assertEquals(1, r.negative);
		assertEquals(1, r.threats);
		assertEquals("the betrayal is the last negative episode", betray, r.lastNegative);
		/// Weights 0.5^(2/3), 0.5^(1/3), 1: the betrayal outweighs the earlier help, so the mean is below zero.
		assertTrue("weighted valence is negative: " + r.valence, r.valence < 0);
		assertEquals("worsening", ChatTimelineUtil.relationship(List.of(help, betray), null, null, 5, null, 3).trend);
		assertEquals("improving", ChatTimelineUtil.relationship(List.of(betray, help), null, null, 5, null, 3).trend);
		assertTrue(r.lines.get(2).startsWith("Last betray (2 replies ago)"));

		/// A longer half-life keeps the old help weighing more.
		assertTrue(ChatTimelineUtil.relationship(eps, null, null, 9, null, 100).valence > r.valence);

		Map<String, String> tok = ChatTimelineUtil.relationshipTokens(r);
		assertEquals("3", tok.get("relationship.episodes"));
		assertEquals(ChatTimelineUtil.valenceWord(r.valence), tok.get("relationship.state"));
		assertEquals("betray 3", tok.get("relationship.lastNegative"));
		assertEquals("", ChatTimelineUtil.relationshipTokens(new ChatTimelineUtil.Relationship()).get("relationship.state"));
	}

	@Test
	public void timelineRendersOnlyScrolledOutEpisodes() {
		List<OpenAIMessage> msgs = new ArrayList<>();
		String[] roles = {Chat.systemRole, Chat.userRole, Chat.assistantRole, Chat.userRole, Chat.assistantRole, Chat.userRole, Chat.assistantRole, Chat.userRole};
		for (int i = 0; i < roles.length; i++) {
			OpenAIMessage m = new OpenAIMessage();
			m.setRole(roles[i]);
			m.setContent("m" + i);
			m.setPruned(i >= 1 && i <= 4);
			msgs.add(m);
		}
		assertEquals("first unpruned message after the system prompt", 5, ChatTimelineUtil.wireStart(msgs, 1));
		ChatTimelineUtil.Episode early = ep("BETRAY", ChatTimelineUtil.GROUP_HOSTILE, 1, 3, "FAVORABLE", "UNFAVORABLE", "NONE");
		ChatTimelineUtil.Episode visible = ep("COOPERATE", ChatTimelineUtil.GROUP_POSITIVE, 3, 7, "FAVORABLE", "FAVORABLE", "NONE");
		ChatTimelineUtil.Episode legacy = ep("COMMUNICATE", ChatTimelineUtil.GROUP_NEUTRAL, 0, 0, "EQUILIBRIUM", "EQUILIBRIUM", "NONE");
		List<ChatTimelineUtil.Episode> out = ChatTimelineUtil.scrolledOut(List.of(early, visible, legacy), 5);
		assertEquals("only the episode wholly before the wire window (pre-W2 rows never)", List.of(early), out);

		assertEquals("2 assistant replies at or after index 3", 2, ChatTimelineUtil.repliesAgo(3, msgs.size(), msgs));
		String note = ChatTimelineUtil.renderTimeline(out, null, null, "Senna", "Stephen", msgs.size(), msgs, 5);
		assertTrue(note, note.startsWith(ChatTimelineUtil.DEFAULT_HEADER));
		assertTrue(note, note.contains("- 2 replies ago: betray — betray 1 (for Senna: favorable; for Stephen: unfavorable)"));
		assertEquals("nothing to say", "", ChatTimelineUtil.renderTimeline(List.of(), null, null, null, null, 0, null, 5));
		String custom = ChatTimelineUtil.renderTimeline(List.of(early, visible), "H:", "${type}/${actor}", "A", "B", 8, null, 1);
		assertEquals("newest `max` entries through the entry template", "H:" + System.lineSeparator() + "cooperate/A", custom);
	}

	@Test
	public void episodeRecencyAndSalience() {
		double now = MemoryRetrievalScorer.episodeRecencyMultiplier(0, 2.0);
		double two = MemoryRetrievalScorer.episodeRecencyMultiplier(2, 2.0);
		double ten = MemoryRetrievalScorer.episodeRecencyMultiplier(10, 2.0);
		assertTrue("the latest episode is weakest, older ones rise toward 1: " + now + " " + two + " " + ten, now < two && two < ten && ten < 1.0);
		assertEquals("~0.63 after the half-life (+0.5)", 1.0 - Math.exp(-1.25), two, 1e-9);
		assertEquals("half-life 0 = no episode recency", 1.0, MemoryRetrievalScorer.episodeRecencyMultiplier(3, 0), 1e-9);
		assertEquals("neutral, no threat", 1.0, MemoryRetrievalScorer.salienceBoost(0, false, false), 1e-9);
		assertEquals("a hostile threatened betrayal stands out most", 1.5, MemoryRetrievalScorer.salienceBoost(-1.0, true, true), 1e-9);
		assertEquals("valence is clamped", 1.25, MemoryRetrievalScorer.salienceBoost(4.0, false, false), 1e-9);
	}

	@Test
	public void vectorPlanIsIncrementalAndNeverRebuildsOnAReadError() {
		ChatHistoryVectorUtil.Plan p = ChatHistoryVectorUtil.plan(0, 2, 10);
		assertFalse(p.rebuild);
		assertEquals(2, p.from);
		assertEquals(10, p.to);
		p = ChatHistoryVectorUtil.plan(8, 2, 10);
		assertFalse("incremental", p.rebuild);
		assertEquals(8, p.from);
		assertTrue(ChatHistoryVectorUtil.plan(10, 2, 10).isEmpty());
		assertTrue("pre-R3 chunks: rebuild", ChatHistoryVectorUtil.plan(-1, 2, 10).rebuild);
		assertTrue("history trimmed below the store: rebuild", ChatHistoryVectorUtil.plan(12, 2, 10).rebuild);
		p = ChatHistoryVectorUtil.plan(ChatHistoryVectorUtil.UNKNOWN, 2, 10);
		assertFalse("a read error never deletes the store", p.rebuild);
		assertTrue("…and embeds nothing this turn", p.isEmpty());
	}

	@Test
	public void relationshipSliceDropsOnlyWhenEpisodesAreProduced() {
		ChatMemoryParams mp = ChatMemoryParams.defaults();
		mp.setRelationshipDerived(true);
		assertFalse("memory.relationship without memory.episode (generalChat, behavioral, coding) keeps the slice", mp.dropsRelationshipSlice());
		mp.setEpisodeEnabled(true);
		assertTrue(mp.dropsRelationshipSlice());
		mp.setRelationshipDerived(false);
		assertFalse(mp.dropsRelationshipSlice());
	}

	// ============================================================================================ DB

	/// A refused or failed state write must not leave the local view ahead of the store.
	@Test
	public void failedStateWriteLeavesLocalStateUnchanged() throws Exception {
		BaseRecord user = getCreateUser("w2state" + sfx, getTestOrganization("/Development/ChatW2"));
		BaseRecord ghost = RecordFactory.newInstance(OlioModelNames.MODEL_WORKFLOW_INSTANCE, new String[] {FieldNames.FIELD_ID, FieldNames.FIELD_OBJECT_ID});
		ghost.set(FieldNames.FIELD_ID, Long.MAX_VALUE - 7);
		ghost.set(FieldNames.FIELD_OBJECT_ID, UUID.randomUUID().toString());
		Map<String, Object> initial = new LinkedHashMap<>();
		InstanceState st = new InstanceState(user, ghost, initial);
		assertFalse("the instance cannot be re-read, so nothing is written", st.set("extract", InstanceState.K_LAST_AT, 7));
		assertEquals("local marker did not move", 0, st.getInt("extract", InstanceState.K_LAST_AT));
		assertFalse(st.addPending("episode", 1, 5));
		assertTrue("no local pending range the store lacks", st.pending("episode").isEmpty());

		InstanceState transientSt = InstanceState.transientState();
		assertTrue(transientSt.set("extract", InstanceState.K_LAST_AT, 7));
		assertEquals("a transient state still mutates locally", 7, transientSt.getInt("extract", InstanceState.K_LAST_AT));
	}

	/// memory.pairHistory: two users chatting with the same character pair must not see each other's episodes.
	@Test
	public void pairHistoryReadsOnlyTheUsersOwnInteractions() throws Exception {
		BaseRecord owner = getCreateUser("w2pairA" + sfx, getTestOrganization("/Development/ChatW2"));
		BaseRecord other = getCreateUser("w2pairB" + sfx, getTestOrganization("/Development/ChatW2"));
		BaseRecord a = person(owner, "Senna"), b = person(owner, "Stephen");
		EpisodeExtractor.EpisodeDraft d = new EpisodeExtractor.EpisodeDraft();
		d.type = InteractionEnumType.BETRAY;
		d.description = "Stephen stole the reef chart " + sfx;
		d.interactorThreat = ThreatEnumType.ECONOMIC_THREAT;
		BaseRecord inter = EpisodeExtractor.createInteraction(owner, b, a, d, 1, 3);
		assertNotNull(inter);

		String mine = GameUtil.getInteractionHistoryContext(owner, b, a);
		assertTrue("the owner's chat sees their episode: " + mine, mine.contains(d.description));
		String theirs = GameUtil.getInteractionHistoryContext(other, b, a);
		assertFalse("another user with the same pair does not: " + theirs, theirs.contains(d.description));
		assertEquals("", theirs);
		/// The game chat (no user) keeps its unscoped read.
		assertTrue(GameUtil.getInteractionHistoryContext(b, a).contains(d.description));
	}

	/// Recall's episode-distance scoring (Chat.applyPhase2Rescoring) reads memory.interaction, a $flex foreign field.
	/// The pair and person layers must return it resolved, or no memory is ever episode-scored.
	@Test
	public void recallLayersReturnTheEpisodeLink() throws Exception {
		BaseRecord user = getCreateUser("w2link" + sfx, getTestOrganization("/Development/ChatW2"));
		BaseRecord a = person(user, "Senna"), b = person(user, "Stephen");
		EpisodeExtractor.EpisodeDraft d = new EpisodeExtractor.EpisodeDraft();
		d.type = InteractionEnumType.BETRAY;
		d.description = "betrayal " + sfx;
		BaseRecord inter = EpisodeExtractor.createInteraction(user, b, a, d, 1, 3);
		assertNotNull(inter);
		String conv = UUID.randomUUID().toString();
		assertNotNull(org.cote.accountmanager.util.MemoryUtil.createMemory(user, "Senna no longer trusts Stephen " + sfx, "Trust", org.cote.accountmanager.schema.type.MemoryTypeEnumType.RELATIONSHIP, 8,
			"am7://conversation/" + conv, conv, "messages:1-3", a, b, inter));
		assertNotNull(org.cote.accountmanager.util.MemoryUtil.createMemory(user, "The nets were mended " + sfx, "Nets", org.cote.accountmanager.schema.type.MemoryTypeEnumType.FACT, 5,
			"am7://conversation/" + conv, conv, "messages:3-5", a, b, null));
		long want = inter.get(FieldNames.FIELD_ID);
		for (List<BaseRecord> layer : List.of(org.cote.accountmanager.util.MemoryUtil.searchMemoriesByPersonPair(user, a, b, 10),
				org.cote.accountmanager.util.MemoryUtil.searchMemoriesByPerson(user, a, 10))) {
			int linked = 0, unlinked = 0;
			for (BaseRecord m : layer) {
				BaseRecord ir = m.hasField("interaction") ? m.get("interaction") : null;
				Long id = ir != null ? ir.get(FieldNames.FIELD_ID) : null;
				if (id != null && id == want) linked++; else unlinked++;
			}
			assertEquals("the linked memory carries its episode", 1, linked);
			assertEquals("the unlinked one does not", 1, unlinked);
		}
	}

	private BaseRecord person(BaseRecord user, String first) throws Exception {
		ParameterList plist = ParameterList.newParameterList(FieldNames.FIELD_PATH, "~/Characters");
		plist.parameter(FieldNames.FIELD_NAME, first + " " + UUID.randomUUID().toString().substring(0, 8));
		BaseRecord p = IOSystem.getActiveContext().getFactory().newInstance(OlioModelNames.MODEL_CHAR_PERSON, user, null, plist);
		p.set(FieldNames.FIELD_FIRST_NAME, first);
		p.set(FieldNames.FIELD_GENDER, "female");
		BaseRecord c = IOSystem.getActiveContext().getAccessPoint().create(user, p);
		assertNotNull(c);
		return c;
	}
}
