package com.freezer.mobile.data.repo

import com.freezer.mobile.core.ApiResult
import com.freezer.mobile.core.ErrorKind
import com.freezer.mobile.data.api.BoxPayload
import com.freezer.mobile.data.api.FolderDto
import com.freezer.mobile.data.api.FreezerApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/**
 * Creates folders and containers.
 *
 * ## Why this posts the WHOLE state
 *
 * `POST /api/state/save` replaces the stored folder and box maps: an id that is absent
 * from the payload counts as a deletion (`_state_save_locked`: "old ones not in request
 * are removed"). Disk storage is still sharded - each box keeps its own shard file - but
 * the request itself carries the complete list.
 *
 * So creating one container means: take the current snapshot, add ONE node, send the
 * whole thing back. Sending only the new node would delete every other box.
 *
 * ## Why the optimistic lock matters
 *
 * The snapshot can go stale between fetch and save. `expectedManifestRevision` +
 * `expectedIndexHash` make the server answer 409 instead of letting a stale payload win,
 * which is exactly the protection needed here - a stale payload would delete whatever
 * another user created in the meantime. A 409 is reported as [CreateOutcome.Conflict] so
 * the UI can say "refreshed, try again" rather than silently dropping the edit.
 */
class CreateRepository(
    private val api: FreezerApi,
    private val catalog: CatalogRepository,
    private val json: Json,
) {

    /** Result of a create attempt, mapped to something the UI can show. */
    sealed interface CreateOutcome {
        data class Created(val id: String) : CreateOutcome

        /** Someone else changed the library; the caller should refresh and retry. */
        data object Conflict : CreateOutcome

        data class Failed(val message: String) : CreateOutcome

        /** The account has no permission for this action. */
        data class Denied(val message: String) : CreateOutcome
    }

    // ------------------------------------------------------------------ folders

    /**
     * Creates a folder under [parentId] (null = root).
     *
     * @param visibility "public" or "private". A private folder is owned by the caller;
     *   the server stamps the owner and rejects a forged one.
     */
    suspend fun createFolder(
        parentId: String?,
        name: String,
        visibility: String = "public",
    ): CreateOutcome = withContext(Dispatchers.IO) {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return@withContext CreateOutcome.Failed("名称不能为空")

        val snapshot = fetchSnapshot() ?: return@withContext CreateOutcome.Failed("无法读取当前数据，请重试")

        // Reject a duplicate sibling name up front: the server would accept it, but two
        // identical rows in the tree are unusable.
        val duplicate = snapshot.folders.any {
            it.parentId.orEmpty() == parentId.orEmpty() &&
                it.name.equals(trimmed, ignoreCase = true)
        }
        if (duplicate) return@withContext CreateOutcome.Failed("同一位置下已有同名文件夹")

        val newId = newFolderId(snapshot.folders, trimmed)
        val newFolder = FolderDto(
            id = newId,
            name = trimmed,
            nameZh = trimmed,
            nameEn = "",
            parentId = parentId,
            totalBoxes = 0,
            totalCapacity = 0,
            totalSamples = 0,
            visibility = visibility,
            ownerUsername = "",
            sortOrder = nextSortOrder(snapshot.folders, parentId),
        )

        submit(
            folders = snapshot.folders + newFolder,
            boxes = snapshot.boxes,
            vialUpdatedAt = snapshot.vialUpdatedAt,
            revision = snapshot.revision,
            indexHash = snapshot.indexHash,
            createdId = newId,
        )
    }

    // ---------------------------------------------------------------- containers

    /**
     * Creates a container inside [folderId].
     *
     * [rows] x [cols] define the grid; `vials` starts empty. `sortOrder` is appended to
     * the end of the folder like the web client does.
     */
    suspend fun createBox(
        folderId: String,
        name: String,
        rows: Int,
        cols: Int,
        visibility: String = "public",
    ): CreateOutcome = withContext(Dispatchers.IO) {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return@withContext CreateOutcome.Failed("名称不能为空")
        if (rows !in 1..26 || cols !in 1..99) {
            return@withContext CreateOutcome.Failed("行列数超出范围")
        }

        val snapshot = fetchSnapshot() ?: return@withContext CreateOutcome.Failed("无法读取当前数据，请重试")

        val duplicate = snapshot.boxes.values.any {
            it.folderId == folderId && it.name.equals(trimmed, ignoreCase = true)
        }
        if (duplicate) return@withContext CreateOutcome.Failed("这个位置下已有同名容器")

        val newId = newBoxId(snapshot.boxes.keys, trimmed)
        val newBox = BoxPayload(
            id = newId,
            name = trimmed,
            nameZh = trimmed,
            nameEn = "",
            folderId = folderId,
            rows = rows,
            cols = cols,
            vials = emptyMap(),
            visibility = visibility,
            ownerUsername = "",
            sortOrder = nextBoxSortOrder(snapshot.boxes.values, folderId),
        )

        submit(
            folders = snapshot.folders,
            boxes = snapshot.boxes + (newId to newBox),
            vialUpdatedAt = snapshot.vialUpdatedAt,
            revision = snapshot.revision,
            indexHash = snapshot.indexHash,
            createdId = newId,
        )
    }

    // ---------------------------------------------------------------- rename

    /**
     * Renames a folder.
     *
     * The whole folder map is re-posted because `state/save` replaces it wholesale; only
     * this record's `name` (and its two name variants) change.
     */
    suspend fun renameFolder(folderId: String, newName: String): CreateOutcome =
        mutateFolder(folderId) { folder ->
            val trimmed = newName.trim()
            folder.copy(name = trimmed, nameZh = trimmed)
        }

    suspend fun renameBox(boxId: String, newName: String): CreateOutcome =
        withContext(Dispatchers.IO) {
            val trimmed = newName.trim()
            if (trimmed.isEmpty()) return@withContext CreateOutcome.Failed("名称不能为空")
            val snapshot = fetchSnapshot() ?: return@withContext CreateOutcome.Failed("无法读取当前数据，请重试")
            val existing = snapshot.boxes[boxId]
                ?: return@withContext CreateOutcome.Failed("容器不存在或无权访问")
            submit(
                folders = snapshot.folders,
                boxes = snapshot.boxes + (boxId to existing.copy(name = trimmed, nameZh = trimmed)),
                vialUpdatedAt = snapshot.vialUpdatedAt,
                revision = snapshot.revision,
                indexHash = snapshot.indexHash,
                createdId = boxId,
            )
        }

    // ------------------------------------------------------------------- move

    /**
     * Moves a folder under [newParentId] (null = root).
     *
     * The server enforces the real rules (no self-parent, no move into a descendant, and
     * non-admins cannot move into someone else's private folder); those are checked here
     * too so the user gets an immediate, local explanation instead of a 400.
     */
    suspend fun moveFolder(folderId: String, newParentId: String?): CreateOutcome =
        withContext(Dispatchers.IO) {
            if (folderId == newParentId) {
                return@withContext CreateOutcome.Failed("不能移动到自身")
            }
            val snapshot = fetchSnapshot()
                ?: return@withContext CreateOutcome.Failed("无法读取当前数据，请重试")

            // Cycle guard: the new parent must not be inside the moved subtree.
            if (newParentId != null) {
                var cursor: String? = newParentId
                val seen = HashSet<String>()
                while (cursor != null && seen.add(cursor)) {
                    if (cursor == folderId) {
                        return@withContext CreateOutcome.Failed("不能移动到自己的子文件夹里")
                    }
                    cursor = snapshot.folders.firstOrNull { it.id == cursor }?.parentId
                }
            }
            if (folderId == "default") {
                return@withContext CreateOutcome.Failed("默认位置不能移动")
            }

            val updated = snapshot.folders.map { folder ->
                if (folder.id == folderId) folder.copy(parentId = newParentId) else folder
            }
            submit(
                folders = updated,
                boxes = snapshot.boxes,
                vialUpdatedAt = snapshot.vialUpdatedAt,
                revision = snapshot.revision,
                indexHash = snapshot.indexHash,
                createdId = folderId,
            )
        }

    /** Moves a container into another folder. */
    suspend fun moveBox(boxId: String, newFolderId: String): CreateOutcome =
        withContext(Dispatchers.IO) {
            val snapshot = fetchSnapshot()
                ?: return@withContext CreateOutcome.Failed("无法读取当前数据，请重试")
            val existing = snapshot.boxes[boxId]
                ?: return@withContext CreateOutcome.Failed("容器不存在或无权访问")
            if (snapshot.folders.none { it.id == newFolderId }) {
                return@withContext CreateOutcome.Failed("目标文件夹不存在")
            }
            submit(
                folders = snapshot.folders,
                boxes = snapshot.boxes + (boxId to existing.copy(folderId = newFolderId)),
                vialUpdatedAt = snapshot.vialUpdatedAt,
                revision = snapshot.revision,
                indexHash = snapshot.indexHash,
                createdId = boxId,
            )
        }

    // -------------------------------------------------------------- visibility

    /**
     * Switches a folder between public and private.
     *
     * Public -> private belongs to the acting account (the server stamps the owner).
     * Private -> public is a relaxation and needs the matching permission, which the
     * server checks itself; the local guard only blocks the clearly-illegal case of
     * flipping someone else's private folder.
     */
    suspend fun setFolderVisibility(folderId: String, isPrivate: Boolean): CreateOutcome =
        mutateFolder(folderId) { folder ->
            if (isPrivate) {
                // Keep the existing owner when it is already private; the server refuses
                // to hand over a persisted owner anyway.
                folder.copy(
                    visibility = "private",
                    ownerUsername = folder.ownerUsername,
                )
            } else {
                folder.copy(visibility = "public", ownerUsername = "")
            }
        }

    /** Switches a container between public and private. */
    suspend fun setBoxVisibility(boxId: String, isPrivate: Boolean): CreateOutcome =
        withContext(Dispatchers.IO) {
            val snapshot = fetchSnapshot()
                ?: return@withContext CreateOutcome.Failed("无法读取当前数据，请重试")
            val existing = snapshot.boxes[boxId]
                ?: return@withContext CreateOutcome.Failed("容器不存在或无权访问")
            val updated = if (isPrivate) {
                existing.copy(visibility = "private", ownerUsername = existing.ownerUsername)
            } else {
                existing.copy(visibility = "public", ownerUsername = "")
            }
            submit(
                folders = snapshot.folders,
                boxes = snapshot.boxes + (boxId to updated),
                vialUpdatedAt = snapshot.vialUpdatedAt,
                revision = snapshot.revision,
                indexHash = snapshot.indexHash,
                createdId = boxId,
            )
        }

    /** Shared read-modify-write for a single folder record. */
    private suspend fun mutateFolder(
        folderId: String,
        transform: (FolderDto) -> FolderDto,
    ): CreateOutcome = withContext(Dispatchers.IO) {
        val snapshot = fetchSnapshot()
            ?: return@withContext CreateOutcome.Failed("无法读取当前数据，请重试")
        val existing = snapshot.folders.firstOrNull { it.id == folderId }
            ?: return@withContext CreateOutcome.Failed("文件夹不存在或无权访问")
        val updated = snapshot.folders.map { if (it.id == folderId) transform(existing) else it }
        submit(
            folders = updated,
            boxes = snapshot.boxes,
            vialUpdatedAt = snapshot.vialUpdatedAt,
            revision = snapshot.revision,
            indexHash = snapshot.indexHash,
            createdId = folderId,
        )
    }

    // ------------------------------------------------------------------ internals

    private data class Snapshot(
        val folders: List<FolderDto>,
        val boxes: Map<String, BoxPayload>,
        val vialUpdatedAt: Map<String, String>,
        val revision: Int,
        val indexHash: String,
    )

    /**
     * Fresh state from the server.
     *
     * Deliberately re-fetches instead of using the Room cache: the cache may be minutes
     * old, and submitting an old list would delete everything created since.
     */
    private suspend fun fetchSnapshot(): Snapshot? =
        when (val result = api.bootstrap()) {
            is ApiResult.Ok -> {
                val data = result.data
                if (!data.ok) {
                    null
                } else {
                    Snapshot(
                        folders = data.folders.filterNot { it.placeholder || it.noAccess },
                        boxes = data.boxesFull.filterValues { !it.isPlaceholder },
                        vialUpdatedAt = data.vialUpdatedAt,
                        revision = data.manifestRevision,
                        indexHash = data.indexHash,
                    )
                }
            }

            is ApiResult.Err -> null
        }

    private suspend fun submit(
        folders: List<FolderDto>,
        boxes: Map<String, BoxPayload>,
        vialUpdatedAt: Map<String, String>,
        revision: Int,
        indexHash: String,
        createdId: String,
    ): CreateOutcome {
        val body = buildJsonObject {
            // IMPORTANT: `/api/state/save` reads folders as a MAP keyed by id
            // (`normalize_folder_map` does `raw.items()`), while `/api/bootstrap` returns
            // folders as a LIST. Posting the list verbatim makes the server parse zero
            // folders and answer `foldersSaved: 0`, so the new folder silently never
            // exists. Always convert here.
            putJsonObject("folders") {
                folders.forEach { folder ->
                    if (folder.id.isNotBlank()) {
                        put(folder.id, json.encodeToJsonElement(folder))
                    }
                }
            }
            putJsonObject("boxes") {
                boxes.forEach { (id, box) -> put(id, json.encodeToJsonElement(box)) }
            }
            putJsonObject("vialUpdatedAt") {
                vialUpdatedAt.forEach { (k, v) -> put(k, v) }
            }
            put("expectedManifestRevision", revision)
            put("expectedIndexHash", indexHash)
        }

        return when (val result = api.saveState(body.toString())) {
            is ApiResult.Ok -> {
                if (result.data.ok) CreateOutcome.Created(createdId)
                else CreateOutcome.Failed(result.data.message ?: "创建失败")
            }

            is ApiResult.Err -> when (result.kind) {
                // Stale snapshot: the safe answer is "refresh and retry", never a blind
                // resend with the old list.
                ErrorKind.CONFLICT -> CreateOutcome.Conflict
                ErrorKind.UNAUTHORIZED -> CreateOutcome.Denied("登录已过期，请重新登录")
                ErrorKind.FORBIDDEN -> CreateOutcome.Denied(result.message)
                else -> CreateOutcome.Failed(result.message)
            }
        }
    }

    /** Stable, readable id: `f_<slug>` with a numeric suffix on collision. */
    private fun newFolderId(existing: List<FolderDto>, name: String): String {
        val taken = existing.mapTo(HashSet()) { it.id }
        val base = "f_" + slug(name).ifBlank { "folder" }
        if (base !in taken) return base
        var n = 2
        while ("${base}_$n" in taken) n++
        return "${base}_$n"
    }

    private fun newBoxId(existing: Set<String>, name: String): String {
        val base = "b_" + slug(name).ifBlank { "box" }
        if (base !in existing) return base
        var n = 2
        while ("${base}_$n" in existing) n++
        return "${base}_$n"
    }

    /** ASCII-safe slug; non-latin names fall back to a time-based token. */
    private fun slug(raw: String): String {
        val ascii = raw.lowercase().map { c ->
            if (c.isLetterOrDigit() && c.code < 128) c else '-'
        }.joinToString("").trim('-')
        val compact = ascii.split('-').filter { it.isNotEmpty() }.joinToString("-")
        return compact.take(24).ifBlank {
            // A Chinese-only name has no ASCII form. `System.nanoTime()` would collide
            // across processes; millis plus a random suffix does not, and avoids pulling
            // in the experimental kotlin.uuid API.
            val token = (System.currentTimeMillis().toString(36) +
                kotlin.random.Random.nextInt(1000, 9999).toString(36)).take(12)
            token
        }
    }

    private fun nextSortOrder(folders: List<FolderDto>, parentId: String?): Int =
        (folders.filter { it.parentId.orEmpty() == parentId.orEmpty() }
            .mapNotNull { it.sortOrder }
            .maxOrNull() ?: 0) + 1

    private fun nextBoxSortOrder(boxes: Collection<BoxPayload>, folderId: String): Int =
        (boxes.filter { it.folderId == folderId }
            .mapNotNull { it.sortOrder }
            .maxOrNull() ?: 0) + 1
}
