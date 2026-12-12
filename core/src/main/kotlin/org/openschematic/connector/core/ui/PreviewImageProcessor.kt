package org.openschematic.connector.core.ui

import java.awt.Color
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import javax.imageio.ImageIO
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Off-thread preview framing & cropping so schematic renders fill a 16:10 stage cleanly
 * without horizontal stretching, oversized empty margins, or dark holes on light panels.
 */
object PreviewImageProcessor {

    const val DEFAULT_ASPECT = 16.0 / 10.0
    const val MAX_PIXELS = 4_194_304L
    const val DEFAULT_MAX_WIDTH = 640

    data class ProcessedPreview(
        val pngBytes: ByteArray,
        val width: Int,
        val height: Int,
        val hadTransparency: Boolean,
    )

    data class RgbaPreview(
        val rgbaBytes: ByteArray,
        val width: Int,
        val height: Int,
        val hadTransparency: Boolean,
    )

    private data class RenderedCanvas(
        val image: BufferedImage,
        val hadTransparency: Boolean,
    )

    /**
     * Validates, trims excessive uniform margins, frames to [targetAspect] without distortion,
     * composites transparent cutouts onto [stageRgb], and caps resolution at [maxWidth].
     */
    fun process(
        rawBytes: ByteArray,
        stageRgb: Int,
        targetAspect: Double = DEFAULT_ASPECT,
        maxWidth: Int = DEFAULT_MAX_WIDTH,
    ): ProcessedPreview {
        val rendered = renderCanvas(rawBytes, stageRgb, targetAspect, maxWidth)
        val baos = ByteArrayOutputStream()
        ImageIO.write(rendered.image, "png", baos)
        return ProcessedPreview(
            pngBytes = baos.toByteArray(),
            width = rendered.image.width,
            height = rendered.image.height,
            hadTransparency = rendered.hadTransparency,
        )
    }

    /**
     * Same framing and compositing as [process], returning packed top-to-bottom RGBA8 bytes
     * ready for direct OpenGL upload without a PNG re-encode round-trip.
     */
    fun processRgba(
        rawBytes: ByteArray,
        stageRgb: Int,
        targetAspect: Double = DEFAULT_ASPECT,
        maxWidth: Int = DEFAULT_MAX_WIDTH,
    ): RgbaPreview {
        val rendered = renderCanvas(rawBytes, stageRgb, targetAspect, maxWidth)
        val w = rendered.image.width
        val h = rendered.image.height
        val argb = IntArray(w * h)
        rendered.image.getRGB(0, 0, w, h, argb, 0, w)
        val rgba = ByteArray(w * h * 4)
        var dst = 0
        for (px in argb) {
            rgba[dst++] = ((px ushr 16) and 0xFF).toByte()
            rgba[dst++] = ((px ushr 8) and 0xFF).toByte()
            rgba[dst++] = (px and 0xFF).toByte()
            rgba[dst++] = ((px ushr 24) and 0xFF).toByte()
        }
        return RgbaPreview(
            rgbaBytes = rgba,
            width = w,
            height = h,
            hadTransparency = rendered.hadTransparency,
        )
    }

    private fun renderCanvas(
        rawBytes: ByteArray,
        stageRgb: Int,
        targetAspect: Double,
        maxWidth: Int,
    ): RenderedCanvas {
        verifyDimensions(rawBytes)
        val src = ImageIO.read(ByteArrayInputStream(rawBytes))
            ?: throw IllegalArgumentException("Could not decode preview image")
        val w = src.width
        val h = src.height
        require(w > 0 && h > 0) { "Invalid preview dimensions" }

        val argb = IntArray(w * h)
        src.getRGB(0, 0, w, h, argb, 0, w)

        val corners = intArrayOf(
            argb[0],
            argb[w - 1],
            argb[(h - 1) * w],
            argb[(h - 1) * w + (w - 1)],
        )
        val transparentCorners = corners.count { ((it ushr 24) and 0xFF) < 16 }
        val hasTransparentBorder = transparentCorners >= 3
        val hasAnyAlpha = hasTransparentBorder || argb.any { ((it ushr 24) and 0xFF) < 250 }

        val uniformMatte = if (!hasTransparentBorder && cornersAreUniform(corners, tolerance = 14)) {
            averageRgb(corners)
        } else {
            null
        }

        // Compute tight bounding box of the build subject.
        var minX = w
        var minY = h
        var maxX = -1
        var maxY = -1

        if (hasTransparentBorder) {
            for (y in 0 until h) {
                val row = y * w
                for (x in 0 until w) {
                    val alpha = (argb[row + x] ushr 24) and 0xFF
                    if (alpha >= 16) {
                        if (x < minX) minX = x
                        if (x > maxX) maxX = x
                        if (y < minY) minY = y
                        if (y > maxY) maxY = y
                    }
                }
            }
        } else if (uniformMatte != null) {
            val mr = (uniformMatte ushr 16) and 0xFF
            val mg = (uniformMatte ushr 8) and 0xFF
            val mb = uniformMatte and 0xFF
            for (y in 0 until h) {
                val row = y * w
                for (x in 0 until w) {
                    val px = argb[row + x]
                    val dr = abs(((px ushr 16) and 0xFF) - mr)
                    val dg = abs(((px ushr 8) and 0xFF) - mg)
                    val db = abs((px and 0xFF) - mb)
                    if (dr > 18 || dg > 18 || db > 18) {
                        if (x < minX) minX = x
                        if (x > maxX) maxX = x
                        if (y < minY) minY = y
                        if (y > maxY) maxY = y
                    }
                }
            }
        }

        val validBounds = maxX > minX && maxY > minY &&
            ((maxX - minX + 1).toLong() * (maxY - minY + 1)) >= (w.toLong() * h) / 64

        val cropX: Double
        val cropY: Double
        val cropW: Double
        val cropH: Double

        if (validBounds) {
            val bw = (maxX - minX + 1).toDouble()
            val bh = (maxY - minY + 1).toDouble()
            val pad = max(bw, bh) * 0.11
            var targetW = bw + pad * 2.0
            var targetH = bh + pad * 2.0
            if (targetW / targetH < targetAspect) {
                targetW = targetH * targetAspect
            } else {
                targetH = targetW / targetAspect
            }
            val cx = minX + bw * 0.5
            val cy = minY + bh * 0.5
            cropW = targetW
            cropH = targetH
            cropX = cx - cropW * 0.5
            cropY = cy - cropH * 0.5
        } else {
            // Center-crop to target aspect ratio without stretching.
            val srcAspect = w.toDouble() / h.toDouble()
            if (srcAspect > targetAspect) {
                cropH = h.toDouble()
                cropW = cropH * targetAspect
            } else {
                cropW = w.toDouble()
                cropH = cropW / targetAspect
            }
            cropX = (w - cropW) * 0.5
            cropY = (h - cropH) * 0.5
        }

        val outW = min(maxWidth, max(160, ceil(cropW).toInt()))
        val outH = max(100, (outW / targetAspect).roundToInt())

        val canvasColor = when {
            hasAnyAlpha -> Color(stageRgb)
            uniformMatte != null -> Color(uniformMatte)
            else -> Color(stageRgb)
        }

        val out = BufferedImage(outW, outH, BufferedImage.TYPE_INT_ARGB)
        val g = out.createGraphics()
        try {
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC)
            g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY)
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)

            g.color = canvasColor
            g.fillRect(0, 0, outW, outH)

            // Map source coordinates [cropX, cropX+cropW] x [cropY, cropY+cropH] onto [0..outW] x [0..outH].
            val sx1 = max(0, floor(cropX).toInt())
            val sy1 = max(0, floor(cropY).toInt())
            val sx2 = min(w, ceil(cropX + cropW).toInt())
            val sy2 = min(h, ceil(cropY + cropH).toInt())

            if (sx2 > sx1 && sy2 > sy1) {
                val dx1 = ((sx1 - cropX) / cropW * outW).roundToInt()
                val dy1 = ((sy1 - cropY) / cropH * outH).roundToInt()
                val dx2 = ((sx2 - cropX) / cropW * outW).roundToInt()
                val dy2 = ((sy2 - cropY) / cropH * outH).roundToInt()
                g.drawImage(src, dx1, dy1, dx2, dy2, sx1, sy1, sx2, sy2, null)
            }
        } finally {
            g.dispose()
        }

        return RenderedCanvas(
            image = out,
            hadTransparency = hasAnyAlpha,
        )
    }

    fun verifyDimensions(bytes: ByteArray) {
        ImageIO.createImageInputStream(ByteArrayInputStream(bytes)).use { input ->
            val readers = ImageIO.getImageReaders(input)
            require(readers.hasNext()) { "Unsupported preview image format" }
            val reader = readers.next()
            try {
                reader.input = input
                val w = reader.getWidth(0)
                val h = reader.getHeight(0)
                require(w > 0 && h > 0 && w.toLong() * h <= MAX_PIXELS) {
                    "Preview exceeds 4 megapixels"
                }
            } finally {
                reader.dispose()
            }
        }
    }

    private fun cornersAreUniform(corners: IntArray, tolerance: Int): Boolean {
        val r0 = (corners[0] ushr 16) and 0xFF
        val g0 = (corners[0] ushr 8) and 0xFF
        val b0 = corners[0] and 0xFF
        return corners.all { px ->
            abs(((px ushr 16) and 0xFF) - r0) <= tolerance &&
                abs(((px ushr 8) and 0xFF) - g0) <= tolerance &&
                abs((px and 0xFF) - b0) <= tolerance
        }
    }

    private fun averageRgb(pixels: IntArray): Int {
        var r = 0
        var g = 0
        var b = 0
        for (px in pixels) {
            r += (px ushr 16) and 0xFF
            g += (px ushr 8) and 0xFF
            b += px and 0xFF
        }
        val n = pixels.size
        return ((r / n) shl 16) or ((g / n) shl 8) or (b / n)
    }
}
