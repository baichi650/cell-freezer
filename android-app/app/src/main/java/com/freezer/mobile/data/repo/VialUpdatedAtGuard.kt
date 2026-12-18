package com.freezer.mobile.data.repo

/**
 * Defensive handling of `vialUpdatedAt` before it is persisted into a box row.
 *
 * WHY: `BoxEntity.vialUpdatedAtJson` is unbounded TEXT. An imported backup whose
 * `vialUpdatedAt` had the wrong shape made the server return the GLOBAL table for a single
 * box; it was stored verbatim, one row grew to 2.4 MB, and `SELECT *` then threw
 * `SQLiteBlobTooBigException` which took down every container list.
 *
 * Two layers, both pure so they are testable off-device:
 *  1. [ownVialUpdatedAt] keeps only the entries belonging to this box;
 *  2. [MAX_VIAL_UPDATED_AT_CHARS] is a hard ceiling - dropping the column is always preferable
 *     to an unbounded row (these timestamps only drive an "updated" hint).
 */
object VialUpdatedAtGuard {

    /**
     * Hard size ceiling for the encoded column.
     *
     * 256 KB is ~100x any legitimate payload (a 144-position box of `pos -> ISO timestamp`
     * pairs is ~7 KB), so anything above it is malformed rather than merely large.
     */
    const val MAX_VIAL_UPDATED_AT_CHARS = 256 * 1024

    /**
     * Keeps only entries that belong to [boxId].
     *
     * Accepts both shapes the server has used:
     *  - `boxId::pos` (global map) -> kept only when the prefix matches this box;
     *  - bare `pos` (per-box map) -> always kept, since it is scoped to this box by contract.
     *
     * A key with a DIFFERENT box's prefix is dropped: that is exactly the malformed global
     * table that caused the incident.
     */
    fun ownVialUpdatedAt(boxId: String, raw: Map<String, String>?): Map<String, String> {
        if (raw.isNullOrEmpty()) return emptyMap()
        return raw.filterKeys { key ->
            val sep = key.indexOf("::")
            if (sep < 0) true else key.substring(0, sep) == boxId
        }
    }

    /** True when [encoded] is small enough to persist; false means "drop the column". */
    fun isWithinLimit(encoded: String?): Boolean =
        encoded != null && encoded.length <= MAX_VIAL_UPDATED_AT_CHARS
}
