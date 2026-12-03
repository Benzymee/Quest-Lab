package net.runelite.client.plugins.microbot.local.bensquestlab;

import static org.junit.Assert.*;

import com.google.gson.Gson;
import java.util.Map;
import java.util.List;
import net.runelite.api.coords.WorldPoint;
import net.runelite.client.plugins.microbot.shortestpath.Transport;
import net.runelite.client.plugins.microbot.shortestpath.TransportType;
import net.runelite.client.plugins.microbot.local.benactionlog.BenActionLog;
import org.junit.Test;

public class QuestLabApiSafetyTest {
	@Test
	public void recordingControlsRefuseWhenNoSessionExists() {
		QuestLabRecorder recorder = new QuestLabRecorder(QuestLabGson.create(new Gson()), BenActionLog.forScript("questlab-safety-test"));
		QuestLabApi api = new QuestLabApi(new BensQuestLabConfig() { }, recorder, null, null, null, () -> "");
		for (String path : new String[]{"/questlab/record/pause", "/questlab/record/resume"}) {
			Map<?, ?> result = (Map<?, ?>) api.handle("POST", path, Map.of(), Map.of());
			assertEquals(path, Boolean.FALSE, result.get("success"));
			assertFalse(recorder.isPaused());
		}
	}

	@Test
	public void historyReturnsEmptyWithoutRecordingAndEnforcesLimits() {
		QuestLabRecorder recorder = new QuestLabRecorder(QuestLabGson.create(new Gson()), BenActionLog.forScript("questlab-safety-test"));
		Map<String, Object> result = QuestLabGameReads.history(recorder, "dialogue", -10);
		assertEquals(Boolean.FALSE, result.get("recording"));
		assertTrue(((java.util.List<?>) result.get("entries")).isEmpty());
		assertTrue(String.valueOf(result.get("note")).contains("last session"));
	}

	@Test
	public void gameActionsRemainDeniedWithoutPermission() {
		QuestLabApi api = new QuestLabApi(new BensQuestLabConfig() { }, null, null, null, null, () -> "");
		for (String path : new String[]{"/questlab/quest/run", "/questlab/walk/to", "/questlab/act/npc", "/questlab/act/dialogue/continue", "/questlab/act/qh-step",
				"/questlab/bank/open", "/questlab/bank/close", "/questlab/bank/withdraw", "/questlab/bank/deposit",
				"/questlab/shop/buy", "/questlab/shop/sell", "/questlab/shop/close", "/questlab/act/inventory-slot",
				"/questlab/act/equipment-wear", "/questlab/act/equipment-remove", "/questlab/ui/click", "/questlab/ui/input-number",
				"/questlab/ui/close", "/questlab/bank/withdraw-all", "/questlab/bank/deposit-all", "/questlab/bank/deposit-inventory",
				"/questlab/ge/open", "/questlab/ge/buy", "/questlab/ge/sell", "/questlab/ge/collect", "/questlab/ge/cancel"}) {
			Map<?, ?> result = (Map<?, ?>) api.handle("POST", path, Map.of(), Map.of());
			assertEquals(path, Boolean.FALSE, result.get("success"));
		}
	}

	@Test
	public void routeDiagnosticsPreserveFloorTransitionsAndObstacleTransportDetails() {
		List<Map<String, Object>> floors = QuestLabApi.planeChanges(List.of(
				new WorldPoint(2740, 3309, 0), new WorldPoint(2741, 3309, 0), new WorldPoint(2742, 3309, 1)));
		assertEquals(1, floors.size());
		assertEquals(2, floors.get(0).get("pathIndex"));
		assertArrayEquals(new int[]{2741, 3309, 0}, (int[]) floors.get(0).get("from"));
		assertArrayEquals(new int[]{2742, 3309, 1}, (int[]) floors.get(0).get("to"));

		Transport ladder = new Transport(new WorldPoint(2741, 3309, 0), new WorldPoint(2742, 3309, 1),
				"Upstairs", TransportType.TRANSPORT, false, "Climb-up", "Ladder", 12345);
		Map<String, Object> detail = QuestLabApi.transportSummary(ladder);
		assertEquals("Ladder", detail.get("name"));
		assertEquals("Climb-up", detail.get("action"));
		assertEquals(12345, detail.get("objectId"));
		assertEquals("TRANSPORT", detail.get("type"));
		assertArrayEquals(new int[]{2741, 3309, 0}, (int[]) detail.get("origin"));
		assertArrayEquals(new int[]{2742, 3309, 1}, (int[]) detail.get("destination"));
	}
}
