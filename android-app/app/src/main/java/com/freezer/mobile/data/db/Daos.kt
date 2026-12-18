package com.freezer.mobile.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow

@Dao
interface FolderDao {

    @Query("SELECT * FROM folders ORDER BY sortOrder IS NULL, sortOrder, name")
    suspend fun all(): List<FolderEntity>

    @Query("SELECT * FROM folders ORDER BY sortOrder IS NULL, sortOrder, name")
    fun observeAll(): Flow<List<FolderEntity>>

    @Query("SELECT * FROM folders WHERE id = :id")
    suspend fun byId(id: String): FolderEntity?

    @Upsert
    suspend fun upsertAll(rows: List<FolderEntity>)

    @Query("DELETE FROM folders")
    suspend fun clear()
}

@Dao
interface BoxDao {

    /**
     * LIST projection - never `SELECT *`.
     *
     * `vialsJson` / `vialUpdatedAtJson` are unbounded TEXT and a single oversized row makes
     * `SELECT *` throw `SQLiteBlobTooBigException: Row too big to fit into CursorWindow`,
     * killing the entire list. Listing needs only the scalar columns, so they are named
     * explicitly here (and in every other list query below) and the big columns are reserved
     * for [byId] / [observeById].
     */
    @Query(
        "SELECT id, folderId, name, nameEn, rows, cols, rowLabelsJson, colLabelsJson, " +
            "visibility, ownerUsername, sampleCount, capacity, boxRev, contentHash, " +
            "hasDetail, filledAt FROM boxes ORDER BY name",
    )
    suspend fun all(): List<BoxListRow>

    @Query(
        "SELECT id, folderId, name, nameEn, rows, cols, rowLabelsJson, colLabelsJson, " +
            "visibility, ownerUsername, sampleCount, capacity, boxRev, contentHash, " +
            "hasDetail, filledAt FROM boxes ORDER BY name",
    )
    fun observeAll(): Flow<List<BoxListRow>>

    @Query(
        "SELECT id, folderId, name, nameEn, rows, cols, rowLabelsJson, colLabelsJson, " +
            "visibility, ownerUsername, sampleCount, capacity, boxRev, contentHash, " +
            "hasDetail, filledAt FROM boxes WHERE folderId = :folderId ORDER BY name",
    )
    suspend fun byFolder(folderId: String): List<BoxListRow>

    /** Detail read: the ONLY query that is allowed to load the big columns. */
    @Query("SELECT * FROM boxes WHERE id = :boxId")
    suspend fun byId(boxId: String): BoxEntity?

    @Query("SELECT * FROM boxes WHERE id = :boxId")
    fun observeById(boxId: String): Flow<BoxEntity?>

    @Query("SELECT COUNT(*) FROM boxes WHERE hasDetail = 1")
    suspend fun detailedCount(): Int

    /**
     * The three most recently synced boxes, used for the offline banner.
     *
     * Projected like the other list queries: this feeds cards, which never read `vials`.
     */
    @Query(
        "SELECT id, folderId, name, nameEn, rows, cols, rowLabelsJson, colLabelsJson, " +
            "visibility, ownerUsername, sampleCount, capacity, boxRev, contentHash, " +
            "hasDetail, filledAt FROM boxes WHERE hasDetail = 1 " +
            "ORDER BY filledAt DESC LIMIT :limit",
    )
    suspend fun recentlyFilled(limit: Int): List<BoxListRow>

    @Upsert
    suspend fun upsert(box: BoxEntity)

    @Upsert
    suspend fun upsertAll(rows: List<BoxEntity>)

    @Query("DELETE FROM boxes WHERE id IN (:ids)")
    suspend fun deleteByIds(ids: List<String>)

    @Query("DELETE FROM boxes")
    suspend fun clear()

    @Query("SELECT MAX(filledAt) FROM boxes")
    suspend fun lastFilledAt(): Long?
}

@Dao
interface SampleDao {

    @Query("SELECT * FROM samples WHERE boxId = :boxId ORDER BY pos")
    suspend fun byBox(boxId: String): List<SampleEntity>

    @Query("DELETE FROM samples WHERE boxId = :boxId")
    suspend fun deleteByBox(boxId: String)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(rows: List<SampleEntity>)

    /**
     * Local search: one whole-keyword substring match over `searchBlob`, the same
     * semantics the server uses (no word splitting), capped at 200 rows.
     */
    @Query("SELECT * FROM samples WHERE searchBlob LIKE '%' || :keyword || '%' ORDER BY name LIMIT 200")
    suspend fun search(keyword: String): List<SampleEntity>

    @Query("SELECT COUNT(*) FROM samples")
    suspend fun count(): Int

    @Query("DELETE FROM samples")
    suspend fun clear()

    /** Rebuilds one box's index rows inside the caller's transaction. */
    @Transaction
    suspend fun replaceBoxRows(boxId: String, rows: List<SampleEntity>) {
        deleteByBox(boxId)
        if (rows.isNotEmpty()) insertAll(rows)
    }
}

@Dao
interface DraftDao {

    @Query("SELECT * FROM pending_drafts WHERE `key` = :key")
    suspend fun byKey(key: String): DraftEntity?

    @Query("SELECT * FROM pending_drafts WHERE boxId = :boxId")
    suspend fun byBox(boxId: String): List<DraftEntity>

    @Query("SELECT * FROM pending_drafts ORDER BY createdAt DESC")
    suspend fun all(): List<DraftEntity>

    @Upsert
    suspend fun upsert(draft: DraftEntity)

    @Query("DELETE FROM pending_drafts WHERE `key` = :key")
    suspend fun deleteByKey(key: String)

    @Query("DELETE FROM pending_drafts WHERE boxId = :boxId AND pos = :pos")
    suspend fun delete(boxId: String, pos: String)

    @Query("DELETE FROM pending_drafts")
    suspend fun clear()
}

@Dao
interface PendingLogDao {

    @Query("SELECT * FROM pending_logs ORDER BY createdAt LIMIT :limit")
    suspend fun oldest(limit: Int): List<PendingLogEntity>

    @Query("SELECT COUNT(*) FROM pending_logs")
    fun observeCount(): Flow<Int>

    @Query("SELECT COUNT(*) FROM pending_logs")
    suspend fun count(): Int

    @Insert
    suspend fun insert(row: PendingLogEntity): Long

    @Insert
    suspend fun insertAll(rows: List<PendingLogEntity>)

    @Query("UPDATE pending_logs SET retryCount = retryCount + 1, lastError = :error WHERE id IN (:ids)")
    suspend fun markFailed(ids: List<Long>, error: String)

    @Query("DELETE FROM pending_logs WHERE id IN (:ids)")
    suspend fun deleteByIds(ids: List<Long>)

    @Query("DELETE FROM pending_logs")
    suspend fun clear()
}

@Dao
interface RecentBoxDao {

    @Query("SELECT * FROM recent_boxes ORDER BY openedAt DESC LIMIT :limit")
    suspend fun recent(limit: Int): List<RecentBoxEntity>

    @Upsert
    suspend fun upsert(row: RecentBoxEntity)

    @Query(
        "DELETE FROM recent_boxes WHERE boxId NOT IN " +
            "(SELECT boxId FROM recent_boxes ORDER BY openedAt DESC LIMIT :keep)",
    )
    suspend fun trimTo(keep: Int)

    @Query("DELETE FROM recent_boxes")
    suspend fun clear()
}
