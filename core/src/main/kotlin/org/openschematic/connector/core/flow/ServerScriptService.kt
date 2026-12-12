package org.openschematic.connector.core.flow

import com.google.gson.GsonBuilder
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicLong

enum class ServerAllowlistMode {
    /** Only scripts in the server's `scripts/` folder or explicitly allowlisted flow IDs/hashes may run. */
    CURATED,

    /** Allowlisted scripts plus any public openschematic.org script (requires `openschematic.script.run.site`). */
    PUBLIC,

    /** Allows custom/private scripts as well (requires explicit `openschematic.script.run.custom`). */
    ANY;

    companion object {
        fun parse(raw: String?): ServerAllowlistMode = when (raw?.trim()?.lowercase()) {
            "public" -> PUBLIC
            "any" -> ANY
            else -> CURATED
        }
    }
}

enum class ScriptExecutionMode {
    LOCAL,
    REMOTE,
    DISABLED;

    companion object {
        fun parse(raw: String?): ScriptExecutionMode = when (raw?.trim()?.lowercase()) {
            "remote" -> REMOTE
            "disabled", "off", "false" -> DISABLED
            else -> LOCAL
        }
    }
}

data class ServerScriptSettings(
    val enabled: Boolean = true,
    val executionMode: ScriptExecutionMode = ScriptExecutionMode.LOCAL,
    val allowlistMode: ServerAllowlistMode = ServerAllowlistMode.CURATED,
    val maxConcurrentRuns: Int = 2,
    val cooldownSeconds: Long = 5L,
    val limits: FlowRunLimits = FlowRunLimits.SERVER_DEFAULT,
)

data class AllowlistEntry(
    val flowId: String,
    val sha256: String? = null,
    val addedBy: String? = null,
)

/**
 * Persistent server-side allowlist (`<dataDir>/script-allowlist.json`).
 * Empty by default: on a fresh install with `CURATED` mode and an empty `scripts/` folder,
 * no scripts can run until an admin explicitly places or allowlists one.
 */
class ServerScriptAllowlist(private val storagePath: Path) {
    private val gson = GsonBuilder().setPrettyPrinting().create()
    private val entries = LinkedHashMap<String, AllowlistEntry>()

    init {
        load()
    }

    @Synchronized
    fun isAllowed(flowId: String, documentSha256: String? = null): Boolean {
        val entry = entries[flowId.trim()] ?: return false
        if (entry.sha256.isNullOrBlank()) return true
        return documentSha256 != null && entry.sha256.equals(documentSha256.trim(), ignoreCase = true)
    }

    @Synchronized
    fun allow(flowId: String, sha256: String? = null, addedBy: String? = null) {
        val id = flowId.trim()
        require(id.isNotEmpty()) { "flowId must not be blank" }
        entries[id] = AllowlistEntry(id, sha256?.trim()?.lowercase()?.ifEmpty { null }, addedBy)
        save()
    }

    @Synchronized
    fun revoke(flowId: String): Boolean {
        val removed = entries.remove(flowId.trim()) != null
        if (removed) save()
        return removed
    }

    @Synchronized
    fun list(): List<AllowlistEntry> = entries.values.toList()

    @Synchronized
    fun isEmpty(): Boolean = entries.isEmpty()

    @Synchronized
    private fun load() {
        entries.clear()
        if (!Files.isRegularFile(storagePath)) return
        runCatching {
            val root = JsonParser.parseString(Files.readString(storagePath, StandardCharsets.UTF_8)).asJsonObject
            val map = root.getAsJsonObject("allowlist") ?: return
            for ((k, v) in map.entrySet()) {
                if (!v.isJsonObject) continue
                val o = v.asJsonObject
                entries[k.trim()] = AllowlistEntry(
                    flowId = k.trim(),
                    sha256 = o.get("sha256")?.takeIf { !it.isJsonNull }?.asString,
                    addedBy = o.get("addedBy")?.takeIf { !it.isJsonNull }?.asString,
                )
            }
        }
    }

    @Synchronized
    private fun save() {
        storagePath.parent?.let { Files.createDirectories(it) }
        val inner = JsonObject()
        for ((k, e) in entries) {
            inner.add(
                k,
                JsonObject().apply {
                    e.sha256?.let { addProperty("sha256", it) }
                    e.addedBy?.let { addProperty("addedBy", it) }
                },
            )
        }
        val root = JsonObject().apply { add("allowlist", inner) }
        Files.writeString(storagePath, gson.toJson(root), StandardCharsets.UTF_8)
    }
}

/**
 * Coordinates safe multi-player script execution on Paper/Spigot and Fabric servers:
 * - Probes `flow-runner` ONCE at startup via [BundledFlowRunner] (no per-command retries or stack traces)
 * - Enforces allowlist, concurrency semaphore, per-player cooldown, and per-player active-run cancellation
 * - Never touches Minecraft world blocks (outputs `.schem` bytes for WorldEdit clipboard / file only)
 */
class ServerScriptService(
    val dataDir: Path,
    @Volatile var settings: ServerScriptSettings = ServerScriptSettings(),
    private val bundledRunner: BundledFlowRunner = BundledFlowRunner(dataDir),
) {
    val workspace: LocalScriptWorkspace = LocalScriptWorkspace(dataDir.resolve("scripts"))
    val allowlist: ServerScriptAllowlist = ServerScriptAllowlist(dataDir.resolve("script-allowlist.json"))

    private val runSeq = AtomicLong(0L)
    private var concurrency = Semaphore(settings.maxConcurrentRuns.coerceAtLeast(1), true)
    private val activeByPlayer = ConcurrentHashMap<UUID, FlowRunHandle>()
    private val lastRunAtMs = ConcurrentHashMap<UUID, Long>()

    /**
     * Probes local `flow-runner` ONCE at server start.
     * Returns a single concise console log line (never throws, never emits stack traces).
     */
    fun initializeAtStartup(): String {
        if (!settings.enabled || settings.executionMode == ScriptExecutionMode.DISABLED) {
            return "Scripts disabled by configuration."
        }
        if (settings.executionMode == ScriptExecutionMode.REMOTE) {
            return "Scripts configured for remote execution on openschematic.org (allowlist mode: ${settings.allowlistMode.name.lowercase()})."
        }
        return when (val avail = bundledRunner.probeOnce()) {
            is BundledFlowRunner.Availability.Ready -> {
                val localCount = workspace.listScripts().size
                val allowCount = allowlist.list().size
                "Scripts ready (runner v${avail.versionInfo.runnerVersion}, local: $localCount, allowlisted: $allowCount, mode: ${settings.allowlistMode.name.lowercase()})."
            }
            is BundledFlowRunner.Availability.Unavailable -> avail.consoleMessage
        }
    }

    fun updateSettings(next: ServerScriptSettings) {
        val oldMax = settings.maxConcurrentRuns
        settings = next
        if (next.maxConcurrentRuns != oldMax) {
            concurrency = Semaphore(next.maxConcurrentRuns.coerceAtLeast(1), true)
        }
    }

    fun availability(): BundledFlowRunner.Availability = bundledRunner.currentAvailability()

    /**
     * Checks whether a player is allowed to run a given script under current policy and permissions.
     * Returns null if permitted, or a clear player-facing refusal message otherwise.
     */
    fun checkPermissionAndPolicy(
        isServerLocal: Boolean,
        remoteFlowId: String?,
        remoteVisibility: String?,
        documentSha256: String,
        canRunCurated: Boolean,
        canRunSite: Boolean,
        canRunCustom: Boolean,
    ): String? {
        if (!settings.enabled || settings.executionMode == ScriptExecutionMode.DISABLED) {
            return "Scripts are disabled on this server."
        }
        if (isServerLocal) {
            return if (canRunCurated) null else "You do not have permission to run server scripts."
        }
        val flowId = remoteFlowId ?: return if (canRunCustom && settings.allowlistMode == ServerAllowlistMode.ANY) {
            null
        } else {
            "Custom scripts are not permitted on this server."
        }

        if (allowlist.isAllowed(flowId, documentSha256)) {
            return if (canRunCurated) null else "You do not have permission to run scripts."
        }

        return when (settings.allowlistMode) {
            ServerAllowlistMode.CURATED ->
                "Script '$flowId' is not on this server's allowlist. Ask an admin to run /osc script allow $flowId."
            ServerAllowlistMode.PUBLIC -> {
                if (remoteVisibility != "public") {
                    "Only public or allowlisted scripts can run on this server."
                } else if (!canRunSite) {
                    "You need openschematic.script.run.site permission to run non-allowlisted site scripts."
                } else {
                    null
                }
            }
            ServerAllowlistMode.ANY -> {
                if (remoteVisibility == "public" && canRunSite) null
                else if (canRunCustom) null
                else "You need openschematic.script.run.custom permission to run custom scripts."
            }
        }
    }

    /**
     * Submits a local-runner execution for [playerId], enforcing startup availability, cooldown,
     * concurrency limit, and per-start SHA-256 verification.
     */
    fun submitLocalRun(
        playerId: UUID,
        documentJson: String,
        inputs: JsonObject,
        format: FlowSchematicFormat = FlowSchematicFormat.SCHEM,
        dataVersion: Int? = null,
    ): CompletableFuture<FlowRunResult> {
        if (!settings.enabled || settings.executionMode == ScriptExecutionMode.DISABLED) {
            return CompletableFuture.completedFuture(
                FlowRunResult.Failure(FlowFailureKind.RUNNER_BLOCKED, "Scripts are disabled on this server."),
            )
        }

        val avail = bundledRunner.currentAvailability()
        if (avail !is BundledFlowRunner.Availability.Ready) {
            val unavail = avail as BundledFlowRunner.Availability.Unavailable
            return CompletableFuture.completedFuture(
                FlowRunResult.Failure(unavail.kind, unavail.playerMessage),
            )
        }

        val now = System.currentTimeMillis()
        val cooldownMs = settings.cooldownSeconds * 1000L
        if (cooldownMs > 0) {
            val prev = lastRunAtMs[playerId] ?: 0L
            val remaining = cooldownMs - (now - prev)
            if (remaining > 0L) {
                val secs = ((remaining + 999L) / 1000L).coerceAtLeast(1L)
                return CompletableFuture.completedFuture(
                    FlowRunResult.Failure(
                        FlowFailureKind.LIMIT_EXCEEDED,
                        "Please wait ${secs}s before running another script.",
                        errorCode = "cooldown",
                    ),
                )
            }
        }

        // Cancel any previous in-flight run by this same player.
        activeByPlayer.remove(playerId)?.cancel()

        if (!concurrency.tryAcquire()) {
            return CompletableFuture.completedFuture(
                FlowRunResult.Failure(
                    FlowFailureKind.LIMIT_EXCEEDED,
                    "The server is already running ${settings.maxConcurrentRuns} scripts. Try again in a moment.",
                    errorCode = "busy",
                ),
            )
        }

        lastRunAtMs[playerId] = now
        val runId = runSeq.incrementAndGet()
        val proc = FlowRunnerProcess(
            executablePath = avail.executable,
            preStartVerifier = { path -> bundledRunner.verifyBeforeStart(path, avail.expectedSha256, avail.bundled) },
        )
        val req = FlowRunRequest(
            documentJson = documentJson,
            inputs = inputs,
            schematicFormat = format,
            limits = settings.limits,
            trace = false,
            dataVersion = dataVersion,
        )
        val handle = proc.start(req, runId)
        activeByPlayer[playerId] = handle
        handle.future.whenComplete { _, _ ->
            activeByPlayer.remove(playerId, handle)
            concurrency.release()
        }
        return handle.future
    }

    fun cancelForPlayer(playerId: UUID): Boolean =
        activeByPlayer.remove(playerId)?.cancel() == true

    fun inspectLocal(documentJson: String): FlowInspectResult {
        val avail = bundledRunner.currentAvailability() as? BundledFlowRunner.Availability.Ready
        val proc = avail?.let {
            FlowRunnerProcess(it.executable) { p -> bundledRunner.verifyBeforeStart(p, it.expectedSha256, it.bundled) }
        }
        return FlowDocumentFormat.inspectDocument(documentJson, proc)
    }

    fun loadLocalScriptAsFormat3(entry: LocalScriptEntry): String {
        val avail = bundledRunner.currentAvailability() as? BundledFlowRunner.Availability.Ready
        val proc = avail?.let {
            FlowRunnerProcess(it.executable) { p -> bundledRunner.verifyBeforeStart(p, it.expectedSha256, it.bundled) }
        }
        return FlowDocumentFormat.loadAsFormat3Json(entry.path, proc)
    }

    fun shutdown() {
        for ((_, handle) in activeByPlayer) {
            handle.cancel()
        }
        activeByPlayer.clear()
    }
}
