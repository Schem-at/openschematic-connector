package org.openschematic.connector.bukkit.ipc

import org.bukkit.Bukkit
import org.bukkit.entity.Player
import org.bukkit.event.EventHandler
import org.bukkit.event.Listener
import org.bukkit.event.player.PlayerQuitEvent
import org.bukkit.event.player.PlayerRegisterChannelEvent
import org.bukkit.plugin.messaging.PluginMessageListener
import org.openschematic.connector.bukkit.OpenSchematicPlugin
import org.openschematic.connector.bukkit.worldedit.BukkitWorldEdit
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
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Paper/Spigot side of the `openschematic:c` plugin-messaging bridge.
 *
 * Allows a Fabric client connected to this Paper/Spigot server to:
 * - Discover server WorldEdit availability on join.
 * - Stream a downloaded `.schem` into the player's server WorldEdit clipboard (client keeps its own token).
 * - Export the player's server WorldEdit clipboard back to the client for upload under the player's own account.
 */
class BukkitIpcBridge(
    private val plugin: OpenSchematicPlugin,
) : PluginMessageListener, Listener {

    private val connectedClients = ConcurrentHashMap.newKeySet<UUID>()
    private var reassembler = ChunkReassembler<UUID>(maxTransferBytes = plugin.maxIpcBytes)

    fun register() {
        val messenger = plugin.server.messenger
        messenger.registerOutgoingPluginChannel(plugin, IpcProtocol.CHANNEL)
        messenger.registerIncomingPluginChannel(plugin, IpcProtocol.CHANNEL, this)
        plugin.server.pluginManager.registerEvents(this, plugin)
    }

    fun unregister() {
        val messenger = plugin.server.messenger
        messenger.unregisterIncomingPluginChannel(plugin, IpcProtocol.CHANNEL, this)
        messenger.unregisterOutgoingPluginChannel(plugin, IpcProtocol.CHANNEL)
        connectedClients.clear()
    }

    fun reloadLimits() {
        reassembler = ChunkReassembler(maxTransferBytes = plugin.maxIpcBytes)
        plugin.server.onlinePlayers
            .filter { it.uniqueId in connectedClients }
            .forEach(::sendHello)
    }

    fun isClientConnected(playerId: UUID): Boolean = playerId in connectedClients

    @EventHandler
    fun onChannelRegister(event: PlayerRegisterChannelEvent) {
        if (event.channel == IpcProtocol.CHANNEL) {
            sendHello(event.player)
        }
    }

    @EventHandler
    fun onPlayerQuit(event: PlayerQuitEvent) {
        val id = event.player.uniqueId
        connectedClients.remove(id)
        reassembler.clearOwner(id)
    }

    override fun onPluginMessageReceived(channel: String, player: Player, message: ByteArray) {
        if (channel != IpcProtocol.CHANNEL) return
        val decoded = try {
            IpcCodec.decode(message)
        } catch (e: Exception) {
            plugin.logger.fine("Ignoring malformed IPC from ${player.name}: ${e.message}")
            return
        }

        when (decoded) {
            is HelloClient -> {
                connectedClients.add(player.uniqueId)
                sendHello(player)
            }
            is ClipboardChunk -> handleClipboardChunk(player, decoded)
            is RequestClipboard -> handleRequestClipboard(player, decoded)
            else -> Unit
        }
    }

    private fun handleClipboardChunk(player: Player, chunk: ClipboardChunk) {
        if (chunk.direction != ChunkDirection.LOAD_TO_SERVER) return
        if (!plugin.allowClipboardIpc || !player.hasPermission("openschematic.clipboard.ipc") || !player.hasPermission("openschematic.download")) {
            sendStatus(player, chunk.requestId, IpcStatus.DENIED, "Clipboard IPC is disabled or you lack permission.")
            return
        }
        if (!BukkitWorldEdit.isAvailable()) {
            sendStatus(player, chunk.requestId, IpcStatus.UNAVAILABLE, "WorldEdit is not installed on this server.")
            return
        }

        when (val result = reassembler.accept(player.uniqueId, chunk)) {
            is ChunkAcceptResult.InProgress -> Unit
            is ChunkAcceptResult.Rejected -> {
                val status = if (result.tooLarge) IpcStatus.TOO_LARGE else IpcStatus.ERROR
                sendStatus(player, chunk.requestId, status, result.reason)
            }
            is ChunkAcceptResult.Complete -> {
                val transfer = result.transfer
                val ok = BukkitWorldEdit.loadIntoClipboard(player, transfer.bytes, plugin.logger)
                if (ok) {
                    sendStatus(
                        player,
                        transfer.requestId,
                        IpcStatus.OK,
                        "Loaded ${transfer.fileName} into your server WorldEdit clipboard (use //paste).",
                    )
                } else {
                    sendStatus(
                        player,
                        transfer.requestId,
                        IpcStatus.ERROR,
                        "WorldEdit could not parse ${transfer.fileName}.",
                    )
                }
            }
        }
    }

    private fun handleRequestClipboard(player: Player, req: RequestClipboard) {
        if (!plugin.allowClipboardIpc || !player.hasPermission("openschematic.clipboard.ipc") || !player.hasPermission("openschematic.upload")) {
            sendStatus(player, req.requestId, IpcStatus.DENIED, "Clipboard export over IPC is not permitted.")
            return
        }
        if (!BukkitWorldEdit.isAvailable()) {
            sendStatus(player, req.requestId, IpcStatus.UNAVAILABLE, "WorldEdit is not installed on this server.")
            return
        }

        val bytes = BukkitWorldEdit.exportClipboard(player, plugin.logger)
        if (bytes == null || bytes.isEmpty()) {
            sendStatus(player, req.requestId, IpcStatus.EMPTY, "Your WorldEdit clipboard is empty (run //copy first).")
            return
        }
        if (bytes.size > plugin.maxIpcBytes) {
            sendStatus(
                player,
                req.requestId,
                IpcStatus.TOO_LARGE,
                "Clipboard (${bytes.size / 1024} KB) exceeds server IPC limit (${plugin.maxIpcBytes / (1024 * 1024)} MB).",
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

    private fun sendHello(player: Player) {
        val weReady = plugin.allowClipboardIpc &&
            BukkitWorldEdit.isAvailable() &&
            player.hasPermission("openschematic.clipboard.ipc")
        var caps = 0
        if (weReady) {
            caps = caps or ServerCapabilities.SERVER_WORLDEDIT
            if (player.hasPermission("openschematic.download")) caps = caps or ServerCapabilities.CLIPBOARD_LOAD
            if (player.hasPermission("openschematic.upload")) caps = caps or ServerCapabilities.CLIPBOARD_EXPORT
        }
        val hello = HelloServer(
            protocolVersion = IpcProtocol.VERSION,
            pluginVersion = plugin.description.version,
            platform = ServerPlatform.PAPER_SPIGOT,
            capabilities = caps,
            maxTransferBytes = plugin.maxIpcBytes,
            serverSoftware = Bukkit.getName(),
            mcVersion = Bukkit.getMinecraftVersion(),
        )
        sendRaw(player, IpcCodec.encode(hello))
    }

    private fun sendStatus(player: Player, requestId: Int, status: IpcStatus, message: String) {
        sendRaw(player, IpcCodec.encode(StatusMessage(requestId, status, message)))
    }

    private fun sendRaw(player: Player, bytes: ByteArray) {
        if (!player.isOnline) return
        player.sendPluginMessage(plugin, IpcProtocol.CHANNEL, bytes)
    }
}
