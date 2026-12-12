package org.openschematic.connector.fabric.client.services

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import net.fabricmc.loader.api.FabricLoader
import net.minecraft.client.Minecraft
import org.openschematic.connector.core.api.ApiResult
import org.openschematic.connector.core.api.DeviceCodeResponse
import org.openschematic.connector.core.api.DeviceTokenPollResult
import org.openschematic.connector.core.api.DownloadFormat
import org.openschematic.connector.core.api.MeResponse
import org.openschematic.connector.core.api.OpenSchematicClient
import org.openschematic.connector.core.api.Schematic
import org.openschematic.connector.core.api.TagInfo
import org.openschematic.connector.core.api.UploadRequest
import org.openschematic.connector.core.auth.ClientConfig
import org.openschematic.connector.core.auth.LocalConfigStore
import org.openschematic.connector.core.cache.SchematicCache
import org.openschematic.connector.core.flow.BundledFlowRunner
import org.openschematic.connector.core.flow.FlowExecutorService
import org.openschematic.connector.core.flow.FlowRunnerLocator
import org.openschematic.connector.core.flow.FlowTrustStore
import org.openschematic.connector.core.flow.LocalScriptWorkspace
import org.openschematic.connector.core.routing.SchematicRef
import org.openschematic.connector.core.routing.TargetDestination
import org.openschematic.connector.core.update.LauncherDetector
import org.openschematic.connector.core.update.ReleaseUpdater
import org.openschematic.connector.core.update.UpdateCheckResult
import org.openschematic.connector.core.update.UpdateLoader
import org.openschematic.connector.core.update.UpdateMode
import org.openschematic.connector.core.update.UpdateStageResult
import org.openschematic.connector.fabric.OpenSchematicMod
import org.openschematic.connector.fabric.client.compat.ClientCompat
import org.openschematic.connector.fabric.client.integration.ExportSource
import org.openschematic.connector.fabric.client.integration.ExportSourceKind
import org.openschematic.connector.fabric.client.integration.LitematicaBridge
import org.openschematic.connector.fabric.client.integration.LitematicaBridgeLoader
import org.openschematic.connector.fabric.client.integration.LocalFileStore
import org.openschematic.connector.fabric.client.ipc.ClientIpc
import org.openschematic.connector.fabric.client.preview.MinecraftPreviewService
import org.openschematic.connector.fabric.client.preview.PanelLibNativeImageTransport
import org.openschematic.connector.fabric.client.ui.OpenSchematicPanels
import org.slf4j.LoggerFactory

/**
 * Central state & service container for the Fabric client connector.
 */
class ConnectorClientServices {

    private val logger = LoggerFactory.getLogger("openschematic-client")
    val ioScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val configDir = FabricLoader.getInstance().configDir.resolve(OpenSchematicMod.MOD_ID)
    val configStore: LocalConfigStore = LocalConfigStore(configDir)
    val flowTrust: FlowTrustStore = FlowTrustStore(configDir.resolve("flow-trust.json"))
    val bundledFlowRunner: BundledFlowRunner = BundledFlowRunner(dataDir = configDir)
    val flowExecutor: FlowExecutorService = FlowExecutorService(bundledFlowRunner)
    val scriptWorkspace: LocalScriptWorkspace = LocalScriptWorkspace(
        FabricLoader.getInstance().gameDir.resolve("openschematic").resolve("scripts"),
    )
    val cache: SchematicCache = SchematicCache()
    val litematica: LitematicaBridge? = LitematicaBridgeLoader.tryCreate()
    val localFiles: LocalFileStore = LocalFileStore(
        extraRoots = { listOfNotNull(litematica?.schematicsDirectory()?.parent) },
    )

    @Volatile
    var api: OpenSchematicClient = buildApi(configStore.config())
        private set

    val previews: PreviewTextureCache = PreviewTextureCache(ioScope) { url ->
        when (val res = api.downloadPreviewBytes(url)) {
            is ApiResult.Success -> res.value
            is ApiResult.Failure -> null
        }
    }

    val flowPreview: MinecraftPreviewService = MinecraftPreviewService(
        runOnClient = ::runOnClient,
        nativeTransport = PanelLibNativeImageTransport(
            apiSupplier = { OpenSchematicPanels.currentApi() },
            runOnClient = ::runOnClient,
        ),
    )

    // Account state
    @Volatile var me: MeResponse? = null
    @Volatile var authChecking: Boolean = false
    @Volatile var authError: String? = null
    @Volatile var activeDeviceCode: DeviceCodeResponse? = null
    @Volatile var deviceStatus: String? = null
    private var deviceLoginJob: Job? = null

    // Shared tag catalog
    @Volatile var tags: List<TagInfo> = emptyList()
    @Volatile var tagsLoading: Boolean = false

    // Release update status
    val modVersion: String = FabricLoader.getInstance()
        .getModContainer(OpenSchematicMod.MOD_ID)
        .map { it.metadata.version.friendlyString }
        .orElse("0.1.0")
    val minecraftVersion: String = FabricLoader.getInstance()
        .getModContainer("minecraft")
        .map { it.metadata.version.friendlyString }
        .orElse("")
    val managedLauncher: String? = LauncherDetector.detect(FabricLoader.getInstance().gameDir)
    private val releaseUpdater: ReleaseUpdater = run {
        val devManifest = if (FabricLoader.getInstance().isDevelopmentEnvironment) {
            System.getProperty("openschematic.devUpdateManifestUrl")?.trim()?.takeIf { it.startsWith("http://127.0.0.1:") }
        } else {
            null
        }
        if (devManifest != null) {
            ReleaseUpdater(
                manifestUrl = devManifest,
                userAgent = "OpenSchematicConnector-FabricClient/$modVersion",
                allowInsecureTestUrls = true,
            )
        } else {
            ReleaseUpdater(userAgent = "OpenSchematicConnector-FabricClient/$modVersion")
        }
    }
    @Volatile var updateChecking: Boolean = false
    @Volatile var updateCheck: UpdateCheckResult? = null
    @Volatile var updateStage: UpdateStageResult? = null
    @Volatile var updateNotice: String? = null

    val isSignedIn: Boolean get() = configStore.hasToken()
    val config: ClientConfig get() = configStore.config()

    private val initialized = java.util.concurrent.atomic.AtomicBoolean(false)

    fun init() {
        if (!initialized.compareAndSet(false, true)) return
        ioScope.launch {
            val avail = bundledFlowRunner.probeOnce()
            when (avail) {
                is BundledFlowRunner.Availability.Ready -> {
                    logger.info(
                        "Local script runner ready (v{}, rev {})",
                        avail.versionInfo.runnerVersion,
                        avail.versionInfo.flowEngineRev,
                    )
                    runCatching {
                        scriptWorkspace.ensureInitialized(
                            runner = flowExecutor.processOrNull(),
                            specVersion = avail.versionInfo.flowEngineRev,
                        )
                    }
                }
                is BundledFlowRunner.Availability.Unavailable -> {
                    logger.info(avail.consoleMessage)
                    runCatching { scriptWorkspace.ensureInitialized(runner = null) }
                }
            }
        }
        refreshTags()
        if (configStore.hasToken()) {
            refreshMe()
        }
        val mode = UpdateMode.fromWire(config.updateMode)
        if (mode != UpdateMode.OFF) {
            checkForUpdates(autoStageIfAllowed = mode == UpdateMode.AUTO)
        }
    }

    fun checkForUpdates(
        autoStageIfAllowed: Boolean = false,
        onDone: ((UpdateCheckResult) -> Unit)? = null,
    ) {
        if (updateChecking) return
        val mode = UpdateMode.fromWire(config.updateMode)
        val effectiveMode = if (mode == UpdateMode.OFF && onDone != null) UpdateMode.NOTIFY else mode
        if (effectiveMode == UpdateMode.OFF) {
            updateCheck = UpdateCheckResult.Disabled
            updateNotice = "Update checks are turned off."
            onDone?.invoke(UpdateCheckResult.Disabled)
            return
        }
        updateChecking = true
        updateNotice = "Checking GitHub releases…"
        ioScope.launch {
            val res = releaseUpdater.checkForUpdate(
                currentVersion = modVersion,
                loader = UpdateLoader.FABRIC,
                minecraftVersion = minecraftVersion,
                mode = effectiveMode,
                managedLauncher = managedLauncher,
            )
            var staged: UpdateStageResult? = null
            if (res is UpdateCheckResult.UpdateAvailable && autoStageIfAllowed && managedLauncher == null) {
                val stagingDir = FabricLoader.getInstance().gameDir.resolve("mods").resolve(".openschematic-update")
                staged = releaseUpdater.stageUpdate(
                    available = res,
                    stagingDir = stagingDir,
                    expectedJarEntry = "fabric.mod.json",
                    autoAppliedOnRestart = false,
                )
            }
            runOnClient {
                updateChecking = false
                updateCheck = res
                if (staged != null) updateStage = staged
                updateNotice = when (res) {
                    UpdateCheckResult.Disabled -> "Update checks are turned off."
                    is UpdateCheckResult.UpToDate -> "Up to date (v${res.currentVersion})."
                    is UpdateCheckResult.NoCompatibleArtifact -> res.reason
                    is UpdateCheckResult.Error -> res.message
                    is UpdateCheckResult.UpdateAvailable -> when (staged) {
                        is UpdateStageResult.Staged ->
                            "Verified v${staged.version} staged in mods/.openschematic-update/${staged.stagedPath.fileName}."
                        is UpdateStageResult.Failed ->
                            "Update v${res.latestVersion} available (staging failed: ${staged.message})"
                        else -> if (res.managedLauncher != null) {
                            "Update v${res.latestVersion} available — update via ${res.managedLauncher}."
                        } else {
                            "Update v${res.latestVersion} available for Minecraft $minecraftVersion."
                        }
                    }
                }
                onDone?.invoke(res)
            }
        }
    }

    fun stageAvailableUpdate(onDone: ((UpdateStageResult) -> Unit)? = null) {
        val avail = updateCheck as? UpdateCheckResult.UpdateAvailable ?: return
        updateNotice = "Downloading & verifying v${avail.latestVersion}…"
        ioScope.launch {
            val stagingDir = FabricLoader.getInstance().gameDir.resolve("mods").resolve(".openschematic-update")
            val stage = releaseUpdater.stageUpdate(
                available = avail,
                stagingDir = stagingDir,
                expectedJarEntry = "fabric.mod.json",
                autoAppliedOnRestart = false,
            )
            runOnClient {
                updateStage = stage
                updateNotice = when (stage) {
                    is UpdateStageResult.Staged ->
                        "Verified v${stage.version} saved to mods/.openschematic-update/${stage.stagedPath.fileName}."
                    is UpdateStageResult.SkippedManagedLauncher ->
                        "Managed by ${stage.launcherName} — update through your launcher."
                    is UpdateStageResult.Failed -> "Update failed: ${stage.message}"
                }
                onDone?.invoke(stage)
            }
        }
    }

    fun shutdown() {
        deviceLoginJob?.cancel()
        flowExecutor.shutdown()
        previews.clear()
        ioScope.cancel()
    }

    fun updateConfig(transform: (ClientConfig) -> ClientConfig) {
        val before = configStore.config()
        val after = configStore.updateConfig(transform)
        if (before.baseUrl != after.baseUrl || before.trustAllCertificates != after.trustAllCertificates) {
            api = buildApi(after)
            cache.clear()
            previews.clear()
            me = null
            authError = null
            cancelDeviceLogin()
            refreshTags()
            if (configStore.hasToken(after.baseUrl)) {
                refreshMe()
            }
        }
    }

    fun refreshTags(force: Boolean = false) {
        if (tagsLoading) return
        if (!force) {
            cache.getTags()?.let {
                tags = it
                return
            }
        }
        tagsLoading = true
        ioScope.launch {
            val res = api.listTags()
            runOnClient {
                tagsLoading = false
                if (res is ApiResult.Success) {
                    tags = res.value
                    cache.putTags(res.value)
                }
            }
        }
    }

    fun refreshMe(onDone: ((Boolean, String?) -> Unit)? = null) {
        if (!configStore.hasToken()) {
            me = null
            authError = null
            onDone?.invoke(false, "Not signed in.")
            return
        }
        authChecking = true
        authError = null
        ioScope.launch {
            val res = api.me()
            runOnClient {
                authChecking = false
                when (res) {
                    is ApiResult.Success -> {
                        me = res.value
                        authError = null
                        onDone?.invoke(true, null)
                    }
                    is ApiResult.Failure -> {
                        me = null
                        authError = res.error.message
                        onDone?.invoke(false, res.error.message)
                    }
                }
            }
        }
    }

    fun saveManualToken(token: String, onDone: (Boolean, String) -> Unit) {
        val clean = token.trim()
        if (clean.isEmpty()) {
            onDone(false, "Token cannot be empty.")
            return
        }
        configStore.setToken(clean)
        refreshMe { ok, err ->
            if (ok) {
                val name = me?.player?.name ?: "your account"
                onDone(true, "Signed in as $name.")
            } else {
                configStore.setToken(null)
                onDone(false, err ?: "Token was rejected by server.")
            }
        }
    }

    fun signOut() {
        cancelDeviceLogin()
        configStore.setToken(null)
        me = null
        authError = null
    }

    fun startDeviceLogin(onComplete: ((Boolean, String) -> Unit)? = null) {
        cancelDeviceLogin()
        deviceStatus = "Requesting login code…"
        authError = null
        deviceLoginJob = ioScope.launch {
            when (val started = api.startDeviceLogin("OpenSchematic Fabric Client")) {
                is ApiResult.Failure -> runOnClient {
                    deviceStatus = null
                    authError = started.error.message
                    onComplete?.invoke(false, started.error.message)
                }
                is ApiResult.Success -> {
                    val code = started.value
                    runOnClient {
                        activeDeviceCode = code
                        deviceStatus = "Waiting for browser approval…"
                    }
                    var intervalSec = code.interval.coerceAtLeast(2)
                    val deadlineMs = System.currentTimeMillis() + code.expiresIn * 1000L
                    while (System.currentTimeMillis() < deadlineMs) {
                        delay(intervalSec * 1000L)
                        when (val poll = api.pollDeviceToken(code.deviceCode)) {
                            is ApiResult.Failure -> {
                                runOnClient {
                                    activeDeviceCode = null
                                    deviceStatus = null
                                    authError = poll.error.message
                                    onComplete?.invoke(false, poll.error.message)
                                }
                                return@launch
                            }
                            is ApiResult.Success -> when (val state = poll.value) {
                                DeviceTokenPollResult.Pending -> continue
                                is DeviceTokenPollResult.SlowDown -> intervalSec = state.intervalSeconds
                                DeviceTokenPollResult.Expired -> {
                                    runOnClient {
                                        activeDeviceCode = null
                                        deviceStatus = "Code expired. Start sign-in again."
                                        onComplete?.invoke(false, "Login code expired.")
                                    }
                                    return@launch
                                }
                                DeviceTokenPollResult.Denied -> {
                                    runOnClient {
                                        activeDeviceCode = null
                                        deviceStatus = "Sign-in was denied."
                                        onComplete?.invoke(false, "Sign-in denied.")
                                    }
                                    return@launch
                                }
                                is DeviceTokenPollResult.Authorized -> {
                                    configStore.setToken(state.token)
                                    runOnClient {
                                        activeDeviceCode = null
                                        deviceStatus = "Signed in!"
                                        refreshMe()
                                        val who = state.player?.name ?: "your account"
                                        ClientCompat.chatSuccess("Signed in to OpenSchematic as $who.")
                                        onComplete?.invoke(true, "Signed in as $who.")
                                    }
                                    return@launch
                                }
                            }
                        }
                    }
                    runOnClient {
                        activeDeviceCode = null
                        deviceStatus = "Sign-in timed out."
                        onComplete?.invoke(false, "Sign-in timed out.")
                    }
                }
            }
        }
        deviceLoginJob?.invokeOnCompletion { cause ->
            if (cause != null && cause !is CancellationException) {
                logger.warn("Device login failed: {}", cause.message)
            }
        }
    }

    fun cancelDeviceLogin() {
        deviceLoginJob?.cancel()
        deviceLoginJob = null
        activeDeviceCode = null
        deviceStatus = null
    }

    // ------------------------------------------------------------------ download & load routing

    fun resolveDestination(override: TargetDestination?): TargetDestination {
        val chosen = override ?: TargetDestination.fromWire(config.preferredDestination)
        if (chosen != TargetDestination.AUTO) return chosen
        val srv = ClientIpc.serverInfo
        return when {
            srv != null && !srv.isLocalIntegrated && ClientIpc.canLoadToWorldEdit() -> TargetDestination.WORLDEDIT_SERVER
            litematica != null -> TargetDestination.LITEMATICA
            ClientIpc.canLoadToWorldEdit() -> TargetDestination.WORLDEDIT_LOCAL
            else -> TargetDestination.FILE
        }
    }

    fun downloadAndLoad(
        schematicId: String,
        displayName: String = schematicId,
        destinationOverride: TargetDestination? = null,
        formatOverride: String? = null,
        onStatus: (Boolean, String) -> Unit,
    ) {
        val destination = resolveDestination(destinationOverride)
        val requestedFormat = formatOverride ?: when (destination) {
            TargetDestination.LITEMATICA -> DownloadFormat.LITEMATIC
            TargetDestination.WORLDEDIT_SERVER, TargetDestination.WORLDEDIT_LOCAL -> DownloadFormat.SCHEMATIC
            else -> null
        }

        ioScope.launch {
            val res = api.downloadSchematic(schematicId, requestedFormat)
            when (res) {
                is ApiResult.Failure -> runOnClient { onStatus(false, res.error.message) }
                is ApiResult.Success -> {
                    val downloaded = res.value
                    when (destination) {
                        TargetDestination.LITEMATICA -> {
                            val bridge = litematica
                            if (bridge == null) {
                                saveToLocalFile(downloaded.fileName, downloaded.bytes) { ok, msg ->
                                    onStatus(ok, if (ok) "Litematica not installed; $msg" else msg)
                                }
                            } else {
                                bridge.saveAndLoad(
                                    bytes = downloaded.bytes,
                                    fileName = downloaded.fileName,
                                    placementName = displayName,
                                    autoPlace = config.autoPlaceLitematica,
                                    onResult = onStatus,
                                )
                            }
                        }
                        TargetDestination.WORLDEDIT_SERVER, TargetDestination.WORLDEDIT_LOCAL -> {
                            if (!ClientIpc.canLoadToWorldEdit()) {
                                runOnClient {
                                    onStatus(false, "WorldEdit IPC is not available on this server/world.")
                                }
                            } else {
                                ClientIpc.sendClipboardToServer(downloaded.fileName, downloaded.bytes, onStatus)
                            }
                        }
                        else -> saveToLocalFile(downloaded.fileName, downloaded.bytes, onStatus)
                    }
                }
            }
        }
    }

    private fun saveToLocalFile(fileName: String, bytes: ByteArray, onStatus: (Boolean, String) -> Unit) {
        ioScope.launch {
            val saved = runCatching { localFiles.saveFile(fileName, bytes) }
            runOnClient {
                saved.fold(
                    onSuccess = { path -> onStatus(true, "Saved to ${path.fileName}") },
                    onFailure = { err -> onStatus(false, "Could not save file: ${err.message}") },
                )
            }
        }
    }

    // ------------------------------------------------------------------ export & upload

    fun listExportSources(): List<ExportSource> {
        val list = mutableListOf<ExportSource>()
        if (ClientIpc.canExportFromWorldEdit()) {
            val where = if (ClientIpc.serverInfo?.isLocalIntegrated == true) "Local" else "Server"
            list += ExportSource(
                id = "worldedit:clipboard",
                label = "WorldEdit Clipboard ($where)",
                kind = ExportSourceKind.WORLDEDIT_CLIPBOARD,
                suggestedName = "worldedit-build",
                fileExtension = ".schem",
            )
        }
        litematica?.let { list += it.listExportSources() }
        list += localFiles.listExportSources()
        return list
    }

    fun exportAndUpload(
        source: ExportSource,
        name: String,
        kind: String,
        description: String?,
        visibility: String,
        tags: List<String>,
        onProgress: (String) -> Unit,
        onDone: (ApiResult<Schematic>) -> Unit,
    ) {
        fun uploadBytes(bytes: ByteArray, ext: String) {
            onProgress("Uploading \"${name.trim()}\"…")
            val fileName = SchematicRef.sanitizeFileName(name) + ext
            ioScope.launch {
                val res = api.uploadSchematic(
                    UploadRequest(
                        fileName = fileName,
                        bytes = bytes,
                        name = name.trim(),
                        kind = kind,
                        description = description?.trim()?.ifEmpty { null },
                        visibility = visibility,
                        tags = tags,
                    ),
                )
                runOnClient { onDone(res) }
            }
        }

        when (source.kind) {
            ExportSourceKind.WORLDEDIT_CLIPBOARD -> {
                onProgress("Fetching WorldEdit clipboard…")
                ClientIpc.requestClipboardFromServer { bytes, _, err ->
                    if (bytes == null || err != null) {
                        onDone(ApiResult.Failure(org.openschematic.connector.core.api.ApiError.Validation(err ?: "WorldEdit clipboard is empty.")))
                    } else {
                        uploadBytes(bytes, ".schem")
                    }
                }
            }
            ExportSourceKind.LITEMATICA_PLACEMENT, ExportSourceKind.LITEMATICA_SELECTION -> {
                val bridge = litematica
                if (bridge == null) {
                    onDone(ApiResult.Failure(org.openschematic.connector.core.api.ApiError.Validation("Litematica is not installed.")))
                    return
                }
                onProgress("Exporting from Litematica…")
                bridge.exportToBytes(source) { bytes, err ->
                    if (bytes == null || err != null) {
                        onDone(ApiResult.Failure(org.openschematic.connector.core.api.ApiError.Validation(err ?: "Litematica export failed.")))
                    } else {
                        uploadBytes(bytes, ".litematic")
                    }
                }
            }
            ExportSourceKind.LOCAL_FILE -> {
                onProgress("Reading local file…")
                ioScope.launch {
                    val read = runCatching { localFiles.readExportSource(source) }
                    runOnClient {
                        read.fold(
                            onSuccess = { bytes -> uploadBytes(bytes, source.fileExtension) },
                            onFailure = { e ->
                                onDone(
                                    ApiResult.Failure(
                                        org.openschematic.connector.core.api.ApiError.Validation("Could not read file: ${e.message}"),
                                    ),
                                )
                            },
                        )
                    }
                }
            }
        }
    }

    /**
     * Delivers a script's generated schematic bytes strictly to a safe preview destination:
     * Litematica placement (updated in place), WorldEdit clipboard (via IPC), or saved file.
     * Never writes world blocks directly.
     */
    fun deliverScriptOutput(
        scriptKey: String,
        scriptName: String,
        bytes: ByteArray,
        format: org.openschematic.connector.core.flow.FlowSchematicFormat,
        destinationOverride: TargetDestination? = null,
        onDone: (Boolean, String) -> Unit,
    ) {
        val dest = destinationOverride ?: when {
            litematica != null && format == org.openschematic.connector.core.flow.FlowSchematicFormat.LITEMATIC ->
                TargetDestination.LITEMATICA
            ClientIpc.canLoadToWorldEdit() && format == org.openschematic.connector.core.flow.FlowSchematicFormat.SCHEM ->
                TargetDestination.WORLDEDIT_SERVER
            else -> TargetDestination.FILE
        }
        val safeFile = SchematicRef.sanitizeFileName(scriptName) + format.extension
        when (dest) {
            TargetDestination.LITEMATICA -> {
                val bridge = litematica
                if (bridge != null && format == org.openschematic.connector.core.flow.FlowSchematicFormat.LITEMATIC) {
                    bridge.updateScriptPlacement(scriptKey, bytes, safeFile, scriptName, onDone)
                } else {
                    saveScriptFile(bytes, safeFile, onDone)
                }
            }
            TargetDestination.WORLDEDIT_SERVER -> {
                if (ClientIpc.canLoadToWorldEdit()) {
                    ClientIpc.sendClipboardToServer(safeFile, bytes) { ok, msg ->
                        runOnClient { onDone(ok, msg) }
                    }
                } else {
                    saveScriptFile(bytes, safeFile, onDone)
                }
            }
            else -> saveScriptFile(bytes, safeFile, onDone)
        }
    }

    private fun saveScriptFile(bytes: ByteArray, fileName: String, onDone: (Boolean, String) -> Unit) {
        ioScope.launch {
            val saved = runCatching { localFiles.saveFile(fileName, bytes) }
            runOnClient {
                saved.fold(
                    onSuccess = { path -> onDone(true, "Saved script output to ${path.fileName}.") },
                    onFailure = { e -> onDone(false, "Could not save script output: ${e.message}") },
                )
            }
        }
    }

    fun openPathInOs(path: java.nio.file.Path): Boolean = runCatching {
        val os = System.getProperty("os.name", "").lowercase()
        val abs = path.toAbsolutePath().normalize().toString()
        val cmd = when {
            os.contains("mac") -> listOf("open", abs)
            os.contains("win") -> listOf("cmd", "/c", "start", "", abs)
            else -> listOf("xdg-open", abs)
        }
        ProcessBuilder(cmd).start()
        true
    }.getOrDefault(false)

    private fun buildApi(cfg: ClientConfig): OpenSchematicClient = OpenSchematicClient(
        baseUrl = cfg.baseUrl,
        tokenProvider = { configStore.tokenFor(cfg.baseUrl) },
        userAgent = "OpenSchematicConnector-FabricClient/0.1.0",
        trustAllCertificates = cfg.trustAllCertificates,
    )

    fun runOnClient(block: () -> Unit) {
        val mc = Minecraft.getInstance()
        if (mc.isSameThread) block() else mc.execute(block)
    }
}
