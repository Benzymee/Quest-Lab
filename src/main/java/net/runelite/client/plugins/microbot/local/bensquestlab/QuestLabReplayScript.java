package net.runelite.client.plugins.microbot.local.bensquestlab;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import javax.inject.Singleton;
import net.runelite.api.Client;
import net.runelite.api.Item;
import net.runelite.api.ItemContainer;
import net.runelite.api.QuestState;
import net.runelite.api.coords.WorldPoint;
import net.runelite.client.plugins.microbot.Microbot;
import net.runelite.client.plugins.microbot.Script;
import net.runelite.client.plugins.microbot.agentserver.handler.ScriptHeartbeatRegistry;
import net.runelite.client.plugins.microbot.api.npc.models.Rs2NpcModel;
import net.runelite.client.plugins.microbot.api.tileobject.models.Rs2TileObjectModel;
import net.runelite.client.plugins.microbot.local.banlog.BanLogCollector;
import net.runelite.client.plugins.microbot.local.benactionlog.BenActionLog;
import net.runelite.client.plugins.microbot.local.bencommon.BenBank;
import net.runelite.client.plugins.microbot.questhelper.questinfo.QuestHelperQuest;
import net.runelite.client.plugins.microbot.util.combat.Rs2Combat;
import net.runelite.client.plugins.microbot.util.dialogues.Rs2Dialogue;
import net.runelite.client.plugins.microbot.util.grounditem.Rs2GroundItem;
import net.runelite.client.plugins.microbot.util.inventory.Rs2Inventory;
import net.runelite.client.plugins.microbot.util.player.Rs2Player;
import net.runelite.client.plugins.microbot.util.walker.Rs2Walker;
import net.runelite.client.plugins.microbot.util.walker.WalkerState;
import net.runelite.client.plugins.microbot.util.widget.Rs2Widget;

/**
 * Quest Lab's automation loop (600 ms). Always scheduled while the plugin is on, but it only
 * acts when a run is active (Replay / Quest Helper / Smart) or a one-shot steer is queued.
 *
 * <p>Every tick re-derives from observed state: the quest's own progress value picks the
 * recorded step, so a run can start (or resume) at any stage. One game action per tick; a
 * click only counts once its effect is observed (dialogue, items, xp, animation, movement,
 * quest progress).
 */
@Singleton
public class QuestLabReplayScript extends Script {
	static final String SLUG = "bens-quest-lab";
	static final String HEARTBEAT = "BensQuestLabPlugin";
	private static final int WAIT_AFTER_STEP_TICKS = 8;
	private static final int MAX_WALK_NO_PROGRESS = 6;

	enum Result { DONE, WORKING, FAILED, UNCONFIRMED }

	private final BenActionLog actionLog = BenActionLog.forScript(SLUG);
	private final BanLogCollector banLogCollector = BanLogCollector.getInstance();
	private final QuestLabAnalyzer analyzer = new QuestLabAnalyzer();

	// Shared with GUI / bridge / overlay.
	volatile String status = "Idle";
	volatile QuestLabMode runMode = QuestLabMode.RECORD_ONLY;
	volatile boolean automationActive;
	volatile boolean userPaused;
	volatile String pauseReason = "";
	volatile String targetLabel = "-";
	volatile WorldPoint targetTile;
	volatile int actionsDone;
	volatile int actionsSkipped;
	volatile int stagesAdvanced;
	volatile int questHelperHandoffs;
	volatile int plansLoaded;
	volatile int stagesCovered;
	volatile Instant started = Instant.now();
	volatile String lastFinish = "";
	volatile List<String> missingItems = new ArrayList<>();

	private BensQuestLabConfig config;
	private QuestLabRecorder recorder;
	private QuestLabIntegrations integrations;
	private QuestWikiStore wiki;
	volatile int wikiAnswers;
	private Consumer<String> onFinished = s -> { };

	private volatile QuestLabMode pendingStart;
	private volatile boolean pendingBridgeStart;
	private volatile boolean bridgeRun;
	private volatile Runnable oneShot;
	private volatile boolean resumeRequested;
	private volatile boolean stopRequested;

	// Loop-thread state.
	private QuestHelperQuest quest;
	private final Map<Integer, QuestPlan.Step> planIndex = new HashMap<>();
	private final List<String> allDialogue = new ArrayList<>();
	private final List<QuestPlan.ItemCount> toBring = new ArrayList<>();
	private int stage = -1;
	private int unconfirmedStage = -1;
	private int pointer;
	private int attempts;
	private int loops;
	private int waitAfterStep;
	private int unknownOptionTicks;
	private final QuestLabDialogueGuard dialogueGuard = new QuestLabDialogueGuard();
	private final QuestLabDialogueGuard remoteDialogueGuard = new QuestLabDialogueGuard();
	private int bestDistance = Integer.MAX_VALUE;
	private int walkNoProgress;
	private int walkUnreachable;
	private long lastProgressAt;
	private boolean delegating;
	private String delegatedSignature = "";
	private int planGaveUpStage = -1;
	private String guidedSignature = "";
	private int guidedFails;
	private int guidedDone;
	private int guidedWaitTicks;
	volatile int guidedSteps;
	volatile QhStepReader.Guided lastGuided;
	private boolean qhSaved;
	private boolean savedQhAutopilot;
	private int qhReassertTicks;
	private int errors;
	private String lastLoggedStatus;
	private QuestLabQuestRun questRun;
	volatile QuestLabDialogueService dialogueService;
	/** The autonomous quest supervisor's heartbeat; runs on this loop even while logged out. */
	volatile Runnable supervisorTick;
	private QuestHelperQuest managedQuest;
	private java.util.function.Supplier<Result> managedEmote;
	private String managedEmoteName = "";
	volatile java.util.function.Supplier<Map<String, Object>> questRunIdentity = java.util.Collections::emptyMap;

	Map<String, Object> startQuestRun(String name, String requestId) {
		if (requestId != null && requestId.length() > 128) return QuestLabApi.msg(false, "requestId must be at most 128 characters");
		QuestHelperQuest selected = QuestVarIndex.find(name);
		if (selected == null || !selected.getName().equalsIgnoreCase(name.trim())) {
			return QuestLabApi.msg(false, "An exact Quest Helper quest display name is required");
		}
		Map<String, Object> identity = questRunIdentity.get();
		return questRun.start(selected.getName(), QuestLabPaths.account(),
				String.valueOf(identity.getOrDefault("loggedInCharacter", "")), requestId);
	}

	Map<String, Object> questStatus(String id) { return questRun.status(id); }
	Map<String, Object> stopQuestRun(String id) { return questRun.stop(id); }
	Map<String, Object> pauseQuestRun(String id) { return questRun.pause(id); }
	Map<String, Object> resumeQuestRun(String id) {
		Map<String, Object> identity = questRunIdentity.get();
		return questRun.resume(id, QuestLabPaths.account(), String.valueOf(identity.getOrDefault("loggedInCharacter", "")));
	}
	boolean managedQuestActive() { return questRun != null && questRun.active(); }
	boolean managedQuestGuidanceMatches(Client c) {
		if (managedQuest == null) return false;
		QhStepReader.Guided g = QhStepReader.read(c);
		return g != null && managedQuest.getName().equals(g.quest);
	}


	public BenActionLog actionLog() {
		return actionLog;
	}

	void init(BensQuestLabConfig config, QuestLabRecorder recorder, QuestLabIntegrations integrations,
			QuestWikiStore wiki, Consumer<String> onFinished) {
		this.wiki = wiki;
		this.config = config;
		this.recorder = recorder;
		this.integrations = integrations;
		this.onFinished = onFinished == null ? s -> { } : onFinished;
		questRun = new QuestLabQuestRun(QuestLabPaths.root().resolve("agent/quest-run.json"), new QuestLabQuestRun.Driver() {
			public String refusal(String account, String character) {
				if (!Microbot.isLoggedIn()) return "NOT_LOGGED_IN: persistent quest run stopped on disconnect";
				if (stopRequested) return "EMERGENCY_STOP: reset locally before starting a quest";
				if (!config.allowBridgeAutomation() || !config.chatGptMcp() || !config.chatGptMayAct()) {
					return "PERMISSION_DENIED: quest_run requires both ChatGPT and Bridge/MCP action permissions";
				}
				String error = identityGuard.get();
				if (error != null) return error;
				Map<String, Object> now = questRunIdentity.get();
				if (!account.equals(QuestLabPaths.account()) || !character.equals(now.get("loggedInCharacter"))
						|| !Boolean.TRUE.equals(now.get("mayAct"))) return "ACCOUNT_MISMATCH: quest run is pinned to its original character";
				if (integrations.questHelperAutopilot()) return "DRIVER_BUSY: Quest Helper autopilot is enabled";
				if (managedQuest != null && !guidedSignature.isEmpty()
						&& !managedQuest.getName().equals(integrations.selectedQuestHelperQuest())) {
					return "QUEST_HELPER_CHANGED: selected quest changed during the run";
				}
				return null;
			}
			public boolean busy() {
				return dialogueBusy() || automationActive || pendingStart != null || oneShot != null || currentJob != null || !jobQueue.isEmpty();
			}
			public void start(String name) {
				managedQuest = QuestVarIndex.find(name);
				pendingBridgeStart = true;
				guidedSignature = "";
				guidedWaitTicks = guidedDone = guidedFails = 0;
				lastGuided = null;
				managedEmote = null; managedEmoteName = "";
				begin(QuestLabMode.QH_GUIDED);
			}
			public void stop(String reason) {
				if (managedQuest == null) return; // A queued reservation must not cancel somebody else's driver.
				pendingStart = null;
				pendingBridgeStart = false;
				stopAutomation(reason);
				managedQuest = null;
			}
			public QuestLabQuestRun.Progress progress(String name) {
				QuestLabQuestRun.Progress p = new QuestLabQuestRun.Progress();
				p.active = automationActive;
				p.blocked = userPaused;
				p.reason = userPaused ? pauseReason : status;
				p.step = targetLabel;
				p.stage = Microbot.getClientThread().runOnClientThreadOptional(() ->
						QuestVarIndex.value(Microbot.getClient(), QuestVarIndex.find(name))).orElse(-1);
				p.actions = actionsDone;
				QhStepReader.Guided observed = Microbot.getClientThread().runOnClientThreadOptional(() -> QhStepReader.read(Microbot.getClient())).orElse(null);
				if (observed != null && name.equals(observed.quest)) {
					p.token = observed.signature;
					p.requirementsMet = !observed.requirements.isEmpty() && observed.missingItems.isEmpty();
				}
				p.completed = Microbot.getClientThread().runOnClientThreadOptional(() ->
						QuestVarIndex.state(Microbot.getClient(), QuestVarIndex.find(name)) == QuestState.FINISHED).orElse(false);
				return p;
			}
		});
	}

	void startLoop() {
		if (mainScheduledFuture != null && !mainScheduledFuture.isDone()) {
			return;
		}
		stopRequested = false;
		status = "Idle";
		mainScheduledFuture = scheduledExecutorService.scheduleWithFixedDelay(() -> {
			try {
				if (questRun != null) questRun.tick();
				Runnable sup = supervisorTick;
				if (sup != null) {
					try {
						sup.run();
					} catch (RuntimeException e) {
						actionLog.error("supervisor", e);
					}
				}
				if (!Microbot.isLoggedIn() || !super.run()) {
					return;
				}
				Runnable os = oneShot;
				if (os != null) {
					oneShot = null;
					os.run();
				}
				if (jobTick()) {
					logStatus();
					return;
				}
				QuestLabMode pending = pendingStart;
				if (pending != null) {
					pendingStart = null;
					begin(pending);
				}
				if (!automationActive) {
					if (!status.startsWith("Idle") && !status.startsWith("Finished") && !status.startsWith("Stopped")) {
						status = "Idle";
					}
					return;
				}
				banLogCollector.checkForStalls();
				ScriptHeartbeatRegistry.recordHeartbeat(HEARTBEAT);
				if (resumeRequested) {
					resumeRequested = false;
					lastProgressAt = System.currentTimeMillis();
					unknownOptionTicks = 0;
				}
				if (bridgeRun && !userPaused && identityGuard.get() != null) {
					pause(identityGuard.get());
				}
				if (userPaused) {
					if (integrations.questHelperAutopilot()) {
						integrations.setQuestHelperAutopilot(false);
					}
					status = "Paused: " + pauseReason;
					logStatus();
					return;
				}
				if (integrations.questHelperAutopilot()) {
					integrations.setQuestHelperAutopilot(false);
					pause("Quest Helper autopilot was enabled during a Quest Lab run; disabled to prevent two drivers");
					return;
				}
				tick();
				logStatus();
				errors = 0;
			} catch (Exception ex) {
				if (ex instanceof InterruptedException) {
					Thread.currentThread().interrupt();
					return;
				}
				Microbot.logStackTrace("Bens Quest Lab", ex);
				actionLog.error("tick", ex);
				if (managedQuestActive()) {
					questRun.interrupt("Quest driver exception; input may have been issued. Inspect before restarting.");
					return;
				}
				status = "Action failed; retrying (" + ++errors + "/5)";
				if (errors >= 5) {
					finish("Stopped after 5 errors in a row; see the Console tab");
				}
			}
		}, 0, 600, TimeUnit.MILLISECONDS);
	}

	// ── controls (any thread) ───────────────────────────────────────────────

	void requestStart(QuestLabMode mode) {
		requestStart(mode, false);
	}

	void clearPendingControls() {
		stopRequested = true;
		if (dialogueService != null) dialogueService.cancel("Emergency stop");
		if (questRun != null) questRun.interrupt("Emergency stop or controls cleared");
		pendingStart = null;
		pendingBridgeStart = false;
		oneShot = null;
		resumeRequested = false;
	}

	void requestStart(QuestLabMode mode, boolean fromBridge) {
		if (dialogueBusy()) { actionLog.warn("Dialogue owns input; cancel it before starting another driver"); return; }
		if (managedQuestActive()) {
			actionLog.warn("A persistent quest run owns the input driver; use quest_stop first");
			return;
		}
		if (mode == null || !mode.isAutomated()) {
			return;
		}
		if (fromBridge && stopRequested) {
			actionLog.warn("Remote start refused: emergency stop is latched");
			return;
		}
		if (automationActive) {
			actionLog.warn("A run is already active (" + runMode.label() + "); stop it first");
			return;
		}
		pendingBridgeStart = fromBridge;
		stopRequested = false;
		pendingStart = mode;
		actionLog.info("Steer: start " + mode.label());
	}

	boolean isEmergencyStopLatched() {
		return stopRequested;
	}

	void togglePause() {
		if (!automationActive) {
			actionLog.info("Steer: Pause clicked with no run active");
			return;
		}
		if (userPaused) {
			resume();
		} else {
			pause("paused from the Steering tab");
		}
	}

	void resume() {
		if (managedQuestActive()) {
			actionLog.warn("Persistent quest blockers require inspection and a new quest_run, not Resume");
			return;
		}
		cancelJobs("run resumed");
		dialogueGuard.reset();
		remoteDialogueGuard.reset();
		userPaused = false;
		pauseReason = "";
		resumeRequested = true;
		actionLog.info("Resumed");
	}

	void requestWalkToQuestHelperStep() {
		if (managedQuestActive()) {
			actionLog.warn("Use quest_stop before manually requesting another walk");
			return;
		}
		WorldPoint tile = recorder.qhStepTile();
		if (tile == null) {
			actionLog.warn("Steer: Quest Helper has no step tile right now (select a quest in Quest Helper)");
			return;
		}
		actionLog.info("Steer: walking to the Quest Helper step at " + fmt(tile));
		oneShot = () -> {
			targetTile = tile;
			targetLabel = "Quest Helper step";
			WalkerState s = Rs2Walker.walkWithStateUntil(tile, 3, () -> !isRunning());
			actionLog.walk("Quest Helper step walk: " + s);
		};
	}

	void requestReloadPlans() {
		oneShot = () -> {
			QuestHelperQuest q = quest != null ? quest : resolveQuest();
			if (q == null) {
				actionLog.warn("Reload plans: no quest selected");
				return;
			}
			loadPlans(q);
		};
	}

	// ── run lifecycle (loop thread) ─────────────────────────────────────────

	private void begin(QuestLabMode mode) {
		if (stopRequested) {
			return;
		}
		if (mode == QuestLabMode.QUEST_HELPER) {
			status = "Idle: Quest Helper autopilot is not started by Quest Lab; enable it manually in Quest Helper";
			actionLog.warn(status);
			return;
		}
		cancelJobs("run started");
		if (pendingBridgeStart && !config.allowBridgeAutomation()) {
			pendingBridgeStart = false;
			status = "Idle: Bridge/MCP action permission was revoked";
			return;
		}
		if (pendingBridgeStart && identityGuard.get() != null) {
			pendingBridgeStart = false;
			status = "Idle: " + identityGuard.get();
			return;
		}
		bridgeRun = pendingBridgeStart;
		pendingBridgeStart = false;
		quest = managedQuest != null ? managedQuest : resolveQuest();
		dialogueGuard.reset();
		if (quest == null) {
			lastFinish = "Set the Quest option (or select the quest in Quest Helper) before starting a run";
			status = "Idle: " + lastFinish;
			actionLog.error(lastFinish);
			return;
		}
		recorder.setTargetQuest(quest);
		planIndex.clear();
		allDialogue.clear();
		toBring.clear();
		if (mode != QuestLabMode.QUEST_HELPER && managedQuest == null) {
			loadPlans(quest);
			if (planIndex.isEmpty() && mode == QuestLabMode.REPLAY) {
				lastFinish = "No analysed recording of " + quest.getName() + " yet. Record it in Record only mode first, "
						+ "or use Smart / Quest Helper mode.";
				status = "Idle: " + lastFinish;
				actionLog.error(lastFinish);
				return;
			}
		}
		if (mode != QuestLabMode.REPLAY && !integrations.questHelperActive()) {
			integrations.enableQuestHelper();
		}
		// Only one driver at a time: Quest Helper's autopilot stays off unless it is driving.
		savedQhAutopilot = integrations.questHelperAutopilot();
		qhSaved = true;
		integrations.setQuestHelperAutopilot(false);

		runMode = mode;
		stage = -1;
		unconfirmedStage = -1;
		pointer = attempts = loops = waitAfterStep = unknownOptionTicks = errors = 0;
		actionsDone = actionsSkipped = stagesAdvanced = questHelperHandoffs = 0;
		delegating = false;
		resetWalk();
		started = Instant.now();
		lastProgressAt = System.currentTimeMillis();
		userPaused = false;
		pauseReason = "";
		lastFinish = "";
		banLogCollector.attachToActionLog(actionLog);
		banLogCollector.onScriptStart(SLUG, BensQuestLabPlugin.version, "Quest Lab " + mode.label() + ": " + quest.getName());
		if (stopRequested) {
			return;
		}
		automationActive = true;
		if (stopRequested) {
			stopAutomation("emergency stop during startup");
			return;
		}
		recorder.custom("auto", map("what", "start " + mode.name(), "quest", quest.getName()));
		actionLog.state(null, mode.name(), quest.getName());
		actionLog.info("Run started: " + mode.label() + " for " + quest.getName()
				+ (planIndex.isEmpty() ? "" : " (" + plansLoaded + " recordings, " + planIndex.size() + " stages known)"));

		if (mode == QuestLabMode.QUEST_HELPER) {
			startQuestHelperDriving();
		}
		wikiAnswers = 0;
		QuestWikiInfo info = wiki == null ? null
				: managedQuest == null && config.wikiAutoFetch() ? wiki.getOrFetch(quest.getName()) : wiki.cached(quest.getName());
		if (info != null) {
			if (!info.requirements.isEmpty()) {
				actionLog.info("Wiki requirements: " + String.join("; ", info.requirements));
			}
			if (!info.items.isEmpty()) {
				actionLog.info("Wiki items: " + String.join("; ", info.items));
			}
		}
		checkItems();
	}

	/** Ends the run (any thread). Restores Quest Helper's autopilot and the Rs2Antiban profile. */
	synchronized void stopAutomation(String reason) {
		if (dialogueService != null) dialogueService.cancel(reason);
		if (!automationActive) {
			return;
		}
		cancelJobs("run stopped");
		automationActive = false;
		userPaused = false;
		delegating = false;
		try {
			Rs2Walker.clearWalkingRoute("Bens Quest Lab stop");
		} catch (RuntimeException ignored) {
		}
		if (qhSaved) {
			integrations.setQuestHelperAutopilot(false);
			qhSaved = false;
		}
		ScriptHeartbeatRegistry.remove(HEARTBEAT);
		banLogCollector.onScriptStop(reason);
		banLogCollector.detachFromActionLog();
		recorder.custom("auto", map("what", "stop", "reason", reason));
		targetTile = null;
		targetLabel = "-";
		lastFinish = reason;
		status = "Stopped: " + reason;
		actionLog.info("Run ended: " + reason);
	}

	private void finish(String reason) {
		stopAutomation(reason);
		status = "Finished: " + reason;
		Microbot.log("[Bens] Quest Lab: " + reason);
		try {
			onFinished.accept(reason);
		} catch (RuntimeException ignored) {
		}
	}

	void pause(String reason) {
		if (dialogueService != null) dialogueService.cancel(reason);
		userPaused = true;
		try {
			Rs2Walker.clearWalkingRoute("Bens Quest Lab paused");
		} catch (RuntimeException ignored) {
		}
		pauseReason = reason;
		actionLog.warn("Paused: " + reason);
		Microbot.log("[Bens] Quest Lab paused: " + reason);
		if (delegating) {
			integrations.setQuestHelperAutopilot(false);
		}
	}

	@Override
	public void shutdown() {
		if (dialogueService != null) { dialogueService.shutdown(); dialogueService = null; }
		if (questRun != null) questRun.interrupt("Plugin stopped; explicit restart required");
		cancelJobs("plugin stopped");
		stopAutomation("Plugin stopped");
		pendingStart = null;
		pendingBridgeStart = false;
		oneShot = null;
		super.shutdown();
	}

	// ── main tick ───────────────────────────────────────────────────────────

	private void tick() {
		Client client = Microbot.getClient();
		if (questFinished(client)) {
			finish(quest.getName() + " complete");
			return;
		}
		int now = readStage(client);
		if (now < 0) {
			status = "Reading quest progress";
			if (managedQuestActive() && System.currentTimeMillis() - lastProgressAt > 30_000) {
				pause("QUEST_STATE_UNAVAILABLE: could not read quest progress for 30 seconds");
			}
			return;
		}
		if (now != stage) {
			if (stage != -1) {
				stagesAdvanced++;
				actionLog.state(String.valueOf(stage), String.valueOf(now), quest.getName());
				banLogCollector.onStateChange(String.valueOf(stage), String.valueOf(now));
				recorder.custom("auto", map("what", "stage " + stage + " -> " + now));
			}
			stage = now;
			unconfirmedStage = -1;
			pointer = attempts = loops = waitAfterStep = unknownOptionTicks = 0;
			resetWalk();
			lastProgressAt = System.currentTimeMillis();
			planGaveUpStage = -1;
			if (delegating && runMode != QuestLabMode.QUEST_HELPER) {
				endDelegation("stage moved on to " + stage + ", Quest Lab takes over again");
			}
		}
		if (System.currentTimeMillis() - lastProgressAt > config.stallMinutes() * 60_000L) {
			banLogCollector.checkForStalls();
			pause("no quest progress for " + config.stallMinutes() + " min at stage " + stage + " (" + targetLabel + ")");
			return;
		}
		if (unconfirmedStage == stage) {
			pause("Stage " + stage + " has an unverified interaction; it cannot be retried by Resume. Stop the run and inspect manually");
			return;
		}

		if (delegating && runMode != QuestLabMode.QUEST_HELPER && !delegatedSignature.isEmpty()
				&& !delegatedSignature.equals(currentQhSignature())) {
			endDelegation("Quest Helper finished the step it was given");
		}
		if (runMode == QuestLabMode.QUEST_HELPER || delegating) {
			superviseQuestHelper();
			return;
		}

		boolean guided = runMode == QuestLabMode.QH_GUIDED
				|| (runMode == QuestLabMode.SMART && (stage == planGaveUpStage || !planIndex.containsKey(stage)));
		QuestPlan.Step step = guided ? null : planIndex.get(stage);
		if (handleDialogue(step)) {
			return;
		}
		if (Rs2Combat.inCombat() && Rs2Player.isInteracting()) {
			status = "Fighting";
			return;
		}
		if (Rs2Player.isAnimating() || Rs2Player.isMoving()) {
			status = "Busy (" + targetLabel + ")";
			return;
		}
		if (guided) {
			guidedTick();
			return;
		}
		if (step == null) {
			unknownStage("stage " + stage + " is not in any recording");
			return;
		}
		if (pointer >= step.actions.size()) {
			if (++waitAfterStep < WAIT_AFTER_STEP_TICKS) {
				status = "Stage " + stage + ": recorded clicks done, waiting for progress";
				BenBank.dismissBlocking();
				return;
			}
			pause("Recorded actions ended but quest stage " + stage + " did not advance; inspect before resuming");
			return;
		}
		QuestPlan.Action action = step.actions.get(pointer);
		targetLabel = QuestLabAnalyzer.describe(action);
		int[] t = action.tile != null ? action.tile : action.stand;
		targetTile = t == null ? null : new WorldPoint(t[0], t[1], t[2]);
		status = "Stage " + stage + " • " + (pointer + 1) + "/" + step.actions.size() + ": " + targetLabel;

		Result r = perform(action);
		if (r == Result.DONE) {
			actionsDone++;
			recorder.custom("auto", map("what", "done " + targetLabel));
			pointer++;
			attempts = 0;
			resetWalk();
		} else if (r == Result.UNCONFIRMED) {
			unconfirmedStage = stage;
			pause("Interaction issued but its intended outcome could not be verified: " + targetLabel);
		} else if (r == Result.FAILED) {
			if (++attempts >= config.actionRetries()) {
				pause("Could not verify " + targetLabel + " after " + attempts + " tries; inspect the game before resuming");
			} else {
				actionLog.info("No effect from " + targetLabel + "; retry " + attempts + "/" + config.actionRetries());
			}
		}
	}

	private void unknownStage(String why) {
		if (config.pauseOnUnknownStage()) {
			pause(why + ". Play this part yourself (it is being recorded), then press Resume");
		} else {
			finish(why);
		}
	}

	// ── Quest Helper guided ─────────────────────────────────────────────────

	/** Same format as {@link QhStepReader.Guided#signature}, from the recorder's per-tick Quest Helper poll. */
	private String currentQhSignature() {
		WorldPoint t = recorder.qhStepTile();
		return recorder.qhQuestName() + "|" + recorder.qhStepClass() + "|" + recorder.qhStepText() + "|"
				+ (t == null ? "" : t.toString());
	}

	/**
	 * One tick of Quest Helper guided: read Quest Helper's current step and perform it with Quest
	 * Lab's engine. Steps Quest Lab cannot do (puzzles, emotes, widgets, sailing), steps that need
	 * items you do not carry, and steps that keep failing block for inspection. Quest Helper's
	 * autopilot is never started as a fallback.
	 */
	private void guidedTick() {
		if (!integrations.questHelperActive()) {
			integrations.enableQuestHelper();
			status = "Waiting for Quest Helper to start";
			return;
		}
		if (!quest.getName().equals(integrations.selectedQuestHelperQuest())) {
			if (managedQuestActive() && !guidedSignature.isEmpty()) {
				pause("QUEST_HELPER_CHANGED: selected quest changed during the persistent run");
				return;
			}
			if (!integrations.selectInQuestHelper(quest)) {
				status = "Opening " + quest.getName() + " in Quest Helper";
				return;
			}
		}
		if (integrations.questHelperAutopilot()) {
			integrations.setQuestHelperAutopilot(false);
		}
		QhStepReader.Guided g = Microbot.getClientThread()
				.runOnClientThreadOptional(() -> QhStepReader.read(Microbot.getClient())).orElse(null);
		lastGuided = g;
		if (g == null) {
			status = "Waiting for Quest Helper's step";
			if (++guidedWaitTicks > 15) {
				guidedWaitTicks = 0;
				beginDelegation("Quest Helper shows no step Quest Lab can read", "");
			}
			return;
		}
		guidedWaitTicks = 0;
		if (!g.signature.equals(guidedSignature)) {
			guidedSignature = g.signature;
			guidedFails = 0;
			guidedDone = 0;
			actionLog.info("Quest Helper step (" + g.stepClass + "): " + g.text);
		}
		targetLabel = "QH: " + (g.text.length() > 80 ? g.text.substring(0, 77) + "\u2026" : g.text);
		targetTile = g.tile == null ? null : new WorldPoint(g.tile[0], g.tile[1], g.tile[2]);
		if (g.action == null) {
			beginDelegation(g.unsupportedReason.isEmpty() ? "step type " + g.stepClass : g.unsupportedReason, g.signature);
			return;
		}
		if (!g.missingItems.isEmpty() && !"PICKUP".equals(g.action.type) && !"WALK".equals(g.action.type)) {
			beginDelegation("Quest Helper lists items you are missing: " + g.missingItems, g.signature);
			return;
		}
		status = "Guided stage " + stage + ": " + QuestLabAnalyzer.describe(g.action);
		Result r = managedQuestActive() ? performManagedStep(g) : perform(g.action);
		if (r == Result.DONE) {
			actionsDone++;
			guidedSteps++;
			recorder.custom("auto", map("what", "guided " + QuestLabAnalyzer.describe(g.action), "qh", g.text));
			if (++guidedDone >= 5) {
				beginDelegation("the step stayed the same after 5 successful clicks", g.signature);
			}
			resetWalk();
		} else if (r == Result.UNCONFIRMED) {
			unconfirmedStage = stage;
			pause("Interaction issued but its intended outcome could not be verified: " + targetLabel);
		} else if (r == Result.FAILED && ++guidedFails >= config.actionRetries()) {
			actionsSkipped++;
			beginDelegation("Quest Lab could not do it after " + guidedFails + " tries", g.signature);
		}
	}

	/** Managed runs never promote a dispatched click or an unrelated event to verified progress. */
	private Result performManagedStep(QhStepReader.Guided g) {
		QuestPlan.Action a = g.action;
		QuestLabPolicy policy = new QuestLabPolicy(config);
		if (policy.isProtected(a.itemId) || policy.isProtected(a.targetItemId)) {
			pause("PROTECTED_ITEM: this guided step references a protected item");
			return Result.WORKING;
		}
		QuestLabSnapshot before = QuestLabSnapshot.capture(recorder);
		if (!before.loggedIn || before.inventory.keySet().stream().anyMatch(policy::isProtected)) {
			pause("PROTECTED_ITEM_OR_STATE: bank protected items before a persistent quest; quest dialogue may consume them");
			return Result.WORKING;
		}
		Result r = perform(a);
		if ("EMOTE".equals(a.type)) return r; // Its stateful executor verifies animation/guide progress before DONE.
		if (r == Result.WORKING || r == Result.FAILED || userPaused) return r;
		QuestLabSnapshot after = QuestLabSnapshot.capture(recorder);
		QuestLabEvidence.Changes changes = QuestLabEvidence.compare(before, after);
		if (!changes.comparable || !after.loggedIn) return Result.UNCONFIRMED;
		if ("WALK".equals(a.type)) return r; // approach verifies arrival, including plane.
		QhStepReader.Guided next = Microbot.getClientThread()
				.runOnClientThreadOptional(() -> QhStepReader.read(Microbot.getClient())).orElse(null);
		boolean guidanceAdvanced = next != null && !g.signature.equals(next.signature)
				&& quest.getName().equals(integrations.selectedQuestHelperQuest());
		if (QuestLabEvidence.questStepConfirmed(a, before, after, guidanceAdvanced)) return Result.DONE;
		return Result.UNCONFIRMED;
	}
	// ── Quest Helper driving ────────────────────────────────────────────────

	private void beginDelegation(String why) {
		beginDelegation(why, "");
	}

	/** Hands control to Quest Helper's autopilot until the stage changes (or, with a signature, until its step changes). */
	private void beginDelegation(String why, String signature) {
		pause("Quest Helper needs manual attention: " + why);
	}

	private void endDelegation(String why) {
		integrations.setQuestHelperAutopilot(false);
		delegating = false;
		delegatedSignature = "";
		guidedSignature = "";
		actionLog.info("Quest Helper done: " + why);
		try {
			Rs2Walker.clearWalkingRoute("Bens Quest Lab takes over from Quest Helper");
		} catch (RuntimeException ignored) {
		}
	}

	private void startQuestHelperDriving() {
		if (!integrations.questHelperActive()) {
			status = "Waiting for Quest Helper to start";
			return;
		}
		if (integrations.selectInQuestHelper(quest)) {
			integrations.setQuestHelperAutopilot(true);
			actionLog.info("Quest Helper autopilot on for " + quest.getName());
		}
	}

	private void superviseQuestHelper() {
		if (!integrations.questHelperActive()) {
			integrations.enableQuestHelper();
			status = "Waiting for Quest Helper to start";
			return;
		}
		if (++qhReassertTicks >= 10) {
			qhReassertTicks = 0;
			if (!quest.getName().equals(integrations.selectedQuestHelperQuest())) {
				integrations.selectInQuestHelper(quest);
			}
			if (!integrations.questHelperAutopilot()) {
				integrations.setQuestHelperAutopilot(true);
			}
		}
		String text = recorder.qhStepText();
		targetLabel = text.isEmpty() ? "Quest Helper" : text;
		targetTile = recorder.qhStepTile();
		status = (delegating ? "Quest Helper (gap) " : "Quest Helper ") + "stage " + stage + ": "
				+ (text.length() > 90 ? text.substring(0, 87) + "…" : text);
	}

	// ── dialogue ────────────────────────────────────────────────────────────

	private boolean handleDialogue(QuestPlan.Step step) {
		if (managedQuestActive() && dialogueService != null) return dialogueService.driveManagedDialogue();
		if (managedQuestActive()) {
			QuestLabSnapshot visible = QuestLabSnapshot.capture(recorder);
			QuestLabPolicy policy = new QuestLabPolicy(config);
			if (!visible.loggedIn || visible.inventory.keySet().stream().anyMatch(policy::isProtected)) {
				pause("PROTECTED_ITEM_OR_STATE: protected inventory or unavailable state; dialogue was not advanced");
				return true;
			}
		}
		if (Rs2Dialogue.isInCutScene()) {
			status = "Cutscene";
			return true;
		}
		if (Rs2Dialogue.hasSelectAnOption()) {
			List<String> shown = recorder.lastOptions();
			if (managedQuestActive()) {
				QuestLabSnapshot before = QuestLabSnapshot.capture(recorder);
				QhStepReader.Guided g = Microbot.getClientThread()
						.runOnClientThreadOptional(() -> QhStepReader.read(Microbot.getClient())).orElse(null);
				String pick = g == null ? null : firstShown(before.options, g.dialogue);
				if (pick == null || !dialogueGuard.allow(stage, before.dialogueText + ":" + pick)) {
					pause("BLOCKED_DIALOGUE: no exact Quest Helper answer for the visible options " + shown);
					return true;
				}
				int effects = recorder.effects();
				Rs2Dialogue.clickOption(pick, true);
				sleepUntil(() -> recorder.effects() != effects, 2400);
				if (!QuestLabEvidence.compare(before, QuestLabSnapshot.capture(recorder)).dialogueChanged) {
					pause("UNCONFIRMED: dialogue choice did not produce an observed dialogue change");
				}
				return true;
			}
			pause("Dialogue choice requires manual confirmation: " + shown + ". Choose it yourself, then Resume");
			status = "Dialogue: unknown options";
			return true;
		}
		if (Rs2Dialogue.hasContinue()) {
			QuestLabSnapshot visible = QuestLabSnapshot.capture(recorder);
			if (!visible.loggedIn || !visible.dialogueAvailable || !visible.continueVisible
					|| !dialogueGuard.allow(stage, visible.dialogueText)) {
				pause("Dialogue repeat guard: dialogue is unavailable, empty or repeated without quest-stage progress; inspect it and Resume manually");
				return true;
			}
			status = "Continuing dialogue";
			int e0 = recorder.effects();
			Rs2Dialogue.clickContinue();
			sleepUntil(() -> recorder.effects() != e0, 1800);
			if (managedQuestActive() && !QuestLabEvidence.compare(visible, QuestLabSnapshot.capture(recorder)).dialogueChanged) {
				pause("UNCONFIRMED: dialogue continue did not produce an observed dialogue change");
			}
			return true;
		}
		dialogueGuard.reset();
		return false;
	}

	private String chooseOption(List<String> shown, QuestPlan.Step step, boolean useWiki) {
		if (shown == null || shown.isEmpty()) {
			return null;
		}
		List<String> candidates = new ArrayList<>();
		if (step != null) {
			candidates.addAll(step.dialogue);
		}
		QhStepReader.Guided g = lastGuided;
		if (g != null && (runMode == QuestLabMode.QH_GUIDED || runMode == QuestLabMode.SMART)) {
			candidates.addAll(0, g.dialogue);
		}
		String recorded = firstShown(shown, candidates);
		if (recorded != null || !useWiki) {
			return recorded;
		}
		// Nothing recorded knows this menu: the wiki quick guide's chat options (the quest path),
		// then the transcript's "Start the quest?" answer.
		QuestWikiInfo info = config.wikiDialogue() && wiki != null && quest != null
				? (config.wikiAutoFetch() ? wiki.getOrFetch(quest.getName()) : wiki.cached(quest.getName())) : null;
		if (info == null) {
			return null;
		}
		List<String> fromWiki = new ArrayList<>();
		int guideStep = QuestWikiStore.matchGuideStep(info, recorder.qhStepText());
		if (guideStep >= 0) {
			// The step Quest Helper is on first: generic answers like "Yes." belong to that conversation.
			for (QuestWikiInfo.ChatOption c : info.guide.get(guideStep).chat) {
				fromWiki.add(c.text);
			}
		}
		for (String s : shown) {
			if (s.toLowerCase(java.util.Locale.ROOT).matches("yes.*") && isStartQuestMenu()) {
				fromWiki.addAll(info.questStartOptions);
				break;
			}
		}
		String pick = firstShown(shown, fromWiki);
		if (pick != null) {
			wikiAnswers++;
			actionLog.info("Dialogue answered from the wiki quick guide: “" + pick + "”");
		}
		return pick;
	}

	private static String firstShown(List<String> shown, List<String> candidates) {
		for (String c : candidates) {
			String want = QuestVarIndex.norm(c);
			for (String s : shown) {
				if (QuestVarIndex.norm(s).equals(want)) {
					return s;
				}
			}
		}
		return null;
	}

	/** The game's "Start the X quest?" confirmation menu. */
	private boolean isStartQuestMenu() {
		try {
			String q = Rs2Dialogue.getQuestion();
			return q != null && q.toLowerCase(java.util.Locale.ROOT).matches(".*start.*quest.*");
		} catch (RuntimeException e) {
			return false;
		}
	}

	void requestWalkToQuestStart() {
		QuestHelperQuest q = quest != null ? quest : resolveQuest();
		QuestWikiInfo info = q == null || wiki == null ? null : wiki.getOrFetch(q.getName());
		if (info == null || info.startTile == null) {
			actionLog.warn("Steer: no wiki start location " + (q == null ? "(no quest selected)" : "for " + q.getName()
					+ (info == null ? " yet (fetching the wiki page; try again in a moment)" : "")));
			return;
		}
		WorldPoint tile = new WorldPoint(info.startTile[0], info.startTile[1], info.startTile[2]);
		actionLog.info("Steer: walking to the start of " + q.getName() + " at " + fmt(tile) + " (" + info.start + ")");
		oneShot = () -> {
			targetTile = tile;
			targetLabel = "Quest start: " + info.start;
			WalkerState s = Rs2Walker.walkWithStateUntil(tile, 4, () -> !isRunning());
			actionLog.walk("Quest start walk: " + s);
		};
	}

	// ── agent jobs (Agent Bridge / MCP actions) ─────────────────────────────

	/** One requested in-game action. Runs on the script thread, one game action per tick, effect-checked. */
	static final class Job {
		final String id;
		final String kind;
		final String label;
		final Map<String, Object> params;
		final QuestPlan.Action action;
		final java.util.function.Supplier<Result> custom;
		volatile String status = "QUEUED";
		volatile String result = "";
		final long createdAt = System.currentTimeMillis();
		volatile long startedAt;
		volatile long finishedAt;
		int attempts;
		int ticks;
		volatile QuestLabSnapshot before;
		volatile QuestLabSnapshot after;
		volatile QuestLabEvidence.Changes changes;
		volatile QuestLabEvidence.Verdict verdict;
		volatile boolean recorded;
		String pendingState;
		String pendingText = "";
		long settleUntil;

		Job(String id, String kind, String label, Map<String, Object> params, QuestPlan.Action action,
				java.util.function.Supplier<Result> custom) {
			this.id = id;
			this.kind = kind;
			this.label = label;
			this.params = params;
			this.action = action;
			this.custom = custom;
		}

		/** Same as {@link #toMap()} without the bulky before/after snapshots, for lists. */
		Map<String, Object> toSummary() {
			Map<String, Object> m = toMap();
			m.remove("before");
			m.remove("after");
			return m;
		}

		Map<String, Object> toMap() {
			Map<String, Object> m = new LinkedHashMap<>();
			QuestLabEvidence.Verdict v = verdict;
			m.put("id", id);
			m.put("actionId", id);
			m.put("kind", kind);
			m.put("action", label);
			m.put("label", label);
			m.put("status", status);
			m.put("accepted", startedAt > 0);
			m.put("verified", v != null && v.verified);
			m.put("outcome", v != null ? v.outcome : "CANCELLED".equals(status) ? "CANCELLED"
					: "QUEUED".equals(status) || "RUNNING".equals(status) ? "PENDING" : status);
			m.put("outcomeReason", v == null ? "" : v.reason);
			m.put("result", result);
			m.put("params", params);
			m.put("createdAt", createdAt);
			m.put("startedAt", startedAt);
			m.put("finishedAt", finishedAt);
			m.put("attempts", attempts);
			m.put("recordingActiveAtCompletion", recorded);
			m.put("recorded", false); // The asynchronous writer cannot confirm durable persistence here.
			if (before != null) {
				m.put("before", before.toMap());
			}
			if (after != null) {
				m.put("after", after.toMap());
			}
			if (changes != null) {
				m.put("changes", changes.toMap());
			}
			return m;
		}

		boolean awaitTerminal(long timeoutMs) throws InterruptedException {
			long deadline = System.currentTimeMillis() + Math.max(0, timeoutMs);
			synchronized (this) {
				while (!terminal(status)) {
					long remaining = deadline - System.currentTimeMillis();
					if (remaining <= 0) break;
					wait(remaining);
				}
				return terminal(status);
			}
		}

	void signalWaiters() {
			synchronized (this) {
				notifyAll();
			}
		}

		private static boolean terminal(String status) {
			return "DONE".equals(status) || "UNCONFIRMED".equals(status) || "FAILED".equals(status)
					|| "CANCELLED".equals(status) || "TIMED_OUT".equals(status) || "BLOCKED".equals(status);
		}
	}

	private static final int JOB_MAX_TICKS = 250;

	/** A custom job that legitimately runs longer than the default limit (fight and skilling loops). */
	interface LongRunning {
		int maxTicks();
	}

	abstract static class LongRunningSupplier implements java.util.function.Supplier<Result>, LongRunning {
		private final int max;

		LongRunningSupplier(int maxTicks) {
			this.max = Math.max(JOB_MAX_TICKS, maxTicks);
		}

		@Override
		public int maxTicks() {
			return max;
		}
	}

	/** Told about every finished job (transaction log). */
	volatile Consumer<Job> jobListener = j -> { };
	private final java.util.concurrent.ConcurrentLinkedQueue<Job> jobQueue = new java.util.concurrent.ConcurrentLinkedQueue<>();
	private final Map<String, Job> jobs = java.util.Collections.synchronizedMap(new LinkedHashMap<String, Job>() {
		@Override
		protected boolean removeEldestEntry(Map.Entry<String, Job> eldest) {
			return size() > 100;
		}
	});
	private final java.util.concurrent.atomic.AtomicInteger jobSeq = new java.util.concurrent.atomic.AtomicInteger();
	private volatile Job currentJob;

	/** Queues an action; refused while a run is driving (pause or stop it first). */
	synchronized Job submit(String kind, String label, Map<String, Object> params, QuestPlan.Action action,
			java.util.function.Supplier<Result> custom) {
		if (stopRequested || managedQuestActive() || dialogueBusy() || (automationActive && !userPaused) || integrations.questHelperAutopilot()) {
			return null;
		}
		Job j = new Job("job-" + jobSeq.incrementAndGet(), kind, label, params, action, custom);
		jobs.put(j.id, j);
		jobQueue.add(j);
		actionLog.info("Agent job queued " + j.id + ": " + label);
		return j;
	}

	Job job(String id) {
		return id == null ? null : jobs.get(id);
	}

	Map<String, Object> awaitJob(String id, long timeoutMs) {
		Job j = job(id);
		if (j == null) return null;
		boolean completed = false;
		boolean interrupted = false;
		try {
			completed = j.awaitTerminal(Math.max(0, Math.min(timeoutMs, 30_000)));
		} catch (InterruptedException e) {
			interrupted = true;
			Thread.currentThread().interrupt();
		}
		Map<String, Object> result = j.toMap();
		result.put("waitTimedOut", !completed && !interrupted && !Job.terminal(j.status));
		result.put("waitInterrupted", interrupted);
		return result;
	}

	List<Map<String, Object>> jobList(int limit) {
		limit = Math.max(1, Math.min(limit, 100));
		List<Map<String, Object>> out = new ArrayList<>();
		synchronized (jobs) {
			for (Job j : jobs.values()) {
				out.add(j.toSummary());
			}
		}
		return out.size() > limit ? new ArrayList<>(out.subList(out.size() - limit, out.size())) : out;
	}

	/** null while the bound character is logged in; any other value refuses and cancels Bridge/MCP work. */
	volatile java.util.function.Supplier<String> identityGuard = () -> null;

	/** True while Quest Lab itself is driving input (a run or any queued/running job). */
	boolean busy() {
		return dialogueBusy() || managedQuestActive() || (automationActive && !userPaused) || currentJob != null || !jobQueue.isEmpty();
	}
	boolean dialogueBusy() { return dialogueService != null && dialogueService.active(); }

	/** Lets a custom job explain itself in its result text. */
	void noteJob(String text) {
		Job j = currentJob;
		if (j != null) j.result = text == null ? "" : text;
	}

	/** Cancels one queued or running job; already dispatched input cannot be undone. */
	synchronized boolean cancelJob(String id, String why) {
		Job j = job(id);
		if (j == null || Job.terminal(j.status)) return false;
		boolean running = currentJob == j;
		if (!running && !jobQueue.remove(j)) return false;
		j.result = why;
		j.finishedAt = System.currentTimeMillis();
		j.status = "CANCELLED";
		j.signalWaiters();
		if (running) {
			currentJob = null;
			try {
				Rs2Walker.clearWalkingRoute("Bens Quest Lab: job cancelled");
			} catch (RuntimeException ignored) {
			}
		}
		return true;
	}

	/** Cancels queued and running jobs and stops any walk. */
	synchronized int cancelJobs(String why) {
		int n = 0;
		Job j;
		while ((j = jobQueue.poll()) != null) {
			j.result = why;
			j.finishedAt = System.currentTimeMillis();
			j.status = "CANCELLED";
			j.signalWaiters();
			n++;
		}
		Job c = currentJob;
		if (c != null) {
			c.result = why;
			c.finishedAt = System.currentTimeMillis();
			c.status = "CANCELLED";
			c.signalWaiters();
			currentJob = null;
			n++;
		}
		try {
			Rs2Walker.clearWalkingRoute("Bens Quest Lab: jobs cancelled");
		} catch (RuntimeException ignored) {
		}
		return n;
	}

	/** One tick of the current job; returns true when a job used this tick. */
	private boolean jobTick() {
		if (dialogueBusy() && !managedQuestActive()) return true;
		if (!config.allowBridgeAutomation()) {
			if (currentJob != null || !jobQueue.isEmpty()) {
				cancelJobs("Bridge/MCP action permission revoked");
			}
			return false;
		}
		String identityError = identityGuard.get();
		if (identityError != null) {
			if (currentJob != null || !jobQueue.isEmpty()) {
				cancelJobs(identityError);
			}
			return false;
		}
		if (integrations.questHelperAutopilot()) {
			if (currentJob != null || !jobQueue.isEmpty()) {
				cancelJobs("Quest Helper autopilot is on; independent drivers cannot be excluded");
			}
			return false;
		}
		if (automationActive && !userPaused) {
			return false;
		}
		Job j = currentJob;
		if (j != null && j.pendingState != null) {
			// The click is done; give its effects a moment to land, then judge it from observed state.
			if (System.currentTimeMillis() >= j.settleUntil && !"CANCELLED".equals(j.status)) {
				completeJob(j);
			}
			return true;
		}
		if (j == null) {
			synchronized (this) {
				j = jobQueue.poll();
				if (j != null) {
					currentJob = j;
					j.status = "RUNNING";
					j.startedAt = System.currentTimeMillis();
				}
			}
			if (j == null) {
				return false;
			}
			if ("CANCELLED".equals(j.status)) {
				return true;
			}
			j.before = QuestLabSnapshot.capture(recorder);
			resetWalk();
			recorder.custom("auto", map("what", "job " + j.id + " " + j.label));
		}
		if ("CANCELLED".equals(j.status) || stopRequested || !config.allowBridgeAutomation()) {
			return true;
		}
		targetLabel = j.label;
		if (j.action != null) {
			int[] t = j.action.tile != null ? j.action.tile : j.action.stand;
			targetTile = t == null ? null : new WorldPoint(t[0], t[1], t[2]);
		}
		status = "Agent job " + j.id + ": " + j.label;
		Result r;
		try {
			r = j.custom != null ? j.custom.get() : perform(j.action);
		} catch (RuntimeException e) {
			r = Result.FAILED;
			j.result = e.getClass().getSimpleName() + ": " + e.getMessage();
			// An exception may occur after input was issued; never blindly retry.
			r = Result.UNCONFIRMED;
		}
		if ("CANCELLED".equals(j.status)) {
			return true;
		}
		if (r == Result.DONE) {
			settleJob(j, "DONE", j.result.isEmpty() ? "done" : j.result);
		} else if (r == Result.UNCONFIRMED) {
			settleJob(j, "UNCONFIRMED", j.result.isEmpty() ? "interaction issued" : j.result);
		} else if (r == Result.FAILED) {
			if (++j.attempts >= config.actionRetries()) {
				failJob(j, j.result.isEmpty() ? "no effect after " + j.attempts + " tries" : j.result);
			}
		} else if (++j.ticks >= (j.custom instanceof LongRunning ? ((LongRunning) j.custom).maxTicks() : JOB_MAX_TICKS)) {
			failJob(j, "timed out after " + j.ticks + " ticks");
		}
		return true;
	}

	private static final long JOB_SETTLE_MS = 1500;

	/** The executing code is finished; wait briefly for the game to reflect the action before judging it. */
	private void settleJob(Job j, String scriptState, String text) {
		j.pendingState = scriptState;
		j.pendingText = text;
		j.settleUntil = System.currentTimeMillis() + JOB_SETTLE_MS;
		status = "Agent job " + j.id + ": checking the result";
	}

	/** Captures the after-state and turns the script's claim into an evidence-based verdict. */
	private void completeJob(Job j) {
		QuestLabSnapshot after = QuestLabSnapshot.capture(recorder);
		QuestLabEvidence.Changes changes = QuestLabEvidence.compare(j.before, after);
		if ("equipment_remove".equals(j.kind) && j.action != null) {
			changes.equipmentRemovalConfirmed = QuestLabEvidence.equipmentRemoved(j.before, after, changes, j.action.slot, j.action.itemId);
		}
		if ("equipment_wear".equals(j.kind) && j.action != null) {
			changes.equipmentWearConfirmed = QuestLabEvidence.equipmentWorn(j.before, after, changes, j.action.itemId);
		}
		QuestLabEvidence.Verdict v = QuestLabEvidence.verdict(expectFor(j), j.pendingState, changes, after);
		synchronized (this) {
			if ("CANCELLED".equals(j.status)) return;
			j.after = after;
			j.changes = changes;
			j.verdict = v;
		}
		String summary = String.join("; ", changes.summary);
		// DONE only when the effect was independently observed; otherwise the job is UNCONFIRMED, never silently "done".
		String what = j.pendingText.isEmpty() || "done".equals(j.pendingText) ? "" : j.pendingText + " | ";
		finishJob(j, v.verified ? "DONE" : "UNCONFIRMED",
				what + (v.verified ? "verified: " : "not verified: ") + v.reason + " [" + summary + "]");
	}

	private void failJob(Job j, String why) {
		QuestLabSnapshot after = QuestLabSnapshot.capture(recorder);
		QuestLabEvidence.Changes changes = QuestLabEvidence.compare(j.before, after);
		synchronized (this) {
			if ("CANCELLED".equals(j.status)) return;
			j.after = after;
			j.changes = changes;
			j.verdict = QuestLabEvidence.verdict(expectFor(j), "FAILED", changes, after);
		}
		finishJob(j, "FAILED", why);
	}

	private static QuestLabEvidence.Expect expectFor(Job j) {
		QuestLabEvidence.Expect e = new QuestLabEvidence.Expect(j.kind);
		QuestPlan.Action a = j.action;
		if (a != null) {
			e.itemId = a.itemId;
			e.slot = a.slot;
			e.price = a.price;
			e.quantity = a.quantity;
			e.targetItemId = a.targetItemId;
			int[] t = a.stand != null ? a.stand : a.tile;
			e.tile = t;
			e.reach = a.reach;
		}
		return e;
	}

	private synchronized void finishJob(Job j, String state, String result) {
		if ("CANCELLED".equals(j.status)) {
			return;
		}
		j.result = result;
		j.finishedAt = System.currentTimeMillis();
		j.recorded = recorder.isRecording() && !recorder.isPaused();
		j.status = state;
		j.signalWaiters();
		currentJob = null;
		targetTile = null;
		actionLog.info("Agent job " + j.id + " " + state + ": " + j.label + " (" + result + ")");
		recorder.custom("auto", map("what", "job " + j.id + " " + state, "result", result));
		if (j.verdict != null) {
			recorder.custom("job_result", map("job", j.id, "action", j.label, "outcome", j.verdict.outcome,
					"verified", j.verdict.verified, "changes", j.changes == null ? null : j.changes.summary));
		}
		try {
			jobListener.accept(j);
		} catch (RuntimeException ignored) {
		}
	}

	/** Executes Quest Helper's current step once (used by the qh-step job). */
	Result performQuestHelperStepOnce() {
		Job holder = currentJob;
		if (holder == null) {
			return Result.FAILED;
		}
		QhStepReader.Guided g = Microbot.getClientThread()
				.runOnClientThreadOptional(() -> QhStepReader.read(Microbot.getClient())).orElse(null);
		if (g == null) {
			holder.result = "Quest Helper has no quest/step open";
			return Result.FAILED;
		}
		if (g.action == null) {
			holder.result = "not doable by Quest Lab: " + g.unsupportedReason;
			holder.attempts = Integer.MAX_VALUE - 1;
			return Result.FAILED;
		}
		holder.result = QuestLabAnalyzer.describe(g.action);
		return perform(g.action);
	}

	/** Dialogue job helpers. */
	Result continueDialogue() {
		QuestLabSnapshot visible = QuestLabSnapshot.capture(recorder);
		if (!visible.dialogueAvailable || !visible.continueVisible || visible.dialogueText.trim().isEmpty()
				|| !remoteDialogueGuard.allow(visible.stage, "continue:" + visible.dialogueText)) {
			if (currentJob != null) {
				currentJob.result = "Dialogue unavailable or repeat limit reached; inspect manually";
				currentJob.attempts = Integer.MAX_VALUE - 1;
			}
			return Result.FAILED;
		}
		int e0 = recorder.effects();
		Rs2Dialogue.clickContinue();
		sleepUntil(() -> recorder.effects() != e0, 2400);
		return Result.UNCONFIRMED;
	}

	Result chooseDialogue(String text, int index) {
		QuestLabSnapshot visible = QuestLabSnapshot.capture(recorder);
		if (!visible.dialogueAvailable) {
			return Result.FAILED;
		}
		List<String> shown = visible.options;
		String pick = null;
		if (text != null && !text.isBlank()) {
			pick = firstShown(shown, List.of(text));
		} else if (index >= 1 && index <= shown.size()) {
			pick = shown.get(index - 1);
		}
		if (pick == null) {
			return Result.FAILED;
		}
		if (!remoteDialogueGuard.allow(visible.stage, "choose:" + visible.dialogueText + ":" + shown + ":" + pick)) {
			if (currentJob != null) {
				currentJob.result = "Dialogue repeat limit reached; inspect manually";
				currentJob.attempts = Integer.MAX_VALUE - 1;
			}
			return Result.FAILED;
		}
		int e0 = recorder.effects();
		// Even a false return may follow a dispatched input; never try a second click blindly.
		Rs2Dialogue.clickOption(pick, true);
		sleepUntil(() -> recorder.effects() != e0, 2400);
		return Result.UNCONFIRMED;
	}

	Result performAction(QuestPlan.Action a) {
		return perform(a);
	}
	// ── actions ─────────────────────────────────────────────────────────────

	private Result perform(QuestPlan.Action a) {
			switch (a.type) {
			case "EMOTE": {
				Result walk = approach(a.tile, a.stand, 3);
				if (walk != Result.DONE) return walk;
				if (managedEmote == null || !a.name.equals(managedEmoteName)) {
					managedEmoteName = a.name; managedEmote = QuestLabEmote.action(a.name);
				}
				return managedEmote.get();
			}
			case "TALK":
			case "NPC":
				return npcAction(a);
			case "OBJECT":
				return objectAction(a);
			case "PICKUP":
				return pickup(a);
			case "ITEM":
				return itemAction(a);
			case "INVENTORY_SLOT":
				return inventorySlotAction(a);
			case "EQUIPMENT_WEAR":
				return equipmentWear(a);
			case "EQUIPMENT_REMOVE":
				return equipmentRemove(a);
			case "USE_ON_OBJECT":
			case "USE_ON_NPC":
			case "USE_ON_ITEM":
				return useAction(a);
			case "WIDGET":
				return issueAndWait(() -> Rs2Widget.clickWidget(a.widgetId), 2400);
			case "WALK":
				return a.stand == null && a.tile == null ? Result.FAILED
						: approach(null, a.stand != null ? a.stand : a.tile, Math.max(0, a.reach));
			case "DIG": {
				Result walk = approach(null, a.stand != null ? a.stand : a.tile, 0);
				if (walk != Result.DONE) {
					return walk;
				}
				if (!Rs2Inventory.hasItem(952)) {
					actionLog.warn("Dig step needs a spade");
					return Result.FAILED;
				}
				return issueAndWait(() -> Rs2Inventory.interact(952, "Dig"), 4000);
			}
			default:
				return Result.FAILED;
		}
	}

	private Result npcAction(QuestPlan.Action a) {
		Result walk = approach(a.tile, a.stand, 8);
		if (walk != Result.DONE) {
			return walk;
		}
		Rs2NpcModel npc = findNpc(a);
		if (npc == null) {
			status = "Looking for " + (a.name == null || a.name.isEmpty() ? "npc " + a.id : a.name);
			return Result.FAILED;
		}
		String option = a.option == null || a.option.isEmpty() ? chooseNpcOption(npc, a.effect) : a.option;
		if (managedQuestActive() && option == null) {
			// The guide already identified this exact NPC. A real Talk-to menu entry is not a guess from prose.
			option = chooseNpcOption(npc, "Talk-to");
		}
		if (managedQuestActive() && !allowedQuestNpcOption(option)) {
			pause("UNSUPPORTED_STEP: persistent quest NPC input does not allow unsafe option " + option);
			return Result.WORKING;
		}
		if ("Attack".equalsIgnoreCase(option)) {
			return Result.FAILED;
		}
		int before = recorder.effects();
		if (option == null || !npc.click(option)) {
			return option == null ? Result.FAILED : Result.UNCONFIRMED;
		}
		return waitEffect(before, 5000);
	}

	/** Quest NPC verbs that can be executed without turning a guide step into combat or a transaction. */
	private static boolean allowedQuestNpcOption(String option) {
		if (option == null || option.isBlank()) return false;
		String v = option.toLowerCase(java.util.Locale.ROOT).replace('-', ' ').trim();
		return !v.matches(".*\\b(attack|fight|trade|buy|sell|pickpocket|bank|exchange|duel|challenge|destroy|drop)\\b.*");
	}

	private Rs2NpcModel findNpc(QuestPlan.Action a) {
		int[] ids = a.ids != null && a.ids.length > 0 ? a.ids : a.id > 0 ? new int[]{a.id} : new int[0];
		Rs2NpcModel npc = ids.length == 0 ? null : Microbot.getRs2NpcCache().query().withIds(ids).nearest();
		if (managedQuestActive() && ids.length > 0 && npc == null) return null;
		if (npc == null && a.name != null && !a.name.isEmpty() && !"null".equalsIgnoreCase(a.name)) {
			npc = Microbot.getRs2NpcCache().query().withName(a.name).nearest();
		}
		return npc;
	}

	/** Menu option for an NPC when the step does not name one: a verb from the step text, else Talk-to / Attack. */
	private String chooseNpcOption(Rs2NpcModel npc, String text) {
		String[] actions = Microbot.getClientThread().runOnClientThreadOptional(() -> {
			net.runelite.api.NPCComposition c = npc.getNpc().getTransformedComposition();
			if (c == null) {
				c = npc.getNpc().getComposition();
			}
			return c == null ? new String[0] : c.getActions();
		}).orElse(new String[0]);
		return pickOption(actions, text, true);
	}

	private String chooseObjectOption(Rs2TileObjectModel obj, String text) {
		String[] actions = Microbot.getClientThread().runOnClientThreadOptional(() -> {
			net.runelite.api.ObjectComposition c = obj.getObjectComposition();
			if (c != null && c.getImpostorIds() != null && c.getImpostor() != null) {
				c = c.getImpostor();
			}
			return c == null ? new String[0] : c.getActions();
		}).orElse(new String[0]);
		return pickOption(actions, text, false);
	}

	private String chooseItemOption(int itemId, String text) {
		String[] actions = Microbot.getClientThread().runOnClientThreadOptional(() -> {
			net.runelite.api.ItemComposition c = Microbot.getClient().getItemDefinition(itemId);
			return c == null ? new String[0] : c.getInventoryActions();
		}).orElse(new String[0]);
		return pickOption(actions, text, false);
	}

	/** Package-private for tests: best menu option given the step's wording. */
	static String pickOption(String[] actions, String text, boolean npc) {
		List<String> usable = new ArrayList<>();
		if (actions != null) {
			for (String a : actions) {
				if (a != null && !a.isBlank() && !a.equalsIgnoreCase("Examine")) {
					usable.add(a);
				}
			}
		}
		if (usable.isEmpty()) {
			return null;
		}
		String t = text == null ? "" : " " + normaliseVerbText(text) + " ";
		for (String a : usable) {
			String verb = normaliseVerbText(a);
			if (t.contains(" " + verb + " ")) {
				return a;
			}
		}
		// Quest Helper and the game use both "Pick-lock" and "Pick lock".
		if (t.contains(" pick lock ")) {
			for (String a : usable) if (normaliseVerbText(a).equals("pick lock")) return a;
		}
		return null;
	}

	private static String normaliseVerbText(String value) {
		return value == null ? "" : value.toLowerCase(java.util.Locale.ROOT)
				.replace('-', ' ').replace('_', ' ').replaceAll("[^a-z ]", " ").replaceAll("\\s+", " ").trim();
	}

	private Result objectAction(QuestPlan.Action a) {
		Result walk = approach(a.tile, a.stand, 7);
		if (walk != Result.DONE) {
			return walk;
		}
		Rs2TileObjectModel obj = null;
		if (a.ids != null) {
			for (int id : a.ids) {
				obj = findObject(id, null, a.tile);
				if (obj != null) {
					break;
				}
			}
		}
		if (obj == null) {
			obj = findObject(a.id, a.name, a.tile);
		}
		if (obj == null) {
			status = "Looking for " + a.name;
			return Result.FAILED;
		}
		String option = a.option == null || a.option.isEmpty() ? chooseObjectOption(obj, a.effect) : a.option;
		if (managedQuestActive() && option != null && option.toLowerCase(java.util.Locale.ROOT)
				.matches(".*(pay|buy|sell|trade|destroy|drop|attack).*")) {
			pause("UNSUPPORTED_STEP: this persistent quest interaction needs separate transaction/combat handling: " + option);
			return Result.WORKING;
		}
		int before = recorder.effects();
		boolean clicked = option != null && obj.click(option);
		if (!clicked) {
			return option == null ? Result.FAILED : Result.UNCONFIRMED;
		}
		return waitEffect(before, 5000);
	}

	private Result pickup(QuestPlan.Action a) {
		if (a.itemId <= 0) {
			return Result.FAILED;
		}
		int before = Rs2Inventory.count(a.itemId);
		Result walk = approach(a.tile, a.stand, 6);
		if (walk != Result.DONE) {
			return walk;
		}
		if (!Rs2GroundItem.loot(a.itemId, 12)) {
			return Result.UNCONFIRMED;
		}
		return sleepUntil(() -> Rs2Inventory.count(a.itemId) > before, 6000) ? Result.DONE : Result.UNCONFIRMED;
	}

	private Result itemAction(QuestPlan.Action a) {
		if (!Rs2Inventory.hasItem(a.itemId)) {
			actionLog.warn("Missing " + a.itemName + " for: " + QuestLabAnalyzer.describe(a));
			return Result.FAILED;
		}
		if (a.stand != null) {
			Result walk = approach(null, a.stand, 2);
			if (walk != Result.DONE) {
				return walk;
			}
		}
		String option = a.option == null || a.option.isEmpty() ? chooseItemOption(a.itemId, a.effect) : a.option;
		if (option == null) {
			return Result.FAILED;
		}
		if ("Drop".equalsIgnoreCase(option) || "Destroy".equalsIgnoreCase(option)) {
			return Result.FAILED;
		}
		return issueAndWait(() -> Rs2Inventory.interact(a.itemId, option), 4000);
	}

	private Result inventorySlotAction(QuestPlan.Action a) {
		if (a.slot < 0 || a.slot >= 28) return Result.FAILED;
		net.runelite.client.plugins.microbot.util.inventory.Rs2ItemModel item = Rs2Inventory.getItemInSlot(a.slot);
		if (item == null || (a.itemId > 0 && item.getId() != a.itemId)) return Result.FAILED;
		String option = a.option == null ? "" : a.option.trim();
		if (option.isEmpty() || "drop".equalsIgnoreCase(option) || "destroy".equalsIgnoreCase(option)) return Result.FAILED;
		String[] actions = item.getInventoryActions();
		boolean available = actions != null && java.util.Arrays.stream(actions).anyMatch(x -> x != null && x.equalsIgnoreCase(option));
		if (!available) return Result.FAILED;
		return Rs2Inventory.interact(item, option) ? Result.UNCONFIRMED : Result.FAILED;
	}

	private Result equipmentRemove(QuestPlan.Action a) {
		net.runelite.client.plugins.microbot.util.inventory.Rs2ItemModel item =
				net.runelite.client.plugins.microbot.util.equipment.Rs2Equipment.get(x -> x.getSlot() == a.slot && x.getId() == a.itemId);
		if (item == null) return Result.FAILED;
		return net.runelite.client.plugins.microbot.util.equipment.Rs2Equipment.interact(
				x -> x.getSlot() == a.slot && x.getId() == a.itemId, "remove") ? Result.DONE : Result.FAILED;
	}

	private Result equipmentWear(QuestPlan.Action a) {
		if (a.slot < 0 || a.slot >= 28) return Result.FAILED;
		net.runelite.client.plugins.microbot.util.inventory.Rs2ItemModel item = Rs2Inventory.getItemInSlot(a.slot);
		if (item == null || item.getId() != a.itemId) return Result.FAILED;
		String[] actions = item.getInventoryActions();
		if (actions == null) return Result.FAILED;
		String option = java.util.Arrays.stream(actions).filter(x -> x != null && (x.equalsIgnoreCase("wear")
				|| x.equalsIgnoreCase("wield") || x.equalsIgnoreCase("equip"))).findFirst().orElse(null);
		if (option == null) return Result.FAILED;
		return Rs2Inventory.interact(item, option) ? Result.DONE : Result.FAILED;
	}

	private Result useAction(QuestPlan.Action a) {
		if (a.itemId <= 0 || !Rs2Inventory.hasItem(a.itemId)) {
			actionLog.warn("Missing " + a.itemName + " for: " + QuestLabAnalyzer.describe(a));
			return Result.FAILED;
		}
		switch (a.type) {
			case "USE_ON_OBJECT": {
				Result walk = approach(a.tile, a.stand, 6);
				if (walk != Result.DONE) {
					return walk;
				}
				return issueAndWait(() -> Rs2Inventory.useItemOnObject(a.itemId, a.id), 5000);
			}
			case "USE_ON_NPC": {
				Result walk = approach(a.tile, a.stand, 7);
				if (walk != Result.DONE) {
					return walk;
				}
				return issueAndWait(() -> Rs2Inventory.useItemOnNpc(a.itemId, a.id), 5000);
			}
			default:
				if (a.targetItemId <= 0 || !Rs2Inventory.hasItem(a.targetItemId)) {
					actionLog.warn("Missing " + a.name + " for: " + QuestLabAnalyzer.describe(a));
					return Result.FAILED;
				}
				return issueAndWait(() -> Rs2Inventory.combine(a.itemId, a.targetItemId), 5000);
		}
	}

	private Result issueAndWait(java.util.function.BooleanSupplier action, int timeoutMs) {
		int before = recorder.effects();
		if (!action.getAsBoolean()) {
			// A false click result is not evidence that no input was sent; never retry blindly.
			return Result.UNCONFIRMED;
		}
		return waitEffect(before, timeoutMs);
	}

	/** Observes a change after issuing a click. This is not proof the intended action succeeded. */
	private Result waitEffect(int before, int timeoutMs) {
		sleepUntil(() -> recorder.effects() != before, timeoutMs);
		return Result.UNCONFIRMED;
	}

	private static boolean planeChanged(WorldPoint p0) {
		WorldPoint p = Rs2Player.getWorldLocation();
		return p0 != null && p != null && p.getPlane() != p0.getPlane();
	}

	private Rs2TileObjectModel findObject(int id, String name, int[] tile) {
		WorldPoint at = tile == null ? null : new WorldPoint(tile[0], tile[1], tile[2]);
		Rs2TileObjectModel obj = null;
		if (id > 0) {
			obj = at != null
					? Microbot.getRs2TileObjectCache().query().withId(id).nearest(at, 3)
					: Microbot.getRs2TileObjectCache().query().withId(id).nearest(15);
			if (obj == null && at == null) {
				obj = Microbot.getRs2TileObjectCache().query().withId(id).nearest();
			}
		}
		if (obj == null && name != null && !name.isEmpty() && !"null".equalsIgnoreCase(name)) {
			// Doors, gates and chests swap ids when opened; the name survives.
			obj = at != null
					? Microbot.getRs2TileObjectCache().query().withName(name).nearest(at, 2)
					: Microbot.getRs2TileObjectCache().query().withName(name).nearest(10);
		}
		return obj;
	}

	// ── walking ─────────────────────────────────────────────────────────────

	/**
	 * DONE when within {@code reach} of the target (same plane); WORKING while the web walker
	 * makes progress (one walker call per tick, early returns are retries); FAILED when it
	 * keeps refusing.
	 */
	private Result approach(int[] tile, int[] stand, int reach) {
		int[] refArr = tile != null ? tile : stand;
		if (refArr == null) {
			return Result.DONE;
		}
		WorldPoint ref = new WorldPoint(refArr[0], refArr[1], refArr[2]);
		WorldPoint me = Rs2Player.getWorldLocation();
		if (me == null) {
			return Result.WORKING;
		}
		if (me.getPlane() == ref.getPlane() && me.distanceTo2D(ref) <= reach) {
			return Result.DONE;
		}
		WorldPoint dest = stand != null ? new WorldPoint(stand[0], stand[1], stand[2]) : ref;
		if (reach == 0 && me.getPlane() == dest.getPlane() && me.distanceTo2D(dest) <= 3) {
			// Exact tile (dig spots): the web walker stops near, so step onto it directly.
			Rs2Walker.walkFastCanvas(dest);
			sleepUntil(() -> dest.equals(Rs2Player.getWorldLocation()), 3000);
			if (dest.equals(Rs2Player.getWorldLocation())) {
				return Result.DONE;
			}
			return ++walkNoProgress >= MAX_WALK_NO_PROGRESS ? Result.FAILED : Result.WORKING;
		}
		int distance = me.getPlane() == dest.getPlane() ? me.distanceTo2D(dest) : Integer.MAX_VALUE;
		status = "Walking to " + targetLabel + (distance == Integer.MAX_VALUE ? " (other floor)" : " (" + distance + " tiles)");
		WalkerState s = Rs2Walker.walkWithStateUntil(dest, stand != null ? Math.max(1, Math.min(reach, 3)) : 3, this::walkAborted);
		if (walkAborted()) {
			return Result.WORKING;
		}
		WorldPoint after = Rs2Player.getWorldLocation();
		if (after != null && after.getPlane() == ref.getPlane() && after.distanceTo2D(ref) <= reach) {
			return Result.DONE;
		}
		if (s == WalkerState.UNREACHABLE) {
			if (++walkUnreachable >= 3) {
				actionLog.walk("Web walker: no route to " + fmt(dest) + " for " + targetLabel);
				resetWalk();
				return Result.FAILED;
			}
			return Result.WORKING;
		}
		int now = after == null || after.getPlane() != dest.getPlane() ? Integer.MAX_VALUE : after.distanceTo2D(dest);
		if (now < bestDistance) {
			bestDistance = now;
			walkNoProgress = 0;
		} else if (++walkNoProgress >= MAX_WALK_NO_PROGRESS) {
			actionLog.walk("No walking progress towards " + fmt(dest) + " (stuck at " + (after == null ? "?" : fmt(after)) + ")");
			resetWalk();
			return Result.FAILED;
		}
		return Result.WORKING;
	}

	/** A run's walk stops on pause/stop; an agent job's walk stops only when the job is cancelled. */
	private boolean walkAborted() {
		if (!isRunning()) {
			return true;
		}
		Job j = currentJob;
		if (j != null) {
			return "CANCELLED".equals(j.status);
		}
		return !automationActive || userPaused;
	}

	private void resetWalk() {
		bestDistance = Integer.MAX_VALUE;
		walkNoProgress = 0;
		walkUnreachable = 0;
	}

	// ── plans ───────────────────────────────────────────────────────────────

	private void loadPlans(QuestHelperQuest q) {
		planIndex.clear();
		allDialogue.clear();
		toBring.clear();
		String only = config.replaySession() == null ? "" : config.replaySession().trim();
		List<QuestPlan> human = new ArrayList<>();
		List<QuestPlan> automated = new ArrayList<>();
		Path current = recorder.sessionDir();
		for (Path dir : QuestLabPaths.listSessions()) {
			if (!only.isEmpty() && !dir.getFileName().toString().equals(only)) {
				continue;
			}
			if (dir.equals(current)) {
				continue;
			}
			Path planFile = dir.resolve(QuestLabPaths.PLAN);
			try {
				if (!Files.exists(planFile) && Files.exists(dir.resolve(QuestLabPaths.TIMELINE))) {
					analyzer.analyzeSession(dir);
				}
				if (!Files.exists(planFile)) {
					continue;
				}
				QuestPlan plan = analyzer.readPlan(planFile);
				if (plan == null || !matches(plan, q)) {
					continue;
				}
				boolean auto = plan.mode != null && !plan.mode.isEmpty() && !QuestLabMode.RECORD_ONLY.name().equals(plan.mode);
				(auto ? automated : human).add(plan);
			} catch (Exception e) {
				actionLog.warn("Could not read " + planFile.getFileName() + " in " + dir.getFileName() + ": " + e.getMessage());
			}
		}
		List<QuestPlan> ordered = new ArrayList<>(human);
		ordered.addAll(automated);
		// Pass 1: steps that actually moved the quest on. Pass 2: anything with clicks.
		for (int pass = 0; pass < 2; pass++) {
			for (QuestPlan plan : ordered) {
				for (QuestPlan.Step s : plan.steps) {
					if (s.actions.isEmpty() || (pass == 0 && s.toStage == null)) {
						continue;
					}
					planIndex.putIfAbsent(s.fromStage, s);
				}
			}
		}
		Set<String> seen = new HashSet<>();
		Set<Integer> bring = new HashSet<>();
		for (QuestPlan plan : ordered) {
			for (QuestPlan.Step s : plan.steps) {
				for (String d : s.dialogue) {
					if (seen.add(QuestVarIndex.norm(d))) {
						allDialogue.add(d);
					}
				}
			}
			for (QuestPlan.ItemCount ic : plan.itemsToBring) {
				if (bring.add(ic.id)) {
					toBring.add(ic);
				}
			}
		}
		plansLoaded = ordered.size();
		stagesCovered = planIndex.size();
		actionLog.info("Plans for " + q.getName() + ": " + ordered.size() + " recordings, stages " + planIndex.keySet());
	}

	private static boolean matches(QuestPlan plan, QuestHelperQuest q) {
		if (plan.questEnum != null && !plan.questEnum.isEmpty()) {
			return plan.questEnum.equals(q.name());
		}
		return QuestVarIndex.norm(plan.quest).equals(QuestVarIndex.norm(q.getName()));
	}

	List<Integer> knownStages() {
		return new ArrayList<>(planIndex.keySet());
	}

	private void checkItems() {
		if (toBring.isEmpty()) {
			missingItems = new ArrayList<>();
			return;
		}
		Set<Integer> owned = Microbot.getClientThread().runOnClientThreadOptional(() -> {
			Set<Integer> ids = new HashSet<>();
			Client c = Microbot.getClient();
			for (int container : new int[]{QuestLabRecorder.INVENTORY, QuestLabRecorder.EQUIPMENT}) {
				ItemContainer ic = c.getItemContainer(container);
				if (ic == null) {
					continue;
				}
				for (Item item : ic.getItems()) {
					if (item != null && item.getId() > 0) {
						ids.add(item.getId());
					}
				}
			}
			return ids;
		}).orElse(new HashSet<>());
		List<String> missing = new ArrayList<>();
		for (QuestPlan.ItemCount ic : toBring) {
			if (!owned.contains(ic.id)) {
				missing.add(ic.name + " (" + ic.id + ")");
			}
		}
		missingItems = missing;
		if (!missing.isEmpty()) {
			actionLog.warn("Recordings used items you are not carrying: " + String.join(", ", missing));
			if (config.pauseOnMissingItems()) {
				pause("missing items " + missing + ". Fetch them (or turn off Pause on missing items), then Resume");
			}
		}
	}

	// ── reads ───────────────────────────────────────────────────────────────

	private QuestHelperQuest resolveQuest() {
		QuestHelperQuest q = QuestVarIndex.find(config.questName());
		if (q == null) {
			q = recorder.targetQuest();
		}
		if (q == null) {
			q = QuestVarIndex.find(integrations.selectedQuestHelperQuest());
		}
		return q;
	}

	private int readStage(Client client) {
		QuestHelperQuest q = quest;
		return Microbot.getClientThread().runOnClientThreadOptional(() -> QuestVarIndex.value(client, q)).orElse(-1);
	}

	private boolean questFinished(Client client) {
		QuestHelperQuest q = quest;
		return Microbot.getClientThread()
				.runOnClientThreadOptional(() -> QuestVarIndex.state(client, q) == QuestState.FINISHED)
				.orElse(false);
	}

	QuestHelperQuest quest() {
		return quest;
	}

	int stage() {
		return stage;
	}

	boolean isDelegating() {
		return delegating;
	}

	private void logStatus() {
		Microbot.status = status;
		if (!status.equals(lastLoggedStatus)) {
			lastLoggedStatus = status;
			actionLog.status(status);
		}
	}

	private static String fmt(WorldPoint p) {
		return p.getX() + "," + p.getY() + "," + p.getPlane();
	}

	private static Map<String, Object> map(Object... kv) {
		Map<String, Object> m = new LinkedHashMap<>();
		for (int i = 0; i + 1 < kv.length; i += 2) {
			m.put(String.valueOf(kv[i]), kv[i + 1]);
		}
		return m;
	}

}
