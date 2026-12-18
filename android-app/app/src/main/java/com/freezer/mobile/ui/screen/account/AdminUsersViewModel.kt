package com.freezer.mobile.ui.screen.account

import androidx.lifecycle.viewModelScope
import com.freezer.mobile.AppContainer
import com.freezer.mobile.core.ApiResult
import com.freezer.mobile.data.api.AdminUserDto
import com.freezer.mobile.data.api.UpdateUserBody
import com.freezer.mobile.ui.BaseViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * Admin console: accounts.
 *
 * Server contract (all of these are `_require_admin()` - role, never a permission flag):
 *  - `GET  /api/admin/users`
 *  - `POST /api/admin/users`                      `{username,password,displayName,role}`
 *  - `POST /api/admin/users/{u}/update`           `{role | displayName | disabled}`
 *  - `POST /api/admin/users/{u}/password`         `{newPassword}`
 *
 * There is NO per-user permission endpoint: permissions are one global table
 * (`/api/admin/permissions`), which [AdminPermissionsViewModel] owns.
 */
data class AdminUsersUiState(
    val loading: Boolean = true,
    val users: List<AdminUserDto> = emptyList(),
    /** Set when the server refused the whole screen (403 = not an admin after all). */
    val forbidden: Boolean = false,
    val busyUsername: String = "",
    val creating: Boolean = false,
    val error: String? = null,
    val message: String? = null,
    /** Non-null while the "重置密码" dialog is open for that account. */
    val resetTarget: String? = null,
    /**
     * Increments on every successful create.
     *
     * The create dialog closes on this signal instead of closing optimistically: a duplicate
     * username must keep the dialog (and the typed values) open with the server's reason.
     */
    val createSucceeded: Int = 0,
) {
    val readOnly: Boolean get() = forbidden || loading
}

class AdminUsersViewModel(container: AppContainer) : BaseViewModel(container) {

    private val _state = MutableStateFlow(AdminUsersUiState())
    val state: StateFlow<AdminUsersUiState> = _state.asStateFlow()

    init {
        load(clearError = true)
    }

    /**
     * Re-reads the user list.
     *
     * [clearError] is false on the follow-up read after a failed mutation: that error is what
     * the user needs to see (e.g. "Cannot remove admin role from the last admin"), and wiping
     * it as a side effect of refreshing the list made the rejection look like a silent no-op.
     */
    fun load(clearError: Boolean = false) {
        viewModelScope.launch(guard) {
            _state.update { it.copy(loading = true, error = if (clearError) null else it.error) }
            when (val result = container.account.listUsers()) {
                is ApiResult.Ok -> _state.update {
                    it.copy(loading = false, users = result.data, forbidden = false)
                }

                is ApiResult.Err -> {
                    if (result.status == 401) handleUnauthorized()
                    _state.update {
                        it.copy(
                            loading = false,
                            // A 403 is not a transient failure: the account is not (or is no
                            // longer) an admin, so the screen switches to read-only instead
                            // of offering buttons that cannot work.
                            forbidden = result.status == 403,
                            error = result.message,
                        )
                    }
                }
            }
        }
    }

    /** `POST /api/admin/users`. */
    fun createUser(username: String, password: String, displayName: String, role: String) {
        if (_state.value.creating) return
        _state.update { it.copy(creating = true, error = null, message = null) }
        viewModelScope.launch(guard) {
            when (val result = container.account.createUser(username, password, displayName, role)) {
                is ApiResult.Ok -> {
                    _state.update {
                        it.copy(
                            creating = false,
                            message = result.data.ifBlank { "用户已创建" },
                            createSucceeded = it.createSucceeded + 1,
                        )
                    }
                    load(clearError = true)
                }

                is ApiResult.Err -> {
                    if (result.status == 401) handleUnauthorized()
                    _state.update { it.copy(creating = false, error = result.message) }
                }
            }
        }
    }

    /**
     * `POST /api/admin/users/{u}/update`.
     *
     * Only `role` / `displayName` / `disabled` exist server-side; the server also refuses to
     * demote or disable the last enabled admin, and its message is surfaced verbatim.
     */
    fun setRole(username: String, role: String) {
        val current = _state.value.users.firstOrNull { it.username == username } ?: return
        if (current.role.equals(role, ignoreCase = true)) return
        mutate(username, UpdateUserBody(role = role))
    }

    fun setEnabled(username: String, enabled: Boolean) {
        val current = _state.value.users.firstOrNull { it.username == username } ?: return
        if (!current.disabled == enabled) return
        mutate(username, UpdateUserBody(disabled = !enabled))
    }

    private fun mutate(username: String, body: UpdateUserBody) {
        if (_state.value.busyUsername.isNotEmpty()) return
        _state.update { it.copy(busyUsername = username, error = null, message = null) }
        viewModelScope.launch(guard) {
            when (val result = container.account.updateUser(username, body)) {
                is ApiResult.Ok -> {
                    _state.update {
                        it.copy(busyUsername = "", message = result.data.ifBlank { "已更新" })
                    }
                    load(clearError = true)
                }

                is ApiResult.Err -> {
                    if (result.status == 401) handleUnauthorized()
                    _state.update { it.copy(busyUsername = "", error = result.message) }
                    // Re-read so a rejected change (e.g. last admin) snaps the switch back to
                    // the server's truth instead of leaving the UI lying. The error survives
                    // this read: clearError = false is the whole point.
                    load(clearError = false)
                }
            }
        }
    }

    fun askResetPassword(username: String) = _state.update { it.copy(resetTarget = username) }

    fun cancelResetPassword() = _state.update { it.copy(resetTarget = null) }

    /** `POST /api/admin/users/{u}/password`; revokes that account's sessions server-side. */
    fun confirmResetPassword(newPassword: String) {
        val username = _state.value.resetTarget ?: return
        _state.update { it.copy(resetTarget = null, busyUsername = username, error = null, message = null) }
        viewModelScope.launch(guard) {
            when (val result = container.account.resetPassword(username, newPassword)) {
                is ApiResult.Ok -> _state.update {
                    it.copy(
                        busyUsername = "",
                        message = result.data.ifBlank { "密码已重置" },
                    )
                }

                is ApiResult.Err -> {
                    if (result.status == 401) handleUnauthorized()
                    _state.update { it.copy(busyUsername = "", error = result.message) }
                }
            }
        }
    }

    fun clearNotices() = _state.update { it.copy(error = null, message = null) }
}
