# FemMobs

FemMobs spawns configurable custom mobs and bosses on Paper and Folia 26.3 as server events (invasions and boss battles around you, or on an automatic schedule), or one at a time in front of you. It is a Kotlin plugin for Java 25. It does not define loot: another plugin handles mob drops. FemMobs adds the configured scoreboard tags so that plugin can identify each mob.

## Install

1. Copy `build/libs/FemMobs-2.0.0.jar` into the server's `plugins` folder, removing any older FemMobs jar, and restart the server. PlugManX can't reliably reload Paper plugins (`paper-plugin.yml`): it may keep running the old code.
2. Start the server once. FemMobs creates `plugins/FemMobs/config.yml`.
3. Edit mob profiles, bosses, events, and the schedule in that config.
4. Run `/femmobs reload` to apply config changes. Reload stops every running event first. If the new config has an error, the old one stays active and the error is shown.

Older FemMobs configs are upgraded automatically on load: new mobs, bosses and events are added, and values still at an old default are updated; anything you changed is kept. The console lists what changed. Arenas (fixed-spot wave campaigns) were removed in 2.0.0, and their `arenas` section is deleted from old configs.

The server must be Paper or Folia 26.3 and run Java 25. The plugin uses Paper's `paper-plugin.yml` format and Folia region schedulers.

## Commands

Every `/femmobs` command, including `help` and the GUI, requires the LuckPerms permission `femmobs.admin`. It defaults to false, so grant it explicitly to a group or user.

```text
/lp group admins permission set femmobs.admin true
/lp user PlayerName permission set femmobs.admin true
```

To revoke access, set the node to `false` for that group or user. Players without the node cannot see or execute `/femmobs`.

| Command | What it does |
| --- | --- |
| `/femmobs help` | Shows the in-game command guide. Running `/femmobs` also shows it. |
| `/femmobs gui` | Opens the menu. **Events** lists server events; click one, pick a radius, and it starts around you. **Spawn mobs** lists every mob profile; left-click spawns one a few blocks in front of you, shift-click spawns five. |
| `/mob <mob> [amount]` | Spawns a mob profile (1 to 64 copies) a few blocks in front of you, facing you. |
| `/event start <event> <radius>` | Starts a server event centered on you. Mobs spawn on the ground up to `<radius>` blocks away in every direction. See [Server events](#server-events). |
| `/event stop [event]` | Ends one event, or every event without an argument, and removes its mobs. |
| `/event schedule [now]` | Shows the automatic event schedule (enabled or not, next start, chances), or with `now` starts a scheduled event immediately for testing. |
| `/event list` | Lists configured events and whether they're running. |
| `/structure [list]` | Structure respawns: on or off, each type, how many structures are active or resting, and the state of the structure you're standing in. See [Structure respawns](#structure-respawns). |
| `/structure toggle [type]` | Turns structure respawns as a whole, or one type (`mansion`, `stronghold`, ...), on or off. Saved to `config.yml`; running events keep going. |
| `/structure reset` | Makes the structure you're standing in ready again (drops its cooldown and current mobs), for testing. Outside a structure it resets the nearest one within 128 blocks, so you can walk in and see its message. |
| `/stacking [toggle]` | Shows mob stacking settings, or turns it on or off. See [Mob stacking](#mob-stacking). |
| `/villager ...` | Builds, saves, and spawns custom villager and wandering traders. See [Custom traders](#custom-traders). |
| `/npc ...` | Creates NPCs with skins, dialogs and FemQuests questlines. See [NPCs and dialogs](#npcs-and-dialogs). |
| `/dialog ...` | Lists, opens and imports dialogs, and shows what conversations remember about a player. See [Dialogs and conversations](#dialogs-and-conversations). |
| `/femmobs status` | Lists running events and how many of their mobs remain. |
| `/femmobs cleanup` | Removes leftover event mobs from earlier runs (after a restart or plugin reload) within 64 blocks of any online player. |
| `/femmobs reload` | Stops all running events, then reloads `config.yml`, `traders.yml`, `npcs.yml` and the `dialogs/` folder. |

Mobs spawned from **Spawn mobs** or `/mob` are ordinary mobs with the profile applied and the extra tag `femmobs.spawned`. They are not part of any event, so `event stop` and `cleanup` leave them alone.

## Configure mob profiles

Edit `plugins/FemMobs/config.yml`. The bundled file documents all settings and contains the supplied Forsaken roster. A profile contains the entity type, visible name and color, scoreboard tags, attributes, equipment, enchantments, item drop chances, and potion effects.

| Profile field | Meaning |
| --- | --- |
| `entity-type` | Bukkit entity type such as `ZOMBIE`, `SKELETON`, or `WITHER_SKELETON`. Must be a spawnable living entity. |
| `name`, `name-color`, `name-visible` | Custom name, named Adventure color or `#RRGGBB`, and visibility. |
| `icon` | Optional item shown in the spawn menu. Defaults to the entity's spawn egg. |
| `persistent` | `true` keeps the mob from despawning naturally and saves it with the chunk. Event mobs never despawn regardless. |
| `scoreboard-tags` | Tags added to each spawned entity. Include the matching FemItems `entity-tag` here. |
| `attributes` | Any attribute supported by that entity, using names such as `max-health`, `attack-damage`, `movement-speed`, `knockback-resistance`, `armor`, and `armor-toughness`. |
| `health` | Current health when spawned. If omitted, the mob starts at its configured max health. |
| `equipment` | Armor pieces can also have `trim: { material: gold, pattern: rib }` and leather a `color: '#RRGGBB'`. Blocks (e.g. `MAGMA_BLOCK`) can be worn as helmets. Optional `main-hand`, `off-hand`, `helmet`, `chestplate`, `leggings`, and `boots` items. Set `material`, optional `amount`, an `enchantments` map, and `drop-chance` (0 to 1) per slot. |
| `effects` | List of potion `type`, `amplifier`, `duration-seconds`, `ambient`, `particles`, and `icon`. A duration of `-1` is infinite. |
| `invulnerable`, `glowing`, `silent`, `ai`, `can-pickup-items`, `fire-ticks` | Additional entity flags and initial fire duration. `ai` and pickup settings apply to mob entities. |
| `xp` | Experience dropped on death, replacing the vanilla amount (bundled: grunt/archer 10, ravager 25, Dreadbound 80, Champion 150, bosses 250, minions 5). |
| `slime-size` | Size for slimes and magma cubes (1 = small). |
| `glow-color` | Colors the glowing outline (needs `glowing: true`), e.g. `gold`, `dark_purple`. Uses a scoreboard team; Folia has no scoreboard API, so there it stays white. |
| `boss` | Turns the mob into a boss: abilities, particles, its own health bar, and a death announcement. See [Bosses](#bosses). |
| `baby` | `true` spawns the baby form for mobs that have one (zombies, husks, piglins, animals). Default `false`. |

Mobs spawn without vanilla's random spawn data: no random babies, chicken jockeys, or random armor and weapons. Only the profile's settings and equipment apply.

Attribute and enchantment names use Bukkit names, with hyphens or underscores accepted for attributes and lowercase names for enchantments. Enchantment levels can exceed normal survival limits. Item `drop-chance` affects only vanilla equipment drops; FemItems or your loot plugin can still award configured rewards on death.

Example profile:

```yaml
mobs:
  forsaken_sentry:
    entity-type: PIGLIN_BRUTE
    name: "Forsaken Sentry"
    name-color: "#ff8800"
    name-visible: true
    persistent: true
    scoreboard-tags:
      - forsaken.sentry
    attributes:
      max-health: 80
      attack-damage: 9
      movement-speed: 0.28
      knockback-resistance: 0.2
      armor: 8
      armor-toughness: 2
    health: 80
    invulnerable: false
    glowing: false
    silent: false
    ai: true
    can-pickup-items: false
    fire-ticks: 0
    equipment:
      main-hand:
        material: GOLDEN_AXE
        amount: 1
        enchantments:
          sharpness: 3
        drop-chance: 0.0
      helmet:
        material: GOLDEN_HELMET
        enchantments: { protection: 2 }
        drop-chance: 0.0
    effects: []
```

## Custom mob looks

Event mobs, bosses and their minions can wear their own 3D masks, armour and weapons from the server resource
pack. Minecraft can't give one zombie its own skin without changing every zombie, so the look comes from the
mob's gear: an equipment slot takes `model: <namespace:id>` (the item's model) and `worn: <namespace:id>` (the
armour's worn texture), and `worn: none` on a helmet hides the flat armour layer so its 3D model shows on the
head. The base material stays, so armour values don't change. Mobs without humanoid armour (magma cubes, vexes,
spiders, blazes, breezes) keep their vanilla look, and vindicators show only the mask and weapon.

```yaml
equipment:
  helmet:
    material: CHAINMAIL_HELMET
    model: femmobs:grunt_helm   # a 3D mask
    worn: none
  chestplate:
    material: CHAINMAIL_CHESTPLATE
    worn: femmobs:forsaken      # worn armour texture
```

The `femmobs:` models are a FemItems content pack generated by `tools/looks/make_looks.py` (vanilla 26.3
textures recoloured, trims painted in, procedurally painted masks; `tools/looks/preview.png` shows every mob).
Copy `tools/looks/femmobs/` to `plugins/FemItems/contents/femmobs/`, reload FemItems and upload the new pack.
Bosses use their own FemItems drop sets and weapons (`custom:magmaforged`, `custom:molten_mace`, ...).
The looks only show while `mob-looks.enabled` is true; keep it false until the pack is live, or players see
missing-texture cubes. A worn texture has its trim painted in, so `trim:` is skipped while looks are on.

## Messages (messages.yml)

`plugins/FemMobs/messages.yml` holds every message players see, in MiniMessage format: the `[FemMobs]` prefix, the difficulty labels (`[Easy]`, `[Medium]`, `[Hard]`, `[☠ Boss]`), all event announcements (start, 1-minute warning, the single end line and its leaderboard, rewards and drop-cleanup parts, the boss bar), and the default boss kill announcement. Edit it and run `/femmobs reload`. The start, warning and end lines always begin with the difficulty label: if a custom text leaves `<difficulty>` out, it's added in front. A single event can still use its own text with `messages:` in config.yml; anything it doesn't set comes from messages.yml. Replies to admin commands use the prefix from messages.yml with built-in wording.

## General settings

```yaml
max-mobs-per-wave: 100   # most mobs one event (or one free spawn) may create, 1 to 500
spawn-menu:
  distance: 3.0          # blocks in front of you that free spawns appear, 1 to 16
```

## Bosses

Any mob profile can get a `boss:` section. The bundled bosses, each with a 15-minute battle event:

| Boss | Look | Fights with |
| --- | --- | --- |
| **The Molten Warden** | 1.5x husk, gold-trimmed netherite, magma-block head, mace | Fire slam, fireball spreads; below 50% a fire aura and Molten Spawn magma cubes |
| **The Cosmic Wraith** | Wither skeleton, purple amethyst-trimmed leather, glass head | Teleports behind you, blindness, lightning; levitation below 60%, two invisible Cosmic Shades below 30% |
| **The Hollow Reaper** | 1.5x skeleton in black leather, netherite hoe as a scythe | Wither and darkness auras, a slowing slam; Lost Soul vexes below 70% |
| **The Frost Jarl** | 1.6x stray, diamond-trimmed iron, blue-ice head, diamond axe | Freezing slam, slowness and blizzard auras; Frost Wisp archers below 50% |
| **The Venom Stalker** | 1.3x bogged in emerald-trimmed dark green leather with a blade | Poison I aura, pounces behind you; below 50% vanishes (invisible) and speeds up; Venom Spiders (cave spiders) below 40% |
| **The Storm Ronin** | Fast zombie, copper bolt-trimmed chainmail, lightning-rod head, netherite sword | Lightning, dashes behind you, a knockback slam; Speed II below 50% |

The Dreadbound and the Champion have a `boss:` section too, for their health bar and kill announcement, but no abilities, so they fight as before. Both glow in their own color, leave particle trails, and show a health bar to players within 40 blocks (`health-bar-range`). When one dies, the server is told who landed the final blow (`death-message`, placeholders `<mob>` and `<killer>`).

```yaml
    boss:
      health-bar: RED            # boss bar color, or none
      particle: FLAME            # any Bukkit particle name
      particle-count: 4
      death-message: "<gold>🔥 <yellow><killer></yellow> struck the final blow on <bold><mob></bold>!"
      abilities:
        - { type: slam, cooldown: 9, radius: 5, damage: 7, power: 1.0, fire-seconds: 4, message: "<gold><mob> slams the ground!" }
        - { type: summon, at-health: [75, 25], summon: molten_spawn, count: 3 }
        - { type: summon, at-health: [50], summon: ember_blaze, count: 2 }
```

| Ability | What it does | Main options |
| --- | --- | --- |
| `slam` | Damages and knocks back every player within `radius`, optionally setting them on fire. | `radius`, `damage`, `power`, `fire-seconds` |
| `fireball` | Shoots small fireballs at its target. | `count` (1 to 5, fanned out), `min-range` (only at targets at least this far) |
| `aura` | Gives every player within `radius` a potion effect and/or fire and damage. | `effect`, `level`, `duration`, `fire-seconds`, `damage` |
| `summon` | Spawns minions (any mob profile) around itself. Minions die with the boss and belong to the same event. With `at-health`, it fires once each time the boss drops to one of those health percentages (a wave), instead of on a cooldown. | `summon`, `count`, `max-alive`, `radius`, `at-health` |
| `teleport` | Teleports behind its target. | `range` |
| `lightning` | Strikes its target with lightning. | `damage`, `fire-seconds` |
| `empower` | Gives the boss itself a potion effect (e.g. Speed) while it lasts. | `effect`, `level`, `duration` |

Every ability has `cooldown` (seconds), `range` (how far its target may be, default 16), `below-health` (only used at or below this % of health, default 100) and an optional `message` shown in the action bar to nearby players. `slam`, `aura` and `lightning` can also apply an `effect`, `fire-seconds` and `freeze-seconds` (powder-snow freezing) to the players they hit, and `particle` changes an ability's look. A boss uses at most one ability per half second, targeting the player it is fighting or the nearest survival/adventure player. Bosses work anywhere: in events (`boss:` in an event) and from the spawn menu. They keep their behavior when their chunk unloads and reloads.

**Summon waves**: every bundled boss summons a wave of its own minions at 75%, 50% and 25% health (2, 2 and 3 mobs; 3 each for weak ones like Molten Spawn and Venom Spiders), so even a fast kill sees them. A wave ignores cooldowns, `below-health` and `max-alive`, and spawns even when no player is in range. Waves are at least `wave-gap-seconds` apart (boss section, default 10), so a big hit past two thresholds doesn't bring both at once. If no mob can be placed (no room, or a protection plugin blocks it), it retries for 3 seconds, then logs a warning and skips that wave.

**Themed escorts**: each boss battle brings 8 of its boss's own troops, at most half of them ranged. Minions are kept at about a Forsaken Grunt's strength (6-7 damage a hit, 20-34 health, little armor, plain or Power I bows, no zombie reinforcements), so the boss stays the real fight. Boss battles set `mobs-per-player: 0.2` (any event can): the escort grows 20% per extra player instead of the global 35%.

| Boss | Escort | 75% wave | 50% wave | 25% wave |
| --- | --- | --- | --- | --- |
| Forsaken Champion | 5 Forsaken Guards, 3 Forsaken Archers | 2 Guards | 2 Guards | 3 Guards |
| Molten Warden | 6 Cinder Thralls (fire-proof husks), 1 Ember Blaze, 1 Molten Spawn | 3 Molten Spawn | 2 Ember Blazes | 3 Molten Spawn |
| Cosmic Wraith | 4 Cosmic Shades, 4 Astral Archers | 2 Shades | 2 Astral Archers | 3 Shades |
| Hollow Reaper | 5 Restless Dead, 2 Grave Archers, 1 Lost Soul | 2 Lost Souls | 2 Restless Dead | 3 Lost Souls |
| Frost Jarl | 4 Frozen Thralls, 4 Frost Wisps | 2 Frost Wisps | 2 Frozen Thralls | 3 Frozen Thralls |
| Storm Ronin | 8 Storm Disciples | 2 Storm Breezes | 2 Storm Disciples | 3 Storm Disciples |
| Venom Stalker | 6 Blighted Husks, 2 Venom Bogged (poison arrows) | 3 Venom Spiders | 2 Blighted Husks | 3 Venom Spiders |

**Players only**: FemMobs mobs (event mobs, bosses, minions, spawn-menu mobs) only target players. They ignore villagers, iron golems, animals and pets, even ones that attack them, and their weapons, arrows and fireballs don't hurt them.

Loot comes from FemItems: each boss and minion has its own scoreboard tag (`forsaken.<profile>`, e.g. `forsaken.frost_jarl`, `forsaken.lost_soul`) for FemItems drop rules.

**Fight reports** (`fight-reports` in config.yml): every real event is saved to `plugins/FemMobs/fights/` when it ends, as a YAML file per event: each player's gear (armor tier, Protection, weapon, shield), hearts taken and from what, damage dealt, kills, deaths, golden apples and potions, and who got the loot. Players are saved as "Player 1", "Player 2", ... with no names or UUIDs. `/femmobs fights [days]` averages them by event, armor tier and group size, and saves that to `plugins/FemMobs/fights-summaries/`. Reports older than `keep-days` (default 30) are deleted.

**Who gets the loot** (`boss-loot` in config.yml): a boss's custom drops (FemItems items: its weapon, gear, platinum) go to one player; normal drops (rotten flesh, bones, ...) and XP fall on the ground as usual for anyone. By default (`mode: top-damage`) the loot goes to whoever dealt the most damage, so nobody can steal the loot with the final blow. `last-hit` gives it to the killer, `everyone` turns this off. The custom drops go straight into that player's inventory, so nothing lies on the ground for hoppers or other players to take. Whatever doesn't fit drops at their feet, glowing, and only they can pick it up for `free-after-seconds` (default 60), then anyone can. The winner is told the loot is in their inventory (`boss-loot-received` and `boss-loot-full` in messages.yml). If that player has left, died or is more than 96 blocks away, the next one in line gets it. This also covers the boss of an event, such as the Dreadbound in its Assault. Event rewards are shared as before. When 2 or more players fought it, they're told who got the loot and with what share of the damage (`boss-loot-given` in messages.yml).

**Shared items** (`shared-items`, default platinum nuggets) are split by damage instead: everyone who did at least `shared-min-damage` % (default 10) gets a cut by their share of the damage, at least 1, with what rounding leaves over going to the winner. The pot is what the boss dropped plus `shared-helper-bonus` % (default 25) of it for each helper, so a group isn't paid less than a solo kill. Example: 6 nuggets, three players with 60/30/10% of the damage: pot 9, cuts 6, 2 and 1.

The loot is taken right after FemItems (2.46.0 or newer) rolls it, before enchants that pull drops into the killer's inventory (such as FemEnchants' Telekinesis), which would otherwise give everything to the final blow. The killing blow marks the winner on the boss (`femmobs:loot_winner`) for FemItems' first-kill trophies.

**No building near a boss** (`boss-loot.no-building-radius`, default 32 blocks): players can't place blocks or empty buckets near a living boss, so nobody pillars up out of reach or walls it in (`boss-no-building` in messages.yml; `femmobs.admin` can). `0` turns it off.

## Server events

An event spawns mobs around wherever you're standing, tells the whole server roughly where, and removes whatever is left when time runs out. Events are templates in `config.yml` under `events`; the place is chosen when you start one.

Start one with `/event start invasion 15` (mobs spawn up to 15 blocks from you in every direction, a circle 30 blocks across) or from **/femmobs gui → Events**, which offers 10 to 150 block radii. The radius must be between 5 and `max-event-radius` (default 200). Each event can run once at a time; different events can run together.

While an event runs:

- **Spawning**: each mob goes to a random spot in the circle, on solid ground near your height (the surface, or open floor near you in caves and the Nether), never in water or lava, and at least 3 blocks from any player. Chunks load in the background first.
- **Announcements** go to everyone and stay short, each starting with the event's difficulty label: a start line with the location and biome (*[Hard] ⚔ Dreadbound Assault at X 1200, Z -2800 (Plains) · 12 minutes*), a 1-minute warning, and **one** end line that also carries the leaderboard, rewards and drop cleanup (*[Hard] ⚔ Dreadbound Assault cleared! · 🏆 Lucy 14 · Max 9 · 🎁 3 rewarded · drops vanish in 60s*).
- **Boss bar**: players within the circle (plus 16 blocks) see the event name, time left, and mobs remaining.
- **End**: when time runs out, or, in `fixed` mode, as soon as every mob is killed. Remaining mobs are removed, and the end line lists the top killers.

Event fields:

| Field | Meaning |
| --- | --- |
| `name`, `icon` | Shown in announcements and the menu. |
| `mode` | `fixed` (default): spawn `mobs` once; the event ends early when all are killed. `keep-population`: keep about `mobs` alive, spawning replacements every `respawn-seconds` (up to 5 at a time). |
| `mobs` | Fixed: total mobs. Keep population: how many stay alive. At most `max-mobs-per-wave`. Ignored when the roster uses `amount`. |
| `duration-seconds` | How long the event lasts (10 to 86400). |
| `roster` | Either `{ profile, weight }` entries, where each mob is picked at random and weights are relative chances, or `{ profile, amount }` entries for exact numbers (the total is their sum; in keep-population mode each profile is kept at its amount). Use one style per event. |
| `boss` | Optional profile that spawns once at the start, on top of the roster. For no boss, leave it out or write `boss: none`. |
| `warnings-seconds` | Time-left announcements, e.g. `[300, 60]`. |
| `boss-bar-color` | `PINK`, `BLUE`, `RED`, `GREEN`, `YELLOW`, `PURPLE`, or `WHITE`. |
| `leaderboard-size` | How many top killers to list at the end (0 hides it). |
| `glowing` | Event mobs get a glowing outline visible through blocks so players can find them (default `true`). Spawned mobs only glow if their profile sets `glowing: true`. |
| `rewards` | Participation rewards: console commands run when the event is won (cleared, or survived to the end in `keep-population` mode). `everyone` runs for each player who damaged the event's mobs, `top` once more for the player with the most kills. Only given when at least `min-players` (default 2) took part, so solo runs get just the mob drops and XP. `<player>` is replaced with the player's name, so loot can come from FemItems too (`femitems give <player> custom:...`). |
| `location-rounding` | Coordinates in messages are rounded to this many blocks (default 50). |
| `messages` | Optional per-event versions of the messages in messages.yml; anything not set here comes from messages.yml. Overrides for `start`, `warning`, `end-time`, `end-cleared`, `end-stopped`, the end-line parts `leaderboard`, `leaderboard-entry`, `rewards`, `rewards-solo`, `drop-cleanup`, and `boss-bar`. Placeholders: `<difficulty>` (the colored `[Easy]`-style label), `<event>`, `<location>`, `<time>`, `<mobs>`, `<radius>`; the leaderboard adds `<entries>`, `<player>`, `<kills>`. The bundled config lists the defaults. |

Event mobs keep their profile tags (FemItems loot works) and also get `femmobs.event.<event>`, so FemItems can give event-only drops. They never despawn on their own while the event runs, and leftovers after a restart are removed by the cleanup described below.

**Drop cleanup.** Items dropped by an event's regular mobs (including FemItems loot) are tracked. When the event ends the server is told they vanish in `drop-cleanup-seconds` (default 60, `0` keeps them), and whatever nobody picked up is then removed. Drops from bosses (the event's `boss` and any mob with a `boss:` section) are never removed, and tracked drops never merge with other items, so players' own items are never touched.

**No-spawn zones.** `no-spawn-zones` lists X/Z boxes (full height) where event mobs never spawn, nor within `buffer` blocks (default 16) of them. The bundled zone is the spawn region, -100..100 on X and Z in `world`. Events started inside a zone spawn mobs only in the part of their area outside it, and refuse to start if the whole area is inside; scheduled events pick spots whose whole area is clear. Mobs from the spawn menu are not affected, and mobs can still walk into a zone after spawning.

```yaml
no-spawn-zones:
  buffer: 16
  zones:
    spawn: { world: world, min-x: -100, min-z: -100, max-x: 100, max-z: 100 }
```

### Automatic events

`event-schedule` starts events by itself. It is **disabled** by default; set `enabled: true` and run `/femmobs reload`.

| Field | Meaning |
| --- | --- |
| `every-minutes`, `random-minutes` | Time between events, give or take a random amount (default 60 ± 10). The next start time survives restarts. |
| `min-players` | Skip (and look again 5 minutes later) when fewer players are online (default 3). Also skipped while any event is running. |
| `world`, `center-x`, `center-z`, `min-distance`, `max-distance` | Events start at a random spot this many blocks from the center (default 200 to 500 from 0 0 in `world`), on open ground (never water or lava). |
| `radius` | Event radius for scheduled events (default 30). |
| `events` | Relative chances per event key, e.g. `grunt_invasion: 35`, `cosmic_wraith_battle: 2`. |

Scheduled events announce their **exact** coordinates and biome so players can head straight there. `/event schedule` shows the state, the next start, and each event's chance; `/event schedule now` starts one immediately (ignoring `enabled` and `min-players`) for testing.

## Structure respawns

The `structures:` section brings back the mobs a structure was built with that vanilla never respawns, so every player who explores one still finds them. The defaults are vanilla mobs only: woodland mansions (vindicators and evokers), ocean monuments (elder guardians), end cities (shulkers), bastion remnants (piglin brutes and piglins), and strongholds, temples, ancient cities, igloos, mineshafts, trail ruins, beached shipwrecks and ruined portals with the vanilla mobs that fit them. Turn it on or off with `structures.enabled`, `/structure toggle`, or `/femmobs gui` → **World mobs**. Each type under `structures.types` has its own `enabled` switch too.

- **Triggered by players, not timers.** Every `check-interval-seconds`, FemMobs looks up which configured structure each online player is standing in (once per chunk, then cached). Structures nobody is in cost nothing.
- **Waves, not a crowd.** Up to `spawn-per-check` mobs at a time appear on a floor inside the structure's rooms, `min-spawn-distance` to `max-spawn-distance` blocks from a player, until `max-alive` are alive (plus `extra-per-player` for each other player inside). One visit has `mobs-per-clear` mobs in total.
- **Cleared and resting.** Once `clear-percent` of them are killed, the structure rests for `cooldown-minutes`. Players inside get the `structures.cleared` message; anyone who walks in while it rests gets `structures.recently-cleared` once, saying when the mobs return. Cooldowns are saved in `structures.yml`.
- **Light on the server.** `max-mobs-total` caps structure mobs server-wide. Their mobs are never saved with the chunk, are removed after `despawn-after-empty-seconds` with nobody inside (progress is kept for 30 minutes), and stop spawning while TPS is below `min-tps` (Paper only). Players in creative or spectator don't trigger anything.
- **Mobs** are vanilla mob types or FemMobs profiles with relative chances: the defaults are vanilla only, but any type can get your own mobs (e.g. `grunt: 2`). Structure mobs don't glow, even profiles that glow in events (`structures.glowing`). A visit left for 30 minutes with half its kills done still rests half its cooldown, and mobs more than 32 blocks outside their structure are removed (they come back later). They carry the tags `femmobs.structure` and `femmobs.structure.<type>`, so FemItems drop rules can match them.

## Mob stacking

The `mob-stacking:` section merges mobs of the same kind standing within `merge-radius` blocks into one mob with a count, shown as its name (`x5 Zombie`, text in `messages.yml` under `stacking.name`). Killing it kills one; the rest stand up in its place with the same tags. Turn it on or off with `mob-stacking.enabled`, `/stacking toggle`, or the **World mobs** menu.

- Only mobs from **natural spawning**, **mob spawners** and **structure respawns** stack, each up to its own `max-stack` size. Event mobs, bosses, mobs from `/mob`, and named, tamed, leashed or ridden mobs never stack, nor do the types in `ignore-types`.
- **Farm animals never stack** (`stack-animals: false`, the default): anything that breeds (cows, sheep, pigs, chickens, horses, ...) stays a single animal so players can breed it. Animal stacks made before 2.1.9 split back into single animals when a player comes near or right-clicks one.
- New mobs merge as they spawn. Every `check-interval-seconds`, mobs near players that walked together merge too (0 = only at spawn).
- `max-stack.natural` is kept low on purpose: vanilla's mob cap counts a stack as one mob, so big natural stacks would mean many more mobs at night.
- A stack can't be named with a name tag. The count is saved on the mob, so stacks survive restarts.

## Custom traders

Build villagers and wandering traders with your own trades, save them, and spawn them in front of you. Everything is done in chat with clickable buttons; nothing has to be typed into a config file.

| Command | What it does |
| --- | --- |
| `/villager create <name>` | Starts building a new trader. Names use `a-z`, `0-9`, `_` and `-`. |
| `/villager edit <name>` | Reopens a saved trader in the builder. |
| `/villager spawn <name>` | Spawns a saved trader a few blocks in front of you, facing you. |
| `/villager apply <name>` | Replaces the trades of the villager or wandering trader you're looking at (within 8 blocks). Its look and level are kept. |
| `/villager list` | Lists saved traders with Spawn and Edit buttons. |
| `/villager delete <name>` | Deletes a saved trader. Already spawned traders keep their trades. |
| `/villager` | Shows your current draft again, or this command list. |

The builder shows one part at a time. Click a part in the step bar to jump to it, or use **Back** / **Next**:

1. **Type**: villager or wandering trader.
2. **Profession**: armorer to weaponsmith (villagers only; unemployed and nitwit can't trade).
3. **Biome look**: desert, jungle, plains, savanna, snow, swamp, taiga (villagers only).
4. **Level**: Novice to Master badge (villagers only).
5. **Name & behavior**: optional name (MiniMessage colors work, e.g. `<gold>Bob`), and toggles for *Stay in place* (no AI; trading still works), *Can't be hurt*, *Silent*, and *Never despawns*.
6. **Trades**: add, edit, reorder, or remove trades. For each trade, hold an item and click **Use hand** to set **Cost 1**, optional **Cost 2**, and **Result**. The item is copied exactly, including amount, name, lore, enchantments, and custom plugin items. Each trade also has **Uses** (unlimited by default, because summoned traders can't restock), **Villager XP**, and **Fixed price** (on by default: reputation, discounts, and demand never change the price).
7. **Review**: summary, **Save**, and **Spawn preview** (spawns the draft without saving).

Drafts live in memory until you save or discard them. Saved traders are written to `plugins/FemMobs/traders.yml`; items are stored in Paper's binary item format so they come back exactly, which is why trades are edited in-game rather than in the file.

Spawned and applied traders get the tag `femmobs.trader`. Tagged villagers never gain random trades on level-up and never lose or change their job, and villagers are given the XP their level needs so they keep their profession without a job site. Wandering traders with *Never despawns* have no despawn timer.

## NPCs and dialogs

NPCs that stand in place, look at nearby players, and do something when right-clicked: open a dialog, open a FemQuests questline, send a message, run commands or play a sound. By default an NPC is a **mannequin**, a player-shaped entity with any player's skin, so no extra plugin (FancyNpcs, Citizens) is needed. Any other living entity type works too (villager, zombie, ...).

NPCs are saved in `plugins/FemMobs/npcs.yml`. Like FancyNpcs, they are **packet-only**: no entity exists in the world, so they cost the server almost nothing (nothing ticks, is saved or keeps chunks loaded). Each player within 48 blocks is sent the NPC and sees it turn to look at them. On first start that file holds the server's quest givers from the old FancyNpcs setup (Jade, Hilda, Farmer Joe, Jack, Experius, Old Finn, The Arcane Brewer, Kyle) with their names, held items and `quest`, but **no location**: an NPC without a location isn't spawned anywhere until you stand at its spot and run `/npc movehere <id>` (`/npc list` shows them as `[not placed]`). In the file, plain held items are just a material name (`hand: IRON_AXE`); items with a name or enchantments are saved as base64 by `/npc equip`. Nothing is saved into the world, so deleting or editing an NPC never leaves an old copy behind. They can't be hurt, pushed, traded with or renamed. `/npc list` shows `[seen by N]` while players are near one, else `[placed]`.

| Command | What it does |
| --- | --- |
| `/npc create <id> [name]` | Spawns an NPC where you stand, facing your direction, with your skin. Ids use `a-z`, `0-9`, `_` and `-`. The name is MiniMessage (`<gold>Jack`; `&6` codes work too). |
| `/npc set <id> <option> <value>` | Changes one setting (see the table below). `none` clears a value. The NPC respawns with it right away. |
| `/npc equip <id> <slot>` | Gives the NPC a copy of the item in your hand: `hand`, `off_hand`, `head`, `chest`, `legs`, `feet`. With an empty hand the slot is cleared. |
| `/npc action <id> [add <action> \| remove <n> \| clear]` | Lists, adds or removes the NPC's click actions. |
| `/npc movehere <id>` | Moves the NPC to where you stand. |
| `/npc tp <id>` | Teleports you to the NPC. |
| `/npc copy <id> <new id>` | Copies an NPC to where you stand. |
| `/npc info <id>` / `list` | Shows one NPC's settings, or every NPC (`[seen by N]` while players are near it). |
| `/npc remove <id>` | Deletes the NPC. |
| `/npc import quests [here]` | Places every questline's unplaced NPC (the bundled ones keep their skin and settings) and creates one for a questline that has none, with `quest` already set. Each stands at its FancyNpcs NPC's spot with its skin, glow and size (when FancyNpcs has it), else at the quest file's `npc.location`. With `here` they stand in a circle around you instead. Questlines with no known spot are skipped and listed; NPCs already placed are never moved. |
| `/npc skins` | Lists the skin images and whether each is uploaded. |

| Option | Values | Default |
| --- | --- | --- |
| `name` | MiniMessage text shown above the NPC | the id |
| `skin` | an image in `plugins/FemMobs/skins/` (`miner.png`), an image URL, a player name (`Notch`), `texture:<value>[:<signature>]`, or `none` for the default skin | your skin |
| `slim` | `true` for the slim (Alex) arm model | `false` |
| `type` | any living entity type (`mannequin`, `villager`, `zombie`, ...) | `mannequin` |
| `show-name` | show the name above the head | `true` |
| `description` | mannequins only: the small line under the name | none |
| `look-at-players` / `look-distance` | turn the head to the nearest player within this many blocks | `true` / `6` |
| `glowing` / `glow-color` | outline and its color (`gold`, `aqua`, ...; white on Folia) | off |
| `scale` | size, 0.0625 to 16 | `1` |
| `pose` | e.g. `crouching`, `sleeping`, `swimming` (tab completion lists the poses mannequins allow) | standing |
| `collidable` | players bump into it | `false` |
| `dialog` | the dialog a right-click opens | none |
| `quest` | the FemQuests questline this NPC gives out | none |
| `cooldown` | seconds between clicks per player | `1` |
| `permission` | only players with this permission can use the NPC | none |

**Skins from images.** Like FancyNpcs: put a 64x64 skin `.png` in `plugins/FemMobs/skins/` and run `/npc set <id> skin <file>.png` (set `slim true` first for thin arms). FemMobs uploads the image to [MineSkin](https://mineskin.org) once, which turns it into a skin every player sees, and caches the result in `skin-cache.yml`; until then the NPC wears the default skin. Changing the image uploads it again. `/npc skins` lists the images and whether each is ready. It works without an account; with many uploads, a free MineSkin API key in `config.yml` (`npcs.mineskin-api-key`) raises the rate limit. The server's NPC skins are bundled and copied into the folder on first start.

**What a right-click does.** If the NPC has actions, they run in order. Without actions it opens its `dialog`, or else its `quest`. Each click also counts for FemQuests `talk` objectives under the NPC's id, its plain name and its questline.

**Actions** run on a right-click (`/npc action <id> add <action>`) and from dialog buttons; the list is under [Dialogs and conversations](#dialogs-and-conversations).

### Dialogs and conversations

Dialogs are what NPCs say. Each `.yml` file in `plugins/FemMobs/dialogs/` (subfolders too) holds any number of them; one file per NPC works well. On first start the folder gets `examples.yml` (every option, with comments, and a conversation that remembers you), `quests.yml` (an intro for every quest NPC, see below) and `travel.yml` (the bus driver's travel menu). Each bundled file is copied once, so one you delete doesn't come back. Edit them and run `/femmobs reload`.

A dialog is shown either as a **conversation in chat** (`style: chat`, the default): the NPC's lines as "Jack » ..." with clickable `[ answers ]`, styled exactly like FemQuests' conversations; or as a **dialog window** (`style: window`): Paper's screen with buttons and fields (Minecraft 1.21.6+). The default is `dialogs.default-style` in `config.yml`. Only the newest dialog's buttons work, so old chat buttons can't be clicked again.

| Command | What it does |
| --- | --- |
| `/dialog list` | Every dialog and its file; click one to try it. |
| `/dialog open <dialog> [player]` | Opens a dialog for you or another player (also from the console, command blocks or other plugins). |
| `/dialog memory <player> [set <flag> \| unset <flag> \| clear]` | What conversations remember about a player (a name or UUID). |
| `/dialog import` | Converts FancyDialogs `.json` dialogs (from `plugins/FancyDialogs/data/dialogs/` and `plugins/FemMobs/dialogs/import/`) into `dialogs/fancydialogs.yml`. |

```yaml
jack_hello:
  title: "<npc>"                 # default: the NPC's name
  style: chat                    # chat or window
  redirect:                      # checked first: open another dialog instead
    - if: jack.met
      to: jack_again
  text:
    - "Oh, a new face! I'm Jack."
    - text: "<gray>You look like you can swing an axe.</gray>"
      if: permission some.rank   # a line only some players see
  on-open: ["set jack.met"]      # remember that this player met Jack
  buttons:
    - label: "Got any work?"
      if: quest-npc
      actions: [quest]           # opens Jack's FemQuests questline
    - label: "Who are you?"
      goto: jack_about           # opens another dialog
    - label: "Can I have some wood?"
      if: "!jack.gave_wood"       # only until he has given it
      actions: ["console give {player} oak_log 16", "set jack.gave_wood"]
    - label: "Bye"
  footer:                        # small print under the answers (a window shows it above its buttons)
    - "<gray><i>* Jack only gives wood once."
```

**Text**: MiniMessage and `&` codes. Placeholders: `<player>`, `<npc>` (the NPC's name), `{player}`, `{npc}` (its id), `{<field key>}` and PlaceholderAPI `%placeholders%`.

**Actions** (dialog buttons, `on-open`, `close-actions`, and NPC actions):

| Action | Example |
| --- | --- |
| `message <text>` | `message <gray>The guard nods at <player>.` |
| `command <command>` | `command spawn`: runs as the player, with their permissions |
| `console <command>` | `console give {player} bread 3` |
| `sound <key> [volume] [pitch]` | `sound entity.villager.yes` |
| `goto <dialog>` (or `dialog <dialog>`) | `goto town_info`; on a button, `goto: town_info` is the short form |
| `random <a>,<b>,<c>` | opens one of them at random |
| `set <flag>` / `unset <flag>` | remembers or forgets something about this player |
| `quest [questline]` | opens the NPC's own FemQuests questline, or the one named (`then: quest` runs it right after the dialog's lines) |
| `server <name>` | sends the player to another server (Velocity/BungeeCord) |
| `close` | closes the dialog window |

FancyDialogs' action names (`player_command`, `console_command`, `open_dialog`, `open_random_dialog`, `send_to_server`) work too.

**Conditions** (`if:` on lines, buttons, fields and redirects; a list means all of them; `!` in front means "not"):

| Condition | True when |
| --- | --- |
| `jack.met` (or `flag jack.met`) | the player has this memory flag |
| `permission <node>` | the player has the permission |
| `chance 25%` | random |
| `match {color} = red` | two texts are equal after placeholders (ignoring case) |
| `quest-npc` | the NPC gives out a FemQuests questline |

**Memory**: flags are remembered per player for good (`dialog-memory.yml`, survives restarts). Name them after the NPC (`jack.met`, `jack.gave_wood`) so they don't clash.

**Fields** (window style only): `inputs:` with `type: text` (`initial`, `max-length`, `max-lines`), `select` (`options` with `value`, `display`, `initial`), `checkbox` (`initial: true`) or `number` (`min`, `max`, `step`, `initial`). What the player entered is `{key}` in the actions of the button they press, and in the dialogs those open. See `example_form` in `examples.yml`.

**Window options**: `close` (close button label), `close-actions`, `columns` (buttons per row), `can-close-with-escape`, and `width` on buttons and fields.

### Quest NPCs (FemQuests)

An NPC gives out a FemQuests questline with `quest: <questline>` in `npcs.yml` (the quest file's name without `.yml`; `/npc set jack quest timber`, tab completion lists them). What a right-click does then:

- **Only `quest:`**: straight into the FemQuests conversation (offer, progress, turn-in).
- **`quest:` and `dialog:`** (how the bundled quest NPCs are set up): the NPC says its dialog first, and `then: quest` in that dialog continues into the FemQuests conversation in the same chat, so it reads as one conversation:

```yaml
# npcs.yml                      # dialogs/quests.yml
jack:                           jack:
  quest: timber                   title: "Jack"
  dialog: jack                    text:
                                    - text: "Ah, a new face! I'm Jack."
                                      if: "!jack.met"   # only the first time
                                  on-open: ["set jack.met"]
                                  then: quest
```

  The first time a player talks to Jack, he introduces himself and the quest offer follows. After that the greeting is skipped and he goes straight to his quests. Drop the `if:` to have him say it every time, or give the dialog buttons and put `actions: [quest]` on one of them to let the player choose first (`quest_giver` in `examples.yml`).
- **Only `dialog:`**: a normal conversation that never touches FemQuests (the bus driver).

To add a quest NPC: `/npc create <id> <name>`, `/npc set <id> quest <questline>`, copy one of the intros in `dialogs/quests.yml` under the new id, `/npc set <id> dialog <id>`, then `/femmobs reload`.

FemQuests then uses this NPC's real position in its "return to Jack (x, y, z)" messages, boss bar and `/femquests npc list`. If the quest file still names a FancyNpcs NPC that exists, that one wins. Both plugins find each other at runtime; either works without the other.

**Finding them again**: when a player has a quest ready to turn in, that quest's NPC glows for them (only them), in gold by default, so it's easy to spot from a distance. It stops once the quest is handed in. `npcs.glow-when-quest-ready` and `npcs.quest-ready-glow-color` in config.yml; needs FemQuests 1.6.2 or newer.

## Scheduling and cleanup

Folia region tasks spawn each mob in the region that owns its location. Each running event stores only the UUIDs of its living mobs and a unique scoreboard tag (`femmobs_<id>`) placed on them. A mob stops counting when it dies or is removed any other way (void, `/kill`, despawn), so an event cannot wait forever for a mob that no longer exists. Unloading a chunk does not count. If a husk or zombie converts in water, the converted mob keeps counting.

Event mobs left behind when their event no longer exists (server restart, crash, or plugin reload) are removed automatically when their chunk loads, and by a sweep near online players one second after the plugin enables. `/femmobs cleanup` runs that sweep manually. On Paper, disabling the plugin removes running event mobs right away; Folia doesn't allow that during shutdown, so on Folia they are removed by the load-time cleanup instead.

There is no static plugin reference or cached menu inventory. The `max-mobs-per-wave` cap bounds the number of simultaneous spawn tasks one event creates.

## Build

- IntelliJ IDEA: run the shared **Clean Build Plugin** Gradle configuration.
- Windows: run `build-plugin.bat`, which invokes the Gradle wrapper with Java 25 and runs `clean build`.
- The output JAR bundles Kotlin's runtime, so the server does not require a separate Kotlin plugin.
