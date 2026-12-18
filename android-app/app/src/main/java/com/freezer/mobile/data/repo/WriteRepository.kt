package com.freezer.mobile.data.repo

import com.freezer.mobile.core.ApiResult
import com.freezer.mobile.core.ErrorKind
import com.freezer.mobile.core.TimeText
import com.freezer.mobile.data.api.CellChangeLog
import com.freezer.mobile.data.api.CommitCellBody
import com.freezer.mobile.data.api.CommitCellResponse
import com.freezer.mobile.data.api.FreezerApi
import com.freezer.mobile.data.api.LogAppendBody
import com.freezer.mobile.data.db.FreezerDb
import com.freezer.mobile.data.db.PendingLogEntity
import com.freezer.mobile.data.mapper.VialFields
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

/**
 * Every write in the app goes through this repository.
 *
 * Contract points that are NOT negotiable:
 * - One process-wide [writeMutex]. The server locks per box but shares one
 *   manifest/index file, so concurrent writes from this device would collide and
 *   produce 500/502 false failures. App serialisation is mandatory.
 * - `expectedBoxRev` + `expectedContentHash` on every write.
 * - The record submitted is the COMPLETE record (form merged onto the original
 *   JSON), never a field delta.
 * - `409` with only `remote.manifestRevision` → re-GET and retry once if this
 *   box's own revision is unchanged. `409` with `remote.boxRev` → conflict.
 * - `500` → retry 1–2 times with backoff after refreshing the box revision.
 *   `502 restore_incomplete` → stop, surface `repairTask`, never retry.
 * - `POST /api/logs` runs only AFTER a successful commit; a log failure is
 *   stored in `pending_logs` and never rolls the sample data back.
 * - `actor` is never sent; the server stamps it from the session.
 */
class WriteRepository(
    private val db: FreezerDb,
    private val api: FreezerApi,
    private val catalog: CatalogRepository,
    private val json: Json,
    /** Invoked when a log append is rejected with 401, so the host can re-login. */
    private val onUnauthorizedCallback: (() -> Unit)? = null,
) {
    /** The single app-wide write lock (commit, clear, batch, log retry). */
    private val writeMutex = Mutex()

    // ------------------------------------------------------------------ single cell

    suspend fun saveCell(
        boxId: String,
        pos: String,
        record: JsonObject,
        action: String,
        includeFullBox: Boolean = true,
    ): WriteOutcome = writeMutex.withLock {
        val box = db.boxDao().byId(boxId)
            ?: return@withLock WriteOutcome.Failed(
                ApiResult.Err(ErrorKind.NOT_FOUND, "容器不在本地缓存中，请先刷新", 404),
            )

        val before = readVial(boxId, pos)
        val isClear = action == CLEAR_ACTION || !VialFields.hasContent(record)

        // A clear that clears nothing is a no-op, not an error.
        if (isClear && before == null) {
            return@withLock WriteOutcome.NoOp
        }

        val attempted = submitOnce(
            boxId = boxId,
            pos = pos,
            record = if (isClear) null else record,
            boxRev = box.boxRev,
            contentHash = box.contentHash,
            includeFullBox = includeFullBox,
            clear = isClear,
        )

        when (attempted) {
            is ApiResult.Ok -> {
                // Every decision about the log row is made by the pure `planCellLog`,
                // which is unit-tested directly. Keeping `saveCell` as a thin caller
                // is what stops the `after` source from silently regressing.
                val plan = planCellLog(
                    response = attempted.data,
                    pos = pos,
                    before = before,
                    isClear = isClear,
                )
                applySuccessfulWrite(boxId, attempted.data)
                if (plan.emit) {
                    appendLogOrQueue(
                        boxId = boxId,
                        entries = listOf(pos to (plan.before to plan.after)),
                        action = plan.action,
                        batchId = null,
                        batchSize = null,
                        batchKind = null,
                    )
                }
                WriteOutcome.Saved(attempted.data)
            }

            is ApiResult.Err -> classifyFailure(boxId, attempted)
        }
    }

    /**
     * One commit attempt with the retry ladder the contract prescribes.
     *
     * 500  → refresh box revision, retry (max [MAX_SERVER_RETRIES]).
     * manifest-only 409 → refresh box; if `boxRev`/`contentHash` unchanged, retry.
     * box 409 / 502 / everything else → returned verbatim to the caller.
     */
    private suspend fun submitOnce(
        boxId: String,
        pos: String,
        record: JsonObject?,
        boxRev: Int,
        contentHash: String,
        includeFullBox: Boolean,
        clear: Boolean,
    ): ApiResult<CommitCellResponse> {
        var currentRev = boxRev
        var currentHash = contentHash
        var serverRetries = 0
        var manifestRetries = 0

        while (true) {
            val body = CommitCellBody(
                boxId = boxId,
                pos = pos,
                expectedBoxRev = currentRev,
                expectedContentHash = currentHash,
                includeFullBox = includeFullBox,
                record = record,
            )
            val result = if (clear) api.clearCell(body) else api.commitCell(body)

            when {
                result is ApiResult.Ok -> return result

                result is ApiResult.Err && result.isRestoreIncomplete ->
                    // 502 restore_incomplete: stop, do not retry.
                    return result

                result is ApiResult.Err && result.status == 500 && serverRetries < MAX_SERVER_RETRIES -> {
                    serverRetries++
                    delay(if (serverRetries == 1) SERVER_RETRY_FIRST_MS else SERVER_RETRY_SECOND_MS)
                    val refreshed = catalog.refreshBox(boxId)
                    if (refreshed is ApiResult.Ok) {
                        currentRev = refreshed.data.meta?.boxRev ?: currentRev
                        currentHash = refreshed.data.meta?.contentHash ?: currentHash
                    }
                }

                result is ApiResult.Err && result.isManifestOnlyConflict && manifestRetries < MAX_MANIFEST_RETRIES -> {
                    manifestRetries++
                    when (val refreshed = catalog.refreshBox(boxId)) {
                        is ApiResult.Err -> return refreshed
                        is ApiResult.Ok -> {
                            val freshRev = refreshed.data.meta?.boxRev ?: currentRev
                            val freshHash = refreshed.data.meta?.contentHash ?: currentHash
                            if (freshRev != currentRev || freshHash != currentHash) {
                                // The target box moved too: report it as a box conflict.
                                return ApiResult.Err(
                                    kind = ErrorKind.CONFLICT,
                                    message = "容器已被他人修改",
                                    status = 409,
                                    reason = "revision_mismatch",
                                    remote = com.freezer.mobile.core.ConflictRemote(
                                        boxRev = freshRev,
                                        contentHash = freshHash,
                                        manifestRevision = result.remote?.manifestRevision,
                                    ),
                                )
                            }
                            // Only the library moved; this box is untouched, so retry
                            // with the freshly observed revision.
                            currentRev = freshRev
                            currentHash = freshHash
                        }
                    }
                }

                else -> return result
            }
        }
    }

    private suspend fun classifyFailure(boxId: String, error: ApiResult.Err): WriteOutcome = when {
        error.isRestoreIncomplete -> WriteOutcome.RestoreIncomplete(
            message = error.message,
            repairTaskJson = error.repairTaskJson,
        )

        error.isBoxConflict || (error.status == 409) -> WriteOutcome.Conflict(
            message = error.message,
            remoteRev = error.remote?.boxRev,
            remoteHash = error.remote?.contentHash,
        )

        error.status == 500 -> WriteOutcome.ServerBusy(error.message)

        error.kind == ErrorKind.UNAUTHORIZED -> WriteOutcome.Unauthorized(error.message)

        error.kind == ErrorKind.NOT_FOUND -> WriteOutcome.NotFound(error.message)

        else -> WriteOutcome.Failed(error)
    }

    // ------------------------------------------------------------------ batch

    /**
     * Puts the same record into up to [MAX_BATCH] EMPTY cells of one box.
     *
     * Cells are committed strictly one after another under the global write lock.
     * A target-box `409` stops the batch and reports how many cells were already
     * written; a manifest-only `409` continues; `500` retries only the current
     * cell; `502 restore_incomplete` stops the whole batch. Nothing is rolled back
     * - the caller may retry just the failed cells.
     */
    suspend fun batchPut(
        boxId: String,
        positions: List<String>,
        record: JsonObject,
        onProgress: (BatchProgress) -> Unit = {},
    ): BatchOutcome = writeMutex.withLock {
        if (positions.isEmpty()) return@withLock BatchOutcome(emptyList(), emptyList(), null, stopReason = null)
        if (positions.size > MAX_BATCH) {
            return@withLock BatchOutcome(
                succeeded = emptyList(),
                failed = positions.drop(MAX_BATCH).map { it to "单批最多 $MAX_BATCH 格" },
                repairTaskJson = null,
                stopReason = "单批最多 $MAX_BATCH 格，请分批放入",
            )
        }

        val box = db.boxDao().byId(boxId)
            ?: return@withLock BatchOutcome(
                succeeded = emptyList(),
                failed = positions.map { it to "容器不在本地缓存中" },
                repairTaskJson = null,
                stopReason = "容器不在本地缓存中，请先刷新",
            )

        var rev = box.boxRev
        var hash = box.contentHash
        val succeeded = ArrayList<String>()
        val failed = ArrayList<Pair<String, String>>()
        /** Per-cell authoritative record, captured from each commit response. */
        val perCell = LinkedHashMap<String, JsonObject>()
        var repairTask: String? = null
        var stopReason: String? = null
        var index = 0

        for (pos in positions) {
            index++
            onProgress(BatchProgress(position = pos, index = index, total = positions.size))

            val submit = submitOnce(
                boxId = boxId,
                pos = pos,
                record = record,
                boxRev = rev,
                contentHash = hash,
                includeFullBox = false,
                clear = false,
            )

            when (submit) {
                is ApiResult.Ok -> {
                    rev = submit.data.boxMeta.boxRev
                    hash = submit.data.boxMeta.contentHash
                    succeeded.add(pos)
                    // Remember this cell's own authoritative record. Every batch commit
                    // uses includeFullBox=false, so this is usually the response's
                    // cellRecord; it is the fallback if the final refresh fails.
                    authoritativeRecordOrNull(submit.data, pos)?.let { perCell[pos] = it }
                    onProgress(BatchProgress(position = pos, index = index, total = positions.size, ok = true))
                }

                is ApiResult.Err -> {
                    val text = submit.message
                    failed.add(pos to text)
                    onProgress(BatchProgress(position = pos, index = index, total = positions.size, ok = false))
                    when {
                        submit.isRestoreIncomplete -> {
                            repairTask = submit.repairTaskJson
                            stopReason = "服务端回滚未完成（502 restore_incomplete），已停止本批；剩余孔位未写入"
                            break
                        }

                        submit.isBoxConflict -> {
                            stopReason = "容器已被他人修改，已写入 ${succeeded.size} 格后停止"
                            break
                        }

                        submit.kind == ErrorKind.UNAUTHORIZED -> {
                            stopReason = "登录状态已失效，已写入 ${succeeded.size} 格后停止"
                            break
                        }

                        else -> {
                            // Single-cell failure (403, 404, exhausted 500 retries):
                            // record it and keep going with the remaining cells.
                            val refreshed = catalog.refreshBox(boxId)
                            if (refreshed is ApiResult.Ok) {
                                rev = refreshed.data.meta?.boxRev ?: rev
                                hash = refreshed.data.meta?.contentHash ?: hash
                            }
                        }
                    }
                }
            }
        }

        // One refresh gives the authoritative `vials` used as each log row's `after`.
        // It can fail (offline right after the last cell) - hence the per-cell fallback
        // collected during the loop, so a successful write never logs `after = null`
        // just because this one GET failed.
        var authoritative: Map<String, JsonObject> = emptyMap()
        val refreshed = catalog.refreshBox(boxId)
        if (refreshed is ApiResult.Ok) {
            authoritative = refreshed.data.box.vials
        }

        if (succeeded.isNotEmpty()) {
            val batchId = "b_" + System.currentTimeMillis()
            val entries = succeeded.map { pos ->
                // Prefer the refreshed snapshot; fall back to what that cell's own
                // commit response said, which is equally authoritative.
                val after = authoritative[pos] ?: perCell[pos]
                pos to (null to after)
            }
            // Only log cells we can actually describe; a row with `after = null` would
            // read as a phantom take.
            val loggable = entries.filter { (_, pair) -> pair.second != null }
            if (loggable.isNotEmpty()) {
                appendLogOrQueue(
                    boxId = boxId,
                    entries = loggable,
                    action = STORE_ACTION,
                    batchId = batchId,
                    batchSize = loggable.size,
                    batchKind = STORE_ACTION,
                )
            }
        }

        BatchOutcome(
            succeeded = succeeded,
            failed = failed,
            repairTaskJson = repairTask,
            stopReason = stopReason,
        )
    }

    // ------------------------------------------------------------------ logging

    /**
     * Sends one `POST /api/logs` batch. On failure every row is parked in
     * `pending_logs`; the sample data is never rolled back.
     */
    private suspend fun appendLogOrQueue(
        boxId: String,
        entries: List<Pair<String, Pair<JsonObject?, JsonObject?>>>,
        action: String,
        batchId: String?,
        batchSize: Int?,
        batchKind: String?,
    ) {
        val box = db.boxDao().byId(boxId) ?: return
        val folders = catalog.foldersById()
        val folderPath = VialFields.folderPath(box.folderId, folders)
        val at = TimeText.nowIso()

        val rows = entries.map { (pos, beforeAfter) ->
            val (before, after) = beforeAfter
            CellChangeLog(
                at = at,
                action = action,
                boxId = boxId,
                boxName = box.name,
                folderId = box.folderId,
                folderPath = folderPath,
                pos = pos,
                before = VialFields.forLog(before),
                after = VialFields.forLog(after),
                batchId = batchId,
                batchSize = batchSize,
                batchKind = batchKind,
            )
        }
        if (rows.isEmpty()) return

        when (val result = api.appendLogs(LogAppendBody(cellChangeLogs = rows))) {
            is ApiResult.Ok -> {
                if (!result.data.ok) {
                    queueLogs(rows, result.data.message.ifBlank { "logs rejected" })
                }
            }

            is ApiResult.Err -> {
                // Any failure - including 401 - parks the rows rather than dropping
                // them: the sample data is already committed, and an audit row lost
                // here can never be reconstructed. A 401 also forces re-login, after
                // which the rows will be retried.
                if (result.kind == ErrorKind.UNAUTHORIZED) {
                    onUnauthorizedCallback?.invoke()
                }
                queueLogs(rows, result.message)
            }
        }
    }

    private suspend fun queueLogs(rows: List<CellChangeLog>, error: String) {
        val now = System.currentTimeMillis()
        db.pendingLogDao().insertAll(
            rows.map { row ->
                PendingLogEntity(
                    boxId = row.boxId,
                    pos = row.pos,
                    payloadJson = json.encodeToString(CellChangeLog.serializer(), row),
                    createdAt = now,
                    retryCount = 0,
                    lastError = error,
                )
            },
        )
    }

    /**
     * Retries parked log rows. Called when the home screen loads (which also covers
     * "returned to the foreground") and from the Settings retry row. It is
     * deliberately NOT called before every write: a failing log endpoint would
     * otherwise add latency to each save for no benefit.
     *
     * Rows that already failed [MAX_LOG_RETRIES] times are skipped (not deleted):
     * they stay counted in Settings so the user can see something is stuck, but a
     * permanently failing row must not block the healthy ones behind it.
     */
    suspend fun retryPendingLogs(): Int = writeMutex.withLock {
        val pending = db.pendingLogDao().oldest(PENDING_LOG_BATCH)
            .filter { it.retryCount < MAX_LOG_RETRIES }
        if (pending.isEmpty()) return@withLock 0

        val rows = pending.mapNotNull { row ->
            runCatching { json.decodeFromString(CellChangeLog.serializer(), row.payloadJson) }.getOrNull()
        }
        if (rows.isEmpty()) {
            db.pendingLogDao().deleteByIds(pending.map { it.id })
            return@withLock 0
        }

        when (val result = api.appendLogs(LogAppendBody(cellChangeLogs = rows))) {
            is ApiResult.Ok -> {
                if (result.data.ok) {
                    db.pendingLogDao().deleteByIds(pending.map { it.id })
                    rows.size
                } else {
                    db.pendingLogDao().markFailed(pending.map { it.id }, result.data.message)
                    0
                }
            }

            is ApiResult.Err -> {
                db.pendingLogDao().markFailed(pending.map { it.id }, result.message)
                0
            }
        }
    }

    suspend fun pendingLogCount(): Int = db.pendingLogDao().count()

    suspend fun pendingLogRows(): List<PendingLogEntity> = db.pendingLogDao().oldest(PENDING_LOG_BATCH)

    // ------------------------------------------------------------------ drafts

    suspend fun saveDraft(boxId: String, pos: String, record: JsonObject, boxRev: Int, contentHash: String) {
        db.draftDao().upsert(
            com.freezer.mobile.data.db.DraftEntity(
                key = "$boxId::$pos",
                boxId = boxId,
                pos = pos,
                recordJson = json.encodeToString(JsonObject.serializer(), record),
                baseBoxRev = boxRev,
                baseContentHash = contentHash,
                createdAt = System.currentTimeMillis(),
            ),
        )
    }

    suspend fun loadDraft(boxId: String, pos: String): JsonObject? {
        val draft = db.draftDao().byKey("$boxId::$pos") ?: return null
        return runCatching { json.decodeFromString(JsonObject.serializer(), draft.recordJson) }.getOrNull()
    }

    suspend fun deleteDraft(boxId: String, pos: String) {
        db.draftDao().delete(boxId, pos)
    }

    suspend fun pendingDraftCount(): Int = db.draftDao().all().size

    // ------------------------------------------------------------------ helpers

    private suspend fun readVial(boxId: String, pos: String): JsonObject? {
        val entity = db.boxDao().byId(boxId) ?: return null
        val text = entity.vialsJson ?: return null
        val vials = runCatching { json.decodeFromString(JsonObject.serializer(), text) }.getOrNull() ?: return null
        return vials[pos] as? JsonObject
    }

    /**
     * Caches the post-write state: `full_box` replaces the local snapshot directly,
     * `summary_ref` re-reads the box because the server did not send the payload.
     */
    private suspend fun applySuccessfulWrite(
        boxId: String,
        response: CommitCellResponse,
    ) {
        val authoritative = response.authoritative
        when (authoritative?.mode) {
            MODE_FULL_BOX -> {
                val boxData = authoritative.boxData
                if (boxData != null) {
                    catalog.storeFullBox(
                        boxId = boxId,
                        box = boxData,
                        meta = response.boxMeta,
                        vialUpdatedAt = authoritative.boxVialUpdatedAt,
                    )
                } else {
                    catalog.refreshBox(boxId)
                }
            }

            MODE_SUMMARY_REF -> {
                catalog.refreshBox(boxId)
            }

            else -> {
                catalog.refreshBox(boxId)
            }
        }
        // Keep the local rev/hash aligned even if the refresh failed.
        val cached = db.boxDao().byId(boxId)
        if (cached != null && (cached.boxRev != response.boxMeta.boxRev || cached.contentHash != response.boxMeta.contentHash)) {
            db.boxDao().upsert(
                cached.copy(
                    boxRev = response.boxMeta.boxRev,
                    contentHash = response.boxMeta.contentHash,
                ),
            )
        }
    }

    companion object {
        const val MAX_BATCH = 24
        const val MAX_SERVER_RETRIES = 2
        const val MAX_MANIFEST_RETRIES = 1
        const val SERVER_RETRY_FIRST_MS = 800L
        const val SERVER_RETRY_SECOND_MS = 2_000L
        const val MAX_LOG_RETRIES = 10
        const val PENDING_LOG_BATCH = 500
        const val MODE_FULL_BOX = "full_box"
        const val MODE_SUMMARY_REF = "summary_ref"
        const val STORE_ACTION = "store"
        const val TAKE_ACTION = "take"
        const val CLEAR_ACTION = "clear"

        /**
         * Resolves the authoritative post-write record for [pos].
         *
         * `deploy-package` sends `authoritative.boxData.vials` (and no
         * `cellRecord`) for `full_box`, and `authoritative.cellRecord` for
         * `summary_ref`. Keeping this as one pure function is what makes the
         * distinction testable without a live server.
         */
        internal fun authoritativeRecordOrNull(
            response: CommitCellResponse,
            pos: String,
        ): JsonObject? {
            val authoritative = response.authoritative ?: return null
            return when (authoritative.mode) {
                MODE_FULL_BOX -> authoritative.boxData?.vials?.get(pos)
                MODE_SUMMARY_REF -> authoritative.cellRecord
                else -> authoritative.cellRecord ?: authoritative.boxData?.vials?.get(pos)
            }
        }

        /**
         * Decides the audit row for one successful single-cell write.
         *
         * This is the whole log decision - action, `before`, `after`, and whether a
         * row is emitted at all - expressed as a pure function so it can be tested
         * without Room or a server. [WriteRepository.saveCell] only calls it, which
         * is what prevents the `after` source from regressing unnoticed:
         * `full_box` responses carry no `cellRecord`, so reading it there would make
         * every create/edit log `after = null` (a phantom `take`).
         */
        internal fun planCellLog(
            response: CommitCellResponse,
            pos: String,
            before: JsonObject?,
            isClear: Boolean,
        ): CellLogPlan {
            val after = authoritativeRecordOrNull(response, pos)?.let { VialFields.forLog(it) }
            val previous = VialFields.forLog(before)
            return CellLogPlan(
                action = if (isClear) TAKE_ACTION else STORE_ACTION,
                before = previous,
                after = after,
                // §4.6: only log cells whose data actually changed, so no-op writes
                // do not pollute the audit trail.
                emit = previous != after,
            )
        }
    }
}

/**
 * The audit row a successful single-cell write should produce.
 *
 * Separated from [WriteRepository] so the decision can be asserted directly:
 * [action], [before], [after] and whether to emit at all.
 */
data class CellLogPlan(
    val action: String,
    val before: JsonObject?,
    val after: JsonObject?,
    val emit: Boolean,
)

/** Result of one single-cell write, already classified per contract. */
sealed interface WriteOutcome {    data class Saved(val response: CommitCellResponse) : WriteOutcome

    data object NoOp : WriteOutcome

    /** `409`: this box moved. Keep the user's input and show the conflict sheet. */
    data class Conflict(
        val message: String,
        val remoteRev: Int?,
        val remoteHash: String?,
    ) : WriteOutcome

    /** `500` after the retry ladder: the server is busy, not a data conflict. */
    data class ServerBusy(val message: String) : WriteOutcome

    /** `502 restore_incomplete`: writing stopped; the repair task must be shown. */
    data class RestoreIncomplete(
        val message: String,
        val repairTaskJson: String?,
    ) : WriteOutcome

    data class Unauthorized(val message: String) : WriteOutcome

    data class NotFound(val message: String) : WriteOutcome

    data class Failed(val error: ApiResult.Err) : WriteOutcome
}

data class BatchProgress(
    val position: String,
    val index: Int,
    val total: Int,
    val ok: Boolean? = null,
)

data class BatchOutcome(
    val succeeded: List<String>,
    val failed: List<Pair<String, String>>,
    val repairTaskJson: String?,
    val stopReason: String?,
) {
    val hasConflict: Boolean get() = stopReason?.contains("他人修改") == true
}
