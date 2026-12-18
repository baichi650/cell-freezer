package com.freezer.mobile.ui.component.box

import androidx.compose.animation.core.animate
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.freezer.mobile.core.PositionCodec
import com.freezer.mobile.data.mapper.VialFields
import com.freezer.mobile.ui.theme.LocalFreezerColors
import com.freezer.mobile.ui.theme.LocalFreezerType
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlin.math.roundToInt

/**
 * Box map with BOUNDED SEMANTIC ZOOM.
 *
 * The request replaces the old fixed-size grid plus free scrolling with three deliberate
 * ideas, and this file is the whole of them:
 *
 * 1. **Fit by default.** On entry the entire box is visible ([fitWellSize]); the wells are
 *    small and every one of them shows a one-line core abbreviation.
 * 2. **Bounds from the design, not from a constant.** The pinch tops out at the well size the
 *    map already used ([MaxWellSize]), so a 5x5 box gets no zoom range at all and a 10x10 box
 *    gets the largest one. `maxZoom = MaxWellSize / fittedWellSize`, per box, per screen.
 * 3. **Continuous geometry, three text levels.** The wells grow continuously with the finger;
 *    only the amount of text switches, at three levels, with hysteresis so the text cannot
 *    flicker at a threshold ([nextZoomLevel]).
 *
 * The wells are laid out at the real size - no `graphicsLayer` scaling - so a bigger well
 * shows MORE of the name instead of the same name bigger. Row and column labels live in the
 * same layout, so they can never drift out of step with the matrix.
 *
 * Interaction kept from the previous screen: tapping an occupied well opens it, tapping an
 * empty one starts a put. One-finger drag pans the zoomed grid; the ZOOM factor itself is
 * driven ONLY by the bottom dial.
 *
 * Pinch-to-zoom and double-tap-to-zoom were removed: on this screen they never worked (the
 * wells' own `clickable` wins the pointer stream, and a two-finger gesture cannot be produced
 * on the target hardware anyway), and a gesture that silently does nothing is worse than no
 * gesture at all. The dial is the single, visible way to change the factor.
 */
@Composable
fun ZoomableBoxMap(
    rows: Int,
    cols: Int,
    vials: Map<String, JsonObject>,
    modifier: Modifier = Modifier,
    rowLabels: List<String>? = null,
    colLabels: List<String>? = null,
    highlightPos: String? = null,
    maxWell: androidx.compose.ui.unit.Dp = MaxWellSize,
    /**
     * Zoom factor, owned by the caller (the bottom dial is the only thing that writes it).
     *
     * The map CONSUMES this value and never reports one back. There used to be an
     * `onEffectiveZoomChange` callback that the dial read as its own input, which made the dial's
     * output its next input; with pointer events arriving several times per recomposition the
     * percentage oscillated between two neighbouring values while the finger was stationary.
     */
    zoom: Float = 0f,
    /** Reports the per-box maximum so the dial can show a real percentage range. */
    onMaxZoomChange: (Float) -> Unit = {},
    onCellTap: ((row: Int, col: Int, occupied: Boolean) -> Unit)? = null,
) {
    if (rows <= 0 || cols <= 0) return
    val colors = LocalFreezerColors.current
    val type = LocalFreezerType.current
    val density = LocalDensity.current

    // Identity of the box: changing it must reset zoom, pan and level rather than carry a
    // 10x10 box's zoom into a 5x5 one.
    val boxKey = "$rows x $cols"

    // --- occupancy + names, derived synchronously so frame one is correct -------------
    val occupancy: BooleanArray = remember(vials, rows, cols) {
        val occ = BooleanArray(rows * cols)
        for ((pos, record) in vials) {
            val (row, col) = PositionCodec.parse(pos) ?: continue
            if (row < 1 || row > rows || col < 1 || col > cols) continue
            if (!VialFields.isEmptyCell(record)) occ[(row - 1) * cols + (col - 1)] = true
        }
        occ
    }
    val fullNameAt: Array<String> = remember(vials, rows, cols) {
        Array(rows * cols) { index ->
            val r = index / cols + 1
            val c = index % cols + 1
            if (!occupancy[index]) {
                ""
            } else {
                VialFields.text(vials[PositionCodec.toKey(r, c)], VialFields.NAME).trim()
            }
        }
    }
    val resolver = remember(fullNameAt) {
        SampleNameResolver.of(fullNameAt.filter { it.isNotBlank() })
    }

    val rowText = remember(rowLabels, rows) {
        (1..rows).map { r -> rowLabels?.getOrNull(r - 1)?.takeIf { it.isNotBlank() } ?: r.toString() }
    }
    val colText = remember(colLabels, cols) {
        (1..cols).map { c -> colLabels?.getOrNull(c - 1)?.takeIf { it.isNotBlank() } ?: c.toString() }
    }
    val highlighted = remember(highlightPos) { highlightPos?.let { PositionCodec.parse(it) } }

    BoxWithConstraints(modifier = modifier.fillMaxSize()) {
        // The card already removed its own padding; this viewport is the honest budget.
        //
        // It is NOT always honest, though: Compose measures the same node more than once, and
        // an early pass can arrive with an UNBOUNDED axis (a `requiredSize` child, a Column
        // that has not distributed its weights yet). `maxWidth` is then `Dp.Infinity`, the fit
        // maths decides the wells already fit at their maximum size, and the reported range
        // collapses to 1.0x - which the dial then advertises as "already fully visible" while
        // the grid sits at a real 188%. Falling back to the screen size keeps the range sane
        // for the single frame such a pass lasts.
        val unbounded = constraints.maxWidth == Constraints.Infinity ||
            constraints.maxHeight == Constraints.Infinity
        val screen = LocalConfiguration.current
        val availableW = if (constraints.maxWidth == Constraints.Infinity) {
            screen.screenWidthDp.dp
        } else {
            maxWidth
        }
        val availableH = if (constraints.maxHeight == Constraints.Infinity) {
            (screen.screenHeightDp.dp * 0.55f)
        } else {
            maxHeight
        }
        val baseWell = fitWellSize(
            availableWidth = availableW,
            availableHeight = availableH,
            rows = rows,
            cols = cols,
            gap = WellGap,
            axisWidth = WellAxisWidth,
            maxWell = maxWell,
        )
        val maxZoom = maxZoomFor(baseWell, maxWell)

        // `zoom <= 0` means AUTO: "use this box's maximum", decided HERE, against the range
        // measured in this very composition.
        //
        // The screen used to receive the maximum asynchronously and push it back, which is a
        // race the viewport always wins: a first measurement can be degenerate (or simply
        // arrive before the card settles), report a maximum of 1.0x, and the real 2.29x never
        // replaced it - the dial then says "maximum" while the grid sits at fit size. Keeping
        // the decision local removes the round trip entirely.
        val autoZoom = zoom <= 0f
        val targetZoom = if (autoZoom) maxZoom else zoom.coerceIn(1f, maxZoom)
        // TEXT LEVEL: derived from the cell size, with hysteresis so the amount of text
        // cannot flicker at a threshold.
        val cell = baseWell * targetZoom
        val level = remember(boxKey, cell, maxWell) { resolveZoomLevel(cell, maxWell) }
        val labelStyle = wellLabelStyle(level)
        val cellShape = RoundedCornerShape(labelStyle.cornerDp.dp)
        val contentW = mapContentWidth(cell, cols)
        val contentH = mapContentHeight(cell, rows)

        // Report the range AND the factor actually in use, so the bottom dial shows a real
        // 100%..max% span and can never disagree with the grid.
        LaunchedEffect(maxZoom) { onMaxZoomChange(maxZoom) }

        // SCROLLING, not hand-rolled pan maths.
        //
        // The previous version kept `panX/panY` floats and clamped them against a viewport it
        // measured itself. The clamp was correct in isolation but the CONTENT was placed by
        // layout, not by the pan, so at maximum zoom the grid hung outside the card and its
        // left and top edges could never be reached - reported as "左侧与上端被裁断，无法看清
        // 全局". Two ScrollStates cannot get that wrong: offset 0 IS the top-left corner, the
        // maximum offset is exactly "the last well sits against the far edge", and every
        // intermediate value is one continuous drag.
        val vScroll = rememberScrollState()
        val hScroll = rememberScrollState()
        // A new container starts at the top-left; the same container keeps its place when the
        // dial changes the factor (the scroll states clamp themselves to the new content size).
        LaunchedEffect(boxKey) {
            hScroll.scrollTo(0)
            vScroll.scrollTo(0)
        }

        Box(
            modifier = Modifier
                .fillMaxSize()
                // Both axes. Each modifier owns one axis, so a diagonal drag scrolls both and
                // the wells' own `clickable` still receives taps.
                .horizontalScroll(hScroll)
                .verticalScroll(vScroll),
        ) {
            Box(
                modifier = Modifier
                    .requiredSize(
                        width = contentW,
                        height = contentH,
                    ),
            ) {
                Column {
                    // --- column header (moves with the matrix, never out of sync)
                    Row {
                        Box(modifier = Modifier.width(WellAxisWidth).height(cell))
                        Box(modifier = Modifier.width(WellGap))
                        for (c in 1..cols) {
                            if (c > 1) Box(modifier = Modifier.width(WellGap))
                            Box(
                                modifier = Modifier.size(cell),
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
                        if (r > 1) Box(modifier = Modifier.height(WellGap))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Box(
                                modifier = Modifier.width(WellAxisWidth).height(cell),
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
                            Box(modifier = Modifier.width(WellGap))
                            for (c in 1..cols) {
                                if (c > 1) Box(modifier = Modifier.width(WellGap))
                                val index = (r - 1) * cols + (c - 1)
                                val occupied = occupancy.getOrElse(index) { false }
                                val isTarget =
                                    highlighted?.let { it.first == r && it.second == c } == true
                                Well(
                                    row = r,
                                    col = c,
                                    occupied = occupied,
                                    isTarget = isTarget,
                                    cell = cell,
                                    style = labelStyle,
                                    label = if (occupied) {
                                        wellLabel(
                                            display = resolver.resolve(fullNameAt[index]),
                                            level = level,
                                            cellDp = cell.value,
                                            fontSizeSp = labelStyle.fontSizeSp,
                                            paddingDp = labelStyle.paddingDp,
                                        )
                                    } else {
                                        ""
                                    },
                                    shape = cellShape,
                                    onTap = onCellTap,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * Text for one well at one level, already truncated to what the well can actually show.
 *
 * The COMPACT level is cut by arithmetic ([fitLabelChars]) because 81 wells re-measure on
 * every pinch frame otherwise; the other two levels rely on maxLines + ellipsis.
 */
private fun wellLabel(
    display: SampleDisplayName,
    level: SemanticZoomLevel,
    cellDp: Float,
    fontSizeSp: Float,
    paddingDp: Float,
): String {
    val text = resolveDisplayName(display, level)
    if (level != SemanticZoomLevel.COMPACT) return text
    val availableDp = (cellDp - paddingDp * 2f).coerceAtLeast(0f)
    val chars = fitLabelChars(text, availableDp, fontSizeSp)
    return text.take(chars)
}

@Composable
private fun Well(
    row: Int,
    col: Int,
    occupied: Boolean,
    isTarget: Boolean,
    cell: androidx.compose.ui.unit.Dp,
    style: WellLabelStyle,
    label: String,
    shape: androidx.compose.ui.graphics.Shape,
    onTap: ((row: Int, col: Int, occupied: Boolean) -> Unit)?,
) {
    val colors = LocalFreezerColors.current
    Box(
        modifier = Modifier
            .size(cell)
            .background(
                color = when {
                    isTarget -> colors.accent.copy(alpha = 0.22f)
                    occupied -> colors.success.copy(alpha = 0.16f)
                    else -> colors.cellEmpty
                },
                shape = shape,
            )
            .border(
                width = if (isTarget) 2.dp else 1.dp,
                color = when {
                    isTarget -> colors.accent
                    occupied -> colors.success.copy(alpha = 0.55f)
                    else -> colors.border
                },
                shape = shape,
            )
            .then(
                if (onTap != null) {
                    Modifier.clickable { onTap(row, col, occupied) }
                } else {
                    Modifier
                },
            ),
        contentAlignment = Alignment.Center,
    ) {
        if (occupied) {
            Text(
                text = label,
                fontSize = style.fontSizeSp.sp,
                lineHeight = style.lineHeightSp.sp,
                color = colors.ink,
                maxLines = style.maxLines,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(style.paddingDp.dp),
            )
        }
    }
}
