package net.runelite.client.plugins.microbot.local.bensquestlab;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Navigation reasoning for the recovery layer: which nearby object actually changes floor or opens the way, and which
 * route attempt has already been proven impossible. Pure logic; the host supplies the observed objects and performs the
 * chosen interaction. A target on another plane needs a transition, not a walk, and a transition that already failed for
 * this step is never tried again.
 */
final class QuestLabNav {
	private QuestLabNav() {
	}

	enum Kind {
		DOOR, GATE, STAIRS_UP, STAIRS_DOWN, LADDER_UP, LADDER_DOWN, CAVE_ENTRANCE, CAVE_EXIT, PORTAL, SHORTCUT, CURTAIN, OTHER;

		boolean opensWay() {
			return this == DOOR || this == GATE || this == CURTAIN || this == SHORTCUT;
		}

		int planeDelta() {
			switch (this) {
				case STAIRS_UP:
				case LADDER_UP:
					return 1;
				case STAIRS_DOWN:
				case LADDER_DOWN:
				case CAVE_ENTRANCE:
					return -1;
				case CAVE_EXIT:
					return 1;
				default:
					return 0;
			}
		}

		boolean changesPlane() {
			return this == STAIRS_UP || this == STAIRS_DOWN || this == LADDER_UP || this == LADDER_DOWN
					|| this == CAVE_ENTRANCE || this == CAVE_EXIT || this == PORTAL;
		}
	}

	static final class Nearby {
		int id;
		String name = "";
		int[] tile;
		int distance = 99;
		List<String> actions = new ArrayList<>();
		Kind kind = Kind.OTHER;
		String option = "";
	}

	/** Everything the supervisor/route needs to explain a navigation failure. */
	static final class Snapshot {
		int[] player;
		int[] target;
		int planeDelta;
		String note = "";
		List<Nearby> candidates = new ArrayList<>();
		List<String> failed = new ArrayList<>();
		Nearby chosen;
	}

	static Kind classify(String name, List<String> actions) {
		String n = name == null ? "" : name.toLowerCase(Locale.ROOT);
		String a = actions == null ? "" : String.join(" ", actions).toLowerCase(Locale.ROOT);
		boolean up = a.contains("climb-up") || a.contains("climb up") || n.contains("up") || a.contains("up");
		boolean down = a.contains("climb-down") || a.contains("climb down") || n.contains("down") || a.contains("down");
		if (n.contains("stair")) {
			return down && !up ? Kind.STAIRS_DOWN : up && !down ? Kind.STAIRS_UP : Kind.STAIRS_UP;
		}
		if (n.contains("ladder") || n.contains("staircase")) {
			return down && !up ? Kind.LADDER_DOWN : Kind.LADDER_UP;
		}
		if (n.contains("cave") || n.contains("tunnel") || n.contains("hole") || n.contains("burrow") || n.contains("crevice")) {
			return a.contains("climb-up") || a.contains("exit") ? Kind.CAVE_EXIT : Kind.CAVE_ENTRANCE;
		}
		if (n.contains("portal")) return Kind.PORTAL;
		if (n.contains("gate")) return Kind.GATE;
		if (n.contains("door") || n.contains("gateway") || n.contains("archway")) return Kind.DOOR;
		if (n.contains("curtain") || n.contains("vine") || n.contains("web")) return Kind.CURTAIN;
		if (n.contains("shortcut") || n.contains("stepping") || n.contains("jump") || n.contains("squeeze")) return Kind.SHORTCUT;
		return Kind.OTHER;
	}

	/** The menu option that performs the transition, taken from the object's own actions. */
	static String optionFor(Kind kind, List<String> actions) {
		if (actions != null) {
			for (String want : new String[]{"climb-up", "climb-down", "open", "enter", "exit", "use", "walk-through", "pass"}) {
				for (String action : actions) {
					if (action != null && action.trim().equalsIgnoreCase(want)) {
						return action.trim();
					}
				}
			}
			for (String action : actions) {
				if (action != null && !action.trim().isEmpty() && !action.equalsIgnoreCase("examine")
						&& !action.toLowerCase(Locale.ROOT).contains("attack")) {
					return action.trim();
				}
			}
		}
		return kind.changesPlane() ? (kind.name().endsWith("DOWN") || kind == Kind.CAVE_ENTRANCE ? "Climb-down" : "Climb-up") : "Open";
	}

	/**
	 * The best object to interact with: a plane-changing transition toward the target plane when the target is on another
	 * plane, otherwise the nearest door/gate/curtain. Objects whose id is in {@code blacklist} are ignored.
	 */
	static Nearby best(List<Nearby> objects, int currentPlane, int targetPlane, Set<Integer> blacklist) {
		if (objects == null || objects.isEmpty()) {
			return null;
		}
		Set<Integer> skip = blacklist == null ? new HashSet<>() : blacklist;
		boolean otherPlane = targetPlane != currentPlane;
		List<Nearby> pool = new ArrayList<>();
		for (Nearby o : objects) {
			if (o == null || skip.contains(o.id) || o.tile == null || o.tile.length < 3) {
				continue;
			}
			if (o.kind == Kind.OTHER) {
				continue;
			}
			if (otherPlane) {
				if (!o.kind.changesPlane()) {
					continue;
				}
				// Stairs "up" from plane 0 lead to 1; require the direction to reduce the plane gap.
				int delta = targetPlane - currentPlane;
				int dir = o.kind.planeDelta();
				if (dir != 0 && Math.abs(delta - dir) > Math.abs(delta)) {
					// Wrong way only when we are sure of the direction; unknown-direction portals stay eligible.
					if (o.kind != Kind.PORTAL) {
						continue;
					}
				}
			} else if (!o.kind.opensWay()) {
				continue;
			}
			if (o.tile[2] != currentPlane) {
				continue;
			}
			pool.add(o);
		}
		pool.sort(Comparator.comparingInt((Nearby o) -> o.distance).thenComparingInt(o -> o.id));
		return pool.isEmpty() ? null : pool.get(0);
	}

	/** True when the step is on another plane and nothing nearby can change plane: walking can never succeed. */
	static boolean needsTransition(int[] player, int[] target, List<Nearby> objects) {
		if (player == null || target == null || target.length < 3 || player.length < 3) {
			return false;
		}
		if (target[2] == player[2]) {
			return false;
		}
		for (Nearby o : objects == null ? new ArrayList<Nearby>() : objects) {
			if (o != null && o.kind.changesPlane() && o.tile != null && o.tile.length > 2 && o.tile[2] == player[2]) {
				return false;
			}
		}
		return true;
	}

	static String describe(Nearby n) {
		return n == null ? "none" : n.name + " #" + n.id + " (" + n.kind + ", " + n.distance + " tiles, '" + n.option + "')";
	}
}
