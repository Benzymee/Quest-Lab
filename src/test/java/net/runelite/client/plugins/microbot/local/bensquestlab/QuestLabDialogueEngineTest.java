package net.runelite.client.plugins.microbot.local.bensquestlab;

import static org.junit.Assert.*;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.Test;

public class QuestLabDialogueEngineTest {
	private static final class Fixture implements QuestLabDialogueEngine.Input {
		final AtomicLong now = new AtomicLong(1000);
		final List<String> events = new ArrayList<>();
		final QuestLabDialogueEngine engine = new QuestLabDialogueEngine(this, now::get);
		public void holdSpace() { events.add("DOWN"); }
		public void releaseSpace() { events.add("UP"); }
		public void choose(String text) { events.add("CHOOSE:" + text); }
		QuestLabDialogueEngine.View view(String state, String text) {
			QuestLabDialogueEngine.View v = new QuestLabDialogueEngine.View();
			v.available = v.loggedIn = true; v.quest = "Below Ice Mountain"; v.guide = "Atlas"; v.stage = 10;
			v.text = text; v.page = "231";
			v.open = !state.equals("NO_DIALOGUE");
			v.continued = state.equals("CONTINUE");
			v.cutscene = state.equals("CUTSCENE");
			v.choiceVisible = state.equals("CHOICE");
			if (v.choiceVisible) v.options = List.of("Yes.", "No.");
			v.expected = List.of("Yes.");
			return v;
		}
		void start() { engine.start(180000, false, List.of()); }
		void advance(long ms, QuestLabDialogueEngine.View v) { now.addAndGet(ms); engine.tick(v); }
	}

	@Test public void atlasBlankContinueHoldsAndReleasesBeforeExactYes() {
		Fixture f = new Fixture(); f.start();
		QuestLabDialogueEngine.View blank = f.view("CONTINUE", "");
		f.engine.tick(blank); assertEquals(List.of("DOWN"), f.events);
		f.advance(100, blank); assertEquals(List.of("DOWN"), f.events);
		f.advance(1, f.view("CHOICE", ""));
		assertEquals(List.of("DOWN", "UP", "CHOOSE:Yes."), f.events);
		assertEquals(0, f.engine.status().get("verifiedChoices"));
		f.advance(1, f.view("CONTINUE", "Training"));
		assertEquals(1, f.engine.status().get("verifiedChoices"));
		assertEquals("DOWN", f.events.get(f.events.size() - 1));
		f.advance(1, f.view("NO_DIALOGUE", ""));
		f.advance(1200, f.view("NO_DIALOGUE", ""));
		assertEquals("COMPLETE", f.engine.status().get("state"));
		assertEquals(true, f.engine.status().get("verified"));
	}

	@Test public void transitionsTriggerFastRepeatWithoutTimerClickLoop() {
		Fixture f = new Fixture(); f.start();
		f.engine.tick(f.view("CONTINUE", "first page"));
		f.advance(1, f.view("CONTINUE", "second page"));
		assertEquals(List.of("DOWN", "DOWN"), f.events);
		f.advance(1, f.view("CONTINUE", "second page longer"));
		assertEquals(2, f.events.size()); // animated rendering of same page is not another press
		f.now.addAndGet(1500); f.engine.watchdog(true);
		assertEquals("UP", f.events.get(f.events.size()-1));
		f.engine.tick(f.view("CONTINUE", "second page longer"));
		assertEquals(3, f.events.size()); // after hard release, no blind press at unchanged page
	}

	@Test public void choiceAndUnsafeStatesImmediatelyRelease() {
		for (String reason : List.of("NOT_LOGGED_IN", "ACCOUNT_MISMATCH", "PERMISSION_DENIED", "PROTECTED_INTERFACE", "PROTECTED_ITEM")) {
			Fixture f = new Fixture(); f.start(); f.engine.tick(f.view("CONTINUE", ""));
			QuestLabDialogueEngine.View bad = f.view("CONTINUE", ""); bad.refusal = reason;
			f.advance(1, bad);
			assertEquals(List.of("DOWN", "UP"), f.events);
			assertEquals("STALLED", f.engine.status().get("state"));
			assertEquals(reason, f.engine.status().get("error"));
		}
	}

	@Test public void unknownChoiceNeverGuessesYes() {
		Fixture f = new Fixture(); f.start();
		QuestLabDialogueEngine.View v = f.view("CHOICE", ""); v.expected = List.of("Maybe");
		f.engine.tick(v);
		assertTrue(f.events.isEmpty());
		assertTrue(String.valueOf(f.engine.status().get("error")).startsWith("CHOICE_UNRECOGNIZED"));
	}

	@Test public void multipleMatchingAnswersAreNotGuessed() {
		assertNull(QuestLabDialogueEngine.match(List.of("Yes.", "No."), List.of("Yes.", "No.")));
		assertEquals("Yes.", QuestLabDialogueEngine.match(List.of("Yes.", "No."), List.of("yes.")));
	}

	@Test public void cancellationAndWatchdogReleaseExactlyOnce() {
		Fixture f = new Fixture(); f.start(); f.engine.tick(f.view("CONTINUE", ""));
		f.engine.cancel("cancelled"); f.engine.cancel("again"); f.engine.watchdog(false);
		assertEquals(List.of("DOWN", "UP"), f.events);
		assertEquals("CANCELLED", f.engine.status().get("state"));
		Fixture g = new Fixture(); g.start(); g.engine.tick(g.view("CONTINUE", ""));
		g.now.addAndGet(2000); g.engine.watchdog(false);
		assertEquals(List.of("DOWN", "UP"), g.events);
		assertEquals("STALLED", g.engine.status().get("state"));
	}

	@Test public void animatedBlankAndLongCutsceneDoNotBecomeFalseFailure() {
		Fixture f = new Fixture(); f.start(); f.engine.tick(f.view("CONTINUE", ""));
		f.advance(100, f.view("TEXT_RENDERING", ""));
		f.advance(5000, f.view("CUTSCENE", ""));
		f.advance(60000, f.view("CUTSCENE", ""));
		assertTrue(f.engine.active());
		f.advance(1, f.view("CONTINUE", "After cutscene"));
		assertTrue(f.engine.active());
		assertEquals("DOWN", f.events.get(f.events.size()-1));
	}

	@Test public void unchangedContinueAndChoiceAreNeverBlindlyRetried() {
		Fixture f = new Fixture(); f.start(); f.engine.tick(f.view("CONTINUE", ""));
		f.advance(10001, f.view("CONTINUE", ""));
		assertTrue(String.valueOf(f.engine.status().get("error")).startsWith("STATE_UNCHANGED"));
		assertEquals(List.of("DOWN", "UP"), f.events);
		Fixture g = new Fixture(); g.start(); g.engine.tick(g.view("CHOICE", ""));
		g.advance(10001, g.view("CHOICE", ""));
		assertTrue(String.valueOf(g.engine.status().get("error")).startsWith("STATE_UNCHANGED"));
		assertEquals(List.of("CHOOSE:Yes."), g.events);
	}

	@Test public void stopAtChoiceDoesNotSelect() {
		Fixture f = new Fixture(); f.engine.start(5000, true, List.of());
		f.engine.tick(f.view("CONTINUE", "")); f.advance(1, f.view("CHOICE", ""));
		assertEquals(List.of("DOWN", "UP"), f.events);
		assertEquals("CHOICE_REACHED", f.engine.status().get("state"));
	}

	@Test public void repeatGuardResetsOnlyAfterVerifiedQuestOrGuideProgress() {
		Fixture f = new Fixture(); f.start();
		for (int i = 0; i < 3; i++) {
			f.engine.tick(f.view("CHOICE", ""));
			f.advance(1, f.view("CONTINUE", "page" + i));
		}
		f.engine.tick(f.view("CHOICE", ""));
		assertTrue(String.valueOf(f.engine.status().get("error")).startsWith("REPEAT_GUARD_TRIGGERED"));
		Fixture g = new Fixture(); g.start();
		for (int i = 0; i < 3; i++) {
			g.engine.tick(g.view("CHOICE", "")); g.advance(1, g.view("CONTINUE", "page" + i));
		}
		QuestLabDialogueEngine.View progressed = g.view("CHOICE", ""); progressed.stage = 11;
		g.engine.tick(progressed);
		assertTrue(g.engine.active());
		assertEquals("CHOOSE:Yes.", g.events.get(g.events.size()-1));
	}

	@Test public void guideChangeVerifiesChoiceEvenIfDialogueRemainsOpen() {
		Fixture f = new Fixture(); f.start(); f.engine.tick(f.view("CHOICE", ""));
		QuestLabDialogueEngine.View v = f.view("CHOICE", ""); v.guide = "Checkal";
		f.advance(1, v);
		assertEquals(1, f.engine.status().get("verifiedChoices"));
	}

	@Test public void temporaryEmptyChoiceRenderingNeverStartsSpace() {
		Fixture f = new Fixture(); f.start(); f.engine.tick(f.view("CONTINUE", ""));
		QuestLabDialogueEngine.View choice = f.view("CHOICE", ""); choice.options = List.of();
		f.advance(1, choice); f.advance(1, choice);
		assertEquals(List.of("DOWN", "UP"), f.events);
		assertTrue(f.engine.active());
		f.advance(1, f.view("CHOICE", ""));
		assertEquals("CHOOSE:Yes.", f.events.get(f.events.size()-1));
	}

	@Test public void transientNoDialogueAfterChoiceDoesNotCountAsVerified() {
		Fixture f = new Fixture(); f.start(); f.engine.tick(f.view("CHOICE", ""));
		f.advance(1, f.view("NO_DIALOGUE", "")); f.advance(1300, f.view("NO_DIALOGUE", ""));
		assertTrue(f.engine.active());
		assertEquals(0, f.engine.status().get("verifiedChoices"));
		f.advance(9000, f.view("NO_DIALOGUE", ""));
		assertTrue(String.valueOf(f.engine.status().get("error")).startsWith("STATE_UNCHANGED"));
	}

	@Test public void exactEmoteMappingDoesNotAcceptPartialNames() {
		assertNotNull(QuestLabEmote.resolve("Flex"));
		assertNull(QuestLabEmote.resolve("fle"));
		assertNull(QuestLabEmote.resolve(""));
	}
}
