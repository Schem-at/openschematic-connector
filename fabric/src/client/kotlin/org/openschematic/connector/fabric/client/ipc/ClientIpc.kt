package org.openschematic.connector.fabric.client.ipc

import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking
import net.fabricmc.loader.api.FabricLoader
import net.minecraft.client.Minecraft
import org.openschematic.connector.core.ipc.ChunkAcceptResult
import org.openschematic.connector.core.ipc.ChunkDirection
import org.openschematic.connector.core.ipc.ChunkReassembler
import org.openschematic.connector.core.ipc.ChunkSplitter
import org.openschematic.connector.core.ipc.ClientCapabilities
import org.openschematic.connector.core.ipc.ClipboardChunk
import org.openschematic.connector.core.ipc.HelloClient
import org.openschematic.connector.core.ipc.HelloServer
import org.openschematic.connector.core.ipc.IpcCodec
import org.openschematic.connector.core.ipc.IpcProtocol
import org.openschematic.connector.core.ipc.IpcStatus
import org.openschematic.connector.core.ipc.OpenUiMessage
import org.openschematic.connector.core.ipc.RequestClipboard
import org.openschematic.connector.core.ipc.ServerCapabilities
import org.openschematic.connector.core.ipc.ServerPlatform
import org.openschematic.connector.core.ipc.StatusMessage
import org.openschematic.connector.fabric.OpenSchematicMod
import org.openschematic.connector.fabric.ipc.OpenSchematicPayload
import org.slf4j.LoggerFactory
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

data class ServerConnectionInfo(
    val platform: ServerPlatform,
    val pluginVersion: String,
    val capabilities: Int,
    val maxTransferBytes: Int,
    val serverSoftware: String,
    val mcVersion: String,
) {
    val isLocalIntegrated: Boolean get() = serverSoftware.contains("Integrated", ignoreCase = true)
    val hasWorldEdit: Boolean get() = ServerCapabilities.has(capabilities, ServerCapabilities.SERVER_WORLDEDIT)
    val canLoadClipboard: Boolean get() = hasWorldEdit && ServerCapabilities.has(capabilities, ServerCapabilities.CLIPBOARD_LOAD)
    val canExportClipboard: Boolean get() = hasWorldEdit && ServerCapabilities.has(capabilities, ServerCapabilities.CLIPBOARD_EXPORT)
    val displayLabel: String
        get() = if (isLocalIntegrated) "Singleplayer (Fabric)" else "$serverSoftware (${platform.label})"
}

/**
 * Fabric client side of `openschematic:c`.
 * Talks identically to both Paper/Spigot (`:bukkit`) and Fabric (`:fabric`) servers.
 */
object ClientIpc {
    private val LOGGER = LoggerFactory.getLogger("openschematic-client-ipc")
    private const val REQUEST_TIMEOUT_MS = 30_000L

    @Volatile var serverInfo: ServerConnectionInfo? = null
        private set

    private val nextRequestId = AtomicInteger(1)
    private val pendingLoads = ConcurrentHashMap<Int, PendingLoad>()
    private val pendingExports = ConcurrentHashMap<Int, PendingExport>()
    private val exportReassembler = ChunkReassembler<String>(maxTransferBytes = IpcProtocol.DEFAULT_MAX_TRANSFER_BYTES)

    @Volatile private var openUiHandler: ((OpenUiMessage) -> Unit)? = null
    @Volatile private var lastOpenUiMs = 0L

    private data class PendingLoad(
        val createdAtMs: Long,
        val onResult: (Boolean, String) -> Unit,
    )

    private data class PendingExport(
        val createdAtMs: Long,
        val onResult: (ByteArray?, String?, String?) -> Unit,
    )

    fun init(onOpenUi: (OpenUiMessage) -> Unit) {
        openUiHandler = onOpenUi

        ClientPlayNetworking.registerGlobalReceiver(OpenSchematicPayload.TYPE) { payload, _ ->
            handleIncoming(payload.data)
        }

        ClientPlayConnectionEvents.JOIN.register { _, _, _ ->
            resetSession()
            sendHello()
        }

        ClientPlayConnectionEvents.DISCONNECT.register { _, _ ->
            resetSession()
        }
    }

    fun tick() {
        val now = System.currentTimeMillis()
        pendingLoads.entries.removeIf { (_, pending) ->
            if (now - pending.createdAtMs > REQUEST_TIMEOUT_MS) {
                pending.onResult(false, "Timed out waiting for server WorldEdit response.")
                true
            } else {
                false
            }
        }
        pendingExports.entries.removeIf { (_, pending) ->
            if (now - pending.createdAtMs > REQUEST_TIMEOUT_MS) {
                pending.onResult(null, null, "Timed out waiting for server clipboard export.")
                true
            } else {
                false
            }
        }
        exportReassembler.evictExpired(now)
    }

    fun canLoadToWorldEdit(): Boolean = serverInfo?.canLoadClipboard == true && ClientPlayNetworking.canSend(OpenSchematicPayload.TYPE)
    fun canExportFromWorldEdit(): Boolean = serverInfo?.canExportClipboard == true && ClientPlayNetworking.canSend(OpenSchematicPayload.TYPE)

    fun sendClipboardToServer(fileName: String, bytes: ByteArray, onResult: (Boolean, String) -> Unit) {
        val mc = Minecraft.getInstance()
        mc.execute {
            val info = serverInfo
            if (info == null || !info.canLoadClipboard || !ClientPlayNetworking.canSend(OpenSchematicPayload.TYPE)) {
                onResult(false, "Server WorldEdit clipboard IPC is not available.")
                return@execute
            }
            if (bytes.size > info.maxTransferBytes) {
                onResult(false, "Schematic exceeds server IPC transfer limit (${info.maxTransferBytes / (1024 * 1024)} MB).")
                return@execute
            }
            val requestId = nextRequestId.getAndIncrement()
            pendingLoads[requestId] = PendingLoad(System.currentTimeMillis(), onResult)
            val chunks = ChunkSplitter.split(
                requestId = requestId,
                direction = ChunkDirection.LOAD_TO_SERVER,
                fileName = fileName,
                bytes = bytes,
            )
            for (chunk in chunks) {
                ClientPlayNetworking.send(OpenSchematicPayload(IpcCodec.encode(chunk)))
            }
        }
    }

    fun requestClipboardFromServer(onResult: (ByteArray?, String?, String?) -> Unit) {
        val mc = Minecraft.getInstance()
        mc.execute {
            val info = serverInfo
            if (info == null || !info.canExportClipboard || !ClientPlayNetworking.canSend(OpenSchematicPayload.TYPE)) {
                onResult(null, null, "Server WorldEdit clipboard export is not available.")
                return@execute
            }
            val requestId = nextRequestId.getAndIncrement()
            pendingExports[requestId] = PendingExport(System.currentTimeMillis(), onResult)
            ClientPlayNetworking.send(OpenSchematicPayload(IpcCodec.encode(RequestClipboard(requestId))))
        }
    }

    fun sendHello(allowOpenUi: Boolean = true) {
        if (!ClientPlayNetworking.canSend(OpenSchematicPayload.TYPE)) return
        val version = FabricLoader.getInstance()
            .getModContainer(OpenSchematicMod.MOD_ID)
            .map { it.metadata.version.friendlyString }
            .orElse("0.1.0")
        val flags = ClientCapabilities.CHUNKED_CLIPBOARD or
            (if (allowOpenUi) ClientCapabilities.ALLOWS_OPEN_UI else 0)
        val payload = IpcCodec.encode(HelloClient(IpcProtocol.VERSION, version, flags))
        ClientPlayNetworking.send(OpenSchematicPayload(payload))
    }

    private fun handleIncoming(raw: ByteArray) {
        val msg = try {
            IpcCodec.decode(raw)
        } catch (e: Exception) {
            LOGGER.debug("Ignoring malformed openschematic:c payload from server: {}", e.message)
            return
        }

        when (msg) {
            is HelloServer -> {
                val info = ServerConnectionInfo(
                    platform = msg.platform,
                    pluginVersion = msg.pluginVersion,
                    capabilities = msg.capabilities,
                    maxTransferBytes = msg.maxTransferBytes,
                    serverSoftware = msg.serverSoftware,
                    mcVersion = msg.mcVersion,
                )
                val first = serverInfo == null
                serverInfo = info
                LOGGER.info(
                    "OpenSchematic IPC connected: {} v{} (WorldEdit={})",
                    info.displayLabel,
                    info.pluginVersion,
                    info.hasWorldEdit,
                )
                if (first) sendHello()
            }
            is StatusMessage -> {
                if (msg.status.isTerminal) {
                    pendingLoads.remove(msg.requestId)?.let { pending ->
                        pending.onResult(msg.status == IpcStatus.OK, msg.message)
                    }
                    pendingExports.remove(msg.requestId)?.let { pending ->
                        pending.onResult(null, null, msg.message)
                    }
                }
            }
            is ClipboardChunk -> {
                if (msg.direction != ChunkDirection.EXPORT_TO_CLIENT) return
                when (val result = exportReassembler.accept("server", msg)) {
                    is ChunkAcceptResult.InProgress -> Unit
                    is ChunkAcceptResult.Rejected -> {
                        pendingExports.remove(msg.requestId)?.onResult(null, null, result.reason)
                    }
                    is ChunkAcceptResult.Complete -> {
                        val transfer = result.transfer
                        pendingExports.remove(transfer.requestId)?.onResult(transfer.bytes, transfer.fileName, null)
                    }
                }
            }
            is OpenUiMessage -> {
                val now = System.currentTimeMillis()
                if (now - lastOpenUiMs >= 2_000L) {
                    lastOpenUiMs = now
                    openUiHandler?.invoke(msg)
                }
            }
            else -> Unit
        }
    }

    private fun resetSession() {
        serverInfo = null
        exportReassembler.clearOwner("server")
        pendingLoads.values.forEach { it.onResult(false, "Disconnected from server.") }
        pendingLoads.clear()
        pendingExports.values.forEach { it.onResult(null, null, "Disconnected from server.") }
        pendingExports.clear()
    }
}
