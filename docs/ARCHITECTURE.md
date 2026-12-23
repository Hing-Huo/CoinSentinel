# 架构说明

## 客户端

原生 Kotlin Android 应用，无图表库、无 Room、无 DI。

- `data/`：配置、规则、历史、格式化、`RelayConfig` / `RelayUrl`（中继地址归一化与脱敏）
- `net/`：行情/WS、K 线、资金费率、洞察、情绪、背离雷达、诊断
- `engine/`：规则引擎、挂单追踪已移除；保留规则策略、回测、告警上下文
- `service/`：前台监控服务、通知、响铃、开机自启
- `feature/` 与 `ui/`：行情、告警、设置、历史、情绪 chip、背离雷达（全新矢量图标）、洞察、公告弹窗等界面

### 中继配置

`RelayConfig` 是唯一地址来源：

1. 用户自定义 `AppConfig.relayBase` 非空 → 使用用户地址；
2. 否则使用构建时注入的 `BuildConfig.DEFAULT_RELAY_BASE`（仅 `cloud` flavor）；
3. 否则视为未配置：核心行情/K 线直连交易所；依赖中继的接口返回“未配置中继”。

默认地址不会写入用户配置，也不会在界面、日志或诊断中展示；`RelayConfig.displayName()` 只返回“默认服务”或“自定义中继 · scheme://host”，`RelayConfig.sanitize()` 会清理错误/诊断文本里可能混入的内置地址。

### 两个构建版本

- `cloud`：`applicationId com.coinsentinel.oss`，应用名“币哨”，构建时注入默认服务地址（界面隐藏，可被用户自定义中继覆盖）。
- `selfhosted`：`applicationId com.coinsentinel.oss.selfhosted`，应用名“币哨”，默认中继恒为空。

构建期校验位于 `app/build.gradle`：`cloud` release 缺合法 HTTPS 地址直接失败；`selfhosted` 检测到任何云地址直接失败。

### 已移除模块

新闻交易、新闻模块（事件/新闻/翻译）、唐奇安通道、成交大单、大额挂单监控、持仓量变化检测、风险/波动/插针/尾险、模型实验室、急变模拟盘、自动诊断上报、局域网灯带桥接均已删除；对应配置、布局、测试与后台链路一并清理。

## 参考中继

`relay/server.js` 是 Node.js 22+ 单文件只读中继：

- 白名单转发 Binance 公开 REST；
- `/emotion` 返回恐慌指数数值（30 分钟缓存）；
- `/ws/fstream`、`/ws/dstream` 行情 WS 透传；
- 按 IP 限流、路径 token、超时控制；不提供深度、交易、诊断。

公告接口（公开只读 + 管理员发布）见 `ANNOUNCEMENTS.md`；扩展接口契约见 `RELAY_API.md`。
