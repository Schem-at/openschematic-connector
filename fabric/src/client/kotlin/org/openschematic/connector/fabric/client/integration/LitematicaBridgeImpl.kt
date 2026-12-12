package org.openschematic.connector.fabric.client.integration

import fi.dy.masa.litematica.data.DataManager
import fi.dy.masa.litematica.data.SchematicHolder
import fi.dy.masa.litematica.schematic.LitematicaSchematic
import fi.dy.masa.litematica.schematic.placement.SchematicPlacement
import fi.dy.masa.litematica.scheduler.TaskScheduler
import fi.dy.masa.litematica.scheduler.tasks.TaskSaveSchematic
import fi.dy.masa.litematica.selection.AreaSelection
import fi.dy.masa.litematica.selection.SelectionManager
import fi.dy.masa.litematica.selection.SelectionMode
import fi.dy.masa.malilib.interfaces.ICompletionListener
import net.minecraft.client.Minecraft
import net.minecraft.core.BlockPos
import net.minecraft.world.level.levelgen.Heightmap
import net.minecraft.world.phys.BlockHitResult
import net.minecraft.world.phys.HitResult
import org.openschematic.connector.core.routing.SchematicRef
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.WeakHashMap
import java.util.concurrent.CompletableFuture
import java.util.stream.Collectors
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.sin

/**
 * Direct Litematica integration across MC 1.21.8 – 26.3.
 * Only classloaded by [LitematicaBridgeLoader] when Litematica is present.
 */
class LitematicaBridgeImpl : LitematicaBridge {

    companion object {
        private val LOGGER = LoggerFactory.getLogger("openschematic-litematica")
        private const val SUBFOLDER = "openschematic"
        private const val EXT = ".litematic"
        private const val PLACEMENT_PREFIX = "lm:placement:"
        private const val SELECTION_CURRENT = "lm:selection:current"
        private const val SELECTION_FILE_PREFIX = "lm:selection:file:"
    }

    init {
        // Smoke-test Litematica API eagerly so mismatches fall back cleanly at startup.
        DataManager.getSchematicsBaseDirectory()
        DataManager.getSchematicPlacementManager()
        DataManager.getSelectionManager()
    }

    override val isAvailable: Boolean = true

    private val placementIds = WeakHashMap<SchematicPlacement, String>()
    private val scriptPlacements = HashMap<String, SchematicPlacement>()
    private fun placementId(placement: SchematicPlacement): String =
        placementIds.getOrPut(placement) { "$PLACEMENT_PREFIX${UUID.randomUUID()}" }

    override fun schematicsDirectory(): Path? = try {
        val dir = DataManager.getSchematicsBaseDirectory().resolve(SUBFOLDER)
        Files.createDirectories(dir)
        dir
    } catch (t: Throwable) {
        LOGGER.warn("Could not resolve Litematica schematics directory: {}", t.message)
        null
    }

    override fun saveAndLoad(
        bytes: ByteArray,
        fileName: String,
        placementName: String,
        autoPlace: Boolean,
        onResult: (Boolean, String) -> Unit,
    ) {
        val mc = Minecraft.getInstance()
        val safeBase = SchematicRef.sanitizeFileName(fileName.removeSuffix(EXT).removeSuffix(".schem"))
        val targetFileName = "$safeBase$EXT"

        CompletableFuture.supplyAsync {
            val dir = schematicsDirectory() ?: error("Litematica schematics folder is unavailable")
            val target = dir.resolve(targetFileName).toAbsolutePath()
            Files.write(target, bytes)
            target
        }.whenComplete { path, err ->
            if (err != null) {
                mc.execute { onResult(false, "Could not save schematic: ${err.cause?.message ?: err.message}") }
                return@whenComplete
            }
            mc.execute {
                if (!autoPlace) {
                    onResult(true, "Saved to Litematica: $SUBFOLDER/$targetFileName")
                    return@execute
                }
                val player = mc.player
                if (player == null) {
                    onResult(true, "Saved to $SUBFOLDER/$targetFileName (join a world to place).")
                    return@execute
                }
                try {
                    val holder = SchematicHolder.getInstance()
                    holder.allSchematics
                        .filter { it.file?.toAbsolutePath() == path }
                        .forEach { holder.removeSchematic(it) }

                    val schematic = holder.getOrLoad(path)
                    if (schematic == null) {
                        onResult(false, "Saved to $SUBFOLDER/$targetFileName, but Litematica could not parse it.")
                        return@execute
                    }
                    val placement = SchematicPlacement.createFor(schematic, player.blockPosition(), placementName, true, true)
                    val manager = DataManager.getSchematicPlacementManager()
                    manager.addSchematicPlacement(placement, true)
                    manager.setSelectedSchematicPlacement(placement)
                    onResult(true, "Loaded & placed \"$placementName\" in Litematica.")
                } catch (t: Throwable) {
                    LOGGER.warn("Litematica auto-place failed: {}", t.message, t)
                    onResult(false, "Saved to $SUBFOLDER/$targetFileName, but auto-placement failed: ${t.message}")
                }
            }
        }
    }

    override fun updateScriptPlacement(
        scriptKey: String,
        bytes: ByteArray,
        fileName: String,
        placementName: String,
        onResult: (Boolean, String) -> Unit,
    ) {
        val mc = Minecraft.getInstance()
        val safeBase = SchematicRef.sanitizeFileName(fileName.removeSuffix(EXT).removeSuffix(".schem"))
        val targetFileName = "script-$safeBase$EXT"

        CompletableFuture.supplyAsync {
            val dir = schematicsDirectory() ?: error("Litematica schematics folder is unavailable")
            val target = dir.resolve(targetFileName).toAbsolutePath()
            Files.write(target, bytes)
            target
        }.whenComplete { path, err ->
            if (err != null) {
                mc.execute { onResult(false, "Could not save script schematic: ${err.cause?.message ?: err.message}") }
                return@whenComplete
            }
            mc.execute {
                val player = mc.player
                if (player == null) {
                    onResult(true, "Saved script preview to $SUBFOLDER/$targetFileName (join a world to place).")
                    return@execute
                }
                try {
                    val manager = DataManager.getSchematicPlacementManager()
                    val holder = SchematicHolder.getInstance()
                    val previous = scriptPlacements[scriptKey]?.takeIf { prev ->
                        manager.allSchematicsPlacements.any { it === prev }
                    }
                    val prevOrigin = previous?.origin
                    val rotation = previous?.rotation
                    val mirror = previous?.mirror

                    if (previous != null) {
                        runCatching { manager.removeSchematicPlacement(previous) }
                    }
                    holder.allSchematics
                        .filter { it.file?.toAbsolutePath() == path }
                        .forEach { holder.removeSchematic(it) }

                    val schematic = holder.getOrLoad(path)
                    if (schematic == null) {
                        onResult(false, "Saved to $SUBFOLDER/$targetFileName, but Litematica could not parse it.")
                        return@execute
                    }
                    val origin = prevOrigin ?: computeFirstPlacementOrigin(mc, schematic)
                    val placement = SchematicPlacement.createFor(schematic, origin, placementName, true, true)
                    if (rotation != null) {
                        runCatching { placement.setRotation(rotation, null) }
                    }
                    if (mirror != null) {
                        runCatching { placement.setMirror(mirror, null) }
                    }
                    manager.addSchematicPlacement(placement, true)
                    manager.setSelectedSchematicPlacement(placement)
                    scriptPlacements[scriptKey] = placement
                    val verb = if (previous != null) "Updated" else "Placed"
                    onResult(true, "$verb \"$placementName\" in Litematica.")
                } catch (t: Throwable) {
                    LOGGER.warn("Litematica live script update failed: {}", t.message, t)
                    onResult(false, "Saved to $SUBFOLDER/$targetFileName, but placement update failed: ${t.message}")
                }
            }
        }
    }

    private fun computeFirstPlacementOrigin(mc: Minecraft, schematic: LitematicaSchematic): BlockPos {
        val player = mc.player ?: return BlockPos.ZERO
        val level = mc.level

        // Compute true enclosing bounds relative to placement origin (handles centered negative-coord scripts).
        var minX = Int.MAX_VALUE
        var minY = Int.MAX_VALUE
        var minZ = Int.MAX_VALUE
        var maxX = Int.MIN_VALUE
        var maxY = Int.MIN_VALUE
        var maxZ = Int.MIN_VALUE
        runCatching {
            for (box in schematic.areas.values) {
                val p1 = box.pos1 ?: continue
                val p2 = box.pos2 ?: continue
                minX = minOf(minX, p1.x, p2.x)
                minY = minOf(minY, p1.y, p2.y)
                minZ = minOf(minZ, p1.z, p2.z)
                maxX = maxOf(maxX, p1.x, p2.x)
                maxY = maxOf(maxY, p1.y, p2.y)
                maxZ = maxOf(maxZ, p1.z, p2.z)
            }
        }
        val midX: Int
        val midZ: Int
        val baseOffsetY: Int
        val sizeX: Int
        val sizeY: Int
        val sizeZ: Int
        if (minX <= maxX) {
            midX = (minX + maxX) / 2
            midZ = (minZ + maxZ) / 2
            baseOffsetY = minY
            sizeX = max(1, maxX - minX + 1)
            sizeY = max(1, maxY - minY + 1)
            sizeZ = max(1, maxZ - minZ + 1)
        } else {
            val size = runCatching { schematic.totalSize }.getOrNull()
            sizeX = max(1, abs(size?.x ?: 1))
            sizeY = max(1, abs(size?.y ?: 1))
            sizeZ = max(1, abs(size?.z ?: 1))
            midX = sizeX / 2
            midZ = sizeZ / 2
            baseOffsetY = 0
        }

        val radius = max(sizeX, sizeZ) / 2.0
        val standoff = (radius + max(14.0, sizeY * 0.85)).coerceIn(16.0, 36.0)

        // Prefer the ground block the player is looking at when it leaves comfortable room for the build.
        val hit = runCatching { player.pick(44.0, 0f, false) }.getOrNull()
        if (hit is BlockHitResult && hit.type == HitResult.Type.BLOCK) {
            val hitPos = hit.blockPos
            val horizDist = hypot(hitPos.x + 0.5 - player.x, hitPos.z + 0.5 - player.z)
            if (horizDist >= max(radius + 11.0, standoff * 0.85)) {
                return BlockPos(hitPos.x - midX, hitPos.y + 1 - baseOffsetY, hitPos.z - midZ)
            }
        }

        // Otherwise place centered straight ahead along the player's facing direction on the local ground.
        val yawRad = Math.toRadians(player.yRot.toDouble())
        val forwardX = -sin(yawRad)
        val forwardZ = cos(yawRad)
        val centerX = floor(player.x + forwardX * standoff).toInt()
        val centerZ = floor(player.z + forwardZ * standoff).toInt()
        val groundY = if (level != null) {
            val surface = level.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, centerX, centerZ)
            if (abs(surface - player.blockY) <= 12) surface else player.blockY
        } else {
            player.blockY
        }
        return BlockPos(centerX - midX, groundY - baseOffsetY, centerZ - midZ)
    }

    override fun listExportSources(): List<ExportSource> {
        val sources = mutableListOf<ExportSource>()
        runCatching {
            DataManager.getSchematicPlacementManager().allSchematicsPlacements.forEach { placement ->
                sources += ExportSource(
                    id = placementId(placement),
                    label = placement.name,
                    kind = ExportSourceKind.LITEMATICA_PLACEMENT,
                    suggestedName = placement.name,
                    fileExtension = ".litematic",
                )
            }
        }.onFailure { LOGGER.warn("Could not list Litematica placements: {}", it.message) }

        runCatching {
            currentAreaSelection()?.takeIf { it.allSubRegionBoxes.isNotEmpty() }?.let { selection ->
                sources += ExportSource(
                    id = SELECTION_CURRENT,
                    label = "${selection.name} (active selection)",
                    kind = ExportSourceKind.LITEMATICA_SELECTION,
                    suggestedName = selection.name,
                    fileExtension = ".litematic",
                )
            }
            sources += listSavedSelections()
        }.onFailure { LOGGER.warn("Could not list Litematica area selections: {}", it.message) }

        return sources
    }

    override fun exportToBytes(source: ExportSource, onResult: (ByteArray?, String?) -> Unit) {
        val mc = Minecraft.getInstance()
        mc.execute {
            when (source.kind) {
                ExportSourceKind.LITEMATICA_PLACEMENT -> exportPlacement(source, onResult)
                ExportSourceKind.LITEMATICA_SELECTION -> exportAreaSelection(source, onResult)
                else -> onResult(null, "Unsupported Litematica source: ${source.kind}")
            }
        }
    }

    private fun currentAreaSelection(): AreaSelection? {
        val manager = DataManager.getSelectionManager()
        return if (manager.selectionMode == SelectionMode.SIMPLE) manager.simpleSelection else manager.currentSelection
    }

    private fun listSavedSelections(): List<ExportSource> {
        val base = DataManager.getAreaSelectionsBaseDirectory()
        if (!Files.isDirectory(base)) return emptyList()
        val files = Files.walk(base, 4).use { stream ->
            stream.filter { Files.isRegularFile(it) && it.fileName.toString().endsWith(".json") }
                .collect(Collectors.toList())
        }
        return files.mapNotNull { path ->
            val selection = runCatching { SelectionManager.tryLoadSelectionFromFile(path) }.getOrNull()
                ?: return@mapNotNull null
            val rel = runCatching { base.relativize(path).toString() }.getOrDefault(path.fileName.toString())
            ExportSource(
                id = "$SELECTION_FILE_PREFIX${path.toAbsolutePath()}",
                label = "${selection.name} ($rel)",
                kind = ExportSourceKind.LITEMATICA_SELECTION,
                suggestedName = selection.name,
                fileExtension = ".litematic",
            )
        }
    }

    private fun exportPlacement(source: ExportSource, onResult: (ByteArray?, String?) -> Unit) {
        try {
            val placement = DataManager.getSchematicPlacementManager().allSchematicsPlacements
                .firstOrNull { placementIds[it] == source.id }
            if (placement == null) {
                onResult(null, "Placement \"${source.label}\" is no longer loaded.")
                return
            }
            val tempDir = Files.createTempDirectory("osc-lm-export")
            val fileName = SchematicRef.sanitizeFileName(placement.name) + EXT
            val ok = placement.schematic.writeToFile(tempDir, fileName, true)
            val file = tempDir.resolve(fileName)
            if (!ok || !Files.isRegularFile(file)) {
                onResult(null, "Litematica failed to write placement \"${source.label}\".")
                return
            }
            readAndDeleteAsync(file, tempDir, onResult)
        } catch (t: Throwable) {
            onResult(null, "Placement export failed: ${t.message}")
        }
    }

    private fun exportAreaSelection(source: ExportSource, onResult: (ByteArray?, String?) -> Unit) {
        try {
            val mc = Minecraft.getInstance()
            if (mc.level == null) {
                onResult(null, "Join a world before exporting an area selection.")
                return
            }
            val area = when {
                source.id == SELECTION_CURRENT -> currentAreaSelection()
                source.id.startsWith(SELECTION_FILE_PREFIX) ->
                    SelectionManager.tryLoadSelectionFromFile(Path.of(source.id.removePrefix(SELECTION_FILE_PREFIX)))
                else -> null
            }
            if (area == null || area.allSubRegionBoxes.isEmpty()) {
                onResult(null, "Area selection \"${source.label}\" has no regions.")
                return
            }
            val author = mc.player?.name?.string ?: "OpenSchematic"
            val schematic = LitematicaSchematic.createEmptySchematic(area, author)
                ?: return onResult(null, "Area selection \"${source.label}\" has no valid regions.")
            val tempDir = Files.createTempDirectory("osc-lm-export")
            val fileName = SchematicRef.sanitizeFileName(area.name) + EXT
            val saveInfo = LitematicaSchematic.SchematicSaveInfo(false, false)
            val task = TaskSaveSchematic(tempDir, fileName, schematic, area.copy(), saveInfo, true)
            task.setCompletionListener(object : ICompletionListener {
                override fun onTaskCompleted() {
                    Minecraft.getInstance().execute {
                        val file = tempDir.resolve(fileName)
                        if (Files.isRegularFile(file)) {
                            readAndDeleteAsync(file, tempDir, onResult)
                        } else {
                            onResult(null, "Litematica did not produce a file for \"${source.label}\".")
                        }
                    }
                }

                override fun onTaskAborted() {
                    Minecraft.getInstance().execute {
                        onResult(null, "Litematica aborted exporting \"${source.label}\".")
                    }
                }
            })
            TaskScheduler.getServerInstanceIfExistsOrClient().scheduleTask(task, 10)
        } catch (t: Throwable) {
            onResult(null, "Selection export failed: ${t.message}")
        }
    }

    private fun readAndDeleteAsync(file: Path, tempDir: Path, onResult: (ByteArray?, String?) -> Unit) {
        val mc = Minecraft.getInstance()
        CompletableFuture.supplyAsync {
            val bytes = Files.readAllBytes(file)
            runCatching {
                Files.deleteIfExists(file)
                Files.deleteIfExists(tempDir)
            }
            bytes
        }.whenComplete { bytes, err ->
            mc.execute {
                if (err != null) onResult(null, "Could not read exported schematic: ${err.cause?.message ?: err.message}")
                else onResult(bytes, null)
            }
        }
    }
}
