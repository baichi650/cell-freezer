# 夸克网盘备份上传

把冻存系统的数据库备份自动/手动传到夸克网盘。实现在 `quark_drive.py`，
移植自 `tcia-monitor-v2.5.2/server/quark_push.py` 的上传链路（保留其全部
真实事故修复），裁掉了与 TCIA 数据集强绑定的批处理/台账逻辑。

## 为什么登录要在本机做

容器镜像是 `python:3.12-slim`，里面**既没有 node 也没有带界面的浏览器**，
而夸克扫码登录必须有真实浏览器。所以分工是：

- **容器**：只负责上传（纯 Python 标准库 `urllib`，无第三方依赖）
- **你的电脑**：跑 `tools/quark_qr_helper.js` 打开浏览器扫码，拿到 Cookie 后
  通过一次性 ticket 回传给容器

助手脚本**不需要管理员密码** —— 一次性 ticket 本身就是凭证，10 分钟过期、
单次使用。

## 一次性准备

```powershell
# 1. 在你本机准备 playwright（只需一次）
npm i playwright
npx playwright install chromium
```

如果本机已装 Chrome/Edge，也可以不装 chromium，运行时用 `--browser` 指定。

## 使用流程

1. 打开冻存系统 → 顶部「打开工具栏」→ **备份** 标签页 → **网盘备份（夸克）** 卡片
2. 点「扫码登录」→ 卡片里出现一条命令，点「复制命令」
3. 到本机终端粘贴运行（命令形如）：

   ```powershell
   node tools/quark_qr_helper.js --host http://127.0.0.1:8362 --ticket <一次性票据>
   ```

4. 弹出的浏览器窗口里用**夸克 App 扫码**（若窗口里有「确认登录」按钮，点它更快）
5. 登录成功后 Cookie 自动回传，卡片状态会自己变成「已登录（4/4 字段）」
6. 点「校验」确认连接正常，会显示网盘昵称和容量

## 上传备份

- **手动**：在「上传备份」下拉框里选一份备份 → 点「上传到网盘」
- **自动**：勾选「备份成功后自动上传最新一份」，之后每次定时备份成功都会自动上传

上传进度在卡片里实时显示（百分比 + 已传/总量）。

## 可配置项

| 项 | 说明 |
|---|---|
| 网盘目录 | 云端根目录名，默认 `FreezerBackup`；上传的文件落在该目录下 |
| 自动上传 | 备份成功后自动传最新一份 |

## 接口

全部为管理员权限（`login-cookie` 用票据鉴权）：

| 方法 | 路径 | 用途 |
|---|---|---|
| GET | `/api/admin/quark/config` | 读配置（**不回传 Cookie**，只报字段数） |
| POST | `/api/admin/quark/config` | 保存 Cookie / 目录 / 自动上传开关 |
| POST | `/api/admin/quark/probe` | 校验 Cookie 并返回容量 |
| POST | `/api/admin/quark/upload` | 上传指定备份（异步，立即返回） |
| GET | `/api/admin/quark/status` | 查询上传进度 |
| POST | `/api/admin/quark/login-ticket` | 生成一次性登录票据 |
| GET | `/api/admin/quark/login-ticket` | 助手轮询票据状态 |
| POST | `/api/admin/quark/login-cookie` | 助手回传 Cookie（凭票据） |

## 安全设计

- Cookie 只存在容器内 `data/quark_drive_config.json`，**任何接口都不回传 Cookie**，
  前端只显示「已登录（4/4 字段）」。自动化测试里有专门的断言检查页面里不出现 Cookie 值。
- 登录票据一次性、10 分钟过期；助手不需要管理员密码。
- 上传完成后会**回查云端文件大小**与本地比对，不一致记为 `mismatch` 而不是成功。

## 保留的上游修复（都是真实事故定位出来的）

1. `find_child` 只以「本页没有返回条目」作为翻页终止条件 —— 夸克的 `file/sort`
   在 `_fetch_total=1` 下对部分账号返回空 metadata，旧写法 `page*size>=total`
   会让 `total=0` 从而第一页就 break，目标在第 101 项之后永远找不到，进而重复
   `mkdir` 同名目录，服务端报 `23008`，上传静默失败。
2. `mkdir` 必须带 `dir_init_lock: True`，否则并发首建同名目录报 `23008`。
3. 分片必须**串行**：先 `auth` 再 `PUT`，绝不并发（否则 `PartNotSequential`）。
4. OSS 签名里的 UA 必须与 `x-oss-user-agent` 逐字一致，时间用 RFC1123。
5. 秒传命中（`pre.finish === true`）时只需 `finish`，不传分片。

## 自检

```powershell
# 纯逻辑测试（无需网络）
docker exec freezer python /app/test_quark.py

# HTTP 契约测试（不会访问真实夸克服务）
docker exec freezer python /app/test_quark_http.py
```

预期：`24 passed, 0 failed` 与 `14 passed, 0 failed`。

## 排错

| 现象 | 处理 |
|---|---|
| 助手报 `NO_PLAYWRIGHT` | 在本机 `npm i playwright` |
| 助手报启动浏览器失败 | 加 `--browser "C:\Program Files\Google\Chrome\Application\chrome.exe"` |
| 卡片一直「未配置」 | 检查助手是否跑完（扫码超时是 300 秒），或重新点「扫码登录」生成新票据 |
| 上传报 401/Cookie 失效 | Cookie 过期了，重新扫码登录 |
| 上传报 `code=23008` | 云端同名目录正在处理中；本项目已用 `dir_init_lock` 规避，若仍出现请重试 |
| 上传很慢或失败 | 大文件按 20MiB 分片串行传，网络抖动会重试；可看卡片进度判断卡在哪 |
