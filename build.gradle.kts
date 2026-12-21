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

    // Lavalink itself is written in Kotlin, so the stdlib is already on the
    // server's classpath - don't bundle it (keeps the jar ~1.7 MB smaller).
    compileOnly(kotlin("stdlib"))
}

kotlin {
    jvmToolchain(17)
    compilerOptions {
        // Smaller bytecode: skip Kotlin's generated runtime null-check calls.
        freeCompilerArgs.addAll("-Xno-param-assertions", "-Xno-call-assertions", "-Xno-receiver-assertions")
    }
}
