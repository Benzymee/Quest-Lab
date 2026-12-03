package net.runelite.client.plugins.microbot.local.bensquestlab;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.LongSupplier;

/** Non-blocking dialogue state machine. No sleeps, widget access, or game calls; effects are injected. */
final class QuestLabDialogueEngine {
	interface Input {
		void holdSpace();
		void releaseSpace();
		void choose(String text);
	}

	static final class View {
		boolean available;
		boolean loggedIn;
		boolean open;
		boolean continued;
		boolean choiceVisible;
		boolean cutscene;
		String refusal = "";
		String text = "";
		String page = "";
		String quest = "";
		int stage = -1;
		String guide = "";
		List<String> options = List.of();
		List<String> expected = List.of();

		String state() {
			if (!available || !loggedIn || !refusal.isEmpty()) return "UNKNOWN";
			if (choiceVisible || !options.isEmpty()) return "CHOICE";
			if (cutscene) return "CUTSCENE";
			if (continued) return "CONTINUE"; // Blank text is NOT failure when Continue is observed.
			if (open) return "TEXT_RENDERING";
			return "NO_DIALOGUE";
		}
		String fingerprint() { return state() + "|" + page + "|" + text + "|" + options; }
		String progressToken() { return quest + "|" + stage + "|" + guide; }
	}

	static final long MAX_HOLD_MS = 1500;
	static final long STALL_MS = 10_000;
	private final Input input;
	private final LongSupplier clock;
	private final List<Map<String, Object>> history = new ArrayList<>();
	private final Map<String, Integer> choices = new LinkedHashMap<>();
	private volatile boolean active;
	private boolean held;
	private boolean seen;
	private boolean stopAtChoice;
	private String id = "";
	private String state = "IDLE";
	private String error = "";
	private String fingerprint = "";
	private String token = "";
	private String heldFingerprint = "";
	private String lastText = "";
	private String lastPage = "";
	private String awaitingChoice = "";
	private long started;
	private long lastProgress;
	private long deadline;
	private long heldUntil;
	private long holdStarted;
	private long noDialogueSince = -1;
	private int transitions;
	private int verifiedChoices;
	private List<String> explicitChoices = List.of();

	QuestLabDialogueEngine(Input input, LongSupplier clock) { this.input = input; this.clock = clock; }
	boolean active() { return active; }

	synchronized Map<String, Object> start(long timeoutMs, boolean untilChoice, List<String> expected) {
		if (active) return status();
		if (timeoutMs < 1000 || timeoutMs > 300_000) return QuestLabApi.msg(false, "timeout_ms must be 1000..300000");
		release();
		id = "dialogue-" + UUID.randomUUID();
		started = lastProgress = clock.getAsLong();
		deadline = started + timeoutMs;
		stopAtChoice = untilChoice;
		explicitChoices = expected == null ? List.of() : List.copyOf(expected);
		state = "QUEUED"; error = fingerprint = token = heldFingerprint = awaitingChoice = "";
		lastText = lastPage = "";
		seen = false; transitions = verifiedChoices = 0; noDialogueSince = -1;
		choices.clear(); history.clear(); active = true;
		return status();
	}

	/** Called on each client tick; choices are checked before any continuing input. */
	synchronized void tick(View v) {
		if (!active) return;
		try {
			long now = clock.getAsLong();
			if (!v.loggedIn || !v.available || !v.refusal.isEmpty()) {
				fail(!v.refusal.isEmpty() ? v.refusal : "DIALOGUE_UNAVAILABLE"); return;
			}
			if (now >= deadline) { fail("DIALOGUE_TIMEOUT"); return; }
			String current = v.fingerprint();
			String nextToken = v.progressToken();
			boolean changed = !current.equals(fingerprint);
			boolean newPage = !v.page.equals(lastPage) || !v.text.isEmpty() && !v.text.startsWith(lastText);
			lastPage = v.page; lastText = v.text;
			if (!nextToken.equals(token)) {
				choices.clear(); token = nextToken; lastProgress = now;
				if (!awaitingChoice.isEmpty()) { verifiedChoices++; awaitingChoice = ""; }
			}
			if (changed) {
				transitions++; lastProgress = now; fingerprint = current;
				history.add(Map.of("elapsedMs", now - started, "state", v.state(), "stage", v.stage, "page", v.page));
				if (history.size() > 64) history.remove(0);
			}
			state = v.state();
			if (!"CONTINUE".equals(state)) heldFingerprint = ""; // a fresh Continue sequence may press again
			if (!awaitingChoice.isEmpty()) {
				release();
				if (current.equals(awaitingChoice) || "NO_DIALOGUE".equals(state)) {
					if (now - lastProgress >= STALL_MS) fail("STATE_UNCHANGED: selected choice was not observed to transition");
					return;
				}
				if (!"TEXT_RENDERING".equals(state) && (!v.choiceVisible || !v.options.isEmpty())) {
					verifiedChoices++; awaitingChoice = "";
				}
			}
			if ("CHOICE".equals(state)) {
				release(); seen = true; noDialogueSince = -1;
				if (v.options.isEmpty()) { if (now - lastProgress >= STALL_MS) fail("CHOICE_UNRECOGNIZED: choices did not render"); return; }
				if (stopAtChoice) { finish("CHOICE_REACHED", ""); return; }
				String pick = match(v.options, explicitChoices.isEmpty() ? v.expected : explicitChoices);
				if (pick == null) { fail("CHOICE_UNRECOGNIZED: no exact authorized/guide answer"); return; }
				int count = choices.getOrDefault(current, 0);
				if (count >= 3) { fail("REPEAT_GUARD_TRIGGERED: repeated choice without quest/guide progress"); return; }
				if (choices.size() >= 64 && count == 0) { fail("REPEAT_GUARD_TRIGGERED: dialogue complexity bound"); return; }
				choices.put(current, count + 1);
				awaitingChoice = current; lastProgress = now;
				input.choose(pick); // Dispatch only; success requires a subsequent observed transition.
				return;
			}
			if ("CONTINUE".equals(state)) {
				seen = true; noDialogueSince = -1;
				if (now - lastProgress >= STALL_MS) { fail("STATE_UNCHANGED: Continue did not advance"); return; }
				if (held && now >= heldUntil) release();
				if (!held && (heldFingerprint.isEmpty() || newPage)) {
					heldFingerprint = current; held = true; holdStarted = now; heldUntil = now + MAX_HOLD_MS;
					input.holdSpace();
				} else if (held && changed && newPage && !current.equals(heldFingerprint)) {
					// State-driven keyboard auto-repeat for a newly observed page, never a timer-driven click loop.
					heldFingerprint = current; input.holdSpace(); heldUntil = now + MAX_HOLD_MS;
				}
				return;
			}
			release();
			if ("CUTSCENE".equals(state)) { seen = true; noDialogueSince = -1; return; }
			if ("TEXT_RENDERING".equals(state)) {
				noDialogueSince = -1;
				if (now - lastProgress >= STALL_MS) fail("STATE_UNCHANGED: dialogue rendering stalled");
				return;
			}
			if (noDialogueSince < 0) noDialogueSince = now;
			// A disappearing widget between pages is not conversation completion.
			if (now - noDialogueSince >= 1200) {
				if (seen && awaitingChoice.isEmpty()) finish("COMPLETE", "");
				else fail("DIALOGUE_UNAVAILABLE");
			}
		} catch (RuntimeException e) { fail("INPUT_FAILURE: " + e.getClass().getSimpleName()); }
	}

	/** Independent watchdog enforces a hard key lease even if dialogue observations stop. */
	synchronized void watchdog(boolean observationsFresh) {
		if (held && (clock.getAsLong() >= heldUntil || clock.getAsLong() - holdStarted >= 30_000)) release();
		if (active && !observationsFresh) fail("DIALOGUE_UNAVAILABLE: client observations stopped");
	}

	synchronized Map<String, Object> cancel(String reason) {
		if (active) finish("CANCELLED", reason); else release();
		return status();
	}
	synchronized void releaseOnly() { release(); }
	synchronized void fail(String reason) { finish("STALLED", reason); }
	private void finish(String end, String reason) {
		active = false; state = end; error = reason;
		release();
	}
	private void release() {
		if (held) {
			try { input.releaseSpace(); held = false; }
			catch (RuntimeException e) { error = "INPUT_RELEASE_FAILED: watchdog will retry release, never key-down"; }
		}
	}

	static String match(List<String> shown, List<String> expected) {
		String selected = null;
		for (String want : expected) for (String have : shown) {
			if (!QuestLabUi.norm(have).equals(QuestLabUi.norm(want))) continue;
			if (selected != null && !QuestLabUi.norm(selected).equals(QuestLabUi.norm(have))) return null;
			selected = have;
		}
		return selected; // Ambiguous multiple matches are not a license to guess the first option.
	}

	synchronized Map<String, Object> status() {
		Map<String, Object> m = new LinkedHashMap<>();
		m.put("success", true); m.put("id", id); m.put("active", active); m.put("state", state);
		m.put("error", error); m.put("heldKeys", held ? List.of("SPACE") : List.of());
		m.put("verified", !held && ("COMPLETE".equals(state) || "CHOICE_REACHED".equals(state)));
		m.put("verificationScope", "Dialogue transition/end only, never quest completion or exclusive input causality");
		m.put("transitions", transitions); m.put("verifiedChoices", verifiedChoices);
		m.put("elapsedMs", id.isEmpty() ? 0 : clock.getAsLong() - started);
		m.put("maxKeyHoldMs", MAX_HOLD_MS);
		return m;
	}
	synchronized List<Map<String, Object>> history() { return new ArrayList<>(history); }
}
