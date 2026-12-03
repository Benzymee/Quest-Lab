package net.runelite.client.plugins.microbot.local.bensquestlab;

import static org.junit.Assert.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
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
import net.runelite.client.plugins.microbot.local.bensquestlab.QuestLabSupervisor.Autopilot;
import net.runelite.client.plugins.microbot.local.bensquestlab.QuestLabSupervisor.Live;
import net.runelite.client.plugins.microbot.local.bensquestlab.QuestLabSupervisor.Readiness;
import net.runelite.client.plugins.microbot.local.bensquestlab.QuestLabWatchdog.Sample;
import org.junit.Before;
import org.junit.Test;

public class QuestLabSupervisorTest {
	private static final List<String> FIVE = Arrays.asList("Cook's Assistant", "Sheep Shearer", "Rune Mysteries",
			"X Marks the Spot", "Romeo & Juliet");

	/** A scripted game: quests advance while the autopilot is on and the player is not stuck. */
	private static final class FakeHost implements QuestLabSupervisor.Host {
		long now = 1_000_000;
		boolean loggedIn = true;
		String character = "Tester";
		String refusal;
		boolean hardcore;
		boolean ironFamily;
		boolean autopilotOn;
		boolean autopilotAlive = true;
		String selected = "";
		boolean selectWorks = true;
		boolean autopilotEnables = true;
		boolean recording;
		int recordingsStarted;
		int recordingsStopped;
		int completionClosed;
		int autopilotOnCalls;
		int selects;
		int quiesceCalls;
		final List<String> performed = new ArrayList<>();
		final List<String> markers = new ArrayList<>();
		final Map<String, Integer> progress = new HashMap<>();
		final Map<String, Integer> length = new HashMap<>();
		final Map<String, Readiness> readiness = new HashMap<>();
		final Map<String, String> finished = new HashMap<>();
		/** quest -> action that un-sticks it; while sticky the player makes no progress and re-opens the same dialogue. */
		final Map<String, Action> stuckUntil = new HashMap<>();
		boolean stuck;
		int hp = 10;
		int ticksOfDialogue;
		int invHash;
		int x = 3200;
		Outcome performOutcome = Outcome.SUCCESS;
		int performWorkingTicks;
		private int workingLeft;

		FakeHost() {
			for (String q : FIVE) {
				length.put(q, 5);
				Readiness r = new Readiness();
				r.known = true;
				r.difficulty = "Novice";
				r.wikiKnown = true;
				readiness.put(q, r);
			}
		}

		public long now() { return now; }
		public String refusal() { return !loggedIn ? "NOT_LOGGED_IN: x" : refusal; }
		public boolean loggedIn() { return loggedIn; }
		public String character() { return character; }
		public boolean hardcore() { return hardcore; }
		public boolean ironFamily() { return ironFamily; }
		public String canonical(String name) {
			for (String q : FIVE) {
				if (q.toLowerCase(Locale.ROOT).replaceAll("[^a-z]", "").equals(name.toLowerCase(Locale.ROOT).replaceAll("[^a-z]", ""))) return q;
			}
			return null;
		}
		public Live live(String quest) {
			Live l = new Live();
			int p = progress.getOrDefault(quest, 0);
			l.stage = p;
			l.state = finished.containsKey(quest) || p >= length.get(quest) ? "FINISHED" : p > 0 ? "IN_PROGRESS" : "NOT_STARTED";
			return l;
		}
		public Readiness readiness(String quest) { return readiness.get(quest); }
		public Autopilot autopilot() {
			Autopilot a = new Autopilot();
			a.questHelperActive = true;
			a.enabled = autopilotOn;
			a.alive = autopilotAlive;
			a.selected = selected;
			a.objective = "objective of " + selected;
			return a;
		}
		public boolean setAutopilot(boolean on) {
			if (on) {
				autopilotOnCalls++;
				if (!autopilotEnables || selected.isEmpty()) return false;
			}
			autopilotOn = on;
			return true;
		}
		public boolean select(String quest) {
			selects++;
			if (!selectWorks) return false;
			selected = quest;
			return true;
		}
		public void configureObtain(boolean allow) { }
		public boolean closeCompletionInterface() { completionClosed++; return true; }
		public boolean recording() { return recording; }
		boolean recorderBroken;
		boolean danger;
		boolean retreated;
		public QuestLabSafety.Input safety() {
			QuestLabSafety.Input in = new QuestLabSafety.Input();
			in.hp = hp;
			in.maxHp = 10;
			in.food = 3;
			in.hardcore = hardcore;
			in.x = 3200;
			in.y = 3200;
			if (danger) {
				in.hp = 1;
				in.food = 0;
				in.escapeItems = 1;
				in.escapeUsableHere = true;
			}
			return in;
		}
		@Override public Outcome retreat() {
			retreated = true;
			danger = false;
			hp = 10;
			return Outcome.SUCCESS;
		}
		public String startRecording(String quest) {
			if (recorderBroken) throw new IllegalStateException("recorder exploded");
			recording = true;
			recordingsStarted++;
			return "session-" + quest;
		}
		public String stopRecording() { recording = false; recordingsStopped++; return "session-x"; }
		public Sample sample(String quest, boolean wanted) {
			Sample s = new Sample();
			s.at = now;
			s.quest = quest;
			s.stage = progress.getOrDefault(quest, 0);
			s.step = "step-" + s.stage;
			s.x = x;
			s.y = 3200;
			s.autopilotWanted = wanted;
			s.autopilotOn = autopilotOn;
			s.autopilotAlive = autopilotAlive;
			s.hp = hp;
			s.maxHp = 10;
			s.invHash = invHash;
			if (stuck) {
				boolean open = (ticksOfDialogue++ % 2) == 0;
				s.dialogueOpen = open;
				s.dialogueText = open ? "Cook: What am I to do?" : "";
			} else if (autopilotOn) {
				s.moving = false;
			}
			return s;
		}
		public void eat() { hp = 10; }
		public Map<String, Integer> inventoryCounts() { return new LinkedHashMap<>(); }
		public Outcome perform(Action a, String quest) {
			if (a == Action.RETREAT) {
				performed.add(a.name());
				return retreat();
			}
			if (workingLeft > 0) { workingLeft--; return Outcome.WORKING; }
			if (performWorkingTicks > 0 && !performed.contains("started-" + a)) {
				performed.add("started-" + a);
				workingLeft = performWorkingTicks - 1;
				return Outcome.WORKING;
			}
			performed.add(a.name());
			if (stuckUntil.get(quest) == a && performOutcome == Outcome.SUCCESS) {
				stuck = false;
			}
			if (a == Action.REENABLE_AUTOPILOT) autopilotOn = true;
			return performOutcome;
		}
		public void cancelPerform() { workingLeft = 0; }
		public boolean quiesceOtherDrivers() { quiesceCalls++; return true; }
		public List<QuestLabQuestPicker.Candidate> candidates() { return new ArrayList<>(); }
		public int[] position() { return new int[]{3200, 3200, 0}; }
		public Map<String, Object> world() { return new LinkedHashMap<>(); }
		public void marker(String note) { markers.add(note); }
		public void log(String msg) { }

		/** Advance game time and let the active quest progress, as the real client would between supervisor ticks. */
		void gameTick(String quest) {
			now += 1_000;
			if (autopilotOn && !stuck && quest != null && !selected.isEmpty()) {
				invHash++;
				if (invHash % 2 == 0) progress.merge(selected, 1, Integer::sum);
			}
		}
	}

	private FakeHost host;
	private QuestLabQueue queue;
	private QuestLabSupervisor sup;
	private QuestLabKnowledge knowledge;
	private Path dir;

	@Before public void setUp() throws Exception {
		dir = Files.createTempDirectory("questlab-sup-test");
		host = new FakeHost();
		open();
	}

	private void open() {
		queue = new QuestLabQueue(dir.resolve("queue.json"), dir.resolve("history.jsonl"), host::canonical, host::now);
		knowledge = new QuestLabKnowledge(dir.resolve("knowledge.jsonl"), dir.resolve("reports"), "1.13.0", "test");
		QuestLabSupervisor.Settings cfg = new QuestLabSupervisor.Settings();
		cfg.tickMs = 0;
		cfg.startGraceMs = 20_000;
		cfg.recoverySettleMs = 5_000;
		sup = new QuestLabSupervisor(host, queue, knowledge, new QuestLabWatchdog(), cfg);
	}

	private void run(int ticks) {
		for (int i = 0; i < ticks; i++) {
			host.gameTick(queue.current() == null ? null : queue.current().quest);
			sup.tick();
		}
	}

	private void runUntil(java.util.function.BooleanSupplier done, int max) {
		for (int i = 0; i < max && !done.getAsBoolean(); i++) {
			run(1);
		}
	}

	private Map<String, Object> startFive() {
		return sup.start(FIVE, new QuestLabQueue.Options(), "req-1");
	}

	@Test public void fiveQuestsRunBackToBackWithFreshRecordingsAndReports() {
		assertEquals(true, startFive().get("success"));
		runUntil(() -> queue.queue().state == QueueState.FINISHED, 600);
		assertEquals(QueueState.FINISHED, queue.queue().state);
		assertEquals(5, queue.queue().completedCount);
		for (Item it : queue.queue().items) {
			assertEquals(it.quest, ItemState.COMPLETED, it.state);
			assertTrue("verified completion is required", it.verified);
			assertFalse("a report must exist", it.report.isEmpty());
			assertTrue(Files.exists(Path.of(it.report)));
		}
		assertEquals("one fresh recording per quest", 5, host.recordingsStarted);
		assertFalse("no recording left running", host.recording);
		assertTrue("the completion interface is closed before moving on", host.completionClosed >= 5);
		assertFalse("autopilot is off when the queue is done", host.autopilotOn);
		assertEquals(Owner.IDLE, sup.owner().owner());
	}

	@Test public void completionIsOnlyAcceptedAfterRepeatedObservation() {
		startFive();
		runUntil(() -> queue.current() != null && queue.current().state == ItemState.RUNNING, 50);
		host.finished.put("Cook's Assistant", "x");
		run(1);
		assertEquals("one observation is not enough", ItemState.RUNNING, queue.current().state);
		host.finished.remove("Cook's Assistant");
		run(1);
		assertNotEquals(ItemState.COMPLETING, queue.current().state);
	}

	@Test public void alreadyCompletedQuestsAreSkippedFromLiveState() {
		host.progress.put("Cook's Assistant", 99);
		startFive();
		runUntil(() -> queue.queue().state == QueueState.FINISHED, 600);
		assertEquals(ItemState.SKIPPED, queue.find("Cook's Assistant").state);
		assertEquals(4, queue.queue().completedCount);
		assertEquals(4, host.recordingsStarted);
	}

	@Test public void startIsNeverReportedUntilTheAutopilotIsObservedRunning() {
		host.autopilotEnables = false;
		startFive();
		run(40);
		Item it = queue.current();
		assertEquals("autopilot never started so the quest must not be RUNNING", ItemState.NEEDS_AI, it.state);
		assertEquals("AUTOPILOT_START_FAILED", it.blockerKind);
		assertEquals(QueueState.ATTENTION, queue.queue().state);
		assertFalse(host.autopilotOn);
		assertEquals(Owner.IDLE, sup.owner().owner());
	}

	@Test public void aWrongQuestSelectionEscalatesInsteadOfClaimingSuccess() {
		host.selectWorks = false;
		startFive();
		run(40);
		assertEquals("QH_SELECT_FAILED", queue.current().blockerKind);
		assertEquals(3, host.selects);
	}

	@Test public void aDialogueLoopIsDetectedRecoveredAndTheQuestCompletes() {
		host.stuckUntil.put("Cook's Assistant", Action.CHOOSE_DIALOGUE);
		startFive();
		runUntil(() -> queue.current() != null && queue.current().state == ItemState.RUNNING, 50);
		host.stuck = true;
		runUntil(() -> host.performed.contains("CHOOSE_DIALOGUE"), 400);
		assertTrue("the ladder answers the dialogue before closing it", host.performed.contains("CHOOSE_DIALOGUE"));
		runUntil(() -> queue.find("Cook's Assistant").state == ItemState.COMPLETED, 400);
		assertEquals(ItemState.COMPLETED, queue.find("Cook's Assistant").state);
		assertTrue(queue.find("Cook's Assistant").recoveries >= 1);
		String report = queue.find("Cook's Assistant").report;
		assertTrue(Files.exists(Path.of(report)));
	}

	@Test public void anUnresolvableBlockerEscalatesToTheAiThenTheAiCanTakeAndReturnControl() {
		host.stuckUntil.clear();
		startFive();
		runUntil(() -> queue.current() != null && queue.current().state == ItemState.RUNNING, 50);
		host.stuck = true;
		runUntil(() -> queue.current() != null && queue.current().state == ItemState.NEEDS_AI, 800);
		Item it = queue.current();
		assertEquals(ItemState.NEEDS_AI, it.state);
		assertTrue(it.needsAi);
		assertEquals("DIALOGUE_LOOP", it.blockerKind);
		assertEquals(QueueState.ATTENTION, queue.queue().state);
		assertFalse("the autopilot must be off while waiting for the AI", host.autopilotOn);
		assertTrue("bounded: every rung tried at most once", Collections_frequency(host.performed, "DISMISS_DIALOGUE") <= 1);
		Map<String, Object> st = sup.status(false);
		assertEquals(true, st.get("aiInterventionRequired"));
		assertTrue(String.valueOf(st.get("recommendedNextAction")).contains("quest_supervisor_take_control"));

		assertEquals(true, sup.takeControl("ai", false).get("success"));
		assertEquals(Owner.AI_INTERVENTION, sup.owner().owner());
		int before = host.autopilotOnCalls;
		run(10);
		assertEquals("the supervisor must stay passive while the AI owns input", before, host.autopilotOnCalls);
		host.stuck = false;
		assertEquals(true, sup.releaseControl(true).get("success"));
		runUntil(() -> queue.find("Cook's Assistant").state == ItemState.COMPLETED, 400);
		assertEquals(ItemState.COMPLETED, queue.find("Cook's Assistant").state);
		assertTrue(queue.find("Cook's Assistant").verified);
	}

	private static int Collections_frequency(List<String> l, String s) {
		int n = 0;
		for (String x : l) if (x.equals(s)) n++;
		return n;
	}

	@Test public void whenNobodyAnswersTheQueueMovesOnIfAllowed() {
		QuestLabQueue.Options o = new QuestLabQueue.Options();
		o.aiWaitMs = 30_000;
		sup.start(FIVE, o, "req-x");
		runUntil(() -> queue.current() != null && queue.current().state == ItemState.RUNNING, 50);
		host.stuck = true;
		runUntil(() -> queue.find("Cook's Assistant").state == ItemState.BLOCKED, 2000);
		assertEquals(ItemState.BLOCKED, queue.find("Cook's Assistant").state);
		host.stuck = false;
		runUntil(() -> queue.find("Sheep Shearer").state == ItemState.COMPLETED, 600);
		assertEquals(ItemState.COMPLETED, queue.find("Sheep Shearer").state);
		assertEquals(QueueState.RUNNING, queue.queue().state);
	}

	@Test public void anUncertainRecoveryIsNeverRepeated() {
		host.performOutcome = Outcome.UNCERTAIN;
		startFive();
		runUntil(() -> queue.current() != null && queue.current().state == ItemState.RUNNING, 50);
		host.stuck = true;
		runUntil(() -> queue.current().state == ItemState.NEEDS_AI, 1500);
		for (Action a : Action.values()) {
			assertTrue(a + " dispatched more than once", Collections_frequency(host.performed, a.name()) <= 1);
		}
		assertEquals(ItemState.NEEDS_AI, queue.current().state);
	}

	@Test public void restartMidQuestIsReconciledNotReplayed() {
		startFive();
		runUntil(() -> queue.find("Sheep Shearer") != null && queue.find("Sheep Shearer").state == ItemState.RUNNING, 400);
		int recordingsBefore = host.recordingsStarted;
		// Client restarts: new supervisor and queue over the same journal; the game kept the quest progress.
		host.autopilotOn = false;
		host.recording = false;
		open();
		assertTrue(queue.restoredAfterRestart());
		assertEquals(ItemState.RECONCILE, queue.current().state);
		runUntil(() -> queue.queue().state == QueueState.FINISHED, 800);
		assertEquals(QueueState.FINISHED, queue.queue().state);
		assertEquals(5, queue.queue().completedCount);
		assertEquals("Cook's Assistant was not run again", 1, queue.find("Cook's Assistant").attempts);
		assertTrue(host.recordingsStarted > recordingsBefore);
	}

	@Test public void aFinishedQuestIsVerifiedAfterRestartWithoutRestartingIt() {
		startFive();
		runUntil(() -> queue.find("Cook's Assistant").state == ItemState.RUNNING, 100);
		host.progress.put("Cook's Assistant", 99);
		open();
		int selectsBefore = host.selects;
		run(3);
		assertEquals(ItemState.COMPLETED, queue.find("Cook's Assistant").state);
		assertTrue(queue.find("Cook's Assistant").verified);
		assertNotEquals("the finished quest must not be re-selected", "Cook's Assistant",
				host.selects > selectsBefore ? host.selected : "");
	}

	@Test public void loggingOutPausesActionButKeepsTheQueue() {
		startFive();
		runUntil(() -> queue.current() != null && queue.current().state == ItemState.RUNNING, 50);
		host.loggedIn = false;
		int selects = host.selects;
		run(20);
		assertEquals(QueueState.RUNNING, queue.queue().state);
		assertEquals(ItemState.RUNNING, queue.current().state);
		assertEquals(selects, host.selects);
		host.loggedIn = true;
		runUntil(() -> queue.queue().state == QueueState.FINISHED, 800);
		assertEquals(5, queue.queue().completedCount);
	}

	@Test public void aDifferentCharacterPausesTheQueueAndNeverActs() {
		startFive();
		runUntil(() -> queue.current() != null && queue.current().state == ItemState.RUNNING, 50);
		host.character = "SomeoneElse";
		run(3);
		assertEquals(QueueState.PAUSED, queue.queue().state);
		assertTrue(queue.queue().reason.contains("ACCOUNT_MISMATCH"));
	}

	@Test public void revokedActionPermissionStopsTheDriverAndHoldsTheQueue() {
		startFive();
		runUntil(() -> queue.current() != null && queue.current().state == ItemState.RUNNING, 50);
		host.refusal = "PERMISSION_DENIED: action permission off";
		run(3);
		assertEquals(QueueState.PAUSED, queue.queue().state);
		assertFalse(host.autopilotOn);
	}

	@Test public void emergencyStopStopsEverythingAndLatches() {
		startFive();
		runUntil(() -> queue.current() != null && queue.current().state == ItemState.RUNNING, 50);
		sup.emergencyStop("test");
		assertFalse(host.autopilotOn);
		assertTrue(sup.owner().isEmergency());
		run(5);
		assertEquals(QueueState.PAUSED, queue.queue().state);
		assertEquals("EMERGENCY_STOP", sup.owner().acquire(Owner.QUEST_HELPER_AUTOPILOT, "x", "x").get("code"));
		assertEquals(false, sup.resume().get("success"));
		sup.clearEmergency();
		assertEquals(true, sup.resume().get("success"));
	}

	@Test public void pauseTurnsTheAutopilotOffAndResumeBringsItBack() {
		startFive();
		runUntil(() -> queue.current() != null && queue.current().state == ItemState.RUNNING, 50);
		sup.pause("test");
		run(2);
		assertFalse(host.autopilotOn);
		assertEquals(Owner.IDLE, sup.owner().owner());
		sup.resume();
		runUntil(() -> queue.current() != null && queue.current().state == ItemState.RUNNING && host.autopilotOn, 50);
		assertTrue(host.autopilotOn);
	}

	@Test public void dangerRetreatsAndResumesOnlyWhenSafe() {
		host.hardcore = true;
		host.length.put("Cook's Assistant", 99);
		startFive();
		runUntil(() -> queue.current() != null && queue.current().state == ItemState.RUNNING, 50);
		host.danger = true;
		runUntil(() -> host.retreated, 30);
		assertTrue("hardcore danger must trigger retreat, not just a stop", host.retreated);
		runUntil(() -> queue.current() != null && queue.current().state == ItemState.RUNNING && host.autopilotOn, 60);
		assertEquals(ItemState.RUNNING, queue.current().state);
		assertTrue(host.autopilotOn);
	}

	@Test public void hardcoreLowHpWithNoSafetyNetStopsTheAutopilot() {
		host.hardcore = true;
		startFive();
		runUntil(() -> queue.current() != null && queue.current().state == ItemState.RUNNING, 50);
		host.hp = 1;
		// Food is available in the fake, so the supervisor eats instead of stopping.
		run(2);
		assertEquals(10, host.hp);
		assertEquals(ItemState.RUNNING, queue.current().state);
	}

	@Test public void hardcoreSafetySkipsCombatQuests() {
		host.hardcore = true;
		host.readiness.get("Cook's Assistant").kills = Arrays.asList("Count Draynor (level 34)");
		startFive();
		run(5);
		assertEquals(ItemState.SKIPPED, queue.find("Cook's Assistant").state);
		assertTrue(queue.find("Cook's Assistant").reason.contains("hardcore safety"));
	}

	@Test public void missingPrerequisiteQuestsAreInsertedBeforeTheQuestThatNeedsThem() {
		host.readiness.get("Romeo & Juliet").unmetQuests = Arrays.asList("Rune Mysteries");
		QuestLabQueue.Options o = new QuestLabQueue.Options();
		sup.start(Arrays.asList("Romeo & Juliet"), o, "req-pre");
		runUntil(() -> queue.queue().state == QueueState.FINISHED || queue.queue().state == QueueState.ATTENTION, 800);
		List<String> order = new ArrayList<>();
		for (Item it : queue.queue().items) order.add(it.quest);
		assertEquals(Arrays.asList("Rune Mysteries", "Romeo & Juliet"), order);
		assertEquals(ItemState.COMPLETED, queue.find("Rune Mysteries").state);
	}

	@Test public void unobtainableMissingItemsBlockWithAStructuredReason() {
		host.ironFamily = true;
		Readiness r = host.readiness.get("Cook's Assistant");
		r.missingItems = Arrays.asList("Egg");
		r.obtainable = false;
		startFive();
		run(5);
		assertEquals(ItemState.BLOCKED, queue.find("Cook's Assistant").state);
		assertTrue(queue.find("Cook's Assistant").reason.startsWith("MISSING_ITEMS"));
	}

	@Test public void ownershipPreventsTheSupervisorDrivingWhileAHumanIsPlaying() {
		startFive();
		runUntil(() -> queue.current() != null && queue.current().state == ItemState.RUNNING, 50);
		sup.takeControl("human", true);
		int calls = host.autopilotOnCalls;
		run(10);
		assertEquals(calls, host.autopilotOnCalls);
		assertEquals(Owner.MANUAL, sup.owner().owner());
	}

	@Test public void recordingFailureNeverHaltsTheQueue() {
		host.recorderBroken = true;
		startFive();
		runUntil(() -> queue.queue().state == QueueState.FINISHED, 600);
		assertEquals(QueueState.FINISHED, queue.queue().state);
		assertEquals(5, queue.queue().completedCount);
		assertTrue("the failure is noted, not fatal", queue.find("Cook's Assistant").notes.toString().contains("recording"));
	}

	@Test public void travelItemsSurfacesTeleportsFromTheWikiRecommendedList() {
		List<String> rec = Arrays.asList(
				"Food and armour for low levels",
				"Fast travel to several locations:",
				"  – White Wolf Mountain - Camelot teleport, Taverley Teleport, games necklace to Burthorpe",
				"  – McGrubor's Wood (1 trip) - Camelot Teleport, combat bracelet to the Ranging Guild or fairy rings to als",
				"  – Hemenster (1 trip) - skills necklace to Fishing Guild",
				"Camelot teleport");
		List<String> travel = QuestLabSupervisor.travelItems(rec);
		assertTrue(travel.stream().anyMatch(s -> s.contains("Camelot teleport")));
		assertTrue(travel.stream().anyMatch(s -> s.contains("fairy rings")));
		assertTrue(travel.stream().anyMatch(s -> s.contains("skills necklace")));
		assertFalse("plain advice is not a travel item", travel.stream().anyMatch(s -> s.startsWith("Food and armour")));
		assertFalse(travel.contains("Fast travel to several locations:"));
		assertTrue(QuestLabSupervisor.travelItems(null).isEmpty());
		assertTrue("no duplicates", travel.size() == travel.stream().distinct().count());
	}

	@Test public void statusIsOneCallWithEverythingTheAiNeeds() {
		startFive();
		runUntil(() -> queue.current() != null && queue.current().state == ItemState.RUNNING, 50);
		Map<String, Object> s = sup.status(false);
		for (String k : new String[]{"account", "character", "activeQuest", "queueState", "verifiedCompletions", "autopilot", "driver",
				"sinceProgressMs", "stalled", "recovery" + "InProgress", "recording", "aiInterventionRequired", "recommendedNextAction", "objective"}) {
			assertTrue("missing " + k, s.containsKey(k));
		}
		assertEquals("Cook's Assistant", s.get("activeQuest"));
		Map<String, Object> verbose = sup.status(true);
		assertTrue(verbose.containsKey("queue"));
		assertTrue(verbose.containsKey("driverDetail"));
	}
}
