package com.freezer.mobile.data.repo

import com.freezer.mobile.core.ApiResult
import com.freezer.mobile.core.ErrorKind
import com.freezer.mobile.data.api.AdminUserDto
import com.freezer.mobile.data.api.FreezerApi
import com.freezer.mobile.data.api.SimpleOkResponse
import com.freezer.mobile.data.api.UpdateUserBody
import com.freezer.mobile.data.prefs.SettingsStore

/**
 * Account self-service plus the admin user/permission console.
 *
 * Endpoint mapping (verified against `deploy-package/freezer_app.py`):
 *
 * | call                | endpoint                                  | guard                |
 * |---------------------|-------------------------------------------|----------------------|
 * | change password     | `POST /api/auth/password`                 | own session          |
 * | list users          | `GET /api/admin/users`                    | admin role           |
 * | create user         | `POST /api/admin/users`                   | admin role           |
 * | update user         | `POST /api/admin/users/{u}/update`        | admin role           |
 * | reset user password | `POST /api/admin/users/{u}/password`      | admin role           |
 * | read permissions    | `GET /api/admin/permissions`              | admin role           |
 * | toggle permission   | `POST /api/admin/permissions` `{key:val}` | admin role           |
 *
 * Every one of the admin database-api handlers starts with `_require_admin()`, which checks
 * the ROLE only - `userCanManageBackup` is defined in DEFAULT_PERMISSIONS but no handler ever
 * consults it. The backup card is therefore gated on the admin role too, or a granted
 * non-admin would only ever collect 403s.
 *
 * Failures are returned, never swallowed: the server's own `message` (e.g.
 * "Old password is incorrect", "Cannot remove admin role from the last admin") is what the
 * screens show.
 */
class AccountRepository(
    private val api: FreezerApi,
    private val settings: SettingsStore,
    private val auth: AuthRepository,
) {

    // ------------------------------------------------------------ self service

    /**
     * `POST /api/auth/password`.
     *
     * A 400 carries the reason ("Old password is incorrect" / "Password must be at least 4
     * characters"); it is returned as a normal failure so the dialog can show it inline.
     */
    suspend fun changePassword(oldPassword: String, newPassword: String): ApiResult<String> {
        if (newPassword.length < MIN_PASSWORD_LENGTH) {
            return ApiResult.Err(ErrorKind.BAD_REQUEST, "新密码至少 $MIN_PASSWORD_LENGTH 位")
        }
        return when (val result = api.changePassword(oldPassword, newPassword)) {
            is ApiResult.Err -> result
            is ApiResult.Ok -> {
                if (result.data.ok) {
                    ApiResult.Ok(result.data.message.ifBlank { "密码已修改" })
                } else {
                    ApiResult.Err(
                        ErrorKind.BAD_REQUEST,
                        result.data.message.ifBlank { "密码修改失败" },
                    )
                }
            }
        }
    }

    // ------------------------------------------------------------ admin: users

    suspend fun listUsers(): ApiResult<List<AdminUserDto>> =
        when (val result = api.adminUsers()) {
            is ApiResult.Err -> result
            is ApiResult.Ok -> ApiResult.Ok(result.data.users)
        }

    suspend fun createUser(
        username: String,
        password: String,
        displayName: String,
        role: String,
    ): ApiResult<String> {
        if (username.isBlank()) {
            return ApiResult.Err(ErrorKind.BAD_REQUEST, "用户名不能为空")
        }
        if (password.length < MIN_PASSWORD_LENGTH) {
            return ApiResult.Err(ErrorKind.BAD_REQUEST, "密码至少 $MIN_PASSWORD_LENGTH 位")
        }
        return okOrMessage(api.createUser(username.trim(), password, displayName.trim(), role))
    }

    /** Only `role` / `displayName` / `disabled` exist on the server; see [UpdateUserBody]. */
    suspend fun updateUser(username: String, body: UpdateUserBody): ApiResult<String> =
        okOrMessage(api.updateUser(username, body))

    suspend fun resetPassword(username: String, newPassword: String): ApiResult<String> {
        if (newPassword.length < MIN_PASSWORD_LENGTH) {
            return ApiResult.Err(ErrorKind.BAD_REQUEST, "密码至少 $MIN_PASSWORD_LENGTH 位")
        }
        return okOrMessage(api.resetUserPassword(username, newPassword))
    }

    // ------------------------------------------------------------ admin: permissions

    suspend fun permissions(): ApiResult<Map<String, Boolean>> =
        when (val result = api.adminPermissions()) {
            is ApiResult.Err -> result
            is ApiResult.Ok -> ApiResult.Ok(result.data.permissions)
        }

    /**
     * Toggles ONE global switch.
     *
     * The server accepts a single `{key: bool}` body per call and rejects unknown keys with
     * 400, so the caller sends one key at a time and re-reads the returned table.
     */
    suspend fun setPermission(key: String, granted: Boolean): ApiResult<Map<String, Boolean>> =
        when (val result = api.setAdminPermission(key, granted)) {
            is ApiResult.Err -> result
            is ApiResult.Ok -> ApiResult.Ok(result.data.permissions)
        }

    // ------------------------------------------------------------ helpers

    /**
     * Re-reads the account's effective grants after an admin edit.
     *
     * There is no dedicated "who am I" endpoint, so bootstrap is used - it is the one call
     * that also refreshes `session.permissions` on the client.
     */
    suspend fun refreshIdentity(): ApiResult<Unit> = when (val result = api.bootstrap()) {
        is ApiResult.Err -> result
        is ApiResult.Ok -> {
            val user = result.data.user
            if (user == null) {
                ApiResult.Ok(Unit)
            } else {
                auth.applyBootstrapIdentity(
                    username = user.username,
                    displayName = user.displayName,
                    role = user.role,
                    permissions = user.permissions,
                )
                ApiResult.Ok(Unit)
            }
        }
    }

    /** The stored server address, for the account screen's identity block. */
    suspend fun serverAddress(): String = settings.snapshot().serverAddress

    private fun okOrMessage(result: ApiResult<SimpleOkResponse>): ApiResult<String> =
        when (result) {
            is ApiResult.Err -> result
            is ApiResult.Ok -> {
                if (result.data.ok) {
                    ApiResult.Ok(result.data.message)
                } else {
                    ApiResult.Err(
                        ErrorKind.BAD_REQUEST,
                        result.data.message.ifBlank { "操作失败" },
                    )
                }
            }
        }

    companion object {
        /** `create_user` / `change_password` / `reset_password` all reject shorter values. */
        const val MIN_PASSWORD_LENGTH = 4
    }
}
