package org.openschematic.connector.core.update

import java.nio.file.Path

enum class UpdateMode(val wire: String, val label: String) {
    OFF("off", "Off"),
    NOTIFY("notify", "Notify Only"),
    AUTO("auto", "Auto-Stage Updates");

    companion object {
        fun fromWire(raw: String?): UpdateMode = when (raw?.trim()?.lowercase()) {
            "off", "disabled", "false", "none" -> OFF
            "auto", "stage", "download" -> AUTO
            else -> NOTIFY
        }
    }
}

enum class UpdateLoader(val wire: String) {
    FABRIC("fabric"),
    PAPER("paper"),
    SPIGOT("spigot"),
    PURPUR("purpur"),
}

/**
 * Semantic Version (SemVer 2.0.0) parser and comparator.
 * Strips an optional leading `v` and ignores build metadata (`+...`) during precedence comparison.
 */
data class SemVer(
    val major: Int,
    val minor: Int,
    val patch: Int,
    val preRelease: String? = null,
) : Comparable<SemVer> {

    override fun compareTo(other: SemVer): Int {
        if (major != other.major) return major.compareTo(other.major)
        if (minor != other.minor) return minor.compareTo(other.minor)
        if (patch != other.patch) return patch.compareTo(other.patch)
        if (preRelease == other.preRelease) return 0
        if (preRelease == null) return 1 // release > pre-release
        if (other.preRelease == null) return -1
        val aParts = preRelease.split('.')
        val bParts = other.preRelease.split('.')
        for (i in 0 until maxOf(aParts.size, bParts.size)) {
            if (i >= aParts.size) return -1
            if (i >= bParts.size) return 1
            val a = aParts[i]
            val b = bParts[i]
            val aNum = a.toLongOrNull()
            val bNum = b.toLongOrNull()
            val cmp = when {
                aNum != null && bNum != null -> aNum.compareTo(bNum)
                aNum != null -> -1 // numeric identifiers have lower precedence than non-numeric
                bNum != null -> 1
                else -> a.compareTo(b)
            }
            if (cmp != 0) return cmp
        }
        return 0
    }

    override fun toString(): String = buildString {
        append(major).append('.').append(minor).append('.').append(patch)
        if (!preRelease.isNullOrEmpty()) append('-').append(preRelease)
    }

    companion object {
        private val REGEX = Regex("""^v?(\d+)\.(\d+)\.(\d+)(?:-([0-9A-Za-z.-]+))?(?:\+[0-9A-Za-z.-]+)?$""")

        fun parse(raw: String): SemVer? {
            val match = REGEX.matchEntire(raw.trim()) ?: return null
            return SemVer(
                major = match.groupValues[1].toIntOrNull() ?: return null,
                minor = match.groupValues[2].toIntOrNull() ?: return null,
                patch = match.groupValues[3].toIntOrNull() ?: return null,
                preRelease = match.groupValues[4].takeIf { it.isNotEmpty() },
            )
        }
    }
}

/**
 * Comparable numeric Minecraft version (handles both `1.21.8`..`1.21.11` and `26.1`..`26.3`).
 */
data class MinecraftVersion(val parts: List<Int>, val raw: String) : Comparable<MinecraftVersion> {
    override fun compareTo(other: MinecraftVersion): Int {
        for (i in 0 until maxOf(parts.size, other.parts.size)) {
            val a = parts.getOrElse(i) { 0 }
            val b = other.parts.getOrElse(i) { 0 }
            if (a != b) return a.compareTo(b)
        }
        return 0
    }

    companion object {
        private val LEADING_VERSION = Regex("""^(\d+(?:\.\d+){1,2})""")

        fun parse(raw: String): MinecraftVersion? {
            val cleaned = raw.trim()
            val match = LEADING_VERSION.find(cleaned) ?: return null
            val parts = match.groupValues[1].split('.').mapNotNull { it.toIntOrNull() }
            if (parts.size < 2) return null
            return MinecraftVersion(parts, match.groupValues[1])
        }
    }
}

data class ReleaseManifest(
    val schemaVersion: Int,
    val version: String,
    val tag: String,
    val publishedAt: String?,
    val releaseUrl: String,
    val checksumsUrl: String?,
    val changelogSummary: String?,
    val artifacts: List<ReleaseArtifact>,
    val natives: List<ReleaseNativeArtifact>,
)

data class ReleaseArtifact(
    val id: String,
    val loader: String,
    val compatibleLoaders: List<String>,
    val side: String,
    val minecraftVersions: List<String>,
    val minecraftMin: String?,
    val minecraftMax: String?,
    val javaMin: Int,
    val filename: String,
    val url: String,
    val sha256: String,
    val sizeBytes: Long,
)

data class ReleaseNativeArtifact(
    val id: String,
    val tool: String,
    val engineTag: String,
    val platform: String,
    val filename: String,
    val url: String,
    val sha256: String,
    val uncompressedSha256: String?,
    val sizeBytes: Long,
)

sealed interface UpdateCheckResult {
    data object Disabled : UpdateCheckResult

    data class UpToDate(
        val currentVersion: String,
        val latestVersion: String,
    ) : UpdateCheckResult

    data class UpdateAvailable(
        val currentVersion: String,
        val latestVersion: String,
        val artifact: ReleaseArtifact,
        val releaseUrl: String,
        val changelogSummary: String?,
        val managedLauncher: String?,
    ) : UpdateCheckResult

    data class NoCompatibleArtifact(
        val currentVersion: String,
        val latestVersion: String,
        val reason: String,
    ) : UpdateCheckResult

    data class Error(val message: String) : UpdateCheckResult
}

sealed interface UpdateStageResult {
    data class Staged(
        val version: String,
        val stagedPath: Path,
        val sha256: String,
        val sizeBytes: Long,
        val autoAppliedOnRestart: Boolean,
    ) : UpdateStageResult

    data class SkippedManagedLauncher(
        val launcherName: String,
        val releaseUrl: String,
    ) : UpdateStageResult

    data class Failed(val message: String) : UpdateStageResult
}
