package com.freezer.mobile.ui.component.fridge

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.scale
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.freezer.mobile.ui.theme.GlassState
import com.freezer.mobile.ui.theme.LiquidGlassMaterials
import com.freezer.mobile.ui.theme.LocalFreezerColors
import com.freezer.mobile.ui.theme.LocalGlassSettings
import com.freezer.mobile.ui.theme.liquidGlass
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/**
 * Fridge switcher: a tick scale with a liquid-glass pointer.
 *
 * ## Interaction
 *
 * A press is enough. `detectHorizontalDragGestures` starts tracking the moment the finger
 * moves past the touch slop, so the dial follows a plain press-and-slide; the previous
 * `detectDragGesturesAfterLongPress` made users hold still for half a second first, which
 * felt broken on a control this small.
 *
 * There is deliberately no "tap to select": the old tap handler captured `nearest` from the
 * FIRST composition (its `pointerInput` was keyed only on `items.size`), so a tap always
 * reported fridge #0. Removing it removes the bug rather than papering over it.
 *
 * ## No label
 *
 * The glass name capsule that used to sit under the ticks is gone: the top bar already
 * names the fridge, so the capsule repeated it a few centimetres lower. Dropping it also
 * lets the scale sit lower on the screen instead of floating above empty glass.
 *
 * ## Boundaries
 *
 * Selection does not wrap, so the scale must not pretend it does: ticks are drawn ONLY for
 * real fridges, and the first/last positions carry a visible end cap. The dial is clamped to
 * [0, lastIndex] as well, so the pointer can never sit past an end.
 */
@Composable
fun FridgeDial(
    items: List<FridgeNavItem>,
    selectedId: String?,
    onSelect: (String) -> Unit,
    glassState: GlassState,
    modifier: Modifier = Modifier,
) {
    if (items.isEmpty()) return
    val colors = LocalFreezerColors.current
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()
    val glassSettings = LocalGlassSettings.current

    val selectedIndex = items.indexOfFirst { it.id == selectedId }.coerceAtLeast(0)

    var armed by remember { mutableStateOf(false) }
    val scale by animateFloatAsState(
        targetValue = if (armed) 1.06f else 1f,
        animationSpec = tween(160),
        label = "dialScale",
    )

    val dial = remember { Animatable(selectedIndex.toFloat()) }

    // Callbacks/values read inside gesture lambdas MUST come through rememberUpdatedState:
    // a plain capture freezes at the composition that created the pointerInput node.
    val currentOnSelect by rememberUpdatedState(onSelect)
    val currentSelectedId by rememberUpdatedState(selectedId)
    val lastIndex = items.lastIndex

    LaunchedEffect(selectedId, items.size) {
        if (!armed) {
            // JUMP, do not animate. The selection changed elsewhere (header drop-down,
            // tap), and the content has already switched - a slow spring here made the
            // pointer drift toward the new fridge long after the page had moved.
            dial.snapTo(selectedIndex.toFloat())
        }
    }

    // 42dp per fridge instead of 72dp: with four to fifteen fridges on the scale, a thumb
    // swipe has to cross a couple of steps to feel connected to the page. The old spacing made
    // a deliberate 2cm drag move the pointer less than one position, which read as "the dial
    // ignores me".
    val pxPerStep = with(density) { 42.dp.toPx() }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .scale(scale),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                // Only the scale and its pointer are left, so the control is much shorter
                // than it was: the ring of empty glass the capsule used to occupy is gone
                // and the ticks therefore sit lower on the screen.
                .height(if (armed) 56.dp else 46.dp)
                .pointerInput(items.size) {
                    // Press → slide, no hold and NO TOUCH SLOP.
                    //
                    //  * `detectHorizontalDragGestures` waits for ~8dp of travel before the
                    //    first callback; on this control that was the whole "sluggish" feel.
                    //  * The page switches DURING the drag: the moment the pointer crosses
                    //    into another detent, that fridge renders. Committing only on release
                    //    made browsing a list of fridges impossible - you could not see where
                    //    you were going until you let go.
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        armed = true
                        var lastX = down.position.x
                        var committed = selectedIndex.coerceIn(0, lastIndex)
                        while (true) {
                            val event = awaitPointerEvent()
                            val change = event.changes.firstOrNull { it.id == down.id } ?: break
                            if (!change.pressed) break
                            val dx = change.position.x - lastX
                            lastX = change.position.x
                            if (dx == 0f) continue
                            change.consume()
                            val next = (dial.value - dx / pxPerStep)
                                .coerceIn(0f, lastIndex.toFloat())
                            scope.launch { dial.snapTo(next) }
                            val target = next.roundToInt().coerceIn(0, lastIndex)
                            if (target != committed) {
                                committed = target
                                if (items[target].id != currentSelectedId) {
                                    currentOnSelect(items[target].id)
                                }
                            }
                        }
                        // Settle on release; the selection is already live, so this only
                        // tidies the pointer.
                        scope.launch {
                            dial.animateTo(
                                targetValue = dial.value.roundToInt()
                                    .coerceIn(0, lastIndex)
                                    .toFloat(),
                                animationSpec = spring(dampingRatio = 0.78f, stiffness = 300f),
                            )
                            armed = false
                        }
                    }
                }
                .semantics {
                    contentDescription = "冰箱切换，当前 ${items[selectedIndex].name}，" +
                        "按住左右滑动，共 ${items.size} 台"
                },
        ) {
            FridgeDialTrack(
                itemCount = items.size,
                dialPosition = dial.value,
                armed = armed,
            )

            // ---- the glass pointer -------------------------------------------
            // Sits at the very bottom now that the name capsule is gone, so it reads as the
            // end of the scale rather than as a marker floating in the middle of it.
            Box(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 2.dp)
                    .width(6.dp)
                    .height(if (armed) 12.dp else 9.dp)
                    .liquidGlass(
                        state = glassState,
                        shape = CircleShape,
                        material = LiquidGlassMaterials.bar(colors.canvas, colors.isDark),
                        reduced = glassSettings.reduced,
                        fallbackColor = colors.accent.copy(alpha = 0.9f),
                        fallbackBorder = colors.accent,
                    )
                    .background(colors.accent, CircleShape),
            )
        }
    }
}

/**
 * Plain tick scale. Deliberately NOT glass and NOT an arc: the two glass panes supply the
 * material, and an arc here previously made the control read as a separate card.
 *
 * Ticks are emitted ONLY for indices that hold a fridge. The dial does not wrap, so phantom
 * ticks past either end would imply fridges that do not exist; the first and last positions
 * get a taller end cap instead, which is what gives the scale visible boundaries.
 */
@Composable
private fun FridgeDialTrack(
    itemCount: Int,
    dialPosition: Float,
    armed: Boolean,
) {
    val colors = LocalFreezerColors.current
    androidx.compose.foundation.Canvas(modifier = Modifier.fillMaxSize()) {
        if (itemCount <= 0) return@Canvas
        val cx = size.width / 2f
        val spacing = 30.dp.toPx()
        // Ticks hang just above the pointer, which now sits at the bottom of the control.
        val top = size.height * 0.50f
        val base = 8.dp.toPx() + if (armed) 10.dp.toPx() else 0f
        // Keep every real fridge within both edges of the control.
        val maxOffset = (size.width / 2f - 12.dp.toPx()) / spacing

        for (index in 0 until itemCount) {
            val delta = (index - dialPosition).coerceIn(-maxOffset, maxOffset)
            val x = cx + delta * spacing
            val distance = kotlin.math.abs(delta)
            val isSelected = distance < 0.5f
            val isEdge = index == 0 || index == itemCount - 1

            // Ticks shrink away from the needle; edge ticks stay a bit longer so the two
            // ends of the range are unmistakable.
            val taper = (1f - (distance / (maxOffset + 1f)) * 0.55f).coerceIn(0.25f, 1f)
            val len = base * (if (isEdge) taper.coerceAtLeast(0.75f) else taper)
            val alpha = (1f - distance / (maxOffset + 2f)).coerceIn(0f, 1f)

            val color = when {
                isSelected -> colors.accent.copy(alpha = 0.9f)
                isEdge -> colors.inkTertiary.copy(alpha = 0.55f)
                else -> colors.inkTertiary.copy(alpha = alpha * 0.45f)
            }
            drawLine(
                color = color,
                start = androidx.compose.ui.geometry.Offset(x, top),
                end = androidx.compose.ui.geometry.Offset(x, top + len),
                strokeWidth = if (isSelected) 2.5.dp.toPx() else 1.2.dp.toPx(),
            )
        }
    }
}
