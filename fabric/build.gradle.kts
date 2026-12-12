import java.io.File
import java.security.MessageDigest
import java.util.zip.GZIPInputStream

plugins {
    id("fabric-loom")
    id("org.jetbrains.kotlin.jvm")
}

val mcVersion: String = stonecutter.current.version
val loaderVersion: String = property("deps.fabric_loader") as String
val fabricApiVersion: String = property("deps.fabric_api") as String
val flkVersion: String = property("deps.flk") as String
val loaderMin: String = property("deps.fabric_loader_min") as String
val flkMin: String = property("deps.flk_min") as String
val litematicaVersion: String = property("deps.litematica") as String
val malilibVersion: String = property("deps.malilib") as String
val mcCompat: String = property("mod.mc_compat") as String
val worldeditVersion: String = property("worldedit_version") as String
val panelLibGpuiVersion: String = property("panellib_gpui_version") as String

val is26x: Boolean = mcVersion.substringBefore('.').toInt() >= 26
val javaVer: Int = if (is26x) 25 else 21

base {
    archivesName.set("openschematic-connector-fabric-mc$mcVersion")
}

repositories {
    val distCandidates = listOfNotNull(
        (findProperty("panelLibDist") as String?)?.takeIf { it.isNotBlank() }?.let(::file),
        System.getenv("PANEL_LIB_DIST")?.takeIf { it.isNotBlank() }?.let(::file),
        file("${System.getProperty("user.home")}/panel-lib-dist/$panelLibGpuiVersion"),
    )
    for (dir in distCandidates) {
        if (dir.isDirectory) {
            maven { url = dir.toURI() }
        }
    }
    mavenLocal()
    maven("https://maven.fabricmc.net/") { name = "Fabric" }
    maven("https://maven.enginehub.org/repo/") { name = "EngineHub" }
    exclusiveContent {
        forRepository {
            maven("https://api.modrinth.com/maven") { name = "Modrinth" }
        }
        filter { includeGroup("maven.modrinth") }
    }
    maven("https://pkgs.dev.azure.com/djtheredstoner/DevAuth/_packaging/public/maven/v1") { name = "DevAuth" }
}

dependencies {
    val modImpl = if (is26x) "implementation" else "modImplementation"
    val modCompile = if (is26x) "compileOnly" else "modCompileOnly"
    val modRuntime = if (is26x) "runtimeOnly" else "modRuntimeOnly"

    implementation(project(":core"))
    include(project(":core"))
    include("com.google.code.gson:gson:2.11.0")

    minecraft("com.mojang:minecraft:$mcVersion")
    if (!is26x) {
        add("mappings", loom.officialMojangMappings())
    }
    add(modImpl, "net.fabricmc:fabric-loader:$loaderVersion")
    add(modImpl, "net.fabricmc.fabric-api:fabric-api:$fabricApiVersion")
    add(modImpl, "net.fabricmc:fabric-language-kotlin:$flkVersion")

    // WorldEdit core API (optional — works with WorldEdit 7.3 & 7.4 via reflection adapter)
    compileOnly("com.sk89q.worldedit:worldedit-core:$worldeditVersion") {
        exclude(group = "com.google.guava")
        exclude(group = "com.google.code.gson")
        exclude(group = "org.apache.logging.log4j")
        exclude(group = "it.unimi.dsi")
    }

    // Litematica & MaLiLib (optional client-only integration, compile-only so never required/bundled)
    add(modCompile, "maven.modrinth:litematica:$litematicaVersion")
    add(modCompile, "maven.modrinth:malilib:$malilibVersion")
    if (findProperty("withLitematica")?.toString()?.toBoolean() == true) {
        add(modRuntime, "maven.modrinth:litematica:$litematicaVersion")
        add(modRuntime, "maven.modrinth:malilib:$malilibVersion")
    }

    // panel-lib-gpui (GPUI overlay UI — bundled jar-in-jar, client environment only so dedicated servers ignore it)
    add(modImpl, "dev.harrison:panel-lib-gpui-mc$mcVersion:$panelLibGpuiVersion")
    include("dev.harrison:panel-lib-gpui-mc$mcVersion:$panelLibGpuiVersion")

    // panel-lib-gpui's stock native host: one small mod per platform (0.4.0-dev.4+), included only for platforms this
    // jar has no host of its own for (native/panel-host/dist/<platform>, packed below). -PpanelLibNatives=none: none.
    val ownHostDist = (rootProject.findProperty("panelHostDist") as String?)?.takeIf { it.isNotBlank() }?.let { file(it) }
        ?: rootProject.file("native/panel-host/dist")
    for (p in listOf("linux-x86_64", "macos-aarch64", "macos-x86_64", "windows-x86_64")) {
        if (rootProject.findProperty("panelLibNatives") == "none" || ownHostDist.resolve(p).listFiles()?.isNotEmpty() == true) continue
        val dep = "dev.harrison:panel-lib-gpui-natives-$p:$panelLibGpuiVersion"
        add(modRuntime, dep)
        include(dep)
    }

    // Optional dev auth
    add(modRuntime, "me.djtheredstoner:DevAuth-fabric:1.2.2")

    testImplementation("org.junit.jupiter:junit-jupiter:5.10.0")
    testImplementation("org.jetbrains.kotlin:kotlin-test:2.4.0")
}

loom {
    splitEnvironmentSourceSets()

    mods {
        register("openschematic_connector") {
            sourceSet(sourceSets["main"])
            sourceSet(sourceSets["client"])
        }
    }

    @Suppress("UnstableApiUsage")
    enableModProvidedJavadoc.set(false)

    runs {
        named("client") {
            client()
            configName = "Fabric Client ($mcVersion)"
            ideConfigGenerated(stonecutter.current.isActive)
            runDir("../../run/$mcVersion-client")
            if (findProperty("devauth")?.toString()?.toBoolean() == true) {
                vmArg("-Ddevauth.enabled=true")
            }
            (findProperty("gpuiDriver") as String?)?.takeIf { it.isNotBlank() }?.let {
                vmArg("-Dpanellib.gpui.driver=$it")
            }
            (findProperty("devUpdateManifestUrl") as String?)?.takeIf { it.isNotBlank() }?.let {
                vmArg("-Dopenschematic.devUpdateManifestUrl=$it")
            }
            (findProperty("quickPlayWorld") as String?)?.takeIf { it.isNotBlank() }?.let {
                programArg("--quickPlaySingleplayer")
                programArg(it)
            }
            (findProperty("quickPlayServer") as String?)?.takeIf { it.isNotBlank() }?.let {
                programArg("--quickPlayMultiplayer")
                programArg(it)
            }
        }
        named("server") {
            server()
            configName = "Fabric Server ($mcVersion)"
            ideConfigGenerated(stonecutter.current.isActive)
            runDir("../../run/$mcVersion-server")
        }
    }
}

// Fabric bundles Windows x64, macOS arm64, macOS x64, and Linux x64 (omits Linux arm64).
val fabricFlowRunnerPlatforms = setOf(
    "windows-x86_64",
    "macos-aarch64",
    "macos-x86_64",
    "linux-x86_64",
)
val flowRunnerDistDir: File? = (rootProject.findProperty("flowRunnerDist") as String?)
    ?.takeIf { it.isNotBlank() }
    ?.let { file(it) }
    ?: rootProject.file("native/flow-runner/dist").takeIf { it.isDirectory }
val generatedFlowNativesDir = layout.buildDirectory.dir("generated/flow-runner-natives")

val prepareBundledFlowRunners by tasks.registering {
    outputs.dir(generatedFlowNativesDir)
    inputs.property("allowedPlatforms", fabricFlowRunnerPlatforms.sorted().joinToString(","))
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
            ?.filter { it.isDirectory && it.name in fabricFlowRunnerPlatforms }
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

tasks.named<ProcessResources>("processResources") {
    dependsOn(prepareBundledFlowRunners)
    from(generatedFlowNativesDir)
}

// panel-lib-gpui's native host with FlowNodes' editor views (native/panel-host, built per platform by build-dist.sh):
// dist/<platform>/<library> goes into the jar as natives/<platform>/<library>, where panel-lib looks for the host that
// fabric.mod.json names. Without it panel-lib uses its own host and the Script editor's code view is missing.
val panelHostDistDir: File? = (rootProject.findProperty("panelHostDist") as String?)
    ?.takeIf { it.isNotBlank() }
    ?.let { file(it) }
    ?: rootProject.file("native/panel-host/dist").takeIf { it.isDirectory }

tasks.named<ProcessResources>("processResources") {
    if (panelHostDistDir != null) {
        from(panelHostDistDir) {
            into("natives")
            include("*/libopenschematic_host.so", "*/libopenschematic_host.dylib", "*/openschematic_host.dll")
        }
    }
}

tasks.withType<ProcessResources>().configureEach {
    inputs.property("version", project.version)
    inputs.property("minecraft_compat", mcCompat)
    inputs.property("loader_min", loaderMin)
    inputs.property("flk_min", flkMin)
    inputs.property("java_version", javaVer)

    filesMatching("fabric.mod.json") {
        expand(
            "version" to project.version,
            "minecraft_compat" to mcCompat,
            "loader_min" to loaderMin,
            "flk_min" to flkMin,
            "java_version" to javaVer.toString(),
        )
    }
}

tasks.jar {
    from(rootProject.file("LICENSE")) {
        rename { "${it}_${base.archivesName.get()}" }
    }
}

java {
    withSourcesJar()
    sourceCompatibility = JavaVersion.toVersion(javaVer)
    targetCompatibility = JavaVersion.toVersion(javaVer)
    toolchain {
        languageVersion = JavaLanguageVersion.of(javaVer)
    }
}

kotlin {
    jvmToolchain(javaVer)
}

tasks.register<Copy>("buildAndCollect") {
    group = "build"
    from(tasks.named(if ("remapJar" in tasks.names) "remapJar" else "jar"))
    into(rootProject.layout.buildDirectory.dir("libs/${project.version}"))
    dependsOn("build")
}

tasks.withType<Test> {
    useJUnitPlatform()
}
