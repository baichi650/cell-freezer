package com.freezer.mobile.data.mapper

import com.freezer.mobile.data.api.BootstrapResponse
import com.freezer.mobile.data.api.BoxPayload
import com.freezer.mobile.data.api.FolderDto
import com.freezer.mobile.data.api.FridgeBoxRackPositionDto
import com.freezer.mobile.data.api.FridgeH80PositionDto
import com.freezer.mobile.data.api.FridgeLn2PositionDto
import com.freezer.mobile.data.api.FridgeLowtempPositionDto
import com.freezer.mobile.data.api.FridgeZoneConfigDto
import com.freezer.mobile.ui.component.fridge.FridgeLayout
import com.freezer.mobile.ui.component.fridge.FridgeSpec
import com.freezer.mobile.ui.component.fridge.h80SlotsDescending
import com.freezer.mobile.ui.component.fridge.summary
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FridgeStructureMapperTest {
    private fun folder(
        id: String,
        parentId: String? = null,
        type: String? = null,
        spec: String? = null,
        order: Int? = null,
    ) = FolderDto(id = id, name = id, parentId = parentId, displayType = type, fridgeSpec = spec, sortOrder = order)

    private fun box(id: String, folderId: String) = BoxPayload(id = id, name = id, folderId = folderId, rows = 2, cols = 2)

    /** 9x9 container, matching the real backup's 81-vial boxes. */
    private fun bigBox(id: String, folderId: String, sortOrder: Int? = null, name: String = id) =
        BoxPayload(id = id, name = name, folderId = folderId, rows = 9, cols = 9, sortOrder = sortOrder)

    private fun snapshot(folder: FolderDto, children: List<FolderDto>, boxes: List<BoxPayload>) =
        BootstrapResponse(folders = listOf(folder) + children, boxesFull = boxes.associateBy { it.id })

    @Test
    fun `real bootstrap json decodes fridge and physical position metadata`() {
        val decoded = Json { ignoreUnknownKeys = true }.decodeFromString(
            BootstrapResponse.serializer(),
            """{
              "folders":[{"id":"ln2","displayType":"fridge","fridgeSpec":"ln2"},
                {"id":"rack","parentId":"ln2","displayType":"rack","ln2SlotCount":8}],
              "boxesFull":{"box":{"folderId":"rack","rows":9,"cols":9,
                "ln2Position":{"fridgeId":"ln2","rackId":"rack","slotIndex":7}}}
            }""",
        )
        val mapped = FridgeStructureMapper(decoded).map("ln2")!!
        assertEquals(8, (mapped.layout as FridgeLayout.Racks).racks.single().slots.size)
        assertEquals("box", (mapped.layout as FridgeLayout.Racks).racks.single().slots[7].box?.id)
    }

    @Test
    fun `h80 capacity shrink reuses a free slot only in the same drawer`() {
        val folders = listOf(folder("f", type = "fridge", spec = "h80"))
        val original = box("b", "f").copy(h80Position = FridgeH80PositionDto("f", 0, 3))
        val before = FridgeStructureMapper(snapshot(
            folders.single().copy(h80Drawers = 1, h80DrawerSlots = listOf(4)), emptyList(), listOf(original),
        )).map("f")!!
        assertEquals("b", (before.layout as FridgeLayout.Drawers).drawers.single().slots[3].box?.id)

        val after = FridgeStructureMapper(snapshot(
            folders.single().copy(h80Drawers = 1, h80DrawerSlots = listOf(2)), emptyList(), listOf(original),
        )).map("f")!!
        val drawers = (after.layout as FridgeLayout.Drawers).drawers.single().slots
        assertEquals(2, drawers.size)
        assertEquals("b", drawers[0].box?.id)
        assertNull(drawers[1].box)
        assertTrue(after.unmappedBoxes.isEmpty())
    }

    @Test
    fun `h80 drawer folder changes remap descendants without displacing stored box`() {
        val fridge = folder("f", type = "fridge", spec = "h80").copy(h80Drawers = 2, h80DrawerSlots = listOf(1, 1))
        val first = folder("folder", "f").copy(h80DrawerPosition = com.freezer.mobile.data.api.FridgeDrawerPositionDto("f", 0))
        val box = box("b", "folder")
        val before = FridgeStructureMapper(snapshot(fridge, listOf(first), listOf(box))).map("f")!!
        assertEquals("b", (before.layout as FridgeLayout.Drawers).drawers[0].slots.single().box?.id)
        val after = FridgeStructureMapper(snapshot(fridge,
            listOf(first.copy(h80DrawerPosition = com.freezer.mobile.data.api.FridgeDrawerPositionDto("f", 1))), listOf(box),
        )).map("f")!!
        assertEquals("b", (after.layout as FridgeLayout.Drawers).drawers[1].slots.single().box?.id)
        assertNull((after.layout as FridgeLayout.Drawers).drawers[0].slots.single().box)
    }

    @Test
    fun `ln2 duplicate and out of range positions never overwrite a valid box`() {
        val fridge = folder("f", type = "fridge", spec = "ln2")
        val racks = listOf(
            folder("r1", "f", "rack", order = 1).copy(ln2SlotCount = 2),
            folder("r2", "f", "rack", order = 2).copy(ln2SlotCount = 1),
        )
        val boxes = listOf(
            box("a", "r1").copy(ln2Position = FridgeLn2PositionDto("f", "r1", 0)),
            box("b", "r1").copy(ln2Position = FridgeLn2PositionDto("f", "r1", 0)),
            box("c", "r2").copy(ln2Position = FridgeLn2PositionDto("f", "r2", 99)),
        )
        val mapped = FridgeStructureMapper(snapshot(fridge, racks, boxes)).map("f")!!
        val layout = mapped.layout as FridgeLayout.Racks
        assertEquals("a", layout.racks[0].slots[0].box?.id)
        assertEquals("b", layout.racks[0].slots[1].box?.id)
        assertEquals("c", layout.racks[1].slots[0].box?.id)
        assertTrue(mapped.unmappedBoxes.isEmpty())
    }

    @Test
    fun `ln2 valid legacy position may use a free slot in another rack`() {
        val fridge = folder("f", type = "fridge", spec = "ln2")
        val boxes = listOf(
            box("a", "r1").copy(ln2Position = FridgeLn2PositionDto("f", "r1", 0)),
            box("b", "r2").copy(ln2Position = FridgeLn2PositionDto("f", "r2", 0)),
        )
        val mapped = FridgeStructureMapper(snapshot(fridge,
            listOf(
                folder("r1", "f", "rack", order = 1).copy(ln2SlotCount = 1),
                folder("r2", "f", "rack", order = 2).copy(ln2SlotCount = 1),
            ), boxes,
        )).map("f")!!
        assertEquals("a", (mapped.layout as FridgeLayout.Racks).racks[0].slots.single().box?.id)
        // Kept for backwards compatibility with boxes whose folder moved away:
        // a valid physical LN2 position can claim a free slot in another rack.
        assertEquals("b", (mapped.layout as FridgeLayout.Racks).racks[1].slots.single().box?.id)
        assertTrue(mapped.unmappedBoxes.isEmpty())
    }

    @Test
    fun `ln2 full owning rack leaves its extra box visible as unmapped`() {
        val fridge = folder("f", type = "fridge", spec = "ln2")
        val mapped = FridgeStructureMapper(snapshot(fridge,
            listOf(folder("r1", "f", "rack").copy(ln2SlotCount = 1)),
            listOf(box("a", "r1"), box("b", "r1")),
        )).map("f")!!
        assertEquals("a", (mapped.layout as FridgeLayout.Racks).racks.single().slots.single().box?.id)
        assertEquals(listOf("b"), mapped.unmappedBoxes.map { it.id })
    }

    @Test
    fun `ln2 containers stored on the fridge root still fill the rack slots`() {
        // P0 from a real backup: the LN2 containers have folderId == the FRIDGE, not the rack
        // folder (which has no children at all). Only looking inside racks lost all four.
        //
        // ORDER comes from sortOrder, exactly like deploy-package `getLn2OrderedBoxIds`.
        // NOTE the real backup's sortOrder is the OPPOSITE of the name suffix:
        //   T3-L8 = 1, T3-L7 = 2, T3-L6 = 3, T3-L5 = 4
        // so slot 1 ("01") legitimately holds T3-L8. That is data, not a mapper bug.
        val fridge = folder("ln2", type = "fridge", spec = "ln2")
        val rack = folder("r1", "ln2", "rack", order = 1).copy(name = "第一提", ln2SlotCount = 10)
        val boxes = listOf(
            bigBox("box_1782721083077", "ln2", sortOrder = 4, name = "T3-L5"),
            bigBox("box_mqozsk2z_0kmia1", "ln2", sortOrder = 1, name = "T3-L8"),
            bigBox("box_1782390168182", "ln2", sortOrder = 3, name = "T3-L6"),
            bigBox("box_1782387113758", "ln2", sortOrder = 2, name = "T3-L7"),
        )
        val mapped = FridgeStructureMapper(snapshot(fridge, listOf(rack), boxes)).map("ln2")!!
        val slots = (mapped.layout as FridgeLayout.Racks).racks.single().slots
        assertEquals(10, slots.size)
        // Ascending sortOrder fills slot index 0..3: L8, L7, L6, L5.
        assertEquals(
            listOf("T3-L8", "T3-L7", "T3-L6", "T3-L5"),
            slots.take(4).map { it.box?.name },
        )
        // The label is the MODEL index, so slot 0 reads "01" and holds the smallest sortOrder.
        assertEquals(listOf("01", "02", "03", "04"), slots.take(4).map { it.slotLabel() })
        assertEquals("T3-L8", slots[0].box?.name)
        assertEquals("T3-L5", slots[3].box?.name)
        assertEquals("4/10", "${slots.count { it.box != null }}/${slots.size}")
        assertTrue("5..10 stay empty", slots.drop(4).all { it.box == null })
        assertTrue(mapped.unmappedBoxes.isEmpty())
        // The summary the header reads must count them as 4 containers.
        assertEquals(4, mapped.summary().boxCount)
    }

    @Test
    fun `ln2 overview strips render descending so slot 1 is the rightmost square`() {
        // The overview draws squares in h80SlotsDescending order (index 9 -> 0), so the
        // RIGHTMOST square is slot index 0 / label "01" and holds the smallest sortOrder.
        val fridge = folder("ln2", type = "fridge", spec = "ln2")
        val rack = folder("r1", "ln2", "rack", order = 1).copy(name = "第一提", ln2SlotCount = 10)
        val boxes = listOf(
            bigBox("b5", "ln2", sortOrder = 4, name = "T3-L5"),
            bigBox("b6", "ln2", sortOrder = 3, name = "T3-L6"),
            bigBox("b7", "ln2", sortOrder = 2, name = "T3-L7"),
            bigBox("b8", "ln2", sortOrder = 1, name = "T3-L8"),
        )
        val mapped = FridgeStructureMapper(snapshot(fridge, listOf(rack), boxes)).map("ln2")!!
        val slots = (mapped.layout as FridgeLayout.Racks).racks.single().slots
        val display = h80SlotsDescending(slots)
        // Leftmost square is index 9 (empty), rightmost is index 0 = "01".
        assertEquals(listOf(9, 8, 7, 6, 5, 4, 3, 2, 1, 0), display.map { it.index })
        assertEquals("T3-L8", display.last().box?.name)
        assertEquals("01", display.last().slotLabel())
        // The four filled squares are the RIGHTMOST four, ascending sortOrder rightwards.
        assertEquals(
            listOf("T3-L5", "T3-L6", "T3-L7", "T3-L8"),
            display.takeLast(4).map { it.box?.name },
        )
    }

    @Test
    fun `ln2 rack slot count falls back to the fridge then to six`() {
        val fridge = folder("ln2", type = "fridge", spec = "ln2").copy(ln2SlotCount = 12)
        val ownCount = folder("r1", "ln2", "rack", order = 1).copy(ln2SlotCount = 3)
        val inherit = folder("r2", "ln2", "rack", order = 2)
        val mapped = FridgeStructureMapper(snapshot(fridge, listOf(ownCount, inherit), emptyList())).map("ln2")!!
        val racks = (mapped.layout as FridgeLayout.Racks).racks
        assertEquals(3, racks[0].slots.size)
        assertEquals(12, racks[1].slots.size)

        val noCount = folder("ln2b", type = "fridge", spec = "ln2")
        val defaulted = FridgeStructureMapper(snapshot(
            noCount, listOf(folder("r1", "ln2b", "rack")), emptyList(),
        )).map("ln2b")!!
        assertEquals(6, (defaulted.layout as FridgeLayout.Racks).racks.single().slots.size)
    }

    @Test
    fun `m80 preserves legacy stacked boxes and reacts to column count changes`() {
        val fridge = folder("f", type = "fridge", spec = "m80")
        val rack = folder("rack", "f", "rack").copy(rackDrawerCols = 2, rackDrawerRows = 1, rackDrawerBoxCount = 1)
        val boxes = listOf(
            box("a", "rack").copy(rackPosition = FridgeBoxRackPositionDto("f", "f", "rack", 0, 0)),
            box("b", "rack").copy(rackPosition = FridgeBoxRackPositionDto("f", "f", "rack", 0, 0)),
        )
        val before = FridgeStructureMapper(snapshot(fridge, listOf(rack), boxes)).map("f")!!
        val rackBefore = (before.layout as FridgeLayout.Shelves).shelves.single().racks.single()
        assertEquals(listOf("a", "b"), rackBefore.slots[0].boxes.map { it.id })
        assertEquals(2, before.summary().boxCount)

        val after = FridgeStructureMapper(snapshot(fridge, listOf(rack.copy(rackDrawerCols = 3)), boxes)).map("f")!!
        val rackAfter = (after.layout as FridgeLayout.Shelves).shelves.single().racks.single()
        assertEquals(3, rackAfter.slots.size)
        assertEquals(listOf("a", "b"), rackAfter.slots[0].boxes.map { it.id })
    }

    @Test
    fun `m80 unequal column heights retain physical drawer indices`() {
        val fridge = folder("f", type = "fridge", spec = "m80")
        val rack = folder("rack", "f", "rack").copy(
            rackDrawerColCounts = listOf(1, 2), rackDrawerBoxCount = 1,
        )
        val boxes = listOf(
            box("a", "rack").copy(rackPosition = FridgeBoxRackPositionDto("f", "f", "rack", 0, 0)),
            box("b", "rack").copy(rackPosition = FridgeBoxRackPositionDto("f", "f", "rack", 1, 0)),
            box("c", "rack").copy(rackPosition = FridgeBoxRackPositionDto("f", "f", "rack", 2, 0)),
        )
        val mapped = FridgeStructureMapper(snapshot(fridge, listOf(rack), boxes)).map("f")!!
        val output = (mapped.layout as FridgeLayout.Shelves).shelves.single().racks.single()
        assertEquals(listOf(0, 1, 2), output.slots.map { it.index })
        assertEquals(listOf("a", "b", "c"), output.slots.map { it.box?.id })
        assertEquals(2, output.cols)
        assertEquals(2, output.rows)
    }

    @Test
    fun `lowtemp new zone and split tiers change layout while positions stay authoritative`() {
        val fridge = folder("f", type = "fridge", spec = "lowtemp")
        val zone = folder("zone", "f", "zone").copy(fridgeZoneId = "zone-main")
        val layer = folder("layer", "zone", "tier").copy(tierIndex = 1)
        val stored = box("a", "layer").copy(lowtempPosition = FridgeLowtempPositionDto("f", "zone-main", "layer", 1, 0))
        val mapped = FridgeStructureMapper(snapshot(fridge.copy(fridgeZones = listOf(
            FridgeZoneConfigDto("zone-main", "冷冻", -40, 2, splitLayers = listOf(1)),
            FridgeZoneConfigDto("fresh", "冷藏", 4, 1),
        )), listOf(zone, layer), listOf(stored))).map("f")!!
        val zones = (mapped.layout as FridgeLayout.Zones).zones
        assertEquals(listOf("zone-main", "fresh"), zones.map { it.id })
        assertEquals(listOf(-40, 4), zones.map { it.temperatureC })
        assertEquals(2, zones[0].layers.size)
        assertEquals(2, zones[0].layers[0].drawers.size)
        assertEquals(listOf("a"), zones[0].layers[0].drawers[1].boxes.map { it.id })
        assertTrue(mapped.unmappedBoxes.isEmpty())
    }

    @Test
    fun `changed fridge spec rebuilds the appropriate physical layout`() {
        val fridge = folder("f", type = "fridge", spec = "ln2")
        val rack = folder("r", "f", "rack")
        val boxes = listOf(box("a", "r"))
        assertEquals(FridgeSpec.LN2, FridgeStructureMapper(snapshot(fridge, listOf(rack), boxes)).map("f")!!.spec)
        assertEquals(FridgeSpec.LOWTEMP,
            FridgeStructureMapper(snapshot(fridge.copy(fridgeSpec = "m40"), listOf(rack), boxes)).map("f")!!.spec)
    }

    @Test
    fun `missing fridge and circular parents are safe and deterministic`() {
        val fridge = folder("f", type = "fridge", spec = "ln2")
        val a = folder("a", "b", "rack")
        val b = folder("b", "a")
        val mapper = FridgeStructureMapper(snapshot(fridge, listOf(a, b), listOf(box("x", "a"))))
        assertNotNull(mapper.map("f"))
        assertNull(mapper.map("missing"))
        val output = mapper.mapAll().single()
        assertEquals("f", output.id)
        assertTrue((output.layout as FridgeLayout.Racks).racks.isEmpty())
    }

    @Test
    fun `h80 mapped folder keeps overflow in that drawer when capacity shrinks`() {
        val fridge = folder("f", type = "fridge", spec = "h80").copy(h80Drawers = 2, h80DrawerSlots = listOf(1, 1))
        val owner = folder("folder", "f").copy(h80DrawerPosition = com.freezer.mobile.data.api.FridgeDrawerPositionDto("f", 0))
        val boxes = listOf(
            box("a", "folder").copy(h80Position = FridgeH80PositionDto("f", 0, 0)),
            box("b", "folder").copy(h80Position = FridgeH80PositionDto("f", 0, 5)),
        )
        val mapped = FridgeStructureMapper(snapshot(fridge, listOf(owner), boxes)).map("f")!!
        val drawers = (mapped.layout as FridgeLayout.Drawers).drawers
        assertEquals("a", drawers[0].slots.single().box?.id)
        assertNull(drawers[1].slots.single().box)
        assertEquals(listOf("b"), mapped.unmappedBoxes.map { it.id })
    }

    @Test
    fun `lowtemp unpositioned boxes use zone root before fridge root`() {
        val fridge = folder("f", type = "fridge", spec = "lowtemp")
        val zone = folder("zone", "f", "zone").copy(fridgeZoneId = "zone-main")
        val mapped = FridgeStructureMapper(snapshot(fridge, listOf(zone), listOf(box("a", "zone"), box("b", "f")))).map("f")!!
        val layer = (mapped.layout as FridgeLayout.Zones).zones.single().layers.first()
        assertEquals(listOf("a", "b"), layer.drawers.single().boxes.map { it.id })
        assertTrue(mapped.unmappedBoxes.isEmpty())
    }

    @Test
    fun `mapAll ignores legacy names and inaccessible nodes`() {
        val nameOnly = folder("冰箱 -80")
        val visible = folder("real", type = "fridge", spec = "m80")
        val hidden = folder("hidden", type = "fridge", spec = "ln2").copy(noAccess = true)
        assertEquals(listOf("real"), FridgeStructureMapper(BootstrapResponse(
            folders = listOf(nameOnly, visible, hidden),
        )).mapAll().map { it.id })
    }

    // ------------------------------------------------------------ M80 nesting

    private fun m80Fridge(order: Int = 1) =
        folder("f", type = "fridge", spec = "m80", order = order).copy(tierCount = 4)

    private fun tier(id: String, index: Int, order: Int, parentId: String = "f") =
        folder(id, parentId, "tier", order = order).copy(tierIndex = index)

    private fun rack(id: String, parentId: String, order: Int, colCounts: List<Int>, boxCount: Int) =
        folder(id, parentId, "rack", order = order).copy(
            rackDrawerColCounts = colCounts,
            rackDrawerBoxCount = boxCount,
        )

    @Test
    fun `m80 nests four tiers of two racks into ordered layers with drawer grids`() {
        val folders = mutableListOf(m80Fridge())
        val boxes = mutableListOf<BoxPayload>()
        // Drawers are folders mapped through rackPosition, exactly like the seed data.
        val drawerCount = 3
        // Deliberately insert tiers in a scrambled order to prove the sort is by tierIndex.
        val tierOrder = listOf(3, 1, 4, 2)
        tierOrder.forEach { index ->
            folders += tier("t$index", index, index)
            (1..2).forEach { r ->
                val rackId = "t${index}_r$r"
                folders += rack(rackId, "t$index", r, colCounts = listOf(2, 1), boxCount = 2)
                (0 until drawerCount).forEach { drawerIndex ->
                    val drawerFolder = "t${index}_r${r}_d$drawerIndex"
                    folders += folder(drawerFolder, rackId, order = drawerIndex + 1).copy(
                        rackPosition = com.freezer.mobile.data.api.FridgeRackPositionDto(
                            fridgeId = "f", drawerId = "t$index", rackId = rackId, drawerIndex = drawerIndex,
                        ),
                    )
                    // 2 containers per drawer (rackDrawerBoxCount = 2).
                    (0 until 2).forEach { c ->
                        boxes += box("b_${rackId}_${drawerIndex}_$c", drawerFolder)
                    }
                }
            }
        }
        val mapped = FridgeStructureMapper(snapshot(folders.first(), folders.drop(1), boxes)).map("f")!!
        val shelves = (mapped.layout as FridgeLayout.Shelves).shelves

        assertEquals(listOf("t1", "t2", "t3", "t4"), shelves.map { it.id })
        assertEquals(listOf(1, 2, 3, 4), shelves.map { it.tierIndex })
        assertTrue("no ghost fridge layer", shelves.none { it.id == "f" })
        shelves.forEach { shelf ->
            assertEquals(2, shelf.racks.size)
            // Every rack carries the tierIndex of the 层 it hangs under.
            assertEquals(shelf.tierIndex, shelf.racks.map { it.tierIndex }.distinct().single())
        }

        val first = shelves.first().racks.first()
        assertEquals(listOf(2, 1), first.drawerColCounts)
        assertEquals(3, first.drawerCount)
        assertEquals(2, first.boxesPerDrawer)
        assertEquals(6, first.capacity)
        assertEquals(6, first.boxCount)
        // Every container is reachable through a drawer, two per drawer.
        first.slots.forEach { assertEquals(2, it.boxes.size) }
        assertTrue(mapped.unmappedBoxes.isEmpty())
    }

    @Test
    fun `m80 drawer labels cycle per column like deploy package`() {
        val shelf = m80Fridge()
        val rackFolder = rack("rack", "f", 1, colCounts = listOf(1, 2), boxCount = 2)
        val mapped = FridgeStructureMapper(snapshot(shelf, listOf(rackFolder), emptyList())).map("f")!!
        val output = (mapped.layout as FridgeLayout.Shelves).shelves.single().racks.single()
        assertEquals(listOf("1-1", "2-1", "2-2"), (0 until 3).map(output::drawerLabel))
    }

    @Test
    fun `m80 rack hanging directly under the fridge still appears`() {
        val folders = listOf(m80Fridge(), tier("t1", 1, 1), rack("direct", "f", 9, listOf(1), 1))
        val mapped = FridgeStructureMapper(snapshot(folders.first(), folders.drop(1), emptyList())).map("f")!!
        val shelves = (mapped.layout as FridgeLayout.Shelves).shelves
        // getM80TierBuckets folds a fridge-owned drawer into a real layer instead of
        // producing a separate ghost layer for the fridge itself.
        assertEquals(listOf("t1"), shelves.map { it.id })
        assertEquals(listOf("direct"), shelves.single().racks.map { it.id })
    }

    @Test
    fun `m80 without tier folders exposes fridge racks as a single layer`() {
        val folders = listOf(m80Fridge(), rack("direct", "f", 1, listOf(1), 1))
        val mapped = FridgeStructureMapper(snapshot(folders.first(), folders.drop(1), emptyList())).map("f")!!
        val shelves = (mapped.layout as FridgeLayout.Shelves).shelves
        assertEquals(listOf("f"), shelves.map { it.id })
        assertEquals(listOf("direct"), shelves.single().racks.map { it.id })
    }

    @Test
    fun `m80 rack under a non tier ancestor is owned by its nearest tier`() {
        val folders = listOf(
            m80Fridge(),
            tier("t1", 1, 1),
            // Intermediate plain folder between the tier and the rack.
            folder("mid", "t1", order = 1),
            rack("r1", "mid", 1, listOf(1), 2),
        )
        val mapped = FridgeStructureMapper(snapshot(folders.first(), folders.drop(1), emptyList())).map("f")!!
        val shelves = (mapped.layout as FridgeLayout.Shelves).shelves
        assertEquals(listOf("t1"), shelves.map { it.id })
        assertEquals(listOf("r1"), shelves.single().racks.map { it.id })
    }

    @Test
    fun `m80 direct box mode when each drawer holds a single container`() {
        val shelf = m80Fridge()
        val direct = rack("direct", "f", 1, colCounts = listOf(2), boxCount = 1)
        val deep = rack("deep", "f", 2, colCounts = listOf(2), boxCount = 4)
        val mapped = FridgeStructureMapper(snapshot(shelf, listOf(direct, deep), emptyList())).map("f")!!
        val racks = (mapped.layout as FridgeLayout.Shelves).shelves.single().racks
        val byId = racks.associateBy { it.id }
        assertEquals(true, byId.getValue("direct").directBoxMode)
        assertEquals(false, byId.getValue("deep").directBoxMode)
        assertEquals(1, byId.getValue("direct").boxesPerDrawer)
        assertEquals(4, byId.getValue("deep").boxesPerDrawer)
    }

    @Test
    fun `m80 direct box mode keeps one container per drawer`() {
        val shelf = m80Fridge()
        val direct = rack("direct", "f", 1, colCounts = listOf(2, 1), boxCount = 1)
        val boxes = listOf(
            box("a", "direct").copy(rackPosition = FridgeBoxRackPositionDto("f", "f", "direct", 0, 0)),
            box("b", "direct").copy(rackPosition = FridgeBoxRackPositionDto("f", "f", "direct", 2, 0)),
        )
        val mapped = FridgeStructureMapper(snapshot(shelf, listOf(direct), boxes)).map("f")!!
        val output = (mapped.layout as FridgeLayout.Shelves).shelves.single().racks.single()
        assertEquals(listOf("a", null, "b"), output.slots.map { it.box?.id })
        assertEquals(listOf("1-1", "1-2", "2-1"), (0 until 3).map(output::drawerLabel))
    }

    @Test
    fun `m80 unpositioned box lands in the mapped ancestor drawer`() {
        val shelf = m80Fridge()
        // A drawer folder mapped at drawerIndex 1 of the rack.
        val drawerFolder = folder("drawer", "rack", order = 1).copy(
            rackPosition = com.freezer.mobile.data.api.FridgeRackPositionDto("f", "f", "rack", 1),
        )
        val rackFolder = rack("rack", "f", 1, colCounts = listOf(2), boxCount = 4)
        val loose = box("loose", "drawer")
        val mapped = FridgeStructureMapper(snapshot(shelf, listOf(rackFolder, drawerFolder), listOf(loose))).map("f")!!
        val output = (mapped.layout as FridgeLayout.Shelves).shelves.single().racks.single()
        assertEquals(listOf("loose"), output.slots[1].boxes.map { it.id })
    }

    // ------------------------------------------------- stored rack positions

    /** The seeded 架 1-1 shape: no drawer folders, 2 drawers of 2 containers each. */
    private fun seededRack(): FolderDto =
        rack("rack", "f", 1, colCounts = listOf(1, 1), boxCount = 2)

    private fun positioned(
        id: String,
        folderId: String,
        drawerIndex: Int,
        slotIndex: Int = 0,
        rackId: String = "rack",
        drawerId: String = "f",
    ) = box(id, folderId).copy(
        rackPosition = FridgeBoxRackPositionDto("f", drawerId, rackId, drawerIndex, slotIndex),
    )

    @Test
    fun `m80 stored position wins without any drawer folder mapping`() {
        // Regression: requiring a mapped drawer folder discarded every stored position on a
        // rack that has no drawer folders, collapsing 4 positioned boxes into "1/2 and 3/2".
        val shelf = m80Fridge()
        val rackFolder = seededRack()
        val boxes = listOf(
            positioned("c1", "rack", drawerIndex = 0, slotIndex = 0),
            positioned("c2", "rack", drawerIndex = 1, slotIndex = 0),
            positioned("c3", "rack", drawerIndex = 0, slotIndex = 1),
            positioned("c4", "rack", drawerIndex = 1, slotIndex = 1),
        )
        val mapped = FridgeStructureMapper(snapshot(shelf, listOf(rackFolder), boxes)).map("f")!!
        val output = (mapped.layout as FridgeLayout.Shelves).shelves.single().racks.single()
        // Must be 2/2 and 2/2 — never 1/2 and 3/2.
        assertEquals(listOf(2, 2), output.slots.map { it.boxes.size })
        assertEquals(listOf("c1", "c3"), output.slots[0].boxes.map { it.id })
        assertEquals(listOf("c2", "c4"), output.slots[1].boxes.map { it.id })
        assertTrue(mapped.unmappedBoxes.isEmpty())
    }

    @Test
    fun `m80 stored position ignores a stale drawerId but keeps the rack`() {
        // deploy-package: "the drawerId is intentionally ignored"; rackId + drawerIndex are
        // the identity, so an old position naming a moved folder still lands correctly.
        val shelf = m80Fridge()
        val boxes = listOf(
            positioned("a", "rack", drawerIndex = 1, drawerId = "some-old-folder"),
        )
        val mapped = FridgeStructureMapper(snapshot(shelf, listOf(seededRack()), boxes)).map("f")!!
        val output = (mapped.layout as FridgeLayout.Shelves).shelves.single().racks.single()
        assertEquals(listOf("a"), output.slots[1].boxes.map { it.id })
    }

    @Test
    fun `m80 non direct rack does not overflow an out of range drawer`() {
        // Non-direct racks have no "stuff it in the last drawer" rule: the box does not
        // belong to this rack, so it must surface as unmapped instead of inflating a drawer.
        val shelf = m80Fridge()
        val boxes = listOf(
            positioned("ok", "rack", drawerIndex = 0),
            positioned("over", "rack", drawerIndex = 99),
        )
        val mapped = FridgeStructureMapper(snapshot(shelf, listOf(seededRack()), boxes)).map("f")!!
        val output = (mapped.layout as FridgeLayout.Shelves).shelves.single().racks.single()
        assertEquals(listOf(1, 0), output.slots.map { it.boxes.size })
        assertEquals(listOf("ok"), output.slots[0].boxes.map { it.id })
        assertEquals(listOf("over"), mapped.unmappedBoxes.map { it.id })
    }

    @Test
    fun `m80 direct rack still pins an out of range drawer to the last one`() {
        // Depth-1 racks keep the desktop's overflow rule.
        val shelf = m80Fridge()
        val directRack = rack("rack", "f", 1, colCounts = listOf(1, 1), boxCount = 1)
        val boxes = listOf(
            positioned("a", "rack", drawerIndex = 0),
            positioned("over", "rack", drawerIndex = 99),
        )
        val mapped = FridgeStructureMapper(snapshot(shelf, listOf(directRack), boxes)).map("f")!!
        val output = (mapped.layout as FridgeLayout.Shelves).shelves.single().racks.single()
        assertEquals(true, output.directBoxMode)
        assertEquals(listOf("a"), output.slots[0].boxes.map { it.id })
        assertEquals(listOf("over"), output.slots[1].boxes.map { it.id })
        assertTrue(mapped.unmappedBoxes.isEmpty())
    }

    @Test
    fun `m80 drawer contents follow the folder tree order`() {
        // boxOrder = visible folder order, then each folder's containers by sortOrder.
        // The folders must live INSIDE the rack: a plain folder directly under the fridge is
        // now a 层 (getFridgeFolderRole), not a drawer-content folder.
        val shelf = m80Fridge()
        val later = folder("z_later", "rack", order = 9)
        val earlier = folder("a_earlier", "rack", order = 1)
        val boxes = listOf(
            positioned("z1", "z_later", drawerIndex = 0),
            positioned("a1", "a_earlier", drawerIndex = 0),
        )
        val mapped = FridgeStructureMapper(
            snapshot(shelf, listOf(seededRack(), later, earlier), boxes),
        ).map("f")!!
        val output = (mapped.layout as FridgeLayout.Shelves).shelves.single().racks.single()
        // 'a_earlier' sorts before 'z_later', so a1 precedes z1 despite its larger folder id.
        assertEquals(listOf("a1", "z1"), output.slots[0].boxes.map { it.id })
    }

    @Test
    fun `m80 containers inside one drawer follow box sortOrder`() {
        // deploy-package orders boxesByFolder by box.sortOrder. Insertion order produced
        // "2 黑猩猩腺病毒 / 1 病毒种子 / 2 张慧梨菌液-1" in the user's real rack.
        val shelf = m80Fridge()
        val drawer = folder("drawer7", "rack", order = 1).copy(
            rackPosition = com.freezer.mobile.data.api.FridgeRackPositionDto("f", "f", "rack", 0),
        )
        val boxes = listOf(
            box("b_black", "drawer7").copy(name = "2 黑猩猩腺病毒", sortOrder = 2),
            box("b_seed", "drawer7").copy(name = "1 病毒种子", sortOrder = 1),
            box("b_zhang", "drawer7").copy(name = "2 张慧梨菌液-1", sortOrder = 3),
        )
        val mapped = FridgeStructureMapper(snapshot(shelf, listOf(seededRack(), drawer), boxes)).map("f")!!
        val output = (mapped.layout as FridgeLayout.Shelves).shelves.single().racks.single()
        assertEquals(
            listOf("1 病毒种子", "2 黑猩猩腺病毒", "2 张慧梨菌液-1"),
            output.slots[0].boxes.map { it.name },
        )
    }

    // ------------------------------------------------- real-shaped M80 layers

    @Test
    fun `m80 plain folders directly under the fridge are layers`() {
        // The user's -80: 4 PLAIN folders (no displayType) are the layers, and the rack
        // hangs under the fourth. Requiring displayType == "tier" collapsed all of them into
        // a single band named after the fridge.
        val fridge = m80Fridge()
        val t1 = folder("t1", "f", order = 1)
        val t2 = folder("t2", "f", order = 2).copy(name = "第二层冻存架")
        val t3 = folder("t3", "f", order = 3).copy(name = "三层冻存架")
        val t4 = folder("t4", "f", order = 4).copy(name = "第四层(病毒 菌液库)")
        val rackFolder = folder("rack", "t4", "rack", order = 1).copy(
            name = "病毒 菌液库",
            rackDrawerRows = 3,
            rackDrawerCols = 4,
            rackDrawerBoxCount = 4,
            rackDrawerColCounts = listOf(3, 5, 5, 5),
        )
        val mapped = FridgeStructureMapper(
            snapshot(fridge, listOf(t1, t2, t3, t4, rackFolder), emptyList()),
        ).map("f")!!
        val shelves = (mapped.layout as FridgeLayout.Shelves).shelves
        assertEquals(listOf("t1", "t2", "t3", "t4"), shelves.map { it.id })
        assertEquals(
            listOf("t1", "第二层冻存架", "三层冻存架", "第四层(病毒 菌液库)"),
            shelves.map { it.name },
        )
        // Only the fourth layer owns the rack; no ghost layer named after the fridge.
        assertEquals(listOf(0, 0, 0, 1), shelves.map { it.racks.size })
        assertEquals(listOf("rack"), shelves[3].racks.map { it.id })
        assertTrue(shelves.none { it.id == "f" })
    }

    @Test
    fun `m80 drawer subfolders under a plain layer are not promoted to layers`() {
        // A plain folder TWO levels below the fridge is drawer content ('deep'), not a 层.
        val fridge = m80Fridge()
        val t4 = folder("t4", "f", order = 1)
        val rackFolder = folder("rack", "t4", "rack", order = 1)
        val drawer = folder("drawer", "rack", order = 1)
        val mapped = FridgeStructureMapper(
            snapshot(fridge, listOf(t4, rackFolder, drawer), emptyList()),
        ).map("f")!!
        val shelves = (mapped.layout as FridgeLayout.Shelves).shelves
        assertEquals(listOf("t4"), shelves.map { it.id })
    }

    @Test
    fun `m80 irregular drawer column counts stay jagged`() {
        // rackDrawerColCounts [3,5,5,5] = 18 drawers with unequal column heights.
        val fridge = m80Fridge()
        val t4 = folder("t4", "f", order = 1)
        val rackFolder = folder("rack", "t4", "rack", order = 1).copy(
            rackDrawerColCounts = listOf(3, 5, 5, 5),
            rackDrawerBoxCount = 4,
        )
        val mapped = FridgeStructureMapper(snapshot(fridge, listOf(t4, rackFolder), emptyList())).map("f")!!
        val output = (mapped.layout as FridgeLayout.Shelves).shelves.single().racks.single()
        assertEquals(listOf(3, 5, 5, 5), output.drawerColCounts)
        assertEquals(18, output.drawerCount)
        // Column heights differ, so a uniform grid would be wrong.
        assertEquals(listOf(3, 5, 5, 5), output.drawerColumns().map { it.size })
        // Labels stay column-major across the jagged columns.
        assertEquals("1-3", output.drawerLabel(2))
        assertEquals("2-1", output.drawerLabel(3))
        assertEquals("4-5", output.drawerLabel(17))
    }

    @Test
    fun `m80 real backup renders three plain-folder layers with their own racks`() {
        // The user's real -80: three PLAIN folders are the layers, each owning one rack.
        // Only 第二层 has a container; the other two racks are empty but must still render.
        val fridge = m80Fridge()
        val t2 = folder("f2", "f", order = 2).copy(name = "第二层")
        val t3 = folder("f3", "f", order = 3).copy(name = "第三层")
        val t4 = folder("f4", "f", order = 4).copy(name = "第四层(病毒 菌液库)")
        val rack2 = folder("r2", "f2", "rack", order = 1).copy(
            name = "第二层冻存架", rackDrawerRows = 5, rackDrawerCols = 5, rackDrawerBoxCount = 1,
        )
        val rack3 = folder("r3", "f3", "rack", order = 1).copy(
            name = "三层冻存架", rackDrawerRows = 4, rackDrawerCols = 4, rackDrawerBoxCount = 4,
            rackDrawerColCounts = listOf(3, 5, 5, 5),
        )
        val rack4 = folder("r4", "f4", "rack", order = 1).copy(
            name = "病毒 菌液库", rackDrawerColCounts = listOf(3, 5, 5, 5),
        )
        // Rack 2 uses no colCounts -> 5 cols x 5 rows = 25 drawers.
        val only = box("4", "r2").copy(
            rackPosition = FridgeBoxRackPositionDto("f", "f2", "r2", 13, 0),
        )
        val mapped = FridgeStructureMapper(
            snapshot(fridge, listOf(t2, t3, t4, rack2, rack3, rack4), listOf(only)),
        ).map("f")!!
        val shelves = (mapped.layout as FridgeLayout.Shelves).shelves
        assertEquals(listOf("f2", "f3", "f4"), shelves.map { it.id })
        assertEquals(listOf("第二层", "第三层", "第四层(病毒 菌液库)"), shelves.map { it.name })
        // Each layer owns exactly its own rack.
        assertEquals(listOf(listOf("r2"), listOf("r3"), listOf("r4")), shelves.map { s -> s.racks.map { it.id } })

        val rack2Ui = shelves[0].racks.single()
        assertEquals(25, rack2Ui.drawerCount)
        assertEquals(List(5) { 5 }, rack2Ui.drawerColCounts)
        // Stored drawerIndex 13 lands in drawer 13.
        assertEquals("4", rack2Ui.slots[13].box?.id)

        // Rack 3 keeps the jagged 3/5/5/5 geometry.
        val rack3Ui = shelves[1].racks.single()
        assertEquals(18, rack3Ui.drawerCount)
        assertEquals(listOf(3, 5, 5, 5), rack3Ui.drawerColumns().map { it.size })
    }

    @Test
    fun `m80 rack detail grid renders one column per physical column`() {
        // A: the detail view must lay drawers out BY PHYSICAL COLUMN. A flat 2-per-row grid
        // erased the 3/5/5/5 geometry, which is what "缺乏异形格子适配" reported.
        val fridge = m80Fridge()
        val t4 = folder("t4", "f", order = 1).copy(name = "第四层(病毒 菌液库)")
        val rackFolder = folder("rack", "t4", "rack", order = 1).copy(
            name = "病毒 菌液库", rackDrawerColCounts = listOf(3, 5, 5, 5),
        )
        val mapped = FridgeStructureMapper(snapshot(fridge, listOf(t4, rackFolder), emptyList())).map("f")!!
        val rack = (mapped.layout as FridgeLayout.Shelves).shelves.single().racks.single()
        val columns = rack.drawerColumns()
        // 4 rendered columns, heights 3/5/5/5 — a total of 18 drawers.
        assertEquals(4, columns.size)
        assertEquals(listOf(3, 5, 5, 5), columns.map { it.size })
        assertEquals(18, columns.sumOf { it.size })
        // Rendered column/row order is exactly drawer index order, so no drawer is lost.
        assertEquals((0 until 18).toList(), columns.flatten())
        // Every label fits in the ~78dp 4-column cell: all are "d-r" with a single digit row,
        // and none is a prefix that could be rendered as a truncated "1-".
        val labels = (0 until 18).map(rack::drawerLabel)
        assertEquals(listOf("1-1", "1-2", "1-3", "2-1", "2-5", "3-1", "3-5", "4-1", "4-5"), 
            listOf(0, 1, 2, 3, 7, 8, 12, 13, 17).map(rack::drawerLabel))
        labels.forEach { label ->
            // Two single digits joined by a hyphen: nothing for Ellipsis to eat.
            assertTrue("label $label must be compact", Regex("^\\d-\\d$").matches(label))
        }
    }

    @Test
    fun `m80 uniform rack renders five equal columns`() {
        // 第二层冻存架: 5 cols x 5 rows with no colCounts -> 5 columns of 5.
        val fridge = m80Fridge()
        val t2 = folder("t2", "f", order = 1)
        val rackFolder = folder("rack", "t2", "rack", order = 1).copy(
            rackDrawerRows = 5, rackDrawerCols = 5, rackDrawerBoxCount = 1,
        )
        val mapped = FridgeStructureMapper(snapshot(fridge, listOf(t2, rackFolder), emptyList())).map("f")!!
        val rack = (mapped.layout as FridgeLayout.Shelves).shelves.single().racks.single()
        assertEquals(5, rack.drawerColumns().size)
        assertEquals(List(5) { 5 }, rack.drawerColumns().map { it.size })
        assertEquals(25, rack.drawerCount)
        assertEquals(listOf("1-1", "1-5", "5-1", "5-5"), listOf(0, 4, 20, 24).map(rack::drawerLabel))
    }

    @Test
    fun `m80 drawer folder names are exposed for the drawer faces`() {        val fridge = m80Fridge()
        val t4 = folder("t4", "f", order = 1)
        val rackFolder = folder("rack", "t4", "rack", order = 1).copy(
            rackDrawerColCounts = listOf(3, 5, 5, 5),
            rackDrawerBoxCount = 4,
        )
        val drawer = folder("d8", "rack", order = 8).copy(
            name = "1B8",
            rackPosition = com.freezer.mobile.data.api.FridgeRackPositionDto("f", "t4", "rack", 7),
        )
        val mapped = FridgeStructureMapper(
            snapshot(fridge, listOf(t4, rackFolder, drawer), emptyList()),
        ).map("f")!!
        val output = (mapped.layout as FridgeLayout.Shelves).shelves.single().racks.single()
        // Drawer 7 is "2-5" in the jagged 3/5/5/5 layout (column 2, row 5).
        assertEquals("2-5", output.drawerLabel(7))
        assertEquals("1B8", output.drawerFolderNames[7])
        assertEquals(null, output.drawerFolderNames[0])
    }

    @Test
    fun `m80 real drawer 1B2 orders its containers by sortOrder`() {
        // Real data: drawer 1B2 (drawerIndex 9) holds three containers whose names sort
        // differently from their sortOrder. The phone showed insertion order before.
        val fridge = m80Fridge()
        val t4 = folder("f4", "f", order = 4).copy(name = "第四层(病毒 菌液库)")
        val rack = folder("r4", "f4", "rack", order = 1).copy(
            name = "病毒 菌液库", rackDrawerColCounts = listOf(3, 5, 5, 5),
        )
        val drawer = folder("d1B2", "r4", order = 1).copy(
            name = "1B2",
            // FolderDto.rackPosition is FridgeRackPositionDto (no slotIndex).
            rackPosition = com.freezer.mobile.data.api.FridgeRackPositionDto("f", "f4", "r4", 9),
        )
        val boxes = listOf(
            bigBox("b_black", "d1B2", sortOrder = 2, name = "2 黑猩猩腺病毒"),
            bigBox("b_zhang", "d1B2", sortOrder = 3, name = "3 张慧梨菌液-1"),
            bigBox("b_seed", "d1B2", sortOrder = 1, name = "1 病毒种子"),
        )
        val mapped = FridgeStructureMapper(
            snapshot(fridge, listOf(t4, rack, drawer), boxes),
        ).map("f")!!
        val rackUi = (mapped.layout as FridgeLayout.Shelves).shelves.single().racks.single()
        assertEquals("1B2", rackUi.drawerFolderNames[9])
        assertEquals(
            listOf("1 病毒种子", "2 黑猩猩腺病毒", "3 张慧梨菌液-1"),
            rackUi.slots[9].boxes.map { it.name },
        )
    }

    // ------------------------------------------------------------ H80 naming

    @Test
    fun `h80 racks are named from the mapped folder and fall back to rack index`() {
        val fridge = folder("f", type = "fridge", spec = "h80").copy(h80Drawers = 2, h80DrawerSlots = listOf(3, 3))
        // A plain folder is mappable; deploy-package rejects structural display types.
        val named = folder("named", "f", order = 1).copy(
            h80DrawerPosition = com.freezer.mobile.data.api.FridgeDrawerPositionDto("f", 0),
        )
        val mapped = FridgeStructureMapper(snapshot(fridge, listOf(named), emptyList())).map("f")!!
        val drawers = (mapped.layout as FridgeLayout.Drawers).drawers
        assertEquals(listOf("named", "架 2"), drawers.map { it.name })
        assertEquals(listOf("named", null), drawers.map { it.folderId })
        assertEquals(named.id, drawers[0].folderId)
        // Root folder index drives the folder colour dot.
        assertEquals(0, drawers[0].folderColorIndex)
        assertEquals(-1, drawers[1].folderColorIndex)
    }

    @Test
    fun `h80 synthesises every configured rack even with one mapped folder`() {
        // Real data: h80Drawers drives the rack count (deploy-package: h80Drawers || 6), so a
        // fridge configured with 4 racks shows 4 rows even though only ONE folder carries an
        // h80DrawerPosition. The other three are unnamed 架 N placeholders, not hidden racks.
        val fridge = folder("f", type = "fridge", spec = "h80").copy(
            h80Drawers = 4, h80SlotCount = 10, h80DrawerSlots = listOf(10, 10, 10, 10),
        )
        val mappedFolder = folder("左上1", "f", order = 1).copy(
            h80DrawerPosition = com.freezer.mobile.data.api.FridgeDrawerPositionDto("f", 0),
        )
        val box = box("NO1 lzp cells", "左上1")
        val mapped = FridgeStructureMapper(snapshot(fridge, listOf(mappedFolder), listOf(box))).map("f")!!
        val drawers = (mapped.layout as FridgeLayout.Drawers).drawers
        assertEquals(4, drawers.size)
        assertEquals(listOf("左上1", "架 2", "架 3", "架 4"), drawers.map { it.name })
        // Every rack gets the real slot count, not a hard-coded 10 or 1.
        assertEquals(List(4) { 10 }, drawers.map { it.slots.size })
        assertEquals("NO1 lzp cells", drawers[0].slots[0].box?.id)
        assertTrue(drawers.drop(1).all { drawer -> drawer.slots.all { it.box == null } })
    }

    @Test
    fun `h80 structural drawer folder is not mapped`() {        val fridge = folder("f", type = "fridge", spec = "h80").copy(h80Drawers = 1, h80DrawerSlots = listOf(2))
        // deploy-package isH80StructuralFolder() rejects displayType == "drawer".
        val structural = folder("drawer", "f", "drawer", order = 1).copy(
            h80DrawerPosition = com.freezer.mobile.data.api.FridgeDrawerPositionDto("f", 0),
        )
        val mapped = FridgeStructureMapper(snapshot(fridge, listOf(structural), emptyList())).map("f")!!
        val drawer = (mapped.layout as FridgeLayout.Drawers).drawers.single()
        assertEquals("架 1", drawer.name)
        assertNull(drawer.folderId)
    }

    // ------------------------------------------------------ lowtemp zone order

    private fun lowtempFridge(zones: List<FridgeZoneConfigDto>) =
        folder("f", type = "fridge", spec = "lowtemp").copy(fridgeTemperature = -20, tierCount = 2, fridgeZones = zones)

    @Test
    fun `lowtemp zones follow the configs array order not the folder sortOrder`() {
        // Regression: the server says 4℃ -> 0℃ -> -20℃ while the zone folders sort
        // 4℃ -> -20℃ -> 0℃. Rendering by folder sortOrder produced 4 -> -20 -> 0.
        val configs = listOf(
            FridgeZoneConfigDto("z4", "4℃ 冷藏区", 4, 2),
            FridgeZoneConfigDto("z0", "0℃ 冰点区", 0, 2),
            FridgeZoneConfigDto("zm20", "-20℃ 冷冻区", -20, 2),
        )
        val zoneFolders = listOf(
            folder("f_z4", "f", "zone", order = 1).copy(fridgeZoneId = "z4"),
            folder("f_zm20", "f", "zone", order = 2).copy(fridgeZoneId = "zm20"),
            folder("f_z0", "f", "zone", order = 3).copy(fridgeZoneId = "z0"),
        )
        val mapped = FridgeStructureMapper(snapshot(lowtempFridge(configs), zoneFolders, emptyList())).map("f")!!
        val zones = (mapped.layout as FridgeLayout.Zones).zones
        assertEquals(listOf("z4", "z0", "zm20"), zones.map { it.id })
        assertEquals(listOf(4, 0, -20), zones.map { it.temperatureC })
    }

    @Test
    fun `lowtemp zone folders missing from configs go last in folder order`() {
        val configs = listOf(
            FridgeZoneConfigDto("z4", "4℃ 冷藏区", 4, 1),
            FridgeZoneConfigDto("zm20", "-20℃ 冷冻区", -20, 1),
        )
        val zoneFolders = listOf(
            folder("f_zm20", "f", "zone", order = 1).copy(fridgeZoneId = "zm20"),
            folder("f_stray_b", "f", "zone", order = 2).copy(fridgeZoneId = "stray-b"),
            folder("f_z4", "f", "zone", order = 3).copy(fridgeZoneId = "z4"),
            folder("f_stray_a", "f", "zone", order = 4).copy(fridgeZoneId = "stray-a"),
        )
        val mapped = FridgeStructureMapper(snapshot(lowtempFridge(configs), zoneFolders, emptyList())).map("f")!!
        val zones = (mapped.layout as FridgeLayout.Zones).zones
        // Configured zones first in array order, then the unmapped folders by sortOrder.
        assertEquals(listOf("z4", "zm20", "stray-b", "stray-a"), zones.map { it.id })
    }

    @Test
    fun `lowtemp mapped zone folder name wins over the configured label`() {
        val configs = listOf(FridgeZoneConfigDto("z4", "配置里的名字", 4, 1))
        val zoneFolders = listOf(folder("f_z4", "f", "zone", order = 1).copy(fridgeZoneId = "z4", name = "文件夹名字"))
        val mapped = FridgeStructureMapper(snapshot(lowtempFridge(configs), zoneFolders, emptyList())).map("f")!!
        assertEquals("文件夹名字", (mapped.layout as FridgeLayout.Zones).zones.single().name)
    }
}
