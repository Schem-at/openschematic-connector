package org.openschematic.connector.bukkit.worldedit

import com.sk89q.worldedit.EmptyClipboardException
import com.sk89q.worldedit.WorldEdit
import com.sk89q.worldedit.bukkit.BukkitAdapter
import com.sk89q.worldedit.extent.clipboard.Clipboard
import com.sk89q.worldedit.extent.clipboard.io.BuiltInClipboardFormat
import com.sk89q.worldedit.extent.clipboard.io.ClipboardFormats
import com.sk89q.worldedit.session.ClipboardHolder
import org.bukkit.entity.Player
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.logging.Logger

/**
 * WorldEdit / FAWE implementation loaded only after [BukkitWorldEdit.isAvailable] returns true.
 */
internal object BukkitWorldEditImpl {

    fun hasClipboard(player: Player): Boolean = getClipboard(player) != null

    fun exportClipboard(player: Player, logger: Logger): ByteArray? {
        val clipboard = getClipboard(player) ?: return null
        val out = ByteArrayOutputStream()
        return try {
            BuiltInClipboardFormat.SPONGE_V3_SCHEMATIC.getWriter(out).use { writer ->
                writer.write(clipboard)
            }
            out.toByteArray()
        } catch (t: Throwable) {
            logger.warning("Failed to serialize WorldEdit clipboard for ${player.name}: ${t.message}")
            null
        }
    }

    fun loadIntoClipboard(player: Player, data: ByteArray, logger: Logger): Boolean {
        val clipboard = decodeClipboard(data, logger) ?: return false
        return try {
            val session = WorldEdit.getInstance().sessionManager.get(BukkitAdapter.adapt(player))
            session.clipboard = ClipboardHolder(clipboard)
            true
        } catch (t: Throwable) {
            logger.warning("Failed to set WorldEdit clipboard for ${player.name}: ${t.message}")
            false
        }
    }

    private fun getClipboard(player: Player): Clipboard? = try {
        val session = WorldEdit.getInstance().sessionManager.get(BukkitAdapter.adapt(player))
        session.clipboard.clipboard
    } catch (_: EmptyClipboardException) {
        null
    } catch (_: Throwable) {
        null
    }

    @Suppress("DEPRECATION")
    private fun decodeClipboard(data: ByteArray, logger: Logger): Clipboard? {
        try {
            val detected = ClipboardFormats.findByInputStream { ByteArrayInputStream(data) }
            if (detected != null) {
                detected.getReader(ByteArrayInputStream(data)).use { return it.read() }
            }
        } catch (_: Exception) {
        } catch (_: LinkageError) {
            // WorldEdit 7.4 changed findByInputStream binary signature; explicit formats below stay compatible.
        }

        val formats = listOf(
            BuiltInClipboardFormat.SPONGE_V3_SCHEMATIC,
            BuiltInClipboardFormat.SPONGE_SCHEMATIC,
            BuiltInClipboardFormat.MCEDIT_SCHEMATIC,
        )
        var lastError: Throwable? = null
        for (format in formats) {
            try {
                format.getReader(ByteArrayInputStream(data)).use { return it.read() }
            } catch (t: Throwable) {
                lastError = t
            }
        }
        logger.warning("Could not decode ${data.size}-byte schematic with WorldEdit: ${lastError?.message}")
        return null
    }
}
