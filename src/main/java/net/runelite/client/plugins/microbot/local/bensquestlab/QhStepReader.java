package net.runelite.client.plugins.microbot.local.bensquestlab;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.runelite.api.Client;
import net.runelite.api.QuestState;
import net.runelite.api.coords.WorldPoint;
import net.runelite.client.plugins.microbot.Microbot;
import net.runelite.client.plugins.microbot.questhelper.QuestHelperPlugin;
import net.runelite.client.plugins.microbot.questhelper.panel.PanelDetails;
import net.runelite.client.plugins.microbot.questhelper.questhelpers.QuestHelper;
import net.runelite.client.plugins.microbot.questhelper.questinfo.QuestHelperQuest;
import net.runelite.client.plugins.microbot.questhelper.requirements.Requirement;
import net.runelite.client.plugins.microbot.questhelper.requirements.item.ItemRequirement;
import net.runelite.client.plugins.microbot.questhelper.steps.DetailedQuestStep;
import net.runelite.client.plugins.microbot.questhelper.steps.DigStep;
import net.runelite.client.plugins.microbot.questhelper.steps.ItemStep;
import net.runelite.client.plugins.microbot.questhelper.steps.NpcStep;
import net.runelite.client.plugins.microbot.questhelper.steps.ObjectStep;
import net.runelite.client.plugins.microbot.questhelper.steps.QuestStep;

/**
 * Reads Quest Helper's live step and turns it into something Quest Lab can execute with its
 * own engine (web walker, floor fallback, effect checks, antiban, recording): talk to / use an
 * NPC, use an object, use an item on either, pick up an item, dig, or walk to a tile.
 * Protected Quest Helper fields (npcID, objectID, alternates, requirements, choices) are read by
 * reflection; everything here runs on the client thread.
 */
final class QhStepReader {
	/** What Quest Lab would do for Quest Helper's current step. */
	static final class Guided {
		String quest = "";
		String stepClass = "";
		String text = "";
		/** Stable identity of the step, so repeated failures on the same step can be counted. */
		String signature = "";
		/** Executable action, or null when the step type is not supported (puzzles, emotes, widgets, sailing...). */
		QuestPlan.Action action;
		String unsupportedReason = "";
		List<String> dialogue = new ArrayList<>();
		List<Map<String, Object>> requirements = new ArrayList<>();
		List<String> missingItems = new ArrayList<>();
		int[] tile;
	}

	private QhStepReader() {
	}

	static QuestHelperPlugin plugin() {
		try {
			return Microbot.getPlugin(QuestHelperPlugin.class);
		} catch (RuntimeException | LinkageError e) {
			return null;
		}
	}

	static QuestStep activeStep(QuestHelper helper) {
		if (helper == null) {
			return null;
		}
		QuestStep current = helper.getCurrentStep();
		if (current == null) {
			return null;
		}
		QuestStep step = current;
		for (int guard = 0; guard < 8; guard++) {
			QuestStep next = step.getActiveStep();
			if (next == null || next == step) {
				break;
			}
			step = next;
		}
		return step;
	}

	/** Client thread. Null when Quest Helper has no quest open. */
	static Guided read(Client client) {
		QuestHelperPlugin qh = plugin();
		QuestHelper helper = qh == null ? null : qh.getSelectedQuest();
		QuestStep step = activeStep(helper);
		if (step == null) {
			return null;
		}
		Guided g = new Guided();
		g.quest = helper.getQuest() == null ? "" : helper.getQuest().getName();
		g.stepClass = step.getClass().getSimpleName();
		g.text = text(step);
		g.dialogue = choices(step);
		WorldPoint tile = null;
		if (step instanceof DetailedQuestStep) {
			DetailedQuestStep d = (DetailedQuestStep) step;
			try {
				tile = d.getDefinedPoint() == null ? null : d.getDefinedPoint().getWorldPoint();
			} catch (RuntimeException ignored) {
			}
			readRequirements(client, d, g);
		}
		g.tile = tile == null ? null : new int[]{tile.getX(), tile.getY(), tile.getPlane()};
		g.signature = g.quest + "|" + g.stepClass + "|" + g.text + "|" + (tile == null ? "" : tile.toString());
		g.action = derive(client, step, g);
		return g;
	}

	private static QuestPlan.Action derive(Client client, QuestStep step, Guided g) {
		String simple = step.getClass().getSimpleName();
		Integer useItem = highlightedItem(client, step);
		QuestPlan.Action a = new QuestPlan.Action();
		a.tile = g.tile;
		a.effect = g.text;
		if (simple.equals("NpcEmoteStep") || simple.equals("EmoteStep")) {
			Object emote = field(step, "emote");
			if (!(emote instanceof net.runelite.client.plugins.microbot.questhelper.steps.emote.QuestEmote)) {
				g.unsupportedReason = "Quest Helper emote mapping unavailable"; return null;
			}
			a.type = "EMOTE";
			a.name = ((net.runelite.client.plugins.microbot.questhelper.steps.emote.QuestEmote) emote).getName();
			return a;
		}
		if (step instanceof NpcStep) {
			if (simple.contains("Emote")) {
				g.unsupportedReason = "emote step";
				return null;
			}
			List<Integer> ids = new ArrayList<>();
			Integer main = intField(step, "npcID");
			if (main != null) {
				ids.add(main);
			}
			ids.addAll(intList(step, "alternateNpcIDs"));
			if (ids.isEmpty()) {
				g.unsupportedReason = "no NPC id on the step";
				return null;
			}
			a.id = ids.get(0);
			a.ids = toArray(ids);
			a.name = npcName(client, a.id);
			if (useItem != null) {
				a.type = "USE_ON_NPC";
				a.itemId = useItem;
				a.itemName = itemName(client, useItem);
			} else {
				a.type = "NPC";
				a.option = "";
			}
			return a;
		}
		if (step instanceof ObjectStep) {
			List<Integer> ids = new ArrayList<>();
			Integer main = intField(step, "objectID");
			if (main != null && main > 0) {
				ids.add(main);
			}
			ids.addAll(intList(step, "alternateObjectIDs"));
			if (ids.isEmpty()) {
				g.unsupportedReason = "no object id on the step";
				return null;
			}
			a.id = ids.get(0);
			a.ids = toArray(ids);
			try {
				a.name = client.getObjectDefinition(a.id).getName();
			} catch (RuntimeException ignored) {
			}
			if (useItem != null) {
				a.type = "USE_ON_OBJECT";
				a.itemId = useItem;
				a.itemName = itemName(client, useItem);
			} else {
				a.type = "OBJECT";
				a.option = "";
			}
			return a;
		}
		if (step instanceof DigStep) {
			a.type = "DIG";
			a.itemId = 952; // spade
			a.itemName = "Spade";
			a.option = "Dig";
			a.stand = g.tile;
			return a;
		}
		if (step instanceof ItemStep) {
			for (Requirement r : requirements(step)) {
				if (r instanceof ItemRequirement && !((ItemRequirement) r).check(client)) {
					ItemRequirement ir = (ItemRequirement) r;
					a.type = "PICKUP";
					a.itemId = ir.getId();
					a.itemName = ir.getName();
					return a;
				}
			}
			g.unsupportedReason = "item step with nothing left to pick up";
			return null;
		}
		if (simple.equals("DetailedQuestStep") || simple.equals("TileStep")) {
			if (g.tile != null) {
				a.type = "WALK";
				a.stand = g.tile;
				return a;
			}
			if (useItem != null) {
				a.type = "ITEM";
				a.itemId = useItem;
				a.itemName = itemName(client, useItem);
				a.option = "";
				return a;
			}
			g.unsupportedReason = "step has no tile or item";
			return null;
		}
		g.unsupportedReason = simple + " is handled by Quest Helper's autopilot";
		return null;
	}

	/** The inventory item Quest Helper highlights for a use-on step (carried and highlighted). */
	private static Integer highlightedItem(Client client, QuestStep step) {
		for (Requirement r : requirements(step)) {
			if (!(r instanceof ItemRequirement)) {
				continue;
			}
			ItemRequirement ir = (ItemRequirement) r;
			try {
				if (ir.shouldHighlightInInventory(client) && ir.check(client)) {
					return ir.getId();
				}
			} catch (RuntimeException ignored) {
			}
		}
		return null;
	}

	private static void readRequirements(Client client, DetailedQuestStep step, Guided g) {
		for (Requirement r : requirements(step)) {
			Map<String, Object> m = new LinkedHashMap<>();
			boolean met;
			try {
				met = r.check(client);
			} catch (RuntimeException e) {
				met = false;
			}
			m.put("text", safe(r::getDisplayText));
			m.put("met", met);
			if (r instanceof ItemRequirement) {
				ItemRequirement ir = (ItemRequirement) r;
				m.put("itemId", ir.getId());
				m.put("quantity", ir.getQuantity());
				try {
					m.put("useOnTarget", ir.shouldHighlightInInventory(client));
				} catch (RuntimeException ignored) {
				}
				if (!met) {
					g.missingItems.add(safe(ir::getDisplayText));
				}
			}
			g.requirements.add(m);
		}
	}

	@SuppressWarnings("unchecked")
	static List<Requirement> requirements(QuestStep step) {
		List<Requirement> out = new ArrayList<>();
		Object v = field(step, "requirements");
		if (v instanceof Collection) {
			for (Object o : (Collection<Object>) v) {
				if (o instanceof Requirement) {
					out.add((Requirement) o);
				}
			}
		}
		return out;
	}

	/** Dialogue options Quest Helper wants picked on this step (its own highlight list). */
	static List<String> choices(QuestStep step) {
		List<String> out = new ArrayList<>();
		try {
			if (step.getChoices() == null) {
				return out;
			}
			for (Object choice : step.getChoices().getChoices()) {
				Object text = field(choice, "choice");
				if (text instanceof String && !((String) text).isEmpty()) {
					out.add((String) text);
				}
			}
		} catch (RuntimeException ignored) {
		}
		return out;
	}

	/** Quest Helper's side panel: sections with their step texts, marking the current one. Client thread. */
	static List<Map<String, Object>> panels(QuestHelper helper) {
		List<Map<String, Object>> out = new ArrayList<>();
		if (helper == null) {
			return out;
		}
		QuestStep active = activeStep(helper);
		List<PanelDetails> panels;
		try {
			panels = helper.getPanels();
		} catch (RuntimeException e) {
			return out;
		}
		if (panels == null) {
			return out;
		}
		for (PanelDetails p : panels) {
			Map<String, Object> m = new LinkedHashMap<>();
			Object header = field(p, "header");
			m.put("header", header == null ? "" : String.valueOf(header));
			List<Map<String, Object>> steps = new ArrayList<>();
			Object list = field(p, "steps");
			if (list instanceof Collection) {
				for (Object o : (Collection<?>) list) {
					if (!(o instanceof QuestStep)) {
						continue;
					}
					QuestStep s = (QuestStep) o;
					Map<String, Object> sm = new LinkedHashMap<>();
					sm.put("text", text(s));
					sm.put("current", s == active || containsStep(s, active));
					steps.add(sm);
				}
			}
			m.put("steps", steps);
			out.add(m);
		}
		return out;
	}

	private static boolean containsStep(QuestStep parent, QuestStep target) {
		if (target == null) {
			return false;
		}
		Object subs = field(parent, "substeps");
		if (subs instanceof Collection) {
			for (Object o : (Collection<?>) subs) {
				if (o == target) {
					return true;
				}
			}
		}
		return false;
	}

	/** Every Quest Helper quest with its live state and progress value. Client thread. */
	static List<Map<String, Object>> quests(Client client) {
		List<Map<String, Object>> out = new ArrayList<>();
		for (QuestHelperQuest q : QuestHelperQuest.values()) {
			try {
				if (q.isDeveloperQuest()) {
					continue;
				}
			} catch (RuntimeException ignored) {
			}
			Map<String, Object> m = new LinkedHashMap<>();
			m.put("name", q.getName());
			m.put("enum", q.name());
			QuestState st = QuestVarIndex.state(client, q);
			m.put("state", st == null ? "?" : st.name());
			m.put("var", QuestVarIndex.varType(q) + " " + QuestVarIndex.varId(q));
			m.put("stage", QuestVarIndex.value(client, q));
			out.add(m);
		}
		return out;
	}

	// ── helpers ─────────────────────────────────────────────────────────────

	static String text(QuestStep step) {
		try {
			List<String> lines = step.getText();
			return lines == null ? "" : QuestLabRecorder.clean(String.join(" ", lines));
		} catch (RuntimeException e) {
			return "";
		}
	}

	private static String npcName(Client client, int id) {
		try {
			return client.getNpcDefinition(id).getName();
		} catch (RuntimeException e) {
			return "";
		}
	}

	private static String itemName(Client client, int id) {
		try {
			return client.getItemDefinition(id).getName();
		} catch (RuntimeException e) {
			return "";
		}
	}

	private static String safe(java.util.function.Supplier<String> s) {
		try {
			String v = s.get();
			return v == null ? "" : QuestLabRecorder.clean(v);
		} catch (RuntimeException e) {
			return "";
		}
	}

	private static int[] toArray(List<Integer> ids) {
		Set<Integer> unique = new LinkedHashSet<>(ids);
		int[] out = new int[unique.size()];
		int i = 0;
		for (int id : unique) {
			out[i++] = id;
		}
		return out;
	}

	static Object field(Object target, String name) {
		if (target == null) {
			return null;
		}
		Class<?> c = target.getClass();
		while (c != null && c != Object.class) {
			try {
				Field f = c.getDeclaredField(name);
				f.setAccessible(true);
				return f.get(target);
			} catch (NoSuchFieldException e) {
				c = c.getSuperclass();
			} catch (ReflectiveOperationException | RuntimeException e) {
				return null;
			}
		}
		return null;
	}

	private static Integer intField(Object target, String name) {
		Object v = field(target, name);
		return v instanceof Integer ? (Integer) v : null;
	}

	private static List<Integer> intList(Object target, String name) {
		List<Integer> out = new ArrayList<>();
		Object v = field(target, name);
		if (v instanceof Collection) {
			for (Object o : (Collection<?>) v) {
				if (o instanceof Integer) {
					out.add((Integer) o);
				}
			}
		}
		return out;
	}
}
