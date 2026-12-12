package org.openschematic.connector.core.flow

import com.google.gson.JsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.net.URLClassLoader
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.Base64
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import java.util.zip.CRC32
import java.util.zip.Deflater
import java.util.zip.GZIPOutputStream

class FlowScriptsFeatureTest {

    private fun locateBuiltRunner(): Path? {
        FlowRunnerLocator.locate()?.let { return it }
        val bin = FlowRunnerLocator.executableName()
        val cwd = Paths.get("").toAbsolutePath().normalize()
        val candidates = listOf(
            cwd.resolve("native/flow-runner/target/release/$bin"),
            cwd.resolve("../native/flow-runner/target/release/$bin"),
        )
        return candidates.firstOrNull { FlowRunnerLocator.isUsableExecutable(it) }?.normalize()
    }

    private fun createSyntheticRunnerJar(
        jarPath: Path,
        runnerBinary: Path,
        overrideHash: String? = null,
    ): URLClassLoader {
        val platform = FlowRunnerLocator.currentPlatformKey()
        val binName = FlowRunnerLocator.executableName()
        val rawBytes = Files.readAllBytes(runnerBinary)
        val sha = overrideHash ?: BundledFlowRunner.sha256File(runnerBinary)
        val gzBytes = ByteArrayOutputStream().use { bos ->
            GZIPOutputStream(bos).use { it.write(rawBytes) }
            bos.toByteArray()
        }
        JarOutputStream(Files.newOutputStream(jarPath)).use { jos ->
            jos.putNextEntry(JarEntry("natives/flow-runner/$platform/$binName.gz"))
            jos.write(gzBytes)
            jos.closeEntry()

            jos.putNextEntry(JarEntry("natives/flow-runner/SHA256SUMS.txt"))
            jos.write("$sha  $platform/$binName\n".toByteArray(StandardCharsets.UTF_8))
            jos.closeEntry()
        }
        return URLClassLoader(arrayOf(jarPath.toUri().toURL()), null)
    }

    @Test
    fun `bundled runner extracts into mod dataDir, verifies SHA-256 before every start, and heals tampered binary`(@TempDir tempDir: Path) {
        val runner = locateBuiltRunner()
        assumeTrue(runner != null, "flow-runner binary not built")

        val jarPath = tempDir.resolve("bundled.jar")
        val dataDir = tempDir.resolve("mod-data")
        createSyntheticRunnerJar(jarPath, runner!!).use { cl ->
            val bundled = BundledFlowRunner(dataDir = dataDir, classLoader = cl)
            val avail = bundled.probeOnce()
            assertTrue(avail is BundledFlowRunner.Availability.Ready, "Expected Ready, got $avail")
            val ready = avail as BundledFlowRunner.Availability.Ready
            assertTrue(ready.bundled)
            assertTrue(ready.executable.startsWith(dataDir.toAbsolutePath().normalize()), "Must extract inside mod dataDir, not shared temp")
            assertNotNull(ready.expectedSha256)

            // Tamper with extracted binary on disk -> pre-start verifier must detect and re-extract cleanly
            val originalSize = Files.size(ready.executable)
            Files.writeString(ready.executable, "TAMPERED_BINARY", StandardCharsets.UTF_8)
            assertTrue(Files.size(ready.executable) < originalSize)

            val service = FlowExecutorService(bundled)
            val doc = FlowDocumentFormat.wrapTypeScript(
                "const b = Build.create('ok'); b.set(0,0,0,'minecraft:stone'); return { schematic: b };",
                "Tamper Test",
            )
            val res = service.submit(FlowRunRequest(doc)).future.get(10, TimeUnit.SECONDS)
            assertTrue(res is FlowRunResult.Success, "Expected re-extraction and success after tamper, got $res")
            assertEquals(ready.expectedSha256, BundledFlowRunner.sha256File(ready.executable))
            service.shutdown()
        }
    }

    @Test
    fun `bundled runner refuses to start when JAR checksum mismatches`(@TempDir tempDir: Path) {
        val runner = locateBuiltRunner()
        assumeTrue(runner != null, "flow-runner binary not built")

        val jarPath = tempDir.resolve("bad-hash.jar")
        val dataDir = tempDir.resolve("mod-data")
        createSyntheticRunnerJar(jarPath, runner!!, overrideHash = "0".repeat(64)).use { cl ->
            val bundled = BundledFlowRunner(dataDir = dataDir, classLoader = cl)
            val avail = bundled.probeOnce()
            assertTrue(avail is BundledFlowRunner.Availability.Unavailable, "Expected Unavailable, got $avail")
            val unavail = avail as BundledFlowRunner.Availability.Unavailable
            assertEquals(FlowFailureKind.INTEGRITY_FAILED, unavail.kind)
        }
    }

    @Test
    fun `noexec or non-runnable host is detected once at startup with clear console and player messages`(@TempDir tempDir: Path) {
        val fakeBin = tempDir.resolve("flow-runner")
        Files.writeString(fakeBin, "not an executable", StandardCharsets.UTF_8)
        fakeBin.toFile().setExecutable(false, false)

        val dataDir = tempDir.resolve("server-data")
        val bundled = BundledFlowRunner(dataDir = dataDir, explicitPath = fakeBin, classLoader = URLClassLoader(emptyArray(), null))
        val svc = ServerScriptService(dataDir = dataDir, bundledRunner = bundled)
        val startupLine = svc.initializeAtStartup()

        assertTrue(startupLine.contains("disabled", ignoreCase = true) || startupLine.contains("unavailable", ignoreCase = true), startupLine)
        assertFalse(startupLine.contains("\n"), "Startup console message must be a single clean line")

        val runRes = svc.submitLocalRun(UUID.randomUUID(), """{"format":3,"nodes":[],"edges":[]}""", JsonObject()).get(2, TimeUnit.SECONDS)
        assertTrue(runRes is FlowRunResult.Failure)
        val fail = runRes as FlowRunResult.Failure
        assertTrue(fail.kind == FlowFailureKind.RUNNER_BLOCKED || fail.kind == FlowFailureKind.RUNNER_NOT_FOUND, "Got $fail")
        assertTrue(fail.message.isNotBlank())
    }

    @Test
    fun `fresh server default runs nothing until admin adds or allowlists a script`(@TempDir tempDir: Path) {
        val svc = ServerScriptService(dataDir = tempDir)
        assertTrue(svc.settings.enabled)
        assertEquals(ServerAllowlistMode.CURATED, svc.settings.allowlistMode)
        assertTrue(svc.allowlist.isEmpty())
        assertTrue(svc.workspace.listScripts().isEmpty())

        // Remote site script must be refused on a fresh install
        val refusal = svc.checkPermissionAndPolicy(
            isServerLocal = false,
            remoteFlowId = "flow_123",
            remoteVisibility = "public",
            documentSha256 = "abc",
            canRunCurated = true,
            canRunSite = false,
            canRunCustom = false,
        )
        assertNotNull(refusal, "Fresh install must refuse non-allowlisted site script")
        assertTrue(refusal!!.contains("/osc script allow", ignoreCase = true), refusal)

        // Allowlisting exact flowId + sha256 permits only that revision
        svc.allowlist.allow("flow_123", sha256 = "sha_v1", addedBy = "Admin")
        assertNull(
            svc.checkPermissionAndPolicy(
                isServerLocal = false,
                remoteFlowId = "flow_123",
                remoteVisibility = "public",
                documentSha256 = "sha_v1",
                canRunCurated = true,
                canRunSite = false,
                canRunCustom = false,
            ),
        )
        assertNotNull(
            svc.checkPermissionAndPolicy(
                isServerLocal = false,
                remoteFlowId = "flow_123",
                remoteVisibility = "public",
                documentSha256 = "sha_v2_edited",
                canRunCurated = true,
                canRunSite = false,
                canRunCustom = false,
            ),
            "Edited revision must be rejected when allowlist pins SHA-256",
        )
    }

    @Test
    fun `local player-written scripts never nag while downloaded site scripts keep consent until reviewed`(@TempDir tempDir: Path) {
        val workspace = LocalScriptWorkspace(tempDir.resolve("scripts"))
        val trustStore = FlowTrustStore(tempDir.resolve("flow-trust.json"))

        val localScript = workspace.createStarterScript("my-pillar", asTypeScript = true)
        val localSha = FlowTrustStore.sha256Hex(Files.readString(localScript.path))
        assertEquals(ScriptOrigin.LOCAL, localScript.sync.origin)
        assertFalse(localScript.requiresConsent(trustStore, localSha), "Player-authored local script must not nag")

        val downloadedDoc = """{"format":3,"name":"Site Tower","nodes":[],"edges":[]}"""
        val dlSha = FlowTrustStore.sha256Hex(downloadedDoc)
        val downloaded = workspace.saveDownloadedFlow(
            flowId = "site_tower",
            name = "Site Tower",
            documentJson = downloadedDoc,
            revision = 2,
            documentSha256 = dlSha,
            authorName = "Builder",
        )
        assertEquals(ScriptOrigin.REMOTE_DOWNLOAD, downloaded.sync.origin)
        assertTrue(downloaded.requiresConsent(trustStore, dlSha), "Downloaded site script must keep consent gate")

        trustStore.trust(downloaded.consentFlowKey(), dlSha)
        assertFalse(downloaded.requiresConsent(trustStore, dlSha), "Reviewed & trusted download should run")
        assertTrue(downloaded.requiresConsent(trustStore, "different_sha"), "Updated download must re-ask consent")
    }

    @Test
    fun `workspace generates dts and reference from flow-api-spec and live watcher detects edits`(@TempDir tempDir: Path) {
        val runner = locateBuiltRunner()
        assumeTrue(runner != null, "flow-runner binary not built")

        val proc = FlowRunnerProcess(runner!!)
        val workspace = LocalScriptWorkspace(tempDir.resolve("scripts"))
        workspace.ensureInitialized(proc, specVersion = "69b366f")

        assertTrue(Files.isRegularFile(workspace.dtsPath()))
        assertTrue(Files.isRegularFile(workspace.referencePath()))
        assertTrue(Files.isRegularFile(workspace.rootDir.resolve("tsconfig.json")))

        val dts = Files.readString(workspace.dtsPath(), StandardCharsets.UTF_8)
        assertTrue(dts.contains("declare class Build"), "d.ts missing Build class")
        assertTrue(dts.contains("declare const input:"), "d.ts missing input helpers")

        val starter = workspace.createStarterScript("watch-test", asTypeScript = true, runner = proc)
        val latch = CountDownLatch(1)
        ScriptFileWatcher(
            rootDir = workspace.rootDir,
            debounceMs = 60L,
            pollIntervalMs = 80L,
            onScriptChanged = { latch.countDown() },
        ).use { watcher ->
            watcher.watchActiveFile(starter.path)
            watcher.start()
            Thread.sleep(120)
            Files.writeString(
                starter.path,
                Files.readString(starter.path, StandardCharsets.UTF_8) + "\n// edit\n",
                StandardCharsets.UTF_8,
            )
            assertTrue(latch.await(2, TimeUnit.SECONDS), "Hybrid watcher must detect save promptly (<2s even on macOS)")
        }
    }

    @Test
    fun `enforces portable hard memory ceiling against PNG bomb and worker-thread cap`(@TempDir tempDir: Path) {
        val runner = locateBuiltRunner()
        assumeTrue(runner != null, "flow-runner binary not built")

        val proc = FlowRunnerProcess(runner!!)
        val pngB64 = Base64.getEncoder().encodeToString(makeSolidPng(4000, 4000))
        val bombDoc = """
            {
              "format": 3,
              "nodes": [
                { "id": "bomb", "type": "code", "data": { "code": "const img = Blocks.image('$pngB64'); return { w: img.width };" } },
                { "id": "out", "type": "output", "data": { "label": "w" } }
              ],
              "edges": [{ "source": "bomb", "target": "out" }]
            }
        """.trimIndent()

        val bombRes = proc.runBlocking(
            FlowRunRequest(
                documentJson = bombDoc,
                limits = FlowRunLimits(timeoutMs = 5_000L, maxMemoryMb = 32, maxThreads = 2),
            ),
        )
        assertTrue(bombRes is FlowRunResult.Failure, "Expected Failure for 64MB PNG bomb under 32MB limit, got $bombRes")
        val fail = bombRes as FlowRunResult.Failure
        assertEquals(FlowFailureKind.MEMORY_LIMIT, fail.kind, "Expected MEMORY_LIMIT, got $fail")
        assertTrue(
            fail.message.contains("memory limit", ignoreCase = true) ||
                fail.message.contains("max_total_host_bytes", ignoreCase = true),
            fail.message,
        )

        // Worker-thread cap verification
        val okDoc = FlowDocumentFormat.wrapTypeScript(
            "const f = Field.sphere(8); return { schematic: f.voxelize('minecraft:stone') };",
            "Thread Cap Test",
            proc,
        )
        val okRes = proc.runBlocking(
            FlowRunRequest(
                documentJson = okDoc,
                schematicFormat = FlowSchematicFormat.LITEMATIC,
                limits = FlowRunLimits(timeoutMs = 10_000L, maxMemoryMb = 128, maxThreads = 2),
            ),
        )
        assertTrue(okRes is FlowRunResult.Success, "Expected Success, got $okRes")
        val success = okRes as FlowRunResult.Success
        assertEquals(2, success.runtime?.workerThreads, "Expected rayon worker pool capped at 2 threads")
    }

    @Test
    fun `missing bundled platform produces single clear startup message matching noexec format`(@TempDir tempDir: Path) {
        val emptyJarLoader = object : ClassLoader(null) {
            override fun getResourceAsStream(name: String): java.io.InputStream? = null
        }
        val bundled = BundledFlowRunner(
            dataDir = tempDir.resolve("data"),
            classLoader = emptyJarLoader,
            platformKey = "linux-aarch64",
            executableName = "flow-runner",
        )
        val avail = bundled.probeOnce()
        assertTrue(avail is BundledFlowRunner.Availability.Unavailable, "Expected Unavailable, got $avail")
        val unavail = avail as BundledFlowRunner.Availability.Unavailable
        assertEquals(FlowFailureKind.RUNNER_NOT_FOUND, unavail.kind)
        assertEquals(
            "Local scripts disabled: no bundled script runner for platform linux-aarch64.",
            unavail.consoleMessage,
        )
        assertTrue(avail === bundled.probeOnce(), "Probe must cache unavailable status without retrying")
    }

    private fun makeSolidPng(width: Int, height: Int): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
        fun writeChunk(tag: String, data: ByteArray) {
            val dos = DataOutputStream(out)
            dos.writeInt(data.size)
            val tagBytes = tag.toByteArray(StandardCharsets.US_ASCII)
            dos.write(tagBytes)
            dos.write(data)
            val crc = CRC32()
            crc.update(tagBytes)
            crc.update(data)
            dos.writeInt(crc.value.toInt())
        }
        val ihdr = ByteArrayOutputStream().apply {
            val d = DataOutputStream(this)
            d.writeInt(width)
            d.writeInt(height)
            d.writeByte(8) // bit depth
            d.writeByte(2) // RGB
            d.writeByte(0)
            d.writeByte(0)
            d.writeByte(0)
        }.toByteArray()
        writeChunk("IHDR", ihdr)

        val rowLen = 1 + width * 3
        val raw = ByteArray(rowLen * height)
        val deflater = Deflater(Deflater.BEST_COMPRESSION)
        deflater.setInput(raw)
        deflater.finish()
        val idat = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        while (!deflater.finished()) {
            val n = deflater.deflate(buf)
            if (n > 0) idat.write(buf, 0, n)
        }
        deflater.end()
        writeChunk("IDAT", idat.toByteArray())
        writeChunk("IEND", ByteArray(0))
        return out.toByteArray()
    }

    @Test
    fun `replaceSingleScriptSource updates single code node while rejecting multi-node graphs`() {
        val originalTs = "const b = Build.create('A');\nb.set(0, 0, 0, 'minecraft:stone');\nreturn { schematic: b };\n"
        val doc = FlowDocumentFormat.wrapTypeScript(originalTs, "Demo", runner = null)
        val updatedTs = "const b = Build.create('B');\nb.set(0, 1, 0, 'minecraft:oak_planks');\nreturn { schematic: b };\n"

        val replaced = FlowDocumentFormat.replaceSingleScriptSource(doc, updatedTs)
        assertNotNull(replaced)
        assertEquals(updatedTs, FlowDocumentFormat.extractSingleScriptSource(replaced!!))
        assertTrue(replaced.contains("\"name\": \"Demo\""), "Expected metadata/name preserved in replaced JSON")

        val multiNode = """
            {
              "format": 3,
              "name": "Multi",
              "nodes": [
                {"id": "c1", "type": "code", "data": {"code": "return {};"}},
                {"id": "c2", "type": "code", "data": {"code": "return {};"}}
              ],
              "edges": []
            }
        """.trimIndent()
        assertEquals(null, FlowDocumentFormat.replaceSingleScriptSource(multiNode, updatedTs))
    }

    @Test
    fun `extractErrorLocation parses line and column formats from flow-engine errors`() {
        assertEquals(4 to 12, FlowDocumentFormat.extractErrorLocation("SyntaxError: unexpected token at line 4, column 12"))
        assertEquals(7 to 3, FlowDocumentFormat.extractErrorLocation("ReferenceError: foo is not defined\n    at <eval>:7:3"))
        assertEquals(11 to 1, FlowDocumentFormat.extractErrorLocation("TypeScript error on line 11"))
        assertEquals(9 to 5, FlowDocumentFormat.extractErrorLocation("Error at line 9:5"))
        assertEquals(null, FlowDocumentFormat.extractErrorLocation("Script timed out after 5000 ms"))
    }

    @Test
    fun `createStarterFlow writes valid multi-node format-3 document that runs in flow-runner`(@TempDir tempDir: Path) {
        val ws = LocalScriptWorkspace(tempDir)
        val entry = ws.createStarterFlow("watchtower-flow")
        assertTrue(!entry.isTypeScript)
        assertTrue(entry.relativePath.endsWith(".flow.json"))

        val json = FlowDocumentFormat.loadAsFormat3Json(entry.path)
        assertTrue(FlowDocumentFormat.isMultiNodeFlow(json))
        assertEquals(3, FlowDocumentFormat.countInputNodes(json))

        val runner = locateBuiltRunner()
        assumeTrue(runner != null, "flow-runner binary not built")
        val res = FlowRunnerProcess(runner!!).runBlocking(
            FlowRunRequest(
                documentJson = json,
                schematicFormat = FlowSchematicFormat.LITEMATIC,
                limits = FlowRunLimits.CLIENT_DEFAULT,
            ),
        )
        assertTrue(res is FlowRunResult.Success, "Expected starter multi-node flow to succeed, got $res")
        val ok = res as FlowRunResult.Success
        val schem = ok.firstSchematic()
        assertNotNull(schem, "Expected schematic output from starter multi-node flow")
        val blocks = schem!!.summary?.takeIf { it.isJsonObject }?.asJsonObject?.get("blocks")?.asLong ?: 0L
        assertTrue(blocks > 50, "Expected watchtower build with >50 blocks, got $blocks")
    }
}
