package net.runelite.client.plugins.microbot.local.bensquestlab;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.runelite.api.Client;
import net.runelite.api.GameState;
import net.runelite.api.Item;
import net.runelite.api.ItemContainer;
import net.runelite.api.Player;
import net.runelite.api.coords.WorldPoint;
import net.runelite.api.widgets.Widget;
import net.runelite.client.plugins.microbot.Microbot;
import net.runelite.client.plugins.microbot.questhelper.questinfo.QuestHelperQuest;
import net.runelite.client.plugins.microbot.util.dialogues.Rs2Dialogue;
import net.runelite.client.plugins.microbot.util.shop.Rs2Shop;

/**
 * A small, comparable picture of the game state, taken before and after an agent action so the result can be judged
 * from observed state rather than from "the click was sent". Plain data; {@link #capture} is the only client-bound part.
 */
final class QuestLabSnapshot {
	long at = System.currentTimeMillis();
	int tick = -1;
	boolean loggedIn;
	int[] tile;
	final Map<Integer, Integer> inventory = new LinkedHashMap<>();
	final Map<Integer, Integer> bank = new LinkedHashMap<>();
	boolean bankKnown;
	boolean bankOpen;
	boolean shopOpen;
	final Map<Integer, String> names = new LinkedHashMap<>();
	final Set<Integer> equipment = new LinkedHashSet<>();
	final Map<Integer, Integer> equipmentSlots = new LinkedHashMap<>();
	boolean equipmentKnown;
	boolean inventoryKnown;
	final Set<Integer> visibleGroups = new LinkedHashSet<>();
	boolean amountPrompt;
	boolean geOpen;
	final List<QuestLabGe.Offer> geOffers = new ArrayList<>();
	String quest = "";
	int stage = -1;
	boolean inDialogue;
	boolean dialogueAvailable;
	boolean continueVisible;
	String dialogueText = "";
	List<String> options = new ArrayList<>();
	int animation = -1;
	String interacting = "";
	int hp = -1;
	long xp = -1;

	static QuestLabSnapshot capture(QuestLabRecorder recorder) {
		QuestLabSnapshot s = new QuestLabSnapshot();
		try {
			Microbot.getClientThread().runOnClientThreadOptional(() -> {
				Client c = Microbot.getClient();
				if (c == null || c.getGameState() != GameState.LOGGED_IN) {
					return Boolean.FALSE;
				}
				s.loggedIn = true;
				s.tick = c.getTickCount();
				WorldPoint p = QuestLabRecorder.playerPoint(c);
				s.tile = p == null ? null : new int[]{p.getX(), p.getY(), p.getPlane()};
				Player me = c.getLocalPlayer();
				if (me != null) {
					s.animation = me.getAnimation();
					s.interacting = me.getInteracting() == null || me.getInteracting().getName() == null
							? "" : me.getInteracting().getName();
				}
				s.hp = c.getBoostedSkillLevel(net.runelite.api.Skill.HITPOINTS);
				s.xp = c.getOverallExperience();
				ItemContainer inv = c.getItemContainer(QuestLabRecorder.INVENTORY);
				if (inv != null) {
					s.inventoryKnown = true;
					for (Item it : inv.getItems()) {
						if (it != null && it.getId() > 0) {
							s.inventory.merge(it.getId(), Math.max(1, it.getQuantity()), Integer::sum);
							if (!s.names.containsKey(it.getId())) {
								net.runelite.api.ItemComposition def = c.getItemDefinition(it.getId());
								s.names.put(it.getId(), def == null ? "" : def.getName());
							}
						}
					}
				}
				ItemContainer eq = c.getItemContainer(QuestLabRecorder.EQUIPMENT);
				if (eq != null) {
					s.equipmentKnown = true;
					Item[] worn = eq.getItems();
					for (int slot = 0; slot < worn.length; slot++) {
						Item it = worn[slot];
						if (it != null && it.getId() > 0) {
							s.equipment.add(it.getId());
							s.equipmentSlots.put(slot, it.getId());
						}
					}
				}
				Widget bankWidget = c.getWidget(12, 1);
				ItemContainer bankContainer = c.getItemContainer(95);
				s.bankOpen = bankWidget != null && !bankWidget.isHidden();
				s.bankKnown = s.bankOpen && bankContainer != null;
				s.shopOpen = Rs2Shop.isOpen();
				Widget[] roots = c.getWidgetRoots();
				if (roots != null) {
					for (Widget root : roots) {
						if (root != null && !root.isHidden()) s.visibleGroups.add(root.getId() >>> 16);
					}
				}
				s.amountPrompt = QuestLabUi.amountPromptOpen(c);
				s.geOffers.addAll(QuestLabGe.offers(c));
				s.geOpen = QuestLabGe.isOpen();
				if (s.bankKnown) {
					for (Item it : bankContainer.getItems()) {
						if (it != null && it.getId() > 0 && it.getQuantity() > 0) {
							s.bank.merge(it.getId(), it.getQuantity(), Integer::sum);
							if (!s.names.containsKey(it.getId())) {
								net.runelite.api.ItemComposition def = c.getItemDefinition(it.getId());
								s.names.put(it.getId(), def == null ? "" : def.getName());
							}
						}
					}
				}
				try {
			s.inDialogue = Rs2Dialogue.isInDialogue();
			s.continueVisible = Rs2Dialogue.hasContinue();
			String text = QuestLabDialogueService.dialogueText(c);
			s.dialogueText = text == null ? "" : strip(text);
			List<Widget> visible = Rs2Dialogue.hasSelectAnOption() ? Rs2Dialogue.getDialogueOptions() : null;
			if (visible != null) {
				for (Widget w : visible) {
					String t = w == null || w.isHidden() || w.getText() == null ? "" : strip(w.getText());
					if (!t.isEmpty()) {
						s.options.add(t);
					}
				}
			}
				s.dialogueAvailable = true;
				} catch (RuntimeException ignored) {
				}
				if (recorder != null) {
					QuestHelperQuest target = recorder.targetQuest();
					s.quest = target == null ? "" : target.getName();
					s.stage = QuestVarIndex.value(c, target);
				}
				return Boolean.TRUE;
			});
		} catch (RuntimeException ignored) {
		}
		return s;
	}

	static String strip(String s) {
		return s.replaceAll("<[^>]*>", "").replace('\u00a0', ' ').trim();
	}

	Map<String, Object> toMap() {
		Map<String, Object> m = new LinkedHashMap<>();
		m.put("loggedIn", loggedIn);
		m.put("tick", tick);
		m.put("tile", tile);
		m.put("quest", quest);
		m.put("questStage", stage);
		List<Map<String, Object>> inv = new ArrayList<>();
		for (Map.Entry<Integer, Integer> e : inventory.entrySet()) {
			Map<String, Object> row = new LinkedHashMap<>();
			row.put("id", e.getKey());
			row.put("name", names.getOrDefault(e.getKey(), ""));
			row.put("qty", e.getValue());
			inv.add(row);
		}
		m.put("inventory", inv);
		m.put("inventoryKnown", inventoryKnown);
		m.put("equipmentKnown", equipmentKnown);
		m.put("equipmentSlots", equipmentSlots);
		m.put("visibleGroups", visibleGroups);
		m.put("amountPrompt", amountPrompt);
		m.put("geOpen", geOpen);
		List<Map<String, Object>> ge = new ArrayList<>();
		for (QuestLabGe.Offer o : geOffers) ge.add(o.toMap());
		m.put("geOffers", ge);
		m.put("bankOpen", bankOpen);
		m.put("bankKnown", bankKnown);
		List<Map<String, Object>> bankItems = new ArrayList<>();
		for (Map.Entry<Integer, Integer> e : bank.entrySet()) {
			Map<String, Object> row = new LinkedHashMap<>();
			row.put("id", e.getKey());
			row.put("name", names.getOrDefault(e.getKey(), ""));
			row.put("qty", e.getValue());
			bankItems.add(row);
		}
		m.put("bank", bankItems);
		m.put("shopOpen", shopOpen);
		m.put("equipmentIds", new ArrayList<>(equipment));
		Map<String, Object> d = new LinkedHashMap<>();
		d.put("inDialogue", inDialogue);
		d.put("available", dialogueAvailable);
		d.put("continueVisible", continueVisible);
		d.put("text", dialogueText);
		d.put("visibleOptions", options);
		m.put("dialogue", d);
		m.put("animation", animation);
		m.put("interacting", interacting);
		m.put("hp", hp);
		return m;
	}
}
