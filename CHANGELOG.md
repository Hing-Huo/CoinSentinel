# 变更记录

## 未发布（安全加固）

- 开源发布整改：统一 `app/src/main/assets/coinsentinel-preset.json` 与 `rules/coinsentinel-preset.json`（10 分钟窗口放量规则）并增加一致性单测；同步预设文档与 README。
- 发布流水线：tag 发布前执行全历史 gitleaks 扫描；强制校验 `COIN_SIGNING_CERT_SHA256` 与 `CS_CLOUD_RELAY_BASE`；发布资产统一命名为 `CoinSentinel-<version>-{cloud,selfhosted}.apk`。
- CI：补充 `pull-requests: read` 权限、cloud 单测、Android lint 门禁、Android SDK 组件安装与预设一致性检查；启用 `lint.abortOnError` 与 `checkReleaseBuilds`；新增 Dependabot。
- 客户端：网络诊断改用参考中继真实提供的 `/__capabilities`；移除新闻模块遗留的 404 文案；POST 响应体限制 512 KiB；Telegram/PushPlus HTML 内容统一转义。
- 参考中继：WebSocket 升级默认拒绝带 `Origin` 的浏览器请求（可用 `ALLOWED_WS_ORIGINS` 放行）；路径 token 改为常量时间比较；未捕获异常后优雅停机并异常退出。
- 开源合规：补全 `NOTICE`、`THIRD_PARTY_NOTICES.md`、`docs/DATA_PROVENANCE.md`、`docs/PRIVACY.md`（DoH 与推送数据流）、`CONTRIBUTING.md`（贡献许可）、`CODE_OF_CONDUCT.md`、Issue 模板；补全 `.gitignore` 与 gitleaks 误报 allowlist。

- 参考中继：拒绝占位/弱/与 `CS_TOKEN` 相同的管理令牌；补齐上游响应体（1 MiB）与全局并发上限；收紧只读转发白名单（移除 `exchangeInfo` 全量、24hr 全市场和无 `symbol` 参数请求）；兼容 App 的 `/fapi/batch?symbols=A,B&fmt=2` 调用；限流对 IPv6 按 `/64` 聚合并给桶表加上限；只在可信对端后采信单个 `X-Real-IP`。
- Android：中继地址强制 HTTPS、拒绝 URL 中嵌入凭证/query，日志与诊断不再回显路径 token/userinfo；所有 HTTP 响应体统一限制 2 MiB；修复自定义中继现货请求丢失路径/端口、响应 symbol 可污染历史和批量解析忽略请求白名单的问题；修复 CSV 公式注入、旧明文推送凭证迁移、加密失败导致凭据字段丢失、公告深层 JSON 崩溃/更新不重显/截断误标已读/控制符伪造级别，并关闭 BootReceiver 的第三方广播暴露。
- 供应链：修复官方 Gradle Wrapper 并校验发行包 SHA-256；构建期对注入地址做转义与严格 HTTPS 校验；CI 的 Action 固定 commit SHA，密钥扫描前置并覆盖全历史；发布拆分为只读构建签名 job 与仅发布 job，增加签名/指纹校验和可用校验和文件。
- 新增自定义 gitleaks 规则，阻止测试/文档再次硬编码真实托管域名。

## 3.0.0

首个开源版本。

- 移除全部私有服务器地址、密钥、内部文档与历史构建产物，改为干净仓库。
- 新增 `cloud` / `selfhosted` 双 flavor 与构建期中继注入校验。
- 新增 `RelayConfig` 统一中继配置；无中继时核心功能直连、依赖中继页面明确提示。
- 删除新闻交易模块及参数、成交大单检测、大额挂单监控、持仓量变化检测、风险/波动/插针指标与模型实验室、急变模拟盘。
- 情绪改为行情页直接显示恐慌指数数值；背离雷达仅保留 2 小时；市场洞察仅保留价格、币安持仓量、资金费率。
- 删除自动诊断上报与局域网灯带桥接。
- 新增最小参考中继 `relay/` 与公开文档。
- 包名改为 `com.coinsentinel.oss` / `com.coinsentinel.oss.selfhosted`，与旧版 `com.coinsentinel` 完全隔离，不会覆盖安装。
- 删除新闻模块（事件/新闻/原文阅读/翻译/本地事件缓存）及唐奇安通道规则与 K 线通道叠加；保留 K 线蜡烛图、走势与回看。
- 背离雷达重新设计标题徽标、chip 图标与六类分组矢量图标。
- 软件名称统一为“币哨”，两个构建版本不再使用“自建”后缀。
- 默认服务版隐藏内置中继地址：设置页、诊断与状态文本只显示“默认服务”，用户仍可填写自己的中继覆盖默认服务。
- 新增服务器公告能力：中继提供公开读取与管理发布接口（管理员鉴权、限流、输入校验、原子持久化、审计），客户端启动/前台时拉取并用现有弹窗展示，不改布局；已读按 id 去重。
- 新增 `docs/ANNOUNCEMENTS.md` 与 `docs/ROADMAP.md`，补充左移质量门禁与任务分工。
