package com.freezer.mobile.ui.component

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.Dp
import com.freezer.mobile.core.PositionCodec
import com.freezer.mobile.ui.theme.LocalFreezerColors
import com.freezer.mobile.ui.theme.LocalFreezerType
import kotlinx.serialization.json.JsonObject

/**
 * Total map height in dp: one square column header, then every data row, with a gap
 * only BETWEEN rows. There is no trailing gap after the last row, so the content
 * height is exactly the bottom edge of the last row and the grid can be scrolled
 * until that row is flush with the viewport edge.
 *
 * Contract: `rows >= 1` - a box always has at least one row.
 */
internal fun boxMapContentHeight(cellSize: Float, gap: Float, rows: Int): Float =
    cellSize + (cellSize + gap) * rows - gap

/**
 * Total map width in dp: the [axisWidth] row-label column plus a gap, then every data
 * column, with gaps only BETWEEN columns. The last column ends at the content edge,
 * so there is no trailing gap on the right either.
 */
internal fun boxMapContentWidth(axisWidth: Float, cellSize: Float, gap: Float, cols: Int): Float =
    axisWidth + (cellSize + gap) * cols

/** Start of a data row in the scrolling content, below the column header. */
internal fun boxMapRowStart(row: Int, cellSize: Float, gap: Float): Float =
    cellSize + (row - 1) * (cellSize + gap)

/** Centre an item when possible, clamped to the actual scrollable content extent. */
internal fun boxMapCenteredScrollOffset(
    targetStart: Float,
    targetSize: Float,
    viewportSize: Float,
    contentSize: Float,
): Float {
    val maxScroll = (contentSize - viewportSize).coerceAtLeast(0f)
    return (targetStart - (viewportSize - targetSize) / 2f).coerceIn(0f, maxScroll)
}

/**
 * Read-only box preview: row/column axis labels plus a square-cell occupancy grid.
 *
 * Modelled on the reference's `fridge-cell-preview-grid`, but deliberately NOT
 * width-fitted: the point of this screen is to *see* the box. Fitting all columns
 * into the width made a 10x10 box render 33dp cells, which is too small to read at a
 * glance - the user asked for a bigger picture they can pan.
 *
 * So each cell has a fixed [cellSize] (touch-friendly, 40dp by default) and the whole
 * grid lives inside a two-axis scroll container. Small boxes simply sit centred with
 * room to spare; large ones extend past the viewport and are panned by dragging.
 *
 * @param cellSize fixed edge length of one cell; the grid never shrinks below it.
 * @param minVisibleCells if the box is wider than the viewport, keep at least this
 *   many columns visible so the aspect ratio stays useful on a phone.
 */
@Composable
fun BoxMapCanvas(
    rows: Int,
    cols: Int,
    vials: Map<String, JsonObject>,
    modifier: Modifier = Modifier,
    rowLabels: List<String>? = null,
    colLabels: List<String>? = null,
    highlightPos: String? = null,
    cellSize: Dp = 40.dp,
    onCellTap: ((row: Int, col: Int, occupied: Boolean) -> Unit)? = null,
) {
    val colors = LocalFreezerColors.current
    val type = LocalFreezerType.current

    // Derived synchronously so the FIRST frame already shows the real occupancy.
    val occupancy: BooleanArray = remember(vials, rows, cols) {
        val occ = BooleanArray(rows * cols)
        for ((pos, record) in vials) {
            val (row, col) = PositionCodec.parse(pos) ?: continue
            if (row < 1 || row > rows || col < 1 || col > cols) continue
            if (!com.freezer.mobile.data.mapper.VialFields.isEmptyCell(record)) {
                occ[(row - 1) * cols + (col - 1)] = true
            }
        }
        occ
    }

    val rowText = remember(rowLabels, rows) {
        (1..rows).map { r -> rowLabels?.getOrNull(r - 1)?.takeIf { it.isNotBlank() } ?: r.toString() }
    }
    val colText = remember(colLabels, cols) {
        (1..cols).map { c -> colLabels?.getOrNull(c - 1)?.takeIf { it.isNotBlank() } ?: c.toString() }
    }

    val density = LocalDensity.current
    val axisWidth = 20.dp
    val gap = 2.dp
    val highlighted = remember(highlightPos) { highlightPos?.let { PositionCodec.parse(it) } }
    val cellShape = RoundedCornerShape(4.dp)

    // The grid pans on BOTH axes over a fixed cell size.
    //
    // Cells are deliberately NOT shrunk to fit the viewport: a 10x10 box fitted to a
    // phone width gives ~30dp tiles, which is too small to read the sample names off
    // the map. Fixed-size cells plus two-axis panning keeps the tiles legible; the
    // caller decides the size, this component only draws and scrolls.
    //
    // The enclosing card only supplies the bounded viewport. This grid owns both
    // scroll axes itself, with no same-direction nested scrollable above it. For a
    // small box the card still stretches to fill the space it is given (the caller
    // weights it), and the grid sits at the top-left of that viewport.
    val hScroll = rememberScrollState()
    val vScroll = rememberScrollState()
    var viewportW by remember { mutableFloatStateOf(0f) }
    var viewportH by remember { mutableFloatStateOf(0f) }

    // Sized from the same helpers the tests pin, so the last row/column lands exactly
    // on the content edge instead of leaving a trailing gap that can never be scrolled
    // away. `Dp.value` is a float, so the helpers stay pure float math and the result
    // is turned back into a `Dp`; the layout keeps its Dp semantics.
    val gridWidth = boxMapContentWidth(axisWidth.value, cellSize.value, gap.value, cols).dp
    val gridHeight = boxMapContentHeight(cellSize.value, gap.value, rows).dp

    // Bring the selected cell into view. Selecting from the side panel may point at a
    // cell outside the current viewport, so both axes are scrolled to centre it.
    LaunchedEffect(highlightPos, cellSize, rows, cols, viewportW, viewportH) {
        val (r, c) = highlighted ?: return@LaunchedEffect
        if (viewportW <= 0f || viewportH <= 0f) return@LaunchedEffect
        with(density) {
            val cellPx = cellSize.toPx()
            val gapPx = gap.toPx()
            val step = cellPx + gapPx
            val targetX = axisWidth.toPx() + gapPx + (c - 1) * step
            val targetY = boxMapRowStart(r, cellPx, gapPx)
            hScroll.animateScrollTo(
                boxMapCenteredScrollOffset(
                    targetStart = targetX,
                    targetSize = cellPx,
                    viewportSize = viewportW,
                    contentSize = gridWidth.toPx(),
                ).toInt(),
            )
            vScroll.animateScrollTo(
                boxMapCenteredScrollOffset(
                    targetStart = targetY,
                    targetSize = cellPx,
                    viewportSize = viewportH,
                    contentSize = boxMapContentHeight(cellPx, gapPx, rows),
                ).toInt(),
            )
        }
    }

    // Single scroll container, BOTH axes, no nesting.
    //
    // This was the actual bug, and it is a documented Compose constraint: nesting two
    // scrollables in the SAME direction is actively rejected by the framework - the
    // outer `verticalScroll` hands an infinite height to its children, so an inner
    // vertical scroller can never be measured, and the grid either stretched or was
    // cropped. The screen previously had `verticalScroll` (card) around a grid that
    // also scrolled, so vertical panning could not work no matter how the sizes were
    // tuned.
    //
    // The fix is the recommended shape: ONE scrollable region owns both axes. The outer
    // Box is the bounded viewport; the inner Column is declared at its exact size via
    // `requiredSize`, which gives both `verticalScroll` and `horizontalScroll` real
    // overflow to pan.
    BoxWithConstraints(modifier = modifier.fillMaxWidth()) {
        // The card above stretches to fill its weighted height, so the caller's space is
        // fully used either way. Cap the scrolling viewport at the grid's own height:
        // a small grid must not be stretched into a taller pan area than it has content
        // for. Any leftover card space below a small grid simply stays empty.
        val viewportHeight = minOf(gridHeight, maxHeight)
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(viewportHeight)
                .onSizeChanged {
                    viewportW = it.width.toFloat()
                    viewportH = it.height.toFloat()
                }
                .verticalScroll(vScroll)
                .horizontalScroll(hScroll),
        ) {
        Column(modifier = Modifier.requiredSize(width = gridWidth, height = gridHeight)) {
            // --- column header: empty corner + one label per column
            Row {
                    Box(modifier = Modifier.width(axisWidth).height(cellSize))
                    Box(modifier = Modifier.width(gap))
                    for (c in 1..cols) {
                        if (c > 1) Box(modifier = Modifier.width(gap))
                        Box(
                            modifier = Modifier.size(cellSize),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = colText[c - 1],
                                style = type.caption2,
                                color = colors.inkSecondary,
                                maxLines = 1,
                                overflow = TextOverflow.Clip,
                            )
                        }
                    }
                }

                for (r in 1..rows) {
                    if (r > 1) Box(modifier = Modifier.height(gap))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        // --- row label
                        Box(
                            modifier = Modifier.width(axisWidth).height(cellSize),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = rowText[r - 1],
                                style = type.caption2,
                                color = colors.inkSecondary,
                                maxLines = 1,
                                overflow = TextOverflow.Clip,
                            )
                        }
                        Box(modifier = Modifier.width(gap))
                        for (c in 1..cols) {
                            if (c > 1) Box(modifier = Modifier.width(gap))
                            val index = (r - 1) * cols + (c - 1)
                            val occupied = occupancy.getOrElse(index) { false }
                            val isTarget = highlighted?.let { it.first == r && it.second == c } == true
                            // Occupied cells label the sample itself, not the
                            // coordinate: at this cell size the name is legible, and
                            // reading the contents off the picture is the point of this
                            // screen. No `remember` here - this runs inside a loop, and
                            // a conditional remember would corrupt the slot table.
                            val sampleName = if (occupied) {
                                com.freezer.mobile.data.mapper.VialFields.text(
                                    vials[PositionCodec.toKey(r, c)],
                                    com.freezer.mobile.data.mapper.VialFields.NAME,
                                )
                            } else {
                                ""
                            }
                            Box(
                                modifier = Modifier
                                    .size(cellSize)
                                    .background(
                                        color = when {
                                            isTarget -> colors.accent.copy(alpha = 0.22f)
                                            occupied -> colors.success.copy(alpha = 0.16f)
                                            else -> colors.cellEmpty
                                        },
                                        shape = cellShape,
                                    )
                                    .border(
                                        width = if (isTarget) 2.dp else 1.dp,
                                        color = when {
                                            isTarget -> colors.accent
                                            occupied -> colors.success.copy(alpha = 0.55f)
                                            else -> colors.border
                                        },
                                        shape = cellShape,
                                    )
                                    .then(
                                        if (onCellTap != null) {
                                            Modifier.clickable { onCellTap(r, c, occupied) }
                                        } else {
                                            Modifier
                                        },
                                    ),
                                contentAlignment = Alignment.Center,
                            ) {
                                if (occupied) {
                                    // Sample name, wrapped to 2 lines. Small cells fall
                                    // back to the coordinate so a tile is never blank.
                                    Text(
                                        text = sampleName.ifBlank {
                                            PositionCodec.display(
                                                PositionCodec.toKey(r, c),
                                                rowLabels,
                                                colLabels,
                                            )
                                        },
                                        style = type.caption2,
                                        color = colors.ink,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                        textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                                        modifier = Modifier.padding(1.dp),
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
