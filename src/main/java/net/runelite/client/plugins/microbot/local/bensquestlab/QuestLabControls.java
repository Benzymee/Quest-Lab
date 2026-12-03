package net.runelite.client.plugins.microbot.local.bensquestlab;

import static net.runelite.client.plugins.microbot.local.bensquestlab.QuestLabApi.boolArg;
import static net.runelite.client.plugins.microbot.local.bensquestlab.QuestLabApi.intArg;
import static net.runelite.client.plugins.microbot.local.bensquestlab.QuestLabApi.msg;
import static net.runelite.client.plugins.microbot.local.bensquestlab.QuestLabApi.onClient;
import static net.runelite.client.plugins.microbot.local.bensquestlab.QuestLabApi.str;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import net.runelite.api.Actor;
import net.runelite.api.Client;
import net.runelite.api.Experience;
import net.runelite.api.Item;
import net.runelite.api.ItemContainer;
import net.runelite.api.Player;
import net.runelite.api.Skill;
import net.runelite.api.TileObject;
import net.runelite.api.gameval.InterfaceID;
import net.runelite.api.gameval.VarClientID;
import net.runelite.api.widgets.Widget;
import net.runelite.api.widgets.WidgetInfo;
import net.runelite.client.plugins.microbot.Microbot;
import net.runelite.client.plugins.microbot.local.bensquestlab.QuestLabReplayScript.Result;
import net.runelite.client.plugins.microbot.util.bank.Rs2Bank;
import net.runelite.client.plugins.microbot.util.camera.Rs2Camera;
import net.runelite.client.plugins.microbot.util.combat.Rs2Combat;
import net.runelite.client.plugins.microbot.util.gameobject.Rs2GameObject;
import net.runelite.client.plugins.microbot.util.inventory.Rs2Inventory;
import net.runelite.client.plugins.microbot.util.inventory.Rs2ItemModel;
import net.runelite.client.plugins.microbot.util.keyboard.Rs2Keyboard;
import net.runelite.client.plugins.microbot.util.magic.Rs2Magic;
import net.runelite.client.plugins.microbot.util.magic.Rs2Spells;
import net.runelite.client.plugins.microbot.util.npc.Rs2Npc;
import net.runelite.client.plugins.microbot.util.npc.Rs2NpcModel;
import net.runelite.client.plugins.microbot.util.player.Rs2Player;
import net.runelite.client.plugins.microbot.util.player.Rs2Pvp;
import net.runelite.client.plugins.microbot.util.prayer.Rs2Prayer;
import net.runelite.client.plugins.microbot.util.prayer.Rs2PrayerEnum;
import net.runelite.client.plugins.microbot.util.walker.Rs2Walker;
import net.runelite.client.plugins.microbot.util.widget.Rs2Widget;
import net.runelite.client.plugins.microbot.util.world.Rs2WorldUtil;

/**
 * Combat, prayer, magic, consumables, world hopping, trading and chat, free-text input, camera, bank tabs/placeholders,
 * presets, skilling loops, task checkpoints, memory and the transaction log. Every game action is a queued job on the
 * shared script thread; each job returns DONE only after observing the specific state it was meant to change.
 */
final class QuestLabControls {
	private static final int TRADE_FIRST = 335;
	private static final int TRADE_SECOND = 334;
	private static final int TRADE_MINE = 90;
	private static final int TRADE_THEIRS = 90 | 0x8000;
	private static final int VARP_ATTACK_STYLE = 43;
	private static final int VARP_AUTO_RETALIATE = 172;
	private static final int VARP_SPECIAL = 301;
	private static final int VARP_POISON = 102;
	/** Letters, digits, spaces and a few punctuation marks: enough for searches and names, nothing that formats chat. */
	static final Pattern SAFE_TEXT = Pattern.compile("[A-Za-z0-9 '\\-.,!?()]{1,80}");

	private final QuestLabApi api;
	private final BensQuestLabConfig config;
	private final QuestLabReplayScript script;
	private final QuestLabPolicy policy;
	private final QuestLabStore store;
	private volatile long lastChatAt;

	QuestLabControls(QuestLabApi api, BensQuestLabConfig config, QuestLabReplayScript script, QuestLabPolicy policy, QuestLabStore store) {
		this.api = api;
		this.config = config;
		this.script = script;
		this.policy = policy;
		this.store = store;
	}

	Object handle(String method, String path, Map<String, String> q, Map<String, Object> b) {
		switch (method + " " + path) {
			// ── combat & health ─────────────────────────────────────────────
			case "GET /questlab/combat/status":
				return combatStatus();
			case "POST /questlab/combat/attack":
				return combat(() -> attack(q, b));
			case "POST /questlab/combat/stop":
				return api.needAct(() -> api.job("combat_stop", "Stop fighting", b, null, observe(
						() -> Rs2Walker.walkFastCanvas(Rs2Player.getWorldLocation()), () -> interacting() == null, 8, "stop")));
			case "POST /questlab/combat/style": {
				int style = intArg(q, b, "style", -1);
				if (style < 1 || style > 4) return msg(false, "style must be 1-4 (the attack style button, left to right, top to bottom)");
				WidgetInfo w = new WidgetInfo[]{WidgetInfo.COMBAT_STYLE_ONE, WidgetInfo.COMBAT_STYLE_TWO,
						WidgetInfo.COMBAT_STYLE_THREE, WidgetInfo.COMBAT_STYLE_FOUR}[style - 1];
				return api.needAct(() -> api.job("combat_style", "Set attack style " + style, b, null,
						observe(() -> Rs2Combat.setAttackStyle(w), () -> varp(VARP_ATTACK_STYLE) == style - 1, 6, "attack style")));
			}
			case "POST /questlab/combat/auto-retaliate": {
				boolean on = boolArg(q, b, "on");
				return api.needAct(() -> api.job("combat_auto_retaliate", "Auto retaliate " + (on ? "on" : "off"), b, null,
						observe(() -> Rs2Combat.setAutoRetaliate(on), () -> varp(VARP_AUTO_RETALIATE) == (on ? 0 : 1), 6, "auto retaliate")));
			}
			case "POST /questlab/combat/special": {
				boolean on = boolArg(q, b, "on");
				return combat(() -> api.job("combat_special", "Special attack " + (on ? "on" : "off"), b, null,
						observe(() -> Rs2Combat.setSpecState(on), () -> varp(VARP_SPECIAL) == (on ? 1 : 0), 6, "special attack")));
			}
			case "POST /questlab/combat/fight":
				return combat(() -> fight(q, b));
			case "POST /questlab/consume":
				return api.needAct(() -> consume(q, b));
			case "POST /questlab/run": {
				boolean on = boolArg(q, b, "on");
				return api.needAct(() -> api.job("run_toggle", "Run " + (on ? "on" : "off"), b, null,
						observe(() -> Rs2Player.toggleRunEnergy(on), () -> Rs2Player.isRunEnabled() == on, 6, "run")));
			}
			// ── prayer ──────────────────────────────────────────────────────
			case "GET /questlab/prayer/status":
				return prayerStatus();
			case "POST /questlab/prayer/set":
				return api.needAct(() -> prayerSet(q, b));
			case "POST /questlab/prayer/quick": {
				boolean on = boolArg(q, b, "on");
				return api.needAct(() -> api.job("prayer_quick", "Quick prayers " + (on ? "on" : "off"), b, null,
						observe(() -> Rs2Prayer.toggleQuickPrayer(on), () -> Rs2Prayer.isQuickPrayerEnabled() == on, 6, "quick prayers")));
			}
			case "POST /questlab/prayer/off-all":
				return api.needAct(() -> api.job("prayer_off_all", "Turn off all prayers", b, null, observe(() -> {
					Rs2Prayer.disableAllPrayers();
					return true;
				}, () -> activePrayers().isEmpty(), 6, "prayers off")));
			// ── magic ───────────────────────────────────────────────────────
			case "GET /questlab/magic/status":
				return magicStatus();
			case "POST /questlab/magic/cast":
				return api.needAct(() -> cast(q, b));
			// ── skills ──────────────────────────────────────────────────────
			case "GET /questlab/skills/progress":
				return skillProgress();
			case "POST /questlab/skill/gather":
				return api.needAct(() -> gather(q, b));
			case "POST /questlab/skill/make":
				return api.needAct(() -> make(q, b));
			// ── worlds ──────────────────────────────────────────────────────
			case "GET /questlab/world/status":
				return worldStatus(boolArg(q, b, "list"));
			case "POST /questlab/world/hop":
				return hopGate(() -> hop(q, b));
			// ── trading & chat ──────────────────────────────────────────────
			case "GET /questlab/players":
				return social(this::players);
			case "GET /questlab/trade/status":
				return tradeStatus();
			case "POST /questlab/trade/request":
				return social(() -> tradeRequest(q, b));
			case "POST /questlab/trade/offer":
				return social(() -> tradeOffer(q, b));
			case "POST /questlab/trade/accept":
				return social(() -> tradeAccept(q, b));
			case "POST /questlab/trade/decline":
				return api.needAct(() -> api.job("trade_decline", "Decline trade", b, null, observe(
						() -> clickText("Decline"), () -> tradeScreen() == 0, 8, "trade closed")));
			case "POST /questlab/chat/send":
				return social(() -> chat(q, b));
			// ── free text ───────────────────────────────────────────────────
			case "POST /questlab/ui/input-text":
				return api.needAct(() -> inputText(q, b));
			// ── camera ──────────────────────────────────────────────────────
			case "GET /questlab/camera":
				return camera();
			case "POST /questlab/camera/set":
				return api.needAct(() -> cameraSet(q, b));
			case "POST /questlab/camera/turn-to":
				return api.needAct(() -> cameraTurn(q, b));
			// ── bank extras & presets ───────────────────────────────────────
			case "POST /questlab/bank/tab":
				return api.needAct(() -> bankTab(q, b));
			case "POST /questlab/bank/note-mode": {
				boolean noted = boolArg(q, b, "noted");
				return api.needAct(() -> {
					if (!QuestLabGameReads.bankOpen()) return msg(false, "INTERFACE_NOT_OPEN: open the bank first");
					return api.job("bank_note_mode", "Withdraw as " + (noted ? "notes" : "items"), b, null, observe(
							() -> noted ? Rs2Bank.setWithdrawAsNote() : Rs2Bank.setWithdrawAsItem(), () -> Rs2Bank.isWithdrawAs(noted), 6, "note mode"));
				});
			}
			case "POST /questlab/bank/placeholder-release":
				return api.needAct(() -> releasePlaceholder(q, b));
			case "POST /questlab/preset/save":
				return presetSave(q, b);
			case "GET /questlab/presets":
				return store.presets();
			case "POST /questlab/preset/load":
				return api.needAct(() -> presetLoad(q, b));
			// ── tasks, memory, transactions ─────────────────────────────────
			case "POST /questlab/task/checkpoint":
				return taskCheckpoint(q, b);
			case "GET /questlab/task":
				return taskGet(q, b);
			case "POST /questlab/task/clear": {
				String task = str(q, b, "task");
				return store.clearTask(task) ? msg(true, "cleared " + task) : msg(false, "TARGET_NOT_FOUND: no such task");
			}
			case "POST /questlab/memory/save":
				return memorySave(q, b);
			case "GET /questlab/memory":
				return store.recall(str(q, b, "query"), revision(), intArg(q, b, "limit", 30));
			case "POST /questlab/memory/forget": {
				String id = str(q, b, "id");
				return store.forget(id) ? msg(true, "invalidated " + id) : msg(false, "TARGET_NOT_FOUND: no such memory");
			}
			case "GET /questlab/transactions": {
				Map<String, Object> m = new LinkedHashMap<>();
				m.put("sessionSpent", policy.spent());
				m.put("sessionBudgetRemaining", policy.remainingBudget());
				m.put("entries", store.transactions(intArg(q, b, "limit", 50)));
				return m;
			}
			case "GET /questlab/policy": {
				Map<String, Object> m = new LinkedHashMap<>();
				m.put("actions", config.allowBridgeAutomation());
				m.put("combat", config.allowCombat());
				m.put("worldHop", config.allowWorldHop());
				m.put("tradeAndChat", config.allowSocial());
				m.put("protectedItems", policy.protectedIds());
				m.put("sessionSpendLimit", config.sessionSpendLimit());
				m.put("sessionSpent", policy.spent());
				return m;
			}
			default:
				return QuestLabApi.NOT_FOUND;
		}
	}

	// ── gates ───────────────────────────────────────────────────────────────

	private Object combat(Supplier<Object> action) {
		return api.needAct(() -> {
			if (!config.allowCombat()) return msg(false, "PERMISSION_DENIED: 'Bridge/MCP may fight' is off in Quest Lab settings");
			if (inWilderness()) return msg(false, "DANGEROUS_ACTION_BLOCKED: combat tools are refused in the Wilderness");
			return action.get();
		});
	}

	private Object hopGate(Supplier<Object> action) {
		return api.needAct(() -> config.allowWorldHop() ? action.get()
				: msg(false, "PERMISSION_DENIED: 'Bridge/MCP may hop worlds' is off in Quest Lab settings"));
	}

	private Object social(Supplier<Object> action) {
		return api.needAct(() -> config.allowSocial() ? action.get()
				: msg(false, "PERMISSION_DENIED: 'Bridge/MCP may trade and chat' is off in Quest Lab settings"));
	}

	/**
	 * Issue once, then poll until the postcondition holds. DONE only when observed; UNCONFIRMED when the input was sent
	 * but the state never changed (never blindly re-sent). Already-satisfied requests finish immediately.
	 */
	Supplier<Result> observe(BooleanSupplier issue, BooleanSupplier done, int maxTicks, String what) {
		int[] t = {-1};
		return () -> {
			if (done.getAsBoolean()) return Result.DONE;
			if (t[0] < 0) {
				if (!issue.getAsBoolean()) {
					script.noteJob("ACTION_NO_EFFECT: could not issue " + what);
					return Result.FAILED;
				}
				t[0] = 0;
				return Result.WORKING;
			}
			if (++t[0] > maxTicks) {
				script.noteJob("ACTION_UNCONFIRMED: " + what + " was not observed");
				return Result.UNCONFIRMED;
			}
			return Result.WORKING;
		};
	}

	/** Steps run in order, each issued once and awaited; any unobserved step stops the sequence as UNCONFIRMED. */
	static final class Step {
		final String name;
		final BooleanSupplier issue;
		final BooleanSupplier done;

		Step(String name, BooleanSupplier issue, BooleanSupplier done) {
			this.name = name;
			this.issue = issue;
			this.done = done;
		}
	}

	Supplier<Result> sequence(List<Step> steps, int ticksPerStep) {
		return new QuestLabReplayScript.LongRunningSupplier(steps.size() * (ticksPerStep + 2) + 10) {
			int index;
			int waited = -1;

			@Override
			public Result get() {
				while (index < steps.size() && waited < 0 && steps.get(index).done.getAsBoolean()) index++;
				if (index >= steps.size()) return Result.DONE;
				Step s = steps.get(index);
				if (waited < 0) {
					if (!s.issue.getAsBoolean()) {
						script.noteJob("ACTION_NO_EFFECT: step '" + s.name + "' could not be issued");
						return Result.UNCONFIRMED;
					}
					waited = 0;
					return Result.WORKING;
				}
				if (s.done.getAsBoolean()) {
					index++;
					waited = -1;
					return index >= steps.size() ? Result.DONE : Result.WORKING;
				}
				if (++waited > ticksPerStep) {
					script.noteJob("ACTION_UNCONFIRMED: step '" + s.name + "' (" + (index + 1) + "/" + steps.size() + ") not observed");
					return Result.UNCONFIRMED;
				}
				return Result.WORKING;
			}
		};
	}

	// ── combat ──────────────────────────────────────────────────────────────

	private Map<String, Object> combatStatus() {
		Map<String, Object> m = new LinkedHashMap<>();
		Map<String, Object> s = onClient(c -> {
			Map<String, Object> r = new LinkedHashMap<>();
			r.put("hp", c.getBoostedSkillLevel(Skill.HITPOINTS));
			r.put("maxHp", c.getRealSkillLevel(Skill.HITPOINTS));
			r.put("prayer", c.getBoostedSkillLevel(Skill.PRAYER));
			int poison = c.getVarpValue(VARP_POISON);
			r.put("poisoned", poison > 0 && poison < 1_000_000);
			r.put("venomed", poison >= 1_000_000);
			r.put("attackStyle", c.getVarpValue(VARP_ATTACK_STYLE) + 1);
			r.put("autoRetaliate", c.getVarpValue(VARP_AUTO_RETALIATE) == 0);
			r.put("specialActive", c.getVarpValue(VARP_SPECIAL) == 1);
			Player me = c.getLocalPlayer();
			Actor target = me == null ? null : me.getInteracting();
			if (target != null) {
				Map<String, Object> t = new LinkedHashMap<>();
				t.put("name", target.getName());
				t.put("combatLevel", target.getCombatLevel());
				t.put("healthRatio", target.getHealthRatio());
				t.put("healthScale", target.getHealthScale());
				t.put("dead", target.isDead());
				r.put("target", t);
			}
			return r;
		});
		if (s != null) m.putAll(s);
		m.put("inCombat", Rs2Combat.inCombat());
		m.put("specialEnergy", Rs2Combat.getSpecEnergy() / 10);
		m.put("runEnabled", Rs2Player.isRunEnabled());
		m.put("wilderness", inWilderness());
		m.put("multiCombat", Rs2Player.isInMulti());
		m.put("healthPercent", Rs2Player.getHealthPercentage());
		return m;
	}

	private Object attack(Map<String, String> q, Map<String, Object> b) {
		Rs2NpcModel npc = findNpc(q, b);
		if (npc == null) return msg(false, "TARGET_NOT_FOUND: no matching NPC nearby");
		String name = npc.getName();
		int index = npc.getIndex();
		return api.job("combat_attack", "Attack " + name, b, null, observe(() -> {
			Rs2NpcModel live = Rs2Npc.getNpcs(n -> n.getIndex() == index).findFirst().orElse(null);
			return live != null && Rs2Npc.attack(live);
		}, () -> {
			Actor t = interacting();
			return t instanceof net.runelite.api.NPC && ((net.runelite.api.NPC) t).getIndex() == index;
		}, 12, "attack on " + name));
	}

	private Object fight(Map<String, String> q, Map<String, Object> b) {
		int npcId = intArg(q, b, "npcId", -1);
		String name = str(q, b, "name");
		if (npcId <= 0 && name.isBlank()) return msg(false, "npcId or name is required");
		int kills = Math.max(1, Math.min(intArg(q, b, "kills", 1), 50));
		int eatBelow = Math.max(10, Math.min(intArg(q, b, "eatBelowPercent", 50), 90));
		int stopBelow = Math.max(5, Math.min(intArg(q, b, "stopBelowPercent", 25), eatBelow));
		String label = "Fight " + (name.isBlank() ? "npc " + npcId : name) + " x" + kills;
		return api.job("combat_fight", label, b, null, new QuestLabReplayScript.LongRunningSupplier(kills * 200 + 50) {
			int done;
			int targetIndex = -1;
			int idle;
			int eatCooldown;

			@Override
			public Result get() {
				if (inWilderness()) {
					script.noteJob("DANGEROUS_ACTION_BLOCKED: entered the Wilderness; stopped after " + done + " kill(s)");
					return Result.FAILED;
				}
				double hp = Rs2Player.getHealthPercentage();
				if (eatCooldown > 0) eatCooldown--;
				if (hp < eatBelow && eatCooldown == 0) {
					if (Rs2Player.useFood()) {
						eatCooldown = 3;
						return Result.WORKING;
					}
					if (hp < stopBelow) {
						script.noteJob("SAFETY_STOP: health " + (int) hp + "% and no food; stopped after " + done + " kill(s)");
						return Result.FAILED;
					}
				}
				if (targetIndex >= 0) {
					int idx = targetIndex;
					Rs2NpcModel t = Rs2Npc.getNpcs(n -> n.getIndex() == idx).findFirst().orElse(null);
					if (t == null || t.isDead() || t.getHealthRatio() == 0) {
						done++;
						targetIndex = -1;
						script.noteJob(done + "/" + kills + " kill(s)");
						if (done >= kills) return Result.DONE;
						return Result.WORKING;
					}
					Actor me = interacting();
					if (me == null && !Rs2Combat.inCombat() && ++idle > 8) {
						targetIndex = -1;
						idle = 0;
					}
					return Result.WORKING;
				}
				Rs2NpcModel next = Rs2Npc.getNpcs(n -> (npcId > 0 ? n.getId() == npcId : name.equalsIgnoreCase(n.getName()))
						&& !n.isDead() && (n.getInteracting() == null || n.getInteracting() == Microbot.getClient().getLocalPlayer()))
						.findFirst().orElse(null);
				if (next == null) {
					if (++idle > 20) {
						script.noteJob("TARGET_NOT_FOUND: no free target; " + done + "/" + kills + " kill(s)");
						return done > 0 ? Result.UNCONFIRMED : Result.FAILED;
					}
					return Result.WORKING;
				}
				idle = 0;
				if (Rs2Npc.attack(next)) targetIndex = next.getIndex();
				return Result.WORKING;
			}
		});
	}

	private Object consume(Map<String, String> q, Map<String, Object> b) {
		int id = intArg(q, b, "itemId", -1);
		if (id <= 0) return msg(false, "itemId is required");
		if (policy.isProtected(id)) return msg(false, "DANGEROUS_ACTION_BLOCKED: item " + id + " is protected");
		Rs2ItemModel item = Rs2Inventory.get(id);
		if (item == null) return msg(false, "INSUFFICIENT_ITEMS: item " + id + " is not in the inventory");
		String option = str(q, b, "option");
		if (option.isBlank()) {
			String[] actions = item.getInventoryActions();
			if (actions != null) {
				for (String a : actions) {
					if (a != null && (a.equalsIgnoreCase("Eat") || a.equalsIgnoreCase("Drink"))) option = a;
				}
			}
		}
		if (!option.equalsIgnoreCase("Eat") && !option.equalsIgnoreCase("Drink")) {
			return msg(false, "ACTION_NOT_SUPPORTED: item has no Eat or Drink option");
		}
		String opt = option;
		int before = Rs2Inventory.itemQuantity(id);
		return api.job("consume", opt + " " + item.getName(), b, null,
				observe(() -> Rs2Inventory.interact(id, opt), () -> Rs2Inventory.itemQuantity(id) < before, 6, opt));
	}

	// ── prayer ──────────────────────────────────────────────────────────────

	private Map<String, Object> prayerStatus() {
		Map<String, Object> m = new LinkedHashMap<>();
		int level = onClientInt(c -> c.getRealSkillLevel(Skill.PRAYER));
		m.put("points", Rs2Prayer.getPrayerPoints());
		m.put("level", level);
		m.put("quickPrayers", Rs2Prayer.isQuickPrayerEnabled());
		List<Map<String, Object>> rows = new ArrayList<>();
		for (Rs2PrayerEnum p : Rs2PrayerEnum.values()) {
			Map<String, Object> r = new LinkedHashMap<>();
			r.put("prayer", p.name());
			r.put("name", p.getName());
			r.put("level", p.getLevel());
			r.put("unlockedByLevel", level >= p.getLevel());
			r.put("active", Rs2Prayer.isPrayerActive(p));
			rows.add(r);
		}
		m.put("prayers", rows);
		m.put("note", "Some prayers also need a quest or unlock; level alone does not guarantee access.");
		return m;
	}

	private List<String> activePrayers() {
		List<String> out = new ArrayList<>();
		for (Rs2PrayerEnum p : Rs2PrayerEnum.values()) {
			if (Rs2Prayer.isPrayerActive(p)) out.add(p.name());
		}
		return out;
	}

	private Object prayerSet(Map<String, String> q, Map<String, Object> b) {
		Rs2PrayerEnum p = prayer(str(q, b, "prayer"));
		if (p == null) return msg(false, "TARGET_NOT_FOUND: unknown prayer; see prayer_status for names");
		boolean on = boolArg(q, b, "on");
		if (on && onClientInt(c -> c.getRealSkillLevel(Skill.PRAYER)) < p.getLevel()) {
			return msg(false, "REQUIREMENTS_NOT_MET: " + p.getName() + " needs Prayer " + p.getLevel());
		}
		if (on && Rs2Prayer.getPrayerPoints() <= 0) return msg(false, "REQUIREMENTS_NOT_MET: no prayer points");
		return api.job("prayer_set", p.getName() + (on ? " on" : " off"), b, null,
				observe(() -> Rs2Prayer.toggle(p, on), () -> Rs2Prayer.isPrayerActive(p) == on, 6, p.getName()));
	}

	static Rs2PrayerEnum prayer(String text) {
		if (text == null || text.isBlank()) return null;
		String want = text.trim().toLowerCase(Locale.ROOT).replace('_', ' ');
		for (Rs2PrayerEnum p : Rs2PrayerEnum.values()) {
			if (p.name().toLowerCase(Locale.ROOT).replace('_', ' ').equals(want) || p.getName().toLowerCase(Locale.ROOT).equals(want)) return p;
		}
		return null;
	}

	// ── magic ───────────────────────────────────────────────────────────────

	private Map<String, Object> magicStatus() {
		Map<String, Object> m = new LinkedHashMap<>();
		m.put("spellbook", String.valueOf(Rs2Magic.getSpellbook()));
		m.put("magicLevel", onClientInt(c -> c.getRealSkillLevel(Skill.MAGIC)));
		List<String> castable = new ArrayList<>();
		for (Rs2Spells s : Rs2Spells.values()) {
			try {
				if (Rs2Magic.quickCanCast(s)) castable.add(s.name());
			} catch (RuntimeException ignored) {
			}
		}
		m.put("castableNow", castable);
		m.put("note", "castableNow checks level, spellbook and runes (including staffs) as the client utility sees them.");
		return m;
	}

	private Object cast(Map<String, String> q, Map<String, Object> b) {
		Rs2Spells spell = spell(str(q, b, "spell"));
		if (spell == null) return msg(false, "TARGET_NOT_FOUND: unknown spell; use a name from magic_status");
		if (!Rs2Magic.quickCanCast(spell)) return msg(false, "REQUIREMENTS_NOT_MET: cannot cast " + spell.name() + " now (level, spellbook or runes)");
		int npcId = intArg(q, b, "npcId", -1);
		int itemId = intArg(q, b, "itemId", -1);
		if (npcId > 0) {
			if (!config.allowCombat()) return msg(false, "PERMISSION_DENIED: casting on NPCs needs 'Bridge/MCP may fight'");
			if (inWilderness()) return msg(false, "DANGEROUS_ACTION_BLOCKED: refused in the Wilderness");
			Rs2NpcModel npc = Rs2Npc.getNpc(npcId);
			if (npc == null) return msg(false, "TARGET_NOT_FOUND: NPC " + npcId + " is not nearby");
			return api.job("magic_cast", "Cast " + spell.name() + " on " + npc.getName(), b, null,
					() -> Rs2Magic.castOn(spell, npc) ? Result.DONE : Result.FAILED);
		}
		if (itemId > 0) {
			if (policy.isProtected(itemId)) return msg(false, "DANGEROUS_ACTION_BLOCKED: item " + itemId + " is protected");
			Rs2ItemModel item = Rs2Inventory.get(itemId);
			if (item == null) return msg(false, "INSUFFICIENT_ITEMS: item " + itemId + " is not in the inventory");
			return api.job("magic_cast", "Cast " + spell.name() + " on " + item.getName(), b, null, () -> {
				if (!Rs2Magic.cast(spell)) return Result.FAILED;
				if (!net.runelite.client.plugins.microbot.util.Global.sleepUntil(() -> Microbot.getClient().isWidgetSelected(), 2000)) {
					return Result.UNCONFIRMED;
				}
				return Rs2Inventory.interact(Rs2Inventory.get(itemId), "cast") ? Result.DONE : Result.UNCONFIRMED;
			});
		}
		return api.job("magic_cast", "Cast " + spell.name(), b, null, () -> Rs2Magic.cast(spell) ? Result.DONE : Result.FAILED);
	}

	static Rs2Spells spell(String text) {
		if (text == null || text.isBlank()) return null;
		String want = text.trim().toUpperCase(Locale.ROOT).replace(' ', '_').replace("'", "");
		for (Rs2Spells s : Rs2Spells.values()) {
			if (s.name().equals(want)) return s;
		}
		return null;
	}

	// ── skills ──────────────────────────────────────────────────────────────

	private Object skillProgress() {
		return onClient(c -> {
			List<Map<String, Object>> rows = new ArrayList<>();
			for (Skill s : Skill.values()) {
				if (s.name().equals("OVERALL")) continue;
				int level = c.getRealSkillLevel(s);
				int xp = c.getSkillExperience(s);
				Map<String, Object> r = new LinkedHashMap<>();
				r.put("skill", s.getName());
				r.put("level", level);
				r.put("boosted", c.getBoostedSkillLevel(s));
				r.put("xp", xp);
				r.put("virtualLevel", Experience.getLevelForXp(xp));
				r.put("xpToNext", level >= 99 ? 0 : Experience.getXpForLevel(level + 1) - xp);
				rows.add(r);
			}
			Map<String, Object> m = new LinkedHashMap<>();
			m.put("skills", rows);
			m.put("totalLevel", c.getTotalLevel());
			m.put("combatLevel", c.getLocalPlayer() == null ? -1 : c.getLocalPlayer().getCombatLevel());
			return m;
		});
	}

	private Object gather(Map<String, String> q, Map<String, Object> b) {
		int objectId = intArg(q, b, "objectId", -1);
		int npcId = intArg(q, b, "npcId", -1);
		String option = str(q, b, "option");
		if ((objectId <= 0) == (npcId <= 0) || option.isBlank()) {
			return msg(false, "exactly one of objectId or npcId, plus option (e.g. Chop down, Mine, Net), is required");
		}
		int targetItem = intArg(q, b, "untilItemId", -1);
		int targetCount = intArg(q, b, "untilCount", -1);
		Skill skill = skill(str(q, b, "skill"));
		int targetLevel = intArg(q, b, "untilLevel", -1);
		boolean stopWhenFull = !"false".equalsIgnoreCase(str(q, b, "stopWhenFull"));
		int maxActions = Math.max(1, Math.min(intArg(q, b, "maxActions", 100), 500));
		int startCount = targetItem > 0 ? Rs2Inventory.itemQuantity(targetItem) : 0;
		if (targetLevel > 0 && skill == null) return msg(false, "untilLevel needs skill");
		String label = "Gather: " + option + " " + (objectId > 0 ? "object " + objectId : "npc " + npcId);
		return api.job("skill_gather", label, b, null, new QuestLabReplayScript.LongRunningSupplier(maxActions * 40 + 50) {
			int actions;
			int idle;
			int missing;

			@Override
			public Result get() {
				if (Rs2Player.getHealthPercentage() < 40 || inWilderness()) {
					script.noteJob("SAFETY_STOP: low health or Wilderness after " + actions + " action(s)");
					return Result.FAILED;
				}
				if (targetItem > 0 && targetCount > 0 && Rs2Inventory.itemQuantity(targetItem) - startCount >= targetCount) {
					script.noteJob("target count reached after " + actions + " action(s)");
					return Result.DONE;
				}
				if (skill != null && targetLevel > 0 && onClientInt(c -> c.getRealSkillLevel(skill)) >= targetLevel) {
					script.noteJob("target level reached after " + actions + " action(s)");
					return Result.DONE;
				}
				if (stopWhenFull && Rs2Inventory.isFull()) {
					script.noteJob("inventory full after " + actions + " action(s)");
					return Result.DONE;
				}
				if (Rs2Player.isAnimating() || Rs2Player.isMoving()) {
					idle = 0;
					return Result.WORKING;
				}
				if (++idle < 2) return Result.WORKING;
				if (actions >= maxActions) {
					script.noteJob("maxActions (" + maxActions + ") reached");
					return Result.DONE;
				}
				boolean issued = objectId > 0 ? Rs2GameObject.interact(objectId, option)
						: Rs2Npc.getNpcs(n -> n.getId() == npcId).findFirst().map(n -> Rs2Npc.interact(n, option)).orElse(false);
				if (!issued) {
					if (++missing > 25) {
						script.noteJob("TARGET_NOT_FOUND: resource missing or depleted after " + actions + " action(s)");
						return actions > 0 ? Result.UNCONFIRMED : Result.FAILED;
					}
					return Result.WORKING;
				}
				missing = 0;
				idle = 0;
				actions++;
				return Result.WORKING;
			}
		});
	}

	private Object make(Map<String, String> q, Map<String, Object> b) {
		int useItem = intArg(q, b, "itemId", -1);
		int onItem = intArg(q, b, "onItemId", -1);
		int onObject = intArg(q, b, "onObjectId", -1);
		String product = str(q, b, "product");
		if (useItem <= 0 || (onItem <= 0) == (onObject <= 0)) return msg(false, "itemId plus exactly one of onItemId or onObjectId is required");
		if (policy.isProtected(useItem) || policy.isProtected(onItem)) return msg(false, "DANGEROUS_ACTION_BLOCKED: a protected item would be used");
		if (Rs2Inventory.itemQuantity(useItem) <= 0) return msg(false, "INSUFFICIENT_ITEMS: item " + useItem + " not in inventory");
		return api.job("skill_make", "Make " + (product.isBlank() ? "product" : product), b, null,
				new QuestLabReplayScript.LongRunningSupplier(28 * 10 + 60) {
					int phase;
					int wait;
					int last = -1;
					int still;

					@Override
					public Result get() {
						switch (phase) {
							case 0:
								if (!(onItem > 0 ? Rs2Inventory.combine(useItem, onItem) : Rs2Inventory.useItemOnObject(useItem, onObject))) {
									script.noteJob("ACTION_NO_EFFECT: could not use the item");
									return Result.FAILED;
								}
								phase = 1;
								return Result.WORKING;
							case 1:
								if (Rs2Widget.isProductionWidgetOpen()) {
									if (!product.isBlank() && !Rs2Widget.handleProcessingInterface(product)) {
										script.noteJob("TARGET_NOT_FOUND: product '" + product + "' not in the make interface");
										return Result.FAILED;
									}
									if (product.isBlank()) Rs2Keyboard.keyPress(' ');
									phase = 2;
									return Result.WORKING;
								}
								if (Rs2Player.isAnimating()) {
									phase = 2;
									return Result.WORKING;
								}
								if (++wait > 8) {
									script.noteJob("INTERFACE_NOT_OPEN: no make interface or production started");
									return Result.UNCONFIRMED;
								}
								return Result.WORKING;
							default:
								int n = Rs2Inventory.itemQuantity(useItem);
								if (n == 0) return Result.DONE;
								if (n != last || Rs2Player.isAnimating()) {
									last = n;
									still = 0;
									return Result.WORKING;
								}
								if (++still > 8) return Result.DONE;
								return Result.WORKING;
						}
					}
				});
	}

	static Skill skill(String text) {
		if (text == null || text.isBlank()) return null;
		for (Skill s : Skill.values()) {
			if (s.name().equalsIgnoreCase(text.trim()) || s.getName().equalsIgnoreCase(text.trim())) return s;
		}
		return null;
	}

	// ── worlds ──────────────────────────────────────────────────────────────

	private Map<String, Object> worldStatus(boolean list) {
		Map<String, Object> m = new LinkedHashMap<>();
		Map<String, Object> cur = onClient(c -> {
			Map<String, Object> r = new LinkedHashMap<>();
			r.put("world", c.getWorld());
			r.put("types", String.valueOf(c.getWorldType()));
			r.put("gameState", c.getGameState().name());
			return r;
		});
		if (cur != null) m.putAll(cur);
		if (list) {
			List<Map<String, Object>> rows = new ArrayList<>();
			try {
				net.runelite.http.api.worlds.WorldResult wr = Microbot.getWorldService().getWorlds();
				if (wr != null) {
					for (net.runelite.http.api.worlds.World w : wr.getWorlds()) {
						if (!Rs2WorldUtil.canAccessWorld(w.getId())) continue;
						Map<String, Object> r = new LinkedHashMap<>();
						r.put("world", w.getId());
						r.put("players", w.getPlayers());
						r.put("members", w.getTypes().contains(net.runelite.http.api.worlds.WorldType.MEMBERS));
						r.put("activity", w.getActivity());
						r.put("location", String.valueOf(w.getRegion()));
						rows.add(r);
						if (rows.size() >= 60) break;
					}
				}
			} catch (RuntimeException e) {
				m.put("listError", e.getClass().getSimpleName());
			}
			m.put("accessibleWorlds", rows);
			m.put("note", "Only worlds this account can use safely are listed: PvP, high-risk, Deadman, skill-total and special worlds are excluded.");
		}
		return m;
	}

	private Object hop(Map<String, String> q, Map<String, Object> b) {
		int world = intArg(q, b, "world", -1);
		if (world <= 0) return msg(false, "world is required");
		if (Rs2Combat.inCombat()) return msg(false, "ACTION_INTERRUPTED: cannot hop while in combat");
		if (!Rs2WorldUtil.canAccessWorld(world)) {
			return msg(false, "DANGEROUS_ACTION_BLOCKED: world " + world + " is not accessible or is a PvP/high-risk/special world");
		}
		return api.job("world_hop", "Hop to world " + world, b, null, new QuestLabReplayScript.LongRunningSupplier(60) {
			boolean issued;

			@Override
			public Result get() {
				Integer now = onClient(Client::getWorld);
				if (now != null && now == world && Microbot.isLoggedIn()) return Result.DONE;
				if (!issued) {
					issued = true;
					return Microbot.hopToWorld(world) ? Result.WORKING : Result.FAILED;
				}
				return Result.WORKING;
			}
		});
	}

	// ── trading & chat ──────────────────────────────────────────────────────

	private Object players() {
		return onClient(c -> {
			List<Map<String, Object>> rows = new ArrayList<>();
			Player me = c.getLocalPlayer();
			for (Player p : c.getTopLevelWorldView().players()) {
				if (p == null || p == me || p.getName() == null) continue;
				Map<String, Object> r = new LinkedHashMap<>();
				r.put("name", p.getName());
				r.put("combatLevel", p.getCombatLevel());
				if (me != null) r.put("distance", p.getWorldLocation().distanceTo(me.getWorldLocation()));
				rows.add(r);
				if (rows.size() >= 30) break;
			}
			return rows;
		});
	}

	int tradeScreen() {
		Integer s = onClient(c -> {
			Widget a = c.getWidget(TRADE_FIRST, 0);
			if (a != null && !a.isHidden()) return 1;
			Widget d = c.getWidget(TRADE_SECOND, 0);
			return d != null && !d.isHidden() ? 2 : 0;
		});
		return s == null ? 0 : s;
	}

	static Map<Integer, Integer> containerCounts(Client c, int id) {
		Map<Integer, Integer> out = new LinkedHashMap<>();
		ItemContainer ic = c.getItemContainer(id);
		if (ic == null) return out;
		for (Item it : ic.getItems()) {
			if (it != null && it.getId() > 0) out.merge(it.getId(), Math.max(1, it.getQuantity()), Integer::sum);
		}
		return out;
	}

	private Map<String, Object> tradeStatus() {
		Map<String, Object> m = new LinkedHashMap<>();
		int screen = tradeScreen();
		m.put("screen", screen);
		if (screen > 0) {
			Map<String, Object> offers = onClient(c -> {
				Map<String, Object> r = new LinkedHashMap<>();
				r.put("mine", containerCounts(c, TRADE_MINE));
				r.put("theirs", containerCounts(c, TRADE_THEIRS));
				return r;
			});
			if (offers != null) m.putAll(offers);
		}
		m.put("note", "trade_accept requires expectTheirs to match 'theirs' exactly, on both screens.");
		return m;
	}

	private Object tradeRequest(Map<String, String> q, Map<String, Object> b) {
		String name = str(q, b, "player");
		if (name.isBlank()) return msg(false, "player is required");
		if (inWilderness()) return msg(false, "DANGEROUS_ACTION_BLOCKED: refused in the Wilderness");
		net.runelite.client.plugins.microbot.api.player.models.Rs2PlayerModel p =
				Microbot.getRs2PlayerCache().query().withName(name).first();
		if (p == null) return msg(false, "TARGET_NOT_FOUND: player not nearby");
		return api.job("trade_request", "Trade request to " + name, b, null,
				observe(() -> p.click("Trade with"), () -> tradeScreen() == 1, 40, "trade window (the other player must accept)"));
	}

	private Object tradeOffer(Map<String, String> q, Map<String, Object> b) {
		int id = intArg(q, b, "itemId", -1);
		int qty = intArg(q, b, "quantity", -1);
		if (id <= 0 || qty <= 0) return msg(false, "itemId and quantity are required");
		if (tradeScreen() != 1) return msg(false, "INTERFACE_NOT_OPEN: the first trade screen is not open");
		if (policy.isProtected(id)) return msg(false, "DANGEROUS_ACTION_BLOCKED: item " + id + " is protected");
		if (Rs2Inventory.itemQuantity(id) < qty) return msg(false, "INSUFFICIENT_ITEMS: inventory lacks " + qty + " of item " + id);
		int already = onClientInt(c -> containerCounts(c, TRADE_MINE).getOrDefault(id, 0));
		String op = qty == 1 ? "Offer" : qty == 5 ? "Offer-5" : qty == 10 ? "Offer-10" : qty == Rs2Inventory.itemQuantity(id) ? "Offer-All" : "Offer-X";
		BooleanSupplier issue = () -> {
			if (!Rs2Inventory.interact(id, op)) return false;
			if (op.equals("Offer-X")) {
				if (!net.runelite.client.plugins.microbot.util.Global.sleepUntil(QuestLabUi::amountPromptOpen, 3000)) return false;
				Rs2Keyboard.typeString(String.valueOf(qty));
				Rs2Keyboard.enter();
			}
			return true;
		};
		return api.job("trade_offer", "Offer " + qty + " of item " + id, b, null, observe(issue,
				() -> onClientInt(c -> containerCounts(c, TRADE_MINE).getOrDefault(id, 0)) >= already + qty, 10, "offer"));
	}

	private Object tradeAccept(Map<String, String> q, Map<String, Object> b) {
		int screen = tradeScreen();
		if (screen == 0) return msg(false, "INTERFACE_NOT_OPEN: no trade screen is open");
		Map<Integer, Integer> expected = expectedOffer(b == null ? null : b.get("expectTheirs"));
		if (expected == null) return msg(false, "expectTheirs is required: an object of itemId -> quantity ({} for nothing)");
		Map<String, Object> state = onClient(c -> {
			Map<String, Object> r = new LinkedHashMap<>();
			r.put("theirs", containerCounts(c, TRADE_THEIRS));
			r.put("mine", containerCounts(c, TRADE_MINE));
			return r;
		});
		if (state == null) return msg(false, "STALE_STATE: could not read the trade");
		@SuppressWarnings("unchecked") Map<Integer, Integer> theirs = (Map<Integer, Integer>) state.get("theirs");
		@SuppressWarnings("unchecked") Map<Integer, Integer> mine = (Map<Integer, Integer>) state.get("mine");
		if (!theirs.equals(expected)) {
			Map<String, Object> m = msg(false, "INTERFACE_CHANGED: their offer does not match expectTheirs; not accepting");
			m.put("theirs", theirs);
			return m;
		}
		for (Integer id : mine.keySet()) {
			if (policy.isProtected(id)) return msg(false, "DANGEROUS_ACTION_BLOCKED: your offer contains protected item " + id);
		}
		return api.job("trade_accept", "Accept trade screen " + screen, b, null, observe(() -> {
			Map<Integer, Integer> now = onClient(c -> containerCounts(c, TRADE_THEIRS));
			if (now == null || !now.equals(expected)) {
				script.noteJob("INTERFACE_CHANGED: their offer changed just before accepting");
				return false;
			}
			return clickText("Accept");
		}, () -> tradeScreen() != screen || acceptedWaiting(), 30, "trade accepted"));
	}

	private boolean acceptedWaiting() {
		Boolean waiting = onClient(c -> !QuestLabUi.find(c, "Waiting for other player", "", false, -1).isEmpty());
		return Boolean.TRUE.equals(waiting);
	}

	static Map<Integer, Integer> expectedOffer(Object raw) {
		if (!(raw instanceof Map)) return null;
		Map<Integer, Integer> out = new LinkedHashMap<>();
		for (Map.Entry<?, ?> e : ((Map<?, ?>) raw).entrySet()) {
			try {
				int id = (int) Double.parseDouble(String.valueOf(e.getKey()));
				int qty = (int) Double.parseDouble(String.valueOf(e.getValue()));
				if (id > 0 && qty > 0) out.put(id, qty);
			} catch (NumberFormatException ex) {
				return null;
			}
		}
		return out;
	}

	private Object chat(Map<String, String> q, Map<String, Object> b) {
		String text = str(q, b, "message").trim();
		if (!SAFE_TEXT.matcher(text).matches()) return msg(false, "message must be 1-80 letters, digits, spaces or basic punctuation");
		if (System.currentTimeMillis() - lastChatAt < 5000) return msg(false, "rate limited: one message per 5 seconds");
		if (inputPromptOpen() || QuestLabUi.amountPromptOpen()) return msg(false, "INTERFACE_CHANGED: an input prompt is open; close it first");
		lastChatAt = System.currentTimeMillis();
		return api.job("chat_send", "Say: " + text, b, null, () -> {
			if (inputPromptOpen() || QuestLabGameReads.bankPinVisible()) return Result.FAILED;
			Rs2Keyboard.typeString(text);
			Rs2Keyboard.enter();
			return Result.UNCONFIRMED;
		});
	}

	// ── free text input ─────────────────────────────────────────────────────

	/** A chatbox prompt with a title ("What would you like to buy?", "Enter name:"); never the normal chat line. */
	static boolean inputPromptOpen() {
		Boolean open = onClient(c -> {
			Widget w = c.getWidget(InterfaceID.Chatbox.MES_TEXT);
			if (w == null || w.isHidden() || w.getText() == null) return false;
			String t = QuestLabUi.norm(w.getText());
			return !t.isEmpty() && !t.startsWith("enter amount");
		});
		return Boolean.TRUE.equals(open);
	}

	private Object inputText(Map<String, String> q, Map<String, Object> b) {
		String text = str(q, b, "text");
		boolean enter = !"false".equalsIgnoreCase(str(q, b, "enter"));
		if (!SAFE_TEXT.matcher(text).matches()) return msg(false, "text must be 1-80 letters, digits, spaces or basic punctuation");
		if (!inputPromptOpen()) return msg(false, "INTERFACE_NOT_OPEN: no titled chatbox input prompt is open; Quest Lab never types into chat here");
		if (QuestLabGameReads.bankPinVisible()) return msg(false, "USER_APPROVAL_REQUIRED: bank PIN is entered by the human only");
		return api.job("ui_input_text", "Type “" + text + "”", b, null, observe(() -> {
			if (!inputPromptOpen()) return false;
			Rs2Keyboard.typeString(text);
			if (enter) Rs2Keyboard.enter();
			return true;
		}, () -> enter ? !inputPromptOpen() : text.equalsIgnoreCase(onClient(c -> c.getVarcStrValue(VarClientID.MESLAYERINPUT))), 8, "text input"));
	}

	// ── camera ──────────────────────────────────────────────────────────────

	private Map<String, Object> camera() {
		Map<String, Object> m = new LinkedHashMap<>();
		m.put("yaw", Rs2Camera.getYaw());
		m.put("pitch", Rs2Camera.getPitch());
		m.put("zoom", Rs2Camera.getZoom());
		m.put("note", "yaw 0-2047 (0 = north), pitch roughly 128-512, zoom as the client reports it");
		return m;
	}

	private Object cameraSet(Map<String, String> q, Map<String, Object> b) {
		int yaw = intArg(q, b, "yaw", -1);
		int pitch = intArg(q, b, "pitch", -1);
		int zoom = intArg(q, b, "zoom", -1);
		boolean reset = boolArg(q, b, "reset");
		if (!reset && yaw < 0 && pitch < 0 && zoom < 0) return msg(false, "give yaw, pitch, zoom or reset=true");
		return api.job("camera_set", reset ? "Reset camera" : "Set camera", b, null, observe(() -> {
			if (reset) {
				Rs2Camera.resetPitch();
				Rs2Camera.resetZoom();
				return true;
			}
			if (yaw >= 0) Rs2Camera.setYaw(yaw & 2047);
			if (pitch >= 0) Rs2Camera.setPitch(pitch);
			if (zoom >= 0) Rs2Camera.setZoom(zoom);
			return true;
		}, () -> reset || ((yaw < 0 || angleDiff(Rs2Camera.getYaw(), yaw & 2047) <= 64)
				&& (pitch < 0 || Math.abs(Rs2Camera.getPitch() - pitch) <= 24)
				&& (zoom < 0 || Math.abs(Rs2Camera.getZoom() - zoom) <= 24)), 10, "camera position"));
	}

	static int angleDiff(int a, int b) {
		int d = Math.abs((a & 2047) - (b & 2047));
		return Math.min(d, 2048 - d);
	}

	private Object cameraTurn(Map<String, String> q, Map<String, Object> b) {
		int npcId = intArg(q, b, "npcId", -1);
		int objectId = intArg(q, b, "objectId", -1);
		if (npcId > 0) {
			Rs2NpcModel npc = Rs2Npc.getNpc(npcId);
			if (npc == null) return msg(false, "TARGET_NOT_FOUND: NPC not nearby");
			return api.job("camera_turn", "Turn camera to " + npc.getName(), b, null, observe(() -> {
				Rs2Camera.turnTo(npc);
				return true;
			}, () -> Rs2Camera.isAngleGood(Rs2Camera.getCharacterAngle(npc), 45), 10, "camera angle"));
		}
		if (objectId > 0) {
			TileObject o = Rs2GameObject.findObjectById(objectId);
			if (o == null) return msg(false, "TARGET_NOT_FOUND: object not nearby");
			return api.job("camera_turn", "Turn camera to object " + objectId, b, null, observe(() -> {
				Rs2Camera.turnTo(o);
				return true;
			}, () -> Rs2Camera.isAngleGood(Rs2Camera.getObjectAngle(o), 45), 10, "camera angle"));
		}
		return msg(false, "npcId or objectId is required");
	}

	// ── bank tabs, placeholders, presets ────────────────────────────────────

	private Object bankTab(Map<String, String> q, Map<String, Object> b) {
		int tab = intArg(q, b, "tab", -1);
		if (tab < 0 || tab > 9) return msg(false, "tab must be 0 (main) to 9");
		if (!QuestLabGameReads.bankOpen()) return msg(false, "INTERFACE_NOT_OPEN: open the bank first");
		return api.job("bank_tab", "Open bank tab " + tab, b, null, observe(
				() -> tab == 0 ? Rs2Bank.openMainTab() : Rs2Bank.openTab(tab), () -> Rs2Bank.getCurrentTab() == tab, 6, "bank tab"));
	}

	private Object releasePlaceholder(Map<String, String> q, Map<String, Object> b) {
		int id = intArg(q, b, "itemId", -1);
		if (!QuestLabGameReads.bankOpen()) return msg(false, "INTERFACE_NOT_OPEN: open the bank first");
		if (!isPlaceholder(id)) return msg(false, "TARGET_NOT_FOUND: item " + id + " has no placeholder in the open bank");
		return api.job("bank_placeholder_release", "Release placeholder " + id, b, null, observe(() -> {
			Widget w = onClient(c -> findItemWidget(c.getWidget(InterfaceID.Bankmain.ITEMS), id, "Release"));
			if (w == null) return false;
			int op = QuestLabUi.opIndex(w.getActions(), "Release");
			Microbot.doInvoke(new net.runelite.client.plugins.microbot.util.menu.NewMenuEntry().option("Release").target("")
					.param0(w.getIndex()).param1(w.getId())
					.opcode((op > 5 ? net.runelite.api.MenuAction.CC_OP_LOW_PRIORITY : net.runelite.api.MenuAction.CC_OP).getId())
					.identifier(op).itemId(id), w.getBounds());
			return true;
		}, () -> !isPlaceholder(id), 6, "placeholder released"));
	}

	private static boolean isPlaceholder(int id) {
		return id > 0 && Rs2Bank.bankItems().stream().anyMatch(i -> i.getId() == id && i.getQuantity() == 0);
	}

	private static Widget findItemWidget(Widget parent, int itemId, String action) {
		if (parent == null || parent.getDynamicChildren() == null) return null;
		for (Widget w : parent.getDynamicChildren()) {
			if (w != null && !w.isHidden() && w.getItemId() == itemId && QuestLabUi.opIndex(w.getActions(), action) > 0) return w;
		}
		return null;
	}

	private Object presetSave(Map<String, String> q, Map<String, Object> b) {
		String name = str(q, b, "name").trim();
		if (name.isEmpty()) return msg(false, "name is required");
		QuestLabStore.Preset p = onClient(c -> {
			QuestLabStore.Preset r = new QuestLabStore.Preset();
			r.items.putAll(containerCounts(c, QuestLabRecorder.INVENTORY));
			r.equipment.addAll(containerCounts(c, QuestLabRecorder.EQUIPMENT).keySet());
			return r;
		});
		if (p == null) return msg(false, "STALE_STATE: could not read inventory");
		p.name = name;
		store.savePreset(p);
		Map<String, Object> m = msg(true, "saved preset " + name);
		m.put("items", p.items);
		m.put("equipment", p.equipment);
		return m;
	}

	private Object presetLoad(Map<String, String> q, Map<String, Object> b) {
		QuestLabStore.Preset p = store.preset(str(q, b, "name"));
		if (p == null) return msg(false, "TARGET_NOT_FOUND: no such preset");
		if (!QuestLabGameReads.bankOpen()) return msg(false, "INTERFACE_NOT_OPEN: open the bank first");
		if (QuestLabGameReads.bankPinVisible()) return msg(false, "USER_APPROVAL_REQUIRED: enter the bank PIN manually");
		Map<Integer, Integer> bank = new LinkedHashMap<>();
		Rs2Bank.bankItems().forEach(i -> bank.merge(i.getId(), Math.max(0, i.getQuantity()), Integer::sum));
		Map<Integer, Integer> inv = onClient(c -> containerCounts(c, QuestLabRecorder.INVENTORY));
		List<Integer> worn = new ArrayList<>(onClient(c -> containerCounts(c, QuestLabRecorder.EQUIPMENT).keySet()));
		List<String> missing = new ArrayList<>();
		for (Map.Entry<Integer, Integer> e : p.items.entrySet()) {
			int need = e.getValue() - inv.getOrDefault(e.getKey(), 0);
			if (need > 0 && bank.getOrDefault(e.getKey(), 0) < need) missing.add(e.getKey() + " x" + need);
		}
		for (Integer id : p.equipment) {
			if (!worn.contains(id) && bank.getOrDefault(id, 0) < 1 && inv.getOrDefault(id, 0) < 1) missing.add(id + " (equipment)");
		}
		if (!missing.isEmpty()) {
			Map<String, Object> m = msg(false, "INSUFFICIENT_ITEMS: bank lacks " + missing);
			m.put("missing", missing);
			return m;
		}
		List<Step> steps = new ArrayList<>();
		for (Integer id : new ArrayList<>(inv.keySet())) {
			if (p.items.containsKey(id) || p.equipment.contains(id) || policy.isProtected(id)) continue;
			steps.add(new Step("deposit " + id, () -> Rs2Bank.depositAll(id), () -> Rs2Inventory.itemQuantity(id) == 0));
		}
		for (Integer id : p.equipment) {
			if (worn.contains(id)) continue;
			steps.add(new Step("withdraw " + id, () -> Rs2Bank.withdrawX(id, 1), () -> Rs2Inventory.itemQuantity(id) >= 1 || isWorn(id)));
		}
		for (Map.Entry<Integer, Integer> e : p.items.entrySet()) {
			int id = e.getKey();
			int want = e.getValue();
			steps.add(new Step("withdraw " + id + " x" + want, () -> {
				int need = want - Rs2Inventory.itemQuantity(id);
				return need <= 0 || Rs2Bank.withdrawX(id, need);
			}, () -> Rs2Inventory.itemQuantity(id) >= want));
		}
		for (Integer id : p.equipment) {
			steps.add(new Step("wear " + id, () -> {
				Rs2ItemModel item = Rs2Inventory.get(id);
				if (item == null) return isWorn(id);
				String[] actions = item.getInventoryActions();
				String op = null;
				if (actions != null) {
					for (String a : actions) {
						if (a != null && (a.equalsIgnoreCase("Wear") || a.equalsIgnoreCase("Wield") || a.equalsIgnoreCase("Equip"))) op = a;
					}
				}
				return op != null && Rs2Inventory.interact(item, op);
			}, () -> isWorn(id)));
		}
		return api.job("preset_load", "Load preset " + p.name, b, null, sequence(steps, 8));
	}

	private static boolean isWorn(int id) {
		Boolean worn = onClient(c -> containerCounts(c, QuestLabRecorder.EQUIPMENT).containsKey(id));
		return Boolean.TRUE.equals(worn);
	}

	// ── tasks & memory ──────────────────────────────────────────────────────

	private Object taskCheckpoint(Map<String, String> q, Map<String, Object> b) {
		String task = str(q, b, "task");
		if (task.isBlank()) return msg(false, "task is required");
		List<String> completed = new ArrayList<>();
		Object raw = b == null ? null : b.get("completed");
		if (raw instanceof List) {
			for (Object o : (List<?>) raw) completed.add(String.valueOf(o));
		} else if (raw != null) {
			completed.add(String.valueOf(raw));
		}
		QuestLabStore.Checkpoint c = store.checkpoint(task, str(q, b, "goal"), str(q, b, "step"), completed, str(q, b, "note"));
		Map<String, Object> m = msg(true, "checkpoint saved");
		m.put("checkpoint", c);
		return m;
	}

	private Object taskGet(Map<String, String> q, Map<String, Object> b) {
		String task = str(q, b, "task");
		if (task.isBlank()) return store.tasks();
		QuestLabStore.Checkpoint c = store.task(task);
		return c == null ? msg(false, "TARGET_NOT_FOUND: no checkpoint for " + task) : c;
	}

	private Object memorySave(Map<String, String> q, Map<String, Object> b) {
		String topic = str(q, b, "topic");
		String fact = str(q, b, "fact");
		if (topic.isBlank() || fact.isBlank()) return msg(false, "topic and fact are required");
		QuestLabStore.Memory m = store.remember(topic, fact, boolArg(q, b, "verified"), revision());
		Map<String, Object> out = msg(true, "remembered");
		out.put("id", m.id);
		out.put("verified", m.verified);
		return out;
	}

	private static int revision() {
		Integer r = onClient(Client::getRevision);
		return r == null ? 0 : r;
	}

	// ── helpers ─────────────────────────────────────────────────────────────

	private static Rs2NpcModel findNpc(Map<String, String> q, Map<String, Object> b) {
		int id = intArg(q, b, "npcId", -1);
		String name = str(q, b, "name");
		if (id > 0) return Rs2Npc.getNpc(id);
		return name.isBlank() ? null : Rs2Npc.getNpc(name, true);
	}

	private static Actor interacting() {
		return onClient(c -> c.getLocalPlayer() == null ? null : c.getLocalPlayer().getInteracting());
	}

	private static int varp(int id) {
		return onClientInt(c -> c.getVarpValue(id));
	}

	private static int onClientInt(java.util.function.Function<Client, Integer> f) {
		Integer v = onClient(f);
		return v == null ? -1 : v;
	}

	static boolean inWilderness() {
		try {
			return Rs2Pvp.isInWilderness();
		} catch (RuntimeException e) {
			return true;
		}
	}

	private static boolean clickText(String text) {
		Widget w = onClient(c -> QuestLabUi.resolve(c, text, "", true, -1, -1));
		return w != null && Rs2Widget.clickWidget(w);
	}
}
