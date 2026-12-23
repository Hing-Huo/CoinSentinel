# 最小参考中继

Node.js 22+（建议使用当前 LTS），无第三方依赖。

```bash
CS_TOKEN="$(openssl rand -hex 16)"
ADMIN_TOKEN="$(openssl rand -hex 32)"   # 不需要公告管理可留空
CS_TOKEN="$CS_TOKEN" ADMIN_TOKEN="$ADMIN_TOKEN" PORT=9000 node server.js
# 能力发现
curl "http://127.0.0.1:9000/$CS_TOKEN/__capabilities"
# 恐慌指数（仅数值）
curl "http://127.0.0.1:9000/$CS_TOKEN/emotion"
# 行情转发
curl "http://127.0.0.1:9000/$CS_TOKEN/fapi/v1/premiumIndex?symbol=BTCUSDT"
# 公开公告
curl "http://127.0.0.1:9000/$CS_TOKEN/announcements"
```

在 App「设置 → 数据源 → 中继地址」填入 `https://你的域名/<你的 CS_TOKEN>`（正式使用请放在 HTTPS 反向代理后）。

支持：`/__capabilities`、`/emotion`、`/fapi/v1/{ping,ticker/24hr,premiumIndex,openInterest,klines,time}`（不含深度/full ticker）、`/futures/data/*`、`/api/v3/{ping,ticker/24hr,klines,time}`、`/gate/api/v4/futures/usdt/contracts/<symbol>`、`/fapi/batch`、`/ws/fstream`、`/ws/dstream`、`/announcements`、`/admin/announcements`。

`/fapi/batch` 的 `symbols` 同时接受 App 使用的逗号分隔（`BTCUSDT,ETHUSDT`）与 JSON 数组（`["BTCUSDT","ETHUSDT"]`），最多 20 个；`fmt=2` 会被忽略并返回标准 ticker 对象数组。`24hr` 全量接口必须带 `symbol`/`symbols`；已移除无参数的 `exchangeInfo` 全量转发。上游响应体默认上限 1 MiB、全局同时最多 32 个在途请求（可配置），超限分别返回 502/503。

## 服务器公告

- `GET /announcements`（挂在 `<base>` 下，无鉴权，独立限流）：只返回生效公告（`publishedAt <= now` 且 `expiresAt == 0 || expiresAt > now`），按 `publishedAt` 降序最多 20 条；响应带 `Cache-Control: no-store` 与 `X-Content-Type-Options: nosniff`。
- 管理接口（`/admin/announcements`，同时支持 `<CS_TOKEN>/admin/announcements`）：
  - `POST /admin/announcements`：新建（201）或同 id 更新（200）；
  - `GET /admin/announcements`：包含已过期项的管理列表；
  - `DELETE /admin/announcements/<id>`：删除（不存在 404）。
- 仅在设置非空 `ADMIN_TOKEN` 后启用，否则所有 `/admin/*` 返回 `503`。`ADMIN_TOKEN` 至少 32 字节且不能与 `CS_TOKEN` 相同；占位值/弱值/相同值会让服务启动失败（fail-closed）。
- 鉴权：`Authorization: Bearer <ADMIN_TOKEN>` 或 `X-Admin-Token`，常量时间比较；可选 `ADMIN_ALLOW_IPS` 逗号分隔白名单。
- 只有 `TRUST_PROXY=1`、且 socket 对端属于 `TRUSTED_PROXY_IPS`（未设置时仅内网/回环）时才信任单个合法的 `X-Real-IP`；取不到时回落 socket 地址。限流键对 IPv6 按 `/64` 聚合。
- WebSocket 升级默认拒绝携带 `Origin` 请求头的连接；如确有浏览器客户端，需将完整来源（如 `https://example.com`）加入 `ALLOWED_WS_ORIGINS`。原生 App 不发送 `Origin`，不受影响。
- 请求体上限 16KB，必须 `application/json` 且为 JSON object；超限返回 413 并关闭连接。
- 公告持久化到 `ANNOUNCEMENTS_FILE`（默认 `relay/data/announcements.json`），原子写入；目录 0700、文件 0600；文件损坏回退空列表并记日志。
- 审计日志写入 `AUDIT_LOG`（未设置时写 stderr），记录时间、IP、动作、id、结果，不记录 token；超过 1MB 轮转到 `.1`。

主要环境变量：

| 变量 | 默认 | 说明 |
|---|---|---|
| `CS_TOKEN` | 空 | 旧接口路径前缀 token |
| `ADMIN_TOKEN` | 空 | 公告管理 token；为空则管理接口禁用（503） |
| `ADMIN_ALLOW_IPS` | 空 | 管理接口 IP 白名单，逗号分隔 |
| `TRUST_PROXY` | `0` | 设为 `1` 才信任 `X-Real-IP`（仅反代后使用） |
| `TRUSTED_PROXY_IPS` | 空（只信任内网/回环对端） | 允许传入 `X-Real-IP` 的代理地址，逗号分隔；代理在公网 IP 时显式列出 |
| `ALLOWED_WS_ORIGINS` | 空 | 允许的浏览器 `Origin` 来源（逗号分隔）；留空拒绝所有带 `Origin` 的 WebSocket 升级 |
| `RATE_PER_MIN` | `120` | 普通接口每 IP 每分钟上限 |
| `ANNOUNCEMENTS_RATE_PER_MIN` | `120` | 公开公告接口每 IP 每分钟上限 |
| `ADMIN_RATE_PER_MIN` | `30` | 管理接口每 IP 每分钟上限 |
| `ANNOUNCEMENTS_FILE` | `relay/data/announcements.json` | 公告持久化文件 |
| `AUDIT_LOG` | 空（stderr） | 审计日志文件 |
| `REQUEST_TIMEOUT_MS` / `HEADERS_TIMEOUT_MS` / `KEEP_ALIVE_TIMEOUT_MS` / `MAX_CONNECTIONS` | `30000` / `15000` / `5000` / `1000` | 服务器超时与连接限制 |
| `MAX_UPSTREAM_BYTES` / `MAX_INFLIGHT_UPSTREAM` | `1048576` / `32` | 上游响应体上限（字节）与全局在途上游请求上限 |

## 测试

```bash
cd relay
npm test
```

不包含：背离雷达、历史基准、新闻采集、交易、诊断、任何私有数据。需要扩展能力时请参考 `docs/RELAY_API.md`，公告契约见 `docs/ANNOUNCEMENTS.md`。
