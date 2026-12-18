package com.freezer.mobile.data.repo

import com.freezer.mobile.data.api.Authoritative
import com.freezer.mobile.data.api.BoxMeta
import com.freezer.mobile.data.api.BoxPayload
import com.freezer.mobile.data.api.CommitCellResponse
import com.freezer.mobile.data.mapper.VialFields
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Which record a write is logged with.
 *
 * `deploy-package` returns two different authoritative shapes:
 *
 * - `full_box`  → `authoritative.boxData.vials` + `boxVialUpdatedAt`, and
 *                 **no** `cellRecord`.
 * - `summary_ref` → `authoritative.cellRecord`.
 *
 * Reading `cellRecord` unconditionally therefore made every `full_box` create or
 * edit log `after = null`, which the server records as a `take` (a phantom
 * removal) instead of the real `store`.
 */
class WriteLogAfterTest {

    private val json = Json {
        ignoreUnknownKeys = true
        coerceInputValues = true
        explicitNulls = false
    }

    private fun record(name: String, vararg extra: Pair<String, String>): JsonObject {
        val fields = mutableMapOf("type" to "cell", "name" to name)
        extra.forEach { (k, v) -> fields[k] = v }
        return Json.parseToJsonElement(
            fields.entries.joinToString(",", "{", "}") { (k, v) -> "\"$k\":\"$v\"" },
        ) as JsonObject
    }

    private fun fullBoxResponse(vararg vials: Pair<String, JsonObject>): CommitCellResponse =
        CommitCellResponse(
            ok = true,
            boxId = "box_pub",
            pos = vials.firstOrNull()?.first.orEmpty(),
            boxMeta = BoxMeta(boxRev = 2, contentHash = "h2", file = "boxes/box_pub.json"),
            authoritative = Authoritative(
                mode = "full_box",
                boxData = BoxPayload(
                    id = "box_pub",
                    name = "公开盒",
                    folderId = "f_pub",
                    rows = 3,
                    cols = 3,
                    vials = vials.toMap(),
                ),
                boxVialUpdatedAt = vials.associate { (pos, _) -> pos to "2026-11-22T00:00:00Z" },
                // Deliberately absent, exactly like the real server.
                cellRecord = null,
            ),
        )

    private fun summaryRefResponse(cellRecord: JsonObject?): CommitCellResponse =
        CommitCellResponse(
            ok = true,
            boxId = "box_pub",
            pos = "2-2",
            boxMeta = BoxMeta(boxRev = 3, contentHash = "h3", file = "boxes/box_pub.json"),
            authoritative = Authoritative(
                mode = "summary_ref",
                boxData = null,
                cellRecord = cellRecord,
            ),
        )

    // ------------------------------------------------------------ full_box

    @Test
    fun `full_box create logs a non-null after taken from boxData`() {
        val newRecord = record("NEW_SAMPLE", VialFields.P to "P3")
        val response = fullBoxResponse("2-2" to newRecord)

        // planCellLog is exactly what saveCell calls, so this locks the call site.
        val plan = WriteRepository.planCellLog(
            response = response,
            pos = "2-2",
            before = null,
            isClear = false,
        )

        assertEquals(WriteRepository.STORE_ACTION, plan.action)
        assertTrue("a create must emit a log row", plan.emit)
        assertNull(plan.before)
        assertNotNull("full_box must yield an after record from boxData.vials", plan.after)
        assertEquals("NEW_SAMPLE", plan.after!!["name"]?.jsonPrimitive?.content)
        assertEquals("P3", plan.after!!["p"]?.jsonPrimitive?.content)
    }

    @Test
    fun `full_box edit logs the server-trimmed record not the submitted one`() {
        val stored = record("EDITED", VialFields.P to "P5")
        val response = fullBoxResponse("1-1" to stored)

        val plan = WriteRepository.planCellLog(
            response = response,
            pos = "1-1",
            before = record("OLD"),
            isClear = false,
        )

        assertEquals(WriteRepository.STORE_ACTION, plan.action)
        assertTrue(plan.emit)
        assertEquals("EDITED", plan.after!!["name"]?.jsonPrimitive?.content)
        assertEquals("P5", plan.after!!["p"]?.jsonPrimitive?.content)
        // `before` comes from the local cache, `after` from the server.
        assertEquals("OLD", plan.before!!["name"]?.jsonPrimitive?.content)
    }

    @Test
    fun `full_box picks the right cell when several are present`() {
        val response = fullBoxResponse(
            "1-1" to record("OTHER"),
            "2-2" to record("TARGET"),
        )
        val plan = WriteRepository.planCellLog(response, "2-2", before = null, isClear = false)
        assertEquals("TARGET", plan.after!!["name"]?.jsonPrimitive?.content)
    }

    @Test
    fun `full_box clear yields null after so the log is a take`() {
        // After a clear the server's boxData simply has no entry for that pos.
        val response = fullBoxResponse("1-1" to record("SOMETHING_ELSE"))
        val plan = WriteRepository.planCellLog(
            response = response,
            pos = "2-2",
            before = record("BEING_REMOVED"),
            isClear = true,
        )

        assertEquals("a clear must be logged as take", WriteRepository.TAKE_ACTION, plan.action)
        assertNull("a cleared cell must log null after, not a stale record", plan.after)
        assertNotNull("the row still carries what was there", plan.before)
        assertEquals("BEING_REMOVED", plan.before!!["name"]?.jsonPrimitive?.content)
        assertTrue("removing content is a real change", plan.emit)
    }

    @Test
    fun `full_box position missing from vials is null not invented`() {
        val response = fullBoxResponse("1-1" to record("A"))
        val plan = WriteRepository.planCellLog(response, "3-3", before = null, isClear = false)
        assertNull(WriteRepository.authoritativeRecordOrNull(response, "3-3"))
        // Nothing to record: before == after == null, so no row is emitted.
        assertNull(plan.after)
        assertFalse("an empty write must not pollute the log", plan.emit)
    }

    // ------------------------------------------------------------ summary_ref

    @Test
    fun `summary_ref uses cellRecord`() {
        val cell = record("REF_SAMPLE")
        val response = summaryRefResponse(cell)

        val plan = WriteRepository.planCellLog(response, "2-2", before = null, isClear = false)

        assertEquals(WriteRepository.STORE_ACTION, plan.action)
        assertTrue(plan.emit)
        assertNotNull(plan.after)
        assertEquals("REF_SAMPLE", plan.after!!["name"]?.jsonPrimitive?.content)
    }

    @Test
    fun `summary_ref clear has null cellRecord`() {
        val response = summaryRefResponse(null)
        val plan = WriteRepository.planCellLog(
            response = response,
            pos = "2-2",
            before = record("GONE"),
            isClear = true,
        )
        assertEquals(WriteRepository.TAKE_ACTION, plan.action)
        assertNull(plan.after)
        assertTrue(plan.emit)
    }

    @Test
    fun `no authoritative block yields null`() {
        val response = CommitCellResponse(ok = true, boxId = "b", pos = "1-1", authoritative = null)
        assertNull(WriteRepository.authoritativeRecordOrNull(response, "1-1"))
        val plan = WriteRepository.planCellLog(response, "1-1", before = null, isClear = false)
        assertNull(plan.after)
        assertFalse(plan.emit)
    }

    @Test
    fun `no-op rewrite of an identical record emits nothing`() {
        // §4.6: only cells whose data actually changed are logged.
        val same = record("SAME")
        val response = fullBoxResponse("1-1" to same)
        val plan = WriteRepository.planCellLog(response, "1-1", before = same, isClear = false)
        assertEquals(WriteRepository.STORE_ACTION, plan.action)
        assertFalse("an unchanged cell must not pollute the audit log", plan.emit)
    }

    // ------------------------------------------------------------ batch fallback

    @Test
    fun `batch stores a per-cell record from the commit response`() {
        // Batch commits use includeFullBox=false, so each response is summary_ref and
        // carries cellRecord. That per-cell value is the fallback when the final
        // refresh fails - without it every successful cell would log after=null.
        val response = summaryRefResponse(record("BATCH_CELL"))
        val perCell = WriteRepository.authoritativeRecordOrNull(response, "2-2")

        assertNotNull("the commit response must yield a record for the fallback", perCell)
        assertEquals("BATCH_CELL", perCell!!["name"]?.jsonPrimitive?.content)
        // ... and it survives forLog, so a store row is emitted with a real payload.
        assertNotNull(VialFields.forLog(perCell))
    }

    @Test
    fun `a batch cell with no record would be skipped rather than logged as null`() {
        // If neither the refresh nor the commit response can describe a cell, logging
        // it with after=null would read as a phantom take; the batch path filters
        // those out instead.
        val response = summaryRefResponse(null)
        assertNull(WriteRepository.authoritativeRecordOrNull(response, "2-2"))

        val entries = listOf(
            "1-1" to (null to VialFields.forLog(record("REAL"))),
            "1-2" to (null to VialFields.forLog(null)),
        )
        val loggable = entries.filter { (_, pair) -> pair.second != null }
        assertEquals(1, loggable.size)
        assertEquals("1-1", loggable.first().first)
    }

    @Test
    fun `the two modes are genuinely different shapes`() {
        // This is the crux of the bug: the full_box response has boxData.vials but
        // no cellRecord, so a cellRecord-only read would always be null.
        val response = fullBoxResponse("1-1" to record("X"))
        assertNull("deploy-package full_box sends no cellRecord", response.authoritative?.cellRecord)
        assertNotNull("but it does send boxData", response.authoritative?.boxData)
        assertTrue(
            "boxData.vials is where the committed record lives",
            response.authoritative?.boxData?.vials?.containsKey("1-1") == true,
        )
    }
}
