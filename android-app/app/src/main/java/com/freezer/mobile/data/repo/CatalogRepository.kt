package com.freezer.mobile.data.repo

import com.freezer.mobile.core.ApiResult
import com.freezer.mobile.core.ErrorKind
import com.freezer.mobile.data.api.BoxMeta
import com.freezer.mobile.data.api.BoxPayload
import com.freezer.mobile.data.api.FreezerApi
import com.freezer.mobile.data.api.FolderDto
import com.freezer.mobile.data.db.BoxEntity
import com.freezer.mobile.data.db.FolderEntity
import com.freezer.mobile.data.db.FreezerDb
import com.freezer.mobile.data.db.RecentBoxEntity
import com.freezer.mobile.data.db.SampleEntity
import com.freezer.mobile.data.mapper.FridgeStructureMapper
import com.freezer.mobile.data.mapper.VialFields
import com.freezer.mobile.data.prefs.SettingsStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

/**
 * Reads and caches the catalog: folder tree, box list and per-box snapshots.
 *
 * `bootstrap.boxesFull` is the only trusted source of "what this user may see";
 * placeholder nodes are stored as-is so the UI can render them locked instead of
 * inventing its own visibility rules.
 */
class CatalogRepository(
    private val db: FreezerDb,
    private val api: FreezerApi,
    private val settings: SettingsStore,
    private val json: Json,
) {
    suspend fun cachedFolders(): List<FolderEntity> = db.folderDao().all()

    /**
     * The container LIST.
     *
     * Read through the projected [BoxListRow] query, so a single oversized
     * `vialsJson`/`vialUpdatedAtJson` row can never make this throw
     * `SQLiteBlobTooBigException` and hide the whole library. The big columns arrive as `null`,
     * which is correct here: no list consumer reads them, and detail screens re-read the row
     * through [BoxDao.byId].
     */
    suspend fun cachedBoxes(): List<BoxEntity> = db.boxDao().all().map { it.toEntity() }

    suspend fun cachedBox(boxId: String): BoxEntity? = db.boxDao().byId(boxId)

    suspend fun lastSyncAt(): Long = settings.snapshot().lastSyncAt

    /** Kept here (not only in the view model) so every surface reads the same clock. */
    suspend fun lastErrorAt(): Long = settings.snapshot().lastErrorAt

    suspend fun recentBoxIds(limit: Int = RECENT_LIMIT): List<String> =
        db.recentBoxDao().recent(limit).map { it.boxId }

    suspend fun markBoxOpened(boxId: String) {
        db.recentBoxDao().upsert(RecentBoxEntity(boxId = boxId, openedAt = System.currentTimeMillis()))
        db.recentBoxDao().trimTo(RECENT_LIMIT)
    }

    /**
     * Pulls the full snapshot and writes it to Room: folders, every box (with its
     * `vials` JSON verbatim) and the search index rows for those boxes.
     */
    suspend fun refreshBootstrap(): ApiResult<BootstrapSummary> = withContext(Dispatchers.IO) {
        val result = api.bootstrap()
        if (result is ApiResult.Err) {
            // The badge needs to know WHEN a failure happened, not only that one did:
            // "12m" in red is the age of the failed attempt, while `lastSyncAt` keeps
            // describing the last success.
            runCatching { settings.saveLastErrorAt(System.currentTimeMillis()) }
            return@withContext result
        }

        val payload = (result as ApiResult.Ok).data
        val now = System.currentTimeMillis()
        val folderRows = payload.folders.map { it.toEntity(now) }
        val folderNames = folderRows.associate { it.id to it.name }
        val boxRows = ArrayList<BoxEntity>(payload.boxesFull.size)
        val sampleRows = ArrayList<SampleEntity>()

        for ((boxId, box) in payload.boxesFull) {
            val isPlaceholder = box.isPlaceholder
            boxRows.add(
                BoxEntity(
                    id = boxId,
                    folderId = box.folderId,
                    name = box.name.ifBlank { boxId },
                    nameEn = box.nameEn,
                    rows = box.rows,
                    cols = box.cols,
                    rowLabelsJson = box.rowLabels?.let { json.encodeToString(LIST_SERIALIZER, it) },
                    colLabelsJson = box.colLabels?.let { json.encodeToString(LIST_SERIALIZER, it) },
                    visibility = box.visibility,
                    ownerUsername = box.ownerUsername,
                    sampleCount = if (isPlaceholder) 0 else VialFields.occupiedCount(box.vials),
                    capacity = if (isPlaceholder) 0 else box.capacity,
                    boxRev = 0,
                    contentHash = "",
                    hasDetail = !isPlaceholder,
                    // Raw JSON text, not a re-serialized model: unknown fields must
                    // survive a later read → edit → write cycle untouched.
                    vialsJson = if (isPlaceholder) null else vialsToJson(box.vials),
                    vialUpdatedAtJson = if (isPlaceholder) {
                        null
                    } else {
                        // Same guard as the single-box write path: prefix-filter AND the size
                        // ceiling. Filtering alone was not enough - the incident was a
                        // correctly-prefixed map that happened to be enormous.
                        sanitizeVialUpdatedAt(
                            boxId,
                            payload.vialUpdatedAt
                                .filterKeys { it.startsWith("$boxId::") }
                                .mapKeys { it.key.substringAfter("::") },
                        )
                    },
                    filledAt = now,
                ),
            )
            if (!isPlaceholder) {
                sampleRows.addAll(
                    buildSampleRows(
                        boxId = boxId,
                        boxName = box.name.ifBlank { boxId },
                        folderName = folderNames[box.folderId].orEmpty(),
                        vials = box.vials,
                        now = now,
                    ),
                )
            }
        }

        db.folderDao().clear()
        db.folderDao().upsertAll(folderRows)
        db.boxDao().clear()
        db.boxDao().upsertAll(boxRows)
        db.sampleDao().clear()
        if (sampleRows.isNotEmpty()) db.sampleDao().insertAll(sampleRows)

        settings.saveSyncState(manifestRevision = payload.manifestRevision, syncedAt = now)
        // A success retires the previous failure, otherwise the badge would stay red
        // (or claim a stale error) after the connection came back.
        runCatching { settings.saveLastErrorAt(0L) }

        // Build the fridge view model HERE, on the IO dispatcher, from the raw snapshot.
        // The mapper needs fields (fridgeSpec, rack/drawer positions, zone config) that the
        // Room cache does not store, so it must see the wire payload rather than the
        // entities - and doing it here keeps the mapping off the main thread.
        val fridges = runCatching { FridgeStructureMapper(payload).mapAll() }
            .getOrDefault(emptyList())

        // Cache the mapper's INPUTS so the next cold start can rebuild the same fridges
        // without a request (requirement: "冰箱样式也做本地缓存，减少每次进入加载的时间").
        // Best-effort: a failed write must never fail a successful sync.
        runCatching { settings.saveFridgeCache(FridgeCacheCodec.encode(payload)) }

        ApiResult.Ok(
            BootstrapSummary(
                manifestRevision = payload.manifestRevision,
                folderCount = folderRows.size,
                boxCount = boxRows.size,
                syncedAt = now,
                displayName = payload.user?.displayName.orEmpty(),
                username = payload.user?.username.orEmpty(),
                role = payload.user?.role.orEmpty(),
                fridges = fridges,
                // `BootstrapResponse.user.permissions` used to be dropped on the floor;
                // it is the freshest view of the account's grants, so it is carried out
                // together with the identity fields.
                permissions = payload.user?.permissions.orEmpty(),
            ),
        )
    }

    /**
     * Re-reads one box and rewrites its snapshot plus search rows. Returns the
     * payload so callers render from the authoritative values.
     */
    suspend fun refreshBox(boxId: String): ApiResult<BoxResponseData> = withContext(Dispatchers.IO) {
        val result = api.box(boxId)
        if (result is ApiResult.Err) return@withContext result

        val response = (result as ApiResult.Ok).data
        val box = response.box
            ?: return@withContext ApiResult.Err(ErrorKind.NOT_FOUND, "容器不存在或无权访问", 404)

        val folderName = response.folder?.name.orEmpty()
        val now = System.currentTimeMillis()
        db.boxDao().upsert(
            BoxEntity(
                id = boxId,
                folderId = box.folderId,
                name = box.name.ifBlank { boxId },
                nameEn = box.nameEn,
                rows = box.rows,
                cols = box.cols,
                rowLabelsJson = box.rowLabels?.let { json.encodeToString(LIST_SERIALIZER, it) },
                colLabelsJson = box.colLabels?.let { json.encodeToString(LIST_SERIALIZER, it) },
                visibility = box.visibility,
                ownerUsername = box.ownerUsername,
                sampleCount = VialFields.occupiedCount(box.vials),
                capacity = box.capacity,
                boxRev = response.boxMeta?.boxRev ?: 0,
                contentHash = response.boxMeta?.contentHash.orEmpty(),
                hasDetail = true,
                vialsJson = vialsToJson(box.vials),
                vialUpdatedAtJson = sanitizeVialUpdatedAt(boxId, response.boxVialUpdatedAt),
                filledAt = now,
            ),
        )
        db.sampleDao().replaceBoxRows(
            boxId,
            buildSampleRows(boxId, box.name.ifBlank { boxId }, folderName, box.vials, now),
        )
        markBoxOpened(boxId)
        settings.saveSyncState(
            manifestRevision = response.manifest?.revision ?: settings.snapshot().manifestRevision,
            syncedAt = now,
        )
        runCatching { settings.saveLastErrorAt(0L) }

        ApiResult.Ok(
            BoxResponseData(
                box = box,
                meta = response.boxMeta,
                vialUpdatedAt = response.boxVialUpdatedAt,
                folder = response.folder,
                manifestRevision = response.manifest?.revision ?: 0,
            ),
        )
    }

    /**
     * Stores the full box a `full_box` commit already carried, avoiding a second
     * round trip. Only called for `authoritative.mode == "full_box"`.
     */
    suspend fun storeFullBox(
        boxId: String,
        box: BoxPayload,
        meta: BoxMeta?,
        vialUpdatedAt: Map<String, String>?,
    ) = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        val folderName = db.folderDao().byId(box.folderId)?.name.orEmpty()
        val existing = db.boxDao().byId(boxId)
        db.boxDao().upsert(
            BoxEntity(
                id = boxId,
                folderId = box.folderId,
                name = box.name.ifBlank { boxId },
                nameEn = box.nameEn,
                rows = box.rows,
                cols = box.cols,
                rowLabelsJson = box.rowLabels?.let { json.encodeToString(LIST_SERIALIZER, it) },
                colLabelsJson = box.colLabels?.let { json.encodeToString(LIST_SERIALIZER, it) },
                visibility = box.visibility,
                ownerUsername = box.ownerUsername,
                sampleCount = VialFields.occupiedCount(box.vials),
                capacity = box.capacity,
                boxRev = meta?.boxRev ?: existing?.boxRev ?: 0,
                contentHash = meta?.contentHash ?: existing?.contentHash.orEmpty(),
                hasDetail = true,
                vialsJson = vialsToJson(box.vials),
                vialUpdatedAtJson = sanitizeVialUpdatedAt(boxId, vialUpdatedAt),
                filledAt = now,
            ),
        )
        db.sampleDao().replaceBoxRows(
            boxId,
            buildSampleRows(boxId, box.name.ifBlank { boxId }, folderName, box.vials, now),
        )
    }

    suspend fun foldersById(): Map<String, FolderDto> =
        db.folderDao().all().associate { folder ->
            folder.id to FolderDto(
                id = folder.id,
                name = folder.name,
                nameEn = folder.nameEn,
                parentId = folder.parentId,
                totalBoxes = folder.totalBoxes,
                totalCapacity = folder.totalCapacity,
                totalSamples = folder.totalSamples,
                visibility = folder.visibility,
                ownerUsername = folder.ownerUsername,
                sortOrder = folder.sortOrder,
                noAccess = folder.noAccess,
                placeholder = folder.noAccess,
            )
        }

    /** Local fallback search: one substring pass over the indexed blob. */
    suspend fun searchLocal(keyword: String): List<SampleEntity> {
        val needle = keyword.trim().lowercase()
        if (needle.isEmpty()) return emptyList()
        return db.sampleDao().search(needle)
    }

    suspend fun sampleCount(): Int = db.sampleDao().count()

    // ---------------------------------------------------------------- mapping

    private fun vialsToJson(vials: Map<String, JsonObject>): String =
        json.encodeToString(JsonObject.serializer(), JsonObject(vials))

    private fun buildSampleRows(
        boxId: String,
        boxName: String,
        folderName: String,
        vials: Map<String, JsonObject>,
        now: Long,
    ): List<SampleEntity> {
        val rows = ArrayList<SampleEntity>(vials.size)
        for ((pos, record) in vials) {
            if (VialFields.isEmptyCell(record)) continue
            val type = VialFields.type(record)
            val name = VialFields.text(record, VialFields.NAME)
            val p = VialFields.text(record, VialFields.P)
            val date = VialFields.text(record, VialFields.DATE)
            val sequence = VialFields.text(record, VialFields.SEQUENCE)
            val concentration = VialFields.text(record, VialFields.CONCENTRATION)
            val plasmidName = VialFields.text(record, VialFields.PLASMID_NAME)
            val strainName = VialFields.text(record, VialFields.STRAIN_NAME)
            val remark = VialFields.text(record, VialFields.REMARK)
            // The server lowercases one blob built from this same field list, so the
            // local index keeps an identical set of searchable text.
            val blob = listOf(
                type, name, p, date, sequence, concentration, plasmidName, strainName, remark,
                VialFields.text(record, VialFields.ANTIBODY_MANUFACTURER),
                VialFields.text(record, VialFields.ANTIBODY_CATALOG_NUMBER),
                VialFields.text(record, VialFields.ANTIBODY_SPECIES),
                folderName, boxName, pos,
            ).joinToString(" ").lowercase()

            rows.add(
                SampleEntity(
                    key = "$boxId::$pos",
                    boxId = boxId,
                    pos = pos,
                    type = type,
                    name = name,
                    p = p,
                    date = date,
                    sequence = sequence,
                    concentration = concentration,
                    plasmidName = plasmidName,
                    strainName = strainName,
                    remark = remark,
                    hasAttachments = VialFields.attachmentsCount(record) > 0,
                    boxName = boxName,
                    folderName = folderName,
                    searchBlob = blob,
                    updatedAt = now,
                ),
            )
        }
        return rows
    }

    private fun FolderDto.toEntity(now: Long): FolderEntity = FolderEntity(
        id = id,
        name = name,
        nameEn = nameEn,
        parentId = parentId,
        totalBoxes = totalBoxes,
        totalSamples = totalSamples,
        totalCapacity = totalCapacity,
        visibility = visibility,
        ownerUsername = ownerUsername,
        sortOrder = sortOrder,
        noAccess = noAccess || placeholder,
        updatedAt = now,
    )

    /**
     * Stores `vialUpdatedAt` for ONE box, defensively.
     *
     * The server is supposed to send only this box's entries (`pos` keys, or `boxId::pos`).
     * The real incident that motivated this was an imported backup whose `vialUpdatedAt` was
     * the GLOBAL table, which the server then handed back whole; it was persisted verbatim and
     * one row grew to 2.4 MB, big enough to make `SELECT *` throw
     * `SQLiteBlobTooBigException` and take the whole library down.
     *
     * So: keep only entries that belong to [boxId], then drop the column entirely if it is
     * still unreasonably large. Losing timestamps is harmless (they only drive the "updated"
     * hint); an unbounded column is not.
     */
    private fun sanitizeVialUpdatedAt(
        boxId: String,
        raw: Map<String, String>?,
    ): String? {
        val own = VialUpdatedAtGuard.ownVialUpdatedAt(boxId, raw)
        if (own.isEmpty()) return null
        val encoded = json.encodeToString(MAP_SERIALIZER, own)
        if (!VialUpdatedAtGuard.isWithinLimit(encoded)) {
            android.util.Log.w(
                "CatalogRepository",
                "Dropping vialUpdatedAt for $boxId: ${encoded.length} chars exceeds " +
                    "${VialUpdatedAtGuard.MAX_VIAL_UPDATED_AT_CHARS} (malformed server data)",
            )
            return null
        }
        return encoded
    }

    /** Parses a stored `vialsJson` back into position → raw record. */
    fun parseVials(vialsJson: String?): Map<String, JsonObject> {
        if (vialsJson.isNullOrBlank()) return emptyMap()
        return runCatching { json.parseToJsonElement(vialsJson).jsonObject }
            .getOrNull()
            ?.mapValues { (_, value) -> value as? JsonObject }
            ?.filterValues { it != null }
            ?.mapValues { it.value!! }
            .orEmpty()
    }

    companion object {
        const val RECENT_LIMIT = 8
        private val LIST_SERIALIZER = ListSerializer(String.serializer())
        private val MAP_SERIALIZER = MapSerializer(String.serializer(), String.serializer())
    }
}

data class BootstrapSummary(
    val manifestRevision: Int,
    val folderCount: Int,
    val boxCount: Int,
    val syncedAt: Long,
    val displayName: String,
    val username: String,
    val role: String,
    /**
     * Fridge view models derived from this exact snapshot.
     *
     * Built on the IO dispatcher during the sync; the home screen only reads the result,
     * so rendering never triggers mapping or a network call.
     */
    val fridges: List<com.freezer.mobile.ui.component.fridge.FridgeUi> = emptyList(),
    /** Effective permission map reported by this bootstrap; empty when the server omitted it. */
    val permissions: Map<String, Boolean> = emptyMap(),
)

data class BoxResponseData(
    val box: BoxPayload,
    val meta: BoxMeta?,
    val vialUpdatedAt: Map<String, String>,
    val folder: FolderDto?,
    val manifestRevision: Int,
)
