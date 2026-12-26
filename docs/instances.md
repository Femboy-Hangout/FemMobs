# Instances: arenas, dungeons and mazes

[Back to the README](../README.md)

An instance is a generated structure that a group of players fights through in its own temporary world. A player uses a key (or an admin runs `/instance start`), nearby players come along, everyone is teleported into a void world with just the structure in it, and when the run is cleared or failed everyone goes back to where they were and the world is deleted. Everything is in `instances.yml` (written the first time FemMobs starts); change it and run `/femmobs reload`.

**Switched on out of the box:** the seven boss arenas the event schedule opens (Champion's Colosseum, Molten Crucible, Starfall Ring, Reaper's Circle, Frozen Coliseum, Thunder Dojo and Venom Pit). **The dungeons and the mazes come switched off** (`enabled: false` on each type), so a server opts in: set `enabled: true` on the ones you want and run `/femmobs reload`. The Dreadbound stays an invasion event. A server that already has an `instances.yml` keeps its own settings.

Instances need **Paper**: Folia can't create worlds while the server runs, so there they're off.

With **Multiverse-Core 5** installed (`use-multiverse: true`, the default), Multiverse makes and deletes the instance worlds, so it knows every world on the server: they're hidden from `/mv list` (shown with `[H]` there), survival, no PVP, no weather, and not loaded again after a restart. The world itself still comes from FemMobs' void generator (Multiverse calls it by the generator name `FemMobs`). Without Multiverse, FemMobs makes the worlds itself.

## The three kinds

Each entry under `types:` has a `kind`. You can add more types of the same kind (another arena with other mobs, blocks and size).

- **arena**: a round colosseum: a floor with eight spokes, an accent ring and a lit centre; a wall with pillar columns, a trim row, battlements and lanterns hanging from brackets near the top; stepped stands around the outside rising above the wall (lights in them, and a few of the `decor:` blocks sitting on them); pillars for cover with overhanging tops and lanterns under their corners; themed `decor:` along the foot of the wall, and invisible walls above it. `decor.hanging` is the arena's lantern (bundled: each boss's dungeon lantern). Mobs come in **waves** (`waves.list`, each wave a `mob: amount` map); the next wave starts `waves.delay-seconds` after the last one is dead. With `waves.enabled: false` all of them come at once. Each player after the first adds half of every wave again. The boss (if any) comes after the last wave. Minions a boss summons (its summon waves) belong to the run: they get its difficulty, count for kills, and must die before the run is cleared.
- **dungeon**: rooms joined by corridors, grown from the start room; the room farthest from the start is the boss room: a big round hall (6 blocks wider than the biggest room, 4 taller) with glowing rings in the floor, a raised platform the boss stands on, four braziers, a ring of thick pillars, three times as many hanging lights, and a gate of accent columns and lights where the corridor comes in. Rooms come in five shapes, mixed at random: long halls with two rows of pillars, square chambers with four thick pillars, octagons, round rooms and crosses. Every room has columns in its walls (`blocks.pillar`), an optional bottom row (`blocks.trim`), a diamond inlay in the floor (`blocks.accent`) and ceiling lights; corridors have arches every 4 blocks. `decor:` adds themed blocks along the walls (`floor`, a `block: chance` map of block data like `"minecraft:candle[candles=3,lit=true]"`, `floor-chance` percent per spot) and lights hanging on chains from the ceiling (`hanging`, `chain`, `hanging-chance`). With `mobs.progressive: true` a room's mobs (`per-room`, plus `extra-per-player` for each other player, picked from `roster` by chance) only spawn when a player first walks into it, so the dungeon fills up as the players go deeper. With a boss, the dungeon is cleared when it dies; without one, when every room has been entered and its mobs are dead.
- **maze**: a maze with one path between any two cells (`width` x `length` cells, `cell-size` wide), walls the players can't break and a barrier roof. The exit is the green square farthest from the start. With `progressive: true` mobs appear a couple at a time somewhere ahead of the players (8-24 blocks away, never within 6 blocks of anyone) until `total` have come, at most `max-alive` at once. Reaching the exit clears the maze; with a boss, it wakes when someone gets close to the exit and the maze is cleared when it dies.

**Boss arenas.** Each of the seven bosses has an arena in its own blocks, with three waves of its own minions and then the boss, which comes in with a few minions of its own (`boss.with`) (3 lives each): Champion's Colosseum, Molten Crucible, Starfall Ring, Reaper's Circle, Frozen Coliseum, Thunder Dojo and Venom Pit. The Dreadbound has no arena; it stays an invasion event. A type can also roll one of several other types each time it's opened (`pool:`, a list of other types; `arena-roll` in messages.yml tells the players what it rolled); none of the bundled types does. The event schedule opens a boss arena for the whole server, with a [Join] button for everyone (`event-schedule.boss-arenas` in config.yml, see [Server events](events.md#automatic-events)).

**Maze tiers.** Three mazes come bundled, each bigger and harder than the last, with their own key:

| Type | Name | Size (cells / blocks) | Mobs (total, +per extra player, max at once) | Time | Lives | Cooldown | Exit boss |
|---|---|---|---|---|---|---|---|
| `maze` | Lost Labyrinth | 15 x 15 / about 60 | 20, +4, 8 | 15 min | 2 | 30 min | none |
| `grand_maze` | Grand Labyrinth | 25 x 25 / about 100 | 40, +6, 12 | 25 min | 3 | 45 min | Champion |
| `endless_maze` | Endless Labyrinth | 35 x 35 / about 140 | 65, +8, 16 | 35 min | 3 | 60 min | Hollow Reaper (x1.2 health and damage) |

The bigger tiers also give more rewards and richer chests. The Endless Labyrinth has about 124 dead ends, so only 12% of them get a chest: around 15 chests with 3 rolls each, which is about 27 diamonds on Normal and 71 on Nightmare for the whole group if they find them all. The chests don't grow with the group, but more players find more of them. For another tier, copy one and change `size.width`/`length` (3 to 60 cells); bigger ones just take a little longer to open (see [Building without lag](#building-without-lag)). Players don't get the new tiers' keys on their own: give them with `/instance key`, or add them to `key-drops` or FemItems drop rules. A server that already has an `instances.yml` doesn't get new types from an update; copy them in from the bundled file.

The Lost Labyrinth is overgrown ruins: mossy stone-brick walls on a dirt, moss and gravel floor, with moss, grass, ferns, mushrooms, rubble, skulls, pots and the odd lantern along the walls, and vines and glowing lichen growing down them. A maze takes the same `decor.floor` and `floor-chance` as a dungeon, plus `decor.wall` (a `block: chance` map of blocks that grow on a wall face, like `minecraft:vine` or `minecraft:glow_lichen`) and `wall-chance` (percent per spot along a wall that gets a column hanging down from the top). Decorations only go on a cell's edge against a wall, never its centre or a passage, so they never block the way; the start and exit cells keep a clear floor. The Grand Labyrinth is sun-bleached sandstone ruins with dead bushes, skulls, pots and candles; the Endless Labyrinth is dark deepslate overgrown with sculk, with skulls, candles and soul lanterns, and sculk veins and glowing lichen down the walls.

The bundled dungeons are themed after the bosses: **Dreadbound's Crypt**, **Champion's Hall**, **Molten Forge**, **Cosmic Rift**, **Reaper's Tomb**, **Frost Vault**, **Storm Temple** and **Venom Nest**, each with that boss's minions, its own blocks, and the boss in the last room.

Mobs are FemMobs profiles from `mobs/` (`grunt`, `champion`, ...) or vanilla mob types (`zombie`). Instance mobs carry the tags `femmobs.instance` and `femmobs.instance.<type>`, so FemItems drop rules can match them, and they never stack. A boss's kill isn't announced to the whole server; the run tells its own players.

`blocks:` sets each type's look: `floor`, `wall` and `ceiling` are a block or a `block: chance` map (so cracked and mossy bricks mix in), plus one `accent` and one `light` block.

## Difficulty

`difficulties:` lists the difficulties, easiest first (bundled: Easy, Normal, Hard, Nightmare). Each multiplies:

- `mobs`: how many mobs (waves, per room, the maze's total),
- `health` and `damage`: how tough they are (more health works like event bosses: they take less damage, so there's no 1024 cap; damage counts arrows and boss abilities too),
- `loot`: chest rolls (3 rolls at 1.5 = 4, with a 50% chance of a 5th). Loot lines with `min-difficulty: hard` only show up in Hard runs and harder,
- `rewards`: the amounts in give and `xp add` reward commands.

The bundled loot and rewards are 1, 1.5, 2.5 and 4: about in step with how much tougher each difficulty is (health × damage makes Hard about 1.8× Normal and Nightmare about 3×), a little below it.

A type's `difficulties:` limits which ones it can be played at (left out = all). When there's more than one, the player who uses the key gets clickable buttons in chat to pick one; the key is held until they do (and given back after a minute, or if they log out). A boss also gets 55% more health for each extra player (no cap). A boss arena opened by the event schedule plays like the battle it replaces instead: its boss scales with `event-scaling` in config.yml (`boss-health-per-player`, capped at `max-boss-health`), its waves grow like that battle's mobs (`mobs-per-player`, 0.2 for the boss battles, capped at `max-mobs`), and the battle's escort (`roster`) comes in with the boss.

## Starting a run

- **Keys.** Each key opens one type at one difficulty: `/instance key <player> <type> <difficulty> [amount]`. Right-clicking it starts that run and uses the key up; if the run can't start, the key comes back. With `key.femitems-id` set (default `femmobs:<type>_key_<difficulty>`) and FemItems installed, keys are FemItems items with their own textures (the `femmobs` content pack's `keys.yml`, made by `tools/keys/make_keys.py`: every type has its own key shape, and the gem colour and number of teeth show the difficulty), so FemItems drop rules, traders and `/femitems give` can hand them out too. Without FemItems, FemMobs makes its own key from `key.material`, `name` and `lore`. Bosses can drop keys (`key-drops:`, e.g. `champion: { type: champion_hall, difficulty: hard, chance: 25 }`; the key goes to the player who gets the boss's loot), and `instance key <player> <type> <difficulty>` works as an event reward command. A key without a difficulty on it (FemMobs' own, made before 2.5.0) lets the player pick one with chat buttons.
- **Countdown.** Before the teleport, everyone who'll go in (the player who used the key, who clicked [Join], and who's within `nearby-radius`) sees a boss bar counting down (`lobby-bar` in messages.yml, switched by `notifications.lobby-bar`). The player who opened it gets a [Start now] button. Bedrock players can't click chat: the one who opened it gets a form with Start now / Wait for others (`start-form-*` in messages.yml), and everyone else sees "type /instance join" instead of the [Join] button (`bedrock-join-hint`, `bedrock-start-hint`).
- **The party.** `party.nearby-radius`: players that close to the key user come along. `party.join-window-seconds`: a chat line with a **[Join]** button (to everyone, or within `announce-radius`) for that long before the run starts; 0 starts at once. Both can be on. `party.max-players` caps the group.
- **Cooldown.** Each type has `cooldown.enabled` and `cooldown.minutes`, counted from when a run ends, for the whole server. `/instance cooldown reset <type|all>` clears it; `/instance start` ignores it.
- `max-running` limits how many runs (worlds) there are at once.

## Building without lag

A run's structure is built in steps so the server doesn't freeze, even for the biggest mazes: the layout is worked out off the main thread, the empty world is made, its chunks load in the background, and then the blocks are placed a few milliseconds' worth per tick. While that happens the lobby stays open (its countdown bar at 0), and the party is teleported in once it's done. Most runs take well under a second; the Endless Labyrinth (about 120,000 blocks) takes a few seconds. Making the world itself is still one step, but it's an empty void world, so that's quick. Stopping the lobby or the leader logging out while it builds cancels it as usual, and the half-built world is deleted. `/instance start <type>` from the console reports how long the build took.

## During a run

- A boss bar shows the type, progress (wave, rooms entered), mobs alive and time left. `time-limit-minutes` (0 = none) fails the run when it runs out.
- Mobs stay inside: once a second, any of the run's mobs that got out (vexes fly through walls, a boss's summons can land past the wall) is put back on a spawn spot. In an arena that's anywhere outside the wall or above the barrier roof.
- **Deaths.** `death.keep-items: true` keeps items and XP. `death.lives` is how many times a player respawns at the start; after that they're sent back. 0 = back on the first death.
- Nothing can be broken or placed, buckets can't be emptied or filled (cauldrons included), all except in creative, and explosions don't break blocks.
- `/instance leave` sends a player back early. Logging out counts as leaving; on their next join they're sent back to where they came from. The run fails when nobody is left inside.

## Rewards

Every reward can be switched on or off per type under `rewards:`:

- `commands`: console commands like event rewards, for everyone in the run and extra for the top killer, with a private "Your reward" line listing what each player got.
- `chests`: chests filled from `loot` (`item`, `amount` like `1-3`, `chance` in percent per roll, `rolls` per chest). `appear: start` puts them in the structure from the beginning (dungeon rooms with `room-chance`, the boss room always; maze dead ends with `dead-end-chance`); `appear: clear` makes them appear when the run is cleared (the arena's centre).
- `boss`: a boss at the end (`mob:` a profile). Boss profiles keep their abilities and their FemItems drops. `health` and `damage` (default 1) multiply that boss only, on top of the difficulty (abilities and arrows included). `with` is a few mobs that come in with the boss (mob: amount, scaled like the waves, e.g. `with: { cosmic_shade: 2, astral_archer: 1 }`); a scheduled arena without it brings its battle's escort instead. The boss arenas use 1.0 (the boss as strong as in its battle). They first shipped with 1.2 for both, four waves and 2 lives, and the first live fights were lost: a group of three in diamond and netherite cleared 45 adds (waves plus escort) and was out of lives with the boss above half health.

The boss arenas give, at Normal, 3 diamonds and 8 levels to everyone and 2 netherite scrap to the top killer, plus 4 chests with 3 rolls each when cleared (`rolls: 2` × 1.5), on top of the boss's own drops. That's about 1.5× an old boss battle's rewards for a run about three times as long that can be lost; a battle also only paid out with 2+ players.

After a clear, players have `return-delay-seconds` to loot before they're sent back.

## Messages

The texts are in **`messages.yml`** under `instances:`, in MiniMessage, with their placeholders listed above each one: the difficulty buttons and join window, the arrival title and chat line, the boss bar and its status words, waves, the boss appearing and being defeated, lives, the clear title, a clear summary, each player's private reward line, failures and key drops. A type can have its own texts under `instances.types.<type>` in messages.yml (the Molten Forge has its own clear title and boss line as an example); anything it doesn't set comes from the shared ones.

**Which** optional messages are sent is switched in **`instances.yml`** under `notifications:` (`enter-title`, `enter-chat`, `waves`, `boss`, `clear-title`, `clear-chat`, `rewards`, `clear-broadcast`, `fail-broadcast`, `key-drop`), and per type under `types.<type>.notifications`. The server-wide `clear-broadcast` and `fail-broadcast` are off by default (the Molten Forge turns its clear-broadcast on as an example). Setting a text to `""` also turns it off.

## Commands

| Command | |
| --- | --- |
| `/instance leave` | Leave the run you're in (everyone) |
| `/instance join [id]` | What the [Join] button runs (everyone). Without an id: the open run, or the scheduled boss arena if several are open |
| `/instance difficulty <id> <difficulty>` | What the difficulty buttons run (everyone) |
| `/instance start <type> [difficulty] [player]` | Open a run for a player without a key. From the console without a player: a dry run that builds the structure, logs its size and cleans it up again |
| `/instance key <player> <type> <difficulty> [amount]` | Give keys |
| `/instance` | The commands, clickable |
| `/instance list` | Runs (type, difficulty, who's in, progress, mobs, time left) and lobbies, each clickable to stop it, and cooldowns |
| `/instance types` | Every type with its kind, boss, difficulties and cooldown, clickable to start one |
| `/instance stop [number\|type\|all]` | End a run (players go back) or cancel a lobby (the key goes back). On its own it stops the only run or lobby there is (with several, it lists them); give its number from `/instance list`, a type to stop every run of it (`/instance stop endless_maze`), or `all` for everything. Numbers are reused: a run on its own is always #1. Scheduled boss arenas also stop with `/event stop arena` |
| `/instance cooldown [list]` | Running cooldowns |
| `/instance cooldown reset <type\|all>` | Clear a type's cooldown, or all of them |

Cooldowns and the return spots of players who logged out inside are kept in `instances-data.yml`. Instance worlds are named `femmobs_instance_<id>`; any left behind by a crash are deleted when FemMobs starts.
