package org.openschematic.connector.core.ipc

import java.util.concurrent.ConcurrentHashMap

/**
 * Splits schematic byte arrays into [ClipboardChunk] packets and reassembles incoming
 * chunk streams with strict size caps and expiration.
 */
object ChunkSplitter {
    fun split(
        requestId: Int,
        direction: ChunkDirection,
        fileName: String,
        bytes: ByteArray,
        chunkSize: Int = IpcProtocol.CHUNK_SIZE,
    ): List<ClipboardChunk> {
        require(bytes.isNotEmpty()) { "Cannot split empty schematic payload" }
        val totalChunks = (bytes.size + chunkSize - 1) / chunkSize
        return List(totalChunks) { idx ->
            val start = idx * chunkSize
            val end = minOf(start + chunkSize, bytes.size)
            ClipboardChunk(
                requestId = requestId,
                direction = direction,
                chunkIndex = idx,
                totalChunks = totalChunks,
                totalBytes = bytes.size,
                fileName = if (idx == 0) fileName else "",
                data = bytes.copyOfRange(start, end),
            )
        }
    }
}

class AssembledTransfer(
    val requestId: Int,
    val fileName: String,
    val bytes: ByteArray,
)

sealed interface ChunkAcceptResult {
    data class InProgress(val receivedChunks: Int, val totalChunks: Int) : ChunkAcceptResult
    data class Complete(val transfer: AssembledTransfer) : ChunkAcceptResult
    data class Rejected(val reason: String, val tooLarge: Boolean = false) : ChunkAcceptResult
}

/**
 * Bounded in-memory reassembler for chunked IPC transfers.
 * Keyed by `(ownerKey, requestId)` so one peer can never interfere with another.
 */
class ChunkReassembler<K>(
    private val maxTransferBytes: Int = IpcProtocol.DEFAULT_MAX_TRANSFER_BYTES,
    private val transferTtlMs: Long = 30_000L,
    private val maxConcurrentPerOwner: Int = 2,
) {
    private data class Key<K>(val owner: K, val requestId: Int)

    private class Buffer(
        val totalChunks: Int,
        val totalBytes: Int,
        var fileName: String,
        var lastUpdatedMs: Long,
    ) {
        val chunks: Array<ByteArray?> = arrayOfNulls(totalChunks)
        var receivedCount: Int = 0
        var receivedBytes: Int = 0
    }

    private val active = ConcurrentHashMap<Key<K>, Buffer>()

    @Synchronized
    fun accept(owner: K, chunk: ClipboardChunk, nowMs: Long = System.currentTimeMillis()): ChunkAcceptResult {
        evictExpired(nowMs)

        if (chunk.totalBytes <= 0 || chunk.totalChunks <= 0) {
            return ChunkAcceptResult.Rejected("Empty transfer")
        }
        if (chunk.totalBytes > maxTransferBytes) {
            return ChunkAcceptResult.Rejected(
                "Schematic exceeds maximum IPC transfer size (${maxTransferBytes / (1024 * 1024)} MB)",
                tooLarge = true,
            )
        }
        val expectedMaxChunks = (chunk.totalBytes + IpcProtocol.CHUNK_SIZE - 1) / IpcProtocol.CHUNK_SIZE
        if (chunk.totalChunks > expectedMaxChunks + 1 || chunk.chunkIndex !in 0 until chunk.totalChunks) {
            return ChunkAcceptResult.Rejected("Malformed chunk index ${chunk.chunkIndex}/${chunk.totalChunks}")
        }

        val key = Key(owner, chunk.requestId)
        val buf = active[key] ?: run {
            val ownerActiveCount = active.keys.count { it.owner == owner }
            if (ownerActiveCount >= maxConcurrentPerOwner) {
                return ChunkAcceptResult.Rejected("Too many concurrent transfers; wait for the current one to finish")
            }
            Buffer(chunk.totalChunks, chunk.totalBytes, chunk.fileName, nowMs).also { active[key] = it }
        }

        if (buf.totalChunks != chunk.totalChunks || buf.totalBytes != chunk.totalBytes) {
            active.remove(key)
            return ChunkAcceptResult.Rejected("Inconsistent chunk header")
        }
        if (chunk.chunkIndex == 0 && chunk.fileName.isNotBlank()) {
            buf.fileName = chunk.fileName
        }

        if (buf.chunks[chunk.chunkIndex] == null) {
            val nextBytes = buf.receivedBytes + chunk.data.size
            if (nextBytes > buf.totalBytes) {
                active.remove(key)
                return ChunkAcceptResult.Rejected("Transfer exceeded declared size", tooLarge = true)
            }
            buf.chunks[chunk.chunkIndex] = chunk.data
            buf.receivedCount++
            buf.receivedBytes = nextBytes
        }
        buf.lastUpdatedMs = nowMs

        if (buf.receivedCount < buf.totalChunks) {
            return ChunkAcceptResult.InProgress(buf.receivedCount, buf.totalChunks)
        }

        active.remove(key)
        if (buf.receivedBytes != buf.totalBytes) {
            return ChunkAcceptResult.Rejected("Incomplete transfer (${buf.receivedBytes}/${buf.totalBytes} bytes)")
        }

        val combined = ByteArray(buf.totalBytes)
        var offset = 0
        for (part in buf.chunks) {
            val bytes = part ?: return ChunkAcceptResult.Rejected("Missing chunk during reassembly")
            System.arraycopy(bytes, 0, combined, offset, bytes.size)
            offset += bytes.size
        }
        return ChunkAcceptResult.Complete(
            AssembledTransfer(
                requestId = chunk.requestId,
                fileName = buf.fileName.ifBlank { "clipboard.schem" },
                bytes = combined,
            ),
        )
    }

    @Synchronized
    fun clearOwner(owner: K) {
        active.keys.removeIf { it.owner == owner }
    }

    @Synchronized
    fun evictExpired(nowMs: Long = System.currentTimeMillis()) {
        active.entries.removeIf { nowMs - it.value.lastUpdatedMs > transferTtlMs }
    }
}
