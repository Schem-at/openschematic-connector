package org.openschematic.connector.core.update

import java.nio.file.Files
import java.nio.file.Path

/**
 * Detects whether the current Minecraft instance is managed by a third-party modpack/mod launcher
 * (Modrinth App, Prism Launcher, MultiMC, CurseForge App, ATLauncher, GDLauncher, Technic).
 *
 * When a managed launcher is detected, automatic JAR staging/self-replacement is disabled so the
 * connector never conflicts with the launcher's own mod manifest and update manager.
 */
object LauncherDetector {

    fun detect(
        gameDir: Path? = null,
        env: Map<String, String> = System.getenv(),
    ): String? {
        if (env["INSIDE_MODRINTH_SANDBOX"] != null || env["MODRINTH_APP"] != null) {
            return "Modrinth App"
        }

        if (!env["INST_ID"].isNullOrBlank() && !env["INST_MC_DIR"].isNullOrBlank()) {
            val normalizedPath = env["INST_DIR"].orEmpty().lowercase()
            return if (normalizedPath.contains("prism")) "Prism Launcher" else "Prism / MultiMC"
        }

        if (gameDir == null) return null

        val abs = runCatching { gameDir.toAbsolutePath().normalize() }.getOrElse { gameDir }
        val parent = abs.parent

        // Marker files created by common launchers
        if (parent != null && Files.isRegularFile(parent.resolve("instance.cfg")) && Files.isRegularFile(parent.resolve("mmc-pack.json"))) {
            val lower = abs.toString().lowercase()
            return if (lower.contains("multimc")) "MultiMC" else "Prism Launcher"
        }
        if (Files.isRegularFile(abs.resolve("minecraftinstance.json"))) {
            return "CurseForge App"
        }
        if (Files.isRegularFile(abs.resolve("profile.json")) && abs.toString().lowercase().contains("modrinth")) {
            return "Modrinth App"
        }
        if (Files.isRegularFile(abs.resolve("instance.json")) && abs.toString().lowercase().contains("atlauncher")) {
            return "ATLauncher"
        }

        val pathLower = abs.toString().replace('\\', '/').lowercase()
        return when {
            pathLower.contains("com.modrinth.theseus") || pathLower.contains("/modrinthapp/") -> "Modrinth App"
            pathLower.contains("/prismlauncher/") -> "Prism Launcher"
            pathLower.contains("/multimc/") -> "MultiMC"
            pathLower.contains("/curseforge/minecraft/instances/") -> "CurseForge App"
            pathLower.contains("/atlauncher/instances/") -> "ATLauncher"
            pathLower.contains("/gdlauncher") -> "GDLauncher"
            pathLower.contains("/.technic/modpacks/") -> "Technic Launcher"
            else -> null
        }
    }
}
