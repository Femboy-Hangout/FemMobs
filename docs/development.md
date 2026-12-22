# Development

[Back to the README](../README.md)

## Build

- IntelliJ IDEA: run the shared **Clean Build Plugin** Gradle configuration.
- Windows: run `build-plugin.bat`, which invokes the Gradle wrapper with Java 25 and runs `clean build`.
- Anywhere: `./gradlew clean build` (Java 25 needed; on Windows set `JAVA_HOME` to a Java 25 JDK and use `gradlew.bat`). This also runs the unit tests in `src/test/kotlin`.
- The output is `build/libs/FemMobs-<version>.jar`.
- Every push to GitHub builds the jar ([`build.yml`](../.github/workflows/build.yml)); bumping `version` in `build.gradle.kts` and pushing to `main` publishes a GitHub Release with the jar.
- The output JAR bundles Kotlin's runtime, so the server does not require a separate Kotlin plugin.
- Paper versions: built against the Paper 26.3 dev bundle (the oldest supported) and the same jar runs on 26.4. The packet NPCs use Paper's server classes, so check every new Paper with `-PpaperBuild=26.4.1.build.83-alpha`: it must compile, and the Paper and Minecraft methods the jar uses must keep the same signatures (compare the jar's method references from both builds). 26.4.1 build 83 changed none.

## How events track their mobs

Folia region tasks spawn each mob in the region that owns its location. Each running event stores only the UUIDs of its living mobs and a unique scoreboard tag (`femmobs_<id>`) placed on them. A mob stops counting when it dies or is removed any other way (void, `/kill`, despawn), so an event cannot wait forever for a mob that no longer exists. Unloading a chunk does not count. If a husk or zombie converts in water, the converted mob keeps counting.

Event mobs left behind when their event no longer exists (server restart, crash, or plugin reload) are removed automatically when their chunk loads, and by a sweep near online players one second after the plugin enables. `/femmobs cleanup` runs that sweep manually. On Paper, disabling the plugin removes running event mobs right away; Folia doesn't allow that during shutdown, so on Folia they are removed by the load-time cleanup instead.

There is no static plugin reference or cached menu inventory. The `max-mobs-per-wave` cap bounds the number of simultaneous spawn tasks one event creates.
