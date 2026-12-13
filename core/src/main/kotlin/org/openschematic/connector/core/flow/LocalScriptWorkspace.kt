package org.openschematic.connector.core.flow

import com.google.gson.GsonBuilder
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path

enum class ScriptOrigin {
    /** Authored directly by the player in the local scripts folder: trusted implicitly, never nagged on save. */
    LOCAL,

    /** Arrived by download/pull from openschematic.org: keeps consent step in [FlowTrustStore] until reviewed. */
    REMOTE_DOWNLOAD,
}

data class ScriptSyncMetadata(
    val relativePath: String,
    val origin: ScriptOrigin = ScriptOrigin.LOCAL,
    val remoteFlowId: String? = null,
    val remoteRevision: Int? = null,
    val remoteSha256: String? = null,
    val authorName: String? = null,
)

data class LocalScriptEntry(
    val path: Path,
    val relativePath: String,
    val displayName: String,
    val isTypeScript: Boolean,
    val lastModifiedMs: Long,
    val sync: ScriptSyncMetadata,
) {
    /**
     * Downloaded site files keep consent gating until explicitly reviewed and trusted in [FlowTrustStore].
     * Local player-authored files never nag on save.
     */
    fun requiresConsent(trustStore: FlowTrustStore, currentDocSha256: String): Boolean {
        if (sync.origin == ScriptOrigin.LOCAL) return false
        val key = sync.remoteFlowId ?: "local-download:$relativePath"
        return !trustStore.isTrusted(key, currentDocSha256)
    }

    fun consentFlowKey(): String = sync.remoteFlowId ?: "local-download:$relativePath"
}

/**
 * Manages the player/server local scripts workspace (`<rootDir>/`):
 * - Discovers `.flow.json` and `.flow.ts` scripts
 * - Provisions generated `.openschematic/openschematic-flow.d.ts`, `REFERENCE.md`, and `tsconfig.json`
 *   directly from `flow-runner` (`flow-api-spec`), never hand-written twice
 * - Tracks sync/origin metadata in `.openschematic/sync-state.json` so pulled/downloaded scripts
 *   preserve consent checks while locally authored scripts reload seamlessly
 */
class LocalScriptWorkspace(val rootDir: Path) {
    companion object {
        private const val META_DIR = ".openschematic"
        private const val SYNC_STATE_FILE = "sync-state.json"
        private const val DTS_FILE = "openschematic-flow.d.ts"
        private const val REFERENCE_FILE = "REFERENCE.md"
        private const val VERSION_STAMP_FILE = "spec-version.txt"

        val STARTER_TYPESCRIPT = """
            // @flow name: Lantern Pillar
            // @flow description: Stepped stone pillar topped with a lantern. Edit and save to reload live.

            const height = input.slider('height', { min: 4, max: 24, step: 1, default: 10 });
            const radius = input.slider('radius', { min: 2, max: 5, step: 1, default: 3 });
            const block = input.block('material', 'minecraft:stone_bricks');

            const b = Build.create('Lantern Pillar');

            // Stepped plinth
            b.box(-radius, 0, -radius, radius, 0, radius, 'minecraft:polished_andesite');
            b.box(-(radius - 1), 1, -(radius - 1), radius - 1, 1, radius - 1, 'minecraft:chiseled_stone_bricks');

            // Column shaft & capital
            b.box(-1, 2, -1, 1, height + 1, 1, block);
            b.box(-2, height + 2, -2, 2, height + 2, 2, 'minecraft:polished_andesite');
            b.set(0, height + 3, 0, 'minecraft:chiseled_stone_bricks');
            b.set(0, height + 4, 0, 'minecraft:lantern');

            return { schematic: b };
        """.trimIndent() + "\n"

        val STARTER_MULTI_NODE_FLOW = """
            {
              "id": "watchtower-flow",
              "name": "Watchtower Flow",
              "version": "1.0.0",
              "format": 3,
              "metadata": {
                "description": "Multi-node stone watchtower: inputs drive a tower shaft node and a lantern crown node."
              },
              "nodes": [
                {
                  "id": "height",
                  "type": "input",
                  "position": { "x": 40, "y": 40 },
                  "data": {
                    "field": {
                      "name": "height",
                      "label": "Height",
                      "type": { "kind": "number", "min": 4, "max": 24, "step": 1, "integer": true, "default": 10 },
                      "required": false
                    }
                  }
                },
                {
                  "id": "radius",
                  "type": "input",
                  "position": { "x": 40, "y": 190 },
                  "data": {
                    "field": {
                      "name": "radius",
                      "label": "Radius",
                      "type": { "kind": "number", "min": 2, "max": 5, "step": 1, "integer": true, "default": 3 },
                      "required": false
                    }
                  }
                },
                {
                  "id": "material",
                  "type": "input",
                  "position": { "x": 40, "y": 340 },
                  "data": {
                    "field": {
                      "name": "material",
                      "label": "Wall Block",
                      "type": { "kind": "block", "default": "minecraft:stone_bricks" },
                      "required": false
                    }
                  }
                },
                {
                  "id": "tower_body",
                  "type": "code",
                  "position": { "x": 360, "y": 110 },
                  "data": {
                    "label": "Tower Shaft",
                    "code": "const b = Build.create('Watchtower');\nconst h = Math.max(4, Math.round(inputs.height ?? 10));\nconst r = Math.max(2, Math.round(inputs.radius ?? 3));\nconst wall = inputs.material || 'minecraft:stone_bricks';\n\nb.box(-r, 0, -r, r, 0, r, 'minecraft:polished_andesite');\nb.box(-(r - 1), 1, -(r - 1), r - 1, h, r - 1, wall);\nif (r >= 2) {\n  b.box(-(r - 2), 1, -(r - 2), r - 2, h - 1, r - 2, 'minecraft:air');\n}\nreturn { build: b, topY: h };",
                    "contract": {
                      "inputs": {
                        "height": { "type": "number", "default": 10 },
                        "radius": { "type": "number", "default": 3 },
                        "material": { "type": "block", "default": "minecraft:stone_bricks" }
                      },
                      "outputs": {
                        "build": { "type": "schematic" },
                        "topY": { "type": "number" }
                      }
                    }
                  }
                },
                {
                  "id": "lantern_crown",
                  "type": "code",
                  "position": { "x": 700, "y": 140 },
                  "data": {
                    "label": "Lantern Crown",
                    "code": "const b = Build.create('Watchtower');\nb.paste(inputs.build, 0, 0, 0);\nconst y = Math.round(inputs.topY ?? 10);\nb.box(-2, y + 1, -2, 2, y + 1, 2, 'minecraft:polished_andesite');\nb.set(0, y + 2, 0, 'minecraft:chiseled_stone_bricks');\nb.set(0, y + 3, 0, 'minecraft:lantern');\nreturn { schematic: b };",
                    "contract": {
                      "inputs": {
                        "build": { "type": "schematic" },
                        "topY": { "type": "number", "default": 10 }
                      },
                      "outputs": {
                        "schematic": { "type": "schematic" }
                      }
                    }
                  }
                },
                {
                  "id": "out",
                  "type": "output",
                  "position": { "x": 1040, "y": 160 },
                  "data": {
                    "label": "Watchtower",
                    "dataType": "schematic"
                  }
                }
              ],
              "edges": [
                { "id": "e1", "source": "height", "sourceHandle": "output", "target": "tower_body", "targetHandle": "height" },
                { "id": "e2", "source": "radius", "sourceHandle": "output", "target": "tower_body", "targetHandle": "radius" },
                { "id": "e3", "source": "material", "sourceHandle": "output", "target": "tower_body", "targetHandle": "material" },
                { "id": "e4", "source": "tower_body", "sourceHandle": "build", "target": "lantern_crown", "targetHandle": "build" },
                { "id": "e5", "source": "tower_body", "sourceHandle": "topY", "target": "lantern_crown", "targetHandle": "topY" },
                { "id": "e6", "source": "lantern_crown", "sourceHandle": "schematic", "target": "out", "targetHandle": "schematic" }
              ],
              "interface": {
                "inputs": [
                  { "field": "height" },
                  { "field": "radius" },
                  { "field": "material" }
                ],
                "outputs": [
                  { "field": "out" }
                ]
              }
            }
        """.trimIndent() + "\n"

        val DEFAULT_TSCONFIG = """
            {
              "compilerOptions": {
                "target": "ES2022",
                "lib": ["ES2022"],
                "noEmit": true,
                "allowJs": true,
                "checkJs": false,
                "strict": false,
                "skipLibCheck": true
              },
              "include": [
                ".openschematic/openschematic-flow.d.ts",
                "**/*.flow.ts"
              ]
            }
        """.trimIndent() + "\n"
    }

    private val gson = GsonBuilder().setPrettyPrinting().create()
    private val metaDir: Path = rootDir.resolve(META_DIR)
    private val syncStateFile: Path = metaDir.resolve(SYNC_STATE_FILE)
    private val syncMap = LinkedHashMap<String, ScriptSyncMetadata>()

    init {
        loadSyncState()
    }

    /**
     * Ensures the workspace folder exists and regenerates `.openschematic/openschematic-flow.d.ts`,
     * `.openschematic/REFERENCE.md`, and `tsconfig.json` from [runner] when missing or version-changed.
     */
    fun ensureInitialized(runner: FlowRunnerProcess? = null, specVersion: String = "v0.4.0") {
        Files.createDirectories(rootDir)
        Files.createDirectories(metaDir)

        val tsconfig = rootDir.resolve("tsconfig.json")
        if (!Files.exists(tsconfig)) {
            Files.writeString(tsconfig, DEFAULT_TSCONFIG, StandardCharsets.UTF_8)
        }

        val stampFile = metaDir.resolve(VERSION_STAMP_FILE)
        val currentStamp = runCatching { Files.readString(stampFile, StandardCharsets.UTF_8).trim() }.getOrNull()
        val dtsFile = metaDir.resolve(DTS_FILE)
        val refFile = metaDir.resolve(REFERENCE_FILE)

        if (runner != null && (currentStamp != specVersion || !Files.exists(dtsFile) || !Files.exists(refFile))) {
            val dts = runner.emitDts()
            val ref = runner.emitReference()
            if (!dts.isNullOrBlank()) {
                Files.writeString(dtsFile, dts, StandardCharsets.UTF_8)
            }
            if (!ref.isNullOrBlank()) {
                Files.writeString(refFile, ref, StandardCharsets.UTF_8)
            }
            if (!dts.isNullOrBlank() || !ref.isNullOrBlank()) {
                Files.writeString(stampFile, specVersion, StandardCharsets.UTF_8)
            }
        }
    }

    fun dtsPath(): Path = metaDir.resolve(DTS_FILE)
    fun referencePath(): Path = metaDir.resolve(REFERENCE_FILE)

    /**
     * Lists all `.flow.json` and `.flow.ts` scripts inside [rootDir] (excluding `.openschematic/`).
     */
    @Synchronized
    fun listScripts(): List<LocalScriptEntry> {
        if (!Files.isDirectory(rootDir)) return emptyList()
        val entries = ArrayList<LocalScriptEntry>()
        Files.walk(rootDir, 3).use { stream ->
            stream
                .filter { Files.isRegularFile(it) }
                .filter { path ->
                    val rel = rootDir.relativize(path)
                    !rel.any { part -> part.toString().startsWith(".") } && FlowDocumentFormat.isScriptFile(path)
                }
                .forEach { path ->
                    val rel = normalizeRel(rootDir.relativize(path).toString())
                    val sync = syncMap[rel] ?: ScriptSyncMetadata(rel, ScriptOrigin.LOCAL)
                    val mod = runCatching { Files.getLastModifiedTime(path).toMillis() }.getOrDefault(0L)
                    entries += LocalScriptEntry(
                        path = path.toAbsolutePath().normalize(),
                        relativePath = rel,
                        displayName = FlowDocumentFormat.defaultDisplayName(path),
                        isTypeScript = FlowDocumentFormat.isTypeScriptFile(path),
                        lastModifiedMs = mod,
                        sync = sync,
                    )
                }
        }
        return entries.sortedWith(compareBy<LocalScriptEntry> { it.relativePath.startsWith("examples/") }.thenBy { it.displayName.lowercase() })
    }

    /**
     * Creates a new player-authored starter script (`.flow.ts` or `.flow.json`) in [rootDir].
     */
    @Synchronized
    fun createStarterScript(
        baseName: String = "my-script",
        asTypeScript: Boolean = true,
        runner: FlowRunnerProcess? = null,
    ): LocalScriptEntry {
        Files.createDirectories(rootDir)
        val safeBase = sanitizeSlug(baseName).ifEmpty { "my-script" }
        val ext = if (asTypeScript) FlowDocumentFormat.EXT_TS else FlowDocumentFormat.EXT_JSON
        var candidate = rootDir.resolve("$safeBase$ext")
        var n = 2
        while (Files.exists(candidate)) {
            candidate = rootDir.resolve("$safeBase-$n$ext")
            n++
        }
        val content = if (asTypeScript) {
            STARTER_TYPESCRIPT
        } else {
            FlowDocumentFormat.prettyPrintJson(
                FlowDocumentFormat.wrapTypeScript(STARTER_TYPESCRIPT, FlowDocumentFormat.defaultDisplayName(candidate), runner),
            )
        }
        Files.writeString(candidate, content, StandardCharsets.UTF_8)
        val rel = normalizeRel(rootDir.relativize(candidate).toString())
        val meta = ScriptSyncMetadata(rel, ScriptOrigin.LOCAL)
        syncMap[rel] = meta
        saveSyncState()
        return LocalScriptEntry(
            path = candidate.toAbsolutePath().normalize(),
            relativePath = rel,
            displayName = FlowDocumentFormat.defaultDisplayName(candidate),
            isTypeScript = asTypeScript,
            lastModifiedMs = Files.getLastModifiedTime(candidate).toMillis(),
            sync = meta,
        )
    }

    /**
     * Creates a new player-authored multi-node Format 3 flow (`.flow.json`) in [rootDir].
     */
    @Synchronized
    fun createStarterFlow(baseName: String = "watchtower-flow"): LocalScriptEntry {
        Files.createDirectories(rootDir)
        val safeBase = sanitizeSlug(baseName).ifEmpty { "watchtower-flow" }
        var candidate = rootDir.resolve("$safeBase${FlowDocumentFormat.EXT_JSON}")
        var n = 2
        while (Files.exists(candidate)) {
            candidate = rootDir.resolve("$safeBase-$n${FlowDocumentFormat.EXT_JSON}")
            n++
        }
        Files.writeString(candidate, STARTER_MULTI_NODE_FLOW, StandardCharsets.UTF_8)
        val rel = normalizeRel(rootDir.relativize(candidate).toString())
        val meta = ScriptSyncMetadata(rel, ScriptOrigin.LOCAL)
        syncMap[rel] = meta
        saveSyncState()
        return LocalScriptEntry(
            path = candidate.toAbsolutePath().normalize(),
            relativePath = rel,
            displayName = FlowDocumentFormat.defaultDisplayName(candidate),
            isTypeScript = false,
            lastModifiedMs = Files.getLastModifiedTime(candidate).toMillis(),
            sync = meta,
        )
    }

    /**
     * Saves a script downloaded/pulled from openschematic.org into [rootDir].
     *
     * Marks [ScriptOrigin.REMOTE_DOWNLOAD] in sync metadata so it KEEPS the consent gate in
     * [FlowTrustStore] until the player explicitly reviews and approves it.
     */
    @Synchronized
    fun saveDownloadedFlow(
        flowId: String,
        name: String,
        documentJson: String,
        revision: Int?,
        documentSha256: String,
        authorName: String?,
        preferTypeScript: Boolean = false,
    ): LocalScriptEntry {
        Files.createDirectories(rootDir)
        val slug = sanitizeSlug(name).ifEmpty { flowId }
        val singleTs = if (preferTypeScript) FlowDocumentFormat.extractSingleScriptSource(documentJson) else null
        val targetPath = if (singleTs != null) {
            rootDir.resolve("$slug${FlowDocumentFormat.EXT_TS}")
        } else {
            rootDir.resolve("$slug${FlowDocumentFormat.EXT_JSON}")
        }
        val content = singleTs ?: FlowDocumentFormat.prettyPrintJson(documentJson)
        Files.writeString(targetPath, content, StandardCharsets.UTF_8)

        val rel = normalizeRel(rootDir.relativize(targetPath).toString())
        val meta = ScriptSyncMetadata(
            relativePath = rel,
            origin = ScriptOrigin.REMOTE_DOWNLOAD,
            remoteFlowId = flowId,
            remoteRevision = revision,
            remoteSha256 = documentSha256,
            authorName = authorName,
        )
        syncMap[rel] = meta
        saveSyncState()
        return LocalScriptEntry(
            path = targetPath.toAbsolutePath().normalize(),
            relativePath = rel,
            displayName = name.ifBlank { FlowDocumentFormat.defaultDisplayName(targetPath) },
            isTypeScript = singleTs != null,
            lastModifiedMs = Files.getLastModifiedTime(targetPath).toMillis(),
            sync = meta,
        )
    }

    /**
     * Records that a local script has been published to or synced with openschematic.org.
     */
    @Synchronized
    fun recordPublished(
        relativePath: String,
        flowId: String,
        revision: Int,
        documentSha256: String,
        authorName: String? = null,
    ) {
        val rel = normalizeRel(relativePath)
        val existing = syncMap[rel]
        syncMap[rel] = ScriptSyncMetadata(
            relativePath = rel,
            origin = existing?.origin ?: ScriptOrigin.LOCAL,
            remoteFlowId = flowId,
            remoteRevision = revision,
            remoteSha256 = documentSha256,
            authorName = authorName ?: existing?.authorName,
        )
        saveSyncState()
    }

    @Synchronized
    fun syncMetadataFor(relativePath: String): ScriptSyncMetadata =
        syncMap[normalizeRel(relativePath)] ?: ScriptSyncMetadata(normalizeRel(relativePath), ScriptOrigin.LOCAL)

    private fun loadSyncState() {
        syncMap.clear()
        if (!Files.isRegularFile(syncStateFile)) return
        runCatching {
            val root = JsonParser.parseString(Files.readString(syncStateFile, StandardCharsets.UTF_8)).asJsonObject
            val entries = root.getAsJsonObject("scripts") ?: return
            for ((k, v) in entries.entrySet()) {
                if (!v.isJsonObject) continue
                val o = v.asJsonObject
                val origin = when (o.get("origin")?.asString?.lowercase()) {
                    "remote_download" -> ScriptOrigin.REMOTE_DOWNLOAD
                    else -> ScriptOrigin.LOCAL
                }
                val rel = normalizeRel(k)
                syncMap[rel] = ScriptSyncMetadata(
                    relativePath = rel,
                    origin = origin,
                    remoteFlowId = o.get("remoteFlowId")?.takeIf { !it.isJsonNull }?.asString,
                    remoteRevision = o.get("remoteRevision")?.takeIf { !it.isJsonNull }?.asInt,
                    remoteSha256 = o.get("remoteSha256")?.takeIf { !it.isJsonNull }?.asString,
                    authorName = o.get("authorName")?.takeIf { !it.isJsonNull }?.asString,
                )
            }
        }
    }

    private fun saveSyncState() {
        Files.createDirectories(metaDir)
        val scripts = JsonObject()
        for ((rel, meta) in syncMap) {
            scripts.add(
                rel,
                JsonObject().apply {
                    addProperty("origin", meta.origin.name.lowercase())
                    meta.remoteFlowId?.let { addProperty("remoteFlowId", it) }
                    meta.remoteRevision?.let { addProperty("remoteRevision", it) }
                    meta.remoteSha256?.let { addProperty("remoteSha256", it) }
                    meta.authorName?.let { addProperty("authorName", it) }
                },
            )
        }
        val root = JsonObject().apply { add("scripts", scripts) }
        Files.writeString(syncStateFile, gson.toJson(root), StandardCharsets.UTF_8)
    }

    private fun normalizeRel(rel: String): String = rel.replace('\\', '/').trimStart('/')

    private fun sanitizeSlug(raw: String): String =
        raw.lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-').take(48)
}
