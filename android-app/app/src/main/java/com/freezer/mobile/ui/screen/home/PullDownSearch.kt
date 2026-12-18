package com.freezer.mobile.ui.screen.home

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.freezer.mobile.core.PositionCodec
import com.freezer.mobile.ui.component.AppIcon
import com.freezer.mobile.ui.component.AppIcons
import com.freezer.mobile.ui.component.EmptyState
import com.freezer.mobile.ui.component.SampleTypeChip
import com.freezer.mobile.ui.component.SkeletonBlock
import com.freezer.mobile.ui.screen.search.SearchViewModel
import com.freezer.mobile.ui.theme.FreezerMetrics
import com.freezer.mobile.ui.theme.FreezerShapes
import com.freezer.mobile.ui.theme.LocalFreezerColors
import com.freezer.mobile.ui.theme.LocalFreezerType
import com.freezer.mobile.ui.theme.StatusBanner

/**
 * Pull-down search overlay for the workspace.
 *
 * The behaviour is deliberately two-stage:
 *
 *  1. The user pulls the list down (or taps the field) and only a floating search FIELD
 *     appears at the top. The workspace stays fully visible behind it - there is no scrim
 *     yet, because nothing is being covered.
 *  2. Once the query actually produces something to show (results, a "no hits" message,
 *     or a skeleton while searching), a results panel slides in and THAT is what dims the
 *     workspace behind it.
 *
 * That asymmetry is the whole point: an empty search field must not black out the fridge
 * the user is looking at.
 *
 * Backdrop note: this overlay is drawn OUTSIDE the workspace's recorded glass layer and
 * contains no glass panes of its own, so it cannot sample a layer that contains itself.
 */
@Composable
fun PullDownSearch(
    expanded: Boolean,
    onCollapse: () -> Unit,
    onOpenBox: (boxId: String, pos: String) -> Unit,
    modifier: Modifier = Modifier,
    viewModel: SearchViewModel,
) {
    val colors = LocalFreezerColors.current
    val type = LocalFreezerType.current
    val state by viewModel.state.collectAsStateWithLifecycle()
    val focusRequester = remember { FocusRequester() }

    // Accumulated upward drag; reset on each gesture so a slow drift never closes it.
    var upward by remember { mutableFloatStateOf(0f) }

    // Anything the user can actually look at: results, the searching skeleton, or the
    // "no hits" message. An empty/too-short query shows none of it.
    val hasPanel = state.searching ||
        (state.searched && state.query.trim().isNotEmpty())

    LaunchedEffect(expanded) {
        if (expanded) {
            // Focus the field as soon as the overlay opens.
            runCatching { focusRequester.requestFocus() }
        }
    }

    // NOTE: BACK is handled by the HOST (HomeScreen), not here. A BackHandler inside this
    // overlay's AnimatedVisibility subtree did not reliably win over the focused text field:
    // the first BACK still went to the IME, so the sheet stayed open. The host owns the
    // state and can close it unconditionally.

    AnimatedVisibility(
        visible = expanded,
        enter = fadeIn() + slideInVertically { -it },
        exit = fadeOut() + slideOutVertically { -it },
        modifier = modifier.fillMaxSize(),
    ) {
        Box(modifier = Modifier.fillMaxSize()) {
            // ---- swipe UP anywhere to dismiss ---------------------------------
            // Symmetric with the pull-down that opened it. Implemented as a raw vertical
            // drag threshold rather than a nested-scroll connection because this overlay
            // hosts its own LazyColumn: a nested-scroll hook here would have to arbitrate
            // between "scroll the results" and "close the overlay", and users expect a
            // firm upward flick to close regardless of list position.
            val upThreshold = with(LocalDensity.current) { 48.dp.toPx() }
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .pointerInput(expanded, upThreshold) {
                        if (!expanded) return@pointerInput
                        detectVerticalDragGestures(
                            onDragEnd = {},
                            onVerticalDrag = { change, dragAmount ->
                                change.consume()
                                upward += dragAmount
                                if (upward <= -upThreshold) {
                                    upward = 0f
                                    onCollapse()
                                }
                            },
                        )
                    },
            )

            // ---- opaque backdrop ---------------------------------------------
            // The sheet must NOT let the workspace show through: without this the header
            // text (fridge name, temperature, counts) collided with the placeholder and the
            // "输入关键词开始搜索" hint. It doubles as the tap-to-dismiss surface.
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(if (hasPanel) Color.Black.copy(alpha = 0.28f) else colors.canvas)
                    .clickable(
                        interactionSource = remember { androidx.compose.foundation.interaction.MutableInteractionSource() },
                        indication = null,
                    ) { onCollapse() },
            )

            Column(
                modifier = Modifier
                    .windowInsetsPadding(WindowInsets.statusBars)
                    .fillMaxWidth(),
            ) {
                // ---- the search field itself, always the top layer ----
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = FreezerMetrics.gutter, vertical = 10.dp)
                        .height(FreezerMetrics.touchTarget)
                        .background(colors.surface, FreezerShapes.pill)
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
                        cursorBrush = SolidColor(colors.accent),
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
                    // Explicit close: the scrim only exists once results are showing.
                    Text(
                        text = "取消",
                        style = type.footnote,
                        color = colors.accent,
                        modifier = Modifier
                            .clickable { onCollapse() }
                            .padding(horizontal = 4.dp, vertical = 8.dp),
                    )
                }

                // ---- stage 2: the panel that dims the workspace ----
                if (hasPanel) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            // Bounded so the workspace edge stays visible underneath.
                            .heightIn(max = 520.dp)
                            .background(
                                colors.surface,
                                FreezerShapes.large,
                            )
                            .padding(vertical = 8.dp),
                    ) {
                        if (state.offline) {
                            StatusBanner(
                                text = "离线 · 只搜索本地已同步的容器",
                                color = colors.warning,
                            )
                        }

                        when {
                            state.searching -> {
                                Column(
                                    modifier = Modifier.padding(16.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    repeat(3) { SkeletonBlock(height = 64.dp) }
                                }
                            }

                            state.searched && state.results.isEmpty() -> {
                                EmptyState(
                                    title = "没有找到「${state.query}」",
                                    hint = "试试只输入名称的一部分，或换一个关键词",
                                )
                            }

                            else -> {
                                Text(
                                    text = "找到 ${state.results.size} 条",
                                    style = type.caption,
                                    color = colors.inkSecondary,
                                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                                )
                                LazyColumn(
                                    modifier = Modifier.fillMaxWidth(),
                                    contentPadding = PaddingValues(bottom = 8.dp),
                                ) {
                                    items(state.results, key = { "${it.boxId}::${it.pos}" }) { item ->
                                        SearchHitRow(item = item) {
                                            onCollapse()
                                            onOpenBox(item.boxId, item.pos)
                                        }
                                    }
                                }
                            }
                        }
                    }
                } else {
                    // Stage 1: nothing under the field but the live workspace.
                    // A hint makes the two stages legible.
                    Text(
                        text = "输入关键词开始搜索",
                        style = type.caption,
                        color = colors.inkTertiary,
                        modifier = Modifier.padding(start = FreezerMetrics.gutter + 4.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun SearchHitRow(item: com.freezer.mobile.ui.screen.search.SearchResultItem, onClick: () -> Unit) {
    val colors = LocalFreezerColors.current
    val type = LocalFreezerType.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 64.dp)
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 10.dp),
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
