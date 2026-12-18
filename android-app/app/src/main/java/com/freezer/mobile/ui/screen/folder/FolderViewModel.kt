package com.freezer.mobile.ui.screen.folder

import androidx.lifecycle.viewModelScope
import com.freezer.mobile.AppContainer
import com.freezer.mobile.core.ApiResult
import com.freezer.mobile.core.ErrorKind
import com.freezer.mobile.data.db.BoxEntity
import com.freezer.mobile.data.db.FolderEntity
import com.freezer.mobile.ui.BaseViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class FolderUiState(
    val folderId: String = "",
    val folder: FolderEntity? = null,
    val breadcrumb: List<FolderEntity> = emptyList(),
    val subFolders: List<FolderEntity> = emptyList(),
    val boxes: List<BoxEntity> = emptyList(),
    val loading: Boolean = true,
    val offline: Boolean = false,
)

/**
 * One page per folder level (drill-down, not an expandable tree) with a
 * clickable breadcrumb trail.
 */
class FolderViewModel(
    container: AppContainer,
    private val folderId: String,
) : BaseViewModel(container) {

    private val _state = MutableStateFlow(FolderUiState(folderId = folderId))
    val state: StateFlow<FolderUiState> = _state.asStateFlow()

    init {
        load()
    }

    fun load() {
        viewModelScope.launch(guard) {
            val catalog = container.databaseOrNull()?.let { container.catalog() } ?: return@launch
            val folders = catalog.cachedFolders()
            val byId = folders.associateBy { it.id }
            val boxes = catalog.cachedBoxes().filter { it.folderId == folderId }
            _state.update {
                it.copy(
                    folder = byId[folderId],
                    breadcrumb = buildBreadcrumb(folderId, byId),
                    subFolders = folders
                        .filter { it.parentId == folderId }
                        .sortedWith(compareBy({ it.sortOrder ?: Int.MAX_VALUE }, { it.name })),
                    boxes = boxes.sortedWith(compareBy({ it.name })),
                    loading = false,
                    offline = false,
                )
            }
        }
    }

    /** Refreshes only when the cached snapshot is older than the 5-minute window. */
    fun refreshIfStale() {
        viewModelScope.launch(guard) {
            val catalog = container.databaseOrNull()?.let { container.catalog() } ?: return@launch
            val last = catalog.lastSyncAt()
            if (System.currentTimeMillis() - last < STALE_MS) return@launch
            when (val result = catalog.refreshBootstrap()) {
                is ApiResult.Ok -> load()
                is ApiResult.Err -> {
                    if (result.kind == ErrorKind.UNAUTHORIZED) handleUnauthorized()
                    _state.update { it.copy(offline = true) }
                }
            }
        }
    }

    private fun buildBreadcrumb(
        folderId: String,
        byId: Map<String, FolderEntity>,
    ): List<FolderEntity> {
        val chain = ArrayList<FolderEntity>()
        val seen = HashSet<String>()
        var current = byId[folderId]
        while (current != null && seen.add(current.id)) {
            chain.add(current)
            current = current.parentId?.let { byId[it] }
        }
        return chain.asReversed()
    }

    companion object {
        const val STALE_MS = 5 * 60 * 1000L
    }
}
