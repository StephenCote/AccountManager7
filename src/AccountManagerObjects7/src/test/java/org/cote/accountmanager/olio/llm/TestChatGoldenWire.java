package org.cote.accountmanager.olio.llm;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.cote.accountmanager.io.IOSystem;
import org.cote.accountmanager.io.ParameterList;
import org.cote.accountmanager.objects.tests.BaseTest;
import org.cote.accountmanager.objects.tests.olio.OlioTestUtil;
import org.cote.accountmanager.olio.OlioUtil;
import org.cote.accountmanager.olio.schema.OlioModelNames;
import org.cote.accountmanager.record.BaseRecord;
import org.cote.accountmanager.schema.FieldNames;
import org.cote.accountmanager.schema.type.ConnectionDialectEnumType;
import org.cote.accountmanager.schema.type.MemoryTypeEnumType;
import org.cote.accountmanager.util.LLMConnectionManager;
import org.cote.accountmanager.util.MemoryUtil;
import org.junit.AfterClass;
import org.junit.Before;
import org.junit.Test;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;

/// Chat Workflow W0 (ChatWorkflowDesign.md §7): GOLDEN WIRE-REQUEST CAPTURE.
///
/// A regression net for moving the chat turn (ChatTurnRunner, later the workflow engine). Each fixture builds a
/// real session in the live DB as a fresh non-admin user, runs one or more turns through today's pipeline against
/// an EMULATOR connection (LlmEmulator, in-process, deterministic synthesized replies), and records every LLM wire
/// request the turn sends: the exact serialized body handed to LlmEmulator.respond (messages AND options), via the
/// test-only LlmEmulator.WireTap. The normalized requests are compared with a committed golden file under
/// src/test/resources/chat-golden/<fixture>.json.
///
/// Turn paths:
///   WS   - the real ChatListener.sendMessageToServer (Objects7), streamed, waits for onChatComplete.
///   REST - ChatTurnRunner BUFFER mode, which is what ChatService.chat (Service7) calls. The goldens were captured
///          with a verbatim copy of the pre-runner ChatService body; matching them after the move proves the move is pure.
///
/// Modes (system properties):
///   -Dgolden.update=true   write the golden files instead of comparing (only when a change is deliberate)
///   -Dgolden.perturb=<n>   apply named perturbation n (see PERTURB_*) to prove the comparison can fail
///
/// INPUTS PINNED instead of normalised (each one was found varying between two runs):
///   - ChatClock is fixed at FIXED_NOW and every session's clientTimeZone is UTC (the ${now.*} / ${chat.*} tokens).
///   - chatConfig.setting is a fixed string (the model default "random" draws a random scene per session).
///   - every character appearance field the prompt describes (gender, eye/hair colour, hair style) is set
///     (unset ones fall back to NarrativeUtil.stablePick keyed on the per-run objectId).
///   - every async side task is off unless the fixture is about it (they share a skip-if-busy slot).
///   - f03's memories are clear of the 0.6 semantic threshold (a borderline one flipped with embedding jitter).
///
/// NORMALISATION (exactly what is rewritten before comparing; everything else must match byte for byte):
///   On every string value of a captured request (normalizeContent):
///   1. JSON inside <mcp:context ...>...</mcp:context> is re-serialized with sorted keys: McpContextBuilder builds
///      the body with Map.of, whose iteration order is randomized per JVM (so production varies the same way).
///   2. Vector chunk ids in citation URIs ("citations/chunk/366") -> <CHUNK-n>; MCP "referenceId" record ids -> <REF-n>.
///   On the whole fixture document (normalize):
///   3. CRLF escapes -> LF (prompt assembly uses System.lineSeparator(): CRLF on Windows, LF in the container).
///   4. The per-run user/name suffix (8 hex chars) -> "<RUN>".
///   5. UUIDs -> "<UUID-n>".
///   6. Memory date labels "[Mon D, YYYY]" -> "[<MEMDATE>]" (tool.memory.createdDate is the real clock).
///   All "-n" indices count first appearance within the fixture, so "the same id twice" is still checked.
///   7. Within one turn, requests are compared as a multiset (ordered by their fully normalised form), because
///      post-turn side calls are async; turns are separated by waiting for quiescence (no wire request for 3 s
///      and no active LLM call).
///   JSON object keys of the request itself are sorted; arrays keep their order.
public class TestChatGoldenWire extends BaseTest {
	public static final Logger logger = LogManager.getLogger(TestChatGoldenWire.class);

	private static final String SET = "golden";
	private static final String MODEL = "golden-model";
	private static final Instant FIXED_NOW = Instant.parse("2026-06-15T15:00:00Z");
	private static final String ZONE = "UTC";

	public static final String PERTURB_PRUNE = "prune";

	private static final ObjectMapper MAPPER = new ObjectMapper().configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true);
	private static final Pattern UUID_PAT = Pattern.compile("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");

	/// Captured wire requests for the fixture in progress.
	private static final List<String> CAPTURED = new CopyOnWriteArrayList<>();
	private static final AtomicLong LAST_TAP = new AtomicLong();

	private static boolean emulatorReady = false;

	@Before
	public void setupEmulator() throws Exception {
		if (!emulatorReady) {
			Path root = Paths.get(System.getProperty("basedir", System.getProperty("user.dir")), "target", "chat-golden-emu").toAbsolutePath().normalize();
			Files.createDirectories(root.resolve(SET));
			LlmEmulator.configure(root.toString(), null, false);
			emulatorReady = true;
		}
		LlmEmulator.setWireTap((url, wireReq, ser) -> {
			if (url != null && url.endsWith("://" + SET)) {
				CAPTURED.add(ser);
				LAST_TAP.set(System.nanoTime());
			}
		});
		ChatClock.setClock(Clock.fixed(FIXED_NOW, ZoneOffset.UTC));
	}

	@AfterClass
	public static void teardownEmulator() {
		LlmEmulator.setWireTap(null);
		LlmEmulator.configure(null, null);
		ChatClock.setClock(Clock.systemUTC());
	}

	// --------------------------------------------------------------------------------------------
	// Fixture context
	// --------------------------------------------------------------------------------------------

	enum Path2 { REST, WS }

	final class Fx {
		final String name;
		final Path2 path;
		final String sfx = UUID.randomUUID().toString().replace("-", "").substring(0, 8);
		final BaseRecord user;
		BaseRecord sysChar;
		BaseRecord usrChar;
		BaseRecord cfg;
		BaseRecord pcfg;
		BaseRecord ptpl;
		BaseRecord chatReq;
		ChatListener listener;
		/// Chat Workflow: memory is configured on the workflow's steps. Every fixture attaches a workflow built from the
		/// shipped standard definition with memory extraction OFF (the old extractMemories=false); a fixture about memory
		/// changes the step params here before config().
		final WorkflowTestUtil.Spec wf = WorkflowTestUtil.spec().noExtract();
		final List<Map<String, Object>> turns = new ArrayList<>();
		/// label -> (raw value -> index), kept for the whole fixture so an id seen in turn 1 keeps its index later.
		final Map<String, Map<String, Integer>> idMaps = new LinkedHashMap<>();

		Fx(String name, Path2 path) {
			this.name = name;
			this.path = path;
			this.user = getCreateUser("golden" + sfx);
			assertNotNull("test user", user);
		}

		private final Map<String, BaseRecord> colors = new LinkedHashMap<>();

		BaseRecord color(String name, String hex) throws Exception {
			BaseRecord c = colors.get(name);
			if (c != null) return c;
			ParameterList plist = ParameterList.newParameterList(FieldNames.FIELD_PATH, "~/Colors");
			plist.parameter(FieldNames.FIELD_NAME, name);
			BaseRecord rec = IOSystem.getActiveContext().getFactory().newInstance(org.cote.accountmanager.schema.ModelNames.MODEL_COLOR, user, null, plist);
			rec.set("hex", hex);
			c = IOSystem.getActiveContext().getAccessPoint().create(user, rec);
			assertNotNull("create color " + name, c);
			colors.put(name, c);
			return c;
		}

		/// Every appearance field the prompt describes is set explicitly: an unset one falls back to
		/// NarrativeUtil.stablePick keyed on the (per-run) objectId, which would differ between runs.
		BaseRecord person(String first, String gender, String eyes, String eyeHex, String hair, String hairHex, String style) throws Exception {
			ParameterList plist = ParameterList.newParameterList(FieldNames.FIELD_PATH, "~/Characters");
			plist.parameter(FieldNames.FIELD_NAME, first);
			BaseRecord p = IOSystem.getActiveContext().getFactory().newInstance(OlioModelNames.MODEL_CHAR_PERSON, user, null, plist);
			p.set(FieldNames.FIELD_FIRST_NAME, first);
			p.set(FieldNames.FIELD_GENDER, gender);
			p.set("hairStyle", style);
			p.set("eyeColor", color(eyes, eyeHex));
			p.set("hairColor", color(hair, hairHex));
			BaseRecord created = IOSystem.getActiveContext().getAccessPoint().create(user, p);
			assertNotNull("create person " + first, created);
			return created;
		}

		void characters() throws Exception {
			/// System character first, so it is person1 (lower id) on every memory.
			sysChar = person("Senna", "female", "Gray", "#808080", "Auburn", "#a52a2a", "shoulder-length");
			usrChar = person("Stephen", "male", "Brown", "#8b4513", "Black", "#000000", "short");
		}

		/// EMULATOR chatConfig with every async side task OFF; a fixture turns on only the one it is about, so the
		/// skip-if-busy async slot can never make the captured set depend on timing.
		void config(Consumer<BaseRecord> tweak) throws Exception {
			OlioTestUtil.ConnectionTarget target = new OlioTestUtil.ConnectionTarget("emulator://" + SET, null, ConnectionDialectEnumType.EMULATOR, null, 60);
			BaseRecord c = OlioTestUtil.getCreateChatConfig(user, "Golden " + name + " " + sfx, target, MODEL, 60, false);
			assertNotNull("emulator chatConfig", c);
			c = OlioUtil.getFullRecord(c, false);
			c.set("autoTitle", false);
			c.set("keyframeEvery", 0);
			c.set("complianceCheck", false);
			c.set("extractInteractions", false);
			c.set("interactionEvery", 0);
			c.set("autoTunePrompts", false);
			c.set("autoTuneChatOptions", false);
			c.set("qualityEvaluatorEvery", 0);
			c.set("assist", false);
			c.set("prune", false);
			c.set("usePageIndex", false);
			/// The model default "random" makes getCreateChatRequest draw NarrativeUtil.getRandomSetting() per session.
			c.set("setting", "A quiet fishing village at dawn");
			if (sysChar != null) c.set("systemCharacter", sysChar);
			if (usrChar != null) c.set("userCharacter", usrChar);
			BaseRecord opts = c.get("chatOptions");
			if (opts != null) opts.set("think", false);
			if (tweak != null) tweak.accept(c);
			BaseRecord upd = IOSystem.getActiveContext().getAccessPoint().update(user, c);
			assertNotNull("chatConfig update", upd);
			assertNotNull("workflow attach", WorkflowTestUtil.attach(user, c, "Golden WF " + name + " " + sfx, wf));
			cfg = OlioUtil.getFullRecord(c, false);
		}

		void promptConfig() {
			pcfg = OlioTestUtil.getPromptConfig(user, "Golden Prompt " + sfx);
			assertNotNull("promptConfig", pcfg);
		}

		/// The shipped template resource, persisted in the user's ~/Chat the way ChatLibraryUtil seeds the library.
		void promptTemplate(String name) throws Exception {
			BaseRecord tpl = ChatUtil.loadPromptTemplateTemplate(name);
			assertNotNull("library template " + name, tpl);
			ParameterList plist = ParameterList.newParameterList(FieldNames.FIELD_PATH, "~/Chat");
			plist.parameter(FieldNames.FIELD_NAME, "Golden Template " + name + " " + sfx);
			BaseRecord rec = IOSystem.getActiveContext().getFactory().newInstance(OlioModelNames.MODEL_PROMPT_TEMPLATE, user, tpl, plist);
			BaseRecord created = IOSystem.getActiveContext().getAccessPoint().create(user, rec);
			assertNotNull("create promptTemplate " + name, created);
			ptpl = OlioUtil.getFullRecord(created, false);
			assertNotNull("read promptTemplate " + name, ptpl);
		}

		void session(List<String> contextRefs) throws Exception {
			chatReq = ChatUtil.getCreateChatRequest(user, "Golden Session " + sfx, cfg, pcfg, ptpl);
			assertNotNull("chatRequest", chatReq);
			BaseRecord patch = org.cote.accountmanager.record.RecordFactory.newInstance(OlioModelNames.MODEL_CHAT_REQUEST,
				new String[] { FieldNames.FIELD_ID, FieldNames.FIELD_OBJECT_ID, FieldNames.FIELD_NAME, ChatClock.FIELD_CLIENT_TIME_ZONE, "contextRefs" });
			patch.set(FieldNames.FIELD_ID, chatReq.get(FieldNames.FIELD_ID));
			patch.set(FieldNames.FIELD_OBJECT_ID, chatReq.get(FieldNames.FIELD_OBJECT_ID));
			patch.set(FieldNames.FIELD_NAME, "Golden Session " + sfx);
			patch.set(ChatClock.FIELD_CLIENT_TIME_ZONE, ZONE);
			patch.set("contextRefs", contextRefs != null ? contextRefs : new ArrayList<String>());
			assertNotNull("chatRequest patch", IOSystem.getActiveContext().getAccessPoint().update(user, patch));
		}

		/// One turn on the fixture's path; returns after the turn and its async post-work are quiescent.
		void turn(String message) throws Exception {
			turn(message, null);
		}

		void turn(String message, List<String> data) throws Exception {
			CAPTURED.clear();
			ChatRequest wire = new ChatRequest();
			wire.setValue(FieldNames.FIELD_OBJECT_ID, chatReq.get(FieldNames.FIELD_OBJECT_ID));
			wire.setMessage(message);
			wire.setUid(UUID.randomUUID().toString());
			wire.setValue(ChatClock.FIELD_CLIENT_TIME_ZONE, ZONE);
			if (data != null) wire.setValue(FieldNames.FIELD_DATA, data);
			if (path == Path2.REST) {
				restTurn(user, wire);
			} else {
				wsTurn(this, wire);
			}
			awaitQuiescence();
			/// Order the turn's requests by a fully normalised key computed with THROWAWAY index maps, so neither the
			/// async capture order nor raw ids decide the order; then normalise in that order with the fixture's maps.
			List<String[]> keyed = new ArrayList<>();
			for (String ser : CAPTURED) {
				Map<String, Map<String, Integer>> scratch = new LinkedHashMap<>();
				String key = indexed(MAPPER.writeValueAsString(normalizeStrings(MAPPER.readValue(ser, Object.class), scratch)).replace(sfx, "<RUN>"), UUID_PAT, "<UUID-");
				keyed.add(new String[] { key, ser });
			}
			keyed.sort((a, b) -> a[0].compareTo(b[0]));
			List<Object> reqs = new ArrayList<>();
			for (String[] k : keyed) reqs.add(normalizeStrings(MAPPER.readValue(k[1], Object.class), idMaps));
			Map<String, Object> t = new LinkedHashMap<>();
			t.put("message", message);
			t.put("requestCount", reqs.size());
			t.put("requests", reqs);
			turns.add(t);
			logger.info("[GOLDEN] " + name + " turn " + turns.size() + ": " + reqs.size() + " wire request(s)");
		}
	}

	private static void awaitQuiescence() throws InterruptedException {
		long start = System.nanoTime();
		long quietNs = TimeUnit.MILLISECONDS.toNanos(3000);
		long capNs = TimeUnit.SECONDS.toNanos(120);
		while (true) {
			Thread.sleep(250);
			long now = System.nanoTime();
			long last = Math.max(LAST_TAP.get(), start);
			if (now - last >= quietNs && LLMConnectionManager.getActiveLLMCallCount() == 0) return;
			if (now - start > capNs) {
				fail("turn did not quiesce within 120 s (active LLM calls=" + LLMConnectionManager.getActiveLLMCallCount() + ")");
			}
		}
	}

	// --------------------------------------------------------------------------------------------
	// Turn paths
	// --------------------------------------------------------------------------------------------

	/// REST: ChatService.chat's turn, i.e. ChatTurnRunner in BUFFER mode (the same call ChatService makes).
	/// Until W0 deliverable E this was a verbatim copy of the ChatService body; the goldens were captured with that copy.
	static void restTurn(BaseRecord user, ChatRequest chatReq) {
		ChatTurnRunner.TurnResult result = ChatTurnRunner.run(user, chatReq, false, ChatTurnRunner.Mode.BUFFER, null);
		assertEquals("REST turn status", ChatTurnRunner.TurnResult.Status.RAN, result.getStatus());
		assertNotNull("REST chat response", result.getResponse());
	}

	/// WS: the real ChatListener, streamed; waits for onChatComplete (or fails on onChatError).
	static void wsTurn(Fx fx, ChatRequest chatReq) throws Exception {
		if (fx.listener == null) fx.listener = new ChatListener();
		CountDownLatch done = new CountDownLatch(1);
		String[] err = new String[1];
		fx.listener.addChatHandler(new IChatHandler() {
			@Override public void onChatComplete(BaseRecord user, OpenAIRequest request, OpenAIResponse response) { done.countDown(); }
			@Override public void onChatUpdate(BaseRecord user, OpenAIRequest request, OpenAIResponse response, String msg) { }
			@Override public void onChatError(BaseRecord user, OpenAIRequest request, OpenAIResponse response, String msg) { err[0] = msg; done.countDown(); }
			@Override public void onChatStart(BaseRecord user, ChatRequest chatRequest, OpenAIRequest request) { }
		});
		OpenAIRequest r = fx.listener.sendMessageToServer(fx.user, chatReq);
		assertNotNull("WS sendMessageToServer returned null", r);
		assertTrue("WS turn did not complete within 120 s", done.await(120, TimeUnit.SECONDS));
		assertEquals("WS turn error", null, err[0]);
	}

	// --------------------------------------------------------------------------------------------
	// Normalisation and golden I/O
	// --------------------------------------------------------------------------------------------

	/// Run-varying values found by running each fixture twice (see class doc, rule 4). Each entry: pattern,
	/// replacement prefix (indexed by first appearance when it ends in "-"), and why the value varies.
	private static final Object[][] VARYING = {
		/// Memory date labels ("[Dec 30, 2026]") render tool.memory.createdDate, which MemoryUtil.createMemory sets
		/// from the real clock when the fixture creates the memory, not from ChatClock.
		{ Pattern.compile("\\[(?:Jan|Feb|Mar|Apr|May|Jun|Jul|Aug|Sep|Oct|Nov|Dec) \\d{1,2}, \\d{4}\\]"), "[<MEMDATE>]" },
	};

	private static final Pattern MCP_BLOCK = Pattern.compile("(<mcp:context[^>]*>)(\\s*)(\\{.*?\\})(\\s*</mcp:context>)", Pattern.DOTALL);
	private static final Pattern CHUNK_ID = Pattern.compile("citations/chunk/(\\d+)");
	private static final Pattern REFERENCE_ID = Pattern.compile("\"referenceId\" : (\\d+)");

	/// String-level rules, applied to every string value of a captured request (unescaped text):
	///  - MCP context blocks (<mcp:context ...>{json}</mcp:context>) are re-serialized with sorted keys: McpContextBuilder
	///    builds each body with Map.of, whose iteration order is randomized per JVM (production behaves the same way).
	///  - vector chunk record ids in citation URIs ("citations/chunk/366") -> <CHUNK-n>, and MCP "referenceId" record ids
	///    -> <REF-n>, both indexed by first appearance within the fixture: they are database sequence values.
	@SuppressWarnings("unchecked")
	static Object normalizeStrings(Object node, Map<String, Map<String, Integer>> maps) throws Exception {
		if (node instanceof String) {
			return normalizeContent((String) node, maps);
		}
		if (node instanceof Map) {
			Map<String, Object> m = (Map<String, Object>) node;
			for (Map.Entry<String, Object> e : m.entrySet()) e.setValue(normalizeStrings(e.getValue(), maps));
			return m;
		}
		if (node instanceof List) {
			List<Object> l = (List<Object>) node;
			for (int i = 0; i < l.size(); i++) l.set(i, normalizeStrings(l.get(i), maps));
			return l;
		}
		return node;
	}

	/// Replace capture group 1 of every match with <label-n>, n by first appearance in maps[label].
	static String indexMap(String s, Pattern p, String label, Map<String, Map<String, Integer>> maps) {
		Map<String, Integer> seen = maps.computeIfAbsent(label, k -> new LinkedHashMap<>());
		Matcher m = p.matcher(s);
		StringBuilder sb = new StringBuilder();
		while (m.find()) {
			int n = seen.computeIfAbsent(m.group(1), k -> seen.size() + 1);
			String whole = m.group();
			int a = m.start(1) - m.start();
			int b = m.end(1) - m.start();
			m.appendReplacement(sb, Matcher.quoteReplacement(whole.substring(0, a) + "<" + label + "-" + n + ">" + whole.substring(b)));
		}
		m.appendTail(sb);
		return sb.toString();
	}

	static String normalizeContent(String s, Map<String, Map<String, Integer>> maps) throws Exception {
		Matcher m = MCP_BLOCK.matcher(s);
		StringBuilder sb = new StringBuilder();
		while (m.find()) {
			String body = m.group(3);
			try {
				body = MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(MAPPER.readValue(body, Object.class)).replace("\r\n", "\n");
			} catch (Exception e) {
				/// not JSON: leave as is (the comparison then covers it byte for byte)
			}
			m.appendReplacement(sb, Matcher.quoteReplacement(m.group(1) + m.group(2) + body + m.group(4)));
		}
		m.appendTail(sb);
		String out = sb.toString();
		out = indexMap(out, CHUNK_ID, "CHUNK", maps);
		out = indexMap(out, REFERENCE_ID, "REF", maps);
		return out;
	}

	static String normalize(String json, Fx fx) {
		/// System.lineSeparator() is used for prompt assembly: CRLF on Windows, LF in the Linux container.
		String s = json.replace("\\r\\n", "\\n");
		s = s.replace(fx.sfx, "<RUN>");
		s = indexed(s, UUID_PAT, "<UUID-");
		for (Object[] v : VARYING) {
			Pattern p = (Pattern) v[0];
			String repl = (String) v[1];
			s = repl.endsWith("-") ? indexed(s, p, "<" + repl) : p.matcher(s).replaceAll(Matcher.quoteReplacement(repl));
		}
		return s;
	}

	private static String indexed(String s, Pattern p, String prefix) {
		Map<String, Integer> seen = new LinkedHashMap<>();
		Matcher m = p.matcher(s);
		StringBuilder sb = new StringBuilder();
		while (m.find()) {
			String key = m.groupCount() > 0 && m.group(1) != null ? m.group(1) : m.group();
			int n = seen.computeIfAbsent(key, k -> seen.size() + 1);
			String rep = m.groupCount() > 0 && m.group(1) != null
				? m.group().replace(m.group(1), prefix + n + ">")
				: prefix + n + ">";
			m.appendReplacement(sb, Matcher.quoteReplacement(rep));
		}
		m.appendTail(sb);
		return sb.toString();
	}

	private static Path goldenPath(String name) {
		return Paths.get(System.getProperty("basedir", System.getProperty("user.dir")), "src", "test", "resources", "chat-golden", name + ".json");
	}

	private static Path actualPath(String name) {
		return Paths.get(System.getProperty("basedir", System.getProperty("user.dir")), "target", "chat-golden-actual", name + ".json");
	}

	void check(Fx fx) throws Exception {
		Map<String, Object> doc = new LinkedHashMap<>();
		doc.put("fixture", fx.name);
		doc.put("path", fx.path.name());
		doc.put("turns", fx.turns);
		String actual = normalize(MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(doc), fx).replace("\r\n", "\n") + "\n";
		Path ap = actualPath(fx.name);
		Files.createDirectories(ap.getParent());
		Files.write(ap, actual.getBytes(StandardCharsets.UTF_8));
		Path gp = goldenPath(fx.name);
		if (Boolean.getBoolean("golden.update")) {
			Files.createDirectories(gp.getParent());
			Files.write(gp, actual.getBytes(StandardCharsets.UTF_8));
			logger.warn("[GOLDEN] WROTE " + gp);
			return;
		}
		assertTrue("golden file missing: " + gp + " (capture with -Dgolden.update=true; actual at " + ap + ")", Files.isRegularFile(gp));
		String golden = new String(Files.readAllBytes(gp), StandardCharsets.UTF_8).replace("\r\n", "\n");
		if (!golden.equals(actual)) {
			String[] g = golden.split("\n", -1);
			String[] a = actual.split("\n", -1);
			int i = 0;
			while (i < g.length && i < a.length && g[i].equals(a[i])) i++;
			fail("GOLDEN MISMATCH " + fx.name + " at line " + (i + 1) + "\n  golden: " + (i < g.length ? g[i] : "<eof>")
				+ "\n  actual: " + (i < a.length ? a[i] : "<eof>") + "\n  (full actual at " + ap + ")");
		}
		logger.info("[GOLDEN] " + fx.name + " matches golden (" + fx.turns.size() + " turns)");
	}

	private static boolean perturb(String name) {
		return name.equals(System.getProperty("golden.perturb"));
	}

	// --------------------------------------------------------------------------------------------
	// Fixtures
	// --------------------------------------------------------------------------------------------

	/// promptConfig session, no characters, REST, two turns (history carried).
	@Test
	public void f01_basicPromptConfigRest() throws Exception {
		Fx fx = new Fx("f01_basicPromptConfigRest", Path2.REST);
		fx.config(null);
		fx.promptConfig();
		fx.session(null);
		fx.turn("Hello there. What is a good name for a grey cat?");
		fx.turn("And one for a black dog?");
		check(fx);
	}

	/// System + user characters on a promptTemplate session, WS streamed path (includes the WS-only
	/// interaction-history lookup, empty here), two turns.
	@Test
	public void f02_charactersTemplateWs() throws Exception {
		Fx fx = new Fx("f02_charactersTemplateWs", Path2.WS);
		fx.characters();
		fx.config(null);
		fx.promptTemplate("memoryChat");
		fx.session(null);
		fx.turn("Senna, how was the market today?");
		fx.turn("Did you see the blacksmith?");
		check(fx);
	}

	/// Memory recall: 8 pair memories + 1 reachable only by similarity (TestMemoryRecallNote's shape), REST.
	@Test
	public void f03_memoryRecallRest() throws Exception {
		Fx fx = new Fx("f03_memoryRecallRest", Path2.REST);
		fx.characters();
		String[] fillers = {
			"Stephen prefers his tea black and strong in the mornings.",
			"Senna grew up on a goat farm two valleys north of the harbor.",
			"The harbor market closes early on rainy Thursdays.",
			"Stephen once broke his left wrist falling from a hayloft.",
			"Senna plays a battered fiddle when she cannot sleep.",
			"Their rented cottage has a leaking roof over the pantry.",
			/// Was "Stephen owes the blacksmith eleven silver for a new hinge." (TestMemoryRecallNote's filler): it sits
			/// at the 0.6 semantic-recall threshold for this question and flipped in/out between runs (embedding jitter).
			"Stephen's horse is a grey mare that dislikes rain.",
			"Senna dislikes the smell of tar from the boatyard."
		};
		for (String f : fillers) {
			assertNotNull(MemoryUtil.createMemory(fx.user, f, f, MemoryTypeEnumType.FACT, 3, "am7://test/golden/" + fx.sfx, "golden-" + fx.sfx, fx.sysChar, fx.usrChar));
		}
		/// Importance 2 < the fillers' 3: the pair/character layers select importance DESC, id DESC (KI-117), so this is what
		/// keeps the ledger out of them and reachable only by similarity. Not the tool.memory default 5: tried 2026-12-31, at
		/// 5 the ledger takes a pair-layer slot and the recall-note message this fixture exists for disappears.
		String ledger = "Senna told Stephen the lighthouse keeper's ledger was forged, and that the real ledger is buried "
			+ "under the third flagstone of the chapel floor, wrapped in oilcloth.";
		assertNotNull(MemoryUtil.createMemory(fx.user, ledger, ledger.substring(0, 100) + "...", MemoryTypeEnumType.FACT, 2, "am7://test/golden/" + fx.sfx, "golden-" + fx.sfx, fx.sysChar, fx.usrChar));
		fx.wf.param("memory.recall", "memoryBudget", 200)
			.param("memory.recall", "memoryInjectionStyle", "systemSection")
			.param("memory.recall", "memoryRecallInSystemPrompt", false);
		fx.config(null);
		fx.promptTemplate("memoryChat");
		fx.session(null);
		fx.turn("Senna, remind me: where did you say the real lighthouse keeper's ledger is buried?");
		check(fx);
	}

	private static String ref(BaseRecord rec) {
		return "{\"schema\":\"" + rec.getSchema() + "\",\"objectId\":\"" + rec.get(FieldNames.FIELD_OBJECT_ID) + "\"}";
	}

	private static final String DOC_TEXT =
		"Beacon Relay Station. The relay station boosts long-range radio signals between the coastal towns and the "
		+ "inland farming cooperative. A technician inspects the antenna mast every Tuesday and logs the signal strength "
		+ "in a paper ledger kept in the equipment shed. The shed key hangs on a nail behind the water tank. In winter the "
		+ "mast ices over and the technician climbs it with a rubber mallet to knock the ice loose before the storms. "
		+ "The cooperative pays for diesel for the backup generator, which runs the station when the grid line fails.";

	/// RAG over an attached, vectorized document (flat-vector passages), promptConfig session, REST.
	@Test
	public void f04_ragDocumentRest() throws Exception {
		Fx fx = new Fx("f04_ragDocumentRest", Path2.REST);
		BaseRecord doc = getCreateData(fx.user, "golden-doc-" + fx.sfx + ".txt", "~/Data", DOC_TEXT);
		assertNotNull("doc", doc);
		assertTrue("vectorize", IOSystem.getActiveContext().getAccessPoint().vectorize(fx.user, doc.getSchema(), doc.get(FieldNames.FIELD_OBJECT_ID), org.cote.accountmanager.util.VectorUtil.ChunkEnumType.WORD, 40));
		fx.config(null);
		fx.promptConfig();
		fx.session(Arrays.asList(ref(doc)));
		fx.turn("How often is the signal strength logged, and where is the ledger kept?");
		check(fx);
	}

	/// PageIndex citations (usePageIndex=true) over a small doc with plain CHAPTER headings, REST. The doc is kept
	/// under PageIndexUtil.SUMMARY_CHAR_THRESHOLD and its sections under PAGEINDEX_SUBTOC_MIN_CHARS, so building the
	/// index makes no LLM call (heading tree, aggregated-text summaries); only embeddings.
	@Test
	public void f05_pageIndexRest() throws Exception {
		Fx fx = new Fx("f05_pageIndexRest", Path2.REST);
		String story = "CHAPTER ONE: DENIAL\n\nNora arrives at the academy insisting she will study botany.\n\n"
			+ "CHAPTER TWO: ANGER\n\nNora shouts at Professor Mallory that the implant chose wrong.\n\n"
			+ "CHAPTER THREE: BARGAINING\n\nLily offers Nora cyber cloth to cover the hip implant.\n\n"
			+ "CHAPTER FOUR: ACCEPTANCE\n\nMeena tells Nora what the ranch is for, and Nora finally understands.\n";
		assertTrue("doc under the summary threshold", story.length() < org.cote.accountmanager.util.PageIndexUtil.SUMMARY_CHAR_THRESHOLD);
		BaseRecord doc = getCreateData(fx.user, "golden-story-" + fx.sfx + ".txt", "~/Data", story);
		assertNotNull("doc", doc);
		assertTrue("pageIndex", IOSystem.getActiveContext().getAccessPoint().pageIndex(fx.user, doc.getSchema(), doc.get(FieldNames.FIELD_OBJECT_ID)));
		fx.config(c -> c.setValue("usePageIndex", true));
		fx.promptConfig();
		fx.session(Arrays.asList(ref(doc)));
		fx.turn("What does Meena tell Nora, and how did Nora first react?");
		check(fx);
	}

	/// Context attachment of a prior conversation (chat-history citation) plus an @[Name](objectId) third-party
	/// character reference, characters + promptConfig, WS.
	///
	/// NOT covered: attaching a CHARACTER as context. When W0 captured this, ChatUtil.getDataCitations' charPerson
	/// branch had no reference or owner scope (KI-112), and the f06 wire request carried chunks of f02's (a different
	/// user's) conversation. KI-112 is fixed (hits must name the character and be readable by the caller;
	/// TestChatHistoryCitationAuthz), but the hits still depend on whatever readable history with that character the
	/// DB holds from earlier runs, so the case still cannot be golden.
	@Test
	public void f06_contextCharacterHistoryRefWs() throws Exception {
		Fx fx = new Fx("f06_contextCharacterHistoryRefWs", Path2.WS);
		fx.characters();
		BaseRecord mara = fx.person("Mara", "female", "Green", "#008000", "Brown", "#964b00", "long");
		fx.config(null);
		fx.promptConfig();
		/// A prior conversation on the same config, one turn, used as a context reference below.
		fx.session(null);
		fx.turn("Senna, the harvest festival starts on Friday at the old mill.");
		BaseRecord prior = fx.chatReq;
		fx.turns.clear();
		fx.chatReq = null;
		fx.session(Arrays.asList(ref(prior)));
		fx.turn("What do you think of @[Mara](" + mara.get(FieldNames.FIELD_OBJECT_ID) + "), and when is the festival?");
		check(fx);
	}

	/// Reminders: assist=true, remindEvery=2, promptConfig (reminders need one today), four turns, REST.
	@Test
	public void f07_remindersRest() throws Exception {
		Fx fx = new Fx("f07_remindersRest", Path2.REST);
		fx.characters();
		fx.config(c -> {
			c.setValue("assist", true);
			c.setValue("remindEvery", 2);
		});
		fx.promptConfig();
		fx.session(null);
		fx.turn("Good morning, Senna.");
		fx.turn("What should we do today?");
		fx.turn("The weather looks fine.");
		fx.turn("Let us go to the harbor.");
		check(fx);
	}

	/// Prune: prune=true, messageTrim=4, five turns (history exceeds the trim), REST. Perturbation "prune"
	/// changes messageTrim to 6 and must produce a golden mismatch.
	@Test
	public void f08_pruneRest() throws Exception {
		Fx fx = new Fx("f08_pruneRest", Path2.REST);
		int trim = perturb(PERTURB_PRUNE) ? 6 : 4;
		fx.config(c -> {
			c.setValue("prune", true);
			c.setValue("messageTrim", trim);
		});
		fx.promptConfig();
		fx.session(null);
		fx.turn("Turn one: tell me about apples.");
		fx.turn("Turn two: and pears?");
		fx.turn("Turn three: and plums?");
		fx.turn("Turn four: and cherries?");
		fx.turn("Turn five: which is best?");
		check(fx);
	}

	/// Policy: heuristic policyTemplate "rpg" + LLM compliance check on every response (its wire request is
	/// captured), characters, REST, two turns.
	@Test
	public void f09_policyComplianceRest() throws Exception {
		Fx fx = new Fx("f09_policyComplianceRest", Path2.REST);
		fx.characters();
		fx.config(c -> {
			c.setValue("policyTemplate", "rpg");
			c.setValue("complianceCheck", true);
			c.setValue("complianceCheckEvery", 1);
		});
		fx.promptConfig();
		fx.session(null);
		fx.turn("Senna, tell me about your day.");
		fx.turn("What are you planning for tomorrow?");
		check(fx);
	}

	/// Memory extraction on cadence (extractMemories, every 2; no memoryExtractionPrompt => today's default
	/// extractor) on the WS path; its wire request is captured. Three turns.
	@Test
	public void f10_memoryExtractionWs() throws Exception {
		Fx fx = new Fx("f10_memoryExtractionWs", Path2.WS);
		fx.characters();
		fx.wf.enable("memory.extract", true).param("memory.extract", "memoryExtractionEvery", 2);
		fx.config(null);
		fx.promptTemplate("memoryChat");
		fx.session(null);
		fx.turn("Senna, I hid the spare key under the blue flowerpot.");
		fx.turn("And I owe the baker three coppers.");
		fx.turn("Remember both of those for me.");
		check(fx);
	}

	/// Keyframe on cadence (keyframeEvery=2), characters + promptConfig, REST, three turns.
	@Test
	public void f11_keyframeRest() throws Exception {
		Fx fx = new Fx("f11_keyframeRest", Path2.REST);
		fx.characters();
		fx.config(c -> c.setValue("keyframeEvery", 2));
		fx.promptConfig();
		fx.session(null);
		fx.turn("Senna, we set out for the mountains at dawn.");
		fx.turn("The pass was blocked by snow.");
		fx.turn("We turned back to the village.");
		check(fx);
	}

	/// Auto title/icon after the first exchange (its wire request is captured), REST, one turn.
	@Test
	public void f12_autoTitleRest() throws Exception {
		Fx fx = new Fx("f12_autoTitleRest", Path2.REST);
		fx.config(c -> c.setValue("autoTitle", true));
		fx.promptConfig();
		fx.session(null);
		fx.turn("Can you help me plan a vegetable garden for a small yard?");
		check(fx);
	}

	/// WS-only interaction history: one olio.interaction between the two characters (created with
	/// InteractionExtractor's two-phase pattern) is rendered into the user message. Characters + template, WS.
	@Test
	public void f13_interactionHistoryWs() throws Exception {
		Fx fx = new Fx("f13_interactionHistoryWs", Path2.WS);
		fx.characters();
		ParameterList plist = ParameterList.newParameterList(FieldNames.FIELD_PATH, "~/Interactions");
		plist.parameter(FieldNames.FIELD_NAME, "Golden interaction " + fx.sfx);
		BaseRecord inter = IOSystem.getActiveContext().getFactory().newInstance(OlioModelNames.MODEL_INTERACTION, fx.user, null, plist);
		inter.set(FieldNames.FIELD_TYPE, org.cote.accountmanager.olio.InteractionEnumType.BETRAY);
		inter.set("state", org.cote.accountmanager.schema.type.ActionResultEnumType.COMPLETE);
		inter.set(FieldNames.FIELD_DESCRIPTION, "Senna sold Stephen's map to the smugglers");
		inter.set(org.cote.accountmanager.olio.schema.OlioFieldNames.FIELD_ACTOR_TYPE, fx.sysChar.getSchema());
		inter.set("interactorType", fx.usrChar.getSchema());
		inter.set("actorOutcome", org.cote.accountmanager.olio.OutcomeEnumType.FAVORABLE);
		inter.set("interactorOutcome", org.cote.accountmanager.olio.OutcomeEnumType.UNFAVORABLE);
		inter = IOSystem.getActiveContext().getAccessPoint().create(fx.user, inter);
		assertNotNull("interaction", inter);
		inter.set(org.cote.accountmanager.olio.schema.OlioFieldNames.FIELD_ACTOR, fx.sysChar);
		inter.set(org.cote.accountmanager.olio.schema.OlioFieldNames.FIELD_INTERACTOR, fx.usrChar);
		IOSystem.getActiveContext().getRecordUtil().updateRecord(inter);
		fx.config(null);
		fx.promptTemplate("memoryChat");
		fx.session(null);
		fx.turn("Senna, we need to talk about the map.");
		check(fx);
	}
}
