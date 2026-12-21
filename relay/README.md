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
```

在 App「设置 → 数据源 → 中继地址」填入 `https://你的域名/change-me`（正式使用请放在 HTTPS 反向代理后）。

支持：`/__capabilities`、`/emotion`、`/fapi/*`（白名单，不含深度）、`/futures/data/*`、`/api/v3/*`、`/gate/api/v4/*`、`/fapi/batch`、`/ws/fstream`、`/ws/dstream`。

不包含：背离雷达、历史基准、新闻采集、交易、诊断、任何私有数据。需要扩展能力时请参考 `docs/RELAY_API.md`。
