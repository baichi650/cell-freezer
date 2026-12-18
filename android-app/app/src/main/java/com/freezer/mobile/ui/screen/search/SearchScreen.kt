package com.freezer.mobile.ui.screen.search

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.freezer.mobile.core.PositionCodec
import com.freezer.mobile.ui.component.EmptyState
import com.freezer.mobile.ui.component.SampleTypeChip
import com.freezer.mobile.ui.containerFactory
import com.freezer.mobile.ui.theme.FreezerMetrics
import com.freezer.mobile.ui.theme.FreezerShapes
import com.freezer.mobile.ui.theme.LocalContentPadding
import com.freezer.mobile.ui.theme.LocalFreezerColors
import com.freezer.mobile.ui.theme.LocalFreezerType
import com.freezer.mobile.ui.theme.StatusBanner
import androidx.compose.ui.focus.FocusRequester
import com.freezer.mobile.ui.component.AppIcon
import com.freezer.mobile.ui.component.AppIcons







/**
 * Search screen: 250ms debounce, then jump to the box with the cell highlighted.
 *
 * Tapping a hit opens the container and locates the cell rather than the sample
 * sheet, so the user sees the neighbourhood (§10.4).
 */
@Composable
fun SearchScreen(
    onOpenBox: (boxId: String, pos: String) -> Unit,
    embedded: Boolean = false,
    viewModel: SearchViewModel = viewModel(factory = containerFactory { SearchViewModel(it) }),
) {
    val colors = LocalFreezerColors.current
    val type = LocalFreezerType.current
    val state by viewModel.state.collectAsStateWithLifecycle()
    val focusRequester = remember { FocusRequester() }

    LaunchedEffect(Unit) { focusRequester.requestFocus() }

    // Frosted glass, without a live backdrop.
    //
    // This route is a sibling of the recorded Home layer, so it cannot sample the workspace
    // behind it - a `drawBackdrop` pane here would have nothing to refract. What it CAN do is
    // the same material read, statically: a soft tinted base with a translucent pane on top,
    // hairline edges, and translucent cards so the layers are visible through each other.
    val glass = colors.surface.copy(alpha = if (colors.isDark) 0.55f else 0.72f)
    val glassEdge = colors.border.copy(alpha = 0.55f)

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.canvas)
            // The frosted sheet: a vertical wash so the top of the screen reads as a pane lit
            // from above instead of a flat fill.
            .background(
                Brush.verticalGradient(
                    listOf(
                        colors.surface.copy(alpha = if (colors.isDark) 0.42f else 0.62f),
                        colors.canvas,
                    ),
                ),
            ),
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            // Large title, then a filled capsule search field - the iOS pairing.
            Text(
                text = "搜索",
                style = type.largeTitle,
                color = colors.ink,
                modifier = Modifier.padding(
                    start = FreezerMetrics.gutter,
                    end = FreezerMetrics.gutter,
                    top = if (embedded) 16.dp else 8.dp,
                    bottom = 8.dp,
                ),
            )
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = FreezerMetrics.gutter)
                    .height(FreezerMetrics.touchTarget)
                    // Translucent capsule + hairline: the frosted field, not a grey block.
                    .background(glass, FreezerShapes.pill)
                    .border(0.5.dp, glassEdge, FreezerShapes.pill)
                    .padding(horizontal = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
            AppIcon(AppIcons.Search, contentDescription = null, tint = colors.accent)
            BasicTextField(
                value = state.query,
                onValueChange = viewModel::onQueryChanged,
                singleLine = true,
                textStyle = type.body.copy(color = colors.ink),
                cursorBrush = androidx.compose.ui.graphics.SolidColor(colors.accent),
                modifier = Modifier
                    .weight(1f)
                    .focusRequester(focusRequester),
                decorationBox = { inner ->
                    if (state.query.isEmpty()) {
                        Text(
                            text = "样本名、编号、备注、位置…",
                            style = type.body,
                            color = colors.inkTertiary,
                        )
                    }
                    inner()
                },
            )
            if (state.query.isNotEmpty()) {
                Box(
                    modifier = Modifier
                        .size(FreezerMetrics.touchTarget)
                        .clickable { viewModel.onQueryChanged("") },
                    contentAlignment = Alignment.Center,
                ) {
                    AppIcon(AppIcons.Close, contentDescription = "清空搜索", size = 20.dp)
                }
            }
        }

        if (state.offline) {
            StatusBanner(text = "离线 · 只搜索本地已同步的容器", color = colors.warning)
        }

        when {
            state.query.trim().isEmpty() -> {
                EmptyState(
                    title = "输入关键词开始搜索",
                    hint = "有网时搜索全库，无网时搜索已同步的容器",
                    modifier = Modifier.fillMaxSize(),
                )
            }

            state.searching -> {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    repeat(4) { com.freezer.mobile.ui.component.SkeletonBlock(height = 72.dp) }
                }
            }

            state.searched && state.results.isEmpty() -> {
                EmptyState(
                    title = "没有找到「${state.query}」",
                    hint = "试试只输入名称的一部分，或换一个关键词",
                    modifier = Modifier.fillMaxSize(),
                )
            }

            else -> {
                Text(
                    text = "找到 ${state.results.size} 条",
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.inkSecondary,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                )
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = androidx.compose.foundation.layout.PaddingValues(
                        start = FreezerMetrics.gutter,
                        end = FreezerMetrics.gutter,
                        top = 4.dp,
                        // Extra room at the bottom so the last translucent card is not glued
                        // to the keyboard / gesture bar.
                        bottom = if (embedded) 96.dp else 24.dp,
                    ),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    items(state.results, key = { "${it.boxId}::${it.pos}" }) { item ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(FreezerShapes.medium)
                                // Each result is its own pane, so the frosted layers stack and
                                // the list reads as glass over glass.
                                .background(glass, FreezerShapes.medium)
                                .border(0.5.dp, glassEdge, FreezerShapes.medium)
                                .heightIn(min = 64.dp)
                                .clickable { onOpenBox(item.boxId, item.pos) }
                                .padding(horizontal = 14.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = item.name,
                                    style = MaterialTheme.typography.titleSmall,
                                    color = colors.ink,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    SampleTypeChip(type = item.type)
                                    Text(
                                        text = "${item.folderName} / ${item.boxName}",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = colors.inkSecondary,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                Text(
                                    text = PositionCodec.display(item.pos, null, null),
                                    style = type.headline,
                                    color = colors.accent,
                                )
                                AppIcon(AppIcons.Box, contentDescription = null, size = 18.dp)
                            }
                        }
                    }
                }
            }
        }
    }
}
}
