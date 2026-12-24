# Contributing to FemMobs

Start here if you're new to the code. Read these next:

- [docs/architecture.md](docs/architecture.md): where things are in the code.
- [How the Fem plugins fit together](https://github.com/Femboy-Hangout/FemItems/blob/main/docs/plugin-ecosystem.md): how FemMobs works with FemItems and FemQuests, the mob-death order, and how to deploy.

## Setup

1. Install a **Java 25** JDK (IntelliJ: *File → Project Structure → SDK → Download JDK*, version 25).
2. Clone the repo and open it in IntelliJ IDEA. It's a Gradle project with the Paper dev bundle (paperweight), so the first import downloads Paper and takes a few minutes.
3. Build:
   - IntelliJ: the shared **Clean Build Plugin** run configuration.
   - Terminal: `./gradlew clean build`. On Windows, set `JAVA_HOME` to the Java 25 JDK first (`$env:JAVA_HOME="<path to jdk-25>"`), then `.\gradlew.bat clean build`.
   - `build-plugin.bat` does the same with the JDK path used on the main dev PC; edit the path if yours differs.

   The jar is `build/libs/FemMobs-<version>.jar`. `clean build` also runs the unit tests.

## Testing

- **Unit tests:** `./gradlew test`. Put logic in pure functions so it can be tested without a server (see `SharedLootTest`).
- **In game:** the team's test server runs FemItems, FemMobs and FemQuests together on the same Paper build as live. See [local testing](https://github.com/Femboy-Hangout/FemItems/blob/main/docs/plugin-ecosystem.md#local-testing). Give yourself `femmobs.admin`, then `/mob <boss>`, `/event start <event> 30`, `/femmobs reload`.
- **Balance:** `/femmobs simulate <boss|all> <kit>` fights a boss with a test knight and reports the hearts a player would lose. Saved fight reports from the live server (`/femmobs fights`) show how real fights went.

## Rules that matter most

- **Folia safety.** No `Bukkit.getScheduler()` or `entity.teleport(...)`. Use the global, region, entity or async scheduler and `teleportAsync`. Touch an entity only from its own scheduler.
- **Don't break server configs.** Bump `CONFIG_VERSION` and write an upgrade block when defaults change; only change values still at their old default. Never add bundled mobs or events back to a server's `mobs/` or `events/` folder (servers remove them on purpose; change existing ones with `ContentFolder.edit`). See [Config upgrades](docs/architecture.md#config-upgrades).
- **Don't break other plugins.** Scoreboard tags (`forsaken.*`, `femmobs.*`), PDC keys (`femmobs:loot_winner`), event priorities and the `QuestBridge` reflection method names are used by FemItems and FemQuests.
- **Scoreboards & tablist (bTAB / TAB only).** Never create custom Bukkit/Paper player sidebar scoreboards (`newScoreboard`, `setScoreboard`, `DisplaySlot`), custom tablist headers/footers (`sendPlayerListHeaderAndFooter`), custom tablist names (`playerListName`), or custom player nametag teams. FemboyMC uses **bTAB** (NEZNAMY's `TAB` + `VelocityScoreboardAPI` on Velocity with `TAB-Bridge` + `PlaceholderAPI` on backend servers) for all player scoreboards and tablist rendering; expose player/event values via PlaceholderAPI placeholders (or optional `TabAPI`) instead. *(Vanilla entity `scoreboardTags` and internal non-player mob glow teams are fine.)*
- **Bump the version** in `build.gradle.kts` on every change. `paper-plugin.yml` takes it from there.
- **Docs.** Every change updates the docs in the same commit. See [Keeping the docs up to date](#keeping-the-docs-up-to-date).
- **Privacy.** No player names or UUIDs in commits, docs, release notes or fight reports.

## Keeping the docs up to date

**Every change that players or admins can notice updates the docs in the same commit.** A feature isn't done until it's documented, and a pull request or commit that adds or changes a command, permission, setting, message, file or behaviour without touching the docs is incomplete. CI adds a warning to the run when code changed and no documentation did.

| You changed | Update |
| --- | --- |
| A command or subcommand | README: Commands, and the matching page in `docs/` |
| A permission | README: Permissions |
| A mob profile field or mob look | [docs/mob-profiles.md](docs/mob-profiles.md) |
| A boss ability, boss setting, boss loot or fight reports | [docs/bosses.md](docs/bosses.md) |
| An event field, scaling, rewards or the schedule | [docs/events.md](docs/events.md) |
| Structure respawns, mob stacking or mob spawners | [docs/world-mobs.md](docs/world-mobs.md) |
| Traders | [docs/traders.md](docs/traders.md) |
| NPCs, dialogs, actions, conditions | [docs/npcs-and-dialogs.md](docs/npcs-and-dialogs.md) |
| A new feature area | A new page in `docs/`, linked from the README's Contents |
| Something players see or do | README: For players |
| A new file or folder in `plugins/FemMobs/` | README: Files |
| A new or changed default in `config.yml` | The page for that feature, and the comment in the bundled `config.yml` |
| A bundled mob or event (`src/main/resources/mobs/`, `events/`) | [Mob profiles](docs/mob-profiles.md) or [Server events](docs/events.md), and the comments in that file |
| Where a file lives, or which files are settings and which are content | [Configuration](docs/configuration.md) and the README's Files table |
| A message, menu or form text | `src/main/resources/messages.yml` (never a sentence in the code; staff texts under `admin:`), see [architecture](docs/architecture.md) |
| A common mistake or confusing error | README: Troubleshooting |
| Build or code structure | [docs/development.md](docs/development.md), [docs/architecture.md](docs/architecture.md) |

Also:

- Fix every place that mentions the old behaviour; search the docs for the command or setting name.
- Keep examples working: copy them from a real, loaded config where possible.
- Developer-facing changes (new classes, hooks between plugins, build or release steps) go in `docs/architecture.md`, this file, or [How the Fem plugins fit together](https://github.com/Femboy-Hangout/FemItems/blob/main/docs/plugin-ecosystem.md).
- The player changelog in the release notes comes from the commit messages, so say what changed for players there too.
- No player names or UUIDs anywhere in the docs.

## Workflow

1. Make the change, bump the version, add tests and docs.
2. `./gradlew clean build`, then try it on the test server.
3. Commit to `main` with a message like `FemMobs 2.4.0: boss loot by damage share, stronger bosses`.
4. Push. CI builds the jar, and a new version publishes a GitHub Release.
5. Deploy as described in [Releasing and deploying](https://github.com/Femboy-Hangout/FemItems/blob/main/docs/plugin-ecosystem.md#releasing-and-deploying). Server configs upgrade themselves on load; check the console for what changed.
