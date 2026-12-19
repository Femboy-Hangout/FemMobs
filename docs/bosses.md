# Bosses

[Back to the README](../README.md)

## The bundled bosses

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

## Boss settings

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

## Abilities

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

**Armour against abilities**: with `boss-abilities-ignore-armor: true` (the default), slams, auras and lightning skip armour points; Protection, Resistance and difficulty still reduce them. Armour shrinks small hits the most, so without this a 6-damage lightning strike would barely scratch netherite. `false` makes abilities hit like melee.

**More players, more health**: bosses get more health for every extra player in the fight. See [Scaling with players](events.md#scaling-with-players).

## Your own abilities (`do:`)

Instead of a `type:`, an ability can list its own steps under `do:`; they run in order each time it's used. It takes the same `cooldown`, `below-health`, `range` (how far its target may be) and `message` as the ready-made ones, plus an optional `name` that menus and `/femmobs simulate` show.

```yaml
abilities:
  - name: frost-nova
    cooldown: 12
    below-health: 70
    message: "<aqua><mob> calls the frost!"
    do:
      - particle: snowflake
        count: 60
        spread: 4
      - sound: entity.player.hurt_freeze
        pitch: 0.6
      - damage: 6
        targets: nearby
        radius: 6
      - effect: slowness
        level: 2
        duration: 4
        targets: nearby
        radius: 6
      - knockback: -1        # negative pulls the target in
  - name: call-the-pack
    cooldown: 20
    do:
      - summon: frost_thrall
        count: 2
        max-alive: 4
      - heal: 20
```

Each step is one action with its value, plus the options it uses:

| Step | Value | Options |
| --- | --- | --- |
| `damage` | amount | |
| `heal` | amount (default on the boss itself) | |
| `knockback` | power, -4 to 4 (negative pulls) | |
| `effect` | effect (`slowness`, `minecraft:wither`, ...) | `level`, `duration` (seconds, default 3) |
| `fire`, `freeze` | seconds | |
| `lightning` | `true` (a lightning bolt that does no damage on its own; add a `damage` step) | |
| `particle` | particle (`flame`, `snowflake`, ...), at the boss by default | `count` (20), `spread` (blocks, 1) |
| `sound` | sound (`entity.blaze.shoot`, ...), at the boss by default | `volume` (1), `pitch` (1) |
| `projectile` | `small_fireball`, `fireball`, `arrow`, `snowball`, `wither_skull`, ... shot at the target (exploding ones hurt players but never break or burn blocks) | `count` (1), `spread` (degrees, 8), `speed` (1.2) |
| `summon` | mob profile | `count` (1), `max-alive` (4), `radius` (4) |
| `teleport` | `behind-target` | |

`targets:` says who a step works on: `target` (the player the ability picked, the default), `nearby` (every player within `radius` of the boss, default 5) or `self` (the boss; the default for `heal`, `particle`, `sound`). Damage counts as the boss's ability damage, so `boss-abilities-ignore-armor`, fight reports and instance difficulty apply as with the ready-made abilities. An ability is only used (cooldown and message) when a step that does something reaches someone, so one that only hits nearby players waits until a player is close. A mistake (an unknown step, effect or particle) fails the reload with the file and step; a `summon` of a mob that isn't in `mobs/` leaves that ability out with a warning.

## Summon waves

 every bundled boss summons a wave of its own minions at 75%, 50% and 25% health (2, 2 and 3 mobs; 3 each for weak ones like Molten Spawn and Venom Spiders), so even a fast kill sees them. A wave ignores cooldowns, `below-health` and `max-alive`, and spawns even when no player is in range. Waves are at least `wave-gap-seconds` apart (boss section, default 10), so a big hit past two thresholds doesn't bring both at once. If no mob can be placed (no room, or a protection plugin blocks it), it retries for 3 seconds, then logs a warning and skips that wave.

## Themed escorts

 each boss battle brings 8 of its boss's own troops, at most half of them ranged. Minions are kept at about a Forsaken Grunt's strength (6-7 damage a hit, 20-34 health, little armor, plain or Power I bows, no zombie reinforcements), so the boss stays the real fight. Boss battles set `mobs-per-player: 0.2` (any event can): the escort grows 20% per extra player instead of the global 35%.

| Boss | Escort | 75% wave | 50% wave | 25% wave |
| --- | --- | --- | --- | --- |
| Forsaken Champion | 5 Forsaken Guards, 3 Forsaken Archers | 2 Guards | 2 Guards | 3 Guards |
| Molten Warden | 6 Cinder Thralls (fire-proof husks), 1 Ember Blaze, 1 Molten Spawn | 3 Molten Spawn | 2 Ember Blazes | 3 Molten Spawn |
| Cosmic Wraith | 4 Cosmic Shades, 4 Astral Archers | 2 Shades | 2 Astral Archers | 3 Shades |
| Hollow Reaper | 5 Restless Dead, 2 Grave Archers, 1 Lost Soul | 2 Lost Souls | 2 Restless Dead | 3 Lost Souls |
| Frost Jarl | 4 Frozen Thralls, 4 Frost Wisps | 2 Frost Wisps | 2 Frozen Thralls | 3 Frozen Thralls |
| Storm Ronin | 8 Storm Disciples | 2 Storm Breezes | 2 Storm Disciples | 3 Storm Disciples |
| Venom Stalker | 6 Blighted Husks, 2 Venom Bogged (poison arrows) | 3 Venom Spiders | 2 Blighted Husks | 3 Venom Spiders |

## Players only

 FemMobs mobs (event mobs, bosses, minions, spawn-menu mobs) only target players. They ignore villagers, iron golems, animals and pets, even ones that attack them, and their weapons, arrows and fireballs don't hurt them.

## Loot

Loot comes from FemItems: each boss and minion has its own scoreboard tag (`forsaken.<profile>`, e.g. `forsaken.frost_jarl`, `forsaken.lost_soul`) for FemItems drop rules.

## Fight reports

**Fight reports** (`fight-reports` in config.yml): every real event, and every [instance](instances.md) run with players in it (boss arenas included), is saved to `plugins/FemMobs/fights/` when it ends, as a YAML file per fight: each player's gear (armor tier, Protection, weapon, shield), hearts taken and from what, damage dealt, kills, deaths, golden apples and potions, and who got the loot. Players are saved as "Player 1", "Player 2", ... with no names or UUIDs. `/femmobs fights [days]` averages them by event, armor tier and group size, and saves that to `plugins/FemMobs/fights-summaries/`. Reports older than `keep-days` (default 30) are deleted. An instance run's report has its kind (`arena`, `dungeon`, `maze`) as `difficulty`, plus `instance-difficulty`, `scheduled` and `boss-killed`. When an event runs out of time with mobs left, the server log lists them and where they were (`mobs-left` in the report counts them).

## Who gets the loot

**Who gets the loot** (`boss-loot` in config.yml): a boss's custom drops (FemItems items: its weapon, gear, platinum) go to one player; normal drops (rotten flesh, bones, ...) and XP fall on the ground as usual for anyone. By default (`mode: top-damage`) the loot goes to whoever dealt the most damage, so nobody can steal the loot with the final blow. `last-hit` gives it to the killer, `everyone` turns this off. The custom drops go straight into that player's inventory, so nothing lies on the ground for hoppers or other players to take. Whatever doesn't fit drops at their feet, glowing, and only they can pick it up for `free-after-seconds` (default 60), then anyone can. The winner is told the loot is in their inventory (`boss-loot-received` and `boss-loot-full` in messages.yml). If that player has left, died or is more than 96 blocks away, the next one in line gets it. This also covers the boss of an event, such as the Dreadbound in its Assault. Event rewards are shared as before. When 2 or more players fought it, they're told who got the loot and with what share of the damage (`boss-loot-given` in messages.yml).

## Shared items (platinum)

**Shared items** (`shared-items`, default platinum nuggets) are split by damage instead: everyone who did at least `shared-min-damage` % (default 10) gets a cut by their share of the damage, at least 1, with what rounding leaves over going to the winner. The pot is what the boss dropped plus `shared-helper-bonus` % (default 25) of it for each helper, so a group isn't paid less than a solo kill. Example: 6 nuggets, three players with 60/30/10% of the damage: pot 9, cuts 6, 2 and 1.

The loot is taken right after FemItems (2.46.0 or newer) rolls it, before enchants that pull drops into the killer's inventory (such as FemEnchants' Telekinesis), which would otherwise give everything to the final blow. The killing blow marks the winner on the boss (`femmobs:loot_winner`) for FemItems' first-kill trophies.

## No building near a boss

**No building near a boss** (`boss-loot.no-building-radius`, default 32 blocks): players can't place blocks or empty buckets near a living boss, so nobody pillars up out of reach or walls it in (`boss-no-building` in messages.yml; `femmobs.admin` can). `0` turns it off.
