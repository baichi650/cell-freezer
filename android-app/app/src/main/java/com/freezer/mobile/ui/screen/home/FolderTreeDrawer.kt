package com.freezer.mobile.ui.screen.home

import androidx.compose.foundation.background
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.combinedClickable
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.launch
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.freezer.mobile.data.db.BoxEntity
import com.freezer.mobile.data.db.FolderEntity
import com.freezer.mobile.ui.component.AppIcon
import com.freezer.mobile.ui.component.AppIcons
import com.freezer.mobile.ui.component.rememberTranslatedLabels
import com.freezer.mobile.ui.component.UnderlineField
import com.freezer.mobile.ui.theme.FreezerMetrics
import com.freezer.mobile.ui.theme.FreezerShapes
import com.freezer.mobile.ui.theme.LocalFreezerColors
import com.freezer.mobile.ui.theme.LocalFreezerType
import com.freezer.mobile.ui.theme.WebColorSemantics

/**
 * Overlay folder tree for the fridge workspace.
 *
 * Rendered inside `ModalNavigationDrawer`, which means it is a SIBLING of the recorded
 * glass layer rather than a descendant - the workspace is wrapped by the drawer, not the
 * other way round. Putting it inside the recorded subtree would make any glass pane in
 * here sample a layer containing itself (RenderThread recursion -> SIGSEGV).
 *
 * Interactions are deliberately separate:
 *  * tapping the ROW selects the folder and leaves the drawer OPEN;
 *  * tapping the CHEVRON only expands/collapses;
 *  * opening a CONTAINER is the only action that closes the drawer.
 */
@Composable
fun FolderTreeDrawer(
    state: HomeUiState,
    onSelectFolder: (String?) -> Unit,
    onToggleExpand: (String) -> Unit,
    /** Opens a branch without toggling it (row tap). Idempotent. */
    onToggleFolder: (String) -> Unit = {},
    /** Supplies the server-side translator for names shown in the tree. */
    translationRepository: com.freezer.mobile.data.repo.TranslationRepository,
    onOpenBox: (String) -> Unit,
    onClose: () -> Unit,
    onCreateFolder: () -> Unit = {},
    onCreateBox: () -> Unit = {},
    hasCurrentFolder: Boolean = false,
    /** Rename / move / visibility; returns true when the change was applied. */
    onRenameFolder: suspend (String, String) -> Boolean = { _, _ -> false },
    onMoveFolder: suspend (String, String?) -> Boolean = { _, _ -> false },
    onSetFolderVisibility: suspend (String, Boolean) -> Boolean = { _, _ -> false },
    onRenameBox: suspend (String, String) -> Boolean = { _, _ -> false },
    onMoveBox: suspend (String, String) -> Boolean = { _, _ -> false },
    onSetBoxVisibility: suspend (String, Boolean) -> Boolean = { _, _ -> false },
    managing: Boolean = false,
    manageError: String? = null,
    onClearManageError: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val colors = LocalFreezerColors.current
    val type = LocalFreezerType.current
    var query by remember { mutableStateOf("") }
    // The filter stays collapsed behind a magnifier icon: the drawer's job is the tree,
    // and a permanently open text field makes it look like a search screen.
    var filterOpen by remember { mutableStateOf(false) }
    // "最近打开" is a disclosure ABOVE the tree: it opens to the right of its own row
    // instead of occupying a permanent block at the bottom.
    var recentOpen by remember { mutableStateOf(false) }
    // Visibility segment: 全部 / 公开 / 私密. Purely a client-side filter over what the
    // server already decided this account may see, so it can never widen access.
    var scope by remember { mutableStateOf(FolderScope.ALL) }
    // The folder whose management sheet is open (rename / move / visibility).
    var managedFolder by remember { mutableStateOf<FolderEntity?>(null) }
    // The container whose management sheet is open.
    var managedBox by remember { mutableStateOf<BoxEntity?>(null) }

    val matchIds = remember(query, state.folders) { matchFolders(query, state.folders) }
    val searching = query.isNotBlank()
    // While filtering, the tree is shown fully expanded along matched branches so the
    // hits are actually visible.
    // Which folders this slice can reach. NOT "flags that match": a private container inside a
    // public folder is unreachable unless the public folder (and its ancestors) are rendered
    // too, which is exactly the "已转为私密却看不到" bug. See foldersInScope().
    val scopedFolderIds = remember(state.folders, state.boxes, scope) {
        foldersInScope(state.folders, state.boxes, scope)
    }
    val rows = remember(state.tree, matchIds, searching, state.folders, scopedFolderIds) {
        if (!searching) {
            state.tree.filter { it.folder.id in scopedFolderIds }
        } else {
            // Rebuild with every match ancestor expanded.
            buildFolderTree(
                folders = state.folders,
                boxes = state.boxes,
                expanded = matchIds,
                visibleIds = scopedFolderIds,
            ).filter { it.folder.id in matchIds }
        }
    }

    // Containers grouped under the folder they actually live in. THIS is what makes the
    // drawer a tree: previously every container of the selected folder was appended as one
    // block below the whole folder list, so a container had no visible parent - and, because
    // that block ignored the 全部/公开/私密 filter, containers also leaked into 私密.
    val rootBoxes = remember(state.boxes, scope, state.folders) {
        rootContainers(state.boxes, scope, state.folders)
    }

    // Translated label lookup for everything this drawer renders.
    //
    // One batched request for the whole tree: doing it per row would fire a request per folder
    // and make the list change shape as answers arrived. With Chinese selected (or no server
    // model) this returns the originals untouched, so the feature costs nothing until asked for.
    val translationLabels = remember(rows, rootBoxes) {
        buildList {
            rows.forEach { node ->
                add(node.folder.name)
                containersOfFolder(node.folder.id, state.boxes, scope, state.folders)
                    .forEach { add(it.name) }
            }
            rootBoxes.forEach { add(it.name) }
        }.filter { it.isNotBlank() }
    }
    val translateLabel = rememberTranslatedLabels(translationRepository, translationLabels)

    /** Display text for a user-entered name; falls back to the original when untranslated. */
    fun labelOf(original: String, fallback: String): String {
        val base = original.ifBlank { fallback }
        return translateLabel(base)
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(colors.surface),
    ) {
        // ---- header: actions only, no title --------------------------------
        // The old "全部位置" heading repeated what the tree itself already shows, and it
        // pushed the actual content down. Close and search are the only real actions.
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 8.dp, end = 8.dp, top = 12.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Spacer(Modifier.weight(1f))
            Box(
                modifier = Modifier
                    .size(FreezerMetrics.touchTarget)
                    .clickable { filterOpen = !filterOpen },
                contentAlignment = Alignment.Center,
            ) {
                AppIcon(
                    icon = AppIcons.Search,
                    contentDescription = if (filterOpen) "收起搜索" else "搜索文件夹",
                    tint = if (filterOpen) colors.accent else colors.inkTertiary,
                )
            }
            Box(
                modifier = Modifier.size(FreezerMetrics.touchTarget).clickable(onClick = onClose),
                contentAlignment = Alignment.Center,
            ) {
                AppIcon(AppIcons.Close, contentDescription = "关闭目录", tint = colors.inkTertiary)
            }
        }

        // ---- collapsible filter -------------------------------------------
        AnimatedVisibility(visible = filterOpen) {
            Box(modifier = Modifier.padding(horizontal = FreezerMetrics.rowInset)) {
                UnderlineField(
                    label = "",
                    value = query,
                    onValueChange = { query = it },
                    placeholder = "搜索文件夹",
                )
            }
        }

        // ---- recent containers: disclosure above the tree ------------------
        if (state.recentBoxes.isNotEmpty()) {
            RecentDisclosure(
                boxes = state.recentBoxes,
                expanded = recentOpen,
                onToggle = { recentOpen = !recentOpen },
                onOpenBox = onOpenBox,
            )
        }

        // ---- folder tree ---------------------------------------------------
        LazyColumn(
            modifier = Modifier.weight(1f),
            contentPadding = PaddingValues(bottom = 16.dp),
        ) {
            item {
                Column {
                    TreeRow(
                        depth = 0,
                        label = "根目录",
                        subtitle = null,
                        selected = state.effectiveSelection == null,
                        hasChildren = false,
                        expanded = true,
                        locked = false,
                        // Root pseudo-row: the web client's neutral folder colour.
                        folderColor = WebColorSemantics.FolderFallback,
                        onRowClick = { onSelectFolder(null) },
                        onToggle = {},
                    )
                    // Containers that live directly at the root (no folder) still belong to
                    // the tree, one level below it.
                    rootBoxes.forEach { box ->
                        BoxRowInDrawer(
                            box = box,
                            displayName = labelOf(box.name, box.id),
                            depth = 1,
                            onClick = { onOpenBox(box.id) },
                            onLongClick = { managedBox = box },
                        )
                    }
                }
            }

            if (rows.isEmpty()) {
                item {
                    EmptyTreeHint(
                        searching = searching,
                        hasAnyFolder = state.folders.isNotEmpty(),
                        offline = state.offline,
                    )
                }
            }

            items(rows, key = { it.folder.id }) { node ->
                // The slice is already applied to `rows` above (foldersInScope). No per-row
                // flag test here: that test is what hid the folder of a private container.
                // Open = in the set, or holding the selection (workspace and tree agree),
                // UNLESS the user explicitly collapsed it. Without that last clause a selected
                // folder could never be closed by tapping its name - the selection rule kept
                // re-opening it, which is exactly the reported "只能展开不能收起".
                val expanded = node.folder.id !in state.collapsedFolderIds &&
                    (
                        node.folder.id in state.expandedFolderIds ||
                            node.folder.id in ancestorsOf(state.effectiveSelection, state.folders) ||
                            // Selecting a folder reveals what is inside it, so the tree always
                            // shows the containers of the place the workspace is displaying.
                            state.effectiveSelection == node.folder.id
                        )
                Column {
                    TreeRow(
                        depth = node.depth + 1,
                        // Translated when the data language is English; unchanged otherwise.
                        label = labelOf(node.folder.name, node.folder.id),
                        subtitle = if (node.boxCount > 0) "${node.boxCount} 盒" else null,
                        selected = state.effectiveSelection == node.folder.id,
                        hasChildren = node.hasChildren,
                        expanded = expanded,
                        locked = node.folder.noAccess,
                        // Web colour semantics: a folder wears its ROOT ancestor's palette
                        // colour, so an entire branch reads as one group.
                        folderColor = WebColorSemantics.folderColor(
                            folderId = node.folder.id,
                            rootOrder = state.rootFolderOrder,
                            parentOf = state.parentOf,
                            isDefault = node.folder.name == "默认位置",
                        ),
                        // Selecting a folder does NOT close the drawer any more; only opening
                        // a container does (see onOpenBox in AppNav). That lets the user walk
                        // the tree and watch the workspace behind change.
                        //
                        // Tapping the row must also OPEN the branch. It used to only change the
                        // selection, so a first-level folder looked dead: the chevron was the
                        // only thing that expanded it. The desktop client does both on one
                        // click (`handleFolderTreeItemClick` toggles the branch AND calls
                        // setFolderFilter), and that is the behaviour a tree is expected to
                        // have - tap the name to go there and see what is inside.
                        onRowClick = {
                            if (!node.folder.noAccess) {
                                onSelectFolder(node.folder.id)
                                // TOGGLE, so tapping the name also collapses an open branch.
                                // The visual `expanded` flag cannot drive this on its own: it
                                // is also true when the node merely holds the selection, so a
                                // selected branch could never be closed by name. The view model
                                // resolves both sources of "open".
                                if (node.hasChildren) onToggleFolder(node.folder.id)
                            }
                        },
                        onToggle = { onToggleExpand(node.folder.id) },
                        // Long-press opens the row's management sheet (rename / move /
                        // visibility). Everything lives behind a long press so the tree itself
                        // stays a pure navigation surface.
                        onLongClick = if (node.folder.noAccess) null else ({ managedFolder = node.folder }),
                    )
                    // The containers of THIS folder, nested one level deeper. Only while the
                    // folder is expanded, so collapsing a branch really does hide its contents.
                    if (expanded) {
                        containersOfFolder(node.folder.id, state.boxes, scope, state.folders)
                            .forEach { box ->
                                BoxRowInDrawer(
                                    box = box,
                                    displayName = labelOf(box.name, box.id),
                                    depth = node.depth + 2,
                                    onClick = { onOpenBox(box.id) },
                                    onLongClick = { managedBox = box },
                                )
                            }
                    }
                }
            }
        }

        // ---- bottom bar: visibility segment + create ----------------------
        // Icon-only where possible: the drawer is already narrow and the labels are long
        // in Chinese. The segment is a 3-way toggle, not three separate buttons, so it
        // costs one row of height.
        DrawerBottomBar(
            scope = scope,
            onScopeChange = { scope = it },
            onCreateFolder = onCreateFolder,
            onCreateBox = onCreateBox,
            hasCurrentFolder = hasCurrentFolder,
        )
    }

    // ---- management sheet -------------------------------------------------
    val managed = managedFolder
    if (managed != null) {
        val scopeCoroutine = rememberCoroutineScope()
        // Root plus every folder except the moved one and its own subtree.
        val targets = remember(managed.id, state.folders, state.tree) {
            buildList {
                add("" to "根目录")
                state.tree.forEach { node ->
                    add(node.folder.id to "  ".repeat(node.depth + 1) + node.folder.name.ifBlank { node.folder.id })
                }
            }
        }
        val descendants = remember(managed.id, state.folders) {
            collectDescendants(managed.id, state.folders)
        }
        FolderManageDialog(
            folder = managed,
            busy = managing,
            error = manageError,
            moveTargets = targets,
            descendants = descendants,
            onDismiss = {
                managedFolder = null
                onClearManageError()
            },
            onRename = { newName ->
                scopeCoroutine.launch {
                    if (onRenameFolder(managed.id, newName)) managedFolder = null
                }
            },
            onMove = { newParent ->
                scopeCoroutine.launch {
                    if (onMoveFolder(managed.id, newParent)) managedFolder = null
                }
            },
            onSetVisibility = { makePrivate ->
                scopeCoroutine.launch {
                    if (onSetFolderVisibility(managed.id, makePrivate)) managedFolder = null
                }
            },
        )
    }

    // ---- container management sheet ---------------------------------------
    val box = managedBox
    if (box != null) {
        val boxCoroutine = rememberCoroutineScope()
        BoxManageDialog(
            box = box,
            busy = managing,
            error = manageError,
            moveTargets = remember(state.folders) {
                state.folders.map { it.id to it.name.ifBlank { it.id } }
            },
            onDismiss = {
                managedBox = null
                onClearManageError()
            },
            onRename = { newName ->
                boxCoroutine.launch {
                    if (onRenameBox(box.id, newName)) managedBox = null
                }
            },
            onMove = { folderId ->
                boxCoroutine.launch {
                    if (onMoveBox(box.id, folderId)) managedBox = null
                }
            },
            onSetVisibility = { makePrivate ->
                boxCoroutine.launch {
                    if (onSetBoxVisibility(box.id, makePrivate)) managedBox = null
                }
            },
        )
    }
}

/** Ids of every folder inside [rootId]'s subtree (excluding itself). */
internal fun collectDescendants(rootId: String, folders: List<FolderEntity>): Set<String> {
    val childrenByParent = folders.groupBy { it.parentId?.takeIf { p -> p.isNotBlank() } }
    val result = HashSet<String>()
    val queue = ArrayDeque(listOf(rootId))
    while (queue.isNotEmpty()) {
        val current = queue.removeFirst()
        childrenByParent[current].orEmpty().forEach { child ->
            if (result.add(child.id)) queue.addLast(child.id)
        }
    }
    return result
}

/** Which visibility slice of the tree is shown. */
enum class FolderScope(val label: String) {
    ALL("全部"),
    PUBLIC("公开"),
    PRIVATE("私密"),
}

/**
 * Bottom bar of the drawer.
 *
 * Left: a compact 全部/公开/私密 segmented TAG (one strip, not three free-floating
 * pills - it reads as a single control and uses less width than three separate capsules).
 * Right: two create icons - a folder and a container. The container icon is disabled until
 * a concrete folder is selected, because a container must live inside one.
 */
@Composable
private fun DrawerBottomBar(
    scope: FolderScope,
    onScopeChange: (FolderScope) -> Unit,
    onCreateFolder: () -> Unit,
    onCreateBox: () -> Unit,
    hasCurrentFolder: Boolean,
) {
    val colors = LocalFreezerColors.current
    val type = LocalFreezerType.current

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(colors.surface)
            .padding(start = 8.dp, end = 4.dp, top = 6.dp, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // Scope is a DROPDOWN, not a three-way segmented rail: the rail spent ~150dp of the
        // drawer's bottom bar on three labels, and 私密 is used far less often than 全部.
        Box {
            var menuOpen by remember { mutableStateOf(false) }
            Row(
                modifier = Modifier
                    .clickable { menuOpen = true }
                    .padding(horizontal = 10.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = scope.label,
                    style = type.caption.copy(fontWeight = FontWeight.W600),
                    color = colors.ink,
                )
                AppIcon(
                    icon = AppIcons.ExpandMore,
                    contentDescription = "切换显示范围",
                    tint = colors.inkTertiary,
                    size = 16.dp,
                )
            }
            DropdownMenu(
                expanded = menuOpen,
                onDismissRequest = { menuOpen = false },
                containerColor = colors.surface,
            ) {
                FolderScope.entries.forEach { entry ->
                    DropdownMenuItem(
                        text = {
                            Text(
                                text = entry.label,
                                style = type.body,
                                color = if (entry === scope) colors.accent else colors.ink,
                            )
                        },
                        onClick = {
                            onScopeChange(entry)
                            menuOpen = false
                        },
                    )
                }
            }
        }

        Spacer(Modifier.weight(1f))

        // New folder: always available (root is a valid parent).
        Box(
            modifier = Modifier
                .size(FreezerMetrics.touchTarget)
                .clickable(onClick = onCreateFolder),
            contentAlignment = Alignment.Center,
        ) {
            AppIcon(
                icon = AppIcons.CreateFolder,
                contentDescription = "新建文件夹",
                tint = colors.accent,
            )
        }
        // New container: needs a folder.
        Box(
            modifier = Modifier
                .size(FreezerMetrics.touchTarget)
                .clickable(enabled = hasCurrentFolder, onClick = onCreateBox),
            contentAlignment = Alignment.Center,
        ) {
            AppIcon(
                icon = AppIcons.AddBox,
                contentDescription = if (hasCurrentFolder) "新建容器" else "先选择一个文件夹",
                tint = if (hasCurrentFolder) colors.accent else colors.inkTertiary,
            )
        }
    }
}

/**
 * "最近打开" disclosure.
 *
 * Collapsed it is one compact row; expanded it reveals the recent containers to the
 * RIGHT of that row, inside the drawer, above the folder tree.
 */
@Composable
private fun RecentDisclosure(
    boxes: List<BoxEntity>,
    expanded: Boolean,
    onToggle: () -> Unit,
    onOpenBox: (String) -> Unit,
) {
    val colors = LocalFreezerColors.current
    val type = LocalFreezerType.current

    Column {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = FreezerMetrics.compactRow)
                .clickable(onClick = onToggle)
                .padding(start = FreezerMetrics.rowInset, end = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = "最近打开",
                style = type.footnote.copy(fontWeight = FontWeight.W600),
                color = colors.inkSecondary,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = "${boxes.size}",
                style = type.caption,
                color = colors.inkTertiary,
            )
            AppIcon(
                icon = if (expanded) AppIcons.ExpandMore else AppIcons.ChevronRight,
                contentDescription = if (expanded) "收起最近打开" else "展开最近打开",
                tint = colors.inkTertiary,
                size = 18.dp,
            )
        }

        AnimatedVisibility(visible = expanded) {
            Column(modifier = Modifier.padding(start = 8.dp, bottom = 4.dp)) {
                boxes.forEach { box ->
                    RecentBoxRow(box = box, onClick = { onOpenBox(box.id) })
                }
            }
        }
    }
}

@Composable
private fun TreeRow(
    depth: Int,
    label: String,
    subtitle: String?,
    selected: Boolean,
    hasChildren: Boolean,
    expanded: Boolean,
    locked: Boolean,
    folderColor: Color,
    onRowClick: () -> Unit,
    onToggle: () -> Unit,
    onLongClick: (() -> Unit)? = null,
) {
    val colors = LocalFreezerColors.current
    val type = LocalFreezerType.current

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = FreezerMetrics.listRow)
            .background(if (selected) folderColor.copy(alpha = 0.12f) else colors.surface)
            .combinedClickable(
                enabled = !locked,
                onClick = onRowClick,
                onLongClick = onLongClick,
            )
            .padding(start = 8.dp + (depth * 16).dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // Chevron: expands only. A locked node has nothing to expand.
        Box(
            modifier = Modifier
                .size(32.dp)
                .then(if (hasChildren && !locked) Modifier.clickable(onClick = onToggle) else Modifier),
            contentAlignment = Alignment.Center,
        ) {
            if (hasChildren && !locked) {
                AppIcon(
                    icon = if (expanded) AppIcons.ExpandMore else AppIcons.ChevronRight,
                    contentDescription = if (expanded) "折叠" else "展开",
                    tint = colors.inkTertiary,
                    size = 16.dp,
                )
            }
        }
        Box(
            modifier = Modifier
                .size(24.dp)
                // 0.22 alpha: enough that two sibling folders read as different hues at a
                // glance (the web client paints the icon fully in its palette colour).
                .background(
                    if (locked) colors.surfaceActive else folderColor.copy(alpha = 0.22f),
                    FreezerShapes.small,
                ),
            contentAlignment = Alignment.Center,
        ) {
            AppIcon(
                icon = if (locked) AppIcons.Lock else AppIcons.Folder,
                contentDescription = null,
                tint = if (locked) colors.inkTertiary else folderColor,
                size = 16.dp,
            )
        }
        Spacer(Modifier.width(8.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = label,
                style = type.body,
                color = if (locked) colors.inkTertiary else colors.ink,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (locked) {
                Text(text = "无权访问", style = type.caption, color = colors.inkTertiary)
            } else if (subtitle != null) {
                Text(text = subtitle, style = type.caption, color = colors.inkTertiary)
            }
        }
    }
}

/** One container inside the selected folder, listed in the drawer. */
@Composable
private fun BoxRowInDrawer(
    box: BoxEntity,
    /** Already-translated display name; equals box.name when no translation applies. */
    displayName: String,
    /** Tree depth: 1 = under a root folder, 2 = under a nested folder, ... */
    depth: Int,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
) {
    val colors = LocalFreezerColors.current
    val type = LocalFreezerType.current
    val percent = WebColorSemantics.usagePercent(box.sampleCount, box.capacity)
    val boxColor = WebColorSemantics.occupancyColor(percent)

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = FreezerMetrics.compactRow)
            .combinedClickable(onClick = onClick, onLongClick = onLongClick)
            // Indented past its folder's own indent plus the folder icon column, so the
            // container reads as a CHILD of the folder above it rather than a sibling.
            .padding(start = 8.dp + (16 * depth + 24).dp, end = 12.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(26.dp)
                .background(boxColor.copy(alpha = 0.22f), FreezerShapes.small),
            contentAlignment = Alignment.Center,
        ) {
            AppIcon(AppIcons.Grid, contentDescription = null, tint = boxColor, size = 15.dp)
        }
        Spacer(Modifier.width(10.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = displayName,
                style = type.body,
                color = colors.ink,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = "${box.rows}×${box.cols} · ${box.sampleCount}/${box.capacity}",
                style = type.caption,
                color = colors.inkTertiary,
            )
        }
    }
}

/** One container inside the selected folder, listed in the drawer. */
@Composable
private fun RecentBoxRow(box: BoxEntity, onClick: () -> Unit) {
    val colors = LocalFreezerColors.current
    val type = LocalFreezerType.current
    // Web colour semantics: occupancy decides the container colour.
    val percent = WebColorSemantics.usagePercent(box.sampleCount, box.capacity)
    val boxColor = WebColorSemantics.occupancyColor(percent)

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = FreezerMetrics.compactRow)
            .clickable(onClick = onClick)
            .padding(horizontal = FreezerMetrics.rowInset, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(24.dp)
                .background(boxColor.copy(alpha = 0.16f), FreezerShapes.small),
            contentAlignment = Alignment.Center,
        ) {
            AppIcon(AppIcons.Grid, contentDescription = null, tint = boxColor, size = 14.dp)
        }
        Spacer(Modifier.width(10.dp))
        Text(
            text = box.name.ifBlank { box.id },
            style = type.body,
            color = colors.ink,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        Text(
            text = "${box.sampleCount}/${box.capacity}",
            style = type.caption,
            color = WebColorSemantics.occupancyTextColor(percent),
        )
    }
}

@Composable
private fun EmptyTreeHint(searching: Boolean, hasAnyFolder: Boolean, offline: Boolean) {
    val colors = LocalFreezerColors.current
    val type = LocalFreezerType.current
    val text = when {
        searching -> "没有匹配的文件夹"
        offline && !hasAnyFolder -> "离线且没有缓存，请连接服务器后同步"
        !hasAnyFolder -> "还没有位置，先在网页端创建文件夹并同步"
        else -> "这个位置下没有子文件夹"
    }
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = FreezerMetrics.rowInset, vertical = 20.dp),
    ) {
        Text(text = text, style = type.footnote, color = colors.inkTertiary)
    }
}