# 公告服务契约（Announcements）

目标：运营方通过自己的中继服务器发布公告，客户端在启动/回到前台时拉取，以**不修改现有布局**的弹窗展示。

## 公共读取

`GET <base>/announcements`

- 无需鉴权；只返回当前生效的公告（`publishedAt <= now` 且 `expiresAt == 0 || expiresAt > now`）。
- 按 `publishedAt` 降序，最多返回 20 条。
- 响应：

```json
{
  "ok": true,
  "ts": 1700000000000,
  "announcements": [
    {
      "id": "2026-12-23-001",
      "title": "维护通知",
      "body": "今晚 23:00 进行中继维护，约 10 分钟。",
      "severity": "info",
      "publishedAt": 1700000000000,
      "expiresAt": 1700003600000,
      "updatedAt": 1700000000000
    }
  ]
}
```

- `severity`：`info` / `warning` / `critical`。
- `expiresAt` 为 `0` 表示永不过期。
- 响应头包含 `X-Content-Type-Options: nosniff`，`Cache-Control: no-store`。
- 未配置中继的自建版不请求；返回 404/错误时客户端静默忽略，不弹错误框。

## 管理员接口

所有 `/admin/*` 接口必须满足：

- 服务器设置 `ADMIN_TOKEN` 后才启用；未设置时统一返回 `503`，不暴露内部细节。`ADMIN_TOKEN` 必须至少 32 字节、不得是示例占位值且不得与 `CS_TOKEN` 相同，否则服务启动失败（fail-closed）。
- 请求头 `Authorization: Bearer <ADMIN_TOKEN>`（或 `X-Admin-Token`），使用常量时间比较。
- 可选 `ADMIN_ALLOW_IPS` 逗号分隔白名单；设置后非白名单 IP 返回 `403`。
- 仅当 `TRUST_PROXY=1` 且 socket 对端属于 `TRUSTED_PROXY_IPS`（未设置时只信任内网/回环地址）时才信任单个合法的 `X-Real-IP`；默认 `0` 使用 socket 地址，伪造头或逗号拼接头会被忽略。IPv6 限流按 `/64` 聚合。
- 管理接口单独限流（默认 30 次/分钟/IP）。
- 请求体最大 16KB；必须是 `application/json`；拒绝数组/非对象/多余巨型字段。
- 审计日志记录时间、IP、动作、公告 id、结果；绝不记录 token。

### 发布/更新

`POST /admin/announcements`

```json
{
  "id": "2026-12-23-001",
  "title": "维护通知",
  "body": "今晚 23:00 进行中继维护，约 10 分钟。",
  "severity": "info",
  "expiresAt": 1700003600000
}
```

- `id` 可省略，由服务端生成；若提供必须匹配 `[A-Za-z0-9_-]{1,64}`。
- `title` 1–120 字符；`body` 1–4000 字符；去除首尾空白，拒绝控制字符（允许 `\n`）。
- `severity` 默认 `info`，只接受三种枚举。
- `expiresAt` 可选，0 或大于当前时间的毫秒时间戳；不允许过去时间。
- 同 id 再次 POST 视为更新（保留原 `publishedAt`，更新 `updatedAt`）。
- 最多保留 100 条；超过时先清理过期项，再按最旧 `publishedAt` 淘汰。
- 返回 `201`（新建）或 `200`（更新）及 `{ "ok": true, "announcement": {...} }`。

### 管理列表

`GET /admin/announcements` → `{ "ok": true, "announcements": [...] }`（包含已过期项，按发布时间降序）。

### 删除

`DELETE /admin/announcements/<id>` → `200 { "ok": true, "deleted": "<id>" }`；不存在返回 `404`。

## 持久化

- 默认写入 `relay/data/announcements.json`，可用 `ANNOUNCEMENTS_FILE` 覆盖。
- 写盘使用「临时文件 + rename」原子替换，目录 0700、文件 0600。
- 启动/读取时文件损坏则回退为空列表并记录日志，不能导致进程崩溃。
- 公告为纯文本；客户端不渲染 HTML，不使用 WebView。

## 参考实现补充（`relay/server.js`）

- 导出 `createRelayServer(options)` 供测试使用；仅 `require.main === module` 时监听端口。`/__capabilities` 的 `features` 包含 `announcements`。
- 管理接口同时支持根路径 `/admin/announcements` 与 `<CS_TOKEN>/admin/announcements`；公开接口位于 `<base>/announcements`（即 `CS_TOKEN` 前缀之下）。
- 状态码：未配置 `ADMIN_TOKEN` → `503`；鉴权失败 → `401`；IP 不在白名单 → `403`；限流 → `429`（带 `Retry-After`）；`Content-Type` 非 `application/json` → `415`；请求体超过 16KB → `413` 并关闭连接；JSON 非法/字段校验失败 → `400`；删除不存在 → `404`；未知管理路径 → `404`；不支持的方法 → `405`。
- 请求体解析拒绝未知字段、数组、`null` 与非对象；`title`/`body` 去除首尾空白后校验长度，拒绝控制字符（允许 `\n`）；`expiresAt` 必须为 `0` 或大于当前时间的整数毫秒时间戳。
- 限流分为三个独立桶：普通接口（`RATE_PER_MIN`，默认 120/min/IP）、公开公告（`ANNOUNCEMENTS_RATE_PER_MIN`，默认 120/min/IP）、管理接口（`ADMIN_RATE_PER_MIN`，默认 30/min/IP）。来源 IP 仅在 `TRUST_PROXY=1` 且对端可信时取单个合法 `X-Real-IP`，否则取 socket 地址；IPv6 按 `/64` 聚合，桶表有硬上限（满时按 LRU 淘汰最久未用条目，不拒绝新来源）以防内存耗尽。伪造请求头无法绕过限流或白名单。
- 鉴权使用 `SHA-256` 摘要后的 `crypto.timingSafeEqual` 比较，长度不同也不会提前返回。
- 持久化文件格式为 `{ "version": 1, "announcements": [...] }`；写入先落同目录临时文件再 `rename`，目录 `0700`、文件 `0600`（Windows 上权限位为尽力而为）。读取时逐项校验结构，损坏或非法项被丢弃并记录不含路径/堆栈的日志。
- 审计日志为 JSON Lines：`{"ts":"ISO 时间","ip":"...","action":"create|update|delete|list|admin|publish","id":"...","result":"ok|unauthorized|forbidden_ip|rate_limited|rejected|not_found|..."}`；写入 `AUDIT_LOG` 文件（超过 1MB 轮转到 `.1`），未配置时写 stderr；绝不记录 token、Authorization 头、堆栈或内部路径。
- 服务器稳定性：`requestTimeout`、`headersTimeout`、`keepAliveTimeout`、`maxConnections` 分别可由 `REQUEST_TIMEOUT_MS`、`HEADERS_TIMEOUT_MS`、`KEEP_ALIVE_TIMEOUT_MS`、`MAX_CONNECTIONS` 覆盖；请求体读取有 15 秒超时。
- 测试：`cd relay && npm test`（`node --test test/*.test.js`，仅使用 Node 内置模块与临时目录/随机端口）。

## 客户端展示规则

- 启动/回到前台时异步拉取；未配置中继或失败静默忽略。
- 解析上限：最多 20 条；标题 ≤120、正文 ≤2000（超长截断）；非法 id/空标题/空正文/过期/未知结构丢弃。
- 响应体客户端上限 512KB（覆盖 20 条 × 4000 字中文的服务端最大响应）。
- 已读按公告 id 持久化（最多保留 100 个）；只展示未读公告。
- 展示使用现有 `DialogTheme` 的 `AlertDialog`，不改任何现有 layout XML。
- 多条未读合并为一个弹窗；仅在用户点“知道了”后标记已读，Activity 销毁兜底关闭不标记。
- 同一进程最多每 10 分钟检查一次，避免切前台反复请求/弹窗。

## 运维安全清单

- 中继必须放在 HTTPS 反向代理后，只监听 `127.0.0.1`。
- `ADMIN_TOKEN` 使用至少 32 字节随机值；`CS_TOKEN` 与 `ADMIN_TOKEN` 必须不同。
- 管理接口尽量只允许运维 IP 或通过 SSH 隧道访问；不要把 token 写进前端/APK/仓库。
- 反向代理**覆盖** `X-Real-IP`，服务端设置 `TRUST_PROXY=1`；代理在公网 IP 时配置 `TRUSTED_PROXY_IPS`。直连场景不要开 `TRUST_PROXY`，不要把 relay 端口暴露公网。
- 定期备份 `announcements.json`；升级/重启后验证 `GET /announcements`。
- 监控 4xx/5xx/429 与审计日志；异常增长时先收紧 `RATE_PER_MIN` / `ADMIN_RATE_PER_MIN` 或封禁 IP。
- 行情 WebSocket 透传有全局/单 IP 并发上限（`MAX_WS_CONNECTIONS` / `MAX_WS_PER_IP`），防止连接耗尽；升级请求默认只接受不带 `Origin` 的原生客户端，浏览器来源需显式加入 `ALLOWED_WS_ORIGINS`。
- `MAX_UPSTREAM_BYTES`（默认 1 MiB）与 `MAX_INFLIGHT_UPSTREAM`（默认 32）限制上游响应大小/全局在途请求；`/fapi/batch` 兼容逗号分隔与 JSON 数组 symbols，24hr 全量接口与 `exchangeInfo` 不再转发。
