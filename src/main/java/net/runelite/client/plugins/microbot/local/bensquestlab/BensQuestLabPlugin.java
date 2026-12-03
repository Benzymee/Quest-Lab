package net.runelite.client.plugins.microbot.local.bensquestlab;

import com.google.gson.Gson;
import com.google.inject.Provides;
import java.awt.BorderLayout;
import java.awt.Desktop;
import java.awt.FlowLayout;
import java.awt.event.KeyEvent;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.text.SimpleDateFormat;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import javax.inject.Inject;
import javax.swing.BorderFactory;
import javax.swing.JButton;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JTextField;
import javax.swing.table.DefaultTableModel;
import net.runelite.api.Client;
import net.runelite.api.GameState;
import net.runelite.api.coords.WorldPoint;
import net.runelite.api.events.ActorDeath;
import net.runelite.api.events.ChatMessage;
import net.runelite.api.events.GameStateChanged;
import net.runelite.api.events.ClientTick;
import net.runelite.api.events.GameTick;
import net.runelite.api.events.HitsplatApplied;
import net.runelite.api.events.ItemContainerChanged;
import net.runelite.api.events.MenuOptionClicked;
import net.runelite.api.events.StatChanged;
import net.runelite.api.events.VarbitChanged;
import net.runelite.api.events.WidgetClosed;
import net.runelite.api.events.WidgetLoaded;
import net.runelite.client.callback.ClientThread;
import net.runelite.client.config.ConfigManager;
import net.runelite.client.eventbus.Subscribe;
import net.runelite.client.events.ConfigChanged;
import net.runelite.client.input.KeyListener;
import net.runelite.client.input.KeyManager;
import net.runelite.client.input.MouseManager;
import net.runelite.client.plugins.Plugin;
import net.runelite.client.plugins.PluginDescriptor;
import net.runelite.client.plugins.PluginManager;
import net.runelite.client.plugins.microbot.local.benactionlog.BenActionLog;
import net.runelite.client.plugins.microbot.local.bencommon.BenPluginTitles;
import net.runelite.client.plugins.microbot.local.bencommon.BenzymeBotCursor;
import net.runelite.client.plugins.microbot.local.bencommon.MouseDataBridge;
import net.runelite.client.plugins.microbot.local.hubui.AnalyticsGuiLauncher;
import net.runelite.client.plugins.microbot.local.hubui.HubSwingTheme;
import net.runelite.client.plugins.microbot.local.hubui.ScriptAnalyticsWindow;
import net.runelite.client.plugins.microbot.local.hubui.SimpleScriptGui;
import net.runelite.client.plugins.microbot.questhelper.questinfo.QuestHelperQuest;
import net.runelite.client.ui.ClientUI;
import net.runelite.client.ui.overlay.OverlayManager;
import net.runelite.client.util.HotkeyListener;

@PluginDescriptor(
		name = BenPluginTitles.PREFIX + "Quest Lab",
		description = "Records quests as you play them and analyses them into quest plans. Runs an autonomous quest queue over "
				+ "Quest Helper's autopilot with stall detection, recovery and verified completion; supervised replay pauses at "
				+ "unverified actions. Links DRO's Recorder, shows Agent Server status and serves a local Agent Bridge API.",
		tags = {"quest", "recorder", "replay", "quest helper", "agent", "analysis", "local", "mouse"},
		authors = {"Ben"},
		version = BensQuestLabPlugin.version,
		minClientVersion = "2.6.49",
		enabledByDefault = false,
		isExternal = true
)
public class BensQuestLabPlugin extends Plugin {
	static final String version = "1.13.2";
	private static final Set<String> MARKER_KINDS = Set.of("IMPORTANT", "MISTAKE", "CHECKPOINT", "NOTE", "SAFESPOT");
	private static final String[] TIMELINE_COLUMNS = {"#", "Time", "Type", "What", "Tile"};
	private static final int TIMELINE_ROWS = 400;

	@Inject private QuestLabReplayScript script;
	@Inject private BensQuestLabConfig config;
	@Inject private QuestLabOverlay overlay;
	@Inject private QuestLabTargetOverlay targetOverlay;
	@Inject private Client client;
	@Inject private ClientThread clientThread;
	@Inject private ClientUI clientUI;
	@Inject private MouseManager mouseManager;
	@Inject private KeyManager keyManager;
	@Inject private PluginManager pluginManager;
	@Inject private OverlayManager overlayManager;
	@Inject private ConfigManager configManager;
	@Inject private Gson baseGson;
	@Inject private okhttp3.OkHttpClient okHttpClient;

	private final MouseDataBridge mouseBridge = new MouseDataBridge();
	private final QuestLabAnalyzer analyzer = new QuestLabAnalyzer();
	private Gson gson;
	private QuestLabRecorder recorder;
	private QuestLabIntegrations integrations;
	private QuestLabAgentBridge bridge;
	private QuestWikiStore wiki;
	private QuestLabMcp mcp;
	private volatile String guideLine = "";
	private int guideTicks;
	private volatile String wikiHtmlKey = "";
	private volatile String wikiHtml = "";
	private volatile String transcriptHtmlKey = "";
	private volatile String transcriptHtml = "";
	private SimpleScriptGui analyticsGui;
	private AnalyticsGuiLauncher guiLauncher;
	private QuestLabSettingsLauncher settingsLauncher;
	private QuestLabSettingsWindow settingsWindow;
	private volatile QuestLabPlaystyle playstyle;
	private volatile QuestLabIdentity identity;
	private ScheduledExecutorService mouseExecutor;
	private ScheduledFuture<?> mouseFuture;
	private ExecutorService worker;
	private HotkeyListener importantHotkey;
	private HotkeyListener mistakeHotkey;
	private HotkeyListener checkpointHotkey;
	private HotkeyListener pauseHotkey;
	private KeyListener dialogueKeys;

	private volatile boolean pendingAutoRecord;
	private volatile String lastAnalysis = "No session analysed yet.";
	private volatile String lastAnalysisDir = "";
	private volatile List<String[]> sessionRows = new ArrayList<>();
	private volatile long sessionRowsAt;
	private volatile Instant enabledAt = Instant.now();
	private DefaultTableModel timelineModel;
	private long timelineSeq;
	private JTextField noteField;

	@Provides
	BensQuestLabConfig provideConfig(ConfigManager manager) {
		return manager.getConfig(BensQuestLabConfig.class);
	}

	/** Runs once the plugin is loaded (even while disabled) so the cog opens the settings window in both states. */
	@Inject
	void installSettingsCog() {
		if (settingsLauncher != null) {
			return;
		}
		settingsWindow = new QuestLabSettingsWindow(configManager, config,
				() -> openFolder(QuestLabPaths.sessions()), this::downloadAllWiki);
		settingsLauncher = new QuestLabSettingsLauncher(settingsWindow::open,
				() -> pluginManager.getPlugins().contains(this));
		settingsLauncher.start();
	}

	@Override
	protected void startUp() {
		HubSwingTheme.ensureRuneLiteLookAndFeel();
		enabledAt = Instant.now();
		gson = QuestLabGson.create(baseGson);
		BenActionLog log = script.actionLog();
		log.startSession("v" + version);
		// One account label per client process: it selects the data folder, tokens and character binding.
		QuestLabPaths.setAccount(config.accountLabel());
		identity = QuestLabIdentity.forAccount(QuestLabPaths.account());
		script.identityGuard = identity::check;
		script.questRunIdentity = identity::status;
		log.info("Account label '" + QuestLabPaths.account() + "' (" + QuestLabPaths.root() + ")");
		// Recorded mouse curves are never installed: automated input uses the client's standard mouse.
		mouseBridge.restore();
		worker = Executors.newSingleThreadExecutor(r -> {
			Thread t = new Thread(r, "BensQuestLab-Analyze");
			t.setDaemon(true);
			return t;
		});

		recorder = new QuestLabRecorder(gson, log);
		applyRecorderSettings();
		integrations = new QuestLabIntegrations(pluginManager, configManager, log);
		wiki = new QuestWikiStore(okHttpClient, gson, log);
		wiki.maxAgeDays = config.wikiMaxAgeDays();
		wiki.onlineRagEnabled = config.wikiOnlineRag();
		wiki.onlineRagBaseUrl = config.wikiOnlineRagUrl();
		script.init(config, recorder, integrations, wiki, this::onRunFinished);

		overlay.bind(this);
		targetOverlay.bind(this);
		overlayManager.add(overlay);
		overlayManager.add(targetOverlay);
		registerKeys();

		analyticsGui = buildGui();
		guiLauncher = new AnalyticsGuiLauncher(this, overlayManager, mouseManager, this::openAnalyticsGui);
		guiLauncher.start();
		installSettingsCog();
		BenzymeBotCursor.start(overlayManager, clientUI, mouseManager);

		bridge = new QuestLabAgentBridge(gson, new BridgeController(), log);
		QuestLabApi api = new QuestLabApi(config, recorder, script, integrations, wiki, () -> guideLine);
		playstyle = new QuestLabPlaystyle(QuestLabPlaystyle.defaultDir(), config, script::busy, () -> {
			net.runelite.client.plugins.microbot.questhelper.questinfo.QuestHelperQuest q = recorder.targetQuest();
			return q == null ? "" : q.getName();
		});
		api.attachPlaystyle(playstyle);
		api.identityGuard = identity::check;
		api.identityStatus = identity::status;
		script.dialogueService = new QuestLabDialogueService(config, recorder, script, identity::check, identity::status);
		keyManager.registerKeyListener(playstyle.keys);
		mouseManager.registerMouseWheelListener(playstyle.wheel);
		mcp = new QuestLabMcp(gson, bridge::route);
		QuestLabChatGptMcp chatGpt = new QuestLabChatGptMcp(gson, mcp, config);
		bridge.attach(api, mcp, chatGpt);
		bridge.attachRouter(new QuestLabRouter(gson, chatGpt::handle, QuestLabPaths.account(), config::routerPeers,
				label -> QuestLabRouter.readToken(QuestLabPaths.chatGptTokenFile(label)), QuestLabRouter.LOOPBACK),
				config::routerMode);
		writeMcpClientNotes();
		if (config.agentBridge()) {
			bridge.start(config.agentBridgePort(), config.agentBridgeAutoPort());
		}
		startSupervisor(api, chatGpt, log);
		script.startLoop();
		QuestLabMode mode = config.mode();
		pendingAutoRecord = config.recordOnEnable() && (!mode.isAutomated() || config.recordDuringAutomation());
		if (mode.isAutomated()) {
			script.requestStart(mode);
		}
		log.info("Quest Lab " + version + " ready: mode " + mode.label()
				+ (pendingAutoRecord ? ", recording starts when you are logged in" : ""));
	}

	// ── autonomous quest supervisor ─────────────────────────────────────────

	private QuestLabSupervisor supervisor;
	private QuestLabSupervisorHost supervisorHost;
	private QuestLabRegistry registry;

	private void startSupervisor(QuestLabApi api, QuestLabChatGptMcp chatGpt, BenActionLog log) {
		QuestLabKnowledge knowledge = new QuestLabKnowledge(QuestLabPaths.root().resolve("agent/knowledge.jsonl"),
				QuestLabPaths.root().resolve("reports"), version, clientVersion());
		supervisorHost = new QuestLabSupervisorHost(config, recorder, script, integrations, wiki, api, identity::check,
				identity::status, this::queueStartRecording, () -> stopRecording("quest queue", config.analyzeOnStop()));
		QuestLabQueue queue = new QuestLabQueue(QuestLabPaths.root().resolve("agent/quest-queue.json"),
				QuestLabPaths.root().resolve("agent/quest-queue-history.jsonl"), supervisorHost::canonical);
		supervisor = new QuestLabSupervisor(supervisorHost, queue, knowledge, new QuestLabWatchdog(), new QuestLabSupervisor.Settings());
		QuestLabQueue.Queue restored = queue.queue();
		if (restored != null && (restored.state == QuestLabQueue.QueueState.RUNNING || restored.state == QuestLabQueue.QueueState.ATTENTION)
				&& !config.supervisorAutoResume()) {
			queue.pause("client restarted; the live quest state is reconciled before anything runs. Use quest_queue_resume "
					+ "or enable 'Resume the quest queue after a restart'.");
		}
		registry = new QuestLabRegistry(gson, this::registryInfo);
		QuestLabSupervisorRoutes routes = new QuestLabSupervisorRoutes(gson, config, api, supervisor, knowledge, registry,
				integrations, bridge, mcp, supervisorHost, identity::status);
		api.supervisorRoutes = routes;
		api.ownerGate = this::ownerGate;
		api.emergencyHook = why -> supervisor.emergencyStop(why);
		script.supervisorTick = supervisor::tick;
		registry.start();
		log.info("Quest supervisor ready; queue " + (restored == null ? "empty" : restored.state));
	}

	private String ownerGate() {
		QuestLabSupervisor s = supervisor;
		if (s == null) {
			return null;
		}
		QuestLabDriverOwner.Owner o = s.owner().owner();
		if (o == QuestLabDriverOwner.Owner.AI_INTERVENTION) {
			s.owner().touch(o);
			return null;
		}
		if (o == QuestLabDriverOwner.Owner.EMERGENCY_STOP) {
			return "EMERGENCY_STOP: Quest Lab is stopped; restart the plugin after checking the game";
		}
		boolean queueActive = s.queue().active();
		if (o == QuestLabDriverOwner.Owner.IDLE && !queueActive) {
			return null;
		}
		return "DRIVER_BUSY: " + (o == QuestLabDriverOwner.Owner.IDLE ? "the quest queue" : o.name())
				+ " owns game input; call quest_supervisor_take_control to act yourself (and quest_supervisor_release_control after)";
	}

	private Path queueStartRecording(String quest) {
		startRecording(quest, "quest queue");
		long end = System.currentTimeMillis() + 6_000;
		while (System.currentTimeMillis() < end && !recorder.isRecording()) {
			try {
				Thread.sleep(150);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				break;
			}
		}
		return recorder.isRecording() ? recorder.sessionDir() : null;
	}

	private static String clientVersion() {
		try {
			return net.runelite.client.RuneLiteProperties.getVersion();
		} catch (RuntimeException | LinkageError e) {
			return "unknown";
		}
	}

	private Map<String, Object> registryInfo() {
		Map<String, Object> m = new LinkedHashMap<>();
		m.put("runeliteVersion", clientVersion());
		boolean running = bridge != null && bridge.isRunning();
		int port = running ? bridge.port() : 0;
		m.put("port", port);
		m.put("mcpEndpoint", running ? "http://127.0.0.1:" + port + "/mcp" : "");
		m.put("chatgptEndpoint", running && config.chatGptMcp() ? "http://127.0.0.1:" + port + "/chatgpt/mcp" : "");
		m.put("routerEndpoint", running && config.routerMode() ? "http://127.0.0.1:" + port + "/chatgpt/router/mcp" : "");
		Map<String, Object> id = identity == null ? new LinkedHashMap<>() : identity.status();
		m.put("boundCharacter", id.getOrDefault("boundCharacter", ""));
		m.put("loggedInCharacter", id.getOrDefault("loggedInCharacter", ""));
		m.put("bindingStatus", Boolean.TRUE.equals(id.get("mayAct")) ? "OK" : String.valueOf(id.getOrDefault("reason", "UNBOUND")));
		m.put("ready", running && config.chatGptMcp());
		Map<String, Object> integ = new LinkedHashMap<>();
		integ.put("questHelper", integrations != null && integrations.questHelperActive());
		integ.put("agentServer", integrations != null && integrations.isActive(integrations.agentServer()));
		integ.put("droRecorder", integrations != null && integrations.droInstalled());
		integ.put("recording", recorder != null && recorder.isRecording());
		m.put("integrations", integ);
		if (supervisor != null) {
			m.put("activeDriver", supervisor.owner().owner().name());
			QuestLabQueue.Item cur = supervisor.queue().current();
			m.put("activeQuest", cur == null ? "" : cur.quest);
			QuestLabQueue.Queue q = supervisor.queue().queue();
			m.put("queueState", q == null ? "IDLE" : q.state.name());
			m.put("completedQuests", q == null ? 0 : q.completedCount);
		}
		Path ts = QuestLabPaths.base().resolve("tunnel-state").resolve(QuestLabPaths.account() + ".json");
		try {
			if (Files.isRegularFile(ts)) {
				@SuppressWarnings("unchecked") Map<String, Object> t = gson.fromJson(Files.readString(ts), Map.class);
				if (t != null) {
					m.put("tunnelId", t.getOrDefault("tunnelId", ""));
					m.put("tunnelStatus", t.getOrDefault("status", ""));
				}
			}
		} catch (java.io.IOException | RuntimeException ignored) {
			// Tunnel state is optional.
		}
		return m;
	}

	@Override
	protected void shutDown() {
		pendingAutoRecord = false;
		if (registry != null) {
			registry.stop();
		}
		if (supervisor != null) {
			supervisor.onShutdown();
			script.supervisorTick = null;
		}
		script.shutdown();
		stopRecording("plugin disabled", config.analyzeOnStop());
		if (bridge != null) {
			bridge.stop();
		}
		unregisterKeys();
		if (playstyle != null) {
			keyManager.unregisterKeyListener(playstyle.keys);
			mouseManager.unregisterMouseWheelListener(playstyle.wheel);
			playstyle.shutdown();
			playstyle = null;
		}
		overlayManager.remove(overlay);
		overlayManager.remove(targetOverlay);
		BenzymeBotCursor.stop();
		if (guiLauncher != null) {
			guiLauncher.stop();
			guiLauncher = null;
		}
		if (mouseFuture != null) {
			mouseFuture.cancel(false);
		}
		if (mouseExecutor != null) {
			mouseExecutor.shutdownNow();
		}
		mouseBridge.restore();
		if (analyticsGui != null) {
			analyticsGui.close();
		}
		analyticsGui = null;
		timelineModel = null;
		if (wiki != null) {
			wiki.shutdown();
		}
		if (worker != null) {
			// Let a queued analysis finish (it is quick); the thread is a daemon either way.
			worker.shutdown();
		}
		script.actionLog().endSession("Stopped");
	}

	// ── accessors for overlays / bridge ─────────────────────────────────────

	QuestLabRecorder recorder() {
		return recorder;
	}

	QuestLabReplayScript script() {
		return script;
	}

	String recordingClock() {
		long s = Math.max(0, (System.currentTimeMillis() - recorder.startedAt()) / 1000);
		return String.format(Locale.ROOT, "%d:%02d", s / 60, s % 60);
	}

	String questLabel() {
		QuestHelperQuest q = script.automationActive && script.quest() != null ? script.quest() : recorder.targetQuest();
		return q == null ? "(auto)" : q.getName();
	}

	String stageLabel() {
		int stage = recorder.targetStage();
		return stage < 0 ? "-" : String.valueOf(stage);
	}

	// ── recording control (any thread) ──────────────────────────────────────

	void startRecording(String questHint, String reason) {
		if (recorder == null) {
			return;
		}
		if (recorder.isRecording()) {
			script.actionLog().info("Already recording " + recorder.sessionName());
			return;
		}
		clientThread.invoke(() -> {
			if (client.getGameState() != GameState.LOGGED_IN) {
				pendingAutoRecord = true;
				script.actionLog().info("Recording will start when you log in");
				return;
			}
			try {
				Map<String, Object> extra = new LinkedHashMap<>();
				extra.put("mode", script.automationActive ? script.runMode.name() : QuestLabMode.RECORD_ONLY.name());
				extra.put("integrations", integrations.status());
				recorder.start(client, questHint == null || questHint.isBlank() ? config.questName() : questHint, reason, extra);
				if (config.linkDroRecorder()) {
					integrations.startDro();
				}
			} catch (Exception e) {
				script.actionLog().error("Could not start recording: " + e.getMessage());
			}
		});
	}

	Path stopRecording(String reason, boolean analyze) {
		if (recorder == null || !recorder.isRecording()) {
			return null;
		}
		Map<String, Object> extra = new LinkedHashMap<>();
		if (config.linkDroRecorder() && integrations != null) {
			integrations.stopDro();
			Path dro = integrations.droSession();
			if (dro != null) {
				extra.put("droSession", dro.toString());
			}
		}
		Path dir = recorder.stop(reason, extra);
		if (dir != null && analyze) {
			analyzeAsync(dir);
		}
		return dir;
	}

	void analyzeAsync(Path dir) {
		ExecutorService w = worker;
		if (dir == null || w == null || w.isShutdown()) {
			return;
		}
		w.execute(() -> {
			try {
				QuestLabAnalyzer.Result r = analyzer.analyzeSession(dir, config.wikiCrossCheck()
						? q -> config.wikiAutoFetch() ? wiki.fetchNow(q) : wiki.cached(q) : null);
				lastAnalysis = r.summary;
				lastAnalysisDir = dir.getFileName().toString();
				sessionRowsAt = 0;
				script.actionLog().info("Analysis " + dir.getFileName() + ": " + r.summary);
				for (String warning : r.plan.warnings) {
					script.actionLog().warn("Plan: " + warning);
				}
				script.actionLog().info("Wrote " + QuestLabPaths.PLAN + ", " + QuestLabPaths.REPORT
						+ (r.codeFile == null ? "" : ", " + r.codeFile.getFileName()));
			} catch (Exception e) {
				script.actionLog().error("Analysis of " + dir.getFileName() + " failed: " + e.getMessage());
			}
		});
	}

	private void analyzeNewest() {
		List<Path> sessions = QuestLabPaths.listSessions();
		Path current = recorder.sessionDir();
		for (Path p : sessions) {
			if (!p.equals(current) && Files.exists(p.resolve(QuestLabPaths.TIMELINE))) {
				analyzeAsync(p);
				return;
			}
		}
		script.actionLog().warn("No finished session to analyse yet");
	}

	private void marker(String kind) {
		String note = noteField == null ? "" : noteField.getText();
		recorder.marker(kind, note);
		if (noteField != null) {
			noteField.setText("");
		}
		if (!recorder.isRecording()) {
			script.actionLog().warn("Marker " + kind + " ignored: not recording");
		}
	}

	private void onRunFinished(String reason) {
		if (recorder != null && recorder.isRecording()) {
			stopRecording("run finished: " + reason, config.analyzeOnStop());
		}
	}

	// ── events ──────────────────────────────────────────────────────────────
	@Subscribe
	public void onClientTick(ClientTick event) {
		QuestLabDialogueService dialogue = script.dialogueService;
		if (dialogue != null) dialogue.onClientTick(client);
	}

	@Subscribe
	public void onGameTick(GameTick event) {
		if (recorder == null) {
			return;
		}
		recorder.onGameTick(client);
		QuestLabIdentity id = identity;
		if (id != null && id.onTick(client, config.rebindCharacter())) {
			configManager.setConfiguration(BensQuestLabConfig.GROUP, "rebindCharacter", false);
			script.actionLog().info("Account '" + id.label() + "' is now bound to the logged-in character");
		}
		QuestLabPlaystyle ps = playstyle;
		if (ps != null) {
			ps.onGameTick(client);
		}
		if (++guideTicks >= 3) {
			guideTicks = 0;
			updateGuideLine();
		}
		if (pendingAutoRecord && client.getGameState() == GameState.LOGGED_IN && !recorder.isRecording()) {
			pendingAutoRecord = false;
			startRecording("", "plugin enabled");
		}
	}

	@Subscribe
	public void onGameStateChanged(GameStateChanged event) {
		if (event.getGameState() != GameState.LOGGED_IN && script.dialogueService != null) {
			script.dialogueService.releaseForGameStateChange();
		}
		if (recorder != null) {
			recorder.onGameStateChanged(client, event.getGameState());
		}
	}

	@Subscribe
	public void onMenuOptionClicked(MenuOptionClicked event) {
		if (recorder != null) {
			recorder.onMenuOptionClicked(client, event);
		}
		QuestLabPlaystyle ps = playstyle;
		if (ps != null) {
			ps.onMenuOptionClicked(client, event);
		}
	}

	@Subscribe
	public void onVarbitChanged(VarbitChanged event) {
		if (recorder != null) {
			recorder.onVarbitChanged(client, event);
		}
	}

	@Subscribe
	public void onItemContainerChanged(ItemContainerChanged event) {
		if (recorder != null) {
			recorder.onItemContainerChanged(client, event);
		}
		QuestLabPlaystyle ps = playstyle;
		if (ps != null) {
			ps.onItemContainerChanged(client, event);
		}
	}

	@Subscribe
	public void onChatMessage(ChatMessage event) {
		if (recorder != null) {
			recorder.onChatMessage(event);
		}
	}

	@Subscribe
	public void onStatChanged(StatChanged event) {
		if (recorder != null) {
			recorder.onStatChanged(event);
		}
	}

	@Subscribe
	public void onWidgetLoaded(WidgetLoaded event) {
		if (recorder != null) {
			recorder.onWidgetLoaded(event.getGroupId());
		}
	}

	@Subscribe
	public void onWidgetClosed(WidgetClosed event) {
		if (recorder != null) {
			recorder.onWidgetClosed(event.getGroupId());
		}
	}

	@Subscribe
	public void onHitsplatApplied(HitsplatApplied event) {
		if (recorder != null) {
			recorder.onHitsplat(client, event);
		}
	}

	@Subscribe
	public void onActorDeath(ActorDeath event) {
		if (recorder != null) {
			recorder.onActorDeath(client, event.getActor());
		}
	}

	@Subscribe
	public void onConfigChanged(ConfigChanged event) {
		if (!BensQuestLabConfig.GROUP.equals(event.getGroup())) {
			return;
		}
		String key = event.getKey();
		if (BensQuestLabConfig.DOWNLOAD_WIKI_KEY.equals(key)) {
			downloadAllWiki();
			return;
		}
		if ("wikiMaxAgeDays".equals(key) && wiki != null) {
			wiki.maxAgeDays = config.wikiMaxAgeDays();
		}
		if (BensQuestLabConfig.OPEN_FOLDER_KEY.equals(key)) {
			openFolder(QuestLabPaths.sessions());
			return;
		}
		if ("agentBridge".equals(key) || "agentBridgePort".equals(key) || "agentBridgeAutoPort".equals(key)) {
			if (bridge != null) {
				bridge.stop();
				if (config.agentBridge()) {
					bridge.start(config.agentBridgePort(), config.agentBridgeAutoPort());
				}
			}
		}
		if (("chatGptMayAct".equals(key) && !config.chatGptMayAct())
				|| ("chatGptMcp".equals(key) && !config.chatGptMcp())
				|| ("allowBridgeAutomation".equals(key) && !config.allowBridgeAutomation())) {
			 script.cancelJobs("Quest Lab remote action permission disabled");
			if (script.dialogueService != null) script.dialogueService.releaseForGameStateChange();
		}
		applyRecorderSettings();
	}

	private void applyRecorderSettings() {
		if (recorder == null) {
			return;
		}
		recorder.breadcrumbTiles = config.breadcrumbTiles();
		recorder.recordChat = config.recordChat();
		recorder.recordCombat = config.recordCombat();
		recorder.recordInterfaces = config.recordInterfaces();
	}

	// ── keys ────────────────────────────────────────────────────────────────

	private void registerKeys() {
		importantHotkey = hotkey(config::importantKey, () -> recorder.marker("IMPORTANT", ""));
		mistakeHotkey = hotkey(config::mistakeKey, () -> recorder.marker("MISTAKE", ""));
		checkpointHotkey = hotkey(config::checkpointKey, () -> recorder.marker("CHECKPOINT", ""));
		pauseHotkey = hotkey(config::pauseKey, () -> recorder.setPaused(!recorder.isPaused()));
		keyManager.registerKeyListener(importantHotkey);
		keyManager.registerKeyListener(mistakeHotkey);
		keyManager.registerKeyListener(checkpointHotkey);
		keyManager.registerKeyListener(pauseHotkey);
		dialogueKeys = new KeyListener() {
			@Override
			public void keyTyped(KeyEvent e) {
			}

			@Override
			public void keyPressed(KeyEvent e) {
				char c = e.getKeyChar();
				if (c >= '1' && c <= '9' && !e.isControlDown() && !e.isAltDown() && recorder != null) {
					recorder.onDialogueKey(c - '0');
				}
			}

			@Override
			public void keyReleased(KeyEvent e) {
			}
		};
		keyManager.registerKeyListener(dialogueKeys);
	}

	private void unregisterKeys() {
		for (KeyListener l : new KeyListener[]{importantHotkey, mistakeHotkey, checkpointHotkey, pauseHotkey, dialogueKeys}) {
			if (l != null) {
				keyManager.unregisterKeyListener(l);
			}
		}
		importantHotkey = mistakeHotkey = checkpointHotkey = pauseHotkey = null;
		dialogueKeys = null;
	}

	private static HotkeyListener hotkey(java.util.function.Supplier<net.runelite.client.config.Keybind> key, Runnable action) {
		return new HotkeyListener(key) {
			@Override
			public void hotkeyPressed() {
				action.run();
			}
		};
	}

	// ── GUI ─────────────────────────────────────────────────────────────────

	private SimpleScriptGui buildGui() {
		return new SimpleScriptGui(
				"Bens Quest Lab — Analytics",
				this::cardValues,
				mouseBridge,
				script.actionLog(),
				steer("Start recording", () -> startRecording("", "steering")),
				steer("Stop recording + analyse", () -> stopRecording("steering", true)),
				steer("Pause / resume recording", () -> recorder.setPaused(!recorder.isPaused())),
				steer("Mark important", () -> marker("IMPORTANT")),
				steer("Mark last click a mistake", () -> marker("MISTAKE")),
				steer("Add checkpoint", () -> marker("CHECKPOINT")),
				steer("Analyse newest session", this::analyzeNewest),
				steer("Open sessions folder", () -> openFolder(QuestLabPaths.sessions())),
				steer("Open Quest Lab settings ⚙", () -> { if (settingsWindow != null) settingsWindow.open(); }),
				steer("Start Replay", () -> script.requestStart(QuestLabMode.REPLAY)),
				steer("Start Smart (replay + Quest Helper)", () -> script.requestStart(QuestLabMode.SMART)),
				steer("Start Quest Helper guided", () -> script.requestStart(QuestLabMode.QH_GUIDED)),
				steer("Quest Helper autopilot (manual only)", () -> script.requestStart(QuestLabMode.QUEST_HELPER)),
				steer("Cancel agent jobs", () -> script.cancelJobs("Steering")),
				steer("Pause / Resume run", script::togglePause),
				steer("Stop run", () -> script.stopAutomation("stopped from the Steering tab")),
				steer("Walk to Quest Helper step", script::requestWalkToQuestHelperStep),
				steer("Reload recorded plans", script::requestReloadPlans),
				steer("Fetch wiki for this quest", this::fetchWikiForQuest),
				steer("Download all quest wiki pages", this::downloadAllWiki),
				steer("Walk to quest start (wiki)", script::requestWalkToQuestStart),
				steer("Open wiki quick guide in browser", this::openWikiGuide),
				steer("Enable Quest Helper", () -> integrations.enableQuestHelper()),
				steer("Enable Agent Server", () -> integrations.enableAgentServer()),
				steer("Stop plugin", this::requestDisable))
				.addTab("Timeline", this::buildTimelineTab, this::refreshTimeline)
				.addHtmlTab("Quest", this::questHtml)
				.addHtmlTab("Plans", this::plansHtml)
				.addHtmlTab("Wiki", this::wikiHtml)
				.addHtmlTab("Transcript", this::transcriptHtml)
				.addHtmlTab("Integrations", this::integrationsHtml)
				.addHtmlTab("Agent API", this::agentApiHtml)
				.addTab("Notes", this::buildNotesTab, null)
				.version(version);
	}

	private void openAnalyticsGui() {
		if (analyticsGui != null) {
			analyticsGui.open();
		}
	}

	private Map<String, String> cardValues() {
		Map<String, String> m = new LinkedHashMap<>();
		QuestLabReplayScript s = script;
		m.put("Status", s.automationActive ? s.status : recorder.isRecording()
				? (recorder.isPaused() ? "Recording paused" : "Recording — play the quest") : s.status);
		m.put("Mode", s.automationActive ? s.runMode.label() + (s.isDelegating() ? " (Quest Helper filling a gap)" : "")
				: QuestLabMode.RECORD_ONLY.label());
		m.put("Recording", recorder.isRecording() ? (recorder.isPaused() ? "Paused " : "● ") + recordingClock()
				+ " • " + recorder.eventCount() + " events" : "Off");
		m.put("Session", recorder.isRecording() ? recorder.sessionName() : lastAnalysisDir.isEmpty() ? "-" : lastAnalysisDir);
		m.put("Quest", questLabel());
		m.put("Stage", stageLabel() + (recorder.startStage() >= 0 ? "  (session started at " + recorder.startStage() + ")" : ""));
		String qh = recorder.qhStepText();
		m.put("Quest Helper", qh.isEmpty() ? "(no quest selected)" : qh.length() > 70 ? qh.substring(0, 67) + "…" : qh);
		m.put("Last event", recorder.lastSummary());
		m.put("Run", s.automationActive ? s.actionsDone + " done • " + s.actionsSkipped + " skipped • "
				+ s.stagesAdvanced + " stages • " + s.guidedSteps + " guided • " + s.questHelperHandoffs + " QH hand-offs" : s.lastFinish.isEmpty() ? "-" : s.lastFinish);
		m.put("Recorded stages", s.stagesCovered == 0 ? "-" : s.stagesCovered + " from " + s.plansLoaded + " recordings");
		m.put("Runtime", ScriptAnalyticsWindow.formatRuntime(Math.max(0, Duration.between(enabledAt, Instant.now()).getSeconds())));
		m.put("Last analysis", lastAnalysis);
		return m;
	}

	private void buildTimelineTab(JPanel panel, ScriptAnalyticsWindow window) {
		timelineModel = window.addTable(panel, TIMELINE_COLUMNS, BorderLayout.CENTER);
		timelineSeq = 0;
		JLabel hint = new JLabel("Newest at the bottom. Everything here is also in timeline.jsonl in the session folder.");
		hint.setForeground(ScriptAnalyticsWindow.MUTED);
		hint.setBorder(BorderFactory.createEmptyBorder(6, 4, 6, 4));
		panel.add(hint, BorderLayout.SOUTH);
	}

	private void refreshTimeline() {
		DefaultTableModel model = timelineModel;
		if (model == null || recorder == null) {
			return;
		}
		if (recorder.eventCount() < timelineSeq) {
			// A new session restarted the sequence.
			timelineSeq = 0;
			model.setRowCount(0);
		}
		List<Map<String, Object>> events = recorder.recent(timelineSeq, 200);
		if (events.isEmpty()) {
			return;
		}
		SimpleDateFormat time = new SimpleDateFormat("HH:mm:ss", Locale.ROOT);
		for (Map<String, Object> e : events) {
			long seq = ((Number) e.get("seq")).longValue();
			timelineSeq = Math.max(timelineSeq, seq);
			if ("hb".equals(e.get("type"))) {
				continue;
			}
			Object t = e.get("t");
			Object p = e.get("p");
			model.addRow(new Object[]{
					seq,
					t instanceof Number ? time.format(new Date(((Number) t).longValue())) : "",
					e.get("type"),
					QuestLabRecorder.summarize(e),
					p instanceof int[] ? QuestLabAnalyzer.tileText((int[]) p) : ""});
		}
		while (model.getRowCount() > TIMELINE_ROWS) {
			model.removeRow(0);
		}
	}

	private void buildNotesTab(JPanel panel, ScriptAnalyticsWindow window) {
		JPanel box = new JPanel(new BorderLayout(0, 10));
		box.setOpaque(false);
		box.setBorder(BorderFactory.createEmptyBorder(12, 12, 12, 12));
		JLabel help = new JLabel("<html><body style='width:640px'>Type a note and pick a marker. Notes land in the timeline "
				+ "and in the plan report, next to the step they belong to. <b>Mistake</b> drops the last click from the plan. "
				+ "Hotkeys while playing: Shift+F9 important, Shift+F8 mistake, Shift+F7 checkpoint, Shift+F10 pause.</body></html>");
		help.setForeground(ScriptAnalyticsWindow.TEXT);
		box.add(help, BorderLayout.NORTH);
		noteField = new JTextField();
		noteField.setBackground(ScriptAnalyticsWindow.BG);
		noteField.setForeground(ScriptAnalyticsWindow.TEXT);
		noteField.setCaretColor(ScriptAnalyticsWindow.TEXT);
		noteField.setBorder(BorderFactory.createCompoundBorder(
				BorderFactory.createLineBorder(ScriptAnalyticsWindow.BORDER),
				BorderFactory.createEmptyBorder(6, 8, 6, 8)));
		box.add(noteField, BorderLayout.CENTER);
		JPanel buttons = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 0));
		buttons.setOpaque(false);
		buttons.add(noteButton("Add note", "NOTE"));
		buttons.add(noteButton("Important", "IMPORTANT"));
		buttons.add(noteButton("Mistake (drop last click)", "MISTAKE"));
		buttons.add(noteButton("Checkpoint", "CHECKPOINT"));
		box.add(buttons, BorderLayout.SOUTH);
		panel.add(box, BorderLayout.NORTH);
	}

	private JButton noteButton(String label, String kind) {
		JButton b = ScriptAnalyticsWindow.darkButton(label);
		b.addActionListener(e -> {
			script.actionLog().info("Notes: " + label + " clicked");
			marker(kind);
		});
		return b;
	}

	private String questHtml() {
		StringBuilder sb = new StringBuilder();
		QuestHelperQuest q = recorder.targetQuest();
		sb.append("<h2 style='color:#CC5500;margin:0'>").append(esc(questLabel())).append("</h2>");
		if (q != null) {
			sb.append("<p>Progress ").append(QuestVarIndex.varType(q)).append(' ').append(QuestVarIndex.varId(q))
					.append(" = <b>").append(stageLabel()).append("</b></p>");
		} else {
			sb.append("<p>No quest yet. Set <i>Quest</i> in the settings, select it in Quest Helper, or start the quest: "
					+ "the first quest whose progress changes is picked.</p>");
		}
		String qh = recorder.qhStepText();
		sb.append("<h3>Quest Helper</h3><p>").append(qh.isEmpty() ? "No quest selected in Quest Helper."
				: esc(recorder.qhQuestName()) + ": " + esc(qh) + " <span style='color:#aaaaaa'>(" + esc(recorder.qhStepClass()) + ")</span>")
				.append("</p>");
		WorldPoint t = recorder.qhStepTile();
		if (t != null) {
			sb.append("<p>Step tile ").append(t.getX()).append(',').append(t.getY()).append(',').append(t.getPlane())
					.append(" — Steering → <i>Walk to Quest Helper step</i> web-walks there.</p>");
		}
		List<String> options = recorder.lastOptions();
		if (!options.isEmpty()) {
			sb.append("<h3>Dialogue options on screen</h3><ol>");
			for (String o : options) {
				sb.append("<li>").append(esc(o)).append("</li>");
			}
			sb.append("</ol>");
		}
		List<Integer> known = script.knownStages();
		if (!known.isEmpty()) {
			sb.append("<h3>Recorded stages</h3><p>").append(known).append("</p>");
		}
		List<String> missing = script.missingItems;
		if (!missing.isEmpty()) {
			sb.append("<h3 style='color:#dc5a5a'>Missing items</h3><p>").append(esc(String.join(", ", missing))).append("</p>");
		}
		List<String> history = recorder.stageHistory();
		sb.append("<h3>Progress changes this session</h3>");
		if (history.isEmpty()) {
			sb.append("<p style='color:#aaaaaa'>None yet.</p>");
		} else {
			sb.append("<p>");
			int from = Math.max(0, history.size() - 30);
			for (int i = history.size() - 1; i >= from; i--) {
				sb.append(esc(history.get(i))).append("<br>");
			}
			sb.append("</p>");
		}
		return sb.toString();
	}

	private String plansHtml() {
		if (System.currentTimeMillis() - sessionRowsAt > 10_000L) {
			sessionRows = readSessionRows();
			sessionRowsAt = System.currentTimeMillis();
		}
		StringBuilder sb = new StringBuilder();
		sb.append("<p><b>Last analysis:</b> ").append(esc(lastAnalysis)).append("</p>");
		sb.append("<p style='color:#aaaaaa'>Each session folder holds timeline.jsonl (raw), quest-plan.json (what Replay uses), "
				+ "report.md (readable steps, stage map, items) and a draft StandaloneQuest .java for Bens F2P Quester. "
				+ "Replay merges every analysed session of the quest, your own recordings first.</p>");
		sb.append("<table cellpadding='3'><tr><th align='left'>Session</th><th align='left'>Plan</th></tr>");
		for (String[] row : sessionRows) {
			sb.append("<tr><td>").append(esc(row[0])).append("</td><td>").append(esc(row[1])).append("</td></tr>");
		}
		sb.append("</table>");
		return sb.toString();
	}

	private List<String[]> readSessionRows() {
		List<String[]> rows = new ArrayList<>();
		int n = 0;
		for (Path dir : QuestLabPaths.listSessions()) {
			if (n++ >= 25) {
				break;
			}
			Path plan = dir.resolve(QuestLabPaths.PLAN);
			String text;
			if (Files.exists(plan)) {
				try {
					text = QuestLabAnalyzer.summary(analyzer.readPlan(plan));
				} catch (Exception e) {
					text = "unreadable plan: " + e.getMessage();
				}
			} else if (dir.equals(recorder.sessionDir())) {
				text = "recording now";
			} else {
				text = "not analysed (Steering → Analyse newest session)";
			}
			rows.add(new String[]{dir.getFileName().toString(), text});
		}
		return rows;
	}

	private String integrationsHtml() {
		Map<String, Object> st = integrations.status();
		StringBuilder sb = new StringBuilder();
		sb.append("<h3>Quest Helper (built into the client)</h3><p>");
		sb.append(yes(st.get("questHelperActive"))).append(" active • selected: ")
				.append(esc(String.valueOf(st.get("questHelperSelected")).isEmpty() ? "none" : String.valueOf(st.get("questHelperSelected"))))
				.append(" • autopilot switch: ").append(yes(st.get("questHelperAutopilot"))).append("</p>");
		sb.append("<p style='color:#aaaaaa'>Quest Lab keeps Quest Helper autopilot off during its supervised runs; "
				+ "it does not enable autopilot or restore it automatically.</p>");
		sb.append("<h3>Web walker</h3><p>Replay uses Rs2Walker for explicit targets. Unreachable floors require manual handling; "
				+ "Quest Lab does not guess which stairs or ladder to climb.</p>");
		sb.append("<h3>DRO's Recorder</h3><p>");
		if (Boolean.TRUE.equals(st.get("droInstalled"))) {
			sb.append("Installed • ").append(Boolean.TRUE.equals(st.get("droActive")) ? "enabled" : "disabled")
					.append(" • ").append(Boolean.TRUE.equals(st.get("droRecording")) ? "recording" : "not recording");
			if (Boolean.TRUE.equals(st.get("droAutoArena"))) {
				sb.append(" • <span style='color:#dc5a5a'>Automatic arena mode is on: it will not record quests</span>");
			}
			sb.append("<br>Linked: ").append(config.linkDroRecorder() ? "yes, starts/stops with Quest Lab sessions" : "no");
			String ds = String.valueOf(st.get("droSession"));
			if (!ds.isEmpty()) {
				sb.append("<br>Last DRO session: ").append(esc(ds));
			}
		} else {
			sb.append("Not installed.");
		}
		sb.append("</p><h3>Agent Server (built into the client)</h3><p>");
		if (Boolean.TRUE.equals(st.get("agentServerInstalled"))) {
			sb.append(Boolean.TRUE.equals(st.get("agentServerActive")) ? "Running" : "Off")
					.append(" on 127.0.0.1:").append(st.get("agentServerPort"))
					.append(". Live game control/inspection for AI agents (microbot-cli).");
		} else {
			sb.append("Not in this client.");
		}
		sb.append("</p><h3>Quest Lab Agent Bridge</h3><p>");
		if (bridge != null && bridge.isRunning()) {
			sb.append("Listening on <b>http://127.0.0.1:").append(bridge.port()).append("/questlab</b><br>")
					.append("Header X-Agent-Token from ").append(esc(bridge.tokenSource())).append("<br>")
					.append("Runs from the bridge: ").append(config.allowBridgeAutomation() ? "allowed" : "off (recording control only)")
					.append("<br>GET /questlab/help lists every endpoint.");
		} else {
			sb.append(config.agentBridge() ? "Not running (port in use? see Console)" : "Off in settings.");
		}
		sb.append("</p>");
		return sb.toString();
	}

	// ── Agent API / MCP ─────────────────────────────────────────────────────

	private String agentApiHtml() {
		StringBuilder sb = new StringBuilder();
		boolean up = bridge != null && bridge.isRunning();
		int port = up ? bridge.port() : config.agentBridgePort();
		sb.append("<h2 style='color:#CC5500;margin:0'>Agent API &amp; MCP</h2>");
		sb.append("<p>").append(up ? "Running" : "<span style='color:#dc5a5a'>Not running</span> (settings → Agent Bridge)")
				.append(" on 127.0.0.1:").append(port).append(" • token: ").append(esc(up ? bridge.tokenSource() : "-"))
				.append(" • in-game actions: ").append(config.allowBridgeAutomation()
						? "<b>allowed</b>" : "off (setting <i>Bridge/MCP may act in game</i>)").append("</p>");
		sb.append("<h3>MCP (Model Context Protocol)</h3><p>Endpoint <b>http://127.0.0.1:").append(port).append("/mcp</b> — ")
				.append(mcp == null ? 0 : mcp.toolCount()).append(" tools (observe, game state, NPCs/objects, Quest Helper, "
						+ "web walker, actions as jobs, recording, runs, OSRS Wiki), plus resources and prompts.</p>");
		sb.append("<p><b>OpenCode / OpenChamber</b> (opencode.json):<br><code>")
				.append(esc("\"mcp\": { \"bens-quest-lab\": { \"type\": \"remote\", \"url\": \"http://127.0.0.1:" + port
						+ "/mcp\", \"headers\": { \"X-Agent-Token\": \"{file:~/.runelite/" + tokenFileHint() + "}\" } } }"))
				.append("</code></p>");
		sb.append("<p><b>Claude Code</b>:<br><code>")
				.append(esc("claude mcp add --transport http bens-quest-lab http://127.0.0.1:" + port
						+ "/mcp --header \"X-Agent-Token: <contents of ~/.runelite/" + tokenFileHint() + ">\""))
				.append("</code></p>");
		sb.append("<p style='color:#aaaaaa'>Both snippets are also in .runelite/bens-quest-lab/mcp-clients.md. "
				+ "Keep the token private: it controls the game client.</p>");
		sb.append("<h3>ChatGPT private MCP tunnel</h3><p>")
				.append(config.chatGptMcp() ? "Enabled" : "Off (enable in the cog → Connections)")
				.append(" · http://127.0.0.1:").append(port).append("/chatgpt/mcp · ")
				.append(config.chatGptMayAct() && config.allowBridgeAutomation() ? "actions exposed" : "read-only")
				.append("</p><p style='color:#aaaaaa'>Use OpenAI's Secure MCP Tunnel, not a public tunnel. "
						+ "No Agent Bridge token is sent to ChatGPT. See .runelite/bens-quest-lab/mcp-clients.md.</p>");
		sb.append("<h3>HTTP</h3><p>GET http://127.0.0.1:").append(port).append("/questlab/help lists every route "
				+ "(observe, events long-poll, game/*, qh/*, walk/*, act/*, jobs, recording, runs, wiki).</p>");
		sb.append("<h3>Recent agent jobs</h3><p>");
		List<Map<String, Object>> jobs = script.jobList(12);
		if (jobs.isEmpty()) {
			sb.append("<span style='color:#aaaaaa'>None yet.</span>");
		}
		for (int i = jobs.size() - 1; i >= 0; i--) {
			Map<String, Object> j = jobs.get(i);
			sb.append(esc(String.valueOf(j.get("id")))).append(" <b>").append(esc(String.valueOf(j.get("status")))).append("</b> ")
					.append(esc(String.valueOf(j.get("label")))).append(" <span style='color:#aaaaaa'>")
					.append(esc(String.valueOf(j.get("result")))).append("</span><br>");
		}
		sb.append("</p>");
		return sb.toString();
	}

	private String tokenFileHint() {
		return Files.isRegularFile(QuestLabPaths.agentServerTokenFile()) ? ".agent-token" : "bens-quest-lab/.bridge-token";
	}

	/** Writes copy-paste MCP client configs (never the token itself). */
	private void writeMcpClientNotes() {
		try {
			int port = config.agentBridgePort();
			String tf = tokenFileHint();
			String md = "# Bens Quest Lab MCP\n\nEndpoint: `http://127.0.0.1:" + port + "/mcp` (Streamable HTTP, JSON responses). "
					+ "Auth header `X-Agent-Token` (or `Authorization: Bearer`) = contents of `~/.runelite/" + tf + "`.\n\n"
					+ "## OpenCode / OpenChamber (`opencode.json`)\n\n```json\n{\n  \"mcp\": {\n    \"bens-quest-lab\": {\n"
					+ "      \"type\": \"remote\",\n      \"url\": \"http://127.0.0.1:" + port + "/mcp\",\n"
					+ "      \"headers\": { \"X-Agent-Token\": \"{file:~/.runelite/" + tf + "}\" }\n    }\n  }\n}\n```\n\n"
					+ "## Claude Code\n\n```\nclaude mcp add --transport http bens-quest-lab http://127.0.0.1:" + port
					+ "/mcp --header \"X-Agent-Token: <token>\"\n```\n\n"
					+ "In-game actions need the Quest Lab setting *Bridge/MCP may act in game*. Reads, wiki and recording control always work.\n\n"
					+ "## ChatGPT private plugin (opt-in)\n\nEnable *ChatGPT private MCP connector* in the Quest Lab cog → Connections. "
					+ "Use OpenAI's Secure MCP Tunnel with local HTTP server URL `http://127.0.0.1:" + port
					+ "/chatgpt/mcp`. Select the tunnel in ChatGPT Plugins → Add custom MCP server → Tunnel; choose No authentication "
					+ "because the endpoint keeps the Agent Bridge token local. The connector is read-only unless both "
					+ "*ChatGPT may request actions* and *Bridge/MCP may act in game* are enabled. "
					+ "Other local processes can read game data while the endpoint is enabled. "
					+ "Never expose this local port publicly. Never paste your Platform API key or Agent Bridge token into ChatGPT.\n";
			Files.createDirectories(QuestLabPaths.root());
			Files.writeString(QuestLabPaths.root().resolve("mcp-clients.md"), md, StandardCharsets.UTF_8);
		} catch (Exception ignored) {
		}
	}

	// ── OSRS Wiki ───────────────────────────────────────────────────────────

	private String currentQuestName() {
		QuestHelperQuest q = script.automationActive && script.quest() != null ? script.quest() : recorder.targetQuest();
		if (q == null) {
			q = QuestVarIndex.find(config.questName());
		}
		if (q == null) {
			q = QuestVarIndex.find(recorder.qhQuestName());
		}
		return q == null ? "" : q.getName();
	}

	/** Wiki info for the current quest; starts a background fetch when allowed and needed. */
	QuestWikiInfo currentWiki() {
		String quest = currentQuestName();
		if (quest.isEmpty() || wiki == null) {
			return null;
		}
		return config.wikiAutoFetch() ? wiki.getOrFetch(quest) : wiki.cached(quest);
	}

	/** Quick-guide step matching Quest Helper's current step, for the overlay (computed on game ticks, not per frame). */
	String guideLine() {
		return guideLine;
	}

	private void updateGuideLine() {
		QuestWikiInfo info = wiki == null ? null : wiki.cached(currentQuestName());
		int i = QuestWikiStore.matchGuideStep(info, recorder.qhStepText());
		guideLine = i < 0 ? "" : info.guide.get(i).text;
	}

	private void fetchWikiForQuest() {
		String quest = currentQuestName();
		if (quest.isEmpty()) {
			script.actionLog().warn("Wiki: no quest selected (set Quest, or select it in Quest Helper)");
			return;
		}
		wikiHtmlKey = "";
		transcriptHtmlKey = "";
		wiki.fetchAsync(quest, info -> {
			wikiHtmlKey = "";
			transcriptHtmlKey = "";
		});
		script.actionLog().info("Wiki: fetching " + quest);
	}

	private void downloadAllWiki() {
		if (wiki == null) {
			return;
		}
		script.actionLog().info("Wiki: downloading every quest page, quick guide and transcript in the background");
		wiki.downloadAllAsync(false, result -> {
			wikiHtmlKey = "";
			transcriptHtmlKey = "";
		});
	}

	private void openWikiGuide() {
		String quest = currentQuestName();
		if (quest.isEmpty()) {
			script.actionLog().warn("Wiki: no quest selected");
			return;
		}
		QuestWikiInfo info = wiki.cached(quest);
		String url = info != null && info.hasQuickGuide ? QuestWikiInfo.url(info.quickGuidePage)
				: QuestWikiInfo.url(QuestWikiStore.wikiTitle(quest) + "/Quick guide");
		net.runelite.client.util.LinkBrowser.browse(url);
	}

	private String wikiHtml() {
		String quest = currentQuestName();
		QuestWikiInfo info = quest.isEmpty() ? null : currentWiki();
		int match = QuestWikiStore.matchGuideStep(info, recorder.qhStepText());
		String key = quest + "|" + (info == null ? 0 : info.fetchedAt) + "|" + match + "|" + wiki.isBulkRunning()
				+ "|" + wiki.bulkProgress();
		if (key.equals(wikiHtmlKey)) {
			return wikiHtml;
		}
		StringBuilder sb = new StringBuilder();
		sb.append("<p style='color:#aaaaaa'>Cached quests: ").append(wiki.cachedCount())
				.append(wiki.isBulkRunning() ? " • downloading all: " + esc(wiki.bulkProgress()) : "")
				.append(" • Steering → <i>Download all quest wiki pages</i> caches everything.</p>");
		if (quest.isEmpty()) {
			sb.append("<p>No quest selected. Set <i>Quest</i> in the settings or select one in Quest Helper.</p>");
		} else if (info == null) {
			sb.append("<h2 style='color:#CC5500;margin:0'>").append(esc(quest)).append("</h2><p>")
					.append(wiki.isMissing(quest) ? "The wiki has no page under this name."
							: config.wikiAutoFetch() ? "Fetching from the OSRS Wiki…" : "Not cached. Steering → <i>Fetch wiki for this quest</i>.")
					.append("</p>");
		} else {
			sb.append("<h2 style='color:#CC5500;margin:0'>").append(esc(info.quest)).append("</h2>");
			sb.append("<p>").append(esc(info.difficulty)).append(info.length.isEmpty() ? "" : " • " + esc(info.length))
					.append("</p>");
			if (!info.start.isEmpty()) {
				sb.append("<p><b>Start:</b> ").append(esc(info.start));
				if (info.startTile != null) {
					sb.append(" <span style='color:#aaaaaa'>(").append(QuestLabAnalyzer.tileText(info.startTile))
							.append(" — Steering → Walk to quest start)</span>");
				}
				sb.append("</p>");
			}
			list(sb, "Requirements", info.requirements);
			list(sb, "Items", info.items);
			list(sb, "Recommended", info.recommended);
			list(sb, "Enemies to defeat", info.kills);
			if (!info.guide.isEmpty()) {
				sb.append("<h3>Quick guide</h3>");
				String section = null;
				int n = 0;
				for (int i = 0; i < info.guide.size(); i++) {
					QuestWikiInfo.GuideStep s = info.guide.get(i);
					if (!s.section.equals(section)) {
						section = s.section;
						if (!section.isEmpty()) {
							sb.append("<p style='color:#CC5500'><b>").append(esc(section)).append("</b></p>");
						}
					}
					boolean current = i == match;
					sb.append("<p style='margin-left:").append(8 + (s.depth - 1) * 16).append("px")
							.append(current ? ";color:#ffb060" : s.depth > 1 ? ";color:#aaaaaa" : "").append("'>")
							.append(current ? "▶ " : s.depth == 1 ? (++n) + ". " : "– ")
							.append(esc(s.text)).append("</p>");
				}
				sb.append("<p style='color:#aaaaaa'>▶ = the guide step that matches Quest Helper's current step.</p>");
			}
			if (!info.strategies.isEmpty()) {
				sb.append("<h3>Strategy</h3>");
				for (QuestWikiInfo.Section s : info.strategies) {
					sb.append("<p><b>").append(esc(s.heading)).append("</b><br>")
							.append(esc(s.text).replace("\n", "<br>")).append("</p>");
				}
			}
			if (!info.walkthrough.isEmpty()) {
				sb.append("<h3>Walkthrough sections</h3><p>");
				for (QuestWikiInfo.Section s : info.walkthrough) {
					sb.append(s.level > 3 ? "&nbsp;&nbsp;– " : "• ").append(esc(s.heading)).append("<br>");
				}
				sb.append("</p>");
			}
			sb.append("<p style='color:#aaaaaa'>").append(esc(info.url())).append("<br>").append(esc(QuestWikiInfo.SOURCE))
					.append(" • cached ").append(new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.ROOT).format(new Date(info.fetchedAt)))
					.append("</p>");
		}
		wikiHtml = sb.toString();
		wikiHtmlKey = key;
		return wikiHtml;
	}

	private String transcriptHtml() {
		String quest = currentQuestName();
		QuestWikiInfo info = quest.isEmpty() ? null : currentWiki();
		List<String> shown = recorder.lastOptions();
		String key = quest + "|" + (info == null ? 0 : info.fetchedAt) + "|" + shown;
		if (key.equals(transcriptHtmlKey)) {
			return transcriptHtml;
		}
		StringBuilder sb = new StringBuilder();
		if (info == null || !info.hasTranscript) {
			sb.append("<p>").append(info == null ? "No wiki data for this quest yet (see the Wiki tab)." : "The wiki has no transcript for "
					+ esc(info.quest) + ".").append("</p>");
		} else {
			sb.append("<h2 style='color:#CC5500;margin:0'>").append(esc(info.transcriptPage)).append("</h2>");
			sb.append("<p>").append(info.transcriptOptions.size()).append(" dialogue options • ").append(info.transcript.size())
					.append(" lines • NPCs: ").append(esc(String.join(", ", info.speakers))).append("</p>");
			if (!info.questStartOptions.isEmpty()) {
				sb.append("<p><b>Accept quest with:</b> ").append(esc(String.join(" / ", info.questStartOptions))).append("</p>");
			}
			java.util.Set<String> onScreen = new java.util.HashSet<>();
			for (String o : shown) {
				onScreen.add(QuestVarIndex.norm(o));
			}
			if (!onScreen.isEmpty()) {
				sb.append("<p style='color:#ffb060'>Options on screen now are highlighted below.</p>");
			}
			int shownLines = 0;
			for (QuestWikiInfo.TLine l : info.transcript) {
				if (++shownLines > 700) {
					sb.append("<p style='color:#aaaaaa'>… truncated; full transcript in the wiki cache folder.</p>");
					break;
				}
				String indent = "margin-left:" + Math.max(0, l.depth - 1) * 14 + "px";
				switch (l.kind) {
					case "HEADING":
						sb.append("<p style='color:#CC5500'><b>").append(esc(l.text)).append("</b></p>");
						break;
					case "OPTION": {
						boolean hot = onScreen.contains(QuestVarIndex.norm(l.text));
						sb.append("<p style='").append(indent).append(";color:").append(hot ? "#ffb060" : "#78b4ff").append("'>")
								.append(hot ? "▶ " : "→ ").append(esc(l.text)).append("</p>");
						break;
					}
					case "SELECT":
						sb.append("<p style='").append(indent).append(";color:#aaaaaa'><i>[").append(esc(l.text)).append("]</i></p>");
						break;
					case "CONDITION":
					case "ACTION":
					case "BOX":
						sb.append("<p style='").append(indent).append(";color:#aaaaaa'><i>").append(esc(l.text)).append("</i></p>");
						break;
					default:
						sb.append("<p style='").append(indent).append("'>")
								.append(l.speaker.isEmpty() ? "" : "<b>" + esc(l.speaker) + ":</b> ").append(esc(l.text)).append("</p>");
				}
			}
			sb.append("<p style='color:#aaaaaa'>").append(esc(QuestWikiInfo.url(info.transcriptPage))).append("<br>")
					.append(esc(QuestWikiInfo.SOURCE)).append("</p>");
		}
		transcriptHtml = sb.toString();
		transcriptHtmlKey = key;
		return transcriptHtml;
	}

	private static void list(StringBuilder sb, String title, List<String> lines) {
		if (lines == null || lines.isEmpty()) {
			return;
		}
		sb.append("<p><b>").append(title).append(":</b><br>");
		for (String l : lines) {
			sb.append(esc(l)).append("<br>");
		}
		sb.append("</p>");
	}

	// ── misc ────────────────────────────────────────────────────────────────

	private void requestDisable() {
		try {
			pluginManager.setPluginEnabled(this, false);
			pluginManager.stopPlugin(this);
		} catch (Exception ignored) {
		}
	}

	private void openFolder(Path dir) {
		Thread t = new Thread(() -> {
			try {
				Files.createDirectories(dir);
				Desktop.getDesktop().open(dir.toFile());
			} catch (Exception e) {
				script.actionLog().warn("Could not open " + dir + ": " + e.getMessage());
			}
		}, "BensQuestLab-OpenFolder");
		t.setDaemon(true);
		t.start();
	}

	private SimpleScriptGui.SteerAction steer(String label, Runnable run) {
		return new SimpleScriptGui.SteerAction() {
			@Override
			public String label() {
				return label;
			}

			@Override
			public void run() {
				script.actionLog().info("Steer: " + label + " clicked");
				try {
					run.run();
				} catch (RuntimeException e) {
					script.actionLog().error("Steer " + label + " failed: " + e.getMessage());
				}
			}
		};
	}

	private static String yes(Object o) {
		return Boolean.TRUE.equals(o) ? "yes" : "no";
	}

	private static String esc(String s) {
		return ScriptAnalyticsWindow.escapeHtml(s == null ? "" : s);
	}

	// ── Agent Bridge controller ─────────────────────────────────────────────

	private final class BridgeController implements QuestLabAgentBridge.Controller {
		@Override
		public Map<String, Object> status() {
			Map<String, Object> m = new LinkedHashMap<>();
			m.put("plugin", version);
			m.put("recording", recorder.isRecording());
			m.put("recordingPaused", recorder.isPaused());
			m.put("session", recorder.sessionName());
			Path dir = recorder.sessionDir();
			m.put("sessionDir", dir == null ? "" : dir.toString());
			m.put("events", recorder.eventCount());
			QuestHelperQuest q = recorder.targetQuest();
			m.put("quest", q == null ? "" : q.getName());
			m.put("questEnum", q == null ? "" : q.name());
			m.put("var", QuestVarIndex.varType(q) + " " + QuestVarIndex.varId(q));
			m.put("stage", recorder.targetStage());
			m.put("startStage", recorder.startStage());
			List<String> history = recorder.stageHistory();
			m.put("stageHistory", history.subList(Math.max(0, history.size() - 20), history.size()));
			Map<String, Object> qh = new LinkedHashMap<>();
			qh.put("quest", recorder.qhQuestName());
			qh.put("step", recorder.qhStepText());
			qh.put("stepClass", recorder.qhStepClass());
			WorldPoint t = recorder.qhStepTile();
			qh.put("tile", t == null ? null : new int[]{t.getX(), t.getY(), t.getPlane()});
			m.put("questHelper", qh);
			m.put("dialogueOptions", recorder.lastOptions());
			m.put("position", recorder.position());
			QuestLabReplayScript s = script;
			Map<String, Object> run = new LinkedHashMap<>();
			run.put("active", s.automationActive);
			run.put("mode", s.automationActive ? s.runMode.name() : "");
			run.put("paused", s.userPaused);
			run.put("pauseReason", s.pauseReason);
			run.put("status", s.status);
			run.put("target", s.targetLabel);
			WorldPoint tt = s.targetTile;
			run.put("targetTile", tt == null ? null : new int[]{tt.getX(), tt.getY(), tt.getPlane()});
			run.put("questHelperDriving", s.isDelegating());
			run.put("actionsDone", s.actionsDone);
			run.put("actionsSkipped", s.actionsSkipped);
			run.put("stagesAdvanced", s.stagesAdvanced);
			run.put("questHelperHandoffs", s.questHelperHandoffs);
			run.put("guidedSteps", s.guidedSteps);
			QhStepReader.Guided g = s.lastGuided;
			run.put("guidedStep", g == null ? "" : g.text);
			run.put("recordedStages", s.knownStages());
			run.put("missingItems", s.missingItems);
			run.put("lastFinish", s.lastFinish);
			m.put("run", run);
			m.put("integrations", integrations.status());
			Map<String, Object> w = new LinkedHashMap<>();
			QuestWikiInfo info = wiki.cached(currentQuestName());
			w.put("cachedQuests", wiki.cachedCount());
			w.put("downloadingAll", wiki.isBulkRunning());
			w.put("currentQuestCached", info != null);
			w.put("guideStep", guideLine);
			w.put("answersFromWikiThisRun", s.wikiAnswers);
			m.put("wiki", w);
			m.put("lastAnalysis", lastAnalysis);
			return m;
		}

		@Override
		public List<Map<String, Object>> events(long since, int limit) {
			return recorder.recent(since, limit);
		}

		@Override
		public List<Map<String, Object>> sessions() {
			List<Map<String, Object>> out = new ArrayList<>();
			int n = 0;
			for (Path dir : QuestLabPaths.listSessions()) {
				if (n++ >= 50) {
					break;
				}
				Map<String, Object> m = new LinkedHashMap<>();
				m.put("session", dir.getFileName().toString());
				m.put("path", dir.toString());
				m.put("recording", dir.equals(recorder.sessionDir()));
				Path plan = dir.resolve(QuestLabPaths.PLAN);
				m.put("analysed", Files.exists(plan));
				if (Files.exists(plan)) {
					try {
						m.put("summary", QuestLabAnalyzer.summary(analyzer.readPlan(plan)));
					} catch (Exception e) {
						m.put("summary", "unreadable: " + e.getMessage());
					}
				}
				out.add(m);
			}
			return out;
		}

		@Override
		public String sessionFile(String session, String file) {
			Path dir = null;
			if (session == null || session.isBlank()) {
				for (Path p : QuestLabPaths.listSessions()) {
					if (Files.exists(p.resolve(file))) {
						dir = p;
						break;
					}
				}
			} else if (session.matches("[A-Za-z0-9._-]+") && !session.contains("..")) {
				dir = QuestLabPaths.sessions().resolve(session);
			}
			if (dir == null || !Files.isRegularFile(dir.resolve(file))) {
				return null;
			}
			try {
				byte[] data = Files.readAllBytes(dir.resolve(file));
				if (data.length > 4 * 1024 * 1024) {
					return "file too large: " + data.length + " bytes";
				}
				return new String(data, StandardCharsets.UTF_8);
			} catch (Exception e) {
				return null;
			}
		}

		@Override
		public String marker(String kind, String note) {
			String k = kind.toUpperCase(Locale.ROOT);
			if (!MARKER_KINDS.contains(k)) {
				return "ERROR: kind must be one of " + MARKER_KINDS;
			}
			if (!recorder.isRecording()) {
				return "ERROR: not recording";
			}
			recorder.marker(k, note);
			return "marked " + k;
		}

		@Override
		public String startRecording(String quest) {
			if (recorder.isRecording()) {
				return "already recording " + recorder.sessionName();
			}
			BensQuestLabPlugin.this.startRecording(quest, "agent bridge");
			return "recording starting";
		}

		@Override
		public String stopRecording() {
			Path dir = BensQuestLabPlugin.this.stopRecording("agent bridge", config.analyzeOnStop());
			return dir == null ? "ERROR: not recording" : "stopped " + dir.getFileName() + (config.analyzeOnStop() ? ", analysing" : "");
		}

		@Override
		public String analyze(String session) {
			Path dir = null;
			if (session == null || session.isBlank()) {
				Path current = recorder.sessionDir();
				for (Path p : QuestLabPaths.listSessions()) {
					if (!p.equals(current) && Files.exists(p.resolve(QuestLabPaths.TIMELINE))) {
						dir = p;
						break;
					}
				}
			} else if (session.matches("[A-Za-z0-9._-]+") && !session.contains("..")) {
				dir = QuestLabPaths.sessions().resolve(session);
			}
			if (dir == null || !Files.exists(dir.resolve(QuestLabPaths.TIMELINE))) {
				return "ERROR: no such session";
			}
			analyzeAsync(dir);
			return "analysing " + dir.getFileName();
		}

		@Override
		public String startRun(String mode) {
			if (script.managedQuestActive()) return "ERROR: quest_run owns the input driver; use quest_stop first";
			if (script.isEmergencyStopLatched()) {
				return "ERROR: emergency stop is latched; restart Quest Lab before remote start";
			}
			if (!config.allowBridgeAutomation()) {
				return "ERROR: 'Bridge may start runs' is off in the Quest Lab settings";
			}
			String identityError = identity == null ? null : identity.check();
			if (identityError != null) {
				return "ERROR: " + identityError;
			}
			QuestLabMode m;
			try {
				m = QuestLabMode.valueOf(mode.toUpperCase(Locale.ROOT));
			} catch (IllegalArgumentException e) {
				return "ERROR: mode must be REPLAY, QH_GUIDED, SMART or QUEST_HELPER";
			}
			if (!m.isAutomated()) {
				return "ERROR: mode must be REPLAY, QH_GUIDED, SMART or QUEST_HELPER";
			}
			script.actionLog().info("Agent Bridge: start " + m.label());
			script.requestStart(m, true);
			return "starting " + m.name();
		}

		@Override
		public String stopRun() {
			if (script.managedQuestActive()) {
				script.stopQuestRun(null);
				return "stopped persistent quest run";
			}
			if (!script.automationActive) {
				return "ERROR: no run active";
			}
			script.stopAutomation("stopped via Agent Bridge");
			return "stopped";
		}

		@Override
		public String pauseRun() {
			if (!script.automationActive) {
				return "ERROR: no run active";
			}
			script.pause("paused via Agent Bridge");
			return "paused";
		}

		@Override
		public String resumeRun() {
			if (script.managedQuestActive()) return "ERROR: use quest_status and quest_stop; persistent quest blockers cannot be bypassed with run_resume";
			if (!config.allowBridgeAutomation()) {
				return "ERROR: Bridge/MCP action permission is off";
			}
			String identityError = identity == null ? null : identity.check();
			if (identityError != null) {
				return "ERROR: " + identityError;
			}
			if (!script.automationActive) {
				return "ERROR: no run active";
			}
			script.resume();
			return "resumed";
		}

		@Override
		public Map<String, Object> wiki(String quest, boolean transcript) {
			String name = quest == null || quest.isBlank() ? currentQuestName() : quest;
			QuestHelperQuest q = QuestVarIndex.find(name);
			if (q != null) {
				name = q.getName();
			}
			Map<String, Object> m = new LinkedHashMap<>();
			m.put("quest", name);
			QuestWikiInfo info = name.isEmpty() ? null : wiki.cached(name);
			m.put("cached", info != null);
			if (info == null) {
				m.put("hint", "POST /questlab/wiki/fetch {\"quest\":\"" + name + "\"} then ask again");
				return m;
			}
			m.put("source", QuestWikiInfo.SOURCE);
			m.put("url", info.url());
			m.put("start", info.start);
			m.put("startTile", info.startTile);
			m.put("difficulty", info.difficulty);
			m.put("length", info.length);
			m.put("requirements", info.requirements);
			m.put("items", info.items);
			m.put("recommended", info.recommended);
			m.put("kills", info.kills);
			m.put("guide", info.guide);
			m.put("chatOptions", info.chatOptions);
			m.put("questStartOptions", info.questStartOptions);
			m.put("strategies", info.strategies);
			m.put("walkthroughSections", info.walkthrough);
			m.put("transcriptPage", info.transcriptPage);
			m.put("transcriptOptions", info.transcriptOptions);
			m.put("speakers", info.speakers);
			int match = QuestWikiStore.matchGuideStep(info, recorder.qhStepText());
			m.put("currentGuideStep", match < 0 ? null : info.guide.get(match));
			if (transcript) {
				m.put("transcript", info.transcript);
			}
			m.put("fetchedAt", info.fetchedAt);
			return m;
		}

		@Override
		public List<Map<String, Object>> wikiSearch(String text, int limit) {
			return wiki.search(text, limit);
		}

		@Override
		public String wikiFetch(String quest) {
			String name = quest == null || quest.isBlank() ? currentQuestName() : quest;
			QuestHelperQuest q = QuestVarIndex.find(name);
			if (q != null) {
				name = q.getName();
			}
			if (name.isEmpty()) {
				return "ERROR: no quest given or selected";
			}
			final String n = name;
			wiki.fetchAsync(n, info -> wikiHtmlKey = "");
			return "fetching " + n;
		}

		@Override
		public String wikiDownloadAll() {
			if (wiki.isBulkRunning()) {
				return "already running: " + wiki.bulkProgress();
			}
			downloadAllWiki();
			return "downloading every quest in the background";
		}
	}
}
