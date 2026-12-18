package com.freezer.mobile.ui.screen.home

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.freezer.mobile.data.db.FolderEntity
import com.freezer.mobile.ui.component.AppIcon
import com.freezer.mobile.ui.component.AppIcons
import com.freezer.mobile.ui.component.UnderlineField
import com.freezer.mobile.ui.theme.FreezerMetrics
import com.freezer.mobile.ui.theme.FreezerShapes
import com.freezer.mobile.ui.theme.LocalFreezerColors
import com.freezer.mobile.ui.theme.LocalFreezerType

/** Which action the management sheet is performing. */
private enum class FolderAction { MENU, RENAME, MOVE }

/**
 * Management sheet for a single folder: rename, move, visibility, all in one dialog.
 *
 * One dialog rather than three keeps the drawer from growing a per-row action bar, and
 * matches how rarely these are used compared with plain navigation.
 *
 * Move targets are computed by the caller (it owns the tree); this sheet only renders the
 * list and reports the chosen parent.
 */
@Composable
fun FolderManageDialog(
    folder: FolderEntity,
    busy: Boolean,
    error: String?,
    moveTargets: List<Pair<String, String>>, // (id, display label); id "" = root
    descendants: Set<String>,
    onDismiss: () -> Unit,
    onRename: (String) -> Unit,
    onMove: (String?) -> Unit,
    onSetVisibility: (Boolean) -> Unit,
) {
    val colors = LocalFreezerColors.current
    val type = LocalFreezerType.current

    var action by remember(folder.id) { mutableStateOf(FolderAction.MENU) }
    var name by remember(folder.id) { mutableStateOf(folder.name) }

    val isPrivate = folder.visibility == "private"
    // A folder can never be moved into itself or into its own subtree.
    val legalTargets = moveTargets.filter { (id, _) -> id != folder.id && id !in descendants }

    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        containerColor = colors.surface,
        title = {
            Column {
                Text(
                    text = when (action) {
                        FolderAction.MENU -> folder.name.ifBlank { folder.id }
                        FolderAction.RENAME -> "重命名"
                        FolderAction.MOVE -> "移动到"
                    },
                    style = type.title3,
                    color = colors.ink,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = if (isPrivate) "私密 · 仅自己可见" else "公开 · 所有成员可见",
                    style = type.caption,
                    color = colors.inkTertiary,
                )
            }
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                when (action) {
                    FolderAction.MENU -> {
                        MenuRow("重命名", "改文件夹名称") { action = FolderAction.RENAME }
                        MenuRow("移动位置", "换到另一个父文件夹") { action = FolderAction.MOVE }
                        // Visibility is a DROP-DOWN, not a one-tap flip: the current value
                        // is always visible and both options are selectable, so the control
                        // reads as a setting rather than an action.
                        VisibilityDropdown(
                            isPrivate = isPrivate,
                            enabled = !busy,
                            onPick = { makePrivate ->
                                if (makePrivate != isPrivate) onSetVisibility(makePrivate)
                            },
                        )
                    }

                    FolderAction.RENAME -> {
                        UnderlineField(
                            label = "名称",
                            value = name,
                            onValueChange = { name = it },
                            enabled = !busy,
                        )
                    }

                    FolderAction.MOVE -> {
                        if (legalTargets.isEmpty()) {
                            Text(
                                text = "没有可用的目标位置",
                                style = type.caption,
                                color = colors.inkTertiary,
                            )
                        } else {
                            // Bounded list: the drawer is narrow and a folder count can
                            // be large, so this scrolls independently.
                            LazyColumn(modifier = Modifier.heightIn(max = 320.dp)) {
                                items(legalTargets, key = { it.first }) { (id, label) ->
                                    Text(
                                        text = label,
                                        style = type.body,
                                        color = colors.ink,
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .heightIn(min = FreezerMetrics.compactRow)
                                            .clickable(enabled = !busy) {
                                                onMove(id.ifBlank { null })
                                            }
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
                FolderAction.MENU -> {
                    TextButton(onClick = onDismiss, enabled = !busy) {
                        Text(text = "关闭", color = colors.accent)
                    }
                }

                FolderAction.RENAME -> {
                    TextButton(
                        enabled = !busy && name.isNotBlank() && name.trim() != folder.name,
                        onClick = { onRename(name.trim()) },
                    ) {
                        Text(
                            text = if (busy) "保存中…" else "保存",
                            color = if (!busy && name.isNotBlank()) colors.accent else colors.inkTertiary,
                        )
                    }
                }

                FolderAction.MOVE -> {
                    TextButton(onClick = { action = FolderAction.MENU }, enabled = !busy) {
                        Text(text = "返回", color = colors.inkSecondary)
                    }
                }
            }
        },
        dismissButton = {
            if (action != FolderAction.MENU) {
                TextButton(onClick = onDismiss, enabled = !busy) {
                    Text(text = "取消", color = colors.inkSecondary)
                }
            }
        },
    )
}

/**
 * Visibility as a drop-down.
 *
 * The trigger always shows the CURRENT value ("公开" / "私密" plus a chevron); tapping it
 * opens an anchored menu with both options and a check mark on the active one. Using a
 * menu instead of a toggle means the control states what it is, rather than offering an
 * action whose effect the user has to infer.
 */
@Composable
private fun VisibilityDropdown(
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
        Box {
            // --- trigger -------------------------------------------------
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

            // --- anchored menu -------------------------------------------
            DropdownMenu(
                expanded = open,
                onDismissRequest = { open = false },
                containerColor = colors.surface,
            ) {
                VisibilityOption(
                    label = "公开",
                    hint = "所有成员可见",
                    selected = !isPrivate,
                ) {
                    open = false
                    if (isPrivate) onPick(false)
                }
                VisibilityOption(
                    label = "私密",
                    hint = "仅自己可见",
                    selected = isPrivate,
                ) {
                    open = false
                    if (!isPrivate) onPick(true)
                }
            }
        }
    }
}

@Composable
private fun VisibilityOption(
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
            AppIcon(
                icon = AppIcons.Check,
                contentDescription = null,
                tint = colors.accent,
                size = 18.dp,
            )
        }
    }
}

/** Kept for the create dialog's compact 公开 / 私密 choice. */
@Composable
private fun MenuRow(
    text: String,
    hint: String,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {    val colors = LocalFreezerColors.current
    val type = LocalFreezerType.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = FreezerMetrics.compactRow)
            .background(colors.surfaceHover, FreezerShapes.medium)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = text,
                style = type.body,
                color = if (enabled) colors.ink else colors.inkTertiary,
            )
            Text(
                text = hint,
                style = type.caption,
                color = colors.inkTertiary,
            )
        }
    }
}
