package com.freezer.mobile.ui.component.fridge

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.freezer.mobile.ui.component.AppIcon
import com.freezer.mobile.ui.component.AppIcons
import com.freezer.mobile.ui.component.EmptyState
import com.freezer.mobile.ui.component.OccupancyBar
import com.freezer.mobile.ui.theme.FreezerMetrics
import com.freezer.mobile.ui.theme.FreezerShapes
import com.freezer.mobile.ui.theme.LocalFreezerColors
import com.freezer.mobile.ui.theme.LocalFreezerType
import com.freezer.mobile.ui.theme.WebColorSemantics
import kotlin.math.roundToInt

/**
 * Mobile visualisation of the four deploy-package storage specifications.
 *
 * This component is deliberately read-only and navigation-agnostic: callbacks
 * report intent, while the host owns selection, navigation and writes. It does
 * not wrap itself in a LazyColumn or glass backdrop, so it can be placed in a
 * fridge workspace, drawer detail, dialog or preview without nested-lazy errors.
 *
 * Physical slots remain zero-based at the callback boundary. Labels shown to
 * users are one-based. LN2 never impersonates an M80/H80 drawer, and low-temp
 * trays show ordered boxes rather than invented physical empty positions.
 */
@Composable
fun FridgeView(
    fridge: FridgeUi,
    modifier: Modifier = Modifier,
    selectedBoxId: String? = null,
    onBoxClick: (boxId: String) -> Unit = {},
    onEmptySlotClick: ((FridgeSlotTarget) -> Unit)? = null,
    onSectionClick: ((sectionId: String) -> Unit)? = null,
    /**
     * Insets applied INSIDE the scroll container, so the content can still scroll under the
     * floating chrome while its first and last rows stay fully reachable.
     *
     * This is the difference from padding the container itself: padding the container moves
     * the whole viewport away from the bars (nothing ever passes behind them), whereas
     * padding the CONTENT lets rows slide beneath the glass and be refracted.
     */
    contentPaddingTop: Dp = 0.dp,
    contentPaddingBottom: Dp = 0.dp,
) {
    // Everything below is scoped to THIS fridge by composition identity, not by keyed
    // remembers. `key(fridge.id)` throws away the whole subtree — drill-down level, open
    // drawer, expansion and scroll position — the moment the fridge changes. Relying on
    // `rememberSaveable(fridgeId)` inside a child was NOT enough: the pager keeps each page's
    // saveable slot, so a stale rack id could survive a switch and render A's rack detail
    // under -80's header (and then make BackHandler disagree with what was on screen).
    key(fridge.id) {
        FridgeBody(
            fridge = fridge,
            modifier = modifier,
            selectedBoxId = selectedBoxId,
            onBoxClick = onBoxClick,
            onEmptySlotClick = onEmptySlotClick,
            onSectionClick = onSectionClick,
            contentPaddingTop = contentPaddingTop,
            contentPaddingBottom = contentPaddingBottom,
        )
    }
}

@Composable
private fun FridgeBody(
    fridge: FridgeUi,
    modifier: Modifier,
    selectedBoxId: String?,
    onBoxClick: (String) -> Unit,
    onEmptySlotClick: ((FridgeSlotTarget) -> Unit)?,
    onSectionClick: ((String) -> Unit)?,
    contentPaddingTop: Dp,
    contentPaddingBottom: Dp,
) {
    val scrollState = rememberScrollState()
    // Drill-down level, hoisted so the scroll position can be tied to it. One id is enough:
    // only one fridge layout is rendered at a time, and the drawer index only applies to M80.
    //
    // Belt AND braces for D2: `key(fridge.id)` already discards this subtree on a switch, and
    // the explicit `fridge.id` input guarantees the saveable slot itself is per-fridge, so a
    // restored process state can never pair fridge A's rack id with fridge B's content.
    var openSectionId by rememberSaveable(fridge.id) { mutableStateOf<String?>(null) }
    var openDrawer by rememberSaveable(fridge.id) { mutableStateOf(-1) }
    val backToOverview = {
        openSectionId = null
        openDrawer = -1
    }
    // D1: entering or leaving a detail view must start at the TOP. Otherwise the breadcrumb
    // and title inherit the overview's scroll offset and sit underneath the glass header,
    // which starts recording a few dp down.
    LaunchedEffect(openSectionId, fridge.id) {
        scrollState.scrollTo(0)
    }
    Column(
        modifier = modifier
            .verticalScroll(scrollState)
            .padding(
                start = FreezerMetrics.gutter,
                end = FreezerMetrics.gutter,
                // Slack added to the scrollable content, not to the viewport.
                top = contentPaddingTop + FreezerMetrics.gutter,
                bottom = contentPaddingBottom + FreezerMetrics.gutter +
                    // C: a detail list's LAST row is a 48dp tap target that must be fully
                    // reachable, not tucked under the floating chip + navigation bar. The
                    // host's own contentPaddingBottom was sized for the overview, so the
                    // detail view adds its own clearance on top of it.
                    if (openSectionId != null) DETAIL_BOTTOM_CLEARANCE else 0.dp,
            ),
        verticalArrangement = Arrangement.spacedBy(FreezerMetrics.itemGap),
    ) {
        // No info card here: the fridge summary now lives in the HEADER (see
        // FridgeHeaderBand), so it stays visible while this list scrolls and each page no
        // longer repeats a tall panel above its content.
        if (!fridge.spec.supports(fridge.layout)) {
            EmptyState(
                title = "冰箱结构与类型不匹配",
                hint = "请检查服务端 fridgeSpec；当前组件不会猜测或改写容器位置。",
                modifier = Modifier.fillMaxWidth(),
            )
        } else {
            when (val layout = fridge.layout) {
                is FridgeLayout.Shelves -> M80Shelves(
                    fridgeName = fridge.name.ifBlank { fridge.id },
                    shelves = layout.shelves,
                    tierCount = fridge.tierCount,
                    openRackId = openSectionId,
                    openDrawer = openDrawer,
                    onOpenRack = { rackId ->
                        openSectionId = rackId
                        openDrawer = -1
                    },
                    onDrawerToggle = { index -> openDrawer = if (openDrawer == index) -1 else index },
                    onBack = backToOverview,
                    selectedBoxId = selectedBoxId,
                    onBoxClick = onBoxClick,
                    onSectionClick = onSectionClick,
                )
                // H80 and LN2 share ONE compact renderer: both are 架 -> 格位 -> 容器, and
                // both need a single-row overview plus a descending detail list.
                is FridgeLayout.Drawers -> CompactSlotSections(
                    sections = layout.drawers.map { FixedSection(it.id, it.name, it.slots, it.folderId, it.folderColorIndex) },
                    openSectionId = openSectionId,
                    onOpen = { openSectionId = it },
                    onBack = backToOverview,
                    fridgeId = fridge.id,
                    fridgeName = fridge.name,
                    selectedBoxId = selectedBoxId,
                    onBoxClick = onBoxClick,
                    onEmptySlotClick = onEmptySlotClick,
                    onSectionClick = onSectionClick,
                )
                is FridgeLayout.Zones -> LowtempZones(
                    zones = layout.zones,
                    selectedBoxId = selectedBoxId,
                    onBoxClick = onBoxClick,
                    onSectionClick = onSectionClick,
                )
                is FridgeLayout.Racks -> CompactSlotSections(
                    sections = layout.racks.map { FixedSection(it.id, it.name, it.slots, null, -1) },
                    openSectionId = openSectionId,
                    onOpen = { openSectionId = it },
                    onBack = backToOverview,
                    fridgeId = fridge.id,
                    fridgeName = fridge.name,
                    selectedBoxId = selectedBoxId,
                    onBoxClick = onBoxClick,
                    onEmptySlotClick = onEmptySlotClick,
                    onSectionClick = onSectionClick,
                )
            }
            if (fridge.unmappedBoxes.isNotEmpty()) {
                UnmappedBoxes(fridge.unmappedBoxes, selectedBoxId, onBoxClick)
            }
            if (fridge.layout.isEmpty() && fridge.unmappedBoxes.isEmpty()) {
                EmptyState(
                    title = if (fridge.spec == FridgeSpec.LN2) "还没有冻存架" else "还没有储存结构",
                    hint = "可在桌面端配置结构；同步后这里会显示实际位置。",
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}


/**
 * Extra bottom clearance reserved while a drill-down detail view is open.
 *
 * The floating bottom chrome (chip + navigation bar) sits over the scroll viewport, so the
 * final row of a detail list could not be scrolled clear of it and appeared cut off until the
 * user dragged once more. 88dp clears both bars at the app's density.
 */
private val DETAIL_BOTTOM_CLEARANCE = 88.dp

/**
 * M80 立式 -80: two-level drill-down, mirroring the desktop client.
 *
 * deploy-package renders the freezer as an OVERVIEW of shelf bands (each band = 层 header +
 * a grid of rack thumbnails) and then a separate RACK DETAIL view reached by tapping a
 * thumbnail (`renderM80ReferenceFreezerOverview` -> `renderM80ReferenceRackDetail`). It is
 * not one long accordion: the overview never shows containers, and the detail view never
 * repeats the other racks. This composable keeps that split, because flattening it back
 * into nested accordions is exactly what made the phone unusable.
 *
 * Navigation state is hoisted here and keyed by the fridge id, so swiping to another fridge
 * in the pager returns to that fridge's overview instead of inheriting a stale rack.
 */
@Composable
private fun M80Shelves(
    fridgeName: String,
    shelves: List<FridgeShelfUi>,
    /** Physical tier count of the fridge; 0 = unknown (never pad). */
    tierCount: Int = 0,
    /** Controlled: the open rack id lives in FridgeBody so `key(fridge.id)` resets it. */
    openRackId: String?,
    openDrawer: Int,
    onOpenRack: (String) -> Unit,
    onDrawerToggle: (Int) -> Unit,
    onBack: () -> Unit,
    selectedBoxId: String?,
    onBoxClick: (String) -> Unit,
    onSectionClick: ((String) -> Unit)?,
) {
    // Resolve shelf+rack in ONE lookup: two separate nullable lookups made the second
    // `openShelf == null` test statically dead once `openRack` was known non-null.
    val openLocation = shelves.firstNotNullOfOrNull { shelf ->
        shelf.racks.firstOrNull { it.id == openRackId }?.let { shelf to it }
    }
    if (openLocation == null) {
        M80Overview(
            fridgeId = fridgeName,
            shelves = withEmptyTiers(shelves, tierCount),
            onSectionClick = onSectionClick,
            onRackOpen = onOpenRack,
        )
    } else {
        val (openShelf, openRack) = openLocation
        M80RackDetail(
            fridgeName = fridgeName,
            shelf = openShelf,
            rack = openRack,
            openDrawer = openDrawer,
            onDrawerToggle = onDrawerToggle,
            onBack = onBack,
            selectedBoxId = selectedBoxId,
            onBoxClick = onBoxClick,
            onSectionClick = onSectionClick,
        )
    }
}

/**
 * Freezer overview: one BAND per 层 (not a card full of thumbnails).
 *
 * A band header carries the layer number, its name and the occupancy percent, with a
 * hairline divider underneath — the phone equivalent of the desktop shelf divider. Below it
 * the rack thumbnails form a two-column grid (desktop uses three): name, a mini drawer grid
 * coloured by each drawer's fill, and a 3dp progress bar.
 */
/**
 * One band of the 立式 -80 overview: a real shelf, or a physical tier that has no folder.
 *
 * A placeholder is NOT a folder: tapping it must not try to select a section, and its id can
 * never reach the repository. Keeping the flag next to the data is what makes that impossible
 * to forget at the call site.
 */
private data class M80Band(
    val shelf: FridgeShelfUi,
    val placeholder: Boolean = false,
    /** One-based tier number shown in the square badge. */
    val tier: Int = 0,
)

/**
 * Pads the mapped shelves up to the fridge's PHYSICAL tier count.
 *
 * A 立式 -80 with four tiers only carries tier folders for the tiers that hold something, so a
 * freezer with racks on tiers 2, 3 and 4 rendered three bands - indistinguishable from a
 * three-tier freezer, and the only way to notice was to count the breadcrumbs. The empty tier is
 * real information ("this freezer has a free tier"), so it gets a band of its own.
 *
 * The count comes from `tierCount` when the server sets it, and otherwise from the highest tier
 * number the LAYER NAMES imply: a freezer whose bands read 第二层 / 第三层 / 第四层 has four
 * tiers, not three, and tier 1 is the empty one.
 */
private fun withEmptyTiers(shelves: List<FridgeShelfUi>, tierCount: Int): List<M80Band> {
    val bands = shelves.mapIndexed { index, shelf ->
        M80Band(shelf = shelf, tier = tierOf(shelf, index))
    }
    val count = maxOf(tierCount, bands.maxOfOrNull { it.tier } ?: 0)
    if (count <= 0) return bands
    val taken = bands.map { it.tier }.toSet()
    val empty = (1..count)
        .filter { it !in taken }
        .map { tier ->
            M80Band(
                shelf = FridgeShelfUi(
                    id = "__empty_tier_$tier",
                    name = "第 $tier 层",
                    racks = emptyList(),
                    tierIndex = tier,
                ),
                placeholder = true,
                tier = tier,
            )
        }
    return (bands + empty).sortedBy { it.tier }
}

/**
 * Which physical tier a shelf is, in order of trust: the server's `tierIndex`, the number in the
 * layer's own name (`第四层(病毒 菌液库)` -> 4), then its position in the list.
 *
 * The badge used to show the POSITION, so a freezer whose bands are named 第二/三/四层 was
 * numbered 1/2/3 - the badge contradicted the name printed right next to it.
 */
private fun tierOf(shelf: FridgeShelfUi, index: Int): Int =
    shelf.tierIndex.takeIf { it > 0 }
        ?: tierNumberInName(shelf.name)
        ?: (index + 1)

private val CHINESE_TIER_DIGITS = mapOf(
    '一' to 1, '二' to 2, '三' to 3, '四' to 4, '五' to 5,
    '六' to 6, '七' to 7, '八' to 8, '九' to 9,
)

/** "第四层(病毒 菌液库)" -> 4, "第 3 层" -> 3, "第十一层" -> 11, anything else -> null. */
internal fun tierNumberInName(name: String): Int? {
    val match = Regex("第\\s*(\\d{1,2}|[一二三四五六七八九十]{1,3})\\s*层").find(name) ?: return null
    val raw = match.groupValues[1].trim()
    raw.toIntOrNull()?.let { return it.takeIf { value -> value in 1..99 } }
    return when {
        raw == "十" -> 10
        raw.length == 2 && raw[0] == '十' -> CHINESE_TIER_DIGITS[raw[1]]?.let { 10 + it }
        raw.length == 2 && raw[1] == '十' -> CHINESE_TIER_DIGITS[raw[0]]?.let { it * 10 }
        raw.length == 1 -> CHINESE_TIER_DIGITS[raw[0]]
        else -> null
    }
}

@Composable
private fun M80Overview(
    fridgeId: String,
    shelves: List<M80Band>,
    onSectionClick: ((String) -> Unit)?,
    onRackOpen: (String) -> Unit,
) {
    val colors = LocalFreezerColors.current
    val typography = LocalFreezerType.current
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        shelves.forEach { band ->
            val shelf = band.shelf
            // Sample occupancy, exactly like m80ReferenceRackFolderStats: samples divided
            // by sample capacity. Container/slot counts are NOT a fill level.
            val percent = shelf.samplePercent
            val accent = WebColorSemantics.occupancyColor(percent)
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(colors.surface, FreezerShapes.large)
                    .border(
                        width = 0.5.dp,
                        // An empty tier is drawn as a DASHED-in-spirit hint: same band, but a
                        // quieter edge and no occupancy dot, so a filled tier never reads as
                        // empty at a glance.
                        color = if (band.placeholder) {
                            colors.border.copy(alpha = 0.30f)
                        } else {
                            colors.border.copy(alpha = 0.45f)
                        },
                        shape = FreezerShapes.large,
                    )
                    .padding(12.dp),
            ) {
                // ---- band header: [层序号] 层名 ………… 占用 P%
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = FreezerMetrics.touchTarget)
                        .then(
                            // A synthetic tier has no folder behind it, so it must not be
                            // selectable: passing its id to the view model would resolve to
                            // nothing and silently clear the selection.
                            if (onSectionClick != null && !band.placeholder) {
                                Modifier.clickable(
                                    role = Role.Button,
                                    onClickLabel = "选择本层文件夹",
                                ) { onSectionClick(shelf.id) }
                            } else {
                                Modifier
                            },
                        )
                        .semantics {
                            // The layer name IS the folder name; it already reads
                            // "第四层(病毒 菌液库)", so never wrap it in "第 … 层".
                            contentDescription = if (band.placeholder) {
                                "${shelf.name}，空层，没有冻存架"
                            } else {
                                "${shelf.name}，${shelf.racks.size} 架，占用 $percent%"
                            }
                        },
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = band.tier.toString(),
                        style = typography.caption,
                        fontWeight = FontWeight.W700,
                        color = colors.inkTertiary,
                        modifier = Modifier
                            .size(22.dp)
                            .clip(RoundedCornerShape(4.dp))
                            .background(colors.canvas)
                            .wrapContentSize(Alignment.Center),
                    )
                    Text(
                        text = shelf.name,
                        style = typography.headline,
                        color = if (band.placeholder) colors.inkTertiary else colors.ink,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    if (band.placeholder) {
                        Text(
                            text = "空层",
                            style = typography.caption,
                            color = colors.inkTertiary,
                            maxLines = 1,
                        )
                    } else {
                        Box(
                            modifier = Modifier
                                .size(7.dp)
                                .clip(RoundedCornerShape(4.dp))
                                .background(accent),
                        )
                        Text(
                            text = "$percent%",
                            style = typography.caption,
                            color = colors.inkSecondary,
                            maxLines = 1,
                        )
                    }
                }
                // Shelf divider: the band is a horizontal strip, so it needs a bottom rule.
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 8.dp, bottom = 10.dp)
                        .height(1.dp)
                        .background(colors.border.copy(alpha = 0.35f)),
                )
                if (shelf.racks.isEmpty()) {
                    Text(
                        text = if (band.placeholder) {
                            // Says WHY the band is empty: the tier exists physically, it just
                            // has no 冻存架 yet. "暂无" alone read as "maybe still loading".
                            "空层 · 尚未放置冻存架"
                        } else {
                            "本层暂无冻存架"
                        },
                        style = typography.caption,
                        color = colors.inkTertiary,
                        modifier = Modifier.heightIn(min = 32.dp).padding(vertical = 6.dp),
                    )
                } else {
                    // Two columns on a ~320dp content width; no LazyVerticalGrid (the parent
                    // is a verticalScroll and an unbounded lazy grid crashes it).
                    shelf.racks.chunked(2).forEach { row ->
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            row.forEach { rack ->
                                M80RackThumb(
                                    rack = rack,
                                    onClick = { onRackOpen(rack.id) },
                                    modifier = Modifier.weight(1f),
                                )
                            }
                            if (row.size == 1) Spacer(modifier = Modifier.weight(1f))
                        }
                    }
                }
            }
        }
        if (shelves.isEmpty()) {
            Text(
                text = "尚未配置层，请在桌面端添加层与冻存架。",
                style = typography.caption,
                color = colors.inkTertiary,
                modifier = Modifier.fillMaxWidth().padding(vertical = 12.dp),
            )
        }
    }
}

/**
 * Rack thumbnail: the phone equivalent of `m80ReferenceRackThumbMarkup`.
 *
 * Name + a mini drawer grid laid out column-major by [FridgeRackUi.drawerColumns], where
 * each cell is filled by that DRAWER's SAMPLE occupancy and an empty drawer is outline-only.
 * The footer is a 3dp progress bar plus an explicit "N/N 容器 · P%" — container count and
 * fill level are different numbers and must never be conflated ("4/4 位 · 100%" read as
 * "full" for a rack that is 28% full).
 */
@Composable
private fun M80RackThumb(
    rack: FridgeRackUi,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalFreezerColors.current
    val typography = LocalFreezerType.current
    val percent = rack.samplePercent
    Column(
        modifier = modifier
            .heightIn(min = 96.dp)
            .clip(FreezerShapes.medium)
            .background(colors.canvas)
            .clickable(role = Role.Button, onClickLabel = "查看架详情", onClick = onClick)
            .semantics {
                contentDescription =
                    "${rack.name}，${rack.drawerCount} 抽屉，${rack.boxCount}/${rack.capacity} 容器，占用 $percent%"
            }
            .padding(8.dp),
    ) {
        Text(
            text = rack.name,
            style = typography.caption,
            fontWeight = FontWeight.W600,
            color = colors.ink,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        // Mini drawer grid: SAME Column-Weighted Grid as the detail view, but at a FIXED
        // preview height so every rack card in the list is the same height and the rows line
        // up. Cells carry no text, only fill colour, so a 3-slot column reads as three tall
        // cells and a 5-slot column as five short ones — with both columns filling 64dp.
        val previewColumns = rack.drawerColumns()
        Row(
            modifier = Modifier.fillMaxWidth().padding(top = 6.dp).height(64.dp),
            horizontalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            previewColumns.forEach { columnIndices ->
                if (columnIndices.isEmpty()) return@forEach
                Column(
                    modifier = Modifier.weight(1f).fillMaxHeight(),
                    verticalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    columnIndices.forEach { index ->
                        val slot = rack.slots.getOrNull(index)
                        val drawerPercent = slotPercent(slot)
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .weight(1f)
                                .clip(FreezerShapes.small)
                                .background(
                                    if (slot?.boxes.isNullOrEmpty()) {
                                        colors.surface
                                    } else {
                                        WebColorSemantics.occupancyColor(drawerPercent)
                                    },
                                )
                                .border(
                                    width = 0.8.dp,
                                    color = if (slot?.boxes.isNullOrEmpty()) {
                                        colors.border.copy(alpha = 0.7f)
                                    } else {
                                        Color.Transparent
                                    },
                                    shape = FreezerShapes.small,
                                ),
                        )
                    }
                }
            }
        }
        Spacer(modifier = Modifier.weight(1f))
        // 3dp progress, then the explicit counts.
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 6.dp)
                .height(3.dp)
                .clip(FreezerShapes.pill)
                .background(colors.cellEmpty),
        ) {
            if (percent > 0) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth(percent / 100f)
                        .height(3.dp)
                        .clip(FreezerShapes.pill)
                        .background(WebColorSemantics.occupancyColor(percent)),
                )
            }
        }
        Text(
            text = "${rack.boxCount}/${rack.capacity} 容器 · $percent%",
            style = typography.caption2,
            color = colors.inkSecondary,
            maxLines = 1,
            modifier = Modifier.padding(top = 3.dp),
        )
    }
}

/**
 * Rack detail: breadcrumb bar, then the drawer faces column-major.
 *
 * Mirrors `renderM80ReferenceRackDetail` / `m80ReferenceRackSvg`: only ONE drawer opens at a
 * time (`m80ReferenceOpenDrawerIndex`), and its containers appear directly beneath it.
 * Depth-1 racks ([FridgeRackUi.directBoxMode]) skip the drawer face entirely and show each
 * drawer as a single container slot, as the desktop does.
 */
@Composable
private fun M80RackDetail(
    fridgeName: String,
    shelf: FridgeShelfUi,
    rack: FridgeRackUi,
    openDrawer: Int,
    onDrawerToggle: (Int) -> Unit,
    onBack: () -> Unit,
    selectedBoxId: String?,
    onBoxClick: (String) -> Unit,
    onSectionClick: ((String) -> Unit)?,
) {
    val colors = LocalFreezerColors.current
    val typography = LocalFreezerType.current
    val percent = rack.samplePercent
    // System back closes the rack detail instead of leaving the app. Self-contained here:
    // the host owns navigation, so this only intercepts while a rack is open.
    BackHandler(enabled = true, onBack = onBack)
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        // ---- breadcrumb: ‹ 返回  fridgeName › 第 N 层 › 架名
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = FreezerMetrics.touchTarget)
                .clip(FreezerShapes.medium)
                .background(colors.surface)
                .clickable(role = Role.Button, onClickLabel = "返回冰箱总览", onClick = onBack)
                .semantics { contentDescription = "返回 $fridgeName 总览" }
                .padding(horizontal = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            AppIcon(icon = AppIcons.Back, contentDescription = null, tint = colors.accent, size = 20.dp)
            Text(
                text = "返回",
                style = typography.caption,
                color = colors.accent,
                fontWeight = FontWeight.W600,
            )
            Text(
                text = "·",
                style = typography.caption,
                color = colors.inkTertiary,
            )
            Text(
                text = buildString {
                    append(fridgeName)
                    append(" › ")
                    // The 层 segment is the LAYER FOLDER NAME. It used to be built as
                    // "第 <tierIndex> 层", which produced nonsense like "第 -80 层" for a
                    // plain-folder layer and hid the real name.
                    append(shelf.name)
                    append(" › ")
                    append(rack.name)
                },
                style = typography.caption,
                color = colors.inkSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .weight(1f)
                    .padding(end = 6.dp),
            )
        }
        // ---- rack summary
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Column(
                modifier = Modifier
                    .weight(1f)
                    .then(
                        onSectionClick?.let { callback ->
                            Modifier
                                .clickable(role = Role.Button, onClickLabel = "选择架文件夹") { callback(rack.id) }
                                .semantics { contentDescription = "选择 ${rack.name} 文件夹" }
                        } ?: Modifier,
                    )
                    .heightIn(min = FreezerMetrics.touchTarget),
                verticalArrangement = Arrangement.Center,
            ) {
                Text(
                    text = rack.name,
                    style = typography.title3,
                    color = colors.ink,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = buildString {
                        append("${rack.drawerCount} 抽屉")
                        if (!rack.directBoxMode) append(" · 每抽屉 ${rack.boxesPerDrawer} 容器")
                        append(" · ${rack.boxCount}/${rack.capacity} 容器")
                        append(" · ${rack.usedSamples}/${rack.sampleCapacity} 样本 · $percent%")
                    },
                    style = typography.caption2,
                    color = colors.inkSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        // ---- drawer faces, Column-Weighted Grid.
        // Columns are equal width and hold DIFFERENT slot counts, and every column starts and
        // ends on the same y. A flat per-row grid erased that geometry; a plain nested Column
        // made each cell content-height, so a 3-slot column ended short of a 5-slot one.
        // Two layers of weight express the maths exactly: the body height is fixed, each
        // column fills it (weight 1f), and inside a column each cell takes weight 1f, so
        //     h_i = (H - (N_i-1)*Gy) / N_i    and    N_i*h_i + (N_i-1)*Gy == H
        // holds for every column without a custom Layout.
        val columns = rack.drawerColumns()
        val tallest = columns.maxOfOrNull { it.size } ?: 1
        val gapY = 6.dp
        val bodyHeight = (44.dp * tallest) + gapY * (tallest - 1).coerceAtLeast(0)
        if (columns.all { it.isNotEmpty() }) {
            Row(
                modifier = Modifier.fillMaxWidth().height(bodyHeight),
                horizontalArrangement = Arrangement.spacedBy(7.dp),
            ) {
                columns.forEach { columnIndices ->
                    Column(
                        modifier = Modifier.weight(1f).fillMaxHeight(),
                        verticalArrangement = Arrangement.spacedBy(gapY),
                    ) {
                        columnIndices.forEach { index ->
                            M80DrawerFace(
                                rack = rack,
                                index = index,
                                expanded = openDrawer == index,
                                onToggle = { onDrawerToggle(index) },
                                modifier = Modifier.fillMaxWidth().weight(1f),
                            )
                        }
                    }
                }
            }
        } else {
            // Degenerate data (an empty column): fall back to a simple flowing grid rather
            // than rendering zero-or-negative heights.
            rack.slots.chunked(2).forEach { row ->
                Row(
                    modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    row.forEach { slot ->
                        M80DrawerFace(
                            rack = rack,
                            index = slot.index,
                            expanded = openDrawer == slot.index,
                            onToggle = { onDrawerToggle(slot.index) },
                            modifier = Modifier.weight(1f),
                        )
                    }
                    if (row.size == 1) Spacer(modifier = Modifier.weight(1f))
                }
            }
        }
        // ---- the OPEN drawer's containers, as a full-width panel BELOW the grid.
        // Keeping them inside the drawer's grid cell squeezed each container card into half
        // the content width. Only one drawer is ever open, so a single panel is enough.
        if (openDrawer >= 0) {
            M80OpenDrawerPanel(
                rack = rack,
                index = openDrawer,
                selectedBoxId = selectedBoxId,
                onBoxClick = onBoxClick,
            )
        }
    }
}

/**
 * The containers of the one open drawer, spanning the full content width.
 *
 * Order comes straight from `slot.boxes` (already slotted by the mapper); it is never
 * re-sorted here, so the phone shows the same order as the desktop rack view.
 */
@Composable
private fun M80OpenDrawerPanel(
    rack: FridgeRackUi,
    index: Int,
    selectedBoxId: String?,
    onBoxClick: (String) -> Unit,
) {
    val colors = LocalFreezerColors.current
    val typography = LocalFreezerType.current
    val slot = rack.slots.getOrNull(index) ?: FridgeSlotUi(index)
    val label = rack.drawerLabel(index)
    val percent = slotPercent(slot)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(FreezerShapes.medium)
            .background(colors.canvas)
            .padding(10.dp),
    ) {
        Text(
            text = "抽屉 $label · ${slot.boxes.size}/${rack.boxesPerDrawer.coerceAtLeast(1)} 容器 · $percent%",
            style = typography.caption,
            fontWeight = FontWeight.W600,
            color = colors.inkSecondary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(bottom = 8.dp),
        )
        if (slot.boxes.isEmpty()) {
            Text(
                text = "此抽屉暂无容器",
                style = typography.caption,
                color = colors.inkTertiary,
                modifier = Modifier.fillMaxWidth().heightIn(min = 32.dp).padding(vertical = 6.dp),
            )
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                slot.boxes.forEach { box ->
                    FridgeBoxCard(
                        box = box,
                        compact = false,
                        selected = box.id == selectedBoxId,
                        onClick = { onBoxClick(box.id) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }
    }
}

/**
 * One drawer face in the grid: label, container count and a sample-occupancy bar.
 *
 * Tapping it toggles that drawer alone; the containers themselves appear in the full-width
 * panel below the grid, not inside this cell.
 */
@Composable
private fun M80DrawerFace(
    rack: FridgeRackUi,
    index: Int,
    expanded: Boolean,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalFreezerColors.current
    val typography = LocalFreezerType.current
    val slot = rack.slots.getOrNull(index) ?: FridgeSlotUi(index)
    val label = rack.drawerLabel(index)
    // deploy-package shows the mapped drawer folder's name (e.g. "1B2") on the face.
    val folderName = rack.drawerFolderNames[index]
    val boxes = slot.boxes.size
    val capacity = rack.boxesPerDrawer.coerceAtLeast(1)
    // Sample occupancy, not "how many containers are in it".
    val percent = slotPercent(slot)
    // OCCUPANCY COLOUR SEMANTICS, same as the overview's pills: the drawer face has to be
    // readable as full/partial/empty without reading the numbers. Without this every tile in
    // the rack detail was the same neutral card, so "4/4 · 79%" and "0/4 · 0%" looked alike.
    val occupancy = WebColorSemantics.occupancyColor(percent)
    Column(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = FreezerMetrics.touchTarget)
            .clip(FreezerShapes.medium)
            .background(
                when {
                    expanded -> colors.surfaceActive
                    boxes > 0 -> occupancy.copy(alpha = 0.10f)
                    else -> colors.canvas
                },
            )
            .border(
                width = if (expanded) 1.2.dp else 0.8.dp,
                color = when {
                    expanded -> colors.accent.copy(alpha = 0.7f)
                    boxes > 0 -> occupancy.copy(alpha = 0.55f)
                    else -> colors.border.copy(alpha = 0.55f)
                },
                shape = FreezerShapes.medium,
            )
            .clickable(
                role = Role.Button,
                onClickLabel = if (expanded) "收起抽屉 $label" else "展开抽屉 $label",
                onClick = onToggle,
            )
            .semantics {
                contentDescription = buildString {
                    append("${rack.name}，抽屉 $label")
                    if (folderName != null) append(" $folderName")
                    append("，$boxes/$capacity 容器，占用 $percent%")
                    append(if (expanded) "，已展开" else "，已收起")
                }
            }
            .padding(horizontal = 6.dp, vertical = 6.dp),
    ) {
        // Line 1: the folder name when a folder OWNS this drawer, otherwise the grid label.
        //
        // Requirement: with a folder mapped, the "1-1" index is noise - the drawer is "1D1",
        // and printing both ("1-1 1D1") is what made the rack detail hard to scan. The label is
        // still the accessibility text (it is the stable grid coordinate), it is just no longer
        // painted next to the name.
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = folderName ?: label,
                style = typography.caption2,
                fontWeight = FontWeight.W600,
                color = colors.ink,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                // The only field in the row, so it takes the free width in both cases.
                modifier = Modifier.weight(1f),
            )
            if (boxes > 0) {
                // The dot is the "icon" that carries the state: green-ish when light,
                // orange/red as the drawer fills, exactly the palette the overview uses.
                Box(
                    modifier = Modifier
                        .size(7.dp)
                        .clip(RoundedCornerShape(4.dp))
                        .background(occupancy),
                )
            }
        }
        // Line 2: compact counts — no "容器" word, so "3/4 · 89%" still fits at 4 columns.
        // Tinted by occupancy so the number itself carries the state (same rule as the band
        // header and the fridge summary).
        Text(
            text = "$boxes/$capacity · $percent%",
            style = typography.caption2,
            color = if (boxes > 0) occupancy else colors.inkSecondary,
            fontWeight = if (boxes > 0) FontWeight.W600 else FontWeight.W400,
            maxLines = 1,
            softWrap = false,
        )
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 4.dp)
                .height(3.dp)
                .clip(FreezerShapes.pill)
                .background(colors.cellEmpty),
        ) {
            if (percent > 0) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth(percent / 100f)
                        .height(3.dp)
                        .clip(FreezerShapes.pill)
                        .background(occupancy),
                )
            }
        }
    }
}

/** Sample occupancy of one drawer (`sum(box.used) / sum(box.capacity)`). */
private fun slotPercent(slot: FridgeSlotUi?): Int =
    WebColorSemantics.usagePercent(
        slot?.boxes?.sumOf { it.used } ?: 0,
        slot?.boxes?.sumOf { it.capacity } ?: 0,
    )

/** Chevron that flips between closed and open; purely decorative (the row is the target). */
@Composable
private fun CollapseChevron(expanded: Boolean, size: Dp = 20.dp) {
    val tint = LocalFreezerColors.current.inkTertiary
    AppIcon(
        icon = if (expanded) AppIcons.ExpandMore else AppIcons.ChevronRight,
        contentDescription = null,
        tint = tint,
        size = size,
    )
}

private data class FixedSection(
    val id: String,
    val name: String,
    val slots: List<FridgeSlotUi>,
    val folderId: String?,
    /** Root-folder index for the folder colour dot; -1 when no folder is mapped. */
    val folderColorIndex: Int = -1,
) {
    /**
     * Sample occupancy of this H80 架: `sum(box.used) / sum(box.capacity)`.
     *
     * deploy-package's `m80ReferenceDrawerFolderStats` divides SAMPLES by SAMPLE capacity.
     * Counting filled 格位 instead reported a 架 holding 3 nearly-empty boxes as "100%".
     */
    fun samplePercent(): Int = WebColorSemantics.usagePercent(
        slots.sumOf { slot -> slot.boxes.sumOf { it.used } },
        slots.sumOf { slot -> slot.boxes.sumOf { it.capacity } },
    )
}

/**
 * Shared 架 -> 格位 -> 容器 renderer for H80 (卧式 -80) and LN2.
 *
 * Both specifications are physically the same shape: a set of racks, each holding a fixed
 * number of 格位. Neither needs the M80 drawer layer.
 *
 * deploy-package calls the H80 level 架 (its settings read `＋ 添加架`, `总格位`), so the phone
 * says "架 N" — not "抽屉 N" — and names a rack after the folder mapped through
 * `h80DrawerPosition` where one exists.
 *
 * The drill-down state is PASSED IN (not remembered here) so that `key(fridge.id)` in
 * [FridgeView] resets it whenever the fridge changes; a locally remembered id let a stale
 * rack detail outlive a fridge switch.
 */
@Composable
private fun CompactSlotSections(
    sections: List<FixedSection>,
    openSectionId: String?,
    onOpen: (String) -> Unit,
    onBack: () -> Unit,
    fridgeId: String,
    fridgeName: String,
    selectedBoxId: String?,
    onBoxClick: (String) -> Unit,
    onEmptySlotClick: ((FridgeSlotTarget) -> Unit)?,
    onSectionClick: ((String) -> Unit)?,
) {
    val open = sections.firstOrNull { it.id == openSectionId }
    if (open == null) {
        RackRowOverview(
            sections = sections,
            onOpen = { section -> onOpen(section.id) },
        )
    } else {
        RackSlotDetail(
            fridgeId = fridgeId,
            fridgeName = fridgeName,
            section = open,
            onBack = onBack,
            selectedBoxId = selectedBoxId,
            onBoxClick = onBoxClick,
            onEmptySlotClick = onEmptySlotClick,
            onSectionClick = onSectionClick,
        )
    }
}

/**
 * ONE compact row per 架, shared by H80 and LN2.
 *
 * The previous version drew one full-width bar per 格位 — ten bars per rack, most of a screen
 * for information that only said "full / empty". A rack is a ROW of slots, so it is a row.
 *
 * Physical orientation: a chest freezer's 格位 run N -> 1 from left to right, so the squares
 * are rendered in descending slot order (see [h80SlotsDescending]).
 */
@Composable
private fun RackRowOverview(
    sections: List<FixedSection>,
    onOpen: (FixedSection) -> Unit,
) {
    val colors = LocalFreezerColors.current
    val typography = LocalFreezerType.current
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        sections.forEach { section ->
            val used = section.slots.count { it.boxes.isNotEmpty() }
            val percent = section.samplePercent()
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = FreezerMetrics.touchTarget)
                    .clip(FreezerShapes.medium)
                    .background(colors.surface)
                    .border(0.5.dp, colors.border.copy(alpha = 0.45f), FreezerShapes.medium)
                    .clickable(role = Role.Button, onClickLabel = "查看架详情", onClick = { onOpen(section) })
                    .semantics {
                        contentDescription =
                            "${section.name}，$used/${section.slots.size} 格位，占用 $percent%"
                    }
                    .padding(horizontal = 10.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (section.folderColorIndex >= 0) {
                    Box(
                        modifier = Modifier
                            .size(7.dp)
                            .clip(RoundedCornerShape(4.dp))
                            .background(WebColorSemantics.folderPaletteColor(section.folderColorIndex)),
                    )
                }
                // The name yields space first; the squares must never be squeezed.
                Text(
                    text = section.name,
                    style = typography.callout,
                    fontWeight = FontWeight.W600,
                    color = colors.ink,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                Text(
                    text = "$used/${section.slots.size} 格位",
                    style = typography.caption2,
                    color = colors.inkSecondary,
                    maxLines = 1,
                )
                SlotSquares(slots = section.slots)
                Text(
                    text = "$percent%",
                    style = typography.caption2,
                    color = colors.inkSecondary,
                    maxLines = 1,
                )
                CollapseChevron(expanded = false, size = 16.dp)
            }
        }
    }
}

/**
 * The one-row 格位 strip: slot N on the LEFT down to slot 1 on the RIGHT, each square coloured
 * by that container's SAMPLE fill; an empty slot is a light grey outline.
 *
 * The square count comes from the ACTUAL slot count, never a hard-coded 10: LN2 racks may have
 * any `ln2SlotCount` from 1 to 40, and H80 racks any `h80DrawerSlots` value.
 *
 * Square size is fixed (10dp, 8dp on narrow screens) because a squeezed square is unreadable;
 * the rack name gives up width instead.
 */
@Composable
private fun SlotSquares(slots: List<FridgeSlotUi>) {
    val colors = LocalFreezerColors.current
    val narrow = LocalConfiguration.current.screenWidthDp in 1..359
    val square = if (narrow) 8.dp else 10.dp
    Row(horizontalArrangement = Arrangement.spacedBy(3.dp), verticalAlignment = Alignment.CenterVertically) {
        h80SlotsDescending(slots).forEach { slot ->
            val box = slot.box
            Box(
                modifier = Modifier
                    .size(square)
                    .clip(RoundedCornerShape(2.dp))
                    .background(
                        if (box == null) {
                            // cellEmpty IS the app's "no content here" light grey.
                            colors.cellEmpty
                        } else {
                            WebColorSemantics.occupancyColor(box.usedPercent)
                        },
                    )
                    .border(
                        width = 0.8.dp,
                        color = if (box == null) colors.border.copy(alpha = 0.55f) else Color.Transparent,
                        shape = RoundedCornerShape(2.dp),
                    ),
            )
        }
    }
}

/** H80 架详情: three statistics, a summary bar, then a descending 格位 list. */
@Composable
private fun RackSlotDetail(
    fridgeId: String,
    fridgeName: String,
    section: FixedSection,
    onBack: () -> Unit,
    selectedBoxId: String?,
    onBoxClick: (String) -> Unit,
    onEmptySlotClick: ((FridgeSlotTarget) -> Unit)?,
    onSectionClick: ((String) -> Unit)?,
) {
    val colors = LocalFreezerColors.current
    val typography = LocalFreezerType.current
    val usedSlots = section.slots.count { it.boxes.isNotEmpty() }
    val percent = section.samplePercent()
    val usedSamples = section.slots.sumOf { slot -> slot.boxes.sumOf { it.used } }
    val sampleCapacity = section.slots.sumOf { slot -> slot.boxes.sumOf { it.capacity } }
    val freeSlots = section.slots.size - usedSlots
    // System back closes the 架 detail instead of leaving the app.
    BackHandler(enabled = true, onBack = onBack)
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Breadcrumb(
            fridgeName = fridgeName,
            trailing = section.name,
            onBack = onBack,
        )
        // ---- name + statistics
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (section.folderColorIndex >= 0) {
                Box(
                    modifier = Modifier
                        .size(8.dp)
                        .clip(RoundedCornerShape(4.dp))
                        .background(WebColorSemantics.folderPaletteColor(section.folderColorIndex)),
                )
            }
            Column(
                modifier = Modifier
                    .weight(1f)
                    .then(
                        onSectionClick?.let { callback ->
                            Modifier
                                .clickable(role = Role.Button, onClickLabel = "选择架文件夹") {
                                    callback(section.folderId ?: section.id)
                                }
                                .semantics { contentDescription = "选择 ${section.name} 文件夹" }
                        } ?: Modifier,
                    )
                    .heightIn(min = FreezerMetrics.touchTarget),
                verticalArrangement = Arrangement.Center,
            ) {
                Text(
                    text = section.name,
                    style = typography.title3,
                    color = colors.ink,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        H80StatsRow(
            usedSlots = usedSlots,
            slotCount = section.slots.size,
            usedSamples = usedSamples,
            sampleCapacity = sampleCapacity,
            freeSlots = freeSlots,
            percent = percent,
        )
        // ---- 格位分布 heading
        Row(
            modifier = Modifier.fillMaxWidth().padding(top = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = "格位分布 ${section.slots.size} 格",
                style = typography.caption,
                fontWeight = FontWeight.W600,
                color = colors.ink,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = "下方为 1 号",
                style = typography.caption2,
                color = colors.inkTertiary,
            )
        }
        // ---- descending rows: 10 at the top, 1 at the bottom
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            h80SlotsDescending(section.slots).forEach { slot ->
                H80SlotRow(
                    slot = slot,
                    fridgeId = fridgeId,
                    sectionId = section.id,
                    sectionName = section.name,
                    fridgeName = fridgeName,
                    selectedBoxId = selectedBoxId,
                    onBoxClick = onBoxClick,
                    onEmptySlotClick = onEmptySlotClick,
                )
            }
        }
    }
}

/** The three statistics plus the aggregate sample bar. */
@Composable
private fun H80StatsRow(
    usedSlots: Int,
    slotCount: Int,
    usedSamples: Int,
    sampleCapacity: Int,
    freeSlots: Int,
    percent: Int,
) {
    val colors = LocalFreezerColors.current
    val typography = LocalFreezerType.current
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(FreezerShapes.medium)
            .background(colors.surface)
            .padding(10.dp),
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            H80Stat("格位占用", "$usedSlots", "/$slotCount", Modifier.weight(1f))
            H80Stat("样本容量", "$usedSamples", "/$sampleCapacity", Modifier.weight(1f))
            H80Stat("空闲格位", "$freeSlots", "", Modifier.weight(1f))
        }
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 8.dp)
                .height(4.dp)
                .clip(FreezerShapes.pill)
                .background(colors.cellEmpty),
        ) {
            if (percent > 0) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth(percent / 100f)
                        .height(4.dp)
                        .clip(FreezerShapes.pill)
                        .background(WebColorSemantics.occupancyColor(percent)),
                )
            }
        }
    }
}

@Composable
private fun H80Stat(label: String, value: String, suffix: String, modifier: Modifier = Modifier) {
    val typography = LocalFreezerType.current
    val colors = LocalFreezerColors.current
    Column(modifier = modifier) {
        Text(text = label, style = typography.caption2, color = colors.inkTertiary, maxLines = 1)
        Row(verticalAlignment = Alignment.Bottom) {
            Text(
                text = value,
                style = typography.title3,
                fontWeight = FontWeight.W600,
                color = colors.ink,
                maxLines = 1,
            )
            if (suffix.isNotEmpty()) {
                Text(
                    text = suffix,
                    style = typography.caption2,
                    color = colors.inkSecondary,
                    maxLines = 1,
                    modifier = Modifier.padding(bottom = 2.dp),
                )
            }
        }
    }
}

/**
 * One 格位 row: `序号 | 容器名 或 空闲格位 | 占用条 + 百分比 | ›`.
 *
 * The slot number is one-based and zero-padded so 1..10 align in a monospaced column. An
 * occupied row opens the container; an empty row keeps whatever the slot card could do before
 * (select it), so no new write entry point is introduced.
 */
@Composable
private fun H80SlotRow(
    slot: FridgeSlotUi,
    fridgeId: String,
    sectionId: String,
    sectionName: String,
    fridgeName: String,
    selectedBoxId: String?,
    onBoxClick: (String) -> Unit,
    onEmptySlotClick: ((FridgeSlotTarget) -> Unit)?,
) {
    val colors = LocalFreezerColors.current
    val typography = LocalFreezerType.current
    val box = slot.box
    // Label comes from the MODEL index (slot.index + 1), never from the row position. The
    // list is rendered descending, so a position-derived number would print "10" next to the
    // container that actually lives in slot 1 — which is exactly the bug reported for LN2.
    val number = slot.slotLabel()
    val selected = box != null && box.id == selectedBoxId
    val target = FridgeSlotTarget(fridgeId, sectionId, slot.index)
    val rowModifier = Modifier
        .fillMaxWidth()
        .heightIn(min = FreezerMetrics.touchTarget)
        .clip(FreezerShapes.small)
        .background(if (selected) colors.surfaceActive else colors.surface)
        .then(
            when {
                box != null -> Modifier.clickable(role = Role.Button, onClickLabel = "打开容器") {
                    onBoxClick(box.id)
                }
                onEmptySlotClick != null -> Modifier.clickable(
                    role = Role.Button,
                    onClickLabel = "选择空格位",
                ) { onEmptySlotClick(target) }
                else -> Modifier
            },
        )
        .semantics {
            contentDescription = if (box != null) {
                "$fridgeName，$sectionName，第 ${slot.index + 1} 位，${box.name}"
            } else {
                "$fridgeName，$sectionName，第 ${slot.index + 1} 位，空位"
            }
        }
        .padding(horizontal = 8.dp, vertical = 6.dp)
    Row(
        modifier = rowModifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = number,
            style = typography.caption,
            fontWeight = FontWeight.W600,
            color = colors.inkTertiary,
            maxLines = 1,
        )
        Box(
            modifier = Modifier
                .size(width = 3.dp, height = 22.dp)
                .clip(RoundedCornerShape(2.dp))
                .background(
                    if (box == null) colors.cellEmpty else WebColorSemantics.occupancyColor(box.usedPercent),
                ),
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = box?.name ?: "空闲格位",
                style = if (box == null) typography.caption else typography.callout,
                fontWeight = if (box == null) FontWeight.Normal else FontWeight.W600,
                color = if (box == null) colors.inkTertiary else colors.ink,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (box != null) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    OccupancyBar(
                        used = box.used,
                        capacity = box.capacity,
                        width = 40.dp,
                        height = 3.dp,
                        color = WebColorSemantics.occupancyColor(box.usedPercent),
                    )
                    Text(
                        text = "${box.used}/${box.capacity} · ${box.usedPercent}%",
                        style = typography.caption2,
                        color = colors.inkSecondary,
                        maxLines = 1,
                    )
                }
            }
        }
        if (box != null) {
            AppIcon(icon = AppIcons.ChevronRight, contentDescription = null, tint = colors.inkTertiary, size = 16.dp)
        }
    }
}

/** `‹ 返回  fridgeName › trailing` — the visible way back; it must not rely on gestures. */@Composable
private fun Breadcrumb(
    fridgeName: String,
    trailing: String,
    onBack: () -> Unit,
) {
    val colors = LocalFreezerColors.current
    val typography = LocalFreezerType.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = FreezerMetrics.touchTarget)
            .clip(FreezerShapes.medium)
            .background(colors.surface)
            .clickable(role = Role.Button, onClickLabel = "返回冰箱总览", onClick = onBack)
            .semantics { contentDescription = "返回 $fridgeName 总览" }
            .padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        AppIcon(icon = AppIcons.Back, contentDescription = null, tint = colors.accent, size = 20.dp)
        Text(
            text = "返回",
            style = typography.caption,
            color = colors.accent,
            fontWeight = FontWeight.W600,
        )
        Text(text = "·", style = typography.caption, color = colors.inkTertiary)
        Text(
            text = "$fridgeName › $trailing",
            style = typography.caption,
            color = colors.inkSecondary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f).padding(end = 6.dp),
        )
    }
}

/**
 * Low-temperature fridge: 温区 -> 层 -> 抽屉 -> 容器, unchanged in shape.
 *
 * Each zone now carries the deploy-package temperature accent
 * (`getFridgeTemperatureAccent`): a small dot in the header, the `-20°C` text tinted, and a
 * 3dp stripe on the card's leading edge. Deliberately subtle — no full-colour fill.
 *
 * The layer row used to print "第 N 层" twice (title AND subtitle); the subtitle now only
 * repeats the layer number when the folder name does not already carry it, and otherwise
 * reports container count / occupancy.
 */
@Composable
private fun LowtempZones(
    zones: List<FridgeZoneUi>,
    selectedBoxId: String?,
    onBoxClick: (String) -> Unit,
    onSectionClick: ((String) -> Unit)?,
) {
    val dark = LocalFreezerColors.current.isDark
    val typography = LocalFreezerType.current
    val colors = LocalFreezerColors.current
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        zones.forEach { zone ->
            val accent = WebColorSemantics.temperatureAccent(zone.temperatureC, dark)
            SectionCard(
                title = zone.name,
                titleTint = accent,
                dotColor = accent,
                accentStripe = accent,
                subtitle = "${zone.temperatureC}°C · ${zone.layers.size} 层",
                subtitleTint = accent,
                onClick = onSectionClick?.let { callback -> { callback(zone.id) } },
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    zone.layers.forEach { layer ->
                        val boxCount = layer.drawers.sumOf { it.boxes.size }
                        // An EMPTY layer is one compact line. It used to be a full card with a
                        // title, a "本层暂无容器" paragraph and 10dp padding on every side
                        // (~110dp), so a 4℃ zone with three empty layers filled the screen with
                        // nothing. There is no content to expand, so there is nothing to pad.
                        if (layer.drawers.all { it.boxes.isEmpty() }) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 40.dp)
                                    .clip(FreezerShapes.small)
                                    .background(colors.canvas)
                                    .then(
                                        onSectionClick?.let { callback ->
                                            Modifier.clickable(role = Role.Button, onClickLabel = "选择本层文件夹") {
                                                callback(layer.id)
                                            }
                                        } ?: Modifier,
                                    )
                                    .semantics {
                                        contentDescription = "${layer.name}，0 容器，空层"
                                    }
                                    .padding(horizontal = 8.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Text(
                                    text = layer.name,
                                    style = typography.caption,
                                    color = colors.inkSecondary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                                Text(
                                    text = "0 容器",
                                    style = typography.caption2,
                                    color = colors.inkTertiary,
                                    maxLines = 1,
                                )
                            }
                            return@forEach
                        }
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(colors.canvas, FreezerShapes.medium)
                                .padding(10.dp),
                        ) {
                            SectionTitle(
                                title = layer.name,
                                // No duplicated "第 1 层": the title already names the layer.
                                subtitle = "$boxCount 容器",
                                onClick = onSectionClick?.let { callback -> { callback(layer.id) } },
                            )
                            layer.drawers.forEach { drawer ->
                                Column(modifier = Modifier.padding(top = 6.dp)) {
                                    if (layer.drawers.size > 1) {
                                        Text(
                                            text = drawer.name,
                                            style = typography.caption,
                                            color = colors.inkSecondary,
                                            modifier = Modifier.padding(bottom = 5.dp),
                                        )
                                    }
                                    if (drawer.boxes.isEmpty()) {
                                        Text(
                                            text = "本层暂无容器",
                                            style = typography.caption,
                                            color = colors.inkTertiary,
                                            modifier = Modifier.heightIn(min = 32.dp).padding(vertical = 8.dp),
                                        )
                                    } else {
                                        drawer.boxes.chunked(2).forEach { row ->
                                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                                row.forEach { box ->
                                                    FridgeBoxCard(
                                                        box = box,
                                                        compact = true,
                                                        selected = box.id == selectedBoxId,
                                                        onClick = { onBoxClick(box.id) },
                                                        modifier = Modifier.weight(1f).padding(bottom = 6.dp),
                                                    )
                                                }
                                                if (row.size == 1) Spacer(modifier = Modifier.weight(1f))
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SectionCard(
    title: String,
    subtitle: String,
    onClick: (() -> Unit)? = null,
    /** Optional leading colour dot (folder / occupancy / temperature semantics). */
    dotColor: Color? = null,
    /** Optional 2-3dp stripe on the card's leading edge; kept subtle on purpose. */
    accentStripe: Color? = null,
    /** Optional tint for the title text. */
    titleTint: Color? = null,
    /** Optional tint for the subtitle text (used for the zone temperature). */
    subtitleTint: Color? = null,
    content: @Composable () -> Unit,
) {
    val colors = LocalFreezerColors.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(colors.surface, FreezerShapes.large)
            .border(0.5.dp, colors.border.copy(alpha = 0.45f), FreezerShapes.large)
            .clip(FreezerShapes.large)
            // Intrinsic height bounds the row so the leading stripe can fillMaxHeight()
            // without asking for an infinite constraint inside the parent scroll.
            .height(IntrinsicSize.Min),
    ) {
        if (accentStripe != null) {
            Box(
                modifier = Modifier
                    .width(3.dp)
                    .heightIn(min = 48.dp)
                    .fillMaxHeight()
                    .background(accentStripe.copy(alpha = 0.75f)),
            )
        }
        Column(modifier = Modifier.weight(1f).padding(12.dp)) {
            SectionTitle(
                title = title,
                subtitle = subtitle,
                onClick = onClick,
                dotColor = dotColor,
                titleTint = titleTint,
                subtitleTint = subtitleTint,
            )
            content()
        }
    }
}

@Composable
private fun SectionTitle(
    title: String,
    subtitle: String,
    onClick: (() -> Unit)? = null,
    dotColor: Color? = null,
    titleTint: Color? = null,
    subtitleTint: Color? = null,
) {
    val colors = LocalFreezerColors.current
    val typography = LocalFreezerType.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = if (onClick != null) FreezerMetrics.touchTarget else 32.dp)
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (dotColor != null) {
            Box(
                modifier = Modifier
                    .size(8.dp)
                    .clip(RoundedCornerShape(4.dp))
                    .background(dotColor),
            )
        }
        Text(
            text = title,
            style = typography.headline,
            color = titleTint ?: colors.ink,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        Text(
            text = subtitle,
            style = typography.caption,
            color = subtitleTint ?: colors.inkSecondary,
            maxLines = 1,
        )
    }
}

@Composable
private fun UnmappedBoxes(
    boxes: List<FridgeBoxUi>,
    selectedBoxId: String?,
    onBoxClick: (String) -> Unit,
) {
    SectionCard(title = "未定位容器", subtitle = "${boxes.size} 个") {
        Text(
            text = "这些容器仍保留在数据中，但当前结构无法为其分配位置。",
            style = LocalFreezerType.current.caption,
            color = LocalFreezerColors.current.warning,
            modifier = Modifier.padding(bottom = 8.dp),
        )
        boxes.chunked(2).forEach { row ->
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                row.forEach { box ->
                    FridgeBoxCard(
                        box = box,
                        compact = true,
                        selected = box.id == selectedBoxId,
                        onClick = { onBoxClick(box.id) },
                        modifier = Modifier.weight(1f).padding(bottom = 6.dp),
                    )
                }
                if (row.size == 1) Spacer(modifier = Modifier.weight(1f))
            }
        }
    }
}

private fun FridgeLayout.isEmpty(): Boolean = when (this) {
    is FridgeLayout.Shelves -> shelves.isEmpty()
    is FridgeLayout.Drawers -> drawers.isEmpty()
    is FridgeLayout.Zones -> zones.isEmpty()
    is FridgeLayout.Racks -> racks.isEmpty()
}
