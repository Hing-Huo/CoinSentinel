# 贡献指南

## 许可

向本仓库提交贡献（包括 Issue 中的代码片段、Pull Request、补丁和文档）即表示你同意：
你的贡献按 **Apache License 2.0** 授权，并适用与本项目相同的条款；你有权按该许可提交这些内容。

## 提交前检查

- 提交前运行 `./gradlew :app:testSelfhostedDebugUnitTest`，中继改动运行 `cd relay && npm test`。
- 禁止提交真实中继地址、token、密钥、`.env`、keystore、用户数据或内部文档。
- 测试夹具只使用 `.test` / `.example` 保留域名和明显的测试占位 token。
- 新功能若依赖中继，必须在 `RelayConfig` 体系下工作，并在无中继时给出明确降级提示。
- 修改 `rules/coinsentinel-preset.json` 时必须同步 `app/src/main/assets/coinsentinel-preset.json`，
  并同步更新 `rules/coinsentinel-preset.md` 的说明（CI 会校验两份 JSON 一致）。
- 不要重新引入已删除模块（新闻交易、成交大单、大额挂单、持仓量变化检测、风险/波动/插针指标、自动诊断）。
- 提交信息建议使用 `feat:` / `fix:` / `docs:` / `security:` / `chore:` 前缀，并保持单一变更主题。
- 代码风格遵循 Kotlin 官方风格；Java/Kotlin 文件使用 UTF-8 与 LF。
