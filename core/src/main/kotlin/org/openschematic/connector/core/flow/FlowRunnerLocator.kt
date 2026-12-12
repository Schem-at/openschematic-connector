package org.openschematic.connector.core.flow

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths

/**
 * Locates a local `flow-runner` executable without performing any network downloads.
 */
object FlowRunnerLocator {
    const val SYSTEM_PROPERTY = "openschematic.flowRunner"
    const val ENV_VAR = "OPENSCHEMATIC_FLOW_RUNNER"

    fun currentPlatformKey(): String {
        val osName = System.getProperty("os.name", "").lowercase()
        val osArch = System.getProperty("os.arch", "").lowercase()
        val os = when {
            osName.contains("mac") || osName.contains("darwin") -> "macos"
            osName.contains("win") -> "windows"
            osName.contains("nux") || osName.contains("nix") -> "linux"
            else -> osName.replace(Regex("[^a-z0-9]+"), "")
        }
        val arch = when (osArch) {
            "aarch64", "arm64" -> "aarch64"
            "x86_64", "amd64" -> "x86_64"
            else -> osArch.replace(Regex("[^a-z0-9]+"), "")
        }
        return "$os-$arch"
    }

    fun executableName(): String {
        val osName = System.getProperty("os.name", "").lowercase()
        return if (osName.contains("win")) "flow-runner.exe" else "flow-runner"
    }

    /**
     * Resolves an explicit override (`explicitPath`, `-Dopenschematic.flowRunner`, or `OPENSCHEMATIC_FLOW_RUNNER`).
     */
    fun locateOverride(explicitPath: Path? = null): Path? {
        val candidates = ArrayList<Path>()
        if (explicitPath != null) candidates.add(explicitPath)

        System.getProperty(SYSTEM_PROPERTY)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?.let { candidates.add(Paths.get(it)) }

        System.getenv(ENV_VAR)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?.let { candidates.add(Paths.get(it)) }

        return candidates.firstOrNull { isUsableExecutable(it) }?.toAbsolutePath()?.normalize()
    }

    /**
     * Resolves a runnable `flow-runner` binary from local locations in priority order:
     * 1. [explicitPath]
     * 2. `-Dopenschematic.flowRunner=...`
     * 3. `OPENSCHEMATIC_FLOW_RUNNER` env var
     * 4. `<configDir>/natives/flow-runner/<os>-<arch>/flow-runner[.exe]`
     * 5. `PATH` lookup
     */
    fun locate(configDir: Path? = null, explicitPath: Path? = null): Path? {
        locateOverride(explicitPath)?.let { return it }

        val candidates = ArrayList<Path>()
        val binName = executableName()
        if (configDir != null) {
            candidates.add(
                configDir
                    .resolve("natives")
                    .resolve("flow-runner")
                    .resolve(currentPlatformKey())
                    .resolve(binName),
            )
        }

        val pathEnv = System.getenv("PATH").orEmpty()
        if (pathEnv.isNotEmpty()) {
            for (dir in pathEnv.split(java.io.File.pathSeparatorChar)) {
                if (dir.isNotBlank()) {
                    runCatching { candidates.add(Paths.get(dir, binName)) }
                }
            }
        }

        return candidates.firstOrNull { isUsableExecutable(it) }?.toAbsolutePath()?.normalize()
    }

    fun isUsableExecutable(path: Path): Boolean =
        Files.isRegularFile(path) && Files.isExecutable(path)
}
