# 视角清单 3：测试真实性与可观测性（Test Strategy & Observability）

对齐依据：`docs/code-review-sop.md` Step 6~7 与 `docs/backend-coding-standards.md` 第 6.3 / 7 节。
注意：不对 `backend/src/test/java` 执行 Checkstyle 或代码风格细节审查，仅审查测试覆盖与断言真实性。

## 1. 测试覆盖与真实性（Step 6）

- `[P0]` 新增或修改的核心业务主流程是否缺少自动化测试覆盖。
- `[P0]` 本次变更引入的关键边界（空值、极值、非法状态、并发/幂等冲突、错误码返回）是否缺少对应测试。
- `[P0]` 缺陷修复是否缺少能够复现原问题的回归用例。
- `[P0]` 断言是否验证真实输出、状态变更或数据库持久化结果；是否存在无断言测试或仅校验内部调用次数的脆弱测试。
- `[P0]` 内部依赖（PostgreSQL 隔离 Schema + Flyway、Redis、MinIO、Qdrant 及模块间 Service / Mapper）是否被虚假替身绕过而未走真实集成测试（外部第三方 HTTP API 允许使用 `com.sun.net.httpserver.HttpServer` 协议桩）。
- `[P0]` 涉及核心主流程、权限边界、多阶段编排或外部接口契约变更时，是否缺少文档驱动的端到端（E2E）验证记录或明确说明。
- `[P1]` Flyway 迁移脚本是否说明了历史数据回填兼容性与验证结果。

## 2. 日志、脱敏与监控（Step 7）

- `[P0]` 日志中是否输出密码、API Key、访问令牌、Session Cookie、`Authorization` 头、完整用户隐私输入或未脱敏敏感请求体。
- `[P1]` 日志是否采用 SLF4J 参数化格式（`log.info("event_name key={}", value)`），是否存在字符串拼接构建日志。
- `[P1]` 关键链路日志是否携带可关联上下文（`trace_id`、`run_id`、`session_id` 或业务主键）。
- `[P1]` 日志级别是否准确：`ERROR` 仅用于需要人工关注或告警的故障；预期内校验失败用 `WARN`/`INFO`；禁止高频循环内打印 `INFO`/`DEBUG`。
- `[P1]` 新增核心接口、异步任务、外部调用或 AI 链路是否缺少关键指标埋点（耗时、错误率、队列积压、模型名称/Token 消耗/TTFT/工具调用成功率）或必要的故障排查信号。
