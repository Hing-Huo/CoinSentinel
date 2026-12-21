# 贡献指南

- 提交前运行 `./gradlew :app:testSelfhostedDebugUnitTest`。
- 禁止提交真实中继地址、token、密钥、`.env`、keystore、用户数据或内部文档。
- 测试夹具只使用 `.test` / `.example` 保留域名。
- 新功能若依赖中继，必须在 `RelayConfig` 体系下工作，并在无中继时给出明确降级提示。
- 不要重新引入已删除模块（新闻交易、成交大单、大额挂单、持仓量变化检测、风险/波动/插针指标、自动诊断）。
