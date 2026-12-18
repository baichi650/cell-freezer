# Freezer Mobile（`deploy-package/mobile/`）

> 本开源仓库包含此移动端 Web 源码与 `android-app/` 原生客户端；文中提到的 Capacitor 壳工程未包含在本仓库内。

安卓客户端（`android-app/`）的 HTML + JS 重写版。纯静态单页应用，无构建步骤，直接由
`freezer_app.py` 的静态处理器托管；所有业务请求走与安卓 / 桌面端相同的 REST 契约。

## 1. 能力范围

与安卓客户端对齐：

| 模块 | 功能 |
| --- | --- |
| 登录 | 服务器地址（http/https）、测试连接、Bearer 令牌、保持登录、界面语言 |
| 首页 | 冰箱玻璃顶栏（名称 / 容器·样本 / 已用·容量 / 占用条）、四种拟真布局、冰箱切换 |
| 冰箱视图 | M80 层→架→抽屉→容器、H80 架→格位、LN2 架→格位、低温柜温区→层→抽屉、未定位容器 |
| 文件夹树 | 全部 / 公开 / 私密、搜索、展开、最近打开、新建文件夹 / 容器、重命名 / 移动 / 可见性 |
| 盒子 | 行列标签、连续缩放、拖动平移、多选、孔位列表、样本详情 / 编辑 / 清空 |
| 批量放入 | 单批最多 24 格、逐格串行、失败重试、汇总日志（`batchId` / `batchSize`） |
| 搜索 | 在线全库 + 本地缓存回退、按位置定位并高亮 |
| 设置 | 外观、减弱透明、页边距、只读模式、语言、安全区域、版本 |
| 账号 | 资料、角色、权限数、修改密码（成功后强制重新登录）、退出登录 |
| 管理（admin） | 用户增改 / 启停 / 重置密码、15 个全局权限开关、数据库备份、夸克网盘设置 |
| 同步 | 15 秒轮询、离线快照、待上报日志队列、409/500/502 分支处理 |

登录页会检查所填服务器的连通性与库存存储状态。已登录时，连接中断会显示离线只读横幅、最近同步时间及重试按钮。只有成功取得经过身份校验的最新库存，才恢复写入。离线搜索和孔位浏览使用当前账号的本机快照。

与安卓一致的边界：**不做**附件预览 / 上传、删除文件夹 / 容器、Excel 导入导出、日志页面、
液氮罐 3D 场景、扫码定位、离线写队列。

## 2. 目录

```text
mobile/
├── index.html                 # 应用壳（登录 + 主界面 + 弹层根）
├── manifest.webmanifest       # PWA 清单
├── sw.js                      # 仅静态壳缓存；绝不缓存 /api
├── css/app.css                # 设计令牌、组件、冰箱、网格、响应式
├── assets/login-bg.jpg        # 登录页背景（本地副本）
├── icons/                     # 应用图标：安卓同源插画（any 0.86 圆角 / maskable 0.70 满幅）；登录页与启动屏品牌位同用 icon-192
├── capacitor/                # Capacitor 8 壳工程 → 安卓 APK（见 capacitor/README.md）
└── js/
    ├── app.js                 # 启动、路由、抽屉、轮询、会话生命周期
    ├── api.js                 # fetch 封装、错误分类、Bearer
    ├── native.js              # Capacitor 原生壳检测（跳过 SW、登录地址预填）
    ├── store.js               # 设置 / 会话 / IndexedDB 快照 / 草稿 / 日志队列
    ├── model.js               # bootstrap、文件树、冰箱层级映射、本地搜索
    ├── vial.js                # 字段表、别名回退、类型裁剪、空记录判定
    ├── write.js               # 单格提交、清空、批量、state/save、审计日志
    ├── ui.js                  # Toast / Sheet / Dialog / 忙碌态
    ├── router.js              # hash 路由
    ├── views/                 # 文件树、冰箱、盒子网格
    └── screens/               # 登录、首页、盒子、搜索、设置、账号、管理
```

## 3. 运行

独立运行（只服务 `mobile/`）：

```bash
python deploy-package/freezer_web_server.py \
  --html deploy-package/mobile/index.html \
  --host 0.0.0.0 --port 8362
```

与桌面端共用同一个服务（推荐）：正常启动 `freezer-mobile.html` 后访问
`http://<host>:8362/mobile/index.html`。`QuietStaticHandler` 的根目录是
`deploy-package/`，`mobile/` 作为子目录直接可访问；此时接口基地址自动取
`/api` 所在的部署根（支持 `/freezer/mobile/` 这类子路径）。

Docker 部署请先运行 `python deploy-package/tools/sync_mobile_assets.py` 同步构建目录，再按现有流程重新构建镜像。

### 安装到主屏幕（PWA）

通过 HTTPS 打开 `https://<服务器地址>/mobile/`，本机开发可用 `localhost`。

- Android Chrome 打开右上角菜单，选择「安装应用」或「添加到主屏幕」。
- iPhone 在 Safari 打开 `/mobile/` 后选择「添加到主屏幕」。iPad 从桌面入口 `/freezer-mobile.html` 安装。
- 首次联网打开会缓存应用界面。保留登录会话且已有本机快照时，可断网打开并浏览已缓存的数据。写入需要联网。

## 4. 后端契约

与安卓端逐条一致，关键点：

- `Authorization: Bearer <token>`；`GET /api/health`、`POST /api/auth/login` 免鉴权。
- `GET /api/bootstrap` 返回 `folders[]` + `boxesFull{}`；**没有**顶层 `vials`。
- 单格写入 `POST /api/cells/commit|clear`，提交完整记录 + `expectedBoxRev` +
  `expectedContentHash`；`includeFullBox` 默认 true。
- `authoritative.mode=full_box` 时用 `boxData.vials[pos]`；`summary_ref` 时重新
  `GET /api/boxes/{id}`。
- 409：只有 `remote.manifestRevision` 时刷新后自动重试一次；有 `remote.boxRev`
  时进入冲突界面，保留输入。
- 500：退避 800ms / 2s，各刷新一次容器后重试，最多 2 次。
- 502 + `restore_incomplete`：立即停止，展示 `repairTask`，不重试。
- 审计日志在写入成功后 `POST /api/logs`；失败入本地队列，最多重试 10 次，不回滚样本。
- 创建 / 重命名 / 移动 / 可见性走 `POST /api/state/save`：先取最新 bootstrap，
  在完整 `folders`（map）+ `boxes`（map）上改一个节点，再带
  `expectedManifestRevision` / `expectedIndexHash` 全量回传。
- 管理端点全部按 `role=admin` 鉴权；权限表是全局的，`POST /api/admin/permissions`
  一次只发一个 `{key: bool}`。
- 动态名称翻译 `POST /api/translate` 需要服务器安装 ONNX 运行时与模型；不可用时自动回退原文并显示服务不可用状态。英文模式会先异步请求当前页面，并可触发当前账号可见范围的后台预译；`async: true` 返回 `queued` / `processing` / `done`，客户端使用同一接口轮询。
- 服务端译文缓存位于 NAS `/app/data/translation_cache.sqlite3`，按原文哈希、目标语言和模型版本隔离；不缓存授权 API 响应，也不改写样本原始字段。

## 5. 交互与响应式

- 手机：底部四格胶囊栏（文件树 / 冰箱 / 搜索 / 用户），抽屉覆盖式，安全区
  `env(safe-area-inset-*)` + 用户补偿。
- 平板 / 桌面（≥1024px）：左侧 304px 文件树常驻，顶部右侧四格导航；容器页右侧
  320px 孔位面板从 **≥1280px** 才常驻（1024–1279px 用顶部孔位列表按钮）。断点 768 / 1024 / 1280，
  触控目标 ≥44px，输入字号 16px 防 iOS 缩放。
- 毛玻璃材质：`backdrop-filter: blur(18px) saturate(1.6)` 统一走 `--glass-filter`。
  只用在背后真有内容的位置——`.sheet` 弹层、`.search-box` 吸顶条、≤1023px 的抽屉侧栏；
  桌面常驻侧栏背后是纯色画布，保持不透明（模糊看不见还白烧 GPU）。
  三条关闭路径都只改一个变量：应用内「减弱透明」、系统 `prefers-reduced-transparency`、
  `@supports not (backdrop-filter)`（老内核同时退回不透明底）。
- 文件树抽屉（≤1023px）：底部「文件树」点一次打开、再点一次收起。点冰箱内的目录直接定位到冰箱总览、层、架或已绑定的抽屉，抽屉保持打开。点容器会收起抽屉并打开对应容器。
  再进容器页（与原生端一致，选文件夹则保持打开）。≥1024px 是常驻侧栏，不受这套开关影响。
- 冰箱页：名称 / 类型 / 温度 / 容器数在顶栏一行，样本用量只在右侧 `已用/容量` + 进度条出现一次
  （原先页面顶部还有一块 `.fridge-hero` 四联统计，与顶栏重复，已删除）。
- 架缩略图与原生 `FridgeView` 的 mini drawer grid 一致：**固定 64px 预览高度 + 列宽等分 + 列内每格等分**
  （`flex:1`），所以 3 格位那列是 3 个高格、5 格位那列是 5 个矮格，两列总高相同——异形架靠这个"等分"
  表达，**不能用 `aspect-ratio` 锁正方形**（那样各列高度会不一致，异形语义丢失）。手机端架子两列一行，
  与原生卡片宽度一致。
- 占用色语义：缩略图格、架详情抽屉面、卡片底部进度条共用 `occupancyColor()`（按**样本占用** used/capacity，
  不是盒子个数）。抽屉面按原生 `M80DrawerFace`：占用色 10% 底 + 55% 描边 + 同色小圆点 + 同色计数 +
  3px 进度条；展开态切到强调色；网格行高由最高的一列决定（44px/格 + 6px 间距）。
  架详情不是独立路由（仍在 `#/home`），所以点底部「冰箱」会清掉架选择、回到总览。
- 容器顶栏在孔位列表按钮旁显示已用孔位数与总孔位数，例如「27/81」，数字颜色随占用率变化。
- 网格缩放：可拖动底部轮盘或在网格内双指捏合，在 100% 到最大倍率之间无级缩放。轮盘指针居中，右侧显示倍率。
- 主题：浅色 / 深色 / 跟随系统；`data-theme` 首屏应用，无闪烁。
- 登录页和设置支持中英文界面。英文模式由当前 Freezer 服务器翻译正在显示的中文文件夹名、冻存盒名、样本名和样本备注。已有英文名优先显示。编辑、搜索和导出使用原始记录。

## 6. 本地数据与安全

| 数据 | 位置 | 说明 |
| --- | --- | --- |
| 会话令牌 | `sessionStorage`（默认）/ `localStorage`（勾选保持登录） | 浏览器无法等同 Keystore；请依赖设备锁与 HTTPS |
| 设置 | `localStorage` | 主题、语言、只读、安全区、地址 |
| bootstrap 快照 | IndexedDB `freezer-mobile/kv` | 离线浏览与搜索；登录后覆盖 |
| 表单草稿 | IndexedDB | 编辑未提交时自动保存；提交后删除 |
| 待上报日志 | IndexedDB | 最多 500 条，单条最多重试 10 次 |

退出登录会清空该账号的快照、草稿、待上报日志与上次记录；服务器数据不受影响。
会话过期（`401`）只清会话令牌，**保留**草稿、待上报日志与快照，重新登录后可继续。
共用功能与定位规则见 [`docs/MOBILE_CLIENT_FUNCTIONAL_SPEC.md`](../../docs/MOBILE_CLIENT_FUNCTIONAL_SPEC.md)。

## 7. 打包为安卓 APK（Capacitor）

`capacitor/` 内含 Capacitor 8 壳工程：WebView 只承载本地静态资源，业务请求经
`CapacitorHttp` 原生桥直连用户输入的服务器（服务端零改动、无 CORS），图标与
`android-app` 完全同源。构建/签名/目录说明见 `capacitor/README.md`；
`npm run android:sync` 会把本目录最新网页代码同步进 APK。

## 8. 已知限制

- 浏览器 `localStorage` 不是安全存储；勾选「保持登录」会持久化令牌。
- 附件仅显示数量，不预览 / 上传（与安卓 M5 一致）。
- 界面词库随客户端分发。动态翻译需要连接带模型的 Freezer 服务，失败时显示原文，连接恢复后会重试。
- 服务 Worker 只缓存静态壳；离线时只能浏览最近一次成功同步的快照，写入必须在线。
- 未做跨标签页写锁；同一浏览器多标签同时写同一容器仍由服务端 409 兜底。
