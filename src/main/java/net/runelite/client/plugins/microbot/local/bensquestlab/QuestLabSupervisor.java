package net.runelite.client.plugins.microbot.local.bensquestlab;

import com.google.gson.Gson;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import net.runelite.client.plugins.microbot.local.bensquestlab.QuestLabDriverOwner.Owner;
import net.runelite.client.plugins.microbot.local.bensquestlab.QuestLabQueue.Item;
import net.runelite.client.plugins.microbot.local.bensquestlab.QuestLabQueue.ItemState;
import net.runelite.client.plugins.microbot.local.bensquestlab.QuestLabQueue.QueueState;
import net.runelite.client.plugins.microbot.local.bensquestlab.QuestLabRecovery.Action;
import net.runelite.client.plugins.microbot.local.bensquestlab.QuestLabRecovery.Outcome;
import net.runelite.client.plugins.microbot.local.bensquestlab.QuestLabWatchdog.Kind;
import net.runelite.client.plugins.microbot.local.bensquestlab.QuestLabWatchdog.Verdict;

/**
 * Local quest supervisor. Quest Helper's own autopilot does the questing; this class decides which quest is next,
 * prepares it, starts it, watches it, recovers it, verifies completion and moves on, all without the AI polling. Every
 * step is one bounded, non-blocking unit per tick and every claim is checked against live state: an action that was
 * merely dispatched is never reported as done.
 */
final class QuestLabSupervisor {
	// ── the game, as the supervisor sees it ─────────────────────────────────

	static final class Live {
		String state = "UNKNOWN";
		int stage = -1;

		boolean finished() {
			return "FINISHED".equals(state);
		}
	}

	static final class Readiness {
		boolean known;
		String difficulty = "";
		String length = "";
		boolean wikiKnown;
		List<String> unmetQuests = new ArrayList<>();
		List<String> unmetSkills = new ArrayList<>();
		List<String> unmetOther = new ArrayList<>();
		List<String> missingItems = new ArrayList<>();
		/** Wiki "recommended" lines: food, armour and the fast-travel options worth carrying. */
		List<String> recommended = new ArrayList<>();
		/** False when a missing item can neither be taken from the bank nor bought on this account. */
		boolean obtainable = true;
		List<String> kills = new ArrayList<>();
		String note = "";
	}

	static final class Autopilot {
		boolean questHelperActive;
		boolean enabled;
		boolean alive;
		String selected = "";
		String blockedReason = "";
		String objective = "";
	}

	interface Host {
		long now();

		/** null when this client may act on the bound character right now; otherwise a structured refusal. */
		String refusal();

		boolean loggedIn();

		String character();

		boolean hardcore();

		boolean ironFamily();

		String canonical(String name);

		Live live(String quest);

		Readiness readiness(String quest);

		Autopilot autopilot();

		/** Switch Quest Helper's autopilot and return true only once the new state is observed. */
		boolean setAutopilot(boolean on);

		/** Select the quest in Quest Helper and return true only once Quest Helper reports it selected. */
		boolean select(String quest);

		void configureObtain(boolean allowBankAndGe);

		boolean closeCompletionInterface();

		boolean recording();

		String startRecording(String quest);

		String stopRecording();

		QuestLabWatchdog.Sample sample(String quest, boolean autopilotWanted);

		QuestLabSafety.Input safety();

		void eat();

		Map<String, Integer> inventoryCounts();

		/** Poll-able: dispatches on first call, then reports WORKING until the observed outcome is known. */
		Outcome perform(Action action, String quest);

		void cancelPerform();

		/** Cancel jobs, the guided quest run and dialogue input so only one driver remains. */
		boolean quiesceOtherDrivers();

		List<QuestLabQuestPicker.Candidate> candidates();

		int[] position();

		Map<String, Object> world();

		void marker(String note);

		void log(String msg);

		/** Observed navigation state for the current step (null when unavailable). */
		default QuestLabNav.Snapshot nav(String quest) {
			return null;
		}

		default QuestLabNav.Snapshot lastNav() {
			return null;
		}

		/** Recommended dialogue action with its source (null when unavailable). */
		default QuestLabDialogue.Advice dialogueAdvice(String quest) {
			return null;
		}

		default QuestLabDialogue.Advice lastDialogueAdvice() {
			return null;
		}

		/** Eat, escape or walk away from danger. */
		default Outcome retreat() {
			return Outcome.FAILED;
		}
	}

	static final class Settings {
		long tickMs = 1_000;
		long startGraceMs = 45_000;
		long phaseTimeoutMs = 60_000;
		int phaseRetries = 3;
		long recoverySettleMs = 8_000;
		long actionTimeoutMs = 25_000;
		int maxBlockerPasses = 2;
		int maxRecoveriesPerQuest = 15;
		int completionConfirmations = 2;
		long eatEveryMs = 4_000;
	}

	private enum Phase { OWN, CLOSE, RECORD, SELECT, AUTOPILOT, VERIFY }

	private static final class RunState {
		QuestLabKnowledge.Run stats = new QuestLabKnowledge.Run();
		Phase phase = Phase.OWN;
		int phaseTries;
		long phaseSince;
		long phaseEnteredAt;
		int completeSeen;
		long lastTickAt;
		Kind kind = Kind.NONE;
		String blockerKey = "";
		Map<String, Map<Action, Outcome>> tried = new HashMap<>();
		Action current;
		long actionStartedAt;
		Action pendingEffectAction;
		String pendingEffectKey = "";
		long pendingEffectAt;
		long lastEatAt;
		long aiWaitingSince;
		Map<String, Integer> startInventory = new HashMap<>();
		int[] lastTile;
		String lastAction = "";
		int closeTries;
		boolean skipRecording;
		boolean pausedByQueue;
		Verdict lastVerdict;
		long startedAutopilotAt;
		String sessionDir = "";
	}

	private static final Gson GSON = new Gson();

	private final Host host;
	private final QuestLabQueue queue;
	private final QuestLabDriverOwner owner;
	private final QuestLabWatchdog watchdog;
	private final QuestLabKnowledge knowledge;
	private final Settings cfg;
	private RunState run;
	private long lastTick;
	private String waitingFor = "";
	private long lastChangeAt;

	QuestLabSupervisor(Host host, QuestLabQueue queue, QuestLabKnowledge knowledge, QuestLabWatchdog watchdog, Settings cfg) {
		this.host = host;
		this.queue = queue;
		this.knowledge = knowledge;
		this.watchdog = watchdog;
		this.cfg = cfg;
		this.owner = new QuestLabDriverOwner(this::quiesce, host::now, QuestLabDriverOwner.DEFAULT_LEASE_MS);
	}

	QuestLabDriverOwner owner() {
		return owner;
	}

	QuestLabQueue queue() {
		return queue;
	}

	private boolean quiesce(Owner o) {
		switch (o) {
			case QUEST_HELPER_AUTOPILOT:
				return host.setAutopilot(false);
			case GUIDED:
				return host.quiesceOtherDrivers();
			case MANUAL:
				return false;
			case AI_INTERVENTION:
			case RECOVERY:
				host.cancelPerform();
				return true;
			default:
				return true;
		}
	}

	// ── tick ────────────────────────────────────────────────────────────────

	/** Called from the script loop. Never blocks on a job; never throws. */
	synchronized void tick() {
		try {
			long now = host.now();
			if (lastTick != 0 && now - lastTick < cfg.tickMs) {
				return;
			}
			lastTick = now;
			doTick(now);
		} catch (RuntimeException e) {
			host.log("supervisor tick error: " + e.getClass().getSimpleName() + ": " + e.getMessage());
		}
	}

	private void doTick(long now) {
		QuestLabQueue.Queue q = queue.queue();
		if (q == null) {
			return;
		}
		if (q.state == QueueState.PAUSED || q.state == QueueState.STOPPED || q.state == QueueState.FINISHED || q.state == QueueState.IDLE) {
			applyQueuePause(q);
			return;
		}
		if (run != null) {
			run.pausedByQueue = false;
		}
		if (owner.isEmergency()) {
			queue.pause("EMERGENCY_STOP latched: " + owner.snapshot().get("reason"));
			return;
		}
		String refusal = host.refusal();
		if (refusal != null) {
			handleRefusal(q, refusal, now);
			return;
		}
		if (waitingFor.startsWith("login")) {
			waitingFor = "";
			watchdog.reset(now);
		}
		if (!q.character.isEmpty() && !q.character.equals(host.character())) {
			queue.pause("ACCOUNT_MISMATCH: queue is pinned to " + q.character + " but " + host.character() + " is logged in");
			return;
		}
		Owner who = owner.owner();
		if (who == Owner.AI_INTERVENTION || who == Owner.MANUAL) {
			if (owner.leaseExpired()) {
				owner.release(who, "lease expired");
			} else {
				return;
			}
		}
		Item it = queue.current();
		if (it == null) {
			it = queue.nextPending();
			if (it == null) {
				finishQueue(q);
				return;
			}
			begin(it, now);
			return;
		}
		if (run == null && it.state != ItemState.RECONCILE && it.state != ItemState.NEEDS_AI && it.state != ItemState.PREPARING) {
			// In-memory run state is gone (stop, skip or restart): re-derive from the live journal, never replay.
			queue.move(it, ItemState.RECONCILE, "run state lost; reconciling from live quest state");
		}
		if (run == null && it.state == ItemState.PREPARING) {
			queue.move(it, ItemState.PENDING, "preparation interrupted");
			return;
		}
		switch (it.state) {
			case RECONCILE:
				reconcile(it, now);
				break;
			case PREPARING:
				prepare(it, now);
				break;
			case STARTING:
				starting(it, now);
				break;
			case RUNNING:
				monitor(it, now);
				break;
			case RECOVERING:
				recover(it, now);
				break;
			case NEEDS_AI:
				waitForAi(it, now);
				break;
			case COMPLETING:
				completing(it, now);
				break;
			default:
				break;
		}
	}

	private void handleRefusal(QuestLabQueue.Queue q, String refusal, long now) {
		if (refusal.startsWith("NOT_LOGGED_IN")) {
			waitingFor = "login: " + refusal;
			return;
		}
		if (refusal.startsWith("EMERGENCY")) {
			owner.emergencyStop(refusal);
		}
		// Anything else (wrong character, unbound, permissions revoked) must not act: stop the driver and hold the queue.
		quiesce(Owner.QUEST_HELPER_AUTOPILOT);
		owner.release(owner.owner(), refusal);
		queue.pause(refusal);
	}

	private void applyQueuePause(QuestLabQueue.Queue q) {
		if (run != null && !run.pausedByQueue && owner.owner() == Owner.QUEST_HELPER_AUTOPILOT) {
			if (host.setAutopilot(false)) {
				owner.release(Owner.QUEST_HELPER_AUTOPILOT, "queue " + q.state);
				run.pausedByQueue = true;
				Item it = queue.current();
				if (it != null && (it.state == ItemState.RUNNING || it.state == ItemState.RECOVERING)) {
					queue.move(it, ItemState.STARTING, "resuming after pause: re-select and re-enable autopilot");
					run.phase = Phase.SELECT;
					run.phaseTries = 0;
					run.skipRecording = true;
				}
			}
		}
	}

	private void finishQueue(QuestLabQueue.Queue q) {
		boolean blocked = false;
		for (Item x : q.items) {
			if (x.state == ItemState.BLOCKED || x.state == ItemState.FAILED) blocked = true;
		}
		owner.release(owner.owner(), "queue finished");
		queue.finishQueue(blocked ? "finished with blocked quests" : "all quests handled");
	}

	// ── begin / prepare ─────────────────────────────────────────────────────

	private void begin(Item it, long now) {
		it.attempts++;
		QuestLabQueue.Options o = queue.queue().options;
		if (it.attempts > o.maxAttemptsPerQuest) {
			queue.finish(it, ItemState.BLOCKED, "gave up after " + (it.attempts - 1) + " attempts");
			return;
		}
		run = new RunState();
		run.stats.quest = it.quest;
		run.stats.account = queue.queue().account;
		run.stats.character = host.character();
		run.stats.startedAt = now;
		run.phaseEnteredAt = now;
		run.lastTickAt = now;
		queue.move(it, ItemState.PREPARING, "checking live quest state and requirements");
	}

	private void prepare(Item it, long now) {
		QuestLabQueue.Options o = queue.queue().options;
		Live live = host.live(it.quest);
		if (live.finished()) {
			queue.finish(it, ItemState.SKIPPED, "already completed (live quest journal)");
			return;
		}
		it.startStage = live.stage;
		run.stats.startStage = live.stage;
		Readiness r = host.readiness(it.quest);
		if (!r.known) {
			queue.finish(it, ItemState.BLOCKED, "cannot verify requirements for " + it.quest + " (" + r.note + ")");
			knowledge.record("BLOCKER", it.quest, "REQUIREMENTS_UNKNOWN", r.note, "BLOCKED");
			return;
		}
		if (o.hardcoreSafety && host.hardcore() && !o.allowCombat) {
			QuestLabSafety.QuestFacts f = new QuestLabSafety.QuestFacts();
			f.name = it.quest;
			f.difficulty = r.difficulty;
			f.kills = r.kills;
			f.wikiKnown = r.wikiKnown;
			String why = QuestLabSafety.hardcoreRefusal(f, false, 5);
			if (why != null) {
				queue.finish(it, ItemState.SKIPPED, "hardcore safety: " + why);
				return;
			}
		}
		if (!r.unmetSkills.isEmpty()) {
			queue.finish(it, ItemState.SKIPPED, "skill requirement not met: " + r.unmetSkills.get(0));
			return;
		}
		for (String pre : r.unmetQuests) {
			String c = host.canonical(pre);
			Live pl = c == null ? null : host.live(c);
			if (pl != null && pl.finished()) {
				continue;
			}
			if (o.autoPrereqs && c != null && queue.find(c) == null) {
				int at = queue.queue().items.indexOf(it);
				queue.add(java.util.Collections.singletonList(c), at);
				queue.move(it, ItemState.PENDING, "waiting for prerequisite " + c);
				it.attempts = Math.max(0, it.attempts - 1);
				host.log("inserted prerequisite " + c + " before " + it.quest);
				return;
			}
			Item existing = c == null ? null : queue.find(c);
			if (existing != null && !existing.state.terminal()) {
				queue.move(it, ItemState.PENDING, "waiting for prerequisite " + c);
				it.attempts = Math.max(0, it.attempts - 1);
				// Re-order behind the prerequisite when it is queued later.
				int a = queue.queue().items.indexOf(it);
				int b = queue.queue().items.indexOf(existing);
				if (b > a) {
					queue.reorder(it.quest, b);
				}
				return;
			}
			queue.finish(it, ItemState.BLOCKED, "prerequisite quest not completed: " + pre);
			knowledge.record("BLOCKER", it.quest, "PREREQUISITE", pre, "BLOCKED");
			return;
		}
		if (!r.unmetOther.isEmpty()) {
			queue.finish(it, ItemState.BLOCKED, "requirement not met: " + r.unmetOther.get(0));
			knowledge.record("BLOCKER", it.quest, "REQUIREMENT", r.unmetOther.get(0), "BLOCKED");
			return;
		}
		if (o.autoPrepare) {
			if (!r.missingItems.isEmpty() && !r.obtainable) {
				queue.finish(it, ItemState.BLOCKED, "MISSING_ITEMS: " + r.missingItems + " cannot be taken from the bank or bought on this account");
				knowledge.record("BLOCKER", it.quest, "MISSING_ITEMS", String.valueOf(r.missingItems), "BLOCKED");
				return;
			}
			host.configureObtain(!host.ironFamily());
			if (!r.missingItems.isEmpty()) {
				queue.note(it, "Quest Helper will obtain: " + r.missingItems);
			}
		}
		run.startInventory = host.inventoryCounts();
		List<String> travel = travelItems(r.recommended);
		if (!travel.isEmpty()) {
			queue.note(it, "bring for travel: " + String.join(" | ", travel));
		}
		run.phase = Phase.OWN;
		run.phaseTries = 0;
		run.phaseEnteredAt = now;
		queue.move(it, ItemState.STARTING, "starting");
	}

	/** Fast-travel options from the wiki's recommended list: what a human would put in the inventory first. */
	static List<String> travelItems(List<String> recommended) {
		List<String> out = new ArrayList<>();
		if (recommended == null) {
			return out;
		}
		for (String line : recommended) {
			String t = line == null ? "" : line.trim();
			if (t.isEmpty()) {
				continue;
			}
			String l = t.toLowerCase(Locale.ROOT);
			if (l.contains("teleport") || l.contains("tablet") || l.contains("necklace") || l.contains("bracelet")
					|| l.contains("cloak") || l.contains("fairy ring") || l.contains("spirit tree") || l.contains("charter")) {
				if (!out.contains(t)) {
					out.add(t);
				}
			}
			if (out.size() >= 6) {
				break;
			}
		}
		return out;
	}

	// ── starting ────────────────────────────────────────────────────────────

	private void starting(Item it, long now) {
		QuestLabQueue.Options o = queue.queue().options;
		if (now - run.phaseEnteredAt > cfg.phaseTimeoutMs && run.phase != Phase.VERIFY) {
			escalate(it, "START_TIMEOUT", "phase " + run.phase + " did not complete in " + cfg.phaseTimeoutMs / 1000 + "s", now);
			return;
		}
		switch (run.phase) {
			case OWN: {
				Map<String, Object> r = owner.acquire(Owner.QUEST_HELPER_AUTOPILOT, "quest-queue", "starting " + it.quest);
				if (Boolean.TRUE.equals(r.get("success"))) {
					nextPhase(Phase.CLOSE, now);
				}
				return;
			}
			case CLOSE:
				if (host.closeCompletionInterface() || ++run.closeTries >= 3) {
					run.closeTries = 0;
					nextPhase(o.recordEachQuest && !run.skipRecording ? Phase.RECORD : Phase.SELECT, now);
				}
				return;
			case RECORD: {
				try {
					if (host.recording()) {
						host.stopRecording();
					}
					String s = host.startRecording(it.quest);
					if (s == null || s.isEmpty() || !host.recording()) {
						queue.note(it, "recording could not be verified active; continuing without blocking the queue");
					} else {
						it.recording = s;
						run.stats.recording = s;
						run.sessionDir = s;
					}
				} catch (RuntimeException e) {
					queue.note(it, "recording start failed: " + e.getMessage());
				}
				nextPhase(Phase.SELECT, now);
				return;
			}
			case SELECT:
				if (host.select(it.quest)) {
					nextPhase(Phase.AUTOPILOT, now);
				} else if (++run.phaseTries >= cfg.phaseRetries) {
					escalate(it, "QH_SELECT_FAILED", "Quest Helper did not report " + it.quest + " as selected", now);
				}
				return;
			case AUTOPILOT:
				if (host.setAutopilot(true)) {
					run.startedAutopilotAt = now;
					watchdog.reset(now);
					nextPhase(Phase.VERIFY, now);
				} else if (++run.phaseTries >= cfg.phaseRetries) {
					escalate(it, "AUTOPILOT_START_FAILED", "Quest Helper autopilot did not report running", now);
				}
				return;
			case VERIFY: {
				QuestLabWatchdog.Sample s = host.sample(it.quest, true);
				Verdict v = watchdog.observe(s);
				owner.touch(Owner.QUEST_HELPER_AUTOPILOT);
				Autopilot ap = host.autopilot();
				boolean started = ap.enabled && ap.alive && it.quest.equalsIgnoreCase(ap.selected)
						&& (v.sinceProgressMs < 5_000 || v.waiting || s.moving || s.animation != -1 || s.dialogueOpen
						|| !watchdog.lastProgressReason().equals("reset"));
				if (started) {
					queue.move(it, ItemState.RUNNING, "autopilot running");
					run.stats.startedAt = now;
					host.marker("queue: started " + it.quest);
				} else if (now - run.startedAutopilotAt > cfg.startGraceMs) {
					queue.move(it, ItemState.RECOVERING, "autopilot did not start producing progress");
					run.kind = Kind.AUTOPILOT_IDLE;
					run.blockerKey = "start|" + Kind.AUTOPILOT_IDLE;
					recordBlocker(it, v, now);
				}
				return;
			}
			default:
				return;
		}
	}

	private void nextPhase(Phase p, long now) {
		run.phase = p;
		run.phaseTries = 0;
		run.phaseEnteredAt = now;
	}

	// ── monitor ─────────────────────────────────────────────────────────────

	private void monitor(Item it, long now) {
		long dt = Math.max(0, now - run.lastTickAt);
		run.lastTickAt = now;
		QuestLabQueue.Options o = queue.queue().options;
		if (owner.owner() != Owner.QUEST_HELPER_AUTOPILOT) {
			Map<String, Object> r = owner.acquire(Owner.QUEST_HELPER_AUTOPILOT, "quest-queue", "monitoring " + it.quest);
			if (!Boolean.TRUE.equals(r.get("success"))) {
				return;
			}
		}
		owner.touch(Owner.QUEST_HELPER_AUTOPILOT);

		Live live = host.live(it.quest);
		run.stats.endStage = live.stage;
		if (live.finished()) {
			if (++run.completeSeen >= cfg.completionConfirmations) {
				queue.move(it, ItemState.COMPLETING, "quest FINISHED observed " + run.completeSeen + " times");
				run.stats.completionEvidence = "Quest Helper/journal state FINISHED observed " + run.completeSeen + " consecutive checks";
				run.closeTries = 0;
			}
			return;
		}
		run.completeSeen = 0;

		{
			// Wilderness and connection checks apply to every account; HP rules only when hardcore safety is on.
			QuestLabSafety.Input in = host.safety();
			in.hardcore = host.hardcore() && o.hardcoreSafety;
			QuestLabSafety.Verdict sv = QuestLabSafety.evaluate(in);
			if (sv.level == QuestLabSafety.Level.STOP) {
				host.setAutopilot(false);
				escalate(it, "SAFETY_STOP", String.join("; ", sv.reasons), now);
				return;
			}
			if (sv.level == QuestLabSafety.Level.RETREAT) {
				host.setAutopilot(false);
				Map<String, Object> ev = new LinkedHashMap<>();
				ev.put("safety", sv.toMap());
				Verdict danger = new Verdict(Kind.DANGER, false, 0, String.join("; ", sv.reasons), ev);
				run.kind = Kind.DANGER;
				run.blockerKey = "safety|DANGER";
				run.current = null;
				it.recoveryCounts.merge(run.blockerKey + "#detections", 1, Integer::sum);
				queue.move(it, ItemState.RECOVERING, "DANGER: " + String.join("; ", sv.reasons));
				recordBlocker(it, danger, now);
				return;
			}
			if (sv.level == QuestLabSafety.Level.EAT && now - run.lastEatAt >= cfg.eatEveryMs) {
				run.lastEatAt = now;
				host.eat();
			}
		}

		QuestLabWatchdog.Sample s = host.sample(it.quest, true);
		Verdict v = watchdog.observe(s);
		run.lastVerdict = v;
		accumulate(s, v, dt);
		checkPendingEffect(it, v, now);

		if (v.stalled) {
			if (run.pendingEffectAction != null) {
				settlePendingEffect(it, false, now);
			}
			run.kind = v.kind;
			run.blockerKey = s.step + "|" + v.kind;
			run.current = null;
			it.recoveryCounts.merge(run.blockerKey + "#detections", 1, Integer::sum);
			queue.move(it, ItemState.RECOVERING, v.kind + ": " + v.reason);
			recordBlocker(it, v, now);
		}
	}

	private void accumulate(QuestLabWatchdog.Sample s, Verdict v, long dt) {
		if (run.lastTile != null && s.plane == run.lastTile[2]) {
			int d = Math.max(Math.abs(s.x - run.lastTile[0]), Math.abs(s.y - run.lastTile[1]));
			if (d > 0 && d <= 40) {
				run.stats.travelTiles += d;
				run.stats.actions++;
			}
		}
		run.lastTile = new int[]{s.x, s.y, s.plane};
		if (v.sinceProgressMs > 30_000 && !v.waiting) {
			run.stats.stalledMs += dt;
		}
		if (s.moving && v.sinceProgressMs > 20_000) {
			run.stats.navigationDelayMs += dt;
		}
	}

	private void recordBlocker(Item it, Verdict v, long now) {
		Map<String, Object> b = new LinkedHashMap<>();
		b.put("at", now);
		b.put("kind", v.kind.name());
		b.put("reason", v.reason);
		b.put("evidence", v.evidence);
		run.stats.blockers.add(b);
		if (v.kind == Kind.DIALOGUE_LOOP) run.stats.dialogueLoops++;
		if (v.kind == Kind.INTERACTION_LOOP || v.kind == Kind.UNREACHABLE) run.stats.failedInteractions++;
		it.blockerKind = v.kind.name();
		it.blockerDetail = v.reason;
		knowledge.record("BLOCKER", it.quest, v.kind.name(), v.reason + " " + GSON.toJson(v.evidence), "DETECTED");
		host.marker("blocker: " + v.kind + " - " + v.reason);
	}

	private void checkPendingEffect(Item it, Verdict v, long now) {
		if (run.pendingEffectAction == null || now - run.pendingEffectAt < cfg.recoverySettleMs) {
			return;
		}
		// Only a real progress mark after the recovery counts; "nothing has stalled yet" is not evidence.
		String why = watchdog.lastProgressReason();
		boolean realProgress = !"recovery".equals(why) && !"reset".equals(why);
		settlePendingEffect(it, !v.stalled && realProgress && v.sinceProgressMs < cfg.recoverySettleMs * 3, now);
	}

	private void settlePendingEffect(Item it, boolean resolved, long now) {
		Action a = run.pendingEffectAction;
		if (a == null) {
			return;
		}
		Map<String, Object> rec = new LinkedHashMap<>();
		rec.put("at", now);
		rec.put("blocker", run.pendingEffectKey);
		rec.put("action", a.name());
		rec.put("outcome", resolved ? "SUCCESS" : "NO_EFFECT");
		run.stats.recoveries.add(rec);
		knowledge.record("RECOVERY", it.quest, run.pendingEffectKey.substring(run.pendingEffectKey.indexOf('|') + 1),
				a.name(), resolved ? "SUCCESS" : "NO_EFFECT");
		run.lastAction = a + (resolved ? " (resolved)" : " (no effect)");
		run.pendingEffectAction = null;
		if (resolved) {
			run.tried.remove(run.pendingEffectKey);
		}
	}

	// ── recovery ────────────────────────────────────────────────────────────

	private void recover(Item it, long now) {
		long dt = Math.max(0, now - run.lastTickAt);
		run.lastTickAt = now;
		run.stats.recoveryMs += dt;
		QuestLabQueue.Options o = queue.queue().options;
		if (!o.autoRecover) {
			escalate(it, run.kind.name(), "automatic recovery is off", now);
			return;
		}
		Live live = host.live(it.quest);
		if (live.finished()) {
			queue.move(it, ItemState.RUNNING, "quest finished during recovery");
			run.completeSeen = 0;
			return;
		}
		if (owner.owner() != Owner.RECOVERY) {
			Map<String, Object> r = owner.acquire(Owner.RECOVERY, "quest-supervisor", "recovering " + run.kind);
			if (!Boolean.TRUE.equals(r.get("success"))) {
				return; // Retry next tick; the quiesce that failed is retried, never forced.
			}
		}
		owner.touch(Owner.RECOVERY);
		Map<Action, Outcome> tried = run.tried.computeIfAbsent(run.blockerKey, k -> QuestLabRecovery.newAttempt());
		if (run.kind == Kind.DANGER) {
			// Danger is not a game stall: retreat once, verify, and escalate instead of looping if it did not work.
			QuestLabSafety.Verdict sv = QuestLabSafety.evaluate(host.safety());
			boolean stillDangerous = sv.level == QuestLabSafety.Level.RETREAT || sv.level == QuestLabSafety.Level.STOP;
			if (stillDangerous && tried.containsKey(Action.RETREAT)) {
				escalate(it, "SAFETY_RETREAT_FAILED", "still in danger after retreating: " + String.join("; ", sv.reasons), now);
				return;
			}
		}
		if (it.recoveries >= cfg.maxRecoveriesPerQuest) {
			escalate(it, run.kind.name(), "recovery budget (" + cfg.maxRecoveriesPerQuest + ") used up", now);
			return;
		}
		if (run.current == null) {
			Action next = QuestLabRecovery.next(run.kind, tried);
			if (next == null) {
				boolean exhausted = QuestLabRecovery.exhausted(run.kind, tried);
				int detections = it.recoveryCounts.getOrDefault(run.blockerKey + "#detections", 0);
				if (exhausted || detections > cfg.maxBlockerPasses) {
					escalate(it, run.kind.name(), run.kind + " persisted after every supported recovery: " + tried, now);
				} else {
					// An uncertain rung is pending: do not repeat it; give control back and watch.
					resumeAutopilot(it, now);
				}
				return;
			}
			run.current = next;
			run.actionStartedAt = now;
			it.recoveries++;
			it.recoveryCounts.merge(run.blockerKey, 1, Integer::sum);
			host.log("recovery " + next + " for " + run.kind + " on " + it.quest);
			host.marker("recovery: " + next + " for " + run.kind);
		}
		Outcome out = host.perform(run.current, it.quest);
		if (out == Outcome.WORKING && now - run.actionStartedAt < cfg.actionTimeoutMs) {
			return;
		}
		if (out == Outcome.WORKING) {
			out = Outcome.UNCERTAIN;
			host.cancelPerform();
		}
		tried.put(run.current, out);
		Map<String, Object> rec = new LinkedHashMap<>();
		rec.put("at", now);
		rec.put("blocker", run.blockerKey);
		rec.put("action", run.current.name());
		rec.put("executed", out.name());
		if (out == Outcome.FAILED || out == Outcome.NO_EFFECT) {
			rec.put("outcome", out.name());
			run.stats.recoveries.add(rec);
			knowledge.record("RECOVERY", it.quest, run.kind.name(), run.current.name(), out.name());
		} else {
			run.pendingEffectAction = run.current;
			run.pendingEffectKey = run.blockerKey;
			run.pendingEffectAt = now;
		}
		run.lastAction = run.current + " " + out;
		run.current = null;
		if (out == Outcome.FAILED) {
			// The rung could not even run; try the next one without handing control back.
			return;
		}
		resumeAutopilot(it, now);
	}

	private void resumeAutopilot(Item it, long now) {
		if (run.kind == Kind.DANGER) {
			QuestLabSafety.Verdict sv = QuestLabSafety.evaluate(host.safety());
			if (sv.level == QuestLabSafety.Level.RETREAT || sv.level == QuestLabSafety.Level.STOP) {
				// Do not restart the driver while the character is still in danger; recover() escalates next tick.
				return;
			}
		}
		if (!host.setAutopilot(true)) {
			if (++run.phaseTries >= cfg.phaseRetries) {
				run.phaseTries = 0;
				// Autopilot cannot be re-enabled: the next rung (reselect/restart) handles it; otherwise escalate.
				Map<Action, Outcome> tried = run.tried.computeIfAbsent(run.blockerKey, k -> QuestLabRecovery.newAttempt());
				if (QuestLabRecovery.exhausted(run.kind, tried)) {
					escalate(it, run.kind.name(), "autopilot could not be re-enabled after recovery", now);
				}
			}
			return;
		}
		run.phaseTries = 0;
		Map<String, Object> r = owner.acquire(Owner.QUEST_HELPER_AUTOPILOT, "quest-queue", "resumed after recovery");
		if (!Boolean.TRUE.equals(r.get("success"))) {
			return;
		}
		watchdog.acknowledgeRecovery(now);
		queue.move(it, ItemState.RUNNING, "resumed after " + run.lastAction);
	}

	private void escalate(Item it, String kind, String detail, long now) {
		host.setAutopilot(false);
		owner.release(owner.owner(), "escalated: " + kind);
		it.needsAi = true;
		it.blockerKind = kind;
		it.blockerDetail = detail;
		queue.move(it, ItemState.NEEDS_AI, kind + ": " + detail);
		queue.attention("AI intervention needed for " + it.quest + ": " + kind);
		run.aiWaitingSince = now;
		run.stats.aiIntervened = true;
		knowledge.record("BLOCKER", it.quest, kind, detail, "ESCALATED");
		host.marker("escalated to AI: " + kind + " - " + detail);
	}

	private void waitForAi(Item it, long now) {
		QuestLabQueue.Options o = queue.queue().options;
		if (run == null) {
			run = new RunState();
			run.stats.quest = it.quest;
			run.aiWaitingSince = now;
		}
		if (o.continueOnRecoverableBlocker && now - run.aiWaitingSince > o.aiWaitMs) {
			finishRun(it, now, false, "no AI response in " + o.aiWaitMs / 1000 + "s: " + it.blockerKind);
			queue.finish(it, ItemState.BLOCKED, it.blockerKind + ": " + it.blockerDetail);
			queue.running();
			releaseQuestRecording();
		}
	}

	// ── reconcile / completion ──────────────────────────────────────────────

	private void reconcile(Item it, long now) {
		Live live = host.live(it.quest);
		QuestLabQueue.Options o = queue.queue().options;
		if (live.finished()) {
			run = new RunState();
			run.stats.quest = it.quest;
			run.stats.startedAt = it.startedAt == 0 ? now : it.startedAt;
			run.stats.startStage = it.startStage;
			run.stats.endStage = live.stage;
			run.stats.completionEvidence = "reconciled after restart: live journal reports FINISHED";
			finishRun(it, now, true, "completed (verified after restart)");
			queue.finish(it, ItemState.COMPLETED, "verified FINISHED after restart");
			return;
		}
		if (!o.resumeAfterRestart) {
			queue.move(it, ItemState.NEEDS_AI, "restarted mid-quest; automatic resume is off");
			it.needsAi = true;
			queue.attention("restart reconciliation needs a decision for " + it.quest);
			return;
		}
		queue.note(it, "restart reconciled: quest not finished at stage " + live.stage + "; restarting it from live state");
		queue.move(it, ItemState.PENDING, "resuming from live state (no input replayed)");
		it.attempts = Math.max(0, it.attempts - 1);
		run = null;
	}

	private void completing(Item it, long now) {
		if (!host.setAutopilot(false)) {
			if (++run.phaseTries < 5) return;
		}
		boolean closed = host.closeCompletionInterface();
		if (!closed && ++run.closeTries < 4) {
			return;
		}
		finishRun(it, now, true, "Observed quest state FINISHED");
		it.endStage = run.stats.endStage;
		queue.finish(it, ItemState.COMPLETED, "verified: " + run.stats.completionEvidence);
		releaseQuestRecording();
		owner.release(owner.owner(), "quest completed");
		knowledge.record("COMPLETED", it.quest, "COMPLETED", "verified", "SUCCESS");
		host.log("verified completion of " + it.quest);
	}

	/** Stop recording and write the report; neither may ever stop the queue. */
	private void finishRun(Item it, long now, boolean verified, String why) {
		run.stats.finishedAt = now;
		try {
			Map<String, Integer> end = host.inventoryCounts();
			for (Map.Entry<String, Integer> e : run.startInventory.entrySet()) {
				int left = end.getOrDefault(e.getKey(), 0);
				if (e.getValue() > left) {
					run.stats.suppliesConsumed.put(e.getKey(), e.getValue() - left);
				}
			}
		} catch (RuntimeException ignored) {
			// Supplies are best-effort evidence.
		}
		try {
			if (host.recording()) {
				String s = host.stopRecording();
				if (s != null && !s.isEmpty()) {
					it.recording = s;
					run.stats.recording = s;
				}
			}
		} catch (RuntimeException e) {
			host.log("could not stop recording: " + e.getMessage());
		}
		try {
			String report = knowledge.writeReport(run.stats, verified);
			it.report = report;
		} catch (RuntimeException e) {
			host.log("could not write report: " + e.getMessage());
		}
		if (!verified) {
			knowledge.record("BLOCKED", it.quest, it.blockerKind, why, "BLOCKED");
		}
	}

	private void releaseQuestRecording() {
		// Recording belongs to one quest; the next quest starts a fresh one.
		try {
			if (host.recording()) {
				host.stopRecording();
			}
		} catch (RuntimeException ignored) {
			// Never halts the queue.
		}
	}

	// ── API used by routes ──────────────────────────────────────────────────

	synchronized Map<String, Object> start(List<String> names, QuestLabQueue.Options o, String requestId) {
		String refusal = host.refusal();
		if (refusal != null && !refusal.startsWith("NOT_LOGGED_IN")) {
			return QuestLabQueue.fail("REFUSED", refusal);
		}
		if (owner.isEmergency()) {
			return QuestLabQueue.fail("EMERGENCY_STOP", "emergency stop is latched; clear it first");
		}
		if (o.hardcoreSafety && host.hardcore() && o.allowCombat) {
			// Explicit authorisation is respected but recorded.
			host.log("hardcore account: combat quests authorised by request");
		}
		Map<String, Object> m = queue.start(names, o, requestId, QuestLabPaths.account(), host.character());
		run = null;
		lastTick = 0;
		return m;
	}

	synchronized Map<String, Object> pause(String why) {
		Map<String, Object> m = queue.pause(why == null ? "paused by request" : why);
		applyQueuePause(queue.queue());
		return m;
	}

	synchronized Map<String, Object> resume() {
		if (owner.isEmergency()) {
			return QuestLabQueue.fail("EMERGENCY_STOP", "emergency stop is latched; clear it first");
		}
		Item it = queue.current();
		if (it != null && it.state == ItemState.NEEDS_AI) {
			queue.move(it, ItemState.STARTING, "resumed by request");
			it.needsAi = false;
			it.recoveryCounts.clear();
			if (run == null) run = new RunState();
			run.phase = Phase.OWN;
			run.phaseTries = 0;
			run.skipRecording = true;
			run.tried.clear();
			run.phaseEnteredAt = host.now();
			run.lastTickAt = host.now();
		}
		return queue.resume();
	}

	synchronized Map<String, Object> stop(String why) {
		host.setAutopilot(false);
		host.cancelPerform();
		owner.release(owner.owner(), "queue stopped");
		releaseQuestRecording();
		run = null;
		return queue.stop(why == null ? "stopped by request" : why);
	}

	synchronized Map<String, Object> emergencyStop(String why) {
		owner.emergencyStop(why);
		host.setAutopilot(false);
		host.quiesceOtherDrivers();
		queue.pause("EMERGENCY_STOP: " + why);
		return status(false);
	}

	synchronized Map<String, Object> clearEmergency() {
		return owner.clearEmergency("cleared by request");
	}

	synchronized Map<String, Object> takeControl(String who, boolean manual) {
		Map<String, Object> r = owner.acquire(manual ? Owner.MANUAL : Owner.AI_INTERVENTION, who == null ? "ai" : who,
				"intervention requested");
		if (Boolean.TRUE.equals(r.get("success"))) {
			if (run != null) run.stats.aiIntervened = true;
			Item it = queue.current();
			if (it != null && it.state != ItemState.NEEDS_AI && !manual) {
				queue.note(it, "AI took control");
			}
		}
		return r;
	}

	/** Returns control; when {@code resumeQueue} the current quest is re-selected and the autopilot restarted. */
	synchronized Map<String, Object> releaseControl(boolean resumeQueue) {
		Owner who = owner.owner();
		if (who != Owner.AI_INTERVENTION && who != Owner.MANUAL) {
			Map<String, Object> m = new LinkedHashMap<>();
			m.put("success", true);
			m.put("changed", false);
			m.put("owner", who.name());
			return m;
		}
		Map<String, Object> r = owner.release(who, "control returned");
		if (resumeQueue) {
			Item it = queue.current();
			if (it != null && (it.state == ItemState.NEEDS_AI || it.state == ItemState.RUNNING || it.state == ItemState.RECOVERING)) {
				queue.move(it, ItemState.STARTING, "control returned: re-select and re-enable autopilot");
				it.needsAi = false;
				it.recoveryCounts.clear();
				if (run == null) run = new RunState();
				run.phase = Phase.SELECT;
				run.phaseTries = 0;
				run.skipRecording = true;
				run.tried.clear();
				run.phaseEnteredAt = host.now();
				run.lastTickAt = host.now();
			}
			queue.resume();
		}
		return r;
	}

	/** AI-requested single recovery rung, run under RECOVERY ownership with a bounded wait. */
	synchronized Map<String, Object> recoverNow(String actionName, long waitMs) {
		Action a;
		try {
			a = Action.valueOf(actionName.trim().toUpperCase(Locale.ROOT));
		} catch (RuntimeException e) {
			return QuestLabQueue.fail("UNKNOWN_ACTION", "supported: " + java.util.Arrays.toString(Action.values()));
		}
		Item it = queue.current();
		if (it == null) {
			return QuestLabQueue.fail("NO_ACTIVE_QUEST", "there is no current queue item to recover");
		}
		Owner before = owner.owner();
		if (before == Owner.AI_INTERVENTION) {
			// The AI already owns input; run the rung directly.
		} else {
			Map<String, Object> r = owner.acquire(Owner.RECOVERY, "ai-requested", "manual recovery " + a);
			if (!Boolean.TRUE.equals(r.get("success"))) {
				return r;
			}
		}
		long end = host.now() + Math.max(1_000, Math.min(waitMs, 30_000));
		Outcome out;
		do {
			out = host.perform(a, it.quest);
			if (out != Outcome.WORKING) break;
			try {
				Thread.sleep(250);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				break;
			}
		} while (host.now() < end);
		if (out == Outcome.WORKING) {
			out = Outcome.UNCERTAIN;
			host.cancelPerform();
		}
		if (before != Owner.AI_INTERVENTION) {
			owner.release(Owner.RECOVERY, "manual recovery finished");
		}
		Map<String, Object> m = new LinkedHashMap<>();
		m.put("success", out == Outcome.SUCCESS);
		m.put("action", a.name());
		m.put("outcome", out.name());
		m.put("owner", owner.owner().name());
		m.put("note", "Outcome is the action result, not proof the blocker is gone; check quest_supervisor_status.");
		return m;
	}

	synchronized Map<String, Object> skipCurrent(String why) {
		Item it = queue.current();
		host.setAutopilot(false);
		host.cancelPerform();
		if (owner.owner() == Owner.QUEST_HELPER_AUTOPILOT || owner.owner() == Owner.RECOVERY) {
			owner.release(owner.owner(), "skip");
		}
		Map<String, Object> m = queue.skip(it == null ? null : it.quest, why);
		if (it != null && run != null) {
			finishRun(it, host.now(), false, "skipped: " + why);
			releaseQuestRecording();
		}
		queue.running();
		run = null;
		return m;
	}

	/** Plugin shutting down: stop driving; the queue journal keeps its place and reconciles on the next start. */
	synchronized void onShutdown() {
		try {
			Owner o = owner.owner();
			if (o == Owner.QUEST_HELPER_AUTOPILOT || o == Owner.RECOVERY) {
				host.setAutopilot(false);
			}
			host.cancelPerform();
			queue.persist();
		} catch (RuntimeException ignored) {
			// Shutdown must complete.
		}
	}

	List<QuestLabQuestPicker.Candidate> candidates() {
		List<QuestLabQuestPicker.Candidate> c = host.candidates();
		for (QuestLabQuestPicker.Candidate x : c) {
			x.reliabilityPercent = knowledge.reliability(x.name);
			x.knownBlockers = knowledge.knownBlockers(x.name);
		}
		return c;
	}

	QuestLabQuestPicker.Result suggest(QuestLabQuestPicker.Request r) {
		if (r.here == null) r.here = host.position();
		r.hardcore = r.hardcore || host.hardcore();
		return QuestLabQuestPicker.select(candidates(), r);
	}

	synchronized Map<String, Object> blockers() {
		Map<String, Object> m = new LinkedHashMap<>();
		m.put("success", true);
		Item it = queue.current();
		List<Object> list = new ArrayList<>();
		for (Item x : queue.queue() == null ? new ArrayList<Item>() : queue.queue().items) {
			if (x.needsAi || !x.blockerKind.isEmpty() && !x.state.terminal() || x.state == ItemState.BLOCKED) {
				Map<String, Object> b = new LinkedHashMap<>();
				b.put("quest", x.quest);
				b.put("state", x.state.name());
				b.put("kind", x.blockerKind);
				b.put("detail", x.blockerDetail);
				b.put("needsAi", x.needsAi);
				b.put("recoveries", x.recoveries);
				b.put("notes", x.notes);
				if (x == it && run != null) {
					b.put("triedActions", String.valueOf(run.tried));
					b.put("lastVerdict", run.lastVerdict == null ? null : run.lastVerdict.toMap());
					b.put("supportedRecoveryActions", java.util.Arrays.toString(Action.values()));
					b.put("previouslyWorked", knowledge.workedBefore(x.blockerKind));
				}
				list.add(b);
			}
		}
		m.put("blockers", list);
		m.put("hint", "Use quest_supervisor_take_control, fix the problem with ordinary tools, then quest_supervisor_release_control {resume:true}.");
		return m;
	}

	/** Bounded wait for a meaningful transition: completion, blocker, queue state change or timeout. */
	Map<String, Object> waitForChange(long timeoutMs, int sinceCompleted, String sinceState) {
		long end = System.currentTimeMillis() + Math.max(500, Math.min(timeoutMs, 25_000));
		Map<String, Object> m;
		while (true) {
			m = status(false);
			QuestLabQueue.Queue q = queue.queue();
			int completed = q == null ? 0 : q.completedCount;
			String state = String.valueOf(m.get("queueState")) + "/" + m.get("itemState");
			if (completed != sinceCompleted || !state.equals(sinceState) && sinceState != null
					|| Boolean.TRUE.equals(m.get("aiInterventionRequired"))) {
				m.put("changed", true);
				return m;
			}
			if (System.currentTimeMillis() >= end) {
				m.put("changed", false);
				return m;
			}
			try {
				Thread.sleep(500);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				m.put("changed", false);
				return m;
			}
		}
	}

	// ── status ──────────────────────────────────────────────────────────────

	/** AI control must survive a long walk or bank trip: every status read and every action renews its lease. */
	synchronized Map<String, Object> status(boolean verbose) {
		Map<String, Object> m = new LinkedHashMap<>();
		if (owner.owner() == Owner.AI_INTERVENTION) {
			owner.touch(Owner.AI_INTERVENTION);
		}
		QuestLabQueue.Queue q = queue.queue();
		Item it = queue.current();
		m.put("success", true);
		m.put("account", QuestLabPaths.account());
		m.put("character", host.character());
		m.put("queueState", q == null ? "IDLE" : q.state.name());
		m.put("itemState", it == null ? "NONE" : it.state.name());
		m.put("activeQuest", it == null ? "" : it.quest);
		m.put("verifiedCompletions", q == null ? 0 : q.completedCount);
		List<String> pending = new ArrayList<>();
		if (q != null) {
			for (Item x : q.items) {
				if (x.state == ItemState.PENDING) pending.add(x.quest);
			}
		}
		m.put("pendingQuests", pending);
		Autopilot ap = host.autopilot();
		Map<String, Object> a = new LinkedHashMap<>();
		a.put("state", autopilotState(ap));
		a.put("enabled", ap.enabled);
		a.put("running", ap.enabled && ap.alive);
		a.put("selectedQuest", ap.selected);
		a.put("blockedReason", ap.blockedReason);
		m.put("autopilot", a);
		m.put("objective", ap.objective);
		m.put("driver", owner.owner().name());
		Verdict v = run == null ? null : run.lastVerdict;
		m.put("sinceProgressMs", v == null ? 0 : v.sinceProgressMs);
		m.put("stalled", v != null && v.stalled);
		if (v != null && v.stalled) {
			m.put("stall", v.toMap());
		}
		m.put("loopDetected", v != null && (v.kind == Kind.DIALOGUE_LOOP || v.kind == Kind.INTERACTION_LOOP
				|| v.kind == Kind.POSITION_OSCILLATION || v.kind == Kind.INTERFACE_LOOP));
		m.put("recoveryInProgress", it != null && it.state == ItemState.RECOVERING);
		m.put("recoveryAction", run == null || run.current == null ? "" : run.current.name());
		m.put("lastSuccessfulAction", run == null ? "" : run.lastAction);
		m.put("recording", host.recording());
		m.put("loggedIn", host.loggedIn());
		String refusal = host.refusal();
		m.put("mayAct", refusal == null);
		if (refusal != null) m.put("refusal", refusal);
		boolean needsAi = it != null && it.state == ItemState.NEEDS_AI || q != null && q.state == QueueState.ATTENTION;
		m.put("aiInterventionRequired", needsAi);
		m.put("recommendedNextAction", recommend(q, it, needsAi, refusal));
		Map<String, Object> w = host.world();
		m.putAll(w);
		if (verbose) {
			m.put("queue", queue.status(true));
			m.put("driverDetail", owner.snapshot());
			m.put("blockers", blockers().get("blockers"));
			m.put("history", queue.history(10));
			if (run != null) {
				m.put("blockersThisQuest", run.stats.blockers);
				m.put("recoveriesThisQuest", run.stats.recoveries);
				m.put("watchdogLastProgress", watchdog.lastProgressReason());
			}
		}
		return m;
	}

	private static String autopilotState(Autopilot ap) {
		if (ap.enabled && ap.alive) return "RUNNING";
		if (ap.enabled) return "ENABLED_NOT_RUNNING";
		if (!ap.blockedReason.isEmpty()) return "BLOCKED";
		return "OFF";
	}

	private String recommend(QuestLabQueue.Queue q, Item it, boolean needsAi, String refusal) {
		if (refusal != null) {
			return refusal.startsWith("NOT_LOGGED_IN") ? "wait for the character to log in; the queue resumes by itself" : "fix: " + refusal;
		}
		if (owner.isEmergency()) return "clear the emergency stop (quest_supervisor_resume after checking the game)";
		if (needsAi && it != null) {
			return "call quest_supervisor_blockers, quest_supervisor_take_control, fix " + it.blockerKind
					+ ", then quest_supervisor_release_control {resume:true}";
		}
		if (q == null) return "start a queue with quest_queue_start";
		switch (q.state) {
			case PAUSED: return "queue is paused (" + q.reason + "); quest_queue_resume when ready";
			case FINISHED: return "queue finished; start a new one";
			case STOPPED: return "queue stopped; quest_queue_resume or start a new one";
			default: return "none: the supervisor is running; use quest_supervisor_wait to block until something changes";
		}
	}
}
