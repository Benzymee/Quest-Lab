package net.runelite.client.plugins.microbot.local.bensquestlab;

import static net.runelite.client.plugins.microbot.local.bensquestlab.QuestLabApi.boolArg;
import static net.runelite.client.plugins.microbot.local.bensquestlab.QuestLabApi.intArg;
import static net.runelite.client.plugins.microbot.local.bensquestlab.QuestLabApi.msg;
import static net.runelite.client.plugins.microbot.local.bensquestlab.QuestLabApi.onClient;
import static net.runelite.client.plugins.microbot.local.bensquestlab.QuestLabApi.str;

import java.awt.Point;
import java.awt.event.KeyEvent;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import net.runelite.api.Client;
import net.runelite.api.Item;
import net.runelite.api.ItemContainer;
import net.runelite.api.MenuEntry;
import net.runelite.api.ObjectComposition;
import net.runelite.api.TileObject;
import net.runelite.api.coords.WorldPoint;
import net.runelite.api.widgets.Widget;
import net.runelite.client.plugins.microbot.Microbot;
import net.runelite.client.plugins.microbot.local.bensquestlab.QuestLabReplayScript.Result;
import net.runelite.client.plugins.microbot.util.gameobject.Rs2GameObject;
import net.runelite.client.plugins.microbot.util.inventory.Rs2Inventory;
import net.runelite.client.plugins.microbot.util.inventory.Rs2ItemModel;
import net.runelite.client.plugins.microbot.util.keyboard.Rs2Keyboard;
import net.runelite.client.plugins.microbot.util.npc.Rs2Npc;
import net.runelite.client.plugins.microbot.util.npc.Rs2NpcModel;

/**
 * InteractionPlanner + InputController + profile routes. High-level actions pick the menu option from the player's
 * profile when the caller does not name one; raw mouse/keyboard primitives are a gated fallback whose results are never
 * reported as verified on their own.
 */
final class QuestLabInteraction {
	private static final int MENU_HEADER = 19;
	private static final int MENU_ROW = 15;

	private final QuestLabApi api;
	private final QuestLabPlaystyle playstyle;
	private final BensQuestLabConfig config;

	QuestLabInteraction(QuestLabApi api, QuestLabPlaystyle playstyle, BensQuestLabConfig config) {
		this.api = api;
		this.playstyle = playstyle;
		this.config = config;
	}

	Object handle(String method, String path, Map<String, String> q, Map<String, Object> b) {
		switch (method + " " + path) {
			// ── recording ───────────────────────────────────────────────────
			case "GET /questlab/interaction/record/status":
				return playstyle.status();
			case "POST /questlab/interaction/record/start":
				if (!config.learnPlaystyle()) return msg(false, "PERMISSION_DENIED: turn on 'Learn my playstyle' in Quest Lab settings first");
				return playstyle.start();
			case "POST /questlab/interaction/record/stop":
				return playstyle.stop();
			case "GET /questlab/interaction/record/export":
				return playstyle.export();
			case "POST /questlab/interaction/record/delete":
				return playstyle.delete(str(q, b, "session"), boolArg(q, b, "includeProfile"));
			// ── planning & semantic execution ──────────────────────────────
			case "GET /questlab/interaction/context":
				return context();
			case "GET /questlab/interaction/target":
				return target(q, b);
			case "GET /questlab/interaction/menu":
				return menu();
			case "POST /questlab/interaction/execute":
				return execute(q, b);
			case "GET /questlab/interaction/verify": {
				Map<String, String> wait = new LinkedHashMap<>(q == null ? Map.of() : q);
				wait.put("id", str(q, b, "id"));
				return api.handle("GET", "/questlab/job/wait", wait, b);
			}
			// ── raw input fallback ─────────────────────────────────────────
			case "POST /questlab/input/mouse-move":
				return api.needAct(() -> point(q, b, (p, r) -> api.job("input_move", "Move pointer to " + p.x + "," + p.y, b, null, () -> {
					Microbot.getMouse().move(p.x, p.y);
					return Result.UNCONFIRMED;
				})));
			case "POST /questlab/input/mouse-click": {
				boolean right = boolArg(q, b, "right");
				return api.needAct(() -> point(q, b, (p, r) -> api.job(right ? "input_right_click" : "input_click",
						(right ? "Right-click " : "Click ") + p.x + "," + p.y, b, null, () -> {
							Microbot.getMouse().click(p.x, p.y, right);
							return Result.UNCONFIRMED;
						})));
			}
			case "POST /questlab/input/menu-select":
				return api.needAct(() -> menuSelect(q, b));
			case "POST /questlab/input/mouse-scroll": {
				boolean up = "up".equalsIgnoreCase(str(q, b, "direction"));
				int amount = Math.max(1, Math.min(intArg(q, b, "amount", 1), 10));
				return api.needAct(() -> point(q, b, (p, r) -> api.job("input_scroll", "Scroll " + (up ? "up" : "down") + " x" + amount, b, null, () -> {
					net.runelite.api.Point at = new net.runelite.api.Point(p.x, p.y);
					for (int i = 0; i < amount; i++) {
						if (up) Microbot.getMouse().scrollUp(at);
						else Microbot.getMouse().scrollDown(at);
					}
					return Result.UNCONFIRMED;
				})));
			}
			case "POST /questlab/input/mouse-drag":
				return api.needAct(() -> drag(q, b));
			case "POST /questlab/input/key":
				return api.needAct(() -> key(q, b));
			// ── profile ─────────────────────────────────────────────────────
			case "POST /questlab/profile/analyze": {
				QuestLabPlaystyle.Profile p = playstyle.analyze();
				Map<String, Object> m = msg(true, "analysed " + p.sessionsAnalyzed + " session(s), " + p.clicksAnalyzed + " click(s)");
				m.put("preferences", p.learned.size());
				m.put("reliable", p.learned.values().stream().filter(x -> "reliable".equals(x.confidence)).count());
				return m;
			}
			case "GET /questlab/profile":
				return playstyle.loadProfile();
			case "GET /questlab/profile/export": {
				Map<String, Object> m = playstyle.export();
				m.put("profileData", playstyle.loadProfile());
				return m;
			}
			case "GET /questlab/profile/compare":
				return playstyle.compare(str(q, b, "session"));
			case "POST /questlab/profile/reset": {
				boolean learned = !"false".equalsIgnoreCase(str(q, b, "learned"));
				boolean overrides = boolArg(q, b, "overrides");
				QuestLabPlaystyle.Profile p = playstyle.loadProfile();
				if (learned) {
					p.learned.clear();
					p.sessionsAnalyzed = 0;
					p.clicksAnalyzed = 0;
				}
				if (overrides) {
					p.overrides.clear();
					p.disabled.clear();
				}
				playstyle.saveProfile(p);
				return msg(true, "reset" + (learned ? " learned preferences" : "") + (overrides ? " and your overrides" : ""));
			}
			case "GET /questlab/playstyle/preferences":
				return QuestLabPlaystyle.effective(playstyle.loadProfile(), str(q, b, "category"));
			case "POST /questlab/playstyle/set": {
				String key = str(q, b, "key").trim();
				String value = str(q, b, "value").trim();
				if (key.isEmpty() || value.isEmpty()) return msg(false, "key and value are required (e.g. key 'menu:NPC:Banker', value 'Bank')");
				QuestLabPlaystyle.Profile p = playstyle.loadProfile();
				p.overrides.put(key, value);
				p.disabled.remove(key);
				playstyle.saveProfile(p);
				return msg(true, key + " = " + value + " (your setting overrides anything learned)");
			}
			case "POST /questlab/playstyle/disable": {
				String key = str(q, b, "key").trim();
				if (key.isEmpty()) return msg(false, "key is required");
				boolean disable = !"false".equalsIgnoreCase(str(q, b, "disabled"));
				QuestLabPlaystyle.Profile p = playstyle.loadProfile();
				p.disabled.remove(key);
				if (disable) p.disabled.add(key);
				playstyle.saveProfile(p);
				return msg(true, (disable ? "disabled " : "re-enabled ") + key);
			}
			case "GET /questlab/playstyle/activity":
				return QuestLabPlaystyle.activityProfile(playstyle.loadProfile(), str(q, b, "activity"));
			case "GET /questlab/inventory/layout-plan":
				return layoutPlan();
			case "POST /questlab/inventory/arrange":
				return api.needAct(this::arrange);
			default:
				return QuestLabApi.NOT_FOUND;
		}
	}

	// ── context & targets ───────────────────────────────────────────────────

	private Object context() {
		return onClient(c -> {
			Map<String, Object> m = new LinkedHashMap<>();
			m.put("tick", c.getTickCount());
			m.put("at", System.currentTimeMillis());
			WorldPoint wp = QuestLabRecorder.playerPoint(c);
			m.put("tile", wp == null ? null : new int[]{wp.getX(), wp.getY(), wp.getPlane()});
			m.put("region", wp == null ? -1 : wp.getRegionID());
			m.put("animation", c.getLocalPlayer() == null ? -1 : c.getLocalPlayer().getAnimation());
			m.put("interacting", c.getLocalPlayer() == null || c.getLocalPlayer().getInteracting() == null ? ""
					: c.getLocalPlayer().getInteracting().getName());
			List<Integer> groups = new ArrayList<>();
			Widget[] roots = c.getWidgetRoots();
			if (roots != null) {
				for (Widget w : roots) {
					if (w != null && !w.isHidden() && !groups.contains(w.getId() >>> 16)) groups.add(w.getId() >>> 16);
				}
			}
			m.put("visibleInterfaces", groups);
			m.put("menuOpen", c.isMenuOpen());
			m.put("itemSelected", c.isWidgetSelected());
			m.put("amountPrompt", QuestLabUi.amountPromptOpen(c));
			m.put("recordingPlaystyle", playstyle.recording());
			m.put("canvas", new int[]{c.getCanvasWidth(), c.getCanvasHeight()});
			m.put("note", "Directly observed client state at this tick; use observe for entities and inventory.");
			return m;
		});
	}

	private Object target(Map<String, String> q, Map<String, Object> b) {
		String kind = str(q, b, "kind").toLowerCase(Locale.ROOT);
		int id = intArg(q, b, "id", -1);
		String name = str(q, b, "name");
		Map<String, Object> m = new LinkedHashMap<>();
		List<String> options = new ArrayList<>();
		String profileKind;
		String targetName;
		switch (kind) {
			case "npc": {
				Rs2NpcModel npc = id > 0 ? Rs2Npc.getNpc(id) : name.isBlank() ? null : Rs2Npc.getNpc(name, true);
				if (npc == null) return msg(false, "TARGET_NOT_FOUND: no such NPC nearby");
				Map<String, Object> info = onClient(c -> {
					Map<String, Object> r = new LinkedHashMap<>();
					net.runelite.api.NPCComposition comp = npc.getComposition();
					if (comp != null && comp.getActions() != null) {
						for (String a : comp.getActions()) if (a != null && !a.isBlank()) options.add(a);
					}
					WorldPoint w = npc.getWorldLocation();
					r.put("tile", w == null ? null : new int[]{w.getX(), w.getY(), w.getPlane()});
					r.put("moving", npc.getPoseAnimation() != npc.getIdlePoseAnimation());
					r.put("interacting", npc.getInteracting() == null ? "" : npc.getInteracting().getName());
					r.put("combatLevel", npc.getCombatLevel());
					WorldPoint me = QuestLabRecorder.playerPoint(c);
					r.put("distance", w == null || me == null ? -1 : w.distanceTo(me));
					return r;
				});
				if (info != null) m.putAll(info);
				m.put("id", npc.getId());
				m.put("name", npc.getName());
				profileKind = "NPC";
				targetName = npc.getName();
				break;
			}
			case "object": {
				if (id <= 0) return msg(false, "id is required for objects");
				TileObject o = Rs2GameObject.findObjectById(id);
				if (o == null) return msg(false, "TARGET_NOT_FOUND: object " + id + " is not nearby");
				String[] nameOut = {""};
				onClient(c -> {
					ObjectComposition comp = c.getObjectDefinition(id);
					if (comp != null && comp.getImpostorIds() != null) {
						try {
							comp = comp.getImpostor();
						} catch (RuntimeException ignored) {
						}
					}
					if (comp != null) {
						nameOut[0] = comp.getName();
						if (comp.getActions() != null) for (String a : comp.getActions()) if (a != null && !a.isBlank()) options.add(a);
					}
					WorldPoint w = o.getWorldLocation();
					m.put("tile", new int[]{w.getX(), w.getY(), w.getPlane()});
					WorldPoint me = QuestLabRecorder.playerPoint(c);
					m.put("distance", me == null ? -1 : w.distanceTo(me));
					return true;
				});
				m.put("id", id);
				m.put("name", nameOut[0]);
				profileKind = "OBJECT";
				targetName = nameOut[0];
				break;
			}
			case "item": {
				Rs2ItemModel item = id > 0 ? Rs2Inventory.get(id) : null;
				if (item == null) return msg(false, "TARGET_NOT_FOUND: item not in the inventory");
				String[] actions = item.getInventoryActions();
				if (actions != null) for (String a : actions) if (a != null && !a.isBlank()) options.add(a);
				m.put("id", item.getId());
				m.put("name", item.getName());
				m.put("slot", item.getSlot());
				m.put("quantity", item.getQuantity());
				profileKind = "ITEM";
				targetName = item.getName();
				break;
			}
			default:
				return msg(false, "kind must be npc, object or item");
		}
		m.put("options", options);
		QuestLabPlaystyle.Profile p = playstyle.loadProfile();
		String preferred = QuestLabPlaystyle.preferredOption(p, profileKind, targetName, options);
		m.put("preferredOption", preferred);
		m.put("preferenceKey", "menu:" + profileKind + ":" + targetName);
		m.put("preferenceReason", preferred == null ? "no reliable learned or explicit preference for this target"
				: p.overrides.containsKey("menu:" + profileKind + ":" + targetName) ? "your explicit setting" : "learned from repeated manual use");
		return m;
	}

	private Object menu() {
		return onClient(c -> {
			Map<String, Object> m = new LinkedHashMap<>();
			m.put("open", c.isMenuOpen());
			List<Map<String, Object>> rows = new ArrayList<>();
			MenuEntry[] entries = c.getMenuEntries();
			if (entries != null) {
				for (int i = entries.length - 1, row = 0; i >= 0; i--, row++) {
					MenuEntry e = entries[i];
					if (e == null) continue;
					Map<String, Object> r = new LinkedHashMap<>();
					r.put("row", row);
					r.put("option", QuestLabSnapshot.strip(e.getOption()));
					r.put("target", QuestLabSnapshot.strip(e.getTarget()));
					r.put("type", e.getType() == null ? "" : e.getType().name());
					r.put("identifier", e.getIdentifier());
					rows.add(r);
				}
			}
			m.put("entries", rows);
			m.put("note", c.isMenuOpen() ? "right-click menu is open; rows count from the top" : "no menu open; these are the options under the cursor (row 0 = left-click)");
			return m;
		});
	}

	private Object execute(Map<String, String> q, Map<String, Object> b) {
		String kind = str(q, b, "kind").toLowerCase(Locale.ROOT);
		String route = kind.equals("npc") ? "/questlab/act/npc" : kind.equals("object") ? "/questlab/act/object" : kind.equals("item") ? "/questlab/act/item" : null;
		if (route == null) return msg(false, "kind must be npc, object or item");
		String option = str(q, b, "option");
		String source = "caller";
		if (option.isBlank()) {
			Object inspected = target(q, b);
			if (!(inspected instanceof Map) || Boolean.FALSE.equals(((Map<?, ?>) inspected).get("success"))) return inspected;
			Object preferred = ((Map<?, ?>) inspected).get("preferredOption");
			if (preferred == null) {
				Map<String, Object> m = msg(false, "no option given and no reliable preference for this target; choose one");
				m.put("options", ((Map<?, ?>) inspected).get("options"));
				return m;
			}
			option = String.valueOf(preferred);
			source = String.valueOf(((Map<?, ?>) inspected).get("preferenceReason"));
		}
		Map<String, Object> body = new LinkedHashMap<>(b == null ? Map.of() : b);
		body.remove("kind");
		body.put("option", option);
		if (body.containsKey("id")) body.put("id", intArg(q, b, "id", -1));
		Object result = api.handle("POST", route, Map.of(), body);
		if (result instanceof Map) {
			@SuppressWarnings("unchecked") Map<String, Object> m = (Map<String, Object>) result;
			m.put("option", option);
			m.put("optionSource", source);
		}
		return result;
	}

	// ── raw input ───────────────────────────────────────────────────────────

	private interface PointAction {
		Object run(Point p, int[] canvas);
	}

	private Object point(Map<String, String> q, Map<String, Object> b, PointAction action) {
		int x = intArg(q, b, "x", -1);
		int y = intArg(q, b, "y", -1);
		int[] canvas = onClient(c -> new int[]{c.getCanvasWidth(), c.getCanvasHeight()});
		if (canvas == null) return msg(false, "STALE_STATE: canvas size unavailable");
		if (x < 0 || y < 0 || x >= canvas[0] || y >= canvas[1]) return msg(false, "OUT_OF_RANGE: x/y must be inside the game canvas " + canvas[0] + "x" + canvas[1]);
		return action.run(new Point(x, y), canvas);
	}

	private Object menuSelect(Map<String, String> q, Map<String, Object> b) {
		String option = str(q, b, "option");
		String target = str(q, b, "target");
		if (option.isBlank()) return msg(false, "option is required");
		Map<String, Object> found = onClient(c -> {
			if (!c.isMenuOpen()) return null;
			MenuEntry[] entries = c.getMenuEntries();
			List<Integer> rows = new ArrayList<>();
			for (int i = entries.length - 1, row = 0; i >= 0; i--, row++) {
				MenuEntry e = entries[i];
				if (e == null) continue;
				if (QuestLabUi.norm(e.getOption()).equals(QuestLabUi.norm(option))
						&& (target.isBlank() || QuestLabUi.norm(e.getTarget()).contains(QuestLabUi.norm(target)))) {
					rows.add(row);
				}
			}
			Map<String, Object> r = new LinkedHashMap<>();
			r.put("rows", rows);
			r.put("x", c.getMenuX());
			r.put("y", c.getMenuY());
			r.put("w", c.getMenuWidth());
			return r;
		});
		if (found == null) return msg(false, "INTERFACE_NOT_OPEN: no right-click menu is open");
		@SuppressWarnings("unchecked") List<Integer> rows = (List<Integer>) found.get("rows");
		if (rows.isEmpty()) return msg(false, "TARGET_NOT_FOUND: the open menu has no '" + option + "'" + (target.isBlank() ? "" : " on " + target));
		if (rows.size() > 1) return msg(false, "INTERFACE_CHANGED: " + rows.size() + " rows match; add target to choose one");
		int row = rows.get(0);
		Point click = menuRowPoint((Integer) found.get("x"), (Integer) found.get("y"), (Integer) found.get("w"), row);
		return api.job("input_menu_select", "Select '" + option + "' from the menu", b, null, () -> {
			Boolean still = onClient(Client::isMenuOpen);
			if (!Boolean.TRUE.equals(still)) return Result.FAILED;
			Microbot.getMouse().click(click.x, click.y);
			return Result.UNCONFIRMED;
		});
	}

	static Point menuRowPoint(int menuX, int menuY, int menuWidth, int row) {
		return new Point(menuX + menuWidth / 2, menuY + MENU_HEADER + row * MENU_ROW + MENU_ROW / 2);
	}

	private Object drag(Map<String, String> q, Map<String, Object> b) {
		int from = intArg(q, b, "fromSlot", -1);
		int to = intArg(q, b, "toSlot", -1);
		if (from < 0 || from > 27 || to < 0 || to > 27 || from == to) return msg(false, "fromSlot and toSlot must be different inventory slots 0-27");
		Rs2ItemModel item = Rs2Inventory.getItemInSlot(from);
		if (item == null) return msg(false, "TARGET_NOT_FOUND: slot " + from + " is empty");
		int id = item.getId();
		int[] ticks = {-1};
		return api.job("inventory_drag", "Drag " + item.getName() + " to slot " + to, b, null, () -> {
			Rs2ItemModel there = Rs2Inventory.getItemInSlot(to);
			if (there != null && there.getId() == id && ticks[0] >= 0) return Result.DONE;
			if (ticks[0] < 0) {
				Rs2ItemModel live = Rs2Inventory.getItemInSlot(from);
				if (live == null || live.getId() != id) return Result.FAILED;
				if (!Rs2Inventory.moveItemToSlot(live, to)) return Result.FAILED;
				ticks[0] = 0;
				return Result.WORKING;
			}
			return ++ticks[0] > 5 ? Result.UNCONFIRMED : Result.WORKING;
		});
	}

	private Object key(Map<String, String> q, Map<String, Object> b) {
		String key = str(q, b, "key").trim().toUpperCase(Locale.ROOT);
		Integer code = keyCode(key);
		if (code == null) return msg(false, "key must be ESCAPE, ENTER, SPACE, TAB, UP, DOWN, LEFT, RIGHT, F1-F12 or 1-9");
		boolean digit = key.length() == 1 && Character.isDigit(key.charAt(0));
		Map<String, Object> state = onClient(c -> {
			Map<String, Object> r = new LinkedHashMap<>();
			Widget options = c.getWidget(219, 1);
			r.put("dialogueOptions", options != null && !options.isHidden());
			Widget pin = c.getWidget(213, 0);
			r.put("pin", pin != null && !pin.isHidden());
			return r;
		});
		if (state == null) return msg(false, "STALE_STATE: client unavailable");
		if (Boolean.TRUE.equals(state.get("pin"))) return msg(false, "USER_APPROVAL_REQUIRED: bank PIN is entered by the human only");
		if (digit && !Boolean.TRUE.equals(state.get("dialogueOptions"))) {
			return msg(false, "DANGEROUS_ACTION_BLOCKED: number keys are sent only while dialogue options are shown (they would type into chat)");
		}
		if (QuestLabControls.inputPromptOpen() && !key.equals("ESCAPE") && !key.equals("ENTER")) {
			return msg(false, "INTERFACE_CHANGED: a text prompt is open; only ESCAPE or ENTER are sent now");
		}
		return api.job("input_key", "Press " + key, b, null, () -> {
			Rs2Keyboard.keyPress(code);
			return Result.UNCONFIRMED;
		});
	}

	static Integer keyCode(String key) {
		switch (key) {
			case "ESCAPE":
			case "ESC":
				return KeyEvent.VK_ESCAPE;
			case "ENTER":
				return KeyEvent.VK_ENTER;
			case "SPACE":
				return KeyEvent.VK_SPACE;
			case "TAB":
				return KeyEvent.VK_TAB;
			case "UP":
				return KeyEvent.VK_UP;
			case "DOWN":
				return KeyEvent.VK_DOWN;
			case "LEFT":
				return KeyEvent.VK_LEFT;
			case "RIGHT":
				return KeyEvent.VK_RIGHT;
			default:
				if (key.matches("F([1-9]|1[0-2])")) return KeyEvent.VK_F1 + Integer.parseInt(key.substring(1)) - 1;
				if (key.matches("[1-9]")) return KeyEvent.VK_0 + Integer.parseInt(key);
				return null;
		}
	}

	// ── inventory layout ────────────────────────────────────────────────────

	private Map<Integer, Integer> currentLayout() {
		Map<Integer, Integer> m = onClient(c -> {
			Map<Integer, Integer> out = new LinkedHashMap<>();
			ItemContainer inv = c.getItemContainer(QuestLabRecorder.INVENTORY);
			if (inv == null) return out;
			Item[] items = inv.getItems();
			for (int i = 0; i < items.length; i++) if (items[i] != null && items[i].getId() > 0) out.put(i, items[i].getId());
			return out;
		});
		return m == null ? new LinkedHashMap<>() : m;
	}

	private Object layoutPlan() {
		Map<Integer, Integer> preferred = QuestLabPlaystyle.preferredSlots(playstyle.loadProfile());
		List<int[]> moves = QuestLabPlaystyle.layoutMoves(currentLayout(), preferred);
		Map<String, Object> m = new LinkedHashMap<>();
		m.put("preferredSlots", preferred);
		List<Map<String, Object>> rows = new ArrayList<>();
		for (int[] mv : moves) {
			Map<String, Object> r = new LinkedHashMap<>();
			r.put("itemId", mv[0]);
			r.put("fromSlot", mv[1]);
			r.put("toSlot", mv[2]);
			rows.add(r);
		}
		m.put("moves", rows);
		m.put("note", preferred.isEmpty() ? "no reliable slot preferences yet; record more play or set 'inventory:<itemId>' = slot"
				: "inventory_arrange performs these moves one at a time and verifies each");
		return m;
	}

	private Object arrange() {
		Map<Integer, Integer> preferred = QuestLabPlaystyle.preferredSlots(playstyle.loadProfile());
		List<int[]> moves = QuestLabPlaystyle.layoutMoves(currentLayout(), preferred);
		if (moves.isEmpty()) return msg(false, "ACTION_NO_EFFECT: the inventory already matches your preferred layout (or no preferences exist)");
		List<QuestLabControls.Step> steps = new ArrayList<>();
		for (int[] mv : moves) {
			int item = mv[0];
			int to = mv[2];
			steps.add(new QuestLabControls.Step("item " + item + " -> slot " + to, () -> {
				Rs2ItemModel there = Rs2Inventory.getItemInSlot(to);
				if (there != null && there.getId() == item) return true;
				Rs2ItemModel live = Rs2Inventory.items().filter(i -> i.getId() == item && i.getSlot() != to).findFirst().orElse(null);
				return live != null && Rs2Inventory.moveItemToSlot(live, to);
			}, () -> {
				Rs2ItemModel there = Rs2Inventory.getItemInSlot(to);
				return there != null && there.getId() == item;
			}));
		}
		return api.job("inventory_arrange", "Arrange inventory (" + moves.size() + " move(s))", Map.of(), null,
				api.controls().sequence(steps, 6));
	}
}
