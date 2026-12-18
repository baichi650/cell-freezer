package com.freezer.mobile.ui.component.fridge

/**
 * Re-stamps sample counts onto a cached fridge structure.
 *
 * The local fridge cache (see `FridgeCacheCodec`) deliberately drops every box's `vials`: the
 * samples already live in Room and the structure is what has to paint instantly. The visible
 * consequence was a cached first frame that said `0/100 · 0%` for every container while the
 * header still showed the real totals - a workspace that looked empty until the network landed,
 * and looked WRONG forever when it did not.
 *
 * Room keeps the authoritative per-box counts (`BoxEntity.sampleCount` / `capacity`), so this
 * pass copies them onto the structure. It is a pure function of its two inputs: no repository,
 * no clock, no I/O.
 */
fun FridgeUi.withBoxCounts(counts: Map<String, BoxCounts>): FridgeUi {
    if (counts.isEmpty()) return this
    fun box(value: FridgeBoxUi): FridgeBoxUi {
        val count = counts[value.id] ?: return value
        return value.copy(used = count.used, capacity = count.capacity)
    }

    fun slot(value: FridgeSlotUi): FridgeSlotUi = value.copy(boxes = value.boxes.map(::box))
    fun rack(value: FridgeRackUi): FridgeRackUi = value.copy(slots = value.slots.map(::slot))
    fun shelf(value: FridgeShelfUi): FridgeShelfUi = value.copy(racks = value.racks.map(::rack))
    fun drawer(value: FridgeDrawerUi): FridgeDrawerUi = value.copy(slots = value.slots.map(::slot))
    fun tray(value: FridgeTrayUi): FridgeTrayUi = value.copy(boxes = value.boxes.map(::box))
    fun layer(value: FridgeLayerUi): FridgeLayerUi = value.copy(drawers = value.drawers.map(::tray))
    fun zone(value: FridgeZoneUi): FridgeZoneUi = value.copy(layers = value.layers.map(::layer))

    val restamped = when (val value = layout) {
        is FridgeLayout.Shelves -> FridgeLayout.Shelves(value.shelves.map(::shelf))
        is FridgeLayout.Drawers -> FridgeLayout.Drawers(value.drawers.map(::drawer))
        is FridgeLayout.Racks -> FridgeLayout.Racks(value.racks.map(::rack))
        is FridgeLayout.Zones -> FridgeLayout.Zones(value.zones.map(::zone))
    }
    return copy(layout = restamped, unmappedBoxes = unmappedBoxes.map(::box))
}

/** The two numbers a fridge card shows, taken from the Room snapshot. */
data class BoxCounts(val used: Int, val capacity: Int)
