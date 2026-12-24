# Structure respawns, mob stacking and mob spawners

[Back to the README](../README.md)

## Structure respawns

The `structures:` section brings back the mobs a structure was built with that vanilla never respawns, so every player who explores one still finds them. It's **off out of the box** (`structures.enabled: false` in the bundled `config.yml`); turn it on with `/structure toggle` or by setting it to `true` and running `/femmobs reload`. A server that already has it on keeps it on. The defaults: woodland mansions (vindicators and evokers), ocean monuments (elder guardians), end cities (shulkers) and bastion remnants (piglin brutes and piglins) get only their vanilla mobs; strongholds, temples, ancient cities, igloos, mineshafts, trail ruins, beached shipwrecks and ruined portals get the vanilla mobs that fit them, and most of them also a few FemMobs minions that suit the place (about 1 in 6 to 8 mobs): Restless Dead and Grave Archers in strongholds, Grave Archers in ancient cities, Restless Dead in trail ruins, Blighted Husks in temples, Frozen Thralls in igloos, Venom Spiders in mineshafts and Cinder Thralls at ruined portals. Those minions are tougher than the mob they stand in for, so each type's total and `max-alive` stay as they were, and they never glow there (`structures.glowing: false`). Config version 40 adds them only to rosters still at the old defaults. Turn it on or off with `structures.enabled`, `/structure toggle`, or `/femmobs gui` → **World mobs**. Each type under `structures.types` has its own `enabled` switch too, and `structures.worlds` (a list of world names, `[]` = every world) limits respawns to some worlds.

- **Triggered by players, not timers.** Every `check-interval-seconds`, FemMobs looks up which configured structure each online player is standing in (once per chunk, then cached). Structures nobody is in cost nothing.
- **Waves, not a crowd.** Up to `spawn-per-check` mobs at a time appear on a floor inside the structure's rooms, `min-spawn-distance` to `max-spawn-distance` blocks from a player, until `max-alive` are alive (plus `extra-per-player` for each other player inside). One visit has `mobs-per-clear` mobs in total.
- **Cleared and resting.** Once `clear-percent` of them are killed, the structure rests for `cooldown-minutes`. Players inside get the `structures.cleared` message; anyone who walks in while it rests gets `structures.recently-cleared` once, saying when the mobs return. Cooldowns are saved in `structures.yml`.
- **Light on the server.** `max-mobs-total` caps structure mobs server-wide. Their mobs are never saved with the chunk, are removed after `despawn-after-empty-seconds` with nobody inside (progress is kept for 30 minutes), and stop spawning while TPS is below `min-tps` (Paper only). Players in creative or spectator don't trigger anything.
- **Mobs** are vanilla mob types or FemMobs profiles with relative chances: the defaults are vanilla only, but any type can get your own mobs (e.g. `grunt: 2`). Structure mobs don't glow, even profiles that glow in events (`structures.glowing`). A visit left for 30 minutes with half its kills done still rests half its cooldown, and mobs more than 32 blocks outside their structure are removed (they come back later). They carry the tags `femmobs.structure` and `femmobs.structure.<type>`, so FemItems drop rules can match them.

## Mob stacking

The `mob-stacking:` section (**off out of the box**: `mob-stacking.enabled: false`, or `/stacking toggle`) merges mobs of the same kind standing within `merge-radius` blocks into one mob with a count, shown as its name (`x5 Zombie`, text in `messages.yml` under `stacking.name`). Killing it kills one; the rest stand up in its place with the same tags. Turn it on or off with `mob-stacking.enabled`, `/stacking toggle`, or the **World mobs** menu; `mob-stacking.worlds` (world names, `[]` = every world) limits it to some worlds.

- Only mobs from **natural spawning**, **mob spawners** and **structure respawns** stack, each up to its own `max-stack` size. Event mobs, bosses, mobs from `/mob`, and named, tamed, leashed or ridden mobs never stack, nor do the types in `ignore-types`.
- **Farm animals never stack** (`stack-animals: false`, the default): anything that breeds (cows, sheep, pigs, chickens, horses, ...) stays a single animal so players can breed it. Animal stacks made before 2.1.9 split back into single animals when a player comes near or right-clicks one.
- New mobs merge as they spawn. Every `check-interval-seconds`, mobs near players that walked together merge too (0 = only at spawn).
- `max-stack.natural` is kept low on purpose: vanilla's mob cap counts a stack as one mob, so big natural stacks would mean many more mobs at night.
- A stack can't be named with a name tag. The count is saved on the mob, so stacks survive restarts.

## Mob spawners

With FemItems 2.67.0 or newer you can make spawners for your FemMobs mobs, with their own delay, amount and range. They're set up in FemItems' `spawners.yml` and handed out with `/femitems spawner <id> [player]`: see [FemItems' mob spawners page](https://github.com/Femboy-Hangout/FemItems/blob/main/docs/mob-spawners.md).

- Spawner mobs despawn when nobody is near, even if the profile says `persistent: true`, and they don't stack.
- Bosses can't go in a spawner.
- A spawner whose mob no longer exists (or is a boss now) spawns nothing, and the console says so once.
