package net.runelite.client.plugins.microbot.local.bensquestlab;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.reflect.TypeToken;
import java.io.IOException;
import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Agent memory, task checkpoints, inventory presets and the transaction log, as small JSON files under
 * {@code ~/.runelite/bens-quest-lab/agent}. Memory keeps verified facts apart from guesses and records the game revision
 * so knowledge from an older client can be flagged instead of trusted.
 */
final class QuestLabStore {
	private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();
	private static final int MAX_MEMORY = 2000;
	private static final int MAX_TEXT = 2000;
	private final Path dir;

	static final class Memory {
		String id;
		String topic = "";
		String fact = "";
		boolean verified;
		int revision;
		long savedAt;
		boolean invalid;
	}

	static final class Checkpoint {
		String task = "";
		String goal = "";
		String step = "";
		List<String> completed = new ArrayList<>();
		String note = "";
		long savedAt;
	}

	static final class Preset {
		String name = "";
		Map<Integer, Integer> items = new LinkedHashMap<>();
		List<Integer> equipment = new ArrayList<>();
		long savedAt;
	}

	QuestLabStore(Path dir) {
		this.dir = dir;
	}

	static QuestLabStore defaultStore() {
		return new QuestLabStore(QuestLabPaths.root().resolve("agent"));
	}

	// ── memory ──────────────────────────────────────────────────────────────

	synchronized Memory remember(String topic, String fact, boolean verified, int revision) {
		List<Memory> all = memories();
		Memory m = new Memory();
		m.id = "mem-" + System.currentTimeMillis() + "-" + all.size();
		m.topic = clip(topic);
		m.fact = clip(fact);
		m.verified = verified;
		m.revision = revision;
		m.savedAt = System.currentTimeMillis();
		all.add(m);
		while (all.size() > MAX_MEMORY) all.remove(0);
		write("memory.json", all);
		return m;
	}

	synchronized List<Map<String, Object>> recall(String query, int revision, int limit) {
		String q = query == null ? "" : query.toLowerCase(Locale.ROOT).trim();
		List<Map<String, Object>> out = new ArrayList<>();
		List<Memory> all = memories();
		for (int i = all.size() - 1; i >= 0 && out.size() < Math.max(1, Math.min(limit, 100)); i--) {
			Memory m = all.get(i);
			if (m.invalid) continue;
			if (!q.isEmpty() && !(m.topic + " " + m.fact).toLowerCase(Locale.ROOT).contains(q)) continue;
			Map<String, Object> row = new LinkedHashMap<>();
			row.put("id", m.id);
			row.put("topic", m.topic);
			row.put("fact", m.fact);
			row.put("verified", m.verified);
			row.put("revision", m.revision);
			row.put("possiblyOutdated", revision > 0 && m.revision > 0 && m.revision != revision);
			row.put("savedAt", m.savedAt);
			out.add(row);
		}
		return out;
	}

	synchronized boolean forget(String id) {
		List<Memory> all = memories();
		for (Memory m : all) {
			if (m.id.equals(id) && !m.invalid) {
				m.invalid = true;
				write("memory.json", all);
				return true;
			}
		}
		return false;
	}

	private List<Memory> memories() {
		return read("memory.json", new TypeToken<List<Memory>>() { }.getType(), new ArrayList<>());
	}

	// ── task checkpoints ────────────────────────────────────────────────────

	synchronized Checkpoint checkpoint(String task, String goal, String step, List<String> completedNow, String note) {
		Map<String, Checkpoint> all = checkpoints();
		String key = QuestLabPaths.slug(task);
		Checkpoint c = all.getOrDefault(key, new Checkpoint());
		c.task = clip(task);
		if (goal != null && !goal.isBlank()) c.goal = clip(goal);
		if (step != null && !step.isBlank()) c.step = clip(step);
		if (note != null && !note.isBlank()) c.note = clip(note);
		if (completedNow != null) {
			for (String s : completedNow) {
				if (s != null && !s.isBlank() && !c.completed.contains(s)) c.completed.add(clip(s));
			}
		}
		c.savedAt = System.currentTimeMillis();
		all.put(key, c);
		write("tasks.json", all);
		return c;
	}

	synchronized Checkpoint task(String task) {
		return checkpoints().get(QuestLabPaths.slug(task));
	}

	synchronized List<Checkpoint> tasks() {
		return new ArrayList<>(checkpoints().values());
	}

	synchronized boolean clearTask(String task) {
		Map<String, Checkpoint> all = checkpoints();
		boolean removed = all.remove(QuestLabPaths.slug(task)) != null;
		if (removed) write("tasks.json", all);
		return removed;
	}

	private Map<String, Checkpoint> checkpoints() {
		return read("tasks.json", new TypeToken<LinkedHashMap<String, Checkpoint>>() { }.getType(), new LinkedHashMap<>());
	}

	// ── presets ─────────────────────────────────────────────────────────────

	synchronized void savePreset(Preset p) {
		Map<String, Preset> all = presetMap();
		p.savedAt = System.currentTimeMillis();
		all.put(QuestLabPaths.slug(p.name), p);
		write("presets.json", all);
	}

	synchronized Preset preset(String name) {
		return presetMap().get(QuestLabPaths.slug(name));
	}

	synchronized List<Preset> presets() {
		return new ArrayList<>(presetMap().values());
	}

	private Map<String, Preset> presetMap() {
		return read("presets.json", new TypeToken<LinkedHashMap<String, Preset>>() { }.getType(), new LinkedHashMap<>());
	}

	// ── transactions ────────────────────────────────────────────────────────

	synchronized void logTransaction(Map<String, Object> entry) {
		try {
			Files.createDirectories(dir);
			Files.writeString(dir.resolve("transactions.jsonl"), new Gson().toJson(entry) + "\n", StandardCharsets.UTF_8,
					StandardOpenOption.CREATE, StandardOpenOption.APPEND);
		} catch (IOException ignored) {
		}
	}

	synchronized List<String> transactions(int limit) {
		Path f = dir.resolve("transactions.jsonl");
		try {
			if (!Files.exists(f)) return new ArrayList<>();
			List<String> lines = Files.readAllLines(f, StandardCharsets.UTF_8);
			int n = Math.max(1, Math.min(limit, 500));
			return new ArrayList<>(lines.subList(Math.max(0, lines.size() - n), lines.size()));
		} catch (IOException e) {
			return new ArrayList<>();
		}
	}

	// ── io ──────────────────────────────────────────────────────────────────

	private <T> T read(String name, Type type, T fallback) {
		Path f = dir.resolve(name);
		try {
			if (!Files.exists(f)) return fallback;
			T v = GSON.fromJson(Files.readString(f, StandardCharsets.UTF_8), type);
			return v == null ? fallback : v;
		} catch (IOException | RuntimeException e) {
			return fallback;
		}
	}

	private void write(String name, Object value) {
		try {
			Files.createDirectories(dir);
			Path tmp = dir.resolve(name + ".tmp");
			Files.writeString(tmp, GSON.toJson(value), StandardCharsets.UTF_8);
			Files.move(tmp, dir.resolve(name), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
		} catch (IOException ignored) {
		}
	}

	private static String clip(String s) {
		if (s == null) return "";
		String t = s.trim();
		return t.length() > MAX_TEXT ? t.substring(0, MAX_TEXT) : t;
	}
}
