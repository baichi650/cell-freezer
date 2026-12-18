package com.freezer.mobile.ui.component.fridge

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.freezer.mobile.ui.theme.FreezerMetrics
import com.freezer.mobile.ui.theme.GlassState

/**
 * Coordinates the top selector, horizontal fridge Pager and bottom track.
 *
 * Existing host actions can be supplied as slots. This component deliberately
 * has no drawer, search, settings, create-box or route callbacks: keeping those
 * concerns in the host prevents the new fridge navigation from replacing them.
 */
@Composable
fun FridgeSwitcher(
    items: List<FridgeNavItem>,
    selectedId: String?,
    onSelect: (String) -> Unit,
    modifier: Modifier = Modifier,
    headerTrailing: (@Composable () -> Unit)? = null,
    bottomContent: (@Composable () -> Unit)? = null,
    glassState: GlassState? = null,
    content: @Composable (item: FridgeNavItem) -> Unit,
) {
    var selectionFraction by remember { mutableStateOf<Float?>(null) }
    val effectiveId = selectedId?.takeIf { id -> items.any { it.id == id } } ?: items.firstOrNull()?.id
    Column(modifier = modifier.fillMaxSize()) {
        FridgeSelector(
            items = items,
            selectedId = effectiveId,
            onSelect = onSelect,
            enabled = selectionFraction == null,
            glassState = glassState,
            trailing = headerTrailing,
            modifier = Modifier.padding(horizontal = FreezerMetrics.gutter, vertical = 8.dp),
        )
        Box(modifier = Modifier.fillMaxWidth().weight(1f)) {
            FridgePager(
                items = items,
                selectedId = effectiveId,
                onSelect = onSelect,
                onSelectionFractionChange = { selectionFraction = it },
                modifier = Modifier.fillMaxSize(),
                content = content,
            )
        }
        if (items.isNotEmpty()) {
            FridgeSegmentedNavigation(
                items = items,
                selectedId = effectiveId,
                onSelect = onSelect,
                selectionFraction = selectionFraction,
                modifier = Modifier.padding(
                    start = FreezerMetrics.gutter,
                    end = FreezerMetrics.gutter,
                    bottom = 12.dp,
                ),
            )
        }
        bottomContent?.invoke()
    }
}
