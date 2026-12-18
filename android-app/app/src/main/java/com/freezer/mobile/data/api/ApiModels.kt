package com.freezer.mobile.data.api

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

/**
 * DTOs mirror the deploy-package server contract one-to-one.
 *
 * `authoritative.boxData` is a complete [BoxPayload] whose `vials` live under
 * `boxData.vials` - never a `Map<String, VialRecord>` at the top level.
 */

// ---------------------------------------------------------------- login

@Serializable
data class LoginRequest(
    val username: String,
    val password: String,
)

@Serializable
data class LoginResponse(
    val ok: Boolean = false,
    val token: String = "",
    val session: SessionDto? = null,
    /** Wire field; `null` = the server did not send it. Read [storageReady]. */
    @SerialName("storageReady") val storageReadyWire: Boolean? = null,
    /** Historical wire alias, only read when [storageReadyWire] is absent. */
    @SerialName("webdavReady") val legacyReadyWire: Boolean? = null,
    @SerialName("auth") val auth: AuthSummary? = null,
) {
    /**
     * `storageReady` wins, the legacy alias is the fallback, and a payload with
     * neither field is **not** ready - an explicit `false` must never be
     * overridden by a stale legacy `true`.
     */
    val storageReady: Boolean get() = storageReadyWire ?: legacyReadyWire ?: false
}

@Serializable
data class SessionDto(
    val token: String = "",
    val username: String = "",
    val displayName: String = "",
    val role: String = "",
    val permissions: Map<String, Boolean> = emptyMap(),
    val createdAt: String = "",
    val expiresAt: String = "",
)

@Serializable
data class AuthSummary(
    val configured: Boolean = false,
    val userCount: Int = 0,
    val tokenTtlHours: Int = 0,
)

@Serializable
data class LogoutResponse(
    val ok: Boolean = false,
    val username: String = "",
)

// ---------------------------------------------------------------- health

@Serializable
data class HealthResponse(
    val ok: Boolean = false,
    val service: String = "",
    /** Wire field; `null` = the server did not send it. Read [storageReady]. */
    @SerialName("storageReady") val storageReadyWire: Boolean? = null,
    /** Historical wire alias, only read when [storageReadyWire] is absent. */
    @SerialName("webdavReady") val legacyReadyWire: Boolean? = null,
    val storageBackend: String = "",
    val dataRoot: String? = null,
    val miniAuth: AuthSummary? = null,
) {
    /** Same rule as [LoginResponse.storageReady]: modern field first, absent = not ready. */
    val storageReady: Boolean get() = storageReadyWire ?: legacyReadyWire ?: false
}

// ---------------------------------------------------------------- bootstrap

@Serializable
data class BootstrapResponse(
    val ok: Boolean = false,
    val user: UserDto? = null,
    val folders: List<FolderDto> = emptyList(),
    @SerialName("boxesFull") val boxesFull: Map<String, BoxPayload> = emptyMap(),
    @SerialName("vialUpdatedAt") val vialUpdatedAt: Map<String, String> = emptyMap(),
    val manifestRevision: Int = 0,
    val indexRevision: Int = 0,
    val indexHash: String = "",
    val remoteUpdatedAt: String = "",
    val announcements: List<JsonObject> = emptyList(),
    val preferences: PreferencesDto? = null,
)

@Serializable
data class UserDto(
    val username: String = "",
    val displayName: String = "",
    val role: String = "",
    val permissions: Map<String, Boolean> = emptyMap(),
)

@Serializable
data class PreferencesDto(
    @SerialName("recentBoxIds") val recentBoxIds: List<String> = emptyList(),
    val theme: String = "",
)

@Serializable
data class FolderDto(
    val id: String = "",
    val name: String = "",
    val nameZh: String = "",
    val nameEn: String = "",
    val parentId: String? = null,
    val totalBoxes: Int = 0,
    val totalCapacity: Int = 0,
    val totalSamples: Int = 0,
    val visibility: String = "public",
    val ownerUsername: String = "",
    val sortOrder: Int? = null,
    /** Server replaced this node because the caller may not read it. */
    @SerialName("_noAccess") val noAccess: Boolean = false,
    @SerialName("_placeholder") val placeholder: Boolean = false,
    // Fridge metadata. Optional so older server snapshots remain decodable.
    val displayType: String? = null,
    val fridgeSpec: String? = null,
    val fridgeTemperature: Int? = null,
    val fridgeZones: List<FridgeZoneConfigDto> = emptyList(),
    val fridgeZoneId: String? = null,
    val tierCount: Int? = null,
    val tierIndex: Int? = null,
    val rackDrawerRows: Int? = null,
    val rackDrawerCols: Int? = null,
    val rackDrawerColCounts: List<Int> = emptyList(),
    val rackDrawerBoxCount: Int? = null,
    val rackPosition: FridgeRackPositionDto? = null,
    val h80Drawers: Int? = null,
    val h80DrawerSlots: List<Int> = emptyList(),
    val h80SlotCount: Int? = null,
    val h80DrawerPosition: FridgeDrawerPositionDto? = null,
    val ln2SlotCount: Int? = null,
)

@Serializable
data class FridgeZoneConfigDto(
    val id: String = "",
    val name: String = "",
    val temperature: Int? = null,
    val tierCount: Int? = null,
    val splitLayers: List<Int> = emptyList(),
    val split: Boolean = false,
)

/** Folder mapping within an M80 rack; unlike a box position it has no slotIndex. */
@Serializable
data class FridgeRackPositionDto(
    val fridgeId: String = "",
    val drawerId: String = "",
    val rackId: String = "",
    val drawerIndex: Int = -1,
)

@Serializable
data class FridgeDrawerPositionDto(
    val fridgeId: String = "",
    val drawerIndex: Int = -1,
)

@Serializable
data class FridgeBoxRackPositionDto(
    val fridgeId: String = "",
    val drawerId: String = "",
    val rackId: String = "",
    val drawerIndex: Int = -1,
    val slotIndex: Int = -1,
)

@Serializable
data class FridgeH80PositionDto(
    val fridgeId: String = "",
    val drawerIndex: Int = -1,
    val slotIndex: Int = -1,
)

@Serializable
data class FridgeLn2PositionDto(
    val fridgeId: String = "",
    val rackId: String = "",
    val slotIndex: Int = -1,
)

@Serializable
data class FridgeLowtempPositionDto(
    val fridgeId: String = "",
    val zoneId: String = "",
    val layerId: String = "",
    val drawerIndex: Int = -1,
    val order: Int = 0,
)

/**
 * A complete box object. [vials] keys are `1-1` style position keys; the value is
 * the raw record so unknown fields survive a read/edit/write round trip.
 */
@Serializable
data class BoxPayload(
    val id: String = "",
    val name: String = "",
    val nameZh: String = "",
    val nameEn: String = "",
    val folderId: String = "",
    val rows: Int = 0,
    val cols: Int = 0,
    val rowLabels: List<String>? = null,
    val colLabels: List<String>? = null,
    val vials: Map<String, JsonObject> = emptyMap(),
    val visibility: String = "public",
    val ownerUsername: String = "",
    val sortOrder: Int? = null,
    @SerialName("_noAccess") val noAccess: Boolean = false,
    @SerialName("_placeholder") val placeholder: Boolean = false,
    val rackPosition: FridgeBoxRackPositionDto? = null,
    val h80Position: FridgeH80PositionDto? = null,
    val ln2Position: FridgeLn2PositionDto? = null,
    val lowtempPosition: FridgeLowtempPositionDto? = null,
) {
    /** A placeholder has no usable geometry, so the grid must not be entered. */
    val isPlaceholder: Boolean get() = placeholder || noAccess || rows <= 0 || cols <= 0
    val capacity: Int get() = rows * cols
}

// ---------------------------------------------------------------- folder/box lists

@Serializable
data class FoldersResponse(
    val ok: Boolean = false,
    val folders: List<FolderDto> = emptyList(),
)

@Serializable
data class BoxesResponse(
    val ok: Boolean = false,
    val boxes: List<BoxSummaryDto> = emptyList(),
)

@Serializable
data class BoxSummaryDto(
    val id: String = "",
    val name: String = "",
    val nameZh: String = "",
    val nameEn: String = "",
    val folderId: String = "",
    val rows: Int = 0,
    val cols: Int = 0,
    val sampleCount: Int = 0,
    val emptyCount: Int = 0,
    val capacity: Int = 0,
    val attachmentCount: Int = 0,
    val updatedAt: String = "",
    val boxRev: Int = 0,
    val contentHash: String = "",
    val file: String = "",
    val rowLabels: List<String>? = null,
    val colLabels: List<String>? = null,
    val visibility: String = "public",
    val ownerUsername: String = "",
)

@Serializable
data class BoxResponse(
    val ok: Boolean = false,
    val box: BoxPayload? = null,
    val folder: FolderDto? = null,
    val summary: BoxSummaryDto? = null,
    val boxMeta: BoxMeta? = null,
    val boxVialUpdatedAt: Map<String, String> = emptyMap(),
    val manifest: ManifestDto? = null,
)

@Serializable
data class ManifestDto(
    val revision: Int = 0,
    val indexRevision: Int = 0,
    val indexHash: String = "",
    val updatedAt: String = "",
)

@Serializable
data class BoxMeta(
    val boxRev: Int = 0,
    val contentHash: String = "",
    val updatedAt: String = "",
    val file: String = "",
)

// ---------------------------------------------------------------- search

@Serializable
data class SearchResponse(
    val ok: Boolean = false,
    val items: List<SearchItemDto> = emptyList(),
)

@Serializable
data class SearchItemDto(
    val boxId: String = "",
    val boxName: String = "",
    val folderId: String = "",
    val folderName: String = "",
    val pos: String = "",
    val name: String = "",
    val type: String = "",
    val hasAttachments: Boolean = false,
)

// ---------------------------------------------------------------- writes

@Serializable
data class CommitCellBody(
    val boxId: String,
    val pos: String,
    val expectedBoxRev: Int,
    val expectedContentHash: String,
    val includeFullBox: Boolean = false,
    val record: JsonObject? = null,
)

@Serializable
data class CommitCellResponse(
    val ok: Boolean = false,
    val boxId: String = "",
    val pos: String = "",
    val manifestRevision: Int = 0,
    val indexRevision: Int = 0,
    val indexHash: String = "",
    val boxMeta: BoxMeta = BoxMeta(),
    val authoritative: Authoritative? = null,
    val repairTask: JsonObject? = null,
)

/**
 * `mode == "full_box"` carries [boxData] (`vials` inside it).
 * `mode == "summary_ref"` carries only [boxSummary]/[refreshedBoxShardRef], so the
 * caller re-reads the box with `GET /api/boxes/{id}`.
 */
@Serializable
data class Authoritative(
    val mode: String = "",
    val boxData: BoxPayload? = null,
    val boxVialUpdatedAt: Map<String, String>? = null,
    val cellRecord: JsonObject? = null,
    val boxSummary: BoxSummaryRef? = null,
    val refreshedBoxShardRef: BoxRef? = null,
)

@Serializable
data class BoxSummaryRef(
    val boxId: String = "",
    val boxRev: Int = 0,
    val contentHash: String = "",
    val updatedAt: String = "",
)

@Serializable
data class BoxRef(
    val file: String = "",
    val boxRev: Int = 0,
    val contentHash: String = "",
    val updatedAt: String = "",
)

/** Server-side 409 payload; which key is present decides how the client reacts. */
@Serializable
data class RevisionMismatchResponse(
    val ok: Boolean = false,
    val reason: String = "",
    val message: String = "",
    val remote: RevisionMismatchRemote? = null,
)

@Serializable
data class RevisionMismatchRemote(
    val boxRev: Int? = null,
    val contentHash: String? = null,
    val file: String? = null,
    val manifestRevision: Int? = null,
    val indexHash: String? = null,
    val remoteUpdatedAt: String? = null,
)

// ---------------------------------------------------------------- logs

/**
 * One audit-log row. `POST /api/logs` is the only log endpoint the APK uses.
 * `actor` is never sent: the server stamps it from the session.
 */
@Serializable
data class CellChangeLog(
    val at: String,
    val action: String,
    val boxId: String,
    val boxName: String = "",
    val folderId: String = "",
    val folderPath: String = "",
    val pos: String,
    val before: JsonObject? = null,
    val after: JsonObject? = null,
    val batchId: String? = null,
    val batchSize: Int? = null,
    val batchKind: String? = null,
)

@Serializable
data class LogAppendBody(
    val cellChangeLogs: List<CellChangeLog>,
    val limit: Int? = null,
)

@Serializable
data class LogAppendResponse(
    val ok: Boolean = false,
    val cellChangeCount: Int = 0,
    val backupCount: Int = 0,
    val message: String = "",
)

/**
 * Reply from `POST /api/state/save`, which is what creating a folder/container uses.
 *
 * Only the fields the client acts on are modelled; the server also returns log counts,
 * which have no use here.
 */
@Serializable
data class StateSaveResponse(
    val ok: Boolean = false,
    val boxesSaved: Int = 0,
    val foldersSaved: Int = 0,
    val manifestRevision: Int = 0,
    val indexRevision: Int = 0,
    val indexHash: String = "",
    val remoteUpdatedAt: String = "",
    val message: String = "",
    val reason: String = "",
)

// ---------------------------------------------------------------- backups

/** Server-side backup settings. */
@Serializable
data class BackupConfigResponse(
    val ok: Boolean = false,
    val config: BackupConfigDto? = null,
    val message: String = "",
)

@Serializable
data class BackupConfigDto(
    val enabled: Boolean = false,
    val intervalHours: Int = 24,
    val retentionCount: Int = 14,
    val backupDir: String = "database-backups",
    val lastRunAt: String = "",
    val lastStatus: String = "",
    val lastMessage: String = "",
    val backupDirAbsolute: String = "",
    /** The server checks this for us; the app must not guess writability. */
    val backupDirAvailable: Boolean = true,
    val backupDirError: String = "",
)

/** One backup file on the server. */
@Serializable
data class BackupListResponse(
    val ok: Boolean = false,
    val backups: List<BackupEntryDto> = emptyList(),
    val directory: String = "",
    val message: String = "",
)

@Serializable
data class BackupEntryDto(
    val name: String = "",
    /** Absolute server path; shown for diagnostics only. */
    val path: String = "",
    val size: Long = 0L,
    /** ISO-8601 UTC, e.g. `2026-11-24T04:43:02Z`. */
    val createdAt: String = "",
)

/** Result of running a manual backup. */
@Serializable
data class BackupRunResponse(
    val ok: Boolean = false,
    val filename: String = "",
    val path: String = "",
    val size: Long = 0L,
    val createdAt: String = "",
    val message: String = "",
)

/** Result of deleting one backup. */
@Serializable
data class BackupDeleteResponse(
    val ok: Boolean = false,
    val message: String = "",
)

// ---------------------------------------------------------------- quark drive

/**
 * `GET /api/admin/quark/config`.
 *
 * The server never returns the cookie itself - only whether it has a usable one
 * (`hasCookie`), how many of the expected fields it carries, and whether a probe ever
 * verified it. That is exactly the information the phone needs to render the panel without
 * ever being able to leak the credential.
 */
@Serializable
data class QuarkConfigResponse(
    val ok: Boolean = false,
    val config: QuarkConfigDto? = null,
    val available: Boolean = false,
    val uploadState: QuarkUploadStateDto? = null,
    val message: String = "",
)

/** Public (cookie-free) Quark settings as the server reports them. */
@Serializable
data class QuarkConfigDto(
    val enabled: Boolean = false,
    val rootDir: String = "FreezerBackup",
    val autoUpload: Boolean = false,
    val hasCookie: Boolean = false,
    val cookieFields: Int = 0,
    val cookieFieldsTotal: Int = 4,
    val configured: Boolean = false,
    val connectionVerified: Boolean = false,
    val connectionVerifiedAt: String = "",
    val needsRelogin: Boolean = false,
    val lastUploadAt: String = "",
    val lastUploadName: String = "",
    val lastUploadStatus: String = "",
    val lastUploadMessage: String = "",
)

/** Where the server is in its own upload cycle (`GET /api/admin/quark/status`). */
@Serializable
data class QuarkUploadStateDto(
    val running: Boolean = false,
    val lastAt: String = "",
    val lastStatus: String = "",
    val lastMessage: String = "",
    val lastName: String = "",
)

/** `POST /api/admin/quark/upload` - upload one already-created backup by file name. */
@Serializable
data class QuarkUploadResponse(
    val ok: Boolean = false,
    val name: String = "",
    val message: String = "",
    val needCookie: Boolean = false,
)

/** `POST /api/admin/quark/qr/start` and `POST /api/admin/quark/qr/status`. */
@Serializable
data class QuarkQrResponse(
    val ok: Boolean = false,
    val jobId: String = "",
    val state: String = "",
    val message: String = "",
    val hasQr: Boolean = false,
    /** `data:image/png;base64,...` while `state == "qr"`. */
    val qr: String = "",
    val expiresIn: Int = 0,
    val code: String = "",
)

// ---------------------------------------------------------------- account

/**
 * `POST /api/auth/password`.
 *
 * The server answers **400** with `{ok:false, message:"Old password is incorrect"}` for a
 * wrong old password or a too-short new one ([freezer_app.py] `change_password`), which is a
 * user-correctable input error, not a transport failure - so the reason is surfaced inline
 * instead of being thrown away.
 */
@Serializable
data class ChangePasswordBody(
    val oldPassword: String,
    val newPassword: String,
)

/** Shared `{ok, message}` reply of every account / admin mutation. */
@Serializable
data class SimpleOkResponse(
    val ok: Boolean = false,
    val message: String = "",
    val reason: String = "",
)

// ---------------------------------------------------------------- admin users

/** `GET /api/admin/users` → `{ok, users:[...]}`; fields mirror `list_users()`. */
@Serializable
data class AdminUsersResponse(
    val ok: Boolean = false,
    val users: List<AdminUserDto> = emptyList(),
    val message: String = "",
)

@Serializable
data class AdminUserDto(
    val username: String = "",
    val displayName: String = "",
    val role: String = "user",
    val disabled: Boolean = false,
    val hasPassword: Boolean = true,
)

/** `POST /api/admin/users`. */
@Serializable
data class CreateUserBody(
    val username: String,
    val password: String,
    val displayName: String,
    val role: String,
)

/**
 * `POST /api/admin/users/{username}/update`.
 *
 * Only these are read by `update_user`: it validates `role` up front (anything other than
 * "admin"/"user" is rejected), applies `displayName`/`disabled`, and refuses to demote or
 * disable the last enabled admin. `permissions` are NOT per-user on this server, so they are
 * deliberately absent here.
 */
@Serializable
data class UpdateUserBody(
    val role: String? = null,
    val displayName: String? = null,
    val disabled: Boolean? = null,
)

/** `POST /api/admin/users/{username}/password`. */
@Serializable
data class ResetPasswordBody(
    val newPassword: String,
)

// ---------------------------------------------------------------- admin permissions

/**
 * `GET`/`POST /api/admin/permissions` → `{ok, permissions:{key:bool}}`.
 *
 * The permission table is GLOBAL: `effective_permissions` resolves it from the role alone,
 * so a grant applies to every non-admin account (an admin bypasses every check anyway).
 */
@Serializable
data class PermissionsResponse(
    val ok: Boolean = false,
    val permissions: Map<String, Boolean> = emptyMap(),
    val message: String = "",
)
// ---------------------------------------------------------------- translation

/**
 * `POST /api/translate`.
 *
 * The server runs the SAME zh->en ONNX model the web/desktop clients load in the browser
 * (`i18n/mt/models/Xenova/opus-mt-zh-en`), so dynamic labels (folder / box / sample names) can
 * be shown in English without shipping 136 MB of runtime inside the APK and without any cloud
 * call - the sample names never leave the LAN.
 */
@Serializable
data class TranslateRequest(
    val texts: List<String>,
    /** `"en"` or `"zh"`. */
    val target: String = "en",
)

@Serializable
data class TranslateResponse(
    val ok: Boolean = false,
    val target: String = "en",
    val results: List<TranslateResultDto> = emptyList(),
    val message: String = "",
)

/** One translated string. [translated] is false when the input was already in the target
 *  language (or unusable), in which case [text] is the ORIGINAL string. */
@Serializable
data class TranslateResultDto(
    val ok: Boolean = true,
    val text: String = "",
    val translated: Boolean = false,
    val cached: Boolean = false,
    val message: String = "",
)

/** `GET /api/translate/status` - whether the server actually has the runtime + model. */
@Serializable
data class TranslateStatusResponse(
    val ok: Boolean = false,
    val available: Boolean = false,
    val model: String = "",
    val error: String = "",
    val message: String = "",
)