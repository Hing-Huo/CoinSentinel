# 币哨 · CoinSentinel（开源版）

接入币安公开行情、按条件在手机上报警的 Android 应用。原生 Kotlin，核心行情与告警可直连交易所；可选的中继用于改善网络可达性，并提供市场情绪等扩展能力。

> 本仓库是脱敏后的开源版本，当前源码与资源中不包含真实服务器地址、密钥、账号、内部文档或生产数据。
>
> GitHub Releases 中的 `cloud` APK 由本仓库的发布流水线构建：生产默认中继地址与可选的种子 IP 仅在发布时通过 GitHub Secrets 注入构建产物，不写入源码。APK 公开分发后可被解包分析，因此默认中继地址不视为秘密；运营方按公开端点做限流、隔离与滥用防护。`selfhosted` 构建不携带任何中继地址。

## 两个构建版本

| | 默认服务版（cloud） | 自建中继版（selfhosted） |
|---|---|---|
| 包名 | `com.coinsentinel.oss` | `com.coinsentinel.oss.selfhosted` |
| 与旧版关系 | 独立包名，不与 `com.coinsentinel` 冲突 | 独立包名，不与 `com.coinsentinel.selfhosted` 冲突 |
| 默认服务 | 内置默认服务（界面不展示地址） | 无 |
| 开箱即用 | 是 | 核心功能可用；中继能力需自行配置 |
| 中继设置 | 留空使用默认服务；可填写自己的中继 | 自行填写；留空即未配置 |
| 分发 | GitHub Releases 签名 APK（构建时注入默认服务地址） | GitHub Releases 签名 APK（不含中继地址）+ 源码 |

两个版本可以同机共存，应用名统一为“币哨”。默认服务地址不会在界面、日志或诊断中展示；它仍属于 APK 构建配置的一部分，可被提取，请勿将其视为秘密，公共默认服务按公开端点做限流与隔离。

## 当前功能

- 币安现货/合约实时行情、多币种监控、WebSocket + HTTP 轮询双通道
- 6 种告警条件（价格穿越、涨跌幅、距 24h 极值、放量异动、瞬时插针、主动买盘占优）
- 本地响铃/全屏提醒、Telegram / PushPlus 推送、夜间静音、开机自启
- 行情卡迷你走势线、K 线图（蜡烛图/回看，不含指标叠加）、规则回测、本地历史与 CSV 导出
- 市场洞察：**仅保留价格（含 24h 涨跌幅）、币安持仓量、资金费率（含年化）**
- 市场情绪：行情页“情绪”位置直接显示恐慌指数数值（0–100，无数据为 `—`）
- 背离雷达：仅保留 **2 小时**榜单（需中继；参考中继暂未实现 `/scan`，默认服务版由内置服务提供）
- 历史基准（需中继）
- 服务器公告：运营方通过中继发布，客户端启动/回到前台时用现有弹窗展示；已读去重，不修改现有布局
- 应用名称统一为“币哨”

## 已移除的功能

- 新闻交易模块及其全部参数、回测与 AI 复核
- 新闻模块（事件/新闻/原文阅读/翻译与本地事件缓存）
- 唐奇安通道规则、策略与 K 线通道叠加
- 成交大单检测
- 大额挂单监控（挂单墙）
- 持仓量变化检测（含规则附加条件）
- 短期风险、波动、插针、尾险指标及说明
- 模型实验室、急变模拟盘
- 自动诊断上报、局域网灯带桥接

## 安装

从 GitHub Releases 下载对应 APK：

- `CoinSentinel-<version>-cloud.apk`：安装即用，默认经内置服务访问行情与情绪；可在「设置 → 数据源 → 中继地址」填写自己的中继，留空则继续使用默认服务。界面不展示默认服务地址。
- `CoinSentinel-<version>-selfhosted.apk`：不内置任何服务器。核心行情与告警可直连币安/Gate；背离雷达、历史基准等需要自行配置兼容中继。

首次安装需允许安装未知来源应用，并授予通知、全屏通知等权限。国产 ROM 请在系统设置中允许自启动/后台活动。

## 从源码构建

环境：JDK 17、Android SDK（platform 33、build-tools 34.0.0）。

```bash
# 自建版（不携带任何中继地址）
./gradlew :app:assembleSelfhostedRelease

# 默认服务版：地址只能通过属性或环境变量注入，不得写入仓库
CS_CLOUD_RELAY_BASE=https://relay.example.com/<path> \
  ./gradlew :app:assembleCloudRelease
```

构建期硬校验：

- `cloud` release 缺少合法 `https://` 的 `CS_CLOUD_RELAY_BASE` 会直接失败；
- `selfhosted` 任何构建检测到 `CS_CLOUD_RELAY_BASE` / `CS_CLOUD_RELAY_SEED_IP` 会直接失败。

签名通过 `COIN_KEYSTORE`、`COIN_KEYSTORE_PASSWORD`、`COIN_KEY_ALIAS`、`COIN_KEY_PASSWORD` 注入；正式发布请同时设置 `COIN_SIGNING_STRICT=true`。未配置时 release 会降级为 debug 签名，仅用于本地验证。

## 自建中继

`relay/` 提供一个最小参考中继（Node.js 22+，无第三方依赖）：

```bash
cd relay
CS_TOKEN="$(openssl rand -hex 16)" PORT=9000 HOST=127.0.0.1 node server.js
# 需要发布公告时再设置 ADMIN_TOKEN（至少 32 字节的随机值，且与 CS_TOKEN 不同）
```

它支持：

- `/__capabilities`：能力发现
- `/emotion`：恐慌指数（仅数值）
- `/fapi/*`、`/api/*`、`/futures/data/*`：只读行情转发（白名单）
- `/fapi/batch`：批量行情
- `/ws/fstream`、`/ws/dstream`：行情 WebSocket 透传
- `/announcements`：公开只读公告
- `/admin/announcements`：公告管理（需配置至少 32 字节且与 `CS_TOKEN` 不同的 `ADMIN_TOKEN`，支持发布/列表/删除、限流、审计与原子持久化）

参考中继**不包含**背离雷达、历史基准，也不包含任何交易、诊断或私有数据。需要这些扩展能力时，请按 `docs/RELAY_API.md` 实现兼容接口；App 会在接口不可用时给出明确提示。

公告发布接口与安全清单见 `docs/ANNOUNCEMENTS.md`；部署与自建说明见 `docs/SELF_HOSTING.md`；整体开发路线见 `docs/ROADMAP.md`。

## 隐私

- 不内置任何交易所 API Key，不读取账户、不下单。
- Telegram / PushPlus 凭证只保存在设备本地（Android Keystore 加密），不经过项目方服务器。
- 自动诊断上报已删除；App 不会在后台向项目方发送设备信息。
- App 对币安域名和用户配置的中继域名使用 DoH（223.5.5.5 / 1.12.12.12）解析，这会向第三方 DNS 服务暴露被查询的域名；连接 VPN/代理时会旁路 DoH 改用系统 DNS。
- 使用默认服务时，中继运营方可见请求 IP、路径与时间等网络元数据；请阅读 [`docs/PRIVACY.md`](docs/PRIVACY.md)。
- 自建版未配置中继时，行情/情绪会直接请求公开交易所或 alternative.me。

## 免责声明

本项目为非官方开源工具，与 Binance、Gate.io、alternative.me 等无关联。仅提供行情提醒，不构成投资建议；行情与报警存在网络延迟，不适用于高频交易或止损执行。详见 `DISCLAIMER.md`。

## 参与贡献与安全

- 贡献指南见 [`CONTRIBUTING.md`](CONTRIBUTING.md)，漏洞报告见 [`SECURITY.md`](SECURITY.md)，行为准则见 [`CODE_OF_CONDUCT.md`](CODE_OF_CONDUCT.md)。
- 第三方组件与数据来源声明见 [`NOTICE`](NOTICE)、[`THIRD_PARTY_NOTICES.md`](THIRD_PARTY_NOTICES.md) 与 [`docs/DATA_PROVENANCE.md`](docs/DATA_PROVENANCE.md)。

## 许可证

Apache License 2.0，详见 [`LICENSE`](LICENSE) 与 [`NOTICE`](NOTICE)。
