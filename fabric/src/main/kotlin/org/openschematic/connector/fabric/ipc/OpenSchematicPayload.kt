package org.openschematic.connector.fabric.ipc

import net.minecraft.network.RegistryFriendlyByteBuf
import net.minecraft.network.codec.StreamCodec
import net.minecraft.network.protocol.common.custom.CustomPacketPayload
import net.minecraft.resources.Identifier
import org.openschematic.connector.core.ipc.IpcProtocol

/**
 * Raw-bytes custom payload on `openschematic:c`.
 * Matches Paper/Spigot's `PluginMessageListener` raw byte[] framing 1-to-1.
 */
class OpenSchematicPayload(val data: ByteArray) : CustomPacketPayload {
    override fun type(): CustomPacketPayload.Type<OpenSchematicPayload> = TYPE

    companion object {
        private val CHANNEL_ID: Identifier = IpcProtocol.CHANNEL.split(":", limit = 2).let {
            Identifier.fromNamespaceAndPath(it[0], it[1])
        }

        val TYPE: CustomPacketPayload.Type<OpenSchematicPayload> = CustomPacketPayload.Type(CHANNEL_ID)

        val CODEC: StreamCodec<RegistryFriendlyByteBuf, OpenSchematicPayload> = StreamCodec.of(
            { buf, payload -> buf.writeBytes(payload.data) },
            { buf ->
                val bytes = ByteArray(buf.readableBytes())
                buf.readBytes(bytes)
                OpenSchematicPayload(bytes)
            },
        )
    }
}
