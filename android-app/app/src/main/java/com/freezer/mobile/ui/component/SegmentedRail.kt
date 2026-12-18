package com.freezer.mobile.ui.component

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.freezer.mobile.ui.theme.FreezerMetrics
import com.freezer.mobile.ui.theme.FreezerMotion
import com.freezer.mobile.ui.theme.FreezerShapes
import com.freezer.mobile.ui.theme.LocalFreezerColors
import com.freezer.mobile.ui.theme.LocalFreezerType

/**
 * One entry of a [SegmentedRail].
 *
 * All segments share the same width, so the rail reads as a single control rather than a
 * row of buttons - the "slider widget" pattern: a puck physically slides to the active
 * segment instead of each item highlighting itself.
 */
data class SegmentItem(
    val id: String,
    val label: String,
    val icon: ImageVector,
)

/**
 * Sliding-puck segmented control used for BOTH the bottom bar and the fridge switcher.
 *
 * Why one component: the app previously grew two near-identical implementations (a tab bar
 * and a fridge rail) that drifted apart. A single rail guarantees the same motion, the same
 * touch target and the same accessibility semantics everywhere.
 *
 * Controlled by design: it reports the clicked id and renders whatever `selectedId` says.
 * A host pager can drive [selectionFraction] so the puck tracks a drag 1:1 (no tween) -
 * running an animation while the finger is down makes the thumb lag behind.
 */
@Composable
fun SegmentedRail(
    items: List<SegmentItem>,
    selectedId: String?,
    onSelect: (String) -> Unit,
    modifier: Modifier = Modifier,
    selectionFraction: Float? = null,
    showLabels: Boolean = true,
    contentDescription: String? = null,
) {
    if (items.isEmpty()) return
    val colors = LocalFreezerColors.current
    val typography = LocalFreezerType.current
    val selectedIndex = items.indexOfFirst { it.id == selectedId }.coerceAtLeast(0)

    // A single item has nothing to slide between; centre it and skip the puck animation.
    val animatedFraction by animateFloatAsState(
        targetValue = if (items.size <= 1) 0f else selectedIndex.toFloat(),
        animationSpec = tween(if (selectionFraction == null) FreezerMotion.SELECT_MS else 0),
        label = "segmentRailPuck",
    )
    val fraction = selectionFraction ?: animatedFraction

    BoxWithConstraints(
        modifier = modifier
            .fillMaxWidth()
            .clip(FreezerShapes.large)
            .background(colors.surface)
            .border(0.5.dp, colors.border.copy(alpha = 0.60f), FreezerShapes.large)
            .padding(horizontal = 6.dp, vertical = 5.dp)
            .then(
                if (contentDescription != null) {
                    Modifier.semantics { this.contentDescription = contentDescription }
                } else {
                    Modifier
                },
            ),
    ) {
        val segmentWidth = maxWidth / items.size
        val inset = 3.dp
        val trackWidth = maxWidth - inset * 2

        // The puck. Clamped so it never overhangs the last segment while dragging.
        val puckOffset = if (items.size <= 1) {
            0.dp
        } else {
            trackWidth * (fraction / items.size).coerceIn(0f, 1f - 1f / items.size)
        }
        Box(
            modifier = Modifier
                .padding(inset)
                .offset(x = puckOffset)
                .width(segmentWidth - 2.dp)
                .height(FreezerMetrics.touchTarget - 2.dp)
                .clip(FreezerShapes.medium)
                .background(colors.accent)
                .border(0.5.dp, colors.accent.copy(alpha = 0.7f), FreezerShapes.medium),
        )

        Row(modifier = Modifier.fillMaxWidth()) {
            items.forEachIndexed { index, item ->
                val active = index == selectedIndex
                Row(
                    modifier = Modifier
                        .width(segmentWidth)
                        .height(FreezerMetrics.touchTarget)
                        .clip(FreezerShapes.medium)
                        .clickable(role = Role.Tab) { if (!active) onSelect(item.id) }
                        .semantics {
                            selected = active
                            this.contentDescription = item.label
                        },
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    AppIcon(
                        icon = item.icon,
                        contentDescription = null,
                        // The active segment sits ON the accent puck, so its content must
                        // use the on-accent colour (surface) to stay legible.
                        tint = if (active) colors.surface else colors.inkSecondary,
                        size = 20.dp,
                    )
                    if (showLabels) {
                        Text(
                            text = item.label,
                            style = typography.caption,
                            fontWeight = if (active) FontWeight.W600 else FontWeight.W400,
                            color = if (active) colors.surface else colors.ink,
                            maxLines = 1,
                            modifier = Modifier.padding(start = 6.dp),
                        )
                    }
                }
            }
        }
    }
}
