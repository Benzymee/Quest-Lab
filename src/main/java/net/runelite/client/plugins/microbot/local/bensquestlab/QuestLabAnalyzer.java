package net.runelite.client.plugins.microbot.local.bensquestlab;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.reflect.TypeToken;
import java.io.BufferedReader;
import java.io.IOException;
import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

/**
 * Turns a recorded timeline.jsonl into a {@link QuestPlan}, a readable report.md and a
 * draft StandaloneQuest class. Pure Java (no client calls) so it runs off-thread and in tests.
 *
 * <p>Segmentation: a new step starts every time the target quest's progress value changes.
 * Clicks become actions; dialogue choices attach to the last talk; a MISTAKE marker drops
 * the last click; repeated identical clicks with no effect in between collapse into one.
 */
final class QuestLabAnalyzer {
	private static final Type MAP_TYPE = new TypeToken<Map<String, Object>>() {
	}.getType();
	private static final Set<String> EFFECT_TYPES = Set.of("dialogue", "inv", "quest_var", "anim", "xp", "iface",
			"chat", "move", "kill");

	private final Gson gson;

	QuestLabAnalyzer() {
		this(QuestLabGson.configure(new GsonBuilder().setPrettyPrinting().disableHtmlEscaping()).create());
	}

	QuestLabAnalyzer(Gson gson) {
		this.gson = gson;
	}

	static final class Result {
		final QuestPlan plan;
		final Path planFile;
		final Path reportFile;
		final Path codeFile;
		final String summary;

		Result(QuestPlan plan, Path planFile, Path reportFile, Path codeFile, String summary) {
			this.plan = plan;
			this.planFile = planFile;
			this.reportFile = reportFile;
			this.codeFile = codeFile;
			this.summary = summary;
		}
	}

	/** Analyses a session folder and writes quest-plan.json, report.md and the draft class next to it. */
	Result analyzeSession(Path sessionDir) throws IOException {
		return analyzeSession(sessionDir, null);
	}

	/** As {@link #analyzeSession(Path)}, cross-checking against the wiki info that {@code wiki} returns for the quest. */
	Result analyzeSession(Path sessionDir, Function<String, QuestWikiInfo> wiki) throws IOException {
		List<Map<String, Object>> events = read(sessionDir.resolve(QuestLabPaths.TIMELINE));
		QuestPlan plan = analyze(events, sessionDir.getFileName().toString());
		if (wiki != null && !plan.quest.isEmpty()) {
			QuestWikiInfo info = null;
			try {
				info = wiki.apply(plan.quest);
			} catch (RuntimeException ignored) {
			}
			crossCheck(plan, info);
		}
		Path planFile = sessionDir.resolve(QuestLabPaths.PLAN);
		Files.writeString(planFile, gson.toJson(plan), StandardCharsets.UTF_8);
		Path reportFile = sessionDir.resolve(QuestLabPaths.REPORT);
		Files.writeString(reportFile, report(plan), StandardCharsets.UTF_8);
		Path codeFile = null;
		if (!plan.steps.isEmpty() && !plan.quest.isEmpty()) {
			QuestCodeGenerator.Generated code = QuestCodeGenerator.generate(plan);
			codeFile = sessionDir.resolve(code.fileName);
			Files.writeString(codeFile, code.source, StandardCharsets.UTF_8);
		}
		return new Result(plan, planFile, reportFile, codeFile, summary(plan));
	}

	List<Map<String, Object>> read(Path timeline) throws IOException {
		List<Map<String, Object>> out = new ArrayList<>();
		if (!Files.exists(timeline)) {
			return out;
		}
		try (BufferedReader r = Files.newBufferedReader(timeline, StandardCharsets.UTF_8)) {
			String line;
			while ((line = r.readLine()) != null) {
				line = line.trim();
				if (line.isEmpty()) {
					continue;
				}
				try {
					Map<String, Object> m = gson.fromJson(line, MAP_TYPE);
					if (m != null) {
						out.add(m);
					}
				} catch (RuntimeException ignored) {
					// A torn last line (client crash) must not lose the rest.
				}
			}
		}
		return out;
	}

	QuestPlan readPlan(Path planFile) throws IOException {
		return gson.fromJson(Files.readString(planFile, StandardCharsets.UTF_8), QuestPlan.class);
	}

	// ── analysis ────────────────────────────────────────────────────────────

	QuestPlan analyze(List<Map<String, Object>> events, String sessionName) {
		QuestPlan plan = new QuestPlan();
		plan.session = sessionName == null ? "" : sessionName;
		Map<String, Object> start = first(events, "session_start");
		String quest = start == null ? "" : str(start.get("quest"));
		if (start != null) {
			plan.recordedWith = str(start.get("plugin"));
			plan.mode = str(start.get("mode"));
			plan.startInventory = items(start.get("inventory"));
			plan.startEquipment = items(start.get("equipment"));
		}
		if (quest.isEmpty()) {
			quest = mostChangedQuest(events);
		}
		plan.quest = quest;
		Map<String, Object> firstVar = null;
		for (Map<String, Object> e : events) {
			if ("quest_var".equals(e.get("type")) && quest.equals(str(e.get("quest")))) {
				firstVar = e;
				break;
			}
		}
		if (firstVar != null) {
			plan.questEnum = str(firstVar.get("enum"));
			plan.varType = str(firstVar.get("var"));
			plan.varId = num(firstVar.get("varId"), -1);
		} else if (start != null) {
			plan.questEnum = str(start.get("questEnum"));
			plan.varType = start.containsKey("var") ? str(start.get("var")) : "none";
			plan.varId = num(start.get("varId"), -1);
		}
		int stage = start != null && quest.equals(str(start.get("quest"))) ? num(start.get("stage"), -1) : -1;
		if (stage < 0 && firstVar != null) {
			stage = num(firstVar.get("from"), 0);
		}
		plan.startStage = stage;

		QuestPlan.Step step = newStep(plan, stage, start == null ? 0 : lng(start.get("t")));
		QuestPlan.Action pendingStand = null;
		int pendingTick = -1;
		QuestPlan.Action lastAction = null;
		QuestPlan.Action lastTalk = null;
		boolean effectSinceLastAction = true;
		Map<Integer, QuestPlan.ItemCount> usedUp = new LinkedHashMap<>();
		Map<Integer, QuestPlan.ItemCount> obtained = new LinkedHashMap<>();
		Map<Integer, Integer> menuSeqToIndex = new HashMap<>();

		for (Map<String, Object> e : events) {
			String type = str(e.get("type"));
			int tick = num(e.get("tick"), -1);
			int[] p = tile(e.get("p"));

			if (pendingStand != null && p != null && tick > pendingTick && EFFECT_TYPES.contains(type)) {
				pendingStand.stand = p;
				if (pendingStand.effect.isEmpty() && !"move".equals(type)) {
					pendingStand.effect = QuestLabRecorder.summarize(e);
				}
				pendingStand = null;
			}
			if (!"menu".equals(type) && !"marker".equals(type) && !"hb".equals(type) && !"qh_step".equals(type)
					&& !"move".equals(type) && !"region".equals(type) && !"hint".equals(type)) {
				effectSinceLastAction = true;
			}

			switch (type) {
				case "quest_var": {
					if (!quest.equals(str(e.get("quest")))) {
						break;
					}
					int to = num(e.get("to"), stage);
					step.toStage = to;
					step.endMs = lng(e.get("t"));
					stage = to;
					step = newStep(plan, stage, lng(e.get("t")));
					lastAction = null;
					lastTalk = null;
					effectSinceLastAction = true;
					break;
				}
				case "quest_state":
					if (quest.equals(str(e.get("quest"))) && "FINISHED".equals(str(e.get("to")))) {
						plan.completed = true;
					}
					break;
				case "menu": {
					QuestPlan.Action action = toAction(e);
					if (action == null) {
						break;
					}
					if (lastAction != null && !effectSinceLastAction && sameTarget(lastAction, action)) {
						lastAction.repeats++;
						menuSeqToIndex.put(num(e.get("seq"), -1), step.actions.size() - 1);
						break;
					}
					step.actions.add(action);
					menuSeqToIndex.put(num(e.get("seq"), -1), step.actions.size() - 1);
					lastAction = action;
					if ("TALK".equals(action.type)) {
						lastTalk = action;
					}
					pendingStand = action;
					pendingTick = tick;
					if (action.stand == null) {
						action.stand = p;
					}
					effectSinceLastAction = false;
					break;
				}
				case "dialogue_choice": {
					String text = str(e.get("text"));
					if (text.isEmpty()) {
						break;
					}
					QuestPlan.Action into = lastTalk != null ? lastTalk : lastAction;
					if (into != null) {
						into.dialogue.add(text);
					}
					if (!step.dialogue.contains(text)) {
						step.dialogue.add(text);
					}
					break;
				}
				case "inv": {
					for (QuestPlan.ItemCount ic : items(e.get("add"))) {
						step.gained.add(ic);
						merge(obtained, ic);
					}
					for (QuestPlan.ItemCount ic : items(e.get("rem"))) {
						step.lost.add(ic);
						if ("inv".equals(str(e.get("c")))) {
							merge(usedUp, ic);
						}
					}
					break;
				}
				case "qh_step": {
					String text = str(e.get("text"));
					if (!text.isEmpty() && !step.questHelperText.contains(text)) {
						step.questHelperText.add(text);
					}
					break;
				}
				case "marker": {
					String kind = str(e.get("kind"));
					String note = str(e.get("note"));
					if ("MISTAKE".equals(kind)) {
						Integer idx = menuSeqToIndex.get(num(e.get("ref"), -2));
						if (idx != null && idx < step.actions.size()) {
							QuestPlan.Action dropped = step.actions.remove((int) idx);
							step.notes.add("Dropped mistaken click: " + describe(dropped) + (note.isEmpty() ? "" : " (" + note + ")"));
							if (dropped == lastAction) {
								lastAction = step.actions.isEmpty() ? null : step.actions.get(step.actions.size() - 1);
							}
							if (dropped == lastTalk) {
								lastTalk = null;
							}
							if (dropped == pendingStand) {
								pendingStand = null;
							}
							menuSeqToIndex.clear();
						} else if (!step.actions.isEmpty()) {
							QuestPlan.Action dropped = step.actions.remove(step.actions.size() - 1);
							step.notes.add("Dropped mistaken click: " + describe(dropped));
							lastAction = step.actions.isEmpty() ? null : step.actions.get(step.actions.size() - 1);
							menuSeqToIndex.clear();
						}
					} else if ("IMPORTANT".equals(kind)) {
						if (lastAction != null) {
							lastAction.important = true;
						}
						step.notes.add("IMPORTANT" + (note.isEmpty() ? "" : ": " + note));
					} else if (!"PAUSE".equals(kind) && !"RESUME".equals(kind)) {
						step.notes.add(kind + (note.isEmpty() ? "" : ": " + note));
					}
					break;
				}
				case "move":
					if (Boolean.TRUE.equals(e.get("plane")) && p != null) {
						step.planes.add(p);
					}
					break;
				case "kill":
					step.notes.add("Killed " + str(e.get("npc")) + " (npc " + num(e.get("npcId"), -1) + ")");
					break;
				case "session_end":
					step.endMs = lng(e.get("t"));
					plan.durationMs = lng(e.get("durationMs"));
					break;
				default:
					break;
			}
		}
		plan.endStage = stage;
		plan.steps.removeIf(s -> s.actions.isEmpty() && s.dialogue.isEmpty() && s.toStage == null && s.notes.isEmpty());
		for (int i = 0; i < plan.steps.size(); i++) {
			plan.steps.get(i).index = i + 1;
		}
		plan.itemsUsedUp = new ArrayList<>(usedUp.values());
		plan.itemsObtained = new ArrayList<>(obtained.values());
		plan.itemsToBring = itemsToBring(plan);
		addWarnings(plan);
		return plan;
	}

	private static QuestPlan.Step newStep(QuestPlan plan, int stage, long t) {
		QuestPlan.Step s = new QuestPlan.Step();
		s.fromStage = stage;
		s.startMs = t;
		plan.steps.add(s);
		return s;
	}

	/** Menu event -> plan action; null for clicks that never move a quest (walk, examine, players, misc widgets). */
	static QuestPlan.Action toAction(Map<String, Object> e) {
		String kind = str(e.get("kind"));
		String option = str(e.get("opt"));
		if (option.equalsIgnoreCase("Examine") || option.equalsIgnoreCase("Cancel") || option.equalsIgnoreCase("Walk here")) {
			return null;
		}
		QuestPlan.Action a = new QuestPlan.Action();
		a.option = option;
		a.t = lng(e.get("t"));
		a.tile = tile(e.get("tile"));
		switch (kind) {
			case "NPC":
				a.type = option.equalsIgnoreCase("Talk-to") ? "TALK" : "NPC";
				a.id = num(e.get("npcId"), -1);
				a.name = str(e.get("name"));
				if (a.id < 0) {
					return null;
				}
				break;
			case "OBJECT":
				a.type = "OBJECT";
				a.id = num(e.get("objId"), num(e.get("id"), -1));
				a.name = str(e.get("name"));
				break;
			case "GROUND_ITEM":
				a.type = "PICKUP";
				a.itemId = num(e.get("itemId"), num(e.get("id"), -1));
				a.itemName = str(e.get("name"));
				break;
			case "ITEM":
				if (option.equalsIgnoreCase("Use")) {
					// Selecting an item is half of a use-on click; the USE_ON_* event carries both items.
					return null;
				}
				a.type = "ITEM";
				a.itemId = num(e.get("itemId"), -1);
				a.itemName = str(e.get("name"));
				if (a.itemId <= 0) {
					return null;
				}
				break;
			case "USE_ON_OBJECT":
				a.type = "USE_ON_OBJECT";
				a.id = num(e.get("objId"), num(e.get("id"), -1));
				a.name = str(e.get("name"));
				a.itemId = num(e.get("useItemId"), -1);
				a.itemName = str(e.get("useItemName"));
				break;
			case "USE_ON_NPC":
				a.type = "USE_ON_NPC";
				a.id = num(e.get("npcId"), -1);
				a.name = str(e.get("name"));
				a.itemId = num(e.get("useItemId"), -1);
				a.itemName = str(e.get("useItemName"));
				break;
			case "USE_ON_ITEM":
				a.type = "USE_ON_ITEM";
				a.itemId = num(e.get("useItemId"), -1);
				a.itemName = str(e.get("useItemName"));
				a.targetItemId = num(e.get("targetItemId"), -1);
				a.name = str(e.get("name"));
				break;
			case "USE_ON_GROUND_ITEM":
				a.type = "USE_ON_GROUND_ITEM";
				a.itemId = num(e.get("useItemId"), -1);
				a.itemName = str(e.get("useItemName"));
				a.targetItemId = num(e.get("itemId"), -1);
				a.name = str(e.get("name"));
				break;
			case "WIDGET":
				a.type = "WIDGET";
				a.widgetId = num(e.get("widget"), num(e.get("p1"), -1));
				a.name = str(e.get("tgt"));
				if (a.widgetId <= 0 || isUiNoise(a.widgetId)) {
					return null;
				}
				break;
			default:
				return null;
		}
		return a;
	}

	/** Side-panel tabs, minimap orbs, settings, logout: clicks that are never quest steps. */
	private static boolean isUiNoise(int widgetId) {
		int group = widgetId >>> 16;
		return group == 160 || group == 161 || group == 164 || group == 165 || group == 548 || group == 116
				|| group == 182 || group == 320 || group == 541 || group == 218 || group == 387 || group == 629
				|| group == 7 || group == 109 || group == 429 || group == 162;
	}

	private static boolean sameTarget(QuestPlan.Action a, QuestPlan.Action b) {
		return a.type.equals(b.type) && a.id == b.id && a.itemId == b.itemId && a.option.equalsIgnoreCase(b.option)
				&& a.targetItemId == b.targetItemId && a.widgetId == b.widgetId;
	}

	private static List<QuestPlan.ItemCount> itemsToBring(QuestPlan plan) {
		Map<Integer, QuestPlan.ItemCount> needed = new LinkedHashMap<>();
		Map<Integer, Boolean> gainedBefore = new HashMap<>();
		for (QuestPlan.Step s : plan.steps) {
			for (QuestPlan.Action a : s.actions) {
				if (a.itemId > 0 && !"PICKUP".equals(a.type) && !gainedBefore.containsKey(a.itemId)) {
					needed.putIfAbsent(a.itemId, new QuestPlan.ItemCount(a.itemId, a.itemName, 1));
				}
				if (a.targetItemId > 0 && "USE_ON_ITEM".equals(a.type) && !gainedBefore.containsKey(a.targetItemId)) {
					needed.putIfAbsent(a.targetItemId, new QuestPlan.ItemCount(a.targetItemId, a.name, 1));
				}
			}
			for (QuestPlan.ItemCount g : s.gained) {
				gainedBefore.put(g.id, true);
			}
		}
		// Quantities: use what the run actually consumed when it is larger.
		for (QuestPlan.ItemCount used : plan.itemsUsedUp) {
			QuestPlan.ItemCount n = needed.get(used.id);
			if (n != null && used.qty > n.qty) {
				n.qty = used.qty;
			}
		}
		return new ArrayList<>(needed.values());
	}

	private static void addWarnings(QuestPlan plan) {
		if (plan.quest.isEmpty()) {
			plan.warnings.add("No quest progress change was recorded, so the quest is unknown. Set the Quest option, or record from the quest start.");
		}
		if ("none".equals(plan.varType) || plan.varId < 0) {
			plan.warnings.add("Quest Helper has no progress varbit/varp for this quest; replay cannot resume by stage.");
		}
		for (QuestPlan.Step s : plan.steps) {
			if (s.actions.isEmpty() && s.toStage != null) {
				plan.warnings.add("Stage " + s.fromStage + " → " + s.toStage + " advanced without a recorded click "
						+ "(cutscene, keyboard-only dialogue or timer); replay will wait/continue dialogue there.");
			}
			for (QuestPlan.Action a : s.actions) {
				if (a.tile == null && a.stand == null && !"ITEM".equals(a.type) && !"USE_ON_ITEM".equals(a.type)
						&& !"WIDGET".equals(a.type)) {
					plan.warnings.add("Step " + s.index + ": " + describe(a) + " has no tile; replay searches nearby only.");
				}
			}
		}
		if (!plan.completed) {
			plan.warnings.add("The quest was not completed in this recording (ended at stage " + plan.endStage
					+ "). Record the rest in another session; replay merges sessions.");
		}
	}

	/** Quest dialogue accuracy rule: compare what was picked with the wiki transcript and quick guide. */
	static void crossCheck(QuestPlan plan, QuestWikiInfo info) {
		if (info == null) {
			plan.warnings.add("No OSRS Wiki data cached for this quest; dialogue was not checked against the transcript.");
			return;
		}
		plan.wikiChecked = true;
		plan.wikiPage = info.hasPage ? QuestWikiInfo.url(info.page) : "";
		plan.wikiQuickGuide = info.hasQuickGuide ? QuestWikiInfo.url(info.quickGuidePage) : "";
		plan.wikiTranscript = info.hasTranscript ? QuestWikiInfo.url(info.transcriptPage) : "";
		plan.wikiRequirements = new ArrayList<>(info.requirements);
		plan.wikiItems = new ArrayList<>(info.items);
		Set<String> transcript = new java.util.HashSet<>();
		for (String o : info.transcriptOptions) {
			transcript.add(QuestVarIndex.norm(o));
		}
		for (String o : info.chatOptions) {
			transcript.add(QuestVarIndex.norm(o));
		}
		Set<String> recorded = new java.util.LinkedHashSet<>();
		for (QuestPlan.Step s : plan.steps) {
			for (String d : s.dialogue) {
				String key = QuestVarIndex.norm(d);
				recorded.add(key);
				if (info.hasTranscript && !transcript.contains(key) && !plan.dialogueNotInTranscript.contains(d)) {
					plan.dialogueNotInTranscript.add(d);
				}
			}
		}
		for (String o : info.chatOptions) {
			if (!recorded.contains(QuestVarIndex.norm(o))) {
				plan.guideOptionsNotRecorded.add(o);
			}
		}
		if (!info.hasTranscript) {
			plan.warnings.add("The wiki has no transcript for this quest; dialogue could not be verified.");
		} else if (!plan.dialogueNotInTranscript.isEmpty()) {
			plan.warnings.add(plan.dialogueNotInTranscript.size() + " recorded dialogue option(s) are not in the wiki transcript: "
					+ plan.dialogueNotInTranscript + " (account-specific branch, a wiki gap, or a mis-click).");
		}
	}

	private static String mostChangedQuest(List<Map<String, Object>> events) {
		Map<String, Integer> counts = new LinkedHashMap<>();
		for (Map<String, Object> e : events) {
			if ("quest_var".equals(e.get("type"))) {
				counts.merge(str(e.get("quest")), 1, Integer::sum);
			}
		}
		String best = "";
		int max = 0;
		for (Map.Entry<String, Integer> c : counts.entrySet()) {
			if (c.getValue() > max) {
				max = c.getValue();
				best = c.getKey();
			}
		}
		return best;
	}

	// ── report ──────────────────────────────────────────────────────────────

	String report(QuestPlan plan) {
		StringBuilder sb = new StringBuilder();
		sb.append("# Quest Lab report: ").append(plan.quest.isEmpty() ? "(unknown quest)" : plan.quest).append("\n\n");
		sb.append("- Session: `").append(plan.session).append("`\n");
		sb.append("- Recorded with: ").append(plan.recordedWith).append(plan.mode.isEmpty() ? "" : " (" + plan.mode + ")").append('\n');
		sb.append("- Progress variable: ").append(plan.varType).append(' ').append(plan.varId).append('\n');
		sb.append("- Stages: ").append(plan.startStage).append(" → ").append(plan.endStage)
				.append(plan.completed ? " (quest completed)" : " (not completed)").append('\n');
		sb.append("- Duration: ").append(formatDuration(plan.durationMs)).append('\n');
		sb.append("- Steps: ").append(plan.steps.size()).append(", actions: ").append(actionCount(plan)).append("\n\n");

		if (!plan.warnings.isEmpty()) {
			sb.append("## Warnings\n\n");
			for (String w : plan.warnings) {
				sb.append("- ").append(w).append('\n');
			}
			sb.append('\n');
		}
		if (plan.wikiChecked) {
			sb.append("## OSRS Wiki cross-check\n\n");
			if (!plan.wikiPage.isEmpty()) {
				sb.append("- Quest page: ").append(plan.wikiPage).append('\n');
			}
			if (!plan.wikiQuickGuide.isEmpty()) {
				sb.append("- Quick guide: ").append(plan.wikiQuickGuide).append('\n');
			}
			if (!plan.wikiTranscript.isEmpty()) {
				sb.append("- Transcript: ").append(plan.wikiTranscript).append('\n');
			}
			sb.append("- Recorded options missing from the transcript: ")
					.append(plan.dialogueNotInTranscript.isEmpty() ? "none ✔" : String.join(" / ", plan.dialogueNotInTranscript)).append('\n');
			sb.append("- Quick-guide options never picked: ")
					.append(plan.guideOptionsNotRecorded.isEmpty() ? "none" : String.join(" / ", plan.guideOptionsNotRecorded)).append('\n');
			if (!plan.wikiRequirements.isEmpty()) {
				sb.append("- Wiki requirements: ").append(String.join("; ", plan.wikiRequirements)).append('\n');
			}
			if (!plan.wikiItems.isEmpty()) {
				sb.append("- Wiki items: ").append(String.join("; ", plan.wikiItems)).append('\n');
			}
			sb.append("\n_Wiki content: ").append(QuestWikiInfo.SOURCE).append("._\n\n");
		}
		sb.append("## Items\n\n");
		sb.append("- Bring: ").append(itemsText(plan.itemsToBring)).append('\n');
		sb.append("- Used up: ").append(itemsText(plan.itemsUsedUp)).append('\n');
		sb.append("- Obtained: ").append(itemsText(plan.itemsObtained)).append('\n');
		sb.append("- Starting inventory: ").append(itemsText(plan.startInventory)).append("\n\n");

		sb.append("## Stage map (for QuestJournal / minJournalStage)\n\n");
		sb.append("| Stage | Next | What happens |\n|---|---|---|\n");
		for (QuestPlan.Step s : plan.steps) {
			sb.append("| ").append(s.fromStage).append(" | ").append(s.toStage == null ? "-" : s.toStage).append(" | ")
					.append(stepLabel(s).replace("|", "/")).append(" |\n");
		}
		sb.append('\n');

		SimpleDateFormat time = new SimpleDateFormat("HH:mm:ss", Locale.ROOT);
		for (QuestPlan.Step s : plan.steps) {
			sb.append("## Step ").append(s.index).append(": stage ").append(s.fromStage).append(" → ")
					.append(s.toStage == null ? "(end)" : s.toStage);
			if (s.startMs > 0) {
				sb.append("  _").append(time.format(new Date(s.startMs))).append('_');
			}
			sb.append("\n\n");
			if (!s.questHelperText.isEmpty()) {
				sb.append("Quest Helper: ").append(String.join(" / ", s.questHelperText)).append("\n\n");
			}
			int n = 1;
			for (QuestPlan.Action a : s.actions) {
				sb.append(n++).append(". ").append(a.important ? "**" : "").append(describe(a)).append(a.important ? "**" : "");
				if (a.repeats > 1) {
					sb.append(" (clicked ").append(a.repeats).append("x)");
				}
				if (a.stand != null) {
					sb.append(" — stood at ").append(tileText(a.stand));
				}
				sb.append('\n');
				if (!a.dialogue.isEmpty()) {
					sb.append("   - Dialogue: ");
					for (int i = 0; i < a.dialogue.size(); i++) {
						if (i > 0) {
							sb.append(" → ");
						}
						sb.append('“').append(a.dialogue.get(i)).append('”');
					}
					sb.append('\n');
				}
				if (!a.effect.isEmpty()) {
					sb.append("   - Then: ").append(a.effect).append('\n');
				}
			}
			if (s.actions.isEmpty()) {
				sb.append("_No clicks recorded in this stage._\n");
			}
			if (!s.gained.isEmpty() || !s.lost.isEmpty()) {
				sb.append("\nItems: +").append(itemsText(s.gained)).append("  −").append(itemsText(s.lost)).append('\n');
			}
			if (!s.planes.isEmpty()) {
				sb.append("Floor changes at: ");
				for (int[] p : s.planes) {
					sb.append(tileText(p)).append(' ');
				}
				sb.append('\n');
			}
			for (String note : s.notes) {
				sb.append("> ").append(note).append('\n');
			}
			sb.append('\n');
		}
		if (!plan.wikiChecked) {
			sb.append("---\nWiki (check dialogue before shipping a hand-written quest): ")
					.append(QuestWikiInfo.url("Transcript:" + plan.quest)).append('\n');
		}
		return sb.toString();
	}

	static String summary(QuestPlan plan) {
		return (plan.quest.isEmpty() ? "Unknown quest" : plan.quest) + ": " + plan.steps.size() + " steps, "
				+ actionCount(plan) + " actions, stages " + plan.startStage + "→" + plan.endStage
				+ (plan.completed ? " (completed)" : "") + (plan.warnings.isEmpty() ? "" : ", " + plan.warnings.size() + " warnings");
	}

	static String stepLabel(QuestPlan.Step s) {
		if (!s.actions.isEmpty()) {
			List<String> parts = new ArrayList<>();
			for (QuestPlan.Action a : s.actions) {
				parts.add(describe(a));
				if (parts.size() == 3) {
					break;
				}
			}
			return String.join("; ", parts) + (s.actions.size() > 3 ? "; …" : "");
		}
		if (!s.questHelperText.isEmpty()) {
			return s.questHelperText.get(0);
		}
		return "(no clicks)";
	}

	static String describe(QuestPlan.Action a) {
		switch (a.type) {
			case "TALK":
				return "Talk to " + a.name + " (npc " + a.id + ")" + at(a.tile);
			case "NPC":
				return a.option + " " + a.name + " (npc " + a.id + ")" + at(a.tile);
			case "OBJECT":
				return a.option + " " + a.name + " (object " + a.id + ")" + at(a.tile);
			case "PICKUP":
				return "Pick up " + a.itemName + " (item " + a.itemId + ")" + at(a.tile);
			case "ITEM":
				return a.option + " " + a.itemName + " (item " + a.itemId + ")";
			case "USE_ON_OBJECT":
				return "Use " + a.itemName + " on " + a.name + " (object " + a.id + ")" + at(a.tile);
			case "USE_ON_NPC":
				return "Use " + a.itemName + " on " + a.name + " (npc " + a.id + ")";
			case "USE_ON_ITEM":
				return "Use " + a.itemName + " on " + a.name + " (item " + a.targetItemId + ")";
			case "USE_ON_GROUND_ITEM":
				return "Use " + a.itemName + " on ground " + a.name;
			case "WIDGET":
				return "Click interface " + (a.widgetId >>> 16) + ":" + (a.widgetId & 0xFFFF)
						+ (a.name.isEmpty() ? "" : " (" + a.name + ")") + (a.option.isEmpty() ? "" : " [" + a.option + "]");
			default:
				return a.type + " " + a.name;
		}
	}

	private static String at(int[] tile) {
		return tile == null ? "" : " at " + tileText(tile);
	}

	static String tileText(int[] t) {
		return t == null || t.length < 3 ? "?" : t[0] + "," + t[1] + "," + t[2];
	}

	private static int actionCount(QuestPlan plan) {
		int n = 0;
		for (QuestPlan.Step s : plan.steps) {
			n += s.actions.size();
		}
		return n;
	}

	private static String itemsText(List<QuestPlan.ItemCount> items) {
		if (items == null || items.isEmpty()) {
			return "none";
		}
		List<String> out = new ArrayList<>();
		for (QuestPlan.ItemCount ic : items) {
			out.add(ic.name + " x" + ic.qty);
		}
		return String.join(", ", out);
	}

	private static String formatDuration(long ms) {
		long s = Math.max(0, ms / 1000);
		return String.format(Locale.ROOT, "%d:%02d:%02d", s / 3600, (s / 60) % 60, s % 60);
	}

	// ── json helpers ────────────────────────────────────────────────────────

	private static Map<String, Object> first(List<Map<String, Object>> events, String type) {
		for (Map<String, Object> e : events) {
			if (type.equals(e.get("type"))) {
				return e;
			}
		}
		return null;
	}

	private static void merge(Map<Integer, QuestPlan.ItemCount> into, QuestPlan.ItemCount ic) {
		QuestPlan.ItemCount have = into.get(ic.id);
		if (have == null) {
			into.put(ic.id, new QuestPlan.ItemCount(ic.id, ic.name, ic.qty));
		} else {
			have.qty += ic.qty;
		}
	}

	static List<QuestPlan.ItemCount> items(Object list) {
		List<QuestPlan.ItemCount> out = new ArrayList<>();
		if (!(list instanceof List)) {
			return out;
		}
		for (Object o : (List<?>) list) {
			if (o instanceof Map) {
				Map<?, ?> m = (Map<?, ?>) o;
				out.add(new QuestPlan.ItemCount(num(m.get("id"), -1), str(m.get("name")), num(m.get("qty"), 1)));
			}
		}
		return out;
	}

	static int[] tile(Object o) {
		if (o instanceof int[]) {
			return (int[]) o;
		}
		if (o instanceof List) {
			List<?> l = (List<?>) o;
			if (l.size() >= 3) {
				return new int[]{num(l.get(0), 0), num(l.get(1), 0), num(l.get(2), 0)};
			}
		}
		return null;
	}

	static int num(Object o, int fallback) {
		if (o instanceof Number) {
			return ((Number) o).intValue();
		}
		if (o instanceof String) {
			try {
				return Integer.parseInt((String) o);
			} catch (NumberFormatException ignored) {
			}
		}
		return fallback;
	}

	static long lng(Object o) {
		return o instanceof Number ? ((Number) o).longValue() : 0L;
	}

	static String str(Object o) {
		return o == null ? "" : String.valueOf(o);
	}
}
