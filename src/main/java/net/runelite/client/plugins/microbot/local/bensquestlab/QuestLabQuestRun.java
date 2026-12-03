package net.runelite.client.plugins.microbot.local.bensquestlab;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/** One durable, account/character-pinned quest run. Only the script loop calls tick; HTTP never drives input. */
final class QuestLabQuestRun {
	interface Driver {
		String refusal(String account, String character);
		boolean busy();
		void start(String quest);
		void stop(String reason);
		Progress progress(String quest);
	}

	static final class Progress {
		boolean active;
		boolean blocked;
		boolean completed;
		int stage = -1;
		int actions;
		String step = "";
		String reason = "";
		String token = "";
		boolean requirementsMet;
	}

	private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
	private final Path file;
	private final Driver driver;
	private Record run;
	private volatile boolean active;

	private static final class Record {
		String id;
		String requestId;
		String account;
		String character;
		String quest;
		String state;
		String reason = "";
		String step = "";
		String checkpointToken = "";
		int stage = -1;
		int actions;
		long createdAt;
		long startedAt;
		long updatedAt;
		long finishedAt;
	}

	QuestLabQuestRun(Path file, Driver driver) {
		this.file = file;
		this.driver = driver;
		if (Files.exists(file)) {
			try {
				run = GSON.fromJson(Files.readString(file), Record.class);
				if (run == null || run.id == null || run.state == null || run.quest == null) {
					throw new IOException("Invalid quest run journal");
				}
				if ("QUEUED".equals(run.state) || "RUNNING".equals(run.state)) {
					terminal("INTERRUPTED", "Client/plugin restarted; inspect state and explicitly start again. No input was replayed.");
				}
			} catch (IOException | RuntimeException e) {
				throw new IllegalStateException("Cannot recover quest run journal; preserved at " + file, e);
			}
		}
	}

	boolean active() { return active; }

	synchronized Map<String, Object> start(String quest, String account, String character, String requestId) {
		if (quest == null || quest.isBlank() || character == null || character.isBlank()) {
			return QuestLabApi.msg(false, "Quest and verified character are required");
		}
		if (run != null && requestId != null && !requestId.isBlank() && requestId.equals(run.requestId)) {
			return matches(quest, account, character) ? status(run.id)
					: QuestLabApi.msg(false, "REQUEST_CONFLICT: requestId already belongs to another quest or identity");
		}
		if (active) {
			return matches(quest, account, character) ? status(run.id)
					: QuestLabApi.msg(false, "QUEST_RUN_BUSY: stop the current quest run first");
		}
		String refusal = driver.refusal(account, character);
		if (refusal != null) return QuestLabApi.msg(false, refusal);
		if (driver.busy()) return QuestLabApi.msg(false, "DRIVER_BUSY: stop existing automation/jobs before quest_run");
		Record previous = run;
		run = new Record();
		run.id = "quest-" + UUID.randomUUID();
		run.requestId = requestId == null ? "" : requestId;
		run.quest = quest;
		run.account = account;
		run.character = character;
		run.state = "QUEUED";
		run.createdAt = System.currentTimeMillis();
		try { save(); } catch (RuntimeException e) { run = previous; throw e; }
		active = true;
		return status(run.id);
	}

	private boolean matches(String quest, String account, String character) {
		return Objects.equals(run.quest, quest) && Objects.equals(run.account, account) && Objects.equals(run.character, character);
	}

	/** Runs even while logged out, so disconnects cannot leave a live run silently waiting to act on another character. */
	synchronized void tick() {
		if (!active) return;
		try {
			String refusal = driver.refusal(run.account, run.character);
			if (refusal != null) { end("BLOCKED", refusal); return; }
			if ("QUEUED".equals(run.state)) {
				if (driver.busy()) { end("BLOCKED", "DRIVER_BUSY: another input driver started"); return; }
				run.state = "RUNNING";
				run.startedAt = System.currentTimeMillis();
				save(); // Durable before dispatch; crash recovery never retries this input.
				driver.start(run.quest);
			}
			Progress p = driver.progress(run.quest);
			boolean changed = run.stage != p.stage || run.actions != p.actions || !Objects.equals(run.step, p.step) || !Objects.equals(run.checkpointToken, p.token);
			run.stage = p.stage;
			run.actions = p.actions;
			run.step = p.step;
			run.checkpointToken = p.token;
			if (p.completed) { end("COMPLETED", "Observed quest state FINISHED"); return; }
			if (p.blocked) { end("BLOCKED", p.reason); return; }
			if (!p.active) { end("FAILED", p.reason.isBlank() ? "Quest driver did not start or stopped without completion evidence" : p.reason); return; }
			if (changed) save();
		} catch (RuntimeException e) {
			active = false;
			driver.stop("Quest run failed; inspect journal and client state");
			run.state = "FAILED";
			run.reason = "Quest run exception: " + e.getClass().getSimpleName();
			run.finishedAt = System.currentTimeMillis();
			save();
		}
	}

	synchronized Map<String, Object> stop(String id) {
		if (run == null || id != null && !id.isBlank() && !id.equals(run.id)) return QuestLabApi.msg(false, "QUEST_RUN_NOT_FOUND");
		if (active) end("STOPPED", "Stopped by user; already-dispatched input cannot be undone");
		return status(run.id);
	}

	synchronized Map<String, Object> pause(String id) {
		if (run == null || id != null && !id.isBlank() && !id.equals(run.id)) return QuestLabApi.msg(false, "QUEST_RUN_NOT_FOUND");
		if (active) end("PAUSED", "Paused by user; state reconciliation is required before resume");
		return status(run.id);
	}

	synchronized Map<String, Object> resume(String id, String account, String character) {
		if (run == null || id == null || !id.equals(run.id)) return QuestLabApi.msg(false, "QUEST_RUN_NOT_FOUND");
		if (!matches(run.quest, account, character)) return QuestLabApi.msg(false, "ACCOUNT_MISMATCH: cannot resume on a different character");
		String refusal = driver.refusal(account, character);
		if (refusal != null) return QuestLabApi.msg(false, refusal);
		if (active || "COMPLETED".equals(run.state)) return status(id);
		if (driver.busy()) return QuestLabApi.msg(false, "DRIVER_BUSY");
		Progress observed = driver.progress(run.quest);
		if (observed.completed) { terminal("COMPLETED", "Observed quest state FINISHED during reconciliation"); return status(id); }
		boolean changed = observed.stage >= 0 && run.stage >= 0 && observed.stage > run.stage
				|| observed.token != null && !observed.token.isEmpty() && run.checkpointToken != null && !run.checkpointToken.isEmpty()
				&& !observed.token.equals(run.checkpointToken);
		boolean suppliesResolved = run.reason.toLowerCase(java.util.Locale.ROOT).contains("missing") && observed.requirementsMet
				&& observed.token != null && !observed.token.isEmpty() && observed.token.equals(run.checkpointToken);
		if (run.startedAt != 0 && !changed && !suppliesResolved) return QuestLabApi.msg(false,
				"STATE_UNCHANGED: no verified quest/guide advance or resolved supply blocker; uncertain input was not replayed");
		run.state = "QUEUED"; run.reason = "Resuming from reconciled live state, not replaying checkpoint input"; run.finishedAt = 0;
		save(); active = true;
		return status(id);
	}

	synchronized void interrupt(String reason) {
		if (active) end("INTERRUPTED", reason);
	}

	private void end(String state, String reason) {
		active = false;
		driver.stop(reason);
		terminal(state, reason);
	}

	private void terminal(String state, String reason) {
		run.state = state;
		run.reason = reason;
		run.finishedAt = System.currentTimeMillis();
		save();
	}

	synchronized Map<String, Object> status(String id) {
		if (run == null) return id != null && !id.isBlank() ? QuestLabApi.msg(false, "QUEST_RUN_NOT_FOUND")
				: Map.of("success", true, "state", "IDLE", "active", false, "verified", false);
		if (id != null && !id.isBlank() && !id.equals(run.id)) return QuestLabApi.msg(false, "QUEST_RUN_NOT_FOUND");
		Map<String, Object> m = new LinkedHashMap<>();
		m.put("success", true);
		m.put("id", run.id);
		m.put("kind", "quest_run");
		m.put("quest", run.quest);
		m.put("account", run.account);
		m.put("character", run.character);
		m.put("state", run.state);
		m.put("active", active);
		m.put("verified", "COMPLETED".equals(run.state));
		m.put("reason", run.reason);
		m.put("step", run.step);
		m.put("stage", run.stage);
		m.put("actions", run.actions);
		m.put("createdAt", run.createdAt);
		m.put("startedAt", run.startedAt);
		m.put("updatedAt", run.updatedAt);
		m.put("finishedAt", run.finishedAt);
		m.put("hint", "Poll quest_status; only COMPLETED with verified=true means the quest is finished. BLOCKED requires inspection. Restarts never auto-resume.");
		return m;
	}

	private void save() {
		run.updatedAt = System.currentTimeMillis();
		try {
			Files.createDirectories(file.getParent());
			Path temp = file.resolveSibling(file.getFileName() + ".tmp");
			Files.writeString(temp, GSON.toJson(run), StandardCharsets.UTF_8);
			Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
		} catch (IOException e) {
			throw new IllegalStateException("Cannot persist quest run journal", e);
		}
	}
}
