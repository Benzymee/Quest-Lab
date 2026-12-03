package net.runelite.client.plugins.microbot.local.bensquestlab;

import static org.junit.Assert.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import net.runelite.client.plugins.microbot.local.bensquestlab.QuestLabQueue.Item;
import net.runelite.client.plugins.microbot.local.bensquestlab.QuestLabQueue.ItemState;
import net.runelite.client.plugins.microbot.local.bensquestlab.QuestLabQueue.QueueState;
import org.junit.Test;

public class QuestLabQueueTest {
	private static String canon(String n) {
		String k = n.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]", "");
		switch (k) {
			case "cooksassistant": return "Cook's Assistant";
			case "sheepshearer": return "Sheep Shearer";
			case "runemysteries": return "Rune Mysteries";
			case "xmarksthespot": return "X Marks the Spot";
			case "romeojuliet": return "Romeo & Juliet";
			default: return null;
		}
	}

	private Path dir() throws Exception {
		return Files.createTempDirectory("questlab-queue-test");
	}

	private QuestLabQueue open(Path d) {
		return new QuestLabQueue(d.resolve("queue.json"), d.resolve("history.jsonl"), QuestLabQueueTest::canon);
	}

	private static final List<String> FIVE = Arrays.asList("Cook's Assistant", "Sheep Shearer", "Rune Mysteries", "X Marks the Spot", "Romeo & Juliet");

	@Test public void startsDedupesAndRejectsUnknownQuests() throws Exception {
		QuestLabQueue q = open(dir());
		Map<String, Object> r = q.start(Arrays.asList("cooks assistant", "Cook's Assistant", "Not A Quest", "Sheep Shearer"),
				new QuestLabQueue.Options(), "req-1", "main", "Char");
		assertEquals(true, r.get("success"));
		assertEquals(2, ((List<?>) r.get("items")).size());
		assertEquals(Arrays.asList("Not A Quest"), r.get("rejected"));
		assertEquals("RUNNING", r.get("state"));
	}

	@Test public void sameRequestIdIsIdempotentAndASecondQueueIsRefusedWhileActive() throws Exception {
		QuestLabQueue q = open(dir());
		Object id = q.start(FIVE, new QuestLabQueue.Options(), "req-1", "main", "Char").get("id");
		assertEquals(id, q.start(FIVE, new QuestLabQueue.Options(), "req-1", "main", "Char").get("id"));
		assertEquals("QUEUE_BUSY", q.start(FIVE, new QuestLabQueue.Options(), "req-2", "main", "Char").get("code"));
	}

	@Test public void progressSurvivesARestartAndInFlightItemsAreReconciledNotReplayed() throws Exception {
		Path d = dir();
		QuestLabQueue q = open(d);
		q.start(FIVE, new QuestLabQueue.Options(), "req-1", "main", "Char");
		Item first = q.nextPending();
		q.move(first, ItemState.RUNNING, "going");
		q.finish(first, ItemState.COMPLETED, "done");
		Item second = q.nextPending();
		q.move(second, ItemState.RUNNING, "going");

		QuestLabQueue reopened = open(d);
		assertTrue(reopened.restoredAfterRestart());
		Map<String, Object> s = reopened.status(false);
		assertEquals(1, s.get("completed"));
		Item cur = reopened.current();
		assertEquals("Sheep Shearer", cur.quest);
		assertEquals("in-flight work must be re-derived from live state", ItemState.RECONCILE, cur.state);
		assertEquals(ItemState.COMPLETED, reopened.find("Cook's Assistant").state);
	}

	@Test public void completedQuestsCannotBeRequeuedAsDuplicates() throws Exception {
		QuestLabQueue q = open(dir());
		q.start(FIVE, new QuestLabQueue.Options(), "r", "main", "C");
		Map<String, Object> r = q.add(Arrays.asList("Sheep Shearer", "Cook's Assistant"), -1);
		assertEquals(Arrays.asList("Sheep Shearer", "Cook's Assistant"), r.get("alreadyQueued"));
	}

	@Test public void removeReorderSkipRetryObeyStateRules() throws Exception {
		QuestLabQueue q = open(dir());
		q.start(FIVE, new QuestLabQueue.Options(), "r", "main", "C");
		assertEquals(true, q.reorder("Romeo & Juliet", 0).get("success"));
		assertEquals("Romeo & Juliet", q.nextPending().quest);
		Item running = q.nextPending();
		q.move(running, ItemState.RUNNING, "x");
		assertEquals("IN_FLIGHT", q.remove("Romeo & Juliet").get("code"));
		assertEquals("NOT_MOVABLE", q.reorder("Romeo & Juliet", 3).get("code"));
		assertEquals(true, q.remove("Rune Mysteries").get("success"));
		assertEquals(true, q.skip("Sheep Shearer", "not today").get("success"));
		assertEquals(ItemState.SKIPPED, q.find("Sheep Shearer").state);
		assertEquals(true, q.retry("Sheep Shearer").get("success"));
		assertEquals(ItemState.PENDING, q.find("Sheep Shearer").state);
		q.finish(running, ItemState.COMPLETED, "ok");
		assertEquals("ALREADY_DONE", q.retry("Romeo & Juliet").get("code"));
	}

	@Test public void pauseResumeAndStopChangeQueueState() throws Exception {
		QuestLabQueue q = open(dir());
		q.start(FIVE, new QuestLabQueue.Options(), "r", "main", "C");
		q.pause("test");
		assertEquals(QueueState.PAUSED, q.queue().state);
		q.resume();
		assertEquals(QueueState.RUNNING, q.queue().state);
		Item it = q.nextPending();
		q.move(it, ItemState.RUNNING, "x");
		q.stop("done");
		assertEquals(QueueState.STOPPED, q.queue().state);
		assertEquals("a stopped in-flight item goes back to pending, never half-state", ItemState.PENDING, it.state);
	}

	@Test public void historyRecordsTerminalItemsAndSurvivesRestart() throws Exception {
		Path d = dir();
		QuestLabQueue q = open(d);
		q.start(FIVE, new QuestLabQueue.Options(), "r", "main", "C");
		Item it = q.nextPending();
		q.finish(it, ItemState.COMPLETED, "verified");
		q.finish(q.nextPending(), ItemState.BLOCKED, "stuck");
		List<Map<String, Object>> h = open(d).history(10);
		assertEquals(2, h.size());
		assertEquals("BLOCKED", h.get(0).get("state"));
		assertEquals("COMPLETED", h.get(1).get("state"));
	}

	@Test public void aCorruptJournalIsPreservedAndNeverBlocksAFreshStart() throws Exception {
		Path d = dir();
		Files.writeString(d.resolve("queue.json"), "{not json");
		QuestLabQueue q = open(d);
		assertNull(q.queue());
		assertEquals(true, q.start(FIVE, new QuestLabQueue.Options(), "r", "main", "C").get("success"));
		assertTrue(Files.list(d).anyMatch(p -> p.getFileName().toString().contains("corrupt")));
	}
}
