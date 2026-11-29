# FemMobs project handoff

## Goal

FemMobs adds custom mobs and bosses to the server and runs them as **server events**: invasions and boss battles that spawn around an admin (or, when enabled, at random spots near 0 0 on a schedule), are announced server-wide, and clean up after themselves. It also has a custom trader builder. It started from the Forsaken arena mobs in `C:\Users\texme\Documents\github\FemItems\arena-mobs-handoff.md`; the fixed-spot arena waves were removed in 2.0.0 in favour of events.

**Loot is not FemMobs' job.** FemMobs puts scoreboard tags on its mobs (`forsaken.<profile>`, plus `femmobs.event.<event>` on event mobs); the separate FemItems plugin matches those tags in its drop rules. The server's FemItems config holds the boss drops (custom weapons like `custom:molten_mace` exist only in the server's FemItems content pack, so they can't go in FemItems' bundled defaults). The Champion's Blade drop uses `enchants:`, which needs FemItems 2.9.0 or newer.

## Project and runtime

- Kotlin JVM plugin, built against Paper API `26.3.build.230-stable` (pinned to match the server; build 258 added APIs such as `Mob.setPersistenceRequired` that crash on 230 with `NoSuchMethodError`, so bump the pin only after the server updates).
- Java toolchain 25. `paper-plugin.yml` with `api-version: '26.3'` and `folia-supported: true`.
- Folia-safe scheduling throughout: region schedulers for spawning, entity schedulers for boss behavior and per-player work, the global region scheduler for event timing.
- Install updates with a full server restart. PlugManX unload/load/reload kept running the old classes of this Paper plugin.
- GitHub Actions (`.github/workflows/build.yml`) builds every push and publishes a release `v<version>` with the jar when `version` in `build.gradle.kts` changes on `main`.

## Files

- `build.gradle.kts`, `build-plugin.bat` (Windows: `clean build` with the local Java 25 JDK, output `build/libs/FemMobs-2.1.0.jar`), `.github/workflows/build.yml`.
- `src/main/resources/config.yml` (config version 12; version 12 adds `structures` and `mob-stacking`, comments included): `max-mobs-per-wave` (cap per event or free spawn; key name kept for old configs), `spawn-menu.distance`, `mobs` (profiles including bosses and minions), `max-event-radius`, `no-spawn-zones` (X/Z boxes plus a buffer where event mobs never spawn; default: spawn -100..100 in `world`, buffer 16), `events`, `event-schedule` (disabled by default). Existing configs upgrade themselves on load; each upgrade only fills in missing entries or replaces values still at their old defaults, and logs what it changed. Version 11 raises boss melee and ability damage by about 10-15%. Version 10 deletes the old `arenas` section, adds `no-spawn-zones`, and cuts default time warnings to `[60]`. Version 11 raises boss melee and ability damage by about 10-15%.
- `MobProfile.kt`: profile parsing and applying entity settings, attributes, gear (trims, dyed leather, blocks as helmets), enchantments, effects, xp, slime size, glow color.
- `Bosses.kt`: `boss:` profile sections. Abilities (slam, fireball, aura, summon, teleport, lightning, empower) with cooldowns, health thresholds, effects/fire/freeze and particles; particle trails; per-boss health bar; death announcement; colored glow via scoreboard teams (white on Folia). Profile mobs carry `femmobs.profile.<key>` so bosses re-attach when their chunk loads.
- `Events.kt`: event templates (`events.<key>`), difficulty tiers (easy/medium/hard/boss), weighted or exact rosters, fixed or keep-population modes, async-chunk ground spawning around a center (skipping no-spawn zones; a manual start fully inside a zone is refused, scheduled centers keep their whole radius clear), compact announcements (each starts with the colored `[Easy]`/`[Medium]`/`[Hard]`/`[☠ Boss]` label; the end is one line with leaderboard, rewards and drop-cleanup parts appended), event boss bar, kill leaderboard, participation rewards (console commands, only when won with 2+ players), drop cleanup after the event, and the automatic schedule (random spot 200-500 blocks from 0 0, weighted chances, 3+ players, next start saved in `schedule.yml`).
- `Structures.kt` (2.1.0, `test-server` branch): structure respawns. Every check, each online player's chunk is looked up with `World.getStructures` (cached per chunk); inside a configured structure's pieces, mobs spawn in waves on floors in its rooms (only in loaded chunks the current region owns), non-persistent and tagged `femmobs.structure(.<type>)`. Cleared after `clear-percent` kills, then a cooldown saved in `structures.yml`; one "recently cleared" message per player per cooldown. Empty structures despawn their mobs. Caps: per structure, server-wide, per check, min TPS.
- `Stacker.kt` (2.1.0): mob stacking for natural, spawner and structure mobs only (never events, bosses, named/tamed/leashed). Count in PDC `femmobs:stack`, source in `femmobs:stack_source`; merge on `CreatureSpawnEvent` (cancels the new mob) and a periodic sweep near players; on death the rest of the stack respawns in place and structure tracking moves to it (`StructureFeature.onDeath/onMerged`).
- Toggles (`/femmobs structures toggle [type]`, `/femmobs stacking toggle`, GUI World mobs) go through `FemMobsPlugin.setConfigValue`: set, reload settings, save config.yml, without stopping events.
- `TraderFeature.kt` / `Trader.kt`: `/femmobs trader` chat builder for villagers and wandering traders (items taken from the player's hand), saved to `traders.yml` (items as base64 of Paper's `serializeAsBytes`); tagged traders never change job or gain trades. `create` still logs temporary `[trader]` diagnostic lines until the builder is confirmed working in-game.
- `ChatMessages.kt` + `src/main/resources/messages.yml`: every player-facing message (prefix, difficulty labels, event announcements, boss bar, default boss kill line), created in the data folder on first start and reloaded with `/femmobs reload`. Start, warning and end lines always get the difficulty label (`ChatMessages.labeled`), even when a custom text omits `<difficulty>`. Per-event `messages:` in config.yml override single entries.
- `Menu.kt`, `Msg.kt`: GUI and chat styling shared with FemItems (`[FemMobs]` pink-to-lavender prefix, success/error/muted colors, clickable `▸ /command — description` lines, "FemMobs • …" menu titles).
- `FemMobsPlugin.kt`: lifecycle, `/femmobs` commands, config loading and upgrades, the GUI (Events, Spawn mobs, Traders), free spawning in front of a player, death/removal hooks (XP, events, bosses), and orphan cleanup on chunk load plus a sweep near players after enable.
- `README.md`: admin usage and the full config reference.

## Usage

1. Install the jar in `plugins/` and restart. Grant `femmobs.admin` with LuckPerms (`/lp group admins permission set femmobs.admin true`); it defaults to false. The server console can always run `/femmobs`.
2. `/femmobs gui`: **Events** (pick one, pick a radius, it starts around you), **Spawn mobs** (any profile or boss in front of you), **Traders**.
3. `/femmobs event start <event> <radius>`, `/femmobs event stop [event]`, `/femmobs event list`, `/femmobs event schedule [now]`, `/femmobs spawn <mob> [amount]`, `/femmobs trader …`, `/femmobs status`, `/femmobs cleanup`, `/femmobs reload`.
4. Automatic events: set `event-schedule.enabled: true` and `/femmobs reload` (60 ± 10 minutes by default).

## Bundled content

- Regular mobs: grunt, archer, ravager, dreadbound (an elite that leads the hard Dreadbound Assault).
- Named bosses, each with a 15-minute battle event and a 12% custom weapon drop in FemItems: Forsaken Champion (Champion's Blade), Molten Warden (Molten Mace), Cosmic Wraith (Cosmic Sword), Hollow Reaper (Reaper's Scythe), Frost Jarl (Frost Axe), Storm Ronin (Storm Katana), Venom Stalker (Poison Dagger). Minions: forsaken_guard, molten_spawn, cosmic_shade, lost_soul, frost_wisp, venom_spider.
- Events by tier: easy (grunt_invasion, archer_invasion), medium (ravager_invasion, invasion), hard (dreadbound_battle), boss (the 7 battles).

## Follow-up

- 2.1.0 is on the `test-server` branch only. Tested headless on the local test server: config upgrade from version 11 (with comments), commands, toggles, reload. Not yet seen with a player: structure detection and spawning, the three structure messages, stacking at spawners and natural spawns, stack deaths. Merge into `main` after an in-game test.

- Not yet seen in a real fight: boss abilities, participation rewards (need 2 players), the GUI menus, and the trader builder (`/femmobs trader create test`; then remove the `[trader]` log lines).
- Boss balance (config version 14): tuned so a player in Protection IV netherite with Sharpness V needs about 40 s per boss solo (about 31 s with Smite V). Champion and Molten Warden wear dyed leather instead of netherite (real netherite made them 4x tougher), the Champion lost Resistance, the Frost Jarl has 4 armor. `smite-resistance: 0.5` on every boss and the Dreadbound cancels half of Smite's bonus (`FemMobsPlugin.onSmiteHit`); all bosses are undead.
- Playtest balance; abilities, escorts and chances are one-line config changes.
- Not tested with players: a full end-of-event line (leaderboard, rewards) and the manual-start no-spawn-zone messages.
- Open ideas: skip Lands claims when picking scheduled spots (needs the Lands API); glow colors (Hollow Reaper dark gray is hard to see at night; Champion and Molten Warden are both gold).
- Reward commands run from the console; with `broadcast-console-to-ops=true` in server.properties, ops see their output in chat.
