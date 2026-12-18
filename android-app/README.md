# Freezer Android（`android-app/`）

现有 Freezer 服务（HTTP API）的独立安卓客户端：日常以**读取**为主，少量**放入**。
服务端库存源为 `MountedFsStorage`，客户端只通过 Freezer HTTP API 访问，不直连远程 WebDAV。
服务端基线固定为 `deploy-package/`，本目录不改动任何服务端源码。

- 包名 `com.freezer.mobile`（debug 为 `com.freezer.mobile.debug`）
- `minSdk 26` / `targetSdk 35` / `compileSdk 35`
- Kotlin 2.1.20 + Compose (Material 3) + Room 2.7 + DataStore + OkHttp 4.12 +
  kotlinx.serialization + Navigation-Compose，手写 `AppContainer`（无 Hilt）

---

## 1. 环境准备

需要 JDK 21 与 Android SDK（Platform 35、Build-Tools 35.0.0、Platform-Tools）。Gradle 由仓库内的 wrapper 固定为 8.11.1，无需单独安装。

1. 安装 JDK 21（Temurin / Zulu / Microsoft 均可），并设置 `JAVA_HOME`。
2. 安装 Android SDK（Android Studio 的 SDK Manager，或 `cmdline-tools`）：
   ```powershell
   sdkmanager --sdk_root=$env:ANDROID_HOME "platform-tools" "platforms;android-35" "build-tools;35.0.0"
   sdkmanager --sdk_root=$env:ANDROID_HOME --licenses
   ```
3. 在 `android-app/local.properties` 写入 SDK 路径（**不要提交**）：
   ```
   sdk.dir=C\:\\path\\to\\android-sdk
   ```
4. 在 `android-app/` 下执行：
   ```powershell
   .\gradlew.bat :app:assembleDebug
   ```

> `tools/android-env.ps1` 保留了开发者本机的可选环境脚本（指向仓库外的 `.toolchain/`），一般无需使用。

---

## 2. 构建与测试命令

```powershell
. .\android-app\tools\android-env.ps1
Set-Location .\android-app

# 编译
.\gradlew.bat --no-daemon --console=plain :app:compileDebugKotlin

# 单元测试（JVM，无需设备）
.\gradlew.bat --no-daemon --console=plain :app:testDebugUnitTest

# 产物
.\gradlew.bat --no-daemon --console=plain :app:assembleDebug
# → app/build/outputs/apk/debug/app-debug.apk
```

服务端契约测试（Python，直接启动真实后端，不需要 Android 设备）：

```powershell
$env:PYTHONIOENCODING='utf-8'
# 默认测 deploy-package/freezer_app.py
python .\android-app\tests\contract\test_server_contract.py

# 测 Docker Compose 实际构建的那份源码
$env:FREEZER_APP_DIR = "deploy-package/docker"
python .\android-app\tests\contract\test_server_contract.py
```

仓库既有服务端回归（只读子代理也用它复核）：

```powershell
python .\android-app\tests\run_server_regressions.py
```

---

## 3. 发布签名

`app/build.gradle.kts` 的 `release` 构建**没有**写死签名配置，`keystore` 不入库。
由使用者自己生成并保管：

```powershell
keytool -genkeypair -v -keystore freezer-release.jks -keyalg RSA -keysize 2048 `
  -validity 10000 -alias freezer
```

`android-app/keystore.properties`（**不要提交**，`.gitignore` 已排除）：

```properties
storeFile=../freezer-release.jks
storePassword=******
keyAlias=freezer
keyPassword=******
```

发布构建时把以下内容加到 `app/build.gradle.kts` 的 `android { }` 内：

```kotlin
val keystorePropsFile = rootProject.file("keystore.properties")
if (keystorePropsFile.exists()) {
    val props = java.util.Properties().apply { keystorePropsFile.inputStream().use { load(it) } }
    signingConfigs {
        create("release") {
            storeFile = file(props.getProperty("storeFile"))
            storePassword = props.getProperty("storePassword")
            keyAlias = props.getProperty("keyAlias")
            keyPassword = props.getProperty("keyPassword")
        }
    }
    buildTypes.getByName("release") {
        signingConfig = signingConfigs.getByName("release")
    }
}
```

然后 `.\gradlew.bat :app:assembleRelease`，产物在
`app/build/outputs/apk/release/app-release.apk`。

---

## 4. 依赖决策记录（M0 必须验证项）

### 4.1 Haze 玻璃拟态：2.1.0 与 1.7.3 都不可用

方案 §3.4 指定 Haze 2.1.0，冲突时退回 1.7.3。实测（2026-11-22）：

```
haze-android:2.1.0     minCompileSdk=37
haze-android:1.7.3     minCompileSdk=37
haze-android:1.6.10    minCompileSdk=1     ← 唯一可用
```

Gradle 报错原文：

```
> Execution failed for task ':app:checkDebugAarMetadata'.
   > 41 issues were found when checking AAR metadata:
     1.  Dependency 'dev.chrisbanes.haze:haze-glass-android:2.1.0' requires libraries
         and applications that depend on it to compile against version 37 or later
         of the Android APIs.
         :app is currently compiled against android-35.
         Also, the maximum recommended compile SDK version for Android Gradle plugin
         8.7.3 is 35.
```

另外 `haze-glass` **没有** 1.7.3 版本（只有 2.0.0 起），所以方案里的“退回 1.7.3
或改用 `haze-blur`”两条退路都不成立。

**结论**：使用 `dev.chrisbanes.haze:haze:1.6.10`（AGP 8.7.3 / compileSdk 35 可解析、可编译）。
差异只在 API 形状，不在能力：1.6.10 提供 `hazeSource` + `hazeEffect`（模糊、染色、
噪声），没有 `haze-glass` 模块，因此玻璃实现为**同位置的半透明模糊染色**。
方案 §3.4.2 的白名单（顶栏 / 底栏 / 浮层）和不放进 `LazyColumn` item 的红线保持不变。

要升级到真正的 `haze-glass`，需要同时把 `compileSdk` 提到 37、AGP 提到支持 37 的版本
——那会突破本方案“固定 compileSdk 35”的约束，因此本次不做。

### 4.2 其他版本固定理由

| 依赖 | 版本 | 说明 |
| --- | --- | --- |
| AGP | 8.7.3 | 与 Gradle 8.11.1 / JDK 21 组合稳定；KSP 2.1.20-2.0.1 兼容 |
| Kotlin | 2.1.20 | 与 KSP 2.1.20-2.0.1 严格配对 |
| Room | 2.7.2 | 支持 KSP；`fallbackToDestructiveMigration(dropAllTables = true)` 新签名 |
| Compose BOM | 2025.04.01 | 与 Kotlin 2.1.20 的编译器插件配套 |
| OkHttp | 4.12.0 | 方案指定；需要精确控制非 2xx body 解析 |

---

## 5. 工程结构

```
android-app/
├── settings.gradle.kts           # 仓库：google / mavenCentral / 阿里云镜像
├── build.gradle.kts
├── gradle/libs.versions.toml
├── gradle.properties
├── tools/android-env.ps1         # 本机工具链环境变量
├── tests/
│   ├── contract/test_server_contract.py   # 针对 deploy-package 的契约测试
│   └── run_server_regressions.py          # 跑仓库既有回归套件
└── app/
    ├── build.gradle.kts
    ├── proguard-rules.pro
    ├── schemas/                  # Room 导出的 schema（migration 依据）
    └── src/
        ├── main/
        │   ├── AndroidManifest.xml
        │   ├── res/xml/network_security_config.xml   # 允许内网 http 明文
        │   └── java/com/freezer/mobile/
        │       ├── FreezerApp.kt / AppContainer.kt / MainActivity.kt
        │       ├── core/         PositionCodec, Result, TimeText, SecureStore
        │       ├── data/
        │       │   ├── api/      FreezerApi, ApiModels
        │       │   ├── db/       FreezerDb, Daos, Entities
        │       │   ├── mapper/   VialFields（字段/未知键/类型裁剪）
        │       │   ├── prefs/    SettingsStore（DataStore + Keystore）
        │       │   └── repo/     Auth / Catalog / Write
        │       └── ui/
        │           ├── theme/    FormaTokens（iOS 色板/字阶/度量）、Shapes、
        │           │             GlassSurface（Haze）、Surfaces、FreezerTheme
        │           ├── nav/      Routes
        │           ├── component/ BoxMapCanvas, Components, Fields
        │           └── screen/   login / home / folder / box / search / settings

### 5.1 视觉与组件（本轮重设计）

设计语言参照两个来源：

1. **`res/drawable/` 里的图标**——启动图标与深色启动背景取自该目录
   （`ic_launcher_foreground.xml` 是深蓝 `#0B2340` 上的线性文档标记），
   `ic_launcher_background` 也用同一深蓝，因此**品牌色 = `#0B2340`**，
   用于主按钮与大标题底衬。
2. **Convx（github.com/cosmictaserdev-creator/Convx）**——采用它的
   iOS/Cupertino 设计系统骨架：
   - **色板**：iOS system colours（`systemBlue #007AFF`、`systemRed #FF3B30`、
     `systemOrange #FF9500`、`systemGreen #34C759` 等），浅色画布 `#F2F2F7`，
     深色画布 `#000000` + `#1C1C1E` 卡片；
   - **字阶**：iOS 十一级文本样式（largeTitle 34/W800 到 caption2 11/W600），
     大标题用 W800 + 负字距；
   - **形状**：卡片 14dp、大卡片 18dp、Sheet 24dp 上圆角；**胶囊**只用于
     搜索框、分段控件、标签栏选中胶囊和主按钮；
   - **玻璃**：`hazeSource` + `hazeEffect`（模糊 + 染色 + 0.5dp 发丝边），
     仅用于顶栏、标签栏、底部 Sheet 与登录卡片。

> ⚠️ 与方案文档 §3.5 的冲突：原规范是 Notion 风格（米色 `#f7f6f3`、**禁止胶囊**、
> 3–8dp 圆角）。本轮按用户要求改为 iOS/Cupertino，**胶囊与 14/18/24dp 圆角
> 是刻意引入的**。若需回到 Notion 风格，改 `FormaTokens.kt` 的色板与
> `Shapes.kt` 的圆角即可，组件 API 不变。

**保持不变的两条硬约束**：

- 玻璃**绝不**用于样本网格或 `LazyColumn` 的 item（每帧重采样会丢帧）；
- 触控目标 ≥ 48dp，列表行 56/64dp（戴手套操作）。

**组件对照**：

| 组件 | 位置 | 说明 |
| --- | --- | --- |
| `FreezerColors` / `FreezerTypography` / `FreezerMetrics` | `theme/FormaTokens.kt` | 全部设计令牌 |
| `GlassTopBar`、`GlassBottomBar`、`glassSurface()` | `theme/Surfaces.kt`、`theme/GlassSurface.kt` | 玻璃 chrome |
| `GroupedCard`、`GroupedRow`、`InsetDivider`、`SectionHeader` | `theme/Surfaces.kt` | iOS 分组列表 |
| `FilledButton`、`TintedTextButton`、`SegmentedControl` | `theme/Surfaces.kt`、`component/Components.kt` | Cupertino 控件 |
| `OccupancyBar`、`SampleTypeChip`、`BoxRow`、`LockGlyph` | `component/Components.kt` | 数据展示 |
| `UnderlineField` | `component/Fields.kt` | 圆角填充输入框（保留旧名） |
| `BoxMapCanvas`、`SelectableBoxMap` | `component/BoxMapCanvas.kt` | Canvas 自绘地图，3dp 圆角 |

        └── test/                 # 49 个 JVM 单元测试
```

---

## 6. 服务端契约要点（实现所依据的部分）

| 主题 | 实现 |
| --- | --- |
| 孔位键 | 一律 `1-1`、`9-12`（1 基 `行-列`）。`A1` 只由 `PositionCodec.display()` 生成，绝不提交或缓存。 |
| `authoritative.boxData` | 按**完整 `BoxPayload`** 解析，孔位在 `boxData.vials`（`Map<String, JsonObject>`），不是顶层 `Map<String, VialRecord>`。 |
| `summary_ref` | 无 `boxData`，客户端立即 `GET /api/boxes/{id}` 刷新。 |
| 整条替换 | 写入是整条替换，因此在**原始 JSON 副本**上改字段；未知字段（`customFieldXYZ`）与未改动字段原样回传。 |
| 抗体双命名 | 读 `host ?? antibodySpecies`、`manufacturer ?? antibodyManufacturer`、`catalogNumber ?? antibodyCatalogNumber`；写统一用 `host/clonality/application/manufacturer/catalogNumber`。 |
| 类型裁剪 | `VialFields.notApplicable(type)` 与服务端裁剪表一致；切换类型时先弹确认。 |
| 全局写锁 | 全应用唯一 `Mutex`，覆盖 commit / clear / 批量 / 日志补报。 |
| 409 manifest-only | 刷新容器；目标容器 `boxRev`/`contentHash` 未变则自动重试一次。 |
| 409 box revision | 进入冲突界面，保留输入，可“刷新并保留输入”。 |
| 500 | 退避 800ms / 2s，各刷新一次容器后重试，最多 2 次；仍失败提示“服务器繁忙”（不是数据冲突）。 |
| 502 `restore_incomplete` | **立即停止**，展示 `repairTask`，不重试。 |
| 日志 | 写入成功后调用 `POST /api/logs`；失败写入 `pending_logs` 待重试，不回收样本。客户端不发送 `actor`。 |
| 批量 | 单容器 ≤24 格、逐格串行；目标容器 409 停止并报告已写入数；整批汇总成一次日志（共享 `batchId`/`batchSize`）。 |
| 占位节点 | 服务端返回的 `_placeholder` / `_noAccess` / `rows==0&&cols==0` 直接渲染为锁定卡片，不进入网格，点击不发请求。 |
| 只读模式 | 本地开关，仅隐藏写入入口，**不是**权限边界。 |

---

## 7. 已知限制

- **附件**：只显示 `attachments.size`，不做预览/上传（M5，且需服务端先完成
  `attachments/open` 鉴权）。
- **不做的功能**：建/删文件夹与容器、移动、重命名、可见性切换、Excel 导入导出、
  日志页面、液氮罐拟真视图、扫码定位、离线写队列。
- **真机长测**：本轮构建环境无 Android 设备/模拟器，`assembleDebug` 与单元测试均通过，
  但**未做真机安装与长测**（见执行报告“未完成项”）。
- **玻璃主题**：默认实色；玻璃只在顶栏/底栏/浮层，且当前是 1.6.10 的模糊+染色实现。

---

## 8. 相关文档

- [接口契约](../docs/ANDROID_CONTRACT_TEST.md) — 逐条接口验证及实际响应样例
- `../docs/android-user-guide.md` — 用户上手说明
- [Android 实现方案](../docs/ANDROID_APP_IMPLEMENTATION.md) — 设计与数据模型
