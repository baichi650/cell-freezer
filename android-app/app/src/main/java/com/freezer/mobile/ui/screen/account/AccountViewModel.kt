package com.freezer.mobile.ui.screen.account

import androidx.lifecycle.viewModelScope
import com.freezer.mobile.AppContainer
import com.freezer.mobile.core.ApiResult
import com.freezer.mobile.ui.BaseViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * Identity, gates and the password dialog for the account screen.
 *
 * The permission map itself is NOT duplicated here: it lives in `AuthState` (persisted in
 * DataStore and refreshed by every bootstrap), so the gated rows read one source of truth and
 * cannot disagree with what the top bar's badge and the rest of the app consider permitted.
 */
data class AccountUiState(
    val username: String = "",
    val displayName: String = "",
    val role: String = "",
    val serverAddress: String = "",
    val permissions: Map<String, Boolean> = emptyMap(),
    /** Bumped after a successful grant refresh so the screen can re-read AuthState. */
    val identityRefreshToken: Int = 0,
    val changingPassword: Boolean = false,
    val passwordError: String? = null,
    val passwordDone: Boolean = false,
) {
    val isAdmin: Boolean get() = role.trim().lowercase() == "admin"

    /** Rows the user may see. Admin bypasses, exactly like the server's `_check_permission`. */
    fun can(permission: String): Boolean = isAdmin || permissions[permission] == true

    /**
     * BACKUP is admin-only, NOT `userCanManageBackup`.
     *
     * Verified against the server: `_handle_database_backups_config_get/config_post/
     * list_get/run_post/delete_post` all start with `_require_admin()`, and
     * `userCanManageBackup` appears in DEFAULT_PERMISSIONS but in no handler. Gating on the
     * permission would show the card to a non-admin who can only ever get 403s.
     */
    val canManageBackup: Boolean get() = isAdmin

    /** `/api/admin/users*` and `/api/admin/permissions` are both `_require_admin()` only. */
    val canManageUsers: Boolean get() = isAdmin

    val canEditPermissions: Boolean get() = isAdmin

    val displayLabel: String get() = displayName.ifBlank { username }

    val roleLabel: String get() = when (role.trim().lowercase()) {
        "admin" -> "管理员"
        "user" -> "普通用户"
        "" -> "未知"
        else -> role
    }

    /** How many switches are granted; shown in the identity block. */
    val grantedCount: Int get() = permissions.count { it.value }
}

class AccountViewModel(container: AppContainer) : BaseViewModel(container) {

    private val _state = MutableStateFlow(AccountUiState())
    val state: StateFlow<AccountUiState> = _state.asStateFlow()

    private val _signedOut = MutableStateFlow(false)
    val signedOut: StateFlow<Boolean> = _signedOut.asStateFlow()

    init {
        reload()
    }

    /**
     * One-shot repair for a session stored by a build that did NOT persist permissions (the
     * map used to be parsed at login and dropped). Without this, an existing logged-in user
     * would see every gated row hidden until they re-authenticated.
     *
     * Deliberately NOT called on every screen visit: bootstrap is a large payload, and the
     * home screen already applies the fresh identity on each of its own refreshes.
     */
    fun ensurePermissionsLoaded() {
        if (_state.value.permissions.isNotEmpty()) return
        refreshIdentity()
    }

    fun reload() {
        viewModelScope.launch(guard) {
            val snapshot = container.settings.snapshot()
            _state.update {
                it.copy(
                    username = snapshot.username,
                    displayName = snapshot.displayName,
                    role = snapshot.role,
                    serverAddress = snapshot.serverAddress,
                    permissions = snapshot.permissions,
                )
            }
        }
    }

    /**
     * Re-reads the account from the server (bootstrap carries `user.permissions`).
     *
     * Needed because an admin can change this account's role or the global permission table
     * while the app is open; without this the gated rows would stay stale until re-login.
     */
    fun refreshIdentity() {
        viewModelScope.launch(guard) {
            when (val result = container.account.refreshIdentity()) {
                is ApiResult.Ok -> {
                    val snapshot = container.settings.snapshot()
                    _state.update {
                        it.copy(
                            username = snapshot.username,
                            displayName = snapshot.displayName,
                            role = snapshot.role,
                            serverAddress = snapshot.serverAddress,
                            permissions = snapshot.permissions,
                            identityRefreshToken = it.identityRefreshToken + 1,
                        )
                    }
                }

                is ApiResult.Err -> {
                    // A failure here must not wipe what we already know; only a 401 is
                    // terminal for the session.
                    if (result.status == 401) handleUnauthorized()
                }
            }
        }
    }

    /**
     * `POST /api/auth/password` with `{oldPassword, newPassword}`.
     *
     * A 400 is the server's own reason ("Old password is incorrect" / too short) and is shown
     * inside the dialog. The server revokes every session of this account on success, so a
     * successful change is followed by a sign-out - staying "logged in" here would only work
     * until the next request.
     */
    fun changePassword(oldPassword: String, newPassword: String, confirmPassword: String) {
        if (_state.value.changingPassword) return
        if (newPassword != confirmPassword) {
            _state.update { it.copy(passwordError = "两次输入的新密码不一致") }
            return
        }
        _state.update { it.copy(changingPassword = true, passwordError = null, passwordDone = false) }
        viewModelScope.launch(guard) {
            when (val result = container.account.changePassword(oldPassword, newPassword)) {
                is ApiResult.Ok -> {
                    _state.update {
                        it.copy(changingPassword = false, passwordError = null, passwordDone = true)
                    }
                }

                is ApiResult.Err -> {
                    if (result.status == 401) handleUnauthorized()
                    _state.update { it.copy(changingPassword = false, passwordError = result.message) }
                }
            }
        }
    }

    fun dismissPasswordDialog() {
        _state.update { it.copy(passwordError = null, passwordDone = false, changingPassword = false) }
    }

    fun clearPasswordNotice() {
        _state.update { it.copy(passwordError = null, passwordDone = false) }
    }

    fun signOut() {
        viewModelScope.launch(guard) {
            container.auth.logout()
            container.resetRepositories()
            _signedOut.value = true
        }
    }
}
