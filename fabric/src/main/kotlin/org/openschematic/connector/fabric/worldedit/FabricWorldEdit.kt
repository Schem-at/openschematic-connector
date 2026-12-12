package org.openschematic.connector.fabric.worldedit

import net.fabricmc.loader.api.FabricLoader
import net.minecraft.server.level.ServerPlayer

/**
 * Classloader-safe facade for optional WorldEdit clipboard integration on Fabric.
 *
 * Keeps zero `com.sk89q.worldedit.*` references in this class so calling [isAvailable]
 * never triggers `NoClassDefFoundError` when WorldEdit is not installed.
 */
object FabricWorldEdit {

    fun isAvailable(): Boolean = FabricLoader.getInstance().isModLoaded("worldedit")

    fun exportClipboard(player: ServerPlayer): ByteArray? =
        if (isAvailable()) FabricWorldEditImpl.exportClipboard(player) else null

    fun loadIntoClipboard(player: ServerPlayer, data: ByteArray): Boolean =
        if (isAvailable()) FabricWorldEditImpl.loadIntoClipboard(player, data) else false
}
