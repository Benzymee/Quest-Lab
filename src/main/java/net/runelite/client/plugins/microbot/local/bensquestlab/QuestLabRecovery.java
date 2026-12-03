package net.runelite.client.plugins.microbot.local.bensquestlab;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import net.runelite.client.plugins.microbot.local.bensquestlab.QuestLabWatchdog.Kind;

/**
 * Recovery ladder per blocker kind. Each rung is tried at most once per (step, kind) pair and never repeated while its
 * outcome is uncertain. When the ladder is exhausted the blocker is escalated to the AI with full evidence.
 */
final class QuestLabRecovery {
	private QuestLabRecovery() {
	}

	enum Action {
		/** Turn Quest Helper's autopilot back on after verifying the quest is still selected. */
		REENABLE_AUTOPILOT,
		/** Select the quest in Quest Helper again (a stale objective is dropped and rebuilt). */
		RESELECT_QUEST,
		/** Close popups and stray menus. */
		CLOSE_INTERFACES,
		/** Advance or dismiss a dialogue that is looping. */
		DISMISS_DIALOGUE,
		/** Open the nearest closed door or gate that has an Open action. */
		OPEN_NEAREST_DOOR,
		/** Take the nearest stairs, ladder or cave entrance toward the step's plane. */
		TAKE_STAIRS,
		/** Answer the dialogue from Quest Helper or the wiki transcript; refuses to guess. */
		CHOOSE_DIALOGUE,
		/** Close a bank or shop interface that is holding the screen. */
		CLOSE_BANK_OR_SHOP,
		/** Hardcore danger: eat, use a usable escape, or walk away from the aggressor. */
		RETREAT,
		/** Cancel walking and walk to Quest Helper's step tile through the web walker. */
		WALK_TO_STEP,
		/** Let Quest Helper fetch missing items from bank/shops (turns its obtain-items option on). */
		FETCH_MISSING_ITEMS,
		/** Last resort: restart the Quest Helper plugin and re-select the quest. */
		RESTART_QUEST_HELPER
	}

	static List<Action> ladder(Kind kind) {
		List<Action> l = new ArrayList<>();
		switch (kind) {
			case AUTOPILOT_BLOCKED:
				l.add(Action.CLOSE_INTERFACES);
				l.add(Action.REENABLE_AUTOPILOT);
				l.add(Action.RESELECT_QUEST);
				break;
			case AUTOPILOT_IDLE:
				l.add(Action.REENABLE_AUTOPILOT);
				l.add(Action.RESELECT_QUEST);
				l.add(Action.RESTART_QUEST_HELPER);
				break;
			case DIALOGUE_LOOP:
				l.add(Action.CHOOSE_DIALOGUE);
				l.add(Action.DISMISS_DIALOGUE);
				l.add(Action.CLOSE_INTERFACES);
				l.add(Action.RESELECT_QUEST);
				break;
			case INTERACTION_LOOP:
				l.add(Action.CLOSE_INTERFACES);
				l.add(Action.RESELECT_QUEST);
				l.add(Action.WALK_TO_STEP);
				break;
			case POSITION_OSCILLATION:
				l.add(Action.OPEN_NEAREST_DOOR);
				l.add(Action.WALK_TO_STEP);
				l.add(Action.RESELECT_QUEST);
				break;
			case UNREACHABLE:
				l.add(Action.OPEN_NEAREST_DOOR);
				l.add(Action.TAKE_STAIRS);
				l.add(Action.WALK_TO_STEP);
				l.add(Action.RESELECT_QUEST);
				break;
			case WRONG_FLOOR:
				l.add(Action.TAKE_STAIRS);
				l.add(Action.OPEN_NEAREST_DOOR);
				l.add(Action.WALK_TO_STEP);
				l.add(Action.RESELECT_QUEST);
				break;
			case DANGER:
				l.add(Action.RETREAT);
				l.add(Action.REENABLE_AUTOPILOT);
				break;
			case INTERFACE_LOOP:
				l.add(Action.CLOSE_BANK_OR_SHOP);
				l.add(Action.CLOSE_INTERFACES);
				l.add(Action.RESELECT_QUEST);
				break;
			case MISSING_ITEMS:
				l.add(Action.FETCH_MISSING_ITEMS);
				l.add(Action.REENABLE_AUTOPILOT);
				break;
			case STALE_OBJECTIVE:
				l.add(Action.RESELECT_QUEST);
				l.add(Action.REENABLE_AUTOPILOT);
				l.add(Action.RESTART_QUEST_HELPER);
				break;
			case NO_PROGRESS:
				l.add(Action.CLOSE_BANK_OR_SHOP);
				l.add(Action.CLOSE_INTERFACES);
				l.add(Action.TAKE_STAIRS);
				l.add(Action.OPEN_NEAREST_DOOR);
				l.add(Action.WALK_TO_STEP);
				l.add(Action.RESELECT_QUEST);
				break;
			default:
				break;
		}
		return l;
	}

	/** Outcome of one rung. {@code UNCERTAIN} means the action was dispatched but nothing observable confirmed it. */
	enum Outcome { SUCCESS, WORKING, NO_EFFECT, UNCERTAIN, FAILED }

	/**
	 * Picks the next rung, skipping rungs already tried for this blocker and refusing to continue past an uncertain one
	 * until the live state changes (the caller clears {@code tried} when progress is observed).
	 *
	 * @return the next action, or null when the ladder is exhausted (escalate) or an uncertain outcome is pending
	 */
	static Action next(Kind kind, Map<Action, Outcome> tried) {
		for (Action a : ladder(kind)) {
			Outcome o = tried.get(a);
			if (o == null) {
				return a;
			}
			if (o == Outcome.UNCERTAIN || o == Outcome.WORKING) {
				return null;
			}
		}
		return null;
	}

	static boolean exhausted(Kind kind, Map<Action, Outcome> tried) {
		for (Action a : ladder(kind)) {
			if (!tried.containsKey(a)) {
				return false;
			}
		}
		return true;
	}

	static Map<Action, Outcome> newAttempt() {
		return new EnumMap<>(Action.class);
	}
}
