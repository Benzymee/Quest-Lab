# Quest Lab MCP tool reference (1.13.0)

Generated from the live tool catalogue (214 tools). Every tool also accepts an optional `account` argument; a call naming a different account is refused with `ACCOUNT_MISMATCH`.

Access classes: **read** tools change nothing; **safe** tools only reduce activity or control recording (usable without action permission); **act** tools need both *Bridge/MCP may act in game* and, over the ChatGPT tunnel, *ChatGPT may request actions*.

No tool returns or accepts a credential. Structured failures use `{success:false, code, message}`; common codes: `DRIVER_BUSY`, `ACCOUNT_MISMATCH`, `PERMISSION_DENIED`, `EMERGENCY_STOP`, `INVALID_ARGUMENT`, `QUEUE_BUSY`, `NOT_FOUND`.

## Added or changed in 1.13.0

| Tool | Access | What it does | Arguments |
|---|---|---|---|
| `qh_select` | act | Select a quest in Quest Helper and verify that Quest Helper reports exactly that quest selected. Optional autoPrepare (inspect requirements, let Quest Helper source supplies), record (fresh recording) and autopilot (enable the autopilot and verify it is running). Closes a quest-completion popup first and takes sole driver ownership when any option is set. Never reports success for a merely dispatched action. Needs act permission. | `quest*` (string)<br>`autopilot` (boolean)<br>`autoPrepare` (boolean)<br>`record` (boolean) |
| `qh_autopilot` | act | Turn Quest Helper's own autopilot on or off in both directions. The change is written on the client thread and only reported successful once Quest Helper's own config and its loop show the new state; repeating a request is harmless. Takes or releases driver ownership so no other driver acts at the same time. Returns the structured autopilot state (enabled, running, paused, blocked). | `on*` (boolean) |
| `autopilot_status` | read | Quest Helper autopilot state: enabled, running, paused or blocked (with Quest Helper's stop reason), selected quest, loop alive. | - |
| `quest_queue_start` | act | Start a durable local quest queue that runs by itself, independent of this chat: for each quest it checks the live journal and requirements, prepares, selects, enables Quest Helper's autopilot, watches for stalls and loops, recovers supported blockers, verifies completion, closes the completion popup, writes a recording and report, then starts the next. Give quests[] OR a selection (count, difficulty, combat, prioritiseNearby) to let Quest Lab choose from live data. Idempotent per requestId. Hardcore accounts default to safe Novice non-combat quests. | `quests` (array)<br>`count` (number)<br>`difficulty` (string)<br>`combat` (string)<br>`prioritiseNearby` (boolean)<br>`driver` (string)<br>`autoPrepare` (boolean)<br>`autoRecover` (boolean)<br>`recordEachQuest` (boolean)<br>`hardcoreSafety` (boolean)<br>`continueOnRecoverableBlocker` (boolean)<br>`autoPrereqs` (boolean)<br>`allowCombat` (boolean)<br>`aiWaitSeconds` (number)<br>`requestId` (string) |
| `quest_queue_status` | read | The queue: state, each quest's state, verified completions, history of this queue and the driver owner. | - |
| `quest_queue_pause` | safe | Pause the queue and switch Quest Helper's autopilot off; nothing is replayed on resume. | `reason` (string) |
| `quest_queue_resume` | act | Resume the queue: the live quest state is reconciled, the quest is re-selected and the autopilot restarted. | - |
| `quest_queue_stop` | safe | Stop the queue, switch the autopilot off and release driver ownership. | `reason` (string) |
| `quest_queue_add` | act | Add quests to the queue (unknown names rejected, duplicates ignored). | `quests*` (array)<br>`position` (number) |
| `quest_queue_remove` | act | Remove a quest that is not running. | `quest*` (string) |
| `quest_queue_reorder` | act | Move a waiting quest to a new index. | `quest*` (string)<br>`index*` (number) |
| `quest_queue_skip` | act | Skip the current quest (stops its autopilot) and continue with the next. | `reason` (string) |
| `quest_queue_retry` | act | Put a skipped, blocked or failed quest back in the queue. | `quest*` (string) |
| `quest_queue_history` | read | Terminal outcomes of recent queue items with report and recording paths. | `limit` (number) |
| `quest_suggest` | read | Dry run: rank unfinished quests from the live journal for an objective, with the reason each was picked or rejected. | `count` (number)<br>`difficulty` (string)<br>`combat` (string)<br>`prioritiseNearby` (boolean)<br>`includeMembers` (boolean) |
| `quest_prepare` | read | Dry run: requirements, missing items, prerequisite quests, foes, hardcore refusal and past blockers for one quest. | `quest*` (string) |
| `quest_supervisor_status` | read | One call for the whole situation: account, character, active quest, queue, verified completions, Quest Helper objective, autopilot state, driver owner, location, HP, combat, missing requirements, time since progress, stalls and loops, recovery in progress, last action, pending actions, recording, connection, whether AI intervention is needed and the recommended next action. verbose=true adds the queue, blockers and history. | `verbose` (boolean) |
| `quest_supervisor_pause` | safe | Pause the supervisor (same as quest_queue_pause). | `reason` (string) |
| `quest_supervisor_resume` | act | Resume the supervisor (same as quest_queue_resume). | - |
| `quest_supervisor_recover` | act | Run one named recovery action under recovery ownership: REENABLE_AUTOPILOT, RESELECT_QUEST, CLOSE_INTERFACES, DISMISS_DIALOGUE, OPEN_NEAREST_DOOR, WALK_TO_STEP, FETCH_MISSING_ITEMS or RESTART_QUEST_HELPER. The outcome is the action result, not proof the blocker is gone. | `action*` (string)<br>`waitMs` (number) |
| `quest_supervisor_blockers` | read | Exact blocker details for quests needing attention: kind, evidence, recovery actions tried, what worked before. | - |
| `quest_supervisor_take_control` | act | Take driver ownership so you may use ordinary action tools: the autopilot is switched off first and verified. While you hold control the supervisor does nothing. Always finish with quest_supervisor_release_control. | `who` (string)<br>`owner` (string) |
| `quest_supervisor_release_control` | safe | Give control back. With resume=true the quest is re-selected, the autopilot restarted and the queue continues. | `resume` (boolean) |
| `quest_supervisor_wait` | read | Bounded wait (max 25s) that returns early when a quest completes, the queue or quest state changes, or a blocker needs you. Use this instead of polling. | `timeoutMs` (number)<br>`sinceCompleted` (number)<br>`sinceState` (string) |
| `quest_execution_history` | read | Recent execution outcomes and report files. | `limit` (number) |
| `quest_optimization_report` | read | Post-completion optimisation report: duration, stages, evidence, blockers, recoveries, root causes, recommended improvements, estimated time saving, recording location. | `quest` (string)<br>`limit` (number) |
| `knowledge_search` | read | Search what earlier runs learned: blockers, recoveries that worked, outcomes (stamped with plugin version). | `q` (string)<br>`quest` (string)<br>`kind` (string)<br>`limit` (number) |
| `server_health` | read | Server status, port, version, uptime, tool count, identity and queue state. | - |
| `server_diagnostics` | read | Health plus JVM, settings, integrations, registry, tunnel state and conflicts. Contains no credentials. | - |
| `server_connections` | read | Every local Quest Lab client (live or stale), registry conflicts and the tunnel state. | - |
| `client_registry` | read | The client registry: instance id, pid, start time, port, bound and logged-in character, heartbeat. | - |
| `client_identity` | read | This client's identity: instance id, process, versions, endpoints, binding. | - |
| `client_binding_status` | read | Bound character versus logged-in character and whether actions are allowed. | - |
| `tunnel_status` | read | Tunnel state published by Quest Lab Server Manager (never any credential). | - |
| `integration_status` | read | Quest Helper, Agent Server and DRO Recorder state. | - |
| `server_capabilities` | read | Feature flags, recovery actions and what is not supported. | - |

## All other tools

| Tool | Access | What it does | Arguments |
|---|---|---|---|
| `emote_execute` | act | Execute one exact supported Quest Helper emote name using its mapped sprite in the Emotes tab. Waits for observed animation/guide progress; does not blindly repeat a dispatched emote. Unsupported or locked emotes fail closed. Use action_wait for the returned job id. | `name*` (string) |
| `dialogue_auto_complete` | act | Run bounded server-side dialogue: hold Space through observed Continue pages (blank text is allowed), release at choices, select only exact explicit or Quest Helper answers, resume through dialogue and wait through cutscenes. No per-page tool calls or fixed per-page delays. Unknown choices, unsafe interfaces, stalled progress, logout or permission loss stop and release input. Conversation completion is not quest completion. Poll dialogue_state_detailed. | `timeout_ms` (number)<br>`stop_at_choice` (boolean)<br>`expectedChoices` (array) |
| `dialogue_state_detailed` | read | Live bounded dialogue operation state, visible options, text/rendering state, held input, error and observed stage. Read-only; never starts input. | - |
| `dialogue_auto_status` | read | Read the bounded dialogue job's operation state, errors, held keys and verified dialogue transitions without requiring live game observation. | - |
| `dialogue_transition_history` | read | Last 64 state transitions and bounded dialogue operation diagnostics. Contains only recognized dialogue metadata, no arbitrary interface tree. | - |
| `dialogue_cancel` | safe | Cancel dialogue automation and release Quest Lab-owned keys. Also pauses the owning quest if applicable; does not undo dispatched input. | - |
| `input_release_all` | safe | Release all Quest Lab-owned injected keys and cancel its dialogue operation; pauses its owning quest. Does not release another plugin's keys or type into any interface. | - |
| `input_held_keys` | read | Inspect Quest Lab-owned requested held keys and enforced maximum lease, not another plugin's input state. | - |
| `input_focus_status` | read | Inspect game canvas focus and keyboard safety refusal. Focus/dispatch is not proof that game input was accepted. | - |
| `quest_run` | act | Preferred entry point for an authorized quest objective: start one persistent account/character-bound quest job without per-step approvals. Uses Quest Lab's guided engine and the exact Quest Helper display name. Returns immediately; poll quest_status, not individual clicks. Unsupported steps, missing supplies, unverified effects, logout or revoked permissions block the run. Never auto-resumes after a client restart. Repeating the same active quest returns its existing id; requestId deduplicates the latest run across retries. | `quest*` (string)<br>`requestId` (string) |
| `quest_status` | read | Read the current/most recent persistent quest job, progress and blocker. Only state COMPLETED with verified=true confirms observed quest completion. This is separate from action job_status. | `id` (string) |
| `quest_stop` | safe | Stop the current persistent quest job and its input driver, including a queued start. Safe without action permission. Does not undo dispatched input. Idempotent for an already stopped run. | `id` (string) |
| `quest_pause` | safe | Pause and release the persistent quest input driver; resume requires verified reconciliation and no automatic replay. | `id` (string) |
| `quest_resume` | act | Reconcile and explicitly requeue a paused/blocked/interrupted quest only after authoritative stage/guide progress or verified resolution of a missing requirement. Refuses unchanged uncertain state; never replays checkpoint inputs. Requires original account and character. | `id*` (string) |
| `observe` | read | One-call snapshot: player state, inventory, dialogue, nearby NPCs/objects/ground items with menu actions, quest + Quest Helper step + wiki guide step, run and job status. Start here. | `radius` (number) |
| `status` | read | Quest Lab status: recording, quest/stage, Quest Helper step, run state, integrations, wiki cache. | - |
| `events` | read | Timeline events newer than `since` (seq). Set wait (ms, max 30000) to long-poll for the next event. | `since` (number)<br>`limit` (number)<br>`wait` (number) |
| `game_state` | read | Player tile, region, instance, hp, prayer, run energy, animation, interacting, combat level, world. | - |
| `inventory` | read | Inventory slots with item ids, names, quantities and menu actions. | - |
| `equipment` | read | Worn equipment with item ids and names. | - |
| `skills` | read | Every skill: level, boosted level, xp. | - |
| `npcs` | read | Nearby NPCs sorted by distance: id, name, tile, distance, combat level, menu actions. | `radius` (number)<br>`name` (string)<br>`limit` (number) |
| `objects` | read | Nearby interactable objects sorted by distance: id, name, tile, menu actions. | `radius` (number)<br>`name` (string)<br>`limit` (number) |
| `ground_items` | read | Nearby ground items: id, name, tile, distance. | `radius` (number)<br>`limit` (number) |
| `dialogue` | read | Open dialogue: text, options on screen, whether Continue is available, and the options Quest Helper wants. | - |
| `dialogue_history` | read | Recent dialogue events from the active or last recording; may be incomplete. | `limit` (number) |
| `game_messages` | read | Recorded system messages only; excludes private and public chat. | `limit` (number) |
| `bank_contents` | read | Bank items last seen by the client; may be stale when the bank is closed. | `filter` (string)<br>`limit` (number) |
| `widget_tree` | read | Inspect visible non-social interface widgets (bounded tree with IDs, text and available actions). Social/chat widget groups are excluded. | `group` (number)<br>`depth` (number)<br>`limit` (number) |
| `shop_inspect` | read | Read live shop stock and item IDs when a shop interface is open; dynamic prices are not exposed. | - |
| `shop_buy` | act | Buy an exact quantity (1-10000) from the open shop, split into 50/10/5/1 clicks. With maxTotalCost, the first unit is bought alone to read the live price and the job stops with SPENDING_LIMIT before exceeding it. Verified by exact item gain and coin decrease; never retry UNCONFIRMED. | `itemId*` (number)<br>`quantity*` (number)<br>`maxTotalCost` (number) |
| `shop_sell` | act | Sell an exact quantity (1-10000) to the open shop, split into 50/10/5/1 clicks. Verified by exact item loss and coin increase; never retry UNCONFIRMED. | `itemId*` (number)<br>`quantity*` (number) |
| `shop_close` | act | Queue closing the current shop; refuses while an inventory item is selected and verifies that the interface closes. | - |
| `combat_state` | read | Combat state and NPCs interacting with the player. | - |
| `collision_map` | read | Local collision grid, not a route safety guarantee. | `radius` (number) |
| `varbit` | read | Read a varbit value. | `id*` (number) |
| `varp` | read | Read a varp (VarPlayer) value. | `id*` (number) |
| `qh_quests` | read | Every Quest Helper quest with live state (NOT_STARTED / IN_PROGRESS / FINISHED), progress var + value and whether wiki data is cached. | `filter` (string) |
| `qh_current` | read | Quest Helper's current step decoded: text, step type, NPC/object ids, tile, item requirements (met/missing), dialogue choices, side-panel sections, what Quest Lab would do, matching wiki guide step. | - |
| `nav_diagnostics` | read | Navigation evidence for the current step: player and target tiles, plane delta, nearby doors/gates/stairs/ladders/caves/portals with the option that moves you, transitions that already failed, the walker's status and why no route exists. | `quest` (string) |
| `dialogue_advice` | read | The next dialogue step and where it came from: current text, on-screen options, CONTINUE/CHOOSE/CLOSE/GIVE_UP, the exact option, Quest Helper or wiki transcript as the source, and whether the page is repeating. GIVE_UP means no safe answer exists and it will be escalated. | `quest` (string) |
| `walk_path` | read | Preview from live position: route length, endpoints, plane transitions, and structured transports (object/action/type/origin/destination). Empty means no route. | `x*` (number)<br>`y*` (number)<br>`plane` (number) |
| `walk_status` | read | Walker target, moving, in combat, position. | - |
| `walk_to` | act | Queue an explicit web-walker route. Let the walker resolve mapped doors/stairs/ladders/transports; never click a guessed ladder. Returns a job. | `x*` (number)<br>`y*` (number)<br>`plane` (number)<br>`distance` (number) |
| `walk_to_qh_step` | act | Queue a walk to Quest Helper's current step tile. | - |
| `walk_to_quest_start` | act | Queue a walk to a quest's start location from the wiki. | `quest` (string) |
| `walk_stop` | act | Cancel walking and all queued actions. | - |
| `act_npc` | act | Queue one NPC interaction (walks there first). No default option; attacks are blocked. An issued click may return UNCONFIRMED. | `id` (number)<br>`name` (string)<br>`option` (string)<br>`hint` (string)<br>`x` (number)<br>`y` (number)<br>`plane` (number) |
| `act_object` | act | Queue an object interaction (doors, ladders, chests...). | `id` (number)<br>`name` (string)<br>`option` (string)<br>`hint` (string)<br>`x` (number)<br>`y` (number)<br>`plane` (number) |
| `act_item` | act | Queue an inventory item action (Eat, Read, Wield, Bury...). | `id*` (number)<br>`option` (string)<br>`hint` (string) |
| `act_use` | act | Queue 'use item on' an NPC, object or another item. | `itemId*` (number)<br>`npcId` (number)<br>`objectId` (number)<br>`targetItemId` (number)<br>`x` (number)<br>`y` (number)<br>`plane` (number) |
| `act_pickup` | act | Queue picking up a ground item. | `id*` (number)<br>`x` (number)<br>`y` (number)<br>`plane` (number) |
| `act_dig` | act | Queue digging with a spade (on a tile, or where you stand). | `x` (number)<br>`y` (number)<br>`plane` (number) |
| `inventory_slot_action` | act | Queue an action on a specific inventory slot, requiring its expected item ID and an available menu option. Drop and destroy are refused. A dispatched action remains UNCONFIRMED. | `slot*` (number)<br>`itemId*` (number)<br>`option*` (string) |
| `equipment_wear` | act | Wear the expected item from an inventory slot. Verification requires that item to appear in equipment and decrease in inventory. | `slot*` (number)<br>`itemId*` (number) |
| `equipment_remove` | act | Remove the expected item from an equipment slot. Verification requires that item to leave the specified slot and increase in inventory. | `slot*` (number)<br>`itemId*` (number) |
| `act_widget` | act | Queue a click on an interface widget (packed id). | `id*` (number) |
| `dialogue_continue` | act | Queue 'click here to continue'. | - |
| `dialogue_choose` | act | Queue choosing a dialogue option by exact text or 1-based index; the outcome may be UNCONFIRMED. | `text` (string)<br>`index` (number) |
| `act_qh_step` | act | Queue doing Quest Helper's current step once with Quest Lab's engine. | - |
| `act_cancel` | act | Cancel the running and queued jobs. | - |
| `bank_open` | act | Queue opening the nearest bank using the client bank utility; verify the returned job before continuing. | - |
| `bank_close` | act | Queue closing the current bank and verify the interface is closed. | - |
| `bank_withdraw` | act | Withdraw an exact quantity from an already-open bank. Requires both action permission and an open bank; DONE requires matching inventory and bank deltas. | `itemId*` (number)<br>`quantity*` (number) |
| `bank_deposit` | act | Deposit an exact quantity from inventory into an already-open bank. Requires both action permission and an open bank; DONE requires matching inventory and bank deltas. | `itemId*` (number)<br>`quantity*` (number) |
| `job_status` | read | Job status with before/after observations and outcome. Walks, exact open-bank transfers and supported coin-shop transactions have action-specific checks; other interactions may remain UNCONFIRMED. Inspect evidence and never infer success from dispatch alone. | `id*` (string) |
| `action_wait` | read | Wait up to 30 seconds for a queued job to reach a terminal state; returns timeout separately from job completion and includes evidence. UNCONFIRMED is not success. | `id*` (string)<br>`timeoutMs` (number) |
| `jobs` | read | Recent jobs. | `limit` (number) |
| `capabilities` | read | What this Quest Lab version supports, what it does not, and its error codes. Check before planning. | - |
| `ui_find` | read | Find visible non-chat widgets by text and/or menu action. Returns IDs, text and actions, plus whether an 'Enter amount' prompt is open. | `text` (string)<br>`action` (string)<br>`exact` (boolean)<br>`group` (number) |
| `ui_click` | act | Click one visible widget found by text and/or action. Refuses ambiguous matches (returns them; pass match). Verified only when the visible interface or dialogue changes. | `text` (string)<br>`action` (string)<br>`exact` (boolean)<br>`group` (number)<br>`match` (number) |
| `ui_input_number` | act | Type a number into the game's open 'Enter amount' prompt and press Enter. Refuses any other input field. | `value*` (number) |
| `ui_close` | act | Press Escape to close the current interface or cancel a prompt. Verified when the visible interface changes. | - |
| `bank_withdraw_all` | act | Withdraw all of an item from the open bank; verified by matching bank and inventory deltas. | `itemId*` (number) |
| `bank_deposit_all` | act | Deposit all of an item into the open bank; verified by matching deltas. | `itemId*` (number) |
| `ge_status` | read | Grand Exchange offers from the client: slot, item, state, quantity, filled, unit and average price, and free slots. | - |
| `ge_price` | read | OSRS Wiki real-time buy/sell price, volume, members flag and 4-hour buy limit for an item (network lookup; guidance only). | `itemId*` (number) |
| `ge_open` | act | Open the Grand Exchange from a nearby clerk or booth; verified when the interface is open. | - |
| `ge_buy` | act | Place a buy offer. Requires maxTotalCost covering quantity x unitPrice, enough inventory coins, a free slot and no existing offer for the item. Verified when the matching offer exists; the purchase is complete only after it fills and ge_collect succeeds. Never resubmit after UNCONFIRMED. | `itemId*` (number)<br>`quantity*` (number)<br>`unitPrice*` (number)<br>`maxTotalCost*` (number) |
| `ge_sell` | act | Place a sell offer for inventory items (unnoted item ID). Verified when the matching offer exists. Never resubmit after UNCONFIRMED. | `itemId*` (number)<br>`quantity*` (number)<br>`unitPrice*` (number) |
| `ge_collect` | act | Collect all filled or cancelled offers; verified when slots clear and items or coins arrive. | `toBank` (boolean) |
| `ge_cancel` | act | Cancel the active offer in a slot (0-7); verified when the slot shows cancelled or clears. | `slot*` (number) |
| `combat_status` | read | HP, prayer, poison/venom, attack style, auto-retaliate, special energy, run, Wilderness and multi-combat, current target and its health. | - |
| `combat_attack` | act | Attack one nearby NPC (needs 'Bridge/MCP may fight'; refused in the Wilderness and never against players). Verified when you are interacting with that NPC. | `npcId` (number)<br>`name` (string) |
| `combat_fight` | act | Fight loop: attack matching NPCs until `kills` deaths are observed, eating below eatBelowPercent and stopping (SAFETY_STOP) below stopBelowPercent with no food. Needs 'Bridge/MCP may fight'. | `npcId` (number)<br>`name` (string)<br>`kills` (number)<br>`eatBelowPercent` (number)<br>`stopBelowPercent` (number) |
| `combat_stop` | act | Stop attacking by stepping on your own tile; verified when you no longer interact with a target. | - |
| `combat_style` | act | Choose attack style button 1-4; verified from the attack-style varp. | `style*` (number) |
| `combat_auto_retaliate` | act | Turn auto retaliate on or off; verified from its varp. | `on*` (boolean) |
| `combat_special` | act | Toggle the special attack bar (needs 'Bridge/MCP may fight'); verified from its varp. | `on*` (boolean) |
| `consume` | act | Eat or drink an inventory item (protected items refused); verified when its count drops. | `itemId*` (number)<br>`option` (string) |
| `run_toggle` | act | Turn running on or off; verified from run state. | `on*` (boolean) |
| `prayer_status` | read | Prayer points, level, quick-prayer state and every prayer with level requirement and active flag. | - |
| `prayer_set` | act | Turn one prayer on or off (name from prayer_status); checks level and points; verified from its varbit. | `prayer*` (string)<br>`on*` (boolean) |
| `prayer_quick` | act | Turn quick prayers on or off; verified. | `on*` (boolean) |
| `prayer_off_all` | act | Turn off every prayer; verified when none are active. | - |
| `magic_status` | read | Current spellbook, Magic level and the spells castable right now (level, book and runes incl. staffs). | - |
| `magic_cast` | act | Cast a spell by name (e.g. VARROCK_TELEPORT, HIGH_LEVEL_ALCHEMY), optionally on an inventory item or an NPC (NPC needs 'Bridge/MCP may fight'). Verified by XP gain or movement. | `spell*` (string)<br>`itemId` (number)<br>`npcId` (number) |
| `skill_progress` | read | Every skill with level, boosted level, XP, virtual level and XP to next level; total and combat level. | - |
| `skill_gather` | act | Gathering loop on an object or NPC (trees, rocks, fishing spots...): repeats the option when idle until inventory full, untilCount of untilItemId, untilLevel in skill, or maxActions. Stops on low health or the Wilderness. | `objectId` (number)<br>`npcId` (number)<br>`option` (string)<br>`untilItemId` (number)<br>`untilCount` (number)<br>`skill` (string)<br>`untilLevel` (number)<br>`stopWhenFull` (boolean)<br>`maxActions` (number) |
| `skill_make` | act | Production: use itemId on onItemId or onObjectId (range, anvil, furnace...), pick `product` in the Make interface, wait until done. Verified by XP gain and inventory change. | `itemId*` (number)<br>`onItemId` (number)<br>`onObjectId` (number)<br>`product` (string) |
| `world_status` | read | Current world and types; list=true adds accessible worlds with population (PvP, high-risk and special worlds excluded). | `list` (boolean) |
| `world_hop` | act | Hop to a world (needs 'Bridge/MCP may hop worlds'; PvP/high-risk/special worlds and hopping in combat are refused). Verified when logged in on that world. | `world*` (number) |
| `players` | read | Nearby players with combat level and distance (needs 'Bridge/MCP may trade and chat'). | - |
| `trade_status` | read | Trade screen (0 none, 1 first, 2 confirm) and both offers as itemId -> quantity. | - |
| `trade_request` | act | Send a trade request to a nearby player (needs 'Bridge/MCP may trade and chat'); verified when the trade window opens. | `player*` (string) |
| `trade_offer` | act | Offer an inventory item in the open trade (protected items refused); verified from your offer. | `itemId*` (number)<br>`quantity*` (number) |
| `trade_accept` | act | Accept the current trade screen only if the other player's offer exactly equals expectTheirs ({itemId: qty}); call again on the second screen. | `expectTheirs*` (object) |
| `trade_decline` | act | Decline and close the trade; verified when no trade screen is open. | - |
| `chat_send` | act | Say a public chat message (needs 'Bridge/MCP may trade and chat'; 1-80 plain characters, one per 5 s, refused while a prompt is open). | `message*` (string) |
| `ui_input_text` | act | Type into an open titled chatbox prompt (GE search, name prompts...). Never types into normal chat or a bank PIN. enter=false leaves the text for search results. | `text*` (string)<br>`enter` (boolean) |
| `camera_status` | read | Camera yaw, pitch and zoom. | - |
| `camera_set` | act | Set camera yaw (0-2047, 0 = north), pitch, zoom, or reset=true; verified within tolerance. | `yaw` (number)<br>`pitch` (number)<br>`zoom` (number)<br>`reset` (boolean) |
| `camera_turn_to` | act | Turn the camera toward an NPC or object; verified by camera angle. | `npcId` (number)<br>`objectId` (number) |
| `bank_tab` | act | Open a bank tab (0 = main, 1-9); verified from the current tab. | `tab*` (number) |
| `bank_note_mode` | act | Withdraw as notes or items; verified from the bank setting. | `noted*` (boolean) |
| `bank_placeholder_release` | act | Release a bank placeholder (quantity 0 item); verified when it disappears. | `itemId*` (number) |
| `preset_save` | safe | Save the current inventory and worn equipment as a named preset (local file). | `name*` (string) |
| `presets` | read | Saved presets with their items and equipment. | - |
| `preset_load` | act | Load a preset at an open bank: deposit non-preset items (protected items stay), withdraw what is missing, wear the equipment. Each step is verified; checks the bank has everything first. | `name*` (string) |
| `task_checkpoint` | safe | Save progress for a task: goal, current step, steps completed (list) and a note. Use it before and after irreversible steps so a resumed task never repeats them. | `task*` (string)<br>`goal` (string)<br>`step` (string)<br>`completed` (array)<br>`note` (string) |
| `task` | read | A task's checkpoint, or every task when no name is given. | `task` (string) |
| `task_clear` | safe | Delete a task checkpoint. | `task*` (string) |
| `memory_save` | safe | Remember a gameplay fact (route, interface trick, recovery). verified=true only when it was observed to work. The game revision is stored so outdated knowledge is flagged. | `topic*` (string)<br>`fact*` (string)<br>`verified` (boolean) |
| `memory` | read | Search remembered facts (newest first); possiblyOutdated marks facts from another game revision. | `query` (string)<br>`limit` (number) |
| `memory_forget` | safe | Invalidate a remembered fact by id. | `id*` (string) |
| `transaction_history` | read | Logged bank, shop, GE, trade and preset jobs with outcome and item deltas, plus session spending. | `limit` (number) |
| `policy` | read | Current permission switches, protected item IDs and session spending. | - |
| `account_identity` | read | Which account this server controls, the character bound to it, who is logged in, and whether actions are allowed right now. | - |
| `interaction_record_start` | safe | Start recording your own manual play to learn preferences (needs 'Learn my playstyle'). Records clicks, menu choices, game keys and context; never cursor paths, typed text, chat or PINs; skips automated clicks. | - |
| `interaction_record_stop` | safe | Stop the playstyle recording. | - |
| `interaction_record_status` | read | Whether playstyle recording is on, events so far, saved sessions, and exactly what is and is not captured. | - |
| `interaction_record_export` | read | File paths and sizes of playstyle recordings and the profile, for debugging or sharing. | - |
| `interaction_record_delete` | safe | Delete one playstyle session (or all when session is blank), optionally also the profile. | `session` (string)<br>`includeProfile` (boolean) |
| `interaction_context` | read | What the player can see and act on at this tick: tile, region, animation, target, open interfaces, menu open, item selected, prompts. | - |
| `interaction_target_inspect` | read | Inspect an NPC, object or inventory item: live menu options, position, movement, distance, and the option your profile prefers (with the reason). | `kind*` (string)<br>`id` (number)<br>`name` (string) |
| `interaction_menu_inspect` | read | The open right-click menu (or the options under the cursor) with rows from the top. | - |
| `interaction_execute` | act | Do one interaction on an NPC, object or item. Without `option`, uses your explicit or reliably learned preference for that target if it is available right now; otherwise lists the options. | `kind*` (string)<br>`id` (number)<br>`name` (string)<br>`option` (string)<br>`x` (number)<br>`y` (number)<br>`plane` (number) |
| `interaction_verify` | read | Wait (up to 30 s) for a job and return its evidence-based outcome. | `id*` (string)<br>`timeoutMs` (number) |
| `input_mouse_move` | act | Fallback: move the pointer to canvas x/y. Prefer semantic tools; the result is never verified by itself. | `x*` (number)<br>`y*` (number) |
| `input_mouse_click` | act | Fallback: left- or right-click at canvas x/y. Prefer semantic tools; check the game state afterwards. | `x*` (number)<br>`y*` (number)<br>`right` (boolean) |
| `input_menu_select` | act | Pick an option from the open right-click menu by option text (and target to disambiguate). | `option*` (string)<br>`target` (string) |
| `input_mouse_scroll` | act | Fallback: scroll at canvas x/y. | `x*` (number)<br>`y*` (number)<br>`direction*` (string)<br>`amount` (number) |
| `input_mouse_drag` | act | Drag an inventory item to another slot; verified when it lands there. | `fromSlot*` (number)<br>`toSlot*` (number) |
| `input_keyboard_press` | act | Press one game key: ESCAPE, ENTER, SPACE, TAB, arrows, F1-F12, or 1-9 (digits only while dialogue options are shown). Never while a bank PIN is shown. | `key*` (string) |
| `profile_analyze` | safe | Build or rebuild your playstyle profile from every recorded session (also profile_create). Overrides and disabled entries are kept. | - |
| `profile_create` | safe | Same as profile_analyze. | - |
| `profile_inspect` | read | The full profile: learned preferences with evidence, your overrides and disabled keys. | - |
| `profile_export` | read | Profile contents plus recording file paths. | - |
| `profile_compare` | read | Compare one session (default newest) with the profile: consistent, different and new preferences. | `session` (string) |
| `profile_reset` | safe | Clear learned preferences (default) and optionally your overrides. | `learned` (boolean)<br>`overrides` (boolean) |
| `playstyle_preferences` | read | Effective preferences: your settings first, then learned ones (reliable/tentative/observed), minus disabled keys. | `category` (string) |
| `playstyle_set_preference` | safe | Set a preference explicitly; it overrides anything learned. Keys: menu:<KIND>:<target> (option), inventory:<itemId> (slot), combat:eatAtHpPercent, or any key from playstyle_preferences. | `key*` (string)<br>`value*` (string) |
| `profile_update` | safe | Same as playstyle_set_preference. | `key*` (string)<br>`value*` (string) |
| `playstyle_disable` | safe | Stop using a learned or explicit preference (disabled=false re-enables). | `key*` (string)<br>`disabled` (boolean) |
| `playstyle_activity_profile` | read | Preferences relevant to an activity: combat, banking, travel, dialogue, skilling, trading or general. | `activity*` (string) |
| `inventory_layout_plan` | read | Moves that would bring the inventory to your preferred slots. | - |
| `inventory_arrange` | act | Rearrange the inventory to your preferred slots, one verified drag at a time. | - |
| `bank_deposit_inventory` | act | Deposit the entire inventory into the open bank; verified when inventory is empty. | - |
| `job_cancel` | safe | Cancel one queued or running job; input already sent cannot be undone. | `id*` (string) |
| `emergency_stop` | safe | Cancel Quest Lab jobs, stop its run, clear walking and request Quest Helper autopilot off. An already-issued click cannot be undone. | `reason` (string) |
| `record_pause` | safe | Pause an active recording. | - |
| `record_resume` | safe | Resume an active recording. | - |
| `record_snapshot` | safe | Capture observed state; writes it only when actively recording. | `label` (string) |
| `record_start` | safe | Start a local recording session; it writes game data to disk. | `quest` (string) |
| `record_stop` | safe | Stop recording (analyses the session if enabled). | - |
| `record_marker` | safe | Add a timeline marker. MISTAKE drops the last click from the plan. | `kind*` (string)<br>`note` (string) |
| `sessions` | read | Recorded sessions with plan summaries. | - |
| `session_plan` | read | quest-plan.json of a session (default newest). | `session` (string) |
| `session_report` | read | report.md of a session (default newest). | `session` (string) |
| `analyze` | safe | Re-analyse a local session and write generated files. | `session` (string) |
| `run_start` | act | Start a supervised run (needs act permission; Quest Helper autopilot mode is not started by Quest Lab). | `mode*` (string) |
| `run_stop` | act | Stop the run. | - |
| `run_pause` | act | Pause the run. | - |
| `run_resume` | act | Resume the run. | - |
| `wiki_quest` | read | OSRS Wiki data for a quest (cached): start + tile, requirements, items, enemies, quick guide steps with chat options, strategy sections, transcript options; transcript=true adds every transcript line. | `quest` (string)<br>`transcript` (boolean) |
| `wiki_search` | read | Search every cached quest transcript and quick guide for a line ('which quest says this?'). | `q*` (string)<br>`limit` (number) |
| `wiki_fetch` | act | Download/refresh one quest's wiki pages. | `quest` (string) |
| `wiki_download_all` | act | Download every quest's wiki page, quick guide and transcript. | - |
