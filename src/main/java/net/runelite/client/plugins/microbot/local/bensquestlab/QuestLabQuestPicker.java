package net.runelite.client.plugins.microbot.local.bensquestlab;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Chooses which quests to run for an objective such as "five novice, non-combat, nearby quests". Pure ranking over
 * {@link Candidate}s built from live data by the host; it never reads cached completion state itself, so stale journal
 * data cannot leak in. Prerequisite quests are pulled in ahead of the quest that needs them.
 */
final class QuestLabQuestPicker {
	private QuestLabQuestPicker() {
	}

	static final class Candidate {
		String name = "";
		/** Live journal state: NOT_STARTED, IN_PROGRESS or FINISHED. */
		String state = "NOT_STARTED";
		String difficulty = "";
		String length = "";
		boolean wikiKnown;
		boolean helperCovered = true;
		List<String> kills = new ArrayList<>();
		/** Unmet requirements that cannot be fixed by questing (skills, items that cannot be obtained, membership). */
		List<String> unmetHard = new ArrayList<>();
		/** Quests that must be finished first. */
		List<String> prerequisites = new ArrayList<>();
		int[] start;
		int questPoints;
		int reliabilityPercent = -1;
		List<String> knownBlockers = new ArrayList<>();
		boolean members;
	}

	static final class Request {
		int count = 5;
		/** novice, intermediate, experienced, master, grandmaster, or empty for any. */
		String difficulty = "novice";
		/** avoid | allow | prefer. */
		String combat = "avoid";
		boolean prioritiseNearby = true;
		boolean hardcore;
		boolean allowCombat;
		int maxFoeLevel = 5;
		int[] here;
		boolean includeMembers = true;
		Set<String> exclude = new HashSet<>();
	}

	static final class Pick {
		final Candidate candidate;
		final double score;
		final List<String> why;

		Pick(Candidate candidate, double score, List<String> why) {
			this.candidate = candidate;
			this.score = score;
			this.why = why;
		}

		Map<String, Object> toMap() {
			Map<String, Object> m = new LinkedHashMap<>();
			m.put("quest", candidate.name);
			m.put("difficulty", candidate.difficulty);
			m.put("length", candidate.length);
			m.put("score", Math.round(score * 10) / 10.0);
			m.put("why", why);
			return m;
		}
	}

	static final class Result {
		final List<Pick> picks = new ArrayList<>();
		final Map<String, String> rejected = new LinkedHashMap<>();
	}

	static Result select(List<Candidate> all, Request r) {
		Result out = new Result();
		Map<String, Candidate> byName = new HashMap<>();
		for (Candidate c : all) {
			byName.put(key(c.name), c);
		}
		List<Pick> eligible = new ArrayList<>();
		for (Candidate c : all) {
			String refusal = refusal(c, r, byName);
			if (refusal != null) {
				out.rejected.put(c.name, refusal);
				continue;
			}
			eligible.add(score(c, r));
		}
		eligible.sort(Comparator.comparingDouble((Pick p) -> p.score).reversed().thenComparing(p -> p.candidate.name));

		Set<String> chosen = new java.util.LinkedHashSet<>();
		Pick nearestSeed = null;
		int[] cursor = r.here;
		List<Pick> pool = new ArrayList<>(eligible);
		while (chosen.size() < Math.max(1, r.count) && !pool.isEmpty()) {
			Pick best = null;
			double bestVal = -1e18;
			for (Pick p : pool) {
				double v = p.score;
				if (r.prioritiseNearby && cursor != null && p.candidate.start != null) {
					v -= distance(cursor, p.candidate.start) / 40.0;
				}
				if (v > bestVal) {
					bestVal = v;
					best = p;
				}
			}
			pool.remove(best);
			// Prerequisites first, so the run order is always satisfiable.
			for (String pre : best.candidate.prerequisites) {
				Candidate pc = byName.get(key(pre));
				if (pc != null && !"FINISHED".equals(pc.state) && !chosen.contains(key(pre))) {
					Pick pp = null;
					for (Pick e : eligible) {
						if (key(e.candidate.name).equals(key(pre))) pp = e;
					}
					if (pp != null) {
						chosen.add(key(pre));
						out.picks.add(new Pick(pp.candidate, pp.score, withNote(pp.why, "prerequisite of " + best.candidate.name)));
						pool.removeIf(x -> key(x.candidate.name).equals(key(pre)));
						if (pp.candidate.start != null) cursor = pp.candidate.start;
					}
				}
			}
			if (chosen.add(key(best.candidate.name))) {
				out.picks.add(best);
				if (best.candidate.start != null) cursor = best.candidate.start;
			}
		}
		return out;
	}

	private static String refusal(Candidate c, Request r, Map<String, Candidate> byName) {
		if (r.exclude.contains(key(c.name))) return "excluded by request";
		if ("FINISHED".equals(c.state)) return "already completed (live journal)";
		if (!c.helperCovered) return "Quest Helper has no autopilot coverage";
		if (c.members && !r.includeMembers) return "members quest";
		if (!r.difficulty.isEmpty() && !c.difficulty.isEmpty() && !c.difficulty.toLowerCase(Locale.ROOT).contains(r.difficulty.toLowerCase(Locale.ROOT))) {
			return "difficulty " + c.difficulty + " is not " + r.difficulty;
		}
		if (!r.difficulty.isEmpty() && c.difficulty.isEmpty() && !c.wikiKnown) {
			return "difficulty unknown (no cached wiki data)";
		}
		if (!c.unmetHard.isEmpty()) return "unmet requirement: " + c.unmetHard.get(0);
		boolean combat = !c.kills.isEmpty();
		if ("avoid".equalsIgnoreCase(r.combat) && combat) return "involves combat: " + c.kills;
		if (r.hardcore && !r.allowCombat) {
			QuestLabSafety.QuestFacts f = new QuestLabSafety.QuestFacts();
			f.name = c.name;
			f.difficulty = c.difficulty;
			f.kills = c.kills;
			f.wikiKnown = c.wikiKnown;
			String hc = QuestLabSafety.hardcoreRefusal(f, false, r.maxFoeLevel);
			if (hc != null) return "hardcore: " + hc;
		}
		for (String pre : c.prerequisites) {
			Candidate p = byName.get(key(pre));
			if (p == null) return "prerequisite " + pre + " is unknown";
			if (!"FINISHED".equals(p.state)) {
				String pr = refusalForPrereq(p, r);
				if (pr != null) return "prerequisite " + pre + ": " + pr;
			}
		}
		return null;
	}

	private static String refusalForPrereq(Candidate p, Request r) {
		if (!p.unmetHard.isEmpty()) return "unmet requirement: " + p.unmetHard.get(0);
		if ("avoid".equalsIgnoreCase(r.combat) && !p.kills.isEmpty()) return "involves combat";
		if (!p.helperCovered) return "no autopilot coverage";
		return null;
	}

	private static Pick score(Candidate c, Request r) {
		List<String> why = new ArrayList<>();
		double s = 50;
		if ("IN_PROGRESS".equals(c.state)) {
			s += 20;
			why.add("already in progress");
		}
		double len = lengthPenalty(c.length);
		s -= len;
		if (len <= 2) why.add("short");
		if (c.reliabilityPercent >= 0) {
			s += (c.reliabilityPercent - 50) / 2.0;
			why.add("history " + c.reliabilityPercent + "% reliable");
		}
		s -= 8.0 * c.knownBlockers.size();
		if (!c.knownBlockers.isEmpty()) why.add(c.knownBlockers.size() + " known blocker(s)");
		s += Math.min(c.questPoints, 5);
		if (c.kills.isEmpty()) {
			s += 4;
			why.add("no combat");
		} else if ("prefer".equalsIgnoreCase(r.combat)) {
			s += 4;
		}
		if (r.prioritiseNearby && r.here != null && c.start != null) {
			double d = distance(r.here, c.start);
			s -= d / 80.0;
			why.add("start " + Math.round(d) + " tiles away");
		}
		return new Pick(c, s, why);
	}

	private static double lengthPenalty(String length) {
		String l = length == null ? "" : length.toLowerCase(Locale.ROOT);
		if (l.contains("very short")) return 0;
		if (l.contains("very long")) return 14;
		if (l.contains("short")) return 2;
		if (l.contains("medium")) return 5;
		if (l.contains("long")) return 9;
		return 6;
	}

	static double distance(int[] a, int[] b) {
		if (a == null || b == null || a.length < 2 || b.length < 2) return 0;
		double dx = a[0] - b[0];
		double dy = a[1] - b[1];
		return Math.sqrt(dx * dx + dy * dy);
	}

	private static List<String> withNote(List<String> why, String note) {
		List<String> l = new ArrayList<>(why);
		l.add(note);
		return l;
	}

	static String key(String name) {
		return name == null ? "" : name.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]", "");
	}
}
