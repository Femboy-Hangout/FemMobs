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
- **Don't break server configs.** Bump `CONFIG_VERSION` and write an upgrade block when defaults change; only change values still at their old default. See [Config upgrades](docs/architecture.md#config-upgrades).
- **Don't break other plugins.** Scoreboard tags (`forsaken.*`, `femmobs.*`), PDC keys (`femmobs:loot_winner`), event priorities and the `QuestBridge` reflection method names are used by FemItems and FemQuests.
- **Bump the version** in `build.gradle.kts` on every change. `paper-plugin.yml` takes it from there.
- **Docs.** New commands and settings go in the README or the matching page in `docs/`.
- **Privacy.** No player names or UUIDs in commits, docs, release notes or fight reports.

## Workflow

1. Make the change, bump the version, add tests and docs.
2. `./gradlew clean build`, then try it on the test server.
3. Commit to `main` with a message like `FemMobs 2.4.0: boss loot by damage share, stronger bosses`.
4. Push. CI builds the jar, and a new version publishes a GitHub Release.
5. Deploy as described in [Releasing and deploying](https://github.com/Femboy-Hangout/FemItems/blob/main/docs/plugin-ecosystem.md#releasing-and-deploying). Server configs upgrade themselves on load; check the console for what changed.
