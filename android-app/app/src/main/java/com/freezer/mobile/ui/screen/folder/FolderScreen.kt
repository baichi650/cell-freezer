package com.freezer.mobile.ui.screen.folder

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.freezer.mobile.ui.component.BoxRow
import com.freezer.mobile.ui.component.EmptyState
import com.freezer.mobile.ui.component.PlaceholderRow
import com.freezer.mobile.ui.containerFactory
import com.freezer.mobile.ui.theme.FreezerMetrics
import com.freezer.mobile.ui.theme.FreezerShapes
import com.freezer.mobile.ui.theme.GroupedCard
import com.freezer.mobile.ui.theme.InsetDivider
import com.freezer.mobile.ui.theme.LocalFreezerColors
import com.freezer.mobile.ui.theme.LocalFreezerType
import com.freezer.mobile.ui.theme.SectionHeader
import com.freezer.mobile.ui.theme.StatusBanner
import com.freezer.mobile.ui.theme.liquidGlass
import com.freezer.mobile.ui.theme.LiquidGlassMaterials
import com.freezer.mobile.ui.theme.rememberGlassState
import com.freezer.mobile.ui.theme.glassSource
import com.freezer.mobile.ui.theme.LocalContentPadding
import com.freezer.mobile.ui.theme.LocalGlassSettings
import com.freezer.mobile.ui.theme.LocalGlassSource
import com.freezer.mobile.ui.component.AppIcon
import com.freezer.mobile.ui.component.AppIcons


/**
 * One drill-down level: sub-folders, then this level's boxes.
 *
 * Every section is a single grouped card with hairline separators, and the header
 * carries a breadcrumb so the user always knows how deep they are without a
 * separate back-stack affordance.
 */
@Composable
fun FolderScreen(
    folderId: String,
    onBack: () -> Unit,
    onOpenFolder: (String) -> Unit,
    onOpenBox: (String) -> Unit,
    viewModel: FolderViewModel = viewModel(
        key = folderId,
        factory = containerFactory { FolderViewModel(it, folderId) },
    ),
) {
    val colors = LocalFreezerColors.current
    val type = LocalFreezerType.current
    val state by viewModel.state.collectAsStateWithLifecycle()
    val hazeState = LocalGlassSource.current

    LaunchedEffect(Unit) { viewModel.refreshIfStale() }

    Box(modifier = Modifier.fillMaxSize().background(colors.canvas)) {
    Column(modifier = Modifier.fillMaxSize()) {
        // Compact bar: back chevron, breadcrumb, refresh.
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp)
                .then(
                    if (hazeState == null) Modifier.background(colors.glassFallback) else Modifier.liquidGlass(
                        state = hazeState,
                        shape = FreezerShapes.large,
                        material = LiquidGlassMaterials.bar(colors.surface, colors.isDark),
                        reduced = LocalGlassSettings.current.reduced,
                        fallbackColor = colors.glassFallback,
                        fallbackBorder = colors.border,
                    ),
                )
                .padding(start = 4.dp, end = 4.dp),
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
            Breadcrumb(
                trail = state.breadcrumb.map { it.name.ifBlank { it.id } },
                modifier = Modifier.weight(1f),
            )
            Box(
                modifier = Modifier
                    .size(FreezerMetrics.touchTarget)
                    .clickable { viewModel.load() },
                contentAlignment = Alignment.Center,
            ) {
                AppIcon(AppIcons.Refresh, contentDescription = "刷新当前位置", tint = colors.accent)
            }
        }

        if (state.offline) {
            StatusBanner(text = "离线 · 显示最近同步的缓存", color = colors.warning)
        }

        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(
                bottom = 24.dp + LocalContentPadding.current,
            ),
        ) {
            if (state.subFolders.isNotEmpty()) {
                item { SectionHeader(text = "子文件夹") }
                item {
                    GroupedCard(modifier = Modifier.padding(horizontal = FreezerMetrics.gutter)) {
                        Column {
                            state.subFolders.forEachIndexed { index, folder ->
                                if (index > 0) InsetDivider()
                                if (folder.noAccess) {
                                    PlaceholderRow(
                                        label = folder.name.ifBlank { "私人文件夹" },
                                        onClick = { },
                                    )
                                } else {
                                    SubFolderRow(
                                        name = folder.name.ifBlank { folder.id },
                                        subtitle = "${folder.totalBoxes} 盒",
                                        onClick = { onOpenFolder(folder.id) },
                                    )
                                }
                            }
                        }
                    }
                }
            }

            item { SectionHeader(text = "本层容器") }

            if (state.boxes.isEmpty() && state.subFolders.isEmpty()) {
                item {
                    EmptyState(
                        title = "这个位置还没有容器",
                        hint = "容器请在网页端创建，手机端只做查看与放入",
                    )
                }
            } else if (state.boxes.isEmpty()) {
                item {
                    EmptyState(
                        title = "本层没有容器",
                        hint = "进入上面的子文件夹继续查找",
                    )
                }
            } else {
                item {
                    GroupedCard(modifier = Modifier.padding(horizontal = FreezerMetrics.gutter)) {
                        Column {
                            state.boxes.forEachIndexed { index, box ->
                                if (index > 0) InsetDivider()
                                if (box.rows <= 0 || box.cols <= 0) {
                                    // A box the server blanked out: render locked.
                                    PlaceholderRow(
                                        label = box.name.ifBlank { "私人容器" },
                                        onClick = { },
                                    )
                                } else {
                                    BoxRow(
                                        name = box.name,
                                        used = box.sampleCount,
                                        capacity = box.capacity,
                                        subtitle = "${box.rows}×${box.cols} · 空位 ${(box.capacity - box.sampleCount).coerceAtLeast(0)}",
                                        onClick = { onOpenBox(box.id) },
                                    )
                                }
                            }
                        }
                    }
                }
            }

            item { Box(modifier = Modifier.padding(24.dp)) }
        }
    }
    }
}

/** A sub-folder row inside a grouped card. */
@Composable
private fun SubFolderRow(
    name: String,
    subtitle: String,
    onClick: () -> Unit,
) {
    val colors = LocalFreezerColors.current
    val type = LocalFreezerType.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = FreezerMetrics.listRow)
            .clickable(onClick = onClick)
            .padding(horizontal = FreezerMetrics.rowInset, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(
            modifier = Modifier
                .size(40.dp)
                .background(colors.accent.copy(alpha = 0.10f), FreezerShapes.medium),
            contentAlignment = Alignment.Center,
        ) {
            AppIcon(AppIcons.Folder, contentDescription = null, tint = colors.accent)
        }
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = name,
                style = type.body,
                color = colors.ink,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(text = subtitle, style = type.caption, color = colors.inkSecondary)
        }
        com.freezer.mobile.ui.theme.Chevron(color = colors.inkTertiary, size = 18.dp)
    }
}

/**
 * Breadcrumb trail. Deep paths collapse to first / … / last so the current level
 * stays readable in a single line.
 */
@Composable
fun Breadcrumb(
    trail: List<String>,
    modifier: Modifier = Modifier,
) {
    val colors = LocalFreezerColors.current
    val type = LocalFreezerType.current
    val text = when {
        trail.isEmpty() -> "位置"
        trail.size <= 3 -> trail.joinToString(" / ")
        else -> "${trail.first()} / … / ${trail.last()}"
    }
    Row(modifier = modifier, verticalAlignment = Alignment.CenterVertically) {
        Text(
            text = text,
            style = type.headline.copy(fontWeight = FontWeight.W600),
            color = colors.ink,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
