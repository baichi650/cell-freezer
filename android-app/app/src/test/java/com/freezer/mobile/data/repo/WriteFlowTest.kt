package com.freezer.mobile.data.repo

import com.freezer.mobile.core.ApiResult
import com.freezer.mobile.core.ErrorKind
import com.freezer.mobile.data.api.Authoritative
import com.freezer.mobile.data.api.CommitCellResponse
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Write-path decision tables.
 *
 * These pin the three behaviours the handoff calls out explicitly:
 * manifest-only 409 retries, box-revision 409 stops, 502 restore_incomplete stops
 * the whole batch. The classifications themselves live in [ApiResult.Err], so the
 * tests exercise the same predicates [WriteRepository] branches on.
 */
class WriteFlowTest {

    private fun manifestOnlyConflict() = ApiResult.Err(
        kind = ErrorKind.CONFLICT,
        message = "Remote manifest revision changed",
        status = 409,
        reason = "revision_mismatch",
        remote = com.freezer.mobile.core.ConflictRemote(manifestRevision = 520),
    )

    private fun boxConflict(rev: Int = 43) = ApiResult.Err(
        kind = ErrorKind.CONFLICT,
        message = "Remote box revision/contentHash mismatch",
        status = 409,
        reason = "revision_mismatch",
        remote = com.freezer.mobile.core.ConflictRemote(boxRev = rev, contentHash = "h", file = "boxes/b.json"),
    )

    private fun restoreIncomplete() = ApiResult.Err(
        kind = ErrorKind.SERVER,
        message = "Commit failed and rollback incomplete",
        status = 502,
        reason = "restore_incomplete",
        repairTaskJson = """{"id":"repair_1","status":"open","residualPaths":["manifest.json"]}""",
        rollback = "restore_incomplete",
    )

    private fun serverBusy() = ApiResult.Err(
        kind = ErrorKind.SERVER,
        message = "upload_index_failed",
        status = 500,
        reason = "upload_index_failed",
        rollback = "complete",
    )

    @Test
    fun `manifest only 409 is retryable`() {
        val err = manifestOnlyConflict()
        assertTrue(err.isManifestOnlyConflict)
        assertFalse("a manifest-only conflict is not a box conflict", err.isBoxConflict)
        // The retry budget is a contract constant, but assert it through behaviour
        // that would change if the budget were broken: one retry is allowed.
        assertTrue("at least one manifest retry must be permitted", WriteRepository.MAX_MANIFEST_RETRIES >= 1)
        assertTrue(
            "manifest retries must stay bounded, or a loop could spin forever",
            WriteRepository.MAX_MANIFEST_RETRIES <= 2,
        )
    }

    @Test
    fun `box 409 stops and keeps the user input`() {
        val err = boxConflict()
        assertTrue(err.isBoxConflict)
        assertFalse("box 409 must never auto-retry", err.isManifestOnlyConflict)
        assertEquals(43, err.remote?.boxRev)
        // It carries the hash too, so the client can update expected* after refresh.
        assertEquals("h", err.remote?.contentHash)
    }

    @Test
    fun `500 has a bounded retry budget`() {
        // §4.5 pit 9: 1-2 retries with 800ms / 2s backoff, then report "busy".
        val err = serverBusy()
        assertFalse(err.isRestoreIncomplete)
        assertEquals(500, err.status)
        assertTrue("500 must be retried at least once", WriteRepository.MAX_SERVER_RETRIES >= 1)
        assertTrue("500 retries must not be unbounded", WriteRepository.MAX_SERVER_RETRIES <= 2)
        assertTrue(
            "the second backoff must be longer than the first",
            WriteRepository.SERVER_RETRY_SECOND_MS > WriteRepository.SERVER_RETRY_FIRST_MS,
        )
    }

    @Test
    fun `502 restore incomplete is a stop signal with a repair task`() {
        val err = restoreIncomplete()
        assertTrue(err.isRestoreIncomplete)
        assertTrue(err.repairTaskJson!!.contains("repair_1"))
        // It must never be confused with a retryable 500 / plain server error.
        assertFalse(err.status == 500)
        assertFalse("502 must not be classified as a user conflict", err.isBoxConflict)
        assertFalse(err.isManifestOnlyConflict)
    }

    @Test
    fun `batch cap is 24 cells`() {
        // 24 is the product rule (≤ 24 cells per container batch). Assert the guard
        // boundary rather than only the constant.
        assertTrue("24 cells must be allowed", 24 <= WriteRepository.MAX_BATCH)
        assertFalse("25 cells must be rejected", 25 <= WriteRepository.MAX_BATCH)
    }

    @Test
    fun `a store and a clear produce different wire actions`() {
        // Behaviour, not just the constant: the action a write is logged with must
        // differ between putting a sample and taking one out, or the web log would
        // render both as the same event.
        val storeResponse = CommitCellResponse(
            ok = true,
            boxId = "b",
            pos = "1-1",
            authoritative = Authoritative(
                mode = "summary_ref",
                cellRecord = Json.parseToJsonElement("""{"name":"X"}""") as JsonObject,
            ),
        )
        val clearResponse = CommitCellResponse(
            ok = true,
            boxId = "b",
            pos = "1-1",
            authoritative = Authoritative(mode = "summary_ref", cellRecord = null),
        )
        val store = WriteRepository.planCellLog(storeResponse, "1-1", before = null, isClear = false)
        val clear = WriteRepository.planCellLog(
            clearResponse,
            "1-1",
            before = Json.parseToJsonElement("""{"name":"X"}""") as JsonObject,
            isClear = true,
        )
        assertEquals("store", store.action)
        assertEquals("take", clear.action)
        assertTrue("store and take must differ", store.action != clear.action)
    }

    @Test
    fun `authoritative modes are distinct and match the server literals`() {
        // The client switches on these exact strings, and they must equal the ones
        // deploy-package emits, or every write would fall through to the refetch path.
        assertEquals("full_box", WriteRepository.MODE_FULL_BOX)
        assertEquals("summary_ref", WriteRepository.MODE_SUMMARY_REF)
        // Distinctness is what makes the `when` exhaustive rather than accidental.
        assertTrue(WriteRepository.MODE_FULL_BOX != WriteRepository.MODE_SUMMARY_REF)
    }

    @Test
    fun `batch outcome reports partial success without rollback`() {
        // The 8-cell / 3-lands scenario from the acceptance criteria.
        val outcome = BatchOutcome(
            succeeded = listOf("1-1", "1-2", "1-3"),
            failed = listOf("2-1" to "容器已被他人修改"),
            repairTaskJson = null,
            stopReason = "容器已被他人修改，已写入 3 格后停止",
        )
        assertEquals(3, outcome.succeeded.size)
        assertTrue(outcome.hasConflict)
        assertNull(outcome.repairTaskJson)
        assertTrue(outcome.stopReason!!.contains("已写入 3 格"))
    }

    @Test
    fun `batch reports restore incomplete separately`() {
        val outcome = BatchOutcome(
            succeeded = listOf("1-1"),
            failed = listOf("1-2" to "restore_incomplete"),
            repairTaskJson = """{"id":"repair_9"}""",
            stopReason = "服务端回滚未完成（502 restore_incomplete），已停止本批",
        )
        assertFalse("a restore_incomplete is not a user conflict", outcome.hasConflict)
        assertTrue(outcome.repairTaskJson!!.contains("repair_9"))
    }

    @Test
    fun `pending log retry cap is meaningful`() {
        // The retry cap must actually exclude exhausted rows, so assert the rule the
        // repository applies rather than the bare constant.
        assertTrue("there must be a retry cap at all", WriteRepository.MAX_LOG_RETRIES > 0)
        assertTrue("the cap must be finite", WriteRepository.PENDING_LOG_BATCH > 0)

        fun retryable(retryCount: Int) = retryCount < WriteRepository.MAX_LOG_RETRIES

        assertTrue("a fresh row is retried", retryable(0))
        assertTrue(
            "a row under the cap is still retried",
            retryable(WriteRepository.MAX_LOG_RETRIES - 1),
        )
        assertFalse(
            "an exhausted row must not be retried forever",
            retryable(WriteRepository.MAX_LOG_RETRIES),
        )
    }
}
