package com.freezer.mobile.ui.screen.home

import androidx.lifecycle.viewModelScope
import com.freezer.mobile.AppContainer
import com.freezer.mobile.core.ApiResult
import com.freezer.mobile.core.ErrorKind
import com.freezer.mobile.data.db.BoxEntity
import com.freezer.mobile.data.db.FolderEntity
import com.freezer.mobile.data.mapper.FridgeStructureMapper
import com.freezer.mobile.data.repo.CreateRepository
import com.freezer.mobile.data.repo.FridgeCacheCodec
import com.freezer.mobile.ui.component.fridge.BoxCounts
import com.freezer.mobile.ui.component.fridge.FridgeNavItem
import com.freezer.mobile.ui.component.fridge.FridgeUi
import com.freezer.mobile.ui.component.fridge.toNavItem
import com.freezer.mobile.ui.component.fridge.withBoxCounts
import com.freezer.mobile.ui.BaseViewModel
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class HomeUiState(
    val loading: Boolean = true,
    val refreshing: Boolean = false,
    val folders: List<FolderEntity> = emptyList(),
    val boxes: List<BoxEntity> = emptyList(),
    val recentBoxes: List<BoxEntity> = emptyList(),
    val offline: Boolean = false,
    val lastSyncAt: Long = 0L,
    /**
     * Millis of the last FAILED refresh; 0 = none since the last success.
     *
     * Distinct from [lastSyncAt] on purpose: the sync badge prints the age of the failure in
     * its red state, while still reporting when the last success happened.
     */
    val lastErrorAt: Long = 0L,
    /**
     * True once the first refresh attempt has settled (success OR failure).
     *
     * The empty state used to be reachable on the very first frame - cache read returned no
     * fridges yet - which flashed "没有可显示的冰箱" for one frame on every cold start. The
     * screen now shows "正在同步…" until this flips.
     */
    val initialSyncDone: Boolean = false,
    val error: String? = null,
    val displayName: String = "",
    val pendingLogs: Int = 0,
    /**
     * Which folder the workspace is showing; null = root.
     *
     * Held in the view model (not in the composable) so switching to Search/Settings and
     * back returns to the same place. Not persisted across process death on purpose: the
     * cache may have changed under us while the app was gone.
     */
    val selectedFolderId: String? = null,
    /** Folders the tree drawer has open. Ancestors of the selection are always included. */
    val expandedFolderIds: Set<String> = emptySet(),
    /**
     * Branches the user explicitly COLLAPSED.
     *
     * Separate from [expandedFolderIds] because "expanded" has two sources: that set, and the
     * rule that the selected folder is always open (so the workspace and the tree agree). With
     * only one set, a collapsed node that was also selected could not stay closed - the
     * selection rule re-opened it on the next recomposition, which is why tapping a folder name
     * could expand but never collapse.
     *
     * Cleared for a node as soon as it is expanded again.
     */
    val collapsedFolderIds: Set<String> = emptySet(),

    /**
     * Fridges from the last snapshot, for the switcher / pager / bottom slider.
     *
     * Independent of [selectedFolderId] on purpose: switching a fridge must NOT move the
     * folder tree, and browsing folders must NOT switch the displayed fridge.
     */
    val fridges: List<FridgeUi> = emptyList(),

    /** Which fridge the header, pager and bottom slider show. Null when there are none. */
    val selectedFridgeId: String? = null,

    /** Initial shown in the top bar's account circle (display name, else username). */
    val accountInitial: String = "",
) {
    /** Nav items for the selector / pager / slider. */
    val fridgeNavItems: List<FridgeNavItem> get() = fridges.map { it.toNavItem() }

    /** The fridge actually rendered: the selection if still valid, else the first one. */
    val currentFridge: FridgeUi?
        get() = fridges.firstOrNull { it.id == selectedFridgeId } ?: fridges.firstOrNull()

    /** True when a fridge exists, i.e. the workspace shows one instead of the folder list. */
    val hasFridges: Boolean get() = fridges.isNotEmpty()

    val rootFolders: List<FolderEntity>
        get() = folders.filter { it.parentId.isNullOrBlank() }.sortedWith(folderOrder)

    private val folderOrder = compareBy<FolderEntity>({ it.sortOrder ?: Int.MAX_VALUE }, { it.name })

    /** The selection after staleness checks: falls back to null (root) when invalid. */
    val effectiveSelection: String? get() = resolveSelection(selectedFolderId, folders)

    /** Trail shown next to the directory button. Empty at the root. */
    val breadcrumb: List<FolderEntity> get() = breadcrumbOf(effectiveSelection, folders)

    /** Sub-folders rendered as shelves in the workspace. */
    val shelves: List<FolderEntity> get() = childFoldersOf(effectiveSelection, folders)

    /** Containers rendered as cards in the workspace. */
    val visibleBoxes: List<BoxEntity> get() = boxesInFolder(effectiveSelection, boxes)

    /** Occupancy of the containers in the current folder. */
    val occupancy: OccupancySummary get() = occupancyOf(visibleBoxes)

    /**
     * Tree rows for the drawer, honouring expansion (selection ancestors auto-open).
     *
     * `collapsedFolderIds` wins over the selection rule: a node the user closed stays closed
     * even while it holds the selection - that is what makes tapping the name able to collapse.
     * Its ANCESTORS still open, so the collapsed row itself remains reachable.
     */
    val tree: List<FolderTreeNode>
        get() = buildFolderTree(
            folders = folders,
            boxes = boxes,
            expanded = (expandedFolderIds + ancestorsOf(effectiveSelection, folders)) -
                collapsedFolderIds,
        )

    /**
     * Ids of the ROOT folders in display order.
     *
     * Web colour semantics index the palette by a folder's position among the roots, so
     * this order (not the folder's own id) decides its hue.
     */
    val rootFolderOrder: List<String> get() = rootFolders.map { it.id }

    /** `parentId` lookup for the ancestor walk. */
    val parentOf: (String) -> String? get() {
        val map = folders.associate { it.id to it.parentId }
        return { id -> map[id] }
    }
}

class HomeViewModel(container: AppContainer) : BaseViewModel(container) {

    private val _state = MutableStateFlow(HomeUiState())
    val state: StateFlow<HomeUiState> = _state.asStateFlow()

    /** Foreground sync poll; see [startPolling]. Null until the screen is started. */
    private var pollJob: Job? = null

    init {
        loadCachedThenRefresh()
    }

    /** Cache first (instant paint), then a network refresh when it succeeds. */
    private fun loadCachedThenRefresh() {
        viewModelScope.launch(guard) {
            // The database is opened during cold-start restore; if this view model is
            // created before that completes, show the cached-settings shell instead of
            // crashing on a container that is not ready yet.
            if (container.databaseOrNull() == null) {
                val snapshot = container.settings.snapshot()
                _state.update {
                    it.copy(
                        loading = true,
                        displayName = snapshot.displayName,
                        lastSyncAt = snapshot.lastSyncAt,
                        lastErrorAt = snapshot.lastErrorAt,
                        accountInitial = initialOf(snapshot.displayName, snapshot.username),
                    )
                }
                return@launch
            }
            val catalog = container.catalog()
            val folders = catalog.cachedFolders()
            val boxes = catalog.cachedBoxes()
            val lastSync = catalog.lastSyncAt()
            val recent = loadRecent()
            val settings = container.settings.snapshot()
            // FRIDGE STYLE from the local cache: the structure (spec, zones, which box sits in
            // which slot) used to exist only inside the network response, so every cold start
            // painted an empty workspace until the bootstrap landed. Rebuilding it from the
            // cached snapshot makes the first frame the real one.
            val cachedFridges = runCatching {
                FridgeCacheCodec.decode(settings.fridgeCacheJson)
                    ?.let { FridgeStructureMapper(it).mapAll() }
                    .orEmpty()
                    // The cache carries the LAYOUT only (vials are stripped), so the counts
                    // are re-stamped from the Room snapshot: otherwise a cached first frame
                    // shows `0/100 · 0%` on every container while the header shows the real
                    // totals.
                    .map { fridge ->
                        fridge.withBoxCounts(
                            boxes.associate { box ->
                                box.id to BoxCounts(used = box.sampleCount, capacity = box.capacity)
                            },
                        )
                    }
            }.getOrDefault(emptyList())
            _state.update {
                it.copy(
                    loading = folders.isEmpty() && boxes.isEmpty(),
                    folders = folders,
                    boxes = boxes,
                    recentBoxes = recent,
                    lastSyncAt = lastSync,
                    lastErrorAt = settings.lastErrorAt,
                    displayName = settings.displayName.ifBlank { settings.username },
                    accountInitial = initialOf(settings.displayName, settings.username),
                    offline = false,
                    fridges = cachedFridges,
                    selectedFridgeId = it.selectedFridgeId
                        ?: cachedFridges.firstOrNull()?.id,
                )
            }
            refresh(silent = folders.isNotEmpty() || boxes.isNotEmpty())
        }
    }

    fun refresh(silent: Boolean = false) {
        if (_state.value.refreshing) return
        // With nothing cached there is nothing to show behind a refresh, so paint the
        // "syncing" state instead of leaving the workspace blank for the whole round trip.
        val noCache = _state.value.folders.isEmpty() && _state.value.boxes.isEmpty()
        _state.update { it.copy(refreshing = !silent, error = null, loading = it.loading || noCache) }
        viewModelScope.launch(guard) {
            // EVERY exit path must clear `refreshing`, including a throw. `guard` swallows the
            // exception and kills this coroutine, so before this `finally` any failure OUTSIDE
            // the ApiResult branch (a Room read, retryPendingLogs, the fridge mapper) left
            // `refreshing` stuck at true - and `refresh()` starts with
            // `if (refreshing) return`, so every later 重试 tap became a silent no-op. That is
            // exactly the "retry does nothing until force-stop" report.
            try {
                // A 401 or a reset can leave the container without a database. Try to open it
                // from the stored session rather than returning silently: a bare
                // `return@launch` made 重试 do nothing at all whenever the handle was missing,
                // which is indistinguishable from a hung screen.
                val catalog = if (container.databaseOrNull() == null &&
                    !runCatching { container.ensureDatabase(container.auth.state.value) }
                        .getOrDefault(false)
                ) {
                    _state.update {
                        it.copy(
                            error = "本地缓存打不开，请重新登录",
                            initialSyncDone = true,
                        )
                    }
                    return@launch
                } else {
                    container.catalog()
                }
                when (val result = catalog.refreshBootstrap()) {
                    is ApiResult.Ok -> {
                        container.writer().retryPendingLogs()
                        // Bootstrap also re-reads the account's effective permissions (the
                        // server mutates them on live sessions when an admin edits the global
                        // table), so the gated rows follow a grant/revoke without a re-login.
                        runCatching {
                            container.auth.applyBootstrapIdentity(
                                username = result.data.username,
                                displayName = result.data.displayName,
                                role = result.data.role,
                                permissions = result.data.permissions,
                            )
                        }
                        val freshFolders = catalog.cachedFolders()
                        val freshFridges = result.data.fridges
                        _state.update {
                            it.copy(
                                loading = false,
                                initialSyncDone = true,
                                folders = freshFolders,
                                boxes = catalog.cachedBoxes(),
                                recentBoxes = loadRecent(),
                                lastSyncAt = result.data.syncedAt,
                                // A success retires the recorded failure; the badge must not
                                // stay red after the connection came back.
                                lastErrorAt = 0L,
                                displayName = result.data.displayName.ifBlank { result.data.username },
                                accountInitial = initialOf(result.data.displayName, result.data.username),
                                offline = false,
                                pendingLogs = container.writer().pendingLogCount(),
                                // A refresh can invalidate the selection (folder deleted, or
                                // access revoked so it is no longer in the cache). Do not keep
                                // showing a dead path - fall back to the root.
                                selectedFolderId = resolveSelection(it.selectedFolderId, freshFolders),
                                fridges = freshFridges,
                                // Keep the current fridge when it still exists; a deleted or
                                // no-longer-visible one falls back to the first.
                                selectedFridgeId = resolveFridgeSelection(
                                    it.selectedFridgeId,
                                    freshFridges,
                                ),
                            )
                        }
                    }

                    is ApiResult.Err -> {
                        if (result.kind == ErrorKind.UNAUTHORIZED) {
                            handleUnauthorized()
                        }
                        val hasCache =
                            _state.value.folders.isNotEmpty() || _state.value.boxes.isNotEmpty()
                        _state.update {
                            it.copy(
                                loading = false,
                                initialSyncDone = true,
                                // Network failure with cache present = offline banner, not an
                                // error page (§7.3).
                                offline = hasCache,
                                lastErrorAt = System.currentTimeMillis(),
                                error = if (hasCache) null else result.message,
                            )
                        }
                    }
                }
            } catch (t: Throwable) {
                // A THROW is not an `ApiResult.Err`, so before this it propagated to `guard`,
                // was logged to logcat only, and left the UI stuck on "正在同步…" forever with
                // a GREEN badge (the badge reads the persisted last-success). The real case
                // was a single oversized cache row throwing SQLiteBlobTooBigException from the
                // list query. Anything that reaches here is now a VISIBLE failure.
                val hasCache =
                    _state.value.folders.isNotEmpty() || _state.value.boxes.isNotEmpty()
                val reason = t.message?.takeIf { it.isNotBlank() } ?: t::class.java.simpleName
                _state.update {
                    it.copy(
                        // Marking the first sync done is what stops "正在同步…" from being the
                        // permanent state: the UI must be able to say "it failed".
                        initialSyncDone = true,
                        offline = hasCache,
                        lastErrorAt = System.currentTimeMillis(),
                        // Shown whether or not a cache exists: with a cache it lands under the
                        // list, without one it is the full-screen error. Either way the user
                        // gets a reason instead of a spinner that never resolves.
                        error = "同步失败：$reason",
                    )
                }
                // Keep the failure in logcat too, with the stack, for diagnosis.
                android.util.Log.e("HomeViewModel", "Sync failed", t)
            } finally {
                // Idempotent on the success/error paths above (they already cleared it) and
                // the only thing that saves the UI on a throw.
                _state.update { it.copy(refreshing = false, loading = false) }
            }
        }
    }

    fun displayName(): String = _state.value.displayName

    /**
     * Re-reads the queued-log count, so the badge can turn orange after a local edit without
     * waiting for the next bootstrap.
     *
     * `pendingLogCount()` hits Room, hence the coroutine rather than a synchronous read.
     */
    fun refreshPendingCount() {
        if (container.databaseOrNull() == null) return
        viewModelScope.launch(guard) {
            val pending = runCatching { container.writer().pendingLogCount() }.getOrDefault(0)
            _state.update { it.copy(pendingLogs = pending) }
        }
    }

    fun consumeError() = _state.update { it.copy(error = null) }

    /** Selects a folder in the workspace. null = root. Ancestors auto-expand. */
    fun selectFolder(folderId: String?) {
        _state.update { current ->
            val resolved = resolveSelection(folderId, current.folders)
            // Moving the selection clears the explicit collapses along its ancestor chain: the
            // user just navigated INTO that path, so it must be visible. Only the chain is
            // cleared - unrelated collapsed branches stay as the user left them.
            val reveal = ancestorsOf(resolved, current.folders).toSet()
            current.copy(
                selectedFolderId = resolved,
                expandedFolderIds = current.expandedFolderIds + reveal,
                collapsedFolderIds = current.collapsedFolderIds - reveal,
            )
        }
    }

    /**
     * Switches the displayed fridge.
     *
     * Deliberately does NOT touch [HomeUiState.selectedFolderId]: the fridge dimension and
     * the folder dimension are independent, and coupling them made the file tree jump to a
     * different place whenever the user swiped the pager.
     */
    fun selectFridge(id: String) {
        _state.update { current ->
            if (current.fridges.none { it.id == id }) current
            else current.copy(selectedFridgeId = id)
        }
    }

    /** Opens one tree branch without touching the selection. Idempotent. */
    fun expandFolder(folderId: String) {
        _state.update { current ->
            if (folderId in current.expandedFolderIds && folderId !in current.collapsedFolderIds) {
                current
            } else {
                current.copy(
                    expandedFolderIds = current.expandedFolderIds + folderId,
                    // Expanding always clears a previous explicit collapse, or the two sets
                    // would keep cancelling each other out.
                    collapsedFolderIds = current.collapsedFolderIds - folderId,
                )
            }
        }
    }

    /** Closes one branch, overriding the "selection is always open" rule. Idempotent. */
    fun collapseFolder(folderId: String) {
        _state.update { current ->
            current.copy(
                expandedFolderIds = current.expandedFolderIds - folderId,
                collapsedFolderIds = current.collapsedFolderIds + folderId,
            )
        }
    }

    /**
     * Expands or collapses one tree branch, as a name tap does.
     *
     * "Is it open right now" is [HomeUiState.tree]'s answer, not just set membership: a branch
     * that holds the selection is open even when its id is absent from `expandedFolderIds`.
     */
    fun toggleFolder(folderId: String) {
        if (folderId in _state.value.collapsedFolderIds) {
            expandFolder(folderId)
            return
        }
        val isExpanded = folderId in _state.value.expandedFolderIds ||
            folderId in ancestorsOf(_state.value.effectiveSelection, _state.value.folders)
        if (isExpanded) collapseFolder(folderId) else expandFolder(folderId)
    }

    /** Opens or closes one tree branch. Never changes the selection. */
    fun toggleExpanded(folderId: String) {
        _state.update { current ->
            val expanded = current.expandedFolderIds
            val nowOpen = folderId in expanded && folderId !in current.collapsedFolderIds
            if (nowOpen) {
                current.copy(
                    expandedFolderIds = expanded - folderId,
                    collapsedFolderIds = current.collapsedFolderIds + folderId,
                )
            } else {
                current.copy(
                    expandedFolderIds = expanded + folderId,
                    collapsedFolderIds = current.collapsedFolderIds - folderId,
                )
            }
        }
    }

    /** Expands every branch that contains the current selection (drawer opened). */
    fun expandToSelection() {
        _state.update { current ->
            current.copy(
                expandedFolderIds = current.expandedFolderIds +
                    ancestorsOf(current.effectiveSelection, current.folders),
            )
        }
    }

    // ------------------------------------------------------------ create state

    /** Non-null while a create request is in flight. */
    private val _creating = MutableStateFlow(false)
    val creating: StateFlow<Boolean> = _creating.asStateFlow()

    private val _createError = MutableStateFlow<String?>(null)
    val createError: StateFlow<String?> = _createError.asStateFlow()

    fun clearCreateError() {
        _createError.value = null
    }

    /**
     * Creates a folder, then refreshes so the tree shows it.
     *
     * Returns true on success so the caller can close the dialog. A 409 is surfaced as a
     * retryable message: the submitted state was stale, and blindly resending it would
     * delete whatever another user created in between.
     */
    suspend fun createFolder(parentId: String?, name: String, isPrivate: Boolean): Boolean {
        if (_creating.value) return false
        _creating.value = true
        _createError.value = null
        return try {
            when (val outcome = container.creator().createFolder(
                parentId = parentId,
                name = name,
                visibility = if (isPrivate) "private" else "public",
            )) {
                is CreateRepository.CreateOutcome.Created -> {
                    refresh(silent = true)
                    selectFolder(outcome.id)
                    true
                }

                CreateRepository.CreateOutcome.Conflict -> {
                    _createError.value = "数据已更新，请刷新后重试"
                    false
                }

                is CreateRepository.CreateOutcome.Denied -> {
                    _createError.value = outcome.message
                    false
                }

                is CreateRepository.CreateOutcome.Failed -> {
                    _createError.value = outcome.message
                    false
                }
            }
        } finally {
            _creating.value = false
        }
    }

    suspend fun createBox(
        folderId: String,
        name: String,
        rows: Int,
        cols: Int,
        isPrivate: Boolean,
    ): Boolean {
        if (_creating.value) return false
        _creating.value = true
        _createError.value = null
        return try {
            when (val outcome = container.creator().createBox(
                folderId = folderId,
                name = name,
                rows = rows,
                cols = cols,
                visibility = if (isPrivate) "private" else "public",
            )) {
                is CreateRepository.CreateOutcome.Created -> {
                    refresh(silent = true)
                    true
                }

                CreateRepository.CreateOutcome.Conflict -> {
                    _createError.value = "数据已更新，请刷新后重试"
                    false
                }

                is CreateRepository.CreateOutcome.Denied -> {
                    _createError.value = outcome.message
                    false
                }

                is CreateRepository.CreateOutcome.Failed -> {
                    _createError.value = outcome.message
                    false
                }
            }
        } finally {
            _creating.value = false
        }
    }

    // -------------------------------------------------- rename / move / visibility

    /**
     * Runs one folder mutation and refreshes on success.
     *
     * All of these share the same shape (read-modify-write against `/api/state/save`), so
     * they share the busy flag and the conflict message: a 409 means the local snapshot
     * went stale and the safe answer is "try again", never a blind resend.
     */
    private suspend fun runFolderMutation(
        block: suspend () -> CreateRepository.CreateOutcome,
    ): Boolean {
        if (_creating.value) return false
        _creating.value = true
        _createError.value = null
        return try {
            when (val outcome = block()) {
                is CreateRepository.CreateOutcome.Created -> {
                    refresh(silent = true)
                    true
                }

                CreateRepository.CreateOutcome.Conflict -> {
                    _createError.value = "数据已更新，请刷新后重试"
                    false
                }

                is CreateRepository.CreateOutcome.Denied -> {
                    _createError.value = outcome.message
                    false
                }

                is CreateRepository.CreateOutcome.Failed -> {
                    _createError.value = outcome.message
                    false
                }
            }
        } finally {
            _creating.value = false
        }
    }

    suspend fun renameFolder(folderId: String, newName: String): Boolean =
        runFolderMutation { container.creator().renameFolder(folderId, newName) }

    suspend fun moveFolder(folderId: String, newParentId: String?): Boolean =
        runFolderMutation { container.creator().moveFolder(folderId, newParentId) }

    suspend fun setFolderVisibility(folderId: String, isPrivate: Boolean): Boolean =
        runFolderMutation { container.creator().setFolderVisibility(folderId, isPrivate) }

    suspend fun renameBox(boxId: String, newName: String): Boolean =
        runFolderMutation { container.creator().renameBox(boxId, newName) }

    suspend fun moveBox(boxId: String, newFolderId: String): Boolean =
        runFolderMutation { container.creator().moveBox(boxId, newFolderId) }

    suspend fun setBoxVisibility(boxId: String, isPrivate: Boolean): Boolean =
        runFolderMutation { container.creator().setBoxVisibility(boxId, isPrivate) }

    private suspend fun loadRecent(): List<BoxEntity> {
        // Check the database BEFORE catalog(): catalog() throws when it is not open,
        // and on a cold start the Home view model can be created a frame early.
        val db = container.databaseOrNull() ?: return emptyList()
        val ids = container.catalog().recentBoxIds()
        // Per-id `runCatching`: `byId` is the DETAIL query, so it loads the big JSON columns
        // and one oversized row throws SQLiteBlobTooBigException. The recent strip is a
        // convenience - a single bad row must drop itself from the strip, not fail the whole
        // Home refresh (which used to surface as a silent "正在同步…" forever).
        return ids.mapNotNull { id -> runCatching { db.boxDao().byId(id) }.getOrNull() }
    }

    /**
     * 15 s foreground poll - the missing half of the sync story.
     *
     * Home had NO poll at all. The badge's failure state (`lastErrorAt > 0`) is only written
     * inside [refresh], and nothing called refresh on a timer, so a server that died while the
     * screen sat idle looked perfectly healthy: the last successful sync stayed green until the
     * user happened to tap 重试 or pull to refresh. Reported as "只有停掉服务器再次点击重试才会
     * 进入失败态".
     *
     * The poll is exactly the same call the retry button makes, so the badge, the offline
     * banner and the pending-log counter all follow within one interval - there is no second
     * failure path that could disagree with the manual one.
     *
     * Tied to the screen's lifecycle (ON_START/ON_STOP), not to the ViewModel's, so a pushed
     * box detail screen does not leave two bootstrap polls running, and a backgrounded app
     * stops spending the user's data.
     */
    fun startPolling() {
        if (pollJob?.isActive == true) return
        pollJob = viewModelScope.launch(guard) {
            while (isActive) {
                delay(POLL_INTERVAL_MS)
                // refresh() is a no-op while another refresh is in flight, so a slow network
                // can never stack requests.
                refresh(silent = true)
            }
        }
    }

    fun stopPolling() {
        pollJob?.cancel()
        pollJob = null
    }

    override fun onCleared() {
        stopPolling()
        super.onCleared()
    }

    private companion object {
        /** Same cadence as the desktop client and the container detail poll. */
        const val POLL_INTERVAL_MS = 15_000L
    }
}

internal fun folderComparator(): Comparator<FolderEntity> =
    compareBy({ it.sortOrder ?: Int.MAX_VALUE }, { it.name })

/** Local alias: the shared rule lives in `ui.component` so every screen agrees. */
internal fun initialOf(displayName: String, username: String): String =
    com.freezer.mobile.ui.component.accountInitialOf(displayName, username)
