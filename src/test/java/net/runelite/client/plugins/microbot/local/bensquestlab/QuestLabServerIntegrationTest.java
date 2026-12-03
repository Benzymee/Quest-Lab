package net.runelite.client.plugins.microbot.local.bensquestlab;

import static org.junit.Assert.*;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.lang.reflect.Proxy;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import net.runelite.client.plugins.microbot.local.benactionlog.BenActionLog;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/** Real HTTP, real bridge, real MCP surface and routes over a scripted game. user.home is sandboxed to a temp folder. */
@SuppressWarnings("deprecation")
public class QuestLabServerIntegrationTest {
	private String oldHome;
	private final Gson gson = QuestLabGson.create(new Gson());
	private QuestLabAgentBridge bridge;
	private QuestLabMcp mcp;
	private QuestLabSupervisorRoutes routes;
	private QuestLabSupervisor supervisor;
	private QuestLabRegistry registry;
	private boolean act;
	private int port;

	private final BensQuestLabConfig config = new BensQuestLabConfig() {
		@Override public boolean chatGptMcp() { return true; }
		@Override public boolean chatGptMayAct() { return act; }
		@Override public boolean allowBridgeAutomation() { return act; }
	};

	@Before public void up() throws Exception {
		oldHome = System.getProperty("user.home");
		System.setProperty("user.home", Files.createTempDirectory("ql-home").toString());
		QuestLabPaths.setAccount("itest");
	}

	@After public void down() {
		if (bridge != null) bridge.stop();
		if (registry != null) registry.stop();
		System.setProperty("user.home", oldHome);
		QuestLabPaths.setAccount("main");
	}

	private static int freePort() throws IOException {
		try (ServerSocket s = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
			return s.getLocalPort();
		}
	}

	/** A Host whose methods return harmless defaults except where a script says otherwise. */
	private QuestLabSupervisor.Host host(Map<String, Object> script) {
		return (QuestLabSupervisor.Host) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{QuestLabSupervisor.Host.class}, (p, m, a) -> {
			if (script.containsKey(m.getName())) return script.get(m.getName());
			if (m.getName().equals("refusal")) return null; // null = this client may act
			Class<?> r = m.getReturnType();
			if (r == boolean.class) return false;
			if (r == long.class) return System.currentTimeMillis();
			if (r == int.class) return 0;
			if (r == String.class) return m.getName().equals("character") ? "Tester" : "";
			if (r == Map.class) return new LinkedHashMap<>();
			if (r == List.class) return new ArrayList<>();
			if (r == int[].class) return new int[]{3200, 3200, 0};
			if (r == QuestLabSupervisor.Autopilot.class) return new QuestLabSupervisor.Autopilot();
			if (r == QuestLabSupervisor.Live.class) return new QuestLabSupervisor.Live();
			if (r == QuestLabSupervisor.Readiness.class) {
				QuestLabSupervisor.Readiness rd = new QuestLabSupervisor.Readiness();
				rd.known = true;
				rd.difficulty = "Novice";
				rd.wikiKnown = true;
				return rd;
			}
			return null;
		});
	}

	private void wire(QuestLabSupervisor.Host host) throws Exception {
		bridge = new QuestLabAgentBridge(gson, null, BenActionLog.forScript("questlab-itest"));
		QuestLabApi api = new QuestLabApi(config, null, null, null, null, null);
		mcp = new QuestLabMcp(gson, bridge::route);
		QuestLabChatGptMcp chatGpt = new QuestLabChatGptMcp(gson, mcp, config);
		QuestLabQueue queue = new QuestLabQueue(QuestLabPaths.root().resolve("agent/q.json"), QuestLabPaths.root().resolve("agent/h.jsonl"),
				n -> "cooks assistant".equalsIgnoreCase(n) || "Cook's Assistant".equals(n) ? "Cook's Assistant" : "sheep shearer".equalsIgnoreCase(n) ? "Sheep Shearer" : null);
		QuestLabKnowledge knowledge = new QuestLabKnowledge(QuestLabPaths.root().resolve("agent/k.jsonl"), QuestLabPaths.root().resolve("reports"), "1.13.0", "test");
		supervisor = new QuestLabSupervisor(host, queue, knowledge, new QuestLabWatchdog(), new QuestLabSupervisor.Settings());
		registry = new QuestLabRegistry(gson, () -> {
			Map<String, Object> m = new LinkedHashMap<>();
			m.put("port", bridge.port());
			m.put("chatgptEndpoint", "http://127.0.0.1:" + bridge.port() + "/chatgpt/mcp");
			m.put("boundCharacter", "Tester");
			m.put("loggedInCharacter", "Tester");
			m.put("ready", true);
			return m;
		});
		routes = new QuestLabSupervisorRoutes(gson, config, api, supervisor, knowledge, registry, new QuestLabIntegrations(null, null, BenActionLog.forScript("questlab-itest")),
				bridge, mcp, host, () -> {
					Map<String, Object> m = new LinkedHashMap<>();
					m.put("account", "itest");
					m.put("mayAct", true);
					return m;
				});
		api.supervisorRoutes = routes;
		bridge.attach(api, mcp, chatGpt);
		port = freePort();
		bridge.start(port, true);
	}

	private String post(String path, String token, String body) throws IOException {
		HttpURLConnection c = (HttpURLConnection) new URL("http://127.0.0.1:" + bridge.port() + path).openConnection();
		c.setRequestMethod("POST");
		c.setDoOutput(true);
		if (token != null) c.setRequestProperty("X-QuestLab-Token", token);
		c.getOutputStream().write(body.getBytes(StandardCharsets.UTF_8));
		int code = c.getResponseCode();
		if (code != 200) return "HTTP " + code;
		return new String(c.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
	}

	private String token() throws IOException {
		return Files.readString(QuestLabPaths.chatGptTokenFile("itest")).trim();
	}

	private JsonObject call(String tool, String args) throws IOException {
		String r = post("/chatgpt/mcp", token(), "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"name\":\"" + tool + "\",\"arguments\":" + args + "}}");
		JsonObject whole = new JsonParser().parse(r).getAsJsonObject();
		if (!whole.has("result")) {
			throw new AssertionError(tool + " returned a JSON-RPC error instead of a result: " + r);
		}
		return whole.getAsJsonObject("result");
	}

	private JsonObject payload(JsonObject callResult) {
		return new JsonParser().parse(callResult.getAsJsonArray("content").get(0).getAsJsonObject().get("text").getAsString()).getAsJsonObject();
	}

	@Test public void aTakenPortFallsBackToTheNextFreeOneAndIsPublished() throws Exception {
		wire(host(new HashMap<>()));
		bridge.stop();
		try (ServerSocket busy = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
			int taken = busy.getLocalPort();
			QuestLabAgentBridge other = new QuestLabAgentBridge(gson, null, BenActionLog.forScript("questlab-itest2"));
			other.start(taken, false);
			assertFalse("without auto-port a taken port fails", other.isRunning());
			assertTrue(other.lastError().length() > 0);
			other.start(taken, true);
			assertTrue("with auto-port the next free port is used", other.isRunning());
			assertNotEquals(taken, other.port());
			assertEquals(taken, other.requestedPort());
			other.stop();
		}
	}

	@Test public void theTunnelEndpointRequiresTheLocalTokenAndServesTheNewTools() throws Exception {
		wire(host(new HashMap<>()));
		assertEquals("HTTP 401", post("/chatgpt/mcp", "wrong-token", "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}"));
		assertEquals("HTTP 401", post("/chatgpt/mcp", null, "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}"));
		String list = post("/chatgpt/mcp", token(), "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}");
		JsonArray tools = new JsonParser().parse(list).getAsJsonObject().getAsJsonObject("result").getAsJsonArray("tools");
		List<String> names = new ArrayList<>();
		for (JsonElement t : tools) {
			JsonObject o = t.getAsJsonObject();
			names.add(o.get("name").getAsString());
			assertEquals("object", o.getAsJsonObject("inputSchema").get("type").getAsString());
		}
		assertEquals("no duplicate tool names", names.size(), new HashSet<>(names).size());
		for (String n : new String[]{"qh_select", "qh_autopilot", "autopilot_status", "quest_queue_start", "quest_queue_status", "quest_queue_pause",
				"quest_queue_resume", "quest_queue_stop", "quest_queue_add", "quest_queue_remove", "quest_queue_reorder", "quest_queue_skip",
				"quest_queue_history", "quest_queue_retry", "quest_supervisor_status", "quest_supervisor_pause", "quest_supervisor_resume",
				"quest_supervisor_recover", "quest_supervisor_blockers", "quest_supervisor_take_control", "quest_supervisor_release_control",
				"quest_supervisor_wait", "nav_diagnostics", "dialogue_advice", "server_health", "server_diagnostics", "server_connections",
				"client_registry", "client_identity", "client_binding_status", "tunnel_status", "integration_status", "server_capabilities",
				"quest_execution_history", "quest_optimization_report", "quest_suggest", "quest_prepare", "knowledge_search"}) {
			assertTrue("missing tool " + n, names.contains(n));
		}
		for (String forbidden : names) {
			assertFalse("no tool may return credentials: " + forbidden, forbidden.toLowerCase().contains("api_key") || forbidden.toLowerCase().contains("secret"));
		}
	}

	@Test public void readOnlyServerToolsWorkAndNeverContainTheToken() throws Exception {
		wire(host(new HashMap<>()));
		String token = token();
		for (String tool : new String[]{"server_health", "server_diagnostics", "server_connections", "client_registry", "client_identity",
				"client_binding_status", "tunnel_status", "integration_status", "server_capabilities", "quest_supervisor_status", "quest_queue_status",
				"nav_diagnostics", "dialogue_advice"}) {
			JsonObject r = call(tool, "{}");
			String text = r.getAsJsonArray("content").get(0).getAsJsonObject().get("text").getAsString();
			assertFalse(tool + " must not fail: " + text, r.has("isError") && r.get("isError").getAsBoolean());
			assertFalse(tool + " leaked the local token", text.contains(token));
			assertFalse(tool + " leaked a token file path", text.contains(".chatgpt-token"));
		}
		JsonObject health = payload(call("server_health", "{}"));
		assertTrue(health.get("status").getAsString(), health.get("status").getAsString().startsWith("READY"));
		assertEquals(bridge.port(), health.get("port").getAsInt());
		assertTrue(health.get("toolCount").getAsInt() > 100);
	}

	@Test public void actionToolsAreRefusedWithoutBothPermissionsAndWorkWithThem() throws Exception {
		wire(host(new HashMap<>()));
		act = false;
		String refused = post("/chatgpt/mcp", token(), "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"name\":\"quest_queue_start\","
				+ "\"arguments\":{\"quests\":[\"Cook's Assistant\"]}}}");
		assertTrue(refused, refused.contains("Action permission required"));
		assertNull("nothing was queued", supervisor.queue().queue());
		act = true;
		JsonObject started = payload(call("quest_queue_start", "{\"quests\":[\"Cook's Assistant\",\"Sheep Shearer\",\"Not A Quest\"],\"requestId\":\"r1\"}"));
		assertEquals(true, started.get("success").getAsBoolean());
		assertEquals("RUNNING", started.get("state").getAsString());
		assertEquals(2, started.getAsJsonArray("items").size());
		assertEquals("Not A Quest", started.getAsJsonArray("rejected").get(0).getAsString());
		JsonObject again = payload(call("quest_queue_start", "{\"quests\":[\"Cook's Assistant\"],\"requestId\":\"r1\"}"));
		assertEquals("same requestId is idempotent", started.get("id").getAsString(), again.get("id").getAsString());
		JsonObject st = payload(call("quest_supervisor_status", "{\"verbose\":true}"));
		assertEquals("Tester", st.get("character").getAsString());
		assertTrue(st.has("recommendedNextAction"));
		assertTrue(st.has("queue"));
		JsonObject paused = payload(call("quest_queue_pause", "{\"reason\":\"test\"}"));
		assertEquals("PAUSED", paused.get("state").getAsString());
		JsonObject bad = call("quest_queue_start", "{\"quests\":\"not-an-array\"}");
		assertTrue("schema validation rejects a malformed array", bad.get("isError").getAsBoolean());
	}

	@Test public void emergencyAndDangerousInputsAreRejectedBeforeAnyAction() throws Exception {
		wire(host(new HashMap<>()));
		act = true;
		assertTrue(call("quest_queue_start", "{\"driver\":\"rm -rf\",\"quests\":[\"Cook's Assistant\"]}").get("isError").getAsBoolean());
		assertTrue(call("quest_supervisor_recover", "{\"action\":\"DELETE_EVERYTHING\"}").get("isError").getAsBoolean());
		assertTrue("an unknown argument is refused", call("server_health", "{\"x\":1}").get("isError").getAsBoolean());
	}

	@Test public void theRegistryFileMatchesTheContractTheServerManagerReads() throws Exception {
		wire(host(new HashMap<>()));
		registry.start();
		Thread.sleep(600);
		Path f = QuestLabRegistry.dir().resolve(registry.instanceId() + ".json");
		assertTrue(Files.exists(f));
		JsonObject e = new JsonParser().parse(Files.readString(f)).getAsJsonObject();
		for (String k : new String[]{"instanceId", "pid", "processStart", "heartbeat", "account", "questLabVersion", "port", "chatgptEndpoint",
				"boundCharacter", "loggedInCharacter", "ready"}) {
			assertTrue("registry entry lacks " + k, e.has(k));
		}
		assertEquals(ProcessHandle.current().pid(), e.get("pid").getAsLong());
		assertEquals(bridge.port(), e.get("port").getAsInt());
		assertFalse("the registry never holds a credential", Files.readString(f).contains(token()));
		List<Map<String, Object>> list = QuestLabRegistry.list(gson);
		assertEquals("LIVE", list.get(0).get("status"));
		registry.stop();
		assertFalse("a clean shutdown removes the entry", Files.exists(f));
	}

	@Test public void suggestAndPrepareAreReadOnlyDryRunsOverLiveData() throws Exception {
		Map<String, Object> s = new HashMap<>();
		QuestLabQuestPicker.Candidate c = new QuestLabQuestPicker.Candidate();
		c.name = "Cook's Assistant";
		c.difficulty = "Novice";
		c.wikiKnown = true;
		c.start = new int[]{3208, 3213, 0};
		QuestLabQuestPicker.Candidate done = new QuestLabQuestPicker.Candidate();
		done.name = "Sheep Shearer";
		done.state = "FINISHED";
		done.difficulty = "Novice";
		s.put("candidates", new ArrayList<>(Arrays.asList(c, done)));
		wire(host(s));
		act = false; // dry runs need no action permission
		JsonObject sug = payload(call("quest_suggest", "{\"count\":3,\"difficulty\":\"novice\"}"));
		assertTrue(sug.get("success").getAsBoolean());
		assertEquals(1, sug.getAsJsonArray("picks").size());
		assertEquals("Cook's Assistant", sug.getAsJsonArray("picks").get(0).getAsJsonObject().get("quest").getAsString());
		assertTrue(sug.getAsJsonObject("rejected").get("Sheep Shearer").getAsString().contains("already completed"));
		JsonObject prep = payload(call("quest_prepare", "{\"quest\":\"Cook's Assistant\"}"));
		assertEquals("Cook's Assistant", prep.get("quest").getAsString());
		assertTrue(prep.get("known").getAsBoolean());
		assertEquals("Novice", prep.get("difficulty").getAsString());
	}
}
