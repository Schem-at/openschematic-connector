package org.openschematic.connector.fabric.client.compat

import com.mojang.blaze3d.opengl.GlTexture
import com.mojang.blaze3d.platform.InputConstants
import net.minecraft.client.KeyMapping
import net.minecraft.client.Minecraft
import net.minecraft.client.renderer.texture.DynamicTexture
import net.minecraft.network.chat.ClickEvent
import net.minecraft.network.chat.Component
import net.minecraft.network.chat.HoverEvent
import net.minecraft.network.chat.MutableComponent
import net.minecraft.network.chat.Style
import org.openschematic.connector.core.ui.OpenSchematicPalette
//? if >=26.1 {
/*import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper
*///?} else {
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper
//?}
//? if >=1.21.9 {
import net.minecraft.resources.Identifier
//?}
//? if >=26.3 {
/*import com.mojang.blaze3d.systems.RenderSystem
import org.lwjgl.opengl.GL
import org.lwjgl.opengl.GL11
import org.lwjgl.opengl.GL12
import org.lwjgl.opengl.GL15
import org.lwjgl.opengl.GL21
import org.lwjgl.sdl.SDLVideo
import org.lwjgl.system.FunctionProvider
import org.lwjgl.system.MemoryUtil
*///?}
import java.net.URI

/**
 * Central Stonecutter compatibility layer for Minecraft 1.21.8 – 26.3 on the Fabric client.
 */
object ClientCompat {

    //? if >=1.21.9 {
    private val KEY_CATEGORY: KeyMapping.Category = KeyMapping.Category.register(
        Identifier.fromNamespaceAndPath("openschematic_connector", "main"),
    )
    //?}

    fun registerKeybind(translationKey: String, defaultKey: Int = InputConstants.UNKNOWN.value): KeyMapping {
        val mapping = KeyMapping(
            translationKey,
            InputConstants.Type.KEYSYM,
            defaultKey,
            //? if >=1.21.9 {
            KEY_CATEGORY,
            //?} else {
            /*"category.openschematic_connector",
            *///?}
        )
        //? if >=26.1 {
        /*return KeyMappingHelper.registerKeyMapping(mapping)
        *///?} else {
        return KeyBindingHelper.registerKeyBinding(mapping)
        //?}
    }

    fun closeScreen() {
        val mc = Minecraft.getInstance()
        //? if >=26.2 {
        /*mc.gui.setScreen(null)
        *///?} else {
        mc.setScreen(null)
        //?}
    }

    fun sendChat(component: Component) {
        val mc = Minecraft.getInstance()
        mc.execute {
            //? if >=26.2 {
            /*mc.gui.hud.chat.addClientSystemMessage(component)
            *///?}
            //? if >=26.1 && <26.2 {
            /*mc.gui.chat.addClientSystemMessage(component)
            *///?}
            //? if <26.1 {
            mc.gui.chat.addMessage(component)
            //?}
        }
    }

    private fun brandPrefix(): MutableComponent =
        Component.literal("● ").withStyle(Style.EMPTY.withColor(OpenSchematicPalette.CHAT_ACCENT_RGB))
            .append(Component.literal("OpenSchematic ").withStyle(Style.EMPTY.withColor(OpenSchematicPalette.CHAT_INK_RGB).withBold(true)))

    fun chatInfo(message: String) {
        sendChat(
            brandPrefix()
                .append(Component.literal(message).withStyle(Style.EMPTY.withColor(OpenSchematicPalette.CHAT_MUTED_RGB))),
        )
    }

    fun chatSuccess(message: String, url: String? = null, linkLabel: String = "Open") {
        val root = brandPrefix()
            .append(Component.literal(message).withStyle(Style.EMPTY.withColor(OpenSchematicPalette.CHAT_POSITIVE_RGB)))
        if (!url.isNullOrBlank()) {
            val uri = runCatching { URI.create(url) }.getOrNull()
            if (uri != null) {
                root.append(Component.literal(" "))
                root.append(
                    Component.literal("[$linkLabel]").withStyle { style ->
                        style.withColor(OpenSchematicPalette.CHAT_INK_RGB)
                            .withClickEvent(ClickEvent.OpenUrl(uri))
                            .withHoverEvent(HoverEvent.ShowText(Component.literal(url)))
                    },
                )
                root.append(Component.literal(" "))
                root.append(
                    Component.literal("[Copy]").withStyle { style ->
                        style.withColor(OpenSchematicPalette.CHAT_MUTED_RGB)
                            .withClickEvent(ClickEvent.CopyToClipboard(url))
                            .withHoverEvent(HoverEvent.ShowText(Component.literal("Copy link")))
                    },
                )
            }
        }
        sendChat(root)
    }

    fun chatError(message: String) {
        sendChat(
            brandPrefix()
                .append(Component.literal(message).withStyle(Style.EMPTY.withColor(OpenSchematicPalette.CHAT_NEGATIVE_RGB))),
        )
    }

    /** Extracts the underlying OpenGL texture handle for `panel-lib-gpui`'s `ui.image(tex = ...)`. */
    fun glTextureId(texture: DynamicTexture): Int = try {
        (texture.texture as? GlTexture)?.glId() ?: 0
    } catch (_: Throwable) {
        0
    }

    /** True when Minecraft itself renders with OpenGL (all <26.3, and 26.3 with the OpenGL backend). */
    fun isOpenGlBackend(): Boolean {
        //? if >=26.3 {
        /*return RenderSystem.tryGetDevice()?.deviceInfo?.backendName()
            ?.contains("OpenGL", ignoreCase = true) ?: true
        *///?} else {
        return true
        //?}
    }

    /**
     * Current OpenGL context handle on the render thread when Minecraft is on a non-OpenGL backend
     * (26.3 Vulkan, where `panel-lib-gpui` renders into its own hidden SDL OpenGL context).
     */
    fun currentOffscreenGlContext(): Long {
        //? if >=26.3 {
        /*return runCatching { SDLVideo.SDL_GL_GetCurrentContext() }.getOrDefault(0L)
        *///?} else {
        return 0L
        //?}
    }

    //? if >=26.3 {
    /*private var lastOffscreenGlCapsContext: Long = 0L

    private fun ensureOffscreenGlCapabilities(): Boolean {
        val ctx = currentOffscreenGlContext()
        if (ctx == 0L) return false
        if (lastOffscreenGlCapsContext == ctx && runCatching { GL.getCapabilities() }.getOrNull() != null) {
            return true
        }
        val ok = runCatching {
            GL.createCapabilities()
            true
        }.getOrElse {
            runCatching {
                runCatching { GL.destroy() }
                GL.create(FunctionProvider { name -> SDLVideo.SDL_GL_GetProcAddress(name) })
                GL.createCapabilities()
                true
            }.getOrDefault(false)
        }
        if (ok) lastOffscreenGlCapsContext = ctx
        return ok
    }
    *///?}

    /**
     * Uploads packed top-to-bottom RGBA8 pixels directly into the current SDL OpenGL context used by
     * `panel-lib-gpui`'s offscreen overlay on non-OpenGL Minecraft backends (e.g. 26.3 Vulkan).
     */
    fun uploadOffscreenGlTexture(rgba: ByteArray, width: Int, height: Int): Int {
        //? if >=26.3 {
        /*if (width <= 0 || height <= 0 || rgba.size < width * height * 4) return 0
        if (!ensureOffscreenGlCapabilities()) return 0
        val prevTex = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D)
        val prevPbo = GL11.glGetInteger(GL21.GL_PIXEL_UNPACK_BUFFER_BINDING)
        val prevAlign = GL11.glGetInteger(GL11.GL_UNPACK_ALIGNMENT)
        val prevRowLen = GL11.glGetInteger(GL11.GL_UNPACK_ROW_LENGTH)
        val prevSkipRows = GL11.glGetInteger(GL11.GL_UNPACK_SKIP_ROWS)
        val prevSkipPixels = GL11.glGetInteger(GL11.GL_UNPACK_SKIP_PIXELS)
        val buf = MemoryUtil.memAlloc(rgba.size)
        var texId = 0
        try {
            buf.put(rgba).flip()
            texId = GL11.glGenTextures()
            if (texId == 0) return 0
            if (prevPbo != 0) GL15.glBindBuffer(GL21.GL_PIXEL_UNPACK_BUFFER, 0)
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, texId)
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_LINEAR)
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_LINEAR)
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE)
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE)
            GL11.glPixelStorei(GL11.GL_UNPACK_ALIGNMENT, 1)
            GL11.glPixelStorei(GL11.GL_UNPACK_ROW_LENGTH, 0)
            GL11.glPixelStorei(GL11.GL_UNPACK_SKIP_ROWS, 0)
            GL11.glPixelStorei(GL11.GL_UNPACK_SKIP_PIXELS, 0)
            GL11.glTexImage2D(
                GL11.GL_TEXTURE_2D,
                0,
                GL11.GL_RGBA8,
                width,
                height,
                0,
                GL11.GL_RGBA,
                GL11.GL_UNSIGNED_BYTE,
                buf,
            )
            return texId
        } catch (t: Throwable) {
            if (texId != 0) runCatching { GL11.glDeleteTextures(texId) }
            throw t
        } finally {
            MemoryUtil.memFree(buf)
            GL11.glPixelStorei(GL11.GL_UNPACK_ALIGNMENT, prevAlign)
            GL11.glPixelStorei(GL11.GL_UNPACK_ROW_LENGTH, prevRowLen)
            GL11.glPixelStorei(GL11.GL_UNPACK_SKIP_ROWS, prevSkipRows)
            GL11.glPixelStorei(GL11.GL_UNPACK_SKIP_PIXELS, prevSkipPixels)
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, prevTex)
            if (prevPbo != 0) GL15.glBindBuffer(GL21.GL_PIXEL_UNPACK_BUFFER, prevPbo)
        }
        *///?} else {
        return 0
        //?}
    }

    /** Deletes a texture created by [uploadOffscreenGlTexture]; returns false if no GL context is current. */
    fun deleteOffscreenGlTexture(texId: Int): Boolean {
        //? if >=26.3 {
        /*if (texId <= 0) return true
        if (!ensureOffscreenGlCapabilities()) return false
        GL11.glDeleteTextures(texId)
        return true
        *///?} else {
        return true
        //?}
    }

    fun copyToClipboard(text: String) {
        Minecraft.getInstance().execute {
            runCatching { Minecraft.getInstance().keyboardHandler.clipboard = text }
        }
    }

    fun openBrowserUrl(url: String): Boolean = runCatching {
        val uri = URI.create(url)
        val utilClass = runCatching { Class.forName("net.minecraft.util.Util") }
            .getOrElse { Class.forName("net.minecraft.Util") }
        val platform = utilClass.getMethod("getPlatform").invoke(null)
        platform.javaClass.getMethod("openUri", URI::class.java).invoke(platform, uri)
        true
    }.getOrDefault(false)
}
