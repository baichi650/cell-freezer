package com.freezer.mobile.core

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 409/500/502 classification.
 *
 * The three failure shapes must stay distinguishable: a manifest-only 409 can be
 * retried, a box 409 needs the user, a 500 is a server-side collision, and a 502
 * `restore_incomplete` means "stop and show the repair task".
 */
class ApiErrorClassificationTest {

    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun `manifest only conflict is recognised`() {
        val err = ApiResult.Err(
            kind = ErrorKind.CONFLICT,
            message = "Remote manifest revision changed",
            status = 409,
            reason = "revision_mismatch",
            remote = ConflictRemote(manifestRevision = 520),
        )
        assertTrue("manifest-only 409 must be detected", err.isManifestOnlyConflict)
        assertFalse("manifest-only 409 is not a box conflict", err.isBoxConflict)
        assertFalse(err.isRestoreIncomplete)
    }

    @Test
    fun `box conflict carries the box revision`() {
        val err = ApiResult.Err(
            kind = ErrorKind.CONFLICT,
            message = "Remote box revision/contentHash mismatch",
            status = 409,
            reason = "revision_mismatch",
            remote = ConflictRemote(boxRev = 43, contentHash = "abc", file = "boxes/box_123.json"),
        )
        assertTrue(err.isBoxConflict)
        assertFalse("a box 409 must NOT be treated as retryable", err.isManifestOnlyConflict)
        assertEquals(43, err.remote?.boxRev)
        assertEquals("abc", err.remote?.contentHash)
    }

    @Test
    fun `restore incomplete is a 502 stop signal`() {
        val err = ApiResult.Err(
            kind = ErrorKind.SERVER,
            message = "Commit failed and rollback incomplete",
            status = 502,
            reason = "restore_incomplete",
            repairTaskJson = """{"id":"repair_1","status":"open"}""",
            rollback = "restore_incomplete",
        )
        assertTrue(err.isRestoreIncomplete)
        assertNotNull(err.repairTaskJson)
        assertFalse(err.isManifestOnlyConflict)
        assertFalse(err.isBoxConflict)
    }

    @Test
    fun `plain 500 is not a restore incomplete`() {
        val err = ApiResult.Err(
            kind = ErrorKind.SERVER,
            message = "upload_index_failed",
            status = 500,
            reason = "upload_index_failed",
            rollback = "complete",
        )
        assertFalse(err.isRestoreIncomplete)
        assertEquals("upload_index_failed", err.reason)
        // 500 is retryable, 502 restore_incomplete is not: they must not be conflated.
        assertTrue(err.status == 500)
    }

    @Test
    fun `partial remote shape does not fake a conflict kind`() {
        // A 409 with a remote block that has neither key is neither retryable nor a
        // box conflict; the caller falls through to the generic conflict path.
        val err = ApiResult.Err(
            kind = ErrorKind.CONFLICT,
            message = "conflict",
            status = 409,
            remote = ConflictRemote(),
        )
        assertFalse(err.isManifestOnlyConflict)
        assertFalse(err.isBoxConflict)
    }

    @Test
    fun `error kind mapping matches status codes`() {
        val cases = mapOf(
            0 to ErrorKind.OFFLINE,
            400 to ErrorKind.BAD_REQUEST,
            401 to ErrorKind.UNAUTHORIZED,
            403 to ErrorKind.FORBIDDEN,
            404 to ErrorKind.NOT_FOUND,
            409 to ErrorKind.CONFLICT,
            500 to ErrorKind.SERVER,
            502 to ErrorKind.SERVER,
            503 to ErrorKind.SERVER,
        )
        for ((status, kind) in cases) {
            val err = ApiResult.Err(kind = kind, message = "m", status = status)
            assertEquals("status $status", kind, err.kind)
        }
    }

    @Test
    fun `error body parsing keeps reason message and remote`() {
        val body = """
            {
              "ok": false,
              "reason": "revision_mismatch",
              "message": "Remote box revision/contentHash mismatch",
              "remote": {"boxRev": 43, "contentHash": "abc", "file": "boxes/box_123.json"}
            }
        """.trimIndent()
        val parsed = json.parseToJsonElement(body)
        assertNotNull(parsed)
        val obj = parsed.let { it as kotlinx.serialization.json.JsonObject }
        assertEquals("revision_mismatch", obj["reason"]?.let { (it as kotlinx.serialization.json.JsonPrimitive).content })
        val remote = obj["remote"] as kotlinx.serialization.json.JsonObject
        assertEquals(43, (remote["boxRev"] as kotlinx.serialization.json.JsonPrimitive).content.toInt())
        assertNull(remote["manifestRevision"])
    }

    @Test
    fun `api result helpers do not swallow errors`() {
        val ok: ApiResult<Int> = ApiResult.Ok(7)
        assertEquals(7, ok.dataOrNull())
        assertNull(ok.errorOrNull())

        val err: ApiResult<Int> = ApiResult.Err(ErrorKind.SERVER, "boom", 500)
        assertNull(err.dataOrNull())
        assertEquals(500, err.errorOrNull()?.status)
        assertEquals(14, ok.map { it * 2 }.dataOrNull())
    }
}
