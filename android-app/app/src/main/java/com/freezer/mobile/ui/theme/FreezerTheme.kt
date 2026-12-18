package com.freezer.mobile.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color

/**
 * Applies the iOS-derived palette, the Cupertino type scale and the glass settings.
 *
 * Dark mode follows the system. `reduceTransparency` is threaded in from the
 * activity (which reads the user's setting) so every glass surface can fall back
 * to an opaque fill; passing it as a parameter here is what actually reaches
 * [GlassSettings], rather than a CompositionLocal nobody reads.
 *
 * A Material [androidx.compose.material3.ColorScheme] is supplied as well. Without
 * it every Material component (bottom sheets, dialogs, switches) keeps the library's
 * default *light* scheme even in dark mode, which produces white-on-white text in
 * sheets. That was a real defect, not a cosmetic one.
 */
@Composable
fun FreezerTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    reduceTransparency: Boolean = false,
    content: @Composable () -> Unit,
) {
    val colors = if (darkTheme) DarkFreezerColors else LightFreezerColors
    val typography = LocalFreezerType.current
    val highContrast = Glass.systemHighContrast()

    val materialType = remember(typography) {
        Typography(
            displaySmall = typography.title,
            headlineSmall = typography.title2,
            titleLarge = typography.title3,
            titleMedium = typography.headline,
            titleSmall = typography.subheadline,
            bodyLarge = typography.body,
            bodyMedium = typography.callout,
            bodySmall = typography.footnote,
            labelLarge = typography.headline,
            labelMedium = typography.caption,
            labelSmall = typography.caption2,
        )
    }

    val colorScheme = remember(darkTheme, colors) {
        if (darkTheme) {
            darkColorScheme(
                primary = colors.accent,
                onPrimary = Color.White,
                background = colors.canvas,
                onBackground = colors.ink,
                surface = colors.surface,
                onSurface = colors.ink,
                surfaceVariant = colors.surfaceHover,
                onSurfaceVariant = colors.inkSecondary,
                outline = colors.border,
                error = colors.danger,
                onError = Color.White,
            )
        } else {
            lightColorScheme(
                primary = colors.accent,
                onPrimary = Color.White,
                background = colors.canvas,
                onBackground = colors.ink,
                surface = colors.surface,
                onSurface = colors.ink,
                surfaceVariant = colors.surfaceHover,
                onSurfaceVariant = colors.inkSecondary,
                outline = colors.border,
                error = colors.danger,
                onError = Color.White,
            )
        }
    }

    CompositionLocalProvider(
        LocalFreezerColors provides colors,
        LocalGlassSettings provides GlassSettings(
            // High-contrast text also forces opaque chrome: transparent panels over
            // busy content are the main readability risk.
            reduced = reduceTransparency || highContrast,
            highContrast = highContrast,
        ),
    ) {
        MaterialTheme(
            typography = materialType,
            colorScheme = colorScheme,
            content = content,
        )
    }
}
