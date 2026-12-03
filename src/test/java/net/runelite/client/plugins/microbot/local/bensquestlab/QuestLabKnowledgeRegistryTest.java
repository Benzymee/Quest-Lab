package net.runelite.client.plugins.microbot.local.bensquestlab;

import static org.junit.Assert.*;

import com.google.gson.Gson;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.Test;

public class QuestLabKnowledgeRegistryTest {
	private QuestLabKnowledge knowledge(Path dir, String version) {
		return new QuestLabKnowledge(dir.resolve("knowledge.jsonl"), dir.resolve("reports"), version, "test-client");
	}

	@Test public void knowledgeIsSearchableAndStampedWithTheVersion() throws Exception {
		Path d = Files.createTempDirectory("ql-know");
		QuestLabKnowledge k = knowledge(d, "1.13.0");
		k.record("BLOCKER", "Cook's Assistant", "DIALOGUE_LOOP", "cook dialogue repeats", "DETECTED");
		k.record("BLOCKER", "Cook's Assistant", "DIALOGUE_LOOP", "cook dialogue repeats", "DETECTED");
		k.record("RECOVERY", "Cook's Assistant", "DIALOGUE_LOOP", "DISMISS_DIALOGUE", "SUCCESS");
		k.record("RECOVERY", "Sheep Shearer", "DIALOGUE_LOOP", "DISMISS_DIALOGUE", "SUCCESS");
		k.record("RECOVERY", "Sheep Shearer", "UNREACHABLE", "OPEN_NEAREST_DOOR", "NO_EFFECT");
		k.record("COMPLETED", "Cook's Assistant", "COMPLETED", "verified", "SUCCESS");
		k.record("FAILED", "Cook's Assistant", "x", "stuck", "FAILED");
		assertEquals(2, k.search("cook", "", "BLOCKER", 10).size());
		assertEquals(1, k.search("", "Sheep Shearer", "RECOVERY", 10).stream().filter(m -> "SUCCESS".equals(m.get("outcome"))).count());
		assertEquals(50, k.reliability("Cook's Assistant"));
		assertEquals(-1, k.reliability("Never Run"));
		assertEquals(java.util.Arrays.asList("DIALOGUE_LOOP"), k.knownBlockers("Cook's Assistant"));
		assertEquals("a recovery that worked is remembered", "DISMISS_DIALOGUE", k.workedBefore("DIALOGUE_LOOP").get(0));
		assertEquals("blockers from an older plugin version are not blamed on this one", 0, knowledge(d, "1.14.0").knownBlockers("Cook's Assistant").size());
	}

	@Test public void aDamagedKnowledgeLineIsSkipped() throws Exception {
		Path d = Files.createTempDirectory("ql-know2");
		QuestLabKnowledge k = knowledge(d, "1.13.0");
		k.record("BLOCKER", "A", "K", "d", "o");
		Files.writeString(d.resolve("knowledge.jsonl"), "{broken\n", java.nio.file.StandardOpenOption.APPEND);
		k.record("BLOCKER", "B", "K", "d", "o");
		assertEquals(2, k.all().size());
	}

	@Test public void reportsContainEverythingRequiredAndAreRetrievable() throws Exception {
		Path d = Files.createTempDirectory("ql-report");
		QuestLabKnowledge k = knowledge(d, "1.13.0");
		QuestLabKnowledge.Run r = new QuestLabKnowledge.Run();
		r.quest = "Cook's Assistant";
		r.account = "main";
		r.character = "Tester";
		r.startedAt = 1_000;
		r.finishedAt = 301_000;
		r.startStage = 0;
		r.endStage = 2;
		r.completionEvidence = "FINISHED x2";
		r.actions = 40;
		r.travelTiles = 310;
		r.failedInteractions = 5;
		r.dialogueLoops = 2;
		r.navigationDelayMs = 90_000;
		r.stalledMs = 60_000;
		r.recoveryMs = 20_000;
		r.recording = "C:/sessions/x";
		Map<String, Object> b = new LinkedHashMap<>();
		b.put("kind", "DIALOGUE_LOOP");
		b.put("reason", "same dialogue 4x");
		r.blockers.add(b);
		Map<String, Object> rec = new LinkedHashMap<>();
		rec.put("blocker", "step|DIALOGUE_LOOP");
		rec.put("action", "DISMISS_DIALOGUE");
		rec.put("outcome", "SUCCESS");
		r.recoveries.add(rec);
		r.suppliesConsumed.put("Egg", 1);
		String path = k.writeReport(r, true);
		assertFalse(path.isEmpty());
		assertTrue(Files.exists(Path.of(path)));
		assertTrue(Files.exists(Path.of(path.replace(".json", ".md"))));
		@SuppressWarnings("unchecked") Map<String, Object> m = new Gson().fromJson(Files.readString(Path.of(path)), Map.class);
		for (String key : new String[]{"quest", "account", "character", "startedAt", "completedAt", "durationMs", "startStage", "endStage",
				"completionEvidence", "actionsPerformed", "travelTiles", "suppliesConsumed", "failedInteractions", "dialogueLoops",
				"navigationDelayMs", "blockers", "recoveryAttempts", "successfulRecoveryStrategies", "rootCauses", "recommendedImprovements",
				"estimatedTimeSavingMs", "recording", "verifiedComplete"}) {
			assertTrue("report is missing " + key, m.containsKey(key));
		}
		assertEquals(true, m.get("verifiedComplete"));
		assertTrue(String.valueOf(m.get("recommendedImprovements")).contains("Dialogue looped 2x"));
		assertEquals(170_000.0, (Double) m.get("estimatedTimeSavingMs"), 0.1);
		List<Map<String, Object>> found = k.reports("Cook's Assistant", 5);
		assertEquals(1, found.size());
		assertEquals(0, k.reports("Sheep Shearer", 5).size());
	}

	@Test public void registryEntriesAreTrustedOnlyWhileTheirProcessLivesAndTheHeartbeatIsFresh() {
		Map<String, Object> e = new LinkedHashMap<>();
		e.put("pid", (double) ProcessHandle.current().pid());
		e.put("processStart", (double) ProcessHandle.current().info().startInstant().get().toEpochMilli());
		e.put("heartbeat", (double) System.currentTimeMillis());
		long now = System.currentTimeMillis();
		assertNull(QuestLabRegistry.staleReason(e, now));
		assertNotNull(QuestLabRegistry.staleReason(e, now + 120_000));
		e.put("pid", 999_999_999d);
		assertTrue(QuestLabRegistry.staleReason(e, now).contains("not running"));
		e.put("pid", (double) ProcessHandle.current().pid());
		e.put("processStart", 12345d);
		assertTrue("pid reuse by another process is detected", QuestLabRegistry.staleReason(e, now).contains("reused"));
	}

	@Test public void conflictsAreReportedForSharedPortsAndAccountLabels() {
		Map<String, Object> a = new LinkedHashMap<>();
		a.put("status", "LIVE");
		a.put("instanceId", "A");
		a.put("port", 8100);
		a.put("account", "main");
		Map<String, Object> b = new LinkedHashMap<>(a);
		b.put("instanceId", "B");
		Map<String, Object> stale = new LinkedHashMap<>(a);
		stale.put("instanceId", "C");
		stale.put("status", "STALE");
		List<String> c = QuestLabRegistry.conflicts(java.util.Arrays.asList(a, b, stale));
		assertEquals(2, c.size());
		assertEquals(0, QuestLabRegistry.conflicts(java.util.Arrays.asList(a, stale)).size());
	}
}
