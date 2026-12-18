package com.freezer.mobile.data.db

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * Room snapshot cache. The server is the only authority; these tables exist so
 * the app can render the last successful sync while offline.
 */

@Entity(tableName = "folders")
data class FolderEntity(
    @PrimaryKey val id: String,
    val name: String,
    val nameEn: String,
    /** null = root */
    val parentId: String?,
    val totalBoxes: Int,
    val totalSamples: Int,
    val totalCapacity: Int,
    val visibility: String,
    val ownerUsername: String,
    val sortOrder: Int?,
    /** True when the server returned this node as an inaccessible placeholder. */
    val noAccess: Boolean,
    val updatedAt: Long,
)

@Entity(tableName = "boxes")
data class BoxEntity(
    @PrimaryKey val id: String,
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
    /** True once `GET /api/boxes/{id}` (or a full_box commit) has been stored. */
    val hasDetail: Boolean,
    /**
     * The server's own `vials` object, kept as JSON text.
     *
     * Storing the raw text - not a re-serialized record model - is what keeps
     * unknown fields alive across read → edit → write.
     */
    val vialsJson: String?,
    val vialUpdatedAtJson: String?,
    val filledAt: Long,
)

@Entity(
    tableName = "samples",
    indices = [Index("boxId"), Index("name"), Index("type")],
)
data class SampleEntity(
    @PrimaryKey val key: String,
    val boxId: String,
    val pos: String,
    val type: String,
    val name: String,
    val p: String,
    val date: String,
    val sequence: String,
    val concentration: String,
    val plasmidName: String,
    val strainName: String,
    val remark: String,
    val hasAttachments: Boolean,
    val boxName: String,
    val folderName: String,
    /** lowercase concatenation of every searchable field */
    val searchBlob: String,
    val updatedAt: Long,
)

/** Local dirty copy of an edit, so a process kill does not lose the form. */
@Entity(tableName = "pending_drafts")
data class DraftEntity(
    @PrimaryKey val key: String,
    val boxId: String,
    val pos: String,
    val recordJson: String,
    val baseBoxRev: Int,
    val baseContentHash: String,
    val createdAt: Long,
)

/** A log row that could not be delivered yet; retried on the next write/foreground. */
@Entity(tableName = "pending_logs", indices = [Index("createdAt")])
data class PendingLogEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val boxId: String,
    val pos: String,
    val payloadJson: String,
    val createdAt: Long,
    val retryCount: Int,
    val lastError: String,
)

/** Last N opened boxes, local only - never synced to the server. */
@Entity(tableName = "recent_boxes")
data class RecentBoxEntity(
    @PrimaryKey val boxId: String,
    val openedAt: Long,
)
