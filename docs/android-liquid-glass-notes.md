# Backdrop 液体玻璃：正确写法笔记

> 结论先行：**玻璃的观感由「它背后是什么」决定，不只看参数。**
> 同一套代码，demo 通透好看、主工程发灰，是因为 demo 背后是彩色格子，
> 主工程背后是白卡片 + 浅色画布。参数调到极限也改不了这一点。

## 一、能跑通的最小正确结构

```kotlin
val layer = rememberLayerBackdrop()

Box(Modifier.fillMaxSize()) {
    // 1) 录制层：只包「要被折射的内容」，且必须是满屏、无内外 padding 偏移
    Box(Modifier.fillMaxSize().layerBackdrop(layer)) {
        LazyColumn { /* 内容 */ }
    }

    // 2) 玻璃：是录制层的【兄弟】，不是子节点
    TopGlassBar(backdrop = layer, modifier = Modifier.align(Alignment.TopCenter))
    BottomGlassBar(backdrop = layer, modifier = Modifier.align(Alignment.BottomCenter))
}
```

玻璃面板内部：

```kotlin
Modifier.drawBackdrop(
    backdrop = layer,
    shape = { RoundedCornerShape(22.dp) },
    effects = {
        colorControls(saturation = 1.5f)   // ← 关键，见下
        blur(2.dp.toPx())                  // ← 小，别用 20dp+
        lens(12.dp.toPx(), 24.dp.toPx())   // refractionHeight, refractionAmount
    },
    highlight = { Highlight.Ambient },
    shadow = { Shadow.Default },
    innerShadow = { InnerShadow.Default },
)
```

## 二、五个必须知道的坑（都踩过）

### 1. `vibrancy()` 不在发布版里，等价写法是 `colorControls(saturation = 1.5f)`
官方 catalog 用 `vibrancy()`，但 1.0.1 / 2.0.1 的 artifact 里**没有**这个函数（只在
master 分支）。它的实现就是 `colorControlsColorFilter(saturation = 1.5f)`，
而 `colorControls(...)` 发布版里有。

**为什么要它**：模糊会把浅色背景所有色相平均成同一个灰。饱和度 1.5 拉回来，
玻璃才有「颜色透出来」的活感。缺了它，一切都会显灰。

### 2. 玻璃绝不能放在自己的录制层里
两个崩溃形态，都不可 catch：
- `IllegalStateException: Recording currently in progress - missing #endRecording()`
  —— 两层 `layerBackdrop` 嵌套
- `SIGSEGV, Cause: stack pointer is not in a rw map`（512 帧递归）
  —— 面板采样到「包含自己的层」，Skia 不检测环，帧图无限递归直到 RenderThread 死

**判断方法**：录制层 = `Box.layerBackdrop`，玻璃必须是它的兄弟。
如果页面层级复杂（tab 里套页面、页面里又有顶栏），最容易犯这个错。

### 3. `blur` 越大越灰
`blur(20dp+)` 会把背景抹成均匀色块 —— 那就是「磨砂灰塑料」的观感来源。
官方用 `blur(2.dp)`，材质感主要交给 `lens`（折射），不是模糊。

### 4. 别叠加白色蒙版
`Highlight.Ambient` 本身是 normal blend 的白色（alpha 0.38）。
再额外画一层对角白渐变 → 双重白洗 → 必灰。
另外 `InnerShadow` 在浅色画布上会显成灰边框，按需去掉。

### 5. 不要用 `Paint.setRenderEffect` 做能力探测
API 37 已移除。而且**像素探测会误判**：本机模拟器（skiagl）探测返回 false，
但 `drawBackdrop` 实际正常工作 —— 我因此给所有面板走了「不透明回退」，
整轮排查都在追一个假象。**按 API 级别判断（blur≥31，lens≥33）就够了**，
和官方一致。

## 三、`Modifier.liquidGlass` 的两个约束

1. **不要标 `@Composable`**。composable 的 Modifier 工厂每次重组都会重建，
   节点身份丢失 → 手势进行中被替换 → 界面看起来「冻住」。
   需要在组合期读的值（如是否嵌套）用**参数传进来**。

2. **修饰符顺序**：`drawBackdrop` 要在内层 `padding` 之前，
   否则采样用的矩形是内缩后的内容框而非面板本身。

## 四、什么情况下会「发灰」（排查清单）

按顺序问：

1. **背后是什么？** 浅色画布/白卡片 → 本身就没有对比度，改参数无用。
   要么让内容能滑到玻璃下（demo 就是内容贴着顶栏），要么接受它淡。
2. **有没有 `colorControls(saturation = 1.5f)`？** 没有 → 补上。
3. **blur 是不是偏大？** >8dp → 降到 2–3dp。
4. **有没有额外白色叠加？** 有 → 删掉。
5. **面板是否在自己的录制层里？** 是 → 会崩，不是灰。
6. **tint alpha 是否过高？** 浅色模式 >0.25 → 降到 0.08–0.15。

## 五、当前主工程的状态

- 结构：已按上面的正确写法重构（`GlassSurface.kt`）
- 参数：已对齐 demo（saturation 1.5 / blur 2–4dp / lens 12–16dp）
- **仍然偏淡**：因为容器页顶栏背后是「白色 GroupedCard 顶部留白 + 浅灰画布」，
  没有彩色内容可透。**这是内容问题，不是玻璃问题。**
- 卡片的白色与网格居中是刻意的（保证格子尺寸可读），不能为了玻璃效果改动。

## 六、相关文件

| 文件 | 作用 |
|---|---|
| `android-app/app/src/main/java/com/freezer/mobile/ui/theme/GlassSurface.kt` | 玻璃实现（当前正确版本） |
| `android-app/app/src/main/java/com/freezer/mobile/ui/theme/BackdropSupport.kt` | 能力判断（按 API 级别，无探测） |
| `glass-demo/` | 独立可运行参考工程，真机验证效果用它 |
| `android-app/MIGRATION_AGP9_BACKDROP.md` | 工具链迁移记录（AGP9/KSP/编译期坑） |
