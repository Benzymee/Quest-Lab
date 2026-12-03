package net.runelite.client.plugins.microbot.local.bensquestlab;

import static org.junit.Assert.*;

import java.awt.event.KeyEvent;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.Test;

public class QuestLabPlaystyleTest {
	private static QuestLabPlaystyle.Event click(int seq, String kind, String option, String target) {
		QuestLabPlaystyle.Event e = new QuestLabPlaystyle.Event();
		e.type = "click";
		e.seq = seq;
		e.kind = kind;
		e.option = option;
		e.target = target;
		e.activity = QuestLabPlaystyle.activityFor(kind, option, target);
		return e;
	}

	private static QuestLabPlaystyle.Event correction(int ofSeq) {
		QuestLabPlaystyle.Event e = new QuestLabPlaystyle.Event();
		e.type = "correction";
		e.ofSeq = ofSeq;
		return e;
	}

	@Test public void repeatedChoicesAcrossSessionsBecomeReliableAndOneOffsDoNot() {
		List<QuestLabPlaystyle.Event> s1 = List.of(click(1, "NPC", "Bank", "Banker"), click(2, "NPC", "Bank", "Banker"),
				click(3, "OBJECT", "Open", "Door"));
		List<QuestLabPlaystyle.Event> s2 = List.of(click(1, "NPC", "Bank", "Banker"), click(2, "NPC", "Talk-to", "Banker"));
		QuestLabPlaystyle.Profile p = QuestLabPlaystyle.analyze(List.of(s1, s2));
		QuestLabPlaystyle.Preference banker = p.learned.get("menu:NPC:Banker");
		assertEquals("Bank", banker.value);
		assertEquals("reliable", banker.confidence);
		assertEquals(Integer.valueOf(1), banker.alternatives.get("Talk-to"));
		assertEquals("observed", p.learned.get("menu:OBJECT:Door").confidence);
	}

	@Test public void correctedAndCancelledClicksAreNotPreferences() {
		List<QuestLabPlaystyle.Event> s = new ArrayList<>();
		for (int i = 1; i <= 4; i++) s.add(click(i, "OBJECT", "Search", "Crate"));
		for (int i = 1; i <= 4; i++) s.add(correction(i));
		s.add(click(9, "OTHER_NOISE", "Cancel", ""));
		QuestLabPlaystyle.Profile p = QuestLabPlaystyle.analyze(List.of(s, s));
		assertNull(p.learned.get("menu:OBJECT:Crate"));
		assertEquals(0, p.clicksAnalyzed);
	}

	@Test public void keysLayoutsAndEatingAreLearned() {
		List<QuestLabPlaystyle.Event> s = new ArrayList<>();
		for (int i = 0; i < 3; i++) {
			QuestLabPlaystyle.Event k = new QuestLabPlaystyle.Event();
			k.type = "key";
			k.key = "ESCAPE";
			s.add(k);
			QuestLabPlaystyle.Event l = new QuestLabPlaystyle.Event();
			l.type = "inventory_layout";
			l.layout = new LinkedHashMap<>(Map.of("0", 385, "27", 995));
			s.add(l);
			QuestLabPlaystyle.Event eat = click(10 + i, "ITEM", "Eat", "Shark");
			eat.hpPercent = 40 + i * 10;
			s.add(eat);
		}
		QuestLabPlaystyle.Profile p = QuestLabPlaystyle.analyze(List.of(s, s));
		assertEquals("ESCAPE", p.learned.get("keys").value);
		assertEquals("0", p.learned.get("inventory:385").value);
		assertEquals("reliable", p.learned.get("inventory:385").confidence);
		assertEquals("50", p.learned.get("combat:eatAtHpPercent").value);
		assertEquals(Integer.valueOf(0), QuestLabPlaystyle.preferredSlots(p).get(385));
	}

	@Test public void overridesWinDisabledKeysVanishAndOptionsMustBeAvailable() {
		QuestLabPlaystyle.Profile p = QuestLabPlaystyle.analyze(List.of(
				List.of(click(1, "NPC", "Bank", "Banker"), click(2, "NPC", "Bank", "Banker")),
				List.of(click(1, "NPC", "Bank", "Banker"))));
		assertEquals("Bank", QuestLabPlaystyle.preferredOption(p, "NPC", "Banker", List.of("Talk-to", "Bank", "Collect")));
		assertNull("not available right now", QuestLabPlaystyle.preferredOption(p, "NPC", "Banker", List.of("Talk-to")));
		p.overrides.put("menu:NPC:Banker", "Collect");
		assertEquals("Collect", QuestLabPlaystyle.preferredOption(p, "NPC", "Banker", List.of("Talk-to", "Bank", "Collect")));
		assertEquals("user", ((Map<?, ?>) QuestLabPlaystyle.effective(p, "menu").get("menu:NPC:Banker")).get("source"));
		p.disabled.add("menu:NPC:Banker");
		assertNull(QuestLabPlaystyle.preferredOption(p, "NPC", "Banker", List.of("Bank", "Collect")));
		assertFalse(QuestLabPlaystyle.effective(p, "menu").containsKey("menu:NPC:Banker"));
	}

	@Test public void layoutMovesSwapIntoPreferredSlots() {
		Map<Integer, Integer> current = new LinkedHashMap<>(Map.of(0, 995, 5, 385));
		List<int[]> moves = QuestLabPlaystyle.layoutMoves(current, Map.of(385, 0));
		assertEquals(1, moves.size());
		assertArrayEquals(new int[]{385, 5, 0}, moves.get(0));
		assertTrue(QuestLabPlaystyle.layoutMoves(Map.of(0, 385), Map.of(385, 0)).isEmpty());
		assertTrue("missing item", QuestLabPlaystyle.layoutMoves(Map.of(0, 995), Map.of(385, 3)).isEmpty());
	}

	@Test public void onlyGameKeysAreRecordedAndSent() {
		assertEquals("ESCAPE", QuestLabPlaystyle.gameKey(KeyEvent.VK_ESCAPE, false));
		assertEquals("F5", QuestLabPlaystyle.gameKey(KeyEvent.VK_F5, false));
		assertNull("letters are never recorded", QuestLabPlaystyle.gameKey(KeyEvent.VK_A, true));
		assertNull("digits outside dialogue could be chat", QuestLabPlaystyle.gameKey(KeyEvent.VK_3, false));
		assertEquals("DIGIT_3", QuestLabPlaystyle.gameKey(KeyEvent.VK_3, true));
		assertEquals(Integer.valueOf(KeyEvent.VK_F12), QuestLabInteraction.keyCode("F12"));
		assertEquals(Integer.valueOf(KeyEvent.VK_2), QuestLabInteraction.keyCode("2"));
		assertNull(QuestLabInteraction.keyCode("A"));
		assertNull(QuestLabInteraction.keyCode("F13"));
	}

	@Test public void menuRowsMapToScreenRows() {
		java.awt.Point p = QuestLabInteraction.menuRowPoint(100, 200, 120, 2);
		assertEquals(160, p.x);
		assertEquals(200 + 19 + 30 + 7, p.y);
	}

	@Test public void sessionsCanBeComparedExportedAndDeleted() throws Exception {
		Path dir = Files.createTempDirectory("questlab-playstyle");
		Files.createDirectories(dir.resolve("sessions"));
		String line = "{\"type\":\"click\",\"seq\":1,\"kind\":\"NPC\",\"option\":\"Bank\",\"target\":\"Banker\"}\n";
		Files.writeString(dir.resolve("sessions").resolve("20261122-100000.jsonl"), line + line.replace("\"seq\":1", "\"seq\":2"), StandardCharsets.UTF_8);
		Files.writeString(dir.resolve("sessions").resolve("20261122-110000.jsonl"), line.replace("Bank\"", "Talk-to\""), StandardCharsets.UTF_8);
		QuestLabPlaystyle ps = new QuestLabPlaystyle(dir, new BensQuestLabConfig() { }, () -> false, () -> "");
		QuestLabPlaystyle.Profile p = ps.analyze();
		assertEquals(2, p.sessionsAnalyzed);
		assertEquals("Bank", ps.loadProfile().learned.get("menu:NPC:Banker").value);
		Map<String, Object> cmp = ps.compare("");
		assertEquals(1, ((List<?>) cmp.get("different")).size());
		assertEquals(2, ((List<?>) ps.export().get("sessions")).size());
		assertEquals(Boolean.TRUE, ps.delete("", true).get("success"));
		assertTrue(ps.sessionFiles().isEmpty());
		assertFalse(Files.exists(dir.resolve("profile.json")));
		ps.shutdown();
	}

	@Test public void recordingRefusesWithoutTheSetting() {
		QuestLabApi api = new QuestLabApi(new BensQuestLabConfig() { }, null, null, null, null, () -> "");
		api.attachPlaystyle(new QuestLabPlaystyle(QuestLabPlaystyle.defaultDir(), new BensQuestLabConfig() { }, () -> false, () -> ""));
		Map<?, ?> r = (Map<?, ?>) api.handle("POST", "/questlab/interaction/record/start", Map.of(), Map.of());
		assertEquals(Boolean.FALSE, r.get("success"));
		Map<?, ?> click = (Map<?, ?>) api.handle("POST", "/questlab/input/mouse-click", Map.of(), Map.of("x", 1, "y", 1));
		assertEquals("raw input needs the action switch", Boolean.FALSE, click.get("success"));
	}
}
