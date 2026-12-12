package org.openschematic.connector.core.api

data class DownloadFormat(
    val id: String,
    val name: String,
    val extension: String,
) {
    companion object {
        const val LITEMATIC = "litematic"
        const val SCHEMATIC = "schematic"
        const val MCSTRUCTURE = "mcstructure"
        const val STRUCTURE_SNBT = "structure_snbt"

        val DEFAULTS = listOf(
            DownloadFormat(LITEMATIC, "Litematica", ".litematic"),
            DownloadFormat(SCHEMATIC, "WorldEdit", ".schem"),
            DownloadFormat(MCSTRUCTURE, "Bedrock", ".mcstructure"),
            DownloadFormat(STRUCTURE_SNBT, "SNBT", ".snbt"),
        )
    }
}

data class TagInfo(
    val id: Long,
    val path: String,
    val name: String,
    val description: String? = null,
) {
    val isKind: Boolean get() = '/' !in path
    val depth: Int get() = path.count { it == '/' }
    val parentPath: String? get() = path.lastIndexOf('/').takeIf { it > 0 }?.let { path.substring(0, it) }
}

data class MaterialEntry(
    val name: String,
    val count: Int,
) {
    /** Matches openschematic.org `materialName`: `"minecraft:polished_deepslate"` -> `"Polished deepslate"`. */
    val displayName: String
        get() {
            val parts = name.split(':', limit = 2)
            val ns = if (parts.size == 2) parts[0] else "minecraft"
            val raw = if (parts.size == 2) parts[1] else parts[0]
            val words = raw.replace('_', ' ').trim()
            val label = words.replaceFirstChar { it.uppercase() }
            return if (ns == "minecraft") label else "$label ($ns)"
        }
}

data class PlayerSummary(
    val id: Long,
    val name: String,
    val headUrl: String? = null,
    val role: String = "member",
)

data class AccountInfo(
    val id: Long = 0L,
    val provider: String,
    val providerId: String,
    val name: String,
)

data class PlayerProfile(
    val id: Long,
    val name: String,
    val headUrl: String? = null,
    val accounts: List<AccountInfo> = emptyList(),
    val schematicCount: Int = 0,
    val createdAt: String? = null,
)

data class TokenSummary(
    val id: Long = 0L,
    val name: String = "",
    val abilities: List<String> = emptyList(),
    val lastUsedAt: String? = null,
    val expiresAt: String? = null,
) {
    fun canWrite(): Boolean = "write" in abilities || "*" in abilities
    fun canRead(): Boolean = "read" in abilities || "write" in abilities || "*" in abilities
}

data class MeResponse(
    val player: PlayerSummary,
    val token: TokenSummary? = null,
)

data class Schematic(
    val id: String,
    val userId: Long = 0L,
    val name: String,
    val description: String? = null,
    val visibility: String = "public",
    val format: String = "",
    val sizeBytes: Long = 0L,
    val width: Int = 0,
    val height: Int = 0,
    val length: Int = 0,
    val blockCount: Int = 0,
    val blockTypes: Int = 0,
    val materials: List<MaterialEntry> = emptyList(),
    val heightmap: List<List<Int>> = emptyList(),
    val previewedAt: String? = null,
    val previewUrl: String? = null,
    val cutoutUrl: String? = null,
    val downloadUrl: String? = null,
    val downloads: Int = 0,
    val favorites: Int = 0,
    val favorited: Boolean = false,
    val createdAt: String? = null,
    val updatedAt: String? = null,
    val user: PlayerSummary? = null,
    val kind: TagInfo? = null,
    val tags: List<TagInfo> = emptyList(),
    val formats: List<DownloadFormat> = emptyList(),
) {
    val dimensionsLabel: String get() = "${width}×${height}×${length}"
    val asciiDimensionsLabel: String get() = "${width}x${height}x${length}"
    val authorName: String get() = user?.name ?: "Unknown"
    val formatExtensionLabel: String
        get() = when (format.lowercase()) {
            "litematic" -> ".litematic"
            "schematic" -> ".schem"
            "classic_schematic" -> ".schematic"
            "mcstructure" -> ".mcstructure"
            "structure_snbt" -> ".snbt"
            "snapshot" -> ".nusn"
            else -> format
        }
    val resolvedPreviewPath: String?
        get() = cutoutUrl ?: previewUrl ?: previewedAt?.let { "/api/v1/schematics/$id/preview" }
}

data class PaginationMeta(
    val currentPage: Int = 1,
    val lastPage: Int = 1,
    val perPage: Int = 24,
    val total: Int = 0,
    val nextPageUrl: String? = null,
    val prevPageUrl: String? = null,
) {
    val hasNext: Boolean get() = currentPage < lastPage
    val hasPrev: Boolean get() = currentPage > 1
}

data class SchematicPage(
    val data: List<Schematic>,
    val meta: PaginationMeta,
)

data class SchematicQuery(
    val q: String? = null,
    val kind: String? = null,
    val tag: String? = null,
    val user: Long? = null,
    val mine: Boolean = false,
    val favorites: Boolean = false,
    val sort: String = "newest",
    val page: Int = 1,
    val perPage: Int = 24,
)

class UploadRequest(
    val fileName: String,
    val bytes: ByteArray,
    val name: String,
    val kind: String,
    val description: String? = null,
    val visibility: String = "public",
    val tags: List<String> = emptyList(),
)

data class UpdateSchematicRequest(
    val name: String,
    val kind: String,
    val visibility: String,
    val description: String? = null,
    val tags: List<String> = emptyList(),
)

data class FavoriteResponse(
    val favorited: Boolean,
    val favorites: Int,
)

data class FlowQuery(
    val q: String? = null,
    val mine: Boolean = false,
    val user: Long? = null,
    val sort: String = "newest",
    val page: Int = 1,
    val perPage: Int = 24,
)

data class FlowSummary(
    val id: String,
    val name: String,
    val description: String? = null,
    val visibility: String = "public",
    val user: PlayerSummary? = null,
    val revision: Int = 1,
    val documentSha256: String = "",
    val nodeCount: Int = 0,
    val scriptCount: Int = 0,
    val createdAt: String? = null,
    val updatedAt: String? = null,
) {
    val authorName: String get() = user?.name ?: "Unknown"
}

data class FlowDocumentResource(
    val id: String,
    val name: String,
    val description: String? = null,
    val visibility: String = "public",
    val user: PlayerSummary? = null,
    val revision: Int = 1,
    val documentSha256: String = "",
    val nodeCount: Int = 0,
    val scriptCount: Int = 0,
    val documentJson: String = "{}",
    val createdAt: String? = null,
    val updatedAt: String? = null,
) {
    val authorName: String get() = user?.name ?: "Unknown"
}

data class FlowPage(
    val items: List<FlowSummary>,
    val meta: PaginationMeta,
)

sealed interface FlowFetchResult {
    data object NotModified : FlowFetchResult
    data class Loaded(val flow: FlowDocumentResource) : FlowFetchResult
}

data class RemoteFlowOutput(
    val name: String,
    val kind: String,
    val file: String? = null,
    val format: String? = null,
    val bytes: Int? = null,
    val url: String? = null,
)

data class RemoteFlowRunResponse(
    val id: String,
    val status: String,
    val outputs: List<RemoteFlowOutput> = emptyList(),
    val error: String? = null,
    val errorCode: String? = null,
)

class DownloadedFile(
    val bytes: ByteArray,
    val fileName: String,
    val contentType: String?,
)

data class DeviceCodeResponse(
    val deviceCode: String,
    val userCode: String,
    val verificationUri: String,
    val verificationUriComplete: String? = null,
    val expiresIn: Int = 600,
    val interval: Int = 5,
)

sealed interface DeviceTokenPollResult {
    data object Pending : DeviceTokenPollResult
    data class SlowDown(val intervalSeconds: Int) : DeviceTokenPollResult
    data object Expired : DeviceTokenPollResult
    data object Denied : DeviceTokenPollResult
    data class Authorized(
        val token: String,
        val player: PlayerSummary? = null,
    ) : DeviceTokenPollResult {
        override fun toString(): String = "Authorized(player=${player?.name}, token=<redacted>)"
    }
}

data class TrustActionUpload(
    val name: String,
    val sizeBytes: Long,
    val sha256: String,
    val dimensions: String? = null,
)

data class TrustRequestStart(
    val pollToken: String,
    val code: String,
    val verificationUri: String,
    val expiresIn: Int = 600,
    val interval: Int = 5,
)

sealed interface TrustPollResult {
    data object Pending : TrustPollResult
    data class SlowDown(val intervalSeconds: Int) : TrustPollResult
    data object Expired : TrustPollResult
    data object Denied : TrustPollResult
    data class Approved(
        val accessToken: String,
        val grantType: String, // "allow_once" | "trust"
        val abilities: List<String> = emptyList(),
        val expiresAt: String? = null,
    ) : TrustPollResult {
        val isSingleUse: Boolean get() = grantType == "allow_once"
        override fun toString(): String = "Approved(grantType=$grantType, abilities=$abilities, accessToken=<redacted>)"
    }
}

sealed interface ApiError {
    val message: String

    data class Unauthorized(override val message: String = "Sign in required or token expired.") : ApiError
    data class Forbidden(override val message: String = "Your token does not have permission for this action.") : ApiError
    data class NotFound(override val message: String = "Not found.") : ApiError
    data class Validation(
        override val message: String,
        val fieldErrors: Map<String, List<String>> = emptyMap(),
    ) : ApiError
    data class RateLimited(
        val retryAfterSeconds: Long,
        override val message: String = "Rate limited. Retry in ${retryAfterSeconds}s.",
    ) : ApiError
    data class ServerError(val status: Int, override val message: String) : ApiError
    data class Network(override val message: String, val cause: Throwable? = null) : ApiError
    data class Unexpected(val status: Int, override val message: String) : ApiError
}

sealed interface ApiResult<out T> {
    data class Success<T>(val value: T) : ApiResult<T>
    data class Failure(val error: ApiError) : ApiResult<Nothing>

    fun getOrNull(): T? = (this as? Success)?.value
    fun errorOrNull(): ApiError? = (this as? Failure)?.error

    fun <R> map(transform: (T) -> R): ApiResult<R> = when (this) {
        is Success -> Success(transform(value))
        is Failure -> this
    }
}
