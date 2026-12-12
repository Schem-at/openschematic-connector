package org.openschematic.connector.core.auth

import com.google.gson.GsonBuilder
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.openschematic.connector.core.api.OpenSchematicClient
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.UUID

/**
 * Local client configuration & token persistence.
 *
 * Tokens are stored in a dedicated `credentials.json` with owner-only POSIX
 * permissions (`0600`) when supported, and are NEVER returned by `toString()`.
 */
data class ClientConfig(
    val baseUrl: String = OpenSchematicClient.defaultBaseUrl(),
    val trustAllCertificates: Boolean = false,
    val preferredDestination: String = "auto", // auto | litematica | worldedit | file
    val autoPlaceLitematica: Boolean = true,
    val allowServerOpenUi: Boolean = true,
    val themePreset: String = "dark", // dark | light
    val updateMode: String = "notify", // off | notify | auto
) {
    companion object {
        fun normalizeTheme(raw: String?): String = when (raw?.trim()?.lowercase()) {
            "light", "openschematic_light" -> "light"
            else -> "dark"
        }
    }
}

class LocalConfigStore(private val configDir: Path) {
    private val gson = GsonBuilder().setPrettyPrinting().create()
    private val configPath: Path = configDir.resolve("config.json")
    private val credentialsPath: Path = configDir.resolve("credentials.json")

    @Volatile
    private var cachedConfig: ClientConfig = loadConfig()

    @Volatile
    private var cachedTokens: MutableMap<String, String> = loadTokens()

    fun config(): ClientConfig = cachedConfig

    @Synchronized
    fun updateConfig(transform: (ClientConfig) -> ClientConfig): ClientConfig {
        val next = transform(cachedConfig).let {
            it.copy(
                baseUrl = OpenSchematicClient.normalizeBaseUrl(it.baseUrl),
                themePreset = ClientConfig.normalizeTheme(it.themePreset),
            )
        }
        cachedConfig = next
        saveConfig(next)
        return next
    }

    /** Returns the stored Bearer token for [baseUrl] (default: active config's baseUrl). */
    fun tokenFor(baseUrl: String = cachedConfig.baseUrl): String? {
        val key = OpenSchematicClient.normalizeBaseUrl(baseUrl)
        return cachedTokens[key]?.takeIf { it.isNotBlank() }
    }

    @Synchronized
    fun setToken(token: String?, baseUrl: String = cachedConfig.baseUrl) {
        val key = OpenSchematicClient.normalizeBaseUrl(baseUrl)
        val clean = token?.trim().orEmpty()
        if (clean.isEmpty()) {
            cachedTokens.remove(key)
        } else {
            cachedTokens[key] = clean
        }
        saveTokens(cachedTokens)
    }

    fun hasToken(baseUrl: String = cachedConfig.baseUrl): Boolean = tokenFor(baseUrl) != null

    private fun loadConfig(): ClientConfig {
        if (!Files.isRegularFile(configPath)) return ClientConfig()
        return runCatching {
            val obj = JsonParser.parseString(Files.readString(configPath, StandardCharsets.UTF_8)).asJsonObject
            ClientConfig(
                baseUrl = OpenSchematicClient.normalizeBaseUrl(
                    obj.get("base_url")?.takeIf { !it.isJsonNull }?.asString ?: OpenSchematicClient.DEFAULT_BASE_URL,
                ),
                trustAllCertificates = obj.get("trust_all_certificates")?.takeIf { !it.isJsonNull }?.asBoolean ?: false,
                preferredDestination = obj.get("preferred_destination")?.takeIf { !it.isJsonNull }?.asString ?: "auto",
                autoPlaceLitematica = obj.get("auto_place_litematica")?.takeIf { !it.isJsonNull }?.asBoolean ?: true,
                allowServerOpenUi = obj.get("allow_server_open_ui")?.takeIf { !it.isJsonNull }?.asBoolean ?: true,
                themePreset = ClientConfig.normalizeTheme(
                    obj.get("theme_preset")?.takeIf { !it.isJsonNull }?.asString,
                ),
                updateMode = obj.get("update_mode")?.takeIf { !it.isJsonNull }?.asString ?: "notify",
            )
        }.getOrElse { ClientConfig() }
    }

    private fun saveConfig(cfg: ClientConfig) {
        Files.createDirectories(configDir)
        val obj = JsonObject().apply {
            addProperty("base_url", cfg.baseUrl)
            addProperty("trust_all_certificates", cfg.trustAllCertificates)
            addProperty("preferred_destination", cfg.preferredDestination)
            addProperty("auto_place_litematica", cfg.autoPlaceLitematica)
            addProperty("allow_server_open_ui", cfg.allowServerOpenUi)
            addProperty("theme_preset", cfg.themePreset)
            addProperty("update_mode", cfg.updateMode)
        }
        Files.writeString(configPath, gson.toJson(obj), StandardCharsets.UTF_8)
    }

    private fun loadTokens(): MutableMap<String, String> {
        val out = LinkedHashMap<String, String>()
        if (!Files.isRegularFile(credentialsPath)) return out
        runCatching {
            val obj = JsonParser.parseString(Files.readString(credentialsPath, StandardCharsets.UTF_8)).asJsonObject
            val tokens = obj.getAsJsonObject("tokens") ?: obj
            for ((k, v) in tokens.entrySet()) {
                if (v.isJsonPrimitive) {
                    val value = v.asString.trim()
                    if (value.isNotEmpty()) out[OpenSchematicClient.normalizeBaseUrl(k)] = value
                }
            }
        }
        return out
    }

    private fun saveTokens(tokens: Map<String, String>) {
        Files.createDirectories(configDir)
        val inner = JsonObject()
        for ((k, v) in tokens) inner.addProperty(k, v)
        val root = JsonObject().apply { add("tokens", inner) }
        Files.writeString(credentialsPath, gson.toJson(root), StandardCharsets.UTF_8)
        setOwnerOnlyPermissions(credentialsPath)
    }

    override fun toString(): String = "LocalConfigStore(baseUrl=${cachedConfig.baseUrl}, authenticated=${hasToken()})"
}

/**
 * Per-player token store for servers (Paper/Spigot and Fabric dedicated servers).
 * Players link their own OpenSchematic accounts via `/osc login` so uploads always
 * happen under the player's own identity — never silently under a server owner's token.
 */
class PlayerTokenStore(private val storagePath: Path) {
    private val gson = GsonBuilder().setPrettyPrinting().create()
    private val tokens = LinkedHashMap<UUID, String>()

    init {
        load()
    }

    @Synchronized
    fun get(playerId: UUID): String? = tokens[playerId]?.takeIf { it.isNotBlank() }

    @Synchronized
    fun set(playerId: UUID, token: String?) {
        val clean = token?.trim().orEmpty()
        if (clean.isEmpty()) tokens.remove(playerId) else tokens[playerId] = clean
        save()
    }

    @Synchronized
    fun remove(playerId: UUID): Boolean {
        val removed = tokens.remove(playerId) != null
        if (removed) save()
        return removed
    }

    @Synchronized
    fun has(playerId: UUID): Boolean = !tokens[playerId].isNullOrBlank()

    @Synchronized
    private fun load() {
        tokens.clear()
        if (!Files.isRegularFile(storagePath)) return
        runCatching {
            val obj = JsonParser.parseString(Files.readString(storagePath, StandardCharsets.UTF_8)).asJsonObject
            for ((k, v) in obj.entrySet()) {
                val uuid = runCatching { UUID.fromString(k) }.getOrNull() ?: continue
                if (v.isJsonPrimitive) {
                    val value = v.asString.trim()
                    if (value.isNotEmpty()) tokens[uuid] = value
                }
            }
        }
    }

    @Synchronized
    private fun save() {
        storagePath.parent?.let { Files.createDirectories(it) }
        val obj = JsonObject()
        for ((k, v) in tokens) obj.addProperty(k.toString(), v)
        Files.writeString(storagePath, gson.toJson(obj), StandardCharsets.UTF_8)
        setOwnerOnlyPermissions(storagePath)
    }

    override fun toString(): String = "PlayerTokenStore(linkedPlayers=${tokens.size})"
}

private fun setOwnerOnlyPermissions(path: Path) {
    runCatching {
        Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rw-------"))
    }
}
