package org.openschematic.connector.bukkit

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.bukkit.plugin.java.JavaPlugin
import org.openschematic.connector.bukkit.command.OscCommand
import org.openschematic.connector.bukkit.ipc.BukkitIpcBridge
import org.openschematic.connector.bukkit.worldedit.BukkitWorldEdit
import org.openschematic.connector.core.api.ApiResult
import org.openschematic.connector.core.api.OpenSchematicClient
import org.openschematic.connector.core.auth.PlayerTokenStore
import org.openschematic.connector.core.cache.SchematicCache
import org.openschematic.connector.core.flow.FlowRunLimits
import org.openschematic.connector.core.flow.ScriptExecutionMode
import org.openschematic.connector.core.flow.ServerAllowlistMode
import org.openschematic.connector.core.flow.ServerScriptService
import org.openschematic.connector.core.flow.ServerScriptSettings
import org.openschematic.connector.core.ipc.IpcProtocol
import org.openschematic.connector.core.update.ReleaseUpdater
import org.openschematic.connector.core.update.UpdateCheckResult
import org.openschematic.connector.core.update.UpdateLoader
import org.openschematic.connector.core.update.UpdateMode
import org.openschematic.connector.core.update.UpdateStageResult
import java.util.UUID

class OpenSchematicPlugin : JavaPlugin() {

    lateinit var ioScope: CoroutineScope
        private set
    lateinit var playerTokens: PlayerTokenStore
        private set
    lateinit var cache: SchematicCache
        private set
    lateinit var ipcBridge: BukkitIpcBridge
        private set
    lateinit var scripts: ServerScriptService
        private set
    private lateinit var oscCommand: OscCommand

    @Volatile var baseUrl: String = OpenSchematicClient.DEFAULT_BASE_URL
        private set
    @Volatile var trustAllCertificates: Boolean = false
        private set
    @Volatile var allowClipboardIpc: Boolean = true
        private set
    @Volatile var maxIpcBytes: Int = IpcProtocol.DEFAULT_MAX_TRANSFER_BYTES
        private set
    @Volatile var allowPerPlayerLogin: Boolean = true
        private set
    @Volatile var serverCredential: String = ""
        private set
    @Volatile var updateMode: UpdateMode = UpdateMode.NOTIFY
        private set
    @Volatile var checkUpdatesOnStartup: Boolean = true
        private set
    @Volatile var lastUpdateCheck: UpdateCheckResult? = null
        private set
    @Volatile var lastUpdateStage: UpdateStageResult? = null
        private set

    private val updater by lazy {
        ReleaseUpdater(userAgent = "OpenSchematicConnector-Paper/${description.version}")
    }

    override fun onEnable() {
        saveDefaultConfig()
        loadSettings()

        ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        playerTokens = PlayerTokenStore(dataFolder.toPath().resolve("player-tokens.json"))
        cache = SchematicCache()

        ipcBridge = BukkitIpcBridge(this)
        ipcBridge.register()

        scripts = ServerScriptService(dataFolder.toPath(), loadScriptSettings())
        // Probe once at startup; logs a single clear line (never retries per command or dumps stack traces).
        logger.info(scripts.initializeAtStartup())

        oscCommand = OscCommand(this)
        getCommand("openschematic")?.let { cmd ->
            cmd.setExecutor(oscCommand)
            cmd.tabCompleter = oscCommand
        }

        // Warm tag cache for tab completion
        ioScope.launch {
            val res = clientFor(null).listTags()
            if (res is ApiResult.Success) cache.putTags(res.value)
        }

        if (checkUpdatesOnStartup && updateMode != UpdateMode.OFF) {
            checkForUpdates(stageIfAvailable = updateMode == UpdateMode.AUTO) { summary ->
                if (lastUpdateCheck is UpdateCheckResult.UpdateAvailable || lastUpdateStage is UpdateStageResult.Staged) {
                    logger.info(summary)
                }
            }
        }

        val weState = if (BukkitWorldEdit.isAvailable()) "detected" else "not installed"
        logger.info("OpenSchematic Connector enabled (API: $baseUrl, WorldEdit: $weState)")
    }

    override fun onDisable() {
        if (::scripts.isInitialized) scripts.shutdown()
        if (::oscCommand.isInitialized) oscCommand.shutdown()
        if (::ipcBridge.isInitialized) ipcBridge.unregister()
        if (::ioScope.isInitialized) ioScope.cancel()
    }

    fun reloadPluginConfig() {
        reloadConfig()
        loadSettings()
        if (::scripts.isInitialized) scripts.updateSettings(loadScriptSettings())
        cache.clear()
        ipcBridge.reloadLimits()
    }

    private fun loadScriptSettings(): ServerScriptSettings = ServerScriptSettings(
        enabled = config.getBoolean("scripts.enabled", true),
        executionMode = ScriptExecutionMode.parse(config.getString("scripts.execution-mode")),
        allowlistMode = ServerAllowlistMode.parse(config.getString("scripts.allowlist-mode")),
        maxConcurrentRuns = config.getInt("scripts.max-concurrent-runs", 2).coerceIn(1, 16),
        cooldownSeconds = config.getLong("scripts.cooldown-seconds", 5L).coerceIn(0L, 300L),
        limits = FlowRunLimits(
            timeoutMs = config.getLong("scripts.timeout-ms", 8_000L).coerceIn(1_000L, 60_000L),
            maxMemoryMb = config.getInt("scripts.max-memory-mb", 128).coerceIn(32, 1024),
            maxOutputBytes = 8 * 1024 * 1024,
            maxBlocks = config.getInt("scripts.max-blocks", 500_000).coerceIn(1_000, 5_000_000),
            maxThreads = config.getInt("scripts.max-threads", 2).coerceIn(1, 8),
            javaGraceMarginMs = 1_500L,
        ),
    )

    fun clientFor(playerId: UUID?, tokenOverride: String? = null): OpenSchematicClient = OpenSchematicClient(
        baseUrl = baseUrl,
        tokenProvider = { tokenOverride ?: playerId?.let(playerTokens::get) },
        serverCredentialProvider = { serverCredential.ifBlank { null } },
        userAgent = "OpenSchematicConnector-Paper/${description.version}",
        trustAllCertificates = trustAllCertificates,
    )

    private fun loadSettings() {
        baseUrl = OpenSchematicClient.normalizeBaseUrl(
            config.getString("base-url") ?: OpenSchematicClient.DEFAULT_BASE_URL,
        )
        trustAllCertificates = config.getBoolean("trust-all-certificates", false)
        allowClipboardIpc = config.getBoolean("allow-clipboard-ipc", true)
        maxIpcBytes = config.getInt("max-ipc-bytes", IpcProtocol.DEFAULT_MAX_TRANSFER_BYTES)
            .coerceIn(64 * 1024, IpcProtocol.DEFAULT_MAX_TRANSFER_BYTES)
        allowPerPlayerLogin = config.getBoolean("allow-per-player-login", true)
        serverCredential = config.getString("server-credential")?.trim().orEmpty()
        updateMode = UpdateMode.fromWire(config.getString("updates.mode"))
        checkUpdatesOnStartup = config.getBoolean("updates.check-on-startup", true)
    }

    fun checkForUpdates(stageIfAvailable: Boolean = false, onDone: (String) -> Unit) {
        val currentVersion = description.version
        val loader = if (server.name.contains("spigot", ignoreCase = true) && !server.name.contains("paper", ignoreCase = true)) {
            UpdateLoader.SPIGOT
        } else {
            UpdateLoader.PAPER
        }
        val mcVersion = server.bukkitVersion.substringBefore('-')
        val effectiveMode = if (stageIfAvailable) UpdateMode.AUTO else if (updateMode == UpdateMode.OFF) UpdateMode.NOTIFY else updateMode

        ioScope.launch {
            val check = updater.checkForUpdate(
                currentVersion = currentVersion,
                loader = loader,
                minecraftVersion = mcVersion,
                mode = effectiveMode,
            )
            lastUpdateCheck = check
            val message = when (check) {
                UpdateCheckResult.Disabled -> "Update checks are disabled in config.yml."
                is UpdateCheckResult.UpToDate -> "OpenSchematic Connector $currentVersion is up to date."
                is UpdateCheckResult.NoCompatibleArtifact -> check.reason
                is UpdateCheckResult.Error -> check.message
                is UpdateCheckResult.UpdateAvailable -> {
                    if (stageIfAvailable) {
                        val jarName = runCatching {
                            java.io.File(OpenSchematicPlugin::class.java.protectionDomain.codeSource.location.toURI()).name
                        }.getOrNull()?.takeIf { it.endsWith(".jar") } ?: check.artifact.filename
                        val stage = updater.stageUpdate(
                            available = check,
                            stagingDir = server.updateFolderFile.toPath(),
                            targetFilename = jarName,
                            expectedJarEntry = "plugin.yml",
                            autoAppliedOnRestart = true,
                        )
                        lastUpdateStage = stage
                        when (stage) {
                            is UpdateStageResult.Staged ->
                                "Verified update v${stage.version} staged at plugins/update/${stage.stagedPath.fileName}. Restart the server to apply."
                            is UpdateStageResult.SkippedManagedLauncher ->
                                "Update v${check.latestVersion} available (${check.releaseUrl})."
                            is UpdateStageResult.Failed ->
                                "Update v${check.latestVersion} available, but staging failed: ${stage.message}"
                        }
                    } else {
                        "Update v${check.latestVersion} is available for $mcVersion (current: v$currentVersion): ${check.releaseUrl}"
                    }
                }
            }
            onDone(message)
        }
    }
}
