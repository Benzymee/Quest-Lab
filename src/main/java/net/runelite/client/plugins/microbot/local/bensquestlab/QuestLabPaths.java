package net.runelite.client.plugins.microbot.local.bensquestlab;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/** Where Quest Lab keeps its files. Always built with Path.of, never string concatenation. */
final class QuestLabPaths {
	static final String TIMELINE = "timeline.jsonl";
	static final String PLAN = "quest-plan.json";
	static final String REPORT = "report.md";

	private QuestLabPaths() {
	}

	static final String MAIN = "main";
	private static volatile String account = MAIN;

	/** Shared across accounts: game data such as the wiki cache, and the per-account folders. */
	static Path base() {
		return Path.of(System.getProperty("user.home"), ".runelite", "bens-quest-lab");
	}

	/** Per-account data: sessions, tokens, agent memory, playstyle, bindings. "main" keeps the original folder. */
	static Path root() {
		return accountRoot(account);
	}

	static Path accountRoot(String label) {
		String l = normalizeAccount(label);
		return MAIN.equals(l) ? base() : base().resolve("accounts").resolve(l);
	}

	static String account() {
		return account;
	}

	/** Set once at plugin start-up; each RuneLite client is its own JVM, so one label per process. */
	static void setAccount(String label) {
		account = normalizeAccount(label);
	}

	/** Lower-case letters, digits and dashes, 1-24 characters; anything else falls back to main. */
	static String normalizeAccount(String label) {
		if (label == null) return MAIN;
		String l = label.trim().toLowerCase(Locale.ROOT);
		return l.matches("[a-z0-9][a-z0-9-]{0,23}") ? l : MAIN;
	}

	static Path chatGptTokenFile(String label) {
		return accountRoot(label).resolve(".chatgpt-token");
	}

	static Path sessions() {
		return root().resolve("sessions");
	}

	static Path ownTokenFile() {
		return root().resolve(".bridge-token");
	}

	static Path agentServerTokenFile() {
		return Path.of(System.getProperty("user.home"), ".runelite", ".agent-token");
	}

	static Path droRecorderRoot() {
		return Path.of(System.getProperty("user.home"), ".runelite", "dro-recorder");
	}

	/** Lower-case file-name-safe slug ("Cook's Assistant" -> "cooks-assistant"). */
	static String slug(String text) {
		if (text == null || text.isBlank()) {
			return "unknown";
		}
		String s = text.toLowerCase(Locale.ROOT).replace("'", "").replaceAll("[^a-z0-9]+", "-");
		s = s.replaceAll("^-+|-+$", "");
		return s.isEmpty() ? "unknown" : s;
	}

	/** Session folders, newest first. */
	static List<Path> listSessions() {
		Path dir = sessions();
		if (!Files.isDirectory(dir)) {
			return new ArrayList<>();
		}
		try (Stream<Path> s = Files.list(dir)) {
			return s.filter(Files::isDirectory)
					.sorted(Comparator.comparing((Path p) -> p.getFileName().toString()).reversed())
					.collect(Collectors.toList());
		} catch (IOException e) {
			return new ArrayList<>();
		}
	}

	/** Newest folder under DRO's recorder output, or null. */
	static Path newestDroSession(long notBeforeEpochMs) {
		Path dir = droRecorderRoot();
		if (!Files.isDirectory(dir)) {
			return null;
		}
		try (Stream<Path> s = Files.list(dir)) {
			return s.filter(Files::isDirectory)
					.filter(p -> {
						try {
							return Files.getLastModifiedTime(p).toMillis() >= notBeforeEpochMs - 5_000L;
						} catch (IOException e) {
							return false;
						}
					})
					.max(Comparator.comparingLong(p -> {
						try {
							return Files.getLastModifiedTime(p).toMillis();
						} catch (IOException e) {
							return 0L;
						}
					}))
					.orElse(null);
		} catch (IOException e) {
			return null;
		}
	}
}
