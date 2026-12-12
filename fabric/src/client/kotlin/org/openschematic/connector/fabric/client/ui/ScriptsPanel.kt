package org.openschematic.connector.fabric.client.ui

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonPrimitive
import dev.harrison.panellibgpui.api.LogLine
import dev.harrison.panellibgpui.api.PanelLibGpuiApi
import dev.harrison.panellibgpui.api.Ui
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.openschematic.connector.core.api.ApiResult
import org.openschematic.connector.core.api.FlowDocumentResource
import org.openschematic.connector.core.api.FlowFetchResult
import org.openschematic.connector.core.api.FlowQuery
import org.openschematic.connector.core.api.FlowSummary
import org.openschematic.connector.core.flow.BundledFlowRunner
import org.openschematic.connector.core.flow.FlowDocumentFormat
import org.openschematic.connector.core.flow.FlowFailureKind
import org.openschematic.connector.core.flow.FlowInputField
import org.openschematic.connector.core.flow.FlowInspectResult
import org.openschematic.connector.core.flow.FlowRunLimits
import org.openschematic.connector.core.flow.FlowRunRequest
import org.openschematic.connector.core.flow.FlowRunResult
import org.openschematic.connector.core.flow.FlowSchematicFormat
import org.openschematic.connector.core.flow.FlowTrustStore
import org.openschematic.connector.core.flow.LocalScriptEntry
import org.openschematic.connector.core.flow.ScriptFileWatcher
import org.openschematic.connector.core.flow.ScriptOrigin
import org.openschematic.connector.core.routing.TargetDestination
import org.openschematic.connector.core.ui.OpenSchematicPalette
import org.openschematic.connector.fabric.client.OpenSchematicClientMod
import org.openschematic.connector.fabric.client.compat.ClientCompat
import org.openschematic.connector.fabric.client.ipc.ClientIpc
import org.openschematic.connector.fabric.client.preview.PreviewCamera
import org.openschematic.connector.fabric.client.services.ConnectorClientServices
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.text.NumberFormat
import java.util.Locale

internal class ScriptsUiState {
    var sourceTab: Int = 0 // 0 = Local, 1 = My Scripts, 2 = Community
    var searchQuery: String = ""

    // Lists
    var localScripts: List<LocalScriptEntry> = emptyList()
    var remoteFlows: List<FlowSummary> = emptyList()
    var listLoading: Boolean = false
    var listError: String? = null

    // Selected script state
    var selectedLocal: LocalScriptEntry? = null
    var selectedRemote: FlowDocumentResource? = null
    var currentDocumentJson: String? = null
    var currentDocumentSha256: String? = null
    var currentRawSource: String? = null
    var inspect: FlowInspectResult? = null
    var inputValues: MutableMap<String, JsonElement> = LinkedHashMap()

    // Live file watching & run status
    var liveReloadEnabled: Boolean = true
    var autoRunOnInputChange: Boolean = true
    var outputDestIndex: Int = 0 // 0 = Auto, 1 = Litematica, 2 = WorldEdit, 3 = Save file
    var running: Boolean = false
    var statusBanner: Pair<Boolean, String>? = null
    var lastError: String? = null
    var lastErrorLine: Int? = null
    var lastErrorCol: Int? = null
    var lastRunSucceeded: Boolean = false
    var lastStatsLine: String? = null
    var lastLogs: List<String> = emptyList()
    var remoteSyncBusy: Boolean = false

    // Unified in-game Flow workspace state (shared across flow.graph, flow.code, flow.inputs, flow.problems)
    var editorDocId: String? = null
    var editorTitle: String = ""
    var editorIsFlowJson: Boolean = false
    var editorContent: String = ""
    var editorRevision: Int = 0
    var editorDirty: Boolean = false
    var externalChangeConflict: Boolean = false
    var activeCodeNodeId: String? = null
    var activeCodeNodeTitle: String? = null
    var liveNodeCount: Int = 0
    var liveEdgeCount: Int = 0
    var liveInputCount: Int = 0
    var liveProblemCount: Int = 0
    var pendingSaveSeq: Int = 0
    var pendingRunSeq: Int = 0
    var saveAckSeq: Int = 0
    var saveAckError: String? = null
    var lastErrorNodeId: String? = null
    var onSummaryChanged: (() -> Unit)? = null

    @Volatile private var lastSelfSavedPath: Path? = null
    @Volatile private var lastSelfSavedHash: String? = null
    @Volatile private var lastSelfSavedAtMs: Long = 0L

    private var debounceJob: Job? = null
    private var watcher: ScriptFileWatcher? = null
    private var initialized = false

    fun canEditActiveInGame(): Boolean = selectedLocal != null

    fun isActiveMultiNodeFlow(): Boolean {
        if (!editorIsFlowJson) return false
        val doc = currentDocumentJson ?: return false
        return FlowDocumentFormat.isMultiNodeFlow(doc)
    }

    fun hasUnsavedEdits(): Boolean = editorDirty && editorDocId != null

    fun clearDirtyState() {
        editorDirty = false
        externalChangeConflict = false
        onSummaryChanged?.invoke()
    }

    fun requestWorkspaceSave() {
        if (editorDocId != null) {
            pendingSaveSeq++
        }
    }

    fun requestWorkspaceRun(svc: ConnectorClientServices) {
        if (editorDocId != null && OpenSchematicPanels.hasFlowEditor()) {
            pendingRunSeq++
        } else {
            runCurrent(svc, allowRemoteFallback = false)
        }
    }

    fun ensureInitialized(svc: ConnectorClientServices) {
        if (initialized) return
        initialized = true
        refreshLocal(svc)
        startWatcher(svc)
    }

    fun startWatcher(svc: ConnectorClientServices) {
        if (watcher != null) return
        runCatching {
            val w = ScriptFileWatcher(
                rootDir = svc.scriptWorkspace.rootDir,
                onScriptChanged = { changedPath ->
                    handleExternalFileChange(changedPath, svc)
                },
                onDirectoryChanged = {
                    svc.runOnClient { refreshLocal(svc) }
                },
            )
            w.start()
            watcher = w
        }
    }

    private fun handleExternalFileChange(changedPath: Path, svc: ConnectorClientServices) {
        svc.ioScope.launch {
            val diskRaw = runCatching { Files.readString(changedPath, StandardCharsets.UTF_8) }.getOrNull() ?: return@launch
            val diskHash = FlowTrustStore.sha256Hex(diskRaw)
            val isSelfSave = changedPath == lastSelfSavedPath &&
                diskHash == lastSelfSavedHash &&
                (System.currentTimeMillis() - lastSelfSavedAtMs) < 3_500L
            if (isSelfSave) return@launch

            svc.runOnClient {
                val active = selectedLocal ?: return@runOnClient
                if (active.path != changedPath) return@runOnClient
                if (editorDirty) {
                    externalChangeConflict = true
                    statusBanner = false to "File changed outside Minecraft — reload from disk or keep your unsaved edits."
                } else {
                    reloadSelectedLocal(
                        svc = svc,
                        triggerRun = liveReloadEnabled,
                        bumpEditorRevision = true,
                        reloadedNotice = "Reloaded external edits to ${active.relativePath}.",
                    )
                }
            }
        }
    }

    fun shutdown() {
        debounceJob?.cancel()
        runCatching { watcher?.close() }
        watcher = null
    }

    fun refreshLocal(svc: ConnectorClientServices) {
        svc.ioScope.launch {
            runCatching {
                svc.scriptWorkspace.ensureInitialized(runner = svc.flowExecutor.processOrNull())
            }
            val list = runCatching { svc.scriptWorkspace.listScripts() }.getOrDefault(emptyList())
            svc.runOnClient {
                localScripts = list
                if (selectedLocal == null && selectedRemote == null && list.isNotEmpty()) {
                    selectLocal(list.first(), svc, autoRun = false)
                }
            }
        }
    }

    fun refreshRemote(svc: ConnectorClientServices) {
        val mine = sourceTab == 1
        if (mine && !svc.isSignedIn) {
            remoteFlows = emptyList()
            listError = null
            return
        }
        listLoading = true
        listError = null
        val q = searchQuery.trim().ifEmpty { null }
        svc.ioScope.launch {
            val res = svc.api.listFlows(FlowQuery(q = q, mine = mine, sort = if (mine) "updated" else "newest"))
            svc.runOnClient {
                listLoading = false
                when (res) {
                    is ApiResult.Success -> remoteFlows = res.value.items
                    is ApiResult.Failure -> listError = res.error.message
                }
            }
        }
    }

    fun selectLocal(entry: LocalScriptEntry, svc: ConnectorClientServices, autoRun: Boolean = false) {
        selectedLocal = entry
        selectedRemote = null
        lastError = null
        lastErrorLine = null
        lastErrorCol = null
        lastErrorNodeId = null
        lastRunSucceeded = false
        statusBanner = null
        editorDirty = false
        externalChangeConflict = false
        activeCodeNodeId = null
        activeCodeNodeTitle = null
        watcher?.watchActiveFile(entry.path)
        reloadSelectedLocal(svc, triggerRun = autoRun, bumpEditorRevision = true)
    }

    fun reloadSelectedLocal(
        svc: ConnectorClientServices,
        triggerRun: Boolean,
        bumpEditorRevision: Boolean = true,
        reloadedNotice: String? = null,
    ) {
        val entry = selectedLocal ?: return
        svc.ioScope.launch {
            val result = runCatching {
                val proc = svc.flowExecutor.processOrNull()
                val raw = Files.readString(entry.path, StandardCharsets.UTF_8)
                val docJson = FlowDocumentFormat.loadAsFormat3Json(entry.path, proc)
                val sha = FlowTrustStore.sha256Hex(docJson)
                val inspected = FlowDocumentFormat.inspectDocument(docJson, proc)
                val displaySrc = if (entry.isTypeScript) {
                    raw
                } else {
                    FlowDocumentFormat.extractSingleScriptSource(docJson)
                        ?: inspected.codeNodes.firstOrNull()?.code
                        ?: raw
                }
                val contentForHost = if (entry.isTypeScript) raw else docJson
                Triple(docJson, sha, Triple(inspected, displaySrc, contentForHost))
            }
            svc.runOnClient {
                if (selectedLocal?.path != entry.path) return@runOnClient
                result.fold(
                    onSuccess = { (docJson, sha, triple) ->
                        val (inspected, displaySrc, contentForHost) = triple
                        currentDocumentJson = docJson
                        currentDocumentSha256 = sha
                        currentRawSource = displaySrc
                        inspect = inspected
                        syncInputDefaults(inspected.inputs)
                        editorDocId = entry.relativePath
                        editorTitle = entry.displayName
                        editorIsFlowJson = !entry.isTypeScript
                        editorContent = contentForHost
                        liveInputCount = inspected.inputs.size.takeIf { it > 0 }
                            ?: FlowDocumentFormat.countInputNodes(docJson)
                        liveProblemCount = 0
                        activeCodeNodeId = inspected.codeNodes.firstOrNull()?.id
                        activeCodeNodeTitle = inspected.codeNodes.firstOrNull()?.label
                        if (bumpEditorRevision) {
                            editorRevision++
                            editorDirty = false
                            externalChangeConflict = false
                        }
                        onSummaryChanged?.invoke()
                        if (reloadedNotice != null) {
                            statusBanner = true to reloadedNotice
                        }
                        if (triggerRun && !needsConsent(svc)) {
                            runCurrent(svc, allowRemoteFallback = false)
                        }
                    },
                    onFailure = { e ->
                        lastError = "Could not read ${entry.relativePath}: ${e.message}"
                    },
                )
            }
        }
    }

    fun reloadActiveFromDisk(svc: ConnectorClientServices) {
        editorDirty = false
        externalChangeConflict = false
        reloadSelectedLocal(
            svc = svc,
            triggerRun = liveReloadEnabled,
            bumpEditorRevision = true,
            reloadedNotice = selectedLocal?.let { "Reloaded ${it.relativePath} from disk." },
        )
    }

    fun keepUnsavedEdits() {
        externalChangeConflict = false
        statusBanner = true to "Kept your unsaved edits. Press Ctrl+S / Cmd+S to save them to disk."
    }

    fun onWorkspaceChanged(map: Map<*, *>?) {
        if (map == null) return
        val evId = map["id"] as? String
        if (evId != null && editorDocId != null && evId != editorDocId) return
        (map["dirty"] as? Boolean)?.let { editorDirty = it }
        (map["nodeCount"] as? Number)?.let { liveNodeCount = it.toInt() }
        (map["edgeCount"] as? Number)?.let { liveEdgeCount = it.toInt() }
        (map["inputCount"] as? Number)?.let { liveInputCount = it.toInt() }
        (map["problemCount"] as? Number)?.let { liveProblemCount = it.toInt() }
        (map["activeNodeId"] as? String)?.takeIf { it.isNotBlank() }?.let { activeCodeNodeId = it }
        (map["activeNodeTitle"] as? String)?.takeIf { it.isNotBlank() }?.let { activeCodeNodeTitle = it }
        onSummaryChanged?.invoke()
    }

    fun onEditorChanged(id: String?, dirty: Boolean) {
        if (id != null && editorDocId != null && id != editorDocId) return
        editorDirty = dirty
        onSummaryChanged?.invoke()
    }

    fun onEditorSave(id: String?, content: String, isFlowJson: Boolean?, svc: ConnectorClientServices) {
        val entry = selectedLocal ?: return
        if (id != null && id != entry.relativePath) return
        editorDirty = false
        externalChangeConflict = false
        editorContent = content
        if (!entry.isTypeScript) {
            currentDocumentJson = content
        } else {
            currentRawSource = content
        }
        onSummaryChanged?.invoke()
        svc.ioScope.launch {
            val saved = runCatching {
                val proc = svc.flowExecutor.processOrNull()
                val fileText = if (entry.isTypeScript && isFlowJson != true) {
                    content
                } else {
                    FlowDocumentFormat.prettyPrintJson(content)
                }
                lastSelfSavedPath = entry.path
                lastSelfSavedHash = FlowTrustStore.sha256Hex(fileText)
                lastSelfSavedAtMs = System.currentTimeMillis()
                Files.writeString(entry.path, fileText, StandardCharsets.UTF_8)
                val docJson = FlowDocumentFormat.loadAsFormat3Json(entry.path, proc)
                val sha = FlowTrustStore.sha256Hex(docJson)
                val inspected = FlowDocumentFormat.inspectDocument(docJson, proc)
                Triple(docJson, sha, inspected)
            }
            svc.runOnClient {
                if (selectedLocal?.path != entry.path) return@runOnClient
                saved.fold(
                    onSuccess = { (docJson, sha, inspected) ->
                        currentDocumentJson = docJson
                        currentDocumentSha256 = sha
                        inspect = inspected
                        syncInputDefaults(inspected.inputs)
                        liveInputCount = inspected.inputs.size.takeIf { it > 0 }
                            ?: FlowDocumentFormat.countInputNodes(docJson)
                        saveAckError = null
                        saveAckSeq++
                        onSummaryChanged?.invoke()
                        statusBanner = true to "Saved ${entry.relativePath}."
                        if (liveReloadEnabled && !needsConsent(svc)) {
                            runCurrent(svc, allowRemoteFallback = false)
                        }
                    },
                    onFailure = { e ->
                        editorDirty = true
                        saveAckError = e.message ?: "Save failed"
                        saveAckSeq++
                        onSummaryChanged?.invoke()
                        lastError = "Could not save ${entry.relativePath}: ${e.message}"
                        statusBanner = false to "Save failed."
                    },
                )
            }
        }
    }

    fun onEditorRun(
        id: String?,
        content: String,
        isFlowJson: Boolean?,
        svc: ConnectorClientServices,
        workspaceInputValues: Map<*, *>? = null,
    ) {
        val entry = selectedLocal ?: return
        if (id != null && id != entry.relativePath) return
        editorContent = content
        if (entry.isTypeScript) {
            currentRawSource = content
        }
        svc.ioScope.launch {
            val prepared = runCatching {
                val proc = svc.flowExecutor.processOrNull()
                val docJson = if (entry.isTypeScript && isFlowJson != true) {
                    FlowDocumentFormat.wrapTypeScript(content, entry.displayName, proc)
                } else {
                    content
                }
                val sha = FlowTrustStore.sha256Hex(docJson)
                val inspected = FlowDocumentFormat.inspectDocument(docJson, proc)
                Triple(docJson, sha, inspected)
            }
            svc.runOnClient {
                if (selectedLocal?.path != entry.path) return@runOnClient
                prepared.fold(
                    onSuccess = { (docJson, sha, inspected) ->
                        currentDocumentJson = docJson
                        currentDocumentSha256 = sha
                        inspect = inspected
                        syncInputDefaults(inspected.inputs)
                        if (workspaceInputValues != null) {
                            for ((k, v) in workspaceInputValues) {
                                val name = k as? String ?: continue
                                toJsonElement(v)?.let { inputValues[name] = it }
                            }
                        }
                        runCurrent(svc, allowRemoteFallback = false)
                    },
                    onFailure = { e ->
                        lastRunSucceeded = false
                        lastError = e.message ?: "Could not prepare script."
                        val loc = FlowDocumentFormat.extractErrorLocation(lastError!!)
                        lastErrorLine = loc?.first
                        lastErrorCol = loc?.second
                        statusBanner = false to "Script failed."
                    },
                )
            }
        }
    }

    private fun toJsonElement(v: Any?): JsonElement? = when (v) {
        null -> null
        is JsonElement -> v
        is Boolean -> JsonPrimitive(v)
        is Number -> JsonPrimitive(v)
        is String -> JsonPrimitive(v)
        is List<*> -> JsonArray().apply { v.forEach { item -> toJsonElement(item)?.let(::add) } }
        is Map<*, *> -> JsonObject().apply {
            for ((k, item) in v) {
                val key = k as? String ?: continue
                toJsonElement(item)?.let { add(key, it) }
            }
        }
        else -> JsonPrimitive(v.toString())
    }

    fun selectRemoteSummary(summary: FlowSummary, svc: ConnectorClientServices) {
        selectedLocal = null
        editorDocId = null
        editorIsFlowJson = false
        editorContent = ""
        editorDirty = false
        externalChangeConflict = false
        liveInputCount = 0
        liveProblemCount = 0
        activeCodeNodeId = null
        activeCodeNodeTitle = null
        lastRunSucceeded = false
        watcher?.watchActiveFile(null)
        lastError = null
        lastErrorLine = null
        lastErrorCol = null
        lastErrorNodeId = null
        onSummaryChanged?.invoke()
        statusBanner = true to "Loading \"${summary.name}\"…"
        svc.ioScope.launch {
            val res = svc.api.getFlow(summary.id)
            svc.runOnClient {
                when (res) {
                    is ApiResult.Success -> {
                        val loaded = (res.value as? FlowFetchResult.Loaded)?.flow
                        if (loaded != null) {
                            selectedRemote = loaded
                            currentDocumentJson = loaded.documentJson
                            currentDocumentSha256 = loaded.documentSha256.ifBlank {
                                FlowTrustStore.sha256Hex(loaded.documentJson)
                            }
                            statusBanner = null
                            svc.ioScope.launch {
                                val inspected = FlowDocumentFormat.inspectDocument(
                                    loaded.documentJson,
                                    svc.flowExecutor.processOrNull(),
                                )
                                val src = inspected.codeNodes.firstOrNull()?.code ?: loaded.documentJson
                                svc.runOnClient {
                                    inspect = inspected
                                    currentRawSource = src
                                    syncInputDefaults(inspected.inputs)
                                }
                            }
                        }
                    }
                    is ApiResult.Failure -> {
                        statusBanner = false to res.error.message
                    }
                }
            }
        }
    }

    fun activeDisplayName(): String =
        selectedLocal?.displayName ?: selectedRemote?.name ?: inspect?.name ?: "Script"

    fun activeScriptKey(): String =
        selectedLocal?.let { "local:${it.relativePath}" }
            ?: selectedRemote?.let { "remote:${it.id}" }
            ?: "script:default"

    fun consentKey(): String? = when {
        selectedLocal != null -> selectedLocal!!.consentFlowKey()
        selectedRemote != null -> selectedRemote!!.id
        else -> null
    }

    fun needsConsent(svc: ConnectorClientServices): Boolean {
        val sha = currentDocumentSha256 ?: return false
        val local = selectedLocal
        if (local != null) {
            return local.requiresConsent(svc.flowTrust, sha)
        }
        val remote = selectedRemote ?: return false
        return !svc.flowTrust.isTrusted(remote.id, sha)
    }

    fun trustAndRun(svc: ConnectorClientServices) {
        val key = consentKey() ?: return
        val sha = currentDocumentSha256 ?: return
        svc.flowTrust.trust(key, sha)
        statusBanner = true to "Trusted version ${sha.take(8)}."
        runCurrent(svc, allowRemoteFallback = false)
    }

    fun onInputChanged(name: String, value: JsonElement, svc: ConnectorClientServices) {
        inputValues[name] = value
        if (!autoRunOnInputChange || needsConsent(svc)) return
        debounceJob?.cancel()
        debounceJob = svc.ioScope.launch {
            delay(150L)
            svc.runOnClient { runCurrent(svc, allowRemoteFallback = false) }
        }
    }

    fun runCurrent(svc: ConnectorClientServices, allowRemoteFallback: Boolean) {
        val docJson = currentDocumentJson ?: return
        if (needsConsent(svc)) {
            statusBanner = false to "Review and trust this script version before running."
            return
        }

        val desiredFormat = preferredFormat(svc)
        val inputsObj = buildInputsJson()

        if (!svc.flowExecutor.isAvailable()) {
            if (!allowRemoteFallback) {
                val unavail = svc.flowExecutor.availability() as? BundledFlowRunner.Availability.Unavailable
                lastError = unavail?.playerMessage ?: "Local script runner is unavailable on this host."
                statusBanner = false to "Local runner unavailable — use \"Run on openschematic.org\" if you agree."
                return
            }
            runRemoteFallback(svc, docJson, inputsObj, desiredFormat)
            return
        }

        running = true
        lastError = null
        lastErrorLine = null
        lastErrorCol = null
        lastRunSucceeded = false
        statusBanner = true to "Running ${activeDisplayName()}…"

        val req = FlowRunRequest(
            documentJson = docJson,
            inputs = inputsObj,
            schematicFormat = desiredFormat,
            limits = FlowRunLimits.CLIENT_DEFAULT,
            trace = false,
            dataVersion = org.openschematic.connector.fabric.OpenSchematicMod.currentMinecraftDataVersion(),
        )
        val handle = svc.flowExecutor.submit(req, cancelPrevious = true)
        handle.future.whenComplete { res, err ->
            svc.runOnClient {
                running = false
                if (err != null) {
                    lastRunSucceeded = false
                    lastError = err.message ?: "Script execution failed."
                    val loc = FlowDocumentFormat.extractErrorLocation(lastError!!)
                    lastErrorLine = loc?.first
                    lastErrorCol = loc?.second
                    statusBanner = false to "Script failed."
                    return@runOnClient
                }
                when (res) {
                    is FlowRunResult.Success -> handleSuccess(svc, res, desiredFormat)
                    is FlowRunResult.Failure -> {
                        if (res.kind == FlowFailureKind.CANCELLED) {
                            statusBanner = true to "Cancelled."
                        } else {
                            lastRunSucceeded = false
                            lastError = res.message
                            lastErrorNodeId = res.nodeId
                            val loc = FlowDocumentFormat.extractErrorLocation(res.message)
                            lastErrorLine = loc?.first
                            lastErrorCol = loc?.second
                            statusBanner = false to shortFailureHeadline(res)
                            onSummaryChanged?.invoke()
                        }
                    }
                }
            }
        }
    }

    private fun runRemoteFallback(
        svc: ConnectorClientServices,
        docJson: String,
        inputsObj: JsonObject,
        format: FlowSchematicFormat,
    ) {
        if (!svc.isSignedIn) {
            statusBanner = false to "Sign in on Account first to run scripts on openschematic.org."
            return
        }
        running = true
        lastError = null
        lastErrorLine = null
        statusBanner = true to "Running on openschematic.org…"
        val remoteId = selectedRemote?.id
        svc.ioScope.launch {
            val runRes = if (remoteId != null) {
                svc.api.runFlowRemote(remoteId, inputsObj, format.wire)
            } else {
                svc.api.runEphemeralFlowRemote(docJson, inputsObj, format.wire)
            }
            when (runRes) {
                is ApiResult.Failure -> svc.runOnClient {
                    running = false
                    lastError = runRes.error.message
                    statusBanner = false to "Website run failed."
                }
                is ApiResult.Success -> {
                    val out = runRes.value.outputs.firstOrNull { it.kind == "schematic" && !it.url.isNullOrBlank() }
                    val outUrl = out?.url
                    if (out == null || outUrl == null) {
                        svc.runOnClient {
                            running = false
                            lastError = runRes.value.error ?: "Remote run finished with no schematic output."
                            statusBanner = false to "No schematic output."
                        }
                        return@launch
                    }
                    val dl = svc.api.downloadFlowOutput(outUrl, "script${format.extension}")
                    svc.runOnClient {
                        running = false
                        when (dl) {
                            is ApiResult.Success -> deliverBytes(svc, dl.value.bytes, format, "website")
                            is ApiResult.Failure -> {
                                lastError = dl.error.message
                                statusBanner = false to "Could not download output."
                            }
                        }
                    }
                }
            }
        }
    }

    private fun handleSuccess(
        svc: ConnectorClientServices,
        res: FlowRunResult.Success,
        format: FlowSchematicFormat,
    ) {
        lastRunSucceeded = true
        lastError = null
        lastErrorLine = null
        lastErrorCol = null
        lastErrorNodeId = null
        onSummaryChanged?.invoke()
        lastLogs = res.logs.map { "[${it.level}] ${it.message}" }
        val schem = res.firstSchematic()
        val ms = res.stats?.totalMs?.let { String.format(Locale.ROOT, "%.0f ms", it) } ?: ""
        val blocks = schem?.summary?.takeIf { it.isJsonObject }?.asJsonObject?.get("blocks")?.asLong
        val blocksStr = blocks?.let { "${NumberFormat.getIntegerInstance(Locale.US).format(it)} blocks" } ?: ""
        lastStatsLine = listOf(ms, blocksStr).filter { it.isNotEmpty() }.joinToString(" · ")

        val schemBytes = schem?.data
        if (schemBytes == null) {
            statusBanner = true to "Finished ($lastStatsLine · no schematic output)."
            return
        }
        svc.flowPreview.loadFromSchematicBytes(
            buildKey = activeScriptKey(),
            bytes = schemBytes,
            dark = OpenSchematicPanels.isDarkTheme(),
        )
        deliverBytes(svc, schemBytes, format, lastStatsLine.orEmpty())
    }

    private fun deliverBytes(
        svc: ConnectorClientServices,
        bytes: ByteArray,
        format: FlowSchematicFormat,
        note: String,
    ) {
        val overrideDest = when (outputDestIndex) {
            1 -> TargetDestination.LITEMATICA
            2 -> TargetDestination.WORLDEDIT_SERVER
            3 -> TargetDestination.FILE
            else -> null
        }
        svc.deliverScriptOutput(
            scriptKey = activeScriptKey(),
            scriptName = activeDisplayName(),
            bytes = bytes,
            format = format,
            destinationOverride = overrideDest,
        ) { ok, msg ->
            statusBanner = ok to if (ok && note.isNotBlank()) "$msg ($note)" else msg
        }
    }

    fun publishOrPushLocal(svc: ConnectorClientServices) {
        val entry = selectedLocal ?: return
        val docJson = currentDocumentJson ?: return
        if (!svc.isSignedIn) {
            statusBanner = false to "Sign in on Account to publish scripts."
            return
        }
        remoteSyncBusy = true
        statusBanner = true to "Syncing with openschematic.org…"
        svc.ioScope.launch {
            val existingId = entry.sync.remoteFlowId
            val res = if (existingId != null) {
                svc.api.updateFlow(
                    id = existingId,
                    name = entry.displayName,
                    documentJson = docJson,
                    revision = entry.sync.remoteRevision,
                )
            } else {
                svc.api.createFlow(
                    name = entry.displayName,
                    visibility = "private",
                    documentJson = docJson,
                )
            }
            svc.runOnClient {
                remoteSyncBusy = false
                when (res) {
                    is ApiResult.Success -> {
                        val f = res.value
                        svc.scriptWorkspace.recordPublished(
                            relativePath = entry.relativePath,
                            flowId = f.id,
                            revision = f.revision,
                            documentSha256 = f.documentSha256,
                            authorName = f.authorName,
                        )
                        refreshLocal(svc)
                        statusBanner = true to "Published \"${f.name}\" (rev ${f.revision})."
                    }
                    is ApiResult.Failure -> {
                        statusBanner = false to res.error.message
                    }
                }
            }
        }
    }

    fun pullSelectedRemoteToLocal(svc: ConnectorClientServices, preferTs: Boolean) {
        val remote = selectedRemote ?: return
        svc.ioScope.launch {
            val saved = runCatching {
                svc.scriptWorkspace.saveDownloadedFlow(
                    flowId = remote.id,
                    name = remote.name,
                    documentJson = remote.documentJson,
                    revision = remote.revision,
                    documentSha256 = remote.documentSha256.ifBlank { FlowTrustStore.sha256Hex(remote.documentJson) },
                    authorName = remote.authorName,
                    preferTypeScript = preferTs,
                )
            }
            svc.runOnClient {
                saved.fold(
                    onSuccess = { entry ->
                        sourceTab = 0
                        refreshLocal(svc)
                        selectLocal(entry, svc, autoRun = false)
                        statusBanner = true to "Saved to scripts/${entry.relativePath} (review required before first run)."
                    },
                    onFailure = { e -> statusBanner = false to "Could not save locally: ${e.message}" },
                )
            }
        }
    }

    private fun preferredFormat(svc: ConnectorClientServices): FlowSchematicFormat = when (outputDestIndex) {
        1 -> FlowSchematicFormat.LITEMATIC
        2 -> FlowSchematicFormat.SCHEM
        3 -> if (svc.litematica != null) FlowSchematicFormat.LITEMATIC else FlowSchematicFormat.SCHEM
        else -> if (svc.litematica != null) FlowSchematicFormat.LITEMATIC else FlowSchematicFormat.SCHEM
    }

    private fun buildInputsJson(): JsonObject = JsonObject().apply {
        for ((k, v) in inputValues) add(k, v)
    }

    private fun syncInputDefaults(fields: List<FlowInputField>) {
        val next = LinkedHashMap<String, JsonElement>()
        for (f in fields) {
            val existing = inputValues[f.name]
            val def = f.defaultValue
            if (existing != null) {
                next[f.name] = existing
            } else if (def != null) {
                next[f.name] = def
            }
        }
        inputValues = next
    }

    private fun shortFailureHeadline(fail: FlowRunResult.Failure): String = when (fail.kind) {
        FlowFailureKind.TIMEOUT -> "Timed out"
        FlowFailureKind.MEMORY_LIMIT -> "Memory limit exceeded"
        FlowFailureKind.COMPILE_ERROR -> "TypeScript syntax error"
        FlowFailureKind.SCRIPT_ERROR -> "Script runtime error"
        FlowFailureKind.INTEGRITY_FAILED -> "Runner integrity check failed"
        FlowFailureKind.RUNNER_BLOCKED -> "Local runner blocked by host"
        else -> fail.message.take(72)
    }
}

internal object ScriptsPanelRenderer {
    private val PALETTE_PRESETS = listOf("solid", "concrete", "wool", "terracotta", "wood", "grayscale", "all", "survival")

    fun renderListPanel(
        ui: Ui,
        state: ScriptsUiState,
        svc: ConnectorClientServices,
        dark: Boolean,
        onSelectScript: () -> Unit,
        onOpenAccount: () -> Unit,
        onGuardedAction: (() -> Unit) -> Unit = { it() },
    ) = with(ui) {
        state.ensureInitialized(svc)
        val accentHex = if (dark) OpenSchematicPalette.DARK_ACCENT else OpenSchematicPalette.LIGHT_ACCENT
        val softBg = if (dark) OpenSchematicPalette.DARK_ACCENT_SOFT else OpenSchematicPalette.LIGHT_ACCENT_SOFT
        val negColor = if (dark) OpenSchematicPalette.DARK_NEGATIVE else OpenSchematicPalette.LIGHT_NEGATIVE
        val posColor = if (dark) OpenSchematicPalette.DARK_POSITIVE else OpenSchematicPalette.LIGHT_POSITIVE

        tabs("script_src", active = state.sourceTab, onSelect = { idx ->
            if (state.sourceTab != idx) {
                state.sourceTab = idx
                if (idx == 0) state.refreshLocal(svc) else state.refreshRemote(svc)
            }
        }) {
            tab("Local") {}
            tab("My Scripts") {}
            tab("Community") {}
        }

        row(gap = 6f) {
            textField(
                id = "script_search",
                value = state.searchQuery,
                placeholder = if (state.sourceTab == 0) "Filter local scripts…" else "Search scripts…",
                onSubmit = { q ->
                    state.searchQuery = q
                    if (state.sourceTab != 0) state.refreshRemote(svc)
                },
            ) { q ->
                state.searchQuery = q
            }
            if (state.sourceTab == 0) {
                button("new_script_ts", "+ Script", "outline", tooltip = "Create a starter .flow.ts script") {
                    onGuardedAction {
                        val created = svc.scriptWorkspace.createStarterScript("my-script", asTypeScript = true, runner = svc.flowExecutor.processOrNull())
                        state.refreshLocal(svc)
                        state.selectLocal(created, svc, autoRun = true)
                        onSelectScript()
                    }
                }
                button("new_flow_json", "+ Flow", "outline", tooltip = "Create a multi-node .flow.json graph") {
                    onGuardedAction {
                        val created = svc.scriptWorkspace.createStarterFlow("watchtower-flow")
                        state.refreshLocal(svc)
                        state.selectLocal(created, svc, autoRun = true)
                        onSelectScript()
                    }
                }
            } else {
                button("refresh_scripts", "Refresh", "outline") { state.refreshRemote(svc) }
            }
        }

        if (state.sourceTab == 0) {
            row(gap = 6f) {
                button("open_scripts_dir", "Folder", "outline", tooltip = "Open ${svc.scriptWorkspace.rootDir}") {
                    if (!svc.openPathInOs(svc.scriptWorkspace.rootDir)) {
                        ClientCompat.copyToClipboard(svc.scriptWorkspace.rootDir.toString())
                        state.statusBanner = true to "Copied folder path to clipboard."
                    }
                }
                button("copy_scripts_dir", "Copy Path", "ghost") {
                    ClientCompat.copyToClipboard(svc.scriptWorkspace.rootDir.toString())
                    state.statusBanner = true to "Copied ${svc.scriptWorkspace.rootDir}"
                }
                spacer()
                button("reload_local_list", "Reload", "ghost") { state.refreshLocal(svc) }
            }
        }

        scroll(id = "scripts_scroll", height = null) {
            if (state.sourceTab == 0) {
                val query = state.searchQuery.trim().lowercase()
                val visible = state.localScripts.filter {
                    query.isEmpty() || it.displayName.lowercase().contains(query) || it.relativePath.lowercase().contains(query)
                }
                if (visible.isEmpty()) {
                    card("Write scripts locally") {
                        text(
                            "Drop .flow.ts or .flow.json files into openschematic/scripts/ or click + New. Edits reload live into Litematica with full TypeScript autocomplete.",
                            dim = true,
                            size = 12.5f,
                        )
                        row(gap = 6f) {
                            button("empty_new_script", "Starter Script", "primary") {
                                val created = svc.scriptWorkspace.createStarterScript("lantern-pillar", asTypeScript = true, runner = svc.flowExecutor.processOrNull())
                                state.refreshLocal(svc)
                                state.selectLocal(created, svc, autoRun = true)
                                onSelectScript()
                            }
                            button("empty_new_flow", "Starter Flow", "outline") {
                                val created = svc.scriptWorkspace.createStarterFlow("watchtower-flow")
                                state.refreshLocal(svc)
                                state.selectLocal(created, svc, autoRun = true)
                                onSelectScript()
                            }
                        }
                    }
                } else {
                    for (entry in visible) {
                        val isSel = state.selectedLocal?.path == entry.path
                        val fileStem = entry.relativePath.substringAfterLast('/')
                            .removeSuffix(".flow.ts")
                            .removeSuffix(".flow.json")
                        val normTitle = entry.displayName.lowercase().replace(Regex("[^a-z0-9]+"), "")
                        val normStem = fileStem.lowercase().replace(Regex("[^a-z0-9]+"), "")
                        val showFileName = ('/' in entry.relativePath) || (normTitle != normStem)
                        val kindTag = if (entry.isTypeScript) "TS" else "FLOW"
                        val statusHint = when {
                            isSel && state.editorDirty -> "● Unsaved"
                            entry.sync.origin == ScriptOrigin.REMOTE_DOWNLOAD -> "Downloaded"
                            entry.sync.remoteFlowId != null -> "Synced r${entry.sync.remoteRevision ?: 1}"
                            else -> null
                        }
                        val secondaryLine = listOfNotNull(
                            entry.relativePath.takeIf { showFileName },
                            statusHint,
                        ).joinToString(" · ")
                        val accentHint = (isSel && state.editorDirty) || entry.sync.origin == ScriptOrigin.REMOTE_DOWNLOAD

                        clickable(
                            id = "loc_${entry.relativePath.hashCode()}",
                            selected = isSel,
                            row = true,
                            pad = 0f,
                            onClick = {
                                if (isSel) {
                                    onSelectScript()
                                } else {
                                    onGuardedAction {
                                        state.selectLocal(entry, svc, autoRun = false)
                                        onSelectScript()
                                    }
                                }
                            },
                        ) {
                            box(grow = true, pad = 6f, bg = if (isSel) softBg else null, radius = 5f, gap = 2f) {
                                box(row = true, gap = 6f) {
                                    box(grow = true) {
                                        text(entry.displayName, bold = true, size = 12.5f, truncate = true)
                                    }
                                    text(kindTag, dim = true, mono = true, size = 10f)
                                }
                                if (secondaryLine.isNotEmpty()) {
                                    text(
                                        secondaryLine,
                                        color = if (accentHint) accentHex else null,
                                        dim = !accentHint,
                                        mono = showFileName && statusHint == null,
                                        size = 11f,
                                        truncate = true,
                                    )
                                }
                            }
                        }
                    }
                }
            } else {
                if (state.sourceTab == 1 && !svc.isSignedIn) {
                    card("Sign in required") {
                        text("Sign in to browse and sync your scripts from openschematic.org.", dim = true, size = 12.5f)
                        button("signin_scripts", "Sign in", "primary") { onOpenAccount() }
                    }
                } else if (state.listLoading && state.remoteFlows.isEmpty()) {
                    card("Loading scripts") { text("Fetching scripts…", dim = true, size = 12.5f) }
                } else if (state.listError != null && state.remoteFlows.isEmpty()) {
                    card("Couldn't load scripts") {
                        text(state.listError ?: "Offline", color = negColor, size = 12.5f)
                        button("retry_scripts", "Retry", "primary") { state.refreshRemote(svc) }
                    }
                } else if (state.remoteFlows.isEmpty()) {
                    card("No scripts found") {
                        text("No matching scripts found.", dim = true, size = 12.5f)
                    }
                } else {
                    for (flow in state.remoteFlows) {
                        val isSel = state.selectedRemote?.id == flow.id
                        clickable(
                            id = "rem_${flow.id}",
                            selected = isSel,
                            row = true,
                            pad = 0f,
                            onClick = {
                                if (isSel) {
                                    onSelectScript()
                                } else {
                                    onGuardedAction {
                                        state.selectRemoteSummary(flow, svc)
                                        onSelectScript()
                                    }
                                }
                            },
                        ) {
                            box(grow = true, pad = 7f, bg = if (isSel) softBg else null, radius = 5f, gap = 2f) {
                                row(gap = 6f, justify = "between") {
                                    text(flow.name, bold = true, size = 13f, truncate = true)
                                    text("r${flow.revision}", dim = true, mono = true, size = 11.5f)
                                }
                                text(
                                    "${flow.authorName} · ${flow.nodeCount} nodes · ${flow.visibility}",
                                    dim = true,
                                    size = 11.5f,
                                    truncate = true,
                                )
                            }
                        }
                    }
                }
            }
        }

        separator()
        if (state.selectedLocal != null || state.selectedRemote != null) {
            row(gap = 6f) {
                if (state.running) {
                    button("list_cancel_run", "Cancel", "danger") { svc.flowExecutor.cancelActive() }
                } else if (!state.needsConsent(svc)) {
                    button("list_run_now", "Run", "outline", tooltip = "Run active flow (Ctrl+Enter)") {
                        state.requestWorkspaceRun(svc)
                    }
                }
                if (state.hasUnsavedEdits()) {
                    button("list_save_now", "Save", "outline", tooltip = "Save active flow (Ctrl+S)") {
                        state.requestWorkspaceSave()
                    }
                }
            }
        }
        val avail = svc.flowExecutor.availability()
        val footerTooltip = when (avail) {
            is BundledFlowRunner.Availability.Ready ->
                "Local runner v${avail.versionInfo.runnerVersion} (${avail.versionInfo.flowEngineRev})"
            is BundledFlowRunner.Availability.Unavailable -> avail.playerMessage
        }
        box(height = 24f, row = true, gap = 4f) {
            when (avail) {
                is BundledFlowRunner.Availability.Ready -> {
                    text("●", color = posColor, size = 12f)
                    button("runner_health_btn", "Ready to run", "ghost", tooltip = footerTooltip) {
                        ClientCompat.copyToClipboard(footerTooltip)
                    }
                }
                is BundledFlowRunner.Availability.Unavailable -> {
                    text("●", color = negColor, size = 12f)
                    button("runner_health_btn", "Local runner unavailable", "ghost", tooltip = footerTooltip) {
                        state.statusBanner = false to avail.playerMessage
                    }
                }
            }
        }
    }

    fun renderDetailPanel(
        ui: Ui,
        state: ScriptsUiState,
        svc: ConnectorClientServices,
        api: PanelLibGpuiApi?,
        dark: Boolean,
        codeEditorAvailable: Boolean = false,
        onOpenCodeEditor: () -> Unit = {},
    ) {
        with(ui) {
        val accentHex = if (dark) OpenSchematicPalette.DARK_ACCENT else OpenSchematicPalette.LIGHT_ACCENT
        val negColor = if (dark) OpenSchematicPalette.DARK_NEGATIVE else OpenSchematicPalette.LIGHT_NEGATIVE
        val posColor = if (dark) OpenSchematicPalette.DARK_POSITIVE else OpenSchematicPalette.LIGHT_POSITIVE

        if (state.selectedLocal == null && state.selectedRemote == null) {
            card("No script selected") {
                text("Pick a local or community script on the left to configure inputs and preview it in Litematica or WorldEdit.", dim = true, size = 12.5f)
            }
            return
        }

        val needsConsent = state.needsConsent(svc)
        val local = state.selectedLocal
        val remote = state.selectedRemote

        heading(state.activeDisplayName(), level = 2)
        val subtitle = when {
            local != null -> local.relativePath + (local.sync.remoteFlowId?.let { " · #$it r${local.sync.remoteRevision ?: 1}" } ?: " · Local")
            remote != null -> "by ${remote.authorName} · #${remote.id} r${remote.revision}"
            else -> ""
        }
        if (subtitle.isNotBlank()) {
            text(subtitle, dim = true, mono = true, size = 11.5f, truncate = true)
        }

        // Action bar — single orange primary button only in fallback Script Runner mode;
        // when the native Flow editor is active, the editor toolbar owns the one primary Run button.
        row(gap = 6f) {
            if (state.running) {
                button("cancel_run", "Cancel", "danger") { svc.flowExecutor.cancelActive() }
            } else if (!needsConsent) {
                val runVariant = if (codeEditorAvailable) "outline" else "primary"
                button("run_script_now", "Run", runVariant) {
                    state.requestWorkspaceRun(svc)
                }
            }
            if (local != null) {
                val canEditInGame = codeEditorAvailable && state.canEditActiveInGame()
                if (canEditInGame) {
                    button("edit_ingame", "Edit Code", "outline", tooltip = "Edit this script in game") {
                        onOpenCodeEditor()
                    }
                }
                button(
                    id = "edit_external",
                    label = "Open in Editor",
                    variant = if (canEditInGame) "ghost" else "outline",
                    tooltip = "Open ${local.relativePath} in an external editor",
                ) {
                    if (!svc.openPathInOs(local.path)) {
                        ClientCompat.copyToClipboard(local.path.toString())
                        state.statusBanner = true to "Copied script path to clipboard."
                    }
                }
                if (svc.isSignedIn) {
                    val syncLabel = if (local.sync.remoteFlowId != null) "Push" else "Publish"
                    button("sync_script_btn", syncLabel, "outline", disabled = state.remoteSyncBusy) {
                        state.publishOrPushLocal(svc)
                    }
                }
            } else if (remote != null) {
                button("pull_script_local", "Save Locally", "outline") {
                    state.pullSelectedRemoteToLocal(svc, preferTs = true)
                }
                button("open_flow_web", "Web", "ghost") {
                    ClientCompat.openBrowserUrl(svc.api.flowWebUrl(remote.id))
                }
            }
        }

        // Status / stats banner
        if (state.externalChangeConflict) {
            card("File changed outside Minecraft") {
                text("This script was modified on disk while you have unsaved edits in game.", size = 12f)
                row(gap = 6f) {
                    button("detail_reload_disk", "Reload from Disk", "outline") {
                        state.reloadActiveFromDisk(svc)
                    }
                    button("detail_keep_edits", "Keep Mine", "ghost") {
                        state.keepUnsavedEdits()
                    }
                }
            }
        }
        state.statusBanner?.let { (ok, msg) ->
            text(msg, color = if (ok) posColor else negColor, size = 12f)
        }
        if (state.lastError != null) {
            card("Script Error") {
                text(state.lastError!!, color = negColor, mono = true, size = 12f)
                state.lastErrorLine?.let { ln ->
                    text("Line $ln — previous preview kept untouched.", dim = true, size = 11.5f)
                }
            }
        }

        // Website fallback button when local runner is unavailable (explicit agreement required!)
        val avail = svc.flowExecutor.availability()
        if (avail is BundledFlowRunner.Availability.Unavailable && !needsConsent) {
            card("Local runner unavailable") {
                text(avail.playerMessage, dim = true, size = 12f)
                button("run_remote_fallback", "Run on openschematic.org…", "outline") {
                    val target = api
                    val msg = if (remote != null) {
                        "Send your selected inputs to openschematic.org to run \"${remote.name}\" remotely?"
                    } else {
                        "Upload \"${state.activeDisplayName()}\" ephemerally to openschematic.org to run it remotely?"
                    }
                    if (target != null) {
                        target.confirm("Run on openschematic.org?", msg, "Send & Run") {
                            state.runCurrent(svc, allowRemoteFallback = true)
                        }
                    } else {
                        state.runCurrent(svc, allowRemoteFallback = true)
                    }
                }
            }
        }

        scroll(id = "script_detail_scroll", height = null) {
            // 1. Explicit consent gate for remote / downloaded scripts
            if (needsConsent) {
                val sha = state.currentDocumentSha256 ?: ""
                card("Review before running") {
                    text(
                        "This script came from openschematic.org and has not been reviewed for this version (${sha.take(12)}). Scripts run in a sandbox with no file, network, or world-edit access, and only output to a preview.",
                        size = 12f,
                    )
                    renderCodeLines(this, state.currentRawSource ?: state.currentDocumentJson.orEmpty(), null, height = 160f)
                    row(gap = 6f) {
                        button("trust_and_run_btn", "Trust & Run This Version", "primary") {
                            state.trustAndRun(svc)
                        }
                    }
                }
            }

            // 2. First-class Inputs UI (omitted when native Inputs panel is active)
            val fields = state.inspect?.inputs.orEmpty()
            if (fields.isNotEmpty() && (!codeEditorAvailable || local == null)) {
                card("Inputs (${fields.size})") {
                    for (field in fields) {
                        renderInputControl(this, field, state, svc)
                    }
                }
            }

            // 3. Minecraft-drawn interactive offscreen preview (GL + 26.3 Vulkan, 0 Hz when idle)
            val fp = svc.flowPreview
            val sch = fp.activeSchematic
            val texId = fp.textureId
            if (codeEditorAvailable || texId != 0 || sch != null) {
                card("Preview") {
                    if (texId != 0) {
                        interactiveImage(
                            id = "flow_preview_img",
                            tex = texId,
                            aspect = 1.6f,
                            radius = 5f,
                            fit = "contain",
                            onWheel = { delta -> fp.onOrbitWheel(delta) },
                            onDrag = { dx, dy, button -> fp.onOrbitDrag(dx, dy, button) },
                        )
                        row(gap = 4f) {
                            button("fp_iso", "Iso", "outline") { fp.applyPreset(PreviewCamera.ISO) }
                            button("fp_front", "Front", "outline") { fp.applyPreset(PreviewCamera.FRONT) }
                            button("fp_top", "Top", "outline") { fp.applyPreset(PreviewCamera.TOP) }
                            button("fp_reset", "Reset", "ghost") { fp.applyPreset(PreviewCamera.DEFAULT) }
                        }
                        if (sch != null && sch.height > 1) {
                            val maxLayer = (sch.height - 1).toFloat()
                            val curLayer = (fp.camera.ySlice ?: (sch.height - 1)).toFloat()
                            slider(
                                id = "fp_yslice",
                                label = "Y-Slice",
                                value = curLayer,
                                min = 0f,
                                max = maxLayer,
                                step = 1f,
                                decimals = 0,
                            ) { v ->
                                val iv = v.toInt()
                                fp.setYSlice(if (iv >= sch.height - 1) null else iv)
                            }
                        }
                    }
                    val previewSummary = when {
                        state.running -> "Running ${state.activeDisplayName()}…"
                        sch != null -> {
                            val dims = "${sch.width}×${sch.height}×${sch.length} · ${NumberFormat.getIntegerInstance(Locale.US).format(sch.nonAirCount)} blocks"
                            val stateNote = when {
                                state.lastError != null -> "Last good preview"
                                svc.litematica != null -> "Shown in world"
                                else -> "Preview"
                            }
                            "$stateNote · $dims"
                        }
                        state.lastRunSucceeded -> "Shown in world" + (state.lastStatsLine?.takeIf { it.isNotBlank() }?.let { " · $it" } ?: "")
                        state.lastError != null -> "Showing last good preview — fix error to refresh."
                        else -> "Press Run to build into Litematica or WorldEdit."
                    }
                    text(
                        previewSummary,
                        color = if (state.lastRunSucceeded && state.lastError == null) posColor else null,
                        dim = !state.lastRunSucceeded || state.lastError != null,
                        size = 11.5f,
                    )
                }
            }

            // 3. Preview destination & Live-reload controls
            card("Preview & Live Reload") {
                val destOptions = listOf(
                    "Auto (Litematica / WorldEdit)",
                    "Litematica placement",
                    "WorldEdit clipboard",
                    "Save schematic file",
                )
                text("Send output to", dim = true, size = 11.5f)
                select("script_dest_sel", destOptions, state.outputDestIndex) { idx ->
                    state.outputDestIndex = idx
                }
                if (local != null) {
                    switch("live_watch_sw", "Live-reload on save", state.liveReloadEnabled) { on ->
                        state.liveReloadEnabled = on
                    }
                }
                switch("auto_run_sw", "Re-run on input change", state.autoRunOnInputChange) { on ->
                    state.autoRunOnInputChange = on
                }
            }

            // 4. Collapsible read-only line-numbered source viewer (always shown when in-game editor is unavailable,
            // or for non-editable remote/multi-node scripts)
            if (!needsConsent && !state.currentRawSource.isNullOrBlank() && (!codeEditorAvailable || !state.canEditActiveInGame())) {
                collapsible("script_source_view", "Source Code (read-only)", open = state.lastError != null) {
                    renderCodeLines(this, state.currentRawSource!!, state.lastErrorLine, height = 180f)
                }
            }

            // 5. Logs
            if (state.lastLogs.isNotEmpty()) {
                collapsible("script_logs_view", "Logs (${state.lastLogs.size})", open = false) {
                    log("script_log_lines", state.lastLogs.map { LogLine(it) }, height = 110f)
                }
            }
        }
        }
    }

    private fun renderInputControl(
        ui: Ui,
        field: FlowInputField,
        state: ScriptsUiState,
        svc: ConnectorClientServices,
    ) = with(ui) {
        val current = state.inputValues[field.name] ?: field.defaultValue
        val id = "inp_${field.name}"
        when {
            field.kind == "boolean" -> {
                val on = current?.takeIf { it.isJsonPrimitive }?.asBoolean ?: false
                switch(id, field.label, on) { next ->
                    state.onInputChanged(field.name, JsonPrimitive(next), svc)
                }
            }
            field.kind == "enum" && field.options.isNotEmpty() -> {
                text(field.label, dim = true, size = 11.5f)
                val labels = field.options.map { field.optionLabels[it] ?: it }
                val curStr = current?.takeIf { it.isJsonPrimitive }?.asString ?: field.options.first()
                val selIdx = field.options.indexOf(curStr).coerceAtLeast(0)
                select(id, labels, selIdx) { idx ->
                    state.onInputChanged(field.name, JsonPrimitive(field.options[idx]), svc)
                }
            }
            field.kind == "number" && (field.widget == "slider" || (field.min != null && field.max != null)) -> {
                val min = (field.min ?: 0.0).toFloat()
                val max = (field.max ?: 100.0).toFloat()
                val step = (field.step ?: if (field.integer) 1.0 else 0.0).toFloat()
                val value = (current?.takeIf { it.isJsonPrimitive }?.asDouble ?: min.toDouble()).toFloat().coerceIn(min, max)
                slider(
                    id = id,
                    label = field.label,
                    value = value,
                    min = min,
                    max = max,
                    step = step,
                    decimals = if (field.integer || step == 1f) 0 else 2,
                ) { next ->
                    val prim = if (field.integer || step == 1f) JsonPrimitive(next.toInt()) else JsonPrimitive(next.toDouble())
                    state.onInputChanged(field.name, prim, svc)
                }
            }
            field.kind == "palette" -> {
                text(field.label, dim = true, size = 11.5f)
                val curStr = when {
                    current == null -> "solid"
                    current.isJsonPrimitive -> current.asString
                    current.isJsonObject -> current.asJsonObject.get("preset")?.asString ?: "solid"
                    else -> "solid"
                }
                val selIdx = PALETTE_PRESETS.indexOf(curStr.lowercase()).coerceAtLeast(0)
                select(id, PALETTE_PRESETS, selIdx) { idx ->
                    state.onInputChanged(field.name, JsonPrimitive(PALETTE_PRESETS[idx]), svc)
                }
            }
            else -> {
                text(field.label, dim = true, size = 11.5f)
                val curStr = current?.takeIf { it.isJsonPrimitive }?.asString ?: ""
                val placeholder = if (field.kind == "block") "minecraft:stone_bricks" else ""
                textField(id, curStr, placeholder = placeholder, onSubmit = { txt ->
                    val elem: JsonElement = if (field.kind == "number") {
                        txt.toDoubleOrNull()?.let { JsonPrimitive(if (field.integer) it.toInt() else it) } ?: JsonPrimitive(0)
                    } else {
                        JsonPrimitive(txt)
                    }
                    state.onInputChanged(field.name, elem, svc)
                }) { txt ->
                    val elem: JsonElement = if (field.kind == "number") {
                        txt.toDoubleOrNull()?.let { JsonPrimitive(if (field.integer) it.toInt() else it) } ?: JsonPrimitive(0)
                    } else {
                        JsonPrimitive(txt)
                    }
                    state.onInputChanged(field.name, elem, svc)
                }
            }
        }
    }

    private fun buildWorkspaceProps(
        state: ScriptsUiState,
        local: LocalScriptEntry,
        docId: String,
        svc: ConnectorClientServices,
    ): Map<String, Any?> {
        val runProps: Map<String, Any?> = when {
            state.running -> mapOf("state" to "running", "message" to "Running…")
            state.lastError != null -> buildMap {
                put("state", "error")
                put("message", state.lastError)
                state.lastErrorLine?.let { put("line", it) }
                state.lastErrorCol?.let { put("col", it) }
                state.lastErrorNodeId?.let { put("nodeId", it) }
            }
            state.lastRunSucceeded -> mapOf(
                "state" to "ok",
                "message" to (state.lastStatsLine?.takeIf { it.isNotBlank() } ?: state.statusBanner?.second ?: "OK"),
            )
            else -> mapOf("state" to "idle")
        }
        return mapOf(
            "doc" to buildMap {
                put("id", docId)
                put("title", state.editorTitle.ifBlank { local.displayName })
                put("subtitle", docId)
                put("format", if (state.editorIsFlowJson) "json" else "ts")
                put("content", state.editorContent)
                put("source", state.editorContent)
                state.activeCodeNodeId?.let { put("activeNodeId", it) }
            },
            "revision" to state.editorRevision,
            "canSave" to true,
            "canRun" to true,
            "showRunButton" to false,
            "run" to runProps,
            "saveSeq" to state.pendingSaveSeq,
            "runSeq" to state.pendingRunSeq,
            "saveAck" to buildMap {
                put("seq", state.saveAckSeq)
                state.saveAckError?.let { put("error", it) }
            },
            "previewKey" to "node:out",
            "previewGen" to svc.flowPreview.thumbnailGen,
            "previewSummary" to svc.flowPreview.thumbnailSummary,
        )
    }

    private fun renderConflictAndConsentBars(
        ui: Ui,
        state: ScriptsUiState,
        svc: ConnectorClientServices,
        dark: Boolean,
        prefix: String,
    ) = with(ui) {
        val negColor = if (dark) OpenSchematicPalette.DARK_NEGATIVE else OpenSchematicPalette.LIGHT_NEGATIVE
        val accentHex = if (dark) OpenSchematicPalette.DARK_ACCENT else OpenSchematicPalette.LIGHT_ACCENT
        if (state.externalChangeConflict) {
            box(border = true, radius = 6f, pad = 6f, gap = 6f, row = true) {
                text("Changed on disk", color = accentHex, size = 12f, truncate = true)
                spacer()
                button("${prefix}_reload_disk", "Reload from Disk", "outline") {
                    state.reloadActiveFromDisk(svc)
                }
                button("${prefix}_keep_mine", "Keep Mine", "ghost") {
                    state.keepUnsavedEdits()
                }
            }
        }
        if (state.needsConsent(svc)) {
            box(border = true, radius = 6f, pad = 6f, gap = 6f, row = true) {
                text("Downloaded script — review and trust before running.", color = negColor, size = 12f, truncate = true)
                spacer()
                button("${prefix}_trust_run", "Trust & Run", "primary") {
                    state.trustAndRun(svc)
                }
            }
        }
    }

    private fun handleWorkspaceEvent(
        name: String,
        data: Any?,
        state: ScriptsUiState,
        svc: ConnectorClientServices,
        onOpenCodeNode: () -> Unit = {},
    ) {
        val map = data as? Map<*, *>
        val evId = map?.get("id") as? String
        val isFlowJson = map?.get("isFlowJson") as? Boolean
        when (name) {
            "doc_changed" -> state.onWorkspaceChanged(map)
            "change" -> state.onEditorChanged(evId, (map?.get("dirty") as? Boolean) == true)
            "save" -> {
                val payload = (map?.get("content") as? String) ?: (map?.get("source") as? String) ?: return
                state.onEditorSave(evId, payload, isFlowJson, svc)
            }
            "run" -> {
                val payload = (map?.get("content") as? String) ?: (map?.get("source") as? String) ?: return
                val inputVals = map?.get("inputValues") as? Map<*, *>
                state.onEditorRun(evId, payload, isFlowJson, svc, inputVals)
            }
            "pick_file" -> {
                val field = (map?.get("fieldName") as? String) ?: "file"
                state.statusBanner = true to "File picker for \"$field\" is coming in the next connector update."
            }
            "open_code" -> {
                (map?.get("nodeId") as? String)?.let { state.activeCodeNodeId = it }
                (map?.get("nodeTitle") as? String)?.let { state.activeCodeNodeTitle = it }
                onOpenCodeNode()
            }
            "jump_to" -> {
                (map?.get("nodeId") as? String)?.let { state.activeCodeNodeId = it }
                onOpenCodeNode()
            }
            "request_icon" -> {
                val items = map?.get("icons") as? List<*>
                if (items != null) {
                    for (entry in items) {
                        val m = entry as? Map<*, *> ?: continue
                        val id = m["id"] as? String ?: continue
                        val isItem = (m["kind"] as? String) == "item"
                        svc.flowPreview.ensureIcon(id, isItem = isItem)
                    }
                } else {
                    val id = map?.get("id") as? String ?: return
                    val isItem = (map["kind"] as? String) == "item"
                    svc.flowPreview.ensureIcon(id, isItem = isItem)
                }
            }
        }
    }

    fun renderGraphPanel(
        ui: Ui,
        state: ScriptsUiState,
        svc: ConnectorClientServices,
        dark: Boolean,
        onOpenCodeNode: () -> Unit,
    ) = with(ui) {
        val local = state.selectedLocal
        val docId = state.editorDocId
        if (local == null || docId == null) {
            card("Flow Graph") {
                text(
                    if (state.selectedRemote != null) "Save this community flow locally first to edit its node graph in game."
                    else "Pick a local .flow.json or .flow.ts file on the left, or click + Flow to create a multi-node graph.",
                    dim = true,
                    size = 12.5f,
                )
            }
            return@with
        }
        renderConflictAndConsentBars(this, state, svc, dark, "graph")
        val props = buildWorkspaceProps(state, local, docId, svc)
        nativeView("graph", "flow.graph", props = props, height = null) { name, data ->
            handleWorkspaceEvent(name, data, state, svc, onOpenCodeNode)
        }
    }

    fun renderEditorPanel(
        ui: Ui,
        state: ScriptsUiState,
        svc: ConnectorClientServices,
        dark: Boolean,
        onBackToGraph: (() -> Unit)? = null,
    ) = with(ui) {
        val local = state.selectedLocal
        val docId = state.editorDocId
        if (local == null || docId == null) {
            card("In-game Code Editor") {
                val msg = when {
                    state.selectedRemote != null ->
                        "Save this community script locally first to edit it in game."
                    else ->
                        "Pick a local .flow.ts or .flow.json on the left to edit it here."
                }
                text(msg, dim = true, size = 12.5f)
            }
            return@with
        }

        if (state.editorIsFlowJson && onBackToGraph != null) {
            row(gap = 6f) {
                button("code_back_graph", "← Back to Graph", "ghost") { onBackToGraph() }
            }
        }
        renderConflictAndConsentBars(this, state, svc, dark, "editor")
        val props = buildWorkspaceProps(state, local, docId, svc)
        nativeView("code", "flow.code", props = props, height = null) { name, data ->
            handleWorkspaceEvent(name, data, state, svc)
        }
    }

    fun renderInputsPanel(
        ui: Ui,
        state: ScriptsUiState,
        svc: ConnectorClientServices,
        dark: Boolean,
    ) = with(ui) {
        val local = state.selectedLocal
        val docId = state.editorDocId
        if (local != null && docId != null) {
            renderConflictAndConsentBars(this, state, svc, dark, "inputs")
            val props = buildWorkspaceProps(state, local, docId, svc)
            nativeView("inputs", "flow.inputs", props = props, height = null) { name, data ->
                handleWorkspaceEvent(name, data, state, svc)
            }
            return@with
        }
        val fields = state.inspect?.inputs.orEmpty()
        if (fields.isEmpty()) {
            card("Inputs") {
                text("Pick a local or community script with inputs to tweak its parameters live.", dim = true, size = 12.5f)
            }
            return@with
        }
        row(gap = 6f) {
            button("inputs_remote_run", "Run", "outline") {
                state.runCurrent(svc, allowRemoteFallback = false)
            }
        }
        scroll(id = "remote_inputs_scroll", height = null) {
            for (field in fields) {
                renderInputControl(this, field, state, svc)
            }
        }
    }

    fun renderProblemsPanel(
        ui: Ui,
        state: ScriptsUiState,
        svc: ConnectorClientServices,
        onJumpToCode: () -> Unit,
    ) = with(ui) {
        val local = state.selectedLocal
        val docId = state.editorDocId
        row(gap = 6f) {
            if (state.running) {
                button("prob_cancel_run", "Cancel", "danger") { svc.flowExecutor.cancelActive() }
            } else if (!state.needsConsent(svc) && (local != null || state.selectedRemote != null)) {
                button("prob_run_now", "Run", "outline") {
                    state.requestWorkspaceRun(svc)
                }
            }
            if (state.hasUnsavedEdits()) {
                button("prob_save_now", "Save", "outline") { state.requestWorkspaceSave() }
            }
        }
        if (local == null || docId == null) {
            card("Problems") {
                text("No local flow open.", dim = true, size = 12.5f)
            }
            return@with
        }
        val props = buildWorkspaceProps(state, local, docId, svc)
        nativeView("problems", "flow.problems", props = props, height = null) { name, data ->
            handleWorkspaceEvent(name, data, state, svc, onOpenCodeNode = onJumpToCode)
        }
    }

    fun renderReferencePanel(
        ui: Ui,
        state: ScriptsUiState,
    ) = with(ui) {
        nativeView("reference", "flow.reference", props = emptyMap(), height = null) { name, data ->
            val map = data as? Map<*, *>
            when (name) {
                "copy_code", "insert_code" -> {
                    val code = map?.get("code") as? String ?: return@nativeView
                    ClientCompat.copyToClipboard(code)
                    state.statusBanner = true to "Copied snippet to clipboard."
                }
            }
        }
    }

    private fun renderCodeLines(ui: Ui, source: String, errorLine: Int?, height: Float) {
        val lines = source.lines().take(200).mapIndexed { idx, line ->
            val num = idx + 1
            val marker = if (errorLine == num) "!" else " "
            val formatted = String.format(Locale.ROOT, "%3d%s %s", num, marker, line)
            LogLine(formatted, kind = if (errorLine == num) "error" else null)
        }
        ui.log("code_preview_${source.hashCode()}", lines, height = height)
    }
}
