package net.runelite.client.plugins.microbot.local.bensquestlab;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import java.awt.event.KeyEvent;
import java.awt.event.MouseWheelEvent;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import net.runelite.api.Client;
import net.runelite.api.GameState;
import net.runelite.api.Item;
import net.runelite.api.ItemContainer;
import net.runelite.api.MenuEntry;
import net.runelite.api.Skill;
import net.runelite.api.coords.WorldPoint;
import net.runelite.api.events.ItemContainerChanged;
import net.runelite.api.events.MenuOptionClicked;
import net.runelite.api.widgets.Widget;
import net.runelite.client.input.KeyListener;
import net.runelite.client.input.MouseWheelListener;
import net.runelite.client.plugins.microbot.Microbot;

/**
 * Learns the player's own preferences from manual play: which menu option they pick on each target, left versus
 * right click, game keys and shortcuts, inventory layouts, banks, teleports and transports, and when they eat.
 *
 * <p>It records <b>what</b> was chosen and in what game context, never cursor paths or timing, never typed characters,
 * chat, passwords or PINs. Clicks issued by automation (Quest Lab jobs, runs, or Microbot's synthetic menu invokes) are
 * skipped. A preference needs repeated, uncorrected evidence across sessions before it is called reliable, and the user's
 * explicit settings always win over anything learned.
 */
final class QuestLabPlaystyle {
	static final int PROFILE_VERSION = 1;
	private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();
	private static final Gson LINE = new Gson();
	private static final Set<String> SKILL_OPTIONS = Set.of("chop down", "mine", "net", "bait", "lure", "cage", "harpoon",
			"small net", "big net", "fish", "pick", "steal-from", "pickpocket", "cook", "smelt", "craft", "fletch", "light",
			"catch", "search for traps", "lay", "check", "harvest", "rake", "plant", "build");
	private static final Set<String> TRANSPORT_OPTIONS = Set.of("climb-up", "climb-down", "climb", "board", "travel", "enter",
			"exit", "squeeze-through", "jump", "cross", "teleport", "rub", "break", "open", "pass", "ride", "use");

	private final Path dir;
	private final BensQuestLabConfig config;
	private final BooleanSupplier automationBusy;
	private final Supplier<String> questName;
	private final ExecutorService writer = Executors.newSingleThreadExecutor(r -> {
		Thread t = new Thread(r, "BensQuestLab-Playstyle");
		t.setDaemon(true);
		return t;
	});

	private volatile Path session;
	private volatile long sessionStarted;
	private volatile int events;
	private int seq;
	// Flags refreshed each game tick; read from the AWT key/wheel threads.
	private volatile boolean loggedIn;
	private volatile boolean typingContext;
	private volatile boolean dialogueOptions;
	private volatile boolean shiftDown;
	private volatile List<Integer> visibleGroups = Collections.emptyList();
	private boolean bankWasOpen;
	private Map<Integer, Integer> lastLayout = new LinkedHashMap<>();
	private Map<Integer, Integer> lastCounts = new LinkedHashMap<>();
	private long lastAutomationAt;
	private final List<Pending> pending = new ArrayList<>();
	private Map<String, Object> lastClick;
	private long lastClickAt;
	private long lastWheelAt;

	private static final class Pending {
		int seq;
		int dueTick;
		int[] tile;
		Map<Integer, Integer> inventory;
		List<Integer> groups;
	}

	QuestLabPlaystyle(Path dir, BensQuestLabConfig config, BooleanSupplier automationBusy, Supplier<String> questName) {
		this.dir = dir;
		this.config = config;
		this.automationBusy = automationBusy;
		this.questName = questName;
	}

	static Path defaultDir() {
		return QuestLabPaths.root().resolve("playstyle");
	}

	// ── recording lifecycle ─────────────────────────────────────────────────

	synchronized Map<String, Object> start() {
		if (session != null) return QuestLabApi.msg(false, "already recording " + session.getFileName());
		try {
			Files.createDirectories(dir.resolve("sessions"));
		} catch (IOException e) {
			return QuestLabApi.msg(false, "could not create the playstyle folder: " + e.getMessage());
		}
		String name = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")) + ".jsonl";
		session = dir.resolve("sessions").resolve(name);
		sessionStarted = System.currentTimeMillis();
		events = 0;
		seq = 0;
		pending.clear();
		Map<String, Object> m = QuestLabApi.msg(true, "recording your manual play to " + name);
		m.put("session", name);
		return m;
	}

	synchronized Map<String, Object> stop() {
		if (session == null) return QuestLabApi.msg(false, "not recording");
		Map<String, Object> m = QuestLabApi.msg(true, "stopped; " + events + " event(s) in " + session.getFileName());
		m.put("session", session.getFileName().toString());
		session = null;
		return m;
	}

	boolean recording() {
		return session != null;
	}

	Map<String, Object> status() {
		Map<String, Object> m = new LinkedHashMap<>();
		Path s = session;
		m.put("recording", s != null);
		m.put("session", s == null ? "" : s.getFileName().toString());
		m.put("events", events);
		m.put("startedAt", s == null ? 0 : sessionStarted);
		m.put("learnSetting", config.learnPlaystyle());
		m.put("sessions", sessionFiles().stream().map(p -> p.getFileName().toString()).collect(Collectors.toList()));
		m.put("captures", List.of("manual menu clicks with target, option, menu position, available options, interface, location, "
				+ "activity and outcome", "game keys (F-keys, Esc, Enter, Space, arrows; digits only on dialogue options)",
				"scroll direction", "inventory layout after manual rearranging and after banking", "corrections (Cancel or a "
				+ "different option on the same target within 3 seconds)"));
		m.put("neverCaptures", List.of("cursor paths or timing", "typed characters", "chat", "passwords, PINs or codes",
				"input while a text prompt is open", "automated clicks"));
		return m;
	}

	/** Seconds-level sanity for what may be recorded right now. */
	private boolean active() {
		return session != null && config.learnPlaystyle() && loggedIn;
	}

	private boolean automated() {
		return automationBusy.getAsBoolean() || Microbot.targetMenu != null
				|| System.currentTimeMillis() - lastAutomationAt < 1200;
	}

	void noteAutomation() {
		lastAutomationAt = System.currentTimeMillis();
	}

	// ── event hooks (client thread unless noted) ────────────────────────────

	void onGameTick(Client c) {
		loggedIn = c.getGameState() == GameState.LOGGED_IN;
		if (!loggedIn) return;
		if (automationBusy.getAsBoolean()) lastAutomationAt = System.currentTimeMillis();
		Widget prompt = c.getWidget(net.runelite.api.gameval.InterfaceID.Chatbox.MES_TEXT);
		boolean promptOpen = prompt != null && !prompt.isHidden() && prompt.getText() != null && !prompt.getText().isBlank();
		Widget pin = c.getWidget(213, 0);
		typingContext = promptOpen || (pin != null && !pin.isHidden());
		Widget options = c.getWidget(219, 1);
		dialogueOptions = options != null && !options.isHidden();
		visibleGroups = groups(c);
		Widget bank = c.getWidget(12, 1);
		boolean bankOpen = bank != null && !bank.isHidden();
		if (bankWasOpen && !bankOpen && active() && !automated()) {
			Map<String, Object> ev = base(c, "inventory_layout");
			ev.put("reason", "after banking");
			ev.put("layout", layout(c));
			emit(ev);
		}
		bankWasOpen = bankOpen;
		resolveOutcomes(c);
	}

	void onMenuOptionClicked(Client c, MenuOptionClicked e) {
		if (!active()) return;
		if (automated()) {
			lastAutomationAt = System.currentTimeMillis();
			return;
		}
		String option = clean(e.getMenuOption());
		String target = clean(e.getMenuTarget());
		String kind = QuestLabRecorder.classify(e.getMenuAction() == null ? "UNKNOWN" : e.getMenuAction().name(), e);
		if ("OTHER_NOISE".equals(kind) && !"cancel".equalsIgnoreCase(option)) return;
		Map<String, Object> ev = base(c, "click");
		ev.put("kind", kind);
		ev.put("option", option);
		ev.put("target", "PLAYER".equals(kind) || "USE_ON_PLAYER".equals(kind) ? "player" : target);
		ev.put("id", e.getId());
		if (e.getItemId() > 0) ev.put("itemId", e.getItemId());
		if (e.getWidgetId() > 0) {
			ev.put("widgetGroup", e.getWidgetId() >>> 16);
			ev.put("widget", e.getWidgetId());
			int group = e.getWidgetId() >>> 16;
			if (group == 149 || group == 15) ev.put("slot", e.getParam0());
		}
		boolean menuOpen = c.isMenuOpen();
		ev.put("rightClickMenu", menuOpen);
		ev.put("shift", shiftDown);
		MenuEntry[] entries = c.getMenuEntries();
		if (entries != null) {
			List<String> forTarget = new ArrayList<>();
			int index = -1;
			for (int i = entries.length - 1, row = 0; i >= 0; i--, row++) {
				MenuEntry me = entries[i];
				if (me == null) continue;
				if (clean(me.getTarget()).equalsIgnoreCase(target) && !forTarget.contains(clean(me.getOption()))) {
					forTarget.add(clean(me.getOption()));
				}
				if (me.getIdentifier() == e.getId() && clean(me.getOption()).equalsIgnoreCase(option)
						&& clean(me.getTarget()).equalsIgnoreCase(target) && index < 0) {
					index = row;
				}
			}
			ev.put("availableOptions", forTarget);
			ev.put("menuRow", index);
			ev.put("menuSize", entries.length);
		}
		net.runelite.api.Point mouse = c.getMouseCanvasPosition();
		if (mouse != null) ev.put("canvas", new int[]{mouse.getX(), mouse.getY()});
		ev.put("activity", activity(kind, option, target, c));
		if ("Eat".equalsIgnoreCase(option) || "Drink".equalsIgnoreCase(option)) {
			int max = Math.max(1, c.getRealSkillLevel(Skill.HITPOINTS));
			ev.put("hpPercent", c.getBoostedSkillLevel(Skill.HITPOINTS) * 100 / max);
		}
		// A different option on the same target within 3 s, or Cancel, means the previous click was a correction.
		long now = System.currentTimeMillis();
		if (lastClick != null && now - lastClickAt < 3000 && ("cancel".equalsIgnoreCase(option)
				|| (String.valueOf(lastClick.get("target")).equalsIgnoreCase(target) && !String.valueOf(lastClick.get("option")).equalsIgnoreCase(option)))) {
			Map<String, Object> corr = base(c, "correction");
			corr.put("ofSeq", lastClick.get("seq"));
			corr.put("by", option);
			emit(corr);
		}
		emit(ev);
		lastClick = ev;
		lastClickAt = now;
		Pending p = new Pending();
		p.seq = (Integer) ev.get("seq");
		p.dueTick = c.getTickCount() + 3;
		WorldPoint wp = QuestLabRecorder.playerPoint(c);
		p.tile = wp == null ? null : new int[]{wp.getX(), wp.getY(), wp.getPlane()};
		p.inventory = counts(c);
		p.groups = groups(c);
		pending.add(p);
		while (pending.size() > 20) pending.remove(0);
	}

	void onItemContainerChanged(Client c, ItemContainerChanged e) {
		if (e.getContainerId() != QuestLabRecorder.INVENTORY) return;
		Map<Integer, Integer> nowLayout = layout(c);
		Map<Integer, Integer> nowCounts = counts(c);
		boolean rearranged = !nowLayout.equals(lastLayout) && nowCounts.equals(lastCounts) && !lastLayout.isEmpty();
		lastLayout = nowLayout;
		lastCounts = nowCounts;
		if (rearranged && active() && !automated()) {
			Map<String, Object> ev = base(c, "inventory_layout");
			ev.put("reason", "manual rearrange");
			ev.put("layout", nowLayout);
			emit(ev);
		}
	}

	/** AWT thread. Only game keys; letters and other typing are never recorded. */
	final KeyListener keys = new KeyListener() {
		@Override
		public void keyTyped(KeyEvent e) {
		}

		@Override
		public void keyPressed(KeyEvent e) {
			if (e.getKeyCode() == KeyEvent.VK_SHIFT) shiftDown = true;
			String name = gameKey(e.getKeyCode(), dialogueOptions);
			if (name == null || !active() || typingContext || automated()) return;
			Map<String, Object> ev = new LinkedHashMap<>();
			ev.put("type", "key");
			ev.put("key", name);
			ev.put("groups", visibleGroups);
			ev.put("dialogueOptions", dialogueOptions);
			emitAsync(ev);
		}

		@Override
		public void keyReleased(KeyEvent e) {
			if (e.getKeyCode() == KeyEvent.VK_SHIFT) shiftDown = false;
		}
	};

	/** AWT thread. Direction only, at most once per 250 ms. */
	final MouseWheelListener wheel = new MouseWheelListener() {
		@Override
		public MouseWheelEvent mouseWheelMoved(MouseWheelEvent e) {
			long now = System.currentTimeMillis();
			if (active() && !automated() && now - lastWheelAt > 250) {
				lastWheelAt = now;
				Map<String, Object> ev = new LinkedHashMap<>();
				ev.put("type", "scroll");
				ev.put("direction", e.getWheelRotation() < 0 ? "up" : "down");
				ev.put("groups", visibleGroups);
				emitAsync(ev);
			}
			return e;
		}
	};

	static String gameKey(int code, boolean dialogueOptions) {
		if (code >= KeyEvent.VK_F1 && code <= KeyEvent.VK_F12) return "F" + (code - KeyEvent.VK_F1 + 1);
		switch (code) {
			case KeyEvent.VK_ESCAPE:
				return "ESCAPE";
			case KeyEvent.VK_ENTER:
				return "ENTER";
			case KeyEvent.VK_SPACE:
				return "SPACE";
			case KeyEvent.VK_UP:
				return "UP";
			case KeyEvent.VK_DOWN:
				return "DOWN";
			case KeyEvent.VK_LEFT:
				return "LEFT";
			case KeyEvent.VK_RIGHT:
				return "RIGHT";
			case KeyEvent.VK_TAB:
				return "TAB";
			default:
				if (dialogueOptions && code >= KeyEvent.VK_1 && code <= KeyEvent.VK_9) return "DIGIT_" + (code - KeyEvent.VK_0);
				return null;
		}
	}

	private void resolveOutcomes(Client c) {
		if (pending.isEmpty()) return;
		int tick = c.getTickCount();
		List<Pending> due = pending.stream().filter(p -> p.dueTick <= tick).collect(Collectors.toList());
		if (due.isEmpty()) return;
		pending.removeAll(due);
		WorldPoint wp = QuestLabRecorder.playerPoint(c);
		Map<Integer, Integer> inv = counts(c);
		List<Integer> g = groups(c);
		for (Pending p : due) {
			Map<String, Object> ev = base(c, "outcome");
			ev.put("ofSeq", p.seq);
			ev.put("moved", p.tile != null && wp != null && (p.tile[0] != wp.getX() || p.tile[1] != wp.getY() || p.tile[2] != wp.getPlane()));
			ev.put("inventoryChanged", !inv.equals(p.inventory));
			ev.put("interfaceChanged", !g.equals(p.groups));
			emit(ev);
		}
	}

	// ── context annotation ──────────────────────────────────────────────────

	private Map<String, Object> base(Client c, String type) {
		Map<String, Object> ev = new LinkedHashMap<>();
		ev.put("type", type);
		ev.put("tick", c.getTickCount());
		WorldPoint wp = QuestLabRecorder.playerPoint(c);
		if (wp != null) {
			ev.put("tile", new int[]{wp.getX(), wp.getY(), wp.getPlane()});
			ev.put("region", wp.getRegionID());
		}
		ev.put("groups", groups(c));
		String quest = questName.get();
		if (quest != null && !quest.isEmpty()) ev.put("quest", quest);
		return ev;
	}

	static String activity(String kind, String option, String target, Client c) {
		String o = option == null ? "" : option.toLowerCase(Locale.ROOT);
		Widget bank = c == null ? null : c.getWidget(12, 1);
		if (bank != null && !bank.isHidden()) return "banking";
		return activityFor(kind, o, target);
	}

	static String activityFor(String kind, String option, String target) {
		String o = option == null ? "" : option.toLowerCase(Locale.ROOT);
		String t = target == null ? "" : target.toLowerCase(Locale.ROOT);
		if (o.equals("attack") || o.equals("eat") || o.equals("drink")) return "combat";
		if (o.equals("bank") || t.contains("bank")) return "banking";
		if (o.startsWith("buy") || o.startsWith("sell") || o.equals("trade")) return "trading";
		if (o.contains("teleport") || TRANSPORT_OPTIONS.contains(o) && !"ITEM".equals(kind)) return "travel";
		if (SKILL_OPTIONS.contains(o)) return "skilling";
		if (o.equals("talk-to") || "DIALOGUE_CHOICE".equals(kind)) return "dialogue";
		if ("WALK".equals(kind)) return "travel";
		return "general";
	}

	private static List<Integer> groups(Client c) {
		List<Integer> out = new ArrayList<>();
		Widget[] roots = c.getWidgetRoots();
		if (roots == null) return out;
		for (Widget w : roots) {
			if (w != null && !w.isHidden()) {
				int g = w.getId() >>> 16;
				if (!out.contains(g)) out.add(g);
			}
		}
		Collections.sort(out);
		return out;
	}

	private static Map<Integer, Integer> layout(Client c) {
		Map<Integer, Integer> out = new LinkedHashMap<>();
		ItemContainer inv = c.getItemContainer(QuestLabRecorder.INVENTORY);
		if (inv == null) return out;
		Item[] items = inv.getItems();
		for (int i = 0; i < items.length; i++) {
			if (items[i] != null && items[i].getId() > 0) out.put(i, items[i].getId());
		}
		return out;
	}

	private static Map<Integer, Integer> counts(Client c) {
		Map<Integer, Integer> out = new LinkedHashMap<>();
		ItemContainer inv = c.getItemContainer(QuestLabRecorder.INVENTORY);
		if (inv == null) return out;
		for (Item it : inv.getItems()) {
			if (it != null && it.getId() > 0) out.merge(it.getId(), Math.max(1, it.getQuantity()), Integer::sum);
		}
		return out;
	}

	private static String clean(String s) {
		return s == null ? "" : s.replaceAll("<[^>]*>", "").replace('\u00a0', ' ').trim();
	}

	private synchronized void emit(Map<String, Object> ev) {
		Path s = session;
		if (s == null) return;
		ev.put("seq", ++seq);
		ev.put("t", System.currentTimeMillis());
		events++;
		String line = LINE.toJson(ev) + "\n";
		writer.execute(() -> {
			try {
				Files.writeString(s, line, StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
			} catch (IOException ignored) {
			}
		});
	}

	private void emitAsync(Map<String, Object> ev) {
		emit(ev);
	}

	void shutdown() {
		session = null;
		writer.shutdown();
	}

	// ── data management ─────────────────────────────────────────────────────

	List<Path> sessionFiles() {
		Path s = dir.resolve("sessions");
		if (!Files.isDirectory(s)) return new ArrayList<>();
		try (Stream<Path> files = Files.list(s)) {
			return files.filter(p -> p.getFileName().toString().endsWith(".jsonl")).sorted().collect(Collectors.toList());
		} catch (IOException e) {
			return new ArrayList<>();
		}
	}

	Map<String, Object> export() {
		Map<String, Object> m = new LinkedHashMap<>();
		m.put("folder", dir.toString());
		m.put("sessions", sessionFiles().stream().map(p -> {
			Map<String, Object> r = new LinkedHashMap<>();
			r.put("file", p.toString());
			try {
				r.put("bytes", Files.size(p));
			} catch (IOException ignored) {
			}
			return r;
		}).collect(Collectors.toList()));
		m.put("profile", dir.resolve("profile.json").toString());
		m.put("note", "Recordings are plain JSON lines; copy the files to share them for debugging.");
		return m;
	}

	synchronized Map<String, Object> delete(String sessionName, boolean includeProfile) {
		if (session != null) return QuestLabApi.msg(false, "stop recording first");
		int removed = 0;
		for (Path p : sessionFiles()) {
			if (sessionName == null || sessionName.isBlank() || p.getFileName().toString().equals(sessionName)) {
				try {
					Files.deleteIfExists(p);
					removed++;
				} catch (IOException ignored) {
				}
			}
		}
		if (includeProfile) {
			try {
				Files.deleteIfExists(dir.resolve("profile.json"));
			} catch (IOException ignored) {
			}
		}
		return QuestLabApi.msg(true, "deleted " + removed + " session(s)" + (includeProfile ? " and the profile" : ""));
	}

	// ── analysis & profile ──────────────────────────────────────────────────

	/** Persistent profile: what was learned (with evidence), the user's explicit overrides, and disabled preferences. */
	static final class Profile {
		int profileVersion = PROFILE_VERSION;
		long updatedAt;
		int sessionsAnalyzed;
		int clicksAnalyzed;
		Map<String, Preference> learned = new LinkedHashMap<>();
		Map<String, String> overrides = new LinkedHashMap<>();
		List<String> disabled = new ArrayList<>();
	}

	static final class Preference {
		String value = "";
		String category = "";
		String confidence = "observed";
		int evidence;
		int sessions;
		double share;
		Map<String, Integer> alternatives = new LinkedHashMap<>();
	}

	static final class Event {
		String type;
		int seq;
		String kind;
		String option;
		String target;
		String activity;
		Boolean rightClickMenu;
		Integer hpPercent;
		String key;
		Integer ofSeq;
		Map<String, Integer> layout;
		Integer region;
		Boolean moved;
		Boolean inventoryChanged;
		Boolean interfaceChanged;
	}

	Profile loadProfile() {
		Path f = dir.resolve("profile.json");
		try {
			if (Files.exists(f)) {
				Profile p = GSON.fromJson(Files.readString(f, StandardCharsets.UTF_8), Profile.class);
				if (p != null) return p;
			}
		} catch (IOException | RuntimeException ignored) {
		}
		return new Profile();
	}

	synchronized void saveProfile(Profile p) {
		try {
			Files.createDirectories(dir);
			Path tmp = dir.resolve("profile.json.tmp");
			Files.writeString(tmp, GSON.toJson(p), StandardCharsets.UTF_8);
			Files.move(tmp, dir.resolve("profile.json"), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
		} catch (IOException ignored) {
		}
	}

	static List<Event> readEvents(Path file) {
		List<Event> out = new ArrayList<>();
		try {
			for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
				if (line.isBlank()) continue;
				try {
					Event e = LINE.fromJson(line, Event.class);
					if (e != null && e.type != null) out.add(e);
				} catch (RuntimeException ignored) {
				}
			}
		} catch (IOException ignored) {
		}
		return out;
	}

	/** Rebuilds the learned section from every session; overrides and disabled entries are kept. */
	synchronized Profile analyze() {
		Profile old = loadProfile();
		List<List<Event>> sessions = new ArrayList<>();
		for (Path p : sessionFiles()) sessions.add(readEvents(p));
		Profile fresh = analyze(sessions);
		fresh.overrides = old.overrides;
		fresh.disabled = old.disabled;
		saveProfile(fresh);
		return fresh;
	}

	/** Pure analysis, used by tests. */
	static Profile analyze(List<List<Event>> sessions) {
		Profile p = new Profile();
		p.sessionsAnalyzed = sessions.size();
		p.updatedAt = System.currentTimeMillis();
		Map<String, Map<String, Integer>> choice = new LinkedHashMap<>();
		Map<String, Map<String, Set<Integer>>> choiceSessions = new LinkedHashMap<>();
		Map<String, Map<String, Integer>> category = new LinkedHashMap<>();
		Map<String, Set<Integer>> categorySessions = new LinkedHashMap<>();
		List<Integer> eatAt = new ArrayList<>();
		int right = 0;
		int left = 0;
		int dialogueKeys = 0;
		int dialogueClicks = 0;
		for (int si = 0; si < sessions.size(); si++) {
			List<Event> evs = sessions.get(si);
			Set<Integer> corrected = new HashSet<>();
			Set<Integer> noEffect = new HashSet<>();
			for (Event e : evs) {
				if ("correction".equals(e.type) && e.ofSeq != null) corrected.add(e.ofSeq);
				if ("outcome".equals(e.type) && e.ofSeq != null && !Boolean.TRUE.equals(e.moved)
						&& !Boolean.TRUE.equals(e.inventoryChanged) && !Boolean.TRUE.equals(e.interfaceChanged)) {
					noEffect.add(e.ofSeq);
				}
			}
			for (Event e : evs) {
				if ("key".equals(e.type) && e.key != null) {
					count(category, categorySessions, "keys", e.key, si);
					if (e.key.startsWith("DIGIT_") || e.key.equals("SPACE")) dialogueKeys++;
					continue;
				}
				if ("inventory_layout".equals(e.type) && e.layout != null) {
					for (Map.Entry<String, Integer> s : e.layout.entrySet()) {
						count(category, categorySessions, "slot:" + s.getValue(), s.getKey(), si);
					}
					continue;
				}
				if (!"click".equals(e.type) || e.option == null || e.option.isEmpty()) continue;
				if (corrected.contains(e.seq) || "cancel".equalsIgnoreCase(e.option)) continue;
				p.clicksAnalyzed++;
				if (Boolean.TRUE.equals(e.rightClickMenu)) right++;
				else left++;
				if ("DIALOGUE_CHOICE".equals(e.kind)) dialogueClicks++;
				String t = e.target == null ? "" : e.target;
				String o = e.option.toLowerCase(Locale.ROOT);
				if (!noEffect.contains(e.seq) && !t.isEmpty() && !"player".equals(t)) {
					String key = "menu:" + e.kind + ":" + t;
					choice.computeIfAbsent(key, k -> new LinkedHashMap<>()).merge(e.option, 1, Integer::sum);
					choiceSessions.computeIfAbsent(key, k -> new LinkedHashMap<>()).computeIfAbsent(e.option, k -> new HashSet<>()).add(si);
				}
				if (o.equals("bank") || (t.toLowerCase(Locale.ROOT).contains("bank") && !"ITEM".equals(e.kind))) {
					count(category, categorySessions, "banks", t + (e.region == null ? "" : " @" + e.region), si);
				}
				if (o.contains("teleport") || ("ITEM".equals(e.kind) && (o.equals("rub") || o.equals("break")))) {
					count(category, categorySessions, "teleports", e.option + " " + t, si);
				} else if (TRANSPORT_OPTIONS.contains(o) && !"ITEM".equals(e.kind) && !o.equals("open") && !o.equals("use")) {
					count(category, categorySessions, "transports", e.option + " " + t, si);
				}
				if (e.activity != null) count(category, categorySessions, "activities", e.activity, si);
				if ((o.equals("eat") || o.equals("drink")) && e.hpPercent != null) eatAt.add(e.hpPercent);
			}
		}
		for (Map.Entry<String, Map<String, Integer>> c : choice.entrySet()) {
			p.learned.put(c.getKey(), preference("menu", c.getValue(), choiceSessions.get(c.getKey())));
		}
		for (Map.Entry<String, Map<String, Integer>> c : category.entrySet()) {
			String key = c.getKey();
			String cat = key.startsWith("slot:") ? "inventory" : key;
			Preference pref = preference(cat, c.getValue(), null);
			pref.sessions = categorySessions.getOrDefault(key, new HashSet<>()).size();
			pref.confidence = confidence(pref.evidence, pref.sessions, pref.share);
			p.learned.put(key.startsWith("slot:") ? "inventory:" + key.substring(5) : key, pref);
		}
		int total = left + right;
		if (total > 0) {
			Preference pref = new Preference();
			pref.category = "interaction";
			pref.value = right * 2 > total ? "right-click menus" : "left-click defaults";
			pref.evidence = total;
			pref.share = Math.max(left, right) / (double) total;
			pref.sessions = sessions.size();
			pref.alternatives.put("leftClick", left);
			pref.alternatives.put("rightClickMenu", right);
			pref.confidence = confidence(total, pref.sessions, pref.share);
			p.learned.put("interaction:clickStyle", pref);
		}
		if (dialogueKeys + dialogueClicks > 0) {
			Preference pref = new Preference();
			pref.category = "dialogue";
			int n = dialogueKeys + dialogueClicks;
			pref.value = dialogueKeys >= dialogueClicks ? "keyboard" : "mouse";
			pref.evidence = n;
			pref.share = Math.max(dialogueKeys, dialogueClicks) / (double) n;
			pref.sessions = sessions.size();
			pref.alternatives.put("keys", dialogueKeys);
			pref.alternatives.put("clicks", dialogueClicks);
			pref.confidence = confidence(n, pref.sessions, pref.share);
			p.learned.put("dialogue:input", pref);
		}
		if (!eatAt.isEmpty()) {
			Collections.sort(eatAt);
			Preference pref = new Preference();
			pref.category = "combat";
			pref.value = String.valueOf(eatAt.get(eatAt.size() / 2));
			pref.evidence = eatAt.size();
			pref.sessions = sessions.size();
			pref.share = 1;
			pref.confidence = confidence(eatAt.size(), pref.sessions, 1);
			p.learned.put("combat:eatAtHpPercent", pref);
		}
		return p;
	}

	private static void count(Map<String, Map<String, Integer>> category, Map<String, Set<Integer>> sessions, String key, String value, int si) {
		category.computeIfAbsent(key, k -> new LinkedHashMap<>()).merge(value, 1, Integer::sum);
		sessions.computeIfAbsent(key, k -> new HashSet<>()).add(si);
	}

	private static Preference preference(String category, Map<String, Integer> counts, Map<String, Set<Integer>> sessionsByValue) {
		Preference pref = new Preference();
		pref.category = category;
		int total = counts.values().stream().mapToInt(Integer::intValue).sum();
		Map.Entry<String, Integer> top = counts.entrySet().stream().max(Comparator.comparingInt(Map.Entry::getValue)).orElse(null);
		if (top == null) return pref;
		pref.value = top.getKey();
		pref.evidence = top.getValue();
		pref.share = total == 0 ? 0 : top.getValue() / (double) total;
		pref.sessions = sessionsByValue == null ? 0 : sessionsByValue.getOrDefault(top.getKey(), new HashSet<>()).size();
		counts.entrySet().stream().sorted(Map.Entry.<String, Integer>comparingByValue().reversed()).limit(8)
				.forEach(e -> pref.alternatives.put(e.getKey(), e.getValue()));
		pref.confidence = confidence(pref.evidence, pref.sessions, pref.share);
		return pref;
	}

	/** Reliable needs 3+ uses in 2+ sessions with a 60% share; one-offs are only "observed", never assumed deliberate. */
	static String confidence(int evidence, int sessions, double share) {
		if (evidence >= 3 && sessions >= 2 && share >= 0.6) return "reliable";
		if (evidence >= 2 && share >= 0.5) return "tentative";
		return "observed";
	}

	/** Effective preferences: user overrides first, then learned values, minus disabled keys. */
	static Map<String, Object> effective(Profile p, String category) {
		Map<String, Object> out = new LinkedHashMap<>();
		Set<String> disabled = new LinkedHashSet<>(p.disabled);
		for (Map.Entry<String, String> o : p.overrides.entrySet()) {
			if (disabled.contains(o.getKey()) || !matches(o.getKey(), category)) continue;
			Map<String, Object> r = new LinkedHashMap<>();
			r.put("value", o.getValue());
			r.put("source", "user");
			r.put("confidence", "explicit");
			out.put(o.getKey(), r);
		}
		for (Map.Entry<String, Preference> l : p.learned.entrySet()) {
			if (disabled.contains(l.getKey()) || out.containsKey(l.getKey()) || !matches(l.getKey(), category)) continue;
			Map<String, Object> r = new LinkedHashMap<>();
			r.put("value", l.getValue().value);
			r.put("source", "learned");
			r.put("confidence", l.getValue().confidence);
			r.put("evidence", l.getValue().evidence);
			r.put("sessions", l.getValue().sessions);
			r.put("share", Math.round(l.getValue().share * 100) / 100.0);
			r.put("alternatives", l.getValue().alternatives);
			out.put(l.getKey(), r);
		}
		return out;
	}

	private static boolean matches(String key, String category) {
		return category == null || category.isBlank() || key.toLowerCase(Locale.ROOT).startsWith(category.toLowerCase(Locale.ROOT));
	}

	/** The option to use on a target: a user override, else a reliable learned choice that is available right now. */
	static String preferredOption(Profile p, String kind, String target, List<String> available) {
		String key = "menu:" + kind + ":" + target;
		if (p.disabled.contains(key)) return null;
		String chosen = p.overrides.get(key);
		if (chosen == null) {
			Preference pref = p.learned.get(key);
			if (pref == null || !"reliable".equals(pref.confidence)) return null;
			chosen = pref.value;
		}
		if (available == null) return chosen;
		for (String a : available) {
			if (a != null && a.equalsIgnoreCase(chosen)) return a;
		}
		return null;
	}

	/** Preferred slot per item from learned or explicit "inventory:<itemId>" preferences. */
	static Map<Integer, Integer> preferredSlots(Profile p) {
		Map<Integer, Integer> out = new LinkedHashMap<>();
		Set<String> keys = new LinkedHashSet<>(p.learned.keySet());
		keys.addAll(p.overrides.keySet());
		for (String k : keys) {
			if (!k.startsWith("inventory:") || p.disabled.contains(k)) continue;
			String value = p.overrides.get(k);
			if (value == null) {
				Preference pref = p.learned.get(k);
				if (pref == null || !"reliable".equals(pref.confidence)) continue;
				value = pref.value;
			}
			try {
				out.put(Integer.parseInt(k.substring("inventory:".length())), Integer.parseInt(value.trim()));
			} catch (NumberFormatException ignored) {
			}
		}
		return out;
	}

	/** Moves (itemId, fromSlot, toSlot) that bring the current layout toward the preferred one without conflicts. */
	static List<int[]> layoutMoves(Map<Integer, Integer> current, Map<Integer, Integer> preferred) {
		List<int[]> moves = new ArrayList<>();
		Map<Integer, Integer> occupied = new LinkedHashMap<>(current);
		Set<Integer> claimed = new HashSet<>();
		for (Map.Entry<Integer, Integer> want : preferred.entrySet()) {
			int item = want.getKey();
			int slot = want.getValue();
			if (slot < 0 || slot > 27 || claimed.contains(slot)) continue;
			if (Integer.valueOf(item).equals(occupied.get(slot))) {
				claimed.add(slot);
				continue;
			}
			Integer from = null;
			for (Map.Entry<Integer, Integer> e : occupied.entrySet()) {
				if (e.getValue() == item && e.getKey() != slot && !claimed.contains(e.getKey())) {
					from = e.getKey();
					break;
				}
			}
			if (from == null) continue;
			moves.add(new int[]{item, from, slot});
			Integer displaced = occupied.get(slot);
			occupied.put(slot, item);
			if (displaced != null) occupied.put(from, displaced);
			else occupied.remove(from);
			claimed.add(slot);
		}
		return moves;
	}

	/** Differences between one session's reliable choices and the saved profile. */
	Map<String, Object> compare(String sessionName) {
		List<Path> files = sessionFiles();
		Path target = files.isEmpty() ? null : files.get(files.size() - 1);
		if (sessionName != null && !sessionName.isBlank()) {
			target = files.stream().filter(f -> f.getFileName().toString().equals(sessionName)).findFirst().orElse(null);
		}
		if (target == null) return QuestLabApi.msg(false, "TARGET_NOT_FOUND: no such session");
		Profile whole = loadProfile();
		Profile one = analyze(List.of(readEvents(target)));
		List<Map<String, Object>> same = new ArrayList<>();
		List<Map<String, Object>> different = new ArrayList<>();
		List<String> unseen = new ArrayList<>();
		for (Map.Entry<String, Preference> e : one.learned.entrySet()) {
			Preference base = whole.learned.get(e.getKey());
			if (base == null) {
				unseen.add(e.getKey());
				continue;
			}
			Map<String, Object> r = new LinkedHashMap<>();
			r.put("key", e.getKey());
			r.put("session", e.getValue().value);
			r.put("profile", base.value);
			(base.value.equalsIgnoreCase(e.getValue().value) ? same : different).add(r);
		}
		Map<String, Object> m = new LinkedHashMap<>();
		m.put("session", target.getFileName().toString());
		m.put("consistent", same);
		m.put("different", different);
		m.put("newInSession", unseen);
		return m;
	}

	static Map<String, Object> activityProfile(Profile p, String activity) {
		Map<String, Object> m = new LinkedHashMap<>();
		m.put("activity", activity);
		Preference acts = p.learned.get("activities");
		m.put("share", acts == null ? null : acts.alternatives.get(activity));
		String a = activity == null ? "" : activity.toLowerCase(Locale.ROOT);
		Map<String, Object> prefs = new LinkedHashMap<>();
		for (Map.Entry<String, Object> e : effective(p, null).entrySet()) {
			String k = e.getKey().toLowerCase(Locale.ROOT);
			boolean relevant = a.equals("combat") ? k.startsWith("combat") || k.contains("attack") || k.contains(":eat")
					: a.equals("banking") ? k.startsWith("banks") || k.startsWith("inventory") || k.contains("bank")
					: a.equals("travel") ? k.startsWith("teleports") || k.startsWith("transports")
					: a.equals("dialogue") ? k.startsWith("dialogue") || k.contains("talk-to")
					: a.equals("skilling") ? k.startsWith("inventory") || SKILL_OPTIONS.stream().anyMatch(s -> String.valueOf(((Map<?, ?>) e.getValue()).get("value")).equalsIgnoreCase(s))
					: true;
			if (relevant) prefs.put(e.getKey(), e.getValue());
		}
		m.put("preferences", prefs);
		return m;
	}
}
