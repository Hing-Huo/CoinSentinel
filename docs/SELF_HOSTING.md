# 自建中继部署

## 最小参考中继

要求：Node.js 18+；正式使用请放在 HTTPS 反向代理之后（Android 正式版拒绝非 HTTPS 中继）。

```bash
cd relay
CS_TOKEN="$(openssl rand -hex 16)" PORT=9000 HOST=127.0.0.1 node server.js
```

或使用 Docker：

```bash
cd deploy
cp .env.example .env
# 修改 .env 中的 CS_TOKEN
docker compose up -d --build
```

Caddy 示例见 `deploy/Caddyfile.example`。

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
- `/__capabilities`

不包含：背离雷达 `/scan?period=2h`、历史基准 `/history/baseline`、新闻 `/events*` / `/news*`。这些页面在参考中继下会显示不可用；如需完整能力，请按 `RELAY_API.md` 扩展你的中继。

## 安全建议

- 只监听 `127.0.0.1`，由反向代理终止 TLS；
- 使用随机长 token；不要把 `.env` 提交到 Git；
- 设置合理的 `RATE_PER_MIN`，监控异常流量；
- 不要在同一域名/进程上混布私有服务。
