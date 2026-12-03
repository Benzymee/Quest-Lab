package net.runelite.client.plugins.microbot.local.bensquestlab;

import java.awt.event.InputEvent;
import java.awt.event.KeyEvent;
import net.runelite.client.config.Config;
import net.runelite.client.config.ConfigButton;
import net.runelite.client.config.ConfigGroup;
import net.runelite.client.config.ConfigInformation;
import net.runelite.client.config.ConfigItem;
import net.runelite.client.config.ConfigSection;
import net.runelite.client.config.Keybind;
import net.runelite.client.config.Range;

@ConfigGroup(BensQuestLabConfig.GROUP)
@ConfigInformation(value = "<html>"
		+ "<b>Quest Lab</b> records a quest while you play it, turns the recording into a step-by-step quest plan, "
		+ "then replays that plan using the quest's own progress value so it can resume from any stage.<br><br>"
		+ "<b>Record:</b> leave Mode on <i>Record only</i>, enable the plugin, play the quest, disable it. "
		+ "Shift+F9 marks an important moment, Shift+F8 marks the last click as a mistake (dropped from the plan), "
		+ "Shift+F7 adds a checkpoint, Shift+F10 pauses recording. Disabling the plugin writes the plan, a readable report "
		+ "and a draft Java quest class into the session folder.<br><br>"
		+ "<b>Automation is experimental and supervised:</b> Replay and Smart pause at unknown stages, dialogue choices and "
		+ "interactions without action-specific verification. They do not hand off to Quest Helper autopilot. Quest Lab never "
		+ "enables Quest Helper autopilot; start that separately if you choose. Do not use Quest Lab for unattended questing.<br><br>"
		+ "<b>OSRS Wiki:</b> the quest's wiki page, quick guide (steps, chat options, items, requirements), strategy "
		+ "sections and full dialogue transcript are cached locally and shown in the Wiki tab. Dialogue selection remains manual; "
		+ "the analyser checks recorded dialogue against the transcript. "
		+ "<i>Download all quests</i> caches every quest at once.<br><br>"
		+ "<b>Integrations:</b> DRO's Recorder starts and stops with a Quest Lab recording; Agent Server status is shown and "
		+ "can be switched on from the + window; the local Agent Bridge (127.0.0.1 only, token required) lets an AI read the live "
		+ "timeline and control recording.<br><br>"
		+ "Sessions: <code>.runelite/bens-quest-lab/sessions</code>. Open the + in the game-screen corner for the Overview, "
		+ "Timeline, Quest, Plan, Integrations, Notes, Antiban, Console, Steering and Ban History tabs."
		+ "</html>")
public interface BensQuestLabConfig extends Config {
	String GROUP = "bensquestlab";
	String OPEN_FOLDER_KEY = "openSessionsFolder";
	String DOWNLOAD_WIKI_KEY = "downloadAllWiki";

	@ConfigSection(name = "Mode", description = "What happens when the plugin is enabled", position = 0)
	String modeSection = "mode";

	@ConfigSection(name = "Recording", description = "What the quest recorder captures", position = 1)
	String recordSection = "record";

	@ConfigSection(name = "Replay", description = "How recorded plans and Quest Helper are replayed", position = 2)
	String replaySection = "replay";

	@ConfigSection(name = "Integrations", description = "DRO's Recorder, Agent Server and the local Agent Bridge", position = 3)
	String integrationSection = "integrations";

	@ConfigSection(name = "OSRS Wiki", description = "Quest pages, quick guides, strategies and transcripts", position = 4)
	String wikiSection = "wiki";

	@ConfigSection(name = "Hotkeys", description = "Markers while recording", position = 5, closedByDefault = true)
	String hotkeySection = "hotkeys";

	@ConfigSection(name = "Playstyle", description = "Learn your preferences from your own manual play", position = 10, closedByDefault = true)
	String playstyleSection = "playstyle";

	// ── Mode ────────────────────────────────────────────────────────────────

	@ConfigItem(keyName = "mode", name = "Mode",
			description = "Record only: you play. Replay/Smart/QH guided: supervised; pauses at unverified actions. "
					+ "Quest Lab does not enable Quest Helper autopilot; start it separately if desired.",
			position = 0, section = modeSection)
	default QuestLabMode mode() {
		return QuestLabMode.RECORD_ONLY;
	}

	@ConfigItem(keyName = "questName", name = "Quest",
			description = "Quest name as Quest Helper lists it (e.g. Cook's Assistant). Blank = the quest selected in Quest "
					+ "Helper, or the quest whose progress changes first while recording.",
			position = 1, section = modeSection)
	default String questName() {
		return "";
	}

	@ConfigItem(keyName = OPEN_FOLDER_KEY, name = "Open sessions folder",
			description = "Opens .runelite/bens-quest-lab/sessions",
			position = 2, section = modeSection)
	default ConfigButton openSessionsFolder() {
		return new ConfigButton();
	}

	// ── Recording ───────────────────────────────────────────────────────────

	@ConfigItem(keyName = "recordOnEnable", name = "Record on enable",
			description = "Start a recording session as soon as the plugin is enabled (and you are logged in)",
			position = 0, section = recordSection)
	default boolean recordOnEnable() {
		return true;
	}

	@ConfigItem(keyName = "recordDuringAutomation", name = "Record automated runs",
			description = "Keep recording while Replay / Quest Helper / Smart run, so automated runs improve the plans too",
			position = 1, section = recordSection)
	default boolean recordDuringAutomation() {
		return true;
	}

	@ConfigItem(keyName = "analyzeOnStop", name = "Analyse when a session ends",
			description = "Write quest-plan.json, report.md and a draft Java quest class when the recording stops",
			position = 2, section = recordSection)
	default boolean analyzeOnStop() {
		return true;
	}

	@ConfigItem(keyName = "recordChat", name = "Record game messages",
			description = "Game/system messages and examine text only. Public, private and clan chat are never recorded.",
			position = 3, section = recordSection)
	default boolean recordChat() {
		return true;
	}

	@ConfigItem(keyName = "recordCombat", name = "Record combat",
			description = "Hits taken/dealt and kills of NPCs you were fighting",
			position = 4, section = recordSection)
	default boolean recordCombat() {
		return true;
	}

	@ConfigItem(keyName = "recordInterfaces", name = "Record interfaces",
			description = "Interfaces opened and closed (puzzles, quest scrolls, shops)",
			position = 5, section = recordSection)
	default boolean recordInterfaces() {
		return true;
	}

	@Range(min = 2, max = 30)
	@ConfigItem(keyName = "breadcrumbTiles", name = "Path breadcrumb (tiles)",
			description = "Log a position every time you move this many tiles. Plane changes and teleports are always logged.",
			position = 6, section = recordSection)
	default int breadcrumbTiles() {
		return 6;
	}

	// ── Replay ──────────────────────────────────────────────────────────────

	@ConfigItem(keyName = "replaySession", name = "Replay from session",
			description = "Session folder name to replay. Blank = merge every analysed session of the quest (newest first), "
					+ "so recordings fill each other's gaps.",
			position = 0, section = replaySection)
	default String replaySession() {
		return "";
	}

	@ConfigItem(keyName = "pauseOnUnknownStage", name = "Pause on unknown stage",
			description = "When neither a recording nor Quest Helper covers the stage, pause so you can play it (it gets recorded). "
					+ "Off = stop the run instead.",
			position = 1, section = replaySection)
	default boolean pauseOnUnknownStage() {
		return true;
	}

	@ConfigItem(keyName = "pauseOnMissingItems", name = "Pause on missing items",
			description = "Before replaying, compare the items your recording used with your inventory and pause if any are missing",
			position = 2, section = replaySection)
	default boolean pauseOnMissingItems() {
		return true;
	}

	@Range(min = 1, max = 30)
	@ConfigItem(keyName = "stallMinutes", name = "Stall timeout (min)",
			description = "No quest progress for this long while automated = pause and log a stall",
			position = 3, section = replaySection)
	default int stallMinutes() {
		return 6;
	}

	@Range(min = 1, max = 8)
	@ConfigItem(keyName = "actionRetries", name = "Retries per action",
			description = "How many times one recorded click is retried before it is skipped",
			position = 4, section = replaySection)
	default int actionRetries() {
		return 4;
	}

	@ConfigItem(keyName = "targetHighlight", name = "Highlight target",
			description = "Outline the tile of the NPC/object/tile the replay is working on, and the Quest Helper step tile",
			position = 5, section = replaySection)
	default boolean targetHighlight() {
		return true;
	}

	@ConfigItem(keyName = "showOverlay", name = "Status overlay",
			description = "Small status panel (recording, quest, stage, step) in the top-left of the game screen",
			position = 6, section = replaySection)
	default boolean showOverlay() {
		return true;
	}

	// ── Integrations ────────────────────────────────────────────────────────

	@ConfigItem(keyName = "linkDroRecorder", name = "Link DRO's Recorder",
			description = "If DRO's Recorder is installed, start its manual recording with each Quest Lab session and stop it after",
			position = 0, section = integrationSection)
	default boolean linkDroRecorder() {
		return true;
	}

	@ConfigItem(keyName = "agentBridge", name = "Agent Bridge",
			description = "Local HTTP API for AI agents on 127.0.0.1 only. Needs the Agent Server token (.runelite/.agent-token) "
					+ "or Quest Lab's own token file, sent as the X-Agent-Token header.",
			position = 1, section = integrationSection)
	default boolean agentBridge() {
		return true;
	}

	@Range(min = 1024, max = 65535)
	@ConfigItem(keyName = "agentBridgePort", name = "Agent Bridge port",
			description = "Port for the Agent Bridge (Agent Server itself uses 8081)",
			position = 2, section = integrationSection)
	default int agentBridgePort() {
		return 8095;
	}

	@ConfigItem(keyName = "allowBridgeAutomation", name = "Bridge/MCP may act in game",
			description = "Allow Agent Bridge and MCP calls to start runs, walk and click (NPCs, objects, items, dialogue). "
					+ "Reading state, wiki and recording control are always allowed.",
			position = 3, section = integrationSection)
	default boolean allowBridgeAutomation() {
		return false;
	}

	@ConfigItem(keyName = "chatGptMcp", name = "ChatGPT private MCP connector",
			description = "Enable a read-only-by-default localhost endpoint at /chatgpt/mcp for a private Secure MCP Tunnel. "
					+ "No bridge token is sent to ChatGPT. Other software on this computer can access this endpoint while enabled.",
			position = 4, section = integrationSection)
	default boolean chatGptMcp() {
		return false;
	}

	@ConfigItem(keyName = "chatGptMayAct", name = "ChatGPT may request actions",
			description = "Also requires 'Bridge/MCP may act in game'. ChatGPT write-tool approvals and Quest Lab's fail-closed "
					+ "job results do not guarantee game safety. Keep off unless actively supervising.",
			position = 5, section = integrationSection)
	default boolean chatGptMayAct() {
		return false;
	}

	@ConfigItem(keyName = "allowCombat", name = "Bridge/MCP may fight",
			description = "Also requires 'Bridge/MCP may act in game'. Allows attacking NPCs, fight loops and combat spells on NPCs. "
					+ "Never allowed in the Wilderness or against players.",
			position = 6, section = integrationSection)
	default boolean allowCombat() {
		return false;
	}

	@ConfigItem(keyName = "allowWorldHop", name = "Bridge/MCP may hop worlds",
			description = "Also requires 'Bridge/MCP may act in game'. PvP, high-risk, Deadman, skill-total and other special worlds are always refused.",
			position = 7, section = integrationSection)
	default boolean allowWorldHop() {
		return false;
	}

	@ConfigItem(keyName = "allowSocial", name = "Bridge/MCP may trade and chat",
			description = "Also requires 'Bridge/MCP may act in game'. Allows trade requests, trade offers/acceptance and sending public chat. "
					+ "Trades are accepted only when the other player's offer exactly matches what the caller expected.",
			position = 8, section = integrationSection)
	default boolean allowSocial() {
		return false;
	}

	@ConfigItem(keyName = "protectedItems", name = "Protected item IDs",
			description = "Comma-separated item IDs that Bridge/MCP may never deposit, sell, drop, destroy, trade away or consume.",
			position = 9, section = integrationSection)
	default String protectedItems() {
		return "";
	}

	@ConfigItem(keyName = "sessionSpendLimit", name = "Spending limit per session (coins)",
			description = "Total coins Bridge/MCP may commit to shop purchases and GE buy offers until the plugin restarts. 0 = no purchases.",
			position = 10, section = integrationSection)
	default int sessionSpendLimit() {
		return 100_000;
	}

	@ConfigItem(keyName = "accountLabel", name = "Account label",
			description = "Name of this client in a multi-account setup, e.g. main or alt (lower-case letters, digits, dashes). "
					+ "Each label has its own data folder, tokens and character binding. Restart the plugin after changing it.",
			position = 11, section = integrationSection)
	default String accountLabel() {
		return "main";
	}

	@ConfigItem(keyName = "rebindCharacter", name = "Rebind to next character",
			description = "Turn on, then log in to the character this label should control. The binding is replaced on that login "
					+ "and this switch turns itself off. Until a character is bound, Bridge/MCP actions are refused.",
			position = 12, section = integrationSection)
	default boolean rebindCharacter() {
		return false;
	}

	@ConfigItem(keyName = "routerMode", name = "Multi-account router",
			description = "Serve /chatgpt/router/mcp: one tool set where every call names its account. Calls for another account "
					+ "are forwarded only to its configured local port, which must report that same label and bound character.",
			position = 13, section = integrationSection)
	default boolean routerMode() {
		return false;
	}

	@ConfigItem(keyName = "routerPeers", name = "Router peers",
			description = "Other accounts as label=port, comma-separated, e.g. alt=8096. Each must be a Quest Lab client on this computer.",
			position = 14, section = integrationSection)
	default String routerPeers() {
		return "";
	}

	@ConfigItem(keyName = "agentBridgeAutoPort", name = "Pick a free port automatically",
			description = "If the Agent Bridge port is taken (another client or program), listen on the next free port instead of "
					+ "failing. The real port is published in the client registry that Quest Lab Server Manager reads.",
			position = 15, section = integrationSection)
	default boolean agentBridgeAutoPort() {
		return true;
	}

	@ConfigItem(keyName = "supervisorAutoResume", name = "Resume the quest queue after a restart",
			description = "After the client restarts, continue a quest queue that was running. The live quest journal is "
					+ "reconciled first and no input is replayed. Off = the queue stays paused until quest_queue_resume.",
			position = 16, section = integrationSection)
	default boolean supervisorAutoResume() {
		return false;
	}

	// ── OSRS Wiki ───────────────────────────────────────────────────────────

	@ConfigItem(keyName = "wikiAutoFetch", name = "Fetch wiki pages",
			description = "Download the current quest's wiki page, quick guide and transcript when they are not cached yet "
					+ "(read-only; only page titles are sent to oldschool.runescape.wiki)",
			position = 0, section = wikiSection)
	default boolean wikiAutoFetch() {
		return true;
	}

	@ConfigItem(keyName = "wikiDialogue", name = "Wiki dialogue (legacy, inactive)",
			description = "Legacy option; kept for existing profiles. Dialogue answers now require manual selection for safety.",
			position = 1, section = wikiSection)
	default boolean wikiDialogue() {
		return false;
	}

	@ConfigItem(keyName = "wikiCrossCheck", name = "Check recordings against the wiki",
			description = "The analyser marks recorded dialogue options missing from the transcript and compares items",
			position = 2, section = wikiSection)
	default boolean wikiCrossCheck() {
		return true;
	}

	@Range(min = 1, max = 365)
	@ConfigItem(keyName = "wikiMaxAgeDays", name = "Refresh after (days)",
			description = "Cached wiki pages older than this are downloaded again when used",
			position = 3, section = wikiSection)
	default int wikiMaxAgeDays() {
		return 30;
	}

	@ConfigItem(keyName = "wikiOnlineRag", name = "Online wiki RAG search",
			description = "Use the read-only online OSRS Wiki RAG search for wiki_search; local cache is never searched",
			position = 4, section = wikiSection)
	default boolean wikiOnlineRag() {
		return true;
	}

	@ConfigItem(keyName = "wikiOnlineRagUrl", name = "Online wiki RAG URL",
			description = "Base URL for the read-only search worker; only the search text is sent",
			position = 5, section = wikiSection)
	default String wikiOnlineRagUrl() {
		return "https://osrs-wiki.benzymeshcwge.site";
	}

	@ConfigItem(keyName = DOWNLOAD_WIKI_KEY, name = "Download all quests",
			description = "Caches every quest's wiki page, quick guide and transcript (about 20 requests, a few minutes)",
			position = 6, section = wikiSection)
	default ConfigButton downloadAllWiki() {
		return new ConfigButton();
	}

	// ── Hotkeys ─────────────────────────────────────────────────────────────

	@ConfigItem(keyName = "importantKey", name = "Mark important",
			description = "Flags the moment as important in the timeline and plan",
			position = 0, section = hotkeySection)
	default Keybind importantKey() {
		return new Keybind(KeyEvent.VK_F9, InputEvent.SHIFT_DOWN_MASK);
	}

	@ConfigItem(keyName = "mistakeKey", name = "Mark mistake",
			description = "Flags the last click as a mistake; the analyser drops it from the plan",
			position = 1, section = hotkeySection)
	default Keybind mistakeKey() {
		return new Keybind(KeyEvent.VK_F8, InputEvent.SHIFT_DOWN_MASK);
	}

	@ConfigItem(keyName = "checkpointKey", name = "Checkpoint",
			description = "Adds a checkpoint marker (e.g. 'items ready', 'boss next')",
			position = 2, section = hotkeySection)
	default Keybind checkpointKey() {
		return new Keybind(KeyEvent.VK_F7, InputEvent.SHIFT_DOWN_MASK);
	}

	@ConfigItem(keyName = "pauseKey", name = "Pause / resume recording",
			description = "Stops writing events until pressed again (e.g. while you bank or go AFK)",
			position = 3, section = hotkeySection)
	default Keybind pauseKey() {
		return new Keybind(KeyEvent.VK_F10, InputEvent.SHIFT_DOWN_MASK);
	}

	// ── Playstyle learning ──────────────────────────────────────────────────

	@ConfigItem(keyName = "learnPlaystyle", name = "Learn my playstyle",
			description = "Record your own manual clicks and game keys with their game context (target, menu option, interface, "
					+ "location, outcome) to learn preferences. Never records typed text, chat, passwords, PINs or cursor paths. "
					+ "Files stay on this computer.",
			position = 0, section = playstyleSection)
	default boolean learnPlaystyle() {
		return false;
	}
}
