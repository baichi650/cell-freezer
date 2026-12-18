package com.freezer.mobile.ui.screen.home

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.freezer.mobile.ui.component.UnderlineField
import com.freezer.mobile.ui.theme.FreezerMetrics
import com.freezer.mobile.ui.theme.FreezerShapes
import com.freezer.mobile.ui.theme.LocalFreezerColors
import com.freezer.mobile.ui.theme.LocalFreezerType

/** What the create sheet is currently building. */
sealed interface CreateTarget {
    data class Folder(val parentId: String?) : CreateTarget
    data class Box(val folderId: String, val folderName: String) : CreateTarget
}

/**
 * Create dialog for folders and containers.
 *
 * One composable for both because the fields differ by a single row (grid size) and the
 * validation story is identical. All the real work happens in `CreateRepository`; this
 * only collects input and reports the outcome, which keeps a 409 conflict from being
 * silently swallowed.
 */
@Composable
fun CreateDialog(
    target: CreateTarget,
    busy: Boolean,
    error: String?,
    onDismiss: () -> Unit,
    onConfirmFolder: (name: String, isPrivate: Boolean) -> Unit,
    onConfirmBox: (name: String, rows: Int, cols: Int, isPrivate: Boolean) -> Unit,
) {
    val colors = LocalFreezerColors.current
    val type = LocalFreezerType.current

    var name by remember(target) { mutableStateOf("") }
    var isPrivate by remember(target) { mutableStateOf(false) }
    var rows by remember(target) { mutableStateOf("9") }
    var cols by remember(target) { mutableStateOf("9") }

    val title = when (target) {
        is CreateTarget.Folder -> "新建文件夹"
        is CreateTarget.Box -> "新建容器"
    }
    val subtitle = when (target) {
        is CreateTarget.Folder -> target.parentId?.let { "位置：$it" } ?: "位置：根目录"
        is CreateTarget.Box -> "位置：${target.folderName}"
    }

    // 26 rows (A-Z) and 99 columns match the container limits the server validates.
    val rowsInt = rows.toIntOrNull()
    val colsInt = cols.toIntOrNull()
    val sizeValid = rowsInt != null && colsInt != null &&
        rowsInt in 1..26 && colsInt in 1..99
    val valid = name.isNotBlank() && (target !is CreateTarget.Box || sizeValid)

    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        containerColor = colors.surface,
        title = {
            Column {
                Text(text = title, style = type.title3, color = colors.ink)
                Text(text = subtitle, style = type.caption, color = colors.inkTertiary)
            }
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                UnderlineField(
                    label = "名称",
                    value = name,
                    onValueChange = { name = it },
                    placeholder = if (target is CreateTarget.Box) "例如 张慧梨菌液-2" else "例如 液氮区",
                    enabled = !busy,
                )

                if (target is CreateTarget.Box) {
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Box(modifier = Modifier.weight(1f)) {
                            UnderlineField(
                                label = "行",
                                value = rows,
                                onValueChange = { rows = it.filter(Char::isDigit).take(2) },
                                placeholder = "9",
                                keyboardType = KeyboardType.Number,
                                enabled = !busy,
                            )
                        }
                        Box(modifier = Modifier.weight(1f)) {
                            UnderlineField(
                                label = "列",
                                value = cols,
                                onValueChange = { cols = it.filter(Char::isDigit).take(2) },
                                placeholder = "9",
                                keyboardType = KeyboardType.Number,
                                enabled = !busy,
                            )
                        }
                    }
                    if (!sizeValid) {
                        Text(
                            text = "行 1–26，列 1–99",
                            style = type.caption,
                            color = colors.warning,
                        )
                    }
                }

                // Visibility toggle: two pills, cheaper than a switch plus label.
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    ScopePill(
                        label = "公开",
                        selected = !isPrivate,
                        enabled = !busy,
                        onClick = { isPrivate = false },
                    )
                    ScopePill(
                        label = "私密",
                        selected = isPrivate,
                        enabled = !busy,
                        onClick = { isPrivate = true },
                    )
                }

                if (error != null) {
                    Text(text = error, style = type.caption, color = colors.warning)
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = valid && !busy,
                onClick = {
                    when (target) {
                        is CreateTarget.Folder -> onConfirmFolder(name.trim(), isPrivate)
                        is CreateTarget.Box -> onConfirmBox(
                            name.trim(),
                            rowsInt ?: 0,
                            colsInt ?: 0,
                            isPrivate,
                        )
                    }
                },
            ) {
                Text(
                    text = if (busy) "创建中…" else "创建",
                    color = if (valid && !busy) colors.accent else colors.inkTertiary,
                )
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !busy) {
                Text(text = "取消", color = colors.inkSecondary)
            }
        },
    )
}

@Composable
private fun ScopePill(
    label: String,
    selected: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val colors = LocalFreezerColors.current
    val type = LocalFreezerType.current
    Text(
        text = label,
        style = type.caption,
        color = when {
            !enabled -> colors.inkTertiary
            selected -> androidx.compose.ui.graphics.Color.White
            else -> colors.inkSecondary
        },
        modifier = Modifier
            .heightIn(min = 32.dp)
            .background(
                if (selected) colors.accent else colors.surfaceHover,
                FreezerShapes.pill,
            )
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 6.dp),
    )
}
