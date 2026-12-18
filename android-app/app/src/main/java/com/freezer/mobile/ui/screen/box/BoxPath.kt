package com.freezer.mobile.ui.screen.box

import com.freezer.mobile.data.db.FolderEntity

/**
 * Breadcrumb for the container header.
 *
 * WHY the folder chain alone is the whole path: on this server a fridge IS a folder. The
 * `-80` freezer is a root folder carrying `fridgeSpec`/`fridgeTemperature`, and its tiers,
 * racks and drawers are nested child folders (`parentId`). So walking `parentId` from the
 * box's own `folderId` up to the root reproduces the reference breadcrumb
 * `-80 › 第四层(病毒 菌液库) › 病毒 菌液库 › 1B2` without touching the fridge mapper.
 *
 * Kept as pure functions (no ViewModel, no Room) so the rules below can be unit-tested:
 * the walk must never loop, never throw, and never invent a segment.
 */

/**
 * Names from the ROOT down to [folderId]'s own folder, or an empty list when the folder is
 * not in the cache.
 *
 * Cycle safety is explicit rather than assumed: `parentId` links come from the server and a
 * corrupt or concurrently-edited snapshot could describe a loop (`A.parent = B`,
 * `B.parent = A`). The [visited] set stops the walk instead of spinning forever, and the
 * list stays root→leaf because names are collected leaf→root and reversed at the end.
 *
 * A broken link mid-chain (parent id that is not in the cache - e.g. a folder this user may
 * not see) ends the walk and keeps what was collected: a partial, truthful breadcrumb beats
 * an empty one, and it never fabricates a placeholder name.
 */
fun folderPathOf(folderId: String?, folders: List<FolderEntity>): List<String> {
    val id = folderId?.takeIf { it.isNotBlank() } ?: return emptyList()
    val byId = folders.associateBy { it.id }
    val visited = HashSet<String>()
    val names = ArrayList<String>()
    var cursor: String? = id
    while (cursor != null) {
        // Stop on a repeat BEFORE adding, so a loop cannot append a duplicate segment.
        if (!visited.add(cursor)) break
        val node = byId[cursor] ?: break
        val name = node.name.trim()
        if (name.isNotEmpty()) names.add(name)
        cursor = node.parentId
    }
    // Collected leaf→root; the header reads root→leaf.
    return names.asReversed()
}

/**
 * One-line breadcrumb text, truncated FROM THE HEAD so the leaf stays visible.
 *
 * The leaf (the container's own drawer) is the part that tells the user where they are, so
 * when the path is longer than [maxSegments] the leading segments are replaced with a single
 * `…` rather than the tail being cut. The UI additionally applies `TextOverflow.Ellipsis`,
 * which handles a path that is short in segment count but wide in characters
 * (e.g. four long Chinese folder names) - that case cannot be solved by segment counting.
 */
fun breadcrumbText(path: List<String>, maxSegments: Int = BREADCRUMB_MAX_SEGMENTS): String {
    val parts = path.filter { it.isNotBlank() }
    if (parts.isEmpty()) return ""
    if (parts.size <= maxSegments) return parts.joinToString(BREADCRUMB_SEPARATOR)
    val tail = parts.takeLast(maxSegments)
    return "…" + BREADCRUMB_SEPARATOR + tail.joinToString(BREADCRUMB_SEPARATOR)
}

/** `›` (U+203A): one glyph wide, so it costs little horizontal space between long names. */
const val BREADCRUMB_SEPARATOR = " › "

/**
 * The COMPLETE path, root to leaf, for the container header.
 *
 * The container screen asked for the full chain (`液氮 › 第一提 › T3-L8`), not the last three
 * segments: on a deep shelf the ancestors are exactly what tells two similarly named drawers
 * apart. Width is handled by the single `Text` (softWrap = false + ellipsis), so a path that
 * genuinely cannot fit still degrades instead of pushing the header apart.
 */
fun fullBreadcrumbText(path: List<String>): String =
    breadcrumbText(path, maxSegments = Int.MAX_VALUE)

/** How many trailing segments survive truncation: leaf + two ancestors. */
const val BREADCRUMB_MAX_SEGMENTS = 3
