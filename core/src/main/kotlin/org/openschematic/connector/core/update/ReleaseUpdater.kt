package org.openschematic.connector.core.update

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.InputStream
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.time.Duration
import java.util.UUID
import java.util.zip.ZipFile

/**
 * Checks for and safely stages verified release updates from the official GitHub Releases of
 * `Schem-at/openschematic-connector`.
 *
 * Security & safety invariants:
 * - HTTPS only (unless an internal unit test explicitly opts into loopback HTTP).
 * - Strict repository URL pinning for both `manifest.json` and release asset downloads; redirects
 *   are validated hop-by-hop against GitHub's official release CDN hosts only.
 * - Strict SemVer precedence (never downgrades, never re-downloads the same version).
 * - Strict loader + Minecraft version matching (never downloads the wrong loader or MC version).
 * - Downloads to a temporary `.part` file, verifies SHA-256 + byte length + ZIP/JAR metadata entry,
 *   and atomically moves into the staging directory. Failures delete `.part` and leave the running
 *   JAR untouched.
 * - Never stages updates automatically when running inside a managed launcher (Modrinth App, Prism,
 *   MultiMC, CurseForge App, etc.).
 */
class ReleaseUpdater(
    private val manifestUrl: String = DEFAULT_MANIFEST_URL,
    private val userAgent: String = "OpenSchematicConnector-Updater/0.1.0",
    private val requestTimeout: Duration = Duration.ofSeconds(20),
    httpClient: HttpClient? = null,
    private val allowInsecureTestUrls: Boolean = false,
) {
    companion object {
        const val REPO_OWNER = "Schem-at"
        const val REPO_NAME = "openschematic-connector"
        const val DEFAULT_MANIFEST_URL =
            "https://github.com/$REPO_OWNER/$REPO_NAME/releases/latest/download/manifest.json"
        const val SUPPORTED_SCHEMA_VERSION = 1

        private const val MAX_MANIFEST_BYTES = 1 * 1024 * 1024  // 1 MiB
        private const val MAX_JAR_BYTES = 128L * 1024 * 1024    // 128 MiB
        private const val MAX_REDIRECTS = 5

        private val ALLOWED_CDN_HOSTS = setOf(
            "github.com",
            "objects.githubusercontent.com",
            "release-assets.githubusercontent.com",
            "github-releases.githubusercontent.com",
        )
        private val SHA256_REGEX = Regex("^[0-9a-f]{64}$")
        private val SAFE_FILENAME_REGEX = Regex("^[A-Za-z0-9._-]+\\.jar$")

        fun isAllowedManifestUrl(uri: URI): Boolean =
            uri.scheme.equals("https", ignoreCase = true) &&
                uri.host.equals("github.com", ignoreCase = true) &&
                uri.rawPath.startsWith("/$REPO_OWNER/$REPO_NAME/releases/")

        fun isAllowedDownloadUrl(uri: URI): Boolean =
            uri.scheme.equals("https", ignoreCase = true) &&
                uri.host.equals("github.com", ignoreCase = true) &&
                uri.rawPath.startsWith("/$REPO_OWNER/$REPO_NAME/releases/download/")

        fun isAllowedRedirectTarget(uri: URI): Boolean =
            uri.scheme.equals("https", ignoreCase = true) &&
                uri.host?.lowercase() in ALLOWED_CDN_HOSTS

        fun parseManifest(jsonText: String): ReleaseManifest {
            val root = JsonParser.parseString(jsonText).asJsonObject
            val schemaVersion = root.int("schema_version")
                ?: throw IllegalArgumentException("Missing schema_version in release manifest")
            val version = root.string("version")
                ?: throw IllegalArgumentException("Missing version in release manifest")
            val tag = root.string("tag") ?: "v$version"
            val releaseUrl = root.string("release_url")
                ?: "https://github.com/$REPO_OWNER/$REPO_NAME/releases/tag/$tag"

            val artifacts = (root.get("artifacts")?.takeIf { it.isJsonArray }?.asJsonArray ?: JsonArray())
                .map { el ->
                    val o = el.asJsonObject
                    ReleaseArtifact(
                        id = o.string("id") ?: "",
                        loader = o.string("loader")?.lowercase() ?: "",
                        compatibleLoaders = o.stringList("compatible_loaders").map { it.lowercase() },
                        side = o.string("side")?.lowercase() ?: "both",
                        minecraftVersions = o.stringList("minecraft_versions"),
                        minecraftMin = o.string("minecraft_min"),
                        minecraftMax = o.string("minecraft_max"),
                        javaMin = o.int("java_min") ?: 21,
                        filename = o.string("filename") ?: "",
                        url = o.string("url") ?: "",
                        sha256 = o.string("sha256")?.lowercase() ?: "",
                        sizeBytes = o.long("size_bytes") ?: -1L,
                    )
                }

            val natives = (root.get("natives")?.takeIf { it.isJsonArray }?.asJsonArray ?: JsonArray())
                .map { el ->
                    val o = el.asJsonObject
                    ReleaseNativeArtifact(
                        id = o.string("id") ?: "",
                        tool = o.string("tool") ?: "",
                        engineTag = o.string("engine_tag") ?: "",
                        platform = o.string("platform") ?: "",
                        filename = o.string("filename") ?: "",
                        url = o.string("url") ?: "",
                        sha256 = o.string("sha256")?.lowercase() ?: "",
                        uncompressedSha256 = o.string("uncompressed_sha256")?.lowercase(),
                        sizeBytes = o.long("size_bytes") ?: -1L,
                    )
                }

            return ReleaseManifest(
                schemaVersion = schemaVersion,
                version = version,
                tag = tag,
                publishedAt = root.string("published_at"),
                releaseUrl = releaseUrl,
                checksumsUrl = root.string("checksums_url"),
                changelogSummary = root.string("changelog_summary"),
                artifacts = artifacts,
                natives = natives,
            )
        }

        private fun JsonObject.string(key: String): String? =
            get(key)?.takeIf { !it.isJsonNull }?.asString

        private fun JsonObject.int(key: String): Int? =
            get(key)?.takeIf { !it.isJsonNull }?.asInt

        private fun JsonObject.long(key: String): Long? =
            get(key)?.takeIf { !it.isJsonNull }?.asLong

        private fun JsonObject.stringList(key: String): List<String> {
            val arr = get(key)?.takeIf { it.isJsonArray }?.asJsonArray ?: return emptyList()
            return arr.mapNotNull { it.takeIf { e -> !e.isJsonNull }?.asString }
        }
    }

    // Redirects are followed manually so every redirect hop is host- and scheme-validated.
    private val client: HttpClient = httpClient ?: HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(10))
        .followRedirects(HttpClient.Redirect.NEVER)
        .build()

    fun checkForUpdate(
        currentVersion: String,
        loader: UpdateLoader,
        minecraftVersion: String,
        mode: UpdateMode,
        managedLauncher: String? = null,
    ): UpdateCheckResult {
        if (mode == UpdateMode.OFF) return UpdateCheckResult.Disabled

        val currentSemVer = SemVer.parse(currentVersion)
            ?: return UpdateCheckResult.Error("Invalid current version '$currentVersion'")

        val manifestUri = runCatching { URI.create(manifestUrl) }.getOrElse {
            return UpdateCheckResult.Error("Invalid manifest URL: ${it.message}")
        }
        if (!allowInsecureTestUrls && !isAllowedManifestUrl(manifestUri)) {
            return UpdateCheckResult.Error("Refused untrusted manifest URL: $manifestUrl")
        }

        val manifestJson = try {
            fetchBytes(manifestUri, MAX_MANIFEST_BYTES.toLong(), isManifest = true).toString(StandardCharsets.UTF_8)
        } catch (e: Exception) {
            return UpdateCheckResult.Error("Could not check for updates: ${e.message ?: e.javaClass.simpleName}")
        }

        val manifest = try {
            parseManifest(manifestJson)
        } catch (e: Exception) {
            return UpdateCheckResult.Error("Invalid release manifest: ${e.message}")
        }

        if (manifest.schemaVersion != SUPPORTED_SCHEMA_VERSION) {
            return UpdateCheckResult.Error("Unsupported manifest schema version: ${manifest.schemaVersion}")
        }

        val latestSemVer = SemVer.parse(manifest.version)
            ?: return UpdateCheckResult.Error("Invalid release version in manifest: '${manifest.version}'")

        if (latestSemVer <= currentSemVer) {
            return UpdateCheckResult.UpToDate(currentVersion = currentSemVer.toString(), latestVersion = latestSemVer.toString())
        }

        val artifact = selectArtifact(manifest.artifacts, loader, minecraftVersion)
            ?: return UpdateCheckResult.NoCompatibleArtifact(
                currentVersion = currentSemVer.toString(),
                latestVersion = latestSemVer.toString(),
                reason = "Release ${latestSemVer} has no compatible ${loader.wire} artifact for Minecraft $minecraftVersion.",
            )

        if (!SHA256_REGEX.matches(artifact.sha256)) {
            return UpdateCheckResult.Error("Release manifest artifact '${artifact.id}' has invalid SHA-256.")
        }
        val downloadUri = runCatching { URI.create(artifact.url) }.getOrNull()
            ?: return UpdateCheckResult.Error("Release manifest artifact '${artifact.id}' has invalid URL.")
        if (!allowInsecureTestUrls && !isAllowedDownloadUrl(downloadUri)) {
            return UpdateCheckResult.Error("Refused untrusted artifact download URL: ${artifact.url}")
        }

        return UpdateCheckResult.UpdateAvailable(
            currentVersion = currentSemVer.toString(),
            latestVersion = latestSemVer.toString(),
            artifact = artifact,
            releaseUrl = manifest.releaseUrl,
            changelogSummary = manifest.changelogSummary,
            managedLauncher = managedLauncher,
        )
    }

    /**
     * Downloads, verifies (HTTPS + repo allowlist + SHA-256 + size + JAR metadata), and atomically
     * stages an available update into [stagingDir].
     *
     * On Paper/Spigot, pass [stagingDir] = `plugins/update`, [targetFilename] = current jar name,
     * [expectedJarEntry] = `"plugin.yml"`, and [autoAppliedOnRestart] = `true` (Paper applies
     * `plugins/update/<jarName>` atomically on restart).
     *
     * On standalone Fabric, pass [stagingDir] = `<modsDir>/.openschematic-update`,
     * [targetFilename] = `available.artifact.filename`, [expectedJarEntry] = `"fabric.mod.json"`,
     * and [autoAppliedOnRestart] = `false` (never mutates the running jar while loaded).
     */
    fun stageUpdate(
        available: UpdateCheckResult.UpdateAvailable,
        stagingDir: Path,
        targetFilename: String = available.artifact.filename,
        expectedJarEntry: String,
        autoAppliedOnRestart: Boolean,
    ): UpdateStageResult {
        if (available.managedLauncher != null) {
            return UpdateStageResult.SkippedManagedLauncher(
                launcherName = available.managedLauncher,
                releaseUrl = available.releaseUrl,
            )
        }

        val currentSemVer = SemVer.parse(available.currentVersion)
            ?: return UpdateStageResult.Failed("Invalid current version '${available.currentVersion}'.")
        val targetSemVer = SemVer.parse(available.latestVersion)
            ?: return UpdateStageResult.Failed("Invalid target version '${available.latestVersion}'.")
        if (targetSemVer <= currentSemVer) {
            return UpdateStageResult.Failed("Refusing downgrade or same-version update ($currentSemVer -> $targetSemVer).")
        }

        val artifact = available.artifact
        if (!SHA256_REGEX.matches(artifact.sha256)) {
            return UpdateStageResult.Failed("Artifact SHA-256 is missing or malformed.")
        }
        val cleanFilename = Path.of(targetFilename).fileName?.toString().orEmpty()
        if (!SAFE_FILENAME_REGEX.matches(cleanFilename)) {
            return UpdateStageResult.Failed("Refusing unsafe target filename '$targetFilename'.")
        }

        val downloadUri = runCatching { URI.create(artifact.url) }.getOrElse {
            return UpdateStageResult.Failed("Invalid artifact URL: ${it.message}")
        }
        if (!allowInsecureTestUrls && !isAllowedDownloadUrl(downloadUri)) {
            return UpdateStageResult.Failed("Refused untrusted download URL: ${artifact.url}")
        }

        Files.createDirectories(stagingDir)
        val partFile = stagingDir.resolve(".osc-update-${UUID.randomUUID()}.part")
        val finalFile = stagingDir.resolve(cleanFilename)

        try {
            val (actualSha256, actualBytes) = downloadToFileWithSha256(downloadUri, partFile, MAX_JAR_BYTES)

            if (artifact.sizeBytes > 0 && actualBytes != artifact.sizeBytes) {
                return UpdateStageResult.Failed(
                    "Downloaded size mismatch (expected ${artifact.sizeBytes} bytes, got $actualBytes bytes).",
                )
            }
            if (!MessageDigest.isEqual(
                    actualSha256.toByteArray(StandardCharsets.US_ASCII),
                    artifact.sha256.toByteArray(StandardCharsets.US_ASCII),
                )
            ) {
                return UpdateStageResult.Failed(
                    "SHA-256 verification failed for ${artifact.filename} (expected ${artifact.sha256}, got $actualSha256).",
                )
            }

            // Confirm the downloaded file is a valid JAR containing the expected loader descriptor.
            val hasDescriptor = try {
                ZipFile(partFile.toFile()).use { zip -> zip.getEntry(expectedJarEntry) != null }
            } catch (_: Exception) {
                false
            }
            if (!hasDescriptor) {
                return UpdateStageResult.Failed(
                    "Downloaded jar is invalid or missing expected descriptor '$expectedJarEntry'.",
                )
            }

            try {
                Files.move(partFile, finalFile, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: Exception) {
                Files.move(partFile, finalFile, StandardCopyOption.REPLACE_EXISTING)
            }

            return UpdateStageResult.Staged(
                version = targetSemVer.toString(),
                stagedPath = finalFile,
                sha256 = actualSha256,
                sizeBytes = actualBytes,
                autoAppliedOnRestart = autoAppliedOnRestart,
            )
        } catch (e: Exception) {
            return UpdateStageResult.Failed("Update download failed: ${e.message ?: e.javaClass.simpleName}")
        } finally {
            runCatching { Files.deleteIfExists(partFile) }
        }
    }

    internal fun selectArtifact(
        artifacts: List<ReleaseArtifact>,
        loader: UpdateLoader,
        minecraftVersion: String,
    ): ReleaseArtifact? {
        val currentMc = MinecraftVersion.parse(minecraftVersion)
        return when (loader) {
            UpdateLoader.FABRIC -> artifacts.firstOrNull { art ->
                art.loader == "fabric" &&
                    art.minecraftVersions.any { it.equals(minecraftVersion.trim(), ignoreCase = true) }
            }
            UpdateLoader.PAPER, UpdateLoader.SPIGOT, UpdateLoader.PURPUR -> artifacts.firstOrNull { art ->
                val loaderMatch = art.loader == loader.wire ||
                    art.loader == "paper" ||
                    loader.wire in art.compatibleLoaders
                if (!loaderMatch) return@firstOrNull false
                if (art.minecraftVersions.any { it.equals(minecraftVersion.trim(), ignoreCase = true) }) {
                    return@firstOrNull true
                }
                if (currentMc == null) return@firstOrNull false
                val minOk = art.minecraftMin?.let(MinecraftVersion::parse)?.let { currentMc >= it } ?: true
                val maxOk = art.minecraftMax?.let(MinecraftVersion::parse)?.let { currentMc <= it } ?: true
                minOk && maxOk
            }
        }
    }

    private fun fetchBytes(initialUri: URI, maxBytes: Long, isManifest: Boolean): ByteArray {
        val response = sendFollowingAllowedRedirects(initialUri, isManifest)
        response.body().use { input ->
            val buf = ByteArray(8192)
            val out = java.io.ByteArrayOutputStream()
            var total = 0L
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                total += n
                if (total > maxBytes) {
                    throw IllegalStateException("Response exceeded $maxBytes byte safety limit")
                }
                out.write(buf, 0, n)
            }
            return out.toByteArray()
        }
    }

    private fun downloadToFileWithSha256(initialUri: URI, dest: Path, maxBytes: Long): Pair<String, Long> {
        val response = sendFollowingAllowedRedirects(initialUri, isManifest = false)
        val digest = MessageDigest.getInstance("SHA-256")
        var total = 0L
        response.body().use { input ->
            Files.newOutputStream(dest).use { output ->
                val buf = ByteArray(16384)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    total += n
                    if (total > maxBytes) {
                        throw IllegalStateException("Download exceeded $maxBytes byte safety limit")
                    }
                    digest.update(buf, 0, n)
                    output.write(buf, 0, n)
                }
            }
        }
        val sha256 = digest.digest().joinToString("") { "%02x".format(it) }
        return sha256 to total
    }

    private fun sendFollowingAllowedRedirects(initialUri: URI, isManifest: Boolean): HttpResponse<InputStream> {
        var currentUri = initialUri
        repeat(MAX_REDIRECTS + 1) { hop ->
            if (!allowInsecureTestUrls) {
                val allowed = if (hop == 0) {
                    if (isManifest) isAllowedManifestUrl(currentUri) else isAllowedDownloadUrl(currentUri)
                } else {
                    isAllowedRedirectTarget(currentUri)
                }
                if (!allowed) {
                    throw SecurityException("Blocked untrusted URL or redirect target: $currentUri")
                }
            }

            val req = HttpRequest.newBuilder(currentUri)
                .GET()
                .timeout(requestTimeout)
                .header("User-Agent", userAgent)
                .header("Accept", if (isManifest) "application/json" else "application/octet-stream")
                .build()

            val resp = client.send(req, HttpResponse.BodyHandlers.ofInputStream())
            val status = resp.statusCode()
            if (status in setOf(301, 302, 303, 307, 308)) {
                runCatching { resp.body().close() }
                val location = resp.headers().firstValue("Location").orElse(null)
                    ?: throw IllegalStateException("Redirect status $status missing Location header")
                currentUri = currentUri.resolve(location)
                return@repeat
            }
            if (status !in 200..299) {
                runCatching { resp.body().close() }
                throw IllegalStateException("HTTP $status from ${currentUri.host}")
            }
            return resp
        }
        throw IllegalStateException("Too many redirects while fetching release asset")
    }
}
