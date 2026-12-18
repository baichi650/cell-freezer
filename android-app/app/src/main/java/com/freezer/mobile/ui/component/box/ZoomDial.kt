package com.freezer.mobile.ui.component.box

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.freezer.mobile.ui.theme.FreezerShapes
import com.freezer.mobile.ui.theme.LocalFreezerColors
import com.freezer.mobile.ui.theme.LocalFreezerType
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * How far one full swipe across the scale moves the value, in ranges.
 *
 * At 1.0 a swipe from edge to edge was needed to cross the range, which on a phone is not one
 * motion - the dial felt stuck. 4.0 makes a normal thumb swipe (~300dp) cover the whole
 * 100%..max% span while keeping sub-1% precision per pixel.
 */
private const val DIAL_DRAG_GAIN = 4.0f

/**
 * Bottom zoom control: a detent scale with a FIXED centre pointer.
 *
 * This is the fridge switcher's interaction model applied to zoom - the pointer never moves,
 * the scale slides under it, and the range is BOUNDED (no wrap-around, visible end caps). That
 * is why the pointer sits in the middle:
 *
 * ```
 *   |  | | || || |█| || || | |          <- ticks slide; █ is fixed at the centre
 *              [ 188% ]                 <- value under the pointer
 *          左右滑动调整缩放
 * ```
 *
 * Dragging LEFT pulls higher values under the pointer (zoom in), dragging RIGHT pulls lower
 * ones (zoom out) - the same direction as the fridge dial. The first and last detent are hard
 * stops: the scale stops rather than wrapping, so the user can feel "this is the maximum".
 *
 * The percentage pill is the only piece that reports a number; ticks alone are relative.
 */
@Composable
fun ZoomDial(
    zoom: Float,
    maxZoom: Float,
    onZoomChange: (Float) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalFreezerColors.current
    val type = LocalFreezerType.current
    val density = LocalDensity.current
    val latestOnZoomChange by rememberUpdatedState(onZoomChange)
    val latestZoom by rememberUpdatedState(zoom)
    val latestMax by rememberUpdatedState(maxZoom)

    val range = (maxZoom - 1f).coerceAtLeast(0f)
    val fraction = if (range <= 0f) 0f else ((zoom - 1f) / range).coerceIn(0f, 1f)
    val percent = (zoom * 100f).roundToInt()
    var trackWidth by remember { mutableFloatStateOf(0f) }

    // One detent per 2dp-of-well growth is far too many; the scale shows a fixed number of
    // detents and the value moves continuously between them, like a real dial.
    val detents = 25
    val half = detents / 2
    val detentStepPx = if (trackWidth > 0f) trackWidth / (detents - 1) else 0f
    // The detent holding the CURRENT value must land under the fixed centre pointer:
    // shift = (centre index - current index) * one detent. At minimum zoom the first detent
    // slides to the centre, at maximum the last one does - the scale stops there, it never
    // wraps, which is the "bounded" feel the fridge dial has.
    val scaleShiftPx = (half - fraction * (detents - 1)) * detentStepPx

    Column(
        modifier = modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(34.dp)
                .onSizeChanged { trackWidth = it.width.toFloat() }
                // Key is `Unit`, on purpose.
                //
                // It used to be `maxZoom`. The map RE-MEASURES its viewport during the first
                // frames (and again on any layout pass), so `maxZoom` could arrive
                // mid-gesture; a changing key cancels this `pointerInput` and restarts the
                // gesture detector, which drops the finger that is already down. Everything the
                // handler needs is read through `rememberUpdatedState` instead.
                .pointerInput(Unit) {
                    if (latestMax <= 1.001f) return@pointerInput
                    // NO TOUCH SLOP. `detectHorizontalDragGestures` swallows the first ~8dp of
                    // every gesture while it decides the drag is horizontal, which on a 34dp
                    // control is most of a small adjustment - it read as "the dial is not very
                    // responsive". Tracking the raw pointer gives every pixel to the value.
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        var lastX = down.position.x
                        // The accumulator lives in the GESTURE, not in the state.
                        //
                        // Compose delivers several pointer events per frame, while `zoom` (and
                        // therefore the `rememberUpdatedState` copy of it) only advances on
                        // recomposition. Applying each event's delta to that lagging value
                        // meant every event in the same frame computed from the same base - the
                        // value jumped between two neighbouring results and the percentage
                        // shook while the finger was perfectly still. Accumulating locally
                        // makes each event relative to the previous one, and the state is
                        // written once per event with no read-back.
                        var accumulated = latestZoom.coerceIn(1f, latestMax)
                        while (true) {
                            val event = awaitPointerEvent()
                            val change = event.changes.firstOrNull { it.id == down.id } ?: break
                            if (!change.pressed) break
                            val dx = change.position.x - lastX
                            lastX = change.position.x
                            if (dx != 0f) change.consume()
                            if (trackWidth <= 0f) continue
                            // DIAL_DRAG_GAIN scales "one full swipe across the scale" to a bit
                            // more than the whole range: the dial reaches the ends with a
                            // flick instead of needing a drag from edge to edge.
                            val delta = -dx / trackWidth * (latestMax - 1f) * DIAL_DRAG_GAIN
                            accumulated = (accumulated + delta).coerceIn(1f, latestMax)
                            latestOnZoomChange(accumulated)
                        }
                    }
                }
                .semantics {
                    contentDescription =
                        "缩放 $percent%，${if (maxZoom <= 1.001f) "已完整显示" else "左右滑动调整"}"
                },
        ) {
            Canvas(modifier = Modifier.fillMaxWidth().height(34.dp)) {
                val mid = size.width / 2f
                val step = size.width / (detents - 1).coerceAtLeast(1)
                val half = detents / 2
                for (i in 0 until detents) {
                    // Position of detent i after the scale shift; the pointer is at `mid`.
                    val x = mid + (i - half) * step + scaleShiftPx
                    if (x < -step || x > size.width + step) continue
                    val distance = abs(x - mid) / (size.width / 2f).coerceAtLeast(1f)
                    val tall = (1f - distance).coerceIn(0f, 1f)
                    // Bounded ends: the detents at 0 and max are drawn as end caps, so the
                    // scale visibly stops instead of implying it wraps.
                    val atEnd = i == 0 || i == detents - 1
                    val h = (7f + 11f * tall) * density.density
                    val active = abs(x - mid) <= step / 2f
                    val color = when {
                        active -> colors.accent
                        atEnd -> colors.inkTertiary.copy(alpha = 0.75f)
                        tall > 0.55f -> colors.inkSecondary.copy(alpha = 0.5f)
                        else -> colors.inkTertiary.copy(alpha = 0.4f)
                    }
                    drawLine(
                        color = color,
                        start = Offset(x, size.height / 2f - h / 2f),
                        end = Offset(x, size.height / 2f + h / 2f),
                        strokeWidth = if (active) 2.5.dp.toPx() else 1.2.dp.toPx(),
                    )
                }
            }
            // The FIXED pointer: always at the centre, drawn last so it sits above the ticks.
            Box(
                modifier = Modifier
                    .align(Alignment.Center)
                    .width(7.dp)
                    .height(34.dp)
                    .background(Color.White, FreezerShapes.pill)
                    .padding(2.dp)
                    .background(colors.accent, FreezerShapes.pill),
            )
        }

        Box(
            modifier = Modifier
                .padding(top = 4.dp)
                .background(colors.surface, RoundedCornerShape(16.dp))
                .border(1.dp, colors.border, RoundedCornerShape(16.dp))
                .padding(horizontal = 14.dp, vertical = 2.dp),
        ) {
            Text(
                text = "$percent%",
                style = type.title2.copy(fontWeight = FontWeight.W700),
                fontSize = 20.sp,
                color = colors.ink,
            )
        }

        // The "左右滑动调整缩放" caption is deliberately GONE: the fixed pointer plus the
        // percentage already say what the control is, and the hint line was costing 16dp of
        // the bottom strip on every box.
    }
}
