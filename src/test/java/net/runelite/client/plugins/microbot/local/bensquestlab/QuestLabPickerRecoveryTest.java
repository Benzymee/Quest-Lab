package net.runelite.client.plugins.microbot.local.bensquestlab;

import static org.junit.Assert.*;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;
import net.runelite.client.plugins.microbot.local.bensquestlab.QuestLabQuestPicker.Candidate;
import net.runelite.client.plugins.microbot.local.bensquestlab.QuestLabQuestPicker.Request;
import net.runelite.client.plugins.microbot.local.bensquestlab.QuestLabQuestPicker.Result;
import net.runelite.client.plugins.microbot.local.bensquestlab.QuestLabRecovery.Action;
import net.runelite.client.plugins.microbot.local.bensquestlab.QuestLabRecovery.Outcome;
import net.runelite.client.plugins.microbot.local.bensquestlab.QuestLabWatchdog.Kind;
import org.junit.Test;

public class QuestLabPickerRecoveryTest {
	private static Candidate c(String name, String difficulty, String length, int x, int y) {
		Candidate c = new Candidate();
		c.name = name;
		c.difficulty = difficulty;
		c.length = length;
		c.wikiKnown = true;
		c.start = new int[]{x, y, 0};
		return c;
	}

	private static List<String> names(Result r) {
		return r.picks.stream().map(p -> p.candidate.name).collect(Collectors.toList());
	}

	@Test public void picksOnlyLiveUnfinishedNoviceNonCombatQuests() {
		Candidate done = c("Cook's Assistant", "Novice", "Short", 3208, 3213);
		done.state = "FINISHED";
		Candidate sheep = c("Sheep Shearer", "Novice", "Short", 3189, 3272);
		Candidate rune = c("Rune Mysteries", "Novice", "Short", 3210, 3220);
		Candidate vamp = c("Vampyre Slayer", "Novice", "Short", 3098, 3268);
		vamp.kills = Arrays.asList("Count Draynor (level 34)");
		Candidate hard = c("Dragon Slayer I", "Experienced", "Long", 3190, 3365);
		Request r = new Request();
		r.count = 5;
		Result res = QuestLabQuestPicker.select(Arrays.asList(done, sheep, rune, vamp, hard), r);
		assertEquals(2, res.picks.size());
		assertTrue(names(res).containsAll(Arrays.asList("Sheep Shearer", "Rune Mysteries")));
		assertTrue(res.rejected.get("Cook's Assistant").contains("already completed"));
		assertTrue(res.rejected.get("Vampyre Slayer").contains("combat"));
		assertTrue(res.rejected.get("Dragon Slayer I").contains("difficulty"));
	}

	@Test public void respectsTheRequestedCountAndPrefersNearbyShortQuests() {
		List<Candidate> all = new ArrayList<>();
		all.add(c("Near Short", "Novice", "Short", 3200, 3200));
		all.add(c("Far Short", "Novice", "Short", 2400, 3200));
		all.add(c("Near Long", "Novice", "Very Long", 3205, 3200));
		Request r = new Request();
		r.count = 2;
		r.here = new int[]{3200, 3200, 0};
		Result res = QuestLabQuestPicker.select(all, r);
		assertEquals(2, res.picks.size());
		assertEquals("Near Short", res.picks.get(0).candidate.name);
		assertFalse(names(res).contains("Far Short"));
	}

	@Test public void prerequisitesAreOrderedBeforeTheQuestThatNeedsThem() {
		Candidate pre = c("Rune Mysteries", "Novice", "Short", 3210, 3220);
		Candidate main = c("Needs Runes", "Novice", "Short", 3205, 3220);
		main.prerequisites = Arrays.asList("Rune Mysteries");
		Request r = new Request();
		r.count = 2;
		Result res = QuestLabQuestPicker.select(Arrays.asList(main, pre), r);
		assertEquals(Arrays.asList("Rune Mysteries", "Needs Runes"), names(res));
	}

	@Test public void aQuestWhoseUnfinishedPrerequisiteIsUnsafeIsRejected() {
		Candidate pre = c("Fighty", "Novice", "Short", 3210, 3220);
		pre.kills = Arrays.asList("Dragon (level 90)");
		Candidate main = c("Needs Fighty", "Novice", "Short", 3205, 3220);
		main.prerequisites = Arrays.asList("Fighty");
		Result res = QuestLabQuestPicker.select(Arrays.asList(main, pre), new Request());
		assertTrue(res.rejected.containsKey("Needs Fighty"));
	}

	@Test public void hardcoreRejectsUnratedCombatAndUnknownWikiData() {
		Candidate known = c("Safe", "Novice", "Short", 0, 0);
		Candidate unknown = c("Unknown", "", "", 0, 0);
		unknown.wikiKnown = false;
		Candidate rat = c("Rat Quest", "Novice", "Short", 0, 0);
		rat.kills = Arrays.asList("Giant rat (level 3)");
		Request r = new Request();
		r.hardcore = true;
		r.combat = "allow";
		Result res = QuestLabQuestPicker.select(Arrays.asList(known, unknown, rat), r);
		assertEquals(Arrays.asList("Safe", "Rat Quest"), names(res).stream().sorted((a, b) -> b.compareTo(a)).collect(Collectors.toList()));
		assertTrue(res.rejected.containsKey("Unknown"));
	}

	@Test public void historyAndKnownBlockersMoveQuestsDownTheRanking() {
		Candidate good = c("Good", "Novice", "Short", 0, 0);
		good.reliabilityPercent = 100;
		Candidate bad = c("Bad", "Novice", "Short", 0, 0);
		bad.reliabilityPercent = 20;
		bad.knownBlockers = Arrays.asList("DIALOGUE_LOOP");
		Request r = new Request();
		r.count = 2;
		assertEquals(Arrays.asList("Good", "Bad"), names(QuestLabQuestPicker.select(Arrays.asList(bad, good), r)));
	}

	// ── recovery ladder ─────────────────────────────────────────────────────

	@Test public void everyKindHasABoundedLadderEndingInEscalation() {
		for (Kind k : Kind.values()) {
			if (k == Kind.NONE) continue;
			List<Action> l = QuestLabRecovery.ladder(k);
			assertFalse(k + " needs at least one rung", l.isEmpty());
			assertTrue(k + " ladder must be bounded", l.size() <= 6);
			assertEquals(l.size(), new java.util.HashSet<>(l).size());
		}
	}

	@Test public void laddersWalkDownRungByRungThenExhaust() {
		java.util.Map<Action, Outcome> tried = QuestLabRecovery.newAttempt();
		List<Action> ladder = QuestLabRecovery.ladder(Kind.DIALOGUE_LOOP);
		assertEquals("answering the dialogue from Quest Helper/wiki comes before closing it",
				Arrays.asList(Action.CHOOSE_DIALOGUE, Action.DISMISS_DIALOGUE, Action.CLOSE_INTERFACES, Action.RESELECT_QUEST), ladder);
		for (int i = 0; i < ladder.size(); i++) {
			assertEquals(ladder.get(i), QuestLabRecovery.next(Kind.DIALOGUE_LOOP, tried));
			tried.put(ladder.get(i), Outcome.NO_EFFECT);
		}
		assertNull(QuestLabRecovery.next(Kind.DIALOGUE_LOOP, tried));
		assertTrue(QuestLabRecovery.exhausted(Kind.DIALOGUE_LOOP, tried));
	}

	@Test public void theWrongFloorAndDangerLaddersStartWithTheActionThatActuallyHelps() {
		assertEquals(Action.TAKE_STAIRS, QuestLabRecovery.ladder(Kind.WRONG_FLOOR).get(0));
		assertEquals(Action.RETREAT, QuestLabRecovery.ladder(Kind.DANGER).get(0));
		assertTrue("a bank or shop must be closable", QuestLabRecovery.ladder(Kind.INTERFACE_LOOP).contains(Action.CLOSE_BANK_OR_SHOP));
		assertTrue(QuestLabRecovery.ladder(Kind.NO_PROGRESS).contains(Action.CLOSE_BANK_OR_SHOP));
		assertTrue(QuestLabRecovery.ladder(Kind.UNREACHABLE).contains(Action.TAKE_STAIRS));
	}

	@Test public void anUncertainRungIsNeverRepeatedAndBlocksTheNextOne() {
		java.util.Map<Action, Outcome> tried = QuestLabRecovery.newAttempt();
		Action a = QuestLabRecovery.next(Kind.INTERACTION_LOOP, tried);
		tried.put(a, Outcome.UNCERTAIN);
		assertNull("must wait for live state to settle instead of re-dispatching", QuestLabRecovery.next(Kind.INTERACTION_LOOP, tried));
		assertFalse(QuestLabRecovery.exhausted(Kind.INTERACTION_LOOP, tried));
	}
}
