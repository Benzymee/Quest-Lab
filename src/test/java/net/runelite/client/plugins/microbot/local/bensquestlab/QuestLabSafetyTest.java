package net.runelite.client.plugins.microbot.local.bensquestlab;

import static org.junit.Assert.*;

import java.util.Arrays;
import java.util.Collections;
import net.runelite.client.plugins.microbot.local.bensquestlab.QuestLabSafety.Input;
import net.runelite.client.plugins.microbot.local.bensquestlab.QuestLabSafety.Level;
import org.junit.Test;

public class QuestLabSafetyTest {
	private Input hc() {
		Input in = new Input();
		in.hardcore = true;
		in.hp = 10;
		in.maxHp = 10;
		in.food = 5;
		in.x = 3222;
		in.y = 3218;
		return in;
	}

	@Test public void healthyHardcoreAccountIsOk() {
		assertEquals(Level.OK, QuestLabSafety.evaluate(hc()).level);
	}

	@Test public void lowHpWithFoodMeansEat() {
		Input in = hc();
		in.hp = 4;
		assertEquals(Level.EAT, QuestLabSafety.evaluate(in).level);
	}

	@Test public void criticalHpWithNoFoodAndNoEscapeStops() {
		Input in = hc();
		in.hp = 2;
		in.food = 0;
		assertEquals(Level.STOP, QuestLabSafety.evaluate(in).level);
	}

	@Test public void criticalHpWithNoFoodButAUsableEscapeRetreats() {
		Input in = hc();
		in.hp = 2;
		in.food = 0;
		in.escapeItems = 1;
		assertEquals(Level.RETREAT, QuestLabSafety.evaluate(in).level);
	}

	@Test public void fightingWithoutFoodRetreats() {
		Input in = hc();
		in.food = 0;
		in.inCombat = true;
		assertEquals(Level.RETREAT, QuestLabSafety.evaluate(in).level);
	}

	@Test public void wildernessAlwaysStopsEvenOnANormalAccount() {
		Input in = new Input();
		in.x = 3100;
		in.y = 3700;
		assertTrue(QuestLabSafety.inWilderness(in.x, in.y, 0));
		assertEquals(Level.STOP, QuestLabSafety.evaluate(in).level);
	}

	@Test public void lostConnectionStops() {
		Input in = hc();
		in.connectionHealthy = false;
		assertEquals(Level.STOP, QuestLabSafety.evaluate(in).level);
	}

	@Test public void accountTypeComesFromTheGameVarbit() {
		assertTrue(QuestLabSafety.isHardcore(3));
		assertTrue(QuestLabSafety.isHardcore(5));
		assertFalse(QuestLabSafety.isHardcore(1));
		assertTrue(QuestLabSafety.isIronFamily(3));
		assertFalse(QuestLabSafety.isIronFamily(0));
	}

	@Test public void escapeCrystalAndTeleportsAreDifferentMechanisms() {
		assertEquals(QuestLabSafety.EscapeKind.ESCAPE_CRYSTAL, QuestLabSafety.classifyEscape("Escape crystal"));
		assertEquals(QuestLabSafety.EscapeKind.TELEPORT_TAB, QuestLabSafety.classifyEscape("Varrock teleport"));
		assertEquals(QuestLabSafety.EscapeKind.TELEPORT_JEWELLERY, QuestLabSafety.classifyEscape("Amulet of glory(4)"));
		assertEquals(QuestLabSafety.EscapeKind.NONE, QuestLabSafety.classifyEscape("Bronze sword"));
		assertFalse("tabs fail deep in the Wilderness", QuestLabSafety.escapeUsableAt(QuestLabSafety.EscapeKind.TELEPORT_TAB, 30));
		assertTrue(QuestLabSafety.escapeUsableAt(QuestLabSafety.EscapeKind.TELEPORT_TAB, 5));
		assertTrue(QuestLabSafety.escapeUsableAt(QuestLabSafety.EscapeKind.ESCAPE_CRYSTAL, 30));
		assertFalse(QuestLabSafety.escapeUsableAt(QuestLabSafety.EscapeKind.NONE, 0));
	}

	@Test public void foeLevelsAreParsedAndUnknownMeansUnsafe() {
		assertEquals(0, QuestLabSafety.maxFoeLevel(Collections.emptyList()));
		assertEquals(3, QuestLabSafety.maxFoeLevel(Arrays.asList("Giant rat (level 3)")));
		assertEquals(34, QuestLabSafety.maxFoeLevel(Arrays.asList("Giant rat (level 3)", "Count Draynor (level 34)")));
		assertEquals(-1, QuestLabSafety.maxFoeLevel(Arrays.asList("Some mysterious beast")));
	}

	@Test public void retreatEatsFirstWhenHpIsLowAndFoodIsAvailable() {
		Input in = hc();
		in.hp = 4;
		assertEquals(QuestLabSafety.Retreat.EAT, QuestLabSafety.retreatPlan(in, new int[]{3300, 3218, 0}).action);
	}

	@Test public void retreatUsesAUsableEscapeWhenThereIsNoFood() {
		Input in = hc();
		in.hp = 2;
		in.food = 0;
		in.escapeItems = 1;
		in.escapeUsableHere = true;
		assertEquals(QuestLabSafety.Retreat.USE_ESCAPE, QuestLabSafety.retreatPlan(in, new int[]{3300, 3218, 0}).action);
	}

	@Test public void retreatWalksDirectlyAwayFromTheAggressor() {
		Input in = hc();
		in.hp = 6;
		in.food = 0;
		in.escapeItems = 0;
		in.x = 3200;
		in.y = 3200;
		QuestLabSafety.RetreatPlan p = QuestLabSafety.retreatPlan(in, new int[]{3190, 3200, 0});
		assertEquals(QuestLabSafety.Retreat.WALK_AWAY, p.action);
		assertEquals("the aggressor is west, so retreat east", 3214, p.walkTo[0]);
		assertEquals(3200, p.walkTo[1]);
		assertEquals(0, p.walkTo[2]);
	}

	@Test public void retreatIsHonestWhenThereIsNoWayOut() {
		Input in = hc();
		in.hp = 6;
		in.food = 0;
		in.escapeItems = 0;
		assertEquals(QuestLabSafety.Retreat.IMPOSSIBLE, QuestLabSafety.retreatPlan(in, null).action);
	}

	@Test public void hardcoreDefaultsToNoviceNonCombatQuests() {		QuestLabSafety.QuestFacts ok = new QuestLabSafety.QuestFacts();
		ok.name = "Cook's Assistant";
		ok.difficulty = "Novice";
		ok.wikiKnown = true;
		assertNull(QuestLabSafety.hardcoreRefusal(ok, false, 5));

		QuestLabSafety.QuestFacts fight = new QuestLabSafety.QuestFacts();
		fight.name = "Vampyre Slayer";
		fight.difficulty = "Novice";
		fight.wikiKnown = true;
		fight.kills = Arrays.asList("Count Draynor (level 34)");
		assertNotNull(QuestLabSafety.hardcoreRefusal(fight, false, 5));
		assertNull("explicit authorisation lifts the default", QuestLabSafety.hardcoreRefusal(fight, true, 5));

		QuestLabSafety.QuestFacts unknown = new QuestLabSafety.QuestFacts();
		unknown.name = "Mystery";
		assertNotNull("no wiki data is never assumed safe", QuestLabSafety.hardcoreRefusal(unknown, false, 5));

		QuestLabSafety.QuestFacts hard = new QuestLabSafety.QuestFacts();
		hard.name = "Hard";
		hard.difficulty = "Intermediate";
		hard.wikiKnown = true;
		assertNotNull(QuestLabSafety.hardcoreRefusal(hard, false, 5));
	}
}
