import java.io.File
import java.security.MessageDigest
import java.util.zip.GZIPInputStream

plugins {
    id("org.jetbrains.kotlin.jvm")
    id("com.gradleup.shadow")
    id("xyz.jpenilla.run-paper") version "3.0.2"
}

base {
    archivesName.set("openschematic-connector-paper-spigot")
}

dependencies {
    implementation(project(":core"))

    compileOnly("io.papermc.paper:paper-api:1.21.8-R0.1-SNAPSHOT")
    testImplementation("io.papermc.paper:paper-api:1.21.8-R0.1-SNAPSHOT")

    compileOnly("com.sk89q.worldedit:worldedit-bukkit:7.3.10")
    testImplementation("com.sk89q.worldedit:worldedit-bukkit:7.3.10")
}

tasks.shadowJar {
    from(rootProject.file("LICENSE"))
    archiveClassifier.set("")
    mergeServiceFiles()
    configurations = listOf(project.configurations.runtimeClasspath.get())

    relocate("com.google.gson", "org.openschematic.libs.gson")
    relocate("kotlinx.coroutines", "org.openschematic.libs.coroutines")
}

tasks {
    jar {
        enabled = false
    }
    build {
        dependsOn(shadowJar)
    }
}

tasks.register<Copy>("buildAndCollect") {
    group = "build"
    from(tasks.shadowJar)
    into(rootProject.layout.buildDirectory.dir("libs/${project.version}"))
    dependsOn(tasks.shadowJar)
}

// Paper/Spigot bundles Linux x64, Linux arm64, Windows x64, and macOS arm64 (omits Intel macOS).
val paperFlowRunnerPlatforms = setOf(
    "linux-x86_64",
    "linux-aarch64",
    "windows-x86_64",
    "macos-aarch64",
)
val flowRunnerDistDir: File? = (rootProject.findProperty("flowRunnerDist") as String?)
    ?.takeIf { it.isNotBlank() }
    ?.let { file(it) }
    ?: rootProject.file("native/flow-runner/dist").takeIf { it.isDirectory }
val generatedFlowNativesDir = layout.buildDirectory.dir("generated/flow-runner-natives")

val prepareBundledFlowRunners by tasks.registering {
    outputs.dir(generatedFlowNativesDir)
    inputs.property("allowedPlatforms", paperFlowRunnerPlatforms.sorted().joinToString(","))
    if (flowRunnerDistDir != null && flowRunnerDistDir.isDirectory) {
        inputs.dir(flowRunnerDistDir)
    }

    doLast {
        val outRoot = generatedFlowNativesDir.get().asFile.resolve("natives/flow-runner")
        outRoot.deleteRecursively()
        val dist = flowRunnerDistDir ?: return@doLast
        if (!dist.isDirectory) return@doLast

        val checksumLines = mutableListOf<String>()
        dist.listFiles()
            ?.filter { it.isDirectory && it.name in paperFlowRunnerPlatforms }
            ?.sortedBy { it.name }
            ?.forEach { platformDir ->
                val platform = platformDir.name
                val gzFile = listOf("flow-runner.gz", "flow-runner.exe.gz")
                    .map { platformDir.resolve(it) }
                    .firstOrNull { it.isFile }
                    ?: return@forEach
                val binName = gzFile.name.removeSuffix(".gz")
                val destPlatformDir = outRoot.resolve(platform)
                destPlatformDir.mkdirs()
                gzFile.copyTo(destPlatformDir.resolve(gzFile.name), overwrite = true)

                val md = MessageDigest.getInstance("SHA-256")
                GZIPInputStream(gzFile.inputStream().buffered()).use { gzin ->
                    val buf = ByteArray(16 * 1024)
                    while (true) {
                        val n = gzin.read(buf)
                        if (n < 0) break
                        md.update(buf, 0, n)
                    }
                }
                val sha = md.digest().joinToString("") { "%02x".format(it) }
                checksumLines += "$sha  $platform/$binName"
            }

        if (checksumLines.isNotEmpty()) {
            outRoot.mkdirs()
            outRoot.resolve("SHA256SUMS.txt").writeText(checksumLines.joinToString("\n") + "\n")
        }
    }
}

tasks.processResources {
    dependsOn(prepareBundledFlowRunners)
    from(generatedFlowNativesDir)
    val props = mapOf(
        "version" to version,
        "api_version" to (project.findProperty("bukkit_api_version")?.toString() ?: "1.21"),
    )
    inputs.properties(props)
    filteringCharset = "UTF-8"
    filesMatching("plugin.yml") {
        expand(props)
    }
}

val paperRunVersion: String = (project.findProperty("paperRunVersion") as String?) ?: "1.21.8"
val paperRunJava: Int = (project.findProperty("paperRunJava") as String?)?.toInt()
    ?: if (paperRunVersion.startsWith("26")) 25 else 21

tasks.runServer {
    minecraftVersion(paperRunVersion)
    val versionedRunDir: File = (project.findProperty("paperRunDir") as String?)?.let { file(it) }
        ?: file("run/$paperRunVersion")
    runDirectory.set(versionedRunDir)

    javaLauncher.set(
        javaToolchains.launcherFor {
            languageVersion.set(JavaLanguageVersion.of(paperRunJava))
        },
    )

    downloadPlugins {
        val worldEditVersion = when {
            paperRunVersion.startsWith("26.3") -> "YFnqiUlL"
            paperRunVersion.startsWith("26") -> "qNuPcliz"
            paperRunJava >= 25 -> "YFnqiUlL"
            else -> "2YDdVDmG"
        }
        modrinth("worldedit", worldEditVersion)
    }
}
