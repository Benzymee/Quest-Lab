package net.runelite.client.plugins.microbot.local.bensquestlab;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/** A deliberately narrow MCP surface for a private ChatGPT tunnel. Never forwards the bridge token. */
final class QuestLabChatGptMcp {
	private static final Set<String> CHATGPT_EXCLUDED_TOOLS = Set.of("widget_tree", "ui_find", "interaction_menu_inspect");
	private final Gson gson;
	private final QuestLabMcp upstream;
	private final BensQuestLabConfig config;

	QuestLabChatGptMcp(Gson gson, QuestLabMcp upstream, BensQuestLabConfig config) {
		this.gson = gson;
		this.upstream = upstream;
		this.config = config;
	}

	String handle(String json) {
		JsonElement input;
		try {
			input = new JsonParser().parse(json);
		} catch (RuntimeException e) {
			return error(null, -32700, "Parse error");
		}
		if (input.isJsonArray()) {
			JsonArray replies = new JsonArray();
			for (JsonElement request : input.getAsJsonArray()) {
				String response = one(request);
				if (response != null) {
					replies.add(new JsonParser().parse(response));
				}
			}
			return replies.size() == 0 ? null : gson.toJson(replies);
		}
		return one(input);
	}

	private String one(JsonElement input) {
		if (!input.isJsonObject()) {
			return error(null, -32600, "Invalid request");
		}
		JsonObject request = input.getAsJsonObject();
		JsonElement id = request.get("id");
		String method = request.has("method") && request.get("method").isJsonPrimitive()
				? request.get("method").getAsString() : "";
		if (!config.chatGptMcp()) {
			return error(id, -32000, "ChatGPT connector disabled in Quest Lab settings");
		}
		if (method.equals("tools/call")) {
			JsonObject params = request.has("params") && request.get("params").isJsonObject()
					? request.getAsJsonObject("params") : new JsonObject();
			String name = params.has("name") && params.get("name").isJsonPrimitive()
					? params.get("name").getAsString() : "";
			if (!upstream.hasTool(name)) {
				return error(id, -32602, "Unknown Quest Lab tool: " + name);
			}
			if (CHATGPT_EXCLUDED_TOOLS.contains(name)) {
				return error(id, -32602, "Tool is not exposed on the private ChatGPT connector because it may contain sensitive interface text");
			}
		if (requiresActionPermission(name) && !actionsEnabled()) {
			return error(id, -32003, "Action permission required. Enable both 'ChatGPT may request actions' and "
					+ "'Bridge/MCP may act in game' in Quest Lab Connections, then refresh the MCP tool list.");
			}
		}
		if (!(method.equals("initialize") || method.equals("ping") || method.equals("tools/list")
				|| method.equals("tools/call") || method.equals("resources/list") || method.equals("resources/read")
				|| method.equals("resources/templates/list") || method.equals("prompts/list") || method.equals("prompts/get")
				|| method.equals("notifications/initialized"))) {
			return error(id, -32601, "Method not available");
		}
		String response = upstream.handle(gson.toJson(request));
		if (response == null || !method.equals("tools/list")) {
			return response;
		}
		JsonObject reply = new JsonParser().parse(response).getAsJsonObject();
		JsonObject result = reply.getAsJsonObject("result");
		if (result != null && result.has("tools")) {
			JsonArray visibleTools = new JsonArray();
			for (JsonElement tool : result.getAsJsonArray("tools")) {
				JsonObject entry = tool.getAsJsonObject();
				String name = entry.get("name").getAsString();
				if (CHATGPT_EXCLUDED_TOOLS.contains(name)) {
					continue;
				}
				if (requiresActionPermission(name) && !actionsEnabled()) {
					String description = entry.has("description") ? entry.get("description").getAsString() : "";
					entry.addProperty("description", description + " [DISABLED: requires both ChatGPT action permission "
							+ "and Bridge/MCP action permission in Quest Lab Connections.] ");
				}
				visibleTools.add(entry);
			}
			result.add("tools", visibleTools);
		}
		return gson.toJson(reply);
	}

	private boolean actionsEnabled() {
		return config.chatGptMayAct() && config.allowBridgeAutomation();
	}

	private boolean requiresActionPermission(String name) {
		// The catalogue, not the model-provided name or a path prefix, is the authority.
		return upstream.hasTool(name) && !upstream.isSafeTool(name) && !upstream.isReadOnlyTool(name);
	}

	private String error(JsonElement id, int code, String message) {
		Map<String, Object> response = new LinkedHashMap<>();
		response.put("jsonrpc", "2.0");
		response.put("id", id);
		response.put("error", Map.of("code", code, "message", message));
		return gson.toJson(response);
	}
}
