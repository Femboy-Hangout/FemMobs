plugins {
    kotlin("jvm") version "2.3.20"
    // Paper's server classes, for packet-only NPCs (NpcPackets.kt). 26.x is unobfuscated, so no remapping.
    id("io.papermc.paperweight.userdev") version "2.0.0-beta.24"
}

group = "dev.femmobs"
version = "2.4.3"

repositories {
    mavenCentral()
    maven("https://repo.papermc.io/repository/maven-public/")
    // Floodgate's API, for Bedrock forms (BedrockForms.kt).
    maven("https://repo.opencollab.dev/main/")
}

dependencies {
    implementation(kotlin("stdlib"))
    // The dev bundle brings paper-api too; same pinned build as the live server.
    paperweight.paperDevBundle("26.3.build.230-stable")
    // Optional at runtime: Bedrock players get dialogs as Bedrock forms when Floodgate is installed.
    compileOnly("org.geysermc.floodgate:api:2.2.4-SNAPSHOT")
    testImplementation(kotlin("test"))
}

kotlin { jvmToolchain(25) }

tasks.test { useJUnitPlatform() }

tasks.processResources {
    // Without this, a version bump alone keeps the old paper-plugin.yml (the task looks up to date).
    inputs.property("version", project.version)
    filesMatching("paper-plugin.yml") { expand("version" to project.version) }
}

tasks.jar {
    from(configurations.runtimeClasspath.map { files -> files.map { if (it.isDirectory) it else zipTree(it) } })
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
}
