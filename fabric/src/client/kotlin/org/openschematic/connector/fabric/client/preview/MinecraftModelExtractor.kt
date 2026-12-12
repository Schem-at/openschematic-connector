package org.openschematic.connector.fabric.client.preview

import com.mojang.blaze3d.platform.NativeImage
import net.minecraft.client.Minecraft
import net.minecraft.core.Direction
import net.minecraft.core.registries.BuiltInRegistries
import net.minecraft.util.RandomSource
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.level.block.state.properties.Property
import java.util.concurrent.ConcurrentHashMap
//? if >=1.21.9 {
import net.minecraft.resources.Identifier
//?} else {
/*import net.minecraft.resources.ResourceLocation as Identifier
*///?}
//? if >=1.21.11 {
import net.minecraft.client.model.geom.builders.UVPair
//?}
//? if >=26.1 {
/*import net.minecraft.client.renderer.block.dispatch.BlockStateModelPart
import net.minecraft.client.resources.model.geometry.BakedQuad
*///?} else {
import net.minecraft.client.renderer.block.model.BakedQuad
import net.minecraft.client.renderer.block.model.BlockModelPart
//?}

/** Immutable decoded texture pixels (frame 0 for animated sprites) from Minecraft's active resource packs. */
class SpritePixels(
    val width: Int,
    val height: Int,
    /** Row-major ARGB (`0xAARRGGBB`) pixels. */
    val argb: IntArray,
    val hasTranslucent: Boolean,
) {
    fun sample(u: Float, v: Float): Int {
        val ix = ((u * width).toInt()).coerceIn(0, width - 1)
        val iy = ((v * height).toInt()).coerceIn(0, height - 1)
        return argb[iy * width + ix]
    }
}

/** One baked quad extracted from Minecraft's live `BlockStateModel`, in block-local `[0..1]^3` coordinates. */
class ExtractedQuad(
    val x0: Float, val y0: Float, val z0: Float, val u0: Float, val v0: Float,
    val x1: Float, val y1: Float, val z1: Float, val u1: Float, val v1: Float,
    val x2: Float, val y2: Float, val z2: Float, val u2: Float, val v2: Float,
    val x3: Float, val y3: Float, val z3: Float, val u3: Float, val v3: Float,
    /** Cull direction (`0..5` matching `Direction.ordinal`, or `-1` for uncullable interior/non-cube quads). */
    val cullFace: Int,
    /** Face shading direction (`0..5` matching `Direction.ordinal`). */
    val shadeFace: Int,
    /** Biome/block tint RGB (`0xFFFFFF` when untinted). */
    val tintRgb: Int,
    val sprite: SpritePixels,
    val translucent: Boolean,
)

class ExtractedBlockModel(
    val stateKey: String,
    val quads: List<ExtractedQuad>,
    val isFullOpaqueCube: Boolean,
    val isUnknownPlaceholder: Boolean,
)

/**
 * Extracts block geometry, UV coordinates, biome tints, and resource-pack sprite pixels directly from the running
 * Minecraft client (zero Mojang assets in the connector JAR; unknown/modded blocks degrade cleanly to a placeholder).
 *
 * Must be called on the client thread ONLY for the ~10-80 unique palette entries of a schematic; all returned objects
 * are immutable and cached until resource-pack reload, so rasterization runs 100% off the render thread.
 */
class MinecraftModelExtractor {
    private val modelCache = ConcurrentHashMap<String, ExtractedBlockModel>()
    private val spriteCache = ConcurrentHashMap<String, SpritePixels>()
    private val itemSpriteCache = ConcurrentHashMap<String, SpritePixels>()

    @Volatile var unknownBlocksDegraded: Int = 0
        private set

    fun invalidateAll() {
        modelCache.clear()
        spriteCache.clear()
        itemSpriteCache.clear()
    }

    /**
     * Resolves and extracts models for every entry in [palette] on the client thread.
     * Index `0` (`minecraft:air`) maps to `null`.
     */
    fun extractPalette(palette: List<String>): Array<ExtractedBlockModel?> {
        val out = arrayOfNulls<ExtractedBlockModel>(palette.size)
        for (i in 1 until palette.size) {
            val key = palette[i]
            out[i] = extractBlockModel(key)
        }
        return out
    }

    fun extractBlockModel(stateKey: String): ExtractedBlockModel {
        modelCache[stateKey]?.let { return it }
        val built = buildBlockModel(stateKey)
        modelCache[stateKey] = built
        return built
    }

    fun extractItemSprite(itemId: String): SpritePixels? {
        val clean = normalizeId(itemId.substringBefore('['))
        itemSpriteCache[clean]?.let { return it }
        val ns = clean.substringBefore(':')
        val path = clean.substringAfter(':')
        val loaded = loadTexturePng(ns, "textures/item/$path.png")
            ?: loadTexturePng(ns, "textures/block/$path.png")
        if (loaded != null) {
            itemSpriteCache[clean] = loaded
        }
        return loaded
    }

    private fun buildBlockModel(stateKey: String): ExtractedBlockModel {
        val mc = Minecraft.getInstance()
        val (state, unknown) = resolveBlockState(stateKey)
        if (unknown) unknownBlocksDegraded++

        val rand = RandomSource.create(42L)
        val quads = ArrayList<ExtractedQuad>()
        val isOpaque = !state.isAir && state.canOcclude() && state.isSolidRender

        runCatching {
            //? if >=26.1 {
            /*val model = mc.modelManager.blockStateModelSet.get(state)
            val parts = ArrayList<BlockStateModelPart>()
            model.collectParts(rand, parts)
            for (part in parts) {
                for (dir in Direction.entries) {
                    for (q in part.getQuads(dir)) {
                        extractQuad(q, dir.ordinal, state, mc)?.let { quads += it }
                    }
                }
                for (q in part.getQuads(null)) {
                    extractQuad(q, -1, state, mc)?.let { quads += it }
                }
            }
            *///?} else {
            val model = mc.blockRenderer.getBlockModel(state)
            val parts = ArrayList<BlockModelPart>()
            model.collectParts(rand, parts)
            for (part in parts) {
                for (dir in Direction.entries) {
                    for (q in part.getQuads(dir)) {
                        extractQuad(q, dir.ordinal, state, mc)?.let { quads += it }
                    }
                }
                for (q in part.getQuads(null)) {
                    extractQuad(q, -1, state, mc)?.let { quads += it }
                }
            }
            //?}
        }

        // Fluids (water/lava) and special block-entity-only blocks (chests, banners, beds, skulls, signs)
        // often have empty BakedQuad lists: provide a clean textured fallback cube from their particle/fluid sprite.
        if (quads.isEmpty() && !state.isAir) {
            val fallbackSprite = fallbackSpriteFor(state, mc)
            val tint = resolveTint(state, 0, mc)
            val isWater = stateKey.contains("water")
            val topY = if (isWater || stateKey.contains("lava")) 0.875f else 1.0f
            addUnitBoxQuads(quads, 0f, 0f, 0f, 1f, topY, 1f, fallbackSprite, tint, translucent = isWater || fallbackSprite.hasTranslucent)
        }

        return ExtractedBlockModel(
            stateKey = stateKey,
            quads = quads,
            isFullOpaqueCube = isOpaque && quads.none { it.translucent },
            isUnknownPlaceholder = unknown,
        )
    }

    private fun extractQuad(
        quad: BakedQuad,
        cullFace: Int,
        state: BlockState,
        mc: Minecraft,
    ): ExtractedQuad? {
        //? if >=26.1 {
        /*val mat = quad.materialInfo()
        val sprite = mat.sprite()
        val tintIdx = mat.tintIndex()
        val translucent = (mat.flags() and BakedQuad.FLAG_TRANSLUCENT) != 0
        *///?} else {
        val sprite = quad.sprite()
        val tintIdx = quad.tintIndex()
        val translucent = false
        //?}

        val spriteName = sprite.contents().name()
        val pixels = loadSpritePixels(spriteName) ?: return null

        val u0s = sprite.u0
        val u1s = sprite.u1
        val v0s = sprite.v0
        val v1s = sprite.v1
        val uSpan = (u1s - u0s).takeIf { kotlin.math.abs(it) > 1e-6f } ?: 1f
        val vSpan = (v1s - v0s).takeIf { kotlin.math.abs(it) > 1e-6f } ?: 1f

        val xs = FloatArray(4)
        val ys = FloatArray(4)
        val zs = FloatArray(4)
        val us = FloatArray(4)
        val vs = FloatArray(4)

        //? if >=1.21.11 {
        for (i in 0 until 4) {
            val p = quad.position(i)
            xs[i] = p.x()
            ys[i] = p.y()
            zs[i] = p.z()
            val uv = quad.packedUV(i)
            us[i] = ((UVPair.unpackU(uv) - u0s) / uSpan).coerceIn(0f, 1f)
            vs[i] = ((UVPair.unpackV(uv) - v0s) / vSpan).coerceIn(0f, 1f)
        }
        //?} else {
        /*val verts = quad.vertices()
        if (verts.size < 32) return null
        for (i in 0 until 4) {
            val off = i * 8
            xs[i] = java.lang.Float.intBitsToFloat(verts[off])
            ys[i] = java.lang.Float.intBitsToFloat(verts[off + 1])
            zs[i] = java.lang.Float.intBitsToFloat(verts[off + 2])
            val rawU = java.lang.Float.intBitsToFloat(verts[off + 4])
            val rawV = java.lang.Float.intBitsToFloat(verts[off + 5])
            us[i] = ((rawU - u0s) / uSpan).coerceIn(0f, 1f)
            vs[i] = ((rawV - v0s) / vSpan).coerceIn(0f, 1f)
        }
        *///?}

        val tintRgb = if (tintIdx >= 0) resolveTint(state, tintIdx, mc) else 0xFFFFFF
        val isTrans = translucent || pixels.hasTranslucent
        return ExtractedQuad(
            xs[0], ys[0], zs[0], us[0], vs[0],
            xs[1], ys[1], zs[1], us[1], vs[1],
            xs[2], ys[2], zs[2], us[2], vs[2],
            xs[3], ys[3], zs[3], us[3], vs[3],
            cullFace = cullFace,
            shadeFace = quad.direction().ordinal,
            tintRgb = tintRgb,
            sprite = pixels,
            translucent = isTrans,
        )
    }

    private fun resolveTint(state: BlockState, tintIdx: Int, mc: Minecraft): Int {
        //? if >=26.1 {
        /*val c = runCatching { mc.blockColors.getTintSource(state, tintIdx)?.color(state) ?: -1 }.getOrDefault(-1)
        *///?} else {
        val c = runCatching { mc.blockColors.getColor(state, null, null, tintIdx) }.getOrDefault(-1)
        //?}
        if (c != -1 && (c and 0xFFFFFF) != 0) return c and 0xFFFFFF
        val id = BuiltInRegistries.BLOCK.getKey(state.block).path
        return when {
            id.contains("grass") || id.contains("fern") || id.contains("vine") -> 0x79C05A
            id.contains("spruce_leaves") -> 0x619961
            id.contains("birch_leaves") -> 0x80A755
            id.contains("leaves") -> 0x59AE30
            id.contains("water") -> 0x3F76E4
            else -> 0xFFFFFF
        }
    }

    private fun fallbackSpriteFor(state: BlockState, mc: Minecraft): SpritePixels {
        val id = BuiltInRegistries.BLOCK.getKey(state.block)
        val path = id.path
        val candidatePaths = listOf(
            "textures/block/$path.png",
            "textures/block/${path}_still.png",
            "textures/block/${path}_planks.png",
            "textures/entity/chest/normal.png",
        )
        for (p in candidatePaths) {
            loadTexturePng(id.namespace, p)?.let { return it }
        }
        // Try particle sprite from model if available
        runCatching {
            //? if >=26.1 {
            /*val name = mc.modelManager.blockStateModelSet.getParticleMaterial(state).sprite().contents().name()
            loadSpritePixels(name)?.let { return it }
            *///?} else {
            val name = mc.blockRenderer.getBlockModel(state).particleIcon().contents().name()
            loadSpritePixels(name)?.let { return it }
            //?}
        }
        return placeholderSprite()
    }

    private fun loadSpritePixels(spriteId: Identifier): SpritePixels? {
        val key = spriteId.toString()
        spriteCache[key]?.let { return it }
        val loaded = loadTexturePng(spriteId.namespace, "textures/${spriteId.path}.png")
        if (loaded != null) {
            spriteCache[key] = loaded
        }
        return loaded
    }

    private fun loadTexturePng(namespace: String, resourcePath: String): SpritePixels? {
        val cacheKey = "$namespace:$resourcePath"
        spriteCache[cacheKey]?.let { return it }
        val mc = Minecraft.getInstance()
        val id = parseId(namespace, resourcePath) ?: return null
        val res = mc.resourceManager.getResource(id).orElse(null) ?: return null
        val pixels = runCatching {
            res.open().use { stream ->
                NativeImage.read(stream).use { img ->
                    val w = img.width.coerceAtLeast(1)
                    // Animated sprites are vertical strips of square frames: take frame 0.
                    val h = if (img.height > w && img.height % w == 0) w else img.height.coerceAtLeast(1)
                    val argb = IntArray(w * h)
                    var hasTranslucent = false
                    for (y in 0 until h) {
                        for (x in 0 until w) {
                            val px = img.getPixel(x, y)
                            val a = (px ushr 24) and 0xFF
                            if (a in 1..250) hasTranslucent = true
                            argb[y * w + x] = px
                        }
                    }
                    SpritePixels(w, h, argb, hasTranslucent)
                }
            }
        }.getOrNull() ?: return null
        spriteCache[cacheKey] = pixels
        return pixels
    }

    private fun placeholderSprite(): SpritePixels {
        return spriteCache.getOrPut("__placeholder__") {
            val argb = IntArray(16 * 16) { idx ->
                val x = idx % 16
                val y = idx / 16
                val border = x == 0 || y == 0 || x == 15 || y == 15
                if (border) 0xFF6B6E75.toInt() else 0xFF9EA2AA.toInt()
            }
            SpritePixels(16, 16, argb, hasTranslucent = false)
        }
    }

    private fun resolveBlockState(stateKey: String): Pair<BlockState, Boolean> {
        val rawId = normalizeId(stateKey.substringBefore('['))
        val ns = rawId.substringBefore(':')
        val path = rawId.substringAfter(':')
        val id = parseId(ns, path)
        val block = id?.let { BuiltInRegistries.BLOCK.getOptional(it).orElse(null) }
        if (block == null) {
            return Blocks.STONE.defaultBlockState() to true
        }
        var state = block.defaultBlockState()
        val bracketIdx = stateKey.indexOf('[')
        if (bracketIdx >= 0 && stateKey.endsWith("]")) {
            val propsBody = stateKey.substring(bracketIdx + 1, stateKey.length - 1)
            val def = block.stateDefinition
            for (part in propsBody.split(',')) {
                val eq = part.indexOf('=')
                if (eq <= 0) continue
                val key = part.substring(0, eq).trim()
                val valueStr = part.substring(eq + 1).trim()
                val prop = def.getProperty(key) ?: continue
                state = applyProperty(state, prop, valueStr)
            }
        }
        return state to false
    }

    private fun <T : Comparable<T>> applyProperty(state: BlockState, prop: Property<T>, rawValue: String): BlockState {
        val parsed = prop.getValue(rawValue).orElse(null) ?: return state
        return state.setValue(prop, parsed)
    }

    private fun normalizeId(raw: String): String {
        val trimmed = raw.trim().lowercase()
        return if (':' in trimmed) trimmed else "minecraft:$trimmed"
    }

    private fun parseId(namespace: String, path: String): Identifier? = runCatching {
        Identifier.fromNamespaceAndPath(namespace, path)
    }.getOrNull()

    private fun addUnitBoxQuads(
        out: MutableList<ExtractedQuad>,
        x0: Float, y0: Float, z0: Float,
        x1: Float, y1: Float, z1: Float,
        sprite: SpritePixels,
        tintRgb: Int,
        translucent: Boolean,
    ) {
        // UP
        out += ExtractedQuad(x0, y1, z0, 0f, 0f, x0, y1, z1, 0f, 1f, x1, y1, z1, 1f, 1f, x1, y1, z0, 1f, 0f, Direction.UP.ordinal, Direction.UP.ordinal, tintRgb, sprite, translucent)
        // DOWN
        out += ExtractedQuad(x0, y0, z1, 0f, 0f, x0, y0, z0, 0f, 1f, x1, y0, z0, 1f, 1f, x1, y0, z1, 1f, 0f, Direction.DOWN.ordinal, Direction.DOWN.ordinal, tintRgb, sprite, translucent)
        // NORTH (-Z)
        out += ExtractedQuad(x1, y1, z0, 0f, 0f, x1, y0, z0, 0f, 1f, x0, y0, z0, 1f, 1f, x0, y1, z0, 1f, 0f, Direction.NORTH.ordinal, Direction.NORTH.ordinal, tintRgb, sprite, translucent)
        // SOUTH (+Z)
        out += ExtractedQuad(x0, y1, z1, 0f, 0f, x0, y0, z1, 0f, 1f, x1, y0, z1, 1f, 1f, x1, y1, z1, 1f, 0f, Direction.SOUTH.ordinal, Direction.SOUTH.ordinal, tintRgb, sprite, translucent)
        // WEST (-X)
        out += ExtractedQuad(x0, y1, z0, 0f, 0f, x0, y0, z0, 0f, 1f, x0, y0, z1, 1f, 1f, x0, y1, z1, 1f, 0f, Direction.WEST.ordinal, Direction.WEST.ordinal, tintRgb, sprite, translucent)
        // EAST (+X)
        out += ExtractedQuad(x1, y1, z1, 0f, 0f, x1, y0, z1, 0f, 1f, x1, y0, z0, 1f, 1f, x1, y1, z0, 1f, 0f, Direction.EAST.ordinal, Direction.EAST.ordinal, tintRgb, sprite, translucent)
    }
}
