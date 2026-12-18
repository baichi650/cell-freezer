package com.freezer.mobile.ui.theme

import android.provider.Settings
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.kyant.backdrop.backdrops.LayerBackdrop
import com.kyant.backdrop.backdrops.layerBackdrop
import com.kyant.backdrop.backdrops.rememberLayerBackdrop
import com.kyant.backdrop.drawBackdrop
import com.kyant.backdrop.effects.blur
import com.kyant.backdrop.effects.colorControls
import com.kyant.backdrop.effects.lens
import com.kyant.backdrop.highlight.Highlight
import com.kyant.backdrop.highlight.HighlightStyle
import com.kyant.backdrop.shadow.InnerShadow
import com.kyant.backdrop.shadow.Shadow

/**
 * Liquid glass for the native client, built on
 * [Backdrop](https://github.com/Kyant0/AndroidLiquidGlass).
 *
 * This file is a deliberate port of the working reference in `glass-demo/` (itself a
 * copy of the library's own `catalog/components`): the same layer arrangement, the same
 * effect order and the same magnitudes. Earlier revisions drifted from that reference
 * by inventing fallbacks and probes; every one of them made the panes look like flat
 * grey plastic, so the rule now is *match the reference first*.
 *
 * Layering (the one thing that must never change):
 *
 *     Box(root)
 *     ├── Box(content).layerBackdrop(layer)   <- records the backdrop
 *     │     └── scrolling content             <- what the glass refracts
 *     ├── glass top bar                       <- SIBLING, draws with drawBackdrop
 *     └── glass bottom bar                    <- SIBLING
 *
 * A glass pane inside the recorded subtree samples a layer containing itself; Skia does
 * not detect the cycle, builds a frame graph that recurses, and RenderThread dies with
 * SIGSEGV. That is why the panes are siblings and why `liquidGlass` takes `selfNested`.
 */

/** Material parameters. Values mirror the reference components. */
@Immutable
data class LiquidGlassMaterial(
    val tint: Color,
    val blurRadius: Dp = 2.dp,
    val highlightAlpha: Float = 0.5f,
    val shadowAlpha: Float = 0.16f,
    val elevation: Dp = 6.dp,
    /** Refraction depth at the pane edge. 0 disables the lens shader. */
    val refractionHeight: Dp = 12.dp,
    /** How far edge samples are displaced, i.e. how strongly content bends. */
    val refractionAmount: Dp = 24.dp,
    /**
     * Chromatic dispersion: the lens splits R/G/B by slightly different refraction amounts, so
     * the pane's edge gets the faint rainbow fringe that makes glass read as glass. It costs
     * one extra shader sample per pixel, so it is opted into per material rather than being on
     * everywhere by accident.
     */
    val chromaticAberration: Boolean = false,
) {
    /** Opacity used only when a real backdrop cannot be sampled (inset/nested panes). */
    val fallbackAlpha: Float get() = 0.28f
}

object LiquidGlassMaterials {
    private val ice = Color(0xFFE5F4FC)
    private val midnight = Color(0xFF294655)

    private fun tint(base: Color, dark: Boolean): Color =
        lerp(base, if (dark) midnight else ice, if (dark) 0.68f else 0.82f)

    /** Compact top chrome. */
    fun bar(base: Color, isDark: Boolean) = LiquidGlassMaterial(
        tint = tint(base, isDark).copy(alpha = if (isDark) 0.10f else 0.06f),
        blurRadius = 2.dp,
        highlightAlpha = 0.55f,
        shadowAlpha = if (isDark) 0.30f else 0.08f,
        elevation = 4.dp,
        refractionHeight = 12.dp,
        refractionAmount = 24.dp,
        chromaticAberration = true,
    )

    /** Floating navigation and primary docked actions. */
    fun floating(base: Color, isDark: Boolean) = LiquidGlassMaterial(
        tint = tint(base, isDark).copy(alpha = if (isDark) 0.14f else 0.08f),
        blurRadius = 3.dp,
        highlightAlpha = 0.62f,
        shadowAlpha = if (isDark) 0.36f else 0.12f,
        elevation = 10.dp,
        refractionHeight = 14.dp,
        refractionAmount = 28.dp,
        chromaticAberration = true,
    )

    /** Login panel and the position drawer. */
    fun panel(base: Color, isDark: Boolean) = LiquidGlassMaterial(
        // Busier background, so a little more tint keeps text legible.
        tint = tint(base, isDark).copy(alpha = if (isDark) 0.30f else 0.20f),
        blurRadius = 4.dp,
        highlightAlpha = 0.50f,
        shadowAlpha = if (isDark) 0.34f else 0.14f,
        elevation = 12.dp,
        refractionHeight = 16.dp,
        refractionAmount = 32.dp,
        chromaticAberration = true,
    )
}

/**
 * Handle for one recorded backdrop layer.
 *
 * Plain wrapper around Backdrop's [LayerBackdrop] so call sites can keep threading a
 * single object through `LocalGlassSource` without depending on the library type.
 */
@Immutable
class GlassState internal constructor(internal val layer: LayerBackdrop)

/** Remember a new glass state. */
@Composable
fun rememberGlassState(): GlassState {
    val layer = rememberLayerBackdrop()
    return remember(layer) { GlassState(layer) }
}

/** Marks this subtree as the backdrop source (records its content). */
fun Modifier.glassSource(state: GlassState): Modifier = this.layerBackdrop(state.layer)

/**
 * `Box` that records [state]'s backdrop. Identical to the reference's plain
 * `Box(Modifier.layerBackdrop(...))` - no extra wrapper.
 */
@Composable
fun GlassSourceBox(
    state: GlassState,
    modifier: Modifier = Modifier,
    content: @Composable androidx.compose.foundation.layout.BoxScope.() -> Unit,
) {
    Box(modifier = modifier.layerBackdrop(state.layer), content = content)
}

/** Publishes [state] into [LocalGlassSource] for sibling chrome. */
@Composable
fun GlassSourceContainer(state: GlassState, content: @Composable () -> Unit) {
    androidx.compose.runtime.CompositionLocalProvider(LocalGlassSource provides state) {
        GlassSourceBox(state = state) { content() }
    }
}

object Glass {
    /** The hidden platform setting is deliberately read by its documented name. */
    @Composable
    fun systemHighContrast(): Boolean {
        val context = androidx.compose.ui.platform.LocalContext.current
        return remember(context) {
            runCatching {
                Settings.Secure.getInt(context.contentResolver, "high_text_contrast_enabled", 0) == 1
            }.getOrDefault(false)
        }
    }

    @Composable
    fun SourceContainer(state: GlassState, content: @Composable () -> Unit) {
        GlassSourceBox(state = state) { content() }
    }
}

@Immutable
data class GlassSettings(
    val reduced: Boolean = false,
    val highContrast: Boolean = false,
)

val LocalGlassSettings = compositionLocalOf { GlassSettings() }

/**
 * A glass pane.
 *
 * Port of the reference implementation:
 *
 *     effects = { colorControls(saturation = 1.5f); blur(2.dp); lens(12.dp, 24.dp) }
 *     highlight = Highlight.Ambient
 *     shadow = Shadow.Default
 *     innerShadow = InnerShadow.Default
 *
 * `colorControls(saturation = 1.5f)` is the library's `vibrancy()`: it is what stops a
 * blurred light background from averaging to flat grey. It is applied to the backdrop
 * (not painted on top), which is why the pane stays translucent.
 *
 * Not `@Composable`: a composable Modifier factory is re-created on every
 * recomposition, which drops node identity mid-gesture and made the UI look frozen.
 */
fun Modifier.liquidGlass(
    state: GlassState,
    shape: Shape,
    material: LiquidGlassMaterial,
    reduced: Boolean = false,
    selfNested: Boolean = false,
    fallbackColor: Color,
    fallbackBorder: Color,
): Modifier {
    // Opaque fallbacks only where a backdrop genuinely cannot be sampled:
    //  * "reduce transparency" is an accessibility contract;
    //  * a pane inside its own recorded layer would recurse and crash.
    if (reduced || selfNested) {
        return this
            .background(fallbackColor, shape)
            .border(1.dp, fallbackBorder, shape)
    }

    return this
        .drawBackdrop(
            backdrop = state.layer,
            shape = { shape },
            effects = {
                colorControls(saturation = 1.5f)
                blur(material.blurRadius.toPx())
                if (material.refractionHeight > 0.dp && BackdropSupport.refractionAvailable) {
                    lens(
                        refractionHeight = material.refractionHeight.toPx(),
                        refractionAmount = material.refractionAmount.toPx(),
                        depthEffect = true,
                        chromaticAberration = material.chromaticAberration,
                    )
                }
            },
            highlight = {
                if (material.highlightAlpha != 0.55f) {
                    Highlight(alpha = material.highlightAlpha, style = HighlightStyle.Ambient)
                } else {
                    Highlight.Ambient
                }
            },
            shadow = { Shadow.Default },
            innerShadow = { InnerShadow.Default },
        )
        .then(
            // DISPERSION RIM.
            //
            // `lens(chromaticAberration = true)` does split R/G/B - the library then swaps in
            // its `RefractionWithDispersion` shader - but the split is only visible where the
            // backdrop behind the pane edge has colour detail. Every pane in this app floats
            // over a flat paper/navy canvas, so the shader disperses and nobody can see it.
            // This hairline makes the dispersion readable on any background: the same four
            // spectral stops the shader produces, swept around the rim at low alpha.
            if (material.chromaticAberration) {
                Modifier.border(width = 1.dp, brush = dispersionRim(), shape = shape)
            } else {
                Modifier
            },
        )
}

/** Spectral sweep for the dispersion rim: cyan -> magenta -> amber -> cyan. */
private fun dispersionRim(): Brush = Brush.sweepGradient(
    0.0f to Color(0x3367E8FF),
    0.28f to Color(0x33B388FF),
    0.5f to Color(0x33FF8AD8),
    0.74f to Color(0x33FFC86B),
    1.0f to Color(0x3367E8FF),
)
