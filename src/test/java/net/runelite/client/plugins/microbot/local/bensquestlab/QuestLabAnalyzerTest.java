package net.runelite.client.plugins.microbot.local.bensquestlab;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import com.google.gson.Gson;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.Test;

public class QuestLabAnalyzerTest {
	private final Gson gson = new Gson();
	private int seq;
	private int tick;

	private Map<String, Object> ev(String type, Object... kv) {
		Map<String, Object> e = new LinkedHashMap<>();
		e.put("type", type);
		e.put("t", 1_000_000L + tick * 600L);
		e.put("tick", tick++);
		e.put("seq", ++seq);
		e.put("p", new int[]{3208, 3220, 0});
		for (int i = 0; i + 1 < kv.length; i += 2) {
			e.put((String) kv[i], kv[i + 1]);
		}
		return e;
	}

	private List<Map<String, Object>> roundTrip(List<Map<String, Object>> events) {
		// The analyser reads JSON lines, so go through Gson like the real files do.
		List<Map<String, Object>> out = new ArrayList<>();
		for (Map<String, Object> e : events) {
			out.add(gson.fromJson(gson.toJson(e), Map.class));
		}
		return out;
	}

	private List<Map<String, Object>> cooksAssistant() {
		List<Map<String, Object>> l = new ArrayList<>();
		l.add(ev("session_start", "quest", "Cook's Assistant", "questEnum", "COOKS_ASSISTANT", "var", "varp", "varId", 29,
				"stage", 0, "plugin", "Bens Quest Lab test", "mode", "RECORD_ONLY",
				"inventory", List.of(Map.of("id", 1931, "name", "Pot", "qty", 1))));
		l.add(ev("menu", "kind", "NPC", "opt", "Talk-to", "tgt", "Cook", "npcId", 4626, "name", "Cook", "tile", new int[]{3209, 3215, 0}));
		l.add(ev("dialogue", "kind", "npc", "speaker", "Cook", "text", "What am I to do?"));
		l.add(ev("dialogue_choice", "text", "What's wrong?", "index", 1));
		l.add(ev("dialogue_choice", "text", "Yes.", "index", 1));
		l.add(ev("quest_var", "quest", "Cook's Assistant", "enum", "COOKS_ASSISTANT", "var", "varp", "varId", 29, "from", 0, "to", 1));
		// Spam-clicked egg twice, then a mistaken walk-click on a chicken flagged as a mistake.
		l.add(ev("menu", "kind", "GROUND_ITEM", "opt", "Take", "tgt", "Egg", "itemId", 1944, "name", "Egg", "tile", new int[]{3229, 3299, 0}));
		l.add(ev("menu", "kind", "GROUND_ITEM", "opt", "Take", "tgt", "Egg", "itemId", 1944, "name", "Egg", "tile", new int[]{3229, 3299, 0}));
		l.add(ev("inv", "c", "inv", "add", List.of(Map.of("id", 1944, "name", "Egg", "qty", 1))));
		l.add(ev("menu", "kind", "NPC", "opt", "Attack", "tgt", "Chicken", "npcId", 1173, "name", "Chicken", "tile", new int[]{3230, 3298, 0}));
		l.add(ev("marker", "kind", "MISTAKE", "ref", seq));
		l.add(ev("menu", "kind", "USE_ON_ITEM", "opt", "Use", "tgt", "Pot -> Flour", "useItemId", 1931, "useItemName", "Pot",
				"targetItemId", 1933, "name", "Flour"));
		l.add(ev("menu", "kind", "NPC", "opt", "Talk-to", "tgt", "Cook", "npcId", 4626, "name", "Cook", "tile", new int[]{3209, 3215, 0}));
		l.add(ev("inv", "c", "inv", "rem", List.of(Map.of("id", 1944, "name", "Egg", "qty", 1))));
		l.add(ev("quest_var", "quest", "Cook's Assistant", "enum", "COOKS_ASSISTANT", "var", "varp", "varId", 29, "from", 1, "to", 2));
		l.add(ev("quest_state", "quest", "Cook's Assistant", "from", "IN_PROGRESS", "to", "FINISHED"));
		l.add(ev("session_end", "durationMs", 90_000L));
		return roundTrip(l);
	}

	@Test
	public void segmentsByQuestProgressAndAttachesDialogue() {
		QuestPlan plan = new QuestLabAnalyzer().analyze(cooksAssistant(), "test-session");
		assertEquals("Cook's Assistant", plan.quest);
		assertEquals("COOKS_ASSISTANT", plan.questEnum);
		assertEquals("varp", plan.varType);
		assertEquals(29, plan.varId);
		assertEquals(0, plan.startStage);
		assertEquals(2, plan.endStage);
		assertTrue(plan.completed);

		QuestPlan.Step first = plan.stepFor(0);
		assertNotNull(first);
		assertEquals(Integer.valueOf(1), first.toStage);
		assertEquals(1, first.actions.size());
		QuestPlan.Action talk = first.actions.get(0);
		assertEquals("TALK", talk.type);
		assertEquals(4626, talk.id);
		assertEquals(List.of("What's wrong?", "Yes."), talk.dialogue);
		assertEquals(List.of("What's wrong?", "Yes."), first.dialogue);
	}

	@Test
	public void collapsesSpamClicksAndDropsMistakes() {
		QuestPlan plan = new QuestLabAnalyzer().analyze(cooksAssistant(), "test-session");
		QuestPlan.Step second = plan.stepFor(1);
		assertNotNull(second);
		assertEquals(3, second.actions.size());
		assertEquals("PICKUP", second.actions.get(0).type);
		assertEquals(2, second.actions.get(0).repeats);
		assertEquals("USE_ON_ITEM", second.actions.get(1).type);
		assertEquals(1931, second.actions.get(1).itemId);
		assertEquals(1933, second.actions.get(1).targetItemId);
		assertEquals("TALK", second.actions.get(2).type);
		assertTrue(second.notes.get(0).startsWith("Dropped mistaken click"));
		for (QuestPlan.Action a : second.actions) {
			assertFalse("the mistaken Attack must be gone", "Attack".equals(a.option));
		}
	}

	@Test
	public void itemsToBringExcludeItemsPickedUpOnTheWay() {
		QuestPlan plan = new QuestLabAnalyzer().analyze(cooksAssistant(), "test-session");
		List<Integer> bring = new ArrayList<>();
		for (QuestPlan.ItemCount ic : plan.itemsToBring) {
			bring.add(ic.id);
		}
		assertTrue("pot is used but never picked up", bring.contains(1931));
		assertTrue("flour is used but never picked up", bring.contains(1933));
		assertFalse("the egg was picked up during the run", bring.contains(1944));
	}

	@Test
	public void writesPlanReportAndDraftClass() throws Exception {
		Path dir = Files.createTempDirectory("questlab-test");
		StringBuilder sb = new StringBuilder();
		for (Map<String, Object> e : cooksAssistant()) {
			sb.append(gson.toJson(e)).append('\n');
		}
		sb.append("{\"type\":\"torn"); // a crashed client leaves a half line; it must be ignored
		Files.writeString(dir.resolve(QuestLabPaths.TIMELINE), sb.toString(), StandardCharsets.UTF_8);

		QuestLabAnalyzer.Result r = new QuestLabAnalyzer().analyzeSession(dir);
		assertTrue(Files.exists(r.planFile));
		assertTrue(Files.exists(r.reportFile));
		assertNotNull(r.codeFile);
		assertEquals("CooksAssistantQuest.java", r.codeFile.getFileName().toString());
		String code = Files.readString(r.codeFile, StandardCharsets.UTF_8);
		assertTrue(code.contains("private static final int VARP = 29;"));
		assertTrue(code.contains("engine.talk(4626, COOK_3209_3215_0, \"Talk-to\")"));
		assertTrue(code.contains("return List.of(\"What's wrong?\", \"Yes.\");"));
		String report = Files.readString(r.reportFile, StandardCharsets.UTF_8);
		assertTrue(report.contains("| 0 | 1 |"));

		QuestPlan back = new QuestLabAnalyzer().readPlan(r.planFile);
		assertEquals(plan(back).steps.size(), r.plan.steps.size());
	}

	private static QuestPlan plan(QuestPlan p) {
		return p;
	}
}
