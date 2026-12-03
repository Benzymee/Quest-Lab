# Quest Lab

Quest Lab is a supervised RuneLite/Microbot plugin for quest assistance. It gives an AI or another local controller a live view of the game, plus carefully gated tools for supported actions.

It is designed to reduce repetitive manual quest input while keeping verification, permissions, and human intervention in the loop.

## What it does

- Reads quest state, location, inventory, dialogue, interfaces, NPCs, objects, and nearby items.
- Runs individual quests or an ordered quest queue that can safely resume after a restart.
- Uses Quest Helper steps when available.
- Supports walking, dialogue, NPC/object interaction, item-on-NPC, item-on-object, item-on-item, pickup, digging, equipment, banking, and other guarded actions.
- Handles interaction verbs such as `Pick-lock` when the live object exposes that option.
- Verifies observable effects and reports `UNCONFIRMED` instead of pretending an action succeeded.
- Detects stalls, repeated dialogue, interface loops, failed navigation, and lost ownership of the input driver.
- Records quest runs, reports, recovery decisions, and useful run history.
- Provides a local token-protected HTTP/MCP bridge for compatible AI clients.
- Uses the [online OSRS Wiki RAG search service](https://osrs-wiki.benzymeshcwge.site) for `wiki_search`.
- The RAG project and published wiki are maintained at [Offline-OSRS-WIKI-RAG](https://github.com/Benzymee/Offline-OSRS-WIKI-RAG).

## Important limitations

Quest Lab is not a universal quest solver. Quest Helper must provide the required quest implementation for fully guided execution. A wiki article can explain a new quest, but it cannot by itself add the game-specific step logic needed to automate that quest.

Unsupported or risky situations pause for intervention. Combat, spending, trading, bank PIN entry, dangerous areas, uncertain clicks, and account identity mismatches are deliberately guarded.

## Installation into Microbot-Hub

This repository contains the Quest Lab source package rather than a complete Microbot client checkout.

1. Check out a compatible Microbot-Hub source tree.
2. Copy the Quest Lab Java package under `src/main/java/` into the same package path in Microbot-Hub.
3. Copy the matching Quest Lab resource directory under `src/main/resources/`.
4. Copy the Quest Lab tests under `src/test/java/` if you want to run the test suite.
5. Ensure the Microbot shared packages referenced by `shared-sources.txt` are available.
6. Build the plugin using Microbot-Hub's per-plugin build task, for example:

```powershell
.\gradlew.bat BensQuestLabPluginJar `
  "-PpluginList=BensQuestLabPlugin" `
  -PmicrobotClientPath="C:\path\to\microbot-client.jar" `
  --offline
```

Runtime data and build artifacts should remain outside the repository. This includes RuneLite profiles, authentication tokens, logs, account bindings, generated reports, and local build output.

## Online wiki search

The plugin sends only the requested search text to the configured read-only search endpoint. It does not send inventory, account names, tokens, or game credentials to the wiki service.

The default endpoint is:

```text
https://osrs-wiki.benzymeshcwge.site
```

It uses the worker's `/v1/search` route. The static GitHub Pages site is the published source corpus behind that worker. See the [Offline OSRS Wiki RAG repository](https://github.com/Benzymee/Offline-OSRS-WIKI-RAG) for the corpus builder, local RAG tools, worker source, and deployment notes.

## Safety model

- Action permissions are off by default.
- The bound character is checked before game actions.
- Only one controller may own game input at a time.
- Uncertain actions are not blindly repeated.
- The plugin never enters bank PINs or stores credentials in this repository.
- AI access should remain local or use a private authenticated tunnel. Do not expose the bridge publicly.

## Development

The implementation is organized around small components:

- `QuestLabSupervisor`: queue state machine and orchestration
- `QuestLabReplayScript`: guarded action execution
- `QuestLabWatchdog`: stall and loop detection
- `QuestLabRecovery`: bounded recovery ladder
- `QuestWikiStore`: online wiki/RAG access and response cache
- `QuestLabMcp` and `QuestLabAgentBridge`: local tool interfaces
- `QuestLabSafety`: account and risk controls

Run tests from the complete Microbot-Hub checkout. If an unrelated plugin prevents a full-repository build, use the per-plugin task when validating Quest Lab changes.

## Attribution

OSRS Wiki content is redistributed under the license and attribution terms documented by the linked wiki repository. Microbot/RuneLite licensing remains governed by the upstream project and the included license file.
