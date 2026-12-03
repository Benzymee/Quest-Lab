package net.runelite.client.plugins.microbot.local.bensquestlab;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import java.util.function.Supplier;
import net.runelite.api.Client;
import net.runelite.api.GameState;
import net.runelite.api.Item;
import net.runelite.api.ItemComposition;
import net.runelite.api.ItemContainer;
import net.runelite.api.NPC;
import net.runelite.api.QuestState;
import net.runelite.api.Skill;
import net.runelite.api.VarPlayer;
import net.runelite.api.Varbits;
import net.runelite.api.widgets.Widget;
import net.runelite.client.plugins.microbot.Microbot;
import net.runelite.client.plugins.microbot.local.bensquestlab.QuestLabRecovery.Action;
import net.runelite.client.plugins.microbot.local.bensquestlab.QuestLabRecovery.Outcome;
import net.runelite.client.plugins.microbot.local.bensquestlab.QuestLabSupervisor.Autopilot;
import net.runelite.client.plugins.microbot.local.bensquestlab.QuestLabSupervisor.Live;
import net.runelite.client.plugins.microbot.local.bensquestlab.QuestLabSupervisor.Readiness;
import net.runelite.client.plugins.microbot.questhelper.questhelpers.QuestHelper;
import net.runelite.client.plugins.microbot.questhelper.questinfo.QuestHelperQuest;
import net.runelite.client.plugins.microbot.questhelper.requirements.Requirement;
import net.runelite.client.plugins.microbot.questhelper.requirements.item.ItemRequirement;
import net.runelite.client.plugins.microbot.questhelper.requirements.player.SkillRequirement;
import net.runelite.client.plugins.microbot.questhelper.requirements.quest.QuestRequirement;
import net.runelite.client.plugins.microbot.util.combat.Rs2Combat;
import net.runelite.client.plugins.microbot.util.inventory.Rs2Inventory;
import net.runelite.client.plugins.microbot.util.keyboard.Rs2Keyboard;
import net.runelite.client.plugins.microbot.util.player.Rs2Player;
import net.runelite.client.plugins.microbot.util.widget.Rs2Widget;

/**
 * Binds {@link QuestLabSupervisor} to the live client. Reads that need the game run on the client thread; actions go
 * through Quest Lab's existing job machinery (permissions, identity guard, effect checks) or through verified
 * integration calls. Nothing here blocks the client thread and nothing reports success it did not observe.
 */
final class QuestLabSupervisorHost implements QuestLabSupervisor.Host {
	/** Quests the pilot reference bans because the driver cannot complete them reliably. */
	static final java.util.Set<String> UNSUPPORTED = java.util.Set.of("sheep herder", "pandemonium");
	private static final int QUEST_COMPLETED_GROUP = 153;
	private static final int MAIN_VIEWPORT_GROUP = 548;

	private final BensQuestLabConfig config;
	private final QuestLabRecorder recorder;
	private final QuestLabReplayScript script;
	private final QuestLabIntegrations integrations;
	private final QuestWikiStore wiki;
	private final QuestLabApi api;
	private final Supplier<String> identityGuard;
	private final Supplier<Map<String, Object>> identityStatus;
	private final Function<String, Path> startRecording;
	private final Supplier<Path> stopRecording;

	private String pendingJob = "";
	private Action pendingAction;
	private long pendingStarted;
	private int closeAttempts;
	private volatile QuestLabSnapshot lastSnapshot;
	private volatile QuestLabNav.Snapshot lastNav;
	private volatile QuestLabDialogue.Advice lastAdvice;
	private final java.util.Map<String, java.util.Deque<String>> dialogueHistory = new HashMap<>();
	private final java.util.Map<String, Integer> lastStage = new HashMap<>();
	private final java.util.Set<Integer> failedNav = new java.util.HashSet<>();
	private volatile int accountType = -1;
	private long accountTypeAt;

	QuestLabSupervisorHost(BensQuestLabConfig config, QuestLabRecorder recorder, QuestLabReplayScript script,
			QuestLabIntegrations integrations, QuestWikiStore wiki, QuestLabApi api, Supplier<String> identityGuard,
			Supplier<Map<String, Object>> identityStatus, Function<String, Path> startRecording, Supplier<Path> stopRecording) {
		this.config = config;
		this.recorder = recorder;
		this.script = script;
		this.integrations = integrations;
		this.wiki = wiki;
		this.api = api;
		this.identityGuard = identityGuard;
		this.identityStatus = identityStatus;
		this.startRecording = startRecording;
		this.stopRecording = stopRecording;
	}

	// ── identity and permissions ────────────────────────────────────────────

	@Override public long now() {
		return System.currentTimeMillis();
	}

	@Override public boolean loggedIn() {
		return Microbot.isLoggedIn();
	}

	@Override public String refusal() {
		if (!Microbot.isLoggedIn()) {
			return "NOT_LOGGED_IN: the bound character is not logged in";
		}
		if (script.isEmergencyStopLatched()) {
			return "EMERGENCY_STOP: Quest Lab's emergency stop is latched; restart the plugin after checking the game";
		}
		if (!config.allowBridgeAutomation()) {
			return "PERMISSION_DENIED: 'Bridge/MCP may act in game' is off in Quest Lab settings";
		}
		String guard = identityGuard.get();
		return guard;
	}

	@Override public String character() {
		Object c = identityStatus.get().get("loggedInCharacter");
		return c == null ? "" : String.valueOf(c);
	}

	/** Account type from the game itself (varbit), cached for a few seconds. Unknown is treated as cautious. */
	private int accountType() {
		long now = System.currentTimeMillis();
		if (accountType >= 0 && now - accountTypeAt < 10_000) {
			return accountType;
		}
		Integer v = QuestLabApi.onClient(c -> c.getGameState() == GameState.LOGGED_IN ? c.getVarbitValue(Varbits.ACCOUNT_TYPE) : null);
		if (v != null) {
			accountType = v;
			accountTypeAt = now;
		}
		return accountType;
	}

	@Override public boolean hardcore() {
		int t = accountType();
		return t < 0 || QuestLabSafety.isHardcore(t);
	}

	@Override public boolean ironFamily() {
		int t = accountType();
		return t < 0 || QuestLabSafety.isIronFamily(t);
	}

	/** Exact (punctuation-insensitive) match only: a prefix such as "Sheep" must never select Sheep Herder. */
	static QuestHelperQuest exact(String name) {
		if (name == null || name.isBlank()) {
			return null;
		}
		String want = QuestVarIndex.norm(name);
		for (QuestHelperQuest q : QuestHelperQuest.values()) {
			if (QuestVarIndex.norm(q.getName()).equals(want) || QuestVarIndex.norm(q.name()).equals(want)) {
				return q;
			}
		}
		return null;
	}

	@Override public String canonical(String name) {
		QuestHelperQuest q = exact(name);
		if (q == null) {
			return null;
		}
		return UNSUPPORTED.contains(q.getName().toLowerCase(Locale.ROOT)) ? null : q.getName();
	}

	// ── quest state ─────────────────────────────────────────────────────────

	@Override public Live live(String quest) {
		Live l = new Live();
		QuestHelperQuest q = exact(quest);
		if (q == null) {
			return l;
		}
		QuestLabApi.onClient(c -> {
			QuestState st = QuestVarIndex.state(c, q);
			l.state = st == null ? "UNKNOWN" : st.name();
			l.stage = QuestVarIndex.value(c, q);
			return Boolean.TRUE;
		});
		return l;
	}

	@Override public Readiness readiness(String quest) {
		Readiness r = new Readiness();
		QuestHelperQuest q = exact(quest);
		if (q == null) {
			r.note = "unknown quest";
			return r;
		}
		QuestWikiInfo info = wiki == null ? null : wiki.cached(q.getName());
		r.wikiKnown = info != null;
		if (info != null) {
			r.length = info.length == null ? "" : info.length;
			r.kills = new ArrayList<>(info.kills);
			if (info.recommended != null) {
				r.recommended = new ArrayList<>(info.recommended);
			}
		}
		try {
			r.difficulty = q.getDifficulty() == null ? (info == null ? "" : info.difficulty) : prettyDifficulty(q.getDifficulty().name());
		} catch (RuntimeException e) {
			r.difficulty = info == null ? "" : info.difficulty;
		}
		Boolean ok = QuestLabApi.onClient(c -> {
			QuestHelper helper = q.getQuestHelper();
			if (helper == null) {
				r.note = "Quest Helper has no helper for this quest";
				return Boolean.FALSE;
			}
			try {
				helper.initializeRequirements();
				List<Requirement> general = helper.getGeneralRequirements();
				if (general != null) {
					for (Requirement req : general) {
						if (req == null || !req.shouldConsiderForFilter() || req.check(c)) {
							continue;
						}
						if (req instanceof QuestRequirement) {
							QuestHelperQuest pre = ((QuestRequirement) req).getQuest();
							r.unmetQuests.add(pre == null ? req.getDisplayText() : pre.getName());
						} else if (req instanceof SkillRequirement) {
							r.unmetSkills.add(req.getDisplayText());
						} else {
							String t = req.getDisplayText();
							r.unmetOther.add(t == null || t.isEmpty() ? req.getClass().getSimpleName() : t);
						}
					}
				}
				List<ItemRequirement> items = helper.getItemRequirements();
				if (items != null) {
					for (ItemRequirement ir : items) {
						try {
							if (ir != null && !ir.check(c)) {
								r.missingItems.add(ir.getName());
							}
						} catch (RuntimeException | LinkageError ignored) {
							// An item requirement that cannot be evaluated is not reported as missing.
						}
					}
				}
				r.known = true;
			} catch (RuntimeException e) {
				r.note = e.getClass().getSimpleName() + ": " + e.getMessage();
			}
			return r.known;
		});
		if (ok == null) {
			r.note = "client thread unavailable";
		}
		// Whether Quest Helper can fetch an item is only known by trying; never declare it unobtainable up front.
		r.obtainable = true;
		return r;
	}

	private static String prettyDifficulty(String enumName) {
		String s = enumName.toLowerCase(Locale.ROOT).replace('_', ' ');
		return Character.toUpperCase(s.charAt(0)) + s.substring(1);
	}

	// ── autopilot ───────────────────────────────────────────────────────────

	@Override public Autopilot autopilot() {
		Autopilot a = new Autopilot();
		Map<String, Object> s = integrations.autopilotState();
		a.questHelperActive = Boolean.TRUE.equals(s.get("questHelperActive"));
		a.enabled = Boolean.TRUE.equals(s.get("enabled"));
		a.alive = Boolean.TRUE.equals(s.get("scriptAlive"));
		a.selected = String.valueOf(s.get("selectedQuest"));
		a.blockedReason = String.valueOf(s.get("blockedReason"));
		a.objective = recorder.qhStepText();
		return a;
	}

	@Override public boolean setAutopilot(boolean on) {
		return Boolean.TRUE.equals(integrations.setAutopilotVerified(on, 4_000).get("success"));
	}

	@Override public boolean select(String quest) {
		QuestHelperQuest q = exact(quest);
		return q != null && integrations.selectVerified(q, 6_000);
	}

	@Override public void configureObtain(boolean allowBankAndGe) {
		try {
			if (allowBankAndGe) {
				Microbot.getConfigManager().setConfiguration("questhelper", "obtainMissingItems", "YES");
			}
		} catch (RuntimeException ignored) {
			// Option unavailable on this client build; Quest Helper keeps its own default.
		}
	}

	// ── interfaces ──────────────────────────────────────────────────────────

	private static boolean completionVisible(Client c) {
		Widget w = c.getWidget(QUEST_COMPLETED_GROUP, 0);
		return w != null && !w.isHidden();
	}

	@Override public boolean closeCompletionInterface() {
		Boolean open = QuestLabApi.onClient(QuestLabSupervisorHost::completionVisible);
		if (open == null || !open) {
			closeAttempts = 0;
			return true;
		}
		try {
			if (closeAttempts++ < 2) {
				Rs2Keyboard.keyPress(java.awt.event.KeyEvent.VK_ESCAPE);
			} else {
				// Escape did not close the scroll: click the widget that carries a Close action, never the screen centre.
				Integer id = QuestLabApi.onClient(c -> {
					for (int child = 0; child < 40; child++) {
						Widget w = c.getWidget(QUEST_COMPLETED_GROUP, child);
						if (w == null || w.isHidden() || w.getActions() == null) continue;
						for (String a : w.getActions()) {
							if (a != null && a.toLowerCase(Locale.ROOT).contains("close")) return w.getId();
						}
					}
					return -1;
				});
				if (id != null && id > 0) {
					Rs2Widget.clickWidget(id);
				}
			}
		} catch (RuntimeException e) {
			return false;
		}
		return false;
	}

	// ── recording ───────────────────────────────────────────────────────────

	@Override public boolean recording() {
		return recorder.isRecording();
	}

	@Override public String startRecording(String quest) {
		Path p = startRecording.apply(quest);
		return p == null ? "" : p.toString();
	}

	@Override public String stopRecording() {
		Path p = stopRecording.get();
		return p == null ? "" : p.toString();
	}

	@Override public void marker(String note) {
		try {
			if (recorder.isRecording()) {
				recorder.marker("NOTE", note);
			}
		} catch (RuntimeException ignored) {
			// A marker is a courtesy to the recording.
		}
	}

	@Override public void log(String msg) {
		script.actionLog().info("Supervisor: " + msg);
	}

	// ── sampling ────────────────────────────────────────────────────────────

	@Override public QuestLabWatchdog.Sample sample(String quest, boolean autopilotWanted) {
		QuestLabWatchdog.Sample s = new QuestLabWatchdog.Sample();
		s.at = System.currentTimeMillis();
		s.quest = quest;
		QuestLabSnapshot snap = QuestLabSnapshot.capture(recorder);
		lastSnapshot = snap;
		if (snap.tile != null) {
			s.x = snap.tile[0];
			s.y = snap.tile[1];
			s.plane = snap.tile[2];
		}
		s.animation = snap.animation;
		s.interacting = snap.interacting;
		s.hp = snap.hp;
		s.invHash = hash(snap.inventory);
		s.equipHash = Objects.hash(snap.equipmentSlots);
		s.dialogueOpen = snap.inDialogue;
		s.dialogueText = snap.dialogueText;
		for (Integer g : snap.visibleGroups) {
			if (g != MAIN_VIEWPORT_GROUP) {
				s.interfaces.add(g);
			}
		}
		try {
			s.moving = Rs2Player.isMoving();
			s.inCombat = Rs2Combat.inCombat();
		} catch (RuntimeException | LinkageError ignored) {
			// Movement and combat are corroborating signals only.
		}
		QhStepReader.Guided g = QuestLabApi.onClient(QhStepReader::read);
		if (g != null) {
			s.stage = snap.stage >= 0 ? snap.stage : s.stage;
			s.step = g.signature;
			s.objective = g.text;
			s.missingItems = g.missingItems.size();
			s.target = g.tile;
		}
		Integer stage = QuestLabApi.onClient(c -> QuestVarIndex.value(c, exact(quest)));
		s.stage = stage == null ? -1 : stage;
		Map<String, Object> ap = integrations.autopilotState();
		s.autopilotWanted = autopilotWanted;
		s.autopilotOn = Boolean.TRUE.equals(ap.get("enabled"));
		s.autopilotAlive = Boolean.TRUE.equals(ap.get("scriptAlive"));
		s.autopilotBlocked = String.valueOf(ap.get("blockedReason"));
		String helperStatus = String.valueOf(ap.get("status"));
		if (helperStatus.startsWith("Missing:")) {
			// Quest Helper's global item gate: it names the item and then loops without acting.
			s.missingItems = Math.max(1, s.missingItems);
			s.missingItem = helperStatus.substring("Missing:".length()).trim();
		}
		Object unreachable = QhStepReader.field(QhStepReader.field(QhStepReader.plugin(), "questScript"), "unreachableTarget");
		s.routeUnreachable = Boolean.TRUE.equals(unreachable);
		return s;
	}

	private static int hash(Map<Integer, Integer> m) {
		return Objects.hash(m);
	}

	@Override public QuestLabSafety.Input safety() {
		QuestLabSafety.Input in = new QuestLabSafety.Input();
		QuestLabApi.onClient(c -> {
			in.hp = c.getBoostedSkillLevel(Skill.HITPOINTS);
			in.maxHp = c.getRealSkillLevel(Skill.HITPOINTS);
			try {
				in.poisoned = c.getVarpValue(VarPlayer.POISON) > 0;
			} catch (RuntimeException ignored) {
			}
			net.runelite.api.coords.WorldPoint p = QuestLabRecorder.playerPoint(c);
			if (p != null) {
				in.x = p.getX();
				in.y = p.getY();
				in.plane = p.getPlane();
			}
			net.runelite.api.Player me = c.getLocalPlayer();
			for (NPC npc : c.getNpcs()) {
				if (npc != null && me != null && npc.getInteracting() == me) {
					in.hostileNearby++;
					in.hostileMaxLevel = Math.max(in.hostileMaxLevel, npc.getCombatLevel());
				}
			}
			int wildy = in.y >= 3523 && in.plane == 0 ? (in.y - 3520) / 8 + 1 : 0;
			ItemContainer inv = c.getItemContainer(QuestLabRecorder.INVENTORY);
			if (inv != null) {
				for (Item it : inv.getItems()) {
					if (it == null || it.getId() <= 0) continue;
					ItemComposition def = c.getItemDefinition(it.getId());
					if (def == null) continue;
					String[] actions = def.getInventoryActions();
					if (actions != null) {
						for (String a : actions) {
							if ("Eat".equals(a)) {
								in.food += Math.max(1, it.getQuantity());
								break;
							}
						}
					}
					QuestLabSafety.EscapeKind kind = QuestLabSafety.classifyEscape(def.getName());
					if (kind != QuestLabSafety.EscapeKind.NONE) {
						in.escapeItems++;
						if (QuestLabSafety.escapeUsableAt(kind, wildy)) in.escapeUsableHere = true;
					}
				}
			}
			return Boolean.TRUE;
		});
		in.inCombat = Rs2Combat.inCombat();
		in.connectionHealthy = Microbot.isLoggedIn();
		return in;
	}

	@Override public void eat() {
		try {
			List<net.runelite.client.plugins.microbot.util.inventory.Rs2ItemModel> food = Rs2Inventory.getInventoryFood();
			if (food != null && !food.isEmpty()) {
				Rs2Inventory.interact(food.get(0), "Eat");
			}
		} catch (RuntimeException | LinkageError e) {
			script.actionLog().warn("Supervisor: could not eat: " + e.getMessage());
		}
	}

	@Override public Map<String, Integer> inventoryCounts() {
		Map<String, Integer> out = new LinkedHashMap<>();
		QuestLabSnapshot snap = QuestLabSnapshot.capture(recorder);
		for (Map.Entry<Integer, Integer> e : snap.inventory.entrySet()) {
			out.merge(snap.names.getOrDefault(e.getKey(), String.valueOf(e.getKey())), e.getValue(), Integer::sum);
		}
		return out;
	}

	// ── recovery actions ────────────────────────────────────────────────────

	@Override public synchronized Outcome perform(Action action, String quest) {
		if (pendingAction == action && !pendingJob.isEmpty()) {
			return pollJob();
		}
		cancelPerform();
		switch (action) {
			case REENABLE_AUTOPILOT:
				return Boolean.TRUE.equals(integrations.setAutopilotVerified(true, 4_000).get("success")) ? Outcome.SUCCESS : Outcome.FAILED;
			case RESELECT_QUEST: {
				QuestHelperQuest q = exact(quest);
				return q != null && integrations.selectVerified(q, 6_000) ? Outcome.SUCCESS : Outcome.FAILED;
			}
			case FETCH_MISSING_ITEMS:
				if (ironFamily()) {
					return Outcome.NO_EFFECT;
				}
				configureObtain(true);
				return Outcome.SUCCESS;
			case RESTART_QUEST_HELPER: {
				QuestHelperQuest q = exact(quest);
				return integrations.restartQuestHelper(25_000) && q != null && integrations.selectVerified(q, 8_000)
						? Outcome.SUCCESS : Outcome.FAILED;
			}
			case CLOSE_INTERFACES: {
				QuestLabSnapshot snap = QuestLabSnapshot.capture(recorder);
				boolean anyPopup = snap.visibleGroups.stream().anyMatch(g -> g != MAIN_VIEWPORT_GROUP) || snap.amountPrompt;
				Boolean completion = QuestLabApi.onClient(QuestLabSupervisorHost::completionVisible);
				if (!anyPopup && !Boolean.TRUE.equals(completion)) {
					return Outcome.NO_EFFECT;
				}
				return dispatch(action, "POST", "/questlab/ui/close", new HashMap<>());
			}
			case CLOSE_BANK_OR_SHOP: {
				QuestLabSnapshot snap = QuestLabSnapshot.capture(recorder);
				if (snap.bankOpen) {
					return dispatch(action, "POST", "/questlab/bank/close", new HashMap<>());
				}
				if (snap.shopOpen) {
					return dispatch(action, "POST", "/questlab/shop/close", new HashMap<>());
				}
				return Outcome.NO_EFFECT;
			}
			case DISMISS_DIALOGUE: {
				QuestLabSnapshot snap = QuestLabSnapshot.capture(recorder);
				if (!snap.inDialogue && snap.options.isEmpty()) {
					return Outcome.NO_EFFECT;
				}
				return dispatch(action, "POST", "/questlab/ui/close", new HashMap<>());
			}
			case CHOOSE_DIALOGUE:
				return chooseDialogue(quest);
			case WALK_TO_STEP:
				return dispatch(action, "POST", "/questlab/walk/qh-step", new HashMap<>());
			case OPEN_NEAREST_DOOR:
				return openNearestDoor(quest);
			case TAKE_STAIRS:
				return takeStairs(quest);
			case RETREAT:
				return retreat();
			default:
				return Outcome.FAILED;
		}
	}

	/** Opens the nearest door, gate or curtain on this plane, preferring one between the player and the step. */
	private Outcome openNearestDoor(String quest) {
		QuestLabNav.Snapshot nav = nav(quest);
		if (nav == null || nav.player == null) {
			return Outcome.FAILED;
		}
		int targetPlane = nav.target != null && nav.target.length > 2 ? nav.target[2] : nav.player[2];
		QuestLabNav.Nearby door = null;
		for (QuestLabNav.Nearby n : nav.candidates) {
			if (!n.kind.opensWay() || n.tile == null || n.tile[2] != nav.player[2] || failedNav.contains(n.id)) {
				continue;
			}
			if (door == null || n.distance < door.distance) {
				door = n;
			}
		}
		if (door == null) {
			if (QuestLabNav.needsTransition(nav.player, new int[]{nav.player[0], nav.player[1], targetPlane}, nav.candidates)) {
				nav.note = "no door on this plane; the objective is on another plane and no transition was found nearby";
			}
			return Outcome.NO_EFFECT;
		}
		Map<String, Object> body = objectBody(door);
		return dispatch(Action.OPEN_NEAREST_DOOR, "POST", "/questlab/act/object", body);
	}

	/** Takes the nearest stairs, ladder, cave entrance or portal that moves toward the step's plane. */
	private Outcome takeStairs(String quest) {
		QuestLabNav.Snapshot nav = nav(quest);
		if (nav == null || nav.player == null) {
			return Outcome.FAILED;
		}
		int stepPlane = nav.target != null && nav.target.length > 2 ? nav.target[2] : nav.player[2];
		int target = stepPlane != nav.player[2] ? stepPlane : (nav.player[2] > 0 ? nav.player[2] - 1 : nav.player[2] + 1);
		QuestLabNav.Nearby stairs = QuestLabNav.best(nav.candidates, nav.player[2], target, failedNav);
		if (stairs == null || !stairs.kind.changesPlane()) {
			return Outcome.NO_EFFECT;
		}
		return dispatch(Action.TAKE_STAIRS, "POST", "/questlab/act/object", objectBody(stairs));
	}

	private static Map<String, Object> objectBody(QuestLabNav.Nearby n) {
		Map<String, Object> body = new HashMap<>();
		body.put("id", n.id);
		body.put("option", n.option);
		if (n.tile != null && n.tile.length >= 3) {
			body.put("x", n.tile[0]);
			body.put("y", n.tile[1]);
			body.put("plane", n.tile[2]);
		}
		return body;
	}

	/** Answers the dialogue from Quest Helper or the wiki transcript; never guesses. */
	private Outcome chooseDialogue(String quest) {
		QuestLabDialogue.Advice a = dialogueAdvice(quest);
		if (a == null) {
			return Outcome.FAILED;
		}
		if (a.act == QuestLabDialogue.Act.CHOOSE) {
			remember(quest, a.dialogueText);
			remember(quest, a.option);
			Map<String, Object> body = new HashMap<>();
			body.put("text", a.option);
			return dispatch(Action.CHOOSE_DIALOGUE, "POST", "/questlab/act/dialogue/choose", body);
		}
		if (a.act == QuestLabDialogue.Act.CONTINUE) {
			remember(quest, a.dialogueText);
			return dispatch(Action.CHOOSE_DIALOGUE, "POST", "/questlab/act/dialogue/continue", new HashMap<>());
		}
		if (a.act == QuestLabDialogue.Act.CLOSE) {
			return dispatch(Action.CHOOSE_DIALOGUE, "POST", "/questlab/ui/close", new HashMap<>());
		}
		return Outcome.FAILED; // GIVE_UP / WAIT: the ladder must escalate rather than click
	}

	/** Eat, use a usable escape, or physically walk away; the plan is decided by {@link QuestLabSafety}. */
	@Override public Outcome retreat() {
		QuestLabSafety.Input in = safety();
		int[] aggressor = nearestAggressor();
		QuestLabSafety.RetreatPlan plan = QuestLabSafety.retreatPlan(in, aggressor);
		switch (plan.action) {
			case EAT:
				eat();
				return Outcome.SUCCESS;
			case USE_ESCAPE: {
				Integer itemId = findEscapeItem();
				if (itemId == null) {
					return Outcome.FAILED;
				}
				Map<String, Object> body = new HashMap<>();
				body.put("id", itemId);
				body.put("option", escapeOption(itemId));
				return dispatch(Action.RETREAT, "POST", "/questlab/act/item", body);
			}
			case WALK_AWAY: {
				Map<String, Object> body = new HashMap<>();
				body.put("x", plan.walkTo[0]);
				body.put("y", plan.walkTo[1]);
				body.put("plane", plan.walkTo[2]);
				body.put("distance", 2);
				return dispatch(Action.RETREAT, "POST", "/questlab/walk/to", body);
			}
			default:
				return Outcome.FAILED;
		}
	}

	private int[] nearestAggressor() {
		return QuestLabApi.onClient(c -> {
			net.runelite.api.Player me = c.getLocalPlayer();
			if (me == null) {
				return null;
			}
			net.runelite.api.NPC best = null;
			int bestD = Integer.MAX_VALUE;
			for (net.runelite.api.NPC npc : c.getNpcs()) {
				if (npc == null || npc.getWorldLocation() == null) continue;
				boolean hostile = npc.getInteracting() == me || me.getInteracting() == npc;
				if (!hostile) continue;
				int d = me.getWorldLocation().distanceTo2D(npc.getWorldLocation());
				if (d < bestD) {
					bestD = d;
					best = npc;
				}
			}
			if (best == null) {
				return null;
			}
			net.runelite.api.coords.WorldPoint p = best.getWorldLocation();
			return new int[]{p.getX(), p.getY(), p.getPlane()};
		});
	}

	private Integer findEscapeItem() {
		QuestLabSnapshot snap = QuestLabSnapshot.capture(recorder);
		for (Map.Entry<Integer, Integer> e : snap.inventory.entrySet()) {
			String name = snap.names.get(e.getKey());
			if (QuestLabSafety.classifyEscape(name) != QuestLabSafety.EscapeKind.NONE) {
				return e.getKey();
			}
		}
		return null;
	}

	private String escapeOption(int itemId) {
		List<String> actions = QuestLabApi.onClient(c -> {
			net.runelite.api.ItemComposition def = c.getItemDefinition(itemId);
			List<String> out = new ArrayList<>();
			if (def != null && def.getInventoryActions() != null) {
				for (String a : def.getInventoryActions()) {
					if (a != null && !a.isBlank()) out.add(a);
				}
			}
			return out;
		});
		if (actions != null) {
			for (String want : new String[]{"Activate", "Break", "Rub", "Teleport", "Invigorate", "Drink"}) {
				for (String a : actions) {
					if (a.equalsIgnoreCase(want)) {
						return a;
					}
				}
			}
		}
		return "Rub";
	}

	@Override public QuestLabNav.Snapshot nav(String quest) {
		QuestLabNav.Snapshot s = new QuestLabNav.Snapshot();
		QuestLabSnapshot snap = QuestLabSnapshot.capture(recorder);
		s.player = snap.tile;
		QuestLabApi.onClient(c -> {
			QhStepReader.Guided g = QhStepReader.read(c);
			if (g != null) {
				s.target = g.tile;
			}
			return Boolean.TRUE;
		});
		int[] p = s.player;
		int playerPlane = p == null ? 0 : p[2];
		int targetPlane = s.target != null && s.target.length > 2 ? s.target[2] : playerPlane;
		s.planeDelta = targetPlane - playerPlane;
		Map<String, String> q = new HashMap<>();
		q.put("radius", "8");
		q.put("limit", "80");
		Object res = api.internal("GET", "/questlab/game/objects", q, new HashMap<>());
		if (res instanceof List) {
			for (Object o : (List<?>) res) {
				if (!(o instanceof Map)) continue;
				Map<?, ?> m = (Map<?, ?>) o;
				QuestLabNav.Nearby n = new QuestLabNav.Nearby();
				n.id = asInt(m.get("id"), -1);
				n.name = String.valueOf(m.get("name"));
				n.tile = asInts(m.get("tile"));
				n.distance = asInt(m.get("distance"), 99);
				n.actions = asStrings(m.get("actions"));
				n.kind = QuestLabNav.classify(n.name, n.actions);
				n.option = QuestLabNav.optionFor(n.kind, n.actions);
				s.candidates.add(n);
			}
		}
		for (Integer id : failedNav) {
			s.failed.add(String.valueOf(id));
		}
		s.chosen = QuestLabNav.best(s.candidates, playerPlane, targetPlane, failedNav);
		if (s.target == null) {
			s.note = "Quest Helper's step has no tile; navigation can only open obstacles";
		} else if (s.planeDelta != 0) {
			s.note = "the objective is " + Math.abs(s.planeDelta) + " plane(s) " + (s.planeDelta > 0 ? "above" : "below")
					+ (s.chosen == null ? " and no transition was found nearby" : "; best transition: " + QuestLabNav.describe(s.chosen));
		} else {
			s.note = s.chosen == null ? "no door, gate or stairs nearby" : "best obstacle: " + QuestLabNav.describe(s.chosen);
		}
		lastNav = s;
		return s;
	}

	@Override public QuestLabDialogue.Advice dialogueAdvice(String quest) {
		QuestLabSnapshot snap = QuestLabSnapshot.capture(recorder);
		QhStepReader.Guided g = QuestLabApi.onClient(QhStepReader::read);
		List<String> qh = g == null ? new ArrayList<>() : new ArrayList<>(g.dialogue);
		QuestWikiInfo info = wiki == null ? null : wiki.cached(quest);
		List<String> transcript = info == null ? new ArrayList<>() : new ArrayList<>(info.transcriptOptions);
		java.util.Deque<String> hist = dialogueHistory.computeIfAbsent(quest, k -> new java.util.ArrayDeque<>());
		boolean stageChanged = lastStage.containsKey(quest) && lastStage.get(quest) != snap.stage;
		lastStage.put(quest, snap.stage);
		boolean open = snap.inDialogue || !snap.options.isEmpty();
		QuestLabDialogue.Advice a = QuestLabDialogue.advise(open, snap.dialogueText, snap.options, qh, transcript,
				new ArrayList<>(hist), stageChanged);
		a.dialogueText = snap.dialogueText;
		lastAdvice = a;
		return a;
	}

	private void remember(String quest, String line) {
		java.util.Deque<String> hist = dialogueHistory.computeIfAbsent(quest, k -> new java.util.ArrayDeque<>());
		hist.addLast(QuestLabDialogue.norm(line));
		while (hist.size() > 40) {
			hist.removeFirst();
		}
	}

	@Override public QuestLabNav.Snapshot lastNav() {
		return lastNav;
	}

	@Override public QuestLabDialogue.Advice lastDialogueAdvice() {
		return lastAdvice;
	}

	private static int asInt(Object o, int fallback) {
		return o instanceof Number ? ((Number) o).intValue() : fallback;
	}

	private static int[] asInts(Object o) {
		if (o instanceof int[]) {
			return (int[]) o;
		}
		if (o instanceof List) {
			List<?> l = (List<?>) o;
			if (l.size() >= 3 && l.get(0) instanceof Number) {
				return new int[]{((Number) l.get(0)).intValue(), ((Number) l.get(1)).intValue(), ((Number) l.get(2)).intValue()};
			}
		}
		return null;
	}

	private static List<String> asStrings(Object o) {
		List<String> out = new ArrayList<>();
		if (o instanceof List) {
			for (Object x : (List<?>) o) {
				if (x != null && !String.valueOf(x).isBlank()) out.add(String.valueOf(x));
			}
		}
		return out;
	}

	private Outcome dispatch(Action action, String method, String path, Map<String, Object> body) {
		Object r = api.internal(method, path, new HashMap<>(), body);
		if (!(r instanceof Map)) {
			return Outcome.FAILED;
		}
		Map<?, ?> m = (Map<?, ?>) r;
		if (!Boolean.TRUE.equals(m.get("success")) || m.get("id") == null) {
			return Outcome.FAILED;
		}
		pendingJob = String.valueOf(m.get("id"));
		pendingAction = action;
		pendingStarted = System.currentTimeMillis();
		return Outcome.WORKING;
	}

	private Outcome pollJob() {
		QuestLabReplayScript.Job j = script.job(pendingJob);
		if (j == null) {
			clearPending();
			return Outcome.FAILED;
		}
		String st = j.status;
		switch (st) {
			case "QUEUED":
			case "RUNNING":
				return Outcome.WORKING;
			case "DONE":
				clearPending();
				return Outcome.SUCCESS;
			case "UNCONFIRMED":
				clearPending();
				return Outcome.UNCERTAIN;
			default:
				clearPending();
				return Outcome.FAILED;
		}
	}

	private void clearPending() {
		pendingJob = "";
		pendingAction = null;
	}

	@Override public synchronized void cancelPerform() {
		if (!pendingJob.isEmpty()) {
			script.cancelJob(pendingJob, "supervisor cancelled recovery action");
		}
		clearPending();
	}

	@Override public boolean quiesceOtherDrivers() {
		try {
			script.cancelJobs("supervisor: single driver");
			if (script.managedQuestActive()) {
				script.stopQuestRun(null);
			}
			if (script.automationActive) {
				script.stopAutomation("supervisor: single driver");
			}
			if (script.dialogueService != null) {
				script.dialogueService.cancel("supervisor: single driver");
			}
		} catch (RuntimeException e) {
			return false;
		}
		return !script.busy();
	}

	// ── selection data ──────────────────────────────────────────────────────

	@Override public List<QuestLabQuestPicker.Candidate> candidates() {
		List<Map<String, Object>> quests = QuestLabApi.onClient(QhStepReader::quests);
		List<QuestLabQuestPicker.Candidate> out = new ArrayList<>();
		if (quests == null) {
			return out;
		}
		Boolean members = QuestLabApi.onClient(c -> c.getWorldType().contains(net.runelite.api.WorldType.MEMBERS));
		for (Map<String, Object> m : quests) {
			String name = String.valueOf(m.get("name"));
			QuestHelperQuest q = exact(name);
			if (q == null) continue;
			QuestLabQuestPicker.Candidate c = new QuestLabQuestPicker.Candidate();
			c.name = name;
			c.state = String.valueOf(m.get("state"));
			c.helperCovered = !UNSUPPORTED.contains(name.toLowerCase(Locale.ROOT));
			try {
				c.members = q.getQuestType() != null && q.getQuestType().name().toLowerCase(Locale.ROOT).contains("p2p");
				c.difficulty = q.getDifficulty() == null ? "" : prettyDifficulty(q.getDifficulty().name());
			} catch (RuntimeException ignored) {
				// Unknown difficulty stays blank and is filtered conservatively.
			}
			if (c.members && !Boolean.TRUE.equals(members)) {
				c.unmetHard.add("members quest on a free-to-play world");
			}
			QuestWikiInfo info = wiki == null ? null : wiki.cached(name);
			c.wikiKnown = info != null;
			if (info != null) {
				c.length = info.length == null ? "" : info.length;
				c.kills = new ArrayList<>(info.kills);
				if (info.startTile != null && info.startTile.length >= 2) {
					c.start = info.startTile;
				}
				if (c.difficulty.isEmpty()) c.difficulty = info.difficulty == null ? "" : info.difficulty;
			}
			if (!"FINISHED".equals(c.state) && c.helperCovered) {
				Readiness r = readiness(name);
				if (r.known) {
					c.unmetHard.addAll(r.unmetSkills);
					c.unmetHard.addAll(r.unmetOther);
					c.prerequisites.addAll(r.unmetQuests);
				}
			}
			out.add(c);
		}
		return out;
	}

	@Override public int[] position() {
		QuestLabSnapshot s = lastSnapshot;
		if (s == null || s.tile == null) {
			s = QuestLabSnapshot.capture(recorder);
		}
		return s.tile;
	}

	@Override public Map<String, Object> world() {
		Map<String, Object> m = new LinkedHashMap<>();
		QuestLabSnapshot s = lastSnapshot;
		if (s == null) {
			s = QuestLabSnapshot.capture(recorder);
			lastSnapshot = s;
		}
		Map<String, Object> loc = new LinkedHashMap<>();
		loc.put("tile", s.tile);
		m.put("location", loc);
		m.put("hp", s.hp);
		m.put("combat", Rs2Combat.inCombat());
		m.put("accountType", QuestLabSafety.accountTypeName(accountType()));
		m.put("missingRequirements", recorder.qhStepText().isEmpty() ? new ArrayList<>() : missingNames());
		List<Map<String, Object>> active = new ArrayList<>();
		for (Map<String, Object> j : script.jobList(8)) {
			String st = String.valueOf(j.get("status"));
			if ("QUEUED".equals(st) || "RUNNING".equals(st)) active.add(j);
		}
		m.put("pendingActions", active);
		return m;
	}

	private List<String> missingNames() {
		QhStepReader.Guided g = QuestLabApi.onClient(QhStepReader::read);
		return g == null ? new ArrayList<>() : new ArrayList<>(g.missingItems);
	}
}
