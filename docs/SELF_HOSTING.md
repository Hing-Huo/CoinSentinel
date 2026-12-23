# 自建中继部署

## 最小参考中继

要求：Node.js 22+（建议当前 LTS）；正式使用请放在 HTTPS 反向代理之后（App 只接受 HTTPS 中继）。

```bash
cd relay
CS_TOKEN="$(openssl rand -hex 16)" ADMIN_TOKEN="$(openssl rand -hex 32)" \
  PORT=9000 HOST=127.0.0.1 node server.js
```

或使用 Docker：

```bash
cd deploy
cp .env.example .env
# 在 .env 中填写 CS_TOKEN、ADMIN_TOKEN（使用 openssl rand -hex 32 生成不同的随机值；留空则拒绝启动或管理接口禁用）
docker compose up -d --build
```

Caddy 示例见 `deploy/Caddyfile.example`。Docker 部署会把 `relay-data` 卷挂载到 `/app/data`，用于持久化公告与审计日志；容器只读运行，并限制内存/PID。`.env.example` 已按反代场景将 `TRUST_PROXY` 设为 1；直连部署请改回 0。

## 在 App 中配置

设置 → 数据源 → 中继地址，填入：

```text
https://你的域名/<CS_TOKEN>
```

点击“测试连接”，App 会请求 `GET <base>/fapi/v1/ping`。留空表示不使用中继（核心功能直连）。

## 能力范围

参考中继支持：

- 行情 REST / WS 转发
- `/emotion` 恐慌指数
- `/announcements` 服务器公告（公开只读）
- `/admin/announcements` 公告管理（需 `ADMIN_TOKEN`）
- `/__capabilities`

不包含：背离雷达 `/scan?period=2h`、历史基准 `/history/baseline`。这些页面在参考中继下会显示不可用；如需完整能力，请按 `RELAY_API.md` 扩展你的中继。

## 发布服务器公告

1. 生成一个与 `CS_TOKEN` 不同的管理 token（至少 32 字节随机值）：

```bash
openssl rand -hex 32
```

2. 启动中继时设置环境变量（放在 HTTPS 反向代理后时）：

```bash
CS_TOKEN="$(openssl rand -hex 16)" \
ADMIN_TOKEN="替换为上一步生成的随机值" \
TRUST_PROXY=1 \
ADMIN_ALLOW_IPS="203.0.113.10" \
ANNOUNCEMENTS_FILE="./data/announcements.json" \
AUDIT_LOG="./data/audit.log" \
HOST=127.0.0.1 PORT=9000 node server.js
```

变量说明：

- `ADMIN_TOKEN`：管理接口 token；留空则 `/admin/*` 全部返回 `503`。
- `ADMIN_ALLOW_IPS`：可选，逗号分隔的管理接口 IP 白名单，非白名单返回 `403`。
- `TRUST_PROXY=1`：**仅**在 Caddy/Nginx 等反向代理之后开启。只有 socket 对端是内网/回环地址或位于 `TRUSTED_PROXY_IPS` 时才采信单个合法的 `X-Real-IP`，伪造/逗号拼接头会被忽略；直连公网时保持 0。
- `TRUSTED_PROXY_IPS`：可选，显式允许传入 `X-Real-IP` 的代理 IP（逗号分隔）。代理在公网地址时必须填写；未设置时只信任内网/回环对端。
- `MAX_UPSTREAM_BYTES` / `MAX_INFLIGHT_UPSTREAM`：上游响应体上限（默认 1 MiB）与全局在途上游请求上限（默认 32）；超限分别返回 502/503，防止少量大响应拖垮中继。
- `ALLOWED_WS_ORIGINS`：可选，逗号分隔的浏览器 `Origin` 白名单；留空时拒绝所有带 `Origin` 的 WebSocket 升级（原生 App 不发送 `Origin`，不受影响），避免任意网页跨站占用连接额度。
- `ANNOUNCEMENTS_FILE`：公告持久化文件，默认 `relay/data/announcements.json`；原子写入，目录 `0700`、文件 `0600`。
- `AUDIT_LOG`：审计日志文件；未设置时写 stderr；不记录 token。
- `ADMIN_RATE_PER_MIN`（默认 30）、`ANNOUNCEMENTS_RATE_PER_MIN`（默认 120）：每 IP 每分钟限流。

3. 用 curl 发布/查看/删除公告（示例中的 `$BASE` 为 `https://你的域名/<CS_TOKEN>`，`$ADMIN_TOKEN` 为你的管理 token，勿写入脚本历史或仓库）：

```bash
# 发布公告（省略 id 由服务端生成；同 id 再次 POST 视为更新）
curl -sS -X POST "$BASE/admin/announcements" \
  -H "Authorization: Bearer $ADMIN_TOKEN" \
  -H "Content-Type: application/json" \
  -d '{"title":"维护通知","body":"今晚 23:00 进行中继维护，约 10 分钟。","severity":"info","expiresAt":0}'

# 带过期时间的警告（expiresAt 为毫秒时间戳，必须是未来时间；0 表示永不过期）
curl -sS -X POST "$BASE/admin/announcements" \
  -H "X-Admin-Token: $ADMIN_TOKEN" \
  -H "Content-Type: application/json" \
  -d "{\"id\":\"2026-12-23-001\",\"title\":\"风险提示\",\"body\":\"行情波动较大\",\"severity\":\"warning\",\"expiresAt\":$(( $(date +%s) * 1000 + 3600000 ))}"

# 管理列表（包含已过期项）
curl -sS "$BASE/admin/announcements" -H "Authorization: Bearer $ADMIN_TOKEN"

# 删除公告
curl -sS -X DELETE "$BASE/admin/announcements/2026-12-23-001" \
  -H "Authorization: Bearer $ADMIN_TOKEN"

# 公开读取（App 使用，无鉴权，只返回当前生效公告）
curl -sS "$BASE/announcements"
```

说明：管理接口也可通过根路径 `/admin/announcements` 访问；请求体上限 16KB，必须为 `application/json` 对象；超限返回 `413`。管理接口也支持 `ADMIN_ALLOW_IPS` 白名单，建议只通过运维 IP 或 SSH 隧道访问，并把 `X-Admin-Token` 留在服务端脚本中，不要写入 APK/前端/仓库。

## 安全建议

- 只监听 `127.0.0.1`，由反向代理终止 TLS；Caddy 中设置 `header_up X-Real-IP {remote_host}` 覆盖请求头，relay 侧设置 `TRUST_PROXY=1`。若在 Caddy 里额外封管理路径，需同时覆盖 `/admin/*` 与 `/<CS_TOKEN>/admin/*`，参考 `Caddyfile.example` 的后缀正则。
- 使用随机长 token；`ADMIN_TOKEN` 与 `CS_TOKEN` 必须不同；不要把 `.env` 提交到 Git。
- 服务端会拒绝示例占位值/过短/与 `CS_TOKEN` 相同的 `ADMIN_TOKEN` 并启动失败；令牌一经写入过公开 APK/日志/工单，应视为已暴露并轮换，但公共默认服务的路径 token 本身按“公开端点”设计，不能当作管理凭证。
- 设置合理的 `RATE_PER_MIN`、`ANNOUNCEMENTS_RATE_PER_MIN`、`ADMIN_RATE_PER_MIN`，监控异常流量与审计日志中的 4xx/429。
- 定期备份 `announcements.json`（Docker 部署在 `relay-data` 卷中）；升级/重启后验证 `GET /announcements`。
- 不要在同一域名/进程上混布私有服务。
- 修改中继后可在 `relay/` 下运行 `npm test` 验证公告与安全行为。
