package net.runelite.client.plugins.microbot.local.bensquestlab;

import static org.junit.Assert.*;

import java.util.List;
import java.util.Map;
import org.junit.Test;

public class QuestLabUiTest {
	@Test public void matchesByTextActionOrBoth() {
		assertTrue(QuestLabUi.matches("<col=ff9040>Build</col>", List.of(), "build", "", true));
		assertTrue(QuestLabUi.matches("Oak chair", List.of("Build"), "chair", "", false));
		assertFalse(QuestLabUi.matches("Oak chair", List.of("Build"), "chair", "", true));
		assertTrue(QuestLabUi.matches("Oak chair", List.of("Build"), "", "build", false));
		assertFalse(QuestLabUi.matches("Oak chair", List.of("Examine"), "chair", "Build", false));
		assertFalse(QuestLabUi.matches("Oak chair", List.of("Build"), "", "", false));
		assertFalse(QuestLabUi.matches("", List.of(), "chair", "", false));
	}

	@Test public void namedActionMapsToItsMenuOp() {
		assertEquals(3, QuestLabUi.opIndex(new String[]{"Value", "Buy 1", "Buy 5", null}, "buy 5"));
		assertEquals(0, QuestLabUi.opIndex(new String[]{"Value"}, "Buy 5"));
		assertEquals(0, QuestLabUi.opIndex(null, "Buy 5"));
	}

	@Test public void geOfferEvidenceNeedsANewMatchingOffer() {
		java.util.List<QuestLabGe.Offer> before = new java.util.ArrayList<>();
		java.util.List<QuestLabGe.Offer> after = new java.util.ArrayList<>();
		after.add(new QuestLabGe.Offer(0, 1539, 100, 25, 0, 0, "BUYING"));
		assertTrue(QuestLabGe.offerCreated(before, after, 1539, 100, 25, true));
		assertFalse(QuestLabGe.offerCreated(before, after, 1539, 100, 26, true));
		assertFalse(QuestLabGe.offerCreated(before, after, 1539, 100, 25, false));
		before.add(new QuestLabGe.Offer(0, 1539, 100, 25, 0, 0, "BUYING"));
		assertFalse("a pre-existing offer is not a new one", QuestLabGe.offerCreated(before, after, 1539, 100, 25, true));
		assertTrue(QuestLabGe.hasOfferFor(after, 1539));
	}

	@Test public void shopQuantitiesSplitIntoGameButtons() {
		assertEquals(50, QuestLabApi.largestChunk(137));
		assertEquals(5, QuestLabApi.largestChunk(7));
		assertEquals(1, QuestLabApi.largestChunk(1));
		assertEquals(0, QuestLabApi.largestChunk(0));
		assertEquals(10, QuestLabApi.smallerChunk(50));
		assertEquals(1, QuestLabApi.smallerChunk(5));
	}

	@Test public void interfaceVerdictsNeedObservedChange() {
		QuestLabSnapshot before = new QuestLabSnapshot();
		QuestLabSnapshot after = new QuestLabSnapshot();
		before.loggedIn = after.loggedIn = true;
		before.visibleGroups.add(161);
		after.visibleGroups.add(161);
		QuestLabEvidence.Expect click = new QuestLabEvidence.Expect("ui_click");
		assertFalse(QuestLabEvidence.verdict(click, "DONE", QuestLabEvidence.compare(before, after), after).verified);
		after.visibleGroups.add(458);
		assertTrue(QuestLabEvidence.verdict(click, "DONE", QuestLabEvidence.compare(before, after), after).verified);

		QuestLabEvidence.Expect input = new QuestLabEvidence.Expect("ui_input_number");
		before.amountPrompt = true;
		after.amountPrompt = true;
		assertFalse(QuestLabEvidence.verdict(input, "DONE", QuestLabEvidence.compare(before, after), after).verified);
		after.amountPrompt = false;
		assertTrue(QuestLabEvidence.verdict(input, "DONE", QuestLabEvidence.compare(before, after), after).verified);
	}

	@Test public void capabilitiesAreHonestAboutGaps() {
		Map<String, Object> caps = QuestLabApi.capabilities();
		assertEquals(BensQuestLabPlugin.version, caps.get("plugin"));
		assertFalse(((List<?>) caps.get("notSupported")).contains("Grand Exchange"));
		assertTrue(((List<?>) caps.get("errorCodes")).contains("DUPLICATE_OFFER"));
		assertTrue(((List<?>) caps.get("errorCodes")).contains("SPENDING_LIMIT"));
	}
}
