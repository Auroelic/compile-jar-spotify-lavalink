plugins {
    // NOTE: Lavalink's docs say "Kotlin 1.8.22" but that's stale for newer
    // server/plugin-api releases. plugin-api 4.2.1 / protocol-jvm 4.2.1 are
    // themselves built with Kotlin 2.1.20, so the plugin has to match that
    // metadata version or compilation fails with
    // "Module was compiled with an incompatible version of Kotlin".
    kotlin("jvm") version "2.1.20"
    kotlin("plugin.spring") version "2.1.20"
    id("dev.arbjerg.lavalink.gradle-plugin") version "1.1.2"
}

group = "com.example"
version = "1.0.0"

// ===== Lavalink plugin metadata =====
// This is what makes the built jar recognizable/loadable by Lavalink from the
// "plugins" folder: it stamps the manifest with Plugin-Id / Plugin-Version /
// Plugin-Class-style metadata and wires in the Lavalink plugin API dependency.
lavalinkPlugin {
    name = "spotify-token-plugin"
    apiVersion = "4.2.1"
    serverVersion = "4.2.1" // only used by the ./gradlew runLavalink test task
}

repositories {
    mavenCentral()
}

dependencies {
    // Lightweight HTTP client to call Spotify's token endpoint directly,
    // replacing the Playwright/Chromium approach from the Node version.
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.fasterxml.jackson.module:jackson-module-kotlin:2.17.0")
}

kotlin {
    jvmToolchain(17)
}

tasks {
    compileKotlin {
        compilerOptions {
            freeCompilerArgs.add("-Xjsr305=strict")
        }
    }
}
