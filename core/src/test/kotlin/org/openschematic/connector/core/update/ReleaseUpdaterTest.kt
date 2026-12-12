package org.openschematic.connector.core.update

import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.net.URI
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class ReleaseUpdaterTest {

    private lateinit var server: HttpServer
    private lateinit var baseUrl: String

    @Volatile private var manifestBody: String = "{}"
    @Volatile private var fabricJarBytes: ByteArray = ByteArray(0)
    @Volatile private var paperJarBytes: ByteArray = ByteArray(0)
    @Volatile private var redirectTarget: String? = null

    @BeforeEach
    fun setUp() {
        fabricJarBytes = buildFakeJar("fabric.mod.json" to """{"id":"openschematic_connector"}""")
        paperJarBytes = buildFakeJar("plugin.yml" to "name: OpenSchematicConnector\nversion: 0.2.0\n")

        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        baseUrl = "http://127.0.0.1:${server.address.port}"

        server.createContext("/manifest.json") { ex ->
            val bytes = manifestBody.toByteArray(StandardCharsets.UTF_8)
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(200, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        server.createContext("/download/fabric.jar") { ex ->
            val redir = redirectTarget
            if (redir != null) {
                ex.responseHeaders.add("Location", redir)
                ex.sendResponseHeaders(302, -1)
                ex.close()
                return@createContext
            }
            ex.sendResponseHeaders(200, fabricJarBytes.size.toLong())
            ex.responseBody.use { it.write(fabricJarBytes) }
        }
        server.createContext("/download/paper.jar") { ex ->
            ex.sendResponseHeaders(200, paperJarBytes.size.toLong())
            ex.responseBody.use { it.write(paperJarBytes) }
        }
        server.start()
    }

    @AfterEach
    fun tearDown() {
        server.stop(0)
    }

    private fun buildFakeJar(vararg entries: Pair<String, String>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zos ->
            for ((name, content) in entries) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(content.toByteArray(StandardCharsets.UTF_8))
                zos.closeEntry()
            }
        }
        return out.toByteArray()
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun manifestJson(
        version: String,
        fabricSha: String = sha256(fabricJarBytes),
        paperSha: String = sha256(paperJarBytes),
        fabricUrl: String = "$baseUrl/download/fabric.jar",
        paperUrl: String = "$baseUrl/download/paper.jar",
    ): String = """
        {
          "schema_version": 1,
          "version": "$version",
          "tag": "v$version",
          "published_at": "2026-12-08T00:00:00Z",
          "release_url": "https://github.com/Schem-at/openschematic-connector/releases/tag/v$version",
          "changelog_summary": "Bug fixes and improvements",
          "artifacts": [
            {
              "id": "fabric-1.21.11",
              "loader": "fabric",
              "side": "both",
              "minecraft_versions": ["1.21.11"],
              "minecraft_min": "1.21.11",
              "minecraft_max": "1.21.11",
              "java_min": 21,
              "filename": "openschematic-connector-fabric-mc1.21.11-$version.jar",
              "url": "$fabricUrl",
              "sha256": "$fabricSha",
              "size_bytes": ${fabricJarBytes.size}
            },
            {
              "id": "paper-spigot",
              "loader": "paper",
              "compatible_loaders": ["paper", "spigot", "purpur"],
              "side": "server",
              "minecraft_versions": ["1.21.8", "1.21.11", "26.3"],
              "minecraft_min": "1.21.8",
              "minecraft_max": null,
              "java_min": 21,
              "filename": "openschematic-connector-paper-spigot-$version.jar",
              "url": "$paperUrl",
              "sha256": "$paperSha",
              "size_bytes": ${paperJarBytes.size}
            }
          ],
          "natives": []
        }
    """.trimIndent()

    @Test
    fun `SemVer comparison handles release, pre-release, and leading v`() {
        assertTrue(SemVer.parse("v0.2.0")!! > SemVer.parse("0.1.0")!!)
        assertTrue(SemVer.parse("0.2.0")!! > SemVer.parse("0.2.0-rc.1")!!)
        assertTrue(SemVer.parse("0.2.0-rc.2")!! > SemVer.parse("0.2.0-rc.1")!!)
        assertEquals(0, SemVer.parse("0.1.0")!!.compareTo(SemVer.parse("v0.1.0+build.1")!!))
        assertNull(SemVer.parse("not-a-version"))
    }

    @Test
    fun `URL allowlist enforces HTTPS and Schem-at openschematic-connector repo only`() {
        assertTrue(ReleaseUpdater.isAllowedManifestUrl(URI.create(ReleaseUpdater.DEFAULT_MANIFEST_URL)))
        assertFalse(ReleaseUpdater.isAllowedManifestUrl(URI.create("http://github.com/Schem-at/openschematic-connector/releases/latest/download/manifest.json")))
        assertFalse(ReleaseUpdater.isAllowedManifestUrl(URI.create("https://github.com/evil/openschematic-connector/releases/latest/download/manifest.json")))

        assertTrue(ReleaseUpdater.isAllowedDownloadUrl(URI.create("https://github.com/Schem-at/openschematic-connector/releases/download/v0.2.0/foo.jar")))
        assertFalse(ReleaseUpdater.isAllowedDownloadUrl(URI.create("https://evil.example.com/foo.jar")))

        assertTrue(ReleaseUpdater.isAllowedRedirectTarget(URI.create("https://objects.githubusercontent.com/github-production-release-asset/foo")))
        assertTrue(ReleaseUpdater.isAllowedRedirectTarget(URI.create("https://release-assets.githubusercontent.com/foo")))
        assertFalse(ReleaseUpdater.isAllowedRedirectTarget(URI.create("http://objects.githubusercontent.com/foo")))
        assertFalse(ReleaseUpdater.isAllowedRedirectTarget(URI.create("https://evil.example.com/foo")))
    }

    @Test
    fun `UpdateMode OFF performs no network check`() {
        val updater = ReleaseUpdater(manifestUrl = "$baseUrl/manifest.json", allowInsecureTestUrls = true)
        val res = updater.checkForUpdate("0.1.0", UpdateLoader.FABRIC, "1.21.11", UpdateMode.OFF)
        assertEquals(UpdateCheckResult.Disabled, res)
    }

    @Test
    fun `never downgrades or updates when already on latest or newer version`() {
        manifestBody = manifestJson("0.1.0")
        val updater = ReleaseUpdater(manifestUrl = "$baseUrl/manifest.json", allowInsecureTestUrls = true)

        assertTrue(updater.checkForUpdate("0.1.0", UpdateLoader.FABRIC, "1.21.11", UpdateMode.NOTIFY) is UpdateCheckResult.UpToDate)
        assertTrue(updater.checkForUpdate("0.3.0", UpdateLoader.FABRIC, "1.21.11", UpdateMode.NOTIFY) is UpdateCheckResult.UpToDate)
    }

    @Test
    fun `matches exact MC version for Fabric and rejects wrong MC version`() {
        manifestBody = manifestJson("0.2.0")
        val updater = ReleaseUpdater(manifestUrl = "$baseUrl/manifest.json", allowInsecureTestUrls = true)

        val match = updater.checkForUpdate("0.1.0", UpdateLoader.FABRIC, "1.21.11", UpdateMode.NOTIFY)
        assertTrue(match is UpdateCheckResult.UpdateAvailable, "Got $match")
        assertEquals("fabric-1.21.11", (match as UpdateCheckResult.UpdateAvailable).artifact.id)

        val wrongMc = updater.checkForUpdate("0.1.0", UpdateLoader.FABRIC, "1.20.4", UpdateMode.NOTIFY)
        assertTrue(wrongMc is UpdateCheckResult.NoCompatibleArtifact, "Got $wrongMc")
    }

    @Test
    fun `stages verified Paper plugin jar atomically and rejects tampered SHA-256 without touching existing jar`(@TempDir dir: Path) {
        val updateDir = dir.resolve("plugins/update")
        Files.createDirectories(updateDir)
        val existing = updateDir.resolve("OpenSchematicConnector.jar")
        Files.writeString(existing, "previous-working-jar")

        // 1) Tampered SHA-256 must fail and leave existing file intact with no leftover .part files
        manifestBody = manifestJson("0.2.0", paperSha = "0".repeat(64))
        val updater = ReleaseUpdater(manifestUrl = "$baseUrl/manifest.json", allowInsecureTestUrls = true)
        val availBad = updater.checkForUpdate("0.1.0", UpdateLoader.PAPER, "1.21.11", UpdateMode.AUTO) as UpdateCheckResult.UpdateAvailable
        val badStage = updater.stageUpdate(
            available = availBad,
            stagingDir = updateDir,
            targetFilename = "OpenSchematicConnector.jar",
            expectedJarEntry = "plugin.yml",
            autoAppliedOnRestart = true,
        )
        assertTrue(badStage is UpdateStageResult.Failed, "Expected Failed for bad SHA-256, got $badStage")
        assertEquals("previous-working-jar", Files.readString(existing))
        assertTrue(Files.list(updateDir).use { s -> s.noneMatch { it.fileName.toString().endsWith(".part") } })

        // 2) Valid SHA-256 stages cleanly
        manifestBody = manifestJson("0.2.0")
        val availGood = updater.checkForUpdate("0.1.0", UpdateLoader.PAPER, "1.21.11", UpdateMode.AUTO) as UpdateCheckResult.UpdateAvailable
        val goodStage = updater.stageUpdate(
            available = availGood,
            stagingDir = updateDir,
            targetFilename = "OpenSchematicConnector.jar",
            expectedJarEntry = "plugin.yml",
            autoAppliedOnRestart = true,
        )
        assertTrue(goodStage is UpdateStageResult.Staged, "Expected Staged, got $goodStage")
        assertEquals(sha256(paperJarBytes), (goodStage as UpdateStageResult.Staged).sha256)
        assertTrue(Files.readAllBytes(existing).contentEquals(paperJarBytes))
    }

    @Test
    fun `rejects wrong loader jar missing expected descriptor`(@TempDir dir: Path) {
        // Point the Paper manifest entry at the Fabric jar (missing plugin.yml)
        manifestBody = manifestJson("0.2.0", paperSha = sha256(fabricJarBytes), paperUrl = "$baseUrl/download/fabric.jar")
        val updater = ReleaseUpdater(manifestUrl = "$baseUrl/manifest.json", allowInsecureTestUrls = true)
        val avail = updater.checkForUpdate("0.1.0", UpdateLoader.PAPER, "1.21.11", UpdateMode.AUTO) as UpdateCheckResult.UpdateAvailable
        val staged = updater.stageUpdate(
            available = avail,
            stagingDir = dir,
            targetFilename = "OpenSchematicConnector.jar",
            expectedJarEntry = "plugin.yml",
            autoAppliedOnRestart = true,
        )
        assertTrue(staged is UpdateStageResult.Failed, "Expected Failed for wrong-loader jar, got $staged")
        assertFalse(Files.exists(dir.resolve("OpenSchematicConnector.jar")))
    }

    @Test
    fun `detects managed launchers and refuses to stage updates under them`(@TempDir dir: Path) {
        val modrinthEnv = mapOf("INSIDE_MODRINTH_SANDBOX" to "1")
        assertEquals("Modrinth App", LauncherDetector.detect(dir, modrinthEnv))

        val prismDir = dir.resolve("PrismLauncher/instances/MyPack/.minecraft")
        Files.createDirectories(prismDir)
        Files.writeString(prismDir.parent.resolve("instance.cfg"), "InstanceType=OneSix\n")
        Files.writeString(prismDir.parent.resolve("mmc-pack.json"), "{}")
        assertEquals("Prism Launcher", LauncherDetector.detect(prismDir, emptyMap()))

        val cfDir = dir.resolve("cf-instance")
        Files.createDirectories(cfDir)
        Files.writeString(cfDir.resolve("minecraftinstance.json"), "{}")
        assertEquals("CurseForge App", LauncherDetector.detect(cfDir, emptyMap()))

        // Updater skips staging when managedLauncher is non-null
        manifestBody = manifestJson("0.2.0")
        val updater = ReleaseUpdater(manifestUrl = "$baseUrl/manifest.json", allowInsecureTestUrls = true)
        val avail = updater.checkForUpdate(
            currentVersion = "0.1.0",
            loader = UpdateLoader.FABRIC,
            minecraftVersion = "1.21.11",
            mode = UpdateMode.AUTO,
            managedLauncher = "Modrinth App",
        ) as UpdateCheckResult.UpdateAvailable
        val res = updater.stageUpdate(avail, dir, expectedJarEntry = "fabric.mod.json", autoAppliedOnRestart = false)
        assertTrue(res is UpdateStageResult.SkippedManagedLauncher)
    }

    @Test
    fun `blocks untrusted redirect host in strict mode`() {
        val strictUpdater = ReleaseUpdater(manifestUrl = "https://evil.example.com/manifest.json")
        val res = strictUpdater.checkForUpdate("0.1.0", UpdateLoader.FABRIC, "1.21.11", UpdateMode.NOTIFY)
        assertTrue(res is UpdateCheckResult.Error)
        assertTrue((res as UpdateCheckResult.Error).message.contains("untrusted", ignoreCase = true))
    }
}
