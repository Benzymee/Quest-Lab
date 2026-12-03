package net.runelite.client.plugins.microbot.local.bensquestlab;

import static org.junit.Assert.*;
import org.junit.Test;

public class QuestLabEvidenceTest {
	private QuestLabSnapshot snapshot(int x, int stage) {
		QuestLabSnapshot s = new QuestLabSnapshot();
		s.loggedIn = true;
		s.tile = new int[]{x, 3200, 0};
		s.stage = stage;
		return s;
	}

	@Test public void unrelatedChangesNeverVerifyInteraction() {
		QuestLabSnapshot before = snapshot(3200, 1);
		QuestLabSnapshot after = snapshot(3201, 2);
		after.inventory.put(42, 1);
		QuestLabEvidence.Verdict v = QuestLabEvidence.verdict(new QuestLabEvidence.Expect("dialogue"), "UNCONFIRMED", QuestLabEvidence.compare(before, after), after);
		assertFalse(v.verified);
		assertEquals("EFFECT_OBSERVED", v.outcome);
	}

	@Test public void arrivalRequiresExactRequestedRadiusAndPlane() {
		QuestLabSnapshot before = snapshot(3200, 1);
		QuestLabSnapshot after = snapshot(3202, 1);
		QuestLabEvidence.Expect expect = new QuestLabEvidence.Expect("walk");
		expect.tile = new int[]{3200, 3200, 0};
		expect.reach = 1;
		assertFalse(QuestLabEvidence.verdict(expect, "DONE", QuestLabEvidence.compare(before, after), after).verified);
		expect.reach = 2;
		assertTrue(QuestLabEvidence.verdict(expect, "DONE", QuestLabEvidence.compare(before, after), after).verified);
		assertFalse(QuestLabEvidence.verdict(expect, "UNCONFIRMED", QuestLabEvidence.compare(before, after), after).verified);
		assertFalse(QuestLabEvidence.verdict(expect, "DONE", QuestLabEvidence.compare(null, after), after).verified);
	}

	@Test public void bankTransfersRequireMatchingInventoryAndOpenBankDeltas() {
		QuestLabSnapshot before = snapshot(3200, 1);
		QuestLabSnapshot after = snapshot(3200, 1);
		before.bankKnown = after.bankKnown = true;
		before.bankOpen = after.bankOpen = true;
		before.bank.put(995, 500);
		after.bank.put(995, 400);
		after.inventory.put(995, 100);
		QuestLabEvidence.Expect expect = new QuestLabEvidence.Expect("bank_withdraw");
		expect.itemId = 995;
		expect.quantity = 100;
		assertTrue(QuestLabEvidence.verdict(expect, "DONE", QuestLabEvidence.compare(before, after), after).verified);

		after.bank.put(995, 399);
		assertFalse(QuestLabEvidence.verdict(expect, "DONE", QuestLabEvidence.compare(before, after), after).verified);
	}

	@Test public void shopTransactionNeedsExactItemAndCoinDeltas() {
		QuestLabSnapshot before = snapshot(3200, 1);
		QuestLabSnapshot after = snapshot(3200, 1);
		before.inventory.put(995, 100);
		after.inventory.put(995, 90);
		after.inventory.put(258, 5);
		QuestLabEvidence.Expect expect = new QuestLabEvidence.Expect("shop_buy");
		expect.itemId = 258;
		expect.quantity = 5;
		assertTrue(QuestLabEvidence.verdict(expect, "DONE", QuestLabEvidence.compare(before, after), after).verified);
		after.inventory.put(258, 4);
		assertFalse(QuestLabEvidence.verdict(expect, "DONE", QuestLabEvidence.compare(before, after), after).verified);
	}

	@Test public void equipmentWearNeedsBothObservedContainers() {
		QuestLabSnapshot before = snapshot(3200, 1);
		QuestLabSnapshot after = snapshot(3200, 1);
		before.equipmentKnown = after.equipmentKnown = true;
		before.inventoryKnown = after.inventoryKnown = true;
		before.inventory.put(100, 1);
		after.equipment.add(100);
		QuestLabEvidence.Changes c = QuestLabEvidence.compare(before, after);
		assertTrue(QuestLabEvidence.equipmentWorn(before, after, c, 100));
		before.equipment.add(100);
		assertFalse(QuestLabEvidence.equipmentWorn(before, after, c, 100));
	}

	@Test public void equipmentRemovalRequiresKnownSlotAndInventoryChange() {
		QuestLabSnapshot before = snapshot(3200, 1);
		QuestLabSnapshot after = snapshot(3200, 1);
		before.equipmentKnown = after.equipmentKnown = true;
		before.inventoryKnown = after.inventoryKnown = true;
		before.equipmentSlots.put(3, 100);
		after.inventory.put(100, 1);
		QuestLabEvidence.Changes c = QuestLabEvidence.compare(before, after);
		assertTrue(QuestLabEvidence.equipmentRemoved(before, after, c, 3, 100));
		assertFalse(QuestLabEvidence.equipmentRemoved(before, after, c, 4, 100));
		after.inventoryKnown = false;
		assertFalse(QuestLabEvidence.equipmentRemoved(before, after, c, 3, 100));
	}

	@Test public void shopCloseRequiresObservedClosedInterface() {
		QuestLabSnapshot before = snapshot(3200, 1);
		QuestLabSnapshot after = snapshot(3200, 1);
		before.shopOpen = true;
		QuestLabEvidence.Expect expect = new QuestLabEvidence.Expect("shop_close");
		assertTrue(QuestLabEvidence.verdict(expect, "DONE", QuestLabEvidence.compare(before, after), after).verified);
		after.shopOpen = true;
		assertFalse(QuestLabEvidence.verdict(expect, "DONE", QuestLabEvidence.compare(before, after), after).verified);
	}
}
