# 安全策略

## 报告漏洞

请通过 GitHub Security Advisory（仓库 Security 页的 “Report a vulnerability”）私下报告，
不要在公开 issue 中披露可利用细节、真实服务器地址或凭证。维护者应保持私密漏洞报告功能开启。

请在报告中尽量提供：受影响的版本/文件、复现步骤、影响评估，以及不包含真实凭证或用户数据的验证样例。

## 范围

- Android 客户端（本仓库）
- 参考中继 `relay/` 与示例部署配置 `deploy/`

## 基本要求

- 不要在 issue、PR、日志或截图中提交真实中继地址、token、keystore、`.env` 或用户凭证。
- 正式发布必须使用新生成的项目签名密钥，并开启 `COIN_SIGNING_STRICT=true`；
  发布流水线会强制校验签名证书指纹（`COIN_SIGNING_CERT_SHA256`）并对全历史做密钥扫描。
- 公共中继应按公开端点设计：独立部署、限流、接口白名单、隐藏源站、配置 `ALLOWED_WS_ORIGINS`，
  不依赖地址保密。
- 自建或发布前请检查 `deploy/.env.example`、`docs/SELF_HOSTING.md` 与 `docs/ANNOUNCEMENTS.md` 的安全清单。
