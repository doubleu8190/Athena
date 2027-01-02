> [!NOTE] 历史归档文档：后端内嵌的 `com.athena.eval` 模块与 `eval_*` 表已移除，评测能力已迁移至独立 `eval/` 子项目。

# com.athena.run 模块代码精简方案（放宽 600 行门禁）

- **分析对象**：`backend/src/main/java/com/athena/run/*`
- **关联基线文档**：`docs/backend-code-simplification-analysis.md`（第 5.1 节）
- **基线规模**：69 个主代码文件，17,513 物理行（15,379 SLOC）
- **整理日期**：2026-12-16
- **门禁前提**：放宽 `backend/config/checkstyle/checkstyle.xml` 中 `FileLength` 的 `max` 限制至 `1600`（若 `RunPromptContextSupport` 保持独立，放宽至 `1300`）

---

## 一、方案总览与定量评估

| 精简批次 | 核心内容 | 删除文件数 | 实测净减 SLOC | 测试改造范围 |
| :--- | :--- | ---: | ---: | :--- |
| 批次一 | 放宽 `FileLength` 门禁，将 15 个 `*Support`/`*Projector` 合并回 7 个宿主类 | 15 | 885–955 | 无（测试对 15 个类均为 0 直接引用） |
| 批次二 | 10 个 Spring Bean `ObjectProvider<T>` 双构造改 `@Nullable` 单构造 | 0 | 240–250 | 调整 3 个测试配置类的 Bean 构造调用 |
| 批次三 | 移除零生产调用死代码、Mapper `@ResultMap` 复用、模型状态别名与 `RunEntity` 语义收口 | 0 | 248–296 | 迁移 `SubagentRunCoordinatorTest` 6 处旧派发调用及少量测试重载 |
| 批次四 | 跨类复制逻辑、压缩 v2、表格/JSON 检测、SSE 重放与固定负载结构去重 | 0 | 405–497 | 极少量包内构造/重载签名同步 |
| **合计** | **文件数 69 → 54** | **15** | **1,778–1,998** | **保持现有外部 API 与业务契约不变** |

### 与原分析报告估算（2,560–2,990 SLOC）的核实差异

源码逐行核查确认以下四项实测值低于原报告粗估：

1. **压缩 v2 重复**：4 级硬上限守卫主循环、L0 折叠核心、LLM 校验重试与 JSON 反序列化已收口于 `ContextEpisodeEngine` 与 `CompressionModels`，实际残留可去重空间为 90–110 SLOC（原估 190–240 SLOC）。
2. **`RunMapper` Text Blocks**：27 处多行 SQL 改用 `"""` 后首尾定界符占行与拼接换行相抵，主要改善可读性，SLOC 净减主要来自 `markWaiting*` 合并（约 10 SLOC，原估 110–150 SLOC）。
3. **固定负载 `LinkedHashMap`**：`RunExecutor`、`RunFinalizationSupport`、`ToolRoundCoordinator`、`SubagentRunCoordinator` 及 `EPISODE_V2_SCHEMA_MAP` 已使用 `Map.of` 或 `JsonSchemas.parseObject`，剩余可改项约 40–55 SLOC（原估 140–180 SLOC）。
4. **15 个协作者类合并**：去除 package/import/字段/构造器/转发胶水实测净减 885–955 SLOC（原估 1,060–1,140 SLOC）。

---

## 二、门禁调整与 15 个协作者类合并方案（批次一）

### 2.1 Checkstyle 门禁调整

修改 `backend/config/checkstyle/checkstyle.xml`（L16–L18）：

- 将 `FileLength` 的 `max` 由 `600` 放宽至 `1600`（若 `RunPromptContextSupport` 保持独立，放宽至 `1300`）。
- 维持以下全部既有门禁不变：`MethodLength <= 100`、`CyclomaticComplexity <= 15`、`NestedIfDepth <= 3`、`NestedForDepth <= 2`、`NestedTryDepth <= 2`、`UnusedImports`、`RedundantImport`、`ArchitectureGuardrailTest`（零顶层包循环依赖）、`TestStrategyGuardrailTest`（零 Mock 框架依赖）。

### 2.2 7 个宿主类与 15 个待合并类映射

全量检索 `backend/src/test/java/` 与非 `run` 生产代码，以下 15 个包级协作者类均为 **0 处外部引用**，合并无需调整外部调用与测试代码：

| 宿主类（当前行数） | 并入的协作者类（当前行数） | 合并前总行数 | 叠加全部精简后预估行数 | 仅合并净减 SLOC |
| :--- | :--- | ---: | ---: | ---: |
| `service/RunService.java` (539) | `RunInteractionSupport` (415)<br>`RunSubmissionSupport` (300)<br>`RunResponseProjector` (99) | 1,353 | ~1,060 | 210–225 |
| `service/RunStreamService.java` (401) | `RunStreamReplaySupport` (473)<br>`RunStreamSnapshotSupport` (348) | 1,222 | ~960 | 145–160 |
| `service/SessionHistoryRecallService.java` (493) | `SessionHistoryRecallSupport` (230) | 723 | ~640 | 30–35 |
| `worker/RunExecutor.java` (573) | `RunFinalizationSupport` (418) | 991 | ~905 | 60 |
| `worker/ToolRoundCoordinator.java` (538) | `ToolBatchExecutionSupport` (335)<br>`ToolResultPersistenceSupport` (340)<br>`ToolRoundSubagentSupport` (215) | 1,428 | ~1,155 | 185 |
| `worker/SubagentRunCoordinator.java` (538) | `SubagentDispatchSupport` (381)<br>`SubagentLifecycleSupport` (403) | 1,322 | ~1,055 | 115 |
| `worker/RunContextAssembler.java` (541) | `RunContextCompressionSupport` (600)<br>`RunContextTranscriptSupport` (267)<br>`RunPromptContextSupport` (321) | 1,729 | ~1,510 | 140–155 |

说明：

- 经核实，`RunPromptContextSupport` 的实际持有方为 `RunContextAssembler`（L107、L168）与 `RunContextCompressionSupport`（L65、L81），并非 `RunExecutor`；合并至 `RunContextAssembler` 后三者共享同一实例字段。
- 以下共享类存在跨包或跨模块依赖，保持独立不合并：`ToolCallProjectionHelper`、`SubagentProjectionService`、`RunStreamProtocol`、`RunSnapshotService`、`RunReasoningService`、`AutoTitleService`、`RunWorkerScheduler`、`MidRunContextCompactor`、`ContextBudgetCalculator` 及 `worker/compression/*`。

---

## 三、10 个 Bean `ObjectProvider` 双构造单构造化（批次二）

移除以下 10 个类的 `@Autowired` `ObjectProvider<T>` 转发构造器与对应导入，在直接传参主构造器的可选参数上标注 `@Nullable`（`org.springframework.lang.Nullable`）：

| 类名（`backend/src/main/java/com/athena/run/`） | 删除的构造器行号 | 保留并标注 `@Nullable` 的参数 | 净减 SLOC |
| :--- | :--- | :--- | ---: |
| `service/RunService.java` | L74–L115 | `snapshotStore` | 44 |
| `service/RunStreamService.java` | L65–L92 | `redisTemplate`, `blockingConnectionProvider` | 30 |
| `worker/RunContextAssembler.java` | L110–L139 | `snapshotStore`, `llmProperties`, `transactionTemplate` | 30 |
| `worker/ToolRoundCoordinator.java` | L74–L97 | `snapshotStore`, `sessionFileService`, `sandboxToolExecutor` | 25 |
| `worker/SubagentRunCoordinator.java` | L187–L209 | `snapshotStore`, `workerProperties` | 24 |
| `worker/RunWorkerScheduler.java` | L60–L81 | `snapshotStore` | 23 |
| `service/RunContextSnapshotStore.java` | L55–L64 + `resolveProperties` L93–L97 | `redisTemplate`, `properties`（保留 5 参测试构造器或同步调整 6 处测试） | 18 |
| `service/RunEventPublisher.java` | L148–L161（可选同步删 L163–L169） | `redisTemplate` | 16–23 |
| `service/SessionHistoryRecallService.java` | L59–L72 | `episodeMapper` | 16 |
| `service/RunStreamEpochRegistry.java` | L83–L94（可选同步删 L96–L98） | `redisTemplate` | 14–17 |

测试同步点：将 `RunIntegrationTestSupport`、`EvalIntegrationTestSupport`、`SubagentRoundPgIntegrationTest` 中向上述构造器传入 `ObjectProvider` 的工厂方法参数改为 `@Nullable` 或在工厂内调用 `.getIfAvailable()`。

---

## 四、死代码清理、Mapper 与模型精简（批次三）

### 4.1 零生产调用死代码与冗余重载清理（-138 ~ -178 SLOC）

1. **旧单阶段子智能体派发（-68 SLOC）**：
   - 位置：`worker/SubagentRunCoordinator.java` L149–L176（`DispatchStatus` L149–L153、`DispatchOutcome` L158–L176）及 L366–L410（`dispatchSubRunsAndSuspendParent` 与独占方法 `executeDispatchAndSuspendInTx`）。
   - 生产代码已全部切换至两阶段接口（`dispatchSubRuns` + `suspendParentOrCollectCompleted`），保留被外部使用的 `RejectedDispatchMessage`（L155–L156）。
   - 测试同步：将 `SubagentRunCoordinatorTest.java` 中 6 处调用（L216、333、404、811、860、897）迁移至两阶段接口。
2. **上下文与压缩模块零调用/冗余重载（-70 ~ -110 SLOC）**：
   - 直接删除零调用方法：`RunContextAssembler.buildContextMessagesWithCompression`（L366–L369）、`buildInitialMessages` 4 参过渡版（L327–L330）、`CompressionModels.applyPatches` 3 参版（L207–L213）、`CompressionModels.applySinglePatch` 重复分支合并（L265–L275）、`ToolOutputIngressSupport.formatTruncatedJsonArray` 冗余 `PrimaryKeyHit` 复制（L239–L242）。
   - 收敛单调用重载：`RunContextAssembler.logCompressionEvent` 10 参版（L377–L391，仅 `MidRunContextCompactor:131` 调用）、`appendPersistedExecutionMessages` 3 参版（L431–L434，仅内部调用）。
   - 同步清理仅测试调用的兼容重载（可选，+28 SLOC）：`MidRunContextCompactor.compactIfNeeded` 10 参版（L55–L69）与 `truncateToolResultForContext`（L49–L53，保留常量 `MAX_TOOL_RESULT_CONTEXT_CHARS`）、`RunContextAssembler.buildInitialMessages` 3 参版（L322–L325）、`ContextBudgetCalculator.computeBudget` 2 参版（L61–L64）。
   - 内部样板：`CompressionModels.fromLedgerJson`/`fromEpisodePayloadJson` 合并为泛型 `fromJson`（-10 SLOC）；8 个 record 紧凑构造器提取 `safeList`（-8~10 SLOC）；`ContextBudgetCalculator` 3 处 `JSON_MAPPER.writeValueAsString` 提取 `toJsonString`（-12~14 SLOC）；`ContextEpisodeEngine.statusSeverity` 改 `switch` 表达式（-6~8 SLOC）。

### 4.2 Mapper `@ResultMap` 复用与 SQL 合并（-77 ~ -78 SLOC）

1. `mapper/SessionContextEpisodeMapper.java`（L18–L93）：对应实体已声明 `@TableName(..., autoResultMap = true)`，`selectBySessionAndIds` 与 `searchByPayloadKeyword` 均替换为 `@ResultMap("mybatis-plus_SessionContextEpisodeEntity")`，删除两套手写 `@Results` 与 4 个冗余 import（**-45 SLOC**）。
2. `mapper/SessionContextLedgerMapper.java`（L16–L40）：`selectLatestBySessionId` 替换为 `@ResultMap("mybatis-plus_SessionContextLedgerEntity")` 并清理 import（**-23 SLOC**）。
3. `mapper/RunMapper.java`（L342–L350、L438–L446）：合并同构的 `markWaitingForApprovalIfOwner` 与 `markWaitingForSubagentsIfOwner` 为参数化 `markWaitingStatusIfOwner(..., @Param("status") RunStatus status, ...)`（**-9~10 SLOC**）。27 处多行 SQL 可选改用 Text Blocks 提升可读性。

### 4.3 模型状态别名与 `RunEntity` 领域方法（-33 ~ -40 SLOC）

1. `model/RunModels.java`（L36–L52、L84–L86、L465–L467）：移除 9 个 `STATUS_*` 别名常量（替换为 `RunStatus.*`）、移除 `ACTIVE_STATUSES`（改用 `RunStatus.isTerminal()`）、移除透传方法 `sha256Hex`（直调 `Hashes.sha256Hex`）及 `RunToolApprovalRequest` 2 参重载（**-22 SLOC**）。
2. `service/RunStreamService.java`（L45–L50、L135–L137）：删除重复的 `TERMINAL_OR_WAITING_STATUSES` 与 `isTerminalOrWaiting`，直接复用 `RunStatus.isTerminalOrWaiting()`（**-8 SLOC**）。
3. `entity/RunEntity.java`：新增 `isSubagent()` 与 `effectiveEpoch(long defaultEpoch)`，删除 `RunFinalizationSupport.isSubagentRun`（L272–L274）、`ToolResultPersistenceSupport.isSubagentRun`（L243–L245）与 `RunStreamSnapshotSupport.executionEpochOf`（L334–L336），统一替换 `service`（5 处）与 `worker`（14 处）的零散判空（**-6~10 SLOC**，消除 `0L`/`1L` 默认值口径漂移）。

---

## 五、核心业务去重与结构收口（批次四）

### 5.1 跨类复制逻辑收口（-135 ~ -160 SLOC）

| 重复逻辑 | 重复位置 | 收口落点 | 净减 SLOC |
| :--- | :--- | :--- | ---: |
| `isRunOrParentCancelled` | `RunFinalizationSupport` (L73–L84, L346–L350)、`ToolResultPersistenceSupport` (L224–L237) | 下沉至 `RunMapper` default 方法 | 18–20 |
| `cancelToolCalls` | `RunSubmissionSupport` (L161–L179)、`SubagentLifecycleSupport` (L387–L402) | 下沉至 `RunToolCallMapper` default 方法（参数化 `errorCode`/`summary`） | 18–20 |
| `runAfterCommit` | `RunSubmissionSupport` (L181–L193)、`RunEventPublisher` (L226–L236)、`SubagentLifecycleSupport` (L112–L126) | 提取公共静态工具方法 `afterCommit(Runnable)`（可同步供 `memory`/`knowledge`/`maintenance` 复用） | 20–24 |
| `resolveCancelPollInterval` | `RunExecutor` (L120–L126)、`ToolRoundCoordinator` (L505–L511) | 统一由 `RunWorkerProperties` 提供 | 10–12 |
| 参数提取与 JSON 解析 | `SubagentDispatchSupport.parseArgumentsJson` (L363–L373) 与 `ToolCallProjectionHelper.parseArgumentsJson` (L218–L228)；`RunContextAssembler.resolveCallArgumentsJson` (L530–L540) 与 `ToolCallProjectionHelper.extractCallArguments` (L204–L216) | 复用 `ToolCallProjectionHelper` 公共方法 | 18–22 |
| 文本切片与截断循环 | `SessionHistoryRecallService` `appendArgumentsSlice` (L330–L347) 与 `appendResultSlice` (L349–L368)；`expandMessagesBySeqRange` (L156–L163) 与 `listRecentHistory` (L201–L221) | 抽取 `appendTextSlice` 与统一截断循环 | 24–28 |
| 游标分页与局部 `UpdateWrapper` | `RunService` (`listRuns`/`listEvents`/`listToolCalls`) 与 `RunStreamSnapshotSupport` `limit + 1` 模板；`RunInteractionSupport` 4 处同构 `UpdateWrapper<RunEntity>` (L156、304、330、400) | 抽取分页 helper 与状态更新辅助方法 | 18–25 |
| 子智能体轮次收尾 | `ToolRoundSubagentSupport.finalizeRoundSubagents` (L99–L132) 与 `finalizeApprovedSubagentDispatches` (L134–L152) | 合并至 `ToolRoundCoordinator` 后抽取公共挂起/取消方法 | 15–18 |

### 5.2 上下文压缩 v2 残留重复收口（-90 ~ -110 SLOC）

1. **压缩完成回调外壳（-25~30 SLOC）**：在 `RunContextAssembler` 抽取 `completeCompressionEvent(...)`，合并 `RunContextCompressionSupport`（L215–L221、L281–L288）与 `MidRunContextCompactor`（L173–L181、L215–L222）重复的耗时统计、事件日志与监听器回调。
2. **分块渲染骨架（-18~20 SLOC）**：在 `worker/compression/CompressionModels.java`（L287–L341）中合并 `renderReferenceContext`（L287–L311）与 `renderMidRunEpisodes`（L314–L341）为泛型 `renderEpisodes`。
3. **L0 批量压缩循环（-15~18 SLOC）**：在 `worker/compression/ContextEpisodeEngine.java`（L121–L197）中合并 `compressCrossTurn` 与 `compressMidRunChunk` 的公共分片/脱敏/压缩循环为 `compressTurnSlices`。
4. **L0 折叠批次筛选与原地替换（-15~20 SLOC）**：将 `MidRunContextCompactor.forceFoldMidRunEpisodes`（L226–L260）的批次筛选与原地替换下沉至 `ContextEpisodeEngine.foldMidRunEpisodesIfPossible`，与 `foldOldestEpisodesIfNeeded` 共享批次逻辑。
5. **Level 3 卸载判断（-10~12 SLOC）**：在 `CompressionModels.EpisodePayload` 新增 `isOffloadable()` 与 `withOffloadedSummary(String)`，简化 `RunContextCompressionSupport.offloadOldestEpisodeBody`（L291–L316）与 `MidRunContextCompactor.offloadOldestMidRunEpisode`（L262–L275）。
6. **Tokenizer Encoding 解析（-8~10 SLOC）**：收口 `RunContextCompressionSupport.resolveEncoding`（L566–L570）、`ContextEpisodeEngine.resolveEncoding`（L549–L553）与 `MidRunContextCompactor`（L93）至 `ContextBudgetCalculator.resolveEncoding(RuntimeModelProfile)`。

### 5.3 JSON 主数组与表格检测去重（-60 ~ -70 SLOC）

`worker/compression/ToolOutputIngressSupport.java` 与 `worker/compression/VerbatimSpanVerifier.java` 位于同一包内，直接将前者私有方法提升为 package-private 复用：

1. **JSON 主数组提取（-25~30 SLOC）**：暴露 `parseJsonOrNull(String)` 与 `findPrimaryJsonArray(JsonNode root, boolean preferWrapperFields)`（`ToolOutputIngressSupport` 传 `true` 优先匹配 `items/candidates/data/...`，`VerbatimSpanVerifier` 传 `false` 保持按最大数组匹配的原行为），删除 `VerbatimSpanVerifier` 的 `JSON_MAPPER`（L30）与 `findPrimaryArray`（L435–L454）。
2. **Markdown/CSV/TSV 表格检测（-35~40 SLOC）**：暴露 `extractNonEmptyLines`、`isMarkdownTable` 与 `detectDelimitedTable(List<String> nonEmptyLines, int maxCheckRows)`（分别传 `5` 与 `2` 保持原检测窗口），删除 `VerbatimSpanVerifier` 重复的 `MD_SEPARATOR_PATTERN`（L33–L34）与 `countDelimitedColumns`（L479–L496）。

### 5.4 SSE 重放与对账去重（-40 ~ -47 SLOC）

合并至 `RunStreamService` 后，清理原 `RunStreamReplaySupport` 中的两组重复：

1. 合并 `emitBootstrapRecord`（L332–L366）与 `handleXReadRecord`（L368–L402）的流字段解析与 4 类事件分发（**-20~25 SLOC**）。
2. 合并 `completeOnTerminalReconcile`（L420–L447）与 `emitIncrementalReconcileSnapshot`（L449–L472）的对账重放、元数据读取与 `snapshot` 帧写出逻辑（**-18~22 SLOC**）。

### 5.5 固定负载 `LinkedHashMap` 与 `worker` 冗余重载收口（-80 ~ -110 SLOC）

1. **固定负载改 `Map.of` / `record`（-40~55 SLOC）**：
   - 直接改 `Map.of`：`RunStreamReplaySupport.sendDeltaFrame`（L413–L416）、`RunStreamSnapshotSupport.sendSseFrame`（L171–L175）、`SessionHistoryRecallSupport.buildLineSnippetMatch`（L104–L109）与 `buildSearchResponse`（L151–L155）、`SubagentDispatchSupport` `pendingOutcome`（L240–L246）。
   - 改 `@JsonInclude(NON_NULL)` `record` 或非空 put 辅助：`SubagentLifecycleSupport.buildBackfillOutcome`（L328–L341）与 `publishSubagentStatusChanged`（L353–L370）、`ToolResultPersistenceSupport.buildToolCallEventPayload`（L299–L319）、`RunStreamReplaySupport`（L158–L161、L238–L241）、`RunStreamSnapshotSupport.toMessageDto`（L226–L239）。
2. **`worker` 冗余重载与转发（-40~55 SLOC）**：
   - `ToolRoundCoordinator.executeRound`（L139–L172）：删除零调用的 7 参版（L149–L158）与 8 参版（L160–L172）；同步调整 `SubagentRoundPgIntegrationTest:183` 后可再删 6 参版（L139–L147）。
   - `RunExecutor.execute` 1 参版（L131–L133，调整 `RunExecutorTest` 后删除）；`SubagentRunCoordinator` 移除 2 参 `prepareSubagentDispatch`（L253–L255）、`inTransaction`/`inTransactionVoid` 薄包装（L531–L537）以及零生产调用的 `getDefaultMaxLlmRequests`/`getDefaultTimeoutSeconds`（L242–L248）。

---

## 六、外部依赖兼容性与功能不变量

### 6.1 `com.athena.eval` 跨模块依赖清单（需保持签名兼容）

- **服务与执行器**：`RunService.createEvalRun` / `answerInputRequest` / `approveOrRejectToolCall`、`RunExecutor.execute(RunEntity, boolean, RunExecutionOptions)`、`RunEventPublisher.suppressRealtimeForCurrentThread()`、`RunSnapshotService.hydrate(RunEntity)`、`ToolCallProjectionHelper.isSandboxExecuteCall` / `computeExpectedSandboxApprovalHash`、`RunExecutionOptions`（含 `ModelOptions`、`PromptOptions`、`tools()`）。
- **Mapper**：`RunMapper`（`claimEvalRunById`、`selectById`、`listByParentRunId`、`failUnfinishedEvalRuns`、`failUnfinishedEvalToolCalls`、`closePendingEvalInputRequests`）、`RunToolCallMapper`（`selectList`、`selectPendingApprovals`）、`RunInputRequestMapper.selectPendingByRunId`。
- **模型与枚举**：`RunEntity`、`RunToolCallEntity`、`RunModels`（`RunResponse`、`RunSubmitRequest`、`RunAnswerRequest`、`RunToolApprovalRequest`）、`RunStatus`、`RunToolCallStatus`、`ToolKind`、`ApprovalDecision.fromValue`。

### 6.2 核心功能不变量

1. 同一会话至多 1 条活跃主 Run；`RunWorkerScheduler` 仅抢占 `origin='user'` 主 Run；租约续期与状态推进维持 `execution_epoch` 防脑裂语义。
2. `run_events.sequence` 严格单调递增；Redis Stream 通知与快照清理在数据库事务 `afterCommit` 后触发。
3. 参考上下文严格隔离在 `<reference_context>` 标签内；压缩 LLM 调用在数据库事务外执行；模型输出经 `VerbatimSpanVerifier` 逐字核验；`ToolOutputIngressSupport` 与 `VerbatimSpanVerifier` 的数组选择优先级及表格检测行数窗口保持原有行为差异。
4. 保留全部既有有效注释（仅随死代码整体删除对应方法/文件的注释），不引入 Lombok 与反射，保留全部枚举类原实现。

---

## 七、验证方案

每个批次完成后依次执行以下校验，全部通过后再推进下一批次：

1. **静态检查与编码门禁**：
   ```bash
   cd backend && mvn -o checkstyle:check
   ```
   预期：0 违规（确认 `MethodLength <= 100`、`CyclomaticComplexity <= 15`、嵌套深度与无未使用 import 全部满足）。
2. **架构与测试策略门禁**：
   ```bash
   cd backend && mvn -o test -Dtest=ArchitectureGuardrailTest,TestStrategyGuardrailTest
   ```
   预期：2/2 通过（零顶层包循环依赖，零违规 Mock 框架依赖）。
3. **`run` 模块与 `eval` 跨模块集成测试回归**：
   ```bash
   cd backend && mvn -o test -Dtest="com.athena.run.**.*Test,com.athena.eval.**.*Test"
   ```
   预期：除分析报告记录的 `HEAD` 基线既有失败项（`RunContextAssemblerTest`、`MidRunContextCompactorTest` L272）外，其余全部通过，且无新增失败或回归。
4. **净减行数复核**：
   对比合并前后 `backend/src/main/java/com/athena/run` 文件数（69 → 54）与有效 SLOC 差值，核对实际精简量与无冗余残留。
