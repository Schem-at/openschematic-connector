plugins {
    id("org.jetbrains.kotlin.jvm") version "2.4.0" apply false
    id("com.gradleup.shadow") version "8.3.8" apply false
    id("fabric-loom") version "1.17.20" apply false
}

val versionMajor: String by project
val versionMinor: String by project
val versionPatch: String by project
val resolvedVersion: String = (findProperty("connectorVersion") as String?)
    ?.trim()
    ?.removePrefix("v")
    ?.takeIf { it.isNotEmpty() }
    ?: "$versionMajor.$versionMinor.$versionPatch"

allprojects {
    group = "org.openschematic"
    version = resolvedVersion

    repositories {
        mavenLocal()
        mavenCentral()
        maven("https://repo.papermc.io/repository/maven-public/") {
            name = "papermc"
        }
        maven("https://maven.enginehub.org/repo/") {
            name = "enginehub"
        }
        maven("https://maven.fabricmc.net/") {
            name = "fabric"
        }
    }
}

configure(subprojects.filter { it.path == ":core" || it.path == ":bukkit" }) {
    apply(plugin = "org.jetbrains.kotlin.jvm")

    extensions.configure<org.jetbrains.kotlin.gradle.dsl.KotlinJvmProjectExtension> {
        jvmToolchain(21)
    }

    dependencies {
        val implementation by configurations
        val testImplementation by configurations

        implementation("org.jetbrains.kotlin:kotlin-stdlib:2.4.0")
        implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.9.0")

        testImplementation("org.junit.jupiter:junit-jupiter:5.10.0")
        testImplementation("org.jetbrains.kotlin:kotlin-test:2.4.0")
        testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
    }

    tasks.withType<Test> {
        useJUnitPlatform()
    }
}
