package org.cote.accountmanager.olio.llm;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.cote.accountmanager.io.IOSystem;
import org.cote.accountmanager.io.OrganizationContext;
import org.cote.accountmanager.io.ParameterList;
import org.cote.accountmanager.io.Query;
import org.cote.accountmanager.io.QueryUtil;
import org.cote.accountmanager.objects.tests.BaseTest;
import org.cote.accountmanager.olio.schema.OlioModelNames;
import org.cote.accountmanager.record.BaseRecord;
import org.cote.accountmanager.schema.FieldNames;
import org.cote.accountmanager.schema.ModelNames;
import org.cote.accountmanager.schema.type.MemoryTypeEnumType;
import org.cote.accountmanager.util.MemoryUtil;
import org.junit.Test;

/// 2026-12-29 — third-party character references in chat messages (@[Name](objectId), ChatCharacterRefUtil).
///
/// Live DB, as plain org users (never admin): a character the user can read is described on the wire; another
/// user's private character is renamed but listed as "details unavailable" and never recorded on a memory; the
/// wire rewrite leaves the caller's (stored) messages untouched; and tagMemories records referencedPersons as participations.
public class TestChatCharacterRef extends BaseTest {

	private static final String ORG = "/Development/ChatCharacterRef";

	private BaseRecord user(OrganizationContext ctx, String name) {
		BaseRecord u = IOSystem.getActiveContext().getFactory().getCreateUser(ctx.getAdminUser(), name, ctx.getOrganizationId());
		assertNotNull("test user " + name, u);
		return u;
	}

	private BaseRecord character(BaseRecord owner, String first, String last, String description) throws Exception {
		String name = first + " " + last;
		ParameterList plist = ParameterList.newParameterList(FieldNames.FIELD_PATH, "~/Characters");
		plist.parameter(FieldNames.FIELD_NAME, name);
		BaseRecord p = IOSystem.getActiveContext().getFactory().newInstance(OlioModelNames.MODEL_CHAR_PERSON, owner, null, plist);
		p.set(FieldNames.FIELD_FIRST_NAME, first);
		p.set(FieldNames.FIELD_LAST_NAME, last);
		p.set(FieldNames.FIELD_DESCRIPTION, description);
		BaseRecord created = IOSystem.getActiveContext().getAccessPoint().create(owner, p);
		assertNotNull("character " + name + " created", created);
		return created;
	}

	private static String token(String name, BaseRecord p) {
		return "@[" + name + "](" + p.get(FieldNames.FIELD_OBJECT_ID) + ")";
	}

	@Test
	public void parsesAndRenamesTokens() {
		String a = UUID.randomUUID().toString();
		String b = UUID.randomUUID().toString();
		String text = "Ann talks about @[Bob](" + a + ") and @[Cy](" + b + "), then @[Bob](" + a + ") again. Not a ref: @[x](123) or [y](" + a + ").";
		Map<String, String> refs = ChatCharacterRefUtil.find(text);
		assertEquals("deduplicated by objectId", 2, refs.size());
		assertEquals("Bob", refs.get(a));
		assertEquals("Ann talks about Bob and Cy, then Bob again. Not a ref: @[x](123) or [y](" + a + ").", ChatCharacterRefUtil.toNames(text));
		assertFalse(ChatCharacterRefUtil.hasRef("plain text @someone"));
	}

	@Test
	public void wireCopyDescribesReadableCharactersOnlyAndLeavesTheSessionAlone() throws Exception {
		OrganizationContext ctx = getTestOrganization(ORG);
		BaseRecord alice = user(ctx, "charRefAlice");
		BaseRecord bob = user(ctx, "charRefBob");
		String stamp = UUID.randomUUID().toString().substring(0, 6);
		BaseRecord mira = character(alice, "Mira" + stamp, "Vale", "A cartographer with ink-stained fingers.");
		BaseRecord hidden = character(bob, "Hidden" + stamp, "Stranger", "Bob's private character.");

		String userText = "Tell me what " + token("Mira", mira) + " thinks of " + token("Hid", hidden) + ".";
		OpenAIRequest session = new OpenAIRequest();
		OpenAIMessage sys = new OpenAIMessage();
		sys.setRole(Chat.systemRole);
		sys.setContent("You are a narrator.");
		session.addMessage(sys);
		OpenAIMessage usr = new OpenAIMessage();
		usr.setRole("user");
		usr.setContent(userText);
		session.addMessage(usr);

		/// The wire copy, as chatInternal builds it.
		OpenAIRequest wire = ChatUtil.getPrunedRequest(session, new ArrayList<>());
		int n = ChatCharacterRefUtil.applyToWire(alice, wire, Chat.systemRole);
		assertEquals(2, n);

		List<OpenAIMessage> wm = wire.getMessages();
		String wireSys = wm.get(0).getContent();
		String wireUsr = wm.get(wm.size() - 1).getContent();
		assertEquals("tokens become names on the wire", "Tell me what Mira thinks of Hid.", wireUsr);
		assertTrue(wireSys.startsWith("You are a narrator."));
		assertTrue("block appended", wireSys.contains(ChatCharacterRefUtil.BLOCK_HEADER));
		assertTrue("readable character described", wireSys.contains("Mira" + stamp));
		/// "Public description" = NarrativeUtil.describeForPrompt(null, p, true, false, false), the builder behind
		/// ${user.characterDescPublic}; it is generated from the record (stats, profile, apparel), not its description field.
		String pub = org.cote.accountmanager.olio.NarrativeUtil.describeForPrompt(null, ChatCharacterRefUtil.resolve(alice, mira.get(FieldNames.FIELD_OBJECT_ID)), true, false, false);
		assertTrue("public description built", pub != null && !pub.isBlank());
		assertTrue("readable character's public description used: " + wireSys, wireSys.contains(pub.trim()));
		assertTrue("unreadable character listed as unavailable", wireSys.contains("- Hid: " + ChatCharacterRefUtil.UNAVAILABLE));
		assertFalse("another user's private description never leaks", wireSys.contains("private character"));

		assertEquals("stored session message keeps the raw tokens", userText, session.getMessages().get(1).getContent());
		assertEquals("stored system prompt unchanged", "You are a narrator.", session.getMessages().get(0).getContent());

		String miraOid = mira.get(FieldNames.FIELD_OBJECT_ID);
		List<BaseRecord> recordable = ChatCharacterRefUtil.readableRefs(alice, userText);
		assertEquals("only the readable character is recordable", 1, recordable.size());
		String recOid = recordable.get(0).get(FieldNames.FIELD_OBJECT_ID);
		assertEquals(miraOid, recOid);
		assertTrue("no references, nothing recorded", ChatCharacterRefUtil.readableRefs(alice, "no refs here").isEmpty());
	}

	@Test
	public void tagMemoriesPersistsReferencedPersons() throws Exception {
		OrganizationContext ctx = getTestOrganization(ORG);
		BaseRecord alice = user(ctx, "charRefAlice");
		String stamp = UUID.randomUUID().toString().substring(0, 6);
		BaseRecord mira = character(alice, "Tagged" + stamp, "Vale", "A lighthouse keeper.");
		String segment = "user: I met " + token("Tagged", mira) + " at the harbor.";

		BaseRecord mem = MemoryUtil.createMemory(alice, "Met Tagged at the harbor " + stamp, "harbor meeting", MemoryTypeEnumType.FACT, 5, "am7://test/charref", "charref-" + stamp);
		assertNotNull("memory created", mem);
		List<BaseRecord> mems = new ArrayList<>();
		mems.add(mem);
		assertEquals(1, ChatCharacterRefUtil.tagMemories(alice, mems, segment));

		Query q = QueryUtil.createQuery(ModelNames.MODEL_MEMORY, FieldNames.FIELD_OBJECT_ID, mem.get(FieldNames.FIELD_OBJECT_ID));
		q.field(FieldNames.FIELD_ORGANIZATION_ID, alice.get(FieldNames.FIELD_ORGANIZATION_ID));
		q.planField("content");
		q.planField(ChatCharacterRefUtil.FIELD_REFERENCED_PERSONS, new String[] {FieldNames.FIELD_OBJECT_ID, FieldNames.FIELD_NAME});
		q.setCache(false);
		BaseRecord re = IOSystem.getActiveContext().getAccessPoint().find(alice, q);
		assertNotNull("memory re-read", re);
		String miraOid = mira.get(FieldNames.FIELD_OBJECT_ID);
		List<BaseRecord> refs = re.get(ChatCharacterRefUtil.FIELD_REFERENCED_PERSONS);
		String content = re.get("content");
		assertNotNull("referencedPersons read back", refs);
		assertEquals("one referenced character participation", 1, refs.size());
		String refOid = refs.get(0).get(FieldNames.FIELD_OBJECT_ID);
		assertEquals("referencedPersons persisted", miraOid, refOid);
		assertEquals("content untouched", "Met Tagged at the harbor " + stamp, content);
		/// Idempotent: tagging again does not add a duplicate participation.
		assertEquals(1, ChatCharacterRefUtil.tagMemories(alice, mems, segment));
		BaseRecord re2 = IOSystem.getActiveContext().getAccessPoint().find(alice, q);
		List<BaseRecord> refs2 = re2.get(ChatCharacterRefUtil.FIELD_REFERENCED_PERSONS);
		assertEquals("no duplicate participation", 1, refs2.size());
		IOSystem.getActiveContext().getAccessPoint().delete(alice, re);
	}
}
