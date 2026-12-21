# 安全策略

## 报告漏洞

请通过 GitHub Security Advisory 私下报告，不要在公开 issue 中披露可利用细节、真实服务器地址或凭证。

## 范围

- Android 客户端（本仓库）
- 参考中继 `relay/`

## 基本要求

- 不要在 issue、PR、日志或截图中提交真实中继地址、token、keystore、`.env` 或用户凭证。
- 正式发布必须使用新生成的项目签名密钥，并开启 `COIN_SIGNING_STRICT=true`。
- 公共中继应按公开端点设计：独立部署、限流、接口白名单、隐藏源站，不依赖地址保密。
