plugins {
    kotlin("jvm") version "2.3.20"
    // Paper's server classes, for packet-only NPCs (NpcPackets.kt). 26.x is unobfuscated, so no remapping.
    id("io.papermc.paperweight.userdev") version "2.0.0-beta.24"
}

group = "dev.femmobs"
version = "2.11.0"

repositories {
    mavenCentral()
    maven("https://repo.papermc.io/repository/maven-public/")
    // Geyser and Floodgate APIs, for Bedrock detection and forms (BedrockForms.kt).
    maven("https://repo.opencollab.dev/main/")
    // ViaVersion API, for Java client protocol detection and feature degradation (ViaSupport.kt).
    maven("https://repo.viaversion.com")
    // Multiverse-Core, which makes and deletes the instance worlds when the server has it (Instances.kt).
    maven("https://repo.onarandombox.com/multiverse-releases")
}

// FemMobs on a Velocity proxy: its own source set, so Velocity's and Paper's libraries don't mix.
val proxy = sourceSets.create("proxy")

dependencies {
    // Ends up in the jar, so the same jar runs on the servers and the proxy.
    implementation(proxy.output)
    "proxyCompileOnly"("com.velocitypowered:velocity-api:4.4.1")
    implementation(kotlin("stdlib"))
    // The dev bundle brings paper-api too. Built against the oldest supported Paper (26.3); check a newer one with
    // -PpaperBuild=26.4.1.build.83-alpha (the jar must keep working on both).
    paperweight.paperDevBundle(providers.gradleProperty("paperBuild").getOrElse("26.3.build.230-stable"))
    // Optional at runtime: Bedrock players get forms and Bedrock-friendly NPC cues via Geyser or Floodgate.
    compileOnly("org.geysermc.geyser:api:2.12.2-SNAPSHOT")
    compileOnly("org.geysermc.floodgate:api:2.2.5-SNAPSHOT")
    // Optional at runtime: detect older ViaVersion Java clients so modern features (e.g. 1.21.6+ Dialogs) degrade cleanly.
    compileOnly("com.viaversion:viaversion-api:5.13.2")
    // The version the live server runs; optional at runtime (only used when the plugin is installed).
    compileOnly("org.mvplugins.multiverse.core:multiverse-core:5.7.2")
    testImplementation(kotlin("test"))
}

kotlin { jvmToolchain(25) }

tasks.test { useJUnitPlatform() }

tasks.withType<JavaCompile>().configureEach { options.encoding = "UTF-8" }

tasks.named<ProcessResources>("processProxyResources") {
    inputs.property("version", project.version)
    filesMatching("velocity-plugin.json") { expand("version" to project.version) }
}

tasks.processResources {
    // Without this, a version bump alone keeps the old paper-plugin.yml (the task looks up to date).
    inputs.property("version", project.version)
    filesMatching("paper-plugin.yml") { expand("version" to project.version) }
}

tasks.jar {
    from(configurations.runtimeClasspath.map { files -> files.filter { it.exists() }.map { if (it.isDirectory) it else zipTree(it) } })
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
}
