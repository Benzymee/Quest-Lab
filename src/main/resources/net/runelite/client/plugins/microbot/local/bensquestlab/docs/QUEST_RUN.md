# Persistent quest jobs (1.11.0)

`quest_run` starts a server-owned quest job and returns immediately. The existing
Quest Lab scheduler continues supported Quest Helper guided steps between MCP
calls. ChatGPT need not submit every individual click.

## Automation-first operating contract (1.11.1)

Full automation and fast, efficient quest completion is the product goal. The MCP
initialization instructions, `play_quest` prompt, `quest_run` description and
`capabilities.automation` all express the same contract: after the user authorizes
an objective, handle routine supported steps without repeated per-click approval.
Prepare ordinary supplies with verified existing tools, prefer the persistent
runner, and monitor progress without tight polling. If blocked, stop the driver,
inspect evidence and resolve known routine blockers using supported tools rather
than automatically handing all work back to the user. A fresh run may follow
verified recovery; uncertain actions must never be blindly restarted.

This guidance changes the agent's operating approach; it does not implement new
quest strategies or grant permissions. Server limits and client-side approvals
still apply. Unsupported steps remain real blockers and must be reported honestly.

```json
{"name":"quest_run","arguments":{"account":"main","quest":"Cook's Assistant","requestId":"cooks-attempt-1"}}
{"name":"quest_status","arguments":{"account":"main","id":"quest-<returned UUID>"}}
{"name":"quest_stop","arguments":{"account":"main","id":"quest-<returned UUID>"}}
```

These are MCP `tools/call` params. `quest` must be the exact display name in Quest
Helper. For the combined router, `account` is mandatory on every call. A direct
endpoint permits it as an explicit account safety check. `id` is optional on the
status and stop controls (defaults to current/latest). Quest IDs are separate from
individual action job IDs: use `quest_status`, not `action_wait` or `job_status`.

## State and persistence

- `QUEUED`: recorded durably; not yet dispatched.
- `RUNNING`: server scheduler owns execution; polling is optional for execution.
- `COMPLETED`: only after the game reports this quest's state as `FINISHED`;
  only this state has `verified: true`.
- `BLOCKED`: missing supplies, unsupported step, unknown dialogue, uncertain
  outcome, changed identity/interface, lost permission, or stalled progress.
- `STOPPED`: explicitly cancelled. Already-dispatched input cannot be undone.
- `FAILED`: driver exception or stopped without observed completion.
- `INTERRUPTED`: shutdown/restart/emergency stop. No automatic replay or resume.

The latest job, ID, character, stage, step, action count and timestamps are saved
atomically in `<account data folder>/agent/quest-run.json`. A restart converts
in-flight work to `INTERRUPTED` and never restarts it automatically. Only the
latest job is retained. A corrupt/unwritable journal fails closed, not silently
discarded. Do not edit a live journal.

Repeating the same active quest/identity returns its existing ID. An optional
`requestId` also deduplicates the latest terminal job across transport retries
and client restarts. After resolving a blocker, explicitly start with a **new**
requestId. There is deliberately no blind automatic retry/resume control.
Old IDs cannot stop a newer run.

## Permissions and limits

Identity is pinned to the original account label and character, rechecked on each
scheduler tick (including logout). Both ChatGPT and Bridge/MCP action permission
switches and the private connector must remain enabled. A rebind does not move
an existing run to another character. Individual action tools cannot take over
while the quest job owns input. `quest_stop` remains safe without action permission.
Emergency stop and plugin shutdown interrupt the run. Quest Helper autopilot is
never started; a competing autopilot blocks the job.

This is a durable orchestrator, **not universal quest AI**. NPC actions currently
support Talk-to; purchases, banking preparation, combat, puzzles and arbitrary
widgets are not automatically planned. Bring needed supplies first. Missing
supplies or unsupported steps block instead of inventing an action. Exact
Quest Helper dialogue answers may be selected; unknown choices block. Protected
inventory blocks automated quest interactions because dialogue may consume items.
No automatic shop/GE spending or valuable trading is implemented by this runner.

Issued interactions require observed quest/step progress, the expected pickup,
or the expected dialogue transition before continuing. Generic game events alone
do not verify success. Even verified steps are not proof of quest completion.

Build/install the new plugin and restart the client to expose these tools. Refresh
the app's tools in ChatGPT afterward. No live quest has been validated by unit tests.
