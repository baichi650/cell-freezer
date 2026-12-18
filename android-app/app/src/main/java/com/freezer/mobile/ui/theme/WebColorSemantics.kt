package com.freezer.mobile.ui.theme

import androidx.compose.ui.graphics.Color
import kotlin.math.roundToInt

/**
 * Colour semantics copied VERBATIM from the web client
 * (`deploy-package/freezer-mobile.html`), so a folder or container reads the same on the
 * phone as it does on the web.
 *
 * Two independent scales:
 *
 *  * FOLDERS are coloured by their TOP-LEVEL ancestor's index into a fixed 16-colour
 *    palette (`getFolderColor`). Every descendant inherits its root's hue, so a whole
 *    branch is visually one group.
 *  * CONTAINERS are coloured by OCCUPANCY (`getStatusColor`): empty is grey, then green
 *    -> yellow as the box fills, and red at 100%.
 *
 * Keeping these in one place stops the app from inventing a third palette.
 */
object WebColorSemantics {

    /**
     * `getFolderColor` palette, in order. Index = position of the folder among the ROOT
     * folders (`childrenMap[null]`), i.e. the top-level ancestors only.
     */
    private val folderPalette = listOf(
        Color(0xFF2F80ED), Color(0xFF27AE60), Color(0xFFF2994A), Color(0xFF9B51E0),
        Color(0xFFEB5757), Color(0xFF00A3A3), Color(0xFF7A5C2E), Color(0xFF5661B3),
        Color(0xFF16A085), Color(0xFFB7791F), Color(0xFFD63384), Color(0xFF4B5563),
        Color(0xFF0EA5E9), Color(0xFF84A98C), Color(0xFFC05621), Color(0xFF6D28D9),
    )

    /** `#69c0ff` — used by the web client when there is no folder (all / unknown). */
    val FolderFallback = Color(0xFF69C0FF)

    /** `#84a98c` — the special "default" location. */
    val DefaultFolder = Color(0xFF84A98C)

    /**
     * Folder colour for [folderId].
     *
     * Mirrors the web rule exactly: the colour comes from the folder's ROOT ancestor
     * position in [rootOrder], not from the folder itself. A folder whose chain is
     * broken falls back to [FolderFallback] instead of guessing.
     */
    fun folderColor(
        folderId: String?,
        rootOrder: List<String>,
        parentOf: (String) -> String?,
        isDefault: Boolean = false,
    ): Color {
        if (folderId.isNullOrBlank() || folderId == "all") return FolderFallback
        if (isDefault || folderId == "default") return DefaultFolder

        val root = topAncestorOf(folderId, parentOf) ?: return FolderFallback
        val index = rootOrder.indexOf(root)
        if (index < 0) return FolderFallback
        return folderPalette[index % folderPalette.size]
    }

    /**
     * Folder colour for a ROOT-ancestor index, for callers that already resolved the index
     * (e.g. the mapper, which has the folder tree at hand). The palette wraps past 16.
     */
    fun folderPaletteColor(rootIndex: Int): Color =
        if (rootIndex < 0) FolderFallback else folderPalette[rootIndex % folderPalette.size]

    /** Walks up to the root, guarding against a `parentId` cycle. */
    private fun topAncestorOf(folderId: String, parentOf: (String) -> String?): String? {
        var current = folderId
        var last: String? = null
        val guard = HashSet<String>()
        while (guard.add(current)) {
            last = current
            val parent = parentOf(current)?.takeIf { it.isNotBlank() } ?: break
            current = parent
        }
        return last
    }

    /**
     * Container colour for [percent] used capacity (0..100), matching `getStatusColor`:
     *
     * ```
     * pct <= 0        -> #d4d4d4
     * pct >= 100      -> #ef4444
     * pct < 50        -> hsl(140 - pct/50*90, 60%, 45%)   // green -> yellow-green
     * otherwise       -> hsl(50 - (pct-50)/49*20, 65%, 50%)
     * ```
     *
     * The hue is interpolated exactly as in the web client; the HSL values are converted
     * to sRGB here because Compose has no HSL constructor.
     */
    fun occupancyColor(percent: Int): Color {
        val pct = percent.coerceIn(0, 100)
        return when {
            pct <= 0 -> Color(0xFFD4D4D4)
            pct >= 100 -> Color(0xFFEF4444)
            pct < 50 -> hsl(hue = 140f - (pct / 50f) * 90f, saturation = 0.60f, lightness = 0.45f)
            else -> hsl(hue = 50f - ((pct - 50f) / 49f) * 20f, saturation = 0.65f, lightness = 0.50f)
        }
    }

    /**
     * Text colour for a container card, matching `getFridgeBoxCardTextColor`.
     */
    fun occupancyTextColor(percent: Int): Color {
        val pct = percent.coerceIn(0, 100)
        return when {
            pct >= 100 -> Color(0xFF7F1D1D)
            pct >= 50 -> Color(0xFF78350F)
            pct > 0 -> Color(0xFF14532D)
            else -> Color(0xFF334155)
        }
    }

    /** Occupancy percent, mirroring `getFridgeBoxCardStats` (capacity floored at 1). */
    fun usagePercent(used: Int, capacity: Int): Int {
        val cap = capacity.coerceAtLeast(1)
        val raw = (used.toFloat() / cap) * 100f
        return raw.roundToInt().coerceIn(0, 100)
    }

    // ---------------------------------------------------------------- temperature

    /** `getFridgeTemperatureTheme` keys: deep / frost / zero / fresh. */
    fun temperatureTheme(tempC: Int): String = when {
        tempC <= -40 -> "deep"
        tempC < 0 -> "frost"
        tempC == 0 -> "zero"
        else -> "fresh"
    }

    /**
     * Zone accent for [tempC], mirroring `getFridgeTemperatureAccent`:
     *
     * ```
     * <= -40  deep  #4c6a9c   (dark: #8fb0d8)
     * < 0     frost #6b8cae   (dark: #9dbfe0)
     * == 0    zero  #0f7b6b   (dark: #4fd1a5)
     * else    fresh #59a14f   (dark: #86c98a)
     * ```
     *
     * The dark variants exist because the light accents are tuned for a white card; on the
     * true-black canvas they fall below a readable contrast, exactly like the web client's
     * dark theme. Unknown values fall back to the web's neutral `#64748b`.
     */
    fun temperatureAccent(tempC: Int, dark: Boolean = false): Color =
        when (temperatureTheme(tempC)) {
            "deep" -> if (dark) Color(0xFF8FB0D8) else Color(0xFF4C6A9C)
            "frost" -> if (dark) Color(0xFF9DBFE0) else Color(0xFF6B8CAE)
            "zero" -> if (dark) Color(0xFF4FD1A5) else Color(0xFF0F7B6B)
            else -> if (dark) Color(0xFF86C98A) else Color(0xFF59A14F)
        }

    /** `|| '#64748b'` fallback in `getFridgeTemperatureAccent`. */
    val NeutralTemperatureAccent = Color(0xFF64748B)

    /** `hsl()` -> sRGB, as CSS computes it. */
    private fun hsl(hue: Float, saturation: Float, lightness: Float): Color {
        val h = ((hue % 360f) + 360f) % 360f / 360f
        val s = saturation.coerceIn(0f, 1f)
        val l = lightness.coerceIn(0f, 1f)

        if (s == 0f) return Color(red = l, green = l, blue = l)

        val q = if (l < 0.5f) l * (1f + s) else l + s - l * s
        val p = 2f * l - q
        return Color(
            red = hueToRgb(p, q, h + 1f / 3f),
            green = hueToRgb(p, q, h),
            blue = hueToRgb(p, q, h - 1f / 3f),
        )
    }

    private fun hueToRgb(p: Float, q: Float, tIn: Float): Float {
        var t = tIn
        if (t < 0f) t += 1f
        if (t > 1f) t -= 1f
        return when {
            t < 1f / 6f -> p + (q - p) * 6f * t
            t < 1f / 2f -> q
            t < 2f / 3f -> p + (q - p) * (2f / 3f - t) * 6f
            else -> p
        }
    }
}
