package com.freezer.mobile.ui.screen.home

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.freezer.mobile.data.db.BoxEntity
import com.freezer.mobile.ui.component.AppIcon
import com.freezer.mobile.ui.component.AppIcons
import com.freezer.mobile.ui.component.UnderlineField
import com.freezer.mobile.ui.theme.FreezerMetrics
import com.freezer.mobile.ui.theme.FreezerShapes
import com.freezer.mobile.ui.theme.LocalFreezerColors
import com.freezer.mobile.ui.theme.LocalFreezerType

/** Which action the container sheet is performing. */
private enum class BoxAction { MENU, RENAME, MOVE }

/**
 * Management sheet for one container: rename, move, visibility.
 *
 * Mirrors [FolderManageDialog] deliberately - same three actions, same drop-down for
 * visibility - so the user learns one interaction and it works for both node types.
 */
@Composable
fun BoxManageDialog(
    box: BoxEntity,
    busy: Boolean,
    error: String?,
    moveTargets: List<Pair<String, String>>, // (folderId, label)
    onDismiss: () -> Unit,
    onRename: (String) -> Unit,
    onMove: (String) -> Unit,
    onSetVisibility: (Boolean) -> Unit,
) {
    val colors = LocalFreezerColors.current
    val type = LocalFreezerType.current

    var action by remember(box.id) { mutableStateOf(BoxAction.MENU) }
    var name by remember(box.id) { mutableStateOf(box.name) }
    val isPrivate = box.visibility == "private"

    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        containerColor = colors.surface,
        title = {
            Column {
                Text(
                    text = when (action) {
                        BoxAction.MENU -> box.name.ifBlank { box.id }
                        BoxAction.RENAME -> "重命名"
                        BoxAction.MOVE -> "移动到"
                    },
                    style = type.title3,
                    color = colors.ink,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = "${box.rows}×${box.cols} · ${box.sampleCount}/${box.capacity}",
                    style = type.caption,
                    color = colors.inkTertiary,
                )
            }
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                when (action) {
                    BoxAction.MENU -> {
                        MenuItem("重命名", "改容器名称") { action = BoxAction.RENAME }
                        MenuItem("移动位置", "换到另一个文件夹") { action = BoxAction.MOVE }
                        // Same drop-down as folders: state, not action.
                        BoxVisibilityDropdown(
                            isPrivate = isPrivate,
                            enabled = !busy,
                            onPick = { makePrivate ->
                                if (makePrivate != isPrivate) onSetVisibility(makePrivate)
                            },
                        )
                    }

                    BoxAction.RENAME -> {
                        UnderlineField(
                            label = "名称",
                            value = name,
                            onValueChange = { name = it },
                            enabled = !busy,
                        )
                    }

                    BoxAction.MOVE -> {
                        val targets = moveTargets.filter { it.first != box.folderId }
                        if (targets.isEmpty()) {
                            Text(
                                text = "没有其他文件夹可移动",
                                style = type.caption,
                                color = colors.inkTertiary,
                            )
                        } else {
                            LazyColumn(modifier = Modifier.heightIn(max = 320.dp)) {
                                items(targets, key = { it.first }) { (id, label) ->
                                    Text(
                                        text = label,
                                        style = type.body,
                                        color = colors.ink,
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .heightIn(min = FreezerMetrics.compactRow)
                                            .clickable(enabled = !busy) { onMove(id) }
                                            .padding(horizontal = 4.dp, vertical = 14.dp),
                                    )
                                }
                            }
                        }
                    }
                }

                if (error != null) {
                    Text(text = error, style = type.caption, color = colors.warning)
                }
            }
        },
        confirmButton = {
            when (action) {
                BoxAction.MENU -> {
                    TextButton(onClick = onDismiss, enabled = !busy) {
                        Text(text = "关闭", color = colors.accent)
                    }
                }

                BoxAction.RENAME -> {
                    TextButton(
                        enabled = !busy && name.isNotBlank() && name.trim() != box.name,
                        onClick = { onRename(name.trim()) },
                    ) {
                        Text(
                            text = if (busy) "保存中…" else "保存",
                            color = if (!busy && name.isNotBlank()) colors.accent else colors.inkTertiary,
                        )
                    }
                }

                BoxAction.MOVE -> {
                    TextButton(onClick = { action = BoxAction.MENU }, enabled = !busy) {
                        Text(text = "返回", color = colors.inkSecondary)
                    }
                }
            }
        },
        dismissButton = {
            if (action != BoxAction.MENU) {
                TextButton(onClick = onDismiss, enabled = !busy) {
                    Text(text = "取消", color = colors.inkSecondary)
                }
            }
        },
    )
}

@Composable
private fun MenuItem(text: String, hint: String, onClick: () -> Unit) {
    val colors = LocalFreezerColors.current
    val type = LocalFreezerType.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = FreezerMetrics.compactRow)
            .background(colors.surfaceHover, FreezerShapes.medium)
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(text = text, style = type.body, color = colors.ink)
            Text(text = hint, style = type.caption, color = colors.inkTertiary)
        }
    }
}

/** Visibility drop-down for a container; identical behaviour to the folder one. */
@Composable
private fun BoxVisibilityDropdown(
    isPrivate: Boolean,
    enabled: Boolean,
    onPick: (Boolean) -> Unit,
) {
    val colors = LocalFreezerColors.current
    val type = LocalFreezerType.current
    var open by remember { mutableStateOf(false) }

    Column {
        Text(
            text = "可见性",
            style = type.caption,
            color = colors.inkTertiary,
            modifier = Modifier.padding(bottom = 4.dp),
        )
        androidx.compose.foundation.layout.Box {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = FreezerMetrics.compactRow)
                    .background(colors.surfaceHover, FreezerShapes.medium)
                    .clickable(enabled = enabled) { open = true }
                    .padding(horizontal = 14.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = if (isPrivate) "私密" else "公开",
                        style = type.body,
                        color = if (enabled) colors.ink else colors.inkTertiary,
                    )
                    Text(
                        text = if (isPrivate) "仅自己可见" else "所有成员可见",
                        style = type.caption,
                        color = colors.inkTertiary,
                    )
                }
                AppIcon(
                    icon = AppIcons.ExpandMore,
                    contentDescription = "选择可见性",
                    tint = if (enabled) colors.inkSecondary else colors.inkTertiary,
                    size = 20.dp,
                )
            }

            DropdownMenu(
                expanded = open,
                onDismissRequest = { open = false },
                containerColor = colors.surface,
            ) {
                BoxVisibilityOption("公开", "所有成员可见", !isPrivate) {
                    open = false
                    if (isPrivate) onPick(false)
                }
                BoxVisibilityOption("私密", "仅自己可见", isPrivate) {
                    open = false
                    if (!isPrivate) onPick(true)
                }
            }
        }
    }
}

@Composable
private fun BoxVisibilityOption(
    label: String,
    hint: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val colors = LocalFreezerColors.current
    val type = LocalFreezerType.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = label,
                style = type.body,
                color = if (selected) colors.accent else colors.ink,
            )
            Text(text = hint, style = type.caption, color = colors.inkTertiary)
        }
        if (selected) {
            AppIcon(AppIcons.Check, contentDescription = null, tint = colors.accent, size = 18.dp)
        }
    }
}
