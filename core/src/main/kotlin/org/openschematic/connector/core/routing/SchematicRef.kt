package org.openschematic.connector.core.routing

enum class TargetDestination(val wire: String, val label: String) {
    AUTO("auto", "Auto"),
    LITEMATICA("litematica", "Litematica"),
    WORLDEDIT_LOCAL("worldedit_local", "WorldEdit (Local)"),
    WORLDEDIT_SERVER("worldedit_server", "WorldEdit (Server)"),
    FILE("file", "Local File"),
    ;

    companion object {
        fun fromWire(value: String?): TargetDestination = when (value?.lowercase()) {
            "litematica", "lm" -> LITEMATICA
            "worldedit_local", "we_local" -> WORLDEDIT_LOCAL
            "worldedit_server", "we_server", "worldedit", "we" -> WORLDEDIT_SERVER
            "file", "local" -> FILE
            else -> AUTO
        }
    }
}

data class ParsedGetArgs(
    val schematicId: String,
    val destinationOverride: TargetDestination? = null,
    val formatOverride: String? = null,
)

object SchematicRef {
    private val SHORT_ID_REGEX = Regex("^[A-Za-z0-9_-]{6,32}$")
    private val URL_SCHEMATIC_REGEX = Regex("""/schematics/([A-Za-z0-9_-]{6,32})(?:[/?#]|$)""")

    /**
     * Extracts the OpenSchematic short ID from either a raw ID (`uExEM7x1ZJu`)
     * or a web URL (`https://openschematic.org/schematics/uExEM7x1ZJu`).
     */
    fun extractId(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        if (trimmed.startsWith("http://") || trimmed.startsWith("https://") || "/schematics/" in trimmed) {
            return URL_SCHEMATIC_REGEX.find(trimmed)?.groupValues?.getOrNull(1)
        }
        return trimmed.takeIf { SHORT_ID_REGEX.matches(it) }
    }

    /**
     * Parses arguments for `/osc get <id|url> [--lm|--we|--server|--local|--file] [--format=<id>]`.
     */
    fun parseGetArgs(raw: String): Result<ParsedGetArgs> {
        val tokens = raw.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (tokens.isEmpty()) {
            return Result.failure(IllegalArgumentException("Usage: get <id|url> [--lm|--we|--file]"))
        }
        var targetRef: String? = null
        var dest: TargetDestination? = null
        var format: String? = null

        for (token in tokens) {
            when {
                token == "--lm" || token == "--litematica" -> dest = TargetDestination.LITEMATICA
                token == "--we" || token == "--worldedit" || token == "--server" -> dest = TargetDestination.WORLDEDIT_SERVER
                token == "--we-local" || token == "--local-we" -> dest = TargetDestination.WORLDEDIT_LOCAL
                token == "--file" || token == "--local" -> dest = TargetDestination.FILE
                token.startsWith("--format=") -> format = token.substringAfter("--format=").trim().ifEmpty { null }
                token.startsWith("--") -> return Result.failure(IllegalArgumentException("Unknown flag: $token"))
                targetRef == null -> targetRef = token
                else -> return Result.failure(IllegalArgumentException("Unexpected argument: $token"))
            }
        }
        val id = targetRef?.let(::extractId)
            ?: return Result.failure(IllegalArgumentException("Invalid schematic ID or URL: ${targetRef ?: ""}"))
        return Result.success(ParsedGetArgs(id, dest, format))
    }

    fun sanitizeFileName(name: String, fallback: String = "schematic"): String {
        val clean = name.trim().replace(Regex("[^A-Za-z0-9._\\- ]"), "_").trim('_', ' ')
        return clean.ifEmpty { fallback }.take(80)
    }
}
