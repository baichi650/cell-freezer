package com.freezer.mobile.ui.component.fridge

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Kitchen
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.freezer.mobile.ui.component.AppIcon
import com.freezer.mobile.ui.component.SegmentItem
import com.freezer.mobile.ui.component.SegmentedRail
import com.freezer.mobile.ui.theme.FreezerMetrics
import com.freezer.mobile.ui.theme.FreezerMotion
import com.freezer.mobile.ui.theme.FreezerShapes
import com.freezer.mobile.ui.theme.LocalFreezerColors
import com.freezer.mobile.ui.theme.LocalFreezerType

internal data class SegmentWindow(val first: Int, val lastExclusive: Int)

/** Keep the active item visible without making 5+ labels unreadably narrow. */
internal fun segmentWindow(index: Int, count: Int, visible: Int = 3): SegmentWindow {
    if (count <= visible) return SegmentWindow(0, count)
    val first = (index - visible / 2).coerceIn(0, count - visible)
    return SegmentWindow(first, first + visible)
}

internal fun segmentShortLabel(name: String, maxChars: Int = 5): String {
    val value = name.trim().ifBlank { "冰箱" }
    return if (value.length <= maxChars) value else value.take(maxChars - 1).trimEnd() + "…"
}

internal fun segmentPuckFraction(index: Int, count: Int, fraction: Float): Float {
    if (count <= 1) return 0f
    val safeIndex = index.coerceIn(0, count - 1)
    return ((safeIndex + fraction.coerceIn(0f, 1f)) / count).coerceIn(0f, 1f - 1f / count)
}

/**
 * Bottom segmented fridge navigation.
 *
 * Thin adapter over [SegmentedRail]: the fridge switcher and the app's bottom bar must
 * look and feel identical, so the puck/animation/touch logic lives in ONE place. This
 * keeps the fridge-specific concerns here (window computation, short labels, temperature
 * in the accessibility string) and delegates the visuals.
 */
@Composable
fun FridgeSegmentedNavigation(
    items: List<FridgeNavItem>,
    selectedId: String?,
    onSelect: (String) -> Unit,
    modifier: Modifier = Modifier,
    selectionFraction: Float? = null,
) {
    if (items.isEmpty()) return
    val colors = LocalFreezerColors.current
    val typography = LocalFreezerType.current
    val selectedIndex = items.indexOfFirst { it.id == selectedId }.coerceAtLeast(0)
    val window = segmentWindow(selectedIndex, items.size)
    val visible = items.subList(window.first, window.lastExclusive)
    val selectedInWindow = (selectedIndex - window.first).coerceIn(0, visible.lastIndex)

    // Map the pager's absolute fraction onto the visible window before handing it over.
    val windowedFraction = selectionFraction?.let { absolute ->
        val relative = absolute - window.first
        selectedInWindow + (relative - selectedInWindow).coerceIn(-1f, 1f)
    } ?: selectedInWindow.toFloat()

    Column(modifier = modifier) {
        SegmentedRail(
            items = visible.map {
                SegmentItem(id = it.id, label = segmentShortLabel(it.name), icon = Icons.Outlined.Kitchen)
            },
            selectedId = items.getOrNull(selectedIndex)?.id,
            onSelect = { id -> onSelect(id) },
            selectionFraction = windowedFraction,
            contentDescription = "冰箱切换，当前 ${items[selectedIndex].name}",
        )
        if (items.size > visible.size) {
            Text(
                text = "左右滑动切换 · ${selectedIndex + 1}/${items.size}",
                style = typography.caption2,
                color = colors.inkTertiary,
                modifier = Modifier.align(Alignment.CenterHorizontally).padding(top = 2.dp),
            )
        }
    }
}
