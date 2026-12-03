package net.runelite.client.plugins.microbot.local.bensquestlab;

import static org.junit.Assert.*;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import net.runelite.client.plugins.microbot.local.bensquestlab.QuestLabNav.Kind;
import net.runelite.client.plugins.microbot.local.bensquestlab.QuestLabNav.Nearby;
import org.junit.Test;

public class QuestLabNavTest {
	private static Nearby obj(int id, String name, int x, int y, int plane, int distance, String... actions) {
		Nearby n = new Nearby();
		n.id = id;
		n.name = name;
		n.tile = new int[]{x, y, plane};
		n.distance = distance;
		n.actions = new ArrayList<>(Arrays.asList(actions));
		n.kind = QuestLabNav.classify(name, n.actions);
		n.option = QuestLabNav.optionFor(n.kind, n.actions);
		return n;
	}

	@Test public void objectsAreClassifiedFromTheirRealNamesAndActions() {
		assertEquals(Kind.DOOR, QuestLabNav.classify("Door", Arrays.asList("Open", "Close")));
		assertEquals(Kind.GATE, QuestLabNav.classify("Gate", Arrays.asList("Open")));
		assertEquals(Kind.STAIRS_UP, QuestLabNav.classify("Stairs", Arrays.asList("Climb-up")));
		assertEquals(Kind.STAIRS_DOWN, QuestLabNav.classify("Stairs", Arrays.asList("Climb-down")));
		assertEquals(Kind.LADDER_DOWN, QuestLabNav.classify("Ladder", Arrays.asList("Climb-down")));
		assertEquals(Kind.CAVE_ENTRANCE, QuestLabNav.classify("Cave entrance", Arrays.asList("Enter")));
		assertEquals(Kind.CAVE_EXIT, QuestLabNav.classify("Cave", Arrays.asList("Exit", "Climb-up")));
		assertEquals(Kind.PORTAL, QuestLabNav.classify("Portal", Arrays.asList("Enter")));
		assertEquals(Kind.CURTAIN, QuestLabNav.classify("Curtain", Arrays.asList("Open")));
		assertEquals(Kind.OTHER, QuestLabNav.classify("Tree", Arrays.asList("Chop down")));
	}

	@Test public void theMenuOptionComesFromTheObjectsOwnActions() {
		assertEquals("Climb-down", QuestLabNav.optionFor(Kind.STAIRS_DOWN, Arrays.asList("Examine", "Climb-down")));
		assertEquals("Open", QuestLabNav.optionFor(Kind.DOOR, Arrays.asList("Open", "Close")));
		assertEquals("Enter", QuestLabNav.optionFor(Kind.CAVE_ENTRANCE, Arrays.asList("Enter")));
		assertEquals("Climb-up", QuestLabNav.optionFor(Kind.STAIRS_UP, Arrays.asList("Examine")));
	}

	@Test public void aTargetOnePlaneAbovePicksStairsUpEvenWhenStairsDownAreCloser() {
		List<Nearby> objects = Arrays.asList(
				obj(1, "Stairs", 0, 0, 0, 1, "Climb-down"),
				obj(2, "Stairs", 0, 0, 0, 4, "Climb-up"),
				obj(3, "Door", 0, 0, 0, 2, "Open"));
		Nearby best = QuestLabNav.best(objects, 0, 1, new HashSet<>());
		assertNotNull(best);
		assertEquals(2, best.id);
		assertEquals(Kind.STAIRS_UP, best.kind);
	}

	@Test public void aTargetOnePlaneBelowPicksStairsDown() {
		List<Nearby> objects = Arrays.asList(
				obj(1, "Stairs", 0, 0, 0, 4, "Climb-down"),
				obj(2, "Stairs", 0, 0, 0, 1, "Climb-up"));
		assertEquals(1, QuestLabNav.best(objects, 0, -1, new HashSet<>()).id);
	}

	@Test public void onTheSamePlaneTheNearestDoorWinsAndStairsAreNotUsed() {
		List<Nearby> objects = Arrays.asList(
				obj(1, "Stairs", 0, 0, 0, 1, "Climb-up"),
				obj(2, "Gate", 0, 0, 0, 3, "Open"),
				obj(3, "Door", 0, 0, 0, 2, "Open"));
		Nearby best = QuestLabNav.best(objects, 0, 0, new HashSet<>());
		assertEquals(3, best.id);
	}

	@Test public void aTransitionThatAlreadyFailedIsNeverChosenAgain() {
		List<Nearby> objects = Arrays.asList(
				obj(1, "Stairs", 0, 0, 0, 1, "Climb-up"),
				obj(2, "Ladder", 0, 0, 0, 5, "Climb-up"));
		assertEquals(1, QuestLabNav.best(objects, 0, 1, new HashSet<>()).id);
		assertEquals("the failed one is skipped and the next is tried", 2,
				QuestLabNav.best(objects, 0, 1, new HashSet<>(Arrays.asList(1))).id);
		assertNull(QuestLabNav.best(objects, 0, 1, new HashSet<>(Arrays.asList(1, 2))));
	}

	@Test public void objectsOnAnotherPlaneAreNotCandidates() {
		List<Nearby> objects = Arrays.asList(obj(1, "Stairs", 0, 0, 1, 1, "Climb-down"));
		assertNull(QuestLabNav.best(objects, 0, 1, new HashSet<>()));
	}

	@Test public void needsTransitionIsTrueOnlyWhenTheStepIsElsewhereAndNothingCanChangePlane() {
		int[] player = {3200, 3200, 0};
		int[] target = {3200, 3200, 1};
		assertTrue(QuestLabNav.needsTransition(player, target, new ArrayList<>()));
		assertFalse(QuestLabNav.needsTransition(player, target,
				Arrays.asList(obj(1, "Stairs", 0, 0, 0, 2, "Climb-up"))));
		assertFalse("same plane needs no transition", QuestLabNav.needsTransition(player, new int[]{3200, 3200, 0}, new ArrayList<>()));
	}

	@Test public void describeNamesTheObjectTheKindAndTheOption() {
		String d = QuestLabNav.describe(obj(42, "Ladder", 0, 0, 0, 3, "Climb-up"));
		assertTrue(d, d.contains("Ladder") && d.contains("42") && d.contains("LADDER_UP") && d.contains("Climb-up"));
		assertEquals("none", QuestLabNav.describe(null));
	}
}
