# Freezer 服务器中转

这个目录提供可选的服务器中转端。`relay-admin` 只保存设备、配对码哈希和撤销状态；`frps` 只负责转发，不读取 Freezer 文件或样本数据。

## 部署

1. 修改 `docker-compose.yml` 中的 `RELAY_ADMIN_TOKEN`、`RELAY_BASE_DOMAIN`、`RELAY_FRP_SERVER_ADDR` 和 `RELAY_FRP_AUTH_TOKEN`。两处 `RELAY_FRP_AUTH_TOKEN` 必须相同。
2. 将 `RELAY_BASE_DOMAIN` 下的通配符域名解析到服务器，并让反向代理将 `*.device.example.com` 转发到 `http://127.0.0.1:8080`。例如 `device-abc.device.example.com` 会进入对应的 frpc HTTP 虚拟主机。
3. 启动 `docker compose up -d --build`。
4. 打开 `http://服务器地址:8081/`，输入管理员 Token，生成一次性配对码。

管理员页面：`/`

配对接口：`POST /api/pair`

健康检查：`GET /api/health`

## Freezer 端

在 Windows Freezer 工具栏选择“服务器中转”，填写 relay 管理地址、一次性配对码和公网地址。Freezer 会内置启动 `frpc.exe`，本地仍只监听 `127.0.0.1:8362`。

服务器中转不会替代 Freezer 的认证。外网网页和 `/api/mcp` 请求到达桌面后，仍必须通过 Freezer 登录或 MCP Token 校验。
