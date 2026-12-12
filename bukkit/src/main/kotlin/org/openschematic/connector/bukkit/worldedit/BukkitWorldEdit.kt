package org.openschematic.connector.bukkit.worldedit

import org.bukkit.Bukkit
import org.bukkit.entity.Player
import java.util.logging.Logger

/**
 * Classloader-safe facade for optional WorldEdit / FAWE integration on Paper and Spigot.
 *
 * Keeps zero `com.sk89q.worldedit.*` references in this class so calling [isAvailable]
 * never triggers `NoClassDefFoundError` when WorldEdit is not installed.
 */
object BukkitWorldEdit {

    fun isAvailable(): Boolean {
        val pm = Bukkit.getPluginManager()
        return pm.isPluginEnabled("WorldEdit") || pm.isPluginEnabled("FastAsyncWorldEdit")
    }

    fun hasClipboard(player: Player): Boolean =
        isAvailable() && BukkitWorldEditImpl.hasClipboard(player)

    fun exportClipboard(player: Player, logger: Logger): ByteArray? =
        if (isAvailable()) BukkitWorldEditImpl.exportClipboard(player, logger) else null

    fun loadIntoClipboard(player: Player, data: ByteArray, logger: Logger): Boolean =
        if (isAvailable()) BukkitWorldEditImpl.loadIntoClipboard(player, data, logger) else false
}
