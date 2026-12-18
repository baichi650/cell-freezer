package com.freezer.mobile.ui.theme

import androidx.compose.runtime.compositionLocalOf
import com.freezer.mobile.data.prefs.SettingsStore
import java.util.Locale

/**
 * Display language for dynamic labels (folder / box / sample names).
 *
 * SCOPE: this is NOT an Android resource-locale switch. The app's own UI strings stay as they
 * are; what changes is the language used for the USER's data - names typed in Chinese can be
 * shown in English, translated by the server's ONNX model (the same one the web/desktop clients
 * load in the browser).
 *
 * Kept separate from `androidx.compose.ui.text.intl.Locale` on purpose: that one follows the
 * device and cannot express "translate my data but keep the UI in Chinese".
 */
enum class AppLanguage(val code: String) {
    ZH("zh"),
    EN("en"),
    ;

    companion object {
        fun fromCode(code: String): AppLanguage =
            entries.firstOrNull { it.code == code } ?: ZH
    }
}

/**
 * Resolves the stored preference against the device locale.
 *
 * `"system"` means "follow the phone": a phone set to English shows translated names, a phone
 * set to Chinese shows the originals. Any other stored value is an explicit choice.
 */
fun resolveLanguage(setting: String, deviceLanguageTag: String): AppLanguage {
    return when (setting) {
        SettingsStore.LANG_ZH -> AppLanguage.ZH
        SettingsStore.LANG_EN -> AppLanguage.EN
        else -> {
            val tag = deviceLanguageTag.lowercase(Locale.ROOT)
            if (tag.startsWith("en")) AppLanguage.EN else AppLanguage.ZH
        }
    }
}

/** The language dynamic labels should be shown in. Provided once, at the app root. */
val LocalAppLanguage = compositionLocalOf { AppLanguage.ZH }

/**
 * True when dynamic labels need translating at all.
 *
 * Only zh->en is packaged (the model is opus-mt-zh-en), so there is nothing to do when the
 * target is Chinese - the originals are already right.
 */
val AppLanguage.needsTranslation: Boolean get() = this == AppLanguage.EN
