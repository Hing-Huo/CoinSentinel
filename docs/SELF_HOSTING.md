# 自建中继部署

## 最小参考中继

要求：Node.js 22+（建议当前 LTS）；正式使用请放在 HTTPS 反向代理之后（App 只接受 HTTPS 中继）。

```bash
cd relay
CS_TOKEN="$(openssl rand -hex 16)" PORT=9000 HOST=127.0.0.1 node server.js
```

或使用 Docker：

```bash
cd deploy
cp .env.example .env
# 在 .env 中填写 CS_TOKEN（例如使用 openssl rand -hex 16 生成的随机值；留空时会以无 token 模式启动）
docker compose up -d --build
```

Caddy 示例见 `deploy/Caddyfile.example`。Docker 部署以只读根文件系统运行，不持久化数据，并限制内存与 PID。`.env.example` 已按反代场景将 `TRUST_PROXY` 设为 1；直连部署请改回 0。

## 在 App 中配置

设置 → 数据源 → 中继地址，填入：

```text
https://你的域名/<CS_TOKEN>
```

点击“测试连接”，App 会请求 `GET <base>/fapi/v1/ping`。留空表示不使用中继（核心功能直连）。

## 能力范围

参考中继支持：

- 行情 REST / WS 转发
- `/fapi/batch` 批量行情
- `/emotion` 恐慌指数
- `/scan` 背离雷达榜单（只读公开数据，内存缓存）
- `/__capabilities` 能力发现

不包含：历史基准 `/history/baseline`。该页面在参考中继下会显示不可用；如需此能力，请按 `docs/RELAY_API.md` 扩展自己的中继。

## 环境变量

- `CS_TOKEN`：中继路径前缀 token，留空表示不启用前缀校验。
- `HOST` / `PORT`：监听地址与端口，默认 `127.0.0.1:9000`，建议只监听本机并由反向代理终止 TLS。
- `RATE_PER_MIN`：每个来源 IP 每分钟请求上限，默认 120。
- `UPSTREAM_TIMEOUT_MS`：上游请求超时，默认 8000 毫秒。
- `TRUST_PROXY=1`：**仅**在 Caddy/Nginx 等反向代理之后开启。只有 socket 对端是内网/回环地址或位于 `TRUSTED_PROXY_IPS` 时才采信单个合法的 `X-Real-IP`，伪造/逗号拼接头会被忽略；直连公网时保持 0。
- `TRUSTED_PROXY_IPS`：可选，显式允许传入 `X-Real-IP` 的代理 IP（逗号分隔）。代理在公网地址时必须填写；未设置时只信任内网/回环对端。
- `MAX_UPSTREAM_BYTES` / `MAX_INFLIGHT_UPSTREAM`：上游响应体上限（默认 1 MiB）与全局在途上游请求上限（默认 32）；超限分别返回 502/503，防止少量大响应拖垮中继。
- `ALLOWED_WS_ORIGINS`：可选，逗号分隔的浏览器 `Origin` 白名单；留空时拒绝所有带 `Origin` 的 WebSocket 升级（原生 App 不发送 `Origin`，不受影响），避免任意网页跨站占用连接额度。
- `REQUEST_TIMEOUT_MS` / `HEADERS_TIMEOUT_MS` / `KEEP_ALIVE_TIMEOUT_MS` / `MAX_CONNECTIONS`：服务器超时与连接限制。
- `MAX_WS_CONNECTIONS` / `MAX_WS_PER_IP`：WebSocket 连接总数与单 IP 并发上限。
- `CS_SCAN_MAX_SYMBOLS`：背离扫描每轮最多实际扫描的永续合约数（1–400，默认 150），用于保护币安公开接口配额。

## 安全建议

- 只监听 `127.0.0.1`，由反向代理终止 TLS；Caddy 中设置 `header_up X-Real-IP {remote_host}` 覆盖请求头，relay 侧设置 `TRUST_PROXY=1`。
- 使用随机长 token，不要把 `.env` 提交到 Git；令牌一经写入公开渠道，应视为已暴露并轮换。
- 设置合理的 `RATE_PER_MIN`，监控异常流量与 429。
- 不要在同一域名/进程上混布私有服务。
- 修改中继后可在 `relay/` 下运行 `npm test` 验证安全与转发行为。
