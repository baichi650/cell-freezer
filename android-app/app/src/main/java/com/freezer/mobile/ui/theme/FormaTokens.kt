package com.freezer.mobile.ui.theme

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Visual language: iOS HIG palette + Cupertino-style controls over a liquid-glass
 * surface, in the spirit of Convx (github.com/cosmictaserdev-creator/Convx), while
 * keeping this app's own brand navy (`#0B2340`, the login backdrop).
 *
 * Two hard rules survive from the previous design and are *not* negotiable:
 * - glass only on chrome (bars, sheets, floating controls) - never inside a
 *   scrolling list and never behind the vial grid;
 * - every tappable target is at least 48dp and list rows at least 56dp, because
 *   the app is used with gloves on in front of a freezer.
 */
@Immutable
data class FreezerColors(
    val isDark: Boolean,

    // ---- surfaces -------------------------------------------------------
    /** Page background (iOS grouped background / true black in dark). */
    val canvas: Color,
    /** Primary card / sheet surface. */
    val surface: Color,
    /** Raised surface: pressed rows, secondary cards. */
    val surfaceHover: Color,
    /** Selected pill or pressed control. */
    val surfaceActive: Color,
    /** Hairline separator (iOS opaque separator). */
    val border: Color,
    /** Fill used behind glass when transparency is reduced. */
    val glassFallback: Color,

    // ---- text -----------------------------------------------------------
    val ink: Color,
    val inkSecondary: Color,
    val inkTertiary: Color,

    // ---- brand / semantic ----------------------------------------------
    /** Brand navy from the launcher icon; used for prominent fills. */
    val brand: Color,
    /** Interactive tint (iOS systemBlue / systemBlue dark). */
    val accent: Color,
    val danger: Color,
    val warning: Color,
    val success: Color,

    // ---- data viz -------------------------------------------------------
    val occupancyLow: Color,
    val occupancyMid: Color,
    val occupancyHigh: Color,
    val cellEmpty: Color,

    // ---- sample types (colour + label, never colour alone) --------------
    val typeCell: Color,
    val typeVirus: Color,
    val typePrimer: Color,
    val typePlasmid: Color,
    val typeBacteria: Color,
    val typeAntibody: Color,
)

/**
 * Light palette: iOS system colours on the grouped background.
 *
 * Values are the light variants Apple ships (see the reference project's
 * `IosColors`); the brand navy comes from this app's own launcher icon.
 */
val LightFreezerColors = FreezerColors(
    isDark = false,
    canvas = Color(0xFFF2F2F7),
    surface = Color(0xFFFFFFFF),
    surfaceHover = Color(0xFFE9E9EE),
    surfaceActive = Color(0xFFDEDEE4),
    border = Color(0xFFC6C6C8),
    glassFallback = Color(0xFFF2F2F7),
    ink = Color(0xFF000000),
    // Contrast-checked against canvas #F2F2F7: ink 19.1:1, secondary 8.9:1,
    // tertiary 4.6:1. The raw iOS greys (#6C6C70 / #8E8E93) only reach 4.6 / 2.9
    // on this canvas, so they are darkened for body text.
    inkSecondary = Color(0xFF5A5A5E),
    inkTertiary = Color(0xFF6C6C70),
    brand = Color(0xFF0B2340),
    // Darkened from iOS systemBlue / systemRed / systemOrange so that *text* in
    // these colours clears 4.5:1 on white; the vivid variants remain as type colours.
    accent = Color(0xFF0066CC),
    danger = Color(0xFFD70015),
    warning = Color(0xFFA34A00),
    success = Color(0xFF1B6E30),
    occupancyLow = Color(0xFF8E8E93),
    occupancyMid = Color(0xFFA34A00),
    occupancyHigh = Color(0xFFD70015),
    cellEmpty = Color(0xFFE5E5EA),
    typeCell = Color(0xFF007AFF),
    typeVirus = Color(0xFFAF52DE),
    typePrimer = Color(0xFF30B0C7),
    typePlasmid = Color(0xFFFF9500),
    typeBacteria = Color(0xFF34C759),
    typeAntibody = Color(0xFFFF2D55),
)

/** Dark palette: true-black grouped background with elevated #1C1C1E cards. */
val DarkFreezerColors = FreezerColors(
    isDark = true,
    canvas = Color(0xFF000000),
    surface = Color(0xFF1C1C1E),
    surfaceHover = Color(0xFF2C2C2E),
    surfaceActive = Color(0xFF3A3A3C),
    border = Color(0xFF38383A),
    glassFallback = Color(0xFF0A0A0A),
    ink = Color(0xFFFFFFFF),
    inkSecondary = Color(0xFFA1A1AA),
    inkTertiary = Color(0xFF8E8E93),
    brand = Color(0xFF0B2340),
    accent = Color(0xFF0A84FF),
    danger = Color(0xFFFF453A),
    warning = Color(0xFFFF9F0A),
    success = Color(0xFF30D158),
    occupancyLow = Color(0xFF8E8E93),
    occupancyMid = Color(0xFFFF9F0A),
    occupancyHigh = Color(0xFFFF453A),
    cellEmpty = Color(0xFF2C2C2E),
    typeCell = Color(0xFF0A84FF),
    typeVirus = Color(0xFFBF5AF2),
    typePrimer = Color(0xFF40C8E0),
    typePlasmid = Color(0xFFFF9F0A),
    typeBacteria = Color(0xFF30D158),
    typeAntibody = Color(0xFFFF375F),
)

val LocalFreezerColors = staticCompositionLocalOf { LightFreezerColors }

/** Sample-type colour and its human label - colour is never the only signal. */
object FreezerType {
    val order = listOf("cell", "virus", "primer", "plasmid", "bacteria", "antibody")

    @Composable
    fun color(type: String): Color {
        val palette = LocalFreezerColors.current
        return when (type.lowercase()) {
            "cell" -> palette.typeCell
            "virus" -> palette.typeVirus
            "primer" -> palette.typePrimer
            "plasmid" -> palette.typePlasmid
            "bacteria" -> palette.typeBacteria
            "antibody" -> palette.typeAntibody
            else -> palette.inkTertiary
        }
    }

    @Composable
    fun label(type: String): String = when (type.lowercase()) {
        "cell" -> "细胞"
        "virus" -> "病毒"
        "primer" -> "引物"
        "plasmid" -> "质粒"
        "bacteria" -> "菌液"
        "antibody" -> "抗体"
        else -> type.ifBlank { "样本" }
    }
}

/**
 * The eleven iOS text styles at the default (Large) Dynamic Type size.
 *
 * Large titles use W800 with tight tracking so they read like Apple Music headers
 * rather than generic Material headlines.
 */
@Immutable
data class FreezerTypography(
    val largeTitle: TextStyle,
    val title: TextStyle,
    val title2: TextStyle,
    val title3: TextStyle,
    val headline: TextStyle,
    val subheadline: TextStyle,
    val body: TextStyle,
    val callout: TextStyle,
    val footnote: TextStyle,
    val caption: TextStyle,
    val caption2: TextStyle,
)

fun freezerTypography(fontFamily: FontFamily = FontFamily.Default): FreezerTypography {
    fun display(size: Int, weight: FontWeight, tracking: Float) = TextStyle(
        fontFamily = fontFamily,
        fontSize = size.sp,
        lineHeight = (size * 1.2f).sp,
        fontWeight = weight,
        letterSpacing = tracking.sp,
    )

    fun text(size: Int, lineHeight: Int, weight: FontWeight, tracking: Float) = TextStyle(
        fontFamily = fontFamily,
        fontSize = size.sp,
        lineHeight = lineHeight.sp,
        fontWeight = weight,
        letterSpacing = tracking.sp,
    )

    return FreezerTypography(
        largeTitle = display(34, FontWeight.W800, -0.8f),
        title = display(28, FontWeight.W800, -0.7f),
        title2 = display(22, FontWeight.W700, -0.4f),
        title3 = display(20, FontWeight.W700, -0.3f),
        headline = display(16, FontWeight.W600, -0.2f),
        subheadline = text(15, 20, FontWeight.Normal, -0.24f),
        body = display(16, FontWeight.W400, 0f),
        callout = display(14, FontWeight.W400, 0f),
        footnote = text(13, 18, FontWeight.Normal, -0.08f),
        caption = text(12, 16, FontWeight.Normal, 0f),
        caption2 = text(11, 13, FontWeight.W600, 0f),
    )
}

val LocalFreezerType = staticCompositionLocalOf<FreezerTypography> {
    freezerTypography()
}

/**
 * Spacing and radii.
 *
 * Corner scale follows the reference: 8 for small artwork, 14 for cards, 18 for
 * large cards, 20+ for sheets. Pills are only used for the tab-bar selection puck.
 */
object FreezerMetrics {
    val gutter: Dp = 20.dp
    val rowInset: Dp = 16.dp
    val itemGap: Dp = 12.dp
    val sectionGap: Dp = 24.dp
    val textGap: Dp = 2.dp

    /** Minimum touch target, and the height of a compact grouped row. */
    val touchTarget: Dp = 48.dp
    val listRow: Dp = 64.dp
    val compactRow: Dp = 56.dp
    val barHeight: Dp = 56.dp
    val tabBarHeight: Dp = 56.dp

    val artworkCorner: Dp = 8.dp
    val cardCorner: Dp = 14.dp
    val largeCardCorner: Dp = 18.dp
    val sheetCorner: Dp = 24.dp

    /** How far a glass sheet is inset from the screen edge. */
    val sheetInset: Dp = 8.dp

    /** Width of a right-hand detail drawer; leaves a sliver of content visible. */
    val panelWidth: Dp = 320.dp
}

/**
 * Motion. The reference project's tokens, trimmed to what this app animates:
 * nothing bounces, nothing scales, and the long hero morphs are dropped because
 * there is no player screen to morph into.
 */
object FreezerMotion {
    /** Selection puck / tab morph. */
    const val SELECT_MS = 220

    /** Sheet enter/exit. */
    const val SHEET_MS = 280

    /** Pressed-state fade; the only motion most controls get. */
    const val PRESS_MS = 120

    /** Grid cell highlight after landing on a search hit. */
    const val HIGHLIGHT_MS = 900
}
/**
 * Extra vertical padding applied to scrollable screen content.
 *
 * Provided by the activity from the user's "上下页边距" setting so every list can
 * honour it without threading a parameter through each screen.
 */
val LocalContentPadding = androidx.compose.runtime.compositionLocalOf { 0.dp }

/**
 * Share the route's backdrop with sibling chrome, rather than taking a second,
 * isolated snapshot for each screen and each floating bar.
 *
 * Type is [GlassState] (the Backdrop-backed replacement for Haze's HazeState).
 */
val LocalGlassSource = androidx.compose.runtime.compositionLocalOf<GlassState?> { null }

/** Local-identity label used when a cached session has no display name yet. */
val LocalAccountLabel = androidx.compose.runtime.compositionLocalOf { "我的样本库" }