package com.freezer.mobile.ui.screen.box

import androidx.lifecycle.viewModelScope
import com.freezer.mobile.AppContainer
import com.freezer.mobile.core.ApiResult
import com.freezer.mobile.core.ErrorKind
import com.freezer.mobile.core.PositionCodec
import com.freezer.mobile.core.TimeText
import com.freezer.mobile.data.api.BoxPayload
import com.freezer.mobile.data.db.BoxEntity
import com.freezer.mobile.data.mapper.VialFields
import com.freezer.mobile.data.repo.BatchProgress
import com.freezer.mobile.data.repo.WriteOutcome
import com.freezer.mobile.ui.BaseViewModel
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.JsonObject

data class BoxUiState(
    val boxId: String = "",
    val loading: Boolean = true,
    val box: BoxPayload? = null,
    val boxRev: Int = 0,
    val contentHash: String = "",
    val vials: Map<String, JsonObject> = emptyMap(),
    val rowLabels: List<String>? = null,
    val colLabels: List<String>? = null,
    val rows: Int = 0,
    val cols: Int = 0,
    val name: String = "",
    /**
     * Root→leaf folder names for the header breadcrumb, EMPTY when unknown.
     *
     * Fed from the Room `folders` cache (see [folderPathOf] for why the folder chain is the
     * whole path: on this server a fridge is a root folder and its tiers/racks/drawers are
     * nested child folders). Empty is the safe default - the header simply omits the line
     * when the cache is unavailable, so a missing path can never crash the screen.
     */
    val folderPath: List<String> = emptyList(),
    val isPlaceholder: Boolean = false,
    val offline: Boolean = false,
    val lastSyncAt: Long = 0L,
    val notFound: Boolean = false,
    val highlightPos: String? = null,
    /**
     * Currently selected position, shared by the map and the side panel.
     *
     * A single source of truth so tapping a row in the panel highlights the matching
     * cell in the map and vice versa; keeping it in screen-local state made the two
     * views drift apart.
     */
    val selectedPos: String? = null,
    val showEmpty: Boolean = true,
    val readOnlyMode: Boolean = false,
    val conflict: ConflictState? = null,
    val restoreIncomplete: RestoreState? = null,
    val busy: Boolean = false,
    val message: String? = null,
) {
    val capacity: Int get() = rows * cols
    val occupied: Int get() = vials.values.count { !VialFields.isEmptyCell(it) }
    val emptyPositions: List<String>
        get() = buildList {
            for (row in 1..rows) {
                for (col in 1..cols) {
                    val pos = PositionCodec.toKey(row, col)
                    val record = vials[pos]
                    if (VialFields.isEmptyCell(record)) add(pos)
                }
            }
        }

    /**
     * Visible list rows: the whole grid, honouring only the "show empty" toggle.
     *
     * Row/column filtering was removed together with the map's filter-on-tap
     * behaviour: a tap now reveals a position instead of hiding every other row.
     */
    /** Every position in the box, row-major. Used by the "全部孔位" side panel. */
    val allPositions: List<String>
        get() {
            val all = ArrayList<String>(rows * cols)
            for (row in 1..rows) {
                for (col in 1..cols) {
                    all.add(PositionCodec.toKey(row, col))
                }
            }
            return all
        }

    val visiblePositions: List<String>
        get() {
            val all = ArrayList<String>(rows * cols)
            for (row in 1..rows) {
                for (col in 1..cols) {
                    val pos = PositionCodec.toKey(row, col)
                    val occupied = !VialFields.isEmptyCell(vials[pos])
                    if (!occupied && !showEmpty) continue
                    all.add(pos)
                }
            }
            return all
        }
}

data class ConflictState(
    val message: String,
    val remoteRev: Int?,
    val remoteHash: String?,
    val pendingRecord: JsonObject?,
    val pos: String,
)

data class RestoreState(
    val message: String,
    val repairTaskJson: String?,
)

/**
 * Container detail: map + list, 15s foreground polling of THIS box only, single
 * cell writes and the 409/500/502 ladders.
 *
 * Polling rule (§4.5 pit 7): only the currently open box is polled, never the
 * `/api/boxes` list.
 */
class BoxViewModel(
    container: AppContainer,
    private val boxId: String,
    private val highlight: String?,
) : BaseViewModel(container) {

    private val _state = MutableStateFlow(BoxUiState(boxId = boxId, highlightPos = highlight))
    val state: StateFlow<BoxUiState> = _state.asStateFlow()

    private var pollingJob: Job? = null

    init {
        // Seed from the Room cache as early as possible.
        //
        // This must not block: Room forbids main-thread queries unless
        // `allowMainThreadQueries()` is set, which it is not (and should not be). The
        // coroutine therefore dispatches to IO and fills the state in one update, so
        // the very next frame already has real rows/cols. The screen renders a
        // skeleton until then instead of an empty grid.
        loadCached()
        refresh(showSpinner = true)
    }

    // ------------------------------------------------------------------ reading

    private fun loadCached() {
        viewModelScope.launch(guard) {
            val db = container.databaseOrNull() ?: return@launch
            val entity = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                db.boxDao().byId(boxId)
            } ?: return@launch
            val vials = container.catalog().parseVials(entity.vialsJson)
            // The folder chain is read in the SAME IO hop as the box, from the same cache the
            // tree uses, so the breadcrumb cannot disagree with the drawer the user came from.
            val path = runCatching { folderPathOf(entity.folderId, db.folderDao().all()) }
                .getOrDefault(emptyList())
            _state.update {
                it.copy(
                    loading = false,
                    name = entity.name,
                    rows = entity.rows,
                    cols = entity.cols,
                    vials = vials,
                    boxRev = entity.boxRev,
                    contentHash = entity.contentHash,
                    rowLabels = entity.rowLabelsJson?.let { labels -> parseLabels(labels) },
                    colLabels = entity.colLabelsJson?.let { labels -> parseLabels(labels) },
                    lastSyncAt = entity.filledAt,
                    isPlaceholder = !entity.hasDetail || entity.rows <= 0 || entity.cols <= 0,
                    folderPath = path,
                )
            }
        }
    }


    fun refresh(showSpinner: Boolean = false) {
        if (showSpinner) _state.update { it.copy(loading = true) }
        viewModelScope.launch(guard) {
            // Guard: this runs from init, which can happen a frame before the
            // cold-start restore has opened the database.
            if (container.databaseOrNull() == null) {
                _state.update { it.copy(loading = false) }
                return@launch
            }
            val catalog = container.databaseOrNull()?.let { container.catalog() } ?: run {
                _state.update { it.copy(loading = false) }
                return@launch
            }
            when (val result = catalog.refreshBox(boxId)) {
                is ApiResult.Ok -> {
                    val data = result.data
                    // `refreshBox` may have rewritten the folder cache is NOT true - it only
                    // touches this box - but a rename/move by another user lands in the NEXT
                    // bootstrap, so the path is recomputed here from whatever the cache holds:
                    // cheap (one indexed read) and it keeps the header from going stale if the
                    // user returns to this box after a sync.
                    val path = runCatching {
                        val db = container.databaseOrNull() ?: return@runCatching emptyList()
                        folderPathOf(data.box.folderId, db.folderDao().all())
                    }.getOrDefault(emptyList())
                    _state.update {
                        it.copy(
                            loading = false,
                            box = data.box,
                            name = data.box.name,
                            rows = data.box.rows,
                            cols = data.box.cols,
                            vials = data.box.vials,
                            boxRev = data.meta?.boxRev ?: it.boxRev,
                            contentHash = data.meta?.contentHash ?: it.contentHash,
                            rowLabels = data.box.rowLabels,
                            colLabels = data.box.colLabels,
                            isPlaceholder = data.box.isPlaceholder,
                            offline = false,
                            notFound = false,
                            lastSyncAt = System.currentTimeMillis(),
                            message = null,
                            folderPath = path.ifEmpty { it.folderPath },
                        )
                    }
                    startPolling()
                }

                is ApiResult.Err -> {
                    if (result.kind == ErrorKind.UNAUTHORIZED) {
                        handleUnauthorized()
                        return@launch
                    }
                    if (result.kind == ErrorKind.NOT_FOUND || result.status == 404) {
                        // The server decides 404 (deleted, or not visible to this user).
                        _state.update { it.copy(loading = false, notFound = true) }
                        stopPolling()
                        return@launch
                    }
                    _state.update { it.copy(loading = false, offline = true) }
                }
            }
        }
    }

    /** 15s polling while the screen is in the foreground; stops on not-found. */
    private fun startPolling() {
        if (pollingJob?.isActive == true) return
        pollingJob = viewModelScope.launch(guard) {
            while (isActive) {
                delay(POLL_INTERVAL_MS)
                // A logout clears the repositories, so the poll must not assume the
                // database is still there; stop quietly instead of throwing.
                val catalog = container.databaseOrNull()?.let { container.catalog() } ?: break
                val result = catalog.refreshBox(boxId)
                if (result is ApiResult.Err) {
                    if (result.kind == ErrorKind.NOT_FOUND || result.status == 404) {
                        _state.update { it.copy(notFound = true) }
                        break
                    }
                    _state.update { it.copy(offline = true) }
                    continue
                }
                val data = (result as ApiResult.Ok).data
                // Diff on boxRev first: an unchanged box must not recompose (§10.7).
                if (data.meta?.boxRev == _state.value.boxRev &&
                    data.meta?.contentHash == _state.value.contentHash
                ) {
                    continue
                }
                _state.update {
                    it.copy(
                        vials = data.box.vials,
                        boxRev = data.meta?.boxRev ?: it.boxRev,
                        contentHash = data.meta?.contentHash ?: it.contentHash,
                        rows = data.box.rows,
                        cols = data.box.cols,
                        name = data.box.name,
                        offline = false,
                        lastSyncAt = System.currentTimeMillis(),
                    )
                }
            }
        }
    }

    fun stopPolling() {
        pollingJob?.cancel()
        pollingJob = null
    }

    override fun onCleared() {
        stopPolling()
        super.onCleared()
    }

    // ------------------------------------------------------------------ view state



    fun toggleShowEmpty() = _state.update { it.copy(showEmpty = !it.showEmpty) }

    fun clearHighlight() = _state.update { it.copy(highlightPos = null) }

    /** Selects a position; the map highlights it and the detail sheet opens. */
    fun selectPos(pos: String?) = _state.update { it.copy(selectedPos = pos) }

    /** Screen-local message (save result, read-only refusal), separate from auth errors. */
    fun clearMessage() = _state.update { it.copy(message = null) }

    fun dismissConflict() = _state.update { it.copy(conflict = null) }

    fun dismissRestore() = _state.update { it.copy(restoreIncomplete = null) }

    fun setReadOnlyMode(enabled: Boolean) {
        viewModelScope.launch(guard) {
            container.auth.setReadOnlyMode(enabled)
            _state.update { it.copy(readOnlyMode = enabled) }
        }
    }

    // ------------------------------------------------------------------ drafts

    /**
     * Drafts are written while the user types (M2). A process kill leaves the last
     * snapshot in `pending_drafts`, and [draftFor] offers it when the cell is opened
     * again. The base revision is stored so a stale draft can still collide loudly
     * with the normal 409 path instead of silently overwriting newer data.
     */
    fun saveDraft(pos: String, record: JsonObject) {
        viewModelScope.launch(guard) {
            container.writer().saveDraft(
                boxId = boxId,
                pos = pos,
                record = record,
                boxRev = _state.value.boxRev,
                contentHash = _state.value.contentHash,
            )
        }
    }

    /** The unsubmitted draft for [pos], or null. Read on demand when opening the editor. */
    suspend fun draftFor(pos: String): JsonObject? = container.writer().loadDraft(boxId, pos)

    // ------------------------------------------------------------------ writing

    /**
     * Saves one cell with the COMPLETE record.
     *
     * The caller passes the record built from the original JSON plus the form
     * values, so unknown fields and untouched antibody fields survive (§4.5 pit 4).
     */
    fun saveCell(pos: String, record: JsonObject) {
        if (_state.value.readOnlyMode) {
            _state.update { it.copy(message = "只读模式已开启，关闭后可编辑") }
            return
        }
        _state.update { it.copy(busy = true) }
        viewModelScope.launch(guard) {
            val action = if (VialFields.hasContent(record)) "store" else "clear"
            val outcome = container.writer().saveCell(boxId, pos, record, action)
            applyWriteOutcome(pos, record, outcome)
        }
    }

    fun clearCell(pos: String) {
        if (_state.value.readOnlyMode) {
            _state.update { it.copy(message = "只读模式已开启，关闭后可编辑") }
            return
        }
        _state.update { it.copy(busy = true) }
        viewModelScope.launch(guard) {
            val outcome = container.writer().saveCell(
                boxId = boxId,
                pos = pos,
                record = JsonObject(emptyMap()),
                action = "clear",
            )
            applyWriteOutcome(pos, JsonObject(emptyMap()), outcome)
        }
    }

    private suspend fun applyWriteOutcome(pos: String, record: JsonObject, outcome: WriteOutcome) {
        when (outcome) {
            is WriteOutcome.Saved -> {
                // The cell is committed server-side, so its draft is no longer needed.
                container.writer().deleteDraft(boxId, pos)
                // `full_box` already updated the cache; `summary_ref` triggered a GET.
                refreshOnWrite()
                _state.update { it.copy(busy = false, message = "已保存") }
            }

            WriteOutcome.NoOp -> {
                container.writer().deleteDraft(boxId, pos)
                _state.update { it.copy(busy = false, message = "该孔位本来就是空的") }
            }

            is WriteOutcome.Conflict -> {
                // Keep the user's input: the form re-opens from this pending record.
                _state.update {
                    it.copy(
                        busy = false,
                        conflict = ConflictState(
                            message = outcome.message,
                            remoteRev = outcome.remoteRev,
                            remoteHash = outcome.remoteHash,
                            pendingRecord = record,
                            pos = pos,
                        ),
                    )
                }
            }

            is WriteOutcome.ServerBusy -> {
                _state.update {
                    it.copy(busy = false, message = "服务器繁忙，请稍后重试（这不是数据冲突）")
                }
            }

            is WriteOutcome.RestoreIncomplete -> {
                _state.update {
                    it.copy(
                        busy = false,
                        restoreIncomplete = RestoreState(outcome.message, outcome.repairTaskJson),
                    )
                }
            }

            is WriteOutcome.Unauthorized -> {
                handleUnauthorized()
                _state.update { it.copy(busy = false) }
            }

            is WriteOutcome.NotFound -> {
                _state.update { it.copy(busy = false, notFound = true) }
            }

            is WriteOutcome.Failed -> {
                if (outcome.error.kind == ErrorKind.UNAUTHORIZED) handleUnauthorized()
                _state.update { it.copy(busy = false, message = outcome.error.message) }
            }
        }
    }

    /**
     * Conflict resolution: reload the box and update the expected revision. The
     * pending record is handed back to the editor so nothing the user typed is lost.
     */
    fun resolveConflictKeepInput(onReady: (pos: String, record: JsonObject) -> Unit) {
        val conflict = _state.value.conflict ?: return
        viewModelScope.launch(guard) {
            refresh(showSpinner = false)
            _state.update { it.copy(conflict = null) }
            conflict.pendingRecord?.let { onReady(conflict.pos, it) }
        }
    }

    fun resolveConflictDiscard() {
        viewModelScope.launch(guard) {
            _state.update { it.copy(conflict = null) }
            refresh(showSpinner = false)
        }
    }

    private fun refreshOnWrite() {
        viewModelScope.launch(guard) {
            val catalog = container.databaseOrNull()?.let { container.catalog() } ?: run {
                _state.update { it.copy(loading = false) }
                return@launch
            }
            when (val result = catalog.refreshBox(boxId)) {
                is ApiResult.Ok -> _state.update {
                    it.copy(
                        vials = result.data.box.vials,
                        boxRev = result.data.meta?.boxRev ?: it.boxRev,
                        contentHash = result.data.meta?.contentHash ?: it.contentHash,
                        rows = result.data.box.rows,
                        cols = result.data.box.cols,
                        offline = false,
                        lastSyncAt = System.currentTimeMillis(),
                    )
                }

                is ApiResult.Err -> _state.update { it.copy(offline = true) }
            }
        }
    }

    // ------------------------------------------------------------------ batch

    private val _batch = MutableStateFlow<BatchUiState?>(null)
    val batch: StateFlow<BatchUiState?> = _batch.asStateFlow()

    /**
     * Opens the put flow for exactly one position.
     *
     * Multi-position entry is intentionally gone: the screen only offers single puts
     * now, so this takes a single position rather than a set.
     */
    fun startPut(pos: String) {
        _batch.value = BatchUiState(positions = listOf(pos))
    }

    /** Kept for [retryFailedBatch], which re-runs whatever failed. */
    fun startBatch(positions: Set<String>) {
        _batch.value = BatchUiState(positions = positions.toList().sortedWith(PositionCodec.rowMajor))
    }

    fun cancelBatch() {
        _batch.value = null
    }

    fun updateBatchPositions(positions: Set<String>) {
        val current = _batch.value ?: return
        _batch.value = current.copy(positions = positions.toList().sortedWith(PositionCodec.rowMajor))
    }

    /**
     * Re-runs only the cells that failed, with the record the user already confirmed.
     *
     * Successful cells are never resubmitted: the server already has them, and a
     * repeat commit would bump `boxRev` again for no reason.
     */
    fun retryFailedBatch() {
        val current = _batch.value ?: return
        val result = current.result ?: return
        val failedPositions = result.failed.map { it.first }
        if (failedPositions.isEmpty()) return
        val record = current.lastRecord ?: return
        _batch.value = current.copy(
            positions = failedPositions.sortedWith(PositionCodec.rowMajor),
            result = null,
            progress = null,
        )
        submitBatch(record)
    }

    /**
     * Commits the same record into every selected empty cell, strictly serial.
     *
     * A target-box conflict stops the run and reports how many cells landed; the
     * caller can then retry only the failed ones. Nothing is rolled back.
     */
    fun submitBatch(record: JsonObject) {
        val current = _batch.value ?: return
        if (_state.value.readOnlyMode) {
            _state.update { it.copy(message = "只读模式已开启，关闭后可放入样本") }
            return
        }
        viewModelScope.launch(guard) {
            _batch.value = current.copy(committing = true, progress = null, lastRecord = record)
            val outcome = container.writer().batchPut(
                boxId = boxId,
                positions = current.positions,
                record = record,
            ) { progress: BatchProgress ->
                _batch.update { existing ->
                    existing?.copy(progress = progress)
                }
            }
            _batch.update { existing ->
                existing?.copy(
                    committing = false,
                    result = BatchResultState(
                        succeeded = outcome.succeeded,
                        failed = outcome.failed,
                        stopReason = outcome.stopReason,
                        repairTaskJson = outcome.repairTaskJson,
                    ),
                )
            }
            if (outcome.repairTaskJson != null) {
                _state.update {
                    it.copy(
                        restoreIncomplete = RestoreState(
                            outcome.stopReason ?: "服务端回滚未完成",
                            outcome.repairTaskJson,
                        ),
                    )
                }
            }
            refreshOnWrite()
        }
    }

    data class BatchUiState(
        val positions: List<String> = emptyList(),
        val committing: Boolean = false,
        val progress: BatchProgress? = null,
        val result: BatchResultState? = null,
        /** The record the user confirmed, reused by [retryFailedBatch]. */
        val lastRecord: JsonObject? = null,
    )

    data class BatchResultState(
        val succeeded: List<String>,
        val failed: List<Pair<String, String>>,
        val stopReason: String?,
        val repairTaskJson: String?,
    )

    private fun parseLabels(raw: String): List<String>? = runCatching {
        container.json.decodeFromString(
            ListSerializer(String.serializer()),
            raw,
        )
    }.getOrNull()

    companion object {
        const val POLL_INTERVAL_MS = 15_000L
    }
}

/** Shared helper so screens can render "3 分钟前" consistently. */
fun BoxEntity.syncedAgo(): String = TimeText.relative(filledAt)
