package com.freezer.mobile.ui.component.fridge

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Kitchen
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.freezer.mobile.ui.component.AppIcon
import com.freezer.mobile.ui.component.AppIcons
import com.freezer.mobile.ui.theme.GlassState
import com.freezer.mobile.ui.theme.LiquidGlassMaterials
import com.freezer.mobile.ui.theme.LocalFreezerColors
import com.freezer.mobile.ui.theme.LocalFreezerType
import com.freezer.mobile.ui.theme.LocalGlassSettings
import com.freezer.mobile.ui.theme.WebColorSemantics
import com.freezer.mobile.ui.theme.liquidGlass

/**
 * Fridge top bar (layout C).
 *
 * One glass surface, ~68dp tall, holding three zones:
 *
 * ```
 * [icon]  name ⌄                     ●   12/60  (A)
 *         12 容器 · 384 样本           库位
 * ▁▁▁▁▁▁▁▁▁▁▁▁▁▁▁▁▁▁▁▁▁▁▁▁▁▁▁▁▁▁▁▁▁▁▁▁▁▁▁▁  (3dp progress)
 * ```
 *
 * Left = identify the device, middle = inventory, right = sync badge + capacity + account,
 * and the hairline progress bar carries the overall storage state.
 *
 * ACCOUNT: the gear that used to sit here is gone. Its entry point - and its functions -
 * now live behind a 30dp circle carrying the signed-in user's initial, because settings,
 * password, backup and user administration all belong on one account screen.
 *
 * COLOUR SEMANTICS: the progress bar and the slot figure use the SAME sample-occupancy
 * scale as the web client and the container cards (grey -> green -> amber -> red), so a
 * fridge that is nearly full reads as nearly full everywhere. Temperature is NOT repeated
 * here; the device subtitle owns it.
 *
 * GLASS: exactly ONE layer. Nested glass surfaces (a card on a card) are what made the
 * header look like a separate opaque panel before.
 */
@Composable
fun FridgeTopBar(
    name: String,
    specLabel: String,
    temperatureC: Int,
    containerCount: Int,
    sampleCount: Int,
    sampleCapacity: Int,
    usedSlots: Int,
    totalSlots: Int,
    glassState: GlassState,
    onSelectFreezer: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    /**
     * Sync badge content. Null hides the dot (e.g. a caller that has no sync state yet),
     * which keeps this component usable without a view model.
     */
    syncBadge: (@Composable () -> Unit)? = null,
) {
    val colors = LocalFreezerColors.current
    val type = LocalFreezerType.current
    val glassSettings = LocalGlassSettings.current

    // Occupancy drives BOTH the bar and its colour.
    //
    // The RATIO is samples/capacity, NOT slots/totalSlots. The web client's capacity bars
    // (`m80ReferenceDrawerFolderStats`) compute `totalSamples / totalCapacity`, so using
    // slot counts here would make the phone and the desktop disagree about how full the
    // same fridge is - e.g. 4 containers holding 300 samples in 60 slots reads as 0% by
    // slots but as its real fill level by samples.
    val samplePercent = WebColorSemantics.usagePercent(sampleCount, sampleCapacity)
    val occupancy = WebColorSemantics.occupancyColor(samplePercent)
    val progress by animateFloatAsState(
        targetValue = if (sampleCapacity > 0) {
            (sampleCount.toFloat() / sampleCapacity).coerceIn(0f, 1f)
        } else {
            0f
        },
        animationSpec = tween(260),
        label = "fridgeCapacity",
    )
    val showBar = sampleCapacity > 0

    Column(
        modifier = modifier
            .fillMaxWidth()
            .liquidGlass(
                state = glassState,
                // 16dp corners: rounder than the pill-shaped bottom bar, matching the
                // reference layout without turning the header into a capsule.
                shape = RoundedCornerShape(16.dp),
                material = LiquidGlassMaterials.floating(colors.canvas, colors.isDark),
                reduced = glassSettings.reduced,
                fallbackColor = colors.glassFallback,
                fallbackBorder = colors.border,
            )
            .padding(horizontal = 12.dp, vertical = 8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // ---- device icon -------------------------------------------------
            Box(
                modifier = Modifier
                    .size(36.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(colors.accent.copy(alpha = 0.10f)),
                contentAlignment = Alignment.Center,
            ) {
                AppIcon(
                    icon = Icons.Outlined.Kitchen,
                    contentDescription = null,
                    tint = colors.accent,
                    size = 22.dp,
                )
            }

            Spacer(Modifier.width(10.dp))

            // ---- name + inventory --------------------------------------------
            Column(modifier = Modifier.weight(1f)) {
                Row(
                    modifier = Modifier
                        .heightIn(min = 28.dp)
                        // The name AND the chevron share one tap target: the whole title
                        // opens the fridge picker, which is the expected gesture.
                        .clickable(enabled = enabled, role = Role.Button, onClick = onSelectFreezer)
                        .semantics { contentDescription = "切换冰箱，当前 $name" },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = name,
                        style = type.headline.copy(fontSize = 16.sp),
                        fontWeight = FontWeight.SemiBold,
                        color = colors.ink,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    AppIcon(
                        icon = AppIcons.ExpandMore,
                        contentDescription = null,
                        tint = colors.inkSecondary,
                        size = 14.dp,
                    )
                }
                Text(
                    // Inventory summary on one line, matching the reference. Sample count
                    // is tinted by occupancy so the number itself carries the state.
                    text = "$containerCount 容器 · $sampleCount 样本",
                    style = type.caption2,
                    color = colors.inkTertiary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            Spacer(Modifier.width(8.dp))

            // ---- sync badge ----------------------------------------------------
            // The offline banner used to own this information and pushed the whole body
            // down while it was shown. A 22dp dot in the same glass surface says the same
            // thing without moving anything.
            if (syncBadge != null) {
                syncBadge()
                Spacer(Modifier.width(8.dp))
            }

            // ---- capacity ------------------------------------------------------
            // Shows the SAME quantity the bar visualises (`样本 300/384`), so the number
            // and the bar can never tell different stories. The slot count is available on
            // each drawer card below, which is where a per-slot reading belongs.
            if (showBar) {
                Column(horizontalAlignment = Alignment.End) {
                    Text(
                        text = "$sampleCount/$sampleCapacity",
                        style = type.body.copy(fontSize = 16.sp),
                        fontWeight = FontWeight.Medium,
                        color = occupancy,
                    )
                    Text(
                        text = "样本",
                        style = type.caption2,
                        color = colors.inkTertiary,
                    )
                }
                Spacer(Modifier.width(8.dp))
            }

            // ---- no account circle here ----------------------------------------
            // 用户 is a BOTTOM destination now. The 44dp circle used to sit at the end of this
            // row and pushed the capacity readout left, squeezing the fridge name; removing it
            // gives the name + numbers the whole width, and the header needs no reserved end
            // slot any more. The row's end padding does that job.
        }

        if (showBar) {
            Spacer(Modifier.height(4.dp))
            // Hairline capacity bar: 3dp, the whole-fridge state in one line.
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(3.dp)
                    .clip(RoundedCornerShape(2.dp))
                    .background(occupancy.copy(alpha = 0.15f)),
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth(progress)
                        .fillMaxHeight()
                        .clip(RoundedCornerShape(2.dp))
                        .background(occupancy),
                )
            }
        }
    }
}
