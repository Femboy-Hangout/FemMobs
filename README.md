# FemMobs

FemMobs is a Paper and Folia 26.3 and 26.4 plugin (Kotlin, Java 25) for custom mobs, bosses and NPCs. It covers:

- **Mob profiles**: custom mobs with their own stats, gear, effects and looks.
- **Bosses**: abilities, minion waves, health bars, fight reports, and loot that goes to the player who did the most damage.
- **Server events**: invasions and boss battles around a spot, started by hand or on a schedule (scheduled bosses open a boss arena players can join). Each has announcements, a boss bar, a leaderboard and rewards.
- **World mobs**: mobs come back to explored structures, and similar mobs stack together.
- **Custom traders**: villagers and wandering traders with your own trades, built in chat (or as native Bedrock forms with Geyser/Floodgate).
- **NPCs and dialogs**: packet-only NPCs with skins, conversations, and FemQuests questlines. Bedrock players get native Bedrock forms for dialogs, `/villager`, `/dialog list`, and `/femmobs gui`, plus Bedrock-friendly NPC interaction and quest-ready particle cues (with Geyser or Floodgate).

FemMobs doesn't roll loot itself. [FemItems](https://github.com/Femboy-Hangout/FemItems) does, using the scoreboard tags FemMobs puts on each mob.

## Contents

- [Install](#install)
- [Quick start](#quick-start)
- [For players](#for-players)
- [Commands](#commands)
- [Permissions](#permissions)
- [Files](#files)
- [Troubleshooting](#troubleshooting)
- Detailed guides:
  - [Configuration](docs/configuration.md): where everything is, and making a different server (a skyblock, say) from the same jar
  - [Mob profiles](docs/mob-profiles.md): stats, gear, effects, custom looks, messages
  - [Bosses](docs/bosses.md): abilities, minion waves, loot, fight reports
  - [Server events](docs/events.md): starting, scaling with players, rewards, automatic schedule
  - [Structure respawns, mob stacking and mob spawners](docs/world-mobs.md)
  - [Instances: arenas, dungeons and mazes](docs/instances.md): generated runs in temporary worlds, keys, waves, rewards
  - [Custom traders](docs/traders.md)
  - [NPCs and dialogs](docs/npcs-and-dialogs.md): NPCs, skins, conversations, quest givers
  - [Development](docs/development.md): building and how events track mobs
- For developers:
  - [Contributing](CONTRIBUTING.md): setup, testing, rules and workflow
  - [Architecture](docs/architecture.md): where things are in the code
  - [How the Fem plugins fit together](https://github.com/Femboy-Hangout/FemItems/blob/main/docs/plugin-ecosystem.md): hooks, mob-death order, deploying

## Install

1. Get the jar: download `FemMobs-<version>.jar` from the [latest release](../../releases/latest), or build it (see [Development](docs/development.md)).
2. Put it in the `plugins` folder of a **Paper** or **Folia** server on **26.3 or 26.4** running **Java 25**, remove any older FemMobs jar, and restart.
3. FemMobs creates `plugins/FemMobs/` with `config.yml` (settings), `messages.yml`, the content folders `mobs/` and `events/`, `instances.yml`, an empty `npcs.yml`, and the empty `dialogs/` and `skins/` folders. Optional systems (scheduled events, structure respawns, mob stacking) start switched off.
4. Give staff the admin permission. It's off for everyone, ops included, until you grant it:

   ```text
   /lp group admins permission set femmobs.admin true
   ```

5. Optional: on a Velocity network, put the same jar on the proxy as well, for NPCs that show another server's player count or maintenance ([NPCs that lead to a server](docs/npcs-and-dialogs.md#npcs-that-lead-to-a-server)).
6. Optional: install [FemItems](https://github.com/Femboy-Hangout/FemItems) for boss loot and custom mob looks, [FemQuests](https://github.com/Femboy-Hangout/FemQuests) for quest-giving NPCs, and **Geyser-Spigot** and/or **Floodgate** for Bedrock player forms and NPC cues.

After editing a file, run `/femmobs reload`. It stops running events first. If the new config has an error, the old one stays active and the error is shown.

**Updating.** Replace the jar, then `plm reload FemMobs` (or restart). Old configs are upgraded on load: new mobs, bosses and events are added, and values still at an old default are updated. Values you changed are kept. The console lists what changed.

## Quick start

- **Spawn a boss to try it:** `/mob frost_jarl`. Or open `/femmobs gui` → **Spawn mobs** and click one (shift-click for five).
- **Start an event:** `/event start grunt_invasion 30` spawns an invasion within 30 blocks of you. `/event list` lists the events and what's running, and `/event stop` ends them all, scheduled boss arenas included.
- **Run events automatically:** set `event-schedule.enabled: true` in `config.yml` and `/femmobs reload`. `/event schedule` shows the next one. Scheduled bosses open a boss arena for the whole server with a [Join] button instead of spawning in the world.
- **Make your own mob:** copy a profile in one of the files in `mobs/` (or make a new `.yml` file there), change its name, stats and gear, `/femmobs reload`, then `/mob <your_mob>`. Give it a `scoreboard-tags` entry such as `forsaken.my_mob` and add a FemItems `mobs:` rule with that `entity-tag` for its drops. See [Mob profiles](docs/mob-profiles.md).
- **Place an NPC:** `/npc create guide <gold>Guide` spawns it where you stand and opens a step-by-step chat menu (look, gear, what a click does, extras); `/npc edit guide` opens it again. Dialogs can be made the same way with `/dialog create`. Blocks around NPCs that give out a quest are [protected](docs/npcs-and-dialogs.md#protected-spots). See [NPCs and dialogs](docs/npcs-and-dialogs.md).
- **Make a trader:** `/villager create my_trader` and follow the buttons in chat. See [Custom traders](docs/traders.md).

## For players

| What | How |
| --- | --- |
| Events | The whole server is told where an event is. Inside it, a boss bar shows the time left and the mobs remaining. The top killers are listed at the end, and rewards are given when at least two players took part. |
| Bosses | A health bar shows within 40 blocks. Bosses summon minion waves at 75%, 50% and 25% health, and get tougher with more players fighting. |
| Boss loot | Goes into the inventory of the player who did the most damage, not whoever lands the final hit. Platinum is split among everyone who did at least 10% of the damage, by their share; groups get a slightly bigger pot. |
| Building near bosses | Blocks and buckets can't be placed within 32 blocks of a living boss, so nobody can pillar up or wall it in. |
| Who mobs attack | Event mobs and bosses only attack players, never villagers, golems or pets. |
| Structures | Mansions, monuments, end cities, bastions and more get their mobs back after a while. A message tells you when a cleared one will refill. |
| NPCs | Right-click (or tap on Bedrock) to talk and pick your answer (in chat on Java, or a Bedrock form with Geyser/Floodgate). An NPC with a quest ready to hand in glows for you (or shows colored particles above its head on Bedrock). |

## Commands

Each themed command also works under `/femmobs`, e.g. `/femmobs event start ...`.

| Command | Permission | What it does |
| --- | --- | --- |
| `/femmobs` or `/femmobs help` | `femmobs.admin` | In-game command guide. |
| `/femmobs gui` | `femmobs.admin` | Menu: **Events** (start one around you), **Spawn mobs**, **Traders**, **World mobs** (structures and stacking switches). Opens as native Bedrock forms for Bedrock admins (with an option to open the chest menu). |
| `/mob <mob> [amount]` | `femmobs.admin` | Spawns 1 to 64 of a mob profile in front of you. |
| `/event` | `femmobs.admin` | The `/event` commands, clickable. |
| `/event start <event> [radius]` | `femmobs.admin` | Starts an event around you. Mobs spawn up to `[radius]` blocks away (25 if left out). |
| `/event stop [event\|arena\|all]` | `femmobs.admin` | Ends events and scheduled boss arenas: one event or boss arena by key, `arena` for the boss arenas only, or everything (left out or `all`). Event mobs are removed; players in a boss arena go back. |
| `/event list` | `femmobs.admin` | Configured events, which are running, and the scheduled boss arenas that are open or being fought. |
| `/event schedule [now [event\|arena]]` | `femmobs.admin` | The automatic schedule and its chances. `now` rolls a scheduled one straight away; `now <event>` starts that event at a scheduled spot, `now <arena>` opens that boss arena for everyone. |
| `/femmobs status` | `femmobs.admin` | Running events and their mobs left. |
| `/femmobs cleanup` | `femmobs.admin` | Removes leftover event mobs near online players (after a crash or reload). |
| `/femmobs fights [days]` | `femmobs.admin` | Averages the saved fight reports (by event, armour tier and group size). |
| `/femmobs simulate <boss\|all> <kit>` | `femmobs.admin` | Balance test: a "test knight" fights the boss in a small arena, and the report shows how many hearts a player would lose. `simulate event <event\|all> <kit>` fights a whole event roster. Kits: `iron`, `diamond`, `sharpness`, `smite`, `gear`, `both`, `all`. Add `-3` for a group of 3, or `-tactics` to play carefully (e.g. `gear-2-tactics`). |
| `/structure [list]`, `/structure toggle [type]`, `/structure reset` | `femmobs.admin` | Structure respawns: status, on/off, reset the one you're in. |
| `/stacking [toggle]` | `femmobs.admin` | Mob stacking status, or on/off. |
| `/villager ...` | `femmobs.admin` | Custom traders: `create`, `edit`, `spawn`, `apply`, `list`, `delete`. |
| `/npc ...` | `femmobs.admin` | NPCs: `create`, `edit` (the chat menu), `set`, `equip`, `action`, `movehere`, `tp`, `copy`, `info`, `list`, `remove`, `import quests`, `skins`, `debug [player]` (why someone can't see an NPC). |
| `/dialog ...` | `femmobs.admin` | Dialogs: `list`, `open <dialog> [player]`, `memory <player>`, `import`; made with commands: `create`, `edit`, `line`, `button`, `title`, `style`, `then`, `delete`. |
| `/femmobs reload` | `femmobs.admin` | Stops events, then reloads `config.yml`, `messages.yml`, `mobs/`, `events/`, `instances.yml`, `traders.yml`, `npcs.yml` and `dialogs/`. |

FemMobs' `/npc` replaces FancyNpcs' `/npc`. FancyNpcs' command stays available as `/fancynpcs:npc`. FancyNpcs isn't needed; when it's installed, it loads before FemMobs.

The console can run every command.

## Permissions

| Permission | Default | Allows |
| --- | --- | --- |
| `femmobs.admin` | nobody (grant it) | Every FemMobs command, and building near bosses |
| NPC `permission:` | | Only players with that permission can use that NPC (set per NPC) |

## Files

| Path | What's in it |
| --- | --- |
| `config.yml` | Settings: scaling, schedule, boss loot, structures, stacking, NPC and dialog settings |
| `mobs/*.yml` | Mob profiles and bosses, one file per theme (any file names) |
| `events/*.yml` | Invasions and boss battles (any file names) |
| `instances.yml` | Arenas, dungeons and mazes |
| `messages.yml` | Every text players and staff see (announcements, replies, menus, forms), in MiniMessage; see [Configuration](docs/configuration.md#messagesyml) |
| `npcs.yml` | NPCs (edit in game with `/npc`) |
| `dialogs/*.yml` | NPC conversations ([docs/examples/dialogs.yml](docs/examples/dialogs.yml) documents every option) |
| `traders.yml` | Saved traders (edit in game with `/villager`) |
| `skins/` | Skin images for NPCs |
| `fights/`, `fights-summaries/` | Anonymous fight reports and their averages |
| `structures.yml`, `dialog-memory.yml`, `skin-cache.yml` | Saved state (cooldowns, what NPCs remember, uploaded skins) |

## Troubleshooting

| Problem | Fix |
| --- | --- |
| `/femmobs` says unknown command | You don't have `femmobs.admin`. Ops don't get it automatically. |
| A boss dropped nothing | FemItems rolls the drops. Check FemItems' `mobs:` rule for the boss's tag (`forsaken.<profile>`) and use `/femitems debug`. The console logs `Boss loot: ... -> <player>` for each handout. |
| Mobs look like purple-black cubes | `mob-looks.enabled` is on but the FemItems pack with the `femmobs:` content isn't live yet. Set it to `false` until it is. |
| Event mobs left over after a restart | They're removed when their chunk loads. `/femmobs cleanup` removes the ones near players right away. |
| An NPC isn't showing | `/npc list`: `[not placed]` means it has no location yet. Stand where it should be and run `/npc movehere <id>`. Otherwise stand there and run `/npc debug`: it says why each NPC close by isn't shown, and points out an NPC saved in another world at the same spot. |
| `/femmobs reload` fails | The old config stays active. The reply says what's wrong. |
