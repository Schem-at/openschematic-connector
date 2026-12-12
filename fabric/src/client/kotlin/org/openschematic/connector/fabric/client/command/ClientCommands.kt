package org.openschematic.connector.fabric.client.command

import com.mojang.brigadier.CommandDispatcher
import com.mojang.brigadier.arguments.IntegerArgumentType
import com.mojang.brigadier.arguments.StringArgumentType
import com.mojang.brigadier.context.CommandContext
//? if >=26.1 {
/*import net.fabricmc.fabric.api.client.command.v2.ClientCommands as ClientCommandManager
*///?} else {
import net.fabricmc.fabric.api.client.command.v2.ClientCommandManager
//?}
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource
import net.minecraft.network.chat.ClickEvent
import net.minecraft.network.chat.Component
import net.minecraft.network.chat.HoverEvent
import net.minecraft.network.chat.Style
import org.openschematic.connector.core.routing.SchematicRef
import org.openschematic.connector.core.ui.OpenSchematicPalette
import org.openschematic.connector.fabric.client.OpenSchematicClientMod
import org.openschematic.connector.fabric.client.compat.ClientCompat
import org.openschematic.connector.fabric.client.preview.ParsedSchematic
import org.openschematic.connector.fabric.client.preview.PreviewCamera
import org.openschematic.connector.fabric.client.ui.OpenSchematicPanels

/**
 * Client-side `/oscc` command tree so players can open panels, sign in,
 * or load schematics directly from chat without colliding with server `/osc`.
 */
object ClientCommands {

    fun register(dispatcher: CommandDispatcher<FabricClientCommandSource>) {
        dispatcher.register(
            ClientCommandManager.literal("oscc")
                .executes { ctx -> openPanel(ctx) { OpenSchematicPanels.openBrowse() } }
                .then(ClientCommandManager.literal("open").executes { ctx -> openPanel(ctx) { OpenSchematicPanels.openWorkspace() } })
                .then(ClientCommandManager.literal("browse").executes { ctx -> openPanel(ctx) { OpenSchematicPanels.openBrowse() } })
                .then(ClientCommandManager.literal("scripts").executes { ctx -> openPanel(ctx) { OpenSchematicPanels.openScripts() } })
                .then(ClientCommandManager.literal("hide").executes { _ -> OpenSchematicPanels.toggleHideDocks(); 1 })
                .then(
                    ClientCommandManager.literal("layout")
                        .then(ClientCommandManager.literal("reset").executes { _ -> OpenSchematicPanels.resetFlowLayout(); 1 }),
                )
                .then(
                    ClientCommandManager.literal("script")
                        .executes { ctx -> openPanel(ctx) { OpenSchematicPanels.openScripts() } }
                        .then(
                            ClientCommandManager.literal("new")
                                .executes { _ ->
                                    val svc = OpenSchematicClientMod.services
                                    val created = svc.scriptWorkspace.createStarterScript("my-script", asTypeScript = true, runner = svc.flowExecutor.processOrNull())
                                    ClientCompat.chatInfo("Created starter script scripts/${created.relativePath}")
                                    OpenSchematicPanels.openScripts()
                                    1
                                }
                                .then(
                                    ClientCommandManager.argument("name", StringArgumentType.word())
                                        .executes { ctx ->
                                            val name = StringArgumentType.getString(ctx, "name")
                                            val svc = OpenSchematicClientMod.services
                                            val created = svc.scriptWorkspace.createStarterScript(name, asTypeScript = true, runner = svc.flowExecutor.processOrNull())
                                            ClientCompat.chatInfo("Created starter script scripts/${created.relativePath}")
                                            OpenSchematicPanels.openScripts()
                                            1
                                        },
                                ),
                        )
                        .then(
                            ClientCommandManager.literal("flow")
                                .executes { _ ->
                                    val svc = OpenSchematicClientMod.services
                                    val created = svc.scriptWorkspace.createStarterFlow("watchtower-flow")
                                    ClientCompat.chatInfo("Created starter flow scripts/${created.relativePath}")
                                    OpenSchematicPanels.scriptsState.refreshLocal(svc)
                                    OpenSchematicPanels.scriptsState.selectLocal(created, svc, autoRun = true)
                                    if (!OpenSchematicPanels.openFlowGraph()) {
                                        OpenSchematicPanels.openScripts()
                                    }
                                    1
                                },
                        )
                        .then(
                            ClientCommandManager.literal("folder").executes { _ ->
                                val svc = OpenSchematicClientMod.services
                                svc.scriptWorkspace.ensureInitialized(svc.flowExecutor.processOrNull())
                                if (!svc.openPathInOs(svc.scriptWorkspace.rootDir)) {
                                    ClientCompat.copyToClipboard(svc.scriptWorkspace.rootDir.toString())
                                    ClientCompat.chatInfo("Scripts folder copied: ${svc.scriptWorkspace.rootDir}")
                                } else {
                                    ClientCompat.chatInfo("Opened ${svc.scriptWorkspace.rootDir}")
                                }
                                1
                            },
                        )
                        .then(
                            ClientCommandManager.literal("select")
                                .then(
                                    ClientCommandManager.argument("name", StringArgumentType.greedyString())
                                        .executes { ctx ->
                                            val q = StringArgumentType.getString(ctx, "name")
                                            if (!OpenSchematicPanels.selectLocalScript(q)) {
                                                ClientCompat.chatError("No local script matching \"$q\".")
                                            }
                                            1
                                        },
                                ),
                        )
                        .then(
                            ClientCommandManager.literal("edit").executes { _ ->
                                if (!OpenSchematicPanels.openScriptEditor()) {
                                    ClientCompat.chatInfo("In-game script editor is not available on this platform; use Open in Editor.")
                                }
                                1
                            },
                        )
                        .then(
                            ClientCommandManager.literal("graph").executes { _ ->
                                if (!OpenSchematicPanels.openFlowGraph()) {
                                    ClientCompat.chatInfo("In-game flow graph is not available on this platform.")
                                }
                                1
                            },
                        )
                        .then(
                            ClientCommandManager.literal("inputs").executes { _ ->
                                if (!OpenSchematicPanels.openFlowInputs()) {
                                    ClientCompat.chatInfo("In-game inputs view is not available on this platform.")
                                }
                                1
                            },
                        )
                        .then(
                            ClientCommandManager.literal("problems").executes { _ ->
                                if (!OpenSchematicPanels.openFlowProblems()) {
                                    ClientCompat.chatInfo("In-game problems view is not available on this platform.")
                                }
                                1
                            },
                        )
                        .then(
                            ClientCommandManager.literal("reference").executes { _ ->
                                if (!OpenSchematicPanels.openFlowReference()) {
                                    ClientCompat.chatInfo("In-game reference view is not available on this platform.")
                                }
                                1
                            },
                        )
                        .then(
                            ClientCommandManager.literal("run").executes { _ ->
                                val started = OpenSchematicPanels.runActiveScript()
                                if (!started) {
                                    ClientCompat.chatInfo("Open Scripts and select a trusted script to run.")
                                }
                                1
                            },
                        )
                        .then(
                            ClientCommandManager.literal("cancel").executes { _ ->
                                val cancelled = OpenSchematicClientMod.services.flowExecutor.cancelActive()
                                ClientCompat.chatInfo(if (cancelled) "Cancelled active script run." else "No active script run.")
                                1
                            },
                        ),
                )
                .then(
                    ClientCommandManager.literal("search")
                        .executes { ctx -> openPanel(ctx) { OpenSchematicPanels.searchAndOpen("") } }
                        .then(
                            ClientCommandManager.argument("query", StringArgumentType.greedyString())
                                .executes { ctx ->
                                    val q = StringArgumentType.getString(ctx, "query")
                                    openPanel(ctx) { OpenSchematicPanels.searchAndOpen(q) }
                                },
                        ),
                )
                .then(ClientCommandManager.literal("upload").executes { ctx -> openPanel(ctx) { OpenSchematicPanels.openUpload() } })
                .then(ClientCommandManager.literal("account").executes { ctx -> openPanel(ctx) { OpenSchematicPanels.openAccount() } })
                .then(
                    ClientCommandManager.literal("inspect")
                        .then(
                            ClientCommandManager.argument("id", StringArgumentType.word())
                                .executes { ctx ->
                                    val id = StringArgumentType.getString(ctx, "id")
                                    openPanel(ctx) { OpenSchematicPanels.openDetail(id) }
                                },
                        ),
                )
                .then(
                    ClientCommandManager.literal("theme")
                        .then(
                            ClientCommandManager.argument("mode", StringArgumentType.word())
                                .executes { ctx ->
                                    val raw = StringArgumentType.getString(ctx, "mode")
                                    val mode = org.openschematic.connector.core.auth.ClientConfig.normalizeTheme(raw)
                                    OpenSchematicClientMod.services.updateConfig { it.copy(themePreset = mode) }
                                    OpenSchematicPanels.applyThemePreset(mode)
                                    1
                                },
                        ),
                )
                .then(
                    ClientCommandManager.literal("perf").executes { _ ->
                        val uiPerf = OpenSchematicPanels.perf.summary()
                        val tex = OpenSchematicClientMod.services.previews.perfSnapshot()
                        val fp = OpenSchematicClientMod.services.flowPreview.perfSummary()
                        ClientCompat.chatInfo(
                            "UI $uiPerf · Previews uploads=${tex.totalUploads} last=${tex.lastUploadUs}us max=${tex.maxUploadUs}us decode=${tex.lastDecodeMs}ms resident=${tex.residentCount} · $fp",
                        )
                        1
                    },
                )
                .then(
                    ClientCommandManager.literal("preview")
                        .then(
                            ClientCommandManager.literal("preset")
                                .then(
                                    ClientCommandManager.argument("name", StringArgumentType.word())
                                        .executes { ctx ->
                                            val fp = OpenSchematicClientMod.services.flowPreview
                                            when (StringArgumentType.getString(ctx, "name").lowercase()) {
                                                "iso" -> fp.applyPreset(PreviewCamera.ISO)
                                                "front" -> fp.applyPreset(PreviewCamera.FRONT)
                                                "top" -> fp.applyPreset(PreviewCamera.TOP)
                                                else -> fp.applyPreset(PreviewCamera.DEFAULT)
                                            }
                                            1
                                        },
                                ),
                        )
                        .then(
                            ClientCommandManager.literal("yslice")
                                .then(
                                    ClientCommandManager.argument("y", IntegerArgumentType.integer(-1, 512))
                                        .executes { ctx ->
                                            val y = IntegerArgumentType.getInteger(ctx, "y")
                                            OpenSchematicClientMod.services.flowPreview.setYSlice(if (y < 0) null else y)
                                            1
                                        },
                                ),
                        )
                        .then(
                            ClientCommandManager.literal("big").executes { _ ->
                                val parsed = buildBigPreviewStressSchematic()
                                OpenSchematicClientMod.services.flowPreview.loadParsedSchematic(
                                    buildKey = "stress:citadel-50k",
                                    parsed = parsed,
                                    dark = OpenSchematicPanels.isDarkTheme(),
                                )
                                ClientCompat.chatInfo("Queued ${parsed.width}x${parsed.height}x${parsed.length} (${parsed.nonAirCount} blocks, incl. unknown modded block) for offscreen preview.")
                                1
                            },
                        )
                        .then(
                            ClientCommandManager.literal("icons").executes { _ ->
                                val fp = OpenSchematicClientMod.services.flowPreview
                                listOf("minecraft:stone_bricks", "minecraft:oak_stairs", "minecraft:lantern", "somemod:unknown_ore")
                                    .forEach { fp.ensureIcon(it, isItem = false) }
                                listOf("minecraft:diamond", "minecraft:redstone", "minecraft:oak_sign")
                                    .forEach { fp.ensureIcon(it, isItem = true) }
                                ClientCompat.chatInfo("Requested 7 block/item icons (${fp.iconsRenderedCount()} cached).")
                                1
                            },
                        ),
                )
                .then(
                    ClientCommandManager.literal("login").executes { ctx ->
                        openPanel(ctx) {
                            OpenSchematicPanels.openAccount()
                            OpenSchematicClientMod.services.startDeviceLogin()
                        }
                    },
                )
                .then(
                    ClientCommandManager.literal("get")
                        .then(
                            ClientCommandManager.argument("args", StringArgumentType.greedyString())
                                .executes { ctx ->
                                    val raw = StringArgumentType.getString(ctx, "args")
                                    handleGet(raw)
                                },
                        ),
                )
                .then(
                    ClientCommandManager.literal("update").executes { _ ->
                        ClientCompat.chatInfo("Checking for updates…")
                        OpenSchematicClientMod.services.checkForUpdates(autoStageIfAllowed = false) {
                            val msg = OpenSchematicClientMod.services.updateNotice ?: "Up to date."
                            ClientCompat.chatInfo(msg)
                        }
                        1
                    },
                )
                .then(ClientCommandManager.literal("help").executes { ctx -> sendHelp(ctx.source) }),
        )
    }

    private fun buildBigPreviewStressSchematic(): ParsedSchematic {
        // 44 x 36 x 44 hollow crenellated citadel (~52,000 non-air blocks + an unknown modded block to prove fallback)
        val w = 44
        val h = 36
        val l = 44
        val palette = listOf(
            "minecraft:air",
            "minecraft:stone_bricks",
            "minecraft:polished_andesite",
            "minecraft:deepslate_tiles",
            "minecraft:oak_planks",
            "minecraft:lantern",
            "somemod:arcane_pillar",
        )
        val blocks = IntArray(w * h * l)
        var nonAir = 0
        fun set(x: Int, y: Int, z: Int, id: Int) {
            if (x !in 0 until w || y !in 0 until h || z !in 0 until l) return
            val idx = (y * l + z) * w + x
            if (blocks[idx] == 0 && id != 0) nonAir++
            blocks[idx] = id
        }
        for (y in 0..4) for (z in 0 until l) for (x in 0 until w) set(x, y, z, if (y == 4) 2 else 1)
        for (y in 5..24) {
            for (z in 2 until l - 2) {
                for (x in 2 until w - 2) {
                    val onWall = x <= 6 || x >= w - 7 || z <= 6 || z >= l - 7
                    if (onWall) set(x, y, z, if (y % 5 == 0) 2 else 1)
                }
            }
        }
        for (y in 5..30) {
            for (z in 13..30) {
                for (x in 13..30) {
                    val shell = x <= 15 || x >= 28 || z <= 15 || z >= 28 || y >= 29
                    if (shell) set(x, y, z, if (y >= 29) 3 else 4)
                }
            }
        }
        val corners = listOf(4 to 4, w - 5 to 4, 4 to l - 5, w - 5 to l - 5)
        for ((cx, cz) in corners) {
            for (y in 25..33) {
                for (dz in -2..2) for (dx in -2..2) set(cx + dx, y, cz + dz, 3)
            }
            set(cx, 34, cz, 6) // unknown modded block -> placeholder fallback
            set(cx, 35, cz, 5) // lantern
        }
        return ParsedSchematic(w, h, l, palette, blocks, nonAir)
    }

    private fun handleGet(raw: String): Int {
        val parsed = SchematicRef.parseGetArgs(raw).getOrElse { err ->
            ClientCompat.chatError(err.message ?: "Usage: /oscc get <id or link> [--lm|--we|--file]")
            return 0
        }
        ClientCompat.chatInfo("Downloading ${parsed.schematicId}…")
        OpenSchematicClientMod.services.downloadAndLoad(
            schematicId = parsed.schematicId,
            destinationOverride = parsed.destinationOverride,
            formatOverride = parsed.formatOverride,
        ) { ok, msg ->
            if (ok) ClientCompat.chatSuccess(msg) else ClientCompat.chatError(msg)
        }
        return 1
    }

    private fun openPanel(ctx: CommandContext<FabricClientCommandSource>, action: () -> Unit): Int {
        val mc = ctx.source.client
        mc.schedule {
            ClientCompat.closeScreen()
            action()
        }
        return 1
    }

    private fun sendHelp(source: FabricClientCommandSource): Int {
        source.sendFeedback(
            Component.literal("● ").withStyle(Style.EMPTY.withColor(OpenSchematicPalette.CHAT_ACCENT_RGB))
                .append(Component.literal("OpenSchematic ").withStyle(Style.EMPTY.withColor(OpenSchematicPalette.CHAT_INK_RGB).withBold(true)))
                .append(Component.literal(" Client commands · press J to open").withStyle(Style.EMPTY.withColor(OpenSchematicPalette.CHAT_MUTED_RGB))),
        )
        listOf(
            "/oscc" to "Open Schematics browser",
            "/oscc search [query]" to "Search schematics in browser",
            "/oscc open" to "Open Browser and Inspector",
            "/oscc upload" to "Upload a build",
            "/oscc get <id|url> [--lm|--we|--file]" to "Download and load a build",
            "/oscc login" to "Sign in on openschematic.org",
            "/oscc account" to "Account and preferences",
            "/oscc update" to "Check for updates",
        ).forEach { (cmd, desc) ->
            val suggest = cmd.substringBefore(" <")
            source.sendFeedback(
                Component.literal("  ")
                    .append(
                        Component.literal(cmd).withStyle { style ->
                            style.withColor(OpenSchematicPalette.CHAT_INK_RGB)
                                .withClickEvent(ClickEvent.SuggestCommand(if (' ' in cmd) "$suggest " else suggest))
                                .withHoverEvent(HoverEvent.ShowText(Component.literal("Click to type $cmd")))
                        },
                    )
                    .append(Component.literal("  $desc").withStyle(Style.EMPTY.withColor(OpenSchematicPalette.CHAT_MUTED_RGB))),
            )
        }
        return 1
    }
}
