package com.freezer.mobile.data.repo

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Guard against the incident that made the whole library unopenable:
 * a malformed `vialUpdatedAt` (the GLOBAL table handed back for one box) was persisted
 * verbatim, one row grew to 2.4 MB, and `SELECT *` then threw
 * `SQLiteBlobTooBigException: Row too big to fit into CursorWindow`, which killed every
 * container list and left the UI on "正在同步…" with a GREEN sync badge.
 *
 * The DAO projection is what actually prevents that (list queries no longer read the big
 * column); this suite pins the second layer, which stops the column from growing in the
 * first place.
 */
class VialUpdatedAtGuardTest {

    private val boxId = "box_123"

    // ------------------------------------------------------------ ownership filter

    @Test
    fun `keeps this box's prefixed entries`() {
        val raw = mapOf(
            "box_123::1-1" to "2026-03-01T00:00:00Z",
            "box_123::1-2" to "2026-03-02T00:00:00Z",
        )
        assertEquals(raw, VialUpdatedAtGuard.ownVialUpdatedAt(boxId, raw))
    }

    @Test
    fun `keeps bare position keys because they are already scoped to the box`() {
        val raw = mapOf("1-1" to "2026-03-01T00:00:00Z")
        assertEquals(raw, VialUpdatedAtGuard.ownVialUpdatedAt(boxId, raw))
    }

    @Test
    fun `drops other boxes' entries - the actual malformed payload`() {
        // This is the shape that caused the incident: one box receiving the GLOBAL table.
        val global = buildMap {
            for (box in listOf("box_123", "box_999", "box_777")) {
                for (pos in listOf("1-1", "1-2", "2-1")) {
                    put("$box::$pos", "2026-03-01T00:00:00Z")
                }
            }
        }
        val own = VialUpdatedAtGuard.ownVialUpdatedAt(boxId, global)
        assertEquals(3, own.size)
        assertTrue("every surviving key must belong to this box", own.keys.all { it.startsWith("$boxId::") })
    }

    @Test
    fun `empty and null collapse to an empty map`() {
        assertEquals(emptyMap<String, String>(), VialUpdatedAtGuard.ownVialUpdatedAt(boxId, null))
        assertEquals(emptyMap<String, String>(), VialUpdatedAtGuard.ownVialUpdatedAt(boxId, emptyMap()))
    }

    @Test
    fun `a foreign-only payload yields nothing to store`() {
        val other = mapOf("box_999::1-1" to "t")
        assertTrue(VialUpdatedAtGuard.ownVialUpdatedAt(boxId, other).isEmpty())
    }

    // ------------------------------------------------------------ size ceiling

    @Test
    fun `a legitimate per-box payload is within limit`() {
        // 144 positions of `"1-1":"2026-03-01T00:00:00Z"` is ~7 KB; well under the ceiling.
        val encoded = buildString {
            append('{')
            for (i in 1..144) {
                if (i > 1) append(',')
                append("\"${i / 12 + 1}-${i % 12 + 1}\":\"2026-03-01T00:00:00Z\"")
            }
            append('}')
        }
        assertTrue(encoded.length < VialUpdatedAtGuard.MAX_VIAL_UPDATED_AT_CHARS)
        assertTrue(VialUpdatedAtGuard.isWithinLimit(encoded))
    }

    @Test
    fun `the real 2_4 MB payload is rejected`() {
        // Shape and magnitude of the row that broke the library.
        val huge = "x".repeat(2_441_810)
        assertFalse(VialUpdatedAtGuard.isWithinLimit(huge))
    }

    @Test
    fun `the boundary is inclusive and null is never acceptable`() {
        val atLimit = "x".repeat(VialUpdatedAtGuard.MAX_VIAL_UPDATED_AT_CHARS)
        assertTrue(VialUpdatedAtGuard.isWithinLimit(atLimit))
        assertFalse(VialUpdatedAtGuard.isWithinLimit(atLimit + "x"))
        assertFalse("a null column must not be treated as storable", VialUpdatedAtGuard.isWithinLimit(null))
    }

    @Test
    fun `the ceiling is small enough to stay under a CursorWindow and large enough for real data`() {
        // 2 MB is the classic CursorWindow limit; keeping rows well below it is the point.
        assertTrue(
            "ceiling must be far below 2 MB so a single row can never fill a CursorWindow",
            VialUpdatedAtGuard.MAX_VIAL_UPDATED_AT_CHARS < 2 * 1024 * 1024,
        )
        assertTrue(
            "ceiling must leave room for a legitimate 144-position box",
            VialUpdatedAtGuard.MAX_VIAL_UPDATED_AT_CHARS > 64 * 1024,
        )
    }
}
