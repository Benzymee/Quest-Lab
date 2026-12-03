package net.runelite.client.plugins.microbot.local.bensquestlab;

import static org.junit.Assert.*;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Map;
import java.util.Queue;
import org.junit.Test;

/** Exercises cancellation without a client, walker destination or gameplay input. */
public class QuestLabCancellationTest {

	private static Field field(String name) throws Exception {
		Field f = QuestLabReplayScript.class.getDeclaredField(name);
		f.setAccessible(true);
		return f;
	}

	private static QuestLabReplayScript.Job job(String id) {
		return new QuestLabReplayScript.Job(id, "npc", "test only", Map.of(), null, null);
	}

	@Test
	@SuppressWarnings("unchecked")
	public void cancelsQueuedAndRunningJobsAndIsIdempotent() throws Exception {
		QuestLabReplayScript script = new QuestLabReplayScript();
		QuestLabReplayScript.Job queued = job("queued");
		QuestLabReplayScript.Job running = job("running");
		running.status = "RUNNING";
		((Queue<QuestLabReplayScript.Job>) field("jobQueue").get(script)).add(queued);
		field("currentJob").set(script, running);
		assertEquals(2, script.cancelJobs("validation"));
		for (QuestLabReplayScript.Job j : new QuestLabReplayScript.Job[]{queued, running}) {
			assertEquals("CANCELLED", j.status);
			assertEquals("CANCELLED", j.toMap().get("outcome"));
			assertEquals(Boolean.FALSE, j.toMap().get("verified"));
			assertTrue(j.finishedAt > 0);
		}
		assertNull(field("currentJob").get(script));
		assertEquals(0, script.cancelJobs("again"));
	}

	@Test
	public void lateCompletionCannotOverwriteCancellationOrClearAnotherJob() throws Exception {
		QuestLabReplayScript script = new QuestLabReplayScript();
		QuestLabReplayScript.Job cancelled = job("cancelled");
		cancelled.status = "CANCELLED";
		cancelled.result = "stopped";
		QuestLabReplayScript.Job next = job("next");
		field("currentJob").set(script, next);
		Method finish = QuestLabReplayScript.class.getDeclaredMethod("finishJob",
				QuestLabReplayScript.Job.class, String.class, String.class);
		finish.setAccessible(true);
		finish.invoke(script, cancelled, "DONE", "late completion");
		assertEquals("CANCELLED", cancelled.status);
		assertEquals("stopped", cancelled.result);
		assertSame(next, field("currentJob").get(script));
	}

	@Test
	public void emergencyLatchClearsPendingControlsAndRefusesRemoteRestart() throws Exception {
		QuestLabReplayScript script = new QuestLabReplayScript();
		field("pendingStart").set(script, QuestLabMode.REPLAY);
		field("oneShot").set(script, (Runnable) () -> fail("must never execute"));
		field("resumeRequested").set(script, true);
		script.clearPendingControls();
		assertTrue(script.isEmergencyStopLatched());
		assertNull(field("pendingStart").get(script));
		assertNull(field("oneShot").get(script));
		assertFalse(field("resumeRequested").getBoolean(script));
		assertNull(script.submit("npc", "must refuse", Map.of(), null, null));
		script.requestStart(QuestLabMode.REPLAY, true);
		assertTrue(script.isEmergencyStopLatched());
		assertNull(field("pendingStart").get(script));
	}
}
