package net.runelite.client.plugins.microbot.local.bensquestlab;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * One MCP surface for several accounts. Every tools/call must name its account; there is no default and no switching.
 * The router's own account is served locally; any other account is forwarded only to the local port configured for that
 * label, authenticated with that account's own token, and with the account argument left in place so the receiving
 * client refuses the call unless it really is that account (and its bound character is logged in).
 */
@SuppressWarnings("deprecation")
final class QuestLabRouter {
	static final String TOKEN_HEADER = "X-QuestLab-Token";

	interface Forwarder {
		String post(int port, String token, String body) throws IOException;
	}

	private final Gson gson;
	private final Function<String, String> local;
	private final String self;
	private final Supplier<String> peersConfig;
	private final Function<String, String> tokenFor;
	private final Forwarder forwarder;

	QuestLabRouter(Gson gson, Function<String, String> local, String self, Supplier<String> peersConfig,
			Function<String, String> tokenFor, Forwarder forwarder) {
		this.gson = gson;
		this.local = local;
		this.self = self;
		this.peersConfig = peersConfig;
		this.tokenFor = tokenFor;
		this.forwarder = forwarder;
	}

	/** label -> port; invalid entries and the router's own label are ignored. */
	static Map<String, Integer> parsePeers(String text, String self) {
		Map<String, Integer> out = new LinkedHashMap<>();
		if (text == null) return out;
		for (String part : text.split("[,;\\s]+")) {
			int eq = part.indexOf('=');
			if (eq <= 0) continue;
			String label = QuestLabPaths.normalizeAccount(part.substring(0, eq));
			if (!label.equals(part.substring(0, eq).trim().toLowerCase(java.util.Locale.ROOT)) || label.equals(self)) continue;
			try {
				int port = Integer.parseInt(part.substring(eq + 1).trim());
				if (port >= 1024 && port <= 65535) out.put(label, port);
			} catch (NumberFormatException ignored) {
			}
		}
		return out;
	}

	List<String> accounts() {
		List<String> all = new ArrayList<>();
		all.add(self);
		all.addAll(parsePeers(peersConfig.get(), self).keySet());
		return all;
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
			for (JsonElement r : input.getAsJsonArray()) {
				String reply = one(r);
				if (reply != null) replies.add(new JsonParser().parse(reply));
			}
			return replies.size() == 0 ? null : gson.toJson(replies);
		}
		return one(input);
	}

	private String one(JsonElement input) {
		if (!input.isJsonObject()) return error(null, -32600, "Invalid request");
		JsonObject req = input.getAsJsonObject();
		JsonElement id = req.get("id");
		String method = req.has("method") && req.get("method").isJsonPrimitive() ? req.get("method").getAsString() : "";
		switch (method) {
			case "initialize": {
				String reply = local.apply(gson.toJson(req));
				if (reply == null) return null;
				JsonObject r = new JsonParser().parse(reply).getAsJsonObject();
				JsonObject result = r.getAsJsonObject("result");
				if (result != null) {
					JsonObject info = new JsonObject();
					info.addProperty("name", "bens-quest-lab-router");
					info.addProperty("title", "Quest Lab Router");
					info.addProperty("version", BensQuestLabPlugin.version);
					result.add("serverInfo", info);
					result.addProperty("instructions", "Quest Lab Router controls these accounts: " + String.join(", ", accounts())
							+ ". Every tool call MUST include account; there is no default and the router never switches account "
							+ "on its own. Call account_identity per account before acting. Never infer success from a click; "
							+ "UNCONFIRMED means stop and ask the user.");
				}
				return gson.toJson(r);
			}
			case "tools/list": {
				String reply = local.apply(gson.toJson(req));
				if (reply == null) return null;
				JsonObject r = new JsonParser().parse(reply).getAsJsonObject();
				JsonObject result = r.getAsJsonObject("result");
				if (result != null && result.has("tools")) {
					for (JsonElement t : result.getAsJsonArray("tools")) requireAccount(t.getAsJsonObject());
				}
				return gson.toJson(r);
			}
			case "tools/call":
				return call(req, id);
			default:
				return local.apply(gson.toJson(req));
		}
	}

	private void requireAccount(JsonObject tool) {
		JsonObject schema = tool.has("inputSchema") ? tool.getAsJsonObject("inputSchema") : new JsonObject();
		JsonObject props = schema.has("properties") ? schema.getAsJsonObject("properties") : new JsonObject();
		JsonObject account = new JsonObject();
		account.addProperty("type", "string");
		JsonArray values = new JsonArray();
		for (String a : accounts()) values.add(a);
		account.add("enum", values);
		account.addProperty("description", "Required. Which account to use: " + String.join(", ", accounts()) + ".");
		props.add("account", account);
		schema.add("properties", props);
		JsonArray required = schema.has("required") ? schema.getAsJsonArray("required") : new JsonArray();
		boolean present = false;
		for (JsonElement r : required) present |= "account".equals(r.getAsString());
		if (!present) required.add("account");
		schema.add("required", required);
		tool.add("inputSchema", schema);
		String d = tool.has("description") ? tool.get("description").getAsString() : "";
		tool.addProperty("description", "[account required] " + d);
	}

	private String call(JsonObject req, JsonElement id) {
		JsonObject params = req.has("params") && req.get("params").isJsonObject() ? req.getAsJsonObject("params") : new JsonObject();
		JsonObject args = params.has("arguments") && params.get("arguments").isJsonObject() ? params.getAsJsonObject("arguments") : null;
		JsonElement a = args == null ? null : args.get("account");
		if (a == null || !a.isJsonPrimitive() || !a.getAsJsonPrimitive().isString() || a.getAsString().isBlank()) {
			return error(id, -32602, "account is required on every call (one of: " + String.join(", ", accounts()) + ")");
		}
		String account = a.getAsString().trim().toLowerCase(java.util.Locale.ROOT);
		if (account.equals(self)) return local.apply(gson.toJson(req));
		Integer port = parsePeers(peersConfig.get(), self).get(account);
		if (port == null) {
			return error(id, -32602, "unknown account '" + account + "' (configured: " + String.join(", ", accounts()) + ")");
		}
		String token = tokenFor.apply(account);
		if (token == null || token.isBlank()) {
			return error(id, -32004, "no token for account '" + account + "'; start that client once so it creates its token");
		}
		try {
			String reply = forwarder.post(port, token, gson.toJson(req));
			return reply == null || reply.isBlank() ? null : reply;
		} catch (IOException e) {
			return error(id, -32005, "account '" + account + "' is not reachable on port " + port + ": " + e.getMessage());
		}
	}

	private String error(JsonElement id, int code, String message) {
		JsonObject o = new JsonObject();
		o.addProperty("jsonrpc", "2.0");
		o.add("id", id);
		JsonObject e = new JsonObject();
		e.addProperty("code", code);
		e.addProperty("message", message);
		o.add("error", e);
		return gson.toJson(o);
	}

	// ── production wiring ───────────────────────────────────────────────────

	static String readToken(Path file) {
		try {
			return Files.isRegularFile(file) ? Files.readString(file, StandardCharsets.UTF_8).trim() : null;
		} catch (IOException e) {
			return null;
		}
	}

	/** Loopback-only forwarder to another Quest Lab client's private endpoint. */
	static final Forwarder LOOPBACK = (port, token, body) -> {
		HttpURLConnection c = (HttpURLConnection) new URL("http://127.0.0.1:" + port + "/chatgpt/mcp").openConnection();
		c.setRequestMethod("POST");
		c.setConnectTimeout(3000);
		c.setReadTimeout(35_000);
		c.setDoOutput(true);
		c.setRequestProperty("Content-Type", "application/json");
		c.setRequestProperty(TOKEN_HEADER, token);
		byte[] data = body.getBytes(StandardCharsets.UTF_8);
		try (OutputStream out = c.getOutputStream()) {
			out.write(data);
		}
		int status = c.getResponseCode();
		if (status == 202) return null;
		InputStream in = status >= 400 ? c.getErrorStream() : c.getInputStream();
		String text = in == null ? "" : new String(in.readNBytes(4 * 1024 * 1024), StandardCharsets.UTF_8);
		if (status != 200) throw new IOException("HTTP " + status + " " + text);
		return text;
	};
}
