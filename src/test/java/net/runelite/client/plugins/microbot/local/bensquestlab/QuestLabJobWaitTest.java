package net.runelite.client.plugins.microbot.local.bensquestlab;

import static org.junit.Assert.*;
import java.util.Collections;
import org.junit.Test;

public class QuestLabJobWaitTest {
	@Test public void waitDistinguishesTimeoutAndTerminalUnconfirmed() throws Exception {
		QuestLabReplayScript.Job job = new QuestLabReplayScript.Job("test", "item", "item", Collections.emptyMap(), null, null);
		assertFalse(job.awaitTerminal(1));
		job.status = "UNCONFIRMED";
		assertTrue(job.awaitTerminal(0));
		assertFalse((Boolean) job.toMap().get("verified"));
	}

	@Test public void waitWakesWhenCancelled() throws Exception {
		QuestLabReplayScript.Job job = new QuestLabReplayScript.Job("test", "item", "item", Collections.emptyMap(), null, null);
		Thread worker = new Thread(() -> { job.result = "cancelled"; job.status = "CANCELLED"; job.signalWaiters(); });
		worker.start();
		assertTrue(job.awaitTerminal(2000));
		worker.join();
		assertEquals("cancelled", job.toMap().get("result"));
	}
}
