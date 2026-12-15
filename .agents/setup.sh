#!/usr/bin/env bash
set -euo pipefail

# Install OpenJDK 25 (required by build.gradle.kts jvmToolchain(25))
if [ ! -d /usr/lib/jvm/java-25-openjdk-amd64 ]; then
  sudo DEBIAN_FRONTEND=noninteractive apt-get update -qq
  sudo DEBIAN_FRONTEND=noninteractive apt-get install -y -qq openjdk-25-jdk
fi

# Ensure Pillow is available for tools/looks/make_looks.py
if ! python3 -c "import PIL" >/dev/null 2>&1; then
  sudo DEBIAN_FRONTEND=noninteractive apt-get update -qq
  sudo DEBIAN_FRONTEND=noninteractive apt-get install -y -qq python3-pil
fi

# Persist JAVA_HOME and PATH in ~/.bashrc for non-interactive shells
touch "$HOME/.bashrc"
sed -i '/case \$- in/,/esac/d' "$HOME/.bashrc" 2>/dev/null || true
grep -qxF 'export JAVA_HOME=/usr/lib/jvm/java-25-openjdk-amd64' "$HOME/.bashrc" \
  || echo 'export JAVA_HOME=/usr/lib/jvm/java-25-openjdk-amd64' >> "$HOME/.bashrc"
grep -qxF 'export PATH="$JAVA_HOME/bin:$PATH"' "$HOME/.bashrc" \
  || echo 'export PATH="$JAVA_HOME/bin:$PATH"' >> "$HOME/.bashrc"

export JAVA_HOME=/usr/lib/jvm/java-25-openjdk-amd64
export PATH="$JAVA_HOME/bin:$PATH"

# Configure Google's Maven Central mirror for Gradle to avoid Maven Central 429s in cloud VMs
mkdir -p "$HOME/.gradle/init.d"
cat << 'EOF' > "$HOME/.gradle/init.d/maven-central-mirror.gradle"
def mirrorUrl = "https://maven-central.storage-download.googleapis.com/maven2/"

def configureRepos = { RepositoryHandler repos ->
    repos.all { ArtifactRepository repo ->
        if (repo instanceof MavenArtifactRepository) {
            def url = repo.url.toString()
            if (url.startsWith("https://repo.maven.apache.org/maven2") || url.startsWith("https://repo1.maven.org/maven2")) {
                repo.setUrl(mirrorUrl)
            }
        }
    }
}

gradle.settingsEvaluated { settings ->
    def hadExplicitRepos = !settings.pluginManagement.repositories.isEmpty()
    settings.pluginManagement.repositories {
        maven {
            name = "GoogleMavenCentralMirror"
            url = mirrorUrl
        }
        if (!hadExplicitRepos) {
            gradlePluginPortal()
        }
    }
    def pmRepos = settings.pluginManagement.repositories
    def mirror = pmRepos.findByName("GoogleMavenCentralMirror")
    if (mirror != null) {
        pmRepos.remove(mirror)
        pmRepos.addFirst(mirror)
    }
    configureRepos(pmRepos)
    configureRepos(settings.dependencyResolutionManagement.repositories)
}

gradle.allprojects {
    configureRepos(buildscript.repositories)
    configureRepos(repositories)
}
EOF

# Warm Gradle & Paperweight caches and verify unit tests pass (invoke via bash so git mode on gradlew stays clean)
bash ./gradlew --no-daemon test
