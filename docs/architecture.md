# FemMobs architecture

[Back to the README](../README.md) · [Contributing](../CONTRIBUTING.md) · [How the Fem plugins fit together](https://github.com/Femboy-Hangout/FemItems/blob/main/docs/plugin-ecosystem.md)

A map of the code for developers. All source is in `src/main/kotlin/dev/femmobs/`, one package.

## The big picture

`FemMobsPlugin` reads `config.yml` and the content folders `mobs/` and `events/` (`ContentFolder` in `ContentFolders.kt`) into an immutable `Settings` snapshot and owns one object per feature. Each feature keeps its own state and schedules its own tasks; the plugin class registers the listeners and forwards events to them.

```text
FemMobsPlugin ── Settings (@Volatile snapshot of config.yml + mobs/ + events/ + messages.yml)
   ├─ EventFeature      Events.kt         server events, schedule, rewards, drop clean-up
   ├─ BossFeature       Bosses.kt         boss abilities, health bars, summon waves, minions
   ├─ BossLootFeature   BossLoot.kt       who gets boss loot, shared platinum, no building near bosses
   ├─ FightRecorder     FightReports.kt   anonymous fight reports, /femmobs fights
   ├─ StructureFeature  Structures.kt     structure respawns
   ├─ StackFeature      Stacker.kt        mob stacking
   ├─ SpawnerFeature    Spawners.kt       FemItems' mob spawners spawn FemMobs mobs
   ├─ TraderFeature     TraderFeature.kt  /villager builder (Trader.kt: data and traders.yml)
   ├─ NpcFeature        NpcFeature.kt     packet NPCs (Npc.kt: data and npcs.yml; NpcPackets.kt: the packet entity;
   │                                       Skins.kt: MineSkin uploads; NpcDebug.kt: what
   │                                       /npc debug reports), QuestBridge to FemQuests, Bedrock ready cues
   ├─ NpcProtection     NpcProtection.kt  protected blocks around NPCs (NpcZones: immutable, rebuilt by NpcFeature)
   ├─ InstanceFeature   Instances.kt      arenas, dungeons and mazes in temporary worlds (InstanceLayouts.kt: the
   │                                       generators; MultiverseWorlds.kt: optional Multiverse-Core worlds)
   ├─ DialogFeature     Dialogs.kt        dialogs, conversations, memory flags
   └─ SimulationFeature Simulation.kt     /femmobs simulate balance tests
```

Shared pieces: `MobProfile.kt` (a mob profile and how it's applied to an entity, including custom looks), `AbilitySteps.kt` (`do:` steps of boss abilities: parsed with server lookups injectable for tests, run by `BossFeature.runSteps` as `AbilityType.CUSTOM`; the seven preset types are unchanged), `Tuning.kt` (`advanced:` in config.yml: distances and limits, one `@Volatile` snapshot replaced on reload; the old constants are getters on it), `Texts.kt` (`messages.yml`: one snapshot of the server's copy and the jar's, looked up by key), `ChatMessages.kt` (the event and boss texts from it), `Msg.kt` (chat formatting), `Menu.kt` (chest menus with click handlers), `BedrockForms.kt` (optional Geyser-Spigot + Floodgate detection and Cumulus form builders, isolated so neither bridge is required at runtime; a form that throws while being built falls back to the chest menu, and `BedrockForms.usable()` sends the admin menus to their chest versions when Cumulus can't be reached), `BedrockAdminForms.kt` (Bedrock forms for `/femmobs gui` and the `/villager` trader builder).

The proxy half is its own source set, `src/proxy/java` (Java, without Paper): `FemMobsProxy` is the Velocity plugin, `NetworkStatus` the message it sends on `femmobs:servers`, which `NpcFeature` reads for NPCs with a `server`. Both end up in the one jar, next to `velocity-plugin.json`.

## Threads (Folia)

| What | Runs on |
| --- | --- |
| Event ticks, the event schedule, structure checks, stacking sweeps | the global region scheduler, which then hops to each location's region to spawn |
| Each boss's abilities | that boss's entity scheduler (follows it across regions) |
| Each player's NPC view (sending and turning NPCs) | that player's entity scheduler |
| Instance runs: lobbies, ticks, placing a run's blocks (a few ms per tick, `BUILD_BUDGET_NANOS`) | the global region scheduler (instances are Paper-only) |
| Instance layout generation, chunk loading for a new run | async (`getChunkAtAsync`), then back to the global region scheduler |
| Skin uploads, file writes | async |

Shared maps are `ConcurrentHashMap`; settings are swapped whole on reload.

## Mob identity

Everything about a mob is on the entity, so it survives restarts and chunk unloads:

- **FemItems mob spawners:** `SpawnerFeature` reads PDC `femitems:spawner_mob` (a mob id) on the spawner block, and FemItems calls `femItemsSpawnerMobs()` on `FemMobsPlugin` by reflection (keep the name and signature).
- **Scoreboard tags:** the profile's `scoreboard-tags` (`forsaken.<profile>`, which FemItems matches), `femmobs.spawned`, `femmobs.event.<event>`, `femmobs_<run id>` (which event run owns it), `femmobs.minion`, `femmobs.structure`, `femmobs.structure.<type>`, `femmobs.trader`.
- **PDC:** `femmobs:loot_winner` on a dying boss, `femmobs:stack` / `stack_source` on stacked mobs, and others per feature.

Event mobs whose run no longer exists are "orphans" and get removed on chunk load (`isOrphan`).

## Mob death and damage

The death handlers in `FemMobsPlugin` run at different priorities on purpose, around FemItems and FemEnchants. The order and the reasons are in [How the Fem plugins fit together](https://github.com/Femboy-Hangout/FemItems/blob/main/docs/plugin-ecosystem.md#mob-death-who-does-what-in-order). Don't change a priority without reading that.

Damage handlers record fight stats, keep FemMobs mobs from hurting each other or non-players, apply Smite to bosses, scale boss damage taken with the number of players, and block building near bosses.

## Config upgrades

`config.yml` has `config-version` (now `CONFIG_VERSION` in `FemMobsPlugin`'s companion). On load, `migrateConfigIfNeeded` runs one block per version the server's file is behind:

- Settings vs content: `config.yml` holds settings only. Mob profiles and events are content in `mobs/` and `events/` (`ContentFolder`): written from the jar on the first start (folder missing), then used as they are. Nothing re-adds bundled content to an existing folder, so a server can replace it all (see [Configuration](configuration.md)). Version 41 (`FOLDERS_VERSION`) moved the old `mobs:`/`events:` sections into the folders (`ContentFolder.importFrom`); the older blocks, including `addVersion5Content` which copied missing bundled mobs and events, only run for configs from before that (`legacy`). They see the bundled content through `loadBundledConfig`, which puts the jar's folder files back under `mobs:`/`events:`.
- `reloadConfig` detaches the jar's `config.yml` as defaults (`config.setDefaults(YamlConfiguration())`), so a key or section a server leaves out is never filled in from the bundled file. Every setting needs its default in code (`getInt(path, default)`), and `contains(path, true)` is no longer needed to tell them apart.
- New sections in `config.yml` are copied from the bundled file only when missing.
- A value is changed only while it still equals the old default, so admins' own tuning is kept. Example: the version 37 block (`BOSS_STATS_V37`).
- Every change is logged.

To change a default: edit the bundled file, bump `CONFIG_VERSION`, and add an `if (oldVersion in 1 until <new>)` block that moves old defaults to the new ones. For a mob profile or event, change it through `mobFolder.edit(id) { section -> ... }` / `eventFolder.edit(...)`, which finds the file the id is in (any file name) and does nothing when the server deleted it. Don't add new bundled mobs or events to existing servers: a server that removed content must not get it back. `edit` saves the whole file through Bukkit, which writes flow-style rows (`- { profile: grunt, weight: 60 }`) out in full; keep content upgrades rare. A name in the settings or content that doesn't exist throws `MissingContent` (not a plain `IllegalArgumentException`), and `loadSettings` leaves just that thing out with a warning (`loadWarnings`, summed up on `/femmobs reload`); other mistakes still fail the load, and at start-up FemMobs then loads without its content (`loadSettings(withoutContent = true)`).

`messages.yml` isn't upgraded; a message missing from the server's file falls back to the bundled one (`Texts.raw`, loaded once per reload by `Texts.load`, which `ChatMessages` and the instance texts read too).

**Text in code.** No sentence is hardcoded: every text is a key in `messages.yml` (staff ones under `admin.`). Send it with `Msg.text(key, "name" to value, ...)` / `sender.reply(...)` / `plugin.tellText(...)` (a prefixed line), `Msg.detailText` (a `✦` line), `Msg.commandText("/syntax", key)` (a help line; the syntax stays in code), `Texts.parse` (a Component) or `t(key, ...)` (plain words for menus, item names and Bedrock forms, which colour them in code). Values always go in as placeholders, never concatenated into the template, so they're never parsed as tags. A reply's colour comes from the wording of the jar's text for that key (`Texts.tone`), or pass `tone =` explicitly. Pass key literals, not built strings: `MessageKeysTest` finds every key the code names and fails if the bundled `messages.yml` doesn't have it; `MessageTextTest` checks a few lines still read exactly as before.

## Tests

`src/test/kotlin/dev/femmobs/` has JUnit 5 tests for the pure logic (e.g. `SharedLootTest` for the platinum split). There are no fake-player tests here: try changes on the team's test server, and use `/femmobs simulate` for balance changes. Keep logic you want to test in top-level or pure functions, like `splitShared` and `sharedPot` in `BossLoot.kt`.

## Typical changes

- **A new boss ability:** add the type to `AbilityType` and its options to `AbilitySpec` in `Bosses.kt`, parse it in the boss loader, implement it in `BossFeature`, document it in [Bosses](bosses.md).
- **A new mob or boss in the defaults:** add it to a file in `src/main/resources/mobs/` (and an event in `events/` if needed; a new file goes in `BUNDLED_MOB_FILES`/`BUNDLED_EVENT_FILES`) and add its FemItems drops rule. New servers get it on the first start; existing servers add it themselves (copy it into their `mobs/`).
- **A new setting:** read it in `loadSettings`, add it with a comment to the bundled `config.yml`, add an upgrade block if existing servers need a non-default value, document it.
