package org.openschematic.connector.fabric.client.preview

import com.mojang.blaze3d.platform.NativeImage
import net.minecraft.client.Minecraft
import net.minecraft.client.renderer.texture.DynamicTexture
import org.openschematic.connector.fabric.client.compat.ClientCompat
//? if >=1.21.9 {
import net.minecraft.resources.Identifier
//?} else {
/*import net.minecraft.resources.ResourceLocation as Identifier
*///?}
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Manages Minecraft-drawn offscreen schematic previews and `32x32` block/item icons:
 * - **0 Hz when idle**: only schedules a worker render when a build changes, camera orbits/presets change, or Y-slice changes.
 * - **Zero render-thread stalls**: schematic NBT parsing, culling, and textured quad rasterization run on a dedicated
 *   background worker; the client render thread only extracts unique palette models once per build (<0.5 ms) and uploads
 *   the finished RGBA8 texture via [ClientCompat] (supporting both OpenGL 1.21.8-26.3 and 26.3 Vulkan).
 * - **Latest-request-wins**: superseding orbit drag frames render at half resolution (~16 Hz) and snap to full resolution
 *   shortly after dragging stops.
 */
class MinecraftPreviewService(
    private val runOnClient: (() -> Unit) -> Unit,
    val nativeTransport: PanelLibNativeImageTransport,
) {
    private val worker: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "openschematic-preview-worker").apply { isDaemon = true }
    }
    private val extractor = MinecraftModelExtractor()

    @Volatile var activeSchematic: ParsedSchematic? = null
        private set
    @Volatile private var activeModels: Array<ExtractedBlockModel?>? = null
    @Volatile var activeBuildKey: String? = null
        private set
    @Volatile var camera: PreviewCamera = PreviewCamera.DEFAULT
        private set
    @Volatile var darkTheme: Boolean = true
    @Volatile var rendering: Boolean = false
        private set

    // Texture upload state (GL texture ID usable directly in panel-lib's ui.interactiveImage)
    private val flowPreviewTexId: Identifier =
        Identifier.fromNamespaceAndPath("openschematic_connector", "preview/flow_live")

    private var dynamicTexture: DynamicTexture? = null
    private var offscreenGlTexId: Int = 0
    private var offscreenGlCtx: Long = 0L
    @Volatile var textureId: Int = 0
        private set
    @Volatile var textureWidth: Int = 0
        private set
    @Volatile var textureHeight: Int = 0
        private set

    private val requestSeq = AtomicLong(0L)
    @Volatile private var pendingUpload: RenderedPreviewFrame? = null
    @Volatile private var isDraggingOrbit: Boolean = false
    @Volatile private var lastDragRenderMs: Long = 0L
    @Volatile private var dragSettleAtMs: Long = 0L
    @Volatile private var pendingOrbitRender: Boolean = false
    @Volatile private var orbitWindowUntilMs: Long = 0L
    @Volatile private var bigBuildWindowUntilMs: Long = 0L
    private var lastFrameTickNs: Long = 0L

    // Cached 32x32 block & item icons pushed to NativeImageTransport
    private val iconCache = ConcurrentHashMap<String, ByteBuffer>()
    @Volatile var thumbnailGen: Long = 0L
        private set
    @Volatile var thumbnailSummary: String = ""
        private set

    // Telemetry exposed via /oscc perf
    private val rendersCompleted = AtomicInteger(0)
    @Volatile var lastWorkerRenderMs: Double = 0.0
        private set
    @Volatile var lastUploadUs: Long = 0L
        private set
    @Volatile var worstClientTickUsWhileOrbiting: Long = 0L
        private set
    @Volatile var worstClientTickUsWhileBigBuild: Long = 0L
        private set
    @Volatile var worstOrbitFrameMs: Double = 0.0
        private set
    @Volatile var worstBigBuildFrameMs: Double = 0.0
        private set
    @Volatile var lastVisibleBlocks: Int = 0
        private set
    @Volatile var lastBigBuildBlocks: Int = 0
        private set
    @Volatile var lastBigBuildWorkerMs: Double = 0.0
        private set

    fun iconsRenderedCount(): Int = iconCache.size
    fun unknownBlocksDegraded(): Int = extractor.unknownBlocksDegraded

    /**
     * Loads a new schematic from `.litematic` / `.schem` bytes on the worker thread, extracts unique palette models once
     * on the client thread, renders both the interactive preview panel image and a `240x150` (480x300) node thumbnail,
     * and pushes block icons for the build's palette to [nativeTransport].
     */
    fun loadFromSchematicBytes(
        buildKey: String,
        bytes: ByteArray,
        dark: Boolean,
        outputNodeId: String = "out",
    ) {
        darkTheme = dark
        val seq = requestSeq.incrementAndGet()
        rendering = true
        worker.submit {
            val parsed = PreviewSchematicParser.parse(bytes)
            if (parsed == null) {
                runOnClient {
                    if (requestSeq.get() == seq) rendering = false
                }
                return@submit
            }
            // Extract unique palette models on client thread (<0.5 ms for typical 10-80 unique block states)
            runOnClient {
                val t0 = System.nanoTime()
                val models = extractor.extractPalette(parsed.palette)
                val extractUs = (System.nanoTime() - t0) / 1000L
                if (parsed.nonAirCount >= 10_000) {
                    worstClientTickUsWhileBigBuild = max(worstClientTickUsWhileBigBuild, extractUs)
                }
                if (requestSeq.get() != seq) return@runOnClient
                val isSameBuild = activeBuildKey == buildKey
                activeBuildKey = buildKey
                activeSchematic = parsed
                activeModels = models
                // Preserve user's camera angle when re-running the same flow; reset Y-slice if out of bounds
                val curSlice = camera.ySlice
                if (!isSameBuild) {
                    camera = PreviewCamera.DEFAULT
                } else if (curSlice != null && curSlice >= parsed.height) {
                    camera = camera.copy(ySlice = parsed.height - 1)
                }
                scheduleRender(draft = false, alsoPushThumbnailNode = outputNodeId)
                // Warm up 32x32 block icons for the palette off-thread
                warmBlockIconsAsync(models)
            }
        }
    }

    /**
     * Loads a pre-parsed [ParsedSchematic] directly (used for synthetic big-build & unknown-block benchmark tests).
     */
    fun loadParsedSchematic(buildKey: String, parsed: ParsedSchematic, dark: Boolean) {
        darkTheme = dark
        val seq = requestSeq.incrementAndGet()
        rendering = true
        runOnClient {
            val t0 = System.nanoTime()
            val models = extractor.extractPalette(parsed.palette)
            val extractUs = (System.nanoTime() - t0) / 1000L
            if (parsed.nonAirCount >= 10_000) {
                worstClientTickUsWhileBigBuild = max(worstClientTickUsWhileBigBuild, extractUs)
                bigBuildWindowUntilMs = System.currentTimeMillis() + 1200L
            }
            if (requestSeq.get() != seq) return@runOnClient
            activeBuildKey = buildKey
            activeSchematic = parsed
            activeModels = models
            camera = PreviewCamera.DEFAULT
            scheduleRender(draft = false, alsoPushThumbnailNode = "out")
            warmBlockIconsAsync(models)
        }
    }

    /** Orbit drag handler wired directly to `ui.interactiveImage(onDrag = ...)`. */
    fun onOrbitDrag(dx: Float, dy: Float, button: Int) {
        if (activeSchematic == null || button != 0) return
        camera = camera.copy(
            yawDeg = (camera.yawDeg - dx * 0.65f) % 360f,
            pitchDeg = (camera.pitchDeg + dy * 0.55f).coerceIn(-85f, 85f),
        )
        isDraggingOrbit = true
        pendingOrbitRender = true
        val now = System.currentTimeMillis()
        dragSettleAtMs = now + 140L
        orbitWindowUntilMs = now + 500L
    }

    /** Wheel zoom handler wired directly to `ui.interactiveImage(onWheel = ...)`. */
    fun onOrbitWheel(delta: Float) {
        if (activeSchematic == null) return
        val factor = if (delta > 0f) 1.12f else 1f / 1.12f
        camera = camera.copy(zoom = (camera.zoom * factor).coerceIn(0.35f, 4.5f))
        isDraggingOrbit = true
        pendingOrbitRender = true
        val now = System.currentTimeMillis()
        dragSettleAtMs = now + 140L
        orbitWindowUntilMs = now + 500L
    }

    fun applyPreset(preset: PreviewCamera) {
        camera = preset.copy(ySlice = camera.ySlice)
        isDraggingOrbit = false
        pendingOrbitRender = false
        scheduleRender(draft = false)
    }

    fun setYSlice(ySlice: Int?) {
        val sch = activeSchematic
        val clamped = if (ySlice == null || sch == null || ySlice >= sch.height - 1) null else ySlice.coerceAtLeast(0)
        if (camera.ySlice == clamped) return
        camera = camera.copy(ySlice = clamped)
        scheduleRender(draft = false)
    }

    fun setTheme(dark: Boolean) {
        if (darkTheme == dark) return
        darkTheme = dark
        if (activeSchematic != null) {
            scheduleRender(draft = false)
        }
    }

    /** Generates or retrieves a `32x32` Minecraft block/item icon as tight `BGRA8` and pushes it to [nativeTransport]. */
    fun ensureIcon(id: String, isItem: Boolean = false, sizePx: Int = 32) {
        val clean = id.trim().lowercase().substringBefore('[')
        if (clean.isEmpty()) return
        val norm = if (':' in clean) clean else "minecraft:$clean"
        val key = (if (isItem) "item:" else "block:") + norm
        if (iconCache.containsKey(key)) return
        runOnClient {
            if (isItem) {
                val sprite = extractor.extractItemSprite(norm)
                if (sprite != null) {
                    worker.submit {
                        val buf = SchematicPreviewRenderer.renderItemIconBgra(sprite, sizePx)
                        iconCache[key] = buf
                        nativeTransport.putImage(key, sizePx, sizePx, buf)
                    }
                    return@runOnClient
                }
            }
            val model = extractor.extractBlockModel(norm)
            worker.submit {
                val buf = SchematicPreviewRenderer.renderBlockIconBgra(model, sizePx)
                iconCache[key] = buf
                nativeTransport.putImage(key, sizePx, sizePx, buf)
            }
        }
    }

    /** Called every rendered frame (via `mod.frameHook`) and client tick; does zero work while idle. */
    fun tick(fromFrameHook: Boolean = false) {
        val now = System.currentTimeMillis()
        if (fromFrameHook) {
            val nowNs = System.nanoTime()
            if (lastFrameTickNs != 0L) {
                val deltaMs = (nowNs - lastFrameTickNs) / 1_000_000.0
                if (deltaMs in 0.1..500.0) {
                    if (now <= orbitWindowUntilMs) {
                        worstOrbitFrameMs = max(worstOrbitFrameMs, deltaMs)
                    }
                    if (now <= bigBuildWindowUntilMs) {
                        worstBigBuildFrameMs = max(worstBigBuildFrameMs, deltaMs)
                    }
                }
            }
            lastFrameTickNs = nowNs
        }
        if (pendingOrbitRender && now - lastDragRenderMs >= 60L) {
            pendingOrbitRender = false
            lastDragRenderMs = now
            scheduleRender(draft = true)
        } else if (isDraggingOrbit && now >= dragSettleAtMs) {
            isDraggingOrbit = false
            scheduleRender(draft = false)
        }

        val frame = pendingUpload
        if (frame != null) {
            pendingUpload = null
            uploadFrameOnRenderThread(frame)
        }
    }

    fun onResourceReload() {
        extractor.invalidateAll()
        iconCache.clear()
        val sch = activeSchematic ?: return
        runOnClient {
            activeModels = extractor.extractPalette(sch.palette)
            scheduleRender(draft = false)
        }
    }

    fun shutdown() {
        worker.shutdownNow()
        runCatching { dynamicTexture?.close() }
        dynamicTexture = null
        if (offscreenGlTexId != 0) {
            runCatching { ClientCompat.deleteOffscreenGlTexture(offscreenGlTexId) }
            offscreenGlTexId = 0
        }
        textureId = 0
    }

    fun perfSummary(): String = buildString {
        append("FlowPreview renders=").append(rendersCompleted.get())
        append(" lastWorker=").append((lastWorkerRenderMs * 10.0).roundToInt() / 10.0).append("ms")
        append(" lastUpload=").append(lastUploadUs).append("us")
        append(" worstOrbitTick=").append(worstClientTickUsWhileOrbiting).append("us")
        append(" worstOrbitFrame=").append((worstOrbitFrameMs * 10.0).roundToInt() / 10.0).append("ms")
        append(" worstBigTick=").append(worstClientTickUsWhileBigBuild).append("us")
        append(" worstBigFrame=").append((worstBigBuildFrameMs * 10.0).roundToInt() / 10.0).append("ms")
        if (lastBigBuildBlocks > 0) {
            append(" bigBuild=").append(lastBigBuildBlocks).append("blk/")
                .append((lastBigBuildWorkerMs * 10.0).roundToInt() / 10.0).append("ms")
        }
        append(" icons=").append(iconCache.size)
        append(" unknownDegraded=").append(extractor.unknownBlocksDegraded)
    }

    private fun scheduleRender(draft: Boolean, alsoPushThumbnailNode: String? = null) {
        val sch = activeSchematic ?: return
        val models = activeModels ?: return
        val camSnapshot = camera
        val dark = darkTheme
        val seq = requestSeq.incrementAndGet()
        val w = if (draft) 280 else 560
        val h = if (draft) 175 else 350
        val bgRgb = if (dark) 0x141413 else 0xF7F7F5
        rendering = true

        worker.submit {
            if (requestSeq.get() != seq) return@submit
            val frame = SchematicPreviewRenderer.renderSchematic(
                schematic = sch,
                models = models,
                camera = camSnapshot,
                width = w,
                height = h,
                bgRgb = bgRgb,
                draftDuringDrag = draft,
            )
            if (requestSeq.get() != seq) return@submit
            lastWorkerRenderMs = frame.renderTimeMs
            lastVisibleBlocks = frame.visibleBlocksRendered
            if (sch.nonAirCount >= 10_000) {
                lastBigBuildBlocks = sch.nonAirCount
                lastBigBuildWorkerMs = frame.renderTimeMs
            }
            rendersCompleted.incrementAndGet()
            pendingUpload = frame
            if (alsoPushThumbnailNode != null) {
                val thumb = SchematicPreviewRenderer.renderSchematic(
                    schematic = sch,
                    models = models,
                    camera = PreviewCamera.ISO,
                    width = 240,
                    height = 150,
                    bgRgb = null,
                    draftDuringDrag = false,
                )
                nativeTransport.putImage("node:$alsoPushThumbnailNode", thumb.width, thumb.height, thumb.bgra)
                thumbnailSummary = "${sch.width}×${sch.height}×${sch.length} · ${sch.nonAirCount} blocks"
                thumbnailGen += 1L
            }
        }
    }

    private fun warmBlockIconsAsync(models: Array<ExtractedBlockModel?>) {
        worker.submit {
            var count = 0
            for (m in models) {
                if (m == null) continue
                val key = "block:${m.stateKey.substringBefore('[')}"
                if (iconCache.containsKey(key)) continue
                val buf = SchematicPreviewRenderer.renderBlockIconBgra(m, 32)
                iconCache[key] = buf
                nativeTransport.putImage(key, 32, 32, buf)
                if (++count >= 24) break
            }
        }
    }

    private fun uploadFrameOnRenderThread(frame: RenderedPreviewFrame) {
        val t0 = System.nanoTime()
        if (ClientCompat.isOpenGlBackend()) {
            val img = NativeImage(frame.width, frame.height, false)
            var off = 0
            for (y in 0 until frame.height) {
                for (x in 0 until frame.width) {
                    val r = frame.rgba[off++].toInt() and 0xFF
                    val g = frame.rgba[off++].toInt() and 0xFF
                    val b = frame.rgba[off++].toInt() and 0xFF
                    val a = frame.rgba[off++].toInt() and 0xFF
                    img.setPixel(x, y, (a shl 24) or (r shl 16) or (g shl 8) or b)
                }
            }
            val mc = Minecraft.getInstance()
            runCatching { mc.textureManager.release(flowPreviewTexId) }
            runCatching { dynamicTexture?.close() }
            val tex = DynamicTexture({ "openschematic_flow_preview" }, img)
            mc.textureManager.register(flowPreviewTexId, tex)
            dynamicTexture = tex
            textureId = ClientCompat.glTextureId(tex)
            textureWidth = frame.width
            textureHeight = frame.height
        } else {
            // 26.3 Vulkan: upload directly into panel-lib's hidden offscreen GL context via ClientCompat.
            val curCtx = ClientCompat.currentOffscreenGlContext()
            if (curCtx == 0L) {
                // Retry on next frame once panel-lib's offscreen GL context is active.
                pendingUpload = frame
                return
            }
            if (offscreenGlCtx != 0L && offscreenGlCtx != curCtx) {
                offscreenGlTexId = 0
            }
            offscreenGlCtx = curCtx
            if (offscreenGlTexId != 0) {
                runCatching { ClientCompat.deleteOffscreenGlTexture(offscreenGlTexId) }
                offscreenGlTexId = 0
            }
            val uploaded = ClientCompat.uploadOffscreenGlTexture(frame.rgba, frame.width, frame.height)
            if (uploaded != 0) {
                offscreenGlTexId = uploaded
                textureId = uploaded
                textureWidth = frame.width
                textureHeight = frame.height
            }
        }
        rendering = false
        val uploadUs = (System.nanoTime() - t0) / 1000L
        lastUploadUs = uploadUs
        val now = System.currentTimeMillis()
        if (isDraggingOrbit || pendingOrbitRender || now <= orbitWindowUntilMs) {
            worstClientTickUsWhileOrbiting = max(worstClientTickUsWhileOrbiting, uploadUs)
        }
        if ((activeSchematic?.nonAirCount ?: 0) >= 10_000 || now <= bigBuildWindowUntilMs) {
            worstClientTickUsWhileBigBuild = max(worstClientTickUsWhileBigBuild, uploadUs)
        }
    }
}
