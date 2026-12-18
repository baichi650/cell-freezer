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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.freezer.mobile.ui.component.AppIcon
import com.freezer.mobile.ui.component.AppIcons
import com.freezer.mobile.ui.containerFactory
import com.freezer.mobile.ui.theme.FreezerMetrics
import com.freezer.mobile.ui.theme.GroupedCard
import com.freezer.mobile.ui.theme.InsetDivider
import com.freezer.mobile.ui.theme.LocalContentPadding
import com.freezer.mobile.ui.theme.LocalFreezerColors
import com.freezer.mobile.ui.theme.LocalFreezerType
import com.freezer.mobile.ui.theme.LocalGlassSource
import com.freezer.mobile.ui.theme.SectionHeader
import com.freezer.mobile.ui.theme.glassSource
import com.freezer.mobile.ui.theme.rememberGlassState

/**
 * 权限设置: the global switch table, aligned with the desktop client.
 *
 * Same six groups, same fifteen keys and same group titles as the web client's modal - the
 * server contract (one table for every non-admin, resolved per request) has no per-user
 * permissions, so there are no per-user checkboxes here either.
 */
@Composable
fun AdminPermissionsScreen(
    onBack: () -> Unit,
    viewModel: AdminPermissionsViewModel = viewModel(factory = containerFactory { AdminPermissionsViewModel(it) }),
) {
    val colors = LocalFreezerColors.current
    val type = LocalFreezerType.current
    val state by viewModel.state.collectAsStateWithLifecycle()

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
                // One compact line instead of the old card: the desktop modal has no preamble,
                // but the admin-bypass rule is the one thing a user needs to know before
                // flipping switches and finding their own account unchanged.
                Text(
                    text = "这些开关是全局的，对全部普通用户生效；管理员（admin）绕过所有权限检查。",
                    style = type.footnote,
                    color = colors.inkSecondary,
                    modifier = Modifier.padding(
                        start = FreezerMetrics.rowInset,
                        end = FreezerMetrics.rowInset,
                        bottom = 4.dp,
                    ),
                )

                if (state.forbidden) {
                    SectionHeader(text = "无法访问")
                    GroupedCard(modifier = Modifier.padding(horizontal = FreezerMetrics.gutter)) {
                        Text(
                            text = "需要管理员权限。服务器对 /api/admin/permissions 的检查是角色级的。",
                            style = type.footnote,
                            color = colors.danger,
                            modifier = Modifier.padding(FreezerMetrics.rowInset),
                        )
                    }
                }

                for (group in PERMISSION_GROUPS) {
                    // Keys already present in the response are rendered from it; keys the
                    // server omitted still get a (off) switch, because DEFAULT_PERMISSIONS
                    // defines them and hiding one would make it un-toggleable.
                    SectionHeader(text = group.title)
                    GroupedCard(modifier = Modifier.padding(horizontal = FreezerMetrics.gutter)) {
                        Column {
                            group.keys.forEachIndexed { index, key ->
                                if (index > 0) InsetDivider()
                                PermissionRow(
                                    key = key,
                                    label = PERMISSION_LABELS[key] ?: key,
                                    granted = state.permissions[key] == true,
                                    busy = state.busyKey == key,
                                    enabled = !state.forbidden && state.busyKey.isEmpty(),
                                    onToggle = { granted -> viewModel.setPermission(key, granted) },
                                )
                            }
                        }
                    }
                }

                // NO 其他 section. The desktop client's 权限设置 renders PERMISSION_GROUPS and
                // nothing else, so any key the server returns that is not in a group is simply
                // not a switch there. This screen used to add an "其他" card for those keys,
                // which is how a handful of switches appeared on the phone that the desktop
                // had already removed. Parity is now exact: the six groups, or nothing.

                state.error?.let { error ->
                    Text(
                        text = error,
                        style = type.caption,
                        color = colors.danger,
                        modifier = Modifier.padding(horizontal = FreezerMetrics.gutter, vertical = 10.dp),
                    )
                }
                state.message?.let { message ->
                    Text(
                        text = message,
                        style = type.caption,
                        color = colors.success,
                        modifier = Modifier.padding(horizontal = FreezerMetrics.gutter, vertical = 10.dp),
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
                text = "权限设置",
                style = type.title2,
                color = colors.ink,
                modifier = Modifier.padding(start = 4.dp),
            )
        }
    }
}

@Composable
private fun PermissionRow(
    key: String,
    label: String,
    granted: Boolean,
    busy: Boolean,
    enabled: Boolean,
    onToggle: (Boolean) -> Unit,
) {
    val colors = LocalFreezerColors.current
    val type = LocalFreezerType.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = FreezerMetrics.compactRow)
            .padding(horizontal = FreezerMetrics.rowInset, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = label,
                style = type.body,
                color = if (enabled || busy) colors.ink else colors.inkTertiary,
            )
            // The raw key is shown because the server's error messages name KEYS, and a user
            // reporting "userCanMoveFolder failed" needs to find that row quickly.
            Text(
                text = if (busy) "保存中…" else key,
                style = type.caption2,
                color = colors.inkTertiary,
            )
        }
        Switch(
            checked = granted,
            enabled = enabled && !busy,
            onCheckedChange = onToggle,
            colors = SwitchDefaults.colors(
                checkedThumbColor = colors.surface,
                checkedTrackColor = colors.accent,
                uncheckedThumbColor = colors.surface,
                uncheckedTrackColor = colors.surfaceActive,
                uncheckedBorderColor = colors.border,
            ),
        )
    }
}
