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
 * One permission switch as the server defines it (`DEFAULT_PERMISSIONS` in freezer_app.py).
 *
 * Grouped the way the web client groups them, so the phone and the browser present the same
 * model.
 */
data class PermissionGroup(
    val title: String,
    val keys: List<String>,
)

/** Chinese labels, taken from the web client's `PERMISSION_LABELS` so they cannot drift. */
val PERMISSION_LABELS: Map<String, String> = mapOf(
    "userCanCreateBox" to "新建容器",
    "userCanRenameBox" to "重命名容器",
    "userCanMoveBox" to "移动容器",
    "userCanDeleteBox" to "删除容器",
    "userCanCreateFolder" to "新建文件夹",
    "userCanRenameFolder" to "重命名文件夹",
    "userCanMoveFolder" to "移动文件夹",
    "userCanDeleteFolder" to "删除文件夹",
    "userCanImportData" to "导入数据",
    "userCanExportData" to "导出数据",
    "userCanManageLogs" to "日志管理",
    "userCanViewAllLogs" to "查看全部日志",
    "userCanManageBackup" to "备份配置",
    "userCanMakePrivateFolder" to "将文件夹改为私密",
    "userCanMakePrivateBox" to "将容器改为私密",
)

/**
 * Keys that exist in old payloads but are NOT a switch in the desktop client, and therefore
 * not a switch here either.
 *
 * The web client's 权限设置 lists the 15 keys of the server's `DEFAULT_PERMISSIONS` and nothing
 * else; `userCanChangeFolderVisibility` / `userCanChangeBoxVisibility` were replaced by the two
 * independent make-private switches. Showing them made the phone offer two toggles that the
 * desktop does not have - and that the server ignores.
 */
val LEGACY_HIDDEN_PERMISSIONS: Set<String> = setOf(
    "userCanChangeFolderVisibility",
    "userCanChangeBoxVisibility",
)

/**
 * Display order and grouping, copied from the desktop client's `PERMISSION_GROUPS`
 * (title + membership, in the same order) so the two surfaces read as one product.
 *
 * Keys the server adds later still render (see the fallback section in the screen), so a new
 * switch does not become invisible.
 */
val PERMISSION_GROUPS: List<PermissionGroup> = listOf(
    PermissionGroup(
        title = "容器权限",
        keys = listOf(
            "userCanCreateBox",
            "userCanRenameBox",
            "userCanMoveBox",
            "userCanDeleteBox",
        ),
    ),
    PermissionGroup(
        title = "容器改私密（独立开关）",
        keys = listOf("userCanMakePrivateBox"),
    ),
    PermissionGroup(
        title = "文件夹权限",
        keys = listOf(
            "userCanCreateFolder",
            "userCanRenameFolder",
            "userCanMoveFolder",
            "userCanDeleteFolder",
        ),
    ),
    PermissionGroup(
        title = "文件夹改私密（独立开关）",
        keys = listOf("userCanMakePrivateFolder"),
    ),
    PermissionGroup(
        title = "数据与日志",
        keys = listOf(
            "userCanImportData",
            "userCanExportData",
            "userCanManageLogs",
            "userCanViewAllLogs",
        ),
    ),
    PermissionGroup(
        title = "系统",
        keys = listOf("userCanManageBackup"),
    ),
)

/**
 * The GLOBAL permission table.
 *
 * The server's `_check_permission` resolves grants from `effective_permissions(session)`,
 * which reads this one table for every non-admin (`update_user` accepts no per-user
 * permissions), so a toggle here applies to all ordinary accounts. An admin bypasses it
 * entirely - hence the explanatory row instead of pretending the switches affect the admin.
 */
data class AdminPermissionsUiState(
    val loading: Boolean = true,
    val permissions: Map<String, Boolean> = emptyMap(),
    val forbidden: Boolean = false,
    val busyKey: String = "",
    val error: String? = null,
    val message: String? = null,
) {
    /**
     * Keys the server returned that the static groups do not know about — and that the desktop
     * client does not render either.
     *
     * Deliberately NOT displayed: the desktop's 权限设置 draws `PERMISSION_GROUPS` and stops
     * there, so an unexpected key is not a switch on either surface. Kept as a data property
     * because the parity test asserts it stays empty for legacy payloads.
     */
    val unknownKeys: List<String>
        get() = permissions.keys
            .filter { key -> PERMISSION_GROUPS.none { key in it.keys } }
            .filter { key -> key !in LEGACY_HIDDEN_PERMISSIONS }
            .sorted()
}

class AdminPermissionsViewModel(container: AppContainer) : BaseViewModel(container) {

    private val _state = MutableStateFlow(AdminPermissionsUiState())
    val state: StateFlow<AdminPermissionsUiState> = _state.asStateFlow()

    init {
        load()
    }

    fun load() {
        viewModelScope.launch(guard) {
            _state.update { it.copy(loading = true, error = null) }
            when (val result = container.account.permissions()) {
                is ApiResult.Ok -> _state.update {
                    it.copy(
                        loading = false,
                        permissions = result.data,
                        forbidden = false,
                    )
                }

                is ApiResult.Err -> {
                    if (result.status == 401) handleUnauthorized()
                    _state.update {
                        it.copy(loading = false, forbidden = result.status == 403, error = result.message)
                    }
                }
            }
        }
    }

    /**
     * `POST /api/admin/permissions` with ONE `{key: bool}` pair.
     *
     * The server rejects unknown keys (400) and ignores non-boolean values, so the reply's
     * table is adopted verbatim rather than assuming the toggle took effect. On failure the
     * previous value is restored, because a switch that silently flips back reads as a bug.
     */
    fun setPermission(key: String, granted: Boolean) {
        if (_state.value.busyKey.isNotEmpty()) return
        val previous = _state.value.permissions
        _state.update {
            it.copy(
                busyKey = key,
                error = null,
                message = null,
                // Optimistic paint; the server's answer replaces it either way.
                permissions = it.permissions + (key to granted),
            )
        }
        viewModelScope.launch(guard) {
            when (val result = container.account.setPermission(key, granted)) {
                is ApiResult.Ok -> _state.update {
                    it.copy(
                        busyKey = "",
                        permissions = result.data,
                        message = "已保存",
                    )
                }

                is ApiResult.Err -> {
                    if (result.status == 401) handleUnauthorized()
                    _state.update {
                        it.copy(
                            busyKey = "",
                            // Roll back to what the server still believes.
                            permissions = previous,
                            error = result.message,
                        )
                    }
                }
            }
        }
    }

    fun clearNotices() = _state.update { it.copy(error = null, message = null) }
}
