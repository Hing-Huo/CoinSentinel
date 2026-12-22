# 最小参考中继

Node 18+，无第三方依赖。

```bash
CS_TOKEN=change-me PORT=9000 node server.js
# 能力发现
curl http://127.0.0.1:9000/change-me/__capabilities
# 恐慌指数（仅数值）
curl http://127.0.0.1:9000/change-me/emotion
# 行情转发
curl "http://127.0.0.1:9000/change-me/fapi/v1/premiumIndex?symbol=BTCUSDT"
# 公开公告
curl http://127.0.0.1:9000/change-me/announcements
```

在 App「设置 → 数据源 → 中继地址」填入 `https://你的域名/change-me`（正式使用请放在 HTTPS 反向代理后）。

支持：`/__capabilities`、`/emotion`、`/fapi/*`（白名单，不含深度）、`/futures/data/*`、`/api/v3/*`、`/gate/api/v4/*`、`/fapi/batch`、`/ws/fstream`、`/ws/dstream`、`/announcements`、`/admin/announcements`。

## 服务器公告

- `GET /announcements`（挂在 `<base>` 下，无鉴权，独立限流）：只返回生效公告（`publishedAt <= now` 且 `expiresAt == 0 || expiresAt > now`），按 `publishedAt` 降序最多 20 条；响应带 `Cache-Control: no-store` 与 `X-Content-Type-Options: nosniff`。
- 管理接口（`/admin/announcements`，同时支持 `<CS_TOKEN>/admin/announcements`）：
  - `POST /admin/announcements`：新建（201）或同 id 更新（200）；
  - `GET /admin/announcements`：包含已过期项的管理列表；
  - `DELETE /admin/announcements/<id>`：删除（不存在 404）。
- 仅在设置非空 `ADMIN_TOKEN` 后启用，否则所有 `/admin/*` 返回 `503`。
- 鉴权：`Authorization: Bearer <ADMIN_TOKEN>` 或 `X-Admin-Token`，常量时间比较；可选 `ADMIN_ALLOW_IPS` 逗号分隔白名单。
- 只有 `TRUST_PROXY=1` 时才信任 `X-Real-IP`，否则一律使用 socket 地址；直连场景不要开启。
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
| `RATE_PER_MIN` | `120` | 普通接口每 IP 每分钟上限 |
| `ANNOUNCEMENTS_RATE_PER_MIN` | `120` | 公开公告接口每 IP 每分钟上限 |
| `ADMIN_RATE_PER_MIN` | `30` | 管理接口每 IP 每分钟上限 |
| `ANNOUNCEMENTS_FILE` | `relay/data/announcements.json` | 公告持久化文件 |
| `AUDIT_LOG` | 空（stderr） | 审计日志文件 |
| `REQUEST_TIMEOUT_MS` / `HEADERS_TIMEOUT_MS` / `KEEP_ALIVE_TIMEOUT_MS` / `MAX_CONNECTIONS` | `30000` / `15000` / `5000` / `1000` | 服务器超时与连接限制 |

## 测试

```bash
cd relay
npm test
```

不包含：背离雷达、历史基准、新闻采集、交易、诊断、任何私有数据。需要扩展能力时请参考 `docs/RELAY_API.md`，公告契约见 `docs/ANNOUNCEMENTS.md`。
