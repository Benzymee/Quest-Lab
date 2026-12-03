package net.runelite.client.plugins.microbot.local.bensquestlab;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Tells legitimate waiting (a long walk, a cutscene, an animation, a respawn timer, a dialogue that keeps producing new
 * text) from a real stall, and names loops. Pure logic over {@link Sample}s so it is unit-testable; it never touches the
 * game. Every verdict carries the evidence that produced it.
 */
final class QuestLabWatchdog {
	enum Kind {
		NONE, DIALOGUE_LOOP, INTERACTION_LOOP, POSITION_OSCILLATION, INTERFACE_LOOP, AUTOPILOT_IDLE,
		AUTOPILOT_BLOCKED, MISSING_ITEMS, UNREACHABLE, WRONG_FLOOR, STALE_OBJECTIVE, NO_PROGRESS, DANGER
	}

	static final class Sample {
		long at;
		String quest = "";
		int stage = -1;
		/** Quest Helper step identity (signature); empty when none is selected. */
		String step = "";
		String objective = "";
		int x, y, plane;
		int animation = -1;
		boolean moving;
		String interacting = "";
		int invHash;
		int equipHash;
		boolean dialogueOpen;
		String dialogueText = "";
		List<Integer> interfaces = new ArrayList<>();
		boolean autopilotWanted;
		boolean autopilotOn;
		boolean autopilotAlive;
		String autopilotBlocked = "";
		int hp = -1;
		int maxHp = -1;
		boolean inCombat;
		int missingItems;
		/** Quest Helper's own "Missing: <item>" status, when it names one. */
		String missingItem = "";
		/** Quest Helper's current step tile, or null. */
		int[] target;
		/** Set by the walker integration when the last route attempt reported no path. */
		boolean routeUnreachable;
	}

	static final class Config {
		long stallMs = 90_000;
		/** A walk is "legitimate waiting" while distance to the target keeps shrinking; this caps how long it may not. */
		long walkNoGainMs = 45_000;
		long idleGraceMs = 25_000;
		long loopWindowMs = 75_000;
		int dialogueRepeats = 4;
		int interactionRepeats = 8;
		int oscillationMoves = 8;
		int interfaceRepeats = 5;
		long autopilotDeadMs = 10_000;
		long missingItemsMs = 30_000;
		/** Standing on the wrong plane without moving for this long means a transition is needed. */
		long wrongFloorMs = 30_000;
	}

	static final class Verdict {
		final Kind kind;
		final boolean stalled;
		final boolean waiting;
		final long sinceProgressMs;
		final String reason;
		final Map<String, Object> evidence;

		Verdict(Kind kind, boolean waiting, long sinceProgressMs, String reason, Map<String, Object> evidence) {
			this.kind = kind;
			this.stalled = kind != Kind.NONE;
			this.waiting = waiting;
			this.sinceProgressMs = sinceProgressMs;
			this.reason = reason;
			this.evidence = evidence;
		}

		Map<String, Object> toMap() {
			Map<String, Object> m = new LinkedHashMap<>();
			m.put("stalled", stalled);
			m.put("kind", kind.name());
			m.put("waiting", waiting);
			m.put("sinceProgressMs", sinceProgressMs);
			m.put("reason", reason);
			m.put("evidence", evidence);
			return m;
		}
	}

	private static final int MAX_SAMPLES = 400;

	private final Config cfg;
	private final Deque<Sample> samples = new ArrayDeque<>();
	private Sample previous;
	private long progressAt;
	private long activityAt;
	private int bestDistance = Integer.MAX_VALUE;
	private long bestDistanceAt;
	private long autopilotDeadSince;
	private long missingSince;
	private String lastProgressWhy = "start";

	QuestLabWatchdog(Config cfg) {
		this.cfg = cfg;
	}

	QuestLabWatchdog() {
		this(new Config());
	}

	synchronized void reset(long now) {
		samples.clear();
		textSeenAt.clear();
		previous = null;
		progressAt = now;
		activityAt = now;
		bestDistance = Integer.MAX_VALUE;
		bestDistanceAt = now;
		autopilotDeadSince = 0;
		missingSince = 0;
		lastProgressWhy = "reset";
	}

	/** Forget loop evidence after a recovery attempt so the same samples cannot trigger the same verdict again. */
	synchronized void acknowledgeRecovery(long now) {
		samples.clear();
		progressAt = now;
		activityAt = now;
		bestDistance = Integer.MAX_VALUE;
		bestDistanceAt = now;
		autopilotDeadSince = 0;
		missingSince = 0;
		lastProgressWhy = "recovery";
	}

	synchronized long sinceProgress(long now) {
		return Math.max(0, now - progressAt);
	}

	synchronized String lastProgressReason() {
		return lastProgressWhy;
	}

	synchronized Verdict observe(Sample s) {
		long now = s.at;
		if (progressAt == 0) {
			progressAt = now;
			activityAt = now;
			bestDistanceAt = now;
		}
		Sample p = previous;
		if (p != null) {
			noteProgress(p, s, now);
		}
		samples.addLast(s);
		while (samples.size() > MAX_SAMPLES) {
			samples.removeFirst();
		}
		if (s.dialogueOpen && !s.dialogueText.isEmpty()) {
			textSeenAt.put(s.dialogueText.hashCode(), now);
			if (textSeenAt.size() > 200) {
				textSeenAt.values().removeIf(t -> now - t > cfg.loopWindowMs * 4);
			}
		}
		previous = s;
		long since = Math.max(0, now - progressAt);
		boolean waiting = isWaiting(s, now);

		Map<String, Object> ev = new LinkedHashMap<>();
		ev.put("sinceProgressMs", since);
		ev.put("lastProgress", lastProgressWhy);
		ev.put("step", s.step);
		ev.put("tile", new int[]{s.x, s.y, s.plane});

		// Autopilot state first: a dead or self-stopped autopilot is not a game-state stall.
		if (s.autopilotWanted && !s.autopilotOn) {
			ev.put("blockedReason", s.autopilotBlocked);
			return new Verdict(Kind.AUTOPILOT_BLOCKED, false, since,
					"Quest Helper switched its autopilot off" + (s.autopilotBlocked.isEmpty() ? "" : ": " + s.autopilotBlocked), ev);
		}
		if (s.autopilotWanted && s.autopilotOn && !s.autopilotAlive) {
			if (autopilotDeadSince == 0) {
				autopilotDeadSince = now;
			}
			if (now - autopilotDeadSince >= cfg.autopilotDeadMs) {
				ev.put("deadForMs", now - autopilotDeadSince);
				return new Verdict(Kind.AUTOPILOT_IDLE, false, since, "autopilot is enabled but its loop is not running", ev);
			}
		} else {
			autopilotDeadSince = 0;
		}
		if (s.routeUnreachable && since > cfg.walkNoGainMs / 2) {
			return new Verdict(Kind.UNREACHABLE, false, since, "the walker reports no route to the Quest Helper step", ev);
		}
		if (s.target != null && s.target.length > 2 && s.target[2] != s.plane && !s.moving && s.animation == -1
				&& !s.dialogueOpen && since > cfg.wrongFloorMs) {
			ev.put("plane", s.plane);
			ev.put("targetPlane", s.target[2]);
			return new Verdict(Kind.WRONG_FLOOR, false, since, "the objective is on plane " + s.target[2]
					+ " but the player is on plane " + s.plane, ev);
		}

		// Loops are only meaningful while nothing is progressing.
		Verdict loop = loops(s, now, since, ev);
		if (loop != null) {
			return loop;
		}

		if (s.missingItems > 0) {
			if (missingSince == 0) {
				missingSince = now;
			}
			if (now - missingSince >= cfg.missingItemsMs && since >= cfg.missingItemsMs) {
				ev.put("missingItems", s.missingItems);
				if (!s.missingItem.isEmpty()) {
					ev.put("missingItem", s.missingItem);
				}
				String what = s.missingItem.isEmpty() ? s.missingItems + " required item(s)" : s.missingItem;
				return new Verdict(Kind.MISSING_ITEMS, false, since, what + " is missing and nothing Quest Helper can obtain will fetch it", ev);
			}
		} else {
			missingSince = 0;
		}

		boolean walkingStalled = s.moving && s.target != null && now - bestDistanceAt > cfg.walkNoGainMs && since > cfg.walkNoGainMs;
		if (walkingStalled) {
			ev.put("bestDistance", bestDistance);
			return new Verdict(Kind.UNREACHABLE, false, since, "moving, but no closer to the step tile for " + (now - bestDistanceAt) / 1000 + "s", ev);
		}
		if (since > cfg.stallMs && !waiting) {
			if (s.step.isEmpty() && s.quest.isEmpty()) {
				return new Verdict(Kind.STALE_OBJECTIVE, false, since, "no Quest Helper objective is selected", ev);
			}
			return new Verdict(Kind.NO_PROGRESS, false, since, "no quest, inventory, position or dialogue progress for " + since / 1000 + "s", ev);
		}
		if (since > cfg.stallMs * 3) {
			// Even "waiting" has a ceiling: animations or an open interface cannot excuse minutes of nothing.
			return new Verdict(Kind.NO_PROGRESS, false, since, "waiting state has lasted " + since / 1000 + "s without progress", ev);
		}
		return new Verdict(Kind.NONE, waiting, since, waiting ? "waiting: " + waitingWhy(s, now) : "progressing", ev);
	}

	private void noteProgress(Sample p, Sample s, long now) {
		if (s.stage != p.stage) {
			mark(now, "quest stage " + p.stage + "->" + s.stage);
		} else if (!Objects.equals(s.step, p.step) && !s.step.isEmpty()) {
			mark(now, "step changed");
		} else if (s.invHash != p.invHash) {
			mark(now, "inventory changed");
		} else if (s.equipHash != p.equipHash) {
			mark(now, "equipment changed");
		} else if (s.plane != p.plane) {
			mark(now, "plane changed");
		} else if (s.dialogueOpen && !s.dialogueText.isEmpty()
				&& !(p.dialogueOpen && s.dialogueText.equals(p.dialogueText)) && !seenRecently(s.dialogueText, now)) {
			mark(now, "new dialogue text");
		}
		boolean moved = s.x != p.x || s.y != p.y || s.plane != p.plane;
		if (moved || s.animation != -1 || s.moving) {
			activityAt = now;
		}
		if (s.target != null && s.target.length >= 2 && s.plane == (s.target.length > 2 ? s.target[2] : s.plane)) {
			int d = Math.max(Math.abs(s.x - s.target[0]), Math.abs(s.y - s.target[1]));
			if (d + 2 <= bestDistance) {
				bestDistance = d;
				bestDistanceAt = now;
				if (moved) {
					mark(now, "closer to step tile (" + d + ")");
				}
			}
		} else {
			bestDistance = Integer.MAX_VALUE;
			bestDistanceAt = now;
		}
	}

	private void mark(long now, String why) {
		progressAt = now;
		lastProgressWhy = why;
	}

	/** Dialogue text seen recently; survives {@link #acknowledgeRecovery} so a looping line never looks "new" again. */
	private final Map<Integer, Long> textSeenAt = new java.util.HashMap<>();

	private boolean seenRecently(String text, long now) {
		Long at = textSeenAt.get(text.hashCode());
		return at != null && now - at <= cfg.loopWindowMs * 4;
	}

	private boolean isWaiting(Sample s, long now) {
		if (s.moving || s.animation != -1) {
			return true;
		}
		if (s.dialogueOpen && !s.dialogueText.isEmpty() && now - progressAt < cfg.idleGraceMs * 2) {
			return true;
		}
		// Interfaces and cutscenes: a changing set of open widgets is activity.
		if (!s.interfaces.isEmpty() && now - activityAt < cfg.idleGraceMs) {
			return true;
		}
		return now - activityAt < cfg.idleGraceMs;
	}

	private String waitingWhy(Sample s, long now) {
		if (s.moving) return "walking";
		if (s.animation != -1) return "animation " + s.animation;
		if (s.dialogueOpen) return "dialogue";
		return "recent activity " + (now - activityAt) / 1000 + "s ago";
	}

	private Verdict loops(Sample s, long now, long since, Map<String, Object> ev) {
		if (since < cfg.loopWindowMs / 3) {
			return null;
		}
		List<Sample> window = new ArrayList<>();
		for (Sample q : samples) {
			if (now - q.at <= cfg.loopWindowMs && q.at >= progressAt) {
				window.add(q);
			}
		}
		// Dialogue loop: the same text re-opens again and again with no progress in between.
		int dialogueReopens = 0;
		Map<Integer, Integer> perText = new LinkedHashMap<>();
		boolean wasOpen = false;
		String lastText = "";
		for (Sample q : window) {
			if (q.dialogueOpen && !q.dialogueText.isEmpty()) {
				if (!wasOpen || !q.dialogueText.equals(lastText)) {
					perText.merge(q.dialogueText.hashCode(), 1, Integer::sum);
				}
				lastText = q.dialogueText;
			}
			wasOpen = q.dialogueOpen;
		}
		for (int n : perText.values()) {
			dialogueReopens = Math.max(dialogueReopens, n);
		}
		if (dialogueReopens >= cfg.dialogueRepeats) {
			ev.put("dialogueRepeats", dialogueReopens);
			ev.put("dialogueText", lastText);
			return new Verdict(Kind.DIALOGUE_LOOP, false, since, "the same dialogue opened " + dialogueReopens + " times without progress", ev);
		}
		// Interaction loop: the same target is re-engaged repeatedly.
		int engagements = 0;
		String lastTarget = "";
		String loopTarget = "";
		Map<String, Integer> perTarget = new LinkedHashMap<>();
		for (Sample q : window) {
			if (!q.interacting.isEmpty() && !q.interacting.equals(lastTarget)) {
				int n = perTarget.merge(q.interacting, 1, Integer::sum);
				if (n > engagements) {
					engagements = n;
					loopTarget = q.interacting;
				}
			}
			lastTarget = q.interacting;
		}
		if (engagements >= cfg.interactionRepeats) {
			ev.put("target", loopTarget);
			ev.put("engagements", engagements);
			return new Verdict(Kind.INTERACTION_LOOP, false, since, "re-engaged '" + loopTarget + "' " + engagements + " times without progress", ev);
		}
		// Oscillation: bouncing between a handful of tiles.
		Set<String> tiles = new HashSet<>();
		int moves = 0;
		Sample last = null;
		for (Sample q : window) {
			tiles.add(q.x + "," + q.y + "," + q.plane);
			if (last != null && (last.x != q.x || last.y != q.y)) {
				moves++;
			}
			last = q;
		}
		if (moves >= cfg.oscillationMoves && tiles.size() <= 4 && window.size() >= 12) {
			ev.put("tiles", new ArrayList<>(tiles));
			ev.put("moves", moves);
			return new Verdict(Kind.POSITION_OSCILLATION, false, since, "moved " + moves + " times across only " + tiles.size() + " tiles", ev);
		}
		// Interface loop: a popup opens again and again.
		int opens = 0;
		boolean wasInterface = false;
		for (Sample q : window) {
			boolean has = !q.interfaces.isEmpty();
			if (has && !wasInterface) {
				opens++;
			}
			wasInterface = has;
		}
		if (opens >= cfg.interfaceRepeats) {
			ev.put("interfaceOpens", opens);
			return new Verdict(Kind.INTERFACE_LOOP, false, since, "an interface opened " + opens + " times without progress", ev);
		}
		return null;
	}

	/** Number of samples currently retained (for diagnostics and tests). */
	synchronized int sampleCount() {
		return samples.size();
	}
}
