# 中继接口契约

所有接口挂在 `<base>` 下；`base` 可带路径 token。响应为 JSON；错误体 `{ "ok": false, "error": "..." }`，不返回堆栈。

## 基础

| 接口 | 说明 |
|---|---|
| `GET /__capabilities` | 返回 `{ok:true, api:1, features:[...]}`；`features` 可取 `relay`、`emotion`、`radar`、`baseline`、`news` |
| `GET /fapi/v1/ping` | 测试连接 |

## 行情转发（只读）

| 接口 | 说明 |
|---|---|
| `GET /fapi/v1/ticker/24hr`、`/fapi/v1/premiumIndex`、`/fapi/v1/openInterest`、`/fapi/v1/klines`、`/fapi/v1/exchangeInfo` | 币安 USD-M 公开接口 |
| `GET /futures/data/*` | 币安合约公开统计接口 |
| `GET /api/v3/*` | 币安现货公开接口 |
| `GET /gate/api/v4/*` | Gate 公开接口（可选） |
| `GET /fapi/batch?symbols=["BTCUSDT"]` | 批量行情，返回币安 ticker 对象数组 |
| `WS /ws/fstream?streams=btcusdt@ticker` | 币安合约行情 WS 透传 |
| `WS /ws/dstream?streams=btcusdt@ticker` | 币安现货行情 WS 透传 |

`/fapi/v1/depth` 与深度 WS 不在契约内（相关功能已删除）。

## 情绪

`GET /emotion` 返回：

```json
{"ok":true,"ts":1700000000000,"fear":{"value":27,"at":1700000000000}}
```

`fear` 可为 `null`；`value` 范围 0–100。

## 扩展能力（可选）

- `GET /scan?period=2h`：2 小时背离榜单。响应需包含 `ok`、`period`、`ts`、`sample`、`valid`、`minOi`、`minDiv`、`minExt`、`buckets`（`planter/pullback/resonance/breakout/panic/extreme`）。
- `GET /history/baseline?symbol=BTC`：历史基准。
- `GET /events`、`/events/article`、`/news/push`、`/news/search`：新闻信息流。

扩展能力缺失时 App 会显示不可用，不影响核心功能。

## 不提供的接口

`/__health`、`/__metrics`、`/diag`、`/trade/*`、`/shock/*`、`/news/lab/*`、`/fapi/v1/depth`。
