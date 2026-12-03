package net.runelite.client.plugins.microbot.local.bensquestlab;

import static org.junit.Assert.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.Test;

public class QuestLabQuestRunTest {
	private static final class Driver implements QuestLabQuestRun.Driver {
		int starts;
		int stops;
		boolean busy;
		String refusal;
		boolean throwOnStart;
		final QuestLabQuestRun.Progress p = new QuestLabQuestRun.Progress();
		public String refusal(String account, String character) { return refusal; }
		public boolean busy() { return busy; }
		public void start(String quest) {
			starts++;
			if (throwOnStart) throw new IllegalStateException("fixture");
			p.active = true;
		}
		public void stop(String reason) { stops++; p.active = false; }
		public QuestLabQuestRun.Progress progress(String quest) { return p; }
	}

	private Path journal() throws Exception { return Files.createTempDirectory("questlab-run-test").resolve("quest-run.json"); }
	private Map<String, Object> start(QuestLabQuestRun runner) { return runner.start("Cook's Assistant", "main", "Character", "request-1"); }

	@Test public void runsBetweenRpcCallsAndRequiresObservedQuestCompletion() throws Exception {
		Driver d = new Driver();
		QuestLabQuestRun r = new QuestLabQuestRun(journal(), d);
		Map<String, Object> queued = start(r);
		assertEquals("QUEUED", queued.get("state"));
		assertEquals(false, queued.get("verified"));
		assertEquals(0, d.starts);
		r.tick();
		assertEquals("RUNNING", r.status(null).get("state"));
		d.p.stage = 1; d.p.actions = 20; d.p.step = "Deliver ingredients";
		r.tick();
		assertEquals(20, r.status(null).get("actions"));
		assertEquals(false, r.status(null).get("verified"));
		d.p.completed = true;
		r.tick();
		assertEquals("COMPLETED", r.status(null).get("state"));
		assertEquals(true, r.status(null).get("verified"));
		assertEquals(1, d.starts);
		assertFalse(r.active());
	}

	@Test public void retriesAreIdempotentAndDifferentQuestOrIdentityCannotReplaceAnActiveRun() throws Exception {
		Driver d = new Driver();
		QuestLabQuestRun r = new QuestLabQuestRun(journal(), d);
		Object id = start(r).get("id");
		assertEquals(id, start(r).get("id"));
		assertEquals(false, r.start("Sheep Shearer", "main", "Character", "request-1").get("success"));
		assertEquals(false, r.start("Sheep Shearer", "main", "Character", "request-2").get("success"));
		assertEquals(false, r.start("Cook's Assistant", "alt", "Other", "request-3").get("success"));
		assertEquals(id, r.start("Cook's Assistant", "main", "Character", "another-retry").get("id"));
		r.tick();
		assertEquals(1, d.starts);
	}

	@Test public void stopBeforeDispatchAndStaleStopAreSafeAndIdempotent() throws Exception {
		Driver d = new Driver();
		QuestLabQuestRun r = new QuestLabQuestRun(journal(), d);
		String id = (String) start(r).get("id");
		assertEquals(false, r.stop("not-this-run").get("success"));
		assertTrue(r.active());
		assertEquals("STOPPED", r.stop(id).get("state"));
		r.stop(id); r.tick();
		assertEquals(0, d.starts);
		assertEquals(1, d.stops);
		assertEquals(false, r.status("not-this-run").get("success"));
	}

	@Test public void permissionAndIdentityRevocationBlockWithoutAnotherAction() throws Exception {
		for (String reason : new String[]{"PERMISSION_DENIED", "NOT_LOGGED_IN", "ACCOUNT_MISMATCH", "EMERGENCY_STOP"}) {
			Driver d = new Driver();
			QuestLabQuestRun r = new QuestLabQuestRun(journal(), d);
			start(r); r.tick();
			d.refusal = reason;
			r.tick(); r.tick();
			assertEquals("BLOCKED", r.status(null).get("state"));
			assertEquals(reason, r.status(null).get("reason"));
			assertEquals(1, d.starts);
			assertFalse(d.p.active);
		}
	}

	@Test public void refusalBeforeStartAndBusyDriverNeverDispatch() throws Exception {
		Driver d = new Driver();
		QuestLabQuestRun r = new QuestLabQuestRun(journal(), d);
		d.refusal = "ACCOUNT_NOT_BOUND";
		assertEquals(false, start(r).get("success"));
		d.refusal = null; d.busy = true;
		assertEquals(false, start(r).get("success"));
		d.busy = false; start(r); d.busy = true;
		r.tick();
		assertEquals("BLOCKED", r.status(null).get("state"));
		assertEquals(0, d.starts);
	}

	@Test public void blockersAndUnverifiedEffectsCannotReportCompletion() throws Exception {
		Driver d = new Driver();
		QuestLabQuestRun r = new QuestLabQuestRun(journal(), d);
		start(r); r.tick();
		d.p.blocked = true; d.p.reason = "UNCONFIRMED: inspect dialogue";
		r.tick();
		assertEquals("BLOCKED", r.status(null).get("state"));
		assertEquals(false, r.status(null).get("verified"));
		assertFalse(d.p.active);
	}

	@Test public void aStoppedEngineIsNotACompletedQuest() throws Exception {
		Driver d = new Driver();
		QuestLabQuestRun r = new QuestLabQuestRun(journal(), d);
		start(r); r.tick(); d.p.active = false;
		r.tick();
		assertEquals("FAILED", r.status(null).get("state"));
		assertEquals(false, r.status(null).get("verified"));
	}

	@Test public void processRestartPreservesIdButNeverReplaysInput() throws Exception {
		Path file = journal();
		Driver d = new Driver();
		QuestLabQuestRun original = new QuestLabQuestRun(file, d);
		Object id = start(original).get("id");
		original.tick();
		Driver restoredDriver = new Driver();
		QuestLabQuestRun restored = new QuestLabQuestRun(file, restoredDriver);
		assertEquals("INTERRUPTED", restored.status(null).get("state"));
		assertEquals(id, restored.status(null).get("id"));
		restored.tick();
		assertEquals(0, restoredDriver.starts);
		assertEquals(id, start(restored).get("id")); // same retry key returns its interrupted result
		assertFalse(restored.active());
		assertNotEquals(id, restored.start("Cook's Assistant", "main", "Character", "new-request").get("id"));
	}

	@Test public void completedResultsSurviveReloadAndRetry() throws Exception {
		Path file = journal(); Driver d = new Driver();
		QuestLabQuestRun r = new QuestLabQuestRun(file, d);
		Object id = start(r).get("id"); r.tick(); d.p.completed = true; r.tick();
		QuestLabQuestRun restored = new QuestLabQuestRun(file, new Driver());
		assertEquals(true, restored.status(null).get("verified"));
		assertEquals(id, start(restored).get("id"));
		assertFalse(restored.active());
	}

	@Test public void exceptionsStopTheDriverAndDoNotRetry() throws Exception {
		Driver d = new Driver(); d.throwOnStart = true;
		QuestLabQuestRun r = new QuestLabQuestRun(journal(), d);
		start(r); r.tick(); r.tick();
		assertEquals("FAILED", r.status(null).get("state"));
		assertEquals(1, d.starts);
		assertEquals(1, d.stops);
	}

	@Test public void corruptJournalIsPreservedAndFailsClosed() throws Exception {
		Path file = journal(); Files.writeString(file, "not-json");
		try { new QuestLabQuestRun(file, new Driver()); fail("corrupt journal must not be ignored"); }
		catch (IllegalStateException expected) { assertEquals("not-json", Files.readString(file)); }
	}

	@Test public void unrelatedEffectsAndQuestChangesDoNotVerifyAGuidedInput() {
		QuestLabSnapshot before = new QuestLabSnapshot();
		QuestLabSnapshot after = new QuestLabSnapshot();
		before.loggedIn = after.loggedIn = true;
		before.quest = after.quest = "Cook's Assistant";
		before.stage = after.stage = 1;
		before.xp = 0; after.xp = 10;
		after.animation = 123;
		QuestPlan.Action action = new QuestPlan.Action(); action.type = "OBJECT";
		assertFalse(QuestLabEvidence.questStepConfirmed(action, before, after, false));
		after.stage = 2;
		assertTrue(QuestLabEvidence.questStepConfirmed(action, before, after, false));
		after.stage = 0;
		assertFalse(QuestLabEvidence.questStepConfirmed(action, before, after, false));
		after.quest = "Sheep Shearer";
		assertFalse(QuestLabEvidence.questStepConfirmed(action, before, after, true));
	}

	@Test public void talkAndPickupRequireTheirSpecificObservedEffect() {
		QuestLabSnapshot before = new QuestLabSnapshot(); QuestLabSnapshot after = new QuestLabSnapshot();
		before.loggedIn = after.loggedIn = true;
		before.quest = after.quest = "Cook's Assistant";
		QuestPlan.Action a = new QuestPlan.Action(); a.type = "NPC"; a.option = "Talk-to";
		after.inDialogue = true; after.dialogueText = "Hello";
		assertTrue(QuestLabEvidence.questStepConfirmed(a, before, after, false));
		a.option = "Trade";
		assertFalse(QuestLabEvidence.questStepConfirmed(a, before, after, false));
		a.type = "PICKUP"; a.itemId = 1925;
		after.inventory.put(1925, 1);
		assertFalse(QuestLabEvidence.questStepConfirmed(a, before, after, false));
		before.inventoryKnown = after.inventoryKnown = true;
		assertTrue(QuestLabEvidence.questStepConfirmed(a, before, after, false));
		a.itemId = 1933;
		assertFalse(QuestLabEvidence.questStepConfirmed(a, before, after, false));
	}

	@Test public void unwritableJournalNeverAcceptsOrDispatchesARun() throws Exception {
		Path parent = Files.createTempFile("questlab-run-not-a-directory", ".txt");
		Driver d = new Driver();
		QuestLabQuestRun r = new QuestLabQuestRun(parent.resolve("quest-run.json"), d);
		try { start(r); fail("persist before accepting"); } catch (IllegalStateException expected) { }
		assertFalse(r.active());
		r.tick();
		assertEquals(0, d.starts);
		assertEquals("IDLE", r.status(null).get("state"));
		assertEquals(false, r.status("unknown").get("success"));
	}

	@Test public void resumeRefusesUnchangedUncertainInputAndRequiresOriginalCharacter() throws Exception {
		Driver d = new Driver(); QuestLabQuestRun r = new QuestLabQuestRun(journal(), d);
		d.p.stage = 10; d.p.token = "Atlas";
		String id = String.valueOf(start(r).get("id")); r.tick();
		d.p.blocked = true; d.p.reason = "UNCONFIRMED: input issued"; r.tick();
		assertEquals(false, r.resume(id, "alt", "Different").get("success"));
		assertEquals(false, r.resume(id, "main", "Character").get("success"));
		assertEquals(1, d.starts);
		d.p.blocked = false; d.p.token = "Checkal";
		assertEquals("QUEUED", r.resume(id, "main", "Character").get("state"));
		r.tick(); assertEquals(2, d.starts);
	}

	@Test public void missingRequirementsMayResumeOnlyWhenObservedResolved() throws Exception {
		Driver d = new Driver(); QuestLabQuestRun r = new QuestLabQuestRun(journal(), d);
		d.p.stage = 10; d.p.token = "Atlas";
		String id = String.valueOf(start(r).get("id")); r.tick();
		d.p.blocked = true; d.p.reason = "missing items: 1 cooked meat"; r.tick();
		assertEquals(false, r.resume(id, "main", "Character").get("success"));
		d.p.blocked = false; d.p.requirementsMet = true;
		assertEquals("QUEUED", r.resume(id, "main", "Character").get("state"));
	}
}
