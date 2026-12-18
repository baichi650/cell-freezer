package com.freezer.mobile.ui.screen.home

import com.freezer.mobile.data.db.BoxEntity
import com.freezer.mobile.data.db.FolderEntity
import kotlin.math.max

/**
 * Folder-tree geometry and workspace selection, as pure functions.
 *
 * Everything the drawer and the fridge workspace need to know about "where am I" lives
 * here rather than in the Composable, so it can be tested without Compose or Room:
 * building the tree, ordering siblings, auto-expanding ancestors, detecting a broken
 * `parentId` chain, and mapping the selected folder onto the shelves and boxes rendered
 * in the middle of the screen.
 */

/** One folder plus everything needed to draw it in the tree. */
data class FolderTreeNode(
    val folder: FolderEntity,
    val depth: Int,
    /** True when this folder has children the user could expand. */
    val hasChildren: Boolean,
    /** Number of containers directly inside this folder. */
    val boxCount: Int,
)

/**
 * Builds the depth-first, pre-order list the drawer renders.
 *
 * Only folders reachable from the root are included: an orphan (whose `parentId` points at
 * a folder the user cannot see, or at itself) is dropped rather than promoted, because
 * promoting it would invent a location the server never granted. Cycles are broken by
 * tracking the path, so a `a -> b -> a` loop can never recurse forever.
 */
fun buildFolderTree(
    folders: List<FolderEntity>,
    boxes: List<BoxEntity>,
    expanded: Set<String>,
    /** Optional slice: folders whose id is not in the set are dropped (see [foldersInScope]). */
    visibleIds: Set<String>? = null,
): List<FolderTreeNode> {
    if (folders.isEmpty()) return emptyList()

    val byId = folders.associateBy { it.id }
    val boxesPerFolder = boxes.groupingBy { it.folderId }.eachCount()
    val keep: (FolderEntity) -> Boolean = { visibleIds == null || it.id in visibleIds }

    val childrenByParent: Map<String?, List<FolderEntity>> = folders
        .filter { it.parentId.isNullOrBlank() || byId.containsKey(it.parentId) }
        .filter { it.parentId != it.id }
        .filter(keep)
        .groupBy { it.parentId?.takeIf { p -> p.isNotBlank() } }
        .mapValues { (_, list) -> list.sortedWith(folderComparator()) }

    val out = ArrayList<FolderTreeNode>(folders.size)

    fun visit(folder: FolderEntity, depth: Int, path: Set<String>) {
        if (folder.id in path) return // defensive: a cycle must never recurse
        val kids = childrenByParent[folder.id].orEmpty()
        out += FolderTreeNode(
            folder = folder,
            depth = depth,
            hasChildren = kids.isNotEmpty(),
            boxCount = boxesPerFolder[folder.id] ?: 0,
        )
        if (folder.id !in expanded) return
        val nextPath = path + folder.id
        for (kid in kids) visit(kid, depth + 1, nextPath)
    }

    for (root in childrenByParent[null].orEmpty()) visit(root, 0, emptySet())
    return out
}

/**
 * Effective visibility, exactly the desktop client's `effectiveItemVisibility()`:
 *
 * > 有效可见性：自身私密，或任一祖先私密（服务器端同规则）。
 *
 * The drawer previously tested `visibility == "private"` on each node in isolation, which is
 * NOT the server's rule and produced two bugs in opposite directions:
 *
 *  * a container marked 私密 that sits in a PUBLIC folder - the container was private but its
 *    folder was not, so the folder row was filtered out of 私密 and the container became
 *    unreachable ("已转为私密，但私密里看不到我的容器");
 *  * a container in a PRIVATE folder whose own flag is still "public" - it was filtered out of
 *    私密 (its own flag says public) and its folder was filtered out of 公开, so it appeared in
 *    neither slice.
 *
 * Inheritance fixes both: a node is private when it or ANY ancestor folder is private.
 */
fun FolderEntity.effectivePrivate(byId: Map<String, FolderEntity>): Boolean {
    var current: FolderEntity? = this
    val seen = HashSet<String>()
    while (current != null) {
        if (current.visibility == "private") return true
        if (!seen.add(current.id)) break
        current = current.parentId?.takeIf { it.isNotBlank() }?.let { byId[it] }
    }
    return false
}

/** Same rule for a container: its own flag OR any folder up its chain is private. */
fun BoxEntity.effectivePrivate(byId: Map<String, FolderEntity>): Boolean {
    if (visibility == "private") return true
    var current = byId[folderId]
    val seen = HashSet<String>()
    while (current != null) {
        if (current.visibility == "private") return true
        if (!seen.add(current.id)) break
        current = current.parentId?.takeIf { it.isNotBlank() }?.let { byId[it] }
    }
    return false
}

/**
 * True when [this] container belongs in the drawer's current visibility slice.
 *
 * Uses [effectivePrivate], so a container inherits its folder's privacy instead of answering
 * only for its own flag. The slice was previously applied to folder rows only, while the
 * container block below the tree ignored it - which is how containers showed up under 私密 even
 * though nothing about them is private. Both levels now answer to the same rule.
 */
fun BoxEntity.visibleIn(scope: FolderScope, folders: List<FolderEntity>): Boolean {
    if (scope == FolderScope.ALL) return true
    val private = effectivePrivate(folders.associateBy { it.id })
    return when (scope) {
        FolderScope.PUBLIC -> !private
        FolderScope.PRIVATE -> private
        FolderScope.ALL -> true
    }
}

/**
 * Folder rows to render for [scope], as an id set (empty = render everything).
 *
 * A slice is not just "folders whose flag matches": the user must be able to REACH the matching
 * containers, so every anchor (a matching folder, or a folder holding matching containers) is
 * emitted together with its whole ancestor chain. Without the ancestry a private container three
 * levels down would still be invisible - the branch that leads to it would be filtered out.
 */
fun foldersInScope(
    folders: List<FolderEntity>,
    boxes: List<BoxEntity>,
    scope: FolderScope,
): Set<String> {
    if (scope == FolderScope.ALL) return folders.mapTo(HashSet()) { it.id }
    val byId = folders.associateBy { it.id }
    val anchors = HashSet<String>()
    folders.forEach { folder ->
        val private = folder.effectivePrivate(byId)
        if (scope == FolderScope.PRIVATE && private) anchors += folder.id
        if (scope == FolderScope.PUBLIC && !private) anchors += folder.id
    }
    boxes.forEach { box ->
        val private = box.effectivePrivate(byId)
        val matches = if (scope == FolderScope.PRIVATE) private else !private
        if (matches && box.folderId.isNotBlank()) anchors += box.folderId
    }
    val out = HashSet<String>(anchors.size * 2)
    anchors.forEach { id ->
        var current: FolderEntity? = byId[id]
        val seen = HashSet<String>()
        while (current != null && seen.add(current.id)) {
            out += current.id
            current = current.parentId?.takeIf { it.isNotBlank() }?.let { byId[it] }
        }
    }
    return out
}

/** Containers of [folderId] in display order, ready to be nested under that folder. */
fun containersOfFolder(
    folderId: String,
    boxes: List<BoxEntity>,
    scope: FolderScope = FolderScope.ALL,
    folders: List<FolderEntity> = emptyList(),
): List<BoxEntity> = boxes
    .filter { it.folderId == folderId && it.visibleIn(scope, folders) }
    .sortedWith(compareBy({ it.name.lowercase() }, { it.id }))

/** Containers that live directly at the root (no folder). */
fun rootContainers(
    boxes: List<BoxEntity>,
    scope: FolderScope = FolderScope.ALL,
    folders: List<FolderEntity> = emptyList(),
): List<BoxEntity> = boxes
    .filter { it.folderId.isBlank() && it.visibleIn(scope, folders) }
    .sortedWith(compareBy({ it.name.lowercase() }, { it.id }))

/** Ancestors of [folderId], nearest last. Used to auto-expand the selected branch. */fun ancestorsOf(folderId: String?, folders: List<FolderEntity>): List<String> {
    if (folderId.isNullOrBlank()) return emptyList()
    val byId = folders.associateBy { it.id }
    val chain = ArrayList<String>()
    var current = byId[folderId]?.parentId
    val seen = HashSet<String>()
    while (!current.isNullOrBlank() && seen.add(current)) {
        chain += current
        current = byId[current]?.parentId
    }
    return chain.asReversed()
}

/** Root-to-target trail for the workspace path label. Empty for the root. */
fun breadcrumbOf(folderId: String?, folders: List<FolderEntity>): List<FolderEntity> {
    if (folderId.isNullOrBlank()) return emptyList()
    val byId = folders.associateBy { it.id }
    val trail = ArrayList<FolderEntity>()
    var current = byId[folderId]
    val seen = HashSet<String>()
    while (current != null && seen.add(current.id)) {
        trail += current
        current = current.parentId?.takeIf { it.isNotBlank() }?.let { byId[it] }
    }
    return trail.asReversed()
}

/**
 * Direct children of [folderId] (null = root), sorted.
 *
 * A child whose parent is not in the cache is excluded, matching [buildFolderTree].
 */
fun childFoldersOf(folderId: String?, folders: List<FolderEntity>): List<FolderEntity> {
    val ids = folders.mapTo(HashSet()) { it.id }
    return folders
        .filter { f ->
            val parent = f.parentId?.takeIf { it.isNotBlank() }
            parent == folderId?.takeIf { it.isNotBlank() } &&
                f.id != parent &&
                (parent == null || ids.contains(parent))
        }
        .sortedWith(folderComparator())
}

/** Containers directly inside [folderId], sorted by name. */
fun boxesInFolder(folderId: String?, boxes: List<BoxEntity>): List<BoxEntity> =
    boxes.filter { it.folderId == folderId }
        .sortedWith(compareBy({ it.name }, { it.id }))

/**
 * Resolves which folder the workspace should actually show.
 *
 * A selection can become stale three ways: the folder was deleted, the user lost access
 * to it (it is no longer in the cache), or it arrived as a `noAccess` placeholder. All
 * three fall back to the root instead of showing an empty workspace with a dead path.
 */
fun resolveSelection(selectedFolderId: String?, folders: List<FolderEntity>): String? {
    if (selectedFolderId.isNullOrBlank()) return null
    val match = folders.firstOrNull { it.id == selectedFolderId } ?: return null
    if (match.noAccess) return null
    return match.id
}

/** Aggregate occupancy for a set of containers. */
data class OccupancySummary(
    val boxes: Int,
    val samples: Int,
    val capacity: Int,
) {
    /** 0f..1f, safe when capacity is 0. */
    val ratio: Float
        get() = if (capacity <= 0) 0f else (samples.toFloat() / capacity).coerceIn(0f, 1f)
}

fun occupancyOf(boxes: List<BoxEntity>): OccupancySummary = OccupancySummary(
    boxes = boxes.size,
    samples = boxes.sumOf { max(0, it.sampleCount) },
    capacity = boxes.sumOf { max(0, it.capacity) },
)

/**
 * Subtree folder names matching [query], for the drawer's filter box.
 *
 * Case-insensitive substring match on the display name and the (possibly blank) English
 * name. Returns the matched ids plus the ids of their ancestors, because a match is not
 * visible in the tree unless its branch is expanded.
 */
fun matchFolders(query: String, folders: List<FolderEntity>): Set<String> {
    val q = query.trim()
    if (q.isEmpty()) return emptySet()
    val hit = folders.filter {
        it.name.contains(q, ignoreCase = true) || it.nameEn.contains(q, ignoreCase = true)
    }.map { it.id }.toHashSet()
    if (hit.isEmpty()) return emptySet()
    // Keep the branch visible.
    for (id in hit.toList()) {
        var parent = folders.firstOrNull { it.id == id }?.parentId
        val seen = HashSet<String>()
        while (!parent.isNullOrBlank() && seen.add(parent)) {
            hit += parent
            parent = folders.firstOrNull { it.id == parent }?.parentId
        }
    }
    return hit
}

/**
 * Resolves which fridge should be selected after a snapshot arrives.
 *
 * A fridge can disappear two ways: it was deleted, or its folder became inaccessible (the
 * server then omits it from `folders`). Both must fall back to a legal node rather than
 * leaving the pager on a page that no longer exists. An empty list yields null, which makes
 * the workspace fall back to the folder list.
 */
fun resolveFridgeSelection(
    selectedFridgeId: String?,
    fridges: List<com.freezer.mobile.ui.component.fridge.FridgeUi>,
): String? = when {
    fridges.isEmpty() -> null
    selectedFridgeId != null && fridges.any { it.id == selectedFridgeId } -> selectedFridgeId
    else -> fridges.first().id
}
