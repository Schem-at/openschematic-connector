package org.openschematic.connector.core.ipc

/**
 * Shared client<->server plugin messaging protocol for OpenSchematic Connector.
 *
 * Works identically whether the server is running Paper/Spigot (`:bukkit`) or Fabric (`:fabric`).
 *
 * Security model:
 * - The player's OpenSchematic API token NEVER leaves the client over IPC.
 * - Downloading to server WorldEdit: the client fetches `.schem` from OpenSchematic and streams
 *   chunked bytes to the server via `CLIPBOARD_CHUNK (LOAD_C2S)`.
 * - Uploading from server WorldEdit: the client sends `REQUEST_CLIPBOARD`, the server exports the
 *   player's WorldEdit clipboard to `.schem` and streams it back via `CLIPBOARD_CHUNK (EXPORT_S2C)`,
 *   and the client uploads it under the player's own account.
 */
object IpcProtocol {
    const val CHANNEL: String = "openschematic:c"
    const val VERSION: Int = 1

    /** Safe per-packet chunk size well under Minecraft's 32 KiB plugin message payload limit. */
    const val CHUNK_SIZE: Int = 24 * 1024

    /** Default maximum schematic transfer size (16 MiB, matching OpenSchematic's upload cap). */
    const val DEFAULT_MAX_TRANSFER_BYTES: Int = 16 * 1024 * 1024

    /** Hard cap for any single control message. */
    const val MAX_CONTROL_PACKET_BYTES: Int = 4096

    /** Hard cap for any single chunk packet (header + 24 KiB data). */
    const val MAX_CHUNK_PACKET_BYTES: Int = 30 * 1024
}

object IpcOpcode {
    const val HELLO_SERVER: Int = 1
    const val HELLO_CLIENT: Int = 2
    const val CLIPBOARD_CHUNK: Int = 3
    const val REQUEST_CLIPBOARD: Int = 4
    const val STATUS: Int = 5
    const val OPEN_UI: Int = 6
}

object ServerCapabilities {
    const val SERVER_WORLDEDIT: Int = 1 shl 0
    const val CLIPBOARD_LOAD: Int = 1 shl 1
    const val CLIPBOARD_EXPORT: Int = 1 shl 2
    const val OPEN_UI: Int = 1 shl 3

    fun has(flags: Int, bit: Int): Boolean = (flags and bit) != 0
}

object ClientCapabilities {
    const val CHUNKED_CLIPBOARD: Int = 1 shl 0
    const val ALLOWS_OPEN_UI: Int = 1 shl 1

    fun has(flags: Int, bit: Int): Boolean = (flags and bit) != 0
}

enum class ServerPlatform(val wire: Int, val label: String) {
    PAPER_SPIGOT(0, "Paper/Spigot"),
    FABRIC_SERVER(1, "Fabric Server"),
    ;

    companion object {
        fun fromWire(wire: Int): ServerPlatform? = entries.firstOrNull { it.wire == wire }
    }
}

enum class ChunkDirection(val wire: Int) {
    /** Client -> Server: load these `.schem` bytes into the player's server WorldEdit clipboard. */
    LOAD_TO_SERVER(0),
    /** Server -> Client: exported `.schem` bytes from the player's server WorldEdit clipboard. */
    EXPORT_TO_CLIENT(1),
    ;

    companion object {
        fun fromWire(wire: Int): ChunkDirection? = entries.firstOrNull { it.wire == wire }
    }
}

enum class IpcStatus(val wire: Int) {
    PROGRESS(0),
    OK(1),
    DENIED(2),
    EMPTY(3),
    TOO_LARGE(4),
    UNAVAILABLE(5),
    ERROR(6),
    ;

    val isTerminal: Boolean get() = this != PROGRESS

    companion object {
        fun fromWire(wire: Int): IpcStatus? = entries.firstOrNull { it.wire == wire }
    }
}

enum class UiSurface(val wire: Int) {
    BROWSE(0),
    DETAIL(1),
    UPLOAD(2),
    ACCOUNT(3),
    ;

    companion object {
        fun fromWire(wire: Int): UiSurface? = entries.firstOrNull { it.wire == wire }
    }
}

sealed interface IpcMessage

data class HelloServer(
    val protocolVersion: Int,
    val pluginVersion: String,
    val platform: ServerPlatform,
    val capabilities: Int,
    val maxTransferBytes: Int,
    val serverSoftware: String,
    val mcVersion: String,
) : IpcMessage

data class HelloClient(
    val protocolVersion: Int,
    val modVersion: String,
    val clientFlags: Int,
) : IpcMessage

class ClipboardChunk(
    val requestId: Int,
    val direction: ChunkDirection,
    val chunkIndex: Int,
    val totalChunks: Int,
    val totalBytes: Int,
    val fileName: String,
    val data: ByteArray,
) : IpcMessage

data class RequestClipboard(
    val requestId: Int,
) : IpcMessage

data class StatusMessage(
    val requestId: Int,
    val status: IpcStatus,
    val message: String,
) : IpcMessage

data class OpenUiMessage(
    val surface: UiSurface,
    val contextId: String = "",
) : IpcMessage
