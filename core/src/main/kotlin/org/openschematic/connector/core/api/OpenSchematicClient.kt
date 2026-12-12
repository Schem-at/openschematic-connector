package org.openschematic.connector.core.api

import com.google.gson.Gson
import com.google.gson.JsonElement
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.time.Duration
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

/**
 * Pure-JVM HTTP client for the OpenSchematic `/api/v1` API.
 *
 * - Uses `Authorization: Bearer osc_...` only (never query strings, never cookies).
 * - Never logs tokens.
 * - Honors `429 Too Many Requests` + `Retry-After` backoff.
 */
class OpenSchematicClient(
    baseUrl: String = DEFAULT_BASE_URL,
    private val tokenProvider: () -> String? = { null },
    private val serverCredentialProvider: () -> String? = { null },
    private val userAgent: String = "OpenSchematicConnector/0.1.0",
    trustAllCertificates: Boolean = false,
    connectTimeout: Duration = Duration.ofSeconds(10),
    private val requestTimeout: Duration = Duration.ofSeconds(30),
    httpClient: HttpClient? = null,
) {
    companion object {
        const val DEFAULT_BASE_URL = "https://openschematic.org"
        const val SERVER_CREDENTIAL_HEADER = "X-OpenSchematic-Server"
        const val MAX_UPLOAD_BYTES = 16 * 1024 * 1024

        /**
         * Returns the configured default base URL, honoring `-Dopenschematic.baseUrl` or
         * `OPENSCHEMATIC_BASE_URL` for local development before falling back to [DEFAULT_BASE_URL].
         */
        fun defaultBaseUrl(): String {
            val configured = System.getProperty("openschematic.baseUrl")?.trim()?.takeIf { it.isNotEmpty() }
                ?: System.getenv("OPENSCHEMATIC_BASE_URL")?.trim()?.takeIf { it.isNotEmpty() }
            return normalizeBaseUrl(configured ?: DEFAULT_BASE_URL)
        }

        fun sha256Hex(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

        fun normalizeBaseUrl(raw: String): String {
            var trimmed = raw.trim().trimEnd('/')
            if (trimmed.endsWith("/api/v1")) {
                trimmed = trimmed.removeSuffix("/api/v1")
            }
            return trimmed.ifEmpty { DEFAULT_BASE_URL }
        }
    }

    val baseUrl: String = normalizeBaseUrl(baseUrl)
    val apiBase: String = "$baseUrl/api/v1"

    private val gson = Gson()
    private val blockedUntilMs = AtomicLong(0L)
    private val client: HttpClient = httpClient ?: buildHttpClient(connectTimeout, trustAllCertificates)

    fun schematicWebUrl(id: String): String = "$baseUrl/schematics/$id"
    fun flowWebUrl(id: String): String = "$baseUrl/flows/$id"

    fun listFlows(query: FlowQuery = FlowQuery()): ApiResult<FlowPage> {
        val params = buildList {
            query.q?.takeIf { it.isNotBlank() }?.let { add("q" to it.trim()) }
            query.user?.let { add("user" to it.toString()) }
            if (query.mine) add("mine" to "true")
            if (query.sort.isNotBlank()) add("sort" to query.sort)
            if (query.page > 1) add("page" to query.page.toString())
            if (query.perPage != 24) add("per_page" to query.perPage.coerceIn(1, 100).toString())
        }
        val qs = if (params.isEmpty()) "" else "?" + params.joinToString("&") { (k, v) -> "${enc(k)}=${enc(v)}" }
        return getJson("$apiBase/flows$qs").map { root ->
            val obj = root.asJsonObject
            val items = obj.getAsJsonArray("data")?.map { parseFlowSummary(it.asJsonObject) } ?: emptyList()
            val meta = obj.getAsJsonObject("meta")?.let(::parseMeta) ?: parseMeta(obj)
            FlowPage(items, meta)
        }
    }

    fun getFlow(id: String, ifNoneMatchSha256: String? = null): ApiResult<FlowFetchResult> {
        val clean = id.trim()
        if (clean.isEmpty()) return ApiResult.Failure(ApiError.NotFound("Missing script ID."))
        checkRateLimitBlock()?.let { return ApiResult.Failure(it) }
        val builder = newRequest("$apiBase/flows/${enc(clean)}").GET()
        if (!ifNoneMatchSha256.isNullOrBlank()) {
            builder.header("If-None-Match", "\"${ifNoneMatchSha256.trim()}\"")
        }
        return try {
            val response = client.send(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
            val status = response.statusCode()
            if (status == 304) {
                ApiResult.Success(FlowFetchResult.NotModified)
            } else if (status in 200..299) {
                val root = JsonParser.parseString(response.body().orEmpty())
                ApiResult.Success(FlowFetchResult.Loaded(parseFlowResource(unwrapDataObject(root))))
            } else {
                ApiResult.Failure(mapHttpError(status, response.body().orEmpty(), response))
            }
        } catch (e: IOException) {
            ApiResult.Failure(ApiError.Network("Could not reach $baseUrl: ${e.message}", e))
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            ApiResult.Failure(ApiError.Network("Request interrupted", e))
        }
    }

    fun createFlow(
        name: String,
        description: String? = null,
        visibility: String = "private",
        documentJson: String,
    ): ApiResult<FlowDocumentResource> {
        val body = JsonObject().apply {
            addProperty("name", name.trim())
            description?.takeIf { it.isNotBlank() }?.let { addProperty("description", it.trim()) }
            addProperty("visibility", visibility)
            add("document", JsonParser.parseString(documentJson))
        }
        return executeJson(
            newRequest("$apiBase/flows", requireAuth = true)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body.toString(), StandardCharsets.UTF_8))
                .build(),
        ).map { root -> parseFlowResource(unwrapDataObject(root)) }
    }

    fun updateFlow(
        id: String,
        name: String,
        description: String? = null,
        visibility: String? = null,
        documentJson: String,
        revision: Int? = null,
    ): ApiResult<FlowDocumentResource> {
        val clean = id.trim()
        if (clean.isEmpty()) return ApiResult.Failure(ApiError.NotFound("Missing script ID."))
        val body = JsonObject().apply {
            addProperty("name", name.trim())
            description?.let { addProperty("description", it.trim()) }
            visibility?.let { addProperty("visibility", it) }
            add("document", JsonParser.parseString(documentJson))
            revision?.let { addProperty("revision", it) }
        }
        return executeJson(
            newRequest("$apiBase/flows/${enc(clean)}", requireAuth = true)
                .header("Content-Type", "application/json")
                .PUT(HttpRequest.BodyPublishers.ofString(body.toString(), StandardCharsets.UTF_8))
                .build(),
        ).map { root -> parseFlowResource(unwrapDataObject(root)) }
    }

    /**
     * Runs a saved flow on openschematic.org (`POST /api/v1/flows/{id}/runs`).
     * Only invoked when local execution is unavailable AND the user/admin explicitly agreed.
     */
    fun runFlowRemote(
        flowId: String,
        inputs: JsonObject = JsonObject(),
        schematicFormat: String = "litematic",
    ): ApiResult<RemoteFlowRunResponse> {
        val clean = flowId.trim()
        if (clean.isEmpty()) return ApiResult.Failure(ApiError.NotFound("Missing script ID."))
        val body = JsonObject().apply {
            add("inputs", inputs)
            addProperty("schematic_format", schematicFormat)
            addProperty("trace", false)
        }
        return executeJson(
            newRequest("$apiBase/flows/${enc(clean)}/runs", requireAuth = true)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body.toString(), StandardCharsets.UTF_8))
                .build(),
        ).map { root -> parseRemoteFlowRun(unwrapDataObject(root)) }
    }

    /**
     * Runs an unsaved/local flow ephemerally on openschematic.org (`POST /api/v1/flow-runs`).
     * Only invoked when local execution is unavailable AND the player explicitly agreed to upload it.
     */
    fun runEphemeralFlowRemote(
        documentJson: String,
        inputs: JsonObject = JsonObject(),
        schematicFormat: String = "litematic",
    ): ApiResult<RemoteFlowRunResponse> {
        val body = JsonObject().apply {
            add("document", JsonParser.parseString(documentJson))
            add("inputs", inputs)
            addProperty("schematic_format", schematicFormat)
            addProperty("trace", false)
        }
        return executeJson(
            newRequest("$apiBase/flow-runs", requireAuth = true)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body.toString(), StandardCharsets.UTF_8))
                .build(),
        ).map { root -> parseRemoteFlowRun(unwrapDataObject(root)) }
    }

    fun downloadFlowOutput(outputUrl: String, defaultFileName: String = "output.litematic"): ApiResult<DownloadedFile> {
        val resolved = if (outputUrl.startsWith("http://") || outputUrl.startsWith("https://")) {
            outputUrl
        } else {
            "$baseUrl/${outputUrl.trimStart('/')}"
        }
        return executeBytes(
            newRequest(resolved, requireAuth = true, accept = "application/octet-stream, application/json;q=0.9").GET().build(),
            defaultFileName = defaultFileName,
        )
    }

    fun listSchematics(query: SchematicQuery = SchematicQuery()): ApiResult<SchematicPage> {
        val params = buildList {
            query.q?.takeIf { it.isNotBlank() }?.let { add("q" to it.trim()) }
            query.kind?.takeIf { it.isNotBlank() }?.let { add("kind" to it.trim()) }
            query.tag?.takeIf { it.isNotBlank() }?.let { add("tag" to it.trim()) }
            query.user?.let { add("user" to it.toString()) }
            if (query.mine) add("mine" to "true")
            if (query.favorites) add("favorites" to "true")
            if (query.sort.isNotBlank()) add("sort" to query.sort)
            if (query.page > 1) add("page" to query.page.toString())
            if (query.perPage != 24) add("per_page" to query.perPage.coerceIn(1, 100).toString())
        }
        val qs = if (params.isEmpty()) "" else "?" + params.joinToString("&") { (k, v) -> "${enc(k)}=${enc(v)}" }
        return getJson("$apiBase/schematics$qs").map { root ->
            val obj = root.asJsonObject
            val items = obj.getAsJsonArray("data")?.map { parseSchematic(it.asJsonObject) } ?: emptyList()
            val meta = obj.getAsJsonObject("meta")?.let(::parseMeta)
                ?: parseMeta(obj)
            SchematicPage(items, meta)
        }
    }

    fun getSchematic(id: String): ApiResult<Schematic> {
        val clean = id.trim()
        if (clean.isEmpty()) return ApiResult.Failure(ApiError.NotFound("Missing schematic ID."))
        return getJson("$apiBase/schematics/${enc(clean)}").map { root ->
            parseSchematic(unwrapDataObject(root))
        }
    }

    fun downloadSchematic(id: String, format: String? = null): ApiResult<DownloadedFile> {
        val clean = id.trim()
        if (clean.isEmpty()) return ApiResult.Failure(ApiError.NotFound("Missing schematic ID."))
        val qs = format?.takeIf { it.isNotBlank() }?.let { "?format=${enc(it)}" } ?: ""
        val url = "$apiBase/schematics/${enc(clean)}/download$qs"
        return executeBytes(
            newRequest(url, accept = "application/octet-stream, application/json;q=0.9").GET().build(),
            defaultFileName = defaultDownloadName(clean, format),
        )
    }

    fun downloadPreviewBytes(urlOrPath: String): ApiResult<ByteArray> {
        val resolved = resolveUrl(urlOrPath)
        val sameOrigin = resolved == baseUrl || resolved.startsWith("$baseUrl/")
        val req = newRequest(resolved, includeAuth = sameOrigin, accept = "image/png,image/*;q=0.8").GET().build()
        return executeBytes(req, defaultFileName = "preview.png").map { it.bytes }
    }

    fun listTags(): ApiResult<List<TagInfo>> {
        return getJson("$apiBase/tags").map { root ->
            val arr = when {
                root.isJsonArray -> root.asJsonArray
                root.isJsonObject && root.asJsonObject.has("data") -> root.asJsonObject.getAsJsonArray("data")
                else -> null
            }
            arr?.map { parseTag(it.asJsonObject) } ?: emptyList()
        }
    }

    fun getPlayer(id: Long): ApiResult<PlayerProfile> {
        return getJson("$apiBase/players/$id").map { root ->
            parsePlayerProfile(unwrapDataObject(root))
        }
    }

    fun me(): ApiResult<MeResponse> {
        return getJson("$apiBase/me", requireAuth = true).map { root ->
            val obj = unwrapDataObject(root)
            val playerObj = obj.getAsJsonObject("player") ?: obj.getAsJsonObject("user") ?: obj
            val tokenObj = obj.getAsJsonObject("token")
            MeResponse(
                player = parsePlayerSummary(playerObj),
                token = tokenObj?.let(::parseTokenSummary),
            )
        }
    }

    fun uploadSchematic(request: UploadRequest): ApiResult<Schematic> {
        if (request.bytes.isEmpty()) {
            return ApiResult.Failure(ApiError.Validation("Schematic file is empty."))
        }
        if (request.bytes.size > MAX_UPLOAD_BYTES) {
            return ApiResult.Failure(ApiError.Validation("Schematic exceeds the 16 MB upload limit."))
        }
        val boundary = "----OpenSchematicBoundary${UUID.randomUUID().toString().replace("-", "")}"
        val body = buildMultipartBody(boundary, request)
        val httpReq = newRequest("$apiBase/schematics", requireAuth = true)
            .header("Content-Type", "multipart/form-data; boundary=$boundary")
            .POST(HttpRequest.BodyPublishers.ofByteArray(body))
            .build()
        return executeJson(httpReq).map { root -> parseSchematic(unwrapDataObject(root)) }
    }

    fun updateSchematic(id: String, request: UpdateSchematicRequest): ApiResult<Schematic> {
        val payload = JsonObject().apply {
            addProperty("name", request.name)
            addProperty("kind", request.kind)
            addProperty("visibility", request.visibility)
            add("description", request.description?.let(::JsonPrimitive) ?: JsonNull.INSTANCE)
            val tagArr = com.google.gson.JsonArray()
            request.tags.forEach(tagArr::add)
            add("tags", tagArr)
        }
        val httpReq = newRequest("$apiBase/schematics/${enc(id.trim())}", requireAuth = true)
            .header("Content-Type", "application/json")
            .PUT(HttpRequest.BodyPublishers.ofString(gson.toJson(payload), StandardCharsets.UTF_8))
            .build()
        return executeJson(httpReq).map { root -> parseSchematic(unwrapDataObject(root)) }
    }

    fun deleteSchematic(id: String): ApiResult<Unit> {
        val httpReq = newRequest("$apiBase/schematics/${enc(id.trim())}", requireAuth = true)
            .DELETE()
            .build()
        return executeNoContent(httpReq)
    }

    fun favorite(id: String): ApiResult<FavoriteResponse> {
        val httpReq = newRequest("$apiBase/schematics/${enc(id.trim())}/favorite", requireAuth = true)
            .POST(HttpRequest.BodyPublishers.noBody())
            .build()
        return executeJson(httpReq).map(::parseFavorite)
    }

    fun unfavorite(id: String): ApiResult<FavoriteResponse> {
        val httpReq = newRequest("$apiBase/schematics/${enc(id.trim())}/favorite", requireAuth = true)
            .DELETE()
            .build()
        return executeJson(httpReq).map(::parseFavorite)
    }

    /**
     * Initiates RFC 8628 device login (`POST /api/v1/device`).
     * The user approves the returned short code at `<baseUrl>/link`.
     */
    fun startDeviceLogin(
        clientName: String = "OpenSchematic Connector",
        abilities: List<String> = listOf("read", "write"),
    ): ApiResult<DeviceCodeResponse> {
        val payload = JsonObject().apply {
            addProperty("client_name", clientName)
            val arr = com.google.gson.JsonArray()
            abilities.forEach(arr::add)
            add("abilities", arr)
        }
        val httpReq = newRequest("$apiBase/device", includeAuth = false)
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(gson.toJson(payload), StandardCharsets.UTF_8))
            .build()
        return executeJson(httpReq).map { root ->
            val obj = unwrapDataObject(root)
            val verificationUri = obj.str("verification_uri") ?: "$baseUrl/link"
            DeviceCodeResponse(
                deviceCode = obj.str("device_code") ?: error("Missing device_code"),
                userCode = obj.str("user_code") ?: error("Missing user_code"),
                verificationUri = resolveUrl(verificationUri),
                verificationUriComplete = obj.str("verification_uri_complete")?.let(::resolveUrl),
                expiresIn = obj.int("expires_in") ?: 600,
                interval = (obj.int("interval") ?: 5).coerceAtLeast(2),
            )
        }
    }

    /**
     * Polls `POST /api/v1/device/token` with the device code from [startDeviceLogin].
     */
    fun pollDeviceToken(deviceCode: String): ApiResult<DeviceTokenPollResult> {
        checkRateLimitBlock()?.let { return ApiResult.Failure(it) }
        val payload = JsonObject().apply { addProperty("device_code", deviceCode) }
        val httpReq = newRequest("$apiBase/device/token", includeAuth = false)
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(gson.toJson(payload), StandardCharsets.UTF_8))
            .build()
        return try {
            val response = client.send(httpReq, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
            val status = response.statusCode()
            val body = response.body().orEmpty()
            val json = runCatching { JsonParser.parseString(body) }.getOrNull()?.takeIf { it.isJsonObject }?.asJsonObject

            if (status in 200..299 && json != null) {
                val obj = unwrapDataObject(json)
                val token = obj.str("token") ?: obj.str("access_token") ?: obj.str("plain_text_token")
                if (!token.isNullOrBlank()) {
                    val player = obj.getAsJsonObject("player")?.let(::parsePlayerSummary)
                        ?: obj.getAsJsonObject("user")?.let(::parsePlayerSummary)
                    return ApiResult.Success(DeviceTokenPollResult.Authorized(token, player))
                }
                val state = (obj.str("status") ?: obj.str("error"))?.lowercase()
                return when (state) {
                    "pending", "authorization_pending" -> ApiResult.Success(DeviceTokenPollResult.Pending)
                    "slow_down" -> ApiResult.Success(DeviceTokenPollResult.SlowDown((obj.int("interval") ?: 10).coerceAtLeast(5)))
                    "expired", "expired_token" -> ApiResult.Success(DeviceTokenPollResult.Expired)
                    "denied", "access_denied" -> ApiResult.Success(DeviceTokenPollResult.Denied)
                    else -> ApiResult.Success(DeviceTokenPollResult.Pending)
                }
            }

            if (status == 400 || status == 422 || status == 403 || status == 410 || status == 428) {
                val code = (json?.str("status") ?: json?.str("error") ?: json?.str("code"))?.lowercase()
                when {
                    code == "authorization_pending" || code == "pending" -> return ApiResult.Success(DeviceTokenPollResult.Pending)
                    code == "slow_down" -> return ApiResult.Success(DeviceTokenPollResult.SlowDown((json?.int("interval") ?: 10).coerceAtLeast(5)))
                    code == "expired_token" || code == "expired" || status == 410 -> return ApiResult.Success(DeviceTokenPollResult.Expired)
                    code == "access_denied" || code == "denied" || status == 403 -> return ApiResult.Success(DeviceTokenPollResult.Denied)
                }
            }
            if (status == 429) {
                val retryAfter = parseRetryAfter(response)
                val pollStatus = json?.str("status")?.lowercase()
                if (pollStatus == "slow_down") {
                    val nextInterval = (json.int("interval") ?: retryAfter.toInt()).coerceAtLeast(5)
                    return ApiResult.Success(DeviceTokenPollResult.SlowDown(nextInterval))
                }
                recordRateLimit(retryAfter)
                return ApiResult.Success(DeviceTokenPollResult.SlowDown(retryAfter.toInt().coerceAtLeast(5)))
            }
            ApiResult.Failure(mapHttpError(status, body, response))
        } catch (e: IOException) {
            ApiResult.Failure(ApiError.Network("Network error reaching $baseUrl: ${e.message}", e))
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            ApiResult.Failure(ApiError.Network("Request interrupted", e))
        }
    }

    /**
     * Initiates a server trust request (`POST /api/v1/trust-requests`) using the server's
     * registered `oss_...` credential in `X-OpenSchematic-Server`.
     * The player approves at `<baseUrl>/trust/<code>` (`allow_once`, `trust`, or `deny`).
     */
    fun createTrustRequest(
        serverCredential: String,
        playerUuid: String,
        playerName: String? = null,
        abilities: List<String> = listOf("read", "write"),
        uploadAction: TrustActionUpload? = null,
        provider: String = "java",
    ): ApiResult<TrustRequestStart> {
        val cleanCred = serverCredential.trim()
        if (cleanCred.isEmpty()) {
            return ApiResult.Failure(ApiError.Unauthorized("Server credential (oss_...) is not configured."))
        }
        val compactId = if (provider == "java") playerUuid.replace("-", "").lowercase() else playerUuid.trim()
        val payload = JsonObject().apply {
            val accountObj = JsonObject().apply {
                addProperty("provider", provider)
                addProperty("id", compactId)
                if (!playerName.isNullOrBlank()) addProperty("name", playerName)
            }
            add("minecraft_account", accountObj)
            val arr = com.google.gson.JsonArray()
            abilities.forEach(arr::add)
            add("abilities", arr)
            if (uploadAction != null) {
                val actionObj = JsonObject().apply {
                    addProperty("kind", "upload")
                    addProperty("name", uploadAction.name)
                    addProperty("size_bytes", uploadAction.sizeBytes)
                    addProperty("sha256", uploadAction.sha256)
                    if (!uploadAction.dimensions.isNullOrBlank()) {
                        addProperty("dimensions", uploadAction.dimensions)
                    }
                }
                add("action", actionObj)
            }
        }
        val httpReq = newRequest("$apiBase/trust-requests", includeAuth = false)
            .header(SERVER_CREDENTIAL_HEADER, cleanCred)
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(gson.toJson(payload), StandardCharsets.UTF_8))
            .build()
        return executeJson(httpReq).map { root ->
            val obj = unwrapDataObject(root)
            val code = obj.str("code") ?: error("Missing trust code")
            val pollToken = obj.str("poll_token") ?: error("Missing poll_token")
            val rawUri = obj.str("verification_uri") ?: "/trust/$code"
            TrustRequestStart(
                pollToken = pollToken,
                code = code,
                verificationUri = resolveUrl(rawUri),
                expiresIn = obj.int("expires_in") ?: 600,
                interval = (obj.int("interval") ?: 5).coerceAtLeast(2),
            )
        }
    }

    /**
     * Polls `POST /api/v1/trust-requests/token` with `X-OpenSchematic-Server` and `{ poll_token }`.
     */
    fun pollTrustRequest(
        serverCredential: String,
        pollToken: String,
    ): ApiResult<TrustPollResult> {
        checkRateLimitBlock()?.let { return ApiResult.Failure(it) }
        val cleanCred = serverCredential.trim()
        if (cleanCred.isEmpty()) {
            return ApiResult.Failure(ApiError.Unauthorized("Server credential (oss_...) is not configured."))
        }
        val payload = JsonObject().apply { addProperty("poll_token", pollToken) }
        val httpReq = newRequest("$apiBase/trust-requests/token", includeAuth = false)
            .header(SERVER_CREDENTIAL_HEADER, cleanCred)
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(gson.toJson(payload), StandardCharsets.UTF_8))
            .build()
        return try {
            val response = client.send(httpReq, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
            val status = response.statusCode()
            val body = response.body().orEmpty()
            val json = runCatching { JsonParser.parseString(body) }.getOrNull()?.takeIf { it.isJsonObject }?.asJsonObject

            if (status in 200..299 && json != null) {
                val obj = unwrapDataObject(json)
                val token = obj.str("access_token") ?: obj.str("token")
                if (!token.isNullOrBlank()) {
                    val grantType = obj.str("grant_type")?.lowercase() ?: "trust"
                    val abilities = obj.getAsJsonArray("abilities")?.mapNotNull {
                        it.takeIf { e -> e.isJsonPrimitive }?.asString
                    } ?: emptyList()
                    return ApiResult.Success(
                        TrustPollResult.Approved(
                            accessToken = token,
                            grantType = grantType,
                            abilities = abilities,
                            expiresAt = obj.str("expires_at"),
                        ),
                    )
                }
                val state = (obj.str("status") ?: obj.str("error"))?.lowercase()
                return when (state) {
                    "pending", "authorization_pending" -> ApiResult.Success(TrustPollResult.Pending)
                    "slow_down" -> ApiResult.Success(TrustPollResult.SlowDown((obj.int("interval") ?: 10).coerceAtLeast(5)))
                    "expired", "expired_token" -> ApiResult.Success(TrustPollResult.Expired)
                    "denied", "access_denied" -> ApiResult.Success(TrustPollResult.Denied)
                    else -> ApiResult.Success(TrustPollResult.Pending)
                }
            }

            if (status in setOf(400, 403, 410, 422, 428)) {
                val errCode = (json?.str("status") ?: json?.str("error") ?: json?.str("code"))?.lowercase()
                when {
                    errCode == "pending" || errCode == "authorization_pending" -> return ApiResult.Success(TrustPollResult.Pending)
                    errCode == "slow_down" -> return ApiResult.Success(TrustPollResult.SlowDown((json?.int("interval") ?: 10).coerceAtLeast(5)))
                    errCode == "expired" || errCode == "expired_token" || status == 410 -> return ApiResult.Success(TrustPollResult.Expired)
                    errCode == "denied" || errCode == "access_denied" || status == 403 -> return ApiResult.Success(TrustPollResult.Denied)
                }
            }
            if (status == 429) {
                val retryAfter = parseRetryAfter(response)
                val pollStatus = json?.str("status")?.lowercase()
                if (pollStatus == "slow_down") {
                    val nextInterval = (json.int("interval") ?: retryAfter.toInt()).coerceAtLeast(5)
                    return ApiResult.Success(TrustPollResult.SlowDown(nextInterval))
                }
                recordRateLimit(retryAfter)
                return ApiResult.Success(TrustPollResult.SlowDown(retryAfter.toInt().coerceAtLeast(5)))
            }
            ApiResult.Failure(mapHttpError(status, body, response))
        } catch (e: IOException) {
            ApiResult.Failure(ApiError.Network("Network error reaching $baseUrl: ${e.message}", e))
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            ApiResult.Failure(ApiError.Network("Request interrupted", e))
        }
    }

    // ------------------------------------------------------------------ internals

    private fun getJson(url: String, requireAuth: Boolean = false): ApiResult<JsonElement> {
        val req = newRequest(url, requireAuth = requireAuth).GET().build()
        return executeJson(req)
    }

    private fun newRequest(
        url: String,
        requireAuth: Boolean = false,
        includeAuth: Boolean = true,
        accept: String = "application/json",
    ): HttpRequest.Builder {
        val builder = HttpRequest.newBuilder()
            .uri(URI.create(url))
            .timeout(requestTimeout)
            .header("Accept", accept)
            .header("User-Agent", userAgent)
        if (includeAuth) {
            val token = tokenProvider()?.trim()?.takeIf { it.isNotEmpty() }
            if (token != null) {
                builder.header("Authorization", "Bearer $token")
                // Server-issued player tokens must also present X-OpenSchematic-Server so rotating
                // or disabling the server credential immediately invalidates all its grants.
                val serverCred = serverCredentialProvider()?.trim()?.takeIf { it.isNotEmpty() }
                if (serverCred != null) {
                    builder.header(SERVER_CREDENTIAL_HEADER, serverCred)
                }
            } else if (requireAuth) {
                // Still construct request; caller checks below or server returns 401.
            }
        }
        return builder
    }

    private fun executeJson(request: HttpRequest): ApiResult<JsonElement> {
        checkRateLimitBlock()?.let { return ApiResult.Failure(it) }
        return try {
            val response = client.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
            val status = response.statusCode()
            val body = response.body().orEmpty()
            if (status in 200..299) {
                if (body.isBlank()) {
                    ApiResult.Success(JsonObject())
                } else {
                    ApiResult.Success(JsonParser.parseString(body))
                }
            } else {
                ApiResult.Failure(mapHttpError(status, body, response))
            }
        } catch (e: IOException) {
            ApiResult.Failure(ApiError.Network("Could not reach $baseUrl: ${e.message}", e))
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            ApiResult.Failure(ApiError.Network("Request interrupted", e))
        } catch (e: Exception) {
            ApiResult.Failure(ApiError.Unexpected(0, "Invalid server response: ${e.message}"))
        }
    }

    private fun executeNoContent(request: HttpRequest): ApiResult<Unit> {
        checkRateLimitBlock()?.let { return ApiResult.Failure(it) }
        return try {
            val response = client.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
            val status = response.statusCode()
            if (status in 200..299) {
                ApiResult.Success(Unit)
            } else {
                ApiResult.Failure(mapHttpError(status, response.body().orEmpty(), response))
            }
        } catch (e: IOException) {
            ApiResult.Failure(ApiError.Network("Could not reach $baseUrl: ${e.message}", e))
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            ApiResult.Failure(ApiError.Network("Request interrupted", e))
        }
    }

    private fun executeBytes(request: HttpRequest, defaultFileName: String): ApiResult<DownloadedFile> {
        checkRateLimitBlock()?.let { return ApiResult.Failure(it) }
        return try {
            val response = client.send(request, HttpResponse.BodyHandlers.ofByteArray())
            val status = response.statusCode()
            if (status in 200..299) {
                val disposition = response.headers().firstValue("Content-Disposition").orElse(null)
                val fileName = parseContentDispositionFilename(disposition) ?: defaultFileName
                val contentType = response.headers().firstValue("Content-Type").orElse(null)
                ApiResult.Success(DownloadedFile(response.body(), fileName, contentType))
            } else {
                val bodyStr = response.body()?.toString(StandardCharsets.UTF_8).orEmpty()
                ApiResult.Failure(mapHttpError(status, bodyStr, response))
            }
        } catch (e: IOException) {
            ApiResult.Failure(ApiError.Network("Could not reach $baseUrl: ${e.message}", e))
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            ApiResult.Failure(ApiError.Network("Request interrupted", e))
        }
    }

    private fun checkRateLimitBlock(): ApiError.RateLimited? {
        val now = System.currentTimeMillis()
        val until = blockedUntilMs.get()
        if (until > now) {
            val remaining = ((until - now) + 999L) / 1000L
            return ApiError.RateLimited(remaining)
        }
        return null
    }

    private fun recordRateLimit(retryAfterSeconds: Long) {
        val until = System.currentTimeMillis() + retryAfterSeconds.coerceIn(1L, 300L) * 1000L
        blockedUntilMs.accumulateAndGet(until, ::maxOf)
    }

    private fun parseRetryAfter(response: HttpResponse<*>): Long {
        val raw = response.headers().firstValue("Retry-After").orElse(null)?.trim()
        return raw?.toLongOrNull()?.coerceAtLeast(1L) ?: 10L
    }

    private fun mapHttpError(status: Int, body: String, response: HttpResponse<*>): ApiError {
        val json = runCatching { JsonParser.parseString(body) }.getOrNull()?.takeIf { it.isJsonObject }?.asJsonObject
        val msg = json?.str("message")?.takeIf { it.isNotBlank() }
        return when (status) {
            401 -> ApiError.Unauthorized(msg ?: "Sign in required.")
            403 -> ApiError.Forbidden(msg ?: "You do not have permission for this action.")
            404 -> ApiError.NotFound(msg ?: "Not found.")
            422 -> {
                val fields = mutableMapOf<String, List<String>>()
                json?.getAsJsonObject("errors")?.entrySet()?.forEach { (k, v) ->
                    fields[k] = when {
                        v.isJsonArray -> v.asJsonArray.mapNotNull { it.takeIf { e -> e.isJsonPrimitive }?.asString }
                        v.isJsonPrimitive -> listOf(v.asString)
                        else -> emptyList()
                    }
                }
                ApiError.Validation(msg ?: "Validation failed.", fields)
            }
            429 -> {
                val retryAfter = parseRetryAfter(response)
                recordRateLimit(retryAfter)
                ApiError.RateLimited(retryAfter, msg ?: "Too many requests. Retry in ${retryAfter}s.")
            }
            in 500..599 -> ApiError.ServerError(status, msg ?: "Server error ($status).")
            else -> ApiError.Unexpected(status, msg ?: "Request failed with HTTP $status.")
        }
    }

    private fun resolveUrl(urlOrPath: String): String {
        val trimmed = urlOrPath.trim()
        return if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) {
            trimmed
        } else if (trimmed.startsWith("/")) {
            "$baseUrl$trimmed"
        } else {
            "$baseUrl/$trimmed"
        }
    }

    private fun buildMultipartBody(boundary: String, req: UploadRequest): ByteArray {
        val out = ByteArrayOutputStream()
        fun writeStr(s: String) = out.write(s.toByteArray(StandardCharsets.UTF_8))
        fun addField(name: String, value: String) {
            writeStr("--$boundary\r\n")
            writeStr("Content-Disposition: form-data; name=\"$name\"\r\n\r\n")
            writeStr(value)
            writeStr("\r\n")
        }

        addField("name", req.name)
        addField("kind", req.kind)
        addField("visibility", req.visibility)
        if (!req.description.isNullOrBlank()) {
            addField("description", req.description)
        }
        req.tags.filter { it.isNotBlank() }.forEach { tag ->
            addField("tags[]", tag)
        }

        val safeFileName = req.fileName.replace("\"", "_").replace("\r", "").replace("\n", "")
        writeStr("--$boundary\r\n")
        writeStr("Content-Disposition: form-data; name=\"file\"; filename=\"$safeFileName\"\r\n")
        writeStr("Content-Type: application/octet-stream\r\n\r\n")
        out.write(req.bytes)
        writeStr("\r\n--$boundary--\r\n")
        return out.toByteArray()
    }

    // ------------------------------------------------------------------ JSON parsing

    private fun unwrapDataObject(element: JsonElement): JsonObject {
        val obj = element.asJsonObject
        val data = obj.get("data")
        return if (data != null && data.isJsonObject) data.asJsonObject else obj
    }

    private fun parseSchematic(obj: JsonObject): Schematic {
        val materials = obj.getAsJsonArray("materials")?.mapNotNull { el ->
            el.takeIf { it.isJsonObject }?.asJsonObject?.let { m ->
                MaterialEntry(
                    name = m.str("name") ?: return@let null,
                    count = m.int("count") ?: 0,
                )
            }
        } ?: emptyList()

        val heightmap = obj.getAsJsonArray("heightmap")?.mapNotNull { rowEl ->
            rowEl.takeIf { it.isJsonArray }?.asJsonArray?.map { cell ->
                runCatching { cell.asInt }.getOrDefault(0)
            }
        } ?: emptyList()

        val tags = obj.getAsJsonArray("tags")?.mapNotNull { el ->
            el.takeIf { it.isJsonObject }?.asJsonObject?.let(::parseTag)
        } ?: emptyList()

        val formats = obj.getAsJsonArray("formats")?.mapNotNull { el ->
            el.takeIf { it.isJsonObject }?.asJsonObject?.let { f ->
                DownloadFormat(
                    id = f.str("id") ?: return@let null,
                    name = f.str("name") ?: f.str("id") ?: "",
                    extension = f.str("extension") ?: "",
                )
            }
        } ?: emptyList()

        val parsedUser = obj.getAsJsonObject("user")?.let(::parsePlayerSummary)

        return Schematic(
            id = obj.str("id") ?: "",
            userId = obj.long("user_id") ?: parsedUser?.id ?: 0L,
            name = obj.str("name") ?: "Untitled",
            description = obj.str("description"),
            visibility = obj.str("visibility") ?: "public",
            format = obj.str("format") ?: "",
            sizeBytes = obj.long("size_bytes") ?: 0L,
            width = obj.int("width") ?: 0,
            height = obj.int("height") ?: 0,
            length = obj.int("length") ?: 0,
            blockCount = obj.int("block_count") ?: 0,
            blockTypes = obj.int("block_types") ?: 0,
            materials = materials,
            heightmap = heightmap,
            previewedAt = obj.str("previewed_at"),
            previewUrl = obj.str("preview_url"),
            cutoutUrl = obj.str("cutout_url"),
            downloadUrl = obj.str("download_url"),
            downloads = obj.int("downloads") ?: 0,
            favorites = obj.int("favorites") ?: 0,
            favorited = obj.bool("favorited") ?: false,
            createdAt = obj.str("created_at"),
            updatedAt = obj.str("updated_at"),
            user = parsedUser,
            kind = obj.getAsJsonObject("kind")?.let(::parseTag),
            tags = tags,
            formats = formats,
        )
    }

    private fun parseFlowSummary(obj: JsonObject): FlowSummary = FlowSummary(
        id = obj.str("id") ?: "",
        name = obj.str("name") ?: "Untitled Script",
        description = obj.str("description"),
        visibility = obj.str("visibility") ?: "public",
        user = obj.get("user")?.takeIf { it.isJsonObject }?.asJsonObject?.let(::parsePlayerSummary),
        revision = obj.int("revision") ?: 1,
        documentSha256 = obj.str("document_sha256") ?: "",
        nodeCount = obj.int("node_count") ?: 0,
        scriptCount = obj.int("script_count") ?: 0,
        createdAt = obj.str("created_at"),
        updatedAt = obj.str("updated_at"),
    )

    private fun parseFlowResource(obj: JsonObject): FlowDocumentResource = FlowDocumentResource(
        id = obj.str("id") ?: "",
        name = obj.str("name") ?: "Untitled Script",
        description = obj.str("description"),
        visibility = obj.str("visibility") ?: "public",
        user = obj.get("user")?.takeIf { it.isJsonObject }?.asJsonObject?.let(::parsePlayerSummary),
        revision = obj.int("revision") ?: 1,
        documentSha256 = obj.str("document_sha256") ?: "",
        nodeCount = obj.int("node_count") ?: 0,
        scriptCount = obj.int("script_count") ?: 0,
        documentJson = obj.get("document")?.let { if (it.isJsonPrimitive) it.asString else it.toString() } ?: "{}",
        createdAt = obj.str("created_at"),
        updatedAt = obj.str("updated_at"),
    )

    private fun parseRemoteFlowRun(obj: JsonObject): RemoteFlowRunResponse {
        val outputs = obj.getAsJsonArray("outputs")?.mapNotNull { el ->
            if (!el.isJsonObject) return@mapNotNull null
            val o = el.asJsonObject
            RemoteFlowOutput(
                name = o.str("name") ?: "",
                kind = o.str("kind") ?: "value",
                file = o.str("file"),
                format = o.str("format"),
                bytes = o.int("bytes"),
                url = o.str("url") ?: o.str("download_url"),
            )
        } ?: emptyList()
        return RemoteFlowRunResponse(
            id = obj.str("id") ?: "",
            status = obj.str("status") ?: "completed",
            outputs = outputs,
            error = obj.str("error"),
            errorCode = obj.str("error_code"),
        )
    }

    private fun parseTag(obj: JsonObject): TagInfo = TagInfo(
        id = obj.long("id") ?: 0L,
        path = obj.str("path") ?: "",
        name = obj.str("name") ?: obj.str("path") ?: "",
        description = obj.str("description"),
    )

    private fun parsePlayerSummary(obj: JsonObject): PlayerSummary = PlayerSummary(
        id = obj.long("id") ?: 0L,
        name = obj.str("name") ?: "Unknown",
        headUrl = obj.str("head_url"),
        role = obj.str("role") ?: "member",
    )

    private fun parsePlayerProfile(obj: JsonObject): PlayerProfile {
        val accounts = obj.getAsJsonArray("accounts")?.mapNotNull { el ->
            el.takeIf { it.isJsonObject }?.asJsonObject?.let { a ->
                AccountInfo(
                    id = a.long("id") ?: 0L,
                    provider = a.str("provider") ?: "",
                    providerId = a.str("uuid") ?: a.str("provider_id") ?: "",
                    name = a.str("name") ?: a.str("gamertag") ?: "",
                )
            }
        } ?: emptyList()
        return PlayerProfile(
            id = obj.long("id") ?: 0L,
            name = obj.str("name") ?: "Unknown",
            headUrl = obj.str("head_url"),
            accounts = accounts,
            schematicCount = obj.int("schematic_count") ?: 0,
            createdAt = obj.str("created_at"),
        )
    }

    private fun parseTokenSummary(obj: JsonObject): TokenSummary {
        val abilities = obj.getAsJsonArray("abilities")?.mapNotNull {
            it.takeIf { e -> e.isJsonPrimitive }?.asString
        } ?: emptyList()
        return TokenSummary(
            id = obj.long("id") ?: 0L,
            name = obj.str("name") ?: "",
            abilities = abilities,
            lastUsedAt = obj.str("last_used_at"),
            expiresAt = obj.str("expires_at"),
        )
    }

    private fun parseMeta(obj: JsonObject): PaginationMeta = PaginationMeta(
        currentPage = obj.int("current_page") ?: 1,
        lastPage = obj.int("last_page") ?: 1,
        perPage = obj.int("per_page") ?: 24,
        total = obj.int("total") ?: 0,
        nextPageUrl = obj.str("next_page_url"),
        prevPageUrl = obj.str("prev_page_url"),
    )

    private fun parseFavorite(root: JsonElement): FavoriteResponse {
        val obj = unwrapDataObject(root)
        return FavoriteResponse(
            favorited = obj.bool("favorited") ?: false,
            favorites = obj.int("favorites") ?: 0,
        )
    }

    private fun parseContentDispositionFilename(header: String?): String? {
        if (header.isNullOrBlank()) return null
        val quoted = Regex("""filename="([^"]+)"""").find(header)?.groupValues?.getOrNull(1)
        if (!quoted.isNullOrBlank()) return quoted
        return Regex("""filename=([^;\s]+)""").find(header)?.groupValues?.getOrNull(1)
    }

    private fun defaultDownloadName(id: String, format: String?): String {
        val ext = when (format) {
            DownloadFormat.LITEMATIC -> ".litematic"
            DownloadFormat.SCHEMATIC -> ".schem"
            DownloadFormat.MCSTRUCTURE -> ".mcstructure"
            DownloadFormat.STRUCTURE_SNBT -> ".snbt"
            else -> ".schem"
        }
        return "$id$ext"
    }

    private fun enc(value: String): String = URLEncoder.encode(value, StandardCharsets.UTF_8)

    private fun JsonObject.str(key: String): String? =
        get(key)?.takeIf { !it.isJsonNull && it.isJsonPrimitive }?.asString

    private fun JsonObject.int(key: String): Int? =
        get(key)?.takeIf { !it.isJsonNull && it.isJsonPrimitive }?.let { runCatching { it.asInt }.getOrNull() }

    private fun JsonObject.long(key: String): Long? =
        get(key)?.takeIf { !it.isJsonNull && it.isJsonPrimitive }?.let { runCatching { it.asLong }.getOrNull() }

    private fun JsonObject.bool(key: String): Boolean? =
        get(key)?.takeIf { !it.isJsonNull && it.isJsonPrimitive }?.let { runCatching { it.asBoolean }.getOrNull() }

    private fun buildHttpClient(connectTimeout: Duration, trustAll: Boolean): HttpClient {
        val builder = HttpClient.newBuilder()
            .connectTimeout(connectTimeout)
            .followRedirects(HttpClient.Redirect.NORMAL)
        if (trustAll) {
            val trustManager = object : X509TrustManager {
                override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
                override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
                override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
            }
            val ssl = SSLContext.getInstance("TLS").apply {
                init(null, arrayOf<TrustManager>(trustManager), SecureRandom())
            }
            builder.sslContext(ssl)
        }
        return builder.build()
    }
}
