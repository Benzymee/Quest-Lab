package net.runelite.client.plugins.microbot.local.bensquestlab;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.TreeSet;

/** Generates docs/MCP_TOOL_REFERENCE.md from the real tool catalogue (run manually; not a JUnit test). */
@SuppressWarnings("deprecation")
public final class QuestLabToolReferenceDump {
	private static final Set<String> NEW = new TreeSet<>(java.util.Arrays.asList("qh_select", "qh_autopilot", "autopilot_status", "quest_queue_start",
			"quest_queue_status", "quest_queue_pause", "quest_queue_resume", "quest_queue_stop", "quest_queue_add", "quest_queue_remove",
			"quest_queue_reorder", "quest_queue_skip", "quest_queue_retry", "quest_queue_history", "quest_suggest", "quest_prepare",
			"quest_supervisor_status", "quest_supervisor_pause", "quest_supervisor_resume", "quest_supervisor_recover", "quest_supervisor_blockers",
			"quest_supervisor_take_control", "quest_supervisor_release_control", "quest_supervisor_wait", "quest_execution_history",
			"quest_optimization_report", "knowledge_search", "server_health", "server_diagnostics", "server_connections", "client_registry",
			"client_identity", "client_binding_status", "tunnel_status", "integration_status", "server_capabilities"));

	public static void main(String[] args) throws Exception {
		Gson gson = new Gson();
		QuestLabMcp mcp = new QuestLabMcp(gson, (m, p, q, b) -> new java.util.LinkedHashMap<>());
		JsonObject list = new JsonParser().parse(mcp.handle("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}")).getAsJsonObject().getAsJsonObject("result");
		JsonArray tools = list.getAsJsonArray("tools");
		StringBuilder sb = new StringBuilder();
		sb.append("# Quest Lab MCP tool reference (").append(BensQuestLabPlugin.version).append(")\n\n");
		sb.append("Generated from the live tool catalogue (").append(tools.size()).append(" tools). Every tool also accepts an optional `account` argument; a call naming a different account is refused with `ACCOUNT_MISMATCH`.\n\n");
		sb.append("Access classes: **read** tools change nothing; **safe** tools only reduce activity or control recording (usable without action permission); **act** tools need both *Bridge/MCP may act in game* and, over the ChatGPT tunnel, *ChatGPT may request actions*.\n\n");
		sb.append("No tool returns or accepts a credential. Structured failures use `{success:false, code, message}`; common codes: `DRIVER_BUSY`, `ACCOUNT_MISMATCH`, `PERMISSION_DENIED`, `EMERGENCY_STOP`, `INVALID_ARGUMENT`, `QUEUE_BUSY`, `NOT_FOUND`.\n\n");
		sb.append("## Added or changed in 1.13.0\n\n");
		table(sb, tools, true);
		sb.append("\n## All other tools\n\n");
		table(sb, tools, false);
		Path out = Path.of(args[0]);
		Files.createDirectories(out.getParent());
		Files.writeString(out, sb.toString(), StandardCharsets.UTF_8);
		System.out.println("wrote " + out + " (" + tools.size() + " tools)");
	}

	private static void table(StringBuilder sb, JsonArray tools, boolean added) {
		sb.append("| Tool | Access | What it does | Arguments |\n|---|---|---|---|\n");
		for (JsonElement e : tools) {
			JsonObject t = e.getAsJsonObject();
			String name = t.get("name").getAsString();
			if (NEW.contains(name) != added) continue;
			JsonObject ann = t.getAsJsonObject("annotations");
			boolean ro = ann.get("readOnlyHint").getAsBoolean();
			boolean safe = ann.has("destructiveHint");
			String access = ro ? "read" : safe ? "safe" : "act";
			JsonObject schema = t.getAsJsonObject("inputSchema");
			JsonObject props = schema.getAsJsonObject("properties");
			Set<String> required = new TreeSet<>();
			if (schema.has("required")) for (JsonElement r : schema.getAsJsonArray("required")) required.add(r.getAsString());
			StringBuilder a = new StringBuilder();
			for (String k : props.keySet()) {
				if (k.equals("account")) continue;
				JsonObject p = props.getAsJsonObject(k);
				if (a.length() > 0) a.append("<br>");
				a.append('`').append(k).append(required.contains(k) ? "*" : "").append("` (").append(p.get("type").getAsString()).append(')');
			}
			String desc = t.get("description").getAsString().replace("|", "\\|").replace("\n", " ");
			sb.append("| `").append(name).append("` | ").append(access).append(" | ").append(desc).append(" | ").append(a.length() == 0 ? "-" : a).append(" |\n");
		}
	}
}
