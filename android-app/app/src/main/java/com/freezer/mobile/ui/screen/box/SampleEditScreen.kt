package com.freezer.mobile.ui.screen.box

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.freezer.mobile.core.PositionCodec
import com.freezer.mobile.data.mapper.VialFields
import com.freezer.mobile.ui.component.UnderlineField
import com.freezer.mobile.ui.theme.FreezerMetrics
import com.freezer.mobile.ui.theme.FreezerShapes
import com.freezer.mobile.ui.theme.FreezerType
import com.freezer.mobile.ui.theme.LocalFreezerColors
import com.freezer.mobile.ui.theme.LocalFreezerType
import com.freezer.mobile.ui.theme.SectionHeader
import com.freezer.mobile.ui.theme.TintedTextButton
import kotlinx.serialization.json.JsonObject




/**
 * Sample editor.
 *
 * The form is seeded from a deep copy of the ORIGINAL record and the submit path
 * merges the typed values onto that copy, so untouched fields (including unknown
 * ones such as `customFieldXYZ`) are echoed back unchanged. A commit replaces the
 * whole record server-side, so anything not echoed would be deleted (§4.5 pit 4).
 */
@Composable
fun SampleEditScreen(
    pos: String,
    original: JsonObject?,
    rowLabels: List<String>?,
    colLabels: List<String>?,
    onDismiss: () -> Unit,
    onSave: (JsonObject) -> Unit,
    /** Loads a previously saved draft for this cell, if any (crash recovery). */
    loadDraft: suspend () -> JsonObject? = { null },
    /** Persists the in-progress form so a process kill cannot lose it. */
    onDraftChanged: (JsonObject) -> Unit = {},
) {
    val colors = LocalFreezerColors.current
    val text = LocalFreezerType.current
    val initialType = VialFields.type(original).ifBlank { "cell" }
    var type by remember { mutableStateOf(initialType) }
    val values = remember { mutableStateMapOf<String, String>() }
    var showMore by remember { mutableStateOf(false) }
    var pendingTypeSwitch by remember { mutableStateOf<String?>(null) }
    var seeded by remember { mutableStateOf(false) }
    var restoredDraft by remember { mutableStateOf(false) }

    // Seed once. A stored draft wins over the server record: it is the newer edit
    // that the process kill interrupted (M2 "草稿恢复").
    LaunchedEffect(Unit) {
        val draft = loadDraft()
        if (draft != null) {
            restoredDraft = true
            val draftType = VialFields.type(draft)
            type = draftType
            values.clear()
            values.putAll(SampleFormSpec.initialValues(draft, draftType))
        } else {
            values.clear()
            values.putAll(SampleFormSpec.initialValues(original, initialType))
        }
        seeded = true
    }

    // Keep the draft in Room while the user types, so a kill/crash restores it.
    // Only fires after seeding, never with an empty form.
    LaunchedEffect(values.toMap(), type, seeded) {
        if (!seeded) return@LaunchedEffect
        val snapshot = VialFields.merge(original, type, values)
        if (VialFields.hasContent(snapshot)) {
            onDraftChanged(snapshot)
        }
    }

    Column(modifier = Modifier.fillMaxSize().background(colors.canvas)) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "←",
                style = MaterialTheme.typography.titleMedium,
                color = colors.ink,
                modifier = Modifier.clickable(onClick = onDismiss).padding(8.dp),
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "编辑 ${PositionCodec.display(pos, rowLabels, colLabels)}",
                    style = text.title3,
                    color = colors.ink,
                )
                Text(
                    text = pos,
                    style = text.caption,
                    color = colors.inkTertiary,
                )
            }
            TintedTextButton(
                text = "保存",
                onClick = {
                    val merged = VialFields.merge(original, type, values)
                    onSave(merged)
                },
            )
        }

        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = FreezerMetrics.gutter),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            if (restoredDraft) {
                // Tell the user this form is the interrupted edit, not the server's
                // current state - otherwise a restored draft looks like live data.
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(colors.warning.copy(alpha = 0.12f), FreezerShapes.small)
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(modifier = Modifier.size(6.dp).background(colors.warning, CircleShape))
                    Text(
                        text = "已恢复未提交的草稿 · 保存时按当前服务端版本校验",
                        style = text.caption,
                        color = colors.ink,
                    )
                }
            }
            SectionHeader(text = "样本类型")
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                // Six chips wrap in two rows on phones; a Column of Rows avoids a
                // FlowRow dependency while keeping the 48dp touch target.
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        SampleFormSpec.typeOrder.take(3).forEach { candidate ->
                            TypeChip(
                                type = candidate,
                                selected = candidate == type,
                                onClick = {
                                    if (candidate != type) pendingTypeSwitch = candidate
                                },
                            )
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        SampleFormSpec.typeOrder.drop(3).forEach { candidate ->
                            TypeChip(
                                type = candidate,
                                selected = candidate == type,
                                onClick = {
                                    if (candidate != type) pendingTypeSwitch = candidate
                                },
                            )
                        }
                    }
                }
            }

            for (field in SampleFormSpec.primaryFields(type)) {
                UnderlineField(
                    label = field.label,
                    value = values[field.key].orEmpty(),
                    onValueChange = { values[field.key] = it },
                    placeholder = field.placeholder,
                    singleLine = !field.multiline,
                    minLines = if (field.multiline) 3 else 1,
                )
            }

            val secondary = SampleFormSpec.secondaryFields(type)
            if (secondary.isNotEmpty()) {
                Text(
                    text = if (showMore) "▾ 更多字段（${secondary.size}）" else "▸ 更多字段（${secondary.size}）",
                    style = MaterialTheme.typography.labelMedium,
                    color = colors.accent,
                    modifier = Modifier.clickable { showMore = !showMore }.padding(vertical = 6.dp),
                )
                if (showMore) {
                    for (field in secondary) {
                        UnderlineField(
                            label = field.label,
                            value = values[field.key].orEmpty(),
                            onValueChange = { values[field.key] = it },
                            placeholder = field.placeholder,
                        )
                    }
                }
            }

            val count = VialFields.attachmentsCount(original)
            if (count > 0) {
                Text(
                    text = "附件 $count 个 · 手机端暂不支持预览与上传（M5）",
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.inkTertiary,
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth().padding(vertical = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                PrimaryButton(
                    text = "保存",
                    enabled = true,
                    modifier = Modifier.weight(1f),
                ) {
                    onSave(VialFields.merge(original, type, values))
                }
            }
            Box(modifier = Modifier.height(48.dp))
        }
    }

    // Switching type silently drops fields server-side; warn before it happens.
    pendingTypeSwitch?.let { target ->
        val droppedLabels = SampleFormSpec.fieldsDropped(type, target, values, original)
        AlertDialog(
            onDismissRequest = { pendingTypeSwitch = null },
            title = { Text("切换类型会丢弃字段") },
            text = {
                Text(
                    if (droppedLabels.isEmpty()) {
                        "将切换为「${FreezerType.label(target)}」。"
                    } else {
                        "切换为「${FreezerType.label(target)}」后，" +
                            droppedLabels.joinToString("、") + " 将被清除。"
                    },
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    type = target
                    // Keep only the fields the new type supports, seeded from originals
                    // where the value is not already present in the form.
                    val allowed = SampleFormSpec.fieldsFor(target)
                    val next = LinkedHashMap(SampleFormSpec.initialValues(original, target))
                    for (field in allowed) {
                        values[field.key]?.let { next[field.key] = it }
                    }
                    values.clear()
                    values.putAll(next)
                    pendingTypeSwitch = null
                }) { Text("确认切换") }
            },
            dismissButton = {
                TextButton(onClick = { pendingTypeSwitch = null }) { Text("取消") }
            },
        )
    }
}

@Composable
private fun TypeChip(
    type: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val colors = LocalFreezerColors.current
    val tint = FreezerType.color(type)
    Box(
        modifier = Modifier
            .height(FreezerMetrics.touchTarget)
            .background(
                if (selected) tint.copy(alpha = 0.18f) else colors.surface,
                FreezerShapes.medium,
            )
            .border(
                1.dp,
                if (selected) tint else colors.border,
                FreezerShapes.medium,
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = FreezerType.label(type),
            style = MaterialTheme.typography.labelLarge,
            color = if (selected) colors.ink else colors.inkSecondary,
        )
    }
}
