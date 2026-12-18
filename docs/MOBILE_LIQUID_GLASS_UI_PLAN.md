# Freezer 移动 HTML 液态玻璃 UI 方案

2026-12-02 · 设计与实施规格。2026-12-04 完成首轮共享 CSS。

## 1. 设计结论

iOS Safari、主屏幕 PWA 和 Android Capacitor APK 共用一套原生 HTML、CSS 和 JavaScript。首版以底部导航为视觉重点，用透色、背景模糊、偏上方的冷色高光和随选中状态变化的光泽表现液态玻璃。搜索吸顶条用更轻的材质。冻存架、孔位、样本信息、输入框和关键操作保留清晰的实体表面。材质层复用 Freezer 当前冷蓝色、深浅主题、图标和四项导航。Apple 的界面指南也将玻璃用于导航与操作层，并让数据内容居于独立的视觉层。 [Apple HIG · Materials](https://developer.apple.com/design/human-interface-guidelines/materials)

首版的光泽由 CSS 合成，玻璃后方的页面只做实时模糊与轻度增饱和。若需要真正的边缘折射和色散，后续可在**受控纹理背景**内用 WebGL2 实现，例如使用已有本地背景的登录视觉区。运行时支持不足时回到 CSS 材质，再回到纯色。设备验收以一致的布局、功能、可读性和材质层级为准，允许两端的模糊采样和颜色合成存在轻微差异。 [WebKit · Safari 18.0](https://webkit.org/blog/15865/webkit-features-in-safari-18-0/) · [WebKit · Safari 15 与 WebGL2](https://webkit.org/blog/11989/new-webkit-features-in-safari-15/)

## 2. 仓库现状和接入点

| 当前路径 | 本方案中的作用 |
| --- | --- |
| [`deploy-package/mobile/index.html`](../deploy-package/mobile/index.html) | 现有移动入口，已有 `viewport-fit=cover`、`theme-color`、`.appbar`、`.tabbar`、`.sidebar` 和弹层根节点。优先复用这些节点。 |
| [`deploy-package/mobile/css/app.css`](../deploy-package/mobile/css/app.css) | 现有主题、断点、`--glass-filter` 与安全区变量。`.appbar`、`.tabbar`、`.overlay-backdrop`、`.dial-label`、`.move-saving-backdrop` 仍有单独写死的滤镜，需一并处理，避免减弱透明后继续模糊。 |
| [`js/screens/settings.js`](../deploy-package/mobile/js/screens/settings.js) · [`js/store.js`](../deploy-package/mobile/js/store.js) | 复用主题和「减弱透明」的跟随系统／开／关，以及四边手动补偿。`applyAppearance()` 已将实际偏好写到 `html[data-reduce-transparency]`。现有 CSS 系统查询还会独立改变量，应收敛为同一规则，明确显式「关」的行为。 |
| [`js/app.js`](../deploy-package/mobile/js/app.js) · [`js/ui.js`](../deploy-package/mobile/js/ui.js) | 主导航已有 `.active` 和 `aria-current`，玻璃选中态直接复用。抽屉、弹层、焦点和返回仍由已有交互处理。 |
| [`js/screens/box.js`](../deploy-package/mobile/js/screens/box.js) · [`js/views/fridge-dial.js`](../deploy-package/mobile/js/views/fridge-dial.js) | 容器已根据底栏实际矩形计算网格可见区域，旋钮还有自己的手势、动画及底部位置约束。调整底栏高度时同步核对这些依赖。 |
| [`docker/mobile/`](../deploy-package/docker/mobile/) · [`capacitor/sync-www.mjs`](../deploy-package/mobile/capacitor/sync-www.mjs) | Safari/PWA 使用服务端的 `/mobile/`，Docker 从移动源码镜像复制。APK `com.freezer.mobile.web` 将同一份资源封入本地 WebView，UI 随 APK 更新。仓库的 `android-app/` 为另一个 Kotlin/Compose 客户端。 |

## 3. 页面和组件用法

| 区域 | 观感与行为 |
| --- | --- |
| 底部四项导航 `.tabbar` | 主玻璃胶囊，边缘有细描边、上缘亮线和冷色高光。文件树、冰箱、搜索、用户沿用既有图标、顺序与可见文字。选中项同时呈现胶囊底、清晰文字／图标与 `aria-current`，轻触时仅改变光泽或底色。 |
| 顶栏 `.appbar` | 使用与画布协调的稳实浅底／深底，结合现有 `.scrolled` 边界与轻高光。冰箱名称、温度、路径和操作始终清晰。顶栏在现有结构中和 `.view` 是相邻的布局项，直接加大模糊也无法得到内容从栏下滚过的效果。 |
| 搜索吸顶 `.search-box` | 滚动结果可以在搜索条底部边缘透色，输入框用实底，保留清晰的输入光标、焦点轮廓和清除按钮。搜索结果和历史列表使用常规表面。 |
| 文件树 `.sidebar` | 窄屏抽屉用实体列表面，顶部或展开边缘用细高光表达厚度；宽屏常驻面板用实体面。目录继续直达对应冰箱预览或层位，容器点一次进入详情，返回时恢复原定位。抽屉开启时沿用底栏现有隐藏行为。 |
| 样本详情、筛选、移动及确认 `.sheet` | 首版用高不透明度面板、顶部高光、实底字段和底部按钮。遮罩只压暗背景。清空、移动确认、冲突和写入失败用清晰的标题、状态文字和实底按钮。保持把手和关闭按钮可用。 |
| 冰箱和容器作业区 | M80、H80、LN2、低温柜的架体、抽屉、孔位标签、占用进度及选中态沿用原色语义。孔位、网格缩放条和旋钮刻度走原有交互。轮盘激活时的名称用主题实底小胶囊，避免和底栏叠加模糊。 |
| 登录、设置和状态提示 | 登录照片沿用项目本地资源，表单用稳定实底。设置的外观选项沿用现有入口。离线、更新、只读和错误提示保留明确的文字与主题状态色，更新横幅和 Toast 放在原有层级。 |

**竖屏默认构图**：顶部是标题、位置和必要的状态提示，中间是连续滚动的冰箱／容器／搜索正文，底部是悬浮胶囊。冰箱轮盘出现在胶囊上方，并留出能滚到最后一排的空间。打开弹层后，当前任务的标题、表单和提交区成为视觉重点。

## 4. 材质令牌与 CSS 接法

下列数值是首轮校准值。先在真实浅色、深色、高饱和内容背板上对比截图，再调整透明度和高光。

| 属性 | 底部导航 | 搜索吸顶条 | 顶栏、抽屉和 Sheet |
| --- | --- | --- | --- |
| 浅色底 | `rgba(255, 255, 255, .86)` | `rgba(250, 250, 253, .93)` | 复用 `--surface` 或 `--surface-2` |
| 深色底 | `rgba(28, 28, 30, .88)` | `rgba(28, 28, 30, .94)` | 复用 `--surface` 或 `--surface-2` |
| 模糊和饱和度 | `14px / 1.25` | `10px / 1.12` | `none` |
| 边缘与圆角 | `1px` 主题边线、上缘内高光、`999px` 胶囊 | 沿用现有边缘，底缘渐隐 | 沿用现有圆角，Sheet 顶角约 `24px` |
| 高光与阴影 | 浅色白色与冷蓝弱高光，深色使用低强度冷蓝和白色亮线。沿用主题阴影 | 无明显投影 | 单层主题阴影，表单与确认正文用实体底色 |
| 导航选中态 | 实底胶囊与蓝色字。浅色 `#e7f1fe`／`#0055ad`，深色 `#183653`／`#9acbff` | — | — |

- 先给元素可靠的纯色，再用 `@supports` 同时探测标准写法和 `-webkit-` 写法。支持时才启用半透明填充和模糊。Safari 18.0 起支持无前缀的写法，较早的 WebKit 路径保留前缀。Android APK 按设备实际使用的 WebView 内核探测，`minSdkVersion = 24` 只表示 Android 安装门槛。Chrome 的发布版本可作为内核历史参考，APK 路径以设备实测为准。 [WebKit · Safari 18.0](https://webkit.org/blog/15865/webkit-features-in-safari-18-0/) · [Chrome · backdrop-filter](https://web.dev/learn/css/filters) · [Android Developers · WebView 版本](https://developer.android.com/develop/ui/views/layout/webapps/managing-webview)
- 设置显式「开」时，导航与搜索回到纯色并关闭滤镜，底栏高光随之移除。「跟随系统」在运行环境确实报告降低透明时走同一分支，显式「关」恢复能力允许的玻璃材质。首屏先用纯色，等 `applyAppearance()` 设定实际偏好后增强。 [CSSWG · prefers-reduced-transparency](https://drafts.csswg.org/mediaqueries-5/#prefers-reduced-transparency)
- 玻璃面板以自身背景和内描边绘制光泽，装饰伪元素如有需要须 `pointer-events: none`。把滤镜挂在窄小的实际材质面，避免给上级容器加滤镜、整体透明度或强制合成，防止改写浮层层级或截断背景采样。遮罩、抽屉和表单内控件无需重复采样同一背景。
- 选中和按下过渡建议 `140–180ms`，仅变化底色、阴影或独立高光的透明度。现有抽屉／Sheet 手势负责自身位移，材质无按指跟随、自动回弹或持续动画。系统启用减少动态效果时取消材质过渡，保留即时选中和焦点反馈。
- 编号、正文与报警信息优先使用现有 `--ink`、`--ink-2` 和状态文字。普通文字在最终合成色上达到 `4.5:1`，必要的图标、焦点与状态识别边界达到 `3:1`。选中项用实体胶囊稳定对比，深色未选中标签使用略亮的文字。实际页面须在深浅主题、照片背景及滚过底栏的高饱和内容上抽样，必要时升高底色不透明度。 [W3C · 文本对比度](https://www.w3.org/WAI/WCAG22/Understanding/contrast-minimum.html) · [W3C · 非文本对比度](https://www.w3.org/WAI/WCAG22/Understanding/non-text-contrast.html)

下面以手机悬浮底栏为例，可在现有 `.tabbar` 的几何规则上替换材质声明。宽屏右上导航下方若为实体顶栏，可沿用此示例的纯色胶囊、边线和选中态。搜索条复用同一能力判断，使用表中的独立材质令牌。现有多个硬编码滤镜和透明度覆盖需要同时清理，避免旧规则从后续样式段重新生效。

```css
:root {
  --nav-glass-fill: rgba(255, 255, 255, .86);
  --nav-glass-shine: linear-gradient(155deg, rgba(255, 255, 255, .75),
    rgba(192, 221, 250, .18) 35%, transparent 72%);
  --nav-glass-edge: rgba(255, 255, 255, .72);
  --nav-ink: var(--ink-2);
  --nav-selected-fill: #e7f1fe;
  --nav-selected-ink: #0055ad;
}

html[data-theme="dark"] {
  --nav-glass-fill: rgba(28, 28, 30, .88);
  --nav-glass-shine: linear-gradient(155deg, rgba(174, 209, 249, .18),
    rgba(120, 164, 219, .07) 35%, transparent 72%);
  --nav-glass-edge: rgba(255, 255, 255, .20);
  --nav-ink: #d5d7df;
  --nav-selected-fill: #183653;
  --nav-selected-ink: #9acbff;
}

.tabbar {
  background: var(--surface);
  border: 1px solid var(--border);
  box-shadow: var(--shadow);
  -webkit-backdrop-filter: none;
  backdrop-filter: none;
}

@supports ((-webkit-backdrop-filter: blur(1px) saturate(1.1)) or
           (backdrop-filter: blur(1px) saturate(1.1))) {
  @media (max-width: 1023px) {
    html[data-reduce-transparency="off"] .tabbar {
      background: var(--nav-glass-shine) padding-box, var(--nav-glass-fill);
      box-shadow: inset 0 1px 0 var(--nav-glass-edge), var(--shadow);
      -webkit-backdrop-filter: blur(14px) saturate(1.25);
      backdrop-filter: blur(14px) saturate(1.25);
    }
  }
}

.tabbar .tab { color: var(--nav-ink); }
.tabbar .tab.active {
  color: var(--nav-selected-ink);
  background: var(--nav-selected-fill);
}
.tabbar .tab:focus-visible {
  outline: 2px solid var(--nav-selected-ink);
  outline-offset: -2px;
}

@media (prefers-reduced-motion: reduce) {
  .tabbar .tab { transition: none; }
}
```

## 5. 安全区、键盘与性能

1. **沿用 768／1024／1280px 的有效断点。** 手机与分屏保留底栏及抽屉。`≥1024px` 继续使用左侧常驻树和右上导航，容器右侧孔位面板从 `1280px` 起常驻。保留宽度与底栏高度的布局基线，纯色和玻璃分支共用同一几何。竖屏底栏以现有 `62px` 为起点，手机横屏使用紧凑布局。现有横屏样式中 `.tab` 最小高度为 `38px`，实施时优先试做可点区域至少 `44 × 44px`，并用实际底栏边界复核网格、旋钮及滚动留白。
2. **四向安全区以宿主实测为准。** 保留 `viewport-fit=cover`、`--safe-*` 和 `--user-*`。检查横屏左右切口、左右补偿不对称时的胶囊居中、左侧抽屉内容及页底按钮。非居中 Sheet 当前外壳和可见页脚都会加入底部 inset，应让同一底层间距只由外壳或实际底部组件之一负责，并覆盖隐藏页脚的状态。Android 测试 APK 在手势导航、三键导航及分屏下是否由壳层或 Web 内容负责避让，避免原生 inset 与 CSS 重复。记录 Android 版本和 WebView 提供程序及版本。 [WebKit · 安全区](https://webkit.org/blog/7929/designing-websites-for-iphone-x/) · [Android Developers · WebView window insets](https://developer.android.com/develop/ui/views/layout/webapps/understand-window-insets)
3. **键盘优先使用现有滚动和宿主缩放。** 用 `100vh` 做高度回退，再用 `100dvh` 增强。搜索框、登录表单、样本编辑表单和保存按钮必须能滚进真实可见区域。真机仍发生遮挡时，才在浮层／壳布局内用 `window.visualViewport` 设置局部可见高度和底部避让。结合文本编辑焦点及 `visualViewport.scale`，避免把页面缩放、地址栏收放或手势误判为键盘。合并高频事件，关闭浮层、离开页面或失焦时清理监听与尺寸状态。App 返回键、已选孔位、草稿和搜索状态沿用既有处理。 [Android Developers · WebView window insets](https://developer.android.com/develop/ui/views/layout/webapps/understand-window-insets)
4. **控制滤镜面积和合成开销。** 常规页面同时可见的动态模糊面控制在两块以内，模糊半径起点为 `14px` 和 `10px`。滚动、缩放、轮盘或抽屉拖动期间无需逐帧重算滤镜，动画中的按压光泽只触及当前控制。需要降级时先保留底栏，压缩搜索材质的模糊成本，必要时将搜索条切换到纯色。设备能力相同的情况下，Safari 和 APK 使用相同的样式选择，不用 User-Agent 分配材质。

## 6. 真折射增强的边界

仓库已有可对照的 [毛玻璃、SVG 位移和 WebGL2 Demo](demo/README.md)。其中 SVG 使用 `backdrop-filter: url(#id)` 位移实际页面背景，WebKit 有相关互操作问题记录，不能作为两端上线依据；仅凭 `CSS.supports()` 接受 `url()` 也无法证明实际像素发生位移。WebGL2 路线可以计算折射和色散，但它采样程序提供的纹理，现有 Demo 不采样滚动的实时 DOM。 [WebKit Bug 245510](https://bugs.webkit.org/show_bug.cgi?id=245510) · [WebKit · Safari 15 与 WebGL2](https://webkit.org/blog/11989/new-webkit-features-in-safari-15/)

若后续选择实现真折射，先在登录视觉区做一块装饰材质，仅采样已有本地照片或自绘纹理。文字、按钮和登录表单仍由 DOM 承载，canvas `aria-hidden` 且不拦截输入。以边缘轻微位移、低强度色散为视觉目标，初版按需渲染，记录 WebGL2 初始化、画布大小与上下文丢失。上下文丢失、系统减弱透明、资源加载失败或实机滚动明显退化时，立即显示同一位置的 CSS／纯色模式。库存内容、样本名称及后台数据无需复制为纹理或位图。

## 7. 实施顺序和交付验证

1. **首轮材质迭代。** 只在 [移动 CSS](../deploy-package/mobile/css/app.css) 统一导航、顶栏、搜索、抽屉、Sheet、旋钮标签和保存遮罩的材质。沿用现有导航及 DOM 结构，必要时小幅调整 [外观偏好入口](../deploy-package/mobile/js/screens/settings.js) 的优先级。先以首页、容器页和搜索页定稿，再核对弹层、登录和设置。
2. **检查布局与交互。** 先保存改动前基线截图与滚动记录，受控数据覆盖手机、横屏、分屏及宽视口。横屏底栏和弹层键盘的改动须有对应回归，并复用 [盒页布局逻辑](../deploy-package/mobile/js/screens/box.js) 及已有探针。可从仓库根目录运行以下现有命令。

   ```text
   node tests/frosted_glass_probe.cjs
   node tests/mobile_layout_probe.cjs
   node tests/test_mobile_android_layout.cjs
   node tests/test_pwa_offline.cjs
   node tests/test_mobile_pwa_update.cjs
   python -B deploy-package/tools/sync_mobile_assets.py --check
   ```

   毛玻璃探针验证现有 Demo。产品验收还需改前改后截图和针对 `.tabbar`、`.search-box` 的计算样式检查，覆盖浅色／深色、滤镜开启／不支持、应用内开／关／跟随系统及减少动态效果。至少在一种明显有细节的滚动背景下确认真有 `blur()`，并在纯色模式确认两条滤镜计算值均为 `none`。

3. **授权发版时同步两路资源。** Web 路径更新 `deploy-package/mobile/sw.js` 的 `freezer-mobile-shell-*`；按仓库发版规则递增 `deploy-package/pwa/sw.js` 的 `SW_VERSION`，再走既有 Docker 静态镜像同步和构建流程。用同一浏览器配置验证旧缓存、更新横幅、点击更新和新 CSS 的实际载入。APK 经 `sync-www.mjs` 进入本地包，按现有版本和签名流程打包；实机覆盖安装后核对 APK 内 CSS 版本、偏好及重新启动，独立于 Web Service Worker。 [移动 SW](../deploy-package/mobile/sw.js) · [共用 SW](../deploy-package/pwa/sw.js) · [移动资源镜像脚本](../deploy-package/tools/sync_mobile_assets.py) · [Capacitor 说明](../deploy-package/mobile/capacitor/README.md)

### 验收矩阵

| 场景 | 必验内容 |
| --- | --- |
| CSS 响应式 | `360×640`、`390×844`、`412×915`、`844×390`、`600×900`、`768×1024`、`834×1194`、`1024×768`、`1194×834`、`1280×800`、`1440×900`、`1920×1080`。检查主导航有标签、无横向溢出，最后一个容器／孔位可达，轮盘和底栏不遮挡缩放、批量操作及保存。 |
| iPhone Safari 标签页和主屏幕 PWA | 两种模式分别记录 iOS 与 Safari 版本。覆盖地址栏展开／收起、横竖屏、四向安全区、键盘升降、深浅模式、系统和应用减弱透明、VoiceOver、离线启动与旧版更新。支持范围如包含采用前缀的 Safari，至少加测一台对应设备。 |
| Android Capacitor 真机 APK | 至少覆盖一台较旧或中低端机和一台当前设备，记录实际 WebView 与系统版本。测试手势／三键导航、分屏、软键盘、返回键、TalkBack、减弱透明及覆盖安装。模拟器和桌面 Chromium 可先旁证，真机结果单独记录。 |
| 关键业务流程 | 文件树点目录直达预览或层位，点容器一次进入后正确返回。切换冰箱、搜索定位、轮盘拖动、孔位选择／列表／缩放、多选、移动和保存过程中，页面和手势状态保持一致。抽屉与 Sheet 覆盖后触点命中正确，关键错误与离线状态清晰。 |
| 视觉与性能 | 同一设备、同一模拟数据、同一操作路径，对比旧版、CSS 玻璃和纯色模式。检查背景模糊、高光边界、文字对比、焦点与选中态。记录 10 秒滚动及连续拖动，观察帧时间和明显卡顿。若基础作业流程出现可复现的退化，缩小滤镜面积或切换低成本材质后重测。 |

## 8. 首轮实施记录

- [移动共享 CSS](../deploy-package/mobile/css/app.css) 已应用两种材质、纯色回退、按压和焦点反馈。横屏底栏为 `52px` 高，按钮最小高度为 `44px`。轮盘和底栏共用底部占位。弹层外壳集中处理底部安全区，页脚保持固定操作区。
- [移动 SW](../deploy-package/mobile/sw.js) 更新到 `freezer-mobile-shell-v1.3.75`。[Docker 移动资源](../deploy-package/docker/mobile/) 的 39 个文件已通过镜像一致性检查。本轮为源码实现，iOS Safari、主屏幕 PWA 和 Android APK 仍待真机检查。WebGL2 真折射为独立的后续增强。
- Chromium 模拟库存通过深浅主题、显式和系统减弱透明、横屏 `44px` 触控目标、底栏与网格／缩放条间距、样本弹层安全区、文件树直达、搜索焦点和 PWA 离线浏览等专项。独立的 CSS 夹具在验收矩阵的 12 个视口通过安全区、底栏边界和纯色回退检查。
- 完整布局探针仍有一项管理权限页返回断言失败。旧 PWA 迁移探针在旧缓存上无法离线启动，其中 `v1.3.35` 缓存缺少 `js/screens/mcp.js`。将候选缓存版本从 `v1.3.75` 临时回退到 `v1.3.74` 后，迁移问题仍可复现。
