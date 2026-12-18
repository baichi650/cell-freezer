package com.freezer.mobile.data.repo

import com.freezer.mobile.core.ApiResult
import com.freezer.mobile.data.api.FreezerApi
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Chinese<->English for dynamic labels (folder / box / sample names).
 *
 * WHY A SERVER CALL: the web and desktop clients translate in the browser with a packaged ONNX
 * model, which a native Android app cannot run without adding ~136 MB to the APK. The server
 * runs that same model (see `translate_service.py`), so this repository is a thin client.
 *
 * WHAT IT DOES NOT DO: translate the app's own UI strings. Those are fixed text and belong in
 * resources, not in a model - sending them to an inference call would be slow and can mistranslate
 * a label the user relies on.
 *
 * Caching is in-memory and per-process: the same handful of folder and box names is rendered
 * constantly, and each miss is a full decoder run on the server.
 */
class TranslationRepository(private val api: FreezerApi) {

    private val mutex = Mutex()
    private val cache = LinkedHashMap<String, String>()
    /** Set once the server reports it has no model; stops retrying on every render. */
    @Volatile
    private var unavailable = false

    /** True when a previous call established the server cannot translate. */
    val isUnavailable: Boolean get() = unavailable

    /**
     * Translates [texts] towards [target] (`"en"` / `"zh"`).
     *
     * Returns a map of ORIGINAL -> translation. Anything already in the target language, or any
     * text the server declined to translate, is simply absent from the result: callers keep the
     * original string, which is the safe outcome for a label.
     */
    suspend fun translate(texts: List<String>, target: String): Map<String, String> {
        val wanted = texts.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (wanted.isEmpty()) return emptyMap()

        val resolved = HashMap<String, String>()
        val missing = ArrayList<String>()
        mutex.withLock {
            for (text in wanted) {
                val hit = cache[key(text, target)]
                if (hit != null) resolved[text] = hit else missing += text
            }
        }
        if (missing.isEmpty()) return resolved

        // `is ApiResult.Ok<*>` needs the star projection: `ApiResult.Ok` alone leaves the type
        // parameter uninferable, and `result.data` would then be `Any?`.
        when (val result = api.translate(missing, target)) {
            is ApiResult.Ok<*> -> {
                @Suppress("UNCHECKED_CAST")
                val response = result.data as com.freezer.mobile.data.api.TranslateResponse
                mutex.withLock {
                    response.results.forEachIndexed { index, dto ->
                        val source = missing.getOrNull(index) ?: return@forEachIndexed
                        if (dto.translated && dto.text.isNotBlank()) {
                            resolved[source] = dto.text
                            // Bounded: a long browsing session would otherwise grow this map
                            // without limit. 2000 labels is far more than a lab sees in a day.
                            if (cache.size >= MAX_ENTRIES) {
                                val oldest = cache.keys.take(MAX_ENTRIES / 4)
                                oldest.forEach { cache.remove(it) }
                            }
                            cache[key(source, target)] = dto.text
                        }
                    }
                }
                unavailable = false
            }

            is ApiResult.Err -> {
                // A 404/501/503 means the server has no translator; remember it so the UI can
                // say so once instead of failing on every list render.
                if (result.status == 404 || result.status == 501 || result.status == 503) {
                    unavailable = true
                }
            }
        }
        return resolved
    }

    /** Asks the server whether it can translate at all. */
    suspend fun status(): Boolean = when (val result = api.translateStatus()) {
        is ApiResult.Ok<*> -> ((result.data as com.freezer.mobile.data.api.TranslateStatusResponse).available).also { unavailable = !it }
        is ApiResult.Err -> false
    }

    suspend fun clearCache() {
        mutex.withLock { cache.clear() }
    }

    private fun key(text: String, target: String): String = "$target|$text"

    private companion object {
        const val MAX_ENTRIES = 2000
    }
}
