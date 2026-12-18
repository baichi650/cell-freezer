package com.freezer.mobile.ui.screen.box

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.IntOffset
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.freezer.mobile.core.PositionCodec
import com.freezer.mobile.core.TimeText
import com.freezer.mobile.data.mapper.VialFields
import com.freezer.mobile.ui.component.box.ZoomDial
import com.freezer.mobile.ui.component.box.ZoomableBoxMap
import com.freezer.mobile.ui.component.DetailRow
import com.freezer.mobile.ui.component.EmptyState
import com.freezer.mobile.ui.component.LockGlyph
import com.freezer.mobile.ui.component.SampleTypeChip
import com.freezer.mobile.ui.component.SkeletonBlock
import com.freezer.mobile.ui.containerFactory
import com.freezer.mobile.ui.theme.FilledButton
import com.freezer.mobile.ui.theme.FreezerMetrics
import com.freezer.mobile.ui.theme.FreezerMotion
import com.freezer.mobile.ui.theme.FreezerShapes
import com.freezer.mobile.ui.theme.GroupedCard
import com.freezer.mobile.ui.theme.InsetDivider
import com.freezer.mobile.ui.theme.LocalContentPadding
import com.freezer.mobile.ui.theme.LocalFreezerColors
import com.freezer.mobile.ui.theme.LocalFreezerType
import com.freezer.mobile.ui.theme.SectionHeader
import com.freezer.mobile.ui.theme.StatusBanner
import com.freezer.mobile.ui.theme.TintedTextButton
import com.freezer.mobile.ui.theme.liquidGlass
import com.freezer.mobile.ui.theme.LiquidGlassMaterials

import com.freezer.mobile.ui.theme.rememberGlassState
import com.freezer.mobile.ui.theme.GlassSourceBox
import com.freezer.mobile.ui.theme.LocalGlassSettings
import com.freezer.mobile.ui.theme.WebColorSemantics
import com.freezer.mobile.ui.component.AppIcon
import com.freezer.mobile.ui.component.AppIcons
import com.freezer.mobile.ui.component.OccupancyBar
import kotlin.math.roundToInt
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
















/**
 * Height reserved for the page-level zoom control at the bottom.
 *
 * The 孔位列表 / 空位 / 刷新 action row that used to live here is GONE (the list still opens
 * from the right-edge swipe, and the header carries the used/capacity figure), so this
 * constant now tracks the zoom dial alone: ticks 34dp + percentage pill ~30dp + hint ~16dp
 * + the pane's own vertical padding and bottom inset.
 */
private val BOTTOM_BAR_HEIGHT = 118.dp

/**
 * Clearance for the floating glass header, applied INSIDE the recorded layer.
 *
 * The header stacks three text lines now (name / breadcrumb / geometry), so this has to be
 * kept in step with the Row above it: 12dp outer inset + 10dp inner vertical padding +
 * title3 (20sp ~ 24dp) + caption2 (13sp ~ 13dp) + caption (16sp ~ 16dp) + a little slack.
 * Underestimating it does not just look tight - the glass pane hides the first row of the
 * map, which is what this constant exists to prevent.
 */
private val HEADER_CLEARANCE = 92.dp

/**
 * Container detail: read-only map on top, 64dp list below, bottom action bar.
 *
 * The map is read-only by design (tap filters the list); selection for a batch
 * put happens in the dedicated enlarged map.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BoxDetailScreen(
    boxId: String,
    highlightPos: String?,
    onBack: () -> Unit,
    viewModel: BoxViewModel = viewModel(
        key = boxId,
        factory = containerFactory { BoxViewModel(it, boxId, highlightPos) },
    ),
) {
    val colors = LocalFreezerColors.current
    val type = LocalFreezerType.current
    val state by viewModel.state.collectAsStateWithLifecycle()
    val batch by viewModel.batch.collectAsStateWithLifecycle()
    val hazeState = rememberGlassState()

    // `selectedPos` lives in the view model, not here: the map highlight, the panel
    // row highlight and the detail sheet all read it, so they can never disagree.
    val detailPos = state.selectedPos
    var editingPos by remember { mutableStateOf<String?>(null) }
    var showBatchMap by remember { mutableStateOf(false) }
    var confirmClearPos by remember { mutableStateOf<String?>(null) }
    var copySource by remember { mutableStateOf<JsonObject?>(null) }

    // Right-hand panel state. Material3's drawer is left-only, so this is a plain
    // boolean plus an animated offset (see the layout below).
    var panelOpen by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    // ONE SOURCE OF TRUTH: `zoom`.
    //
    // Zoom: `0f` means AUTO = "this box's maximum", and the MAP resolves it against the range
    // it measures in its own composition.
    //
    // There used to be THREE zoom values here (`zoom` = the user's request, `maxZoom` = what the
    // map measured, `effectiveZoom` = what the map reported back), and the dial was fed from
    // `effectiveZoom` while writing into `zoom`. That is a feedback loop: the dial's finger
    // delta was applied to a value that lagged a frame behind (the map reports inside a
    // LaunchedEffect), so a fast drag computed several deltas against the same stale base and
    // the percentage visibly shook while the finger was still down. The screen now owns the
    // factor, the map only CONSUMES it, and the single round trip that remains (auto -> max) is
    // latched exactly once.
    var zoom by rememberSaveable(boxId) { mutableFloatStateOf(0f) }
    var maxZoom by remember(boxId) { mutableFloatStateOf(0f) }
    // Latches AUTO to the measured maximum. Keyed on maxZoom only: once zoom is a real number
    // this does nothing, so the map can never pull the value back.
    LaunchedEffect(maxZoom) {
        if (zoom <= 0f && maxZoom > 0f) zoom = maxZoom
    }
    // Bounds of the grid inside its card, in window coordinates.
    //    // Used to decide whether a gesture belongs to the grid (scroll) or to the screen
    // (open the side panel). `boundsInWindow()` accounts for every parent offset, so
    // the comparison against a pointer position is valid.
    var gridBounds by remember { mutableStateOf(Rect.Zero) }
    // Window-space origin of the gesture layer, so local pointer positions can be
    // translated into the same space as `gridBounds`.
    var gestureOrigin by remember { mutableStateOf(Offset.Zero) }

    // System back closes the topmost overlay this screen owns before it leaves the
    // screen. Edit is above the position panel in z-order and in the user's mental
    // stack, so it wins; a plain `panelOpen` next; otherwise the event falls through
    // to navigation. The sheet and dialogs are deliberately NOT re-intercepted here -
    // ModalBottomSheet and AlertDialog already handle their own back press, and a
    // second handler would close two layers at once.
    BackHandler(enabled = editingPos != null || panelOpen) {
        if (editingPos != null) {
            editingPos = null
        } else {
            panelOpen = false
        }
    }

    // A swipe must travel a real distance, not a few jittery pixels, before it opens
    // or closes a panel. Kept in dp so it matches the same physical distance on every
    // density, and part of the `pointerInput` key so a density change re-arms it.
    val panelDragThreshold = with(LocalDensity.current) { 40.dp.toPx() }

    val openPos: (String) -> Unit = { pos ->
        viewModel.selectPos(pos)
        // Close the panel so the sheet is not competing with it for the screen.
        panelOpen = false
    }

    // Apply the search highlight once the box has loaded.
    LaunchedEffect(state.highlightPos, state.rows) {
        state.highlightPos?.let { pos ->
            if (state.rows > 0) {
                viewModel.selectPos(pos)
                viewModel.clearHighlight()
            }
        }
    }

    // Right-hand drawer, drawn by hand.
    //
    // Material3's ModalNavigationDrawer is left-anchored only - there is no "end"
    // variant - so anchoring a panel to the right edge is done here with an animated
    // offset plus a right-edge swipe strip. That also keeps the gesture away from the
    // grid, which consumes taps on the left/middle of the screen.
    Box(modifier = Modifier.fillMaxSize().background(colors.canvas)) {
        // ===================== glass chrome (SIBLINGS) =====================
        // The header is glass and therefore a sibling of the recorded layer below, not
        // a child of it. A pane inside its own layer makes Backdrop describe a layer
        // that contains itself; the frame graph recurses and RenderThread dies with
        // "stack pointer is not in a rw map" (SIGSEGV).
        // Compact header: back chevron, box name + geometry line, refresh.
        //
        // Modifier ORDER matters for Backdrop: `liquidGlass` must come BEFORE the outer
        // padding. Backdrop converts the pane's own layer bounds into the backdrop's
        // coordinate space; with padding applied first, that rect is the inset content
        // box instead of the pane, the sample offset lands outside the recorded layer,
        // and the glass ends up showing nothing but tint (a flat grey pane).
        // Header, restructured to the reference layout:
        //
        // ```
        // [←]  NO1 lzp cells                 78/81
        //      -80 204 › 左上1 · 10×10         已用孔位
        //      ▂▂▂▂▂▂▂▂▂▂▂▂▂▂▂▂▂▂▂▂▂▂▂▂▂▂  (hairline occupancy)
        // ```
        //
        // Two changes of substance:
        //  * the breadcrumb is now the COMPLETE path (`液氮 › 第一提 › T3-L8`), not the last
        //    three segments - the user asked for the full chain, and this screen is deep
        //    enough that "where am I" beats "which drawer";
        //  * the refresh glyph is GONE from the header. It duplicated the 刷新 button in the
        //    bottom bar, and the space is better spent on the used/capacity figure, which is
        //    the one number this screen is opened for.
        //
        // Modifier ORDER still matters for Backdrop: `liquidGlass` before the outer padding.
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .liquidGlass(
                    state = hazeState,
                    shape = FreezerShapes.large,
                    material = LiquidGlassMaterials.bar(colors.surface, colors.isDark),
                    reduced = LocalGlassSettings.current.reduced,
                    fallbackColor = colors.glassFallback,
                    fallbackBorder = colors.border,
                )
                .padding(horizontal = 12.dp, vertical = 10.dp),
        ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 4.dp, end = 4.dp),
            // TOP, not CenterVertically.
            //
            // The text block is two lines (~40dp) but each icon target is 48dp, so with
            // Centre the icons landed on the middle of the block - visually level with the
            // BREADCRUMB row, which made the back arrow look like it belonged to the
            // breadcrumb while the title floated above it. Top alignment pins the icon to
            // the title line, which is the line it acts on.
            verticalAlignment = Alignment.Top,
        ) {
            Box(
                modifier = Modifier
                    .size(FreezerMetrics.touchTarget)
                    .clickable(onClick = onBack),
                // The 48dp box is the touch target; the 22dp glyph is pinned to the TOP of it
                // (with a 1dp nudge) so its centre sits on the title3 line's centre
                // (24sp line -> 12dp half-height, 22dp glyph -> 11dp half-height). Centring
                // the glyph inside 48dp instead would drop it 12dp, back onto the breadcrumb.
                contentAlignment = Alignment.TopCenter,
            ) {
                AppIcon(
                    icon = AppIcons.Back,
                    contentDescription = "返回",
                    tint = colors.accent,
                    modifier = Modifier.padding(top = 1.dp),
                )
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = state.name.ifBlank { "容器" },
                    style = type.title3,
                    color = colors.ink,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                // Full path (root → the container's own folder) with the geometry appended in
                // the same caption line, which is where the reference puts it.
                val breadcrumb = fullBreadcrumbText(state.folderPath)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (breadcrumb.isNotEmpty()) {
                        Text(
                            text = breadcrumb,
                            style = type.caption2,
                            color = colors.inkTertiary,
                            maxLines = 1,
                            // `Ellipsis` is still the last resort for a path of four long
                            // Chinese names; segment-wise it is no longer truncated.
                            overflow = TextOverflow.Ellipsis,
                            softWrap = false,
                        )
                    }
                    if (state.rows > 0 && state.cols > 0) {
                        Text(
                            text = (if (breadcrumb.isEmpty()) "" else " · ") +
                                "${state.rows}×${state.cols}",
                            style = type.caption2,
                            color = colors.inkTertiary,
                            maxLines = 1,
                        )
                    }
                }
            }
            // Right zone: used / capacity, then the label. No refresh button - the bottom bar
            // owns that action now.
            Column(horizontalAlignment = Alignment.End) {
                Row(verticalAlignment = Alignment.Bottom) {
                    Text(
                        text = "${state.occupied}",
                        style = type.title2.copy(fontWeight = FontWeight.W700),
                        color = WebColorSemantics.occupancyColor(
                            if (state.capacity > 0) state.occupied * 100 / state.capacity else 0,
                        ),
                    )
                    Text(
                        text = "/${state.capacity}",
                        style = type.caption,
                        color = colors.inkSecondary,
                    )
                }
                Text(
                    text = "已用孔位",
                    style = type.caption2,
                    color = colors.inkTertiary,
                )
            }
        }
            // Hairline occupancy bar: the same sample-colour scale as everywhere else, so a
            // box that is nearly full reads as nearly full straight from the header.
            val capacityFraction =
                if (state.capacity > 0) (state.occupied.toFloat() / state.capacity).coerceIn(0f, 1f)
                else 0f
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 6.dp)
                    .height(3.dp)
                    .clip(RoundedCornerShape(2.dp))
                    .background(colors.border.copy(alpha = 0.35f)),
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth(capacityFraction)
                        .fillMaxHeight()
                        .clip(RoundedCornerShape(2.dp))
                        .background(
                            WebColorSemantics.occupancyColor((capacityFraction * 100f).toInt()),
                        ),
                )
            }
        }
        // The recording box must be the FULL screen and must not be inset: Backdrop
        // converts a pane's bounds into this layer's coordinate space, and any padding
        // outside the recording shifts that origin, so the panes sample outside the
        // recorded content and render as flat tint. The header clearance is applied to
        // the inner content instead (see below).
        GlassSourceBox(state = hazeState, modifier = Modifier.fillMaxSize()) {
        // --- content (map)
        // `contentPadding`-style clearance for the floating header, applied INSIDE the
        // recording so the layer still covers the whole viewport.
        //
        // The value tracks the header's real height: 12dp outer inset + 10dp vertical padding
        // + title3 (20sp) + caption2 (13sp) + caption (16sp) + 8dp of breathing room. It had
        // to grow by ~13dp when the breadcrumb line went in - leaving it at 76dp let the glass
        // header cover the first row of the map, which is exactly what this constant exists to
        // prevent.
        Column(modifier = Modifier.fillMaxSize().padding(top = HEADER_CLEARANCE)) {

        if (state.readOnlyMode) {
            StatusBanner(text = "只读模式 · 写入入口已隐藏", color = colors.warning)
        } else if (state.offline) {
            StatusBanner(
                text = "离线 · 同步于 ${TimeText.relative(state.lastSyncAt)}",
                color = colors.warning,
                action = {
                    Text(
                        text = "重试",
                        style = type.footnote.copy(fontWeight = FontWeight.W600),
                        color = colors.accent,
                        modifier = Modifier.clickable { viewModel.refresh() },
                    )
                },
            )
        }

        when {
            state.notFound -> {
                EmptyState(
                    title = "容器不存在或无权访问",
                    hint = "它可能已被删除，或当前账号没有读取权限",
                    modifier = Modifier.fillMaxSize(),
                    glyph = { LockGlyph(tint = colors.inkTertiary, size = 24.dp) },
                    action = { FilledButton(text = "返回列表", onClick = onBack) },
                )
            }

            state.isPlaceholder -> {
                // A server placeholder (private box the caller may not read) is a
                // different situation from "this box has no geometry": say which one
                // it is instead of always claiming "container structure missing".
                EmptyState(
                    title = if (state.name.isNotBlank() && state.name != "私人容器") {
                        "无权访问「${state.name}」"
                    } else {
                        "无权访问此容器"
                    },
                    hint = "这是服务端返回的占位容器：它对当前账号不可见。" +
                        "它可能属于其他用户，或已被设为私密。请联系管理员或切换账号。",
                    modifier = Modifier.fillMaxSize(),
                    glyph = { LockGlyph(tint = colors.inkTertiary, size = 24.dp) },
                )
            }

            state.loading && state.rows == 0 -> {
                Column(modifier = Modifier.padding(vertical = 8.dp)) {
                    SkeletonBlock(height = 200.dp)
                    SkeletonBlock(height = 64.dp)
                    SkeletonBlock(height = 64.dp)
                }
            }

            state.rows <= 0 || state.cols <= 0 -> {
                EmptyState(
                    title = "容器结构缺失",
                    hint = "服务端未返回行列信息，无法进入网格",
                    modifier = Modifier.fillMaxSize(),
                )
            }

            else -> {
                // Column of: hint row, the map card (weighted, so it takes the remaining
                // height), then the action row OUTSIDE the card.
                //
                // Deliberately NOT `verticalScroll`: this column never scrolls. The card
                // is a bounded, weighted viewport, and the grid inside it owns BOTH scroll
                // axes itself. Wrapping the card in a `verticalScroll` would hand the grid
                // an infinite height and let an outer scroller steal vertical drags from
                // the grid - the exact nesting that used to break vertical panning.
                // Swipe-to-open covers the whole screen EXCEPT the grid.
                //
                // The decision is made from the DOWN POINT, not by a gesture-arena race.
                //
                // CRITICAL: `change.position` is in THIS layer's local coordinates, while
                // `gridBounds` comes from `boundsInWindow()` (window coordinates). Mixing
                // the two made every touch look like it landed inside the grid - the
                // status-bar/header offset shifted y by hundreds of dp - so the gesture
                // never fired anywhere, including on the buttons below the grid. The fix
                // is to record this layer's own window origin and translate into that
                // space before comparing.
                Box(
                    // `weight(1f)`, NOT `fillMaxSize`: this Box is a child of the
                    // outer Column, which already spent height on the header (and a
                    // possible banner). `fillMaxSize` asks for the FULL height again,
                    // so the Column overflowed by the header height and pushed the
                    // action bar off the bottom of the screen - it looked like the bar
                    // had gone missing while stray labels floated near the top.
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                        .onGloballyPositioned {
                            gestureOrigin = it.positionInWindow()
                        }
                        .pointerInput(gridBounds, gestureOrigin, panelDragThreshold) {
                            awaitPointerEventScope {
                                while (true) {
                                    val down = awaitPointerEvent(PointerEventPass.Initial)
                                    val change = down.changes.firstOrNull { it.pressed } ?: continue
                                    // Same coordinate space as gridBounds.
                                    val global = change.position + gestureOrigin
                                    if (gridBounds.contains(global)) {
                                        // Press inside the grid: let it scroll. Drain the
                                        // rest of this gesture so the loop does not spin on
                                        // the same pointer batch.
                                        while (true) {
                                            val e = awaitPointerEvent()
                                            if (e.changes.none { it.pressed }) break
                                        }
                                        continue
                                    }
                                    // Outside the grid: swipe LEFT (finger moves toward
                                    // the right edge) to pull the panel in. The panel
                                    // lives on the right, so it follows the finger in
                                    // that direction; swiping right would be pulling
                                    // away from it.
                                    var total = 0f
                                    while (true) {
                                        val e = awaitPointerEvent()
                                        val drag = e.changes.firstOrNull() ?: break
                                        total += drag.position.x - drag.previousPosition.x
                                        if (!drag.pressed) break
                                    }
                                    if (total < -panelDragThreshold) panelOpen = true
                                }
                            }
                        },
                ) {
                // `fillMaxSize` is safe HERE because the parent Box above is already
                // bounded by `weight(1f)`; it fills exactly that box instead of asking
                // the outer Column for a second full-screen height.
                //
                // The bottom padding reserves the height of the page-level action bar
                // that is drawn on top of this column, so the last grid row can still be
                // scrolled fully into view instead of hiding behind the bar.
                Column(modifier = Modifier.fillMaxSize().padding(bottom = BOTTOM_BAR_HEIGHT)) {

                    // The gesture hint row was removed: it restated what the grid
                    // already demonstrates and cost vertical space above the map.
                    // Empty slots stay visible (hiding them made positions jump).

                    // --- map card. Bounded viewport only: the card does NOT scroll. The
                    // grid inside pans on BOTH axes, because a box can be taller than the
                    // card as easily as it can be wider, and a card-level vertical scroll
                    // would both nest a same-direction scroller and swallow the grid's
                    // drags.
                    //
                    // `heightIn(min = ...)` keeps a usable viewport on very short windows
                    // (landscape + large display size): without a floor, `weight(1f)` can
                    // allocate 0dp after the fixed chrome rows, which renders no grid at
                    // all.
                    GroupedCard(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f)
                            .heightIn(min = 120.dp)
                            .padding(horizontal = FreezerMetrics.gutter, vertical = 6.dp),
                    ) {
                        // NO `verticalScroll` here either, for the same reason: nesting a
                        // vertical scroll around a grid that scrolls vertically hands the
                        // grid an infinite height, so it can never measure its overflow.
                        // The card supplies a bounded box (weight(1f) above), and the grid
                        // scrolls inside it on both axes.
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(6.dp),
                            // Centre the grid in the card. The canvas only claims
                            // `min(gridHeight, available)` height, so on a big screen the
                            // leftover space used to pile up under the last row and read
                            // as a wrong card height; centring splits it evenly.
                            contentAlignment = Alignment.TopStart,
                        ) {
                            // Bounded semantic zoom: the map FITS the whole box on entry and
                            // the pinch tops out at the well size the design already used
                            // (see MaxWellSize). Geometry is continuous; only the amount of
                            // text has three steps.
                            ZoomableBoxMap(
                                rows = state.rows,
                                cols = state.cols,
                                vials = state.vials,
                                rowLabels = state.rowLabels,
                                colLabels = state.colLabels,
                                highlightPos = state.selectedPos ?: state.highlightPos,
                                // `0f` = auto: "this box's maximum", resolved by the map
                                // against the range it measures itself. Once the map reports
                                // that maximum, the LaunchedEffect above latches it into
                                // `zoom`, so from then on the value only moves under the
                                // finger.
                                zoom = zoom,
                                // The dial's 100%..max% span comes from the map: it is the only
                                // place that knows the viewport and therefore the range.
                                onMaxZoomChange = { maxZoom = it },
                                modifier = Modifier.onGloballyPositioned {
                                    gridBounds = it.boundsInWindow()
                                },
                                onCellTap = { row, col, occupied ->
                                    val pos = PositionCodec.toKey(row, col)
                                    if (occupied) {
                                        openPos(pos)
                                    } else if (!state.readOnlyMode) {
                                        viewModel.startPut(pos)
                                        showBatchMap = true
                                    }
                                },
                            )
                        }
                    }
                }
            }
        }
        }
        }
        }

        // --- bottom zoom control: a PAGE-LEVEL pane, a sibling of the content column above,
        // pinned to the bottom edge of the screen.
        //
        // The old 孔位列表 / 空位 N / 刷新 row is GONE by request. The position list still
        // opens from the right-edge swipe, the used/capacity figure lives in the header, and
        // every write already refreshes, so nothing was lost with the row - and the dial now
        // gets the whole bottom strip instead of sharing it.
        if (!state.notFound && !state.isPlaceholder && state.rows > 0 && state.cols > 0) {
            Box(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .padding(start = 12.dp, end = 12.dp, bottom = 8.dp)
                    // Glass wraps the pane BEFORE any padding, or Backdrop samples the wrong
                    // rect (same rule as the header).
                    .liquidGlass(
                        state = hazeState,
                        shape = FreezerShapes.large,
                        material = LiquidGlassMaterials.floating(colors.surface, colors.isDark),
                        reduced = LocalGlassSettings.current.reduced,
                        fallbackColor = colors.glassFallback,
                        fallbackBorder = colors.border,
                    )
                    .padding(horizontal = 16.dp, vertical = 8.dp),
            ) {
                ZoomDial(
                    // The dial shows the SCREEN's factor. It used to read the value the map
                    // reported back, which made the dial's own output its next input.
                    zoom = zoom.coerceAtLeast(1f),
                    maxZoom = maxZoom.coerceAtLeast(1f),
                    // Clamped against the SAME maximum the dial drew its scale from, so the
                    // screen value can never exceed what the map will render.
                    onZoomChange = { zoom = it.coerceIn(1f, maxZoom.coerceAtLeast(1f)) },
                )
            }
        }

        // --- scrim: dims the map while the panel is open, tap to close
        val scrim by animateFloatAsState(
            targetValue = if (panelOpen) 0.32f else 0f,
            animationSpec = tween(FreezerMotion.SELECT_MS),
            label = "panelScrim",
        )
        if (scrim > 0f) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = scrim))
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                    ) { panelOpen = false },
            )
        }

        // --- the panel itself, anchored to the end and sliding in from the right
        val panelWidthPx = with(LocalDensity.current) {
        (LocalConfiguration.current.screenWidthDp.dp * 0.90f)
            .coerceAtMost(FreezerMetrics.panelWidth)
            .toPx() + 40.dp.toPx()
    }
        val offset by animateFloatAsState(
            targetValue = if (panelOpen) 0f else panelWidthPx,
            animationSpec = tween(FreezerMotion.SHEET_MS),
            label = "panelOffset",
        )
        Box(
            modifier = Modifier
                .align(Alignment.CenterEnd)
                .padding(vertical = 12.dp)
                .widthIn(max = FreezerMetrics.panelWidth)
                .fillMaxWidth(0.90f)
                .fillMaxHeight()
                .offset { IntOffset(offset.roundToInt(), 0) },
        ) {
            PositionsPanel(
                state = state,
                onClose = { panelOpen = false },
                // Swipe-to-dismiss lives on the panel's header, not the whole panel:
                // the list inside is a LazyColumn and would consume the drag first.
                // Mirror of the open gesture: the panel is on the right, so dragging it
                // back out means swiping RIGHT.
                onHeaderDrag = { total ->
                    if (total > panelDragThreshold) panelOpen = false
                },
                onOpenPos = { pos -> openPos(pos) },
                onPutPos = { pos ->
                    viewModel.startPut(pos)
                    showBatchMap = true
                },
                onShowEmptyToggle = { viewModel.toggleShowEmpty() },
                hazeState = hazeState,
            )
        }

    }

    // ---------------------------------------------------------- detail sheet

    detailPos?.let { pos ->
        val record = state.vials[pos]
        SampleDetailSheet(
            pos = pos,
            record = record,
            rowLabels = state.rowLabels,
            colLabels = state.colLabels,
            readOnly = state.readOnlyMode,
            onDismiss = { viewModel.selectPos(null) },
            onEdit = {
                editingPos = pos
                viewModel.selectPos(null)
            },
            onClear = { confirmClearPos = pos },
            onPut = {
                viewModel.startPut(pos)
                showBatchMap = true
                viewModel.selectPos(null)
            },
        )
    }

    // ---------------------------------------------------------- edit screen

    editingPos?.let { pos ->
        SampleEditScreen(
            pos = pos,
            original = state.vials[pos],
            rowLabels = state.rowLabels,
            colLabels = state.colLabels,
            onDismiss = { editingPos = null },
            onSave = { record ->
                viewModel.saveCell(pos, record)
                editingPos = null
            },
            loadDraft = { viewModel.draftFor(pos) },
            onDraftChanged = { record -> viewModel.saveDraft(pos, record) },
        )
    }


    // ---------------------------------------------------------- single put

    // Single-slot put flow. The multi-select map is no longer offered anywhere, so
    // this sheet always receives exactly one position.
    val putState = batch
    if (showBatchMap && putState != null) {
        BatchPutSheet(
            boxRows = state.rows,
            boxCols = state.cols,
            vials = state.vials,
            state = putState,
            onSelectionChange = viewModel::updateBatchPositions,
            onDismiss = {
                showBatchMap = false
                viewModel.cancelBatch()
            },
            onSubmit = { record ->
                copySource = record
                viewModel.submitBatch(record)
            },
            onRetryFailed = viewModel::retryFailedBatch,
            onPickCopySource = { copySource },
            rowLabels = state.rowLabels,
            colLabels = state.colLabels,
        )
    }

    // ---------------------------------------------------------- dialogs

    confirmClearPos?.let { pos ->
        AlertDialog(
            onDismissRequest = { confirmClearPos = null },
            title = { Text("清空该孔位？") },
            text = {
                Text(
                    "位置 ${PositionCodec.display(pos, state.rowLabels, state.colLabels)} 的内容会被删除，" +
                        "网页端会记录一条 take 日志。此操作不可撤销。",
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.clearCell(pos)
                    confirmClearPos = null
                    viewModel.selectPos(null)
                }) { Text("清空", color = colors.danger) }
            },
            dismissButton = {
                TextButton(onClick = { confirmClearPos = null }) { Text("取消") }
            },
        )
    }

    state.conflict?.let { conflict ->
        AlertDialog(
            onDismissRequest = { },
            title = { Text("容器已被他人修改") },
            text = {
                Text(
                    buildString {
                        append(conflict.message)
                        append("\n\n你的输入已保留。刷新后可以重新提交。")
                        conflict.remoteRev?.let { append("\n服务端版本：$it") }
                    },
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.resolveConflictKeepInput { pos, record ->
                        editingPos = pos
                        copySource = record
                    }
                }) { Text("刷新并保留输入") }
            },
            dismissButton = {
                TextButton(onClick = { viewModel.resolveConflictDiscard() }) { Text("放弃我的修改") }
            },
        )
    }

    state.restoreIncomplete?.let { restore ->
        AlertDialog(
            onDismissRequest = { viewModel.dismissRestore() },
            title = { Text("写入未完成，需要管理员处理") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("服务端返回 502 restore_incomplete：写入失败且回滚未完成。")
                    Text("已停止本次写入，请勿重复提交，联系管理员处理修复任务。")
                    restore.repairTaskJson?.let { task ->
                        Text(
                            text = task.take(400),
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.inkSecondary,
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { viewModel.dismissRestore() }) { Text("知道了") }
            },
        )
    }

    state.message?.let { message ->
        AlertDialog(
            onDismissRequest = { viewModel.clearMessage() },
            title = { Text("提示") },
            text = { Text(message) },
            confirmButton = {
                TextButton(onClick = { viewModel.clearMessage() }) { Text("好") }
            },
        )
    }
}

/**
 * The right-hand drawer: header, capacity notice and the full position list.
 *
 * It owns its own scroll, so the map behind it keeps the entire viewport instead of
 * sharing a column with the list.
 */
@Composable
private fun PositionsPanel(
    state: BoxUiState,
    onClose: () -> Unit,
    onHeaderDrag: (Float) -> Unit,
    onOpenPos: (String) -> Unit,
    onPutPos: (String) -> Unit,
    onShowEmptyToggle: () -> Unit,
    hazeState: com.freezer.mobile.ui.theme.GlassState,
) {
    val colors = LocalFreezerColors.current
    val type = LocalFreezerType.current
    var headerDrag by remember { mutableFloatStateOf(0f) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .liquidGlass(
                    state = hazeState,
                    shape = FreezerShapes.drawer,
                    material = LiquidGlassMaterials.panel(colors.surface, colors.isDark),
                    reduced = LocalGlassSettings.current.reduced,
                    fallbackColor = colors.glassFallback,
                    fallbackBorder = colors.border,
            )
            // A LIGHT OPAQUE BASE under the content.
            //
            // Glass alone let the map's sample names and colours read through the panel, so
            // the list text competed with whatever was behind it - especially over a grid full
            // of green wells. 94% opacity keeps a hint of the pane's translucency while making
            // the text unambiguous.
            .background(colors.surface.copy(alpha = 0.94f), FreezerShapes.drawer),
    ) {
        Row(
            modifier = Modifier
                .pointerInput(Unit) {
                    detectHorizontalDragGestures(
                        onDragStart = { headerDrag = 0f },
                        onHorizontalDrag = { change, amount ->
                            change.consume()
                            headerDrag += amount
                        },
                        onDragEnd = {
                            onHeaderDrag(headerDrag)
                            headerDrag = 0f
                        },
                        onDragCancel = { headerDrag = 0f },
                    )
                }
                .fillMaxWidth()
                .padding(start = FreezerMetrics.rowInset, end = 8.dp, top = 14.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(text = "孔位", style = type.title3, color = colors.ink)
                Text(
                    text = "${state.occupied}/${state.capacity} · 空位 ${state.capacity - state.occupied}",
                    style = type.caption,
                    color = colors.inkSecondary,
                )
            }
            Box(
                modifier = Modifier
                    .size(FreezerMetrics.touchTarget)
                    .clickable(
                        onClickLabel = "关闭孔位列表",
                        onClick = onClose,
                    ),
                contentAlignment = Alignment.TopStart,
            ) {
                AppIcon(AppIcons.Close, contentDescription = "关闭孔位列表")
            }
        }

        // (The 隐藏空位 toggle was removed from this sheet too - empty slots are always
        // listed, so the sheet's contents match the grid behind it.)

        if (state.capacity - state.occupied <= 0) {
            StatusBanner(
                text = "容器已满（${state.occupied}/${state.capacity}），先清空孔位才能放入",
                color = colors.danger,
            )
        }

        InsetDivider()

        LazyColumn(
            modifier = Modifier.weight(1f),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(
                bottom = 24.dp + LocalContentPadding.current,
            ),
        ) {
            // "全部孔位": the panel always lists every position, not just the ones
            // the map happens to be showing, so it doubles as an index of the box.
            if (state.allPositions.all { VialFields.isEmptyCell(state.vials[it]) }) {
                item {
                    EmptyState(
                        title = "${state.capacity} 个位置都是空的",
                        hint = "点地图任意空位即可放入样本",
                    )
                }
            }
            items(state.allPositions, key = { it }) { pos ->
                val record = state.vials[pos]
                val occupied = !VialFields.isEmptyCell(record)
                SampleRow(
                    pos = pos,
                    record = record,
                    rowLabels = state.rowLabels,
                    colLabels = state.colLabels,
                    occupied = occupied,
                    // Same source as the map highlight, so the row and the cell always
                    // agree on what is selected.
                    highlighted = state.selectedPos == pos,
                    onClick = { if (occupied) onOpenPos(pos) else onPutPos(pos) },
                    onLongClick = { if (occupied) onOpenPos(pos) },
                )
            }
        }
    }
}

/** One 64dp list row: position, name, type, generation. */
@Composable
private fun SampleRow(
    pos: String,
    record: JsonObject?,
    rowLabels: List<String>?,
    colLabels: List<String>?,
    occupied: Boolean,
    highlighted: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
) {
    val colors = LocalFreezerColors.current
    val name = VialFields.text(record, VialFields.NAME)
    val p = VialFields.text(record, VialFields.P)
    val sampleType = VialFields.type(record)
    val label = PositionCodec.display(pos, rowLabels, colLabels)
    val rowType = LocalFreezerType.current

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = FreezerMetrics.listRow)
            .background(if (highlighted) colors.accent.copy(alpha = 0.10f) else androidx.compose.ui.graphics.Color.Transparent)
            .clickable(onClick = onClick)
            .padding(horizontal = FreezerMetrics.rowInset, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // Position badge: monospaced-ish tracking so A1/A10 align in a column.
        Box(
            modifier = Modifier
                .widthIn(min = 42.dp)
                .background(
                    if (occupied) colors.accent.copy(alpha = 0.10f) else colors.surfaceHover,
                    FreezerShapes.small,
                )
                .padding(horizontal = 8.dp, vertical = 5.dp),
            contentAlignment = Alignment.TopStart,
        ) {
            Text(
                text = label,
                style = rowType.caption.copy(fontWeight = FontWeight.W600),
                color = if (occupied) colors.accent else colors.inkTertiary,
                maxLines = 1,
            )
        }
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = if (occupied) name.ifBlank { "（无名）" } else "空位",
                style = rowType.body,
                color = if (occupied) colors.ink else colors.inkTertiary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (occupied) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    SampleTypeChip(type = sampleType, compact = true)
                    if (p.isNotBlank()) {
                        Text(text = p, style = rowType.caption, color = colors.inkSecondary)
                    }
                }
            } else {
                Text(
                    text = "点按放入样本",
                    style = rowType.caption,
                    color = colors.inkTertiary,
                )
            }
        }
        com.freezer.mobile.ui.theme.Chevron(color = colors.inkTertiary)
    }
}

/** Bottom sheet with the two-column field list (§10.2). */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SampleDetailSheet(
    pos: String,
    record: JsonObject?,
    rowLabels: List<String>?,
    colLabels: List<String>?,
    readOnly: Boolean,
    onDismiss: () -> Unit,
    onEdit: () -> Unit,
    onClear: () -> Unit,
    onPut: () -> Unit,
) {
    val colors = LocalFreezerColors.current
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = false)
    val type = VialFields.type(record)
    val occupied = !VialFields.isEmptyCell(record)

    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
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
                if (occupied) SampleTypeChip(type = type)
                Text(
                    text = if (occupied) VialFields.text(record, VialFields.NAME).ifBlank { "（无名）" } else "空位",
                    style = MaterialTheme.typography.headlineSmall,
                    color = colors.ink,
                    modifier = Modifier.weight(1f).padding(start = 8.dp),
                )
                Box(
                    modifier = Modifier
                        .size(FreezerMetrics.touchTarget)
                        .clickable(onClick = onDismiss),
                    contentAlignment = Alignment.TopStart,
                ) {
                    AppIcon(AppIcons.Close, contentDescription = "关闭样本详情")
                }
            }
            Text(
                text = "位置 ${PositionCodec.display(pos, rowLabels, colLabels)} ($pos)",
                style = MaterialTheme.typography.bodySmall,
                color = colors.inkSecondary,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
            )

            if (occupied) {
                val fields = SampleFormSpec.fieldsFor(type)
                for (field in fields) {
                    val value = when (field.key) {
                        VialFields.HOST -> VialFields.host(record)
                        VialFields.MANUFACTURER -> VialFields.manufacturer(record)
                        VialFields.CATALOG_NUMBER -> VialFields.catalogNumber(record)
                        else -> VialFields.text(record, field.key)
                    }
                    // Only render fields that actually have a value (§10.2).
                    if (value.isNotBlank()) {
                        DetailRow(label = field.label, value = value)
                    }
                }
                val count = VialFields.attachmentsCount(record)
                DetailRow(label = "附件", value = if (count > 0) "$count 个" else "无")            }

            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (occupied) {
                    ActionButton("编辑", enabled = !readOnly, modifier = Modifier.weight(1f), onClick = onEdit)
                    ActionButton("清空", enabled = !readOnly, modifier = Modifier.weight(1f), onClick = onClear)
                } else {
                    ActionButton("放入样本", enabled = !readOnly, modifier = Modifier.weight(1f), onClick = onPut)
                }
            }
        }
    }
}

/**
 * Secondary button: a soft filled capsule, no border.
 *
 * Kept as an alias of the shared [TintedTextButton] surface so existing call sites
 * pick up the new treatment without churn.
 */
@Composable
fun ActionButton(
    text: String,
    enabled: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val palette = LocalFreezerColors.current
    TintedTextButton(
        text = text,
        enabled = enabled,
        onClick = onClick,
        modifier = modifier
            .height(FreezerMetrics.touchTarget)
            .background(
                color = if (enabled) palette.surfaceHover else palette.surfaceActive,
                shape = FreezerShapes.pill,
            ),
    )
}

/** Primary action: the brand-navy filled capsule. */
@Composable
fun PrimaryButton(
    text: String,
    enabled: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    FilledButton(
        text = text,
        enabled = enabled,
        onClick = onClick,
        modifier = modifier,
    )
}

