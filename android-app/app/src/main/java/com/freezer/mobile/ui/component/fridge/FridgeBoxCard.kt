package com.freezer.mobile.ui.component.fridge

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.freezer.mobile.ui.component.LockGlyph
import com.freezer.mobile.ui.component.OccupancyBar
import com.freezer.mobile.ui.theme.FreezerMetrics
import com.freezer.mobile.ui.theme.FreezerShapes
import com.freezer.mobile.ui.theme.LocalFreezerColors
import com.freezer.mobile.ui.theme.LocalFreezerType
import com.freezer.mobile.ui.theme.WebColorSemantics

/**
 * deploy-package `getFridgeBoxCapacityColor()` = `getStatusColor(getBoxUsagePercent(boxId))`.
 *
 * This is the SAME scale the fridge structure uses for layers/racks/drawers
 * ([WebColorSemantics.occupancyColor]), not a separate 70/90 tier scale: the old
 * `occupancyLow/Mid/High` bands made a 7%-full box render blue and a 11% one grey, while the
 * web client painted both pale green.
 *
 * A locked / no-access container keeps the neutral tint it had: its occupancy is not the
 * point, the lock is, and colouring it would imply a fill level the user cannot verify.
 */
@Composable
internal fun fridgeOccupancyColor(box: FridgeBoxUi): Color =
    if (box.accessible) {
        WebColorSemantics.occupancyColor(box.usedPercent)
    } else {
        LocalFreezerColors.current.inkTertiary
    }

/**
 * One reusable box card for all four fridge specifications.
 *
 * A null [onClick] produces a genuinely non-interactive card (used for locked
 * boxes). Both variants retain the 48dp touch target and both show an occupancy bar tinted
 * with the web client's `getStatusColor` scale (see [fridgeOccupancyColor]). Colour is
 * always paired with explicit used/capacity text.
 */
@Composable
fun FridgeBoxCard(
    box: FridgeBoxUi,
    modifier: Modifier = Modifier,
    compact: Boolean = false,
    selected: Boolean = false,
    onClick: (() -> Unit)? = null,
) {
    val colors = LocalFreezerColors.current
    val typography = LocalFreezerType.current
    val tint = fridgeOccupancyColor(box)
    val shape = if (compact) FreezerShapes.small else FreezerShapes.medium
    val description = if (box.accessible) {
        "${box.name}，已用 ${box.used}，容量 ${box.capacity}，${box.usedPercent}%"
    } else {
        "${box.name}，无权访问"
    }
    val clickable = if (onClick != null && box.accessible) {
        Modifier.clickable(onClick = onClick)
    } else {
        Modifier
    }
    Column(
        modifier = modifier
            .heightIn(min = if (compact) FreezerMetrics.touchTarget else 80.dp)
            .clip(shape)
            .background(if (selected) colors.surfaceActive else colors.surfaceHover)
            .then(if (selected) Modifier.background(tint.copy(alpha = 0.08f)) else Modifier)
            .then(clickable)
            .semantics { contentDescription = description }
            .padding(horizontal = if (compact) 7.dp else 12.dp, vertical = if (compact) 4.dp else 10.dp),
        verticalArrangement = Arrangement.Center,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(if (compact) 5.dp else 8.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(width = 3.dp, height = if (compact) 24.dp else 32.dp)
                    .clip(RoundedCornerShape(2.dp))
                    // `tint` is already the neutral grey for a locked container, so the
                    // strip keeps its lock treatment instead of showing an occupancy colour.
                    .background(tint),
            )
            Text(
                text = box.name.ifBlank { box.id },
                style = if (compact) typography.caption else typography.callout,
                fontWeight = FontWeight.W600,
                color = if (box.accessible) colors.ink else colors.inkSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (!box.accessible) LockGlyph(tint = colors.inkTertiary, size = 14.dp)
        }
        // Breadcrumb: WHERE this container lives in the real folder tree. The fridge view
        // groups boxes by physical position, so without this the location is unknowable
        // from the card alone. Only shown when the path adds information (more than the
        // fridge itself) and never in the compact variant, which has no room.
        if (!compact && box.folderPath.size > 1) {
            Text(
                text = box.folderPath.joinToString(" / "),
                style = typography.caption2,
                color = colors.inkTertiary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(start = 11.dp, top = 1.dp),
            )
        }
        if (box.accessible) {
            if (compact) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(start = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = "${box.used}/${box.capacity} · ${box.usedPercent}%",
                        style = typography.caption2,
                        color = colors.inkSecondary,
                        maxLines = 1,
                    )
                    // Compact cards carry the same occupancy colour as the full card, just
                    // as a 2dp track with no labels. Before this the compact card had no
                    // bar at all, so its only colour cue was the leading strip.
                    OccupancyBar(
                        used = box.used,
                        capacity = box.capacity,
                        modifier = Modifier.weight(1f),
                        width = 28.dp,
                        height = 2.dp,
                        color = tint,
                    )
                }
            } else {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(start = 11.dp, top = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        text = "${box.used}/${box.capacity}",
                        style = typography.caption,
                        color = colors.inkSecondary,
                    )
                    OccupancyBar(
                        used = box.used,
                        capacity = box.capacity,
                        modifier = Modifier.weight(1f),
                        width = 64.dp,
                        // Same web scale as the leading strip (getStatusColor), instead of
                        // the bar's own 70/90 bands.
                        color = tint,
                    )
                    Text(
                        text = "${box.usedPercent}%",
                        style = typography.caption2,
                        color = colors.inkSecondary,
                    )
                }
            }
        } else if (!compact) {
            Text(
                text = "无权访问",
                style = typography.caption,
                color = colors.inkTertiary,
                modifier = Modifier.padding(start = 11.dp, top = 4.dp),
            )
        }
    }
}
