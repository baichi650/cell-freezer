package com.freezer.mobile.ui.screen.settings

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.freezer.mobile.data.prefs.SafeAreaOffset
import com.freezer.mobile.data.prefs.SettingsStore
import com.freezer.mobile.ui.component.SegmentedControl
import com.freezer.mobile.ui.containerFactory
import com.freezer.mobile.ui.theme.FreezerMetrics
import com.freezer.mobile.ui.theme.FreezerShapes
import com.freezer.mobile.ui.theme.GroupedCard
import com.freezer.mobile.ui.theme.GroupedRow
import com.freezer.mobile.ui.theme.InsetDivider
import com.freezer.mobile.ui.theme.LocalContentPadding
import com.freezer.mobile.ui.theme.LocalFreezerColors
import com.freezer.mobile.ui.theme.LocalFreezerType
import com.freezer.mobile.ui.theme.LocalGlassSettings
import com.freezer.mobile.ui.theme.LocalGlassSource
import com.freezer.mobile.ui.theme.SectionHeader
import com.freezer.mobile.ui.theme.glassSource
import com.freezer.mobile.ui.theme.liquidGlass
import com.freezer.mobile.ui.theme.LiquidGlassMaterials
import com.freezer.mobile.ui.theme.rememberGlassState
import kotlin.math.roundToInt

/**
 * 个性化选项 as an iOS grouped list: uppercase section captions, one rounded card per section,
 * hairline separators, values right-aligned before the chevron.
 *
 * SCOPE - this screen is now ONLY the personalisation rows, and it is the single source of
 * truth for them. The account-related rows it used to carry moved to `AccountScreen`:
 *  - identity / 修改密码 / 退出登录 → AccountScreen (one place for account actions);
 *  - 备份 → its own admin route, and only for admins: every database-backup handler starts
 *    with `_require_admin()`, so rendering the card for everyone (as this screen used to)
 *    only produced 403s on every button press.
 *  - 同步状态 / 待上报日志 → the top-bar sync badge, which shows the same facts without a
 *    second copy that can disagree.
 *
 * The read-only switch is a local guard against mis-taps; it is NOT an authorisation boundary
 * - the server owns permissions.
 */
@Composable
fun SettingsScreen(
    // No `onBack` parameter: the host route wraps this screen in `ScreenWithBack`, which owns
    // the back affordance. Keeping a second callback here would have created an unused
    // parameter (and previously a second, overlapping back target).
    viewModel: SettingsViewModel = viewModel(factory = containerFactory { SettingsViewModel(it) }),
) {
    val colors = LocalFreezerColors.current
    val type = LocalFreezerType.current
    val state by viewModel.state.collectAsStateWithLifecycle()

    // Same layering rule as the account screen: reuse the host's recorded layer when there is
    // one, and never draw a glass pane inside its own recording (that recursed until
    // RenderThread died).
    val inheritedState = LocalGlassSource.current
    val ownState = rememberGlassState()
    val hazeState = inheritedState ?: ownState

    Box(modifier = Modifier.fillMaxSize().background(colors.canvas)) {
        Box(modifier = Modifier.fillMaxSize().glassSource(hazeState)) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(
                        top = 80.dp + LocalContentPadding.current,
                        bottom = 40.dp + LocalContentPadding.current,
                    ),
            ) {
                SectionHeader(text = "显示")
                GroupedCard(modifier = Modifier.padding(horizontal = FreezerMetrics.gutter)) {
                    Column {
                        // Appearance: the tri-state that decides light vs dark. Without this
                        // the app could only follow the system, which is why it stayed dark.
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = FreezerMetrics.rowInset, vertical = 12.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(text = "外观", style = type.body, color = colors.ink)
                            Text(
                                text = "跟随系统，或固定浅色 / 深色",
                                style = type.caption,
                                color = colors.inkSecondary,
                            )
                            SegmentedControl(
                                options = listOf("跟随系统", "浅色", "深色"),
                                selectedIndex = when (state.themeMode) {
                                    SettingsStore.THEME_LIGHT -> 1
                                    SettingsStore.THEME_DARK -> 2
                                    else -> 0
                                },
                                onSelect = { index ->
                                    viewModel.setThemeMode(
                                        when (index) {
                                            1 -> SettingsStore.THEME_LIGHT
                                            2 -> SettingsStore.THEME_DARK
                                            else -> SettingsStore.THEME_SYSTEM
                                        },
                                    )
                                },
                            )
                        }
                        InsetDivider()
                        // Tri-state reduce-transparency as a Cupertino segmented control.
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = FreezerMetrics.rowInset, vertical = 12.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(text = "减弱透明效果", style = type.body, color = colors.ink)
                            Text(
                                text = "玻璃面板改为实色，强光下更清楚",
                                style = type.caption,
                                color = colors.inkSecondary,
                            )
                            val options = listOf("跟随系统", "开", "关")
                            val selected = when (state.reduceTransparency) {
                                null -> 0
                                true -> 1
                                false -> 2
                            }
                            SegmentedControl(
                                options = options,
                                selectedIndex = selected,
                                onSelect = { index ->
                                    viewModel.setReduceTransparency(
                                        when (index) {
                                            0 -> null
                                            1 -> true
                                            else -> false
                                        },
                                    )
                                },
                            )
                        }
                        InsetDivider()
                        // Vertical content padding: the requested "上下页边距" control.
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = FreezerMetrics.rowInset, vertical = 12.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(text = "上下页边距", style = type.body, color = colors.ink)
                            Text(
                                text = "给列表内容增加上下留白，戴手套时更好点",
                                style = type.caption,
                                color = colors.inkSecondary,
                            )
                            val paddingOptions = listOf(0, 8, 16, 24)
                            SegmentedControl(
                                options = paddingOptions.map { if (it == 0) "紧凑" else "${it}dp" },
                                selectedIndex = paddingOptions.indexOf(state.contentPadding).coerceAtLeast(0),
                                onSelect = { index -> viewModel.setContentPadding(paddingOptions[index]) },
                            )
                        }
                        InsetDivider()
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = FreezerMetrics.listRow)
                                .padding(horizontal = FreezerMetrics.rowInset, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(text = "只读模式", style = type.body, color = colors.ink)
                                Text(
                                    text = "隐藏所有写入入口，防止手滑；不是服务端权限",
                                    style = type.caption,
                                    color = colors.inkSecondary,
                                )
                            }
                            Switch(
                                checked = state.readOnlyMode,
                                onCheckedChange = viewModel::setReadOnlyMode,
                                colors = SwitchDefaults.colors(
                                    checkedThumbColor = colors.surface,
                                    checkedTrackColor = colors.success,
                                    uncheckedThumbColor = colors.surface,
                                    uncheckedTrackColor = colors.surfaceActive,
                                    uncheckedBorderColor = colors.border,
                                ),
                            )
                        }
                    }
                }

                SectionHeader(text = "服务器")
                GroupedCard(modifier = Modifier.padding(horizontal = FreezerMetrics.gutter)) {
                    Column {
                        // ---- 数据语言 --------------------------------------------------
                        // Affects DYNAMIC labels only (folder / box / sample names), which are
                        // translated by the server with the same model the desktop client runs
                        // in the browser. The app's own wording does not change.
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = FreezerMetrics.rowInset, vertical = 12.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(text = "数据语言", style = type.body, color = colors.ink)
                            Text(
                                text = "文件夹/容器/样本名称的显示语言，由服务器翻译；界面文字不变",
                                style = type.caption,
                                color = colors.inkSecondary,
                            )
                            SegmentedControl(
                                options = listOf("跟随系统", "中文", "English"),
                                selectedIndex = when (state.language) {
                                    SettingsStore.LANG_ZH -> 1
                                    SettingsStore.LANG_EN -> 2
                                    else -> 0
                                },
                                onSelect = { index ->
                                    viewModel.setLanguage(
                                        when (index) {
                                            1 -> SettingsStore.LANG_ZH
                                            2 -> SettingsStore.LANG_EN
                                            else -> SettingsStore.LANG_SYSTEM
                                        },
                                    )
                                },
                            )
                        }
                        InsetDivider()
                        GroupedRow(
                            title = "服务器地址",
                            value = state.serverAddress.ifBlank { "未配置" },
                            showChevron = false,
                        )
                    }
                }

                // ---- 屏幕安全区域 ------------------------------------------------
                // 异形屏适配. The system already reserves space for the status bar, the cutout
                // and the gesture bar; what it does NOT do reliably is measure a notch the
                // OEM did not declare, or a curved edge that clips the first character of a
                // title. These four sliders ADD to the system inset (`system + offset`), they
                // do not replace it, so the default 0/0/0/0 is exactly today's layout.
                SectionHeader(text = "显示与布局")
                GroupedCard(modifier = Modifier.padding(horizontal = FreezerMetrics.gutter)) {
                    Column {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = FreezerMetrics.rowInset, vertical = 12.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Text(text = "屏幕安全区域", style = type.body, color = colors.ink)
                            Text(
                                text = "系统安全区域之外再加一圈留白，用于刘海 / 挖孔 / 曲面屏",
                                style = type.caption,
                                color = colors.inkSecondary,
                            )
                        }
                        InsetDivider()
                        SafeAreaSlider(
                            title = "顶部安全边距",
                            hint = "标题栏与状态栏之间",
                            value = state.safeAreaOffset.top,
                            max = SafeAreaOffset.MAX_VERTICAL,
                            onChange = { viewModel.setSafeArea(SafeAreaSide.TOP, it) },
                        )
                        InsetDivider()
                        SafeAreaSlider(
                            title = "底部安全边距",
                            hint = "内容与手势条之间",
                            value = state.safeAreaOffset.bottom,
                            max = SafeAreaOffset.MAX_VERTICAL,
                            onChange = { viewModel.setSafeArea(SafeAreaSide.BOTTOM, it) },
                        )
                        InsetDivider()
                        SafeAreaSlider(
                            title = "左侧安全边距",
                            hint = "曲面屏边缘",
                            value = state.safeAreaOffset.start,
                            max = SafeAreaOffset.MAX_HORIZONTAL,
                            onChange = { viewModel.setSafeArea(SafeAreaSide.START, it) },
                        )
                        InsetDivider()
                        SafeAreaSlider(
                            title = "右侧安全边距",
                            hint = "曲面屏边缘",
                            value = state.safeAreaOffset.end,
                            max = SafeAreaOffset.MAX_HORIZONTAL,
                            onChange = { viewModel.setSafeArea(SafeAreaSide.END, it) },
                        )
                        InsetDivider()
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = FreezerMetrics.touchTarget)
                                .padding(horizontal = FreezerMetrics.rowInset, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(text = "恢复系统默认", style = type.body, color = colors.ink)
                                Text(
                                    text = if (state.safeAreaOffset.isDefault) {
                                        "当前已是系统默认"
                                    } else {
                                        "已补偿：" + state.safeAreaOffset.changedSides.joinToString("、")
                                    },
                                    style = type.caption,
                                    color = colors.inkSecondary,
                                )
                            }
                            androidx.compose.material3.TextButton(
                                onClick = viewModel::resetSafeArea,
                                enabled = !state.safeAreaOffset.isDefault,
                            ) {
                                Text(text = "重置", style = type.body, color = colors.accent)
                            }
                        }
                    }
                }

                SectionHeader(text = "其他")
                GroupedCard(modifier = Modifier.padding(horizontal = FreezerMetrics.gutter)) {
                    Column {
                        // Shown so the installed build can be identified at a glance: an old
                        // APK that failed to overwrite otherwise looks identical.
                        GroupedRow(
                            title = "版本",
                            value = run {
                                val context = androidx.compose.ui.platform.LocalContext.current
                                val info = context.packageManager
                                    .getPackageInfo(context.packageName, 0)
                                "${info.versionName} (${info.longVersionCode})"
                            },
                            showChevron = false,
                        )
                    }
                }

                Box(modifier = Modifier.height(24.dp))
            }
        }

        // Floating glass title bar over the scrolling list; OUTSIDE the recording box above so
        // it can safely sample that layer.
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .then(
                    Modifier.liquidGlass(
                        state = hazeState,
                        shape = FreezerShapes.small,
                        material = LiquidGlassMaterials.bar(colors.canvas, colors.isDark),
                        reduced = LocalGlassSettings.current.reduced,
                        fallbackColor = colors.glassFallback,
                        fallbackBorder = colors.border,
                    ),
                )
                .padding(
                    start = FreezerMetrics.gutter,
                    end = FreezerMetrics.gutter,
                    top = 20.dp,
                    bottom = 8.dp,
                ),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "个性化",
                style = type.largeTitle,
                color = colors.ink,
            )
        }
    }
}

/**
 * One 屏幕安全区域 side: a label, the current value and a 0..[max] slider.
 *
 * A slider rather than the `SegmentedControl` used for the other settings because the useful
 * range is continuous (a notch may need 3dp, a curved edge 11dp) and because the value has to
 * be visible while dragging - the user is lining it up against a physical feature, not picking
 * from a menu.
 *
 * WHY IT IS HAND-DRAWN: M3's `Slider` in this version is the new "horizontal bar" look - a
 * vertical line thumb floating over a full-width track, with the *active* segment inset by the
 * track's internal padding. Three different x-origins end up on screen (track left edge, active
 * fill left edge, thumb centre), so at 0dp the bar and the thumb visibly disagree, and at 34dp
 * the filled part stops short of the handle. That is the misalignment reported against the
 * first version of this control.
 *
 * This one has a single coordinate system: the track's drawable width IS the thumb's travel
 * range, so `fraction * width` is the thumb centre AND the end of the active fill. Nothing is
 * inset, nothing is a different width.
 */
@Composable
private fun SafeAreaSlider(
    title: String,
    hint: String,
    value: Int,
    max: Int,
    onChange: (Int) -> Unit,
) {
    val colors = LocalFreezerColors.current
    val type = LocalFreezerType.current
    val safeMax = max.coerceAtLeast(1)
    val fraction = (value.toFloat().coerceIn(0f, safeMax.toFloat()) / safeMax)
    val thumbRadius = 8.dp
    val trackHeight = 4.dp
    // Breathing room so the thumb is fully visible at 0 and at max.
    val canvasHeight = 28.dp

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = FreezerMetrics.rowInset, vertical = 10.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(modifier = Modifier.weight(1f)) {
                Text(text = title, style = type.body, color = colors.ink)
                Text(text = hint, style = type.caption, color = colors.inkSecondary)
            }
            // The value reads as "+8 dp" like the spec, so 0 is visibly "no compensation"
            // rather than an empty state.
            Text(
                text = if (value == 0) "0 dp" else "+$value dp",
                style = type.body,
                color = if (value == 0) colors.inkSecondary else colors.accent,
            )
        }
        val density = LocalDensity.current
        val thumbRadiusPx = with(density) { thumbRadius.toPx() }
        androidx.compose.foundation.Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .height(canvasHeight)
                .pointerInput(safeMax) {
                    // Tap and drag both map the pointer to a value, so the control behaves the
                    // way a slider is expected to. Using raw pointer input (not a draggable
                    // modifier) keeps the mapping identical for the first touch and the drag.
                    fun emit(x: Float) {
                        val travel = size.width - 2 * thumbRadiusPx
                        if (travel <= 0f) return
                        val f = ((x - thumbRadiusPx) / travel).coerceIn(0f, 1f)
                        onChange((f * safeMax).roundToInt())
                    }
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        emit(down.position.x)
                        down.consume()
                        while (true) {
                            val event = awaitPointerEvent()
                            val change = event.changes.firstOrNull { it.id == down.id } ?: break
                            if (!change.pressed) break
                            emit(change.position.x)
                            change.consume()
                        }
                    }
                }
                .semantics {
                    contentDescription = "$title，当前 " + (if (value == 0) "0" else "+$value") + " dp"
                },
        ) {
            val centerY = size.height / 2f
            val travel = (size.width - 2 * thumbRadiusPx).coerceAtLeast(1f)
            // Track spans exactly the thumb's travel range: this is the single fix for the
            // reported mismatch - the bar can never be longer or shorter than where the thumb
            // can physically sit.
            drawLine(
                color = colors.surfaceActive,
                start = Offset(thumbRadiusPx, centerY),
                end = Offset(size.width - thumbRadiusPx, centerY),
                strokeWidth = trackHeight.toPx(),
                cap = StrokeCap.Round,
            )
            if (fraction > 0f) {
                drawLine(
                    color = colors.accent,
                    start = Offset(thumbRadiusPx, centerY),
                    end = Offset(thumbRadiusPx + travel * fraction, centerY),
                    strokeWidth = trackHeight.toPx(),
                    cap = StrokeCap.Round,
                )
            }
            // Circular thumb, centred on the same fraction, so it always sits at the end of
            // the filled segment.
            val thumbX = thumbRadiusPx + travel * fraction
            drawCircle(color = colors.surface, radius = thumbRadiusPx, center = Offset(thumbX, centerY))
            drawCircle(
                color = colors.accent,
                radius = thumbRadiusPx - 2.dp.toPx(),
                center = Offset(thumbX, centerY),
            )
        }
    }
}
