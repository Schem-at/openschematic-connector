package org.openschematic.connector.fabric.client.integration

import net.fabricmc.loader.api.FabricLoader
import org.slf4j.LoggerFactory
import java.nio.file.Path

enum class ExportSourceKind(val label: String) {
    LITEMATICA_PLACEMENT("Litematica Placement"),
    LITEMATICA_SELECTION("Litematica Selection"),
    WORLDEDIT_CLIPBOARD("WorldEdit Clipboard"),
    LOCAL_FILE("Local File"),
}

data class ExportSource(
    val id: String,
    val label: String,
    val kind: ExportSourceKind,
    val suggestedName: String,
    val fileExtension: String,
)

interface LitematicaBridge {
    val isAvailable: Boolean
    fun schematicsDirectory(): Path?
    fun saveAndLoad(
        bytes: ByteArray,
        fileName: String,
        placementName: String,
        autoPlace: Boolean,
        onResult: (Boolean, String) -> Unit,
    )

    /**
     * Updates a live script preview placement in place, preserving the player's chosen origin,
     * rotation, and mirror when re-running the same [scriptKey]. Never writes world blocks.
     */
    fun updateScriptPlacement(
        scriptKey: String,
        bytes: ByteArray,
        fileName: String,
        placementName: String,
        onResult: (Boolean, String) -> Unit,
    )

    fun listExportSources(): List<ExportSource>
    fun exportToBytes(source: ExportSource, onResult: (ByteArray?, String?) -> Unit)
}

object LitematicaBridgeLoader {
    private val LOGGER = LoggerFactory.getLogger("openschematic-litematica")

    fun tryCreate(): LitematicaBridge? {
        if (!FabricLoader.getInstance().isModLoaded("litematica")) {
            return null
        }
        return try {
            val clazz = Class.forName("org.openschematic.connector.fabric.client.integration.LitematicaBridgeImpl")
            clazz.getDeclaredConstructor().newInstance() as LitematicaBridge
        } catch (t: Throwable) {
            LOGGER.warn("Litematica is installed but bridge initialization failed: {}", t.message)
            null
        }
    }
}
