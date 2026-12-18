package com.freezer.mobile.ui.component.fridge

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The cached fridge structure must not lie about sample counts.
 *
 * `FridgeCacheCodec` strips `vials` (the samples already live in Room), so a cold start built
 * from the cache has every box at `0/capacity`. [withBoxCounts] copies the Room numbers back
 * on; without it the first frame of an offline start reports an empty library.
 */
class FridgeCountsTest {

    private fun box(id: String, used: Int, capacity: Int) =
        FridgeBoxUi(id = id, name = id.uppercase(), used = used, capacity = capacity)

    private fun slot(index: Int, box: FridgeBoxUi?) = FridgeSlotUi(index = index, box = box)

    private fun fridge(layout: FridgeLayout) = FridgeUi(
        id = "f1",
        name = "液氮",
        spec = FridgeSpec.LN2,
        layout = layout,
    )

    @Test
    fun `counts are applied through every layout branch`() {
        val counts = mapOf(
            "a" to BoxCounts(used = 63, capacity = 100),
            "b" to BoxCounts(used = 7, capacity = 9),
            "c" to BoxCounts(used = 1, capacity = 4),
            "d" to BoxCounts(used = 0, capacity = 16),
        )

        val shelves = fridge(
            FridgeLayout.Shelves(
                listOf(
                    FridgeShelfUi(
                        id = "s",
                        name = "第一层",
                        racks = listOf(
                            FridgeRackUi(
                                id = "r",
                                name = "R",
                                slots = listOf(slot(0, box("a", 0, 100)), slot(1, null)),
                            ),
                        ),
                    ),
                ),
            ),
        ).withBoxCounts(counts)
        val shelfBox = ((shelves.layout as FridgeLayout.Shelves).shelves[0].racks[0].slots[0].box!!)
        assertEquals(63, shelfBox.used)
        assertEquals(100, shelfBox.capacity)

        val drawers = fridge(
            FridgeLayout.Drawers(
                listOf(FridgeDrawerUi(id = "d", name = "抽屉", slots = listOf(slot(0, box("b", 0, 9))))),
            ),
        ).withBoxCounts(counts)
        val drawerBox = ((drawers.layout as FridgeLayout.Drawers).drawers[0].slots[0].box!!)
        assertEquals(7, drawerBox.used)

        val racks = fridge(
            FridgeLayout.Racks(
                listOf(FridgeRackUi(id = "r", name = "R", slots = listOf(slot(0, box("c", 0, 4))))),
            ),
        ).withBoxCounts(counts)
        val rackBox = ((racks.layout as FridgeLayout.Racks).racks[0].slots[0].box!!)
        assertEquals(1, rackBox.used)

        val zones = fridge(
            FridgeLayout.Zones(
                listOf(
                    FridgeZoneUi(
                        id = "z",
                        name = "区",
                        temperatureC = -80,
                        layers = listOf(
                            FridgeLayerUi(
                                id = "l",
                                name = "层",
                                tierIndex = 1,
                                drawers = listOf(
                                    FridgeTrayUi(id = "dd", name = "抽屉", boxes = listOf(box("d", 9, 16))),
                                ),
                            ),
                        ),
                    ),
                ),
            ),
        ).withBoxCounts(counts)
        val zoneBox = (
            (zones.layout as FridgeLayout.Zones).zones[0].layers[0].drawers[0].boxes[0]
            )
        assertEquals(0, zoneBox.used)
        assertEquals(16, zoneBox.capacity)
    }

    @Test
    fun `unmapped boxes get their counts too`() {
        val value = fridge(FridgeLayout.Racks(emptyList())).copy(
            unmappedBoxes = listOf(box("a", 0, 100), box("zz", 0, 5)),
        ).withBoxCounts(mapOf("a" to BoxCounts(63, 100)))
        assertEquals(63, value.unmappedBoxes[0].used)
        // A box the snapshot does not know about keeps whatever the mapper produced.
        assertEquals(0, value.unmappedBoxes[1].used)
        assertEquals(5, value.unmappedBoxes[1].capacity)
    }

    @Test
    fun `an empty snapshot leaves the structure untouched`() {
        val original = fridge(
            FridgeLayout.Racks(
                listOf(FridgeRackUi(id = "r", name = "R", slots = listOf(slot(0, box("a", 3, 4))))),
            ),
        )
        assertEquals(original, original.withBoxCounts(emptyMap()))
    }
}
