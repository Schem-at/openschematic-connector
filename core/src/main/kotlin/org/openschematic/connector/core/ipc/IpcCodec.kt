package org.openschematic.connector.core.ipc

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.nio.charset.StandardCharsets

class IpcCodecException(message: String) : IllegalArgumentException(message)

object IpcCodec {

    fun peekOpcode(bytes: ByteArray): Int {
        if (bytes.isEmpty()) throw IpcCodecException("Empty IPC payload")
        return bytes[0].toInt() and 0xFF
    }

    fun encode(msg: IpcMessage): ByteArray {
        val baos = ByteArrayOutputStream(256)
        val out = DataOutputStream(baos)
        when (msg) {
            is HelloServer -> {
                out.writeByte(IpcOpcode.HELLO_SERVER)
                out.writeInt(msg.protocolVersion)
                writeUtf(out, msg.pluginVersion, 64)
                out.writeByte(msg.platform.wire)
                out.writeInt(msg.capabilities)
                out.writeInt(msg.maxTransferBytes)
                writeUtf(out, msg.serverSoftware, 64)
                writeUtf(out, msg.mcVersion, 64)
            }
            is HelloClient -> {
                out.writeByte(IpcOpcode.HELLO_CLIENT)
                out.writeInt(msg.protocolVersion)
                writeUtf(out, msg.modVersion, 64)
                out.writeInt(msg.clientFlags)
            }
            is ClipboardChunk -> {
                require(msg.data.size <= IpcProtocol.CHUNK_SIZE) { "Chunk exceeds ${IpcProtocol.CHUNK_SIZE} bytes" }
                out.writeByte(IpcOpcode.CLIPBOARD_CHUNK)
                out.writeInt(msg.requestId)
                out.writeByte(msg.direction.wire)
                out.writeInt(msg.chunkIndex)
                out.writeInt(msg.totalChunks)
                out.writeInt(msg.totalBytes)
                writeUtf(out, msg.fileName, 128)
                out.writeInt(msg.data.size)
                out.write(msg.data)
            }
            is RequestClipboard -> {
                out.writeByte(IpcOpcode.REQUEST_CLIPBOARD)
                out.writeInt(msg.requestId)
            }
            is StatusMessage -> {
                out.writeByte(IpcOpcode.STATUS)
                out.writeInt(msg.requestId)
                out.writeByte(msg.status.wire)
                writeUtf(out, msg.message, 256)
            }
            is OpenUiMessage -> {
                out.writeByte(IpcOpcode.OPEN_UI)
                out.writeByte(msg.surface.wire)
                writeUtf(out, msg.contextId, 64)
            }
        }
        out.flush()
        return baos.toByteArray()
    }

    fun decode(bytes: ByteArray): IpcMessage {
        val opcode = peekOpcode(bytes)
        val cap = if (opcode == IpcOpcode.CLIPBOARD_CHUNK) {
            IpcProtocol.MAX_CHUNK_PACKET_BYTES
        } else {
            IpcProtocol.MAX_CONTROL_PACKET_BYTES
        }
        if (bytes.size > cap) {
            throw IpcCodecException("IPC payload size ${bytes.size} exceeds cap $cap for opcode $opcode")
        }

        val input = DataInputStream(ByteArrayInputStream(bytes))
        input.readUnsignedByte() // opcode already peeked
        return when (opcode) {
            IpcOpcode.HELLO_SERVER -> {
                val proto = input.readInt()
                val version = readUtf(input, 64)
                val platform = ServerPlatform.fromWire(input.readUnsignedByte())
                    ?: throw IpcCodecException("Unknown server platform")
                val caps = input.readInt()
                val maxTransfer = input.readInt().coerceIn(0, IpcProtocol.DEFAULT_MAX_TRANSFER_BYTES)
                val software = readUtf(input, 64)
                val mcVer = readUtf(input, 64)
                HelloServer(proto, version, platform, caps, maxTransfer, software, mcVer)
            }
            IpcOpcode.HELLO_CLIENT -> {
                val proto = input.readInt()
                val modVersion = readUtf(input, 64)
                val flags = input.readInt()
                HelloClient(proto, modVersion, flags)
            }
            IpcOpcode.CLIPBOARD_CHUNK -> {
                val requestId = input.readInt()
                val direction = ChunkDirection.fromWire(input.readUnsignedByte())
                    ?: throw IpcCodecException("Unknown chunk direction")
                val chunkIndex = input.readInt()
                val totalChunks = input.readInt()
                val totalBytes = input.readInt()
                val fileName = readUtf(input, 128)
                val len = input.readInt()
                if (len < 0 || len > IpcProtocol.CHUNK_SIZE || len > input.available()) {
                    throw IpcCodecException("Invalid chunk length: $len")
                }
                val chunkData = ByteArray(len)
                input.readFully(chunkData)
                ClipboardChunk(requestId, direction, chunkIndex, totalChunks, totalBytes, fileName, chunkData)
            }
            IpcOpcode.REQUEST_CLIPBOARD -> RequestClipboard(input.readInt())
            IpcOpcode.STATUS -> {
                val requestId = input.readInt()
                val status = IpcStatus.fromWire(input.readUnsignedByte())
                    ?: throw IpcCodecException("Unknown IPC status")
                val message = sanitizeText(readUtf(input, 256))
                StatusMessage(requestId, status, message)
            }
            IpcOpcode.OPEN_UI -> {
                val surface = UiSurface.fromWire(input.readUnsignedByte())
                    ?: throw IpcCodecException("Unknown UI surface")
                val contextId = readUtf(input, 64)
                OpenUiMessage(surface, contextId)
            }
            else -> throw IpcCodecException("Unknown IPC opcode: $opcode")
        }
    }

    private fun writeUtf(out: DataOutputStream, text: String, maxBytes: Int) {
        val raw = text.toByteArray(StandardCharsets.UTF_8)
        val clipped = if (raw.size <= maxBytes) raw else raw.copyOf(maxBytes)
        out.writeShort(clipped.size)
        out.write(clipped)
    }

    private fun readUtf(input: DataInputStream, maxBytes: Int): String {
        val len = input.readUnsignedShort()
        if (len > maxBytes || len > input.available()) {
            throw IpcCodecException("String length $len exceeds bound $maxBytes")
        }
        val buf = ByteArray(len)
        input.readFully(buf)
        return String(buf, StandardCharsets.UTF_8)
    }

    /** Strip legacy Minecraft formatting codes (`§`) from untrusted peer text. */
    private fun sanitizeText(s: String): String = s.replace(Regex("§."), "").trim()
}
