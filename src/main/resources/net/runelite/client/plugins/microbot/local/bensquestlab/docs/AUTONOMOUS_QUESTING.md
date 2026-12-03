# Autonomous questing (Quest Lab 1.13.0)

Say *"Finish five novice quests on your own using Quest Helper"* and Quest Lab does the rest locally. Quest Helper's own autopilot does the questing. Quest Lab is the supervisor: it chooses and prepares quests, starts the autopilot, watches it, recovers routine blockers, verifies completion, records, reports and starts the next quest. ChatGPT only has to start the queue and, rarely, step in.

> **Validation status.** The supervisor, queue, watchdog, recovery ladder, driver ownership, safety rules, reports and MCP surface are covered by automated tests (unit tests, a scripted fake game that drives five quests end to end, and real-HTTP tests of the MCP endpoint). It has **not** yet been run against a live game for five real quests. See *Limitations* before trusting it with an account you care about.

## The loop (per quest)

| Step | What happens | Verified how |
|---|---|---|
| Check | Live quest journal: already finished quests are skipped. Requirements are read from Quest Helper. | `FINISHED` state read from the game, never from a cache |
| Prerequisites | Unfinished prerequisite quests are queued first (`autoPrereqs`) or the quest is blocked with the exact reason. | Quest Helper requirement objects |
| Safety (Hardcore) | Combat or unrated quests are skipped unless authorised twice (request **and** the local *Bridge/MCP may fight* setting). | Wiki foe levels; unknown = unsafe |
| Prepare | Quest Helper is told to source missing items from bank/shops/GE (not on ironman-family accounts). The wiki's recommended items and fast-travel lines are surfaced (`quest_prepare.recommendedItems` / `travelItems`) and noted on the queue item. | Missing items re-read every second |
| Own | Quest Lab takes sole driver ownership (see below). | Previous owner must verify it stopped, else `DRIVER_BUSY` |
| Close popup | A quest-completion scroll is closed (Escape, then its own Close widget; never a click in the screen centre). | Widget group 153 gone |
| Record | Any previous recording is stopped and a fresh one started. A recorder failure is noted and **never** stops the queue. | `recorder.isRecording()` |
| Select | The exact quest is selected in Quest Helper. | Quest Helper reports that quest selected |
| Autopilot | Quest Helper's autopilot is switched on. | Config proxy Quest Helper reads **and** its loop running |
| Start check | Progress, movement, animation or dialogue must appear within 45 s. | Watchdog sample |
| Monitor | Every second: completion, safety, stalls, loops. | See below |
| Recover | A bounded ladder of recovery actions per blocker. | Outcome plus later real progress |
| Complete | `FINISHED` observed twice; autopilot off and verified idle; popup closed; recording stopped; report written. | Two consecutive live reads |
| Next | The next quest starts immediately. | - |

## Queue and persistence

The queue is a journal at `bens-quest-lab/agent/quest-queue.json` (history in `quest-queue-history.jsonl`). Every change is written atomically before it takes effect.

* It keeps running if the MCP connection drops or ChatGPT stops asking. Nothing depends on polling.
* After a client restart, in-flight quests become `RECONCILE`: the live journal is read first. A finished quest is verified and closed; an unfinished one is re-selected from live state. **No input is replayed.** By default the queue stays paused after a restart (`supervisorAutoResume`); resume with `quest_queue_resume` or turn the setting on.
* The same `requestId` returns the existing queue. A quest cannot be queued twice. Completed quests are never run again.
* A queue is pinned to the character that started it. A different character, a logout, revoked permissions or an emergency stop pauses it; nothing is done on another character.

States: queue `IDLE, RUNNING, PAUSED, ATTENTION, STOPPED, FINISHED`; item `PENDING, PREPARING, STARTING, RUNNING, RECOVERING, NEEDS_AI, COMPLETING, RECONCILE, COMPLETED, SKIPPED, BLOCKED, FAILED`.

## Choosing quests

`quest_queue_start` accepts explicit `quests[]` **or** an objective, e.g. `{count:5, difficulty:"novice", combat:"avoid", prioritiseNearby:true}`. `quest_suggest` shows the ranking as a dry run. Selection uses only live data: quest journal state, Quest Helper difficulty and requirements, wiki foes/length/start tile, history (reliability, known blockers), distance from the current position and prerequisites (pulled in first). Sheep Herder and Pandemonium are never selected (known not to complete).

## One driver at a time

`QuestLabDriverOwner` makes sure only one thing issues game input: `QUEST_HELPER_AUTOPILOT`, `GUIDED`, `AI_INTERVENTION`, `MANUAL`, `RECOVERY`, `EMERGENCY_STOP` (or `IDLE`). A hand-over quiesces the current owner and verifies it stopped: the autopilot switch is off **and** Quest Helper has no iteration in flight, queued jobs and the guided run are cancelled. If that cannot be verified the request is refused with `DRIVER_BUSY`. Owners hold a lease (120 s) that they renew, so a crashed supervisor can never leave a permanent `DRIVER_BUSY`. Emergency stop is absorbing: it needs a plugin restart after you have checked the game.

While a queue is active, ordinary action tools (`act_npc`, `walk_to`, ...) answer `DRIVER_BUSY`. Use `quest_supervisor_take_control` first.

## Stall and loop detection

The watchdog samples position, movement, animation, interaction target, inventory, equipment, dialogue text, open interfaces, quest stage, Quest Helper step, autopilot state, HP, combat and missing items.

Legitimate waiting is not a stall: walking while the distance to the step tile shrinks, animations, cutscenes, open interfaces that keep changing, dialogue that keeps producing new text. Detected kinds, each with structured evidence:

| Kind | Meaning |
|---|---|
| `AUTOPILOT_BLOCKED` | Quest Helper switched itself off; its stop reason is returned |
| `AUTOPILOT_IDLE` | Switch on but its loop is not running |
| `DIALOGUE_LOOP` | The same dialogue re-opened 4+ times with no progress |
| `INTERACTION_LOOP` | The same target re-engaged 8+ times |
| `POSITION_OSCILLATION` | 8+ moves across at most 4 tiles |
| `INTERFACE_LOOP` | A popup opened 5+ times |
| `MISSING_ITEMS` | Required items missing and nothing fetching them for 30 s |
| `UNREACHABLE` | Walker reports no route, or moving without getting closer for 45 s |
| `STALE_OBJECTIVE` | No Quest Helper objective is selected |
| `WRONG_FLOOR` | The step is on another plane and the player has been standing still on this one for 30 s: a transition is needed |
| `NO_PROGRESS` | No quest, inventory, position or dialogue progress for 90 s |
| `DANGER` | Hardcore safety says the situation is unsafe and must be left |

## Recovery

Each kind has a short ladder, for example `DIALOGUE_LOOP`: `CHOOSE_DIALOGUE`, `DISMISS_DIALOGUE`, `CLOSE_INTERFACES`, `RESELECT_QUEST`; `WRONG_FLOOR`: `TAKE_STAIRS`, `OPEN_NEAREST_DOOR`, `WALK_TO_STEP`, `RESELECT_QUEST`; `DANGER`: `RETREAT`, `REENABLE_AUTOPILOT`. Rules:

1. The autopilot is stopped and verified idle before any recovery action (recovery ownership).
2. One rung per detection. The result is the *execution* outcome; a rung only counts as **resolved** when real progress follows. "Nothing stalled yet" is not evidence.
3. A rung that ends `UNCERTAIN` is **never repeated**; the blocker is re-checked and, if it recurs, escalated.
4. A blocker may be detected at most 3 times and a quest uses at most 15 recovery actions.
5. When the ladder is exhausted the quest becomes `NEEDS_AI`, the autopilot is off, and the queue is in `ATTENTION`.

Actions: `REENABLE_AUTOPILOT`, `RESELECT_QUEST`, `CLOSE_INTERFACES`, `CHOOSE_DIALOGUE`, `DISMISS_DIALOGUE`, `CLOSE_BANK_OR_SHOP`, `OPEN_NEAREST_DOOR`, `TAKE_STAIRS`, `WALK_TO_STEP`, `RETREAT`, `FETCH_MISSING_ITEMS`, `RESTART_QUEST_HELPER` (last resort).

If nobody answers within `aiWaitSeconds` (default 600) and `continueOnRecoverableBlocker` is on, the quest is marked `BLOCKED` and the queue moves on; retry it later with `quest_queue_retry`.

## Navigation

`nav_diagnostics` returns the evidence a failed route needs: player and step tiles, the plane delta, every nearby door/gate/stairs/ladder/cave/portal with the menu option that moves you, transitions already proven impossible, the walker's own status, and a note explaining the next move.

* An objective on another plane is a **transition** problem, not a walk: `TAKE_STAIRS` picks the nearest stairs/ladder/cave/portal whose direction reduces the plane gap (`Climb-up` for a step above, `Climb-down` below), using the object's real menu actions, never a guessed one.
* `OPEN_NEAREST_DOOR` opens the nearest door, gate or curtain on the current plane; it no longer assumes a specific option name.
* An object that failed for this step is remembered and never chosen again, so the ladder moves to the next transition instead of retrying an impossible route.
* `WRONG_FLOOR` fires only after 30 s of standing still on the wrong plane, so walking to stairs is not mistaken for being stuck.

## Dialogue

`dialogue_advice` answers "what now?" and says where the answer came from:

1. **Quest Helper's own recommended choice** for the current step.
2. A **unique** option match from the quest's cached wiki transcript when Quest Helper has no choice.
3. Otherwise **`GIVE_UP`**: the exact on-screen options are returned and the blocker is escalated. Quest Lab never clicks an option it cannot match.

Ordinary pages are continued; a page that keeps coming back without a quest-stage change is treated as a loop and closed; banker/shopkeeper filler is recognised as unrelated and closed when the step wants no dialogue. Conversation completion is explicitly not quest completion: only the live quest state decides that.

## AI intervention

1. `quest_supervisor_status` says `aiInterventionRequired:true` and gives `recommendedNextAction`.
2. `quest_supervisor_blockers` returns the kind, evidence, actions already tried and what worked before.
3. `quest_supervisor_take_control`: the autopilot is switched off and verified. The supervisor now does nothing.
4. Fix it with ordinary tools (bank, walk, dialogue, ...). `quest_supervisor_recover {action}` runs one named rung.
5. `quest_supervisor_release_control {resume:true}`: the quest is re-selected, the autopilot restarted, the queue continues.

Routine recovery needs no further confirmation once the objective is authorised.

## Hardcore safety

Account type is read from the game (varbit), never from a label.

* Default is Novice, non-combat quests. Foes come from the wiki (`level N`); a foe with no parseable level counts as unsafe, and missing wiki data counts as not-known-safe.
* HP below 55 % with food: eat. Critical HP with no food: stop (or retreat if a usable escape exists). Fighting with no food: retreat. The Wilderness always stops the queue, on every account type.
* Escape items are classified by kind. A teleport tab/jewellery is **not** an escape crystal and is not usable above level 20 Wilderness; the crystal is never substituted for a teleport.
* The Grand Exchange and trading are not assumed available on ironman-family accounts.
* **Retreat is real, and ordered:** eat when there is food; otherwise use an escape item that actually works here (a crystal is still not a teleport tab); otherwise walk 14 tiles directly away from the aggressor. The autopilot stays off until the danger has passed, and if none of those is possible the queue escalates instead of improvising.
* Bank PINs are never handled.

## Reports and knowledge

After each verified completion `reports/<time>-<quest>.json` and `.md` are written (quest, account, character, timestamps, duration, stages, completion evidence, actions, travel, supplies consumed, failed interactions, dialogue loops, navigation delay, blockers, recovery attempts, successful strategies, root causes, recommended improvements, estimated time saving, recording path). `quest_optimization_report` returns them. A recorder or report failure never stops the queue.

`agent/knowledge.jsonl` keeps blockers, recoveries and outcomes stamped with the plugin version. `knowledge_search` searches it. It informs ranking, known-blocker warnings and which recovery worked before; it is **never replayed** as a script.

## Operating principles

* Continue authorised quest execution through routine recoverable blockers.
* Do not stop after writing a report or notes.
* Close the quest completion interface before starting another quest.
* Consult live Quest Helper state and the cached wiki; learn from earlier runs.
* Verify account identity before acting and the outcome after acting.
* Never repeat an uncertain action. Maintain food and escape supplies on Hardcore.
* Escalate genuine blockers. Never handle bank PINs.

## Troubleshooting

| Symptom | Cause / fix |
|---|---|
| `DRIVER_BUSY` on an action tool | A queue or recovery owns input: `quest_supervisor_take_control` |
| Queue `PAUSED`: `ACCOUNT_MISMATCH` | Another character is logged in; log back in or rebind deliberately |
| Queue `PAUSED`: `PERMISSION_DENIED` | *Bridge/MCP may act in game* (and, via ChatGPT, *ChatGPT may request actions*) must be on |
| `AUTOPILOT_START_FAILED` | Quest Helper is off, no quest selected, or its loop is not running: check `autopilot_status` |
| `QH_SELECT_FAILED` | The quest is already finished, unknown, or Quest Helper is off |
| `MISSING_ITEMS` escalation | Bank the items (ironman-family) or check coins; then take control and release |
| Queue stays paused after restart | `supervisorAutoResume` is off; `quest_queue_resume` |
| Two watchdogs fight | Disable the *Quest Helper Watchdog* plugin while using the queue (start warns about it) |

## Limitations

* Not run live for five consecutive quests; thresholds (stall 90 s, wrong floor 30 s, loop counts) are defaults that need field tuning.
* Quest Helper's own coverage is the ceiling: steps it cannot do (some minigames, puzzles, the Children of the Sun mark/unmark step) escalate. The dialogue advisor answers from Quest Helper or the cached wiki; it does not read or translate an option neither source knows, and it refuses rather than guessing.
* Doors and stairs are chosen by kind, direction and distance, not by pathfinding through a corridor. `nav_diagnostics` is the first thing to read when a route fails.
* Retreat walks in a straight line away from the aggressor; it does not plan a safe route to a bank or a teleport hub.
* The completion-popup close uses Escape then a Close widget in group 153; if a future client changes that group the close step reports failure and moves on after three tries.
* Missing-item sourcing relies on Quest Helper's bank/shop/GE handling; on ironman-family accounts items that only exist in the world are fetched by Quest Helper itself or escalated.
* Recoveries `OPEN_NEAREST_DOOR`, `TAKE_STAIRS`, `CHOOSE_DIALOGUE` and `WALK_TO_STEP` depend on Quest Lab's existing job/walker machinery and inherit its limits.
