package org.openschematic.connector.fabric.worldedit

import com.sk89q.worldedit.EmptyClipboardException
import com.sk89q.worldedit.WorldEdit
import com.sk89q.worldedit.entity.Player
import com.sk89q.worldedit.extent.clipboard.Clipboard
import com.sk89q.worldedit.extent.clipboard.io.BuiltInClipboardFormat
import com.sk89q.worldedit.extent.clipboard.io.ClipboardFormats
import com.sk89q.worldedit.session.ClipboardHolder
import net.minecraft.server.level.ServerPlayer
import org.slf4j.LoggerFactory
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.lang.reflect.Modifier

/**
 * WorldEdit-referencing implementation loaded only after [FabricWorldEdit.isAvailable] returns true.
 *
 * Adapts `ServerPlayer` via reflection against `com.sk89q.worldedit.fabric.FabricAdapter`, supporting
 * both WorldEdit 7.3 (`adaptPlayer`) and WorldEdit 7.4 (`FabricAdapter.get().fromNativePlayer`).
 */
internal object FabricWorldEditImpl {

    private val LOGGER = LoggerFactory.getLogger("openschematic-worldedit")
    private const val ADAPTER_CLASS = "com.sk89q.worldedit.fabric.FabricAdapter"

    fun exportClipboard(player: ServerPlayer): ByteArray? {
        val clipboard = getClipboard(player) ?: return null
        val out = ByteArrayOutputStream()
        return try {
            BuiltInClipboardFormat.SPONGE_V3_SCHEMATIC.getWriter(out).use { writer ->
                writer.write(clipboard)
            }
            out.toByteArray()
        } catch (t: Throwable) {
            LOGGER.warn("Failed to serialize Fabric WorldEdit clipboard for {}", player.scoreboardName, t)
            null
        }
    }

    fun loadIntoClipboard(player: ServerPlayer, data: ByteArray): Boolean {
        val clipboard = decodeClipboard(data) ?: return false
        val wePlayer = adaptPlayer(player) ?: return false
        return try {
            val session = WorldEdit.getInstance().sessionManager.get(wePlayer)
            session.clipboard = ClipboardHolder(clipboard)
            true
        } catch (t: Throwable) {
            LOGGER.warn("Failed to set Fabric WorldEdit clipboard for {}", player.scoreboardName, t)
            false
        }
    }

    private fun getClipboard(player: ServerPlayer): Clipboard? {
        val wePlayer = adaptPlayer(player) ?: return null
        return try {
            WorldEdit.getInstance().sessionManager.get(wePlayer).clipboard.clipboard
        } catch (_: EmptyClipboardException) {
            null
        } catch (t: Throwable) {
            LOGGER.warn("Could not read Fabric WorldEdit clipboard for {}", player.scoreboardName, t)
            null
        }
    }

    @Suppress("DEPRECATION")
    private fun decodeClipboard(data: ByteArray): Clipboard? {
        try {
            val detected = ClipboardFormats.findByInputStream { ByteArrayInputStream(data) }
            if (detected != null) {
                detected.getReader(ByteArrayInputStream(data)).use { return it.read() }
            }
        } catch (_: Exception) {
        } catch (_: LinkageError) {
            // WorldEdit 7.4 changed findByInputStream signature; explicit readers below still work.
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
        LOGGER.warn("Could not decode {}-byte schematic in WorldEdit", data.size, lastError)
        return null
    }

    internal fun adaptPlayer(player: ServerPlayer): Player? = try {
        val clazz = Class.forName(ADAPTER_CLASS)
        val adapter = resolveAdapter(clazz) ?: run {
            LOGGER.warn("Unsupported WorldEdit FabricAdapter: missing adaptPlayer / fromNativePlayer")
            return null
        }
        adapter(player) as Player
    } catch (t: Throwable) {
        LOGGER.warn("Could not adapt {} to WorldEdit Player", player.scoreboardName, t)
        null
    }

    internal fun resolveAdapter(adapterClass: Class<*>): ((Any) -> Any?)? {
        val methods = adapterClass.methods
        methods.firstOrNull { it.name == "adaptPlayer" && it.parameterCount == 1 && Modifier.isStatic(it.modifiers) }
            ?.let { legacy -> return { player -> legacy.invoke(null, player) } }
        val get = methods.firstOrNull { it.name == "get" && it.parameterCount == 0 && Modifier.isStatic(it.modifiers) }
            ?: return null
        val fromNative = methods.firstOrNull { it.name == "fromNativePlayer" && it.parameterCount == 1 }
            ?: return null
        return { player -> fromNative.invoke(get.invoke(null), player) }
    }
}
