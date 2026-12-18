package com.freezer.mobile.core

/**
 * Result of one API call. Transport failures and non-2xx answers both land in
 * [Err]; [Err.reason] and [Err.remote] carry the server's own classification so
 * callers branch on the contract instead of guessing from the status code.
 */
sealed interface ApiResult<out T> {
    data class Ok<T>(val data: T) : ApiResult<T>

    data class Err(
        val kind: ErrorKind,
        val message: String,
        val status: Int = 0,
        val reason: String? = null,
        val remote: ConflictRemote? = null,
        val repairTaskJson: String? = null,
        val rollback: String? = null,
    ) : ApiResult<Nothing> {

        /** `409` where only the whole-library manifest moved; the box may be untouched. */
        val isManifestOnlyConflict: Boolean
            get() = status == 409 && remote?.boxRev == null && remote?.manifestRevision != null

        /** `409` where this box's own `boxRev`/`contentHash` moved. */
        val isBoxConflict: Boolean
            get() = status == 409 && remote?.boxRev != null

        /** `502 restore_incomplete`: writing must stop, the repair task is shown. */
        val isRestoreIncomplete: Boolean
            get() = status == 502 && reason == "restore_incomplete"
    }
}

enum class ErrorKind { OFFLINE, TIMEOUT, UNAUTHORIZED, FORBIDDEN, NOT_FOUND, CONFLICT, SERVER, BAD_REQUEST, UNKNOWN }

/** The `remote` object of a 409, verbatim from the server. */
data class ConflictRemote(
    val boxRev: Int? = null,
    val contentHash: String? = null,
    val file: String? = null,
    val manifestRevision: Int? = null,
)

inline fun <T> ApiResult<T>.onOk(block: (T) -> Unit): ApiResult<T> {
    if (this is ApiResult.Ok) block(data)
    return this
}

inline fun <T, R> ApiResult<T>.map(transform: (T) -> R): ApiResult<R> = when (this) {
    is ApiResult.Ok -> ApiResult.Ok(transform(data))
    is ApiResult.Err -> this
}

fun <T> ApiResult<T>.dataOrNull(): T? = (this as? ApiResult.Ok)?.data

fun ApiResult<*>.errorOrNull(): ApiResult.Err? = this as? ApiResult.Err
