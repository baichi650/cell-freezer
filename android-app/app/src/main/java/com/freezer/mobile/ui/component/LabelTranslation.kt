package com.freezer.mobile.ui.component

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import com.freezer.mobile.data.repo.TranslationRepository
import com.freezer.mobile.ui.theme.AppLanguage
import com.freezer.mobile.ui.theme.LocalAppLanguage
import com.freezer.mobile.ui.theme.needsTranslation

/**
 * Translates the dynamic labels a screen is about to render, in ONE batched request.
 *
 * WHY A HOOK rather than translating inside each `Text`: the label set of a screen is known up
 * front (the folders and boxes of the current view), so one call can cover all of them. Calling
 * per label would fire a request per row and make the list flicker as answers arrived at
 * different times.
 *
 * Returns a function: original -> display text. Anything not translated - because the language is
 * Chinese, the text is already English, the server has no model, or the request failed - comes
 * back unchanged, so a label can never disappear or turn into an empty string.
 */
@Composable
fun rememberTranslatedLabels(
    repository: TranslationRepository,
    labels: List<String>,
): (String) -> String {
    val language = LocalAppLanguage.current
    var translations by remember { mutableStateOf<Map<String, String>>(emptyMap()) }

    // `labels` is rebuilt on every recomposition, so key the effect on its CONTENT, not identity.
    val key = remember(labels) { labels.joinToString("\u0000") }

    LaunchedEffect(key, language) {
        if (!language.needsTranslation) {
            translations = emptyMap()
            return@LaunchedEffect
        }
        val wanted = labels.toList()
        if (wanted.isEmpty()) {
            translations = emptyMap()
            return@LaunchedEffect
        }
        translations = repository.translate(wanted, language.code)
    }

    return remember(translations) {
        { original: String -> translations[original] ?: original }
    }
}

/** Convenience for the common one-label case (a title, a breadcrumb). */
@Composable
fun rememberTranslatedLabel(
    repository: TranslationRepository,
    label: String,
): String {
    val translate = rememberTranslatedLabels(repository, listOf(label))
    return if (label.isBlank()) label else translate(label)
}
