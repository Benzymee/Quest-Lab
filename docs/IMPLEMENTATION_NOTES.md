# Quest Lab implementation notes

## Architecture

Quest Lab is split into focused components so a failure in one area does not silently become a successful quest action:

- **Driver ownership** prevents multiple controllers from issuing game input at once.
- **Supervisor and queue** persist objectives, reconcile state after restart, and require verified completion.
- **Watchdog** distinguishes normal waiting from stalls, repeated dialogue, interface loops, oscillating navigation, and wrong-floor states.
- **Recovery ladder** tries bounded, named recovery actions. An uncertain action is not repeated indefinitely.
- **Navigation** classifies objects and selects plane-aware transitions while remembering failed transitions.
- **Dialogue** prefers exact live Quest Helper choices, then unique guide evidence; it refuses to guess.
- **Safety** gates combat, spending, dangerous areas, account identity, emergency stop, food, and escape behavior.
- **Knowledge and reports** record outcomes without storing credentials or private chat.

## Verification rules

An action being dispatched is not the same as an action succeeding. The plugin observes the client after an action and returns one of:

- `DONE`: the expected effect was observed.
- `UNCONFIRMED`: input may have been sent, but the result is not proven.
- `FAILED`: the action could not be performed or a required precondition was missing.
- `BLOCKED`: continuing would be unsafe or require human intervention.

Quest completion is only accepted when the live quest state reports completion and the queue item is marked verified.

## Wiki/RAG integration

`wiki_search` uses the configured online search worker. The default worker is the read-only service for the Offline OSRS Wiki RAG project. The search request contains only the search text; game state, account identity, credentials, and tokens are not sent to it.

The plugin can retain downloaded responses for restart and performance, but cached data is not treated as a credential store or an account record.

## Testing guidance

The most useful tests cover:

- Driver ownership and emergency-stop behavior
- Restart reconciliation without replaying uncertain input
- Dialogue matching and refusal to guess
- `Pick-lock`, object, NPC, item-on-NPC, and item-on-object actions
- Watchdog and recovery termination
- Account mismatch and permission refusal
- Token non-disclosure in HTTP/MCP responses
- Queue completion requiring observed verification

When the complete Microbot-Hub contains unrelated broken plugins, validate Quest Lab with the per-plugin Gradle task instead of treating an unrelated compilation failure as a Quest Lab failure.
