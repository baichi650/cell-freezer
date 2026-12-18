package com.freezer.mobile.ui.screen.account

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.freezer.mobile.ui.component.AppIcon
import com.freezer.mobile.ui.component.AppIcons
import com.freezer.mobile.ui.component.accountInitialOf
import com.freezer.mobile.ui.containerFactory
import com.freezer.mobile.ui.theme.FreezerMetrics
import com.freezer.mobile.ui.theme.FreezerShapes
import com.freezer.mobile.ui.theme.GroupedCard
import com.freezer.mobile.ui.theme.GroupedRow
import com.freezer.mobile.ui.theme.InsetDivider
import com.freezer.mobile.ui.theme.LocalContentPadding
import com.freezer.mobile.ui.theme.LocalFreezerColors
import com.freezer.mobile.ui.theme.LocalFreezerType
import com.freezer.mobile.ui.theme.LocalGlassSource
import com.freezer.mobile.ui.theme.SectionHeader
import com.freezer.mobile.ui.theme.glassSource
import com.freezer.mobile.ui.theme.rememberGlassState

/**
 * The account screen: who you are, what you may do, and the actions that belong to you.
 *
 * It replaces the gear in the fridge top bar. The PERMISSION-GATED rows (备份 / 用户权限修改 /
 * 添加用户) are hidden - not merely disabled - so a normal user never sees an entry that would
 * only answer 403.
 *
 * Personalisation (外观 / 减弱透明 / 页边距 / 只读 / 服务器地址 / 版本号) deliberately stays in
 * `SettingsScreen`, which this screen links to: duplicating those rows would give the app two
 * sources of truth for settings that are written to one DataStore.
 */
@Composable
fun AccountScreen(
    onBack: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenAdminUsers: () -> Unit,
    onOpenAdminPermissions: () -> Unit,
    onOpenBackup: () -> Unit,
    onSignedOut: () -> Unit,
    viewModel: AccountViewModel = viewModel(factory = containerFactory { AccountViewModel(it) }),
) {
    val colors = LocalFreezerColors.current
    val type = LocalFreezerType.current
    val state by viewModel.state.collectAsStateWithLifecycle()
    val signedOut by viewModel.signedOut.collectAsStateWithLifecycle()

    var showPasswordDialog by remember { mutableStateOf(false) }
    var confirmSignOut by remember { mutableStateOf(false) }

    LaunchedEffect(signedOut) {
        if (signedOut) onSignedOut()
    }

    // A session migrated from an older build has no persisted permission map; fetch it once so
    // the gated rows do not stay hidden for an admin who never signed out.
    LaunchedEffect(Unit) {
        viewModel.ensurePermissionsLoaded()
    }

    // Same rule as SettingsScreen: reuse the host's recorded layer when there is one, and
    // never draw a glass pane inside its own recording.
    val inheritedState = LocalGlassSource.current
    val ownState = rememberGlassState()
    val hazeState = inheritedState ?: ownState

    Box(modifier = Modifier.fillMaxSize().background(colors.canvas)) {
        Box(modifier = Modifier.fillMaxSize().glassSource(hazeState)) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(
                        top = 72.dp + LocalContentPadding.current,
                        bottom = 40.dp + LocalContentPadding.current,
                    ),
            ) {
                // ---- identity --------------------------------------------------
                SectionHeader(text = "账号")
                GroupedCard(modifier = Modifier.padding(horizontal = FreezerMetrics.gutter)) {
                    Column {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(
                                    horizontal = FreezerMetrics.rowInset,
                                    vertical = 14.dp,
                                ),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(14.dp),
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(48.dp)
                                    .background(colors.accent.copy(alpha = 0.14f), CircleShape),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    text = initialOfAccount(state.displayName, state.username),
                                    style = type.title3,
                                    color = colors.accent,
                                    maxLines = 1,
                                )
                            }
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = state.displayLabel.ifBlank { "未登录" },
                                    style = type.headline,
                                    color = colors.ink,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    // Role is display-only: the server owns authorisation.
                                    text = state.roleLabel,
                                    style = type.footnote,
                                    color = colors.inkSecondary,
                                )
                            }
                        }
                        InsetDivider()
                        GroupedRow(
                            title = "服务器地址",
                            value = state.serverAddress.ifBlank { "未配置" },
                            showChevron = false,
                        )
                        InsetDivider()
                        GroupedRow(
                            title = "已授予权限",
                            // Counting is misleading for an admin: `effective_permissions`
                            // returns every key true for a role=admin session (the server
                            // bypasses each check), so "17 项" reads like 17 individually
                            // granted switches. Say what it is instead of the number.
                            value = if (state.isAdmin) {
                                "全部（管理员跳过检查）"
                            } else {
                                "${state.grantedCount} 项"
                            },
                            subtitle = if (state.isAdmin) "管理员跳过所有权限检查" else null,
                            showChevron = false,
                        )
                    }
                }

                // ---- password ---------------------------------------------------
                SectionHeader(text = "安全")
                GroupedCard(modifier = Modifier.padding(horizontal = FreezerMetrics.gutter)) {
                    Column {
                        GroupedRow(
                            title = "修改密码",
                            subtitle = "修改后需要重新登录",
                            onClick = { showPasswordDialog = true },
                        )
                    }
                }

                // ---- personalisation -------------------------------------------
                // ONE link row, not a copy of the settings: the controls themselves
                // (外观 / 减弱透明 / 页边距 / 只读 / 服务器地址 / 版本号) live in
                // SettingsScreen and nowhere else. Rendering the same settings in two places
                // would give the app two sources of truth for values written to one DataStore.
                SectionHeader(text = "个性化选项")
                GroupedCard(modifier = Modifier.padding(horizontal = FreezerMetrics.gutter)) {
                    Column {
                        GroupedRow(
                            title = "个性化选项",
                            subtitle = "外观与主题 · 减弱透明效果 · 上下页边距 · 只读模式 · 服务器地址 · 版本号",
                            onClick = onOpenSettings,
                        )
                    }
                }

                // ---- admin / gated ---------------------------------------------
                // Every row below is HIDDEN (not disabled) for a normal user: showing an entry
                // that can only answer 403 is worse than not showing it.
                if (state.canManageBackup || state.canManageUsers || state.canEditPermissions) {
                    SectionHeader(text = "管理")
                    GroupedCard(modifier = Modifier.padding(horizontal = FreezerMetrics.gutter)) {
                        Column {
                            // Built as a list so a divider only ever appears BETWEEN two
                            // visible rows, never as a stray line at the top of the card.
                            val adminRows = buildList {
                                if (state.canManageBackup) {
                                    add(
                                        Triple(
                                            "备份选项",
                                            "服务器数据库备份与自动计划",
                                            onOpenBackup,
                                        ),
                                    )
                                }
                                if (state.canManageUsers) {
                                    add(
                                        Triple(
                                            "添加用户 / 密码管理",
                                            "新建账号、角色、启用停用、重置密码",
                                            onOpenAdminUsers,
                                        ),
                                    )
                                }
                                if (state.canEditPermissions) {
                                    add(
                                        Triple(
                                            "用户权限修改",
                                            "全局权限开关，对非管理员生效",
                                            onOpenAdminPermissions,
                                        ),
                                    )
                                }
                            }
                            adminRows.forEachIndexed { index, (title, subtitle, action) ->
                                if (index > 0) InsetDivider()
                                GroupedRow(
                                    title = title,
                                    subtitle = subtitle,
                                    onClick = action,
                                )
                            }
                        }
                    }
                }

                // ---- sign out ---------------------------------------------------
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = FreezerMetrics.gutter, vertical = 20.dp)
                        .background(colors.surface, FreezerShapes.medium)
                        .clickable { confirmSignOut = true }
                        .padding(vertical = 16.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(text = "退出登录", style = type.body, color = colors.danger)
                }

                Spacer(Modifier.height(24.dp))
            }
        }

        // Floating glass title bar, OUTSIDE the recording box so it can sample that layer.
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 8.dp, end = FreezerMetrics.gutter, top = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(FreezerMetrics.touchTarget)
                    .clickable(onClick = onBack),
                contentAlignment = Alignment.Center,
            ) {
                AppIcon(AppIcons.Back, contentDescription = "返回", tint = colors.accent)
            }
            Text(
                text = "账号",
                style = type.largeTitle,
                color = colors.ink,
                modifier = Modifier.padding(start = 4.dp),
            )
        }
    }

    // ---- change password dialog ------------------------------------------
    if (showPasswordDialog) {
        ChangePasswordDialog(
            busy = state.changingPassword,
            error = state.passwordError,
            done = state.passwordDone,
            onDismiss = {
                showPasswordDialog = false
                viewModel.dismissPasswordDialog()
            },
            onConfirm = { old, new, confirm ->
                viewModel.changePassword(old, new, confirm)
            },
            onSignedOut = {
                // The server revoked every session on success, so the only honest next
                // step is the login screen.
                showPasswordDialog = false
                viewModel.signOut()
            },
        )
    }

    if (confirmSignOut) {
        AlertDialog(
            onDismissRequest = { confirmSignOut = false },
            containerColor = colors.surface,
            title = { Text(text = "退出登录？", style = type.title3, color = colors.ink) },
            text = {
                Text(
                    text = "未上报的操作记录将被丢弃。已保存的样本不受影响。",
                    style = type.body,
                    color = colors.inkSecondary,
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmSignOut = false
                    viewModel.signOut()
                }) { Text(text = "退出", color = colors.danger) }
            },
            dismissButton = {
                TextButton(onClick = { confirmSignOut = false }) { Text(text = "取消", color = colors.accent) }
            },
        )
    }
}

/**
 * 原密码 / 新密码 / 确认, with the server's own 400 reason shown inline.
 *
 * The dialog stays open on failure so the typed old password is not lost - the reason is
 * exactly the case where the user wants to fix the field and retry.
 */
@Composable
private fun ChangePasswordDialog(
    busy: Boolean,
    error: String?,
    done: Boolean,
    onDismiss: () -> Unit,
    onConfirm: (old: String, new: String, confirm: String) -> Unit,
    onSignedOut: () -> Unit,
) {
    val colors = LocalFreezerColors.current
    val type = LocalFreezerType.current
    var oldPassword by remember { mutableStateOf("") }
    var newPassword by remember { mutableStateOf("") }
    var confirmPassword by remember { mutableStateOf("") }

    // A password change revokes this session server-side, so a success immediately ends the
    // login: staying on the screen would only work until the next request.
    LaunchedEffect(done) {
        if (done) onSignedOut()
    }

    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        containerColor = colors.surface,
        title = { Text(text = "修改密码", style = type.title3, color = colors.ink) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = oldPassword,
                    onValueChange = { oldPassword = it },
                    label = { Text("原密码") },
                    singleLine = true,
                    enabled = !busy,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = newPassword,
                    onValueChange = { newPassword = it },
                    label = { Text("新密码") },
                    singleLine = true,
                    enabled = !busy,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = confirmPassword,
                    onValueChange = { confirmPassword = it },
                    label = { Text("确认新密码") },
                    singleLine = true,
                    enabled = !busy,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    text = "新密码至少 4 位",
                    style = type.caption,
                    color = colors.inkTertiary,
                )
                if (error != null) {
                    Text(
                        text = error,
                        style = type.footnote,
                        color = colors.danger,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = !busy && oldPassword.isNotEmpty() && newPassword.isNotEmpty(),
                onClick = { onConfirm(oldPassword, newPassword, confirmPassword) },
            ) {
                Text(
                    text = if (busy) "提交中…" else "修改",
                    color = if (busy) colors.inkTertiary else colors.accent,
                )
            }
        },
        dismissButton = {
            TextButton(enabled = !busy, onClick = onDismiss) {
                Text(text = "取消", color = colors.accent)
            }
        },
    )
}

/** Same one-code-point rule the top bar uses for its avatar. */
internal fun initialOfAccount(displayName: String, username: String): String =
    accountInitialOf(displayName, username)
