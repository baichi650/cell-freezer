package com.freezer.mobile.data.mapper

import com.freezer.mobile.data.api.BootstrapResponse
import com.freezer.mobile.data.api.BoxPayload
import com.freezer.mobile.data.api.FolderDto
import com.freezer.mobile.data.api.FridgeZoneConfigDto
import com.freezer.mobile.ui.component.fridge.FridgeBoxUi
import com.freezer.mobile.ui.component.fridge.FridgeDrawerUi
import com.freezer.mobile.ui.component.fridge.FridgeLayerUi
import com.freezer.mobile.ui.component.fridge.FridgeLayout
import com.freezer.mobile.ui.component.fridge.FridgeRackUi
import com.freezer.mobile.ui.component.fridge.FridgeShelfUi
import com.freezer.mobile.ui.component.fridge.FridgeSlotUi
import com.freezer.mobile.ui.component.fridge.FridgeSpec
import com.freezer.mobile.ui.component.fridge.FridgeTrayUi
import com.freezer.mobile.ui.component.fridge.FridgeUi
import com.freezer.mobile.ui.component.fridge.FridgeZoneUi

/**
 * Converts an authoritative bootstrap snapshot into the read-only fridge UI model.
 *
 * Physical indices stay zero-based. Stored positions take precedence over folder
 * inheritance. A malformed position never displaces a valid one and unplaceable
 * boxes remain in unmappedBoxes. No server data or positions are mutated here.
 * Type detection is explicit: names are not treated as fridge specifications.
 */
class FridgeStructureMapper(
    folders: List<FolderDto>,
    private val rawBoxes: Map<String, BoxPayload>,
) {
    constructor(snapshot: BootstrapResponse) : this(snapshot.folders, snapshot.boxesFull)

    private val byId = folders.filter { it.id.isNotBlank() }.associateBy { it.id }
    private val boxesById = rawBoxes.filterKeys { it.isNotBlank() }
        .filterValues { !it.noAccess && !it.placeholder }
        // Resolve the folder breadcrumb ONCE per box here rather than at render time.
        .mapValues { (id, box) -> box.toUi(id, folderPathOf(box.folderId)) }
    private val folderComparator = compareBy<FolderDto>(
        { it.sortOrder ?: Int.MAX_VALUE }, { it.name }, { it.id },
    )
    private val children: Map<String?, List<FolderDto>> = byId.values
        .groupBy { it.parentId?.takeIf(byId::containsKey) }
        .mapValues { (_, rows) -> rows.sortedWith(folderComparator) }
    private val orderedFolders = buildList {
        val emitted = HashSet<String>()
        fun walk(folder: FolderDto) {
            if (!emitted.add(folder.id)) return
            add(folder)
            children[folder.id].orEmpty().forEach(::walk)
        }
        children[null].orEmpty().forEach(::walk)
        byId.values.sortedWith(folderComparator).forEach(::walk)
    }
    private val order = orderedFolders.mapIndexed { index, folder -> folder.id to index }.toMap()
    private val boxesByFolder = boxesById.entries
        .mapNotNull { (id, box) -> rawBoxes[id]?.folderId?.let { folderId -> Triple(folderId, id, box) } }
        .groupBy({ it.first }, { it.second to it.third })

    fun mapAll(): List<FridgeUi> = orderedFolders
        .filter { it.fridgeSpec != null && (it.displayType == null || it.displayType == "fridge") }
        .mapNotNull { map(it.id) }

    fun map(fridgeId: String): FridgeUi? {
        val fridge = byId[fridgeId]?.takeUnless { it.noAccess || it.placeholder } ?: return null
        val spec = FridgeSpec.fromServer(fridge.fridgeSpec) ?: return null
        if (fridge.displayType != null && fridge.displayType != "fridge") return null
        val temperature = when (spec) {
            FridgeSpec.M80, FridgeSpec.H80 -> -80
            FridgeSpec.LN2 -> -196
            FridgeSpec.LOWTEMP -> normalizeTemperature(fridge.fridgeTemperature)
        }
        val mapped = when (spec) {
            FridgeSpec.M80 -> mapM80(fridgeId)
            FridgeSpec.H80 -> mapH80(fridgeId)
            FridgeSpec.LOWTEMP -> mapLowtemp(fridgeId)
            FridgeSpec.LN2 -> mapLn2(fridgeId)
        }
        return FridgeUi(
            id = fridgeId,
            name = fridge.name.ifBlank { fridgeId },
            spec = spec,
            temperatureC = temperature,
            layout = mapped.layout,
            unmappedBoxes = mapped.unmapped,
            // Only a 立式 freezer pads its bands; every other spec draws its slots anyway.
            tierCount = if (spec == FridgeSpec.M80) (fridge.tierCount ?: 0).coerceIn(0, 12) else 0,
        )
    }

    private data class MappedLayout(val layout: FridgeLayout, val unmapped: List<FridgeBoxUi>)

    // -------------------------------------------------------------- H80

    /**
     * Mirrors deploy-package `buildH80FridgeStructure()`.
     *
     * deploy-package labels this level 架 (its settings panel reads `＋ 添加架` and
     * `总格位`), so each card is named after the folder mapped through `h80DrawerPosition`
     * and falls back to `架 N`. [FridgeDrawerUi.slots] are the fixed 格位.
     *
     * A folder only maps when it is NOT structural: `isH80StructuralFolder()` rejects
     * `displayType` of fridge/zone/tier/drawer/shelf/rack (and any folder below such an
     * ancestor), which is exactly what [isStructural] implements — a 架 folder added from
     * the settings panel is a plain folder and therefore maps.
     */
    private fun mapH80(fridgeId: String): MappedLayout {
        val count = clamp(byId.getValue(fridgeId).h80Drawers ?: 6, 1, 20)
        val descendants = descendants(fridgeId)
        val mapped = linkedMapOf<Int, FolderDto>()
        orderedFolders.forEach { folder ->
            val position = folder.h80DrawerPosition ?: return@forEach
            if (folder.id !in descendants || position.fridgeId != fridgeId) return@forEach
            if (position.drawerIndex !in 0 until count || isStructural(folder, fridgeId)) return@forEach
            mapped.putIfAbsent(position.drawerIndex, folder)
        }
        fun mappedDrawer(folderId: String): Int? {
            var current: String? = folderId
            val seen = HashSet<String>()
            while (current != null && current != fridgeId && seen.add(current)) {
                val folder = byId[current] ?: break
                mapped.forEach { (index, mappedFolder) ->
                    if (mappedFolder.id == current) return index
                }
                current = folder.parentId
            }
            return null
        }
        val counts = IntArray(count) { index ->
            val raw = byId.getValue(fridgeId).h80DrawerSlots.getOrNull(index)
                ?: byId.getValue(fridgeId).h80SlotCount ?: 10
            clamp(raw, 1, 40)
        }
        val slots = Array(count) { arrayOfNulls<FridgeBoxUi>(counts[it]) }
        val pending = ArrayList<Pair<FridgeBoxUi, Int?>>()
        val unmapped = ArrayList<FridgeBoxUi>()
        orderedBoxes(descendants).forEach { (_, box) ->
            val position = rawBoxes[box.id]?.h80Position?.takeIf { it.drawerIndex >= 0 && it.slotIndex >= 0 }
            val mappedIndex = mappedDrawer(rawBoxes[box.id]?.folderId.orEmpty())
            val index = position?.drawerIndex?.takeIf { position.fridgeId == fridgeId && it in 0 until count }
            if (index != null && position.slotIndex < slots[index].size && slots[index][position.slotIndex] == null &&
                (mappedIndex == null || mappedIndex == index)
            ) {
                slots[index][position.slotIndex] = box
            } else {
                // Match deploy-package: retry within the mapped drawer, or the
                // stored drawer when there is no folder mapping. An invalid stored
                // position never sends the box to an unrelated drawer.
                pending += box to (mappedIndex ?: index)
            }
        }
        pending.forEach { item ->
            val drawer = item.second?.takeIf { it in 0 until count }
            val slot = drawer?.let { slots[it].indexOfFirst { value -> value == null } } ?: -1
            if (drawer != null && slot >= 0) slots[drawer][slot] = item.first else unmapped += item.first
        }
        return MappedLayout(FridgeLayout.Drawers(List(count) { index ->
            val folder = mapped[index]
            FridgeDrawerUi(
                id = "$fridgeId::drawer-$index",
                // 架 N is deploy-package's fallback (drawer.name = String(di + 1)); a mapped
                // folder wins because that folder IS the rack the user named.
                name = folder?.name?.ifBlank { null } ?: "架 ${index + 1}",
                folderId = folder?.id,
                folderColorIndex = folder?.let(::rootColorIndexOf) ?: -1,
                slots = slots[index].mapIndexed { slot, box -> FridgeSlotUi(slot, box) },
            )
        }), unmapped)
    }

    /**
     * Index of the folder's ROOT ancestor among the root folders, for
     * `WebColorSemantics.folderColor`. -1 when the chain is broken.
     */
    private fun rootColorIndexOf(folder: FolderDto): Int {
        val roots = children[null].orEmpty().map { it.id }
        var current: String? = folder.id
        var last: String? = null
        val seen = HashSet<String>()
        while (current != null && seen.add(current)) {
            last = current
            val parent = byId[current]?.parentId?.takeIf { it.isNotBlank() } ?: break
            current = parent
        }
        return last?.let(roots::indexOf) ?: -1
    }

    // -------------------------------------------------------------- LN2

    /**
     * Liquid-nitrogen tank: 架 -> 格位 -> 容器.
     *
     * Candidate containers are EVERY container in the fridge subtree, INCLUDING those whose
     * `folderId` is the fridge root itself. Real backups store LN2 containers on the fridge
     * folder (not inside a rack folder), and the previous version only looked inside racks —
     * `rackOf(fridgeId)` returns null by design — so those containers vanished: the header
     * read "0 容器" and every 格位 showed as empty.
     *
     * Container order follows deploy-package `getLn2OrderedBoxIds` semantics: `sortOrder`,
     * then name, then id, so the fill order into 格位 1..N is deterministic and matches the
     * web client. Stored `ln2Position` still wins; a box that owns a rack stays in that rack
     * (a full owning rack never overflows into another rack).
     */
    private fun mapLn2(fridgeId: String): MappedLayout {
        val racks = orderedFolders.filter {
            it.parentId == fridgeId && it.displayType == "rack" && !it.noAccess && !it.placeholder
        }
        val rackIds = racks.mapTo(HashSet()) { it.id }
        val fridgeFolder = byId[fridgeId]
        val slots = racks.associate { rack ->
            // Rack-level ln2SlotCount, else the fridge's, else 6 (deploy-package default).
            val raw = rack.ln2SlotCount ?: fridgeFolder?.ln2SlotCount ?: 6
            rack.id to arrayOfNulls<FridgeBoxUi>(clamp(raw, 1, 40))
        }
        fun rackOf(folderId: String): String? {
            var current: String? = folderId
            val seen = HashSet<String>()
            while (current != null && seen.add(current)) {
                if (current in rackIds) return current
                if (current == fridgeId) break
                current = byId[current]?.parentId
            }
            return null
        }
        // Every container in the fridge subtree, including ones sitting on the fridge root.
        // descendants() already contains fridgeId itself, so `orderedBoxes` covers both the
        // "on the fridge" and "inside a rack folder" shapes in sortOrder/name/id order.
        val records = LinkedHashMap<String, FridgeBoxUi>()
        orderedBoxes(descendants(fridgeId)).forEach { (id, box) -> records.putIfAbsent(id, box) }
        // Keep a manually positioned box discoverable when an older client moved
        // its folder outside the rack subtree. Only positions naming an existing
        // rack of this fridge are considered; deleted racks never capture a box.
        boxesById.values.sortedBy { it.id }.forEach { box ->
            val position = rawBoxes[box.id]?.ln2Position
            if (position?.fridgeId == fridgeId && position.rackId in rackIds) records.putIfAbsent(box.id, box)
        }
        val pending = ArrayList<Pair<FridgeBoxUi, String?>>()
        val unmapped = ArrayList<FridgeBoxUi>()
        records.values.forEach { box ->
            val position = rawBoxes[box.id]?.ln2Position?.takeIf { it.slotIndex >= 0 }
            val rack = position?.rackId?.takeIf { position.fridgeId == fridgeId && it in rackIds }
            if (rack != null && position.slotIndex < slots.getValue(rack).size &&
                slots.getValue(rack)[position.slotIndex] == null
            ) {
                slots.getValue(rack)[position.slotIndex] = box
            } else {
                // Duplicate/out-of-range positions can be repaired into a free
                // slot of the same rack. A box without an owning rack may use the
                // first free rack, but an owning full rack must never overflow
                // into another rack. This mirrors buildLn2FridgeStructure().
                pending += box to (rack ?: rackOf(rawBoxes[box.id]?.folderId.orEmpty()))
            }
        }
        pending.forEach { item ->
            val targets = item.second?.let(::listOf) ?: racks.map { it.id }
            var placed = false
            for (rack in targets) {
                val index = slots.getValue(rack).indexOfFirst { it == null }
                if (index >= 0) {
                    slots.getValue(rack)[index] = item.first
                    placed = true
                    break
                }
            }
            if (!placed) unmapped += item.first
        }
        return MappedLayout(FridgeLayout.Racks(racks.map { rack ->
            FridgeRackUi(
                id = rack.id,
                name = rack.name.ifBlank { rack.id },
                slots = slots.getValue(rack.id).mapIndexed { index, box -> FridgeSlotUi(index, box) },
            )
        }), unmapped)
    }

    // -------------------------------------------------------------- M80

    /**
     * Mirrors deploy-package `buildFridgeStructure()` for the upright -80 freezer.
     *
     * 冰箱 -> 层 -> 架 -> 抽屉 -> 容器, exactly the nesting the web client renders:
     *
     *  * 层 = every `displayType == "tier"` folder in the fridge SUBTREE (not just direct
     *    children), ordered by `tierIndex` then `sortOrder`.
     *  * 架 = `displayType == "rack"`, grouped under its nearest tier-or-fridge ancestor by
     *    walking `parentId` up (deploy-package does the same and also lets the fridge
     *    folder itself own racks: `drawerIds` contains `fid === fridgeFid`).
     *  * 抽屉 = the rack's `rackDrawerColCounts` (or `rackDrawerCols` x `rackDrawerRows`),
     *    summed into `drawerCount`, column-major.
     *  * 容器 = `rackDrawerBoxCount` containers per drawer.
     *
     * The fridge itself is NOT shown as a layer: `getM80TierBuckets()` folds an implicit,
     * tierIndex-less drawer into an existing layer bucket, so racks hanging directly under
     * the fridge merge into a real 层 instead of producing a ghost "0 个冻存架" card.
     * Only when the fridge has no tier folders at all does the fridge folder become the
     * single visible layer (otherwise its racks would be unreachable).
     */
    private fun mapM80(fridgeId: String): MappedLayout {
        val scope = descendants(fridgeId)
        val roleOf = HashMap<String, String?>()
        scope.forEach { id -> byId[id]?.let { roleOf[id] = fridgeFolderRole(it) } }
        // deploy-package getFridgeFolderRole(): a 层 is ANY folder whose role is 'tier'. That
        // includes explicit tier/shelf/drawer folders AND plain folders that hang DIRECTLY
        // under the fridge (or a zone). Requiring displayType == "tier" silently demoted real
        // layers such as "第四层(病毒 菌液库)" — a plain folder — so every rack of the freezer
        // collapsed into one bogus band named after the fridge.
        val tierFolders = orderedFolders
            .filter { it.id in scope && roleOf[it.id] == "tier" }
            .sortedWith(
                compareBy(
                    { it.tierIndex?.takeIf { index -> index >= 1 } ?: Int.MAX_VALUE },
                    { it.sortOrder ?: Int.MAX_VALUE },
                    { order[it.id] ?: Int.MAX_VALUE },
                ),
            )
        // Rack ownership: nearest tier (by ROLE, not displayType) ancestor, else the fridge.
        val ownerOf = HashMap<String, String>()
        orderedFolders.forEach { rack ->
            if (rack.displayType != "rack" || rack.id !in scope) return@forEach
            var current: String? = rack.parentId
            val seen = HashSet<String>()
            while (current != null && seen.add(current)) {
                val folder = byId[current] ?: break
                if (folder.id == fridgeId || roleOf[current] == "tier") {
                    ownerOf[rack.id] = folder.id
                    break
                }
                current = folder.parentId
            }
        }
        val buckets = tierFolders.map { it.id to ArrayList<FolderDto>() }.toMutableList()
        val directRacks = ArrayList<FolderDto>()
        orderedFolders.forEach { rack ->
            if (rack.displayType != "rack" || rack.id !in scope) return@forEach
            val owner = ownerOf[rack.id]
            val bucket = buckets.firstOrNull { it.first == owner }
            if (bucket != null) bucket.second += rack else directRacks += rack
        }
        // Fold fridge-owned racks into a real layer, matching getM80TierBuckets(): the
        // first layer without racks, else the last layer.
        if (directRacks.isNotEmpty()) {
            if (buckets.isEmpty()) {
                buckets += fridgeId to directRacks
            } else {
                val target = buckets.firstOrNull { it.second.isEmpty() } ?: buckets.last()
                target.second += directRacks
            }
        }
        val allAssigned = HashSet<String>()
        val shelves = buckets.map { (shelfId, rackFolders) ->
            val folder = byId[shelfId]
            val racks = rackFolders
                // Keep the visible order stable and tree-ordered, as the web client does.
                .sortedWith(compareBy({ it.sortOrder ?: Int.MAX_VALUE }, { order[it.id] ?: Int.MAX_VALUE }))
                .distinctBy { it.id }
                .map { rack -> mapM80Rack(fridgeId, shelfId, rack, allAssigned) }
            FridgeShelfUi(
                id = shelfId,
                name = folder?.name?.ifBlank { null } ?: shelfId,
                racks = racks,
                tierIndex = folder?.tierIndex?.coerceAtLeast(0) ?: 0,
            )
        }
        val unmapped = orderedBoxes(scope).map { it.second }.filter { it.id !in allAssigned }
        return MappedLayout(FridgeLayout.Shelves(shelves), unmapped)
    }

    private fun mapM80Rack(
        fridgeId: String,
        shelfId: String,
        rackFolder: FolderDto,
        assigned: MutableSet<String>,
    ): FridgeRackUi {
        // deploy-package: rackDrawerColCounts wins; otherwise rackDrawerCols columns of
        // rackDrawerRows drawers each.
        val colCounts = rackFolder.rackDrawerColCounts.ifEmpty {
            List(clamp(rackFolder.rackDrawerCols ?: 2, 1, 20)) { clamp(rackFolder.rackDrawerRows ?: 2, 1, 20) }
        }.map { clamp(it, 1, 20) }
        val count = colCounts.sum().coerceAtLeast(1)
        val boxesPerDrawer = clamp(rackFolder.rackDrawerBoxCount ?: 4, 1, 20)
        val mapped = linkedMapOf<Int, FolderDto>()
        orderedFolders.forEach { folder ->
            val position = folder.rackPosition ?: return@forEach
            if (position.fridgeId == fridgeId && position.drawerId == shelfId && position.rackId == rackFolder.id &&
                position.drawerIndex in 0 until count && folder.id != rackFolder.id
            ) mapped.putIfAbsent(position.drawerIndex, folder)
        }
        // A mapped drawer folder may declare its own container count; depth 1 everywhere
        // means the rack stores boxes directly and each drawer is one container slot.
        val direct = boxesPerDrawer == 1 && mapped.values.all {
            clamp(it.rackDrawerBoxCount ?: rackFolder.rackDrawerBoxCount ?: 4, 1, 20) <= 1
        }
        val content = Array(count) { arrayListOf<FridgeBoxUi>() }
        val candidates = boxesById.values.sortedBy { it.id }.filter { box ->
            val raw = rawBoxes[box.id]
            val position = raw?.rackPosition
            val ownFridge = raw?.folderId?.let(::nearestFridge) == fridgeId
            val belongsToAnotherRack = position?.fridgeId == fridgeId && position.rackId != rackFolder.id &&
                byId[position.rackId]?.displayType == "rack"
            !belongsToAnotherRack && (
                (position?.fridgeId == fridgeId && position.rackId == rackFolder.id) ||
                    (ownFridge && position == null && isInsideRack(raw?.folderId, rackFolder.id, fridgeId))
            )
        }
        fun ancestorTarget(folderId: String?): Int? {
            var current = folderId
            val seen = HashSet<String>()
            while (current != null && seen.add(current)) {
                mapped.forEach { (index, folder) -> if (folder.id == current) return index }
                current = byId[current]?.parentId
            }
            return null
        }
        // Container order used to sort a drawer's contents, matching deploy-package's
        // `boxOrder`: folders in visible tree order, containers by `sortOrder` within their
        // folder. Using the boxesById map's insertion order (or the id) produced the wrong
        // sequence — e.g. "2 黑猩猩腺病毒 / 1 病毒种子 / 2 张慧梨菌液-1".
        val boxOrder = HashMap<String, Int>()
        var nextOrder = 0
        orderedFolders.forEach { folder ->
            boxesByFolder[folder.id].orEmpty()
                .sortedWith(
                    compareBy(
                        { (boxId, _) -> rawBoxes[boxId]?.sortOrder ?: Int.MAX_VALUE },
                        { (_, box) -> box.name },
                        { (boxId, _) -> boxId },
                    ),
                )
                .forEach { (boxId, _) ->
                    if (boxOrder.putIfAbsent(boxId, nextOrder) == null) nextOrder += 1
                }
        }
        boxesById.values.sortedBy { it.id }.forEach { box ->
            if (boxOrder.putIfAbsent(box.id, nextOrder) == null) nextOrder += 1
        }
        candidates.forEach { box ->
            val position = rawBoxes[box.id]?.rackPosition
            // A STORED position always wins and is independent of drawer-folder mappings.
            // deploy-package reads `rack.drawers[pos.drawerIndex]` straight from the stored
            // value; requiring a mapped folder here discarded every position on a rack that
            // has no drawer folders, which collapsed 4 positioned boxes into "1/2 and 3/2".
            // `drawerId` is intentionally NOT required: old positions may still name a
            // folder that has since moved, so rackId + drawerIndex are the identity.
            val stored = position?.takeIf { it.fridgeId == fridgeId && it.rackId == rackFolder.id }
            val storedIndex = stored?.drawerIndex?.takeIf { it in 0 until count }
            val target = ancestorTarget(rawBoxes[box.id]?.folderId)
            val slot = when {
                storedIndex != null -> storedIndex
                // direct boxes keep the desktop's overflow rule: a stored-but-out-of-range
                // drawer is pinned to the LAST one (before any mapped drawer is considered).
                direct && stored != null -> count - 1
                direct && target != null -> target
                // Unpositioned box that lives under this rack: first free drawer.
                direct -> FIRST_FREE_DRAWER
                // A non-direct rack never overflows into a drawer it does not own: with no
                // stored position and no mapped drawer ancestor the box is NOT in this rack.
                target != null -> target
                else -> NOT_IN_THIS_RACK
            }
            when (slot) {
                NOT_IN_THIS_RACK -> Unit // stays out of `assigned` -> unmappedBoxes
                FIRST_FREE_DRAWER -> {
                    val firstFree = content.indexOfFirst { it.isEmpty() }
                    content[if (firstFree >= 0) firstFree else count - 1] += box
                }
                else -> if (slot in 0 until count) content[slot] += box
            }
        }
        // Only boxes actually placed in this rack count as assigned; anything left over stays
        // out of `assigned`, so it is reported through unmappedBoxes and shown as
        // 未定位容器 exactly as the web client does.
        content.forEach { drawer ->
            drawer.sortWith(compareBy({ boxOrder[it.id] ?: Int.MAX_VALUE }, { it.id }))
            drawer.forEach { assigned += it.id }
        }
        return FridgeRackUi(
            id = rackFolder.id,
            name = rackFolder.name.ifBlank { rackFolder.id },
            rows = colCounts.maxOrNull() ?: 1,
            cols = colCounts.size,
            tierIndex = byId[shelfId]?.tierIndex?.coerceAtLeast(0) ?: 0,
            boxesPerDrawer = boxesPerDrawer,
            drawerColCounts = colCounts,
            directBoxMode = direct,
            drawerFolderNames = mapped.mapValues { (_, folder) -> folder.name.ifBlank { folder.id } },
            // M80 positions are column-major and each column can have a
            // different number of physical drawers.
            slots = colCounts.flatMapIndexed { col, rows ->
                val offset = colCounts.take(col).sum()
                List(rows) { row -> FridgeSlotUi(offset + row, content[offset + row]) }
            },
        )
    }

    // -------------------------------------------------------------- low temp

    private data class Zone(
        val id: String,
        val name: String,
        val temperature: Int,
        val split: Set<Int>,
        val folderId: String?,
        val layers: List<Layer>,
    )
    private data class Layer(val id: String, val name: String, val tier: Int, val folderId: String?)

    /**
     * Low-temperature fridge: 温区 -> 层 -> 抽屉 -> 容器.
     *
     * Zone ORDER is server-authoritative: deploy-package sorts zone records by
     * `zoneConfigOrder`, i.e. the index inside the `fridgeZones` ARRAY (see
     * `getLowtempZoneConfigs()` + `zoneConfigOrder` in `buildLowtempFridgeStructure()`).
     * The zone FOLDER's `sortOrder` is NOT the order — using it made a fridge configured
     * as 4℃ → 0℃ → -20℃ render as 4℃ → -20℃ → 0℃.
     *
     * Zone folders that the configs array does not mention stay visible AFTER the
     * configured zones, in folder `sortOrder` order (deploy-package gives those the
     * `?? 9999` order sentinel).
     */
    private fun mapLowtemp(fridgeId: String): MappedLayout {
        val fallback = normalizeTemperature(byId.getValue(fridgeId).fridgeTemperature)
        val configs = normalizeZones(byId.getValue(fridgeId).fridgeZones, fallback, byId.getValue(fridgeId).tierCount ?: 4)
        // children[] is already folderComparator-sorted (sortOrder, name, id), which is
        // exactly the deploy-package order for zone folders absent from the configs array.
        val zoneFolders = children[fridgeId].orEmpty().filter { it.displayType == "zone" && !it.fridgeZoneId.isNullOrBlank() }
        val folderByZoneId = LinkedHashMap<String, FolderDto>()
        zoneFolders.forEach { folder -> folderByZoneId.putIfAbsent(folder.fridgeZoneId!!, folder) }
        val used = HashSet<String>()
        val zoneRecords = ArrayList<Pair<FridgeZoneConfigDto, String?>>()
        configs.forEach { config ->
            if (!used.add(config.id)) return@forEach
            val folder = folderByZoneId[config.id]
            // A mapped folder's name wins over the configured label, as in
            // getLowtempZoneConfigs(): the folder IS what the user named.
            zoneRecords += config.copy(name = folder?.name?.ifBlank { null } ?: config.name) to folder?.id
        }
        zoneFolders.forEach { folder ->
            val id = folder.fridgeZoneId!!
            if (!used.add(id)) return@forEach
            zoneRecords += FridgeZoneConfigDto(id, folder.name, fallback, 4) to folder.id
        }
        val legacy = children[fridgeId].orEmpty().filter { it.displayType != "zone" && it.displayType != "rack" }.toMutableList()
        val zones = zoneRecords.map { (config, folderId) ->
            val layerFolders = if (folderId != null) {
                children[folderId].orEmpty().filter { it.displayType !in setOf("fridge", "zone", "rack") }
                    .sortedWith(compareBy({ it.sortOrder ?: Int.MAX_VALUE }, { it.tierIndex ?: Int.MAX_VALUE }, { order[it.id] ?: Int.MAX_VALUE }))
            } else {
                val explicit = legacy.filter { it.fridgeZoneId == config.id }
                val selected = explicit.ifEmpty { legacy.filter { it.fridgeZoneId.isNullOrBlank() }.take(config.tierCount ?: 4) }
                legacy.removeAll(selected.toSet())
                selected
            }
            val visibleCount = clamp(maxOf(config.tierCount ?: 4, layerFolders.size, layerFolders.maxOfOrNull { it.tierIndex ?: 0 } ?: 0), 1, 12)
            val taken = HashSet<Int>()
            val byTier = linkedMapOf<Int, FolderDto>()
            layerFolders.forEach { folder ->
                var index = folder.tierIndex?.takeIf { it in 1..visibleCount }
                if (index == null || index in taken) index = (1..visibleCount).firstOrNull { it !in taken } ?: 1
                taken += index
                byTier[index] = folder
            }
            val layers = (1..visibleCount).map { tier ->
                val folder = byTier[tier]
                // A synthesised layer (no folder backing it) is named "第 N 层" so it reads in
                // the same style as real folder names like "第四层"; a bare "1"/"2"/"3" looked
                // like a stray index next to them.
                Layer(folder?.id ?: "$fridgeId::${config.id}::tier-$tier", folder?.name?.ifBlank { null } ?: "第 $tier 层", tier, folder?.id)
            }
            Zone(config.id, config.name, normalizeTemperature(config.temperature ?: fallback), config.splitLayers.toSet(), folderId, layers)
        }
        val currentLayers = zones.flatMap { it.layers }.mapTo(HashSet()) { it.id }
        val assigned = HashSet<String>()
        val uiZones = zones.map { zone ->
            val virtualFallback = zone.layers.firstOrNull { it.folderId == null }
            val layers = zone.layers.map { layer ->
                val ids = LinkedHashSet<String>()
                fun position(boxId: String) = rawBoxes[boxId]?.lowtempPosition?.takeIf {
                    it.fridgeId == fridgeId && it.layerId in currentLayers && it.drawerIndex >= 0
                }
                fun ownsByFolder(boxId: String): Boolean {
                    val pos = position(boxId) ?: return true
                    return pos.zoneId == zone.id && pos.layerId == layer.id
                }
                if (layer.folderId != null) {
                    descendants(layer.folderId).forEach { folder ->
                        orderedBoxes(listOf(folder)).map { it.first }.filter(::ownsByFolder).forEach(ids::add)
                    }
                } else {
                    boxesById.keys.sorted().filter { boxId ->
                        val pos = position(boxId)
                        pos?.zoneId == zone.id && pos.layerId == layer.id
                    }.forEach(ids::add)
                    if (virtualFallback == layer) {
                        // Generic boxes at the zone (when present) or fridge root
                        // remain discoverable until assigned a physical position.
                        orderedBoxes(listOfNotNull(zone.folderId, fridgeId)).map { it.first }
                            .filter { position(it) == null }.forEach(ids::add)
                    }
                }
                val trays = if (layer.tier in zone.split) 2 else 1
                val drawers = List(trays) { mutableListOf<FridgeBoxUi>() }
                val pending = ArrayList<FridgeBoxUi>()
                ids.forEach { id ->
                    val pos = position(id)
                    if (pos != null && pos.zoneId == zone.id && pos.layerId == layer.id && pos.drawerIndex < trays) {
                        drawers[pos.drawerIndex] += boxesById.getValue(id)
                    } else pending += boxesById.getValue(id)
                }
                pending.forEachIndexed { index, box -> drawers[index % trays] += box }
                drawers.forEach { it.sortWith(compareBy({ box -> rawBoxes[box.id]?.lowtempPosition?.order ?: Int.MAX_VALUE }, { it.id })) }
                assigned += ids
                FridgeLayerUi(layer.id, layer.name, layer.tier, drawers.mapIndexed { index, boxes ->
                    FridgeTrayUi("${layer.id}::drawer-$index", if (trays == 2) if (index == 0) "左侧抽屉" else "右侧抽屉" else "抽屉", boxes)
                })
            }
            FridgeZoneUi(zone.id, zone.name, zone.temperature, layers)
        }
        val unmapped = orderedBoxes(descendants(fridgeId)).map { it.second }.filter { it.id !in assigned }
        return MappedLayout(FridgeLayout.Zones(uiZones), unmapped)
    }

    private fun normalizeZones(raw: List<FridgeZoneConfigDto>, fallback: Int, fallbackTiers: Int): List<FridgeZoneConfigDto> {
        if (raw.isEmpty()) return listOf(FridgeZoneConfigDto("zone-main", "冷冻区", fallback, fallbackTiers))
        var remaining = 12
        val ids = HashSet<String>()
        return raw.take(12).mapNotNull { zone ->
            if (remaining <= 0) return@mapNotNull null
            val tiers = clamp(zone.tierCount ?: fallbackTiers, 1, remaining)
            remaining -= tiers
            var id = zone.id.trim().ifBlank { "zone-${ids.size + 1}" }
            if (!ids.add(id)) id = "$id-${ids.size + 1}"
            ids += id
            zone.copy(id = id, tierCount = tiers, temperature = normalizeTemperature(zone.temperature ?: fallback),
                splitLayers = (zone.splitLayers.ifEmpty { if (zone.split) (1..tiers).toList() else emptyList() }).filter { it in 1..tiers }.distinct().sorted())
        }
    }

    // -------------------------------------------------------------- tree helpers

    private fun nearestFridge(folderId: String?): String? {
        var current = folderId
        val seen = HashSet<String>()
        while (current != null && seen.add(current)) {
            val folder = byId[current] ?: break
            if (FridgeSpec.fromServer(folder.fridgeSpec) != null &&
                (folder.displayType == null || folder.displayType == "fridge")
            ) return folder.id
            current = folder.parentId
        }
        return null
    }

    private fun descendants(id: String): Set<String> {
        val result = LinkedHashSet<String>()
        fun walk(folderId: String) {
            if (!result.add(folderId)) return
            children[folderId].orEmpty().forEach { walk(it.id) }
        }
        walk(id)
        return result
    }

    private fun orderedBoxes(folderIds: Collection<String>): List<Pair<String, FridgeBoxUi>> {
        val result = LinkedHashMap<String, FridgeBoxUi>()
        orderedFolders.filter { it.id in folderIds }.forEach { folder ->
            boxesByFolder[folder.id].orEmpty().sortedWith(compareBy({ rawBoxes[it.first]?.sortOrder ?: Int.MAX_VALUE }, { it.second.name }, { it.first }))
                .forEach { result.putIfAbsent(it.first, it.second) }
        }
        boxesById.values.sortedBy { it.id }.forEach { box ->
            if (rawBoxes[box.id]?.folderId in folderIds) result.putIfAbsent(box.id, box)
        }
        return result.map { it.key to it.value }
    }

    /**
     * deploy-package `getFridgeFolderRole(fid)`, used to decide what a folder MEANS in the
     * fridge hierarchy rather than trusting `displayType` alone.
     *
     * `tier`/`shelf`/`drawer` are all layers; a plain folder (no displayType) is a layer
     * when the nearest structural ancestor is a fridge or zone AND it sits exactly one level
     * below it. Deeper plain folders are 'deep' (drawer content), and anything under a
     * tier/rack ancestor is 'deep' too.
     */
    private fun fridgeFolderRole(folder: FolderDto): String? {
        val explicit = folder.displayType
        if (explicit == "fridge") return "fridge"
        // A folder with no displayType but with a fridge spec IS the fridge root.
        if (explicit == null && FridgeSpec.fromServer(folder.fridgeSpec) != null) return "fridge"
        if (explicit == "zone") return "zone"
        if (explicit == "tier" || explicit == "drawer" || explicit == "shelf") return "tier"
        if (explicit == "rack") return "rack"
        var depth = 1
        var current: String? = folder.parentId
        val seen = HashSet<String>()
        while (current != null && seen.add(current)) {
            val ancestor = byId[current] ?: break
            val ancestorType = ancestor.displayType
            if (ancestorType == "fridge" ||
                (ancestorType == null && FridgeSpec.fromServer(ancestor.fridgeSpec) != null)
            ) {
                return if (depth == 1) "tier" else "deep"
            }
            if (ancestorType == "zone") return if (depth == 1) "tier" else "deep"
            if (ancestorType == "tier" || ancestorType == "drawer" ||
                ancestorType == "shelf" || ancestorType == "rack"
            ) return "deep"
            current = ancestor.parentId
            depth += 1
        }
        return null
    }

    private fun isInsideRack(folderId: String?, rackId: String, fridgeId: String): Boolean {
        var current = folderId
        val seen = HashSet<String>()
        while (current != null && seen.add(current)) {
            if (current == rackId) return true
            val folder = byId[current] ?: break
            if (folder.id == fridgeId || folder.displayType in setOf("rack", "tier", "drawer", "shelf", "fridge")) return false
            current = folder.parentId
        }
        return false
    }

    private fun isStructural(folder: FolderDto, fridgeId: String): Boolean {
        if (folder.id == fridgeId || folder.displayType in setOf("fridge", "zone", "tier", "drawer", "shelf", "rack")) return true
        var parent = folder.parentId
        val seen = HashSet<String>()
        while (parent != null && parent != fridgeId && seen.add(parent)) {
            val ancestor = byId[parent] ?: break
            if (ancestor.displayType in setOf("fridge", "zone", "tier", "drawer", "shelf", "rack")) return true
            parent = ancestor.parentId
        }
        return false
    }

    private fun BoxPayload.toUi(id: String, folderPath: List<String> = emptyList()) = FridgeBoxUi(
        id = id,
        name = name.ifBlank { id },
        used = VialFields.occupiedCount(vials),
        capacity = (rows * cols).coerceAtLeast(0),
        accessible = !noAccess && !placeholder,
        folderPath = folderPath,
    )

    /**
     * Names from the root down to [folderId], inclusive.
     *
     * Used to give every container card a real breadcrumb: the fridge visualisation groups
     * boxes by physical position, so without this a user cannot tell WHICH folder a
     * container lives in. Cycle-safe; an unknown id yields an empty path.
     */
    private fun folderPathOf(folderId: String?): List<String> {
        if (folderId.isNullOrBlank()) return emptyList()
        val trail = ArrayList<String>()
        var current: String? = folderId
        val seen = HashSet<String>()
        while (current != null && seen.add(current)) {
            val folder = byId[current] ?: break
            trail += folder.name.ifBlank { folder.id }
            current = folder.parentId?.takeIf { it.isNotBlank() }
        }
        return trail.asReversed()
    }

    private companion object {
        fun clamp(value: Int, min: Int, max: Int) = value.coerceIn(min, max)
        fun normalizeTemperature(value: Int?) = value?.takeIf { it in setOf(-40, -20, 0, 4) } ?: -20

        /** Sentinel: a direct-box container with no stored drawer takes the first free one. */
        const val FIRST_FREE_DRAWER = -2

        /** Sentinel: the container does not belong to this rack at all. */
        const val NOT_IN_THIS_RACK = -3
    }
}
