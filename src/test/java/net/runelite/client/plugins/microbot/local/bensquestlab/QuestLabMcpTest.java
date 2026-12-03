package net.runelite.client.plugins.microbot.local.bensquestlab;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.Test;

public class QuestLabMcpTest {
	private final Gson gson = QuestLabGson.create(new Gson());
	private final List<String> calls = new ArrayList<>();

	private QuestLabMcp mcp() {
		return new QuestLabMcp(gson, (method, path, query, body) -> {
			calls.add(method + " " + path + " " + body);
			if (path.equals("/questlab/nope")) {
				return QuestLabApi.NOT_FOUND;
			}
			Map<String, Object> m = new LinkedHashMap<>();
			m.put("success", !path.contains("/act/"));
			m.put("path", path);
			m.put("query", query);
			return m;
		});
	}

	@SuppressWarnings("deprecation")
	private static JsonObject obj(String json) {
		return new JsonParser().parse(json).getAsJsonObject();
	}

	@Test
	public void initializeNegotiatesVersionAndAdvertisesCapabilities() {
		JsonObject r = obj(mcp().handle("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{\"protocolVersion\":\"2025-03-26\"}}"));
		JsonObject result = r.getAsJsonObject("result");
		assertEquals("2025-03-26", result.get("protocolVersion").getAsString());
		assertTrue(result.getAsJsonObject("capabilities").has("tools"));
		assertTrue(result.getAsJsonObject("capabilities").has("resources"));
		assertTrue(result.getAsJsonObject("capabilities").has("prompts"));
		assertEquals("bens-quest-lab", result.getAsJsonObject("serverInfo").get("name").getAsString());

		JsonObject odd = obj(mcp().handle("{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"initialize\",\"params\":{\"protocolVersion\":\"1999-01-01\"}}"));
		assertEquals("2025-06-18", odd.getAsJsonObject("result").get("protocolVersion").getAsString());
	}

	@Test
	public void notificationsGetNoBodyAndUnknownMethodsError() {
		assertNull(mcp().handle("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}"));
		JsonObject r = obj(mcp().handle("{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"no/such\"}"));
		assertEquals(-32601, r.getAsJsonObject("error").get("code").getAsInt());
		JsonObject parse = obj(mcp().handle("{not json"));
		assertEquals(-32700, parse.getAsJsonObject("error").get("code").getAsInt());
	}

	@Test
	public void toolsListHasSchemasAndReadOnlyHints() {
		QuestLabMcp m = mcp();
		JsonArray tools = obj(m.handle("{\"jsonrpc\":\"2.0\",\"id\":4,\"method\":\"tools/list\"}"))
				.getAsJsonObject("result").getAsJsonArray("tools");
		assertEquals(m.toolCount(), tools.size());
		assertTrue(tools.size() >= 45);
		Map<String, JsonObject> byName = new HashMap<>();
		for (JsonElement e : tools) {
			byName.put(e.getAsJsonObject().get("name").getAsString(), e.getAsJsonObject());
		}
		for (String name : new String[]{"observe", "qh_current", "walk_to", "act_npc", "job_status", "wiki_quest", "run_start",
				"bank_withdraw", "bank_deposit", "bank_open", "bank_close", "shop_inspect", "shop_buy", "shop_sell", "shop_close", "widget_tree", "action_wait", "job_cancel", "inventory_slot_action", "equipment_remove", "equipment_wear", "capabilities", "ui_find", "ui_click",
				"ui_input_number", "ui_close", "bank_withdraw_all", "bank_deposit_all", "bank_deposit_inventory", "ge_status", "ge_price", "ge_open", "ge_buy",
				"ge_sell", "ge_collect", "ge_cancel", "combat_status", "combat_attack", "combat_fight", "combat_style", "consume",
				"run_toggle", "prayer_status", "prayer_set", "magic_status", "magic_cast", "skill_progress", "skill_gather", "skill_make",
				"world_status", "world_hop", "trade_status", "trade_accept", "chat_send", "ui_input_text", "camera_set", "camera_turn_to",
				"bank_tab", "bank_note_mode", "bank_placeholder_release", "preset_save", "preset_load", "task_checkpoint", "task",
				"memory_save", "memory", "transaction_history", "policy", "interaction_record_start", "interaction_record_stop",
				"interaction_record_status", "interaction_record_export", "interaction_context", "interaction_target_inspect",
				"interaction_menu_inspect", "interaction_execute", "interaction_verify", "input_mouse_move", "input_mouse_click",
				"input_menu_select", "input_mouse_drag", "input_mouse_scroll", "input_keyboard_press", "profile_create", "profile_inspect",
				"profile_update", "profile_analyze", "profile_compare", "profile_export", "profile_reset", "playstyle_preferences",
				"playstyle_set_preference", "playstyle_activity_profile", "inventory_arrange"}) {
			assertTrue(name, byName.containsKey(name));
			assertEquals("object", byName.get(name).getAsJsonObject("inputSchema").get("type").getAsString());
		}
		assertTrue(byName.get("observe").getAsJsonObject("annotations").get("readOnlyHint").getAsBoolean());
		assertTrue(!byName.get("act_npc").getAsJsonObject("annotations").get("readOnlyHint").getAsBoolean());
		assertEquals("x", byName.get("walk_to").getAsJsonObject("inputSchema").getAsJsonArray("required").get(0).getAsString());
	}

	@Test
	public void toolsCallRoutesArgumentsAndFlagsFailures() {
		QuestLabMcp m = mcp();
		JsonObject ok = obj(m.handle("{\"jsonrpc\":\"2.0\",\"id\":5,\"method\":\"tools/call\",\"params\":{\"name\":\"walk_path\","
				+ "\"arguments\":{\"x\":3208,\"y\":3214,\"plane\":0}}}")).getAsJsonObject("result");
		assertTrue(!ok.get("isError").getAsBoolean());
		String text = ok.getAsJsonArray("content").get(0).getAsJsonObject().get("text").getAsString();
		assertTrue(text, text.contains("/questlab/walk/path"));
		assertTrue("whole numbers reach the API as integers", text.contains("\"x\":\"3208\""));

		JsonObject failed = obj(m.handle("{\"jsonrpc\":\"2.0\",\"id\":6,\"method\":\"tools/call\",\"params\":{\"name\":\"act_npc\","
				+ "\"arguments\":{\"name\":\"Cook\"}}}")).getAsJsonObject("result");
		assertTrue("success:false from the API is an MCP tool error", failed.get("isError").getAsBoolean());

		JsonObject unknown = obj(m.handle("{\"jsonrpc\":\"2.0\",\"id\":7,\"method\":\"tools/call\",\"params\":{\"name\":\"nope\"}}"))
				.getAsJsonObject("result");
		assertTrue(unknown.get("isError").getAsBoolean());
	}

	@Test
	public void invalidArgumentsNeverReachTheRouter() {
		QuestLabMcp m = mcp();
		for (String arguments : new String[]{"{}", "{\"x\":1.5,\"y\":2}",
				"{\"x\":\"1\",\"y\":2}", "{\"x\":1,\"y\":2,\"extra\":true}", "[]"}) {
			JsonObject r = obj(m.handle("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\","
					+ "\"params\":{\"name\":\"walk_to\",\"arguments\":" + arguments + "}}"));
			assertTrue(arguments, r.getAsJsonObject("result").get("isError").getAsBoolean());
			assertTrue(arguments, r.toString().contains("INVALID_ARGUMENT"));
		}
		assertTrue(calls.isEmpty());
	}

	@Test
	public void batchesResourcesAndPrompts() {
		QuestLabMcp m = mcp();
		JsonArray batch = new JsonParser().parse(m.handle("[{\"jsonrpc\":\"2.0\",\"id\":8,\"method\":\"ping\"},"
				+ "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"},"
				+ "{\"jsonrpc\":\"2.0\",\"id\":9,\"method\":\"resources/read\",\"params\":{\"uri\":\"questlab://wiki/Cook%27s%20Assistant\"}}]"))
				.getAsJsonArray();
		assertEquals(2, batch.size());
		String read = batch.get(1).getAsJsonObject().getAsJsonObject("result").getAsJsonArray("contents").get(0)
				.getAsJsonObject().get("text").getAsString();
		assertTrue(read, read.contains("Cook's Assistant"));
		JsonObject prompt = obj(m.handle("{\"jsonrpc\":\"2.0\",\"id\":10,\"method\":\"prompts/get\",\"params\":{\"name\":\"play_quest\","
				+ "\"arguments\":{\"quest\":\"Demon Slayer\"}}}")).getAsJsonObject("result");
		assertTrue(prompt.getAsJsonArray("messages").get(0).getAsJsonObject().getAsJsonObject("content").get("text").getAsString()
				.contains("Demon Slayer"));
	}

	@Test
	public void automationGoalIsConsistentAcrossInitializationPromptAndCapabilities() {
		QuestLabMcp m = mcp();
		String instructions = obj(m.handle("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{}}"))
				.getAsJsonObject("result").get("instructions").getAsString();
		assertTrue(instructions.contains("full automation and fast, efficient quest completion"));
		assertTrue(instructions.contains("without repeated per-step approval"));
		assertTrue(instructions.contains("not a claim that every quest or step is implemented"));
		assertTrue(instructions.contains("do not grant permissions or bypass safeguards"));
		assertTrue(instructions.contains("Never blindly restart uncertain input"));
		String prompt = obj(m.handle("{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"prompts/get\",\"params\":{\"name\":\"play_quest\","
				+ "\"arguments\":{\"quest\":\"Cook's Assistant\"}}}"))
				.getAsJsonObject("result").getAsJsonArray("messages").get(0).getAsJsonObject()
				.getAsJsonObject("content").get("text").getAsString();
		assertTrue(prompt.contains(QuestLabMcp.automationInstructions()));
		assertTrue(prompt.contains("Cook's Assistant"));
		Map<?, ?> automation = (Map<?, ?>) QuestLabApi.capabilities().get("automation");
		assertEquals("quest_run", automation.get("preferredEntryPoint"));
		assertEquals("quest_status", automation.get("monitor"));
		assertEquals("quest_stop", automation.get("cancel"));
		assertTrue(String.valueOf(automation.get("coverage")).contains("not universal quest-solving"));
	}

	@Test
	public void pickOptionUsesStepWording() {
		String[] npc = {"Talk-to", null, "Attack", "Pickpocket", "Examine"};
		assertNull(QuestLabReplayScript.pickOption(npc, "Speak to Hans in the courtyard.", true));
		assertNull(QuestLabReplayScript.pickOption(npc, "Kill the guard to get the key.", true));
		assertEquals("Pickpocket", QuestLabReplayScript.pickOption(npc, "Pickpocket the man for a key.", true));
		String[] ladder = {"Climb-up", "Climb-down", null, null, null};
		assertEquals("Climb-down", QuestLabReplayScript.pickOption(ladder, "Climb down the ladder to the cellar.", false));
		String[] door = {"Open", null, null};
		assertNull(QuestLabReplayScript.pickOption(door, "Go through the door.", false));
		assertEquals("Open", QuestLabReplayScript.pickOption(door, "Open the door.", false));
		String[] lockedDoor = {"Open", "Pick-lock", "Examine"};
		assertEquals("Pick-lock", QuestLabReplayScript.pickOption(lockedDoor, "Pick lock the locked door.", false));
		assertNull(QuestLabReplayScript.pickOption(new String[]{"Enter"}, "Go through the door.", false));
		assertNull(QuestLabReplayScript.pickOption(new String[]{null, "Examine"}, "x", false));
	}

	static final class Holder {
		List<String> options = java.util.Collections.emptyList();
		Map<String, Object> extra = java.util.Collections.emptyMap();
	}

	@Test
	public void serializesJdkEmptyCollectionsThatPlainGsonRejectsOnJava17() {
		Map<String, Object> status = new LinkedHashMap<>();
		status.put("options", java.util.Collections.emptyList());
		status.put("none", java.util.Collections.emptyMap());
		status.put("locked", java.util.Collections.unmodifiableList(new ArrayList<>(List.of("a", "b"))));
		status.put("fixed", java.util.Arrays.asList(1, 2));
		status.put("single", java.util.Collections.singletonList("x"));
		status.put("nested", List.of(java.util.Collections.emptyList()));
		status.put("holder", new Holder());
		status.put("missing", null);
		String json = gson.toJson(status);
		assertTrue(json, json.contains("\"options\":[]"));
		assertTrue(json, json.contains("\"none\":{}"));
		assertTrue(json, json.contains("\"locked\":[\"a\",\"b\"]"));
		assertTrue(json, json.contains("\"fixed\":[1,2]"));
		assertTrue(json, json.contains("\"single\":[\"x\"]"));
		assertTrue(json, json.contains("\"nested\":[[]]"));
		assertTrue(json, json.contains("\"holder\":{\"options\":[],\"extra\":{}}"));
		assertTrue(json, !json.contains("missing"));

		Map<String, Object> back = gson.fromJson("{\"a\":[1,2],\"b\":{\"c\":true}}",
				new com.google.gson.reflect.TypeToken<Map<String, Object>>() { }.getType());
		assertEquals(2, ((List<?>) back.get("a")).size());
		assertEquals(Boolean.TRUE, ((Map<?, ?>) back.get("b")).get("c"));
	}

	@Test
	public void mcpToolCallSucceedsWhenTheApiReturnsAnEmptyList() {
		QuestLabMcp server = new QuestLabMcp(gson, (method, path, query, body) -> {
			Map<String, Object> m = new LinkedHashMap<>();
			m.put("recording", false);
			m.put("lastOptions", java.util.Collections.emptyList());
			return m;
		});
		JsonObject result = obj(server.handle("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\","
				+ "\"params\":{\"name\":\"status\",\"arguments\":{}}}")).getAsJsonObject("result");
		assertTrue(!result.get("isError").getAsBoolean());
		String text = result.getAsJsonArray("content").get(0).getAsJsonObject().get("text").getAsString();
		assertTrue(text, text.contains("\"lastOptions\":[]"));
	}

	@Test
	public void bridgeActionsDefaultOffAndCannotEnableQuestHelperAutopilot() {
		BensQuestLabConfig defaultConfig = new BensQuestLabConfig() { };
		assertTrue(!defaultConfig.allowBridgeAutomation());
		QuestLabApi readOnly = new QuestLabApi(defaultConfig, null, null, null, null, null);
		Map<String, Object> action = Map.of("id", 1);
		Map<?, ?> denied = (Map<?, ?>) readOnly.handle("POST", "/questlab/act/npc", Map.of(), action);
		assertEquals(false, denied.get("success"));
		BensQuestLabConfig enabled = new BensQuestLabConfig() {
			@Override public boolean allowBridgeAutomation() { return true; }
		};
		QuestLabApi guarded = new QuestLabApi(enabled, null, null, null, null, null);
		Map<?, ?> autopilot = (Map<?, ?>) guarded.handle("POST", "/questlab/qh/autopilot", Map.of(), Map.of("on", true));
		assertEquals(false, autopilot.get("success"));
	}

	@Test
	public void chatGptConnectorAdvertisesActionsButRechecksBothSwitchesOnEveryCall() {
		java.util.concurrent.atomic.AtomicBoolean connector = new java.util.concurrent.atomic.AtomicBoolean(true);
		java.util.concurrent.atomic.AtomicBoolean actions = new java.util.concurrent.atomic.AtomicBoolean(false);
		java.util.concurrent.atomic.AtomicBoolean bridgeActions = new java.util.concurrent.atomic.AtomicBoolean(true);
		BensQuestLabConfig settings = new BensQuestLabConfig() {
			@Override public boolean chatGptMcp() { return connector.get(); }
			@Override public boolean chatGptMayAct() { return actions.get(); }
			@Override public boolean allowBridgeAutomation() { return bridgeActions.get(); }
		};
		QuestLabChatGptMcp adapter = new QuestLabChatGptMcp(gson, mcp(), settings);
		String list = adapter.handle("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}");
		assertTrue(list.contains("\"observe\""));
		assertTrue(list.contains("\"emergency_stop\""));
		assertTrue(list.contains("\"record_pause\""));
		assertTrue(list.contains("\"dialogue_history\""));
		assertTrue(list.contains("\"act_npc\""));
		assertTrue(list.contains("DISABLED: requires both ChatGPT action permission"));
		assertTrue(!list.contains("\"widget_tree\""));
		assertTrue(!list.contains("\"ui_find\""));
		assertTrue(list.contains("\"ui_click\""));
		JsonObject advertised = obj(list).getAsJsonObject("result");
		for (JsonElement tool : advertised.getAsJsonArray("tools")) {
			JsonObject entry = tool.getAsJsonObject();
			if (entry.get("name").getAsString().equals("record_pause") || entry.get("name").getAsString().equals("emergency_stop")) {
				assertTrue("recording and stop tools must not claim to be read-only",
						!entry.getAsJsonObject("annotations").get("readOnlyHint").getAsBoolean());
			}
		}
		String call = "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/call\",\"params\":{\"name\":\"act_npc\",\"arguments\":{\"id\":1}}}";
		assertEquals(-32003, obj(adapter.handle(call)).getAsJsonObject("error").get("code").getAsInt());
		assertTrue(calls.isEmpty());
		actions.set(true);
		assertTrue(adapter.handle(call).contains("/questlab/act/npc"));
		assertEquals(1, calls.size());
		bridgeActions.set(false);
		assertEquals(-32003, obj(adapter.handle(call)).getAsJsonObject("error").get("code").getAsInt());
		connector.set(false);
		assertEquals(-32000, obj(adapter.handle("{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"tools/list\"}"))
				.getAsJsonObject("error").get("code").getAsInt());
	}

	@Test
	public void privateDiscoveryUsesTheCurrentRegistrySchemasAndGatesEveryAction() {
		QuestLabMcp upstream = mcp();
		QuestLabChatGptMcp adapter = new QuestLabChatGptMcp(gson, upstream, new BensQuestLabConfig() {
			@Override public boolean chatGptMcp() { return true; }
		});
		Map<String, JsonObject> schemas = new HashMap<>();
		for (JsonElement tool : obj(upstream.handle("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}"))
				.getAsJsonObject("result").getAsJsonArray("tools")) {
			JsonObject entry = tool.getAsJsonObject();
			schemas.put(entry.get("name").getAsString(), entry.getAsJsonObject("inputSchema"));
		}
		java.util.Set<String> names = new java.util.HashSet<>();
		for (JsonElement tool : obj(adapter.handle("{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\"}"))
				.getAsJsonObject("result").getAsJsonArray("tools")) {
			JsonObject entry = tool.getAsJsonObject();
			String name = entry.get("name").getAsString();
			assertTrue("unique tool " + name, names.add(name));
			assertEquals(name, schemas.get(name), entry.getAsJsonObject("inputSchema"));
			if (!upstream.isSafeTool(name) && !upstream.isReadOnlyTool(name)) {
				String call = "{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"tools/call\",\"params\":{\"name\":\"" + name + "\",\"arguments\":{}}}";
				assertEquals(name, -32003, obj(adapter.handle(call)).getAsJsonObject("error").get("code").getAsInt());
			}
		}
		assertTrue(names.containsAll(java.util.List.of("status", "capabilities", "policy", "account_identity", "quest_run", "quest_status", "quest_stop")));
		assertEquals(schemas.size() - 3, names.size());
		assertTrue("permission denials never reach the dispatcher", calls.isEmpty());
	}

	@Test
	public void questControlsAreRegisteredAndStopIsSafeWithoutActionPermission() {
		QuestLabMcp upstream = mcp();
		QuestLabChatGptMcp adapter = new QuestLabChatGptMcp(gson, upstream, new BensQuestLabConfig() {
			@Override public boolean chatGptMcp() { return true; }
		});
		assertFalse(upstream.isReadOnlyTool("quest_run"));
		assertFalse(upstream.isSafeTool("quest_run"));
		assertTrue(upstream.isReadOnlyTool("quest_status"));
		assertTrue(upstream.isSafeTool("quest_stop"));
		String start = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"name\":\"quest_run\",\"arguments\":{\"quest\":\"Cook's Assistant\"}}}";
		assertEquals(-32003, obj(adapter.handle(start)).getAsJsonObject("error").get("code").getAsInt());
		String stop = "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/call\",\"params\":{\"name\":\"quest_stop\",\"arguments\":{\"id\":\"quest-test\"}}}";
		assertTrue(adapter.handle(stop).contains("/questlab/quest/stop"));
		String status = "{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"tools/call\",\"params\":{\"name\":\"quest_status\",\"arguments\":{}}}";
		assertTrue(adapter.handle(status).contains("/questlab/quest/status"));
	}

	@Test
	public void chatGptEndpointRequiresItsOwnTokenNotTheBridgeToken() throws Exception {
		Path home = Files.createTempDirectory("questlab-chatgpt-home");
		String oldHome = System.getProperty("user.home");
		System.setProperty("user.home", home.toString());
		QuestLabAgentBridge bridge = new QuestLabAgentBridge(gson, stubController(),
				net.runelite.client.plugins.microbot.local.benactionlog.BenActionLog.forScript("questlab-chatgpt-test"));
		try {
			int port = 21000 + (int) (Math.random() * 2000);
			BensQuestLabConfig config = new BensQuestLabConfig() {
				@Override public boolean chatGptMcp() { return true; }
			};
			QuestLabMcp server = new QuestLabMcp(gson, bridge::route);
			bridge.attach(null, server, new QuestLabChatGptMcp(gson, server, config));
			bridge.start(port);
			assertTrue(bridge.isRunning());
			String init = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}";
			String token = Files.readString(QuestLabPaths.chatGptTokenFile(QuestLabPaths.account()), StandardCharsets.UTF_8).trim();
			assertEquals(401, post(port, "/chatgpt/mcp", init, null, null)[0]);
			assertEquals(401, post(port, "/chatgpt/mcp", init, "wrong", null)[0]);
			String bridgeToken = Files.readString(QuestLabPaths.ownTokenFile(), StandardCharsets.UTF_8).trim();
			assertEquals(401, post(port, "/chatgpt/mcp", init, bridgeToken, null)[0]);
			assertEquals(200, post(port, "/chatgpt/mcp", init, token, null)[0]);
			assertTrue(rawPost(port, "/chatgpt/mcp", init, "unused", "https://evil.example").startsWith("HTTP/1.1 403"));
			assertEquals(401, post(port, "/mcp", init, null, null)[0]);
		} finally {
			bridge.stop();
			System.setProperty("user.home", oldHome);
		}
	}

	@Test
	public void actualHttpConnectorKeepsGameWritesDisabledAndRoutesRecordingSafety() throws Exception {
		Path home = Files.createTempDirectory("questlab-guarded-http");
		String oldHome = System.getProperty("user.home");
		System.setProperty("user.home", home.toString());
		QuestLabAgentBridge bridge = new QuestLabAgentBridge(gson, stubController(),
				net.runelite.client.plugins.microbot.local.benactionlog.BenActionLog.forScript("questlab-test"));
		try {
			int port = 24000 + (int) (Math.random() * 2000);
			BensQuestLabConfig config = new BensQuestLabConfig() {
				@Override public boolean chatGptMcp() { return true; }
			};
			QuestLabRecorder recorder = new QuestLabRecorder(gson,
					net.runelite.client.plugins.microbot.local.benactionlog.BenActionLog.forScript("questlab-test"));
			QuestLabApi api = new QuestLabApi(config, recorder, null, null, null, () -> "");
			QuestLabMcp server = new QuestLabMcp(gson, bridge::route);
			bridge.attach(api, server, new QuestLabChatGptMcp(gson, server, config));
			bridge.start(port);
			assertTrue(bridge.isRunning());
			String read = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"name\":\"dialogue_history\"}}";
			String token = Files.readString(QuestLabPaths.chatGptTokenFile(QuestLabPaths.account()), StandardCharsets.UTF_8).trim();
			JsonObject result = obj(String.valueOf(post(port, "/chatgpt/mcp", read, token, null)[1])).getAsJsonObject("result");
			assertTrue(!result.get("isError").getAsBoolean());
			String pause = "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/call\",\"params\":{\"name\":\"record_pause\"}}";
			result = obj(String.valueOf(post(port, "/chatgpt/mcp", pause, token, null)[1])).getAsJsonObject("result");
			assertTrue(result.get("isError").getAsBoolean());
			assertTrue(result.toString().contains("not recording"));
			String walk = "{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"tools/call\",\"params\":{\"name\":\"walk_to\",\"arguments\":{\"x\":3200,\"y\":3200}}}";
			JsonObject denied = obj(String.valueOf(post(port, "/chatgpt/mcp", walk, token, null)[1]));
			assertEquals(-32003, denied.getAsJsonObject("error").get("code").getAsInt());
		} finally {
			bridge.stop();
			System.setProperty("user.home", oldHome);
		}
	}

	/** Real HTTP: token required, foreign Origin refused, /mcp answers, actions refused without the permission. */
	@Test
	public void bridgeServesMcpOverHttpWithAuth() throws Exception {
		Path home = Files.createTempDirectory("questlab-home");
		String oldHome = System.getProperty("user.home");
		System.setProperty("user.home", home.toString());
		QuestLabAgentBridge bridge = new QuestLabAgentBridge(gson, stubController(),
				net.runelite.client.plugins.microbot.local.benactionlog.BenActionLog.forScript("questlab-test"));
		try {
			int port = 18000 + (int) (Math.random() * 2000);
			bridge.attach(null, new QuestLabMcp(gson, bridge::route));
			bridge.start(port);
			assertTrue(bridge.isRunning());
			String token = Files.readString(QuestLabPaths.ownTokenFile(), StandardCharsets.UTF_8).trim();
			String init = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{}}";

			assertEquals(401, post(port, "/mcp", init, null, null)[0]);
			assertTrue(rawPost(port, init, token, "https://evil.example").startsWith("HTTP/1.1 403"));
			assertTrue(rawPost(port, init, token, "http://localhost.evil.example").startsWith("HTTP/1.1 403"));
			Object[] ok = post(port, "/mcp", init, "Bearer " + token, null);
			assertEquals(200, ok[0]);
			assertTrue(String.valueOf(ok[1]).contains("bens-quest-lab"));
			assertEquals(202, post(port, "/mcp", "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}", "Bearer " + token, null)[0]);

			Object[] status = post(port, "/mcp", "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/call\",\"params\":{\"name\":\"status\"}}",
					"Bearer " + token, null);
			assertTrue(String.valueOf(status[1]).contains("stub-status"));
			Object[] run = post(port, "/mcp", "{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"tools/call\",\"params\":{\"name\":\"run_start\","
					+ "\"arguments\":{\"mode\":\"SMART\"}}}", "Bearer " + token, null);
			assertTrue(String.valueOf(run[1]), String.valueOf(run[1]).contains("\"isError\":true"));
		} finally {
			bridge.stop();
			System.setProperty("user.home", oldHome);
		}
	}

	private static String rawPost(int port, String body, String token, String origin) throws Exception {
		return rawPost(port, "/mcp", body, token, origin);
	}

	private static String rawPost(int port, String path, String body, String token, String origin) throws Exception {
		try (java.net.Socket socket = new java.net.Socket("127.0.0.1", port)) {
			byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
			String headers = "POST " + path + " HTTP/1.1\r\nHost: 127.0.0.1:" + port + "\r\nOrigin: " + origin
					+ "\r\nAuthorization: Bearer " + token + "\r\nContent-Type: application/json\r\nContent-Length: "
					+ bytes.length + "\r\nConnection: close\r\n\r\n";
			OutputStream out = socket.getOutputStream();
			out.write(headers.getBytes(StandardCharsets.UTF_8));
			out.write(bytes);
			out.flush();
			return new String(socket.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
		}
	}

	private static Object[] post(int port, String path, String body, String auth, String origin) throws Exception {
		HttpURLConnection c = (HttpURLConnection) new URL("http://127.0.0.1:" + port + path).openConnection();
		c.setRequestMethod("POST");
		c.setDoOutput(true);
		c.setRequestProperty("Content-Type", "application/json");
		if (auth != null) {
			c.setRequestProperty(path.startsWith("/chatgpt/") ? QuestLabRouter.TOKEN_HEADER : "Authorization", auth);
		}
		if (origin != null) {
			c.setRequestProperty("Origin", origin);
		}
		try (OutputStream os = c.getOutputStream()) {
			os.write(body.getBytes(StandardCharsets.UTF_8));
		}
		int code = c.getResponseCode();
		InputStream in = code < 400 ? c.getInputStream() : c.getErrorStream();
		String text = in == null ? "" : new String(in.readAllBytes(), StandardCharsets.UTF_8);
		return new Object[]{code, text};
	}

	private static QuestLabAgentBridge.Controller stubController() {
		return new QuestLabAgentBridge.Controller() {
			public Map<String, Object> status() {
				Map<String, Object> m = new HashMap<>();
				m.put("stub", "stub-status");
				return m;
			}

			public List<Map<String, Object>> events(long since, int limit) {
				return new ArrayList<>();
			}

			public List<Map<String, Object>> sessions() {
				return new ArrayList<>();
			}

			public String sessionFile(String session, String file) {
				return null;
			}

			public String marker(String kind, String note) {
				return "ERROR: not recording";
			}

			public String startRecording(String quest) {
				return "ok";
			}

			public String stopRecording() {
				return "ERROR: not recording";
			}

			public String analyze(String session) {
				return "ERROR: no such session";
			}

			public String startRun(String mode) {
				return "ERROR: 'Bridge may start runs' is off";
			}

			public String stopRun() {
				return "ERROR: no run active";
			}

			public String pauseRun() {
				return "ERROR: no run active";
			}

			public String resumeRun() {
				return "ERROR: no run active";
			}

			public Map<String, Object> wiki(String quest, boolean transcript) {
				return new HashMap<>();
			}

			public List<Map<String, Object>> wikiSearch(String text, int limit) {
				return new ArrayList<>();
			}

			public String wikiFetch(String quest) {
				return "ok";
			}

			public String wikiDownloadAll() {
				return "ok";
			}
		};
	}
}
