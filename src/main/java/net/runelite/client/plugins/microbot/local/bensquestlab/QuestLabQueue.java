package net.runelite.client.plugins.microbot.local.bensquestlab;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import java.io.IOException;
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
import java.util.UUID;
import java.util.function.LongSupplier;
import java.util.function.UnaryOperator;

/**
 * Durable, restart-safe quest queue. Every mutation is journalled atomically before it takes effect, so a crash or a
 * dropped MCP connection never loses progress and never replays an action: items that were mid-flight when the client
 * died come back as {@code RECONCILE} and are re-derived from the live quest journal by the supervisor.
 */
final class QuestLabQueue {
	enum QueueState { IDLE, RUNNING, PAUSED, ATTENTION, STOPPED, FINISHED }

	enum ItemState {
		PENDING, PREPARING, STARTING, RUNNING, RECOVERING, NEEDS_AI, COMPLETING, RECONCILE,
		COMPLETED, SKIPPED, BLOCKED, FAILED;

		boolean terminal() {
			return this == COMPLETED || this == SKIPPED || this == BLOCKED || this == FAILED;
		}

		boolean inFlight() {
			return this == PREPARING || this == STARTING || this == RUNNING || this == RECOVERING || this == NEEDS_AI || this == COMPLETING;
		}
	}

	static final class Options {
		String driver = "quest_helper_autopilot";
		boolean autoPrepare = true;
		boolean autoRecover = true;
		boolean recordEachQuest = true;
		boolean hardcoreSafety = true;
		boolean continueOnRecoverableBlocker = true;
		boolean autoPrereqs = true;
		boolean allowCombat;
		boolean resumeAfterRestart = true;
		/** How long a NEEDS_AI blocker waits for the AI before the queue moves on (when continueOnRecoverableBlocker). */
		long aiWaitMs = 10 * 60_000L;
		int maxAttemptsPerQuest = 3;
	}

	static final class Item {
		String id = UUID.randomUUID().toString();
		String quest = "";
		ItemState state = ItemState.PENDING;
		String reason = "";
		int attempts;
		int recoveries;
		boolean needsAi;
		String blockerKind = "";
		String blockerDetail = "";
		long createdAt;
		long startedAt;
		long finishedAt;
		int startStage = -1;
		int endStage = -1;
		String recording = "";
		String report = "";
		boolean verified;
		/** Counts per "<stepSignature>|<kind>" so one blocker cannot be retried forever. */
		Map<String, Integer> recoveryCounts = new LinkedHashMap<>();
		List<String> notes = new ArrayList<>();
	}

	static final class Queue {
		String id = "";
		String requestId = "";
		QueueState state = QueueState.IDLE;
		String reason = "";
		String account = "";
		String character = "";
		Options options = new Options();
		List<Item> items = new ArrayList<>();
		long createdAt;
		long updatedAt;
		int completedCount;
	}

	private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
	private static final Gson LINE = new Gson();
	private static final int MAX_NOTES = 25;

	private final Path file;
	private final Path historyFile;
	private final LongSupplier clock;
	private final UnaryOperator<String> canonical;
	private Queue queue;
	private boolean restoredAfterRestart;

	QuestLabQueue(Path file, Path historyFile, UnaryOperator<String> canonical, LongSupplier clock) {
		this.file = file;
		this.historyFile = historyFile;
		this.canonical = canonical;
		this.clock = clock;
		load();
	}

	QuestLabQueue(Path file, Path historyFile, UnaryOperator<String> canonical) {
		this(file, historyFile, canonical, System::currentTimeMillis);
	}

	private void load() {
		if (!Files.isRegularFile(file)) {
			return;
		}
		try {
			Queue q = GSON.fromJson(Files.readString(file, StandardCharsets.UTF_8), Queue.class);
			if (q == null || q.items == null) {
				throw new IOException("empty queue journal");
			}
			if (q.options == null) q.options = new Options();
			if (q.state == null) q.state = QueueState.IDLE;
			for (Item it : q.items) {
				if (it.state == null) it.state = ItemState.PENDING;
				if (it.recoveryCounts == null) it.recoveryCounts = new LinkedHashMap<>();
				if (it.notes == null) it.notes = new ArrayList<>();
				if (it.state.inFlight()) {
					it.state = ItemState.RECONCILE;
					it.reason = "Client or plugin restarted mid-quest; live quest state must be reconciled. No input is replayed.";
					restoredAfterRestart = true;
				}
			}
			queue = q;
			if (restoredAfterRestart) {
				persist();
			}
		} catch (IOException | RuntimeException e) {
			try {
				Path bad = file.resolveSibling(file.getFileName() + ".corrupt-" + clock.getAsLong());
				Files.move(file, bad, StandardCopyOption.REPLACE_EXISTING);
			} catch (IOException ignored) {
				// Preserved best-effort; a corrupt journal must never block a fresh start.
			}
			queue = null;
		}
	}

	boolean restoredAfterRestart() {
		return restoredAfterRestart;
	}

	synchronized Queue queue() {
		return queue;
	}

	synchronized boolean active() {
		return queue != null && (queue.state == QueueState.RUNNING || queue.state == QueueState.ATTENTION);
	}

	// ── mutations ───────────────────────────────────────────────────────────

	/** Start (or idempotently re-report) a queue. Unknown quest names are rejected, duplicates dropped. */
	synchronized Map<String, Object> start(List<String> names, Options options, String requestId, String account, String character) {
		if (requestId != null && !requestId.isBlank() && queue != null && requestId.equals(queue.requestId)) {
			return status(true);
		}
		if (queue != null && (queue.state == QueueState.RUNNING || queue.state == QueueState.PAUSED || queue.state == QueueState.ATTENTION)) {
			return fail("QUEUE_BUSY", "a queue is already " + queue.state + "; stop it or use quest_queue_add");
		}
		List<String> rejected = new ArrayList<>();
		List<Item> items = new ArrayList<>();
		java.util.Set<String> seen = new java.util.HashSet<>();
		long now = clock.getAsLong();
		for (String n : names) {
			String c = canonical.apply(n);
			if (c == null) {
				rejected.add(n);
				continue;
			}
			if (seen.add(c.toLowerCase(Locale.ROOT))) {
				Item it = new Item();
				it.quest = c;
				it.createdAt = now;
				items.add(it);
			}
		}
		if (items.isEmpty()) {
			Map<String, Object> m = fail("NO_VALID_QUESTS", "none of the requested quests is a known Quest Helper quest");
			m.put("rejected", rejected);
			return m;
		}
		Queue q = new Queue();
		q.id = "queue-" + UUID.randomUUID();
		q.requestId = requestId == null ? "" : requestId;
		q.options = options == null ? new Options() : options;
		q.items = items;
		q.account = account;
		q.character = character;
		q.state = QueueState.RUNNING;
		q.createdAt = now;
		q.updatedAt = now;
		queue = q;
		persist();
		Map<String, Object> m = status(true);
		if (!rejected.isEmpty()) m.put("rejected", rejected);
		return m;
	}

	synchronized Map<String, Object> add(List<String> names, int position) {
		if (queue == null) return fail("NO_QUEUE", "start a queue first");
		List<String> rejected = new ArrayList<>();
		List<String> duplicate = new ArrayList<>();
		int at = position < 0 || position > queue.items.size() ? queue.items.size() : position;
		for (String n : names) {
			String c = canonical.apply(n);
			if (c == null) {
				rejected.add(n);
				continue;
			}
			Item existing = find(c);
			if (existing != null && existing.state != ItemState.SKIPPED && existing.state != ItemState.FAILED && existing.state != ItemState.BLOCKED) {
				duplicate.add(c);
				continue;
			}
			if (existing != null) {
				queue.items.remove(existing);
			}
			Item it = new Item();
			it.quest = c;
			it.createdAt = clock.getAsLong();
			queue.items.add(Math.min(at, queue.items.size()), it);
			at++;
		}
		if (queue.state == QueueState.FINISHED) {
			queue.state = QueueState.RUNNING;
			queue.reason = "";
		}
		persist();
		Map<String, Object> m = status(false);
		if (!rejected.isEmpty()) m.put("rejected", rejected);
		if (!duplicate.isEmpty()) m.put("alreadyQueued", duplicate);
		return m;
	}

	synchronized Map<String, Object> remove(String quest) {
		Item it = find(quest);
		if (it == null) return fail("NOT_FOUND", "no such quest in the queue: " + quest);
		if (it.state.inFlight()) return fail("IN_FLIGHT", it.quest + " is running; skip or stop it first");
		queue.items.remove(it);
		persist();
		return status(false);
	}

	synchronized Map<String, Object> reorder(String quest, int newIndex) {
		Item it = find(quest);
		if (it == null) return fail("NOT_FOUND", "no such quest in the queue: " + quest);
		if (it.state.inFlight() || it.state.terminal()) return fail("NOT_MOVABLE", it.quest + " is " + it.state + " and cannot be moved");
		queue.items.remove(it);
		int idx = Math.max(0, Math.min(newIndex, queue.items.size()));
		queue.items.add(idx, it);
		persist();
		return status(false);
	}

	synchronized Map<String, Object> skip(String quest, String why) {
		Item it = quest == null || quest.isBlank() ? current() : find(quest);
		if (it == null) return fail("NOT_FOUND", "nothing to skip");
		if (it.state == ItemState.COMPLETED) return fail("ALREADY_DONE", it.quest + " is already completed");
		finish(it, ItemState.SKIPPED, why == null || why.isBlank() ? "skipped by request" : why);
		return status(false);
	}

	synchronized Map<String, Object> retry(String quest) {
		Item it = find(quest);
		if (it == null) return fail("NOT_FOUND", "no such quest in the queue: " + quest);
		if (!it.state.terminal() && it.state != ItemState.NEEDS_AI) return fail("NOT_RETRYABLE", it.quest + " is " + it.state);
		if (it.state == ItemState.COMPLETED) return fail("ALREADY_DONE", it.quest + " is already completed");
		it.state = ItemState.PENDING;
		it.reason = "retry requested";
		it.needsAi = false;
		it.blockerKind = "";
		it.blockerDetail = "";
		it.finishedAt = 0;
		it.recoveryCounts.clear();
		if (queue.state == QueueState.FINISHED || queue.state == QueueState.STOPPED) {
			queue.state = QueueState.RUNNING;
			queue.reason = "";
		}
		persist();
		return status(false);
	}

	synchronized Map<String, Object> pause(String why) {
		if (queue == null) return fail("NO_QUEUE", "no queue");
		if (queue.state == QueueState.RUNNING || queue.state == QueueState.ATTENTION) {
			queue.state = QueueState.PAUSED;
			queue.reason = why == null ? "paused" : why;
			persist();
		}
		return status(false);
	}

	synchronized Map<String, Object> resume() {
		if (queue == null) return fail("NO_QUEUE", "no queue");
		if (queue.state == QueueState.PAUSED || queue.state == QueueState.ATTENTION || queue.state == QueueState.STOPPED) {
			queue.state = QueueState.RUNNING;
			queue.reason = "";
			persist();
		}
		return status(false);
	}

	synchronized Map<String, Object> stop(String why) {
		if (queue == null) return fail("NO_QUEUE", "no queue");
		if (queue.state != QueueState.FINISHED && queue.state != QueueState.STOPPED) {
			queue.state = QueueState.STOPPED;
			queue.reason = why == null ? "stopped" : why;
			for (Item it : queue.items) {
				if (it.state.inFlight() || it.state == ItemState.RECONCILE) {
					it.state = ItemState.PENDING;
					it.reason = "queue stopped; will re-derive from live state";
					it.needsAi = false;
				}
			}
			persist();
		}
		return status(false);
	}

	synchronized void attention(String why) {
		if (queue != null && queue.state == QueueState.RUNNING) {
			queue.state = QueueState.ATTENTION;
			queue.reason = why;
			persist();
		}
	}

	synchronized void running() {
		if (queue != null && queue.state == QueueState.ATTENTION) {
			queue.state = QueueState.RUNNING;
			queue.reason = "";
			persist();
		}
	}

	synchronized void finishQueue(String why) {
		if (queue != null && queue.state != QueueState.FINISHED) {
			queue.state = QueueState.FINISHED;
			queue.reason = why;
			persist();
		}
	}

	// ── item transitions (supervisor) ───────────────────────────────────────

	synchronized Item current() {
		if (queue == null) return null;
		for (Item it : queue.items) {
			if (it.state.inFlight() || it.state == ItemState.RECONCILE) {
				return it;
			}
		}
		return null;
	}

	synchronized Item nextPending() {
		if (queue == null) return null;
		for (Item it : queue.items) {
			if (it.state == ItemState.PENDING) {
				return it;
			}
		}
		return null;
	}

	synchronized Item find(String quest) {
		if (queue == null || quest == null) return null;
		String c = canonical.apply(quest);
		String key = (c == null ? quest : c).toLowerCase(Locale.ROOT);
		for (Item it : queue.items) {
			if (it.quest.toLowerCase(Locale.ROOT).equals(key) || it.id.equals(quest)) {
				return it;
			}
		}
		return null;
	}

	synchronized void move(Item it, ItemState state, String reason) {
		it.state = state;
		it.reason = reason == null ? "" : reason;
		if (state == ItemState.STARTING && it.startedAt == 0) {
			it.startedAt = clock.getAsLong();
		}
		persist();
	}

	synchronized void note(Item it, String note) {
		it.notes.add(clock.getAsLong() + " " + note);
		while (it.notes.size() > MAX_NOTES) {
			it.notes.remove(0);
		}
		persist();
	}

	synchronized void finish(Item it, ItemState terminal, String reason) {
		it.state = terminal;
		it.reason = reason == null ? "" : reason;
		it.finishedAt = clock.getAsLong();
		it.needsAi = false;
		if (terminal == ItemState.COMPLETED) {
			it.verified = true;
			queue.completedCount++;
		}
		persist();
		appendHistory(it);
	}

	synchronized void persist() {
		if (queue == null) return;
		queue.updatedAt = clock.getAsLong();
		try {
			Files.createDirectories(file.getParent());
			Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
			Files.writeString(tmp, GSON.toJson(queue), StandardCharsets.UTF_8);
			try {
				Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
			} catch (java.nio.file.AtomicMoveNotSupportedException e) {
				Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
			}
		} catch (IOException e) {
			throw new IllegalStateException("Cannot persist quest queue journal", e);
		}
	}

	private void appendHistory(Item it) {
		try {
			Files.createDirectories(historyFile.getParent());
			Map<String, Object> m = new LinkedHashMap<>();
			m.put("at", clock.getAsLong());
			m.put("queue", queue.id);
			m.put("quest", it.quest);
			m.put("state", it.state.name());
			m.put("verified", it.verified);
			m.put("reason", it.reason);
			m.put("attempts", it.attempts);
			m.put("recoveries", it.recoveries);
			m.put("startedAt", it.startedAt);
			m.put("finishedAt", it.finishedAt);
			m.put("recording", it.recording);
			m.put("report", it.report);
			m.put("blocker", it.blockerKind);
			Files.writeString(historyFile, LINE.toJson(m) + "\n", StandardCharsets.UTF_8,
					StandardOpenOption.CREATE, StandardOpenOption.APPEND);
		} catch (IOException ignored) {
			// History is an aid; losing a line must not stop the queue.
		}
	}

	List<Map<String, Object>> history(int limit) {
		List<Map<String, Object>> out = new ArrayList<>();
		try {
			if (!Files.isRegularFile(historyFile)) return out;
			List<String> lines = Files.readAllLines(historyFile, StandardCharsets.UTF_8);
			for (int i = lines.size() - 1; i >= 0 && out.size() < Math.max(1, limit); i--) {
				try {
					@SuppressWarnings("unchecked") Map<String, Object> m = LINE.fromJson(lines.get(i), Map.class);
					if (m != null) out.add(m);
				} catch (RuntimeException ignored) {
					// Skip a damaged line.
				}
			}
		} catch (IOException ignored) {
			// Empty history on read failure.
		}
		return out;
	}

	// ── views ───────────────────────────────────────────────────────────────

	synchronized Map<String, Object> status(boolean includeOptions) {
		Map<String, Object> m = new LinkedHashMap<>();
		m.put("success", true);
		if (queue == null) {
			m.put("state", "IDLE");
			m.put("items", new ArrayList<>());
			m.put("completed", 0);
			return m;
		}
		m.put("id", queue.id);
		m.put("state", queue.state.name());
		m.put("reason", queue.reason);
		m.put("account", queue.account);
		m.put("character", queue.character);
		m.put("completed", queue.completedCount);
		m.put("total", queue.items.size());
		List<Object> items = new ArrayList<>();
		int idx = 0;
		for (Item it : queue.items) {
			Map<String, Object> i = new LinkedHashMap<>();
			i.put("index", idx++);
			i.put("quest", it.quest);
			i.put("state", it.state.name());
			i.put("reason", it.reason);
			i.put("attempts", it.attempts);
			i.put("recoveries", it.recoveries);
			i.put("verified", it.verified);
			if (it.needsAi) i.put("needsAi", true);
			if (!it.blockerKind.isEmpty()) i.put("blocker", it.blockerKind);
			if (!it.report.isEmpty()) i.put("report", it.report);
			if (!it.recording.isEmpty()) i.put("recording", it.recording);
			items.add(i);
		}
		m.put("items", items);
		if (includeOptions) {
			Map<String, Object> o = new LinkedHashMap<>();
			o.put("driver", queue.options.driver);
			o.put("autoPrepare", queue.options.autoPrepare);
			o.put("autoRecover", queue.options.autoRecover);
			o.put("recordEachQuest", queue.options.recordEachQuest);
			o.put("hardcoreSafety", queue.options.hardcoreSafety);
			o.put("continueOnRecoverableBlocker", queue.options.continueOnRecoverableBlocker);
			o.put("autoPrereqs", queue.options.autoPrereqs);
			o.put("allowCombat", queue.options.allowCombat);
			m.put("options", o);
		}
		return m;
	}

	static Map<String, Object> fail(String code, String message) {
		Map<String, Object> m = new LinkedHashMap<>();
		m.put("success", false);
		m.put("code", code);
		m.put("message", code + ": " + message);
		return m;
	}
}
