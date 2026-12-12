package org.openschematic.connector.fabric.command

import com.google.gson.JsonObject
import com.google.gson.JsonPrimitive
import com.mojang.brigadier.CommandDispatcher
import com.mojang.brigadier.arguments.StringArgumentType
import com.mojang.brigadier.context.CommandContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import net.minecraft.commands.CommandSourceStack
import net.minecraft.commands.Commands.argument
import net.minecraft.commands.Commands.literal
//? if >=1.21.11 {
import net.minecraft.server.permissions.Permissions
//?}
import net.minecraft.network.chat.ClickEvent
import net.minecraft.network.chat.Component
import net.minecraft.network.chat.HoverEvent
import net.minecraft.network.chat.MutableComponent
import net.minecraft.network.chat.Style
import net.minecraft.server.level.ServerPlayer
import org.openschematic.connector.core.api.ApiError
import org.openschematic.connector.core.api.ApiResult
import org.openschematic.connector.core.api.DeviceTokenPollResult
import org.openschematic.connector.core.api.DownloadFormat
import org.openschematic.connector.core.api.FlowFetchResult
import org.openschematic.connector.core.api.OpenSchematicClient
import org.openschematic.connector.core.api.SchematicQuery
import org.openschematic.connector.core.api.TrustActionUpload
import org.openschematic.connector.core.api.TrustPollResult
import org.openschematic.connector.core.api.UploadRequest
import org.openschematic.connector.core.flow.BundledFlowRunner
import org.openschematic.connector.core.flow.FlowFailureKind
import org.openschematic.connector.core.flow.FlowRunResult
import org.openschematic.connector.core.flow.FlowSchematicFormat
import org.openschematic.connector.core.flow.FlowTrustStore
import org.openschematic.connector.core.flow.ScriptExecutionMode
import org.openschematic.connector.core.routing.SchematicRef
import org.openschematic.connector.core.ui.OpenSchematicPalette
import org.openschematic.connector.fabric.OpenSchematicMod
import org.openschematic.connector.fabric.ipc.FabricServerIpc
import org.openschematic.connector.fabric.worldedit.FabricWorldEdit
import java.net.URI
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Server-side `/openschematic` and `/osc` commands for Fabric dedicated & integrated servers.
 * Matches the Paper plugin's quiet Artisan voice, with clickable actions for players and plain
 * ASCII fallback for dedicated consoles.
 */
object FabricServerCommand {

    private val activeLogins = ConcurrentHashMap<UUID, Job>()

    fun register(dispatcher: CommandDispatcher<CommandSourceStack>, mod: OpenSchematicMod) {
        for (rootName in listOf("openschematic", "osc")) {
            dispatcher.register(
                literal(rootName)
                    .executes { ctx -> help(ctx) }
                    .then(literal("help").executes { ctx -> help(ctx) })
                    .then(literal("status").executes { ctx -> status(ctx, mod) })
                    .then(
                        literal("search")
                            .executes { ctx -> search(ctx, mod, "") }
                            .then(
                                argument("query", StringArgumentType.greedyString())
                                    .executes { ctx -> search(ctx, mod, StringArgumentType.getString(ctx, "query")) },
                            ),
                    )
                    .then(
                        literal("get")
                            .then(
                                argument("ref", StringArgumentType.greedyString())
                                    .executes { ctx -> get(ctx, mod, StringArgumentType.getString(ctx, "ref")) },
                            ),
                    )
                    .then(literal("login").executes { ctx -> login(ctx, mod) })
                    .then(literal("logout").executes { ctx -> logout(ctx, mod) })
                    .then(
                        literal("upload")
                            .then(
                                argument("name", StringArgumentType.string())
                                    .then(
                                        argument("kind", StringArgumentType.word())
                                            .executes { ctx ->
                                                upload(
                                                    ctx,
                                                    mod,
                                                    StringArgumentType.getString(ctx, "name"),
                                                    StringArgumentType.getString(ctx, "kind"),
                                                    "public",
                                                )
                                            }
                                            .then(
                                                argument("visibility", StringArgumentType.word())
                                                    .executes { ctx ->
                                                        upload(
                                                            ctx,
                                                            mod,
                                                            StringArgumentType.getString(ctx, "name"),
                                                            StringArgumentType.getString(ctx, "kind"),
                                                            StringArgumentType.getString(ctx, "visibility"),
                                                        )
                                                    },
                                            ),
                                    ),
                            ),
                    )
                    .then(
                        literal("script")
                            .executes { ctx -> scriptList(ctx, mod) }
                            .then(literal("list").executes { ctx -> scriptList(ctx, mod) })
                            .then(literal("cancel").executes { ctx -> scriptCancel(ctx, mod) })
                            .then(
                                literal("info")
                                    .then(
                                        argument("target", StringArgumentType.word())
                                            .executes { ctx -> scriptInfo(ctx, mod, StringArgumentType.getString(ctx, "target")) },
                                    ),
                            )
                            .then(
                                literal("run")
                                    .then(
                                        argument("args", StringArgumentType.greedyString())
                                            .executes { ctx -> scriptRun(ctx, mod, StringArgumentType.getString(ctx, "args")) },
                                    ),
                            )
                            .then(
                                literal("allow")
                                    .requires { hasOpPermission(it) }
                                    .then(
                                        argument("flowId", StringArgumentType.word())
                                            .executes { ctx -> scriptAllow(ctx, mod, StringArgumentType.getString(ctx, "flowId"), null) }
                                            .then(
                                                argument("sha256", StringArgumentType.word())
                                                    .executes { ctx ->
                                                        scriptAllow(
                                                            ctx,
                                                            mod,
                                                            StringArgumentType.getString(ctx, "flowId"),
                                                            StringArgumentType.getString(ctx, "sha256"),
                                                        )
                                                    },
                                            ),
                                    ),
                            )
                            .then(
                                literal("revoke")
                                    .requires { hasOpPermission(it) }
                                    .then(
                                        argument("flowId", StringArgumentType.word())
                                            .executes { ctx -> scriptRevoke(ctx, mod, StringArgumentType.getString(ctx, "flowId")) },
                                    ),
                            )
                            .then(
                                literal("reload")
                                    .requires { hasOpPermission(it) }
                                    .executes { ctx -> scriptReload(ctx, mod) },
                            ),
                    )
                    .then(
                        literal("reload")
                            .requires { hasOpPermission(it) }
                            .executes { ctx -> reload(ctx, mod) },
                    ),
            )
        }
    }

    fun shutdown() {
        activeLogins.values.forEach { it.cancel() }
        activeLogins.clear()
    }

    private fun help(ctx: CommandContext<CommandSourceStack>): Int {
        val isPlayer = ctx.source.player != null
        reply(ctx, if (isPlayer) header("Commands") else Component.literal("OpenSchematic - Commands"))
        listOf(
            "/osc search [query]" to "Search schematics",
            "/osc get <id|url>" to "Load a build into WorldEdit",
            "/osc upload <name> <kind> [visibility]" to "Upload your WorldEdit clipboard",
            "/osc login / logout" to "Sign in or out of your account",
            "/osc status" to "Check WorldEdit, account and mod status",
        ).forEach { (cmd, desc) ->
            if (isPlayer) {
                val suggest = cmd.substringBefore(" <").substringBefore(" [") + " "
                reply(
                    ctx,
                    Component.literal("  ")
                        .append(
                            colored(cmd, OpenSchematicPalette.CHAT_INK_RGB).withStyle { style ->
                                style.withClickEvent(ClickEvent.SuggestCommand(suggest))
                                    .withHoverEvent(HoverEvent.ShowText(Component.literal("Click to type $cmd")))
                            },
                        )
                        .append(colored("  $desc", OpenSchematicPalette.CHAT_MUTED_RGB)),
                )
            } else {
                reply(ctx, Component.literal("  $cmd - $desc"))
            }
        }
        return 1
    }

    private fun status(ctx: CommandContext<CommandSourceStack>, mod: OpenSchematicMod): Int {
        val player = ctx.source.player
        val isPlayer = player != null
        val weReady = FabricWorldEdit.isAvailable()
        reply(ctx, if (isPlayer) header("Status") else Component.literal("OpenSchematic - Status"))
        reply(
            ctx,
            kvLine(
                isPlayer,
                "WorldEdit",
                if (weReady) "Ready" else "Not installed",
                if (weReady) OpenSchematicPalette.CHAT_POSITIVE_RGB else OpenSchematicPalette.CHAT_NEGATIVE_RGB,
            ),
        )
        if (player != null) {
            val signedIn = mod.playerTokens.has(player.uuid)
            val connected = FabricServerIpc.isClientConnected(player.uuid)
            reply(
                ctx,
                kvLine(
                    true,
                    "Account",
                    if (signedIn) "Signed in" else "Not signed in (/osc login)",
                    if (signedIn) OpenSchematicPalette.CHAT_POSITIVE_RGB else OpenSchematicPalette.CHAT_MUTED_RGB,
                ),
            )
            reply(
                ctx,
                kvLine(
                    true,
                    "Client mod",
                    if (connected) "Connected" else "Not connected",
                    if (connected) OpenSchematicPalette.CHAT_POSITIVE_RGB else OpenSchematicPalette.CHAT_FAINT_RGB,
                ),
            )
        }
        reply(ctx, kvLine(isPlayer, "Site", displayHost(mod.baseUrl), OpenSchematicPalette.CHAT_MUTED_RGB))
        return 1
    }

    private fun search(ctx: CommandContext<CommandSourceStack>, mod: OpenSchematicMod, query: String): Int {
        val server = ctx.source.server
        val player = ctx.source.player
        val playerId = player?.uuid
        val isPlayer = player != null
        reply(ctx, noteLine(isPlayer, if (query.isNotBlank()) "Searching \"$query\"…" else "Loading schematics…"))
        mod.ioScope.launch {
            val client = mod.clientFor(playerId)
            val res = client.listSchematics(SchematicQuery(q = query.ifBlank { null }, perPage = 8))
            server.execute {
                when (res) {
                    is ApiResult.Failure -> reply(ctx, errorLine(isPlayer, res.error.message))
                    is ApiResult.Success -> {
                        val page = res.value
                        if (page.data.isEmpty()) {
                            reply(
                                ctx,
                                noteLine(
                                    isPlayer,
                                    if (query.isNotBlank()) "No schematics matched \"$query\"." else "No schematics found.",
                                ),
                            )
                            return@execute
                        }
                        val title = if (query.isNotBlank()) {
                            "${page.meta.total} builds for \"$query\""
                        } else {
                            "${page.meta.total} builds (showing ${page.data.size})"
                        }
                        reply(ctx, if (isPlayer) header(title) else Component.literal("OpenSchematic - $title"))
                        for (s in page.data) {
                            if (isPlayer) {
                                val shortName = truncateChatTitle(s.name, 22)
                                val line = Component.literal("  ")
                                    .append(
                                        colored("[Load]", OpenSchematicPalette.CHAT_POSITIVE_RGB).withStyle { style ->
                                            style.withClickEvent(ClickEvent.RunCommand("/osc get ${s.id}"))
                                                .withHoverEvent(HoverEvent.ShowText(Component.literal("Load \"${s.name}\" into WorldEdit")))
                                        },
                                    )
                                val url = runCatching { URI.create(client.schematicWebUrl(s.id)) }.getOrNull()
                                if (url != null) {
                                    line.append(Component.literal(" "))
                                    line.append(
                                        colored("[Web]", OpenSchematicPalette.CHAT_MUTED_RGB).withStyle { style ->
                                            style.withClickEvent(ClickEvent.OpenUrl(url))
                                                .withHoverEvent(HoverEvent.ShowText(Component.literal(url.toString())))
                                        },
                                    )
                                }
                                line.append(Component.literal(" "))
                                line.append(
                                    colored(shortName, OpenSchematicPalette.CHAT_INK_RGB).withStyle { style ->
                                        style.withHoverEvent(
                                            HoverEvent.ShowText(Component.literal("${s.name} · ${s.dimensionsLabel} · by ${s.authorName}")),
                                        )
                                    },
                                )
                                line.append(colored(" · ${s.dimensionsLabel}", OpenSchematicPalette.CHAT_MUTED_RGB))
                                reply(ctx, line)
                            } else {
                                reply(ctx, Component.literal("  - ${s.name} [${s.id}] (${s.asciiDimensionsLabel}) by ${s.authorName}"))
                            }
                        }
                    }
                }
            }
        }
        return 1
    }

    private fun get(ctx: CommandContext<CommandSourceStack>, mod: OpenSchematicMod, rawRef: String): Int {
        val player = ctx.source.player ?: run {
            reply(ctx, errorLine(false, "Only players can load schematics into WorldEdit."))
            return 0
        }
        if (!FabricWorldEdit.isAvailable()) {
            reply(ctx, errorLine(true, "WorldEdit is not installed on this server."))
            return 0
        }
        val id = SchematicRef.extractId(rawRef) ?: run {
            reply(ctx, errorLine(true, "Usage: /osc get <id or link>"))
            return 0
        }
        val server = ctx.source.server
        val playerId = player.uuid
        reply(ctx, noteLine(true, "Downloading $id…"))
        mod.ioScope.launch {
            val res = mod.clientFor(playerId).downloadSchematic(id, DownloadFormat.SCHEMATIC)
            server.execute {
                val livePlayer = server.playerList.getPlayer(playerId) ?: return@execute
                when (res) {
                    is ApiResult.Failure -> sendPlayer(livePlayer, errorLine(true, res.error.message))
                    is ApiResult.Success -> {
                        val ok = FabricWorldEdit.loadIntoClipboard(livePlayer, res.value.bytes)
                        if (ok) {
                            sendPlayer(livePlayer, successLine("Loaded ${res.value.fileName} into WorldEdit. Run //paste to place it."))
                        } else {
                            sendPlayer(livePlayer, errorLine(true, "WorldEdit could not read ${res.value.fileName}."))
                        }
                    }
                }
            }
        }
        return 1
    }

    private fun login(ctx: CommandContext<CommandSourceStack>, mod: OpenSchematicMod): Int {
        val player = ctx.source.player ?: run {
            reply(ctx, errorLine(false, "Only players can sign in with /osc login."))
            return 0
        }
        if (!mod.allowPerPlayerLogin) {
            reply(ctx, errorLine(true, "In-game sign-in is disabled on this server."))
            return 0
        }
        val server = ctx.source.server
        val playerId = player.uuid
        activeLogins.remove(playerId)?.cancel()
        reply(ctx, noteLine(true, "Opening sign-in on ${displayHost(mod.baseUrl)}…"))

        val job = mod.ioScope.launch {
            val client = mod.clientFor(null)
            when (val start = client.startDeviceLogin("Minecraft Fabric Server")) {
                is ApiResult.Failure -> server.execute {
                    server.playerList.getPlayer(playerId)?.let { sendPlayer(it, errorLine(true, start.error.message)) }
                }
                is ApiResult.Success -> {
                    val code = start.value
                    val linkUrl = code.verificationUriComplete ?: code.verificationUri
                    val uri = runCatching { URI.create(linkUrl) }.getOrNull()
                    server.execute {
                        val p = server.playerList.getPlayer(playerId) ?: return@execute
                        sendPlayer(p, header("Sign in on ${displayHost(mod.baseUrl)}"))
                        val msg = colored("  Code ", OpenSchematicPalette.CHAT_MUTED_RGB)
                            .append(colored(code.userCode, OpenSchematicPalette.CHAT_INK_RGB, bold = true))
                            .append(Component.literal("  "))
                        if (uri != null) {
                            msg.append(
                                colored("[Open Link]", OpenSchematicPalette.CHAT_ACCENT_RGB, bold = true).withStyle { style ->
                                    style.withClickEvent(ClickEvent.OpenUrl(uri))
                                        .withHoverEvent(HoverEvent.ShowText(Component.literal(linkUrl)))
                                },
                            )
                            msg.append(Component.literal(" "))
                        }
                        msg.append(
                            colored("[Copy Code]", OpenSchematicPalette.CHAT_MUTED_RGB).withStyle { style ->
                                style.withClickEvent(ClickEvent.CopyToClipboard(code.userCode))
                                    .withHoverEvent(HoverEvent.ShowText(Component.literal("Copy ${code.userCode}")))
                            },
                        )
                        sendPlayer(p, msg)
                    }

                    var interval = code.interval.coerceAtLeast(2)
                    val deadline = System.currentTimeMillis() + code.expiresIn * 1000L
                    while (System.currentTimeMillis() < deadline) {
                        delay(interval * 1000L)
                        when (val poll = client.pollDeviceToken(code.deviceCode)) {
                            is ApiResult.Failure -> {
                                server.execute {
                                    server.playerList.getPlayer(playerId)?.let { sendPlayer(it, errorLine(true, poll.error.message)) }
                                }
                                return@launch
                            }
                            is ApiResult.Success -> when (val state = poll.value) {
                                DeviceTokenPollResult.Pending -> continue
                                is DeviceTokenPollResult.SlowDown -> interval = state.intervalSeconds
                                DeviceTokenPollResult.Expired -> {
                                    server.execute {
                                        server.playerList.getPlayer(playerId)?.let {
                                            sendPlayer(it, warnLine("Sign-in code expired. Run /osc login again."))
                                        }
                                    }
                                    return@launch
                                }
                                DeviceTokenPollResult.Denied -> {
                                    server.execute {
                                        server.playerList.getPlayer(playerId)?.let { sendPlayer(it, errorLine(true, "Sign-in was declined.")) }
                                    }
                                    return@launch
                                }
                                is DeviceTokenPollResult.Authorized -> {
                                    mod.playerTokens.set(playerId, state.token)
                                    val who = state.player?.name ?: "your account"
                                    server.execute {
                                        server.playerList.getPlayer(playerId)?.let { sendPlayer(it, successLine("Signed in as $who.")) }
                                    }
                                    return@launch
                                }
                            }
                        }
                    }
                }
            }
        }
        job.invokeOnCompletion { cause ->
            activeLogins.remove(playerId, job)
            if (cause != null && cause !is CancellationException) {
                mod.logger.warn("Fabric server sign-in error: {}", cause.message)
            }
        }
        activeLogins[playerId] = job
        return 1
    }

    private fun logout(ctx: CommandContext<CommandSourceStack>, mod: OpenSchematicMod): Int {
        val player = ctx.source.player ?: return 0
        activeLogins.remove(player.uuid)?.cancel()
        if (mod.playerTokens.remove(player.uuid)) {
            reply(ctx, successLine("Signed out of OpenSchematic."))
        } else {
            reply(ctx, noteLine(true, "You are not signed in."))
        }
        return 1
    }

    private fun upload(
        ctx: CommandContext<CommandSourceStack>,
        mod: OpenSchematicMod,
        name: String,
        kind: String,
        visibility: String,
    ): Int {
        val player = ctx.source.player ?: run {
            reply(ctx, errorLine(false, "Only players can upload their WorldEdit clipboard."))
            return 0
        }
        if (!FabricWorldEdit.isAvailable()) {
            reply(ctx, errorLine(true, "WorldEdit is not installed on this server."))
            return 0
        }
        val cleanVis = visibility.lowercase().takeIf { it in setOf("public", "unlisted", "private") } ?: "public"
        val bytes = FabricWorldEdit.exportClipboard(player)
        if (bytes == null || bytes.isEmpty()) {
            reply(ctx, errorLine(true, "Your WorldEdit clipboard is empty. Run //copy first."))
            return 0
        }

        val server = ctx.source.server
        val playerId = player.uuid
        val uploadReq = UploadRequest(
            fileName = "${SchematicRef.sanitizeFileName(name)}.schem",
            bytes = bytes,
            name = name,
            kind = kind.lowercase(),
            visibility = cleanVis,
        )

        if (mod.playerTokens.has(playerId)) {
            executeUpload(server, mod, playerId, player.scoreboardName, uploadReq, tokenOverride = null, allowRetryWithTrust = true)
            return 1
        }

        if (mod.serverCredential.isNotBlank()) {
            requestTrustAndRun(
                server = server,
                mod = mod,
                playerId = playerId,
                playerName = player.scoreboardName,
                abilities = listOf("read", "write"),
                uploadAction = TrustActionUpload(
                    name = name,
                    sizeBytes = bytes.size.toLong(),
                    sha256 = OpenSchematicClient.sha256Hex(bytes),
                ),
            ) { grantedToken ->
                executeUpload(server, mod, playerId, player.scoreboardName, uploadReq, tokenOverride = grantedToken, allowRetryWithTrust = false)
            }
            return 1
        }

        reply(ctx, warnLine("Sign in first with /osc login (or upload from the OpenSchematic mod)."))
        return 0
    }

    private fun executeUpload(
        server: net.minecraft.server.MinecraftServer,
        mod: OpenSchematicMod,
        playerId: UUID,
        playerName: String,
        uploadReq: UploadRequest,
        tokenOverride: String?,
        allowRetryWithTrust: Boolean,
    ) {
        server.execute {
            server.playerList.getPlayer(playerId)?.let {
                sendPlayer(it, noteLine(true, "Uploading \"${uploadReq.name}\"…"))
            }
        }
        mod.ioScope.launch {
            val client = mod.clientFor(playerId, tokenOverride = tokenOverride)
            val res = client.uploadSchematic(uploadReq)
            when (res) {
                is ApiResult.Failure -> {
                    if (res.error is ApiError.Unauthorized && tokenOverride == null) {
                        mod.playerTokens.remove(playerId)
                        if (allowRetryWithTrust && mod.serverCredential.isNotBlank()) {
                            server.execute {
                                server.playerList.getPlayer(playerId)?.let {
                                    sendPlayer(it, warnLine("Your server approval expired. Requesting fresh approval…"))
                                }
                            }
                            requestTrustAndRun(
                                server = server,
                                mod = mod,
                                playerId = playerId,
                                playerName = playerName,
                                abilities = listOf("read", "write"),
                                uploadAction = TrustActionUpload(
                                    name = uploadReq.name,
                                    sizeBytes = uploadReq.bytes.size.toLong(),
                                    sha256 = OpenSchematicClient.sha256Hex(uploadReq.bytes),
                                ),
                            ) { grantedToken ->
                                executeUpload(server, mod, playerId, playerName, uploadReq, tokenOverride = grantedToken, allowRetryWithTrust = false)
                            }
                            return@launch
                        }
                    }
                    server.execute {
                        server.playerList.getPlayer(playerId)?.let { sendPlayer(it, errorLine(true, "Upload failed: ${res.error.message}")) }
                    }
                }
                is ApiResult.Success -> server.execute {
                    val p = server.playerList.getPlayer(playerId) ?: return@execute
                    val url = client.schematicWebUrl(res.value.id)
                    val uri = runCatching { URI.create(url) }.getOrNull()
                    val msg = brandPrefix()
                        .append(colored("Uploaded \"${res.value.name}\". ", OpenSchematicPalette.CHAT_POSITIVE_RGB))
                    if (uri != null) {
                        msg.append(
                            colored("[Open]", OpenSchematicPalette.CHAT_INK_RGB).withStyle { style ->
                                style.withClickEvent(ClickEvent.OpenUrl(uri))
                                    .withHoverEvent(HoverEvent.ShowText(Component.literal(url)))
                            },
                        )
                        msg.append(Component.literal(" "))
                        msg.append(
                            colored("[Copy Link]", OpenSchematicPalette.CHAT_MUTED_RGB).withStyle { style ->
                                style.withClickEvent(ClickEvent.CopyToClipboard(url))
                            },
                        )
                    }
                    sendPlayer(p, msg)
                }
            }
        }
    }

    private fun requestTrustAndRun(
        server: net.minecraft.server.MinecraftServer,
        mod: OpenSchematicMod,
        playerId: UUID,
        playerName: String,
        abilities: List<String>,
        uploadAction: TrustActionUpload,
        onApproved: (token: String) -> Unit,
    ) {
        activeLogins.remove(playerId)?.cancel()
        val serverCred = mod.serverCredential
        server.execute {
            server.playerList.getPlayer(playerId)?.let {
                sendPlayer(it, noteLine(true, "Waiting for your approval to upload \"${uploadAction.name}\"…"))
            }
        }
        val job = mod.ioScope.launch {
            val client = mod.clientFor(null)
            when (val start = client.createTrustRequest(serverCred, playerId.toString(), playerName, abilities, uploadAction)) {
                is ApiResult.Failure -> server.execute {
                    server.playerList.getPlayer(playerId)?.let { sendPlayer(it, errorLine(true, "Couldn't request approval: ${start.error.message}")) }
                }
                is ApiResult.Success -> {
                    val req = start.value
                    val uri = runCatching { URI.create(req.verificationUri) }.getOrNull()
                    server.execute {
                        val p = server.playerList.getPlayer(playerId) ?: return@execute
                        sendPlayer(p, header("Approve upload on ${displayHost(mod.baseUrl)}"))
                        val msg = colored("  \"${uploadAction.name}\"  ", OpenSchematicPalette.CHAT_MUTED_RGB)
                        if (uri != null) {
                            msg.append(
                                colored("[Approve in Browser]", OpenSchematicPalette.CHAT_ACCENT_RGB, bold = true).withStyle { style ->
                                    style.withClickEvent(ClickEvent.OpenUrl(uri))
                                        .withHoverEvent(HoverEvent.ShowText(Component.literal(req.verificationUri)))
                                },
                            )
                            msg.append(Component.literal(" "))
                        }
                        msg.append(
                            colored("[Copy Link]", OpenSchematicPalette.CHAT_MUTED_RGB).withStyle { style ->
                                style.withClickEvent(ClickEvent.CopyToClipboard(req.verificationUri))
                            },
                        )
                        sendPlayer(p, msg)
                    }
                    var interval = req.interval.coerceAtLeast(2)
                    val deadline = System.currentTimeMillis() + req.expiresIn * 1000L
                    while (System.currentTimeMillis() < deadline) {
                        delay(interval * 1000L)
                        when (val poll = client.pollTrustRequest(serverCred, req.pollToken)) {
                            is ApiResult.Failure -> {
                                server.execute {
                                    server.playerList.getPlayer(playerId)?.let { sendPlayer(it, errorLine(true, "Approval failed: ${poll.error.message}")) }
                                }
                                return@launch
                            }
                            is ApiResult.Success -> when (val state = poll.value) {
                                TrustPollResult.Pending -> continue
                                is TrustPollResult.SlowDown -> interval = state.intervalSeconds
                                TrustPollResult.Expired -> {
                                    server.execute {
                                        server.playerList.getPlayer(playerId)?.let { sendPlayer(it, warnLine("Approval expired.")) }
                                    }
                                    return@launch
                                }
                                TrustPollResult.Denied -> {
                                    server.execute {
                                        server.playerList.getPlayer(playerId)?.let { sendPlayer(it, errorLine(true, "Upload declined. Nothing was sent.")) }
                                    }
                                    return@launch
                                }
                                is TrustPollResult.Approved -> {
                                    if (!state.isSingleUse) {
                                        mod.playerTokens.set(playerId, state.accessToken)
                                    }
                                    onApproved(state.accessToken)
                                    return@launch
                                }
                            }
                        }
                    }
                }
            }
        }
        job.invokeOnCompletion { activeLogins.remove(playerId, job) }
        activeLogins[playerId] = job
    }

    private fun reload(ctx: CommandContext<CommandSourceStack>, mod: OpenSchematicMod): Int {
        mod.reloadConfig()
        val isPlayer = ctx.source.player != null
        val msg = "Reloaded settings (${displayHost(mod.baseUrl)})."
        reply(ctx, if (isPlayer) successLine(msg) else Component.literal("OpenSchematic: $msg"))
        return 1
    }

    private fun hasOpPermission(source: CommandSourceStack): Boolean {
        //? if >=1.21.11 {
        return source.permissions().hasPermission(Permissions.COMMANDS_GAMEMASTER)
        //?} else {
        /*return source.hasPermission(2)
        *///?}
    }

    private fun colored(text: String, rgb: Int, bold: Boolean = false): MutableComponent =
        Component.literal(text).withStyle(Style.EMPTY.withColor(rgb).withBold(bold))

    private fun brandPrefix(): MutableComponent =
        colored("● ", OpenSchematicPalette.CHAT_ACCENT_RGB)
            .append(colored("OpenSchematic ", OpenSchematicPalette.CHAT_INK_RGB, bold = true))

    private fun header(subtitle: String): MutableComponent =
        brandPrefix().append(colored(" $subtitle", OpenSchematicPalette.CHAT_MUTED_RGB))

    private fun kvLine(isPlayer: Boolean, label: String, value: String, rgb: Int): MutableComponent =
        if (isPlayer) {
            colored("  ${label.padEnd(11, ' ')}", OpenSchematicPalette.CHAT_MUTED_RGB)
                .append(colored(value, rgb))
        } else {
            Component.literal("  $label: $value")
        }

    private fun noteLine(isPlayer: Boolean, message: String): MutableComponent =
        if (isPlayer) {
            brandPrefix().append(colored(message, OpenSchematicPalette.CHAT_MUTED_RGB))
        } else {
            Component.literal("OpenSchematic: $message")
        }

    private fun successLine(message: String): MutableComponent =
        brandPrefix().append(colored(message, OpenSchematicPalette.CHAT_POSITIVE_RGB))

    private fun warnLine(message: String): MutableComponent =
        brandPrefix().append(colored(message, OpenSchematicPalette.CHAT_WARN_RGB))

    private fun errorLine(isPlayer: Boolean, message: String): MutableComponent =
        if (isPlayer) {
            brandPrefix().append(colored(message, OpenSchematicPalette.CHAT_NEGATIVE_RGB))
        } else {
            Component.literal("OpenSchematic [error]: $message")
        }

    private fun displayHost(url: String): String =
        runCatching { URI.create(url).host?.takeIf { it.isNotBlank() } }.getOrNull() ?: url

    private fun truncateChatTitle(raw: String, maxChars: Int): String =
        if (raw.length <= maxChars) raw else raw.take(maxChars - 1).trimEnd() + "…"

    private fun reply(ctx: CommandContext<CommandSourceStack>, msg: Component) {
        ctx.source.sendSystemMessage(msg)
    }

    private fun sendPlayer(player: ServerPlayer, msg: Component) {
        player.sendSystemMessage(msg)
    }

    private fun scriptList(ctx: CommandContext<CommandSourceStack>, mod: OpenSchematicMod): Int {
        val isPlayer = ctx.source.player != null
        val avail = mod.scripts.availability()
        if (avail is BundledFlowRunner.Availability.Unavailable && mod.scripts.settings.executionMode == ScriptExecutionMode.LOCAL) {
            reply(ctx, errorLine(isPlayer, avail.playerMessage))
            return 1
        }
        val local = mod.scripts.workspace.listScripts()
        val allowed = mod.scripts.allowlist.list()
        if (local.isEmpty() && allowed.isEmpty()) {
            reply(
                ctx,
                noteLine(
                    isPlayer,
                    "No scripts installed (mode: ${mod.scripts.settings.allowlistMode.name.lowercase()}). Place files in config/openschematic_connector/scripts/ or run /osc script allow <id>.",
                ),
            )
            return 1
        }
        reply(ctx, noteLine(isPlayer, "Server scripts (local: ${local.size}, allowlisted: ${allowed.size}):"))
        for (e in local) reply(ctx, Component.literal("  [local] ${e.relativePath} - ${e.displayName}"))
        for (e in allowed) reply(ctx, Component.literal("  [site]  ${e.flowId}${e.sha256?.let { " (${it.take(8)})" } ?: ""}"))
        return 1
    }

    private fun scriptInfo(ctx: CommandContext<CommandSourceStack>, mod: OpenSchematicMod, target: String): Int {
        val isPlayer = ctx.source.player != null
        val local = findLocalScript(mod, target)
        if (local != null) {
            mod.ioScope.launch {
                val doc = runCatching { mod.scripts.loadLocalScriptAsFormat3(local) }.getOrNull()
                if (doc == null) {
                    ctx.source.server.execute { reply(ctx, errorLine(isPlayer, "Could not read ${local.relativePath}.")) }
                    return@launch
                }
                val info = mod.scripts.inspectLocal(doc)
                ctx.source.server.execute {
                    reply(ctx, noteLine(isPlayer, "${local.displayName} (local, ${info.nodeCount} nodes, ${info.inputs.size} inputs)"))
                    for (f in info.inputs) reply(ctx, Component.literal("  ${f.name} (${f.kind})"))
                }
            }
            return 1
        }
        mod.ioScope.launch {
            val res = mod.clientFor(ctx.source.player?.uuid).getFlow(target)
            ctx.source.server.execute {
                when (res) {
                    is ApiResult.Failure -> reply(ctx, errorLine(isPlayer, res.error.message))
                    is ApiResult.Success -> {
                        val flow = (res.value as? FlowFetchResult.Loaded)?.flow ?: return@execute
                        val allowed = mod.scripts.allowlist.isAllowed(flow.id, flow.documentSha256)
                        reply(ctx, noteLine(isPlayer, "${flow.name} (#${flow.id} rev ${flow.revision}, allowlisted=$allowed)"))
                    }
                }
            }
        }
        return 1
    }

    private fun scriptRun(ctx: CommandContext<CommandSourceStack>, mod: OpenSchematicMod, rawArgs: String): Int {
        val player = ctx.source.player
        if (player == null) {
            reply(ctx, errorLine(false, "Only players can run scripts into a WorldEdit clipboard."))
            return 1
        }
        if (!FabricWorldEdit.isAvailable()) {
            sendPlayer(player, errorLine(true, "WorldEdit is required on this server to receive script output (scripts never edit world blocks directly)."))
            return 1
        }
        val tokens = rawArgs.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        val target = tokens.firstOrNull() ?: return 1
        val inputs = JsonObject().apply {
            for (tok in tokens.drop(1)) {
                val eq = tok.indexOf('=')
                if (eq <= 0) continue
                val k = tok.substring(0, eq).trim()
                val v = tok.substring(eq + 1).trim()
                when {
                    v.equals("true", true) -> add(k, JsonPrimitive(true))
                    v.equals("false", true) -> add(k, JsonPrimitive(false))
                    v.toLongOrNull() != null -> add(k, JsonPrimitive(v.toLong()))
                    v.toDoubleOrNull() != null -> add(k, JsonPrimitive(v.toDouble()))
                    else -> add(k, JsonPrimitive(v))
                }
            }
        }
        val isOp = hasOpPermission(ctx.source)
        val local = findLocalScript(mod, target)
        if (local != null) {
            val refusal = mod.scripts.checkPermissionAndPolicy(
                isServerLocal = true,
                remoteFlowId = null,
                remoteVisibility = null,
                documentSha256 = "",
                canRunCurated = true,
                canRunSite = isOp,
                canRunCustom = isOp,
            )
            if (refusal != null) {
                sendPlayer(player, errorLine(true, refusal))
                return 1
            }
            sendPlayer(player, noteLine(true, "Running local script \"${local.displayName}\"…"))
            mod.ioScope.launch {
                val doc = runCatching { mod.scripts.loadLocalScriptAsFormat3(local) }.getOrNull() ?: return@launch
                executeFabricServerScript(mod, player, local.displayName, doc, inputs)
            }
            return 1
        }
        sendPlayer(player, noteLine(true, "Fetching script #$target…"))
        mod.ioScope.launch {
            val res = mod.clientFor(player.uuid).getFlow(target)
            when (res) {
                is ApiResult.Failure -> mod.server?.execute { sendPlayer(player, errorLine(true, res.error.message)) }
                is ApiResult.Success -> {
                    val flow = (res.value as? FlowFetchResult.Loaded)?.flow ?: return@launch
                    val sha = flow.documentSha256.ifBlank { FlowTrustStore.sha256Hex(flow.documentJson) }
                    val refusal = mod.scripts.checkPermissionAndPolicy(
                        isServerLocal = false,
                        remoteFlowId = flow.id,
                        remoteVisibility = flow.visibility,
                        documentSha256 = sha,
                        canRunCurated = true,
                        canRunSite = isOp,
                        canRunCustom = isOp,
                    )
                    if (refusal != null) {
                        mod.server?.execute { sendPlayer(player, errorLine(true, refusal)) }
                        return@launch
                    }
                    executeFabricServerScript(mod, player, flow.name, flow.documentJson, inputs)
                }
            }
        }
        return 1
    }

    private fun executeFabricServerScript(
        mod: OpenSchematicMod,
        player: ServerPlayer,
        name: String,
        documentJson: String,
        inputs: JsonObject,
    ) {
        mod.scripts.submitLocalRun(
            player.uuid,
            documentJson,
            inputs,
            FlowSchematicFormat.SCHEM,
            dataVersion = OpenSchematicMod.currentMinecraftDataVersion(),
        )
            .whenComplete { result, err ->
                val srv = mod.server ?: return@whenComplete
                if (err != null) {
                    srv.execute { sendPlayer(player, errorLine(true, "Script failed: ${err.message}")) }
                    return@whenComplete
                }
                when (result) {
                    is FlowRunResult.Failure -> srv.execute {
                        if (result.kind == FlowFailureKind.CANCELLED) sendPlayer(player, noteLine(true, "Cancelled."))
                        else sendPlayer(player, errorLine(true, result.message))
                    }
                    is FlowRunResult.Success -> {
                        val schemBytes = result.firstSchematic()?.data
                        if (schemBytes == null) {
                            srv.execute { sendPlayer(player, noteLine(true, "Script \"$name\" finished with no schematic output.")) }
                            return@whenComplete
                        }
                        val ms = result.stats?.totalMs?.let { String.format(Locale.ROOT, "%.0f ms", it) } ?: ""
                        srv.execute {
                            val loaded = FabricWorldEdit.loadIntoClipboard(player, schemBytes)
                            if (loaded) {
                                sendPlayer(player, successLine("Loaded \"$name\" into your WorldEdit clipboard ($ms). Use //paste when ready."))
                            } else {
                                sendPlayer(player, errorLine(true, "Script succeeded, but WorldEdit could not load the schematic into your clipboard."))
                            }
                        }
                    }
                }
            }
    }

    private fun scriptCancel(ctx: CommandContext<CommandSourceStack>, mod: OpenSchematicMod): Int {
        val player = ctx.source.player ?: return 1
        val cancelled = mod.scripts.cancelForPlayer(player.uuid)
        sendPlayer(player, noteLine(true, if (cancelled) "Cancelled your active script run." else "No active script run."))
        return 1
    }

    private fun scriptAllow(ctx: CommandContext<CommandSourceStack>, mod: OpenSchematicMod, flowId: String, sha256: String?): Int {
        mod.scripts.allowlist.allow(flowId, sha256, addedBy = ctx.source.textName)
        reply(ctx, successLine("Allowlisted script '$flowId'${sha256?.let { " (sha ${it.take(8)})" } ?: ""}."))
        return 1
    }

    private fun scriptRevoke(ctx: CommandContext<CommandSourceStack>, mod: OpenSchematicMod, flowId: String): Int {
        val removed = mod.scripts.allowlist.revoke(flowId)
        reply(ctx, noteLine(ctx.source.player != null, if (removed) "Removed '$flowId' from allowlist." else "'$flowId' was not allowlisted."))
        return 1
    }

    private fun scriptReload(ctx: CommandContext<CommandSourceStack>, mod: OpenSchematicMod): Int {
        val local = mod.scripts.workspace.listScripts().size
        val allowed = mod.scripts.allowlist.list().size
        reply(ctx, successLine("Reloaded server scripts (local: $local, allowlisted: $allowed)."))
        return 1
    }

    private fun findLocalScript(mod: OpenSchematicMod, query: String) =
        mod.scripts.workspace.listScripts().firstOrNull { entry ->
            entry.relativePath.equals(query, true) ||
                entry.displayName.equals(query, true) ||
                entry.relativePath.removeSuffix(".flow.json").removeSuffix(".flow.ts").equals(query, true)
        }
}
