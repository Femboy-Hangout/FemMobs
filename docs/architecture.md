# FemMobs architecture

[Back to the README](../README.md) · [Contributing](../CONTRIBUTING.md) · [How the Fem plugins fit together](https://github.com/Femboy-Hangout/FemItems/blob/main/docs/plugin-ecosystem.md)

A map of the code for developers. All source is in `src/main/kotlin/dev/femmobs/`, one package.

## The big picture

`FemMobsPlugin` reads `config.yml` into an immutable `Settings` snapshot and owns one object per feature. Each feature keeps its own state and schedules its own tasks; the plugin class registers the listeners and forwards events to them.

```text
FemMobsPlugin ── Settings (@Volatile snapshot of config.yml + messages.yml)
   ├─ EventFeature      Events.kt         server events, schedule, rewards, drop clean-up
   ├─ BossFeature       Bosses.kt         boss abilities, health bars, summon waves, minions
   ├─ BossLootFeature   BossLoot.kt       who gets boss loot, shared platinum, no building near bosses
   ├─ FightRecorder     FightReports.kt   anonymous fight reports, /femmobs fights
   ├─ StructureFeature  Structures.kt     structure respawns
   ├─ StackFeature      Stacker.kt        mob stacking
   ├─ TraderFeature     TraderFeature.kt  /villager builder (Trader.kt: data and traders.yml)
   ├─ NpcFeature        NpcFeature.kt     packet NPCs (Npc.kt: data and npcs.yml; NpcPackets.kt: the packet entity;
   │                                       Skins.kt: MineSkin uploads), QuestBridge to FemQuests, Bedrock ready cues
   ├─ InstanceFeature   Instances.kt      arenas, dungeons and mazes in temporary worlds (InstanceLayouts.kt: the
   │                                       generators; MultiverseWorlds.kt: optional Multiverse-Core worlds)
   ├─ DialogFeature     Dialogs.kt        dialogs, conversations, memory flags
   └─ SimulationFeature Simulation.kt     /femmobs simulate balance tests
```

Shared pieces: `MobProfile.kt` (a mob profile and how it's applied to an entity, including custom looks), `ChatMessages.kt` (`messages.yml`), `Msg.kt` (chat formatting), `Menu.kt` (chest menus with click handlers), `BedrockForms.kt` (optional Geyser-Spigot + Floodgate detection and Cumulus form builders, isolated so neither bridge is required at runtime; a form that throws while being built falls back to the chest menu, and `BedrockForms.usable()` sends the admin menus to their chest versions when Cumulus can't be reached), `BedrockAdminForms.kt` (Bedrock forms for `/femmobs gui` and the `/villager` trader builder).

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

- **Scoreboard tags:** the profile's `scoreboard-tags` (`forsaken.<profile>`, which FemItems matches), `femmobs.spawned`, `femmobs.event.<event>`, `femmobs_<run id>` (which event run owns it), `femmobs.minion`, `femmobs.structure`, `femmobs.structure.<type>`, `femmobs.trader`.
- **PDC:** `femmobs:loot_winner` on a dying boss, `femmobs:stack` / `stack_source` on stacked mobs, and others per feature.

Event mobs whose run no longer exists are "orphans" and get removed on chunk load (`isOrphan`).

## Mob death and damage

The death handlers in `FemMobsPlugin` run at different priorities on purpose, around FemItems and FemEnchants. The order and the reasons are in [How the Fem plugins fit together](https://github.com/Femboy-Hangout/FemItems/blob/main/docs/plugin-ecosystem.md#mob-death-who-does-what-in-order). Don't change a priority without reading that.

Damage handlers record fight stats, keep FemMobs mobs from hurting each other or non-players, apply Smite to bosses, scale boss damage taken with the number of players, and block building near bosses.

## Config upgrades

`config.yml` has `config-version` (now `CONFIG_VERSION` in `FemMobsPlugin`'s companion). On load, `migrateConfigIfNeeded` runs one block per version the server's file is behind:

- New mobs, events and sections are copied from the bundled `config.yml` only when missing.
- A value is changed only while it still equals the old default, so admins' own tuning is kept. Example: the version 37 block (`BOSS_STATS_V37`).
- Every change is logged.

To change a default: edit the bundled `config.yml`, bump `CONFIG_VERSION`, and add an `if (oldVersion in 1 until <new>)` block that moves old defaults to the new ones.

`messages.yml` isn't upgraded; a message missing from the server's file falls back to the bundled one (`ChatMessages.load`).

## Tests

`src/test/kotlin/dev/femmobs/` has JUnit 5 tests for the pure logic (e.g. `SharedLootTest` for the platinum split). There are no fake-player tests here: try changes on the team's test server, and use `/femmobs simulate` for balance changes. Keep logic you want to test in top-level or pure functions, like `splitShared` and `sharedPot` in `BossLoot.kt`.

## Typical changes

- **A new boss ability:** add the type to `AbilityType` and its options to `AbilitySpec` in `Bosses.kt`, parse it in the boss loader, implement it in `BossFeature`, document it in [Bosses](bosses.md).
- **A new mob or boss in the defaults:** add it to the bundled `config.yml` (and an event if needed), bump `CONFIG_VERSION` so existing servers get it, and add its FemItems drops rule.
- **A new setting:** read it in `loadSettings`, add it with a comment to the bundled `config.yml`, add an upgrade block if existing servers need a non-default value, document it.
