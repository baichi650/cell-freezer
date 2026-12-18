package com.freezer.mobile.ui.component.fridge

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material.icons.outlined.Kitchen
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.freezer.mobile.ui.component.AppIcon
import com.freezer.mobile.ui.theme.FreezerMetrics
import com.freezer.mobile.ui.theme.FreezerShapes
import com.freezer.mobile.ui.theme.LocalFreezerColors
import com.freezer.mobile.ui.theme.LocalFreezerType
import com.freezer.mobile.ui.theme.liquidGlass
import com.freezer.mobile.ui.theme.LiquidGlassMaterials
import com.freezer.mobile.ui.theme.GlassState
import com.freezer.mobile.ui.theme.LocalGlassSettings

/** A compact fridge identity used by both the selector and bottom track. */
data class FridgeNavItem(
    val id: String,
    val name: String,
    val spec: FridgeSpec,
    val temperatureC: Int = spec.defaultTemperatureC,
)

fun FridgeUi.toNavItem() = FridgeNavItem(id, name, spec, temperatureC)

/**
 * Top fridge selector. It changes the fridge only, never the folder/workspace.
 *
 * The caller owns the selected id. `trailing` keeps existing directory/settings
 * actions outside this component, so no existing top-bar functionality is lost.
 * An optional [glassState] may be supplied by the host's existing header; this
 * selector never creates a nested glass recording layer.
 */
@Composable
fun FridgeSelector(
    items: List<FridgeNavItem>,
    selectedId: String?,
    onSelect: (String) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    glassState: GlassState? = null,
    trailing: (@Composable () -> Unit)? = null,
) {
    val colors = LocalFreezerColors.current
    val typography = LocalFreezerType.current
    val selected = items.firstOrNull { it.id == selectedId }
    var expanded by remember { mutableStateOf(false) }
    Row(modifier = modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(modifier = Modifier.weight(1f)) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = FreezerMetrics.touchTarget)
                    .then(
                        if (glassState != null) Modifier.liquidGlass(
                            state = glassState,
                            shape = FreezerShapes.medium,
                            material = LiquidGlassMaterials.bar(colors.canvas, colors.isDark),
                            reduced = LocalGlassSettings.current.reduced,
                            fallbackColor = colors.glassFallback,
                            fallbackBorder = colors.border,
                        ) else Modifier,
                    )
                    .clickable(
                        enabled = enabled && items.isNotEmpty(),
                        role = Role.DropdownList,
                        onClickLabel = "选择冰箱",
                    ) { expanded = true }
                    .semantics {
                        contentDescription = selected?.let { "当前冰箱：${it.name}，${it.temperatureC}°C，点击切换" } ?: "选择冰箱"
                    }
                    .padding(horizontal = 12.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                AppIcon(
                    icon = Icons.Outlined.Kitchen,
                    contentDescription = null,
                    tint = colors.accent,
                    size = 24.dp,
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = selected?.name?.ifBlank { selected.id } ?: "选择冰箱",
                        // headline, not title3: the header must stay slim now that it also
                        // carries the summary band underneath.
                        style = typography.headline,
                        color = colors.ink,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        // Temperature lives HERE, once. The summary band deliberately does
                        // not repeat it.
                        text = selected?.let { "${it.spec.label} · ${it.temperatureC}°C" } ?: "暂无可访问的冰箱",
                        style = typography.caption2,
                        color = colors.inkSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                AppIcon(
                    icon = Icons.Outlined.ExpandMore,
                    contentDescription = null,
                    tint = colors.inkSecondary,
                    modifier = Modifier.rotate(if (expanded) 180f else 0f),
                )
            }
            DropdownMenu(
                expanded = expanded,
                onDismissRequest = { expanded = false },
                modifier = Modifier.background(colors.surface, FreezerShapes.medium),
            ) {
                items.forEach { item ->
                    DropdownMenuItem(
                        text = {
                            Column {
                                Text(
                                    text = item.name.ifBlank { item.id },
                                    style = typography.body,
                                    color = colors.ink,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = "${item.spec.label} · ${item.temperatureC}°C",
                                    style = typography.caption,
                                    color = colors.inkSecondary,
                                )
                            }
                        },
                        leadingIcon = {
                            AppIcon(Icons.Outlined.Kitchen, null, tint = colors.accent)
                        },
                        trailingIcon = if (item.id == selectedId) {
                            {
                                AppIcon(Icons.Outlined.Check, "当前冰箱", tint = colors.accent)
                            }
                        } else null,
                        onClick = {
                            expanded = false
                            if (item.id != selectedId) onSelect(item.id)
                        },
                    )
                }
            }
        }
        trailing?.invoke()
    }
}
