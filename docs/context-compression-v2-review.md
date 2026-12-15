# 上下文压缩算法 v2 实施一致性审查报告

- 基准实施文档：[context-compression-v2-implementation-plan.md](file:///Users/xqy/Documents/code/athena/docs/context-compression-v2-implementation-plan.md)
- 基准设计文档：[context-compression-v2-design.md](file:///Users/xqy/Documents/code/athena/docs/context-compression-v2-design.md)
- 初审时间：2026-12-15
- 复审时间：2026-12-15

---

## 复审结论

原审查中列出的 **6 项生产代码偏差已全部修复**；**7 项测试与评测偏差中 6 项已完全修复、1 项（招聘评测用例 3）存在轻度结构化断言缺口**。架构包依赖方向（`com.athena.file` 无反向依赖 `com.athena.run`，`com.athena.tool` 无直接引用 `com.athena.run` 实现类）与禁用 Mock 门禁均通过。

前端 `adminModel.test.ts` 与 `adminModels.test.tsx` 26/26 用例执行通过；在沙箱内执行 Maven 时因无法写入 `~/.m2/repository/.locks` 且离线模式缺少 `maven-checkstyle-plugin:3.6.0`，后端 `mvn test` 验收命令尚未在当前会话中完成运行。

---

## 一、生产代码偏差复审（6/6 已修复）

| 序号 | 所属任务 | 状态 | 复审位置与事实 |
| :--- | :--- | :--- | :--- |
| 1 | Task 1.5 / 2.5 沙箱外置落盘接入 | 已修复 | [ToolResultPersistenceSupport.java](file:///Users/xqy/Documents/code/athena/backend/src/main/java/com/athena/run/worker/ToolResultPersistenceSupport.java#L93-L107) 新增 `formatToolResultForContext`，依次调用 `tryOffloadStructuredList` 与 `truncateForContext`；[ToolResultPersistenceSupport.java](file:///Users/xqy/Documents/code/athena/backend/src/main/java/com/athena/run/worker/ToolResultPersistenceSupport.java#L238-L243) 与 [ToolRoundCoordinator.java](file:///Users/xqy/Documents/code/athena/backend/src/main/java/com/athena/run/worker/ToolRoundCoordinator.java#L513-L516) 均已接入，保持 `com.athena.run` -> `com.athena.file` 单向依赖。 |
| 2 | Task 1.5 日志/堆栈首尾保留行数 | 已修复 | [ToolOutputIngressSupport.java](file:///Users/xqy/Documents/code/athena/backend/src/main/java/com/athena/run/worker/compression/ToolOutputIngressSupport.java#L366-L384) `selectLogIndices` 已改为保留首 15 行、错误聚焦行前后各 2 行与尾 15 行。 |
| 3 | Task 2.5 Run 内 4 级硬上限守卫 L1 折叠 | 已修复 | [ContextEpisodeEngine.java](file:///Users/xqy/Documents/code/athena/backend/src/main/java/com/athena/run/worker/compression/ContextEpisodeEngine.java#L201-L214) 新增 `foldMidRunEpisodes`；[MidRunContextCompactor.java](file:///Users/xqy/Documents/code/athena/backend/src/main/java/com/athena/run/worker/MidRunContextCompactor.java#L217-L277) 已接入 L1 折叠并刷新 `<run_execution_summary>` 消息与 `MidRunCompressionState`。 |
| 4 | Task 2.3 定向重试后核验回退逻辑 | 已修复 | [ContextEpisodeEngine.java](file:///Users/xqy/Documents/code/athena/backend/src/main/java/com/athena/run/worker/compression/ContextEpisodeEngine.java#L455-L466) 增加 `!secondVer.hasCriticalViolation()` 条件，存在严重违规的 `NEEDS_RETRY` 直接回退 `FALLBACK_EXTRACTIVE`。 |
| 5 | Task 2.5 `appendExecutionRow` 全路径截断 | 已修复 | [RunContextAssembler.java](file:///Users/xqy/Documents/code/athena/backend/src/main/java/com/athena/run/worker/RunContextAssembler.java#L498-L504) 已移除 `afterSequence > 0L` 限制，全量重建与增量恢复均经由 `ToolOutputIngressSupport.truncateForContext` 截断。 |
| 6 | Task 2.2 / 2.3 / 2.6 细节修复 | 已修复 | 1. [VerbatimSpanVerifier.java](file:///Users/xqy/Documents/code/athena/backend/src/main/java/com/athena/run/worker/compression/VerbatimSpanVerifier.java#L470-L496) 已改用支持双引号及转义引号的 `countDelimitedColumns`；<br>2. [ContextEpisodeEngine.java](file:///Users/xqy/Documents/code/athena/backend/src/main/java/com/athena/run/worker/compression/ContextEpisodeEngine.java#L79-L105)、[RunContextCompressionSupport.java](file:///Users/xqy/Documents/code/athena/backend/src/main/java/com/athena/run/worker/RunContextCompressionSupport.java#L215-L218) 与 [MidRunContextCompactor.java](file:///Users/xqy/Documents/code/athena/backend/src/main/java/com/athena/run/worker/MidRunContextCompactor.java#L193-L197) 已透传并上报 `compPromptTokens`/`compCompletionTokens`；<br>3. [BuiltinToolExecutor.java](file:///Users/xqy/Documents/code/athena/backend/src/main/java/com/athena/tool/runtime/BuiltinToolExecutor.java#L521) 已映射 `session_history_seq_range_invalid`。 |

---

## 二、测试与评测偏差复审（6/7 完全修复，1/7 部分修复）

| 序号 | 所属任务 | 状态 | 复审位置与事实 |
| :--- | :--- | :--- | :--- |
| 1 | Task 3.1 测试脚手架与超时桩 | 已修复 | [RunIntegrationTestSupport.java](file:///Users/xqy/Documents/code/athena/backend/src/test/java/com/athena/run/RunIntegrationTestSupport.java#L327-L424) 已补齐 `assertLastRequestStrictJsonSchema`、伪造 ID/篡改数字/跨行串值/延迟/超时桩，且 `writeNonStreamingJson` 已支持延迟模拟。 |
| 2 | Task 3.2 `ToolOutputIngressSupportTest` 真实落盘 | 已修复 | [ToolOutputIngressSupportTest.java](file:///Users/xqy/Documents/code/athena/backend/src/test/java/com/athena/run/worker/compression/ToolOutputIngressSupportTest.java#L146-L209) 已基于隔离 PG 与真实 `SessionFileService` 验证 `session_files` 与对象存储落盘。 |
| 3 | 5.2 风险控制点 2 Strict JSON Schema 结构合法性单测 | 已修复 | [VerbatimSpanVerifierTest.java](file:///Users/xqy/Documents/code/athena/backend/src/test/java/com/athena/run/worker/compression/VerbatimSpanVerifierTest.java#L220-L247) 已递归校验 `EPISODE_V2_SCHEMA_MAP` 全部对象节点的 `additionalProperties == false` 及 `required` 与 `properties.keySet()` 一致。 |
| 4 | Task 3.2 4 项核心契约显式断言与注释清理 | 已修复 | [RunContextAssemblerTest.java](file:///Users/xqy/Documents/code/athena/backend/src/test/java/com/athena/run/worker/RunContextAssemblerTest.java#L542-L745) 已完整覆盖前缀字节级 Append-Only、双水位迟滞、v2 `midRunState` 恢复与 v1 自动 miss 回退、受限子智能体（`depth > 0`）隔离；[RunContextAssemblerExtendedTest.java](file:///Users/xqy/Documents/code/athena/backend/src/test/java/com/athena/run/worker/RunContextAssemblerExtendedTest.java#L85) 旧表名注释已清理。 |
| 5 | Task 3.3 招聘评测用例 1（多候选人防串值） | 已修复 | [RecruitmentContextCompressionEvalTest.java](file:///Users/xqy/Documents/code/athena/backend/src/test/java/com/athena/run/worker/compression/RecruitmentContextCompressionEvalTest.java#L77-L159) 已包含 8 名候选人的 4 项属性、3 次压缩、跨行串值拦截重试及全量 8 人绑定断言。 |
| 6 | Task 3.3 招聘评测用例 2、3 | 部分修复 | 用例 2（[#L162-L214](file:///Users/xqy/Documents/code/athena/backend/src/test/java/com/athena/run/worker/compression/RecruitmentContextCompressionEvalTest.java#L162-L214)）已直接断言 `OFF-01`/`INT-01` 的 `status == "superseded"`。<br>用例 3（[#L217-L287](file:///Users/xqy/Documents/code/athena/backend/src/test/java/com/athena/run/worker/compression/RecruitmentContextCompressionEvalTest.java#L217-L287)）已补齐无书面授权、背调红灯、超带宽驳回、用户拒绝 `ats_issue_offer` 及压缩后继续追问并二次压缩，但 [#L270-L282](file:///Users/xqy/Documents/code/athena/backend/src/test/java/com/athena/run/worker/compression/RecruitmentContextCompressionEvalTest.java#L270-L282) 仅断言了渲染文本，尚未直接对 `r2.updatedLedger().sideEffects()` 与 `r2.updatedLedger().items()` 中 `kind == "gate"` 的结构化字段做显式断言。 |
| 7 | Task 3.3 招聘评测用例 4（批量列表与 PII） | 已修复 | [RecruitmentContextCompressionEvalTest.java](file:///Users/xqy/Documents/code/athena/backend/src/test/java/com/athena/run/worker/compression/RecruitmentContextCompressionEvalTest.java#L290-L464) 已验证 30 人列表落盘 `session_files`、保留全部 30 个 `candidate_id`，以及请求体与双表中身份证、手机号、银行卡、邮箱 4 类 PII 零明文泄露。 |

---

## 三、复审附注（代码清理建议）

1. **事务内对象存储 I/O 与沙箱启用判定**：[ToolResultPersistenceSupport.java](file:///Users/xqy/Documents/code/athena/backend/src/main/java/com/athena/run/worker/ToolResultPersistenceSupport.java#L192-L198) 的 `persistImmediateToolResult` 在 `transactionTemplate.execute` 事务内调用 `persistToolResult`，触发外置落盘时对象存储上传位于数据库事务上下文中；另 [ToolRoundCoordinator.java](file:///Users/xqy/Documents/code/athena/backend/src/main/java/com/athena/run/worker/ToolRoundCoordinator.java#L146) 仅按 `sandboxProperties.isToolEnabled()` 判定 `sandboxEnabled`，未检查隔离运行时实际可用性。
2. **不可达分支**：[ContextEpisodeEngine.java](file:///Users/xqy/Documents/code/athena/backend/src/main/java/com/athena/run/worker/compression/ContextEpisodeEngine.java#L461-L464) 中 `!secondVer.hasCriticalViolation() && VerbatimSpanVerifier.canRepair(secondVer)` 已被第 457 行 `REPAIRED` 分支完全覆盖，属不可达冗余分支。
3. **未使用形参**：[RunContextAssembler.java](file:///Users/xqy/Documents/code/athena/backend/src/main/java/com/athena/run/worker/RunContextAssembler.java#L482) 中 `appendExecutionRow` 的 `long afterSequence` 参数已无使用。

---

## 四、各阶段逐项对齐摘要

| 阶段与任务 | 状态 | 说明 |
| :--- | :--- | :--- |
| Task 1.1 Strict `json_schema` 协议 | 一致 | [OpenAiStreamingClient.java](file:///Users/xqy/Documents/code/athena/backend/src/main/java/com/athena/llm/client/OpenAiStreamingClient.java#L100-L197) 与 [OpenAiStreamSupport.java](file:///Users/xqy/Documents/code/athena/backend/src/main/java/com/athena/llm/client/OpenAiStreamSupport.java#L88-L101) 完全匹配。 |
| Task 1.2 Flyway `V2` DDL | 一致 | [V2__context_compression_v2.sql](file:///Users/xqy/Documents/code/athena/backend/src/main/resources/db/migration/V2__context_compression_v2.sql) 与文档逐行一致。 |
| Task 1.3 实体、Mapper 与清理任务 | 一致 | 新双表实体/Mapper 与 [SessionPurgeService.java](file:///Users/xqy/Documents/code/athena/backend/src/main/java/com/athena/maintenance/service/SessionPurgeService.java#L55-L58) 清理顺序一致，旧类及测试旧表名注释均已清理。 |
| Task 1.4 策略、预算与前端 `target_ratio` | 一致 | 后端 5 项配置、校验、预算公式与前端 4 个源码文件及单测均匹配，前端测试 26/26 通过。 |
| Task 1.5 `ToolOutputIngressSupport` | 一致 | PII 掩码、UTF-16 边界、JSON/表格/日志（首尾 15 行）/普通文本截断及沙箱外置落盘均已实现并接入。 |
| Task 2.1 `CompressionModels` | 一致 | Record 不可变结构、`EPISODE_V2_SCHEMA_MAP`、`applyPatches` 与渲染逻辑均匹配。 |
| Task 2.2 `VerbatimSpanVerifier` | 一致 | 4 项核验、`REPAIRED`/`NEEDS_RETRY`、`buildExtractiveFallback` 及带引号 CSV 解析均匹配。 |
| Task 2.3 `ContextEpisodeEngine` | 一致 | 自适应分块、L0->L1 折叠、4 级守卫、Strict 参数、重试严格回退与 token usage 上报均匹配。 |
| Task 2.4 跨轮次与 Append-Only 改造 | 一致 | 移除 `<user_recalled_memories>`、启用 `recentBudgetTokens`、事务外调用 LLM + 单事务原子提交、4 段顺序与 8 个新增日志字段均匹配。 |
| Task 2.5 Run 内压缩与 Redis v2 快照 | 一致 | `KEEP_RECENT_TOOL_ROUNDS = 2`、直读原始结果、v2 快照、子智能体隔离、L1 折叠、全路径截断与沙箱外置落盘均已接入。 |
| Task 2.6 回查工具契约扩展 | 一致 | `start_seq`/`end_seq` 展开、`episodes` 联合检索、`get_tool_call_result` 的 `query` 匹配、Schema 透传与错误码映射均匹配。 |
| Task 3.1 - 3.3 测试与招聘对抗评测 | 基本一致 | 测试脚手架、核心单测/集成测试与招聘 4 类对抗场景均已落地且无 Mock；仅用例 3 尚缺 `sideEffects` 与 `kind="gate"` 的结构化对象字段显式断言。 |
