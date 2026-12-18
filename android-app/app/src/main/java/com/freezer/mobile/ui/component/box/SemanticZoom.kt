package com.freezer.mobile.ui.component.box

import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * The three name-display levels of a box map.
 *
 * Geometry zoom is CONTINUOUS; only the amount of text has these three steps. The user
 * asked for exactly this split: pinch as far as the finger goes, but never more than three
 * ways of writing a sample's name.
 */
enum class SemanticZoomLevel {
    /** Whole box fits on screen: one line, core abbreviation. */
    COMPACT,

    /** Halfway: two lines, expanded abbreviation. */
    MEDIUM,

    /** Today's look: the original name on two lines. */
    DETAIL,
}

/**
 * Largest well edge ever drawn.
 *
 * This is NOT a new number pulled from a mockup: it is what the box map already rendered
 * for a 9x9 box before the zoom existed (the old formula floored at 56dp and capped at
 * 72dp; 60dp is the middle of that band and the value the current screenshots show).
 * Every box therefore keeps its familiar maximum size, and small boxes - which already fit
 * at a comfortable size - simply get no zoom range at all.
 */
val MaxWellSize: Dp = 60.dp

/** Distance between two wells, unchanged from the pre-zoom grid. */
val WellGap: Dp = 2.dp

/** Width of the row-label column, unchanged from the pre-zoom grid. */
val WellAxisWidth: Dp = 20.dp

/** Never shrink a well below this, even for a 16x16 box on a small phone. */
val MinWellSize: Dp = 16.dp

/**
 * Hysteresis bands, expressed as a fraction of [MaxWellSize].
 *
 * Two different thresholds per boundary: a level is only LEFT once the well drops clearly
 * below where it was ENTERED. Without the dead band a finger resting on the glass made the
 * text flip back and forth (`HFB` / `HFB 2e6` / `HFB`) on every wobble.
 *
 * The values follow the request's own example for a 60dp maximum:
 * enter MEDIUM at 41dp (0.68), leave at 37dp (0.62); enter DETAIL at 53dp (0.88),
 * leave at 49dp (0.82).
 */
internal const val MEDIUM_ENTER_RATIO = 0.68f
internal const val MEDIUM_EXIT_RATIO = 0.62f
internal const val DETAIL_ENTER_RATIO = 0.88f
internal const val DETAIL_EXIT_RATIO = 0.82f

/**
 * Well edge when the WHOLE box must fit - the default (L0) view.
 *
 * `availableWidth` / `availableHeight` are the space left after the card's own padding and
 * must already exclude the axis labels' room; the maths here mirrors the layout exactly:
 *
 * ```
 * width  = axis + (cell + gap) * cols          -> cell = (W - axis - gap*cols) / cols
 * height = cell + (cell + gap) * rows - gap    -> cell = (H - gap*(rows-1)) / (rows+1)
 * ```
 *
 * The height formula counts `rows + 1` cells because the column header occupies one cell
 * row. Both axes are solved and the smaller wins, so a box that is tall and narrow is
 * limited by height rather than overflowing the card.
 */
fun fitWellSize(
    availableWidth: Dp,
    availableHeight: Dp,
    rows: Int,
    cols: Int,
    gap: Dp = WellGap,
    axisWidth: Dp = WellAxisWidth,
    maxWell: Dp = MaxWellSize,
    minWell: Dp = MinWellSize,
): Dp {
    if (rows <= 0 || cols <= 0) return minWell
    val byWidth = (availableWidth - axisWidth - gap * cols) / cols
    val byHeight = (availableHeight - gap * (rows - 1)) / (rows + 1)
    return minOf(byWidth, byHeight, maxWell).coerceAtLeast(minWell)
}

/**
 * Upper bound of the pinch, derived per box instead of being a fixed `2f`.
 *
 * A 5x5 box already fits at [MaxWellSize], so its range is exactly 1.0x; a 10x10 box that
 * fits at 30dp gets 2.0x. Callers must never pass a base above the maximum (that would mean
 * "zoom out first", which the fit calculation already avoids); the result is floored at 1.
 */
fun maxZoomFor(baseWell: Dp, maxWell: Dp = MaxWellSize): Float {
    if (baseWell.value <= 0f) return 1f
    return (maxWell.value / baseWell.value).coerceAtLeast(1f)
}

/** Cell size for a zoom factor: the continuous geometry the request asks for. */
fun wellSizeFor(baseWell: Dp, zoom: Float): Dp = baseWell * zoom

/**
 * Level with no previous state: a plain reading of the thresholds (enter values).
 *
 * Used on first composition and whenever the box changes, so a 9x9 always opens at COMPACT
 * and a small box that opens at full size shows DETAIL immediately.
 */
fun resolveZoomLevel(cellSize: Dp, maxWell: Dp = MaxWellSize): SemanticZoomLevel {
    if (maxWell.value <= 0f) return SemanticZoomLevel.COMPACT
    val ratio = cellSize.value / maxWell.value
    return when {
        ratio >= DETAIL_ENTER_RATIO -> SemanticZoomLevel.DETAIL
        ratio >= MEDIUM_ENTER_RATIO -> SemanticZoomLevel.MEDIUM
        else -> SemanticZoomLevel.COMPACT
    }
}

/**
 * Level transition WITH hysteresis: [current] decides which threshold applies.
 *
 * `null` behaves like [resolveZoomLevel], so the caller can keep one nullable state and let
 * the first frame initialise it.
 */
fun nextZoomLevel(
    current: SemanticZoomLevel?,
    cellSize: Dp,
    maxWell: Dp = MaxWellSize,
): SemanticZoomLevel {
    if (current == null || maxWell.value <= 0f) return resolveZoomLevel(cellSize, maxWell)
    val ratio = cellSize.value / maxWell.value
    return when (current) {
        SemanticZoomLevel.COMPACT -> when {
            ratio >= DETAIL_ENTER_RATIO -> SemanticZoomLevel.DETAIL
            ratio >= MEDIUM_ENTER_RATIO -> SemanticZoomLevel.MEDIUM
            else -> SemanticZoomLevel.COMPACT
        }

        SemanticZoomLevel.MEDIUM -> when {
            ratio >= DETAIL_ENTER_RATIO -> SemanticZoomLevel.DETAIL
            ratio < MEDIUM_EXIT_RATIO -> SemanticZoomLevel.COMPACT
            else -> SemanticZoomLevel.MEDIUM
        }

        SemanticZoomLevel.DETAIL -> when {
            ratio < MEDIUM_EXIT_RATIO -> SemanticZoomLevel.COMPACT
            ratio < DETAIL_EXIT_RATIO -> SemanticZoomLevel.MEDIUM
            else -> SemanticZoomLevel.DETAIL
        }
    }
}

/**
 * Total content box of the map in dp, including the axis labels.
 *
 * Kept as pure functions so the pan limits can be unit-tested without a composition, the
 * same way the previous scroll geometry was.
 */
fun mapContentWidth(cellSize: Dp, cols: Int, gap: Dp = WellGap, axisWidth: Dp = WellAxisWidth): Dp =
    axisWidth + gap + cellSize * cols + gap * (cols - 1)

/** Height of the map: column header cell, then every row with gaps only between rows. */
fun mapContentHeight(cellSize: Dp, rows: Int, gap: Dp = WellGap): Dp =
    cellSize + (cellSize + gap) * rows - gap

/**
 * Pan clamp for one axis.
 *
 * The content is anchored at its top-left corner, so the offset is always <= 0 and can never
 * go further left/up than "content still fills the viewport". When the content is smaller
 * than the viewport on that axis the only legal value is 0, which keeps a fit-to-screen map
 * perfectly still instead of letting it drift under the finger.
 */
fun clampPanOffset(offset: Float, contentSize: Float, viewportSize: Float): Float {
    val min = minOf(0f, viewportSize - contentSize)
    return offset.coerceIn(min, 0f)
}

/**
 * New pan offset for one transform step, anchored at the gesture centroid.
 *
 * The step is computed on the WELL PITCH (cell + gap) rather than on the cell alone: the
 * gaps do not scale, so anchoring on the cell alone makes the content drift away from the
 * fingers as the zoom grows.
 */
fun anchoredPanOffset(
    centroid: Float,
    pan: Float,
    offset: Float,
    oldPitch: Float,
    newPitch: Float,
): Float {
    if (oldPitch <= 0f) return offset + pan
    val ratio = newPitch / oldPitch
    return centroid - (centroid - offset) * ratio + pan
}
