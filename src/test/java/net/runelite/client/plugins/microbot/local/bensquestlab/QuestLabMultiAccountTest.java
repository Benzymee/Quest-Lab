package net.runelite.client.plugins.microbot.local.bensquestlab;

import static org.junit.Assert.*;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.ServerSocket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import net.runelite.client.plugins.microbot.local.benactionlog.BenActionLog;
import org.junit.After;
import org.junit.Test;

@SuppressWarnings("deprecation")
public class QuestLabMultiAccountTest {
	private final Gson gson = QuestLabGson.create(new Gson());

	@After
	public void resetAccount() {
		QuestLabPaths.setAccount("main");
	}

	private static JsonObject obj(String json) {
		return new JsonParser().parse(json).getAsJsonObject();
	}

	@Test public void labelsAreNormalizedAndMainKeepsTheOriginalFolder() {
		assertEquals("alt", QuestLabPaths.normalizeAccount(" Alt "));
		assertEquals("main", QuestLabPaths.normalizeAccount("../evil"));
		assertEquals("main", QuestLabPaths.normalizeAccount(""));
		assertEquals(QuestLabPaths.base(), QuestLabPaths.accountRoot("main"));
		assertEquals(QuestLabPaths.base().resolve("accounts").resolve("alt"), QuestLabPaths.accountRoot("alt"));
		QuestLabPaths.setAccount("alt");
		assertEquals(QuestLabPaths.accountRoot("alt"), QuestLabPaths.root());
		assertEquals("Quest Lab Alt", QuestLabMcp.title("alt"));
		assertEquals("Quest Lab Main", QuestLabMcp.title("main"));
	}

	@Test public void identityRequiresAnExplicitBindingAndTheSameCharacter() throws Exception {
		Path file = Files.createTempDirectory("questlab-identity").resolve("binding.json");
		QuestLabIdentity id = new QuestLabIdentity("alt", file);
		id.observe(true, 111L, "AltChar");
		assertTrue(id.check().startsWith("ACCOUNT_NOT_BOUND"));
		id.bind(111L, "AltChar");
		assertNull(id.check());
		id.observe(true, 222L, "MainChar");
		assertTrue(id.check().startsWith("ACCOUNT_MISMATCH"));
		id.observe(false, 0, "");
		assertTrue(id.check().startsWith("NOT_LOGGED_IN"));
		QuestLabIdentity reloaded = new QuestLabIdentity("alt", file);
		reloaded.observe(true, 111L, "AltChar");
		assertNull("binding persists", reloaded.check());
		assertEquals("AltChar", reloaded.status().get("boundCharacter"));
	}

	@Test public void actionsAreRefusedWhenTheCharacterDoesNotMatch() {
		QuestLabApi api = new QuestLabApi(new BensQuestLabConfig() {
			@Override public boolean allowBridgeAutomation() { return true; }
		}, null, null, null, null, () -> "");
		api.identityGuard = () -> "ACCOUNT_MISMATCH: test";
		Map<?, ?> r = (Map<?, ?>) api.handle("POST", "/questlab/walk/to", Map.of(), Map.of("x", 3200, "y", 3200));
		assertEquals(Boolean.FALSE, r.get("success"));
		assertTrue(String.valueOf(r.get("message")).startsWith("ACCOUNT_MISMATCH"));
	}

	@Test public void gameplayRoutesRefuseUnboundDisconnectedAndWrongCharactersBeforeDispatch() {
		QuestLabApi api = new QuestLabApi(new BensQuestLabConfig() {
			@Override public boolean allowBridgeAutomation() { return true; }
			@Override public boolean allowCombat() { return true; }
			@Override public boolean allowWorldHop() { return true; }
			@Override public boolean allowSocial() { return true; }
		}, null, null, null, null, () -> "");
		for (String reason : List.of("ACCOUNT_NOT_BOUND: test", "NOT_LOGGED_IN: test", "ACCOUNT_MISMATCH: test")) {
			api.identityGuard = () -> reason;
			for (String route : List.of("quest/run", "walk/to", "act/npc", "act/object", "act/item", "act/use", "act/pickup",
					"act/dialogue/continue", "act/dialogue/choose", "qh/select", "bank/open", "bank/close", "bank/withdraw",
					"bank/deposit", "bank/withdraw-all", "bank/deposit-all", "bank/deposit-inventory", "shop/buy", "shop/sell",
					"shop/close", "ge/open", "ge/buy", "ge/sell", "ge/collect", "ge/cancel", "ui/click", "ui/close",
					"ui/input-number", "ui/input-text", "combat/attack", "combat/fight", "combat/auto-retaliate", "consume",
					"run", "prayer/set", "prayer/quick", "prayer/off-all", "magic/cast", "skill/gather", "skill/make",
					"world/hop", "trade/request", "trade/offer", "trade/accept", "trade/decline", "chat/send", "camera/set",
					"camera/turn-to", "bank/tab", "bank/note-mode", "bank/placeholder-release", "preset/load")) {
				Object result = api.handle("POST", "/questlab/" + route, Map.of(), Map.of());
				assertTrue(route + ": " + result, result instanceof Map);
				assertEquals(route, reason, ((Map<?, ?>) result).get("message"));
			}
		}
	}

	@Test public void mcpRefusesCallsNamingAnotherAccountAndStripsItsOwn() {
		QuestLabPaths.setAccount("main");
		List<Map<String, Object>> seen = new ArrayList<>();
		QuestLabMcp mcp = new QuestLabMcp(gson, (method, path, query, body) -> {
			seen.add(new LinkedHashMap<>(body));
			return Map.of("success", true);
		});
		JsonObject wrong = obj(mcp.handle("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"name\":\"walk_to\","
				+ "\"arguments\":{\"x\":1,\"y\":2,\"account\":\"alt\"}}}")).getAsJsonObject("result");
		assertTrue(wrong.get("isError").getAsBoolean());
		assertTrue(wrong.toString().contains("ACCOUNT_MISMATCH"));
		assertTrue("nothing reached the routes", seen.isEmpty());
		JsonObject right = obj(mcp.handle("{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/call\",\"params\":{\"name\":\"walk_to\","
				+ "\"arguments\":{\"x\":1,\"y\":2,\"account\":\"main\"}}}")).getAsJsonObject("result");
		assertFalse(right.get("isError").getAsBoolean());
		assertEquals(1, seen.size());
		assertFalse(seen.get(0).containsKey("account"));
		JsonObject info = obj(mcp.handle("{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"initialize\",\"params\":{}}"))
				.getAsJsonObject("result").getAsJsonObject("serverInfo");
		assertEquals("Quest Lab Main", info.get("title").getAsString());
	}

	@Test public void routerRequiresAnAccountAndRoutesOnlyToItsBinding() {
		List<String> local = new ArrayList<>();
		List<String> forwarded = new ArrayList<>();
		QuestLabRouter router = new QuestLabRouter(gson, json -> {
			local.add(json);
			JsonObject req = obj(json);
			if ("tools/list".equals(req.get("method").getAsString())) {
				return "{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{\"tools\":[{\"name\":\"status\",\"description\":\"d\","
						+ "\"inputSchema\":{\"type\":\"object\",\"properties\":{}}}]}}";
			}
			return "{\"jsonrpc\":\"2.0\",\"id\":" + req.get("id") + ",\"result\":{\"from\":\"main\"}}";
		}, "main", () -> "alt=8096, bad=1, x/y=9000", label -> "alt".equals(label) ? "alt-token" : null, (port, token, body) -> {
			forwarded.add(port + "|" + token + "|" + body);
			return "{\"jsonrpc\":\"2.0\",\"id\":9,\"result\":{\"from\":\"alt\"}}";
		});
		assertEquals(List.of("main", "alt"), router.accounts());

		JsonObject list = obj(router.handle("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}")).getAsJsonObject("result");
		JsonObject schema = list.getAsJsonArray("tools").get(0).getAsJsonObject().getAsJsonObject("inputSchema");
		assertTrue(schema.getAsJsonArray("required").toString().contains("account"));
		JsonArray values = schema.getAsJsonObject("properties").getAsJsonObject("account").getAsJsonArray("enum");
		assertEquals(2, values.size());

		JsonObject missing = obj(router.handle("{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/call\",\"params\":{\"name\":\"status\",\"arguments\":{}}}"));
		assertEquals(-32602, missing.getAsJsonObject("error").get("code").getAsInt());
		JsonObject unknown = obj(router.handle("{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"tools/call\",\"params\":{\"name\":\"status\",\"arguments\":{\"account\":\"third\"}}}"));
		assertEquals(-32602, unknown.getAsJsonObject("error").get("code").getAsInt());
		assertTrue(forwarded.isEmpty());

		int before = local.size();
		JsonObject mine = obj(router.handle("{\"jsonrpc\":\"2.0\",\"id\":4,\"method\":\"tools/call\",\"params\":{\"name\":\"status\",\"arguments\":{\"account\":\"main\"}}}"));
		assertEquals("main", mine.getAsJsonObject("result").get("from").getAsString());
		assertEquals(before + 1, local.size());
		assertTrue(forwarded.isEmpty());

		JsonObject alt = obj(router.handle("{\"jsonrpc\":\"2.0\",\"id\":5,\"method\":\"tools/call\",\"params\":{\"name\":\"status\",\"arguments\":{\"account\":\"alt\"}}}"));
		assertEquals("alt", alt.getAsJsonObject("result").get("from").getAsString());
		assertEquals(before + 1, local.size());
		assertEquals(1, forwarded.size());
		assertTrue(forwarded.get(0).startsWith("8096|alt-token|"));
		assertTrue("the account stays in the forwarded call so the peer re-checks it", forwarded.get(0).contains("\"account\":\"alt\""));
	}

	@Test public void privateEndpointsNeedTheAccountToken() throws Exception {
		QuestLabPaths.setAccount("qltest");
		Path root = QuestLabPaths.root();
		int port;
		try (ServerSocket s = new ServerSocket(0)) {
			port = s.getLocalPort();
		}
		QuestLabAgentBridge bridge = new QuestLabAgentBridge(gson, null, BenActionLog.forScript("questlab-multi-test"));
		try {
			bridge.start(port);
			assertTrue(bridge.isRunning());
			QuestLabMcp mcp = new QuestLabMcp(gson, (method, path, query, body) -> Map.of("success", true));
			bridge.attach(null, mcp, new QuestLabChatGptMcp(gson, mcp, new BensQuestLabConfig() {
				@Override public boolean chatGptMcp() { return true; }
			}));
			String token = Files.readString(QuestLabPaths.chatGptTokenFile("qltest"), StandardCharsets.UTF_8).trim();
			String body = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}";
			assertEquals(401, post(port, "/chatgpt/mcp", null, body));
			assertEquals(401, post(port, "/chatgpt/mcp", "wrong", body));
			assertEquals(200, post(port, "/chatgpt/mcp", token, body));
			assertEquals("router is off by default", 503, post(port, "/chatgpt/router/mcp", token, body));
		} finally {
			bridge.stop();
			try (java.util.stream.Stream<Path> files = Files.walk(root)) {
				files.sorted(java.util.Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
			}
		}
	}

	private static int post(int port, String path, String token, String body) throws Exception {
		HttpURLConnection c = (HttpURLConnection) new URL("http://127.0.0.1:" + port + path).openConnection();
		c.setRequestMethod("POST");
		c.setDoOutput(true);
		c.setRequestProperty("Content-Type", "application/json");
		if (token != null) c.setRequestProperty(QuestLabRouter.TOKEN_HEADER, token);
		try (OutputStream out = c.getOutputStream()) {
			out.write(body.getBytes(StandardCharsets.UTF_8));
		}
		return c.getResponseCode();
	}
}
