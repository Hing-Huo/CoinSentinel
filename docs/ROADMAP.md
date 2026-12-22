# 开发路线图（左移版）

原则：**先冻结契约与测试，再写实现；先小步可回滚，再谈重构**。现有 UI 与布局不改。

## 阶段 0：基线与护栏（当前）

- 冻结 UI：不修改 `res/layout/*.xml` 的现有结构；新能力用现有 `DialogTheme` / 弹窗或纯代码组件实现。
- 统一名称：两个构建版本对外都叫“币哨”，包名保持 `com.coinsentinel.oss` / `com.coinsentinel.oss.selfhosted`。
- 质量门禁：单测、release 构建、APK 包名/标签/敏感串扫描、relay Node 测试、依赖与 Secret 扫描全部前置到 PR/CI。
- 安全基线：默认服务地址不在 UI/日志/诊断暴露；管理员接口默认关闭，必须显式配置 token。

## 阶段 1：公告能力（本次）

1. 契约先行：`docs/ANNOUNCEMENTS.md`（已定义公共读取、管理员发布/删除、校验、限流、持久化）。
2. 服务端（`relay/`）：
   - 公共 `GET /announcements`；管理员 `POST/GET/DELETE /admin/announcements`；
   - Bearer token 常量时间比较、可选 IP 白名单、独立限流、16KB 请求体上限、严格字段校验、原子写盘、审计日志；
   - Node 内置 `node:test` 覆盖鉴权、校验、过期过滤、路径/ID 注入、限流、持久化。
3. 客户端（Android）：
   - 纯函数解析器 + 已读策略（可单测）；异步拉取失败静默；
   - `MainActivity.onStart` 触发，现有 `AlertDialog` 展示，不改布局 XML；
   - 已读 id 持久化，避免重复打扰。
4. 验证：Node 测试、Android 单测、双 flavor release 构建、APK 扫描。

## 阶段 2：稳定性与可观测性

- 服务端：结构化日志、健康检查、优雅停机、磁盘/公告数量上限告警。
- 客户端：公告拉取退避（失败不重试风暴）、可配置检查间隔、公告已读上限与清理。
- CI：relay 测试、Android 单测、APK 扫描、secret 扫描全部必过；release 增加产物校验。

## 阶段 3：代码减重（不改变 UI）

- 以「删死代码、收口公共层」为主，不做大爆炸重写：
  - 清理历史兼容遗留（旧告警类型/旧事件字段）并保留迁移测试；
  - 统一网络请求的超时/响应体上限/错误映射；
  - 拆分超大 Controller 时只做 move-only，并用截图/布局 ID 断言防回归。
- 每次重构必须保持：布局 ID 集合不变、主要页面截图不变、单测全绿。

## 任务分工

- 项目总管（主代理）：契约、路线图、集成、最终验证与发布把关。
- 服务端子代理：`relay/**`、`docs/ANNOUNCEMENTS.md`、`deploy/**`。
- 客户端子代理：公告数据/网络/展示新文件与 `MainActivity` 接入、对应单测。
- 复核子代理：只读安全复核（鉴权、限流、输入校验、地址泄露、UI 改动范围）。

## 左移检查清单

- [ ] 新接口先写契约与失败用例（未鉴权、超长、非法 id、过期、限流）。
- [ ] 先跑 Node/单测，再构建 APK；构建后扫描包名、标签、旧品牌、私有地址。
- [ ] 不改布局 XML；新增弹窗登记 `trackDialog`，防止 Activity 销毁泄漏。
- [ ] 管理 token 不入库、不进 APK、不进日志。
