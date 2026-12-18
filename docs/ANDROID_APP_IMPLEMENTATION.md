# Freezer Android 端实现方案（框架先行版）

> 目标：为现有 Freezer WebDAV 系统做一个**独立的安卓 APK**，定位是「日常读取为主 + 少量放入」的随身客户端。
> 本文件是框架级实现方案：边界、契约、数据模型、同步策略、页面结构、里程碑与验收标准。
> 服务端基线固定为 `deploy-package/`。本方案只实现 `android-app/`，不修改服务端，与 `mobile-android/`（旧 WebView 壳）并存，互不影响。
> 本地契约测试默认导入 `deploy-package/freezer_app.py`；`deploy-package/docker-compose.yml` 实际构建 `deploy-package/docker/freezer_app.py`。两份 deploy-package 服务端源码必须保持同一 API 契约。

状态：方案待评审 → 评审通过后按 M0~M4 落地（M5 附件为可选项）
最后核对时间：2026-11-22（对接 deploy-package 两份服务端源码）

---

## 1. 定位与原则

| 维度 | 决定 |
| --- | --- |
| 用户场景 | 站在冰箱前，用手机查「这个盒子里 A3 是什么」「把这管细胞记到 B5」 |
| 交互重心 | 读 90% / 写 10% |
| 网络 | 实验室内网，可能走 http；机房间信号差 |
| 数据权威 | **服务端是唯一权威**（remote SOT），客户端只是缓存视图 |
| 写入范围 | 单格写入/编辑/清空 + 多选批量放入（同一批同样本） |
| 不做 | 建/删文件夹、建/删容器、移动、导入导出、权限管理、备份 |

### 1.1 设计原则

1. **写操作必须联网**，不做离线写队列——后端是 `expectedBoxRev + expectedContentHash` 乐观锁，离线排队必然大面积 409，且回放顺序无法保证。
2. **读操作可离线**，用 Room 缓存最近同步的快照，断网时带「离线数据 · 同步于 X 分钟前」横幅。
3. **所有写入全局串行化**（不是按容器）——同一时刻全应用只有一个写在途，成功后用响应里的新 `boxRev/contentHash` 续下一次。理由见 §4.5 坑 9：服务端按容器加锁，但索引文件是全库共享的，不同容器并发写会互相踩踏。
4. **不复制网页端的 3D 冰箱视图**。手机端只做「文件夹树 → 容器列表 → 孔位网格 → 样本详情」，冰箱/液氮罐的拟真视图留给桌面端。

---

## 2. MVP 范围

### 2.1 本期范围（M1-M3）

- 首次启动：填服务器地址 → 账号密码登录 → 记住地址与令牌
- 文件夹树浏览（含私有文件夹占位提示）
- 容器列表（搜索、显示占用/容量）
- 孔位网格：8×12 之类自适应、行列标签、已占用染色、空位可点
- 样本详情：类型、名称、编号、日期、序列、浓度、抗体/质粒字段、备注
- 搜索：按名称/编号/备注/位置，跳转到具体孔位
- 单格写入：新建/编辑/清空一个孔位
- 批量放入：框选多个**空**孔位，一次填入同样本（手填或从已有样本复制）
- 离线只读：最近浏览过的容器可离线查看
- 冲突处理：409 时提示「已被他人修改」并刷新，保留用户输入

> 样本详情里**只显示附件数量**（`attachments.size`），不做预览、不做上传。附件能力整体延后（见 §2.2）。

### 2.2 本期不做

建/删/移动文件夹与容器、重命名、可见性切换、Excel 导入导出、日志页面、审批/统计、液氮罐与低温冰箱拟真视图、多账号切换、桌面小组件、扫码定位。

**附件预览与上传**（含拍照）不在本期：它需要图片压缩、大 body 分片、`/api/attachments/commit` 的 keep/remove 对账，是一块独立工作量。数据结构里保留 `attachments` 字段以便将来接入，M5 作为可选阶段（§12）。

### 2.3 已确定的实现选择

1. **允许 http 明文**：内网部署可使用 `http://192.168.x.x:8362`，登录页对 http 地址显示黄字提示。
2. **批量放入上限**：单次 ≤ 24 格且 ≤ 1 个容器，超过则提示「请分批」。
3. **最近浏览**：只保存本地记录，不调用 `POST /api/user/recent-boxes`。

---

## 3. 技术栈与工程结构

### 3.1 选型

| 层 | 选择 | 理由 |
| --- | --- | --- |
| 语言/UI | Kotlin 2.x + Jetpack Compose (Material 3) | 原生、启动快、包体小 |
| 最低版本 | minSdk 26 / targetSdk 35 / compileSdk 35 | Keystore、自适应图标、通知权限都够用；Haze 支持 API 23+，无障碍透明设置 Mapping 需 API 31+ |
| 构建 | AGP 8.7.x + Gradle 8.9 + Kotlin DSL | 与现有 `mobile-android` 的 groovy 脚本无关，新工程单独一套 |
| 网络 | OkHttp 4.12 + kotlinx.serialization 1.7 | 需要精确控制错误码与非 2xx body 解析 |
| 并发 | Kotlin Coroutines + Flow | |
| 本地库 | Room 2.6（含 `@TypeConverter` 存 JSON） | 快照缓存 |
| 设置 | DataStore Preferences + Keystore 封装 | 令牌加密存储 |
| 图片 | Coil 2.7 | 附件缩略图（M5 启用，先加依赖不吃亏） |
| 导航 | Navigation-Compose | |
| DI | 手写 `AppContainer`（不引 Hilt） | 模块少，少一层注解处理，编译更快 |
| **玻璃效果** | **Haze 2.1.0**（`haze` + `haze-glass`），Apache-2.0 | 见 §3.4 |

### 3.4 玻璃拟态：Haze 与使用边界

选型：[chrisbanes/haze](https://github.com/chrisbanes/haze) 2.1.0，Maven Central 正式版，Android API 23+。
作者 Chris Banes（Google Android 团队），被 Tivi 等应用使用。比自写 `Modifier.blur()` 强——后者只能模糊自身内容，做不到「透过面板看到背后的模糊背景」。

```kotlin
// libs.versions.toml
haze = "2.1.0"
// app/build.gradle.kts
implementation("dev.chrisbanes.haze:haze:$haze")
implementation("dev.chrisbanes.haze:haze-glass:$haze")   // 只用 blur 则换成 haze-blur
```

⚠️ **版本注意事项**：Haze 2.1.0 依赖 `org.jetbrains.compose.*` 1.12.2 + Kotlin 2.4.21。纯 Android 项目（非 Compose Multiplatform）引入时以 `androidx.compose.*` 为主，Gradle 会把 jetbrains 版当传递依赖。**M0 第一件事就是验证依赖能解析**；若冲突，退回 Haze 1.7.3（依赖 CMP 1.12.0 / Kotlin 2.3.20）或改用 `haze-blur` 单模块。

#### 3.4.1 性能红线（官方实测，Pixel 8a / 60Hz）

| 场景 | 结果 | 结论 |
| --- | --- | --- |
| Glass `Balanced`（默认） | 帧预算余量 7.9ms | 可用 |
| Glass `Quality` | 余量 6.7ms | 谨慎 |
| **玻璃容器包住 40–45 成员密集网格** | **比独立成员多耗约 7ms，两者都错过 60Hz 截止** | **禁止** |
| `inputSharing` 实验特性 | 每个全屏源多占 25–33 MiB GPU | 默认不开 |

**因此：玻璃绝对不能用在样本网格或滚动中的容器列表上。**

#### 3.4.2 允许使用玻璃的地方（白名单）

| 用 | 不用 |
| --- | --- |
| 顶部栏、底部导航 | 样本网格的格子 |
| 弹出面板、底部抽屉（覆盖静态内容） | 滚动中的容器卡片列表 |
| 登录页（整屏静态） | 表单输入区 |

#### 3.4.3 降级策略（必须实现）

`GlassAccessibilitySettings` 的三个参数：

- `reduceTransparency` ← 系统「减弱透明度」开关
- `increaseContrast` ← 系统「高对比文字」
- `showBorders` ← 系统「显示边框」（如有）

**注意：Haze 不读平台无障碍设置，必须自己映射**：

```kotlin
CompositionLocalProvider(
    LocalGlassAccessibilitySettings provides GlassAccessibilitySettings(
        reduceTransparency = systemReduceTransparency,
        increaseContrast = systemHighContrast,
        showBorders = false,
    ),
) { … }
```

Android 没有跨设备统一的「减弱透明度」系统开关。高对比度可从 `AccessibilityManager` 或对应系统设置读取；透明度设置以 APP 内开关为准，并在 M0 设备矩阵中验证。

**APP 内开关**：「减弱透明效果」默认跟随系统；用户手动关掉后强制走实色。
两个主题（Notion 实色 / 玻璃）共用同一套布局，只换 Surface 实现。

#### 3.4.4 双主题（已定：先做两套，实测定去留）

| 主题 | 内容区 | 浮层/导航 |
| --- | --- | --- |
| **Notion 实色**（默认） | 米色 `#f7f6f3` / 深色 `#191919`，无阴影 | 与内容区同色 + 1px 边框 |
| **Notion + 玻璃** | 同上（**不变**） | `hazeGlass` 玻璃 |

关键：**两套主题的差别只在浮层与导航**，内容区完全一致。这样切换主题不影响可读性，也不影响网格性能。
深色跟随系统（`isSystemInDarkTheme()`），不提供 APP 内手动切换（玻璃外观跟随系统主题，Haze 自己会处理明暗响应）。

### 3.5 视觉基调（Notion 风格沿用网页端规范）

从 `NOTION_STYLE_COMPLIANCE.md` 提取，保证跨端观感一致：

| 项 | 值 |
| --- | --- |
| 浅色画布 | `#f7f6f3` |
| 深色画布 | `#191919` |
| hover / active | `#efedea` / `#e3e1db` |
| 主文字 / 次文字 / 弱文字 | 对比度分别 13.49:1 / 6.74:1 / 4.93:1 |
| 圆角 | 3 / 5 / 6 / 8 dp（**禁止胶囊**） |
| 阴影 | 内容卡片**无阴影**；仅浮层 `shadow-md` |
| 渐变 | **禁止** UI 渐变 |
| 动效 | 统一 150ms `cubic-bezier(.2,.6,.35,1)`，**禁止 translate/scale** |
| 按钮 | 空闲态**透明底**，仅 `.primary` 深墨填充，`.danger` 红底 |
| 输入框 | **下划线式**：透明底、0 圆角、底部 1px；聚焦 2px `#2383e2` |
| 字体 | 系统栈（`system-ui` / PingFang SC / Microsoft YaHei），**不用 Inter** |

**例外（与网页不同的地方）**：手机端触控区必须 ≥ 48dp、列表行高 ≥ 64dp。
网页端追求紧凑，手机端以「戴手套可点」优先，这是唯一有意偏离网页的地方。

### 3.2 目录结构

```
android-app/
├── settings.gradle.kts
├── build.gradle.kts
├── gradle/libs.versions.toml
├── gradle/wrapper/…
└── app/
    ├── build.gradle.kts
    ├── proguard-rules.pro
    └── src/main/
        ├── AndroidManifest.xml
        ├── res/xml/network_security_config.xml
        ├── res/values/{strings.xml,themes.xml}
        └── java/com/freezer/mobile/
            ├── FreezerApp.kt
            ├── AppContainer.kt
            ├── MainActivity.kt
            ├── core/
            │   ├── PositionCodec.kt        // "1-1" 编解码
            │   ├── Result.kt               // ApiResult / ApiError
            │   ├── TimeText.kt
            │   └── SecureStore.kt          // Keystore AES-GCM
            ├── data/
            │   ├── api/
            │   │   ├── FreezerApi.kt       // OkHttp 封装
            │   │   ├── ApiModels.kt        // DTO（@Serializable）
            │   │   └── ApiException.kt
            │   ├── db/
            │   │   ├── FreezerDb.kt
            │   │   ├── FolderDao.kt / BoxDao.kt / SampleDao.kt
            │   │   └── entities.kt
            │   ├── prefs/SettingsStore.kt
            │   └── repo/
            │       ├── AuthRepository.kt
            │       ├── CatalogRepository.kt   // 树 + 容器列表
            │       ├── BoxRepository.kt       // 单容器 + 孔位
            │       └── WriteRepository.kt     // 写入队列
            │       └── (AttachmentRepository.kt)  // M5 再建
            └── ui/
                ├── theme/
                │   ├── NotionColors.kt        // §3.5 色板
                │   ├── NotionType.kt          // 字号/行高
                │   ├── FreezerTheme.kt        // 实色 / 玻璃 两套 Surface
                │   └── GlassSurface.kt        // Haze 封装 + 无障碍映射
                ├── nav/AppNav.kt
                ├── screen/
                │   ├── setup/ServerSetupScreen.kt
                │   ├── login/LoginScreen.kt
                │   ├── home/HomeScreen.kt            // 搜索 + 最近横滑 + 树入口
                │   ├── folder/FolderDrillScreen.kt   // 逐层下钻
                │   ├── box/BoxDetailScreen.kt        // 地图 + 列表同屏
                │   ├── detail/SampleDetailSheet.kt   // 底部抽屉
                │   ├── edit/SampleEditScreen.kt
                │   ├── batch/BatchPutScreen.kt       // 多选态
                │   ├── search/SearchScreen.kt
                │   └── settings/SettingsScreen.kt
                └── component/
                    ├── BoxMapCanvas.kt        // 只读占用地图（Canvas 自绘）
                    ├── SampleRow.kt           // 64dp 列表行
                    ├── OccupancyBar.kt        // 迷你进度条（含配色分档）
                    ├── RecentBoxCarousel.kt   // 最近横滑卡片
                    ├── Breadcrumb.kt          // 面包屑
                    ├── OfflineBanner.kt
                    ├── SampleTypeChip.kt      // 颜色+文字双编码
                    └── ConflictDialog.kt
```

### 3.3 环境前置（本机当前缺）

当前机器**没有** Android SDK / JDK / Gradle，只有 Node。开工必须先装：

1. 安装 Android Studio（自带 JDK 21 + SDK Manager），或手装 Temurin JDK 21 + `cmdline-tools`。
2. 装 SDK Platform 35、Build-Tools 35.0.0、Platform-Tools。
3. `local.properties` 写 `sdk.dir=…`（不入库）。
4. 首次 `gradle wrapper --gradle-version 8.9` 生成 wrapper，之后统一用 `./gradlew`。
5. 命令行构建：`./gradlew :app:assembleDebug`，产物 `app/build/outputs/apk/debug/app-debug.apk`。

---

## 4. 服务端契约（已逐条核对 deploy-package 源码）

> 以下字段名、状态码、响应结构均来自 deploy-package 服务端源码，APK 只适配这一份服务端契约。

### 4.1 认证

```
POST /api/auth/login
{ "username": "alice", "password": "***" }
→ 200 { ok, token, session: { token, username, displayName, role, permissions{…}, createdAt, expiresAt }, webdavReady, auth{…} }
→ 401 { ok:false, reason:"invalid_credentials" }
```

- 后续所有业务接口带 `Authorization: Bearer <token>`（也接受 `X-Auth-Token`）。
- 令牌有效期由 `tokenTtlHours` 决定，默认 **168 小时（7 天）**，服务端持久化在 `auth_sessions.json`，重启不掉线。
- 401 语义：令牌失效/过期，客户端清令牌回登录页，**不要**自动重试。
- 登出：`POST /api/auth/logout`（带 Bearer）。

### 4.2 读取

**`GET /api/health`** —— 无需认证，用于「测试连接」。

```json
{ "ok": true, "service": "freezer-local", "webdavReady": true,
  "storageBackend": "fs", "dataRoot": "/app/data",
  "miniAuth": { "configured": true, "userCount": 3, "tokenTtlHours": 168 } }
```

**`GET /api/bootstrap`** —— 全量快照（结构 + 所有容器的完整格子）。字段：

| 字段 | 说明 |
| --- | --- |
| `user` | `{username, displayName, role, permissions{}}` |
| `folders[]` | `{id, name, nameZh, nameEn, parentId, totalBoxes, totalCapacity, totalSamples, visibility, ownerUsername, sortOrder, displayType?, fridgeSpec?, …}` |
| `boxesFull{}` | boxId → `{id, name, folderId, rows, cols, rowLabels?, colLabels?, vials{}, visibility, ownerUsername}` |
| `vialUpdatedAt{}` | `"boxId::pos"` → ISO 时间 |
| `manifestRevision` / `indexRevision` / `indexHash` | 整库版本 |
| `announcements[]` / `preferences{recentBoxIds,theme}` | 可选展示 |

私有隔离规则（**必须照做**）：

- 无权访问的文件夹被替换为 `{ _noAccess:true, _placeholder:true, name:"私人文件夹", totalBoxes:0 }`
- 无权访问的容器被替换为 `{ _noAccess:true, _placeholder:true, name:"私人容器", rows:0, cols:0, vials:{} }`
- 客户端遇到 `_placeholder` 一律渲染成灰色锁形卡片，**禁止进入**，也不要当成真实容器缓存。

### 4.2.1 ✅ 已修复：另外四个读接口不做私有隔离（2026-11-22）

**状态：已修复并验证通过。** 修复前后对比（脚本：`tests/probe_visibility_read_endpoints.py`）：

| 接口 | 修复前 | 修复后 |
| --- | --- | --- |
| `/api/bootstrap` | ✅ 正确占位（对照组） | ✅ 不变 |
| `/api/folders` | ❌ 泄露他人私有文件夹名、`ownerUsername`、`totalBoxes` | ✅ 占位（保留 `id`/`parentId`/`sortOrder`，名字变「私人文件夹」，统计归零，位置元数据全删） |
| `/api/boxes` | ❌ 泄露私有容器名、`sampleCount`、`boxRev`、`contentHash` | ✅ 直接剔除（容器是叶子，不需要占位） |
| `/api/boxes/{id}` | ❌ 200 完整返回全部样本明细 | ✅ 404，响应体与「容器不存在」**逐字节相同**（不作存在性预言机） |
| `/api/search` | ❌ 返回私有容器里的样本名与位置 | ✅ 双重过滤（容器可见 + 父文件夹可见） |

```
修复前: [/api/folders] LEAK  [/api/boxes] LEAK  [/api/boxes/id] 200 LEAK  [/api/search] LEAK  → exit 1
修复后: [/api/folders] isolated  [/api/boxes] isolated  [/api/boxes/id] 404 blocked  [/api/search] isolated → exit 0
```

实现：deploy-package 服务端源码使用共用方法 `_visible_scope(session, index, box_details)`，四个 handler 都按同一套规则处理可见性。

**对安卓端的影响（重要，简化了实现）**

1. `GET /api/boxes/{id}` 已按 deploy-package 的可见性契约返回 404。客户端不需要自行实现另一套权限判断。
2. **搜索直接使用 `/api/search`**：有网时搜索全库，无网时回退本地 Room 搜索。
3. `/api/folders` 的占位节点**不带 `displayType`/`fridgeSpec` 等字段**。客户端渲染占位节点时不读取这些字段。

**注意：仍有三个未修复的服务端越权点**。M1-M4 不调用这些接口，M5 前需要完成附件接口修复（见 §4.2.2）。

### 4.2.2 剩余三个安全缺陷（已排期修复中）

审计发现，已用 `tests/probe_anonymous_endpoints.py` 实测确认：

| 接口 | 问题 | 实测 | 严重度 | 处置 |
| --- | --- | --- | --- | --- |
| `GET /api/attachments/open` | **完全没有鉴权**，只校验路径前缀 | 不带 token 即返回私有附件原文（200） | 🔴 高 | ✅ 决定修：**只认 Bearer + 校验 box 可见性** |
| `GET /api/repair-tasks` | **完全没有鉴权** | 匿名 200，泄露 `boxId`/`pos`/`residualPaths` | 🟠 中 | ✅ 决定修：补 `_require_mini_auth()` |
| `GET /api/stats/sample-delta`、`GET /api/presence` | 有鉴权但过滤**只读自身 flag、不走祖先链** | 私有继承场景下统计/位置串数据 | 🟡 低-中 | ✅ 决定修：改走 `_vis_effective` |

实测输出：

```
[ANON-LEAK ] GET /api/attachments/open (private file) -> 200
             body: 'PRIVATE-ATTACHMENT-CONTENT-SECRET'
[blocked   ] GET /api/bootstrap /api/boxes /api/folders /api/search /api/presence
             /api/logs/query /api/stats/sample-delta -> 401
```

#### 附件鉴权方案（已定，2026-11-22 修订）

**关键事实（已核查）**：
- 网页端 `freezer-mobile.html` **完全没有附件 UI**（`attachment` 只出现在 CSS 的 `background-attachment`，中文「附件」零命中）。
- 唯一的其他调用方是微信小程序，但**小程序端已作废，不需要为它适配**。

=> 结论：`/api/attachments/open` **没有任何活跃的免鉴权消费方**，可以做成「只认 Bearer」，不需要签名 URL 的复杂度。

设计（从简）：

1. `GET /api/attachments/open` 改为：
   - 必须带有效 Bearer（`_require_mini_auth()`），否则 **404**（不用 401/403，避免端点存在性探测）。
   - `path` 必须严格匹配 `attachments/{boxToken}/{pos}/{file}`，且从路径解析出的 `boxToken` 必须映射到**当前用户可见**的容器（复用 §4.2.1 的 `_visible_scope`）。
   - 满足才返回二进制。
2. APK 直接用 `Authorization: Bearer` 下载（OkHttp `Request.Builder().header(...)`）。
3. **不做兼容分支**、不做签名 URL、不新增 `attachments/sign` 接口。少一层东西就少一处能出错。

> 如果将来真要把附件链接交给系统浏览器/第三方 App 打开，再单独加「一次性签名 URL」；当前没有这个需求。
> 修复后 `tests/probe_anonymous_endpoints.py` 应从 `ANON-LEAK` 变为 `blocked`。

**`GET /api/folders`** → `{ok, folders[]}`。该接口会遍历读取全部容器分片，不能高频轮询。✅ 已隔离：不可见文件夹以占位返回。
**`GET /api/boxes?folderId=all|fid`** → `{ok, boxes[]}`（容器摘要：`sampleCount/emptyCount/capacity/attachmentCount/updatedAt/boxRev/contentHash`）。该接口会遍历读取全部容器分片，不能高频轮询。✅ 已隔离：不可见容器直接不出现。
**`GET /api/boxes/{boxId}`** → 单容器详情（结构如下）。✅ 已隔离：无权时返回 404。

```json
{ "ok": true,
  "box": { "id":"box_123","name":"细胞库A","folderId":"f_1","rows":9,"cols":9,
           "rowLabels":null,"colLabels":null,
           "vials": { "1-1": { "type":"cell","name":"HepG2","p":"P3","date":"2026-03-01",
                               "remark":"", "attachments":[…] } },
           "visibility":"public","ownerUsername":"" },
  "folder": {…}, "summary": {…},
  "boxMeta": { "boxRev": 41, "contentHash": "…", "updatedAt":"…", "file":"boxes/box_123.json" },
  "boxVialUpdatedAt": { "1-1":"2026-03-01T02:11:00Z" },
  "manifest": { "revision": 512, "indexHash":"…" } }
```

**`GET /api/search?q=…`** → `{ok, items[]}`，item 为
`{boxId, boxName, folderId, folderName, pos, name, type, hasAttachments}`，**最多 200 条**。
服务端是「全库线性扫描 + 小写子串匹配」，搜 `name/p/date/sequence/concentration/plasmidName/strainName/remark/抗体字段/文件夹名/容器名/位置`。空关键词直接返回空数组，不报错。

> ✅ **该接口的越权问题已修复**（§4.2.1），可以正常使用。
> **搜索策略：有网走 `/api/search`（全库、最全），无网回退本地 Room 搜索**（覆盖已同步容器）。
> 服务端使用一个经过 `lower()` 的关键词做子串匹配。空格不会自动拆成多个关键词。离线本地搜索应使用同样的整串子串语义，避免结果集差异。
> 客户端只需判断在线或离线选择数据源。

### 4.3 写入

**单格写入 / 清空**

```
POST /api/cells/commit
{
  "boxId": "box_123",
  "pos": "1-1",
  "expectedBoxRev": 41,
  "expectedContentHash": "…",
  "includeFullBox": false,
  "record": { "type":"cell", "name":"HepG2", "p":"P3", "date":"2026-03-01", "remark":"" }
}
```

```
POST /api/cells/clear     // 同一套 body，服务端强制 record = {}
```

成功响应：

```json
{ "ok": true, "boxId":"box_123", "pos":"1-1",
  "manifestRevision": 513, "indexRevision": 513, "indexHash":"…",
  "boxMeta": { "boxRev": 42, "contentHash":"…", "updatedAt":"…", "file":"boxes/box_123.json" },
  "authoritative": { "mode":"summary_ref", "cellRecord":{…},
                     "boxSummary":{…}, "refreshedBoxShardRef":{…} } }
```

- `includeFullBox=true` 且该容器序列化后 ≤ **320KB** 时，`authoritative.mode = "full_box"`，带 `boxData` + `boxVialUpdatedAt`，客户端可直接替换本地缓存（省一次 GET）。
- 超阈值则 `mode = "summary_ref"`，**没有 boxData**，客户端须再 `GET /api/boxes/{id}`。

**409（必须按响应内容分类）**

```json
{ "ok": false, "reason": "revision_mismatch",
  "message": "Remote box revision/contentHash mismatch",
  "remote": { "boxRev": 43, "contentHash": "…", "file": "boxes/box_123.json" } }
```

若响应只有整库版本变化：
`{ "ok":false, "reason":"revision_mismatch", "remote": { "manifestRevision": 520 } }`

这表示全局 manifest 变了，目标容器版本可能没有变化。客户端重新 `GET /api/boxes/{id}`，目标容器的 `boxRev/contentHash` 未变化时自动重试；目标容器版本变化时才展示冲突界面。

**附件写入**

```
POST /api/attachments/commit
{ boxId, pos, expectedBoxRev, expectedContentHash, includeFullBox,
  finalRecord: {…},
  keepPaths:  ["attachments/box_123/1-1/171…_a.png"],
  removePaths:["attachments/box_123/1-1/171…_b.pdf"],
  newFiles:   [ { "name":"a.png", "mimeType":"image/png", "contentBase64":"…" } ] }
```

- `keepPaths` / `removePaths` 必须是 `attachments/` 前缀，否则服务端忽略。
- 新文件路径由服务端生成：`attachments/{box}/{pos}/{ts}_{rand}_{name}`。
- 请求体上限 `MAX_BODY_SIZE = 20MB`。base64 膨胀 4/3 + JSON 开销 → **单次上传实际控制在 12MB 以内**，客户端先压缩图片（长边 ≤ 2048，JPEG q=85）。
- ⚠️ 本期（M1–M4）不实现该接口；M5 接入时按上述约束实现。

**附件读取**

```
GET /api/attachments/open?path=attachments/box_123/1-1/xxx.png
  Header: Authorization: Bearer <token>        ← 修复后必须
→ 200 二进制，Content-Disposition: inline; filename*=UTF-8''…
```

> ⚠️ **当前状态（修复前）**：该接口没有 Bearer 校验，只校验路径前缀，链接泄露即可下载。
> **修复后语义（§4.2.2 已定方案）**：**必须带有效 Bearer**，且附件所属容器对当前用户可见；否则一律 **404**。
>
> **APK 实现**：用 `Authorization: Bearer` 下载（OkHttp `Request.Builder().header(...)`）。
> 不需要签名 URL——网页端没有附件 UI，小程序端已作废，没有免鉴权消费方。
> 不要把这个带 token 的请求 URL 写进日志或分享出去；下载后存 App 私有目录。
> 该接口不属于 M1-M4 的 APK 调用范围。M5 启用附件预览前，必须先按本节约定完成 deploy-package 的鉴权修复。

### 4.4 错误语义总表

| 状态 | 含义 | 客户端动作 |
| --- | --- | --- |
| 0 / 超时 | 网络不可达 | 提示重试；读操作回退缓存 |
| 400 | body 缺字段（`Missing boxId or pos`、`expectedBoxRev must be an integer`） | 记日志，属客户端 bug |
| 401 | 令牌无效/过期 | 清令牌 → 登录页，保留未提交草稿 |
| 403 | 可见性/权限拒绝（`cross_user_private`、`public_to_private_forbidden`…） | 原样展示 `message` |
| 404 | 容器不存在（可能刚被删），**或无权访问**（§4.2.1 修复后语义合并） | 刷新容器列表 |
| 409 | `remote.manifestRevision` 变化，或目标容器的 `boxRev/contentHash` 变化 | 仅 manifest 变化时刷新后自动重试；目标容器版本变化时保留输入并展示冲突 |
| 500 | `upload_index_failed` / `upload_manifest_failed`——并发写踩踏，非用户问题 | **自动重试 1~2 次**（退避 800ms/2s）；仍失败提示「服务器繁忙」 |
| 502 | `restore_incomplete`——写入失败且回滚也失败 | 停止当前写入，展示 `repairTask`，提示「请联系管理员处理」 |
| 503 | `mini program auth unavailable` | 服务端未配用户库 |

> ⚠️ **500/502 与 409 必须区分对待**：409 需要按 `remote` 字段分类；500 可以重试，502 `restore_incomplete` 需要停下并处理 `repairTask`。把这些状态混成「数据冲突」会误导用户。

### 4.5 九个必须记住的坑，其中 5 个会静默丢数据或假失败

1. **孔位是 `行-列`，1 基，例如 `1-1`、`9-12`，不是 `A1`。**
   证据：真实分片里 `vials` 的键就是 `"1-1"`；网页端 `getDisplayLayout().toPos = (r,c) => \`${r}-${c}\``。
   `rowLabels/colLabels` 只用于**显示**，不参与键。
   UI 草图中的 `A1` 只是显示标签，提交和缓存仍使用 `1-1`。
   ⚠️ 现有 `mini-program/utils/db.js` 的 `buildGridCells()` 用的是 `A1` 形式，写进去会产生服务端不认的「幽灵孔位」。安卓端**不要**照抄这段逻辑。
2. **`record` 的空值即删除。** `has_record_content()` 检查 `name/p/date/sequence/endotoxinFree/concentration/antibody*/plasmidName/strainName/remark` 和附件；全空等于清空该孔位。所以「只填 name」是合法最小写入。
3. **字段按类型裁剪，服务端会静默清空不相关字段。**
   - `attachments` 仅 `plasmid` / `antibody` 保留，其它类型一律清空
   - `endotoxinFree` / `concentration` 仅 `plasmid`
   - `antibodyManufacturer` / `antibodyCatalogNumber` / `antibodySpecies` 仅 `antibody`
   客户端切换样本类型时要在 UI 上提示这些字段将被丢弃。
4. **⚠️ 写入是「整条替换」，不是「字段合并」——部分字段提交会静默删掉其余字段。**
   已实测（`probe_partial_record.py`）：先存一条完整抗体记录，再只提交 `{type, name}`，结果：

   ```
   写入前: name=AB1 remark=keepme host=Rabbit clonality=monoclonal
           application=WB manufacturer=CST catalogNumber=1234 date=2026-01-01
   只提交 {type,name} 后:
   写入后: name=AB1-renamed remark='' host=None clonality=None
           application=None manufacturer=None catalogNumber=None date=''
   => 8 个字段被清空
   ```

   **结论：APK 的表单必须基于「读出完整记录 → 在内存里改 → 整条提交」，绝不能只提交用户改动的那几个字段。**
   具体做法：进入编辑页时先深拷贝当前 `VialRecord`（含未知字段），表单绑定到这个副本，提交时序列化整个副本。
   `Json` 配置必须保留未知字段（见 §6：用 `Map<String, JsonElement>` 兜底或 `@Serializable` + 透传），否则老数据里的自定义字段会丢。
5. **抗体/质粒字段有两套名字，服务端两套都收，但回读时可能只有一套。**
   已实测（`probe_vial_field_names.py`）：

   | 场景 | 提交 | 回读 |
   | --- | --- | --- |
   | 抗体，网页端名字 | `host/clonality/application/manufacturer/catalogNumber` | **原样保留**，同时额外生出 `antibodyManufacturer`/`antibodyCatalogNumber`/`antibodySpecies`（空） |
   | 抗体，服务端名字 | `antibodyManufacturer/antibodyCatalogNumber/antibodySpecies` | 原样保留，**不会**回填 `host`/`manufacturer`/`catalogNumber` |
   | 质粒 | `endotoxinFree/concentration` | 原样保留 |

   真实历史数据（抽样 40 个分片）抗体字段是：`type,name,remark,host,clonality,application,manufacturer,catalogNumber,date`。

   **APK 对策：抗体类型同时读 `host ?? antibodySpecies`、`manufacturer ?? antibodyManufacturer`、`catalogNumber ?? antibodyCatalogNumber`；写回时统一用网页端的名字（`host/clonality/application/manufacturer/catalogNumber`），因为网页端和真实数据都用这套。**

6. **`/api/cells/commit` 没有权限位校验**，只校验登录态 + 版本锁。也就是说任何登录用户都能改格子。APK 的「只读模式」只是本地操作开关，不是服务端授权边界。

7. **不要高频轮询 `/api/boxes`**（列表接口会遍历读所有分片）。轮询只针对**当前打开的容器**，间隔 15s，前台才轮询。

8. **`/api/state/save` 是「整库替换」，不是「增量合并」——APK 永远不要调用它。**
   已实测：它把 payload 里**没出现**的文件夹/容器都当作删除处理。也就是说，如果客户端只想改一个容器却发了 `state/save`，没带上别人刚建的数据，那些数据就会消失（受删除权限约束，但没有权限的用户反而会拿到 403 整单失败）。
   **APK 的所有写入都走 `/api/cells/commit`、`/api/cells/clear`**，它们做的是单容器事务 + 乐观锁，天然只影响一个格子。`state/save` 只属于网页端「整页表单一起提交」的场景。

9. **⚠️ 不同容器的并发写会互相踩踏——写操作必须在客户端「全局串行」，不只是按容器串行。**
   已实测（`tests/probe_concurrent_commits.py`、`tests/probe_concurrent_damage.py`）：8 个线程同时写 8 个**不同**容器、**不同**格子，**8 个全部失败**：

   ```
   200 OK: 0/8
     b4: 500 'upload_index_failed'      rollback='complete'
     b5: 502 'restore_incomplete'       rollback='restore_incomplete'   ← 回滚也失败了
     b0: 500 'upload_manifest_failed'   rollback='complete'
   重试（串行）后: 8/8 成功；PRE_ 原有数据 0 丢失
   ```

   根因：`BoxCommitLock` 是**按 boxId** 加锁的，但 `manifest.json` + `boxes_index.json` 是**全库共享**的。两个不同容器的写入会同时改同一个索引文件，后写者基于已过期的索引写入，触发 `_verify_remote_manifest_revision` 失败 → 回滚 → 回滚时再撞一次。

   **数据会不会坏？实测结论：不会。**
   - 原有数据 `PRE_` 标记 8/8 全部保留
   - manifest revision 保持单调，`boxMeta` 数量不变
   - 串行重试 8/8 全部成功
   - 失败时生成 repair task（`status='open'`，可人工/接口重试清理）

   **对 APK 的硬性要求：**
   1. 全应用**唯一的写锁**（单例 `Mutex`），所有 `cells/commit`、`cells/clear`、`attachments/commit` 都走它，**不要按 boxId 分锁**。
   2. 遇到 `500`（`upload_index_failed`/`upload_manifest_failed`）→ **自动重试 1~2 次**（指数退避 800ms/2s），重试前重新 `GET /api/boxes/{id}` 拿最新 `boxRev/contentHash`。
   3. 遇到 `502 restore_incomplete` → 停止当前写入并展示响应中的 `repairTask`，不要盲目重试。
   4. 500 重试仍失败 → 提示用户「服务器繁忙，请稍后重试」，**不要**报「数据冲突」（语义不同，会让用户以为别人改了数据）。
   5. 批量放入本来就是逐格串行 + 全局锁，天然安全；但**不要**为了提速改成并发。

### 4.6 ⚠️ 审计日志由客户端补写（不是服务端自动记）

这一点极易被忽略，但**直接决定 APK 的写入实现**。

已核实：`POST /api/cells/commit`、`/api/cells/clear`、`/api/attachments/commit` 三个写入接口**只改格子数据，完全不写 `cellChangeLogs`**。
日志要靠客户端**另外调** `POST /api/logs` 补上。网页端就是这么做的（`appendCellChangeLogs()` → `serverAppendLogs()`）。

日志行的字段（照抄网页端，否则网页端日志页面渲染会错）：

```json
{
  "at": "2026-11-22T05:30:00.000Z",
  "action": "store",              // store=放入/编辑, take=取出/清空
  "boxId": "box_123",
  "boxName": "细胞库A",
  "folderId": "f_1",
  "folderPath": "液氮区 / 架A",
  "pos": "1-1",
  "before": { …样本或 null… },
  "after":  { …样本或 null… },
  "batchId": "b_1732…",           // 批量操作共享
  "batchSize": 8,
  "batchKind": "store"            // store / take / import / human_excel_import
}
```

- `before` / `after` 用 `normalizeLogVial()` 的语义：**空样本记为 `null`**（不是 `{}`）。
- `actor` 字段不要传：客户端省略该字段时，`/api/logs` 会按当前会话补写 actor。
- 请求体：`{ "cellChangeLogs": [ … ] }`，响应 `{ok, cellChangeCount, backupCount, files}`。
- 上限：服务端 `_append_log_rows_to_source(limit=…)`，body 里可带 `limit`（默认 3000，夹在 1~20000）。

**对 APK 的要求（必须做，否则审计链断裂）：**

1. 每次成功的格子写入后，补一条日志。**顺序：先 commit，成功后再 append 日志**——反过来会在写入失败时留下假日志。
2. 日志 `before` / `after` 用**本地已知的旧值**和**提交的新值**。注意 `before` 可能不准（别人刚改过），所以 `after` 必须以 commit 响应里的 `authoritative.cellRecord`（或随后 GET 的值）为准。
3. 日志 append 失败**不回滚**格子写入（数据已落库，回滚反而更糟）。改为：暂存到本地 `pending_logs` 表，下次联网或下次写入前重试。
4. 批量放入：**一次 append 提交整批**（共享一个 `batchId`、`batchSize` 为实际成功格数），不要每格发一次请求。
5. 仅记录**真正改变了数据**的格子（`before != after`），否则日志会被 no-op 污染。

> 本方案已决定补写日志。否则网页端的「最近变动/7 天样本增量」会看不到手机端的操作，且出现争议时无据可查。

---

## 5. 数据模型（Room）

```kotlin
@Entity(tableName = "folders")
data class FolderEntity(
  @PrimaryKey val id: String,
  val name: String, val nameEn: String,
  val parentId: String?,           // null = 根
  val totalBoxes: Int, val totalSamples: Int,
  val visibility: String, val ownerUsername: String,
  val sortOrder: Int?, val inAccessible: Boolean,   // _placeholder
  val updatedAt: Long
)

@Entity(tableName = "boxes")
data class BoxEntity(
  @PrimaryKey val id: String,
  val folderId: String, val name: String, val nameEn: String,
  val rows: Int, val cols: Int,
  val rowLabelsJson: String?, val colLabelsJson: String?,
  val visibility: String, val ownerUsername: String,
  val sampleCount: Int, val capacity: Int,
  val boxRev: Int, val contentHash: String,
  val hasDetail: Boolean,          // 是否已拉过完整 vials
  val vialsJson: String?,          // 本地合并后的 vials 快照
  val vialUpdatedAtJson: String?,
  val filledAt: Long?              // 最后一次成功同步时间
)

@Entity(tableName = "samples",
        indices = [Index("boxId"), Index("name"), Index("type")])
data class SampleEntity(
  @PrimaryKey val key: String,     // "$boxId::$pos"
  val boxId: String, val pos: String,
  val type: String, val name: String, val p: String,
  val date: String, val sequence: String,
  val concentration: String,       // 本地搜索要用
  val plasmidName: String,         // 本地搜索要用
  val strainName: String,          // 本地搜索要用
  val remark: String, val hasAttachments: Boolean,
  val boxName: String,             // 搜索命中要展示「哪个盒子」
  val folderName: String,
  val searchBlob: String,          // lower(所有可搜字段拼接)，一条 LIKE 搞定
  val updatedAt: Long
)

@Entity(tableName = "pending_drafts")   // 未提交的编辑，防崩溃丢失
data class DraftEntity(
  @PrimaryKey val key: String,     // "$boxId::$pos"
  val boxId: String, val pos: String,
  val recordJson: String, val baseBoxRev: Int,
  val baseContentHash: String, val createdAt: Long
)
```

- `vials` 整体存 JSON 而不是拆表：孔位永远是「整容器一起读、整容器一起换」，拆表反而增加一致性负担；`samples` 表只做搜索索引，`boxes` 里始终以 `vialsJson` 为准。
- `samples` 在每次写入 `vialsJson` 的同一个事务里重建该容器的行（DELETE by boxId + 批量 INSERT），保证索引与快照不漂移。
- 本地搜索：使用整个输入关键词做 `searchBlob LIKE '%keyword%'` 子串匹配，`LIMIT 200` 与服务端一致。
- 切换服务器地址或账号 = 换库。做法：DB 名带 `sha256(host + username).take(8)` 后缀，避免串数据。

---

## 6. 网络层

```kotlin
sealed interface ApiResult<out T> {
  data class Ok<T>(val data: T) : ApiResult<T>
  data class Err(val kind: ErrorKind, val message: String, val status: Int = 0) : ApiResult<Nothing>
}

enum class ErrorKind { OFFLINE, TIMEOUT, UNAUTHORIZED, FORBIDDEN, NOT_FOUND, CONFLICT, SERVER, BAD_REQUEST, UNKNOWN }
```

关键实现点：

- JSON：`Json { ignoreUnknownKeys = true; coerceInputValues = true; explicitNulls = false }`
  —— 服务端字段会演进（`displayType`、`fridgeZones` 等），必须容忍未知字段。
- 统一带 `Content-Type: application/json`、`Authorization: Bearer`、
  `X-Freezer-Client: android/<versionName>`（服务端忽略，但排障有用）。
- 非 2xx 也要解析 body：`reason` / `message` / `remote` 都要保留。
- 超时：读 20s，写 30s（写入要等 WebDAV 上传，慢）。
- 全局限流：**写请求用单个 `Mutex` 串行（全应用唯一，不按容器分锁）**；读请求允许并发 3。
- 失败重试：
  - **GET**（幂等）：`0 / 502 / 503` 自动重试 2 次（退避 500ms / 1.5s）。
  - **写 POST**：**不重试 409**（真冲突，必须让用户决定）；但 `500 / 502` 要重试 1~2 次，重试前先 `GET` 刷新 `boxRev/contentHash`（§4.5 坑 9）。这是并发踩踏，不是用户错误。
- 明文 http 支持：`network_security_config.xml` 设 `base-config cleartextTrafficPermitted="true"`（因为地址由用户输入，无法预知域名）。若最终确定只用 https，改回 false。

---

## 7. 同步与离线策略

### 7.1 会话期数据流

```
登录成功
  └─ GET /api/bootstrap（首屏，落 Room）—— 唯一可信的可见清单来源
       ├─ folders（已按可见性占位）→ FolderEntity
       └─ boxesFull → BoxEntity(hasDetail=true, vialsJson 落库)
             并建立当前会话的容器索引 visibleBoxIds = boxesFull.keys - placeholders

前台 + 当前容器可见
  └─ 15s 轮询 GET /api/boxes/{id}
       ├─ 只轮询当前打开的容器
       ├─ boxRev 未变 → 什么都不做（省电）
       └─ boxRev 变了 → 静默替换本地快照；若用户正在编辑该容器 → 只标记「有新版本」不打断
```

> `/api/boxes/{id}` 的可见性由 deploy-package 服务端处理。容器被删或失去访问权时，客户端按 404 刷新当前页面并回到列表。
> 整库有变动时（别人增删了容器），重新拉 `/api/bootstrap`，不要依赖高频 `/api/boxes` 列表请求。

### 7.2 缓存新鲜度

| 数据 | 有效期 | 过期行为 |
| --- | --- | --- |
| 文件夹树 | 会话内 + 手动下拉刷新（重拉 bootstrap） | 走缓存 |
| 容器列表 | 5 分钟（本地，不发列表请求） | 后台重拉 bootstrap |
| 容器详情 | 会话内，切走再回来若 > 30s 则刷新 | 走缓存 + 顶部条 |
| 搜索 | 本地索引，实时 | 有网时后台补同步 |

### 7.3 离线表现

- 冷启动无网：进「离线模式」，只展示 Room 里已有的数据，顶部常驻橙色条
  `离线 · 数据同步于 3 小时前`，所有写入口置灰并给 tooltip「联网后可编辑」。
- 有网恢复：自动拉一次当前容器；树和列表延后到用户下次进入时刷新。
- **不实现**离线写队列（理由见 §1.1）。

### 7.4 令牌与地址存储

- 地址明文存 DataStore（便于展示/修改）。
- 令牌用 Keystore 派生密钥做 AES-GCM 加密后存 DataStore，文件名 `auth_<hostHash>.bin`。
- 退出登录：清令牌 + 清当前账号 Room 数据（保留其他账号的库，便于切回）。

---

## 8. 写入路径

### 8.1 单格写入状态机

```
Idle
 └─(用户点保存)→ Validating
      ├─ 记录为空且原本为空 → 直接返回（no-op）
      ├─ 记录为空且原本有值 → confirm 清空 → commit(clear)
      └─ 有内容 → commit
           ├─ 200 full_box      → 落 Room → appendLog(after=响应里的 authoritative) → 关页面
           ├─ 200 summary_ref   → GET /api/boxes/{id} 刷新 → appendLog → 关页面
            ├─ 409 manifest_revision → GET 最新 box；boxRev/contentHash 未变则自动重试
            ├─ 409 box_revision     → 展示 ConflictDialog
            │                       ├─「刷新并保留输入」→ 拉最新 box，更新 expected*，留在编辑页
            │                       └─「放弃我的修改」→ 刷新后关闭
           ├─ 401               → 清令牌回登录，草稿存 DraftEntity
           └─ 其他              → 错误提示 + 保留草稿，可重试
```

> **注意顺序**：先 `commit` 成功，再调用 `POST /api/logs`（见 §4.6）。日志调用失败**不影响**「已保存」的结论，只把日志行写入本地 `pending_logs` 待重试。

### 8.2 批量放入（核心增强）

交互：长按进入多选 → 点选多个**空**孔位 → 「放入」→ 选择「新建样本」或「复制已有样本」→ 预览列表 → 提交。

执行（严格串行，单容器）：

```kotlin
suspend fun batchPut(boxId: String, positions: List<String>, record: VialRecord): BatchResult {
  var rev = cachedBox.boxRev
  var hash = cachedBox.contentHash
  val ok = mutableListOf<String>()
  val failed = mutableListOf<Pair<String, ApiError>>()

  for (pos in positions) {
    when (val r = api.commitCell(CommitCellBody(
        boxId = boxId, pos = pos, expectedBoxRev = rev, expectedContentHash = hash,
        includeFullBox = false, record = record))) {
      is ApiResult.Ok -> { rev = r.data.boxMeta.boxRev; hash = r.data.boxMeta.contentHash; ok += pos }
      is ApiResult.Err -> {
        if (r.kind == ErrorKind.CONFLICT || r.kind == ErrorKind.UNAUTHORIZED) {
          // 立即中断：后续孔位不能再用旧 rev 去撞锁
          failed += pos to r; break
        }
        failed += pos to r          // 单点失败（如 403）继续下一个
      }
    }
  }
  refreshBox(boxId)                 // 统一刷新一次，拿到权威 vials
  return BatchResult(ok, failed)
}
```

要点：

- `includeFullBox = false`：批量时不要每次都回传整个容器，响应小很多。
- 中途 `remote.boxRev/contentHash` 409 → **立即中断**，报告「已写入 5/8，剩余因数据被他人修改而中止」，一次刷新后让用户重新确认剩余孔位。
- 中途只有 `remote.manifestRevision` 409 → 刷新当前容器；目标容器版本未变时继续当前格，不计为用户冲突。
- 中途 500（并发踩踏）→ **不中断**，按 §4.5 坑 9 重试该格 1~2 次（退避 + 刷新 `boxRev`）；仍失败则记录该格为失败、继续下一格。
- 中途 502 `restore_incomplete` → 停止批量写入并展示 `repairTask`，不要继续写后续格子。
- 批量只允许选**空**孔位（空 = `vials[pos]` 无 `name` 且无附件），避免误覆盖；覆盖已有样本必须走单格编辑。
- 提交前做一次 `GET /api/boxes/{id}` 校验 `boxRev` 是否变化，变化则提示「容器刚被他人修改，请重选」。
- 上限 24 格/批。

**日志补写（整批一次，不可漏）**：所有格写完后，把成功的格子汇总成**一条** `/api/logs`：

```kotlin
val batchId = "b_" + System.currentTimeMillis()
api.appendLogs(LogAppendBody(cellChangeLogs = ok.map { pos ->
    CellChangeLog(
        at = nowIso(), action = "store",
        boxId = boxId, boxName = box.name, folderId = box.folderId,
        folderPath = folderPath, pos = pos,
        before = null,                                  // 批量只允许空格
        after = refreshedBox.vials[pos],                // 以刷新后的权威值为准
        batchId = batchId, batchSize = ok.size, batchKind = "store"
    )
}))
```

- `after` 一定取**刷新后的**权威值，不要用请求体里的 `record`（服务端会裁剪字段，如非 plasmid 清空 `concentration`）。
- `appendLogs` 失败 → 整批存入 `pending_logs`，下次写入前或联网时重试；**不要**因为日志失败而回滚已写入的样本。

### 8.3 草稿与安全

- 编辑中的表单实时写 `DraftEntity`（防进程被杀）。提交成功或用户明确放弃才删除。
- 待补日志写 `pending_logs` 表（字段同 §4.6 的日志行 + `retryCount` + `lastError`）。
  重试策略：每次成功写入前、App 回前台时各尝试一次；连续失败 10 次后只保留不重试，并在设置页显示「N 条操作记录待上报」。
- 应用退到后台超过 5 分钟：默认不要求重新验证，实验室场景频繁切屏；令牌失效时按 401 流程回登录页。

---

## 9. 权限与可见性

客户端按 deploy-package 的返回结构渲染占位状态，服务端负责可见性判定：

| 场景 | 判定 | UI 行为 |
| --- | --- | --- |
| 文件夹 `_placeholder` | `inAccessible == true` | 锁图标，「无权访问」，点击弹说明 |
| 容器 `_placeholder` 或 `rows==0 && cols==0` | 同上 | 同上，不进网格 |
| 容器 `visibility=="private"` 且 `ownerUsername != me` | 仅作为正常容器字段展示 | 同上 |
| 写按钮 | `user.permissions.userCanCreateBox` 等**不用于**格子写入（§4.5 坑 4） | 格子写入默认放开 |
| 「只读模式」开关 | 本地设置，默认关 | 打开后隐藏所有写入入口，防止手滑 |

> 建议在「设置」里放一个 **只读模式** 开关，默认关。日常查库存时打开，需要放入时再关。这是服务端权限给不了的能力。

---

## 10. 界面与导航

### 10.1 导航图

```
ServerSetup ──▶ Login ──▶ Home（搜索 + 最近横滑 + 树入口）
                            ├─▶ FolderDrill（逐层下钻，可无限层）
                            │      └─▶ BoxDetail（地图+列表）
                            ├─▶ Search ──(点结果)──▶ BoxDetail(定位并高亮)
                            └─▶ Settings
                                      
BoxDetail ──┬─▶ SampleDetailSheet（底部抽屉）
            ├─▶ SampleEdit
            └─▶ BatchPut（多选态，地图放大到可点）
```

底部 3 个 Tab：**浏览 / 搜索 / 设置**。

> 核心页叫 `BoxDetail`（地图 + 列表同屏），不再是纯「网格页」。
> 详情用**底部抽屉**而非跳页：看完一个样本可立刻看下一个，不丢失滚动位置与筛选状态。
> 文件夹是**逐层下钻**（每层一个页面），不是可展开的缩进树。

### 10.2 关键页面草图

**首页 = 搜索 + 最近横滑 + 下钻树**

```
┌──────────────────────────────┐
│  Freezer              ⚙  👤 │ ← 顶栏（玻璃主题下 hazeGlass）
│  ┌────────────────────────┐  │
│  │ 🔍 搜样本名、编号、备注  │  │ ← 点击进入搜索页
│  └────────────────────────┘  │
│                              │
│  最近打开             全部 › │
│  ┌────────┐┌────────┐┌─────  │
│  │细胞库A  ││血清盒B ││质粒…   │ ← 横滑卡片
│  │43/81   ││12/100  ││       │   名称 + 占用 + 迷你进度条
│  │▰▰▰▰▱▱▱ ││▰▱▱▱▱▱▱ ││       │
│  └────────┘└────────┘└─────  │
│                              │
│  全部位置                     │
│  📁 默认位置               › │ ← 逐层下钻入口
│  📁 液氮区          12 盒  › │
│  📁 4℃ 冰箱          3 盒  › │
│  🔒 私人文件夹            › │ ← 无权限：锁形，点击弹说明
│                              │
├──────────────────────────────┤
│   浏览      搜索      设置    │ ← 底部 3 Tab（玻璃）
└──────────────────────────────┘
```

- **最近打开**：只存本地（DataStore），**不同步服务端**。最多 8 个，横滑。首次启动为空时整块隐藏。
- **树是逐层下钻**，不是可展开的缩进树：点文件夹 → 进入下一层页面（子文件夹列表 + 该层盒子列表）。
- 私有占位节点显示 🔒，**点击不发任何网络请求**，只弹「无权访问，请切换账号或联系管理员」。
- 无需登录时自动拉起登录页；登录后回首页。

**文件夹下钻页**

```
┌──────────────────────────────┐
│ ‹ 液氮区                 ⟳   │ ← 面包屑可点击回跳
├──────────────────────────────┤
│  子文件夹                     │
│  📁 架 A              8 盒  › │
│  📁 架 B              4 盒  › │
│                              │
│  本层盒子                     │
│  ┌────────────────────────┐  │
│  │ 细胞库A     43/81      │  │ ← 行高 ≥64dp
│  │ ▰▰▰▰▰▱▱▱▱▱             │  │   迷你进度条
│  └────────────────────────┘  │
│  ┌────────────────────────┐  │
│  │ 血清盒B     12/100     │  │
│  │ ▰▱▱▱▱▱▱▱▱▱             │  │
│  └────────────────────────┘  │
└──────────────────────────────┘
```

- 面包屑：`‹ 液氮区` 可点回上层；层级深时中间用 `…` 折叠。
- **迷你进度条**：宽度约 80dp，`round(capacity * 0.8)` 像素填充，已用比例。
  颜色按占用率分档：<70% 灰、70~90% 琥珀、≥90% 红（超出即「快满了」）。
- 盒子行显示 `名称 / 已用/容量 / 进度条`，不显示更新时间（按已定决策）。

**登录**
```
┌──────────────────────────────┐
│  🧊  Freezer                  │
│                              │
│  服务器地址                   │
│  ┌────────────────────────┐  │
│  │ http://192.168.1.50:8362│  │  [测试连接]
│  └────────────────────────┘  │
│  ⚠ http 明文连接，仅建议内网 │ ← 检测到 http 时显示黄字
│  用户名  ┌─────────────────┐ │
│  密码    ┌─────────────────┐ │
│                              │
│  ┌────────────────────────┐  │
│  │        登  录           │  │
│  └────────────────────────┘  │
│  版本 1.0.0 · 服务端 deploy-package │
└──────────────────────────────┘
```
- 「测试连接」打 `/api/health`，成功显示 `✓ 服务正常`，失败显示具体原因（超时/DNS/拒绝）。
- 记住地址与用户名；密码不存。
- 输入框为下划线式（§3.5），聚焦时底线变 2px `#2383e2`。

**容器详情页 =「地图 + 列表」同屏**（核心页，已定方案）

手机屏幕放不下 81 个可点的大格子。所以把**看**和**点**拆开：

```
┌──────────────────────────────┐
│ ‹ 细胞库A    9×9  已用43/81 ⟳│ ← 顶栏（玻璃主题下用 hazeGlass）
├──────────────────────────────┤
│   1  2  3  4  5  6  7  8  9  │
│ A ▪ ▪ ▫ ▫ ▫ ▪ ▫ ▫ ▫          │
│ B ▪ ▪ ▫ ▫ ▫ ▫ ▫ ▪ ▫          │ ← 地图：约 30dp/格
│ C ▫ ▫ ▫ ▪ ▫ ▫ ▫ ▫ ▫          │   只显示占用色，不显示文字
│ D ▪ ▫ ▫ ▫ ▫ ▫ ▪ ▫ ▫          │   默认不可点
│ E …                          │
│ F …                          │   点击 → 高亮该行
├──────────────────────────────┤
│ A1  HCT116   细胞 · P3    ›  │ ← 列表：行高 64dp
│ A2  SW480    细胞 · P5    ›  │   可点、可长按
│ A3  —        空位  [放入]    │
│ …                            │
└──────────────────────────────┘
│  [ 批量放入 ]    [ 搜索本盒 ] │ ← 底部操作栏
```

三个区域各司其职：

| 区域 | 作用 | 触控 |
| --- | --- | --- |
| 上：**地图** | 一眼看整体占用分布、定位某个区 | 默认**只读**，点行/列只做高亮筛选 |
| 下：**列表** | 实际选择与操作，行高 64dp 可戴手套点 | 点 = 详情抽屉，长按 = 进入多选 |
| 底：操作栏 | 批量放入、搜索本盒 | ≥ 56dp 高 |

**地图规则**：
- 格子边长 = `可用宽 / cols`，夹在 `24dp..40dp`，不写样本名，只用类型色淡底 + 空格浅灰。
- 不满足 48dp 触控下限**不是问题**，因为它不承担点击职责。
- 点击地图某行/某列 → 下方列表筛选到该行/列（再点一次取消）。
- 双击地图 → 进入 **3×3 钻取**：只渲染该 3×3 区块，格子放大到 ≥72dp，可逐格点击。用于「我就要点 A7」。

**列表规则**：
- 默认显示全部**已占用**样本，按位置（行优先）排序。
- 地图筛选后只显示对应行/列。
- 空位行默认隐藏，但顶部「显示空位」开关可打开（用于「往这里放」）。
- 行内预览 `位置 · 名称 · 类型 · 代次`，右侧 `›`。

**多选交互（拖框 + 点选共存，且多选时地图可点）**

1. **入口**：列表里长按任意行，或点底部「批量放入」。
2. 进入多选后，**地图临时提升为可操作**：
   - 格子边长放大到 `≥48dp`（必要时整页转成地图优先布局，列表收起为计数条）。
   - 支持**拖框**：长按起点格 → 手指滑动 → 矩形内所有**空**格预览选中（已占用格显示禁止态，不加入）。
   - 支持**点选**：单击增减单格。
   - 两者共存：拖框结束进入已选态后，仍可继续点单格微调。
3. **列表同步**：列表每一行显示勾选框，与地图选区双向同步。列表适合「选几个已知名字的」，地图适合「选一片空格」。
4. 选区上限 **24 格**；超出时只取前 24 格并提示「本批最多 24 格」。
5. 底部变成「已选 8 格 · 取消」+「放入」。
6. 状态机：`Idle → MapPicking(anchor) → Dragging(rect) → Selected(set) → Committing`。
   `Dragging` 期间只操作 `IntArray` 标记位，不触发文字布局。

> **为什么多选时才放大地图**：平时地图只是「看」，30dp 够用且一屏能看全；多选时需要精确点，才值得牺牲全局视图换取 48dp+ 的触控区。

**样本详情（底部抽屉，两列表格式）**

点列表行 → 底部抽屉升起，不离开当前页，可以连着看下一个。抽屉高度初始约 55%，可上拉至全屏（拖动手柄）。

```
┌──────────────────────────────┐
│           ═══                │ ← 拖动手柄
│  ● 细胞   HepG2         ✕    │ ← 类型色圆点 + 名称 + 文字类型
│  位置 A1 (1-1) · 细胞库A      │
│  ──────────────────────────  │
│  样本类型        细胞         │ ← 两列：标签左、值右
│  名称            HepG2       │
│  代次            P3          │
│  冻存日期        2026-03-01   │
│  备注            传代正常…    │
│  ──────────────────────────  │
│  附件            3 个        │ ← M5 支持预览
│  ──────────────────────────  │
│   [ 编辑 ]       [ 清空 ]    │
└──────────────────────────────┘
```

两列表格式规范：

- 行高 `48dp`，标签用**次要文字色**、值用**主文字色**，标签列宽固定约 `92dp`。
- **只显示有值的字段**。空字段整行不渲染，避免大量「—」占满屏幕。
- 值的换行：短值单行右对齐；长值（备注、序列）单独占一整行、左对齐、可展开。
- 按样本类型只显示该类型适用的字段（见下文类型映射表），不是六种字段全列一遍。

- 抽屉从底部升起，背景不动（不跳页），关掉即回到原列表位置。
- 空位：抽屉显示「A3 · 空位」+「放入样本」主按钮。
- 左右滑动抽屉 = 跳到上/下一个样本（可选，M3 做）。
- **附件**：本期只显示数量；M5 加缩略图与预览。

**样本编辑表单（完整字段，分层展示）**

按「常用放大 + 不常用收进扩展窗格」组织。字段随类型变化，与服务端裁剪规则严格对应：

```
┌──────────────────────────────┐
│ ← 编辑  A1 (1-1)     保存     │
├──────────────────────────────┤
│ 类型   [细胞][病毒][引物]     │   ← 横向 Chip，一眼可选
│        [质粒][菌液][抗体]     │
│                              │
│ ┌ 名称 ────────────────────┐ │   ← 主字段，大号输入框
│ │ HepG2                    │ │
│ └──────────────────────────┘ │
│                              │
│ ┌ 代次 ──┐ ┌ 日期 ────────┐ │   ← 两个并排，常用
│ │ P3     │ │ 2026-03-01 📅 │ │
│ └────────┘ └───────────────┘ │
│                              │
│ ┌ 备注 ────────────────────┐ │
│ │ 传代正常，冻存于液氮…      │ │
│ │                          │ │
│ └──────────────────────────┘ │
│                              │
│ ▸ 更多字段（3）               │   ← 折叠区，按类型不同
│                              │
│      [ 保存 ]   [ 清空 ]      │
└──────────────────────────────┘
```

各类型的字段映射（**这是唯一权威表，照此实现**）：

| 类型 | 主字段（常显） | 扩展字段（折叠区） | 不适用（提交前清空） |
| --- | --- | --- | --- |
| `cell` 细胞 | 名称、代次 `p`、日期 `date`、备注 | — | sequence, endotoxinFree, concentration, plasmidName, strainName, antibody* |
| `virus` 病毒 | 名称、代次 `p`、日期 `date`、备注 | — | 同上 |
| `primer` 引物 | 名称、序列 `sequence`、日期 `date`、备注 | — | p, endotoxinFree, concentration, plasmidName, strainName, antibody* |
| `plasmid` 质粒 | 名称、备注 | 内毒素 `endotoxinFree`（是/否）、浓度 `concentration` | p, date, sequence, plasmidName, strainName, antibody* |
| `bacteria` 菌液 | 名称、质粒名 `plasmidName`、菌株 `strainName`、日期 `date`、备注 | — | p, sequence, endotoxinFree, concentration, antibody* |
| `antibody` 抗体 | 名称、厂商 `manufacturer`、货号 `catalogNumber`、日期 `date`、备注 | 宿主 `host`、克隆性 `clonality`（单抗/多抗）、应用 `application` | p, sequence, endotoxinFree, concentration, plasmidName, strainName |

**抗体/质粒字段名必须注意（§4.5 坑 5）**：
- 读：`host ?: antibodySpecies`、`manufacturer ?: antibodyManufacturer`、`catalogNumber ?: antibodyCatalogNumber`
- 写：统一用 `host` / `clonality` / `application` / `manufacturer` / `catalogNumber`

**提交前必做的三步（否则丢数据，§4.5 坑 4）**：

```kotlin
fun buildRecordForSubmit(
    original: VialRecord,      // 进入编辑页时从 vials 深拷贝的完整对象
    form: SampleForm,          // UI 状态
    type: String
): Map<String, JsonElement> {
    // 1) 以原始 record 的原始 JSON 为基底，保住未知/自定义字段
    val out = original.rawExtras.toMutableMap()
    // 2) 用表单值覆盖已知字段
    out["type"] = JsonPrimitive(type)
    out["name"] = JsonPrimitive(form.name)
    out["remark"] = JsonPrimitive(form.remark)
    // …按类型写入对应字段…
    // 3) 清空该类型不适用的字段（否则服务端裁剪，且会让网页端显示脏数据）
    FieldPolicy.notApplicable(type).forEach { out.remove(it) }
    return out
}
```

> 新建格子时 `original` 为空，`rawExtras` 为空 map，逻辑一致。

**批量放入（完整形态）**

流程分三段，每段一屏，用 `HorizontalPager` 或导航栈推进。**不要把所有东西塞一屏**——
手机上"选位置 → 定样本 → 确认"混在一屏，用户不知道自己进行到哪了。

```
① 选位置（BoxDetail 多选态）
┌──────────────────────────────┐
│ ✕ 已选 8 格       全选空位    │
├──────────────────────────────┤
│   1  2  3  4  5  6  7  8  9  │
│ A ■ ■ ■ ▫ ▫ ▪ ▫ ▫ ▫          │ ← 地图放大到 ≥48dp
│ B ■ ■ ■ ▫ ▫ ▫ ▫ ▪ ▫          │   支持拖框
│ C ■ ■ ▫ ▫ ▫ ▫ ▫ ▫ ▫          │   已占用 = 禁止态
│ …                            │
├──────────────────────────────┤
│ 已选：A1 A2 A3 B1 B2 B3 C1 C2│
│         [ 下一步：填样本 ]    │
└──────────────────────────────┘

② 定样本
┌──────────────────────────────┐
│ ‹ 填入 8 格                   │
├──────────────────────────────┤
│ ○ 新建样本                   │ ← 默认
│ ● 从上一次放入复制  HepG2 P3 │ ← 有历史时出现，点一下带出全部字段
│ ● 从容器里选一个已有样本  ›   │
│ ──────────────────────────── │
│ 类型   [细胞][病毒][引物]     │
│        [质粒][菌液][抗体]     │
│ 名称   HepG2                 │
│ 代次   P3                    │
│ 日期   2026-03-01            │
│ 备注   …                     │
│ ▸ 更多字段（按类型）          │
├──────────────────────────────┤
│       [ 确认放入 8 格 ]       │
└──────────────────────────────┘

③ 提交中 / 结果
┌──────────────────────────────┐
│        写入中 3/8             │
│   ▰▰▰▱▱▱▱▱▱▱                 │
│  A1 A2 A3 ✓   B1 写入中…     │
└──────────────────────────────┘
失败后：
┌──────────────────────────────┐
│    已写入 5 格，3 格失败       │
│  ✓ A1 A2 A3 B1 B2            │
│  ✕ C1  — 数据已被他人修改      │
│  ✕ C2  — 同上                 │
│  ✓ A4 ← 重试后成功            │
│        [ 重试失败的 2 格 ]    │
└──────────────────────────────┘
```

设计取舍：

- **「从上一次放入复制」** 是我加的——实验室里常见"同一批细胞分装到几个盒子"，
  一次填完再批量放第二次时不必重敲字段。用本地记住的最后一笔记录（DataStore）。
- **失败不整体回滚**：已成功的格子保留（服务端已落库），只让用户重试失败的那几格。
  整体回滚反而要发反向写入，风险更大。
- **进度条 + 逐格状态**：8 格串行写入可能要几秒，必须给反馈，否则用户以为卡死。
- **不允许覆盖已有样本**：多选只接受空格，已占用格在地图上显示禁止态且不可选。

### 10.4 搜索页

```
┌──────────────────────────────┐
│ ┌──────────────────────────┐ │
│ │ 🔍 HepG2            ✕    │ │ ← 自动聚焦，键盘弹起
│ └──────────────────────────┘ │
├──────────────────────────────┤
│  找到 12 条                   │
│  ┌────────────────────────┐  │
│  │ ● HepG2               │  │ ← 类型色点 + 名称
│  │   细胞 · P3            │  │
│  │   细胞库A · A1          │  │ ← 容器名 + 位置
│  └────────────────────────┘  │
│  ┌────────────────────────┐  │
│  │ ● HepG2-2             │  │
│  │   细胞 · P5            │  │
│  │   液氮区/架A · C7       │  │ ← 显示完整路径
│  └────────────────────────┘  │
└──────────────────────────────┘
```

交互规则：

- **边输边搜，250ms 防抖**。少于 2 个字符不搜（避免全库返回一堆）。
- 在线走 `/api/search`（全库），离线回退 Room 本地索引（§4.2 已定）。
- 结果按「名称完全匹配 > 名称前缀匹配 > 其他字段匹配」排序，同档按容器名。
  服务端只做子串匹配不给排序，客户端在结果集内（≤200 条）二次排序，代价可忽略。
- **点结果 → 进 `BoxDetail` 并定位**：列表自动滚动到该行并高亮 2 秒（脉动一次），
  同时地图上对应格子加一个临时描边。**不直接弹详情抽屉**——用户通常想看上下文（旁边还有什么）。
- 空结果：显示「没有找到「xxx」」+ 一行提示「试试只输入名称的一部分」。

### 10.5 设置页

```
┌──────────────────────────────┐
│  设置                         │
├──────────────────────────────┤
│  账号                         │
│  当前账号        zhangsan  ›  │
│  ──────────────────────────  │
│  显示                         │
│  减弱透明效果        跟随系统 │ ← 三态：跟随系统/开/关
│  只读模式              关闭   │ ← 防手滑
│  ──────────────────────────  │
│  服务器                       │
│  服务器地址   192.168.1.50:8362│
│  连接测试              ›      │
│  ──────────────────────────  │
│  其他                         │
│  同步状态        12 秒前 ✓    │
│  待上报日志           1 条     │ ← 有 pending_logs 时才显示
│  版本                1.0.0    │
│  ──────────────────────────  │
│  [ 退出登录 ]                 │
└──────────────────────────────┘
```

- **只读模式**：打开后隐藏所有写入入口（编辑/清空/批量放入全部置灰或隐藏），
  顶部常驻一条浅色提示条「只读模式」。这是服务端给不了的能力，防误触很值。
- **待上报日志**：只在 `pending_logs` 非空时出现，点击可看列表并手动重试。
- **退出登录**：二次确认，提示「未上报的操作记录将被丢弃」。

### 10.6 空态 / 错误态 / 加载态

统一原则：**每个空态都要告诉用户「为什么空」和「能做什么」**，不要只显示「暂无数据」。

| 场景 | 显示 | 动作 |
| --- | --- | --- |
| 首页无最近记录 | 整块隐藏 | — |
| 文件夹为空 | 「这个位置还没有容器」+ 说明「容器请在网页端创建」 | — |
| 容器内全空 | 「81 个位置都是空的」 | [ 批量放入 ] |
| 搜索无结果 | 「没有找到「xxx」」+ 建议缩短关键词 | — |
| 无网络（有缓存） | 顶部橙色条「离线 · 数据同步于 3 小时前」 | [ 重试 ] |
| 无网络（无缓存） | 整页「无法连接服务器」+ 地址 + [ 重试 ] [ 改地址 ] | 两个按钮 |
| 无权访问 | 「无权访问此内容」+ 「请切换账号或联系管理员」 | [ 返回 ] |
| 401 令牌过期 | 自动跳登录页，保留原页面位置 | 登录后回原处 |
| 服务器 5xx | 顶部红条「服务器错误，请稍后重试」 | [ 重试 ] |

**加载态**：

- **列表/详情用骨架屏**（灰块占位），不用转圈——骨架屏能预示布局，感知更快。
- **短操作（<500ms）不显示任何加载态**，避免闪烁。
- 超过 500ms 才出骨架屏；超过 3s 追加一行「网络较慢…」。
- 写入操作用**确定性进度**（第几格/共几格），不用骨架屏。

### 10.7 列表/网格性能约定

- 容器列表用 `LazyColumn` + `key = boxId`，**行高固定 64dp**（触控下限）。
- **地图**在 `Dispatchers.Default` 上把 `vials` 预处理成 `IntArray(occupancy)` + `IntArray(typeColor)`，Compose 只读这两个数组，用 `Canvas` 自绘。
  不要用 81~600 个 Compose 节点摆格子。
- **列表**用 `LazyColumn` + `key = pos`，只渲染可见行。
- 轮询到的新数据先 diff `boxRev`，未变直接 return，**不触发 recomposition**。
- **玻璃只出现在固定元素上**（顶栏、底部栏、抽屉），**不要放进 LazyColumn 的 item 里**——
  滚动时会每帧重采样源，且触发 Haze 的 source 重放，是最坏的用法（见 §3.4.1）。
- 多选拖框期间：只更新 `IntArray` 标记位 + `Canvas` 重绘，**不重组列表**；松手后才刷一次列表勾选态。

---

## 11. 关键代码骨架

### 11.1 孔位编解码（最容易错的地方）

```kotlin
object PositionCodec {
    fun toKey(row: Int, col: Int): String = "$row-$col"          // 1 基
    fun parse(pos: String): Pair<Int, Int>? =
        Regex("""^(\d+)-(\d+)$""").matchEntire(pos)?.let {
            it.groupValues[1].toInt() to it.groupValues[2].toInt()
        }
    fun rowLabel(labels: List<String>?, row: Int): String =
        labels?.getOrNull(row - 1)?.takeIf { it.isNotBlank() } ?: excelColumn(row)
    fun colLabel(labels: List<String>?, col: Int): String =
        labels?.getOrNull(col - 1)?.takeIf { it.isNotBlank() } ?: col.toString()
    private fun excelColumn(n: Int): String {
        var v = n; var s = ""
        while (v > 0) { val r = (v - 1) % 26; s = ('A' + r) + s; v = (v - 1) / 26 }
        return s
    }
}
```

### 11.2 API 封装（节选）

```kotlin
class FreezerApi(private val client: OkHttpClient, private val json: Json) {
    private val base = AtomicReference<HttpUrl?>()

    suspend fun login(host: String, user: String, pass: String): ApiResult<LoginResponse> =
        post("$host/api/auth/login", LoginRequest(user, pass), auth = false)

    suspend fun bootstrap(): ApiResult<BootstrapResponse> = get("/api/bootstrap")

    suspend fun box(boxId: String): ApiResult<BoxResponse> =
        get("/api/boxes/${boxId.urlEncode()}")

    // 服务端已在 §4.2.1 修复可见性过滤，可正常使用；
    // 离线时回退本地 Room 搜索（见 SearchRepository）。
    suspend fun search(q: String): ApiResult<SearchResponse> =
        get("/api/search?q=${q.urlEncode()}")

    suspend fun commitCell(body: CommitCellBody): ApiResult<CommitCellResponse> =
        post("/api/cells/commit", body)

    suspend fun clearCell(body: CommitCellBody): ApiResult<CommitCellResponse> =
        post("/api/cells/clear", body)

    // 审计日志必须客户端补写，见 §4.6
    suspend fun appendLogs(body: LogAppendBody): ApiResult<LogAppendResponse> =
        post("/api/logs", body)
}
```

统一把 HTTP 映射成 `ApiResult`：

```kotlin
private fun mapError(code: Int, body: String?): ApiResult.Err {
    val reason = runCatching { json.parseToJsonElement(body ?: "") }
        .getOrNull()?.jsonObject?.get("reason")?.jsonPrimitive?.contentOrNull
    val msg = runCatching { json.parseToJsonElement(body ?: "") }
        .getOrNull()?.jsonObject?.get("message")?.jsonPrimitive?.contentOrNull
    val kind = when (code) {
        0 -> ErrorKind.OFFLINE; 401 -> ErrorKind.UNAUTHORIZED; 403 -> ErrorKind.FORBIDDEN
        404 -> ErrorKind.NOT_FOUND; 409 -> ErrorKind.CONFLICT; 400 -> ErrorKind.BAD_REQUEST
        in 500..599 -> ErrorKind.SERVER; else -> ErrorKind.UNKNOWN
    }
    return ApiResult.Err(kind, msg ?: reason ?: "HTTP $code", code)
}
```

### 11.3 DTO（关键部分）

```kotlin
// VialRecord 的完整定义见下方“固定字段 + 原始 JSON 兜底”小节。

@Serializable data class AttachmentRef(
    val path: String, val name: String = "", val size: Long = 0,
    val mimeType: String = "application/octet-stream", val uploadedAt: String = ""
)

@Serializable data class CommitCellBody(
    val boxId: String, val pos: String,
    val expectedBoxRev: Int, val expectedContentHash: String,
    val includeFullBox: Boolean = false,
    val record: VialRecord? = null
)

@Serializable data class CommitCellResponse(
    val ok: Boolean, val boxId: String = "", val pos: String = "",
    val manifestRevision: Int = 0, val indexRevision: Int = 0,
    val boxMeta: BoxMeta, val authoritative: Authoritative? = null
)

@Serializable data class BoxMeta(
    val boxRev: Int = 0, val contentHash: String = "",
    val updatedAt: String = "", val file: String = ""
)

// 需要 import kotlinx.serialization.json.JsonObject
@Serializable data class BoxPayload(
    val id: String = "", val name: String = "", val folderId: String = "",
    val rows: Int = 0, val cols: Int = 0,
    val rowLabels: List<String>? = null, val colLabels: List<String>? = null,
    val vials: Map<String, JsonObject> = emptyMap(),
    val visibility: String = "public", val ownerUsername: String = ""
)

@Serializable data class Authoritative(
    val mode: String, val boxData: BoxPayload? = null,
    val boxVialUpdatedAt: Map<String, String>? = null,
    val cellRecord: VialRecord? = null,
    val boxSummary: BoxMeta? = null,
    val refreshedBoxShardRef: BoxMeta? = null
)

// ---- 审计日志（§4.6）----
@Serializable data class CellChangeLog(
    val at: String,
    val action: String,                    // "store" | "take"
    val boxId: String, val boxName: String = "",
    val folderId: String = "", val folderPath: String = "",
    val pos: String,
    val before: VialRecord? = null,        // 空样本必须传 null，不是 {}
    val after: VialRecord? = null,
    val batchId: String? = null,
    val batchSize: Int? = null,
    val batchKind: String? = null          // "store" | "take"
)

@Serializable data class LogAppendBody(
    val cellChangeLogs: List<CellChangeLog>,
    val limit: Int? = null
)

@Serializable data class LogAppendResponse(
    val ok: Boolean = false,
    val cellChangeCount: Int = 0,
    val backupCount: Int = 0,
    val message: String = ""
)
```

> `authoritative.boxData` 是完整容器对象，孔位键位于 `boxData.vials` 中，格式是 `"1-1"`，不是 `A1`。
> `before` / `after` 为 `null` 时，kotlinx.serialization 默认会**省略该字段**；服务端逻辑用 `.get()` 取值，缺字段等价于 `None`，可以接受。若要严格对齐网页端（显式 `null`），需在 `Json {}` 里设 `explicitNulls = true`——**本方案按省略处理**，已验证不影响服务端。

#### ⚠️ VialRecord 必须能保留未知字段（否则编辑会丢数据）

`VialRecord` 用固定字段的 `@Serializable` 有致命缺陷：**没声明的字段在反序列化时会消失，再整条提交时就把它们删了**（§4.5 坑 4 的变种）。历史数据里确实存在非标准字段。

正确写法：固定字段 + 原始 JSON 兜底。

```kotlin
@Serializable
data class VialRecord(
    val type: String = "cell",
    val name: String = "", val p: String = "", val date: String = "",
    val sequence: String = "", val endotoxinFree: String = "",
    val concentration: String = "", val plasmidName: String = "",
    val strainName: String = "", val remark: String = "",
    // 抗体：网页端命名（主）
    val host: String = "", val clonality: String = "", val application: String = "",
    val manufacturer: String = "", val catalogNumber: String = "",
    // 抗体：服务端命名（兼容老数据回读）
    val antibodyManufacturer: String = "", val antibodyCatalogNumber: String = "",
    val antibodySpecies: String = "",
    val attachments: List<AttachmentRef> = emptyList()
)
```

配套两个转换函数（放在 `data/mapper/VialMapper.kt`）：

```kotlin
/** 解析时同时抓固定字段和原始 JSON；rawExtras 保留未知键。 */
fun parseVial(el: JsonObject): VialRecordView {
    val known = json.decodeFromJsonElement<VialRecord>(el)
    val knownKeys = KnownVialKeys.ALL                     // 上面所有字段名
    val extras = el.filterKeys { it !in knownKeys }       // 未知字段原样留着
    return VialRecordView(known, extras)
}

/** 提交时把 extras 合并回去，未知字段不丢。 */
fun VialRecordView.toJsonForSubmit(): JsonObject = buildJsonObject {
    extras.forEach { (k, v) -> put(k, v) }
    // 再写入固定字段（覆盖同名）
    put("type", type); put("name", name); …
}
```

`BoxRepository` 的 `vialsJson` 直接存**服务端原始 JSON 字符串**（不要先转成 `VialRecord` 再转回去），显示时才解析。这样未知字段在「读到 → 编辑 → 写回」全链路上都不会丢。

---

## 12. 里程碑

| 阶段 | 内容 | 产出 | 预估 |
| --- | --- | --- | --- |
| **M0** | 环境 + 骨架 | Gradle 工程能出空壳 APK；主题、导航、`AppContainer` 就位 | 0.5 天 |
| **M1** | 只读闭环 | 登录 → 树 → 容器 → 网格 → 详情 → 搜索（在线用服务端、离线回退本地）；Room 缓存；离线横幅 | 3–4 天 |
| **M2** | 写入闭环 | 单格新建/编辑/清空；409 冲突流程；草稿保护；**日志补写 + pending_logs 重试** | 3 天 |
| **M3** | 批量 + 打磨数据 | 多选批量放入（含整批日志）；只读模式开关；错误文案统一 | 2 天 |
| **M4** | 发布 | 图标/启动图、崩溃上报（可选）、release 签名、真机长测、安装说明 | 1–2 天 |
| **M5**（可选） | 附件 | 图片压缩、预览、拍照上传、keep/remove 对账 | 2–3 天 |

### 12.1 验收标准（M1 结束时必须全绿）

1. 冷启动到文件夹树 ≤ 1.5s（内网）。
2. 81 孔容器从点击到网格渲染 ≤ 300ms（命中缓存时 ≤ 100ms）。
3. 断网状态下，最近看过的 3 个容器仍可浏览，且明确标注离线。
4. 私有容器显示为占位，点击有解释，不能进入网格。
5. 中文/Emoji 样本名显示正常，不截断错位。
6. 返回键行为符合 Android 习惯（网格 → 列表 → 树 → 退出，不直接退 App）。

### 12.2 验收标准（M2/M3）

7. 单格保存成功后，切回网页端能看到同一改动（真跨端验证）。
8. 制造冲突（网页端先改同一格）→ App 保存 → 弹冲突 → 刷新后能看到网页端的新值。
9. 批量放入 8 格，中途手动在网页端改第 4 格 → App 正确中断并报告「已写入 3/8」。
10. 杀进程后重进，未提交的编辑仍在（草稿恢复）。
11. **日志对齐**：App 改一格后，网页端「变动日志」页能看到这条记录，`actor` 显示为当前账号、`action` 为 `store`/`take`、位置与样本名正确；批量放入 8 格在网页端显示为**同一批次**（同 `batchId`）。
12. **日志重试**：断网时写入（该场景应被拦），或人为让 `/api/logs` 返回 502 → 格子仍显示已保存，设置页出现「1 条待上报」；恢复网络后自动补上，且网页端最终能看到该记录。
13. **不丢字段**（关键回归）：打开一条**填满所有字段**的抗体记录（含 `host/clonality/application/manufacturer/catalogNumber/date/remark`），只改「名称」→ 保存 → 重新打开，**其余字段必须全部还在**；网页端同步查看也一致。
14. **未知字段保持**：手工在服务端分片里给某格加一个自定义字段（如 `customFieldXYZ`）→ App 打开该格 → 改名称 → 保存 → 该字段仍在。
15. **类型切换提示**：在抗体记录上切到「细胞」，UI 应提示「宿主/克隆性/厂商/货号将被清除」，确认后保存，网页端不残留抗体字段。

（附件相关的验收移至 M5。）

---

## 13. 风险与开放问题

| 风险 | 影响 | 应对 |
| --- | --- | --- |
| **`/api/folders` `/api/boxes` `/api/boxes/{id}` `/api/search` 泄露他人私有数据**（§4.2.1） | 越权读取；这是**既存**后端缺陷 | ✅ deploy-package 两份服务端源码已修复并通过回归测试 |
| **`/api/attachments/open` 无鉴权**（§4.2.2，已实测） | 匿名即可下载私人附件原文 | 已定方案：**只认 Bearer + 校验容器可见性**，待排期 |
| **`/api/repair-tasks` 无鉴权**（§4.2.2） | 匿名可见容器 ID / 残留路径 | ✅ 已定：补 `_require_mini_auth()`，待排期 |
| **`/api/stats/sample-delta`、`/api/presence` 不走祖先链**（§4.2.2） | 私有继承场景下统计/位置可能串 | ✅ 已定：改走 `_vis_effective`，待排期 |
| **写入不产生审计日志**（§4.6） | 手机端操作在网页端「变动日志」里空白，7 天样本增量也会偏 | 客户端 commit 后补 `/api/logs`；失败进 `pending_logs` 重试 |
| **部分字段提交会静默删掉其余字段**（§4.5 坑 4，已实测） | 编辑时丢数据，且无提示 | 表单基于完整 record 副本；提交前合并 extras；`vialsJson` 存原始 JSON |
| **抗体字段双命名**（§4.5 坑 5，已实测） | 读不到厂商/货号，或写回后网页端不显示 | 读用 `?:` 兜底两套名字，写统一用网页端命名 |
| **不同容器并发写触发 500/502 假失败**（§4.5 坑 9，已实测） | 8 个并发写全失败；数据不坏但用户会以为写入失败 | ✅ 已定：**只改 APK**（单写锁；500 重试，502 展示 repair task），后端不动 |
| `bootstrap` 可能很大（全库 vials） | 首屏慢、流量大 | 缓存到 Room，前台刷新时重新拉取 bootstrap；当前 deploy-package 没有“仅同步结构”参数 |
| 明网 http | 密码与令牌可被嗅探 | UI 提示；正式部署建议 https |
| 容器序列化 > 320KB | 保存后拿不到全量数据 | 已按 `summary_ref` 分支处理（再 GET 一次） |
| 手机误触清空 | 数据丢失 | 清空前二次确认；批量只允许选空格；提供「只读模式」 |
| 后端字段演进 | 反序列化崩溃 | `ignoreUnknownKeys = true` + `explicitNulls = false` |
| 无 Android SDK 的构建机 | 目前本机无法直接出包 | M0 第一步先装 Android Studio |

**已拍板的决定（2026-11-22）**：

- [x] 越权缺陷（§4.2.1）→ 已修复并验证
- [x] APK 补写审计日志 → 要补
- [x] 并发写假失败（§4.5 坑 9）→ **只改 APK，后端不动**
- [x] `attachments/open` 鉴权 → **只认 Bearer + 校验容器可见性**（网页端无附件 UI，小程序端作废，无免鉴权消费方，故不做签名 URL）
- [x] `repair-tasks` 无鉴权 → 补 `_require_mini_auth()`
- [x] `stats/sample-delta`、`presence` 不走祖先链 → 改走 `_vis_effective`
- [x] 无主私有容器（`owner=""`）→ **保持现状：所有人可见**（不改）
- [x] `/api/boxes` 列表长度随用户变化 → **接受该语义变更**
- [x] 允许 http 明文 → **允许，登录页黄字提示**
- [x] 批量放入上限 → **24 格/批**
- [x] keystore → **用户自己保管**，我只提供生成脚本与说明

**前端设计决定（2026-11-22）**：

- [x] 视觉风格 → **Notion 风格 + 玻璃拟态**（玻璃库选用 Haze 2.1.0）
- [x] 玻璃范围 → **先做两套主题**（Notion 实色 / Notion+玻璃），真机实测后再定铺开范围
- [x] 玻璃降级 → **跟随系统无障碍设置 + APP 内「减弱透明效果」开关**
- [x] 使用场景 → **站在冰箱前单手快速操作**（决定 48dp 触控下限、64dp 行高）
- [x] 深色模式 → **跟随系统自动切换**，不做 APP 内手动切换
- [x] 样本类型编码 → **颜色 + 文字双编码**（不只靠颜色）
- [x] 容器详情页形态 → **「地图 + 列表」同屏**（地图只读看占用，列表 64dp 可点）
- [x] 样本详情 → **底部抽屉**，不跳页
- [x] 多选 → **拖框 + 点选共存，且仅在多选态把地图提升为可点**（放大到 ≥48dp）
- [x] 网格形式 → **地图（约 30dp，只读）+ 列表（64dp，可点）**；双击地图进 3×3 钻取
- [x] 手套模式 → **暂不做**，真机试用后再决定
- [x] 文件夹层级（`displayType`/`fridgeSpec`）→ **只当普通树，不画冰箱图形、不加图标区分**
- [x] 首页形态 → **搜索框 + 最近横滑卡片 + 树入口**
- [x] 最近打开 → **只存本地**，不同步服务端，最多 8 个
- [x] 树的展开 → **逐层下钻**（每层一页 + 面包屑），不是缩进树
- [x] 盒子列表行 → **名称 + 已用/容量 + 迷你进度条**，不显示更新时间
- [x] 样本详情 → **两列表格式**（字段名左、值右），空字段不渲染
- [x] 批量放入 → **三段式**（选位置 → 定样本 → 提交结果），失败不整体回滚、只重试失败格
- [x] 搜索 → **边输边搜 250ms 防抖**，≥2 字符才搜；点结果进容器并定位高亮，不直接弹详情
- [x] 设置页 → 账号 / 显示（减弱透明、只读模式）/ 服务器 / 其他（同步、待上报日志、版本）/ 退出
- [x] 空态与错误态 → **每个空态必须说明原因 + 给出动作**；骨架屏而非转圈；短操作不显示加载态

**仍需你决定**：

- [ ] 是否需要「只读模式」开关（建议要，防手滑）
- [x] 最近浏览只存本地，暂不同步服务端
- [ ] 玻璃与实色两套主题，实测后**玻璃是否保留为默认**

---

## 13.1 前端待验证的技术风险（M0 必须先解决）

| 风险 | 验证方式 | 不通过时的退路 |
| --- | --- | --- |
| **Haze 2.1.0 依赖 CMP 1.12.2 + Kotlin 2.4.21**，纯 Android 项目可能版本冲突 | M0 第一步：加依赖跑 `assembleDebug` | 退回 Haze 1.7.3，或只用 `haze-blur` 单模块 |
| 玻璃在目标真机上的帧率未知（官方数据来自 Pixel 8a） | M3 在实机上用 Macrobenchmark 量 frame overrun | 只保留顶栏/底部栏玻璃，或整体退回实色 |
| 系统无障碍透明设置在不同厂商设备上的差异 | 使用 `AccessibilityManager` 读取高对比度，透明度使用 APP 内开关；在 API 26、31、35 真机验证 | 浮层统一使用实色 |

---

## 14. 与现有代码的关系

| 现有资产 | 处理 |
| --- | --- |
| `mobile-android/`（WebView 壳） | **保留不动**，作为降级方案参考；新工程另建 `android-app/` |
| `mini-program/`（微信小程序） | **已作废，不参考、不适配**。仅当作历史遗产：其 `buildGridCells()` 用 `A1` 孔位是**错的**（见 §4.5 坑 1），不要照抄 |
| `deploy-package/freezer-mobile.html` | 仅作行为参考（`getDisplayLayout`、`normalizeVialRecord`、`compactVialByType`、冲突处理），不嵌入 |
| `deploy-package/freezer_app.py`、`deploy-package/docker/freezer_app.py` | **已于 2026-11-22 修改**（§4.2.1 可见性修复）；APK 按 deploy-package 契约适配 |
| `docs/` 使用说明 | 安卓端单独出一份《Android 快速上手》，M4 时写 |

### 14.1 本次新增/改动的测试脚本（可随时重跑）

| 脚本 | 作用 |
| --- | --- |
| `tests/probe_visibility_read_endpoints.py --strict` | 越权复现：4 个接口是否泄露私有数据。**修复后 exit 0** |
| `tests/probe_visibility_scenarios.py` | 18 项场景矩阵：防越权 **且** 防过度过滤（公开数据/本人数据/admin 必须可见） |
| `tests/test_private_read_isolation.py` | `deploy-package` 私有读隔离回归测试（5 项） |
| `tests/probe_anonymous_endpoints.py` | 匿名访问探测：确认 `attachments/open` 泄露、`repair-tasks` 无鉴权 |
| `tests/probe_vial_field_names.py` | 字段名往返：抗体/质粒两套命名的实际行为 |
| `tests/probe_partial_record.py` | 部分字段提交是否会丢数据（**会**，这是 §4.5 坑 4 的证据） |
| `tests/probe_concurrent_commits.py` | 并发写不同容器：10 个并发里 9 个失败（§4.5 坑 9 的证据） |
| `tests/probe_concurrent_damage.py` | 并发写的后果评估：数据**不**损坏、可重试、修复任务可追踪 |

运行方式（在仓库根目录）：

```powershell
$env:PYTHONIOENCODING='utf-8'
python tests\probe_visibility_read_endpoints.py --strict
python tests\probe_visibility_scenarios.py
python tests\test_private_read_isolation.py
```

---

## 15. 交付物清单

- [ ] `android-app/` 完整可编译工程
- [ ] `android-app/README.md`：环境准备、构建命令、签名配置说明
- [ ] `app-debug.apk` / `app-release.apk`
- [ ] `ANDROID_CONTRACT_TEST.md`：以 `deploy-package/docker-compose.yml` 启动服务端后逐条验证 §4 的接口（含真实响应样例）
- [ ] `docs/android-user-guide.md`：图文上手说明（登录、找样本、放入、离线）
