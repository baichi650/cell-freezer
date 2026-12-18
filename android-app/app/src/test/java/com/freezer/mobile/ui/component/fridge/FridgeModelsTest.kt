package com.freezer.mobile.ui.component.fridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FridgeModelsTest {
    private fun box(id: String, used: Int, capacity: Int = 100) =
        FridgeBoxUi(id, id, used, capacity)

    @Test
    fun `spec mapping keeps legacy lowtemp values and rejects unknown values`() {
        assertEquals(FridgeSpec.M80, FridgeSpec.fromServer("m80"))
        assertEquals(FridgeSpec.H80, FridgeSpec.fromServer(" H80 "))
        assertEquals(FridgeSpec.LOWTEMP, FridgeSpec.fromServer("lowtemp"))
        assertEquals(FridgeSpec.LOWTEMP, FridgeSpec.fromServer("m40"))
        assertEquals(FridgeSpec.LOWTEMP, FridgeSpec.fromServer("m20"))
        assertEquals(FridgeSpec.LOWTEMP, FridgeSpec.fromServer("c4"))
        assertEquals(FridgeSpec.LN2, FridgeSpec.fromServer("ln2"))
        assertNull(FridgeSpec.fromServer(null))
        assertNull(FridgeSpec.fromServer("mystery"))
    }

    @Test
    fun `temperature follows the storage specification`() {
        assertEquals(-80, FridgeSpec.M80.defaultTemperatureC)
        assertEquals(-80, FridgeSpec.H80.defaultTemperatureC)
        assertEquals(-196, FridgeSpec.LN2.defaultTemperatureC)
        assertEquals(-20, FridgeSpec.LOWTEMP.defaultTemperatureC)
    }

    @Test
    fun `box occupancy rounds and clamps without changing raw counts`() {
        assertEquals(33, box("a", 1, 3).usedPercent)
        assertEquals(67, box("b", 2, 3).usedPercent)
        assertEquals(100, box("c", 120, 100).usedPercent)
        assertEquals(0, box("d", 10, 0).usedPercent)
    }

    @Test
    fun `ln2 summary counts physical slots separately from sample occupancy`() {
        val fridge = FridgeUi(
            id = "ln2",
            name = "液氮罐",
            spec = FridgeSpec.LN2,
            layout = FridgeLayout.Racks(listOf(
                FridgeRackUi("rack-a", "A", slots = listOf(
                    FridgeSlotUi(0, box("box-a", 20)),
                    FridgeSlotUi(1),
                )),
                FridgeRackUi("rack-b", "B", slots = listOf(
                    FridgeSlotUi(0),
                    FridgeSlotUi(1, box("box-b", 70)),
                )),
            )),
            unmappedBoxes = listOf(box("pending", 10, 50)),
        )
        val summary = fridge.summary()
        assertEquals(3, summary.boxCount)
        assertEquals(100, summary.usedSamples)
        assertEquals(250, summary.sampleCapacity)
        assertEquals(2, summary.usedSlots)
        assertEquals(4, summary.slotCount)
    }

    @Test
    fun `lowtemp summary never invents physical slot counts`() {
        val fridge = FridgeUi(
            id = "lowtemp",
            name = "低温",
            spec = FridgeSpec.LOWTEMP,
            layout = FridgeLayout.Zones(listOf(
                FridgeZoneUi("zone", "冷冻", -20, listOf(
                    FridgeLayerUi("layer", "1", 1, listOf(
                        FridgeTrayUi("left", "左侧", listOf(box("a", 10), box("b", 20))),
                        FridgeTrayUi("right", "右侧", listOf(box("c", 30))),
                    )),
                )),
            )),
        )
        val summary = fridge.summary()
        assertEquals(3, summary.boxCount)
        assertEquals(60, summary.usedSamples)
        assertEquals(300, summary.sampleCapacity)
        assertEquals(0, summary.usedSlots)
        assertEquals(0, summary.slotCount)
    }

    @Test
    fun `empty slot target preserves zero based server index`() {
        val target = FridgeSlotTarget("fridge", "rack", 0)
        assertEquals("fridge", target.fridgeId)
        assertEquals("rack", target.sectionId)
        assertEquals(0, target.slotIndex)
    }

    @Test
    fun `each specification accepts only its own physical representation`() {
        assertEquals(true, FridgeSpec.M80.supports(FridgeLayout.Shelves(emptyList())))
        assertEquals(true, FridgeSpec.H80.supports(FridgeLayout.Drawers(emptyList())))
        assertEquals(true, FridgeSpec.LOWTEMP.supports(FridgeLayout.Zones(emptyList())))
        assertEquals(true, FridgeSpec.LN2.supports(FridgeLayout.Racks(emptyList())))
        assertEquals(false, FridgeSpec.LN2.supports(FridgeLayout.Drawers(emptyList())))
        assertEquals(false, FridgeSpec.H80.supports(FridgeLayout.Racks(emptyList())))
    }

    // ------------------------------------------------------------ rack drawers

    private fun rack(colCounts: List<Int>, boxesPerDrawer: Int = 1): FridgeRackUi {
        val drawers = colCounts.sum()
        return FridgeRackUi(
            id = "rack",
            name = "架",
            slots = List(drawers) { FridgeSlotUi(it) },
            rows = colCounts.maxOrNull() ?: 1,
            cols = colCounts.size.coerceAtLeast(1),
            boxesPerDrawer = boxesPerDrawer,
            drawerColCounts = colCounts,
        )
    }

    @Test
    fun `drawer labels are column-major like deploy package`() {
        assertEquals(listOf("1-1", "1-2", "2-1", "3-1", "3-2", "3-3"), run {
            val r = rack(listOf(2, 1, 3))
            (0 until 6).map(r::drawerLabel)
        })
        // Out-of-range indices fall back to the plain one-based index instead of crashing.
        assertEquals("7", rack(listOf(2, 1, 3)).drawerLabel(6))
        // A rack without per-column counts (LN2, previews) labels by plain index.
        assertEquals("1", rack(emptyList()).drawerLabel(0))    }

    @Test
    fun `drawer columns follow the configured counts and chunk as a fallback`() {
        assertEquals(listOf(listOf(0, 1), listOf(2), listOf(3, 4, 5)), rack(listOf(2, 1, 3)).drawerColumns())
        // No counts: chunk evenly across the declared column count.
        val fallback = FridgeRackUi("r", "r", slots = List(6) { FridgeSlotUi(it) }, rows = 3, cols = 2)
        assertEquals(listOf(listOf(0, 1, 2), listOf(3, 4, 5)), fallback.drawerColumns())
    }

    @Test
    fun `rack capacity multiplies drawers by containers per drawer`() {
        val r = FridgeRackUi(
            id = "rack",
            name = "架",
            slots = listOf(
                FridgeSlotUi(0, listOf(box("a", 1), box("b", 2))),
                FridgeSlotUi(1),
            ),
            boxesPerDrawer = 2,
            drawerColCounts = listOf(2),
        )
        assertEquals(2, r.drawerCount)
        assertEquals(2, r.boxCount)
        assertEquals(4, r.capacity)
    }

    @Test
    fun `shelf carries its tier index with a compiling default`() {
        val shelf = FridgeShelfUi(id = "t1", name = "第 1 层", racks = emptyList(), tierIndex = 1)
        assertEquals(1, shelf.tierIndex)
        assertEquals(0, FridgeShelfUi("t", "t", emptyList()).tierIndex)
    }

    @Test
    fun `h80 rack keeps its mapped folder identity`() {
        val drawer = FridgeDrawerUi(
            id = "f::drawer-0",
            name = "架 1",
            slots = listOf(FridgeSlotUi(0, box("a", 1))),
            folderId = "folder-1",
            folderColorIndex = 3,
        )
        assertEquals("folder-1", drawer.folderId)
        assertEquals(3, drawer.folderColorIndex)
        // Defaults keep older call sites compiling.
        assertEquals(-1, FridgeDrawerUi("id", "name", emptyList()).folderColorIndex)
    }

    // ------------------------------------------------------ sample occupancy

    /** 4 containers of 81 vials, 90 samples total: 28%, NOT 100% of 4 slots. */
    private fun seedRack() = FridgeRackUi(
        id = "rack",
        name = "架 1-1",
        slots = listOf(
            FridgeSlotUi(0, listOf(FridgeBoxUi("a", "a", 9, 81), FridgeBoxUi("b", "b", 18, 81))),
            FridgeSlotUi(1, listOf(FridgeBoxUi("c", "c", 27, 81), FridgeBoxUi("d", "d", 36, 81))),
        ),
        boxesPerDrawer = 2,
        drawerColCounts = listOf(1, 1),
    )

    @Test
    fun `rack occupancy is samples over sample capacity not containers over slots`() {
        val rack = seedRack()
        assertEquals(4, rack.boxCount)
        assertEquals(4, rack.capacity)
        assertEquals(90, rack.usedSamples)
        assertEquals(324, rack.sampleCapacity)
        // The reported bug: 4/4 containers read as 100% while the rack is 28% full.
        assertEquals(28, rack.samplePercent)
        assertNotEquals(100, rack.samplePercent)
    }

    @Test
    fun `shelf occupancy aggregates its racks in sample terms`() {
        val shelf = FridgeShelfUi("t1", "第 1 层", listOf(seedRack(), seedRack()), tierIndex = 1)
        assertEquals(180, shelf.usedSamples)
        assertEquals(648, shelf.sampleCapacity)
        assertEquals(28, shelf.samplePercent)
    }

    @Test
    fun `an empty rack is zero percent rather than dividing by zero`() {
        val empty = FridgeRackUi("r", "r", listOf(FridgeSlotUi(0), FridgeSlotUi(1)))
        assertEquals(0, empty.samplePercent)
        assertEquals(0, FridgeShelfUi("t", "t", listOf(empty)).samplePercent)
        // A rack with containers that are all empty is also 0%, not "full of boxes".
        val blank = FridgeRackUi("r2", "r2", listOf(FridgeSlotUi(0, FridgeBoxUi("b", "b", 0, 81))))
        assertEquals(0, blank.samplePercent)
    }

    // ------------------------------------------------------ H80 slot order

    @Test
    fun `h80 slots read right to left so the overview square order is descending`() {
        // A chest freezer's 格位 run 10 -> 1 left to right. The mapper keeps ascending 0..N-1
        // (that IS h80Position.slotIndex), so only the DISPLAY order is reversed.
        val slots = List(10) { FridgeSlotUi(it, box("box-$it", 1)) }
        val display = h80SlotsDescending(slots)
        // Square 1 (leftmost) is slot index 9, i.e. the user's "10"; the last is index 0 ("1").
        assertEquals(listOf(9, 8, 7, 6, 5, 4, 3, 2, 1, 0), display.map { it.index })
        // The one-based labels a user reads therefore run 10 down to 1.
        assertEquals((10 downTo 1).toList(), display.map { it.index + 1 })
        // Reversal must not mutate or renumber the source: indices stay the server's.
        assertEquals((0 until 10).toList(), slots.map { it.index })
    }

    @Test
    fun `h80 detail list runs top to bottom from the highest slot number`() {
        // "序号从下到上是 1->10" means the detail list renders 10 first, 1 last.
        val slots = List(3) { FridgeSlotUi(it) }
        val rows = h80SlotsDescending(slots)
        assertEquals(listOf(3, 2, 1), rows.map { it.index + 1 })
        assertEquals("10 at top, 1 at bottom", true, (h80SlotsDescending(List(10) { FridgeSlotUi(it) })
            .first().index == 9))
        // A single-slot rack and an empty rack are degenerate but must not throw.
        assertEquals(listOf(0), h80SlotsDescending(listOf(FridgeSlotUi(0))).map { it.index })
        assertEquals(emptyList<FridgeSlotUi>(), h80SlotsDescending(emptyList()))
    }

    // ------------------------------------------------------- LN2 slot order

    @Test
    fun `ln2 slots descend too and never assume ten`() {
        // LN2 racks carry ln2SlotCount anywhere from 1 to 40; 6 is the mapper default.
        val six = List(6) { FridgeSlotUi(it, box("n$it", 10)) }
        assertEquals(listOf(6, 5, 4, 3, 2, 1), h80SlotsDescending(six).map { it.index + 1 })
        // A 3-slot rack renders exactly 3 squares/rows, not 10.
        assertEquals(3, h80SlotsDescending(List(3) { FridgeSlotUi(it) }).size)
        // The maximum supported rack is 40; the strip must scale, not truncate.
        assertEquals(40, h80SlotsDescending(List(40) { FridgeSlotUi(it) }).size)
        assertEquals(40, h80SlotsDescending(List(40) { FridgeSlotUi(it) }).first().index + 1)
        // A 1-slot rack is one square / one row and must not crash.
        assertEquals(listOf(1), h80SlotsDescending(listOf(FridgeSlotUi(0))).map { it.index + 1 })
    }

    @Test
    fun `slot labels come from the model index not the row position`() {
        // B: LN2 fills slot 0..3 in sortOrder, so T3-L5 sits in slot 0 and must print "01"
        // even though it is the LAST row of a descending list. Labelling by row position
        // printed "04" next to it instead.
        val slots = List(4) { FridgeSlotUi(it, box("T3-L${it + 5}", 1)) }
        val rows = h80SlotsDescending(slots)
        // Display order is 4,3,2,1 (top to bottom)...
        assertEquals(listOf(4, 3, 2, 1), rows.map { it.slotNumber })
        // ...and the label of each row is its own index+1, NOT its row number.
        assertEquals(listOf("04", "03", "02", "01"), rows.map { it.slotLabel() })
        // The container in slot 0 therefore reads "01" and is the bottom row.
        assertEquals("01", rows.last().slotLabel())
        assertEquals("T3-L5", rows.last().box?.name)
        // And the top row is slot 3, holding the LAST sortOrder container.
        assertEquals("04", rows.first().slotLabel())
        assertEquals("T3-L8", rows.first().box?.name)
        // H80 single-container case: mapper puts it in slot 0 -> bottom row, labelled "01".
        val single = List(10) { FridgeSlotUi(it) }
            .toMutableList()
            .also { it[0] = FridgeSlotUi(0, box("NO1 lzp cells", 1)) }
        val singleRows = h80SlotsDescending(single)
        assertEquals("01", singleRows.last().slotLabel())
        assertEquals("NO1 lzp cells", singleRows.last().box?.name)
        // The overview strip's RIGHTMOST square is the last element = slot 0 = "01".
        assertEquals(0, singleRows.last().index)
    }

    @Test
    fun `an unsorted slot list still descends by index`() {
        // Sorting by index (not `reversed()`) keeps label and position consistent even if a
        // caller hands the slots over in a non-ascending order.
        val scrambled = listOf(FridgeSlotUi(2), FridgeSlotUi(0), FridgeSlotUi(3), FridgeSlotUi(1))
        assertEquals(listOf(3, 2, 1, 0), h80SlotsDescending(scrambled).map { it.index })
        assertEquals(listOf(4, 3, 2, 1), h80SlotsDescending(scrambled).map { it.slotNumber })
    }

    // ------------------------------------------------ Column-Weighted Grid

    @Test
    fun `weighted grid columns keep the rack drawer counts`() {
        // 病毒 菌液库 / 三层冻存架: 4 equal-width columns of 3/5/5/5.
        val columns = rackColumns(listOf(3, 5, 5, 5), "rack")
        assertEquals(4, columns.size)
        assertEquals(listOf(3, 5, 5, 5), columns.map { it.slots.size })
        assertEquals(18, columns.sumOf { it.slots.size })
        // Equal width, uniform slot weights (nothing asymmetric in today's data).
        assertEquals(List(4) { 1f }, columns.map { it.widthWeight })
        columns.forEach { column -> assertTrue(column.slots.all { it.heightWeight == 1f }) }
        // 第二层冻存架: 5 columns of 5.
        assertEquals(List(5) { 5 }, rackColumns(listOf(5, 5, 5, 5, 5), "r").map { it.slots.size })
    }

    @Test
    fun `every weighted grid column fills the same body height`() {
        // h_i = (H - (N_i-1)*Gy)/N_i must satisfy N_i*h_i + (N_i-1)*Gy == H for EVERY column,
        // which is what makes a 3-slot column taller-celled than a 5-slot one while both span
        // the same rack body.
        val bodyHeight = 220f
        val gapY = 6f
        listOf(3, 5, 5, 5).forEach { slotCount ->
            val h = rackColumnCellHeight(bodyHeight, slotCount, gapY)
            assertNotNull("column of $slotCount must have a height", h)
            val span = slotCount * h!! + (slotCount - 1) * gapY
            assertEquals("column of $slotCount must fill H", bodyHeight, span, 0.001f)
        }
        // The taller-celled column is the SHORT one, and heights are per column, uniform.
        val h3 = rackColumnCellHeight(bodyHeight, 3, gapY)!!
        val h5 = rackColumnCellHeight(bodyHeight, 5, gapY)!!
        assertTrue("3 slots must be taller than 5", h3 > h5)
        // Every slot in one column is identical, so there is no leftover bottom gap.
        assertEquals(h5, rackColumnCellHeight(bodyHeight, 5, gapY)!!, 0f)
    }

    @Test
    fun `weighted grid degrades instead of crashing on bad input`() {
        // A zero-slot column is malformed: the body height is undefined and the caller must
        // fall back to a plain grid rather than render a negative height.
        assertNull(weightedGridBodyHeight(listOf(3, 0, 5), 44f, 6f))
        assertNull(weightedGridBodyHeight(emptyList(), 44f, 6f))
        // Per-cell maths rejects nonsense too.
        assertNull(rackColumnCellHeight(200f, 0, 6f))
        assertNull(rackColumnCellHeight(0f, 3, 6f))
        assertNull(rackColumnCellHeight(-10f, 3, 6f))
        assertNull(rackColumnCellHeight(10f, 5, 6f)) // gaps alone exceed the body
        // A single slot is one full-height cell: N*h + 0 == H.
        assertEquals(200f, rackColumnCellHeight(200f, 1, 6f)!!, 0.001f)
        // One column with N slots (LN2/H80 shape) is valid and needs N*minSlot + gaps.
        assertEquals(44f * 10 + 6f * 9, weightedGridBodyHeight(listOf(10), 44f, 6f)!!, 0.001f)
        assertEquals(44f, weightedGridBodyHeight(listOf(1), 44f, 6f)!!, 0.001f)
    }
}
