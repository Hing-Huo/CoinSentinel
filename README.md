# 币哨 · CoinSentinel（开源自建版）

接入币安公开行情、按条件在手机上报警的 Android 应用。原生 Kotlin，核心行情与告警直连交易所；
可选的中继由使用者自行部署，用于改善网络可达性，并提供市场情绪等扩展能力。

> 本仓库是脱敏后的开源自建版，不内置任何中继地址、密钥、账号、内部文档或生产数据。
> 仓库构建出的 APK 只连接用户自行配置的中继；默认服务版不由本仓库提供。

## 构建版本

| 项目 | 说明 |
|---|---|
| 包名 | `com.coinsentinel.oss.selfhosted` |
| 与旧版关系 | 独立包名，不与 `com.coinsentinel` 冲突 |
| 默认服务 | 无，不内置任何中继地址 |
| 开箱即用 | 核心行情与告警可用；中继能力需自行配置 |
| 中继设置 | 设置 → 数据源 → 中继地址自行填写；留空即未配置 |
| 分发 | GitHub Releases 签名 APK + 源码 |

应用名称为“币哨”。界面、日志与诊断只展示用户配置的中继主机（脱敏为 `scheme://host`），不展示路径 token。

## 当前功能

- 币安现货/合约实时行情、多币种监控、WebSocket + HTTP 轮询双通道
- 6 种告警条件（价格穿越、涨跌幅、距 24h 极值、放量异动、瞬时插针、主动买盘占优）
- 本地响铃/全屏提醒、Telegram / PushPlus 推送、夜间静音、开机自启
- 行情卡迷你走势线、K 线图（蜡烛图/回看，不含指标叠加）、规则回测、本地历史与 CSV 导出
- 市场洞察：价格（含 24h 涨跌幅）、币安持仓量、资金费率（含年化）
- 市场情绪：行情页“情绪”位置直接显示恐慌指数数值（0–100，无数据为 `—`）
- 背离雷达：2 小时榜单（需中继；参考中继未实现 `/scan`，需按 `docs/RELAY_API.md` 扩展）
- 历史基准（需中继）

## 安装

从 GitHub Releases 下载 `CoinSentinel-<version>-selfhosted.apk`：

- 不内置任何中继地址；核心行情与告警可直连币安/Gate 等公开接口。
- 背离雷达、历史基准等扩展能力需要自行部署并配置兼容中继（见下文）。
- 首次安装需允许安装未知来源应用，并授予通知、全屏通知等权限；国产 ROM 请在系统设置中允许自启动/后台活动。

## 从源码构建

环境：JDK 17、Android SDK（platform 33、build-tools 34.0.0）。

```bash
# 本地调试包
./gradlew :app:assembleDebug

# 正式签名包（推荐；签名信息通过环境变量或 ~/.gradle/gradle.properties 提供）
COIN_SIGNING_STRICT=true ./gradlew :app:assembleRelease
```

签名通过 `COIN_KEYSTORE`、`COIN_KEYSTORE_PASSWORD`、`COIN_KEY_ALIAS`、`COIN_KEY_PASSWORD` 注入；
正式发布请同时设置 `COIN_SIGNING_STRICT=true`，否则 release 会降级为 debug 签名（仅用于本地验证）。
构建过程不会注入或读取任何中继地址。

## 自建中继

`relay/` 提供一个最小参考中继（Node.js 22+，无第三方依赖）：

```bash
cd relay
CS_TOKEN="$(openssl rand -hex 16)" PORT=9000 HOST=127.0.0.1 node server.js
```

它支持：

- `/__capabilities`：能力发现
- `/emotion`：恐慌指数（仅数值）
- `/fapi/*`、`/api/*`、`/futures/data/*`：只读行情转发（白名单）
- `/fapi/batch`：批量行情
- `/ws/fstream`、`/ws/dstream`：行情 WebSocket 透传
参考中继**不包含**背离雷达、历史基准，也不包含任何交易、诊断或私有数据。需要这些扩展能力时，
请按 `docs/RELAY_API.md` 实现兼容接口；App 会在接口不可用时给出明确提示。

部署与自建说明见 `docs/SELF_HOSTING.md`；整体架构见 `docs/ARCHITECTURE.md`。

## 隐私

- 不内置任何交易所 API Key，不读取账户、不下单。
- Telegram / PushPlus 凭证只保存在设备本地（Android Keystore 加密），不经过中继运营方服务器。
- 应用不会自动上报诊断数据，也不会在后台向任何服务器发送设备信息。
- App 对币安域名和用户配置的中继域名使用 DoH（`223.5.5.5` / `1.12.12.12`）解析，这会向第三方 DNS 服务暴露被查询的域名；连接 VPN/代理时会旁路 DoH 改用系统 DNS。
- 配置中继后，中继运营方（通常是你自己或你信任的部署者）可见请求 IP、路径与时间等网络元数据；请阅读 [`docs/PRIVACY.md`](docs/PRIVACY.md)。
- 未配置中继时，行情/情绪会直接请求公开交易所或 alternative.me。

## 免责声明

本项目为非官方开源工具，与 Binance、Gate.io、OKX、KuCoin、MEXC、alternative.me 等无关联。
仅提供行情提醒，不构成投资建议；行情与报警存在网络延迟，不适用于高频交易或止损执行。详见 `DISCLAIMER.md`。

## 许可证

Apache License 2.0，详见 [`LICENSE`](LICENSE) 与 [`NOTICE`](NOTICE)。
第三方组件与数据来源声明见 [`THIRD_PARTY_NOTICES.md`](THIRD_PARTY_NOTICES.md) 与 [`docs/DATA_PROVENANCE.md`](docs/DATA_PROVENANCE.md)。
