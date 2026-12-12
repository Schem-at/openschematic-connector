package org.openschematic.connector.core.cache

import org.openschematic.connector.core.api.Schematic
import org.openschematic.connector.core.api.TagInfo
import java.util.concurrent.ConcurrentHashMap

class SchematicCache(
    private val schematicTtlMs: Long = 60_000L,
    private val tagsTtlMs: Long = 300_000L,
) {
    private data class Entry<T>(val value: T, val expiresAtMs: Long)

    private val schematics = ConcurrentHashMap<String, Entry<Schematic>>()

    @Volatile
    private var tagsEntry: Entry<List<TagInfo>>? = null

    fun getSchematic(id: String): Schematic? {
        val entry = schematics[id] ?: return null
        if (System.currentTimeMillis() > entry.expiresAtMs) {
            schematics.remove(id, entry)
            return null
        }
        return entry.value
    }

    fun putSchematic(schematic: Schematic) {
        schematics[schematic.id] = Entry(schematic, System.currentTimeMillis() + schematicTtlMs)
    }

    fun invalidateSchematic(id: String) {
        schematics.remove(id)
    }

    fun getTags(): List<TagInfo>? {
        val entry = tagsEntry ?: return null
        if (System.currentTimeMillis() > entry.expiresAtMs) {
            tagsEntry = null
            return null
        }
        return entry.value
    }

    fun putTags(tags: List<TagInfo>) {
        tagsEntry = Entry(tags, System.currentTimeMillis() + tagsTtlMs)
    }

    fun clear() {
        schematics.clear()
        tagsEntry = null
    }
}
