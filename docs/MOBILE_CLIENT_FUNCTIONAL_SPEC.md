# 移动端功能说明（Android 原生 × HTML/Capacitor 共用）

本文件描述实验室冻存管理系统移动端的**共用功能与共用规则**。Android 原生客户端
（[`android-app/`](../android-app/README.md)）与 HTML 转写版（[`deploy-package/mobile/`](../deploy-package/mobile/README.md)，
同时用于浏览器、PWA 与 Capacitor APK）是同一套业务语义的两个实现：**数据模型、定位规则、
写入契约、错误分支必须一致**，只有渲染与交互外壳可以不同。

- 差异清单与核对依据见 [`ANDROID_WEB_FUNCTIONAL_GAP_AUDIT.md`](ANDROID_WEB_FUNCTIONAL_GAP_AUDIT.md)。
- 本次按该清单完成的 HTML 端修改见本文 §15。
- 接口细节以服务端 `freezer_app.py` 为准，本文件不复述字段级 JSON。

---

## 1. 交付形态

| 形态 | 入口 | 说明 |
| --- | --- | --- |
| Android 原生 | `android-app`（Kotlin / Compose） | `com.freezer.mobile`，minSdk 26，令牌走 Android Keystore |
| 浏览器 / PWA | `deploy-package/mobile/index.html` | 同源访问 `/mobile/`；Service Worker 仅缓存静态壳 |
| Capacitor APK | `deploy-package/mobile/capacitor/` | `com.freezer.mobile.web`，minSdk 24；WebView 只载本地资源，请求经 `CapacitorHttp` 直连用户填写的服务器 |

三种形态共用同一套 REST 契约，服务端零改动、无 CORS 依赖。

## 2. 登录与会话

- 登录参数：服务器地址（自动补 `http://`）、用户名、密码；可选「保持登录」。
- 鉴权：`Authorization: Bearer <token>`；`GET /api/health` 与 `POST /api/auth/login` 免鉴权。
- 会话过期（`401`）：静默退出到登录页，**保留本机草稿与待上报日志**（§11）。
- 主动退出：调用 `/api/auth/logout`，并清空该账号的本机缓存。
- 修改密码成功后强制重新登录。

## 3. 主界面与导航

| 元素 | 原生 Android | HTML |
| --- | --- | --- |
| 冰箱切换 | 顶部选择器 + 左右滑动 + 底部刻度盘 | 顶部选择弹层 + 冰箱标签胶囊 |
| 底部导航 | 玻璃胶囊，可拖动 | 四格按钮（文件树 / 冰箱 / 搜索 / 用户） |
| 返回 | 导航栈 | 应用内历史：从搜索或文件夹进入容器，返回回到来源页；无历史时回首页 |
| 抽屉 | 左侧滑出，可拖动关闭 | 左侧覆盖式抽屉（≤1023px）/ 常驻侧栏（≥1024px） |

两端共有四个主导航域：文件树、冰箱视图、搜索、账号。设置、管理员页面挂在账号下。

## 4. 文件树

- 范围切换：全部 / 公开 / 私密；搜索（文件夹名，含英文名）；展开/收起。
- 私密文件夹仅本人（或管理员）可见，非授权节点以占位形式出现。
- 节点操作：新建文件夹、新建容器、重命名、移动、可见性切换。
- **新建前必须做同级同名检查（忽略大小写）**，空名直接拒绝。服务端会接受重名，
  但树里出现两行同名节点无法使用。
- 移动规则：默认位置不可移动；不可移入自身子树；非管理员不可移入他人私密文件夹；
  移入私密目标时整棵子树（含容器）级联继承 `visibility=private` 与 `ownerUsername`。
- 排序：`sortOrder` 升序，缺省按名称，再按 ID；拖拽只在同级内重排。

## 5. 冰箱结构与容器定位

### 5.1 通用原则

1. **存储位置优先**：容器上保存的物理位置（`rackPosition` / `h80Position` / `ln2Position` /
   `lowtempPosition`）优先于任何推算。
2. **推算不得跨架**：一个"属于某架且该架已满"的容器**不得**被塞进别的架子；
   无法安放的容器进入「未定位容器」列表，在视图底部单独展示。
3. **归属校验**：位置里的 `fridgeId` 必须等于当前冰箱；不属于本冰箱的位置视为无效。
4. 显示位置由模型统一派生，渲染层不重复计算；缩放、布局切换不改变存储位置。
5. 稳定 ID：文件夹、容器、孔位编号都不依赖 DOM 索引或数组下标。

### 5.2 M80（立式 −80℃）：冰箱 → 层 → 架 → 抽屉 → 容器

- **层**：`displayType=tier` 的文件夹（子层含义），按 `tierIndex` 再 `sortOrder` 排序。
- **架**：`displayType=rack`，归到最近的层祖先；无层祖先的架折叠进第一个空层（否则最后一层）。
- **抽屉**：`rackDrawerColCounts`（列数可不同）优先，否则 `rackDrawerCols × rackDrawerRows`；
  列优先展开。每抽屉容器上限 `rackDrawerBoxCount`（默认 4）。
- **归属判定**（每个架独立计算）：
  - 存放在本架（`rackPosition.rackId` = 本架）的容器；
  - 或容器所在文件夹位于本架子树内。
  - 存放在本冰箱**另一个架**的容器不属于本架。
- **落格规则**：
  - 存的抽屉号在范围内 → 该抽屉；
  - "直接装盒"架（每抽屉 1 个容器）里存了越界抽屉号 → 落到**最后一个抽屉**；
  - "直接装盒"架里没有存储位置 → 优先落到映射抽屉，其次第一个空抽屉；
  - 非"直接装盒"架 → 只认存储位置或抽屉文件夹映射，**否则不进入本架**（→ 未定位）。
- **抽屉文件夹**：`rackPosition` 指向本架某抽屉的文件夹，其容器落入该抽屉，抽屉名用文件夹名。

### 5.3 H80（卧式 −80℃）：冰箱 → 架 → 格位 → 容器

- 架数量 `h80Drawers`（缺省 6）。**架名来自显式配置**：文件夹的 `h80DrawerPosition` 指向本冰箱
  与抽屉号才算映射；结构型文件夹（fridge/zone/tier/drawer/shelf/rack 及其子目录）不参与映射。
- 每架格位数 `h80DrawerSlots[i]`，缺省 `h80SlotCount`（缺省 10）。
- 落格规则：
  - `h80Position` 属于本冰箱、抽屉号在范围内、格位为空，且（若有映射抽屉）映射抽屉等于该抽屉 → 该格位；
  - 否则重试到「映射抽屉」或「存储抽屉」，取第一个空格位；
  - **再否则 → 未定位**，绝不因"某架还有空格"而放到无关架。

### 5.4 LN2（液氮罐）：冰箱 → 架 → 格位 → 容器

- 架 = 罐下 `displayType=rack` 的文件夹（没有时退回全部直接子文件夹）。
- 每架格位 `ln2SlotCount`，缺省继承罐的设置，再缺省 6。
- 候选容器 = 罐子树内全部容器 **+ 旧数据修复**：即使容器所在文件夹已移出罐子树，
  只要 `ln2Position` 指向本罐某个现存架的格位，仍纳入视图（同一位置渲染，不再双列表消失）。
- 落格规则：存储位置优先 → 归属于本架的容器只在本架找空位（满则未定位）→
  无归属的容器可用罐内任一架。

### 5.5 低温冰箱（4℃/−20℃/−40℃）：冰箱 → 温区 → 层 → 抽屉 → 容器

- 温区顺序以 `fridgeZones` 数组顺序为准（不是文件夹 `sortOrder`）。
- 层按 `tierIndex` 排序；`split` / `splitLayers` 决定该层是否有左右两个抽屉。
- 容器按 `lowtempPosition.order` 排序，`drawerIndex` 决定抽屉，越界则按序号轮流分配。

## 6. 容器与孔位

- 容器：行数 1–26，列数 1–99；行标签默认 A/B/C…，列标签默认 1/2/3…。
- 孔位编号键为 `"行-列"`（从 1 开始），显示位置由行/列标签派生。
- 容器页操作：点击孔位查看样本、编辑、清空；孔位列表（全部孔位）作为第二入口；
  缩放（滑杆 / ±按钮 / 双指捏合 / 双击）与拖动平移。
- 多选放入：最多 24 个空位，选中孔位在网格上必须有明确视觉反馈。
- 只读模式开启时隐藏写入入口并阻止提交。

## 7. 样本记录

- 类型：`cell` 细胞、`virus` 病毒、`primer` 引物、`plasmid` 质粒、`bacteria` 菌液、`antibody` 抗体。
- 字段：名称、类型、代次、冻存日期、序列、质粒名、菌株、无内毒素、浓度、备注、宿主、
  克隆性、应用、厂商、货号、附件。
- 类型切换会丢弃该类型不支持的字段，切换前必须确认（列出将丢失的字段）。
- 抗体旧字段别名（`antibodySpecies/Manufacturer/CatalogNumber`）读时折叠为 `host/manufacturer/catalogNumber`。
- 全部字段为空即视为"空孔位"：保存会清空孔位并写一条 `take` 日志。
- 附件只显示数量，移动端不预览、不上传。

## 8. 批量放入（多格入库）

- 单批最多 24 格，逐格串行提交，**不回滚**：已成功的格子保留。
- 每格复用单格提交的锁（`expectedBoxRev` + `expectedContentHash`）。
- 服务端繁忙（`500`）：对**同一格**退避重试（约 800 ms，再 2 s，最多 2 次），不跳过。
- 版本冲突（`409`）：停止本批；已写入的格子保留。**停止后未被处理的格子必须一并进入重试列表**，
  不能只把"已失败的格子"拿来重试。
- `502 + restore_incomplete`：立即停止，展示修复任务提示，不重试。
- 结束后写一条带 `batchId` / `batchSize` 的汇总审计日志。

## 9. 写入契约与错误分支

单格写入 `POST /api/cells/commit|clear`，请求体含完整记录 + `expectedBoxRev` + `expectedContentHash`。

| 分支 | 处理 |
| --- | --- |
| 成功 | 用 `authoritative` 回填本地（`full_box` 用 `boxData.vials[pos]`；`summary_ref` 重新取盒），写审计日志 |
| `409` + `remote.boxRev` | 进入冲突界面，**保留用户输入**，刷新后可重新提交 |
| `409` + 只有 `remote.manifestRevision` | 刷新后**复核目标盒** 的 `boxRev` / `contentHash`：未变才自动重发一次；变了按真实冲突处理 |
| `500` | 退避重试（800 ms / 2 s，最多 2 次），每次重试前刷新容器 |
| `502 + restore_incomplete` | 立即停止，展示 `repairTask`，禁止重复提交 |
| `401` | 静默退出；本机草稿与待上报日志保留 |
| 审计日志失败 | 入本地队列（最多 500 条、单条最多重试 10 次），不回滚样本 |

创建 / 重命名 / 移动 / 可见性走 `POST /api/state/save`：先取最新 `bootstrap`，在完整
`folders`（map）+ `boxes`（map）上改一个节点，再带 `expectedManifestRevision` /
`expectedIndexHash` 全量回传。冲突时提示刷新重试，绝不静默覆盖。

## 10. 同步

- 前台轮询 15 s（`POLL_INTERVAL`），页面隐藏、有弹层、离线时跳过。
- 待上报日志每 60 s 尝试补报一次。
- 网络恢复事件触发一次静默同步。
- 容器页轮询只在本盒 `boxRev` / `contentHash` / 孔位数量变化时重绘。

## 11. 本地缓存与会话生命周期

| 数据 | HTML 端位置 | 原生端位置 |
| --- | --- | --- |
| 令牌 | `sessionStorage`（默认）/ `localStorage`（保持登录） | Keystore 加密 |
| 设置（主题、语言、只读、安全区、地址） | `localStorage` | 本地偏好 |
| bootstrap 快照 | IndexedDB `freezer-mobile/kv` | Room |
| 表单草稿 | IndexedDB，按服务器+账号分键 | Room，按服务器+账号分键 |
| 待上报日志 | IndexedDB（≤500 条） | Room |
| 上次入库记录 | IndexedDB（`复制上一次` 的来源） | 界面状态 |

**清理规则（两端一致）**：

- 主动退出：清空该账号的快照、草稿、待上报日志、上次记录；服务器数据不受影响。
- `401` 会话过期：只清会话，**保留**草稿、待上报日志与快照，重新登录后可继续。

## 12. 权限

- 后端按 `role` + `permissions` 字典鉴权；`admin` 跳过全部权限检查。
- 前端 `can()` 只用于隐藏/禁用入口，**不得**作为唯一授权手段。
- 权限键（全局）：新建/重命名/移动/删除文件夹、新建/重命名/移动/删除容器、
  修改文件夹/容器可见性、设为私密、导入、导出。移动端只用前两类中的可见子集。

## 13. 响应式与触控

| 断点 | 布局 |
| --- | --- |
| `<600` | 单栏；底部胶囊导航；抽屉覆盖 |
| `600–899` | 单栏加宽 |
| `900–1023` | 单栏，登录页由上下结构切左右 |
| `≥1024` | 左侧 304px 常驻文件树，顶部右侧胶囊导航 |
| `≥1280` | 容器页增加右侧 320px 常驻孔位面板 |
| 高度 ≤560 且横屏 | 紧凑底栏 + 压缩网格高度，缩放条不出视口 |

- 触摸目标 ≥44×44 CSS px；密集孔位可更小，但必须提供缩放与孔位列表作为替代选择。
- 输入框字号 16px（避免 iOS 聚焦缩放）；安全区用 `env(safe-area-inset-*)` + 用户补偿。
- 尊重 `prefers-reduced-motion`；不允许整页 `transform: scale()` 适配。

### 13.1 玻璃材质（毛玻璃）

`backdrop-filter: blur()` 是唯一在 Android 与 iOS 都生效的玻璃能力（Safari 需要 `-webkit-` 前缀）。
真折射（`backdrop-filter: url(#svg)`）只有 Chromium 认；WebKit 上「同一元素同时有 `backdrop-filter`
与 `filter: url()`」时后者也会失效（[WebKit Bug 297770](https://bugs.webkit.org/show_bug.cgi?id=297770)），
所以移动端统一用毛玻璃，不做液态玻璃。

| 变量 | 浅色 | 深色 | 说明 |
| --- | --- | --- | --- |
| `--glass-blur` / `--glass-sat` | `18px` / `1.6` | 同 | 模糊半径与饱和度 |
| `--glass-filter` | `blur(18px) saturate(1.6)` | 同 | 滤镜列表单独成变量，一处可关 |
| `--glass` | `rgba(255,255,255,.80)` | `rgba(28,28,30,.78)` | 面板 tint |
| `--glass-hairline` | `rgba(255,255,255,.62)` | `rgba(255,255,255,.14)` | 上缘内高光 |

**只给"背后真有内容"的面板上材质**：

| 位置 | 理由 |
| --- | --- |
| `.sheet` 弹层 / 对话框（`.sheet-foot` 改透明） | 压在页面与网格之上，模糊有实际信息量 |
| `.search-box` 吸顶搜索条（底缘 12px 渐变柔化） | 结果列表从它下面滚过去 |
| `.sidebar`，仅 ≤1023px 抽屉形态 | 滑出时压着页面内容 |
| 桌面常驻侧栏 / 普通卡片 | 背后是纯色画布，模糊看不见还白烧 GPU —— 保持不透明 |

**关闭路径**（三条都只改 `--glass-filter: none`，并退回不透明底）：

- 应用内设置「减弱透明」→ `html[data-reduce-transparency="on"]`
- 系统无障碍开关 → `@media (prefers-reduced-transparency: reduce)`
- 老内核 → `@supports not ((-webkit-backdrop-filter: blur(1px)) or (backdrop-filter: blur(1px)))`

## 14. 已知限制与边界

- 移动端**不做**：附件预览/上传、删除文件夹/容器、Excel 导入导出、独立日志页、
  扫码定位、液氮罐 3D 场景、离线写队列。
- 浏览器 `localStorage` 不是安全存储；勾选「保持登录」会把令牌持久化到本机。
- Service Worker 只缓存静态壳，不缓存 `/api`；离线只能浏览最近一次快照，写入必须在线。
- 翻译（数据语言）依赖服务端模型，不可用时静默回退原文。
- 未做跨标签页写锁；同一浏览器多标签写同一容器由服务端 `409` 兜底。

## 15. 本次对齐清单（HTML 端）

依据 [`ANDROID_WEB_FUNCTIONAL_GAP_AUDIT.md`](ANDROID_WEB_FUNCTIONAL_GAP_AUDIT.md) 逐条修复：

| # | 审计条目 | HTML 端改动 | 文件 |
| --- | --- | --- | --- |
| 1 | 离线打开已缓存容器被错误页覆盖 | 有可用缓存时保留网格，改为顶部横幅 + 「重试」，不再整页替换 | [`js/screens/box.js`](../deploy-package/mobile/js/screens/box.js) |
| 2 | H80 未定位容器被放进第一个空格位 | 架只由显式 `h80DrawerPosition` 映射；落格失败即「未定位」，去掉"找有空位的架"兜底 | [`js/model.js`](../deploy-package/mobile/js/model.js) |
| 3 | LN2 旧位置的容器两处同时消失 | 候选集增加"位置指向本罐现存架"的旧容器 | 同上 |
| 4 | M80 架/抽屉归属规则不同 | 重写落格：存储位置优先、"直接装盒"越界归最后一抽屉、非直接架不外溢、支持抽屉文件夹名 | 同上 |
| 5 | 仅清单版本 `409` 直接重发旧记录 | 刷新后复核目标盒 `boxRev`/`contentHash`，变了按冲突处理 | [`js/write.js`](../deploy-package/mobile/js/write.js) |
| 6 | 批量：`500` 记失败跳过、停批后重试列表漏孔位 | `500` 对同一格退避重试；停批后未处理孔位一并进入重试列表；`502` 补修复任务弹窗 | [`js/write.js`](../deploy-package/mobile/js/write.js)、[`js/screens/box.js`](../deploy-package/mobile/js/screens/box.js) |
| 7 | 会话过期删掉草稿与待上报日志 | `silent`(401) 不清缓存，仅主动退出清；提示语说明已保留 | [`js/app.js`](../deploy-package/mobile/js/app.js)、[`js/store.js`](../deploy-package/mobile/js/store.js) |
| 8 | 离线搜索缺字段、在线不排序 | 本地索引补类型/日期/浓度/文件夹名/孔位键/抗体别名；在线结果按同一规则排序 | [`js/model.js`](../deploy-package/mobile/js/model.js)、[`js/screens/search.js`](../deploy-package/mobile/js/screens/search.js) |
| 9 | 新建同级同名未校验 | 文件夹/容器新建前做忽略大小写的同级同名与空名检查 | [`js/write.js`](../deploy-package/mobile/js/write.js) |
| 10 | 多选计数与网格高亮脱节 | 选中集合传入网格，渲染 `cell.batch` 与 `aria-pressed` | [`js/views/grid.js`](../deploy-package/mobile/js/views/grid.js) |
| 11 | 从搜索进盒子后返回固定回首页 | 路由记录应用内上一页，返回回来源页；盒子→盒子不成环 | [`js/router.js`](../deploy-package/mobile/js/router.js)、[`js/app.js`](../deploy-package/mobile/js/app.js) |
| 12 | 连续缩放累积 `touchmove` 监听 | 重挂载前销毁上一个网格实例 | [`js/screens/box.js`](../deploy-package/mobile/js/screens/box.js) |
| 13 | 844×390 底栏压网格、缩放条出视口 | 矮横屏专用规则：紧凑底栏、压缩网格高度与内边距 | [`css/app.css`](../deploy-package/mobile/css/app.css) |
| 14 | 1024×768 三栏挤压、标题省略 | 1024–1279px 隐藏常驻孔位面板（改用顶部孔位列表），网格宽 340→680px | 同上 |
| 15 | 390 宽下详情字段宽窄交替折行 | 每条字段改为独立的「标签 + 值」两列行 | 同上 |
| 16 | 账号页按钮宽度不一、深色边框 | `button.row` 重置为整行无边框 | 同上 |
| 17 | 搜索结果名称与路径挤在一行 | 名称/路径改为块级两行 | 同上 |
| 18 | 玻璃只出现在底栏与顶栏，弹层/吸顶条是实底 | 毛玻璃材质下沉到 `.sheet`、`.search-box`、抽屉侧栏，统一走 `--glass-filter`，三条降级路径都只改这一个变量 | 同上（详见 §13.1） |

**本次未改动、已知与原生不同的部分**（都是交互形态或本地策略差异，不影响数据与定位）：

| 项目 | 原生 | HTML | 说明 |
| --- | --- | --- | --- |
| 冰箱切换 | 左右滑动 + 底部刻度盘 | 顶部选择器 + 标签胶囊 | 入口等价 |
| 登录页 | 照片铺满、卡浮在照片上 | 上图下表单（>900px 左右分栏） | 视觉差异 |
| 孔位面板 | 右侧滑入 | 底部弹层（≥1280px 右侧常驻） | 内容一致 |
| 默认缩放 | 按当前容器自动倍率 | 100% 起，可用滑杆/捏合放大 | 手势入口一致 |
| 最近打开 | Room 按账号保留 8 个 | 服务器偏好接口，首页显示 6 个 | 离线打开时不更新 |
| 复制上一次 | 当前容器画面的界面状态 | 按服务器+账号保存，跨容器可复制 | HTML 复制范围更宽 |
| 令牌存储 | Keystore | `localStorage`/`sessionStorage` | 浏览器能力所限 |

## 16. 验证记录

| 项目 | 结果 |
| --- | --- |
| `node tests/test_mobile_gap_fixes.cjs` | 45/45 通过（定位规则、搜索、写入分支、会话缓存、路由、样式回归） |
| 全部 `deploy-package/mobile/js/**/*.js` + `sw.js` | `node --check` 通过（22 个文件） |
| `node tests/mobile_layout_probe.cjs`（真实 Chromium + 模拟 API） | 844×390 底栏不压网格且缩放条在视口内；1024×768 孔位面板隐藏、网格 680px、标题不截断；390×844 每条字段 `76/274` 两列；毛玻璃 `blur(18px) saturate(1.6)` 生效、关掉模糊后弹层像素改变、降低透明度后滤镜为 `none` 且底色变不透明；无未捕获异常 |
| `node tests/test_frontend_i18n.cjs` | 4/4 通过 |
| `python deploy-package/tools/sync_mobile_assets.py --check` | docker 构建上下文镜像同步 |
| Capacitor `assembleDebug` | 成功；`dist/Freezer-web-1.0.0-debug.apk`（`com.freezer.mobile.web` 1.0.0，minSdk 24 / targetSdk 36）30 个运行资源与 `mobile/` 逐字节一致 |

**未验证**：Android 真机安装与真实触屏手势；iOS Safari / WKWebView；真实服务端并发写入与
断网切换；原生 `1.1.50` 与本次 HTML 的同数据同视口对照截图（本机无设备/模拟器）。
浏览器布局检查不能替代真机验证。

