> [!NOTE] 历史归档文档：后端内嵌的 `com.athena.eval` 模块与 `eval_*` 表已移除，评测能力已迁移至独立 `eval/` 子项目。

# Athena Backend 编码规范逐模块审计报告

- **审计对象**：`backend/src/main/java/com/athena/*` 及 `backend/src/test/java/com/athena/*`（共 26 个顶层模块）
- **审计日期**：2026-12-12
- **对照编码规范**：
  1. **架构与控制流**：遵循高内聚、低耦合原则；优先采用线性控制流，避免深层嵌套。
  2. **接口与参数**：显式暴露内部状态与参数，仅在面向用户的外部接口设置默认值。
  3. **代码与静态约束**：保持代码自解释，不编写文档与解释性注释，仅保留少量阐明设计动因（Why）的注释；以静态检查（Lint）替代人为约定。
  4. **测试策略**：单元测试禁用 Mock，统一采用集成测试模式（允许启动辅助服务）；执行完整的文档驱动端到端（E2E）测试。

## 1. 全局量化总览

| 维度 | 现状指标 | 门禁基线状态 |
| :--- | :--- | :--- |
| 模块与规模 | 26 个顶层业务/基础包；**0 个文件**超过 600 行（原 25 个全部清零，全仓最大文件 599 行） | 已通过 `checkstyle.xml`（`FileLength ≤ 600`）零违规锁定 |
| 控制流与复杂度 | 全后端 26 个模块圈复杂度与嵌套全面达标（`run` 原 9 层嵌套与 334 行 `RunExecutor.execute` 均已拆平，最大花括号深度 ≤ 7）；Checkstyle 存量豁免 **0 个文件**（原 71 个 / 202 处违规全部清零） | `backend/config/checkstyle/checkstyle-suppressions.xml` 已清空（0 条豁免），`mvn compile checkstyle:check` 0 违规 |
| 模块耦合与循环依赖 | **0 对双向包级循环依赖**（原 14 对全部清零），强连通分量（SCC）降至 **0 条循环依赖边**（原 120 条，全后端 26 个顶层模块达成严格 DAG） | 已通过 `ArchitectureGuardrailTest` + `legacy-cycle-edges-baseline.txt`（空基线）锁定 |
| 接口与参数默认值 | 外部 Controller 合计 48 处 `@RequestParam(defaultValue=...)`；全仓 26 个模块内部 `DEFAULT_*` 隐式默认值均已上移至 `*Properties` 外部配置边界并按最小配置切片注入，核心运行时状态显式暴露 | 全后端 26 个模块均已收敛完成 |
| 注释与静态约束 | 按确认保留业务模块现有 Javadoc/Why 注释（基础模块已清理冗余 What-Javadoc）；已接入 Java Lint 与后端 CI | 已落地 `maven-checkstyle-plugin:3.6.0` + `archunit-junit5:1.3.0` + `.github/workflows/backend-ci.yml` |
| 测试策略 | 共 165 个存量测试类，ArchUnit 字节码门禁基线已彻底清零至 **0 个类**（原 119 个含 Mockito / `java.lang.reflect.Proxy` / MockWebServer 依赖的测试类已全部移除上述三类依赖并迁移为真实集成测试，覆盖全部 26 个模块；部分用例仍保留少量手写轻量替身，如 `RecordingRunExecutor`），另余后端文档驱动 E2E 套件待建 | 已通过 `TestStrategyGuardrailTest` + `legacy-mock-tests-baseline.txt`（空基线）锁定 |

## 2. 全后端 26 个模块总览表

| 模块 | 文件/行数 | 最大文件（行） | 最大嵌套（层） | 循环依赖对 | 注释占比 | 测试（Mock/总数） |
| :--- | :--- | :--- | :--- | :--- | :--- | :--- |
| `run` 🚧 | 65 / 14,989 | `SessionHistoryRecallService` (599) | 7 | 无 | 3.7% | 0 / 27 |
| `eval` 🚧 | 60 / 9,187 | `EvalSessionImportService` (587) | 7 | 无 | 2.6% | 0 / 18 |
| `knowledge` ✅ | 45 / 8,756 | `KnowledgeSearchService` (590) | 6 | 无 | 6.2% | 0 / 24 |
| `tool` ✅ | 24 / 5,792 | `BuiltinToolExecutor` (558) | 5 | 无 | 2.6% | 0 / 15 |
| `llm` ✅ | 19 / 3,306 | `ModelProfileService` (528) | 5 | 无 | 4.9% | 0 / 6 |
| `skill` ✅ | 21 / 4,242 | `SkillModels` (538) | 5 | 无 | 4.2% | 0 / 9 |
| `mcp` ✅ | 12 / 3,295 | `McpConfigValidator` (597) | 5 | 无 | 3.8% | 0 / 3 |
| `org` ✅ | 16 / 2,621 | `FeishuClient` (541) | 5 | 无 | 3.9% | 0 / 4 |
| `memory` ✅ | 9 / 2,416 | `MemoryService` (556) | 5 | 无 | 4.2% | 0 / 4 |
| `file` ✅ | 8 / 1,521 | `SessionFileService` (568) | 5 | 无 | 3.1% | 0 / 4 |
| `subagent` ✅ | 7 / 1,395 | `SubagentService` (507) | 5 | 无 | 3.2% | 0 / 3 |
| `sandbox` ✅ | 7 / 1,652 | `LocalProcessSandboxClient` (449) | 5 | 无 | 4.4% | 0 / 7 |
| `access` ✅ | 10 / 1,219 | `AccessPolicyService` (489) | 4 | 无 | 7.0% | 0 / 2 |
| `auth` ✅ | 9 / 1,600 | `AuthService` (582) | 5 | 无 | 6.5% | 0 / 4 |
| `security` ✅ | 11 / 1,086 | `UploadAdmissionFilter` (327) | 6 | 无 | 9.0% | 0 / 8 |
| `project` ✅ | 6 / 654 | `ProjectService` (310) | 5 | 无 | 6.8% | 0 / 3 |
| `session` ✅ | 6 / 732 | `SessionService` (325) | 5 | 无 | 8.0% | 0 / 2 |
| `message` ✅ | 14 / 1,168 | `MessageModels` (202) | 6 | 无 | 7.0% | 0 / 3 |
| `preference` ✅ | 10 / 747 | `PreferenceService` (218) | 5 | 无 | 6.9% | 0 / 2 |
| `systemprompt` ✅ | 8 / 601 | `SystemPromptService` (265) | 4 | 无 | 6.7% | 0 / 2 |
| `config` ✅ | 37 / 2,124 | `AthenaProperties` (218) | 3 | 无 | 0.7% | 0 / 6 |
| `maintenance` 🚧 | 3 / 492 | `DatabaseMaintenanceScheduler` (205) | 5 | 无 | 1.0% | 0 / 2 |
| `cli` ✅ | 1 / 446 | `OpsCliRunner` (446) | 5 | 无 | 0.7% | 0 / 2 |
| `storage` ✅ | 1 / 309 | `ObjectStorageService` (309) | 5 | 无 | 0.0% | 0 / 1 |
| `common` ✅ | 9 / 371 | `PromptBoundarySanitizer` (125) | 5 | 无 | 0.0% | 0 / 4 |
| `web` ✅ | 3 / 151 | `GlobalExceptionHandler` (92) | 4 | 无 | 7.9% | 0 / 2 |

> 注：表中 `Mock` 列统计与 `TestStrategyGuardrailTest` 门禁口径一致，仅涵盖 Mockito、MockWebServer 与 `java.lang.reflect.Proxy` 三类依赖；不含少量用于局部状态或回调捕获的手写轻量替身（如 `RecordingRunExecutor`）。

## 3. 逐模块详细分析

### 第一梯队：核心编排与重计算模块（5 个）

#### 3.1 `run`（65 文件 / 14,989 行）— 🚧 核心整改完成，待补文档驱动 E2E（2026-12-14）
- **架构与控制流（已符合）**：将原 6 个超 600 行上帝类与高复杂度热点全面拆解至 ≤ 600 行且圈复杂度 ≤ 15（最大文件 `SessionHistoryRecallService` 599 行，最大花括号深度 7 层，全局超 600 行文件 6 → 0）：抽离 `RunResponseProjector`、`RunSubmissionSupport`、`RunInteractionSupport`、`RunStreamReplaySupport`、`RunContextCompressionSupport`、`RunContextMessageSupport`、`RunContextPromptSupport`、`RunExecutorFinalizer`、`RunExecutorLlmSupport`、`ToolRoundExecutionSupport`、`SubagentDispatchSupport`、`SubagentTerminalSupport` 等包级协作者，彻底移除 `checkstyle-suppressions.xml` 中最后 9 条 `run` 豁免（全局豁免 9 → 0，`mvn compile checkstyle:check` 0 违规），全仓严格保持 0 环路 DAG；集成测试验证过程中同步定位并修复了 `RunInteractionSupport.applyToolApprovalDecision` 审批沙盒工具前未回填 `run_snapshots` 快照导致 `input_file_ids` 缺失引发 `sandbox_approval_hash_mismatch` 的真实缺陷。
- **接口与参数（已符合）**：消除 `run` 模块全部 `AthenaProperties` 全量注入并收敛为最小配置切片（`RunStreamProperties`、`RunWorkerProperties`、`LlmProperties`、`ToolProperties`）；将原内部 `DEFAULT_*` 默认值上移至 `*Properties` 外部配置边界，两处上下文预算入口全部接入 `ContextBudgetCalculator.computeBudget(runtime, policy, llmProperties)`；在 `RunWorkerScheduler`、`ToolFailureCircuitBreaker` 等组件显式暴露只读运行状态查询接口；7 处 `defaultValue` 仅保留在 `RunController` 外部接口边界。
- **代码与静态约束（按确认保留）**：按用户要求保留现有生产代码 Javadoc/注释，Checkstyle 0 违规。
- **测试策略（集成测试已符合，待补文档驱动 E2E 套件）**：彻底移除 `run` 模块全部 22 个存量测试类的 Mockito / `java.lang.reflect.Proxy` / MockWebServer 依赖（叠加原有 5 个无该类依赖的单测，门禁统计 0 / 27，全局门禁基线 22 → 0，全后端 26 个模块实现上述三类依赖清零；部分用例仍保留少量手写轻量替身，如 `RunWorkerSchedulerTest` 中的 `RecordingRunExecutor` 与 `RunExecutorTest` 中的 `TestToolExecutionBridge`）；新增 `RunIntegrationTestSupport`（真实 PostgreSQL 隔离 Schema + Flyway + MyBatis-Plus + Spring `@EnableTransactionManagement` + 真实 Redis Streams + 本地 JDK `HttpServer` SSE OpenAI 桩 + `MockMvc`），完整验证 11 个 HTTP 端点、Run 创建/幂等/冲突/取消/重试/工具审批与沙盒 SHA-256 校验、SSE 断线重连/游标回放/背压、上下文组装与压缩摘要、并行工具执行/取消中断/软硬熔断、子智能体派发/配额/终态收敛/级联取消及 Worker 调度/租约续期/优雅停机（`com.athena.run.**.*Test` 全部 27 个测试类、107 个用例 100% 通过，0 失败、0 错误、0 跳过；支持 `-Dathena.it.require-postgres=true -Dathena.it.require-redis=true` 强制执行）。验收缺口：后端文档驱动 E2E 套件尚未建设与执行，因此暂不标为全部完成。

#### 3.2 `eval`（60 文件 / 9,187 行）— 🚧 核心整改完成，待补文档驱动 E2E（2026-12-14）
- **架构与控制流（已符合）**：抽离包级协作者 `EvalRunSummarySupport`（442 行）、`EvalTrialContextSupport`（497 行）与 `EvalReportExportSupport`（372 行），将 `EvalRunService`（778 → 517 行）、`EvalTrialRunner`（762 → 565 行）与 `EvalReportService`（641 → 354 行）全部瘦身至 600 行以内（模块最大文件为 `EvalSessionImportService` 587 行，全局超 600 行文件 9 → 6，仅余 `run`）；拆平 `LlmJudgeGrader`、`RuleGraderEvaluator`、`EvalCaseValidator`、`EvalDatasetExchangeService`、`EvalDatasetService`、`EvalReportService`、`EvalRunService`、`EvalSessionImportService`、`EvalTrialRunner` 全部 9 个豁免文件至圈复杂度 ≤ 15，移除 `checkstyle-suppressions.xml` 中全部 9 条 `eval` 豁免（全局豁免 18 → 9，仅余 `run`），无循环依赖；同步修复 `EvalReportExportSupport.renderJUnitXml` 中 `<testsuite>` 属性多余引号缺陷及执行阶段轨迹汇总跨截止时间漏判超时的问题。
- **接口与参数（已符合）**：将 `EvalTrialRunner` 与 `EvalWorkerScheduler` 的 `AthenaProperties` 全量注入收敛为最小配置切片 `EvalProperties`，在 `EvalWorkerScheduler` 显式暴露 `isRunning()`/`getConfig()` 状态查询方法；7 处 `defaultValue` 仅保留在 `EvalAdminController` 外部接口边界。
- **代码与静态约束（按确认保留）**：按用户要求保留现有生产代码 Javadoc/注释，Checkstyle 0 违规。
- **测试策略（集成测试已符合，待补文档驱动 E2E 套件）**：彻底移除 `EvalGraderEngineTest`、`EvalDatasetExchangeServiceTest`、`EvalHumanReviewTest`、`EvalMemoryIsolationTest`、`EvalReportServiceTest`、`EvalRunBudgetTest`、`EvalSessionImportServiceTest`、`EvalTrialRunnerAttachmentTest`、`EvalTrialRunnerSubagentTest`、`EvalTrialRunnerTwoPhaseTest` 与 `EvalWorkerSchedulerTest` 全部 11 个测试类的 Mockito 替身（叠加原有 7 个无替身单测，替身 0 / 18，全局基线 33 → 22）；新增 `EvalIntegrationTestSupport` 与 `EvalWorkerTestHelper`，基于真实 PostgreSQL 隔离 Schema + Flyway + MyBatis-Plus + Spring `@EnableTransactionManagement` + 真实 MinIO + 本地 JDK `HttpServer`（OpenAI Judge / Qdrant 哨兵）完整验证规则与 LLM Judge 评分、数据集 JSON/YAML 双向交换、人工复核一致性、评测记忆隔离与零 Qdrant 交互、JUnit XML/Markdown 报告与成本聚合、预算熔断、会话导入脱敏、附件克隆、子智能体驱动、执行超时判定与两阶段调度/数据库异常恢复/孤儿回收（全部 18 个测试类、56 个用例通过，0 失败、0 错误，支持 `-Dathena.it.require-postgres=true -Dathena.it.require-minio=true` 强制执行）。验收缺口：后端文档驱动 E2E 套件尚未建设与执行，因此暂不标为全部完成。

#### 3.3 `knowledge`（45 文件 / 8,756 行）— ✅ 已完成（2026-12-14）
- **架构与控制流（已符合）**：抽离包级协作者 `TikaDocumentExtractor`（426 行）、`KnowledgeDocumentPersistenceSupport`（382 行）与 `KnowledgeJobExecutor`（565 行），将 `DocumentParserService`（799 → 534 行）、`KnowledgeDocumentService`（737 → 447 行）与 `KnowledgeWorkerScheduler`（764 → 423 行）全部瘦身至 600 行以内（模块最大文件为 `KnowledgeSearchService` 590 行，全局超 600 行文件 12 → 9）；拆平 `QdrantClient`、`RemoteEmbeddingClient`、`RemoteOcrClient`、`RemoteRerankClient`、`KnowledgeController`、`ChineseTokenizer`、`TextChunker`、`KnowledgeReindexService`、`KnowledgeSearchService`、`KnowledgeService` 等全部 12 个豁免文件至圈复杂度 ≤ 15 且最大嵌套 ≤ 6 层，移除 `checkstyle-suppressions.xml` 中全部 12 条 `knowledge` 豁免（全局豁免 30 → 18），无循环依赖。
- **接口与参数（已符合）**：将全部 7 处 `AthenaProperties` 全量注入收敛为最小配置切片（`QdrantProperties`、`EmbeddingProperties`、`OcrProperties`、`RerankProperties`、`KnowledgeWorkerProperties`）；在 `KnowledgeWorkerProperties` 与 `RerankProperties` 外部配置边界承接默认参数并移除 `KnowledgeModels` / `RemoteRerankClient` 内部 `DEFAULT_*` 隐式默认值；在 `KnowledgeWorkerScheduler` 显式暴露 `isRunning()`/`getConfig()`，在 `QdrantClient` 显式暴露 `isInitialized()`/`getCollection()`；核验 `KnowledgeBaseEntity.ownerDepartmentId` 已具备 `@TableField(updateStrategy = FieldStrategy.ALWAYS)`；4 处 `defaultValue` 仅保留在 `KnowledgeController` 外部接口边界。
- **代码与静态约束（按确认保留）**：按用户要求保留现有生产代码 Javadoc/注释，Checkstyle 0 违规。
- **测试策略（已符合）**：彻底移除 `QdrantClientTest`、`RemoteEmbeddingClientTest`、`RemoteRerankClientTest`、`ChunkLocatorTest`、`TextChunkerTest`、`DocumentParserServiceTest`、`DocumentParserServiceExtendedTest`、`DocumentParserServiceMoreTest`、`KnowledgeIndexServiceTest`、`KnowledgeReindexServiceTest`、`KnowledgeSearchHookImplTest`、`KnowledgeLifecyclePgIntegrationTest`、`QdrantRealIntegrationTest`、`KnowledgeControllerTest`、`KnowledgeControllerExtendedTest`、`KnowledgeServiceTest`、`KnowledgeServiceExtendedTest`、`KnowledgeDocumentServiceTest`、`KnowledgeSearchServiceTest` 与 `KnowledgeWorkerSchedulerTest` 全部 20 个测试类的 Mockito / MockWebServer 替身（叠加原有 4 个无替身测试，替身 0 / 24，全局基线 53 → 33）；新增 `LocalHttpTestServer` 与 `KnowledgeIntegrationTestSupport` 基于真实 PostgreSQL 隔离 Schema + Flyway + MyBatis-Plus + Spring `@EnableTransactionManagement` + 真实 MinIO + 真实 Qdrant 隔离 Collection + 本地 JDK `HttpServer`（Embedding/Rerank）+ `MockMvc` 完整验证文档解析切片、对象存储上传下载、幂等与配额、版本替换与重试、异步 Worker 调度/补偿/清理、Qdrant 混合检索与 Rerank 降级以及 Controller 真实 HTTP 链路（91 个用例中 89 通过、0 失败、0 错误，2 个环境变量门控基准测试按预期跳过，支持 `-Dathena.it.require-postgres=true -Dathena.it.require-minio=true -Dathena.it.require-qdrant=true` 强制执行）。

#### 3.4 `tool`（24 文件 / 5,792 行）— ✅ 已完成（2026-12-13）
- **架构与控制流（已符合）**：在 `com.athena.tool.runtime` 抽离运行期 SPI 契约（`ToolExecutionBridge`、`ToolOptions`、`RetrievalOptions`、`ToolRunView`、`ToolRunResolver`、`SessionHistoryRecallPort`），并由 `run` 模块提供 `RunEntityToolRunResolver` 与 `SessionHistoryRecallService` 实现，彻底斩断全仓最后一对双向包级循环依赖 `tool <-> run`（全局环路对 1 → 0，SCC 边 2 → 0，全后端 26 个顶层模块达成严格 DAG）；抽离 `SkillToolProjectionSupport`（276 行）与 `ToolSchemaNormalizer`（237 行），将 `SkillToolProvider`（686 → 521 行）瘦身至 600 行以内，拆平 `ToolArgumentsValidator.normalizeWalk`（原 CC 48）、`BuiltinCoreToolProvider`、`BuiltinToolExecutor`、`McpIdentityArgumentBinder`、`McpToolProvider`、`ToolApprovalFormatter`、`ToolGovernanceService`、`ToolRetryPolicy` 等全部 8 个豁免文件至 CC ≤ 15 且最大嵌套 ≤ 5 层，移除 `checkstyle-suppressions.xml` 中全部 8 条 `tool` 豁免（全局豁免 38 → 30，超 600 行文件 13 → 12）；同步修复 `McpToolEntity` 在 MyBatis-Plus 默认 `NOT_NULL` 策略下无法通过 PATCH 显式清空 `display_name`、`approval_summary_template`、`parameter_labels`、`result_labels` 为 `NULL` 的缺陷（补充 `@TableField(updateStrategy = FieldStrategy.ALWAYS)`）。
- **接口与参数（已符合）**：在 `ToolProperties` 外部配置边界补充历史回查默认参数，移除 `tool` 内部 `DEFAULT_*` 隐式默认值；将 `AthenaProperties` 全量注入统一收敛为最小配置切片（`SecurityProperties`、`ToolProperties`、`SandboxProperties`）；在 `ToolArgumentsValidator` 显式暴露 `schemaCache` 只读状态查询接口；4 处 `defaultValue` 仅保留在 `ToolController` 外部接口边界。
- **代码与静态约束（按确认保留）**：按用户要求保留现有生产代码 Javadoc/注释，Checkstyle 0 违规。
- **测试策略（已符合）**：彻底移除 `ToolGovernanceServiceTest`、`ToolGovernanceServiceExtendedTest`、`ToolControllerTest`、`McpIdentityArgumentBinderTest`、`McpIdentityArgumentBinderExtendedTest`、`BuiltinToolExecutorTest`、`BuiltinToolExecutorExtendedTest`、`AthenaToolExecutionBridgeTest` 与 `AthenaToolExecutionBridgeExtendedTest` 全部 9 个测试类的 Mockito 替身（叠加原有 6 个无替身单测，替身 0 / 15，全局基线 62 → 53）；新增 `ToolIntegrationTestSupport` 基于真实 PostgreSQL 隔离 Schema + Flyway + MyBatis-Plus + Spring `@EnableTransactionManagement` + 真实 MinIO + 真实 `LocalProcessSandboxClient` + 真实 `/bin/sh` JSON-RPC 2.0 Stdio MCP 子进程 + `MockMvc` 完整验证工具治理 CRUD、身份参数绑定与越权防护、内置文件/记忆/历史回查、沙盒脚本与技能包执行、MCP 权限实时复核与瞬态超时重试（全部 68 个用例通过，支持 `-Dathena.it.require-postgres=true -Dathena.it.require-minio=true` 强制执行）。

#### 3.5 `llm`（19 文件 / 3,306 行）— ✅ 已完成（2026-12-13）
- **架构与控制流（已符合）**：抽离包级协作者 `LlmModelValidator`（421 行）、`OpenAiStreamSupport`（390 行）与 `ModelProfileSupport`（161 行），将 `LlmModels`（787 → 491 行）、`OpenAiStreamingClient`（696 → 471 行）与 `ModelProfileService`（630 → 528 行）全部瘦身至 600 行以内；彻底拆平 `OpenAiStreamingClient` 流式工具参数解析处的全后端最深 11 层花括号嵌套（降至 ≤ 5 层，全局最深嵌套降至 `RunStreamService.java:237` 的 9 层），并将 `ModelProfileService.mergeAndValidatePatch` 圈复杂度由 19 降至 1；移除 `checkstyle-suppressions.xml` 中全部 3 条 `llm` 豁免（全局豁免 41 → 38，超 600 行文件 16 → 13），无循环依赖；同步修复模型配置 PATCH 显式清空 `temperature`、`scenario_label`、`scenario_description` 后未落库 `NULL` 的缺陷（在 `LlmModelProfileVersionEntity` 补充 `@TableField(updateStrategy = FieldStrategy.ALWAYS)`）。
- **接口与参数（已符合）**：新增 `LlmProperties` 外部配置切片并挂载至 `AthenaProperties` / `AthenaPropertiesConfig`，承接上下文压缩 6 项默认参数（`defaultTriggerTokens`、`defaultTriggerRatio`、`defaultRecentRatio`、`defaultRecentTokenCap`、`defaultSummaryRatio`、`defaultSummaryTokenCap`）与取消轮询间隔（`cancelPollIntervalMillis`），移除 `LlmModels` 与 `OpenAiStreamingClient` 内部全部 7 个 `DEFAULT_*` 硬编码常量；`ModelProfileService`（改用 `McpProperties` + `LlmProperties` 最小切片，保留 `AthenaProperties` 兼容构造）在读写压缩策略时直接读取 Spring 绑定的 `LlmProperties` 并暴露 `getLlmProperties()`；`ContextBudgetCalculator` 新增三参 `computeBudget(runtime, policy, LlmProperties)` 重载（当前 `run` 模块两处上下文预算入口仍调用双参兼容重载并回退至默认 `new LlmProperties()`，待 `3.1 run` 整改时接入注入配置）；`OpenAiStreamingClient` 以 `LlmProperties.cancelPollIntervalMillis` 作为默认取消轮询间隔并暴露 `getCancelPollInterval()`，而主 Run 在 `RunExecutor` 中使用 `athena.workers.run.cancel-poll-seconds`（默认 1 秒），运行时缺少 Run 工作线程配置对象时才使用 `LlmProperties`。
- **代码与静态约束（按确认保留）**：按用户要求保留现有生产代码 Javadoc/注释，Checkstyle 0 违规。
- **测试策略（已符合）**：彻底移除 `OpenAiStreamingClientTest`（MockWebServer → 本地 JDK `HttpServer`）、`ModelProfileServiceTest`、`ModelProfileServiceExtendedTest`、`ModelProfileServiceUpdateTest` 与 `LlmControllerTest` 全部 5 个测试类的 Mockito / MockWebServer 替身（叠加已无替身的 `TokenCounterTest`，替身 0 / 6，全局基线 67 → 62）；新增 `LlmPostgresTestSupport` 基于真实 PostgreSQL 隔离 Schema + Flyway + MyBatis-Plus + Spring `@EnableTransactionManagement` + 真实 `SecretCipher` + `MockMvc` 完整验证模型配置 CRUD、加密密钥存储、乐观锁/版本回滚、默认模型切换与管理端 HTTP 链路（本地无 PostgreSQL 时按 `Assumptions` 跳过，CI `-Dathena.it.require-postgres=true` 强制执行）。

### 第二梯队：核心业务域模块（8 个）

#### 3.6 `skill`（21 文件 / 4,242 行）— ✅ 已完成（2026-12-13）
- **架构与控制流（已符合）**：在 `com.athena.common` 新增 `JsonSchemaArgumentsValidator` 共享契约接口并由 `ToolArgumentsValidator` 实现，`SkillScriptExecutor` 改用接口注入，彻底切断 `skill -> tool` 依赖（全局环路对 2 → 1，仅余 `tool <-> run`；SCC 边 5 → 2，`skill` 完全退出强连通分量，`tool <-> skill` 双向环解除）；抽离包级协作者 `SkillPersistenceSupport`（435 行）将 `SkillService` 由 925 行瘦身至 537 行；拆平 `MarkdownSkillParser.parseUploadedMarkdown`、`SkillPackageService.validateZipBytes` 与 `SkillScriptExecutor.executeScript` 深层嵌套（最大嵌套降至 5 层，圈复杂度 ≤ 15）；清理 `SkillExecutionEntity` 冗余自导入与 `PersonalSkillService` / `SkillService` 无用导入，移除 `checkstyle-suppressions.xml` 中全部 6 条 `skill` 豁免（全局豁免 47 → 41，超 600 行文件 17 → 16）；同步修复管理端配置更新清空 `starter_prompt` 时旧值残留的缺陷（`SkillConfigurationRequest` 区分省略与显式 `null`/空串清空，且 `SkillEntity.starterPrompt` 补充 `@TableField(updateStrategy = FieldStrategy.ALWAYS)` 持久化 `NULL`）。
- **接口与参数（已符合）**：在 `SkillProperties` 外部配置边界新增 `executionTimeoutSeconds`（默认 `60`）与 `maxZipCompressionRatio`（默认 `200.0`），移除 `SkillScriptExecutor`（`DEFAULT_TIMEOUT`）与 `SkillPackageService`（`DEFAULT_MAXIMUM_RATIO`）内部硬编码默认常量；两类统一改用 `@Autowired` 注入最小配置切片 `SkillProperties`（消除 `AthenaProperties` 全量依赖），并显式暴露 `getExecutionTimeout()` 与 `getMaxCompressionRatio()`；4 处 `defaultValue` 仅保留在 `SkillController` 外部接口边界。
- **代码与静态约束（按确认保留）**：按用户要求保留现有生产代码 Javadoc/注释，Checkstyle 0 违规。
- **测试策略（已符合）**：彻底移除 `SkillPackageServiceTest`、`SkillScriptExecutorTest`、`SkillScriptExecutorExtendedTest`、`SkillServiceTest`、`SkillServiceExtendedTest`、`SkillControllerTest` 与 `SkillControllerExtendedTest` 全部 7 个测试类的 Mockito 替身（叠加已无替身的 `MarkdownSkillParserTest` / `MarkdownSkillParserExtendedTest`，替身 0 / 9，全局基线 74 → 67）；新增 `SkillIntegrationTestSupport` 基于真实 PostgreSQL 隔离 Schema + Spring `@EnableTransactionManagement` + 真实 MinIO + 真实 `LocalProcessSandboxClient` / 本地 JDK `HttpServer` + 真实 `ToolArgumentsValidator` + `MockMvc` 完整验证 ZIP 安全校验与打包、脚本真实沙箱执行与产物/日志持久化、管理员/部门/个人技能全生命周期、乐观锁版本冲突及管理端/用户端 HTTP 链路（本地无 PG/MinIO 时按 `Assumptions` 跳过，CI `-Dathena.it.require-postgres=true -Dathena.it.require-minio=true` 强制执行）。

#### 3.7 `mcp`（12 文件 / 3,295 行）— ✅ 已完成（2026-12-13）
- **架构与控制流（已符合）**：将 `ToolSideEffectLevel` 从 `com.athena.tool.enums` 迁入 `com.athena.common.enums` 并在 `McpModels` 新增 `McpServerToolResponse` / `McpServerToolListResponse`（保持 HTTP JSON 契约完全一致），彻底切断 `mcp -> tool` 依赖（全局环路对 3 → 2，SCC 边 8 → 5，`mcp` 完全退出强连通分量，`tool <-> mcp` 双向环解除）；抽离 `McpConfigValidator`（597 行）与 `McpServerToolSyncSupport`（399 行），将 `McpModels`（948 → 570 行）与 `McpService`（863 → 541 行）瘦身至 600 行以内，并拆分 `McpServerConfigDeserializer`、`McpServerPatchRequest.fromJsonNode` 及 `McpTransportClient`（571 行）的 `buildClient`/`mapTransportException`，清理无用导入，移除 `checkstyle-suppressions.xml` 中全部 3 条 `mcp` 豁免（全局豁免 50 → 47，超 600 行文件 19 → 17）；同步修复 `discover` / `callTool` 中初始化与多页 `tools/list` 各自重置超时的问题，统一共享单一总截止时间。
- **接口与参数（已符合）**：在 `McpProperties` 外部配置边界新增 `deadlineSeconds`（默认 `30`，作用于整次发现或调用的总截止时间）与 `maxResponseBytes`（默认 `2 MiB`，仅作用于 Streamable HTTP 响应体上限，Stdio 传输不适用该限制），移除 `McpTransportClient` 内部 `DEFAULT_DEADLINE` / `DEFAULT_MAX_RESPONSE_BYTES` 硬编码；`McpTransportClient` 与 `McpService` 改用 `@Autowired` 注入最小配置切片 `McpProperties`（保留 `AthenaProperties` 兼容构造），并显式暴露 `getDeadline()`、`getMaxResponseBytes()` 与 `getAllowedStdioBaseEnvNames()`。
- **代码与静态约束（按确认保留）**：按用户要求保留现有生产代码 Javadoc/注释，Checkstyle 0 违规。
- **测试策略（已符合）**：彻底移除 `McpTransportClientTest`、`McpServiceTest` 与 `McpControllerTest` 全部 3 个测试类的 Mockito / MockWebServer 替身（替身 0 / 3，全局基线 77 → 74）；`McpTransportClientTest` 改用本地 JDK `HttpsServer`（自签名回环 TLS）验证传输、重定向拦截、响应上限与超时，`McpServiceTest` 与 `McpControllerTest` 通过 `McpPostgresTestSupport` 对接真实 PostgreSQL 隔离 Schema + Spring `@EnableTransactionManagement` + 真实 `AccessPolicyService` + 真实 `/bin/sh` JSON-RPC 2.0 Stdio MCP 子进程 + `MockMvc` 完整验证 CRUD、鉴权与可见性、加密密钥存储、真实工具发现/增量同步及管理端 HTTP 链路（本地无 PostgreSQL 时按 `Assumptions` 跳过，CI `-Dathena.it.require-postgres=true` 强制执行）。

#### 3.8 `org`（16 文件 / 2,621 行）— ✅ 已完成（2026-12-13）
- **架构与控制流（已符合）**：抽离包级协作者 `FeishuDirectorySyncSupport`（518 行）承载飞书部门拓扑排序、归档与员工合并/离职禁用，抽离 `OrgQuerySupport`（339 行）承载部门树统计、多维用户分页查询与归属映射，将 `OrgService` 从 926 行瘦身至 303 行（圈复杂度 ≤ 15，保留公开构造器与 `validateAndOrderDepartments` 静态方法兼容）；将 `MockOrgSeeder.seed()`（原 83 行）拆分为 `seedDepartments`、`seedUsers`、`seedUserDepartments` 与 `seedDeptAdminScopes`；移除 `checkstyle-suppressions.xml` 中 `OrgService.java` 豁免（全局豁免 51 → 50，超 600 行文件 20 → 19）；循环依赖已在 `3.14 auth` / `3.15 security` 彻底清零；同步修复飞书子部门升为根部门后 `DepartmentEntity.parentId` 未落库 `NULL` 的缺陷（补充 `@TableField(updateStrategy = FieldStrategy.ALWAYS)`）。
- **接口与参数（已符合）**：在 `FeishuProperties` 外部配置边界新增 `baseUrl`（默认 `https://open.feishu.cn`）与 `pageSize`（默认 `50`），移除 `FeishuClient` 内部 `DEFAULT_BASE_URL` / `DEFAULT_PAGE_SIZE` 硬编码；`FeishuClient` 改用 `@Autowired` 注入最小配置切片 `FeishuProperties` + `Clock`（保留 `AthenaProperties` 与 `forBaseUrl(...)` 兼容构造），并显式暴露 `getBaseUrl()`、`getPageSize()` 与 `hasValidCachedToken()`。
- **代码与静态约束（按确认保留）**：按用户要求保留现有生产代码 Javadoc/注释，Checkstyle 0 违规。
- **测试策略（已符合）**：彻底移除 `MockOrgSeederTest`、`OrgControllerTest` 与 `OrgServiceTest` 全部 3 个测试类的 Mockito 替身（叠加已无替身的 `FeishuClientTest`，替身 0 / 4，全局基线 80 → 77）；新增 `OrgPostgresTestSupport` 与 `FeishuClientTestFactory`，基于真实 PostgreSQL 隔离 Schema + Spring `@EnableTransactionManagement` + 真实 `AuthSessionPortAdapter` + Spring `MockRestServiceServer` 完整验证 Mock 组织幂等初始化、超管实时复核、部门树人数统计、多维用户分页与过滤、角色/状态更新及禁用撤销会话、飞书目录全量同步与离职禁用以及 `OrgController` 真实 HTTP 链路（本地无 PostgreSQL 时按 `Assumptions` 跳过，CI `-Dathena.it.require-postgres=true` 强制执行）。

#### 3.9 `memory`（9 文件 / 2,416 行）— ✅ 已完成（2026-12-13）
- **架构与控制流（已符合）**：新增 `com.athena.common.TextEmbeddingPort` 与 `com.athena.common.SearchTextTokenizer` 共享端口（`RemoteEmbeddingClient` 与 `ChineseTokenizer` 实现），彻底切断 `memory -> knowledge` 依赖（全局 SCC 边 13 → 8，`memory` 与 `knowledge` 同步退出强连通分量）；抽离 `MemoryPromptBuilder`（157 行）、`MemoryQuerySupport`（306 行）与 `MemorySearchSupport`（323 行），将 `MemoryService` 从 1,007 行瘦身至 556 行、拉平 `MemoryIndexService`（388 行）中 `reconcileOrphanVectors`/`searchCandidates` 与 `MemoryQdrantClient.initialize`（拆分为 `acquireInitLock`/`ensureCollectionExists`/`ensurePayloadIndexes`），移除 `checkstyle-suppressions.xml` 中 `MemoryService.java` 与 `MemoryIndexService.java` 全部 2 条豁免（全局豁免 53 → 51，超 600 行文件 21 → 20）；同步修复 Qdrant 索引异步刷新滞后时 PostgreSQL 候选回查未应用 `category` / `pinned` 筛选条件的问题。
- **接口与参数（已符合）**：移除 `MemoryModels.DEFAULT_PAGE_SIZE` 与 `DEFAULT_TOOL_SEARCH_LIMIT` 内部默认常量（分别上移至 `UserMemoryController` `defaultValue` 与 `BuiltinToolExecutor` 工具边界）；`MemoryService.listMemories` 改为显式 `int page, int pageSize`；`MemoryQdrantClient` 改用最小配置切片 `QdrantProperties` + `EmbeddingProperties`（保留 `AthenaProperties` 兼容构造）；`MemoryIndexService` 显式暴露 `getTrackedMemoryEpochCount()`、`getMemoryEpoch(String)` 与 `getProjectEpoch()` 只读状态。
- **代码与静态约束（按确认保留）**：按用户要求保留现有生产代码 Javadoc/注释，Checkstyle 0 违规。
- **测试策略（已符合）**：彻底移除 `MemoryServiceTest`、`MemoryIndexServiceTest` 与 `MemoryIndexReconcileTest` 全部 3 个测试类的 Mockito/Proxy 替身（叠加已无替身的 `UserMemoryControllerTest`，替身 0 / 4，全局基线 83 → 80）；新增 `MemoryIntegrationTestSupport` 基于真实 PostgreSQL 隔离 Schema + 真实 Qdrant 隔离 Collection + 确定性 `TextEmbeddingPort` 完整验证 CRUD/去重/项目边界/配额、`updated_at` 保留语义、Qdrant 混合检索与降级回退及自愈补建、Prompt 组装、异步写删竞态取消与多页孤儿向量对账（本地无 PG/Qdrant 时按 `Assumptions` 跳过，CI `-Dathena.it.require-postgres=true -Dathena.it.require-qdrant=true` 强制执行）。

#### 3.10 `file`（8 文件 / 1,521 行）— ✅ 已完成（2026-12-13）
- **架构与控制流（已符合）**：抽离无状态校验器 `SessionFileValidator`（377 行）承载文件名清洗、幂等键校验、文本/二进制/Office ZIP/魔数校验、产物兜底 MIME 推导与严格 UTF-8 分片解码，拉平 `validateArtifactMimeType` 与 `SessionFileService` 高复杂度逻辑（`SessionFileService` 由 846 行降至 568 行，最大嵌套由 7 层降至 5 层，圈复杂度 ≤ 15），移除 `checkstyle-suppressions.xml` 中 `SessionFileService.java` 豁免（全局豁免 54 → 53，超 600 行文件 22 → 21），无循环依赖。
- **接口与参数（已符合）**：3 处 `defaultValue` 仅在 `SessionFileController` 外部接口边界，无内部默认常量或隐藏状态。
- **代码与静态约束（按确认保留）**：按用户要求保留现有生产代码 Javadoc/注释，Checkstyle 0 违规。
- **测试策略（已符合）**：彻底移除 `SessionFileServiceTest`、`SessionFileServiceExtendedTest`、`SessionFileServiceArtifactTest` 与 `SessionFileControllerTest` 全部 4 个测试类的 Mockito 替身（替身 0 / 4，全局基线 87 → 83）；新增 `SessionFileIntegrationTestSupport` 基于真实 PostgreSQL 隔离 Schema + 真实 MinIO + `MockMvc` 完整验证纯离线规则校验、全格式上传与幂等/冲突（409）、配额超限孤儿对象回收、游标分页、流式下载与安全预览（含 CSP/415）、UTF-8 多字节中文边界分段读取、已提取文档状态（`NONE`/`FAILED`/`READY`）、产物 MIME 矩阵与 `.html`/`.svg` 非内联保护及真实缺失桶 503 链路（本地无 PG/MinIO 时按 `Assumptions` 跳过，CI `-Dathena.it.require-postgres=true -Dathena.it.require-minio=true` 强制执行）。

#### 3.11 `subagent`（7 文件 / 1,395 行）— ✅ 已完成（2026-12-13）
- **架构与控制流（已符合）**：将内置与技能工具 ID 常量抽离至 `com.athena.common.BuiltinToolIds`（`BuiltinToolExecutor` 与 `SkillModels` 委派复用），将 `VisibilityGrantDto` / `VisibilityGrantRequestDto` 迁入 `com.athena.access.model.AccessModels`，并在 `SubagentMapper` 新增 MCP 启用服务与工具的只读投影查询（`selectEnabledMcpServers`、`selectMcpToolsByServerIds`、`selectExistingMcpToolIds`），彻底切断 `subagent -> tool`、`subagent -> skill` 与 `subagent -> mcp` 依赖（全局环路对 4 → 3，SCC 边 17 → 13，`subagent` 完全退出强连通分量，`tool <-> subagent` 双向环解除）；抽离 `SubagentValidator`（278 行）承载纯字段与工具清单校验并拆分 `SubagentService` 辅助方法（728 → 507 行，圈复杂度 ≤ 15），清理无用导入 `UserRole`，移除 `checkstyle-suppressions.xml` 中 `SubagentService.java` 豁免（全局豁免 55 → 54，超 600 行文件 23 → 22）；同步修复 `resolveUpdatedVisibility` 中从 `DEPARTMENT` 切换至 `COMPANY` 且 `ownerDepartmentId == null` 时残留旧部门 ID 触发 `422 owner_department_not_allowed` 的缺陷，以及 `SubagentEntity.modelProfileId` 清空后未落库 `NULL` 的缺陷（补充 `@TableField(updateStrategy = FieldStrategy.ALWAYS)`）。
- **接口与参数（已符合）**：2 处 `defaultValue` 仅在 `SubagentController` 外部接口边界，无内部默认常量或隐藏状态。
- **代码与静态约束（按确认保留）**：按用户要求保留现有生产代码 Javadoc/注释，Checkstyle 0 违规。
- **测试策略（已符合）**：彻底移除 `SubagentServiceTest`、`SubagentServiceExtendedTest` 与 `SubagentControllerTest` 全部 3 个测试类的 Mockito 替身（替身 0 / 3，全局基线 90 → 87）；新增 `SubagentPostgresTestSupport` 基于真实 PostgreSQL 隔离 Schema + Spring `@EnableTransactionManagement` + `MockMvc` 完整验证纯离线参数校验、角色与可见性边界、完整 CRUD 生命周期、授权清理、模型配置与 MCP 工具引用校验、软删除幂等、部分唯一索引 slug 复用及 7 个管理端接口真实 HTTP 链路（本地无 PostgreSQL 时按 `Assumptions` 跳过，CI `-Dathena.it.require-postgres=true` 强制执行）。

#### 3.12 `sandbox`（7 文件 / 1,652 行）— ✅ 已完成（2026-12-13）
- **架构与控制流（已符合）**：将归档成员路径防 Zip Slip 校验抽离至 `com.athena.common.ArchivePaths`（`SkillPackageService.validateMemberPath` 委派复用），彻底切断 `sandbox -> skill`；在 `SandboxModels` 新增与 `run` 解耦的 `SandboxToolInvocation` / `SandboxToolOutcome` 契约记录并由 `SandboxToolProvider` 完成适配，彻底切断 `sandbox -> run`（全局环路对 6 → 4，SCC 边 22 → 17，`sandbox` 完全退出强连通分量，“执行与沙箱环”全部清零）；拆分 `LocalProcessSandboxClient`、`RemoteHttpSandboxClient`、`SandboxWorkspaceService` 与 `SandboxToolExecutor`（含清理无用导入）的深层嵌套与高复杂度方法，移除全部 4 条 Checkstyle 豁免（全局豁免 59 → 55）。
- **接口与参数（已符合）**：在 `SandboxProperties` 外部配置边界新增 `maxResponseBytes`，移除 `LocalProcessSandboxClient`（`DEFAULT_TIMEOUT`）与 `RemoteHttpSandboxClient`（`DEFAULT_MAX_RESPONSE_BYTES`）内部默认值；`SandboxWorkspaceService` 与 `SandboxToolExecutor` 改用最小配置切片 `SandboxProperties` 替代全量 `AthenaProperties`。
- **代码与静态约束（按确认保留）**：按用户要求保留现有生产代码 Javadoc/注释，Checkstyle 0 违规。
- **测试策略（已符合）**：彻底移除 `SandboxWorkspaceServiceTest`、`SandboxToolExecutorTest` 与 `SandboxToolExecutorExtendedTest` 全部 3 个测试类的 Mockito 替身（替身 0 / 7，全局基线 93 → 90）；新增 `SandboxIntegrationTestSupport` 基于真实 PostgreSQL 隔离 Schema + 真实 MinIO + 本地 JDK `HttpServer` 远程沙盒网关桩验证输入文件装载、产物持久化、日志上传、错误码映射及超时/非零退出处理（本地无 PG/MinIO 时按 `Assumptions` 跳过，CI 强制执行）。

#### 3.13 `access`（10 文件 / 1,219 行）— ✅ 已完成（2026-12-13）
- **架构与控制流（已符合）**：拆分 `AccessPolicyEvaluator.evaluateCanRead` 授权匹配辅助方法，将 `AccessPolicyService.getUserSnapshot`（原 111 行 / 8 层嵌套）拆分为 `loadDepartmentMembership`、`loadManagedDepartmentScopes` 与 `expandSubtreeManagedDepartments`（最大嵌套降至 4 层），并将可见性范围与显式授权清单纯规则校验抽离至包级 `VisibilityConfigValidator`（`AccessPolicyService` 瘦身至 489 行）；移除 `checkstyle-suppressions.xml` 中全部 2 条 `access` 豁免（全局豁免 61 → 59），无循环依赖。
- **接口与参数（已符合）**：为 `AccessPolicyService` 注入 `Clock` 替代 `Instant.now()` 硬编码，便于确定性测试授权写入时间戳；无内部默认兜底或隐藏可变状态。
- **代码与静态约束（按确认保留）**：按用户要求保留现有生产代码 Javadoc/注释，Checkstyle 0 违规。
- **测试策略（已符合）**：彻底移除 `AccessPolicyServiceTest` 与 `AccessPolicyServiceExtendedTest` 中的 Mockito 替身（替身 0 / 2，全局基线 95 → 93）；保留 `AccessPolicyEvaluator` 与 `ScopedResourceSupport` 纯离线单测，新增 `AccessPostgresTestSupport` 基于真实 PostgreSQL 隔离 Schema + Spring `@EnableTransactionManagement` 完整验证超管/部门管理员子树展开、归档祖先部门过滤、404/403 安全边界、可见性规则校验与授权表 CRUD（本地无 PostgreSQL 时按 `Assumptions` 跳过，CI `-Dathena.it.require-postgres=true` 强制执行）。

### 第三梯队：身份、会话与用户资产模块（7 个）

#### 3.14 `auth`（9 文件 / 1,600 行）— ✅ 已完成（2026-12-13）
- **架构与控制流（已符合）**：新增 `com.athena.security.model.AuthSessionPort` 与独立适配器 `AuthSessionPortAdapter`（避免 Spring Bean 循环注入），将 `UserDepartmentItem`、`UserOrgMembership` 从 `AuthModels` 迁入 `OrgModels` 并让 `OrgService` 改由 `AuthSessionPort` 撤销会话，彻底斩断 `auth <-> org` 双向循环依赖（全局环路对 7 → 6，SCC 边 24 → 22，`auth` 与 `org` 同步退出强连通分量，“身份与组织环”全部清零）；抽离 `AuthInputNormalizer` 承载入参校验与用户信息构造，将 `AuthService` 瘦身至 582 行（≤ 600 行）且圈复杂度达标，删除 `checkstyle-suppressions.xml` 中 `AuthService.java` 豁免（全局豁免 62 → 61）。
- **接口与参数（已符合）**：在 `AthenaProperties` 外部配置边界新增 `sessionTtlSeconds`、`rememberSessionTtlSeconds`、`oauthStateTtlSeconds`，移除 `AuthService` 与 `OAuthStateStore` 内部默认常量；显式暴露 `LoginRateLimiter.isRedisBacked()`/`inMemoryWindowCount()` 与 `OAuthStateStore.isRedisBacked()`/`getStateTtl()`/`inMemoryStateCount()` 并开放显式构造器；为 `FeishuClient` 新增 `forBaseUrl(...)` 静态工厂。
- **代码与静态约束（按确认保留）**：按用户要求保留现有生产代码 Javadoc/注释，Checkstyle 0 违规。
- **测试策略（已符合）**：彻底移除 `LoginRateLimiterTest`、`OAuthStateStoreTest`、`AuthServiceTest` 与 `AuthControllerTest` 全部 4 个测试类的 Mockito 替身（替身 0 / 4，全局基线 99 → 95）；新增 `AuthPostgresTestSupport` 基于真实 PostgreSQL 隔离 Schema + Spring `@EnableTransactionManagement` + 本地 JDK `HttpServer`（模拟飞书 OAuth 端点）完整验证本地/飞书登录、限流、状态存储、会话鉴权/登出/撤销及 Controller 真实 HTTP 链路（本地无 PostgreSQL 时按 `Assumptions` 跳过，CI `-Dathena.it.require-postgres=true` 强制执行）。

#### 3.15 `security`（11 文件 / 1,065 行）— ✅ 已完成（2026-12-13）
- **架构与控制流（已符合）**：将 `AuthProvider`、`UserStatus` 从 `com.athena.org.enums` 迁入 `com.athena.security.enums` 并更新全仓 59 个文件引用，彻底斩断 `security <-> org` 双向循环依赖（全局环路对 8 → 7，SCC 边 27 → 24，`security` 完全退出强连通分量）；拆分 `AuthPrecheckFilter`、`OriginValidator`、`UploadAdmissionFilter` 辅助方法并移除全部 3 条 Checkstyle `CyclomaticComplexity` 豁免（全局豁免 65 → 62）。
- **接口与参数（已符合）**：在 `AthenaProperties` 外部配置边界新增 `sessionCookieName`（默认 `athena_session`）并在配置绑定阶段通过 `ResponseCookie` 规则校验合法性（提前拒绝非法 Cookie 名），`AuthPrecheckFilter` 与 `AuthController` 统一从配置读取，消除内部隐式默认常量 `DEFAULT_COOKIE_NAME`。
- **代码与静态约束（按确认保留）**：按用户要求保留现有生产代码 Javadoc/注释，Checkstyle 0 违规。
- **测试策略（已符合）**：彻底移除 `AuthPrecheckFilterExtendedTest` 中的 Mockito 替身并保留过滤器分支断言，新增 `AuthPrecheckFilterPostgresIntegrationTest` 基于真实 PostgreSQL 隔离 Schema、`AuthService`、`OrgService`、`AuthController` 与 `AuthPrecheckFilter` 完整验证自定义 Cookie 名下的登录签发、受保护请求鉴权与角色预检、登出清除 Cookie 及会话撤销（本地无 PostgreSQL 时按 `Assumptions` 跳过，CI `-Dathena.it.require-postgres=true` 强制执行）；`security` 全部 8 个测试类 0 Mock、0 Proxy（全局基线 100 → 99）。

#### 3.16 `project`（6 文件 / 654 行）— ✅ 已完成（2026-12-13）
- **架构与控制流（已符合）**：新增 `com.athena.project.event.ProjectDeletedEvent` 领域事件，`ProjectService` 改用 Spring `ApplicationEventPublisher` 在删除事务内发布事件，`MemoryService` 通过 `@EventListener` 同步监听并执行同事务项目记忆清理与提交后异步向量回收，彻底斩断 `project <-> memory` 双向循环依赖（全局环路对 9 → 8，SCC 边 31 → 27，`project` 及其 4 条边同步退出强连通分量）；同步移除 `ProjectMapper` 中无调用方的 `selectActiveByIdAndOwnerForShare`，Checkstyle 0 豁免。
- **接口与参数（已符合）**：3 处 `defaultValue` 均在 `ProjectController` 外部接口边界，无内部默认常量或隐藏状态。
- **代码与静态约束（按确认保留）**：按用户要求保留现有生产代码 Javadoc/注释，Checkstyle 0 违规。
- **测试策略（已符合）**：彻底移除 `ProjectServiceTest`、`ProjectServiceExtendedTest` 与 `ProjectControllerTest` 中的 Mockito 替身（替身 0 / 3，全局基线 103 → 100）；`ProjectPostgresTestSupport` 对接真实 PostgreSQL 隔离 Schema 与隔离 Qdrant Collection，通过 Spring `@EnableTransactionManagement` 装配真实 `MemoryService` `@EventListener` 与 `MemoryIndexService`，验证离线入参校验、显式 JSONB 字段局部更新、分页排序、`detachSessions=false` 409 冲突、`detachSessions=true` 活跃 Run 拦截与解绑、`project_knowledge_bases` 清理、软删除幂等、`ProjectController` 真实 HTTP 链路，以及项目删除提交时仅清理目标项目记忆（PostgreSQL 事务内删除，Qdrant 在提交后异步清理、其他项目及个人记忆保留）和触发器导致事务回滚时 PostgreSQL 记忆行与 Qdrant 向量均完整保留（`afterCommit` 不触发；CI 通过 `-Dathena.it.require-postgres=true -Dathena.it.require-qdrant=true` 强制执行）。

#### 3.17 `session`（6 文件 / 732 行）— ✅ 已完成（2026-12-13）
- **架构与控制流（已符合）**：在 `SessionMapper` 新增 `selectActiveProjectIdForShare` 替代 `SessionService` 对 `ProjectMapper`/`ProjectEntity` 的直接依赖，彻底斩断 `project <-> session` 双向循环依赖（全局环路对 10 → 9，SCC 边 40 → 31，`session`/`message`/`file` 同步退出强连通分量）；拆分 `validateProjectChange`、`ensureActiveProjectOwnedBy`、`validatePagination`、`normalizeFilterProjectId`、`normalizeSearchQuery`、`resolveNextUpdatedAt` 辅助方法，删除 `checkstyle-suppressions.xml` 中 `SessionService.java` 的 `CyclomaticComplexity` 豁免（全局豁免 66 → 65）。
- **接口与参数（已符合）**：3 处 `defaultValue` 均在 `SessionController` 外部接口边界，无内部默认常量或隐藏状态。
- **代码与静态约束（按确认保留）**：按用户要求保留现有生产代码 Javadoc/注释，Checkstyle 0 违规。
- **测试策略（已符合）**：彻底移除 `SessionServiceTest` 与 `SessionControllerTest` 中的 Mockito 替身（替身 0 / 2，全局基线 105 → 103）；`SessionPostgresTestSupport` 通过 Spring `@EnableTransactionManagement` 事务代理装配 `SessionService`，对接真实 PostgreSQL 隔离 Schema，验证分页/过滤/搜索参数校验、会话创建与 `projectId` 校验、`FOR SHARE` 行锁在 `sessions` 写入前持续持有及与并发项目软删除 `FOR UPDATE` 的双事务串行化、标题/项目归属更新、`setTitleIfEmpty` 条件更新语义、活跃 Run 拦截删除 409、软删除幂等以及 `SessionController` 真实链路（本地无 PostgreSQL 时按 `Assumptions` 跳过，CI `-Dathena.it.require-postgres=true` 强制执行）。

#### 3.18 `message`（14 文件 / 1,168 行）— ✅ 已完成（2026-12-13）
- **架构与控制流（已符合）**：最大类 202 行、最长方法 46 行、最大深度 6，无循环依赖，Checkstyle 0 豁免。
- **接口与参数（已符合）**：1 处 `defaultValue` 仅在 `MessageController` 外部接口边界，无内部默认值或隐藏状态。
- **代码与静态约束（按确认保留）**：按用户要求保留现有生产代码 Javadoc/注释，Checkstyle 0 违规。
- **测试策略（已符合）**：彻底移除 `MessagePartTest`、`MessageServiceTest` 与 `MessageControllerTest` 中的 Mockito 替身（替身 0 / 3，全局基线 108 → 105）；新增 `MessagePostgresTestSupport` 对接真实 PostgreSQL 隔离 Schema，验证 `MessagePartListTypeHandler` 真实 JSONB 列往返、`listMainRunMessages` 联表查询/子代理隔离/游标分页/正序反转/`hasReasoning` 标记以及 `MessageController` 真实链路（本地无 PostgreSQL 时按 `Assumptions` 跳过，CI `-Dathena.it.require-postgres=true` 强制执行）。

#### 3.19 `preference`（10 文件 / 747 行）— ✅ 已完成（2026-12-13）
- **架构与控制流（已符合）**：彻底斩断 `preference <-> memory` 双向循环依赖（全局环路对 11 → 10，SCC 边 44 → 40）：移除 `PreferenceService` 中 4 个无生产调用方的旧记忆转发方法及对 `MemoryService` 的依赖；将 `/api/v1/me/memories` 4 个接口拆出至 `com.athena.memory.controller.UserMemoryController`（HTTP 契约完全不变）；将 `MemoryCategory`、`MemoryScope` 迁入 `com.athena.preference.enums`；拆分 `PreferenceService.selectMemoryLines` 确保圈复杂度达标，Checkstyle 0 豁免。
- **接口与参数（已符合）**：移除 `PreferenceService.DEFAULT_MEMORY_TOKEN_BUDGET` 内部默认常量，将 `buildPreferencePromptContext(userId, memoryTokenBudget)` 改为显式传参并校验正整数预算。
- **代码与静态约束（按确认保留）**：按用户要求保留现有生产代码 Javadoc/注释，Checkstyle 0 违规。
- **测试策略（已符合）**：彻底移除 `PreferenceServiceTest` 与 `PreferenceControllerTest` 中的 Mockito 替身（替身 0 / 2，全局基线 110 → 108）；`PreferencePostgresTestSupport` 与 `UserMemoryControllerTest` 均通过 Spring `@EnableTransactionManagement` 事务代理装配服务，对接真实 PostgreSQL 隔离 Schema，覆盖偏好读写锁保护、`/api/v1/me/memories` 完整 CRUD、提交后异步索引同步路径与 500 条配额冲突 409（本地无 PostgreSQL 时按 `Assumptions` 跳过，CI `-Dathena.it.require-postgres=true` 强制执行）。

#### 3.20 `systemprompt`（8 文件 / 601 行）— ✅ 已完成（2026-12-13）
- **架构与控制流（已符合）**：最大类 265 行、最长方法 23 行、嵌套 4 层，无循环依赖；移除 `SystemPromptService` 无用导入 `java.util.Set` 并删除 `checkstyle-suppressions.xml` 对应 `UnusedImports` 豁免（全局豁免 67 → 66）。
- **接口与参数（已符合）**：2 处 `defaultValue` 仅在 `SystemPromptController` 外部接口边界，无内部默认值或隐藏状态。
- **代码与静态约束（按确认保留）**：按用户要求保留生产代码现有 13 块 Javadoc 未作删改（注释占比 6.7%），Checkstyle 0 违规。
- **测试策略（已符合）**：彻底移除 `SystemPromptServiceTest` 与 `SystemPromptControllerTest` 中的 Mockito 替身（替身 0 / 2，全局基线 112 → 110）；新增 `SystemPromptPostgresTestSupport` 对接真实 PostgreSQL 隔离 Schema（Flyway + MyBatis-Plus 分页插件与枚举处理器 + Spring `@EnableTransactionManagement` 事务代理），覆盖超管会话实时复核、以初始版本库时间为锚点的真实分页查询、CAS 冲突 409、同内容 no-op、指针切换触发器异常时的 `@Transactional` 原子回滚、历史恢复及 Controller 真实链路（本地无 PostgreSQL 时按 `Assumptions` 跳过，CI `-Dathena.it.require-postgres=true` 强制执行）。

### 第四梯队：配置、运维与基础设施模块（6 个）

#### 3.21 `config`（37 文件 / 2,124 行）— ✅ 已完成（2026-12-13）
- **架构与控制流（已符合）**：将 `EvalToolExecutionMode`、`SandboxMode`、`IdentitySpoofingPolicy` 上提至 `com.athena.common.enums`，彻底斩断 `config <-> eval`、`config <-> sandbox`、`config <-> security` 3 对循环依赖（全局 SCC 边由 120 降至 44）；将 `AthenaProperties` 内部 21 个配置子类拆至 `com.athena.config.properties`（主类由 1,363 行降至 218 行）；拆分 `RedisStreamConfig` 连接构建辅助方法，移除 Checkstyle 全部 2 条 `config` 豁免。
- **接口与参数（已符合）**：新增 `AthenaPropertiesConfig` 在 Spring 装配入口将全部 21 个 `*Properties` 切片暴露为独立 Bean，并已将 `HttpClientConfig`、`RedisStreamConfig`、`ObjectStorageService`、`DelegatingSandboxExecutionClient`、`RemoteHttpSandboxClient`、`LocalProcessSandboxClient` 改造为仅依赖所需最小配置切片（其余业务模块将在各自模块整改时按同模式切换）。
- **代码与静态约束（已符合）**：清理 28 块冗余 What-Javadoc，仅保留 14 行 Why 注释（0.7%）。
- **测试策略（已符合）**：彻底移除 `RedisStreamConfigTest` 与 `TypeHandlersTest` 中的 Mockito 与 `java.lang.reflect.Proxy` JDBC 动态代理替身（替身 0 / 6）；`TypeHandlersTest` 全部 5 个 JSONB TypeHandler 的读写、`CallableStatement`、空值与畸形 JSON 校验均迁移至真实 PostgreSQL 执行，并在 CI 集成测试任务（`backend-ci.yml` + `-Dathena.it.require-postgres=true`）中将数据库连接失败设为测试失败；`TestStrategyGuardrailTest` 已同步加强以检测 `java.lang.reflect.Proxy`。

#### 3.22 `maintenance`（3 文件 / 492 行）— 🚧 待 GitHub Actions 验证（2026-12-13）
- **架构与控制流（已符合）**：最大类 205 行、最长方法 41 行、嵌套 5 层，无循环依赖，Checkstyle 0 豁免。
- **接口与参数（已符合）**：`DatabaseMaintenanceScheduler` 改为直接注入 `MaintenanceWorkerProperties` 最小配置切片（显式校验非空），消除硬编码 60 秒首次调度延迟（上移至 `athena.workers.maintenance.initial-delay-seconds`），并暴露 `isRunning()` 与 `getConfig()`。
- **代码与静态约束（已符合）**：清零全部 5 块冗余 What-Javadoc，仅保留 5 行解释外键拓扑删除顺序与阶段容错动因的 Why 注释（注释占比由 3.7% 降至 1.0%）。
- **测试策略（本地已验证，待 GitHub Actions 验证）**：彻底移除 `SessionPurgeServiceTest` 与 `DatabaseMaintenanceSchedulerTest` 中的 Mockito、动态代理及匿名子类替身（替身 0 / 2，全局基线 118 → 116）；通过 `MaintenancePostgresTestSupport` 对接真实 PostgreSQL 隔离 Schema、真实 MinIO（验证事务提交前不删、提交后清理、回滚保留对象）与真实 Qdrant 隔离 Collection（验证孤儿向量对账清理），并利用 PostgreSQL 触发器验证 `auth_sessions` 阶段失败隔离。`.github/workflows/backend-ci.yml` 已配置 PostgreSQL、MinIO 和 Qdrant，并启用三个服务的强制测试开关。待 GitHub Actions 实跑通过后标为「已完成」。

#### 3.23 `cli`（1 文件 / 446 行）— ✅ 已完成（2026-12-13）
- **架构与控制流（已符合）**：将 `runFileMaintenance` 拆分为 `parseFileMaintenanceOptions`、`scanPrefixObjects`、`inspectObjectItem`，将 `knowledge-reindex` 抽为独立方法 `runKnowledgeReindex`，最大嵌套由 6 层降至 5 层；移除 `checkstyle-suppressions.xml` 中 `OpsCliRunner.java` 的 `CyclomaticComplexity` 豁免（全局豁免 69 → 68），无循环依赖。
- **接口与参数（已符合）**：规范 `KnowledgeReindexService` 导入，无内部默认兜底。
- **代码与静态约束（已符合）**：清零全部 3 块冗余 What-Javadoc，仅保留 3 行解释保留期阈值与引用查询失败保守跳过动因的 Why 注释（注释占比由 4.8% 降至 0.7%）。
- **测试策略（已符合）**：彻底移除 `OpsCliRunnerTest` 与 `OpsCliRunnerExtendedTest` 中的 Mockito 与匿名子类替身（替身 0 / 2，全局基线 116 → 114）；`OpsCliRunnerTest` 覆盖离线参数/护栏/禁用飞书异常，`OpsCliRunnerExtendedTest` 基于真实 PostgreSQL 隔离 Schema + 真实 MinIO 隔离临时桶验证 `bootstrap-super-admin`、`promote-admin`、`file-maintenance` 多页分页扫描（`--page-size=2` 跨 3 页，校验 dry-run 全部保留与 execute 仅删过期无引用对象）以及隔离库引用查询异常时整批保守保留与退出码 `1`（支持 `-Dathena.it.require-postgres=true` / `-Dathena.it.require-minio=true` 强制执行）。

#### 3.24 `storage`（1 文件 / 309 行）— ✅ 已完成（2026-12-13）
- **架构与控制流（已符合）**：拆分 `ObjectStorageService.ensureReady()` 为 `resolveConfigOrThrow()` 与 `isMissingObjectError()` 辅助方法，移除仅用于 Mock 注入的包级构造器，删除 `checkstyle-suppressions.xml` 中 `ObjectStorageService.java` 的 `CyclomaticComplexity` 豁免（全局豁免 68 → 67）；无循环依赖。
- **接口与参数（已符合）**：统一依赖最小配置切片 `StorageProperties`，无内部默认兜底。
- **代码与静态约束（已符合）**：清零全部 11 块冗余 What-Javadoc（注释占比由 10.3% 降至 0.0%）。
- **测试策略（已符合）**：彻底移除 `ObjectStorageServiceTest` 中的 Mockito 替身（替身 0 / 1，全局基线 114 → 113），拆分为离线参数/键校验单测（3 个）与真实 MinIO 集成测试（2 个，覆盖完整上传/流读/区间读/上限校验/stat/list/幂等删除及缺失桶 503；本地无 MinIO 时按 `Assumptions` 跳过，CI `-Dathena.it.require-minio=true` 强制执行）。

#### 3.25 `common`（9 文件 / 371 行）— ✅ 已完成（2026-12-13）
- **架构与控制流（已符合）**：0 出度、21 入度，最大类 125 行、最长方法 30 行、嵌套 5 层，无循环依赖，Checkstyle 0 豁免（含自 `config` 上提的 3 个配置枚举）。
- **接口与参数（已符合）**：纯函数、常量与枚举契约，无隐式默认值或隐藏状态。
- **代码与静态约束（已符合）**：清零全部 13 块冗余 What-Javadoc（注释占比由 13.2% 降至 0.0%）。
- **测试策略（已符合）**：补充无 Mock 的 `HashesTest`，全部 4 个测试文件 0 Mock、0 Proxy。

#### 3.26 `web`（3 文件 / 151 行）— ✅ 已完成（2026-12-13）
- **架构与控制流（已符合）**：0 出度、21 入度，最大类 92 行、最长方法 17 行、嵌套 4 层，无循环依赖，Checkstyle 0 豁免。
- **接口与参数（已符合）**：无隐式默认值或隐藏状态。
- **代码与静态约束（按确认保留）**：按用户要求保留现有 4 块生产代码 Javadoc 未作删改（注释密度 7.9%）。
- **测试策略（已符合）**：彻底移除 `GlobalExceptionHandlerTest` 中的 Mockito 替身，改用真实 `MethodParameter` + `BeanPropertyBindingResult` 构造 `MethodArgumentNotValidException` 并补充敏感字段值脱敏断言；`web` 模块全部 2 个测试类 0 Mock、0 Proxy（全局替身基线 113 → 112）。

## 4. 14 对包级循环依赖解耦清单

| 环路类别 | 涉及包对 | 建议解耦方案 |
| :--- | :--- | :--- |
| 配置反向依赖（3 对）✅ | ~~`config <-> eval`、`config <-> sandbox`、`config <-> security`~~ | **已解除**：3 个配置枚举已上提至 `com.athena.common.enums` |
| 工具枢纽环（0 对，原 4 对）✅ | ~~`tool <-> mcp`~~、~~`tool <-> run`~~、~~`tool <-> skill`~~、~~`tool <-> subagent`~~ | **已全部解除**：`tool <-> subagent`（内置工具 ID 常量下沉至 `common.BuiltinToolIds`，可见性授权 DTO 迁入 `access.model.AccessModels`，MCP 只读投影下沉至 `SubagentMapper`）、`tool <-> mcp`（`ToolSideEffectLevel` 上提至 `common.enums`，`McpModels` 新增 `McpServerToolListResponse`）、`tool <-> skill`（`JsonSchemaArgumentsValidator` 契约抽离至 `com.athena.common`）与 `tool <-> run`（`ToolExecutionBridge`/`ToolRunResolver`/`SessionHistoryRecallPort` SPI 反转依赖）均已解除，全后端达成 0 环路严格 DAG |
| 执行与沙箱环（0 对，原 2 对）✅ | ~~`run <-> sandbox`~~、~~`sandbox <-> skill`~~ | **已全部解除**：归档路径校验下沉至 `common.ArchivePaths`，沙盒工具执行通过 `SandboxToolInvocation`/`SandboxToolOutcome` 与 `run` 解耦 |
| 身份与组织环（0 对，原 2 对）✅ | ~~`org <-> security`~~、~~`auth <-> org`~~ | **已全部解除**：将 `AuthProvider`/`UserStatus` 迁入 `security.enums`，将 `UserDepartmentItem`/`UserOrgMembership` 迁入 `org.model`，并通过 `security.model.AuthSessionPort` 反转会话状态/撤销依赖 |
| 记忆与会话环（0 对，原 3 对）✅ | ~~`memory <-> preference`~~、~~`project <-> session`~~、~~`memory <-> project`~~ | **已全部解除**：拆分 `UserMemoryController`、下沉共享锁查询至 `SessionMapper`、通过 `ProjectDeletedEvent` 领域事件解耦 |

## 5. 分阶段整改路线与基线收紧指引

### P0（已完成）：静态检查与架构门禁基线冻结
- `backend/pom.xml` 已接入 `maven-checkstyle-plugin:3.6.0`（`validate` 阶段自动执行）与 `archunit-junit5:1.3.0`。
- `backend/config/checkstyle/checkstyle.xml` 与 `checkstyle-suppressions.xml` 已冻结存量 202 处 Checkstyle 违规。
- `ArchitectureGuardrailTest` 与 `TestStrategyGuardrailTest` 已配合 `src/test/resources/architecture/legacy-cycle-edges-baseline.txt`（120 条边）与 `legacy-mock-tests-baseline.txt`（119 个测试类）冻结存量。
- `.github/workflows/backend-ci.yml` 已接入 Checkstyle、ArchUnit 与全量测试。

### P1（建议下一阶段）：高风险控制流、循环依赖与内部默认值清债
1. 清理 32 处 `UnusedImports`/`RedundantImport` 并从 `checkstyle-suppressions.xml` 移除对应条目。
2. 拆平最高嵌套热点：`OpenAiStreamingClient`（11 层）、`RunStreamService`（9 层）、`AccessPolicyService`（8 层）、`EvalTrialRunner`（8 层）、`ToolRoundCoordinator`（8 层）。
3. 拆分 `AthenaProperties` 与 `tool` SPI，优先斩断 `config`（3 对）和 `tool`（4 对）循环依赖。
4. 将内部服务/模型中的 `DEFAULT_*` 兜底统一上移到外部入口或配置边界，内部调用改为显式传参。

### P2：测试体系向无 Mock 集成 + 文档驱动 E2E 转型，清理冗余文档注释
1. 基于本地 Compose 辅助服务（PostgreSQL、Redis、MinIO、Qdrant）按模块逐步替换 119 个存量 Mock 测试。
2. 建立基于 OpenAPI 文档驱动的后端 E2E 回归套件。
3. 清理仅描述“What”的 904 块 Javadoc，仅保留阐明设计动因（Why）的注释。

### 收紧基线命令
每完成一批重构后，先删去 `checkstyle-suppressions.xml` 对应条目，再执行以下命令刷新 ArchUnit 基线并验证：

```bash
cd backend
mvn test -Dtest=ArchitectureGuardrailTest,TestStrategyGuardrailTest -Darchitecture.updateBaseline=true
mvn checkstyle:check
mvn test -Dtest=ArchitectureGuardrailTest,TestStrategyGuardrailTest
```
