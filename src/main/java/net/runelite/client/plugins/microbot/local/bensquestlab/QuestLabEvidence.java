package net.runelite.client.plugins.microbot.local.bensquestlab;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Judges an agent action from before/after state. A click being dispatched is never evidence by itself.
 *
 * <p>Only arrival at a requested walk destination can currently be verified. Other changes, including quest stage,
 * inventory and dialogue, are evidence to inspect, not proof that a particular action succeeded.
 */
final class QuestLabEvidence {
	private QuestLabEvidence() {
	}

	/**
	 * Jobs that return DONE only after polling the specific game state they were meant to change (a varp, the current
	 * world, the bank tab, inventory contents...). Anything else that ends without that observation is UNCONFIRMED or FAILED.
	 */
	static final java.util.Set<String> SELF_VERIFIED = java.util.Set.of("combat_attack", "combat_stop", "combat_style",
			"combat_auto_retaliate", "combat_special", "combat_fight", "consume", "run_toggle", "prayer_set", "prayer_quick",
			"prayer_off_all", "world_hop", "trade_request", "trade_offer", "trade_accept", "trade_decline", "ui_input_text",
			"camera_set", "camera_turn", "bank_tab", "bank_note_mode", "bank_placeholder_release", "preset_load", "skill_gather", "inventory_drag", "inventory_arrange");

	/** What a job was meant to do; enough to know which effect to look for. */
	static final class Expect {
		String kind = "";
		int itemId;
		int quantity;
		int targetItemId;
		int slot = -1;
		int price;
		int[] tile;
		int reach;

		Expect(String kind) {
			this.kind = kind == null ? "" : kind;
		}
	}

	static final class Changes {
		boolean comparable;
		final List<String> summary = new ArrayList<>();
		final Map<Integer, Integer> inventoryDelta = new LinkedHashMap<>();
		final Map<Integer, Integer> bankDelta = new LinkedHashMap<>();
		int[] movedFrom;
		int[] movedTo;
		boolean moved;
		boolean planeChanged;
		boolean stageChanged;
		boolean stageAdvanced;
		boolean inventoryChanged;
		boolean bankChanged;
		boolean bankOpenChanged;
		boolean shopOpenChanged;
		boolean equipmentChanged;
		boolean equipmentRemovalConfirmed;
		boolean equipmentWearConfirmed;
		boolean interfaceChanged;
		boolean amountPromptClosed;
		List<QuestLabGe.Offer> geBefore = new ArrayList<>();
		List<QuestLabGe.Offer> geAfter = new ArrayList<>();
		int geOffersRemoved;
		boolean dialogueChanged;
		boolean animationStarted;
		boolean xpGained;

		boolean any() {
			return moved || planeChanged || stageChanged || inventoryChanged || bankChanged || bankOpenChanged || shopOpenChanged || equipmentChanged || dialogueChanged || interfaceChanged
					|| animationStarted || xpGained;
		}

		Map<String, Object> toMap() {
			Map<String, Object> m = new LinkedHashMap<>();
			m.put("summary", summary);
			m.put("comparable", comparable);
			m.put("moved", moved);
			m.put("planeChanged", planeChanged);
			m.put("questStageChanged", stageChanged);
			m.put("inventoryChanged", inventoryChanged);
			m.put("bankChanged", bankChanged);
			m.put("bankOpenChanged", bankOpenChanged);
			m.put("shopOpenChanged", shopOpenChanged);
			m.put("equipmentChanged", equipmentChanged);
			m.put("interfaceChanged", interfaceChanged);
			m.put("dialogueChanged", dialogueChanged);
			m.put("animationStarted", animationStarted);
			m.put("xpGained", xpGained);
			Map<String, Object> inv = new LinkedHashMap<>();
			for (Map.Entry<Integer, Integer> e : inventoryDelta.entrySet()) {
				inv.put(String.valueOf(e.getKey()), e.getValue());
			}
			m.put("inventoryDelta", inv);
			Map<String, Object> bank = new LinkedHashMap<>();
			for (Map.Entry<Integer, Integer> e : bankDelta.entrySet()) {
				bank.put(String.valueOf(e.getKey()), e.getValue());
			}
			m.put("bankDelta", bank);
			return m;
		}
	}

	static final class Verdict {
		final String outcome;
		final boolean verified;
		final String reason;

		Verdict(String outcome, boolean verified, String reason) {
			this.outcome = outcome;
			this.verified = verified;
			this.reason = reason;
		}
	}

	static Changes compare(QuestLabSnapshot a, QuestLabSnapshot b) {
		Changes c = new Changes();
		if (a == null || b == null || !a.loggedIn || !b.loggedIn) {
			c.summary.add("state unavailable (not logged in?)");
			return c;
		}
		c.comparable = true;
		if (a.tile != null && b.tile != null) {
			c.planeChanged = a.tile[2] != b.tile[2];
			c.moved = c.planeChanged || a.tile[0] != b.tile[0] || a.tile[1] != b.tile[1];
			if (c.moved) {
				c.movedFrom = a.tile;
				c.movedTo = b.tile;
				c.summary.add("moved " + tileText(a.tile) + " -> " + tileText(b.tile)
						+ (c.planeChanged ? " (floor changed)" : ""));
			}
		}
		if (a.stage >= 0 && b.stage >= 0 && a.stage != b.stage) {
			c.stageChanged = true;
			c.stageAdvanced = b.stage > a.stage;
			c.summary.add("quest stage " + a.stage + " -> " + b.stage);
		}
		for (Integer id : union(a.inventory.keySet(), b.inventory.keySet())) {
			int delta = b.inventory.getOrDefault(id, 0) - a.inventory.getOrDefault(id, 0);
			if (delta != 0) {
				c.inventoryDelta.put(id, delta);
				String name = b.names.getOrDefault(id, a.names.getOrDefault(id, "item " + id));
				c.summary.add((delta > 0 ? "+" : "") + delta + " " + name);
			}
		}
		c.inventoryChanged = !c.inventoryDelta.isEmpty();
		if (a.bankKnown && b.bankKnown) {
			for (Integer id : union(a.bank.keySet(), b.bank.keySet())) {
				int delta = b.bank.getOrDefault(id, 0) - a.bank.getOrDefault(id, 0);
				if (delta != 0) c.bankDelta.put(id, delta);
			}
			for (Map.Entry<Integer, Integer> e : c.bankDelta.entrySet()) {
				c.summary.add("bank " + e.getKey() + " " + (e.getValue() > 0 ? "+" : "") + e.getValue());
			}
			c.bankChanged = !c.bankDelta.isEmpty();
		}
		c.bankOpenChanged = a.bankOpen != b.bankOpen;
		if (c.bankOpenChanged) c.summary.add("bank " + (b.bankOpen ? "opened" : "closed"));
		c.shopOpenChanged = a.shopOpen != b.shopOpen;
		if (c.shopOpenChanged) c.summary.add("shop " + (b.shopOpen ? "opened" : "closed"));
		c.equipmentChanged = !a.equipment.equals(b.equipment);
		c.interfaceChanged = !a.visibleGroups.equals(b.visibleGroups);
		if (c.interfaceChanged) c.summary.add("interfaces " + a.visibleGroups + " -> " + b.visibleGroups);
		c.amountPromptClosed = a.amountPrompt && !b.amountPrompt;
		c.geBefore = a.geOffers;
		c.geAfter = b.geOffers;
		for (QuestLabGe.Offer o : a.geOffers) {
			if (b.geOffers.stream().noneMatch(x -> x.slot == o.slot)) c.geOffersRemoved++;
		}
		if (c.geOffersRemoved > 0) c.summary.add(c.geOffersRemoved + " GE slot(s) cleared");
		if (c.equipmentChanged) {
			c.summary.add("equipment changed");
		}
		c.dialogueChanged = a.inDialogue != b.inDialogue || a.continueVisible != b.continueVisible
				|| !a.options.equals(b.options) || !a.dialogueText.equals(b.dialogueText);
		if (c.dialogueChanged) {
			c.summary.add(b.inDialogue ? "dialogue now: " + shorten(b.dialogueText, b.options) : "dialogue closed");
		}
		c.animationStarted = b.animation != -1 && b.animation != a.animation;
		if (c.animationStarted) {
			c.summary.add("animation " + b.animation);
		}
		c.xpGained = a.xp >= 0 && b.xp > a.xp;
		if (c.xpGained) {
			c.summary.add("+" + (b.xp - a.xp) + " xp");
		}
		if (!c.any()) {
			c.summary.add("no observable change");
		}
		return c;
	}

	/** Evidence used by server-managed guided steps, never by generic event counters. */
	static boolean questStepConfirmed(QuestPlan.Action action, QuestLabSnapshot before, QuestLabSnapshot after, boolean guidanceAdvanced) {
		Changes changes = compare(before, after);
		if (!changes.comparable || action == null || before.quest.isBlank() || !before.quest.equals(after.quest)) return false;
		if (before.stage >= 0 && after.stage > before.stage) return true;
		boolean talk = ("NPC".equals(action.type) || "TALK".equals(action.type))
				&& (action.option == null || action.option.isBlank() || "Talk-to".equalsIgnoreCase(action.option));
		if (talk && !before.inDialogue && after.inDialogue && changes.dialogueChanged) return true;
		if ("PICKUP".equals(action.type) && before.inventoryKnown && after.inventoryKnown
				&& changes.inventoryDelta.getOrDefault(action.itemId, 0) > 0) return true;
		return guidanceAdvanced;
	}

	static boolean equipmentRemoved(QuestLabSnapshot before, QuestLabSnapshot after, Changes changes, int slot, int id) {
		return before != null && after != null && changes != null && changes.comparable
				&& before.equipmentKnown && after.equipmentKnown && before.inventoryKnown && after.inventoryKnown
				&& before.equipmentSlots.getOrDefault(slot, -1) == id
				&& after.equipmentSlots.getOrDefault(slot, -1) != id
				&& changes.inventoryDelta.getOrDefault(id, 0) > 0;
	}

	static boolean equipmentWorn(QuestLabSnapshot before, QuestLabSnapshot after, Changes changes, int id) {
		return before != null && after != null && changes != null && changes.comparable
				&& before.equipmentKnown && after.equipmentKnown && before.inventoryKnown && after.inventoryKnown
				&& !before.equipment.contains(id) && after.equipment.contains(id)
				&& changes.inventoryDelta.getOrDefault(id, 0) < 0;
	}

	/**
	 * @param scriptState what the executing code concluded: DONE, UNCONFIRMED, FAILED or CANCELLED
	 */
	static Verdict verdict(Expect expect, String scriptState, Changes c, QuestLabSnapshot after) {
		if ("CANCELLED".equals(scriptState)) {
			return new Verdict("CANCELLED", false, "cancelled before completion");
		}
		if ("FAILED".equals(scriptState)) {
			return new Verdict("FAILED", false, "the action could not be carried out");
		}
		if (c == null || !c.comparable || after == null || !after.loggedIn) {
			return new Verdict("NO_EFFECT", false, "game state unavailable after the action");
		}
		String kind = expect == null ? "" : expect.kind;
		if (SELF_VERIFIED.contains(kind) && "DONE".equals(scriptState)) {
			return new Verdict("EFFECT_CONFIRMED", true, "the job observed its own postcondition in game state before finishing");
		}
			switch (kind) {
			case "walk":
				if ("DONE".equals(scriptState) && expect.tile != null && after.tile != null && after.tile[2] == expect.tile[2]
						&& Math.max(Math.abs(after.tile[0] - expect.tile[0]), Math.abs(after.tile[1] - expect.tile[1]))
						<= Math.max(0, expect.reach)) {
					return new Verdict("EFFECT_CONFIRMED", true, "observed position is within " + Math.max(0, expect.reach) + " tile(s) of the target; route safety was not verified");
				}
				break;
			case "emote":
				if ("DONE".equals(scriptState) && (c.animationStarted || c.stageAdvanced)) {
					return new Verdict("EFFECT_CONFIRMED", true, "Mapped emote widget dispatched once and animation/quest progress observed; exclusive input causality is not proven");
				}
				break;
			case "bank_withdraw":
			case "bank_deposit": {
				int sign = "bank_withdraw".equals(kind) ? 1 : -1;
				int id = expect.itemId;
				int qty = expect.quantity;
				boolean inventoryMatches = c.inventoryDelta.getOrDefault(id, 0) == sign * qty;
				boolean bankMatches = c.bankDelta.getOrDefault(id, 0) == -sign * qty;
				if ("DONE".equals(scriptState) && inventoryMatches && bankMatches) {
					return new Verdict("EFFECT_CONFIRMED", true, "observed exact inventory and open-bank quantity deltas");
				}
				break;
			}
			case "bank_open":
				if ("DONE".equals(scriptState) && after.bankOpen) {
					return new Verdict("EFFECT_CONFIRMED", true, "bank interface is open");
				}
				break;
			case "bank_close":
				if ("DONE".equals(scriptState) && !after.bankOpen) {
					return new Verdict("EFFECT_CONFIRMED", true, "bank interface is closed");
				}
				break;
			case "shop_buy":
			case "shop_sell": {
				int sign = "shop_buy".equals(kind) ? 1 : -1;
				int itemDelta = c.inventoryDelta.getOrDefault(expect.itemId, 0);
				int coinDelta = c.inventoryDelta.getOrDefault(995, 0);
				if ("DONE".equals(scriptState) && itemDelta == sign * expect.quantity
						&& (sign > 0 ? coinDelta < 0 : coinDelta > 0)) {
					return new Verdict("EFFECT_CONFIRMED", true,
							"observed exact item quantity and coin direction; shop transaction causality is not exclusive");
				}
				break;
			}
			case "shop_close":
				if ("DONE".equals(scriptState) && !after.shopOpen) {
					return new Verdict("EFFECT_CONFIRMED", true, "shop interface is closed");
				}
				break;
			case "equipment_remove":
				if ("DONE".equals(scriptState) && c.equipmentRemovalConfirmed) {
					return new Verdict("EFFECT_CONFIRMED", true, "expected item left the specified equipment slot and increased in inventory; causality is not exclusive");
				}
				break;
			case "equipment_wear":
				if ("DONE".equals(scriptState) && c.equipmentWearConfirmed) {
					return new Verdict("EFFECT_CONFIRMED", true, "expected item appeared in equipment and decreased in inventory; causality is not exclusive");
				}
				break;
			case "ui_click":
			case "ui_close":
				if ("DONE".equals(scriptState) && (c.interfaceChanged || c.dialogueChanged)) {
					return new Verdict("EFFECT_CONFIRMED", true, "visible interface state changed after the input; check the resulting screen");
				}
				break;
			case "ui_input_number":
				if ("DONE".equals(scriptState) && c.amountPromptClosed) {
					return new Verdict("EFFECT_CONFIRMED", true, "amount prompt accepted the input and closed");
				}
				break;
			case "magic_cast":
				if ("DONE".equals(scriptState) && (c.xpGained || c.moved)) {
					return new Verdict("EFFECT_CONFIRMED", true, "experience gained or position changed after the cast");
				}
				break;
			case "skill_make":
				if ("DONE".equals(scriptState) && c.xpGained && c.inventoryChanged) {
					return new Verdict("EFFECT_CONFIRMED", true, "experience gained and inventory changed during production");
				}
				break;
			case "ge_open":
				if ("DONE".equals(scriptState) && after.geOpen) {
					return new Verdict("EFFECT_CONFIRMED", true, "Grand Exchange interface is open");
				}
				break;
			case "ge_buy":
			case "ge_sell":
				if ("DONE".equals(scriptState) && QuestLabGe.offerCreated(c.geBefore, c.geAfter, expect.itemId, expect.quantity,
						expect.price, "ge_buy".equals(kind))) {
					return new Verdict("EFFECT_CONFIRMED", true, "matching offer now exists in a GE slot; the trade is not complete until the offer fills and is collected");
				}
				break;
			case "ge_collect":
				if ("DONE".equals(scriptState) && c.geOffersRemoved > 0 && (c.inventoryChanged || c.bankChanged)) {
					return new Verdict("EFFECT_CONFIRMED", true, "GE slot(s) cleared and items or coins arrived");
				}
				break;
			case "ge_cancel": {
				int slot = expect.slot;
				boolean wasThere = c.geBefore.stream().anyMatch(o -> o.slot == slot && !o.state.startsWith("CANCELLED"));
				boolean nowCancelled = c.geAfter.stream().noneMatch(o -> o.slot == slot)
						|| c.geAfter.stream().anyMatch(o -> o.slot == slot && o.state.startsWith("CANCELLED"));
				if ("DONE".equals(scriptState) && wasThere && nowCancelled) {
					return new Verdict("EFFECT_CONFIRMED", true, "offer in slot " + slot + " is cancelled or cleared");
				}
				break;
			}
			case "bank_deposit_inventory":
				if ("DONE".equals(scriptState) && after.inventoryKnown && after.inventory.isEmpty() && c.bankChanged) {
					return new Verdict("EFFECT_CONFIRMED", true, "inventory is empty and the open bank changed");
				}
				break;
			default:
				break;
		}
		if (c.any()) {
			return new Verdict("EFFECT_OBSERVED", false,
					"something changed, but not specifically the intended effect; verify manually");
		}
		return new Verdict("NO_EFFECT", false, "nothing observable changed");
	}

	private static List<Integer> union(java.util.Set<Integer> a, java.util.Set<Integer> b) {
		java.util.LinkedHashSet<Integer> u = new java.util.LinkedHashSet<>(a);
		u.addAll(b);
		return new ArrayList<>(u);
	}

	private static String tileText(int[] t) {
		return t[0] + "," + t[1] + "," + t[2];
	}

	private static String shorten(String text, List<String> options) {
		if (!options.isEmpty()) {
			return "options " + options;
		}
		return text.length() > 80 ? text.substring(0, 77) + "..." : text;
	}
}
