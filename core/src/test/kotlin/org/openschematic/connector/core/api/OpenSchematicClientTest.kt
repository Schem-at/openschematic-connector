package org.openschematic.connector.core.api

import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.openschematic.connector.core.auth.LocalConfigStore
import org.openschematic.connector.core.routing.SchematicRef
import org.openschematic.connector.core.routing.TargetDestination
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class OpenSchematicClientTest {
    private lateinit var server: HttpServer
    private lateinit var baseUrl: String
    private var lastAuthHeader: String? = null
    private var lastServerHeader: String? = null
    private var lastUploadBody: String? = null
    private val pollCount = AtomicInteger(0)

    @BeforeEach
    fun setUp() {
        pollCount.set(0)
        lastAuthHeader = null
        lastServerHeader = null
        lastUploadBody = null
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)

        server.createContext("/api/v1/schematics") { ex ->
            lastAuthHeader = ex.requestHeaders.getFirst("Authorization")
            lastServerHeader = ex.requestHeaders.getFirst(OpenSchematicClient.SERVER_CREDENTIAL_HEADER)
            when {
                ex.requestMethod == "GET" && ex.requestURI.path == "/api/v1/schematics" -> {
                    respond(
                        ex,
                        200,
                        """
                        {
                          "data": [
                            {
                              "id": "uExEM7x1ZJu",
                              "user_id": 7,
                              "name": "Redstone Vault",
                              "description": "4x4 piston door",
                              "visibility": "public",
                              "format": "litematic",
                              "size_bytes": 4096,
                              "width": 12, "height": 8, "length": 10,
                              "block_count": 320, "block_types": 14,
                              "materials": [{"name": "minecraft:stone", "count": 120}],
                              "heightmap": [[0, 4], [2, 8]],
                              "preview_url": "/api/v1/schematics/uExEM7x1ZJu/preview",
                              "cutout_url": "/api/v1/schematics/uExEM7x1ZJu/cutout",
                              "downloads": 18, "favorites": 5, "favorited": true,
                              "user": {"id": 7, "name": "Nano_", "role": "admin"},
                              "kind": {"id": 1, "path": "redstone", "name": "Redstone"},
                              "tags": [{"id": 2, "path": "redstone/doors", "name": "Doors"}]
                            }
                          ],
                          "meta": {"current_page": 1, "last_page": 2, "per_page": 24, "total": 25}
                        }
                        """.trimIndent(),
                    )
                }
                ex.requestMethod == "POST" && ex.requestURI.path == "/api/v1/schematics" -> {
                    lastUploadBody = ex.requestBody.readAllBytes().toString(StandardCharsets.UTF_8)
                    respond(
                        ex,
                        201,
                        """{"id":"AbCdEf12345","name":"My Build","visibility":"public","format":"litematic"}""",
                    )
                }
                ex.requestMethod == "GET" && ex.requestURI.path == "/api/v1/schematics/uExEM7x1ZJu/download" -> {
                    val bytes = byteArrayOf(0x1F, 0x8B.toByte(), 0x08, 0x00, 0x42)
                    ex.responseHeaders.add("Content-Type", "application/octet-stream")
                    ex.responseHeaders.add("Content-Disposition", "attachment; filename=\"vault.schem\"")
                    ex.sendResponseHeaders(200, bytes.size.toLong())
                    ex.responseBody.use { it.write(bytes) }
                }
                ex.requestMethod == "GET" && ex.requestURI.path == "/api/v1/schematics/rate-limited" -> {
                    ex.responseHeaders.add("Retry-After", "5")
                    respond(ex, 429, """{"message":"Slow down"}""")
                }
                else -> respond(ex, 404, """{"message":"Not found"}""")
            }
        }

        server.createContext("/api/v1/device") { ex ->
            when (ex.requestURI.path) {
                "/api/v1/device" -> respond(
                    ex,
                    200,
                    """
                    {
                      "device_code": "dev_abc",
                      "user_code": "ABCD-1234",
                      "verification_uri": "/link",
                      "expires_in": 600,
                      "interval": 2
                    }
                    """.trimIndent(),
                )
                "/api/v1/device/token" -> {
                    when (pollCount.incrementAndGet()) {
                        1 -> respond(ex, 202, """{"status":"authorization_pending","interval":5}""")
                        2 -> {
                            ex.responseHeaders.add("Retry-After", "10")
                            respond(ex, 429, """{"status":"slow_down","interval":10}""")
                        }
                        else -> respond(
                            ex,
                            200,
                            """{"status":"approved","access_token":"osc_secret123","token_type":"Bearer","abilities":["read","write"]}""",
                        )
                    }
                }
                else -> respond(ex, 404, """{"message":"Not found"}""")
            }
        }

        server.createContext("/api/v1/trust-requests") { ex ->
            lastServerHeader = ex.requestHeaders.getFirst(OpenSchematicClient.SERVER_CREDENTIAL_HEADER)
            when (ex.requestURI.path) {
                "/api/v1/trust-requests" -> respond(
                    ex,
                    201,
                    """{"code":"TRUST-99","poll_token":"pt_1","verification_uri":"/trust/TRUST-99","expires_in":600,"interval":2}""",
                )
                "/api/v1/trust-requests/token" -> respond(
                    ex,
                    200,
                    """{"status":"approved","grant_type":"allow_once","access_token":"osc_once_xyz","token_type":"Bearer","abilities":["read","write"]}""",
                )
                else -> respond(ex, 404, """{"message":"Not found"}""")
            }
        }

        server.start()
        baseUrl = "http://127.0.0.1:${server.address.port}"
    }

    @AfterEach
    fun tearDown() {
        server.stop(0)
    }

    @Test
    fun `lists schematics, sends bearer header, and downloads file`() {
        val client = OpenSchematicClient(baseUrl, tokenProvider = { "osc_testtoken" })
        val listRes = assertIs<ApiResult.Success<SchematicPage>>(client.listSchematics(SchematicQuery(q = "vault")))
        assertEquals("Bearer osc_testtoken", lastAuthHeader)
        assertEquals(1, listRes.value.data.size)
        val schem = listRes.value.data.first()
        assertEquals("uExEM7x1ZJu", schem.id)
        assertEquals("12×8×10", schem.dimensionsLabel)
        assertEquals("12x8x10", schem.asciiDimensionsLabel)
        assertEquals("/api/v1/schematics/uExEM7x1ZJu/cutout", schem.resolvedPreviewPath)
        assertEquals("Nano_", schem.authorName)
        assertTrue(listRes.value.meta.hasNext)

        val dl = assertIs<ApiResult.Success<DownloadedFile>>(client.downloadSchematic("uExEM7x1ZJu", DownloadFormat.SCHEMATIC))
        assertEquals("vault.schem", dl.value.fileName)
        assertContentEquals(byteArrayOf(0x1F, 0x8B.toByte(), 0x08, 0x00, 0x42), dl.value.bytes)
    }

    @Test
    fun `uploads multipart schematic with kind, tags and visibility`() {
        val client = OpenSchematicClient(baseUrl, tokenProvider = { "osc_write" })
        val res = assertIs<ApiResult.Success<Schematic>>(
            client.uploadSchematic(
                UploadRequest(
                    fileName = "door.litematic",
                    bytes = "fake-bytes".toByteArray(),
                    name = "My Build",
                    kind = "redstone",
                    description = "Compact door",
                    visibility = "unlisted",
                    tags = listOf("redstone/doors"),
                ),
            ),
        )
        assertEquals("AbCdEf12345", res.value.id)
        val body = lastUploadBody.orEmpty()
        assertTrue("name=\"kind\"" in body && "redstone" in body)
        assertTrue("name=\"tags[]\"" in body && "redstone/doors" in body)
        assertTrue("filename=\"door.litematic\"" in body)
    }

    @Test
    fun `handles device login polling and redacts token in toString`() {
        val client = OpenSchematicClient(baseUrl)
        val started = assertIs<ApiResult.Success<DeviceCodeResponse>>(client.startDeviceLogin("TestClient"))
        assertEquals("ABCD-1234", started.value.userCode)
        assertEquals("$baseUrl/link", started.value.verificationUri)

        val firstPoll = assertIs<ApiResult.Success<DeviceTokenPollResult>>(client.pollDeviceToken("dev_abc"))
        assertIs<DeviceTokenPollResult.Pending>(firstPoll.value)

        val slowPoll = assertIs<ApiResult.Success<DeviceTokenPollResult>>(client.pollDeviceToken("dev_abc"))
        val slow = assertIs<DeviceTokenPollResult.SlowDown>(slowPoll.value)
        assertEquals(10, slow.intervalSeconds)

        // slow_down must not block unrelated general API calls
        assertIs<ApiResult.Success<SchematicPage>>(client.listSchematics())

        val thirdPoll = assertIs<ApiResult.Success<DeviceTokenPollResult>>(client.pollDeviceToken("dev_abc"))
        val auth = assertIs<DeviceTokenPollResult.Authorized>(thirdPoll.value)
        assertEquals("osc_secret123", auth.token)
        assertFalse("osc_secret123" in auth.toString())
    }

    @Test
    fun `creates and polls server trust requests with X-OpenSchematic-Server header`() {
        val client = OpenSchematicClient(baseUrl)
        val started = assertIs<ApiResult.Success<TrustRequestStart>>(
            client.createTrustRequest(
                serverCredential = "oss_srv_secret",
                playerUuid = "45418653-fadb-4e6d-8dcc-8c79b90ec527",
                playerName = "Nano_",
                abilities = listOf("read", "write"),
                uploadAction = TrustActionUpload(
                    name = "Castle",
                    sizeBytes = 1234L,
                    sha256 = OpenSchematicClient.sha256Hex("castle".toByteArray()),
                ),
            ),
        )
        assertEquals("oss_srv_secret", lastServerHeader)
        assertEquals("TRUST-99", started.value.code)
        assertEquals("$baseUrl/trust/TRUST-99", started.value.verificationUri)

        val poll = assertIs<ApiResult.Success<TrustPollResult>>(
            client.pollTrustRequest("oss_srv_secret", started.value.pollToken),
        )
        val approved = assertIs<TrustPollResult.Approved>(poll.value)
        assertTrue(approved.isSingleUse)
        assertEquals("osc_once_xyz", approved.accessToken)
        assertFalse("osc_once_xyz" in approved.toString())

        // Verify server-issued player token sends BOTH Authorization + X-OpenSchematic-Server
        val serverClient = OpenSchematicClient(
            baseUrl = baseUrl,
            tokenProvider = { approved.accessToken },
            serverCredentialProvider = { "oss_srv_secret" },
        )
        assertIs<ApiResult.Success<SchematicPage>>(serverClient.listSchematics())
        assertEquals("Bearer osc_once_xyz", lastAuthHeader)
        assertEquals("oss_srv_secret", lastServerHeader)
    }

    @Test
    fun `respects 429 retry-after backoff`() {
        val client = OpenSchematicClient(baseUrl)
        val first = assertIs<ApiResult.Failure>(client.getSchematic("rate-limited"))
        val rateLimited = assertIs<ApiError.RateLimited>(first.error)
        assertEquals(5L, rateLimited.retryAfterSeconds)

        // Immediate follow-up is short-circuited locally without hitting the server
        val second = assertIs<ApiResult.Failure>(client.listSchematics())
        assertIs<ApiError.RateLimited>(second.error)
    }

    @Test
    fun `parses schematic references and CLI flags`() {
        assertEquals("uExEM7x1ZJu", SchematicRef.extractId("uExEM7x1ZJu"))
        assertEquals("uExEM7x1ZJu", SchematicRef.extractId("https://openschematic.org/schematics/uExEM7x1ZJu?foo=1"))
        assertNull(SchematicRef.extractId("not valid with spaces"))

        val parsed = SchematicRef.parseGetArgs("https://openschematic.org/schematics/uExEM7x1ZJu --we").getOrThrow()
        assertEquals("uExEM7x1ZJu", parsed.schematicId)
        assertEquals(TargetDestination.WORLDEDIT_SERVER, parsed.destinationOverride)
    }

    @Test
    fun `stores and redacts local config tokens`() {
        val dir = Files.createTempDirectory("osc-config-test")
        try {
            val store = LocalConfigStore(dir)
            store.setToken("osc_topsecret_999")
            assertEquals("osc_topsecret_999", store.tokenFor())
            assertFalse("osc_topsecret_999" in store.toString())

            val reloaded = LocalConfigStore(dir)
            assertEquals("osc_topsecret_999", reloaded.tokenFor())
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    private fun respond(ex: com.sun.net.httpserver.HttpExchange, status: Int, body: String) {
        val bytes = body.toByteArray(StandardCharsets.UTF_8)
        ex.responseHeaders.add("Content-Type", "application/json")
        ex.sendResponseHeaders(status, bytes.size.toLong())
        ex.responseBody.use { it.write(bytes) }
    }
}
