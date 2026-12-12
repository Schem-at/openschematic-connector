package org.openschematic.connector.core.ui

/**
 * Exact design tokens copied from openschematic.org (`resources/css/theme.css` and
 * `resources/js/lib/schematics.ts`) so the in-game UI and chat output share one identity.
 */
object OpenSchematicPalette {

    // ---- Dark theme tokens (`[data-theme='dark']`)
    const val DARK_PAGE = "#0a0a0a"
    const val DARK_SURFACE = "#161615"
    const val DARK_SURFACE_MUTED = "#1f1f1d"
    const val DARK_SURFACE_STRONG = "#2a2a27"
    const val DARK_INK = "#ededec"
    const val DARK_MUTED = "#a1a09a"
    const val DARK_FAINT = "#8a8983"
    const val DARK_HAIRLINE = "#2a2a27"
    const val DARK_HAIRLINE_STRONG = "#3e3e3a"
    const val DARK_ACCENT = "#ff4d26"
    const val DARK_ACCENT_SOLID = "#e02c00"
    const val DARK_ACCENT_INK = "#ff6a4d"
    const val DARK_ACCENT_SOFT = "#2a120c"
    const val DARK_POSITIVE = "#6fcf9a"
    const val DARK_NEGATIVE = "#ff7b6b"
    const val DARK_STAGE_RGB = 0x161615

    // ---- Light theme tokens (`@theme static`)
    const val LIGHT_PAGE = "#fdfdfc"
    const val LIGHT_SURFACE = "#ffffff"
    const val LIGHT_SURFACE_MUTED = "#f7f7f5"
    const val LIGHT_SURFACE_STRONG = "#eeeeec"
    const val LIGHT_INK = "#1b1b18"
    const val LIGHT_MUTED = "#5f5e5b"
    const val LIGHT_FAINT = "#706f6c"
    const val LIGHT_HAIRLINE = "#e3e3e0"
    const val LIGHT_HAIRLINE_STRONG = "#cfcfca"
    const val LIGHT_ACCENT = "#f53003"
    const val LIGHT_ACCENT_SOLID = "#e02c00"
    const val LIGHT_ACCENT_INK = "#c92a05"
    const val LIGHT_ACCENT_SOFT = "#fff1ec"
    const val LIGHT_POSITIVE = "#1a6e44"
    const val LIGHT_NEGATIVE = "#b42318"
    const val LIGHT_STAGE_RGB = 0xF7F7F5

    // ---- Supporting data series (`data-1` .. `data-6`)
    val DATA_DARK = listOf("#ff4d26", "#f8b803", "#f0acb8", "#a1a09a", "#ff9e85", "#75746e")
    val DATA_LIGHT = listOf("#f53003", "#f0a800", "#ee9aab", "#706f6c", "#ff9e85", "#cfcfca")

    // ---- Chat RGB colors (used by Paper/Spigot & Fabric commands)
    const val CHAT_ACCENT_RGB = 0xFF4D26
    const val CHAT_INK_RGB = 0xEDEDEC
    const val CHAT_MUTED_RGB = 0xA1A09A
    const val CHAT_FAINT_RGB = 0x8A8983
    const val CHAT_POSITIVE_RGB = 0x6FCF9A
    const val CHAT_NEGATIVE_RGB = 0xFF7B6B
    const val CHAT_WARN_RGB = 0xF8B803

    /**
     * Exact site kind-to-data-colour mapping from `resources/js/lib/schematics.ts`:
     * redstone -> data-1, farm -> data-2, building -> data-3, terrain -> data-4,
     * decoration -> data-5, storage -> data-6, fallback -> data-4.
     */
    fun kindColor(kindPath: String?, dark: Boolean): String {
        val series = if (dark) DATA_DARK else DATA_LIGHT
        val normalized = kindPath?.trim()?.lowercase()?.substringBefore('/') ?: ""
        val idx = when (normalized) {
            "redstone" -> 0
            "farm", "farms" -> 1
            "building", "buildings", "build", "builds" -> 2
            "terrain" -> 3
            "decoration", "decorations" -> 4
            "storage" -> 5
            else -> 3 // data-4 neutral fallback, matching site
        }
        return series[idx]
    }

    fun dataSeries(dark: Boolean): List<String> = if (dark) DATA_DARK else DATA_LIGHT

    fun stageRgb(dark: Boolean): Int = if (dark) DARK_STAGE_RGB else LIGHT_STAGE_RGB
}
