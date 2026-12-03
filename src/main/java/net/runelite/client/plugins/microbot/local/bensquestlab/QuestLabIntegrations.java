package net.runelite.client.plugins.microbot.local.bensquestlab;

import java.lang.reflect.Method;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import javax.swing.SwingUtilities;
import net.runelite.client.config.ConfigManager;
import net.runelite.client.plugins.Plugin;
import net.runelite.client.plugins.PluginManager;
import net.runelite.client.plugins.microbot.Microbot;
import net.runelite.client.plugins.microbot.local.benactionlog.BenActionLog;
import net.runelite.client.plugins.microbot.questhelper.QuestHelperConfig;
import net.runelite.client.plugins.microbot.questhelper.QuestHelperPlugin;
import net.runelite.client.plugins.microbot.questhelper.questinfo.QuestHelperQuest;

/**
 * Client-level integrations: Quest Helper (built into the client), Agent Server (built in)
 * and DRO's Recorder (a separate Hub jar, so it is reached by class name + reflection and
 * never linked at compile time).
 */
final class QuestLabIntegrations {
	static final String AGENT_SERVER_CLASS = "AgentServerPlugin";
	static final String DRO_RECORDER_CLASS = "DroRecorderPlugin";
	private static final String QH_TURN_ON = "TurnOn";

	private final PluginManager pluginManager;
	private final ConfigManager configManager;
	private final BenActionLog log;

	private volatile boolean droStartedByUs;
	private volatile boolean droEnabledByUs;
	private volatile long droLinkedAt;
	private volatile Path droSession;

	QuestLabIntegrations(PluginManager pluginManager, ConfigManager configManager, BenActionLog log) {
		this.pluginManager = pluginManager;
		this.configManager = configManager;
		this.log = log;
	}

	// ── generic plugin helpers ──────────────────────────────────────────────

	Plugin findPlugin(String simpleClassName) {
		if (pluginManager == null) {
			return null;
		}
		for (Plugin p : pluginManager.getPlugins()) {
			if (p != null && p.getClass().getSimpleName().equals(simpleClassName)) {
				return p;
			}
		}
		return null;
	}

	boolean isActive(Plugin p) {
		return p != null && pluginManager != null && pluginManager.isActive(p);
	}

	/** Enables + starts a plugin on the EDT (RuneLite's plugin list does the same). */
	void enable(Plugin p, String label) {
		if (p == null || isActive(p)) {
			return;
		}
		SwingUtilities.invokeLater(() -> {
			try {
				pluginManager.setPluginEnabled(p, true);
				pluginManager.startPlugin(p);
				log.info(label + " enabled by Quest Lab");
			} catch (Exception e) {
				log.error("Could not enable " + label + ": " + e.getMessage());
			}
		});
	}

	void disable(Plugin p, String label) {
		if (p == null || !isActive(p)) {
			return;
		}
		SwingUtilities.invokeLater(() -> {
			try {
				pluginManager.setPluginEnabled(p, false);
				pluginManager.stopPlugin(p);
				log.info(label + " disabled by Quest Lab");
			} catch (Exception e) {
				log.error("Could not disable " + label + ": " + e.getMessage());
			}
		});
	}

	// ── Quest Helper ────────────────────────────────────────────────────────

	QuestHelperPlugin questHelper() {
		try {
			return Microbot.getPlugin(QuestHelperPlugin.class);
		} catch (RuntimeException | LinkageError e) {
			return null;
		}
	}

	boolean questHelperActive() {
		return isActive(questHelper());
	}

	void enableQuestHelper() {
		enable(questHelper(), "Quest Helper");
	}

	/** What Quest Lab last asked of the autopilot; a Quest Helper-initiated stop is "wanted but off" = blocked. */
	private volatile boolean autopilotWanted;
	private volatile boolean autopilotStoppedByUs;
	private volatile String blockedStatus = "";

	/**
	 * Quest Helper's own autopilot switch ("Enable QuestHelper" in its Microbot section). Reads the live config proxy that
	 * Quest Helper's script gate itself reads, so the answer is what the autopilot will actually do, not a stored guess.
	 */
	boolean questHelperAutopilot() {
		QuestHelperPlugin qh = questHelper();
		try {
			if (qh != null && qh.getConfig() != null) {
				return qh.getConfig().startStopQuestHelper();
			}
		} catch (RuntimeException | LinkageError ignored) {
			// Fall back to the stored value below.
		}
		String v = configManager.getConfiguration(QuestHelperConfig.QUEST_HELPER_GROUP, QH_TURN_ON);
		if (v == null) {
			v = configManager.getRSProfileConfiguration(QuestHelperConfig.QUEST_HELPER_GROUP, QH_TURN_ON);
		}
		return v == null || Boolean.parseBoolean(v);
	}

	/** True while Quest Helper's autopilot loop (its QuestScript) is scheduled and running. */
	boolean questHelperScriptAlive() {
		Object script = QhStepReader.field(questHelper(), "questScript");
		try {
			return script instanceof net.runelite.client.plugins.microbot.Script && ((net.runelite.client.plugins.microbot.Script) script).isRunning();
		} catch (RuntimeException | LinkageError e) {
			return false;
		}
	}

	/** True when Quest Helper has no autopilot iteration in flight (so no click is about to be sent). Unknown counts as idle. */
	boolean questHelperIterationIdle() {
		Object ref = QhStepReader.field(QhStepReader.field(questHelper(), "questScript"), "iterationThread");
		if (ref instanceof java.util.concurrent.atomic.AtomicReference) {
			return ((java.util.concurrent.atomic.AtomicReference<?>) ref).get() == null;
		}
		return true;
	}

	/** Interrupts a running autopilot iteration if this client's Quest Helper supports it. */
	private void cancelQuestHelperIteration() {
		Object script = QhStepReader.field(questHelper(), "questScript");
		if (script == null) {
			return;
		}
		try {
			Method m = script.getClass().getMethod("cancelInFlightIteration");
			m.invoke(script);
		} catch (ReflectiveOperationException | RuntimeException ignored) {
			// Older Quest Helper builds have no such hook; the config switch alone stops the next iteration.
		}
	}

	/** Fire-and-forget switch used by the legacy run paths; prefer {@link #setAutopilotVerified}. */
	void setQuestHelperAutopilot(boolean on) {
		autopilotWanted = on;
		autopilotStoppedByUs = !on;
		if (on) {
			blockedStatus = "";
		}
		writeTurnOn(on);
	}

	/** The write happens on the client thread, the same thread Quest Helper's own settings UI changes run on. */
	private void writeTurnOn(boolean on) {
		Runnable write = () -> {
			configManager.setConfiguration(QuestHelperConfig.QUEST_HELPER_GROUP, QH_TURN_ON, on);
			configManager.setRSProfileConfiguration(QuestHelperConfig.QUEST_HELPER_GROUP, QH_TURN_ON, on);
		};
		try {
			net.runelite.api.Client c = Microbot.getClient();
			if (c == null || c.isClientThread()) {
				write.run();
			} else {
				Microbot.getClientThread().runOnClientThreadOptional(() -> {
					write.run();
					return Boolean.TRUE;
				});
			}
		} catch (RuntimeException e) {
			write.run();
		}
	}

	/** Structured autopilot state: enabled / running / paused / blocked, plus the selected quest. */
	Map<String, Object> autopilotState() {
		Map<String, Object> m = new LinkedHashMap<>();
		QuestHelperPlugin qh = questHelper();
		boolean active = isActive(qh);
		boolean on = active && questHelperAutopilot();
		boolean alive = active && questHelperScriptAlive();
		String selected = active ? selectedQuestHelperQuest() : "";
		boolean blocked = active && !on && autopilotWanted;
		if (blocked && blockedStatus.isEmpty()) {
			String s = Microbot.status;
			blockedStatus = s == null ? "" : s;
		}
		String state;
		if (!active) state = "QUEST_HELPER_OFF";
		else if (on && !alive) state = "ENABLED_NOT_RUNNING";
		else if (on && selected.isEmpty()) state = "ENABLED_NO_QUEST";
		else if (on) state = "RUNNING";
		else if (blocked) state = "BLOCKED";
		else if (autopilotStoppedByUs) state = "PAUSED";
		else state = "OFF";
		m.put("state", state);
		m.put("questHelperActive", active);
		m.put("enabled", on);
		m.put("running", on && alive && !selected.isEmpty());
		m.put("scriptAlive", alive);
		m.put("paused", "PAUSED".equals(state));
		m.put("blocked", blocked);
		m.put("blockedReason", blocked ? blockedStatus : "");
		m.put("selectedQuest", selected);
		String status = Microbot.status;
		m.put("status", status == null ? "" : status);
		return m;
	}

	private static Map<String, Object> result(boolean ok, String code, String message, Map<String, Object> state, boolean changed) {
		Map<String, Object> m = new LinkedHashMap<>();
		m.put("success", ok);
		if (!ok) {
			m.put("code", code);
		}
		m.put("message", ok ? message : code + ": " + message);
		m.put("changed", changed);
		m.put("autopilot", state);
		return m;
	}

	/**
	 * Switch the autopilot and return success only after the new state is observed: the config proxy Quest Helper reads
	 * reports it and, when turning on, its loop is running with a quest selected. Idempotent.
	 */
	Map<String, Object> setAutopilotVerified(boolean on, long timeoutMs) {
		QuestHelperPlugin qh = questHelper();
		if (qh == null) {
			return result(false, "QUEST_HELPER_MISSING", "Quest Helper is not part of this client", autopilotState(), false);
		}
		long deadline = System.currentTimeMillis() + Math.max(500, timeoutMs);
		if (on && !isActive(qh)) {
			enableQuestHelper();
			if (!waitFor(() -> isActive(qh), deadline)) {
				return result(false, "QUEST_HELPER_INACTIVE", "Quest Helper did not start", autopilotState(), false);
			}
		}
		if (on && selectedQuestHelperQuest().isEmpty()) {
			return result(false, "NO_QUEST_SELECTED", "select a quest in Quest Helper before enabling its autopilot", autopilotState(), false);
		}
		boolean already = questHelperAutopilot() == on && (!on ? questHelperIterationIdle() : questHelperScriptAlive());
		if (already) {
			autopilotWanted = on;
			autopilotStoppedByUs = !on;
			return result(true, "", "autopilot already " + (on ? "on" : "off"), autopilotState(), false);
		}
		setQuestHelperAutopilot(on);
		if (!on) {
			cancelQuestHelperIteration();
		}
		// Off is only real once no iteration is in flight; on is only real once Quest Helper's loop is running.
		boolean ok = waitFor(() -> {
			if (questHelperAutopilot() != on) {
				return false;
			}
			if (on) {
				return questHelperScriptAlive();
			}
			if (!questHelperIterationIdle()) {
				cancelQuestHelperIteration();
				return false;
			}
			return true;
		}, deadline);
		Map<String, Object> state = autopilotState();
		if (ok) {
			return result(true, "", "autopilot " + (on ? "on" : "off") + " (observed)", state, true);
		}
		if (on && questHelperAutopilot() && !questHelperScriptAlive()) {
			return result(false, "AUTOPILOT_LOOP_NOT_RUNNING", "the switch is on but Quest Helper's loop is not running; restart Quest Helper", state, true);
		}
		return result(false, "AUTOPILOT_STATE_NOT_REACHED", "Quest Helper did not report autopilot " + (on ? "on" : "off")
				+ " within " + timeoutMs + "ms", state, true);
	}

	private static boolean waitFor(java.util.function.BooleanSupplier condition, long deadline) {
		while (System.currentTimeMillis() < deadline) {
			try {
				if (condition.getAsBoolean()) {
					return true;
				}
			} catch (RuntimeException ignored) {
				// Treat a transient read failure as "not yet".
			}
			try {
				Thread.sleep(120);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				return false;
			}
		}
		try {
			return condition.getAsBoolean();
		} catch (RuntimeException e) {
			return false;
		}
	}

	/** Dispatches the selection; Quest Helper applies it asynchronously on the client thread. */
	boolean selectInQuestHelper(QuestHelperQuest quest) {
		QuestHelperPlugin qh = questHelper();
		if (qh == null || quest == null || !isActive(qh)) {
			return false;
		}
		try {
			if (qh.getSelectedQuest() != null && qh.getSelectedQuest().getQuest() == quest) {
				return true;
			}
			return qh.startQuestHelper(quest.getName());
		} catch (RuntimeException e) {
			log.error("Quest Helper refused " + quest.getName() + ": " + e.getMessage());
			return false;
		}
	}

	/** Selects the quest and returns true only once Quest Helper reports that exact quest as selected. */
	boolean selectVerified(QuestHelperQuest quest, long timeoutMs) {
		if (quest == null) {
			return false;
		}
		long deadline = System.currentTimeMillis() + Math.max(500, timeoutMs);
		QuestHelperPlugin qh = questHelper();
		if (qh != null && !isActive(qh)) {
			enableQuestHelper();
			waitFor(() -> isActive(qh), deadline);
		}
		if (!selectInQuestHelper(quest)) {
			return false;
		}
		return waitFor(() -> quest.getName().equalsIgnoreCase(selectedQuestHelperQuest()), deadline);
	}

	/** Restart Quest Helper (last-resort recovery). Returns once it is active again; the selection is lost. */
	boolean restartQuestHelper(long timeoutMs) {
		QuestHelperPlugin qh = questHelper();
		if (qh == null) {
			return false;
		}
		long deadline = System.currentTimeMillis() + Math.max(2_000, timeoutMs);
		disable(qh, "Quest Helper");
		if (!waitFor(() -> !isActive(qh), deadline)) {
			return false;
		}
		enable(qh, "Quest Helper");
		return waitFor(() -> isActive(qh) && questHelperScriptAlive(), deadline);
	}

	String selectedQuestHelperQuest() {
		QuestHelperPlugin qh = questHelper();
		try {
			return qh == null || qh.getSelectedQuest() == null || qh.getSelectedQuest().getQuest() == null
					? "" : qh.getSelectedQuest().getQuest().getName();
		} catch (RuntimeException e) {
			return "";
		}
	}

	// ── Agent Server ────────────────────────────────────────────────────────

	Plugin agentServer() {
		return findPlugin(AGENT_SERVER_CLASS);
	}

	int agentServerPort() {
		String v = configManager.getConfiguration("agentServer", "port");
		try {
			return v == null ? 8081 : Integer.parseInt(v.trim());
		} catch (NumberFormatException e) {
			return 8081;
		}
	}

	void enableAgentServer() {
		Plugin p = agentServer();
		if (p == null) {
			log.warn("Agent Server is not in this client");
			return;
		}
		enable(p, "Agent Server");
	}

	// ── DRO's Recorder ──────────────────────────────────────────────────────

	Plugin droRecorder() {
		return findPlugin(DRO_RECORDER_CLASS);
	}

	boolean droInstalled() {
		return droRecorder() != null;
	}

	boolean droRecording() {
		Object r = call(droRecorder(), "isRecording");
		return Boolean.TRUE.equals(r);
	}

	boolean droAutoArena() {
		Object r = call(droRecorder(), "automaticArenaRecordingEnabled");
		if (r instanceof Boolean) {
			return (Boolean) r;
		}
		return Boolean.parseBoolean(configManager.getConfiguration("drorecorder", "autoArenaRecording"));
	}

	Path droSession() {
		return droSession;
	}

	/** Starts DRO's manual recording alongside a Quest Lab session. */
	void startDro() {
		Plugin p = droRecorder();
		droStartedByUs = false;
		droEnabledByUs = false;
		droSession = null;
		droLinkedAt = System.currentTimeMillis();
		if (p == null) {
			return;
		}
		if (droAutoArena()) {
			log.warn("DRO's Recorder is in Automatic arena mode, so it only records arenas; turn that off to record quests with it");
			return;
		}
		if (!isActive(p)) {
			// DRO starts a manual recording when it is enabled with automatic mode off.
			droEnabledByUs = true;
			droStartedByUs = true;
			enable(p, "DRO's Recorder");
			return;
		}
		if (!droRecording()) {
			if (call(p, "requestManualRecording") != null || hasMethod(p, "requestManualRecording")) {
				droStartedByUs = true;
				log.info("DRO's Recorder: manual recording requested");
			}
		}
	}

	/** Stops what {@link #startDro()} started and remembers DRO's session folder. */
	void stopDro() {
		Plugin p = droRecorder();
		if (p == null) {
			return;
		}
		droSession = QuestLabPaths.newestDroSession(droLinkedAt);
		if (droEnabledByUs) {
			disable(p, "DRO's Recorder");
		} else if (droStartedByUs && droRecording()) {
			call(p, "requestStopRecording");
			log.info("DRO's Recorder: recording stopped");
		}
		droStartedByUs = false;
		droEnabledByUs = false;
	}

	Map<String, Object> status() {
		Map<String, Object> m = new LinkedHashMap<>();
		QuestHelperPlugin qh = questHelper();
		m.put("questHelperInstalled", qh != null);
		m.put("questHelperActive", isActive(qh));
		m.put("questHelperSelected", selectedQuestHelperQuest());
		m.put("questHelperAutopilot", questHelperAutopilot());
		m.put("questHelperAutopilotState", autopilotState());
		Plugin as = agentServer();
		m.put("agentServerInstalled", as != null);
		m.put("agentServerActive", isActive(as));
		m.put("agentServerPort", agentServerPort());
		Plugin dro = droRecorder();
		m.put("droInstalled", dro != null);
		m.put("droActive", isActive(dro));
		m.put("droRecording", dro != null && droRecording());
		m.put("droAutoArena", dro != null && droAutoArena());
		Path ds = droSession;
		m.put("droSession", ds == null ? "" : ds.toString());
		return m;
	}

	private static Object call(Object target, String method) {
		if (target == null) {
			return null;
		}
		try {
			Method m = target.getClass().getMethod(method);
			return m.invoke(target);
		} catch (ReflectiveOperationException | RuntimeException e) {
			return null;
		}
	}

	private static boolean hasMethod(Object target, String method) {
		try {
			target.getClass().getMethod(method);
			return true;
		} catch (NoSuchMethodException e) {
			return false;
		}
	}
}
