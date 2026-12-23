# 架构说明

## 客户端

原生 Kotlin Android 应用，无图表库、无 Room、无 DI。

- `data/`：配置、规则、历史、格式化、`RelayConfig` / `RelayUrl`（中继地址归一化与脱敏）
- `net/`：行情/WS、K 线、资金费率、洞察、情绪、背离雷达、诊断
- `engine/`：规则引擎、规则策略、回测、告警上下文
- `service/`：前台监控服务、通知、响铃、开机自启
- `feature/` 与 `ui/`：行情、告警、设置、历史、情绪 chip、背离雷达、洞察等界面

### 中继配置

`RelayConfig` 是唯一地址来源，本版本不内置任何中继：

1. 用户在 `AppConfig.relayBase` 中填写了合法 HTTPS 地址 → 使用用户地址；
2. 否则视为未配置：核心行情/K 线直连交易所；依赖中继的接口返回“未配置中继”。

中继地址不会写入日志或诊断的完整形式；`RelayConfig.displayName()` 只返回“未配置（核心功能直连）”或“自定义中继 · scheme://host”。

### 构建版本

- 仅提供自建中继版：`applicationId com.coinsentinel.oss.selfhosted`，应用名“币哨”，不内置中继地址。
- 构建产物不包含任何服务器地址或注入配置；APK 只连接用户自行配置的中继。

## 参考中继

`relay/server.js` 是 Node.js 22+ 单文件只读中继：

- 白名单转发 Binance 公开 REST；
- `/emotion` 返回恐慌指数数值（30 分钟缓存）；
- `/ws/fstream`、`/ws/dstream` 行情 WS 透传；
- 按 IP 限流、路径 token、超时控制；不提供深度、交易、诊断。

扩展接口契约见 `RELAY_API.md`。
