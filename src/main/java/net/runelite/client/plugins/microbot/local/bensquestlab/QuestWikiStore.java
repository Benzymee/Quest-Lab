package net.runelite.client.plugins.microbot.local.bensquestlab;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import net.runelite.client.plugins.microbot.local.benactionlog.BenActionLog;
import net.runelite.client.plugins.microbot.questhelper.questinfo.QuestHelperQuest;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * Local cache of OSRS Wiki quest pages, quick guides and transcripts.
 *
 * <p>Network use is read-only and polite: the MediaWiki API with up to 50 pages per request,
 * one request at a time with a pause between, a descriptive User-Agent, and only page titles
 * are sent. Raw wikitext is kept so a newer parser re-parses without downloading again.
 *
 * <p>Layout: {@code .runelite/bens-quest-lab/wiki/<quest-slug>/page.wiki, quick-guide.wiki,
 * transcript.wiki, info.json}, plus {@code wiki/index.json}.
 */
final class QuestWikiStore {
	private static final String API = "https://oldschool.runescape.wiki/api.php";
	private static final String DEFAULT_RAG = "https://osrs-wiki.benzymeshcwge.site";
	private static final String USER_AGENT = "BensQuestLab/" + BensQuestLabPlugin.version
			+ " (RuneLite plugin; local quest guide cache)";
	private static final int BATCH = 45;
	private static final long PAUSE_MS = 1500L;
	private static final String PAGE = "page.wiki";
	private static final String GUIDE = "quick-guide.wiki";
	private static final String TRANSCRIPT = "transcript.wiki";
	private static final String INFO = "info.json";

	private final OkHttpClient http;
	private final Gson gson;
	private final BenActionLog log;
	private final Map<String, QuestWikiInfo> memory = new ConcurrentHashMap<>();
	private final Set<String> missing = ConcurrentHashMap.newKeySet();
	private final Set<String> inFlight = ConcurrentHashMap.newKeySet();
	private final Map<String, Long> lastAttempt = new ConcurrentHashMap<>();
	private final AtomicBoolean bulkRunning = new AtomicBoolean();
	private final ExecutorService io = Executors.newSingleThreadExecutor(r -> {
		Thread t = new Thread(r, "BensQuestLab-Wiki");
		t.setDaemon(true);
		return t;
	});
	private volatile String bulkProgress = "";
	private volatile boolean allLoaded;
	volatile int maxAgeDays = 30;
	volatile boolean onlineRagEnabled = true;
	volatile String onlineRagBaseUrl = DEFAULT_RAG;

	QuestWikiStore(OkHttpClient http, Gson gson, BenActionLog log) {
		this.http = http;
		this.gson = gson;
		this.log = log;
	}

	static Path root() {
		return QuestLabPaths.base().resolve("wiki");
	}

	void shutdown() {
		io.shutdownNow();
	}

	boolean isBulkRunning() {
		return bulkRunning.get();
	}

	String bulkProgress() {
		return bulkProgress;
	}

	// ── reads ───────────────────────────────────────────────────────────────

	/** Cached info or null; never touches the network. Re-parses raw pages after a parser upgrade. */
	QuestWikiInfo cached(String quest) {
		if (quest == null || quest.isBlank()) {
			return null;
		}
		String key = QuestLabPaths.slug(quest);
		QuestWikiInfo info = memory.get(key);
		if (info != null) {
			return info;
		}
		Path dir = root().resolve(key);
		Path infoFile = dir.resolve(INFO);
		if (!Files.isRegularFile(infoFile)) {
			return null;
		}
		try {
			info = gson.fromJson(Files.readString(infoFile, StandardCharsets.UTF_8), QuestWikiInfo.class);
			if (info != null && info.parserVersion < QuestWikiParser.VERSION) {
				info = reparse(dir, info);
			}
			if (info != null) {
				memory.put(key, info);
			}
			return info;
		} catch (IOException | RuntimeException e) {
			return null;
		}
	}

	boolean isStale(QuestWikiInfo info) {
		return info == null || System.currentTimeMillis() - info.fetchedAt > Math.max(1, maxAgeDays) * 86_400_000L;
	}

	boolean isMissing(String quest) {
		return quest != null && missing.contains(QuestLabPaths.slug(quest));
	}

	/** Cached info, fetching in the background when absent/stale (the result appears on a later call). */
	QuestWikiInfo getOrFetch(String quest) {
		QuestWikiInfo info = cached(quest);
		if ((info == null || isStale(info)) && quest != null && !isMissing(quest)) {
			fetchAsync(quest, null);
		}
		return info;
	}

	/** Blocking fetch for worker threads (analysis); returns cached info on any failure. */
	QuestWikiInfo fetchNow(String quest) {
		QuestWikiInfo info = cached(quest);
		if (info != null && !isStale(info)) {
			return info;
		}
		try {
			Map<String, QuestWikiInfo> got = download(List.of(quest));
			QuestWikiInfo fresh = got.get(QuestLabPaths.slug(quest));
			return fresh != null ? fresh : info;
		} catch (IOException | RuntimeException e) {
			log.warn("Wiki: could not fetch " + quest + ": " + e.getMessage());
			return info;
		}
	}

	void fetchAsync(String quest, Consumer<QuestWikiInfo> done) {
		String key = QuestLabPaths.slug(quest);
		long now = System.currentTimeMillis();
		Long last = lastAttempt.get(key);
		if (done == null && last != null && now - last < 120_000L) {
			return; // automatic refetches back off for 2 minutes (offline, wiki down)
		}
		if (!inFlight.add(key)) {
			return;
		}
		lastAttempt.put(key, now);
		io.execute(() -> {
			try {
				Map<String, QuestWikiInfo> got = download(List.of(quest));
				QuestWikiInfo info = got.get(key);
				if (info == null) {
					missing.add(key);
					log.warn("Wiki: no quest page found for " + quest);
				} else {
					log.info("Wiki: cached " + quest + " (guide " + info.guide.size() + " steps, transcript "
							+ info.transcript.size() + " lines, " + info.chatOptions.size() + " chat options)");
				}
				if (done != null) {
					done.accept(info);
				}
			} catch (IOException | RuntimeException e) {
				log.warn("Wiki: could not fetch " + quest + ": " + e.getMessage());
			} finally {
				inFlight.remove(key);
			}
		});
	}

	/**
	 * Downloads every quest (Quest Helper's list plus every page in Category:Quest transcript),
	 * skipping fresh cached ones unless {@code force}.
	 */
	void downloadAllAsync(boolean force, Consumer<String> finished) {
		if (!bulkRunning.compareAndSet(false, true)) {
			log.info("Wiki: a full download is already running (" + bulkProgress + ")");
			return;
		}
		io.execute(() -> {
			String result;
			try {
				Set<String> quests = new LinkedHashSet<>();
				for (QuestHelperQuest q : QuestHelperQuest.values()) {
					try {
						if (!q.isDeveloperQuest()) {
							quests.add(q.getName());
						}
					} catch (RuntimeException ignored) {
					}
				}
				for (String t : categoryMembers("Category:Quest transcript")) {
					if (t.startsWith("Transcript:")) {
						quests.add(t.substring("Transcript:".length()));
					}
				}
				List<String> todo = new ArrayList<>();
				for (String q : quests) {
					QuestWikiInfo c = cached(q);
					if (force || c == null || isStale(c)) {
						todo.add(q);
					}
				}
				int ok = 0;
				int batches = (todo.size() + 14) / 15;
				for (int i = 0; i < todo.size(); i += 15) {
					List<String> chunk = todo.subList(i, Math.min(todo.size(), i + 15));
					bulkProgress = "batch " + (i / 15 + 1) + "/" + batches + " (" + ok + " quests saved)";
					ok += download(chunk).size();
					Thread.sleep(PAUSE_MS);
				}
				allLoaded = false;
				result = "Wiki: downloaded " + ok + " of " + todo.size() + " quests (" + (quests.size() - todo.size())
						+ " already fresh). Cache: " + root();
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				result = "Wiki: download interrupted";
			} catch (IOException | RuntimeException e) {
				result = "Wiki: download failed: " + e.getMessage();
			} finally {
				bulkRunning.set(false);
				bulkProgress = "";
			}
			log.info(result);
			if (finished != null) {
				finished.accept(result);
			}
		});
	}

	/** Quests with cached wiki data. */
	List<QuestWikiInfo> all() {
		if (!allLoaded) {
			if (Files.isDirectory(root())) {
				try (java.util.stream.Stream<Path> s = Files.list(root())) {
					s.filter(Files::isDirectory).forEach(d -> cachedBySlug(d.getFileName().toString()));
				} catch (IOException ignored) {
				}
			}
			allLoaded = true;
		}
		return new ArrayList<>(memory.values());
	}

	int cachedCount() {
		if (!Files.isDirectory(root())) {
			return 0;
		}
		try (java.util.stream.Stream<Path> s = Files.list(root())) {
			return (int) s.filter(d -> Files.isRegularFile(d.resolve(INFO))).count();
		} catch (IOException e) {
			return 0;
		}
	}

	/** Online-only search; local cache is deliberately not used as a search source. */
	List<Map<String, Object>> search(String text, int limit) {
		String want = QuestVarIndex.norm(text);
		if (want.length() < 3) {
			return new ArrayList<>();
		}
		return onlineSearch(text, limit);
	}

	/** Read-only search against the project's hosted OSRS Wiki worker. */
	private List<Map<String, Object>> onlineSearch(String text, int limit) {
		List<Map<String, Object>> out = new ArrayList<>();
		if (text == null || text.isBlank() || limit <= 0) return out;
		String base = onlineRagBaseUrl == null || onlineRagBaseUrl.isBlank() ? DEFAULT_RAG : onlineRagBaseUrl.trim();
		while (base.endsWith("/")) base = base.substring(0, base.length() - 1);
		String url = base + "/v1/search?q=" + URLEncoder.encode(text, StandardCharsets.UTF_8)
				+ "&limit=" + Math.min(50, limit);
		Request req = new Request.Builder().url(url).header("User-Agent", USER_AGENT).build();
		try (Response res = http.newCall(req).execute()) {
			ResponseBody body = res.body();
			if (!res.isSuccessful() || body == null) return out;
			JsonObject root = parseJson(body.string());
			if (!root.has("results") || !root.get("results").isJsonArray()) return out;
			for (JsonElement el : root.getAsJsonArray("results")) {
				if (!el.isJsonObject()) continue;
				JsonObject hit = el.getAsJsonObject();
				Map<String, Object> m = new LinkedHashMap<>();
				m.put("quest", hit.has("title") ? hit.get("title").getAsString() : "");
				m.put("where", "online wiki RAG");
				m.put("kind", "ARTICLE");
				m.put("who", "");
				m.put("text", hit.has("snippet") ? hit.get("snippet").getAsString() : "");
				m.put("slug", hit.has("slug") ? hit.get("slug").getAsString() : "");
				m.put("url", hit.has("url") ? hit.get("url").getAsString() : "");
				m.put("source", "online-rag");
				out.add(m);
				if (out.size() >= limit) break;
			}
		} catch (IOException | RuntimeException e) {
			log.warn("Online wiki RAG unavailable; using local cache: " + e.getMessage());
		}
		return out;
	}

	private static Map<String, Object> hit(String quest, String where, String kind, String who, String text) {
		Map<String, Object> m = new LinkedHashMap<>();
		m.put("quest", quest);
		m.put("where", where);
		m.put("kind", kind);
		m.put("who", who);
		m.put("text", text);
		return m;
	}

	// ── network ─────────────────────────────────────────────────────────────

	/** Fetches page + quick guide + transcript for each quest, parses, saves. Keyed by quest slug. */
	private Map<String, QuestWikiInfo> download(Collection<String> quests) throws IOException {
		Map<String, List<String[]>> titles = new LinkedHashMap<>();
		List<String> request = new ArrayList<>();
		for (String q : quests) {
			List<String[]> options = new ArrayList<>();
			for (String base : wikiTitles(q)) {
				String[] t = {base, base + "/Quick guide", "Transcript:" + base};
				options.add(t);
				request.addAll(List.of(t));
			}
			titles.put(q, options);
		}
		Map<String, String[]> content = new HashMap<>();
		for (int i = 0; i < request.size(); i += BATCH) {
			content.putAll(fetchContent(request.subList(i, Math.min(request.size(), i + BATCH))));
			if (i + BATCH < request.size()) {
				try {
					Thread.sleep(PAUSE_MS);
				} catch (InterruptedException e) {
					Thread.currentThread().interrupt();
					throw new IOException("interrupted");
				}
			}
		}
		Map<String, QuestWikiInfo> out = new LinkedHashMap<>();
		for (Map.Entry<String, List<String[]>> e : titles.entrySet()) {
			String quest = e.getKey();
			String[] page = null;
			String[] guide = null;
			String[] transcript = null;
			for (String[] t : e.getValue()) {
				page = content.get(t[0]);
				guide = content.get(t[1]);
				transcript = content.get(t[2]);
				if (page != null || guide != null || transcript != null) {
					break;
				}
			}
			if (page == null && guide == null && transcript == null) {
				missing.add(QuestLabPaths.slug(quest));
				continue;
			}
			Path dir = root().resolve(QuestLabPaths.slug(quest));
			Files.createDirectories(dir);
			write(dir.resolve(PAGE), page);
			write(dir.resolve(GUIDE), guide);
			write(dir.resolve(TRANSCRIPT), transcript);
			QuestWikiInfo info = QuestWikiParser.parse(quest,
					page == null ? "" : page[0], page == null ? null : page[1],
					guide == null ? "" : guide[0], guide == null ? null : guide[1],
					transcript == null ? "" : transcript[0], transcript == null ? null : transcript[1]);
			info.fetchedAt = System.currentTimeMillis();
			Files.writeString(dir.resolve(INFO), gson.toJson(info), StandardCharsets.UTF_8);
			memory.put(QuestLabPaths.slug(quest), info);
			missing.remove(QuestLabPaths.slug(quest));
			out.put(QuestLabPaths.slug(quest), info);
		}
		writeIndex();
		return out;
	}

	/** requested title -> {final title, wikitext}; missing pages are absent. */
	private Map<String, String[]> fetchContent(List<String> requested) throws IOException {
		StringBuilder url = new StringBuilder(API)
				.append("?action=query&prop=revisions&rvprop=content&rvslots=main&format=json&formatversion=2&redirects=1&titles=");
		url.append(URLEncoder.encode(String.join("|", requested), StandardCharsets.UTF_8));
		JsonObject root;
		Request req = new Request.Builder().url(url.toString()).header("User-Agent", USER_AGENT).build();
		try (Response res = http.newCall(req).execute()) {
			ResponseBody body = res.body();
			if (!res.isSuccessful() || body == null) {
				throw new IOException("wiki HTTP " + res.code());
			}
			root = parseJson(body.string());
		}
		JsonObject query = root.has("query") ? root.getAsJsonObject("query") : new JsonObject();
		Map<String, String> renamed = new HashMap<>();
		for (String key : new String[]{"normalized", "redirects"}) {
			if (query.has(key)) {
				for (JsonElement el : query.getAsJsonArray(key)) {
					JsonObject o = el.getAsJsonObject();
					renamed.put(o.get("from").getAsString(), o.get("to").getAsString());
				}
			}
		}
		Map<String, String> byFinal = new HashMap<>();
		if (query.has("pages")) {
			for (JsonElement el : query.getAsJsonArray("pages")) {
				JsonObject p = el.getAsJsonObject();
				if (p.has("missing") || p.has("invalid") || !p.has("revisions")) {
					continue;
				}
				JsonArray revs = p.getAsJsonArray("revisions");
				if (revs.size() == 0) {
					continue;
				}
				JsonObject slot = revs.get(0).getAsJsonObject().getAsJsonObject("slots").getAsJsonObject("main");
				byFinal.put(p.get("title").getAsString(), slot.get("content").getAsString());
			}
		}
		Map<String, String[]> out = new HashMap<>();
		for (String r : requested) {
			String t = r;
			for (int guard = 0; guard < 3 && renamed.containsKey(t); guard++) {
				t = renamed.get(t);
			}
			String text = byFinal.get(t);
			if (text != null) {
				out.put(r, new String[]{t, text});
			}
		}
		return out;
	}

	private List<String> categoryMembers(String category) throws IOException {
		List<String> out = new ArrayList<>();
		String cont = null;
		for (int guard = 0; guard < 10; guard++) {
			String url = API + "?action=query&list=categorymembers&cmlimit=500&format=json&formatversion=2&cmtitle="
					+ URLEncoder.encode(category, StandardCharsets.UTF_8)
					+ (cont == null ? "" : "&cmcontinue=" + URLEncoder.encode(cont, StandardCharsets.UTF_8));
			Request req = new Request.Builder().url(url).header("User-Agent", USER_AGENT).build();
			JsonObject root;
			try (Response res = http.newCall(req).execute()) {
				ResponseBody body = res.body();
				if (!res.isSuccessful() || body == null) {
					throw new IOException("wiki HTTP " + res.code());
				}
				root = parseJson(body.string());
			}
			for (JsonElement el : root.getAsJsonObject("query").getAsJsonArray("categorymembers")) {
				out.add(el.getAsJsonObject().get("title").getAsString());
			}
			if (!root.has("continue")) {
				break;
			}
			cont = root.getAsJsonObject("continue").get("cmcontinue").getAsString();
			try {
				Thread.sleep(PAUSE_MS);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				break;
			}
		}
		return out;
	}

	/** Quest Helper's short names for the Recipe for Disaster subquests. */
	private static final Map<String, String> RFD = Map.ofEntries(
			Map.entry("start", "Another Cook's Quest"),
			Map.entry("dwarf", "Freeing the Mountain Dwarf"),
			Map.entry("wartface & bentnoze", "Freeing the Goblin generals"),
			Map.entry("pirate pete", "Freeing Pirate Pete"),
			Map.entry("lumbridge guide", "Freeing the Lumbridge Guide"),
			Map.entry("evil dave", "Freeing Evil Dave"),
			Map.entry("monkey ambassador", "Freeing King Awowogei"),
			Map.entry("sir amik varze", "Freeing Sir Amik Varze"),
			Map.entry("skrach uglogwee", "Freeing Skrach Uglogwee"),
			Map.entry("finale", "Defeating the Culinaromancer"));

	/** Wiki title for a Quest Helper quest name (first candidate of {@link #wikiTitles}). */
	static String wikiTitle(String quest) {
		return wikiTitles(quest).get(0);
	}

	/**
	 * Wiki title candidates, most likely first: "RFD - Dwarf" -> "Recipe for Disaster/Freeing the Mountain Dwarf";
	 * "Desert Treasure II - The Fallen Empire" stays as is, with "Desert Treasure II/The Fallen Empire" as fallback.
	 */
	static List<String> wikiTitles(String quest) {
		String t = quest.trim();
		List<String> out = new ArrayList<>();
		String lower = t.toLowerCase(Locale.ROOT);
		if (lower.startsWith("rfd - ")) {
			String sub = RFD.get(lower.substring("rfd - ".length()));
			if (sub != null) {
				out.add("Recipe for Disaster/" + sub);
			}
			out.add("Recipe for Disaster");
			return out;
		}
		out.add(t);
		if (t.contains(" - ")) {
			out.add(t.replace(" - ", "/"));
		}
		return out;
	}

	private QuestWikiInfo cachedBySlug(String slug) {
		QuestWikiInfo info = memory.get(slug);
		if (info != null) {
			return info;
		}
		Path dir = root().resolve(slug);
		try {
			Path f = dir.resolve(INFO);
			if (!Files.isRegularFile(f)) {
				return null;
			}
			info = gson.fromJson(Files.readString(f, StandardCharsets.UTF_8), QuestWikiInfo.class);
			if (info != null && info.parserVersion < QuestWikiParser.VERSION) {
				info = reparse(dir, info);
			}
			if (info != null) {
				memory.put(slug, info);
			}
			return info;
		} catch (IOException | RuntimeException e) {
			return null;
		}
	}

	private QuestWikiInfo reparse(Path dir, QuestWikiInfo old) throws IOException {
		QuestWikiInfo info = QuestWikiParser.parse(old.quest, old.page, read(dir.resolve(PAGE)), old.quickGuidePage,
				read(dir.resolve(GUIDE)), old.transcriptPage, read(dir.resolve(TRANSCRIPT)));
		info.fetchedAt = old.fetchedAt;
		Files.writeString(dir.resolve(INFO), gson.toJson(info), StandardCharsets.UTF_8);
		return info;
	}

	private void writeIndex() {
		try {
			Map<String, Object> index = new LinkedHashMap<>();
			index.put("source", QuestWikiInfo.SOURCE);
			index.put("updated", System.currentTimeMillis());
			List<Map<String, Object>> rows = new ArrayList<>();
			for (QuestWikiInfo i : memory.values()) {
				Map<String, Object> r = new LinkedHashMap<>();
				r.put("quest", i.quest);
				r.put("slug", QuestLabPaths.slug(i.quest));
				r.put("page", i.hasPage);
				r.put("quickGuide", i.hasQuickGuide);
				r.put("transcript", i.hasTranscript);
				r.put("fetchedAt", i.fetchedAt);
				rows.add(r);
			}
			rows.sort((a, b) -> String.valueOf(a.get("quest")).compareToIgnoreCase(String.valueOf(b.get("quest"))));
			index.put("quests", rows);
			Files.createDirectories(root());
			Files.writeString(root().resolve("index.json"), gson.toJson(index), StandardCharsets.UTF_8);
		} catch (IOException | RuntimeException ignored) {
		}
	}

	private static void write(Path file, String[] titleAndText) throws IOException {
		if (titleAndText == null) {
			Files.deleteIfExists(file);
			return;
		}
		Files.writeString(file, titleAndText[1], StandardCharsets.UTF_8);
	}

	private static String read(Path file) throws IOException {
		return Files.isRegularFile(file) ? Files.readString(file, StandardCharsets.UTF_8) : null;
	}

	/** Guide step that best matches a Quest Helper step text (word overlap), or -1. */
	static int matchGuideStep(QuestWikiInfo info, String questHelperText) {
		if (info == null || questHelperText == null || questHelperText.isBlank()) {
			return -1;
		}
		Set<String> want = words(questHelperText);
		int best = -1;
		double bestScore = 0;
		for (int i = 0; i < info.guide.size(); i++) {
			QuestWikiInfo.GuideStep s = info.guide.get(i);
			if (s.depth != 1) {
				continue;
			}
			Set<String> have = words(s.text);
			int common = 0;
			for (String w : want) {
				if (have.contains(w)) {
					common++;
				}
			}
			double score = common / (double) Math.max(1, Math.min(want.size(), have.size()));
			if (common >= 2 && score > bestScore) {
				bestScore = score;
				best = i;
			}
		}
		return best;
	}

	private static Set<String> words(String s) {
		Set<String> out = new LinkedHashSet<>();
		for (String w : s.toLowerCase(Locale.ROOT).split("[^a-z0-9']+")) {
			if (w.length() >= 4 && !STOP.contains(w)) {
				out.add(w);
			}
		}
		return out;
	}

	private static final Set<String> STOP = Set.of("talk", "with", "from", "your", "them", "then", "that", "this",
			"they", "will", "have", "into", "onto", "inside", "near", "next", "back", "again", "speak", "give", "head");

	@SuppressWarnings("deprecation")
	private static JsonObject parseJson(String text) {
		// new JsonParser().parse works on every Gson the client may ship; parseString needs 2.8.6+.
		return new JsonParser().parse(text).getAsJsonObject();
	}
}
