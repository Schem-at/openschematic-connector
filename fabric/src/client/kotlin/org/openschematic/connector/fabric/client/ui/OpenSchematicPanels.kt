package org.openschematic.connector.fabric.client.ui

import dev.harrison.panellibgpui.api.Dock
import dev.harrison.panellibgpui.api.Icons
import dev.harrison.panellibgpui.api.Layout
import dev.harrison.panellibgpui.api.ModHandle
import dev.harrison.panellibgpui.api.PanelHandle
import dev.harrison.panellibgpui.api.PanelLibGpuiApi
import dev.harrison.panellibgpui.api.PanelLibGpuiEntrypoint
import dev.harrison.panellibgpui.api.Theme
import dev.harrison.panellibgpui.api.TreeItem
import dev.harrison.panellibgpui.api.Ui
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import net.minecraft.client.Minecraft
import org.openschematic.connector.core.api.ApiResult
import org.openschematic.connector.core.api.PaginationMeta
import org.openschematic.connector.core.api.Schematic
import org.openschematic.connector.core.api.SchematicQuery
import org.openschematic.connector.core.api.TagInfo
import org.openschematic.connector.core.api.UpdateSchematicRequest
import org.openschematic.connector.core.auth.ClientConfig
import org.openschematic.connector.core.routing.TargetDestination
import org.openschematic.connector.core.ui.OpenSchematicPalette
import org.openschematic.connector.core.update.UpdateCheckResult
import org.openschematic.connector.core.update.UpdateMode
import org.openschematic.connector.fabric.client.OpenSchematicClientMod
import org.openschematic.connector.fabric.client.compat.ClientCompat
import org.openschematic.connector.fabric.client.integration.ExportSource
import org.openschematic.connector.fabric.client.ipc.ClientIpc
import org.openschematic.connector.fabric.client.services.ConnectorClientServices
import java.net.URI
import java.text.NumberFormat
import java.util.Locale

/**
 * OpenSchematic Connector in-game interface built on `panel-lib-gpui` 0.3.0+.
 *
 * True sibling of openschematic.org:
 * - Uses Open Mono, flat 1px hairlines, subtle dot grids, dot-matrix charts, and tracked caps labels
 * - Ships OpenSchematic Dark and OpenSchematic Light themes with exact site kind colours
 * - Docks Browse on the left and Inspector / Upload / Account on the right (leaving the center world clear
 *   and preserving room for a future Scripts panel)
 * - Full keyboard flow: `/` search, `↑`/`↓` select, `Enter` load, `Esc` clear/close
 */
class OpenSchematicPanels : PanelLibGpuiEntrypoint {

    companion object {
        const val MOD_KEY = "openschematic"
        private const val BROWSE_ID = "$MOD_KEY:browse"
        private const val DETAIL_ID = "$MOD_KEY:detail"
        private const val SCRIPTS_ID = "$MOD_KEY:scripts"
        private const val SCRIPT_DETAIL_ID = "$MOD_KEY:script_detail"
        private const val SCRIPT_EDITOR_ID = "$MOD_KEY:script_editor"
        private const val FLOW_GRAPH_ID = "$MOD_KEY:flow_graph"
        private const val FLOW_INPUTS_ID = "$MOD_KEY:flow_inputs"
        private const val FLOW_PROBLEMS_ID = "$MOD_KEY:flow_problems"
        private const val FLOW_REFERENCE_ID = "$MOD_KEY:flow_reference"
        private const val UPLOAD_ID = "$MOD_KEY:upload"
        private const val ACCOUNT_ID = "$MOD_KEY:account"
        private const val CODE_VIEW_KIND = "flow.code"
        private const val GRAPH_VIEW_KIND = "flow.graph"

        // GLFW key codes for overlay keyboard navigation
        private const val KEY_SLASH = 47
        private const val KEY_1 = 49
        private const val KEY_2 = 50
        private const val KEY_3 = 51
        private const val KEY_4 = 52
        private const val KEY_H = 72
        private const val KEY_S = 83
        private const val KEY_ESCAPE = 256
        private const val KEY_ENTER = 257
        private const val KEY_DOWN = 264
        private const val KEY_UP = 265
        private const val KEY_KP_ENTER = 335

        val OPENSCHEMATIC_DARK: Theme = Theme.OPENSCHEMATIC_DARK.copy(opacity = 0.96f)
        val OPENSCHEMATIC_LIGHT: Theme = Theme.OPENSCHEMATIC.copy(opacity = 0.98f)

        private val THEME_CHOICES: List<Pair<String, Pair<String, Theme>>> = listOf(
            "dark" to ("OpenSchematic Dark" to OPENSCHEMATIC_DARK),
            "light" to ("OpenSchematic Light" to OPENSCHEMATIC_LIGHT),
        )

        @Volatile private var api: PanelLibGpuiApi? = null
        @Volatile private var modHandle: ModHandle? = null
        @Volatile private var browsePanel: PanelHandle? = null
        @Volatile private var detailPanel: PanelHandle? = null
        @Volatile private var scriptsPanel: PanelHandle? = null
        @Volatile private var scriptDetailPanel: PanelHandle? = null
        @Volatile private var scriptEditorPanel: PanelHandle? = null
        @Volatile private var flowGraphPanel: PanelHandle? = null
        @Volatile private var flowInputsPanel: PanelHandle? = null
        @Volatile private var flowProblemsPanel: PanelHandle? = null
        @Volatile private var flowReferencePanel: PanelHandle? = null
        @Volatile private var uploadPanel: PanelHandle? = null
        @Volatile private var accountPanel: PanelHandle? = null
        @Volatile private var suppressEditorCloseGuard = false

        /** Resolution classes ("compact" | "wide") whose default Flow dock layout was already applied. */
        private val initializedFlowLayoutClasses = LinkedHashSet<String>()
        /** Panels remembered when the player presses H to inspect the build full-screen. */
        private var hiddenDocksSnapshot: List<PanelHandle>? = null

        private val state = UiState()
        internal val scriptsState = ScriptsUiState()
        val perf = PanelPerfMetrics()

        fun currentApi(): PanelLibGpuiApi? = api

        fun isDarkTheme(): Boolean =
            ClientConfig.normalizeTheme(OpenSchematicClientMod.services.config.themePreset) != "light"

        fun hasCodeEditor(): Boolean =
            api?.nativeViewKinds()?.contains(CODE_VIEW_KIND) == true

        fun hasFlowEditor(): Boolean {
            val kinds = api?.nativeViewKinds().orEmpty()
            return CODE_VIEW_KIND in kinds && GRAPH_VIEW_KIND in kinds
        }

        private fun allOurPanels(): List<PanelHandle> = listOfNotNull(
            browsePanel,
            detailPanel,
            scriptsPanel,
            scriptDetailPanel,
            scriptEditorPanel,
            flowGraphPanel,
            flowInputsPanel,
            flowProblemsPanel,
            flowReferencePanel,
            uploadPanel,
            accountPanel,
        )

        private fun flowWorkspacePanels(): List<PanelHandle> = listOfNotNull(
            scriptsPanel,
            scriptDetailPanel,
            scriptEditorPanel,
            flowGraphPanel,
            flowInputsPanel,
            flowProblemsPanel,
            flowReferencePanel,
        )

        private fun isAnyFlowEditorOpen(): Boolean =
            scriptEditorPanel?.isOpen == true ||
                flowGraphPanel?.isOpen == true ||
                flowInputsPanel?.isOpen == true

        private fun closeFlowWorkspaceWithoutGuard() {
            suppressEditorCloseGuard = true
            try {
                flowWorkspacePanels().forEach { it.close() }
            } finally {
                suppressEditorCloseGuard = false
            }
        }

        private fun closeEditorWithoutGuard() {
            suppressEditorCloseGuard = true
            try {
                scriptEditorPanel?.close()
                flowGraphPanel?.close()
                flowInputsPanel?.close()
                flowProblemsPanel?.close()
                flowReferencePanel?.close()
            } finally {
                suppressEditorCloseGuard = false
            }
        }

        private fun resolutionClass(): String {
            val winW = runCatching { Minecraft.getInstance().window.screenWidth }.getOrDefault(1280)
            return if (winW >= 1600) "wide" else "compact"
        }

        private fun updateFlowPanelTitles() {
            val inputs = scriptsState.liveInputCount
            val problems = scriptsState.liveProblemCount
            flowInputsPanel?.title = if (inputs > 0) "Inputs ($inputs)" else "Inputs"
            flowProblemsPanel?.title = if (problems > 0) "Problems ($problems)" else "Problems"
            scriptDetailPanel?.title = if (hasFlowEditor()) "Preview" else "Script Runner"
        }

        private fun applyDefaultFlowLayout(preferCodeTab: Boolean, force: Boolean = false) {
            val a = api ?: return
            val resClass = resolutionClass()
            if (!force && resClass in initializedFlowLayoutClasses) {
                return
            }
            initializedFlowLayoutClasses += resClass
            updateFlowPanelTitles()
            val winW = runCatching { Minecraft.getInstance().window.screenWidth }.getOrDefault(1280).toFloat()

            if (!hasFlowEditor()) {
                val (leftW, rightW) = dockWidthsForViewport()
                a.applyLayout(
                    Layout(
                        left = listOf(listOf(SCRIPTS_ID)),
                        right = listOf(listOf(SCRIPT_DETAIL_ID)),
                        sizes = mapOf("left" to leftW, "right" to rightW),
                    ),
                )
                return
            }

            if (resClass == "wide") {
                val leftW = 290f
                // Keep the right dock <= 40% of the viewport width at 1080p so the world stays the primary preview.
                val rightW = (winW * 0.39f).coerceIn(560f, 750f)
                val bottomH = 250f
                val rightGroup = if (preferCodeTab) {
                    listOf(SCRIPT_EDITOR_ID, FLOW_GRAPH_ID)
                } else {
                    listOf(FLOW_GRAPH_ID, SCRIPT_EDITOR_ID)
                }
                a.applyLayout(
                    Layout(
                        left = listOf(listOf(SCRIPTS_ID), listOf(FLOW_INPUTS_ID)),
                        right = listOf(rightGroup),
                        bottom = listOf(listOf(SCRIPT_DETAIL_ID, FLOW_PROBLEMS_ID, FLOW_REFERENCE_ID)),
                        sizes = mapOf("left" to leftW, "right" to rightW, "bottom" to bottomH),
                    ),
                )
            } else {
                flowReferencePanel?.close()
                val leftW = 260f
                val rightW = 540f
                val rightGroup = if (preferCodeTab) {
                    listOf(SCRIPT_EDITOR_ID, FLOW_GRAPH_ID, SCRIPT_DETAIL_ID, FLOW_PROBLEMS_ID)
                } else {
                    listOf(FLOW_GRAPH_ID, SCRIPT_EDITOR_ID, SCRIPT_DETAIL_ID, FLOW_PROBLEMS_ID)
                }
                a.applyLayout(
                    Layout(
                        left = listOf(listOf(SCRIPTS_ID, FLOW_INPUTS_ID)),
                        right = listOf(rightGroup),
                        sizes = mapOf("left" to leftW, "right" to rightW),
                    ),
                )
            }
        }

        fun resetFlowLayout() {
            val a = api ?: return
            hiddenDocksSnapshot = null
            a.openOverlay()
            browsePanel?.close()
            detailPanel?.close()
            uploadPanel?.close()
            accountPanel?.close()
            val preferCode = scriptsState.selectedLocal?.isTypeScript == true
            applyDefaultFlowLayout(preferCodeTab = preferCode, force = true)
        }

        /**
         * One-key hide/restore for every OpenSchematic dock so the player can inspect their build
         * full-screen and return to the exact panels/layout and unsaved buffer they left.
         */
        fun toggleHideDocks(): Boolean {
            val a = api ?: return false
            val openNow = allOurPanels().filter { it.isOpen }
            if (openNow.isNotEmpty()) {
                hiddenDocksSnapshot = openNow
                suppressEditorCloseGuard = true
                try {
                    openNow.forEach { it.close() }
                } finally {
                    suppressEditorCloseGuard = false
                }
                a.closeOverlay()
                return true
            }
            val toRestore = hiddenDocksSnapshot
            if (!toRestore.isNullOrEmpty()) {
                hiddenDocksSnapshot = null
                a.openOverlay()
                toRestore.forEach { it.open() }
                return true
            }
            return false
        }

        internal fun guardUnsaved(
            confirmLabel: String = "Discard & Continue",
            action: () -> Unit,
        ) {
            if (isAnyFlowEditorOpen() && scriptsState.hasUnsavedEdits()) {
                val a = api
                if (a != null) {
                    a.confirm(
                        title = "Unsaved changes",
                        message = "\"${scriptsState.activeDisplayName()}\" has unsaved edits. Press Cancel to return and save (Ctrl+S / Cmd+S), or discard them.",
                        confirmLabel = confirmLabel,
                        danger = true,
                    ) {
                        scriptsState.clearDirtyState()
                        action()
                    }
                    return
                }
            }
            action()
        }

        fun openBrowse() {
            guardUnsaved {
                hiddenDocksSnapshot = null
                api?.openOverlay()
                closeFlowWorkspaceWithoutGuard()
                browsePanel?.open()
                state.ensureInitialLoad()
            }
        }

        fun openScripts() {
            val a = api ?: return
            hiddenDocksSnapshot = null
            a.openOverlay()
            val svc = OpenSchematicClientMod.services
            scriptsState.ensureInitialized(svc)
            scriptsState.refreshLocal(svc)
            browsePanel?.close()
            detailPanel?.close()
            uploadPanel?.close()
            accountPanel?.close()
            updateFlowPanelTitles()

            val resClass = resolutionClass()
            if (resClass !in initializedFlowLayoutClasses) {
                val preferCode = scriptsState.selectedLocal?.isTypeScript != false
                applyDefaultFlowLayout(preferCodeTab = preferCode, force = false)
            } else {
                // Respect user-customized dock placements/sizes: activate without resetting layout.
                scriptsPanel?.activate()
                if (hasFlowEditor()) {
                    if (!isAnyFlowEditorOpen() && scriptDetailPanel?.isOpen != true) {
                        if (scriptsState.isActiveMultiNodeFlow()) flowGraphPanel?.activate() else scriptEditorPanel?.activate()
                    }
                } else {
                    scriptDetailPanel?.activate()
                }
            }
        }

        fun openScriptEditor(): Boolean {
            val a = api ?: return false
            if (!hasCodeEditor()) return false
            hiddenDocksSnapshot = null
            a.openOverlay()
            val svc = OpenSchematicClientMod.services
            scriptsState.ensureInitialized(svc)
            browsePanel?.close()
            detailPanel?.close()
            uploadPanel?.close()
            accountPanel?.close()
            updateFlowPanelTitles()

            val resClass = resolutionClass()
            if (resClass !in initializedFlowLayoutClasses) {
                applyDefaultFlowLayout(preferCodeTab = true, force = false)
            } else {
                scriptsPanel?.open()
                scriptEditorPanel?.activate()
            }
            scriptEditorPanel?.focusInput("code")
            return true
        }

        fun openFlowGraph(): Boolean {
            val a = api ?: return false
            if (!hasFlowEditor()) return false
            hiddenDocksSnapshot = null
            a.openOverlay()
            val svc = OpenSchematicClientMod.services
            scriptsState.ensureInitialized(svc)
            browsePanel?.close()
            detailPanel?.close()
            uploadPanel?.close()
            accountPanel?.close()
            updateFlowPanelTitles()

            val resClass = resolutionClass()
            if (resClass !in initializedFlowLayoutClasses) {
                applyDefaultFlowLayout(preferCodeTab = false, force = false)
            } else {
                scriptsPanel?.open()
                flowGraphPanel?.activate()
            }
            flowGraphPanel?.focusInput("graph")
            return true
        }

        fun openFlowInputs(): Boolean {
            val a = api ?: return false
            if (!hasFlowEditor()) return false
            hiddenDocksSnapshot = null
            a.openOverlay()
            val svc = OpenSchematicClientMod.services
            scriptsState.ensureInitialized(svc)
            updateFlowPanelTitles()
            if (resolutionClass() !in initializedFlowLayoutClasses) {
                applyDefaultFlowLayout(preferCodeTab = !scriptsState.isActiveMultiNodeFlow(), force = false)
            }
            flowInputsPanel?.activate()
            flowInputsPanel?.focusInput("inputs")
            return true
        }

        fun openFlowProblems(): Boolean {
            val a = api ?: return false
            if (!hasFlowEditor()) return false
            hiddenDocksSnapshot = null
            a.openOverlay()
            val svc = OpenSchematicClientMod.services
            scriptsState.ensureInitialized(svc)
            updateFlowPanelTitles()
            if (resolutionClass() !in initializedFlowLayoutClasses) {
                applyDefaultFlowLayout(preferCodeTab = !scriptsState.isActiveMultiNodeFlow(), force = false)
            }
            flowProblemsPanel?.activate()
            flowProblemsPanel?.focusInput("problems")
            return true
        }

        fun openFlowReference(): Boolean {
            val a = api ?: return false
            if (!hasFlowEditor()) return false
            hiddenDocksSnapshot = null
            a.openOverlay()
            flowReferencePanel?.activate()
            flowReferencePanel?.focusInput("reference")
            return true
        }

        fun runActiveScript(): Boolean {
            val svc = OpenSchematicClientMod.services
            if (scriptsState.currentDocumentJson == null || scriptsState.needsConsent(svc)) return false
            scriptsState.requestWorkspaceRun(svc)
            return true
        }

        fun selectLocalScript(query: String): Boolean {
            openScripts()
            val svc = OpenSchematicClientMod.services
            val list = scriptsState.localScripts.ifEmpty {
                svc.scriptWorkspace.listScripts().also { scriptsState.localScripts = it }
            }
            val q = query.trim().lowercase()
            val match = list.firstOrNull { entry ->
                entry.relativePath.lowercase() == q ||
                    entry.relativePath.removeSuffix(".flow.ts").removeSuffix(".flow.json").lowercase() == q ||
                    entry.displayName.lowercase() == q ||
                    entry.relativePath.lowercase().contains(q)
            } ?: return false
            if (scriptsState.selectedLocal?.path != match.path) {
                guardUnsaved("Discard & Switch") {
                    scriptsState.selectLocal(match, svc, autoRun = false)
                }
            }
            return true
        }

        fun shutdownScripts() {
            scriptsState.shutdown()
        }

        fun searchAndOpen(query: String) {
            guardUnsaved {
                api?.openOverlay()
                scriptsPanel?.close()
                scriptDetailPanel?.close()
                closeEditorWithoutGuard()
                browsePanel?.open()
                state.initialized = true
                state.searchQuery = query
                state.items = emptyList()
                state.loadBrowse(resetPage = true)
            }
        }

        fun openDetail(schematicId: String) {
            guardUnsaved {
                api?.openOverlay()
                showRightDockPanel(detailPanel)
                state.selectSchematicById(schematicId)
            }
        }

        fun openUpload() {
            guardUnsaved {
                api?.openOverlay()
                state.refreshUploadSources()
                showRightDockPanel(uploadPanel)
            }
        }

        fun openAccount() {
            guardUnsaved {
                api?.openOverlay()
                state.syncSettingsDraft()
                showRightDockPanel(accountPanel)
            }
        }

        fun openWorkspace() {
            guardUnsaved {
                val a = api ?: return@guardUnsaved
                a.openOverlay()
                val (leftW, rightW) = dockWidthsForViewport()
                scriptsPanel?.close()
                scriptDetailPanel?.close()
                closeEditorWithoutGuard()
                uploadPanel?.close()
                accountPanel?.close()
                a.applyLayout(
                    Layout(
                        left = listOf(listOf(BROWSE_ID)),
                        right = listOf(listOf(DETAIL_ID)),
                        sizes = mapOf("left" to leftW, "right" to rightW),
                    ),
                )
                state.ensureInitialLoad()
            }
        }

        fun applyThemePreset(key: String) {
            val norm = ClientConfig.normalizeTheme(key)
            val theme = THEME_CHOICES.firstOrNull { it.first == norm }?.second?.second ?: OPENSCHEMATIC_DARK
            modHandle?.theme = theme
            OpenSchematicClientMod.services.flowPreview.setTheme(norm != "light")
        }

        /** Moves selection up/down in the Browse list (keyboard `↑`/`↓`). */
        fun moveSelection(delta: Int): Boolean {
            if (state.items.isEmpty()) return false
            val cur = state.selected?.id?.let { id -> state.items.indexOfFirst { it.id == id } } ?: -1
            val nextIdx = when {
                cur < 0 && delta >= 0 -> 0
                cur < 0 -> state.items.lastIndex
                else -> (cur + delta).coerceIn(0, state.items.lastIndex)
            }
            val chosen = state.items[nextIdx]
            state.selectSchematic(chosen)
            state.ensureIndexInView(nextIdx)
            showRightDockPanel(detailPanel)
            return true
        }

        /** Triggers the primary load action on the selected build (keyboard `Enter`). */
        fun loadSelected(): Boolean {
            val s = state.selected ?: return false
            if (state.detailBusy) return false
            state.triggerLoad(s, primaryDestinationFor(OpenSchematicClientMod.services))
            return true
        }

        /** Submits the Upload form when ready (used by keyboard / automated tests). */
        fun submitUploadIfReady(): Boolean {
            if (state.uploading || state.selectedSource == null || state.uploadName.isBlank() || state.uploadKind.isBlank()) {
                return false
            }
            state.submitUpload()
            return true
        }

        private fun handleOverlayKey(key: Int, mods: Int): Boolean {
            val hasModifier = (mods and 0x0E) != 0 // Ctrl, Alt, or Super/Cmd
            val primaryMod = (mods and 0x0A) != 0 // Ctrl (0x2) or Super/Cmd (0x8)
            return when {
                key == KEY_1 && !hasModifier -> {
                    openBrowse()
                    true
                }
                key == KEY_2 && !hasModifier -> {
                    openScripts()
                    true
                }
                key == KEY_3 && !hasModifier -> {
                    openUpload()
                    true
                }
                key == KEY_4 && !hasModifier -> {
                    openAccount()
                    true
                }
                key == KEY_H && !hasModifier -> {
                    toggleHideDocks()
                }
                key == KEY_S && primaryMod && isAnyFlowEditorOpen() -> {
                    scriptsState.requestWorkspaceSave()
                    true
                }
                (key == KEY_ENTER || key == KEY_KP_ENTER) && primaryMod && (isAnyFlowEditorOpen() || scriptsPanel?.isOpen == true || scriptDetailPanel?.isOpen == true || flowProblemsPanel?.isOpen == true) -> {
                    runActiveScript()
                }
                key == KEY_SLASH && !hasModifier -> {
                    openBrowse()
                    browsePanel?.focusInput("q")
                    true
                }
                key == KEY_DOWN && browsePanel?.isOpen == true -> moveSelection(+1)
                key == KEY_UP && browsePanel?.isOpen == true -> moveSelection(-1)
                key == KEY_ENTER || key == KEY_KP_ENTER -> {
                    when {
                        isAnyFlowEditorOpen() -> false
                        scriptDetailPanel?.isOpen == true -> runActiveScript()
                        uploadPanel?.isOpen == true -> submitUploadIfReady()
                        detailPanel?.isOpen == true && state.selected != null -> loadSelected()
                        browsePanel?.isOpen == true && state.items.isNotEmpty() -> if (state.selected == null) moveSelection(+1) else loadSelected()
                        else -> false
                    }
                }
                key == KEY_ESCAPE -> {
                    when {
                        isAnyFlowEditorOpen() && scriptsState.hasUnsavedEdits() -> {
                            api?.confirm(
                                title = "Unsaved changes",
                                message = "\"${scriptsState.activeDisplayName()}\" has unsaved edits. Press Cancel to return and save (Ctrl+S / Cmd+S), or close without saving.",
                                confirmLabel = "Close Without Saving",
                                danger = true,
                            ) {
                                scriptsState.clearDirtyState()
                                closeFlowWorkspaceWithoutGuard()
                                api?.closeOverlay()
                            }
                            true
                        }
                        state.searchQuery.isNotBlank() -> {
                            state.searchQuery = ""
                            api?.blurInput()
                            state.loadBrowse(resetPage = true)
                            true
                        }
                        uploadPanel?.isOpen == true -> {
                            uploadPanel?.close()
                            true
                        }
                        accountPanel?.isOpen == true -> {
                            accountPanel?.close()
                            true
                        }
                        detailPanel?.isOpen == true -> {
                            detailPanel?.close()
                            true
                        }
                        else -> false // Let panel-lib-gpui close the overlay / return to game
                    }
                }
                else -> false
            }
        }

        private fun showRightDockPanel(target: PanelHandle?) {
            if (target !== detailPanel) detailPanel?.close()
            if (target !== scriptDetailPanel) scriptDetailPanel?.close()
            if (target !== scriptEditorPanel && target !== flowGraphPanel) closeEditorWithoutGuard()
            if (target !== uploadPanel) uploadPanel?.close()
            if (target !== accountPanel) accountPanel?.close()
            target?.open()
        }

        private fun dockWidthsForViewport(): Pair<Float, Float> {
            val winW = runCatching { Minecraft.getInstance().window.screenWidth }.getOrDefault(1280)
            return if (winW >= 1600) 356f to 384f else 316f to 342f
        }

        /**
         * Editor workspace widths: leaves ~500 px of live center world visible at 1280×720 while
         * giving FlowCodeEditorView enough width for its full toolbar, code, and popups.
         */
        private fun editorDockWidthsForViewport(): Pair<Float, Float> {
            val winW = runCatching { Minecraft.getInstance().window.screenWidth }.getOrDefault(1280)
            return if (winW >= 1600) 300f to 660f else 260f to 532f
        }

        private fun primaryDestinationFor(svc: ConnectorClientServices): TargetDestination = when {
            svc.litematica != null -> TargetDestination.LITEMATICA
            ClientIpc.canLoadToWorldEdit() -> TargetDestination.WORLDEDIT_SERVER
            else -> TargetDestination.FILE
        }

        private fun primaryLoadLabelFor(svc: ConnectorClientServices): String = when {
            svc.litematica != null -> "${Icons.LAYER_GROUP}  Load into Litematica"
            ClientIpc.canLoadToWorldEdit() -> "${Icons.HAMMER}  Load into WorldEdit"
            else -> "${Icons.DOWNLOAD}  Save schematic"
        }
    }

    override fun init(api: PanelLibGpuiApi) {
        Companion.api = api
        api.setToolbarBrand("")
        api.setStatus("/ Search · ↑↓ Select · H Hide Docks · Esc Close")
        scriptsState.onSummaryChanged = { updateFlowPanelTitles() }

        val mod = api.registerMod(MOD_KEY, "OpenSchematic", Icons.CUBE)
        modHandle = mod
        applyThemePreset(OpenSchematicClientMod.services.config.themePreset)
        mod.onOverlayKey(::handleOverlayKey)
        mod.frameHook(keepsOverlayOpen = { false }) {
            // Tick flowPreview inside panel-lib's frame hook so 26.3 Vulkan uploads onto the active offscreen GL context.
            OpenSchematicClientMod.services.flowPreview.tick(fromFrameHook = true)
        }

        // Places live in the shared top bar beside the mod title.
        mod.toolbarAction(
            id = "place_browse",
            label = "Schematics",
            active = { browsePanel?.isOpen == true && scriptsPanel?.isOpen != true && uploadPanel?.isOpen != true && accountPanel?.isOpen != true },
            tooltip = "Browse schematics (1)",
        ) { openBrowse() }
        mod.toolbarAction(
            id = "place_scripts",
            label = "Scripts",
            active = { scriptsPanel?.isOpen == true },
            tooltip = "Run and author local scripts (2)",
        ) { openScripts() }
        mod.toolbarAction(
            id = "place_upload",
            label = "Upload",
            active = { uploadPanel?.isOpen == true },
            tooltip = "Upload a schematic (3)",
        ) { openUpload() }
        mod.toolbarAction(
            id = "place_account",
            label = "Account",
            active = { accountPanel?.isOpen == true },
            tooltip = "Account and settings (4)",
        ) { openAccount() }

        val (leftW, rightW) = dockWidthsForViewport()
        browsePanel = mod.panel("browse", "Schematics", leftW, 640f, Dock.LEFT, icon = Icons.CUBE) {
            perf.measureBuild { renderBrowse() }
        }
        detailPanel = mod.panel("detail", "Inspector", rightW, 640f, Dock.RIGHT, icon = Icons.CUBE) {
            perf.measureBuild { renderDetail(api) }
        }
        scriptsPanel = mod.panel("scripts", "Scripts", leftW, 640f, Dock.LEFT, icon = Icons.TERMINAL) {
            perf.measureBuild {
                ScriptsPanelRenderer.renderListPanel(
                    ui = this,
                    state = scriptsState,
                    svc = OpenSchematicClientMod.services,
                    dark = isDarkTheme(),
                    onSelectScript = {
                        updateFlowPanelTitles()
                        if (hasFlowEditor() && scriptsState.canEditActiveInGame()) {
                            if (scriptsState.selectedLocal?.isTypeScript == false) {
                                flowGraphPanel?.activate()
                                flowGraphPanel?.focusInput("graph")
                            } else {
                                scriptEditorPanel?.activate()
                                scriptEditorPanel?.focusInput("code")
                            }
                        } else {
                            showRightDockPanel(scriptDetailPanel)
                        }
                    },
                    onOpenAccount = { openAccount() },
                    onGuardedAction = { action -> guardUnsaved("Discard & Switch", action) },
                )
            }
        }
        val (_, editorW) = editorDockWidthsForViewport()
        scriptDetailPanel = mod.panel(
            "script_detail",
            if (hasFlowEditor()) "Preview" else "Script Runner",
            rightW,
            640f,
            Dock.RIGHT,
            icon = Icons.TERMINAL,
        ) {
            perf.measureBuild {
                ScriptsPanelRenderer.renderDetailPanel(
                    ui = this,
                    state = scriptsState,
                    svc = OpenSchematicClientMod.services,
                    api = api,
                    dark = isDarkTheme(),
                    codeEditorAvailable = hasCodeEditor(),
                    onOpenCodeEditor = { openScriptEditor() },
                )
            }
        }
        if (hasFlowEditor()) {
            flowGraphPanel = mod.panel("flow_graph", "Graph", editorW, 640f, Dock.RIGHT, icon = Icons.DIAGRAM) {
                perf.measureBuild {
                    ScriptsPanelRenderer.renderGraphPanel(
                        ui = this,
                        state = scriptsState,
                        svc = OpenSchematicClientMod.services,
                        dark = isDarkTheme(),
                        onOpenCodeNode = {
                            scriptEditorPanel?.activate()
                            scriptEditorPanel?.focusInput("code")
                        },
                    )
                }
            }
            flowInputsPanel = mod.panel("flow_inputs", "Inputs", 260f, 360f, Dock.LEFT, icon = Icons.FILTER) {
                perf.measureBuild {
                    ScriptsPanelRenderer.renderInputsPanel(
                        ui = this,
                        state = scriptsState,
                        svc = OpenSchematicClientMod.services,
                        dark = isDarkTheme(),
                    )
                }
            }
            flowProblemsPanel = mod.panel("flow_problems", "Problems", 540f, 240f, Dock.RIGHT, icon = Icons.WARNING) {
                perf.measureBuild {
                    ScriptsPanelRenderer.renderProblemsPanel(
                        ui = this,
                        state = scriptsState,
                        svc = OpenSchematicClientMod.services,
                        onJumpToCode = {
                            scriptEditorPanel?.activate()
                            scriptEditorPanel?.focusInput("code")
                        },
                    )
                }
            }
            flowReferencePanel = mod.panel("flow_reference", "Reference", 540f, 240f, Dock.BOTTOM, icon = Icons.BOOK) {
                perf.measureBuild {
                    ScriptsPanelRenderer.renderReferencePanel(
                        ui = this,
                        state = scriptsState,
                    )
                }
            }
        }
        scriptEditorPanel = mod.panel("script_editor", "Code", editorW, 640f, Dock.RIGHT, icon = Icons.PEN) {
            perf.measureBuild {
                ScriptsPanelRenderer.renderEditorPanel(
                    ui = this,
                    state = scriptsState,
                    svc = OpenSchematicClientMod.services,
                    dark = isDarkTheme(),
                    onBackToGraph = if (hasFlowEditor()) {
                        {
                            flowGraphPanel?.activate()
                            flowGraphPanel?.focusInput("graph")
                        }
                    } else null,
                )
            }
        }.onClose {
            if (!suppressEditorCloseGuard && !isAnyFlowEditorOpen() && scriptsState.hasUnsavedEdits()) {
                // Re-open synchronously before Overlay.render() runs setTree()/gc() so NativeView keeps the buffer.
                scriptEditorPanel?.open()
                api.confirm(
                    title = "Unsaved changes",
                    message = "\"${scriptsState.activeDisplayName()}\" has unsaved edits. Discard them and close the editor?",
                    confirmLabel = "Discard & Close",
                    danger = true,
                ) {
                    scriptsState.clearDirtyState()
                    closeEditorWithoutGuard()
                }
            }
        }
        uploadPanel = mod.panel("upload", "Upload", rightW, 640f, Dock.RIGHT, icon = Icons.UPLOAD) {
            perf.measureBuild { renderUpload() }
        }
        accountPanel = mod.panel("account", "Account & Settings", rightW, 640f, Dock.RIGHT, icon = Icons.GEAR) {
            perf.measureBuild { renderAccount() }
        }

        mod.menuSeparator()
        mod.menuItem("Browse & Inspector", icon = Icons.LAYER_GROUP) { openWorkspace() }
        mod.menuItem("Scripts & Flow Editor", icon = Icons.TERMINAL) { openScripts() }
        if (hasFlowEditor()) {
            mod.menuItem("Reset Flow Layout", icon = Icons.REFRESH) { resetFlowLayout() }
        }
        mod.menuItem("Hide / Restore Docks (H)", icon = Icons.EYE) { toggleHideDocks() }
        mod.menuItem("Upload a build", icon = Icons.UPLOAD) { openUpload() }
        mod.menuItem("Account & Settings", icon = Icons.GEAR) { openAccount() }
        mod.menuItem("Refresh schematics", icon = Icons.REFRESH) { state.loadBrowse(resetPage = true) }
        mod.menuItem("Close all panels", icon = Icons.XMARK) { api.closeAllPanels() }
    }

    // ------------------------------------------------------------------ Browse Panel (Left Dock)

    private fun Ui.renderBrowse() {
        val svc = OpenSchematicClientMod.services
        val dark = isDarkTheme()
        state.ensureInitialLoad()

        // 1. Instant search-as-you-type row (no shortcut text inside placeholder)
        row(gap = 6f) {
            textField(
                id = "q",
                value = state.searchQuery,
                placeholder = "Search builds, tags, authors…",
                grow = true,
                onSubmit = {
                    state.searchQuery = it
                    state.loadBrowse(resetPage = true)
                    api?.blurInput()
                },
            ) { next ->
                state.onSearchTyped(next)
            }
            if (state.searchQuery.isNotBlank()) {
                button("clear_q", "Clear", "outline", tooltip = "Clear search (Esc)") {
                    state.searchQuery = ""
                    api?.blurInput()
                    state.loadBrowse(resetPage = true)
                }
            }
        }

        // 2. Scope tabs (site vocabulary: Explore · Mine · Favorites)
        tabs("scope", active = state.scopeIndex, onSelect = { idx ->
            state.scopeIndex = idx
            state.loadBrowse(resetPage = true)
        }) {
            tab("Explore") {}
            tab("Mine") {}
            tab("Favorites") {}
        }

        // 3. Filter controls (Sort + bordered Kind/Tag filter — places live above, never here)
        val sortLabels = listOf("Newest", "Most Downloaded", "Most Favorited")
        val sortKeys = listOf("newest", "downloads", "favorites")
        select(
            id = "sort",
            options = sortLabels,
            selected = sortKeys.indexOf(state.sort).coerceAtLeast(0),
        ) { idx ->
            state.sort = sortKeys.getOrElse(idx) { "newest" }
            state.loadBrowse(resetPage = true)
        }

        if (state.selectedTagPath != null) {
            row(gap = 6f, justify = "between") {
                tag("#${state.selectedTagPath}")
                button("clear_tag", "Clear filter", "ghost") {
                    state.selectedTagPath = null
                    state.loadBrowse(resetPage = true)
                }
            }
        }

        if (svc.tags.isNotEmpty()) {
            val filterBg = if (dark) OpenSchematicPalette.DARK_SURFACE else OpenSchematicPalette.LIGHT_SURFACE
            box(bg = filterBg, border = true, radius = 6f, pad = 6f) {
                collapsible("tags_tree", "Filter by kind or tag", open = false) {
                    val items = state.cachedTagTree(svc.tags)
                    tree("tag_tree", items, selected = state.selectedTagPath) { path ->
                        state.selectedTagPath = if (state.selectedTagPath == path) null else path
                        state.loadBrowse(resetPage = true)
                    }
                }
            }
        }

        // 4. Flex-filling continuous scroll list (fills remaining dock height at 1920x1080 and 1280x720!)
        scroll(
            id = "list_scroll",
            height = null,
            onReachBottom = {
                if (state.items.isNotEmpty() && state.meta.hasNext && !state.loadingMore && !state.browseLoading) {
                    state.loadNextPage()
                }
            },
        ) {
            if ((state.scopeIndex == 1 || state.scopeIndex == 2) && !svc.isSignedIn) {
                card("Sign in required") {
                    text(
                        "Sign in on ${displayHost(svc.config.baseUrl)} to browse your uploads and favorites.",
                        dim = true,
                        size = 12.5f,
                    )
                    button("signin_browse", "Sign in", "primary") { openAccount() }
                }
            } else if (state.browseLoading && state.items.isEmpty()) {
                card("Loading schematics") {
                    text("Fetching builds from ${displayHost(svc.config.baseUrl)}…", dim = true, size = 12.5f)
                }
            } else if (state.browseError != null && state.items.isEmpty()) {
                card("Couldn't load schematics") {
                    text(
                        state.browseError ?: "Check your connection and try again.",
                        color = if (dark) OpenSchematicPalette.DARK_NEGATIVE else OpenSchematicPalette.LIGHT_NEGATIVE,
                        size = 12.5f,
                    )
                    row(gap = 6f) {
                        button("retry_browse", "Retry", "primary") { state.loadBrowse(resetPage = true) }
                        button("open_acct_err", "Settings", "outline") { openAccount() }
                    }
                }
            } else if (state.items.isEmpty()) {
                card("No matching builds") {
                    text("No schematics match your current search or filter.", dim = true, size = 12.5f)
                    if (state.searchQuery.isNotBlank() || state.selectedTagPath != null) {
                        button("reset_filters", "Clear filters", "outline") {
                            state.searchQuery = ""
                            state.selectedTagPath = null
                            state.loadBrowse(resetPage = true)
                        }
                    }
                }
            } else {
                val start = state.browseViewportStart.coerceIn(0, (state.items.size - 1).coerceAtLeast(0))
                if (start > 0) {
                    row(justify = "center") {
                        button("browse_scroll_up", "↑ Show earlier (${start} above)", "ghost") {
                            state.browseViewportStart = (state.browseViewportStart - 3).coerceAtLeast(0)
                        }
                    }
                }
                for (i in start until state.items.size) {
                    renderBrowseRow(state.items[i], i, svc, dark)
                }
                if (state.loadingMore) {
                    row(justify = "center") {
                        text("Loading more builds…", dim = true, size = 12f)
                    }
                } else if (state.meta.hasNext) {
                    row(justify = "center") {
                        button(
                            id = "load_more",
                            label = "Load more (${state.items.size} of ${state.meta.total})",
                            variant = "outline",
                        ) {
                            state.loadNextPage()
                        }
                    }
                }
            }
        }

        // 5. Reserved fixed-height status / update footer (never shifts the list above)
        separator()
        renderBrowseFooter(svc, dark)
    }

    private fun Ui.renderBrowseRow(item: Schematic, index: Int, svc: ConnectorClientServices, dark: Boolean) {
        val isSelected = state.selected?.id == item.id
        val previewPath = item.resolvedPreviewPath
        val texId = if (previewPath != null) svc.previews.glTextureFor(item.id, previewPath, dark = dark) else 0
        val accentHex = if (dark) OpenSchematicPalette.DARK_ACCENT else OpenSchematicPalette.LIGHT_ACCENT
        val selectedSoftBg = if (dark) OpenSchematicPalette.DARK_ACCENT_SOFT else OpenSchematicPalette.LIGHT_ACCENT_SOFT
        val kindHex = OpenSchematicPalette.kindColor(item.kind?.path, dark)

        // Obvious from across the room (warm accent-soft tint + 2.5px left bar + border) without shifting text.
        clickable(
            id = "item_${item.id}",
            selected = isSelected,
            row = true,
            pad = 0f,
            onClick = {
                state.selectSchematic(item)
                state.ensureIndexInView(index)
                showRightDockPanel(detailPanel)
            },
        ) {
            box(
                grow = true,
                row = true,
                gap = 8f,
                pad = 6f,
                bg = if (isSelected) selectedSoftBg else null,
                radius = 5f,
            ) {
                image(
                    tex = texId,
                    width = 80f,
                    height = 50f,
                    radius = 4f,
                    fit = "cover",
                    placeholder = if (previewPath != null) "…" else "No image",
                )
                box(grow = true, gap = 2f) {
                    for (titleLine in wrapTitleTwoLines(item.name)) {
                        text(
                            titleLine,
                            bold = true,
                            size = 13f,
                            truncate = true,
                        )
                    }
                    text(
                        "${item.dimensionsLabel} · ${formatCompact(item.blockCount)} · ${item.authorName}",
                        dim = true,
                        size = 12f,
                        truncate = true,
                    )
                    row(gap = 8f, justify = "between") {
                        row(gap = 5f) {
                            box(width = 7f, height = 7f, bg = kindHex, radius = 4f) {}
                            text(item.kind?.name ?: "Schematic", dim = true, size = 12f)
                            if (item.visibility != "public") {
                                tag(item.visibility)
                            }
                        }
                        row(gap = 8f) {
                            text("${Icons.DOWNLOAD} ${formatCompact(item.downloads)}", dim = true, size = 12f)
                            text(
                                "${Icons.HEART} ${formatCompact(item.favorites)}",
                                color = if (item.favorited) accentHex else null,
                                dim = !item.favorited,
                                size = 12f,
                            )
                        }
                    }
                }
            }
        }
    }

    private fun Ui.renderBrowseFooter(svc: ConnectorClientServices, dark: Boolean) {
        val avail = svc.updateCheck as? UpdateCheckResult.UpdateAvailable
        val negColor = if (dark) OpenSchematicPalette.DARK_NEGATIVE else OpenSchematicPalette.LIGHT_NEGATIVE
        val posColor = if (dark) OpenSchematicPalette.DARK_POSITIVE else OpenSchematicPalette.LIGHT_POSITIVE
        val accentHex = if (dark) OpenSchematicPalette.DARK_ACCENT else OpenSchematicPalette.LIGHT_ACCENT

        box(height = 28f, row = true, gap = 6f) {
            when {
                state.browseError != null && state.items.isNotEmpty() -> {
                    text("Offline · showing cached list", color = negColor, size = 12f, truncate = true)
                    spacer()
                    button("retry_foot", "Retry", "ghost") { state.loadBrowse(resetPage = false) }
                }
                state.transferBanner != null -> {
                    val (ok, msg) = state.transferBanner!!
                    text(msg, color = if (ok) posColor else negColor, size = 12f, truncate = true)
                    spacer()
                    button("dismiss_banner", Icons.XMARK, "ghost", tooltip = "Dismiss") {
                        state.transferBanner = null
                    }
                }
                avail != null -> {
                    text("●", color = accentHex, size = 12f)
                    text("Update v${avail.latestVersion} available", size = 12f, truncate = true)
                    spacer()
                    button("open_update", "Update", "outline") { openAccount() }
                }
                else -> {
                    val summary = when {
                        state.browseLoading -> "Refreshing…"
                        state.meta.total > 0 -> "Showing ${state.items.size} of ${state.meta.total}"
                        else -> displayHost(svc.config.baseUrl)
                    }
                    text(summary, dim = true, size = 12f, truncate = true)
                    spacer()
                    button("refresh_foot", "Refresh", "ghost", disabled = state.browseLoading) {
                        state.loadBrowse(resetPage = true)
                    }
                }
            }
        }
    }

    // ------------------------------------------------------------------ Inspector Panel (Right Dock)

    private fun Ui.renderDetail(api: PanelLibGpuiApi) {
        val svc = OpenSchematicClientMod.services
        val dark = isDarkTheme()
        val s = state.selected
        if (s == null) {
            card("Select a build") {
                text("Choose any build in Schematics to inspect its preview, dimensions, materials, and load options.", dim = true, size = 12.5f)
                button("open_browse", "Open Schematics", "primary") { openBrowse() }
            }
            return
        }

        detailPanel?.title = "Inspector"

        val previewPath = s.resolvedPreviewPath
        val texId = if (previewPath != null) svc.previews.glTextureFor(s.id, previewPath, dark = dark) else 0
        val stageBg = if (dark) OpenSchematicPalette.DARK_SURFACE else OpenSchematicPalette.LIGHT_SURFACE_MUTED

        // 1. Hero single-frame preview on theme-matched stage (transparent cutout -> theme stage!)
        if (texId != 0 || previewPath != null) {
            box(bg = stageBg, border = true, radius = 8f, pad = 2f) {
                image(
                    tex = texId,
                    aspect = 16f / 10f,
                    radius = 6f,
                    fit = "cover",
                    placeholder = "Loading preview…",
                )
            }
        } else if (s.heightmap.isNotEmpty()) {
            box(bg = stageBg, border = true, radius = 8f, pad = 10f, center = true) {
                val rows = s.heightmap.size
                val cols = s.heightmap.firstOrNull()?.size ?: 0
                if (rows > 0 && cols > 0) {
                    val cells = IntArray(rows * cols) { idx ->
                        val r = idx / cols
                        val c = idx % cols
                        heightmapColor(s.heightmap[r].getOrElse(c) { 0 }, dark)
                    }
                    row(justify = "center") {
                        heatmap(cols = cols, rows = rows, cells = cells, cell = 11f)
                    }
                }
            }
        }

        // 2. Title (wraps cleanly across 2 lines without running into the panel edge) + clean metadata
        text(s.name, bold = true, size = 16.5f)
        row(gap = 8f) {
            text("by ${s.authorName}", dim = true, size = 12.5f)
            s.kind?.let { kind ->
                row(gap = 5f) {
                    box(width = 7f, height = 7f, bg = OpenSchematicPalette.kindColor(kind.path, dark), radius = 4f) {}
                    text(kind.name, dim = true, size = 12.5f)
                }
            }
            if (s.formatExtensionLabel.isNotBlank()) {
                badge(s.formatExtensionLabel)
            }
            if (s.visibility != "public") {
                tag(s.visibility.replaceFirstChar { it.uppercase() })
            }
        }

        s.description?.takeIf { it.isNotBlank() }?.let { desc ->
            text(desc, dim = true, size = 12.5f)
        }

        if (s.tags.isNotEmpty()) {
            row(gap = 5f) {
                s.tags.forEach { t -> tag("#${t.name.lowercase()}") }
            }
        }

        // 3. Native compact Artisan Stat row (neutral ink, 14px, ellipsis-safe; exact site labels!)
        columns(gap = 6f) {
            stat("Size", s.dimensionsLabel, compact = true)
            stat("Blocks", formatCompact(s.blockCount), compact = true)
            stat("Downloads", formatCompact(s.downloads), compact = true)
        }

        // 4. Primary Action Block — ONE unmistakable red CTA adapted to installed mods
        val busy = state.detailBusy
        val primaryDest = primaryDestinationFor(svc)
        val primaryLabel = primaryLoadLabelFor(svc)
        val hasLitematica = svc.litematica != null
        val hasWorldEdit = ClientIpc.canLoadToWorldEdit()

        column(gap = 6f) {
            button(
                id = "load_primary",
                label = if (busy) "Loading…" else primaryLabel,
                variant = "primary",
                disabled = busy,
                tooltip = "Press Enter to load",
            ) {
                state.triggerLoad(s, primaryDest)
            }

            row(gap = 6f) {
                if (hasLitematica && hasWorldEdit) {
                    button("load_we_alt", "WorldEdit", "outline", disabled = busy) {
                        state.triggerLoad(s, TargetDestination.WORLDEDIT_SERVER)
                    }
                }
                if (primaryDest != TargetDestination.FILE) {
                    button("load_file", "Save File", "outline", disabled = busy) {
                        state.triggerLoad(s, TargetDestination.FILE)
                    }
                }
                val webUrl = svc.api.schematicWebUrl(s.id)
                button("copy_url", "Copy Link", "outline") {
                    ClientCompat.copyToClipboard(webUrl)
                    state.detailStatus = true to "Copied link to clipboard."
                }
                button("open_web", "Web", "ghost", tooltip = webUrl) {
                    ClientCompat.openBrowserUrl(webUrl)
                }
                button(
                    id = "fav",
                    label = "${Icons.HEART} ${formatWhole(s.favorites)}",
                    variant = "outline",
                    selected = s.favorited,
                    disabled = busy || !svc.isSignedIn,
                    tooltip = when {
                        !svc.isSignedIn -> "Sign in to favorite builds"
                        s.favorited -> "Remove from favorites"
                        else -> "Add to favorites"
                    },
                ) {
                    if (svc.isSignedIn) state.toggleFavorite(s)
                }
            }

            state.detailStatus?.let { (ok, msg) ->
                val col = if (ok) {
                    if (dark) OpenSchematicPalette.DARK_POSITIVE else OpenSchematicPalette.LIGHT_POSITIVE
                } else {
                    if (dark) OpenSchematicPalette.DARK_NEGATIVE else OpenSchematicPalette.LIGHT_NEGATIVE
                }
                text(msg, color = col, size = 12f)
            }

            if (!hasLitematica && !hasWorldEdit) {
                text(
                    "Install Litematica to place holograms directly, or join a WorldEdit server.",
                    dim = true,
                    size = 12f,
                )
            }
        }

        // 5. Materials (whole-number block counts with thousands separators, zero decimals, site data-1..6 colors)
        if (s.materials.isNotEmpty()) {
            separator()
            val typesLabel = if (s.blockTypes == 1) "1 block type" else "${formatWhole(s.blockTypes)} block types"
            collapsible("materials", "Materials ($typesLabel)", open = true) {
                val series = OpenSchematicPalette.dataSeries(dark)
                val top = s.materials.take(6)
                val maxCount = top.maxOfOrNull { it.count }?.coerceAtLeast(1) ?: 1
                column(gap = 6f) {
                    top.forEachIndexed { i, m ->
                        val frac = (m.count.toFloat() / maxCount.toFloat()).coerceIn(0.03f, 1f)
                        box(row = true, gap = 8f) {
                            box(width = 112f) {
                                text(m.displayName, dim = true, size = 12f, truncate = true)
                            }
                            box(grow = true) {
                                progress(frac, color = series[i % series.size])
                            }
                            box(width = 52f) {
                                text(formatWhole(m.count), mono = true, size = 12f)
                            }
                        }
                    }
                }
            }
        }

        // 6. Owner management (Edit / Delete)
        val isOwner = svc.me?.player?.id != null && svc.me?.player?.id == s.userId
        if (isOwner) {
            separator()
            collapsible("owner_edit", "Manage Build", open = false) {
                state.syncEditDraftIfNeeded(s)
                text("Name", dim = true, size = 12f)
                textField("edit_name", state.editName, "Build name") { state.editName = it }
                text("Description", dim = true, size = 12f)
                textField("edit_desc", state.editDesc, "Description", multiline = true, rows = 3) { state.editDesc = it }
                val kinds = svc.tags.filter { it.isKind }
                if (kinds.isNotEmpty()) {
                    text("Kind", dim = true, size = 12f)
                    val idx = kinds.indexOfFirst { it.path == state.editKind }.takeIf { it >= 0 }
                    select("edit_kind", kinds.map { it.name }, idx, placeholder = "Choose kind…") {
                        state.editKind = kinds[it].path
                    }
                }
                text("Visibility", dim = true, size = 12f)
                val visOptions = listOf("public", "unlisted", "private")
                radio("edit_vis", listOf("Public", "Unlisted", "Private"), visOptions.indexOf(state.editVis).coerceAtLeast(0), horizontal = true) {
                    state.editVis = visOptions[it]
                }
                row(gap = 6f, justify = "between") {
                    button("save_edit", "Save Changes", "primary", disabled = state.detailBusy || state.editName.isBlank()) {
                        state.saveEdit(s)
                    }
                    button("del_build", "Delete", "danger", disabled = state.detailBusy) {
                        api.confirm(
                            title = "Delete schematic?",
                            message = "Permanently delete \"${s.name}\" from OpenSchematic?",
                            confirmLabel = "Delete",
                            danger = true,
                        ) {
                            state.deleteSchematic(s)
                        }
                    }
                }
            }
        }
    }

    // ------------------------------------------------------------------ Upload Panel (Right Dock)

    private fun Ui.renderUpload() {
        val svc = OpenSchematicClientMod.services
        val dark = isDarkTheme()

        if (!svc.isSignedIn) {
            card("Sign in to upload") {
                text(
                    "Sign in on ${displayHost(svc.config.baseUrl)} to publish builds under your account.",
                    dim = true,
                    size = 12.5f,
                )
                button("up_signin", "Sign in", "primary") { openAccount() }
            }
            return
        }

        // Upload Done state
        val uploaded = state.lastUploaded
        if (uploaded != null) {
            val webUrl = svc.api.schematicWebUrl(uploaded.id)
            val posColor = if (dark) OpenSchematicPalette.DARK_POSITIVE else OpenSchematicPalette.LIGHT_POSITIVE
            card("Upload complete") {
                text("Published \"${uploaded.name}\" to ${displayHost(svc.config.baseUrl)}.", color = posColor, size = 13f)
                text(
                    "${uploaded.dimensionsLabel} · ${formatCompact(uploaded.blockCount)} blocks · ${uploaded.visibility}",
                    dim = true,
                    size = 12f,
                )
                row(gap = 6f) {
                    button("up_done_web", "Open on Web", "primary") { ClientCompat.openBrowserUrl(webUrl) }
                    button("up_done_copy", "Copy Link", "outline") {
                        ClientCompat.copyToClipboard(webUrl)
                        state.uploadStatus = true to "Copied link to clipboard."
                    }
                }
                row(gap = 6f) {
                    button("up_done_inspect", "Inspect Build", "outline") {
                        state.lastUploaded = null
                        state.selectSchematic(uploaded)
                        showRightDockPanel(detailPanel)
                    }
                    button("up_done_again", "Upload Another", "ghost") {
                        state.resetUploadForm()
                    }
                }
            }
            state.uploadStatus?.let { (ok, msg) ->
                val col = if (ok) posColor else if (dark) OpenSchematicPalette.DARK_NEGATIVE else OpenSchematicPalette.LIGHT_NEGATIVE
                text(msg, color = col, size = 12f)
            }
            return
        }

        if (state.uploadSources.isEmpty()) {
            state.refreshUploadSources()
        }

        // Uploading progress state
        if (state.uploading) {
            card("Uploading build") {
                progress(
                    value = state.uploadProgressValue,
                    label = state.uploadProgressLabel.ifBlank { "Uploading \"${state.uploadName}\"…" },
                )
                text(
                    "Sending ${state.selectedSource?.label ?: "schematic"} to ${displayHost(svc.config.baseUrl)}.",
                    dim = true,
                    size = 12f,
                )
            }
            return
        }

        // 1. Source picker
        card("1. Choose source") {
            val srcCount = state.uploadSources.size
            val srcCountLabel = if (srcCount == 1) "1 source" else "$srcCount sources"
            row(justify = "between") {
                text(srcCountLabel, dim = true, size = 12f)
                button("refresh_src", "Refresh", "ghost") { state.refreshUploadSources() }
            }
            if (state.uploadSources.isEmpty()) {
                text(
                    "No builds found. Create a Litematica placement, copy a WorldEdit selection, or place a schematic in your schematics folder.",
                    dim = true,
                    size = 12f,
                )
            } else {
                scroll("src_scroll", height = 136f) {
                    for (src in state.uploadSources) {
                        val selected = state.selectedSource?.id == src.id
                        val selectedSoftBg = if (dark) OpenSchematicPalette.DARK_ACCENT_SOFT else OpenSchematicPalette.LIGHT_ACCENT_SOFT
                        clickable("src_${src.id.hashCode()}", selected = selected, row = true, pad = 0f, onClick = {
                            state.selectedSource = src
                            if (state.uploadName.isBlank()) {
                                state.uploadName = src.suggestedName
                            }
                        }) {
                            box(grow = true, gap = 2f, pad = 6f, bg = if (selected) selectedSoftBg else null, radius = 5f) {
                                text(src.label, bold = selected, size = 12.5f)
                                text(src.kind.label, dim = true, size = 12f)
                            }
                        }
                    }
                }
            }
        }

        // 2. Build details (every input labeled)
        card("2. Build details") {
            text("Name", dim = true, size = 12f)
            textField("up_name", state.uploadName, "e.g. Island Cabin Retreat") { state.uploadName = it }

            text("Kind", dim = true, size = 12f)
            val kinds = svc.tags.filter { it.isKind }
            if (kinds.isNotEmpty()) {
                val kindIdx = kinds.indexOfFirst { it.path == state.uploadKind }.takeIf { it >= 0 }
                select("up_kind", kinds.map { it.name }, kindIdx, placeholder = "Choose a kind…") {
                    state.uploadKind = kinds[it].path
                }
            } else {
                textField("up_kind_raw", state.uploadKind, "e.g. building, redstone, farm") { state.uploadKind = it }
            }

            text("Visibility", dim = true, size = 12f)
            val visOptions = listOf("public", "unlisted", "private")
            radio("up_vis", listOf("Public", "Unlisted", "Private"), visOptions.indexOf(state.uploadVis).coerceAtLeast(0), horizontal = true) {
                state.uploadVis = visOptions[it]
            }

            text("Description (optional)", dim = true, size = 12f)
            textField("up_desc", state.uploadDesc, "Short notes for other builders", multiline = true, rows = 3) { state.uploadDesc = it }

            text("Tags (optional, comma-separated)", dim = true, size = 12f)
            textField("up_tags", state.uploadTagsCsv, "e.g. medieval, house, island") { state.uploadTagsCsv = it }
        }

        state.uploadStatus?.let { (ok, msg) ->
            val col = if (ok) {
                if (dark) OpenSchematicPalette.DARK_POSITIVE else OpenSchematicPalette.LIGHT_POSITIVE
            } else {
                if (dark) OpenSchematicPalette.DARK_NEGATIVE else OpenSchematicPalette.LIGHT_NEGATIVE
            }
            text(msg, color = col, size = 12f)
        }

        val canSubmit = !state.uploading &&
            state.selectedSource != null &&
            state.uploadName.isNotBlank() &&
            state.uploadKind.isNotBlank()
        button("do_upload", "Upload Schematic", "primary", disabled = !canSubmit) {
            state.submitUpload()
        }
    }

    // ------------------------------------------------------------------ Account & Settings Panel (Right Dock)

    private fun Ui.renderAccount() {
        val svc = OpenSchematicClientMod.services
        val dark = isDarkTheme()
        state.ensureSettingsSynced()

        val posColor = if (dark) OpenSchematicPalette.DARK_POSITIVE else OpenSchematicPalette.LIGHT_POSITIVE
        val negColor = if (dark) OpenSchematicPalette.DARK_NEGATIVE else OpenSchematicPalette.LIGHT_NEGATIVE
        val mutedColor = if (dark) OpenSchematicPalette.DARK_MUTED else OpenSchematicPalette.LIGHT_MUTED

        // 1. Account
        card("Account") {
            if (svc.isSignedIn) {
                val player = svc.me?.player
                row(justify = "between") {
                    column(gap = 2f) {
                        text(player?.name ?: "Signed in", bold = true, size = 14f)
                        text("Connected to ${displayHost(svc.config.baseUrl)}", dim = true, size = 12f)
                    }
                    text("● Signed in", color = posColor, size = 12f)
                }
                svc.authError?.let { text(it, color = negColor, size = 12f) }
                row(gap = 6f) {
                    button("verify_me", if (svc.authChecking) "Checking…" else "Verify", "outline", disabled = svc.authChecking) {
                        svc.refreshMe()
                    }
                    button("sign_out", "Sign Out", "danger") {
                        svc.signOut()
                        state.accountNotice = true to "Signed out."
                    }
                }
            } else {
                val dev = svc.activeDeviceCode
                if (dev != null) {
                    text("Enter this code on ${displayHost(svc.config.baseUrl)}:", dim = true, size = 12f)
                    box(pad = 10f, center = true, border = true, radius = 6f) {
                        text(dev.userCode, mono = true, bold = true, size = 20f, center = true)
                    }
                    val linkUrl = dev.verificationUriComplete ?: dev.verificationUri
                    svc.deviceStatus?.let { text(it, dim = true, size = 12f) }
                    row(gap = 6f) {
                        button("open_link", "Open Browser", "primary") {
                            ClientCompat.openBrowserUrl(linkUrl)
                        }
                        button("copy_code", "Copy Code", "outline") {
                            ClientCompat.copyToClipboard(dev.userCode)
                            state.accountNotice = true to "Copied code ${dev.userCode}"
                        }
                        button("cancel_dev", "Cancel", "ghost") {
                            svc.cancelDeviceLogin()
                        }
                    }
                } else {
                    text(
                        "Sign in on ${displayHost(svc.config.baseUrl)} to favorite builds, browse private schematics, and upload.",
                        dim = true,
                        size = 12.5f,
                    )
                    svc.deviceStatus?.let { text(it, dim = true, size = 12f) }
                    svc.authError?.let { text(it, color = negColor, size = 12f) }
                    button("start_device", "Sign in on ${displayHost(svc.config.baseUrl)}", "primary") {
                        svc.startDeviceLogin()
                    }
                }
            }
            state.accountNotice?.let { (ok, msg) ->
                text(msg, color = if (ok) posColor else negColor, size = 12f)
            }
        }

        // 2. Integrations (plain player wording)
        card("Integrations") {
            val srv = ClientIpc.serverInfo
            keyValue(
                "Litematica",
                if (svc.litematica != null) "Ready" else "Not installed",
                if (svc.litematica != null) posColor else mutedColor,
            )
            keyValue(
                "WorldEdit",
                when {
                    ClientIpc.canLoadToWorldEdit() && srv?.isLocalIntegrated == true -> "Ready (Singleplayer)"
                    ClientIpc.canLoadToWorldEdit() -> "Ready (Server)"
                    else -> "Not installed"
                },
                if (ClientIpc.canLoadToWorldEdit()) posColor else mutedColor,
            )
            keyValue(
                "Server sync",
                when {
                    srv == null -> "Offline / Singleplayer"
                    srv.isLocalIntegrated -> "Singleplayer world"
                    else -> "Connected to server"
                },
                if (srv != null) posColor else mutedColor,
            )
        }

        // 3. Preferences (Dark & Light themes only, every dropdown labeled)
        card("Preferences") {
            text("Theme", dim = true, size = 12f)
            val currentTheme = ClientConfig.normalizeTheme(svc.config.themePreset)
            val themeIdx = THEME_CHOICES.indexOfFirst { it.first == currentTheme }.coerceAtLeast(0)
            select("theme_sel", THEME_CHOICES.map { it.second.first }, themeIdx) { idx ->
                val key = THEME_CHOICES[idx].first
                svc.updateConfig { it.copy(themePreset = key) }
                applyThemePreset(key)
            }

            text("Default load action", dim = true, size = 12f)
            val destKeys = listOf("auto", "litematica", "worldedit", "file")
            val destLabels = listOf("Auto (best available)", "Litematica", "WorldEdit", "Save schematic")
            select("pref_dest", destLabels, destKeys.indexOf(svc.config.preferredDestination).coerceAtLeast(0)) { idx ->
                svc.updateConfig { it.copy(preferredDestination = destKeys[idx]) }
            }

            switch("auto_place", "Auto-place Litematica downloads", svc.config.autoPlaceLitematica) { v ->
                svc.updateConfig { it.copy(autoPlaceLitematica = v) }
            }
        }

        // 4. Updates
        card("Updates") {
            keyValue(
                "Version",
                "v${svc.modVersion} (MC ${svc.minecraftVersion})",
                if (dark) OpenSchematicPalette.DARK_INK else OpenSchematicPalette.LIGHT_INK,
            )
            keyValue("Updates via", svc.managedLauncher ?: "Direct install", mutedColor)
            text("Update checks", dim = true, size = 12f)
            val modes = if (svc.managedLauncher != null) {
                listOf(UpdateMode.NOTIFY, UpdateMode.OFF)
            } else {
                listOf(UpdateMode.NOTIFY, UpdateMode.AUTO, UpdateMode.OFF)
            }
            val activeMode = UpdateMode.fromWire(svc.config.updateMode)
            val modeIdx = modes.indexOf(activeMode).coerceAtLeast(0)
            select("update_mode", modes.map { it.label }, modeIdx) { idx ->
                val chosen = modes[idx]
                svc.updateConfig { it.copy(updateMode = chosen.wire) }
            }
            svc.updateNotice?.let { notice ->
                text(notice, dim = true, size = 12f)
            }
            row(gap = 6f) {
                button("check_updates", if (svc.updateChecking) "Checking…" else "Check Now", "outline", disabled = svc.updateChecking) {
                    svc.checkForUpdates(autoStageIfAllowed = false) {}
                }
                val avail = svc.updateCheck as? UpdateCheckResult.UpdateAvailable
                if (avail != null) {
                    button("open_release", "Release Notes", "ghost") {
                        ClientCompat.openBrowserUrl(avail.releaseUrl)
                    }
                    if (svc.managedLauncher == null) {
                        button("stage_update", "Stage v${avail.latestVersion}", "primary") {
                            svc.stageAvailableUpdate()
                        }
                    }
                }
            }
        }

        // 5. Advanced (collapsed by default)
        collapsible("advanced_settings", "Advanced", open = false) {
            text("Custom OpenSchematic URL", dim = true, size = 12f)
            textField("base_url", state.baseUrlDraft, "https://openschematic.org") { state.baseUrlDraft = it }
            switch("trust_tls", "Allow self-signed certificates", state.trustAllDraft) { state.trustAllDraft = it }
            row(gap = 6f) {
                button("preset_prod", "Reset to Default", "ghost") {
                    state.baseUrlDraft = "https://openschematic.org"
                    state.trustAllDraft = false
                }
                button("apply_url", "Save Server", "outline") {
                    svc.updateConfig {
                        it.copy(baseUrl = state.baseUrlDraft, trustAllCertificates = state.trustAllDraft)
                    }
                    state.accountNotice = true to "Connected to ${displayHost(svc.config.baseUrl)}."
                    state.loadBrowse(resetPage = true)
                }
            }

            if (!svc.isSignedIn) {
                separator()
                text("Sign in with a personal token", dim = true, size = 12f)
                textField("tok_in", state.tokenDraft, "osc_…", masked = true) { state.tokenDraft = it }
                button("save_tok", "Save Token", "outline", disabled = state.tokenDraft.isBlank()) {
                    val raw = state.tokenDraft
                    state.tokenDraft = ""
                    svc.saveManualToken(raw) { ok, msg ->
                        state.accountNotice = ok to msg
                    }
                }
            }
        }
    }

    // ------------------------------------------------------------------ Helpers

    private fun heightmapColor(height: Int, dark: Boolean): Int {
        val clamped = height.coerceIn(0, 8)
        return if (dark) {
            when (clamped) {
                0 -> 0x1F1F1D
                1 -> 0x352520
                2 -> 0x522A21
                3 -> 0x763021
                4 -> 0x9E3621
                5 -> 0xC63C22
                6 -> 0xE64524
                7 -> 0xFF4D26
                else -> 0xFF9E85
            }
        } else {
            when (clamped) {
                0 -> 0xEEEEEC
                1 -> 0xF7DDD4
                2 -> 0xF8C2B0
                3 -> 0xF9A286
                4 -> 0xFA825C
                5 -> 0xF86135
                6 -> 0xF53003
                7 -> 0xD02600
                else -> 0xA41C00
            }
        }
    }

    private fun displayHost(url: String): String =
        runCatching { URI.create(url).host?.takeIf { it.isNotBlank() } }.getOrNull() ?: url

    private fun formatCompact(n: Int): String = when {
        n >= 1_000_000 -> "%.1fM".format(n / 1_000_000.0)
        n >= 1_000 -> "%.1fk".format(n / 1_000.0)
        else -> formatWhole(n)
    }

    private fun formatWhole(n: Int): String = NumberFormat.getIntegerInstance(Locale.US).format(n)

    /**
     * Wraps a build title cleanly across at most two lines, breaking at spaces so parentheticals
     * like "(placeholder)" never split mid-word leaving a lone ")".
     */
    internal fun wrapTitleTwoLines(raw: String, maxCharsPerLine: Int = 22): List<String> {
        val text = raw.trim().replace(Regex("\\s+"), " ")
        if (text.length <= maxCharsPerLine) return listOf(text)
        val words = text.split(' ')
        if (words.size == 1) return listOf(text)

        val line1 = StringBuilder()
        var splitIdx = 0
        for (i in words.indices) {
            val w = words[i]
            val candidateLen = if (line1.isEmpty()) w.length else line1.length + 1 + w.length
            if (candidateLen <= maxCharsPerLine || line1.isEmpty()) {
                if (line1.isNotEmpty()) line1.append(' ')
                line1.append(w)
                splitIdx = i + 1
            } else {
                break
            }
        }
        if (splitIdx >= words.size) return listOf(line1.toString())
        val rest = words.subList(splitIdx, words.size).joinToString(" ")
        val line2 = if (rest.length <= maxCharsPerLine) rest else rest.take(maxCharsPerLine - 1).trimEnd() + "…"
        return listOf(line1.toString(), line2)
    }
}

/** Lightweight frame-build latency tracker for measuring overlay performance. */
class PanelPerfMetrics {
    private val samplesUs = LongArray(256)
    private var cursor = 0
    private var count = 0L
    @Volatile var lastBuildUs: Long = 0L
        private set
    @Volatile var maxBuildUs: Long = 0L
        private set

    inline fun measureBuild(block: () -> Unit) {
        val t0 = System.nanoTime()
        try {
            block()
        } finally {
            record((System.nanoTime() - t0) / 1_000L)
        }
    }

    @Synchronized
    fun record(us: Long) {
        lastBuildUs = us
        if (us > maxBuildUs) maxBuildUs = us
        samplesUs[cursor] = us
        cursor = (cursor + 1) % samplesUs.size
        count++
    }

    @Synchronized
    fun summary(): String {
        val n = count.coerceAtMost(samplesUs.size.toLong()).toInt()
        if (n == 0) return "no frames measured"
        val sorted = samplesUs.copyOfRange(0, n).also { it.sort() }
        val p50 = sorted[n / 2]
        val p95 = sorted[((n - 1) * 95) / 100]
        return "frames=$count p50=${p50}us p95=${p95}us max=${maxBuildUs}us"
    }
}

private class UiState {
    private val svc: ConnectorClientServices get() = OpenSchematicClientMod.services

    // Browse state
    var initialized = false
    var searchQuery = ""
    private var searchDebounceJob: Job? = null
    var scopeIndex = 0 // 0=Explore, 1=Mine, 2=Favorites
    var sort = "newest"
    var selectedTagPath: String? = null
    var page = 1
    var browseLoading = false
    var loadingMore = false
    var browseError: String? = null
    var items: List<Schematic> = emptyList()
    var browseViewportStart: Int = 0
    var meta: PaginationMeta = PaginationMeta()

    fun ensureIndexInView(index: Int) {
        if (index < 0) return
        val screenH = runCatching { Minecraft.getInstance().window.screenHeight }.getOrDefault(720)
        // Reserve room for full row height so the selected row never sits half-clipped at the bottom.
        val visibleRows = if (screenH >= 960) 7 else 4
        if (index < browseViewportStart) {
            browseViewportStart = index
        } else if (index >= browseViewportStart + visibleRows) {
            browseViewportStart = (index - visibleRows + 1).coerceAtLeast(0)
        }
    }
    var transferBanner: Pair<Boolean, String>? = null

    // Detail state
    var selected: Schematic? = null
    var detailBusy = false
    var detailStatus: Pair<Boolean, String>? = null
    private var editDraftForId: String? = null
    var editName = ""
    var editDesc = ""
    var editKind = ""
    var editVis = "public"

    // Upload state
    var uploadSources: List<ExportSource> = emptyList()
    var selectedSource: ExportSource? = null
    var uploadName = ""
    var uploadDesc = ""
    var uploadKind = ""
    var uploadTagsCsv = ""
    var uploadVis = "public"
    var uploading = false
    var uploadProgressValue = 0f
    var uploadProgressLabel = ""
    var uploadStatus: Pair<Boolean, String>? = null
    var lastUploaded: Schematic? = null

    // Account / Settings draft
    private var settingsSynced = false
    var tokenDraft = ""
    var baseUrlDraft = ""
    var trustAllDraft = false
    var accountNotice: Pair<Boolean, String>? = null

    // Cached tag tree (avoids rebuilding TreeItem hierarchy on every rendered frame)
    private var lastTagSource: List<TagInfo>? = null
    private var cachedTree: List<TreeItem> = emptyList()

    fun cachedTagTree(tags: List<TagInfo>): List<TreeItem> {
        if (lastTagSource === tags) return cachedTree
        val byParent = tags.groupBy { it.parentPath }
        fun build(parent: String?): List<TreeItem> =
            byParent[parent].orEmpty().map { t ->
                val children = build(t.path)
                TreeItem(
                    id = t.path,
                    label = t.name,
                    children = children,
                    badge = if (children.isNotEmpty()) children.size.toString() else null,
                )
            }
        cachedTree = build(null)
        lastTagSource = tags
        return cachedTree
    }

    fun ensureInitialLoad() {
        if (!initialized) {
            initialized = true
            loadBrowse(resetPage = true)
        }
    }

    fun ensureSettingsSynced() {
        if (!settingsSynced) syncSettingsDraft()
    }

    fun syncSettingsDraft() {
        settingsSynced = true
        baseUrlDraft = svc.config.baseUrl
        trustAllDraft = svc.config.trustAllCertificates
    }

    fun onSearchTyped(next: String) {
        if (next == searchQuery) return
        searchQuery = next
        searchDebounceJob?.cancel()
        searchDebounceJob = svc.ioScope.launch {
            delay(200L)
            svc.runOnClient { loadBrowse(resetPage = true) }
        }
    }

    fun loadBrowse(resetPage: Boolean) {
        searchDebounceJob?.cancel()
        if (resetPage) {
            page = 1
            browseViewportStart = 0
        }
        if ((scopeIndex == 1 || scopeIndex == 2) && !svc.isSignedIn) {
            items = emptyList()
            meta = PaginationMeta()
            browseError = null
            return
        }
        browseLoading = true
        loadingMore = false
        browseError = null
        val selectedPath = selectedTagPath
        val isKindFilter = selectedPath != null && '/' !in selectedPath
        val query = SchematicQuery(
            q = searchQuery.ifBlank { null },
            kind = if (isKindFilter) selectedPath else null,
            tag = if (!isKindFilter) selectedPath else null,
            mine = scopeIndex == 1,
            favorites = scopeIndex == 2,
            sort = sort,
            page = page,
            perPage = 24,
        )
        svc.ioScope.launch {
            val res = svc.api.listSchematics(query)
            svc.runOnClient {
                browseLoading = false
                when (res) {
                    is ApiResult.Success -> {
                        items = res.value.data
                        meta = res.value.meta
                        browseError = null
                    }
                    is ApiResult.Failure -> {
                        browseError = res.error.message
                    }
                }
            }
        }
    }

    fun loadNextPage() {
        if (loadingMore || browseLoading || !meta.hasNext) return
        loadingMore = true
        val nextPage = meta.currentPage + 1
        val selectedPath = selectedTagPath
        val isKindFilter = selectedPath != null && '/' !in selectedPath
        val query = SchematicQuery(
            q = searchQuery.ifBlank { null },
            kind = if (isKindFilter) selectedPath else null,
            tag = if (!isKindFilter) selectedPath else null,
            mine = scopeIndex == 1,
            favorites = scopeIndex == 2,
            sort = sort,
            page = nextPage,
            perPage = 24,
        )
        svc.ioScope.launch {
            val res = svc.api.listSchematics(query)
            svc.runOnClient {
                loadingMore = false
                when (res) {
                    is ApiResult.Success -> {
                        page = nextPage
                        val existingIds = items.mapTo(HashSet()) { it.id }
                        items = items + res.value.data.filter { it.id !in existingIds }
                        meta = res.value.meta
                        browseError = null
                    }
                    is ApiResult.Failure -> {
                        browseError = res.error.message
                    }
                }
            }
        }
    }

    fun selectSchematic(summary: Schematic) {
        selected = summary
        detailStatus = null
        editDraftForId = null
        svc.ioScope.launch {
            val res = svc.api.getSchematic(summary.id)
            svc.runOnClient {
                if (res is ApiResult.Success && selected?.id == summary.id) {
                    selected = res.value
                    svc.cache.putSchematic(res.value)
                }
            }
        }
    }

    fun selectSchematicById(id: String) {
        detailBusy = true
        detailStatus = null
        svc.ioScope.launch {
            val res = svc.api.getSchematic(id)
            svc.runOnClient {
                detailBusy = false
                when (res) {
                    is ApiResult.Success -> {
                        selected = res.value
                        editDraftForId = null
                    }
                    is ApiResult.Failure -> detailStatus = false to res.error.message
                }
            }
        }
    }

    fun triggerLoad(schematic: Schematic, destination: TargetDestination) {
        detailBusy = true
        detailStatus = true to "Downloading ${schematic.name}…"
        svc.downloadAndLoad(schematic.id, schematic.name, destinationOverride = destination) { ok, msg ->
            detailBusy = false
            detailStatus = ok to msg
            transferBanner = ok to msg
            if (ok) ClientCompat.chatSuccess(msg) else ClientCompat.chatError(msg)
        }
    }

    fun toggleFavorite(schematic: Schematic) {
        detailBusy = true
        svc.ioScope.launch {
            val res = if (schematic.favorited) svc.api.unfavorite(schematic.id) else svc.api.favorite(schematic.id)
            svc.runOnClient {
                detailBusy = false
                when (res) {
                    is ApiResult.Success -> {
                        val updated = schematic.copy(favorited = res.value.favorited, favorites = res.value.favorites)
                        selected = updated
                        items = items.map { if (it.id == updated.id) updated else it }
                    }
                    is ApiResult.Failure -> detailStatus = false to res.error.message
                }
            }
        }
    }

    fun syncEditDraftIfNeeded(s: Schematic) {
        if (editDraftForId == s.id) return
        editDraftForId = s.id
        editName = s.name
        editDesc = s.description.orEmpty()
        editKind = s.kind?.path.orEmpty()
        editVis = s.visibility
    }

    fun saveEdit(s: Schematic) {
        detailBusy = true
        val req = UpdateSchematicRequest(
            name = editName.trim(),
            kind = editKind.ifBlank { s.kind?.path ?: "building" },
            visibility = editVis,
            description = editDesc.trim().ifEmpty { null },
            tags = s.tags.map { it.path },
        )
        svc.ioScope.launch {
            val res = svc.api.updateSchematic(s.id, req)
            svc.runOnClient {
                detailBusy = false
                when (res) {
                    is ApiResult.Success -> {
                        selected = res.value
                        items = items.map { if (it.id == res.value.id) res.value else it }
                        detailStatus = true to "Saved changes."
                    }
                    is ApiResult.Failure -> detailStatus = false to res.error.message
                }
            }
        }
    }

    fun deleteSchematic(s: Schematic) {
        detailBusy = true
        svc.ioScope.launch {
            val res = svc.api.deleteSchematic(s.id)
            svc.runOnClient {
                detailBusy = false
                when (res) {
                    is ApiResult.Success -> {
                        items = items.filterNot { it.id == s.id }
                        if (selected?.id == s.id) selected = null
                        transferBanner = true to "Deleted \"${s.name}\"."
                    }
                    is ApiResult.Failure -> detailStatus = false to res.error.message
                }
            }
        }
    }

    fun refreshUploadSources() {
        uploadSources = svc.listExportSources()
        if (selectedSource == null && uploadSources.isNotEmpty()) {
            selectedSource = uploadSources.first()
            if (uploadName.isBlank()) uploadName = uploadSources.first().suggestedName
        }
        if (uploadKind.isBlank()) {
            uploadKind = svc.tags.firstOrNull { it.isKind }?.path ?: "building"
        }
    }

    fun resetUploadForm() {
        lastUploaded = null
        uploadName = ""
        uploadDesc = ""
        uploadTagsCsv = ""
        uploadStatus = null
        uploadProgressValue = 0f
        uploadProgressLabel = ""
        refreshUploadSources()
    }

    fun submitUpload() {
        val src = selectedSource ?: return
        val name = uploadName.trim()
        val kind = uploadKind.trim()
        if (name.isEmpty() || kind.isEmpty()) return

        uploading = true
        lastUploaded = null
        uploadStatus = null
        uploadProgressValue = 0.25f
        uploadProgressLabel = "Exporting ${src.label}…"
        val extraTags = uploadTagsCsv.split(',').map { it.trim() }.filter { it.isNotEmpty() }

        svc.exportAndUpload(
            source = src,
            name = name,
            kind = kind,
            description = uploadDesc.trim().ifEmpty { null },
            visibility = uploadVis,
            tags = extraTags,
            onProgress = { msg ->
                uploadProgressLabel = msg
                uploadProgressValue = if (msg.startsWith("Uploading")) 0.72f else 0.35f
            },
            onDone = { res ->
                uploading = false
                uploadProgressValue = 1f
                when (res) {
                    is ApiResult.Success -> {
                        lastUploaded = res.value
                        uploadStatus = null
                        loadBrowse(resetPage = true)
                        ClientCompat.chatSuccess(
                            "Uploaded \"${res.value.name}\".",
                            url = svc.api.schematicWebUrl(res.value.id),
                            linkLabel = "Open",
                        )
                    }
                    is ApiResult.Failure -> {
                        uploadStatus = false to res.error.message
                    }
                }
            },
        )
    }
}
