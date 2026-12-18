package com.freezer.mobile.ui.component.fridge

import kotlin.math.roundToInt

/**
 * Storage specifications supported by deploy-package/freezer-mobile.html.
 *
 * These are display models only. The adapter must use the server's explicit
 * fridgeSpec and physical-position fields; this UI never guesses a location from
 * a folder's name or changes a box's folderId.
 */
enum class FridgeSpec(val serverValue: String, val label: String, val defaultTemperatureC: Int) {
    M80("m80", "超低温冰箱", -80),
    H80("h80", "卧式超低温冰箱", -80),
    LOWTEMP("lowtemp", "低温冰箱", -20),
    LN2("ln2", "液氮罐", -196);

    companion object {
        /** m40/m20/c4 are legacy low-temperature specifications, not new layouts. */
        fun fromServer(value: String?): FridgeSpec? = when (value?.trim()?.lowercase()) {
            "m80" -> M80
            "h80" -> H80
            "lowtemp", "m40", "m20", "c4" -> LOWTEMP
            "ln2" -> LN2
            else -> null
        }
    }
}

/** A box card. Occupancy is sample occupancy, not the number of physical slots. */
data class FridgeBoxUi(
    val id: String,
    val name: String,
    val used: Int,
    val capacity: Int,
    val accessible: Boolean = true,
    /**
     * Full folder path from the root down to the folder holding this container, e.g.
     * ["默认位置", "冷冻区", "第 1 层"]. Shown on the card so a container is locatable in
     * the real tree, not just inside this visualisation. Empty when unknown.
     */
    val folderPath: List<String> = emptyList(),
) {
    val usedPercent: Int
        get() = if (capacity <= 0) 0 else ((used.coerceAtLeast(0) * 100f) / capacity).roundToInt().coerceIn(0, 100)
}

/** Zero-based physical position, matching h80Position/ln2Position on the server. */
data class FridgeSlotUi(
    val index: Int,
    /** M80 legacy layouts can contain multiple boxes at one physical position. */
    val boxes: List<FridgeBoxUi> = emptyList(),
) {
    constructor(index: Int, box: FridgeBoxUi?) : this(index, listOfNotNull(box))

    val box: FridgeBoxUi? get() = boxes.firstOrNull()

    /**
     * The one-based number a user reads for this slot: `index + 1`.
     *
     * Derived from the MODEL index, never from a row/column position. Renderers that show
     * slots in descending order must label with this, otherwise the printed number tracks the
     * display position and contradicts the physical slot the container actually sits in.
     */
    val slotNumber: Int get() = index + 1

    /** [slotNumber] zero-padded to two digits so "01".."10" align in a column. */
    fun slotLabel(width: Int = 2): String = slotNumber.toString().padStart(width, '0')
}

/**
 * One M80 架 (rack) — or one LN2 single-column rack.
 *
 * The nesting mirrors deploy-package `buildFridgeStructure()`:
 * 冰箱 -> 层 ([FridgeShelfUi]) -> 架 (this) -> 抽屉 -> 容器.
 *
 * [slots] are the rack's DRAWERS, zero-based, exactly the `drawerIndex` used by
 * `rackPosition`. They are NOT containers: a drawer may hold several containers, which is
 * why each slot carries a box list ([FridgeSlotUi.boxes]) rather than a single box.
 * [boxesPerDrawer] is the configured drawer capacity (`rackDrawerBoxCount`); when it is 1
 * the rack runs in deploy-package "direct box mode" ([directBoxMode]) and each drawer is one
 * container slot.
 *
 * M80 drawers are laid out column-major and different columns may have different heights;
 * [drawerColCounts] holds the drawer count per column and [rows]/[cols] describe that grid.
 */
data class FridgeRackUi(
    val id: String,
    val name: String,
    val slots: List<FridgeSlotUi>,
    val rows: Int = slots.size,
    val cols: Int = 1,
    /** One-based 层 this rack hangs under; 0 = hangs directly under the fridge. */
    val tierIndex: Int = 0,
    /** Containers per drawer (`rackDrawerBoxCount`); 1 means one container per drawer. */
    val boxesPerDrawer: Int = 1,
    /** Drawers per grid column, left to right (`rackDrawerColCounts`). */
    val drawerColCounts: List<Int> = emptyList(),
    /** True when every drawer holds exactly one container (`m80ReferenceIsDirectBoxRack`). */
    val directBoxMode: Boolean = false,
    /**
     * Drawer index -> name of the folder mapped to that drawer (`rackPosition`), e.g. `1B2`.
     * deploy-package shows this name on the drawer face; a drawer with no mapped folder has
     * no entry and shows only its grid label.
     */
    val drawerFolderNames: Map<Int, String> = emptyMap(),
) {
    /** Number of physical drawers in this rack. */
    val drawerCount: Int get() = slots.size

    /** Containers currently placed anywhere in this rack. */
    val boxCount: Int get() = slots.sumOf { it.boxes.size }

    /**
     * Total container capacity: [drawerCount] drawers of [boxesPerDrawer] containers.
     *
     * This is a SLOT count ("how many containers fit"), NOT a fill level. Occupancy
     * percentages must use [usedSamples]/[sampleCapacity] instead — deploy-package's
     * `m80ReferenceRackFolderStats` divides SAMPLES by SAMPLE capacity, so a rack holding 4
     * containers of 81 vials each that are 28% full is 28% occupied, not 100%.
     */
    val capacity: Int get() = drawerCount * boxesPerDrawer.coerceAtLeast(1)

    /** Samples inside this rack's containers (`sum(box.used)`). */
    val usedSamples: Int get() = slots.sumOf { slot -> slot.boxes.sumOf { it.used } }

    /** Sample capacity of this rack's containers (`sum(box.capacity)`). */
    val sampleCapacity: Int get() = slots.sumOf { slot -> slot.boxes.sumOf { it.capacity } }

    /** Sample occupancy percent; the ONE percentage a user should see for this rack. */
    val samplePercent: Int

        get() = if (sampleCapacity <= 0) 0 else ((usedSamples * 100f) / sampleCapacity).roundToInt().coerceIn(0, 100)

    /**
     * deploy-package `drawerLabelOf(index)`: the grid label of a drawer, e.g. `"1-1"`,
     * `"1-2"`, `"2-1"`. Falls back to the plain one-based index when the rack has no
     * per-column drawer counts.
     */
    fun drawerLabel(index: Int): String {
        if (drawerColCounts.isEmpty()) return (index + 1).toString()
        var offset = 0
        drawerColCounts.forEachIndexed { column, count ->
            val size = count.coerceAtLeast(1)
            if (index < offset + size) return "${column + 1}-${index - offset + 1}"
            offset += size
        }
        return (index + 1).toString()
    }

    /**
     * Drawer indices grouped by grid column, in deploy-package column-major order.
     *
     * When [drawerColCounts] is absent (LN2 racks and previews) the indices are chunked
     * evenly across [cols] so the visualisation stays a grid instead of one tall column.
     */
    fun drawerColumns(): List<List<Int>> {
        if (drawerColCounts.isNotEmpty()) {
            var offset = 0
            return drawerColCounts.map { count ->
                val size = count.coerceAtLeast(1)
                val column = (offset until offset + size).toList()
                offset += size
                column
            }
        }
        if (slots.isEmpty()) return emptyList()
        val columnCount = cols.coerceAtLeast(1)
        val perColumn = ((slots.size + columnCount - 1) / columnCount).coerceAtLeast(1)
        return slots.indices.toList().chunked(perColumn)
    }
}

/** One M80 层 (tier): the collapsible level that holds the racks. */
data class FridgeShelfUi(
    val id: String,
    val name: String,
    val racks: List<FridgeRackUi>,
    /** One-based 层 index from the server (`tierIndex`); 0 when unset. */
    val tierIndex: Int = 0,
) {
    /** Samples inside every rack of this 层. */
    val usedSamples: Int get() = racks.sumOf { it.usedSamples }

    /** Sample capacity of every rack of this 层. */
    val sampleCapacity: Int get() = racks.sumOf { it.sampleCapacity }

    /** Sample occupancy percent of this 层 (never container/slot occupancy). */
    val samplePercent: Int
        get() = if (sampleCapacity <= 0) 0 else ((usedSamples * 100f) / sampleCapacity).roundToInt().coerceIn(0, 100)
}

/**
 * One H80 架 (one drawer of the chest freezer; deploy-package labels this level 架, and
 * its settings panel reads `＋ 添加架` / `总格位`) with its real, fixed 格位 ([slots]).
 */
data class FridgeDrawerUi(
    val id: String,
    val name: String,
    val slots: List<FridgeSlotUi>,
    val folderId: String? = null,
    /**
     * Position of the mapped folder's ROOT ancestor among the root folders, or -1 when no
     * folder is mapped. Lets the card show the deploy-package folder colour dot without
     * loading the folder tree into this read-only view.
     */
    val folderColorIndex: Int = -1,
)

/**
 * Display order for H80 (卧式) / LN2 slots: strictly DESCENDING physical slot index.
 *
 * A chest freezer's 格位 run N -> 1 from left to right as the user faces it, so the overview
 * strip reads left-to-right as N..1 and the detail list runs top-to-bottom as N..1.
 *
 * This sorts BY [FridgeSlotUi.index] rather than calling `reversed()`. Reversing silently
 * assumed the caller's list was already ascending; if it is not, the nth rendered row stops
 * matching the nth slot and the printed number contradicts the square position. Sorting on the
 * index makes the invariant explicit: the FIRST element is always the highest slot number and
 * the LAST is always slot 1. The label itself is still derived from the model index
 * ([FridgeSlotUi.slotNumber]), never from the row/column position.
 *
 * This lives in the presentation layer on purpose: the mapper keeps the server's ascending
 * 0..N-1 order, and reversing a UI orientation must never change the data model's meaning
 * (slot indices are the `h80Position.slotIndex` / `ln2Position.slotIndex` the server stores).
 */
fun h80SlotsDescending(slots: List<FridgeSlotUi>): List<FridgeSlotUi> =
    slots.sortedByDescending { it.index }

// ---------------------------------------------------------------- weighted grid

/**
 * One slot inside a [RackColumn].
 *
 * [heightWeight] is reserved for genuinely taller/shorter physical slots; every slot in the
 * current data set is 1f, so all cells in a column are equal height.
 */
data class RackSlot(
    val id: String,
    val heightWeight: Float = 1f,
)

/**
 * One physical column of a rack, for the Column-Weighted Grid.
 *
 * Columns are EQUAL WIDTH ([widthWeight] reserved for a future asymmetric rack) but hold
 * DIFFERENT NUMBERS of slots. Within a column every slot is the same height, and all columns
 * start and end on the same y — the rack body's top and bottom align across the grid.
 */
data class RackColumn(
    val id: String,
    val widthWeight: Float = 1f,
    val slots: List<RackSlot>,
)

/**
 * Geometry of one cell in a Column-Weighted Grid.
 *
 * Given body height [bodyHeight] and vertical gap [gapY], column `i` with `N_i` slots uses
 *
 * ```
 * h_i = (H - (N_i - 1) * Gy) / N_i
 * y_ij = j * (h_i + Gy)
 * ```
 *
 * so `N_i * h_i + (N_i - 1) * Gy == H` holds exactly for EVERY column: a 5-slot column gets
 * short cells and a 3-slot column gets tall ones, and both fill the same body height. That is
 * the property a flat per-row grid cannot express.
 *
 * Returns null when the geometry is impossible or nonsensical, so the caller can fall back to
 * a plain grid instead of rendering a negative height.
 */
fun rackColumnCellHeight(bodyHeight: Float, slotCount: Int, gapY: Float): Float? {
    if (slotCount < 1) return null
    if (bodyHeight <= 0f) return null
    if (gapY < 0f) return null
    val gaps = (slotCount - 1) * gapY
    val usable = bodyHeight - gaps
    if (usable <= 0f) return null
    return usable / slotCount
}

/**
 * Minimum body height a Column-Weighted Grid needs for [columnRows] to stay usable.
 *
 * Returns null when any column is empty ([columnRows] must all be ≥ 1) — a rack with a
 * zero-slot column is malformed data, and the caller degrades rather than crashing.
 */
fun weightedGridBodyHeight(columnRows: List<Int>, minSlot: Float, gapY: Float): Float? {
    if (columnRows.isEmpty()) return null
    if (columnRows.any { it < 1 }) return null
    val tallest = columnRows.max()
    return minSlot * tallest + gapY * (tallest - 1)
}

/**
 * Builds the weighted grid description for an M80 rack's drawers.
 *
 * `columnRows` comes from `rackDrawerColCounts`, so [3,5,5,5] yields 4 equal-width columns of
 * 3/5/5/5 drawers. A single-column rack (LN2 / H80) is just `listOf(N)`.
 */
fun rackColumns(columnRows: List<Int>, idPrefix: String): List<RackColumn> =
    columnRows.mapIndexed { column, rows ->
        RackColumn(
            id = "$idPrefix::col-$column",
            slots = List(rows) { row -> RackSlot("$idPrefix::col-$column::slot-$row") },
        )
    }

/** A low-temperature drawer. Its boxes are ordered; it has no fabricated empty slots. */data class FridgeTrayUi(
    val id: String,
    val name: String,
    val boxes: List<FridgeBoxUi>,
)

data class FridgeLayerUi(
    val id: String,
    val name: String,
    val tierIndex: Int,
    val drawers: List<FridgeTrayUi>,
)

data class FridgeZoneUi(
    val id: String,
    val name: String,
    val temperatureC: Int,
    val layers: List<FridgeLayerUi>,
)

/** Exactly one physical representation per fridge; no drawer/rack impersonation. */
sealed interface FridgeLayout {
    data class Shelves(val shelves: List<FridgeShelfUi>) : FridgeLayout
    data class Drawers(val drawers: List<FridgeDrawerUi>) : FridgeLayout
    data class Zones(val zones: List<FridgeZoneUi>) : FridgeLayout
    data class Racks(val racks: List<FridgeRackUi>) : FridgeLayout
}

/** Complete, UI-ready snapshot. No repository, server, or Room dependency. */
data class FridgeUi(
    val id: String,
    val name: String,
    val spec: FridgeSpec,
    val layout: FridgeLayout,
    val temperatureC: Int = spec.defaultTemperatureC,
    val unmappedBoxes: List<FridgeBoxUi> = emptyList(),
    /**
     * How many 层 the fridge HAS (`tierCount` on the fridge folder), not how many the mapping
     * produced.
     *
     * A 立式 -80 with four physical tiers only gets tier FOLDERS for the tiers that hold
     * something, so the overview used to show three bands for a four-tier freezer and the user
     * could not tell whether a tier was empty or absent. The overview pads the list up to this
     * number with empty bands. 0 = unknown (no padding).
     */
    val tierCount: Int = 0,
)

/** Target for an empty H80/LN2 slot. slotIndex is deliberately zero-based. */
data class FridgeSlotTarget(
    val fridgeId: String,
    val sectionId: String,
    val slotIndex: Int,
)

data class FridgeSummary(
    val boxCount: Int,
    val usedSamples: Int,
    val sampleCapacity: Int,
    val usedSlots: Int,
    val slotCount: Int,
)

fun FridgeUi.summary(): FridgeSummary {
    val boxes = ArrayList<FridgeBoxUi>()
    var usedSlots = 0
    var slotCount = 0
    fun addSlot(slot: FridgeSlotUi) {
        slotCount += 1
        boxes += slot.boxes
        if (slot.boxes.isNotEmpty()) usedSlots += 1
    }
    when (val value = layout) {
        is FridgeLayout.Shelves -> value.shelves.forEach { shelf ->
            shelf.racks.forEach { rack -> rack.slots.forEach(::addSlot) }
        }
        is FridgeLayout.Drawers -> value.drawers.forEach { drawer -> drawer.slots.forEach(::addSlot) }
        is FridgeLayout.Racks -> value.racks.forEach { rack -> rack.slots.forEach(::addSlot) }
        is FridgeLayout.Zones -> value.zones.forEach { zone ->
            zone.layers.forEach { layer -> layer.drawers.forEach { drawer -> boxes += drawer.boxes } }
        }
    }
    boxes += unmappedBoxes
    return FridgeSummary(
        boxCount = boxes.size,
        usedSamples = boxes.sumOf { it.used.coerceAtLeast(0) },
        sampleCapacity = boxes.sumOf { it.capacity.coerceAtLeast(0) },
        usedSlots = usedSlots,
        slotCount = slotCount,
    )
}

internal fun FridgeSpec.supports(layout: FridgeLayout): Boolean = when (this) {
    FridgeSpec.M80 -> layout is FridgeLayout.Shelves
    FridgeSpec.H80 -> layout is FridgeLayout.Drawers
    FridgeSpec.LOWTEMP -> layout is FridgeLayout.Zones
    FridgeSpec.LN2 -> layout is FridgeLayout.Racks
}
