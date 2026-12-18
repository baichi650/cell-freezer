package com.freezer.mobile.ui.component.fridge

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull

/** Immutable snapshot of the three coordinated fridge navigation controls. */
data class FridgeNavState(
    val items: List<FridgeNavItem>,
    val selectedId: String?,
    /** Pager's current page plus settled-page offset; null when not swiping. */
    val selectionFraction: Float? = null,
)

/**
 * Swipeable fridge content. Selection is committed only after the page settles,
 * so a cancelled swipe cannot change the host's folder/workspace selection.
 * Programmatic top/bottom selection scrolls the same Pager, never two competing
 * navigation stacks. `beyondViewportPageCount = 0` avoids drawing every fridge.
 */
@Composable
fun FridgePager(
    items: List<FridgeNavItem>,
    selectedId: String?,
    onSelect: (String) -> Unit,
    modifier: Modifier = Modifier,
    onSelectionFractionChange: (Float?) -> Unit = {},
    /**
     * When false the pages cannot be dragged, but the selector and the bottom slider can
     * still change the selection programmatically. The host sets this to false while a
     * drawer / dialog / search overlay owns the gesture space, so a background swipe can
     * never switch fridges behind an open sheet.
     */
    userScrollEnabled: Boolean = true,
    content: @Composable (item: FridgeNavItem) -> Unit,
) {
    if (items.isEmpty()) return
    val selectedIndex = items.indexOfFirst { it.id == selectedId }.coerceAtLeast(0)
    val pagerState = rememberPagerState(initialPage = selectedIndex) { items.size }
    val latestOnSelect by rememberUpdatedState(onSelect)
    val latestOnFraction by rememberUpdatedState(onSelectionFractionChange)
    // Tracked separately so the settle-effect never needs `selectedId` as a restart key.
    val latestSelectedId by rememberUpdatedState(selectedId)

    // If an item was inserted/deleted, use its ID rather than retaining an index
    // that now points to another physical fridge.
    LaunchedEffect(items.map { it.id }, selectedId) {
        val target = items.indexOfFirst { it.id == selectedId }.coerceAtLeast(0)
        if (target != pagerState.currentPage) pagerState.scrollToPage(target)
    }
    LaunchedEffect(pagerState, items.map { it.id }) {
        // `settledPage` alone is not enough: it also reports a value mid-gesture when the
        // drag passes the halfway point, so a flick that BOUNCES BACK would commit a fridge
        // the user never landed on. Wait for the drag to finish before reporting.
        snapshotFlow {
            if (pagerState.isScrollInProgress) null else pagerState.settledPage
        }
            .filterNotNull()
            .distinctUntilChanged()
            .collect { page ->
                items.getOrNull(page)?.let { item ->
                    // Read the CURRENT selection rather than closing over it, so this effect
                    // does not have to restart on every select (restarting dropped the
                    // in-flight snapshot emission and left header/body out of sync).
                    if (item.id != latestSelectedId) latestOnSelect(item.id)
                }
            }
    }
    LaunchedEffect(pagerState) {
        snapshotFlow {
            if (pagerState.isScrollInProgress || pagerState.currentPageOffsetFraction != 0f) {
                pagerState.currentPage + pagerState.currentPageOffsetFraction
            } else null
        }.distinctUntilChanged().collect(latestOnFraction)
    }

    HorizontalPager(
        state = pagerState,
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(0.dp),
        // Render the neighbour pages as well: with 0 the target fridge was blank while the
        // finger dragged, so the user saw empty space instead of the fridge they were
        // sliding towards.
        beyondViewportPageCount = 1,
        userScrollEnabled = userScrollEnabled,
        key = { index -> items[index].id },
    ) { index ->
        Box(modifier = Modifier.fillMaxSize()) {
            content(items[index])
        }
    }
}

/**
 * Standalone preview/workspace scaffold. The host may instead place the three
 * public components separately to preserve its existing header and overlays.
 */
@Composable
fun FridgeWorkspace(
    fridges: List<FridgeUi>,
    selectedId: String?,
    onSelect: (String) -> Unit,
    modifier: Modifier = Modifier,
    onBoxClick: (String) -> Unit = {},
    onEmptySlotClick: ((FridgeSlotTarget) -> Unit)? = null,
    onSectionClick: ((String) -> Unit)? = null,
    selectedBoxId: String? = null,
    glassState: com.freezer.mobile.ui.theme.GlassState? = null,
    headerTrailing: (@Composable () -> Unit)? = null,
    bottomContent: (@Composable () -> Unit)? = null,
) {
    val items = fridges.map(FridgeUi::toNavItem)
    val effectiveId = selectedId?.takeIf { id -> items.any { it.id == id } } ?: items.firstOrNull()?.id
    FridgeSwitcher(
        items = items,
        selectedId = effectiveId,
        onSelect = onSelect,
        modifier = modifier,
        headerTrailing = headerTrailing,
        bottomContent = bottomContent,
        glassState = glassState,
    ) { item ->
        val fridge = fridges.first { it.id == item.id }
        FridgeView(
            fridge = fridge,
            modifier = Modifier.fillMaxSize(),
            selectedBoxId = selectedBoxId,
            onBoxClick = onBoxClick,
            onEmptySlotClick = onEmptySlotClick,
            onSectionClick = onSectionClick,
        )
    }
}
