# Freezer 桌面工作区、移动 PWA 与跨端同步方案

日期：2026-11-25  
适用范围：Windows WebView2、桌面浏览器、iPad Safari/PWA、iPhone Safari/PWA 和 Android 浏览器/PWA、HTML 版 Android APK。首轮远程部署使用现有 Cloudflare Tunnel 的 HTTPS 域名。

**桌面与 iPad 共用 `/freezer-mobile.html`，iPhone 与 Android 共用 `/mobile/`。** 现有 Android HTML 封装也从 `deploy-package/mobile/index.html` 打包。原生 Compose 版继续作为独立客户端和交互参考。各终端共用后端 API 和数据规则。

## 1. 现状与目标

| 资源 | 原始体积 | 本地 gzip（级别 6） | 行数 |
|---|---:|---:|---:|
| `deploy-package/freezer-mobile.html` | 1,924,712 B | 385,559 B | 38,979 |
| `deploy-package/docker/freezer-mobile.html` | 1,922,795 B | 384,922 B | 38,937 |
| `deploy-package/windows/source/freezer-mobile.html` | 1,875,945 B | 375,916 B | 37,880 |
| Docker 包内 `xlsx.full.min.js` | 881,727 B | 316,457 B | 22 |

这些数字来自工作区文件。部署环境中的 `Content-Encoding`、实际传输字节、脚本解析耗时和登录后工作台就绪时间需另测。Docker 页在文档头同步加载 Excel 库，用户仅登录或查样本也要获取该依赖。网页和 Android 首页在前台按 15 秒刷新 `GET /api/bootstrap`，服务端读取全部容器分片，再组装 `boxesFull` 和孔位数据。网页收到响应后才比较版本。手机版使用独立入口，桌面工作区可通过按需加载降低首屏成本。调整同步接口可减少各端的流量和分片读取。  
[Docker 网页与轮询](../deploy-package/docker/freezer-mobile.html#L13650) · [Docker 后端全量读取](../deploy-package/docker/freezer_app.py#L8240) · [Android 首页轮询](../android-app/app/src/main/java/com/freezer/mobile/ui/screen/home/HomeViewModel.kt#L647)

| 终端或部署 | 目标形态 |
|---|---|
| Windows 桌面 | WebView2 使用现有桌面入口。本机模式由安装包提供桌面前端和本地服务，服务器模式打开所选主机保存的地址。连接选择器、系统托盘、原生目录选择由桌面端提供。 |
| iPad | Safari 和主屏幕 PWA 打开同一个桌面工作区入口。宽窗口保留目录、冰箱、孔位与详情的并排操作，窗口缩窄后收起辅助栏，触控可完成主要任务。 |
| iPhone 与 Android | 共用移动 HTML、样式和导航。网页从 `/mobile/` 安装，Android HTML 版 APK 打包同一份页面。 |
| Android 原生参考版 | Compose 和 Room 客户端，沿用当前 API。 |
| 权威数据 | 每套库存由一台 Windows 或 Docker 主机对外提供服务。各终端使用各自账号，服务端统一权限、可见性、版本和写入结果。 |

[Windows 部署模式](../deploy-package/windows/README.md#L16) · [PWA 规划](MOBILE_RESPONSIVE_PWA_PLAN.md) · [原生与网页功能对照](MOBILE_NATIVE_GAP_PLAN.md)

## 2. 独立入口、代码边界与发布

现有桌面工作区继续通过 `/freezer-mobile.html` 提供服务，Windows 与 iPad 共用这个入口。独立手机端源码位于 `deploy-package/mobile/`，发布为 `/mobile/`。共用的请求、会话、同步及样本处理逻辑可逐步提取到共享模块，视图层保留各自的布局。

| 建议入口或模块 | 职责 | 何时加载 |
|---|---|---|
| `/freezer-mobile.html`（现有桌面入口） | Windows 和 iPad 共用登录、工作区、表格及管理视图。按实际能力加载 Windows 桥接或 Web 功能 | 桌面入口及相应功能 |
| `mobile/`，发布为 `/mobile/` | 手机登录、冰箱、浏览、搜索、账号、孔位及编辑页；PWA 安装、缓存、更新和离线提示 | 手机入口及相应页面 |
| `shared/api.js`、`shared/session.js`、`shared/sync.js` | 统一请求、会话、版本检查、冲突及同步状态 | 两个 Web 入口按需使用 |
| `shared/domain/`、`shared/i18n/` | 文件夹、容器与孔位等数据转换、样本字段合并、权限结果、术语与文案。共享模块输入输出为数据，具体布局由入口决定。 | 加载相应业务场景 |
| `shared/excel/` | Excel 解析、导出及模板所需逻辑；界面入口按端能力配置 | 触发相关操作 |

### 2.1 iPhone 与原生 Android 对齐

| 优先顺序 | 对齐内容 |
|---|---|
| 第一批 | 登录、冰箱工作台、底部导航、文件夹浏览与搜索跳转。核对页签顺序、内容层级、占用状态、加载状态和返回路径。 |
| 第二批 | 容器与孔位、样本详情、全屏编辑、附件入口、放入和取出确认。核对操作位置、字段顺序、权限提示、同步冲突和草稿恢复。 |
| 第三批 | 账号、外观和设置、断网和重连状态。统一浅色及深色配色、图标含义、字号、圆角、间距和触控区域。在 iPhone 上适配安全区、软键盘、系统返回手势和文件选择。 |

以实际验收的 Android APK 版本和同一份测试库存制成截图与操作对照。界面和任务路径按该基准核对。颜色与尺寸等稳定规则可从小型结构化配置生成 CSS 变量和 Compose 常量，优先统一已有的文件夹颜色及孔位占用色，避免单独维护多份数值。系统控件和手势按 iOS 平台表现验收。  
[Android 登录界面](../android-app/app/src/main/java/com/freezer/mobile/ui/screen/login/LoginScreen.kt) · [Android 导航结构](../android-app/app/src/main/java/com/freezer/mobile/ui/AppNav.kt) · [现有配色定义](../android-app/app/src/main/java/com/freezer/mobile/ui/theme/WebColorSemantics.kt) · [现有移动端对照记录](MOBILE_NATIVE_GAP_PLAN.md)

### 2.2 iPad 的工作区与 PWA 取舍

iPad 直接使用 `/freezer-mobile.html`，以文件夹树、冰箱工作台、宽表格和孔位详情为主要布局。iPad 的页面组件、样本表单及状态管理与 Windows 桌面工作区共用。PWA 负责从主屏幕启动、静态缓存和版本更新；安装方式与工作区布局分别配置。  
[Apple iPad 使用手册中的主屏幕安装步骤](https://support.apple.com/en-ca/guide/ipad/ipad8f1f7a29/ipados)

| 场景 | 处理方式 |
|---|---|
| 可用宽度充足 | 保留左侧文件夹或容器列表，在右侧浏览冰箱、孔位或样本详情。用右侧面板显示选中孔位，减少跳页。 |
| 竖屏或分屏后空间有限 | 按工作区可用宽度折叠导航栏，主区域优先保留表格或孔位，详情用抽屉或整页呈现。切换布局时保留当前容器、孔位、筛选、草稿及保存状态。 |
| 触控与键鼠 | 高频操作同时有可点按入口，拖拽、悬停或右键功能有可见的点按替代操作。验证触控缩放、表格滚动、软键盘以及外接键鼠。 |
| 系统集成与工具 | 托盘、本机目录选择和连接管理由 WebView2 桥接提供。iPad 使用浏览器文件选择与下载；Excel 导入导出、备份下载等 Web 路径按权限展示，并在 iPad 真机上逐项验收。 |

在现有桌面工作区内按可用宽度调整布局，沿用已有的 iPad 响应式规则。窗口变窄时折叠辅助栏，保留当前容器、孔位和草稿。  
[现有 iPad 样式规则](../deploy-package/docker/freezer-mobile.html#L3293)

### 2.3 渐进发布与 PWA 兼容

1. 先在同一个服务地址并行上线 `/mobile/`。逐个迁移已在旧网页中验证过的手机组件与业务调用，以页面为单位替换对桌面 DOM、全局变量和样式的依赖。首批在 iPhone 真机以 Safari 和已添加到主屏幕的两种方式验证。通过后将新版设为推荐安装入口，保留旧入口作为回退。
2. 在现有桌面入口内完善 iPad 触控及可变宽度布局。Windows WebView2 和 iPad Safari 使用同一个桌面页面，iPad 从该页面添加到主屏幕。验收 Windows 本机模式、已保存的远程连接和现有 Cloudflare 域名。子路径部署按原前缀验证。
3. iPad 沿用现有桌面 PWA 的安装地址。保留桌面 Manifest 的应用 ID、启动路径和根作用域 Service Worker，验证已有主屏幕图标可以更新、离线启动并恢复草稿。手机版 PWA 使用 `/mobile/` 作用域和自己的静态缓存。
4. 发布包保留现有桌面页面及其 PWA 资源，同时包含 `/mobile/` 及其依赖。桌面管理、统计、备份和 Excel 按功能加载。实际使用的 Docker 构建入口、部署压缩包和 Windows PyInstaller 按统一资源清单校验。作为移动设备访问主机的 Windows 本地服务同时提供手机入口。
5. 响应里的入口 HTML、Manifest 和 Service Worker 允许重新验证，带哈希的资源长期缓存。两个 PWA 分别预缓存登录和离线只读工作区所需静态资源；API 直接走服务端，业务快照与草稿仍按服务地址和账号隔离。Excel 等大依赖同源按需加载，并行触发复用第一次请求，失败保留用户当前状态以便重试。

[Compose 构建目录](../deploy-package/docker-compose.yml#L4) · [发布镜像 Dockerfile](../deploy-package/Dockerfile) · [Windows 打包脚本](../deploy-package/windows/build-windows.ps1) · [现有 Manifest](../deploy-package/docker/pwa/manifest.webmanifest) · [现有 Service Worker](../deploy-package/docker/pwa/sw.js) · [WebKit 的应用标识说明](https://webkit.org/blog/13878/web-push-for-web-apps-on-ios-and-ipados/#manifest-id)

### 2.4 Cloudflare Tunnel 与 Docker 路由

沿用现有 Cloudflare Tunnel、公开 HTTPS 域名及 Freezer 数据卷。Tunnel 保留覆盖整个 hostname 的应用路由，将同一域名下的所有请求转给当前 Docker 服务。以下示例中的域名及宿主机端口以实际配置为准。  
[Cloudflare Tunnel 发布应用](https://developers.cloudflare.com/tunnel/get-started/#publish-an-application) · [项目现有 Tunnel 配置示例](../deploy-package/README.md#L127)

```text
Windows / iPad / iPhone / Android
                 |
                 | HTTPS  https://freezer.example.com
                 v
Cloudflare Tunnel / cloudflared
                 |
                 | HTTP  当前 Freezer 源站地址
                 v
Docker Freezer :8362
     /freezer-mobile.html -> Windows 与 iPad 共用的桌面 HTML
     /mobile/             -> 手机 HTML
     /api/…               -> 同一套 Python API
```

| `cloudflared` 的运行位置 | Tunnel 的 Service URL |
|---|---|
| 运行在 Freezer Docker 宿主机上 | `http://127.0.0.1:8362`，假设 Docker 将宿主机的 `8362` 映射到容器的 `8362`；宿主机端口有改动时使用实际映射值 |
| 与 Freezer 运行在同一个 Docker 网络 | `http://freezer:8362`，其中 `freezer` 是 Compose 服务名。该地址由容器所在网络解析 |
| 运行在另一台机器上 | 使用连接器能访问的 Freezer 宿主机地址和已映射的端口，沿用当前可用的源站地址 |

首轮沿用现有 HTTPS 域名、Tunnel 源站和请求路径。Freezer 继续处理桌面页面、`/mobile/` 与 `/api/`，Windows 和 Android 可继续使用已保存的服务地址。

保留 Docker 首页跳转和现有静态目录结构。Python 服务先处理 `/api/`，其他请求交给静态文件处理。

| 外部请求路径 | 容器中的处理 | 用途 |
|---|---|---|
| `/` | 现有首页跳转到 `/freezer-mobile.html` | 默认入口 |
| `/freezer-mobile.html` | 现有桌面页面 | Windows WebView2 与 iPad Safari/PWA |
| `/mobile/` | 手机入口下的 `index.html` | iPhone 和 Android 浏览器/PWA |
| `/pwa/manifest.webmanifest`、`/pwa/sw.js` | 现有桌面 PWA 资源 | iPad 主屏幕启动及桌面工作区缓存 |
| `/mobile/manifest.webmanifest`、`/mobile/sw.js` | 手机入口下对应静态文件 | iPhone 主屏幕启动及手机工作区缓存，作用域限定为手机路径 |
| `/api/…` | 原 Python API 路由 | 两套网页与 Android 原生客户端共用 |

- **访问与安装。** Windows 和 iPad 使用现有桌面地址，iPad 在 Safari 中将桌面页面添加到主屏幕。iPhone 安装 `/mobile/`。验证 `/mobile` 会转到带尾斜杠的地址，以便相对资源正确解析。
- **Docker 与静态服务。** 按现有构建流程交付两个页面及其所需资源。公开静态资源与运行代码、`/app/data` 数据卷分开。已知 API 沿用现有处理方式，未知 API 与缺失资源返回 404。
- **缓存路径。** API 及用户数据响应按私有内容处理，源站设置 `Cache-Control: private, no-store`，Cloudflare 对 `/api/` 跳过边缘缓存。入口 HTML、Manifest 与 Service Worker 走重新验证，避免旧入口搭配新资源。只有带内容哈希的公开资源适合长时间缓存。发布前核对当前域名的 Cache Rules，验证它们没有给 API 或入口强制设长 TTL。 [Cloudflare 缓存行为](https://developers.cloudflare.com/cache/concepts/cache-responses/)
- **验证 Tunnel 路径。** 对 Docker 直连和现有 HTTPS 域名分别验证两个入口返回各自 HTML、无尾斜杠入口跳到正确的 HTTPS 路径、Manifest 与 Service Worker 类型正确、`/api/health` 返回 JSON、登录后的读取和写入仍生效。通过 `Cache-Control` 和 `CF-Cache-Status` 核对缓存行为，并用两名测试用户验证权限隔离。在 iPad 和 iPhone 真机分别检查主屏幕启动地址、离线启动和草稿恢复，并确认既有桌面主屏幕图标可继续使用。

[当前首页跳转](../deploy-package/docker/index.html#L7) · [API 与静态处理顺序](../deploy-package/docker/freezer_app.py#L11178) · [当前静态根目录](../deploy-package/docker/freezer_app.py#L11445) · [Compose 端口及数据卷](../deploy-package/docker-compose.yml#L18)

### 2.5 旧连接、已安装 PWA 与版本切换

| 兼容对象 | 首轮行为与验收 |
|---|---|
| Windows 已保存的远程地址 | 连接管理器按保存的 URL 启动。验证域名根路径和直接指向 `/freezer-mobile.html` 的连接，并保留原部署前缀及桌面连接参数。 |
| 主屏幕图标和草稿 | iPad 沿用现有桌面 PWA，验证原图标打开后可恢复草稿。iPhone 安装 `/mobile/`，单独验证其本机快照和草稿恢复。 |
| 两个 Service Worker 并存 | 桌面与手机版各用自己的缓存前缀和资源。验证同源并存时各自更新，两个入口随后都能离线打开。 |
| 已打开的页面与回滚 | 发布和回滚时保留仍在运行的页面所引用的资源。测试发布前已打开的桌面页面在发布后首次使用 Excel 等按需功能，再演练回滚。 |

[Windows 已保存连接的启动逻辑](../deploy-package/windows/source/desktop_connections.py#L165) · [旧 PWA 缓存前缀清理](../deploy-package/docker/pwa/sw.js#L175)

## 3. 跨端同步协议

### 第一批先减少空闲轮询

- 新增候选接口 `GET /api/sync/version`。服务端按当前会话计算一个不透明的 `syncToken`，覆盖库存版本、恢复代次及客户端展示依赖的有效权限、可见性和用户偏好版本。库存版本从清单读取，其他版本从轻量元数据获取。接口在返回前完成会话校验，全程无需读取盒分片。
- 客户端在成功应用完整快照后记录与该快照对应的 `syncToken`。前台按现有节奏探测，令牌未变化时继续显示成功同步状态，令牌变化时再走原 `/api/bootstrap`，只在新快照成功应用后更新基线。服务端可把令牌作为旧响应的新增字段提供。恢复备份、切换主机或账号后重新建立基线。
- 两项兼容条件要分别测试。新客户端连接旧服务时，只有探测接口确实缺失才退回旧轮询；接口返回会话失效或临时故障时按现有流程处理。旧客户端连接新服务时继续获取原格式完整快照。Windows 和 Docker 均先发布兼容服务端，再逐批启用网页及 Android 客户端。
- Web 和 Android 保留前后台切换、手动刷新和重连逻辑。响应应用前核对会话、写入代次和表单状态。有本地待写入时保留草稿及其原始版本；遇到权限收回时清除已失权的缓存内容，并按现有界面反馈处理。

### 第二批迁移到目录摘要和按盒读写

| 能力 | 计划 | 实现依赖 |
|---|---|---|
| 首页与目录 | 新增轻量目录响应，返回可见文件夹、容器摘要、用户权限、偏好和配套版本 | 将名称、归属、格数、样本计数、位置、可见性及 `boxRev` 等摘要所需字段维护在索引中；现有 `/api/boxes` 会读全量分片 |
| 容器与孔位 | 打开容器时复用 `GET /api/boxes/{id}`；目录版本变化后，比较已缓存容器版本并更新变化的容器 | 服务端沿用父目录继承权限，删除、移出或变成不可见的容器从本地库移除；从旧目录迁移时完整刷新目录 |
| 搜索与库存统计 | 在线全库搜索接现有 `/api/search`；总量等指标从摘要或服务端统计接口取；离线只搜索已有快照 | 先保持全库结果一致，再按真实耗时决定是否优化服务端搜索的分片扫描 |
| 写入与审计 | 复用 `/api/cells/commit`、`/api/cells/clear` 等已覆盖操作。批量导入、移动与显式删除在具备相应事务语义后逐项迁移 | 写入与日志保留现有提交和补偿规则。按目标校验版本，区分清单版本变化、目标盒冲突及 `restore_incomplete`，确保重试不会重复写入或追加日志 |

阶段顺序为 **索引回填与兼容读 → 单项写入迁移 → 打开按盒加载 → 切换批量操作**。旧索引可逐步从分片重建摘要；完成前该数据集走旧读取。对摘要、完整详情和明确删除分别建模。网页旧 `/api/state/save` 会拿提交集合与库存比较，未加载的容器不得以缺失字段或空孔位进入该接口。涉及多个容器的操作先验证原子提交和失败恢复，再开放给使用轻量目录的终端。切回旧读写路径时先重新拉完整快照。

[目录及单盒处理](../deploy-package/docker/freezer_app.py#L8375) · [旧保存的删除判定](../deploy-package/docker/freezer_app.py#L9231) · [Android 写入接口](../android-app/app/src/main/java/com/freezer/mobile/data/api/FreezerApi.kt#L124)

## 4. 交付顺序和验收

首轮发布前记录现有域名、Tunnel 源站地址、Docker 端口、数据卷和正在运行的镜像版本。先验证公网旧入口、`/api/health` 和原生 Android 登录作为基线。发布时先在 Docker 直连验证路由，再通过原 Tunnel 域名验证，无需切换域名。若新版本有问题，切回原镜像并继续使用同一个业务数据卷。

A 批交付独立手机入口，B 批完善 Windows 与 iPad 共用的现有桌面入口。两批沿用当前 API 契约、库存数据格式及保存语义。C、D 批各自验证同步接口与写入迁移，便于定位问题和回退。

| 批次 | 提交内容 | 完成条件 |
|---|---|---|
| A | 独立 iPhone PWA 试用入口，迁移现有移动组件 | iPhone Safari 和主屏幕两个场景通过；登录、冰箱、浏览、搜索、孔位主要流程按同版 Android 验收；移动端网络记录中无桌面工作区依赖 |
| B | 在现有桌面入口内完善 iPad 布局、触控和按需加载 | Windows 本机与远程、Docker 直连及现有 Cloudflare 域名回归通过。iPad 横竖屏和分屏调整通过，现有主屏幕图标、草稿恢复、缓存更新和回滚通过。登录及检索不加载 XLSX，首次 Excel 操作只请求一次。 |
| C | 各端版本探测，保留全量回退 | 每端前台空闲 60 秒记录约四次版本查询、零次轮询触发的全量请求、零次盒分片读取；变更在下一轮刷新后可见；权限收回和重连通过验证 |
| D | 索引摘要、按盒加载和分批写入迁移 | 首页读取零个盒分片，单盒详情只取目标分片；移动、删除、Excel 批量写入、并发冲突和中断恢复通过；旧客户端连接成功 |

- **性能记录。** 同一份合成库存、同一网络条件下，分别记录 Windows WebView2、iPhone 与 iPad 的 Safari/PWA、Android 的冷启动和热启动。浏览器记录首次页面显示、登录到工作台可用和首次打开容器的耗时、资源实际传输字节；Android 记录工作台和单盒就绪时间。服务端按接口记录响应字节和分片读取次数，并注明数据集规模与缓存条件。gzip 压缩收益以真实请求头及网络记录复核。
- **跨端数据验收。** Windows 新建文件夹，Android 在目标容器放入样本，iPhone 刷新后查看并检索，iPad 在并排布局查看并编辑该样本。再验证两端同时编辑同一孔位、修改不同容器、删除容器、移入私有目录、撤回权限以及切换账号和主机。检查实际库存、审计日志和终端提示。
- **离线与发布验收。** PWA 验证离线冷启动、草稿恢复、旧资源向新资源切换及返回在线。Android 验证 Room 快照、前后台切换和连接旧服务。Windows 用装包后的本机和远程模式验证现有桌面入口及按需加载资源。Docker 验证 Compose 构建产物和现有 Cloudflare 域名上的完整路径。
- **复用现有验证入口。** 网页运行 [PWA 静态服务检查](../tests/test_pwa_static_serving.py)、[PWA 离线测试](../tests/test_pwa_offline.cjs) 和 [移动布局测试](../tests/test_mobile_android_layout.cjs)。Android 契约测试分别指向实际 Docker 后端与 Windows 本地后端，并补充同步版本、可见性及分片读次数回归用例。[Android 契约测试](../android-app/tests/contract/test_server_contract.py)

### 4.1 发布产物与 Cloudflare 实测

- **测试实际交付的产物。** 本地 Compose 从 `deploy-package/docker/` 构建，GitHub 镜像发布工作流从 `deploy-package/` 构建。按统一资源清单核对现有桌面页面、手机页面及各自引用的 Manifest、Service Worker 和静态资源。实际部署哪个镜像就启动哪个镜像验收。Windows 安装包和仍在使用的独立镜像入口采用同样的资源检查。 [Compose 构建配置](../deploy-package/docker-compose.yml#L4) · [GitHub 镜像发布工作流](../.github/workflows/docker-publish.yml#L44) · [Windows 打包校验](../deploy-package/tools/verify_desktop_build.py)
- **验证登录与会话恢复。** 现有网页登录根据请求的 `Origin` 和 `Host` 建立安全 Cookie。通过真实 HTTPS 域名分别验证两套入口的登录、刷新恢复、注销后切换账号、iPhone 与 iPad 的独立启动，以及旧 Android APK 继续连接。确认 Cloudflare 转发后 `Host` 与外部 `Origin` 匹配，登录和业务 API 得到预期的 JSON。 [网页会话实现](../deploy-package/docker/freezer_app.py#L7015)
- **验证文件操作和超时结果。** 现有后端通用 JSON 请求上限是 20 MiB，网页通用 API 请求超时为 30 秒。用合成库存对比 Docker 直连及现有 Cloudflare 域名上的附件上传、Excel 批量导入与备份导出；备份恢复在隔离测试库中演练。记录实际提交体积、等待时间、HTTP 状态和最终写入结果。超时后先核对服务端结果，再决定是否重试，避免重复登记。Cloudflare 的上传限制与代理超时按实际域名配置核对。 [后端请求体限制](../deploy-package/docker/freezer_app.py#L5570) · [网页 API 等待时间](../deploy-package/docker/freezer-mobile.html#L12797) · [Cloudflare 请求大小限制](https://developers.cloudflare.com/support/troubleshooting/http-status-codes/4xx-client-error/error-413/) · [Cloudflare 连接限制](https://developers.cloudflare.com/fundamentals/reference/connection-limits/)
