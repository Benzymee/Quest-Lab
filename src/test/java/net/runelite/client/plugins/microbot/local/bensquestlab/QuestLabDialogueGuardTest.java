package net.runelite.client.plugins.microbot.local.bensquestlab;

import static org.junit.Assert.*;
import org.junit.Test;

public class QuestLabDialogueGuardTest {
	@Test public void detectsAlternatingLoopAndResetsOnStage() {
		QuestLabDialogueGuard guard = new QuestLabDialogueGuard();
		for (int i = 0; i < 3; i++) {
			assertTrue(guard.allow(10, "A"));
			assertTrue(guard.allow(10, "B"));
		}
		assertFalse(guard.allow(10, "A"));
		assertTrue(guard.allow(11, "A"));
	}

	@Test public void missingTextFailsClosedAndManualResetClearsHistory() {
		QuestLabDialogueGuard guard = new QuestLabDialogueGuard();
		assertFalse(guard.allow(1, " "));
		for (int i = 0; i < 3; i++) assertTrue(guard.allow(1, "A"));
		assertFalse(guard.allow(1, "A"));
		guard.reset();
		assertTrue(guard.allow(1, "A"));
	}
}
