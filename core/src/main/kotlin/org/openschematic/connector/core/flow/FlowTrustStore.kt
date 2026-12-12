package org.openschematic.connector.core.flow

import com.google.gson.GsonBuilder
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest

/**
 * Persists explicit player consent to run a flow locally, keyed by `(flowId, documentSha256)`.
 *
 * Any edit to the flow's Format 3 document changes its SHA-256 digest and automatically
 * requires fresh player review and consent before running.
 */
class FlowTrustStore(private val storagePath: Path) {
    private val gson = GsonBuilder().setPrettyPrinting().create()
    private val trustedHashes = LinkedHashMap<String, String>()

    init {
        load()
    }

    @Synchronized
    fun isTrusted(flowId: String, documentSha256: String): Boolean =
        trustedHashes[flowId.trim()]?.equals(documentSha256.trim(), ignoreCase = true) == true

    @Synchronized
    fun trust(flowId: String, documentSha256: String) {
        val id = flowId.trim()
        val sha = documentSha256.trim().lowercase()
        require(id.isNotEmpty()) { "flowId must not be blank" }
        require(sha.isNotEmpty()) { "documentSha256 must not be blank" }
        trustedHashes[id] = sha
        save()
    }

    @Synchronized
    fun revoke(flowId: String): Boolean {
        val removed = trustedHashes.remove(flowId.trim()) != null
        if (removed) save()
        return removed
    }

    @Synchronized
    fun clear() {
        trustedHashes.clear()
        save()
    }

    @Synchronized
    private fun load() {
        trustedHashes.clear()
        if (!Files.isRegularFile(storagePath)) return
        runCatching {
            val obj = JsonParser.parseString(Files.readString(storagePath, StandardCharsets.UTF_8)).asJsonObject
            val map = obj.getAsJsonObject("trusted") ?: obj
            for ((k, v) in map.entrySet()) {
                if (v.isJsonPrimitive) {
                    val sha = v.asString.trim().lowercase()
                    if (k.isNotBlank() && sha.isNotEmpty()) {
                        trustedHashes[k.trim()] = sha
                    }
                }
            }
        }
    }

    @Synchronized
    private fun save() {
        storagePath.parent?.let { Files.createDirectories(it) }
        val inner = JsonObject()
        for ((k, v) in trustedHashes) inner.addProperty(k, v)
        val root = JsonObject().apply { add("trusted", inner) }
        Files.writeString(storagePath, gson.toJson(root), StandardCharsets.UTF_8)
    }

    companion object {
        fun sha256Hex(text: String): String = sha256Hex(text.toByteArray(StandardCharsets.UTF_8))

        fun sha256Hex(bytes: ByteArray): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
            val sb = StringBuilder(digest.size * 2)
            for (b in digest) {
                sb.append(Character.forDigit((b.toInt() shr 4) and 0xF, 16))
                sb.append(Character.forDigit(b.toInt() and 0xF, 16))
            }
            return sb.toString()
        }
    }
}
