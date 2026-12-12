pluginManagement {
    repositories {
        maven("https://maven.fabricmc.net/") {
            name = "Fabric"
        }
        maven("https://maven.kikugie.dev/releases") {
            name = "KikuGie Releases"
        }
        maven("https://maven.kikugie.dev/snapshots") {
            name = "KikuGie Snapshots"
        }
        mavenCentral()
        gradlePluginPortal()
    }
}

plugins {
    id("dev.kikugie.stonecutter") version "0.9.5"
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

rootProject.name = "openschematic-connector"

include(":core")
include(":bukkit")

stonecutter {
    create(":fabric") {
        versions("1.21.8", "1.21.9", "1.21.10", "1.21.11", "26.1", "26.2", "26.3")
        vcsVersion = "1.21.11"
    }
}
