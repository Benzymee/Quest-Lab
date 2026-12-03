package net.runelite.client.plugins.microbot.local.bensquestlab;

import com.google.gson.Gson;
import com.google.gson.reflect.TypeToken;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import net.runelite.client.plugins.microbot.local.benactionlog.BenActionLog;

/**
 * Local HTTP API so an AI agent (or microbot-cli style tooling) can follow a quest live and
 * steer the recorder. Same security model as Agent Server: bound to 127.0.0.1 only, the
 * {@code X-Agent-Token} header must match, and non-loopback Host headers are refused.
 *
 * <pre>
 * GET  /questlab/help                     endpoint list
 * GET  /questlab/status                   recording, quest, stage, Quest Helper step, run state
 * GET  /questlab/events?since=SEQ&amp;limit=N   timeline events newer than SEQ
 * GET  /questlab/sessions                 recorded sessions
 * GET  /questlab/plan?session=NAME        quest-plan.json of a session (default newest)
 * GET  /questlab/report?session=NAME      report.md of a session
 * POST /questlab/marker   {"kind":"IMPORTANT|MISTAKE|CHECKPOINT|NOTE","note":"..."}
 * POST /questlab/record/start  {"quest":"Cook's Assistant"}   /questlab/record/stop
 * POST /questlab/analyze  {"session":"NAME"}
 * POST /questlab/run/start {"mode":"REPLAY|QUEST_HELPER|SMART"}  (only if "Bridge may start runs")
 * POST /questlab/run/stop   /questlab/run/pause   /questlab/run/resume
 * GET  /questlab/wiki?quest=NAME&amp;transcript=1   cached OSRS Wiki details, quick guide, strategies (+ transcript)
 * GET  /questlab/wiki/search?q=TEXT&amp;limit=N   which quest says/does this (cached transcripts + guides)
 * POST /questlab/wiki/fetch {"quest":"NAME"}   POST /questlab/wiki/download-all
 * </pre>
 */
final class QuestLabAgentBridge {
	interface Controller {
		Map<String, Object> status();

		List<Map<String, Object>> events(long since, int limit);

		List<Map<String, Object>> sessions();

		String sessionFile(String session, String file);

		String marker(String kind, String note);

		String startRecording(String quest);

		String stopRecording();

		String analyze(String session);

		String startRun(String mode);

		String stopRun();

		String pauseRun();

		String resumeRun();

		Map<String, Object> wiki(String quest, boolean transcript);

		List<Map<String, Object>> wikiSearch(String text, int limit);

		String wikiFetch(String quest);

		String wikiDownloadAll();
	}

	private static final String HEADER = "X-Agent-Token";

	private final Gson gson;
	private final Controller controller;
	private final BenActionLog log;
	private HttpServer server;
	private ExecutorService executor;
	private volatile String token;
	private volatile String tokenSource = "";
	private volatile int port;
	private volatile QuestLabApi api;
	private volatile QuestLabMcp mcp;
	private volatile QuestLabChatGptMcp chatGpt;

	QuestLabAgentBridge(Gson gson, Controller controller, BenActionLog log) {
		this.gson = gson;
		this.controller = controller;
		this.log = log;
	}

	boolean isRunning() {
		return server != null;
	}

	int port() {
		return port;
	}

	String tokenSource() {
		return tokenSource;
	}

	synchronized void start(int port) {
		start(port, false);
	}

	private volatile int requestedPort;
	private volatile String lastError = "";

	int requestedPort() {
		return requestedPort;
	}

	String lastError() {
		return lastError;
	}

	/** Binds the preferred port; when it is taken and {@code autoPort} is set, the next free loopback port is used. */
	synchronized void start(int preferred, boolean autoPort) {
		if (server != null) {
			return;
		}
		requestedPort = preferred;
		int port = preferred;
		try {
			token = loadToken();
			chatGptToken = loadOrCreate(QuestLabPaths.chatGptTokenFile(QuestLabPaths.account()));
			HttpServer bound = null;
			IOException failure = null;
			for (int attempt = 0; attempt <= (autoPort ? 60 : 0) && bound == null; attempt++) {
				int candidate = preferred + attempt;
				if (candidate > 65535) {
					break;
				}
				try {
					bound = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), candidate), 16);
					port = candidate;
				} catch (java.net.BindException e) {
					failure = e;
				}
			}
			if (bound == null) {
				throw failure == null ? new IOException("no free port at or above " + preferred) : failure;
			}
			if (port != preferred) {
				log.warn("Agent Bridge port " + preferred + " is in use; using " + port);
			}
			server = bound;
			executor = Executors.newFixedThreadPool(4, r -> {
				Thread t = new Thread(r, "BensQuestLab-Bridge");
				t.setDaemon(true);
				return t;
			});
			server.setExecutor(executor);
			server.createContext("/questlab", this::handle);
			server.createContext("/mcp", this::handleMcp);
			server.createContext("/chatgpt/mcp", this::handleChatGpt);
			server.createContext("/chatgpt/router/mcp", this::handleRouter);
			server.start();
			this.port = port;
			lastError = "";
			writeDiscoveryFile();
			log.info("Agent Bridge listening on http://127.0.0.1:" + port + "/questlab (token: " + tokenSource + ")");
		} catch (IOException | RuntimeException e) {
			lastError = e.getClass().getSimpleName() + ": " + e.getMessage();
			server = null;
			if (executor != null) {
				executor.shutdownNow();
				executor = null;
			}
			log.error("Agent Bridge could not start on port " + port + ": " + e.getMessage());
		}
	}

	synchronized void stop() {
		if (server != null) {
			server.stop(0);
			server = null;
			log.info("Agent Bridge stopped");
		}
		if (executor != null) {
			executor.shutdownNow();
			executor = null;
		}
	}

	/** Extended API (game / Quest Helper / walker / actions) and the MCP server; set by the plugin. */
	void attach(QuestLabApi api, QuestLabMcp mcp) {
		this.api = api;
		this.mcp = mcp;
	}

	void attach(QuestLabApi api, QuestLabMcp mcp, QuestLabChatGptMcp chatGpt) {
		attach(api, mcp);
		this.chatGpt = chatGpt;
	}

	void attachRouter(QuestLabRouter router, java.util.function.BooleanSupplier enabled) {
		this.router = router;
		this.routerEnabled = enabled;
	}

	private volatile QuestLabRouter router;
	private volatile java.util.function.BooleanSupplier routerEnabled = () -> false;
	private volatile String chatGptToken;

	private void handleChatGpt(HttpExchange ex) throws IOException {
		QuestLabChatGptMcp endpoint = chatGpt;
		handlePrivate(ex, "/chatgpt/mcp", endpoint == null ? null : endpoint::handle);
	}

	private void handleRouter(HttpExchange ex) throws IOException {
		QuestLabRouter r = router;
		handlePrivate(ex, "/chatgpt/router/mcp", r == null || !routerEnabled.getAsBoolean() ? null : r::handle);
	}

	/**
	 * Private tunnel endpoints. Loopback only, and authenticated with this account's own token (X-QuestLab-Token), which
	 * the tunnel client adds from a local file; ChatGPT never sees it.
	 */
	private void handlePrivate(HttpExchange ex, String path, java.util.function.Function<String, String> endpoint) throws IOException {
		try {
			String host = ex.getRequestHeaders().getFirst("Host");
			String origin = ex.getRequestHeaders().getFirst("Origin");
			if (!path.equals(ex.getRequestURI().getPath()) || host == null || !isLoopbackHost(host)
					|| origin != null && !isLoopbackOrigin(origin)) {
				send(ex, 403, error("forbidden host or origin"));
				return;
			}
			if (!"POST".equals(ex.getRequestMethod())) {
				ex.getResponseHeaders().set("Allow", "POST");
				ex.sendResponseHeaders(405, -1);
				return;
			}
			if (!constantTimeEquals(chatGptToken, ex.getRequestHeaders().getFirst(QuestLabRouter.TOKEN_HEADER))) {
				send(ex, 401, error("missing or wrong " + QuestLabRouter.TOKEN_HEADER + " header for account '"
						+ QuestLabPaths.account() + "' (token file " + QuestLabPaths.chatGptTokenFile(QuestLabPaths.account()) + ")"));
				return;
			}
			if (endpoint == null) {
				send(ex, 503, error(path.contains("router") ? "Multi-account router is off in Quest Lab settings" : "ChatGPT connector unavailable"));
				return;
			}
			byte[] data;
			try (InputStream in = ex.getRequestBody()) {
				data = in.readNBytes(1024 * 1024 + 1);
			}
			if (data.length > 1024 * 1024) {
				send(ex, 413, error("request too large"));
				return;
			}
			String response = endpoint.apply(new String(data, StandardCharsets.UTF_8));
			if (response == null) {
				ex.sendResponseHeaders(202, -1);
			} else {
				send(ex, 200, response);
			}
		} catch (RuntimeException e) {
			send(ex, 500, error("ChatGPT connector error"));
		} finally {
			ex.close();
		}
	}

	private boolean authorized(HttpExchange ex) throws IOException {
		String host = ex.getRequestHeaders().getFirst("Host");
		if (host != null && !isLoopbackHost(host)) {
			send(ex, 403, error("forbidden host"));
			return false;
		}
		String origin = ex.getRequestHeaders().getFirst("Origin");
		if (origin != null && !origin.isEmpty() && !isLoopbackOrigin(origin)) {
			// Browsers on other sites must never reach the bridge (DNS rebinding / CSRF).
			send(ex, 403, error("forbidden origin"));
			return false;
		}
		String supplied = ex.getRequestHeaders().getFirst(HEADER);
		if (supplied == null) {
			String auth = ex.getRequestHeaders().getFirst("Authorization");
			if (auth != null && auth.regionMatches(true, 0, "Bearer ", 0, 7)) {
				supplied = auth.substring(7).trim();
			}
		}
		if (!constantTimeEquals(token, supplied) && supplied != null) {
			// Agent Server may have written a new token since the bridge started.
			try {
				token = loadToken();
			} catch (IOException ignored) {
			}
		}
		if (!constantTimeEquals(token, supplied)) {
			send(ex, 401, error("missing or wrong " + HEADER + " (or Authorization: Bearer) header (" + tokenSource + ")"));
			return false;
		}
		return true;
	}

	private void handle(HttpExchange ex) throws IOException {
		try {
			if (!authorized(ex)) {
				return;
			}
			String path = ex.getRequestURI().getPath().replaceAll("/+$", "");
			String method = ex.getRequestMethod().toUpperCase(Locale.ROOT);
			Map<String, String> query = query(ex.getRequestURI());
			Map<String, Object> body = "POST".equals(method) ? body(ex) : new HashMap<>();
			Object result = route(method, path, query, body);
			if (result == QuestLabApi.NOT_FOUND) {
				send(ex, 404, error("unknown endpoint " + method + " " + path + " (see /questlab/help)"));
				return;
			}
			send(ex, 200, gson.toJson(result));
		} catch (RuntimeException e) {
			send(ex, 500, error(e.getClass().getSimpleName() + ": " + e.getMessage()));
		} finally {
			ex.close();
		}
	}

	/** MCP Streamable HTTP endpoint: POST JSON-RPC, JSON responses, no server-initiated stream. */
	private void handleMcp(HttpExchange ex) throws IOException {
		try {
			if (!authorized(ex)) {
				return;
			}
			String method = ex.getRequestMethod().toUpperCase(Locale.ROOT);
			if ("DELETE".equals(method)) {
				ex.sendResponseHeaders(200, -1);
				return;
			}
			if (!"POST".equals(method)) {
				ex.getResponseHeaders().set("Allow", "POST, DELETE");
				ex.sendResponseHeaders(405, -1);
				return;
			}
			QuestLabMcp server = mcp;
			if (server == null) {
				send(ex, 503, error("MCP not ready"));
				return;
			}
			String request;
			try (InputStream in = ex.getRequestBody()) {
				request = new String(in.readNBytes(1024 * 1024), StandardCharsets.UTF_8);
			}
			String response = server.handle(request);
			if (response == null) {
				ex.sendResponseHeaders(202, -1);
				return;
			}
			send(ex, 200, response);
		} catch (RuntimeException e) {
			send(ex, 500, error(e.getClass().getSimpleName() + ": " + e.getMessage()));
		} finally {
			ex.close();
		}
	}

	/** Every bridge route; shared by HTTP and MCP. Arguments may come from the query string or the JSON body. */
	Object route(String method, String path, Map<String, String> query, Map<String, Object> body) {
		Map<String, String> q = query == null ? new HashMap<>() : query;
		Map<String, Object> b = body == null ? new HashMap<>() : body;
		switch (method + " " + path) {
			case "GET /questlab":
			case "GET /questlab/help":
				return help();
			case "GET /questlab/status":
				return controller.status();
			case "GET /questlab/sessions":
				return controller.sessions();
			case "GET /questlab/plan":
				return text(controller.sessionFile(p(q, b, "session", ""), QuestLabPaths.PLAN));
			case "GET /questlab/report":
				return text(controller.sessionFile(p(q, b, "session", ""), QuestLabPaths.REPORT));
			case "GET /questlab/wiki": {
				String tr = p(q, b, "transcript", "");
				return controller.wiki(p(q, b, "quest", ""), "1".equals(tr) || "true".equalsIgnoreCase(tr));
			}
			case "GET /questlab/wiki/search":
				return controller.wikiSearch(p(q, b, "q", ""), (int) Math.max(1, Math.min(200, parseLong(p(q, b, "limit", ""), 25L))));
			case "POST /questlab/wiki/fetch":
				return ok(controller.wikiFetch(p(q, b, "quest", "")));
			case "POST /questlab/wiki/download-all":
				return ok(controller.wikiDownloadAll());
			case "POST /questlab/marker":
				return ok(controller.marker(p(q, b, "kind", "NOTE"), p(q, b, "note", "")));
			case "POST /questlab/record/start":
				return ok(controller.startRecording(p(q, b, "quest", "")));
			case "POST /questlab/record/stop":
				return ok(controller.stopRecording());
			case "POST /questlab/analyze":
				return ok(controller.analyze(p(q, b, "session", "")));
			case "POST /questlab/run/start":
				return ok(controller.startRun(p(q, b, "mode", "SMART")));
			case "POST /questlab/run/stop":
				return ok(controller.stopRun());
			case "POST /questlab/run/pause":
				return ok(controller.pauseRun());
			case "POST /questlab/run/resume":
				return ok(controller.resumeRun());
			default:
				QuestLabApi a = api;
				if (a != null) {
					return a.handle(method, path, q, b);
				}
				if ("GET /questlab/events".equals(method + " " + path)) {
					return controller.events(parseLong(q.get("since"), 0L), (int) Math.max(1, Math.min(500, parseLong(q.get("limit"), 100L))));
				}
				return QuestLabApi.NOT_FOUND;
		}
	}

	private static String p(Map<String, String> q, Map<String, Object> b, String key, String fallback) {
		Object v = b.get(key);
		if (v == null) {
			v = q.get(key);
		}
		if (v == null) {
			return fallback;
		}
		if (v instanceof Double && ((Double) v) == Math.rint((Double) v)) {
			return String.valueOf(((Double) v).longValue());
		}
		return String.valueOf(v);
	}

	private Map<String, Object> help() {
		Map<String, Object> m = new LinkedHashMap<>();
		m.put("plugin", "Bens Quest Lab " + BensQuestLabPlugin.version);
		m.put("auth", "send header " + HEADER + " or Authorization: Bearer (" + tokenSource + ")");
		m.put("mcp", "POST http://127.0.0.1:" + port + "/mcp (Model Context Protocol, Streamable HTTP, same token)"
				+ (mcp == null ? "" : " \u2014 " + mcp.toolCount() + " tools"));
		m.put("chatGpt", "Opt-in private tunnel MCP: POST http://127.0.0.1:" + port
				+ "/chatgpt/mcp (read-only by default; no bridge token; keep localhost private)");
		m.put("observe", List.of("GET /questlab/observe?radius=10", "GET /questlab/status",
				"GET /questlab/events?since=SEQ&limit=N&wait=MS (long-poll)"));
		m.put("game", List.of("GET /questlab/game/state", "/game/inventory", "/game/equipment", "/game/skills",
				"/game/npcs?radius=&name=", "/game/objects?radius=&name=", "/game/ground-items?radius=", "/game/dialogue",
				"/game/varbit?id=", "/game/varp?id="));
		m.put("questHelper", List.of("GET /questlab/qh/quests?filter=", "GET /questlab/qh/current",
				"POST /questlab/qh/select {quest}", "POST /questlab/qh/autopilot {on}"));
		m.put("walker", List.of("GET /questlab/walk/path?x=&y=&plane=", "GET /questlab/walk/status",
				"POST /questlab/walk/to {x,y,plane,distance}", "POST /questlab/walk/qh-step", "POST /questlab/walk/quest-start {quest}",
				"POST /questlab/walk/stop"));
		m.put("actions (jobs)", List.of("POST /questlab/act/npc {id|name,option,hint,x,y,plane}", "/act/object {id|name,option,hint,x,y,plane}",
				"/act/item {id,option,hint}", "/act/use {itemId,npcId|objectId|targetItemId}", "/act/pickup {id}", "/act/dig {x,y,plane}",
				"/act/widget {id}", "/act/dialogue/continue", "/act/dialogue/choose {text|index}", "/act/qh-step", "/act/cancel",
				"GET /questlab/job?id=", "GET /questlab/jobs"));
		m.put("recording", List.of("POST /questlab/record/start {quest}", "/record/stop", "/marker {kind,note}",
				"GET /questlab/sessions", "/plan?session=", "/report?session=", "POST /questlab/analyze {session}"));
		m.put("runs", List.of("POST /questlab/run/start {mode: REPLAY|QH_GUIDED|SMART|QUEST_HELPER}", "/run/stop", "/run/pause", "/run/resume"));
		m.put("wiki", List.of("GET /questlab/wiki?quest=&transcript=1", "GET /questlab/wiki/search?q=", "POST /questlab/wiki/fetch {quest}",
				"POST /questlab/wiki/download-all"));
		m.put("permission", "walk/act/qh-select/autopilot/run need 'Bridge/MCP may act in game'; everything else is read-only or recording control");
		return m;
	}
	private static Map<String, Object> ok(String message) {
		Map<String, Object> m = new LinkedHashMap<>();
		boolean failed = message != null && message.startsWith("ERROR");
		m.put("success", !failed);
		m.put("message", message == null ? "" : message);
		return m;
	}

	private static Map<String, Object> text(String content) {
		Map<String, Object> m = new LinkedHashMap<>();
		m.put("found", content != null);
		m.put("content", content == null ? "" : content);
		return m;
	}

	private String error(String message) {
		Map<String, Object> m = new LinkedHashMap<>();
		m.put("success", false);
		m.put("error", message);
		return gson.toJson(m);
	}

	private void send(HttpExchange ex, int code, String json) throws IOException {
		byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
		ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
		ex.sendResponseHeaders(code, bytes.length);
		try (OutputStream os = ex.getResponseBody()) {
			os.write(bytes);
		}
	}

	private Map<String, Object> body(HttpExchange ex) throws IOException {
		try (InputStream in = ex.getRequestBody()) {
			byte[] data = in.readNBytes(64 * 1024);
			String s = new String(data, StandardCharsets.UTF_8).trim();
			if (s.isEmpty()) {
				return new HashMap<>();
			}
			Map<String, Object> m = gson.fromJson(s, new TypeToken<Map<String, Object>>() {
			}.getType());
			return m == null ? new HashMap<>() : m;
		} catch (RuntimeException e) {
			return new HashMap<>();
		}
	}

	private static Map<String, String> query(URI uri) {
		Map<String, String> out = new HashMap<>();
		String q = uri.getRawQuery();
		if (q == null) {
			return out;
		}
		for (String pair : q.split("&")) {
			int i = pair.indexOf('=');
			if (i > 0) {
				out.put(decode(pair.substring(0, i)), decode(pair.substring(i + 1)));
			}
		}
		return out;
	}

	private static String decode(String s) {
		try {
			return java.net.URLDecoder.decode(s, StandardCharsets.UTF_8);
		} catch (RuntimeException e) {
			return s;
		}
	}

	private static long parseLong(String s, long fallback) {
		try {
			return s == null ? fallback : Long.parseLong(s.trim());
		} catch (NumberFormatException e) {
			return fallback;
		}
	}

	private static String str(Object o, String fallback) {
		return o == null ? fallback : String.valueOf(o);
	}

	private static boolean isLoopbackHost(String host) {
		String h = host.toLowerCase(Locale.ROOT);
		int colon = h.lastIndexOf(':');
		if (colon > 0 && h.indexOf(']') < colon) {
			h = h.substring(0, colon);
		}
		return h.equals("127.0.0.1") || h.equals("localhost") || h.equals("[::1]") || h.equals("::1");
	}

	private static boolean isLoopbackOrigin(String origin) {
		try {
			URI uri = URI.create(origin);
			String host = uri.getHost();
			return "http".equalsIgnoreCase(uri.getScheme()) && uri.getUserInfo() == null
					&& host != null && (host.equalsIgnoreCase("localhost") || host.equals("127.0.0.1")
					|| host.equals("[::1]") || host.equals("::1"))
					&& (uri.getPath() == null || uri.getPath().isEmpty()) && uri.getQuery() == null && uri.getFragment() == null;
		} catch (IllegalArgumentException e) {
			return false;
		}
	}

	private static boolean constantTimeEquals(String expected, String supplied) {
		if (expected == null || expected.isEmpty() || supplied == null) {
			return false;
		}
		return MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8), supplied.trim().getBytes(StandardCharsets.UTF_8));
	}

	/** Reads a token file, creating it with a fresh random token when missing. */
	static String loadOrCreate(Path file) throws IOException {
		if (Files.isRegularFile(file)) {
			String t = Files.readString(file, StandardCharsets.UTF_8).trim();
			if (!t.isEmpty()) return t;
		}
		byte[] raw = new byte[32];
		new SecureRandom().nextBytes(raw);
		String t = Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
		Files.createDirectories(file.getParent());
		Files.writeString(file, t, StandardCharsets.UTF_8);
		return t;
	}

	/**
	 * The main account shares Agent Server's token when it exists (one secret for both APIs); any other account always uses
	 * its own token so one account's credentials never authorize another account's client.
	 */
	private String loadToken() throws IOException {
		Path agent = QuestLabPaths.agentServerTokenFile();
		if (QuestLabPaths.MAIN.equals(QuestLabPaths.account()) && Files.isRegularFile(agent)) {
			String t = Files.readString(agent, StandardCharsets.UTF_8).trim();
			if (!t.isEmpty()) {
				tokenSource = "Agent Server token, .runelite/.agent-token";
				return t;
			}
		}
		Path own = QuestLabPaths.ownTokenFile();
		if (Files.isRegularFile(own)) {
			String t = Files.readString(own, StandardCharsets.UTF_8).trim();
			if (!t.isEmpty()) {
				tokenSource = "Quest Lab token, .runelite/bens-quest-lab/.bridge-token";
				return t;
			}
		}
		byte[] raw = new byte[24];
		new SecureRandom().nextBytes(raw);
		String t = Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
		Files.createDirectories(own.getParent());
		Files.writeString(own, t, StandardCharsets.UTF_8);
		tokenSource = "Quest Lab token, .runelite/bens-quest-lab/.bridge-token";
		return t;
	}

	/** bridge.json tells agents where to connect (never contains the token itself). */
	private void writeDiscoveryFile() {
		try {
			Map<String, Object> m = new LinkedHashMap<>();
			m.put("url", "http://127.0.0.1:" + port + "/questlab");
			m.put("mcp", "http://127.0.0.1:" + port + "/mcp");
			m.put("header", HEADER);
			m.put("tokenFrom", tokenSource);
			m.put("account", QuestLabPaths.account());
			m.put("chatgpt", "http://127.0.0.1:" + port + "/chatgpt/mcp");
			m.put("router", "http://127.0.0.1:" + port + "/chatgpt/router/mcp");
			m.put("chatgptHeader", QuestLabRouter.TOKEN_HEADER);
			m.put("chatgptTokenFile", QuestLabPaths.chatGptTokenFile(QuestLabPaths.account()).toString());
			m.put("plugin", BensQuestLabPlugin.version);
			Files.createDirectories(QuestLabPaths.root());
			Files.writeString(QuestLabPaths.root().resolve("bridge.json"), gson.toJson(m), StandardCharsets.UTF_8);
		} catch (IOException | RuntimeException ignored) {
		}
	}
}
