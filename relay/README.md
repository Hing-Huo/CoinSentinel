# 最小参考中继

Node.js 22+（建议使用当前 LTS），无第三方依赖，无状态只读服务；背离榜单仅使用内存缓存，不写磁盘、不依赖数据库。

```bash
CS_TOKEN="$(openssl rand -hex 16)"
CS_TOKEN="$CS_TOKEN" PORT=9000 HOST=127.0.0.1 node server.js
# 能力发现
curl "http://127.0.0.1:9000/$CS_TOKEN/__capabilities"
# 恐慌指数（仅数值）
curl "http://127.0.0.1:9000/$CS_TOKEN/emotion"
# 行情转发
curl "http://127.0.0.1:9000/$CS_TOKEN/fapi/v1/premiumIndex?symbol=BTCUSDT"
# 背离雷达榜单（2 小时窗口）
curl "http://127.0.0.1:9000/$CS_TOKEN/scan?period=2h&top=400"
```

在 App「设置 → 数据源 → 中继地址」填入 `https://你的域名/<你的 CS_TOKEN>`（正式使用请放在 HTTPS 反向代理后）。

支持：`/__capabilities`、`/emotion`、`/scan`、`/fapi/v1/{ping,ticker/24hr,premiumIndex,openInterest,klines,time}`（不含深度/full ticker）、`/futures/data/*`、`/api/v3/{ping,ticker/24hr,klines,time}`、`/gate/api/v4/futures/usdt/contracts/<symbol>`、`/fapi/batch`、`/ws/fstream`、`/ws/dstream`。

`/fapi/batch` 的 `symbols` 同时接受 App 使用的逗号分隔（`BTCUSDT,ETHUSDT`）与 JSON 数组（`["BTCUSDT","ETHUSDT"]`），最多 20 个；`fmt=2` 会被忽略并返回标准 ticker 对象数组。`24hr` 全量接口必须带 `symbol`/`symbols`；不转发无参数的 `exchangeInfo` 全量接口或全市场 `24hr` 行情。上游响应体默认上限 1 MiB、全局同时最多 32 个在途请求（可配置），超限分别返回 502/503。

`/scan` 在服务端直接读取币安公开的 `exchangeInfo`、全市场 `24hr`、持仓历史与 K 线计算背离榜单；`period` 支持 `5m/10m/30m/1h/2h`（默认 `2h`），`top` 最大 400（默认 400），实际扫描合约数由 `CS_SCAN_MAX_SYMBOLS` 限制（默认 150），每 2 分钟缓存一次，并发请求合并。响应包含 `ok/ts/period/window/minOi/minDiv/minExt/sample/valid/ms/cache/buckets`，`buckets` 固定为 `planter/pullback/resonance/breakout/panic/extreme` 六类。即使按 App 默认参数请求，也无需额外服务。

安全行为：

- 路径前缀 token 采用常量时间比较；未配置 `CS_TOKEN` 时不做路径校验，建议始终配置随机长值。
- 按来源 IP 限流；仅当 `TRUST_PROXY=1` 且 socket 对端属于 `TRUSTED_PROXY_IPS`（未设置时仅内网/回环）时才信任单个合法的 `X-Real-IP`；限流键对 IPv6 按 `/64` 聚合。
- WebSocket 升级默认拒绝携带 `Origin` 请求头的连接；如确有浏览器客户端，需将完整来源（如 `https://example.com`）加入 `ALLOWED_WS_ORIGINS`。原生 App 不发送 `Origin`，不受影响。
- 上游响应体与全局在途请求受限；WebSocket 有全局与单 IP 并发上限；服务不持久化用户数据。

主要环境变量：

| 变量 | 默认 | 说明 |
|---|---|---|
| `CS_TOKEN` | 空 | 路径前缀 token；示例占位值会被拒绝启动 |
| `HOST` / `PORT` | `127.0.0.1` / `9000` | 监听地址与端口 |
| `TRUST_PROXY` | `0` | 设为 `1` 才信任 `X-Real-IP`（仅反代后使用） |
| `TRUSTED_PROXY_IPS` | 空（只信任内网/回环对端） | 允许传入 `X-Real-IP` 的代理地址，逗号分隔 |
| `ALLOWED_WS_ORIGINS` | 空 | 允许的浏览器 `Origin` 来源（逗号分隔）；留空拒绝所有带 `Origin` 的 WebSocket 升级 |
| `RATE_PER_MIN` | `120` | 普通接口每 IP 每分钟上限 |
| `UPSTREAM_TIMEOUT_MS` | `8000` | 上游请求超时（毫秒） |
| `REQUEST_TIMEOUT_MS` / `HEADERS_TIMEOUT_MS` / `KEEP_ALIVE_TIMEOUT_MS` / `MAX_CONNECTIONS` | `30000` / `15000` / `5000` / `1000` | 服务器超时与连接限制 |
| `MAX_WS_CONNECTIONS` / `MAX_WS_PER_IP` | `200` / `8` | WebSocket 全局与单 IP 并发上限 |
| `MAX_UPSTREAM_BYTES` / `MAX_INFLIGHT_UPSTREAM` | `1048576` / `32` | 上游响应体上限（字节）与全局在途上游请求上限 |
| `CS_SCAN_MAX_SYMBOLS` | `150` | 背离扫描每轮最多实际扫描的合约数（1–400），用于保护币安公开接口配额 |

## 测试

```bash
cd relay
npm test
```

不包含：历史基准、交易、诊断或私有数据。扩展接口契约请参考 `docs/RELAY_API.md`。
