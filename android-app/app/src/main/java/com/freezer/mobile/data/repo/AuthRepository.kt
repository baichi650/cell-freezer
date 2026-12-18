package com.freezer.mobile.data.repo

import com.freezer.mobile.core.ApiResult
import com.freezer.mobile.core.ErrorKind
import com.freezer.mobile.data.api.FreezerApi
import com.freezer.mobile.data.prefs.SettingsStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Login/logout and session restoration.
 *
 * `401` means the token is gone or expired: the token is cleared and the caller
 * navigates back to login. It is never retried automatically.
 */
class AuthRepository(
    private val api: FreezerApi,
    private val settings: SettingsStore,
) {
    private val _state = MutableStateFlow(AuthState())
    val state: StateFlow<AuthState> = _state.asStateFlow()

    suspend fun restore(): AuthState {
        val snapshot = settings.snapshot()
        val token = settings.token()
        val restored = AuthState(
            serverAddress = snapshot.serverAddress,
            username = snapshot.username,
            displayName = snapshot.displayName,
            role = snapshot.role,
            token = token,
            signedIn = token.isNotBlank() && snapshot.serverAddress.isNotBlank(),
            reduceTransparency = snapshot.reduceTransparency,
            readOnlyMode = snapshot.readOnlyMode,
            // Restored from disk so the permission-gated rows do not flash in and out
            // between launch and the first bootstrap. They are refreshed below.
            permissions = snapshot.permissions,
        )
        if (restored.signedIn) {
            api.configure(snapshot.serverAddress, token)
        } else if (snapshot.serverAddress.isNotBlank()) {
            api.configure(snapshot.serverAddress, "")
        }
        _state.value = restored
        return restored
    }

    /** `/api/health` needs no auth: used by the "test connection" button. */
    suspend fun testConnection(rawAddress: String): ApiResult<String> {
        val origin = api.normalizeBaseUrl(rawAddress)
            ?: return ApiResult.Err(ErrorKind.BAD_REQUEST, "服务器地址格式不正确")
        return when (val result = api.health(origin)) {
            is ApiResult.Err -> result
            is ApiResult.Ok -> {
                val health = result.data
                val detail = buildString {
                    append(if (health.storageReady) "服务正常" else "服务可达，但存储未就绪")
                    if (health.storageBackend.isNotBlank()) append(" · ").append(health.storageBackend)
                    health.miniAuth?.let { auth ->
                        append(" · ").append(auth.userCount).append(" 个账号")
                    }
                }
                ApiResult.Ok(detail)
            }
        }
    }

    suspend fun login(rawAddress: String, username: String, password: String): ApiResult<AuthState> {
        val origin = api.normalizeBaseUrl(rawAddress)
            ?: return ApiResult.Err(ErrorKind.BAD_REQUEST, "服务器地址格式不正确")

        return when (val result = api.login(origin, username.trim(), password)) {
            is ApiResult.Err -> result
            is ApiResult.Ok -> {
                val payload = result.data
                if (payload.token.isBlank()) {
                    ApiResult.Err(ErrorKind.UNAUTHORIZED, payload.session?.username ?: "登录失败：未返回令牌", 401)
                } else {
                    // `session.permissions` is the effective map the server just computed
                    // (admin => every key true). It used to be parsed and dropped here,
                    // which is why nothing could gate on it.
                    val permissions = payload.session?.permissions.orEmpty()
                    api.configure(origin, payload.token)
                    settings.saveServerAddress(origin)
                    settings.saveSession(
                        username = payload.session?.username ?: username.trim(),
                        displayName = payload.session?.displayName.orEmpty(),
                        role = payload.session?.role.orEmpty(),
                        token = payload.token,
                    )
                    settings.savePermissions(permissions)
                    val next = AuthState(
                        serverAddress = origin,
                        username = payload.session?.username ?: username.trim(),
                        displayName = payload.session?.displayName.orEmpty(),
                        role = payload.session?.role.orEmpty(),
                        token = payload.token,
                        signedIn = true,
                        storageReady = payload.storageReady,
                        readOnlyMode = settings.snapshot().readOnlyMode,
                        permissions = permissions,
                    )
                    _state.value = next
                    ApiResult.Ok(next)
                }
            }
        }
    }

    /**
     * Applies what `GET /api/bootstrap` reported about the account.
     *
     * Bootstrap is the only call that re-reads `session.permissions`, and the server
     * mutates the permissions of live non-admin sessions when an admin edits the global
     * table - so this is what makes a grant/revoke visible without a re-login.
     */
    suspend fun applyBootstrapIdentity(
        username: String,
        displayName: String,
        role: String,
        permissions: Map<String, Boolean>,
    ) {
        val current = _state.value
        val nextPermissions = if (permissions.isEmpty()) current.permissions else permissions
        if (current.signedIn && (
                current.username != username ||
                    current.displayName != displayName ||
                    current.role != role ||
                    current.permissions != nextPermissions
                )
        ) {
            settings.saveSession(
                username = username.ifBlank { current.username },
                displayName = displayName,
                role = role,
                token = current.token,
            )
            if (nextPermissions.isNotEmpty()) settings.savePermissions(nextPermissions)
            _state.value = current.copy(
                username = username.ifBlank { current.username },
                displayName = displayName.ifBlank { current.displayName },
                role = role.ifBlank { current.role },
                permissions = nextPermissions,
            )
        }
    }

    suspend fun logout() {
        runCatching { api.logout() }
        api.clearToken()
        settings.clearSession()
        _state.value = _state.value.copy(token = "", signedIn = false, permissions = emptyMap())
    }

    /** A `401` from any call lands here: drop the token and force the login screen. */
    suspend fun onUnauthorized() {
        api.clearToken()
        settings.clearSession()
        _state.value = _state.value.copy(token = "", signedIn = false, permissions = emptyMap())
    }

    suspend fun setReadOnlyMode(enabled: Boolean) {
        settings.saveReadOnlyMode(enabled)
        _state.value = _state.value.copy(readOnlyMode = enabled)
    }

    suspend fun setReduceTransparency(value: Boolean?) {
        settings.saveReduceTransparency(value)
        _state.value = _state.value.copy(reduceTransparency = value)
    }

    /** Persists "system" / "light" / "dark". */
    suspend fun setThemeMode(mode: String) {
        settings.saveThemeMode(mode)
    }
}

data class AuthState(
    val serverAddress: String = "",
    val username: String = "",
    val displayName: String = "",
    val role: String = "",
    val token: String = "",
    val signedIn: Boolean = false,
    /**
     * Inventory readiness as last reported by the server. Restored sessions keep
     * the historical `true` default: readiness is re-checked by the next health
     * call, and a stale `false` would show "storage not ready" on every cold start.
     */
    val storageReady: Boolean = true,
    val reduceTransparency: Boolean? = null,
    val readOnlyMode: Boolean = false,
    /** Effective grants (admin = every key). Refreshed on login and on each bootstrap. */
    val permissions: Map<String, Boolean> = emptyMap(),
) {
    val isAdmin: Boolean get() = role.trim().lowercase() == "admin"

    /** Mirrors the server's `_check_permission`: admin bypasses, else the map decides. */
    fun can(permission: String): Boolean = isAdmin || permissions[permission] == true

    /** Display name with the username as the fallback, as the account screen shows it. */
    val accountLabel: String get() = displayName.ifBlank { username }
}
