package com.freezer.mobile.data.api

import com.freezer.mobile.core.ApiResult
import com.freezer.mobile.core.ConflictRemote
import com.freezer.mobile.core.ErrorKind
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit

/**
 * Thin OkHttp wrapper over the deploy-package REST contract.
 *
 * Every non-2xx body is parsed so `reason`, `message`, `remote` and
 * `repairTask` survive: callers branch on those fields instead of guessing from
 * the status code. All response types are decoded through an explicit
 * [KSerializer], so a missing/extra server field never silently reinterprets the
 * payload as another DTO.
 */
class FreezerApi(
    private val json: Json,
    client: OkHttpClient? = null,
) {
    private val http: OkHttpClient = client ?: OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .writeTimeout(WRITE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .build()

    @Volatile
    private var baseUrl: String = ""

    @Volatile
    private var token: String = ""

    fun configure(baseUrl: String, token: String) {
        this.baseUrl = baseUrl.trim().trimEnd('/')
        this.token = token
    }

    fun clearToken() {
        token = ""
    }

    fun hasBaseUrl(): Boolean = baseUrl.isNotBlank()

    fun currentBaseUrl(): String = baseUrl

    /** Resolves a user-typed address to a usable origin, or null when unusable. */
    fun normalizeBaseUrl(raw: String): String? {
        val text = raw.trim().trimEnd('/')
        if (text.isEmpty()) return null
        val withScheme = if (text.startsWith("http://") || text.startsWith("https://")) text else "http://$text"
        val url = withScheme.toHttpUrlOrNull() ?: return null
        val rebuilt = url.newBuilder()
            .encodedPath("/")
            .query(null)
            .fragment(null)
            .build()
        return rebuilt.toString().trimEnd('/')
    }

    // ------------------------------------------------------------- reads

    suspend fun health(origin: String): ApiResult<HealthResponse> =
        request(
            serializer = HealthResponse.serializer(),
            url = buildUrl(origin, "/api/health"),
            body = null,
            authenticated = false,
        )

    suspend fun login(origin: String, username: String, password: String): ApiResult<LoginResponse> =
        request(
            serializer = LoginResponse.serializer(),
            method = "POST",
            url = buildUrl(origin, "/api/auth/login"),
            body = json.encodeToString(LoginRequest.serializer(), LoginRequest(username, password)),
            authenticated = false,
        )

    suspend fun logout(): ApiResult<LogoutResponse> =
        request(
            serializer = LogoutResponse.serializer(),
            method = "POST",
            url = buildUrl(baseUrl, "/api/auth/logout"),
            body = "{}",
        )

    suspend fun bootstrap(): ApiResult<BootstrapResponse> =
        request(serializer = BootstrapResponse.serializer(), url = buildUrl(baseUrl, "/api/bootstrap"), body = null)

    suspend fun box(boxId: String): ApiResult<BoxResponse> =
        request(serializer = BoxResponse.serializer(), url = buildUrl(baseUrl, "/api/boxes/$boxId"), body = null)

    suspend fun search(query: String): ApiResult<SearchResponse> =
        request(
            serializer = SearchResponse.serializer(),
            url = buildUrl(baseUrl, "/api/search").newBuilder().addQueryParameter("q", query).build(),
            body = null,
        )

    suspend fun folders(): ApiResult<FoldersResponse> =
        request(serializer = FoldersResponse.serializer(), url = buildUrl(baseUrl, "/api/folders"), body = null)

    // ------------------------------------------------------------- writes

    suspend fun commitCell(body: CommitCellBody): ApiResult<CommitCellResponse> =
        request(
            serializer = CommitCellResponse.serializer(),
            method = "POST",
            url = buildUrl(baseUrl, "/api/cells/commit"),
            body = json.encodeToString(CommitCellBody.serializer(), body),
        )

    suspend fun clearCell(body: CommitCellBody): ApiResult<CommitCellResponse> =
        request(
            serializer = CommitCellResponse.serializer(),
            method = "POST",
            url = buildUrl(baseUrl, "/api/cells/clear"),
            body = json.encodeToString(CommitCellBody.serializer(), body),
        )

    /** Audit rows are appended AFTER a successful commit; see WriteRepository. */
    suspend fun appendLogs(body: LogAppendBody): ApiResult<LogAppendResponse> =
        request(
            serializer = LogAppendResponse.serializer(),
            method = "POST",
            url = buildUrl(baseUrl, "/api/logs"),
            body = json.encodeToString(LogAppendBody.serializer(), body),
        )

    /**
     * Whole-state save, used for CREATING folders and containers.
     *
     * The server treats the payload as authoritative: the folder and box maps REPLACE the
     * stored ones, so an omitted id is a deletion. Callers must therefore start from the
     * current state, add the new node, and pass `expectedManifestRevision` /
     * `expectedIndexHash` so a concurrent edit returns 409 instead of silently winning.
     *
     * Kept as raw JSON because the state is large, deeply nested and mirrored from the web
     * client; modelling every field here would guarantee drift.
     */    suspend fun saveState(bodyJson: String): ApiResult<StateSaveResponse> =
        request(
            serializer = StateSaveResponse.serializer(),
            method = "POST",
            url = buildUrl(baseUrl, "/api/state/save"),
            body = bodyJson,
        )

    // ---------------------------------------------------------------- backups

    /**
     * Server backup settings.
     *
     * The Quark drive is configured ON THE SERVER only: this client deliberately has no
     * cookie handling, no login-ticket exchange and no way to read the stored cookie.
     */
    suspend fun backupConfig(): ApiResult<BackupConfigResponse> =
        request(
            serializer = BackupConfigResponse.serializer(),
            url = buildUrl(baseUrl, "/api/admin/database-backups/config"),
            body = null,
        )

    /** Saves backup settings (enable, interval, retention). */
    suspend fun saveBackupConfig(bodyJson: String): ApiResult<BackupConfigResponse> =
        request(
            serializer = BackupConfigResponse.serializer(),
            method = "POST",
            url = buildUrl(baseUrl, "/api/admin/database-backups/config"),
            body = bodyJson,
        )

    /** Lists the backup files currently on the server. */
    suspend fun backupList(): ApiResult<BackupListResponse> =
        request(
            serializer = BackupListResponse.serializer(),
            url = buildUrl(baseUrl, "/api/admin/database-backups/list"),
            body = null,
        )

    /** Runs one backup now. The server also performs its own auto-upload, if enabled. */
    suspend fun runBackup(): ApiResult<BackupRunResponse> =
        request(
            serializer = BackupRunResponse.serializer(),
            method = "POST",
            url = buildUrl(baseUrl, "/api/admin/database-backups/run"),
            body = "{}",
        )

    /** Deletes one backup by file name (never by path: paths are server-local). */
    suspend fun deleteBackup(name: String): ApiResult<BackupDeleteResponse> =
        request(
            serializer = BackupDeleteResponse.serializer(),
            method = "POST",
            url = buildUrl(baseUrl, "/api/admin/database-backups/delete"),
            body = buildJsonObject { put("name", name) }.toString(),
        )

    // ------------------------------------------------------------ Quark drive
    //
    // WHAT THIS CLIENT DOES NOT DO: log in to Quark. The cookie is obtained by a browser
    // automation job (`quark_qr_login.py`) that runs on the HOST, and the phone cannot and
    // must not hold that cookie - the server never returns it, only whether one exists.
    //
    // What CAN be driven from the phone are the parts that are pure server configuration:
    // switch auto-upload on, set the remote folder, verify the stored connection, upload one
    // specific backup, and read the result. Those are the endpoints below.

    /** Quark settings (cookie-free) plus the server's upload state. */
    suspend fun quarkConfig(): ApiResult<QuarkConfigResponse> =
        request(
            serializer = QuarkConfigResponse.serializer(),
            url = buildUrl(baseUrl, "/api/admin/quark/config"),
            body = null,
        )

    /**
     * Saves Quark settings.
     *
     * Never sends `cookie`: the body carries only `enabled`, `autoUpload` and `rootDir`, which
     * the server accepts independently of the credential.
     */
    suspend fun saveQuarkConfig(bodyJson: String): ApiResult<QuarkConfigResponse> =
        request(
            serializer = QuarkConfigResponse.serializer(),
            method = "POST",
            url = buildUrl(baseUrl, "/api/admin/quark/config"),
            body = bodyJson,
        )

    /**
     * Verifies the cookie the SERVER already holds.
     *
     * A failure is a normal outcome here (expired cookie, revoked session) and comes back as a
     * 400 with a reason, so callers must read [ApiResult.Err.message] rather than assume the
     * network broke.
     */
    suspend fun probeQuark(): ApiResult<QuarkConfigResponse> =
        request(
            serializer = QuarkConfigResponse.serializer(),
            method = "POST",
            url = buildUrl(baseUrl, "/api/admin/quark/probe"),
            body = "{}",
        )

    /** Uploads one existing backup file to the configured Quark folder. */
    suspend fun uploadBackupToQuark(name: String): ApiResult<QuarkUploadResponse> =
        request(
            serializer = QuarkUploadResponse.serializer(),
            method = "POST",
            url = buildUrl(baseUrl, "/api/admin/quark/upload"),
            body = buildJsonObject { put("name", name) }.toString(),
        )

    // ------------------------------------------------------------- account

    /**
     * `POST /api/auth/password`.
     *
     * A wrong old password / too-short new one comes back as **400** with the reason in
     * `message`; [ApiResult.Err.message] carries it so the dialog can show it inline.
     */
    suspend fun changePassword(oldPassword: String, newPassword: String): ApiResult<SimpleOkResponse> =
        request(
            serializer = SimpleOkResponse.serializer(),
            method = "POST",
            url = buildUrl(baseUrl, "/api/auth/password"),
            body = json.encodeToString(
                ChangePasswordBody.serializer(),
                ChangePasswordBody(oldPassword = oldPassword, newPassword = newPassword),
            ),
        )

    // ------------------------------------------------------------- admin users

    /** `GET /api/admin/users` - admin role only (`_require_admin`, else 403). */
    suspend fun adminUsers(): ApiResult<AdminUsersResponse> =
        request(
            serializer = AdminUsersResponse.serializer(),
            url = buildUrl(baseUrl, "/api/admin/users"),
            body = null,
        )

    /** `POST /api/admin/users`; `displayName` falls back to the username server-side. */
    suspend fun createUser(
        username: String,
        password: String,
        displayName: String,
        role: String,
    ): ApiResult<SimpleOkResponse> =
        request(
            serializer = SimpleOkResponse.serializer(),
            method = "POST",
            url = buildUrl(baseUrl, "/api/admin/users"),
            body = json.encodeToString(
                CreateUserBody.serializer(),
                CreateUserBody(
                    username = username,
                    password = password,
                    displayName = displayName,
                    role = role,
                ),
            ),
        )

    /**
     * `POST /api/admin/users/{username}/update`.
     *
     * The body is handed straight to `update_user`, so only its accepted fields are sent:
     * role / displayName / disabled.
     */
    suspend fun updateUser(username: String, body: UpdateUserBody): ApiResult<SimpleOkResponse> =
        request(
            serializer = SimpleOkResponse.serializer(),
            method = "POST",
            url = buildUrl(baseUrl, "/api/admin/users/${encodeSegment(username)}/update"),
            body = json.encodeToString(UpdateUserBody.serializer(), body),
        )

    /** `POST /api/admin/users/{username}/password` - revokes that user's sessions. */
    suspend fun resetUserPassword(username: String, newPassword: String): ApiResult<SimpleOkResponse> =
        request(
            serializer = SimpleOkResponse.serializer(),
            method = "POST",
            url = buildUrl(baseUrl, "/api/admin/users/${encodeSegment(username)}/password"),
            body = json.encodeToString(
                ResetPasswordBody.serializer(),
                ResetPasswordBody(newPassword = newPassword),
            ),
        )

    // ------------------------------------------------------------- admin permissions

    /** `GET /api/admin/permissions` - the GLOBAL table every non-admin resolves against. */
    suspend fun adminPermissions(): ApiResult<PermissionsResponse> =
        request(
            serializer = PermissionsResponse.serializer(),
            url = buildUrl(baseUrl, "/api/admin/permissions"),
            body = null,
        )

    /**
     * `POST /api/admin/permissions` with ONE key.
     *
     * The server rejects unknown keys outright (400) and only accepts real JSON booleans,
     * so the caller must send a single `{key: bool}` pair rather than the whole map.
     */
    suspend fun setAdminPermission(key: String, granted: Boolean): ApiResult<PermissionsResponse> =
        request(
            serializer = PermissionsResponse.serializer(),
            method = "POST",
            url = buildUrl(baseUrl, "/api/admin/permissions"),
            body = buildJsonObject { put(key, granted) }.toString(),
        )

    // ------------------------------------------------------------- transport

    /** Percent-encodes one path segment, so a username with `/` or spaces cannot break the URL. */
    private fun encodeSegment(raw: String): String =
        java.net.URLEncoder.encode(raw.trim(), "UTF-8").replace("+", "%20")

    private fun buildUrl(origin: String, path: String): HttpUrl {
        val root = origin.trim().trimEnd('/')
        return (root + path).toHttpUrlOrNull()
            ?: error("Invalid server address: $origin")
    }

    private suspend fun <T> request(
        serializer: KSerializer<T>,
        url: HttpUrl,
        body: String?,
        method: String = "GET",
        authenticated: Boolean = true,
    ): ApiResult<T> = withContext(Dispatchers.IO) {
        val builder = Request.Builder().url(url)
        if (authenticated && token.isNotBlank()) {
            builder.header("Authorization", "Bearer $token")
        }
        builder.header("Accept", "application/json")
        builder.header(CLIENT_HEADER, CLIENT_VERSION)

        if (method == "GET") {
            builder.get()
        } else {
            builder.method(method, (body ?: "{}").toRequestBody(JSON_MEDIA_TYPE))
        }

        try {
            http.newCall(builder.build()).execute().use { response ->
                val raw = response.body?.string().orEmpty()
                if (response.isSuccessful) {
                    if (raw.isBlank()) {
                        return@withContext ApiResult.Err(ErrorKind.UNKNOWN, "空响应")
                    }
                    return@withContext try {
                        ApiResult.Ok(json.decodeFromString(serializer, raw))
                    } catch (exc: Exception) {
                        ApiResult.Err(ErrorKind.UNKNOWN, "响应解析失败: ${exc.message}", response.code)
                    }
                }
                return@withContext parseError(response.code, raw)
            }
        } catch (exc: SocketTimeoutException) {
            ApiResult.Err(ErrorKind.TIMEOUT, exc.message ?: "请求超时")
        } catch (exc: UnknownHostException) {
            ApiResult.Err(ErrorKind.OFFLINE, exc.message ?: "无法解析服务器地址")
        } catch (exc: IOException) {
            ApiResult.Err(ErrorKind.OFFLINE, exc.message ?: "网络不可达")
        }
    }

    private fun parseError(status: Int, raw: String): ApiResult.Err {
        val obj = runCatching { json.parseToJsonElement(raw).jsonObject }.getOrNull()
        val reason = obj?.get("reason")?.jsonPrimitive?.contentOrNull
        val message = obj?.get("message")?.jsonPrimitive?.contentOrNull
        val rollback = obj?.get("rollback")?.jsonPrimitive?.contentOrNull
        val remote = obj?.get("remote")?.let { element ->
            runCatching {
                val remoteObj = element.jsonObject
                ConflictRemote(
                    boxRev = remoteObj["boxRev"]?.jsonPrimitive?.contentOrNull?.toIntOrNull(),
                    contentHash = remoteObj["contentHash"]?.jsonPrimitive?.contentOrNull,
                    file = remoteObj["file"]?.jsonPrimitive?.contentOrNull,
                    manifestRevision = remoteObj["manifestRevision"]?.jsonPrimitive?.contentOrNull?.toIntOrNull(),
                )
            }.getOrNull()
        }
        val repairTask = obj?.get("repairTask")
            ?.takeIf { it is JsonObject }
            ?.toString()

        val kind = when (status) {
            0 -> ErrorKind.OFFLINE
            400 -> ErrorKind.BAD_REQUEST
            401 -> ErrorKind.UNAUTHORIZED
            403 -> ErrorKind.FORBIDDEN
            404 -> ErrorKind.NOT_FOUND
            409 -> ErrorKind.CONFLICT
            in 500..599 -> ErrorKind.SERVER
            else -> ErrorKind.UNKNOWN
        }
        return ApiResult.Err(
            kind = kind,
            message = message ?: reason ?: "HTTP $status",
            status = status,
            reason = reason,
            remote = remote,
            repairTaskJson = repairTask,
            rollback = rollback,
        )
    }

    // ------------------------------------------------------------ translation

    /**
     * Translates dynamic labels in one batch.
     *
     * The server runs the same ONNX model the browser build uses (see the server's
     * `translate_service.py`), so the phone gets translations while the sample names stay on the
     * LAN. Batched because a list render produces 10-40 labels at once and per-label requests
     * would add a round trip to each row.
     */
    suspend fun translate(
        texts: List<String>,
        target: String,
    ): ApiResult<TranslateResponse> =
        request(
            serializer = TranslateResponse.serializer(),
            method = "POST",
            url = buildUrl(baseUrl, "/api/translate"),
            body = json.encodeToString(
                TranslateRequest.serializer(),
                TranslateRequest(texts = texts, target = target),
            ),
        )

    /** Whether the server has the model + runtime at all (drives "translation unavailable"). */
    suspend fun translateStatus(): ApiResult<TranslateStatusResponse> =
        request(
            serializer = TranslateStatusResponse.serializer(),
            url = buildUrl(baseUrl, "/api/translate/status"),
            body = null,
        )

    companion object {
        const val READ_TIMEOUT_SECONDS = 20L
        const val WRITE_TIMEOUT_SECONDS = 30L
        const val CLIENT_HEADER = "X-Freezer-Client"
        const val CLIENT_VERSION = "android/1.0.0"
        val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    }
}
