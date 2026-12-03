package net.runelite.client.plugins.microbot.local.bensquestlab;

import java.util.ArrayList;
import java.util.List;

/**
 * Machine-readable quest plan derived from a recording (quest-plan.json).
 * One {@link Step} per quest-progress stage: the actions that moved the quest
 * from {@code fromStage} to {@code toStage}, with the dialogue options picked.
 * Plain fields so Gson can read and write it without adapters.
 */
final class QuestPlan {
	int schema = 1;
	String quest = "";
	String questEnum = "";
	String varType = "none";
	int varId = -1;
	int startStage = -1;
	int endStage = -1;
	boolean completed;
	long durationMs;
	String session = "";
	String recordedWith = "";
	String mode = "";
	List<ItemCount> startInventory = new ArrayList<>();
	List<ItemCount> startEquipment = new ArrayList<>();
	List<ItemCount> itemsUsedUp = new ArrayList<>();
	List<ItemCount> itemsObtained = new ArrayList<>();
	/** Items the plan clicks or uses that it never picked up during the run: bring these. */
	List<ItemCount> itemsToBring = new ArrayList<>();
	List<Step> steps = new ArrayList<>();
	List<String> warnings = new ArrayList<>();

	// OSRS Wiki cross-check (empty when the wiki was not available)
	boolean wikiChecked;
	String wikiPage = "";
	String wikiTranscript = "";
	String wikiQuickGuide = "";
	List<String> wikiRequirements = new ArrayList<>();
	List<String> wikiItems = new ArrayList<>();
	/** Recorded dialogue options that the wiki transcript does not contain (check before shipping). */
	List<String> dialogueNotInTranscript = new ArrayList<>();
	/** Quick-guide chat options the recording never picked (other branches, or skipped dialogue). */
	List<String> guideOptionsNotRecorded = new ArrayList<>();

	Step stepFor(int stage) {
		for (Step s : steps) {
			if (s.fromStage == stage && !s.actions.isEmpty()) {
				return s;
			}
		}
		return null;
	}

	static final class Step {
		int index;
		int fromStage;
		/** Null for the last segment when the quest never moved on. */
		Integer toStage;
		long startMs;
		long endMs;
		List<Action> actions = new ArrayList<>();
		/** Dialogue options picked during this stage, in order (deduplicated). */
		List<String> dialogue = new ArrayList<>();
		List<String> questHelperText = new ArrayList<>();
		List<String> notes = new ArrayList<>();
		List<ItemCount> gained = new ArrayList<>();
		List<ItemCount> lost = new ArrayList<>();
		List<int[]> planes = new ArrayList<>();
	}

	static final class Action {
		/** TALK, NPC, OBJECT, PICKUP, ITEM, USE_ON_OBJECT, USE_ON_NPC, USE_ON_ITEM, USE_ON_GROUND_ITEM, WIDGET, KILL. */
		String type = "";
		String option = "";
		int id = -1;
		/** Alternate ids for the same target (Quest Helper steps list several). */
		int[] ids;
		String name = "";
		int[] tile;
		/** Where the player stood when the click took effect (always a walkable tile). */
		int[] stand;
		int itemId = -1;
		int slot = -1;
		/** GE unit price for offer jobs. */
		int price;
		/** Exact quantity for verified bank transactions; zero means not quantity-scoped. */
		int quantity;
		String itemName = "";
		int targetItemId = -1;
		int widgetId = -1;
		/** WALK only: how close counts as arrived (0 = exact tile). */
		int reach;
		List<String> dialogue = new ArrayList<>();
		boolean important;
		int repeats = 1;
		long t;
		/** What the recording saw right after the click (dialogue, item, xp...). */
		String effect = "";
	}

	static final class ItemCount {
		int id;
		String name = "";
		int qty;

		ItemCount() {
		}

		ItemCount(int id, String name, int qty) {
			this.id = id;
			this.name = name == null ? "" : name;
			this.qty = qty;
		}
	}
}
