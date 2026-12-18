package com.freezer.mobile.ui.screen.search

import androidx.lifecycle.viewModelScope
import com.freezer.mobile.AppContainer
import com.freezer.mobile.core.ApiResult
import com.freezer.mobile.core.ErrorKind
import com.freezer.mobile.ui.BaseViewModel
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class SearchResultItem(
    val boxId: String,
    val boxName: String,
    val folderName: String,
    val pos: String,
    val name: String,
    val type: String,
    val hasAttachments: Boolean,
)

data class SearchUiState(
    val query: String = "",
    val searching: Boolean = false,
    val results: List<SearchResultItem> = emptyList(),
    val offline: Boolean = false,
    val searched: Boolean = false,
)

/**
 * Search: `/api/search` when online (whole library), Room index when offline.
 *
 * Both paths use the same whole-keyword, case-insensitive substring semantics the
 * server uses, so the result sets stay comparable (§4.2).
 */
class SearchViewModel(container: AppContainer) : BaseViewModel(container) {

    private val _state = MutableStateFlow(SearchUiState())
    val state: StateFlow<SearchUiState> = _state.asStateFlow()

    private var debounceJob: Job? = null

    fun onQueryChanged(value: String) {
        _state.update { it.copy(query = value) }
        debounceJob?.cancel()
        if (value.trim().length < MIN_QUERY) {
            _state.update { it.copy(results = emptyList(), searched = false) }
            return
        }
        debounceJob = viewModelScope.launch(guard) {
            delay(DEBOUNCE_MS)
            runSearch(value.trim())
        }
    }

    private suspend fun runSearch(keyword: String) {
        _state.update { it.copy(searching = true) }
        // No database yet (cold-start restore still running): online search still
        // works, local fallback simply yields nothing.
        val catalog = container.databaseOrNull()?.let { container.catalog() }
        when (val result = container.api.search(keyword)) {
            is ApiResult.Ok -> {
                val items = result.data.items.map {
                    SearchResultItem(
                        boxId = it.boxId,
                        boxName = it.boxName,
                        folderName = it.folderName,
                        pos = it.pos,
                        name = it.name,
                        type = it.type,
                        hasAttachments = it.hasAttachments,
                    )
                }
                _state.update {
                    it.copy(
                        searching = false,
                        results = sortResults(items, keyword),
                        offline = false,
                        searched = true,
                    )
                }
            }

            is ApiResult.Err -> {
                if (result.kind == ErrorKind.UNAUTHORIZED) {
                    handleUnauthorized()
                    return
                }
                // Offline: fall back to the local Room index.
                val local = catalog?.searchLocal(keyword).orEmpty().map { row ->
                    SearchResultItem(
                        boxId = row.boxId,
                        boxName = row.boxName,
                        folderName = row.folderName,
                        pos = row.pos,
                        name = row.name,
                        type = row.type,
                        hasAttachments = row.hasAttachments,
                    )
                }
                _state.update {
                    it.copy(
                        searching = false,
                        results = sortResults(local, keyword),
                        offline = true,
                        searched = true,
                    )
                }
            }
        }
    }

    /**
     * The server returns hits in scan order; the client re-sorts the ≤200 rows:
     * exact name, then name prefix, then everything else, ties by box name.
     */
    private fun sortResults(items: List<SearchResultItem>, keyword: String): List<SearchResultItem> {
        val needle = keyword.lowercase()
        return items.sortedWith(
            compareBy(
                { item ->
                    val name = item.name.lowercase()
                    when {
                        name == needle -> 0
                        name.startsWith(needle) -> 1
                        else -> 2
                    }
                },
                { it.boxName },
                { it.pos },
            ),
        ).take(MAX_RESULTS)
    }

    fun retry() {
        val keyword = _state.value.query.trim()
        if (keyword.length >= MIN_QUERY) {
            viewModelScope.launch(guard) { runSearch(keyword) }
        }
    }

    companion object {
        const val MIN_QUERY = 1
        const val MAX_RESULTS = 200
        const val DEBOUNCE_MS = 250L
    }
}
