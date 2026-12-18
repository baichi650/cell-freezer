package com.freezer.mobile.data.db

/**
 * A container row WITHOUT the two unbounded JSON columns.
 *
 * WHY this exists: `BoxEntity.vialsJson` / `vialUpdatedAtJson` are unbounded TEXT. A single
 * malformed row - the real case that triggered this was a 2.4 MB `vialUpdatedAtJson` written
 * by an imported backup whose `vialUpdatedAt` had the wrong shape - makes `SELECT *` throw
 * `SQLiteBlobTooBigException: Row too big to fit into CursorWindow` and takes down the WHOLE
 * list query, not just that row. Every "list the containers" call site (Home, folder list,
 * drawer, recent cards) only needs the scalar columns below, so they are selected explicitly
 * and the big columns are never touched.
 *
 * The big columns are read ONLY by:
 *  - [BoxDao.byId] / [BoxDao.observeById] (container detail), and
 *  - the write path, which needs `vialsJson` to preserve unknown fields.
 *
 * A RowTooBig row can therefore still break *opening that one container* (reported as a
 * normal detail-load failure), but it can no longer hide the entire library.
 */
data class BoxListRow(
    val id: String,
    val folderId: String,
    val name: String,
    val nameEn: String,
    val rows: Int,
    val cols: Int,
    val rowLabelsJson: String?,
    val colLabelsJson: String?,
    val visibility: String,
    val ownerUsername: String,
    val sampleCount: Int,
    val capacity: Int,
    val boxRev: Int,
    val contentHash: String,
    val hasDetail: Boolean,
    val filledAt: Long,
) {
    /**
     * Widens to the full entity for the existing list consumer signatures.
     *
     * The two big columns are deliberately `null`: no list consumer reads them, and this is
     * what keeps a list projection from silently growing back into a `SELECT *`.
     */
    fun toEntity(): BoxEntity = BoxEntity(
        id = id,
        folderId = folderId,
        name = name,
        nameEn = nameEn,
        rows = rows,
        cols = cols,
        rowLabelsJson = rowLabelsJson,
        colLabelsJson = colLabelsJson,
        visibility = visibility,
        ownerUsername = ownerUsername,
        sampleCount = sampleCount,
        capacity = capacity,
        boxRev = boxRev,
        contentHash = contentHash,
        hasDetail = hasDetail,
        vialsJson = null,
        vialUpdatedAtJson = null,
        filledAt = filledAt,
    )
}
