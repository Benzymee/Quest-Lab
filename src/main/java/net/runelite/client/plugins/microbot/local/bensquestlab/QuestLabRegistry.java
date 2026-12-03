package net.runelite.client.plugins.microbot.local.bensquestlab;

import com.google.gson.Gson;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Local client registry. Every Quest Lab client publishes who it is (instance id, process id and start time, port,
 * bound and logged-in character, heartbeat). Quest Lab Server Manager and the {@code client_registry} tools read the same
 * files, so a tunnel always targets one exact client and never "the first RuneLite process". An entry is trusted only
 * while its process is alive with the recorded start time and its heartbeat is fresh; nothing here holds a credential.
 */
final class QuestLabRegistry {
	static final long HEARTBEAT_MS = 5_000;
	static final long STALE_MS = 30_000;

	private final Gson gson;
	private final Supplier<Map<String, Object>> info;
	private final String instanceId = UUID.randomUUID().toString();
	private final long pid = ProcessHandle.current().pid();
	private final long processStart = ProcessHandle.current().info().startInstant().map(Instant::toEpochMilli).orElse(0L);
	private final long startedAt = System.currentTimeMillis();
	private ScheduledExecutorService executor;
	private volatile Path file;

	QuestLabRegistry(Gson gson, Supplier<Map<String, Object>> info) {
		this.gson = gson;
		this.info = info;
	}

	static Path dir() {
		return QuestLabPaths.base().resolve("registry");
	}

	String instanceId() {
		return instanceId;
	}

	long pid() {
		return pid;
	}

	synchronized void start() {
		if (executor != null) {
			return;
		}
		file = dir().resolve(instanceId + ".json");
		executor = Executors.newSingleThreadScheduledExecutor(r -> {
			Thread t = new Thread(r, "BensQuestLab-Registry");
			t.setDaemon(true);
			return t;
		});
		executor.scheduleWithFixedDelay(this::writeNow, 0, HEARTBEAT_MS, TimeUnit.MILLISECONDS);
	}

	synchronized void stop() {
		if (executor != null) {
			executor.shutdownNow();
			executor = null;
		}
		try {
			if (file != null) {
				Files.deleteIfExists(file);
			}
		} catch (IOException ignored) {
			// A leftover file goes stale on its own: its heartbeat stops and its process is gone.
		}
	}

	Map<String, Object> self() {
		Map<String, Object> m = new LinkedHashMap<>();
		m.put("instanceId", instanceId);
		m.put("pid", pid);
		m.put("processStart", processStart);
		m.put("startedAt", startedAt);
		m.put("heartbeat", System.currentTimeMillis());
		m.put("questLabVersion", BensQuestLabPlugin.version);
		m.put("account", QuestLabPaths.account());
		try {
			m.putAll(info.get());
		} catch (RuntimeException e) {
			m.put("infoError", e.getClass().getSimpleName());
		}
		return m;
	}

	void writeNow() {
		try {
			Path f = file;
			if (f == null) {
				return;
			}
			Files.createDirectories(f.getParent());
			Path tmp = f.resolveSibling(f.getFileName() + ".tmp");
			Files.writeString(tmp, gson.toJson(self()), StandardCharsets.UTF_8);
			try {
				Files.move(tmp, f, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
			} catch (java.nio.file.AtomicMoveNotSupportedException e) {
				Files.move(tmp, f, StandardCopyOption.REPLACE_EXISTING);
			}
		} catch (IOException | RuntimeException ignored) {
			// The next heartbeat retries; a missed beat only makes the entry look older.
		}
	}

	// ── reading (any process) ───────────────────────────────────────────────

	/** Why an entry cannot be trusted, or null when its process is the one that wrote it and its heartbeat is fresh. */
	static String staleReason(Map<String, Object> e, long now) {
		long hb = num(e.get("heartbeat"));
		if (now - hb > STALE_MS) {
			return "heartbeat is " + (now - hb) / 1000 + "s old";
		}
		long pid = num(e.get("pid"));
		java.util.Optional<ProcessHandle> ph = ProcessHandle.of(pid);
		if (!ph.isPresent() || !ph.get().isAlive()) {
			return "process " + pid + " is not running";
		}
		long recorded = num(e.get("processStart"));
		long actual = ph.get().info().startInstant().map(Instant::toEpochMilli).orElse(0L);
		if (recorded != 0 && actual != 0 && Math.abs(recorded - actual) > 2_000) {
			return "process id " + pid + " was reused by a different process";
		}
		return null;
	}

	private static long num(Object o) {
		return o instanceof Number ? ((Number) o).longValue() : 0L;
	}

	/** All registry entries with a {@code status} (LIVE or STALE) and {@code staleReason}; stale files are pruned after an hour. */
	@SuppressWarnings("unchecked")
	static List<Map<String, Object>> list(Gson gson) {
		List<Map<String, Object>> out = new ArrayList<>();
		Path d = dir();
		if (!Files.isDirectory(d)) {
			return out;
		}
		long now = System.currentTimeMillis();
		try (Stream<Path> s = Files.list(d)) {
			for (Path p : s.filter(x -> x.getFileName().toString().endsWith(".json")).collect(Collectors.toList())) {
				try {
					Map<String, Object> e = gson.fromJson(Files.readString(p, StandardCharsets.UTF_8), Map.class);
					if (e == null) {
						continue;
					}
					String reason = staleReason(e, now);
					e.put("status", reason == null ? "LIVE" : "STALE");
					if (reason != null) {
						e.put("staleReason", reason);
						if (now - num(e.get("heartbeat")) > 3_600_000L) {
							Files.deleteIfExists(p);
							continue;
						}
					}
					out.add(e);
				} catch (IOException | RuntimeException ignored) {
					// An unreadable entry is simply not listed.
				}
			}
		} catch (IOException ignored) {
			// No registry yet.
		}
		return out;
	}

	/** Two live clients claiming the same account label or port; both would otherwise fight over one tunnel or one endpoint. */
	static List<String> conflicts(List<Map<String, Object>> entries) {
		List<String> c = new ArrayList<>();
		Map<String, String> byPort = new LinkedHashMap<>();
		Map<String, String> byAccount = new LinkedHashMap<>();
		for (Map<String, Object> e : entries) {
			if (!"LIVE".equals(e.get("status"))) continue;
			String id = String.valueOf(e.get("instanceId"));
			String port = String.valueOf(e.get("port"));
			String acct = String.valueOf(e.get("account"));
			String prev = byPort.put(port, id);
			if (prev != null && !prev.equals(id)) c.add("port " + port + " claimed by " + prev + " and " + id);
			prev = byAccount.put(acct, id);
			if (prev != null && !prev.equals(id)) c.add("account label '" + acct + "' claimed by " + prev + " and " + id);
		}
		return c;
	}
}
