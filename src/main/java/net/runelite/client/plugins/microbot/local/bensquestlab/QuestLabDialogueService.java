package net.runelite.client.plugins.microbot.local.bensquestlab;

import java.awt.event.KeyEvent;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import net.runelite.api.Client;
import net.runelite.api.GameState;
import net.runelite.api.widgets.Widget;
import net.runelite.client.plugins.microbot.Microbot;
import net.runelite.client.plugins.microbot.questhelper.questinfo.QuestHelperQuest;
import net.runelite.client.plugins.microbot.util.bank.Rs2Bank;
import net.runelite.client.plugins.microbot.util.dialogues.Rs2Dialogue;
import net.runelite.client.plugins.microbot.util.inventory.Rs2Inventory;
import net.runelite.client.plugins.microbot.util.keyboard.Rs2Keyboard;
import net.runelite.client.plugins.microbot.util.widget.Rs2Widget;

/** Client-tick observation, background choice dispatch, and an independent release watchdog. */
final class QuestLabDialogueService {
	private final BensQuestLabConfig config;
	private final QuestLabRecorder recorder;
	private final QuestLabReplayScript script;
	private final Supplier<String> identityGuard;
	private final Supplier<Map<String, Object>> identity;
	private final ScheduledExecutorService choices = Executors.newSingleThreadScheduledExecutor(r -> {
		Thread t = new Thread(r, "QuestLab-DialogueChoice"); t.setDaemon(true); return t;
	});
	private final ScheduledExecutorService watchdog = Executors.newSingleThreadScheduledExecutor(r -> {
		Thread t = new Thread(r, "QuestLab-KeyRelease"); t.setDaemon(true); return t;
	});
	final QuestLabDialogueEngine engine;
	private volatile long observedAt;
	private volatile String character = "";
	private volatile String account = "";
	private volatile boolean managed;
	private volatile boolean managedResultPending;
	private volatile QuestLabDialogueEngine.View last = new QuestLabDialogueEngine.View();

	QuestLabDialogueService(BensQuestLabConfig config, QuestLabRecorder recorder, QuestLabReplayScript script,
			Supplier<String> identityGuard, Supplier<Map<String, Object>> identity) {
		this.config = config; this.recorder = recorder; this.script = script;
		this.identityGuard = identityGuard; this.identity = identity;
		engine = new QuestLabDialogueEngine(new QuestLabDialogueEngine.Input() {
			public void holdSpace() {
				// Fresh state and key dispatch share the client thread. No sleeping keyPress or queued key-down.
				QuestLabDialogueEngine.View now = read(Microbot.getClient());
				if (!"CONTINUE".equals(now.state()) || !now.refusal.isEmpty()) throw new IllegalStateException("Dialogue changed before key down");
				Rs2Keyboard.keyHold(KeyEvent.VK_SPACE);
			}
			public void releaseSpace() { Microbot.getClientThread().invoke(() -> Rs2Keyboard.keyRelease(KeyEvent.VK_SPACE)); }
			public void choose(String text) {
				String fingerprint = last.fingerprint();
				String operation = String.valueOf(engine.status().get("id"));
				choices.execute(() -> {
					if (!engine.active() || !operation.equals(engine.status().get("id"))) return;
					QuestLabDialogueEngine.View current = observe();
					if (!current.refusal.isEmpty() || !current.fingerprint().equals(fingerprint)) {
						engine.fail("STATE_CHANGED: choice dispatch cancelled before input"); return;
					}
					try {
						if (!Rs2Dialogue.clickOption(text, true)) engine.fail("CHOICE_UNRECOGNIZED: choice input was not accepted; inspect before retry");
					} catch (RuntimeException e) { engine.fail("INPUT_FAILURE: choice dispatch"); }
				});
			}
		}, () -> TimeUnit.NANOSECONDS.toMillis(System.nanoTime()));
		watchdog.scheduleWithFixedDelay(() -> {
			try { engine.watchdog(System.nanoTime() - observedAt < TimeUnit.SECONDS.toNanos(2)); }
			catch (RuntimeException ignored) { /* No new input is issued by the watchdog. */ }
		}, 50, 50, TimeUnit.MILLISECONDS);
	}

	boolean active() { return engine.active(); }

	Map<String, Object> start(boolean fromQuest, long timeout, boolean stopAtChoice, List<String> expected) {
		if (timeout < 1000 || timeout > 300_000) return QuestLabApi.msg(false, "INVALID_ARGUMENT: timeout_ms must be 1000..300000");
		if (engine.active()) return engine.status();
		if (!fromQuest && (script.managedQuestActive() || script.busy())) return QuestLabApi.msg(false, "DRIVER_BUSY: another input owner is active");
		account = QuestLabPaths.account();
		character = String.valueOf(identity.get().getOrDefault("loggedInCharacter", ""));
		QuestLabDialogueEngine.View v = observe();
		if (!v.refusal.isEmpty() || !v.loggedIn) return QuestLabApi.msg(false, v.refusal.isEmpty() ? "NOT_LOGGED_IN" : v.refusal);
		observedAt = System.nanoTime(); managed = fromQuest; managedResultPending = fromQuest;
		return engine.start(timeout, stopAtChoice, expected);
	}

	/** A small read on each client tick; never sleeps or waits for a worker. */
	void onClientTick(Client client) {
		if (!engine.active()) return;
		try {
			last = read(client); observedAt = System.nanoTime(); engine.tick(last);
		} catch (RuntimeException e) { engine.fail("DIALOGUE_UNAVAILABLE: client observation failed"); }
	}

	QuestLabDialogueEngine.View observe() {
		return Microbot.getClientThread().runOnClientThreadOptional(() -> read(Microbot.getClient()))
				.orElseGet(QuestLabDialogueEngine.View::new);
	}

	/** Client thread only. Reads known dialogue surfaces, never returns arbitrary widget trees or protected text. */
	private QuestLabDialogueEngine.View read(Client c) {
		QuestLabDialogueEngine.View v = new QuestLabDialogueEngine.View();
		v.loggedIn = c != null && c.getGameState() == GameState.LOGGED_IN;
		if (!v.loggedIn) { v.refusal = "NOT_LOGGED_IN"; return v; }
		String refusal = identityGuard.get();
		if (refusal != null) { v.refusal = refusal; return v; }
		if (!account.isEmpty() && (!account.equals(QuestLabPaths.account()) || !character.equals(identity.get().get("loggedInCharacter")))) {
			v.refusal = "ACCOUNT_MISMATCH: dialogue is pinned to its original character"; return v;
		}
		if (script.managedQuestActive() && !script.managedQuestGuidanceMatches(c)) {
			v.refusal = "QUEST_HELPER_CHANGED: selected quest changed"; return v;
		}
		if (!config.allowBridgeAutomation() || !config.chatGptMayAct() || !config.chatGptMcp()) {
			v.refusal = "PERMISSION_DENIED: dialogue action permissions disabled"; return v;
		}
		if (Rs2Bank.isBankPinWidgetVisible() || QuestLabUi.amountPromptOpen(c)
				|| Rs2Widget.isWidgetVisible(12, 1) || Rs2Widget.isWidgetVisible(465, 0)
				|| Rs2Widget.isWidgetVisible(300, 0) || Rs2Widget.isWidgetVisible(335, 0)
				|| Rs2Widget.isWidgetVisible(334, 0) || Rs2Widget.isWidgetVisible(633, 0)) {
			v.refusal = "PROTECTED_INTERFACE: keyboard input refused"; return v;
		}
		QuestLabPolicy policy = new QuestLabPolicy(config);
		if (Rs2Inventory.items().anyMatch(i -> policy.isProtected(i.getId()))) {
			v.refusal = "PROTECTED_ITEM: dialogue may transfer a protected ingredient"; return v;
		}
		v.available = true;
		v.continued = Rs2Dialogue.hasContinue();
		v.choiceVisible = Rs2Dialogue.hasSelectAnOption();
		v.cutscene = Rs2Dialogue.isInCutScene();
		v.open = Rs2Dialogue.isInDialogue() || Rs2Widget.isWidgetVisible(231, 0) || Rs2Widget.isWidgetVisible(217, 0) || Rs2Widget.isWidgetVisible(229, 0);
		v.text = dialogueText(c);
		v.page = dialoguePage(c);
		v.guide = recorder.qhQuestName() + "|" + recorder.qhStepClass() + "|" + recorder.qhStepText();
		if (v.choiceVisible) {
			List<Widget> visible = Rs2Dialogue.getDialogueOptions();
			List<String> opts = new ArrayList<>();
			if (visible != null) for (Widget w : visible) {
				if (w != null && !w.isHidden() && w.getText() != null && !QuestLabUi.norm(w.getText()).isEmpty()) opts.add(QuestLabSnapshot.strip(w.getText()));
			}
			v.options = opts;
		}
		QuestHelperQuest q = recorder.targetQuest();
		v.quest = q == null ? "" : q.getName();
		v.stage = QuestVarIndex.value(c, q);
		// Full guide reflection is needed only for a choice, not on ordinary dialogue frames.
		if (v.choiceVisible) {
			QhStepReader.Guided g = QhStepReader.read(c);
			if (g != null && (v.quest.isEmpty() || v.quest.equals(g.quest))) v.expected = g.dialogue;
		}
		return v;
	}

	static String dialogueText(Client c) {
		for (int[] id : new int[][]{{231, 4}, {217, 4}, {229, 1}, {229, 3}, {231, 6}}) {
			Widget w = c.getWidget(id[0], id[1]);
			if (w != null && !w.isHidden() && w.getText() != null) {
				String text = QuestLabSnapshot.strip(w.getText());
				if (!text.isEmpty()) return text;
			}
		}
		return "";
	}
	private static String dialoguePage(Client c) {
		for (int group : new int[]{231, 217, 229, 219, 193, 11}) if (Rs2Widget.isWidgetVisible(group, 0)) return String.valueOf(group);
		return "";
	}

	Map<String, Object> detailed() {
		Map<String, Object> m = new LinkedHashMap<>(engine.status());
		QuestLabDialogueEngine.View v = observe();
		m.put("observedState", v.state()); m.put("options", v.options); m.put("text", v.text);
		m.put("textReadable", !v.text.isEmpty());
		m.put("continueVisible", v.continued); m.put("cutscene", v.cutscene); m.put("refusal", v.refusal);
		m.put("questStage", v.stage); m.put("guideChoices", v.expected);
		m.put("managedByQuest", managed && engine.active());
		return m;
	}
	Map<String, Object> status() { return engine.status(); }
	Map<String, Object> focusStatus() {
		Map<String, Object> m = new LinkedHashMap<>();
		Boolean focused = Microbot.getClientThread().runOnClientThreadOptional(() -> Microbot.getClient().getCanvas().isFocusOwner()).orElse(false);
		QuestLabDialogueEngine.View v = observe();
		m.put("canvasFocused", focused); m.put("loggedIn", v.loggedIn); m.put("refusal", v.refusal);
		m.put("note", "Canvas focus is observed; acceptance of injected input is established only by game-state transitions, not dispatch.");
		return m;
	}
	Map<String, Object> cancel(String reason) { managedResultPending = false; return engine.cancel(reason); }
	void releaseForGameStateChange() { engine.releaseOnly(); }

	/** Consumed on the script thread; continuation never waits on network or a per-page tool call. */
	boolean driveManagedDialogue() {
		if (engine.active()) return true;
		if (managedResultPending) {
			managedResultPending = false;
			Map<String, Object> result = engine.status();
			if (!Boolean.TRUE.equals(result.get("verified"))) { script.pause(String.valueOf(result.get("error"))); return true; }
		}
		QuestLabDialogueEngine.View v = observe();
		if ("NO_DIALOGUE".equals(v.state())) return false;
		if (!v.available || !v.refusal.isEmpty()) { script.pause(v.refusal.isEmpty() ? "DIALOGUE_UNAVAILABLE" : v.refusal); return true; }
		start(true, 180_000, false, List.of());
		return true;
	}
	void shutdown() {
		engine.cancel("Plugin stopped"); choices.shutdownNow(); watchdog.shutdownNow();
	}
}
