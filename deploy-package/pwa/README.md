# Freezer PWA 资源包

> 本开源仓库只包含服务器端与 Web/PWA 资源；Windows 桌面封装及相关构建脚本不在仓库内，下表中的 Windows 行仅作历史说明。

这一目录是 PWA 静态资源的**唯一来源**，被三处部署共用：

| 部署 | 复制目标 | 说明 |
| --- | --- | --- |
| `deploy-package/`（compose 根上下文） | `/app/pwa` | `deploy-package/Dockerfile` 的 `COPY pwa ./pwa` |
| `deploy-package/docker/`（独立 docker 上下文） | `/app/pwa` | `deploy-package/docker/Dockerfile` 的 `COPY pwa ./pwa`，镜像由 `tools/sync_pwa_assets.py` 复制 |
| Windows 桌面版 | `_internal/pwa` | `deploy-package/windows/build-windows.ps1` 的 `--add-data ...;pwa` |

三份 `freezer-mobile.html`（`deploy-package/`、`deploy-package/docker/`、`deploy-package/windows/source/`）都通过**相对路径** `./pwa/…` 引用这里的资源，因此部署在子路径（如 `https://host/freezer/`）也不会失效。

## 1. 文件

| 文件 | 作用 |
| --- | --- |
| `manifest.webmanifest` | `start_url: ../freezer-mobile.html`、`scope: ../`、`display: standalone`、主题/背景 `#0B2340`、192/512/maskable/apple-touch/SVG 图标 |
| `sw.js` | 静态壳缓存、版本化更新、离线导航回退；**不碰任何业务数据** |
| `pwa.js` | 注册、安装、更新、在线状态；暴露 `window.FreezerPWA` |
| `offline-store.js` | 按 `origin + username` 隔离的 IndexedDB 快照/草稿；暴露 `window.FreezerOfflineStore` |
| `offline.html` | 无缓存时的中文离线页，不显示任何业务数据 |
| `icons/` | `icon-192.png`、`icon-512.png`、`icon-512-maskable.png`、`apple-touch-icon.png`、`icon.svg` |

图标与安卓启动图标同源：由 `deploy-package/tools/generate_pwa_icons.py` 从 `windows/vendor/Freezer-icon-source.png` 生成（any 0.86 圆角 / maskable 0.70 满幅，`icon.svg` 内嵌 192 位图），重新生成后需要重跑同步脚本。

## 2. Service Worker 作用域头（三份后端已内置）

`sw.js` 位于 `/pwa/`，默认最大作用域就是 `/pwa/`。要让 Service Worker 接管
`/freezer-mobile.html` 的导航回退，静态服务器必须在 `GET /pwa/sw.js` 的响应里加：

```
Service-Worker-Allowed: /
```

`pwa.js` 会先按 `./` 注册，遇到 `SecurityError` 自动退到 `./pwa/`：

- **有该响应头**：scope = 应用根目录，离线冷启动可回退到缓存的 `freezer-mobile.html`，这正是完整 PWA 行为。
- **没有该响应头**：scope = `/pwa/`，Service Worker 仍会安装、预缓存并可在 `/pwa/` 下工作，但导航请求不受控，"断网冷启动"只能拿到 `offline.html`。功能降级，不会白屏。

三份后端（`deploy-package/freezer_app.py`、`deploy-package/docker/freezer_app.py`、`deploy-package/windows/source/freezer_app.py`）的 `QuietStaticHandler` 已统一为 `/pwa/sw.js` 添加该响应头和 `Cache-Control: no-cache`；`tests/test_pwa_static_serving.py` 会硬断言这一行为。

## 3. Service Worker 策略

- **只缓存同源静态资源**（`CACHEABLE_EXTENSIONS` 白名单 + `DENY_PATH_PATTERNS` 黑名单双重过滤）。
- **绝不缓存** `/api/`、带 `Authorization` 头的请求、附件、备份、导出、登录响应；这些请求连 `fetch` 事件都不拦截，网络响应原样返回。
- 静态资源 **cache-first**；HTML 导航 **network-first**，失败回退缓存壳，再回退 `offline.html`。
- **不预缓存** 约 135MB 的翻译模型（`.onnx`/`.wasm`/`i18n/`）。
- 新版本安装后**等待**，只有页面 `postMessage({type:'SKIP_WAITING'})` 才激活；`activate` 时按 `freezer-static-<version>` 前缀清理旧版本。
- 不合成任何 JSON/业务响应。

## 4. `window.FreezerPWA`

```js
FreezerPWA.install()                  // Promise<{ok, reason}>，用户点击时调用
FreezerPWA.canInstall                 // bool（实时）
FreezerPWA.isStandalone / isInstalled // bool
FreezerPWA.updateAvailable            // bool
FreezerPWA.requestUpdateActivation()  // Promise<{ok, reason}>，有未保存内容时返回 {ok:false, reason:'deferred'}
FreezerPWA.allowUpdate()              // 立即 postMessage SKIP_WAITING
FreezerPWA.shouldDeferUpdate(cb?)     // 默认检查 _formDirty / serverSaveInFlight / serverPendingSaveCount
FreezerPWA.isOnline() / requestSync() / offlineStore()
FreezerPWA.subscribe(fn)              // 返回取消订阅函数
FreezerPWA.state() / scope() / attempts()
```

事件（`window` 上的 `CustomEvent`）：`SYNC_REQUESTED`、`ONLINE_STATUS_CHANGED`、`freezer:pwa-installable`、`freezer:pwa-install-result`、`freezer:pwa-update-available`、`freezer:pwa-update-activated`、`freezer:pwa-controller-change`。

`controllerchange` 只发事件，**不刷新页面**：主页面自己决定何时刷新（例如先保存再刷新）。

## 5. `window.FreezerOfflineStore`

```js
await FreezerOfflineStore.saveSessionMeta({username}, {displayName})   // 仅恢复引用，绝不存凭据
await FreezerOfflineStore.loadSessionMeta()                            // 无参：本机上次账号提示，needsReauth:true
await FreezerOfflineStore.loadSessionMeta({username})                  // 带参：该账号元数据
await FreezerOfflineStore.saveSnapshot({username}, {folders, boxes, vialUpdatedAt, manifestRevision, indexHash, user})
await FreezerOfflineStore.loadSnapshot({username})                     // {ok, snapshot|null}
await FreezerOfflineStore.saveDraft({username}, {boxId, pos, payload, baseVersion})
await FreezerOfflineStore.listDrafts({username}, {boxId?})             // {ok, drafts:[...]}
await FreezerOfflineStore.deleteDraft({username}, {boxId, pos})
await FreezerOfflineStore.clearAccount({username})                     // 快照+草稿+元数据+恢复引用
FreezerOfflineStore.getSchemaVersion()   // 1
FreezerOfflineStore.isSupported()
```

全部 Promise API，失败返回 `{ok:false, error:'<code>', message}`，不会抛出。账号键为 `origin + "\x1f" + 小写用户名`，数据库名由该键哈希派生，记录内再校验 `accountKey`，读取不匹配直接报 `account_mismatch`，不会把别人的数据返回。

**安全边界（必须如实告知用户）**：浏览器 JS 无法等同 Android Keystore / iOS Keychain。任何同源脚本都能读取这些 IndexedDB 数据，因此这是"设备上的服务端已过滤数据"的隔离与正确性保证，不是密码学隔离。请依赖设备锁、HTTPS、较短会话 TTL，并在退出登录时调用 `clearAccount()`。会话恢复仍必须由应用向服务器重新认证。

## 6. 主页面挂钩（已接入 `freezer-mobile.html`）

`freezer-mobile.html` 头部（在业务脚本之前）：

```html
<link rel="manifest" href="./pwa/manifest.webmanifest" />
<meta name="theme-color" content="#0B2340" />
<link rel="apple-touch-icon" href="./pwa/icons/apple-touch-icon.png" />
<script src="./pwa/pwa.js" defer></script>
<script src="./pwa/offline-store.js" defer></script>
```

登录成功后（`submitServerLogin()` / 会话恢复成功处）：

```js
await FreezerOfflineStore.saveSessionMeta({ username: serverUser.username }, { displayName: serverUser.displayName });
```

bootstrap 成功后（`applyRemoteBootstrapData()` / `serverBootstrap()` 拿到数据处）：

```js
await FreezerOfflineStore.saveSnapshot({ username: serverUser.username }, {
  folders: db.folders, boxes: db.boxes, vialUpdatedAt: db.vialUpdatedAt,
  manifestRevision: serverRemoteVersion.manifestRevision,
  indexHash: serverRemoteVersion.indexHash,
  user: { username: serverUser.username, displayName: serverUser.displayName, role: serverUser.role, permissions: serverPermissions }
});
```

样本编辑提交失败或未保存时（`_formDirty` 相关路径）：

```js
await FreezerOfflineStore.saveDraft({ username: serverUser.username }, {
  boxId: currentBoxId, pos, payload: sampleRecord,
  baseVersion: serverRemoteVersion.manifestRevision
});
```

退出登录（`serverLogout()`）里：

```js
await FreezerOfflineStore.clearAccount({ username: serverUser.username });
```

更新按钮：

```js
document.getElementById('btn-update').onclick = async () => {
  const result = await FreezerPWA.requestUpdateActivation();
  if (!result.ok && result.reason === 'deferred') showToast('保存后即可更新');
};
```

`controllerchange` 到达后由页面自行决定刷新时机：

```js
window.addEventListener('freezer:pwa-controller-change', () => {
  if (!FreezerPWA.shouldDeferUpdate()) location.reload();
});
```

## 7. 测试

```bash
python tests/test_pwa_assets.py     # 静态：存在性/图标尺寸/manifest/JS 语法/SW 策略/接线
node   tests/test_pwa_offline.cjs   # 真浏览器：SW 接管、API 不入缓存、账号隔离、离线回退
```

`test_pwa_offline.cjs` 会跳过（exit 0）当本机没有 Chromium/Playwright 时；它只连 127.0.0.1 上自己起的临时静态服务器，用临时 Chromium profile，不触碰项目真实服务或数据。
