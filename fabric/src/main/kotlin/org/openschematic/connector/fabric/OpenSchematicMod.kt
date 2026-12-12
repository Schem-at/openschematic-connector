package org.openschematic.connector.fabric

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import net.fabricmc.api.EnvType
import net.fabricmc.api.ModInitializer
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents
import net.fabricmc.loader.api.FabricLoader
import net.minecraft.server.MinecraftServer
import org.openschematic.connector.core.api.OpenSchematicClient
import org.openschematic.connector.core.auth.PlayerTokenStore
import org.openschematic.connector.core.flow.FlowRunLimits
import org.openschematic.connector.core.flow.ScriptExecutionMode
import org.openschematic.connector.core.flow.ServerAllowlistMode
import org.openschematic.connector.core.flow.ServerScriptService
import org.openschematic.connector.core.flow.ServerScriptSettings
import org.openschematic.connector.core.ipc.IpcProtocol
import org.openschematic.connector.core.update.LauncherDetector
import org.openschematic.connector.core.update.ReleaseUpdater
import org.openschematic.connector.core.update.UpdateCheckResult
import org.openschematic.connector.core.update.UpdateLoader
import org.openschematic.connector.core.update.UpdateMode
import org.openschematic.connector.core.update.UpdateStageResult
import org.openschematic.connector.fabric.command.FabricServerCommand
import org.openschematic.connector.fabric.ipc.FabricServerIpc
import org.openschematic.connector.fabric.worldedit.FabricWorldEdit
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import java.util.Properties
import java.util.UUID

/**
 * Common + Fabric Server entrypoint for OpenSchematic Connector.
 * Runs on both dedicated Fabric servers and integrated singleplayer servers.
 */
class OpenSchematicMod : ModInitializer {

    companion object {
        const val MOD_ID = "openschematic_connector"
        lateinit var instance: OpenSchematicMod
            private set

        /** Returns the running Minecraft data version (e.g. 4671 for 1.21.11) across MC 1.21.8 – 26.3. */
        fun currentMinecraftDataVersion(): Int? = runCatching {
            val shared = Class.forName("net.minecraft.SharedConstants")
            val worldVer = shared.getMethod("getCurrentVersion").invoke(null) ?: return null
            val dv = worldVer.javaClass.methods
                .firstOrNull { it.name in setOf("dataVersion", "getDataVersion") && it.parameterCount == 0 }
                ?.invoke(worldVer) ?: return null
            val ver = dv.javaClass.methods
                .firstOrNull { it.name in setOf("version", "getVersion") && it.parameterCount == 0 }
                ?.invoke(dv)
            (ver as? Number)?.toInt()
        }.getOrNull()
    }

    val logger: Logger = LoggerFactory.getLogger(MOD_ID)
    val configDir: Path get() = FabricLoader.getInstance().configDir.resolve(MOD_ID)

    @Volatile var server: MinecraftServer? = null
        private set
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

    lateinit var playerTokens: PlayerTokenStore
        private set
    lateinit var scripts: ServerScriptService
        private set
    lateinit var ioScope: CoroutineScope
        private set

    @Volatile private var scriptSettings: ServerScriptSettings = ServerScriptSettings()

    override fun onInitialize() {
        instance = this
        Files.createDirectories(configDir)
        loadServerConfig()

        ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        playerTokens = PlayerTokenStore(configDir.resolve("server-player-tokens.json"))
        scripts = ServerScriptService(configDir, scriptSettings)

        FabricServerIpc.register(this)

        CommandRegistrationCallback.EVENT.register { dispatcher, _, _ ->
            FabricServerCommand.register(dispatcher, this)
        }

        ServerLifecycleEvents.SERVER_STARTING.register { srv ->
            this.server = srv
            logger.info(
                "OpenSchematic Connector server ready (API: {}, WorldEdit: {})",
                baseUrl,
                if (FabricWorldEdit.isAvailable()) "detected" else "not installed",
            )
            logger.info(scripts.initializeAtStartup())
            if (FabricLoader.getInstance().environmentType == EnvType.SERVER && updateMode != UpdateMode.OFF) {
                checkServerUpdates()
            }
        }

        ServerLifecycleEvents.SERVER_STOPPED.register {
            scripts.shutdown()
            FabricServerCommand.shutdown()
            this.server = null
        }
    }

    fun reloadConfig() {
        loadServerConfig()
        if (::scripts.isInitialized) scripts.updateSettings(scriptSettings)
        FabricServerIpc.reloadAndReannounce()
    }

    fun clientFor(playerId: UUID?, tokenOverride: String? = null): OpenSchematicClient = OpenSchematicClient(
        baseUrl = baseUrl,
        tokenProvider = { tokenOverride ?: playerId?.let(playerTokens::get) },
        serverCredentialProvider = { serverCredential.ifBlank { null } },
        userAgent = "OpenSchematicConnector-FabricServer/0.1.0",
        trustAllCertificates = trustAllCertificates,
    )

    private fun loadServerConfig() {
        val file = configDir.resolve("server.properties")
        if (!Files.isRegularFile(file)) {
            Files.writeString(
                file,
                """
                # OpenSchematic Connector (Fabric Server) Configuration
                base_url=https://openschematic.org
                trust_all_certificates=false
                allow_clipboard_ipc=true
                max_ipc_bytes=16777216
                allow_per_player_login=true
                # Optional registered server credential for per-player trust requests (/trust/<code>)
                server_credential=
                # Release update mode: off | notify | auto
                update_mode=notify
                # Sandboxed scripts (`/osc script ...`): curated mode runs nothing until an admin adds/allowlists a script
                scripts_enabled=true
                scripts_execution_mode=local
                scripts_allowlist_mode=curated
                scripts_max_concurrent=2
                scripts_cooldown_seconds=5
                scripts_timeout_ms=8000
                scripts_max_memory_mb=128
                scripts_max_blocks=500000
                scripts_max_threads=2
                """.trimIndent() + "\n",
            )
        }
        val props = Properties()
        runCatching { Files.newInputStream(file).use(props::load) }
        baseUrl = OpenSchematicClient.normalizeBaseUrl(
            props.getProperty("base_url") ?: OpenSchematicClient.defaultBaseUrl(),
        )
        trustAllCertificates = props.getProperty("trust_all_certificates")?.toBoolean() ?: false
        allowClipboardIpc = props.getProperty("allow_clipboard_ipc")?.toBoolean() ?: true
        maxIpcBytes = (props.getProperty("max_ipc_bytes")?.toIntOrNull() ?: IpcProtocol.DEFAULT_MAX_TRANSFER_BYTES)
            .coerceIn(64 * 1024, IpcProtocol.DEFAULT_MAX_TRANSFER_BYTES)
        allowPerPlayerLogin = props.getProperty("allow_per_player_login")?.toBoolean() ?: true
        serverCredential = props.getProperty("server_credential")?.trim().orEmpty()
        updateMode = UpdateMode.fromWire(props.getProperty("update_mode"))
        scriptSettings = ServerScriptSettings(
            enabled = props.getProperty("scripts_enabled")?.toBoolean() ?: true,
            executionMode = ScriptExecutionMode.parse(props.getProperty("scripts_execution_mode")),
            allowlistMode = ServerAllowlistMode.parse(props.getProperty("scripts_allowlist_mode")),
            maxConcurrentRuns = (props.getProperty("scripts_max_concurrent")?.toIntOrNull() ?: 2).coerceIn(1, 16),
            cooldownSeconds = (props.getProperty("scripts_cooldown_seconds")?.toLongOrNull() ?: 5L).coerceIn(0L, 300L),
            limits = FlowRunLimits(
                timeoutMs = (props.getProperty("scripts_timeout_ms")?.toLongOrNull() ?: 8_000L).coerceIn(1_000L, 60_000L),
                maxMemoryMb = (props.getProperty("scripts_max_memory_mb")?.toIntOrNull() ?: 128).coerceIn(32, 1024),
                maxOutputBytes = 8 * 1024 * 1024,
                maxBlocks = (props.getProperty("scripts_max_blocks")?.toIntOrNull() ?: 500_000).coerceIn(1_000, 5_000_000),
                maxThreads = (props.getProperty("scripts_max_threads")?.toIntOrNull() ?: 2).coerceIn(1, 8),
                javaGraceMarginMs = 1_500L,
            ),
        )
    }

    private fun checkServerUpdates() {
        val loader = FabricLoader.getInstance()
        val currentVersion = loader.getModContainer(MOD_ID).map { it.metadata.version.friendlyString }.orElse("0.1.0")
        val mcVersion = loader.getModContainer("minecraft").map { it.metadata.version.friendlyString }.orElse("")
        val managed = LauncherDetector.detect(loader.gameDir)
        val updater = ReleaseUpdater(userAgent = "OpenSchematicConnector-FabricServer/$currentVersion")

        ioScope.launch {
            when (val res = updater.checkForUpdate(currentVersion, UpdateLoader.FABRIC, mcVersion, updateMode, managed)) {
                is UpdateCheckResult.UpdateAvailable -> {
                    logger.info(
                        "OpenSchematic Connector v{} is available for Minecraft {} (current: v{}): {}",
                        res.latestVersion,
                        mcVersion,
                        res.currentVersion,
                        res.releaseUrl,
                    )
                    if (updateMode == UpdateMode.AUTO && managed == null) {
                        val stagingDir = loader.gameDir.resolve("mods").resolve(".openschematic-update")
                        when (val stage = updater.stageUpdate(res, stagingDir, expectedJarEntry = "fabric.mod.json", autoAppliedOnRestart = false)) {
                            is UpdateStageResult.Staged -> logger.info(
                                "Verified update v{} staged at {} (SHA-256: {}). Move it into mods/ and remove the old jar while the server is stopped.",
                                stage.version,
                                stage.stagedPath,
                                stage.sha256,
                            )
                            is UpdateStageResult.Failed -> logger.warn("Could not stage update: {}", stage.message)
                            is UpdateStageResult.SkippedManagedLauncher -> Unit
                        }
                    }
                }
                else -> Unit
            }
        }
    }
}
