package org.openschematic.connector.fabric.client.preview

import dev.harrison.panellibgpui.api.PanelLibGpuiApi
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap

/**
 * Transport abstraction for pushing tight straight `BGRA8` (rows top-down) pixel buffers into `panel-lib-gpui`
 * native views (graph node thumbnails and `32x32` Minecraft block/item icons) via `0.4.0-dev.5`'s
 * `putNativeImage` / `removeNativeImage` binary channel.
 */
interface NativeImageTransport {
    val isLiveTransportAvailable: Boolean
    fun putImage(key: String, width: Int, height: Int, bgra: ByteBuffer)
    fun removeImage(key: String)
    fun clear()
}

class PanelLibNativeImageTransport(
    private val apiSupplier: () -> PanelLibGpuiApi?,
    private val runOnClient: (() -> Unit) -> Unit,
) : NativeImageTransport {
    private val localCache = ConcurrentHashMap<String, Triple<Int, Int, Int>>() // key -> (w, h, bytes)

    override val isLiveTransportAvailable: Boolean
        get() = apiSupplier() != null

    fun cachedImageCount(): Int = localCache.size

    override fun putImage(key: String, width: Int, height: Int, bgra: ByteBuffer) {
        val dup = bgra.duplicate()
        dup.rewind()
        localCache[key] = Triple(width, height, dup.remaining())
        runOnClient {
            val api = apiSupplier() ?: return@runOnClient
            runCatching { api.putNativeImage(key, width, height, dup) }
        }
    }

    override fun removeImage(key: String) {
        localCache.remove(key)
        runOnClient {
            val api = apiSupplier() ?: return@runOnClient
            runCatching { api.removeNativeImage(key) }
        }
    }

    override fun clear() {
        val keys = localCache.keys.toList()
        localCache.clear()
        runOnClient {
            val api = apiSupplier() ?: return@runOnClient
            for (k in keys) {
                runCatching { api.removeNativeImage(k) }
            }
        }
    }
}
