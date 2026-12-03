package net.runelite.client.plugins.microbot.local.bensquestlab;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Searchable memory of what happened on earlier runs: blockers, the recoveries that worked, quest outcomes. Entries are
 * stamped with the plugin version so a fix in a newer build is not blamed on an old one. It informs decisions (quest
 * ranking, which recovery to prefer); it is never replayed as a script.
 */
final class QuestLabKnowledge {
	static final class Run {
		String quest = "";
		String account = "";
		String character = "";
		long startedAt;
		long finishedAt;
		int startStage = -1;
		int endStage = -1;
		String completionEvidence = "";
		int actions;
		int travelTiles;
		int failedInteractions;
		int dialogueLoops;
		long navigationDelayMs;
		long stalledMs;
		long recoveryMs;
		final List<Map<String, Object>> blockers = new ArrayList<>();
		final List<Map<String, Object>> recoveries = new ArrayList<>();
		final Map<String, Integer> suppliesConsumed = new LinkedHashMap<>();
		String recording = "";
		boolean aiIntervened;
	}

	private static final Gson PRETTY = new GsonBuilder().setPrettyPrinting().create();
	private static final Gson LINE = new Gson();
	private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneOffset.UTC);

	private final Path knowledgeFile;
	private final Path reportsDir;
	private final String pluginVersion;
	private final String clientVersion;

	QuestLabKnowledge(Path knowledgeFile, Path reportsDir, String pluginVersion, String clientVersion) {
		this.knowledgeFile = knowledgeFile;
		this.reportsDir = reportsDir;
		this.pluginVersion = pluginVersion;
		this.clientVersion = clientVersion;
	}

	// ── knowledge entries ───────────────────────────────────────────────────

	synchronized void record(String kind, String quest, String key, String detail, String outcome) {
		try {
			Files.createDirectories(knowledgeFile.getParent());
			Map<String, Object> m = new LinkedHashMap<>();
			m.put("at", System.currentTimeMillis());
			m.put("kind", kind);
			m.put("quest", quest);
			m.put("key", key);
			m.put("detail", detail);
			m.put("outcome", outcome);
			m.put("pluginVersion", pluginVersion);
			m.put("clientVersion", clientVersion);
			Files.writeString(knowledgeFile, LINE.toJson(m) + "\n", StandardCharsets.UTF_8,
					StandardOpenOption.CREATE, StandardOpenOption.APPEND);
		} catch (IOException ignored) {
			// Knowledge is advisory; failing to write it must never stop a quest.
		}
	}

	synchronized List<Map<String, Object>> all() {
		List<Map<String, Object>> out = new ArrayList<>();
		try {
			if (!Files.isRegularFile(knowledgeFile)) return out;
			for (String line : Files.readAllLines(knowledgeFile, StandardCharsets.UTF_8)) {
				try {
					@SuppressWarnings("unchecked") Map<String, Object> m = LINE.fromJson(line, Map.class);
					if (m != null) out.add(m);
				} catch (RuntimeException ignored) {
					// A damaged line is skipped.
				}
			}
		} catch (IOException ignored) {
			// Treated as empty.
		}
		return out;
	}

	List<Map<String, Object>> search(String query, String quest, String kind, int limit) {
		String q = query == null ? "" : query.toLowerCase(Locale.ROOT).trim();
		String qn = quest == null ? "" : QuestLabQuestPicker.key(quest);
		List<Map<String, Object>> all = all();
		List<Map<String, Object>> out = new ArrayList<>();
		for (int i = all.size() - 1; i >= 0 && out.size() < Math.max(1, limit); i--) {
			Map<String, Object> m = all.get(i);
			if (!qn.isEmpty() && !QuestLabQuestPicker.key(String.valueOf(m.get("quest"))).equals(qn)) continue;
			if (kind != null && !kind.isBlank() && !kind.equalsIgnoreCase(String.valueOf(m.get("kind")))) continue;
			if (!q.isEmpty() && !(String.valueOf(m.get("key")) + " " + m.get("detail") + " " + m.get("quest")).toLowerCase(Locale.ROOT).contains(q)) continue;
			out.add(m);
		}
		return out;
	}

	/** Percentage of recorded outcomes for this quest that were verified completions; -1 when there is no history. */
	int reliability(String quest) {
		int ok = 0, bad = 0;
		for (Map<String, Object> m : search("", quest, "", 200)) {
			String k = String.valueOf(m.get("kind"));
			if ("COMPLETED".equals(k)) ok++;
			else if ("FAILED".equals(k) || "BLOCKED".equals(k)) bad++;
		}
		return ok + bad == 0 ? -1 : ok * 100 / (ok + bad);
	}

	/** Blockers seen more than once for this quest on this plugin version or later. */
	List<String> knownBlockers(String quest) {
		Map<String, Integer> counts = new LinkedHashMap<>();
		for (Map<String, Object> m : search("", quest, "BLOCKER", 200)) {
			if (!pluginVersion.equals(String.valueOf(m.get("pluginVersion")))) continue;
			counts.merge(String.valueOf(m.get("key")), 1, Integer::sum);
		}
		return counts.entrySet().stream().filter(e -> e.getValue() >= 2).map(Map.Entry::getKey).collect(Collectors.toList());
	}

	/** Recoveries that previously worked for this blocker kind, most successful first. */
	List<String> workedBefore(String blockerKind) {
		Map<String, Integer> counts = new LinkedHashMap<>();
		for (Map<String, Object> m : search("", "", "RECOVERY", 400)) {
			if ("SUCCESS".equals(String.valueOf(m.get("outcome"))) && blockerKind.equals(String.valueOf(m.get("key")))) {
				counts.merge(String.valueOf(m.get("detail")), 1, Integer::sum);
			}
		}
		List<Map.Entry<String, Integer>> e = new ArrayList<>(counts.entrySet());
		e.sort((a, b) -> b.getValue() - a.getValue());
		return e.stream().map(Map.Entry::getKey).collect(Collectors.toList());
	}

	// ── reports ─────────────────────────────────────────────────────────────

	/** Writes JSON and Markdown reports; returns the JSON path, or "" when it could not be written. */
	synchronized String writeReport(Run r, boolean verified) {
		try {
			Files.createDirectories(reportsDir);
			String base = STAMP.format(Instant.ofEpochMilli(r.finishedAt == 0 ? System.currentTimeMillis() : r.finishedAt))
					+ "-" + QuestLabPaths.slug(r.quest);
			Map<String, Object> m = toMap(r, verified);
			Path json = reportsDir.resolve(base + ".json");
			Path md = reportsDir.resolve(base + ".md");
			atomicWrite(json, PRETTY.toJson(m));
			atomicWrite(md, markdown(m));
			return json.toString();
		} catch (IOException | RuntimeException e) {
			return "";
		}
	}

	Map<String, Object> toMap(Run r, boolean verified) {
		Map<String, Object> m = new LinkedHashMap<>();
		long duration = Math.max(0, r.finishedAt - r.startedAt);
		m.put("quest", r.quest);
		m.put("account", r.account);
		m.put("character", r.character);
		m.put("startedAt", r.startedAt);
		m.put("completedAt", r.finishedAt);
		m.put("durationMs", duration);
		m.put("startStage", r.startStage);
		m.put("endStage", r.endStage);
		m.put("verifiedComplete", verified);
		m.put("completionEvidence", r.completionEvidence);
		m.put("actionsPerformed", r.actions);
		m.put("travelTiles", r.travelTiles);
		m.put("suppliesConsumed", r.suppliesConsumed);
		m.put("failedInteractions", r.failedInteractions);
		m.put("dialogueLoops", r.dialogueLoops);
		m.put("navigationDelayMs", r.navigationDelayMs);
		m.put("stalledMs", r.stalledMs);
		m.put("recoveryMs", r.recoveryMs);
		m.put("blockers", r.blockers);
		m.put("recoveryAttempts", r.recoveries);
		Set<String> worked = new LinkedHashSet<>();
		Set<String> causes = new LinkedHashSet<>();
		for (Map<String, Object> b : r.blockers) {
			causes.add(String.valueOf(b.get("kind")) + ": " + b.get("reason"));
		}
		for (Map<String, Object> rec : r.recoveries) {
			if ("SUCCESS".equals(String.valueOf(rec.get("outcome")))) {
				worked.add(rec.get("blocker") + " -> " + rec.get("action"));
			}
		}
		m.put("successfulRecoveryStrategies", new ArrayList<>(worked));
		m.put("rootCauses", new ArrayList<>(causes));
		m.put("aiIntervened", r.aiIntervened);
		List<String> advice = advice(r);
		m.put("recommendedImprovements", advice);
		long savings = r.stalledMs + r.recoveryMs + r.navigationDelayMs;
		m.put("estimatedTimeSavingMs", Math.min(savings, duration));
		m.put("recording", r.recording);
		m.put("pluginVersion", pluginVersion);
		m.put("clientVersion", clientVersion);
		return m;
	}

	static List<String> advice(Run r) {
		List<String> a = new ArrayList<>();
		if (r.dialogueLoops > 0) a.add("Dialogue looped " + r.dialogueLoops + "x: add or correct the Quest Helper dialogue choice for this step.");
		if (r.failedInteractions > 3) a.add(r.failedInteractions + " failed interactions: check object/NPC ids and reachability for the step.");
		if (r.navigationDelayMs > 60_000) a.add("Navigation lost " + r.navigationDelayMs / 1000 + "s: pre-position near the start or open the blocking door/gate first.");
		for (Map<String, Object> b : r.blockers) {
			if ("MISSING_ITEMS".equals(String.valueOf(b.get("kind")))) {
				a.add("Missing items stalled the quest: bank the required items before queueing it.");
				break;
			}
		}
		if (r.aiIntervened) a.add("An AI intervention was needed: review the recovery attempts and extend the recovery ladder for that blocker.");
		if (a.isEmpty() && r.stalledMs + r.recoveryMs < 10_000) a.add("No avoidable delay detected.");
		return a;
	}

	@SuppressWarnings("unchecked")
	private static String markdown(Map<String, Object> m) {
		StringBuilder sb = new StringBuilder();
		sb.append("# Quest report: ").append(m.get("quest")).append("\n\n");
		sb.append("- Account: ").append(m.get("account")).append(" / ").append(m.get("character")).append('\n');
		sb.append("- Verified complete: ").append(m.get("verifiedComplete")).append(" (").append(m.get("completionEvidence")).append(")\n");
		sb.append("- Duration: ").append((long) m.get("durationMs") / 1000).append("s; stage ").append(m.get("startStage")).append(" -> ").append(m.get("endStage")).append('\n');
		sb.append("- Actions: ").append(m.get("actionsPerformed")).append("; travel tiles: ").append(m.get("travelTiles")).append('\n');
		sb.append("- Failed interactions: ").append(m.get("failedInteractions")).append("; dialogue loops: ").append(m.get("dialogueLoops")).append('\n');
		sb.append("- Stalled: ").append((long) m.get("stalledMs") / 1000).append("s; recovering: ").append((long) m.get("recoveryMs") / 1000).append("s\n");
		sb.append("- Recording: ").append(m.get("recording")).append("\n\n");
		sb.append("## Blockers\n");
		for (Object b : (List<Object>) m.get("blockers")) sb.append("- ").append(b).append('\n');
		sb.append("\n## Recovery attempts\n");
		for (Object b : (List<Object>) m.get("recoveryAttempts")) sb.append("- ").append(b).append('\n');
		sb.append("\n## Recommended improvements\n");
		for (Object b : (List<Object>) m.get("recommendedImprovements")) sb.append("- ").append(b).append('\n');
		sb.append("\nEstimated potential time saving: ").append((long) m.get("estimatedTimeSavingMs") / 1000).append("s\n");
		return sb.toString();
	}

	private static void atomicWrite(Path target, String content) throws IOException {
		Path tmp = target.resolveSibling(target.getFileName() + ".tmp");
		Files.writeString(tmp, content, StandardCharsets.UTF_8);
		try {
			Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
		} catch (java.nio.file.AtomicMoveNotSupportedException e) {
			Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
		}
	}

	List<Map<String, Object>> reports(String quest, int limit) {
		List<Map<String, Object>> out = new ArrayList<>();
		if (!Files.isDirectory(reportsDir)) return out;
		String qn = quest == null || quest.isBlank() ? "" : QuestLabPaths.slug(quest);
		try (Stream<Path> s = Files.list(reportsDir)) {
			List<Path> files = s.filter(p -> p.getFileName().toString().endsWith(".json"))
					.filter(p -> qn.isEmpty() || p.getFileName().toString().endsWith("-" + qn + ".json"))
					.sorted((a, b) -> b.getFileName().toString().compareTo(a.getFileName().toString()))
					.limit(Math.max(1, limit)).collect(Collectors.toList());
			for (Path p : files) {
				try {
					@SuppressWarnings("unchecked") Map<String, Object> m = LINE.fromJson(Files.readString(p, StandardCharsets.UTF_8), Map.class);
					if (m != null) {
						m.put("file", p.toString());
						out.add(m);
					}
				} catch (IOException | RuntimeException ignored) {
					// Skip an unreadable report.
				}
			}
		} catch (IOException ignored) {
			// Empty list.
		}
		return out;
	}
}
