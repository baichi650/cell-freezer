package com.freezer.mobile.ui.component

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.freezer.mobile.ui.theme.FreezerMetrics
import com.freezer.mobile.ui.theme.FreezerShapes
import com.freezer.mobile.ui.theme.FreezerType
import com.freezer.mobile.ui.theme.LightFreezerColors
import com.freezer.mobile.ui.theme.LocalFreezerColors
import com.freezer.mobile.ui.theme.LocalFreezerType
import androidx.compose.ui.unit.Dp



/**
 * Data-display components.
 *
 * Cupertino in shape and weight: capsules for progress and chips, 14dp cards,
 * W600 labels, no elevation anywhere. Colour is never the only signal - every
 * type chip also carries its Chinese label.
 */

/**
 * Occupancy meter: <70% neutral, 70-90% amber, >=90% red.
 *
 * A 6dp capsule track rather than a 4dp square bar, matching the reference's
 * rounded progress treatment.
 *
 * [color] overrides the banded fill. Callers that must match the web client's
 * `getStatusColor` scale (the fridge structure and container cards) pass
 * `WebColorSemantics.occupancyColor(percent)`; everything else keeps the default bands, so
 * this parameter cannot silently restyle unrelated screens.
 */
@Composable
fun OccupancyBar(
    used: Int,
    capacity: Int,
    modifier: Modifier = Modifier,
    width: Dp = 84.dp,
    height: Dp = 6.dp,
    color: Color? = null,
) {
    val colors = LocalFreezerColors.current
    val ratio = if (capacity <= 0) 0f else (used.toFloat() / capacity).coerceIn(0f, 1f)
    val fill = color ?: when {
        ratio >= 0.9f -> colors.occupancyHigh
        ratio >= 0.7f -> colors.occupancyMid
        else -> colors.occupancyLow
    }
    val animated by animateFloatAsState(
        targetValue = ratio,
        animationSpec = tween(com.freezer.mobile.ui.theme.FreezerMotion.SELECT_MS),
        label = "occupancy",
    )
    Box(
        modifier = modifier
            .width(width)
            .height(height)
            .clip(FreezerShapes.pill)
            .background(colors.cellEmpty),
    ) {
        if (animated > 0f) {
            Box(
                modifier = Modifier
                    .fillMaxWidth(animated)
                    .height(height)
                    .clip(FreezerShapes.pill)
                    .background(fill),
            )
        }
    }
}

/** Colour dot + Chinese label capsule for a sample type. */
@Composable
fun SampleTypeChip(
    type: String,
    modifier: Modifier = Modifier,
    compact: Boolean = false,
) {
    val colors = LocalFreezerColors.current
    val typography = LocalFreezerType.current
    val tint = FreezerType.color(type)
    Row(
        modifier = modifier
            .background(tint.copy(alpha = 0.14f), FreezerShapes.pill)
            .padding(
                horizontal = if (compact) 8.dp else 10.dp,
                vertical = if (compact) 3.dp else 5.dp,
            ),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Box(modifier = Modifier.size(6.dp).background(tint, CircleShape))
        Text(
            text = FreezerType.label(type),
            style = if (compact) typography.caption2 else typography.caption,
            color = colors.ink,
        )
    }
}


/**
 * A box row for a grouped list: 64dp, name + occupancy, with a pressed state.
 *
 * The press feedback is a background tint rather than a ripple, which is what
 * Cupertino lists do and what keeps the row inside its rounded card.
 */
@Composable
fun BoxRow(
    name: String,
    used: Int,
    capacity: Int,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    leading: (@Composable () -> Unit)? = null,
    onClick: () -> Unit,
) {
    val colors = LocalFreezerColors.current
    val typography = LocalFreezerType.current
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val background by animateColorAsState(
        targetValue = if (pressed) colors.surfaceHover else Color.Transparent,
        animationSpec = tween(com.freezer.mobile.ui.theme.FreezerMotion.PRESS_MS),
        label = "rowPress",
    )

    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = FreezerMetrics.listRow)
            .background(background)
            .clickable(interactionSource = interaction, indication = null, onClick = onClick)
            .padding(horizontal = FreezerMetrics.rowInset, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        leading?.invoke()
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = name,
                style = typography.body,
                color = colors.ink,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (!subtitle.isNullOrBlank()) {
                Text(
                    text = subtitle,
                    style = typography.footnote,
                    color = colors.inkSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Column(horizontalAlignment = Alignment.End) {
            Text(
                text = "$used/$capacity",
                style = typography.footnote.copy(
                    fontWeight = androidx.compose.ui.text.font.FontWeight.W600,
                ),
                color = colors.inkSecondary,
            )
            Box(modifier = Modifier.height(4.dp))
            OccupancyBar(used = used, capacity = capacity, width = 72.dp)
        }
    }
}

/**
 * A locked placeholder row for a folder or box the server will not expose.
 *
 * It is deliberately not clickable-looking: the row is rendered from the server's
 * own `_placeholder` shape and the client never guesses at the real content.
 */
@Composable
fun PlaceholderRow(
    label: String,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val colors = LocalFreezerColors.current
    val typography = LocalFreezerType.current
    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = FreezerMetrics.listRow)
            .clickable(onClick = onClick)
            .padding(horizontal = FreezerMetrics.rowInset, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        LockGlyph(tint = colors.inkTertiary)
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = label,
                style = typography.body,
                color = colors.inkSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = "无权访问",
                style = typography.caption,
                color = colors.inkTertiary,
            )
        }
        Text(text = "\u203A", style = typography.title3, color = colors.inkTertiary)
    }
}

/**
 * Lock glyph drawn with a Box pair so the APK needs no vector or icon dependency.
 */
@Composable
fun LockGlyph(
    tint: Color,
    modifier: Modifier = Modifier,
    size: Dp = 18.dp,
) {
    Column(
        modifier = modifier.size(width = size, height = size),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Box(
            modifier = Modifier
                .width(size * 0.46f)
                .height(size * 0.34f)
                .border(1.5.dp, tint, RoundedCornerShape(topStart = size / 2, topEnd = size / 2))
                .padding(top = 0.dp),
        )
        Box(
            modifier = Modifier
                .width(size * 0.8f)
                .height(size * 0.44f)
                .background(tint, RoundedCornerShape(2.dp)),
        )
    }
}

/**
 * Empty state: always says why it is empty and what the user can do.
 *
 * A tinted circular glyph, a W600 title, a secondary line and an optional action.
 */
@Composable
fun EmptyState(
    title: String,
    hint: String,
    modifier: Modifier = Modifier,
    glyph: (@Composable () -> Unit)? = null,
    action: (@Composable () -> Unit)? = null,
) {
    val colors = LocalFreezerColors.current
    val typography = LocalFreezerType.current
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 32.dp, vertical = 36.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (glyph != null) {
            Box(
                modifier = Modifier
                    .size(56.dp)
                    .background(colors.surfaceHover, CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                glyph()
            }
        }
        Text(
            text = title,
            style = typography.headline,
            color = colors.ink,
        )
        Text(
            text = hint,
            style = typography.footnote,
            color = colors.inkSecondary,
            textAlign = androidx.compose.ui.text.style.TextAlign.Center,
        )
        if (action != null) {
            Box(modifier = Modifier.height(6.dp))
            action()
        }
    }
}

/** Skeleton block: a soft rounded rect, used instead of a spinner. */
@Composable
fun SkeletonBlock(
    modifier: Modifier = Modifier,
    height: Dp = FreezerMetrics.listRow,
    corner: Dp = FreezerMetrics.cardCorner,
) {
    val colors = LocalFreezerColors.current
    val shimmer = androidx.compose.ui.graphics.Brush.horizontalGradient(
        listOf(colors.cellEmpty, colors.surfaceHover, colors.cellEmpty),
    )
    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(height)
            .padding(horizontal = FreezerMetrics.gutter, vertical = 4.dp)
            .background(shimmer, RoundedCornerShape(corner)),
    )
}

/** Two-column detail row: label left (fixed width), value right. */
@Composable
fun DetailRow(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
    valueColor: Color = LocalFreezerColors.current.ink,
) {
    val colors = LocalFreezerColors.current
    val typography = LocalFreezerType.current
    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 44.dp)
            .padding(horizontal = FreezerMetrics.rowInset, vertical = 6.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Text(
            text = label,
            style = typography.callout,
            color = colors.inkSecondary,
            modifier = Modifier.width(92.dp),
        )
        Text(
            text = value,
            style = typography.callout,
            color = valueColor,
            modifier = Modifier.weight(1f),
        )
    }
}

/**
 * A pill segmented control, the Cupertino way to pick one of a few options.
 *
 * The selected segment is an opaque puck that slides; the unselected ones are
 * transparent. Used for the reduce-transparency tri-state in Settings.
 */
@Composable
fun SegmentedControl(
    options: List<String>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalFreezerColors.current
    val typography = LocalFreezerType.current
    Row(
        modifier = modifier
            .background(colors.surfaceHover, FreezerShapes.pill)
            .padding(2.dp),
        horizontalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        options.forEachIndexed { index, label ->
            val selected = index == selectedIndex
            Box(
                modifier = Modifier
                    .height(FreezerMetrics.touchTarget)
                    .background(
                        if (selected) colors.surface else Color.Transparent,
                        FreezerShapes.pill,
                    )
                    .clickable { onSelect(index) }
                    .padding(horizontal = 14.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = label,
                    style = typography.footnote,
                    color = if (selected) colors.ink else colors.inkSecondary,
                )
            }
        }
    }
}

/** Convenience for the light palette in previews / defaults. */
internal val defaultPalette = LightFreezerColors
