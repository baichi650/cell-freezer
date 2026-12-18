package com.freezer.mobile.ui.component.fridge

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.tooling.preview.Preview
import com.freezer.mobile.ui.theme.FreezerTheme
import com.freezer.mobile.ui.theme.LocalFreezerColors

/** Isolated samples for Android Studio's Preview panel; not wired to app data. */
private fun previewBox(id: String, used: Int, capacity: Int = 100) =
    FridgeBoxUi(id = id, name = "冻存盒 $id", used = used, capacity = capacity)

private fun slots(vararg boxes: FridgeBoxUi?, count: Int = 6): List<FridgeSlotUi> =
    List(count) { index -> FridgeSlotUi(index, boxes.getOrNull(index)) }

@Preview(name = "M80 · 层架", showBackground = true, widthDp = 390, heightDp = 780)
@Composable
fun M80FridgePreview() {
    PreviewFrame(fridge = FridgeUi(
        id = "m80-demo",
        name = "细胞房 A 冰箱",
        spec = FridgeSpec.M80,
        layout = FridgeLayout.Shelves(List(4) { shelf ->
            FridgeShelfUi(
                id = "shelf-$shelf",
                name = "第 ${shelf + 1} 层",
                racks = List(3) { rack ->
                    FridgeRackUi(
                        id = "rack-$shelf-$rack",
                        name = "架 ${rack + 1}",
                        rows = 3,
                        cols = 2,
                        slots = slots(
                            previewBox("${shelf + 1}${rack + 1}A", 42 + shelf * 13),
                            if (rack != 1) previewBox("${shelf + 1}${rack + 1}B", 88) else null,
                        ),
                    )
                },
            )
        }),
    ))
}

@Preview(name = "H80 · 固定槽位抽屉", showBackground = true, widthDp = 390, heightDp = 780)
@Composable
fun H80FridgePreview() {
    PreviewFrame(fridge = FridgeUi(
        id = "h80-demo",
        name = "样本库卧式冰箱",
        spec = FridgeSpec.H80,
        layout = FridgeLayout.Drawers(List(6) { drawer ->
            FridgeDrawerUi(
                id = "drawer-$drawer",
                name = "抽屉 ${drawer + 1}",
                slots = slots(
                    previewBox("H${drawer + 1}-01", 35),
                    if (drawer % 2 == 0) previewBox("H${drawer + 1}-02", 94) else null,
                ),
            )
        }),
    ))
}

@Preview(name = "低温 · 温区与抽屉", showBackground = true, widthDp = 390, heightDp = 780)
@Composable
fun LowtempFridgePreview() {
    PreviewFrame(fridge = FridgeUi(
        id = "lowtemp-demo",
        name = "日常试剂冷藏柜",
        spec = FridgeSpec.LOWTEMP,
        temperatureC = -20,
        layout = FridgeLayout.Zones(listOf(
            FridgeZoneUi("cold", "冷冻区", -20, List(3) { layer ->
                FridgeLayerUi("cold-$layer", "${layer + 1}", layer + 1, listOf(
                    FridgeTrayUi("left-$layer", "左侧抽屉", listOf(
                        previewBox("L${layer + 1}A", 28), previewBox("L${layer + 1}B", 76),
                    )),
                    FridgeTrayUi("right-$layer", "右侧抽屉", listOf(previewBox("L${layer + 1}C", 52))),
                ))
            }),
            FridgeZoneUi("fresh", "冷藏区", 4, listOf(
                FridgeLayerUi("fresh-1", "1", 1, listOf(
                    FridgeTrayUi("fresh-drawer", "抽屉", listOf(previewBox("C01", 91))),
                )),
            )),
        )),
    ))
}

@Preview(name = "LN2 · 单列架位", showBackground = true, widthDp = 390, heightDp = 780)
@Composable
fun Ln2FridgePreview() {
    PreviewFrame(fridge = FridgeUi(
        id = "ln2-demo",
        name = "液氮罐 A",
        spec = FridgeSpec.LN2,
        layout = FridgeLayout.Racks(List(3) { rack ->
            FridgeRackUi(
                id = "ln2-rack-$rack",
                name = "冻存架 ${rack + 1}",
                slots = slots(
                    previewBox("N${rack + 1}-01", 48),
                    previewBox("N${rack + 1}-02", 90),
                    null,
                    if (rack == 0) previewBox("N1-04", 24) else null,
                ),
            )
        }),
        unmappedBoxes = listOf(previewBox("待定位", 12)),
    ))
}

@Composable
private fun PreviewFrame(fridge: FridgeUi) {
    FreezerTheme {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(LocalFreezerColors.current.canvas),
        ) {
            FridgeView(
                fridge = fridge,
                onEmptySlotClick = {},
                onSectionClick = {},
            )
        }
    }
}
