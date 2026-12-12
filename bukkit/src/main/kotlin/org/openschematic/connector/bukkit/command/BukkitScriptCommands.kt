package org.openschematic.connector.bukkit.command

import com.google.gson.JsonObject
import com.google.gson.JsonPrimitive
import kotlinx.coroutines.launch
import org.bukkit.Bukkit
import org.bukkit.command.CommandSender
import org.bukkit.entity.Player
import org.openschematic.connector.bukkit.OpenSchematicPlugin
import org.openschematic.connector.bukkit.worldedit.BukkitWorldEdit
import org.openschematic.connector.core.api.ApiResult
import org.openschematic.connector.core.api.FlowFetchResult
import org.openschematic.connector.core.flow.BundledFlowRunner
import org.openschematic.connector.core.flow.FlowFailureKind
import org.openschematic.connector.core.flow.FlowRunResult
import org.openschematic.connector.core.flow.FlowSchematicFormat
import org.openschematic.connector.core.flow.FlowTrustStore
import org.openschematic.connector.core.flow.ScriptExecutionMode
import java.util.Locale

/**
 * `/osc script <list|info|run|cancel|allow|revoke|reload>` implementation for Paper/Spigot.
 * Outputs load strictly into the player's WorldEdit clipboard — never writes world blocks directly.
 */
internal class BukkitScriptCommands(
    private val plugin: OpenSchematicPlugin,
    private val sendInfo: (CommandSender, String) -> Unit,
    private val sendSuccess: (CommandSender, String) -> Unit,
    private val sendError: (CommandSender, String) -> Unit,
) {
    fun handle(sender: CommandSender, label: String, args: List<String>) {
        val action = args.firstOrNull()?.lowercase() ?: "list"
        when (action) {
            "list" -> handleList(sender)
            "info" -> handleInfo(sender, args.getOrNull(1))
            "run" -> handleRun(sender, args.drop(1))
            "cancel" -> handleCancel(sender)
            "allow" -> handleAllow(sender, args.drop(1))
            "revoke" -> handleRevoke(sender, args.getOrNull(1))
            "reload" -> handleReload(sender)
            else -> sendInfo(sender, "Usage: /$label script <list|info|run|cancel|allow|revoke|reload>")
        }
    }

    fun tabComplete(sender: CommandSender, args: List<String>): List<String> {
        if (args.size == 1) {
            val base = mutableListOf("list", "info", "run", "cancel")
            if (sender.hasPermission("openschematic.script.admin")) {
                base += listOf("allow", "revoke", "reload")
            }
            return base.filter { it.startsWith(args[0], ignoreCase = true) }
        }
        if (args.size == 2 && args[0].lowercase() in setOf("info", "run")) {
            val localNames = plugin.scripts.workspace.listScripts().map { it.relativePath }
            val allowedIds = plugin.scripts.allowlist.list().map { it.flowId }
            return (localNames + allowedIds).distinct().filter { it.startsWith(args[1], ignoreCase = true) }
        }
        if (args.size == 2 && args[0].equals("revoke", ignoreCase = true) && sender.hasPermission("openschematic.script.admin")) {
            return plugin.scripts.allowlist.list().map { it.flowId }.filter { it.startsWith(args[1], ignoreCase = true) }
        }
        return emptyList()
    }

    private fun handleList(sender: CommandSender) {
        val local = plugin.scripts.workspace.listScripts()
        val allowed = plugin.scripts.allowlist.list()
        val avail = plugin.scripts.availability()
        if (avail is BundledFlowRunner.Availability.Unavailable && plugin.scripts.settings.executionMode == ScriptExecutionMode.LOCAL) {
            sendError(sender, avail.playerMessage)
            return
        }
        if (local.isEmpty() && allowed.isEmpty()) {
            sendInfo(
                sender,
                "No scripts are installed on this server yet (mode: ${plugin.scripts.settings.allowlistMode.name.lowercase()}). " +
                    "Admins can place .flow.json/.flow.ts files in scripts/ or run /osc script allow <id>.",
            )
            return
        }
        sendInfo(sender, "Server scripts (local: ${local.size}, allowlisted: ${allowed.size}):")
        for (entry in local) {
            sendInfo(sender, "  [local] ${entry.relativePath} — ${entry.displayName}")
        }
        for (entry in allowed) {
            val pin = entry.sha256?.let { " (sha ${it.take(8)})" } ?: ""
            sendInfo(sender, "  [site]  ${entry.flowId}$pin")
        }
    }

    private fun handleInfo(sender: CommandSender, target: String?) {
        if (target.isNullOrBlank()) {
            sendError(sender, "Specify a script name or ID: /osc script info <name|id>")
            return
        }
        val local = findLocal(target)
        if (local != null) {
            plugin.ioScope.launch {
                val doc = runCatching { plugin.scripts.loadLocalScriptAsFormat3(local) }.getOrNull()
                if (doc == null) {
                    runSync { sendError(sender, "Could not read local script ${local.relativePath}.") }
                    return@launch
                }
                val info = plugin.scripts.inspectLocal(doc)
                runSync {
                    sendInfo(sender, "${local.displayName} (local: ${local.relativePath}, ${info.nodeCount} nodes)")
                    if (info.inputs.isEmpty()) {
                        sendInfo(sender, "  Inputs: none")
                    } else {
                        for (f in info.inputs) {
                            val def = f.defaultValue?.toString()?.let { " = $it" } ?: ""
                            sendInfo(sender, "  ${f.name} (${f.kind}$def)")
                        }
                    }
                }
            }
            return
        }
        val playerId = (sender as? Player)?.uniqueId
        plugin.ioScope.launch {
            val res = plugin.clientFor(playerId).getFlow(target)
            when (res) {
                is ApiResult.Failure -> runSync { sendError(sender, res.error.message) }
                is ApiResult.Success -> {
                    val flow = (res.value as? FlowFetchResult.Loaded)?.flow ?: return@launch
                    val info = plugin.scripts.inspectLocal(flow.documentJson)
                    val allowed = plugin.scripts.allowlist.isAllowed(flow.id, flow.documentSha256)
                    runSync {
                        sendInfo(sender, "${flow.name} (#${flow.id} rev ${flow.revision} by ${flow.authorName}, allowlisted=$allowed)")
                        for (f in info.inputs) {
                            val def = f.defaultValue?.toString()?.let { " = $it" } ?: ""
                            sendInfo(sender, "  ${f.name} (${f.kind}$def)")
                        }
                    }
                }
            }
        }
    }

    private fun handleRun(sender: CommandSender, args: List<String>) {
        if (sender !is Player) {
            sendError(sender, "Only players can run scripts into a WorldEdit clipboard.")
            return
        }
        val target = args.firstOrNull()
        if (target.isNullOrBlank()) {
            sendError(sender, "Usage: /osc script run <name|id> [key=value ...]")
            return
        }
        if (!BukkitWorldEdit.isAvailable()) {
            sendError(sender, "WorldEdit is required on this server to receive script output (scripts never edit world blocks directly).")
            return
        }

        val inputs = parseKeyValueInputs(args.drop(1))
        val canCurated = sender.hasPermission("openschematic.script.run")
        val canSite = sender.hasPermission("openschematic.script.run.site")
        val canCustom = sender.hasPermission("openschematic.script.run.custom")

        val local = findLocal(target)
        if (local != null) {
            val refusal = plugin.scripts.checkPermissionAndPolicy(
                isServerLocal = true,
                remoteFlowId = null,
                remoteVisibility = null,
                documentSha256 = "",
                canRunCurated = canCurated,
                canRunSite = canSite,
                canRunCustom = canCustom,
            )
            if (refusal != null) {
                sendError(sender, refusal)
                return
            }
            sendInfo(sender, "Running local script \"${local.displayName}\"…")
            plugin.ioScope.launch {
                val doc = runCatching { plugin.scripts.loadLocalScriptAsFormat3(local) }.getOrNull()
                if (doc == null) {
                    runSync { sendError(sender, "Could not load ${local.relativePath}.") }
                    return@launch
                }
                executeAndLoadClipboard(sender, local.displayName, doc, inputs)
            }
            return
        }

        // Fetch from openschematic.org and enforce allowlist/permission policy before running
        sendInfo(sender, "Fetching script #$target…")
        plugin.ioScope.launch {
            val res = plugin.clientFor(sender.uniqueId).getFlow(target)
            when (res) {
                is ApiResult.Failure -> runSync { sendError(sender, res.error.message) }
                is ApiResult.Success -> {
                    val flow = (res.value as? FlowFetchResult.Loaded)?.flow ?: return@launch
                    val sha = flow.documentSha256.ifBlank { FlowTrustStore.sha256Hex(flow.documentJson) }
                    val refusal = plugin.scripts.checkPermissionAndPolicy(
                        isServerLocal = false,
                        remoteFlowId = flow.id,
                        remoteVisibility = flow.visibility,
                        documentSha256 = sha,
                        canRunCurated = canCurated,
                        canRunSite = canSite,
                        canRunCustom = canCustom,
                    )
                    if (refusal != null) {
                        runSync { sendError(sender, refusal) }
                        return@launch
                    }
                    executeAndLoadClipboard(sender, flow.name, flow.documentJson, inputs)
                }
            }
        }
    }

    private fun executeAndLoadClipboard(
        player: Player,
        name: String,
        documentJson: String,
        inputs: JsonObject,
    ) {
        val dataVersion = runCatching {
            @Suppress("DEPRECATION")
            org.bukkit.Bukkit.getUnsafe().dataVersion
        }.getOrNull()
        plugin.scripts.submitLocalRun(player.uniqueId, documentJson, inputs, FlowSchematicFormat.SCHEM, dataVersion = dataVersion)
            .whenComplete { result, err ->
                if (err != null) {
                    runSync { sendError(player, "Script failed: ${err.message}") }
                    return@whenComplete
                }
                when (result) {
                    is FlowRunResult.Failure -> runSync {
                        if (result.kind == FlowFailureKind.CANCELLED) {
                            sendInfo(player, "Previous script run was cancelled.")
                        } else {
                            sendError(player, result.message)
                        }
                    }
                    is FlowRunResult.Success -> {
                        val schemBytes = result.firstSchematic()?.data
                        if (schemBytes == null) {
                            runSync { sendInfo(player, "Script \"$name\" finished with no schematic output.") }
                            return@whenComplete
                        }
                        val ms = result.stats?.totalMs?.let { String.format(Locale.ROOT, "%.0f ms", it) } ?: ""
                        runSync {
                            val ok = BukkitWorldEdit.loadIntoClipboard(player, schemBytes, plugin.logger)
                            if (ok) {
                                sendSuccess(player, "Loaded \"$name\" into your WorldEdit clipboard ($ms). Use //paste when ready.")
                            } else {
                                sendError(player, "Script succeeded, but WorldEdit could not load the schematic into your clipboard.")
                            }
                        }
                    }
                }
            }
    }

    private fun handleCancel(sender: CommandSender) {
        if (sender !is Player) {
            sendError(sender, "Only players have active script runs.")
            return
        }
        val cancelled = plugin.scripts.cancelForPlayer(sender.uniqueId)
        sendInfo(sender, if (cancelled) "Cancelled your active script run." else "You have no active script run.")
    }

    private fun handleAllow(sender: CommandSender, args: List<String>) {
        if (!sender.hasPermission("openschematic.script.admin")) {
            sendError(sender, "You don't have permission to manage the script allowlist.")
            return
        }
        val id = args.firstOrNull()?.trim()
        if (id.isNullOrEmpty()) {
            sendError(sender, "Usage: /osc script allow <flowId> [sha256]")
            return
        }
        val sha = args.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() }
        plugin.scripts.allowlist.allow(id, sha256 = sha, addedBy = sender.name)
        val pinMsg = sha?.let { " pinned to ${it.take(8)}" } ?: ""
        sendSuccess(sender, "Allowlisted script '$id'$pinMsg.")
    }

    private fun handleRevoke(sender: CommandSender, id: String?) {
        if (!sender.hasPermission("openschematic.script.admin")) {
            sendError(sender, "You don't have permission to manage the script allowlist.")
            return
        }
        if (id.isNullOrBlank()) {
            sendError(sender, "Usage: /osc script revoke <flowId>")
            return
        }
        val removed = plugin.scripts.allowlist.revoke(id)
        if (removed) sendSuccess(sender, "Removed '$id' from the script allowlist.")
        else sendInfo(sender, "'$id' was not on the script allowlist.")
    }

    private fun handleReload(sender: CommandSender) {
        if (!sender.hasPermission("openschematic.script.admin")) {
            sendError(sender, "You don't have permission to reload scripts.")
            return
        }
        val count = plugin.scripts.workspace.listScripts().size
        val allowed = plugin.scripts.allowlist.list().size
        sendSuccess(sender, "Reloaded server scripts (local: $count, allowlisted: $allowed).")
    }

    private fun findLocal(query: String) = plugin.scripts.workspace.listScripts().firstOrNull { entry ->
        entry.relativePath.equals(query, ignoreCase = true) ||
            entry.displayName.equals(query, ignoreCase = true) ||
            entry.relativePath.removeSuffix(".flow.json").removeSuffix(".flow.ts").equals(query, ignoreCase = true)
    }

    private fun parseKeyValueInputs(tokens: List<String>): JsonObject = JsonObject().apply {
        for (tok in tokens) {
            val eq = tok.indexOf('=')
            if (eq <= 0) continue
            val k = tok.substring(0, eq).trim()
            val v = tok.substring(eq + 1).trim()
            if (k.isEmpty()) continue
            when {
                v.equals("true", ignoreCase = true) -> add(k, JsonPrimitive(true))
                v.equals("false", ignoreCase = true) -> add(k, JsonPrimitive(false))
                v.toLongOrNull() != null -> add(k, JsonPrimitive(v.toLong()))
                v.toDoubleOrNull() != null -> add(k, JsonPrimitive(v.toDouble()))
                else -> add(k, JsonPrimitive(v))
            }
        }
    }

    private fun runSync(block: () -> Unit) {
        if (Bukkit.isPrimaryThread()) block() else Bukkit.getScheduler().runTask(plugin, Runnable(block))
    }
}
