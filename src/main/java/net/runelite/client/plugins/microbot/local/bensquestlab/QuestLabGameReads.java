package net.runelite.client.plugins.microbot.local.bensquestlab;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import net.runelite.api.Client;
import net.runelite.api.CollisionData;
import net.runelite.api.CollisionDataFlag;
import net.runelite.api.GameState;
import net.runelite.api.Item;
import net.runelite.api.ItemComposition;
import net.runelite.api.ItemContainer;
import net.runelite.api.Player;
import net.runelite.api.coords.LocalPoint;
import net.runelite.api.coords.WorldPoint;
import net.runelite.api.widgets.Widget;
import net.runelite.client.plugins.microbot.Microbot;
import net.runelite.client.plugins.microbot.util.bank.Rs2Bank;
import net.runelite.client.plugins.microbot.util.dialogues.Rs2Dialogue;
import net.runelite.client.plugins.microbot.util.shop.Rs2Shop;

/** Read-only extras for agents: exact dialogue state, history, bank, widgets and collision. Nothing here clicks. */
final class QuestLabGameReads {
	private static final int BANK_CONTAINER = 95;
	/** Chat, private chat, friends, ignore and clan interfaces can hold other players' text; never exposed. */
	private static final Set<Integer> SOCIAL_GROUPS = Set.of(7, 160, 161, 162, 163, 164, 429, 432, 701, 707, 712);

	private QuestLabGameReads() {
	}

	private static <T> T onClient(Function<Client, T> f) {
		return Microbot.getClientThread().runOnClientThreadOptional(() -> f.apply(Microbot.getClient())).orElse(null);
	}

	// ── dialogue ────────────────────────────────────────────────────────────

	/**
	 * Distinguishes what is really on screen (visible options / a Continue prompt / plain text) from what the recorder
	 * last remembered, which can be stale after a conversation closes.
	 */
	static Map<String, Object> dialogue(QuestLabRecorder recorder) {
		Map<String, Object> m = new LinkedHashMap<>();
		QuestLabSnapshot s = QuestLabSnapshot.capture(recorder);
		List<String> remembered = recorder.lastOptions();
		boolean hasOptions = !s.options.isEmpty();
		String state = !s.dialogueAvailable ? "UNKNOWN" : hasOptions ? "OPTIONS" : s.continueVisible ? "CONTINUE" : s.inDialogue ? "TEXT" : "NONE";
		m.put("state", state);
		m.put("inDialogue", s.inDialogue);
		m.put("visibleOptions", s.options);
		m.put("options", s.options);
		m.put("continueVisible", s.continueVisible);
		m.put("hasContinue", s.continueVisible);
		m.put("text", s.dialogueText);
		try {
			m.put("question", hasOptions || Rs2Dialogue.hasSelectAnOption() ? strip(Rs2Dialogue.getQuestion()) : "");
			m.put("cutscene", Rs2Dialogue.isInCutScene());
		} catch (RuntimeException ignored) {
		}
		m.put("recordedOptions", remembered);
		m.put("recordedOptionsStale", !remembered.isEmpty() && (!s.dialogueAvailable || !remembered.equals(s.options)));
		return m;
	}

	static Map<String, Object> history(QuestLabRecorder recorder, String type, int limit) {
		Map<String, Object> m = new LinkedHashMap<>();
		boolean recording = recorder.isRecording();
		m.put("recording", recording);
		List<Map<String, Object>> out = new ArrayList<>();
		for (Map<String, Object> e : recorder.recent(0, 2000)) {
			String t = String.valueOf(e.get("type"));
			boolean match = "dialogue".equals(type) ? t.equals("dialogue") || t.equals("dialogue_choice") : t.equals(type);
			if (!match) {
				continue;
			}
			Map<String, Object> row = new LinkedHashMap<>();
			for (String key : new String[]{"seq", "t", "tick", "kind", "speaker", "text", "title", "options", "index", "via", "ctype", "msg"}) {
				if (e.containsKey(key)) {
					row.put(key, e.get(key));
				}
			}
			row.put("type", t);
			out.add(row);
		}
		int n = Math.max(1, Math.min(limit, 200));
		m.put("entries", out.size() > n ? new ArrayList<>(out.subList(out.size() - n, out.size())) : out);
		if (!recording) {
			m.put("note", "Recording is off; entries may be from the last session. Start recording to collect new history.");
		}
		return m;
	}

	// ── bank ────────────────────────────────────────────────────────────────

	static Map<String, Object> bank(String filter, int limit) {
		Map<String, Object> m = new LinkedHashMap<>();
		boolean open = bankOpen();
		m.put("open", open);
		String want = filter == null ? "" : filter.toLowerCase(Locale.ROOT);
		final int maxItems = Math.max(1, Math.min(limit, 400));
		Map<String, Object> result = onClient(c -> {
			Map<String, Object> r = new LinkedHashMap<>();
			if (c.getGameState() != GameState.LOGGED_IN) {
				r.put("known", false);
				return r;
			}
			ItemContainer bank = c.getItemContainer(BANK_CONTAINER);
			if (bank == null) {
				r.put("known", false);
				return r;
			}
			List<Map<String, Object>> items = new ArrayList<>();
			int distinct = 0;
			Item[] all = bank.getItems();
			for (int slot = 0; slot < all.length; slot++) {
				Item it = all[slot];
				if (it == null || it.getId() <= 0 || it.getQuantity() <= 0) {
					continue;
				}
				ItemComposition def = c.getItemDefinition(it.getId());
				String name = def == null ? "" : def.getName();
				if (name == null || name.equals("Bank filler") || name.equals("null")) {
					continue;
				}
				distinct++;
				if (!want.isEmpty() && !name.toLowerCase(Locale.ROOT).contains(want)) {
					continue;
				}
				if (items.size() < maxItems) {
					Map<String, Object> row = new LinkedHashMap<>();
					row.put("slot", slot);
					row.put("id", it.getId());
					row.put("name", name);
					row.put("qty", it.getQuantity());
					items.add(row);
				}
			}
			r.put("known", true);
			r.put("distinctItems", distinct);
			r.put("items", items);
			return r;
		});
		if (result == null) {
			m.put("known", false);
			return m;
		}
		m.putAll(result);
		if (Boolean.TRUE.equals(m.get("known")) && !open) {
			m.put("note", "The bank is closed: this is what the client last saw and may be out of date.");
		}
		if (Boolean.FALSE.equals(m.get("known"))) {
			m.put("note", "The client has not seen the bank this session. Open it once to read it.");
		}
		return m;
	}

	static boolean bankOpen() {
		Boolean open = onClient(c -> {
			Widget widget = c.getWidget(12, 1);
			return widget != null && !widget.isHidden();
		});
		return Boolean.TRUE.equals(open);
	}

	static boolean bankPinVisible() {
		Boolean visible = onClient(c -> Rs2Bank.isBankPinWidgetVisible());
		return Boolean.TRUE.equals(visible);
	}

	// ── widgets ─────────────────────────────────────────────────────────────

	static Map<String, Object> widgets(int group, int depth, int maxNodes) {
		Map<String, Object> m = new LinkedHashMap<>();
		if (group >= 0 && SOCIAL_GROUPS.contains(group)) {
			m.put("error", "chat, friends and clan interfaces are not exposed");
			return m;
		}
		int limit = Math.max(10, Math.min(maxNodes, 400));
		int maxDepth = Math.max(0, Math.min(depth, 6));
		Map<String, Object> result = onClient(c -> {
			Map<String, Object> r = new LinkedHashMap<>();
			int[] budget = {limit};
			List<Map<String, Object>> roots = new ArrayList<>();
			Widget[] rootWidgets = c.getWidgetRoots();
			List<Integer> groups = new ArrayList<>();
			if (rootWidgets != null) {
				for (Widget root : rootWidgets) {
					if (root == null || root.isHidden()) {
						continue;
					}
					int g = root.getId() >>> 16;
					if (SOCIAL_GROUPS.contains(g)) {
						continue;
					}
					if (!groups.contains(g)) {
						groups.add(g);
					}
					if (group >= 0 && g != group) {
						continue;
					}
					if (budget[0] > 0) {
						roots.add(node(root, maxDepth, budget));
					}
				}
			}
			r.put("visibleGroups", groups);
			r.put("nodes", roots);
			r.put("truncated", budget[0] <= 0);
			return r;
		});
		if (result != null) {
			m.putAll(result);
		}
		return m;
	}

	static Map<String, Object> shop() {
		return onClient(c -> {
			Map<String, Object> out = new LinkedHashMap<>();
			boolean open = Rs2Shop.isOpen();
			out.put("open", open);
			List<Map<String, Object>> items = new ArrayList<>();
			if (open && Rs2Shop.shopItems != null) {
				for (net.runelite.client.plugins.microbot.util.inventory.Rs2ItemModel item : Rs2Shop.shopItems) {
					if (item == null || item.getId() <= 0) continue;
					Map<String, Object> row = new LinkedHashMap<>();
					row.put("id", item.getId());
					row.put("name", item.getName());
					row.put("stock", item.getQuantity());
					items.add(row);
				}
			}
			out.put("items", items);
			out.put("note", open ? "Live shop stock; prices may be dynamic and are not exposed here." : "Shop interface is closed.");
			return out;
		});
	}

	static int shopStock(int itemId) {
		Integer stock = onClient(c -> {
			if (!Rs2Shop.isOpen() || Rs2Shop.shopItems == null) return -1;
			return Rs2Shop.shopItems.stream().filter(item -> item != null && item.getId() == itemId)
					.mapToInt(item -> Math.max(0, item.getQuantity())).sum();
		});
		return stock == null ? -1 : stock;
	}

	private static Map<String, Object> node(Widget w, int depth, int[] budget) {
		budget[0]--;
		Map<String, Object> n = new LinkedHashMap<>();
		int id = w.getId();
		n.put("id", id);
		n.put("group", id >>> 16);
		n.put("child", id & 0xFFFF);
		n.put("type", w.getType());
		String text = w.getText();
		if (text != null && !text.isEmpty()) {
			String t = strip(text);
			n.put("text", t.length() > 140 ? t.substring(0, 137) + "..." : t);
		}
		String name = w.getName();
		if (name != null && !name.isEmpty()) {
			n.put("name", strip(name));
		}
		if (w.getItemId() > 0) {
			n.put("itemId", w.getItemId());
		}
		List<String> actions = new ArrayList<>();
		if (w.getActions() != null) {
			for (String a : w.getActions()) {
				if (a != null && !a.isEmpty()) {
					actions.add(a);
				}
			}
		}
		if (!actions.isEmpty()) {
			n.put("actions", actions);
		}
		if (depth > 0) {
			List<Map<String, Object>> kids = new ArrayList<>();
			for (Widget[] set : new Widget[][]{w.getStaticChildren(), w.getDynamicChildren(), w.getNestedChildren()}) {
				if (set == null) {
					continue;
				}
				for (Widget child : set) {
					if (child == null || child.isHidden() || budget[0] <= 0) {
						continue;
					}
					Map<String, Object> cn = node(child, depth - 1, budget);
					if (cn.size() > 4 || cn.containsKey("children")) {
						kids.add(cn);
					}
				}
			}
			if (!kids.isEmpty()) {
				n.put("children", kids);
			}
		}
		return n;
	}

	// ── collision ───────────────────────────────────────────────────────────

	/** A character grid around the player: '#' blocked, '.' open, '@' you, '?' outside the loaded scene. */
	static Map<String, Object> collision(int radius) {
		int r = Math.max(1, Math.min(radius, 15));
		Map<String, Object> result = onClient(c -> {
			Map<String, Object> m = new LinkedHashMap<>();
			Player me = c.getLocalPlayer();
			CollisionData[] maps = c.getCollisionMaps();
			if (c.getGameState() != GameState.LOGGED_IN || me == null || maps == null) {
				m.put("error", "not logged in");
				return m;
			}
			LocalPoint lp = me.getLocalLocation();
			WorldPoint wp = QuestLabRecorder.playerPoint(c);
			int plane = c.getTopLevelWorldView().getPlane();
			if (lp == null || plane < 0 || plane >= maps.length || maps[plane] == null) {
				m.put("error", "no collision data for this floor");
				return m;
			}
			int[][] flags = maps[plane].getFlags();
			int sx = lp.getSceneX();
			int sy = lp.getSceneY();
			List<String> rows = new ArrayList<>();
			for (int dy = r; dy >= -r; dy--) {
				StringBuilder row = new StringBuilder();
				for (int dx = -r; dx <= r; dx++) {
					int x = sx + dx;
					int y = sy + dy;
					if (dx == 0 && dy == 0) {
						row.append('@');
					} else if (x < 0 || y < 0 || x >= flags.length || y >= flags[x].length) {
						row.append('?');
					} else {
						row.append((flags[x][y] & CollisionDataFlag.BLOCK_MOVEMENT_FULL) != 0 ? '#' : '.');
					}
				}
				rows.add(row.toString());
			}
			m.put("player", wp == null ? null : new int[]{wp.getX(), wp.getY(), wp.getPlane()});
			m.put("radius", r);
			m.put("northIsUp", true);
			m.put("legend", "# fully blocked  . not fully blocked  @ you  ? outside the loaded scene");
			m.put("warning", "A dot does not guarantee the tile is reachable; directional walls and transports are not shown.");
			m.put("rows", rows);
			if (wp != null) {
				m.put("topLeftTile", new int[]{wp.getX() - r, wp.getY() + r, wp.getPlane()});
			}
			return m;
		});
		return result == null ? Map.of("error", "client thread unavailable") : result;
	}

	private static String strip(String s) {
		return s == null ? "" : QuestLabSnapshot.strip(s);
	}
}
