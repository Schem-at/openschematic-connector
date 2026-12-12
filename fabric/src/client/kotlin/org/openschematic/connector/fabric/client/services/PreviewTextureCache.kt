package org.openschematic.connector.fabric.client.services

import com.mojang.blaze3d.platform.NativeImage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import net.minecraft.client.Minecraft
import net.minecraft.client.renderer.texture.DynamicTexture
import net.minecraft.resources.Identifier
import org.openschematic.connector.core.ui.OpenSchematicPalette
import org.openschematic.connector.core.ui.PreviewImageProcessor
import org.openschematic.connector.fabric.client.compat.ClientCompat
import org.slf4j.LoggerFactory
import java.security.MessageDigest

/**
 * Demand-driven PNG thumbnail loader that decodes and crops previews off-thread via
 * [PreviewImageProcessor], composites transparent cutouts onto the active theme's stage,
 * and uploads into the active GPUI OpenGL context (Minecraft's OpenGL context on OpenGL
 * backends, or `panel-lib-gpui`'s offscreen SDL OpenGL context on non-OpenGL backends
 * such as MC 26.3 Vulkan) within a strict 1.5 ms/tick budget.
 */
class PreviewTextureCache(
    private val scope: CoroutineScope,
    private val fetchBytes: suspend (String) -> ByteArray?,
) {
    data class TextureEntry(
        val id: Identifier?,
        val glId: Int,
        val width: Int,
        val height: Int,
    )

    private sealed class ReadyPayload {
        class Native(val image: NativeImage) : ReadyPayload()
        class Rgba(val preview: PreviewImageProcessor.RgbaPreview) : ReadyPayload()

        fun close() {
            if (this is Native) image.close()
        }
    }

    data class PerfSnapshot(
        val totalUploads: Long,
        val lastUploadUs: Long,
        val maxUploadUs: Long,
        val lastDecodeMs: Long,
        val residentCount: Int,
    )

    private data class CacheKey(val key: String, val url: String, val dark: Boolean)
    private class FetchRequest(val key: CacheKey, var lastSeenNs: Long, val generation: Long) {
        var job: Job? = null
    }

    private val resident = LinkedHashMap<CacheKey, TextureEntry>(32, 0.75f, true)
    private val queued = LinkedHashMap<CacheKey, FetchRequest>()
    private val active = HashMap<CacheKey, FetchRequest>()
    private val ready = ArrayDeque<Pair<FetchRequest, ReadyPayload?>>()
    private val failed = LinkedHashMap<CacheKey, Long>()
    private val pendingOffscreenDeletes = ArrayDeque<Int>()
    private var lastOffscreenGlContext = 0L
    private var generation = 0L

    @Volatile private var totalUploads = 0L
    @Volatile private var lastUploadUs = 0L
    @Volatile private var maxUploadUs = 0L
    @Volatile private var lastDecodeMs = 0L

    private val mc get() = Minecraft.getInstance()

    /** Returns the GL texture ID (or `0` while loading / unavailable). */
    fun glTextureFor(key: String, url: String?, dark: Boolean = true): Int =
        entryFor(key, url, dark)?.glId ?: 0

    fun entryFor(key: String, url: String?, dark: Boolean = true): TextureEntry? {
        if (url.isNullOrBlank()) return null
        val cacheKey = CacheKey(key, url, dark)
        resident[cacheKey]?.let { return it }
        val now = System.nanoTime()
        (active[cacheKey] ?: queued[cacheKey])?.let {
            it.lastSeenNs = now
            return null
        }
        failed[cacheKey]?.let { failedAt ->
            if (now - failedAt < RETRY_NS) return null else failed.remove(cacheKey)
        }
        if (queued.size < MAX_QUEUED) {
            queued[cacheKey] = FetchRequest(cacheKey, now, generation)
        }
        return null
    }

    fun isLoading(key: String): Boolean =
        queued.keys.any { it.key == key } || active.keys.any { it.key == key }

    fun perfSnapshot(): PerfSnapshot = PerfSnapshot(
        totalUploads = totalUploads,
        lastUploadUs = lastUploadUs,
        maxUploadUs = maxUploadUs,
        lastDecodeMs = lastDecodeMs,
        residentCount = resident.size,
    )

    /** Call once per client tick: uploads at most 2 images within a 1.5 ms budget. */
    fun tick() {
        val openGlBackend = ClientCompat.isOpenGlBackend()
        val offscreenGlCtx = if (openGlBackend) 0L else ClientCompat.currentOffscreenGlContext()

        if (!openGlBackend && offscreenGlCtx != 0L) {
            // If panel-lib recreated its hidden GL context (e.g. dev reload), old texture IDs are invalid.
            if (lastOffscreenGlContext != 0L && lastOffscreenGlContext != offscreenGlCtx) {
                resident.clear()
                pendingOffscreenDeletes.clear()
            }
            lastOffscreenGlContext = offscreenGlCtx
            while (pendingOffscreenDeletes.isNotEmpty()) {
                val texId = pendingOffscreenDeletes.first()
                if (!ClientCompat.deleteOffscreenGlTexture(texId)) break
                pendingOffscreenDeletes.removeFirst()
            }
        }

        val canUploadNow = openGlBackend || offscreenGlCtx != 0L
        val started = System.nanoTime()
        var uploaded = 0
        while (canUploadNow && ready.isNotEmpty() && uploaded < 2 && System.nanoTime() - started < UPLOAD_BUDGET_NS) {
            val (req, payload) = ready.removeFirst()
            if (active[req.key] === req) active.remove(req.key)
            if (payload == null) continue
            if (req.generation != generation || System.nanoTime() - req.lastSeenNs > STALE_NS) {
                payload.close()
                continue
            }
            val uploadStart = System.nanoTime()
            try {
                val entry = when (payload) {
                    is ReadyPayload.Native -> uploadDynamicTexture(req, payload.image)
                    is ReadyPayload.Rgba -> uploadOffscreenTexture(payload.preview)
                }
                if (entry == null) {
                    markFailed(req)
                    continue
                }
                resident[req.key] = entry
                while (resident.size > MAX_RESIDENT) {
                    val oldest = resident.entries.iterator().next()
                    releaseEntry(oldest.value)
                    resident.remove(oldest.key)
                }
                val elapsedUs = (System.nanoTime() - uploadStart) / 1_000L
                totalUploads++
                lastUploadUs = elapsedUs
                if (elapsedUs > maxUploadUs) maxUploadUs = elapsedUs
                uploaded++
            } catch (e: Exception) {
                payload.close()
                markFailed(req)
                LOGGER.debug("Failed to upload preview texture: {}", e.message)
            }
        }

        val now = System.nanoTime()
        queued.entries.removeIf { now - it.value.lastSeenNs > STALE_NS }
        while (active.size < MAX_CONCURRENT && queued.isNotEmpty()) {
            val req = queued.values.maxBy { it.lastSeenNs }
            queued.remove(req.key)
            active[req.key] = req
            val useOpenGlDynamic = openGlBackend
            req.job = scope.launch {
                var decoded: ReadyPayload? = null
                try {
                    val decodeStart = System.nanoTime()
                    val bytes = fetchBytes(req.key.url) ?: error("Preview fetch returned null")
                    require(bytes.size <= MAX_BYTES) { "Preview image exceeds 5 MiB" }
                    ensureActive()
                    decoded = if (useOpenGlDynamic) {
                        val processed = PreviewImageProcessor.process(
                            rawBytes = bytes,
                            stageRgb = OpenSchematicPalette.stageRgb(req.key.dark),
                        )
                        ensureActive()
                        ReadyPayload.Native(NativeImage.read(processed.pngBytes))
                    } else {
                        val processed = PreviewImageProcessor.processRgba(
                            rawBytes = bytes,
                            stageRgb = OpenSchematicPalette.stageRgb(req.key.dark),
                        )
                        ensureActive()
                        ReadyPayload.Rgba(processed)
                    }
                    lastDecodeMs = (System.nanoTime() - decodeStart) / 1_000_000L
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    LOGGER.debug("Preview unavailable for {}: {}", req.key.key, e.message)
                } finally {
                    val payload = decoded
                    mc.execute {
                        if (req.generation != generation || active[req.key] !== req) {
                            payload?.close()
                        } else {
                            if (payload == null) markFailed(req)
                            ready.addLast(req to payload)
                        }
                    }
                }
            }
        }
    }

    private fun uploadDynamicTexture(req: FetchRequest, image: NativeImage): TextureEntry? {
        var tex: DynamicTexture? = null
        try {
            val modeTag = if (req.key.dark) "dark" else "light"
            val digest = MessageDigest.getInstance("SHA-256")
                .digest("${req.key.key}\n${req.key.url}\n$modeTag".toByteArray())
                .joinToString("") { "%02x".format(it) }
            val id = Identifier.fromNamespaceAndPath("openschematic_connector", "preview/$digest")
            val w = image.width
            val h = image.height
            tex = DynamicTexture({ "OpenSchematic preview" }, image)
            mc.textureManager.register(id, tex)
            val glId = ClientCompat.glTextureId(tex)
            if (glId == 0) {
                mc.textureManager.release(id)
                return null
            }
            return TextureEntry(id, glId, w, h)
        } catch (e: Exception) {
            if (tex != null) tex.close() else image.close()
            throw e
        }
    }

    private fun uploadOffscreenTexture(preview: PreviewImageProcessor.RgbaPreview): TextureEntry? {
        val glId = ClientCompat.uploadOffscreenGlTexture(preview.rgbaBytes, preview.width, preview.height)
        if (glId == 0) return null
        return TextureEntry(id = null, glId = glId, width = preview.width, height = preview.height)
    }

    private fun releaseEntry(entry: TextureEntry) {
        if (entry.id != null) {
            mc.textureManager.release(entry.id)
        } else if (entry.glId > 0) {
            if (!ClientCompat.deleteOffscreenGlTexture(entry.glId)) {
                pendingOffscreenDeletes.addLast(entry.glId)
            }
        }
    }

    fun clear() {
        generation++
        active.values.forEach { it.job?.cancel() }
        active.clear()
        queued.clear()
        failed.clear()
        ready.forEach { it.second?.close() }
        ready.clear()
        resident.values.forEach(::releaseEntry)
        resident.clear()
    }

    private fun markFailed(req: FetchRequest) {
        failed[req.key] = System.nanoTime()
        while (failed.size > MAX_RESIDENT) failed.remove(failed.keys.first())
    }

    companion object {
        private val LOGGER = LoggerFactory.getLogger("openschematic-preview")
        private const val MAX_QUEUED = 32
        private const val MAX_CONCURRENT = 2
        private const val MAX_RESIDENT = 128
        private const val MAX_BYTES = 5 * 1024 * 1024
        private const val UPLOAD_BUDGET_NS = 1_500_000L
        private const val STALE_NS = 2_000_000_000L
        private const val RETRY_NS = 30_000_000_000L
    }
}
