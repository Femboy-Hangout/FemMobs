# Configuration and making a different server

FemMobs splits **settings** (how things behave) from **content** (which mobs, events, NPCs and so on exist). That way one jar can run very different servers, for example the survival SMP and a skyblock, each with its own content and nothing of the other's.

## Where everything is

| Path | What it is | Kind |
| --- | --- | --- |
| `config.yml` | How things behave: limits, scaling, the event schedule, boss loot, structures, stacking, NPC and dialog settings | settings |
| `messages.yml` | Every text players and staff see | settings |
| `mobs/` | Mob profiles and bosses: every `.yml` file in the folder (sub-folders too) | content |
| `events/` | Invasions and boss battles: every `.yml` file in the folder (sub-folders too) | content |
| `instances.yml` | Arenas, dungeons and mazes | content |
| `npcs.yml`, `dialogs/`, `traders.yml` | NPCs, their conversations, custom traders | content |

In `mobs/` and `events/`, file names don't matter. FemMobs ships one file per theme (`forsaken.yml`, `molten.yml`, ... and `invasions.yml`, `battles.yml`), but you can group them however you like. Each id (`grunt`, `invasion`) must be unique across all the files in its folder; if two files use the same id, the first one (by file path) wins and the log says which one was skipped. A broken file (bad YAML, an unknown entity type, a value out of range) makes `/femmobs reload` fail with the file's name, and the previous content stays in use. At start-up, FemMobs then runs without its mobs and events (NPCs, dialogs and traders still work) until you fix it and reload. A mistake in `instances.yml` only keeps the instances as they were.

## FemMobs never puts content back

- **First start:** FemMobs writes the bundled content once (the `mobs/` and `events/` folders, `instances.yml`, and an empty `npcs.yml`). It ships no NPCs, dialogs or skins, and the optional systems start switched off: scheduled events, structure respawns, mob stacking, mob looks and bodies, no-spawn zones (none). Turn on what a server wants.
- **After that,** a folder or file that exists is used exactly as it is, even when it's empty. Delete a mob, an event or a whole file and it stays gone, also after updates. Settings you leave out of `config.yml` use their built-in default; FemMobs doesn't quietly fill them in from the bundled file.
- A **missing** folder or file counts as a first start again. To run without any content of one kind, keep the folder (or file) and leave it empty instead of deleting it.

## Fine-tuning (`advanced:`)

The `advanced:` section at the bottom of `config.yml` holds distances and limits that used to be built in: the default `/event start` radius, how fast keep-alive events bring mobs back, how close event mobs may appear to players, how far the event boss bar and boss ability texts reach, the boss loot range, the structure leash and `/structure reset` range, the stacking sweep, the NPC view distance, the `/femmobs cleanup` range and the `/villager apply` reach. Each line says what it does; a line you leave out uses the value the bundled file shows.

## messages.yml

Every word FemMobs shows is in `messages.yml`, in [MiniMessage](https://docs.advntr.dev/minimessage/format.html) format, with its placeholders (`<player>`, `<count>`, ...) listed above it. Change any of them, translate them, or set a player-facing one to `""` to turn it off where its comment says so, then `/femmobs reload`.

- **Player texts** are at the top: the prefix, difficulty labels, event announcements (`events:`, including `location` for how an event's place is shown), boss loot, how times and amounts are written (`units:`, for example "10 minutes" and "4x Emerald"), structures, stacking, NPC conversations (`dialogs:`) and instances.
- **Staff texts** are under one `admin:` section at the bottom: replies to every command, the `/femmobs gui` menu, the Bedrock forms and the trader builder. Most servers never touch them. Write them as plain words: FemMobs adds the `[FemMobs]` prefix and the colour itself (green when something worked, red for a problem, gray for details), and the colour comes from what the line means, so a reworded or translated line keeps it. Command syntax (`/event start <event> <radius>`) stays in the plugin; only the descriptions are in the file.
- **Placeholders are values, not formatting**: a player or NPC name with `<` in it is shown as it is.
- **Nothing is written back.** Your file keeps only what's in it; a text it doesn't have comes from the jar's copy. Updates add new texts to the jar, not to your file, so to change one that isn't in your file yet, copy its line (with the section it's under) from the [bundled messages.yml](../src/main/resources/messages.yml).
- What stays as it is: the console log, the view and position lines of `/npc debug` and the balance reports of `/femmobs simulate` and `/femmobs fights` (also saved as files).

## Making a different server (for example a skyblock)

1. Start the server once with FemMobs so it writes its files, then stop it.
2. Empty `mobs/` and `events/` (keep the folders) and put your own files in them. Use the bundled files as examples: [mob profiles](mob-profiles.md), [bosses](bosses.md), [events](events.md).
3. Go through `config.yml`: set `main-world` if your main world isn't the server's first one; put scheduled events in marked places with `event-schedule.areas` (an event island, say) instead of random spots; limit stacking and structure respawns with their `worlds:` lists. The event schedule and structure types name mobs and events, so point them at yours (or turn them off). Anything that names a mob or event that doesn't exist is left out with a warning (a schedule chance, a structure's mob, an event's roster entry, a boss's summon), and `/femmobs reload` tells you how many and which ones.
4. Replace or empty `instances.yml` the same way, and add NPCs (`/npc create`), dialogs (start from [examples/dialogs.yml](examples/dialogs.yml)) and traders as needed. To reuse something from another server (the SMP's NPCs, dialogs or skins), copy its files over by hand.
5. Reword `messages.yml` if the server should sound different (see above).
6. `/femmobs reload` and check the log.

A `config.yml` written from scratch doesn't need a `config-version`: FemMobs adds it on the first start and doesn't run any of the old upgrades on it.

## Upgrades

When an update changes a bundled default (a mob's health, an event's roster), FemMobs changes it on your server only while it's still at the old default, and logs what it changed. It never adds mobs or events you removed. Version 41 (FemMobs 2.6.7) moved the `mobs:` and `events:` sections out of `config.yml` into the folders: your profiles keep their values and comments, each in the file of its theme (anything that isn't a bundled id goes to `custom.yml`), and the old file is saved as `config-before-folders.yml`.

**Going back to an older FemMobs** (before 2.6.7): put `config-before-folders.yml` back as `config.yml` first. Older versions don't know the folders and would fill an empty `mobs:` section with the bundled mobs, losing your own values.
