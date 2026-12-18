package com.freezer.mobile.ui.theme

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Chrome and surface primitives.
 *
 * Every one of these keeps the two hard layout rules: 48dp minimum touch target
 * and 56/64dp rows, because the app is operated with gloves in front of a freezer.
 */

/** Grouped-background section header, iOS uppercase-footnote style. */
@Composable
fun SectionHeader(
    text: String,
    modifier: Modifier = Modifier,
    trailing: (@Composable () -> Unit)? = null,
) {
    val colors = LocalFreezerColors.current
    val type = LocalFreezerType.current
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(start = FreezerMetrics.gutter, end = FreezerMetrics.gutter, top = 20.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = text,
            style = type.caption.copy(letterSpacing = 0.6.sp),
            color = colors.inkTertiary,
            modifier = Modifier.weight(1f),
        )
        trailing?.invoke()
    }
}


/**
 * The surface a grouped list or card sits on: 14dp corner, 1px hairline, no shadow.
 * Uses [raised] for secondary cards that sit on top of the canvas.
 */
@Composable
fun GroupedCard(
    modifier: Modifier = Modifier,
    corner: Dp = FreezerMetrics.cardCorner,
    raised: Boolean = false,
    content: @Composable () -> Unit,
) {
    val colors = LocalFreezerColors.current
    val shape = androidx.compose.foundation.shape.RoundedCornerShape(corner)
    Box(
        modifier = modifier
            .background(if (raised) colors.surfaceHover else colors.surface, shape)
            .border(0.5.dp, colors.border, shape),
    ) {
        content()
    }
}

/** A tappable row inside a grouped card: 64dp, chevron, optional leading slot. */
@Composable
fun GroupedRow(
    title: String,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    value: String? = null,
    leading: (@Composable () -> Unit)? = null,
    trailing: (@Composable () -> Unit)? = null,
    showChevron: Boolean = true,
    enabled: Boolean = true,
    onClick: (() -> Unit)? = null,
) {
    val colors = LocalFreezerColors.current
    val type = LocalFreezerType.current
    val rowModifier = if (onClick != null && enabled) {
        modifier.clickable(onClick = onClick)
    } else {
        modifier
    }
    Row(
        modifier = rowModifier
            .fillMaxWidth()
            .heightIn(min = FreezerMetrics.listRow)
            .padding(horizontal = FreezerMetrics.rowInset, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        leading?.invoke()
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = type.body,
                color = if (enabled) colors.ink else colors.inkTertiary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (!subtitle.isNullOrBlank()) {
                Text(
                    text = subtitle,
                    style = type.footnote,
                    color = colors.inkSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (!value.isNullOrBlank()) {
            Text(
                text = value,
                style = type.subheadline,
                color = colors.inkSecondary,
                maxLines = 1,
            )
        }
        trailing?.invoke()
        if (showChevron) {
            Chevron(color = colors.inkTertiary)
        }
    }
}

/** Consistent disclosure affordance from the app's Material outline icon family. */
@Composable
fun Chevron(color: Color, size: Dp = 18.dp) {
    com.freezer.mobile.ui.component.AppIcon(
        icon = Icons.AutoMirrored.Outlined.KeyboardArrowRight,
        contentDescription = null,
        tint = color,
        size = size,
    )
}

/** Hairline divider inset to the row content, the iOS grouped-list separator. */
@Composable
fun InsetDivider(modifier: Modifier = Modifier, startInset: Dp = FreezerMetrics.rowInset) {
    val colors = LocalFreezerColors.current
    Box(
        modifier = modifier
            .fillMaxWidth()
            .padding(start = startInset)
            .height(0.5.dp)
            .background(colors.border),
    )
}

/** Filled prominent button: brand navy, capsule, 48dp tall. */
@Composable
fun FilledButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    tint: Color? = null,
) {
    val colors = LocalFreezerColors.current
    val type = LocalFreezerType.current
    val fill = when {
        !enabled -> colors.surfaceActive
        else -> tint ?: colors.brand
    }
    Box(
        modifier = modifier
            .height(FreezerMetrics.touchTarget)
            .background(fill, FreezerShapes.pill)
            .then(if (enabled) Modifier.clickable(onClick = onClick) else Modifier),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = text,
            style = type.headline,
            color = if (enabled) Color.White else colors.inkTertiary,
        )
    }
}

/** Tinted text button - the secondary action in a dialog or sheet footer. */
@Composable
fun TintedTextButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    tint: Color? = null,
) {
    val colors = LocalFreezerColors.current
    val type = LocalFreezerType.current
    Box(
        modifier = modifier
            .height(FreezerMetrics.touchTarget)
            .then(if (enabled) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(horizontal = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = text,
            style = type.headline,
            color = when {
                !enabled -> colors.inkTertiary
                else -> tint ?: colors.accent
            },
        )
    }
}

/**
 * Status banner (offline / read-only / server error).
 *
 * A tinted capsule strip rather than a full-width bar, so it reads as chrome
 * floating over the list instead of pushing content down.
 */
@Composable
fun StatusBanner(
    text: String,
    color: Color,
    modifier: Modifier = Modifier,
    action: (@Composable () -> Unit)? = null,
) {
    val colors = LocalFreezerColors.current
    val type = LocalFreezerType.current
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = FreezerMetrics.gutter, vertical = 6.dp)
            .background(color.copy(alpha = 0.14f), FreezerShapes.medium)
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(modifier = Modifier.size(8.dp).background(color, CircleShape))
        Text(
            text = text,
            style = type.footnote,
            color = colors.ink,
            modifier = Modifier.weight(1f),
        )
        action?.invoke()
    }
}

