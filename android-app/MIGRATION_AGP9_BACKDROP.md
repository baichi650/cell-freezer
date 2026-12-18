# AGP 9 / Backdrop 迁移报告

**结论**：迁移完成，构建与 95 项单测全绿，真机（模拟器）验证功能正常。
**但玻璃目前跑在实色回退模式**——折射在无 GPU 的模拟器上单帧耗时 2.1 秒，看起来像界面冻结。

---

## 1. 工具链变更（已实测）

| 项 | 迁移前 | 迁移后 |
|---|---|---|
| AGP | 8.7.3 | **9.5.2** |
| Gradle | 8.11.1 | **9.9.2** |
| compileSdk | 35 | **37** |
| targetSdk | 35 | 35（**故意不动**，避免切入 Android 17 行为变更） |
| Kotlin | 2.1.20（独立插件） | **2.2.10（AGP 内置）** |
| KSP | 2.1.20-2.0.1 | **2.3.14** |
| Compose BOM | 2025.04.01 | **2026.04.01** |
| Room | 2.7.2 | **2.8.5** |
| 玻璃库 | Haze 1.6.10 | **Backdrop 1.0.1** |

`version.build` 仍是 **50**，版本号与迁移前一致（这次是工具链迁移，不是新功能发布）。

## 2. 踩到的四个硬坑（都已解决，供以后参考）

### 2.1 AGP 9 内置 Kotlin，不能装 `kotlin.android`
直接报 `org.jetbrains.kotlin.android` 与内置 Kotlin 冲突。必须移除该插件，
但 **`kotlin.compose` 仍要显式应用**，否则报 “Compose Compiler Gradle plugin is required”。

### 2.2 KSP 必须升到 2.3.x
旧 KSP（`2.2.10-2.0.2`）仍用 `kotlin.sourceSets` 注册生成目录，而 AGP 9 报：
> Using kotlin.sourceSets DSL to add Kotlin sources is not allowed with built-in Kotlin.

KSP **2.3.14** 的 `AndroidPluginIntegration` 有显式的内置 Kotlin 分支，换成它即解决。

### 2.3 Backdrop 2.0.1 用不了，必须用 1.0.1
2.0.1 是 **Kotlin 2.4.10** 编译的，而 AGP 9.5.2 内置 Kotlin 是 **2.2.10**，编译器直接拒绝：
> Incompatible classes were found in dependencies … kotlin-stdlib-2.4.10

1.0.1 面向 Kotlin 2.2.21（同属 2.2.x 元数据线），API 完全一致
（`layerBackdrop` / `drawBackdrop` / `lens` / `Highlight` 都在），且 `minCompileSdk=1`。

### 2.4 Backdrop 的致命陷阱：玻璃面板不能在自己的录制层里
这是我踩得最久的一个，两个不同的崩溃形态：

- **`IllegalStateException: Recording currently in progress - missing #endRecording()`**
  —— 两个 `layerBackdrop` 嵌套。
- **`SIGSEGV, Cause: stack pointer is not in a rw map`（512 帧递归）**
  —— 玻璃面板去采样一个包含它自己的层，帧图无限递归。

**规则**：`glassSource` 记录的层 → 玻璃面板必须是它的**兄弟节点**，不能是子节点。

代码里加了两道防线：
1. `GlassRecordingScope` 用 CompositionLocal 传播“当前在录制层内”（用 Effect 不行——
   它在 apply 阶段才执行，子节点 composition 早就结束了）。
2. `liquidGlass(selfNested = true)` 时降级为实色，从根上消除这类崩溃。

## 3. 当前状态与未完成项

### 已完成并验证
- 构建 `BUILD SUCCESSFUL`，**95 项单测 0 失败**
- 登录、首页、文件夹、容器页、孔位面板全部正常渲染
- 容器页滚动、返回、抽屉开合可用
- 无崩溃（`logcat -b crash` 为空）

### 未完成：折射效果未在真机启用
`BackdropSupport.FORCE_FALLBACK = true`。

原因：模拟器是软件光栅化，Backdrop 的 AGSL 折射单帧实测 **2144 ms、跳帧 92**，
交互看起来是冻结的。这与你给的真机 demo 表现不同——demo 在模拟器上能跑，
是因为它是简单静态页；容器页有网格+滚动，负载高得多。

**要在真机启用**：把 `BackdropSupport.kt` 里的 `FORCE_FALLBACK` 改成 `false` 重新打包。

## 4. 回滚方式

迁移前的完整源码备份在：
`.dsh-scratch/tasks/android-scroll-release/pre-agp9-backup/`（82 个文件，
含 `app/build.gradle.kts`、`libs.versions.toml`、全部 `app/src`）。

回滚只需把该目录覆盖回 `android-app/`，并把 wrapper 改回 `gradle-8.11.1-bin.zip`。

## 5. 产物

```
package  com.freezer.mobile.debug
version  1.1.50-debug (versionCode 101050)
compileSdk 37 / minSdk 26 / targetSdk 35
size     21,773,687 bytes
sha256   4CFFF946E32C99F1ED4998FE751384E77AD72130441C046C5C8BB654ADE6E583
签名     Android Debug（与旧包同一证书，可直接覆盖安装）
```
