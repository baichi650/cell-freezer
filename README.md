# Freezer

Freezer 是一个面向实验室的样本冻存管理应用：用冻存架、冻存盒和孔位来记录样本位置，支持多用户、权限与可见性控制、变更日志、数据备份和 MCP 工具接入。

它采用一套共享的 Web 前端与一个 Python 服务端，同一份数据可供桌面浏览器、iPad、手机（PWA）以及 Android 原生客户端访问。

## 功能概览

- **样本与库存管理**：冻存架、冻存盒、孔位、样本信息、搜索、批量操作与操作日志。
- **多用户与权限**：账号登录、角色权限、公共/私人数据可见性隔离、会话管理。
- **多端访问**：
  - 桌面浏览器 / iPad：`/freezer-mobile.html`
  - 手机（iPhone / Android 浏览器、PWA）：`/mobile/`
  - Android 原生客户端：`android-app/`（Kotlin + Compose）
- **PWA 与离线只读**：可安装到主屏幕，联网时缓存当前账号可见数据的只读快照。
- **中英文界面**：`i18n/` 提供界面文案与本地自动翻译资源（ONNX 模型随镜像打包，不依赖外部服务）。
- **备份与恢复**：数据库定时备份、导出/导入、夸克网盘备份上传与扫码登录（可选）。
- **内置 MCP**：`/api/mcp` 提供只读查询及受权限约束的写入工具，Token 与用户绑定。
- **自托管**：数据保存在服务器自己的文件系统/数据卷中，不依赖外部数据库或云服务。

## 仓库结构

```text
.
├── deploy-package/        # 服务器端源码、Docker 构建与部署脚本
│   ├── docker/            # 自包含的 Docker 构建上下文
│   ├── pwa/               # 桌面 / iPad 使用的 PWA 资源
│   ├── mobile/            # 手机端 Web 工作区（/mobile/）
│   ├── i18n/              # 中英文文案与本地翻译资源
│   ├── relay-server/      # 可选的 frp 服务器中转
│   └── tools/             # 资源同步与维护脚本
├── android-app/           # Android 原生客户端（Kotlin + Compose）
├── skills/
│   └── template-import/   # 「样本登记模板导入」技能：规程、校验规则与 xlsx 辅助脚本
├── tests/                 # 服务端、前端与浏览器回归测试
├── docs/                  # 设计与实现说明文档
├── AGENTS.md              # 项目开发约定
├── LICENSE                # PolyForm Noncommercial 1.0.0
└── THIRD_PARTY_NOTICES.md # 第三方组件许可说明
```

## 技能（Skills）

`skills/template-import/` 是配合「样本登记模板」使用的可选技能包，面向把纸质盘点或散装清单批量录入 Freezer 的场景：覆盖细胞、病毒、引物、质粒、细菌、抗体六类专用表与 `Samples` 混合表，包含字段名映射、位置格式校验、示例行清理、去内毒素标记以及「底稿 + 订正件」两版同步流程。技能由 `SKILL.md`、`references/` 规则文档和只依赖 Python 标准库的 `scripts/` 辅助脚本组成，不随服务器运行，也不包含任何真实样本或个人信息。

辅助脚本的默认列位对应 Freezer 下载的登记模板；若模板字段调整，请先按字段名核对再使用。

## 快速开始（Docker）

推荐使用 Docker 运行服务器端：

```bash
cd deploy-package
cp .env.example .env
# 编辑 .env，至少把 FREEZER_PASSWORD_PLAIN 改为强密码
docker compose up -d --build
```

启动后访问：

- 桌面 / iPad：`http://<主机地址>:8362/freezer-mobile.html`
- 手机：`http://<主机地址>:8362/mobile/`
- 健康检查：`http://<主机地址>:8362/api/health`

登录用户名默认为 `admin`，password为 `.env` 中设置的 `FREEZER_PASSWORD_PLAIN`。首次登录后请立即修改 password。

数据保存在 Docker 卷 `freezer-data` 的 `/app/data` 中。`docker compose down` 不会删除数据；只有显式删除该卷才会清除数据。生产环境请放在 HTTPS 反向代理之后，并定期备份数据卷。

更多部署方式（NAS、传统 Linux/systemd、外网访问、备份目录挂载）见 [`deploy-package/README.md`](deploy-package/README.md)。

## 不使用 Docker 运行

服务端只依赖 Python 3.10+ 标准库即可启动核心功能；夸克网盘扫码登录、本地翻译等可选功能分别依赖 `playwright`、`onnxruntime` 与 `tokenizers`（见 `deploy-package/Dockerfile`）。

在 `deploy-package/` 中准备 `users.json` 与 `server_config.json` 后运行 `freezer_web_server.py`。最简单的做法是参考 Docker 入口脚本 `deploy-package/entrypoint.sh` 生成配置，或直接使用 Docker。

## Android 客户端

`android-app/` 是独立的 Android 原生客户端，通过 Freezer HTTP API 访问服务器。构建需要 JDK 21 与 Android SDK（Platform 35、Build-Tools 35.0.0）：

```powershell
cd android-app
.\gradlew.bat :app:assembleDebug
```

详细环境准备、签名和测试方法见 [`android-app/README.md`](android-app/README.md)。

## 测试

仓库自带服务端、前端逻辑、静态资源契约与浏览器回归测试。测试会自行启动临时服务与临时数据目录，不会触碰真实数据；缺少 Chromium 或 Playwright 的浏览器测试会自动跳过。

```bash
python tests/run_all.py
```

也可以单独运行某个测试，例如：

```bash
python tests/test_fs_storage_backend.py
node tests/test_mobile_connectivity.cjs
```

Android 部分：

```powershell
cd android-app
.\gradlew.bat :app:testDebugUnitTest
python -m pytest tests\contract\test_server_contract.py -q
```

## 安全说明

- 仓库不包含任何真实用户数据、账号密码哈希、服务器配置、部署产生的安装包或签名密钥。
- 请勿提交 `.env`、`users.json`、`server_config.json`、`keystore.properties` 或任何私钥文件；`.gitignore` 已默认排除这些路径。
- 服务器应部署在 HTTPS 反向代理之后；公网暴露前请设置强 password、定期备份并限制管理权限。
- 如果发现安全问题，请不要在公开 Issue 中披露可利用细节，先通过仓库维护者私下联系。

## 许可证

本项目代码以 **PolyForm Noncommercial 1.0.0** 许可证发布（source-available，非 OSI 开源许可证）：允许为非商业目的使用、修改和分发，禁止商业目的使用；商业用途需获得版权人授权。详见 [`LICENSE`](LICENSE)。

仓库中包含的第三方组件（如 SheetJS、ONNX Runtime、Transformers.js 以及随包分发的翻译模型）适用各自的许可证，详见 [`THIRD_PARTY_NOTICES.md`](THIRD_PARTY_NOTICES.md) 及 `deploy-package/docker/i18n/mt/vendor/` 下的许可文件。
