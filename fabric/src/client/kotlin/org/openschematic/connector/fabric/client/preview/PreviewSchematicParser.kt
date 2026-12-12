package org.openschematic.connector.fabric.client.preview

import net.minecraft.nbt.CompoundTag
import net.minecraft.nbt.NbtAccounter
import net.minecraft.nbt.NbtIo
import java.io.ByteArrayInputStream
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min

/**
 * Compact immutable voxel grid parsed from `.litematic` or Sponge `.schem` (v2/v3) bytes on a background IO thread.
 *
 * Block index layout: `index = (y * length + z) * width + x`. Palette entry `0` is always `minecraft:air`.
 */
class ParsedSchematic(
    val width: Int,
    val height: Int,
    val length: Int,
    val palette: List<String>,
    val blocks: IntArray,
    val nonAirCount: Int,
) {
    fun blockAt(x: Int, y: Int, z: Int): Int {
        if (x < 0 || x >= width || y < 0 || y >= height || z < 0 || z >= length) return 0
        return blocks[(y * length + z) * width + x]
    }
}

object PreviewSchematicParser {
    private const val MAX_PREVIEW_VOLUME = 6_000_000L

    fun parse(bytes: ByteArray): ParsedSchematic? {
        if (bytes.isEmpty()) return null
        val root = runCatching {
            NbtIo.readCompressed(ByteArrayInputStream(bytes), NbtAccounter.unlimitedHeap())
        }.getOrNull() ?: return null

        if (root.contains("Regions")) {
            return parseLitematic(root)
        }
        val schemTag = if (root.contains("Schematic")) root.getCompoundOrEmpty("Schematic") else root
        if (schemTag.contains("Width") && schemTag.contains("Height") && schemTag.contains("Length")) {
            return parseSpongeSchem(schemTag)
        }
        return null
    }

    private fun parseLitematic(root: CompoundTag): ParsedSchematic? {
        val regions = root.getCompoundOrEmpty("Regions")
        if (regions.keySet().isEmpty()) return null

        data class RegionBox(
            val tag: CompoundTag,
            val minX: Int,
            val minY: Int,
            val minZ: Int,
            val sizeX: Int,
            val sizeY: Int,
            val sizeZ: Int,
            val rawSizeX: Int,
            val rawSizeY: Int,
            val rawSizeZ: Int,
        )

        val boxes = ArrayList<RegionBox>()
        var globalMinX = Int.MAX_VALUE
        var globalMinY = Int.MAX_VALUE
        var globalMinZ = Int.MAX_VALUE
        var globalMaxX = Int.MIN_VALUE
        var globalMaxY = Int.MIN_VALUE
        var globalMaxZ = Int.MIN_VALUE

        for (name in regions.keySet()) {
            val reg = regions.getCompoundOrEmpty(name)
            val pos = reg.getCompoundOrEmpty("Position")
            val size = reg.getCompoundOrEmpty("Size")
            val px = pos.getIntOr("x", 0)
            val py = pos.getIntOr("y", 0)
            val pz = pos.getIntOr("z", 0)
            val rsx = size.getIntOr("x", 0)
            val rsy = size.getIntOr("y", 0)
            val rsz = size.getIntOr("z", 0)
            val sx = abs(rsx)
            val sy = abs(rsy)
            val sz = abs(rsz)
            if (sx <= 0 || sy <= 0 || sz <= 0) continue

            val rMinX = if (rsx >= 0) px else px + rsx + 1
            val rMinY = if (rsy >= 0) py else py + rsy + 1
            val rMinZ = if (rsz >= 0) pz else pz + rsz + 1
            val rMaxX = rMinX + sx
            val rMaxY = rMinY + sy
            val rMaxZ = rMinZ + sz

            globalMinX = min(globalMinX, rMinX)
            globalMinY = min(globalMinY, rMinY)
            globalMinZ = min(globalMinZ, rMinZ)
            globalMaxX = max(globalMaxX, rMaxX)
            globalMaxY = max(globalMaxY, rMaxY)
            globalMaxZ = max(globalMaxZ, rMaxZ)
            boxes += RegionBox(reg, rMinX, rMinY, rMinZ, sx, sy, sz, rsx, rsy, rsz)
        }
        if (boxes.isEmpty()) return null

        val width = globalMaxX - globalMinX
        val height = globalMaxY - globalMinY
        val length = globalMaxZ - globalMinZ
        val totalVol = width.toLong() * height.toLong() * length.toLong()
        if (width <= 0 || height <= 0 || length <= 0 || totalVol > MAX_PREVIEW_VOLUME) return null

        val palette = ArrayList<String>().apply { add("minecraft:air") }
        val paletteIndex = HashMap<String, Int>().apply { put("minecraft:air", 0) }
        val blocks = IntArray(totalVol.toInt())
        var nonAir = 0

        for (box in boxes) {
            val regPaletteTag = box.tag.getListOrEmpty("BlockStatePalette")
            val regMap = IntArray(regPaletteTag.size)
            for (i in 0 until regPaletteTag.size) {
                val entry = regPaletteTag.getCompoundOrEmpty(i)
                val canonical = formatBlockState(entry)
                val mapped = if (isAirId(canonical)) {
                    0
                } else {
                    paletteIndex.getOrPut(canonical) {
                        palette.add(canonical)
                        palette.lastIndex
                    }
                }
                regMap[i] = mapped
            }
            val statesLongs = box.tag.getLongArray("BlockStates").orElse(null) ?: continue
            val bits = max(2, ceil(ln(max(1, regPaletteTag.size).toDouble()) / ln(2.0)).toInt())
            val mask = (1L shl bits) - 1L
            val offX = box.minX - globalMinX
            val offY = box.minY - globalMinY
            val offZ = box.minZ - globalMinZ

            val vol = box.sizeX * box.sizeY * box.sizeZ
            for (idx in 0 until vol) {
                val bitStart = idx.toLong() * bits.toLong()
                val longIdx = (bitStart ushr 6).toInt()
                val bitOff = (bitStart and 63L).toInt()
                if (longIdx >= statesLongs.size) break
                var rawVal = (statesLongs[longIdx] ushr bitOff) and mask
                if (bitOff + bits > 64 && longIdx + 1 < statesLongs.size) {
                    val spill = (statesLongs[longIdx + 1] shl (64 - bitOff)) and mask
                    rawVal = rawVal or spill
                }
                val pi = rawVal.toInt()
                if (pi !in regMap.indices) continue
                val globalId = regMap[pi]
                if (globalId == 0) continue

                val lx = idx % box.sizeX
                val rem = idx / box.sizeX
                val lz = rem % box.sizeZ
                val ly = rem / box.sizeZ

                val gx = offX + lx
                val gy = offY + ly
                val gz = offZ + lz
                val dst = (gy * length + gz) * width + gx
                if (blocks[dst] == 0) nonAir++
                blocks[dst] = globalId
            }
        }

        return ParsedSchematic(width, height, length, palette, blocks, nonAir)
    }

    private fun parseSpongeSchem(root: CompoundTag): ParsedSchematic? {
        val width = root.getShortOr("Width", 0).toInt() and 0xFFFF
        val height = root.getShortOr("Height", 0).toInt() and 0xFFFF
        val length = root.getShortOr("Length", 0).toInt() and 0xFFFF
        val totalVol = width.toLong() * height.toLong() * length.toLong()
        if (width <= 0 || height <= 0 || length <= 0 || totalVol > MAX_PREVIEW_VOLUME) return null

        val blocksCompound = if (root.contains("Blocks")) root.getCompoundOrEmpty("Blocks") else root
        val paletteTag = blocksCompound.getCompoundOrEmpty("Palette")
        val dataBytes = blocksCompound.getByteArray("Data").orElse(null)
            ?: root.getByteArray("BlockData").orElse(null)
            ?: return null

        val palette = ArrayList<String>().apply { add("minecraft:air") }
        val paletteIndex = HashMap<String, Int>().apply { put("minecraft:air", 0) }
        var maxRawId = 0
        for (key in paletteTag.keySet()) {
            val rawId = paletteTag.getIntOr(key, 0)
            if (rawId > maxRawId) maxRawId = rawId
        }
        val rawToGlobal = IntArray(maxRawId + 1)
        for (key in paletteTag.keySet()) {
            val rawId = paletteTag.getIntOr(key, 0)
            if (rawId !in rawToGlobal.indices) continue
            val mapped = if (isAirId(key)) {
                0
            } else {
                paletteIndex.getOrPut(key) {
                    palette.add(key)
                    palette.lastIndex
                }
            }
            rawToGlobal[rawId] = mapped
        }

        val blocks = IntArray(totalVol.toInt())
        var nonAir = 0
        var bytePos = 0
        var idx = 0
        val vol = totalVol.toInt()
        while (idx < vol && bytePos < dataBytes.size) {
            var value = 0
            var shift = 0
            while (bytePos < dataBytes.size) {
                val b = dataBytes[bytePos++].toInt() and 0xFF
                value = value or ((b and 0x7F) shl shift)
                if ((b and 0x80) == 0) break
                shift += 7
                if (shift > 28) break
            }
            val globalId = if (value in rawToGlobal.indices) rawToGlobal[value] else 0
            if (globalId != 0) {
                blocks[idx] = globalId
                nonAir++
            }
            idx++
        }

        return ParsedSchematic(width, height, length, palette, blocks, nonAir)
    }

    private fun formatBlockState(entry: CompoundTag): String {
        val name = entry.getStringOr("Name", "minecraft:air")
        val props = entry.getCompoundOrEmpty("Properties")
        if (props.keySet().isEmpty()) return name
        val pairs = props.keySet().sorted().joinToString(",") { k -> "$k=${props.getStringOr(k, "")}" }
        return "$name[$pairs]"
    }

    private fun isAirId(stateStr: String): Boolean {
        val id = stateStr.substringBefore('[')
        return id == "minecraft:air" || id == "minecraft:cave_air" || id == "minecraft:void_air"
    }
}
