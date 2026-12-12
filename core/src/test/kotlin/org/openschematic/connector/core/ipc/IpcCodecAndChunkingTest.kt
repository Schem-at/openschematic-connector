package org.openschematic.connector.core.ipc

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class IpcCodecAndChunkingTest {

    @Test
    fun `round-trips every IPC message type`() {
        val samples: List<IpcMessage> = listOf(
            HelloServer(
                protocolVersion = IpcProtocol.VERSION,
                pluginVersion = "0.1.0",
                platform = ServerPlatform.PAPER_SPIGOT,
                capabilities = ServerCapabilities.SERVER_WORLDEDIT or ServerCapabilities.CLIPBOARD_LOAD,
                maxTransferBytes = 8 * 1024 * 1024,
                serverSoftware = "Paper",
                mcVersion = "1.21.11",
            ),
            HelloClient(
                protocolVersion = IpcProtocol.VERSION,
                modVersion = "0.1.0",
                clientFlags = ClientCapabilities.CHUNKED_CLIPBOARD or ClientCapabilities.ALLOWS_OPEN_UI,
            ),
            RequestClipboard(requestId = 42),
            StatusMessage(requestId = 42, status = IpcStatus.OK, message = "Loaded into clipboard"),
            OpenUiMessage(surface = UiSurface.DETAIL, contextId = "uExEM7x1ZJu"),
        )

        for (msg in samples) {
            val encoded = IpcCodec.encode(msg)
            val decoded = IpcCodec.decode(encoded)
            assertEquals(msg, decoded)
        }
    }

    @Test
    fun `sanitizes legacy formatting codes in status messages`() {
        val raw = IpcCodec.encode(StatusMessage(1, IpcStatus.ERROR, "§cBoom §lfailed"))
        val decoded = assertIs<StatusMessage>(IpcCodec.decode(raw))
        assertEquals("Boom failed", decoded.message)
    }

    @Test
    fun `splits and reassembles multi-chunk schematic out of order`() {
        val original = ByteArray(IpcProtocol.CHUNK_SIZE * 3 + 777) { (it * 31).toByte() }
        val chunks = ChunkSplitter.split(
            requestId = 7,
            direction = ChunkDirection.LOAD_TO_SERVER,
            fileName = "castle.schem",
            bytes = original,
        )
        assertEquals(4, chunks.size)

        val reassembler = ChunkReassembler<String>()
        // Deliver out of order: 2, 0, 3, 1
        assertIs<ChunkAcceptResult.InProgress>(reassembler.accept("player-1", roundTripChunk(chunks[2])))
        assertIs<ChunkAcceptResult.InProgress>(reassembler.accept("player-1", roundTripChunk(chunks[0])))
        assertIs<ChunkAcceptResult.InProgress>(reassembler.accept("player-1", roundTripChunk(chunks[3])))
        val done = assertIs<ChunkAcceptResult.Complete>(reassembler.accept("player-1", roundTripChunk(chunks[1])))

        assertEquals(7, done.transfer.requestId)
        assertEquals("castle.schem", done.transfer.fileName)
        assertContentEquals(original, done.transfer.bytes)
    }

    @Test
    fun `rejects oversized transfers before buffering`() {
        val reassembler = ChunkReassembler<String>(maxTransferBytes = 1024)
        val chunk = ClipboardChunk(
            requestId = 9,
            direction = ChunkDirection.LOAD_TO_SERVER,
            chunkIndex = 0,
            totalChunks = 1,
            totalBytes = 2048,
            fileName = "huge.schem",
            data = ByteArray(100),
        )
        val result = assertIs<ChunkAcceptResult.Rejected>(reassembler.accept("player-1", chunk))
        assertTrue(result.tooLarge)
    }

    @Test
    fun `rejects oversized control packet`() {
        val huge = ByteArray(IpcProtocol.MAX_CONTROL_PACKET_BYTES + 1)
        huge[0] = IpcOpcode.STATUS.toByte()
        assertThrows<IpcCodecException> { IpcCodec.decode(huge) }
    }

    private fun roundTripChunk(chunk: ClipboardChunk): ClipboardChunk {
        val encoded = IpcCodec.encode(chunk)
        return assertIs(IpcCodec.decode(encoded))
    }
}
