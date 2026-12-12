package org.openschematic.connector.core.flow

import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream

/**
 * Extracts, verifies, and probes the bundled `flow-runner` binary from the mod/plugin JAR.
 *
 * Guarantees:
 * - Never downloads executables over the network.
 * - Extracts strictly into the mod/plugin's own data directory (`<dataDir>/natives/flow-runner/...`),
 *   never into a shared system temp folder.
 * - Verifies SHA-256 against the hash baked into `natives/flow-runner/SHA256SUMS.txt` inside the JAR
 *   before EVERY start, not only at extraction time.
 * - Probes execution ONCE at startup; if the host mounts data folders `noexec` or forbids starting
 *   processes, caches the failure cleanly so no per-command retries or stack traces occur.
 */
class BundledFlowRunner(
    private val dataDir: Path,
    private val explicitPath: Path? = null,
    private val classLoader: ClassLoader = BundledFlowRunner::class.java.classLoader,
    private val platformKey: String = FlowRunnerLocator.currentPlatformKey(),
    private val executableName: String = FlowRunnerLocator.executableName(),
) {
    companion object {
        const val RESOURCE_ROOT = "natives/flow-runner"
        const val CHECKSUMS_RESOURCE = "$RESOURCE_ROOT/SHA256SUMS.txt"

        fun sha256File(path: Path): String {
            val md = MessageDigest.getInstance("SHA-256")
            Files.newInputStream(path).use { input ->
                val buf = ByteArray(16 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    md.update(buf, 0, n)
                }
            }
            return md.digest().joinToString("") { "%02x".format(it) }
        }

        internal fun parseChecksums(text: String): Map<String, String> {
            val map = LinkedHashMap<String, String>()
            for (rawLine in text.lineSequence()) {
                val line = rawLine.trim()
                if (line.isEmpty() || line.startsWith("#")) continue
                val parts = line.split(Regex("\\s+"), limit = 2)
                if (parts.size == 2) {
                    val hash = parts[0].trim().lowercase()
                    val name = parts[1].trim().removePrefix("*").removePrefix("./")
                    if (hash.length == 64 && hash.all { it in '0'..'9' || it in 'a'..'f' }) {
                        map[name] = hash
                    }
                }
            }
            return map
        }
    }

    sealed interface Availability {
        data class Ready(
            val executable: Path,
            val expectedSha256: String?,
            val bundled: Boolean,
            val versionInfo: FlowRunnerVersionInfo,
        ) : Availability

        data class Unavailable(
            val kind: FlowFailureKind,
            val consoleMessage: String,
            val playerMessage: String,
        ) : Availability
    }

    @Volatile
    private var cachedAvailability: Availability? = null

    /**
     * Probes local `flow-runner` availability ONCE and caches the outcome.
     * Safe to call from startup or lazily on first access.
     */
    @Synchronized
    fun probeOnce(): Availability {
        cachedAvailability?.let { return it }
        val resolved = resolveAndProbe()
        cachedAvailability = resolved
        return resolved
    }

    fun currentAvailability(): Availability = cachedAvailability ?: probeOnce()

    /**
     * Verifies the runner binary immediately before every process spawn.
     * For bundled runners, recomputes the file SHA-256 against the hash baked into the JAR;
     * if tampered or missing, attempts one clean re-extraction from the JAR and re-verifies.
     */
    fun verifyBeforeStart(executable: Path, expectedSha256: String?, bundled: Boolean): String? {
        if (!Files.isRegularFile(executable)) {
            if (bundled && expectedSha256 != null) {
                val reExtracted = extractBundled(expectedSha256)
                if (reExtracted != null && matchesSha256(reExtracted, expectedSha256)) {
                    return null
                }
            }
            return "Local script runner is missing: ${executable.fileName}."
        }
        if (expectedSha256 != null) {
            if (!matchesSha256(executable, expectedSha256)) {
                if (bundled) {
                    val reExtracted = extractBundled(expectedSha256)
                    if (reExtracted != null && matchesSha256(reExtracted, expectedSha256)) {
                        return null
                    }
                }
                return "Local script runner failed integrity check (SHA-256 mismatch); refusing to start."
            }
        }
        if (!Files.isExecutable(executable)) {
            return "Local script runner is not executable (folder may be mounted noexec)."
        }
        return null
    }

    private fun resolveAndProbe(): Availability {
        // 1. Explicit override / system property / env var (for local dev & custom admin installs)
        val external = FlowRunnerLocator.locateOverride(explicitPath)
        if (external != null) {
            return probeExecutable(external, expectedSha256 = null, bundled = false)
        }

        // 2. Bundled runner inside JAR (hash-verified & extracted strictly into mod/plugin dataDir)
        val bundledHash = expectedBundledSha256()
        if (bundledHash != null) {
            val extracted = try {
                extractBundled(bundledHash)
            } catch (e: Exception) {
                return Availability.Unavailable(
                    kind = FlowFailureKind.RUNNER_BLOCKED,
                    consoleMessage = "Local scripts disabled: could not extract flow-runner into ${dataDir.toAbsolutePath()} (${e.message ?: e.javaClass.simpleName}).",
                    playerMessage = "Local scripts are unavailable on this host (could not prepare runner in plugin data folder).",
                )
            }
            if (extracted == null) {
                return Availability.Unavailable(
                    kind = FlowFailureKind.INTEGRITY_FAILED,
                    consoleMessage = "Local scripts disabled: bundled flow-runner for $platformKey failed SHA-256 verification.",
                    playerMessage = "Local scripts are unavailable because the bundled runner failed its integrity check.",
                )
            }
            return probeExecutable(extracted, expectedSha256 = bundledHash, bundled = true)
        }

        // 3. Fallback: previously installed binary in dataDir or PATH (dev builds without bundled natives)
        val fallback = FlowRunnerLocator.locate(configDir = dataDir, explicitPath = null)
        if (fallback != null) {
            return probeExecutable(fallback, expectedSha256 = null, bundled = false)
        }

        return Availability.Unavailable(
            kind = FlowFailureKind.RUNNER_NOT_FOUND,
            consoleMessage = "Local scripts disabled: no bundled script runner for platform $platformKey.",
            playerMessage = "Local scripts are unavailable on $platformKey (no bundled runner for this platform).",
        )
    }

    private fun probeExecutable(
        executable: Path,
        expectedSha256: String?,
        bundled: Boolean,
    ): Availability {
        val verifyErr = verifyBeforeStart(executable, expectedSha256, bundled)
        if (verifyErr != null) {
            val kind = if (verifyErr.contains("SHA-256")) FlowFailureKind.INTEGRITY_FAILED else FlowFailureKind.RUNNER_BLOCKED
            return Availability.Unavailable(
                kind = kind,
                consoleMessage = "Local scripts disabled: $verifyErr",
                playerMessage = "Local scripts are unavailable on this host: $verifyErr",
            )
        }

        return try {
            val pb = ProcessBuilder(executable.toAbsolutePath().toString(), "--version")
                .directory(dataDir.toFile())
            FlowRunnerProcess.scrubEnvironment(pb.environment())
            val proc = pb.start()
            val finished = proc.waitFor(3, TimeUnit.SECONDS)
            if (!finished) {
                FlowRunHandle.destroyTreeForcibly(proc)
                return Availability.Unavailable(
                    kind = FlowFailureKind.RUNNER_BLOCKED,
                    consoleMessage = "Local scripts disabled: flow-runner startup probe timed out.",
                    playerMessage = "Local scripts are unavailable on this host (runner did not respond).",
                )
            }
            val stdout = proc.inputStream.use { it.readAllBytes() }.toString(StandardCharsets.UTF_8).trim()
            val exit = proc.exitValue()
            if (exit != 0) {
                return Availability.Unavailable(
                    kind = FlowFailureKind.RUNNER_BLOCKED,
                    consoleMessage = "Local scripts disabled: flow-runner exited $exit during startup probe (host may restrict native execution).",
                    playerMessage = "Local scripts are unavailable on this host (the server environment does not allow running the script runner).",
                )
            }
            val info = FlowRunnerProcess.parseVersionOutput(stdout)
                ?: FlowRunnerVersionInfo("0.2.0", "unknown", platformKey.substringBefore('-'), platformKey.substringAfter('-', "unknown"))
            Availability.Ready(executable, expectedSha256, bundled, info)
        } catch (e: SecurityException) {
            Availability.Unavailable(
                kind = FlowFailureKind.RUNNER_BLOCKED,
                consoleMessage = "Local scripts disabled: JVM security policy blocks starting helper processes (${e.message ?: "SecurityException"}).",
                playerMessage = "Local scripts are disabled because this host forbids starting helper processes.",
            )
        } catch (e: Exception) {
            val reason = e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
            val hint = if (reason.contains("Permission denied", ignoreCase = true) || reason.contains("error=13")) {
                "data folder appears to be mounted noexec or blocks running programs"
            } else {
                reason
            }
            Availability.Unavailable(
                kind = FlowFailureKind.RUNNER_BLOCKED,
                consoleMessage = "Local scripts disabled: cannot start flow-runner ($hint).",
                playerMessage = "Local scripts are unavailable on this host ($hint).",
            )
        }
    }

    private fun expectedBundledSha256(): String? {
        val stream = classLoader.getResourceAsStream(CHECKSUMS_RESOURCE) ?: return null
        val text = stream.use { it.readAllBytes() }.toString(StandardCharsets.UTF_8)
        val map = parseChecksums(text)
        return map["$platformKey/$executableName"]
    }

    private fun openBundledGzipStream(): InputStream? =
        classLoader.getResourceAsStream("$RESOURCE_ROOT/$platformKey/$executableName.gz")

    private fun extractBundled(expectedSha256: String): Path? {
        val targetDir = dataDir
            .resolve("natives")
            .resolve("flow-runner")
            .resolve(expectedSha256.take(12))
            .resolve(platformKey)
        Files.createDirectories(targetDir)
        val targetFile = targetDir.resolve(executableName)

        if (Files.isRegularFile(targetFile) && matchesSha256(targetFile, expectedSha256)) {
            ensureExecutable(targetFile)
            return targetFile.toAbsolutePath().normalize()
        }

        val gzStream = openBundledGzipStream() ?: return null
        val staging = targetDir.resolve("$executableName.tmp.${ProcessHandle.current().pid()}")
        try {
            GZIPInputStream(gzStream).use { input ->
                Files.copy(input, staging, StandardCopyOption.REPLACE_EXISTING)
            }
            if (!matchesSha256(staging, expectedSha256)) {
                Files.deleteIfExists(staging)
                return null
            }
            ensureExecutable(staging)
            Files.move(staging, targetFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            ensureExecutable(targetFile)
            return targetFile.toAbsolutePath().normalize()
        } catch (e: Exception) {
            runCatching { Files.deleteIfExists(staging) }
            // Fallback to non-atomic move on filesystems that don't support ATOMIC_MOVE across mounts
            if (e is java.nio.file.AtomicMoveNotSupportedException) {
                val retryStream = openBundledGzipStream() ?: return null
                GZIPInputStream(retryStream).use { input ->
                    Files.copy(input, targetFile, StandardCopyOption.REPLACE_EXISTING)
                }
                if (!matchesSha256(targetFile, expectedSha256)) {
                    Files.deleteIfExists(targetFile)
                    return null
                }
                ensureExecutable(targetFile)
                return targetFile.toAbsolutePath().normalize()
            }
            throw e
        }
    }

    private fun ensureExecutable(path: Path) {
        runCatching {
            Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rwx------"))
        }.onFailure {
            runCatching { path.toFile().setExecutable(true, true) }
        }
    }

    private fun matchesSha256(path: Path, expectedSha256: String): Boolean =
        runCatching { sha256File(path).equals(expectedSha256, ignoreCase = true) }.getOrDefault(false)
}
