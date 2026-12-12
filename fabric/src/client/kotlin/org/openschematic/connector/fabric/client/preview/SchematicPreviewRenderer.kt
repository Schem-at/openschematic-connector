package org.openschematic.connector.fabric.client.preview

import net.minecraft.core.Direction
import java.nio.ByteBuffer
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

data class PreviewCamera(
    val yawDeg: Float = 42f,
    val pitchDeg: Float = 28f,
    val zoom: Float = 1.05f,
    val orthographic: Boolean = false,
    /** Optional max Y layer (inclusive, 0-based); null shows the entire build. */
    val ySlice: Int? = null,
) {
    companion object {
        val DEFAULT = PreviewCamera(yawDeg = 42f, pitchDeg = 28f, zoom = 1.05f, orthographic = false)
        val ISO = PreviewCamera(yawDeg = 45f, pitchDeg = 35.264f, zoom = 1.05f, orthographic = true)
        val FRONT = PreviewCamera(yawDeg = 0f, pitchDeg = 8f, zoom = 1.08f, orthographic = true)
        val TOP = PreviewCamera(yawDeg = 0f, pitchDeg = 88f, zoom = 1.05f, orthographic = true)
    }
}

class RenderedPreviewFrame(
    val width: Int,
    val height: Int,
    /** Straight RGBA8 top-row-first bytes for `ClientCompat.uploadRgbaTexture` / `ui.interactiveImage`. */
    val rgba: ByteArray,
    /** Tight BGRA8 top-row-first direct buffer for `NativeImageTransport` / GPUI `RenderImage`. */
    val bgra: ByteBuffer,
    val renderTimeMs: Double,
    val visibleBlocksRendered: Int,
)

/**
 * Pure worker-thread textured quad rasterizer that renders [ParsedSchematic] builds using Minecraft's own extracted
 * [ExtractedBlockModel] quads, resource-pack [SpritePixels], and biome tints — never touching the render thread.
 */
object SchematicPreviewRenderer {
    // Direction ordinal shading factors matching Minecraft's classic baked lighting feel:
    // DOWN(0), UP(1), NORTH(2), SOUTH(3), WEST(4), EAST(5)
    private val FACE_SHADE = floatArrayOf(0.54f, 1.00f, 0.82f, 0.86f, 0.72f, 0.78f)
    private val DIR_DX = intArrayOf(0, 0, 0, 0, -1, 1)
    private val DIR_DY = intArrayOf(-1, 1, 0, 0, 0, 0)
    private val DIR_DZ = intArrayOf(0, 0, -1, 1, 0, 0)

    private const val LARGE_BUILD_SURFACE_BUDGET = 36_000

    /**
     * Renders [schematic] at [width]x[height] using [models] (already extracted on client thread).
     * Pass [bgRgb] as `0xRRGGBB` (or `null` for transparent alpha = 0).
     */
    fun renderSchematic(
        schematic: ParsedSchematic,
        models: Array<ExtractedBlockModel?>,
        camera: PreviewCamera,
        width: Int,
        height: Int,
        bgRgb: Int? = null,
        draftDuringDrag: Boolean = false,
    ): RenderedPreviewFrame {
        val t0 = System.nanoTime()
        val w = width.coerceIn(32, 1280)
        val h = height.coerceIn(32, 800)
        val colorBuf = IntArray(w * h)
        if (bgRgb != null) {
            colorBuf.fill((0xFF shl 24) or (bgRgb and 0xFFFFFF))
        }
        val depthBuf = FloatArray(w * h) { Float.NEGATIVE_INFINITY }

        val maxY = (camera.ySlice ?: (schematic.height - 1)).coerceIn(0, schematic.height - 1)
        val effectiveHeight = (maxY + 1).coerceAtLeast(1)

        // Precompute opaque mask per palette entry for fast 6-neighbor culling.
        val opaquePalette = BooleanArray(models.size) { idx -> models[idx]?.isFullOpaqueCube == true }

        // Compute tight visible bounding box & count surface blocks (with automatic stride for huge builds).
        val sx = schematic.width
        val sz = schematic.length
        val stride = chooseStride(schematic, opaquePalette, maxY, draftDuringDrag)

        val cx = sx * 0.5f
        val cy = effectiveHeight * 0.5f
        val cz = sz * 0.5f
        val diag = sqrt((sx * sx + effectiveHeight * effectiveHeight + sz * sz).toFloat()).coerceAtLeast(1.5f)

        val cam = CameraBasis.from(camera, cx, cy, cz, diag, w, h)

        val translucentList = ArrayList<TranslucentItem>(128)
        var renderedBlocks = 0

        var y = 0
        while (y <= maxY) {
            var z = 0
            while (z < sz) {
                var x = 0
                while (x < sx) {
                    val palId = schematic.blockAt(x, y, z)
                    if (palId > 0 && palId < models.size) {
                        val model = models[palId]
                        if (model != null && model.quads.isNotEmpty()) {
                            var anyVisible = false
                            for (quad in model.quads) {
                                val cf = quad.cullFace
                                if (cf in 0..5) {
                                    // Neighbor occlusion culling (skip cut top face when y == maxY so Y-slice exposes interior)
                                    val nx = x + DIR_DX[cf] * stride
                                    val ny = y + DIR_DY[cf] * stride
                                    val nz = z + DIR_DZ[cf] * stride
                                    if (ny <= maxY) {
                                        val nbId = schematic.blockAt(nx, ny, nz)
                                        if (nbId > 0 && nbId < opaquePalette.size && opaquePalette[nbId]) {
                                            continue
                                        }
                                    }
                                    // Back-face culling for directional faces
                                    if (cam.isFaceBackFacing(cf, x + 0.5f, y + 0.5f, z + 0.5f)) {
                                        continue
                                    }
                                }
                                anyVisible = true
                                if (quad.translucent) {
                                    val depthKey = cam.depthOf(x + 0.5f, y + 0.5f, z + 0.5f)
                                    translucentList += TranslucentItem(x.toFloat(), y.toFloat(), z.toFloat(), stride.toFloat(), quad, depthKey)
                                } else {
                                    rasterizeQuad(
                                        quad = quad,
                                        bx = x.toFloat(),
                                        by = y.toFloat(),
                                        bz = z.toFloat(),
                                        scale = stride.toFloat(),
                                        cam = cam,
                                        w = w,
                                        h = h,
                                        colorBuf = colorBuf,
                                        depthBuf = depthBuf,
                                        blend = false,
                                    )
                                }
                            }
                            if (anyVisible) renderedBlocks++
                        }
                    }
                    x += stride
                }
                z += stride
            }
            y += stride
        }

        // Painter-sort translucent quads back-to-front (smaller depth = further from camera).
        if (translucentList.isNotEmpty()) {
            translucentList.sortBy { it.depth }
            for (item in translucentList) {
                rasterizeQuad(
                    quad = item.quad,
                    bx = item.bx,
                    by = item.by,
                    bz = item.bz,
                    scale = item.scale,
                    cam = cam,
                    w = w,
                    h = h,
                    colorBuf = colorBuf,
                    depthBuf = depthBuf,
                    blend = true,
                )
            }
        }

        val (rgba, bgra) = packBuffers(colorBuf)
        val elapsedMs = (System.nanoTime() - t0) / 1_000_000.0
        return RenderedPreviewFrame(
            width = w,
            height = h,
            rgba = rgba,
            bgra = bgra,
            renderTimeMs = elapsedMs,
            visibleBlocksRendered = renderedBlocks,
        )
    }

    /**
     * Renders a crisp `sizePx x sizePx` isometric 3D icon for a single Minecraft block model (transparent background),
     * returning a tight direct `BGRA8` buffer ready for `NativeImageTransport` / GPUI `RenderImage`.
     */
    fun renderBlockIconBgra(model: ExtractedBlockModel, sizePx: Int = 32): ByteBuffer {
        val s = sizePx.coerceIn(16, 128)
        val colorBuf = IntArray(s * s)
        val depthBuf = FloatArray(s * s) { Float.NEGATIVE_INFINITY }
        val cam = CameraBasis.from(
            camera = PreviewCamera(yawDeg = 45f, pitchDeg = 30f, zoom = 1.08f, orthographic = true),
            cx = 0.5f,
            cy = 0.5f,
            cz = 0.5f,
            diag = 1.65f,
            w = s,
            h = s,
        )
        val translucent = ArrayList<ExtractedQuad>()
        for (q in model.quads) {
            if (q.cullFace in 0..5 && cam.isFaceBackFacing(q.cullFace, 0.5f, 0.5f, 0.5f)) continue
            if (q.translucent) {
                translucent += q
            } else {
                rasterizeQuad(q, 0f, 0f, 0f, 1f, cam, s, s, colorBuf, depthBuf, blend = false)
            }
        }
        for (q in translucent) {
            rasterizeQuad(q, 0f, 0f, 0f, 1f, cam, s, s, colorBuf, depthBuf, blend = true)
        }
        return packBgraOnly(colorBuf)
    }

    /** Scales a 2D item [SpritePixels] nearest-neighbor into a `sizePx x sizePx` direct `BGRA8` icon buffer. */
    fun renderItemIconBgra(sprite: SpritePixels, sizePx: Int = 32): ByteBuffer {
        val s = sizePx.coerceIn(16, 128)
        val bgra = ByteBuffer.allocateDirect(s * s * 4)
        for (y in 0 until s) {
            val sy = (y * sprite.height) / s
            for (x in 0 until s) {
                val sx = (x * sprite.width) / s
                val argb = sprite.argb[sy * sprite.width + sx]
                bgra.put((argb and 0xFF).toByte())         // B
                bgra.put(((argb ushr 8) and 0xFF).toByte()) // G
                bgra.put(((argb ushr 16) and 0xFF).toByte()) // R
                bgra.put(((argb ushr 24) and 0xFF).toByte()) // A
            }
        }
        bgra.flip()
        return bgra
    }

    private fun chooseStride(
        schematic: ParsedSchematic,
        opaquePalette: BooleanArray,
        maxY: Int,
        draftDuringDrag: Boolean,
    ): Int {
        if (schematic.nonAirCount < 12_000) return 1
        // Quick sampled surface estimate without scanning every block on giant schematics
        val sx = schematic.width
        val sz = schematic.length
        val sampleStep = if (schematic.nonAirCount > 80_000) 2 else 1
        var surfaceEstimate = 0
        var y = 0
        while (y <= maxY) {
            var z = 0
            while (z < sz) {
                var x = 0
                while (x < sx) {
                    val id = schematic.blockAt(x, y, z)
                    if (id > 0) {
                        val fullyEnclosed =
                            y < maxY &&
                                isOpaque(schematic.blockAt(x + 1, y, z), opaquePalette) &&
                                isOpaque(schematic.blockAt(x - 1, y, z), opaquePalette) &&
                                isOpaque(schematic.blockAt(x, y + 1, z), opaquePalette) &&
                                isOpaque(schematic.blockAt(x, y - 1, z), opaquePalette) &&
                                isOpaque(schematic.blockAt(x, y, z + 1), opaquePalette) &&
                                isOpaque(schematic.blockAt(x, y, z - 1), opaquePalette)
                        if (!fullyEnclosed) surfaceEstimate++
                    }
                    x += sampleStep
                }
                z += sampleStep
            }
            y += sampleStep
        }
        val estimatedTotal = surfaceEstimate * sampleStep * sampleStep * sampleStep
        val budget = if (draftDuringDrag) LARGE_BUILD_SURFACE_BUDGET / 2 else LARGE_BUILD_SURFACE_BUDGET
        return when {
            estimatedTotal > budget * 8 -> 3
            estimatedTotal > budget -> 2
            else -> 1
        }
    }

    private fun isOpaque(palId: Int, opaquePalette: BooleanArray): Boolean =
        palId > 0 && palId < opaquePalette.size && opaquePalette[palId]

    private class TranslucentItem(
        val bx: Float,
        val by: Float,
        val bz: Float,
        val scale: Float,
        val quad: ExtractedQuad,
        val depth: Float,
    )

    private class CameraBasis(
        val cx: Float, val cy: Float, val cz: Float,
        val rx: Float, val ry: Float, val rz: Float,
        val ux: Float, val uy: Float, val uz: Float,
        val bx: Float, val by: Float, val bz: Float, // -forward (pointing toward eye)
        val eyeX: Float, val eyeY: Float, val eyeZ: Float,
        val dist: Float,
        val scale: Float,
        val halfW: Float,
        val halfH: Float,
        val orthographic: Boolean,
    ) {
        fun depthOf(wx: Float, wy: Float, wz: Float): Float {
            val dx = wx - cx
            val dy = wy - cy
            val dz = wz - cz
            val vz = dx * bx + dy * by + dz * bz
            return if (orthographic) vz else 1f / (dist - vz).coerceAtLeast(0.05f)
        }

        fun isFaceBackFacing(dirOrd: Int, fx: Float, fy: Float, fz: Float): Boolean {
            val nx = DIR_DX[dirOrd].toFloat()
            val ny = DIR_DY[dirOrd].toFloat()
            val nz = DIR_DZ[dirOrd].toFloat()
            return if (orthographic) {
                (nx * bx + ny * by + nz * bz) < -0.02f
            } else {
                val vx = eyeX - fx
                val vy = eyeY - fy
                val vz = eyeZ - fz
                (nx * vx + ny * vy + nz * vz) < -0.02f
            }
        }

        companion object {
            fun from(
                camera: PreviewCamera,
                cx: Float,
                cy: Float,
                cz: Float,
                diag: Float,
                w: Int,
                h: Int,
            ): CameraBasis {
                val yaw = camera.yawDeg * (PI.toFloat() / 180f)
                val pitch = camera.pitchDeg.coerceIn(-89f, 89f) * (PI.toFloat() / 180f)
                val sy = sin(yaw)
                val cyw = cos(yaw)
                val sp = sin(pitch)
                val cp = cos(pitch)

                // -forward (from target toward eye)
                val bx = sy * cp
                val by = sp
                val bz = cyw * cp

                val rx = cyw
                val ry = 0f
                val rz = -sy

                val ux = -sy * sp
                val uy = cp
                val uz = -cyw * sp

                val zoom = camera.zoom.coerceIn(0.25f, 6f)
                val dist = diag * 1.60f / zoom
                val scale = if (camera.orthographic) {
                    min(w, h) * 0.80f * zoom / diag
                } else {
                    min(w, h) * 1.25f
                }
                return CameraBasis(
                    cx = cx, cy = cy, cz = cz,
                    rx = rx, ry = ry, rz = rz,
                    ux = ux, uy = uy, uz = uz,
                    bx = bx, by = by, bz = bz,
                    eyeX = cx + bx * dist,
                    eyeY = cy + by * dist,
                    eyeZ = cz + bz * dist,
                    dist = dist,
                    scale = scale,
                    halfW = w * 0.5f,
                    halfH = h * 0.5f,
                    orthographic = camera.orthographic,
                )
            }
        }
    }

    private fun rasterizeQuad(
        quad: ExtractedQuad,
        bx: Float,
        by: Float,
        bz: Float,
        scale: Float,
        cam: CameraBasis,
        w: Int,
        h: Int,
        colorBuf: IntArray,
        depthBuf: FloatArray,
        blend: Boolean,
    ) {
        val wx0 = bx + quad.x0 * scale; val wy0 = by + quad.y0 * scale; val wz0 = bz + quad.z0 * scale
        val wx1 = bx + quad.x1 * scale; val wy1 = by + quad.y1 * scale; val wz1 = bz + quad.z1 * scale
        val wx2 = bx + quad.x2 * scale; val wy2 = by + quad.y2 * scale; val wz2 = bz + quad.z2 * scale
        val wx3 = bx + quad.x3 * scale; val wy3 = by + quad.y3 * scale; val wz3 = bz + quad.z3 * scale

        val sx0: Float; val sy0: Float; val d0: Float
        val sx1: Float; val sy1: Float; val d1: Float
        val sx2: Float; val sy2: Float; val d2: Float
        val sx3: Float; val sy3: Float; val d3: Float

        if (cam.orthographic) {
            var dx = wx0 - cam.cx; var dy = wy0 - cam.cy; var dz = wz0 - cam.cz
            sx0 = cam.halfW + (dx * cam.rx + dy * cam.ry + dz * cam.rz) * cam.scale
            sy0 = cam.halfH - (dx * cam.ux + dy * cam.uy + dz * cam.uz) * cam.scale
            d0 = dx * cam.bx + dy * cam.by + dz * cam.bz

            dx = wx1 - cam.cx; dy = wy1 - cam.cy; dz = wz1 - cam.cz
            sx1 = cam.halfW + (dx * cam.rx + dy * cam.ry + dz * cam.rz) * cam.scale
            sy1 = cam.halfH - (dx * cam.ux + dy * cam.uy + dz * cam.uz) * cam.scale
            d1 = dx * cam.bx + dy * cam.by + dz * cam.bz

            dx = wx2 - cam.cx; dy = wy2 - cam.cy; dz = wz2 - cam.cz
            sx2 = cam.halfW + (dx * cam.rx + dy * cam.ry + dz * cam.rz) * cam.scale
            sy2 = cam.halfH - (dx * cam.ux + dy * cam.uy + dz * cam.uz) * cam.scale
            d2 = dx * cam.bx + dy * cam.by + dz * cam.bz

            dx = wx3 - cam.cx; dy = wy3 - cam.cy; dz = wz3 - cam.cz
            sx3 = cam.halfW + (dx * cam.rx + dy * cam.ry + dz * cam.rz) * cam.scale
            sy3 = cam.halfH - (dx * cam.ux + dy * cam.uy + dz * cam.uz) * cam.scale
            d3 = dx * cam.bx + dy * cam.by + dz * cam.bz
        } else {
            var dx = wx0 - cam.cx; var dy = wy0 - cam.cy; var dz = wz0 - cam.cz
            var cz = cam.dist - (dx * cam.bx + dy * cam.by + dz * cam.bz); if (cz <= 0.1f) return
            d0 = 1f / cz
            sx0 = cam.halfW + (dx * cam.rx + dy * cam.ry + dz * cam.rz) * cam.scale * d0
            sy0 = cam.halfH - (dx * cam.ux + dy * cam.uy + dz * cam.uz) * cam.scale * d0

            dx = wx1 - cam.cx; dy = wy1 - cam.cy; dz = wz1 - cam.cz
            cz = cam.dist - (dx * cam.bx + dy * cam.by + dz * cam.bz); if (cz <= 0.1f) return
            d1 = 1f / cz
            sx1 = cam.halfW + (dx * cam.rx + dy * cam.ry + dz * cam.rz) * cam.scale * d1
            sy1 = cam.halfH - (dx * cam.ux + dy * cam.uy + dz * cam.uz) * cam.scale * d1

            dx = wx2 - cam.cx; dy = wy2 - cam.cy; dz = wz2 - cam.cz
            cz = cam.dist - (dx * cam.bx + dy * cam.by + dz * cam.bz); if (cz <= 0.1f) return
            d2 = 1f / cz
            sx2 = cam.halfW + (dx * cam.rx + dy * cam.ry + dz * cam.rz) * cam.scale * d2
            sy2 = cam.halfH - (dx * cam.ux + dy * cam.uy + dz * cam.uz) * cam.scale * d2

            dx = wx3 - cam.cx; dy = wy3 - cam.cy; dz = wz3 - cam.cz
            cz = cam.dist - (dx * cam.bx + dy * cam.by + dz * cam.bz); if (cz <= 0.1f) return
            d3 = 1f / cz
            sx3 = cam.halfW + (dx * cam.rx + dy * cam.ry + dz * cam.rz) * cam.scale * d3
            sy3 = cam.halfH - (dx * cam.ux + dy * cam.uy + dz * cam.uz) * cam.scale * d3
        }

        val shade = FACE_SHADE[quad.shadeFace.coerceIn(0, 5)]
        val tintR = ((quad.tintRgb ushr 16) and 0xFF) / 255f * shade
        val tintG = ((quad.tintRgb ushr 8) and 0xFF) / 255f * shade
        val tintB = (quad.tintRgb and 0xFF) / 255f * shade

        rasterizeTri(sx0, sy0, d0, quad.u0, quad.v0, sx1, sy1, d1, quad.u1, quad.v1, sx2, sy2, d2, quad.u2, quad.v2, quad.sprite, tintR, tintG, tintB, w, h, colorBuf, depthBuf, blend)
        rasterizeTri(sx0, sy0, d0, quad.u0, quad.v0, sx2, sy2, d2, quad.u2, quad.v2, sx3, sy3, d3, quad.u3, quad.v3, quad.sprite, tintR, tintG, tintB, w, h, colorBuf, depthBuf, blend)
    }

    private fun rasterizeTri(
        x0: Float, y0: Float, d0: Float, u0: Float, v0: Float,
        x1: Float, y1: Float, d1: Float, u1: Float, v1: Float,
        x2: Float, y2: Float, d2: Float, u2: Float, v2: Float,
        sprite: SpritePixels,
        tintR: Float, tintG: Float, tintB: Float,
        w: Int, h: Int,
        colorBuf: IntArray,
        depthBuf: FloatArray,
        blend: Boolean,
    ) {
        val minX = max(0, floor(min(x0, min(x1, x2))).toInt())
        val maxX = min(w - 1, ceil(max(x0, max(x1, x2))).toInt())
        val minY = max(0, floor(min(y0, min(y1, y2))).toInt())
        val maxY = min(h - 1, ceil(max(y0, max(y1, y2))).toInt())
        if (minX > maxX || minY > maxY) return

        val area = (x1 - x0) * (y2 - y0) - (y1 - y0) * (x2 - x0)
        if (abs(area) < 0.005f) return
        val invArea = 1f / area

        val sw = sprite.width
        val sh = sprite.height
        val sArgb = sprite.argb

        for (py in minY..maxY) {
            val fy = py + 0.5f
            val rowOff = py * w
            for (px in minX..maxX) {
                val fx = px + 0.5f
                val w0 = ((x1 - fx) * (y2 - fy) - (y1 - fy) * (x2 - fx)) * invArea
                val w1 = ((x2 - fx) * (y0 - fy) - (y2 - fy) * (x0 - fx)) * invArea
                val w2 = 1f - w0 - w1
                if (w0 < -1e-4f || w1 < -1e-4f || w2 < -1e-4f) continue

                val depth = w0 * d0 + w1 * d1 + w2 * d2
                val idx = rowOff + px
                if (depth <= depthBuf[idx]) continue

                val u = w0 * u0 + w1 * u1 + w2 * u2
                val v = w0 * v0 + w1 * v1 + w2 * v2
                val tx = (u * sw).toInt().coerceIn(0, sw - 1)
                val ty = (v * sh).toInt().coerceIn(0, sh - 1)
                val tex = sArgb[ty * sw + tx]
                val a = (tex ushr 24) and 0xFF
                if (a < 24) continue
                if (!blend && a < 128) continue

                val r = (((tex ushr 16) and 0xFF) * tintR).toInt().coerceIn(0, 255)
                val g = (((tex ushr 8) and 0xFF) * tintG).toInt().coerceIn(0, 255)
                val b = ((tex and 0xFF) * tintB).toInt().coerceIn(0, 255)

                if (!blend || a >= 250) {
                    depthBuf[idx] = depth
                    colorBuf[idx] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                } else {
                    val dst = colorBuf[idx]
                    val da = (dst ushr 24) and 0xFF
                    if (da == 0) {
                        colorBuf[idx] = (a shl 24) or (r shl 16) or (g shl 8) or b
                    } else {
                        val dr = (dst ushr 16) and 0xFF
                        val dg = (dst ushr 8) and 0xFF
                        val db = dst and 0xFF
                        val invA = 255 - a
                        val or = (r * a + dr * invA) / 255
                        val og = (g * a + dg * invA) / 255
                        val ob = (b * a + db * invA) / 255
                        val oa = min(255, a + (da * invA) / 255)
                        colorBuf[idx] = (oa shl 24) or (or shl 16) or (og shl 8) or ob
                    }
                }
            }
        }
    }

    private fun packBuffers(colorBuf: IntArray): Pair<ByteArray, ByteBuffer> {
        val rgba = ByteArray(colorBuf.size * 4)
        val bgra = ByteBuffer.allocateDirect(colorBuf.size * 4)
        var off = 0
        for (px in colorBuf) {
            val a = ((px ushr 24) and 0xFF).toByte()
            val r = ((px ushr 16) and 0xFF).toByte()
            val g = ((px ushr 8) and 0xFF).toByte()
            val b = (px and 0xFF).toByte()
            rgba[off++] = r
            rgba[off++] = g
            rgba[off++] = b
            rgba[off++] = a
            bgra.put(b)
            bgra.put(g)
            bgra.put(r)
            bgra.put(a)
        }
        bgra.flip()
        return rgba to bgra
    }

    private fun packBgraOnly(colorBuf: IntArray): ByteBuffer {
        val bgra = ByteBuffer.allocateDirect(colorBuf.size * 4)
        for (px in colorBuf) {
            bgra.put((px and 0xFF).toByte())
            bgra.put(((px ushr 8) and 0xFF).toByte())
            bgra.put(((px ushr 16) and 0xFF).toByte())
            bgra.put(((px ushr 24) and 0xFF).toByte())
        }
        bgra.flip()
        return bgra
    }
}
