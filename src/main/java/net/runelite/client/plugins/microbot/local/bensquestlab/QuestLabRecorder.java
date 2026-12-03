package net.runelite.client.plugins.microbot.local.bensquestlab;

import com.google.gson.Gson;
import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import net.runelite.api.Actor;
import net.runelite.api.ChatMessageType;
import net.runelite.api.Client;
import net.runelite.api.GameState;
import net.runelite.api.Item;
import net.runelite.api.ItemComposition;
import net.runelite.api.ItemContainer;
import net.runelite.api.MenuAction;
import net.runelite.api.NPC;
import net.runelite.api.ObjectComposition;
import net.runelite.api.Player;
import net.runelite.api.QuestState;
import net.runelite.api.Skill;
import net.runelite.api.WorldType;
import net.runelite.api.WorldView;
import net.runelite.api.coords.LocalPoint;
import net.runelite.api.coords.WorldPoint;
import net.runelite.api.events.ChatMessage;
import net.runelite.api.events.HitsplatApplied;
import net.runelite.api.events.ItemContainerChanged;
import net.runelite.api.events.MenuOptionClicked;
import net.runelite.api.events.StatChanged;
import net.runelite.api.events.VarbitChanged;
import net.runelite.api.gameval.InterfaceID;
import net.runelite.api.widgets.Widget;
import net.runelite.client.plugins.microbot.Microbot;
import net.runelite.client.plugins.microbot.local.benactionlog.BenActionLog;
import net.runelite.client.plugins.microbot.questhelper.QuestHelperPlugin;
import net.runelite.client.plugins.microbot.questhelper.questhelpers.QuestHelper;
import net.runelite.client.plugins.microbot.questhelper.questinfo.QuestHelperQuest;
import net.runelite.client.plugins.microbot.questhelper.steps.DetailedQuestStep;
import net.runelite.client.plugins.microbot.questhelper.steps.QuestStep;
import net.runelite.client.util.Text;

/**
 * Quest-focused gameplay recorder. Every hook is called by the plugin from the
 * client thread (RuneLite event bus); markers may come from any thread. Events are
 * kept in a ring for the GUI / Agent Bridge and appended to timeline.jsonl.
 *
 * <p>Privacy: no player names (own or others), and no public/private/clan chat.
 */
final class QuestLabRecorder {
	static final int INVENTORY = 93;
	static final int EQUIPMENT = 94;
	private static final int RING_SIZE = 800;
	private static final int HEARTBEAT_TICKS = 50;
	private static final Set<String> CHAT_TYPES = Set.of("GAMEMESSAGE", "SPAM", "MESBOX", "ENGINE", "DIALOG",
			"ITEM_EXAMINE", "NPC_EXAMINE", "OBJECT_EXAMINE");
	/** Interface groups that open constantly (chatbox, tabs, dialogue we already poll). */
	private static final Set<Integer> NOISY_GROUPS = Set.of(160, 161, 162, 163, 164, 165, 548, 149, 387, 541, 218,
			320, 629, 182, 261, 116, 121, 109, 429, 432, 7, 593, 231, 217, 219, 229, 193, 11, 633, 651, 303, 310, 378);

	private final Gson gson;
	private final BenActionLog log;
	private final QuestVarIndex varIndex = new QuestVarIndex();
	private final AtomicLong seq = new AtomicLong();
	private final ArrayDeque<Map<String, Object>> ring = new ArrayDeque<>();
	private final Map<String, Integer> typeCounts = new ConcurrentHashMap<>();
	private final List<String> stageHistory = new CopyOnWriteArrayList<>();

	// Client-thread state.
	private final Map<QuestHelperQuest, Integer> questVars = new HashMap<>();
	private final Map<QuestHelperQuest, QuestState> questStates = new HashMap<>();
	private final Map<QuestHelperQuest, Integer> varChangeCounts = new HashMap<>();
	private final Map<Skill, Integer> lastXp = new EnumMap<>(Skill.class);
	private final Set<Integer> npcsHitByMe = new HashSet<>();
	private Map<Integer, Integer> lastInv;
	private Map<Integer, Integer> lastEquip;
	private WorldPoint lastCrumb;
	private WorldPoint lastTickPos;
	private int lastRegion = -1;
	private String lastDialogueSig = "";
	private String lastQhSig = "";
	private String lastHintSig = "";
	private int lastAnim = -1;
	private int lastUseItemId = -1;
	private int resyncTicks;
	private int ticksSinceHeartbeat;
	private int qhLookupCooldown;
	private QuestHelperPlugin questHelper;

	// Shared state (read by GUI / bridge / script threads).
	private volatile QuestLabSessionWriter writer;
	private volatile boolean paused;
	private volatile long startedAt;
	private volatile String sessionName = "";
	private volatile String startReason = "";
	private volatile QuestHelperQuest targetQuest;
	private volatile boolean targetFixed;
	private volatile int targetStage = -1;
	private volatile int startStage = -1;
	private volatile int tick;
	private volatile int[] pos;
	private volatile List<String> lastOptions = Collections.emptyList();
	private volatile String qhQuestName = "";
	private volatile String qhStepText = "";
	private volatile String qhStepClass = "";
	private volatile WorldPoint qhStepTile;
	private volatile String lastSummary = "-";
	private volatile int lastMenuSeq = -1;
	/** Bumped on anything a click can cause (dialogue, items, xp, animation, quest progress, interfaces, chat). */
	private final java.util.concurrent.atomic.AtomicInteger effects = new java.util.concurrent.atomic.AtomicInteger();

	volatile int breadcrumbTiles = 6;
	volatile boolean recordChat = true;
	volatile boolean recordCombat = true;
	volatile boolean recordInterfaces = true;

	QuestLabRecorder(Gson gson, BenActionLog log) {
		this.gson = gson;
		this.log = log;
	}

	// ── lifecycle ───────────────────────────────────────────────────────────

	boolean isRecording() {
		return writer != null;
	}

	boolean isPaused() {
		return paused;
	}

	void setPaused(boolean value) {
		if (!isRecording() || paused == value) {
			return;
		}
		if (value) {
			emit(ev("marker", "kind", "PAUSE"));
			paused = true;
		} else {
			paused = false;
			emit(ev("marker", "kind", "RESUME"));
		}
		log.info("Recording " + (value ? "paused" : "resumed"));
	}

	/**
	 * Starts a session. Client thread only.
	 *
	 * @param questHint quest name from config (blank = auto)
	 */
	synchronized Path start(Client client, String questHint, String reason, Map<String, Object> extraMeta) throws IOException {
		if (writer != null) {
			return writer.dir();
		}
		QuestHelperQuest hinted = QuestVarIndex.find(questHint);
		targetFixed = hinted != null;
		targetQuest = hinted;
		if (targetQuest == null) {
			QuestHelperQuest selected = selectedQuestHelperQuest();
			if (selected != null) {
				targetQuest = selected;
				targetFixed = true;
			}
		}
		String stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"));
		sessionName = stamp + "-" + QuestLabPaths.slug(targetQuest == null ? "auto" : targetQuest.getName());
		Path dir = QuestLabPaths.sessions().resolve(sessionName);
		QuestLabSessionWriter w = new QuestLabSessionWriter(dir, gson);

		seq.set(0);
		synchronized (ring) {
			ring.clear();
		}
		typeCounts.clear();
		stageHistory.clear();
		varChangeCounts.clear();
		npcsHitByMe.clear();
		lastDialogueSig = "";
		lastQhSig = "";
		lastHintSig = "";
		lastCrumb = null;
		lastRegion = -1;
		lastAnim = -1;
		paused = false;
		startStage = -1;
		targetStage = -1;
		startedAt = System.currentTimeMillis();
		startReason = reason == null ? "" : reason;
		resync(client);

		writer = w;
		Map<String, Object> meta = sessionMeta(client, extraMeta);
		Map<String, Object> startEv = ev("session_start");
		startEv.putAll(meta);
		emit(startEv);
		w.writeFile("meta.json", gson.toJson(meta));
		log.info("Recording started: " + dir);
		return dir;
	}

	/** Ends the session; safe from any thread. Returns the session folder (or null). */
	synchronized Path stop(String reason, Map<String, Object> extra) {
		QuestLabSessionWriter w = writer;
		if (w == null) {
			return null;
		}
		paused = false;
		Map<String, Object> end = ev("session_end");
		end.put("reason", reason);
		end.put("durationMs", System.currentTimeMillis() - startedAt);
		end.put("events", seq.get());
		end.put("counts", new LinkedHashMap<>(typeCounts));
		if (targetQuest != null) {
			end.put("quest", targetQuest.getName());
			end.put("stage", targetStage);
		}
		if (extra != null) {
			end.putAll(extra);
		}
		emit(end);
		writer = null;
		w.close();
		log.info("Recording saved (" + w.written() + " events" + (w.failures() > 0 ? ", " + w.failures() + " write errors" : "")
				+ "): " + w.dir());
		return w.dir();
	}

	// ── public reads ────────────────────────────────────────────────────────

	String sessionName() {
		return isRecording() ? sessionName : "";
	}

	Path sessionDir() {
		QuestLabSessionWriter w = writer;
		return w == null ? null : w.dir();
	}

	long startedAt() {
		return startedAt;
	}

	long eventCount() {
		return seq.get();
	}

	Map<String, Integer> typeCounts() {
		return new LinkedHashMap<>(typeCounts);
	}

	List<String> stageHistory() {
		return new ArrayList<>(stageHistory);
	}

	QuestHelperQuest targetQuest() {
		return targetQuest;
	}

	int targetStage() {
		return targetStage;
	}

	int startStage() {
		return startStage;
	}

	String qhQuestName() {
		return qhQuestName;
	}

	String qhStepText() {
		return qhStepText;
	}

	String qhStepClass() {
		return qhStepClass;
	}

	WorldPoint qhStepTile() {
		return qhStepTile;
	}

	List<String> lastOptions() {
		return lastOptions;
	}

	String lastSummary() {
		return lastSummary;
	}

	int[] position() {
		return pos;
	}

	QuestVarIndex varIndex() {
		return varIndex;
	}

	/** Monotonic counter of observed effects; the replay waits for it to move after a click. */
	int effects() {
		return effects.get();
	}

	/** Pins the target quest (e.g. when a replay starts for a named quest). */
	void setTargetQuest(QuestHelperQuest quest) {
		if (quest != null) {
			targetQuest = quest;
			targetFixed = true;
		}
	}

	/** Events with seq greater than {@code sinceSeq}, oldest first, at most {@code limit}. */
	List<Map<String, Object>> recent(long sinceSeq, int limit) {
		List<Map<String, Object>> out = new ArrayList<>();
		synchronized (ring) {
			for (Map<String, Object> e : ring) {
				Object s = e.get("seq");
				if (s instanceof Number && ((Number) s).longValue() > sinceSeq) {
					out.add(e);
				}
			}
		}
		if (out.size() > limit) {
			return new ArrayList<>(out.subList(out.size() - limit, out.size()));
		}
		return out;
	}

	/** Long-poll: waits up to {@code waitMs} for events newer than {@code sinceSeq} (agent threads only). */
	List<Map<String, Object>> await(long sinceSeq, int limit, long waitMs) {
		long deadline = System.currentTimeMillis() + Math.max(0, Math.min(waitMs, 30_000L));
		synchronized (ring) {
			while (seq.get() <= sinceSeq && System.currentTimeMillis() < deadline) {
				try {
					ring.wait(Math.max(1, deadline - System.currentTimeMillis()));
				} catch (InterruptedException e) {
					Thread.currentThread().interrupt();
					break;
				}
			}
		}
		return recent(sinceSeq, limit);
	}

	// ── markers / custom events (any thread) ────────────────────────────────

	void marker(String kind, String note) {
		if (!isRecording()) {
			return;
		}
		Map<String, Object> e = ev("marker", "kind", kind);
		if (note != null && !note.isBlank()) {
			e.put("note", note.trim());
		}
		if ("MISTAKE".equals(kind)) {
			e.put("ref", lastMenuSeq);
		}
		emit(e);
		log.info("Marker " + kind + (note == null || note.isBlank() ? "" : ": " + note));
	}

	void custom(String type, Map<String, Object> fields) {
		if (!isRecording() || paused) {
			return;
		}
		Map<String, Object> e = ev(type);
		if (fields != null) {
			e.putAll(fields);
		}
		emit(e);
	}

	/** Dialogue option chosen with a number key (keyboard thread). */
	void onDialogueKey(int index) {
		List<String> options = lastOptions;
		if (!isRecording() || options.isEmpty() || index < 1 || index > options.size()) {
			return;
		}
		Map<String, Object> e = ev("dialogue_choice", "text", options.get(index - 1));
		e.put("index", index);
		e.put("via", "key");
		emit(e);
	}

	// ── event hooks (client thread) ─────────────────────────────────────────

	void onGameTick(Client client) {
		tick = client.getTickCount();
		WorldPoint me = playerPoint(client);
		if (me != null) {
			pos = new int[]{me.getX(), me.getY(), me.getPlane()};
		}
		if (resyncTicks > 0 && --resyncTicks == 0) {
			resync(client);
		}
		pollQuestHelper(client);
		// Dialogue/animation polling also feeds the replay (options + effect counter), so it runs
		// even when nothing is being recorded; emit() is a no-op then.
		pollDialogue(client);
		pollAnimation(client);
		if (!isRecording()) {
			lastTickPos = me;
			return;
		}
		if (me != null) {
			trackMovement(me);
		}
		pollHintArrow(client);
		if (++ticksSinceHeartbeat >= HEARTBEAT_TICKS) {
			ticksSinceHeartbeat = 0;
			Map<String, Object> hb = ev("hb");
			hb.put("hp", client.getBoostedSkillLevel(Skill.HITPOINTS));
			hb.put("prayer", client.getBoostedSkillLevel(Skill.PRAYER));
			hb.put("energy", client.getEnergy() / 100);
			emit(hb);
		}
		lastTickPos = me;
	}

	void onGameStateChanged(Client client, GameState state) {
		if (state == GameState.LOGGED_IN) {
			resyncTicks = 2;
		}
		if (isRecording() && (state == GameState.LOGGED_IN || state == GameState.LOGIN_SCREEN
				|| state == GameState.HOPPING || state == GameState.CONNECTION_LOST)) {
			emit(ev("game_state", "state", state.name()));
		}
	}

	void onMenuOptionClicked(Client client, MenuOptionClicked e) {
		MenuAction action = e.getMenuAction();
		String actionName = action == null ? "UNKNOWN" : action.name();
		String option = clean(e.getMenuOption());
		String target = clean(e.getMenuTarget());
		String kind = classify(actionName, e);

		if ("ITEM".equals(kind) && "Use".equalsIgnoreCase(option) && e.getItemId() > 0) {
			lastUseItemId = e.getItemId();
		}
		if (!isRecording() || paused) {
			return;
		}
		if ("DIALOGUE_CHOICE".equals(kind)) {
			Widget w = e.getWidget();
			String text = w == null ? "" : clean(w.getText());
			if (!text.isEmpty()) {
				Map<String, Object> ev = ev("dialogue_choice", "text", text);
				ev.put("index", w.getIndex());
				ev.put("via", "click");
				emit(ev);
			}
			return;
		}
		if ("CONTINUE".equals(kind) || "OTHER_NOISE".equals(kind)) {
			return;
		}

		Map<String, Object> ev = ev("menu");
		ev.put("kind", kind);
		ev.put("opt", option);
		ev.put("tgt", "PLAYER".equals(kind) || "USE_ON_PLAYER".equals(kind) ? "player" : target);
		ev.put("action", actionName);
		ev.put("id", e.getId());
		if (e.getItemId() > 0) {
			ev.put("itemId", e.getItemId());
		}
		ev.put("p0", e.getParam0());
		ev.put("p1", e.getParam1());
		if (e.getWidgetId() > 0) {
			ev.put("widget", e.getWidgetId());
		}

		switch (kind) {
			case "NPC":
			case "USE_ON_NPC":
				putNpc(client, ev, e.getMenuEntry() == null ? null : e.getMenuEntry().getNpc());
				break;
			case "OBJECT":
			case "USE_ON_OBJECT":
				putObject(client, ev, e.getId(), e.getParam0(), e.getParam1());
				break;
			case "GROUND_ITEM":
			case "USE_ON_GROUND_ITEM":
				ev.put("itemId", e.getId());
				ev.put("name", itemName(client, e.getId()));
				putTile(ev, "tile", sceneToWorld(client, e.getParam0(), e.getParam1()));
				break;
			case "ITEM":
				ev.put("name", itemName(client, e.getItemId()));
				break;
			case "USE_ON_ITEM":
				ev.put("targetItemId", e.getItemId());
				ev.put("name", itemName(client, e.getItemId()));
				break;
			default:
				break;
		}
		if (kind.startsWith("USE_ON_")) {
			int used = selectedItemId(client);
			if (used <= 0) {
				used = lastUseItemId;
			}
			if (used > 0) {
				ev.put("useItemId", used);
				ev.put("useItemName", itemName(client, used));
			}
		}
		emit(ev);
		Object seqValue = ev.get("seq");
		lastMenuSeq = seqValue instanceof Number ? ((Number) seqValue).intValue() : -1;
	}

	void onVarbitChanged(Client client, VarbitChanged e) {
		List<QuestHelperQuest> quests = e.getVarbitId() != -1
				? varIndex.forVarbit(e.getVarbitId())
				: varIndex.forVarp(e.getVarpId());
		if (quests.isEmpty()) {
			return;
		}
		int now = e.getValue();
		for (QuestHelperQuest quest : quests) {
			Integer old = questVars.put(quest, now);
			if (old != null && old == now) {
				continue;
			}
			if (quest == targetQuest) {
				targetStage = now;
				effects.incrementAndGet();
			}
			if (old == null || resyncTicks > 0 || client.getGameState() != GameState.LOGGED_IN) {
				continue;
			}
			varChangeCounts.merge(quest, 1, Integer::sum);
			if (!targetFixed && targetQuest == null) {
				targetQuest = quest;
				startStage = old;
				targetStage = now;
				log.info("Quest detected from progress change: " + quest.getName());
			}
			QuestState state = QuestVarIndex.state(client, quest);
			QuestState prev = questStates.put(quest, state);
			if (!isRecording()) {
				continue;
			}
			Map<String, Object> ev = ev("quest_var", "quest", quest.getName());
			ev.put("enum", quest.name());
			ev.put("var", QuestVarIndex.varType(quest));
			ev.put("varId", QuestVarIndex.varId(quest));
			ev.put("from", old);
			ev.put("to", now);
			if (quest == targetQuest) {
				ev.put("target", true);
			}
			emit(ev);
			stageHistory.add(LocalDateTime.now().format(DateTimeFormatter.ofPattern("HH:mm:ss")) + "  "
					+ quest.getName() + "  " + old + " → " + now);
			if (state != null && state != prev) {
				Map<String, Object> st = ev("quest_state", "quest", quest.getName());
				st.put("from", prev == null ? "?" : prev.name());
				st.put("to", state.name());
				emit(st);
				if (state == QuestState.FINISHED) {
					log.info("Quest complete: " + quest.getName());
				}
			}
		}
	}

	void onItemContainerChanged(Client client, ItemContainerChanged e) {
		int id = e.getContainerId();
		if (id != INVENTORY && id != EQUIPMENT) {
			return;
		}
		Map<Integer, Integer> now = counts(e.getItemContainer());
		Map<Integer, Integer> before = id == INVENTORY ? lastInv : lastEquip;
		if (id == INVENTORY) {
			lastInv = now;
		} else {
			lastEquip = now;
		}
		if (before != null && !before.equals(now)) {
			effects.incrementAndGet();
		}
		if (before == null || !isRecording() || paused) {
			return;
		}
		List<Map<String, Object>> added = new ArrayList<>();
		List<Map<String, Object>> removed = new ArrayList<>();
		Set<Integer> ids = new HashSet<>(before.keySet());
		ids.addAll(now.keySet());
		for (int itemId : ids) {
			int delta = now.getOrDefault(itemId, 0) - before.getOrDefault(itemId, 0);
			if (delta == 0) {
				continue;
			}
			Map<String, Object> entry = new LinkedHashMap<>();
			entry.put("id", itemId);
			entry.put("name", itemName(client, itemId));
			entry.put("qty", Math.abs(delta));
			(delta > 0 ? added : removed).add(entry);
		}
		if (added.isEmpty() && removed.isEmpty()) {
			return;
		}
		Map<String, Object> ev = ev("inv", "c", id == INVENTORY ? "inv" : "equip");
		if (!added.isEmpty()) {
			ev.put("add", added);
		}
		if (!removed.isEmpty()) {
			ev.put("rem", removed);
		}
		emit(ev);
	}

	void onChatMessage(ChatMessage e) {
		if (!isRecording() || paused || !recordChat) {
			return;
		}
		ChatMessageType type = e.getType();
		if (type == null || !CHAT_TYPES.contains(type.name())) {
			return;
		}
		String msg = clean(e.getMessage());
		if (msg.isEmpty()) {
			return;
		}
		Map<String, Object> ev = ev("chat", "ctype", type.name());
		ev.put("msg", msg);
		emit(ev);
	}

	void onStatChanged(StatChanged e) {
		Skill skill = e.getSkill();
		if (skill == null) {
			return;
		}
		Integer old = lastXp.put(skill, e.getXp());
		if (old != null && e.getXp() > old) {
			effects.incrementAndGet();
		}
		if (old == null || e.getXp() <= old || !isRecording() || paused) {
			return;
		}
		Map<String, Object> ev = ev("xp", "skill", skill.getName());
		ev.put("delta", e.getXp() - old);
		ev.put("level", e.getLevel());
		emit(ev);
	}

	void onWidgetLoaded(int groupId) {
		if (!NOISY_GROUPS.contains(groupId)) {
			effects.incrementAndGet();
		}
		if (!isRecording() || paused || !recordInterfaces || resyncTicks > 0 || NOISY_GROUPS.contains(groupId)) {
			return;
		}
		emit(ev("iface", "group", groupId));
	}

	void onWidgetClosed(int groupId) {
		if (!isRecording() || paused || !recordInterfaces || NOISY_GROUPS.contains(groupId)) {
			return;
		}
		Map<String, Object> ev = ev("iface", "group", groupId);
		ev.put("closed", true);
		emit(ev);
	}

	void onHitsplat(Client client, HitsplatApplied e) {
		if (!isRecording() || paused || !recordCombat || e.getHitsplat() == null) {
			return;
		}
		Actor actor = e.getActor();
		Player me = client.getLocalPlayer();
		if (actor != null && actor == me) {
			emit(ev("hit", "taken", e.getHitsplat().getAmount()));
		} else if (actor instanceof NPC && e.getHitsplat().isMine()) {
			NPC npc = (NPC) actor;
			npcsHitByMe.add(npc.getIndex());
			Map<String, Object> ev = ev("hit", "dealt", e.getHitsplat().getAmount());
			ev.put("npcId", npc.getId());
			ev.put("npc", npc.getName());
			emit(ev);
		}
	}

	void onActorDeath(Client client, Actor actor) {
		if (!isRecording() || paused || !recordCombat || !(actor instanceof NPC)) {
			return;
		}
		NPC npc = (NPC) actor;
		if (!npcsHitByMe.remove(npc.getIndex())) {
			return;
		}
		Map<String, Object> ev = ev("kill", "npcId", npc.getId());
		ev.put("npc", npc.getName());
		putTile(ev, "tile", npcPoint(client, npc));
		emit(ev);
	}

	// ── polling (client thread) ─────────────────────────────────────────────

	private void trackMovement(WorldPoint me) {
		if (lastTickPos != null) {
			boolean planeChange = lastTickPos.getPlane() != me.getPlane();
			int jump = lastTickPos.getPlane() == me.getPlane() ? lastTickPos.distanceTo2D(me) : Integer.MAX_VALUE;
			if (planeChange || jump > 15) {
				Map<String, Object> ev = ev("move", "jump", true);
				putTile(ev, "from", lastTickPos);
				if (planeChange) {
					ev.put("plane", true);
				}
				emit(ev);
				lastCrumb = me;
			}
		}
		if (lastCrumb == null || lastCrumb.getPlane() != me.getPlane()
				|| lastCrumb.distanceTo2D(me) >= Math.max(2, breadcrumbTiles)) {
			if (lastCrumb == null || !lastCrumb.equals(me)) {
				emit(ev("move"));
			}
			lastCrumb = me;
		}
		int region = me.getRegionID();
		if (region != lastRegion) {
			if (lastRegion != -1) {
				emit(ev("region", "region", region));
			}
			lastRegion = region;
		}
	}

	private void pollDialogue(Client client) {
		String npcName = widgetText(client, InterfaceID.ChatLeft.NAME);
		String npcText = widgetText(client, InterfaceID.ChatLeft.TEXT);
		String playerText = widgetText(client, InterfaceID.ChatRight.TEXT);
		String message = widgetText(client, InterfaceID.Messagebox.TEXT);
		String objectBox = widgetText(client, InterfaceID.Objectbox.TEXT);
		List<String> options = new ArrayList<>();
		String title = "";
		Widget menu = client.getWidget(InterfaceID.Chatmenu.OPTIONS);
		if (menu != null && !menu.isHidden()) {
			Widget[] children = menu.getDynamicChildren();
			if (children != null) {
				for (int i = 0; i < children.length; i++) {
					String t = children[i] == null ? "" : clean(children[i].getText());
					if (t.isEmpty()) {
						continue;
					}
					if (i == 0) {
						title = t;
					} else {
						options.add(t);
					}
				}
			}
		}
		lastOptions = options.isEmpty() ? Collections.emptyList() : Collections.unmodifiableList(options);
		String sig = npcName + "|" + npcText + "|" + playerText + "|" + message + "|" + objectBox + "|" + options;
		if (sig.equals(lastDialogueSig)) {
			return;
		}
		lastDialogueSig = sig;
		effects.incrementAndGet();
		if (paused || (npcText.isEmpty() && playerText.isEmpty() && message.isEmpty() && objectBox.isEmpty() && options.isEmpty())) {
			return;
		}
		Map<String, Object> ev = ev("dialogue");
		if (!npcText.isEmpty()) {
			ev.put("kind", "npc");
			ev.put("speaker", npcName);
			ev.put("text", npcText);
		} else if (!playerText.isEmpty()) {
			ev.put("kind", "player");
			ev.put("text", playerText);
		} else if (!options.isEmpty()) {
			ev.put("kind", "options");
			ev.put("title", title);
		} else if (!objectBox.isEmpty()) {
			ev.put("kind", "item");
			ev.put("text", objectBox);
		} else {
			ev.put("kind", "message");
			ev.put("text", message);
		}
		if (!options.isEmpty()) {
			ev.put("options", options);
		}
		emit(ev);
	}

	private void pollQuestHelper(Client client) {
		if (questHelper == null || qhLookupCooldown-- <= 0) {
			qhLookupCooldown = 25;
			try {
				questHelper = Microbot.getPlugin(QuestHelperPlugin.class);
			} catch (RuntimeException | LinkageError ex) {
				questHelper = null;
			}
		}
		QuestHelperPlugin qh = questHelper;
		QuestHelper selected = null;
		try {
			selected = qh == null ? null : qh.getSelectedQuest();
		} catch (RuntimeException ignored) {
		}
		if (selected == null) {
			qhQuestName = "";
			qhStepText = "";
			qhStepClass = "";
			qhStepTile = null;
			lastQhSig = "";
			return;
		}
		String questName;
		QuestStep step;
		try {
			questName = selected.getQuest() == null ? "?" : selected.getQuest().getName();
			QuestStep current = selected.getCurrentStep();
			QuestStep active = current == null ? null : current.getActiveStep();
			step = active != null ? active : current;
		} catch (RuntimeException ex) {
			return;
		}
		if (!targetFixed && targetQuest == null && selected.getQuest() != null) {
			targetQuest = selected.getQuest();
			targetFixed = true;
			targetStage = QuestVarIndex.value(client, targetQuest);
			if (startStage < 0) {
				startStage = targetStage;
			}
		}
		String text = stepText(step);
		WorldPoint tile = null;
		if (step instanceof DetailedQuestStep) {
			try {
				DetailedQuestStep d = (DetailedQuestStep) step;
				tile = d.getDefinedPoint() == null ? null : d.getDefinedPoint().getWorldPoint();
			} catch (RuntimeException ignored) {
			}
		}
		qhQuestName = questName;
		qhStepText = text;
		qhStepClass = step == null ? "" : step.getClass().getSimpleName();
		qhStepTile = tile;
		String sig = questName + "|" + qhStepClass + "|" + text + "|" + tile;
		if (sig.equals(lastQhSig)) {
			return;
		}
		lastQhSig = sig;
		if (!isRecording() || paused) {
			return;
		}
		Map<String, Object> ev = ev("qh_step", "quest", questName);
		ev.put("step", qhStepClass);
		ev.put("text", text);
		putTile(ev, "tile", tile);
		Integer npcId = intField(step, "npcID");
		if (npcId != null) {
			ev.put("npcId", npcId);
		}
		Integer objectId = intField(step, "objectID");
		if (objectId != null) {
			ev.put("objId", objectId);
		}
		emit(ev);
	}

	private void pollHintArrow(Client client) {
		if (!client.hasHintArrow()) {
			if (!lastHintSig.isEmpty()) {
				lastHintSig = "";
				emit(ev("hint", "cleared", true));
			}
			return;
		}
		NPC npc = client.getHintArrowNpc();
		WorldPoint point = client.getHintArrowPoint();
		String sig = (npc == null ? "" : "npc" + npc.getId()) + "|" + point;
		if (sig.equals(lastHintSig)) {
			return;
		}
		lastHintSig = sig;
		if (paused) {
			return;
		}
		Map<String, Object> ev = ev("hint");
		if (npc != null) {
			ev.put("npcId", npc.getId());
			ev.put("npc", npc.getName());
			putTile(ev, "tile", npcPoint(client, npc));
		} else {
			putTile(ev, "tile", point);
		}
		emit(ev);
	}

	private void pollAnimation(Client client) {
		Player me = client.getLocalPlayer();
		int anim = me == null ? -1 : me.getAnimation();
		if (anim != lastAnim && anim != -1) {
			effects.incrementAndGet();
			if (!paused) {
				emit(ev("anim", "anim", anim));
			}
		}
		lastAnim = anim;
	}

	// ── helpers ─────────────────────────────────────────────────────────────

	private void resync(Client client) {
		questVars.clear();
		questStates.clear();
		lastInv = counts(client.getItemContainer(INVENTORY));
		lastEquip = counts(client.getItemContainer(EQUIPMENT));
		lastXp.clear();
		for (Skill skill : Skill.values()) {
			try {
				lastXp.put(skill, client.getSkillExperience(skill));
			} catch (RuntimeException ignored) {
			}
		}
		if (client.getGameState() != GameState.LOGGED_IN) {
			return;
		}
		for (QuestHelperQuest quest : QuestHelperQuest.values()) {
			int v = QuestVarIndex.value(client, quest);
			if (v >= 0) {
				questVars.put(quest, v);
			}
		}
		if (targetQuest != null) {
			targetStage = QuestVarIndex.value(client, targetQuest);
			questStates.put(targetQuest, QuestVarIndex.state(client, targetQuest));
			if (startStage < 0 || !isRecording()) {
				startStage = targetStage;
			}
		}
	}

	private Map<String, Object> sessionMeta(Client client, Map<String, Object> extra) {
		Map<String, Object> meta = new LinkedHashMap<>();
		meta.put("plugin", "Bens Quest Lab " + BensQuestLabPlugin.version);
		meta.put("session", sessionName);
		meta.put("startedAt", startedAt);
		meta.put("reason", startReason);
		if (targetQuest != null) {
			meta.put("quest", targetQuest.getName());
			meta.put("questEnum", targetQuest.name());
			meta.put("var", QuestVarIndex.varType(targetQuest));
			meta.put("varId", QuestVarIndex.varId(targetQuest));
			meta.put("stage", targetStage);
			QuestState st = questStates.get(targetQuest);
			meta.put("state", st == null ? "?" : st.name());
		} else {
			meta.put("quest", "");
		}
		meta.put("questFixed", targetFixed);
		meta.put("qhSelected", qhQuestName);
		meta.put("world", client.getWorld());
		meta.put("members", client.getWorldType() != null && client.getWorldType().contains(WorldType.MEMBERS));
		Player me = client.getLocalPlayer();
		meta.put("combatLevel", me == null ? 0 : me.getCombatLevel());
		Map<String, Integer> skills = new LinkedHashMap<>();
		for (Skill skill : Skill.values()) {
			try {
				skills.put(skill.getName(), client.getRealSkillLevel(skill));
			} catch (RuntimeException ignored) {
			}
		}
		meta.put("skills", skills);
		meta.put("inventory", itemList(client, lastInv));
		meta.put("equipment", itemList(client, lastEquip));
		putTile(meta, "p", playerPoint(client));
		if (extra != null) {
			meta.putAll(extra);
		}
		return meta;
	}

	private List<Map<String, Object>> itemList(Client client, Map<Integer, Integer> items) {
		List<Map<String, Object>> out = new ArrayList<>();
		if (items == null) {
			return out;
		}
		for (Map.Entry<Integer, Integer> e : items.entrySet()) {
			Map<String, Object> m = new LinkedHashMap<>();
			m.put("id", e.getKey());
			m.put("name", itemName(client, e.getKey()));
			m.put("qty", e.getValue());
			out.add(m);
		}
		return out;
	}

	private Map<String, Object> ev(String type, Object... kv) {
		Map<String, Object> e = new LinkedHashMap<>();
		e.put("type", type);
		e.put("t", System.currentTimeMillis());
		e.put("tick", tick);
		int[] p = pos;
		if (p != null) {
			e.put("p", p);
		}
		for (int i = 0; i + 1 < kv.length; i += 2) {
			e.put(String.valueOf(kv[i]), kv[i + 1]);
		}
		return e;
	}

	private void emit(Map<String, Object> e) {
		QuestLabSessionWriter w = writer;
		if (w == null) {
			return;
		}
		long n = seq.incrementAndGet();
		e.put("seq", n);
		synchronized (ring) {
			ring.addLast(e);
			while (ring.size() > RING_SIZE) {
				ring.removeFirst();
			}
			ring.notifyAll();
		}
		typeCounts.merge(String.valueOf(e.get("type")), 1, Integer::sum);
		lastSummary = summarize(e);
		w.write(e);
	}

	/** One-line human summary of an event (GUI timeline + overlay). */
	static String summarize(Map<String, Object> e) {
		String type = String.valueOf(e.get("type"));
		switch (type) {
			case "menu": {
				String s = e.get("opt") + " " + e.get("tgt");
				Object use = e.get("useItemName");
				return (use != null ? "Use " + use + " → " : "") + s.trim();
			}
			case "dialogue": {
				Object text = e.get("text");
				Object speaker = e.get("speaker");
				Object options = e.get("options");
				String head = speaker != null && !String.valueOf(speaker).isEmpty() ? speaker + ": " : "";
				return text != null ? head + text : "Options " + options;
			}
			case "dialogue_choice":
				return "Chose “" + e.get("text") + "”";
			case "quest_var":
				return e.get("quest") + " " + e.get("from") + " → " + e.get("to");
			case "quest_state":
				return e.get("quest") + " " + e.get("from") + " → " + e.get("to");
			case "inv":
				return e.get("c") + (e.containsKey("add") ? " +" + names(e.get("add")) : "")
						+ (e.containsKey("rem") ? " -" + names(e.get("rem")) : "");
			case "move":
				return Boolean.TRUE.equals(e.get("jump")) ? "Moved (teleport/stairs) to " + tile(e.get("p")) : "At " + tile(e.get("p"));
			case "qh_step":
				return "QH: " + e.get("text");
			case "marker":
				return "Marker " + e.get("kind") + (e.containsKey("note") ? ": " + e.get("note") : "");
			case "chat":
				return String.valueOf(e.get("msg"));
			case "xp":
				return e.get("skill") + " +" + e.get("delta") + " xp";
			case "hint":
				return Boolean.TRUE.equals(e.get("cleared")) ? "Hint arrow cleared"
						: "Hint arrow " + (e.containsKey("npc") ? e.get("npc") : tile(e.get("tile")));
			case "auto":
				return "Auto: " + e.get("what");
			default:
				return type;
		}
	}

	private static String names(Object list) {
		if (!(list instanceof List)) {
			return "";
		}
		List<String> out = new ArrayList<>();
		for (Object o : (List<?>) list) {
			if (o instanceof Map) {
				Map<?, ?> m = (Map<?, ?>) o;
				out.add(m.get("name") + " x" + m.get("qty"));
			}
		}
		return String.join(", ", out);
	}

	private static String tile(Object p) {
		if (p instanceof int[]) {
			int[] a = (int[]) p;
			return a.length >= 3 ? a[0] + "," + a[1] + "," + a[2] : "?";
		}
		if (p instanceof List) {
			List<?> l = (List<?>) p;
			StringBuilder sb = new StringBuilder();
			for (Object o : l) {
				if (sb.length() > 0) {
					sb.append(',');
				}
				sb.append(o instanceof Number ? String.valueOf(((Number) o).intValue()) : String.valueOf(o));
			}
			return sb.toString();
		}
		return "?";
	}

	static String classify(String actionName, MenuOptionClicked e) {
		if (actionName.startsWith("NPC_") || "EXAMINE_NPC".equals(actionName)) {
			return "NPC";
		}
		if (actionName.startsWith("GAME_OBJECT_") || "EXAMINE_OBJECT".equals(actionName)) {
			return "OBJECT";
		}
		if (actionName.startsWith("GROUND_ITEM_") || "EXAMINE_ITEM_GROUND".equals(actionName)) {
			return "GROUND_ITEM";
		}
		if (actionName.startsWith("WIDGET_TARGET_ON_")) {
			String rest = actionName.substring("WIDGET_TARGET_ON_".length());
			switch (rest) {
				case "GAME_OBJECT":
					return "USE_ON_OBJECT";
				case "WIDGET":
					return "USE_ON_ITEM";
				default:
					return "USE_ON_" + rest;
			}
		}
		if ("WIDGET_CONTINUE".equals(actionName)) {
			int group = e.getWidgetId() >>> 16;
			return group == (InterfaceID.Chatmenu.OPTIONS >>> 16) ? "DIALOGUE_CHOICE" : "CONTINUE";
		}
		if ("WALK".equals(actionName)) {
			return "WALK";
		}
		if (actionName.startsWith("PLAYER_")) {
			return "PLAYER";
		}
		if ("CANCEL".equals(actionName)) {
			return "OTHER_NOISE";
		}
		if (e.getItemId() > 0 && (actionName.startsWith("CC_OP") || actionName.startsWith("WIDGET")
				|| actionName.startsWith("ITEM_") || "WIDGET_TARGET".equals(actionName))) {
			return "ITEM";
		}
		if (actionName.startsWith("CC_OP") || actionName.startsWith("WIDGET")) {
			return "WIDGET";
		}
		return "OTHER";
	}

	/** The quest open in Quest Helper's panel, or null. Client thread. */
	private QuestHelperQuest selectedQuestHelperQuest() {
		try {
			QuestHelperPlugin qh = questHelper != null ? questHelper : Microbot.getPlugin(QuestHelperPlugin.class);
			QuestHelper selected = qh == null ? null : qh.getSelectedQuest();
			return selected == null ? null : selected.getQuest();
		} catch (RuntimeException | LinkageError e) {
			return null;
		}
	}

	private static String stepText(QuestStep step) {
		if (step == null) {
			return "";
		}
		try {
			List<String> lines = step.getText();
			if (lines == null || lines.isEmpty()) {
				return "";
			}
			return clean(String.join(" ", lines));
		} catch (RuntimeException e) {
			return "";
		}
	}

	/** Reads a protected int id field (npcID / objectID) from a Quest Helper step. */
	private static Integer intField(Object target, String name) {
		if (target == null) {
			return null;
		}
		Class<?> c = target.getClass();
		while (c != null && c != Object.class) {
			try {
				Field f = c.getDeclaredField(name);
				f.setAccessible(true);
				Object v = f.get(target);
				return v instanceof Integer ? (Integer) v : null;
			} catch (NoSuchFieldException e) {
				c = c.getSuperclass();
			} catch (ReflectiveOperationException | RuntimeException e) {
				return null;
			}
		}
		return null;
	}

	private void putNpc(Client client, Map<String, Object> ev, NPC npc) {
		if (npc == null) {
			return;
		}
		ev.put("npcId", npc.getId());
		ev.put("name", npc.getName());
		putTile(ev, "tile", npcPoint(client, npc));
	}

	private void putObject(Client client, Map<String, Object> ev, int objectId, int sceneX, int sceneY) {
		ev.put("objId", objectId);
		try {
			ObjectComposition def = client.getObjectDefinition(objectId);
			if (def != null && def.getImpostorIds() != null) {
				ObjectComposition imp = def.getImpostor();
				if (imp != null) {
					def = imp;
				}
			}
			if (def != null) {
				ev.put("name", def.getName());
			}
		} catch (RuntimeException ignored) {
		}
		putTile(ev, "tile", sceneToWorld(client, sceneX, sceneY));
	}

	private static void putTile(Map<String, Object> ev, String key, WorldPoint p) {
		if (p != null) {
			ev.put(key, new int[]{p.getX(), p.getY(), p.getPlane()});
		}
	}

	static WorldPoint playerPoint(Client client) {
		Player me = client.getLocalPlayer();
		if (me == null) {
			return null;
		}
		try {
			if (client.isInInstancedRegion() && me.getLocalLocation() != null) {
				return WorldPoint.fromLocalInstance(client, me.getLocalLocation());
			}
		} catch (RuntimeException ignored) {
		}
		return me.getWorldLocation();
	}

	private static WorldPoint npcPoint(Client client, NPC npc) {
		try {
			if (client.isInInstancedRegion() && npc.getLocalLocation() != null) {
				return WorldPoint.fromLocalInstance(client, npc.getLocalLocation());
			}
		} catch (RuntimeException ignored) {
		}
		return npc.getWorldLocation();
	}

	private static WorldPoint sceneToWorld(Client client, int sceneX, int sceneY) {
		try {
			WorldView wv = client.getTopLevelWorldView();
			if (wv == null) {
				return null;
			}
			if (wv.isInstance()) {
				LocalPoint lp = LocalPoint.fromScene(sceneX, sceneY, wv);
				return WorldPoint.fromLocalInstance(client, lp);
			}
			return WorldPoint.fromScene(wv, sceneX, sceneY, wv.getPlane());
		} catch (RuntimeException e) {
			return null;
		}
	}

	private static int selectedItemId(Client client) {
		try {
			Widget w = client.getSelectedWidget();
			return w == null ? -1 : w.getItemId();
		} catch (RuntimeException e) {
			return -1;
		}
	}

	private static String itemName(Client client, int itemId) {
		if (itemId <= 0) {
			return "";
		}
		try {
			ItemComposition def = client.getItemDefinition(itemId);
			return def == null ? "" : def.getName();
		} catch (RuntimeException e) {
			return "";
		}
	}

	private static Map<Integer, Integer> counts(ItemContainer container) {
		Map<Integer, Integer> out = new LinkedHashMap<>();
		if (container == null) {
			return out;
		}
		for (Item item : container.getItems()) {
			if (item == null || item.getId() <= 0) {
				continue;
			}
			out.merge(item.getId(), Math.max(1, item.getQuantity()), Integer::sum);
		}
		return out;
	}

	private static String widgetText(Client client, int componentId) {
		Widget w = client.getWidget(componentId);
		if (w == null || w.isHidden()) {
			return "";
		}
		return clean(w.getText());
	}

	static String clean(String s) {
		if (s == null) {
			return "";
		}
		return Text.removeTags(s.replace("<br>", " ")).replaceAll("\\s+", " ").trim();
	}
}
