package org.openschematic.connector.bukkit.command

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import net.md_5.bungee.api.ChatColor
import net.md_5.bungee.api.chat.BaseComponent
import net.md_5.bungee.api.chat.ClickEvent
import net.md_5.bungee.api.chat.ComponentBuilder
import net.md_5.bungee.api.chat.HoverEvent
import net.md_5.bungee.api.chat.TextComponent
import net.md_5.bungee.api.chat.hover.content.Text
import org.bukkit.Bukkit
import org.bukkit.command.Command
import org.bukkit.command.CommandExecutor
import org.bukkit.command.CommandSender
import org.bukkit.command.TabCompleter
import org.bukkit.entity.Player
import org.openschematic.connector.bukkit.OpenSchematicPlugin
import org.openschematic.connector.bukkit.worldedit.BukkitWorldEdit
import org.openschematic.connector.core.api.ApiError
import org.openschematic.connector.core.api.ApiResult
import org.openschematic.connector.core.api.DeviceTokenPollResult
import org.openschematic.connector.core.api.DownloadFormat
import org.openschematic.connector.core.api.OpenSchematicClient
import org.openschematic.connector.core.api.SchematicQuery
import org.openschematic.connector.core.api.TrustActionUpload
import org.openschematic.connector.core.api.TrustPollResult
import org.openschematic.connector.core.api.UploadRequest
import org.openschematic.connector.core.routing.SchematicRef
import org.openschematic.connector.core.ui.OpenSchematicPalette
import java.net.URI
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * `/openschematic` (`/osc`, `/oschem`) command for Paper and Spigot servers.
 * Uses OpenSchematic's quiet Artisan palette for players (with clickable actions and tooltips)
 * and clean plain text for consoles and color-stripped terminals.
 */
class OscCommand(private val plugin: OpenSchematicPlugin) : CommandExecutor, TabCompleter {

    private val activeLogins = ConcurrentHashMap<UUID, Job>()
    private val scriptCommands by lazy {
        BukkitScriptCommands(plugin, ::sendNote, ::sendSuccess, ::sendError)
    }

    private val cAccent: ChatColor = ChatColor.of(OpenSchematicPalette.DARK_ACCENT)
    private val cInk: ChatColor = ChatColor.of(OpenSchematicPalette.DARK_INK)
    private val cMuted: ChatColor = ChatColor.of(OpenSchematicPalette.DARK_MUTED)
    private val cFaint: ChatColor = ChatColor.of(OpenSchematicPalette.DARK_FAINT)
    private val cPositive: ChatColor = ChatColor.of(OpenSchematicPalette.DARK_POSITIVE)
    private val cNegative: ChatColor = ChatColor.of(OpenSchematicPalette.DARK_NEGATIVE)
    private val cWarn: ChatColor = ChatColor.of("#f8b803")

    override fun onCommand(sender: CommandSender, command: Command, label: String, args: Array<out String>): Boolean {
        if (!sender.hasPermission("openschematic.use")) {
            sendError(sender, "You don't have permission to use OpenSchematic.")
            return true
        }
        val sub = args.firstOrNull()?.lowercase() ?: "help"
        when (sub) {
            "help" -> sendHelp(sender, label)
            "status" -> handleStatus(sender)
            "search", "list" -> handleSearch(sender, args.drop(1).joinToString(" ").trim())
            "get", "download" -> handleGet(sender, args.drop(1).joinToString(" ").trim())
            "login" -> handleLogin(sender)
            "logout" -> handleLogout(sender)
            "upload" -> handleUpload(sender, args.drop(1))
            "script", "scripts" -> scriptCommands.handle(sender, label, args.drop(1))
            "update" -> handleUpdate(sender, args.drop(1))
            "reload" -> handleReload(sender)
            else -> sendHelp(sender, label)
        }
        return true
    }

    override fun onTabComplete(
        sender: CommandSender,
        command: Command,
        alias: String,
        args: Array<out String>,
    ): List<String> {
        if (args.size == 1) {
            val base = mutableListOf("help", "status", "search", "get", "upload", "script", "login", "logout")
            if (sender.hasPermission("openschematic.admin")) {
                base += "update"
                base += "reload"
            }
            return base.filter { it.startsWith(args[0], ignoreCase = true) }
        }
        if (args[0].equals("script", ignoreCase = true) || args[0].equals("scripts", ignoreCase = true)) {
            return scriptCommands.tabComplete(sender, args.drop(1))
        }
        if (args[0].equals("update", ignoreCase = true) && args.size == 2 && sender.hasPermission("openschematic.admin")) {
            return listOf("check", "stage").filter { it.startsWith(args[1], ignoreCase = true) }
        }
        if (args[0].equals("upload", ignoreCase = true)) {
            if (args.size == 3) {
                val cachedKinds = plugin.cache.getTags()?.filter { it.isKind }?.map { it.path }.orEmpty()
                return cachedKinds.filter { it.startsWith(args[2], ignoreCase = true) }
            }
            if (args.size == 4) {
                return listOf("public", "unlisted", "private").filter { it.startsWith(args[3], ignoreCase = true) }
            }
        }
        return emptyList()
    }

    private fun sendHelp(sender: CommandSender, label: String) {
        sendHeader(sender, "Commands")
        val entries = mutableListOf(
            "/$label search [query]" to "Search schematics",
            "/$label get <id|url>" to "Load a build into WorldEdit",
            "/$label upload <name> <kind> [visibility]" to "Upload your WorldEdit clipboard",
            "/$label script <list|info|run|cancel>" to "Run allowlisted scripts into WorldEdit",
            "/$label login / logout" to "Sign in or out of your account",
            "/$label status" to "Check WorldEdit, account and mod status",
        )
        if (sender.hasPermission("openschematic.admin")) {
            entries += "/$label update [check|stage]" to "Check or stage plugin updates"
            entries += "/$label reload" to "Reload server settings"
        }
        for ((cmd, desc) in entries) {
            if (sender is Player) {
                val line = ComponentBuilder("  ").color(cFaint)
                    .append(cmd).color(cInk)
                    .event(ClickEvent(ClickEvent.Action.SUGGEST_COMMAND, cmd.substringBefore(" <").substringBefore(" [") + " "))
                    .event(HoverEvent(HoverEvent.Action.SHOW_TEXT, Text("Click to type $cmd")))
                    .append("  $desc").color(cMuted)
                    .create()
                sender.spigot().sendMessage(*line)
            } else {
                sender.sendMessage("  $cmd - $desc")
            }
        }
    }

    private fun handleStatus(sender: CommandSender) {
        sendHeader(sender, "Status")
        val weReady = BukkitWorldEdit.isAvailable()
        sendKv(sender, "WorldEdit", if (weReady) "Ready" else "Not installed", if (weReady) cPositive else cNegative)
        if (sender is Player) {
            val signedIn = plugin.playerTokens.has(sender.uniqueId)
            val modConnected = plugin.ipcBridge.isClientConnected(sender.uniqueId)
            sendKv(
                sender,
                "Account",
                if (signedIn) "Signed in" else "Not signed in (/osc login)",
                if (signedIn) cPositive else cMuted,
            )
            sendKv(
                sender,
                "Client mod",
                if (modConnected) "Connected" else "Not connected",
                if (modConnected) cPositive else cFaint,
            )
        }
        sendKv(sender, "Site", displayHost(plugin.baseUrl), cMuted)
    }

    private fun handleSearch(sender: CommandSender, query: String) {
        val playerId = (sender as? Player)?.uniqueId
        sendNote(sender, if (query.isNotBlank()) "Searching \"$query\"…" else "Loading schematics…")
        plugin.ioScope.launch {
            val client = plugin.clientFor(playerId)
            val result = client.listSchematics(SchematicQuery(q = query.ifBlank { null }, perPage = 8))
            runSync {
                when (result) {
                    is ApiResult.Failure -> sendError(sender, result.error.message)
                    is ApiResult.Success -> {
                        val page = result.value
                        if (page.data.isEmpty()) {
                            sendNote(sender, if (query.isNotBlank()) "No schematics matched \"$query\"." else "No schematics found.")
                            return@runSync
                        }
                        val title = if (query.isNotBlank()) {
                            "${page.meta.total} builds for \"$query\""
                        } else {
                            "${page.meta.total} builds (showing ${page.data.size})"
                        }
                        sendHeader(sender, title)
                        for (s in page.data) {
                            if (sender is Player) {
                                val shortName = truncateChatTitle(s.name, 22)
                                val row = ComponentBuilder("  ").color(cFaint)
                                    .append("[Load]").color(cPositive)
                                    .event(ClickEvent(ClickEvent.Action.RUN_COMMAND, "/osc get ${s.id}"))
                                    .event(HoverEvent(HoverEvent.Action.SHOW_TEXT, Text("Load \"${s.name}\" into WorldEdit")))
                                    .append(" ").color(cFaint)
                                    .append("[Web]").color(cMuted)
                                    .event(ClickEvent(ClickEvent.Action.OPEN_URL, client.schematicWebUrl(s.id)))
                                    .event(HoverEvent(HoverEvent.Action.SHOW_TEXT, Text(client.schematicWebUrl(s.id))))
                                    .append(" ").color(cFaint)
                                    .append(shortName).color(cInk)
                                    .event(HoverEvent(HoverEvent.Action.SHOW_TEXT, Text("${s.name} · ${s.dimensionsLabel} · by ${s.authorName}")))
                                    .append(" · ${s.dimensionsLabel}").color(cMuted)
                                    .create()
                                sender.spigot().sendMessage(*row)
                            } else {
                                sender.sendMessage("  - ${s.name} [${s.id}] (${s.asciiDimensionsLabel}) by ${s.authorName}")
                            }
                        }
                    }
                }
            }
        }
    }

    private fun handleGet(sender: CommandSender, rawRef: String) {
        if (sender !is Player) {
            sendError(sender, "Only players can load schematics into WorldEdit.")
            return
        }
        if (!sender.hasPermission("openschematic.download")) {
            sendError(sender, "You don't have permission to download schematics.")
            return
        }
        if (!BukkitWorldEdit.isAvailable()) {
            sendError(sender, "WorldEdit is not installed on this server.")
            return
        }
        val id = SchematicRef.extractId(rawRef)
        if (id == null) {
            sendError(sender, "Usage: /osc get <id or link>")
            return
        }

        sendNote(sender, "Downloading $id…")
        val playerId = sender.uniqueId
        plugin.ioScope.launch {
            val client = plugin.clientFor(playerId)
            val result = client.downloadSchematic(id, DownloadFormat.SCHEMATIC)
            runSync {
                val player = Bukkit.getPlayer(playerId) ?: return@runSync
                when (result) {
                    is ApiResult.Failure -> sendError(player, result.error.message)
                    is ApiResult.Success -> {
                        val loaded = BukkitWorldEdit.loadIntoClipboard(player, result.value.bytes, plugin.logger)
                        if (loaded) {
                            sendSuccess(player, "Loaded ${result.value.fileName} into WorldEdit. Run //paste to place it.")
                        } else {
                            sendError(player, "WorldEdit could not read ${result.value.fileName}.")
                        }
                    }
                }
            }
        }
    }

    private fun handleLogin(sender: CommandSender) {
        if (sender !is Player) {
            sendError(sender, "Only players can sign in with /osc login.")
            return
        }
        if (!plugin.allowPerPlayerLogin) {
            sendError(sender, "In-game sign-in is disabled on this server.")
            return
        }
        val playerId = sender.uniqueId
        activeLogins.remove(playerId)?.cancel()

        sendNote(sender, "Opening sign-in on ${displayHost(plugin.baseUrl)}…")
        val job = plugin.ioScope.launch {
            val client = plugin.clientFor(null)
            when (val start = client.startDeviceLogin("Minecraft Server (${Bukkit.getName()})")) {
                is ApiResult.Failure -> runSync {
                    Bukkit.getPlayer(playerId)?.let { sendError(it, "Couldn't start sign-in: ${start.error.message}") }
                }
                is ApiResult.Success -> {
                    val code = start.value
                    val linkUrl = code.verificationUriComplete ?: code.verificationUri
                    runSync {
                        val p = Bukkit.getPlayer(playerId) ?: return@runSync
                        sendHeader(p, "Sign in on ${displayHost(plugin.baseUrl)}")
                        val msg = ComponentBuilder("  Code ").color(cMuted)
                            .append(code.userCode).color(cInk).bold(true)
                            .append("  ").bold(false)
                            .append("[Open Link]").color(cAccent).bold(true)
                            .event(ClickEvent(ClickEvent.Action.OPEN_URL, linkUrl))
                            .event(HoverEvent(HoverEvent.Action.SHOW_TEXT, Text(linkUrl)))
                            .append(" ").bold(false)
                            .append("[Copy Code]").color(cMuted)
                            .event(ClickEvent(ClickEvent.Action.COPY_TO_CLIPBOARD, code.userCode))
                            .event(HoverEvent(HoverEvent.Action.SHOW_TEXT, Text("Copy ${code.userCode}")))
                            .create()
                        p.spigot().sendMessage(*msg)
                    }

                    var intervalSec = code.interval.coerceAtLeast(2)
                    val deadlineMs = System.currentTimeMillis() + code.expiresIn * 1000L
                    while (System.currentTimeMillis() < deadlineMs) {
                        delay(intervalSec * 1000L)
                        when (val poll = client.pollDeviceToken(code.deviceCode)) {
                            is ApiResult.Failure -> {
                                runSync {
                                    Bukkit.getPlayer(playerId)?.let { sendError(it, "Sign-in failed: ${poll.error.message}") }
                                }
                                return@launch
                            }
                            is ApiResult.Success -> when (val state = poll.value) {
                                DeviceTokenPollResult.Pending -> continue
                                is DeviceTokenPollResult.SlowDown -> intervalSec = state.intervalSeconds
                                DeviceTokenPollResult.Expired -> {
                                    runSync {
                                        Bukkit.getPlayer(playerId)?.let { sendWarn(it, "Sign-in code expired. Run /osc login again.") }
                                    }
                                    return@launch
                                }
                                DeviceTokenPollResult.Denied -> {
                                    runSync {
                                        Bukkit.getPlayer(playerId)?.let { sendError(it, "Sign-in was declined.") }
                                    }
                                    return@launch
                                }
                                is DeviceTokenPollResult.Authorized -> {
                                    plugin.playerTokens.set(playerId, state.token)
                                    val who = state.player?.name ?: "your account"
                                    runSync {
                                        Bukkit.getPlayer(playerId)?.let { sendSuccess(it, "Signed in as $who.") }
                                    }
                                    return@launch
                                }
                            }
                        }
                    }
                    runSync {
                        Bukkit.getPlayer(playerId)?.let { sendWarn(it, "Sign-in timed out. Run /osc login again.") }
                    }
                }
            }
        }
        job.invokeOnCompletion { cause ->
            activeLogins.remove(playerId, job)
            if (cause != null && cause !is CancellationException) {
                plugin.logger.warning("Sign-in error: ${cause.message}")
            }
        }
        activeLogins[playerId] = job
    }

    private fun handleLogout(sender: CommandSender) {
        if (sender !is Player) return
        activeLogins.remove(sender.uniqueId)?.cancel()
        if (plugin.playerTokens.remove(sender.uniqueId)) {
            sendSuccess(sender, "Signed out of OpenSchematic.")
        } else {
            sendNote(sender, "You are not signed in.")
        }
    }

    private fun handleUpload(sender: CommandSender, args: List<String>) {
        if (sender !is Player) {
            sendError(sender, "Only players can upload their clipboard.")
            return
        }
        if (!sender.hasPermission("openschematic.upload")) {
            sendError(sender, "You don't have permission to upload schematics.")
            return
        }
        if (!BukkitWorldEdit.isAvailable()) {
            sendError(sender, "WorldEdit is not installed on this server.")
            return
        }
        if (args.size < 2) {
            sendError(sender, "Usage: /osc upload <name> <kind> [public|unlisted|private]")
            return
        }

        val name = args[0].replace('_', ' ')
        val kind = args[1].lowercase()
        val visibility = args.getOrNull(2)?.lowercase()?.takeIf { it in setOf("public", "unlisted", "private") } ?: "public"

        val bytes = BukkitWorldEdit.exportClipboard(sender, plugin.logger)
        if (bytes == null || bytes.isEmpty()) {
            sendError(sender, "Your WorldEdit clipboard is empty. Run //copy first.")
            return
        }

        val uploadReq = UploadRequest(
            fileName = "${SchematicRef.sanitizeFileName(name)}.schem",
            bytes = bytes,
            name = name,
            kind = kind,
            visibility = visibility,
        )
        val playerId = sender.uniqueId

        if (plugin.playerTokens.has(playerId)) {
            executeUpload(playerId, sender.name, uploadReq, tokenOverride = null, allowRetryWithTrust = true)
            return
        }

        if (plugin.serverCredential.isNotBlank()) {
            requestTrustAndRun(
                playerId = playerId,
                playerName = sender.name,
                abilities = listOf("read", "write"),
                uploadAction = TrustActionUpload(
                    name = name,
                    sizeBytes = bytes.size.toLong(),
                    sha256 = OpenSchematicClient.sha256Hex(bytes),
                ),
            ) { grantedToken ->
                executeUpload(playerId, sender.name, uploadReq, tokenOverride = grantedToken, allowRetryWithTrust = false)
            }
            return
        }

        sendWarn(sender, "Sign in first with /osc login (or upload from the OpenSchematic mod).")
    }

    private fun executeUpload(
        playerId: UUID,
        playerName: String,
        uploadReq: UploadRequest,
        tokenOverride: String?,
        allowRetryWithTrust: Boolean,
    ) {
        runSync {
            Bukkit.getPlayer(playerId)?.let {
                sendNote(it, "Uploading \"${uploadReq.name}\" (${uploadReq.kind}, ${uploadReq.visibility})…")
            }
        }
        plugin.ioScope.launch {
            val client = plugin.clientFor(playerId, tokenOverride = tokenOverride)
            val result = client.uploadSchematic(uploadReq)
            when (result) {
                is ApiResult.Failure -> {
                    if (result.error is ApiError.Unauthorized && tokenOverride == null) {
                        plugin.playerTokens.remove(playerId)
                        if (allowRetryWithTrust && plugin.serverCredential.isNotBlank()) {
                            runSync {
                                Bukkit.getPlayer(playerId)?.let {
                                    sendWarn(it, "Your server approval expired. Requesting fresh approval…")
                                }
                            }
                            requestTrustAndRun(
                                playerId = playerId,
                                playerName = playerName,
                                abilities = listOf("read", "write"),
                                uploadAction = TrustActionUpload(
                                    name = uploadReq.name,
                                    sizeBytes = uploadReq.bytes.size.toLong(),
                                    sha256 = OpenSchematicClient.sha256Hex(uploadReq.bytes),
                                ),
                            ) { grantedToken ->
                                executeUpload(playerId, playerName, uploadReq, tokenOverride = grantedToken, allowRetryWithTrust = false)
                            }
                            return@launch
                        }
                    }
                    runSync {
                        Bukkit.getPlayer(playerId)?.let { sendError(it, "Upload failed: ${result.error.message}") }
                    }
                }
                is ApiResult.Success -> runSync {
                    val player = Bukkit.getPlayer(playerId) ?: return@runSync
                    val s = result.value
                    val url = client.schematicWebUrl(s.id)
                    val msg = brandPrefix()
                        .append("Uploaded \"${s.name}\". ").color(cPositive)
                        .append("[Open]").color(cInk)
                        .event(ClickEvent(ClickEvent.Action.OPEN_URL, url))
                        .event(HoverEvent(HoverEvent.Action.SHOW_TEXT, Text(url)))
                        .append(" ")
                        .append("[Copy Link]").color(cMuted)
                        .event(ClickEvent(ClickEvent.Action.COPY_TO_CLIPBOARD, url))
                        .event(HoverEvent(HoverEvent.Action.SHOW_TEXT, Text("Copy link")))
                        .create()
                    player.spigot().sendMessage(*msg)
                }
            }
        }
    }

    private fun requestTrustAndRun(
        playerId: UUID,
        playerName: String,
        abilities: List<String>,
        uploadAction: TrustActionUpload,
        onApproved: (token: String) -> Unit,
    ) {
        activeLogins.remove(playerId)?.cancel()
        val serverCred = plugin.serverCredential
        runSync {
            Bukkit.getPlayer(playerId)?.let {
                sendNote(it, "Waiting for your approval to upload \"${uploadAction.name}\"…")
            }
        }
        val job = plugin.ioScope.launch {
            val client = plugin.clientFor(null)
            when (val start = client.createTrustRequest(serverCred, playerId.toString(), playerName, abilities, uploadAction)) {
                is ApiResult.Failure -> runSync {
                    Bukkit.getPlayer(playerId)?.let { sendError(it, "Couldn't request approval: ${start.error.message}") }
                }
                is ApiResult.Success -> {
                    val req = start.value
                    runSync {
                        val p = Bukkit.getPlayer(playerId) ?: return@runSync
                        sendHeader(p, "Approve upload on ${displayHost(plugin.baseUrl)}")
                        val msg = ComponentBuilder("  \"${uploadAction.name}\"  ").color(cMuted)
                            .append("[Approve in Browser]").color(cAccent).bold(true)
                            .event(ClickEvent(ClickEvent.Action.OPEN_URL, req.verificationUri))
                            .event(HoverEvent(HoverEvent.Action.SHOW_TEXT, Text(req.verificationUri)))
                            .append(" ").bold(false)
                            .append("[Copy Link]").color(cMuted)
                            .event(ClickEvent(ClickEvent.Action.COPY_TO_CLIPBOARD, req.verificationUri))
                            .create()
                        p.spigot().sendMessage(*msg)
                    }
                    var intervalSec = req.interval.coerceAtLeast(2)
                    val deadlineMs = System.currentTimeMillis() + req.expiresIn * 1000L
                    while (System.currentTimeMillis() < deadlineMs) {
                        delay(intervalSec * 1000L)
                        when (val poll = client.pollTrustRequest(serverCred, req.pollToken)) {
                            is ApiResult.Failure -> {
                                runSync {
                                    Bukkit.getPlayer(playerId)?.let { sendError(it, "Approval failed: ${poll.error.message}") }
                                }
                                return@launch
                            }
                            is ApiResult.Success -> when (val state = poll.value) {
                                TrustPollResult.Pending -> continue
                                is TrustPollResult.SlowDown -> intervalSec = state.intervalSeconds
                                TrustPollResult.Expired -> {
                                    runSync {
                                        Bukkit.getPlayer(playerId)?.let { sendWarn(it, "Approval expired. Run /osc upload again to retry.") }
                                    }
                                    return@launch
                                }
                                TrustPollResult.Denied -> {
                                    runSync {
                                        Bukkit.getPlayer(playerId)?.let { sendError(it, "Upload declined. Nothing was sent.") }
                                    }
                                    return@launch
                                }
                                is TrustPollResult.Approved -> {
                                    if (!state.isSingleUse) {
                                        plugin.playerTokens.set(playerId, state.accessToken)
                                    }
                                    onApproved(state.accessToken)
                                    return@launch
                                }
                            }
                        }
                    }
                    runSync {
                        Bukkit.getPlayer(playerId)?.let { sendWarn(it, "Approval timed out.") }
                    }
                }
            }
        }
        job.invokeOnCompletion { activeLogins.remove(playerId, job) }
        activeLogins[playerId] = job
    }

    private fun handleUpdate(sender: CommandSender, args: List<String>) {
        if (!sender.hasPermission("openschematic.admin")) {
            sendError(sender, "You need openschematic.admin to manage updates.")
            return
        }
        val stage = args.firstOrNull().equals("stage", ignoreCase = true)
        sendNote(sender, if (stage) "Checking releases and staging update…" else "Checking for updates…")
        plugin.checkForUpdates(stageIfAvailable = stage) { msg ->
            runSync { sendNote(sender, msg) }
        }
    }

    private fun handleReload(sender: CommandSender) {
        if (!sender.hasPermission("openschematic.admin")) {
            sendError(sender, "You need openschematic.admin to reload settings.")
            return
        }
        plugin.reloadPluginConfig()
        sendSuccess(sender, "Reloaded settings (${displayHost(plugin.baseUrl)}).")
    }

    // ---- Shared OpenSchematic Artisan chat styling with clean console fallback

    private fun brandPrefix(): ComponentBuilder = ComponentBuilder("● ").color(cAccent)
        .append("OpenSchematic ").color(cInk).bold(true)
        .append("").bold(false)

    private fun sendHeader(sender: CommandSender, subtitle: String) {
        if (sender is Player) {
            val parts: Array<BaseComponent> = brandPrefix()
                .append(" $subtitle").color(cMuted)
                .create()
            sender.spigot().sendMessage(*parts)
        } else {
            sender.sendMessage("OpenSchematic - $subtitle")
        }
    }

    private fun sendKv(sender: CommandSender, label: String, value: String, valueColor: ChatColor) {
        if (sender is Player) {
            val padded = label.padEnd(11, ' ')
            val parts = ComponentBuilder("  $padded").color(cMuted)
                .append(value).color(valueColor)
                .create()
            sender.spigot().sendMessage(*parts)
        } else {
            sender.sendMessage("  $label: $value")
        }
    }

    private fun sendNote(sender: CommandSender, message: String) {
        if (sender is Player) {
            val parts = brandPrefix().append(message).color(cMuted).create()
            sender.spigot().sendMessage(*parts)
        } else {
            sender.sendMessage("OpenSchematic: $message")
        }
    }

    private fun sendSuccess(sender: CommandSender, message: String) {
        if (sender is Player) {
            val parts = brandPrefix().append(message).color(cPositive).create()
            sender.spigot().sendMessage(*parts)
        } else {
            sender.sendMessage("OpenSchematic: $message")
        }
    }

    private fun sendWarn(sender: CommandSender, message: String) {
        if (sender is Player) {
            val parts = brandPrefix().append(message).color(cWarn).create()
            sender.spigot().sendMessage(*parts)
        } else {
            sender.sendMessage("OpenSchematic: $message")
        }
    }

    private fun sendError(sender: CommandSender, message: String) {
        if (sender is Player) {
            val parts = brandPrefix().append(message).color(cNegative).create()
            sender.spigot().sendMessage(*parts)
        } else {
            sender.sendMessage("OpenSchematic [error]: $message")
        }
    }

    private fun displayHost(url: String): String =
        runCatching { URI.create(url).host?.takeIf { it.isNotBlank() } }.getOrNull() ?: url

    private fun truncateChatTitle(raw: String, maxChars: Int): String =
        if (raw.length <= maxChars) raw else raw.take(maxChars - 1).trimEnd() + "…"

    private fun runSync(block: () -> Unit) {
        if (Bukkit.isPrimaryThread()) block() else Bukkit.getScheduler().runTask(plugin, Runnable(block))
    }

    fun shutdown() {
        activeLogins.values.forEach { it.cancel() }
        activeLogins.clear()
    }
}
