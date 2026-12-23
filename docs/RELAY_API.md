# 中继接口契约

所有接口挂在 `<base>` 下；`base` 可带路径 token。响应为 JSON；错误体 `{ "ok": false, "error": "..." }`，不返回堆栈。

## 基础

| 接口 | 说明 |
|---|---|
| `GET /__capabilities` | 返回 `{ok:true, api:1, features:[...]}`；参考中继的 `features` 包含 `relay`、`emotion`、`announcements`，扩展可实现 `radar`、`baseline` |
| `GET /fapi/v1/ping` | 测试连接 |

## 行情转发（只读）

| 接口 | 说明 |
|---|---|
| `GET /fapi/v1/ticker/24hr`（必须带 `symbol`/`symbols`）、`/fapi/v1/premiumIndex`、`/fapi/v1/openInterest`、`/fapi/v1/klines`、`/fapi/v1/ping`、`/fapi/v1/time` | 币安 USD-M 只读公开接口 |
| `GET /futures/data/*` | 币安合约公开统计接口 |
| `GET /api/v3/ticker/24hr`（必须带 `symbol`/`symbols`）、`/api/v3/klines`、`/api/v3/ping`、`/api/v3/time` | 币安现货只读公开接口 |
| `GET /api/v3/ticker/24hr?symbols=["BTCUSDT"]` | 币安现货批量 ticker（App 使用同一路径） |
| `GET /gate/api/v4/futures/usdt/contracts/<symbol>` | Gate U 本位单合约只读信息（费率兜底） |
| `GET /fapi/batch?symbols=BTCUSDT,ETHUSDT&fmt=2` | 批量行情，`symbols` 同时接受逗号分隔与 JSON 数组（最多 20 个）；`fmt` 被忽略，返回币安 ticker 对象数组 |
| `WS /ws/fstream?streams=btcusdt@ticker` | 币安合约行情 WS 透传 |
| `WS /ws/dstream?streams=btcusdt@ticker` | 币安现货行情 WS 透传 |

`/fapi/v1/depth` 与深度 WS 不在契约内（相关功能已删除）。

参考中继不转发无参数的 `exchangeInfo` 全量接口或全市场 `24hr` 行情，也不做 Gate 任意接口的开放代理。上游响应体默认上限 1 MiB（超出返回 502），全局同时最多 32 个在途上游请求（超出返回 503 并带 `Retry-After: 1`）；这是公开服务的资源保护，不改变正常单币/20 币批量的响应格式。

## 情绪

`GET /emotion` 返回：

```json
{"ok":true,"ts":1700000000000,"fear":{"value":27,"at":1700000000000}}
```

`fear` 可为 `null`；`value` 范围 0–100。

## 扩展能力（可选）

- `GET /scan?period=2h`：2 小时背离榜单。响应需包含 `ok`、`period`、`ts`、`sample`、`valid`、`minOi`、`minDiv`、`minExt`、`buckets`（`planter/pullback/resonance/breakout/panic/extreme`）。
- `GET /history/baseline?symbol=BTC`：历史基准。

扩展能力缺失时 App 会显示不可用，不影响核心功能。

## 不提供的接口

`/__health`、`/__metrics`、`/diag`、`/trade/*`、`/shock/*`、`/news/lab/*`、`/fapi/v1/depth`。
