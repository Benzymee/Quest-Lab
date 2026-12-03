package net.runelite.client.plugins.microbot.local.bensquestlab;

import static org.junit.Assert.*;

import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import net.runelite.client.plugins.microbot.local.bensquestlab.QuestLabDriverOwner.Owner;
import org.junit.Test;

public class QuestLabDriverOwnerTest {
	private final AtomicLong clock = new AtomicLong(1_000);
	private boolean stopsCleanly = true;
	private int quiesced;

	private QuestLabDriverOwner owner() {
		return new QuestLabDriverOwner(o -> {
			quiesced++;
			return stopsCleanly;
		}, clock::get, 10_000);
	}

	@Test public void onlyOneDriverAtATimeAndHandOverQuiescesFirst() {
		QuestLabDriverOwner o = owner();
		assertEquals(Owner.IDLE, o.owner());
		assertTrue((Boolean) o.acquire(Owner.QUEST_HELPER_AUTOPILOT, "q", "start").get("success"));
		assertEquals(0, quiesced);
		assertTrue((Boolean) o.acquire(Owner.RECOVERY, "q", "recover").get("success"));
		assertEquals("the autopilot must be quiesced before recovery takes over", 1, quiesced);
		assertEquals(Owner.RECOVERY, o.owner());
	}

	@Test public void unverifiedQuiesceRefusesWithDriverBusyInsteadOfDoubleDriving() {
		QuestLabDriverOwner o = owner();
		o.acquire(Owner.GUIDED, "g", "run");
		stopsCleanly = false;
		Map<String, Object> r = o.acquire(Owner.QUEST_HELPER_AUTOPILOT, "q", "start");
		assertEquals(false, r.get("success"));
		assertEquals("DRIVER_BUSY", r.get("code"));
		assertEquals(Owner.GUIDED, o.owner());
	}

	@Test public void theDefaultLeaseSurvivesALongIntervention() {
		java.util.concurrent.atomic.AtomicLong clock = new java.util.concurrent.atomic.AtomicLong();
		QuestLabDriverOwner o = new QuestLabDriverOwner(x -> true, clock::get, QuestLabDriverOwner.DEFAULT_LEASE_MS);
		o.acquire(Owner.AI_INTERVENTION, "ai", "walking to a distant item");
		clock.addAndGet(240_000);
		assertFalse("a 150-tile walk must not lose AI control", o.leaseExpired());
		clock.addAndGet(61_000);
		assertTrue("but a vanished AI does eventually release it", o.leaseExpired());
	}

	@Test public void acquireIsIdempotentForTheCurrentOwner() {
		QuestLabDriverOwner o = owner();
		o.acquire(Owner.QUEST_HELPER_AUTOPILOT, "q", "a");
		o.acquire(Owner.QUEST_HELPER_AUTOPILOT, "q", "b");
		assertEquals(0, quiesced);
		assertEquals(Owner.QUEST_HELPER_AUTOPILOT, o.owner());
	}

	@Test public void staleLeaseIsReclaimedSoDriverBusyIsNeverPermanent() {
		QuestLabDriverOwner o = owner();
		o.acquire(Owner.AI_INTERVENTION, "ai", "fix");
		stopsCleanly = false;
		assertEquals("DRIVER_BUSY", o.acquire(Owner.QUEST_HELPER_AUTOPILOT, "q", "x").get("code"));
		clock.addAndGet(11_000);
		assertTrue(o.leaseExpired());
		Map<String, Object> r = o.acquire(Owner.QUEST_HELPER_AUTOPILOT, "q", "x");
		assertEquals(true, r.get("success"));
		assertEquals(true, r.get("reclaimedStale"));
	}

	@Test public void renewingTheLeaseKeepsOwnership() {
		QuestLabDriverOwner o = owner();
		o.acquire(Owner.RECOVERY, "r", "x");
		clock.addAndGet(9_000);
		assertTrue(o.touch(Owner.RECOVERY));
		clock.addAndGet(9_000);
		assertFalse(o.leaseExpired());
		assertFalse("a non-owner cannot renew", o.touch(Owner.GUIDED));
	}

	@Test public void emergencyStopLatchesUntilCleared() {
		QuestLabDriverOwner o = owner();
		o.acquire(Owner.QUEST_HELPER_AUTOPILOT, "q", "x");
		o.emergencyStop("test");
		assertTrue(o.isEmergency());
		assertEquals("EMERGENCY_STOP", o.acquire(Owner.QUEST_HELPER_AUTOPILOT, "q", "x").get("code"));
		o.clearEmergency("ok");
		assertEquals(Owner.IDLE, o.owner());
		assertEquals(true, o.acquire(Owner.QUEST_HELPER_AUTOPILOT, "q", "x").get("success"));
	}

	@Test public void releaseByNonOwnerIsANoOp() {
		QuestLabDriverOwner o = owner();
		o.acquire(Owner.RECOVERY, "r", "x");
		Map<String, Object> r = o.release(Owner.QUEST_HELPER_AUTOPILOT, "nope");
		assertEquals(false, r.get("changed"));
		assertEquals(Owner.RECOVERY, o.owner());
		assertEquals(true, o.release(Owner.RECOVERY, "done").get("changed"));
		assertEquals(Owner.IDLE, o.owner());
	}

	@Test public void manualControlNeverExpiresAndBlocksAutomation() {
		QuestLabDriverOwner o = owner();
		o.acquire(Owner.MANUAL, "human", "playing");
		clock.addAndGet(10_000_000);
		assertFalse(o.leaseExpired());
		stopsCleanly = false; // a human cannot be "quiesced" by software
		assertEquals("DRIVER_BUSY", o.acquire(Owner.QUEST_HELPER_AUTOPILOT, "q", "x").get("code"));
	}
}
