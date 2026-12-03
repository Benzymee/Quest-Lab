package net.runelite.client.plugins.microbot.local.bensquestlab;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Supplier;
import net.runelite.api.Client;
import net.runelite.api.GameState;
import net.runelite.api.Item;
import net.runelite.api.ItemComposition;
import net.runelite.api.ItemContainer;
import net.runelite.api.NPC;
import net.runelite.api.NPCComposition;
import net.runelite.api.ObjectComposition;
import net.runelite.api.Player;
import net.runelite.api.Skill;
import net.runelite.api.coords.WorldPoint;
import net.runelite.client.plugins.microbot.Microbot;
import net.runelite.client.plugins.microbot.api.npc.models.Rs2NpcModel;
import net.runelite.client.plugins.microbot.api.tileobject.models.Rs2TileObjectModel;
import net.runelite.client.plugins.microbot.questhelper.QuestHelperPlugin;
import net.runelite.client.plugins.microbot.questhelper.questhelpers.QuestHelper;
import net.runelite.client.plugins.microbot.questhelper.questinfo.QuestHelperQuest;
import net.runelite.client.plugins.microbot.util.combat.Rs2Combat;
import net.runelite.client.plugins.microbot.util.bank.Rs2Bank;
import net.runelite.client.plugins.microbot.api.tileobject.Rs2BankObjects;
import net.runelite.client.plugins.microbot.util.dialogues.Rs2Dialogue;
import net.runelite.client.plugins.microbot.util.player.Rs2Player;
import net.runelite.client.plugins.microbot.util.walker.Rs2Walker;
import net.runelite.client.plugins.microbot.util.widget.Rs2Widget;
import net.runelite.client.plugins.microbot.util.shop.Rs2Shop;
import net.runelite.client.plugins.microbot.util.inventory.Rs2Inventory;
import net.runelite.client.plugins.microbot.shortestpath.Transport;

/**
 * Quest Lab's extended agent API (shared by the HTTP bridge and the MCP server). Everything an
 * agent needs to follow and drive a quest in one place:
 *
 * <ul>
 * <li><b>game/*</b> state, inventory, equipment, skills, nearby NPCs / objects / ground items with their
 *     menu actions, dialogue, varbits/varps, and a one-call {@code observe} snapshot;</li>
 * <li><b>qh/*</b> every Quest Helper quest with live state, the current step decoded (ids, tile, item
 *     requirements met/missing, dialogue choices, what Quest Lab would do), the side-panel sections,
 *     quest selection and the autopilot switch;</li>
 * <li><b>walk/*</b> web-walker path preview with transports, walking to tiles / the Quest Helper step /
 *     the wiki quest start, status and stop;</li>
 * <li><b>act/*</b> NPC, object, item, item-on-X, pickup, dig, dialogue and widget actions, and "do the
 *     current Quest Helper step", all queued as jobs on the script thread (antiban pacing, recorded
 *     mouse data, effect-checked, recorded in the timeline);</li>
 * <li><b>events?wait=MS</b> long-poll on the timeline.</li>
 * </ul>
 *
 * Reads are always allowed; anything that walks or clicks needs "Bridge/MCP may act in game".
 */
final class QuestLabApi {
	static final Object NOT_FOUND = new Object();

	private final BensQuestLabConfig config;
	private final QuestLabRecorder recorder;
	private final QuestLabReplayScript script;
	private final QuestLabIntegrations integrations;
	private final QuestWikiStore wiki;
	private final Supplier<String> guideLine;

	QuestLabApi(BensQuestLabConfig config, QuestLabRecorder recorder, QuestLabReplayScript script,
			QuestLabIntegrations integrations, QuestWikiStore wiki, Supplier<String> guideLine) {
		this.config = config;
		this.recorder = recorder;
		this.script = script;
		this.integrations = integrations;
		this.wiki = wiki;
		this.guideLine = guideLine;
		this.policy = new QuestLabPolicy(config);
		this.store = QuestLabStore.defaultStore();
		this.controls = new QuestLabControls(this, config, script, policy, store);
		if (script != null) {
			script.jobListener = this::logTransaction;
		}
	}

	private final QuestLabPolicy policy;
	private final QuestLabStore store;
	private final QuestLabControls controls;
	private volatile QuestLabInteraction interaction;

	QuestLabControls controls() {
		return controls;
	}

	void attachPlaystyle(QuestLabPlaystyle playstyle) {
		interaction = playstyle == null ? null : new QuestLabInteraction(this, playstyle, config);
	}

	private static final java.util.Set<String> TRANSACTION_KINDS = java.util.Set.of("shop_buy", "shop_sell", "ge_buy", "ge_sell",
			"ge_collect", "ge_cancel", "bank_withdraw", "bank_deposit", "bank_deposit_inventory", "trade_accept", "preset_load");

	private void logTransaction(QuestLabReplayScript.Job j) {
		if (!TRANSACTION_KINDS.contains(j.kind)) return;
		Map<String, Object> e = new LinkedHashMap<>();
		e.put("at", j.finishedAt);
		e.put("job", j.id);
		e.put("kind", j.kind);
		e.put("action", j.label);
		e.put("status", j.status);
		e.put("verified", j.verdict != null && j.verdict.verified);
		e.put("result", j.result);
		if (j.changes != null) {
			e.put("inventoryDelta", j.changes.inventoryDelta);
			e.put("bankDelta", j.changes.bankDelta);
		}
		store.logTransaction(e);
	}

	/** @return the response object, or {@link #NOT_FOUND} when the route is not one of ours */
	Object handle(String method, String path, Map<String, String> q, Map<String, Object> b) {
		String key = method + " " + path;
		switch (key) {
			// ── observation ─────────────────────────────────────────────────
			case "GET /questlab/observe":
				return observe(intArg(q, b, "radius", 10));
			case "GET /questlab/events":
				return recorder.await(longArg(q, b, "since", 0L), (int) Math.max(1, Math.min(500, longArg(q, b, "limit", 100L))),
						longArg(q, b, "wait", 0L));
			case "GET /questlab/game/state":
				return onClient(this::state);
			case "GET /questlab/game/inventory":
				return onClient(c -> container(c, QuestLabRecorder.INVENTORY));
			case "GET /questlab/game/equipment":
				return onClient(c -> container(c, QuestLabRecorder.EQUIPMENT));
			case "GET /questlab/game/skills":
				return onClient(this::skills);
			case "GET /questlab/game/npcs":
				return npcs(intArg(q, b, "radius", 15), str(q, b, "name"), intArg(q, b, "limit", 40));
			case "GET /questlab/game/objects":
				return objects(intArg(q, b, "radius", 12), str(q, b, "name"), intArg(q, b, "limit", 50));
			case "GET /questlab/game/ground-items":
				return groundItems(intArg(q, b, "radius", 15), intArg(q, b, "limit", 50));
			case "GET /questlab/game/dialogue":
				return dialogue();
			case "GET /questlab/game/dialogue-history":
				return QuestLabGameReads.history(recorder, "dialogue", intArg(q, b, "limit", 30));
			case "GET /questlab/game/chat":
				return QuestLabGameReads.history(recorder, "chat", intArg(q, b, "limit", 30));
			case "GET /questlab/game/bank":
				return QuestLabGameReads.bank(str(q, b, "filter"), intArg(q, b, "limit", 120));
			case "GET /questlab/game/widgets":
				return QuestLabGameReads.widgets(intArg(q, b, "group", -1), intArg(q, b, "depth", 3), intArg(q, b, "limit", 250));
			case "GET /questlab/game/shop":
				return QuestLabGameReads.shop();
			case "GET /questlab/game/collision":
				return QuestLabGameReads.collision(intArg(q, b, "radius", 8));
			case "GET /questlab/game/combat":
				return combat();

			// ── recording control and the emergency stop (never act in the game; always allowed) ──
			case "POST /questlab/record/pause":
				return recordPause(true);
			case "POST /questlab/record/resume":
				return recordPause(false);
			case "POST /questlab/record/snapshot":
				return recordSnapshot(str(q, b, "label"));
			case "POST /questlab/emergency-stop":
				return emergencyStop(str(q, b, "reason"));
			case "GET /questlab/game/varbit":
				return onClient(c -> one("varbit", intArg(q, b, "id", -1), c.getVarbitValue(intArg(q, b, "id", -1))));
			case "GET /questlab/game/varp":
				return onClient(c -> one("varp", intArg(q, b, "id", -1), c.getVarpValue(intArg(q, b, "id", -1))));

			// ── Quest Helper ────────────────────────────────────────────────
			case "GET /questlab/qh/quests":
				return qhQuests(str(q, b, "filter"));
			case "GET /questlab/qh/current":
				return qhCurrent();
			case "POST /questlab/qh/select":
				return needPermission(() -> {
					QuestHelperQuest quest = QuestVarIndex.find(str(q, b, "quest"));
					if (quest == null) {
						return msg(false, "unknown quest: " + str(q, b, "quest"));
					}
					if (supervisorRoutes != null) {
						return supervisorRoutes.select(q, b);
					}
					if (integrations == null) {
						return msg(false, "QUEST_HELPER_MISSING: Quest Helper integration is not available");
					}
					return msg(integrations.selectVerified(quest, 8_000), "selected " + quest.getName());
				});
			case "POST /questlab/qh/autopilot":
				return needPermission(() -> {
					if (script != null && script.automationActive) {
						return msg(false, "a Quest Lab run is driving; it manages the autopilot itself");
					}
					if (supervisorRoutes != null) {
						return supervisorRoutes.autopilot(q, b);
					}
					if (integrations == null) {
						return msg(false, "QUEST_HELPER_MISSING: Quest Helper integration is not available");
					}
					return integrations.setAutopilotVerified(boolArg(q, b, "on"), 5_000);
				});

			// ── web walker ──────────────────────────────────────────────────
			case "GET /questlab/walk/path":
				return walkPath(point(q, b));
			case "GET /questlab/walk/status":
				return walkStatus();
			case "POST /questlab/walk/to":
				return needAct(() -> {
					WorldPoint p = point(q, b);
					if (p == null) {
						return msg(false, "x, y (and plane) are required");
					}
					QuestPlan.Action a = walkAction(p, intArg(q, b, "distance", 2));
					return job("walk", "Walk to " + fmt(p), b, a, null);
				});
			case "POST /questlab/walk/qh-step":
				return needAct(() -> {
					WorldPoint p = recorder.qhStepTile();
					if (p == null) {
						return msg(false, "Quest Helper's current step has no tile");
					}
					return job("walk", "Walk to the Quest Helper step " + fmt(p), b, walkAction(p, 2), null);
				});
			case "POST /questlab/walk/quest-start":
				return needAct(() -> {
					String quest = str(q, b, "quest");
					QuestHelperQuest qq = QuestVarIndex.find(quest.isEmpty() ? recorder.qhQuestName() : quest);
					if (qq == null && recorder.targetQuest() != null) {
						qq = recorder.targetQuest();
					}
					QuestWikiInfo info = qq == null ? null : wiki.cached(qq.getName());
					if (info == null || info.startTile == null) {
						return msg(false, "no wiki start tile" + (qq == null ? " (no quest)" : " for " + qq.getName()));
					}
					WorldPoint p = new WorldPoint(info.startTile[0], info.startTile[1], info.startTile[2]);
					return job("walk", "Walk to the start of " + qq.getName(), b, walkAction(p, 4), null);
				});
			case "POST /questlab/walk/stop":
				return msg(true, "cancelled " + script.cancelJobs("walk/stop") + " job(s)");

			// ── actions ─────────────────────────────────────────────────────
			case "POST /questlab/act/npc":
				return needAct(() -> {
					QuestPlan.Action a = new QuestPlan.Action();
					a.type = "NPC";
					a.id = intArg(q, b, "id", -1);
					a.name = str(q, b, "name");
					a.option = str(q, b, "option");
					a.effect = str(q, b, "hint");
					a.tile = tileArg(q, b);
					if (a.id < 0 && a.name.isEmpty()) {
						return msg(false, "id or name is required");
					}
					return job("npc", (a.option.isEmpty() ? "Interact" : a.option) + " " + (a.name.isEmpty() ? "npc " + a.id : a.name), b, a, null);
				});
			case "POST /questlab/act/object":
				return needAct(() -> {
					QuestPlan.Action a = new QuestPlan.Action();
					a.type = "OBJECT";
					a.id = intArg(q, b, "id", -1);
					a.name = str(q, b, "name");
					a.option = str(q, b, "option");
					a.effect = str(q, b, "hint");
					a.tile = tileArg(q, b);
					if (a.id < 0 && a.name.isEmpty()) {
						return msg(false, "id or name is required");
					}
					return job("object", (a.option.isEmpty() ? "Use" : a.option) + " " + (a.name.isEmpty() ? "object " + a.id : a.name), b, a, null);
				});
			case "POST /questlab/act/item":
				return needAct(() -> {
					QuestPlan.Action a = new QuestPlan.Action();
					a.type = "ITEM";
					a.itemId = intArg(q, b, "id", -1);
					a.option = str(q, b, "option");
					a.effect = str(q, b, "hint");
					if (a.itemId <= 0) {
						return msg(false, "id (inventory item id) is required");
					}
					return job("item", (a.option.isEmpty() ? "Use" : a.option) + " item " + a.itemId, b, a, null);
				});
			case "POST /questlab/act/inventory-slot":
				return needAct(() -> {
					QuestPlan.Action a = new QuestPlan.Action();
					a.type = "INVENTORY_SLOT";
					a.slot = intArg(q, b, "slot", -1);
					a.itemId = intArg(q, b, "itemId", -1);
					a.option = str(q, b, "option").trim();
					if (a.slot < 0 || a.slot >= 28 || a.itemId <= 0 || a.option.isEmpty()) {
						return msg(false, "slot (0-27), expected itemId and option are required");
					}
					if ("drop".equalsIgnoreCase(a.option) || "destroy".equalsIgnoreCase(a.option)) {
						return msg(false, "drop and destroy are not supported by this tool");
					}
					return job("inventory_slot", a.option + " inventory slot " + a.slot, b, a, null);
				});
			case "POST /questlab/act/equipment-wear":
				return needAct(() -> {
					QuestPlan.Action a = new QuestPlan.Action();
					a.type = "EQUIPMENT_WEAR";
					a.slot = intArg(q, b, "slot", -1);
					a.itemId = intArg(q, b, "itemId", -1);
					if (a.slot < 0 || a.slot >= 28 || a.itemId <= 0) return msg(false, "inventory slot (0-27) and expected itemId are required");
					return job("equipment_wear", "Wear item from inventory slot " + a.slot, b, a, null);
				});
			case "POST /questlab/act/equipment-remove":
				return needAct(() -> {
					QuestPlan.Action a = new QuestPlan.Action();
					a.type = "EQUIPMENT_REMOVE";
					a.slot = intArg(q, b, "slot", -1);
					a.itemId = intArg(q, b, "itemId", -1);
					boolean validSlot = java.util.Arrays.stream(net.runelite.api.EquipmentInventorySlot.values())
							.anyMatch(s -> s.getSlotIdx() == a.slot);
					if (!validSlot || a.itemId <= 0) return msg(false, "valid equipment slot and expected itemId are required");
					return job("equipment_remove", "Remove equipment slot " + a.slot, b, a, null);
				});
			case "POST /questlab/act/use":
				return needAct(() -> {
					QuestPlan.Action a = new QuestPlan.Action();
					a.itemId = intArg(q, b, "itemId", -1);
					a.tile = tileArg(q, b);
					int npc = intArg(q, b, "npcId", -1);
					int obj = intArg(q, b, "objectId", -1);
					int item = intArg(q, b, "targetItemId", -1);
					if (a.itemId <= 0 || (npc < 0 && obj < 0 && item < 0)) {
						return msg(false, "itemId plus one of npcId / objectId / targetItemId is required");
					}
					if (npc >= 0) {
						a.type = "USE_ON_NPC";
						a.id = npc;
					} else if (obj >= 0) {
						a.type = "USE_ON_OBJECT";
						a.id = obj;
					} else {
						a.type = "USE_ON_ITEM";
						a.targetItemId = item;
					}
					return job("use", QuestLabAnalyzer.describe(a), b, a, null);
				});
			case "POST /questlab/act/pickup":
				return needAct(() -> {
					QuestPlan.Action a = new QuestPlan.Action();
					a.type = "PICKUP";
					a.itemId = intArg(q, b, "id", -1);
					a.tile = tileArg(q, b);
					if (a.itemId <= 0) {
						return msg(false, "id (ground item id) is required");
					}
					return job("pickup", "Pick up item " + a.itemId, b, a, null);
				});
			case "POST /questlab/act/dig":
				return needAct(() -> {
					QuestPlan.Action a = new QuestPlan.Action();
					a.type = "DIG";
					a.stand = tileArg(q, b);
					if (a.stand == null) {
						int[] p = recorder.position();
						a.stand = p;
					}
					return job("dig", "Dig at " + QuestLabAnalyzer.tileText(a.stand), b, a, null);
				});
			case "POST /questlab/act/widget":
				return needAct(() -> {
					QuestPlan.Action a = new QuestPlan.Action();
					a.type = "WIDGET";
					a.widgetId = intArg(q, b, "id", -1);
					if (a.widgetId <= 0) {
						return msg(false, "id (packed widget id) is required");
					}
					return job("widget", "Click widget " + a.widgetId, b, a, null);
				});
			case "POST /questlab/act/dialogue/continue":
				return needAct(() -> job("dialogue", "Continue dialogue", b, null, script::continueDialogue));
			case "POST /questlab/act/dialogue/choose":
				return needAct(() -> {
					String text = str(q, b, "text");
					int index = intArg(q, b, "index", -1);
					return job("dialogue", "Choose " + (text.isEmpty() ? "option " + index : "“" + text + "”"), b, null,
							() -> script.chooseDialogue(text, index));
				});
			case "POST /questlab/act/qh-step": {
				return needAct(() -> job("qh-step", "Do Quest Helper's current step", b, null,
						script::performQuestHelperStepOnce));
			}
			case "POST /questlab/act/cancel":
				return msg(true, "cancelled " + script.cancelJobs("act/cancel") + " job(s)");
			case "POST /questlab/bank/open":
				return needAct(() -> {
					if (QuestLabGameReads.bankPinVisible()) return msg(false, "BANK_PIN_REQUIRED: enter the PIN manually; Quest Lab will not enter credentials");
					Boolean selected = onClient(Client::isWidgetSelected);
					if (Boolean.TRUE.equals(selected)) return msg(false, "ITEM_SELECTED: clear the current item selection manually before opening the bank");
					return job("bank_open", "Open nearest bank object", b, null, bankOpenAction());
				});
			case "POST /questlab/bank/close":
				return needAct(() -> job("bank_close", "Close bank", b, null, bankCloseAction()));
			case "POST /questlab/bank/withdraw":
				return needAct(() -> bankTransaction(q, b, true));
			case "POST /questlab/bank/deposit":
				return needAct(() -> bankTransaction(q, b, false));
			case "POST /questlab/shop/buy":
				return needAct(() -> shopTransaction(q, b, true));
			case "POST /questlab/shop/sell":
				return needAct(() -> shopTransaction(q, b, false));
			case "POST /questlab/shop/close":
				return needAct(() -> {
					Boolean selected = onClient(Client::isWidgetSelected);
					if (Boolean.TRUE.equals(selected)) return msg(false, "ITEM_SELECTED: clear the current item selection manually before closing the shop");
					return job("shop_close", "Close shop", b, null, shopCloseAction());
				});
			case "POST /questlab/bank/withdraw-all":
				return needAct(() -> bankAll(q, b, true));
			case "POST /questlab/bank/deposit-all":
				return needAct(() -> bankAll(q, b, false));
			case "POST /questlab/bank/deposit-inventory":
				return needAct(() -> {
					if (QuestLabGameReads.bankPinVisible()) return msg(false, "USER_APPROVAL_REQUIRED: enter the bank PIN manually");
					if (!QuestLabGameReads.bankOpen()) return msg(false, "INTERFACE_NOT_OPEN: open the bank first");
					if (Rs2Inventory.isEmpty()) return msg(false, "INSUFFICIENT_ITEMS: inventory is already empty");
					if (Rs2Inventory.items().anyMatch(i -> policy.isProtected(i.getId()))) {
						return msg(false, "DANGEROUS_ACTION_BLOCKED: the inventory holds a protected item; deposit items individually");
					}
					return job("bank_deposit_inventory", "Deposit entire inventory", b, null, () ->
							QuestLabGameReads.bankOpen() && Rs2Bank.depositAll()
									? QuestLabReplayScript.Result.DONE : QuestLabReplayScript.Result.FAILED);
				});
			case "GET /questlab/ui/find": {
				String text = str(q, b, "text");
				String action = str(q, b, "action");
				if (text.isBlank() && action.isBlank()) return msg(false, "text and/or action is required");
				Map<String, Object> m = new LinkedHashMap<>();
				m.put("matches", uiFind(text, action, boolArg(q, b, "exact"), intArg(q, b, "group", -1)));
				m.put("amountPromptOpen", QuestLabUi.amountPromptOpen());
				return m;
			}
			case "POST /questlab/ui/click":
				return needAct(() -> uiClick(q, b));
			case "POST /questlab/ui/input-number":
				return needAct(() -> uiInputNumber(q, b));
			case "POST /questlab/ui/close":
				return needAct(() -> uiClose(b));
			case "GET /questlab/capabilities":
				return capabilities();
			case "POST /questlab/emote":
				return needAct(() -> {
					String name = str(q, b, "name");
					if (QuestLabEmote.resolve(name) == null) return msg(false, "UNSUPPORTED_EMOTE: no exact Quest Helper emote mapping");
					return job("emote", "Perform " + name, b, null, QuestLabEmote.action(name));
				});
			case "POST /questlab/dialogue/auto":
				return needAct(() -> {
					List<String> expected = new ArrayList<>();
					Object raw = arg(q, b, "expectedChoices");
					if (raw instanceof List) for (Object choice : (List<?>) raw) {
						if (!(choice instanceof String) || ((String) choice).length() > 200 || expected.size() >= 16) return msg(false, "INVALID_ARGUMENT: at most 16 expected choice strings, each <=200 characters");
						expected.add((String) choice);
					}
					return script.dialogueService.start(false, intArg(q, b, "timeout_ms", 180000), boolArg(q, b, "stop_at_choice"), expected);
				}, true);
			case "GET /questlab/dialogue/detailed":
				return script.dialogueService.detailed();
			case "GET /questlab/dialogue/auto-status":
				return script.dialogueService.status();
			case "GET /questlab/dialogue/transitions":
				return Map.of("transitions", script.dialogueService.engine.history(), "operation", script.dialogueService.engine.status());
			case "POST /questlab/dialogue/cancel":
			case "POST /questlab/input/release-all":
				if (script.managedQuestActive()) script.pause("Dialogue input cancelled by user");
				return script.dialogueService.cancel("Cancelled by user; release requested for Quest Lab-owned keys");
			case "GET /questlab/input/held-keys":
				return Map.of("heldKeys", script.dialogueService.engine.status().get("heldKeys"), "scope", "Quest Lab-owned inputs only", "maxHoldMs", QuestLabDialogueEngine.MAX_HOLD_MS);
			case "GET /questlab/input/focus":
				return script.dialogueService.focusStatus();
			case "POST /questlab/quest/run":
				return needAct(() -> script.startQuestRun(str(q, b, "quest"), str(q, b, "requestId")), true);
			case "GET /questlab/quest/status":
				return script.questStatus(str(q, b, "id"));
			case "POST /questlab/quest/stop":
				return script.stopQuestRun(str(q, b, "id"));
			case "POST /questlab/quest/pause":
				return script.pauseQuestRun(str(q, b, "id"));
			case "POST /questlab/quest/resume":
				return needAct(() -> script.resumeQuestRun(str(q, b, "id")), true);
			case "GET /questlab/account": {
				Map<String, Object> m = new LinkedHashMap<>(identityStatus.get());
				m.put("account", QuestLabPaths.account());
				m.put("dataFolder", QuestLabPaths.root().toString());
				m.put("plugin", BensQuestLabPlugin.version);
				return m;
			}
			case "GET /questlab/ge/status":
				return QuestLabGe.status();
			case "GET /questlab/ge/price": {
				int id = intArg(q, b, "itemId", -1);
				return id <= 0 ? msg(false, "itemId is required") : QuestLabGe.price(id);
			}
			case "POST /questlab/ge/open":
				return needAct(() -> {
					if (QuestLabGe.isOpen()) return msg(false, "ACTION_NO_EFFECT: the Grand Exchange is already open");
					return job("ge_open", "Open the Grand Exchange", b, null, () ->
							net.runelite.client.plugins.microbot.util.grandexchange.Rs2GrandExchange.openExchange()
									? QuestLabReplayScript.Result.DONE : QuestLabReplayScript.Result.FAILED);
				});
			case "POST /questlab/ge/buy":
				return needAct(() -> geOffer(q, b, true));
			case "POST /questlab/ge/sell":
				return needAct(() -> geOffer(q, b, false));
			case "POST /questlab/ge/collect":
				return needAct(() -> {
					if (!QuestLabGe.isOpen()) return msg(false, "INTERFACE_NOT_OPEN: open the Grand Exchange first");
					List<QuestLabGe.Offer> offers = onClient(QuestLabGe::offers);
					if (offers == null || offers.stream().noneMatch(o -> o.done > 0 || o.state.startsWith("CANCELLED"))) {
						return msg(false, "INSUFFICIENT_ITEMS: no offer has anything to collect");
					}
					boolean toBank = boolArg(q, b, "toBank");
					return job("ge_collect", "Collect GE offers to " + (toBank ? "bank" : "inventory"), b, null, () ->
							(toBank ? net.runelite.client.plugins.microbot.util.grandexchange.Rs2GrandExchange.collectAllToBank()
									: net.runelite.client.plugins.microbot.util.grandexchange.Rs2GrandExchange.collectAllToInventory())
									? QuestLabReplayScript.Result.DONE : QuestLabReplayScript.Result.FAILED);
				});
			case "POST /questlab/ge/cancel":
				return needAct(() -> {
					int slot = intArg(q, b, "slot", -1);
					if (!QuestLabGe.isOpen()) return msg(false, "INTERFACE_NOT_OPEN: open the Grand Exchange first");
					List<QuestLabGe.Offer> offers = onClient(QuestLabGe::offers);
					QuestLabGe.Offer o = offers == null ? null : offers.stream().filter(x -> x.slot == slot).findFirst().orElse(null);
					if (o == null || o.state.startsWith("CANCELLED") || o.state.equals("BOUGHT") || o.state.equals("SOLD")) {
						return msg(false, "TARGET_NOT_FOUND: slot " + slot + " has no active offer");
					}
					String name = onClient(c -> c.getItemDefinition(o.itemId).getName());
					QuestPlan.Action a = new QuestPlan.Action();
					a.slot = slot;
					a.itemId = o.itemId;
					return job("ge_cancel", "Cancel GE offer in slot " + slot + " (" + name + ")", b, a, () ->
							net.runelite.client.plugins.microbot.util.grandexchange.Rs2GrandExchange.abortOffer(name, false)
									? QuestLabReplayScript.Result.DONE : QuestLabReplayScript.Result.FAILED);
				});
			case "GET /questlab/jobs":
				return script.jobList(intArg(q, b, "limit", 30));
			case "POST /questlab/job/cancel": {
				String id = str(q, b, "id");
				return script.cancelJob(id, "cancelled by request")
						? msg(true, "cancelled " + id + "; already dispatched input cannot be undone")
						: msg(false, "job not found or already terminal");
			}
			case "GET /questlab/job": {
				QuestLabReplayScript.Job j = script.job(str(q, b, "id"));
				return j == null ? msg(false, "no such job") : j.toMap();
			}
			case "GET /questlab/job/wait": {
				Map<String, Object> result = script.awaitJob(str(q, b, "id"), longArg(q, b, "timeoutMs", 25_000));
				return result == null ? msg(false, "no such job") : result;
			}
			default: {
				Object r = controls.handle(method, path, q, b);
				QuestLabInteraction i = interaction;
				if (r == NOT_FOUND && i != null) {
					r = i.handle(method, path, q, b);
				}
				QuestLabSupervisorRoutes s = supervisorRoutes;
				return r == NOT_FOUND && s != null ? s.handle(method, path, q, b) : r;
			}
		}
	}

	/** Set by the plugin once the supervisor exists. */
	volatile QuestLabSupervisorRoutes supervisorRoutes;
	/** null when this caller may act; otherwise why another driver owns input (see {@link QuestLabDriverOwner}). */
	volatile Supplier<String> ownerGate = () -> null;
	/** Called by the emergency stop so the supervisor and the quest queue stop with everything else. */
	volatile java.util.function.Consumer<String> emergencyHook = why -> { };
	private static final ThreadLocal<Boolean> INTERNAL = ThreadLocal.withInitial(() -> Boolean.FALSE);

	/** Used by the supervisor's own recovery actions: same job machinery, identity guard and permissions, minus the owner gate. */
	Object internal(String method, String path, Map<String, String> q, Map<String, Object> b) {
		INTERNAL.set(Boolean.TRUE);
		try {
			return handle(method, path, q, b);
		} finally {
			INTERNAL.set(Boolean.FALSE);
		}
	}

	/** Permission and identity only: used by queue and supervisor routes, which arbitrate driver ownership themselves. */
	Object needPermission(Supplier<Object> action) {
		if (!config.allowBridgeAutomation()) {
			return msg(false, "'Bridge/MCP may act in game' is off in the Quest Lab settings (reads still work)");
		}
		String identityError = identityGuard.get();
		if (identityError != null) {
			Map<String, Object> m = msg(false, identityError);
			m.put("account", QuestLabPaths.account());
			return m;
		}
		return action.get();
	}

	// ── observation ─────────────────────────────────────────────────────────

	Map<String, Object> observe(int radius) {
		Map<String, Object> m = new LinkedHashMap<>();
		m.put("state", onClient(this::state));
		m.put("inventory", onClient(c -> container(c, QuestLabRecorder.INVENTORY)));
		m.put("dialogue", dialogue());
		m.put("npcs", npcs(radius, "", 12));
		m.put("objects", objects(Math.min(radius, 8), "", 15));
		m.put("groundItems", groundItems(radius, 10));
		Map<String, Object> quest = new LinkedHashMap<>();
		QuestHelperQuest target = recorder.targetQuest();
		quest.put("quest", target == null ? "" : target.getName());
		quest.put("stage", recorder.targetStage());
		quest.put("questHelperStep", recorder.qhStepText());
		WorldPoint t = recorder.qhStepTile();
		quest.put("questHelperTile", t == null ? null : new int[]{t.getX(), t.getY(), t.getPlane()});
		quest.put("wikiGuideStep", guideLine.get());
		m.put("quest", quest);
		Map<String, Object> run = new LinkedHashMap<>();
		run.put("active", script.automationActive);
		run.put("mode", script.automationActive ? script.runMode.name() : "");
		run.put("paused", script.userPaused);
		run.put("status", script.status);
		run.put("jobs", script.jobList(5));
		m.put("run", run);
		m.put("recording", recorder.isRecording());
		m.put("lastEventSeq", recorder.eventCount());
		return m;
	}

	private Map<String, Object> state(Client c) {
		Map<String, Object> m = new LinkedHashMap<>();
		m.put("gameState", c.getGameState().name());
		m.put("world", c.getWorld());
		m.put("tick", c.getTickCount());
		Player me = c.getLocalPlayer();
		if (me == null || c.getGameState() != GameState.LOGGED_IN) {
			return m;
		}
		WorldPoint p = QuestLabRecorder.playerPoint(c);
		m.put("tile", p == null ? null : new int[]{p.getX(), p.getY(), p.getPlane()});
		m.put("region", p == null ? -1 : p.getRegionID());
		m.put("instance", c.isInInstancedRegion());
		m.put("combatLevel", me.getCombatLevel());
		m.put("hp", c.getBoostedSkillLevel(Skill.HITPOINTS) + "/" + c.getRealSkillLevel(Skill.HITPOINTS));
		m.put("prayer", c.getBoostedSkillLevel(Skill.PRAYER) + "/" + c.getRealSkillLevel(Skill.PRAYER));
		m.put("runEnergy", c.getEnergy() / 100);
		m.put("animation", me.getAnimation());
		m.put("interacting", me.getInteracting() == null ? "" : me.getInteracting().getName());
		m.put("moving", me.getPoseAnimation() != me.getIdlePoseAnimation());
		m.put("inDialogue", !recorder.lastOptions().isEmpty() || Rs2Dialogue.hasContinue());
		return m;
	}

	private List<Map<String, Object>> container(Client c, int id) {
		List<Map<String, Object>> out = new ArrayList<>();
		ItemContainer ic = c.getItemContainer(id);
		if (ic == null) {
			return out;
		}
		Item[] items = ic.getItems();
		for (int slot = 0; slot < items.length; slot++) {
			Item it = items[slot];
			if (it == null || it.getId() <= 0) {
				continue;
			}
			Map<String, Object> m = new LinkedHashMap<>();
			m.put("slot", slot);
			m.put("id", it.getId());
			ItemComposition def = c.getItemDefinition(it.getId());
			m.put("name", def == null ? "" : def.getName());
			m.put("qty", it.getQuantity());
			if (def != null && id == QuestLabRecorder.INVENTORY) {
				m.put("actions", clean(def.getInventoryActions()));
			}
			out.add(m);
		}
		return out;
	}

	private Map<String, Object> skills(Client c) {
		Map<String, Object> out = new LinkedHashMap<>();
		for (Skill s : Skill.values()) {
			try {
				Map<String, Object> m = new LinkedHashMap<>();
				m.put("level", c.getRealSkillLevel(s));
				m.put("boosted", c.getBoostedSkillLevel(s));
				m.put("xp", c.getSkillExperience(s));
				out.put(s.getName(), m);
			} catch (RuntimeException ignored) {
			}
		}
		return out;
	}

	private List<Map<String, Object>> npcs(int radius, String name, int limit) {
		List<Rs2NpcModel> list;
		try {
			list = Microbot.getRs2NpcCache().query().within(Math.max(1, Math.min(radius, 40))).toList();
		} catch (RuntimeException e) {
			return new ArrayList<>();
		}
		String want = name == null ? "" : name.toLowerCase(Locale.ROOT);
		return onClient(c -> {
			List<Map<String, Object>> out = new ArrayList<>();
			WorldPoint me = QuestLabRecorder.playerPoint(c);
			for (Rs2NpcModel n : list) {
				NPC npc = n.getNpc();
				if (npc == null) {
					continue;
				}
				NPCComposition comp = npc.getTransformedComposition() != null ? npc.getTransformedComposition() : npc.getComposition();
				String nm = comp == null ? npc.getName() : comp.getName();
				if (nm == null || (!want.isEmpty() && !nm.toLowerCase(Locale.ROOT).contains(want))) {
					continue;
				}
				Map<String, Object> m = new LinkedHashMap<>();
				m.put("id", comp == null ? npc.getId() : comp.getId());
				m.put("name", nm);
				WorldPoint p = npc.getWorldLocation();
				m.put("tile", p == null ? null : new int[]{p.getX(), p.getY(), p.getPlane()});
				m.put("distance", me == null || p == null ? -1 : me.distanceTo2D(p));
				m.put("combatLevel", npc.getCombatLevel());
				m.put("actions", comp == null ? List.of() : clean(comp.getActions()));
				m.put("interactingWithYou", npc.getInteracting() == c.getLocalPlayer());
				out.add(m);
			}
			out.sort(Comparator.comparingInt(m -> (Integer) m.get("distance")));
			return out.size() > limit ? new ArrayList<>(out.subList(0, limit)) : out;
		});
	}

	private List<Map<String, Object>> objects(int radius, String name, int limit) {
		List<Rs2TileObjectModel> list;
		try {
			list = Microbot.getRs2TileObjectCache().query().within(Math.max(1, Math.min(radius, 30))).toList();
		} catch (RuntimeException e) {
			return new ArrayList<>();
		}
		String want = name == null ? "" : name.toLowerCase(Locale.ROOT);
		return onClient(c -> {
			List<Map<String, Object>> out = new ArrayList<>();
			WorldPoint me = QuestLabRecorder.playerPoint(c);
			for (Rs2TileObjectModel o : list) {
				ObjectComposition comp = o.getObjectComposition();
				if (comp != null && comp.getImpostorIds() != null && comp.getImpostor() != null) {
					comp = comp.getImpostor();
				}
				String nm = comp == null ? o.getName() : comp.getName();
				if (nm == null || "null".equals(nm) || (!want.isEmpty() && !nm.toLowerCase(Locale.ROOT).contains(want))) {
					continue;
				}
				List<String> actions = comp == null ? List.of() : clean(comp.getActions());
				if (want.isEmpty() && actions.isEmpty()) {
					continue; // scenery with no menu options is noise for an agent
				}
				Map<String, Object> m = new LinkedHashMap<>();
				m.put("id", o.getId());
				m.put("name", nm);
				WorldPoint p = o.getWorldLocation();
				m.put("tile", p == null ? null : new int[]{p.getX(), p.getY(), p.getPlane()});
				m.put("distance", me == null || p == null ? -1 : me.distanceTo2D(p));
				m.put("actions", actions);
				out.add(m);
			}
			out.sort(Comparator.comparingInt(m -> (Integer) m.get("distance")));
			return out.size() > limit ? new ArrayList<>(out.subList(0, limit)) : out;
		});
	}

	private List<Map<String, Object>> groundItems(int radius, int limit) {
		List<Map<String, Object>> out = new ArrayList<>();
		try {
			WorldPoint me = Rs2Player.getWorldLocation();
			for (Object o : Microbot.getRs2TileItemCache().query().within(Math.max(1, Math.min(radius, 30))).toList()) {
				net.runelite.client.plugins.microbot.api.IEntity e = (net.runelite.client.plugins.microbot.api.IEntity) o;
				Map<String, Object> m = new LinkedHashMap<>();
				m.put("id", e.getId());
				m.put("name", e.getName());
				WorldPoint p = e.getWorldLocation();
				m.put("tile", p == null ? null : new int[]{p.getX(), p.getY(), p.getPlane()});
				m.put("distance", me == null || p == null ? -1 : me.distanceTo2D(p));
				out.add(m);
			}
		} catch (RuntimeException ignored) {
		}
		out.sort(Comparator.comparingInt(m -> (Integer) m.get("distance")));
		return out.size() > limit ? new ArrayList<>(out.subList(0, limit)) : out;
	}

	private Map<String, Object> dialogue() {
		Map<String, Object> m = QuestLabGameReads.dialogue(recorder);
		QhStepReader.Guided g = onClient(QhStepReader::read);
		m.put("questHelperWants", g == null ? List.of() : g.dialogue);
		return m;
	}

	private Map<String, Object> combat() {
		Map<String, Object> m = new LinkedHashMap<>();
		try {
			m.put("inCombat", Rs2Combat.inCombat());
		} catch (RuntimeException ignored) {
		}
		Map<String, Object> self = onClient(c -> {
			Map<String, Object> s = new LinkedHashMap<>();
			Player me = c.getLocalPlayer();
			if (me == null || c.getGameState() != GameState.LOGGED_IN) {
				return s;
			}
			s.put("hp", c.getBoostedSkillLevel(Skill.HITPOINTS) + "/" + c.getRealSkillLevel(Skill.HITPOINTS));
			s.put("prayer", c.getBoostedSkillLevel(Skill.PRAYER) + "/" + c.getRealSkillLevel(Skill.PRAYER));
			s.put("animation", me.getAnimation());
			net.runelite.api.Actor t = me.getInteracting();
			if (t != null) {
				Map<String, Object> target = new LinkedHashMap<>();
				target.put("name", t.getName());
				target.put("healthRatio", t.getHealthRatio());
				target.put("healthScale", t.getHealthScale());
				WorldPoint tp = t.getWorldLocation();
				target.put("tile", tp == null ? null : new int[]{tp.getX(), tp.getY(), tp.getPlane()});
				s.put("target", target);
			}
			return s;
		});
		if (self != null) {
			m.putAll(self);
		}
		List<Map<String, Object>> attackers = new ArrayList<>();
		for (Map<String, Object> npc : npcs(20, "", 60)) {
			if (Boolean.TRUE.equals(npc.get("interactingWithYou"))) {
				attackers.add(npc);
			}
		}
		m.put("npcsInteractingWithYou", attackers);
		return m;
	}

	// ── recording control / emergency stop ──────────────────────────────────

	private Object recordPause(boolean pause) {
		if (!recorder.isRecording()) {
			return msg(false, "not recording");
		}
		recorder.setPaused(pause);
		return msg(true, pause ? "recording paused" : "recording resumed");
	}

	private Object recordSnapshot(String label) {
		QuestLabSnapshot snap = QuestLabSnapshot.capture(recorder);
		Map<String, Object> state = snap.toMap();
		state.put("questHelperStep", recorder.qhStepText());
		boolean recorded = recorder.isRecording() && !recorder.isPaused();
		if (recorded) {
			Map<String, Object> fields = new LinkedHashMap<>();
			fields.put("label", label == null || label.isBlank() ? "snapshot" : label.trim());
			fields.put("state", state);
			recorder.custom("snapshot", fields);
		}
		Map<String, Object> out = new LinkedHashMap<>();
		out.put("success", true);
		out.put("recorded", recorded);
		out.put("snapshot", state);
		if (!recorded) {
			out.put("note", recorder.isRecording() ? "recording is paused, so the snapshot was not written"
					: "not recording, so the snapshot was returned but not written");
		}
		return out;
	}

	/** Stops everything Quest Lab is doing; allowed even with action permission off because it only reduces activity. */
	private Object emergencyStop(String reason) {
		String why = reason == null || reason.isBlank() ? "emergency stop" : "emergency stop: " + reason.trim();
		try {
			emergencyHook.accept(why);
		} catch (RuntimeException ignored) {
			// The stop below must happen even if the supervisor hook fails.
		}
		script.clearPendingControls();
		int cancelled = script.cancelJobs(why);
		boolean runWasActive = script.automationActive;
		if (runWasActive) {
			script.stopAutomation(why);
		}
		boolean autopilotWasOn = false;
		boolean autopilotOffRequested = false;
		try {
			autopilotWasOn = integrations.questHelperAutopilot();
			if (autopilotWasOn) {
				integrations.setQuestHelperAutopilot(false);
				autopilotOffRequested = true;
			}
		} catch (RuntimeException ignored) {
		}
		try {
			Rs2Walker.clearWalkingRoute("Bens Quest Lab emergency stop");
		} catch (RuntimeException ignored) {
		}
		if (recorder.isRecording()) {
			recorder.marker("IMPORTANT", why);
		}
		Map<String, Object> out = new LinkedHashMap<>();
		out.put("success", true);
		out.put("cancelledJobs", cancelled);
		out.put("runStopped", runWasActive);
		out.put("questHelperAutopilotWasOn", autopilotWasOn);
		out.put("questHelperAutopilotOffRequested", autopilotOffRequested);
		out.put("message", "Stop requested. In-flight clicks cannot be undone; walker and Quest Helper state must be checked manually.");
		return out;
	}

	// ── Quest Helper ────────────────────────────────────────────────────────

	private List<Map<String, Object>> qhQuests(String filter) {
		List<Map<String, Object>> all = onClient(QhStepReader::quests);
		if (all == null) {
			return new ArrayList<>();
		}
		String f = filter == null ? "" : filter.toLowerCase(Locale.ROOT);
		List<Map<String, Object>> out = new ArrayList<>();
		for (Map<String, Object> m : all) {
			String name = String.valueOf(m.get("name"));
			String state = String.valueOf(m.get("state"));
			if (!f.isEmpty() && !name.toLowerCase(Locale.ROOT).contains(f) && !state.equalsIgnoreCase(f)) {
				continue;
			}
			m.put("wikiCached", wiki.cached(name) != null);
			out.add(m);
		}
		return out;
	}

	private Map<String, Object> qhCurrent() {
		Map<String, Object> m = new LinkedHashMap<>();
		m.put("questHelperActive", integrations.questHelperActive());
		m.put("autopilot", integrations.questHelperAutopilot());
		m.put("autopilotState", integrations.autopilotState());
		QhStepReader.Guided g = onClient(QhStepReader::read);
		if (g == null) {
			m.put("selected", false);
			return m;
		}
		m.put("selected", true);
		m.put("quest", g.quest);
		m.put("step", g.text);
		m.put("stepClass", g.stepClass);
		m.put("tile", g.tile);
		m.put("dialogueChoices", g.dialogue);
		m.put("requirements", g.requirements);
		m.put("missingItems", g.missingItems);
		m.put("questLabAction", g.action == null ? null : QuestLabAnalyzer.describe(g.action));
		m.put("questLabCannot", g.action == null ? g.unsupportedReason : "");
		QuestHelperPlugin qh = QhStepReader.plugin();
		List<Map<String, Object>> panels = onClient(c -> {
			QuestHelper helper = qh == null ? null : qh.getSelectedQuest();
			return QhStepReader.panels(helper);
		});
		m.put("panels", panels);
		QuestWikiInfo info = wiki.cached(g.quest);
		int match = QuestWikiStore.matchGuideStep(info, g.text);
		m.put("wikiGuideStep", match < 0 ? null : info.guide.get(match));
		return m;
	}

	// ── walker ──────────────────────────────────────────────────────────────

	private Map<String, Object> walkPath(WorldPoint target) {
		Map<String, Object> m = new LinkedHashMap<>();
		if (target == null) {
			m.put("error", "x, y (and plane) are required");
			return m;
		}
		m.put("target", new int[]{target.getX(), target.getY(), target.getPlane()});
		try {
			List<WorldPoint> path = Rs2Walker.getWalkPath(target);
			m.put("found", path != null && !path.isEmpty());
			if (path == null || path.isEmpty()) {
				m.put("routeStatus", "NO_ROUTE");
				m.put("note", "No route is available from the current live position. Do not guess a ladder or click an unrelated obstacle.");
				return m;
			}
			m.put("routeStatus", "ROUTE_FOUND");
			m.put("tiles", path.size());
			WorldPoint start = path.get(0);
			m.put("start", new int[]{start.getX(), start.getY(), start.getPlane()});
			WorldPoint end = path.get(path.size() - 1);
			m.put("end", new int[]{end.getX(), end.getY(), end.getPlane()});
			m.put("reachesTarget", end.distanceTo(target) <= 2);
			List<Transport> pathTransports = new ArrayList<>();
			try {
				pathTransports.addAll(Rs2Walker.getTransportsForPath(path, 0));
			} catch (RuntimeException ignored) {
			}
			List<String> transports = new ArrayList<>();
			List<Map<String, Object>> transportDetails = new ArrayList<>();
			for (Transport transport : pathTransports) {
				if (transport != null) {
					transports.add(String.valueOf(transport));
					transportDetails.add(transportSummary(transport));
				}
			}
			m.put("transports", transports);
			m.put("transportDetails", transportDetails);
			m.put("planeChanges", planeChanges(path));
			List<int[]> sample = new ArrayList<>();
			int step = Math.max(1, path.size() / 12);
			for (int i = 0; i < path.size(); i += step) {
				WorldPoint p = path.get(i);
				sample.add(new int[]{p.getX(), p.getY(), p.getPlane()});
			}
			m.put("waypoints", sample);
			m.put("navigationNote", "Use walk_to to let the web walker resolve mapped doors, stairs, ladders and transports. "
					+ "Plane changes in the route are explicit; do not separately click a guessed ladder. A route preview is not proof "
					+ "that the live interaction will succeed.");
		} catch (RuntimeException e) {
			m.put("error", e.getClass().getSimpleName() + ": " + e.getMessage());
		}
		return m;
	}

	static Map<String, Object> transportSummary(Transport t) {
		Map<String, Object> m = new LinkedHashMap<>();
		m.put("name", t.getName());
		m.put("action", t.getAction());
		m.put("objectId", t.getObjectId());
		m.put("displayInfo", t.getDisplayInfo());
		m.put("type", t.getType() == null ? "" : t.getType().name());
		m.put("origin", pointArray(t.getOrigin()));
		m.put("destination", pointArray(t.getDestination()));
		return m;
	}

	private static int[] pointArray(WorldPoint point) {
		return point == null ? null : new int[]{point.getX(), point.getY(), point.getPlane()};
	}

	static List<Map<String, Object>> planeChanges(List<WorldPoint> path) {
		List<Map<String, Object>> changes = new ArrayList<>();
		for (int i = 1; i < path.size(); i++) {
			WorldPoint from = path.get(i - 1);
			WorldPoint to = path.get(i);
			if (from.getPlane() != to.getPlane()) {
				Map<String, Object> change = new LinkedHashMap<>();
				change.put("pathIndex", i);
				change.put("from", pointArray(from));
				change.put("to", pointArray(to));
				changes.add(change);
			}
		}
		return changes;
	}

	private Map<String, Object> walkStatus() {
		Map<String, Object> m = new LinkedHashMap<>();
		try {
			WorldPoint t = Rs2Walker.getCurrentTarget();
			m.put("walking", t != null);
			m.put("target", t == null ? null : new int[]{t.getX(), t.getY(), t.getPlane()});
			m.put("lastClearReason", Rs2Walker.getLastRouteClearReason());
		} catch (RuntimeException ignored) {
		}
		m.put("moving", Rs2Player.isMoving());
		m.put("inCombat", Rs2Combat.inCombat());
		m.put("position", recorder.position());
		return m;
	}

	private static QuestPlan.Action walkAction(WorldPoint p, int distance) {
		QuestPlan.Action a = new QuestPlan.Action();
		a.type = "WALK";
		a.stand = new int[]{p.getX(), p.getY(), p.getPlane()};
		a.reach = Math.max(0, Math.min(distance, 20));
		return a;
	}

	// ── helpers ─────────────────────────────────────────────────────────────

	Object job(String kind, String label, Map<String, Object> params, QuestPlan.Action action,
			Supplier<QuestLabReplayScript.Result> custom) {
		QuestLabReplayScript.Job j = script.submit(kind, label, params, action, custom);
		if (j == null) {
			return msg(false, "job refused: Quest Helper autopilot or a Quest Lab run is active, or emergency stop is latched; restart the plugin after a stop");
		}
		Map<String, Object> m = j.toMap();
		m.put("success", true);
		m.put("hint", "poll GET /questlab/job?id=" + j.id + " until status is DONE, UNCONFIRMED, FAILED or CANCELLED. "
				+ "Trust only verified=true (outcome PROGRESS_CONFIRMED or EFFECT_CONFIRMED); see before/after/changes for the "
				+ "evidence. UNCONFIRMED needs manual inspection.");
		return m;
	}

	private Object bankTransaction(Map<String, String> q, Map<String, Object> b, boolean withdraw) {
		int id = intArg(q, b, "itemId", -1);
		int quantity = intArg(q, b, "quantity", -1);
		if (id <= 0 || quantity <= 0 || quantity > 2_000_000_000) {
			return msg(false, "itemId must be positive and quantity must be between 1 and 2000000000");
		}
		if (QuestLabGameReads.bankPinVisible()) {
			return msg(false, "BANK_PIN_REQUIRED: enter the PIN manually; Quest Lab will not enter credentials");
		}
		if (!QuestLabGameReads.bankOpen()) {
			return msg(false, "BANK_CLOSED: open the bank before requesting an item transfer");
		}
		if (withdraw) {
			int available = Rs2Bank.bankItems().stream().filter(item -> item.getId() == id)
					.mapToInt(item -> Math.max(0, item.getQuantity())).sum();
			if (available < quantity) {
				return msg(false, "MISSING_ITEM: bank currently shows " + available + " of item " + id);
			}
		} else if (policy.isProtected(id)) {
			return msg(false, "DANGEROUS_ACTION_BLOCKED: item " + id + " is protected");
		} else if (net.runelite.client.plugins.microbot.util.inventory.Rs2Inventory.itemQuantity(id) < quantity) {
			return msg(false, "MISSING_ITEM: inventory does not contain " + quantity + " of item " + id);
		}
		QuestPlan.Action action = new QuestPlan.Action();
		action.itemId = id;
		action.quantity = quantity;
		String kind = withdraw ? "bank_withdraw" : "bank_deposit";
		String label = (withdraw ? "Withdraw " : "Deposit ") + quantity + " of item " + id;
		return job(kind, label, b, action, () -> {
			if (QuestLabGameReads.bankPinVisible() || !QuestLabGameReads.bankOpen()) return QuestLabReplayScript.Result.FAILED;
			boolean issued = withdraw ? Rs2Bank.withdrawX(id, quantity) : Rs2Bank.depositX(id, quantity);
			return issued ? QuestLabReplayScript.Result.DONE : QuestLabReplayScript.Result.FAILED;
		});
	}

	private Object shopTransaction(Map<String, String> q, Map<String, Object> b, boolean buy) {
		int id = intArg(q, b, "itemId", -1);
		int quantity = intArg(q, b, "quantity", -1);
		int maxTotalCost = intArg(q, b, "maxTotalCost", -1);
		if (id <= 0 || id == 995 || quantity < 1 || quantity > 10_000) {
			return msg(false, "itemId must be positive (not coins); quantity must be 1-10000");
		}
		if (!Rs2Shop.isOpen()) return msg(false, "INTERFACE_NOT_OPEN: open the shop before requesting a transaction");
		if (buy) {
			int stock = QuestLabGameReads.shopStock(id);
			if (stock < quantity) return msg(false, "SHOP_OUT_OF_STOCK: shop shows " + Math.max(stock, 0) + " of item " + id);
			if (maxTotalCost == 0) return msg(false, "DANGEROUS_ACTION_BLOCKED: maxTotalCost is 0");
			if (Rs2Inventory.itemQuantity(995) <= 0) return msg(false, "INSUFFICIENT_COINS: no coins in inventory");
			long budget = policy.remainingBudget();
			if (budget <= 0) return msg(false, "SPENDING_LIMIT: the session spending limit is used up (Quest Lab settings)");
			maxTotalCost = (int) Math.min(Integer.MAX_VALUE, maxTotalCost > 0 ? Math.min(maxTotalCost, budget) : budget);
		} else if (policy.isProtected(id)) {
			return msg(false, "DANGEROUS_ACTION_BLOCKED: item " + id + " is protected");
		} else if (Rs2Inventory.itemQuantity(id) < quantity) {
			return msg(false, "INSUFFICIENT_ITEMS: inventory does not contain " + quantity + " of item " + id);
		}
		QuestPlan.Action action = new QuestPlan.Action();
		action.itemId = id;
		action.quantity = quantity;
		String kind = buy ? "shop_buy" : "shop_sell";
		String label = (buy ? "Buy " : "Sell ") + quantity + " of item " + id
				+ (buy && maxTotalCost > 0 ? " (limit " + maxTotalCost + " coins)" : "");
		return job(kind, label, b, action, new ShopChunker(id, quantity, buy, maxTotalCost));
	}

	/**
	 * Splits an exact shop quantity into the game's 50/10/5/1 buttons, one click per tick, waiting for each chunk to land
	 * before the next. With a spending limit, the first unit is bought alone to observe the live (possibly dynamic) price,
	 * and every later chunk must fit under the limit at the highest unit price seen so far plus 25%.
	 */
	final class ShopChunker implements Supplier<QuestLabReplayScript.Result> {
		private final int id;
		private final int quantity;
		private final boolean buy;
		private final int limit;
		private int startItems = -1;
		private int startCoins;
		private int target;
		private int chunk;
		private int coinsBeforeChunk;
		private int maxUnit;
		private int waitTicks;
		private boolean awaiting;

		ShopChunker(int id, int quantity, boolean buy, int limit) {
			this.id = id;
			this.quantity = quantity;
			this.buy = buy;
			this.limit = limit;
		}

		@Override
		public QuestLabReplayScript.Result get() {
			if (!Rs2Shop.isOpen()) {
				script.noteJob("INTERFACE_CHANGED: the shop closed during the transaction");
				return QuestLabReplayScript.Result.FAILED;
			}
			int items = Rs2Inventory.itemQuantity(id);
			int coins = Rs2Inventory.itemQuantity(995);
			if (startItems < 0) {
				startItems = items;
				startCoins = coins;
			}
			int moved = buy ? items - startItems : startItems - items;
			int spent = startCoins - coins;
			if (awaiting) {
				if (moved < target) {
					if (++waitTicks > 10) {
						script.noteJob("ACTION_UNCONFIRMED: chunk of " + chunk + " not observed; " + moved + "/" + quantity + " done");
						return QuestLabReplayScript.Result.UNCONFIRMED;
					}
					return QuestLabReplayScript.Result.WORKING;
				}
				awaiting = false;
				if (buy) policy.record(Math.max(0, coinsBeforeChunk - coins));
				if (buy && chunk > 0) maxUnit = Math.max(maxUnit, Math.max(0, coinsBeforeChunk - coins) / chunk);
			}
			if (moved == quantity) return QuestLabReplayScript.Result.DONE;
			if (moved > quantity) {
				script.noteJob("ACTION_UNCONFIRMED: moved " + moved + ", more than requested " + quantity);
				return QuestLabReplayScript.Result.UNCONFIRMED;
			}
			int next = largestChunk(quantity - moved);
			if (buy && limit > 0) {
				if (maxUnit == 0) next = 1;
				while (next > 1 && spent + (long) next * maxUnit * 5 / 4 > limit) next = smallerChunk(next);
				if (spent + (long) next * maxUnit > limit) {
					script.noteJob("SPENDING_LIMIT: stopped at " + moved + "/" + quantity + " after " + spent + " coins (limit " + limit + ")");
					return QuestLabReplayScript.Result.FAILED;
				}
			}
			if (buy && QuestLabGameReads.shopStock(id) < next) {
				script.noteJob("SHOP_OUT_OF_STOCK: stock ran out at " + moved + "/" + quantity);
				return QuestLabReplayScript.Result.FAILED;
			}
			boolean issued = buy ? Rs2Shop.buyItem(id, String.valueOf(next)) : Rs2Inventory.sellItem(id, String.valueOf(next));
			if (!issued) {
				script.noteJob("ACTION_NO_EFFECT: could not issue a " + (buy ? "buy" : "sell") + " of " + next);
				return QuestLabReplayScript.Result.FAILED;
			}
			chunk = next;
			target = moved + next;
			coinsBeforeChunk = coins;
			waitTicks = 0;
			awaiting = true;
			return QuestLabReplayScript.Result.WORKING;
		}
	}

	static int largestChunk(int remaining) {
		for (int c : new int[]{50, 10, 5, 1}) {
			if (c <= remaining) return c;
		}
		return 0;
	}

	static int smallerChunk(int chunk) {
		return chunk >= 50 ? 10 : chunk >= 10 ? 5 : 1;
	}

	private Object bankAll(Map<String, String> q, Map<String, Object> b, boolean withdraw) {
		int id = intArg(q, b, "itemId", -1);
		if (id <= 0) return msg(false, "itemId is required");
		if (QuestLabGameReads.bankPinVisible()) return msg(false, "USER_APPROVAL_REQUIRED: enter the bank PIN manually");
		if (!QuestLabGameReads.bankOpen()) return msg(false, "INTERFACE_NOT_OPEN: open the bank first");
		int have = withdraw ? Rs2Bank.bankItems().stream().filter(i -> i.getId() == id).mapToInt(i -> Math.max(0, i.getQuantity())).sum()
				: Rs2Inventory.itemQuantity(id);
		if (have <= 0) return msg(false, "INSUFFICIENT_ITEMS: none of item " + id + (withdraw ? " in the bank" : " in inventory"));
		if (!withdraw && policy.isProtected(id)) return msg(false, "DANGEROUS_ACTION_BLOCKED: item " + id + " is protected");
		QuestPlan.Action action = new QuestPlan.Action();
		action.itemId = id;
		action.quantity = have;
		String label = (withdraw ? "Withdraw all " : "Deposit all ") + "of item " + id + " (" + have + ")";
		return job(withdraw ? "bank_withdraw" : "bank_deposit", label, b, action, () -> {
			if (QuestLabGameReads.bankPinVisible() || !QuestLabGameReads.bankOpen()) return QuestLabReplayScript.Result.FAILED;
			return (withdraw ? Rs2Bank.withdrawAll(id) : Rs2Bank.depositAll(id))
					? QuestLabReplayScript.Result.DONE : QuestLabReplayScript.Result.FAILED;
		});
	}

	private Object uiClick(Map<String, String> q, Map<String, Object> b) {
		String text = str(q, b, "text");
		String action = str(q, b, "action");
		boolean exact = boolArg(q, b, "exact");
		int group = intArg(q, b, "group", -1);
		int pick = intArg(q, b, "match", -1);
		if (text.isBlank() && action.isBlank()) return msg(false, "text and/or action is required");
		if (group >= 0 && QuestLabUi.SOCIAL_GROUPS.contains(group)) return msg(false, "DANGEROUS_ACTION_BLOCKED: chat and social interfaces are not controllable");
		List<Map<String, Object>> found = uiFind(text, action, exact, group);
		if (found.isEmpty()) return msg(false, "TARGET_NOT_FOUND: no visible widget matches");
		if (pick < 0 && found.size() > 1) {
			Map<String, Object> m = msg(false, "INTERFACE_CHANGED: " + found.size() + " widgets match; pass match=<0-based index> or narrow with group/exact");
			m.put("matches", found);
			return m;
		}
		if (pick >= found.size()) return msg(false, "TARGET_NOT_FOUND: match index out of range");
		return job("ui_click", "Click widget “" + (text.isBlank() ? action : text) + "”", b, null, () -> {
			net.runelite.api.widgets.Widget w = Microbot.getClientThread().runOnClientThreadOptional(
					() -> QuestLabUi.resolve(Microbot.getClient(), text, action, exact, group, pick)).orElse(null);
			if (w == null) {
				script.noteJob("INTERFACE_CHANGED: the widget is gone or no longer unique");
				return QuestLabReplayScript.Result.FAILED;
			}
			if (action.isBlank()) {
				return Rs2Widget.clickWidget(w) ? QuestLabReplayScript.Result.DONE : QuestLabReplayScript.Result.FAILED;
			}
			// Invoke the named menu option, not the widget's default left-click.
			int op = QuestLabUi.opIndex(w.getActions(), action);
			if (op < 1) {
				script.noteJob("TARGET_NOT_FOUND: action '" + action + "' is no longer on the widget");
				return QuestLabReplayScript.Result.FAILED;
			}
			Microbot.doInvoke(new net.runelite.client.plugins.microbot.util.menu.NewMenuEntry()
					.option(action)
					.target("")
					.param0(w.getIndex())
					.param1(w.getId())
					.opcode((op > 5 ? net.runelite.api.MenuAction.CC_OP_LOW_PRIORITY : net.runelite.api.MenuAction.CC_OP).getId())
					.identifier(op)
					.itemId(w.getItemId()), w.getBounds());
			return QuestLabReplayScript.Result.DONE;
		});
	}

	private Object geOffer(Map<String, String> q, Map<String, Object> b, boolean buy) {
		int id = intArg(q, b, "itemId", -1);
		int quantity = intArg(q, b, "quantity", -1);
		int price = intArg(q, b, "unitPrice", -1);
		long maxTotal = longArg(q, b, "maxTotalCost", -1);
		if (id <= 0 || id == 995 || quantity < 1 || price < 1) return msg(false, "itemId, quantity and unitPrice must be positive");
		long total = (long) quantity * price;
		if (buy && (maxTotal < 1 || total > maxTotal)) {
			return msg(false, "SPENDING_LIMIT: maxTotalCost is required for buy offers and must cover " + total + " coins");
		}
		if (!QuestLabGe.isOpen()) return msg(false, "INTERFACE_NOT_OPEN: open the Grand Exchange first");
		List<QuestLabGe.Offer> offers = onClient(QuestLabGe::offers);
		if (offers == null) return msg(false, "STALE_STATE: could not read GE offers");
		if (offers.size() >= 8) return msg(false, "GE_OFFER_LIMIT: all offer slots are in use");
		if (QuestLabGe.hasOfferFor(offers, id)) {
			return msg(false, "DUPLICATE_OFFER: a slot already holds item " + id + "; check ge_status or collect/cancel it first");
		}
		if (buy && Rs2Inventory.itemQuantity(995) < total) return msg(false, "INSUFFICIENT_COINS: need " + total + " coins in inventory");
		if (!buy && policy.isProtected(id)) return msg(false, "DANGEROUS_ACTION_BLOCKED: item " + id + " is protected");
		if (buy && total > policy.remainingBudget()) {
			return msg(false, "SPENDING_LIMIT: " + total + " coins exceeds the remaining session budget of " + policy.remainingBudget());
		}
		if (!buy && Rs2Inventory.itemQuantity(id) < quantity) return msg(false, "INSUFFICIENT_ITEMS: inventory lacks " + quantity + " of item " + id);
		String name = onClient(c -> c.getItemDefinition(id).getName());
		if (name == null || name.isBlank() || "null".equalsIgnoreCase(name)) return msg(false, "TARGET_NOT_FOUND: unknown item " + id);
		QuestPlan.Action a = new QuestPlan.Action();
		a.itemId = id;
		a.quantity = quantity;
		a.price = price;
		String label = (buy ? "GE buy " : "GE sell ") + quantity + " " + name + " at " + price + " each";
		return job(buy ? "ge_buy" : "ge_sell", label, b, a, () -> {
			List<QuestLabGe.Offer> now = onClient(QuestLabGe::offers);
			if (now == null || QuestLabGe.hasOfferFor(now, id)) {
				script.noteJob("DUPLICATE_OFFER: an offer for this item appeared before submission");
				return QuestLabReplayScript.Result.FAILED;
			}
			// Reserve before the irreversible submit; a failed submit keeps the reservation (conservative).
			if (buy && !policy.reserve(total)) {
				script.noteJob("SPENDING_LIMIT: session budget no longer covers this offer");
				return QuestLabReplayScript.Result.FAILED;
			}
			boolean issued = buy
					? net.runelite.client.plugins.microbot.util.grandexchange.Rs2GrandExchange.buyItem(name, price, quantity)
					: net.runelite.client.plugins.microbot.util.grandexchange.Rs2GrandExchange.sellItem(name, quantity, price);
			// Never resubmit an offer: a false return may still have placed one.
			script.noteJob(issued ? "" : "client helper reported failure; check ge_status before any new offer");
			return issued ? QuestLabReplayScript.Result.DONE : QuestLabReplayScript.Result.UNCONFIRMED;
		});
	}

	private List<Map<String, Object>> uiFind(String text, String action, boolean exact, int group) {
		List<Map<String, Object>> out = onClient(c -> {
			List<Map<String, Object>> rows = new ArrayList<>();
			for (QuestLabUi.Match m : QuestLabUi.find(c, text, action, exact, group)) rows.add(m.toMap());
			return rows;
		});
		return out == null ? new ArrayList<>() : out;
	}

	private Object uiInputNumber(Map<String, String> q, Map<String, Object> b) {
		long value = longArg(q, b, "value", -1);
		if (value < 1 || value > Integer.MAX_VALUE) return msg(false, "value must be 1-2147483647");
		if (!QuestLabUi.amountPromptOpen()) return msg(false, "INTERFACE_NOT_OPEN: no 'Enter amount' prompt is open; Quest Lab types only into that prompt");
		return job("ui_input_number", "Enter amount " + value, b, null, () -> {
			if (!QuestLabUi.amountPromptOpen()) {
				script.noteJob("INTERFACE_CHANGED: the amount prompt closed before typing");
				return QuestLabReplayScript.Result.FAILED;
			}
			net.runelite.client.plugins.microbot.util.keyboard.Rs2Keyboard.typeString(String.valueOf(value));
			net.runelite.client.plugins.microbot.util.keyboard.Rs2Keyboard.enter();
			return QuestLabReplayScript.Result.DONE;
		});
	}

	private Object uiClose(Map<String, Object> b) {
		return job("ui_close", "Close the current interface (Escape)", b, null, () -> {
			net.runelite.client.plugins.microbot.util.keyboard.Rs2Keyboard.keyPress(java.awt.event.KeyEvent.VK_ESCAPE);
			return QuestLabReplayScript.Result.DONE;
		});
	}

	static Map<String, Object> capabilities() {
		Map<String, Object> m = new LinkedHashMap<>();
		m.put("plugin", BensQuestLabPlugin.version);
		m.put("automation", Map.of(
				"goal", "Full automation and fast, efficient quest completion",
				"preferredEntryPoint", "quest_run",
				"monitor", "quest_status",
				"cancel", "quest_stop",
				"routineApprovals", "No repeated per-step confirmation after objective authorization; server policy and client approvals still apply",
				"blockerRecovery", "Inspect and resolve known supported blockers with verified tools; stop the quest driver first and never blindly retry uncertain input",
				"coverage", "Guided supported steps, not universal quest-solving; preparation and recovery may need individual tools"));
		m.put("supported", List.of(
				"observation: state, inventory, equipment, skills, NPCs, objects, ground items, dialogue, bank, shop, widgets, varbits, Quest Helper, wiki",
				"navigation: web-walker to tiles / Quest Helper step / quest start (walker handles mapped doors, stairs and transports)",
				"interaction: NPC, object, item, item-on-target, pickup, dig, inventory slot, equipment wear/remove",
				"interface: ui_find, ui_click by text/action, ui_input_number (Enter amount prompt only), ui_close",
				"dialogue: continue, choose by text or index, with repeat guard",
				"bank: open, close, exact or all withdraw/deposit, deposit inventory",
				"grand exchange: status, wiki price, open, buy and sell offers with spending limit and duplicate guard, collect, cancel",
				"combat (switch): status, attack, fight loop with eat/stop thresholds, stop, style, auto retaliate, special; consume food/potions; run",
				"prayer: status, set one prayer, quick prayers, all off",
				"magic: status with castable spells, cast (self/teleport, on item, on NPC with combat switch)",
				"skills: progress with XP to next level, gathering loop, production (Make interface)",
				"worlds (switch): status, accessible world list, hop (PvP/high-risk/special worlds refused)",
				"trade and chat (switch): nearby players, trade request/offer/accept with exact expected offer, decline, public chat",
				"text: typing into titled chatbox prompts only",
				"camera: status, set yaw/pitch/zoom, reset, turn to NPC/object",
				"bank: tabs, note mode, placeholder release; presets save/load with verified steps",
				"agent state: task checkpoints, memory with verified flag and revision, transaction log, policy",
				"shop: inspect, exact-quantity buy/sell with spending limit, close",
				"jobs: status, wait, cancel one, cancel all, emergency stop",
				"persistent quests: quest_run, quest_status, quest_stop; guided supported steps only, durable progress, stop on blockers, no automatic restart/replay"));
		m.put("notSupported", List.of(
				"GE offer amendment (cancel then re-offer instead)", "autocast selection (use ui_click on the staff spell menu)",
				"minigame and boss strategy modules", "private/clan chat sending", "PvP, Wilderness combat and player-targeted spells (refused by design)",
				"bank tab moves, slot rearranging and the 'always placeholder' toggle (use ui_click)"));
		m.put("switches", List.of("Bridge/MCP may act in game", "Bridge/MCP may fight", "Bridge/MCP may hop worlds",
				"Bridge/MCP may trade and chat", "Protected item IDs", "Spending limit per session"));
		m.put("errorCodes", List.of("PERMISSION_DENIED", "INTERFACE_NOT_OPEN", "INTERFACE_CHANGED", "TARGET_NOT_FOUND",
				"INSUFFICIENT_COINS", "INSUFFICIENT_ITEMS", "GE_OFFER_LIMIT", "DUPLICATE_OFFER", "STALE_STATE", "SHOP_OUT_OF_STOCK", "SPENDING_LIMIT", "ACTION_NO_EFFECT",
				"ACTION_UNCONFIRMED", "DANGEROUS_ACTION_BLOCKED", "USER_APPROVAL_REQUIRED"));
		return m;
	}

	private Supplier<QuestLabReplayScript.Result> bankOpenAction() {
		java.util.concurrent.atomic.AtomicBoolean clickIssued = new java.util.concurrent.atomic.AtomicBoolean();
		return () -> {
			if (QuestLabGameReads.bankOpen()) return QuestLabReplayScript.Result.DONE;
			if (QuestLabGameReads.bankPinVisible() || clickIssued.get()) return clickIssued.get()
					? QuestLabReplayScript.Result.WORKING : QuestLabReplayScript.Result.FAILED;
			Rs2TileObjectModel bank = Rs2BankObjects.findBank(12);
			if (bank == null) return QuestLabReplayScript.Result.FAILED;
			String action = Rs2BankObjects.actionFor(bank, "Bank");
			if (action.isEmpty() || !bank.click(action)) return QuestLabReplayScript.Result.FAILED;
			clickIssued.set(true);
			return QuestLabReplayScript.Result.WORKING;
		};
	}

	private Supplier<QuestLabReplayScript.Result> bankCloseAction() {
		java.util.concurrent.atomic.AtomicBoolean clickIssued = new java.util.concurrent.atomic.AtomicBoolean();
		return () -> {
			if (!QuestLabGameReads.bankOpen()) return QuestLabReplayScript.Result.DONE;
			if (QuestLabGameReads.bankPinVisible()) return QuestLabReplayScript.Result.FAILED;
			if (clickIssued.get()) return QuestLabReplayScript.Result.WORKING;
			if (!Rs2Widget.clickChildWidget(786434, 11)) return QuestLabReplayScript.Result.FAILED;
			clickIssued.set(true);
			return QuestLabReplayScript.Result.WORKING;
		};
	}

	private Supplier<QuestLabReplayScript.Result> shopCloseAction() {
		java.util.concurrent.atomic.AtomicBoolean clickIssued = new java.util.concurrent.atomic.AtomicBoolean();
		return () -> {
			if (!Rs2Shop.isOpen()) return QuestLabReplayScript.Result.DONE;
			if (clickIssued.get()) return QuestLabReplayScript.Result.WORKING;
			if (!Rs2Widget.clickWidget(Rs2Shop.SHOP_CLOSE_BUTTON)) return QuestLabReplayScript.Result.FAILED;
			clickIssued.set(true);
			return QuestLabReplayScript.Result.WORKING;
		};
	}

	Object needAct(Supplier<Object> action) {
		return needAct(action, false);
	}

	private Object needAct(Supplier<Object> action, boolean questStart) {
		if (!config.allowBridgeAutomation()) {
			return msg(false, "'Bridge/MCP may act in game' is off in the Quest Lab settings (reads still work)");
		}
		String identityError = identityGuard.get();
		if (identityError != null) {
			Map<String, Object> m = msg(false, identityError);
			m.put("account", QuestLabPaths.account());
			return m;
		}
		if (!questStart && !INTERNAL.get()) {
			String gate = ownerGate.get();
			if (gate != null) {
				Map<String, Object> m = msg(false, gate);
				m.put("code", "DRIVER_BUSY");
				return m;
			}
		}
		if (!questStart && script != null && script.managedQuestActive()) {
			return msg(false, "QUEST_RUN_BUSY: quest_run owns the input driver; use quest_stop before individual actions");
		}
		if (!questStart && script != null && script.dialogueBusy()) return msg(false, "DIALOGUE_BUSY: cancel the dialogue input owner before other actions");
		return action.get();
	}

	/** null when the bound character is logged in on this client; set by the plugin. */
	volatile Supplier<String> identityGuard = () -> null;
	volatile Supplier<Map<String, Object>> identityStatus = () -> {
		Map<String, Object> m = new LinkedHashMap<>();
		m.put("account", QuestLabPaths.account());
		return m;
	};

	static Map<String, Object> msg(boolean ok, String message) {
		Map<String, Object> m = new LinkedHashMap<>();
		m.put("success", ok);
		m.put("message", message);
		return m;
	}

	private static Map<String, Object> one(String kind, int id, int value) {
		Map<String, Object> m = new LinkedHashMap<>();
		m.put(kind, id);
		m.put("value", value);
		return m;
	}

	static <T> T onClient(java.util.function.Function<Client, T> f) {
		return Microbot.getClientThread().runOnClientThreadOptional(() -> f.apply(Microbot.getClient())).orElse(null);
	}

	private static List<String> clean(String[] actions) {
		List<String> out = new ArrayList<>();
		if (actions != null) {
			for (String a : actions) {
				if (a != null && !a.isBlank()) {
					out.add(a);
				}
			}
		}
		return out;
	}

	static Object arg(Map<String, String> q, Map<String, Object> b, String key) {
		Object v = b == null ? null : b.get(key);
		return v != null ? v : q == null ? null : q.get(key);
	}

	static String str(Map<String, String> q, Map<String, Object> b, String key) {
		Object v = arg(q, b, key);
		return v == null ? "" : String.valueOf(v);
	}

	static boolean boolArg(Map<String, String> q, Map<String, Object> b, String key) {
		Object v = arg(q, b, key);
		return v instanceof Boolean ? (Boolean) v : "true".equalsIgnoreCase(String.valueOf(v).trim());
	}

	static int intArg(Map<String, String> q, Map<String, Object> b, String key, int fallback) {
		return (int) longArg(q, b, key, fallback);
	}

	static long longArg(Map<String, String> q, Map<String, Object> b, String key, long fallback) {
		Object v = arg(q, b, key);
		if (v instanceof Number) {
			return ((Number) v).longValue();
		}
		try {
			return v == null || String.valueOf(v).isBlank() ? fallback : (long) Double.parseDouble(String.valueOf(v).trim());
		} catch (NumberFormatException e) {
			return fallback;
		}
	}

	private static WorldPoint point(Map<String, String> q, Map<String, Object> b) {
		int x = intArg(q, b, "x", -1);
		int y = intArg(q, b, "y", -1);
		if (x < 0 || y < 0) {
			return null;
		}
		return new WorldPoint(x, y, intArg(q, b, "plane", 0));
	}

	private static int[] tileArg(Map<String, String> q, Map<String, Object> b) {
		WorldPoint p = point(q, b);
		return p == null ? null : new int[]{p.getX(), p.getY(), p.getPlane()};
	}

	private static String fmt(WorldPoint p) {
		return p.getX() + "," + p.getY() + "," + p.getPlane();
	}
}
