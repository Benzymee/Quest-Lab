package net.runelite.client.plugins.microbot.local.bensquestlab;

import java.util.LinkedHashMap;
import java.util.Map;

/** Bounded per-stage repeat guard; it does not make dialogue decisions. */
final class QuestLabDialogueGuard {
	private static final int MAX_REPEATS = 3;
	private static final int MAX_FINGERPRINTS = 64;
	private final Map<String, Integer> seen = new LinkedHashMap<>();
	private int stage = Integer.MIN_VALUE;

	boolean allow(int currentStage, String text) {
		if (currentStage != stage) {
			reset();
			stage = currentStage;
		}
		String key = text == null ? "" : text.trim();
		if (key.isEmpty()) return false;
		if (!seen.containsKey(key) && seen.size() >= MAX_FINGERPRINTS) return false;
		int count = seen.getOrDefault(key, 0);
		if (count >= MAX_REPEATS) return false;
		seen.put(key, count + 1);
		return true;
	}

	void reset() {
		seen.clear();
		stage = Integer.MIN_VALUE;
	}
}
