package net.runelite.client.plugins.microbot.local.bensquestlab;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Hardcore safety rules. Pure functions over observed facts so they are testable and never guess: when a fact is unknown
 * the answer is the cautious one. Account type comes from the game (varbit), never from a label.
 */
final class QuestLabSafety {
	private QuestLabSafety() {
	}

	/** Values of the in-game account type varbit (Varbits.ACCOUNT_TYPE). */
	static final int ACCOUNT_NORMAL = 0, ACCOUNT_IRONMAN = 1, ACCOUNT_ULTIMATE = 2, ACCOUNT_HARDCORE = 3,
			ACCOUNT_GROUP = 4, ACCOUNT_HARDCORE_GROUP = 5, ACCOUNT_UNRANKED_GROUP = 6;

	static boolean isHardcore(int accountType) {
		return accountType == ACCOUNT_HARDCORE || accountType == ACCOUNT_HARDCORE_GROUP;
	}

	/** Ironman family: no Grand Exchange buying, no trading. */
	static boolean isIronFamily(int accountType) {
		return accountType >= ACCOUNT_IRONMAN && accountType <= ACCOUNT_UNRANKED_GROUP;
	}

	static String accountTypeName(int t) {
		switch (t) {
			case ACCOUNT_NORMAL: return "normal";
			case ACCOUNT_IRONMAN: return "ironman";
			case ACCOUNT_ULTIMATE: return "ultimate ironman";
			case ACCOUNT_HARDCORE: return "hardcore ironman";
			case ACCOUNT_GROUP: return "group ironman";
			case ACCOUNT_HARDCORE_GROUP: return "hardcore group ironman";
			case ACCOUNT_UNRANKED_GROUP: return "unranked group ironman";
			default: return "unknown(" + t + ")";
		}
	}

	enum Level { OK, CAUTION, EAT, RETREAT, STOP }

	static final class Input {
		boolean hardcore;
		int hp = -1;
		int maxHp = -1;
		int food;
		boolean inCombat;
		int hostileNearby;
		int hostileMaxLevel;
		boolean poisoned;
		int x, y, plane;
		boolean connectionHealthy = true;
		/** An item or spell that really escapes (teleport tab/crystal). 0 when none is carried. */
		int escapeItems;
		boolean escapeUsableHere = true;
	}

	static final class Verdict {
		final Level level;
		final List<String> reasons;

		Verdict(Level level, List<String> reasons) {
			this.level = level;
			this.reasons = reasons;
		}

		Map<String, Object> toMap() {
			Map<String, Object> m = new LinkedHashMap<>();
			m.put("level", level.name());
			m.put("reasons", reasons);
			return m;
		}
	}

	/** Free-to-play Wilderness (and the underground Wilderness bands). Conservative rectangle. */
	static boolean inWilderness(int x, int y, int plane) {
		boolean surface = x >= 2944 && x <= 3391 && y >= 3523 && y <= 3967 && plane == 0;
		boolean underground = x >= 2944 && x <= 3391 && y >= 9923 && y <= 10367;
		return surface || underground;
	}

	static Verdict evaluate(Input in) {
		List<String> why = new ArrayList<>();
		Level level = Level.OK;
		if (!in.connectionHealthy) {
			why.add("connection is unhealthy; no new input while the link is down");
			level = worse(level, Level.STOP);
		}
		if (inWilderness(in.x, in.y, in.plane)) {
			why.add("inside the Wilderness");
			level = worse(level, Level.STOP);
		}
		if (!in.hardcore) {
			return new Verdict(level, why);
		}
		double ratio = in.maxHp > 0 && in.hp >= 0 ? (double) in.hp / in.maxHp : 1.0;
		if (in.hp < 0 || in.maxHp <= 0) {
			why.add("HP unknown on a hardcore account");
			level = worse(level, Level.CAUTION);
		}
		if (ratio < 0.35) {
			if (in.food > 0 && !(in.inCombat && in.hostileMaxLevel > 0 && ratio < 0.2 && in.escapeItems > 0 && in.escapeUsableHere)) {
				why.add("HP " + in.hp + "/" + in.maxHp + " is critical; eat now");
				level = worse(level, Level.EAT);
			} else if (in.escapeItems > 0 && in.escapeUsableHere) {
				why.add("HP " + in.hp + "/" + in.maxHp + " is critical with an escape available");
				level = worse(level, Level.RETREAT);
			} else {
				why.add("HP " + in.hp + "/" + in.maxHp + " is critical with no food or usable escape");
				level = worse(level, Level.STOP);
			}
		} else if (ratio < 0.55) {
			if (in.food > 0) {
				why.add("HP " + in.hp + "/" + in.maxHp + " is below 55%; eat");
				level = worse(level, Level.EAT);
			} else if (in.inCombat) {
				why.add("HP below 55% in combat and no food");
				level = worse(level, Level.RETREAT);
			} else {
				why.add("HP below 55% and no food");
				level = worse(level, Level.CAUTION);
			}
		}
		if (in.inCombat && in.hostileNearby > 1) {
			why.add(in.hostileNearby + " hostile NPCs engaged");
			level = worse(level, Level.CAUTION);
		}
		if (in.poisoned && ratio < 0.7) {
			why.add("poisoned with HP below 70%");
			level = worse(level, Level.CAUTION);
		}
		if (in.food == 0 && in.inCombat) {
			why.add("fighting with no food");
			level = worse(level, Level.RETREAT);
		}
		return new Verdict(level, why);
	}

	private static Level worse(Level a, Level b) {
		return b.ordinal() > a.ordinal() ? b : a;
	}

	private static final Pattern LEVEL = Pattern.compile("(?i)level\\D{0,3}(\\d{1,3})|\\(lvl?\\.?\\s*(\\d{1,3})\\)|\\b(\\d{1,3})\\)?$");

	/** Highest foe level mentioned in the wiki's "kills" list; -1 when a foe has no parseable level (unknown = unsafe). */
	static int maxFoeLevel(List<String> kills) {
		if (kills == null || kills.isEmpty()) {
			return 0;
		}
		int max = 0;
		for (String k : kills) {
			if (k == null || k.isBlank()) {
				continue;
			}
			Matcher m = LEVEL.matcher(k.trim());
			int found = -1;
			while (m.find()) {
				for (int g = 1; g <= 3; g++) {
					if (m.group(g) != null) {
						found = Math.max(found, Integer.parseInt(m.group(g)));
					}
				}
			}
			if (found < 0) {
				return -1;
			}
			max = Math.max(max, found);
		}
		return max;
	}

	static final class QuestFacts {
		String name = "";
		String difficulty = "";
		List<String> kills = new ArrayList<>();
		boolean wikiKnown;
	}

	/**
	 * Whether a quest may be queued on a hardcore account without explicit authorisation. Default is safe, non-combat,
	 * Novice difficulty; foes up to {@code maxFoeLevel} are tolerated.
	 */
	static String hardcoreRefusal(QuestFacts f, boolean combatAuthorised, int maxFoeLevel) {
		if (combatAuthorised) {
			return null;
		}
		if (!f.wikiKnown) {
			return "no cached wiki data for " + f.name + "; cannot show it is non-combat (download the wiki first or authorise combat)";
		}
		String d = f.difficulty == null ? "" : f.difficulty.toLowerCase(Locale.ROOT);
		if (!d.isEmpty() && !d.contains("novice")) {
			return f.name + " is " + f.difficulty + "; hardcore defaults to Novice quests unless authorised";
		}
		int foe = maxFoeLevel(f.kills);
		if (foe < 0) {
			return f.name + " involves combat with unrated foes " + f.kills;
		}
		if (foe > maxFoeLevel) {
			return f.name + " involves a level " + foe + " foe (limit " + maxFoeLevel + ")";
		}
		return null;
	}

	enum EscapeKind { NONE, TELEPORT_TAB, TELEPORT_JEWELLERY, ESCAPE_CRYSTAL }

	/**
	 * Teleports and escape crystals are different mechanisms and are never substituted for each other. Classified by item
	 * name only; an unrecognised item is NONE rather than assumed to be an escape.
	 */
	static EscapeKind classifyEscape(String itemName) {
		if (itemName == null) {
			return EscapeKind.NONE;
		}
		String n = itemName.toLowerCase(Locale.ROOT);
		if (n.contains("escape crystal")) {
			return EscapeKind.ESCAPE_CRYSTAL;
		}
		if (n.endsWith(" teleport") || n.contains("teleport tab") || n.contains("teleport tablet") || n.equals("teleport to house")
				|| n.endsWith(" tablet")) {
			return EscapeKind.TELEPORT_TAB;
		}
		if (n.startsWith("ring of dueling") || n.startsWith("games necklace") || n.startsWith("amulet of glory")
				|| n.startsWith("ring of wealth") || n.startsWith("necklace of passage") || n.startsWith("skills necklace")) {
			return EscapeKind.TELEPORT_JEWELLERY;
		}
		return EscapeKind.NONE;
	}

	/** Ordinary teleports are blocked above level 20 Wilderness; callers pass the real level, 0 outside the Wilderness. */
	static boolean escapeUsableAt(EscapeKind kind, int wildernessLevel) {
		switch (kind) {
			case TELEPORT_TAB:
			case TELEPORT_JEWELLERY:
				return wildernessLevel <= 20;
			case ESCAPE_CRYSTAL:
				return true;
			default:
				return false;
		}
	}

	enum Retreat { NONE, EAT, USE_ESCAPE, WALK_AWAY, IMPOSSIBLE }

	static final class RetreatPlan {
		final Retreat action;
		final EscapeKind escapeKind;
		final int[] walkTo;
		final String reason;

		RetreatPlan(Retreat action, EscapeKind escapeKind, int[] walkTo, String reason) {
			this.action = action;
			this.escapeKind = escapeKind;
			this.walkTo = walkTo;
			this.reason = reason;
		}

		Map<String, Object> toMap() {
			Map<String, Object> m = new LinkedHashMap<>();
			m.put("action", action.name());
			m.put("escapeKind", escapeKind == null ? "NONE" : escapeKind.name());
			m.put("walkTo", walkTo);
			m.put("reason", reason);
			return m;
		}
	}

	/**
	 * How to get out of danger, in the order that is least likely to make things worse: eat, then a usable escape item,
	 * then physically walk away from the aggressor. "Impossible" is a real answer and must be escalated, not guessed at.
	 */
	static RetreatPlan retreatPlan(Input in, int[] aggressor) {
		double ratio = in.maxHp > 0 && in.hp >= 0 ? (double) in.hp / in.maxHp : 1.0;
		boolean hungry = ratio < 0.6 && in.food > 0;
		if (hungry) {
			return new RetreatPlan(Retreat.EAT, null, null, "eat before moving: " + in.hp + "/" + in.maxHp + " with " + in.food + " food");
		}
		if (in.escapeItems > 0 && in.escapeUsableHere) {
			return new RetreatPlan(Retreat.USE_ESCAPE, EscapeKind.ESCAPE_CRYSTAL, null,
					"use the escape item that works here");
		}
		if (aggressor != null && aggressor.length >= 2) {
			int dx = in.x - aggressor[0];
			int dy = in.y - aggressor[1];
			int sx = Integer.compare(dx, 0);
			int sy = Integer.compare(dy, 0);
			if (sx == 0 && sy == 0) {
				sx = -1;
			}
			int tx = clamp(in.x + sx * 14);
			int ty = clamp(in.y + sy * 14);
			return new RetreatPlan(Retreat.WALK_AWAY, null, new int[]{tx, ty, in.plane},
					"walk away from " + aggressor[0] + "," + aggressor[1]);
		}
		if (in.connectionHealthy && in.food > 0) {
			return new RetreatPlan(Retreat.EAT, null, null, "no aggressor known; eat while the situation is assessed");
		}
		return new RetreatPlan(Retreat.IMPOSSIBLE, null, null,
				"no food, no usable escape and no known direction to retreat: stop and ask for help");
	}

	private static int clamp(int v) {
		return Math.max(1000, Math.min(4300, v));
	}
}
