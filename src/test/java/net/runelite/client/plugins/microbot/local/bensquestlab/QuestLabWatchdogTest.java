package net.runelite.client.plugins.microbot.local.bensquestlab;

import static org.junit.Assert.*;

import java.util.Arrays;
import net.runelite.client.plugins.microbot.local.bensquestlab.QuestLabWatchdog.Kind;
import net.runelite.client.plugins.microbot.local.bensquestlab.QuestLabWatchdog.Sample;
import net.runelite.client.plugins.microbot.local.bensquestlab.QuestLabWatchdog.Verdict;
import org.junit.Test;

public class QuestLabWatchdogTest {
	private long t = 100_000;
	private final QuestLabWatchdog dog = new QuestLabWatchdog();

	private Sample base() {
		Sample s = new Sample();
		s.at = t;
		s.quest = "Cook's Assistant";
		s.stage = 1;
		s.step = "talk-cook";
		s.x = 3200;
		s.y = 3200;
		s.autopilotWanted = true;
		s.autopilotOn = true;
		s.autopilotAlive = true;
		return s;
	}

	private Verdict step(Sample s, long advanceMs) {
		t += advanceMs;
		s.at = t;
		return dog.observe(s);
	}

	@Test public void longWalkWithShrinkingDistanceIsNotAStall() {
		dog.reset(t);
		int[] target = {3500, 3200, 0};
		Verdict v = null;
		for (int i = 0; i < 150; i++) {
			Sample s = base();
			s.x = 3200 + i;
			s.moving = true;
			s.target = target;
			v = step(s, 2_000); // 5 minutes of walking, quest stage unchanged
			assertFalse("tick " + i + ": " + v.reason, v.stalled);
		}
		assertTrue(v.waiting);
	}

	@Test public void cutsceneAnimationAndOpenInterfaceAreWaitingNotStalled() {
		dog.reset(t);
		Verdict v = null;
		for (int i = 0; i < 20; i++) {
			Sample s = base();
			s.animation = 714;
			s.interfaces = Arrays.asList(162);
			v = step(s, 2_000);
		}
		assertFalse(v.stalled);
		assertTrue(v.waiting);
	}

	@Test public void silenceBeyondTheThresholdIsNoProgressWithEvidence() {
		dog.reset(t);
		Verdict v = null;
		for (int i = 0; i < 60; i++) {
			v = step(base(), 2_000);
		}
		assertTrue(v.stalled);
		assertEquals(Kind.NO_PROGRESS, v.kind);
		assertTrue(v.sinceProgressMs > 90_000);
		assertTrue(v.evidence.containsKey("lastProgress"));
	}

	@Test public void dialogueThatKeepsReopeningWithTheSameTextIsALoop() {
		dog.reset(t);
		Verdict v = null;
		for (int i = 0; i < 40; i++) {
			Sample s = base();
			boolean open = i % 2 == 0;
			s.dialogueOpen = open;
			s.dialogueText = open ? "Cook: What am I to do?" : "";
			v = step(s, 2_000);
			if (v.stalled) break;
		}
		assertTrue(v.stalled);
		assertEquals(Kind.DIALOGUE_LOOP, v.kind);
		assertTrue(((Integer) v.evidence.get("dialogueRepeats")) >= 4);
	}

	@Test public void freshDialogueTextCountsAsProgress() {
		dog.reset(t);
		Verdict v = null;
		for (int i = 0; i < 40; i++) {
			Sample s = base();
			s.dialogueOpen = true;
			s.dialogueText = "line " + i;
			v = step(s, 2_000);
			assertFalse(v.reason, v.stalled);
		}
	}

	@Test public void bouncingBetweenTwoTilesIsOscillation() {
		dog.reset(t);
		Verdict v = null;
		for (int i = 0; i < 60; i++) {
			Sample s = base();
			s.x = 3200 + (i % 2);
			v = step(s, 2_000);
			if (v.stalled) break;
		}
		assertTrue(v.stalled);
		assertEquals(Kind.POSITION_OSCILLATION, v.kind);
	}

	@Test public void autopilotSwitchedOffByQuestHelperIsReportedImmediatelyWithItsReason() {
		dog.reset(t);
		step(base(), 1_000);
		Sample s = base();
		s.autopilotOn = false;
		s.autopilotBlocked = "Missing item: bucket";
		Verdict v = step(s, 1_000);
		assertEquals(Kind.AUTOPILOT_BLOCKED, v.kind);
		assertTrue(v.reason.contains("bucket"));
	}

	@Test public void autopilotEnabledButItsLoopIsDeadBecomesIdleAfterGrace() {
		dog.reset(t);
		Verdict v = null;
		for (int i = 0; i < 10; i++) {
			Sample s = base();
			s.autopilotAlive = false;
			v = step(s, 2_000);
			if (v.stalled) break;
		}
		assertEquals(Kind.AUTOPILOT_IDLE, v.kind);
	}

	@Test public void missingItemsWithNothingFetchingThemAreNamed() {
		dog.reset(t);
		Verdict v = null;
		for (int i = 0; i < 30; i++) {
			Sample s = base();
			s.missingItems = 2;
			v = step(s, 2_000);
			if (v.stalled) break;
		}
		assertEquals(Kind.MISSING_ITEMS, v.kind);
	}

	@Test public void theItemQuestHelperNamesIsReportedWithTheBlocker() {
		dog.reset(t);
		Verdict v = null;
		for (int i = 0; i < 30; i++) {
			Sample s = base();
			s.missingItems = 1;
			s.missingItem = "Red Vine Worm";
			v = step(s, 2_000);
			if (v.stalled) break;
		}
		assertEquals(Kind.MISSING_ITEMS, v.kind);
		assertTrue(v.reason, v.reason.contains("Red Vine Worm"));
		assertEquals("Red Vine Worm", v.evidence.get("missingItem"));
	}

	@Test public void movingButNeverGettingCloserIsUnreachable() {
		dog.reset(t);
		Verdict v = null;
		for (int i = 0; i < 40; i++) {
			Sample s = base();
			s.x = 3200 + (i % 7); // wanders without getting closer
			s.moving = true;
			s.target = new int[]{3400, 3200, 0};
			v = step(s, 2_000);
			if (v.stalled) break;
		}
		assertTrue(v.stalled);
		assertTrue(v.kind == Kind.UNREACHABLE || v.kind == Kind.POSITION_OSCILLATION);
	}

	@Test public void acknowledgingARecoveryClearsLoopEvidence() {
		dog.reset(t);
		Verdict v = null;
		for (int i = 0; i < 40; i++) {
			Sample s = base();
			s.x = 3200 + (i % 2);
			v = step(s, 2_000);
			if (v.stalled) break;
		}
		assertTrue(v.stalled);
		dog.acknowledgeRecovery(t);
		Sample s = base();
		assertFalse("the same samples must not re-trigger immediately", step(s, 2_000).stalled);
	}

	@Test public void standingOnTheWrongPlaneWithoutMovingIsAWrongFloorStall() {
		dog.reset(t);
		Verdict v = null;
		for (int i = 0; i < 40; i++) {
			Sample s = base();
			s.target = new int[]{3200, 3200, 1};
			s.moving = false;
			s.animation = -1;
			v = step(s, 2_000);
			if (v.stalled) break;
		}
		assertNotNull(v);
		assertEquals(Kind.WRONG_FLOOR, v.kind);
		assertEquals(1, v.evidence.get("targetPlane"));
	}

	@Test public void inventoryChangeResetsTheStallClock() {		dog.reset(t);
		for (int i = 0; i < 40; i++) {
			step(base(), 2_000);
		}
		Sample s = base();
		s.invHash = 99;
		Verdict v = step(s, 2_000);
		assertFalse(v.stalled);
		assertTrue(v.sinceProgressMs < 5_000);
	}
}
