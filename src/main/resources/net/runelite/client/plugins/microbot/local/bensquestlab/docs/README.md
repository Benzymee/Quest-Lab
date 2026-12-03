# [Bens] Quest Lab

> **Experimental:** recording, quest analysis, MCP, replay and integrations have not all been validated in a live client. Replay pauses when a click's intended outcome cannot be verified; unknown Quest Helper steps require manual attention. MCP interaction jobs may report `UNCONFIRMED`.
>
> **1.13.0 adds an autonomous quest queue** (see [AUTONOMOUS_QUESTING.md](AUTONOMOUS_QUESTING.md)) built on Quest Helper's autopilot, and a companion plugin, [Quest Lab Server Manager](../../questlabservermanager/docs/README.md), that runs the ChatGPT tunnel from inside RuneLite. Both are covered by automated tests (including a scripted five-quest run and real-HTTP MCP tests) but have **not yet completed five real quests in a live game**. Start with a throwaway account and watch the first queue.

Record a quest while you play it. Quest Lab analyses the recording into a stage-indexed plan. Quest Helper's autopilot can now be started, supervised and recovered by Quest Lab's queue; the older supervised replay modes still stop at unverified interactions.

## Modes

| Mode | What drives | What Quest Lab does |
|---|---|---|
| Record only (default) | You | Records a quest-focused timeline. When the session ends, it writes the plan, a report and a draft quest class. |
| Replay | Quest Lab, supervised | Uses a recorded stage plan and walker. Stops after an interaction without action-specific verification; never repeats a completed stage automatically. |
| Smart / QH guided | Quest Lab, supervised | Uses recorded stages or reads Quest Helper's current step; unsupported or unverified steps pause for manual action, without turning on Quest Helper autopilot. |
| Quest queue (1.13.0) | Quest Helper's autopilot, supervised by Quest Lab | `quest_queue_start` / `qh_select {autopilot:true}` / `qh_autopilot {on:true}` switch the autopilot on and verify it; Quest Lab monitors, recovers and verifies completion. Only an explicit request enables it; the older run modes still keep it off. |

When the current stage is missing, a step is ambiguous, or a click cannot be confirmed, Quest Lab pauses for manual inspection. Resume does not retry an unverified interaction on the same stage: stop the run, verify the game state, and start a new supervised run if appropriate. Dialogue choices are always manual in automated modes.

## What gets recorded (`timeline.jsonl`)

- Clicks on NPCs, objects, ground items, inventory items, item-on-X and interfaces, with ids, names and tiles. Instanced tiles are converted to real-world tiles.
- Dialogue: NPC and player lines, the option menus shown, and the option picked (by click or number key).
- Quest progress (varbit/varp) changes and quest state changes for every quest Quest Helper knows.
- Inventory and equipment changes, XP drops, animations, hint arrows, interfaces opened and closed, game messages.
- Path breadcrumbs, teleports and floor changes, region changes, hits taken and dealt, and kills.
- Quest Helper's current step text, NPC/object ids and step tile.
- Markers: Shift+F9 important, Shift+F8 mistake (the click is dropped from the plan), Shift+F7 checkpoint and Shift+F10 pause. Notes come from the Notes tab.

No player names and no public, private or clan chat are recorded.

## Files

Each session is saved in its own folder under `%USERPROFILE%\.runelite\bens-quest-lab\sessions\<date>-<quest>\`:

- `timeline.jsonl`: raw events, one JSON object per line
- `meta.json`: starting state (quest stage, skills, inventory, equipment, world)
- `quest-plan.json`: the steps Replay uses. There is one step per progress stage, with the actions, the dialogue picked, items gained and lost, and where you stood.
- `report.md`: the steps in readable form, the stage map (for QuestJournal / `minJournalStage`), the items to bring, and warnings
- `<Quest>Quest.java`: a draft `StandaloneQuest` for Bens F2P Quester. It still needs an `F2PQuest` entry, a check against the wiki transcript and a live test.

Replay merges every analysed session of the quest, so several partial recordings can fill each other's gaps. Your own recordings are used first, then automated ones.

## Integrations

- **Quest Helper** (built into the client): Quest Lab reads step text and tile, selects the quest (verified: Quest Helper must report that exact quest selected) and controls the autopilot in both directions. The autopilot is Quest Helper's `TurnOn` setting; Quest Lab writes it on the client thread and reports success only when Quest Helper's own config proxy shows the new value, its loop is running and (for off) no iteration is in flight. `autopilot_status` returns `enabled`, `running`, `paused` or `blocked` (with Quest Helper's stop reason). During the older supervised run modes the autopilot stays off; only an explicit request or the quest queue turns it on.
- **Driver ownership**: one driver at a time (Quest Helper autopilot, guided run, AI intervention, manual, recovery, emergency stop). A queue or recovery in progress answers ordinary action tools with `DRIVER_BUSY`; use `quest_supervisor_take_control` / `quest_supervisor_release_control`.
- **Quest Lab Server Manager**: publishes nothing sensitive to Quest Lab but reads its registry; see its README. Quest Lab writes the client registry (`registry/<instance>.json`) and auto-selects a free port when its configured one is taken (*Pick a free port automatically*).
- **Web walker**: Replay uses `Rs2Walker.walkWithStateUntil` for explicit target tiles and delegates mapped doors, stairs, ladders and other transports to the existing route-aware walker. `walk_path` previews from the live position and reports start/end, plane changes and structured transport details (where/destination, object/action/type); an empty route means do not guess a nearby ladder or manually click an unrelated obstacle. A preview is diagnostic, not proof that the live walk will succeed. Check `walk_status`/job evidence and the game state after movement; an unreachable route requires manual inspection.
- **DRO's Recorder** (separate Hub jar): its manual recording starts and stops with each Quest Lab session, and its session folder is linked in `session_end`.
- **Agent Server**: the Integrations tab shows its status, and Steering can enable it.
- **Agent Bridge + MCP**: HTTP at `http://127.0.0.1:8095/questlab` and MCP Streamable HTTP at `http://127.0.0.1:8095/mcp`, both requiring `X-Agent-Token` or `Authorization: Bearer <token>`. The token comes from `.runelite/.agent-token` when available, otherwise `.runelite/bens-quest-lab/.bridge-token`; keep it secret. `GET /questlab/help` lists routes. Reads work without in-game action permission. Walking, job actions and starting/resuming runs require **Bridge/MCP may act in game** (off by default). Turning that setting off cancels queued jobs at the next script tick; an already-issued click cannot be undone. Interaction jobs return `UNCONFIRMED` rather than `DONE` when their intended outcome was not verified. Confirm the game state before issuing another action. MCP does not supply an autonomous quest solver or guarantee quest success.

### P0 agent controls (1.5.0)

The connector now exposes a bounded `widget_tree` read (visible, non-social groups only) and `shop_inspect` (live stock; no dynamic prices), plus queued `bank_open`, `bank_close`, `bank_withdraw`, `bank_deposit`, `shop_buy`, `shop_sell` and `shop_close` controls. Bank transfers require an already-open bank and an exact positive quantity; the action permission remains off by default. A bank transfer is `DONE` only when the requested item has matching inventory **and open-bank** quantity deltas. Shop transactions currently accept 1/5/10/50 quantities and verify exact item quantity plus coin direction, but provide no price quote and do not prove exclusive causality. Bank PIN entry is always left to the human. Bank/shop close jobs verify interface state; opening a bank only targets a nearby bank object, not a remote banker. The private ChatGPT tunnel deliberately filters `widget_tree` because interface text may be sensitive; the token-protected Bridge/MCP can expose it. These are initial P0 controls, not universal control: arbitrary widget input, make-X, generic action postconditions, controller arbitration and recovery remain future work. Do not replay purchases or transfers after `UNCONFIRMED`.

Version 1.5.1 adds `action_wait` (up to 30 seconds; a wait timeout does not cancel the job) and `inventory_slot_action` (zero-based slot, expected item ID and an available menu option). Slot actions refuse drop and destroy and remain `UNCONFIRMED` after dispatch; inspect the game before taking further action. These additions have not been validated in a live client.

## ChatGPT private plugin (experimental)

### Diagnostics and action evidence (1.4.0)

The ChatGPT connector offers `dialogue_history`, `game_messages`, `bank_contents`, `combat_state`, and `collision_map`. Dialogue history and game messages come from the recorder's bounded session buffer, not a complete game history; public/private/clan chat is excluded. Bank contents can be stale when the bank is closed. The collision grid omits directional walls and transports; a dot is **not** proof of reachability. Raw widget trees are not exposed because they can contain sensitive text.

Recording controls (`record_start`, `record_stop`, `record_marker`, `record_pause`, `record_resume`, `record_snapshot`, and `analyze`) are available with the connector enabled even if game actions are disabled. They can write local files or record game data and are marked as write tools so ChatGPT can request confirmation. Snapshots are only written during an active, unpaused recording. `emergency_stop` requests cancellation of Quest Lab jobs, clears the walker, stops a Quest Lab run and requests Quest Helper autopilot off. It cannot undo a click already sent, guarantee an independent plugin has stopped, or guarantee a route has halted immediately. Verify the game manually. Restart Quest Lab after an emergency stop before issuing more jobs.

`job_status` includes before/after observations and a conservative outcome. Only an observed arrival within a requested walk radius is currently marked verified; an inventory, dialogue or quest-stage change can be unrelated and is **not** proof an interaction succeeded. `UNCONFIRMED` always requires manual inspection. Quest Lab refuses agent jobs while Quest Helper autopilot is enabled; it cannot lock out every other automation plugin. Do not use unattended.

Quest Lab has a **separate opt-in, local MCP endpoint** at `http://127.0.0.1:8095/chatgpt/mcp`. It does not require or transmit the Agent Bridge token. By default it advertises reads and the recording/stop controls described above; it does not expose game-action tools. Both **ChatGPT may request actions** and **Bridge/MCP may act in game** must be on to expose game-action tools; ChatGPT approvals are not a guarantee of safe gameplay. Turn both off when not actively supervising. While the endpoint is enabled, *any local process* can read the exposed game and quest data and request recording or stop operations. Do not put this endpoint on a public network or use a generic public tunneling service.

To connect a **private ChatGPT custom MCP plugin**:

1. Enable Quest Lab, click the cog next to its title in Microbot's plugin list and open **Connections**. Keep **Agent Bridge** on, enable **ChatGPT private MCP connector**, and leave action switches off initially. Restart the client if the plugin was already loaded from an older jar. The cog opens the organized settings window while Quest Lab is enabled; when it is disabled, Microbot's built-in config view still handles that cog.
2. In your [OpenAI Platform tunnel settings](https://platform.openai.com/settings/organization/tunnels), create a Secure MCP Tunnel associated with the ChatGPT workspace you will use. Download OpenAI's `tunnel-client` from the official release linked there. The tunnel needs a Platform runtime API key and appropriate tunnel permissions; **do not put either secret in Quest Lab settings or a ChatGPT conversation**.
3. Use `tunnel-client help quickstart`, then configure an HTTP profile with `--mcp-server-url http://127.0.0.1:8095/chatgpt/mcp` and your tunnel ID. Run `tunnel-client doctor --profile <name> --explain`, followed by `tunnel-client run --profile <name>` while the game client is running. This outbound-only tunnel is different from exposing port 8095 to the internet.
   **Recommended (1.13.0): use Quest Lab Server Manager** and skip this step entirely: enter the tunnel ID and runtime API key once in its sidebar panel; it starts, verifies and reconnects the tunnel by itself with the key encrypted (Windows DPAPI). The PowerShell launcher below remains as an optional diagnostic fallback and now refuses to start while the Server Manager owns the same profile.
   On this Windows setup, the verified portable client and a launcher are installed under `%LOCALAPPDATA%\QuestLab\tunnel-client-v0.0.21` and `%USERPROFILE%\.runelite\bens-quest-lab\questlab-tunnel.ps1`. Once you have a tunnel ID, run `powershell -File "$env:USERPROFILE\.runelite\bens-quest-lab\questlab-tunnel.ps1" -TunnelId tunnel_...` from your own PowerShell window. It checks the local MCP endpoint, prompts for the runtime API key without echoing it, initializes a private profile under `%LOCALAPPDATA%\QuestLab\profiles`, runs diagnostics and keeps the tunnel running in that window. No administrator access or public port is needed. The key is not written to the profile or script.
4. At [ChatGPT Plugins](https://chatgpt.com/plugins), choose **Add custom MCP server → Tunnel**, select that tunnel, choose **No authentication** (the endpoint is private and tokenless; the tunnel itself authenticates to OpenAI), create and install the plugin, then use `@` to select it in a conversation. Start with a read-only `status` or `observe` call. Do not enable write tools until you've verified the read-only connection and understand the risks.

Custom private plugin access and tunnel permissions depend on your OpenAI account/workspace. This connection has been exercised against a local HTTP client, **not a signed-in ChatGPT account or a running game client**. ChatGPT sends data it retrieves to OpenAI; do not expose anything you would not share there.

### Settings window

When Quest Lab is enabled, the Microbot plugin-list cog opens a dedicated, tabbed settings window: Quest, Recording, Replay, Connections, OSRS Wiki, Hotkeys and Mouse. It edits the **same** RuneLite profile keys as the legacy panel. Changes to mode and some recording settings take effect on the next plugin start; action switches are rechecked while the plugin runs. The window also has quick links to the session folder and wiki download.

## Documentation index

| File | Contents |
|---|---|
| [AUTONOMOUS_QUESTING.md](AUTONOMOUS_QUESTING.md) | Quest queue, supervisor, watchdog, recovery, driver ownership, Hardcore safety, reports, troubleshooting |
| [MCP_TOOL_REFERENCE.md](MCP_TOOL_REFERENCE.md) | Every MCP tool (generated from the live catalogue) |
| [QUEST_RUN.md](QUEST_RUN.md) | The older single-quest `quest_run` driver |
| [Server Manager README](../../questlabservermanager/docs/README.md) | Tunnel lifecycle, encrypted key storage, client discovery, multi-client, troubleshooting |

## Agent Server

Quest Lab is independent of Agent Server (ports 8081/8082). It only reports whether Agent Server is installed and active (`integration_status`, registry) and can enable it from the Steering tab. Quest Lab actions go to the one client that runs the plugin; nothing is ever sent to another client's port.

## Ben-plugin standards

- `[Bens]` title tag
- Recorded mouse data, BensAntiBan pacing and an Rs2Antiban profile while a run is active. The profile is restored afterwards.
- BenzymeBot cursor
- + overlay analytics window with Overview, Timeline, Quest, Plans, Integrations, Notes, Antiban, Console, Ban History and Steering tabs
- Ban log hooks for automated runs
- Script heartbeat registered with Agent Server while a run is active
