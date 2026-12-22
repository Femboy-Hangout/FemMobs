# Server events

[Back to the README](../README.md)

An event spawns mobs around wherever you're standing, tells the whole server roughly where, and removes whatever is left when time runs out. Events are templates in `plugins/FemMobs/events/` (every `.yml` file there; `invasions.yml` and `battles.yml` by default, see [Configuration](configuration.md)); the place is chosen when you start one.

## Starting an event

Start one with `/event start invasion 15` (the radius is 25 if left out) (mobs spawn up to 15 blocks from you in every direction, a circle 30 blocks across) or from **/femmobs gui → Events**, which offers 10 to 150 block radii. The radius must be between 5 and `max-event-radius` (default 200). Each event can run once at a time; different events can run together.

## While an event runs

- **Spawning**: each mob goes to a random spot in the circle, on solid ground near your height (the surface, or open floor near you in caves and the Nether), never in water or lava, and at least 3 blocks from any player. Chunks load in the background first.
- **Announcements** go to everyone and stay short, each starting with the event's difficulty label: a start line with the location and biome (*[Hard] ⚔ Dreadbound Assault at X 1200, Z -2800 (Plains) · 12 minutes*), a 1-minute warning, and **one** end line that also carries the leaderboard, rewards and drop cleanup (*[Hard] ⚔ Dreadbound Assault cleared! · 🏆 Alex 14 · Sam 9 · 🎁 3 rewarded · drops vanish in 60s*).
- **Boss bar**: players within the circle (plus 16 blocks) see the event name, time left, and mobs remaining.
- **End**: when time runs out, or, in `fixed` mode, as soon as every mob is killed. Remaining mobs are removed, and the end line lists the top killers.

## Scaling with players

Events grow with the number of players fighting them (survival or adventure players near the event), so a group gets about as long a fight as one player. It's checked `start-after-seconds` (20) after the start and again whenever more players join, and never shrinks when players leave.

```yaml
event-scaling:
  enabled: true
  start-after-seconds: 20
  boss-health-per-player: 0.55   # +55% boss health per extra player: 3 players 2.1x, 5 players 3.2x
  max-boss-health: 3.5           # at most 3.5x
  mobs-per-player: 0.35          # +35% of the event's mobs per extra player
  max-mobs: 2.5                  # at most 2.5x as many
```

Scaled bosses take less damage instead of getting more max health, because vanilla caps max health at 1024. Boss battles set their own `mobs-per-player: 0.2`. Turn scaling off for one event with `scaling: false` in that event.

## Event fields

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

## Drop cleanup

 Items dropped by an event's regular mobs (including FemItems loot) are tracked. When the event ends the server is told they vanish in `drop-cleanup-seconds` (default 60, `0` keeps them), and whatever nobody picked up is then removed. Drops from bosses (the event's `boss` and any mob with a `boss:` section) are never removed, and tracked drops never merge with other items, so players' own items are never touched.

## No-spawn zones

 `no-spawn-zones` lists X/Z boxes (full height) where event mobs never spawn, nor within `buffer` blocks (default 16) of them. None come bundled; add one per protected area (the example below is a spawn region). Events started inside a zone spawn mobs only in the part of their area outside it, and refuse to start if the whole area is inside; scheduled events pick spots whose whole area is clear. Mobs from the spawn menu are not affected, and mobs can still walk into a zone after spawning.

```yaml
no-spawn-zones:
  buffer: 16
  zones:
    spawn: { world: world, min-x: -100, min-z: -100, max-x: 100, max-z: 100 }
```

## Automatic events

`event-schedule` starts events by itself. It is **disabled** by default; set `enabled: true` and run `/femmobs reload`.

| Field | Meaning |
| --- | --- |
| `every-minutes`, `random-minutes` | Time between events, give or take a random amount (default 60 ± 10). The next start time survives restarts. |
| `min-players` | Skip (and look again 5 minutes later) when fewer players are online (default 3). Also skipped while any event or scheduled boss arena is running. |
| `world`, `center-x`, `center-z`, `min-distance`, `max-distance` | Without `areas`: events start at a random spot this many blocks from the center (default 200 to 500 from 0 0 in `world`; `""` = `main-world`), on open ground (never water, lava or void). |
| `areas` | Marked places instead of random spots, for example a skyblock's event island. Each area: `world` (default the `world` above), `x`, `z`, `spread` (a random spot up to this many blocks from x/z, default 0), optional `y` (the floor at or just below this height, for floating islands; without it the highest block), `chance` (relative, default 1) and optional `events` (only these events). A scheduled event goes to one of the areas that take it, by chance; an event no area takes isn't scheduled (the log says so). Keep areas outside the no-spawn zones. `/event schedule` lists them. Empty (`{}`, the default) = random spots. |
| `radius` | Event radius for scheduled events (default 30). |
| `events` | Relative chances per event key, e.g. `grunt_invasion: 35`. The seven open-world boss battles are 0 by default (scheduled bosses come as boss arenas instead); give one a chance above 0 to schedule it out in the world again. `/event start` works for them either way. |
| `boss-arenas` | Scheduled bosses (on by default). With `chance` (relative to the `events` chances, default 35) the schedule opens a boss arena [instance](instances.md) for the whole server instead of an event: one of `arenas` (instance type: relative chance; by default the seven boss arenas, 1 each) at `difficulty` (default `normal`). Everyone gets a chat line with a **[Join]** button; after `join-seconds` (default 120) whoever joined is taken in, and if nobody did it closes. It ignores and doesn't start the arena's key cooldown. It plays like the battle with the same boss: the boss comes in with the arena's `boss.with` mobs (or, without them, that battle's escort), the boss's health scales with `event-scaling`, and the arena's waves grow by the battle's `mobs-per-player`; the arena's three waves come first. Paper only; if an arena can't open (Folia, instances off, too many runs), an event is rolled instead. The texts are `instances.scheduled-open`, `scheduled-nobody` and `scheduled-failed` in `messages.yml`. |

Scheduled events announce their **exact** coordinates and biome so players can head straight there. `/event schedule` shows the state, the next start, and each event's and boss arena's chance; `/event schedule now` rolls one immediately (ignoring `enabled` and `min-players`) for testing; `/event schedule now <event>` starts that event at a scheduled spot and `/event schedule now <arena>` opens that boss arena. `/event stop` ends scheduled boss arenas too (`/event stop arena` only those, `/event stop <arena>` one), and `/event list` shows them.
