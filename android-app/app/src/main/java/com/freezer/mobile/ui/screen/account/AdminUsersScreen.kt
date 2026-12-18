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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.freezer.mobile.data.api.AdminUserDto
import com.freezer.mobile.ui.component.AppIcon
import com.freezer.mobile.ui.component.AppIcons
import com.freezer.mobile.ui.component.accountInitialOf
import com.freezer.mobile.ui.containerFactory
import com.freezer.mobile.ui.theme.FreezerMetrics
import com.freezer.mobile.ui.theme.GroupedCard
import com.freezer.mobile.ui.theme.InsetDivider
import com.freezer.mobile.ui.theme.LocalContentPadding
import com.freezer.mobile.ui.theme.LocalFreezerColors
import com.freezer.mobile.ui.theme.LocalFreezerType
import com.freezer.mobile.ui.theme.LocalGlassSource
import com.freezer.mobile.ui.theme.SectionHeader
import com.freezer.mobile.ui.theme.TintedTextButton
import com.freezer.mobile.ui.theme.glassSource
import com.freezer.mobile.ui.theme.rememberGlassState

/**
 * 添加用户 / 密码管理 - the admin user list.
 *
 * iOS-grouped-list treatment, same as the settings screen: one card per account group, rows
 * with a trailing control, destructive actions tinted.
 *
 * Deliberately NOT here: per-user permission checkboxes. The server has no per-user
 * permissions - `update_user` accepts role/displayName/disabled only, and grants live in one
 * global table - so those switches are on 用户权限修改 (see [AdminPermissionsScreen]).
 */
@Composable
fun AdminUsersScreen(
    onBack: () -> Unit,
    viewModel: AdminUsersViewModel = viewModel(factory = containerFactory { AdminUsersViewModel(it) }),
) {
    val colors = LocalFreezerColors.current
    val type = LocalFreezerType.current
    val state by viewModel.state.collectAsStateWithLifecycle()

    var showCreate by remember { mutableStateOf(false) }

    // The dialog closes ONLY once the server confirmed the creation (see `createSucceeded`),
    // so a duplicate username keeps the typed values and shows the server's reason.
    LaunchedEffect(state.createSucceeded) {
        if (state.createSucceeded > 0) showCreate = false
    }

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
                if (state.forbidden) {
                    SectionHeader(text = "无法访问")
                    GroupedCard(modifier = Modifier.padding(horizontal = FreezerMetrics.gutter)) {
                        Text(
                            text = "需要管理员权限。服务器对 /api/admin/users 的检查是角色级的。",
                            style = type.footnote,
                            color = colors.inkSecondary,
                            modifier = Modifier.padding(FreezerMetrics.rowInset),
                        )
                    }
                }

                SectionHeader(text = "账号（${state.users.size}）")
                GroupedCard(modifier = Modifier.padding(horizontal = FreezerMetrics.gutter)) {
                    Column {
                        if (state.users.isEmpty() && !state.loading) {
                            Text(
                                text = if (state.error != null) state.error!! else "还没有账号",
                                style = type.footnote,
                                color = if (state.error != null) colors.danger else colors.inkSecondary,
                                modifier = Modifier.padding(FreezerMetrics.rowInset),
                            )
                        }
                        state.users.forEachIndexed { index, user ->
                            if (index > 0) InsetDivider()
                            UserRow(
                                user = user,
                                busy = state.busyUsername == user.username,
                                enabled = !state.readOnly,
                                onSetRole = { role -> viewModel.setRole(user.username, role) },
                                onSetEnabled = { on -> viewModel.setEnabled(user.username, on) },
                                onResetPassword = { viewModel.askResetPassword(user.username) },
                            )
                        }
                    }
                }

                // A failure has to be visible even when the list is populated: the "last admin"
                // rejection used to leave no trace because this text was only rendered for an
                // EMPTY list.
                state.error?.let { error ->
                    Text(
                        text = error,
                        style = type.footnote,
                        color = colors.danger,
                        modifier = Modifier.padding(
                            horizontal = FreezerMetrics.gutter,
                            vertical = 10.dp,
                        ),
                    )
                }

                if (state.message != null) {
                    Text(
                        text = state.message!!,
                        style = type.caption,
                        color = colors.success,
                        modifier = Modifier.padding(horizontal = FreezerMetrics.gutter, vertical = 8.dp),
                    )
                }

                Spacer(Modifier.height(24.dp))
            }
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 8.dp, end = 12.dp, top = 10.dp),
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
                text = "用户管理",
                style = type.title2,
                color = colors.ink,
                modifier = Modifier.weight(1f).padding(start = 4.dp),
            )
            if (!state.readOnly) {
                TintedTextButton(text = "新建用户", onClick = { showCreate = true })
            }
        }
    }

    if (showCreate) {
        CreateUserDialog(
            busy = state.creating,
            error = state.error,
            onDismiss = {
                showCreate = false
                viewModel.clearNotices()
            },
            onConfirm = { username, password, displayName, role ->
                viewModel.createUser(username, password, displayName, role)
            },
        )
    }

    state.resetTarget?.let { target ->
        ResetPasswordDialog(
            username = target,
            onDismiss = { viewModel.cancelResetPassword() },
            onConfirm = { password -> viewModel.confirmResetPassword(password) },
        )
    }
}

/** One account: name, role switch, enable switch, reset-password action. */
@Composable
private fun UserRow(
    user: AdminUserDto,
    busy: Boolean,
    enabled: Boolean,
    onSetRole: (String) -> Unit,
    onSetEnabled: (Boolean) -> Unit,
    onResetPassword: () -> Unit,
) {
    val colors = LocalFreezerColors.current
    val type = LocalFreezerType.current
    val isAdmin = user.role.trim().lowercase() == "admin"

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = FreezerMetrics.rowInset, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                modifier = Modifier
                    .size(34.dp)
                    .background(
                        (if (isAdmin) colors.accent else colors.inkTertiary).copy(alpha = 0.14f),
                        CircleShape,
                    ),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = accountInitialOf(user.displayName, user.username),
                    style = type.subheadline,
                    color = if (isAdmin) colors.accent else colors.inkSecondary,
                    maxLines = 1,
                )
            }
            Column(modifier = Modifier.weight(1f).padding(start = 10.dp)) {
                Text(
                    text = user.displayName.ifBlank { user.username },
                    style = type.body,
                    color = if (user.disabled) colors.inkTertiary else colors.ink,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = buildString {
                        append(user.username)
                        append(" · ")
                        append(if (isAdmin) "管理员" else "普通用户")
                        if (user.disabled) append(" · 已停用")
                        if (busy) append(" · 处理中…")
                    },
                    style = type.caption,
                    color = colors.inkSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            TintedTextButton(
                text = "重置密码",
                enabled = enabled && !busy,
                onClick = onResetPassword,
            )
        }

        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = "管理员角色",
                style = type.footnote,
                color = colors.inkSecondary,
                modifier = Modifier.weight(1f),
            )
            Switch(
                checked = isAdmin,
                enabled = enabled && !busy,
                onCheckedChange = { checked -> onSetRole(if (checked) "admin" else "user") },
                colors = SwitchDefaults.colors(
                    checkedThumbColor = colors.surface,
                    checkedTrackColor = colors.accent,
                    uncheckedThumbColor = colors.surface,
                    uncheckedTrackColor = colors.surfaceActive,
                    uncheckedBorderColor = colors.border,
                ),
            )
        }

        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = "启用账号",
                style = type.footnote,
                color = colors.inkSecondary,
                modifier = Modifier.weight(1f),
            )
            Switch(
                checked = !user.disabled,
                enabled = enabled && !busy,
                onCheckedChange = { checked -> onSetEnabled(checked) },
                colors = SwitchDefaults.colors(
                    checkedThumbColor = colors.surface,
                    checkedTrackColor = colors.success,
                    uncheckedThumbColor = colors.surface,
                    uncheckedTrackColor = colors.surfaceActive,
                    uncheckedBorderColor = colors.border,
                ),
            )
        }

        if (user.hasPassword) {
            // Only informational: "no password" is only possible for an imported account,
            // and the reset action above is the fix either way.
            Text(
                text = "可用密码登录",
                style = type.caption2,
                color = colors.inkTertiary,
            )
        }
    }
}

/**
 * 新建用户: username / password / display name / role.
 *
 * Every failure (duplicate name, short password) comes back from the server and is shown in
 * the dialog; the dialog is NOT closed optimistically, so the typed values survive a retry.
 */
@Composable
private fun CreateUserDialog(
    busy: Boolean,
    error: String?,
    onDismiss: () -> Unit,
    onConfirm: (username: String, password: String, displayName: String, role: String) -> Unit,
) {
    val colors = LocalFreezerColors.current
    val type = LocalFreezerType.current
    var username by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var displayName by remember { mutableStateOf("") }
    var asAdmin by remember { mutableStateOf(false) }

    androidx.compose.material3.AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        containerColor = colors.surface,
        title = { Text(text = "新建用户", style = type.title3, color = colors.ink) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                androidx.compose.material3.OutlinedTextField(
                    value = username,
                    onValueChange = { username = it },
                    label = { Text("用户名") },
                    singleLine = true,
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth(),
                )
                androidx.compose.material3.OutlinedTextField(
                    value = displayName,
                    onValueChange = { displayName = it },
                    label = { Text("显示名（可空）") },
                    singleLine = true,
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth(),
                )
                androidx.compose.material3.OutlinedTextField(
                    value = password,
                    onValueChange = { password = it },
                    label = { Text("密码（至少 4 位）") },
                    singleLine = true,
                    enabled = !busy,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = "设为管理员",
                        style = type.footnote,
                        color = colors.inkSecondary,
                        modifier = Modifier.weight(1f),
                    )
                    Switch(
                        checked = asAdmin,
                        enabled = !busy,
                        onCheckedChange = { asAdmin = it },
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = colors.surface,
                            checkedTrackColor = colors.accent,
                            uncheckedThumbColor = colors.surface,
                            uncheckedTrackColor = colors.surfaceActive,
                            uncheckedBorderColor = colors.border,
                        ),
                    )
                }
                if (error != null) {
                    Text(text = error, style = type.footnote, color = colors.danger)
                }
            }
        },
        confirmButton = {
            androidx.compose.material3.TextButton(
                enabled = !busy && username.isNotBlank() && password.length >= 4,
                onClick = {
                    onConfirm(
                        username.trim(),
                        password,
                        displayName.trim(),
                        if (asAdmin) "admin" else "user",
                    )
                },
            ) {
                Text(
                    text = if (busy) "创建中…" else "创建",
                    color = if (busy) colors.inkTertiary else colors.accent,
                )
            }
        },
        dismissButton = {
            androidx.compose.material3.TextButton(enabled = !busy, onClick = onDismiss) {
                Text(text = "取消", color = colors.accent)
            }
        },
    )
}

/** 重置密码: one field, server minimum 4 characters, reason shown inline. */
@Composable
private fun ResetPasswordDialog(
    username: String,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
) {
    val colors = LocalFreezerColors.current
    val type = LocalFreezerType.current
    var password by remember { mutableStateOf("") }

    androidx.compose.material3.AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = colors.surface,
        title = { Text(text = "重置密码", style = type.title3, color = colors.ink) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = "为 $username 设置新密码。该账号已登录的会话会被立即注销。",
                    style = type.footnote,
                    color = colors.inkSecondary,
                )
                androidx.compose.material3.OutlinedTextField(
                    value = password,
                    onValueChange = { password = it },
                    label = { Text("新密码（至少 4 位）") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            androidx.compose.material3.TextButton(
                enabled = password.length >= 4,
                onClick = { onConfirm(password) },
            ) { Text(text = "重置", color = colors.accent) }
        },
        dismissButton = {
            androidx.compose.material3.TextButton(onClick = onDismiss) {
                Text(text = "取消", color = colors.accent)
            }
        },
    )
}
