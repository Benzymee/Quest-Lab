package net.runelite.client.plugins.microbot.local.bensquestlab;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import net.runelite.api.Client;
import net.runelite.api.QuestState;
import net.runelite.client.plugins.microbot.questhelper.questinfo.QuestHelperQuest;

/**
 * Maps the varbit/varp that holds each quest's progress (from Quest Helper's quest list)
 * back to the quest, so a VarbitChanged event can be named "Cook's Assistant 1 -> 2".
 */
final class QuestVarIndex {
	private final Map<Integer, List<QuestHelperQuest>> byVarbit = new HashMap<>();
	private final Map<Integer, List<QuestHelperQuest>> byVarp = new HashMap<>();

	QuestVarIndex() {
		for (QuestHelperQuest quest : QuestHelperQuest.values()) {
			try {
				if (quest.getVarbit() != null) {
					byVarbit.computeIfAbsent(quest.getVarbit().getId(), k -> new ArrayList<>()).add(quest);
				} else if (quest.getVarPlayer() != null) {
					byVarp.computeIfAbsent(quest.getVarPlayer().getId(), k -> new ArrayList<>()).add(quest);
				}
			} catch (RuntimeException | LinkageError ignored) {
				// One malformed entry must not break the index.
			}
		}
	}

	List<QuestHelperQuest> forVarbit(int varbitId) {
		List<QuestHelperQuest> l = byVarbit.get(varbitId);
		return l == null ? Collections.emptyList() : l;
	}

	List<QuestHelperQuest> forVarp(int varpId) {
		List<QuestHelperQuest> l = byVarp.get(varpId);
		return l == null ? Collections.emptyList() : l;
	}

	int size() {
		return byVarbit.size() + byVarp.size();
	}

	/** "varbit" / "varp" / "none". */
	static String varType(QuestHelperQuest quest) {
		if (quest == null) {
			return "none";
		}
		if (quest.getVarbit() != null) {
			return "varbit";
		}
		return quest.getVarPlayer() != null ? "varp" : "none";
	}

	static int varId(QuestHelperQuest quest) {
		if (quest == null) {
			return -1;
		}
		if (quest.getVarbit() != null) {
			return quest.getVarbit().getId();
		}
		return quest.getVarPlayer() != null ? quest.getVarPlayer().getId() : -1;
	}

	/** Client thread only. */
	static int value(Client client, QuestHelperQuest quest) {
		if (client == null || quest == null) {
			return -1;
		}
		try {
			return quest.getVar(client);
		} catch (RuntimeException e) {
			return -1;
		}
	}

	/** Client thread only (runs a client script). */
	static QuestState state(Client client, QuestHelperQuest quest) {
		if (client == null || quest == null) {
			return null;
		}
		try {
			return quest.getState(client);
		} catch (RuntimeException e) {
			return null;
		}
	}

	/** Punctuation- and case-insensitive lookup by display name or enum name. */
	static QuestHelperQuest find(String name) {
		if (name == null || name.isBlank()) {
			return null;
		}
		String want = norm(name);
		QuestHelperQuest prefix = null;
		for (QuestHelperQuest quest : QuestHelperQuest.values()) {
			String display = norm(quest.getName());
			if (display.equals(want) || norm(quest.name()).equals(want)) {
				return quest;
			}
			if (prefix == null && display.startsWith(want)) {
				prefix = quest;
			}
		}
		return prefix;
	}

	static String norm(String s) {
		return s == null ? "" : s.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]", "");
	}
}
