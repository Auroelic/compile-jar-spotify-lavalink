plugins {
    kotlin("jvm") version "1.9.24"
    id("dev.arbjerg.lavalink.gradle-plugin") version "1.1.2"
}

group = "com.spotifyscraper"
version = "1.0.0"

repositories {
    mavenCentral()
    maven("https://maven.lavalink.dev/releases")
}

// PENTING: sesuaikan apiVersion ini dengan versi Lavalink server yang benar-benar
// lo jalankan (cek image/tag docker atau lavalink.jar lo). Kalau beda jauh, plugin
// API (AudioSourceManager, dll) bisa punya signature yang berbeda dan build gagal.
lavalinkPlugin {
    apiVersion = "4.0.7"
}

dependencies {
    // Jackson sudah dibawa oleh Lavalink sendiri (lewat Spring Boot web starter),
    // jadi cukup compileOnly biar nggak dobel/bentrok versi pas di-bundle ke jar.
    compileOnly("com.fasterxml.jackson.core:jackson-databind:2.17.1")

    // kotlinx-serialization-json juga sudah dibawa runtime oleh Lavalink server
    // (dipakai oleh dev.arbjerg.lavalink:protocol, termasuk AudioPluginInfoModifier
    // API), jadi cukup compileOnly di sini juga.
    compileOnly("org.jetbrains.kotlinx:kotlinx-serialization-json:1.6.3")
}

kotlin {
    jvmToolchain(17)
}
