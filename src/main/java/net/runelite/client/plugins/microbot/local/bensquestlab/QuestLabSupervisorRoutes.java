package net.runelite.client.plugins.microbot.local.bensquestlab;

import com.google.gson.Gson;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Supplier;
import net.runelite.client.plugins.microbot.local.bensquestlab.QuestLabDriverOwner.Owner;
import net.runelite.client.plugins.microbot.questhelper.questinfo.QuestHelperQuest;

/**
 * HTTP/MCP routes for the quest queue, the supervisor, AI intervention, execution history and server management. All
 * state-changing routes go through {@link QuestLabApi#needAct}, so account binding and action permissions apply exactly
 * as for every other action; reads are always available. No route returns a credential.
 */
final class QuestLabSupervisorRoutes {
	private final Gson gson;
	private final BensQuestLabConfig config;
	private final QuestLabApi api;
	private final QuestLabSupervisor supervisor;
	private final QuestLabKnowledge knowledge;
	private final QuestLabRegistry registry;
	private final QuestLabIntegrations integrations;
	private final QuestLabAgentBridge bridge;
	private final QuestLabMcp mcp;
	private final QuestLabSupervisor.Host host;
	private final Supplier<Map<String, Object>> identityStatus;
	private final long startedAt = System.currentTimeMillis();

	QuestLabSupervisorRoutes(Gson gson, BensQuestLabConfig config, QuestLabApi api, QuestLabSupervisor supervisor,
			QuestLabKnowledge knowledge, QuestLabRegistry registry, QuestLabIntegrations integrations, QuestLabAgentBridge bridge,
			QuestLabMcp mcp, QuestLabSupervisor.Host host, Supplier<Map<String, Object>> identityStatus) {
		this.gson = gson;
		this.config = config;
		this.api = api;
		this.supervisor = supervisor;
		this.knowledge = knowledge;
		this.registry = registry;
		this.integrations = integrations;
		this.bridge = bridge;
		this.mcp = mcp;
		this.host = host;
		this.identityStatus = identityStatus;
	}

	Object handle(String method, String path, Map<String, String> q, Map<String, Object> b) {
		switch (method + " " + path) {
			// ── queue ───────────────────────────────────────────────────────
			case "POST /questlab/queue/start":
				return api.needPermission(() -> queueStart(q, b));
			case "GET /questlab/queue/status":
				return queueStatus();
			case "POST /questlab/queue/pause":
				return supervisor.pause(QuestLabApi.str(q, b, "reason"));
			case "POST /questlab/queue/resume":
				return api.needPermission(supervisor::resume);
			case "POST /questlab/queue/stop":
				return supervisor.stop(QuestLabApi.str(q, b, "reason"));
			case "POST /questlab/queue/add":
				return api.needPermission(() -> supervisor.queue().add(strings(QuestLabApi.arg(q, b, "quests")), QuestLabApi.intArg(q, b, "position", -1)));
			case "POST /questlab/queue/remove":
				return api.needPermission(() -> supervisor.queue().remove(QuestLabApi.str(q, b, "quest")));
			case "POST /questlab/queue/reorder":
				return api.needPermission(() -> supervisor.queue().reorder(QuestLabApi.str(q, b, "quest"), QuestLabApi.intArg(q, b, "index", 0)));
			case "POST /questlab/queue/skip":
				return api.needPermission(() -> supervisor.skipCurrent(QuestLabApi.str(q, b, "reason")));
			case "POST /questlab/queue/retry":
				return api.needPermission(() -> supervisor.queue().retry(QuestLabApi.str(q, b, "quest")));
			case "GET /questlab/queue/history":
				return history(QuestLabApi.intArg(q, b, "limit", 20));
			case "GET /questlab/queue/suggest":
				return suggest(q, b);
			case "GET /questlab/quest/prepare":
				return prepare(QuestLabApi.str(q, b, "quest"));

			// ── supervisor and AI intervention ──────────────────────────────
			case "GET /questlab/supervisor/status":
				return supervisor.status(QuestLabApi.boolArg(q, b, "verbose"));
			case "POST /questlab/supervisor/pause":
				return supervisor.pause(QuestLabApi.str(q, b, "reason"));
			case "POST /questlab/supervisor/resume":
				return api.needPermission(supervisor::resume);
			case "POST /questlab/supervisor/recover":
				return api.needPermission(() -> supervisor.recoverNow(QuestLabApi.str(q, b, "action"), QuestLabApi.longArg(q, b, "waitMs", 15_000)));
			case "GET /questlab/supervisor/blockers":
				return supervisor.blockers();
			case "POST /questlab/supervisor/take-control":
				return api.needPermission(() -> supervisor.takeControl(QuestLabApi.str(q, b, "who"), "manual".equalsIgnoreCase(QuestLabApi.str(q, b, "owner"))));
			case "POST /questlab/supervisor/release-control":
				return supervisor.releaseControl(QuestLabApi.boolArg(q, b, "resume"));
			case "GET /questlab/supervisor/wait":
				return supervisor.waitForChange(QuestLabApi.longArg(q, b, "timeoutMs", 20_000), QuestLabApi.intArg(q, b, "sinceCompleted", -1) < 0
						? completedNow() : QuestLabApi.intArg(q, b, "sinceCompleted", 0), waitState(q, b));
			case "GET /questlab/nav/diagnostics":
				return navDiagnostics(q, b);
			case "GET /questlab/dialogue/advice":
				return dialogueAdvice(q, b);

			// ── history, reports, knowledge ─────────────────────────────────
			case "GET /questlab/execution/history":
				return history(QuestLabApi.intArg(q, b, "limit", 20));
			case "GET /questlab/report/optimization":
				return optimization(QuestLabApi.str(q, b, "quest"), QuestLabApi.intArg(q, b, "limit", 1));
			case "GET /questlab/knowledge/search":
				return knowledgeSearch(q, b);

			// ── server management (never returns credentials) ───────────────
			case "GET /questlab/server/health":
				return health();
			case "GET /questlab/server/diagnostics":
				return diagnostics();
			case "GET /questlab/server/connections":
				return connections();
			case "GET /questlab/server/clients":
				return clients();
			case "GET /questlab/server/identity":
				return identity();
			case "GET /questlab/server/binding":
				return identityStatus.get();
			case "GET /questlab/server/tunnel":
				return tunnel();
			case "GET /questlab/server/integrations":
				return integrationStatus();
			case "GET /questlab/server/capabilities":
				return serverCapabilities();
			case "GET /questlab/autopilot/status":
				return autopilotStatus();
			default:
				return QuestLabApi.NOT_FOUND;
		}
	}

	// ── queue ───────────────────────────────────────────────────────────────

	private Object queueStart(Map<String, String> q, Map<String, Object> b) {
		String driver = QuestLabApi.str(q, b, "driver");
		if (!driver.isEmpty() && !"quest_helper_autopilot".equalsIgnoreCase(driver)) {
			return QuestLabQueue.fail("DRIVER_UNSUPPORTED", "the queue drives Quest Helper's autopilot; driver '" + driver + "' is not available");
		}
		QuestLabQueue.Options o = new QuestLabQueue.Options();
		o.autoPrepare = flag(q, b, "autoPrepare", true);
		o.autoRecover = flag(q, b, "autoRecover", true);
		o.recordEachQuest = flag(q, b, "recordEachQuest", true);
		o.hardcoreSafety = flag(q, b, "hardcoreSafety", true);
		o.continueOnRecoverableBlocker = flag(q, b, "continueOnRecoverableBlocker", true);
		o.autoPrereqs = flag(q, b, "autoPrereqs", true);
		// Combat on a hardcore account needs the request AND the local Quest Lab setting; the AI cannot grant itself either.
		o.allowCombat = flag(q, b, "allowCombat", false) && config.allowCombat();
		long wait = QuestLabApi.longArg(q, b, "aiWaitSeconds", 600);
		o.aiWaitMs = Math.max(30, Math.min(wait, 3_600)) * 1_000L;
		List<String> names = strings(QuestLabApi.arg(q, b, "quests"));
		Map<String, Object> picked = null;
		if (names.isEmpty()) {
			Map<String, Object> sel = selectionArgs(q, b);
			if (sel == null) {
				return QuestLabQueue.fail("NO_QUESTS", "give quests[] or a selection such as {count:5, difficulty:'novice', combat:'avoid'}");
			}
			QuestLabQuestPicker.Request r = request(sel, o);
			QuestLabQuestPicker.Result res = supervisor.suggest(r);
			picked = new LinkedHashMap<>();
			List<Object> why = new ArrayList<>();
			for (QuestLabQuestPicker.Pick p : res.picks) {
				names.add(p.candidate.name);
				why.add(p.toMap());
			}
			picked.put("selected", why);
			picked.put("rejectedCount", res.rejected.size());
			if (names.isEmpty()) {
				Map<String, Object> m = QuestLabQueue.fail("NOTHING_SUITABLE", "no quest matches the objective on live journal data");
				m.put("rejected", res.rejected);
				return m;
			}
		}
		Map<String, Object> out = supervisor.start(names, o, QuestLabApi.str(q, b, "requestId"));
		if (picked != null) {
			out.put("selection", picked);
		}
		List<String> warnings = new ArrayList<>();
		if (integrations.isActive(integrations.findPlugin("QuestWatchdogPlugin"))) {
			warnings.add("The 'Quest Helper Watchdog' plugin is enabled: it can switch Quest Helper off on a dialogue stall. "
					+ "The supervisor will detect and recover that, but disable it to avoid two watchdogs.");
		}
		if (!integrations.questHelperActive()) {
			warnings.add("Quest Helper is not running; the supervisor will start it.");
		}
		if (!warnings.isEmpty()) {
			out.put("warnings", warnings);
		}
		return out;
	}

	private Object queueStatus() {
		Map<String, Object> m = supervisor.queue().status(true);
		m.put("driver", supervisor.owner().owner().name());
		return m;
	}

	// ── navigation and dialogue advice ──────────────────────────────────────

	private Object navDiagnostics(Map<String, String> q, Map<String, Object> b) {
		String quest = QuestLabApi.str(q, b, "quest");
		if (quest.isEmpty()) {
			QuestLabQueue.Item cur = supervisor.queue().current();
			quest = cur == null ? "" : cur.quest;
		}
		QuestLabNav.Snapshot n = host.nav(quest);
		Map<String, Object> m = new LinkedHashMap<>();
		m.put("success", true);
		m.put("quest", quest);
		if (n == null) {
			m.put("available", false);
			m.put("note", "no navigation observation available in this client build");
			return m;
		}
		m.put("available", true);
		m.put("player", n.player);
		m.put("target", n.target);
		m.put("planeDelta", n.planeDelta);
		m.put("note", n.note);
		m.put("chosen", QuestLabNav.describe(n.chosen));
		List<Object> candidates = new ArrayList<>();
		for (QuestLabNav.Nearby x : n.candidates) {
			Map<String, Object> c = new LinkedHashMap<>();
			c.put("id", x.id);
			c.put("name", x.name);
			c.put("kind", x.kind.name());
			c.put("option", x.option);
			c.put("tile", x.tile);
			c.put("distance", x.distance);
			c.put("changesPlane", x.kind.changesPlane());
			candidates.add(c);
		}
		m.put("candidates", candidates);
		m.put("failedTransitions", n.failed);
		m.put("walk", api.handle("GET", "/questlab/walk/status", new HashMap<>(), new HashMap<>()));
		m.put("hint", "A target on another plane needs a transition, not a walk. No candidate in the needed direction means the route is impossible from here.");
		return m;
	}

	private Object dialogueAdvice(Map<String, String> q, Map<String, Object> b) {
		String quest = QuestLabApi.str(q, b, "quest");
		if (quest.isEmpty()) {
			QuestLabQueue.Item cur = supervisor.queue().current();
			quest = cur == null ? "" : cur.quest;
		}
		QuestLabDialogue.Advice a = host.dialogueAdvice(quest);
		Map<String, Object> m = new LinkedHashMap<>();
		m.put("success", true);
		m.put("quest", quest);
		if (a == null) {
			m.put("available", false);
			return m;
		}
		m.put("available", true);
		m.put("dialogueText", a.dialogueText);
		m.put("options", a.options);
		m.put("action", a.act.name());
		m.put("option", a.option);
		m.put("index", a.index);
		m.put("source", a.source.name());
		m.put("reason", a.reason);
		m.put("repeated", a.repeated);
		m.put("note", a.act == QuestLabDialogue.Act.GIVE_UP
				? "No exact Quest Helper or wiki answer: this is escalated instead of guessed."
				: "The answer comes from Quest Helper first, then a unique wiki transcript match.");
		return m;
	}

	private Object history(int limit) {
		Map<String, Object> m = new LinkedHashMap<>();
		m.put("success", true);
		m.put("executions", supervisor.queue().history(limit));
		m.put("reports", knowledge.reports("", Math.min(limit, 20)).stream().map(r -> {
			Map<String, Object> s = new LinkedHashMap<>();
			s.put("quest", r.get("quest"));
			s.put("verifiedComplete", r.get("verifiedComplete"));
			s.put("durationMs", r.get("durationMs"));
			s.put("file", r.get("file"));
			return s;
		}).collect(java.util.stream.Collectors.toList()));
		return m;
	}

	private Object optimization(String quest, int limit) {
		List<Map<String, Object>> reports = knowledge.reports(quest, Math.max(1, Math.min(limit, 20)));
		Map<String, Object> m = new LinkedHashMap<>();
		m.put("success", true);
		m.put("reports", reports);
		if (reports.isEmpty()) {
			m.put("message", "no report yet" + (quest.isEmpty() ? "" : " for " + quest) + "; one is written after each verified completion");
		}
		return m;
	}

	private Object knowledgeSearch(Map<String, String> q, Map<String, Object> b) {
		Map<String, Object> m = new LinkedHashMap<>();
		m.put("success", true);
		String quest = QuestLabApi.str(q, b, "quest");
		m.put("entries", knowledge.search(QuestLabApi.str(q, b, "q"), quest, QuestLabApi.str(q, b, "kind"), QuestLabApi.intArg(q, b, "limit", 25)));
		if (!quest.isEmpty()) {
			m.put("reliabilityPercent", knowledge.reliability(quest));
			m.put("knownBlockers", knowledge.knownBlockers(quest));
		}
		return m;
	}

	private Object suggest(Map<String, String> q, Map<String, Object> b) {
		QuestLabQueue.Options o = new QuestLabQueue.Options();
		Map<String, Object> sel = selectionArgs(q, b);
		QuestLabQuestPicker.Request r = request(sel == null ? new LinkedHashMap<>() : sel, o);
		QuestLabQuestPicker.Result res = supervisor.suggest(r);
		Map<String, Object> m = new LinkedHashMap<>();
		m.put("success", true);
		List<Object> picks = new ArrayList<>();
		for (QuestLabQuestPicker.Pick p : res.picks) picks.add(p.toMap());
		m.put("picks", picks);
		m.put("rejected", res.rejected);
		m.put("note", "Ranked from the live quest journal and requirement checks, never cached completion data.");
		return m;
	}

	private Map<String, Object> selectionArgs(Map<String, String> q, Map<String, Object> b) {
		Object nested = b.get("selection");
		Map<String, Object> m = new LinkedHashMap<>();
		if (nested instanceof Map) {
			for (Map.Entry<?, ?> e : ((Map<?, ?>) nested).entrySet()) m.put(String.valueOf(e.getKey()), e.getValue());
		}
		for (String k : new String[]{"count", "difficulty", "combat", "prioritiseNearby", "autoPrepare", "hardcoreSafety", "includeMembers"}) {
			Object v = QuestLabApi.arg(q, b, k);
			if (v != null && !m.containsKey(k)) m.put(k, v);
		}
		return m.isEmpty() ? null : m;
	}

	private QuestLabQuestPicker.Request request(Map<String, Object> sel, QuestLabQueue.Options o) {
		QuestLabQuestPicker.Request r = new QuestLabQuestPicker.Request();
		r.count = (int) Math.max(1, Math.min(num(sel.get("count"), 5), 25));
		r.difficulty = sel.get("difficulty") == null ? "novice" : String.valueOf(sel.get("difficulty")).toLowerCase(Locale.ROOT);
		if ("any".equals(r.difficulty)) r.difficulty = "";
		r.combat = sel.get("combat") == null ? "avoid" : String.valueOf(sel.get("combat"));
		r.prioritiseNearby = !"false".equalsIgnoreCase(String.valueOf(sel.get("prioritiseNearby")));
		r.includeMembers = !"false".equalsIgnoreCase(String.valueOf(sel.get("includeMembers")));
		r.allowCombat = o.allowCombat;
		for (String banned : QuestLabSupervisorHost.UNSUPPORTED) r.exclude.add(QuestLabQuestPicker.key(banned));
		return r;
	}

	private Object prepare(String quest) {
		QuestHelperQuest qq = QuestLabSupervisorHost.exact(quest);
		if (qq == null) {
			return QuestLabQueue.fail("UNKNOWN_QUEST", "not a Quest Helper quest: " + quest);
		}
		QuestLabSupervisor.Readiness r = host.readiness(qq.getName());
		Map<String, Object> m = new LinkedHashMap<>();
		m.put("success", true);
		m.put("quest", qq.getName());
		m.put("known", r.known);
		m.put("difficulty", r.difficulty);
		m.put("length", r.length);
		m.put("unmetQuests", r.unmetQuests);
		m.put("unmetSkills", r.unmetSkills);
		m.put("unmetOther", r.unmetOther);
		m.put("missingItems", r.missingItems);
		m.put("combatFoes", r.kills);
		m.put("recommendedItems", r.recommended);
		m.put("travelItems", QuestLabSupervisor.travelItems(r.recommended));
		m.put("wikiCached", r.wikiKnown);
		m.put("state", host.live(qq.getName()).state);
		m.put("hardcore", host.hardcore());
		m.put("ironFamily", host.ironFamily());
		if (host.hardcore()) {
			QuestLabSafety.QuestFacts f = new QuestLabSafety.QuestFacts();
			f.name = qq.getName();
			f.difficulty = r.difficulty;
			f.kills = r.kills;
			f.wikiKnown = r.wikiKnown;
			String refusal = QuestLabSafety.hardcoreRefusal(f, false, 5);
			m.put("hardcoreRefusal", refusal);
		}
		m.put("knowledge", knowledge.search("", qq.getName(), "BLOCKER", 5));
		m.put("reliabilityPercent", knowledge.reliability(qq.getName()));
		if (!r.note.isEmpty()) m.put("note", r.note);
		return m;
	}

	// ── qh_select / qh_autopilot (verified, ownership-aware) ────────────────

	/** Verified autopilot switch that takes or releases driver ownership so nothing else drives at the same time. */
	Object autopilot(Map<String, String> q, Map<String, Object> b) {
		boolean on = QuestLabApi.boolArg(q, b, "on");
		QuestLabDriverOwner owner = supervisor.owner();
		Owner now = owner.owner();
		if (now == Owner.EMERGENCY_STOP) {
			return QuestLabQueue.fail("EMERGENCY_STOP", "emergency stop is latched");
		}
		if (on) {
			if (now != Owner.QUEST_HELPER_AUTOPILOT) {
				Map<String, Object> r = owner.acquire(Owner.QUEST_HELPER_AUTOPILOT, "qh_autopilot", "autopilot requested");
				if (!Boolean.TRUE.equals(r.get("success"))) return r;
			}
			Map<String, Object> res = integrations.setAutopilotVerified(true, 5_000);
			if (!Boolean.TRUE.equals(res.get("success")) && now != Owner.QUEST_HELPER_AUTOPILOT) {
				owner.release(Owner.QUEST_HELPER_AUTOPILOT, "autopilot did not start");
			}
			res.put("owner", owner.owner().name());
			return res;
		}
		Map<String, Object> res = integrations.setAutopilotVerified(false, 5_000);
		if (Boolean.TRUE.equals(res.get("success")) && (now == Owner.QUEST_HELPER_AUTOPILOT)) {
			owner.release(Owner.QUEST_HELPER_AUTOPILOT, "autopilot switched off");
		}
		res.put("owner", owner.owner().name());
		return res;
	}

	private Object autopilotStatus() {
		Map<String, Object> m = new LinkedHashMap<>();
		m.put("success", true);
		m.put("autopilot", integrations.autopilotState());
		m.put("driver", supervisor.owner().owner().name());
		return m;
	}

	/** qh_select with optional autoPrepare / record / autopilot; each step is verified and reported. */
	Object select(Map<String, String> q, Map<String, Object> b) {
		String name = QuestLabApi.str(q, b, "quest");
		QuestHelperQuest quest = QuestLabSupervisorHost.exact(name);
		if (quest == null) {
			quest = QuestVarIndex.find(name);
		}
		if (quest == null) {
			return QuestLabApi.msg(false, "unknown quest: " + name);
		}
		boolean wantAutopilot = QuestLabApi.boolArg(q, b, "autopilot");
		boolean prepare = QuestLabApi.boolArg(q, b, "autoPrepare");
		boolean record = QuestLabApi.boolArg(q, b, "record");
		List<Map<String, Object>> steps = new ArrayList<>();
		Map<String, Object> out = new LinkedHashMap<>();
		out.put("quest", quest.getName());
		out.put("steps", steps);
		QuestLabDriverOwner owner = supervisor.owner();
		if (owner.owner() == Owner.EMERGENCY_STOP) {
			return QuestLabQueue.fail("EMERGENCY_STOP", "emergency stop is latched");
		}
		if (supervisor.queue().active() && owner.owner() != Owner.AI_INTERVENTION) {
			return QuestLabQueue.fail("DRIVER_BUSY", "the quest queue is running; pause it or take control with quest_supervisor_take_control");
		}
		step(steps, "identity", true, "bound character verified by the action gate");
		if (wantAutopilot || prepare || record) {
			Map<String, Object> r = owner.acquire(Owner.QUEST_HELPER_AUTOPILOT, "qh_select", "starting " + quest.getName());
			if (!Boolean.TRUE.equals(r.get("success"))) {
				return r;
			}
			step(steps, "stopPreviousDriver", true, "single driver acquired");
		}
		boolean closed = host.closeCompletionInterface();
		step(steps, "closeCompletionInterface", closed, closed ? "none open" : "close requested; check again");
		QuestHelperQuest chosen = quest;
		boolean selected = integrations.selectVerified(chosen, 8_000);
		step(steps, "select", selected, selected ? "Quest Helper reports " + chosen.getName() + " selected" : "Quest Helper did not report it selected");
		if (!selected) {
			out.putAll(QuestLabQueue.fail("SELECT_NOT_VERIFIED", "Quest Helper did not select " + quest.getName() + " (finished, unknown or Quest Helper off)"));
			release(owner, wantAutopilot || prepare || record);
			return out;
		}
		if (prepare || wantAutopilot) {
			QuestLabSupervisor.Readiness rd = host.readiness(quest.getName());
			Map<String, Object> req = new LinkedHashMap<>();
			req.put("known", rd.known);
			req.put("unmetQuests", rd.unmetQuests);
			req.put("unmetSkills", rd.unmetSkills);
			req.put("unmetOther", rd.unmetOther);
			req.put("missingItems", rd.missingItems);
			out.put("requirements", req);
			boolean hard = !rd.unmetSkills.isEmpty() || !rd.unmetQuests.isEmpty() || !rd.unmetOther.isEmpty();
			step(steps, "inspectRequirements", rd.known && !hard, hard ? "requirements not met" : "met");
			if (hard) {
				out.putAll(QuestLabQueue.fail("REQUIREMENTS_NOT_MET", "the quest cannot start: " + (rd.unmetQuests.isEmpty()
						? (rd.unmetSkills.isEmpty() ? rd.unmetOther : rd.unmetSkills) : rd.unmetQuests)));
				release(owner, true);
				return out;
			}
			if (prepare) {
				host.configureObtain(!host.ironFamily());
				step(steps, "prepareSupplies", true, rd.missingItems.isEmpty() ? "nothing missing"
						: "Quest Helper will obtain " + rd.missingItems + (host.ironFamily() ? " (ironman: bank and world only)" : " from bank/shops/GE"));
			}
		}
		if (record) {
			try {
				if (host.recording()) host.stopRecording();
				String s = host.startRecording(quest.getName());
				step(steps, "record", host.recording(), host.recording() ? s : "recording could not be verified; quest continues");
			} catch (RuntimeException e) {
				step(steps, "record", false, e.getMessage());
			}
		}
		if (wantAutopilot) {
			Map<String, Object> ap = integrations.setAutopilotVerified(true, 6_000);
			boolean ok = Boolean.TRUE.equals(ap.get("success"));
			step(steps, "enableAutopilot", ok, String.valueOf(ap.get("message")));
			out.put("autopilot", ap.get("autopilot"));
			if (!ok) {
				out.putAll(QuestLabQueue.fail("AUTOPILOT_NOT_STARTED", String.valueOf(ap.get("message"))));
				release(owner, true);
				return out;
			}
		} else if (prepare || record) {
			release(owner, true);
		}
		out.put("success", true);
		out.put("driver", owner.owner().name());
		return out;
	}

	private static void release(QuestLabDriverOwner owner, boolean held) {
		if (held) {
			owner.release(Owner.QUEST_HELPER_AUTOPILOT, "qh_select finished without autopilot");
		}
	}

	private static void step(List<Map<String, Object>> steps, String name, boolean ok, String detail) {
		Map<String, Object> m = new LinkedHashMap<>();
		m.put("step", name);
		m.put("ok", ok);
		m.put("detail", detail);
		steps.add(m);
	}

	// ── server management ───────────────────────────────────────────────────

	private Object health() {
		Map<String, Object> m = new LinkedHashMap<>();
		m.put("success", true);
		boolean running = bridge.isRunning();
		m.put("status", running ? (Microbot_isLoggedIn() ? "READY" : "READY_NOT_LOGGED_IN") : "SERVER_DOWN");
		m.put("serverRunning", running);
		m.put("port", bridge.port());
		m.put("requestedPort", bridge.requestedPort());
		m.put("portAdjusted", running && bridge.port() != bridge.requestedPort());
		if (!bridge.lastError().isEmpty()) m.put("lastError", bridge.lastError());
		m.put("questLabVersion", BensQuestLabPlugin.version);
		m.put("account", QuestLabPaths.account());
		m.put("uptimeMs", System.currentTimeMillis() - startedAt);
		m.put("toolCount", mcp.toolCount());
		m.put("chatGptEndpointEnabled", config.chatGptMcp());
		m.put("actionsEnabled", config.allowBridgeAutomation());
		m.put("chatGptMayAct", config.chatGptMayAct());
		m.put("identity", identityStatus.get());
		m.put("instanceId", registry.instanceId());
		m.put("driver", supervisor.owner().owner().name());
		m.put("queueState", supervisor.queue().queue() == null ? "IDLE" : supervisor.queue().queue().state.name());
		return m;
	}

	private static boolean Microbot_isLoggedIn() {
		return net.runelite.client.plugins.microbot.Microbot.isLoggedIn();
	}

	@SuppressWarnings("unchecked")
	private Object diagnostics() {
		Map<String, Object> m = new LinkedHashMap<>();
		m.putAll((Map<String, Object>) health());
		Map<String, Object> jvm = new LinkedHashMap<>();
		jvm.put("java", System.getProperty("java.version"));
		jvm.put("os", System.getProperty("os.name"));
		jvm.put("pid", ProcessHandle.current().pid());
		jvm.put("maxMemoryMb", Runtime.getRuntime().maxMemory() / (1024 * 1024));
		jvm.put("freeMemoryMb", Runtime.getRuntime().freeMemory() / (1024 * 1024));
		m.put("jvm", jvm);
		Map<String, Object> flags = new LinkedHashMap<>();
		flags.put("agentBridge", config.agentBridge());
		flags.put("agentBridgeAutoPort", config.agentBridgeAutoPort());
		flags.put("routerMode", config.routerMode());
		flags.put("supervisorAutoResume", config.supervisorAutoResume());
		flags.put("allowCombat", config.allowCombat());
		flags.put("linkDroRecorder", config.linkDroRecorder());
		m.put("settings", flags);
		m.put("integrations", section(integrations::status));
		m.put("registry", section(registry::self));
		m.put("tunnel", section(this::tunnelState));
		m.put("registryConflicts", section(() -> {
			Map<String, Object> c = new LinkedHashMap<>();
			c.put("conflicts", QuestLabRegistry.conflicts(QuestLabRegistry.list(gson)));
			return c;
		}).get("conflicts"));
		m.put("supervisor", section(() -> supervisor.status(false)));
		m.put("note", "No credentials, tokens or token file paths are included in diagnostics.");
		return m;
	}

	private Object connections() {
		Map<String, Object> m = new LinkedHashMap<>();
		m.put("success", true);
		List<Map<String, Object>> entries = QuestLabRegistry.list(gson);
		m.put("clients", entries);
		m.put("conflicts", QuestLabRegistry.conflicts(entries));
		m.put("thisInstance", registry.instanceId());
		m.put("tunnel", tunnelState());
		return m;
	}

	private Object clients() {
		Map<String, Object> m = new LinkedHashMap<>();
		m.put("success", true);
		m.put("thisInstance", registry.instanceId());
		m.put("clients", QuestLabRegistry.list(gson));
		return m;
	}

	private Object identity() {
		Map<String, Object> m = new LinkedHashMap<>(registry.self());
		m.put("success", true);
		m.put("binding", identityStatus.get());
		return m;
	}

	Map<String, Object> tunnelState() {
		Path f = QuestLabPaths.base().resolve("tunnel-state").resolve(QuestLabPaths.account() + ".json");
		try {
			if (Files.isRegularFile(f)) {
				@SuppressWarnings("unchecked") Map<String, Object> m = gson.fromJson(Files.readString(f, StandardCharsets.UTF_8), Map.class);
				if (m != null) {
					m.remove("apiKey");
					return m;
				}
			}
		} catch (IOException | RuntimeException ignored) {
			// Reported as unmanaged below.
		}
		Map<String, Object> m = new LinkedHashMap<>();
		m.put("managedBy", "none");
		m.put("status", "UNKNOWN");
		m.put("note", "Quest Lab Server Manager is not running (or has not started a tunnel); a manually launched tunnel is not visible here.");
		return m;
	}

	private Object tunnel() {
		Map<String, Object> m = new LinkedHashMap<>();
		m.put("success", true);
		m.put("tunnel", tunnelState());
		m.put("localEndpoint", bridge.isRunning() ? "http://127.0.0.1:" + bridge.port() + "/chatgpt/mcp" : "");
		m.put("chatGptEndpointEnabled", config.chatGptMcp());
		return m;
	}

	private Object integrationStatus() {
		Map<String, Object> m = new LinkedHashMap<>();
		m.put("success", true);
		m.putAll(section(integrations::status));
		return m;
	}

	/** One failing section must not take a whole diagnostics answer down; it reports its own error instead. */
	private static Map<String, Object> section(Supplier<Map<String, Object>> s) {
		try {
			Map<String, Object> m = s.get();
			return m == null ? new LinkedHashMap<>() : m;
		} catch (RuntimeException | LinkageError e) {
			Map<String, Object> m = new LinkedHashMap<>();
			m.put("error", e.getClass().getSimpleName() + (e.getMessage() == null ? "" : ": " + e.getMessage()));
			return m;
		}
	}

	private Object serverCapabilities() {
		Map<String, Object> m = new LinkedHashMap<>();
		m.put("success", true);
		m.put("plugin", "Bens Quest Lab " + BensQuestLabPlugin.version);
		m.put("toolCount", mcp.toolCount());
		Map<String, Object> f = new LinkedHashMap<>();
		f.put("questQueue", true);
		f.put("autonomousSupervisor", true);
		f.put("bidirectionalAutopilot", true);
		f.put("verifiedQuestSelection", true);
		f.put("driverOwnership", true);
		f.put("stallAndLoopDetection", true);
		f.put("automaticRecovery", true);
		f.put("hardcoreSafety", true);
		f.put("executionReports", true);
		f.put("knowledgeSearch", true);
		f.put("clientRegistry", true);
		f.put("autoPort", config.agentBridgeAutoPort());
		m.put("features", f);
		m.put("recoveryActions", java.util.Arrays.toString(QuestLabRecovery.Action.values()));
		m.put("unsupportedQuests", new ArrayList<>(QuestLabSupervisorHost.UNSUPPORTED));
		m.put("notSupported", List.of("bank PIN entry", "banking or buying for hardcore/ironman beyond what Quest Helper itself does",
				"combat quests on hardcore without local combat permission", "quests Quest Helper has no helper for"));
		return m;
	}

	private int completedNow() {
		QuestLabQueue.Queue qq = supervisor.queue().queue();
		return qq == null ? 0 : qq.completedCount;
	}

	private String waitState(Map<String, String> q, Map<String, Object> b) {
		String s = QuestLabApi.str(q, b, "sinceState");
		if (!s.isEmpty()) return s;
		Map<String, Object> st = supervisor.status(false);
		return st.get("queueState") + "/" + st.get("itemState");
	}

	// ── helpers ─────────────────────────────────────────────────────────────

	private static boolean flag(Map<String, String> q, Map<String, Object> b, String key, boolean fallback) {
		Object v = QuestLabApi.arg(q, b, key);
		if (v == null) return fallback;
		if (v instanceof Boolean) return (Boolean) v;
		return "true".equalsIgnoreCase(String.valueOf(v).trim());
	}

	private static double num(Object o, double fallback) {
		if (o instanceof Number) return ((Number) o).doubleValue();
		try {
			return o == null ? fallback : Double.parseDouble(String.valueOf(o));
		} catch (NumberFormatException e) {
			return fallback;
		}
	}

	static List<String> strings(Object o) {
		List<String> out = new ArrayList<>();
		if (o instanceof List) {
			for (Object x : (List<?>) o) {
				if (x != null && !String.valueOf(x).isBlank()) out.add(String.valueOf(x).trim());
			}
		} else if (o instanceof String && !((String) o).isBlank()) {
			String s = (String) o;
			if (s.startsWith("[")) {
				s = s.substring(1, s.length() - 1);
			}
			for (String part : s.split(",\\s*")) {
				if (!part.isBlank()) out.add(part.replaceAll("^\"|\"$", "").trim());
			}
		}
		return out;
	}
}
