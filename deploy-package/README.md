# Freezer Deployment

Freezer 是一个实验室样本冻存管理应用：一套 Web 前端 + Python 服务端，支持浏览器、iPad、手机与 Android 客户端访问。

Architecture: `Browser / Agent → Reverse Proxy (HTTPS) → Freezer :8362 → Filesystem`

本目录是服务器端源码与部署脚本。Windows 桌面封装（WebView2、系统托盘、安装包）不在本开源仓库内。

## 目录说明

- `docker/`：自包含的 Docker 构建上下文（服务端源码、`i18n/`、`pwa/`、`mobile/` 等），`Dockerfile` 与 `docker-compose.yml` 从这里构建。
- 顶层：同一份服务器版源码（`freezer_app.py`、`freezer_web_server.py` 等），便于不使用 Docker 时直接运行。
- `pwa/`、`mobile/`、`i18n/`：PWA、移动端工作区与多语言/本地翻译资源。
- `relay-server/`：可选的基于 frp 的服务器中转部署文件。
- 仓库根目录的 `android-app/` 是 Android 原生客户端源码。

Docker Compose 从 `docker/` 构建服务器版。也可以在本目录执行顶层 `docker-compose.yml`，它会指向同一套服务器源码。

## 库存源与兼容边界

- 库存只有一个权威来源：Docker/NAS 的挂载目录或 Windows 本机数据目录，统一由 `MountedFsStorage` 读写。
- 远程客户端通过 Freezer HTTP API 访问同一主机；Cloudflare Tunnel 和服务器中转只转发该服务，不提供第二套库存。
- 旧响应字段 `webdavReady` 只在响应序列化边界作为中性 `storageReady` 的别名，不能据它选择远程存储后端。
- `%LOCALAPPDATA%\FreezerWebDAV` 等历史数据根名保留，避免已安装用户的原库失联；不改默认数据定位。
- 历史 `backupLogs` 结构保持可读，不迁移或重建真实库存；旧备份也不会自动复制成新库。

## 移动端 Web（`mobile/`）

`mobile/` 是 iPhone 和 Android 共用的移动工作区。它与桌面工作区使用同一套 REST 接口和账号体系。

- 桌面浏览器和 iPad 打开 `/freezer-mobile.html`。
- iPhone Safari 和 Android Chrome 打开 `/mobile/`。经 HTTPS 反向代理访问时使用同一域名。
- 功能、接口约定与已知边界见 `mobile/README.md`。
- Docker 构建脚本打包 `mobile/` 的公开文件。`tools/sync_mobile_assets.py` 负责
  把 `mobile/` 镜像到 `docker/mobile/`（构建上下文要求）。
- 需要 Android APK 时，直接构建仓库根目录的 `android-app/`（Android 原生客户端，服务端零改动）。

## Windows 桌面封装

Windows 独立安装包（WebView2、系统托盘、内置 Cloudflare Tunnel）未包含在本仓库中。Windows 上可用 Docker Desktop 运行服务器版，或直接以 Python 运行 `docker/` 中的服务端后用浏览器访问。

---

## Docker 快速开始

```bash
cd deploy-package
cp .env.example .env
# 编辑 .env，至少把 FREEZER_PASSWORD_PLAIN 改成强密码
docker compose up -d --build
```

启动后访问：

- 桌面 / iPad：`http://<主机地址>:8362/freezer-mobile.html`
- 手机：`http://<主机地址>:8362/mobile/`
- 健康检查：`http://<主机地址>:8362/api/health`

数据保存在 `freezer-data` 卷的 `/app/data`。`docker compose down` 不会删除数据；只有显式删除卷才会清除。

---

## NAS / Docker 一键部署（推荐）

NAS 系统只需一条命令拉取镜像并启动，无需本地构建。

### 方式 A：从 GitHub Container Registry 拉取

先把代码推到你自己的 GitHub 仓库，GitHub Actions 会自动构建镜像并推送到 ghcr.io。

```bash
# 1. 在 NAS 上创建目录
mkdir -p /volume1/docker/freezer

# 2. 下载 compose 文件（编辑 registry 地址为你自己的）
curl -o /volume1/docker/freezer/docker-compose.yml \
  https://raw.githubusercontent.com/YOUR_USER/YOUR_REPO/main/deploy-package/docker-compose.nas.yml

# 3. 编辑镜像地址和密码
vi /volume1/docker/freezer/docker-compose.yml

# 4. 启动（自动从 ghcr.io 拉取）
cd /volume1/docker/freezer && docker compose up -d
```

### 方式 B：从其他 Registry 拉取

如果镜像在 Docker Hub 或其他私有 registry：

```bash
# 在任何有 Docker 的机器上构建并推送
bash deploy-package/docker-build-push.sh ghcr.io/myusername

# 然后在 NAS 上拉取
docker pull ghcr.io/myusername/freezer-server:latest
docker run -d --restart unless-stopped \
  -p 80:80 \
  -v freezer-data:/app/data \
  -e FREEZER_USERNAME=admin \
  -e FREEZER_PASSWORD_PLAIN=change-me \
  ghcr.io/myusername/freezer-server:latest
```

### docker-compose.nas.yml 说明

```yaml
services:
  freezer:
    image: ghcr.io/your-username/freezer-server:latest  # 改这里
    container_name: freezer
    restart: unless-stopped
    ports:
      - "80:80"       # NAS 端口 → 容器 80 端口
    volumes:
      - freezer-data:/app/data
    environment:
      - FREEZER_USERNAME=admin
      - FREEZER_PASSWORD_PLAIN=change-me  # 改这里
```

> **密码**：容器启动时自动将 `FREEZER_PASSWORD_PLAIN` 转为 SHA-256 写入 users.json。

---

## 传统 Linux 部署

服务器源码位于 `docker/`。传统 Linux 脚本会从该目录读取服务文件。

```bash
# 复制文件到服务器后执行
FREEZER_PASSWORD_PLAIN='change-me' sudo -E bash deploy.sh your-domain.com
```

### 前提

- Linux 服务器 (Ubuntu 22.04+ / Debian 12+)
- Python 3.10+
- 域名已配 Cloudflare

### Cloudflare DNS

| 设置 | 值 |
|------|-----|
| 记录类型 | AAAA |
| 名称 | 你的域名 |
| IPv6 地址 | 服务器 IPv6 |
| 代理状态 | 已代理（橙色云） |
| SSL/TLS | 完全（严格） |

### 内置 MCP

Freezer 主程序已经内置 MCP，不需要第二个容器、额外端口或独立 MCP 密钥服务。MCP Token 只绑定创建它的用户；管理员开启 `userCanEditSamples` 后，该用户已有的 Token 会自动获得样本写入能力，权限关闭后也会立即恢复为只读。

- MCP 地址：`http://服务器地址:8362/api/mcp`
- 先登录 Freezer，在工具栏的 MCP 卡片中填写客户端名称并生成 Token。
- Token 只在创建时显示一次；服务器只保存 SHA-256 哈希。Token 的数据可见范围绑定到创建它的用户。
- Cloudflare Tunnel 只需转发主程序：

```yaml
ingress:
  - hostname: freezer.example.com
    service: http://127.0.0.1:8362
  - service: http_status:404
```

将 MCP 客户端配置为 `https://freezer.example.com/api/mcp`，并使用请求头 `Authorization: Bearer <MCP_TOKEN>`。

MCP 提供库存查询、样本搜索、库存变化统计和日志查询等读取工具，以及 `freezer_update_sample` 和 `freezer_clear_sample` 写入工具。写入每次都检查 `userCanEditSamples` 权限和目标数据可见性；普通用户只能看到和修改公共数据及自己的私人数据。MCP 不提供附件内容读写。

### 外网访问

Freezer 只监听本机或容器端口（默认 `8362`），推荐放在 HTTPS 反向代理或 Cloudflare Tunnel 之后，外网网页与 `/api/mcp` 仍由 Freezer 自己完成登录、Token 和权限校验。

`relay-server/` 提供可选的服务器中转方案，包括一次性配对码管理页面、`relay-admin` 和 `frps` 的 Docker Compose 配置。

---

## GitHub Actions 自动构建

1. 把代码推送到 GitHub 仓库
2. GitHub Actions 自动构建 Docker 镜像并推送到 `ghcr.io/<你的用户名>/<仓库名>`
3. 每次推送 `main` 分支或打 `v*` 标签时自动更新

手动触发构建：GitHub → Actions → Build & Publish Docker Image → Run workflow

---

## 环境变量

| 变量 | 说明 | 默认值 |
|------|------|--------|
| `LOG_LEVEL` | 日志级别 | INFO |
| `FREEZER_USERNAME` | 用户名 | admin |
| `FREEZER_PASSWORD_PLAIN` | 明文密码（自动哈希） | - |
| `FREEZER_MINI_USERS_JSON` | 完整用户 JSON（优先于 USERNAME） | - |

MCP Token 不通过环境变量配置，也不复用浏览器登录 Token。Token 的元数据保存在 `/app/data/mcp_tokens.json`，会随现有 `freezer-data:/app/data` volume 持久化。

## 常用命令（Docker）

```bash
# 查看日志
docker logs -f freezer

# 重启
docker compose restart

# 备份数据
docker run --rm -v freezer-data:/data -v $(pwd):/backup alpine \
  tar czf /backup/freezer-backup-$(date +%Y%m%d).tar.gz -C /data .
```

## 数据库定时备份

内置定时数据库备份功能，admin 可在工具栏配置：

- **默认备份目录**：`/app/data/database-backups`
- **Docker volume** `freezer-data:/app/data` 下会持久保存
- **Docker/服务器版**：默认只能浏览和选择 `/app/data`。如需外置备份目录，必须同时把目录 bind mount 到容器，并通过 `FREEZER_BACKUP_ROOTS` 显式声明允许的容器路径，例如：
  ```yaml
  services:
    freezer:
      environment:
        - FREEZER_BACKUP_ROOTS=/backup
      volumes:
        - freezer-data:/app/data
        - D:/FreezerBackup:/backup
  ```
  Linux/NAS 可将最后一行改为 `- /volume1/docker/freezer/backup:/backup`。随后管理员在目录选择器根目录进入 `/backup`，可以继续选择其已有子目录。
- **统一操作**：立即备份、定时备份、备份列表、下载、删除都使用当前已保存的目录。
- **目录检查**：保存设置和执行备份都会检查目录存在、确实为文件夹且当前进程可写；检查失败会返回明确错误，不会自动创建外部目录或静默回退到 `database-backups`。
- 删除容器/镜像不会删除备份文件
- 删除 volume 或 NAS data 目录会删除备份
- 备份内容为一体化 JSON（含账号、文件夹、容器、日志），不含明文密码

## 手机访问、安装与离线只读

桌面和 iPad 使用同一个工作区，iPad 竖屏可通过工具栏打开目录抽屉。窗口进一步缩窄时会在原 URL 内调整布局。手机入口使用适配触控的单栏工作区。

### 访问

- iPhone 和 Android 浏览器打开 `/mobile/`，iPad 打开 `/freezer-mobile.html`。
- 同一局域网需允许该端口；跨公网请放在 HTTPS 反向代理之后。
- 反向代理只需转发，不要额外缓存 HTML 或 `/api/`；`/pwa/` 下的静态资源可缓存。

### 安装到主屏幕（PWA）

安装与“记住密码/自动登录”都要求**安全上下文**：HTTPS，或 `localhost` / `127.0.0.1`。

- Android Chrome：右上角菜单 → “安装应用”/“添加到主屏幕”。页面内“用户 → 安装到主屏幕”也会在浏览器允许时直接发起安装。
- iOS Safari：分享 → “添加到主屏幕”。iOS 不支持 `beforeinstallprompt`，页面会给出菜单指引。
- 安装后以 `standalone` 启动，使用同一登录页、图标与安全区；不使用独立账号体系。
- 不支持安装的环境（HTTP 或旧浏览器）仍可正常使用响应式网页，页面不会伪称“已安装”。

### 离线只读

- 联网登录成功后，页面会把**服务端已按当前账号过滤**的数据写入本机 IndexedDB 快照（按 `origin + 用户名` 隔离）。
- 断网后打开登录页，会显示“离线只读查看本机缓存”；点击后进入只读工作台，顶部始终标注“离线只读 · 同步于 …”。
- 离线可以浏览冰箱、文件树、已缓存容器、样本详情与本地搜索；**所有写操作被禁用**，没有离线写队列，也不会在恢复网络后自动覆盖服务器。
- 未保存的样本编辑会存为本机草稿（按账号/容器/孔位），再次打开该孔位时提示恢复。
- 退出登录会清除该账号的快照、草稿与恢复提示；共享设备可在“用户 → 清除本机数据”手动清除。
- 安全边界：浏览器 IndexedDB 不等同 Android Keystore / iOS Keychain，同源脚本可以读取。请依赖设备锁、HTTPS 与较短的会话有效期。

### 更新与缓存

- 桌面与 iPad 共用桌面 Service Worker，它会等待当前编辑和保存结束后更新。手机入口使用自己的 Service Worker 和缓存；重新打开手机入口会加载更新后的资源。
- 想强制更新：关闭所有已安装窗口后重新打开，或在浏览器站点设置中清除该站点数据。
- `/api/`、登录响应、附件、备份导出**从不进入 Cache Storage**；断网时接口直接失败，由页面提示，不会返回伪造数据。

### 排查

| 现象 | 检查 |
| --- | --- |
| 手机仍是桌面布局 | 检查当前地址是否以 `/mobile/` 结尾 |
| 登录页样式异常 | 确认 `desktop-login-cryostorage.jpg` 与 `pwa/icons/` 可访问（同目录相对路径） |
| 无法安装 | 是否 HTTPS/localhost；是否已安装过；浏览器是否支持 PWA |
| 断网冷启动白屏 | 手机检查 `/mobile/sw.js` 与 `/mobile/` 作用域。iPad 检查 `/pwa/sw.js` 与 `Service-Worker-Allowed: /` |
| 更新不生效 | DevTools → Application → Service Workers 查看 waiting 状态；确认没有未保存表单阻塞 |
| 离线没有数据 | 是否在**同一浏览器、同一账号**下联网登录过；清除站点数据会删除快照 |
| 子路径部署（如 `/freezer/`） | 整个目录（HTML、`pwa/`、`i18n/`、图片）一起部署，资源均为相对路径 |
