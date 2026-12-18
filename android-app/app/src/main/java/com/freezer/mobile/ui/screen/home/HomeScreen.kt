package com.freezer.mobile.ui.screen.home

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
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.freezer.mobile.core.TimeText
import com.freezer.mobile.data.db.BoxEntity
import com.freezer.mobile.data.db.FolderEntity
import com.freezer.mobile.ui.component.EmptyState
import com.freezer.mobile.ui.component.OccupancyBar
import com.freezer.mobile.ui.component.PlaceholderRow
import com.freezer.mobile.ui.component.SyncBadgeInput
import com.freezer.mobile.ui.component.SyncBadgeState
import com.freezer.mobile.ui.component.SyncStatusBadge
import com.freezer.mobile.ui.component.syncBadgeState
import com.freezer.mobile.ui.containerFactory
import com.freezer.mobile.ui.theme.FilledButton
import com.freezer.mobile.ui.theme.FreezerMetrics
import com.freezer.mobile.ui.theme.FreezerShapes
import com.freezer.mobile.ui.theme.GroupedCard
import com.freezer.mobile.ui.theme.InsetDivider
import com.freezer.mobile.ui.theme.liquidGlass
import com.freezer.mobile.ui.theme.LiquidGlassMaterials
import com.freezer.mobile.ui.theme.rememberGlassState
import com.freezer.mobile.ui.theme.glassSource
import com.freezer.mobile.ui.theme.GlassSourceBox
import com.freezer.mobile.ui.theme.LocalContentPadding
import com.freezer.mobile.ui.theme.LocalFreezerColors
import com.freezer.mobile.ui.theme.LocalFreezerType
import com.freezer.mobile.ui.theme.LocalGlassSettings
import com.freezer.mobile.ui.theme.SectionHeader
import com.freezer.mobile.ui.theme.StatusBanner
import com.freezer.mobile.ui.component.AppIcon
import com.freezer.mobile.ui.component.AppIcons
import com.freezer.mobile.ui.theme.LocalAccountLabel
import com.freezer.mobile.ui.theme.LocalGlassSource
import com.freezer.mobile.ui.theme.Chevron
import com.freezer.mobile.ui.theme.WebColorSemantics
import com.freezer.mobile.ui.component.fridge.FridgeSelector
import com.freezer.mobile.ui.component.fridge.FridgePager
import com.freezer.mobile.ui.component.fridge.FridgeSegmentedNavigation
import com.freezer.mobile.ui.component.fridge.FridgeView
import com.freezer.mobile.ui.component.fridge.FridgeDial
import com.freezer.mobile.ui.component.fridge.FridgeTopBar
import com.freezer.mobile.ui.component.fridge.summary
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.TextButton
import com.freezer.mobile.ui.component.SegmentItem
import com.freezer.mobile.ui.component.SegmentedRail
import androidx.activity.compose.BackHandler
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import com.freezer.mobile.ui.theme.FreezerMotion
import androidx.compose.ui.geometry.Offset
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.freezer.mobile.ui.screen.search.SearchViewModel
import kotlin.math.roundToInt








/**
 * The three resting places of the bottom rail.
 *
 * TREE is transient - it opens the drawer and immediately hands the selection back.
 */
enum class BottomSection(val id: String) {
    TREE("tree"),
    FRIDGE("fridge"),
    SEARCH("search"),
    ACCOUNT("account"),
}

/**
 * Height reserved for the floating chrome at the bottom of the workspace.
 *
 * Used by BOTH the content's bottom spacer and the glass dial's offset, so the dial and the
 * space reserved for it can never disagree - a mismatch is what let rows slide under the bars.
 * = bottom bar 64dp + its 10dp inset + the dial band (~46dp after the name capsule was
 *   removed) + a small gap.
 */
private val BOTTOM_CHROME_HEIGHT = 168.dp

/**
 * Bottom edge of the glass header, measured from the top of the content area.
 *
 * The fridge pager deliberately starts at y = 0 so that its rows can scroll UNDER the header
 * glass. Anything else that must be *tappable* near the top therefore has to start below this
 * line: a banner drawn at y = 0 collided with the header text and its action sat behind the
 * glass, where taps never arrive. = 8dp top inset + ~68dp bar.
 */
private val HEADER_BOTTOM_CLEARANCE = 76.dp

/**
 * Home: the fridge workspace (shelves + containers), the root of the drill-down tree, and
 * a pull-down search overlay.
 *
 * A placeholder node renders as a locked row and never sends a request on tap
 * (§4.2 rules): the server already decided this user may not read it.
 */
@Composable
fun HomeScreen(
    onOpenFolder: (String) -> Unit,
    onOpenBox: (String, String?) -> Unit,
    /** Opens the account screen (the avatar in the top bar). */
    onOpenAccount: () -> Unit,
    onOpenTree: () -> Unit = {},
    /** Navigates to the search route (a real route, so BACK pops it correctly). */
    onOpenSearch: () -> Unit = {},
    /**
     * True when the folder drawer is open. The fridge pager is disabled then, so a swipe
     * cannot switch fridges behind an open drawer (and the drawer's own swipe-to-close
     * keeps working).
     */
    drawerOpen: Boolean = false,
    viewModel: HomeViewModel = viewModel(factory = containerFactory { HomeViewModel(it) }),
    searchViewModel: SearchViewModel = viewModel(factory = containerFactory { SearchViewModel(it) }),
) {
    val colors = LocalFreezerColors.current
    val type = LocalFreezerType.current
    // Used to drop keyboard focus before closing an overlay, so BACK never gets eaten by
    // the IME while a field is focused.
    val focusManager = androidx.compose.ui.platform.LocalFocusManager.current
    val state by viewModel.state.collectAsStateWithLifecycle()
    // Foreground sync poll: ON_START keeps it running while Home is the visible destination,
    // ON_STOP parks it when a detail screen is pushed or the app goes to the background. This
    // is what lets the header badge notice a dead server WITHOUT the user tapping 重试.
    LifecycleEventEffect(Lifecycle.Event.ON_START) { viewModel.startPolling() }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { viewModel.stopPolling() }
    // When a parent route already owns the recorded layer (AppNav's tab scaffold
    // provides LocalGlassSource), reuse it and do NOT record again: two nested
    // `layerBackdrop` calls make Backdrop begin a second RenderNode recording on a
    // node that is already recording, which throws
    // "Recording currently in progress - missing #endRecording() call?".
    val inheritedState = LocalGlassSource.current
    val hazeState = inheritedState ?: rememberGlassState()
    // NOTE: no LazyListState / pull-down gesture any more. Search is opened only from the
    // bottom bar, and the fridge body owns its own scrolling.

    // Pull-down search is an in-place OVERLAY, not a route: the workspace stays behind it
    // and is only dimmed once the query actually shows results.
    var searchOpen by remember { mutableStateOf(false) }

    // Live pager drag fraction, shared with the bottom slider so its thumb follows the
    // finger instead of animating on its own.
    var fridgeFraction by remember { mutableStateOf<Float?>(null) }

    // Tapping the fridge name in the top bar opens the picker (the compact bar has no room
    // for a drop-down trigger of its own).
    var showFridgePicker by remember { mutableStateOf(false) }

    /**
     * Which bottom section is active.
     *
     * The rail always reflects one of these four; 文件树 opens the drawer, 搜索 a route and
     * 用户 the account route, each then returning to the fridge section, so the rail never
     * claims to be somewhere the user is not.
     *
     * 用户 moved here from the top bar: the avatar was the only control in the header that
     * did not belong to the FRIDGE, and it competed with the capacity readout for the same
     * 44dp. A bottom destination is where a "me" tab belongs.
     */
    var bottomSection by remember { mutableStateOf(BottomSection.FRIDGE) }
    val bottomSections = listOf(
        SegmentItem(BottomSection.TREE.id, "文件树", AppIcons.Folder),
        SegmentItem(
            BottomSection.FRIDGE.id,
            "冰箱",
            AppIcons.Box,
        ),
        SegmentItem(BottomSection.SEARCH.id, "搜索", AppIcons.Search),
        SegmentItem(BottomSection.ACCOUNT.id, "用户", AppIcons.Person),
    )

    // Opening the tree / search / account are SIDE EFFECTS, not resting states: the rail
    // bounces the selection back so the next tap re-triggers it instead of doing nothing.
    LaunchedEffect(bottomSection) {
        when (bottomSection) {
            BottomSection.TREE -> {
                onOpenTree()
                bottomSection = BottomSection.FRIDGE
            }

            BottomSection.SEARCH -> {
                onOpenSearch()
                bottomSection = BottomSection.FRIDGE
            }

            BottomSection.ACCOUNT -> {
                onOpenAccount()
                bottomSection = BottomSection.FRIDGE
            }

            BottomSection.FRIDGE -> Unit
        }
    }

    // The header is always in its compact form now: there is no list to scroll under it
    // (the fridge body scrolls inside the pager, which this screen cannot observe), so a
    // "collapsed on scroll" state would never become true anyway.
    val collapsed = true

    Box(modifier = Modifier.fillMaxSize().background(colors.canvas)) {
        // The scrolling body is the recorded backdrop; the header is drawn outside it so a
        // glass pane never samples a layer containing itself.
        Box(
            modifier = Modifier.fillMaxSize().glassSource(hazeState),
        ) {
                // ---- fridge workspace ------------------------------------------
                // The old folder-list home is GONE. Without fridges this area is simply
                // empty: the folder tree (bottom bar) is the way to reach folders, so a
                // second list here was redundant and — worse — flashed before the fridge
                // data arrived on login.
                //
                // FridgeView scrolls itself, so it must NOT be nested in a LazyColumn.
                Column(
                    modifier = Modifier
                        .fillMaxSize(),
                ) {
                    // The badge in the top bar owns the NORMAL sync state (green/orange/red).
                    // This banner is for the case the badge cannot spell out: the sync FAILED
                    // (or a refresh is in flight while offline). The previous condition was
                    // `offline && refreshing`, which hid the banner the moment the failure
                    // settled - so a failed sync showed nothing at all while `refreshing` was
                    // false. A failure must stay visible until it is retried.
                    val syncFailure = state.error
                    if (state.offline || syncFailure != null) {
                        StatusBanner(
                            // The reason is appended when there is one, so "offline" and
                            // "sync failed because <x>" are distinguishable at a glance.
                            text = buildString {
                                append("离线 · 数据同步于 ${TimeText.relative(state.lastSyncAt)}")
                                if (syncFailure != null) append(" · ").append(syncFailure)
                            },
                            color = colors.warning,
                            // The pager starts at y=0 so its content can scroll UNDER the
                            // glass header. A banner placed at y=0 therefore landed on top of
                            // the header controls: the text collided with the fridge name and
                            // the retry target sat behind the glass, so taps never reached it.
                            // Starting below the header fixes both at once.
                            modifier = Modifier.padding(
                                top = HEADER_BOTTOM_CLEARANCE + LocalContentPadding.current,
                            ),
                            action = {
                                Text(
                                    text = "重试",
                                    style = type.footnote.copy(fontWeight = FontWeight.W600),
                                    color = colors.accent,
                                    modifier = Modifier
                                        .heightIn(min = FreezerMetrics.touchTarget)
                                        .clickable { viewModel.refresh() }
                                        .padding(horizontal = 8.dp),
                                )
                            },
                        )
                    } else if (state.refreshing) {
                        StatusBanner(
                            text = "正在同步最新库存…",
                            color = colors.accent,
                            modifier = Modifier.padding(
                                top = HEADER_BOTTOM_CLEARANCE + LocalContentPadding.current,
                            ),
                        )
                    }

                    // The pager starts at the very top: the fridge content scrolls UNDER
                    // the glass header (its own contentPadding keeps the first row readable
                    // when scrolled to the top). Pushing the pager down here would mean
                    // nothing ever passes behind the header, so its glass had nothing to
                    // refract.
                    FridgePager(
                        items = state.fridgeNavItems,
                        selectedId = state.currentFridge?.id,
                        onSelect = viewModel::selectFridge,
                        onSelectionFractionChange = { fridgeFraction = it },
                        // No background paging while an overlay owns the gesture space:
                        // a drawer or the search sheet is the active surface then.
                        userScrollEnabled = !drawerOpen && !searchOpen,
                        modifier = Modifier.weight(1f),
                    ) { item ->
                        val fridge = state.fridges.firstOrNull { it.id == item.id }
                        if (fridge != null) {
                            FridgeView(
                                fridge = fridge,
                                onBoxClick = { boxId -> onOpenBox(boxId, null) },
                                // A shelf tap moves the FOLDER selection only; the fridge
                                // stays put, which is the distinction the plan calls out.
                                onSectionClick = { sectionId ->
                                    viewModel.selectFolder(sectionId)
                                },
                                // Content-level insets: the body scrolls UNDER the glass
                                // header and the bottom chrome instead of being pushed
                                // clear of them. Matches the slimmer header.
                                contentPaddingTop = 66.dp + LocalContentPadding.current,
                                contentPaddingBottom =
                                    BOTTOM_CHROME_HEIGHT + LocalContentPadding.current,
                            )
                        }
                    }

                    // The fridge dial is NOT here: its panes are liquid glass, and a glass
                    // pane must never sit inside the recorded backdrop layer (self-sampling
                    // frame graph -> RenderThread crash). It is drawn as a sibling below.

                    // NO bottom spacer: the fridge content fills the whole viewport and
                    // scrolls UNDER the floating chrome. Reserving the strip here pushed
                    // every row above the bars, which defeated the point of drawing glass
                    // over content at all (nothing passed behind it, so nothing refracted).
                    // The scroll content carries its own top/bottom insets instead
                    // (see FridgeView's contentPadding).
                }
        }

        // ---- fridge top bar (layout C) ------------------------------------
        // ONE glass surface: icon + name + inventory on the left, sync badge + capacity and
        // the account circle on the right, hairline capacity bar underneath. It replaces the
        // selector + summary pair, which stacked two rows of chrome and duplicated the
        // temperature.
        //
        // The sync badge is fed from ONE input value, and only handed to the header when it
        // has something to say: a healthy sync renders nothing at all (see SyncStatusBadge),
        // so the slot must be null as well or its 8dp spacer would leave a hole.
        val syncInput = SyncBadgeInput(
            offline = state.offline,
            refreshing = state.refreshing,
            lastSyncAt = state.lastSyncAt,
            lastErrorAt = state.lastErrorAt,
            pendingLogs = state.pendingLogs,
        )
        val showSyncBadge = syncBadgeState(syncInput) != SyncBadgeState.OK
        val retrySync = {
            viewModel.refresh()
            viewModel.refreshPendingCount()
        }
        if (state.hasFridges && state.currentFridge != null) {
            val fridge = state.currentFridge!!
            val summary = fridge.summary()
            FridgeTopBar(
                name = fridge.name.ifBlank { fridge.id },
                specLabel = fridge.spec.label,
                temperatureC = fridge.temperatureC,
                containerCount = summary.boxCount,
                sampleCount = summary.usedSamples,
                sampleCapacity = summary.sampleCapacity,
                usedSlots = summary.usedSlots,
                totalSlots = summary.slotCount,
                glassState = hazeState,
                onSelectFreezer = { showFridgePicker = true },
                enabled = !state.loading,
                syncBadge = if (showSyncBadge) {
                    {
                        // Real values only: offline / lastSyncAt / pendingLogs / lastErrorAt.
                        SyncStatusBadge(input = syncInput, onRetry = retrySync)
                    }
                } else {
                    null
                },
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(
                        start = 8.dp,
                        end = 8.dp,
                        top = 8.dp,
                    ),
            )
        } else {
            // No fridge: a slim plain header, so the screen never pretends to have one.
            // Before the FIRST refresh settles there is simply nothing known yet, so the
            // line says "syncing" instead of flashing the empty state for one frame.
            Row(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .fillMaxWidth()
                    .padding(start = FreezerMetrics.gutter, end = 12.dp, top = 8.dp, bottom = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = when {
                        !state.initialSyncDone -> "正在同步…"
                        state.loading -> "正在同步…"
                        else -> "没有可显示的冰箱"
                    },
                    style = type.headline,
                    color = if (state.loading || !state.initialSyncDone) {
                        colors.inkTertiary
                    } else {
                        colors.ink
                    },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (showSyncBadge) {
                    SyncStatusBadge(input = syncInput, onRetry = retrySync)
                }
                // No avatar here: 用户 is the fourth bottom destination now, so this fallback
                // header keeps only the sync state.
            }
        }

        // The offline/syncing banner now lives inside the LazyColumn (see above), so it
        // can never overlap the header.

        // ---- fridge picker (drop-down over the bar) ------------------------
        // A Dialog rather than an anchored DropdownMenu: the trigger is a wide row, and an
        // anchored menu would hang off its edge awkwardly. The list is short (one row per
        // fridge), so a centred sheet stays readable.
        if (showFridgePicker && state.hasFridges) {
            AlertDialog(
                onDismissRequest = { showFridgePicker = false },
                containerColor = colors.surface,
                title = {
                    Text(text = "切换冰箱", style = type.title3, color = colors.ink)
                },
                text = {
                    Column {
                        state.fridges.forEach { fridge ->
                            val selected = fridge.id == state.currentFridge?.id
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = FreezerMetrics.compactRow)
                                    .clickable {
                                        viewModel.selectFridge(fridge.id)
                                        showFridgePicker = false
                                    }
                                    .padding(vertical = 10.dp, horizontal = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = fridge.name.ifBlank { fridge.id },
                                        style = type.body,
                                        color = if (selected) colors.accent else colors.ink,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        text = "${fridge.spec.label} · ${fridge.temperatureC}°C",
                                        style = type.caption2,
                                        color = colors.inkTertiary,
                                    )
                                }
                                if (selected) {
                                    AppIcon(
                                        icon = AppIcons.Check,
                                        contentDescription = "已选中",
                                        tint = colors.accent,
                                        size = 18.dp,
                                    )
                                }
                            }
                        }
                    }
                },
                confirmButton = {
                    TextButton(onClick = { showFridgePicker = false }) {
                        Text(text = "关闭", color = colors.accent)
                    }
                },
            )
        }

        // ---- fridge dial ---------------------------------------------------
        // A SIBLING of the recorded layer, never inside it: its pointer and name capsule are
        // liquid glass, and a glass pane cannot sample a layer that contains itself.
        if (state.hasFridges) {
            FridgeDial(
                items = state.fridgeNavItems,
                selectedId = state.currentFridge?.id,
                onSelect = viewModel::selectFridge,
                glassState = hazeState,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(
                        start = FreezerMetrics.gutter,
                        end = FreezerMetrics.gutter,
                        // Sit just above the glass bottom bar.
                        bottom = 86.dp + LocalContentPadding.current,
                    ),
            )
        }

        // ---- bottom navigation: 文件树 / 冰箱 / 搜索 -----------------------
        // LIQUID GLASS capsule, the app's original bottom-bar treatment: a translucent
        // pane that refracts the workspace behind it, with an opaque puck sliding between
        // segments. The segmented RAIL component is NOT used here - that one belongs to the
        // fridge switcher only.
        BoxWithConstraints(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(
                    start = FreezerMetrics.gutter,
                    end = FreezerMetrics.gutter,
                    bottom = 10.dp + LocalContentPadding.current,
                )
                .fillMaxWidth()
                .height(64.dp)
                .liquidGlass(
                    state = hazeState,
                    shape = FreezerShapes.pill,
                    material = LiquidGlassMaterials.floating(colors.surface, colors.isDark),
                    reduced = LocalGlassSettings.current.reduced,
                    fallbackColor = colors.glassFallback,
                    fallbackBorder = colors.border,
                ),
        ) {
            val segment = maxWidth / bottomSections.size
            val selectedIndex = bottomSections.indexOfLast { it.id == bottomSection.id }
                .coerceAtLeast(0)
            val density = LocalDensity.current
            val segmentPx = with(density) { segment.toPx() }.coerceAtLeast(1f)

            // ---- drag the bar itself (the reference implementation's gesture) ----------
            // While the finger is down the puck follows it 1:1 (no tween, or it lags a frame)
            // and it STRETCHES toward the direction of travel, which is what makes the bar feel
            // physical. Nothing navigates until release: three of the four destinations are
            // routes, so committing mid-drag would throw the user into a screen they were only
            // sliding past.
            var dragFraction by remember { mutableStateOf<Float?>(null) }
            var dragStart by remember { mutableFloatStateOf(0f) }
            // Where the finger LANDED, in segments (0..count-1, fractional).
            //
            // The drag used to start from the resting selection: press on 用户 while 冰箱 was
            // selected and the puck teleported to 冰箱, then moved with the finger - so the
            // animation was never under the thumb. The puck now starts at the press point and
            // the delta is applied to that, which is the only way the shape can stay under the
            // finger it is following.
            var pressFraction by remember { mutableFloatStateOf(0f) }
            val restingFraction = selectedIndex.toFloat()
            val animatedFraction by animateFloatAsState(
                targetValue = restingFraction,
                animationSpec = spring(dampingRatio = 0.85f, stiffness = 380f),
                label = "bottomPuck",
            )
            val fraction = dragFraction ?: animatedFraction
            val puckOffset = segment * fraction
            // 0..1 stretch amount: peaks mid-swipe, zero at rest and at a hard stop.
            val stretch = if (dragFraction == null) {
                0f
            } else {
                ((dragFraction!! - dragStart).let { kotlin.math.abs(it) % 1f })
                    .coerceIn(0f, 0.5f) * 2f
            }

            Box(
                modifier = Modifier.fillMaxSize().pointerInput(segmentPx, bottomSections.size) {
                    detectHorizontalDragGestures(
                        onDragStart = { offset ->
                            // Jump to the finger, then drag from there. `offset` is in this
                            // Box's coordinates, and the box is exactly as wide as the bar.
                            val pressed = (offset.x / segmentPx)
                                .coerceIn(0f, (bottomSections.size - 1).toFloat())
                            pressFraction = pressed
                            dragStart = pressed
                            dragFraction = pressed
                        },
                        onHorizontalDrag = { change, dragAmount ->
                            if (dragAmount != 0f) change.consume()
                            val next = ((dragFraction ?: pressFraction) + dragAmount / segmentPx)
                                .coerceIn(0f, (bottomSections.size - 1).toFloat())
                            dragFraction = next
                        },
                        onDragEnd = {
                            val target = (dragFraction ?: restingFraction)
                                .roundToInt()
                                .coerceIn(0, bottomSections.lastIndex)
                            dragFraction = null
                            bottomSection = BottomSection.entries.first {
                                it.id == bottomSections[target].id
                            }
                        },
                        onDragCancel = { dragFraction = null },
                    )
                },
            ) {
                // Puck behind the labels, inset from the capsule edge.
                Box(
                    modifier = Modifier
                        .offset(x = puckOffset + 5.dp - (segment * stretch * 0.08f), y = 5.dp)
                        .width(segment * (1f + stretch * 0.16f) - 10.dp)
                        .height(54.dp)
                        .background(
                            colors.surface.copy(alpha = if (colors.isDark) 0.26f else 0.62f),
                            FreezerShapes.pill,
                        )
                        .border(0.5.dp, colors.border.copy(alpha = 0.42f), FreezerShapes.pill),
                )
                Row(modifier = Modifier.fillMaxSize()) {
                    bottomSections.forEachIndexed { index, item ->
                        val active = index == selectedIndex
                        val color by animateColorAsState(
                            targetValue = if (active) colors.ink else colors.inkSecondary,
                            animationSpec = tween(FreezerMotion.SELECT_MS),
                            label = "bottomTabColor",
                        )
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .height(64.dp)
                                .clickable(role = Role.Tab) {
                                    bottomSection = BottomSection.entries.first { it.id == item.id }
                                }
                                .semantics {
                                    selected = active
                                    contentDescription = item.label
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(3.dp),
                            ) {
                                AppIcon(
                                    icon = item.icon,
                                    contentDescription = null,
                                    tint = color,
                                    size = 22.dp,
                                )
                                Text(
                                    text = item.label,
                                    style = type.caption.copy(
                                        fontWeight = if (active) FontWeight.W600 else FontWeight.W400,
                                    ),
                                    color = color,
                                )
                            }
                        }
                    }
                }
            }
        }

        // ---- overlays ------------------------------------------------------
        // Search is a NAVIGATION ROUTE now (Routes.SEARCH), opened from the bottom bar.
        // The in-place sheet was removed: BACK could not reliably close it because the
        // focused text field consumed the key for the IME, so the sheet stayed on screen.
        // A real route makes BACK a plain popBackStack, which behaves correctly by
        // construction.
    }

    // Full-screen error ONLY when there is nothing cached to show.
    //
    // Before this, any `state.error` - including the new "同步失败：…" raised by a THROW in
    // refresh() - painted a full-screen panel on top of perfectly good cached fridges, so a
    // single bad cache row (SQLiteBlobTooBigException) hid the whole library. With a cache
    // present the failure is reported by the sync badge + the offline banner instead, which
    // is the same "offline, not an error page" rule the rest of the screen follows.
    val hasSomethingToShow = state.fridges.isNotEmpty() ||
        state.folders.isNotEmpty() ||
        state.boxes.isNotEmpty()
    state.error?.let { message ->
        if (!hasSomethingToShow) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(24.dp),
                contentAlignment = Alignment.Center,
            ) {
                EmptyState(
                    title = "无法连接服务器",
                    hint = message,
                    action = {
                        FilledButton(text = "重试", onClick = { viewModel.refresh() })
                    },
                )
            }
        }
    }
}

/** Horizontal recent card: 14dp corner, name over occupancy meter. */
@Composable
private fun RecentCard(box: BoxEntity, onClick: () -> Unit) {
    val colors = LocalFreezerColors.current
    val type = LocalFreezerType.current
    // Used to drop keyboard focus before closing an overlay, so BACK never gets eaten by
    // the IME while a field is focused.
    val focusManager = androidx.compose.ui.platform.LocalFocusManager.current
    Column(
        modifier = Modifier
            .width(172.dp)
            .background(colors.surface, FreezerShapes.large)
            .border(0.5.dp, colors.border, FreezerShapes.large)
            .clickable(onClick = onClick)
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(32.dp)
                    .background(colors.accent.copy(alpha = 0.10f), FreezerShapes.small),
                contentAlignment = Alignment.Center,
            ) {
                AppIcon(AppIcons.Box, contentDescription = null, tint = colors.accent, size = 19.dp)
            }
            Column {
                Text(
                    text = box.name,
                    style = type.subheadline.copy(fontWeight = FontWeight.W600),
                    color = colors.ink,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = "${box.rows}×${box.cols} 容器",
                    style = type.caption2,
                    color = colors.inkSecondary,
                )
            }
        }
        Text(
            text = "空位 ${(box.capacity - box.sampleCount).coerceAtLeast(0)} · 已用 ${box.sampleCount}",
            style = type.caption,
            color = colors.inkSecondary,
        )
        OccupancyBar(used = box.sampleCount, capacity = box.capacity, width = 144.dp)
    }
}
