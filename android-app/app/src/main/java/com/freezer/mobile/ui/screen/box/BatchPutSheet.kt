package com.freezer.mobile.ui.screen.box

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SheetValue
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.freezer.mobile.core.PositionCodec
import com.freezer.mobile.data.mapper.VialFields
import com.freezer.mobile.data.repo.WriteRepository
import com.freezer.mobile.ui.component.UnderlineField
import com.freezer.mobile.ui.theme.FreezerMetrics
import com.freezer.mobile.ui.theme.FreezerShapes
import com.freezer.mobile.ui.theme.FreezerType
import com.freezer.mobile.ui.theme.LocalFreezerColors
import kotlinx.serialization.json.JsonObject



/**
 * Batch put: pick positions on an enlarged, tappable map, then define one record.
 *
 * Three logical steps kept in one sheet because the position step happens on the
 * box screen behind it: selection → record → progress/result. Failures are never
 * rolled back; only the failed cells can be retried.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BatchPutSheet(
    boxRows: Int,
    boxCols: Int,
    vials: Map<String, JsonObject>,
    state: BoxViewModel.BatchUiState,
    onSelectionChange: (Set<String>) -> Unit,
    onDismiss: () -> Unit,
    onSubmit: (JsonObject) -> Unit,
    onRetryFailed: () -> Unit,
    onPickCopySource: () -> JsonObject?,
    rowLabels: List<String>?,
    colLabels: List<String>?,
) {
    val colors = LocalFreezerColors.current
    // A DATA-ENTRY sheet must not be draggable away.
    //
    // `confirmValueChange` refusing `Hidden` makes every swipe settle back to Expanded, so a
    // stray vertical drag (which happens constantly while reaching for a field near the sheet
    // edge) cannot throw away half-typed 名称/代次/日期. Closing is explicit: 取消 or 确认放入.
    val sheetState = rememberModalBottomSheetState(
        skipPartiallyExpanded = true,
        confirmValueChange = { target -> target != SheetValue.Hidden },
    )
    var type by remember { mutableStateOf("cell") }
    val values = remember { mutableStateMapOf<String, String>() }
    var showMore by remember { mutableStateOf(false) }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        shape = com.freezer.mobile.ui.theme.FreezerShapes.sheet,
        containerColor = colors.surface,
        // No drag at all: see the sheetState comment above. The pane must not slide down
        // under the finger just to spring back, which is motion that promises a dismissal
        // that will never happen.
        sheetGesturesEnabled = false,
        // ...and the grabber goes with it: a handle that cannot drag is a lie. The sheet is
        // closed with the X or the back gesture.
        dragHandle = null,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(bottom = 24.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "放入样本",
                    style = MaterialTheme.typography.headlineSmall,
                    color = colors.ink,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = "✕",
                    style = MaterialTheme.typography.titleMedium,
                    color = colors.inkTertiary,
                    modifier = Modifier.clickable(onClick = onDismiss).padding(8.dp),
                )
            }
            Text(
                text = "位置 " + state.positions.joinToString(" ") {
                    PositionCodec.display(it, rowLabels, colLabels)
                },
                style = MaterialTheme.typography.bodySmall,
                color = colors.inkSecondary,
                modifier = Modifier.padding(horizontal = 16.dp),
            )

            if (state.result == null) {
                // The position is fixed by the caller now, so this sheet only reports
                // whether that one slot can still take a record.
                val freeSlots = (boxRows * boxCols) - vials.count {
                    !com.freezer.mobile.data.mapper.VialFields.isEmptyCell(it.value)
                }
                if (freeSlots <= 0) {
                    Text(
                        text = "这个容器已经放满，只能先清空孔位或换一个容器",
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.danger,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                    )
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    ActionButton(
                        text = "复制上一次",
                        enabled = true,
                        modifier = Modifier.weight(1f),
                    ) {
                        val source = onPickCopySource()
                        if (source != null) {
                            type = VialFields.type(source)
                            val seeded = SampleFormSpec.initialValues(source, type)
                            values.clear()
                            values.putAll(seeded)
                        }
                    }
                }

                Text(
                    text = "样本类型",
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.inkSecondary,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                )
                Column(
                    modifier = Modifier.padding(horizontal = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        SampleFormSpec.typeOrder.take(3).forEach { candidate ->
                            TypeChipSmall(candidate, candidate == type) {
                                type = candidate
                            }
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        SampleFormSpec.typeOrder.drop(3).forEach { candidate ->
                            TypeChipSmall(candidate, candidate == type) {
                                type = candidate
                            }
                        }
                    }
                }

                Column(modifier = Modifier.padding(horizontal = 16.dp)) {
                    for (field in SampleFormSpec.primaryFields(type)) {
                        UnderlineField(
                            label = field.label,
                            value = values[field.key].orEmpty(),
                            onValueChange = { values[field.key] = it },
                            placeholder = field.placeholder,
                            singleLine = !field.multiline,
                            minLines = if (field.multiline) 2 else 1,
                        )
                    }
                    val secondary = SampleFormSpec.secondaryFields(type)
                    if (secondary.isNotEmpty()) {
                        Text(
                            text = if (showMore) "▾ 更多字段" else "▸ 更多字段",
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
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                ) {
                    PrimaryButton(
                        text = if (state.committing) "写入中…" else "确认放入",
                        enabled = state.positions.isNotEmpty() && !state.committing,
                        modifier = Modifier.weight(1f),
                    ) {
                        onSubmit(VialFields.merge(null, type, values))
                    }
                }
            }

            // Progress / result. The per-cell outcome drives the ✓/✕ marker so the
            // user can follow an 8-cell run without waiting for the summary (§10.2).
            state.progress?.let { progress ->
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "写入中 ${progress.index}/${progress.total}",
                        style = MaterialTheme.typography.bodyMedium,
                        color = colors.ink,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        text = when (progress.ok) {
                            true -> "✓ "
                            false -> "✕ "
                            null -> ""
                        } + PositionCodec.display(progress.position, rowLabels, colLabels),
                        style = MaterialTheme.typography.bodySmall,
                        color = when (progress.ok) {
                            false -> colors.danger
                            else -> colors.inkSecondary
                        },
                    )
                }
            }

            state.result?.let { result ->
                Column(modifier = Modifier.padding(horizontal = 16.dp)) {
                    Text(
                        text = "已写入 ${result.succeeded.size} 格，失败 ${result.failed.size} 格",
                        style = MaterialTheme.typography.titleSmall,
                        color = colors.ink,
                    )
                    if (result.stopReason != null) {
                        Text(
                            text = result.stopReason,
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.warning,
                            modifier = Modifier.padding(vertical = 4.dp),
                        )
                    }
                    Text(
                        text = "成功：" + result.succeeded.joinToString(" ") {
                            PositionCodec.display(it, rowLabels, colLabels)
                        }.ifBlank { "无" },
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.inkSecondary,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                    )
                    for ((pos, reason) in result.failed) {
                        Text(
                            text = "${PositionCodec.display(pos, rowLabels, colLabels)} — $reason",
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.danger,
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(vertical = 12.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        ActionButton("关闭", enabled = true, modifier = Modifier.weight(1f), onClick = onDismiss)
                        ActionButton(
                            text = "重试失败 ${result.failed.size} 格",
                            enabled = result.failed.isNotEmpty() && !state.committing,
                            modifier = Modifier.weight(1f),
                        ) {
                            // Resubmits ONLY the failed cells with the same record;
                            // cells that already landed are never written twice.
                            onRetryFailed()
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TypeChipSmall(type: String, selected: Boolean, onClick: () -> Unit) {
    val colors = LocalFreezerColors.current
    val tint = com.freezer.mobile.ui.theme.FreezerType.color(type)
    Box(
        modifier = Modifier
            .height(FreezerMetrics.touchTarget)
            .background(if (selected) tint.copy(alpha = 0.18f) else colors.surface, FreezerShapes.medium)
            .border(1.dp, if (selected) tint else colors.border, FreezerShapes.medium)
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = com.freezer.mobile.ui.theme.FreezerType.label(type),
            style = MaterialTheme.typography.labelMedium,
            color = if (selected) colors.ink else colors.inkSecondary,
        )
    }
}
