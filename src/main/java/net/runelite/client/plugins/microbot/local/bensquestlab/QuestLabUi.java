package net.runelite.client.plugins.microbot.local.bensquestlab;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import net.runelite.api.Client;
import net.runelite.api.gameval.InterfaceID;
import net.runelite.api.widgets.Widget;
import net.runelite.client.plugins.microbot.Microbot;

/** Semantic widget lookup: by visible text and/or action, never inside chat or social interfaces. */
final class QuestLabUi {
	static final Set<Integer> SOCIAL_GROUPS = Set.of(7, 160, 161, 162, 163, 164, 429, 432, 701, 707, 712);
	static final int MAX_MATCHES = 25;

	private QuestLabUi() {
	}

	static final class Match {
		final int id;
		final int index;
		final String text;
		final List<String> actions;

		Match(int id, int index, String text, List<String> actions) {
			this.id = id;
			this.index = index;
			this.text = text;
			this.actions = actions;
		}

		Map<String, Object> toMap() {
			Map<String, Object> m = new LinkedHashMap<>();
			m.put("id", id);
			m.put("group", id >>> 16);
			m.put("child", id & 0xFFFF);
			if (index >= 0) m.put("index", index);
			m.put("text", text);
			m.put("actions", actions);
			return m;
		}
	}

	/** Pure matching rule, shared by lookup and tests. */
	static boolean matches(String widgetText, List<String> widgetActions, String text, String action, boolean exact) {
		boolean wantText = text != null && !text.isBlank();
		boolean wantAction = action != null && !action.isBlank();
		if (!wantText && !wantAction) return false;
		if (wantText) {
			String have = norm(widgetText);
			String want = norm(text);
			if (have.isEmpty() || !(exact ? have.equals(want) : have.contains(want))) return false;
		}
		if (wantAction) {
			String want = norm(action);
			if (widgetActions == null || widgetActions.stream().noneMatch(a -> norm(a).equals(want))) return false;
		}
		return true;
	}

	/** 1-based CC_OP index of an action in a widget's raw action array; 0 when absent. */
	static int opIndex(String[] actions, String action) {
		if (actions == null || action == null) return 0;
		String want = norm(action);
		for (int i = 0; i < actions.length; i++) {
			if (actions[i] != null && norm(actions[i]).equals(want)) return i + 1;
		}
		return 0;
	}

	static String norm(String s) {
		return s == null ? "" : s.replaceAll("<[^>]*>", "").replace('\u00a0', ' ').trim().toLowerCase(Locale.ROOT);
	}

	/** Must run on the client thread. */
	static List<Match> find(Client c, String text, String action, boolean exact, int group) {
		List<Match> out = new ArrayList<>();
		Widget[] roots = c.getWidgetRoots();
		if (roots == null) return out;
		for (Widget root : roots) {
			if (root == null || root.isHidden()) continue;
			int g = root.getId() >>> 16;
			if (SOCIAL_GROUPS.contains(g) || (group >= 0 && g != group)) continue;
			walk(root, text, action, exact, out, 0);
			if (out.size() >= MAX_MATCHES) break;
		}
		return out;
	}

	private static void walk(Widget w, String text, String action, boolean exact, List<Match> out, int depth) {
		if (w == null || w.isHidden() || out.size() >= MAX_MATCHES || depth > 12) return;
		List<String> actions = new ArrayList<>();
		if (w.getActions() != null) {
			for (String a : w.getActions()) {
				if (a != null && !a.isBlank()) actions.add(QuestLabSnapshot.strip(a));
			}
		}
		String label = w.getText() != null && !w.getText().isBlank() ? w.getText() : w.getName();
		if (matches(label, actions, text, action, exact)) {
			out.add(new Match(w.getId(), w.getIndex(), QuestLabSnapshot.strip(label == null ? "" : label), actions));
		}
		for (Widget[] set : new Widget[][]{w.getStaticChildren(), w.getDynamicChildren(), w.getNestedChildren()}) {
			if (set == null) continue;
			for (Widget child : set) walk(child, text, action, exact, out, depth + 1);
		}
	}

	/** Re-resolves a match on the client thread right before acting; null when it vanished or became ambiguous. */
	static Widget resolve(Client c, String text, String action, boolean exact, int group, int pick) {
		List<Widget> found = new ArrayList<>();
		Widget[] roots = c.getWidgetRoots();
		if (roots == null) return null;
		for (Widget root : roots) {
			if (root == null || root.isHidden()) continue;
			int g = root.getId() >>> 16;
			if (SOCIAL_GROUPS.contains(g) || (group >= 0 && g != group)) continue;
			collect(root, text, action, exact, found, 0);
		}
		if (pick >= 0) return pick < found.size() ? found.get(pick) : null;
		return found.size() == 1 ? found.get(0) : null;
	}

	private static void collect(Widget w, String text, String action, boolean exact, List<Widget> out, int depth) {
		if (w == null || w.isHidden() || out.size() > MAX_MATCHES || depth > 12) return;
		List<String> actions = new ArrayList<>();
		if (w.getActions() != null) {
			for (String a : w.getActions()) {
				if (a != null && !a.isBlank()) actions.add(QuestLabSnapshot.strip(a));
			}
		}
		String label = w.getText() != null && !w.getText().isBlank() ? w.getText() : w.getName();
		if (matches(label, actions, text, action, exact)) out.add(w);
		for (Widget[] set : new Widget[][]{w.getStaticChildren(), w.getDynamicChildren(), w.getNestedChildren()}) {
			if (set == null) continue;
			for (Widget child : set) collect(child, text, action, exact, out, depth + 1);
		}
	}

	/** The game's numeric "Enter amount:" prompt; the only place Quest Lab will type. Client thread. */
	static boolean amountPromptOpen(Client c) {
		Widget w = c.getWidget(InterfaceID.Chatbox.MES_TEXT);
		return w != null && !w.isHidden() && w.getText() != null && norm(w.getText()).startsWith("enter amount");
	}

	static boolean amountPromptOpen() {
		return Boolean.TRUE.equals(Microbot.getClientThread().runOnClientThreadOptional(
				() -> amountPromptOpen(Microbot.getClient())).orElse(false));
	}
}
