package org.openschematic.connector.fabric.ipc

import net.fabricmc.fabric.api.networking.v1.PayloadTypeRegistry
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking
import net.fabricmc.loader.api.FabricLoader
import net.minecraft.SharedConstants
import net.minecraft.server.level.ServerPlayer
import org.openschematic.connector.core.ipc.ChunkAcceptResult
import org.openschematic.connector.core.ipc.ChunkDirection
import org.openschematic.connector.core.ipc.ChunkReassembler
import org.openschematic.connector.core.ipc.ChunkSplitter
import org.openschematic.connector.core.ipc.ClipboardChunk
import org.openschematic.connector.core.ipc.HelloClient
import org.openschematic.connector.core.ipc.HelloServer
import org.openschematic.connector.core.ipc.IpcCodec
import org.openschematic.connector.core.ipc.IpcProtocol
import org.openschematic.connector.core.ipc.IpcStatus
import org.openschematic.connector.core.ipc.RequestClipboard
import org.openschematic.connector.core.ipc.ServerCapabilities
import org.openschematic.connector.core.ipc.ServerPlatform
import org.openschematic.connector.core.ipc.StatusMessage
import org.openschematic.connector.fabric.OpenSchematicMod
import org.openschematic.connector.fabric.worldedit.FabricWorldEdit
import org.slf4j.LoggerFactory
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Fabric server side of `openschematic:c` IPC.
 * Mirrors Paper/Spigot's [org.openschematic.connector.bukkit.ipc.BukkitIpcBridge] so a Fabric client
 * works identically on both Paper/Spigot and Fabric servers (and integrated singleplayer servers with WorldEdit).
 */
object FabricServerIpc {
    private val LOGGER = LoggerFactory.getLogger("openschematic-server-ipc")

    @Volatile private var mod: OpenSchematicMod? = null
    @Volatile private var registered = false
    private val connectedClients = ConcurrentHashMap.newKeySet<UUID>()
    @Volatile private var reassembler = ChunkReassembler<UUID>()

    @Synchronized
    fun register(mod: OpenSchematicMod) {
        this.mod = mod
        reassembler = ChunkReassembler(maxTransferBytes = mod.maxIpcBytes)
        if (registered) return
        registered = true

        // Fabric networking API 6.x (>=26.1) renamed playS2C/playC2S to clientboundPlay/serverboundPlay.
        //? if >=26.1 {
        /*PayloadTypeRegistry.clientboundPlay().register(OpenSchematicPayload.TYPE, OpenSchematicPayload.CODEC)
        PayloadTypeRegistry.serverboundPlay().register(OpenSchematicPayload.TYPE, OpenSchematicPayload.CODEC)
        *///?} else {
        PayloadTypeRegistry.playS2C().register(OpenSchematicPayload.TYPE, OpenSchematicPayload.CODEC)
        PayloadTypeRegistry.playC2S().register(OpenSchematicPayload.TYPE, OpenSchematicPayload.CODEC)
        //?}

        ServerPlayConnectionEvents.DISCONNECT.register { handler, _ ->
            val id = handler.player.uuid
            connectedClients.remove(id)
            reassembler.clearOwner(id)
        }

        ServerPlayNetworking.registerGlobalReceiver(OpenSchematicPayload.TYPE) { payload, context ->
            val player = context.player()
            val msg = try {
                IpcCodec.decode(payload.data)
            } catch (e: Exception) {
                LOGGER.debug("Ignoring malformed openschematic:c payload from {}", player.scoreboardName, e)
                return@registerGlobalReceiver
            }

            when (msg) {
                is HelloClient -> {
                    connectedClients.add(player.uuid)
                    sendHello(player)
                }
                is ClipboardChunk -> handleClipboardChunk(player, msg)
                is RequestClipboard -> handleRequestClipboard(player, msg)
                else -> Unit
            }
        }
    }

    fun isClientConnected(playerId: UUID): Boolean = playerId in connectedClients

    fun reloadAndReannounce() {
        val m = mod ?: return
        reassembler = ChunkReassembler(maxTransferBytes = m.maxIpcBytes)
        val server = m.server ?: return
        server.execute {
            server.playerList.players
                .filter { it.uuid in connectedClients }
                .forEach(::sendHello)
        }
    }

    private fun handleClipboardChunk(player: ServerPlayer, chunk: ClipboardChunk) {
        val m = mod ?: return
        if (chunk.direction != ChunkDirection.LOAD_TO_SERVER) return
        if (!m.allowClipboardIpc) {
            sendStatus(player, chunk.requestId, IpcStatus.DENIED, "Clipboard IPC is disabled on this server.")
            return
        }
        if (!FabricWorldEdit.isAvailable()) {
            sendStatus(player, chunk.requestId, IpcStatus.UNAVAILABLE, "WorldEdit is not installed on this server.")
            return
        }

        when (val result = reassembler.accept(player.uuid, chunk)) {
            is ChunkAcceptResult.InProgress -> Unit
            is ChunkAcceptResult.Rejected -> {
                val status = if (result.tooLarge) IpcStatus.TOO_LARGE else IpcStatus.ERROR
                sendStatus(player, chunk.requestId, status, result.reason)
            }
            is ChunkAcceptResult.Complete -> {
                val transfer = result.transfer
                val ok = FabricWorldEdit.loadIntoClipboard(player, transfer.bytes)
                if (ok) {
                    sendStatus(
                        player,
                        transfer.requestId,
                        IpcStatus.OK,
                        "Loaded ${transfer.fileName} into your WorldEdit clipboard (use //paste).",
                    )
                } else {
                    sendStatus(
                        player,
                        transfer.requestId,
                        IpcStatus.ERROR,
                        "WorldEdit could not read ${transfer.fileName}.",
                    )
                }
            }
        }
    }

    private fun handleRequestClipboard(player: ServerPlayer, req: RequestClipboard) {
        val m = mod ?: return
        if (!m.allowClipboardIpc) {
            sendStatus(player, req.requestId, IpcStatus.DENIED, "Clipboard export over IPC is disabled on this server.")
            return
        }
        if (!FabricWorldEdit.isAvailable()) {
            sendStatus(player, req.requestId, IpcStatus.UNAVAILABLE, "WorldEdit is not installed on this server.")
            return
        }

        val bytes = FabricWorldEdit.exportClipboard(player)
        if (bytes == null || bytes.isEmpty()) {
            sendStatus(player, req.requestId, IpcStatus.EMPTY, "Your WorldEdit clipboard is empty (run //copy first).")
            return
        }
        if (bytes.size > m.maxIpcBytes) {
            sendStatus(
                player,
                req.requestId,
                IpcStatus.TOO_LARGE,
                "Clipboard (${bytes.size / 1024} KB) exceeds server IPC limit (${m.maxIpcBytes / (1024 * 1024)} MB).",
            )
            return
        }

        val chunks = ChunkSplitter.split(
            requestId = req.requestId,
            direction = ChunkDirection.EXPORT_TO_CLIENT,
            fileName = "worldedit-clipboard.schem",
            bytes = bytes,
        )
        for (chunk in chunks) {
            sendRaw(player, IpcCodec.encode(chunk))
        }
    }

    private fun sendHello(player: ServerPlayer) {
        val m = mod ?: return
        val server = m.server ?: return
        if (!ServerPlayNetworking.canSend(player, OpenSchematicPayload.TYPE)) return

        val weReady = m.allowClipboardIpc && FabricWorldEdit.isAvailable()
        val caps = if (weReady) {
            ServerCapabilities.SERVER_WORLDEDIT or
                ServerCapabilities.CLIPBOARD_LOAD or
                ServerCapabilities.CLIPBOARD_EXPORT
        } else {
            0
        }

        val version = FabricLoader.getInstance()
            .getModContainer(OpenSchematicMod.MOD_ID)
            .map { it.metadata.version.friendlyString }
            .orElse("0.1.0")
        val software = if (server.isDedicatedServer) "Fabric" else "Fabric Integrated"

        val hello = HelloServer(
            protocolVersion = IpcProtocol.VERSION,
            pluginVersion = version,
            platform = ServerPlatform.FABRIC_SERVER,
            capabilities = caps,
            maxTransferBytes = m.maxIpcBytes,
            serverSoftware = software,
            mcVersion = mcVersion(),
        )
        sendRaw(player, IpcCodec.encode(hello))
    }

    private fun sendStatus(player: ServerPlayer, requestId: Int, status: IpcStatus, message: String) {
        sendRaw(player, IpcCodec.encode(StatusMessage(requestId, status, message)))
    }

    private fun sendRaw(player: ServerPlayer, bytes: ByteArray) {
        if (!ServerPlayNetworking.canSend(player, OpenSchematicPayload.TYPE)) return
        ServerPlayNetworking.send(player, OpenSchematicPayload(bytes))
    }

    private fun mcVersion(): String = runCatching {
        SharedConstants.getCurrentVersion().name()
    }.getOrDefault("")
}
