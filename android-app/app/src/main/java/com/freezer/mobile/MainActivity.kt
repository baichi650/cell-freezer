package com.freezer.mobile

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.SystemBarStyle
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.freezer.mobile.data.prefs.SettingsStore
import com.freezer.mobile.ui.AppNav
import com.freezer.mobile.ui.theme.FreezerTheme





class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val container = FreezerApp.container(this)
        setContent {
            AppRoot(container)
        }
    }
}

/**
 * Reads the user's appearance and transparency choices and hands them to
 * [FreezerTheme].
 *
 * The settings must be passed *into* the theme: `FreezerTheme` is what builds
 * [com.freezer.mobile.ui.theme.LocalGlassSettings], and that is the only thing the
 * glass surfaces read.
 */
@Composable
private fun AppRoot(container: AppContainer) {
    val transparency by container.settings.reduceTransparency
        .collectAsStateWithLifecycle(initialValue = null)
    val themeMode by container.settings.themeMode
        .collectAsStateWithLifecycle(initialValue = SettingsStore.THEME_SYSTEM)
    val contentPaddingDp by container.settings.contentPadding
        .collectAsStateWithLifecycle(initialValue = 0)
    // Language for DYNAMIC labels only (folder / box / sample names). The app's own strings are
    // not affected - see AppLanguage for why the two are separate.
    val languageSetting by container.settings.language
        .collectAsStateWithLifecycle(initialValue = SettingsStore.LANG_SYSTEM)
    val systemDark = isSystemInDarkTheme()

    // Explicit choice wins; "system" follows the platform.
    val isDark = when (themeMode) {
        SettingsStore.THEME_LIGHT -> false
        SettingsStore.THEME_DARK -> true
        else -> systemDark
    }
    val appLanguage = com.freezer.mobile.ui.theme.resolveLanguage(
        setting = languageSetting,
        deviceLanguageTag = java.util.Locale.getDefault().toLanguageTag(),
    )

    // Status/navigation bar icons must invert with the palette, otherwise they are
    // dark-on-dark after switching to 深色.
    val view = LocalView.current
    if (!view.isInEditMode) {
        SideEffect {
            val window = (view.context as android.app.Activity).window
            WindowCompat.getInsetsController(window, view).apply {
                isAppearanceLightStatusBars = !isDark
                isAppearanceLightNavigationBars = !isDark
            }
        }
    }

    FreezerTheme(darkTheme = isDark, reduceTransparency = transparency == true) {
        androidx.compose.runtime.CompositionLocalProvider(
            com.freezer.mobile.ui.theme.LocalContentPadding provides contentPaddingDp.dp,
            com.freezer.mobile.ui.theme.LocalAppLanguage provides appLanguage,
        ) {
            AppNav(container)
        }
    }
}
