package org.openschematic.connector.fabric.client.integration

import net.fabricmc.loader.api.FabricLoader
import org.openschematic.connector.core.routing.SchematicRef
import java.nio.file.Files
import java.nio.file.Path
import java.util.stream.Collectors

/**
 * Always-available local schematic file storage under `<gameDir>/schematics/openschematic/`.
 */
class LocalFileStore(
    private val extraRoots: () -> List<Path> = { emptyList() },
) {
    companion object {
        val SUPPORTED_EXTENSIONS = listOf(".litematic", ".schem", ".schematic", ".mcstructure", ".snbt")
    }

    val downloadsDir: Path
        get() = FabricLoader.getInstance().gameDir.resolve("schematics").resolve("openschematic")

    fun saveFile(fileName: String, bytes: ByteArray): Path {
        Files.createDirectories(downloadsDir)
        val ext = SUPPORTED_EXTENSIONS.firstOrNull { fileName.lowercase().endsWith(it) } ?: ".schem"
        val base = SchematicRef.sanitizeFileName(fileName.removeSuffix(ext))
        val target = downloadsDir.resolve("$base$ext")
        Files.write(target, bytes)
        return target
    }

    fun listExportSources(limit: Int = 50): List<ExportSource> {
        val roots = buildList {
            add(downloadsDir)
            add(FabricLoader.getInstance().gameDir.resolve("schematics"))
            addAll(extraRoots())
        }.distinct().filter { Files.isDirectory(it) }

        val seen = HashSet<Path>()
        val results = mutableListOf<ExportSource>()
        for (root in roots) {
            runCatching {
                Files.walk(root, 3).use { stream ->
                    stream.filter { Files.isRegularFile(it) }
                        .filter { p ->
                            val lower = p.fileName.toString().lowercase()
                            SUPPORTED_EXTENSIONS.any { lower.endsWith(it) }
                        }
                        .collect(Collectors.toList())
                }
            }.getOrDefault(emptyList()).forEach { path ->
                val abs = path.toAbsolutePath().normalize()
                if (seen.add(abs)) {
                    val fileName = abs.fileName.toString()
                    val ext = SUPPORTED_EXTENSIONS.firstOrNull { fileName.lowercase().endsWith(it) } ?: ".schem"
                    results += ExportSource(
                        id = "file:$abs",
                        label = fileName,
                        kind = ExportSourceKind.LOCAL_FILE,
                        suggestedName = fileName.removeSuffix(ext),
                        fileExtension = ext,
                    )
                }
            }
            if (results.size >= limit) break
        }
        return results.sortedBy { it.label.lowercase() }.take(limit)
    }

    fun readExportSource(source: ExportSource): ByteArray {
        val path = Path.of(source.id.removePrefix("file:"))
        return Files.readAllBytes(path)
    }
}
