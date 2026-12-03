package net.runelite.client.plugins.microbot.local.bensquestlab;

import java.util.LinkedHashSet;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

/** User limits that every Bridge/MCP action shares: protected items and a per-session coin budget. */
final class QuestLabPolicy {
	private final BensQuestLabConfig config;
	private final AtomicLong spent = new AtomicLong();

	QuestLabPolicy(BensQuestLabConfig config) {
		this.config = config;
	}

	static Set<Integer> parseIds(String text) {
		Set<Integer> ids = new LinkedHashSet<>();
		if (text == null) return ids;
		for (String part : text.split("[,;\\s]+")) {
			try {
				int id = Integer.parseInt(part.trim());
				if (id > 0) ids.add(id);
			} catch (NumberFormatException ignored) {
			}
		}
		return ids;
	}

	Set<Integer> protectedIds() {
		return parseIds(config.protectedItems());
	}

	boolean isProtected(int itemId) {
		return itemId > 0 && protectedIds().contains(itemId);
	}

	long remainingBudget() {
		return Math.max(0, (long) Math.max(0, config.sessionSpendLimit()) - spent.get());
	}

	long spent() {
		return spent.get();
	}

	/** Reserves coins before an irreversible commitment; false when it would exceed the session budget. */
	synchronized boolean reserve(long coins) {
		if (coins <= 0) return true;
		if (coins > remainingBudget()) return false;
		spent.addAndGet(coins);
		return true;
	}

	/** Records coins observed leaving the inventory (shop chunks). */
	void record(long coins) {
		if (coins > 0) spent.addAndGet(coins);
	}
}
