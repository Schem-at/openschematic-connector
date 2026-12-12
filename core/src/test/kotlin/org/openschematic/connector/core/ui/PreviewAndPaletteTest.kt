package org.openschematic.connector.core.ui

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.openschematic.connector.core.api.MaterialEntry
import org.openschematic.connector.core.api.Schematic
import org.openschematic.connector.core.auth.ClientConfig
import java.awt.Color
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import javax.imageio.ImageIO

class PreviewAndPaletteTest {

    @Test
    fun `transparent cutout composites cleanly onto light and dark stages at 16 to 10`() {
        val img = BufferedImage(400, 400, BufferedImage.TYPE_INT_ARGB)
        val g = img.createGraphics()
        g.color = Color(0x4A, 0x8C, 0x3F, 255)
        g.fillRect(140, 120, 120, 160)
        g.dispose()
        val raw = toPng(img)

        val light = PreviewImageProcessor.process(raw, stageRgb = OpenSchematicPalette.LIGHT_STAGE_RGB)
        assertTrue(light.hadTransparency)
        assertEquals(16.0 / 10.0, light.width.toDouble() / light.height.toDouble(), 0.05)
        val lightOut = ImageIO.read(ByteArrayInputStream(light.pngBytes))
        // Corner pixel should be composited onto the light stage (#f7f7f5), not black!
        assertEquals(OpenSchematicPalette.LIGHT_STAGE_RGB, lightOut.getRGB(0, 0) and 0xFFFFFF)

        val dark = PreviewImageProcessor.process(raw, stageRgb = OpenSchematicPalette.DARK_STAGE_RGB)
        val darkOut = ImageIO.read(ByteArrayInputStream(dark.pngBytes))
        assertEquals(OpenSchematicPalette.DARK_STAGE_RGB, darkOut.getRGB(0, 0) and 0xFFFFFF)

        val rgbaLight = PreviewImageProcessor.processRgba(raw, stageRgb = OpenSchematicPalette.LIGHT_STAGE_RGB)
        assertTrue(rgbaLight.hadTransparency)
        assertEquals(light.width, rgbaLight.width)
        assertEquals(light.height, rgbaLight.height)
        assertEquals(rgbaLight.width * rgbaLight.height * 4, rgbaLight.rgbaBytes.size)
        // Corner pixel packed as [R, G, B, A] matches the light stage color with full alpha.
        val r0 = rgbaLight.rgbaBytes[0].toInt() and 0xFF
        val g0 = rgbaLight.rgbaBytes[1].toInt() and 0xFF
        val b0 = rgbaLight.rgbaBytes[2].toInt() and 0xFF
        val a0 = rgbaLight.rgbaBytes[3].toInt() and 0xFF
        assertEquals(OpenSchematicPalette.LIGHT_STAGE_RGB, (r0 shl 16) or (g0 shl 8) or b0)
        assertEquals(255, a0)
        // Center pixel packed as [R, G, B, A] matches the green subject.
        val centerOffset = ((rgbaLight.height / 2) * rgbaLight.width + (rgbaLight.width / 2)) * 4
        assertEquals(0x4A, rgbaLight.rgbaBytes[centerOffset].toInt() and 0xFF)
        assertEquals(0x8C, rgbaLight.rgbaBytes[centerOffset + 1].toInt() and 0xFF)
        assertEquals(0x3F, rgbaLight.rgbaBytes[centerOffset + 2].toInt() and 0xFF)
        assertEquals(255, rgbaLight.rgbaBytes[centerOffset + 3].toInt() and 0xFF)
    }

    @Test
    fun `wide opaque render trims excessive side margins without distortion`() {
        val img = BufferedImage(1416, 478, BufferedImage.TYPE_INT_RGB)
        val g = img.createGraphics()
        g.color = Color(0x10, 0x10, 0x10)
        g.fillRect(0, 0, 1416, 478)
        g.color = Color(0xD8, 0x84, 0x3C)
        g.fillRect(550, 90, 316, 298)
        g.dispose()

        val processed = PreviewImageProcessor.process(toPng(img), stageRgb = OpenSchematicPalette.DARK_STAGE_RGB)
        assertFalse(processed.hadTransparency)
        assertTrue(processed.width <= PreviewImageProcessor.DEFAULT_MAX_WIDTH)
        assertEquals(16.0 / 10.0, processed.width.toDouble() / processed.height.toDouble(), 0.05)

        val out = ImageIO.read(ByteArrayInputStream(processed.pngBytes))
        // Center pixel should be the build subject, not empty margin.
        val center = Color(out.getRGB(out.width / 2, out.height / 2))
        assertTrue(center.red > 150, "Expected subject at center, got $center")
    }

    @Test
    fun `kindColor matches site data-1 through data-6 mapping`() {
        assertEquals("#ff4d26", OpenSchematicPalette.kindColor("redstone", dark = true))
        assertEquals("#f53003", OpenSchematicPalette.kindColor("redstone", dark = false))
        assertEquals("#f8b803", OpenSchematicPalette.kindColor("farm", dark = true))
        assertEquals("#f0acb8", OpenSchematicPalette.kindColor("building", dark = true))
        assertEquals("#a1a09a", OpenSchematicPalette.kindColor("terrain", dark = true))
        assertEquals("#ff9e85", OpenSchematicPalette.kindColor("decoration", dark = true))
        assertEquals("#75746e", OpenSchematicPalette.kindColor("storage", dark = true))
        assertEquals("#a1a09a", OpenSchematicPalette.kindColor("unknown/sub", dark = true))
    }

    @Test
    fun `theme normalization keeps only dark and light`() {
        assertEquals("dark", ClientConfig.normalizeTheme("openschematic"))
        assertEquals("light", ClientConfig.normalizeTheme("openschematic_light"))
        assertEquals("light", ClientConfig.normalizeTheme("light"))
        assertEquals("dark", ClientConfig.normalizeTheme("frost"))
        assertEquals("dark", ClientConfig.normalizeTheme(null))
    }

    @Test
    fun `schematic resolves cutout before preview and formats materials like the website`() {
        val s = Schematic(
            id = "abc123",
            name = "Test",
            format = "schematic",
            width = 48,
            height = 26,
            length = 48,
            previewUrl = "/api/v1/schematics/abc123/preview",
            cutoutUrl = "/api/v1/schematics/abc123/cutout",
        )
        assertEquals("/api/v1/schematics/abc123/cutout", s.resolvedPreviewPath)
        assertEquals("48×26×48", s.dimensionsLabel)
        assertEquals("48x26x48", s.asciiDimensionsLabel)
        assertEquals(".schem", s.formatExtensionLabel)
        assertEquals("Polished deepslate", MaterialEntry("minecraft:polished_deepslate", 10).displayName)
        assertEquals("Brass casing (create)", MaterialEntry("create:brass_casing", 4).displayName)
    }

    private fun toPng(img: BufferedImage): ByteArray {
        val out = ByteArrayOutputStream()
        ImageIO.write(img, "png", out)
        return out.toByteArray()
    }
}
