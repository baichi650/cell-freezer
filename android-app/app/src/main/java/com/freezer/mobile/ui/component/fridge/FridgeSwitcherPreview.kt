package com.freezer.mobile.ui.component.fridge

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.freezer.mobile.ui.theme.FreezerTheme
import com.freezer.mobile.ui.theme.LocalFreezerColors

private fun switchPreviewBox(id: String, used: Int) = FridgeBoxUi(id, id, used, 100)

private fun switchPreviewFridge(index: Int): FridgeUi {
    val spec = FridgeSpec.entries[index % FridgeSpec.entries.size]
    val boxes = List(6) { slot ->
        FridgeSlotUi(slot, if (slot % 3 == 0) null else switchPreviewBox("盒 ${index + 1}-${slot + 1}", slot * 13))
    }
    return FridgeUi(
        id = "fridge-$index",
        name = listOf("细胞房 A 冰箱", "样本库卧式冰箱", "试剂低温冰箱", "液氮罐 A", "液氮罐 B")[index],
        spec = spec,
        layout = when (spec) {
            FridgeSpec.M80 -> FridgeLayout.Shelves(List(4) { tier ->
                FridgeShelfUi("tier-$tier", "第 ${tier + 1} 层", List(3) { rack ->
                    FridgeRackUi("rack-$rack", "架 ${rack + 1}", boxes, rows = 3, cols = 2)
                })
            })
            FridgeSpec.H80 -> FridgeLayout.Drawers(List(6) { drawer ->
                FridgeDrawerUi("drawer-$drawer", "抽屉 ${drawer + 1}", boxes)
            })
            FridgeSpec.LOWTEMP -> FridgeLayout.Zones(listOf(
                FridgeZoneUi("cold", "冷冻区", -20, List(3) { tier ->
                    FridgeLayerUi("layer-$tier", "${tier + 1}", tier + 1,
                        listOf(FridgeTrayUi("tray-$tier", "抽屉", boxes.mapNotNull { it.box })))
                }),
            ))
            FridgeSpec.LN2 -> FridgeLayout.Racks(List(3) { rack ->
                FridgeRackUi("rack-$rack", "架 ${rack + 1}", boxes)
            })
        },
    )
}

/** Complete interaction reference; none of it changes the app's actual Home. */
@Preview(name = "主页冰箱切换工作台", showBackground = true, widthDp = 390, heightDp = 844)
@Composable
fun FridgeSwitcherPreview() {
    val fridges = remember { List(5, ::switchPreviewFridge) }
    var selected by remember { mutableStateOf(fridges.first().id) }
    FreezerTheme {
        Column(modifier = Modifier.fillMaxSize().background(LocalFreezerColors.current.canvas)) {
            FridgeWorkspace(
                fridges = fridges,
                selectedId = selected,
                onSelect = { selected = it },
                modifier = Modifier.fillMaxWidth().weight(1f),
            )
        }
    }
}

@Preview(name = "底部滑块 · 深色", showBackground = true, widthDp = 390)
@Composable
fun FridgeSegmentedNavigationDarkPreview() {
    val items = remember { List(5, ::switchPreviewFridge).map(FridgeUi::toNavItem) }
    var selected by remember { mutableStateOf(items[2].id) }
    FreezerTheme(darkTheme = true) {
        FridgeSegmentedNavigation(
            items = items,
            selectedId = selected,
            onSelect = { selected = it },
            modifier = Modifier.padding(20.dp),
        )
    }
}
